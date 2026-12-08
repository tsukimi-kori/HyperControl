package com.cinexaft.hypercontrol.hook.systemui.icon

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.round
import kotlin.math.roundToInt

/** Vertical geometry of the two-line control-center carrier block. */
data class CarrierRowGeometry(
    val rowCount: Int,
    val rowSpacingPx: Float,
)

/**
 * Two-line vertical carrier layout for `normal_control_center_carrier_layout`.
 *
 * Renders each SIM row with mirrored native signal bars, optional rounded-rect SIM badge,
 * carrier name (custom override -> SubscriptionManager display name -> native text), and
 * trailing network slot (MobileTypeRenderer bitmap or mirrored native Wi-Fi glyph with crossfade).
 */
object CarrierTwoLineHook {
    private const val LAYOUT_CLASS =
        "com.android.systemui.controlcenter.shade.MiuiCarrierTextLayout"
    private const val ROW_CLASS =
        "com.android.systemui.controlcenter.shade.ControlCenterCarrierText"
    private const val COMBINED_HEADER_CLASS =
        "com.android.systemui.controlcenter.shade.CombinedHeaderController"
    private const val STATUS_ICON_CONTAINER_CLASS =
        "com.android.systemui.statusbar.views.MiuiStatusIconContainer"
    private const val CARRIER_CALLBACK_FALLBACK =
        "com.android.systemui.controlcenter.shade.ControlCenterCarrierText\$mCarrierTextCallback\$1"
    private const val MOBILE_TYPE_DRAWABLE_CLASS =
        "com.miui.systemui.statusbar.views.MobileTypeDrawable"

    private const val ROW_COUNT = 2
    private const val INVALID_SLOT = -1

    private val installed = AtomicBoolean(false)

    // Resolved resource IDs (initialized on first host context)
    private var carrierLayoutId = 0
    private var fakeStatusBarId = 0
    private var statusBarId = 0
    private var wifiSignalId = 0
    private var wifiGroupId = 0
    private var mobileSignalId = 0
    private var mobileTypeId = 0
    private var mobileGroupId = 0
    private var airplaneStringId = 0

    // Cached host fields
    private var leftTextField: Field? = null
    private var rightTextField: Field? = null
    private var separatorField: Field? = null
    private var keyguardSeparatorField: Field? = null
    private var carrierTextField: Field? = null

    // Main-thread state; WeakHashMap values never strongly reference their keys.
    private val knownLayouts = WeakHashMap<ViewGroup, Boolean>()
    private val blocks = WeakHashMap<ViewGroup, CarrierBlock>()
    private val rowIndex = WeakHashMap<View, WeakReference<CarrierRowParts>>()
    private val iconHeights = WeakHashMap<Resources, IconHeight>()

    private var rowOrder: List<Int> = listOf(0, 1)
    private var simNames: Map<Int, String> = emptyMap()
    private var subscriptionManager: SubscriptionManager? = null
    private var subscriptionListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var hostContextRef: WeakReference<Context>? = null

    private var renderScheduled = false
    private val renderFrame = Choreographer.FrameCallback {
        renderScheduled = false
        val snapshot = IconTunerSnapshot.current()
        if (snapshot.twoLineEnabled) {
            guarded("carrier render") { renderAll(snapshot) }
        }
    }

    // ---------------------------------------------------------------- public API

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val layoutClass = IconReflect.loadClass(loader, LAYOUT_CLASS)
        val rowClass = IconReflect.loadClass(loader, ROW_CLASS)
        if (layoutClass == null || rowClass == null) {
            Log.w(IconReflect.TAG, "CarrierTwoLineHook skipped: host classes missing")
            return
        }

        leftTextField = IconReflect.findField(layoutClass, "leftCarrierTextView")
        rightTextField = IconReflect.findField(layoutClass, "rightCarrierTextView")
        separatorField = IconReflect.findField(layoutClass, "carrierSeparatorView")
        keyguardSeparatorField = IconReflect.findField(layoutClass, "carrierSeparatorText")
        carrierTextField = IconReflect.findField(rowClass, "carrierTextView")
        if (leftTextField == null || rightTextField == null || carrierTextField == null) {
            Log.w(IconReflect.TAG, "CarrierTwoLineHook skipped: carrier fields missing")
            return
        }

        hookCombinedHeader(loader)
        hookCarrierLayout(layoutClass)
        hookCarrierRow(loader, rowClass)

