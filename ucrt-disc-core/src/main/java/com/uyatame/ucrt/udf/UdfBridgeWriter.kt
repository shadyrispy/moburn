package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.SectorDevice
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import com.uyatame.ucrt.iso.walkDirs
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone

/**
 * 写出 ISO9660 (Level 3) + Joliet + UDF 1.02 的桥接镜像。
 *
 * 为了在 macOS / Windows 上都能打开，将 ISO9660 与 UDF 的各结构叠加在一张盘上。
 * 文件的实际数据只在 UDF 分区内写一次，ISO9660 / Joliet 的
 * 目录记录指向同一绝对 LBA（共享 extent）。
 *
 * 布局:
 * - 0..15     系统区域（未使用）
 * - 16        ISO9660 Primary Volume Descriptor
 * - 17        Joliet Supplemental Volume Descriptor
 * - 18        ISO9660 卷描述符终止符
 * - 19..21    UDF Volume Recognition Sequence（BEA01 / NSR02 / TEA01）
 * - 22..28    UDF Volume Descriptor Sequence（PVD / IUVD / PD / LVD / USD / TD / LVID）
 * - 38..255   ISO9660 路径表和目录的 extent（小树的保留区域）
 * - 256       UDF Anchor Volume Descriptor Pointer（盘末尾还有两处）
 * - 257..     UDF 分区。FSD / 空间位图 / File Entry / FID / 实际数据。
 *
 * ISO9660 元数据优先放在 38..255。装不下时移到 UDF 分区内的文件数据之后，
 * 并在 UDF 空间位图中标记为已用；容量不足时才抛出 IOException。
 *
 * 本类不依赖 [UdfImageBuilder]（仅 UDF 的镜像），可独立工作。
 */
object UdfBridgeWriter {
    const val SECTOR = 2048
    const val ISO_PVD_LBA = 16L
    const val JOLIET_SVD_LBA = 17L
    const val ISO_TERMINATOR_LBA = 18L

    /** UDF Volume Recognition Sequence 的开头（BEA01） */
    const val VRS_LBA = 19L

    /** UDF Volume Descriptor Sequence 的开头 */
    const val UDF_VDS_LBA = 22L

    /** 放置 ISO9660 路径表与目录的保留区域开头 */
    const val ISO_AREA_LBA = 38L

    /** UDF Anchor Volume Descriptor Pointer */
    const val AVDP_LBA = 256L

    /** UDF 分区的起始扇区 */
    const val PARTITION_START = 257L

    /** main VDS 的长度（字节）。22..255 的整个保留区域（234 个扇区） */
    const val UDF_VDS_LENGTH = (AVDP_LBA - UDF_VDS_LBA) * SECTOR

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
    private const val TAG_SPACE_BITMAP = 264

    private const val FSD_BLOCK = 0L
    private const val BITMAP_BLOCK = 1L
    private const val MAX_EXTENT = 0x3FFF_FFFFL

    /** 桥接镜像固定使用 UDF 1.02（DVD-ROM 的基本形态） */
    private val rev = UdfRevision.UDF_1_02

