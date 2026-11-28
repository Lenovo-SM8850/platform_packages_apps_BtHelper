/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.bluetooth.bthelper.buds

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.UserHandle

/** Settings bridge for the existing Bluetooth device detail switches. */
class BudsSpatialProvider : ContentProvider() {
    private lateinit var controller: BudsSpatialController

    override fun onCreate(): Boolean {
        controller = BudsSpatialController.getInstance(requireNotNull(context))
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        // ContentProvider.call does not enforce the manifest's read/write permissions.
        requireNotNull(context).enforceCallingPermission(
            Manifest.permission.BLUETOOTH_PRIVILEGED, "Buds spatial audio",
        )
        if (callingPackage != "com.android.settings" ||
            UserHandle.getUserId(Binder.getCallingUid()) != UserHandle.myUserId()
        ) throw SecurityException("Only Settings in the same user can access Buds spatial audio")
        val address = arg ?: return null
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return null

        val identity = Binder.clearCallingIdentity()
        try {
            if (!BudsSpatialController.isCurrentUser()) return null
            val state = controller.state(address)?.takeIf { it.spatialSupported } ?: return null
            return when (method) {
                "getState" -> Bundle().apply {
                    putBoolean("spatial", state.switches.spatial)
                    putBoolean("tracking", state.switches.tracking)
                    putBoolean("ready", state.ready)
                }
                "setSpatial", "setTracking" -> {
                    if (state.ready && extras != null && extras.containsKey("enabled")) {
                        controller.request(address, method == "setTracking", extras.getBoolean("enabled"))
                    }
                    null
                }
                else -> null
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()

    companion object {
        internal val URI: Uri = Uri.parse("content://com.android.bluetooth.bthelper.buds.spatial")
    }
}
