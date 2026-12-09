package com.uyatame.ucrt.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** SCSI 错误码与描述的统一映射 */
class ScsiErrorTextTest {
    @Test
    fun codesAreStableAndCarryAllFields() {
        assertEquals("SCSI-2-04-08", ScsiErrorText.code(ScsiException(2, 0x04, 0x08, "long write")))
        assertEquals("SCSI-5-64", ScsiErrorText.code(ScsiException(5, 0x64, 0, "illegal mode")))
        assertEquals("SCSI--1-00", ScsiErrorText.code(ScsiException(-1, 0, 0, "usb")))
    }

    @Test
    fun longWriteMapsToReadableText() {
        val d = ScsiErrorText.resolveId(ScsiException(2, 0x04, 0x08, "long write"))
        assertNotEquals(0, d)
        assertEquals(d, ScsiErrorText.resolveId(ScsiException(2, 0x04, 0x08, "other")))
    }

    @Test
    fun noMediaAndIllegalModeHaveOwnText() {
        val noMedia = ScsiErrorText.resolveId(ScsiException(2, 0x3A, 0, "no media"))
        val illegalMode = ScsiErrorText.resolveId(ScsiException(5, 0x64, 0, "illegal mode"))
        val longWrite = ScsiErrorText.resolveId(ScsiException(2, 0x04, 0x08, "long write"))
        assertNotEquals(noMedia, illegalMode)
        assertNotEquals(noMedia, longWrite)
    }

    @Test
    fun unknownCombosFallBackToKeyText() {
        val d1 = ScsiErrorText.resolveId(ScsiException(2, 0x99, 0x99, "odd"))
        val d2 = ScsiErrorText.resolveId(ScsiException(2, 0x98, 0x98, "odd"))
        assertEquals(d1, d2)
    }
}
