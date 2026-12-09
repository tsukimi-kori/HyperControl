package com.cinexaft.hypercontrol.hook.systemui.icon

import android.util.Log
import com.cinexaft.hypercontrol.base.Entry.State
import java.util.concurrent.atomic.AtomicBoolean

/** Installs all icon-tuner hooks unconditionally and dispatches live Settings.Global updates. */
object IconTunerHooks {
    private val installed = AtomicBoolean(false)
    @Volatile
    private var lastSnapshot: IconTunerSnapshot = IconTunerSnapshot.current()

    @JvmStatic
    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        lastSnapshot = IconTunerSnapshot.current()
        installPart("pipelines") { IconPipelines.install(loader) }
        installPart("cellular type") { CellularTypeHook.install(loader) }
        installPart("control center battery") { CcBatteryStyleHook.install(loader) }
        installPart("control center header") { ControlCenterHeaderHook.install(loader) }
        installPart("slot mask & two-row layout") { SlotMaskHook.install(loader) }
        installPart("two-line carrier") { CarrierTwoLineHook.install(loader) }
        State.addListener { onStateChanged() }
    }

    private fun onStateChanged() {
        val next = IconTunerSnapshot.current()
        val prev = lastSnapshot
        if (next == prev) return
        lastSnapshot = next
        dispatch("cellular type") { CellularTypeHook.onConfigChanged(prev, next) }
        dispatch("control center battery") { CcBatteryStyleHook.onConfigChanged(prev, next) }
        dispatch("control center header") { ControlCenterHeaderHook.onConfigChanged(prev, next) }
        dispatch("two-line carrier") { CarrierTwoLineHook.onConfigChanged(prev, next) }
        dispatch("slot mask & two-row layout") { SlotMaskHook.onConfigChanged(prev, next) }
    }

    private inline fun installPart(name: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "$name install failed", error)
        }
    }

    private inline fun dispatch(name: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            Log.w(IconReflect.TAG, "$name live refresh failed", error)
        }
    }
}
