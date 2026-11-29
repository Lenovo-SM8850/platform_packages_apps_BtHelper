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

    // Local commands for the shared socket, independent of the peer protocol.
    const val SHARED_POSE_OFF = 0
    const val SHARED_POSE_ON = 1

    private const val START = 0xfd
    private const val END = 0xdd
    private const val LEGACY_START = 0xfe
    private const val LEGACY_END = 0xee
    private const val LENGTH_MASK = 0x3ff
    private const val FRAGMENT_FLAG = 0x2000
    private const val RESPONSE_FLAG = 0x1000
    private const val FRAME_OVERHEAD = 4

    enum class Transport(val service: String, val legacyHeader: Boolean = false) {
        LEGACY("00001102-0000-1000-8000-00805f9b34fd", legacyHeader = true),
        SERIAL("00001101-0000-1000-8000-00805f9b34fb"),
        BUDS("2e73a4ad-332d-41fc-90e2-16bef06523f2");
    }

    enum class Model(
        private val product: String,
        private val advertisedName: String,
        private val colorIds: IntRange,
        val transport: Transport = Transport.BUDS,
    ) {
        BUDS("R170", "Buds", 257..257, Transport.LEGACY),
        BUDS_PLUS("R175", "Buds+", 258..266, Transport.SERIAL),
        BUDS_LIVE("R180", "Buds Live", 278..284, Transport.SERIAL),
        BUDS_PRO("R190", "Buds Pro", 298..301, Transport.SERIAL),
        BUDS2("R177", "Buds2", 313..321),
        BUDS2_PRO("R510", "Buds2 Pro", 325..328),
        BUDS_FE("R400", "Buds FE", 330..331),
        BUDS_CORE("R410", "Buds Core", 322..323),
        BUDS3("R530", "Buds3", 333..334),
        BUDS3_FE("R420", "Buds3 FE", 347..348),
        BUDS3_PRO("R630", "Buds3 Pro", 340..341),
        BUDS4("R540", "Buds4", 355..356),
        BUDS4_PRO("R640", "Buds4 Pro", 359..361);

        val supportsSpatialControl: Boolean
            get() = this == BUDS4 || this == BUDS4_PRO

        companion object {
            fun fromIdentifier(value: String?): Model? {
                val name = value?.trim() ?: return null
                val id = name.toIntOrNull()
                return entries.firstOrNull { model ->
                    name.equals(model.product, ignoreCase = true) ||
                        name.equals("SM-${model.product}", ignoreCase = true) ||
                        name.equals(model.advertisedName, ignoreCase = true) ||
                        name.equals("Galaxy ${model.advertisedName}", ignoreCase = true) ||
                        (id != null && id in model.colorIds)
                } ?: when {
                    name.startsWith("Galaxy Buds (") && name.endsWith(")") -> BUDS
                    name.startsWith("Galaxy Buds+ (") && name.endsWith(")") -> BUDS_PLUS
                    name.equals("SM-R400N", ignoreCase = true) || name.equals("R400N", ignoreCase = true) -> BUDS_FE
                    id == 14337 -> BUDS2
                    else -> null
                }
            }

            fun fromStatus(payload: ByteArray, transport: Transport, hint: Model?): Model? {
                if (transport.legacyHeader) return BUDS
                val offset = if (hint == BUDS_PLUS) 15 else 14
                if (payload.size < offset + 4) return null
                fun modelAt(index: Int) = fromIdentifier(payload.u16(index).toString())
                val left = modelAt(offset)
                val right = modelAt(offset + 2)
                if (left != null && right != null && left != right) return null
                return left ?: right
            }
        }
    }

    data class Frame(val id: Int, val payload: ByteArray)
    data class Switches(val spatial: Boolean, val tracking: Boolean)
    data class Sample(val role: Int, val orientation: Rotation)
    data class Battery(
        val left: Int?,
        val right: Int?,
        val caseLevel: Int?,
        val leftCharging: Boolean?,
        val rightCharging: Boolean?,
        val caseCharging: Boolean?,
    )

    fun battery(frame: Frame, model: Model?, basicStatus: Battery? = null): Battery? {
        if (model == null) return null
        val payload = frame.payload
        val leftOffset = when (frame.id) {
            STATUS -> 1
            EXTENDED_STATUS -> 2
            else -> return null
        }
        if (model == Model.BUDS) {
            // Legacy basic status starts with ear type. Extended status starts with a revision.
            if (payload.size < leftOffset + 5 ||
                (frame.id == EXTENDED_STATUS && payload.u8(0) !in 1..3)
            ) return null
            return Battery(
                left = payload.batteryLevel(leftOffset),
                right = payload.batteryLevel(leftOffset + 1),
                caseLevel = null,
                leftCharging = null,
                rightCharging = null,
                caseCharging = null,
            )
        }
        if (payload.size < leftOffset + 6) return null

        val revision = payload.u8(0)
        val chargingOffset = if (frame.id == STATUS) {
            if (revision != 1) return null
            when (model) {
                Model.BUDS_PLUS, Model.BUDS_LIVE, Model.BUDS_PRO -> null
                Model.BUDS2, Model.BUDS2_PRO -> 7.takeIf { payload.size > it }
                else -> 7
            }
        } else {
            val revisions = when (model) {
                Model.BUDS_PLUS, Model.BUDS2_PRO -> 1..13
                Model.BUDS_LIVE -> 1..9
                Model.BUDS_PRO, Model.BUDS2 -> 1..10
                Model.BUDS_FE, Model.BUDS3, Model.BUDS3_PRO -> 1..2
                Model.BUDS4, Model.BUDS4_PRO -> 4..4
                // Their basic status is specified. The extended charging layout is unverified.
                Model.BUDS, Model.BUDS_CORE, Model.BUDS3_FE -> return null
            }
            if (revision !in revisions) return null
            when (model) {
                Model.BUDS2 -> 36.takeIf { revision >= 10 }
                Model.BUDS2_PRO -> {
                    // The known charging layouts end at the charging byte or the two call options.
                    if (revision >= 11 && payload.size > 46) return null
                    43.takeIf { revision >= 11 }
                }
                Model.BUDS_FE, Model.BUDS4, Model.BUDS4_PRO -> 43
                Model.BUDS3, Model.BUDS3_PRO -> 42
                else -> null
            }
        }
        if (chargingOffset != null && chargingOffset >= payload.size) return null

        val placement = payload.u8(leftOffset + 4)
        val left = payload.batteryLevel(leftOffset).takeIf { (placement ushr 4) in 1..3 }
        val right = payload.batteryLevel(leftOffset + 1).takeIf { (placement and 0xf) in 1..3 }
        val caseOffset = leftOffset + 5
        // A Buds4 startup extended report uses zero before the case publishes a level.
        val useBasicCase = model == Model.BUDS4 &&
            frame.id == EXTENDED_STATUS && payload.u8(caseOffset) == 0
        val caseLevel = if (useBasicCase) basicStatus?.caseLevel else payload.batteryLevel(caseOffset)
        val charging = chargingOffset?.let { payload.u8(it) }
        return Battery(
            left,
            right,
            caseLevel,
            charging?.let { left != null && it and 0x10 != 0 },
            charging?.let { right != null && it and 0x04 != 0 },
            if (useBasicCase) basicStatus?.caseCharging == true
            else charging?.let { caseLevel != null && it and 0x01 != 0 },
        )
    }

    private fun ByteArray.batteryLevel(offset: Int) = u8(offset).takeIf { it in 0..100 }

    fun encode(
        id: Int, payload: ByteArray, response: Boolean = false, legacyHeader: Boolean = false,
    ): ByteArray {
        val length = payload.size + 3
        require(length <= (if (legacyHeader) 0xff else LENGTH_MASK))
        val frame = ByteArray(length + FRAME_OVERHEAD)
        if (legacyHeader) {
            frame[0] = LEGACY_START.toByte()
            frame[1] = (if (response) 1 else 0).toByte()
            frame[2] = length.toByte()
        } else {
            val header = length or (if (response) RESPONSE_FLAG else 0)
            frame[0] = START.toByte()
            frame[1] = header.toByte()
            frame[2] = (header ushr 8).toByte()
        }
        frame[3] = id.toByte()
        payload.copyInto(frame, 4)
        val crcOffset = frame.size - 3
        val crc = checksum(frame, 3, crcOffset)
        frame[crcOffset] = crc.toByte()
        frame[crcOffset + 1] = (crc ushr 8).toByte()
        frame[frame.lastIndex] = (if (legacyHeader) LEGACY_END else END).toByte()
        return frame
    }

    /** RFCOMM reads may split packets or contain several packets. */
    fun read(input: InputStream, legacyHeader: Boolean = false, onFrame: (Frame) -> Unit) {
        val start = if (legacyHeader) LEGACY_START else START
        val endMarker = if (legacyHeader) LEGACY_END else END
        val buffer = ByteArray(LENGTH_MASK + FRAME_OVERHEAD)
        var used = 0
        while (true) {
            val count = input.read(buffer, used, buffer.size - used)
            if (count < 0) return
            used += count
            var offset = 0
            while (used - offset >= 3) {
                if (buffer.u8(offset) != start) {
                    offset++
                    continue
                }
                val header = if (legacyHeader) 0 else buffer.u16(offset + 1)
                val length = if (legacyHeader) buffer.u8(offset + 2) else header and LENGTH_MASK
                if (length < 3) {
                    offset++
                    continue
                }
                val end = offset + length + FRAME_OVERHEAD
                if (end > used) break
                val crcOffset = end - 3
                if (buffer.u8(end - 1) != endMarker ||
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
