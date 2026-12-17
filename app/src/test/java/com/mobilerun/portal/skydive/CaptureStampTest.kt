package com.mobilerun.portal.skydive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureStampTest {
    @Test
    fun stampSurvivesTheRoundTrip() {
        val sei = CaptureStamp.sei(3_950_123_456_789L, 1234)
        assertEquals(3_950_123_456_789L, CaptureStamp.stampOf(sei))
        for (ms in listOf(0L, 1L, 999L, 1000L, 3_900_000_000_500L)) assertEquals(ms, CaptureStamp.stampOf(CaptureStamp.sei(ms, 0)))
    }

    @Test
    fun seiIsWellFormed() {
        val sei = CaptureStamp.sei(3_950_123_000_000L, 0)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 6, 5, 40), sei.copyOfRange(0, 7))
        assertEquals(0x80.toByte(), sei.last())
        // No start code may appear inside the unit: every 00 00 is followed by an escape or a byte > 3.
        for (i in 4 until sei.size - 2) {
            if (sei[i].toInt() == 0 && sei[i + 1].toInt() == 0) assertTrue((sei[i + 2].toInt() and 0xff) > 3 || sei[i + 2].toInt() == 3)
        }
    }

    @Test
    fun insertsBeforeTheFirstSliceAfterParameterSets() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 3)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 9, 9, 9)
        val sei = byteArrayOf(0, 0, 0, 1, 6, 7)
        val out = CaptureStamp.insert(sps + pps + idr, sei)
        assertArrayEquals(sps + pps + sei + idr, out)
    }

    @Test
    fun insertsBeforeThreeByteStartCodes() {
        val slice = byteArrayOf(0, 0, 1, 0x41, 5, 5)
        val sei = byteArrayOf(0, 0, 0, 1, 6)
        assertArrayEquals(sei + slice, CaptureStamp.insert(slice, sei))
    }

    @Test
    fun stampsAlwaysIncrease() {
        val stamps = CaptureStamp(1_700_000_000_000L, 0)
        val a = stamps.next(5_000_000)
        val b = stamps.next(5_000_000)
        val c = stamps.next(4_000_000)
        assertTrue(b > a && c > b)
        assertEquals(1_700_000_000_000L + CaptureStamp.NTP_EPOCH_OFFSET_MS + 5, a)
    }
}
