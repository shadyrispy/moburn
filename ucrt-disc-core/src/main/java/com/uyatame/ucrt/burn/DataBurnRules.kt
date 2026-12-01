package com.uyatame.ucrt.burn

/**
 * 介质状态与可写路径的统一判定。
 *
 * 擦除后的可覆写盘可能仍报告 status=2/appendable，但盘上没有 ISO9660 卷；
 * 这种情况必须按空白盘从 LBA 0 写入。所有“已有会话/空白盘”的判断集中在这里，
 * 避免分散在 probe、burn、raw image 和 App 中产生不一致。
 */
internal object DataBurnRules {
    /** 可以从 LBA 0 作为新盘写入。 */
    fun isBlankForWrite(state: DataDiscState): Boolean =
        state.status == 0 || (state.overwrite && !state.hasIso)

    /** 可在既有 ISO 会话后追加（不增加会话的覆写盘使用 overwrite 路径）。 */
    fun canAppendIso(state: DataDiscState): Boolean =
        !state.overwrite && state.appendable && state.hasIso && !state.hasUdf

    /** 可覆写盘上已有 ISO，原地增长/重写。 */
    fun canOverwriteIso(state: DataDiscState): Boolean =
        state.overwrite && state.hasIso && !state.hasUdf

    /** 可以使用 ISO9660 写入器。 */
    fun canBurnIso(state: DataDiscState): Boolean = state.canBurnIso

    /** 可以把预生成的 UDF/ISO 镜像作为单会话 raw 镜像写入。 */
    fun canWriteRawImage(state: DataDiscState): Boolean = state.canWriteRawImage

    /**
     * 已有 ISO 的追加位置必须严格在旧会话之后；空白盘从 0 开始不受此限制。
     * 返回 null 表示合法，否则返回错误说明。
     */
    fun checkAppendStart(state: DataDiscState, sessionStart: Long): String? {
        if (canAppendIso(state) && sessionStart <= state.oldSessionStart) {
            return "invalid append start: next=$sessionStart old=${state.oldSessionStart}"
        }
        if (canOverwriteIso(state) && sessionStart <= 0) {
            return "cannot determine append position (failed to read ISO volume size)"
        }
        return null
    }
}
