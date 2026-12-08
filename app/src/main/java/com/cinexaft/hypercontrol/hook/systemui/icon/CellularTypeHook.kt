package com.cinexaft.hypercontrol.hook.systemui.icon

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.SparseArray
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Unconditional SystemUI hooks for cellular network-type display:
 * separate single-SIM type flag, type ordering, small 5GA suffix, and custom typography.
 */
object CellularTypeHook {
    private const val POLICY_CLASS = "com.android.systemui.MiuiOperatorCustomizedPolicy"
    private const val CONFIG_CLASS = "com.miui.interfaces.IOperatorCustomizedPolicy\$OperatorConfig"
    private const val DRAWABLE_CLASS = "com.miui.systemui.statusbar.views.MobileTypeDrawable"
    private const val BINDER_CLASS = "com.android.systemui.statusbar.pipeline.mobile.ui.binder.MiuiMobileIconBinder"
    private const val MOBILE_VIEW_CLASS = "com.android.systemui.statusbar.pipeline.mobile.ui.view.ModernStatusBarMobileView"

    @Volatile
    private var policyRef: WeakReference<Any>? = null
    @Volatile
    private var operatorConfigMethod: Method? = null
    @Volatile
    private var drawableClassRef: Class<*>? = null
    @Volatile
    private var drawableMeasureMethod: Method? = null
    @Volatile
    private var mobileTypeSingleViewId: Int = 0
    @Volatile
    private var lastDisableClipping: ((ViewGroup) -> Unit)? = null

    private val originalSingleFlags = WeakHashMap<Any, Boolean>()
    private val boundMobileViews = WeakHashMap<ViewGroup, Boolean>()
    private val trackedContainers = WeakHashMap<ViewGroup, Boolean>()
    private val singleTypeTextViews = WeakHashMap<TextView, Boolean>()
    private val trackedDrawables = WeakHashMap<Drawable, Boolean>()
    private val trackedTypeImageViews = WeakHashMap<ImageView, Boolean>()

    private val typographyPaints = WeakHashMap<Paint, SavedFont>()
    private val typographyTexts = WeakHashMap<TextView, SavedFont>()

    private val typeOrder = SeparateTypeOrderController()
    private val smallSuffixPaint = ThreadLocal.withInitial { Paint(Paint.ANTI_ALIAS_FLAG) }

    private data class DrawableFields(
        val label: Field,
        val mainPaint: Field,
        val width: Field,
        val height: Field,
        val extraWidth: Field,
        val doublePlus: Field,
    )

    private data class DrawState(
        val originalLabel: String,
        val parts: SmallMobileTypeLabel,
    )

    private class SavedFont(
        val size: Float,
        val face: Typeface?,
        val axes: String?,
    ) {
        var appliedSize: Float = size
        var appliedFace: Typeface? = face
        var appliedAxes: String? = axes
    }

    fun install(loader: ClassLoader) {
        hookOperatorConfig(loader)
        hookSmall5GaTextView()
        val drawableClass = hookMobileTypeDrawable(loader)
        hookMobileIconBinder(loader, drawableClass)
    }

    fun onConfigChanged(prev: IconTunerSnapshot, next: IconTunerSnapshot) {
        val singleChanged = prev.cellularTypeSingle != next.cellularTypeSingle
        val orderChanged = prev.effectiveTypeOrder != next.effectiveTypeOrder
        val small5GaChanged = prev.small5Ga != next.small5Ga
        val typographyChanged = prev.typography != next.typography
        if (!singleChanged && !orderChanged && !small5GaChanged && !typographyChanged) return

        if (small5GaChanged || typographyChanged) {
            MobileTypeRenderer.clearCache()
        }

        IconReflect.runOnMain {
            if (singleChanged) {
                refreshOperatorConfig()
            }
            if (orderChanged) {
                refreshTypeOrder(next.effectiveTypeOrder)
            }
            if (typographyChanged) {
                refreshTypography(next.typography)
            }
            if (small5GaChanged) {
                refreshSmall5Ga()
            } else if (typographyChanged) {
                remeasureAllDrawables()
            }
        }
    }

