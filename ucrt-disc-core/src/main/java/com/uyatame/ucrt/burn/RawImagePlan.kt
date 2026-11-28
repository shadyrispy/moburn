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

        // 包大小与 DataBurner.burn 的 ISO 路径保持一致：
        // BD 为 32 块（64 KiB），DVD±RW/+R 为 16 块（32 KiB）。
        val packet = when {
            state.profile == DataBurner.BD_R ||
                state.profile == DataBurner.BD_R_2 ||
                state.profile == DataBurner.BD_RE -> 32
            state.overwrite ||
                state.profile == DataBurner.DVD_R ||
                state.profile == DataBurner.DVD_R_SEQ ||
                state.profile == DataBurner.DVD_RW_SEQ ||
                state.profile == DataBurner.DVD_PLUS_R ||
                state.profile == DataBurner.DVD_PLUS_R_DL -> 16
            else -> 1
        }
        val paddedLong = ((sectorsLong + packet - 1) / packet) * packet
        if (paddedLong > Int.MAX_VALUE) throw IOException("image is too large: $paddedLong sectors")
        val padded = paddedLong.toInt()
        if (padded > state.capacitySectors) {
            throw IOException("not enough capacity: need $padded sectors, disc has ${state.capacitySectors} sectors")
        }
        // 写一次介质还需要给 lead-out 留空间；可覆写介质不追加会话，不需要。
        val leadOutMargin = if (state.isDvd) 2048L else 7000L
        if (!state.overwrite && paddedLong + leadOutMargin > state.capacitySectors) {
            throw IOException(
                "not enough capacity for lead-out: need ${paddedLong + leadOutMargin} sectors, " +
                    "disc has ${state.capacitySectors} sectors",
            )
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