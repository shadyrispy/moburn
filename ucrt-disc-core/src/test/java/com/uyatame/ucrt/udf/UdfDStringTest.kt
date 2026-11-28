package com.uyatame.ucrt.udf

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class UdfDStringTest {
    @Test
    fun asciiUsesCompression8() {
        val expected = byteArrayOf(8, 't'.code.toByte(), 'e'.code.toByte(), 's'.code.toByte(), 't'.code.toByte())
        assertArrayEquals(expected, UdfDString.encode("test"))
        assertEquals("test", UdfDString.decode(expected))
    }

    @Test
    fun nonAsciiUsesCompression16() {
        val b = UdfDString.encode("中文")
        assertEquals(16, b[0].toInt())
        assertEquals(0x4E, b[1].toInt() and 0xFF)
        assertEquals(0x2D, b[2].toInt() and 0xFF)
        assertEquals(0x65, b[3].toInt() and 0xFF)
        assertEquals(0x87, b[4].toInt() and 0xFF)
        assertEquals("中文", UdfDString.decode(b))
    }

    @Test
    fun fixedFieldIsZeroPaddedAndDecoded() {
        val field = UdfDString.encodePadded("UDF102", 32)
        assertEquals(32, field.size)
        assertEquals("UDF102", UdfDString.decode(field, 0, 32))
    }

    @Test
    fun tooLongIsRejected() {
        try {
            UdfDString.encode("x".repeat(255))
            fail("255 个字符在 compression 8 下会占 256 字节")
        } catch (_: IOException) {
            // expected
        }
    }
}