    fun write(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
        now: Long = System.currentTimeMillis() / 1000L,
    ) {
        require(root.name.isEmpty()) { "bridge image root name must be empty" }
        val capacity = device.capacitySectors
        if (capacity < PARTITION_START + 16) {
            throw IOException("capacity too small for bridge image: $capacity sectors")
        }
        val partitionLength = capacity - PARTITION_START - 256
        if (partitionLength <= 0) {
            throw IOException("capacity too small for bridge image: $capacity sectors")
        }

        // ---- UDF 分区内的规划 ----
        val bitmapBytes = (((partitionLength + 31) / 32) * 4).toInt()
        val bitmapSectors = ((24 + bitmapBytes) + SECTOR - 1) / SECTOR
        val rootFeBlock = BITMAP_BLOCK + bitmapSectors

        val dirPlans = ArrayList<DirPlan>()
        val dirByNode = IdentityHashMap<IsoDir, DirPlan>()
        val filePlans = ArrayList<FilePlan>()

        // 按宽度优先确定目录（与路径表编号相同的顺序）
        val rootPlan = DirPlan(root, null, byteArrayOf(0), byteArrayOf(0))
        dirPlans.add(rootPlan)
        dirByNode[root] = rootPlan
        var index = 0
        while (index < dirPlans.size) {
            val dp = dirPlans[index++]
            val usedIso = HashSet<String>()
            val usedJoliet = HashSet<String>()
            usedIso.add("") // 不使用空名称
            for (child in dp.dir.sortedChildren()) {
                if (child.name.isEmpty() || child.name == "." || child.name == ".." || '/' in child.name) {
                    throw IOException("name cannot be written to bridge: '${child.name}'")
                }
                when (child) {
                    is IsoDir -> {
                        if (dirByNode.containsKey(child)) throw IOException("directory cycle detected: ${child.name}")
                        val sub = DirPlan(
                            child,
                            dp,
                            uniqueDirId(child.name, usedIso).second,
                            uniqueJolietName(child.name, usedJoliet),
                        )
                        dp.subdirs.add(sub)
                        dirPlans.add(sub)
                        dirByNode[child] = sub
                    }

                    is IsoFile -> {
                        if (child.size > MAX_EXTENT) {
                            throw IOException("exceeds single extent limit: ${child.name} (${child.size} bytes)")
                        }
                        if (child.source == null) {
                            throw IOException("no content to write to bridge: ${child.name}")
                        }
                        val fp = FilePlan(
                            child,
                            uniqueFileId(child.name, usedIso).second,
                            uniqueJolietName(child.name, usedJoliet),
                        )
                        dp.files.add(fp)
                        filePlans.add(fp)
                    }

                    else -> throw IOException("unknown bridge node")
                }
            }
        }
        dirPlans.forEachIndexed { i, dp -> dp.number = i + 1 }

        // 先确定目录 FID 区域的大小（不依赖 feBlock）
        for (dp in dirPlans) {
            val fidSizes = ArrayList<Int>(dp.dir.children.size + 1)
            fidSizes += align4(38) // 父 FID（无名称）
            for (sub in dp.subdirs) fidSizes += fidSize(sub.dir.name)
            for (fp in dp.files) fidSizes += fidSize(fp.file.name)
            dp.dataSectors = dirBlockCount(fidSizes)
            dp.dataBytes = dirEndOffset(fidSizes)
        }
        rootPlan.feBlock = rootFeBlock
        rootPlan.dataBlock = rootFeBlock + 1
        var next = rootPlan.dataBlock + rootPlan.dataSectors
        for (dp in dirPlans.drop(1)) {
            dp.feBlock = next
            dp.dataBlock = next + 1
            next += 1 + dp.dataSectors
        }
        for (fp in filePlans) {
            fp.dataSectors = ((fp.file.size + SECTOR - 1) / SECTOR).toInt()
            fp.feBlock = next
            if (fp.dataSectors > 0) fp.dataBlock = next + 1
            next += 1 + fp.dataSectors
        }
        var usedThrough = next - 1
        if (usedThrough >= partitionLength) {
            throw IOException("capacity too small for bridge image: $capacity sectors")
        }

        // ---- ISO9660 侧的规划（保留区域 38..255）----
        // 记录的长度不依赖 extent 的值，所以先只确定尺寸。
        for (dp in dirPlans) {
            dp.isoRecords = buildSpecs(dp, joliet = false)
            dp.jolietRecords = buildSpecs(dp, joliet = true)
            dp.isoSize = dirDataSize(dp.isoRecords, rockRidge = true).toLong()
            dp.jolietSize = dirDataSize(dp.jolietRecords, rockRidge = false).toLong()
        }
        val isoPathSize = dirPlans.sumOf { pathRecordSize(it.isoId.size).toLong() }
        val jolietPathSize = dirPlans.sumOf { pathRecordSize(it.jolietId.size).toLong() }
        // 先尝试保留区，再尝试 UDF 分区内（文件数据之后）。
        var isoPathLLba = 0L
        var isoPathMLba = 0L
        var jolietPathLLba = 0L
        var jolietPathMLba = 0L
        fun placeIsoMetadata(start: Long): Long {
            var n = start
            isoPathLLba = n
            n += sectorsFor(isoPathSize)
            isoPathMLba = n
            n += sectorsFor(isoPathSize)
            jolietPathLLba = n
            n += sectorsFor(jolietPathSize)
            jolietPathMLba = n
            n += sectorsFor(jolietPathSize)
            for (dp in dirPlans) {
                dp.isoExtent = n
                n += sectorsFor(dp.isoSize)
                dp.jolietExtent = n
                n += sectorsFor(dp.jolietSize)
            }
            return n
        }
        var isoNext = placeIsoMetadata(ISO_AREA_LBA)
        if (isoNext > AVDP_LBA) {
            val start = PARTITION_START + next
            isoNext = placeIsoMetadata(start)
            if (isoNext > capacity - 256) {
                throw IOException("capacity too small for bridge image: $capacity sectors")
            }
            val isoUsedThrough = isoNext - PARTITION_START - 1
            if (isoUsedThrough >= partitionLength) {
                throw IOException("capacity too small for bridge image: $capacity sectors")
            }
            usedThrough = maxOf(usedThrough, isoUsedThrough)
        }

        // ---- 数据生成 ----
        for (dp in dirPlans) {
            dp.isoData = buildDirectory(dp, joliet = false)
            dp.jolietData = buildDirectory(dp, joliet = true)
        }

        // ---- ISO9660 / Joliet ----
        writeBlock(
            device,
            ISO_PVD_LBA,
            volumeDescriptor(capacity, volumeId, now, isoPathSize, isoPathLLba, isoPathMLba, rootPlan, joliet = false),
        )
        writeBlock(
            device,
            JOLIET_SVD_LBA,
            volumeDescriptor(capacity, volumeId, now, jolietPathSize, jolietPathLLba, jolietPathMLba, rootPlan, joliet = true),
        )
        writeBlock(device, ISO_TERMINATOR_LBA, isoTerminator())
        writeBlock(device, isoPathLLba, pathTable(dirPlans, joliet = false, little = true))
        writeBlock(device, isoPathMLba, pathTable(dirPlans, joliet = false, little = false))
        writeBlock(device, jolietPathLLba, pathTable(dirPlans, joliet = true, little = true))
        writeBlock(device, jolietPathMLba, pathTable(dirPlans, joliet = true, little = false))
        for (dp in dirPlans) {
            writeBlock(device, dp.isoExtent, dp.isoData)
            writeBlock(device, dp.jolietExtent, dp.jolietData)
        }

        // ---- UDF Volume Recognition / Volume Descriptor Sequence ----
        writeBlock(device, VRS_LBA, vrs("BEA01"))
        writeBlock(device, VRS_LBA + 1, vrs(rev.nsr))
        writeBlock(device, VRS_LBA + 2, vrs("TEA01"))
        writeBlock(device, UDF_VDS_LBA, udfPvd(volumeId, timestamp))
        writeBlock(device, UDF_VDS_LBA + 1, iuvd(volumeId))
        writeBlock(device, UDF_VDS_LBA + 2, partitionDescriptor(partitionLength, bitmapSectors))
        writeBlock(device, UDF_VDS_LBA + 3, lvd(volumeId))
        writeBlock(device, UDF_VDS_LBA + 4, usd())
        writeBlock(device, UDF_VDS_LBA + 5, terminating())
        writeBlock(device, UDF_VDS_LBA + 6, lvid(partitionLength, usedThrough + 1, timestamp))

        writeBlock(device, AVDP_LBA, avdpDescriptor(AVDP_LBA))
        writeBlock(device, capacity - 256, avdpDescriptor(capacity - 256))
        writeBlock(device, capacity - 1, avdpDescriptor(capacity - 1))

        // ---- UDF 分区内 ----
        writeBlock(device, PARTITION_START + FSD_BLOCK, fsd(volumeId, rootFeBlock, timestamp))
        writeBlock(device, PARTITION_START + BITMAP_BLOCK, spaceBitmap(partitionLength, bitmapBytes, usedThrough))
        for (dp in dirPlans) {
            // 父 FID 指向自己的父目录。根目录的父目录是它自身（与 ISO9660 相同的惯例）
            val parentFe = dp.parent?.feBlock ?: dp.feBlock
            writeBlock(device, PARTITION_START + dp.dataBlock, buildDirData(dp, parentFe))
            writeBlock(
                device,
                PARTITION_START + dp.feBlock,
                fileEntry(
                    location = dp.feBlock,
                    fileType = 4,
                    infoLength = dp.dataBytes.toLong(),
                    timestamp = UdfTimestamp.fromEpochSeconds(dp.dir.modified.coerceAtLeast(0)),
                    allocation = longAd(dp.dataBytes.toLong(), dp.dataBlock, 0),
                    parentBlock = dp.parent?.feBlock ?: 0L,
                ),
            )
        }
        for (fp in filePlans) {
            val allocation = if (fp.dataSectors == 0) ByteArray(0) else longAd(fp.file.size, fp.dataBlock, 0)
            writeBlock(
                device,
                PARTITION_START + fp.feBlock,
                fileEntry(
                    location = fp.feBlock,
                    fileType = 5,
                    infoLength = fp.file.size,
                    timestamp = UdfTimestamp.fromEpochSeconds(fp.file.modified.coerceAtLeast(0)),
                    allocation = allocation,
                    parentBlock = 0,
                ),
            )
            if (fp.dataSectors > 0) writeFileData(device, fp)
        }
        device.sync()
    }

