package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.SectorReader
import com.uyatame.ucrt.iso.FileExtent
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import java.io.IOException
import java.nio.charset.Charset

/**
 * UDF (Universal Disk Format) 的读取。
 *
 * 把 Windows「Live File System」或 macOS 生成的纯 UDF 盘，
 * 以与 ISO9660 相同的 [IsoDir]/[IsoFile] 形式返回。只读。
 *
 * 支持:
 * - UDF 1.02 / 1.50 / 2.00 / 2.01 的 Physical Partition
 * - UDF 2.00/2.01 的 Virtual Partition (VAT)
 * - UDF 2.50/2.60 的 Metadata Partition
 * - short_ad / long_ad / extended_ad / embedded data
 * - 碎片化的文件（多个 extent）
 *
 * 不支持:
 * - UDF 1.50 旧式 VAT
 * - 加密、压缩、symlink 的解析
 */
object UdfReader {
    private const val SECTOR = 2048
    private const val MAX_DIR_DEPTH = 64
    private const val MAX_DIR_BYTES = 32L * 1024 * 1024
    private const val MAX_AD_BYTES = 4L * 1024 * 1024

    private val ASCII: Charset = Charsets.US_ASCII

    private class Partition(val number: Int, val start: Long, val length: Long)

    private sealed class BlockMap {
        class Physical(val start: Long, val length: Long) : BlockMap()
        class Virtual(
            val start: Long,
            val length: Long,
            val partitionNumber: Int,
            val vat: LongArray,
        ) : BlockMap()
        class Metadata(val file: MetadataFile) : BlockMap()
    }