        MobileSignalHub.subscribe { _ -> onHubChanged() }
        NetworkHub.subscribe { _ -> onHubChanged() }
        PanelHub.subscribe { _ -> onHubChanged() }
    }

    fun onConfigChanged(prev: IconTunerSnapshot, next: IconTunerSnapshot) {
        val relevant = prev.twoLineEnabled != next.twoLineEnabled ||
            prev.dataFirst != next.dataFirst ||
            prev.cellularTypeSingle != next.cellularTypeSingle ||
            prev.hideMobileTypeOnWifi != next.hideMobileTypeOnWifi ||
            prev.nonDefaultSimVisibility != next.nonDefaultSimVisibility ||
            prev.ccCarrierShowBadge != next.ccCarrierShowBadge ||
            prev.ccCarrierBadgeOne != next.ccCarrierBadgeOne ||
            prev.ccCarrierBadgeTwo != next.ccCarrierBadgeTwo ||
            prev.ccCarrierShowNonDataType != next.ccCarrierShowNonDataType ||
            prev.small5Ga != next.small5Ga ||
            prev.typography != next.typography
        if (!relevant) return

        IconReflect.runOnMain {
            if (!next.twoLineEnabled) {
                teardownAll()
                return@runOnMain
            }
            hostContextRef?.get()?.let(::bindSimNames)
            for (layout in knownLayouts.keys.toList()) {
                if (layout !in blocks) {
                    guarded("carrier live install") { installBlock(layout, next) }
                }
            }
            val badges = badgeTexts(next)
            val badgeTextChanged = prev.ccCarrierBadgeOne != next.ccCarrierBadgeOne ||
                prev.ccCarrierBadgeTwo != next.ccCarrierBadgeTwo
            val restyle = prev.twoLineEnabled != next.twoLineEnabled ||
                prev.ccCarrierShowBadge != next.ccCarrierShowBadge ||
                badgeTextChanged
            val clearFade = prev.cellularTypeSingle != next.cellularTypeSingle ||
                prev.hideMobileTypeOnWifi != next.hideMobileTypeOnWifi
            for (block in blocks.values.toList()) {
                for (parts in block.rows) {
                    parts.badge?.text = badges[parts.slot]
                    parts.rendered = null
                    if (clearFade) parts.networkFade.clear()
                }
                guarded("carrier reconfigure") { configureBlock(block, next, restyle = restyle) }
                if (badgeTextChanged) block.layout?.requestLayout()
            }
            scheduleRender()
        }
    }

    fun ownsLayout(carrier: View): Boolean =
        IconTunerSnapshot.current().twoLineEnabled && blocks[carrier]?.compact == true

    fun firstRowCenter(carrier: View): Float =
        internalGeometry(carrier)?.firstCenter ?: 0f

    fun rowGeometry(carrier: View): CarrierRowGeometry? {
        val g = internalGeometry(carrier) ?: return null
        val spacing = if (g.rowCount == 2) g.secondCenter - g.firstCenter else 0f
        return CarrierRowGeometry(rowCount = g.rowCount, rowSpacingPx = spacing)
    }

    fun updateRowSlack(carrier: View, upperSlack: Int, lowerSlack: Int) {
        val block = blocks[carrier]?.takeIf { IconTunerSnapshot.current().twoLineEnabled && it.compact } ?: return
        val first = upperSlack.coerceAtLeast(0)
        val second = lowerSlack.coerceAtLeast(0)
        if (block.rowSlack[0] == first && block.rowSlack[1] == second) return
        block.rowSlack[0] = first
        block.rowSlack[1] = second
        val layout = block.layout ?: return
        layout.post {
            if (blocks[layout] === block && block.compact) {
                layout.requestLayout()
            }
        }
    }

    // ---------------------------------------------------------------- hooks

    private fun hookCombinedHeader(loader: ClassLoader) {
        val combinedClass = IconReflect.loadClass(loader, COMBINED_HEADER_CLASS) ?: return
        IconReflect.hookMethod(
            combinedClass,
            "updateControlCenterHeaderLayout",
            0,
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                guarded("combined header carrier hook") {
                    val controller = chain.thisObject ?: return@guarded
                    val layout = IconReflect.getField(controller, "controlCenterCarrierLayout") as? ViewGroup
                        ?: return@guarded
                    knownLayouts[layout] = true
                    val snapshot = IconTunerSnapshot.current()
                    if (snapshot.twoLineEnabled) {
                        installBlock(layout, snapshot)
                        blocks[layout]?.let { configureBlock(it, snapshot) }
                        scheduleRender()
                    }
                }
                result
            },
        )
    }

    private fun hookCarrierLayout(layoutClass: Class<*>) {
        IconReflect.hookAllConstructors(
            layoutClass,
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val layout = chain.thisObject as? ViewGroup ?: return@Hooker result
                guarded("carrier ctor") {
                    knownLayouts[layout] = true
                    val snapshot = IconTunerSnapshot.current()
                    if (snapshot.twoLineEnabled) {
                        installBlock(layout, snapshot)
                    }
                }
                result
            },
        )

        IconReflect.hookMethod(
            layoutClass,
            "onAttachedToWindow",
            0,
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val layout = chain.thisObject as? ViewGroup ?: return@Hooker result
                guarded("carrier attach") {
                    knownLayouts[layout] = true
                    val snapshot = IconTunerSnapshot.current()
                    if (snapshot.twoLineEnabled) {
                        installBlock(layout, snapshot)
                        blocks[layout]?.let { block ->
                            observeBlock(block)
                            scheduleRender()
                        }
                    }
                }
                result
            },
        )

        IconReflect.hookMethod(
            layoutClass,
            "onMeasure",
            2,
            XposedInterface.Hooker { chain ->
                val layout = chain.thisObject as? ViewGroup
                val block = layout?.let { blocks[it] }
                if (block != null) {
                    val snapshot = IconTunerSnapshot.current()
                    guarded("carrier onMeasure before") {
                        configureBlock(block, snapshot)
                        if (block.compact) {
                            val widthSpec = chain.getArg(0) as Int
                            measureRows(block, View.MeasureSpec.getSize(widthSpec))
                        }
                    }
                }
                val result = chain.proceed()
                if (block != null && block.compact) {
                    block.separator?.visibility = View.GONE
                    block.keyguardSeparator?.visibility = View.GONE
                }
                result
            },
        )

        IconReflect.hookMethod(
            layoutClass,
            "setCarrierMaxWidth",
            2,
            XposedInterface.Hooker { chain ->
                val layout = chain.thisObject as? View
                if (layout != null && ownsLayout(layout)) {
                    return@Hooker null
                }
                chain.proceed()
            },
        )

        for (methodName in listOf("onMiuiThemeChanged", "onConfigChanged")) {
            IconReflect.hookAllByName(
                layoutClass,
                methodName,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val block = (chain.thisObject as? ViewGroup)?.let { blocks[it] }
                        ?: return@Hooker result
                    val snapshot = IconTunerSnapshot.current()
                    guarded("carrier $methodName") {
                        configureBlock(block, snapshot, restyle = true)
                        scheduleRender()
                    }
                    result
                },
            )
        }
    }

    private fun hookCarrierRow(loader: ClassLoader, rowClass: Class<*>) {
        IconReflect.hookMethod(
            rowClass,
            "setMaxWidth",
            1,
            XposedInterface.Hooker { chain ->
                val row = chain.thisObject as? ViewGroup
                if (ownsRow(row)) {
                    return@Hooker null
                }
                chain.proceed()
            },
        )

        IconReflect.hookMethod(
            rowClass,
            "onConfigurationChanged",
            1,
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val row = chain.thisObject as? ViewGroup ?: return@Hooker result
                val block = (row.parent as? ViewGroup)?.let { blocks[it] } ?: return@Hooker result
                val snapshot = IconTunerSnapshot.current()
                guarded("carrier row config") {
                    configureBlock(block, snapshot, restyle = true)
                    scheduleRender()
                }
                result
            },
        )

        IconReflect.hookAllByName(
            rowClass,
            "updateHDText",
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val row = chain.thisObject as? ViewGroup
                if (ownsRow(row)) {
                    guarded("carrier hide HD") {
                        (IconReflect.getField(row!!, "hdText") as? View)?.visibility = View.GONE
                        (IconReflect.getField(row, "plusText") as? View)?.visibility = View.GONE
                    }
                }
                result
            },
        )

        // Hook carrierTextController#onCustomCarrierChanged(String[])
        val controllerType = IconReflect.findField(rowClass, "carrierTextController")?.type
        val customChangedMethod = controllerType?.let {
            IconReflect.findMethod(it, "onCustomCarrierChanged", Array<String>::class.java)
        }
        IconReflect.hookMethod(
            customChangedMethod,
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                if (IconTunerSnapshot.current().twoLineEnabled) {
                    scheduleRender()
                }
                result
            },
        )

        // Hook ControlCenterCarrierText.mCarrierTextCallback#onCarrierTextChanged(int, String, int)
        val callbackFieldType = IconReflect.findField(rowClass, "mCarrierTextCallback")?.type
        val callbackClass = callbackFieldType?.takeIf { !it.isInterface }
            ?: IconReflect.loadClass(loader, CARRIER_CALLBACK_FALLBACK)
            ?: callbackFieldType
        val onCarrierTextChanged = callbackClass?.let { cls ->
            IconReflect.findMethod(
                cls,
                "onCarrierTextChanged",
                Int::class.javaPrimitiveType!!,
                String::class.java,
                Int::class.javaPrimitiveType!!,
            ) ?: IconReflect.findMethod(cls, "onCarrierTextChanged", 3)
        }
        IconReflect.hookMethod(
            onCarrierTextChanged,
            XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val callback = chain.thisObject ?: return@Hooker result
                guarded("carrier text callback") {
                    val row = readOuter(callback, rowClass) as? ViewGroup ?: return@guarded
                    if (!ownsRow(row)) return@guarded
                    val parts = rowIndex[row]?.get() ?: return@guarded
                    val carrierText = parts.carrierText ?: return@guarded
                    parts.nativeCarrierText = carrierText.text
                    val snapshot = IconTunerSnapshot.current()
                    val mobile = MobileSignalHub.current
                    val hidden = hiddenCarrierSlots(snapshot, mobile)
                    if (parts.slot in hidden && !mobile.airplaneMode) {
                        parts.row?.visibility = View.GONE
                    }
                    carrierText.visibility =
                        if (parts.slot in hidden || mobile.airplaneMode || carrierText.text.isNullOrBlank()) View.GONE else View.VISIBLE
                    scheduleRender()
                }
                result
            },
        )
    }

    // ---------------------------------------------------------------- environment / SIM names

    private fun bindEnvironment(context: Context, snapshot: IconTunerSnapshot) {
        val app = context.applicationContext ?: context
        hostContextRef = WeakReference(app)
        resolveIds(context.resources)
        if (snapshot.twoLineEnabled) {
            bindSimNames(app)
        }
    }

    private fun resolveIds(resources: Resources) {
        if (carrierLayoutId != 0) return
        carrierLayoutId = IconReflect.idOf(resources, "normal_control_center_carrier_layout")
        fakeStatusBarId = IconReflect.idOf(resources, "normal_fake_control_center_status_bar")
        statusBarId = IconReflect.idOf(resources, "normal_control_center_status_bar")
        wifiSignalId = IconReflect.idOf(resources, "wifi_signal")
        wifiGroupId = IconReflect.idOf(resources, "wifi_group")
        mobileSignalId = IconReflect.idOf(resources, "mobile_signal")
        mobileTypeId = IconReflect.idOf(resources, "mobile_type")
        mobileGroupId = IconReflect.idOf(resources, "mobile_group")
        airplaneStringId = resources.getIdentifier("airplane_mode", "string", "com.android.systemui")
    }

    @SuppressLint("MissingPermission")
    private fun bindSimNames(context: Context) {
        if (subscriptionListener != null) return
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                if (!IconTunerSnapshot.current().twoLineEnabled) return
                try {
                    simNames = manager.activeSubscriptionInfoList.orEmpty().mapNotNull { info ->
                        info.displayName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                            ?.let { info.subscriptionId to it }
                    }.toMap()
                    scheduleRender()
                } catch (error: Throwable) {
                    simNames = emptyMap()
                    scheduleRender()
                    Log.w(IconReflect.TAG, "SIM name refresh failed", error)
                }
            }
        }
        try {
            manager.addOnSubscriptionsChangedListener(context.mainExecutor, listener)
            subscriptionManager = manager
            subscriptionListener = listener
            listener.onSubscriptionsChanged()
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "SIM name listener unavailable", error)
        }
    }

    private fun unbindSimNames() {
        val listener = subscriptionListener
        if (listener != null) {
            try {
                subscriptionManager?.removeOnSubscriptionsChangedListener(listener)
            } catch (_: Throwable) {
            }
        }
        subscriptionListener = null
        subscriptionManager = null
        simNames = emptyMap()
    }

    // ---------------------------------------------------------------- lifecycle / install / remove

    private fun installBlock(layout: ViewGroup, snapshot: IconTunerSnapshot) {
        if (blocks.containsKey(layout)) return
        bindEnvironment(layout.context, snapshot)
        knownLayouts[layout] = true
        if (carrierLayoutId == 0 || layout.id != carrierLayoutId) return
        val linear = layout as? LinearLayout ?: return
        val left = leftTextField?.get(layout) as? LinearLayout ?: return
        val right = rightTextField?.get(layout) as? LinearLayout ?: return
        val badges = badgeTexts(snapshot)
        val leftParts = buildRow(left, 0, badges[0]) ?: return
        val rightParts = buildRow(right, 1, badges[1]) ?: return
        val rows = listOf(leftParts, rightParts)
        val block = CarrierBlock(
            layout = linear,
            rows = rows,
            separator = separatorField?.get(layout) as? View,
            keyguardSeparator = keyguardSeparatorField?.get(layout) as? View,
        )
        blocks[layout] = block
        for (parts in rows) {
            val ref = WeakReference(parts)
            parts.row?.let { rowIndex[it] = ref }
            parts.networkSlot?.let { rowIndex[it] = ref }
        }
        try {
            for (parts in rows) {
                val row = parts.row ?: continue
                parts.signal?.let { row.addView(it, 0) }
                parts.badge?.let { row.addView(it, 1) }
                parts.airplaneText?.let { row.addView(it) }
                parts.networkSlot?.let { row.addView(it) }
            }
            configureBlock(block, snapshot)
            val layoutRef = WeakReference(linear)
            val attachListener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (!IconTunerSnapshot.current().twoLineEnabled) return
                    val currentLayout = layoutRef.get() ?: return
                    val currentBlock = blocks[currentLayout] ?: return
                    observeBlock(currentBlock)
                    scheduleRender()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    val currentLayout = layoutRef.get() ?: return
                    val currentBlock = blocks[currentLayout] ?: return
                    stopObserving(currentBlock)
                    releaseMask(currentBlock)
                    IconReflect.mainHandler.post {
                        val l = layoutRef.get() ?: return@post
                        if (!l.isAttachedToWindow && blocks[l] === currentBlock) {
                            guarded("carrier detach cleanup") { removeBlock(currentBlock) }
                            blocks.remove(l)
                        }
                    }
                }
            }
            block.attachListener = attachListener
            linear.addOnAttachStateChangeListener(attachListener)
            if (linear.isAttachedToWindow) {
                observeBlock(block)
            }
            scheduleRender()
        } catch (error: Throwable) {
            removeBlock(block)
            blocks.remove(layout)
            throw error
        }
    }

    private fun buildRow(row: LinearLayout, slot: Int, badgeText: String): CarrierRowParts? {
        val text = carrierTextField?.get(row) as? TextView ?: return null
        val context = row.context
        val networkSlot = FrameLayout(context).apply {
            visibility = View.GONE
            alpha = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val type = glyphView(context)
        val wifi = glyphView(context)
        networkSlot.addView(
            type,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ),
        )
        networkSlot.addView(
            wifi,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        val signal = glyphView(context)
        val badge = TextView(context).apply {
            this.text = badgeText
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val airplaneText = TextView(context).apply {
            this.text = if (airplaneStringId != 0) context.getString(airplaneStringId) else text.text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        return CarrierRowParts(
            slot = slot,
            row = row,
            carrierText = text,
            signal = signal,
            badge = badge,
            airplaneText = airplaneText,
            networkSlot = networkSlot,
            wifi = wifi,
            type = type,
        ).also { parts ->
            parts.showHd = IconReflect.getField(row, "showHdIcon") as? Boolean
            parts.hd = (IconReflect.getField(row, "hdText") as? View)?.let(::CarrierViewState)
            parts.plus = (IconReflect.getField(row, "plusText") as? View)?.let(::CarrierViewState)
        }
    }

    private fun glyphView(context: Context): ImageView = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun removeBlock(block: CarrierBlock) {
        stopObserving(block)
        val layout = block.layout
        block.attachListener?.let { layout?.removeOnAttachStateChangeListener(it) }
        block.attachListener = null
        releaseMask(block)
        restoreBlockStyle(block)
        if (layout != null) {
            ControlCenterHeaderHook.releaseCarrier(layout)
        }
        for (parts in block.rows) {
            parts.row?.let { rowIndex.remove(it) }
            parts.networkSlot?.let { rowIndex.remove(it) }
            parts.networkFade.clear()
            val row = parts.row ?: continue
            parts.signal?.let(row::removeView)
            parts.badge?.let(row::removeView)
            parts.airplaneText?.let(row::removeView)
            parts.networkSlot?.let(row::removeView)
        }
        block.compact = false
    }

    private fun teardownAll() {
        if (renderScheduled) {
            Choreographer.getInstance().removeFrameCallback(renderFrame)
            renderScheduled = false
        }
        unbindSimNames()
        for (block in blocks.values.toList()) {
            guarded("carrier teardown") { removeBlock(block) }
        }
        blocks.clear()
        rowIndex.clear()
        iconHeights.clear()
        rowOrder = listOf(0, 1)
    }

    private fun observeBlock(block: CarrierBlock) {
        stopObserving(block)
        val layout = block.layout ?: return
        val blockRef = WeakReference(block)
        val observer = layout.viewTreeObserver
        val listener = ViewTreeObserver.OnPreDrawListener {
            val current = blockRef.get() ?: return@OnPreDrawListener true
            val snapshot = IconTunerSnapshot.current()
            if (!snapshot.twoLineEnabled) return@OnPreDrawListener true
            guarded("carrier preDraw") {
                if (current.compact) {
                    syncNativeWifi(current)
                    if (syncNativeSignals(current) { it.model }) {
                        scheduleRender()
                    }
                    for (parts in current.rows) {
                        syncTint(parts)
                    }
                }
                updateRowGeometry(current)
                current.layout?.let { ControlCenterHeaderHook.updateCarrierLayout(it, true) }
                syncMask(current, snapshot)
            }
            true
        }
        block.observerRef = WeakReference(observer)
        block.preDraw = listener
        observer.addOnPreDrawListener(listener)
    }

    private fun stopObserving(block: CarrierBlock) {
        val listener = block.preDraw
        val observer = block.observerRef?.get()
        if (listener != null && observer != null && observer.isAlive) {
            observer.removeOnPreDrawListener(listener)
        }
        block.preDraw = null
        block.observerRef = null
    }

    // ---------------------------------------------------------------- configure & restore

    private fun configureBlock(
        block: CarrierBlock,
        snapshot: IconTunerSnapshot,
        restyle: Boolean = false,
    ) {
        val layout = block.layout ?: return
        val compact = snapshot.twoLineEnabled && ControlCenterHeaderHook.supportsCompactLayout(layout)
        if (block.compact == compact && !restyle) return
        block.compact = compact
        block.geometry = null
        block.presentationValid = false
        if (restyle) {
            iconHeights.remove(layout.resources)
            for (parts in block.rows) {
                parts.row?.resources?.let(iconHeights::remove)
            }
        }
        for (parts in block.rows) {
            parts.rendered = null
        }
        if (!compact) {
            restoreBlockStyle(block)
            releaseMask(block)
            ControlCenterHeaderHook.releaseCarrier(layout)
            return
        }

        ControlCenterHeaderHook.ensureCompactCarrierVisible(layout)
        layout.clipChildren = false
        layout.orientation = LinearLayout.VERTICAL
        layout.gravity = Gravity.START or Gravity.TOP
        collapse(block.separator)
        collapse(block.keyguardSeparator)

        // Cancel any horizontal budget queued before we acquired this layout.
        val handler = IconReflect.getField(layout, "handler") as? Handler
        val tasks = IconReflect.getField(layout, "pendingTasks") as? MutableMap<*, *>
        tasks?.values?.filterIsInstance<Runnable>()?.forEach { handler?.removeCallbacks(it) }
        tasks?.clear()
        (IconReflect.getField(layout, "lastMaxWidth") as? IntArray)?.fill(0)

        val mobile = MobileSignalHub.current
        val hidden = hiddenCarrierSlots(snapshot, mobile)
        val badges = badgeTexts(snapshot)
        for (parts in block.rows) {
            val row = parts.row ?: continue
            val carrierText = parts.carrierText ?: continue
            val density = row.resources.displayMetrics.density
            val fontScale = row.resources.configuration.fontScale
            val gap = (4 * density).roundToInt()
            val icon = iconHeightPx(row.context)

            row.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            row.isBaselineAligned = false
            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = if (parts.slot == 0) 0 else (3 * density).roundToInt()
            }

            carrierText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            carrierText.includeFontPadding = false
            carrierText.ellipsize = TextUtils.TruncateAt.END
            val isHidden = parts.slot in hidden && !mobile.airplaneMode
            if (isHidden) row.visibility = View.GONE
            carrierText.visibility =
                if (isHidden || mobile.airplaneMode || carrierText.text.isNullOrBlank()) View.GONE else View.VISIBLE

            parts.signal?.layoutParams = LinearLayout.LayoutParams(icon, icon).apply {
                marginEnd = gap
            }
            parts.networkWidth = icon
            parts.networkSlot?.layoutParams = LinearLayout.LayoutParams(
                icon,
                typeHeight(icon, density, fontScale),
            ).apply {
                marginStart = gap
            }
            parts.badge?.apply {
                text = badges[parts.slot]
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setPaddingRelative((2 * density).roundToInt(), 0, (2 * density).roundToInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (13 * density * fontScale).roundToInt(),
                ).apply { marginEnd = gap }
            }

            IconReflect.setBooleanField(row, "showHdIcon", false)
            (IconReflect.getField(row, "hdText") as? View)?.visibility = View.GONE
            (IconReflect.getField(row, "plusText") as? View)?.visibility = View.GONE
        }
        ControlCenterHeaderHook.updateCarrierLayout(layout, false)
    }

    private fun restoreBlockStyle(block: CarrierBlock) {
        val layout = block.layout ?: return
        for (childRef in block.originalChildren) {
            val child = childRef.get()
            if (child != null && child.parent === layout) {
                layout.bringChildToFront(child)
            }
        }
        layout.orientation = block.orientation
        layout.minimumHeight = block.minimumHeight
        layout.gravity = block.gravity
        block.separator?.let { block.separatorState?.restore(it) }
        block.keyguardSeparator?.let { block.keyguardSeparatorState?.restore(it) }

        for (parts in block.rows) {
            val row = parts.row ?: continue
            val carrierText = parts.carrierText ?: continue
            parts.rowState.restore(row)
            parts.textState.restore(carrierText)
            carrierText.text = parts.nativeCarrierText
            if (carrierText.textColors === parts.appliedCarrierColors) {
                parts.nativeCarrierColors?.let(carrierText::setTextColor)
            }
            parts.nativeCarrierColors = null
            parts.appliedCarrierColors = null
            row.gravity = parts.gravity
            row.isBaselineAligned = parts.baselineAligned
            row.contentDescription = parts.contentDescription
            carrierText.setTextSize(TypedValue.COMPLEX_UNIT_PX, parts.textSize)
            carrierText.maxWidth = parts.maxWidth
            carrierText.ellipsize = parts.ellipsize
            carrierText.includeFontPadding = parts.fontPadding
            parts.showHd?.let { IconReflect.setBooleanField(row, "showHdIcon", it) }
            (IconReflect.getField(row, "hdText") as? View)?.let { parts.hd?.restore(it) }
            (IconReflect.getField(row, "plusText") as? View)?.let { parts.plus?.restore(it) }
            parts.networkFade.clear()
            parts.signal?.visibility = View.GONE
            parts.badge?.visibility = View.GONE
            parts.airplaneText?.visibility = View.GONE
            parts.networkSlot?.visibility = View.GONE
            parts.wifi?.visibility = View.GONE
            parts.type?.visibility = View.GONE
        }
        (IconReflect.getField(layout, "lastMaxWidth") as? IntArray)?.fill(0)
        layout.clipChildren = block.clipChildren
        block.rowSlack.fill(0)
    }

    private fun collapse(view: View?) {
        view ?: return
        view.visibility = View.GONE
        (view.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.width = 0
            params.height = 0
            params.setMargins(0, 0, 0, 0)
            params.marginStart = 0
            params.marginEnd = 0
            view.layoutParams = params
        }
    }

    // ---------------------------------------------------------------- measurement & geometry

    private fun measureRows(block: CarrierBlock, width: Int) {
        val layout = block.layout ?: return
        val visibleRows = block.rows
            .filter { it.row?.visibility == View.VISIBLE }
            .sortedBy { rowOrder.indexOf(it.slot) }
        val ltr = layout.layoutDirection != View.LAYOUT_DIRECTION_RTL
        val rowWidths = visibleRows.mapIndexed { line, parts ->
            val row = parts.row!!
            val carrierText = parts.carrierText!!
            val slack = if (ltr && visibleRows.size == 2) block.rowSlack[line].coerceAtLeast(0) else 0
            val rowParams = row.layoutParams as? LinearLayout.LayoutParams
            if (rowParams != null && rowParams.marginEnd != -slack) {
                rowParams.marginEnd = -slack
                row.layoutParams = rowParams
            }
            val rowWidth = width + slack
            var fixed = 0
            for (view in listOfNotNull(parts.signal, parts.networkSlot)) {
                if (view.visibility != View.GONE) {
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(rowWidth, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    )
                    val lp = view.layoutParams as LinearLayout.LayoutParams
                    fixed += (if (lp.width >= 0) lp.width else view.measuredWidth) + lp.marginStart + lp.marginEnd
                }
            }
            val textParams = (carrierText.layoutParams as? ViewGroup.MarginLayoutParams)
                ?.takeIf { carrierText.visibility == View.VISIBLE }
            val padding = layout.paddingStart + layout.paddingEnd + row.paddingStart +
                row.paddingEnd + (textParams?.marginStart ?: 0) + (textParams?.marginEnd ?: 0)
            parts to availableTextWidth(rowWidth, fixed + padding)
        }

        for (parts in block.rows) {
            val row = parts.row ?: continue
            if (row.visibility != View.VISIBLE) {
                val rowParams = row.layoutParams as? LinearLayout.LayoutParams
                if (rowParams != null && rowParams.marginEnd != 0) {
                    rowParams.marginEnd = 0
                    row.layoutParams = rowParams
                }
            }
        }

        val gap = (4 * layout.resources.displayMetrics.density).roundToInt()
        val visibleBadges = rowWidths.filter { (parts, _) -> parts.badge?.visibility == View.VISIBLE }
        val natural = visibleBadges.map { (parts, _) ->
            val b = parts.badge!!
            ceil(b.paint.measureText(b.text.toString())).toInt() + b.paddingStart + b.paddingEnd
        }
        val nameReserve = visibleBadges
            .filter { it.first.carrierText?.visibility == View.VISIBLE }
            .maxOfOrNull { (parts, _) -> ceil(parts.carrierText!!.paint.measureText("MMMM")).toInt() }
            ?: 0
        val widths = computeBadgeWidths(visibleBadges.map { it.second }, natural, gap, nameReserve)
        val widthByRow = visibleBadges.mapIndexed { index, (parts, _) -> parts to widths[index] }.toMap()

        for ((parts, available) in rowWidths) {
            val badgeWidth = widthByRow[parts] ?: 0
            val badge = parts.badge
            val badgeGap = if (badgeWidth > 0) gap else 0
            if (badge != null) {
                val badgeParams = badge.layoutParams as LinearLayout.LayoutParams
                if (badgeParams.width != badgeWidth || badgeParams.marginEnd != badgeGap) {
                    badgeParams.width = badgeWidth
                    badgeParams.marginEnd = badgeGap
                    badge.layoutParams = badgeParams
                }
            }
            val max = availableTextWidth(available, badgeWidth + badgeGap)
            parts.carrierText?.let { if (it.maxWidth != max) it.maxWidth = max }
            parts.airplaneText?.let { if (it.maxWidth != max) it.maxWidth = max }
        }
    }

    private fun internalGeometry(carrier: View): InternalGeometry? {
        val layout = carrier as? ViewGroup ?: return null
        val block = blocks[layout]?.takeIf { it.compact } ?: return null
        val snapshot = IconTunerSnapshot.current()
        val mobile = MobileSignalHub.current
        val hidden = hiddenCarrierSlots(snapshot, mobile)
        val rowCount = visibleRowCount(mobile, hidden)
        val inputs = block.geometryInputs
        inputs.begin()
        inputs.add(iconHeightPx(layout.context))
        inputs.add((3 * layout.resources.displayMetrics.density).roundToInt())
        inputs.add(layout.paddingTop)
        inputs.add(layout.paddingBottom)
        inputs.add(rowCount)
        inputs.add(hidden.fold(0) { mask, slot -> mask or (1 shl slot) })
        for (parts in block.rows) {
            val row = parts.row
            inputs.add(if (row?.visibility == View.VISIBLE) 1 else 0)
            inputs.add(row?.measuredHeight ?: 0)
            inputs.add((parts.networkSlot?.layoutParams?.height ?: 0).coerceAtLeast(0))
        }
        if (block.geometry == null || inputs.changed) {
            val visible = block.rows.filter {
                (mobile.airplaneMode || it.slot !in hidden) && it.row?.visibility == View.VISIBLE
            }
            val measured = visible.map { it.row?.measuredHeight ?: 0 }
            val rowHeight = maxOf(
                inputs[0],
                visible.maxOfOrNull { (it.networkSlot?.layoutParams?.height ?: 0).coerceAtLeast(0) } ?: 0,
            )
            block.geometry = computeGeometry(
                visibleRowHeights = measured,
                fallbackHeight = rowHeight,
                gap = inputs[1],
                paddingTop = inputs[2],
                paddingBottom = inputs[3],
                rowCount = rowCount,
            )
        }
        return block.geometry
    }

    private fun updateRowGeometry(block: CarrierBlock) {
        if (!block.compact) return
        val layout = block.layout ?: return
        val geometry = internalGeometry(layout) ?: return
        if (!capturePresentationInputs(block, geometry) && block.presentationValid) return
        block.presentationValid = false

        val gravity = Gravity.START or Gravity.TOP
        if (layout.gravity != gravity) layout.gravity = gravity

        val ordered = block.rows.sortedBy { rowOrder.indexOf(it.slot) }
        val indices = ordered.mapNotNull { parts -> parts.row?.let(layout::indexOfChild) }
        if (indices != indices.sorted()) {
            ordered.forEach { it.row?.let(layout::bringChildToFront) }
        }

        val gap = (3 * layout.resources.displayMetrics.density).roundToInt()
        val visibleSlots = ordered.filter { it.row?.visibility == View.VISIBLE }.map { it.slot }
        for (parts in block.rows) {
            val row = parts.row ?: continue
            if (row.visibility == View.VISIBLE) {
                val params = row.layoutParams as? LinearLayout.LayoutParams ?: continue
                val margin = if (visibleSlots.firstOrNull() == parts.slot) 0 else gap
                if (params.topMargin != margin) {
                    params.topMargin = margin
                    row.layoutParams = params
                }
            }
        }

        if (layout.minimumHeight != geometry.minimumHeight) {
            layout.minimumHeight = geometry.minimumHeight
        }

        val visible = ordered.filter {
            val r = it.row
            r != null && r.visibility == View.VISIBLE && r.isLaidOut && r.height > 0
        }
        visible.forEachIndexed { index, parts ->
            val row = parts.row ?: return@forEachIndexed
            val center = if (index == 0) geometry.firstCenter else geometry.secondCenter
            val top = (center - row.height / 2f).roundToInt()
            if (row.top != top) {
                row.layout(row.left, top, row.right, top + row.height)
            }
        }

        capturePresentationInputs(block, geometry)
        block.presentationValid = true
    }

    private fun capturePresentationInputs(block: CarrierBlock, geometry: InternalGeometry): Boolean {
        val layout = block.layout ?: return false
        val inputs = block.presentationInputs
        inputs.begin()
        inputs.add(geometry.firstCenter.toBits())
        inputs.add(geometry.secondCenter.toBits())
        inputs.add(geometry.minimumHeight)
        inputs.add(geometry.rowCount)
        inputs.add(layout.minimumHeight)
        inputs.add(layout.gravity)
        for (parts in block.rows) {
            val row = parts.row
            inputs.add(row?.visibility ?: View.GONE)
            inputs.add(row?.left ?: 0)
            inputs.add(row?.top ?: 0)
            inputs.add(row?.right ?: 0)
            inputs.add(row?.bottom ?: 0)
            inputs.add(if (row?.isLaidOut == true) 1 else 0)
            inputs.add(if (row != null) layout.indexOfChild(row) else -1)
            inputs.add(rowOrder.indexOf(parts.slot))
            inputs.add((row?.layoutParams as? LinearLayout.LayoutParams)?.topMargin ?: Int.MIN_VALUE)
        }
        return inputs.changed
    }

    // ---------------------------------------------------------------- rendering

    private fun onHubChanged() {
        if (!IconTunerSnapshot.current().twoLineEnabled) return
        scheduleRender()
    }

    private fun scheduleRender() {
        if (!IconTunerSnapshot.current().twoLineEnabled) return
        IconReflect.runOnMain {
            if (!IconTunerSnapshot.current().twoLineEnabled || renderScheduled) return@runOnMain
            renderScheduled = true
            Choreographer.getInstance().postFrameCallback(renderFrame)
        }
    }

    private fun renderAll(snapshot: IconTunerSnapshot) {
        if (!snapshot.twoLineEnabled || blocks.isEmpty()) return
        val mobile = MobileSignalHub.current
        val network = NetworkHub.current
        val wifiDefault = network.wifiDefault
        val wifiLevel = network.wifiLevel.takeIf { wifiDefault }
        val slotIndices = mobile.subscriptionOrder.associateWith(::slotOf)
        val hiddenSubs = hiddenSimIds(snapshot, mobile)
        val hiddenSlots = hiddenCarrierSlots(snapshot, mobile)

        val models = resolveModels(
            mobile = mobile,
            wifiLevel = wifiLevel,
            wifiDefault = wifiDefault,
            snapshot = snapshot,
            hiddenSimIds = hiddenSubs,
            hiddenCarrierSlots = hiddenSlots,
            slotOf = { slotIndices[it] ?: INVALID_SLOT },
        )
        rowOrder = models.map { it.slot }

        for (block in blocks.values.toList()) {
            val layout = block.layout ?: continue
            if (!layout.isAttachedToWindow) continue
            if (block.compact) {
                syncNativeSignals(block) { parts -> models.firstOrNull { it.slot == parts.slot } }
                for (parts in block.rows) {
                    renderRow(parts, models, snapshot, mobile, hiddenSlots, block.nativeWifi)
                }
                updateRowGeometry(block)
                ControlCenterHeaderHook.updateCarrierLayout(layout, true)
            } else {
                releaseMask(block)
            }
        }
    }

    private fun renderRow(
        parts: CarrierRowParts,
        models: List<CarrierRowModel>,
        snapshot: IconTunerSnapshot,
        mobile: MobileSignalState,
        hiddenSlots: Set<Int>,
        blockNativeWifi: CarrierNativeGlyph?,
    ) {
        val row = parts.row ?: return
        val carrierText = parts.carrierText ?: return
        val signal = parts.signal ?: return
        val badge = parts.badge ?: return
        val airplaneText = parts.airplaneText ?: return
        val networkSlot = parts.networkSlot ?: return
        val wifi = parts.wifi ?: return
        val type = parts.type ?: return

        val hidden = !mobile.airplaneMode && parts.slot in hiddenSlots
        val model = models.firstOrNull { it.slot == parts.slot && it.visible }?.takeUnless { hidden }
        parts.model = model

        val controller = IconReflect.getField(row, "carrierTextController")
        val customName = controller?.let { IconReflect.getField(it, "mCustomCarrier") as? Array<*> }
            ?.getOrNull(parts.slot) as? CharSequence
        val simName = model?.subId?.let(simNames::get)
        val name = resolveCarrierName(customName, simName, parts.nativeCarrierText)
        if (carrierText.text.toString() != name.toString()) {
            carrierText.text = name
        }
        carrierText.visibility =
            if (hidden || mobile.airplaneMode || carrierText.text.isNullOrBlank()) View.GONE else View.VISIBLE
        airplaneText.visibility = if (model?.airplane == true) View.VISIBLE else View.GONE
        badge.visibility =
            if (mobile.airplaneMode || !snapshot.ccCarrierShowBadge || model == null) View.GONE else View.VISIBLE

        val tint = syncTint(parts)
        if (model == null) {
            row.visibility =
                if (hidden || mobile.airplaneMode || models.any { it.visible }) View.GONE else parts.rowState.visibility
            signal.setImageDrawable(null)
            signal.visibility = View.GONE
            networkSlot.visibility = View.GONE
            wifi.visibility = View.GONE
            type.visibility = View.GONE
            parts.networkFade.clear()
            parts.typeSuppressed = false
            parts.nativeWifi = null
            wifi.setImageDrawable(null)
            parts.typeBitmap = null
            parts.rendered = null
            return
        }

        row.visibility = View.VISIBLE
        val context = row.context
        val densityDpi = context.resources.displayMetrics.densityDpi
        val fontScale = context.resources.configuration.fontScale
        val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val nativeWifi = blockNativeWifi.takeIf { model.hasWifi }
        val signalIconId = model.subId?.let { mobile.sims[it]?.signalIconId }?.takeIf { it != 0 && model.hasSignal }
        val nativeSignal = parts.nativeSignal.takeIf { model.hasSignal }
        val iconHeight = iconHeightPx(context)

        val renderState = CarrierRowRenderState(
            model = model,
            signalIconId = signalIconId,
            nativeSignal = nativeSignal,
            signalWidth = nativeSignal?.intrinsicWidth ?: 0,
            signalHeight = nativeSignal?.intrinsicHeight ?: 0,
            densityDpi = densityDpi,
            fontScale = fontScale,
            rtl = rtl,
            iconHeight = iconHeight,
            carrier = carrierText.text.toString(),
            badgeText = badge.text.toString(),
            typography = snapshot.typography,
            small5Ga = snapshot.small5Ga,
            showBadge = snapshot.ccCarrierShowBadge,
            typeface = carrierText.typeface,
            textSizePx = carrierText.textSize,
            wifi = nativeWifi,
            wifiWidth = nativeWifi?.intrinsicWidth ?: 0,
            wifiHeight = nativeWifi?.intrinsicHeight ?: 0,
        )
        if (parts.rendered == renderState) return

        publishSignal(signal, nativeSignal, signalIconId, iconHeight)

        val inlineType = nativeSignal?.hasChildren == true
        val typeBitmap = model.typeText?.takeIf { !inlineType && it.isNotBlank() }?.let { text ->
            try {
                MobileTypeRenderer.render(
                    text = text,
                    basePaint = carrierText.paint,
                    color = tint,
                    typography = snapshot.typography,
                    small5Ga = snapshot.small5Ga,
                )
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "carrier type render failed", error)
                null
            }
        }
        publishNetwork(parts, typeBitmap, nativeWifi, tint)

        parts.rendered = renderState.takeIf {
            (!model.hasSignal || signal.drawable != null) &&
                (inlineType || model.typeText.isNullOrBlank() || typeBitmap != null)
        }
        row.contentDescription = buildString {
            if (snapshot.ccCarrierShowBadge && !model.airplane) append(badge.text).append(", ")
            if (model.airplane) append(airplaneText.text) else append(carrierText.text)
            if (inlineType || !parts.typeSuppressed) model.typeText?.let { append(", ").append(it) }
            if (nativeWifi != null) append(", Wi-Fi")
        }
    }

    private fun syncTint(parts: CarrierRowParts): Int {
        val carrierText = parts.carrierText ?: return 0
        val row = parts.row ?: return carrierText.currentTextColor
        val hostColors = carrierText.textColors
        if (hostColors !== parts.appliedCarrierColors) {
            val opaqueColors = hostColors.withAlpha(255)
            parts.nativeCarrierColors = hostColors
            parts.appliedCarrierColors = opaqueColors
            carrierText.setTextColor(opaqueColors)
        }
        val tint = carrierText.currentTextColor
        val density = row.resources.displayMetrics.density
        if (parts.badgeTint == tint && parts.badgeDensity == density) return tint
        parts.badge?.setTextColor(tint)
        parts.airplaneText?.setTextColor(tint)
        val colors = ColorStateList.valueOf(tint)
        parts.signal?.setColorFilter(tint)
        parts.type?.imageTintList = colors
        parts.badgeDrawable.cornerRadius = 2 * density
        parts.badgeDrawable.setStroke(density.roundToInt().coerceAtLeast(1), tint)
        parts.badgeTint = tint
        parts.badgeDensity = density
        parts.badge?.let { if (it.background !== parts.badgeDrawable) it.background = parts.badgeDrawable }
        return tint
    }

    private fun publishSignal(
        view: ImageView,
        native: CarrierNativeGlyph?,
        resourceId: Int?,
        fallbackHeight: Int,
    ) {
        val drawable = native ?: resourceId?.let { id ->
            try {
                view.context.getDrawable(id)
            } catch (_: Throwable) {
                null
            }
        }
        if (view.drawable !== drawable) view.setImageDrawable(drawable)
        view.visibility = if (drawable == null) View.GONE else View.VISIBLE
        if (drawable == null) return
        val params = view.layoutParams
        val height = native?.intrinsicHeight?.takeIf { it > 0 } ?: fallbackHeight
        val width = if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
            (height.toFloat() * drawable.intrinsicWidth / drawable.intrinsicHeight).roundToInt()
        } else {
            height
        }
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            view.layoutParams = params
        }
    }

    private fun publishNetwork(
        parts: CarrierRowParts,
        typeBitmap: Bitmap?,
        wifiGlyph: CarrierNativeGlyph?,
        tint: Int,
    ) {
        val typeView = parts.type ?: return
        val wifiView = parts.wifi ?: return
        val networkSlot = parts.networkSlot ?: return
        val row = parts.row ?: return

        if (typeBitmap != null || typeView.drawable == null) {
            publishBitmap(typeView, typeBitmap, tint)
        }
        if (wifiGlyph != null) {
            if (wifiView.drawable !== wifiGlyph) wifiView.setImageDrawable(wifiGlyph)
            val params = wifiView.layoutParams
            if (params.width != wifiGlyph.intrinsicWidth || params.height != wifiGlyph.intrinsicHeight) {
                params.width = wifiGlyph.intrinsicWidth
                params.height = wifiGlyph.intrinsicHeight
                wifiView.layoutParams = params
            }
            wifiView.visibility = View.VISIBLE
        }
        parts.typeBitmap = typeBitmap
        parts.nativeWifi = wifiGlyph

        val mode = when {
            wifiGlyph != null -> CarrierNetworkMode.WIFI
            typeBitmap != null && parts.model?.typeSuppressed != true -> CarrierNetworkMode.CELLULAR
            else -> CarrierNetworkMode.EMPTY
        }
        parts.typeSuppressed = parts.model?.typeSuppressed == true || mode == CarrierNetworkMode.WIFI

        val icon = iconHeightPx(row.context)
        val neededWidth = maxOf(icon, typeBitmap?.width ?: 0, wifiGlyph?.intrinsicWidth ?: 0)
        val width = maxOf(parts.networkWidth, neededWidth)
        if (width != parts.networkWidth) {
            parts.networkWidth = width
            val params = networkSlot.layoutParams
            if (params.width != width) {
                params.width = width
                networkSlot.layoutParams = params
            }
        }
        val height = maxOf(icon, typeBitmap?.height ?: 0, wifiGlyph?.intrinsicHeight ?: 0)
        val slotParams = networkSlot.layoutParams
        if (slotParams.height != height) {
            slotParams.height = height
            networkSlot.layoutParams = slotParams
        }
        parts.networkFade.select(mode)
    }

    private fun publishBitmap(view: ImageView, bitmap: Bitmap?, tint: Int) {
        if (bitmap == null || bitmap.isRecycled) {
            view.visibility = View.GONE
            return
        }
        view.setImageBitmap(bitmap)
        val params = view.layoutParams
        if (params.width != bitmap.width || params.height != bitmap.height) {
            params.width = bitmap.width
            params.height = bitmap.height
            view.layoutParams = params
        }
        view.imageTintList = ColorStateList.valueOf(tint)
        view.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- native mirroring & slot masking

    private fun syncNativeSignals(
        block: CarrierBlock,
        modelFor: (CarrierRowParts) -> CarrierRowModel?,
    ): Boolean {
        val header = block.layout?.parent as? ViewGroup ?: return false
        val fake = if (fakeStatusBarId != 0) header.findViewById<ViewGroup>(fakeStatusBarId) else null
        val real = if (statusBarId != 0) header.findViewById<ViewGroup>(statusBarId) else null
        val separateType = IconTunerSnapshot.current().cellularTypeSingle
        var changed = false
        for (parts in block.rows) {
            val rowModel = modelFor(parts)?.takeIf { it.hasSignal }
            val bars = rowModel?.subId?.let { subId ->
                fake?.let { findNativeSignal(it, subId) } ?: real?.let { findNativeSignal(it, subId) }
            }
            val previous = parts.nativeSignal
            val prevWidth = previous?.intrinsicWidth
            val prevHeight = previous?.intrinsicHeight
            val next = bars?.let {
                // Never composite stacked mobile_type when separate network type text is enabled.
                val inlineBadge = if (separateType) null else findInlineBadge(bars)
                val source = inlineBadge?.parent as? ViewGroup ?: bars
                val children = inlineBadge?.let { badge -> listOf(bars, badge) }
                val glyph = previous?.takeIf { it.matches(source, children) }
                    ?: CarrierNativeGlyph(source, children)
                glyph.takeIf { it.update() }
            }
            if (previous !== next || prevWidth != next?.intrinsicWidth || prevHeight != next?.intrinsicHeight) {
                changed = true
            }
            parts.nativeSignal = next
        }
        return changed
    }

    private fun syncNativeWifi(block: CarrierBlock) {
        val header = block.layout?.parent as? ViewGroup
        val statusRow = if (statusBarId != 0) header?.findViewById<View>(statusBarId) else null
        val source = statusRow?.let(::findNativeWifiGlyph) as? ViewGroup
        val network = NetworkHub.current
        val previous = block.nativeWifi
        val prevWidth = previous?.intrinsicWidth
        val prevHeight = previous?.intrinsicHeight
        val next = if (source != null && network.wifiDefault && network.wifiLevel != null) {
            val existing = previous?.takeIf { it.matches(source, null) }
            val ready = existing ?: CarrierNativeGlyph(source).takeIf {
                source.visibility == View.VISIBLE &&
                    (wifiSignalId == 0 || source.findViewById<ImageView>(wifiSignalId)?.drawable != null)
            }
            ready?.takeIf { it.update() }
        } else {
            null
        }
        block.nativeWifi = next
        if (previous !== next || prevWidth != next?.intrinsicWidth || prevHeight != next?.intrinsicHeight) {
            scheduleRender()
        }
    }

    private fun syncMask(block: CarrierBlock, snapshot: IconTunerSnapshot) {
        val layout = block.layout
        if (!block.compact || layout == null || !layout.isAttachedToWindow || !layout.isShown) {
            releaseMask(block)
            return
        }
        val header = layout.parent as? ViewGroup ?: return
        val statusRow = if (statusBarId != 0) header.findViewById<View>(statusBarId) as? ViewGroup else null
        val container = statusRow?.let(::findStatusContainer) ?: return
        if (block.maskContainer !== container) {
            releaseMask(block)
        }

        val mobile = MobileSignalHub.current
        val network = NetworkHub.current
        val hiddenSubs = hiddenSimIds(snapshot, mobile)
        val allowed = mobile.subscriptionOrder.filterNot { it in hiddenSubs }
        val allowedRows = block.rows.filter { it.model?.subId in allowed }
        val cellular = replacesStatusSignal(allowedRows.mapNotNull { it.model }, allowed) &&
            allowedRows.all {
                val r = it.row
                val s = it.signal
                r != null && r.isLaidOut && s != null && s.visibility == View.VISIBLE && s.drawable != null
            }
        val wifiReplacement = block.rows.any {
            val w = it.wifi
            w != null && w.visibility == View.VISIBLE && w.width > 0 &&
                it.nativeWifi != null && it.nativeWifi === block.nativeWifi
        }
        val hideCellular = hiddenSubs.isNotEmpty() && allowed.isEmpty()
        val maskWifi = wifiReplacement || (!network.wifiDefault && cellular)
        val mask = CarrierMask(
            hideMobile = hideCellular || cellular,
            hideWifi = maskWifi,
            hideAirplane = false,
        )
        SlotMaskHook.setCarrierMask(container, mask)
        block.maskContainerRef = WeakReference(container)

        for (parts in block.rows) {
            parts.cellularReady = cellular && parts.model?.subId in allowed
            parts.wifiReady = wifiReplacement && parts.nativeWifi != null && parts.nativeWifi === block.nativeWifi
            parts.signal?.alpha = if (parts.cellularReady) 1f else 0f
            parts.networkSlot?.alpha = if (parts.cellularReady || parts.wifiReady) 1f else 0f
        }
    }

    private fun releaseMask(block: CarrierBlock) {
        for (parts in block.rows) {
            parts.cellularReady = false
            parts.wifiReady = false
            parts.signal?.alpha = 0f
            parts.networkSlot?.alpha = 0f
        }
        val container = block.maskContainer ?: return
        SlotMaskHook.setCarrierMask(container, CarrierMask.EMPTY)
        block.maskContainerRef = null
    }

    private fun findNativeSignal(root: ViewGroup, subId: Int): View? {
        if (mobileSignalId == 0) return null
        val holder = findMobileGroup(root, subId) ?: return null
        val signal = holder.findViewById<View>(mobileSignalId) as? ImageView ?: return null
        return signal.takeIf { it.drawable != null && it.visibility == View.VISIBLE && isUsable(it) }
    }

    private fun findInlineBadge(bars: View): View? {
        if (mobileTypeId == 0) return null
        val parent = bars.parent as? ViewGroup ?: return null
        if (parent.visibility != View.VISIBLE || !isUsable(parent)) return null
        val badge = parent.findViewById<View>(mobileTypeId) as? ImageView ?: return null
        return badge.takeIf {
            it.parent === parent && it.visibility == View.VISIBLE && it.drawable != null &&
                isUsable(it) && it.alpha > 0f
        }
    }

    private fun findMobileGroup(root: ViewGroup, subId: Int): ViewGroup? {
        val container = findStatusContainer(root)
        if (container != null) {
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i) as? ViewGroup ?: continue
                if (readIntField(child, "subId") == subId) return child
            }
        }
        if (mobileGroupId == 0) return null
        val found = root.findViewById<View>(mobileGroupId) as? ViewGroup ?: return null
        return if (readIntField(found, "subId") == subId) found else null
    }

    private fun findNativeWifiGlyph(root: View): View? {
        if (wifiSignalId == 0) return null
        val signal = root.findViewById<View>(wifiSignalId) ?: return null
        if (wifiGroupId != 0) {
            var group = signal.parent as? View
            while (group != null && group !== root) {
                if (group.id == wifiGroupId) return group
                group = group.parent as? View
            }
        }
        return signal
    }

    private fun findStatusContainer(root: ViewGroup): ViewGroup? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 512) {
            val view = queue.removeFirst()
            if (view.javaClass.name == STATUS_ICON_CONTAINER_CLASS) return view as? ViewGroup
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
            }
        }
        return null
    }

    // ---------------------------------------------------------------- pure policy helpers

    private fun ownsRow(row: ViewGroup?): Boolean {
        if (row == null || !rowIndex.containsKey(row)) return false
        val parent = row.parent as? View ?: return false
        return ownsLayout(parent)
    }

    private fun hiddenSimIds(snapshot: IconTunerSnapshot, mobile: MobileSignalState): Set<Int> {
        if (!SimVisibilityPolicy.hides(snapshot.nonDefaultSimVisibility, IconSurface.CONTROL_CENTER)) {
            return emptySet()
        }
        return mobile.nonDefaultHiddenIds()
    }

    private fun hiddenCarrierSlots(snapshot: IconTunerSnapshot, mobile: MobileSignalState): Set<Int> {
        val hiddenSubs = hiddenSimIds(snapshot, mobile)
        if (hiddenSubs.isEmpty()) return emptySet()
        return hiddenSubs.mapNotNullTo(LinkedHashSet()) { subId ->
            slotOf(subId).takeIf { it in 0 until ROW_COUNT }
        }
    }

    private fun visibleRowCount(mobile: MobileSignalState, hiddenSlots: Set<Int>): Int =
        if (mobile.airplaneMode) 1
        else mobile.subscriptionOrder.count { slotOf(it) !in hiddenSlots }

    private fun resolveModels(
        mobile: MobileSignalState,
        wifiLevel: Int?,
        wifiDefault: Boolean,
        snapshot: IconTunerSnapshot,
        hiddenSimIds: Set<Int>,
        hiddenCarrierSlots: Set<Int>,
        slotOf: (Int) -> Int,
    ): List<CarrierRowModel> {
        val rows = (0 until ROW_COUNT).map { slot ->
            if (mobile.airplaneMode) {
                return@map CarrierRowModel(
                    slot = slot,
                    airplane = slot == 0,
                    wifiLevel = wifiLevel?.coerceIn(0, 4)?.takeIf { slot == 0 },
                )
            }
            if (slot in hiddenCarrierSlots) return@map CarrierRowModel(slot = slot)
            val subId = mobile.subscriptionOrder.firstOrNull { candidate ->
                slotOf(candidate) == slot
            } ?: return@map CarrierRowModel(slot = slot)

            val sim = mobile.sims[subId].takeUnless { subId in hiddenSimIds }
            val hasSignal = sim != null && !sim.nonTerrestrial && (sim.inService || sim.signalIconId != 0)
            val activeDataSim = mobile.sims[mobile.activeDataSubId]
            val rawType = sim
                ?.takeIf {
                    it.inService &&
                        (activeDataSim?.dataConnected == true ||
                            (wifiDefault && activeDataSim?.dataEnabled == true))
                }
                ?.showName
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 8 && it.none(Char::isISOControl) }
                ?.takeIf { subId == mobile.activeDataSubId || snapshot.ccCarrierShowNonDataType }
            val rowWifi = wifiLevel?.coerceIn(0, 4)?.takeIf { subId == mobile.activeDataSubId && wifiDefault }
            CarrierRowModel(
                slot = slot,
                subId = subId,
                hasSignalFlag = hasSignal,
                typeText = rawType,
                wifiLevel = rowWifi,
                typeSuppressed = rawType != null && wifiDefault &&
                    (snapshot.hideMobileTypeOnWifi || !snapshot.cellularTypeSingle),
            )
        }
        return if (snapshot.dataFirst && !mobile.airplaneMode) {
            rows.sortedBy { if (it.subId == mobile.activeDataSubId) -1 else it.slot }
        } else {
            rows
        }
    }

    private fun replacesStatusSignal(rows: List<CarrierRowModel>, subscriptions: Collection<Int>): Boolean {
        val represented = rows.filter { it.visible }
        return represented.isNotEmpty() &&
            represented.all { it.hasSignal } &&
            represented.mapNotNull { it.subId }.toSet() == subscriptions.toSet()
    }

    private fun resolveCarrierName(
        customName: CharSequence?,
        simName: CharSequence?,
        nativeName: CharSequence,
    ): CharSequence =
        customName?.takeIf { it.isNotBlank() }
            ?: simName?.takeIf { it.isNotBlank() }
            ?: nativeName

    private fun badgeTexts(snapshot: IconTunerSnapshot): List<String> = listOf(
        sanitizeBadgeText(0, snapshot.ccCarrierBadgeOne),
        sanitizeBadgeText(1, snapshot.ccCarrierBadgeTwo),
    )

    private fun sanitizeBadgeText(slot: Int, raw: String): String = raw.mapNotNull { ch ->
        when {
            ch.isWhitespace() -> ' '
            ch.isISOControl() -> null
            else -> ch
        }
    }.joinToString("").trim().ifBlank { (slot + 1).toString() }

    private fun availableTextWidth(availableWidth: Int, fixedWidth: Int): Int =
        (availableWidth.toLong() - fixedWidth.coerceAtLeast(0)).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    private fun singleBadgeWidth(available: Int, desired: Int, gap: Int, nameReserve: Int): Int =
        desired.coerceAtLeast(0)
            .coerceAtMost((available / 3).coerceAtLeast(0))
            .coerceAtMost(availableTextWidth(available, nameReserve.coerceAtLeast(0) + gap.coerceAtLeast(0)))

    private fun computeBadgeWidths(
        available: List<Int>,
        natural: List<Int>,
        gap: Int,
        nameReserve: Int,
    ): List<Int> {
        val desired = natural.maxOrNull()?.coerceAtLeast(0) ?: return emptyList()
        if (desired > 0 && available.all { singleBadgeWidth(it, desired, gap, nameReserve) >= desired }) {
            return available.map { desired }
        }
        return available.indices.map { i ->
            val own = natural[i].coerceAtLeast(0)
            if (own > 0 && singleBadgeWidth(available[i], own, gap, nameReserve) >= own) own else 0
        }
    }

    private fun computeGeometry(
        visibleRowHeights: List<Int>,
        fallbackHeight: Int,
        gap: Int,
        paddingTop: Int,
        paddingBottom: Int,
        rowCount: Int,
    ): InternalGeometry {
        val height = maxOf(visibleRowHeights.maxOrNull() ?: 0, fallbackHeight, 1)
        val spacing = gap.coerceAtLeast(0)
        val first = paddingTop + height / 2f
        val count = rowCount.coerceIn(1, 2)
        val second = if (count == 2) first + height + spacing else first
        val minHeight = paddingTop + paddingBottom + height * count + spacing * (count - 1)
        return InternalGeometry(first, second, minHeight, count)
    }

    private fun iconHeightPx(context: Context): Int {
        val resources = context.resources
        val configuration = resources.configuration
        val density = resources.displayMetrics.density
        iconHeights[resources]?.let { cached ->
            if (cached.configuration == configuration &&
                cached.density == density &&
                cached.assets.get() === resources.assets
            ) {
                return cached.pixels
            }
        }
        val resHeight = try {
            val id = resources.getIdentifier("status_bar_icon_height", "dimen", "com.android.systemui")
            if (id != 0) resources.getDimensionPixelSize(id) else null
        } catch (_: Throwable) {
            null
        }
        val pixels = resHeight?.takeIf { it > 0 } ?: round(20f * density).toInt().coerceAtLeast(1)
        iconHeights[resources] = IconHeight(Configuration(configuration), density, WeakReference(resources.assets), pixels)
        return pixels
    }

    private fun typeHeight(iconHeight: Int, density: Float, fontScale: Float): Int =
        maxOf(iconHeight, ceil(20f * density * fontScale).toInt()).coerceIn(1, 512)

    private fun slotOf(subId: Int): Int = try {
        SubscriptionManager.getSlotIndex(subId)
    } catch (_: Throwable) {
        INVALID_SLOT
    }

    private fun isUsable(view: View): Boolean =
        view.isAttachedToWindow && view.width > 0 && view.height > 0

    private fun readIntField(target: Any, name: String): Int? = try {
        val field = IconReflect.findField(target.javaClass, name) ?: return null
        val value = if (field.type == Int::class.javaPrimitiveType) field.getInt(target) else field.get(target)
        (value as? Number)?.toInt()
    } catch (_: Throwable) {
        null
    }

    private fun readOuter(target: Any, ownerClass: Class<*>): Any? = try {
        val fields = ArrayList<Field>()
        var current: Class<*>? = target.javaClass
        while (current != null && current != Any::class.java) {
            for (f in current.declaredFields) {
                if (ownerClass.isAssignableFrom(f.type)) fields.add(f)
            }
            current = current.superclass
        }
        fields.singleOrNull()?.apply { isAccessible = true }?.get(target)
    } catch (_: Throwable) {
        null
    }

    private inline fun guarded(label: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "$label failed", error)
        }
    }

    // ---------------------------------------------------------------- internal data structures

    private data class InternalGeometry(
        val firstCenter: Float,
        val secondCenter: Float,
        val minimumHeight: Int,
        val rowCount: Int,
    )

    private class IconHeight(
        val configuration: Configuration,
        val density: Float,
        val assets: WeakReference<AssetManager>,
        val pixels: Int,
    )

    private class CarrierViewState(view: View) {
        val params = (view.layoutParams as? LinearLayout.LayoutParams)?.let { LinearLayout.LayoutParams(it) }
        val visibility = view.visibility

        fun restore(view: View) {
            params?.let { view.layoutParams = LinearLayout.LayoutParams(it) }
            view.visibility = visibility
        }
    }

    private data class CarrierRowModel(
        val slot: Int,
        val subId: Int? = null,
        val hasSignalFlag: Boolean = false,
        val typeText: String? = null,
        val wifiLevel: Int? = null,
        val typeSuppressed: Boolean = false,
        val airplane: Boolean = false,
    ) {
        val visible: Boolean get() = subId != null || airplane
        val hasSignal: Boolean get() = visible && hasSignalFlag
        val hasWifi: Boolean get() = visible && wifiLevel != null
    }

    private data class CarrierRowRenderState(
        val model: CarrierRowModel,
        val signalIconId: Int?,
        val nativeSignal: CarrierNativeGlyph?,
        val signalWidth: Int,
        val signalHeight: Int,
        val densityDpi: Int,
        val fontScale: Float,
        val rtl: Boolean,
        val iconHeight: Int,
        val carrier: String,
        val badgeText: String,
        val typography: MobileTypeTypography,
        val small5Ga: Boolean,
        val showBadge: Boolean,
        val typeface: Typeface?,
        val textSizePx: Float,
        val wifi: CarrierNativeGlyph?,
        val wifiWidth: Int,
        val wifiHeight: Int,
    )

    private class CarrierLayoutInputs(size: Int) {
        private val values = IntArray(size)
        private var cursor = 0
        var changed = false
            private set

        fun begin() {
            cursor = 0
            changed = false
        }

        fun add(value: Int) {
            if (values[cursor] != value) {
                values[cursor] = value
                changed = true
            }
            cursor++
        }

        operator fun get(index: Int): Int = values[index]
    }

    private class CarrierRowParts(
        val slot: Int,
        row: LinearLayout,
        carrierText: TextView,
        signal: ImageView,
        badge: TextView,
        airplaneText: TextView,
        networkSlot: FrameLayout,
        wifi: ImageView,
        type: ImageView,
    ) {
        private val rowRef = WeakReference(row)
        private val carrierTextRef = WeakReference(carrierText)
        private val signalRef = WeakReference(signal)
        private val badgeRef = WeakReference(badge)
        private val airplaneTextRef = WeakReference(airplaneText)
        private val networkSlotRef = WeakReference(networkSlot)
        private val wifiRef = WeakReference(wifi)
        private val typeRef = WeakReference(type)

        val row: LinearLayout? get() = rowRef.get()
        val carrierText: TextView? get() = carrierTextRef.get()
        val signal: ImageView? get() = signalRef.get()
        val badge: TextView? get() = badgeRef.get()
        val airplaneText: TextView? get() = airplaneTextRef.get()
        val networkSlot: FrameLayout? get() = networkSlotRef.get()
        val wifi: ImageView? get() = wifiRef.get()
        val type: ImageView? get() = typeRef.get()

        var nativeCarrierText: CharSequence = carrierText.text
        var nativeCarrierColors: ColorStateList? = null
        var appliedCarrierColors: ColorStateList? = null
        val networkFade = CarrierNetworkCrossfade(type, wifi, networkSlot)

        val rowState = CarrierViewState(row)
        val textState = CarrierViewState(carrierText)
        val gravity = row.gravity
        val baselineAligned = row.isBaselineAligned
        val contentDescription = row.contentDescription
        val textSize = carrierText.textSize
        val maxWidth = carrierText.maxWidth
        val ellipsize = carrierText.ellipsize
        val fontPadding = carrierText.includeFontPadding
        var showHd: Boolean? = null
        var hd: CarrierViewState? = null
        var plus: CarrierViewState? = null

        var nativeSignal: CarrierNativeGlyph? = null
        var nativeWifi: CarrierNativeGlyph? = null
        var typeBitmap: Bitmap? = null
        var model: CarrierRowModel? = null
        var cellularReady = false
        var wifiReady = false
        var typeSuppressed = false
        var networkWidth = 0
        val badgeDrawable = GradientDrawable()
        var badgeTint: Int? = null
        var badgeDensity = 0f
        var rendered: CarrierRowRenderState? = null
    }

    private class CarrierBlock(
        layout: LinearLayout,
        val rows: List<CarrierRowParts>,
        separator: View?,
        keyguardSeparator: View?,
    ) {
        private val layoutRef = WeakReference(layout)
        private val separatorRef = separator?.let(::WeakReference)
        private val keyguardSeparatorRef = keyguardSeparator?.let(::WeakReference)

        val layout: LinearLayout? get() = layoutRef.get()
        val separator: View? get() = separatorRef?.get()
        val keyguardSeparator: View? get() = keyguardSeparatorRef?.get()

        val originalChildren = (0 until layout.childCount).map { WeakReference(layout.getChildAt(it)) }
        val orientation = layout.orientation
        val minimumHeight = layout.minimumHeight
        val gravity = layout.gravity
        val separatorState = separator?.let(::CarrierViewState)
        val keyguardSeparatorState = keyguardSeparator?.let(::CarrierViewState)
        val clipChildren = layout.clipChildren

        val rowSlack = IntArray(2)
        var compact = false
        var geometry: InternalGeometry? = null
        val geometryInputs = CarrierLayoutInputs(6 + rows.size * 3)
        val presentationInputs = CarrierLayoutInputs(6 + rows.size * 9)
        var presentationValid = false
        var observerRef: WeakReference<ViewTreeObserver>? = null
        var preDraw: ViewTreeObserver.OnPreDrawListener? = null
        var attachListener: View.OnAttachStateChangeListener? = null
        var maskContainerRef: WeakReference<ViewGroup>? = null
        val maskContainer: ViewGroup? get() = maskContainerRef?.get()
        var nativeWifi: CarrierNativeGlyph? = null
    }

    // ---------------------------------------------------------------- native glyph mirror

    /** Weak identity token for fingerprint lists so cached appearances never retain Views strongly. */
    private class WeakIdentity(target: Any?) {
        private val ref = WeakReference(target)
        private val hash = System.identityHashCode(target)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is WeakIdentity) return false
            val a = ref.get()
            val b = other.ref.get()
            return if (a == null && b == null) hash == other.hash else a != null && a === b
        }

        override fun hashCode(): Int = hash
    }

    /** Replays native binder artwork into a Picture even when its original slot is masked. */
    private class CarrierNativeGlyph(
        source: View,
        children: List<View>? = null,
    ) : Drawable() {
        private val sourceRef = WeakReference(source)
        private val childrenRefs = children?.map(::WeakReference)
        val hasChildren: Boolean get() = childrenRefs != null

        var picture = Picture()
            private set
        private val paint = Paint()
        private var appearance: List<Any?>? = null

        override fun getIntrinsicWidth(): Int = picture.width
        override fun getIntrinsicHeight(): Int = picture.height

        fun matches(candidateSource: View, candidateChildren: List<View>?): Boolean {
            if (sourceRef.get() !== candidateSource) return false
            val refs = childrenRefs
            if (refs == null && candidateChildren == null) return true
            if (refs == null || candidateChildren == null || refs.size != candidateChildren.size) return false
            for (i in refs.indices) {
                if (refs[i].get() !== candidateChildren[i]) return false
            }
            return true
        }

        fun update(): Boolean {
            val source = sourceRef.get() ?: return false
            if (source.width <= 0 || source.height <= 0) return picture.width > 0
            val children = childrenRefs?.mapNotNull { it.get() }
            if (childrenRefs != null && children?.size != childrenRefs.size) return false

            val next = buildList {
                add(source.width)
                add(source.height)
                val group = source as? ViewGroup
                if (group == null) {
                    addArtwork(source)
                } else {
                    if (children != null) {
                        add(source.scrollX)
                        add(source.scrollY)
                    }
                    val count = children?.size ?: group.childCount
                    for (i in 0 until count) {
                        val child = children?.get(i) ?: group.getChildAt(i)
                        add(WeakIdentity(child))
                        add(child.visibility)
                        if (children == null) add(child.alpha)
                        add(child.left)
                        add(child.top)
                        add(child.translationX)
                        add(child.translationY)
                        if (children != null) {
                            add(child.scaleX)
                            add(child.scaleY)
                            add(child.pivotX)
                            add(child.pivotY)
                            add(child.rotation)
                        }
                        add(child.width)
                        add(child.height)
                        addArtwork(child)
                    }
                }
            }
            if (next == appearance) return true

            val nextPicture = Picture()
            val canvas = nextPicture.beginRecording(source.width, source.height)
            try {
                if (children == null) {
                    source.draw(canvas)
                } else {
                    for (child in children) {
                        val save = canvas.save()
                        try {
                            canvas.translate(
                                (child.left - source.scrollX).toFloat(),
                                (child.top - source.scrollY).toFloat(),
                            )
                            canvas.concat(child.matrix)
                            child.draw(canvas)
                        } finally {
                            canvas.restoreToCount(save)
                        }
                    }
                }
            } finally {
                nextPicture.endRecording()
            }
            picture = nextPicture
            appearance = next
            invalidateSelf()
            return true
        }

        private fun MutableList<Any?>.addArtwork(view: View) {
            when (view) {
                is ImageView -> {
                    val drawable = view.drawable
                    add(WeakIdentity(drawable))
                    add(drawable?.level)
                    add(drawable?.alpha)
                    add((drawable as? BitmapDrawable)?.bitmap?.generationId)
                    if (drawable?.javaClass?.name == MOBILE_TYPE_DRAWABLE_CLASS) {
                        add(IconReflect.getField(drawable, "mMobileType") as? String)
                    }
                    add(view.imageTintList)
                    add(view.imageMatrix)
                    add(view.imageAlpha)
                    add(view.colorFilter)
                    add(drawable?.colorFilter)
                }
                is TextView -> {
                    add(view.text.toString())
                    add(view.currentTextColor)
                    add(view.textSize)
                }
            }
        }

        override fun draw(canvas: Canvas) {
            if (picture.width <= 0 || picture.height <= 0 || paint.alpha == 0) return
            val save = canvas.saveLayer(
                bounds.left.toFloat(),
                bounds.top.toFloat(),
                bounds.right.toFloat(),
                bounds.bottom.toFloat(),
                paint,
            )
            try {
                canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                canvas.scale(
                    bounds.width().toFloat() / picture.width,
                    bounds.height().toFloat() / picture.height,
                )
                canvas.drawPicture(picture)
            } finally {
                canvas.restoreToCount(save)
            }
        }

        override fun setAlpha(alpha: Int) {
            if (paint.alpha != alpha) {
                paint.alpha = alpha
                invalidateSelf()
            }
        }

        override fun getAlpha(): Int = paint.alpha

        override fun getColorFilter(): ColorFilter? = paint.colorFilter

        override fun setColorFilter(colorFilter: ColorFilter?) {
            if (paint.colorFilter != colorFilter) {
                paint.colorFilter = colorFilter
                invalidateSelf()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // ---------------------------------------------------------------- network crossfade

    private enum class CarrierNetworkMode { EMPTY, CELLULAR, WIFI }

    /** Crossfades between cellular type bitmap and Wi-Fi glyph inside the trailing network slot. */
    private class CarrierNetworkCrossfade(
        cellular: ImageView,
        wifi: ImageView,
        networkSlot: FrameLayout,
    ) {
        private val cellularRef = WeakReference(cellular)
        private val wifiRef = WeakReference(wifi)
        private val slotRef = WeakReference(networkSlot)
        private val choreographer = Choreographer.getInstance()

        private var framePosted = false
        private var startedAt = 0L
        private var startCellular = 0f
        private var startWifi = 0f
        private var cellularAlpha = 0f
        private var wifiAlpha = 0f
        private var targetCellular = 0f
        private var targetWifi = 0f
        private var mode = CarrierNetworkMode.EMPTY
        private var pendingEmpty: Runnable? = null

        private val frame = Choreographer.FrameCallback {
            framePosted = false
            val progress = ((SystemClock.uptimeMillis() - startedAt).toFloat() / FADE_MS).coerceIn(0f, 1f)
            val eased = progress * progress * (3f - 2f * progress)
            cellularAlpha = startCellular + (targetCellular - startCellular) * eased
            wifiAlpha = startWifi + (targetWifi - startWifi) * eased
            applyAlphas()
            if (progress < 1f) {
                postFrame()
            } else if (mode == CarrierNetworkMode.EMPTY) {
                slotRef.get()?.visibility = View.GONE
            }
        }

        fun select(next: CarrierNetworkMode) {
            if (next == CarrierNetworkMode.EMPTY && mode != CarrierNetworkMode.EMPTY) {
                if (pendingEmpty == null) {
                    pendingEmpty = Runnable {
                        pendingEmpty = null
                        transitionTo(CarrierNetworkMode.EMPTY)
                    }.also { IconReflect.mainHandler.postDelayed(it, EMPTY_GRACE_MS) }
                }
                return
            }
            pendingEmpty?.let(IconReflect.mainHandler::removeCallbacks)
            pendingEmpty = null
            if (next == mode) return
            transitionTo(next)
        }

        private fun transitionTo(next: CarrierNetworkMode) {
            val firstPaint = mode == CarrierNetworkMode.EMPTY && !framePosted
            cancelFrame()
            mode = next
            if (next != CarrierNetworkMode.EMPTY) {
                slotRef.get()?.visibility = View.VISIBLE
            }
            targetCellular = if (next == CarrierNetworkMode.CELLULAR) 1f else 0f
            targetWifi = if (next == CarrierNetworkMode.WIFI) 1f else 0f
            if (firstPaint) {
                cellularAlpha = targetCellular
                wifiAlpha = targetWifi
                applyAlphas()
                return
            }
            startCellular = cellularAlpha
            startWifi = wifiAlpha
            startedAt = SystemClock.uptimeMillis()
            postFrame()
        }

        private fun postFrame() {
            if (framePosted) return
            framePosted = true
            choreographer.postFrameCallback(frame)
        }

        private fun cancelFrame() {
            if (framePosted) choreographer.removeFrameCallback(frame)
            framePosted = false
        }

        private fun applyAlphas() {
            cellularRef.get()?.alpha = cellularAlpha
            wifiRef.get()?.alpha = wifiAlpha
        }

        fun clear() {
            pendingEmpty?.let(IconReflect.mainHandler::removeCallbacks)
            pendingEmpty = null
            cancelFrame()
            mode = CarrierNetworkMode.EMPTY
            cellularAlpha = 0f
            wifiAlpha = 0f
            applyAlphas()
            slotRef.get()?.visibility = View.GONE
        }

        private companion object {
            const val FADE_MS = 260f
            const val EMPTY_GRACE_MS = 900L
        }
    }
}