    // ---- 用于规划的内部类 ----

    private class DirPlan(
        val dir: IsoDir,
        val parent: DirPlan?,
        val isoId: ByteArray,
        val jolietId: ByteArray,
    ) {
        /** 路径表编号（宽度优先、从 1 开始的编号） */
        var number = 0
        var feBlock = 0L
        var dataBlock = 0L
        var dataSectors = 0
        var dataBytes = 0
        var isoExtent = 0L
        var jolietExtent = 0L
        var isoSize = 0L
        var jolietSize = 0L
        var isoRecords: List<RecordSpec> = emptyList()
        var jolietRecords: List<RecordSpec> = emptyList()
        var isoData = ByteArray(0)
        var jolietData = ByteArray(0)
        val subdirs = ArrayList<DirPlan>()
        val files = ArrayList<FilePlan>()
    }

    private class FilePlan(val file: IsoFile, val isoId: ByteArray, val jolietId: ByteArray) {
        var feBlock = 0L
        var dataBlock = 0L
        var dataSectors = 0
    }

    /** 单个 ISO9660 目录记录的规划。extent 之后再解析 */
    private class RecordSpec(
        val name: ByteArray,
        val mtime: Long,
        /** "." 为 1、".." 为 2、其他为 0 */
        val dot: Int,
        val dirPlan: DirPlan?,
        val filePlan: FilePlan?,
        /** Rock Ridge 的原始 UTF-8 名称（"." / ".." 为 null） */
        val rrName: ByteArray?,
        /** 根目录的 "." 记录需要 SP 条目 */
        val rootDot: Boolean,
    )

    private fun buildSpecs(dp: DirPlan, joliet: Boolean): List<RecordSpec> {
        val out = ArrayList<RecordSpec>()
        out.add(RecordSpec(byteArrayOf(0), dp.dir.modified, 1, dp, null, null, dp.parent == null))
        out.add(RecordSpec(byteArrayOf(1), dp.dir.modified, 2, dp.parent, null, null, false))
        for (sub in dp.subdirs) {
            val rr = if (joliet) null else sub.dir.name.toByteArray(Charsets.UTF_8)
            out.add(RecordSpec(if (joliet) sub.jolietId else sub.isoId, sub.dir.modified, 0, sub, null, rr, false))
        }
        for (fp in dp.files) {
            val rr = if (joliet) null else fp.file.name.toByteArray(Charsets.UTF_8)
            out.add(RecordSpec(if (joliet) fp.jolietId else fp.isoId, fp.file.modified, 0, null, fp, rr, false))
        }
        // "." 与 ".." 之后，按标识符的字节顺序排列（ISO9660 的规定）
        val head = out.take(2)
        val rest = out.drop(2).sortedWith { a, b -> compareNameBytes(a.name, b.name) }
        return head + rest
    }

