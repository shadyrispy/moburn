package com.uyatame.ucrt.udf

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/** 统一的 Logical Volume Integrity Descriptor 布局 */
class UdfLvidTest {
    private fun u16(d: ByteArray, off: Int): Int =
        (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(d: ByteArray, off: Int): Long =
        (d[off].toLong() and 0xFF) or ((d[off + 1].toLong() and 0xFF) shl 8) or
            ((d[off + 2].toLong() and 0xFF) shl 16) or ((d[off + 3].toLong() and 0xFF) shl 24)

    @Test
    fun writesClosedIntegrityWithTablesAndImpUse() {
        val ts = UdfTimestamp(2026, 11, 29, 12, 0, 0)
        val d = UdfLvid.build(
            tagVersion = UdfTag.VERSION_2_00,
            location = 25,
            timestamp = ts,
            partitions = listOf(UdfLvid.Partition(freeBlocks = 10, usedBlocks = 5)),
            numFiles = 3,
            numDirs = 2,
            revision = UdfRevision.UDF_2_01,
        )
        assertEquals(9, u16(d, 0))
        assertEquals(25L, u32(d, 12))
        // payload 从 tag 之后开始：timestamp、closed、next extent、contents use
        assertEquals(ts, UdfTimestamp.parse(d, 16))
        assertEquals(1L, u32(d, 28))
        assertEquals(0L, u32(d, 32))
        assertEquals(1L, u32(d, 72)) // number of partitions
        assertEquals(46L, u32(d, 76)) // length of implementation use
        assertEquals(10L, u32(d, 80)) // freeSpaceTable[0]
        assertEquals(5L, u32(d, 84)) // sizeTable[0]
        // implementation use: regid + numFiles/numDirs + revisions
        assertEquals("*MOBURN UDF", UdfEntityId.parse(d, 88).identifier)
        assertEquals(3L, u32(d, 120))
        assertEquals(2L, u32(d, 124))
        val bb = ByteBuffer.wrap(d, 128, 6).order(ByteOrder.LITTLE_ENDIAN)
        val rev = (UdfRevision.UDF_2_01.major shl 8) or UdfRevision.UDF_2_01.minor
        assertEquals(rev.toShort(), bb.short)
        assertEquals(rev.toShort(), bb.short)
        assertEquals(rev.toShort(), bb.short)
    }
}
