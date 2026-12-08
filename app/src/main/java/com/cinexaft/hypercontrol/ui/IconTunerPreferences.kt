package com.cinexaft.hypercontrol.ui

import android.content.Context
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.preference.Preference as AndroidPreference
import com.android.settingslib.miuisettings.preference.EditTextPreference
import com.android.settingslib.miuisettings.preference.Preference
import com.cinexaft.hypercontrol.R
import com.cinexaft.hypercontrol.base.Entry.State
import com.cinexaft.hypercontrol.base.NativeScreen.Page
import com.cinexaft.hypercontrol.base.NativeScreen.Pages
import com.cinexaft.hypercontrol.base.PageBridge.Strings
import com.cinexaft.hypercontrol.hook.systemui.icon.IconSlotPolicy
import miuix.appcompat.app.AlertDialog

/** Preferences that sync their state/enabled status when Settings.Global changes. */
interface LivePreference {
    fun refresh()
}

private fun dependenciesSatisfied(context: Context, dependsOn: Array<String>): Boolean {
    if (dependsOn.isEmpty()) return true
    val resolver = context.contentResolver
    for (dep in dependsOn) {
        val on = try {
            Settings.Global.getInt(resolver, dep, 0) == 1
        } catch (_: Throwable) {
            return false
        }
        if (!on) return false
    }
    return true
}

/** Single-choice dialog preference backed by a Settings.Global int. */
class GlobalChoicePreference(
    context: Context,
    private val settingKey: String,
    private val titleRes: Int,
    private val optionRes: IntArray,
    private val defaultValue: Int = 0,
    private val dependsOn: Array<String> = emptyArray(),
) : Preference(context), LivePreference {
    private var current = defaultValue

    init {
        key = settingKey
        isPersistent = false
        setIconSpaceReserved(false)
        title = Strings.get(context, titleRes)
        setOnPreferenceClickListener {
            showDialog()
            true
        }
        refresh()
    }

    override fun refresh() {
        val depsOk = dependenciesSatisfied(context, dependsOn)
        try {
            current = Settings.Global.getInt(context.contentResolver, settingKey, defaultValue)
                .coerceIn(0, optionRes.lastIndex)
            isEnabled = depsOk
            summary = Strings.get(context, optionRes[current])
        } catch (error: Throwable) {
            error.printStackTrace()
            isEnabled = false
            summary = Strings.get(context, R.string.hc_read_failed)
        }
    }

    private fun showDialog() {
        val density = context.resources.displayMetrics.density
        val padH = (24f * density).toInt()
        val padV = (8f * density).toInt()
        val group = RadioGroup(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }
        var selected = current
        for (i in optionRes.indices) {
            val button = RadioButton(context).apply {
                id = i + 1
                text = Strings.get(context, optionRes[i])
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding((8f * density).toInt(), (10f * density).toInt(), 0, (10f * density).toInt())
                isChecked = i == current
            }
            group.addView(button)
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId in 1..optionRes.size) selected = checkedId - 1
        }
        AlertDialog.Builder(context)
            .setTitle(Strings.get(context, titleRes))
            .setView(group)
            .setNegativeButton(Strings.get(context, R.string.hc_cancel), null)
            .setPositiveButton(Strings.get(context, R.string.hc_save)) { _, _ ->
                if (saveInt(context, settingKey, selected)) {
                    current = selected
                    summary = Strings.get(context, optionRes[current])
                }
            }
            .show()
    }
}

/** Integer slider dialog preference backed by a Settings.Global int. */
class GlobalSliderPreference(
    context: Context,
    private val settingKey: String,
    private val titleRes: Int,
    private val minValue: Int,
    private val maxValue: Int,
    private val step: Int,
    private val defaultValue: Int,
    private val suffix: String = "",
    private val dependsOn: Array<String> = emptyArray(),
) : Preference(context), LivePreference {
    private var current = defaultValue

    init {
        key = settingKey
        isPersistent = false
        setIconSpaceReserved(false)
        title = Strings.get(context, titleRes)
        setOnPreferenceClickListener {
            showDialog()
            true
        }
        refresh()
    }

    override fun refresh() {
        val depsOk = dependenciesSatisfied(context, dependsOn)
        try {
            current = Settings.Global.getInt(context.contentResolver, settingKey, defaultValue)
                .coerceIn(minValue, maxValue)
            isEnabled = depsOk
            summary = "$current$suffix"
        } catch (error: Throwable) {
            error.printStackTrace()
            isEnabled = false
            summary = Strings.get(context, R.string.hc_read_failed)
        }
    }

    private fun showDialog() {
        val density = context.resources.displayMetrics.density
        val padH = (24f * density).toInt()
        val padV = (16f * density).toInt()
        var pending = current
        val valueLabel = TextView(context).apply {
            text = "$pending$suffix"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, (12f * density).toInt())
        }
        val totalSteps = ((maxValue - minValue) / step).coerceAtLeast(1)
        val seekBar = SeekBar(context).apply {
            max = totalSteps
            progress = ((pending - minValue) / step).coerceIn(0, totalSteps)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    pending = (minValue + progress * step).coerceIn(minValue, maxValue)
                    valueLabel.text = "$pending$suffix"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            addView(valueLabel)
            addView(seekBar)
        }
        AlertDialog.Builder(context)
            .setTitle(Strings.get(context, titleRes))
            .setView(container)
            .setNegativeButton(Strings.get(context, R.string.hc_cancel), null)
            .setPositiveButton(Strings.get(context, R.string.hc_save)) { _, _ ->
                if (saveInt(context, settingKey, pending)) {
                    current = pending
                    summary = "$current$suffix"
                }
            }
            .show()
    }
}

