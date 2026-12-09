package com.cinexaft.hypercontrol.hook.systemui.icon

import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** Per-container slot mask requested by the two-line Control Center carrier overlay. */
data class CarrierMask(
    val hideMobile: Boolean = false,
    val hideWifi: Boolean = false,
    val hideAirplane: Boolean = false,
) {
    val active: Boolean get() = hideMobile || hideWifi || hideAirplane

    fun slots(): Set<String> = buildSet {
        if (hideMobile) addAll(CELLULAR_SLOTS)
        if (hideWifi) addAll(WIFI_SLOTS)
        if (hideAirplane) add(SLOT_AIRPLANE)
    }

    companion object {
        val EMPTY = CarrierMask()
        val CELLULAR_SLOTS: Set<String> = setOf("mobile", "demo_mobile", "stacked_mobile")
        val WIFI_SLOTS: Set<String> = setOf("wifi", "demo_wifi")
        const val SLOT_AIRPLANE = "airplane"
    }
}

/**
 * Coordinates IconManager block-list policy, container-local carrier and non-default SIM masks,
 * and the two-row Control Center status icon layout.
 */
object SlotMaskHook {
    private const val UTILS_CLASS = "com.android.systemui.statusbar.phone.MiuiIconManagerUtils"
    private const val ICON_MANAGER_CLASS = "com.android.systemui.statusbar.phone.ui.IconManager"
    private const val ICON_CONTROLLER_CLASS =
        "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl"
    private const val STATUS_BAR_ICON_VIEW_CLASS =
        "com.android.systemui.statusbar.StatusBarIconView"
    private const val CONTAINER_CLASS =
        "com.android.systemui.statusbar.views.MiuiStatusIconContainer"
    private const val STATE_CLASS = "com.android.systemui.statusbar.views.NewStatusIconState"
    private const val MODERN_VIEW_CLASS =
        "com.android.systemui.statusbar.pipeline.shared.ui.view.ModernStatusBarView"
    private const val MODERN_MOBILE_VIEW_CLASS =
        "com.android.systemui.statusbar.pipeline.mobile.ui.view.ModernStatusBarMobileView"
    private const val MODERN_WIFI_VIEW_CLASS =
        "com.android.systemui.statusbar.pipeline.wifi.ui.view.ModernStatusBarWifiView"
    private const val NETWORK_SPEED_CLASS =
        "com.android.systemui.statusbar.views.NetworkSpeedView"
    private const val CONTROL_CENTER_ROW_CLASS =
        "com.android.systemui.controlcenter.phone.widget.ControlCenterStatusBarIcon"
    private const val CONTROL_CENTER_FAKE_ROW_CLASS =
        "com.android.systemui.controlcenter.phone.widget.ControlCenterFakeStatusIcons"

    private const val LAYOUT_FROM_STATUS_BAR = 0
    private const val LAYOUT_FROM_KEYGUARD = 1
    private const val LAYOUT_FROM_CC_COLLAPSED = 5
    private const val VISIBLE_STATE_ICON = 0
    private const val VISIBLE_STATE_HIDDEN = 2
    private const val IN_ISLAND_STATE_NONE = 20
    private const val CLIP_OWNER_TWO_LINE = 1
    private const val CLIP_OWNER_CELLULAR_TYPE = 2
    private const val MIN_CARRIER_ROW_DP = 96f

    private class ClipState(
        val clipChildren: Boolean,
        val clipToPadding: Boolean,
        var owners: Int,
    )

    private data class ManagerState(
        var pristine: List<String>,
        var lastApplied: List<String>? = null,
    )

    private data class ContainerState(
        var hostIgnored: List<String>,
        var lastApplied: List<String>? = null,
        val nativeVisibleStates: WeakHashMap<View, Int> = WeakHashMap(),
    )

    private data class RefreshContext(val manager: Any, val minimalism: Boolean)

    private data class HostRowStateAccess(
        val layoutStates: Field,
        val view: Field,
        val visibleState: Field,
        val hiddenBySpace: Field,
        val inIslandState: Field,
        val gone: Field,
        val translationX: Field,
        val layoutTranslationX: Field,
    )

    /** Retains the latest host View.visibility request while a mask owns the view. */
    private class NativeViewVisibilityMask(private val hiddenVisibility: Int) {
        private val hostRequests = WeakHashMap<View, Int>()

        fun hostRequest(view: View, visibility: Int, masked: Boolean): Int {
            if (!masked) {
                hostRequests.remove(view)
                return visibility
            }
            hostRequests[view] = visibility
            return hiddenVisibility
        }

        fun reconcile(view: View, visibility: Int, masked: Boolean): Int {
            if (!masked) return hostRequests.remove(view) ?: visibility
            if (!hostRequests.containsKey(view)) hostRequests[view] = visibility
            return hiddenVisibility
        }
    }

    private val stateLock = Any()
    private val managerStates = WeakHashMap<Any, ManagerState>()
    private val pristineLists = IdentityHashMap<Any, List<String>>()
    private val containerStates = WeakHashMap<ViewGroup, ContainerState>()
    private val carrierMasks = WeakHashMap<ViewGroup, CarrierMask>()
    private val clipStates = WeakHashMap<ViewGroup, ClipState>()
    private val rowLayoutOwners = WeakHashMap<ViewGroup, Boolean>()
    private val maskedViews = WeakHashMap<View, Boolean>()
    private val lastRestoredOverflow = WeakHashMap<ViewGroup, Set<String>>()
    private val nativeViewVisibility = NativeViewVisibilityMask(View.GONE)

    private val refreshContexts = ThreadLocal<ArrayList<RefreshContext>>()
    private val activeHostLayouts = ThreadLocal<ArrayDeque<ViewGroup>>()

