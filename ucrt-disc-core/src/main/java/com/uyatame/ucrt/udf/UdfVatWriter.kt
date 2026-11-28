package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SectorDevice
import com.uyatame.ucrt.burn.SectorReader
import com.uyatame.ucrt.iso.BytesIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import com.uyatame.ucrt.iso.IsoNode
import com.uyatame.ucrt.iso.walkDirs
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 面向 write-once 介质 (CD-R / DVD-R 等)、使用 Virtual Partition (VAT) 的 UDF 镜像。
 *
 * 分区映射由 Type 1 (物理分区) 和 Type 2 (*UDF Virtual Partition) 两个组成。
 * 元数据 (FSD、File Entry、FID) 与文件数据的引用全部通过虚拟分区
 * (映射引用号 1) 的虚拟块进行，虚拟块 → 物理块的对应关系写入 VAT
 * (Virtual Allocation Table)。VAT 的内容内嵌在文件类型 248 的 File Entry
 * (Extended File Entry) 中，放在分区末尾（AVDP 之前）的块上。
 * [UdfReader] 以 lastRecordedLba 为线索从末尾查找 VAT。
 *
 * 物理布局与 [UdfImageBuilder] 采用相同方针 (VRS 16-18、VDS 从 19 开始、AVDP 在 256 和末尾、
 * 分区从 257 开始)，但 FSD、File Entry、FID、文件数据的 ICB 引用要经过虚拟块，
 * 且最后放置 VAT，这两点不同。
 *
 * 追加采用「重新读取既有镜像的树并整体重写」的方式 ([appendFiles])。
 * 不支持利用前一会话物理块的就地追加。
 */
internal object UdfVatWriter {
    private const val SECTOR = 2048
    private const val PARTITION_START = 257L
    private const val VDS_LOCATION = 19L
    private const val VDS_LENGTH = 0x2000L
    private const val LVID_LOCATION = 25L
    private const val FSD_BLOCK = 0L
    private const val BITMAP_BLOCK = 1L

    /** 分区映射的引用号 (long_ad 的 partition reference number)。0 是物理、1 是虚拟。 */
    private const val VIRTUAL_MAP = 1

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

    private const val FILE_TYPE_DIR = 4
    private const val FILE_TYPE_FILE = 5

    /** 表示 UDF Virtual Allocation Table 的文件类型 */
    private const val FILE_TYPE_VAT = 248

    /** 内嵌数据（实际数据在 allocation descriptor 内） */
    private const val ALLOCATION_EMBEDDED = 3

    private const val MAX_EXTENT = 0x3FFF_FFFFL

    /** VAT 头部的长度。头部之后排列 u32 的条目（UDF 2.00 及更高版本的格式） */
    private const val VAT_HEADER_SIZE = 152

    /** 表示不继承前一个 VAT 的值 (0xFFFFFFFF) */
    private const val VAT_NO_PREVIOUS = -1

    /** 写入的 VAT 位置。读取时的线索 */
    class Result(
        /** VAT inode 的绝对 LBA。传给 [UdfReader.read] 的 lastRecordedLba */
        val lastRecordedLba: Long,
        /** VAT inode 的物理块（相对分区） */
        val vatBlock: Long,
        /** VAT 条目（虚拟块）的数量 */
        val vatEntries: Int,
    )

    /**
     * 写出虚拟分区 + VAT 的 UDF 镜像。[root] 是名称为空的根目录。
     */
    fun write(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
        rev: UdfRevision = UdfRevision.UDF_2_01,
    ): Result {
        require(root.name.isEmpty()) { "UDF root name must be empty" }
        val capacity = device.capacitySectors
        if (capacity < PARTITION_START + 16) {
            throw IOException("capacity too small for UDF image: $capacity sectors")
        }
        val partitionLength = capacity - PARTITION_START - 256
        val bitmapBytes = (((partitionLength + 31) / 32) * 4).toInt()
        val bitmapSectors = ((24 + bitmapBytes) + SECTOR - 1) / SECTOR
        val rootFeBlock = BITMAP_BLOCK + bitmapSectors
        val rootDataBlock = rootFeBlock + 1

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
            dirLayouts[d] = DirLayout(d, children, fidSizes, dirEndOffset(fidSizes), dirBlockCount(fidSizes))
        }
        val rootLayout = dirLayouts.getValue(root)
        rootLayout.feBlock = rootFeBlock
        rootLayout.dataBlock = rootDataBlock

