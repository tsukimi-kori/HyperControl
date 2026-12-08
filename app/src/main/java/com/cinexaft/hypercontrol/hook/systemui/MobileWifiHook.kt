package com.cinexaft.hypercontrol.hook.systemui

import com.cinexaft.hypercontrol.base.Entry
import com.cinexaft.hypercontrol.base.Entry.State
import com.cinexaft.hypercontrol.base.SettingsHook.Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap

/**
 * Unified cellular network-type visibility hook on `MiuiCellularIconVM`.
 *
 * Coordinates `hide_mobile_type_on_wifi` (slot 10) and `icon_cellular_type_single` (slot 32)
 * through a single host flow gate so standalone network type never falls back to stacked
 * `R.id.mobile_type` on Wi-Fi, during handover/disconnection, or on non-data SIMs, while
 * hiding both stacked and standalone labels cleanly whenever Wi-Fi hiding is active.
 */
internal object MobileWifiHook {
    private const val FLAG_HIDE_ON_WIFI = 1
    private const val FLAG_SINGLE_TYPE = 2

    private const val MODE_PASSTHROUGH = 0
    private const val MODE_HIDE_ALL = 1
    private const val MODE_SINGLE_ONLY = 2

    private var installed = false

    private fun currentConfigMask(): Int =
        (if (State.enabled(10)) FLAG_HIDE_ON_WIFI else 0) or
            (if (State.enabled(32)) FLAG_SINGLE_TYPE else 0)

