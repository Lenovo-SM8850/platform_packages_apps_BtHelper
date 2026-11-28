/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.android.bluetooth.bthelper

import android.app.Application
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.bluetooth.bthelper.pods.AccessoryControls
import com.android.bluetooth.bthelper.pods.AccessoryControls.Control
import com.android.bluetooth.bthelper.pods.AccessoryControls.State
import com.android.bluetooth.bthelper.utils.models.AirPodsPro2
import com.android.settingslib.bluetooth.devicesettings.ActionSwitchPreference
import com.android.settingslib.bluetooth.devicesettings.ActionSwitchPreferenceState
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingId
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingState
import com.android.settingslib.bluetooth.devicesettings.MultiTogglePreferenceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeDeviceSettingsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val mapper = NativeDeviceSettings(context)
    private val connected = State(
        address = "AA:BB:CC:DD:EE:FF",
        session = 1,
        connected = true,
        declared = AccessoryControls.profile(AirPodsPro2()),
        confirmed = mapOf(Control.ALTERNATE_HEAD_TRACKING_PACKETS to 0, Control.LISTENING_MODE to 3),
    )

    @Test
    fun alternateMotionIsTheOnlyProvidedControl() {
        val rendered = alternate(connected)
        assertFalse(rendered.checked)
        assertTrue(rendered.isAllowedChangingState)
        assertEquals(1, mapper.decode(connected, switch(true, rendered.extras))?.value)
        assertNull(mapper.decode(connected, switch(false, rendered.extras)))
    }

    @Test
    fun unknownValuesAndWrongTypesCannotBecomeCommands() {
        val rendered = alternate(connected)
        assertNull(mapper.decode(connected, switch(true, Bundle.EMPTY)))
        assertNull(mapper.decode(connected, switch(true, rendered.extras, id = 9999)))
        assertEquals(1, mapper.settings(connected).size)
        assertNull(mapper.decode(connected, DeviceSettingState.Builder()
            .setSettingId(NativeSettingIds.ALTERNATE_HEAD_TRACKING_PACKETS)
            .setPreferenceState(MultiTogglePreferenceState.Builder()
                .setState(1).setExtras(rendered.extras).build())
            .build()))
        assertTrue(mapper.settings(connected.copy(confirmed = emptyMap())).isEmpty())
        assertTrue(mapper.settings(connected.copy(declared = 0)).isEmpty())
    }

    @Test
    fun reconnectRestoresRowWithoutReusingCallbacks() {
        val layout = mapper.config()
        val stale = switch(true, alternate(connected).extras)
        val reconnecting = connected.copy(session = 2, connected = false, confirmed = emptyMap())
        assertTrue(mapper.settings(reconnecting).isEmpty())
        assertNull(mapper.decode(reconnecting, stale))
        val reconnected = reconnecting.copy(connected = true, confirmed = connected.confirmed)
        assertNull(mapper.decode(reconnected, stale))
        assertNull(NativeDeviceSettings(context).decode(connected, stale))
        assertEquals(2L, mapper.decode(reconnected, switch(true, alternate(reconnected).extras))?.session)
        assertEquals(layout.mainContentItems, mapper.config().mainContentItems)
    }

    @Test
    fun nativeLayoutUsesUniqueIdsAndKeepsPlatformRows() {
        val config = mapper.config()
        val items = config.mainContentItems
        val ids = items.map { it.settingId }
        val provided = items.single { it.className != null }
        assertEquals(items.size, ids.toSet().size)
        assertEquals(NativeSettingIds.ALTERNATE_HEAD_TRACKING_PACKETS, provided.settingId)
        assertEquals(BtHelperDeviceSettingsProviderService::class.java.name, provided.className)
        assertEquals(DEVICE_SETTINGS_PROVIDER_ACTION, provided.intentAction)
        assertFalse(provided.isOptional)
        assertEquals("spatial_audio_group", items[items.indexOf(provided) - 1].preferenceKey)
        assertTrue(items.any { it.preferenceKey == "bluetooth_profiles" })
        assertTrue(items.any { it.preferenceKey == "bluetooth_audio_device_type_group" })
        assertTrue(items.any { it.preferenceKey == "device_id_override_group" })
        assertFalse(ids.contains(DeviceSettingId.DEVICE_SETTING_ID_MORE_SETTINGS))
        assertTrue(config.moreSettingsItems.isEmpty())
    }

    private fun alternate(state: State) = mapper.settings(state)
        .single().preference as ActionSwitchPreference

    private fun switch(
        checked: Boolean,
        extras: Bundle,
        id: Int = NativeSettingIds.ALTERNATE_HEAD_TRACKING_PACKETS,
    ) = DeviceSettingState.Builder()
        .setSettingId(id)
        .setPreferenceState(ActionSwitchPreferenceState.Builder().setChecked(checked).setExtras(extras).build())
        .build()
}
