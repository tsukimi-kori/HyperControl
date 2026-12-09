package com.cinexaft.hypercontrol.ui

import android.content.Context
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.preference.Preference as AndroidPreference
import com.android.settingslib.miuisettings.preference.EditTextPreference
import com.android.settingslib.miuisettings.preference.Preference
import com.cinexaft.hypercontrol.R
import com.cinexaft.hypercontrol.base.Entry.State
import com.cinexaft.hypercontrol.base.NativeScreen.Page
import com.cinexaft.hypercontrol.base.PageBridge.Strings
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

private fun saveInt(context: Context, key: String, value: Int): Boolean {
    try {
        if (Settings.Global.putInt(context.contentResolver, key, value)) return true
    } catch (error: Throwable) {
        error.printStackTrace()
    }
    Toast.makeText(context, Strings.get(context, R.string.hc_savefailed), Toast.LENGTH_LONG).show()
    return false
}

/** Secondary Settings page for icon tuning. */
object IconTunerPages {
    private val autoEnableHideOnWifi = arrayOf(State.setting(State.key(10)))
    private val depHideDate = arrayOf(State.setting(State.key(35)))
    private val depTwoLine = arrayOf(State.setting(State.key(35)), State.setting(State.key(36)))
    private val depBadge = arrayOf(
        State.setting(State.key(35)),
        State.setting(State.key(36)),
        State.setting(State.key(37)),
    )

    @JvmStatic
    fun iconTuner(page: Page) {
        val ctx = page.context
        page.group(R.string.hc_icon_group_mobile)
            .feature(
                32,
                R.string.hc_icon_cellular_type_single,
                R.string.hc_icon_cellular_type_single_desc,
                autoEnable = autoEnableHideOnWifi,
            )
            .feature(33, R.string.hc_icon_small_5ga, R.string.hc_icon_small_5ga_desc)
            .feature(39, R.string.hc_icon_hide_non_default_sim, R.string.hc_icon_hide_non_default_sim_desc)

        page.group(R.string.hc_icon_group_carrier)
            .feature(35, R.string.hc_cc_hide_date, R.string.hc_cc_hide_date_desc)
            .feature(36, R.string.hc_cc_carrier_two_line, R.string.hc_cc_carrier_two_line_desc, depHideDate)
            .feature(37, R.string.hc_cc_carrier_show_badge, R.string.hc_cc_carrier_show_badge_desc, depTwoLine)
            .add(GlobalTextPreference(ctx, State.CC_CARRIER_BADGE_ONE, R.string.hc_cc_carrier_badge_one, "1", depBadge))
            .add(GlobalTextPreference(ctx, State.CC_CARRIER_BADGE_TWO, R.string.hc_cc_carrier_badge_two, "2", depBadge))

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
}
