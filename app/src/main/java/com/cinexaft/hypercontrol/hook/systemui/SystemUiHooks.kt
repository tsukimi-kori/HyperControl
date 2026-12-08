package com.cinexaft.hypercontrol.hook.systemui

import android.util.Log
import android.view.View

object SystemUiHooks {
    @JvmStatic
    fun id(view: View, name: String, cache: IntArray, slot: Int): Int {
        var id = cache[slot]
        if (id == 0) {
            id = view.resources.getIdentifier(name, "id", "com.android.systemui")
            cache[slot] = if (id == 0) -1 else id
        }
        return id
    }

    @JvmStatic
    fun install(loader: ClassLoader) {
        installFeature("signal indicators") { SignalHook.install(loader) }
        installFeature("mobile type on Wi-Fi") { MobileWifiHook.install(loader) }
        installFeature("mobile/Wi-Fi order") { SwapHook.install(loader) }
        installFeature("freeform fullscreen drag") { FreeformHook.install(loader) }
        installFeature("control-center shortcut shape") { ControlCenterShapeHook.install(loader) }
        installFeature("media island") { MediaIslandHook.install(loader) }
        installFeature("super island") { SuperIslandHook.install(loader) }
        installFeature("persistent lockscreen notifications") { LockscreenNotificationHook.install(loader) }
        installFeature("mobile type text") { MobileTextHook.install(loader) }
        installFeature("icon tuner") { com.cinexaft.hypercontrol.hook.systemui.icon.IconTunerHooks.install(loader) }
    }

    private inline fun installFeature(feature: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            Log.w("HyperControl.SystemUI", "$feature hook initialization failed", error)
        }
    }
}
