package com.uyatame.ucrt.iso

import com.uyatame.ucrt.burn.SectorReader
import java.io.IOException
import java.util.Calendar
import java.util.TimeZone

/**
 * 读取既有会话的 ISO9660，返回逻辑树（旧文件带 extent）。
 * 用于多会话追加刻录时了解前一个会话的文件位置。
 *
 * 优先使用 PVD 的 Rock Ridge 名，没有 Rock Ridge 时用 Joliet，再没有则用 ISO 名。
 */
object IsoReader {
    private const val SECTOR = 2048
    private const val MAX_DEPTH = 64

    /**
     * PVD 的「卷大小」（块数）。用于决定追加写入位置。
     * 无法读取或不是 ISO9660 时为 0。
     */
    fun volumeSectors(device: SectorReader, sessionStart: Long = 0): Long {
        if (device.blockSize != SECTOR) return 0
        val d = runCatching { device.read(sessionStart + 16, 1) }.getOrNull() ?: return 0
        if (d.size < 88 || String(d, 1, 5, Charsets.US_ASCII) != "CD001") return 0
        if ((d[0].toInt() and 0xFF) != 1) return 0
        return le32(d, 80)
    }

    fun read(device: SectorReader, sessionStart: Long): IsoDir {
        require(device.blockSize == SECTOR) { "reading ISO requires 2048-byte sectors" }
        var pvd: ByteArray? = null
        var svd: ByteArray? = null
        for (i in 0 until 32) {
            val d = device.read(sessionStart + 16 + i, 1)
            if (String(d, 1, 5, Charsets.US_ASCII) != "CD001") {
                // 前面也可以存在引导记录（如 El Torito），因此继续向后查找
                continue
            }
            when (d[0].toInt() and 0xFF) {
                1 -> if (pvd == null) pvd = d
                2 -> if (svd == null && isJoliet(d)) svd = d
                255 -> break
            }
        }
        val primary = pvd ?: throw IOException("ISO9660 PVD not found")
        val rootRec = 156
        val rootExtent = le32(primary, rootRec + 2)
        val rootSize = le32(primary, rootRec + 10)

        // 通过根目录的 "." 确认是否存在 Rock Ridge 的 SP
        val rootSector = readDirSector(device, rootExtent)
        val suspSkip = suspStartSkip(rootSector)

        if (suspSkip == null && svd != null) {
            val jolietExtent = le32(svd, rootRec + 2)
            val jolietSize = le32(svd, rootRec + 10)
            return parseTree(device, jolietExtent, jolietSize, joliet = true, depth = 0, visited = HashSet(), suspSkip = 0)
        }
        return parseTree(
            device, rootExtent, rootSize, joliet = false, depth = 0,
            visited = HashSet(), suspSkip = suspSkip ?: 0,
        )
    }

    private fun parseTree(
        device: SectorReader,
        rootExtent: Long,
        rootSize: Long,
        joliet: Boolean,
        depth: Int,
        visited: MutableSet<Long>,
        suspSkip: Int,
    ): IsoDir {
        if (depth > MAX_DEPTH) throw IOException("directory is too deep")
        if (!visited.add(rootExtent)) throw IOException("directory is cyclic: LBA $rootExtent")
        val root = IsoDir("", modifiedOf(device, rootExtent))
        root.extent = rootExtent
        parseDir(device, root, rootExtent, rootSize, joliet, depth, visited, suspSkip)
        return root
    }