        // 物理块的分配。从 FSD 开始，按分配顺序排列已使用的块即构成
        // 虚拟块空间（空间位图与 VAT 自身在虚拟空间之外）。
        val virtualBlocks = ArrayList<Long>()
        virtualBlocks += FSD_BLOCK
        virtualBlocks += rootFeBlock
        for (i in 0 until rootLayout.dataSectors) virtualBlocks += rootDataBlock + i
        var next = rootDataBlock + rootLayout.dataSectors
        for (d in dirs.drop(1)) {
            val l = dirLayouts.getValue(d)
            l.feBlock = next
            l.dataBlock = next + 1
            virtualBlocks += next
            for (i in 0 until l.dataSectors) virtualBlocks += next + 1 + i
            next += 1 + l.dataSectors
        }
        val files = ArrayList<IsoFile>()
        for (d in dirs) {
            for (child in d.sortedChildren()) {
                if (child is IsoFile) files += child
            }
        }
        val fileLayouts = LinkedHashMap<IsoFile, FileLayout>()
        for (f in files) {
            if (f.source == null) throw IOException("no content to write to UDF: ${f.name}")
            if (f.size > MAX_EXTENT) throw IOException("exceeds single extent limit: ${f.name} (${f.size} bytes)")
            val dataSectors = ((f.size + SECTOR - 1) / SECTOR).toInt()
            val l = FileLayout(f, dataSectors)
            l.feBlock = next
            if (dataSectors > 0) l.dataBlock = next + 1
            fileLayouts[f] = l
            virtualBlocks += next
            if (dataSectors > 0) virtualBlocks += next + 1
            next += 1 + dataSectors
        }
        // 放在分区最后一个块（AVDP 之前）。macOS 的 UDF 驱动从分区末端
        // 查找 VAT ICB；放在数据末端会找不到。
        val vatBlock = partitionLength - 1
        if (next > vatBlock) {
            throw IOException("capacity too small for UDF image: $capacity sectors")
        }
        val vmap = HashMap<Long, Long>()
        virtualBlocks.forEachIndexed { index, phys -> vmap[phys] = index.toLong() }

        fun v(physBlock: Long): Long =
            vmap[physBlock] ?: throw IOException("UDF internal error: no virtual block for $physBlock")

        val vat = vatTable(virtualBlocks.toLongArray(), files.size, dirs.size, volumeId, rev)

        // 0..15 是 system area。16..18 是 VRS。
        writeBlock(device, 16, vrs("BEA01"))
        writeBlock(device, 17, vrs(rev.nsr))
        writeBlock(device, 18, vrs("TEA01"))

        val bitmap = spaceBitmap(
            location = BITMAP_BLOCK,
            bits = partitionLength,
            bytes = bitmapBytes,
            usedThrough = vatBlock,
            rev = rev,
        )

        // VDS。LVID 放在 VDS 范围之内。
        writeBlock(device, VDS_LOCATION, pvd(volumeId, timestamp, rev))
        writeBlock(device, VDS_LOCATION + 1, iuvd(rev))
        writeBlock(device, VDS_LOCATION + 2, partitionDescriptor(partitionLength, bitmapSectors, rev))
        writeBlock(device, VDS_LOCATION + 3, lvd(volumeId, rev))
        writeBlock(device, VDS_LOCATION + 4, usd(rev))
        writeBlock(device, VDS_LOCATION + 5, terminating(rev))
        writeBlock(device, LVID_LOCATION, lvid(partitionLength, timestamp, files.size, dirs.size, rev))

