package com.uyatame.ucrt.udf

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** ECMA-167 的 Descriptor Tag。位于 UDF 所有描述符的开头 16 字节。 */
data class UdfTagHeader(
    val id: Int,
    val version: Int,
    val checksum: Int,
    val serial: Int,
    val crc: Int,
    val crcLength: Int,
    val location: Long,
)

object UdfTag {
    const val SIZE = 16

    /** UDF 1.02 的描述符版本 */
    const val VERSION_1_02 = 2

    /** UDF 2.00 及更高版本的描述符版本 */
    const val VERSION_2_00 = 3

    private const val CRC16_POLY = 0x1021

    /**
     * 构造描述符。payload 排在 16 字节 tag 之后。
     * TagChecksum 与 DescriptorCRC 在此处计算。
     */
    fun wrap(
        id: Int,
        version: Int,
        serial: Int,
        location: Long,
        payload: ByteArray,
    ): ByteArray {
        require(id in 0..0xFFFF) { "tag id out of range: $id" }
        require(version in 0..0xFFFF) { "tag version out of range: $version" }
        require(serial in 0..0xFFFF) { "tag serial out of range: $serial" }
        require(location in 0..0xFFFF_FFFFL) { "tag location out of range: $location" }
        if (payload.size > 0xFFFF) throw IOException("descriptor too large: ${payload.size} bytes")

        val out = ByteArray(SIZE + payload.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(id.toShort())
        bb.putShort(version.toShort())
        bb.put(0) // checksum placeholder
        bb.put(0)
        bb.putShort(serial.toShort())
        bb.putShort(crc16(payload).toShort())
        bb.putShort(payload.size.toShort())
        bb.putInt(location.toInt())
        payload.copyInto(out, SIZE)
        out[4] = checksum(out).toByte()
        return out
    }

    fun id(data: ByteArray, off: Int = 0): Int = u16(data, off)

    fun parse(data: ByteArray, off: Int = 0): UdfTagHeader {
        if (off < 0 || off + SIZE > data.size) throw IOException("Descriptor Tag is too short")
        return UdfTagHeader(
            id = u16(data, off),
            version = u16(data, off + 2),
            checksum = data[off + 4].toInt() and 0xFF,
            serial = u16(data, off + 6),
            crc = u16(data, off + 8),
            crcLength = u16(data, off + 10),
            location = u32(data, off + 12),
        )
    }

    /** tag 16 字节中除 byte 4 之外的字节之和的低 8 位 */
    fun checksum(data: ByteArray, off: Int = 0): Int {
        if (off < 0 || off + SIZE > data.size) throw IOException("Descriptor Tag is too short")
        var sum = 0
        for (i in 0 until SIZE) {
            if (i != 4) sum += data[off + i].toInt() and 0xFF
        }
        return sum and 0xFF
    }

    fun isChecksumValid(data: ByteArray, off: Int = 0): Boolean =
        parse(data, off).checksum == checksum(data, off)

    /** ECMA-167 的 CRC-16（poly 0x1021、init 0、无反转） */
    fun crc16(data: ByteArray, off: Int = 0, length: Int = data.size - off): Int {
        require(off >= 0 && length >= 0 && off + length <= data.size)
        var crc = 0
        for (i in off until off + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) {
                    ((crc shl 1) xor CRC16_POLY) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc
    }

    fun isCrcValid(data: ByteArray, off: Int = 0): Boolean {
        val h = parse(data, off)
        if (off + SIZE + h.crcLength > data.size) return false
        return h.crc == crc16(data, off + SIZE, h.crcLength)
    }

    private fun u16(d: ByteArray, off: Int): Int =
        (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(d: ByteArray, off: Int): Long =
        (d[off].toLong() and 0xFF) or
            ((d[off + 1].toLong() and 0xFF) shl 8) or
            ((d[off + 2].toLong() and 0xFF) shl 16) or
            ((d[off + 3].toLong() and 0xFF) shl 24)
}