    /** UDF 2.50/2.60 Metadata Partition 的内容（元数据文件） */
    private class MetadataFile(
        val extents: List<FileExtent>,
        val size: Long,
        val device: SectorReader,
        val embedded: ByteArray? = null,
    ) {
        fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || offset + length > size) {
                throw IOException("UDF: metadata read position out of range ($offset+$length > $size)")
            }
            if (embedded != null) {
                return embedded.copyOfRange(offset.toInt(), (offset + length).toInt())
            }
            val out = ByteArray(length)
            var done = 0
            var off = offset
            for (e in extents) {
                if (done >= length) break
                if (off >= e.length) {
                    off -= e.length
                    continue
                }
                val n = minOf(length - done, (e.length - off).toInt())
                if (!e.zeroFill) {
                    val lba = e.lba + off / SECTOR
                    val inBlock = (off % SECTOR).toInt()
                    val blocks = ((inBlock + n + SECTOR - 1) / SECTOR)
                    val data = device.read(lba, blocks)
                    data.copyInto(out, done, inBlock, inBlock + n)
                }
                done += n
                off += n
            }
            if (done < length) throw IOException("UDF: metadata data is incomplete")
            return out
        }
    }

    private class Icb(
        /** 物理 LBA（查找 VAT 时用）。metadata 内则为 -1 */
        val lba: Long,
        /** 用于已访问判定的 (partition, block) 键 */
        val key: Long,
        val partition: Int,
        val block: Long,
        val fileType: Int,
        val infoLength: Long,
        val allocationType: Int,
        val allocationDescriptors: ByteArray,
    )

    /** 16 字节的 long_ad */
    private class LongAd(val length: Long, val block: Long, val partition: Int)

    private class Context(
        val device: SectorReader,
        val capacity: Long,
        val partitions: Map<Int, Partition>,
        val maps: Map<Int, BlockMap>,
    ) {
        fun resolve(partition: Int, block: Long): Long {
            val map = maps[partition]
                ?: throw IOException("UDF: no map for partition $partition")
            return when (map) {
                is BlockMap.Physical -> {
                    if (block < 0 || block >= map.length) {
                        throw IOException("UDF: block $block is outside the partition")
                    }
                    map.start + block
                }
                is BlockMap.Virtual -> {
                    if (block < 0 || block >= map.length || block >= map.vat.size) {
                        throw IOException("UDF: virtual block $block is out of range")
                    }
                    val physical = map.vat[block.toInt()]
                    if (physical == 0xFFFF_FFFFL) {
                        throw IOException("UDF: virtual block $block is unallocated")
                    }
                    map.start + physical
                }
                is BlockMap.Metadata -> throw IOException("UDF: metadata cannot be represented as an LBA")
            }
        }

        fun readBytes(partition: Int, block: Long, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            val map = maps[partition]
                ?: throw IOException("UDF: no map for partition $partition")
            return when (map) {
                is BlockMap.Physical, is BlockMap.Virtual -> {
                    val lba = resolve(partition, block)
                    val blocks = (length + SECTOR - 1) / SECTOR
                    device.read(lba, blocks).copyOf(length)
                }
                is BlockMap.Metadata -> map.file.read(block * SECTOR, length)
            }
        }

        fun readSector(partition: Int, block: Long): ByteArray = readBytes(partition, block, SECTOR)
    }

    fun isUdf(device: SectorReader): Boolean = version(device) != null

    /** 从卷识别序列返回 UDF 的版本。不是 UDF 则返回 null */
    fun version(device: SectorReader): String? {
        val data = runCatching { device.read(16, 32) }.getOrNull() ?: return null
        var nsr: String? = null
        for (i in 0 until 32) {
            val off = i * SECTOR
            if (off + 6 > data.size) break
            when (String(data, off + 1, 5, ASCII)) {
                "BEA01", "TEA01" -> Unit
                "NSR02" -> nsr = "1.02/1.50"
                "NSR03" -> nsr = "2.00+"
                "CD001", "CDW02", "BOOT2" -> Unit
                else -> if (i > 0) break
            }
        }
        return nsr
    }

    /**
     * 用于显示的 UDF 版本（例: "2.01"）。仅凭 VRS 只能分辨 1.02/1.50 或 2.00 以上，
     * 所以要看 LVD 的 Domain Identifier 中的 UDF Revision。
     */
    fun detect(device: SectorReader, capacitySectors: Long): String? {
        val nsr = version(device) ?: return null
        return runCatching {
            val avdp = findAvdp(device, capacitySectors)
            val lvd = readVolumeDescriptors(device, avdp).second ?: return@runCatching nsr
            if (lvd.size < 242) return@runCatching nsr
            val ident = String(lvd, 217, 23, ASCII).trimEnd('\u0000', ' ')
            if (ident != "*OSTA UDF Compliant") return@runCatching nsr
            val minor = lvd[240].toInt() and 0xFF
            val major = lvd[241].toInt() and 0xFF
            if (major !in 1..2) nsr else "%X.%02X".format(major, minor)
        }.getOrDefault(nsr)
    }

    /**
     * 读取 UDF 的目录树。[lastRecordedLba] 是查找 VAT 的线索
     * （已写入的最后一个块）。0 以下时从容量末尾开始查找。
     */
    fun read(
        device: SectorReader,
        lastRecordedLba: Long,
        capacitySectors: Long,
        logger: (String) -> Unit = {},
        warnings: MutableList<String> = ArrayList(),
    ): IsoDir {
        require(device.blockSize == SECTOR) { "UDF reading requires 2048-byte sectors" }
        if (capacitySectors <= 0) throw IOException("UDF: disc capacity is unknown")

        val avdp = findAvdp(device, capacitySectors)
        val (partitionDescriptors, lvd) = readVolumeDescriptors(device, avdp)
        if (lvd == null) throw IOException("UDF: Logical Volume Descriptor not found")

        val partitions = partitionDescriptors.associateBy { it.number }
        val maps = parsePartitionMaps(device, lvd, partitions)
        if (maps.isEmpty()) throw IOException("UDF: partition map not found")

        var ctx = Context(device, capacitySectors, partitions, maps)
        // 存在 Virtual Partition 时读取 VAT
        val virtualMap = maps.values.filterIsInstance<BlockMap.Virtual>().firstOrNull()
        if (virtualMap != null) {
            val vatPartition = partitions[virtualMap.partitionNumber]
            val vat = loadVat(device, lastRecordedLba, capacitySectors, vatPartition, partitions, logger)
            val vatStart = virtualMap.start
            val withVat = maps.mapValues { (_, m) ->
                if (m is BlockMap.Virtual) BlockMap.Virtual(vatStart, m.length, m.partitionNumber, vat) else m
            }
            ctx = Context(device, capacitySectors, partitions, withVat)
        }

        val fsdAd = longAd(lvd, 248)
        val fsd = ctx.readSector(fsdAd.partition, fsdAd.block)
        if (tagId(fsd) != 256) {
            throw IOException("UDF: File Set Descriptor not found (tag=${tagId(fsd)}, part=${fsdAd.partition}, block=${fsdAd.block})")
        }

        val rootAd = longAd(fsd, 400)
        val rootIcb = readIcb(ctx, rootAd.partition, rootAd.block)

        val root = IsoDir("")
        root.isNew = false
        val visited = HashSet<Long>()
        readDirectory(ctx, rootIcb, root, 0, visited, warnings)
        return root
    }

    // ---- Volume Recognition / AVDP / VDS ----

    private class Avdp(val mainVdsLocation: Long, val mainVdsLength: Long)

    private fun findAvdp(device: SectorReader, capacity: Long): Avdp {
        val candidates = listOf(256L, 512L, capacity - 256, capacity - 1, capacity - 2)
            .filter { it in 0 until capacity }
            .distinct()
        for (lba in candidates) {
            val d = runCatching { readSector(device, lba) }.getOrNull() ?: continue
            if (tagId(d) != 2) continue
            val len = u32(d, 16)
            val loc = u32(d, 20)
            if (len <= 0 || loc <= 0 || loc >= capacity) continue
            return Avdp(loc, len)
        }
        throw IOException("UDF: Anchor Volume Descriptor Pointer not found")
    }

    private fun readVolumeDescriptors(
        device: SectorReader,
        avdp: Avdp,
    ): Pair<List<Partition>, ByteArray?> {
        val partitions = ArrayList<Partition>()
        var lvd: ByteArray? = null
        val end = (avdp.mainVdsLocation + (avdp.mainVdsLength + SECTOR - 1) / SECTOR)
            .coerceAtMost(avdp.mainVdsLocation + 4096)
        var lba = avdp.mainVdsLocation
        var count = 0
        while (lba < end && count++ < 4096) {
            val d = runCatching { readSector(device, lba) }.getOrNull() ?: break
            when (tagId(d)) {
                5 -> {
                    val number = u16(d, 22)
                    val start = u32(d, 188)
                    val length = u32(d, 192)
                    partitions.add(Partition(number, start, length))
                }
                6 -> if (lvd == null) lvd = d
                8 -> break
            }
            lba++
        }
        return partitions to lvd
    }

    private fun parsePartitionMaps(
        device: SectorReader,
        lvd: ByteArray,
        partitions: Map<Int, Partition>,
    ): Map<Int, BlockMap> {
        val blockSize = u32(lvd, 212)
        if (blockSize != SECTOR.toLong()) {
            throw IOException("UDF: logical block size $blockSize is not supported")
        }
        val mapLen = u32(lvd, 264).toInt()
        val mapCount = u32(lvd, 268).toInt()
        if (mapLen <= 0 || mapLen > 4096 || mapCount <= 0 || mapCount > 64) {
            throw IOException("UDF: invalid partition map (len=$mapLen count=$mapCount)")
        }
        val maps = LinkedHashMap<Int, BlockMap>()
        var off = 440
        var index = 0
        while (index < mapCount && off + 2 <= lvd.size && off < 440 + mapLen) {
            val type = lvd[off].toInt() and 0xFF
            val len = lvd[off + 1].toInt() and 0xFF
            if (len < 2 || off + len > lvd.size) break
            when (type) {
                1 -> {
                    if (len < 6) throw IOException("UDF: Type 1 partition map is too short ($len)")
                    val pnum = u16(lvd, off + 4)
                    val p = partitions[pnum]
                        ?: throw IOException("UDF: partition $pnum not found")
                    maps[index] = BlockMap.Physical(p.start, p.length)
                }
                2 -> {
                    if (len < 64) throw IOException("UDF: Type 2 partition map is too short ($len)")
                    val ident = String(lvd, off + 4, 32, ASCII).trimEnd('\u0000', ' ')
                    val pnum = u16(lvd, off + 38)
                    val p = partitions[pnum]
                        ?: throw IOException("UDF: partition $pnum not found")
                    if ("Virtual Partition" in ident) {
                        // VAT 之后读取。这里只记住位置
                        maps[index] = BlockMap.Virtual(p.start, p.length, pnum, LongArray(0))
                    } else if ("Metadata Partition" in ident) {
                        val location = u32(lvd, off + 40)
                        maps[index] = BlockMap.Metadata(readMetadataFile(device, p, location, partitions))
                    } else {
                        throw IOException("UDF: unsupported virtual partition ($ident)")
                    }
                }
                else -> throw IOException("UDF: unsupported partition map type=$type")
            }
            off += len
            index++
        }
        return maps
    }

    private fun readMetadataFile(
        device: SectorReader,
        partition: Partition,
        location: Long,
        partitions: Map<Int, Partition>,
    ): MetadataFile {
        val lba = partition.start + location
        val first = readSector(device, lba)
        val icb = parseIcbChunk(first, 0, lba, 0, device, partitions)
        if (icb.allocationType == 3) {
            return MetadataFile(emptyList(), icb.infoLength, device, icb.allocationDescriptors)
        }
        val raw = parseRawExtents(icb) { part, block, length ->
            val p = partitions[part]
                ?: throw IOException("UDF: partition $part for metadata file not found")
            if (block < 0 || block >= p.length) {
                throw IOException("UDF: metadata file block $block is out of range")
            }
            val start = p.start + block
            device.read(start, (length + SECTOR - 1) / SECTOR).copyOf(length)
        }
        val extents = raw.map {
            val p = partitions[it.partition]
                ?: throw IOException("UDF: partition ${it.partition} for metadata file not found")
            FileExtent(p.start + it.block, it.length, it.zeroFill)
        }
        return MetadataFile(extents, icb.infoLength, device)
    }

    // ---- VAT ----

    private fun loadVat(
        device: SectorReader,
        lastRecordedLba: Long,
        capacity: Long,
        vatPartition: Partition?,
        partitions: Map<Int, Partition>,
        logger: (String) -> Unit,
    ): LongArray {
        // VAT inode 位于「已写入的最后」或「分区的最后」。
        // 若分区末端在磁盘容量之前，只从 capacity-1 向前回溯 4096 个扇区
        // 有时会找不到。
        val starts = LinkedHashSet<Long>()
        if (lastRecordedLba in 0 until capacity) starts += lastRecordedLba
        if (vatPartition != null && vatPartition.length > 0) {
            val end = (vatPartition.start + vatPartition.length - 1).coerceIn(0, capacity - 1)
            starts += end
        }
        // 有些驱动器读取读出区（lead-out）之后会失败。先试着读稍靠前的位置。
        starts += (capacity - 1 - 512).coerceAtLeast(0)
        starts += capacity - 1
        starts += (capacity - 1 - 2048).coerceAtLeast(0)
        logger(
            "UDF VAT: lastRecorded=$lastRecordedLba partition=$vatPartition capacity=$capacity " +
                "candidates=$starts",
        )
        var icb: Icb? = null
        val diagnostics = StringBuilder()
        for (start in starts) {
            icb = findVatIcb(device, start, capacity, partitions, logger, diagnostics)
            if (icb != null) {
                logger("UDF VAT: found at LBA ${icb.lba} (scanned from $start)")
                break
            }
        }
        if (icb == null) {
            throw IOException(
                "UDF: VAT (Virtual Allocation Table) not found " +
                    "(last=$lastRecordedLba capacity=$capacity; $diagnostics)",
            )
        }
        val data = readIcbDataRaw(icb) { partition, block, length ->
            val p = partitions[partition]
                ?: throw IOException("UDF: partition $partition for VAT not found")
            if (block < 0 || block >= p.length) {
                throw IOException("UDF: VAT block $block is outside the partition")
            }
            val lba = p.start + block
            device.read(lba, (length + SECTOR - 1) / SECTOR).copyOf(length)
        }
        if (data.size < 2) throw IOException("UDF: VAT is too short")
        val headerLen = u16(data, 0).toInt()
        if (headerLen < 0 || headerLen >= data.size) {
            throw IOException("UDF: invalid VAT header length ($headerLen)")
        }
        val count = (data.size - headerLen) / 4
        val vat = LongArray(count)
        for (i in 0 until count) vat[i] = u32(data, headerLen + i * 4)
        return vat
    }

    private fun findVatIcb(
        device: SectorReader,
        startLba: Long,
        capacity: Long,
        partitions: Map<Int, Partition>,
        logger: (String) -> Unit,
        diagnostics: StringBuilder,
    ): Icb? {
        if (startLba < 0 || startLba >= capacity) return null
        var end = startLba
        var scanned = 0L
        var fileEntries = 0
        var readFailures = 0
        val types = HashMap<Int, Int>()
        while (end >= 0 && scanned < 4096) {
            val count = minOf(64L, end + 1).toInt()
            val base = end - count + 1
            val data = try {
                device.read(base, count)
            } catch (e: Throwable) {
                readFailures++
                if (readFailures == 1) {
                    logger("UDF VAT: read failed at $base+$count: ${e.message}")
                }
                if (readFailures >= 16) {
                    val summary = "start=$startLba readFailures=$readFailures (read-error limit)"
                    logger("UDF VAT scan: $summary")
                    diagnostics.append(summary).append("; ")
                    return null
                }
                // 逐个扇区避开读出区等读不了的末尾
                if (count > 1) {
                    end = base - 1
                    scanned += 1
                    continue
                }
                end--
                scanned++
                continue
            }
            for (i in count - 1 downTo 0) {
                val off = i * SECTOR
                val tag = u16(data, off)
                if (tag != 261 && tag != 266) continue
                fileEntries++
                val fileType = data[off + 16 + 11].toInt() and 0xFF
                types[fileType] = (types[fileType] ?: 0) + 1
                if (fileType != 248) continue
                return runCatching { parseIcbChunk(data, off, base + i, 0, device, partitions) }.getOrNull()
            }
            end = base - 1
            scanned += count
        }
        val summary = "start=$startLba scanned=$scanned FE=$fileEntries readFailures=$readFailures " +
            "types=${types.mapKeys { "0x%02X".format(it.key) }}"
        logger("UDF VAT scan: $summary")
        diagnostics.append(summary).append("; ")
        return null
    }

    // ---- ICB ----

    private class RawExtent(
        val partition: Int,
        val block: Long,
        val length: Long,
        val zeroFill: Boolean,
    )

    private class IcbFields(
        val fileType: Int,
        val infoLength: Long,
        val allocationType: Int,
        val ea: Long,
        val adLen: Long,
        val adOff: Long,
    )

    private fun icbFields(first: ByteArray, off: Int): IcbFields {
        val tag = u16(first, off)
        if (tag != 261 && tag != 266) {
            throw IOException("UDF: invalid ICB tag (tag=$tag)")
        }

        val fileType = first[off + 16 + 11].toInt() and 0xFF
        val allocType = u16(first, off + 16 + 18) and 0x03
        val infoLength = u64(first, off + 56)
        val ea = if (tag == 266) u32(first, off + 208) else u32(first, off + 168)
        val adLen = if (tag == 266) u32(first, off + 212) else u32(first, off + 172)
        val adOff = (if (tag == 266) 216 else 176) + ea
        if (ea > MAX_AD_BYTES || adLen > MAX_AD_BYTES || adOff > MAX_AD_BYTES) {
            throw IOException("UDF: ICB attributes/AD too large (ea=$ea ad=$adLen)")
        }
        return IcbFields(fileType, infoLength, allocType, ea, adLen, adOff)
    }

    private fun readIcb(ctx: Context, partition: Int, block: Long): Icb {
        val first = ctx.readSector(partition, block)
        val f = icbFields(first, 0)
        val need = (f.adOff + f.adLen).toInt()
        val data = if (need <= SECTOR) first else ctx.readBytes(partition, block, need)
        val ad = if (f.adLen <= 0) ByteArray(0) else
            data.copyOfRange(f.adOff.toInt(), (f.adOff + f.adLen).toInt())
        val key = (partition.toLong() shl 32) or (block and 0xFFFF_FFFFL)
        val lba = when (ctx.maps[partition]) {
            is BlockMap.Physical, is BlockMap.Virtual -> ctx.resolve(partition, block)
            else -> -1L
        }
        return Icb(lba, key, partition, block, f.fileType, f.infoLength, f.allocationType, ad)
    }

    /** 像 VAT 探索那样，从预先读好的块构造 ICB */
    private fun parseIcbChunk(
        first: ByteArray,
        off: Int,
        lba: Long,
        partition: Int,
        device: SectorReader,
        partitions: Map<Int, Partition>,
    ): Icb {
        val f = icbFields(first, off)
        val need = (f.adOff + f.adLen).toInt()
        val fits = off + need <= first.size
        val data = if (fits) first else {
            device.read(lba, (need + SECTOR - 1) / SECTOR)
        }
        val base = if (fits) off else 0
        val ad = if (f.adLen <= 0) ByteArray(0) else
            data.copyOfRange(base + f.adOff.toInt(), base + (f.adOff + f.adLen).toInt())
        return Icb(lba, lba, partition, lba, f.fileType, f.infoLength, f.allocationType, ad)
    }

    private fun readIcbData(ctx: Context, icb: Icb): ByteArray =
        readIcbDataRaw(icb) { partition, block, length -> ctx.readBytes(partition, block, length) }

    private fun readIcbDataRaw(
        icb: Icb,
        readBytes: (Int, Long, Int) -> ByteArray,
    ): ByteArray {
        if (icb.infoLength > MAX_DIR_BYTES) {
            throw IOException("UDF: metadata too large (${icb.infoLength} bytes)")
        }
        val size = icb.infoLength.toInt()
        if (icb.allocationType == 3) {
            return icb.allocationDescriptors.copyOf(minOf(size, icb.allocationDescriptors.size))
        }
        val out = ByteArray(size)
        var pos = 0
        for (e in parseRawExtents(icb, readBytes)) {
            if (pos >= size) break
            val n = minOf(size - pos, e.length.toInt())
            if (n <= 0) continue
            if (!e.zeroFill) {
                val data = readBytes(e.partition, e.block, n)
                data.copyInto(out, pos, 0, n)
            }
            pos += n
        }
        if (pos < size) throw IOException("UDF: data is incomplete (${icb.block}, $pos/$size)")
        return out
    }

    private fun parseRawExtents(
        icb: Icb,
        readBytes: (Int, Long, Int) -> ByteArray,
    ): List<RawExtent> {
        if (icb.allocationType == 3) return emptyList()
        val out = ArrayList<RawExtent>()
        var ad = icb.allocationDescriptors
        var pos = 0
        var guard = 0
        while (pos < ad.size && guard++ < 10000) {
            val rawLen = u32(ad, pos)
            val flags = (rawLen ushr 30).toInt()
            val len = rawLen and 0x3FFF_FFFFL
            val size = when (icb.allocationType) {
                0 -> 8
                1 -> 16
                2 -> 20
                else -> throw IOException("UDF: unsupported AD format ${icb.allocationType}")
            }
            if (pos + size > ad.size) break
            if (len <= 0) {
                pos += size
                continue
            }
            val block: Long
            val partition: Int
            when (icb.allocationType) {
                0 -> {
                    block = u32(ad, pos + 4)
                    partition = icb.partition
                }
                1 -> {
                    block = u32(ad, pos + 4)
                    partition = u16(ad, pos + 8)
                }
                else -> {
                    block = u32(ad, pos + 12)
                    partition = u16(ad, pos + 16)
                }
            }
            if (flags == 3) {
                if (len > MAX_AD_BYTES) throw IOException("UDF: AD continuation too large")
                // ECMA-167 4/14.5: 后续 allocation extent 以 AED (tag 258) 开头，
                // 数组从 +0x18 开始，长度在 +0x14；也兼容直接放裸 AD 的镜像。
                val chunk = readBytes(partition, block, SECTOR)
                ad = if (chunk.size >= 24 && u16(chunk, 0) == 258) {
                    val adLen = u32(chunk, 0x14).toInt()
                    if (adLen < 0 || 0x18 + adLen > chunk.size) {
                        throw IOException("UDF: invalid AED length $adLen")
                    }
                    chunk.copyOfRange(0x18, 0x18 + adLen)
                } else {
                    chunk
                }
                pos = 0
                continue
            }
            out.add(RawExtent(partition, block, len, flags == 1 || flags == 2))
            pos += size
        }
        return out
    }

    private fun fileExtents(ctx: Context, icb: Icb): List<FileExtent> {
        val raw = parseRawExtents(icb) { p, b, len -> ctx.readBytes(p, b, len) }
        return raw.map {
            when (ctx.maps[it.partition]) {
                is BlockMap.Physical, is BlockMap.Virtual ->
                    FileExtent(ctx.resolve(it.partition, it.block), it.length, it.zeroFill)
                else -> throw IOException("UDF: file data inside metadata partition is not supported")
            }
        }
    }

    // ---- directory ----

    private fun readDirectory(
        ctx: Context,
        icb: Icb,
        dir: IsoDir,
        depth: Int,
        visited: MutableSet<Long>,
        warnings: MutableList<String>,
    ) {
        if (depth > MAX_DIR_DEPTH) return
        if (!visited.add(icb.key)) return
        val data = readIcbData(ctx, icb)
        var off = 0
        while (off + 38 <= data.size) {
            if (tagId(data, off) != 257) {
                off += 4
                continue
            }
            val characteristics = data[off + 18].toInt() and 0xFF
            if ((characteristics and 0x0C) != 0) { // parent / deleted
                off += fidStep(data, off)
                continue
            }
            val nameLen = data[off + 19].toInt() and 0xFF
            val implLen = u16(data, off + 36)
            val step = fidStep(data, off)
            if (step <= 0 || off + step > data.size) break
            if (nameLen > 0) {
                val name = decodeName(data, off + 38 + implLen, nameLen)
                if (name.isNotEmpty()) {
                    val block = u32(data, off + 24)
                    val part = u16(data, off + 28)
                    runCatching {
                        val child = readIcb(ctx, part, block)
                        when (child.fileType) {
                            4 -> {
                                val d = IsoDir(name)
                                d.isNew = false
                                dir.add(d)
                                readDirectory(ctx, child, d, depth + 1, visited, warnings)
                            }
                            5 -> {
                                val f = IsoFile(name, 0, child.infoLength, null)
                                f.isNew = false
                                if (child.allocationType == 3) {
                                    f.embedded = child.allocationDescriptors.copyOf(
                                        minOf(child.infoLength, child.allocationDescriptors.size.toLong()).toInt(),
                                    )
                                } else {
                                    val ex = fileExtents(ctx, child)
                                    f.extents = ex
                                    f.extent = ex.firstOrNull()?.lba ?: 0
                                }
                                dir.add(f)
                            }
                        }
                    }.onFailure {
                        if (warnings.size < 20) warnings.add("$name: ${it.message}")
                    }
                }
            }
            off += step
        }
    }

    private fun fidStep(data: ByteArray, off: Int): Int {
        if (off + 38 > data.size) return 4
        val nameLen = data[off + 19].toInt() and 0xFF
        val implLen = u16(data, off + 36)
        val raw = 38 + implLen + nameLen
        return (raw + 3) and -4
    }

    private fun decodeName(data: ByteArray, off: Int, len: Int): String {
        if (len <= 0 || off + len > data.size) return ""
        val alg = data[off].toInt() and 0xFF
        val sb = StringBuilder(len)
        var p = off + 1
        when (alg) {
            8 -> while (p < off + len) {
                sb.append((data[p].toInt() and 0xFF).toChar())
                p++
            }
            16 -> while (p + 1 < off + len) {
                sb.append((((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)).toChar())
                p += 2
            }
            else -> return ""
        }
        var s = sb.toString().trimEnd('\u0000')
        if (s.endsWith(";1") && s.length > 2) s = s.removeSuffix(";1")
        return s
    }

    // ---- helpers ----

    private fun readSector(device: SectorReader, lba: Long): ByteArray {
        val d = device.read(lba, 1)
        if (d.size < SECTOR) throw IOException("UDF: short read of sector $lba")
        return d
    }

    private fun longAd(d: ByteArray, off: Int): LongAd {
        if (off + 16 > d.size) throw IOException("UDF: long_ad out of range")
        return LongAd(u32(d, off), u32(d, off + 4), u16(d, off + 8))
    }

    private fun tagId(d: ByteArray): Int = u16(d, 0)
    private fun tagId(d: ByteArray, off: Int): Int = u16(d, off)

    private fun u16(d: ByteArray, off: Int): Int {
        if (off + 2 > d.size) throw IOException("UDF: read position out of range")
        return (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32(d: ByteArray, off: Int): Long {
        if (off + 4 > d.size) throw IOException("UDF: read position out of range")
        return (d[off].toLong() and 0xFF) or
            ((d[off + 1].toLong() and 0xFF) shl 8) or
            ((d[off + 2].toLong() and 0xFF) shl 16) or
            ((d[off + 3].toLong() and 0xFF) shl 24)
    }

    private fun u64(d: ByteArray, off: Int): Long {
        if (off + 8 > d.size) throw IOException("UDF: read position out of range")
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (d[off + i].toLong() and 0xFF)
        return v
    }
}