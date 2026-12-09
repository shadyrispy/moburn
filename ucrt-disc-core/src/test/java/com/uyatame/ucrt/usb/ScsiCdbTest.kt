package com.uyatame.ucrt.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ScsiCdbTest {
    private fun hex(s: String): ByteArray =
        s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun write10() {
        // 10 字节: opcode, flags, LBA(4), reserved, transfer length(2), control
        assertArrayEquals(hex("2A 00 12 34 56 78 00 01 02 00"), ScsiCdb.write10(0x12345678L, 0x0102))
    }

    @Test
    fun write12() {
        assertArrayEquals(
            hex("AA 00 00 00 12 34 00 00 01 02 00 00"),
            ScsiCdb.write12(0x1234L, 0x0102L),
        )
    }

    @Test
    fun readDiscInfoUsesMsfBit() {
        assertArrayEquals(hex("51 02 00 00 00 00 00 00 22 00"), ScsiCdb.readDiscInfo(msf = true))
        assertArrayEquals(hex("51 00 00 00 00 00 00 00 22 00"), ScsiCdb.readDiscInfo(msf = false))
    }

    @Test
    fun getEventStatusNotificationUsesPolledMediaClass() {
        assertArrayEquals(
            hex("4A 01 00 00 10 00 00 00 08 00"),
            ScsiCdb.getEventStatusNotification(),
        )
    }

    @Test
    fun readTrackInfo() {
        assertArrayEquals(hex("52 01 00 00 00 FF 00 00 24 00"), ScsiCdb.readTrackInfo(0xFF))
        assertArrayEquals(hex("52 01 00 00 00 02 00 00 24 00"), ScsiCdb.readTrackInfo(2))
    }

    @Test
    fun reserveTrack() {
        assertArrayEquals(hex("53 00 00 00 00 01 02 03 04 00"), ScsiCdb.reserveTrack(0x01020304L))
    }

    @Test
    fun readToc() {
        assertArrayEquals(hex("43 00 00 00 00 00 01 03 24 00"), ScsiCdb.readToc(0, 1, 804))
        assertArrayEquals(hex("43 02 00 00 00 00 01 03 24 00"), ScsiCdb.readToc(0, 1, 804, msf = true))
        assertArrayEquals(hex("43 00 01 00 00 00 00 00 0C 00"), ScsiCdb.readToc(1, 0, 12))
    }

    @Test
    fun readDiscStructure() {
        assertArrayEquals(hex("AD 00 00 00 00 00 00 08 04 00"), ScsiCdb.readDiscStructure(0, 0, 0, 2052))
    }

    @Test
    fun preventRemovalAndClose() {
        assertArrayEquals(hex("1E 00 00 00 01 00"), ScsiCdb.preventMediumRemoval(true))
        assertArrayEquals(hex("1E 00 00 00 00 00"), ScsiCdb.preventMediumRemoval(false))
        assertArrayEquals(hex("5B 01 02 00 00 00 00 00 00 00"), ScsiCdb.closeTrackSession(2))
        assertArrayEquals(hex("5B 01 01 00 00 03 00 00 00 00"), ScsiCdb.closeTrackSession(1, 3))
    }

    @Test
    fun formatUnitQuickGrowLayoutMatchesGrowisofs() {
        assertArrayEquals(
            hex("04 11 00 00 00 00 00 02 00 08 00 00 00 00 00 00 4C 10"),
            ScsiCdb.formatUnitQuickGrow(),
        )
    }

    @Test
    fun readFormatCapacitiesCdbLayout() {
        assertArrayEquals(hex("23 00 00 00 00 00 00 00 00 00"), ScsiCdb.readFormatCapacities())
    }

    @Test
    fun setStreamingLayoutMatchesLibburn() {
        val d = ScsiCdb.setStreaming(writeKbps = 4 * 1350, endLba = 2_294_920)
        assertEquals(11 + 28, d.size)
        assertEquals(0xB6, d[0].toInt() and 0xFF)
        assertEquals(28, d[9].toInt() and 0xFF) // 12 字节 CDB：byte 9 是长度的低 8 位
        val body = d.copyOfRange(11, d.size)
        fun be32(o: Int) = ((body[o].toLong() and 0xFF) shl 24) or ((body[o + 1].toLong() and 0xFF) shl 16) or
            ((body[o + 2].toLong() and 0xFF) shl 8) or (body[o + 3].toLong() and 0xFF)
        assertEquals(2_294_920L, be32(8))
        assertEquals(0x1000_0000L, be32(12)) // 读速率不限制
        assertEquals(1000L, be32(16)) // 1 秒基准
        assertEquals(5400L, be32(20)) // 4x DVD
        assertEquals(1000L, be32(24))
        assertEquals(0, body[0].toInt()) // WRC=0
    }

    @Test
    fun startUnitCommandStartsWithoutEjecting() {
        assertArrayEquals(hex("1B 00 00 00 01 00"), ScsiCdb.startUnit())
    }

    @Test
    fun blankCommandSelectsMinimalOrFullErase() {
        assertArrayEquals(
            hex("A1 11 00 00 00 00 00 00 00 00 00 00"),
            ScsiCdb.blank(minimal = true),
        )
        assertArrayEquals(
            hex("A1 00 00 00 00 00 00 00 00 00 00 00"),
            ScsiCdb.blank(minimal = false),
        )
    }

    @Test
    fun setSpeed() {
        assertArrayEquals(hex("BB 00 05 80 FF FF 00 00 00 00 00 00"), ScsiCdb.setSpeed(1408))
        assertArrayEquals(hex("BB 00 FF FF FF FF 00 00 00 00 00 00"), ScsiCdb.setSpeed(0))
    }

    @Test
    fun dvdPlusRwFormatListLayout() {
        val d = dvdPlusRwFormatList(quick = true)
        assertEquals(16, d.size)
        assertEquals(0, d[4].toInt())
        assertEquals(0, d[5].toInt())
        assertEquals(0, d[6].toInt())
        assertEquals(8, d[7].toInt())
        assertEquals(0x26, d[8].toInt() and 0xFF)
        assertEquals(0x02, d[10].toInt() and 0xFF)
        assertEquals(0xFF, d[12].toInt() and 0xFF)
        assertEquals(0xFF, d[15].toInt() and 0xFF)
        val full = dvdPlusRwFormatList(quick = false)
        assertEquals(0x00, full[10].toInt() and 0xFF)
    }
}
