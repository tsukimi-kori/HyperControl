package com.cinexaft.hypercontrol.hook.systemui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.cinexaft.hypercontrol.base.Entry
import com.cinexaft.hypercontrol.base.Entry.State
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

internal object IslandPullDownHook {
    private const val TAG = "HyperControl.IslandPullDown"
    private const val FEATURE = 29
    private const val CONTENT = "miui.systemui.dynamicisland.window.content."

    fun install(loader: ClassLoader) = Renderer(loader).install()

    private class Target(target: View) {
        val view = WeakReference(target)
        val scaleY = target.scaleY
        val explicitPivot = target.isPivotSet
        val pivotX = target.pivotX
        val pivotY = target.pivotY
        var blur = 0
        // Set before invoking the host: even a partially failed application needs cleanup.
        var blurTouched = false
    }

    private class Stretch(container: ViewGroup, val targets: List<Target>) {
        val container = WeakReference(container)
    }

    private class Renderer(loader: ClassLoader) {
        private val fake = loader.loadClass("${CONTENT}DynamicIslandContentFakeView")
        private val base = loader.loadClass("${CONTENT}DynamicIslandBaseContentView")
        private val params = loader.loadClass("${CONTENT}FakeViewTrackingParams")
        private val int = Int::class.javaPrimitiveType!!
        private val float = Float::class.javaPrimitiveType!!
        private val trackingParams = field(fake, "mFakeViewTrackingParams", params)
        private val restHeight = field(fake, "mFakeViewHeight", int)
        private val top = method(params, "getTop", int)
        private val bottom = method(params, "getBottom", int)
        private val alpha = method(params, "getAlpha", float)
        private val expanded = method(base, "getFakeExpandedView", FrameLayout::class.java)
        private val replaceExpanded = method(base, "setFakeExpandedView", Void.TYPE, FrameLayout::class.java)
        private val updated = method(fake, "onFakeViewTrackingParamsUpdated", Void.TYPE)
        private val updateTrack = method(loader.loadClass("${fake.name}\$ExpandedTracker"),
            "updateTrack", Void.TYPE, float)
        private val finishTrack = method(updateTrack.declaringClass, "finishTrack", Void.TYPE)
        private val trackerActive = field(updateTrack.declaringClass, "tracked", Boolean::class.javaPrimitiveType!!)
        private val releasePoints = listOf("onTrackingFakeViewStart", "onTrackingFakeViewReset",
            "resetFakeViewState", "onDetachedFromWindow").map { method(fake, it, Void.TYPE) }
        private val visibility = method(fake, "setVisibility", Void.TYPE, int)
        private val blur = method(loader.loadClass("miui.systemui.dynamicisland.anim.DynamicIslandAnimationController"),
            "setMiSelfBlurCompat", Void.TYPE, View::class.java, int, static = true)
        private val material = method(loader.loadClass("miui.systemui.util.MiBlurCompat"),
            "getBackgroundMaterialOpened", Boolean::class.javaPrimitiveType!!, Context::class.java, static = true)
        // Do not replace the host's OnHierarchyChangeListener. Filter these framework callbacks
        // by captured containers; a removed child is restored before it can be reused elsewhere.
        private val childrenChanged = listOf("onViewAdded", "onViewRemoved").map {
            method(ViewGroup::class.java, it, Void.TYPE, View::class.java)
        }
        private val main = Handler(Looper.getMainLooper())
        // Main-thread only. Values never retain a View (including through a child.parent chain).
        private val stretches = WeakHashMap<View, Stretch>()
        private val containers = WeakHashMap<ViewGroup, WeakReference<View>>()
        // Last native input actually replaced by zero; no tracker/View is strongly retained.
        private val suppressedOffsets = WeakHashMap<Any, Float>()
        @Volatile private var ready = false
        @Volatile private var disabled = false
        private var lifecycleDepth = 0