        // AVDP 位于 256 和末尾两处。main VDS 从 19 开始，长度 0x2000。
        writeBlock(device, 256, avdp(256, rev))
        writeBlock(device, capacity - 256, avdp(capacity - 256, rev))
        writeBlock(device, capacity - 1, avdp(capacity - 1, rev))

        // 分区内部。块号是相对分区起点的编号。
        // FSD 是虚拟块 0。
        writeBlock(device, PARTITION_START + FSD_BLOCK, fsd(volumeId, v(rootFeBlock), rev))
        writeBlock(device, PARTITION_START + BITMAP_BLOCK, bitmap)

        for (d in dirs) {
            val l = dirLayouts.getValue(d)
            val parentFe = if (d === root) l.feBlock else dirLayouts.getValue(parentOf(root, d)).feBlock
            val data = buildDirData(l, dirLayouts, fileLayouts, parentFe, ::v, rev)
            writeBlock(device, PARTITION_START + l.dataBlock, data)
            val fe = fileEntry(
                location = v(l.feBlock),
                fileType = FILE_TYPE_DIR,
                allocationType = 1,
                infoLength = l.dataBytes.toLong(),
                timestamp = UdfTimestamp.fromEpochSeconds(d.modified),
                allocation = longAd(l.dataBytes.toLong(), v(l.dataBlock), VIRTUAL_MAP),
                parentBlock = if (d === root) 0L else v(parentFe),
                rev = rev,
            )
            writeBlock(device, PARTITION_START + l.feBlock, fe)
        }

        for (l in fileLayouts.values) {
            val allocation = if (l.dataSectors == 0) {
                ByteArray(0)
            } else {
                longAd(l.file.size, v(l.dataBlock), VIRTUAL_MAP)
            }
            val fe = fileEntry(
                location = v(l.feBlock),
                fileType = FILE_TYPE_FILE,
                allocationType = 1,
                infoLength = l.file.size,
                timestamp = UdfTimestamp.fromEpochSeconds(l.file.modified),
                allocation = allocation,
                parentBlock = 0,
                rev = rev,
            )
            writeBlock(device, PARTITION_START + l.feBlock, fe)
            if (l.dataSectors > 0) writeFileData(device, l)
        }

