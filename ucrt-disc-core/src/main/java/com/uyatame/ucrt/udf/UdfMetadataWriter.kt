package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.SectorDevice
import com.uyatame.ucrt.iso.BytesIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import com.uyatame.ucrt.iso.IsoNode
import com.uyatame.ucrt.iso.walkDirs
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class UdfMetadataFileEntry(val name: String, val data: ByteArray)

/**
 * 构建带 UDF 2.50/2.60 Metadata Partition 的镜像（面向 BD-RE/BD-R）。
 *
 * 布局:
 * - Physical Partition (Type 1 map) 放置 Metadata File / Metadata Mirror File 的
 *   Extended File Entry、元数据本体的 extent、文件的实际数据。
 * - Metadata Partition (Type 2 map, identifier "*UDF Metadata Partition") 放置
 *   FSD、目录的 EFE、FID、文件的 EFE。
 * - Metadata Mirror File 是 Metadata File extent 的完整副本，位于物理分区的
 *   另一段连续块中。
 * - Metadata Bitmap File 记录元数据分区中已分配的分配单元（32 块）。
 *
 * 未支持（与 UdfImageBuilder 相同的最小配置）:
 * - symlink / hardlink / sparse / 特殊文件
 * - extended attribute / stream directory
 */
internal object UdfMetadataWriter {
    private const val SECTOR = 2048
    private const val PARTITION_START = 257L
    private const val VDS_LOCATION = 19L

    /** Main VDS 的长度。UDF 要求 16 个以上逻辑块（macOS newfs_udf 也是 0x8000）。 */
    private const val VDS_LENGTH = 0x8000L

    /** LVID 序列的长度（integrity sequence extent）。 */
    private const val LVID_SEQUENCE_LENGTH = 0x2000L
    private const val LVID_LOCATION = 25L
    private const val BITMAP_BLOCK = 0L

    /** Metadata Partition 的分配单元（BD-RE 的 32 块） */
    private const val META_ALLOC_UNIT = 32

    private const val TAG_PVD = 1
    private const val TAG_AVDP = 2
    private const val TAG_IUVD = 4
    private const val TAG_PD = 5
    private const val TAG_LVD = 6
    private const val TAG_USD = 7
    private const val TAG_TD = 8
    private const val TAG_LVID = 9
    private const val TAG_FSD = 256
    private const val TAG_FID = 257
    private const val TAG_FE = 261
    private const val TAG_EFE = 266
    private const val TAG_SPACE_BITMAP = 264

    /** Extended File Entry 的 ICB Tag File Type（UDF 2.50 §2.3.15） */
    private const val FILE_TYPE_DIRECTORY = 4
    private const val FILE_TYPE_REGULAR = 5
    private const val FILE_TYPE_METADATA = 250
    private const val FILE_TYPE_METADATA_MIRROR = 251
    private const val FILE_TYPE_METADATA_BITMAP = 252

    /** Type 1 分区映射的长度 */
    private const val TYPE1_MAP_LENGTH = 6

    /** Metadata Partition Map（Type 2）的长度（UDF 2.50 §2.2.10） */
    private const val METADATA_MAP_LENGTH = 64

    /** Metadata Partition Map 的标识符。作为 EntityID (regid) 的 identifier 部分记录。 */
    private const val METADATA_MAP_IDENT = "*UDF Metadata Partition"

    /** 分区映射区域的开头（LVD 内的偏移） */
    private const val MAP_AREA_OFFSET = 440

    private const val MAX_EXTENT = 0x3FFF_FFFFL
    private val extentLimit = ThreadLocal<Long>()

    /** 放置元数据的 Physical Partition 的编号 */
    private const val PHYSICAL_PARTITION = 0

    /** 按 LVD 分区映射排列顺序计数的 Metadata Partition 的编号 */
    private const val METADATA_PARTITION = 1