        fun install() {
            check(base.isAssignableFrom(fake) && ViewGroup::class.java.isAssignableFrom(base))
            val hooks = mutableListOf<XposedInterface.HookHandle>()
            val self = WeakReference(this)
            val refresh = Runnable { self.get()?.refreshSetting() }
            fun attach(target: Method, hooker: XposedInterface.Hooker) {
                Entry.module.deoptimize(target)
                hooks += Entry.module.hook(target)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(hooker)
            }
            fun attachRelease(target: Method, hiddenOnly: Boolean = false) {
                attach(target) { chain ->
                    val releasing = !hiddenOnly || chain.getArg(0) != View.VISIBLE
                    val owner = chain.thisObject
                    val suppress = releasing && ready && onMain() && fake.isInstance(owner)
                    if (suppress) lifecycleDepth++
                    if (releasing) releaseFrom(owner)
                    // Never catch/replay an exception from the original method.
                    try { chain.proceed() } finally { if (suppress) lifecycleDepth-- }
                }
            }
            try {
                attach(updateTrack) { chain ->
                    var suppress = false
                    if (ready && onMain()) safely {
                        suppress = State.enabled(FEATURE) && trackerActive.getBoolean(chain.thisObject)
                    }
                    val nativeOffset = if (suppress) chain.getArg(0) as Float else 0f
                    val result = if (suppress) chain.proceed(arrayOf<Any>(0f)) else chain.proceed()
                    // Record only after the native publication succeeds; never replay a failed call.
                    if (ready && onMain()) safely {
                        chain.thisObject?.let { tracker ->
                            if (suppress && nativeOffset > 0f && trackerActive.getBoolean(tracker)) suppressedOffsets[tracker] = nativeOffset
                            else suppressedOffsets.remove(tracker)
                        }
                    }
                    result
                }
                attach(finishTrack) { chain ->
                    // A later gesture reuses this tracker. Clear even when native finish throws
                    // after marking it inactive, but never mask/replay the native exception.
                    try { chain.proceed() } finally {
                        if (ready && onMain()) safely {
                            if (!trackerActive.getBoolean(chain.thisObject)) suppressedOffsets.remove(chain.thisObject)
                        }
                    }
                }
                attach(updated) { chain ->
                    val result = chain.proceed()
                    if (ready && onMain()) safely {
                        (chain.thisObject as? View)?.let(::frame)
                    }
                    result
                }
                releasePoints.forEach { attachRelease(it) }
                attachRelease(visibility, hiddenOnly = true)
                attachRelease(replaceExpanded)
                childrenChanged.forEach { target ->
                    attach(target) { chain ->
                        containerChanged(chain.thisObject)
                        chain.proceed()
                    }
                }
                State.addListener(refresh)
                ready = true
            } catch (error: Throwable) {
                ready = false
                State.removeListener(refresh)
                hooks.asReversed().forEach { handle ->
                    try { handle.unhook() } catch (rollback: Throwable) { error.addSuppressed(rollback) }
                }
                throw error
            }
        }

        private fun frame(owner: View) {
            if (!State.enabled(FEATURE) || lifecycleDepth != 0 ||
                owner.visibility != View.VISIBLE || !owner.isAttachedToWindow) return release(owner)
            val state = trackingParams.get(owner) ?: return release(owner)
            val height = (bottom.invoke(state) as Int).toLong() - (top.invoke(state) as Int).toLong()
            if (height !in 1..Int.MAX_VALUE.toLong()) return release(owner)
            val frame = IslandPullDownFrame.of(restHeight.getInt(owner), height.toInt(),
                alpha.invoke(state) as Float, material.invoke(null, owner.context) == true)
                ?: return release(owner)
            val container = expanded.invoke(owner) as? ViewGroup ?: return release(owner)
            var stretch = stretches[owner]
            if (stretch != null && !matches(stretch, container)) {
                release(owner)
                stretch = null
            }
            if (stretch == null) {
                containers[container]?.get()?.takeIf { it !== owner }?.let(::release)
                val targets = (0 until container.childCount).map { Target(container.getChildAt(it)) }
                if (targets.isEmpty()) return
                stretch = Stretch(container, targets)
                stretches[owner] = stretch
                containers[container] = WeakReference(owner)
            }
            stretch.targets.forEach { target ->
                val view = target.view.get() ?: return@forEach
                view.pivotY = 0f
                view.scaleY = frame.scale
                if (target.blur != frame.blurRadius) {
                    target.blurTouched = true
                    blur.invoke(null, view, frame.blurRadius)
                    target.blur = frame.blurRadius
                    target.blurTouched = frame.blurRadius != 0
                }
            }
        }

