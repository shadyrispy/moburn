package com.uyatame.ucrt.hfs

import com.uyatame.ucrt.burn.SectorReader
import com.uyatame.ucrt.iso.FileExtent
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import java.io.IOException

/**
 * HFS classic（HFS Standard、MDB signature 0x4244）的读取。
 * 只读。HFS+ 使用 [HfsReader]。
 *
 * 支持:
 * - 裸 HFS 卷
 * - Apple Partition Map 的 Apple_HFS 分区
 * - Catalog B-tree 的文件夹/文件
 * - 文件的前 3 个 extent 与 Extents Overflow B-tree 的后续 extent
 * - 资源 fork（作为 `._名称` 的 sidecar 文件）
 * - 完整的 MacRoman 高位字符
 *
 * 不支持:
 * - HFS+ 的 symlink/hardlink/压缩文件
 * - MacRoman 以外的名称编码
 */
object HfsClassicReader {
    private const val SECTOR = 2048
    private const val ALLOC_SECTOR = 512
    private const val MDB_OFFSET = 1024L
    private const val MAX_SCAN_BYTES = 64L * 1024 * 1024
    private const val MAX_DEPTH = 64

    private class Bytes(private val device: SectorReader, private val capacity: Long) {
        fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || length < 0) throw IOException("HFS: invalid read position")
            val out = ByteArray(length)
            var done = 0
            var pos = offset
            while (done < length) {
                val lba = pos / SECTOR
                val inBlock = (pos % SECTOR).toInt()
                val need = length - done
                val blocks = minOf(64L, ((inBlock + need + SECTOR - 1) / SECTOR).toLong()).toInt()
                if (lba >= capacity) throw IOException("HFS: read beyond disc range")
                val data = device.read(lba, blocks)
                val n = minOf(need, blocks * SECTOR - inBlock)
                data.copyInto(out, done, inBlock, inBlock + n)
                done += n
                pos += n
            }
            return out
        }

        fun u16(offset: Long): Int {
            val d = read(offset, 2)
            return ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF)
        }

        fun u32(offset: Long): Long {
            val d = read(offset, 4)
            return ((d[0].toLong() and 0xFF) shl 24) or
                ((d[1].toLong() and 0xFF) shl 16) or
                ((d[2].toLong() and 0xFF) shl 8) or
                (d[3].toLong() and 0xFF)
        }
    }

    private class Folder(val id: Long, val parent: Long, val name: String, val modified: Long)
    private class Extent(val startBlock: Long, val blockCount: Long)
    private class FileRecord(
        val parent: Long,
        val name: String,
        val id: Long,
        val size: Long,
        val modified: Long,
        val extents: List<Extent>,
        val rsrcSize: Long,
        val rsrcExtents: List<Extent>,
    )

    fun detect(device: SectorReader, capacitySectors: Long): String? {
        val bytes = Bytes(device, capacitySectors)
        val offsets = volumeOffsets(bytes, capacitySectors)
        for (off in offsets) {
            if (off + MDB_OFFSET + 2 > capacitySectors * SECTOR) continue
            runCatching {
                if (bytes.u16(off + MDB_OFFSET) == 0x4244) return "HFS"
            }
        }
        return null
    }

    fun read(device: SectorReader, capacitySectors: Long): IsoDir {
        val bytes = Bytes(device, capacitySectors)
        val volume = volumeOffsets(bytes, capacitySectors).firstOrNull { off ->
            runCatching { bytes.u16(off + MDB_OFFSET) == 0x4244 }.getOrDefault(false)
        } ?: throw IOException("HFS: Master Directory Block not found")

        val allocBlockSize = bytes.u32(volume + MDB_OFFSET + 20).toInt()
        val allocBlockStartSector = bytes.u16(volume + MDB_OFFSET + 28)
        if (allocBlockSize <= 0 || allocBlockSize % ALLOC_SECTOR != 0) {
            throw IOException("HFS: invalid allocation block size: $allocBlockSize")
        }
        val allocBase = volume + allocBlockStartSector.toLong() * ALLOC_SECTOR

        // 定位 Catalog B-tree 的起始。MDB 的 extent 可能因机型/创建程序而偏移，
        // 因此先尝试候选位置，不行再扫描开头 64MB。
        val treeBase = findCatalogTree(
            bytes,
            bytes.u16(volume + MDB_OFFSET + 150).toLong(),
            allocBase,
            allocBlockSize,
            minOf(capacitySectors * SECTOR, MAX_SCAN_BYTES),
        ) ?: throw IOException("HFS: Catalog B-tree not found")
        val header = readHeader(bytes, treeBase)
        val folders = LinkedHashMap<Long, Folder>()
        val files = ArrayList<FileRecord>()
        readCatalog(bytes, treeBase, header, folders, files)
        val overflow = readExtentsOverflow(bytes, allocBase)

        val root = IsoDir("")
        val dirById = LinkedHashMap<Long, IsoDir>()
        dirById[2L] = root
        var remaining = folders.values.filter { it.id != 2L }.sortedBy { it.id }
        var passes = 0
        while (remaining.isNotEmpty() && passes++ < 8) {
            val next = ArrayList<Folder>()
            for (f in remaining) {
                val parent = dirById[f.parent]
                if (parent == null) {
                    next += f
                } else {
                    val d = IsoDir(f.name, f.modified)
                    parent.add(d)
                    dirById[f.id] = d
                }
            }
            if (next.size == remaining.size) break
            remaining = next
        }
        for (f in remaining) {
            // 找不到父节点的损坏目录直接放到根下
            root.add(IsoDir(f.name, f.modified))
        }
        for (f in files) {
            val parent = dirById[f.parent] ?: root
            val dataExtents = f.extents + overflow.data[f.id].orEmpty()
            val (segments, left) = extentSegments(dataExtents, f.size, allocBase, allocBlockSize)
            val file = IsoFile(f.name, f.modified, f.size, source = null)
            file.isNew = false
            if (segments.isNotEmpty()) file.extents = segments
            if (left > 0) file.readError = "HFS: data fork extents are insufficient"
            parent.add(file)

            val rsrcExtents = f.rsrcExtents + overflow.resource[f.id].orEmpty()
            if (f.rsrcSize > 0) {
                val (rsrcSegments, rsrcLeft) = extentSegments(rsrcExtents, f.rsrcSize, allocBase, allocBlockSize)
                val rsrc = IsoFile("._${f.name}", f.modified, f.rsrcSize, source = null)
                rsrc.isNew = false
                if (rsrcSegments.isNotEmpty()) rsrc.extents = rsrcSegments
                if (rsrcLeft > 0) rsrc.readError = "HFS: resource fork extents are insufficient"
                parent.add(rsrc)
            }
        }
        return root
    }

    private class Overflow(
        val data: Map<Long, MutableList<Extent>>,
        val resource: Map<Long, MutableList<Extent>>,
    )

    private fun extentSegments(
        extents: List<Extent>,
        size: Long,
        allocBase: Long,
        allocBlockSize: Int,
    ): Pair<List<FileExtent>, Long> {
        val out = ArrayList<FileExtent>()
        var left = size
        for (e in extents) {
            if (left <= 0) break
            if (e.blockCount <= 0) continue
            val byteOffset = allocBase + e.startBlock * allocBlockSize
            val length = minOf(left, e.blockCount * allocBlockSize)
            out += FileExtent(byteOffset / SECTOR, length, offset = (byteOffset % SECTOR).toInt())
            left -= length
        }
        return out to left
    }

    private fun readExtentsOverflow(bytes: Bytes, allocBase: Long): Overflow {
        val data = LinkedHashMap<Long, MutableList<Extent>>()
        val rsrc = LinkedHashMap<Long, MutableList<Extent>>()
        val records = ArrayList<OverflowRecord>()
        val header = runCatching { readHeader(bytes, allocBase) }.getOrNull() ?: return Overflow(data, rsrc)
        if (header.rootNode <= 0) return Overflow(data, rsrc)
        for (node in 1 until header.totalNodes) {
            val base = allocBase + node.toLong() * header.nodeSize
            val d = runCatching { bytes.read(base, header.nodeSize) }.getOrNull() ?: break
            if (d.size < header.nodeSize || (d[8].toInt() and 0xFF) != 0xFF) continue
            val count = u16(d, 10)
            for (i in 0 until count) {
                val offPos = header.nodeSize - 2 * (i + 1)
                if (offPos < 0) break
                val off = u16(d, offPos)
                if (off < 8 || off + 8 > d.size) continue
                val keyLen = d[off].toInt() and 0xFF
                val recOff = off + 1 + keyLen
                if (keyLen < 7 || recOff + 12 > d.size) continue
                val forkType = d[off + 1].toInt() and 0xFF
                if (forkType != 0x00 && forkType != 0xFF) continue
                val fileId = u32(d, off + 2)
                val logicalStart = u16(d, off + 6)
                val extents = ArrayList<Extent>(3)
                for (k in 0 until 3) {
                    val e = recOff + k * 4
                    extents += Extent(u16(d, e).toLong(), u16(d, e + 2).toLong())
                }
                records += OverflowRecord(forkType, fileId, logicalStart, extents)
            }
        }
        records.sortWith(compareBy({ it.forkType }, { it.fileId }, { it.logicalStart }))
        for (r in records) {
            val target = if (r.forkType == 0xFF) rsrc else data
            target.getOrPut(r.fileId) { ArrayList() }.addAll(r.extents)
        }
        return Overflow(data, rsrc)
    }

    private class OverflowRecord(
        val forkType: Int,
        val fileId: Long,
        val logicalStart: Int,
        val extents: List<Extent>,
    )

    private fun volumeOffsets(bytes: Bytes, capacitySectors: Long): List<Long> {
        val out = ArrayList<Long>()
        out += 0L
        val capacity = capacitySectors * SECTOR
        if (capacity >= 1024) {
            runCatching {
                val sig = bytes.u16(0)
                if (sig == 0x504D) {
                    val count = bytes.u32(4).toInt().coerceIn(0, 64)
                    for (i in 1..count) {
                        val base = i.toLong() * ALLOC_SECTOR
                        if (base + ALLOC_SECTOR > capacity) break
                        val type = readAscii(bytes, base + 48, 32).trimEnd('\u0000')
                        if (type == "Apple_HFS") {
                            val start = bytes.u32(base + 8)
                            out += start * ALLOC_SECTOR
                        }
                    }
                }
            }
        }
        return out.distinct()
    }

    private class TreeHeader(
        val nodeSize: Int,
        val totalNodes: Int,
        val rootNode: Int,
    )

    private fun readHeader(bytes: Bytes, treeBase: Long): TreeHeader {
        val first = bytes.read(treeBase, 512)
        if ((first[8].toInt() and 0xFF) != 1) throw IOException("HFS: B-tree header node missing")
        val rec = 14
        val nodeSize = u16(first, rec + 18)
        val total = u32(first, rec + 22).toInt()
        val root = u32(first, rec + 2).toInt()
        if (nodeSize !in 512..65536 || total <= 0) throw IOException("HFS: invalid B-tree header")
        return TreeHeader(nodeSize, total, root)
    }

    /**
     * 先尝试 MDB 的 drCTExtRec 候选 (150)，不行再按 512 字节单位扫描开头 64MB。
     */
    private fun findCatalogTree(
        bytes: Bytes,
        extStartBlock: Long,
        allocBase: Long,
        allocBlockSize: Int,
        scanLimit: Long,
    ): Long? {
        if (extStartBlock in 1..10_000_000) {
            val base = allocBase + extStartBlock * allocBlockSize
            if (isCatalogHeader(bytes, base)) return base
        }
        val chunkBytes = 64 * SECTOR
        var off = 0L
        while (off < scanLimit) {
            val length = minOf(chunkBytes.toLong(), scanLimit - off).toInt()
            val data = bytes.read(off, length)
            var i = 0
            while (i + ALLOC_SECTOR <= data.size) {
                if (isCatalogHeaderAt(data, i)) return off + i
                i += ALLOC_SECTOR
            }
            off += length
        }
        return null
    }

    private fun isCatalogHeader(bytes: Bytes, base: Long): Boolean = runCatching {
        isCatalogHeaderAt(bytes.read(base, 512), 0)
    }.getOrDefault(false)

    private fun isCatalogHeaderAt(d: ByteArray, off: Int): Boolean {
        if (off + 512 > d.size) return false
        if ((d[off + 8].toInt() and 0xFF) != 1) return false
        val rec = 14
        val nodeSize = u16(d, off + rec + 18)
        val total = u32(d, off + rec + 22).toInt()
        val root = u32(d, off + rec + 2).toInt()
        val btreeType = d[off + rec + 36].toInt() and 0xFF
        return nodeSize in 512..65536 && total > 0 && root > 0 && btreeType == 0
    }

    private fun readCatalog(
        bytes: Bytes,
        treeBase: Long,
        header: TreeHeader,
        folders: MutableMap<Long, Folder>,
        files: MutableList<FileRecord>,
    ) {
        val seen = HashSet<Int>()
        for (node in 1 until header.totalNodes) {
            if (!seen.add(node)) continue
            val base = treeBase + node.toLong() * header.nodeSize
            val d = bytes.read(base, header.nodeSize)
            if (d.size < header.nodeSize) break
            val kind = d[8].toInt() and 0xFF
            if (kind != 0xFF) continue // leaf only
            val count = u16(d, 10)
            for (i in 0 until count) {
                val offPos = header.nodeSize - 2 * (i + 1)
                if (offPos < 0) break
                val off = u16(d, offPos)
                if (off < 14 || off >= header.nodeSize) continue
                parseRecord(d, off, folders, files)
            }
        }
    }

    private fun parseRecord(
        node: ByteArray,
        off: Int,
        folders: MutableMap<Long, Folder>,
        files: MutableList<FileRecord>,
    ) {
        val keyLen = node[off].toInt() and 0xFF
        val recOff = off + 1 + keyLen
        if (keyLen < 7 || recOff + 2 > node.size) return
        val parent = u32(node, off + 2)
        val nameLen = node[off + 6].toInt() and 0xFF
        if (nameLen > 31 || off + 7 + nameLen > node.size) return
        val name = macRoman(node.copyOfRange(off + 7, off + 7 + nameLen))
        val type = u16(node, recOff)
        when (type) {
            0x0100 -> { // folder
                if (recOff + 18 > node.size) return
                val id = u32(node, recOff + 6)
                val modified = u32(node, recOff + 14)
                folders[id] = Folder(id, parent, name, modified)
            }
            0x0200 -> { // file
                if (recOff + 102 > node.size) return
                val id = u32(node, recOff + 20)
                val size = u32(node, recOff + 26)
                val modified = u32(node, recOff + 48)
                val ext = ArrayList<Extent>(3)
                for (i in 0 until 3) {
                    val e = recOff + 74 + i * 4
                    ext += Extent(u16(node, e).toLong(), u16(node, e + 2).toLong())
                }
                val rsrc = ArrayList<Extent>(3)
                for (i in 0 until 3) {
                    val e = recOff + 86 + i * 4
                    rsrc += Extent(u16(node, e).toLong(), u16(node, e + 2).toLong())
                }
                files += FileRecord(
                    parent,
                    name,
                    id,
                    size,
                    modified,
                    ext,
                    rsrcSize = u32(node, recOff + 36),
                    rsrcExtents = rsrc,
                )
            }
        }
    }

    private fun macRoman(b: ByteArray): String {
        // ASCII 原样保留。高位字节只转换 MacRoman 的代表性范围。
        val sb = StringBuilder()
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append(
                when (v) {
                    0x80 -> 'Ä'; 0x81 -> 'Å'; 0x82 -> 'Ç'; 0x83 -> 'É'; 0x84 -> 'Ñ'; 0x85 -> 'Ö'
                    0x86 -> 'Ü'; 0x87 -> 'á'; 0x88 -> 'à'; 0x89 -> 'â'; 0x8A -> 'ä'; 0x8B -> 'ã'
                    0x8C -> 'å'; 0x8D -> 'ç'; 0x8E -> 'é'; 0x8F -> 'è'; 0x90 -> 'ê'; 0x91 -> 'ë'
                    0x92 -> 'í'; 0x93 -> 'ì'; 0x94 -> 'î'; 0x95 -> 'ï'; 0x96 -> 'ñ'; 0x97 -> 'ó'
                    0x98 -> 'ò'; 0x99 -> 'ô'; 0x9A -> 'ö'; 0x9B -> 'õ'; 0x9C -> 'ú'; 0x9D -> 'ù'
                    0x9E -> 'û'; 0x9F -> 'ü'; 0xA0 -> '†'; 0xA1 -> '°'; 0xA2 -> '¢'; 0xA3 -> '£'
                    0xA4 -> '§'; 0xA5 -> '•'; 0xA6 -> '¶'; 0xA7 -> 'ß'; 0xA8 -> '®'; 0xA9 -> '©'
                    0xAA -> '™'; 0xAB -> '´'; 0xAC -> '¨'; 0xAD -> '≠'; 0xAE -> 'Æ'; 0xAF -> 'Ø'
                    0xB0 -> '∞'; 0xB1 -> '±'; 0xB2 -> '≤'; 0xB3 -> '≥'; 0xB4 -> '¥'; 0xB5 -> 'µ'
                    0xB6 -> '∂'; 0xB7 -> '∑'; 0xB8 -> '∏'; 0xB9 -> 'π'; 0xBA -> '∫'; 0xBB -> 'ª'
                    0xBC -> 'º'; 0xBD -> 'Ω'; 0xBE -> 'æ'; 0xBF -> 'ø'; 0xC0 -> '¿'; 0xC1 -> '¡'
                    0xC2 -> '¬'; 0xC3 -> '√'; 0xC4 -> 'ƒ'; 0xC5 -> '≈'; 0xC6 -> '∆'; 0xC7 -> '«'
                    0xC8 -> '»'; 0xC9 -> '…'; 0xCA -> '\u00A0'; 0xCB -> 'À'; 0xCC -> 'Ã'; 0xCD -> 'Õ'
                    0xCE -> 'Œ'; 0xCF -> 'œ'; 0xD0 -> '–'; 0xD1 -> '—'; 0xD2 -> '“'; 0xD3 -> '”'
                    0xD4 -> '‘'; 0xD5 -> '’'; 0xD6 -> '÷'; 0xD7 -> '◊'; 0xD8 -> 'ÿ'; 0xD9 -> 'Ÿ'
                    0xDA -> '⁄'; 0xDB -> '€'; 0xDC -> '‹'; 0xDD -> '›'; 0xDE -> 'ﬁ'; 0xDF -> 'ﬂ'
                    0xE0 -> '‡'; 0xE1 -> '·'; 0xE2 -> '‚'; 0xE3 -> '„'; 0xE4 -> '‰'; 0xE5 -> 'Â'
                    0xE6 -> 'Ê'; 0xE7 -> 'Á'; 0xE8 -> 'Ë'; 0xE9 -> 'È'; 0xEA -> 'Í'; 0xEB -> 'Î'
                    0xEC -> 'Ï'; 0xED -> 'Ì'; 0xEE -> 'Ó'; 0xEF -> 'Ô'; 0xF0 -> '\uF8FF'; 0xF1 -> 'Ò'
                    0xF2 -> 'Ú'; 0xF3 -> 'Û'; 0xF4 -> 'Ù'; 0xF5 -> 'ı'; 0xF6 -> 'ˆ'; 0xF7 -> '˜'
                    0xF8 -> '¯'; 0xF9 -> '˘'; 0xFA -> '˙'; 0xFB -> '˚'; 0xFC -> '¸'; 0xFD -> '˝'
                    0xFE -> '˛'; 0xFF -> 'ˇ'
                    else -> v.toChar()
                },
            )
        }
        return sb.toString()
    }

    private fun readAscii(bytes: Bytes, off: Long, len: Int): String {
        val d = bytes.read(off, len)
        var n = 0
        while (n < d.size && d[n].toInt() != 0) n++
        return String(d, 0, n, Charsets.US_ASCII)
    }

    private fun u16(d: ByteArray, off: Int): Int =
        ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)

    private fun u32(d: ByteArray, off: Int): Long =
        ((d[off].toLong() and 0xFF) shl 24) or
            ((d[off + 1].toLong() and 0xFF) shl 16) or
            ((d[off + 2].toLong() and 0xFF) shl 8) or
            (d[off + 3].toLong() and 0xFF)
}