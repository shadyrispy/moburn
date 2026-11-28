package com.uyatame.ucrt.udf

import java.io.IOException

/**
 * OSTA Compressed Unicode 的 d-string。
 * UDF 的名称/标识符由开头的 1 字节压缩 ID 和其后的字符串表示。
 */
object UdfDString {
    const val COMPRESSION_8 = 8
    const val COMPRESSION_16 = 16

    /** 超过 255 字节的 d-string 无法放入 UDF 的单个字段 */
    const val MAX_BYTES = 255

    fun encode(text: String): ByteArray {
        val canUse8 = text.all { it.code <= 0xFF }
        return encode(text, if (canUse8) COMPRESSION_8 else COMPRESSION_16)
    }

    fun encode(text: String, compression: Int): ByteArray {
        require(compression == COMPRESSION_8 || compression == COMPRESSION_16) {
            "unsupported compression id: $compression"
        }
        if (compression == COMPRESSION_8 && text.any { it.code > 0xFF }) {
            throw IOException("characters not representable in 8-bit compression: $text")
        }
        val bodySize = if (compression == COMPRESSION_8) text.length else text.length * 2
        val total = 1 + bodySize
        if (total > MAX_BYTES) throw IOException("d-string too long: $total bytes")
        val out = ByteArray(total)
        out[0] = compression.toByte()
        var p = 1
        for (ch in text) {
            if (compression == COMPRESSION_8) {
                out[p++] = ch.code.toByte()
            } else {
                out[p++] = ((ch.code shr 8) and 0xFF).toByte()
                out[p++] = (ch.code and 0xFF).toByte()
            }
        }
        return out
    }

    /** 将 d-string 写入定长字段，剩余部分用 0 填充 */
    fun encodePadded(text: String, fieldLength: Int): ByteArray {
        val encoded = encode(text)
        if (encoded.size > fieldLength) {
            throw IOException("d-string exceeds fixed length: ${encoded.size} > $fieldLength")
        }
        return encoded.copyOf(fieldLength)
    }

    /**
     * 从 off 开始读取 length 字节的 d-string。开头的压缩 ID 为 0 时返回空字符串。
     */
    fun decode(data: ByteArray, off: Int = 0, length: Int = data.size - off): String {
        if (off < 0 || length < 0 || off + length > data.size) throw IOException("d-string range is invalid")
        if (length == 0 || data[off].toInt() == 0) return ""
        val compression = data[off].toInt() and 0xFF
        val sb = StringBuilder()
        when (compression) {
            COMPRESSION_8 -> {
                for (i in off + 1 until off + length) {
                    sb.append((data[i].toInt() and 0xFF).toChar())
                }
            }
            COMPRESSION_16 -> {
                var i = off + 1
                while (i + 1 < off + length) {
                    val code = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
                    sb.append(code.toChar())
                    i += 2
                }
            }
            else -> throw IOException("unsupported d-string compression id: $compression")
        }
        return sb.toString().trimEnd('\u0000')
    }
}