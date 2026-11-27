/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */

package com.android.bluetooth.bthelper.pods

import android.media.Spatializer
import android.os.Binder
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Translates AACP orientation into a standard Android head tracker for the paired audio device. */
internal class PodsHeadTracker(private val spatializer: Spatializer) {
    private val owner = Binder()
    private var address: String? = null
    private var attemptedAddress: String? = null
    private var nextOpenAtMs = 0L
    private var reference: Orientation? = null
    private var discontinuity = 0

    fun open(deviceAddress: String): Boolean {
        if (address == deviceAddress) return true
        close()
        val now = SystemClock.elapsedRealtime()
        if (attemptedAddress == deviceAddress && now < nextOpenAtMs) return false
        attemptedAddress = deviceAddress
        nextOpenAtMs = now + 5_000
        if (!spatializer.openBluetoothHeadTracker(owner, deviceAddress)) return false
        address = deviceAddress
        return true
    }

    fun isReporting(): Boolean {
        if (address == null) return false
        val status = spatializer.getBluetoothHeadTrackerStatus(owner)
        if (status < 0) close()
        return status == 1
    }

    fun resetPose() {
        reference = null
        discontinuity = (discontinuity + 1) and 0xff
    }

    fun close() {
        if (address == null) return
        address = null
        resetPose()
        spatializer.closeBluetoothHeadTracker(owner)
    }

    fun publish(motion: Motion) {
        if (address == null) return
        val neutral = reference ?: motion.orientation.also {
            reference = it
            Log.d("PodsHeadTracker", "Received the first pose for the platform tracker")
        }
        val relative = neutral.conjugate() * motion.orientation
        val length =
            sqrt(relative.x * relative.x + relative.y * relative.y + relative.z * relative.z)
        val angle = 2.0 * atan2(length, kotlin.math.abs(relative.w))
        val hemisphere = if (relative.w < 0) -1 else 1
        val scale = if (length < 1e-6) 0.0 else angle / length * hemisphere

        val report = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
        report.putShort(quantize(relative.x * scale, PI))
        report.putShort(quantize(relative.y * scale, PI))
        report.putShort(quantize(relative.z * scale, PI))
        report.putShort(quantize(motion.gx, 32.0))
        report.putShort(quantize(motion.gy, 32.0))
        report.putShort(quantize(motion.gz, 32.0))
        report.put(discontinuity.toByte())
        spatializer.sendBluetoothHeadTrackerPose(owner, report.array())
    }

    private fun quantize(value: Double, limit: Double): Short =
        (value.coerceIn(-limit, limit) * (32767.0 / limit)).roundToInt().toShort()

    data class Orientation(val x: Double, val y: Double, val z: Double, val w: Double) {
        fun conjugate() = Orientation(-x, -y, -z, w)

        operator fun times(other: Orientation) =
            Orientation(
                w * other.x + x * other.w + y * other.z - z * other.y,
                w * other.y - x * other.z + y * other.w + z * other.x,
                w * other.z + x * other.y - y * other.x + z * other.w,
                w * other.w - x * other.x - y * other.y - z * other.z,
            )
    }

    data class Motion(
        val orientation: Orientation,
        val gx: Double,
        val gy: Double,
        val gz: Double,
        val horizontal: Int,
        val vertical: Int,
    )

