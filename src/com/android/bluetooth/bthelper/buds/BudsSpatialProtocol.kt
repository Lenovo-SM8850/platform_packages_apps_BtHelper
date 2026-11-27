/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.bluetooth.bthelper.buds

import java.io.InputStream
import kotlin.math.sqrt

internal object BudsSpatialProtocol {
    const val ACK = 0x42
    const val STATUS = 0x60
    const val EXTENDED_STATUS = 0x61
    const val SPATIAL = 0x7c
    const val SENSOR_EVENT = 0xc2
    const val SENSOR_CONTROL = 0xc3
    const val ATTACH = 0x00
    const val DETACH = 0x01
    const val ATTACHED = 0x02
    const val KEEP_ALIVE = 0x04
    const val QUERY_SENSOR = 0x06
    const val SENSOR_SUPPORTED = 0x25
    const val POSE = 0x20

    private const val START = 0xfd
    private const val END = 0xdd
    private const val LENGTH_MASK = 0x3ff
    private const val FRAGMENT_FLAG = 0x2000
    private const val RESPONSE_FLAG = 0x1000
    private const val FRAME_OVERHEAD = 4

    data class Frame(val id: Int, val payload: ByteArray)
    data class Switches(val spatial: Boolean, val tracking: Boolean)
    data class Sample(val role: Int, val orientation: Rotation)

    fun encode(id: Int, payload: ByteArray, response: Boolean = false): ByteArray {
        val length = payload.size + 3
        require(length <= LENGTH_MASK)
        val header = length or (if (response) RESPONSE_FLAG else 0)
        val frame = ByteArray(length + FRAME_OVERHEAD)
        frame[0] = START.toByte()
        frame[1] = header.toByte()
        frame[2] = (header ushr 8).toByte()
        frame[3] = id.toByte()
        payload.copyInto(frame, 4)
        val crcOffset = frame.size - 3
        val crc = checksum(frame, 3, crcOffset)
        frame[crcOffset] = crc.toByte()
        frame[crcOffset + 1] = (crc ushr 8).toByte()
        frame[frame.lastIndex] = END.toByte()
        return frame
    }

    /** RFCOMM reads may split packets or contain several packets. */
    fun read(input: InputStream, onFrame: (Frame) -> Unit) {
        val buffer = ByteArray(LENGTH_MASK + FRAME_OVERHEAD)
        var used = 0
        while (true) {
            val count = input.read(buffer, used, buffer.size - used)
            if (count < 0) return
            used += count
            var offset = 0
            while (used - offset >= 3) {
                if (buffer.u8(offset) != START) {
                    offset++
                    continue
                }
                val header = buffer.u16(offset + 1)
                val length = header and LENGTH_MASK
                if (length < 3) {
                    offset++
                    continue
                }
                val end = offset + length + FRAME_OVERHEAD
                if (end > used) break
                val crcOffset = end - 3
                if (buffer.u8(end - 1) != END ||
                    checksum(buffer, offset + 3, crcOffset) != buffer.u16(crcOffset)
                ) {
                    offset++
                    continue
                }
                if (header and FRAGMENT_FLAG == 0) {
                    onFrame(Frame(buffer.u8(offset + 3), buffer.copyOfRange(offset + 4, crcOffset)))
                }
                offset = end
            }
            buffer.copyInto(buffer, 0, offset, used)
            used -= offset
        }
    }

    fun initialState(payload: ByteArray): Switches? = readSwitches(payload, 35, 42)

    fun acknowledgedState(payload: ByteArray): Switches? =
        if (payload.firstOrNull()?.toInt() == SPATIAL) readSwitches(payload, 1, 2) else null

    fun pose(payload: ByteArray): Sample? {
        if (payload.firstOrNull()?.toInt() != POSE) return null
        val offset = when (payload.size) {
            10, 38 -> 1
            else -> {
                if (payload.size < 11) return null
                val count = payload.u8(1)
                if (count == 0 || payload.size != 3 + 8 * count) return null
                // All samples have the same role. Take the newest sample in the batch.
                2 + 8 * (count - 1)
            }
        }
        val role = if (payload.u8(payload.lastIndex) == 0) 0 else 1
        val orientation = Rotation(
            payload.u16(offset).toShort() / 10_000.0,
            payload.u16(offset + 2).toShort() / 10_000.0,
            payload.u16(offset + 4).toShort() / 10_000.0,
            payload.u16(offset + 6).toShort() / 10_000.0,
        )
        val norm = orientation.norm()
        if (norm !in 0.95..1.05) return null
        return Sample(role, orientation.scaled(1.0 / norm))
    }

    private fun readSwitches(payload: ByteArray, spatial: Int, tracking: Int): Switches? {
        if (payload.size <= tracking ||
            payload.u8(spatial) !in 0..1 || payload.u8(tracking) !in 0..1
        ) return null
        return Switches(payload.u8(spatial) == 1, payload.u8(tracking) == 1)
    }

    private fun ByteArray.u8(offset: Int) = this[offset].toInt() and 0xff

    private fun ByteArray.u16(offset: Int) = u8(offset) or (u8(offset + 1) shl 8)

    private fun checksum(bytes: ByteArray, start: Int, end: Int): Int {
        var crc = 0
        for (index in start until end) {
            crc = crc xor (bytes.u8(index) shl 8)
            repeat(8) {
                val polynomial = if (crc and 0x8000 != 0) 0x1021 else 0
                crc = ((crc shl 1) xor polynomial) and 0xffff
            }
        }
        return crc
    }

    data class Rotation(val w: Double, val x: Double, val y: Double, val z: Double) {
        fun norm() = sqrt(w * w + x * x + y * y + z * z)

        fun scaled(scale: Double) = Rotation(w * scale, x * scale, y * scale, z * scale)

        fun inverse() = Rotation(w, -x, -y, -z)

        operator fun times(other: Rotation) = Rotation(
            w * other.w - x * other.x - y * other.y - z * other.z,
            w * other.x + x * other.w + y * other.z - z * other.y,
            w * other.y - x * other.z + y * other.w + z * other.x,
            w * other.z + x * other.y - y * other.x + z * other.w,
        )
    }
}
