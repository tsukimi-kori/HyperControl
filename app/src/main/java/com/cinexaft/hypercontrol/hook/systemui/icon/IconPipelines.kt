package com.cinexaft.hypercontrol.hook.systemui.icon

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Per-subscription live mobile signal snapshot from SystemUI's MIUI mobile pipeline. */
data class MobileSimState(
    val subId: Int,
    val visible: Boolean = true,
    val inService: Boolean = false,
    val dataConnected: Boolean = false,
    val dataEnabled: Boolean = false,
    val roaming: Boolean = false,
    val nonTerrestrial: Boolean = false,
    val signalIconId: Int = 0,
    val showName: String = "",
    val wifiAvailable: Boolean = false,
)

/** Aggregate mobile pipeline state across all active subscriptions. */
data class MobileSignalState(
    val activeDataSubId: Int = -1,
    val subscriptionOrder: List<Int> = emptyList(),
    val airplaneMode: Boolean = false,
    val sims: Map<Int, MobileSimState> = emptyMap(),
) {
    /** Returns subscription IDs that are non-default data SIMs when multi-SIM data hiding applies. */
    fun nonDefaultHiddenIds(): Set<Int> {
        if (airplaneMode || subscriptionOrder.size <= 1 || activeDataSubId !in subscriptionOrder) {
            return emptySet()
        }
        return subscriptionOrder.filterTo(LinkedHashSet()) { it != activeDataSubId }
    }
}

/** Main-thread pub/sub hub for [MobileSignalState]. */
object MobileSignalHub {
    private val listeners = HubListeners<MobileSignalState>()

    @Volatile
    var current: MobileSignalState = MobileSignalState()

    fun subscribe(listener: (MobileSignalState) -> Unit): () -> Unit =
        listeners.subscribe({ current }, listener)

    fun publish(state: MobileSignalState) {
        IconReflect.runOnMain {
            if (current == state) return@runOnMain
            current = state
            listeners.notifyAll(state)
        }
    }

    internal fun update(transform: (MobileSignalState) -> MobileSignalState) {
        IconReflect.runOnMain {
            val next = transform(current)
            if (current == next) return@runOnMain
            current = next
            listeners.notifyAll(next)
        }
    }
}

/** Live default-network and Wi-Fi signal snapshot. */
data class NetworkState(
    val wifiDefault: Boolean = false,
    val wifiLevel: Int? = null,
    val validated: Boolean = false,
)

/** Main-thread pub/sub hub for [NetworkState]. */
object NetworkHub {
    private val listeners = HubListeners<NetworkState>()

    @Volatile
    var current: NetworkState = NetworkState()

    fun subscribe(listener: (NetworkState) -> Unit): () -> Unit =
        listeners.subscribe({ current }, listener)

    fun publish(state: NetworkState) {
        IconReflect.runOnMain {
            if (current == state) return@runOnMain
            current = state
            listeners.notifyAll(state)
        }
    }

    internal fun update(transform: (NetworkState) -> NetworkState) {
        IconReflect.runOnMain {
            val next = transform(current)
            if (current == next) return@runOnMain
            current = next
            listeners.notifyAll(next)
        }
    }
}

/** Live Control Center panel expansion, visibility, and shade-switch snapshot. */
data class PanelState(
    val expansion: Float = 0f,
    val visible: Boolean = false,
    val switching: Boolean = false,
    val switchProgress: Float = 0f,
)

/** Main-thread pub/sub hub for [PanelState]. */
object PanelHub {
    private val listeners = HubListeners<PanelState>()

    @Volatile
    var current: PanelState = PanelState()

    fun subscribe(listener: (PanelState) -> Unit): () -> Unit =
        listeners.subscribe({ current }, listener)

    fun publish(state: PanelState) {
        IconReflect.runOnMain {
            if (current == state) return@runOnMain
            current = state
            listeners.notifyAll(state)
        }
    }

    internal fun update(transform: (PanelState) -> PanelState) {
        IconReflect.runOnMain {
            val next = transform(current)
            if (current == next) return@runOnMain
            current = next
            listeners.notifyAll(next)
        }
    }
}

