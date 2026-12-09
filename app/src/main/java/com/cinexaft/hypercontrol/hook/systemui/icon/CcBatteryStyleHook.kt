package com.cinexaft.hypercontrol.hook.systemui.icon

import android.provider.Settings
import android.util.Log
import android.view.View
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Trailing battery percentage for the expanded control center.
 * The collapsed fake mirror retains its native style for the host crossfade animation.
 */
object CcBatteryStyleHook {
    private const val BATTERY_CLASS = "com.android.systemui.statusbar.views.MiuiBatteryMeterView"
    private const val TAG_CC_STATUS_BAR = 6
    private const val STYLE_ICON_AND_PERCENT = 3

    private val hostStyles = WeakHashMap<View, Int>()
    private var tagField: Field? = null
    private var onBatteryStyleChangedMethod: Method? = null

    fun install(loader: ClassLoader) {
        val battery = IconReflect.loadClass(loader, BATTERY_CLASS) ?: return
        val tag = IconReflect.findField(battery, "mLayoutFromTag") ?: return
        val storedStyle = IconReflect.findField(battery, "mStoreRealStyle") ?: return
        val styleMethod = IconReflect.findMethod(
            battery,
            "onBatteryStyleChanged",
            Int::class.javaPrimitiveType!!,
        ) ?: return
        if (tag.type != Int::class.javaPrimitiveType ||
            storedStyle.type != Int::class.javaPrimitiveType ||
            styleMethod.returnType != Void.TYPE
        ) return
        tagField = tag
        onBatteryStyleChangedMethod = styleMethod

        IconReflect.hookMethod(styleMethod) { chain ->
            val batteryView = chain.thisObject as? View ?: return@hookMethod chain.proceed()
            val requested = chain.getArg(0) as? Int ?: return@hookMethod chain.proceed()
            if (!isControlCenter(batteryView)) return@hookMethod chain.proceed()
            hostStyles[batteryView] = requested
            if (!IconTunerSnapshot.current().ccBatteryPercentTrailing) {
                return@hookMethod chain.proceed()
            }
            try {
                chain.proceed(arrayOf<Any>(STYLE_ICON_AND_PERCENT))
            } finally {
                // The host reuses this field on later updates; retain its real requested style.
                storedStyle.setInt(batteryView, requested)
            }
        }

        // Track views even when the host's first style callback preceded its control-center tag.
        IconReflect.hookMethod(IconReflect.findMethod(battery, "onLayout", 5)) { chain ->
            val result = chain.proceed()
            val batteryView = chain.thisObject as? View ?: return@hookMethod result
            if (isControlCenter(batteryView) && !hostStyles.containsKey(batteryView)) {
                hostStyles[batteryView] = readFallbackHostStyle(batteryView)
            }
            result
        }
    }

    fun onConfigChanged(prev: IconTunerSnapshot, next: IconTunerSnapshot) {
        if (prev.ccBatteryPercentTrailing == next.ccBatteryPercentTrailing) return
        IconReflect.runOnMain {
            val method = onBatteryStyleChangedMethod
            for ((view, hostStyle) in hostStyles.entries.toList()) {
                runCatching {
                    method?.invoke(view, hostStyle)
                    view.requestLayout()
                }.onFailure {
                    Log.w(IconReflect.TAG, "control-center battery refresh failed", it)
                }
            }
        }
    }

    private fun isControlCenter(view: View): Boolean =
        try {
            tagField?.getInt(view) == TAG_CC_STATUS_BAR
        } catch (_: Throwable) {
            false
        }

    private fun readFallbackHostStyle(view: View): Int {
        val stored = IconReflect.getIntField(view, "mStoreRealStyle", -1)
        if (stored >= 0) return stored
        return try {
            Settings.System.getInt(view.context.contentResolver, "battery_indicator_style", 1)
        } catch (_: Throwable) {
            1
        }
    }
}
