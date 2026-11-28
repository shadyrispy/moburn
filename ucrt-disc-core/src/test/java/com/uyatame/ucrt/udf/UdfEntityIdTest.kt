package com.uyatame.ucrt.udf

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UdfEntityIdTest {
    @Test
    fun ostaDomainRevisionIsLittleEndianPair() {
        val id = UdfEntityId.ostaUdfCompliant(minor = 0x02, major = 0x01)
        val b = id.toBytes()
        assertEquals(0, b[0].toInt())
        assertEquals("*OSTA UDF Compliant", String(b, 1, 19, Charsets.US_ASCII))
        assertEquals(0x02, b[24].toInt())
        assertEquals(0x01, b[25].toInt())
        val parsed = UdfEntityId.parse(b)
        assertEquals(id.identifier, parsed.identifier)
        assertArrayEquals(id.suffix, parsed.suffix)
    }

    @Test
    fun readsGoldenBridgeDomain() {
        val f = File("src/test/resources/udf/desktop_bridge_udf150.iso")
        assertTrue(f.exists())
        val sector = ByteArray(2048)
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(26L * 2048L)
            raf.readFully(sector)
        }
        assertEquals(6, UdfTag.id(sector)) // Logical Volume Descriptor
        val domain = UdfEntityId.parse(sector, 216)
        assertEquals("*OSTA UDF Compliant", domain.identifier)
        assertEquals(0x50, domain.suffix[0].toInt())
        assertEquals(0x01, domain.suffix[1].toInt())
    }
}