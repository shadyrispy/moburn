package com.uyatame.ucrt.usb

import org.junit.Assert.assertEquals
import org.junit.Test

/** DVD-RW sequential 的写入条件应与 libburn 相同的页面 05h */
class ScsiWritePage5Test {
    private fun page(): ByteArray = ByteArray(50).also {
        it[0] = 0x05
        it[1] = 0x32
    }

    @Test
    fun legacyDvdRSequentialUsesIncrementalStreaming() {
        val p = page()
        ScsiWritePage5.compose(
            p,
            writeType = 0,
            testWrite = false,
            multiSession = true,
            blockType = 8,
            sessionFormat = 0,
            trackMode = 5,
            taoGap = 0,
            profile = 0x0B,
        )
        assertEquals(0x60, p[2].toInt() and 0xFF)
        assertEquals(0xE5, p[3].toInt() and 0xFF)
        assertEquals(16, p[13].toInt() and 0xFF)
    }

    @Test
    fun dvdRwSequentialUsesIncrementalStreaming() {
        val p = page()
        ScsiWritePage5.compose(
            p,
            writeType = 0,
            testWrite = false,
            multiSession = true,
            blockType = 8,
            sessionFormat = 0,
            trackMode = 5,
            taoGap = 0,
            profile = 0x14,
        )
        assertEquals(0x60, p[2].toInt() and 0xFF) // BUFE + LS_V
        assertEquals(0xE5, p[3].toInt() and 0xFF) // multi-session + FP + track mode 5
        assertEquals(8, p[4].toInt() and 0xFF)
        assertEquals(16, p[5].toInt() and 0xFF) // link size
        assertEquals(16, p[13].toInt() and 0xFF) // 32 KiB packet
    }

    @Test
    fun dvdRwSequentialTestWriteSetsTestBit() {
        val p = page()
        ScsiWritePage5.compose(
            p,
            writeType = 0,
            testWrite = true,
            multiSession = false,
            blockType = 8,
            sessionFormat = 0,
            trackMode = 5,
            taoGap = 0,
            profile = 0x14,
        )
        assertEquals(0x70, p[2].toInt() and 0xFF) // BUFE + LS_V + test
        assertEquals(0x25, p[3].toInt() and 0xFF) // FP + track mode 5
    }

    @Test
    fun dvdRwRestrictedOverwriteMatchesLibburn() {
        val p = page()
        ScsiWritePage5.compose(
            p,
            writeType = 0,
            testWrite = false,
            multiSession = true,
            blockType = 8,
            sessionFormat = 0,
            trackMode = 5,
            taoGap = 0,
            profile = 0x13,
        )
        assertEquals(0x40, p[2].toInt() and 0xFF) // BUFE only (no LS_V)
        assertEquals(0x25, p[3].toInt() and 0xFF) // FP + track mode 5, no multi
        assertEquals(16, p[13].toInt() and 0xFF)
    }

    @Test
    fun dvdDaoUsesWriteType2WithoutPackets() {
        val p = page()
        ScsiWritePage5.compose(
            p,
            writeType = 2,
            testWrite = false,
            multiSession = false,
            blockType = 8,
            sessionFormat = 0,
            trackMode = 5,
            taoGap = 0,
            profile = 0x14,
        )
        assertEquals(0x42, p[2].toInt() and 0xFF) // BUFE + DAO
        assertEquals(5, p[3].toInt() and 0xFF) // track mode 5, no FP
        assertEquals(0, p[13].toInt() and 0xFF) // no packet size
    }

    @Test
    fun cdKeepsTaoGap() {
        val p = page()
        ScsiWritePage5.compose(
            p,
            writeType = 1,
            testWrite = false,
            multiSession = true,
            blockType = 8,
            sessionFormat = 0,
            trackMode = 4,
            taoGap = 150,
            profile = 0,
        )
        assertEquals(0x41, p[2].toInt() and 0xFF)
        assertEquals(0xC4, p[3].toInt() and 0xFF)
        assertEquals(0, p[14].toInt() and 0xFF)
        assertEquals(150, p[15].toInt() and 0xFF)
    }
}
