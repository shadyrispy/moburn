package com.uyatame.ucrt.udf

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone

/** ECMA-167 的 12 字节时间戳。UDF 的各描述符都会使用。 */
data class UdfTimestamp(
    val year: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val second: Int,
    val centiseconds: Int = 0,
    val hundredsOfMicroseconds: Int = 0,
    val microseconds: Int = 0,
    /** 本地时间相对 UTC 的分钟偏移。JST 为 +540。 */
    val timezoneMinutes: Int = 0,
    /** 1 = 本地时间、2 = UTC（ECMA-167 的 Type） */
    val type: Int = 1,
) {
    companion object {
        fun fromEpochSeconds(epochSeconds: Long, timezoneMinutes: Int = 0): UdfTimestamp {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.timeInMillis = epochSeconds * 1000L + timezoneMinutes * 60_000L
            return UdfTimestamp(
                year = cal.get(Calendar.YEAR),
                month = cal.get(Calendar.MONTH) + 1,
                day = cal.get(Calendar.DAY_OF_MONTH),
                hour = cal.get(Calendar.HOUR_OF_DAY),
                minute = cal.get(Calendar.MINUTE),
                second = cal.get(Calendar.SECOND),
                timezoneMinutes = timezoneMinutes,
            )
        }

        fun now(timezoneMinutes: Int = 0): UdfTimestamp =
            fromEpochSeconds(System.currentTimeMillis() / 1000L, timezoneMinutes)

        fun parse(data: ByteArray, off: Int = 0): UdfTimestamp {
            if (off < 0 || off + 12 > data.size) throw IOException("timestamp is too short")
            val typeAndZone = u16(data, off)
            val type = (typeAndZone shr 12) and 0x0F
            val rawZone = typeAndZone and 0x0FFF
            val zone = if (rawZone and 0x0800 != 0) rawZone - 0x1000 else rawZone
            return UdfTimestamp(
                year = u16(data, off + 2),
                month = data[off + 4].toInt() and 0xFF,
                day = data[off + 5].toInt() and 0xFF,
                hour = data[off + 6].toInt() and 0xFF,
                minute = data[off + 7].toInt() and 0xFF,
                second = data[off + 8].toInt() and 0xFF,
                centiseconds = data[off + 9].toInt() and 0xFF,
                hundredsOfMicroseconds = data[off + 10].toInt() and 0xFF,
                microseconds = data[off + 11].toInt() and 0xFF,
                timezoneMinutes = zone,
                type = type,
            )
        }

        private fun u16(d: ByteArray, off: Int): Int =
            (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8)
    }

    init {
        require(year in 0..9999) { "year out of range: $year" }
        require(month in 1..12) { "month out of range: $month" }
        require(day in 1..31) { "day out of range: $day" }
        require(hour in 0..23) { "hour out of range: $hour" }
        require(minute in 0..59) { "minute out of range: $minute" }
        require(second in 0..59) { "second out of range: $second" }
        require(centiseconds in 0..99) { "centiseconds out of range: $centiseconds" }
        require(hundredsOfMicroseconds in 0..99) { "hundredsOfMicroseconds out of range: $hundredsOfMicroseconds" }
        require(microseconds in 0..99) { "microseconds out of range: $microseconds" }
        require(timezoneMinutes in -2048..2047) { "timezone out of range: $timezoneMinutes" }
        require(type in 0..15) { "timestamp type out of range: $type" }
    }

    fun toBytes(): ByteArray {
        val out = ByteArray(12)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val zone = timezoneMinutes and 0x0FFF
        bb.putShort((((type and 0x0F) shl 12) or zone).toShort())
        bb.putShort(year.toShort())
        bb.put(month.toByte())
        bb.put(day.toByte())
        bb.put(hour.toByte())
        bb.put(minute.toByte())
        bb.put(second.toByte())
        bb.put(centiseconds.toByte())
        bb.put(hundredsOfMicroseconds.toByte())
        bb.put(microseconds.toByte())
        return out
    }
}