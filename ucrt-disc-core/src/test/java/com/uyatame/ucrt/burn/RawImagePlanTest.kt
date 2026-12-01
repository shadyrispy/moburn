package com.uyatame.ucrt.burn

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** 写入现成镜像前的布局校验 */
class RawImagePlanTest {
    private fun state(
        profile: Int,
        status: Int = 0,
        capacity: Long = 2_298_496,
        supported: Boolean = true,
        overwrite: Boolean = false,
        isDvd: Boolean = true,
    ) = DataDiscState(
        driveName = "test",
        profile = profile,
        profileName = "test",
        status = status,
        lastSessionState = if (status == 2) 3 else 0,
        erasable = true,
        isDvd = isDvd,
        capacitySectors = capacity,
        oldSessionStart = 0,
        lastLeadOut = capacity,
        nextSessionStart = 0,
        nwa = -1,
        lastTrack = 0,
        sessions = if (status == 0) 0 else 1,
        lastSessionFirstTrack = if (status == 0) 0 else 1,
        freeBlocks = -1,
        supported = supported,
        readable = status in 1..2,
        usedSectors = 0,
        overwrite = overwrite,
        canErase = true,
    )

    private fun expectIo(block: () -> Unit) {
        try {
            block()
            fail("应当抛出 IOException")
        } catch (_: IOException) {
            // expected
        }
    }

    private val image = 1_103_872L // 539 个扇区

    @Test
    fun cdRUsesOneSectorPackets() {
        val plan = RawImagePlanner.plan(image, state(DataBurner.CD_R, isDvd = false, capacity = 360_000))
        assertEquals(539, plan.sectors)
        assertEquals(539, plan.paddedSectors)
        assertEquals(1, plan.packetSectors)
    }

    @Test
    fun writeOnceImageReservesLeadOut() {
        expectIo {
            RawImagePlanner.plan(
                1000L * 2048,
                state(DataBurner.DVD_R, capacity = 1000),
            )
        }
    }

    @Test
    fun erasedOverwriteMediaWithNoIsoIsWritable() {
        val plan = RawImagePlanner.plan(
            image,
            state(DataBurner.DVD_RW_RESTRICTED, status = 2, overwrite = true),
        )
        assertEquals(544, plan.paddedSectors)
        assertEquals(16, plan.packetSectors)
    }

    @Test
    fun dvdRUses32KiBPacketInIncrementalMode() {
        val plan = RawImagePlanner.plan(image, state(DataBurner.DVD_R))
        assertEquals(544, plan.paddedSectors)
        assertEquals(16, plan.packetSectors)
    }

    @Test
    fun bdMediaUses64KiBPacket() {
        val plan = RawImagePlanner.plan(image, state(DataBurner.BD_RE, capacity = 12_219_392, overwrite = true))
        assertEquals(539, plan.sectors)
        assertEquals(544, plan.paddedSectors)
        assertEquals(32, plan.packetSectors)
    }

    @Test
    fun dvdPlusRUses32KiBPacket() {
        val plan = RawImagePlanner.plan(image, state(DataBurner.DVD_PLUS_R, capacity = 2_298_496))
        assertEquals(544, plan.paddedSectors)
        assertEquals(16, plan.packetSectors)
    }

    @Test
    fun dvdRwSequentialPadsTo32KiBPacket() {
        val plan = RawImagePlanner.plan(image, state(DataBurner.DVD_RW_SEQ))
        assertEquals(539, plan.sectors)
        assertEquals(544, plan.paddedSectors)
        assertEquals(16, plan.packetSectors)
    }

    @Test
    fun overwriteMediaAlsoUses32KiBPacket() {
        val plan = RawImagePlanner.plan(image, state(DataBurner.DVD_PLUS_RW, overwrite = true))
        assertEquals(544, plan.paddedSectors)
        assertEquals(16, plan.packetSectors)
    }

    @Test
    fun nonEmptyDiscIsRejected() {
        expectIo {
            RawImagePlanner.plan(image, state(DataBurner.DVD_RW_SEQ, status = 1))
        }
    }

    @Test
    fun tooSmallDiscIsRejected() {
        expectIo {
            RawImagePlanner.plan(image, state(DataBurner.DVD_RW_SEQ, capacity = 500))
        }
    }

    @Test
    fun nonSectorMultipleIsRejected() {
        expectIo {
            RawImagePlanner.plan(1_103_871L, state(DataBurner.DVD_RW_SEQ))
        }
    }

    @Test
    fun unsupportedProfileIsRejected() {
        expectIo {
            RawImagePlanner.plan(image, state(0x0012, supported = false))
        }
    }

    @Test
    fun sessionMustStartAtZero() {
        RawImagePlanner.requireSessionStartZero(0)
        expectIo { RawImagePlanner.requireSessionStartZero(560) }
    }
}