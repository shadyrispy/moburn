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

internal data class UdfImageFile(val name: String, val data: ByteArray)

/**
 * 构建最小化的 UDF 1.02 镜像。
 * 支持根目录下的文件（[write]）和任意目录树（[writeTree]）。
 */
internal object UdfImageBuilder {
    private const val SECTOR = 2048
    private const val PARTITION_START = 257L
    private val vdsLocation = ThreadLocal<Long>()
    private val vrsLocation = ThreadLocal<Long>()
    private fun vds() = vdsLocation.get() ?: 19L
    private fun vrsLba() = vrsLocation.get() ?: 16L
    private fun lvid() = vds() + 6
    private const val VDS_LENGTH = 0x2000L
    private const val FSD_BLOCK = 0L
    private const val BITMAP_BLOCK = 1L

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

    private const val MAX_EXTENT = 0x3FFF_FFFFL
    private val revision = ThreadLocal<UdfRevision>()
    private val extentLimit = ThreadLocal<Long>()

    private fun r(): UdfRevision = revision.get() ?: UdfRevision.UDF_1_02

    fun writeEmpty(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        rev: UdfRevision = UdfRevision.UDF_1_02,
    ) {
        writeTree(device, volumeId, timestamp, IsoDir(""), rev)
    }

    fun write(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        files: List<UdfImageFile>,
        rev: UdfRevision = UdfRevision.UDF_1_02,
    ) {
        val root = IsoDir("")
        for (f in files) {
            root.add(IsoFile(f.name, timestamp.toEpochSecondsApprox(), f.data.size.toLong(), BytesIsoSource(f.data)))
        }
        writeTree(device, volumeId, timestamp, root, rev)
    }

    fun writeTree(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
        rev: UdfRevision = UdfRevision.UDF_1_02,
        bridgeLayout: Boolean = false,
        maxExtentBytes: Long = MAX_EXTENT,
    ) {
        revision.set(rev)
        // 多 extent 的切分必须按扇区对齐，否则后续 extent 的 block 会与
        // 连续写入的文件数据错位。
        extentLimit.set(
            (maxExtentBytes.coerceIn(SECTOR.toLong(), MAX_EXTENT) / SECTOR) * SECTOR,
        )
        vdsLocation.set(if (bridgeLayout) 22L else 19L)
        vrsLocation.set(if (bridgeLayout) 19L else 16L)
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
            val dataSectors = dirBlockCount(fidSizes)
            val dataBytes = dirEndOffset(fidSizes)
            dirLayouts[d] = DirLayout(d, children, fidSizes, dataBytes, dataSectors)
        }
        dirLayouts.getValue(root).feBlock = rootFeBlock
        dirLayouts.getValue(root).dataBlock = rootDataBlock

        var next = rootDataBlock + dirLayouts.getValue(root).dataSectors
        for (d in dirs.drop(1)) {
            val l = dirLayouts.getValue(d)
            l.feBlock = next
            l.dataBlock = next + 1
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
            val dataSectors = (f.size + SECTOR - 1) / SECTOR
            val l = FileLayout(f, dataSectors)
            l.feBlock = next
            if (dataSectors > 0) l.dataBlock = next + 1
            fileLayouts[f] = l
            next += 1 + dataSectors
        }
        val usedThrough = next - 1
        if (usedThrough >= partitionLength) {
            throw IOException("capacity too small for UDF image: $capacity sectors")
        }

        // 0..15 是 system area。16..18 是 VRS。
        writeBlock(device, vrsLba(), vrs("BEA01"))
        writeBlock(device, vrsLba() + 1, vrs(r().nsr))
        writeBlock(device, vrsLba() + 2, vrs("TEA01"))

        val bitmap = spaceBitmap(
            location = BITMAP_BLOCK,
            bits = partitionLength,
            bytes = bitmapBytes,
            usedThrough = usedThrough,
        )

