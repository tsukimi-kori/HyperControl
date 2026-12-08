package com.cinexaft.hypercontrol.hook.systemui.icon

import android.content.Context
import android.content.res.Configuration
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.roundToInt

/** Control-center date hiding and two-line carrier/status header constraints. */
object ControlCenterHeaderHook {
    private const val CONTROLLER_CLASS =
        "com.android.systemui.controlcenter.shade.ControlCenterHeaderController"
    private const val COMBINED_CONTROLLER_CLASS =
        "com.android.systemui.controlcenter.shade.CombinedHeaderController"
    private const val CLOCK_CLASS = "com.android.systemui.statusbar.views.MiuiClock"
    private const val DATE_CLASS =
        "com.android.systemui.controlcenter.phone.widget.ControlCenterDateView"

    private const val PARENT_ID = 0
    private const val UNSET = -1

    private class DateState(var policy: Int, val visibility: Int)

    private class LayoutState(view: View) {
        val params = LinkedHashMap<String, Int>()
        val gravity = (view as? LinearLayout)?.gravity
    }

    private class HeaderSiblings(
        val status: WeakReference<View>,
        val fake: WeakReference<View>?,
    )

    private val trackedDates = WeakHashMap<View, Boolean>()
    private val trackedCarriers = WeakHashMap<View, Boolean>()
    private val dates = WeakHashMap<View, DateState>()
    private val layouts = WeakHashMap<View, LayoutState>()
    private val compactHeaders = WeakHashMap<View, HeaderSiblings>()
    private val compactPrivacy = WeakHashMap<View, WeakReference<View>>()
    private val compactCarrierVisibility = WeakHashMap<View, Int>()

    private val controllerMethods = listOf(
        "updateConstraint",
        "updateDateVisibility",
        "updateCarrierAndPrivacyVisible",
        "onInit",
        "onConfigChanged",
        "onScreenLayoutSizeChanged",
        "updateDimens",
    )

    fun install(loader: ClassLoader) {
        hookHeaderController(loader)
        hookCombinedHeaderController(loader)
        hookClockPolicy(loader)
    }

    fun onConfigChanged(prev: IconTunerSnapshot, next: IconTunerSnapshot) {
        val hideDateChanged = prev.ccHideDate != next.ccHideDate
        val twoLineChanged = prev.twoLineEnabled != next.twoLineEnabled
        if (!hideDateChanged && !twoLineChanged) return

        IconReflect.runOnMain {
            if (hideDateChanged) {
                if (next.ccHideDate) {
                    for (date in trackedDates.keys.toList()) {
                        guarded { hideDateView(date) }
                    }
                } else {
                    restoreAllDates()
                }
            }
            if (twoLineChanged) {
                val carriers = LinkedHashSet<View>()
                carriers.addAll(compactHeaders.keys)
                carriers.addAll(trackedCarriers.keys)
                for (carrier in carriers) {
                    if (next.twoLineEnabled) {
                        updateCarrierLayout(carrier, geometryOnly = false)
                    } else {
                        guarded { releaseCarrier(carrier) }
                    }
                }
            }
        }
    }

    /** Configured visibility is retained across rotation. */
    fun twoLineConfigured(): Boolean = IconTunerSnapshot.current().twoLineEnabled

    fun secondRowStatusIconsEnabled(context: Context): Boolean =
        twoLineConfigured() && supportsCompactLayout(context)

    /** The normal phone header uses the same two-row constraints in both orientations. */
    fun supportsCompactLayout(view: View): Boolean = supportsCompactLayout(view.context)

    fun supportsCompactLayout(context: Context): Boolean {
        val config = context.resources.configuration
        return TwoRowIconLayout.supportsPhoneHeader(config.screenWidthDp, config.screenHeightDp)
    }

