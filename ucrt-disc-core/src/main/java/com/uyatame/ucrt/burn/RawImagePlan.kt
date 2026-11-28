package com.uyatame.ucrt.burn

import java.io.IOException

/** 将现成镜像以单个会话写入时的布局 */
internal data class RawImagePlan(
    /** 实际数据的扇区数 */
    val sectors: Int,
    /** 以 0 填充至数据包边界的扇区数 */
    val paddedSectors: Int,
    /** 单次 WRITE 写入的扇区数 */
    val packetSectors: Int,
)

internal object RawImagePlanner {
    private const val SECTOR = 2048

    fun plan(imageLength: Long, state: DataDiscState): RawImagePlan {
        if (imageLength <= 0) throw IOException("image is empty")
        if (imageLength % SECTOR != 0L) {
            throw IOException("image must be a multiple of 2048 bytes: $imageLength bytes")
        }
        val sectorsLong = imageLength / SECTOR
        if (sectorsLong > Int.MAX_VALUE) throw IOException("image is too large: $sectorsLong sectors")
        val sectors = sectorsLong.toInt()

        if (!state.supported) {
            throw IOException("writing to this media is not supported: ${state.profileName}")
        }
        if (!state.writable || state.status != 0 || state.appendable) {
            throw IOException("can only write to a blank disc just after erase (status=${state.status})")
        }
        if (state.udfOnly || state.hfsOnly) throw IOException("disc is read-only")

        // DVD-RW 按 32 KiB 数据包为单位写入。末尾以 0 填充对齐数据包边界。
        val packet = if (state.overwrite || state.profile == DataBurner.DVD_RW_SEQ) 16 else 1
        val paddedLong = ((sectorsLong + packet - 1) / packet) * packet
        if (paddedLong > Int.MAX_VALUE) throw IOException("image is too large: $paddedLong sectors")
        val padded = paddedLong.toInt()
        if (padded > state.capacitySectors) {
            throw IOException("not enough capacity: need $padded sectors, disc has ${state.capacitySectors} sectors")
        }
        return RawImagePlan(sectors, padded, packet)
    }

    /**
     * UDF/ISO 的 VRS 以 LBA 0 为基准，因此写到会话起始不为 0 的盘上会无法读取。
     * 在此校验预约后驱动器返回的起始位置。
     */
    fun requireSessionStartZero(start: Long) {
        if (start != 0L) {
            throw IOException(
                "UDF image must be written from LBA 0 (actual start: $start). " +
                    "Use a new disc",
            )
        }
    }
}