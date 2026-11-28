package com.uyatame.ucrt.burn

import com.uyatame.ucrt.usb.UsbScsiDrive
import java.io.IOException

/**
 * 実機の USB 光ドライブを [SectorDevice] として使う。データセクターは 2048 バイト。
 * BOT の 1 コマンドあたりのデータ量を抑えるため、書き込みは 64 ブロックずつに分ける。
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
            if (chunk.size != n * blockSize) throw IOException("READ の応答が短い: ${chunk.size} != ${n * blockSize}")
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