package com.uyatame.ucrt.burn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RW 盤の「追記できる / 消去できる」判定 */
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
        assertTrue("閉じた RO 盤でも追記できる", s.appendable)
        assertTrue(s.writable)
        assertFalse(s.blank)
    }

    @Test
    fun dvdRwRestrictedBlankCanWrite() {
        val s = state(DataBurner.DVD_RW_RESTRICTED, 0, overwrite = true)
        assertTrue(s.writable)
        assertFalse("空盤は追記ではなく新規書き込み", s.appendable)
    }

    @Test
    fun cdRwClosedMustBeErasedFirst() {
        val s = state(DataBurner.CD_RW, 2, overwrite = false)
        assertFalse("閉じた CD-RW は消去が必要", s.writable)
        assertFalse(s.appendable)
        assertTrue(s.canErase)
    }

    @Test
    fun cdRwAppendableWhenOpen() {
        val s = state(DataBurner.CD_RW, 1, overwrite = false)
        assertTrue(s.appendable)
        assertTrue(s.writable)
    }
}