        // VDS。LVID 放在 VDS 范围之内。
        writeBlock(device, vds(), pvd(volumeId, timestamp))
        writeBlock(device, vds() + 1, iuvd())
        writeBlock(device, vds() + 2, partitionDescriptor(partitionLength, bitmapSectors))
        writeBlock(device, vds() + 3, lvd(volumeId))
        writeBlock(device, vds() + 4, usd())
        writeBlock(device, vds() + 5, terminating())
        writeBlock(device, lvid(), lvid(partitionLength, usedThrough + 1, timestamp, files.size, dirs.size))

        // AVDP 位于 256 和末尾两处。main VDS 从 19 开始，长度 0x2000。
        writeBlock(device, 256, avdp(256))
        writeBlock(device, capacity - 256, avdp(capacity - 256))
        writeBlock(device, capacity - 1, avdp(capacity - 1))

        // 分区内部。块号是相对分区起点的编号。
        writeBlock(device, PARTITION_START + FSD_BLOCK, fsd(volumeId, rootFeBlock))
        writeBlock(device, PARTITION_START + BITMAP_BLOCK, bitmap)

        for (d in dirs) {
            val l = dirLayouts.getValue(d)
            val parentFe = if (d === root) l.feBlock else dirLayouts.getValue(parentOf(root, d)).feBlock
            val data = buildDirData(l, dirLayouts, fileLayouts, parentFe)
            writeBlock(device, PARTITION_START + l.dataBlock, data)
            val fe = fileEntry(
                location = l.feBlock,
                fileType = 4,
                allocationType = 1,
                infoLength = l.dataBytes.toLong(),
                timestamp = UdfTimestamp.fromEpochSeconds(d.modified),
                allocation = longAd(l.dataBytes.toLong(), l.dataBlock, 0),
                parentBlock = if (d === root) 0 else dirLayouts.getValue(parentOf(root, d)).feBlock,
            )
            writeBlock(device, PARTITION_START + l.feBlock, fe)
        }

