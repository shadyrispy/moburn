package com.uyatame.moburn

import com.uyatame.ucrt.burn.DataDiscState
import com.uyatame.ucrt.burn.DataFilesystem

/**
 * 写入格式的自动策略。用户不需要选择文件系统。
 *
 * 普通内容用 ISO9660 + Joliet + Rock Ridge；只有 ISO 无法容纳的大文件
 * 才自动使用 UDF 1.02。已有内容的盘继续按 ISO 追加。
 */
internal object DataWritePolicy {
    const val ISO_FILE_LIMIT: Long = 0xFFFF_FFFFL

    fun choose(state: DataDiscState?, maxFileSize: Long): DataFilesystem =
        if (state != null && state.hasIso) {
            // 已有 ISO 盘只走 ISO 追加/覆写，不能用 UDF raw 镜像覆盖它。
            DataFilesystem.ISO9660
        } else if (maxFileSize > ISO_FILE_LIMIT) {
            DataFilesystem.UDF_1_02
        } else {
            DataFilesystem.ISO9660
        }

    fun fileLimit(format: DataFilesystem): Long =
        if (format == DataFilesystem.ISO9660) ISO_FILE_LIMIT else Long.MAX_VALUE
}