package com.cinexaft.hypercontrol.ui

import android.content.Context
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.preference.Preference as AndroidPreference
import com.android.settingslib.miuisettings.preference.EditTextPreference
import com.cinexaft.hypercontrol.R
import com.cinexaft.hypercontrol.base.Entry.State
import com.cinexaft.hypercontrol.base.NativeScreen.Page
import com.cinexaft.hypercontrol.base.PageBridge.Strings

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
    }
}