    private fun parseDir(
        device: SectorReader,
        dir: IsoDir,
        extent: Long,
        size: Long,
        joliet: Boolean,
        depth: Int,
        visited: MutableSet<Long>,
        suspSkip: Int,
    ) {
        val sectors = if (size <= 0) 1 else (size + SECTOR - 1) / SECTOR
        if (sectors > 1_000_000) throw IOException("directory is too large: $size")
        val data = device.read(extent, sectors.toInt())
        var off = 0
        var rrName: String? = null
        var mtime = dir.modified
        var pending: PendingFile? = null
        while (off + 33 <= data.size) {
            val len = data[off].toInt() and 0xFF
            if (len == 0) {
                // 剩余部分是 0 填充。跳到下一个扇区
                off = ((off / SECTOR) + 1) * SECTOR
                continue
            }
            if (off + len > data.size || len < 34) {
                if (len == 0) break else throw IOException("corrupt directory record: len=$len")
            }
            val xar = data[off + 1].toInt() and 0xFF
            if (xar != 0) throw IOException("entries with extended attribute records are not supported yet")
            val ext = le32(data, off + 2)
            val sz = le32(data, off + 10)
            val flags = data[off + 25].toInt() and 0xFF
            val nameLen = data[off + 32].toInt() and 0xFF
            if (33 + nameLen > len) throw IOException("corrupt file name: len=$len nameLen=$nameLen")
            val nameBytes = data.copyOfRange(off + 33, off + 33 + nameLen)
            val isoTime = decodeIso7(data, off + 18)
            val isDot = nameLen == 1 && (nameBytes[0].toInt() and 0xFF) == 0
            val isDotDot = nameLen == 1 && (nameBytes[0].toInt() and 0xFF) == 1

            var nm: String? = null
            var tf: Long? = null
            var unsupportedRr: String? = null
            if (!joliet) {
                val sua = off + 33 + nameLen + (if (nameLen % 2 == 0) 1 else 0)
                val suaStart = sua + suspSkip
                val suaEnd = minOf(off + len, suaStart + 255)
                if (suaStart < suaEnd) {
                    val readCont: (Long, Int, Int) -> ByteArray = { block, offset, length ->
                        require(offset >= 0 && length >= 0 && length <= 65535)
                        val blocks = ((offset + length + SECTOR - 1) / SECTOR).coerceAtLeast(1)
                        val d = device.read(block, blocks)
                        d.copyOfRange(offset, offset + length)
                    }
                    parseSusp(
                        data, suaStart, suaEnd, readCont, 0,
                        onUnsupported = { unsupportedRr = it },
                    ) { name, time ->
                        if (name != null) nm = name
                        if (time != null) tf = time
                    }
                }
            }

            if (isDot) {
                // 根目录的 "." 中含有 SP。不使用其名称
                if (tf != null) mtime = tf!! else if (isoTime != Long.MIN_VALUE) mtime = isoTime
                if (nm != null) rrName = nm
            } else if (!isDotDot) {
                val name = nm ?: if (joliet) {
                    String(nameBytes, Charsets.UTF_16BE)
                } else {
                    String(nameBytes, Charsets.US_ASCII).substringBefore(';').trimEnd('.')
                }
                if (name.isNotEmpty()) {
                    val mod = tf ?: isoTime.takeIf { it != Long.MIN_VALUE } ?: mtime
                    if ((flags and 0x80) != 0) {
                        if ((flags and 0x02) != 0) {
                            throw IOException("multi-extent directories are not supported: $name")
                        }
                        val current = pending
                        if (current == null) {
                            pending = PendingFile(name, mod, ext, sz)
                        } else {
                            if (current.name != name) {
                                throw IOException("multi-extent file name changed: ${current.name} -> $name")
                            }
                            current.add(ext, sz)
                        }
                    } else {
                        val current = pending
                        if (current != null) {
                            if (current.name != name) {
                                throw IOException("multi-extent file name changed: ${current.name} -> $name")
                            }
                            current.add(ext, sz)
                            val file = IsoFile(current.name, current.modified, current.size, source = null)
                            file.extent = current.extents.first().lba
                            file.extents = current.extents.toList()
                            file.isNew = false
                            dir.add(file)
                            pending = null
                        } else if ((flags and 0x02) != 0) {
                            val child = IsoDir(name, mod)
                            child.extent = ext
                            // 既有目录在新会话中重建
                            child.isNew = true
                            dir.add(child)
                            if (ext > 0 && visited.add(ext)) {
                                parseDir(device, child, ext, sz, joliet, depth + 1, visited, suspSkip)
                            }
                        } else {
                            val file = IsoFile(name, mod, sz, source = null)
                            file.extent = ext
                            file.isNew = false
                            file.readError = unsupportedRr
                            dir.add(file)
                        }
                    }
                }
            }
            off += len
        }
        if (pending != null) {
            throw IOException("incomplete multi-extent file: ${pending!!.name}")
        }
    }

