package com.cinexaft.hypercontrol.hook.systemui.icon

import android.graphics.Paint
import android.graphics.Typeface
import com.cinexaft.hypercontrol.base.Entry.State
import kotlin.math.roundToInt

/** Immutable live configuration snapshot for the SystemUI icon tuner subsystem. */
data class IconTunerSnapshot(
    val mobileRowStyle: Int,
    val hideMobileTypeOnWifi: Boolean,
    val cellularTypeSingle: Boolean,
    val cellularTypeOrder: Int,
    val small5Ga: Boolean,
    val typography: MobileTypeTypography,
    val nonDefaultSimVisibility: Int,
    val ccHideDate: Boolean,
    val ccCarrierTwoLine: Boolean,
    val ccCarrierShowBadge: Boolean,
    val ccCarrierBadgeOne: String,
    val ccCarrierBadgeTwo: String,
    val ccCarrierShowNonDataType: Boolean,
    val ccIconRowOverrides: Set<String>,
    val ccBatteryPercentStyle: Int,
) {
    val twoLineEnabled: Boolean get() = ccHideDate && ccCarrierTwoLine
    val dataFirst: Boolean get() = mobileRowStyle == MOBILE_ROW_DATA_FIRST
    val effectiveTypeOrder: Int get() = if (cellularTypeSingle) cellularTypeOrder else TYPE_ORDER_DEFAULT

    companion object {
        const val MOBILE_ROW_SLOT = 0
        const val MOBILE_ROW_DATA_FIRST = 1

        const val TYPE_ORDER_DEFAULT = 0
        const val TYPE_ORDER_SWAP = 1
        const val TYPE_ORDER_RIGHT = 2
        const val TYPE_ORDER_LEFT = 3

        fun current(): IconTunerSnapshot = IconTunerSnapshot(
            mobileRowStyle = State.iconMobileRowStyle().coerceIn(0, 1),
            hideMobileTypeOnWifi = State.enabled(10),
            cellularTypeSingle = State.enabled(32),
            cellularTypeOrder = State.iconCellularTypeOrder().coerceIn(0, 3),
            small5Ga = State.enabled(33),
            typography = MobileTypeTypography(
                enabled = State.enabled(34),
                sizePercent = State.iconTypeSizePercent().coerceIn(50, 150).toFloat(),
                weight = State.iconTypeWeight().coerceIn(100, 900),
            ),
            nonDefaultSimVisibility = State.iconNonDefaultSimVisibility().coerceIn(0, 2),
            ccHideDate = State.enabled(35),
            ccCarrierTwoLine = State.enabled(36),
            ccCarrierShowBadge = State.enabled(37),
            ccCarrierBadgeOne = State.ccCarrierBadgeOne().orEmpty(),
            ccCarrierBadgeTwo = State.ccCarrierBadgeTwo().orEmpty(),
            ccCarrierShowNonDataType = State.enabled(38),
            ccIconRowOverrides = IconSlotPolicy.parseOverrides(State.ccIconRowOverrides()),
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
    val sizePercent: Float = 100f,
    val weight: Int = 400,
) {
    val scale: Float get() = sizePercent.coerceIn(50f, 150f) / 100f
    val clampedWeight: Int get() = weight.coerceIn(100, 900)

    fun applyTo(paint: Paint) {
        if (!enabled) return
        paint.textSize = paint.textSize * scale
        val baseFace = paint.typeface ?: Typeface.DEFAULT
        paint.typeface = Typeface.create(baseFace, clampedWeight, false)
        paint.fontVariationSettings = "'wght' $clampedWeight"
    }
}

enum class IconSurface {
    STATUS_BAR,
    CONTROL_CENTER,
}

object SimVisibilityPolicy {
    const val DEFAULT = 0
    const val STATUS_BAR_ONLY = 1
    const val ALL = 2

    fun hides(mode: Int, surface: IconSurface): Boolean = when (mode) {
        STATUS_BAR_ONLY -> surface == IconSurface.STATUS_BAR
        ALL -> true
        else -> false
    }
}

object CcBatteryPercentStyle {
    const val SYSTEM = 0
    const val OUTSIDE_TRAILING = 1
    const val OUTSIDE_LEADING = 2
}

object IconSlotPolicy {
    val CONTROL_CENTER_UPPER_ROW_SLOTS: Set<String> = setOf(
        "mobile",
        "demo_mobile",
        "stacked_mobile",
        "wifi",
        "demo_wifi",
        "network_speed",
        "airplane",
        "ethernet",
        "no_sim",
        "alarm_clock",
        "hotspot",
        "location",
        "gps",
        "nfc",
    )

    fun parseOverrides(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        val result = LinkedHashSet<String>()
        for (token in raw.split(',')) {
            val trimmed = token.trim()
            if (trimmed.length >= 3 && (trimmed.startsWith("1:") || trimmed.startsWith("2:"))) {
                result.add(trimmed)
            }
        }
        return result
    }

    fun formatOverrides(overrides: Set<String>): String =
        overrides.sorted().joinToString(",")

    fun controlCenterRow(slot: String, overrides: Set<String>): Int {
        if ("1:$slot" in overrides) return 1
        if ("2:$slot" in overrides) return 2
        return if (slot in CONTROL_CENTER_UPPER_ROW_SLOTS) 1 else 2
    }

    fun withControlCenterRow(overrides: Set<String>, slot: String, row: Int): Set<String> {
        val next = overrides.filterNotTo(LinkedHashSet()) { it == "1:$slot" || it == "2:$slot" }
        val defaultRow = if (slot in CONTROL_CENTER_UPPER_ROW_SLOTS) 1 else 2
        if (row != defaultRow && (row == 1 || row == 2)) {
            next.add("$row:$slot")
        }
        return next
    }

    fun isTwoLineUpperSlot(slot: String, overrides: Set<String>): Boolean =
        controlCenterRow(slot, overrides) == 1

    fun ownsTwoLineControlCenterRow(location: String?): Boolean = location == "QS"
    fun ownsTwoLineControlCenterRow(layoutFrom: Int): Boolean = layoutFrom == 6
}

data class TwoRowAnchors(
    val upperCenterY: Float,
    val lowerCenterY: Float,
    val upperRightX: Float,
    val lowerRightX: Float,
)

data class TwoRowItem(
    val index: Int,
    val width: Int,
    val height: Int,
    val upper: Boolean,
)

data class TwoRowPlacement(
    val index: Int,
    val left: Float,
    val top: Int,
    val bottom: Int,
    val upper: Boolean,
)

data class TwoRowLayoutResult(
    val placements: List<TwoRowPlacement>,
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
        return TwoRowAnchors(upperCenter, lowerCenter, upperEdge, lowerEdge)
    }

    fun positions(
        items: List<TwoRowItem>,
        anchors: TwoRowAnchors,
        iconGapPx: Float,
        rtl: Boolean,
    ): TwoRowLayoutResult {
        var upperCursor = anchors.upperRightX
        var lowerCursor = anchors.lowerRightX
        val placements = ArrayList<TwoRowPlacement>(items.size)
        // Place icons from the battery edge outward (right-to-left in LTR, left-to-right in RTL).
        for (i in items.indices.reversed()) {
            val item = items[i]
            val centerY = if (item.upper) anchors.upperCenterY else anchors.lowerCenterY
            val top = (centerY - item.height * 0.5f).roundToInt()
            val bottom = top + item.height
            val left = if (item.upper) {
                if (rtl) {
                    val x = upperCursor
                    upperCursor += item.width + iconGapPx
                    x
                } else {
                    val x = upperCursor - item.width
                    upperCursor = x - iconGapPx
                    x
                }
            } else {
                if (rtl) {
                    val x = lowerCursor
                    lowerCursor += item.width + iconGapPx
                    x
                } else {
                    val x = lowerCursor - item.width
                    lowerCursor = x - iconGapPx
                    x
                }
            }
            placements.add(TwoRowPlacement(item.index, left, top, bottom, item.upper))
        }
        return TwoRowLayoutResult(placements, upperCursor, lowerCursor)
    }
}
