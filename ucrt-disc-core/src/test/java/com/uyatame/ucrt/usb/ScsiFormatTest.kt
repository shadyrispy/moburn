package com.uyatame.ucrt.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ScsiFormatTest {
    @Test
    fun bdReQuickReformatList() {
        val d = ScsiFormat.bdRe(0x00B87400L)
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x02, 0x00, 0x08,
                0x00, 0xB8.toByte(), 0x74, 0x00,
                0xC0.toByte(), 0x00, 0x10, 0x00,
            ),
            d,
        )
    }

    @Test
    fun dvdRamFullFormatList() {
        val d = ScsiFormat.dvdRam(0x00230500L)
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x02, 0x00, 0x08,
                0x00, 0x23, 0x05, 0x00,
                0x00, 0x00, 0x08, 0x00,
            ),
            d,
        )
    }
}