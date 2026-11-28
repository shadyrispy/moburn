package com.uyatame.ucrt.hfs

import com.uyatame.ucrt.burn.SectorReader
import com.uyatame.ucrt.iso.FileExtent
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import java.io.IOException

/**
 * HFS+ / HFSX 的读取。把 macOS 创建的纯 HFS+ 数据盘
 * 以与 ISO9660 相同的 [IsoDir]/[IsoFile] 形式返回。只读。
 *
 * 支持:
 * - HFS+ (H+) / HFSX (HX)
 * - Apple Partition Map (APM) 的 Apple_HFS 分区
 * - Catalog B-tree 的文件夹/文件
 * - 数据 fork 的前 8 个 extent
 *
 * 不支持:
 * - Extents Overflow B-tree（超过 8 个 extent 的分片）
 * - 资源 fork、压缩文件、硬链接、symlink 解析
 */
object HfsReader {
    private const val SECTOR = 2048
    private const val MAX_DEPTH = 64
    private const val MAX_DIR_BYTES = 32L * 1024 * 1024

    private class Bytes(private val device: SectorReader, private val capacity: Long) {
        fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || length < 0) throw IOException("HFS+: invalid read position")
            val out = ByteArray(length)
            var done = 0
            var pos = offset
            while (done < length) {
                val lba = pos / SECTOR
                val inBlock = (pos % SECTOR).toInt()
                val need = length - done
                val blocks = minOf(64L, ((inBlock + need + SECTOR - 1) / SECTOR).toLong()).toInt()
                if (lba >= capacity) throw IOException("HFS+: read beyond disc range")
                val data = device.read(lba, blocks)
                val n = minOf(need, blocks * SECTOR - inBlock)
                data.copyInto(out, done, inBlock, inBlock + n)
                done += n
                pos += n
            }
            return out
        }
    }

    private class Fork(
        val logicalSize: Long,
        val extents: List<Pair<Int, Int>>, // startBlock, blockCount
    )

    private class ForkReader(
        private val bytes: Bytes,
        private val volumeStart: Long,
        private val blockSize: Int,
        private val fork: Fork,
    ) {
        fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || offset + length > fork.logicalSize) {
                throw IOException("HFS+: read beyond fork range")
            }
            val out = ByteArray(length)
            var done = 0
            var pos = offset
            for ((startBlock, blockCount) in fork.extents) {
                if (done >= length) break
                val extentBytes = blockCount.toLong() * blockSize
                if (pos >= extentBytes) {
                    pos -= extentBytes
                    continue
                }
                val n = minOf((length - done).toLong(), extentBytes - pos).toInt()
                val absolute = volumeStart + startBlock.toLong() * blockSize + pos
                bytes.read(absolute, n).copyInto(out, done)
                done += n
                pos += n
            }
            if (done < length) throw IOException("HFS+: fork data is insufficient")
            return out
        }
    }

    private data class CatalogEntry(
        val parentId: Int,
        val name: String,
        val recordType: Int,
        val id: Int,
        val size: Long,
        val extents: List<Pair<Int, Int>>,
        val compressed: Boolean = false,
        val symlink: Boolean = false,
    )

    fun detect(device: SectorReader, capacitySectors: Long): String? {
        return runCatching {
            val bytes = Bytes(device, capacitySectors)
            val start = findVolumeStart(bytes, capacitySectors) ?: return null
            val vh = bytes.read(start + 1024, 512)
            when (u16(vh, 0)) {
                0x482B -> "HFS+"
                0x4858 -> "HFSX"
                else -> null
            }
        }.getOrNull()
    }

    fun read(device: SectorReader, capacitySectors: Long): IsoDir {
        val bytes = Bytes(device, capacitySectors)
        val start = findVolumeStart(bytes, capacitySectors)
            ?: throw IOException("HFS+: volume header not found")
        val vh = bytes.read(start + 1024, 512)
        val sig = u16(vh, 0)
        if (sig != 0x482B && sig != 0x4858) throw IOException("HFS+: invalid signature")
        val blockSize = u32(vh, 40).toInt()
        if (blockSize !in 512..65536 || blockSize and (blockSize - 1) != 0) {
            throw IOException("HFS+: unsupported block size $blockSize")
        }
        val catalog = fork(vh, 272)
        val catalogReader = ForkReader(bytes, start, blockSize, catalog)

        val headerNode = catalogReader.read(0, 512)
        val nodeSize = u16(headerNode, 32)
        if (nodeSize !in 512..65536) throw IOException("HFS+: invalid B-tree node size")
        val firstLeaf = u32(headerNode, 24)
        if (firstLeaf == 0L) {
            val root = IsoDir("")
            root.isNew = false
            return root
        }

        val entries = ArrayList<CatalogEntry>()
        var node = firstLeaf
        var guard = 0
        while (node != 0L && guard++ < 1_000_000) {
            val raw = catalogReader.read(node * nodeSize, nodeSize)
            if (raw[8].toInt() and 0xFF != 0xFF) break
            val count = u16(raw, 10)
            for (i in 0 until count) {
                val recordStart = u16(raw, nodeSize - 2 * (i + 1))
                if (recordStart + 2 > nodeSize) continue
                val keyLen = u16(raw, recordStart)
                val keyStart = recordStart + 2
                if (keyStart + keyLen > nodeSize) continue
                val parent = u32(raw, keyStart).toInt()
                val nameLen = u16(raw, keyStart + 4)
                if (nameLen > 255 || keyStart + 6 + nameLen * 2 > nodeSize) continue
                val name = decodeName(raw, keyStart + 6, nameLen)
                val dataStart = keyStart + keyLen
                if (dataStart + 12 > nodeSize) continue
                val type = s16(raw, dataStart)
                when (type) {
                    1 -> {
                        val id = u32(raw, dataStart + 8).toInt()
                        entries.add(CatalogEntry(parent, name, 1, id, 0, emptyList()))
                    }
                    2 -> {
                        val id = u32(raw, dataStart + 8).toInt()
                        val size = u64(raw, dataStart + 88)
                        val ownerFlags = raw[dataStart + 45].toInt() and 0xFF
                        val fileMode = u16(raw, dataStart + 46)
                        val compressed = (ownerFlags and 0x20) != 0
                        val symlink = (fileMode and 0xF000) == 0xA000
                        val extents = ArrayList<Pair<Int, Int>>()
                        for (j in 0 until 8) {
                            val sb = u32(raw, dataStart + 104 + j * 8)
                            val bc = u32(raw, dataStart + 104 + j * 8 + 4)
                            if (bc == 0L) break
                            extents.add(sb.toInt() to bc.toInt())
                        }
                        entries.add(CatalogEntry(parent, name, 2, id, size, extents, compressed, symlink))
                    }
                }
            }
            node = u32(raw, 0)
        }

        val root = IsoDir("")
        root.isNew = false
        val dirs = HashMap<Int, IsoDir>()
        dirs[2] = root
        // 先创建文件夹
        for (e in entries.filter { it.recordType == 1 && it.id != 2 }) {
            if (e.name.isEmpty()) continue
            val d = IsoDir(e.name)
            d.isNew = false
            dirs.putIfAbsent(e.id, d)
        }
        // 再挂接到父目录
        for (e in entries) {
            if (e.name.isEmpty()) continue
            val parent = dirs[e.parentId] ?: continue
            if (e.recordType == 1) {
                if (e.id == 2) continue
                val d = dirs[e.id] ?: continue
                parent.add(d)
            } else if (e.recordType == 2) {
                val f = IsoFile(e.name, 0, e.size, null)
                f.isNew = false
                if (e.compressed) f.readError = "HFS+ compressed files are not supported"
                if (e.symlink) f.readError = "HFS+ symlinks are not supported"
                val ex = ArrayList<FileExtent>()
                var remaining = e.size
                for ((sb, bc) in e.extents) {
                    if (remaining <= 0) break
                    val absolute = start + sb.toLong() * blockSize
                    val lba = absolute / SECTOR
                    val off = (absolute % SECTOR).toInt()
                    val len = minOf(remaining, bc.toLong() * blockSize)
                    ex.add(FileExtent(lba, len, offset = off))
                    remaining -= len
                }
                f.extents = ex
                f.extent = ex.firstOrNull()?.lba ?: 0
                if (remaining > 0) {
                    f.readError = "HFS+ fragmented files are not supported"
                }
                parent.add(f)
            }
        }
        return root
    }

    private fun findVolumeStart(bytes: Bytes, capacity: Long): Long? {
        // 无分区表的 HFS+ 卷
        if (isHfsHeader(bytes, 1024)) return 0L
        // Apple Partition Map
        val block0 = runCatching { bytes.read(0, 512) }.getOrNull()
        if (block0 != null && u16(block0, 0) == 0x4552) { // "ER"
            val blockSize = u16(block0, 2)
            if (blockSize in 512..4096) {
                var i = 1
                while (i <= 64) {
                    val entry = runCatching { bytes.read(i.toLong() * blockSize, 512) }.getOrNull() ?: break
                    if (u16(entry, 0) != 0x504D) break // "PM"
                    val start = u32(entry, 8) * blockSize
                    if (start + 1536 < capacity * SECTOR && isHfsHeader(bytes, start + 1024)) return start
                    i++
                }
            }
        }
        // GPT
        val gpt = runCatching { bytes.read(512, 512) }.getOrNull()
        if (gpt != null && String(gpt, 0, 8, Charsets.US_ASCII) == "EFI PART") {
            val entriesLba = u64le(gpt, 72)
            val entries = u32le(gpt, 80).toInt()
            val entrySize = u32le(gpt, 84).toInt()
            if (entries in 1..256 && entrySize >= 128) {
                val hfsGuid = byteArrayOf(
                    0x00, 0x53, 0x46, 0x48, 0x00, 0x00, 0xAA.toByte(), 0x11,
                    0xAA.toByte(), 0x11, 0x00, 0x30, 0x65, 0x43, 0xEC.toByte(), 0xAC.toByte(),
                )
                for (i in 0 until entries) {
                    val entry = runCatching {
                        bytes.read(entriesLba * 512 + i.toLong() * entrySize, entrySize)
                    }.getOrNull() ?: break
                    if (entry.size < 40) break
                    var match = true
                    for (j in 0 until 16) if (entry[j] != hfsGuid[j]) { match = false; break }
                    if (!match) continue
                    val start = u64le(entry, 32) * 512
                    if (start + 1536 < capacity * SECTOR && isHfsHeader(bytes, start + 1024)) return start
                }
            }
        }
        return null
    }

    private fun isHfsHeader(bytes: Bytes, offset: Long): Boolean {
        val d = runCatching { bytes.read(offset, 2) }.getOrNull() ?: return false
        val sig = u16(d, 0)
        return sig == 0x482B || sig == 0x4858
    }

    private fun fork(header: ByteArray, off: Int): Fork {
        val size = u64(header, off)
        val extents = ArrayList<Pair<Int, Int>>()
        for (i in 0 until 8) {
            val sb = u32(header, off + 16 + i * 8)
            val bc = u32(header, off + 16 + i * 8 + 4)
            if (bc == 0L) break
            extents.add(sb.toInt() to bc.toInt())
        }
        return Fork(size, extents)
    }

    private fun decodeName(data: ByteArray, off: Int, chars: Int): String {
        val sb = StringBuilder(chars)
        var p = off
        for (i in 0 until chars) {
            if (p + 1 >= data.size) break
            val c = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
            sb.append(c.toChar())
            p += 2
        }
        return sb.toString().replace('/', ':')
    }

    private fun u16(d: ByteArray, off: Int): Int {
        if (off + 2 > d.size) throw IOException("HFS+: read position out of range")
        return ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)
    }

    private fun s16(d: ByteArray, off: Int): Int = u16(d, off).let { if (it >= 0x8000) it - 0x10000 else it }

    private fun u32(d: ByteArray, off: Int): Long {
        if (off + 4 > d.size) throw IOException("HFS+: read position out of range")
        return ((d[off].toLong() and 0xFF) shl 24) or
            ((d[off + 1].toLong() and 0xFF) shl 16) or
            ((d[off + 2].toLong() and 0xFF) shl 8) or
            (d[off + 3].toLong() and 0xFF)
    }

    private fun u64(d: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (d[off + i].toLong() and 0xFF)
        return v
    }

    private fun u32le(d: ByteArray, off: Int): Long =
        (d[off].toLong() and 0xFF) or
            ((d[off + 1].toLong() and 0xFF) shl 8) or
            ((d[off + 2].toLong() and 0xFF) shl 16) or
            ((d[off + 3].toLong() and 0xFF) shl 24)

    private fun u64le(d: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (d[off + i].toLong() and 0xFF)
        return v
    }
}