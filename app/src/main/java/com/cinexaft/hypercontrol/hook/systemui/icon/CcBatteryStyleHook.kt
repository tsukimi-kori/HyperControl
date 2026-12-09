package com.cinexaft.hypercontrol.hook.systemui.icon

import android.provider.Settings
import android.util.Log
import android.view.View
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Control-center battery percentage style for `MiuiBatteryMeterView`.
 *
 * Only the expanded QS battery (`mLayoutFromTag == 6`) is adjusted; the collapsed fake mirror
 * retains the native home style so SystemUI's crossfade animation stays intact.
 */
object CcBatteryStyleHook {
    private const val BATTERY_CLASS = "com.android.systemui.statusbar.views.MiuiBatteryMeterView"

    /** Real expanded control-center status bar row; QS_FAKE (5) follows native home style. */
    private const val TAG_CC_STATUS_BAR = 6

    /** `MiuiBatteryMeterView.mBatteryStyle`: battery icon plus outside percentage container. */
    private const val STYLE_ICON_AND_PERCENT = 3

    private val hostStyles = WeakHashMap<View, Int>()
    private var tagField: Field? = null
    private var iconField: Field? = null
    private var percentField: Field? = null
    private var onBatteryStyleChangedMethod: Method? = null

    fun install(loader: ClassLoader) {
        val battery = IconReflect.loadClass(loader, BATTERY_CLASS) ?: return
        val tag = IconReflect.findField(battery, "mLayoutFromTag")
        val icon = IconReflect.findField(battery, "mBatteryDigitalView")
        val percent = IconReflect.findField(battery, "mBatteryPercentContainer")
        if (tag == null || icon == null || percent == null) return
        tagField = tag
        iconField = icon
        percentField = percent

        val styleMethod = IconReflect.findMethod(
            battery,
            "onBatteryStyleChanged",
            Int::class.javaPrimitiveType!!,
        ) ?: IconReflect.findMethod(battery, "onBatteryStyleChanged", 1)
        onBatteryStyleChangedMethod = styleMethod

        IconReflect.hookMethod(styleMethod) { chain ->
            val batteryView = chain.thisObject as? View ?: return@hookMethod chain.proceed()
            val requested = chain.getArg(0) as? Int ?: return@hookMethod chain.proceed()
            if (!isControlCenter(batteryView)) return@hookMethod chain.proceed()
            hostStyles[batteryView] = requested
            val style = IconTunerSnapshot.current().ccBatteryPercentStyle
            if (style == CcBatteryPercentStyle.SYSTEM) {
                return@hookMethod chain.proceed()
            }
            val result = chain.proceed(arrayOf<Any>(STYLE_ICON_AND_PERCENT))
            IconReflect.setIntField(batteryView, "mStoreRealStyle", requested)
            result
        }

        val layoutMethod = IconReflect.findMethod(battery, "onLayout", 5)
        IconReflect.hookMethod(layoutMethod) { chain ->
            val result = chain.proceed()
            val batteryView = chain.thisObject as? View ?: return@hookMethod result
            if (isControlCenter(batteryView)) {
                if (!hostStyles.containsKey(batteryView)) {
                    hostStyles[batteryView] = readFallbackHostStyle(batteryView)
                }
                if (IconTunerSnapshot.current().ccBatteryPercentStyle == CcBatteryPercentStyle.OUTSIDE_LEADING) {
                    guarded { placeLeading(batteryView) }
                }
            }
            result
        }
    }

    fun onConfigChanged(prev: IconTunerSnapshot, next: IconTunerSnapshot) {
        if (prev.ccBatteryPercentStyle == next.ccBatteryPercentStyle) return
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

    private fun placeLeading(view: View) {
        val icon = iconField?.get(view) as? View ?: return
        val percent = percentField?.get(view) as? View ?: return
        // Only style 3 shows both icon and outside percentage container.
        if (icon.visibility != View.VISIBLE || percent.visibility != View.VISIBLE) return
        val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val leading = if (rtl) view.width - view.paddingStart else view.paddingStart
        val percentLeft: Int
        val percentRight: Int
        val iconLeft: Int
        val iconRight: Int
        if (rtl) {
            percentLeft = leading - percent.width
            percentRight = leading
            iconLeft = percentLeft - icon.width
            iconRight = percentLeft
        } else {
            percentLeft = leading
            percentRight = leading + percent.width
            iconLeft = percentRight
            iconRight = percentRight + icon.width
        }
        // Keep the host's vertical placement; only swap horizontal order.
        if (percent.left != percentLeft || percent.right != percentRight) {
            percent.layout(percentLeft, percent.top, percentRight, percent.bottom)
        }
        if (icon.left != iconLeft || icon.right != iconRight) {
            icon.layout(iconLeft, icon.top, iconRight, icon.bottom)
        }
    }

    private inline fun guarded(action: () -> Unit) {
        runCatching(action).onFailure {
            Log.w(IconReflect.TAG, "control-center battery layout failed", it)
        }
    }
}