    private val missingMethod = Any()
    private val slotGetterCache = ConcurrentHashMap<Class<*>, Any>()
    private val iconVisibleCache = ConcurrentHashMap<Class<*>, Any>()
    private val iconBlockedCache = ConcurrentHashMap<Class<*>, Any>()
    private val removeFlagCache = ConcurrentHashMap<Class<*>, Any>()
    private val networkSpeedWidthCache = ConcurrentHashMap<Class<*>, Any>()

    private val networkVisibilityMethods = LinkedHashMap<Class<*>, Method>()

    @Volatile
    private var snapshot: IconTunerSnapshot = IconTunerSnapshot.current()

    @Volatile
    private var cachedNonDefaultSubIds: Set<Int> = emptySet()

    @Volatile
    private var anyViewMaskActive: Boolean = false

    @Volatile
    private var hasMaskedViews: Boolean = false

    @Volatile
    private var iconSpacingDimenId: Int = -1

    private var applyingNativeVisibility = false
    private var applyingNativeViewVisibility = false

    private var setBlockListMethod: Method? = null
    private var ignoredSlotsField: Field? = null
    private var layoutFromField: Field? = null
    private var mobileViewClass: Class<*>? = null
    private var wifiViewClass: Class<*>? = null

    fun install(loader: ClassLoader) {
        snapshot = IconTunerSnapshot.current()
        cachedNonDefaultSubIds = MobileSignalHub.current.nonDefaultHiddenIds()
        updateMaskFastFlags()

        registerHostLists(loader)
        hookIconManager(loader)
        hookModernNetworkViews(loader)
        hookViewVisibility()
        hookStatusIconContainer(loader)

        MobileSignalHub.subscribe { state ->
            val nextNonDefault = state.nonDefaultHiddenIds()
            if (nextNonDefault == cachedNonDefaultSubIds) return@subscribe
            cachedNonDefaultSubIds = nextNonDefault
            IconReflect.runOnMain {
                if (snapshot.hideNonDefaultSimInStatusBar || hasMaskedViews) {
                    refreshMobileVisibilityOnMain()
                }
            }
        }
    }

    fun onConfigChanged(prev: IconTunerSnapshot, next: IconTunerSnapshot) {
        snapshot = next
        cachedNonDefaultSubIds = MobileSignalHub.current.nonDefaultHiddenIds()
        IconReflect.runOnMain {
            updateMaskFastFlags()
            if (prev.twoLineEnabled != next.twoLineEnabled) {
                republishIconLists()
            }
            if (prev.twoLineEnabled && !next.twoLineEnabled) {
                restoreClipping(CLIP_OWNER_TWO_LINE)
            }
            if (prev.cellularTypeSingle && !next.cellularTypeSingle) {
                restoreClipping(CLIP_OWNER_CELLULAR_TYPE)
            }
            refreshContainersOnMain()
        }
    }

    fun setCarrierMask(container: ViewGroup, mask: CarrierMask) {
        IconReflect.runOnMain {
            val previous = carrierMasks[container] ?: CarrierMask.EMPTY
            if (mask.active) {
                carrierMasks[container] = mask
            } else {
                carrierMasks.remove(container)
            }
            updateMaskFastFlags()
            val state = synchronized(stateLock) {
                containerStates[container] ?: run {
                    val ignored = ignoredSlotsField?.get(container) as? List<*> ?: emptyList<Any>()
                    ContainerState(stableStrings(ignored)).also { containerStates[container] = it }
                }
            }
            val base = blockedForContainer(container, state.hostIgnored)
            state.lastApplied = base
            restoreIgnoredSlots(container, base)
            hideNativeNetworkChildren(container)
            if (previous != mask) {
                container.requestLayout()
            }
        }
    }

