package com.uyatame.ucrt.burn

import com.uyatame.ucrt.iso.FileExtent
import com.uyatame.ucrt.iso.IsoFile
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream

/**
 * 读取既有会话中的文件并复制到流。
 * extent 是前一个会话的绝对 LBA，size 按原样使用。
 */
class DataReader(private val device: SectorReader) {
    private val block = 2048
    private val chunkBlocks = 64

    fun copy(file: IsoFile, out: OutputStream, check: () -> Unit = {}, onProgress: (Float) -> Unit = {}) {
        file.readError?.let { throw IOException(it) }
        if (file.size == 0L) { onProgress(1f); return }
        val embedded = file.embedded
        if (embedded != null) {
            val n = minOf(file.size, embedded.size.toLong()).toInt()
            out.write(embedded, 0, n)
            if (n.toLong() < file.size) throw EOFException("${file.name}: embedded data is truncated")
            onProgress(1f)
            return
        }
        val segments = file.extents
        if (segments != null) {
            copySegments(file, segments, out, check, onProgress)
            return
        }
        var left = file.size
        var lba = file.extent
        val total = file.size
        while (left > 0) {
            check()
            val blocks = minOf(chunkBlocks.toLong(), (left + block - 1) / block).toInt()
            val data = device.read(lba, blocks)
            val n = minOf(left, blocks.toLong() * block).toInt()
            out.write(data, 0, n)
            left -= n
            lba += blocks
            onProgress((total - left).toFloat() / total)
        }
    }

    /** UDF 的分片文件，按 extent 逐段读取 */
    private fun copySegments(
        file: IsoFile,
        segments: List<FileExtent>,
        out: OutputStream,
        check: () -> Unit,
        onProgress: (Float) -> Unit,
    ) {
        var left = file.size
        val total = file.size
        for (e in segments) {
            if (left <= 0) break
            var segLeft = minOf(left, e.length)
            if (e.zeroFill) {
                val zero = ByteArray(block)
                var lba = 0L
                while (segLeft > 0) {
                    check()
                    val n = minOf(segLeft, block.toLong()).toInt()
                    out.write(zero, 0, n)
                    segLeft -= n
                    lba += n
                    left -= n
                    onProgress((total - left).toFloat() / total)
                }
            } else {
                var lba = e.lba
                var inBlock = e.offset
                while (segLeft > 0) {
                    check()
                    if (inBlock == 0) {
                        val blocks = minOf(chunkBlocks.toLong(), (segLeft + block - 1) / block).toInt()
                        val data = device.read(lba, blocks)
                        val n = minOf(segLeft, blocks.toLong() * block).toInt()
                        out.write(data, 0, n)
                        segLeft -= n
                        left -= n
                        lba += blocks
                    } else {
                        val take = minOf(segLeft, (block - inBlock).toLong()).toInt()
                        val data = device.read(lba, 1)
                        out.write(data, inBlock, take)
                        segLeft -= take
                        left -= take
                        lba++
                        inBlock = 0
                    }
                    onProgress((total - left).toFloat() / total)
                }
            }
        }
        if (left > 0) throw EOFException("${file.name}: recorded range is shorter than expected")
    }
}
