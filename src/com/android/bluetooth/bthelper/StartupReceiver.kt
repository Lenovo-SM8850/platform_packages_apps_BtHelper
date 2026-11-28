/*
 * SPDX-FileCopyrightText: Federico Dossena
 * SPDX-FileCopyrightText: The MoKee Open Source Project
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */

package com.android.bluetooth.bthelper

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserHandle
import com.android.bluetooth.bthelper.pods.AccessoryControls
import com.android.bluetooth.bthelper.pods.PodsService
import com.android.bluetooth.bthelper.utils.BtActionsFilter
import com.android.bluetooth.bthelper.utils.clearLegacySettingsSlice

internal fun BluetoothDevice.hasPodsService(): Boolean = uuids?.contains(Constants.PODS_UUID) == true

class StartupReceiver : BroadcastReceiver() {

    init {
        BtActionsFilter.onCreate()
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null || context == null) return

        val action = intent.action
        if (action == null || !BtActionsFilter.shouldHandleAction(action)) return

        if (action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            (action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) ==
                    BluetoothAdapter.STATE_ON)
        ) {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                ?.forEach { it.clearLegacySettingsSlice() }
            return
        }

        val device: BluetoothDevice =
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                ?: return

        if (action == BluetoothDevice.ACTION_BOND_STATE_CHANGED &&
            intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR) ==
                BluetoothDevice.BOND_NONE
        ) {
            if (device.address == AccessoryControls.state.value.address) maybeStopPodsService(context, device)
            AccessoryControls.forget(device.address, context.getSharedPreferences())
            return
        }

        if (action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED &&
            intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothAdapter.ERROR) ==
                BluetoothProfile.STATE_CONNECTED
        ) {
            device.clearLegacySettingsSlice()
        }
        onPodsDetected(context, intent, device)
    }

    private fun onPodsDetected(context: Context, intent: Intent, device: BluetoothDevice) {
        if (!device.hasPodsService()) return

        when (intent.action) {
            // A headset can retain its AACP link while individual audio profiles disconnect.
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                if (intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO) !=
                    BluetoothDevice.TRANSPORT_LE
                ) {
                    maybeStopPodsService(context, device)
                }
            }
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                if (device.bondState == BluetoothDevice.BOND_BONDED &&
                    intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothAdapter.ERROR) ==
                        BluetoothProfile.STATE_CONNECTED
                ) {
                    maybeStartPodsService(context, device)
                }
            }
        }
    }

    private fun maybeStartPodsService(context: Context, device: BluetoothDevice) {
        val serviceIntent =
            Intent(context, PodsService::class.java).apply {
                this.action = Constants.ACTION_CONNECTED
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            }
        context.startServiceAsUser(serviceIntent, UserHandle.CURRENT)
    }

    private fun maybeStopPodsService(context: Context, device: BluetoothDevice) {
        val serviceIntent =
            Intent(context, PodsService::class.java).apply {
                this.action = Constants.ACTION_DISCONNECTED
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            }
        context.startServiceAsUser(serviceIntent, UserHandle.CURRENT)
    }

    companion object {
        const val TAG: String = "StartupReceiver"
    }
}