    fun install(classLoader: ClassLoader) {
        if (installed) return

        val hostFlows = HostFlowPair(classLoader)
        val config = hostFlows.setting(currentConfigMask())
        val modeReducer = hostFlows.reducer { wifi, flags ->
            val mask = (flags as? Number)?.toInt() ?: 0
            val hideOnWifi = (mask and FLAG_HIDE_ON_WIFI) != 0
            val singleMode = (mask and FLAG_SINGLE_TYPE) != 0
            when {
                hideOnWifi && (wifi as? Boolean == true) -> MODE_HIDE_ALL
                singleMode -> MODE_SINGLE_ONLY
                else -> MODE_PASSTHROUGH
            }
        }
        val stackedVisibility = hostFlows.reducer { visible, mode ->
            (visible as? Boolean == true) && ((mode as? Number)?.toInt() == MODE_PASSTHROUGH)
        }
        val orBooleans = hostFlows.reducer { a, b ->
            (a as? Boolean == true) || (b as? Boolean == true)
        }
        val singleEligibleReducer = hostFlows.reducer { blocked, showName ->
            (blocked as? Boolean != true) && (showName as? CharSequence)?.isNotEmpty() == true
        }
        val singleCandidates = hostFlows.reducer { singleVisible, eligible ->
            (if (singleVisible as? Boolean == true) 1 else 0) or
                (if (eligible as? Boolean == true) 2 else 0)
        }
        val singleVisibility = hostFlows.reducer { candidates, mode ->
            val bits = (candidates as? Number)?.toInt() ?: 0
            when ((mode as? Number)?.toInt()) {
                MODE_HIDE_ALL -> false
                MODE_SINGLE_ONLY -> (bits and 2) != 0
                else -> (bits and 1) != 0
            }
        }
        val singleFallbackVisibility = hostFlows.reducer { visible, mode ->
            (visible as? Boolean == true) && ((mode as? Number)?.toInt() != MODE_HIDE_ALL)
        }

        val viewModel = classLoader.loadClass(
            "com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MiuiCellularIconVM"
        )
        val wifiField = findFieldOrNull(viewModel, "wifiAvailable")
        val satelliteField = findFieldOrNull(viewModel, "satelliteVisible")
        val smallRoamField = findFieldOrNull(viewModel, "smallRoamVisible")
        val special5GField = findFieldOrNull(viewModel, "showSpecial5GIcon")
        val showNameField = findFieldOrNull(viewModel, "showName")

        val wifiSources = Collections.synchronizedMap(WeakHashMap<Any, Any>())
        val stackedCache = Collections.synchronizedMap(WeakHashMap<Any, WeakReference<Any>>())
        val singleCache = Collections.synchronizedMap(WeakHashMap<Any, WeakReference<Any>>())

        viewModel.declaredConstructors.forEach { constructor ->
            val index = constructor.parameterTypes.indexOfFirst {
                it.name == "com.android.systemui.statusbar.pipeline.mobile.domain.interactor.MiuiMobileIconInteractor"
            }
            if (index >= 0) Reflect.attach(constructor, { chain ->
                val result = chain.proceed()
                try {
                    val interactor = chain.getArg(index) as Any
                    val source = findFieldOrNull(interactor.javaClass, "wifiAvailable")?.get(interactor)
                        ?: throw IllegalStateException("Wi-Fi flow missing from mobile interactor")
                    wifiSources[chain.thisObject!!] = source
                } catch (error: Throwable) { Reflect.log(error) }
                result
            }, XposedInterface.ExceptionMode.PROTECTIVE)
        }

        fun resolveWifiFlow(model: Any): Any =
            wifiField?.get(model) ?: wifiSources[model]
                ?: throw IllegalStateException("Wi-Fi flow missing from cellular view model")

        val stackedHooker = XposedInterface.Hooker { chain ->
            val result = chain.proceed() ?: return@Hooker null
            stackedCache[result]?.get()?.let { return@Hooker it }
            try {
                val model = chain.thisObject ?: return@Hooker result
                val modeFlow = hostFlows.combine(resolveWifiFlow(model), config.flow, modeReducer)
                hostFlows.distinct(hostFlows.combine(result, modeFlow, stackedVisibility)).also {
                    stackedCache[result] = WeakReference(it)
                }
            } catch (error: Throwable) {
                Reflect.log(error)
                result
            }
        }

        val singleHooker = XposedInterface.Hooker { chain ->
            val result = chain.proceed() ?: return@Hooker null
            singleCache[result]?.get()?.let { return@Hooker it }
            try {
                val model = chain.thisObject ?: return@Hooker result
                val modeFlow = hostFlows.combine(resolveWifiFlow(model), config.flow, modeReducer)
                val satelliteFlow = satelliteField?.get(model)
                val smallRoamFlow = smallRoamField?.get(model)
                val special5GFlow = special5GField?.get(model)
                val showNameFlow = showNameField?.get(model)
                val combined = if (
                    satelliteFlow != null && smallRoamFlow != null &&
                    special5GFlow != null && showNameFlow != null
                ) {
                    // Derive standalone eligibility directly from independent upstream flows so
                    // Wi-Fi connect or data handover never flickers through mobileTypeVisible.
                    val satOrRoam = hostFlows.combine(satelliteFlow, smallRoamFlow, orBooleans)
                    val blocked = hostFlows.combine(satOrRoam, special5GFlow, orBooleans)
                    val eligible = hostFlows.combine(blocked, showNameFlow, singleEligibleReducer)
                    val candidates = hostFlows.combine(result, eligible, singleCandidates)
                    hostFlows.combine(candidates, modeFlow, singleVisibility)
                } else {
                    hostFlows.combine(result, modeFlow, singleFallbackVisibility)
                }
                hostFlows.distinct(combined).also {
                    singleCache[result] = WeakReference(it)
                }
            } catch (error: Throwable) {
                Reflect.log(error)
                result
            }
        }

        var hooked = false
        for ((name, hooker) in arrayOf(
            "getMobileTypeVisible" to stackedHooker,
            "getMobileTypeImageVisible" to stackedHooker,
            "getMobileTypeSingleVisible" to singleHooker,
        )) {
            val method = try { viewModel.getDeclaredMethod(name) }
                catch (_: NoSuchMethodException) { continue }
            Entry.module.deoptimize(method)
            Reflect.hook(method, hooker)
            hooked = true
        }
        if (!hooked) throw NoSuchMethodException("mobile type visibility method not found")
        State.addListener { config.set(currentConfigMask()) }
        installed = true
    }

    private fun findFieldOrNull(owner: Class<*>, name: String): Field? {
        var type: Class<*>? = owner
        while (type != null) {
            try { return type.getDeclaredField(name).apply { isAccessible = true } }
            catch (_: NoSuchFieldException) { type = type.superclass }
        }
        return null
    }
}
