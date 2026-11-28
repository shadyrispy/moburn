package com.uyatame.ucrt.usb

/** FORMAT UNIT 的 12 字节 Format List。与 libburn 的 MMC_FORMAT_UNIT 相同的布局。 */
internal object ScsiFormat {
    fun bdRe(blocks: Long): ByteArray = list(
        blocks = blocks,
        formatByte = 0xC0, // Format Type 30h, subtype 0 (Quick Reformat)
        tdp2 = 0x10,
        tdp3 = 0x00,
    )

    fun dvdRam(blocks: Long): ByteArray = list(
        blocks = blocks,
        formatByte = 0x00, // Format Type 00h (Full Format)
        tdp2 = 0x08,
        tdp3 = 0x00,
    )

    private fun list(blocks: Long, formatByte: Int, tdp2: Int, tdp3: Int): ByteArray {
        require(blocks in 0..0xFFFF_FFFFL)
        val d = ByteArray(12)
        d[1] = 0x02 // Immed
        d[3] = 8    // format descriptor length
        d[4] = ((blocks shr 24) and 0xFF).toByte()
        d[5] = ((blocks shr 16) and 0xFF).toByte()
        d[6] = ((blocks shr 8) and 0xFF).toByte()
        d[7] = (blocks and 0xFF).toByte()
        d[8] = formatByte.toByte()
        d[9] = 0
        d[10] = tdp2.toByte()
        d[11] = tdp3.toByte()
        return d
    }
}