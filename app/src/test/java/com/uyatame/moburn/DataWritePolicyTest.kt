package com.uyatame.moburn

import com.uyatame.ucrt.burn.DataBurner
import com.uyatame.ucrt.burn.DataDiscState
import com.uyatame.ucrt.burn.DataFilesystem
import org.junit.Assert.assertEquals
import org.junit.Test

class DataWritePolicyTest {
    private fun state(status: Int, hasIso: Boolean = false, overwrite: Boolean = false) = DataDiscState(
        driveName = "test",
        profile = DataBurner.DVD_R,
        profileName = "DVD-R",
        status = status,
        lastSessionState = if (status == 2) 3 else 0,
        erasable = false,
        isDvd = true,
        capacitySectors = 2_298_496,
        oldSessionStart = if (status == 0) 0 else 100,
        lastLeadOut = 2_298_496,
        nextSessionStart = if (status == 0) 0 else 100,
        nwa = -1,
        lastTrack = if (status == 0) 0 else 1,
        sessions = if (status == 0) 0 else 1,
        lastSessionFirstTrack = if (status == 0) 0 else 1,
        freeBlocks = -1,
        supported = true,
        readable = status in 1..2,
        usedSectors = 0,
        overwrite = overwrite,
        canErase = false,
        filesystem = if (hasIso) "ISO9660" else "",
    )

    @Test
    fun blankDiscUsesIsoForNormalFiles() {
        assertEquals(DataFilesystem.ISO9660, DataWritePolicy.choose(state(0), 1_000))
        assertEquals(DataFilesystem.ISO9660, DataWritePolicy.choose(state(0), DataWritePolicy.ISO_FILE_LIMIT))
    }

    @Test
    fun blankDiscUsesUdfForFilesBeyondIsoLimit() {
        assertEquals(
            DataFilesystem.UDF_1_02,
            DataWritePolicy.choose(state(0), DataWritePolicy.ISO_FILE_LIMIT + 1),
        )
    }

    @Test
    fun erasedOverwriteDiscCanStillUseUdfForLargeFiles() {
        val erased = state(2, overwrite = true)
        assertEquals(DataFilesystem.ISO9660, DataWritePolicy.choose(erased, 1_000))
        assertEquals(
            DataFilesystem.UDF_1_02,
            DataWritePolicy.choose(erased, DataWritePolicy.ISO_FILE_LIMIT + 1),
        )
    }

    @Test
    fun existingIsoNeverSwitchesToUdf() {
        val existing = state(2, hasIso = true)
        assertEquals(DataFilesystem.ISO9660, DataWritePolicy.choose(existing, DataWritePolicy.ISO_FILE_LIMIT + 1))
    }

    @Test
    fun existingDiscStaysIsoForAppend() {
        assertEquals(DataFilesystem.ISO9660, DataWritePolicy.choose(state(1), 1_000))
        assertEquals(DataFilesystem.ISO9660, DataWritePolicy.choose(state(2), 1_000))
    }
}