        // VAT 内容超过一个 EFE 的内嵌区时，改用普通 extent 保存。
        // VAT ICB 本身仍放在分区最后一个块，便于从末尾查找。
        val vatEmbedded = vat.size <= SECTOR - 216
        val vatDataBlock = if (vatEmbedded) 0L else next
        val vatDataSectors = if (vatEmbedded) 0 else (vat.size + SECTOR - 1) / SECTOR
        if (!vatEmbedded) {
            if (vatDataBlock + vatDataSectors > vatBlock) {
                throw IOException("capacity too small for UDF VAT: $capacity sectors")
            }
            writeBlock(device, PARTITION_START + vatDataBlock, vat)
        }
        val vatFe = fileEntry(
            location = vatBlock,
            fileType = FILE_TYPE_VAT,
            allocationType = if (vatEmbedded) ALLOCATION_EMBEDDED else 1,
            infoLength = vat.size.toLong(),
            timestamp = timestamp,
            allocation = if (vatEmbedded) vat else longAd(vat.size.toLong(), vatDataBlock, 0),
            parentBlock = 0,
            rev = rev,
        )
        writeBlock(device, PARTITION_START + vatBlock, vatFe)
        device.sync()
        return Result(PARTITION_START + vatBlock, vatBlock, virtualBlocks.size)
    }

    /**
     * 在既有 VAT 镜像的树 [sourceTree] ([UdfReader.read] 的结果) 中加入 [newFiles]，
     * 向 [device] 写出新的 VAT 镜像。既有文件的内容从 [source] 读出后
     * 重写（整体重写方式）。存在同名节点时进行替换。
     *
     * @param newFiles 要追加的文件。可以用「dir/name.txt」这样以 '/' 分隔的
     *                 形式指定子目录（不存在时创建）。
     */
    fun appendFiles(
        source: SectorReader,
        sourceTree: IsoDir,
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        newFiles: List<Pair<String, ByteArray>>,
        rev: UdfRevision = UdfRevision.UDF_2_01,
    ): Result {
        val root = materialize(source, sourceTree)
        val modified = System.currentTimeMillis() / 1000L
        for ((path, data) in newFiles) addFile(root, path, data, modified)
        return write(device, volumeId, timestamp, root, rev)
    }

    /** 将读到的树复制成内容持有实际数据的新树 */
    private fun materialize(source: SectorReader, dir: IsoDir): IsoDir {
        val out = IsoDir(dir.name, dir.modified)
        for (child in dir.children) {
            when (child) {
                is IsoDir -> out.add(materialize(source, child))
                is IsoFile -> {
                    val buf = ByteArrayOutputStream()
                    DataReader(source).copy(child, buf)
                    out.add(IsoFile(child.name, child.modified, child.size, BytesIsoSource(buf.toByteArray())))
                }
            }
        }
        return out
    }

    /** 以「dir/name.txt」形式的路径追加文件。中途的目录不存在时创建 */
    private fun addFile(root: IsoDir, path: String, data: ByteArray, modified: Long) {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.last().isEmpty()) {
            throw IOException("invalid path for file to add: '$path'")
        }
        var cur = root
        for (i in 0 until parts.size - 1) {
            when (val existing = cur.find(parts[i])) {
                is IsoDir -> cur = existing
                is IsoFile -> throw IOException("a file exists in the middle of the path: '$path'")
                null -> {
                    val d = IsoDir(parts[i], modified)
                    cur.add(d)
                    cur = d
                }
            }
        }
        cur.add(IsoFile(parts.last(), modified, data.size.toLong(), BytesIsoSource(data)))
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

    private class FileLayout(val file: IsoFile, val dataSectors: Int) {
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
        v: (Long) -> Long,
        rev: UdfRevision,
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
        place(align4(38)) { loc ->
            fid(v(loc), 0x0A, longAd(SECTOR.toLong(), v(parentFeBlock), VIRTUAL_MAP), "", rev)
        }
        for (child in layout.children) {
            when (child) {
                is IsoDir -> {
                    val cl = dirLayouts.getValue(child)
                    place(fidSize(child.name)) { loc ->
                        fid(v(loc), 0x02, longAd(SECTOR.toLong(), v(cl.feBlock), VIRTUAL_MAP), child.name, rev)
                    }
                }
                is IsoFile -> {
                    val fl = fileLayouts.getValue(child)
                    place(fidSize(child.name)) { loc ->
                        fid(v(loc), 0x00, longAd(SECTOR.toLong(), v(fl.feBlock), VIRTUAL_MAP), child.name, rev)
                    }
                }
            }
        }
        return out
    }

    private fun writeFileData(device: SectorDevice, layout: FileLayout) {
        val source = layout.file.source ?: throw IOException("no file content available: ${layout.file.name}")
        source.open().use { input ->
            var remaining = layout.file.size
            var lba = layout.dataBlock
            while (remaining > 0) {
                val n = minOf(SECTOR.toLong(), remaining).toInt()
                val buf = ByteArray(SECTOR)
                var read = 0
                while (read < n) {
                    val r = input.read(buf, read, n - read)
                    if (r < 0) throw IOException("file ended unexpectedly: ${layout.file.name}")
                    read += r
                }
                device.write(PARTITION_START + lba, buf, 0, 1)
                remaining -= n
                lba++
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

    /** VAT (Virtual Allocation Table) 的内容。头部 152 字节 + u32 条目 */
    private fun vatTable(
        entries: LongArray,
        numFiles: Int,
        numDirs: Int,
        volumeId: String,
        rev: UdfRevision,
    ): ByteArray {
        val d = ByteArray(VAT_HEADER_SIZE + entries.size * 4)
        // 头部长度。UdfReader 认为该值之后是条目。
        put16(d, 0, VAT_HEADER_SIZE)
        // 逻辑卷标识符，应与 LVD 的标识符一致。
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 4)
        // 前一个 VAT ICB 的位置（offset 132）。不继承前一个 VAT，所以为「无」。
        put32(d, 132, VAT_NO_PREVIOUS)
        put32(d, 136, numFiles)
        put32(d, 140, numDirs)
        val revision = (rev.major shl 8) or rev.minor
        put16(d, 144, revision)
        put16(d, 146, revision)
        put16(d, 148, revision)
        entries.forEachIndexed { i, block ->
            if (block !in 0..Int.MAX_VALUE) throw IOException("VAT entry out of range: $block")
            put32(d, VAT_HEADER_SIZE + i * 4, block.toInt())
        }
        return d
    }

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
        put16(d, 22, 0)
        UdfEntityId(identifier = "+" + rev.nsr).toBytes().copyInto(d, 24)
        shortAd((bitmapSectors.toLong() * SECTOR), BITMAP_BLOCK).copyInto(d, 56)
        put32(d, 184, 1) // read-only
        put32(d, 188, PARTITION_START.toInt())
        put32(d, 192, partitionLength.toInt())
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 196)
        return UdfTag.wrap(TAG_PD, rev.tagVersion, 1, VDS_LOCATION + 2, d.copyOfRange(16, d.size))
    }

    /**
     * Logical Volume Descriptor。分区映射由 Type 1 (物理) + Type 2
     * (*UDF Virtual Partition) 两个组成。对 FSD 的引用通过虚拟分区 (映射 1) 的
     * 虚拟块 0 进行。
     */
    private fun lvd(volumeId: String, rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 4)
        charset("OSTA Compressed Unicode").copyInto(d, 20)
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 84)
        put32(d, 212, SECTOR)
        UdfEntityId.ostaUdfCompliant(minor = rev.minor, major = rev.major).toBytes().copyInto(d, 216)
        longAd(SECTOR.toLong(), FSD_BLOCK, VIRTUAL_MAP).copyInto(d, 248)
        put32(d, 264, 70) // 映射表的长度 (6 + 64)
        put32(d, 268, 2) // 映射的数量
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 272)
        put32(d, 432, VDS_LENGTH.toInt())
        put32(d, 436, LVID_LOCATION.toInt())
        d[440] = 1
        d[441] = 6
        put16(d, 442, 1)
        put16(d, 444, 0)
        // Type 2: Virtual Partition Map
        val o = 446
        d[o] = 2
        d[o + 1] = 64
        UdfEntityId(identifier = "*UDF Virtual Partition").toBytes().copyInto(d, o + 4)
        put16(d, o + 36, 1)
        put16(d, o + 38, 0)
        // o+40..63 是保留区，必须保持 0。VAT 的长度由 VAT ICB 自己描述。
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

    private fun lvid(
        partitionLength: Long,
        timestamp: UdfTimestamp,
        numFiles: Int,
        numDirs: Int,
        rev: UdfRevision,
    ): ByteArray {
        val d = ByteArray(512)
        timestamp.toBytes().copyInto(d, 16)
        put32(d, 28, 1) // integrity type = close
        put64(d, 32, 0)
        put32(d, 40, numFiles)
        put32(d, 44, numDirs)
        val revision = (rev.major shl 8) or rev.minor
        put16(d, 48, revision)
        put16(d, 50, revision)
        put16(d, 52, revision)
        return UdfTag.wrap(TAG_LVID, rev.tagVersion, 1, LVID_LOCATION, d.copyOfRange(16, d.size))
    }

    private fun avdp(location: Long, rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, VDS_LENGTH.toInt())
        put32(d, 20, VDS_LOCATION.toInt())
        put32(d, 24, 0)
        put32(d, 28, 0)
        return UdfTag.wrap(TAG_AVDP, rev.tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    private fun fsd(volumeId: String, rootVirtualBlock: Long, rev: UdfRevision): ByteArray {
        val d = ByteArray(512)
        timestamp().toBytes().copyInto(d, 16)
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
        longAd(SECTOR.toLong(), rootVirtualBlock, VIRTUAL_MAP).copyInto(d, 400)
        UdfEntityId.ostaUdfCompliant(minor = rev.minor, major = rev.major).toBytes().copyInto(d, 416)
        return UdfTag.wrap(TAG_FSD, rev.tagVersion, 1, FSD_BLOCK, d.copyOfRange(16, d.size))
    }

    private fun timestamp(): UdfTimestamp = UdfTimestamp.fromEpochSeconds(System.currentTimeMillis() / 1000L)

    private fun fileEntry(
        location: Long,
        fileType: Int,
        allocationType: Int,
        infoLength: Long,
        timestamp: UdfTimestamp,
        allocation: ByteArray,
        parentBlock: Long,
        rev: UdfRevision,
    ): ByteArray {
        if (rev.major >= 2) {
            return extendedFileEntry(location, fileType, allocationType, infoLength, timestamp, allocation, parentBlock, rev)
        }
        val d = ByteArray(176 + allocation.size)
        val icb = ByteArray(20)
        put32(icb, 0, 0)
        put16(icb, 4, 4)
        put16(icb, 6, 0)
        put16(icb, 8, 1)
        icb[10] = 0
        icb[11] = fileType.toByte()
        put32(icb, 12, parentBlock.toInt())
        put16(icb, 16, 0)
        put16(icb, 18, allocationType)
        icb.copyInto(d, 16)
        put32(d, 36, 0)
        put32(d, 40, 0)
        put32(d, 44, 0x1CE7) // owner/group/other rwx
        put16(d, 48, 2)
        d[50] = 0
        d[51] = 0
        put32(d, 52, 0)
        put64(d, 56, infoLength)
        put64(d, 64, (infoLength + SECTOR - 1) / SECTOR)
        timestamp.toBytes().copyInto(d, 72)
        timestamp.toBytes().copyInto(d, 84)
        timestamp.toBytes().copyInto(d, 96)
        put32(d, 108, 1)
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 128)
        put64(d, 160, 0)
        put32(d, 168, 0)
        put32(d, 172, allocation.size)
        allocation.copyInto(d, 176)
        return UdfTag.wrap(TAG_FE, rev.tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    /** UDF 2.00 及更高版本的 Extended File Entry */
    private fun extendedFileEntry(
        location: Long,
        fileType: Int,
        allocationType: Int,
        infoLength: Long,
        timestamp: UdfTimestamp,
        allocation: ByteArray,
        parentBlock: Long,
        rev: UdfRevision,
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
        put16(icb, 18, allocationType)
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
        put64(d, 72, (infoLength + SECTOR - 1) / SECTOR)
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
        return UdfTag.wrap(TAG_EFE, rev.tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    private fun fid(
        location: Long,
        characteristics: Int,
        icb: ByteArray,
        name: String,
        rev: UdfRevision,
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
        return UdfTag.wrap(TAG_FID, rev.tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    private fun spaceBitmap(
        location: Long,
        bits: Long,
        bytes: Int,
        usedThrough: Long,
        rev: UdfRevision,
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
        return UdfTag.wrap(TAG_SPACE_BITMAP, rev.tagVersion, 1, location, d.copyOfRange(16, d.size))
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
