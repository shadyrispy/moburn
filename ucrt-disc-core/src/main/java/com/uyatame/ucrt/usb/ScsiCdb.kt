package com.uyatame.ucrt.usb

/**
 * 書き込み系で使う SCSI/MMC の CDB を作る。バイト位置の間違いは実機でしか分からないので、
 * ここに切り出して単体テストで固定する。
 */
object ScsiCdb {
    private fun cdb(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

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

    /** READ TRACK INFORMATION。track = 0xFF は不可視トラック(次に書ける位置) */
    fun readTrackInfo(track: Int): ByteArray =
        cdb(0x52, 0x01, 0, 0, 0, track, 0, 0, 36, 0)

    /** RESERVE TRACK。size は 2048 バイトのブロック数 */
    fun reserveTrack(size: Long): ByteArray = cdb(
        0x53, 0, 0, 0, 0,
        ((size shr 24) and 0xFF).toInt(), ((size shr 16) and 0xFF).toInt(),
        ((size shr 8) and 0xFF).toInt(), (size and 0xFF).toInt(), 0,
    )

    /** READ TOC/PMA/ATIP。format 0 = TOC、1 = マルチセッション情報 */
    fun readToc(format: Int, startTrack: Int, allocation: Int, msf: Boolean = false): ByteArray = cdb(
        0x43, if (msf) 0x02 else 0, format, 0, 0, 0, startTrack,
        (allocation shr 8) and 0xFF, allocation and 0xFF, 0,
    )

    /** READ DISC STRUCTURE。format 0 = 物理フォーマット情報 */
    fun readDiscStructure(format: Int, mediaType: Int, layer: Int, length: Int): ByteArray = cdb(
        0xAD, mediaType, layer, 0, 0, 0, format,
        (length shr 8) and 0xFF, length and 0xFF, 0,
    )

    fun preventMediumRemoval(prevent: Boolean): ByteArray =
        cdb(0x1E, 0, 0, 0, if (prevent) 1 else 0, 0)

    /** CLOSE TRACK/SESSION。func 1 = track、2 = session。immed=false なら完了まで待つ */
    fun closeTrackSession(func: Int, track: Int = 0, immed: Boolean = true): ByteArray = cdb(
        0x5B, if (immed) 0x01 else 0x00, func and 0x07, 0, (track shr 8) and 0xFF, track and 0xFF, 0, 0, 0, 0,
    )

    fun setSpeed(speedKbps: Int): ByteArray {
        val s = if (speedKbps <= 0) 0xFFFF else speedKbps.coerceAtMost(0xFFFF)
        return cdb(0xBB, 0, (s shr 8) and 0xFF, s and 0xFF, 0xFF, 0xFF, 0, 0, 0, 0, 0, 0)
    }
}
/** DVD+RW Basic Format (Format Type 26h) の FORMAT UNIT パラメータリスト */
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