    /** Re-shows the two-line carrier block after SystemUI hides it for a privacy prompt. */
    fun ensureCompactCarrierVisible(carrier: View) {
        if (!twoLineConfigured() || !CarrierTwoLineHook.ownsLayout(carrier) || !supportsCompactLayout(carrier)) {
            return
        }
        compactCarrierVisibility.putIfAbsent(carrier, carrier.visibility)
        if (carrier.visibility != View.VISIBLE) {
            carrier.visibility = View.VISIBLE
            carrier.requestLayout()
        }
    }

    /** Called after carrier measurement too, so the right cluster tracks the actual first row. */
    fun updateCarrierLayout(carrier: View, geometryOnly: Boolean = false) = guarded {
        trackedCarriers[carrier] = true
        val parent = carrier.parent as? ViewGroup ?: return@guarded
        if (twoLineConfigured() && CarrierTwoLineHook.ownsLayout(carrier) && supportsCompactLayout(carrier)) {
            if (geometryOnly) {
                compactHeaders[carrier]?.status?.get()?.takeIf { it.parent === parent }?.let { status ->
                    changeTopMargin(status, firstRowTopMargin(carrier, status))
                    return@guarded
                }
            }
            val statusId = IconReflect.idOf(carrier.resources, "normal_control_center_status_bar")
            val status = parent.findViewById<View>(statusId) ?: return@guarded
            val fake = parent.findViewById<View>(
                IconReflect.idOf(carrier.resources, "normal_fake_control_center_status_bar"),
            )
            val privacyId = IconReflect.idOf(carrier.resources, "normal_privacy_container")
            val privacy = if (privacyId != 0) parent.findViewById<View>(privacyId) else null
            val landscape = carrier.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val besidePrivacy = landscape && privacyId != 0 && privacy != null
            if (besidePrivacy) {
                compactPrivacy[carrier] = WeakReference(privacy)
                change(
                    privacy,
                    mapOf(
                        "startToStart" to UNSET,
                        "startToEnd" to UNSET,
                        "endToStart" to UNSET,
                        "endToEnd" to PARENT_ID,
                    ),
                )
            } else {
                compactPrivacy.remove(carrier)?.get()?.let(::restoreLayout)
            }
            compactHeaders[carrier] = HeaderSiblings(WeakReference(status), fake?.let(::WeakReference))
            change(
                carrier,
                mapOf(
                    "width" to 0,
                    "height" to ViewGroup.LayoutParams.WRAP_CONTENT,
                    "matchConstraintMaxWidth" to 0,
                    "startToStart" to PARENT_ID,
                    "startToEnd" to UNSET,
                    "endToStart" to statusId,
                    "endToEnd" to UNSET,
                    "topToTop" to UNSET,
                    "topToBottom" to UNSET,
                    "bottomToTop" to UNSET,
                    "bottomToBottom" to PARENT_ID,
                    "bottomMargin" to 0,
                ),
            )
            change(
                status,
                mapOf(
                    "width" to ViewGroup.LayoutParams.WRAP_CONTENT,
                    "matchConstraintMaxWidth" to 0,
                    "startToStart" to UNSET,
                    "startToEnd" to UNSET,
                    "endToStart" to if (besidePrivacy) privacyId else UNSET,
                    "endToEnd" to if (besidePrivacy) UNSET else PARENT_ID,
                    "topToTop" to carrier.id,
                    "topToBottom" to UNSET,
                    "bottomToTop" to UNSET,
                    "bottomToBottom" to UNSET,
                    "topMargin" to firstRowTopMargin(carrier, status),
                    "bottomMargin" to 0,
                ),
            )
            // Keep the fake status bar aligned with the real row during panel transitions.
            fake?.let {
                change(
                    it,
                    mapOf(
                        "startToStart" to PARENT_ID,
                        "startToEnd" to UNSET,
                        "endToStart" to if (besidePrivacy) privacyId else UNSET,
                        "endToEnd" to if (besidePrivacy) UNSET else PARENT_ID,
                        "topToTop" to statusId,
                        "topToBottom" to UNSET,
                        "bottomToTop" to UNSET,
                        "bottomToBottom" to statusId,
                        "topMargin" to 0,
                        "bottomMargin" to 0,
                    ),
                )
            }
            (carrier as? LinearLayout)?.let {
                if (it.gravity != (Gravity.START or Gravity.CENTER_VERTICAL)) {
                    it.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                }
            }
        } else {
            releaseCarrier(carrier)
        }
    }

