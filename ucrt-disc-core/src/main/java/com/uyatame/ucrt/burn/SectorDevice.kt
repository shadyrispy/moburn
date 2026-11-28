package com.uyatame.ucrt.burn

import java.io.File
import java.io.RandomAccessFile

/**
 * データ光盘の読み書き先。実機では USB 光ドライブ、テストではファイル上の擬似ディスク。
 * 書き込みは 2048 バイトのデータセクター単位で行う(音声 CD の 2352 バイトとは別)。
 */
interface SectorReader {
    val blockSize: Int
    /** lba から count ブロック読む。足りない部分は 0 で埋める */
    fun read(lba: Long, count: Int): ByteArray
}

interface SectorDevice : SectorReader {
    val capacitySectors: Long
    /** data の off から count ブロック書く。範囲外は例外 */
    fun write(lba: Long, data: ByteArray, off: Int = 0, count: Int = data.size / blockSize)
    fun sync()
}

/**
 * テスト用の擬似ディスク。実体はスパースファイルなので、DVD 相当の容量でもメモリを使わない。
 * 容量とブロックサイズだけを持ち、範囲外の読み書きを検出する。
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
            // スパースファイルとして伸ばす(実ディスク容量は消費しない)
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