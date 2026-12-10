package com.uyatame.ucrt.usb

import com.uyatame.ucrt.R
import com.uyatame.ucrt.S

/**
 * SCSI sense 的统一错误码与用户可读描述。
 *
 * 错误码格式 `SCSI-<key>-<asc>-<ascq>`（通信类为 `SCSI-<key>-<asc>`），
 * 描述按常见 ASC/ASCQ 组合给出可操作文案；未匹配的组合回退到
 * sense key 级别的通用描述。技术细节（key/asc/ascq 数值）保留在日志里。
 */
object ScsiErrorText {
    /** key 级别的通用描述。 */
    private fun keyText(key: Int): Int = when (key) {
        1 -> R.string.scsi_key_recovered
        2 -> R.string.scsi_key_not_ready
        3 -> R.string.scsi_key_medium_error
        4 -> R.string.scsi_key_hardware_error
        5 -> R.string.scsi_key_illegal_request
        6 -> R.string.scsi_key_unit_attention
        7 -> R.string.scsi_key_data_protect
        8 -> R.string.scsi_key_blank_check
        0x0B -> R.string.scsi_key_aborted_command
        0x0C -> R.string.scsi_key_write_error
        else -> R.string.scsi_key_unknown
    }

    /** 常见 ASC/ASCQ 的具体描述。返回 null 表示无特化文案。 */
    private fun ascText(key: Int, asc: Int, ascq: Int): Int? = when {
        // NOT READY
        key == 2 && asc == 0x04 && ascq == 0x01 -> R.string.scsi_asc_becoming_ready
        key == 2 && asc == 0x04 && ascq == 0x02 -> R.string.scsi_asc_becoming_ready
        key == 2 && asc == 0x04 && ascq == 0x03 -> R.string.scsi_asc_becoming_ready
        key == 2 && asc == 0x04 && ascq == 0x07 -> R.string.scsi_asc_operation_in_progress
        key == 2 && asc == 0x04 && ascq == 0x08 -> R.string.scsi_asc_long_write
        key == 2 && asc == 0x3A -> R.string.scsi_asc_no_media
        key == 2 && asc == 0x30 && ascq == 0x05 -> R.string.scsi_asc_cannot_format_medium
        key == 2 && asc == 0x30 -> R.string.scsi_asc_incompatible_medium
        // MEDIUM ERROR
        key == 3 && asc == 0x11 && ascq == 0x00 -> R.string.scsi_asc_unrecovered_read
        key == 3 && asc == 0x11 -> R.string.scsi_asc_unrecovered_read
        key == 3 && asc == 0x0C && ascq == 0x00 -> R.string.scsi_asc_write_error
        key == 3 && asc == 0x73 -> R.string.scsi_asc_power_calibration
        // HARDWARE ERROR
        key == 4 && asc == 0x08 -> R.string.scsi_asc_communication
        key == 4 && asc == 0x09 && ascq == 0x00 -> R.string.scsi_asc_tracking_servo
        key == 4 && asc == 0x09 && ascq == 0x01 -> R.string.scsi_asc_tracking_servo
        key == 4 && asc == 0x09 && ascq == 0x02 -> R.string.scsi_asc_focus_servo
        key == 4 && asc == 0x09 && ascq == 0x03 -> R.string.scsi_asc_spindle_servo
        // ILLEGAL REQUEST
        key == 5 && asc == 0x20 -> R.string.scsi_asc_invalid_opcode
        key == 5 && asc == 0x21 -> R.string.scsi_asc_lba_out_of_range
        key == 5 && asc == 0x24 -> R.string.scsi_asc_invalid_field
        key == 5 && asc == 0x26 -> R.string.scsi_asc_invalid_parameter
        key == 5 && asc == 0x27 -> R.string.scsi_asc_write_protected
        key == 5 && asc == 0x30 -> R.string.scsi_asc_incompatible_medium
        key == 5 && asc == 0x64 && ascq == 0x00 -> R.string.scsi_asc_illegal_mode
        // UNIT ATTENTION
        key == 6 && asc == 0x28 -> R.string.scsi_asc_media_changed
        key == 6 && asc == 0x29 -> R.string.scsi_asc_power_on_reset
        // DATA PROTECT
        key == 7 -> R.string.scsi_asc_write_protected
        // ABORTED / VOLUME
        key == 0x0B -> R.string.scsi_asc_aborted
        else -> null
    }

    /** 错误码（稳定、可上报），如 `SCSI-2-04-08`。 */
    fun code(e: ScsiException): String = if (e.ascq > 0) {
        "SCSI-${e.senseKey}-${"%02X".format(e.asc)}-${"%02X".format(e.ascq)}"
    } else {
        "SCSI-${e.senseKey}-${"%02X".format(e.asc)}"
    }

    /** 用户的可读描述。 */
    fun describe(e: ScsiException): String = S(resolveId(e))

    /** 测试用的资源 ID 解析（不依赖 Android Context）。 */
    fun resolveId(e: ScsiException): Int =
        ascText(e.senseKey, e.asc, e.ascq) ?: keyText(e.senseKey)
}