    /** Restores constraints and visibility when this block relinquishes compact ownership. */
    fun releaseCarrier(carrier: View) {
        compactPrivacy.remove(carrier)?.get()?.let(::restoreLayout)
        compactHeaders.remove(carrier)?.let { header ->
            restoreLayout(carrier)
            header.status.get()?.let(::restoreLayout)
            header.fake?.get()?.let(::restoreLayout)
        }
        compactCarrierVisibility.remove(carrier)?.let { carrier.visibility = it }
    }

    private fun hookHeaderController(loader: ClassLoader) {
        val controller = IconReflect.loadClass(loader, CONTROLLER_CLASS) ?: return
        for (name in controllerMethods) {
            IconReflect.hookAllByName(controller, name) { chain ->
                val result = chain.proceed()
                guarded {
                    val owner = chain.thisObject ?: return@guarded
                    if (name == "updateConstraint") {
                        (IconReflect.getField(owner, "carrierLayout") as? View)?.let(layouts::remove)
                        (IconReflect.getField(owner, "controlCenterStatusBar") as? View)?.let(layouts::remove)
                        (IconReflect.getField(owner, "fakeStatusBar") as? View)?.let(layouts::remove)
                    }
                    (IconReflect.getField(owner, "dateView") as? View)?.let { date ->
                        if (isDateView(date)) {
                            trackedDates[date] = true
                            if (IconTunerSnapshot.current().ccHideDate) {
                                hideDateView(date)
                            }
                        }
                    }
                    (IconReflect.getField(owner, "carrierLayout") as? View)?.let { carrier ->
                        trackedCarriers[carrier] = true
                        if (name == "updateConstraint") {
                            compactPrivacy[carrier]?.get()?.let(layouts::remove)
                        }
                        if (name == "updateCarrierAndPrivacyVisible") {
                            reapplyCompactCarrierVisibility(carrier)
                        }
                        updateCarrierLayout(carrier, geometryOnly = false)
                    }
                    if (name == "onConfigChanged" ||
                        name == "onScreenLayoutSizeChanged" ||
                        name == "updateDimens"
                    ) {
                        SlotMaskHook.republishIconLists()
                    }
                }
                result
            }
        }
    }

    private fun hookCombinedHeaderController(loader: ClassLoader) {
        val combined = IconReflect.loadClass(loader, COMBINED_CONTROLLER_CLASS) ?: return
        IconReflect.hookMethod(combined, "updateControlCenterHeaderLayout", 0) { chain ->
            val result = chain.proceed()
            guarded {
                val owner = chain.thisObject ?: return@guarded
                (IconReflect.getField(owner, "controlCenterCarrierLayout") as? View)?.let { carrier ->
                    trackedCarriers[carrier] = true
                    updateCarrierLayout(carrier, geometryOnly = false)
                }
            }
            result
        }
    }

    private fun hookClockPolicy(loader: ClassLoader) {
        val clock = IconReflect.loadClass(loader, CLOCK_CLASS) ?: return
        for (name in listOf("onAttachedToWindow", "updateClockVisibility")) {
            IconReflect.hookMethod(clock, name, 0) { chain ->
                val result = chain.proceed()
                guarded {
                    val date = chain.thisObject as? View ?: return@guarded
                    if (isDateView(date)) {
                        trackedDates[date] = true
                        if (IconTunerSnapshot.current().ccHideDate) {
                            hideDateView(date)
                        }
                    }
                }
                result
            }
        }
        IconReflect.hookMethod(clock, "setPolicyVisibility", 1) { chain ->
            val date = chain.thisObject as? View
            val requested = chain.getArg(0) as? Int
            if (date != null && requested != null && isDateView(date)) {
                trackedDates[date] = true
                if (IconTunerSnapshot.current().ccHideDate) {
                    guarded { rememberDate(date)?.policy = requested }
                    val result = chain.proceed(arrayOf<Any>(View.GONE))
                    guarded { hideDateView(date) }
                    return@hookMethod result
                }
            }
            chain.proceed()
        }
    }

