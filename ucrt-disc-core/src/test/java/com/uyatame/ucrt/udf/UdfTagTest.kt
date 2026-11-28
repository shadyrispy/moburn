package com.uyatame.ucrt.udf

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ECMA-167 的 Descriptor Tag 与 CRC。 */
class UdfTagTest {
    @Test
    fun crc16MatchesKnownVector() {
        assertEquals(0x31C3, UdfTag.crc16("123456789".toByteArray()))
    }

    @Test
    fun wrapComputesChecksumAndCrc() {
        val payload = ByteArray(32) { (it + 1).toByte() }
        val d = UdfTag.wrap(id = 257, version = 2, serial = 7, location = 1234, payload = payload)
        val h = UdfTag.parse(d)
        assertEquals(257, h.id)
        assertEquals(2, h.version)
        assertEquals(7, h.serial)
        assertEquals(1234L, h.location)
        assertEquals(payload.size, h.crcLength)
        assertEquals(UdfTag.checksum(d), h.checksum)
        assertTrue(UdfTag.isChecksumValid(d))
        assertTrue(UdfTag.isCrcValid(d))
        d[17] = (d[17].toInt() xor 1).toByte()
        assertFalse(UdfTag.isCrcValid(d))
    }

    @Test
    fun readsGoldenAvdp() {
        val f = File("src/test/resources/udf/desktop_bridge_udf150.iso")
        assertTrue(f.exists())
        val sector = ByteArray(2048)
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(256L * 2048L)
            raf.readFully(sector)
        }
        assertEquals(2, UdfTag.id(sector))
        assertTrue(UdfTag.isChecksumValid(sector))
        assertTrue(UdfTag.isCrcValid(sector))
    }
}