        for (l in fileLayouts.values) {
            val allocation = if (l.dataSectors == 0L) {
                ByteArray(0)
            } else {
                fileAllocation(l)
            }
            val fe = fileEntry(
                location = l.feBlock,
                fileType = 5,
                allocationType = 1,
                infoLength = l.file.size,
                timestamp = UdfTimestamp.fromEpochSeconds(l.file.modified),
                allocation = allocation,
                parentBlock = 0,
            )
            writeBlock(device, PARTITION_START + l.feBlock, fe)
            if (l.dataSectors > 0) writeFileData(device, l)
        }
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
        place(align4(38)) { loc ->
            fid(loc, 0x0A, longAd(2048, parentFeBlock, 0), "")
        }
        for (child in layout.children) {
            when (child) {
                is IsoDir -> {
                    val cl = dirLayouts.getValue(child)
                    place(fidSize(child.name)) { loc ->
                        fid(loc, 0x02, longAd(2048, cl.feBlock, 0), child.name)
                    }
                }
                is IsoFile -> {
                    val fl = fileLayouts.getValue(child)
                    place(fidSize(child.name)) { loc ->
                        fid(loc, 0x00, longAd(2048, fl.feBlock, 0), child.name)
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
            out.write(longAd(length, block, 0))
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

    private fun pvd(volumeId: String, timestamp: UdfTimestamp): ByteArray {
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
        return UdfTag.wrap(TAG_PVD, r().tagVersion, 1, vds(), d.copyOfRange(16, d.size))
    }

    private fun iuvd(): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 2)
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 20)
        return UdfTag.wrap(TAG_IUVD, r().tagVersion, 1, vds() + 1, d.copyOfRange(16, d.size))
    }

    private fun partitionDescriptor(partitionLength: Long, bitmapSectors: Int): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 3)
        put16(d, 20, 1)
        put16(d, 22, 0)
        UdfEntityId(identifier = "+" + r().nsr).toBytes().copyInto(d, 24)
        shortAd((bitmapSectors.toLong() * SECTOR), BITMAP_BLOCK).copyInto(d, 56)
        put32(d, 184, 1) // read-only
        put32(d, 188, PARTITION_START.toInt())
        put32(d, 192, partitionLength.toInt())
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 196)
        return UdfTag.wrap(TAG_PD, r().tagVersion, 1, vds() + 2, d.copyOfRange(16, d.size))
    }

    private fun lvd(volumeId: String): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 4)
        charset("OSTA Compressed Unicode").copyInto(d, 20)
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 84)
        put32(d, 212, SECTOR)
        UdfEntityId.ostaUdfCompliant(minor = r().minor, major = r().major).toBytes().copyInto(d, 216)
        longAd(2048, FSD_BLOCK, 0).copyInto(d, 248)
        put32(d, 264, 6)
        put32(d, 268, 1)
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 272)
        put32(d, 432, VDS_LENGTH.toInt())
        put32(d, 436, lvid().toInt())
        d[440] = 1
        d[441] = 6
        put16(d, 442, 1)
        put16(d, 444, 0)
        return UdfTag.wrap(TAG_LVD, r().tagVersion, 1, vds() + 3, d.copyOfRange(16, d.size))
    }

    private fun usd(): ByteArray {
        val d = ByteArray(24)
        put32(d, 16, 5)
        put32(d, 20, 0)
        return UdfTag.wrap(TAG_USD, r().tagVersion, 1, vds() + 4, d.copyOfRange(16, d.size))
    }

    private fun terminating(): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 6)
        return UdfTag.wrap(TAG_TD, r().tagVersion, 1, vds() + 5, d.copyOfRange(16, d.size))
    }

    private fun lvid(
        partitionLength: Long,
        usedBlocks: Long,
        timestamp: UdfTimestamp,
        numFiles: Int,
        numDirs: Int,
    ): ByteArray = UdfLvid.build(
        tagVersion = r().tagVersion,
        location = lvid(),
        timestamp = timestamp,
        partitions = listOf(UdfLvid.Partition(partitionLength - usedBlocks, usedBlocks)),
        numFiles = numFiles,
        numDirs = numDirs,
        revision = r(),
    )

    private fun avdp(location: Long): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, VDS_LENGTH.toInt())
        put32(d, 20, vds().toInt())
        put32(d, 24, 0)
        put32(d, 28, 0)
        return UdfTag.wrap(TAG_AVDP, r().tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    private fun fsd(volumeId: String, rootFeBlock: Long): ByteArray {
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
        longAd(2048, rootFeBlock, 0).copyInto(d, 400)
        UdfEntityId.ostaUdfCompliant(minor = r().minor, major = r().major).toBytes().copyInto(d, 416)
        return UdfTag.wrap(TAG_FSD, r().tagVersion, 1, FSD_BLOCK, d.copyOfRange(16, d.size))
    }

    private fun fileEntry(
        location: Long,
        fileType: Int,
        allocationType: Int,
        infoLength: Long,
        timestamp: UdfTimestamp,
        allocation: ByteArray,
        parentBlock: Long,
    ): ByteArray {
        if (r().major >= 2) {
            return extendedFileEntry(location, fileType, allocationType, infoLength, timestamp, allocation, parentBlock)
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
        return UdfTag.wrap(TAG_FE, r().tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    /** UDF 2.00 及更高版本的 Extended File Entry。 */
    private fun extendedFileEntry(
        location: Long,
        fileType: Int,
        allocationType: Int,
        infoLength: Long,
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
        return UdfTag.wrap(TAG_EFE, r().tagVersion, 1, location, d.copyOfRange(16, d.size))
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
        return UdfTag.wrap(TAG_FID, r().tagVersion, 1, location, d.copyOfRange(16, d.size))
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
        return UdfTag.wrap(TAG_SPACE_BITMAP, r().tagVersion, 1, location, d.copyOfRange(16, d.size))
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

private fun UdfTimestamp.toEpochSecondsApprox(): Long {
    // 文件的 modified 时间不严格还原 UDF 时间戳，只用于排序。
    return 0L
}