package com.uyatame.ucrt.burn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 介质 profile × status × 是否有 ISO 卷 × 文件系统的写入规则矩阵 */
class DataBurnRulesTest {
    private val writeOnce = listOf(
        DataBurner.CD_R,
        DataBurner.DVD_R,
        DataBurner.DVD_R_SEQ,
        DataBurner.DVD_PLUS_R,
        DataBurner.DVD_PLUS_R_DL,
        DataBurner.BD_R,
        DataBurner.BD_R_2,
    )
    private val sequentialRw = listOf(DataBurner.CD_RW, DataBurner.DVD_RW_SEQ)
    private val overwrite = listOf(
        DataBurner.DVD_RW_RESTRICTED,
        DataBurner.DVD_PLUS_RW,
        DataBurner.DVD_RAM,
        DataBurner.BD_RE,
    )

    private fun state(
        profile: Int,
        status: Int,
        hasIso: Boolean,
        overwrite: Boolean,
        udfOnly: Boolean = false,
        hfsOnly: Boolean = false,
        supported: Boolean = true,
        appendable: Boolean = status == 1,
    ) = DataDiscState(
        driveName = "test",
        profile = profile,
        profileName = "test",
        status = status,
        lastSessionState = if (status == 2) 3 else 0,
        erasable = overwrite || profile == DataBurner.CD_RW || profile == DataBurner.DVD_RW_SEQ,
        isDvd = profile != DataBurner.CD_R,
        capacitySectors = 2_298_496,
        oldSessionStart = 0,
        lastLeadOut = 2_298_496,
        nextSessionStart = if (status == 0) 0 else 100,
        nwa = -1,
        lastTrack = if (status == 0) 0 else 1,
        sessions = if (status == 0) 0 else 1,
        lastSessionFirstTrack = if (status == 0) 0 else 1,
        freeBlocks = -1,
        supported = supported,
        readable = hasIso && status in 1..2,
        usedSectors = 0,
        overwrite = overwrite,
        canErase = true,
        udfOnly = udfOnly,
        hfsOnly = hfsOnly,
        filesystem = when {
            udfOnly -> "UDF 2.01"
            hfsOnly -> "HFS+"
            hasIso -> "ISO9660"
            else -> ""
        },
    )

    @Test
    fun allProfilesAndStatesHaveConsistentIsoAndRawRules() {
        for (profile in writeOnce + sequentialRw + overwrite) {
            for (status in 0..2) {
                for (hasIso in listOf(false, true)) {
                    val isOverwrite = profile in overwrite
                    val s = state(profile, status, hasIso, isOverwrite)
                    val blank = status == 0 || (isOverwrite && !hasIso)
                    val writable = if (isOverwrite) status in 0..2 else status in 0..1
                    val canIso = writable && (blank || hasIso)
                    val canRaw = writable && blank

                    assertEquals(
                        "canBurnIso profile=$profile status=$status hasIso=$hasIso",
                        canIso,
                        DataBurnRules.canBurnIso(s),
                    )
                    assertEquals(
                        "canWriteRaw profile=$profile status=$status hasIso=$hasIso",
                        canRaw,
                        DataBurnRules.canWriteRawImage(s),
                    )
                    if (canIso) {
                        assertNull(
                            "append check profile=$profile status=$status hasIso=$hasIso",
                            DataBurnRules.checkAppendStart(s, if (hasIso) 100 else 0),
                        )
                    } else {
                        assertFalse(DataBurnRules.canAppendIso(s) && hasIso)
                    }
                }
            }
        }
    }

    @Test
    fun hybridUdfBridgeIsReadOnlyInIsoWriter() {
        // Kylin burner 对 >2GB 文件生成 ISO+UDF bridge；ISO 侧会被
        // -allow-limited-size 截断，不能只用 ISO 追加。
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
        assertFalse(DataBurnRules.canBurnIso(hybrid))
        assertFalse(DataBurnRules.canAppendIso(hybrid))
        assertFalse(DataBurnRules.canWriteRawImage(hybrid))
    }

    @Test
    fun readOnlyDiscsNeverPassRules() {
        for (s in listOf(
            state(DataBurner.DVD_R, 0, hasIso = false, overwrite = false, udfOnly = true),
            state(DataBurner.DVD_R, 0, hasIso = false, overwrite = false, hfsOnly = true),
            state(DataBurner.DVD_R, 0, hasIso = false, overwrite = false, supported = false),
        )) {
            assertFalse(DataBurnRules.canBurnIso(s))
            assertFalse(DataBurnRules.canWriteRawImage(s))
        }
    }

    @Test
    fun existingIsoOnlyAllowsAppendAfterOldSession() {
        val s = state(DataBurner.DVD_R, 1, hasIso = true, overwrite = false)
        assertNull(DataBurnRules.checkAppendStart(s, 200))
        assertEquals(
            "invalid append start: next=0 old=0",
            DataBurnRules.checkAppendStart(s, 0),
        )
    }

    @Test
    fun erasedOverwriteDiscStartsAtZero() {
        val s = state(DataBurner.DVD_RW_RESTRICTED, 2, hasIso = false, overwrite = true)
        assertTrue(DataBurnRules.canBurnIso(s))
        assertTrue(DataBurnRules.canWriteRawImage(s))
        assertNull(DataBurnRules.checkAppendStart(s, 0))
    }
}