/** Single-line text preference backed by a Settings.Global String. */
class GlobalTextPreference(
    context: Context,
    private val settingKey: String,
    private val titleRes: Int,
    private val defaultDisplay: String,
    private val dependsOn: Array<String> = emptyArray(),
) : EditTextPreference(context),
    LivePreference,
    AndroidPreference.OnPreferenceChangeListener,
    androidx.preference.EditTextPreference.OnBindEditTextListener {

    init {
        key = settingKey
        isPersistent = false
        val label = Strings.get(context, titleRes)
        setTitle(label)
        setDialogTitle(label)
        setPositiveButtonText(Strings.get(context, R.string.hc_save))
        setNegativeButtonText(Strings.get(context, R.string.hc_cancel))
        refresh()
        setOnPreferenceChangeListener(this)
        setOnBindEditTextListener(this)
    }

    override fun refresh() {
        val depsOk = dependenciesSatisfied(context, dependsOn)
        try {
            val value = Settings.Global.getString(context.contentResolver, settingKey).orEmpty()
            setText(value)
            isEnabled = depsOk
            summary = value.ifBlank { defaultDisplay }
        } catch (error: Throwable) {
            error.printStackTrace()
            isEnabled = false
            summary = Strings.get(context, R.string.hc_read_failed)
        }
    }

    override fun onBindEditText(editText: EditText) {
        editText.inputType = InputType.TYPE_CLASS_TEXT
        editText.setSingleLine(true)
        editText.hint = defaultDisplay
    }

    override fun onPreferenceChange(preference: AndroidPreference, value: Any?): Boolean {
        var errorMessage = R.string.hc_textfailed
        try {
            val text = (value as? String).orEmpty().trim()
            if (text.contains("\n") || text.contains("\r")) {
                errorMessage = R.string.hc_singleline
            } else if (Settings.Global.putString(context.contentResolver, settingKey, text)) {
                summary = text.ifBlank { defaultDisplay }
                return true
            }
        } catch (error: Throwable) {
            error.printStackTrace()
        }
        Toast.makeText(context, Strings.get(context, errorMessage), Toast.LENGTH_LONG).show()
        return false
    }
}

/** Row-1 / Row-2 selector for one status bar slot in the Control Center icon rows subpage. */
class IconRowOverridePreference(
    context: Context,
    private val slot: String,
    private val titleRes: Int,
) : Preference(context), LivePreference {
    private var currentRow = IconSlotPolicy.controlCenterRow(slot, emptySet())

    init {
        key = "cc_row_$slot"
        isPersistent = false
        setIconSpaceReserved(false)
        title = Strings.get(context, titleRes)
        setOnPreferenceClickListener {
            showDialog()
            true
        }
        refresh()
    }

    override fun refresh() {
        try {
            val raw = Settings.Global.getString(context.contentResolver, State.CC_ICON_ROW_OVERRIDES)
            val overrides = IconSlotPolicy.parseOverrides(raw)
            currentRow = IconSlotPolicy.controlCenterRow(slot, overrides)
            isEnabled = true
            summary = Strings.get(context, if (currentRow == 1) R.string.hc_cc_icon_row_1 else R.string.hc_cc_icon_row_2)
        } catch (error: Throwable) {
            error.printStackTrace()
            isEnabled = false
            summary = Strings.get(context, R.string.hc_read_failed)
        }
    }

    private fun showDialog() {
        val density = context.resources.displayMetrics.density
        val padH = (24f * density).toInt()
        val padV = (8f * density).toInt()
        val group = RadioGroup(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }
        var selectedRow = currentRow
        val labels = intArrayOf(R.string.hc_cc_icon_row_1, R.string.hc_cc_icon_row_2)
        for (i in labels.indices) {
            val rowValue = i + 1
            group.addView(RadioButton(context).apply {
                id = rowValue
                text = Strings.get(context, labels[i])
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding((8f * density).toInt(), (10f * density).toInt(), 0, (10f * density).toInt())
                isChecked = rowValue == currentRow
            })
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == 1 || checkedId == 2) selectedRow = checkedId
        }
        AlertDialog.Builder(context)
            .setTitle(Strings.get(context, titleRes))
            .setView(group)
            .setNegativeButton(Strings.get(context, R.string.hc_cancel), null)
            .setPositiveButton(Strings.get(context, R.string.hc_save)) { _, _ ->
                try {
                    val raw = Settings.Global.getString(context.contentResolver, State.CC_ICON_ROW_OVERRIDES)
                    val updated = IconSlotPolicy.withControlCenterRow(
                        IconSlotPolicy.parseOverrides(raw),
                        slot,
                        selectedRow,
                    )
                    if (Settings.Global.putString(
                            context.contentResolver,
                            State.CC_ICON_ROW_OVERRIDES,
                            IconSlotPolicy.formatOverrides(updated),
                        )
                    ) {
                        currentRow = selectedRow
                        summary = Strings.get(
                            context,
                            if (currentRow == 1) R.string.hc_cc_icon_row_1 else R.string.hc_cc_icon_row_2,
                        )
                        return@setPositiveButton
                    }
                } catch (error: Throwable) {
                    error.printStackTrace()
                }
                Toast.makeText(context, Strings.get(context, R.string.hc_savefailed), Toast.LENGTH_LONG).show()
            }
            .show()
    }
}

