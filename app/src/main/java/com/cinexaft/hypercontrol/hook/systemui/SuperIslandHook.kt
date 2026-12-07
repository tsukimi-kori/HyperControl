package com.cinexaft.hypercontrol.hook.systemui

import android.util.Log
import com.cinexaft.hypercontrol.base.Entry
import com.cinexaft.hypercontrol.base.Entry.State
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** Both features live in miui.systemui.plugin, not the main SystemUI settings manager. */
internal object SuperIslandHook {
    private const val TAG = "HyperControl.SuperIsland"
    private val hosts = WeakHashMap<ClassLoader, Boolean>()
    private val plugins = WeakHashMap<ClassLoader, Boolean>()

    fun install(host: ClassLoader) {
        synchronized(hosts) {
            if (hosts.put(host, true) != null) return
        }
        ControlCenterPlugin.install(host, ::installPlugin)
    }

    private fun installPlugin(loader: ClassLoader) {
        synchronized(plugins) {
            // Factory and lifecycle notifications can report the same loader twice.
            if (plugins.put(loader, true) != null) return
        }
        try {
            installWhitelist(loader)
        } catch (error: Throwable) {
            Log.w(TAG, "Plugin media mini-window whitelist hook unavailable", error)
        }
        try {
            IslandPullDownHook.install(loader)
        } catch (error: Throwable) {
            Log.w(TAG, "Plugin island pull-down animation unavailable", error)
        }
    }

    private fun installWhitelist(loader: ClassLoader) {
        val manager = loader.loadClass("miui.systemui.notification.NotificationSettingsManager")
        val gate = manager.getDeclaredMethod("mediaIslandSupportMiniWindow", String::class.java).apply {
            check(returnType == Boolean::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
            isAccessible = true
        }
        Entry.module.deoptimize(gate)
        Entry.module.hook(gate)
            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
            .intercept { chain -> if (State.enabled(30)) true else chain.proceed() }
    }
}
