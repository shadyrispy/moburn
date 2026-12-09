package com.uyatame.ucrt.usb

/**
 * 构造写入流程使用的 SCSI/MMC CDB。字节位置的错误只有实机才能发现，
 * 因此把构造逻辑集中到这里，用单元测试固定下来。
 */
object ScsiCdb {
    private fun cdb(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /**
     * FORMAT UNIT：DVD-RW Quick Grow Last Border（type 13h，IMMED）。
     * growisofs minus_rw_quickgrow 同款参数：CDB[1]=0x11（FoV|IMMED），
     * 参数列表 12 字节，format[8]=0x13<<2，format[11]=16（块大小 * 2k）。
     */
    fun formatUnitQuickGrow(): ByteArray = cdb(
        0x04, 0x11, 0, 0, 0, 0,
    ) + byteArrayOf(
        0, 2, 0, 8,
        0, 0, 0, 0, 0, 0, (0x13 shl 2).toByte(), 16,
    )

    /** READ FORMAT CAPACITIES（23h）。返回描述符列表与当前格式状态。 */
    fun readFormatCapacities(): ByteArray = cdb(
        0x23, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    )

    /** START STOP UNIT：Start=1、LoEj=0，不弹出托盘。 */
    fun startUnit(): ByteArray = cdb(0x1B, 0, 0, 0, 0x01, 0)

    fun write10(lba: Long, count: Int): ByteArray = cdb(
        0x2A, 0,
        ((lba shr 24) and 0xFF).toInt(), ((lba shr 16) and 0xFF).toInt(),
        ((lba shr 8) and 0xFF).toInt(), (lba and 0xFF).toInt(),
        0, (count shr 8) and 0xFF, count and 0xFF, 0,
    )

    fun write12(lba: Long, count: Long): ByteArray = cdb(
        0xAA, 0,
        ((lba shr 24) and 0xFF).toInt(), ((lba shr 16) and 0xFF).toInt(),
        ((lba shr 8) and 0xFF).toInt(), (lba and 0xFF).toInt(),
        ((count shr 24) and 0xFF).toInt(), ((count shr 16) and 0xFF).toInt(),
        ((count shr 8) and 0xFF).toInt(), (count and 0xFF).toInt(), 0, 0,
    )

    /**
     * GET EVENT STATUS NOTIFICATION，polled 模式，请求 Media 事件。
     * allocation 至少 8 字节；返回 Event Header + Media Event Descriptor。
     */
    fun getEventStatusNotification(allocation: Int = 8): ByteArray = cdb(
        0x4A, 0x01, 0, 0, 0x10, 0, 0,
        (allocation shr 8) and 0xFF, allocation and 0xFF, 0,
    )

    /** READ DISC INFORMATION。msf=true 时 byte1 的 MSF 位有效（CD 用） */
    fun readDiscInfo(msf: Boolean): ByteArray = cdb(
        0x51, if (msf) 0x02 else 0x00, 0, 0, 0, 0, 0, 0, 34, 0,
    )

    /** READ TRACK INFORMATION。track = 0xFF 表示不可见轨道（下一个可写位置） */
    fun readTrackInfo(track: Int): ByteArray =
        cdb(0x52, 0x01, 0, 0, 0, track, 0, 0, 36, 0)

    /** RESERVE TRACK。size 是 2048 字节的块数 */
    fun reserveTrack(size: Long): ByteArray = cdb(
        0x53, 0, 0, 0, 0,
        ((size shr 24) and 0xFF).toInt(), ((size shr 16) and 0xFF).toInt(),
        ((size shr 8) and 0xFF).toInt(), (size and 0xFF).toInt(), 0,
    )

    /** READ TOC/PMA/ATIP。format 0 = TOC，1 = 多会话信息 */
    fun readToc(format: Int, startTrack: Int, allocation: Int, msf: Boolean = false): ByteArray = cdb(
        0x43, if (msf) 0x02 else 0, format, 0, 0, 0, startTrack,
        (allocation shr 8) and 0xFF, allocation and 0xFF, 0,
    )

    /** READ DISC STRUCTURE。format 0 = 物理格式信息 */
    fun readDiscStructure(format: Int, mediaType: Int, layer: Int, length: Int): ByteArray = cdb(
        0xAD, mediaType, layer, 0, 0, 0, format,
        (length shr 8) and 0xFF, length and 0xFF, 0,
    )

    fun preventMediumRemoval(prevent: Boolean): ByteArray =
        cdb(0x1E, 0, 0, 0, if (prevent) 1 else 0, 0)

    /**
     * BLANK。minimal=true 是快速最小擦除（type 8 + IMMED=0x11）；
     * false 是完整擦除（type 0，不带 IMMED=0x00）。
     */
    fun blank(minimal: Boolean): ByteArray = cdb(
        0xA1, if (minimal) 0x11 else 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    )

    /** CLOSE TRACK/SESSION。func 1 = track，2 = session。immed=false 时等待完成 */
    fun closeTrackSession(func: Int, track: Int = 0, immed: Boolean = true): ByteArray = cdb(
        0x5B, if (immed) 0x01 else 0x00, func and 0x07, 0, (track shr 8) and 0xFF, track and 0xFF, 0, 0, 0, 0,
    )

    fun setSpeed(speedKbps: Int): ByteArray {
        val s = if (speedKbps <= 0) 0xFFFF else speedKbps.coerceAtMost(0xFFFF)
        return cdb(0xBB, 0, (s shr 8) and 0xFF, s and 0xFF, 0xFF, 0xFF, 0, 0, 0, 0, 0, 0)
    }

    /** SET STREAMING（B6h）：DVD/BD 的限速命令，28 字节性能描述符。 */
    fun setStreaming(writeKbps: Int, endLba: Long): ByteArray {
        val w = if (writeKbps <= 0) 0x1000_0000L else writeKbps.toLong()
        val d = ByteArray(28)
        putBe32(d, 8, endLba)
        putBe32(d, 12, 0x1000_0000L) // 读速率不限制
        putBe32(d, 16, 1000) // 1 秒基准
        putBe32(d, 20, w)
        putBe32(d, 24, 1000)
        return cdb(0xB6, 0, 0, 0, 0, 0, 0, 0, 0, 28, 0) + d
    }

    private fun putBe32(d: ByteArray, off: Int, v: Long) {
        d[off] = ((v shr 24) and 0xFF).toByte()
        d[off + 1] = ((v shr 16) and 0xFF).toByte()
        d[off + 2] = ((v shr 8) and 0xFF).toByte()
        d[off + 3] = (v and 0xFF).toByte()
    }
}
/** DVD+RW Basic Format（Format Type 26h）的 FORMAT UNIT 参数列表 */
fun dvdPlusRwFormatList(quick: Boolean): ByteArray {
    val data = ByteArray(16)
    // Format List Header: Format Descriptor Length = 8 (big-endian, bytes 4-7)
    data[7] = 8
    // Format Descriptor: type 0x26, type dependent parameter (Quick Start = bit 1)
    data[8] = 0x26
    data[10] = if (quick) 0x02 else 0x00
    // Number of Blocks = 0xFFFFFFFF
    data[12] = 0xFF.toByte()
    data[13] = 0xFF.toByte()
    data[14] = 0xFF.toByte()
    data[15] = 0xFF.toByte()
    return data
}