    private class PendingFile(
        val name: String,
        val modified: Long,
        firstExtent: Long,
        firstSize: Long,
    ) {
        val extents = ArrayList<FileExtent>()
        var size: Long = 0

        init { add(firstExtent, firstSize) }

        fun add(extent: Long, length: Long) {
            extents += FileExtent(extent, length)
            size += length
        }
    }

    private fun parseSusp(
        data: ByteArray,
        start: Int,
        end: Int,
        readCont: (Long, Int, Int) -> ByteArray,
        depth: Int = 0,
        onUnsupported: (String) -> Unit = {},
        onEntry: (String?, Long?) -> Unit,
    ) {
        if (depth > 4) throw IOException("SUSP continuation is too deep")
        var p = start
        val nm = StringBuilder()
        var nmFlags = 0
        while (p + 4 <= end) {
            val sig = String(data, p, 2, Charsets.US_ASCII)
            val len = data[p + 2].toInt() and 0xFF
            if (len < 4 || p + len > end) break
            when (sig) {
                "NM" -> {
                    if (len >= 5) {
                        nmFlags = data[p + 4].toInt() and 0xFF
                        if (nmFlags and 0x01 == 0) nm.setLength(0)
                        nm.append(String(data, p + 5, len - 5, Charsets.UTF_8))
                    }
                }
                "TF" -> {
                    if (len >= 12) {
                        val flags = data[p + 4].toInt() and 0xFF
                        val longForm = (flags and 0x80) != 0
                        val tsLen = if (longForm) 17 else 7
                        var q = p + 5
                        var mod: Long? = null
                        for (bit in 0..6) {
                            if ((flags and (1 shl bit)) != 0) {
                                if (q + tsLen > p + len) break
                                val t = if (longForm) decodeIso17(data, q) else decodeIso7(data, q)
                                if (bit == 1 && t != Long.MIN_VALUE) mod = t
                                q += tsLen
                            }
                        }
                        if (mod != null) onEntry(null, mod)
                    }
                }
                "SP" -> Unit
                "CE" -> {
                    // SUSP 1.12 的 CE 是 28 字节。块号、位置、长度
                    // 各以 8 字节的 both-endian（先小端、后大端）排列。
                    // 若误解为 4 字节，就读不了其他工具附加的 Rock Ridge。
                    if (len < 28) throw IOException("invalid SUSP CE length ($len)")
                    val block = le32(data, p + 4)
                    val offset = le32(data, p + 12).toInt()
                    val n = le32(data, p + 20).toInt()
                    if (block <= 0 || offset !in 0 until SECTOR || n <= 0 || n > 65535) {
                        throw IOException("invalid SUSP CE range (block=$block offset=$offset len=$n)")
                    }
                    val cont = readCont(block, offset, n)
                    parseSusp(
                        cont, 0, cont.size, readCont, depth + 1,
                        onUnsupported = onUnsupported,
                        onEntry = onEntry,
                    )
                }
                "SL", "CL", "PL", "RE" -> onUnsupported("Rock Ridge $sig is not supported")
            }
            p += len
        }
        if (nm.isNotEmpty()) onEntry(nm.toString(), null)
    }

    /** 根目录 "." 的 SP 的 LEN_SKP。没有 Rock Ridge 时为 null */
    private fun suspStartSkip(data: ByteArray): Int? {
        // 查找根目录 "." 的记录
        var off = 0
        while (off + 34 <= data.size) {
            val len = data[off].toInt() and 0xFF
            if (len == 0) break
            if (len < 34) break
            val nameLen = data[off + 32].toInt() and 0xFF
            if (nameLen == 1 && data[off + 33].toInt() == 0) {
                val sua = off + 33 + nameLen + (if (nameLen % 2 == 0) 1 else 0)
                val ok = sua + 7 <= data.size &&
                    data[sua].toInt() == 'S'.code &&
                    data[sua + 1].toInt() == 'P'.code &&
                    data[sua + 2].toInt() == 7 &&
                    (data[sua + 4].toInt() and 0xFF) == 0xBE &&
                    (data[sua + 5].toInt() and 0xFF) == 0xEF
                return if (ok) data[sua + 6].toInt() and 0xFF else null
            }
            off += len
        }
        return null
    }