    companion object {
        private val sensorHeader = byteArrayOf(4, 0, 4, 0, 0x17, 0, 0, 0, 0x10, 0)
        private const val MOTION_PAYLOAD_SIZE = 58
        private const val SENSOR_HEADER_SIZE = 12
        private const val MAX_REPORT_SIZE = 256

        internal fun recordSize(packet: ByteArray, offset: Int): Int? {
            if (packet.size - offset < SENSOR_HEADER_SIZE ||
                sensorHeader.indices.any { packet[offset + it] != sensorHeader[it] }
            ) return null
            val low = packet[offset + 10].toInt() and 0xff
            val high = packet[offset + 11].toInt() and 0xff
            val size = SENSOR_HEADER_SIZE + low + (high shl 8)
            return size.takeIf { it <= MAX_REPORT_SIZE && it <= packet.size - offset }
        }

        fun decodeMotion(packet: ByteArray, service: Int): Motion? {
            if (packet.size < SENSOR_HEADER_SIZE + MOTION_PAYLOAD_SIZE ||
                recordSize(packet, 0) != packet.size
            ) return null

            try {
                val body = Message(packet, SENSOR_HEADER_SIZE, packet.size)
                while (body.hasField()) {
                    val tag = body.readVarint()
                    when (tag) {
                        0x1aL ->
                            readEvent(body.readMessage(), null)?.let {
                                return it
                            }
                        0x3aL ->
                            readEvent(body.readMessage(), service.toLong())?.let {
                                return it
                            }
                        else -> body.skip(tag)
                    }
                }
            } catch (_: IllegalArgumentException) {
                return null
            }
            return null
        }

        private fun readEvent(event: Message, expectedService: Long?): Motion? {
            var service: Long? = null
            var motion: Motion? = null
            while (event.hasField()) {
                val tag = event.readVarint()
                when (tag) {
                    0x08L -> service = event.readVarint()
                    0x1aL -> motion = event.readMessage().readOrientation()
                    else -> event.skip(tag)
                }
            }
            val matches =
                expectedService == null ||
                    service == expectedService ||
                    // The CMA command service is used to start the stream. Pose events
                    // can be reported under CMA (0x0f) or device motion (0x10).
                    (expectedService == 0x4fL && (service == 0x0fL || service == 0x10L))
            return if (matches) motion else null
        }

        private fun decodePayload(buffer: ByteBuffer): Motion? {
            if (
                buffer.remaining() != MOTION_PAYLOAD_SIZE ||
                    buffer.get(0) != 1.toByte() ||
                    buffer.get(9) != 3.toByte()
            )
                return null
            val x = buffer.getShort(20) / 32768.0
            val y = buffer.getShort(22) / 32768.0
            val z = buffer.getShort(24) / 32768.0
            val squared = x * x + y * y + z * z
            if (squared > 1.01) return null
            val norm = sqrt(squared.coerceAtLeast(1.0))
            val attitude =
                Orientation(x / norm, y / norm, z / norm, sqrt((1 - squared).coerceAtLeast(0.0)))
            return Motion(
                attitude,
                buffer.getShort(26) / 512.0,
                buffer.getShort(28) / 512.0,
                buffer.getShort(30) / 512.0,
                buffer.getShort(28).toInt(),
                buffer.getShort(30).toInt(),
            )
        }
    }

    /** Extents are checked before descending into a length-delimited AACP field. */
    private class Message(
        private val data: ByteArray,
        private var offset: Int,
        private val end: Int,
    ) {
        fun hasField() = offset < end

        fun readVarint(): Long {
            var result = 0L
            for (shift in 0..63 step 7) {
                require(hasField())
                val byte = data[offset++].toInt() and 0xff
                require(shift != 63 || byte in 0..1)
                result = result or ((byte and 0x7f).toLong() shl shift)
                if (byte < 0x80) return result
            }
            throw IllegalArgumentException("Invalid AACP varint")
        }

        fun readMessage(): Message {
            val length = readVarint()
            require(length in 0L..(end - offset).toLong())
            val start = offset
            offset += length.toInt()
            return Message(data, start, offset)
        }

        fun readOrientation(): Motion? =
            decodePayload(
                ByteBuffer.wrap(data, offset, end - offset).slice().order(ByteOrder.LITTLE_ENDIAN)
            )

        fun skip(tag: Long) {
            require(tag > 0)
            val size =
                when ((tag and 7L).toInt()) {
                    0 -> {
                        readVarint()
                        return
                    }
                    1 -> 8L
                    2 -> readVarint()
                    5 -> 4L
                    else -> throw IllegalArgumentException("Invalid AACP wire type")
                }
            require(size in 0L..(end - offset).toLong())
            offset += size.toInt()
        }
    }
}
