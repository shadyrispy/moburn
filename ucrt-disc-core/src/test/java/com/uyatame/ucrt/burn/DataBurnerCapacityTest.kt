package com.uyatame.ucrt.burn

import org.junit.Assert.assertEquals
import org.junit.Test

/** 空盘返回 READ CAPACITY 为 1 的光驱也不应显示成 2KB */
class DataBurnerCapacityTest {
    @Test
    fun cdUsesLeadOutThenReadCapacityThenDefault() {
        assertEquals(333_000L, DataBurner.chooseCapacity(false, 333_000, 1))
        assertEquals(350_000L, DataBurner.chooseCapacity(false, 0, 350_000))
        assertEquals(360_000L, DataBurner.chooseCapacity(false, 0, 1))
    }

    @Test
    fun dvdUsesLeadOutThenReadCapacityThenDefault() {
        assertEquals(2_298_496L, DataBurner.chooseCapacity(true, 2_298_496, 1))
        assertEquals(2_298_496L, DataBurner.chooseCapacity(true, 0, 1))
    }

    @Test
    fun dualLayerRamAndBdHaveTheirOwnDefaults() {
        assertEquals(4_173_824L, DataBurner.chooseCapacity(true, 0, 1, DataBurner.DVD_PLUS_R_DL))
        assertEquals(2_295_104L, DataBurner.chooseCapacity(true, 0, 1, DataBurner.DVD_RAM))
        assertEquals(12_219_392L, DataBurner.chooseCapacity(false, 0, 1, DataBurner.BD_R))
        assertEquals(12_219_392L, DataBurner.chooseCapacity(false, 0, 1, DataBurner.BD_RE))
        assertEquals(24_438_784L, DataBurner.chooseCapacity(false, 0, 1, DataBurner.BD_R_2))
    }
}