    fun write(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        files: List<UdfMetadataFileEntry>,
        rev: UdfRevision = UdfRevision.UDF_2_50,
    ) {
        val root = IsoDir("")
        for (f in files) {
            root.add(IsoFile(f.name, 0L, f.data.size.toLong(), BytesIsoSource(f.data)))
        }
        writeTree(device, volumeId, timestamp, root, rev)
    }

    fun writeTree(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
        rev: UdfRevision = UdfRevision.UDF_2_50,
        maxExtentBytes: Long = MAX_EXTENT,
    ) {
        // 多 extent 的切分必须按扇区对齐（见 UdfImageBuilder）。
        extentLimit.set(
            (maxExtentBytes.coerceIn(SECTOR.toLong(), MAX_EXTENT) / SECTOR) * SECTOR,
        )
        require(rev == UdfRevision.UDF_2_50 || rev == UdfRevision.UDF_2_60) {
            "Metadata Partition is only available with UDF 2.50/2.60: $rev"
        }
        require(root.name.isEmpty()) { "UDF root name must be empty" }
        val capacity = device.capacitySectors
        if (capacity < PARTITION_START + 16) {
            throw IOException("capacity too small for UDF image: $capacity sectors")
        }
        val partitionLength = capacity - PARTITION_START - 256
        val bitmapBytes = (((partitionLength + 31) / 32) * 4).toInt()
        val bitmapSectors = ((24 + bitmapBytes) + SECTOR - 1) / SECTOR
        val metaFileBlock = BITMAP_BLOCK + bitmapSectors
        val metaMirrorBlock = metaFileBlock + 1
        val metaBitmapBlock = metaMirrorBlock + 1
        val metaExtentStart = metaBitmapBlock + 1

        // 目录 FID 的布局规划。用与 UdfImageBuilder 相同的方法统计尺寸。
        val dirs = root.walkDirs()
        val dirLayouts = LinkedHashMap<IsoDir, DirLayout>()
        for (d in dirs) {
            val children = d.sortedChildren()
            val fidSizes = ArrayList<Int>(children.size + 1)
            fidSizes += align4(38) // 父 FID（无名称）
            for (c in children) {
                if (c.name.isEmpty() || '/' in c.name) {
                    throw IOException("invalid UDF name: '${c.name}'")
                }
                fidSizes += fidSize(c.name)
            }
            val dataSectors = dirBlockCount(fidSizes)
            val dataBytes = dirEndOffset(fidSizes)
            dirLayouts[d] = DirLayout(d, children, fidSizes, dataBytes, dataSectors)
        }
        // 元数据分区内: block 0 = FSD、1 = 根 FE、2 = 根的 FID 区域
        val rootLayout = dirLayouts.getValue(root)
        rootLayout.feBlock = 1L
        rootLayout.dataBlock = 2L
        var nextMeta = 2L + rootLayout.dataSectors
        for (d in dirs.drop(1)) {
            val l = dirLayouts.getValue(d)
            l.feBlock = nextMeta
            l.dataBlock = nextMeta + 1
            nextMeta += 1 + l.dataSectors
        }
        // 文件的 EFE 也放在元数据分区内
        val files = ArrayList<IsoFile>()
        for (d in dirs) {
            for (child in d.sortedChildren()) {
                if (child is IsoFile) files += child
            }
        }
        val fileLayouts = LinkedHashMap<IsoFile, FileLayout>()
        for (f in files) {
            if (f.source == null) throw IOException("no content to write to UDF: ${f.name}")
            val l = FileLayout(f, (f.size + SECTOR - 1) / SECTOR)
            l.feBlock = nextMeta
            fileLayouts[f] = l
            nextMeta += 1
        }
        val metaBlocks = nextMeta // FSD + 目录/文件的 EFE 与 FID 区域
        val metaUnits = (metaBlocks + META_ALLOC_UNIT - 1) / META_ALLOC_UNIT
        val metaAllocationBlocks = metaUnits * META_ALLOC_UNIT

        // 物理分区内: 主元数据 extent、镜像元数据 extent、元数据位图、文件数据。
        val metaMirrorExtentStart = metaExtentStart + metaAllocationBlocks
        val metaBitmapBytes = (((metaUnits + 31) / 32) * 4).toInt()
        val metaBitmapSectors = (metaBitmapBytes + SECTOR - 1) / SECTOR
        val metaBitmapDataStart = metaMirrorExtentStart + metaAllocationBlocks
        var nextPhysical = metaBitmapDataStart + metaBitmapSectors
        for (l in fileLayouts.values) {
            l.dataBlock = nextPhysical
            nextPhysical += l.dataSectors
        }
        val usedThrough = nextPhysical - 1
        if (usedThrough >= partitionLength) {
            throw IOException("capacity too small for UDF image: $capacity sectors")
        }

        // 0..15 是 system area。16..18 是 VRS。
        writeBlock(device, 16, vrs("BEA01"))
        writeBlock(device, 17, vrs(rev.nsr))
        writeBlock(device, 18, vrs("TEA01"))

        val bitmap = spaceBitmap(
            location = BITMAP_BLOCK,
            bits = partitionLength,
            bytes = bitmapBytes,
            usedThrough = usedThrough,
        )

        // VDS。LVID 放在 VDS 范围之内。
        writeBlock(device, VDS_LOCATION, pvd(volumeId, timestamp, rev))
        writeBlock(device, VDS_LOCATION + 1, iuvd(rev))
        writeBlock(device, VDS_LOCATION + 2, partitionDescriptor(partitionLength, bitmapSectors, rev))
        writeBlock(
            device, VDS_LOCATION + 3,
            lvd(volumeId, rev, metaFileBlock, metaMirrorBlock, metaBitmapBlock, bitmapSectors),
        )
        writeBlock(device, VDS_LOCATION + 4, usd(rev))
        writeBlock(device, VDS_LOCATION + 5, terminating(rev))
        writeBlock(
            device, LVID_LOCATION,
            UdfLvid.build(
                tagVersion = rev.tagVersion,
                location = LVID_LOCATION,
                timestamp = timestamp,
                partitions = listOf(
                    UdfLvid.Partition(partitionLength - (usedThrough + 1), usedThrough + 1),
                    UdfLvid.Partition(0, metaAllocationBlocks),
                ),
                numFiles = files.size,
                numDirs = dirs.size,
                revision = rev,
            ),
        )

        // AVDP 位于 256 和末尾两处。main VDS 从 19 开始，长度 0x2000。
        writeBlock(device, 256, avdp(256, rev))
        writeBlock(device, capacity - 256, avdp(capacity - 256, rev))
        writeBlock(device, capacity - 1, avdp(capacity - 1, rev))

        // 分区内部。块号是相对分区起点的编号。
        writeBlock(device, PARTITION_START + BITMAP_BLOCK, bitmap)

        // 元数据本体写入元数据分区（＝Metadata File 的 extent），并复制到
        // Metadata Mirror File 的 extent。各块的绝对 LBA 是 PARTITION_START + 相对块号。
        val metaContentLba = PARTITION_START + metaExtentStart
        val metaMirrorLba = PARTITION_START + metaMirrorExtentStart
        fun writeMeta(block: Long, bytes: ByteArray) {
            writeBlock(device, metaContentLba + block, bytes)
            writeBlock(device, metaMirrorLba + block, bytes)
        }

        // FSD。根 FE 在元数据分区的 block 1。
        writeMeta(0, fsd(volumeId, rev))

        for (d in dirs) {
            val l = dirLayouts.getValue(d)
            val parentFe = if (d === root) l.feBlock else dirLayouts.getValue(parentOf(root, d)).feBlock
            val data = buildDirData(l, dirLayouts, fileLayouts, parentFe)
            writeMeta(l.dataBlock, data)
            val fe = extendedFileEntry(
                location = l.feBlock,
                fileType = FILE_TYPE_DIRECTORY,
                infoLength = l.dataBytes.toLong(),
                logicalBlocks = l.dataSectors.toLong(),
                timestamp = UdfTimestamp.fromEpochSeconds(d.modified),
                allocation = longAd(l.dataBytes.toLong(), l.dataBlock, METADATA_PARTITION),
                parentBlock = if (d === root) 0 else dirLayouts.getValue(parentOf(root, d)).feBlock,
            )
            writeMeta(l.feBlock, fe)
        }

        for (l in fileLayouts.values) {
            val allocation = if (l.dataSectors == 0L) {
                ByteArray(0)
            } else {
                fileAllocation(l)
            }
            val fe = extendedFileEntry(
                location = l.feBlock,
                fileType = FILE_TYPE_REGULAR,
                infoLength = l.file.size,
                logicalBlocks = l.dataSectors.toLong(),
                timestamp = UdfTimestamp.fromEpochSeconds(l.file.modified),
                allocation = allocation,
                parentBlock = 0,
            )
            writeMeta(l.feBlock, fe)
            if (l.dataSectors > 0) writeFileData(device, l)
        }

        // Metadata Bitmap File 的 EFE 与位图数据（记录元数据分区的块分配）。
        val metaBitmapData = ByteArray(metaBitmapBytes)
        for (unit in 0 until metaUnits.toInt()) {
            metaBitmapData[unit / 8] =
                (metaBitmapData[unit / 8].toInt() or (1 shl (unit % 8))).toByte()
        }
        writeBlock(
            device, PARTITION_START + metaBitmapBlock,
            extendedFileEntry(
                location = metaBitmapBlock,
                fileType = FILE_TYPE_METADATA_BITMAP,
                infoLength = metaBitmapBytes.toLong(),
                logicalBlocks = metaBitmapSectors.toLong(),
                timestamp = timestamp,
                allocation = longAd(metaBitmapBytes.toLong(), metaBitmapDataStart, PHYSICAL_PARTITION),
                parentBlock = 0,
            ),
        )
        writeBlock(device, PARTITION_START + metaBitmapDataStart, metaBitmapData)

        // Metadata File 与 Metadata Mirror File 的 EFE，各自指向独立的 extent。
        val metaExtentLength = metaAllocationBlocks * SECTOR
        val metaAllocation = longAd(metaExtentLength, metaExtentStart, PHYSICAL_PARTITION)
        val metaMirrorAllocation = longAd(metaExtentLength, metaMirrorExtentStart, PHYSICAL_PARTITION)
        writeBlock(
            device, PARTITION_START + metaFileBlock,
            extendedFileEntry(
                location = metaFileBlock,
                fileType = FILE_TYPE_METADATA,
                infoLength = metaExtentLength,
                logicalBlocks = metaAllocationBlocks,
                timestamp = timestamp,
                allocation = metaAllocation,
                parentBlock = 0,
            ),
        )
        writeBlock(
            device, PARTITION_START + metaMirrorBlock,
            extendedFileEntry(
                location = metaMirrorBlock,
                fileType = FILE_TYPE_METADATA_MIRROR,
                infoLength = metaExtentLength,
                logicalBlocks = metaAllocationBlocks,
                timestamp = timestamp,
                allocation = metaMirrorAllocation,
                parentBlock = 0,
            ),
        )
        device.sync()
    }

