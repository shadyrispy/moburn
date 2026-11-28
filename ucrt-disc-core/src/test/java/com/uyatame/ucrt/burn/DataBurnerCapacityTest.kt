package com.uyatame.ucrt.burn

import org.junit.Assert.assertEquals
import org.junit.Test

/** 空盤の READ CAPACITY が 1 を返すドライブでも 2KB と表示しない */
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
}
