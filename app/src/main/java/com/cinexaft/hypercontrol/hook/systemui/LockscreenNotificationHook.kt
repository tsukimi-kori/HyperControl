package com.cinexaft.hypercontrol.hook.systemui

import android.util.Log
import com.cinexaft.hypercontrol.base.Entry.Hooks
import com.cinexaft.hypercontrol.base.Entry.State
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Retain already-seen, still-active notifications without changing their native seen state. */
object LockscreenNotificationHook {
    private const val TAG = "HyperControl.Lockscreen"
    private const val COLLECTION = "com.android.systemui.statusbar.notification.collection."
    private const val CONTROLLER =
        "com.android.systemui.statusbar.notification.policy.NotificationFilterController"
    private val installed = WeakHashMap<ClassLoader, Boolean>()

    @JvmStatic
    @Synchronized
    fun install(loader: ClassLoader) {
        if (installed.containsKey(loader)) return
        val entry = loader.loadClass(COLLECTION + "NotificationEntry")
        val sbn = entry.getDeclaredField("mSbn").apply { isAccessible = true }
        check(!Modifier.isStatic(sbn.modifiers)) { "mSbn must be an instance field" }
        val canShow = sbn.type.getMethod("canShowOnKeyguard").apply { isAccessible = true }
        check(canShow.returnType == Boolean::class.javaPrimitiveType &&
            !Modifier.isStatic(canShow.modifiers)) { "Unexpected canShowOnKeyguard signature" }
        val target = Hooks.bySignature(loader, CONTROLLER, "forceHideOnKeyguard",
            arrayOf(entry), Boolean::class.javaPrimitiveType)
        check(target != null && Modifier.isStatic(target.modifiers)) {
            "forceHideOnKeyguard(NotificationEntry): boolean unavailable"
        }
        val failureLogged = AtomicBoolean()
        check(Hooks.install(target, { chain ->
            if (!State.enabled(31)) {
                chain.proceed()
            } else {
                val allowed = try {
                    chain.getArg(0)?.let { sbn.get(it) }?.let { canShow.invoke(it) as? Boolean }
                } catch (error: Throwable) {
                    if (failureLogged.compareAndSet(false, true)) {
                        Log.w(TAG, "Notification access failed; keeping native filtering", error)
                    }
                    null
                }
                // Never force all apps onto the lock screen. Privacy filtering above this
                // method and native notification removal/seen-state writers remain untouched.
                if (allowed == null) chain.proceed() else !allowed
            }
        }, TAG)) { "Lockscreen notification hook installation failed" }
        installed[loader] = true
        // Refresh is optional on unknown ROMs; the policy still applies on the next native pass.
        try {
            installRefresh(loader)
        } catch (error: Throwable) {
            Log.w(TAG, "Live list refresh unavailable; changes apply on next native filtering", error)
        }
    }

    private fun installRefresh(loader: ClassLoader) {
        val coordinator = loader.loadClass(COLLECTION + "coordinator.KeyguardCoordinator")
        val pipeline = loader.loadClass(COLLECTION + "NotifPipeline")
        val filter = coordinator.getDeclaredField("notifFilter").apply { isAccessible = true }
        check(!Modifier.isStatic(filter.modifiers)) { "notifFilter must be an instance field" }
        val invalidate = filter.type.getMethod("invalidateList", String::class.java).apply {
            isAccessible = true
        }
        check(invalidate.returnType == Void.TYPE && !Modifier.isStatic(invalidate.modifiers)) {
            "Unexpected invalidateList signature"
        }
        val attach = Hooks.bySignature(loader, coordinator.name, "attach", arrayOf(pipeline), Void.TYPE)
        check(attach != null && !Modifier.isStatic(attach.modifiers)) { "Keyguard attach unavailable" }
        // Values are weak references only: a filter can reference its coordinator/pipeline.
        val filters = ArrayList<WeakReference<Any>>()
        val lock = Any()
        check(Hooks.install(attach, { chain ->
            val result = chain.proceed()
            try {
                filter.get(chain.thisObject)?.let { live ->
                    synchronized(lock) {
                        filters.removeAll { it.get() == null }
                        if (filters.none { it.get() === live }) filters.add(WeakReference(live))
                    }
                }
            } catch (error: Throwable) {
                Log.w(TAG, "Could not track lockscreen notification filter", error)
            }
            result
        }, TAG)) { "Keyguard refresh tracking installation failed" }
        State.addListener {
            // State publishes before posting listeners. A native list build may observe an
            // intermediate flag during a rapid on/off round trip, so comparing only the latest
            // boolean can miss a required restore. Every accepted State update requests a pass.
            val live = synchronized(lock) {
                filters.removeAll { it.get() == null }
                filters.mapNotNull { it.get() }
            }
            // State listeners run on the main thread, as required by Pluggable.invalidateList.
            for (host in live) {
                try {
                    invalidate.invoke(host, "HyperControl lockscreen notifications changed")
                } catch (error: Throwable) {
                    Log.w(TAG, "Could not refresh lockscreen notification list", error)
                }
            }
        }
    }
}