private fun saveInt(context: Context, key: String, value: Int): Boolean {
    try {
        if (Settings.Global.putInt(context.contentResolver, key, value)) return true
    } catch (error: Throwable) {
        error.printStackTrace()
    }
    Toast.makeText(context, Strings.get(context, R.string.hc_savefailed), Toast.LENGTH_LONG).show()
    return false
}

/** Secondary and tertiary Settings pages for icon tuning. */
object IconTunerPages {
    private val autoEnableHideOnWifi = arrayOf(State.setting(State.key(10)))
    private val depTypeSingle = arrayOf(State.setting(State.key(32)))
    private val depTypography = arrayOf(State.setting(State.key(34)))
    private val depHideDate = arrayOf(State.setting(State.key(35)))
    private val depTwoLine = arrayOf(State.setting(State.key(35)), State.setting(State.key(36)))
    private val depBadge = arrayOf(
        State.setting(State.key(35)),
        State.setting(State.key(36)),
        State.setting(State.key(37)),
    )

    private val slotCatalog = arrayOf(
        "handle" to R.string.hc_slot_handle,
        "network_speed" to R.string.hc_slot_network_speed,
        "mute" to R.string.hc_slot_mute,
        "micphone" to R.string.hc_slot_micphone,
        "headset" to R.string.hc_slot_headset,
        "mikey" to R.string.hc_slot_mikey,
        "privacy_mode" to R.string.hc_slot_privacy_mode,
        "nfc" to R.string.hc_slot_nfc,
        "gps" to R.string.hc_slot_gps,
        "missed_call" to R.string.hc_slot_missed_call,
        "managed_profile" to R.string.hc_slot_managed_profile,
        "second_space" to R.string.hc_slot_second_space,
        "ime" to R.string.hc_slot_ime,
        "cast" to R.string.hc_slot_cast,
        "location" to R.string.hc_slot_location,
        "stealth" to R.string.hc_slot_stealth,
        "tty" to R.string.hc_slot_tty,
        "alarm_clock" to R.string.hc_slot_alarm_clock,
        "vpn" to R.string.hc_slot_vpn,
        "ethernet" to R.string.hc_slot_ethernet,
        "handle_battery" to R.string.hc_slot_handle_battery,
        "bluetooth" to R.string.hc_slot_bluetooth,
        "bluetooth_handsfree_battery" to R.string.hc_slot_bluetooth_handsfree_battery,
        "hotspot" to R.string.hc_slot_hotspot,
        "sound_box_group" to R.string.hc_slot_sound_box_group,
        "stereo" to R.string.hc_slot_stereo,
        "sound_box_screen" to R.string.hc_slot_sound_box_screen,
        "sound_box" to R.string.hc_slot_sound_box,
        "wireless_headset" to R.string.hc_slot_wireless_headset,
        "zen" to R.string.hc_slot_zen,
        "volume" to R.string.hc_slot_volume,
        "dist_compute" to R.string.hc_slot_dist_compute,
        "camera" to R.string.hc_slot_camera,
        "glasses" to R.string.hc_slot_glasses,
        "car" to R.string.hc_slot_car,
        "tv" to R.string.hc_slot_tv,
        "pc" to R.string.hc_slot_pc,
        "pad" to R.string.hc_slot_pad,
        "phone" to R.string.hc_slot_phone,
        "hd" to R.string.hc_slot_hd,
        "airplane" to R.string.hc_slot_airplane,
        "mobile" to R.string.hc_slot_mobile,
        "demo_mobile" to R.string.hc_slot_demo_mobile,
        "no_sim" to R.string.hc_slot_no_sim,
        "wifi" to R.string.hc_slot_wifi,
        "demo_wifi" to R.string.hc_slot_demo_wifi,
    )

