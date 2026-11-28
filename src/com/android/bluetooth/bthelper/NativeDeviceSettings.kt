/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.android.bluetooth.bthelper

import android.content.Context
import android.os.Bundle
import com.android.bluetooth.bthelper.pods.AccessoryControls.Control
import com.android.bluetooth.bthelper.pods.AccessoryControls.State
import com.android.settingslib.bluetooth.devicesettings.ActionSwitchPreference
import com.android.settingslib.bluetooth.devicesettings.ActionSwitchPreferenceState
import com.android.settingslib.bluetooth.devicesettings.DeviceSetting
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingContract.PREFERENCE_UPDATE_TOKEN
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingId
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingItem
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingState
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingsConfig
import java.util.UUID

internal data class NativeSettingsAction(
    val address: String,
    val session: Long,
    val control: Control,
    val value: Int,
)

/** Adapts the single accessory session to the SettingsLib device-settings ABI. */
internal class NativeDeviceSettings(private val context: Context) {
    private val instance = UUID.randomUUID().toString()
    private val control = Control.ALTERNATE_HEAD_TRACKING_PACKETS

    // SettingsLib caches the configuration but observes the models across reconnects.
    fun config(): DeviceSettingsConfig = DeviceSettingsConfig(
        mainContentItems = buildList {
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_HEADER, "bluetooth_details_banner"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_GENERAL_BLUETOOTH_DEVICE_HEADER,
                "general_bluetooth_device_header"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_ADVANCED_HEADER, "advanced_bluetooth_device_header"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_LE_AUDIO_HEADER, "le_audio_bluetooth_device_header"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_HEARING_AID_PAIR_OTHER_BUTTON, "hearing_aid_pair_other_button"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_HEARING_AID_SPACE_LAYOUT, "hearing_aid_space_layout"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_ACTION_BUTTONS, "action_buttons"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_SPATIAL_AUDIO_MULTI_TOGGLE, "spatial_audio_group"))
            add(DeviceSettingItem(NativeSettingIds.ALTERNATE_HEAD_TRACKING_PACKETS,
                packageName = context.packageName,
                className = BtHelperDeviceSettingsProviderService::class.java.name,
                intentAction = DEVICE_SETTINGS_PROVIDER_ACTION))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_EXTRA_CONTROL, "audio_sharing_control"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_DEVICE_COMPANION_APPS, "device_companion_apps"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_HEARING_DEVICE_GROUP, "hearing_device_group"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_AUDIO_DEVICE_TYPE_GROUP, "bluetooth_audio_device_type_group"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_PROFILES, "bluetooth_profiles"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_UNKNOWN, "device_id_override_group"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_EXTRA_OPTIONS, "bt_extra_options"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_RELATED_TOOLS, "bluetooth_related_tools"))
            add(builtin(DeviceSettingId.DEVICE_SETTING_ID_DEVICE_DETAILS_FOOTER, "device_details_footer"))
        },
        moreSettingsItems = emptyList(),
    )

    fun settings(state: State): List<DeviceSetting> {
        if (state.address == null || !state.supports(control)) return emptyList()
        val value = state.value(control)?.takeIf { it in control.range } ?: return emptyList()
        val extras = Bundle().apply { putString(PREFERENCE_UPDATE_TOKEN, actionToken(state, value)) }
        val preference = ActionSwitchPreference.Builder()
            .setTitle(context.getString(R.string.use_alternate_head_tracking_packets_title))
            .setSummary(context.getString(R.string.use_alternate_head_tracking_packets_summary))
            .setHasSwitch(true)
            .setChecked(value == 1)
            .setAllowedChangingState(true)
            .setExtras(extras)
            .build()
        return listOf(DeviceSetting.Builder()
            .setSettingId(NativeSettingIds.ALTERNATE_HEAD_TRACKING_PACKETS)
            .setPreference(preference)
            .build())
    }

    fun decode(state: State, update: DeviceSettingState): NativeSettingsAction? {
        if (update.settingId != NativeSettingIds.ALTERNATE_HEAD_TRACKING_PACKETS) return null
        val address = state.address ?: return null
        val preference = update.preferenceState as? ActionSwitchPreferenceState ?: return null
        val value = if (preference.checked) 1 else 0
        if (!state.accepts(control, value)) return null
        val current = state.value(control)?.takeIf { it in control.range && it != value } ?: return null
        if (preference.extras.getString(PREFERENCE_UPDATE_TOKEN) != actionToken(state, current)) return null
        return NativeSettingsAction(address, state.session, control, value)
    }

    private fun actionToken(state: State, value: Int) =
        "$instance/${state.address}/${state.session}/$value"

    private fun builtin(id: Int, key: String) = DeviceSettingItem(id, preferenceKey = key)
}
