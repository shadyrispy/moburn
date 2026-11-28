package com.uyatame.ucrt.udf

import org.junit.Assert.assertEquals
import org.junit.Test

class UdfTimestampTest {
    @Test
    fun epochIsEncodedAsUtc() {
        val t = UdfTimestamp.fromEpochSeconds(0L)
        assertEquals(1970, t.year)
        assertEquals(1, t.month)
        assertEquals(1, t.day)
        assertEquals(0, t.hour)
        val b = t.toBytes()
        assertEquals(0x00, b[0].toInt() and 0xFF)
        assertEquals(0x10, b[1].toInt() and 0xFF) // type 1, timezone 0
        assertEquals(1970, (b[2].toInt() and 0xFF) or ((b[3].toInt() and 0xFF) shl 8))
        assertEquals(1, b[4].toInt())
    }

    @Test
    fun jstOffsetIsApplied() {
        val t = UdfTimestamp.fromEpochSeconds(0L, timezoneMinutes = 540)
        assertEquals(9, t.hour)
        assertEquals(540, t.timezoneMinutes)
        val parsed = UdfTimestamp.parse(t.toBytes())
        assertEquals(t, parsed)
    }

    @Test
    fun roundTrip() {
        val t = UdfTimestamp(
            year = 2026,
            month = 11,
            day = 28,
            hour = 10,
            minute = 32,
            second = 45,
            centiseconds = 12,
            hundredsOfMicroseconds = 34,
            microseconds = 56,
            timezoneMinutes = -300,
            type = 1,
        )
        assertEquals(t, UdfTimestamp.parse(t.toBytes()))
    }
}