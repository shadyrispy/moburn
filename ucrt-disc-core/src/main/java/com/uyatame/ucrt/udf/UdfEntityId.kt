package com.uyatame.ucrt.udf

import java.io.IOException

/**
 * ECMA-167 的 Entity Identifier（32 字节）。
 * Flags 1 + Identifier 23 ASCII + Suffix 8。
 */
data class UdfEntityId(
    val flags: Int = 0,
    val identifier: String,
    val suffix: ByteArray = ByteArray(8),
) {
    init {
        require(flags in 0..0xFF) { "entity flags out of range: $flags" }
        require(identifier.length <= 23) { "entity identifier too long: ${identifier.length}" }
        require(identifier.all { it.code in 0x20..0x7E }) { "entity identifier must be ASCII" }
        require(suffix.size == 8) { "entity suffix must be 8 bytes" }
    }

    fun toBytes(): ByteArray {
        val out = ByteArray(32)
        out[0] = flags.toByte()
        identifier.forEachIndexed { i, c -> out[1 + i] = c.code.toByte() }
        suffix.copyInto(out, 24)
        return out
    }

    companion object {
        const val ID_OSTA_UDF_COMPLIANT = "*OSTA UDF Compliant"

        /**
         * UDF 的域标识符。suffix 开头 2 字节是 UDF Revision，
         * 1.02 为 (minor=0x02, major=0x01)、1.50 为 (0x50, 0x01)、2.01 为 (0x01, 0x02)。
         */
        fun ostaUdfCompliant(minor: Int, major: Int): UdfEntityId {
            require(minor in 0..0xFF && major in 0..0xFF)
            val suffix = ByteArray(8)
            suffix[0] = minor.toByte()
            suffix[1] = major.toByte()
            return UdfEntityId(identifier = ID_OSTA_UDF_COMPLIANT, suffix = suffix)
        }

        fun parse(data: ByteArray, off: Int = 0): UdfEntityId {
            if (off < 0 || off + 32 > data.size) throw IOException("Entity Identifier is too short")
            var end = off + 1
            while (end < off + 24 && data[end].toInt() != 0) end++
            val id = String(data, off + 1, end - (off + 1), Charsets.US_ASCII)
            return UdfEntityId(
                flags = data[off].toInt() and 0xFF,
                identifier = id,
                suffix = data.copyOfRange(off + 24, off + 32),
            )
        }
    }
}