        private fun matches(stretch: Stretch, container: ViewGroup): Boolean =
            stretch.container.get() === container && stretch.targets.size == container.childCount &&
                stretch.targets.indices.all { stretch.targets[it].view.get() === container.getChildAt(it) }

        private fun containerChanged(value: Any?) {
            if (!ready || disabled) return
            val container = value as? ViewGroup ?: return
            if (onMain()) safely { containers[container]?.get()?.let(::release) }
            else {
                val weak = WeakReference(container)
                main.post { safely { weak.get()?.let { containers[it]?.get()?.let(::release) } } }
            }
        }

        private fun releaseFrom(value: Any?) {
            if (!ready || !fake.isInstance(value)) return
            val owner = value as? View ?: return
            if (onMain()) safely { release(owner) }
            else {
                val weak = WeakReference(owner)
                main.post { safely { weak.get()?.let(::release) } }
            }
        }

        private fun refreshSetting() {
            if (!ready) return
            if (onMain()) {
                if (!State.enabled(FEATURE)) safely { releaseAll() }
            } else main.post { refreshSetting() }
        }

        private fun release(owner: View) {
            val stretch = stretches.remove(owner) ?: return
            stretch.container.get()?.let { container ->
                if (containers[container]?.get() === owner) containers.remove(container)
            }
            var failure: Throwable? = null
            fun restore(action: () -> Unit) {
                try { action() } catch (error: Throwable) { if (failure == null) failure = error }
            }
            stretch.targets.forEach { target ->
                val view = target.view.get() ?: return@forEach
                restore { view.scaleY = target.scaleY }
                if (target.explicitPivot) {
                    restore { view.pivotX = target.pivotX }
                    restore { view.pivotY = target.pivotY }
                } else restore { view.resetPivot() }
                if (target.blurTouched) restore { blur.invoke(null, view, 0) }
            }
            failure?.let { throw it }
        }

        private fun releaseAll() {
            var failure: Throwable? = null
            stretches.keys.toList().forEach { owner ->
                try { release(owner) } catch (error: Throwable) { if (failure == null) failure = error }
            }
            // Disabling/failure also undoes the published media-background offset, even if
            // the finger is stationary and the host will not emit another tracking frame.
            val offsets = suppressedOffsets.entries.map { it.key to it.value }
            suppressedOffsets.clear()
            offsets.forEach { (tracker, offset) ->
                try { updateTrack.invoke(tracker, offset) }
                catch (error: Throwable) { if (failure == null) failure = error }
            }
            failure?.let { throw it }
        }

        private inline fun safely(action: () -> Unit) {
            if (disabled) return
            try { action() } catch (error: Throwable) {
                disabled = true
                try { releaseAll() } catch (restore: Throwable) {
                    if (restore !== error) error.addSuppressed(restore)
                }
                Log.w(TAG, "Pull-down animation disabled; native behavior retained", error)
            }
        }

        private fun onMain() = Looper.myLooper() == main.looper
    }

    private fun field(owner: Class<*>, name: String, type: Class<*>): Field =
        owner.getDeclaredField(name).apply {
            check(this.type == type && !Modifier.isStatic(modifiers))
            isAccessible = true
        }

    private fun method(owner: Class<*>, name: String, result: Class<*>,
                       vararg params: Class<*>, static: Boolean = false): Method =
        owner.getDeclaredMethod(name, *params).apply {
            check(returnType == result && Modifier.isStatic(modifiers) == static)
            isAccessible = true
        }
}
