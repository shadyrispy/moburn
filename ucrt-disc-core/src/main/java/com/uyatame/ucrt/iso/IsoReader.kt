package com.uyatame.ucrt.iso

import com.uyatame.ucrt.burn.SectorReader
import java.io.IOException
import java.util.Calendar
import java.util.TimeZone

/**
 * 既存セッションの ISO9660 を読み、論理ツリー(古いファイルは extent 付き)を返す。
 * マルチセッションの追加刻録で、前のセッションのファイル位置を知るために使う。
 *
 * PVD の Rock Ridge 名を優先し、Rock Ridge が無ければ Joliet、それも無ければ ISO 名を使う。
 */
object IsoReader {
    private const val SECTOR = 2048
    private const val MAX_DEPTH = 64

    /**
     * PVD の「ボリュームサイズ」(ブロック数)。追記位置を決めるときに使う。
     * 読めない・ISO9660 でないときは 0。
     */
    fun volumeSectors(device: SectorReader, sessionStart: Long = 0): Long {
        if (device.blockSize != SECTOR) return 0
        val d = runCatching { device.read(sessionStart + 16, 1) }.getOrNull() ?: return 0
        if (d.size < 88 || String(d, 1, 5, Charsets.US_ASCII) != "CD001") return 0
        if ((d[0].toInt() and 0xFF) != 1) return 0
        return le32(d, 80)
    }

    fun read(device: SectorReader, sessionStart: Long): IsoDir {
        require(device.blockSize == SECTOR) { "ISO の読み込みは 2048 バイトセクターが必要です" }
        var pvd: ByteArray? = null
        var svd: ByteArray? = null
        for (i in 0 until 32) {
            val d = device.read(sessionStart + 16 + i, 1)
            if (String(d, 1, 5, Charsets.US_ASCII) != "CD001") {
                // 起動レコード(El Torito など)が先にあってもよいので、続きを探す
                continue
            }
            when (d[0].toInt() and 0xFF) {
                1 -> if (pvd == null) pvd = d
                2 -> if (svd == null && isJoliet(d)) svd = d
                255 -> break
            }
        }
        val primary = pvd ?: throw IOException("ISO9660 の PVD がありません")
        val rootRec = 156
        val rootExtent = le32(primary, rootRec + 2)
        val rootSize = le32(primary, rootRec + 10)

        // Rock Ridge の SP があるかをルートディレクトリの "." で確認する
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
        if (depth > MAX_DEPTH) throw IOException("ディレクトリが深すぎます")
        if (!visited.add(rootExtent)) throw IOException("ディレクトリが循環しています: LBA $rootExtent")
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
        if (sectors > 1_000_000) throw IOException("ディレクトリが大きすぎます: $size")
        val data = device.read(extent, sectors.toInt())
        var off = 0
        var rrName: String? = null
        var mtime = dir.modified
        while (off + 33 <= data.size) {
            val len = data[off].toInt() and 0xFF
            if (len == 0) {
                // 残りは 0 埋め。次のセクターへ
                off = ((off / SECTOR) + 1) * SECTOR
                continue
            }
            if (off + len > data.size || len < 34) {
                if (len == 0) break else throw IOException("壊れたディレクトリレコード: len=$len")
            }
            val xar = data[off + 1].toInt() and 0xFF
            if (xar != 0) throw IOException("拡張属性レコード付きの項目はまだ対応していません")
            val ext = le32(data, off + 2)
            val sz = le32(data, off + 10)
            val flags = data[off + 25].toInt() and 0xFF
            val nameLen = data[off + 32].toInt() and 0xFF
            if (33 + nameLen > len) throw IOException("壊れたファイル名: len=$len nameLen=$nameLen")
            val nameBytes = data.copyOfRange(off + 33, off + 33 + nameLen)
            val isoTime = decodeIso7(data, off + 18)
            val isDot = nameLen == 1 && (nameBytes[0].toInt() and 0xFF) == 0
            val isDotDot = nameLen == 1 && (nameBytes[0].toInt() and 0xFF) == 1

            var nm: String? = null
            var tf: Long? = null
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
                    parseSusp(data, suaStart, suaEnd, readCont, 0) { name, time ->
                        if (name != null) nm = name
                        if (time != null) tf = time
                    }
                }
            }

            if (isDot) {
                // ルートの "." には SP が入っている。名前は使わない
                if (tf != null) mtime = tf!! else if (isoTime != Long.MIN_VALUE) mtime = isoTime
                if (nm != null) rrName = nm
            } else if (!isDotDot) {
                val name = nm ?: if (joliet) {
                    String(nameBytes, Charsets.UTF_16BE)
                } else {
                    String(nameBytes, Charsets.US_ASCII).substringBefore(';').trimEnd('.')
                }
                if (name.isNotEmpty()) {
                    if ((flags and 0x80) != 0) {
                        throw IOException("4GB を超える複数 extent のファイルにはまだ対応していません: $name")
                    }
                    val mod = tf ?: isoTime.takeIf { it != Long.MIN_VALUE } ?: mtime
                    if ((flags and 0x02) != 0) {
                        val child = IsoDir(name, mod)
                        child.extent = ext
                        // 既存ディレクトリは新しいセッションで作り直す
                        child.isNew = true
                        dir.add(child)
                        if (ext > 0 && visited.add(ext)) {
                            parseDir(device, child, ext, sz, joliet, depth + 1, visited, suspSkip)
                        }
                    } else {
                        val file = IsoFile(name, mod, sz, source = null)
                        file.extent = ext
                        file.isNew = false
                        dir.add(file)
                    }
                }
            }
            off += len
        }
    }

    private fun parseSusp(
        data: ByteArray,
        start: Int,
        end: Int,
        readCont: (Long, Int, Int) -> ByteArray,
        depth: Int = 0,
        onEntry: (String?, Long?) -> Unit,
    ) {
        if (depth > 4) throw IOException("SUSP の継続が深すぎます")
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
                    // SUSP 1.12 の CE は 28 バイト。ブロック番号・位置・長さは
                    // それぞれ 8 バイトの both-endian (先に小端、次に大端) で並ぶ。
                    // 4 バイトと誤解すると、他のツールが付けた Rock Ridge を読めない。
                    if (len < 28) throw IOException("SUSP CE の長さが不正です($len)")
                    val block = le32(data, p + 4)
                    val offset = le32(data, p + 12).toInt()
                    val n = le32(data, p + 20).toInt()
                    if (block <= 0 || offset !in 0 until SECTOR || n <= 0 || n > 65535) {
                        throw IOException("SUSP CE の範囲が不正です(block=$block offset=$offset len=$n)")
                    }
                    val cont = readCont(block, offset, n)
                    parseSusp(cont, 0, cont.size, readCont, depth + 1, onEntry)
                }
                "SL", "CL", "PL", "RE" -> throw IOException("Rock Ridge の $sig はまだ対応していません")
            }
            p += len
        }
        if (nm.isNotEmpty()) onEntry(nm.toString(), null)
    }

    /** ルート "." の SP の LEN_SKP。Rock Ridge が無ければ null */
    private fun suspStartSkip(data: ByteArray): Int? {
        // ルート "." のレコードを探す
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
        if (extent <= 0) throw IOException("ルートディレクトリの位置が不正です: $extent")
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
        val offset = d[off + 6].toInt() // 15 分単位、符号付き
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