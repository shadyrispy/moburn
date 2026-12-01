package com.uyatame.ucrt.burn

import com.uyatame.ucrt.usb.UsbScsiDrive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RW 盘片「可追加 / 可擦除」的判定 */
class DataDiscStateTest {
    private fun state(
        profile: Int,
        status: Int,
        overwrite: Boolean,
        erasable: Boolean = true,
        readable: Boolean = status in 1..2,
    ) = DataDiscState(
        driveName = "test",
        profile = profile,
        profileName = "test",
        status = status,
        lastSessionState = if (status == 2) 3 else 0,
        erasable = erasable,
        isDvd = profile != DataBurner.CD_RW,
        capacitySectors = 2_298_496,
        oldSessionStart = 0,
        lastLeadOut = 2_298_496,
        nextSessionStart = if (status == 0) 0 else 4096,
        nwa = -1,
        lastTrack = 1,
        sessions = if (status == 0) 0 else 1,
        lastSessionFirstTrack = 1,
        freeBlocks = -1,
        supported = true,
        readable = readable,
        usedSectors = if (status == 0) 0 else 4096,
        overwrite = overwrite,
        canErase = erasable,
    )

    @Test
    fun dvdRwRestrictedClosedCanStillGrow() {
        val s = state(DataBurner.DVD_RW_RESTRICTED, 2, overwrite = true)
        assertTrue("已关闭的 RO 盘也能追加写入", s.appendable)
        assertTrue(s.writable)
        assertFalse(s.blank)
    }

    @Test
    fun dvdRwRestrictedBlankCanWrite() {
        val s = state(DataBurner.DVD_RW_RESTRICTED, 0, overwrite = true)
        assertTrue(s.writable)
        assertFalse("空盘是新写入而非追加", s.appendable)
    }

    @Test
    fun cdRwClosedMustBeErasedFirst() {
        val s = state(DataBurner.CD_RW, 2, overwrite = false)
        assertFalse("已关闭的 CD-RW 需要先擦除", s.writable)
        assertFalse(s.appendable)
        assertTrue(s.canErase)
    }

    @Test
    fun cdRwAppendableWhenOpen() {
        val s = state(DataBurner.CD_RW, 1, overwrite = false)
        assertTrue(s.appendable)
        assertTrue(s.writable)
    }

    @Test
    fun dvdRSequentialProfileIsSupported() {
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_R_SEQ, 0))
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_R_SEQ, 1))
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_R_SEQ, 2))
        assertEquals("DVD-R", UsbScsiDrive.profileName(DataBurner.DVD_R_SEQ))
    }

    @Test
    fun unknownProfileIsNotTreatedAsWritable() {
        assertFalse(DataBurner.isSupportedProfile(0x001F, 0))
    }

    @Test
    fun p2MediaProfilesAreRecognized() {
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_PLUS_RW, 0))
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_PLUS_R, 0))
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_PLUS_R_DL, 0))
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_RAM, 0))
        assertTrue(DataBurner.isSupportedProfile(DataBurner.BD_R, 0))
        assertTrue(DataBurner.isSupportedProfile(DataBurner.BD_RE, 0))
        assertEquals("DVD-RAM", UsbScsiDrive.profileName(DataBurner.DVD_RAM))
        assertEquals("DVD+RW", UsbScsiDrive.profileName(DataBurner.DVD_PLUS_RW))
        assertEquals("DVD+R DL", UsbScsiDrive.profileName(DataBurner.DVD_PLUS_R_DL))
        assertEquals("BD-R", UsbScsiDrive.profileName(DataBurner.BD_R))
        assertEquals("BD-RE", UsbScsiDrive.profileName(DataBurner.BD_RE))
    }

    @Test
    fun dvdPlusRwIsOverwriteMedia() {
        assertTrue(DataBurner.isSupportedProfile(DataBurner.DVD_PLUS_RW, 0))
        assertTrue(state(DataBurner.DVD_PLUS_RW, 0, overwrite = true).writable)
        assertTrue(state(DataBurner.DVD_PLUS_RW, 2, overwrite = true).appendable)
        assertTrue(state(DataBurner.DVD_PLUS_RW, 2, overwrite = true).canErase)
    }

    @Test
    fun rewriteableP2MediaIsWritableWhenBlank() {
        assertTrue(state(DataBurner.DVD_RAM, 0, overwrite = true).writable)
        assertTrue(state(DataBurner.BD_RE, 0, overwrite = true).writable)
        assertTrue(state(DataBurner.BD_R, 0, overwrite = false).writable)
        assertTrue(state(DataBurner.DVD_PLUS_R_DL, 0, overwrite = false).writable)
    }

    @Test
    fun hybridUdfIsDetected() {
        val hybrid = DataDiscState(
            driveName = "test",
            profile = DataBurner.DVD_R,
            profileName = "DVD-R",
            status = 1,
            lastSessionState = 0,
            erasable = false,
            isDvd = true,
            capacitySectors = 2_298_496,
            oldSessionStart = 0,
            lastLeadOut = 2_298_496,
            nextSessionStart = 100,
            nwa = -1,
            lastTrack = 1,
            sessions = 1,
            lastSessionFirstTrack = 1,
            freeBlocks = -1,
            supported = true,
            readable = true,
            usedSectors = 100,
            overwrite = false,
            canErase = false,
            filesystem = "ISO9660 + UDF 1.02",
        )
        assertTrue(hybrid.hasIso)
        assertTrue(hybrid.hasUdf)
    }

    @Test
    fun noMediaScsiErrorsAreRecognized() {
        assertTrue(DataBurner.isNoMediaError(com.uyatame.ucrt.usb.ScsiException(2, 0x3A, 0, "no media")))
        assertTrue(DataBurner.isNoMediaError(com.uyatame.ucrt.usb.ScsiException(2, 0x04, 1, "not ready")))
        assertFalse(DataBurner.isNoMediaError(com.uyatame.ucrt.usb.ScsiException(5, 0x64, 0, "illegal mode")))
    }

    @Test
    fun erasedMediaWithoutIsoIsNotTreatedAsExistingVolume() {
        val blank = DataDiscState(
            driveName = "test",
            profile = DataBurner.DVD_RW_RESTRICTED,
            profileName = "DVD-RW",
            status = 2,
            lastSessionState = 3,
            erasable = true,
            isDvd = true,
            capacitySectors = 2_298_496,
            oldSessionStart = 0,
            lastLeadOut = 2_298_496,
            nextSessionStart = 0,
            nwa = -1,
            lastTrack = 1,
            sessions = 1,
            lastSessionFirstTrack = 1,
            freeBlocks = -1,
            supported = true,
            readable = true,
            usedSectors = 0,
            overwrite = true,
            canErase = true,
            filesystem = "",
        )
        assertFalse(blank.hasIso)
    }
}