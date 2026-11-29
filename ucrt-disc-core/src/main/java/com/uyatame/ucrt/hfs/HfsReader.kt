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
 * - Extents Overflow B-tree（超过 8 个 extent 的分片）
 * - 资源 fork（作为 `._名称` 的 sidecar 文件）与 symlink 的目标路径
 *
 * 不支持:
 * - decmpfs 压缩文件（resource fork 中的压缩流未解压）
 * - 硬链接的实际数据解析、设备文件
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
        val totalBlocks: Long = 0,
        val rsrcSize: Long = 0,
        val rsrcExtents: List<Pair<Int, Int>> = emptyList(),
        val rsrcTotalBlocks: Long = 0,
        val special: Long = 0,
        val fileType: Long = 0,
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
                        if (dataStart + 248 > nodeSize) continue
                        val id = u32(raw, dataStart + 8).toInt()
                        val size = u64(raw, dataStart + 88)
                        // HFSPlusBSDInfo: ownerFlags 在 +41、fileMode 在 +42、special 在 +44。
                        val ownerFlags = raw[dataStart + 41].toInt() and 0xFF
                        val fileMode = u16(raw, dataStart + 42)
                        val compressed = (ownerFlags and 0x20) != 0
                        val symlink = (fileMode and 0xF000) == 0xA000
                        fun extentsOf(base: Int): List<Pair<Int, Int>> {
                            val out = ArrayList<Pair<Int, Int>>()
                            for (j in 0 until 8) {
                                val sb = u32(raw, dataStart + base + j * 8)
                                val bc = u32(raw, dataStart + base + j * 8 + 4)
                                if (bc == 0L) break
                                out.add(sb.toInt() to bc.toInt())
                            }
                            return out
                        }
                        entries.add(
                            CatalogEntry(
                                parent, name, 2, id, size, extentsOf(104),
                                compressed = compressed,
                                symlink = symlink,
                                totalBlocks = u32(raw, dataStart + 100),
                                rsrcSize = u64(raw, dataStart + 168),
                                rsrcExtents = extentsOf(184),
                                rsrcTotalBlocks = u32(raw, dataStart + 180),
                                special = u32(raw, dataStart + 44),
                                fileType = u32(raw, dataStart + 48),
                            ),
                        )
                    }
                }
            }
            node = u32(raw, 0)
        }

        val overflow = readOverflowExtents(bytes, start, blockSize, vh)

        val root = IsoDir("")
        root.isNew = false
        val dirs = HashMap<Int, IsoDir>()
        dirs[2] = root
        // 先创建文件夹
        val privateDirIds = entries
            .filter { it.recordType == 1 && it.name.contains("HFS+ Private Data") }
            .map { it.id }
            .toSet()
        val inodesByName = entries
            .filter { it.recordType == 2 && it.parentId in privateDirIds && it.name.startsWith("iNode") }
            .associateBy { it.name }

        for (e in entries.filter { it.recordType == 1 && it.id != 2 }) {
            if (e.name.isEmpty()) continue
            if (e.id in privateDirIds) continue
            val d = IsoDir(e.name)
            d.isNew = false
            if (!dirs.containsKey(e.id)) dirs[e.id] = d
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
                val isHardlink = e.fileType == 0x686C6E6BL // 'hlnk'
                val inode = if (isHardlink) inodesByName["iNode${e.special}"] else null
                val src = inode ?: e
                val dataExtents = mergeExtents(src.extents, overflow[src.id * 2], src.totalBlocks)
                val f = IsoFile(e.name, 0, src.size, null)
                f.isNew = false
                if (e.compressed) f.readError = "HFS+ compressed files are not supported"
                if (isHardlink && inode == null) {
                    f.readError = "HFS+ hard link inode not found: iNode${e.special}"
                }
                val (ex, remaining) = fileExtents(dataExtents, src.size, start, blockSize)
                f.extents = ex
                f.extent = ex.firstOrNull()?.lba ?: 0
                if (e.symlink) {
                    f.linkTarget = runCatching {
                        val target = ForkReader(bytes, start, blockSize, Fork(src.size, dataExtents))
                        val n = minOf(src.size, 65536L).toInt()
                        String(target.read(0, n), Charsets.UTF_8)
                    }.getOrNull()
                    if (f.linkTarget == null) f.readError = "HFS+ symlink target is unreadable"
                }
                if (remaining > 0) {
                    f.readError = "HFS+ file extents are incomplete"
                }
                parent.add(f)

                // 资源 fork 以 macOS 的 ._ 文件形式暴露。
                if (src.rsrcSize > 0 && parent.find("._${e.name}") == null) {
                    val rsrcExtents = mergeExtents(
                        src.rsrcExtents,
                        overflow[src.id * 2 + 1],
                        src.rsrcTotalBlocks,
                    )
                    val sidecar = IsoFile("._${e.name}", 0, src.rsrcSize, null)
                    sidecar.isNew = false
                    val (rx, rsrcRemaining) = fileExtents(rsrcExtents, src.rsrcSize, start, blockSize)
                    sidecar.extents = rx
                    sidecar.extent = rx.firstOrNull()?.lba ?: 0
                    if (rsrcRemaining > 0) sidecar.readError = "HFS+ resource fork is incomplete"
                    parent.add(sidecar)
                }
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

    /**
     * 读取 Extents Overflow B-tree 的所有叶记录。
     * key = fileID * 2 + (forkType == 0xFF ? 1 : 0)，value = (逻辑起始块, extent 列表)。
     */
    private fun readOverflowExtents(
        bytes: Bytes,
        start: Long,
        blockSize: Int,
        header: ByteArray,
    ): Map<Int, List<Pair<Int, List<Pair<Int, Int>>>>> {
        val result = HashMap<Int, MutableList<Pair<Int, List<Pair<Int, Int>>>>>()
        val extentsFork = fork(header, 192)
        if (extentsFork.extents.isEmpty()) return result
        val reader = ForkReader(bytes, start, blockSize, extentsFork)
        val headerNode = runCatching { reader.read(0, 512) }.getOrNull() ?: return result
        val nodeSize = u16(headerNode, 32)
        if (nodeSize !in 512..65536) return result
        var node = u32(headerNode, 24)
        var guard = 0
        while (node != 0L && guard++ < 1_000_000) {
            val raw = runCatching { reader.read(node * nodeSize, nodeSize) }.getOrNull() ?: break
            if (raw[8].toInt() and 0xFF != 0xFF) break
            val count = u16(raw, 10)
            for (i in 0 until count) {
                val recordStart = u16(raw, nodeSize - 2 * (i + 1))
                if (recordStart + 2 > nodeSize) continue
                val keyLen = u16(raw, recordStart)
                val keyStart = recordStart + 2
                if (keyStart + keyLen + 64 > nodeSize) continue
                val forkType = raw[keyStart].toInt() and 0xFF
                val fileId = u32(raw, keyStart + 2).toInt()
                val logicalStart = u32(raw, keyStart + 6).toInt()
                val dataStart = keyStart + keyLen
                val extents = ArrayList<Pair<Int, Int>>()
                for (j in 0 until 8) {
                    val sb = u32(raw, dataStart + j * 8)
                    val bc = u32(raw, dataStart + j * 8 + 4)
                    if (bc == 0L) break
                    extents.add(sb.toInt() to bc.toInt())
                }
                if (extents.isEmpty()) continue
                val key = fileId * 2 + if (forkType == 0xFF) 1 else 0
                result.getOrPut(key) { ArrayList() }.add(logicalStart to extents)
            }
            node = u32(raw, 0)
        }
        for (v in result.values) v.sortBy { it.first }
        return result
    }

    /** 前 8 个 extent 后接 overflow 记录中的后续 extent。 */
    private fun mergeExtents(
        primary: List<Pair<Int, Int>>,
        overflow: List<Pair<Int, List<Pair<Int, Int>>>>?,
        totalBlocks: Long,
    ): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>(primary)
        overflow?.forEach { (_, extents) -> out.addAll(extents) }
        if (totalBlocks > 0) {
            var covered = 0L
            val trimmed = ArrayList<Pair<Int, Int>>()
            for (e in out) {
                if (covered >= totalBlocks) break
                val take = minOf(e.second.toLong(), totalBlocks - covered).toInt()
                if (take > 0) trimmed.add(e.first to take)
                covered += take
            }
            return trimmed
        }
        return out
    }

    private fun fileExtents(
        extents: List<Pair<Int, Int>>,
        size: Long,
        start: Long,
        blockSize: Int,
    ): Pair<List<FileExtent>, Long> {
        val out = ArrayList<FileExtent>()
        var remaining = size
        for ((sb, bc) in extents) {
            if (remaining <= 0) break
            val absolute = start + sb.toLong() * blockSize
            val lba = absolute / SECTOR
            val off = (absolute % SECTOR).toInt()
            val len = minOf(remaining, bc.toLong() * blockSize)
            out.add(FileExtent(lba, len, offset = off))
            remaining -= len
        }
        return out to remaining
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