    private fun resolveSpec(dp: DirPlan, spec: RecordSpec, joliet: Boolean): Triple<Long, Long, Boolean> {
        return when {
            spec.dot == 1 -> {
                val p = if (joliet) dp.jolietExtent to dp.jolietSize else dp.isoExtent to dp.isoSize
                Triple(p.first, p.second, true)
            }

            spec.dot == 2 -> {
                val parent = dp.parent ?: dp
                val p = if (joliet) parent.jolietExtent to parent.jolietSize else parent.isoExtent to parent.isoSize
                Triple(p.first, p.second, true)
            }

            spec.dirPlan != null -> {
                val p = if (joliet) spec.dirPlan.jolietExtent to spec.dirPlan.jolietSize
                else spec.dirPlan.isoExtent to spec.dirPlan.isoSize
                Triple(p.first, p.second, true)
            }

            else -> {
                val fp = spec.filePlan!!
                // 空文件按 ISO9660 惯例使用 extent 0
                val extent = if (fp.file.size == 0L) 0L else PARTITION_START + fp.dataBlock
                Triple(extent, fp.file.size, false)
            }
        }
    }

    // ---- ISO9660 ----

    private fun dirDataSize(specs: List<RecordSpec>, rockRidge: Boolean): Int {
        var off = 0
        for (spec in specs) {
            val len = recordLength(spec.name.size, spec.rrName?.size, spec.rootDot, rockRidge)
            // 记录不能跨越扇区边界
            if ((off % SECTOR) + len > SECTOR) off = ((off / SECTOR) + 1) * SECTOR
            off += len
        }
        return alignSector(off.toLong()).toInt()
    }

    private fun buildDirectory(dp: DirPlan, joliet: Boolean): ByteArray {
        val specs = if (joliet) dp.jolietRecords else dp.isoRecords
        val total = (if (joliet) dp.jolietSize else dp.isoSize).toInt()
        val out = ByteArray(total)
        var off = 0
        for (spec in specs) {
            val (extent, size, isDir) = resolveSpec(dp, spec, joliet)
            val rec = isoRecord(spec.name, extent, size, isDir, spec.mtime, spec.rrName, spec.rootDot, !joliet)
            if ((off % SECTOR) + rec.size > SECTOR) off = ((off / SECTOR) + 1) * SECTOR
            if (off + rec.size > total) throw IOException("directory data exceeds plan")
            rec.copyInto(out, off)
            off += rec.size
        }
        return out
    }

    /** ISO9660 的目录记录。非 Joliet 时附加最小的 Rock Ridge（SP/PX/TF/RR/NM）。 */
    private fun isoRecord(
        name: ByteArray,
        extent: Long,
        size: Long,
        isDir: Boolean,
        mtime: Long,
        rrName: ByteArray?,
        rootDot: Boolean,
        rockRidge: Boolean,
    ): ByteArray {
        val base = 33 + name.size + (if (name.size % 2 == 0) 1 else 0)
        val body = ArrayList<ByteArray>()
        if (rockRidge) {
            if (rootDot) body.add(spEntry())
            body.add(pxEntry(if (isDir) 0x41ED else 0x81A4, if (isDir) 2 else 1, 0, 0, 0))
            body.add(tfEntry(mtime))
            val maxName = if (rrName != null && rrName.isNotEmpty()) {
                (255 - base - (if (rootDot) 7 else 0) - 44 - 12 - 5 - 5 - 1).coerceAtLeast(0)
            } else {
                0
            }
            if (rrName != null && rrName.isNotEmpty() && maxName > 0) {
                body.add(rrEntry(0x89))
                body.add(nmEntry(truncateUtf8(rrName, maxName)))
            } else {
                body.add(rrEntry(0x81))
            }
        }
        val susp = concat(body)
        if (base + susp.size > 255) throw IOException("directory record exceeds 255 bytes")
        val pad = if (susp.size % 2 == 1) 1 else 0
        val out = ByteArray(base + susp.size + pad)
        out[0] = out.size.toByte()
        out[1] = 0
        both32(extent).copyInto(out, 2)
        both32(size).copyInto(out, 10)
        iso7(mtime).copyInto(out, 18)
        out[25] = (if (isDir) 0x02 else 0x00).toByte()
        out[26] = 0
        out[27] = 0
        both16(1).copyInto(out, 28)
        out[32] = name.size.toByte()
        name.copyInto(out, 33)
        if (name.size % 2 == 0) out[33 + name.size] = 0
        susp.copyInto(out, base)
        return out
    }