    @JvmStatic
    fun iconTuner(page: Page) {
        val ctx = page.context
        page.group(R.string.hc_icon_group_mobile)
            .add(
                GlobalChoicePreference(
                    ctx,
                    State.ICON_MOBILE_ROW_STYLE,
                    R.string.hc_icon_mobile_row_style,
                    intArrayOf(R.string.hc_icon_mobile_row_slot, R.string.hc_icon_mobile_row_data_first),
                    defaultValue = 0,
                ),
            )
            .feature(
                32,
                R.string.hc_icon_cellular_type_single,
                R.string.hc_icon_cellular_type_single_desc,
                autoEnable = autoEnableHideOnWifi,
            )
            .add(
                GlobalChoicePreference(
                    ctx,
                    State.ICON_CELLULAR_TYPE_ORDER,
                    R.string.hc_icon_cellular_type_order,
                    intArrayOf(
                        R.string.hc_icon_cellular_type_order_default,
                        R.string.hc_icon_cellular_type_order_swap,
                        R.string.hc_icon_cellular_type_order_right,
                        R.string.hc_icon_cellular_type_order_left,
                    ),
                    defaultValue = 0,
                    dependsOn = depTypeSingle,
                ),
            )
            .feature(33, R.string.hc_icon_small_5ga, R.string.hc_icon_small_5ga_desc)
            .feature(34, R.string.hc_icon_type_typography, R.string.hc_icon_type_typography_desc)
            .add(
                GlobalSliderPreference(
                    ctx,
                    State.ICON_TYPE_SIZE_PERCENT,
                    R.string.hc_icon_type_size,
                    minValue = 50,
                    maxValue = 150,
                    step = 1,
                    defaultValue = 100,
                    suffix = "%",
                    dependsOn = depTypography,
                ),
            )
            .add(
                GlobalSliderPreference(
                    ctx,
                    State.ICON_TYPE_WEIGHT,
                    R.string.hc_icon_type_weight,
                    minValue = 100,
                    maxValue = 900,
                    step = 25,
                    defaultValue = 400,
                    dependsOn = depTypography,
                ),
            )
            .add(
                GlobalChoicePreference(
                    ctx,
                    State.ICON_NON_DEFAULT_SIM_VISIBILITY,
                    R.string.hc_icon_non_default_sim,
                    intArrayOf(
                        R.string.hc_icon_sim_default,
                        R.string.hc_icon_sim_hide_statusbar,
                        R.string.hc_icon_sim_hide_all,
                    ),
                    defaultValue = 0,
                ),
            )

        page.group(R.string.hc_icon_group_carrier)
            .feature(35, R.string.hc_cc_hide_date, R.string.hc_cc_hide_date_desc)
            .feature(36, R.string.hc_cc_carrier_two_line, R.string.hc_cc_carrier_two_line_desc, depHideDate)
        Pages.link(page, Pages.CC_ICON_ROWS, R.string.hc_cc_icon_rows_desc, depTwoLine)
        page.feature(37, R.string.hc_cc_carrier_show_badge, R.string.hc_cc_carrier_show_badge_desc, depTwoLine)
            .add(GlobalTextPreference(ctx, State.CC_CARRIER_BADGE_ONE, R.string.hc_cc_carrier_badge_one, "1", depBadge))
            .add(GlobalTextPreference(ctx, State.CC_CARRIER_BADGE_TWO, R.string.hc_cc_carrier_badge_two, "2", depBadge))
            .feature(38, R.string.hc_cc_carrier_show_non_data_type, R.string.hc_cc_carrier_show_non_data_type_desc, depTwoLine)

        page.group(R.string.hc_icon_group_battery)
            .add(
                GlobalChoicePreference(
                    ctx,
                    State.CC_BATTERY_PERCENT_STYLE,
                    R.string.hc_cc_battery_style,
                    intArrayOf(
                        R.string.hc_cc_battery_system,
                        R.string.hc_cc_battery_trailing,
                        R.string.hc_cc_battery_leading,
                    ),
                    defaultValue = 0,
                ),
            )
    }

    @JvmStatic
    fun ccIconRows(page: Page) {
        page.group(null)
        for ((slot, labelRes) in slotCatalog) {
            page.add(IconRowOverridePreference(page.context, slot, labelRes))
        }
    }
}
