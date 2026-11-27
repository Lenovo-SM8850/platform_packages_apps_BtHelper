/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.bluetooth.bthelper.buds

import android.media.Spatializer
import android.os.Binder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal class BudsHeadTracker(private val spatializer: Spatializer, private val address: String) {
    private val owner = Binder()
    private var opened = false
    private var neutral: BudsSpatialProtocol.Sample? = null
    private var previous: BudsSpatialProtocol.Rotation? = null
    private var lastSampleNanos = 0L
    private var discontinuity = 0

    fun wantsReports(): Boolean {
        if (!opened) opened = spatializer.openBluetoothHeadTracker(owner, address)
        if (!opened) return false
        val status = spatializer.getBluetoothHeadTrackerStatus(owner)
        if (status < 0) close()
        return status == 1
    }

    fun resetPose() {
        neutral = null
        previous = null
        discontinuity = (discontinuity + 1) and 0xff
    }

    fun close() {
        if (!opened) return
        opened = false
        resetPose()
        spatializer.closeBluetoothHeadTracker(owner)
    }

    fun publish(sample: BudsSpatialProtocol.Sample, timeNanos: Long) {
        if (!opened) return
        if (neutral?.role != sample.role || timeNanos - lastSampleNanos > 500_000_000L) {
            resetPose()
        }
        val reference = neutral ?: sample.also { neutral = it }
        // Compare in the gravity-aligned frame so a fixed earbud mounting rotation cancels.
        val orientation = sample.orientation * reference.orientation.inverse()
        val velocity = previous?.let { orientation * it.inverse() }
        val dt = (timeNanos - lastSampleNanos) / 1e9
        previous = orientation
        lastSampleNanos = timeNanos

        val report = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
        report.putVector(orientation, PI, 1.0)
        if (velocity != null && dt in 0.001..0.5) {
            report.putVector(velocity, 32.0, 1.0 / dt)
        } else {
            repeat(3) { report.putShort(0) }
        }
        report.put(discontinuity.toByte())
        spatializer.sendBluetoothHeadTrackerPose(owner, report.array())
    }

    private fun ByteBuffer.putVector(
        rotation: BudsSpatialProtocol.Rotation,
        limit: Double,
        rate: Double,
    ) {
        val (w, x, y, z) = rotation
        val norm = sqrt(x * x + y * y + z * z)
        val sign = if (w < 0) -1 else 1
        val scale = if (norm < 1e-6) 0.0 else sign * 2 * atan2(norm, abs(w)) * rate / norm
        // Keep the gravity-aligned yaw on Z, the vertical axis of the HID world frame.
        putShort(quantize(x * scale, limit))
        putShort(quantize(y * scale, limit))
        putShort(quantize(z * scale, limit))
    }

    private fun quantize(value: Double, limit: Double): Short =
        (value.coerceIn(-limit, limit) * (32767.0 / limit)).roundToInt().toShort()
}