    private fun recordLength(
        nameLen: Int,
        rrNameLen: Int?,
        rootDot: Boolean,
        rockRidge: Boolean,
    ): Int {
        val base = 33 + nameLen + (if (nameLen % 2 == 0) 1 else 0)
        if (!rockRidge) return base
        val maxName = if (rrNameLen != null && rrNameLen > 0) {
            (255 - base - (if (rootDot) 7 else 0) - 44 - 12 - 5 - 5 - 1).coerceAtLeast(0)
        } else {
            0
        }
        val susp = (if (rootDot) 7 else 0) + 44 + 12 +
            if (rrNameLen != null && rrNameLen > 0 && maxName > 0) 5 + 5 + minOf(rrNameLen, maxName) else 5
        return base + susp + (susp % 2)
    }

    private fun spEntry(): ByteArray = susp("SP", byteArrayOf(0xBE.toByte(), 0xEF.toByte(), 0))
    private fun rrEntry(flags: Int): ByteArray = susp("RR", byteArrayOf(flags.toByte()))
    private fun tfEntry(mtime: Long): ByteArray = susp("TF", byteArrayOf(0x02) + iso7(mtime))
    private fun nmEntry(name: ByteArray): ByteArray = susp("NM", byteArrayOf(0) + name)
    private fun pxEntry(mode: Int, links: Int, uid: Int, gid: Int, serial: Int): ByteArray =
        susp("PX", both32(mode.toLong()) + both32(links.toLong()) + both32(uid.toLong()) + both32(gid.toLong()) + both32(serial.toLong()))

    private fun susp(sig: String, body: ByteArray): ByteArray {
        require(body.size + 4 <= 255) { "SUSP entry too long" }
        val d = ByteArray(body.size + 4)
        sig.toByteArray(Charsets.US_ASCII).copyInto(d, 0)
        d[2] = (body.size + 4).toByte()
        d[3] = 1
        body.copyInto(d, 4)
        return d
    }

    private fun concat(items: List<ByteArray>): ByteArray {
        val n = items.sumOf { it.size }
        val out = ByteArray(n)
        var p = 0
        for (b in items) {
            b.copyInto(out, p)
            p += b.size
        }
        return out
    }

    /** 截断到 max 字节以内，避免在 UTF-8 字符中间截断 */
    private fun truncateUtf8(bytes: ByteArray, max: Int): ByteArray {
        if (bytes.size <= max) return bytes
        var n = max.coerceAtLeast(0)
        while (n > 0 && n < bytes.size && (bytes[n].toInt() and 0xC0) == 0x80) n--
        return bytes.copyOf(n)
    }

    private fun volumeDescriptor(
        capacity: Long,
        volumeId: String,
        now: Long,
        pathSize: Long,
        pathL: Long,
        pathM: Long,
        rootPlan: DirPlan,
        joliet: Boolean,
    ): ByteArray {
        val d = ByteArray(SECTOR)
        d[0] = (if (joliet) 2 else 1).toByte()
        "CD001".toByteArray(Charsets.US_ASCII).copyInto(d, 1)
        d[6] = 1
        if (joliet) ucs2Fill(d, 8, 32, "MOBURN") else asciiFill(d, 8, 32, "MOBURN")
        if (joliet) ucs2Fill(d, 40, 32, volumeId) else asciiFill(d, 40, 32, volumeId)
        // 卷空间大小是整张盘
        both32(capacity).copyInto(d, 80)
        if (joliet) "%/E".toByteArray(Charsets.US_ASCII).copyInto(d, 88)
        both16(1).copyInto(d, 120)
        both16(1).copyInto(d, 124)
        both16(SECTOR).copyInto(d, 128)
        both32(pathSize).copyInto(d, 132)
        le32(d, 140, pathL)
        be32(d, 148, pathM)
        val rootRec = isoRecord(
            byteArrayOf(0),
            if (joliet) rootPlan.jolietExtent else rootPlan.isoExtent,
            if (joliet) rootPlan.jolietSize else rootPlan.isoSize,
            true,
            now,
            null,
            false,
            false,
        )
        rootRec.copyInto(d, 156)
        if (joliet) {
            ucs2Fill(d, 190, 128, "MOBURN")
            ucs2Fill(d, 318, 128, "")
            ucs2Fill(d, 446, 128, "")
            ucs2Fill(d, 574, 128, "MOBURN")
            ucs2Fill(d, 702, 37, "")
            ucs2Fill(d, 739, 37, "")
            ucs2Fill(d, 776, 37, "")
        } else {
            asciiFill(d, 190, 128, "MOBURN")
            asciiFill(d, 318, 128, "")
            asciiFill(d, 446, 128, "")
            asciiFill(d, 574, 128, "MOBURN")
            asciiFill(d, 702, 37, "")
            asciiFill(d, 739, 37, "")
            asciiFill(d, 776, 37, "")
        }
        iso17(now).copyInto(d, 813)
        iso17(now).copyInto(d, 830)
        iso17(0).copyInto(d, 847)
        iso17(0).copyInto(d, 864)
        d[881] = 1
        return d
    }

    private fun isoTerminator(): ByteArray {
        val d = ByteArray(SECTOR)
        d[0] = 255.toByte()
        "CD001".toByteArray(Charsets.US_ASCII).copyInto(d, 1)
        d[6] = 1
        return d
    }