    fun republishIconLists() {
        IconReflect.runOnMain {
            val method = setBlockListMethod
            if (method != null) {
                val pending = synchronized(stateLock) {
                    managerStates.entries.map { (manager, state) ->
                        manager to ArrayList(state.pristine)
                    }
                }
                for ((manager, pristine) in pending) {
                    try {
                        method.invoke(manager, pristine)
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "Failed to republish IconManager block list", error)
                    }
                }
            }
            refreshContainersOnMain()
        }
    }

    private fun disableClipping(container: ViewGroup, owner: Int) {
        val existing = clipStates[container]
        if (existing == null) {
            clipStates[container] = ClipState(container.clipChildren, container.clipToPadding, owner)
        } else {
            existing.owners = existing.owners or owner
        }
        container.clipChildren = false
        container.clipToPadding = false
    }

    private fun disableClippingForCellularType(container: ViewGroup) {
        disableClipping(container, CLIP_OWNER_CELLULAR_TYPE)
    }

    // region IconManager policy

    private fun registerHostLists(loader: ClassLoader) {
        val utilsClass = IconReflect.loadClass(loader, UTILS_CLASS) ?: return
        captureStaticList(utilsClass, "RIGHT_BLOCK_LIST")
        captureStaticList(utilsClass, "CONTROL_CENTER_BLOCK_LIST")
    }

    private fun captureStaticList(owner: Class<*>, fieldName: String) {
        try {
            val field = IconReflect.findField(owner, fieldName) ?: return
            val list = field.get(null) as? List<*> ?: return
            synchronized(stateLock) {
                pristineLists.putIfAbsent(list, stableStrings(list))
            }
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "Failed to capture $UTILS_CLASS#$fieldName", error)
        }
    }

    private fun hookIconManager(loader: ClassLoader) {
        val managerClass = IconReflect.loadClass(loader, ICON_MANAGER_CLASS) ?: return
        val setBlockList = IconReflect.findMethod(managerClass, "setBlockList", 1)
        if (setBlockList != null) {
            setBlockListMethod = setBlockList
            IconReflect.hookMethod(setBlockList) { chain ->
                val manager = chain.thisObject ?: return@hookMethod chain.proceed()
                val incoming = chain.getArg(0) as? List<*> ?: return@hookMethod chain.proceed()
                val merged = computeManagerBlockList(manager, incoming)
                chain.proceed(arrayOf<Any>(ArrayList(merged)))
            }
        }

        val addHolder = IconReflect.findMethod(managerClass, "addHolder", 4)
        if (addHolder != null) {
            IconReflect.hookMethod(addHolder) { chain ->
                val manager = chain.thisObject ?: return@hookMethod chain.proceed()
                val blocked = chain.getArg(2) as? Boolean ?: return@hookMethod chain.proceed()
                val resolved = finalBlocked(manager, blocked, minimalism = false)
                if (resolved == blocked) {
                    chain.proceed()
                } else {
                    val args = chain.args.toTypedArray()
                    args[2] = resolved
                    chain.proceed(args)
                }
            }
        }

        val controllerClass = IconReflect.loadClass(loader, ICON_CONTROLLER_CLASS) ?: return
        val minimalismField = IconReflect.findField(controllerClass, "mMinimalismModeController")
        val minimalismMethod = minimalismField?.type?.let { type ->
            IconReflect.findMethod(type, "isMininalismModeOn", 0)
        }
        val refreshGroup = IconReflect.findMethod(controllerClass, "refreshIconGroup", 1)
        if (refreshGroup != null && minimalismField != null && minimalismMethod != null) {
            IconReflect.hookMethod(refreshGroup) { chain ->
                val manager = chain.getArg(0) ?: return@hookMethod chain.proceed()
                val minimalism = try {
                    minimalismMethod.invoke(minimalismField.get(chain.thisObject)) as? Boolean
                } catch (_: Throwable) {
                    null
                } ?: true
                val stack = refreshContexts.get() ?: ArrayList<RefreshContext>().also {
                    refreshContexts.set(it)
                }
                stack.add(RefreshContext(manager, minimalism))
                try {
                    chain.proceed()
                } finally {
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    if (stack.isEmpty()) refreshContexts.remove()
                }
            }
        }

        val iconViewClass = IconReflect.loadClass(loader, STATUS_BAR_ICON_VIEW_CLASS) ?: return
        val setBlocked = IconReflect.findMethod(iconViewClass, "setBlocked", 1)
        if (setBlocked != null) {
            IconReflect.hookMethod(setBlocked) { chain ->
                val context = refreshContexts.get()?.lastOrNull()
                    ?: return@hookMethod chain.proceed()
                val blocked = chain.getArg(0) as? Boolean ?: return@hookMethod chain.proceed()
                val resolved = finalBlocked(context.manager, blocked, context.minimalism)
                if (resolved == blocked) {
                    chain.proceed()
                } else {
                    chain.proceed(arrayOf<Any>(resolved))
                }
            }
        }
    }

    private fun computeManagerBlockList(manager: Any, incoming: List<*>): List<String> {
        val incomingStrings = stableStrings(incoming)
        val location = readLocation(manager)
        return synchronized(stateLock) {
            val knownPristine = pristineLists[incoming]
            val state = managerStates[manager] ?: ManagerState(
                pristine = knownPristine ?: incomingStrings,
            ).also { managerStates[manager] = it }
            val resolvedPristine = knownPristine
                ?: if (state.lastApplied == incomingStrings) state.pristine else incomingStrings
            state.pristine = resolvedPristine
            val merged = if (usesTwoLineControlCenterPolicy(location)) emptyList() else resolvedPristine
            state.lastApplied = merged
            merged
        }
    }

    private fun finalBlocked(manager: Any, hostBlocked: Boolean, minimalism: Boolean): Boolean {
        if (minimalism) return hostBlocked
        return if (usesTwoLineControlCenterPolicy(readLocation(manager))) false else hostBlocked
    }

    private fun usesTwoLineControlCenterPolicy(location: String?): Boolean =
        IconSlotPolicy.ownsTwoLineControlCenterRow(location) &&
            ControlCenterHeaderHook.twoLineConfigured()

    private fun readLocation(manager: Any): String? =
        IconReflect.getField(manager, "mLocation")?.toString()

    // endregion

    // region Non-default SIM visibility + CarrierMask

    private fun hookModernNetworkViews(loader: ClassLoader) {
        val intType = Int::class.javaPrimitiveType!!
        val boolType = Boolean::class.javaPrimitiveType!!

        networkVisibilityMethods.clear()
        for (className in listOf(MODERN_MOBILE_VIEW_CLASS, MODERN_VIEW_CLASS)) {
            val type = IconReflect.loadClass(loader, className) ?: continue
            if (className == MODERN_MOBILE_VIEW_CLASS) mobileViewClass = type
            val method = IconReflect.findMethod(type, "setVisibleState", intType, boolType)
                ?.takeIf { it.declaringClass == type } ?: continue
            networkVisibilityMethods[type] = method
            IconReflect.hookMethod(method) { chain ->
                val view = chain.thisObject as? View ?: return@hookMethod chain.proceed()
                val container = view.parent as? ViewGroup ?: return@hookMethod chain.proceed()
                val slot = IconReflect.getField(view, "slot") as? String ?: slotOf(view)
                if (slot != null && shouldMaskChild(container, view, slot)) {
                    val requestedState = chain.getArg(0) as? Int ?: return@hookMethod chain.proceed()
                    if (!applyingNativeVisibility && requestedState != VISIBLE_STATE_HIDDEN) {
                        val state = ensureContainerState(container)
                        state?.nativeVisibleStates?.set(view, requestedState)
                    }
                    val args = chain.args.toTypedArray()
                    args[0] = VISIBLE_STATE_HIDDEN
                    chain.proceed(args)
                } else {
                    chain.proceed()
                }
            }
        }

        val modernViewClass = IconReflect.loadClass(loader, MODERN_VIEW_CLASS)
        val isIconVisible = modernViewClass?.let { IconReflect.findMethod(it, "isIconVisible", 0) }
            ?.takeIf { it.returnType == boolType }
        if (isIconVisible != null) {
            IconReflect.hookMethod(isIconVisible) { chain ->
                val view = chain.thisObject as? View ?: return@hookMethod chain.proceed()
                if (mobileRowMasked(view)) false else chain.proceed()
            }
        }

        wifiViewClass = IconReflect.loadClass(loader, MODERN_WIFI_VIEW_CLASS)
    }

    /** MIUI's modern mobile/Wi-Fi binders write View.visibility independently of visibleState. */
    private fun hookViewVisibility() {
        val setVisibility = IconReflect.findMethod(
            View::class.java,
            "setVisibility",
            Int::class.javaPrimitiveType!!,
        ) ?: return
        IconReflect.hookMethod(setVisibility) { chain ->
            if (applyingNativeViewVisibility) return@hookMethod chain.proceed()
            val view = chain.thisObject
            if (view !is ViewGroup) return@hookMethod chain.proceed()
            if (!hasMaskedViews && !anyViewMaskActive) return@hookMethod chain.proceed()
            if (Looper.myLooper() != Looper.getMainLooper()) return@hookMethod chain.proceed()
            val isTrackedTarget = mobileViewClass?.isInstance(view) == true ||
                wifiViewClass?.isInstance(view) == true ||
                maskedViews.containsKey(view)
            if (!isTrackedTarget) return@hookMethod chain.proceed()

            val requested = chain.getArg(0) as? Int ?: return@hookMethod chain.proceed()
            val container = view.parent as? ViewGroup
            val slot = if (container != null) slotOf(view) else null
            val masked = container != null && slot != null && shouldMaskChild(container, view, slot)
            if (masked) ensureContainerState(container)
            updateMaskedViewTracking(view, masked)
            val resolved = nativeViewVisibility.hostRequest(view, requested, masked)
            if (resolved == requested) chain.proceed() else chain.proceed(arrayOf<Any>(resolved))
        }
    }

    private fun shouldMaskChild(container: ViewGroup, view: View, slot: String): Boolean =
        slot in carrierMaskSlotsFor(container) || mobileRowMasked(view)

    private fun mobileRowMasked(view: View): Boolean {
        if (mobileViewClass?.isInstance(view) != true) return false
        if (!snapshot.hideNonDefaultSimInStatusBar) return false
        val container = view.parent as? ViewGroup ?: return false
        if (!isStatusBarSurface(container)) return false
        val subId = IconReflect.getField(view, "subId") as? Int ?: return false
        return subId in cachedNonDefaultSubIds
    }

    private fun isStatusBarSurface(container: ViewGroup): Boolean {
        val layoutFrom = readLayoutFrom(container)
        return layoutFrom == LAYOUT_FROM_STATUS_BAR ||
            layoutFrom == LAYOUT_FROM_KEYGUARD ||
            layoutFrom == LAYOUT_FROM_CC_COLLAPSED
    }

    private fun updateMaskFastFlags() {
        anyViewMaskActive = snapshot.hideNonDefaultSimInStatusBar || carrierMasks.isNotEmpty()
    }

    private fun updateMaskedViewTracking(view: View, masked: Boolean) {
        if (masked) {
            maskedViews[view] = java.lang.Boolean.TRUE
            hasMaskedViews = true
        } else if (maskedViews.remove(view) != null) {
            hasMaskedViews = maskedViews.isNotEmpty()
        }
    }

    private fun reconcileNativeVisibility(view: View, masked: Boolean) {
        val isNetworkView = mobileViewClass?.isInstance(view) == true ||
            wifiViewClass?.isInstance(view) == true
        if (!isNetworkView && !maskedViews.containsKey(view)) return
        updateMaskedViewTracking(view, masked)
        val visibility = nativeViewVisibility.reconcile(view, view.visibility, masked)
        if (view.visibility == visibility) return
        applyingNativeViewVisibility = true
        try {
            view.visibility = visibility
        } finally {
            applyingNativeViewVisibility = false
        }
    }

    private fun hideNativeNetworkChildren(container: ViewGroup) {
        val state = ensureContainerState(container) ?: return
        val hostBlocked = state.lastApplied ?: blockedForContainer(container, state.hostIgnored)
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            val slot = slotOf(child) ?: continue
            val masked = shouldMaskChild(container, child, slot)
            reconcileNativeVisibility(child, masked)
            val method = networkVisibilityMethods.entries.firstOrNull { it.key.isInstance(child) }?.value
                ?: continue
            if (masked) {
                if (!state.nativeVisibleStates.containsKey(child)) {
                    readNativeVisibleState(child)?.let { state.nativeVisibleStates[child] = it }
                }
                if (state.nativeVisibleStates.containsKey(child)) {
                    invokeNativeVisibleState(method, child, VISIBLE_STATE_HIDDEN)
                }
            } else if (slot in hostBlocked) {
                state.nativeVisibleStates.remove(child)
                invokeNativeVisibleState(method, child, VISIBLE_STATE_HIDDEN)
            } else {
                val previous = state.nativeVisibleStates.remove(child) ?: continue
                invokeNativeVisibleState(method, child, previous)
            }
        }
    }

    private fun readNativeVisibleState(view: View): Int? =
        IconReflect.getField(view, "iconVisibleState") as? Int

    private fun invokeNativeVisibleState(method: Method, view: View, targetState: Int) {
        if (readNativeVisibleState(view) == targetState) return
        val previous = applyingNativeVisibility
        applyingNativeVisibility = true
        try {
            method.invoke(view, targetState, false)
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "Failed to update modern network visibleState", error)
        } finally {
            applyingNativeVisibility = previous
        }
    }

    private fun refreshMobileVisibilityOnMain() {
        val tracked = synchronized(stateLock) { containerStates.keys.toList() }
        for (container in tracked) {
            try {
                hideNativeNetworkChildren(container)
                container.requestLayout()
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Failed to refresh mobile visibility", error)
            }
        }
    }

    private fun refreshContainersOnMain() {
        val tracked = synchronized(stateLock) { containerStates.entries.map { it.key to it.value } }
        for ((container, state) in tracked) {
            try {
                val merged = blockedForContainer(container, state.hostIgnored)
                if (merged != state.lastApplied) {
                    state.lastApplied = merged
                    restoreIgnoredSlots(container, merged)
                }
                hideNativeNetworkChildren(container)
                if (!ownsTwoLineLayout(container) && isControlCenterContainer(container)) {
                    clearCarrierRowSlack(container)
                }
                container.requestLayout()
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Failed to refresh status icon container", error)
            }
        }
        val extraOwners = rowLayoutOwners.keys.toList()
        for (owner in extraOwners) {
            if (!ownsTwoLineLayout(owner)) {
                rowLayoutOwners.remove(owner)
                if (isControlCenterContainer(owner)) clearCarrierRowSlack(owner)
                owner.requestLayout()
            }
        }
    }

    private fun restoreClipping(owner: Int) {
        val iterator = clipStates.entries.iterator()
        while (iterator.hasNext()) {
            val (group, state) = iterator.next()
            state.owners = state.owners and owner.inv()
            if (state.owners == 0) {
                if (!group.clipChildren) group.clipChildren = state.clipChildren
                if (!group.clipToPadding) group.clipToPadding = state.clipToPadding
                iterator.remove()
            }
        }
    }

    // endregion

    // region MiuiStatusIconContainer & two-row Control Center layout

    private fun hookStatusIconContainer(loader: ClassLoader) {
        val containerClass = IconReflect.loadClass(loader, CONTAINER_CLASS) ?: return
        ignoredSlotsField = IconReflect.findField(containerClass, "ignoredSlots")
        layoutFromField = IconReflect.findField(containerClass, "_layoutFrom")
        if (ignoredSlotsField == null) {
            Log.w(IconReflect.TAG, "Missing $CONTAINER_CLASS#ignoredSlots")
            return
        }

        hookIgnoredSlotMethod(containerClass, "setIgnoredSlots")
        hookIgnoredSlotMethod(containerClass, "addIgnoredSlots")

        val onViewAdded = IconReflect.findMethod(containerClass, "onViewAdded", View::class.java)
        if (onViewAdded != null) {
            IconReflect.hookMethod(onViewAdded) { chain ->
                val result = chain.proceed()
                val container = chain.thisObject as? ViewGroup
                if (container != null) hideNativeNetworkChildren(container)
                result
            }
        }

        hookTwoLineHostState(loader, containerClass)

        val onLayout = IconReflect.findMethod(containerClass, "onLayout", 5)
        if (onLayout != null) {
            IconReflect.hookMethod(onLayout) { chain ->
                val container = chain.thisObject as? ViewGroup ?: return@hookMethod chain.proceed()
                hideNativeNetworkChildren(container)
                val pushed = if (ownsTwoLineLayout(container)) {
                    val stack = activeHostLayouts.get() ?: ArrayDeque<ViewGroup>().also {
                        activeHostLayouts.set(it)
                    }
                    stack.addLast(container)
                    rowLayoutOwners[container] = true
                    true
                } else {
                    if (container.javaClass.name == CONTAINER_CLASS && isControlCenterContainer(container)) {
                        try {
                            clearCarrierRowSlack(container)
                        } catch (error: Throwable) {
                            Log.w(IconReflect.TAG, "Failed to clear carrier row slack", error)
                        }
                    }
                    false
                }
                val result = try {
                    chain.proceed()
                } finally {
                    if (pushed) {
                        val active = activeHostLayouts.get()
                        if (active?.peekLast() === container) active.removeLast()
                        if (active?.isEmpty() == true) activeHostLayouts.remove()
                    }
                }
                CellularTypeHook.onContainerLayout(container, ::disableClippingForCellularType)
                result
            }
        }
    }

    private val inSetIgnoredSlots = ThreadLocal<Boolean>()

    private fun hookIgnoredSlotMethod(containerClass: Class<*>, methodName: String) {
        val method = IconReflect.findMethod(containerClass, methodName, 1) ?: return
        val isAdd = methodName == "addIgnoredSlots"
        IconReflect.hookMethod(method) { chain ->
            if (isAdd && inSetIgnoredSlots.get() == true) return@hookMethod chain.proceed()
            val container = chain.thisObject as? ViewGroup ?: return@hookMethod chain.proceed()
            val incoming = chain.getArg(0) as? List<*> ?: return@hookMethod chain.proceed()
            val state = if (isAdd) {
                val existing = containerStates[container]
                if (existing != null) {
                    val incomingStrings = incoming.mapNotNull { it as? String }
                    existing.hostIgnored = (existing.hostIgnored + incomingStrings).distinct()
                    existing
                } else {
                    captureContainerState(container, incoming)
                }
            } else {
                captureContainerState(container, incoming)
            }
            val merged = blockedForContainer(container, state.hostIgnored)
            state.lastApplied = merged
            val effective = (merged + carrierMaskSlotsFor(container)).distinct()
            if (!isAdd) inSetIgnoredSlots.set(true)
            val result = try {
                chain.proceed(arrayOf<Any>(ArrayList(effective)))
            } finally {
                if (!isAdd) inSetIgnoredSlots.remove()
            }
            restoreIgnoredSlots(container, merged)
            result
        }
    }

    /** The host computes overflow just before enableAnimation$1() and applies states right after. */
    private fun hookTwoLineHostState(loader: ClassLoader, containerClass: Class<*>) {
        val stateClass = IconReflect.loadClass(loader, STATE_CLASS) ?: return
        val layoutStates = IconReflect.findField(containerClass, "layoutStates") ?: return
        val view = IconReflect.findField(stateClass, "view") ?: return
        val visibleState = IconReflect.findField(stateClass, "visibleState") ?: return
        val hiddenBySpace = IconReflect.findField(stateClass, "hiddenBySpace") ?: return
        val inIslandState = IconReflect.findField(stateClass, "inIslandState") ?: return
        val gone = IconReflect.findField(stateClass, "gone") ?: return
        val translationX = IconReflect.findField(stateClass, "translationX") ?: return
        val layoutTranslationX = IconReflect.findField(stateClass, "layoutTranslationX") ?: return
        val access = HostRowStateAccess(
            layoutStates, view, visibleState, hiddenBySpace,
            inIslandState, gone, translationX, layoutTranslationX,
        )

        val enableAnimation = IconReflect.findMethod(containerClass, "enableAnimation\$1", 0)
            ?: return
        IconReflect.hookMethod(enableAnimation) { chain ->
            val result = chain.proceed()
            val container = chain.thisObject as? ViewGroup ?: return@hookMethod result
            if (activeHostLayouts.get()?.peekLast() !== container) return@hookMethod result
            try {
                restoreTwoLineOverflowStates(container, access)
                prepareControlCenterRows(container, access)
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Two-row Control Center layout failed", error)
            }
            result
        }
    }

    private fun ownsTwoLineLayout(container: ViewGroup): Boolean {
        if (container.javaClass.name != CONTAINER_CLASS ||
            !ControlCenterHeaderHook.secondRowStatusIconsEnabled(container.context)
        ) {
            return false
        }
        val layoutFrom = readLayoutFrom(container) ?: return false
        return IconSlotPolicy.ownsTwoLineControlCenterRow(layoutFrom) &&
            isControlCenterContainer(container) &&
            controlCenterRowGeometry(container)?.rowCount == 2
    }

    private fun restoreTwoLineOverflowStates(container: ViewGroup, access: HostRowStateAccess) {
        val states = access.layoutStates.get(container) as? List<*> ?: return
        val ignored = ignoredSlotsField?.get(container) as? List<*> ?: return
        val restoredSlots = LinkedHashSet<String>()
        for (raw in states) {
            val state = raw ?: continue
            if (access.visibleState.getInt(state) != VISIBLE_STATE_HIDDEN ||
                !access.hiddenBySpace.getBoolean(state)
            ) {
                continue
            }
            val view = access.view.get(state) as? View ?: continue
            if (view.parent !== container || view.visibility == View.GONE) continue
            val slot = slotOf(view) ?: continue
            val iconVisible = invokeCachedBoolean(iconVisibleCache, view, "isIconVisible") ?: continue
            val iconBlocked = invokeCachedBoolean(iconBlockedCache, view, "isIconBlocked") ?: continue
            val removing = invokeCachedBoolean(removeFlagCache, view, "getRemoveFlag") ?: continue
            if (access.inIslandState.getInt(state) == IN_ISLAND_STATE_NONE &&
                iconVisible && !iconBlocked && slot !in ignored && !removing &&
                !access.gone.getBoolean(state)
            ) {
                access.visibleState.setInt(state, VISIBLE_STATE_ICON)
                access.hiddenBySpace.setBoolean(state, false)
                restoredSlots += slot
            }
        }
        if (lastRestoredOverflow[container] != restoredSlots) {
            lastRestoredOverflow[container] = restoredSlots
        }
    }

    private fun prepareControlCenterRows(container: ViewGroup, access: HostRowStateAccess) {
        if (!ownsTwoLineLayout(container) || container.height <= 0) return
        val geometry = controlCenterRowGeometry(container) ?: return
        val battery = effectiveBattery(container) ?: return
        val rtl = container.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val spacing = iconSpacingPx(container)
        val anchors = TwoRowIconLayout.anchors(
            batteryLeft = battery.left - container.left,
            batteryRight = battery.right - container.left,
            batteryTop = battery.top - container.top,
            batteryBottom = battery.bottom - container.top,
            rowSpacingPx = geometry.rowSpacingPx,
            iconGapPx = spacing,
            rtl = rtl,
        )

        val states = access.layoutStates.get(container) as? List<*> ?: return
        val nativeStates = IdentityHashMap<View, Any>()
        for (raw in states) {
            val state = raw ?: continue
            val view = access.view.get(state) as? View ?: continue
            if (view.parent === container) nativeStates[view] = state
        }

        val items = ArrayList<TwoRowItem>()
        val children = HashMap<Int, Pair<View, Any>>()
        for (index in 0 until container.childCount) {
            val view = container.getChildAt(index)
            val slot = slotOf(view) ?: continue
            val state = nativeStates[view] ?: continue
            if (access.gone.getBoolean(state) ||
                access.visibleState.getInt(state) != VISIBLE_STATE_ICON ||
                !isHostLayoutVisible(view, slot, container)
            ) {
                continue
            }
            if (invokeCachedBoolean(removeFlagCache, view, "getRemoveFlag") == true) continue
            // All controllable status icons sit on row 2 when two-line carrier is enabled.
            items += TwoRowItem(
                index = index,
                width = occupiedWidth(view),
                height = view.height,
            )
            children[index] = view to state
        }

        val lowerLimitX = computeLowerRowLimitX(container, anchors, spacing, rtl)
        val layoutResult = TwoRowIconLayout.positions(items, anchors, spacing, rtl, lowerLimitX)
        disableClipping(container, CLIP_OWNER_TWO_LINE)
        var parent = container.parent as? ViewGroup
        while (parent != null) {
            disableClipping(parent, CLIP_OWNER_TWO_LINE)
            if (parent.javaClass.name == CONTROL_CENTER_ROW_CLASS) break
            parent = parent.parent as? ViewGroup
        }

        for (overflowIndex in layoutResult.overflowIndices) {
            val (_, state) = children.getValue(overflowIndex)
            access.visibleState.setInt(state, VISIBLE_STATE_HIDDEN)
            access.hiddenBySpace.setBoolean(state, true)
        }
        for (placement in layoutResult.placements) {
            val (view, state) = children.getValue(placement.index)
            access.translationX.setFloat(state, placement.left)
            access.layoutTranslationX.setFloat(state, placement.left)
            view.layout(view.left, placement.top, view.right, placement.bottom)
        }
        publishCarrierRowSlack(container, layoutResult)
    }

    private fun computeLowerRowLimitX(
        container: ViewGroup,
        anchors: TwoRowAnchors,
        spacing: Float,
        rtl: Boolean,
    ): Float {
        val carrier = controlCenterCarrier(container)?.first
        val carrierParent = carrier?.parent as? ViewGroup
        val offset = if (carrierParent != null) leftWithin(container, carrierParent) else null
        if (carrier == null || offset == null || carrier.width <= 0) {
            return if (rtl) container.width.toFloat() else 0f
        }
        return if (rtl) {
            val carrierLeft = (carrier.left - offset).toFloat()
            if (carrierLeft > anchors.lowerRightX) carrierLeft - spacing else container.width.toFloat()
        } else {
            val minCarrierWidth = minOf(
                carrier.width,
                (MIN_CARRIER_ROW_DP * container.resources.displayMetrics.density).roundToInt(),
            ).coerceAtLeast(0)
            (carrier.left - offset + minCarrierWidth + spacing).toFloat()
        }
    }

    private fun publishCarrierRowSlack(
        container: ViewGroup,
        layoutResult: TwoRowLayoutResult,
    ) {
        val (carrier, realRow) = controlCenterCarrier(container) ?: return
        if (!realRow) return
        if (container.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            CarrierTwoLineHook.updateRowSlack(carrier, 0, 0)
            return
        }
        val carrierParent = carrier.parent as? ViewGroup ?: return
        val offset = leftWithin(container, carrierParent) ?: run {
            CarrierTwoLineHook.updateRowSlack(carrier, 0, 0)
            return
        }
        val upperSlack = (offset + layoutResult.upperLeftX - carrier.right).toInt()
        val lowerSlack = (offset + layoutResult.lowerLeftX - carrier.right).toInt()
        CarrierTwoLineHook.updateRowSlack(carrier, upperSlack, lowerSlack)
    }

    private fun clearCarrierRowSlack(container: ViewGroup) {
        val (carrier, realRow) = controlCenterCarrier(container) ?: return
        if (realRow) CarrierTwoLineHook.updateRowSlack(carrier, 0, 0)
    }

    // endregion

    // region Container & view helpers

    private fun captureContainerState(container: ViewGroup, incoming: List<*>): ContainerState {
        val incomingStrings = stableStrings(incoming)
        synchronized(stateLock) {
            val existing = containerStates[container]
            val masks = carrierMaskSlotsFor(container)
            val host = pristineLists[incoming] ?: run {
                val echoedOwnList = existing != null && (
                    existing.lastApplied == incomingStrings ||
                        (masks.isNotEmpty() &&
                            (existing.lastApplied.orEmpty() + masks).distinct() == incomingStrings)
                    )
                if (echoedOwnList) existing.hostIgnored else incomingStrings
            }
            return (existing ?: ContainerState(host)).also {
                it.hostIgnored = host
                containerStates[container] = it
            }
        }
    }

    private fun ensureContainerState(container: ViewGroup): ContainerState? {
        synchronized(stateLock) {
            containerStates[container]?.let { return it }
        }
        val ignored = try {
            ignoredSlotsField?.get(container) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return null
        return captureContainerState(container, ignored)
    }

    private fun blockedForContainer(container: ViewGroup, hostIgnored: List<String>): List<String> {
        val layoutFrom = readLayoutFrom(container)
        return if (layoutFrom != null &&
            IconSlotPolicy.ownsTwoLineControlCenterRow(layoutFrom) &&
            ControlCenterHeaderHook.twoLineConfigured()
        ) {
            emptyList()
        } else {
            hostIgnored
        }
    }

    private fun carrierMaskSlotsFor(container: ViewGroup): Set<String> =
        carrierMasks[container]?.slots().orEmpty()

    private fun restoreIgnoredSlots(container: ViewGroup, baseValues: List<String>) {
        IconReflect.runOnMain {
            try {
                @Suppress("UNCHECKED_CAST")
                val ignored = ignoredSlotsField?.get(container) as? MutableList<Any?> ?: return@runOnMain
                ignored.clear()
                ignored.addAll((baseValues + carrierMaskSlotsFor(container)).distinct())
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Failed to update ignoredSlots", error)
            }
        }
    }

    private fun readLayoutFrom(container: ViewGroup): Int? = try {
        layoutFromField?.getInt(container)
    } catch (_: Throwable) {
        null
    }

    private fun isControlCenterContainer(container: View): Boolean {
        var parent = container.parent as? View
        while (parent != null) {
            val name = parent.javaClass.name
            if (name == CONTROL_CENTER_ROW_CLASS || name == CONTROL_CENTER_FAKE_ROW_CLASS) {
                return true
            }
            parent = parent.parent as? View
        }
        return false
    }

    private fun controlCenterRowGeometry(container: ViewGroup): CarrierRowGeometry? =
        controlCenterCarrier(container)?.first?.let { CarrierTwoLineHook.rowGeometry(it) }

    private fun controlCenterCarrier(container: ViewGroup): Pair<ViewGroup, Boolean>? {
        var rowRoot = container.parent as? ViewGroup
        while (rowRoot != null &&
            rowRoot.javaClass.name != CONTROL_CENTER_ROW_CLASS &&
            rowRoot.javaClass.name != CONTROL_CENTER_FAKE_ROW_CLASS
        ) {
            rowRoot = rowRoot.parent as? ViewGroup
        }
        val header = rowRoot?.parent as? ViewGroup ?: return null
        val carrierId = IconReflect.idOf(header.resources, "normal_control_center_carrier_layout")
        if (carrierId == 0) return null
        val carrier = header.findViewById<View>(carrierId) as? ViewGroup ?: return null
        return carrier to (rowRoot.javaClass.name == CONTROL_CENTER_ROW_CLASS)
    }

    private fun effectiveBattery(container: ViewGroup): View? {
        val parent = container.parent as? ViewGroup ?: return null
        val battery = IconReflect.getField(parent, "mBattery") as? View ?: run {
            val batteryId = IconReflect.idOf(parent.resources, "battery")
            if (batteryId == 0) return null
            parent.findViewById<View>(batteryId) ?: return null
        }
        if (battery.parent !== parent || battery.visibility != View.VISIBLE ||
            battery.width <= 0 || battery.height <= 0
        ) {
            return null
        }
        return battery
    }

    private fun isHostLayoutVisible(view: View, slot: String, container: ViewGroup): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0) return false
        val ignored = try {
            ignoredSlotsField?.get(container) as? List<*>
        } catch (_: Throwable) {
            null
        }
        if (ignored?.contains(slot) == true) return false
        val visible = invokeCachedBoolean(iconVisibleCache, view, "isIconVisible") ?: true
        val blocked = invokeCachedBoolean(iconBlockedCache, view, "isIconBlocked") ?: false
        return visible && !blocked
    }

    private fun occupiedWidth(view: View): Int {
        val networkSpeedWidth = if (view.javaClass.name == NETWORK_SPEED_CLASS) {
            val method = cachedNoArgMethod(networkSpeedWidthCache, view.javaClass, "getNetworkSpeedWidth")
            try {
                (method?.invoke(view) as? Number)?.toFloat()
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        return (networkSpeedWidth ?: (view.width + view.paddingStart + view.paddingEnd).toFloat())
            .coerceAtLeast(0f)
            .roundToInt()
    }

    private fun iconSpacingPx(container: ViewGroup): Float {
        var dimenId = iconSpacingDimenId
        if (dimenId < 0) {
            dimenId = container.resources.getIdentifier(
                "status_bar_system_icon_spacing",
                "dimen",
                "com.android.systemui",
            )
            iconSpacingDimenId = dimenId
        }
        return if (dimenId != 0) container.resources.getDimensionPixelSize(dimenId).toFloat() else 0f
    }

    private fun leftWithin(view: View, ancestor: ViewGroup): Float? {
        var x = 0f
        var current: View = view
        while (current !== ancestor) {
            x += current.left
            current = current.parent as? View ?: return null
        }
        return x
    }

    private fun slotOf(view: View): String? {
        val method = cachedSlotGetter(view.javaClass) ?: return null
        return try {
            method.invoke(view) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun cachedSlotGetter(type: Class<*>): Method? {
        val cached = slotGetterCache[type]
        if (cached != null) return cached as? Method
        var current: Class<*>? = type
        var found: Method? = null
        while (current != null && found == null) {
            for (iface in current.interfaces) {
                try {
                    found = iface.getMethod("getSlot")
                    break
                } catch (_: NoSuchMethodException) {
                }
            }
            if (found == null) {
                try {
                    found = current.getMethod("getSlot")
                } catch (_: NoSuchMethodException) {
                }
            }
            current = current.superclass
        }
        found?.isAccessible = true
        slotGetterCache[type] = found ?: missingMethod
        return found
    }

    private fun cachedNoArgMethod(
        cache: ConcurrentHashMap<Class<*>, Any>,
        type: Class<*>,
        name: String,
    ): Method? {
        val cached = cache[type]
        if (cached != null) return cached as? Method
        val found = IconReflect.findMethod(type, name, 0) ?: try {
            type.getMethod(name).apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        cache[type] = found ?: missingMethod
        return found
    }

    private fun invokeCachedBoolean(
        cache: ConcurrentHashMap<Class<*>, Any>,
        target: Any,
        name: String,
    ): Boolean? {
        val method = cachedNoArgMethod(cache, target.javaClass, name) ?: return null
        return try {
            method.invoke(target) as? Boolean
        } catch (_: Throwable) {
            null
        }
    }

    private fun stableStrings(values: List<*>): List<String> {
        val result = LinkedHashSet<String>()
        for (value in values) {
            if (value is String && value.isNotBlank()) result += value
        }
        return result.toList()
    }

    // endregion
}
