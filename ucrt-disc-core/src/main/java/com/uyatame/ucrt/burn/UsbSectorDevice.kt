package com.uyatame.ucrt.burn

import com.uyatame.ucrt.usb.UsbScsiDrive
import java.io.IOException

/**
 * 将真机的 USB 光驱作为 [SectorDevice] 使用。数据扇区为 2048 字节。
 * 为了控制 BOT 单条命令的数据量，写入按每 64 块分段进行。
 */
class UsbSectorDevice(
    private val drive: UsbScsiDrive,
    override val capacitySectors: Long,
    override val blockSize: Int = 2048,
) : SectorDevice {
    private val maxBlocksPerCommand = 64

    init {
        require(blockSize == 2048) { "data disc requires 2048-byte sectors" }
    }

    override fun read(lba: Long, count: Int): ByteArray {
        require(count >= 0)
        if (count == 0) return ByteArray(0)
        val out = ByteArray(count * blockSize)
        var done = 0
        while (done < count) {
            val n = minOf(maxBlocksPerCommand, count - done)
            val chunk = drive.read10(lba + done, n, blockSize)
            if (chunk.size != n * blockSize) throw IOException("short READ response: ${chunk.size} != ${n * blockSize}")
            chunk.copyInto(out, done * blockSize)
            done += n
        }
        return out
    }

    override fun write(lba: Long, data: ByteArray, off: Int, count: Int) {
        require(lba >= 0 && count >= 0)
        require(off >= 0 && off + count * blockSize <= data.size)
        var done = 0
        while (done < count) {
            val n = minOf(maxBlocksPerCommand, count - done)
            drive.writeData10(lba + done, blockSize, data, off + done * blockSize, n)
            done += n
        }
    }

    override fun sync() = drive.synchronizeCache()
}