    fun onContainerLayout(container: ViewGroup, disableClipping: (ViewGroup) -> Unit) {
        trackedContainers[container] = true
        lastDisableClipping = disableClipping
        val mode = IconTunerSnapshot.current().effectiveTypeOrder
        if (mode != IconTunerSnapshot.TYPE_ORDER_RIGHT && mode != IconTunerSnapshot.TYPE_ORDER_LEFT) {
            return
        }
        try {
            typeOrder.onContainerLayout(container, mode, disableClipping)
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "Separate type container layout failed", error)
        }
    }

    // ---- 1. cellularTypeSingle ----

    private fun hookOperatorConfig(loader: ClassLoader) {
        val policyClass = IconReflect.loadClass(loader, POLICY_CLASS) ?: return
        val configClass = IconReflect.loadClass(loader, CONFIG_CLASS) ?: return
        val singleField = IconReflect.findField(configClass, "showMobileDataTypeSingle")
            ?.takeIf { it.type == Boolean::class.javaPrimitiveType } ?: return
        val method = IconReflect.findMethod(policyClass, "getMiuiOperatorConfig", Int::class.javaPrimitiveType!!)
            ?.takeIf { it.returnType == configClass } ?: return
        operatorConfigMethod = method

        IconReflect.hookAllConstructors(policyClass, XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            chain.thisObject?.let { policyRef = WeakReference(it) }
            result
        })

        IconReflect.hookMethod(method, XposedInterface.Hooker { chain ->
            chain.thisObject?.let { policyRef = WeakReference(it) }
            val config = chain.proceed()
            if (config != null && configClass.isInstance(config)) {
                try {
                    if (IconTunerSnapshot.current().cellularTypeSingle) {
                        synchronized(originalSingleFlags) {
                            if (!originalSingleFlags.containsKey(config)) {
                                originalSingleFlags[config] = singleField.getBoolean(config)
                            }
                        }
                        singleField.setBoolean(config, true)
                    } else {
                        val original = synchronized(originalSingleFlags) { originalSingleFlags.remove(config) }
                        if (original != null) {
                            singleField.setBoolean(config, original)
                        }
                    }
                } catch (error: Throwable) {
                    Log.w(IconReflect.TAG, "showMobileDataTypeSingle update failed", error)
                }
            }
            config
        })
    }

    private fun refreshOperatorConfig() {
        val policy = policyRef?.get() ?: return
        val method = operatorConfigMethod ?: IconReflect.findMethod(
            policy.javaClass,
            "getMiuiOperatorConfig",
            Int::class.javaPrimitiveType!!,
        ) ?: return
        val flows = IconReflect.getField(policy, "configFlows") as? Map<*, *>
        @Suppress("UNCHECKED_CAST")
        val configs = IconReflect.getField(policy, "mOperatorConfigs") as? SparseArray<Any>
        val flowBySlot = LinkedHashMap<Int, Any?>()
        flows?.entries?.toList()?.forEach { (slot, flow) ->
            val id = (slot as? Number)?.toInt() ?: return@forEach
            flowBySlot[id] = flow
        }
        if (configs != null) {
            for (i in 0 until configs.size()) {
                flowBySlot.putIfAbsent(configs.keyAt(i), null)
            }
        }
        for ((slotId, flow) in flowBySlot) {
            try {
                val config = method.invoke(policy, slotId) ?: continue
                configs?.put(slotId, config)
                if (flow != null) {
                    IconReflect.setFlowValue(flow, config)
                }
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Operator config refresh failed for slot $slotId", error)
            }
        }
    }

    // ---- 2. small5Ga TextView ----

    private fun hookSmall5GaTextView() {
        IconReflect.hookMethod(
            TextView::class.java,
            "setText",
            CharSequence::class.java,
            TextView.BufferType::class.java,
            hooker = XposedInterface.Hooker { chain ->
                val view = chain.thisObject as? TextView ?: return@Hooker chain.proceed()
                val targetId = resolveSingleTypeViewId(view)
                if (targetId == 0 || view.id != targetId) return@Hooker chain.proceed()
                singleTypeTextViews[view] = true
                if (!IconTunerSnapshot.current().small5Ga) return@Hooker chain.proceed()
                val label = chain.getArg(0) as? CharSequence ?: return@Hooker chain.proceed()
                val parts = MobileTypeLabelStyle.small5GaParts(label.toString())
                    ?: return@Hooker chain.proceed()
                val styled = SpannableString(parts.baseText + parts.suffixText)
                styled.setSpan(
                    RelativeSizeSpan(MobileTypeLabelStyle.SMALL_5GA_SUFFIX_SCALE),
                    parts.baseText.length,
                    parts.baseText.length + parts.suffixText.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                chain.proceed(arrayOf(styled, chain.getArg(1)))
            },
        )
    }

    private fun resolveSingleTypeViewId(view: View): Int {
        val cached = mobileTypeSingleViewId
        if (cached != 0) return cached
        val resolved = try {
            IconReflect.idOf(view.resources, "mobile_type_single")
        } catch (_: Throwable) {
            0
        }
        if (resolved != 0) mobileTypeSingleViewId = resolved
        return resolved
    }

    // ---- 3. MobileTypeDrawable (typography + small5Ga) ----

    private fun hookMobileTypeDrawable(loader: ClassLoader): Class<*>? {
        val drawableClass = IconReflect.loadClass(loader, DRAWABLE_CLASS) ?: return null
        drawableClassRef = drawableClass

        val measureMethod = IconReflect.findMethod(drawableClass, "measure", 0)
        drawableMeasureMethod = measureMethod
        val drawMethod = IconReflect.findMethod(drawableClass, "draw", 1)

        val fields = resolveDrawableFields(drawableClass)

        if (measureMethod != null) {
            IconReflect.hookMethod(measureMethod, XposedInterface.Hooker { chain ->
                val target = chain.thisObject
                if (target is Drawable) {
                    synchronized(trackedDrawables) { trackedDrawables[target] = true }
                }
                if (target != null) {
                    try {
                        val typo = IconTunerSnapshot.current().typography
                        nativePaints(target).forEach { applyTypography(it, typo) }
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "Drawable typography apply failed", error)
                    }
                }
                val result = chain.proceed()
                if (target != null && fields != null && IconTunerSnapshot.current().small5Ga) {
                    try {
                        applySmall5GaMetrics(target, fields)
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "Native 5GA measure failed", error)
                    }
                }
                result
            })
        }

        if (drawMethod != null && fields != null) {
            IconReflect.hookMethod(drawMethod, XposedInterface.Hooker { chain ->
                val target = chain.thisObject ?: return@Hooker chain.proceed()
                var drawState: DrawState? = null
                if (IconTunerSnapshot.current().small5Ga) {
                    try {
                        val raw = fields.label.get(target) as? String
                        val parts = MobileTypeLabelStyle.small5GaParts(raw)
                        if (raw != null && parts != null && !fields.doublePlus.getBoolean(target)) {
                            fields.label.set(target, parts.baseText)
                            drawState = DrawState(raw, parts)
                        }
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "Native 5GA draw prep failed", error)
                    }
                }
                val result = try {
                    chain.proceed()
                } finally {
                    if (drawState != null) {
                        try {
                            fields.label.set(target, drawState.originalLabel)
                        } catch (_: Throwable) {
                        }
                    }
                }
                if (drawState != null) {
                    try {
                        val canvas = chain.getArg(0) as? Canvas
                        val mainPaint = fields.mainPaint.get(target) as? Paint
                        if (canvas != null && mainPaint != null) {
                            val suffix = prepareSmallSuffixPaint(mainPaint)
                            canvas.drawText(
                                drawState.parts.suffixText,
                                fields.width.getInt(target).toFloat(),
                                fields.height.getInt(target).toFloat(),
                                suffix,
                            )
                        }
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "Native 5GA suffix draw failed", error)
                    }
                }
                result
            })
        }

        return drawableClass
    }

    private fun resolveDrawableFields(drawableClass: Class<*>): DrawableFields? {
        val label = IconReflect.findField(drawableClass, "mMobileType") ?: return null
        val mainPaint = IconReflect.findField(drawableClass, "mMobileTypeTextPaint") ?: return null
        val width = IconReflect.findField(drawableClass, "mWidth") ?: return null
        val height = IconReflect.findField(drawableClass, "mHeight") ?: return null
        val extraWidth = IconReflect.findField(drawableClass, "mExtraWidth") ?: return null
        val doublePlus = IconReflect.findField(drawableClass, "mShowMobileTypeDoublePlus") ?: return null
        return DrawableFields(label, mainPaint, width, height, extraWidth, doublePlus)
    }

    private fun applySmall5GaMetrics(target: Any, fields: DrawableFields) {
        val raw = fields.label.get(target) as? String ?: return
        val parts = MobileTypeLabelStyle.small5GaParts(raw) ?: return
        if (fields.doublePlus.getBoolean(target)) return
        val mainPaint = fields.mainPaint.get(target) as? Paint ?: return
        val suffix = prepareSmallSuffixPaint(mainPaint)
        val bounds = Rect()
        mainPaint.getTextBounds(parts.baseText, 0, parts.baseText.length, bounds)
        fields.width.setInt(target, ceil(mainPaint.measureText(parts.baseText).toDouble()).toInt())
        fields.height.setInt(target, bounds.height() + bounds.bottom)
        fields.extraWidth.setInt(target, ceil(suffix.measureText(parts.suffixText).toDouble()).toInt())
        (target as? Drawable)?.invalidateSelf()
    }

    private fun prepareSmallSuffixPaint(mainPaint: Paint): Paint {
        val paint = smallSuffixPaint.get() ?: Paint(Paint.ANTI_ALIAS_FLAG).also(smallSuffixPaint::set)
        paint.set(mainPaint)
        paint.textSize = mainPaint.textSize * MobileTypeLabelStyle.SMALL_5GA_SUFFIX_SCALE
        return paint
    }

    private fun refreshSmall5Ga() {
        val seenTexts = IdentityHashMap<TextView, Boolean>()
        singleTypeTextViews.keys.toList().forEach { seenTexts[it] = true }
        boundMobileViews.keys.toList().forEach { root ->
            findViewByName(root, "mobile_type_single")?.let { if (it is TextView) seenTexts[it] = true }
        }
        seenTexts.keys.forEach { view ->
            try {
                view.text?.toString()?.let(view::setText)
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Single 5GA label refresh failed", error)
            }
        }
        remeasureAllDrawables()
    }

    private fun remeasureAllDrawables() {
        val measure = drawableMeasureMethod
        val drawables = synchronized(trackedDrawables) { trackedDrawables.keys.toList() }
        drawables.forEach { drawable ->
            try {
                (measure ?: IconReflect.findMethod(drawable.javaClass, "measure", 0))?.invoke(drawable)
                drawable.invalidateSelf()
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Drawable remeasure failed", error)
            }
        }
        val imageViews = IdentityHashMap<ImageView, Boolean>()
        trackedTypeImageViews.keys.toList().forEach { imageViews[it] = true }
        val drawableClass = drawableClassRef
        if (drawableClass != null) {
            boundMobileViews.keys.toList().forEach { root ->
                visitViews(root) { view ->
                    if (view is ImageView && drawableClass.isInstance(view.drawable)) {
                        imageViews[view] = true
                    }
                }
            }
        }
        imageViews.keys.forEach { iv ->
            try {
                iv.requestLayout()
                iv.invalidate()
            } catch (_: Throwable) {
            }
        }
    }

    // ---- 4. MiuiMobileIconBinder (typeOrder + typography) ----

    private fun hookMobileIconBinder(loader: ClassLoader, drawableClass: Class<*>?) {
        val binderClass = IconReflect.loadClass(loader, BINDER_CLASS) ?: return

        // updateMobileTypeSize(Context, MobileTypeDrawable): restore paints before host updates size
        if (drawableClass != null) {
            binderClass.declaredMethods.firstOrNull { method ->
                method.name == "updateMobileTypeSize" &&
                    method.parameterTypes.contentEquals(arrayOf(Context::class.java, drawableClass))
            }?.let { method ->
                IconReflect.hookMethod(method, XposedInterface.Hooker { chain ->
                    chain.getArg(1)?.let { drawable ->
                        try {
                            nativePaints(drawable).forEach { paint ->
                                typographyPaints.remove(paint)?.let { restorePaint(paint, it) }
                            }
                        } catch (error: Throwable) {
                            Log.w(IconReflect.TAG, "updateMobileTypeSize paint restore failed", error)
                        }
                    }
                    chain.proceed()
                })
            }
        }

        // bind(ViewGroup, LocationBasedMobileViewModel, MiuiMobileIconViewModel, MobileViewLogger)
        binderClass.declaredMethods.firstOrNull { method ->
            method.name == "bind" &&
                method.parameterTypes.size == 4 &&
                method.parameterTypes[0] == ViewGroup::class.java
        }?.let { method ->
            IconReflect.hookMethod(method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val root = chain.getArg(0) as? ViewGroup ?: return@Hooker result
                boundMobileViews[root] = true
                val snapshot = IconTunerSnapshot.current()
                if (snapshot.effectiveTypeOrder != IconTunerSnapshot.TYPE_ORDER_DEFAULT) {
                    applyTypeOrder(root, snapshot.effectiveTypeOrder)
                }
                recoverBoundViews(root, snapshot.typography, snapshot.small5Ga)
                result
            })
        }

        // access$bind$updateMobileLayoutParams(TextView, ...): restore before, re-apply after
        binderClass.declaredMethods.firstOrNull { method ->
            method.name == "access\$bind\$updateMobileLayoutParams" &&
                method.parameterTypes.size == 6 &&
                method.parameterTypes[0] == TextView::class.java
        }?.let { method ->
            IconReflect.hookMethod(method, XposedInterface.Hooker { chain ->
                val textView = chain.getArg(0) as? TextView
                if (textView != null) {
                    singleTypeTextViews[textView] = true
                    try {
                        typographyTexts.remove(textView)?.let { restoreTextView(textView, it) }
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "TextView typography restore failed", error)
                    }
                }
                val result = chain.proceed()
                if (textView != null) {
                    try {
                        applyTypography(textView, IconTunerSnapshot.current().typography)
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "TextView typography apply failed", error)
                    }
                }
                result
            })
        }
    }

    private fun recoverBoundViews(root: ViewGroup, typography: MobileTypeTypography, small5Ga: Boolean) {
        val drawableClass = drawableClassRef
        visitViews(root) { view ->
            try {
                if (view is TextView && view.id != View.NO_ID && view.id == resolveSingleTypeViewId(view)) {
                    singleTypeTextViews[view] = true
                    applyTypography(view, typography)
                } else if (view is ImageView && drawableClass != null && drawableClass.isInstance(view.drawable)) {
                    val drawable = view.drawable
                    trackedTypeImageViews[view] = true
                    synchronized(trackedDrawables) { trackedDrawables[drawable] = true }
                    if (typography.enabled || small5Ga) {
                        (drawableMeasureMethod ?: IconReflect.findMethod(drawable.javaClass, "measure", 0))
                            ?.invoke(drawable)
                        view.requestLayout()
                        view.invalidate()
                    }
                }
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "Bound view recovery failed", error)
            }
        }
    }

    // ---- Typography helpers ----

    private fun nativePaints(target: Any): List<Paint> = listOf("mMobileTypeTextPaint", "mMobileTypePlusPaint")
        .mapNotNull { IconReflect.getField(target, it) as? Paint }

    private fun captureFont(paint: Paint): SavedFont =
        SavedFont(paint.textSize, paint.typeface, paint.fontVariationSettings)

    private fun restorePaint(paint: Paint, saved: SavedFont) {
        if (paint.textSize == saved.appliedSize) {
            paint.textSize = saved.size
        }
        if (paint.typeface == saved.appliedFace && paint.fontVariationSettings == saved.appliedAxes) {
            paint.typeface = saved.face
            paint.fontVariationSettings = saved.axes
        }
    }

    private fun applyTypography(paint: Paint, config: MobileTypeTypography) {
        typographyPaints.remove(paint)?.let { restorePaint(paint, it) }
        if (!config.enabled) return
        val saved = captureFont(paint)
        config.applyTo(paint)
        saved.appliedSize = paint.textSize
        saved.appliedFace = paint.typeface
        saved.appliedAxes = paint.fontVariationSettings
        typographyPaints[paint] = saved
    }

    private fun restoreTextView(view: TextView, saved: SavedFont) {
        if (view.textSize == saved.appliedSize) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, saved.size)
        }
        if (view.typeface == saved.appliedFace && view.fontVariationSettings == saved.appliedAxes) {
            view.typeface = saved.face
            view.fontVariationSettings = saved.axes
        }
    }

    private fun applyTypography(view: TextView, config: MobileTypeTypography) {
        typographyTexts.remove(view)?.let { restoreTextView(view, it) }
        if (!config.enabled) return
        val saved = captureFont(view.paint)
        val scratch = Paint(view.paint)
        config.applyTo(scratch)
        view.typeface = scratch.typeface
        view.fontVariationSettings = scratch.fontVariationSettings
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, scratch.textSize)
        saved.appliedSize = view.textSize
        saved.appliedFace = view.typeface
        saved.appliedAxes = view.fontVariationSettings
        typographyTexts[view] = saved
    }

    private fun refreshTypography(config: MobileTypeTypography) {
        if (!config.enabled) {
            typographyPaints.entries.toList().forEach { (paint, saved) ->
                try {
                    restorePaint(paint, saved)
                } catch (_: Throwable) {
                }
            }
            typographyPaints.clear()
            typographyTexts.entries.toList().forEach { (view, saved) ->
                try {
                    restoreTextView(view, saved)
                } catch (_: Throwable) {
                }
            }
            typographyTexts.clear()
            return
        }
        val seenTexts = IdentityHashMap<TextView, Boolean>()
        singleTypeTextViews.keys.toList().forEach { seenTexts[it] = true }
        boundMobileViews.keys.toList().forEach { root ->
            findViewByName(root, "mobile_type_single")?.let { if (it is TextView) seenTexts[it] = true }
        }
        seenTexts.keys.forEach { view ->
            try {
                applyTypography(view, config)
            } catch (error: Throwable) {
                Log.w(IconReflect.TAG, "TextView typography refresh failed", error)
            }
        }
    }

    // ---- Type order helpers ----

    private fun applyTypeOrder(root: ViewGroup, mode: Int) {
        if (root.javaClass.name != MOBILE_VIEW_CLASS) return
        try {
            val signal = findViewByName(root, "mobile_signal_container") ?: return
            val text = findViewByName(root, "mobile_type_single") as? TextView ?: return
            typeOrder.bind(root, signal, text, mode)
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "Separate type order update failed", error)
        }
    }

    private fun refreshTypeOrder(mode: Int) {
        typeOrder.retire()
        if (mode != IconTunerSnapshot.TYPE_ORDER_DEFAULT) {
            boundMobileViews.keys.toList().forEach { root -> applyTypeOrder(root, mode) }
            val disableClipping = lastDisableClipping
            if (disableClipping != null &&
                (mode == IconTunerSnapshot.TYPE_ORDER_RIGHT || mode == IconTunerSnapshot.TYPE_ORDER_LEFT)
            ) {
                trackedContainers.keys.toList().forEach { container ->
                    try {
                        typeOrder.onContainerLayout(container, mode, disableClipping)
                    } catch (error: Throwable) {
                        Log.w(IconReflect.TAG, "Separate type container refresh failed", error)
                    }
                }
            }
        }
        trackedContainers.keys.toList().forEach { container ->
            try {
                container.requestLayout()
                container.invalidate()
            } catch (_: Throwable) {
            }
        }
    }

    // ---- View traversal utilities ----

    private fun findViewByName(root: ViewGroup, name: String): View? {
        val id = try {
            IconReflect.idOf(root.resources, name)
        } catch (_: Throwable) {
            0
        }
        return if (id != 0) root.findViewById(id) else null
    }

    private fun visitViews(view: View, action: (View) -> Unit) {
        action(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                visitViews(view.getChildAt(i), action)
            }
        }
    }

    private fun signalEndpointVisible(view: View, container: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node.visibility != View.VISIBLE) return false
            if (node === container) return view.width > 0 && view.height > 0
            node = node.parent as? View
        }
        return false
    }

    /** Port of HyperTweak's NativeSeparateTypeOrder with clean restore on mode change or disable. */
    private class SeparateTypeOrderController {
        private val labels = WeakHashMap<View, WeakReference<TextView>>()
        private val originalIndices = WeakHashMap<TextView, Int>()
        private val groups = IdentityHashMap<ViewGroup, Group>()

        fun bind(root: ViewGroup, signal: View, text: TextView, mode: Int) {
            val row = signal.parent as? LinearLayout ?: return
            if (text.parent !== row || row.parent !== root || row.orientation != LinearLayout.HORIZONTAL) return
            val index = row.indexOfChild(text)
            if (index < 0) return
            val original = originalIndices.getOrPut(text) { index }
            val signalIndex = row.indexOfChild(signal)
            if (mode == IconTunerSnapshot.TYPE_ORDER_SWAP) {
                if (index == original) move(row, text, signalIndex)
                return
            }
            labels[root] = WeakReference(text)
            // Reserve the measured box at the end of each row; the group redistributes translations.
            move(row, text, row.childCount - 1)
        }

        fun onContainerLayout(container: ViewGroup, mode: Int, disableClipping: (ViewGroup) -> Unit) {
            if (labels.isEmpty()) return
            val rows = buildList {
                for (index in 0 until container.childCount) {
                    val root = container.getChildAt(index)
                    val text = labels[root]?.get() ?: continue
                    val row = text.parent as? ViewGroup ?: continue
                    add(Row(root, row, text))
                }
            }
            if (rows.isEmpty() || !container.isAttachedToWindow) {
                groups.remove(container)?.close()
                return
            }
            val existing = groups[container]
            val group = if (existing != null && existing.mode == mode) {
                existing
            } else {
                existing?.close()
                Group(container, mode, disableClipping).also { groups[container] = it }
            }
            group.update(rows)
        }

        fun retire() {
            groups.values.toList().forEach(Group::close)
            groups.clear()
            originalIndices.entries.toList().forEach { (text, index) ->
                val row = text.parent as? ViewGroup ?: return@forEach
                try {
                    move(row, text, index.coerceAtMost(row.childCount - 1))
                } catch (error: Throwable) {
                    Log.w(IconReflect.TAG, "Separate type order restore failed", error)
                }
            }
            originalIndices.clear()
            labels.clear()
        }

        private fun move(row: ViewGroup, text: TextView, index: Int) {
            val current = row.indexOfChild(text)
            if (current < 0 || current == index) return
            val params = text.layoutParams
            row.removeViewAt(current)
            row.addView(text, index, params)
        }

        private data class Row(val root: View, val content: ViewGroup, val text: TextView) {
            var edge: Float = 0f
            var typeWidth: Int = 0
        }

        private data class Shift(val baseline: Float, val applied: Float)

        private inner class Group(
            private val container: ViewGroup,
            val mode: Int,
            private val disableClipping: (ViewGroup) -> Unit,
        ) : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
            private val observer = container.viewTreeObserver
            private var rows = emptyList<Row>()
            private val visible = ArrayList<Row>(2)
            private val shifts = IdentityHashMap<View, Shift>()

            init {
                observer.addOnPreDrawListener(this)
                container.addOnAttachStateChangeListener(this)
            }

            fun update(next: List<Row>) {
                if (rows == next) return
                clearShifts()
                rows = next
            }

            override fun onPreDraw(): Boolean {
                try {
                    applyOrder()
                } catch (error: Throwable) {
                    clearShifts()
                    Log.w(IconReflect.TAG, "Separate type group layout failed", error)
                }
                return true
            }

            private fun applyOrder() {
                val rtl = container.layoutDirection == View.LAYOUT_DIRECTION_RTL
                val direction = if (rtl) -1 else 1
                visible.clear()
                var totalTypeWidth = 0
                for (row in rows) {
                    if (row.root.parent !== container || !signalEndpointVisible(row.content, container)) {
                        restore(row.content)
                        restore(row.text)
                        continue
                    }
                    row.edge = (row.root.x + if (rtl) row.content.left else row.content.right) * direction
                    row.typeWidth = if (row.text.visibility == View.VISIBLE) row.text.width else 0
                    totalTypeWidth += row.typeWidth
                    visible += row
                }
                if (totalTypeWidth == 0 ||
                    visible.count { it.typeWidth > 0 } > 1 ||
                    visible.any { abs(it.root.y - visible[0].root.y) > 1f }
                ) {
                    clearShifts()
                    return
                }
                visible.sortBy { it.edge }
                val groupEnd = visible.last().edge
                val groupStart = visible.first().let { it.edge - it.content.width }
                val atEnd = (mode == IconTunerSnapshot.TYPE_ORDER_RIGHT) != rtl
                var precedingTypeWidth = 0
                for (row in visible) {
                    val remainingTypeWidth = totalTypeWidth - precedingTypeWidth - row.typeWidth
                    val contentShift = (if (atEnd) {
                        -precedingTypeWidth
                    } else {
                        totalTypeWidth - precedingTypeWidth
                    }) * direction
                    val textShift = when {
                        row.typeWidth == 0 -> 0f
                        atEnd -> (groupEnd - row.edge - remainingTypeWidth + precedingTypeWidth) * direction
                        else -> (groupStart + precedingTypeWidth - row.edge + row.typeWidth) * direction -
                            contentShift
                    }
                    if (container.clipChildren && (contentShift != 0 || textShift != 0f)) {
                        disableClipping(container)
                    }
                    translate(row.content, contentShift.toFloat())
                    translate(row.text, textShift)
                    precedingTypeWidth += row.typeWidth
                }
            }

            private fun translate(view: View, offset: Float) {
                if (offset == 0f) {
                    restore(view)
                    return
                }
                val current = view.translationX
                val previous = shifts[view]
                val baseline = if (previous != null && current == previous.applied) {
                    previous.baseline
                } else {
                    current
                }
                val target = baseline + offset
                if (current != target) view.translationX = target
                if (previous?.applied != target || previous.baseline != baseline) {
                    shifts[view] = Shift(baseline, target)
                }
            }

            private fun restore(view: View) {
                val shift = shifts.remove(view) ?: return
                if (view.translationX == shift.applied) view.translationX = shift.baseline
            }

            private fun clearShifts() {
                shifts.forEach { (view, shift) ->
                    if (view.translationX == shift.applied) view.translationX = shift.baseline
                }
                shifts.clear()
            }

            fun close() {
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                container.removeOnAttachStateChangeListener(this)
                clearShifts()
            }

            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                groups.remove(container)
                close()
            }
        }
    }
}
