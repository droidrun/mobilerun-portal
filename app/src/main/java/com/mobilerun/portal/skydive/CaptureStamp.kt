package com.mobilerun.portal.skydive

import kotlin.math.max

/**
 * Names every encoded picture with a millisecond stamp carried in an H.264 SEI message. The server
 * answers with the stamp of the picture it looked at, so stamps must be unique and strictly increasing.
 */
internal class CaptureStamp(wallClockMs: Long, private val originNs: Long) {
    private val originNtpMs = wallClockMs + NTP_EPOCH_OFFSET_MS
    private var last = 0L

    /** Stamp for a frame captured at [captureNs] (monotonic clock), never equal to an earlier one. */
    @Synchronized
    fun next(captureNs: Long): Long {
        last = max(last + 1, originNtpMs + (captureNs - originNs) / 1_000_000)
        return last
    }

    fun elapsedUs(captureNs: Long) = (captureNs - originNs) / 1_000

    companion object {
        const val NTP_EPOCH_OFFSET_MS = 2_208_988_800_000L
        private val ID = intArrayOf(0x76, 0x8b, 0xb5, 0x8b, 0x6d, 0x65, 0x47, 0x3f, 0xa6, 0x8d, 0x53, 0x54, 0x49, 0x4d, 0x45, 0x03)

        /** One complete SEI NAL unit, start code included. */
        fun sei(stampMs: Long, elapsedUs: Long): ByteArray {
            val body = ByteArray(2 + 40)
            body[0] = 5 // user data unregistered
            body[1] = 40
            for (i in ID.indices) body[2 + i] = ID[i].toByte()
            val seconds = stampMs / 1000
            val fraction = ((stampMs % 1000) * (1L shl 32) + 999) / 1000
            putInt(body, 18, seconds)
            putInt(body, 22, fraction)
            putLong(body, 26, elapsedUs)
            putLong(body, 34, Long.MIN_VALUE)
            val out = ArrayList<Byte>(64)
            out.addAll(listOf(0, 0, 0, 1, 6))
            var zeros = 0
            for (b in body) {
                val v = b.toInt() and 0xff
                if (zeros >= 2 && v <= 3) {
                    out.add(3)
                    zeros = 0
                }
                out.add(b)
                zeros = if (v == 0) zeros + 1 else 0
            }
            out.add(0x80.toByte())
            return out.toByteArray()
        }

        /** Reads back the millisecond stamp of an SEI made by [sei]. */
        fun stampOf(sei: ByteArray): Long? {
            val raw = ArrayList<Byte>()
            var zeros = 0
            for (i in 5 until sei.size) {
                val v = sei[i].toInt() and 0xff
                if (zeros >= 2 && v == 3) {
                    zeros = 0
                    continue
                }
                raw.add(sei[i])
                zeros = if (v == 0) zeros + 1 else 0
            }
            if (raw.size < 26) return null
            fun u32(at: Int) = (0 until 4).fold(0L) { acc, k -> (acc shl 8) or (raw[at + k].toLong() and 0xff) }
            return u32(18) * 1000 + u32(22) * 1000 / (1L shl 32)
        }

        /** Inserts [sei] right before the first coded slice of an Annex B access unit. */
        fun insert(unit: ByteArray, sei: ByteArray): ByteArray {
            var at = -1
            var i = 0
            while (i + 3 < unit.size) {
                if (unit[i].toInt() == 0 && unit[i + 1].toInt() == 0 && unit[i + 2].toInt() == 1) {
                    val type = unit[i + 3].toInt() and 0x1f
                    if (type in 1..5) {
                        at = if (i > 0 && unit[i - 1].toInt() == 0) i - 1 else i
                        break
                    }
                    i += 3
                } else {
                    i++
                }
            }
            if (at < 0) at = 0
            val out = ByteArray(unit.size + sei.size)
            System.arraycopy(unit, 0, out, 0, at)
            System.arraycopy(sei, 0, out, at, sei.size)
            System.arraycopy(unit, at, out, at + sei.size, unit.size - at)
            return out
        }

        private fun putInt(to: ByteArray, at: Int, v: Long) {
            for (k in 0 until 4) to[at + k] = (v ushr (24 - 8 * k)).toByte()
        }

        private fun putLong(to: ByteArray, at: Int, v: Long) {
            for (k in 0 until 8) to[at + k] = (v ushr (56 - 8 * k)).toByte()
        }
    }
}