private class HubListeners<T> {
    private val callbacks = CopyOnWriteArrayList<(T) -> Unit>()

    fun subscribe(readCurrent: () -> T, listener: (T) -> Unit): () -> Unit {
        callbacks.add(listener)
        IconReflect.runOnMain {
            if (callbacks.contains(listener)) {
                runCatching { listener(readCurrent()) }
                    .onFailure { Log.w(IconReflect.TAG, "Hub replay listener failed", it) }
            }
        }
        return { callbacks.remove(listener) }
    }

    fun notifyAll(state: T) {
        for (listener in callbacks) {
            runCatching { listener(state) }
                .onFailure { Log.w(IconReflect.TAG, "Hub listener failed", it) }
        }
    }
}

/** Installs unconditional SystemUI pipeline hooks that feed [MobileSignalHub], [NetworkHub], and [PanelHub]. */
object IconPipelines {
    private const val MOBILE_UI_ADAPTER =
        "com.android.systemui.statusbar.pipeline.mobile.ui.MobileUiAdapter"
    private const val MOBILE_ICONS_VM =
        "com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MobileIconsViewModel"
    private const val WIFI_VM =
        "com.android.systemui.statusbar.pipeline.wifi.ui.viewmodel.WifiViewModel"
    private const val EXPAND_CONTROLLER =
        "com.android.systemui.controlcenter.shade.ControlCenterHeaderExpandController"
    private const val EXPAND_CALLBACK =
        "com.android.systemui.controlcenter.shade.ControlCenterHeaderExpandController\$controlCenterCallback\$1"
    private const val COMBINED_HEADER =
        "com.android.systemui.controlcenter.shade.CombinedHeaderController"

    private val installed = AtomicBoolean(false)
    private val adapterBound = AtomicBoolean(false)
    @Volatile
    private var iconsVmRef: WeakReference<Any>? = null

    private class SubBinding(val miuiVm: WeakReference<Any>, val jobs: List<Any>)

