package com.cinexaft.hypercontrol.hook.systemui.icon

import android.graphics.Paint
import android.graphics.Typeface
import com.cinexaft.hypercontrol.base.Entry.State
import kotlin.math.roundToInt

/** Immutable live configuration snapshot for the SystemUI icon tuner subsystem. */
data class IconTunerSnapshot(
    val hideMobileTypeOnWifi: Boolean,
    val cellularTypeSingle: Boolean,
    val small5Ga: Boolean,
    val hideNonDefaultSimInStatusBar: Boolean,
    val ccHideDate: Boolean,
    val ccCarrierTwoLine: Boolean,
    val ccCarrierShowBadge: Boolean,
    val ccCarrierBadgeOne: String,
    val ccCarrierBadgeTwo: String,
    val ccBatteryPercentStyle: Int,
) {
    val twoLineEnabled: Boolean get() = ccHideDate && ccCarrierTwoLine
    val typography: MobileTypeTypography
        get() = if (cellularTypeSingle) SINGLE_TYPE_TYPOGRAPHY else MobileTypeTypography.DISABLED

    companion object {
        private const val SINGLE_TYPE_DEFAULT_WEIGHT = 475
        private val SINGLE_TYPE_TYPOGRAPHY = MobileTypeTypography(
            enabled = true,
            weight = SINGLE_TYPE_DEFAULT_WEIGHT,
        )

        fun current(): IconTunerSnapshot = IconTunerSnapshot(
            hideMobileTypeOnWifi = State.enabled(10),
            cellularTypeSingle = State.enabled(32),
            small5Ga = State.enabled(33),
            hideNonDefaultSimInStatusBar = State.enabled(39),
            ccHideDate = State.enabled(35),
            ccCarrierTwoLine = State.enabled(36),
            ccCarrierShowBadge = State.enabled(37),
            ccCarrierBadgeOne = State.ccCarrierBadgeOne().orEmpty(),
            ccCarrierBadgeTwo = State.ccCarrierBadgeTwo().orEmpty(),
            ccBatteryPercentStyle = State.ccBatteryPercentStyle().coerceIn(0, 2),
        )
    }
}

data class SmallMobileTypeLabel(val baseText: String, val suffixText: String)

object MobileTypeLabelStyle {
    const val SMALL_5GA_SUFFIX_SCALE = 0.62f

    fun small5GaParts(raw: String?): SmallMobileTypeLabel? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val hasRoaming = trimmed.startsWith("R", ignoreCase = true) && trimmed.length > 1
        val body = if (hasRoaming) trimmed.substring(1).trimStart() else trimmed
        val normalized = body.uppercase().replace("-", "").replace(" ", "")
        if (normalized != "5GA") return null
        val prefix = if (hasRoaming) trimmed.substring(0, 1) else ""
        return SmallMobileTypeLabel("${prefix}5G", "A")
    }
}

data class MobileTypeTypography(
    val enabled: Boolean = false,
    val weight: Int = 400,
) {
    val clampedWeight: Int get() = weight.coerceIn(100, 900)

    fun applyTo(paint: Paint) {
        if (!enabled) return
        val baseFace = paint.typeface ?: Typeface.DEFAULT
        paint.typeface = Typeface.create(baseFace, clampedWeight, false)
        paint.fontVariationSettings = "'wght' $clampedWeight"
    }

    companion object {
        val DISABLED = MobileTypeTypography(enabled = false)
    }
}

object CcBatteryPercentStyle {
    const val SYSTEM = 0
    const val OUTSIDE_TRAILING = 1
    const val OUTSIDE_LEADING = 2
}

object IconSlotPolicy {
    fun ownsTwoLineControlCenterRow(location: String?): Boolean = location == "QS"
    fun ownsTwoLineControlCenterRow(layoutFrom: Int): Boolean = layoutFrom == 6
}

data class TwoRowAnchors(
    val lowerCenterY: Float,
    val upperRightX: Float,
    val lowerRightX: Float,
)

data class TwoRowItem(
    val index: Int,
    val width: Int,
    val height: Int,
)

data class TwoRowPlacement(
    val index: Int,
    val left: Float,
    val top: Int,
    val bottom: Int,
)

data class TwoRowLayoutResult(
    val placements: List<TwoRowPlacement>,
    val overflowIndices: List<Int>,
    val upperLeftX: Float,
    val lowerLeftX: Float,
)

object TwoRowIconLayout {
    fun supportsPhoneHeader(screenWidthDp: Int, screenHeightDp: Int): Boolean =
        minOf(screenWidthDp, screenHeightDp) in 300..599

    fun anchors(
        batteryLeft: Int,
        batteryRight: Int,
        batteryTop: Int,
        batteryBottom: Int,
        rowSpacingPx: Float,
        iconGapPx: Float,
        rtl: Boolean,
    ): TwoRowAnchors {
        val upperCenter = (batteryTop + batteryBottom) * 0.5f
        val lowerCenter = upperCenter + rowSpacingPx
        val upperEdge = if (rtl) batteryRight + iconGapPx else batteryLeft - iconGapPx
        val lowerEdge = if (rtl) batteryLeft.toFloat() else batteryRight.toFloat()
        return TwoRowAnchors(lowerCenter, upperEdge, lowerEdge)
    }

    fun positions(
        items: List<TwoRowItem>,
        anchors: TwoRowAnchors,
        iconGapPx: Float,
        rtl: Boolean,
        lowerLimitX: Float? = null,
    ): TwoRowLayoutResult {
        var lowerCursor = anchors.lowerRightX
        val placements = ArrayList<TwoRowPlacement>(items.size)
        val overflowIndices = ArrayList<Int>()
        // Place all controllable status icons on row 2 from the battery edge outward.
        for (i in items.indices.reversed()) {
            val item = items[i]
            val top = (anchors.lowerCenterY - item.height * 0.5f).roundToInt()
            val bottom = top + item.height
            val left = if (rtl) lowerCursor else lowerCursor - item.width
            val overflows = lowerLimitX != null &&
                if (rtl) left + item.width > lowerLimitX else left < lowerLimitX
            if (overflows) {
                for (j in i downTo 0) {
                    overflowIndices.add(items[j].index)
                }
                break
            }
            placements.add(TwoRowPlacement(item.index, left, top, bottom))
            lowerCursor = if (rtl) left + item.width + iconGapPx else left - iconGapPx
        }
        return TwoRowLayoutResult(placements, overflowIndices, anchors.upperRightX, lowerCursor)
    }
}