    private fun readDirSector(device: SectorReader, extent: Long): ByteArray {
        if (extent <= 0) throw IOException("invalid root directory position: $extent")
        return device.read(extent, 1)
    }

    private fun modifiedOf(device: SectorReader, extent: Long): Long = runCatching {
        val d = device.read(extent, 1)
        var off = 0
        while (off + 34 <= d.size) {
            val len = d[off].toInt() and 0xFF
            if (len == 0 || len < 34) break
            val nameLen = d[off + 32].toInt() and 0xFF
            if (nameLen == 1 && d[off + 33].toInt() == 0) {
                val t = decodeIso7(d, off + 18)
                return@runCatching if (t == Long.MIN_VALUE) 0L else t
            }
            off += len
        }
        0L
    }.getOrDefault(0L)

    private fun decodeIso17(d: ByteArray, off: Int): Long {
        if (off + 17 > d.size) return Long.MIN_VALUE
        val text = String(d, off, 16, Charsets.US_ASCII)
        if (!text.matches(Regex("\\d{16}"))) return Long.MIN_VALUE
        val year = text.substring(0, 4).toIntOrNull() ?: return Long.MIN_VALUE
        val month = text.substring(4, 6).toIntOrNull() ?: return Long.MIN_VALUE
        val day = text.substring(6, 8).toIntOrNull() ?: return Long.MIN_VALUE
        if (month !in 1..12 || day !in 1..31) return Long.MIN_VALUE
        val offset = d[off + 16].toInt()
        return runCatching {
            val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(
                    year, month - 1, day,
                    text.substring(8, 10).toInt(), text.substring(10, 12).toInt(), text.substring(12, 14).toInt(),
                )
            }
            c.timeInMillis / 1000 - offset * 15L * 60L
        }.getOrDefault(Long.MIN_VALUE)
    }

    private fun decodeIso7(d: ByteArray, off: Int): Long {
        if (off + 7 > d.size) return Long.MIN_VALUE
        val year = (d[off].toInt() and 0xFF) + 1900
        val month = d[off + 1].toInt() and 0xFF
        val day = d[off + 2].toInt() and 0xFF
        if (month !in 1..12 || day !in 1..31) return Long.MIN_VALUE
        val hour = d[off + 3].toInt() and 0xFF
        val min = d[off + 4].toInt() and 0xFF
        val sec = d[off + 5].toInt() and 0xFF
        val offset = d[off + 6].toInt() // 以 15 分钟为单位，带符号
        return runCatching {
            val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(year, month - 1, day, hour, min, sec)
            }
            c.timeInMillis / 1000 - offset * 15L * 60L
        }.getOrDefault(Long.MIN_VALUE)
    }

    private fun be32(d: ByteArray, off: Int): Long =
        ((d[off].toLong() and 0xFF) shl 24) or
            ((d[off + 1].toLong() and 0xFF) shl 16) or
            ((d[off + 2].toLong() and 0xFF) shl 8) or
            (d[off + 3].toLong() and 0xFF)

    private fun le32(d: ByteArray, off: Int): Long =
        ((d[off].toLong() and 0xFF)) or
            ((d[off + 1].toLong() and 0xFF) shl 8) or
            ((d[off + 2].toLong() and 0xFF) shl 16) or
            ((d[off + 3].toLong() and 0xFF) shl 24)

    private fun isJoliet(d: ByteArray): Boolean =
        d.size > 91 && d[88].toInt() == '%'.code && d[89].toInt() == '/'.code &&
            (d[90].toInt() == 'E'.code || d[90].toInt() == '@'.code || d[90].toInt() == 'C'.code)
}