    // Main-thread only state for subscription collectors and Wi-Fi / ConnectivityManager bindings.
    private val subBindings = LinkedHashMap<Int, SubBinding>()
    private var boundWifiInteractor: WeakReference<Any>? = null
    private val wifiJobs = ArrayList<Any>()
    private var connectivityRegistered = false
    private var activeNetwork: Network? = null

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        installMobilePipeline(loader)
        installWifiPipeline(loader)
        installPanelPipeline(loader)
    }

    private fun installMobilePipeline(loader: ClassLoader) {
        val adapterClass = IconReflect.loadClass(loader, MOBILE_UI_ADAPTER)
        if (adapterClass != null) {
            IconReflect.hookMethod(
                adapterClass,
                "start",
                0,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    chain.thisObject?.let { adapter ->
                        runCatching { bindMobileAdapter(adapter) }
                            .onFailure { Log.w(IconReflect.TAG, "MobileUiAdapter bind failed", it) }
                    }
                    result
                },
            )
        } else {
            Log.w(IconReflect.TAG, "Class not found: $MOBILE_UI_ADAPTER")
        }

        val iconsVmClass = IconReflect.loadClass(loader, MOBILE_ICONS_VM)
        if (iconsVmClass != null) {
            IconReflect.hookMethod(
                iconsVmClass,
                "createViewModel",
                1,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val subId = (chain.getArg(0) as? Number)?.toInt()
                    if (subId != null && result != null) {
                        IconReflect.runOnMain { registerSubTriple(subId, result) }
                    }
                    result
                },
            )
        } else {
            Log.w(IconReflect.TAG, "Class not found: $MOBILE_ICONS_VM")
        }
    }

    private fun bindMobileAdapter(adapter: Any) {
        if (!adapterBound.compareAndSet(false, true)) return
        val scope = IconReflect.getField(adapter, "scope")
        val iconsVm = IconReflect.unwrapLazy(IconReflect.getField(adapter, "mobileIconsViewModel"))
        if (scope == null || iconsVm == null) {
            adapterBound.set(false)
            Log.w(IconReflect.TAG, "MobileUiAdapter scope or mobileIconsViewModel missing")
            return
        }
        iconsVmRef = WeakReference(iconsVm)

        val activeDataFlow = IconReflect.getField(iconsVm, "activeMobileDataSubscriptionId")
        val subscriptionIdsFlow = IconReflect.getField(iconsVm, "subscriptionIdsFlow")
        val mobileSubViewModelsFlow = IconReflect.getField(iconsVm, "mobileSubViewModels")
        val airplaneFlow = IconReflect.getField(iconsVm, "airplaneModeInteractor")
            ?.let { IconReflect.getField(it, "isAirplaneMode") }

        val jobs = ArrayList<Any>(4)
        collectWithReplay(scope, activeDataFlow) { value ->
            val subId = (value as? Number)?.toInt() ?: -1
            MobileSignalHub.update { it.copy(activeDataSubId = subId) }
        }?.let(jobs::add)

        collectWithReplay(scope, subscriptionIdsFlow) { value ->
            val ids = extractSubscriptionIds(value)
            IconReflect.runOnMain { onSubscriptionsChanged(ids) }
        }?.let(jobs::add)

        collectWithReplay(scope, mobileSubViewModelsFlow) { value ->
            IconReflect.runOnMain { restoreSubViewModels(value) }
        }?.let(jobs::add)

        collectWithReplay(scope, airplaneFlow) { value ->
            val airplane = value as? Boolean == true
            MobileSignalHub.update { it.copy(airplaneMode = airplane) }
        }?.let(jobs::add)

        if (jobs.isEmpty()) {
            adapterBound.set(false)
            Log.w(IconReflect.TAG, "No MobileIconsViewModel flows could be collected")
        }
    }

    private fun onSubscriptionsChanged(ids: List<Int>) {
        val activeSet = ids.toSet()
        val staleIds = subBindings.keys.filter { it !in activeSet }
        for (staleId in staleIds) {
            subBindings.remove(staleId)?.jobs?.forEach(IconReflect::cancelHostJob)
        }
        MobileSignalHub.update { state ->
            val filteredSims = state.sims.filterKeys { it in activeSet }
            state.copy(subscriptionOrder = ids, sims = filteredSims)
        }
    }

    private fun restoreSubViewModels(value: Any?) {
        val entries: Iterable<*> = when (value) {
            is Map<*, *> -> value.values
            is Iterable<*> -> value
            else -> emptyList<Any?>()
        }
        val cachedTriples = LinkedHashMap<Int, Any>()
        val reuseCache = iconsVmRef?.get()?.let { IconReflect.getField(it, "reuseCache") } as? Map<*, *>
        reuseCache?.forEach { (key, cached) ->
            val triple = cached ?: return@forEach
            val subId = (key as? Number)?.toInt() ?: subscriptionIdOfTriple(triple)
            if (subId != null && IconReflect.invoke0(triple, "getThird") != null) {
                cachedTriples[subId] = triple
            }
        }

        for (entry in entries) {
            val item = entry ?: continue
            val isTriple = IconReflect.invoke0(item, "getFirst") != null &&
                IconReflect.invoke0(item, "getThird") != null
            val subId = (if (isTriple) subscriptionIdOfTriple(item) else subscriptionIdOf(item))
                ?: continue
            val triple = if (isTriple) item else cachedTriples[subId] ?: continue
            registerSubTriple(subId, triple)
        }
        for ((subId, triple) in cachedTriples) {
            registerSubTriple(subId, triple)
        }
    }

    private fun registerSubTriple(subId: Int, triple: Any) {
        val scope = IconReflect.invoke0(triple, "getSecond") ?: return
        val miuiVm = IconReflect.invoke0(triple, "getThird") ?: return
        if (subBindings[subId]?.miuiVm?.get() === miuiVm) return

        subBindings.remove(subId)?.jobs?.forEach(IconReflect::cancelHostJob)

        val originInteractor = IconReflect.invoke0(miuiVm, "getOriginIconInteractor")
        val visibleFlow = readHostVisibilityFlow(miuiVm)
        val inServiceFlow = originInteractor?.let { IconReflect.invoke0(it, "isInService") }
        val dataConnectedFlow = originInteractor?.let { IconReflect.invoke0(it, "isDataConnected") }
        val dataEnabledFlow = originInteractor?.let { IconReflect.invoke0(it, "isDataEnabled") }
        val roamingFlow = originInteractor?.let { IconReflect.invoke0(it, "isRoaming") }
        val nonTerrestrialFlow = originInteractor?.let { IconReflect.invoke0(it, "isNonTerrestrial") }
        val signalIconIdFlow = IconReflect.invoke0(miuiVm, "getSignalIconId")
        val showNameFlow = IconReflect.invoke0(miuiVm, "getShowName")
        val wifiAvailableFlow = IconReflect.getField(miuiVm, "iconInteractor")
            ?.let { IconReflect.getField(it, "wifiAvailable") }

        updateSim(subId) { it }

        val jobs = ArrayList<Any>(9)
        collectWithReplay(scope, visibleFlow) { value ->
            val visible = extractVisible(value) ?: return@collectWithReplay
            updateSim(subId) { it.copy(visible = visible) }
        }?.let(jobs::add)

        collectWithReplay(scope, inServiceFlow) { value ->
            updateSim(subId) { it.copy(inService = value as? Boolean == true) }
        }?.let(jobs::add)

        collectWithReplay(scope, dataConnectedFlow) { value ->
            updateSim(subId) { it.copy(dataConnected = value as? Boolean == true) }
        }?.let(jobs::add)

        collectWithReplay(scope, dataEnabledFlow) { value ->
            updateSim(subId) { it.copy(dataEnabled = value as? Boolean == true) }
        }?.let(jobs::add)

        collectWithReplay(scope, roamingFlow) { value ->
            updateSim(subId) { it.copy(roaming = value as? Boolean == true) }
        }?.let(jobs::add)

        collectWithReplay(scope, nonTerrestrialFlow) { value ->
            updateSim(subId) { it.copy(nonTerrestrial = value as? Boolean == true) }
        }?.let(jobs::add)

        collectWithReplay(scope, signalIconIdFlow) { value ->
            val iconId = (value as? Number)?.toInt() ?: 0
            updateSim(subId) { it.copy(signalIconId = iconId) }
        }?.let(jobs::add)

        collectWithReplay(scope, showNameFlow) { value ->
            val name = value?.toString().orEmpty()
            updateSim(subId) { it.copy(showName = name) }
        }?.let(jobs::add)

        collectWithReplay(scope, wifiAvailableFlow) { value ->
            updateSim(subId) { it.copy(wifiAvailable = value as? Boolean == true) }
        }?.let(jobs::add)

        subBindings[subId] = SubBinding(WeakReference(miuiVm), jobs)
    }

    private fun updateSim(subId: Int, transform: (MobileSimState) -> MobileSimState) {
        MobileSignalHub.update { state ->
            val currentSim = state.sims[subId] ?: MobileSimState(subId = subId)
            val nextSim = transform(currentSim)
            if (currentSim == nextSim && state.sims.containsKey(subId)) return@update state
            val updated = LinkedHashMap(state.sims)
            updated[subId] = nextSim
            state.copy(sims = updated)
        }
    }

    private fun readHostVisibilityFlow(miuiVm: Any): Any? {
        // Prefer the backing Flow field so a hooked getter cannot feed back a masked flow.
        var cursor: Class<*>? = miuiVm.javaClass
        while (cursor != null && cursor != Any::class.java) {
            val field = runCatching { cursor.getDeclaredField("isVisible") }.getOrNull()
            if (field != null && !field.type.isPrimitive && field.type != Boolean::class.javaObjectType) {
                field.isAccessible = true
                runCatching { field.get(miuiVm) }.getOrNull()?.let { return it }
            }
            cursor = cursor.superclass
        }
        return IconReflect.invoke0(miuiVm, "isVisible")
    }

    private fun extractVisible(value: Any?): Boolean? = when (value) {
        null -> null
        is Boolean -> value
        else -> IconReflect.invoke0(value, "getFirst") as? Boolean
    }

    private fun extractSubscriptionIds(value: Any?): List<Int> {
        val entries: Iterable<*> = when (value) {
            is Map<*, *> -> value.values
            is Iterable<*> -> value
            else -> return emptyList()
        }
        return entries.mapNotNull { item ->
            when (item) {
                is Number -> item.toInt()
                null -> null
                else -> subscriptionIdOf(item)
            }
        }.filter { it != -1 }.distinct()
    }

    private fun subscriptionIdOfTriple(triple: Any): Int? =
        IconReflect.invoke0(triple, "getThird")?.let(::subscriptionIdOf)
            ?: IconReflect.invoke0(triple, "getFirst")?.let(::subscriptionIdOf)

    private fun subscriptionIdOf(value: Any): Int? =
        (IconReflect.getField(value, "subscriptionId") as? Number)?.toInt()
            ?: (IconReflect.invoke0(value, "getSubscriptionId") as? Number)?.toInt()
            ?: (IconReflect.getField(value, "subId") as? Number)?.toInt()
            ?: (IconReflect.invoke0(value, "getSubId") as? Number)?.toInt()
            ?: IconReflect.getField(value, "originIconInteractor")?.let(::subscriptionIdOf)
            ?: IconReflect.getField(value, "iconInteractor")?.let(::subscriptionIdOf)

    private fun installWifiPipeline(loader: ClassLoader) {
        val vmClass = IconReflect.loadClass(loader, WIFI_VM) ?: run {
            Log.w(IconReflect.TAG, "Class not found: $WIFI_VM")
            return
        }
        val coroutineScopeName = IconReflect.hostClassName("kotlinx.coroutines", "CoroutineScope")
        val ctor = vmClass.declaredConstructors.firstOrNull { c ->
            c.parameterCount == 6 &&
                c.parameterTypes[3].name.contains("WifiInteractor") &&
                c.parameterTypes[4].name == coroutineScopeName
        } ?: vmClass.declaredConstructors.firstOrNull { it.parameterCount == 6 }

        if (ctor == null) {
            Log.w(IconReflect.TAG, "6-arg WifiViewModel constructor not found")
            return
        }

        IconReflect.hookConstructor(
            ctor,
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val context = chain.getArg(1) as? Context
                val interactor = chain.getArg(3)
                val scope = chain.getArg(4)
                if (interactor != null && scope != null) {
                    IconReflect.runOnMain { bindWifiPipeline(scope, interactor, context) }
                }
                result
            },
        )
    }

    private fun bindWifiPipeline(scope: Any, interactor: Any, context: Context?) {
        if (context != null) ensureConnectivityCallback(context)
        if (boundWifiInteractor?.get() === interactor) return

        wifiJobs.forEach(IconReflect::cancelHostJob)
        wifiJobs.clear()
        boundWifiInteractor = WeakReference(interactor)

        val maxLevel = runCatching {
            context?.getSystemService(WifiManager::class.java)?.maxSignalLevel ?: 4
        }.getOrDefault(4).coerceAtLeast(1)

        val isDefaultFlow = IconReflect.getField(interactor, "isDefault")
        val wifiNetworkFlow = IconReflect.getField(interactor, "wifiNetwork")

        collectWithReplay(scope, isDefaultFlow) { value ->
            val isDefault = value as? Boolean == true
            NetworkHub.update { it.copy(wifiDefault = isDefault) }
        }?.let(wifiJobs::add)

        collectWithReplay(scope, wifiNetworkFlow) { value ->
            val level = if (value?.javaClass?.name?.endsWith("WifiNetworkModel\$Active") == true) {
                (IconReflect.getField(value, "level") as? Number)?.toInt()
                    ?.takeIf { it in 0..maxLevel }
                    ?.let { (it * 4f / maxLevel).roundToInt().coerceIn(0, 4) }
            } else {
                null
            }
            NetworkHub.update { it.copy(wifiLevel = level) }
        }?.let(wifiJobs::add)
    }

    private fun ensureConnectivityCallback(context: Context) {
        if (connectivityRegistered) return
        val appContext = context.applicationContext ?: context
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return

        runCatching {
            val net = manager.activeNetwork
            activeNetwork = net
            val validated = net?.let { manager.getNetworkCapabilities(it) }
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            NetworkHub.update { it.copy(validated = validated) }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                activeNetwork = network
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (activeNetwork != null && activeNetwork != network) return
                activeNetwork = network
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                NetworkHub.update { it.copy(validated = validated) }
            }

            override fun onLost(network: Network) {
                if (activeNetwork != network) return
                activeNetwork = null
                NetworkHub.update { it.copy(validated = false) }
            }
        }

        runCatching {
            manager.registerDefaultNetworkCallback(callback, IconReflect.mainHandler)
            connectivityRegistered = true
        }.onFailure { Log.w(IconReflect.TAG, "registerDefaultNetworkCallback failed", it) }
    }

    private fun installPanelPipeline(loader: ClassLoader) {
        val callbackClass = resolveExpandCallbackClass(loader)
        if (callbackClass != null) {
            IconReflect.hookMethod(
                callbackClass,
                "onExpansionChanged",
                Float::class.javaPrimitiveType!!,
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val expansion = (chain.getArg(0) as? Float)?.takeIf(Float::isFinite)
                    if (expansion != null) {
                        PanelHub.update { it.copy(expansion = expansion.coerceIn(0f, 1f)) }
                    }
                    result
                },
            )
            IconReflect.hookMethod(
                callbackClass,
                "onVisibleChanged",
                Boolean::class.javaPrimitiveType!!,
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val visible = chain.getArg(0) as? Boolean
                    if (visible != null) {
                        PanelHub.update { it.copy(visible = visible) }
                    }
                    result
                },
            )
            IconReflect.hookMethod(
                callbackClass,
                "onAppearanceChanged",
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (chain.getArg(0) == true) {
                        PanelHub.update { it.copy(visible = true) }
                    }
                    result
                },
            )
            IconReflect.hookMethod(
                callbackClass,
                "onStretchHeightChanged",
                Float::class.javaPrimitiveType!!,
                hooker = XposedInterface.Hooker { chain ->
                    chain.proceed()
                },
            )
        } else {
            Log.w(IconReflect.TAG, "Expand callback class not found: $EXPAND_CALLBACK")
        }

        val combinedHeader = IconReflect.loadClass(loader, COMBINED_HEADER)
        if (combinedHeader != null) {
            IconReflect.hookMethod(
                combinedHeader,
                "onSwitchingChanged",
                Boolean::class.javaPrimitiveType!!,
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val switching = chain.getArg(0) as? Boolean
                    if (switching != null) {
                        PanelHub.update { it.copy(switching = switching) }
                    }
                    result
                },
            )
            IconReflect.hookMethod(
                combinedHeader,
                "onSwitchProgressChanged",
                Float::class.javaPrimitiveType!!,
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val progress = (chain.getArg(0) as? Float)?.takeIf(Float::isFinite)
                    if (progress != null) {
                        PanelHub.update { it.copy(switchProgress = progress.coerceIn(0f, 1f)) }
                    }
                    result
                },
            )
        } else {
            Log.w(IconReflect.TAG, "Class not found: $COMBINED_HEADER")
        }
    }

    private fun resolveExpandCallbackClass(loader: ClassLoader): Class<*>? {
        IconReflect.loadClass(loader, EXPAND_CALLBACK)?.let { return it }
        val controllerClass = IconReflect.loadClass(loader, EXPAND_CONTROLLER) ?: return null
        val fieldType = IconReflect.findField(controllerClass, "controlCenterCallback")?.type
        if (fieldType != null && !fieldType.isInterface && !Modifier.isAbstract(fieldType.modifiers)) {
            return fieldType
        }
        return controllerClass.declaredClasses.firstOrNull { candidate ->
            !candidate.isInterface &&
                !Modifier.isAbstract(candidate.modifiers) &&
                IconReflect.findMethod(candidate, "onExpansionChanged", Float::class.javaPrimitiveType!!) != null
        }
    }

    private fun collectWithReplay(scope: Any, flow: Any?, onValue: (Any?) -> Unit): Any? {
        if (flow == null) return null
        IconReflect.readFlowValue(flow)?.let { initial ->
            runCatching { onValue(initial) }
                .onFailure { Log.w(IconReflect.TAG, "Initial flow replay failed", it) }
        }
        return IconReflect.collectHostFlow(scope, flow, onValue)
    }
}