    private fun pathTable(dirPlans: List<DirPlan>, joliet: Boolean, little: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        for (dp in dirPlans) {
            val name = if (joliet) dp.jolietId else dp.isoId
            val extent = if (joliet) dp.jolietExtent else dp.isoExtent
            val parent = (dp.parent ?: dp).number
            out.write(pathRecord(name, extent, parent, little))
        }
        val bytes = out.toByteArray()
        val padded = ByteArray(alignSector(bytes.size.toLong()).toInt())
        bytes.copyInto(padded)
        return padded
    }

    private fun pathRecord(name: ByteArray, extent: Long, parent: Int, little: Boolean): ByteArray {
        val out = ByteArray(pathRecordSize(name.size))
        out[0] = name.size.toByte()
        out[1] = 0
        putInt(out, 2, extent.toInt(), little)
        putShort(out, 6, parent, little)
        name.copyInto(out, 8)
        return out
    }

    private fun pathRecordSize(nameLen: Int): Int = 8 + nameLen + (if (nameLen % 2 == 1) 1 else 0)

    // ---- UDF ----

    private fun vrs(id: String): ByteArray {
        val d = ByteArray(SECTOR)
        d[0] = 0
        id.toByteArray(Charsets.US_ASCII).copyInto(d, 1)
        d[6] = 1
        return d
    }

    private fun udfPvd(volumeId: String, timestamp: UdfTimestamp): ByteArray {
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
        return UdfTag.wrap(TAG_PVD, rev.tagVersion, 1, UDF_VDS_LBA, d.copyOfRange(16, d.size))
    }

