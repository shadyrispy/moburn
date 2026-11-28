package com.uyatame.ucrt.burn

import java.io.File
import java.io.RandomAccessFile

/**
 * 数据光盘的读写目标。真机上为 USB 光驱，测试中为文件上的伪磁盘。
 * 写入以 2048 字节的数据扇区为单位（与音频 CD 的 2352 字节不同）。
 */
interface SectorReader {
    val blockSize: Int
    /** 从 lba 读取 count 个块，不足的部分以 0 填充 */
    fun read(lba: Long, count: Int): ByteArray
}

interface SectorDevice : SectorReader {
    val capacitySectors: Long
    /** 从 data 的 off 起写入 count 个块，超出范围则抛出异常 */
    fun write(lba: Long, data: ByteArray, off: Int = 0, count: Int = data.size / blockSize)
    fun sync()
}

/**
 * 测试用的伪磁盘。实体是稀疏文件，因此即使容量相当于 DVD 也不会占用内存。
 * 只持有容量和块大小，检测超出范围的读写。
 */
class SparseDiscDevice(
    file: File,
    override val blockSize: Int = 2048,
    override val capacitySectors: Long = 4_700_000L,
) : SectorDevice, AutoCloseable {
    private val raf = RandomAccessFile(file, "rw")

    init {
        require(blockSize in setOf(2048, 2352)) { "unsupported block size: $blockSize" }
        require(capacitySectors > 0)
        if (raf.length() < capacitySectors * blockSize) {
            // 以稀疏文件方式扩展（不消耗实际磁盘空间）
            raf.setLength(capacitySectors * blockSize)
        }
    }

    override fun read(lba: Long, count: Int): ByteArray {
        checkRange(lba, count)
        val out = ByteArray(count * blockSize)
        raf.seek(lba * blockSize)
        var got = 0
        while (got < out.size) {
            val n = raf.read(out, got, out.size - got)
            if (n < 0) break
            got += n
        }
        return out
    }

    override fun write(lba: Long, data: ByteArray, off: Int, count: Int) {
        checkRange(lba, count)
        require(off >= 0 && count >= 0 && off + count * blockSize <= data.size) {
            "write outside buffer: off=$off count=$count size=${data.size}"
        }
        raf.seek(lba * blockSize)
        raf.write(data, off, count * blockSize)
    }

    override fun sync() = raf.fd.sync()

    private fun checkRange(lba: Long, count: Int) {
        require(lba >= 0 && count >= 0) { "negative lba/count: $lba/$count" }
        require(lba + count <= capacitySectors) {
            "write beyond capacity: lba=$lba count=$count capacity=$capacitySectors"
        }
    }

    override fun close() = raf.close()
}