    private class DirLayout(
        val dir: IsoDir,
        val children: List<IsoNode>,
        val fidSizes: List<Int>,
        val dataBytes: Int,
        val dataSectors: Int,
    ) {
        var feBlock: Long = 0
        var dataBlock: Long = 0
    }

    private class FileLayout(val file: IsoFile, val dataSectors: Long) {
        var feBlock: Long = 0
        var dataBlock: Long = 0
    }

    private fun parentOf(root: IsoDir, target: IsoDir): IsoDir {
        val queue = ArrayDeque<IsoDir>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val d = queue.removeFirst()
            for (child in d.children.filterIsInstance<IsoDir>()) {
                if (child === target) return d
                queue.add(child)
            }
        }
        throw IOException("parent directory not found in UDF tree: ${target.name}")
    }

    private fun buildDirData(
        layout: DirLayout,
        dirLayouts: Map<IsoDir, DirLayout>,
        fileLayouts: Map<IsoFile, FileLayout>,
        parentFeBlock: Long,
    ): ByteArray {
        val out = ByteArray(layout.dataSectors * SECTOR)
        var block = 0
        var off = 0

        fun place(size: Int, build: (location: Long) -> ByteArray) {
            val aligned = align4(size)
            val fid = build(layout.dataBlock + block)
            if (fid.size > size) throw IOException("UDF FID size exceeds plan")
            fid.copyInto(out, block * SECTOR + off)
            off += aligned
            if (off >= SECTOR) {
                block++
                off -= SECTOR
            }
        }

        // 父目录。名称为空，characteristics 置 parent + directory 位。
        // ICB 指向元数据分区。
        place(align4(38)) { loc ->
            fid(loc, 0x0A, longAd(2048, parentFeBlock, METADATA_PARTITION), "")
        }
        for (child in layout.children) {
            when (child) {
                is IsoDir -> {
                    val cl = dirLayouts.getValue(child)
                    place(fidSize(child.name)) { loc ->
                        fid(loc, 0x02, longAd(2048, cl.feBlock, METADATA_PARTITION), child.name)
                    }
                }
                is IsoFile -> {
                    val fl = fileLayouts.getValue(child)
                    place(fidSize(child.name)) { loc ->
                        fid(loc, 0x00, longAd(2048, fl.feBlock, METADATA_PARTITION), child.name)
                    }
                }
            }
        }
        return out
    }

    private fun fileAllocation(layout: FileLayout): ByteArray {
        val limit = extentLimit.get() ?: MAX_EXTENT
        val out = java.io.ByteArrayOutputStream()
        var left = layout.file.size
        var block = layout.dataBlock
        while (left > 0) {
            val length = minOf(left, limit)
            out.write(longAd(length, block, PHYSICAL_PARTITION))
            block += (length + SECTOR - 1) / SECTOR
            left -= length
        }
        return out.toByteArray()
    }

    private fun writeFileData(device: SectorDevice, layout: FileLayout) {
        val source = layout.file.source ?: throw IOException("no file content available: ${layout.file.name}")
        source.open().use { input ->
            var remaining = layout.file.size
            var lba = layout.dataBlock
            val buf = ByteArray(64 * SECTOR)
            while (remaining > 0) {
                val n = minOf(buf.size.toLong(), remaining).toInt()
                var read = 0
                while (read < n) {
                    val r = input.read(buf, read, n - read)
                    if (r < 0) throw IOException("file ended unexpectedly: ${layout.file.name}")
                    read += r
                }
                val blocks = (n + SECTOR - 1) / SECTOR
                if (blocks * SECTOR > n) buf.fill(0, n, blocks * SECTOR)
                device.write(PARTITION_START + lba, buf, 0, blocks)
                remaining -= n
                lba += blocks
            }
        }
    }

    private fun dirBlockCount(fidSizes: List<Int>): Int {
        var blocks = 1
        var off = 0
        for (size in fidSizes) {
            off += align4(size)
            if (off >= SECTOR) {
                blocks++
                off -= SECTOR
            }
        }
        return blocks
    }

    private fun dirEndOffset(fidSizes: List<Int>): Int {
        var block = 0
        var off = 0
        for (size in fidSizes) {
            off += align4(size)
            if (off >= SECTOR) {
                block++
                off -= SECTOR
            }
        }
        return block * SECTOR + off
    }

    private fun fidSize(name: String): Int = align4(38 + UdfDString.encode(name).size)

    private fun vrs(id: String): ByteArray {
        val d = ByteArray(SECTOR)
        d[0] = 0
        id.toByteArray(Charsets.US_ASCII).copyInto(d, 1)
        d[6] = 1
        return d
    }

    private fun pvd(volumeId: String, timestamp: UdfTimestamp, rev: UdfRevision): ByteArray {
        val d = ByteArray(2048)
        put32(d, 16, 1)
        put32(d, 20, 0)
        UdfDString.encodePadded(volumeId, 32).copyInto(d, 24)
        put16(d, 56, 1)
        put16(d, 58, 1)
        put16(d, 60, 2)
        put16(d, 62, 2)
        put32(d, 64, 1)
        put32(d, 68, 1)
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 72)
        charset("OSTA Compressed Unicode").copyInto(d, 200)
        charset("OSTA Compressed Unicode").copyInto(d, 264)
        UdfDString.encodePadded("", 256).copyInto(d, 328)
        timestamp.toBytes().copyInto(d, 872)
        return UdfTag.wrap(TAG_PVD, rev.tagVersion, 1, VDS_LOCATION, d.copyOfRange(16, d.size))
    }

    private fun iuvd(rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 2)
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 20)
        return UdfTag.wrap(TAG_IUVD, rev.tagVersion, 1, VDS_LOCATION + 1, d.copyOfRange(16, d.size))
    }

    private fun partitionDescriptor(partitionLength: Long, bitmapSectors: Int, rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 3)
        put16(d, 20, 1)
        put16(d, 22, PHYSICAL_PARTITION)
        UdfEntityId(identifier = "+" + rev.nsr).toBytes().copyInto(d, 24)
        shortAd((bitmapSectors.toLong() * SECTOR), BITMAP_BLOCK).copyInto(d, 56)
        put32(d, 184, 4) // overwrite
        put32(d, 188, PARTITION_START.toInt())
        put32(d, 192, partitionLength.toInt())
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 196)
        return UdfTag.wrap(TAG_PD, rev.tagVersion, 1, VDS_LOCATION + 2, d.copyOfRange(16, d.size))
    }

    /**
     * LVD。分区映射有两个:
     * - Type 1（Physical Partition、partition 0）
     * - Type 2（Metadata Partition map、partition 1）
     * Logical Volume Contents Use 的 long_ad（FSD）指向元数据分区。
     */
    private fun lvd(
        volumeId: String,
        rev: UdfRevision,
        metaFileBlock: Long,
        metaMirrorBlock: Long,
        metaBitmapBlock: Long,
        bitmapSectors: Int,
    ): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 4)
        charset("OSTA Compressed Unicode").copyInto(d, 20)
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 84)
        put32(d, 212, SECTOR)
        UdfEntityId.ostaUdfCompliant(minor = rev.minor, major = rev.major).toBytes().copyInto(d, 216)
        // Logical Volume Contents Use: FSD 在元数据分区的 block 0
        longAd(2048, 0, METADATA_PARTITION).copyInto(d, 248)
        put32(d, 264, TYPE1_MAP_LENGTH + METADATA_MAP_LENGTH)
        put32(d, 268, 2)
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 272)
        put32(d, 432, LVID_SEQUENCE_LENGTH.toInt())
        put32(d, 436, LVID_LOCATION.toInt())
        // Type 1 分区映射（partition 0）
        d[MAP_AREA_OFFSET] = 1
        d[MAP_AREA_OFFSET + 1] = TYPE1_MAP_LENGTH.toByte()
        put16(d, MAP_AREA_OFFSET + 2, 1)
        put16(d, MAP_AREA_OFFSET + 4, PHYSICAL_PARTITION)
        // Type 2 Metadata Partition Map（UDF 2.50 §2.2.10）
        val m = MAP_AREA_OFFSET + TYPE1_MAP_LENGTH
        d[m] = 2
        d[m + 1] = METADATA_MAP_LENGTH.toByte()
        // Partition Map Identifier 以 EntityID (regid) 形式记录。
        // macOS 的 UDF 驱动读不了裸字符串标识符，会导致挂载失败。
        d[m + 4] = 0 // regid flags
        val ident = METADATA_MAP_IDENT.toByteArray(Charsets.US_ASCII)
        if (ident.size > 23) throw IOException("Metadata Partition Map identifier too long")
        ident.copyInto(d, m + 5)
        // EntityID suffix: UDF revision (minor, major) + domain flags 0 + 保留 4 字节
        d[m + 28] = rev.minor.toByte()
        d[m + 29] = rev.major.toByte()
        put16(d, m + 36, 1) // volume sequence number
        put16(d, m + 38, PHYSICAL_PARTITION) // 放置元数据文件的分区
        put32(d, m + 40, metaFileBlock.toInt())
        put32(d, m + 44, metaMirrorBlock.toInt())
        put32(d, m + 48, metaBitmapBlock.toInt())
        put32(d, m + 52, META_ALLOC_UNIT) // allocation unit size
        put16(d, m + 56, 0) // alignment unit size
        d[m + 58] = 0 // flags（对齐 macOS newfs_udf 实际产物设为 0。有 mirror）
        return UdfTag.wrap(TAG_LVD, rev.tagVersion, 1, VDS_LOCATION + 3, d.copyOfRange(16, d.size))
    }

    private fun usd(rev: UdfRevision): ByteArray {
        val d = ByteArray(24)
        put32(d, 16, 5)
        put32(d, 20, 0)
        return UdfTag.wrap(TAG_USD, rev.tagVersion, 1, VDS_LOCATION + 4, d.copyOfRange(16, d.size))
    }

    private fun terminating(rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 6)
        return UdfTag.wrap(TAG_TD, rev.tagVersion, 1, VDS_LOCATION + 5, d.copyOfRange(16, d.size))
    }


    private fun avdp(location: Long, rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, VDS_LENGTH.toInt())
        put32(d, 20, VDS_LOCATION.toInt())
        put32(d, 24, 0)
        put32(d, 28, 0)
        return UdfTag.wrap(TAG_AVDP, rev.tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    private fun fsd(volumeId: String, rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        val now = UdfTimestamp.fromEpochSeconds(System.currentTimeMillis() / 1000L)
        now.toBytes().copyInto(d, 16)
        put16(d, 28, 3)
        put16(d, 30, 3)
        put32(d, 32, 1)
        put32(d, 36, 1)
        put32(d, 40, 0)
        put32(d, 44, 0)
        charset("OSTA Compressed Unicode").copyInto(d, 48)
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 112)
        charset("OSTA Compressed Unicode").copyInto(d, 240)
        UdfDString.encodePadded("Default File Set Identifier", 32).copyInto(d, 304)
        UdfDString.encodePadded("", 32).copyInto(d, 336)
        UdfDString.encodePadded("", 32).copyInto(d, 368)
        longAd(2048, 1, METADATA_PARTITION).copyInto(d, 400)
        UdfEntityId.ostaUdfCompliant(minor = rev.minor, major = rev.major).toBytes().copyInto(d, 416)
        return UdfTag.wrap(TAG_FSD, rev.tagVersion, 1, 0, d.copyOfRange(16, d.size))
    }

    /** UDF 2.00 及更高版本的 Extended File Entry。元数据分区全部用 EFE 表示。 */
    private fun extendedFileEntry(
        location: Long,
        fileType: Int,
        infoLength: Long,
        logicalBlocks: Long,
        timestamp: UdfTimestamp,
        allocation: ByteArray,
        parentBlock: Long,
    ): ByteArray {
        val d = ByteArray(216 + allocation.size)
        val icb = ByteArray(20)
        put32(icb, 0, 0)
        put16(icb, 4, 4)
        put16(icb, 6, 0)
        put16(icb, 8, 1)
        icb[10] = 0
        icb[11] = fileType.toByte()
        put32(icb, 12, parentBlock.toInt())
        put16(icb, 16, 0)
        put16(icb, 18, 1) // allocation descriptor type: long_ad
        icb.copyInto(d, 16)
        put32(d, 36, 0)
        put32(d, 40, 0)
        put32(d, 44, 0x1CE7)
        put16(d, 48, 2)
        d[50] = 0
        d[51] = 0
        put32(d, 52, 0)
        put64(d, 56, infoLength)
        put64(d, 64, infoLength)
        put64(d, 72, logicalBlocks)
        timestamp.toBytes().copyInto(d, 80)
        timestamp.toBytes().copyInto(d, 92)
        timestamp.toBytes().copyInto(d, 104)
        timestamp.toBytes().copyInto(d, 116)
        put32(d, 128, 1)
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 168)
        put64(d, 200, 0)
        put32(d, 208, 0)
        put32(d, 212, allocation.size)
        allocation.copyInto(d, 216)
        return UdfTag.wrap(TAG_EFE, UdfTag.VERSION_2_00, 1, location, d.copyOfRange(16, d.size))
    }

    private fun fid(
        location: Long,
        characteristics: Int,
        icb: ByteArray,
        name: String,
    ): ByteArray {
        val encodedName = if (name.isEmpty()) ByteArray(0) else UdfDString.encode(name)
        if (encodedName.size > 255) throw IOException("FID name too long: $name")
        val d = ByteArray(38 + encodedName.size)
        put16(d, 16, 1)
        d[18] = characteristics.toByte()
        d[19] = encodedName.size.toByte()
        icb.copyInto(d, 20)
        put16(d, 36, 0)
        encodedName.copyInto(d, 38)
        return UdfTag.wrap(TAG_FID, UdfTag.VERSION_2_00, 1, location, d.copyOfRange(16, d.size))
    }

    private fun spaceBitmap(
        location: Long,
        bits: Long,
        bytes: Int,
        usedThrough: Long,
    ): ByteArray {
        val d = ByteArray(24 + bytes)
        put32(d, 16, bits.toInt())
        put32(d, 20, bytes)
        for (b in 0..usedThrough) {
            if (b < bits) {
                val byteIndex = (b / 8).toInt()
                val bit = (b % 8).toInt()
                d[24 + byteIndex] = (d[24 + byteIndex].toInt() or (1 shl bit)).toByte()
            }
        }
        return UdfTag.wrap(TAG_SPACE_BITMAP, UdfTag.VERSION_2_00, 1, location, d.copyOfRange(16, d.size))
    }

    private fun charset(name: String): ByteArray {
        val d = ByteArray(64)
        d[0] = 0
        name.toByteArray(Charsets.US_ASCII).copyInto(d, 1)
        return d
    }

    private fun longAd(length: Long, block: Long, partition: Int): ByteArray {
        val d = ByteArray(16)
        put32(d, 0, length.toInt())
        put32(d, 4, block.toInt())
        put16(d, 8, partition)
        return d
    }

    private fun shortAd(length: Long, block: Long): ByteArray {
        val d = ByteArray(8)
        put32(d, 0, length.toInt())
        put32(d, 4, block.toInt())
        return d
    }

    private fun align4(n: Int): Int = (n + 3) and -4

    private fun writeBlock(device: SectorDevice, lba: Long, data: ByteArray) {
        val blocks = (data.size + SECTOR - 1) / SECTOR
        val buf = if (data.size == blocks * SECTOR) data else data.copyOf(blocks * SECTOR)
        device.write(lba, buf, 0, blocks)
    }

    private fun put16(d: ByteArray, off: Int, value: Int) {
        d[off] = (value and 0xFF).toByte()
        d[off + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun put32(d: ByteArray, off: Int, value: Int) {
        d[off] = (value and 0xFF).toByte()
        d[off + 1] = ((value shr 8) and 0xFF).toByte()
        d[off + 2] = ((value shr 16) and 0xFF).toByte()
        d[off + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun put64(d: ByteArray, off: Int, value: Long) {
        ByteBuffer.wrap(d, off, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(value)
    }
}