    private fun iuvd(volumeId: String): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 2)
        // UDF 2.2.5: IUVD 的实现标识符为 "*UDF LV Info"
        val suffix = ByteArray(8)
        suffix[0] = rev.minor.toByte()
        suffix[1] = rev.major.toByte()
        UdfEntityId(identifier = "*UDF LV Info", suffix = suffix).toBytes().copyInto(d, 20)
        charset("OSTA Compressed Unicode").copyInto(d, 52)
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 116)
        return UdfTag.wrap(TAG_IUVD, rev.tagVersion, 1, UDF_VDS_LBA + 1, d.copyOfRange(16, d.size))
    }

    private fun partitionDescriptor(partitionLength: Long, bitmapSectors: Int): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 3)
        put16(d, 20, 1)
        put16(d, 22, 0)
        UdfEntityId(identifier = "+" + rev.nsr).toBytes().copyInto(d, 24)
        // 未分配区域用空间位图管理
        shortAd(bitmapSectors.toLong() * SECTOR, BITMAP_BLOCK).copyInto(d, 56)
        put32(d, 184, 1) // read-only
        put32(d, 188, PARTITION_START.toInt())
        put32(d, 192, partitionLength.toInt())
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 196)
        return UdfTag.wrap(TAG_PD, rev.tagVersion, 1, UDF_VDS_LBA + 2, d.copyOfRange(16, d.size))
    }

    private fun lvd(volumeId: String): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 4)
        charset("OSTA Compressed Unicode").copyInto(d, 20)
        UdfDString.encodePadded(volumeId, 128).copyInto(d, 84)
        put32(d, 212, SECTOR)
        UdfEntityId.ostaUdfCompliant(minor = rev.minor, major = rev.major).toBytes().copyInto(d, 216)
        longAd(2048, FSD_BLOCK, 0).copyInto(d, 248)
        put32(d, 264, 6)
        put32(d, 268, 1)
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 272)
        put32(d, 432, SECTOR) // integrity extent 的长度（字节。LVID 占 1 个扇区）
        put32(d, 436, (UDF_VDS_LBA + 6).toInt()) // LVID 的位置
        d[440] = 1
        d[441] = 6
        put16(d, 442, 1)
        put16(d, 444, 0)
        return UdfTag.wrap(TAG_LVD, rev.tagVersion, 1, UDF_VDS_LBA + 3, d.copyOfRange(16, d.size))
    }

    private fun usd(): ByteArray {
        val d = ByteArray(24)
        put32(d, 16, 5)
        put32(d, 20, 0)
        return UdfTag.wrap(TAG_USD, rev.tagVersion, 1, UDF_VDS_LBA + 4, d.copyOfRange(16, d.size))
    }

    private fun terminating(): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, 6)
        return UdfTag.wrap(TAG_TD, rev.tagVersion, 1, UDF_VDS_LBA + 5, d.copyOfRange(16, d.size))
    }

    private fun lvid(partitionLength: Long, usedBlocks: Long, timestamp: UdfTimestamp): ByteArray {
        val d = ByteArray(512)
        timestamp.toBytes().copyInto(d, 16)
        put32(d, 28, 1) // closed
        put64(d, 32, 0)
        put32(d, 72, 1) // number of partitions
        put32(d, 76, (partitionLength - usedBlocks).toInt()) // free space
        put32(d, 80, usedBlocks.toInt()) // space used
        UdfEntityId(identifier = "*MOBURN UDF").toBytes().copyInto(d, 84)
        return UdfTag.wrap(TAG_LVID, rev.tagVersion, 1, UDF_VDS_LBA + 6, d.copyOfRange(16, d.size))
    }

    private fun avdpDescriptor(location: Long): ByteArray {
        val d = ByteArray(512)
        put32(d, 16, UDF_VDS_LENGTH.toInt())
        put32(d, 20, UDF_VDS_LBA.toInt())
        put32(d, 24, 0)
        put32(d, 28, 0)
        return UdfTag.wrap(TAG_AVDP, rev.tagVersion, 1, location, d.copyOfRange(16, d.size))
    }

    private fun fsd(volumeId: String, rootFeBlock: Long, timestamp: UdfTimestamp): ByteArray {
        val d = ByteArray(512)
        timestamp.toBytes().copyInto(d, 16)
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
        UdfEntityId.ostaUdfCompliant(minor = rev.minor, major = rev.major).toBytes().copyInto(d, 416)
        return UdfTag.wrap(TAG_FSD, rev.tagVersion, 1, FSD_BLOCK, d.copyOfRange(16, d.size))
    }

    /** UDF 1.02 的 File Entry（tag 261）。allocation 为 1 个 long_ad */
    private fun fileEntry(
        location: Long,
        fileType: Int,
        infoLength: Long,
        timestamp: UdfTimestamp,
        allocation: ByteArray,
        parentBlock: Long,
    ): ByteArray {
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
        put16(icb, 18, 1) // flags: long_ad
        icb.copyInto(d, 16)
        put32(d, 36, 0)
        put32(d, 40, 0)
        put32(d, 44, 0x1CE7) // owner/group/other rwx
        put16(d, 48, 2)
        d[50] = 0
        d[51] = 0
        put32(d, 52, 0)
        put64(d, 56, infoLength)
        put64(d, 64, infoLength)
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

    private fun fid(location: Long, characteristics: Int, icb: ByteArray, name: String): ByteArray {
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

    private fun spaceBitmap(bits: Long, bytes: Int, usedThrough: Long): ByteArray {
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
        return UdfTag.wrap(TAG_SPACE_BITMAP, rev.tagVersion, 1, BITMAP_BLOCK, d.copyOfRange(16, d.size))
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

    // ---- UDF 分区内的数据 ----

    private fun buildDirData(dp: DirPlan, parentFeBlock: Long): ByteArray {
        val out = ByteArray(dp.dataSectors * SECTOR)
        var block = 0
        var off = 0

        fun place(size: Int, build: (location: Long) -> ByteArray) {
            val aligned = align4(size)
            val fid = build(dp.dataBlock + block)
            if (fid.size > size) throw IOException("UDF FID size exceeds plan")
            fid.copyInto(out, block * SECTOR + off)
            off += aligned
        }

        // 父目录。名称为空，characteristics 置 parent + directory 位
        place(align4(38)) { loc ->
            fid(loc, 0x0A, longAd(2048, parentFeBlock, 0), "")
        }
        for (sub in dp.subdirs) {
            place(fidSize(sub.dir.name)) { loc ->
                fid(loc, 0x02, longAd(2048, sub.feBlock, 0), sub.dir.name)
            }
        }
        for (fp in dp.files) {
            place(fidSize(fp.file.name)) { loc ->
                fid(loc, 0x00, longAd(2048, fp.feBlock, 0), fp.file.name)
            }
        }
        return out
    }

    private fun writeFileData(device: SectorDevice, fp: FilePlan) {
        val source = fp.file.source ?: throw IOException("no file content available: ${fp.file.name}")
        source.open().use { input ->
            var remaining = fp.file.size
            var lba = PARTITION_START + fp.dataBlock
            while (remaining > 0) {
                val n = minOf(SECTOR.toLong(), remaining).toInt()
                val buf = ByteArray(SECTOR)
                var read = 0
                while (read < n) {
                    val r = input.read(buf, read, n - read)
                    if (r < 0) throw IOException("file ended unexpectedly: ${fp.file.name}")
                    read += r
                }
                device.write(lba, buf, 0, 1)
                remaining -= n
                lba++
            }
        }
    }

    private fun fidSize(name: String): Int = align4(38 + UdfDString.encode(name).size)

    private fun dirBlockCount(fidSizes: List<Int>): Int {
        var blocks = 1
        var off = 0
        for (size in fidSizes) {
            off += align4(size)
            if (off > SECTOR) {
                blocks++
                off %= SECTOR
            }
        }
        return blocks
    }

    private fun dirEndOffset(fidSizes: List<Int>): Int {
        var block = 0
        var off = 0
        for (size in fidSizes) {
            off += align4(size)
            if (off > SECTOR) {
                block++
                off %= SECTOR
            }
        }
        return block * SECTOR + off
    }

    // ---- 名称 ----

    private fun uniqueFileId(name: String, used: MutableSet<String>): Pair<String, ByteArray> {
        val dot = name.lastIndexOf('.')
        val baseRaw = if (dot > 0) name.substring(0, dot) else name
        val extRaw = if (dot > 0) name.substring(dot + 1) else ""
        var base = sanitize(baseRaw).take(8).ifEmpty { "FILE" }
        val ext = sanitize(extRaw).take(3)
        var n = 0
        while (true) {
            val id = if (ext.isEmpty()) "$base.;1" else "$base.$ext;1"
            if (used.add(id)) return id to id.toByteArray(Charsets.US_ASCII)
            n++
            val suffix = "_$n"
            base = (sanitize(baseRaw).take(8 - suffix.length).ifEmpty { "F" } + suffix).take(8)
        }
    }

    private fun uniqueDirId(name: String, used: MutableSet<String>): Pair<String, ByteArray> {
        var base = sanitize(name).take(8).ifEmpty { "DIR" }
        var n = 0
        while (true) {
            if (used.add(base)) return base to base.toByteArray(Charsets.US_ASCII)
            n++
            val suffix = "_$n"
            base = (sanitize(name).take(8 - suffix.length).ifEmpty { "D" } + suffix).take(8)
        }
    }

    private fun uniqueJolietName(name: String, used: MutableSet<String>): ByteArray {
        var base = cleanJoliet(name).take(64).ifEmpty { "X" }
        var n = 0
        while (true) {
            val s = if (n == 0) base else (base.take(64 - 3 - n.toString().length) + "~$n")
            val bytes = ucs2Bytes(s)
            val key = s.lowercase(Locale.US)
            if (used.add(key)) return bytes
            n++
        }
    }

    private fun cleanJoliet(s: String): String {
        val b = StringBuilder()
        for (ch in s) {
            b.append(
                if (ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' ||
                    ch == '"' || ch == '<' || ch == '>' || ch == '|' || ch.code < 0x20
                ) {
                    '_'
                } else {
                    ch
                },
            )
        }
        return b.toString().trimEnd('.', ' ').ifEmpty { "X" }
    }

    private fun sanitize(s: String): String {
        val b = StringBuilder()
        for (ch in s.uppercase(Locale.US)) {
            b.append(if (ch in 'A'..'Z' || ch in '0'..'9' || ch == '_') ch else '_')
        }
        return b.toString()
    }

    // ---- 其他工具函数 ----

    private fun compareNameBytes(a: ByteArray, b: ByteArray): Int {
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val c = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (c != 0) return c
        }
        return a.size - b.size
    }

    private fun align4(n: Int): Int = (n + 3) and -4

    private fun alignSector(bytes: Long): Long = ((bytes + SECTOR - 1) / SECTOR) * SECTOR

    private fun sectorsFor(bytes: Long): Long = if (bytes <= 0) 0 else (bytes + SECTOR - 1) / SECTOR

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

    private fun putInt(d: ByteArray, off: Int, v: Int, little: Boolean) {
        if (little) {
            put32(d, off, v)
        } else {
            d[off] = ((v ushr 24) and 0xFF).toByte()
            d[off + 1] = ((v ushr 16) and 0xFF).toByte()
            d[off + 2] = ((v ushr 8) and 0xFF).toByte()
            d[off + 3] = (v and 0xFF).toByte()
        }
    }

    private fun putShort(d: ByteArray, off: Int, v: Int, little: Boolean) {
        if (little) {
            put16(d, off, v)
        } else {
            d[off] = ((v shr 8) and 0xFF).toByte()
            d[off + 1] = (v and 0xFF).toByte()
        }
    }

    private fun le32(d: ByteArray, off: Int, v: Long) {
        put32(d, off, v.toInt())
    }

    private fun be32(d: ByteArray, off: Int, v: Long) {
        d[off] = ((v shr 24) and 0xFF).toByte()
        d[off + 1] = ((v shr 16) and 0xFF).toByte()
        d[off + 2] = ((v shr 8) and 0xFF).toByte()
        d[off + 3] = (v and 0xFF).toByte()
    }

    private fun both16(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    private fun both32(v: Long): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    private fun asciiFill(d: ByteArray, off: Int, len: Int, s: String) {
        java.util.Arrays.fill(d, off, off + len, ' '.code.toByte())
        val b = s.toByteArray(Charsets.US_ASCII)
        b.copyInto(d, off, 0, minOf(b.size, len))
    }

    private fun ucs2Fill(d: ByteArray, off: Int, len: Int, s: String) {
        java.util.Arrays.fill(d, off, off + len, ' '.code.toByte())
        var i = off
        while (i + 1 < off + len) {
            d[i] = 0
            d[i + 1] = 0x20
            i += 2
        }
        val b = ucs2Bytes(s)
        b.copyInto(d, off, 0, minOf(b.size, len))
    }

    private fun ucs2Bytes(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (ch in s) {
            val c = if (ch.code > 0xFFFF || ch.code in 0xD800..0xDFFF) '?'.code else ch.code
            out.write((c shr 8) and 0xFF)
            out.write(c and 0xFF)
        }
        return out.toByteArray()
    }

    private fun iso7(epoch: Long): ByteArray {
        val c = Calendar.getInstance().apply { timeInMillis = epoch.coerceAtLeast(0) * 1000 }
        val offset = (c.get(Calendar.ZONE_OFFSET) + c.get(Calendar.DST_OFFSET)) / (15 * 60 * 1000)
        return byteArrayOf(
            (c.get(Calendar.YEAR) - 1900).toByte(),
            (c.get(Calendar.MONTH) + 1).toByte(),
            c.get(Calendar.DAY_OF_MONTH).toByte(),
            c.get(Calendar.HOUR_OF_DAY).toByte(),
            c.get(Calendar.MINUTE).toByte(),
            c.get(Calendar.SECOND).toByte(),
            offset.toByte(),
        )
    }

    private fun iso17(epoch: Long): ByteArray {
        if (epoch <= 0) return "0000000000000000".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = epoch * 1000 }
        val s = String.format(
            Locale.US,
            "%04d%02d%02d%02d%02d%02d00",
            c.get(Calendar.YEAR),
            c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH),
            c.get(Calendar.HOUR_OF_DAY),
            c.get(Calendar.MINUTE),
            c.get(Calendar.SECOND),
        )
        return s.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
    }
}