    private fun isDateView(view: View): Boolean {
        if (view.javaClass.name != DATE_CLASS) return false
        val dateId = IconReflect.idOf(view.resources, "normal_control_center_date_view")
        return view.id != 0 && view.id == dateId
    }

    private fun rememberDate(view: View): DateState? {
        if (!isDateView(view)) return null
        return dates.getOrPut(view) {
            DateState(
                IconReflect.getIntField(view, "mPolicyVisibility", View.VISIBLE),
                view.visibility,
            )
        }
    }

    private fun hideDateView(date: View) {
        rememberDate(date) ?: return
        IconReflect.setIntField(date, "mPolicyVisibility", View.GONE)
        if (date.visibility != View.GONE) {
            date.visibility = View.GONE
        }
    }

    private fun restoreAllDates() {
        for ((date, state) in dates.entries.toList()) {
            runCatching {
                IconReflect.setIntField(date, "mPolicyVisibility", state.policy)
                if (IconReflect.findMethod(date.javaClass, "updateClockVisibility", 0) != null) {
                    IconReflect.invoke0(date, "updateClockVisibility")
                } else {
                    date.visibility = state.visibility
                }
            }.onFailure {
                Log.w(IconReflect.TAG, "control-center date restore failed", it)
            }
        }
        dates.clear()
    }

    private fun reapplyCompactCarrierVisibility(carrier: View) {
        if (!twoLineConfigured() || !CarrierTwoLineHook.ownsLayout(carrier) || !supportsCompactLayout(carrier)) {
            compactCarrierVisibility.remove(carrier)
            return
        }
        compactCarrierVisibility[carrier] = carrier.visibility
        if (carrier.visibility != View.VISIBLE) {
            carrier.visibility = View.VISIBLE
            carrier.requestLayout()
        }
    }

    private fun firstRowTopMargin(carrier: View, status: View): Int =
        (CarrierTwoLineHook.firstRowCenter(carrier) - status.measuredHeight * 0.5f).roundToInt()

    private fun changeTopMargin(view: View, value: Int) {
        val params = view.layoutParams ?: return
        val field = IconReflect.findField(params.javaClass, "topMargin") ?: return
        val current = field.getInt(params)
        if (current == value) return
        val state = layouts.getOrPut(view) { LayoutState(view) }
        state.params.putIfAbsent("topMargin", current)
        field.setInt(params, value)
        view.layoutParams = params
    }

    private fun change(view: View, values: Map<String, Int>) {
        val params = view.layoutParams ?: return
        val resolved = values.keys.associateWith { IconReflect.findField(params.javaClass, it) }
        if (resolved.values.any { it == null }) return
        val state = layouts.getOrPut(view) { LayoutState(view) }
        var changed = false
        for ((name, value) in values) {
            val field = resolved.getValue(name)!!
            val current = field.getInt(params)
            state.params.putIfAbsent(name, current)
            if (current != value) {
                field.setInt(params, value)
                changed = true
            }
        }
        if (changed) {
            view.layoutParams = params
        }
    }

    private fun restoreLayout(view: View) {
        val state = layouts.remove(view) ?: return
        runCatching {
            val params = view.layoutParams ?: return@runCatching
            for ((name, value) in state.params) {
                IconReflect.findField(params.javaClass, name)?.setInt(params, value)
            }
            view.layoutParams = params
            if (view is LinearLayout) {
                state.gravity?.let { view.gravity = it }
            }
        }.onFailure {
            Log.w(IconReflect.TAG, "carrier header restore failed", it)
        }
    }

    private inline fun guarded(action: () -> Unit) {
        runCatching(action).onFailure {
            Log.w(IconReflect.TAG, "control-center header update failed", it)
        }
    }
}
