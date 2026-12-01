package com.uyatame.ucrt.iso

import com.uyatame.ucrt.burn.SectorDevice
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.Calendar
import java.util.IdentityHashMap
import java.util.Locale

/**
 * 写入 ISO9660 Level 3 + Joliet + Rock Ridge 的单会话。
 *
 * 多会话时直接引用既有文件的 extent，只把目录在新会话中重建
 * （目录的元数据很小，这样做更简单也更安全）。
 * 只把新文件的数据追加到新会话的后面。
 */
class IsoWriteOptions(
    /** 新会话的起始 LBA（空盘为 0）。PVD 放在 sessionStart + 16 */
    val sessionStart: Long,
    val volumeId: String = "MOBURN_DATA",
    val applicationId: String = "MOBURN",
    /** Unix epoch 秒 */
    val now: Long = System.currentTimeMillis() / 1000,
    val rockRidge: Boolean = true,
    val joliet: Boolean = true,
    val verify: Boolean = false,
    /**
     * DVD-RW (restricted overwrite) / DVD+RW 只能以 32 KiB 单位写入。
     * 指定 16 时，新文件的位置与写入的断点对齐到 16 扇区。
     * 为 1 时照旧（用于 CD-R / DVD-R）。
     */
    val packetSectors: Int = 1,
    /** 测试用：单条 ISO 目录记录的最大字节数。默认接近 4 GiB-1。 */
    val maxFileExtentBytes: Long = 0xFFFFF800L,
)

class MetadataBlock(val lba: Long, val data: ByteArray)

class PlacedFile(val file: IsoFile, val lba: Long)

class IsoLayout internal constructor(
    val sessionStart: Long,
    /** 包含此会话的盘的末端 LBA（不含） */
    val totalSectors: Long,
    internal val metadata: List<MetadataBlock>,
    internal val files: List<PlacedFile>,
    val warnings: List<String>,
    val volumeId: String,
    /** 写入断点（扇区）。DVD-RW RO / DVD+RW 为 16（32 KiB） */
    val packetSectors: Int = 1,
) {
    val sessionSectors: Long get() = totalSectors - sessionStart
}

object IsoWriter {
    private const val SECTOR = 2048
    private const val SYSTEM_AREA = 16
    /** genisoimage -joliet-long 的上限 */
    private const val JOLIET_MAX_CHARS = 103

    fun plan(root: IsoDir, opt: IsoWriteOptions, capacitySectors: Long): IsoLayout {
        require(opt.sessionStart >= 0) { "sessionStart must be >= 0" }
        require(root.name.isEmpty()) { "root name must be empty" }
        require(capacitySectors > 0)

        val warnings = ArrayList<String>()
        val packet = opt.packetSectors.coerceAtLeast(1)
        // 多 extent 的切分必须按扇区对齐，否则 extentSectorOffset 会重叠。
        val extentLimit = (opt.maxFileExtentBytes.coerceIn(SECTOR.toLong(), 0xFFFFF800L) / SECTOR) * SECTOR
        val dirPlans = ArrayList<DirPlan>()
        val dirByNode = IdentityHashMap<IsoDir, DirPlan>()
        val filePlans = ArrayList<FilePlan>()
        val fileByNode = IdentityHashMap<IsoFile, FilePlan>()
        val seenFiles = java.util.Collections.newSetFromMap(IdentityHashMap<IsoFile, Boolean>())

        val rootPlan = DirPlan(root, null, byteArrayOf(0), byteArrayOf(0), 1, 1, 0)
        dirPlans.add(rootPlan)
        dirByNode[root] = rootPlan

        // 以广度优先确定目录与子项的名称
        var index = 0
        while (index < dirPlans.size) {
            val plan = dirPlans[index++]
            val usedIso = HashSet<String>()
            val usedJoliet = HashSet<String>()
            usedIso.add("") // 不使用空名称
            val children = plan.dir.sortedChildren()

            for (child in children) {
                when (child) {
                    is IsoDir -> {
                        if (child.name.isEmpty() || child.name == "." || child.name == "..") {
                            throw IOException("invalid directory name: '${child.name}'")
                        }
                        if (child === plan.dir) throw IOException("directory loop: ${child.name}")
                        if (dirByNode.containsKey(child)) throw IOException("directory is cyclic: ${child.name}")
                        val depth = plan.depth + 1
                        if (depth > 64) throw IOException("directory is too deep (max 64 levels): ${child.name}")
                        val isoId = uniqueDirId(child.name, usedIso)
                        val jolietId = uniqueJolietName(child.name, usedJoliet)
                        val dp = DirPlan(child, plan, isoId.second, jolietId, 0, 0, depth)
                        plan.subdirs.add(dp)
                        dirPlans.add(dp)
                        dirByNode[child] = dp
                        if (child.name.length > JOLIET_MAX_CHARS) warnings.add("Joliet name truncated because it is too long: ${child.name}")
                    }

                    is IsoFile -> {
                        if (child.name.isEmpty() || child.name == "." || child.name == "..") {
                            throw IOException("invalid file name: '${child.name}'")
                        }
                        if (!seenFiles.add(child)) throw IOException("same file appears in multiple places: ${child.name}")
                        if (child.isNew && child.source == null) {
                            throw IOException("new file has no source: ${child.name}")
                        }
                        val isoId = uniqueFileId(child.name, usedIso).second
                        val jolietId = uniqueJolietName(child.name, usedJoliet)
                        val fp = FilePlan(child, isoId, jolietId)
                        plan.files.add(fp)
                        filePlans.add(fp)
                        fileByNode[child] = fp
                        if (child.name.length > JOLIET_MAX_CHARS) warnings.add("Joliet name truncated because it is too long: ${child.name}")
                    }

                    else -> throw IOException("unknown ISO node")
                }
            }
        }

        if (dirPlans.size > 0xFFFF) throw IOException("too many directories: ${dirPlans.size}")
        // 路径表的编号（广度优先的顺序）
        dirPlans.forEachIndexed { i, dp ->
            dp.isoNumber = i + 1
            dp.jolietNumber = i + 1
        }

        // 先确定记录的长度（extent 的值不影响长度）
        for (dp in dirPlans) {
            dp.isoRecords = buildSpecs(dp, dirByNode, fileByNode, joliet = false, extentLimit)
            dp.jolietRecords = if (opt.joliet) buildSpecs(dp, dirByNode, fileByNode, joliet = true, extentLimit) else emptyList()
            dp.isoSize = directoryDataSize(dp.isoRecords) { spec ->
                recordLength(spec.name.size, spec.rrName?.size, spec.rootDot, opt.rockRidge)
            }
            dp.jolietSize = if (opt.joliet) {
                directoryDataSize(dp.jolietRecords) { spec ->
                    recordLength(spec.name.size, null, false, false)
                }
            } else 0
        }

        // 路径表的实际大小（放置时向上取整到扇区，但大小字段是实际字节数）
        val isoPathSize = dirPlans.sumOf { pathRecordSize(it.isoId.size) }.toLong()
        val jolietPathSize = if (opt.joliet) dirPlans.sumOf { pathRecordSize(it.jolietId.size) }.toLong() else 0

        var next = opt.sessionStart
        next += SYSTEM_AREA
        val pvdLba = next
        next += 1
        val svdLba = if (opt.joliet) next else 0
        if (opt.joliet) next += 1
        next += 1 // terminator

        val isoPathLLba = next
        next += sectorsFor(isoPathSize)
        val isoPathMLba = next
        next += sectorsFor(isoPathSize)
        val jolietPathLLba = if (opt.joliet) next else 0
        if (opt.joliet) next += sectorsFor(jolietPathSize)
        val jolietPathMLba = if (opt.joliet) next else 0
        if (opt.joliet) next += sectorsFor(jolietPathSize)

        for (dp in dirPlans) {
            dp.isoExtent = next
            next += sectorsFor(dp.isoSize)
            if (opt.joliet) {
                dp.jolietExtent = next
                next += sectorsFor(dp.jolietSize)
            }
        }

        // 新文件的 extent。既有文件保持读取到的位置
        for (dp in dirPlans) {
            for (fp in dp.files.sortedBy { it.isoId.joinToString("") { b -> "%02x".format(b) } }) {
                if (fp.file.isNew) {
                    // 空文件的 extent 置为 0（空 File Section 的惯例）
                    if (fp.file.size == 0L) {
                        fp.file.extent = 0L
                    } else {
                        // 32 KiB 数据包的盘上，文件开头也对齐到断点
                        next = alignUp(next, packet)
                        fp.file.extent = next
                        next += sectorsFor(fp.file.size)
                    }
                } else {
                    if (fp.file.size > 0 && fp.file.extent <= 0) {
                        throw IOException("existing file position is unknown: ${fp.file.name}")
                    }
                    val end = fp.file.extent + sectorsFor(fp.file.size)
                    // 相对布局（sessionStart=0）不放置旧文件，因此不会重叠
                    if (opt.sessionStart > 0 && end > opt.sessionStart) {
                        throw IOException(
                            "existing file overlaps the new session: ${fp.file.name} " +
                                "(end ${end} > session start ${opt.sessionStart})",
                        )
                    }
                }
            }
        }

        val total = alignUp(next, packet)
        if (total > capacitySectors) {
            throw IOException(
                "not enough capacity: need $total sectors (session start ${opt.sessionStart}), disc has $capacitySectors sectors",
            )
        }

        // 生成实际数据（extent 确定之后）
        for (dp in dirPlans) {
            dp.isoData = buildDirectory(dp, dirByNode, fileByNode, joliet = false, rockRidge = opt.rockRidge)
            if (opt.joliet) dp.jolietData = buildDirectory(dp, dirByNode, fileByNode, joliet = true, rockRidge = false)
        }

        val metadata = ArrayList<MetadataBlock>()
        metadata.add(MetadataBlock(opt.sessionStart, ByteArray(SYSTEM_AREA * SECTOR)))
        metadata.add(MetadataBlock(pvdLba, volumeDescriptorPvd(opt, total, isoPathSize, isoPathLLba, isoPathMLba, rootPlan)))
        if (opt.joliet) {
            metadata.add(
                MetadataBlock(
                    svdLba,
                    volumeDescriptorSvd(opt, total, jolietPathSize, jolietPathLLba, jolietPathMLba, rootPlan),
                ),
            )
        }
        metadata.add(MetadataBlock(pvdLba + (if (opt.joliet) 2 else 1), terminator()))
        metadata.add(MetadataBlock(isoPathLLba, pathTable(dirPlans, joliet = false, little = true)))
        metadata.add(MetadataBlock(isoPathMLba, pathTable(dirPlans, joliet = false, little = false)))
        if (opt.joliet) {
            metadata.add(MetadataBlock(jolietPathLLba, pathTable(dirPlans, joliet = true, little = true)))
            metadata.add(MetadataBlock(jolietPathMLba, pathTable(dirPlans, joliet = true, little = false)))
        }
        for (dp in dirPlans) {
            metadata.add(MetadataBlock(dp.isoExtent, dp.isoData))
            if (opt.joliet) metadata.add(MetadataBlock(dp.jolietExtent, dp.jolietData))
        }

        return IsoLayout(
            opt.sessionStart,
            total,
            metadata,
            filePlans.map { PlacedFile(it.file, it.file.extent) },
            warnings,
            opt.volumeId,
            packet,
        )
    }

    /**
     * 在可覆写的盘（DVD-RW RO / DVD+RW）上，把新会话的卷描述符
     * 复制到盘的开头（LBA 16）。旧文件的实际数据原样保留。
     */
    fun copyVolumeDescriptors(device: SectorDevice, sessionStart: Long, sectors: Int = 16) {
        require(device.blockSize == SECTOR) { "writing ISO requires 2048-byte sectors" }
        require(sessionStart > 0) { "invalid source session start: $sessionStart" }
        val d = device.read(sessionStart + 16, sectors)
        device.write(16, d)
        device.sync()
    }

    /**
     * 写入前的读取确认。尽早发现打不开/空的文件，避免浪费盘面。
     * 不读取整个长度（实际长度在写入时核对）。
     */
    fun preflight(root: IsoDir, check: () -> Unit = {}) {
        for (f in root.walkFiles()) {
            if (!f.isNew) continue
            check()
            val src = f.source ?: throw IOException("no source: ${f.name}")
            src.open().use { input ->
                val first = input.read()
                if (f.size > 0 && first < 0) throw IOException("file is empty: ${f.name}")
                if (f.size == 0L && first >= 0) throw IOException("file size changed: ${f.name}")
            }
        }
    }

    fun write(
        layout: IsoLayout,
        device: SectorDevice,
        onProgress: (Float) -> Unit = {},
        check: () -> Unit = {},
        onDataWritten: () -> Unit = {},
    ) {
        require(device.blockSize == SECTOR) { "writing ISO requires 2048-byte sectors" }
        var next = layout.sessionStart
        val total = (layout.totalSectors - layout.sessionStart).coerceAtLeast(1)
        val packet = layout.packetSectors.coerceAtLeast(1)
        var done = 0L

        fun writeChunk(lba: Long, data: ByteArray, off: Int, blocks: Int) {
            check()
            device.write(lba, data, off, blocks)
            done += blocks
            onProgress((done.toFloat() / total).coerceIn(0f, 0.98f))
        }

        if (packet > 1) {
            // DVD-RW RO / DVD+RW: 只能以 32 KiB 的断点写入。
            // 把元数据与其间的 0 合并进一个缓冲区，按数据包为单位写入。
            val metaEnd = layout.metadata.maxOfOrNull { it.lba + it.data.size / device.blockSize }
                ?: layout.sessionStart
            if (metaEnd > layout.sessionStart) {
                val blocks = metaEnd - layout.sessionStart
                val raw = ByteArray((blocks * SECTOR).toInt())
                for (block in layout.metadata) {
                    block.data.copyInto(raw, ((block.lba - layout.sessionStart) * SECTOR).toInt())
                }
                val aligned = alignUp(blocks, packet)
                val buf = if (aligned > blocks) raw.copyOf((aligned * SECTOR).toInt()) else raw
                var lba = layout.sessionStart
                var off = 0
                while (off < buf.size) {
                    val n = minOf(packet, (buf.size - off) / SECTOR)
                    writeChunk(lba, buf, off, n)
                    lba += n
                    off += n * SECTOR
                }
                next = layout.sessionStart + aligned
            }
        } else {
            fun writeBlock(lba: Long, data: ByteArray) {
                check()
                require(data.size % device.blockSize == 0) { "block size mismatch: ${data.size}" }
                device.write(lba, data)
                done += data.size / device.blockSize
                onProgress((done.toFloat() / total).coerceIn(0f, 0.98f))
            }

            fun zerosUntil(lba: Long) {
                if (lba <= next) return
                val zero = ByteArray(device.blockSize)
                while (next < lba) {
                    writeBlock(next, zero)
                    next++
                }
            }

            for (block in layout.metadata.sortedBy { it.lba }) {
                if (block.lba < next) throw IOException("metadata overlap at LBA ${block.lba}")
                zerosUntil(block.lba)
                writeBlock(block.lba, block.data)
                next = block.lba + block.data.size / device.blockSize
            }
        }

        for (pf in layout.files.filter { it.file.isNew && it.file.size > 0 }.sortedBy { it.lba }) {
            if (pf.lba < next) throw IOException("file overlap at LBA ${pf.lba}")
            writeFile(layout, pf, device, ::writeChunk, check, packet)
            next = pf.lba + alignUp(sectorsFor(pf.file.size), packet)
        }

        if (packet == 1) {
            val zero = ByteArray(device.blockSize)
            while (next < layout.totalSectors) {
                writeChunk(next, zero, 0, 1)
                next++
            }
        }
        onDataWritten()
        device.sync()
        onProgress(1f)
    }

    fun verify(
        layout: IsoLayout,
        device: SectorDevice,
        check: () -> Unit = {},
        onProgress: (Float) -> Unit = {},
    ) {
        require(device.blockSize == SECTOR) { "verifying ISO requires 2048-byte sectors" }
        val pvd = device.read(layout.sessionStart + 16, 1)
        if (String(pvd, 1, 5, Charsets.US_ASCII) != "CD001") {
            throw IOException("PVD not found")
        }
        val totalBytes = layout.files.filter { it.file.isNew }.sumOf { it.file.size }
        var doneBytes = 0L
        for (pf in layout.files.filter { it.file.isNew }) {
            val src = pf.file.source ?: continue
            var left = pf.file.size
            var lba = pf.lba
            src.open().use { input ->
                val buf = ByteArray(SECTOR * 64)
                while (left > 0) {
                    check()
                    val wantBlocks = minOf(64L, (left + SECTOR - 1) / SECTOR).toInt()
                    val got = device.read(lba, wantBlocks)
                    val n = minOf(left, wantBlocks.toLong() * SECTOR).toInt()
                    var off = 0
                    while (off < n) {
                        val r = input.read(buf, off, n - off)
                        if (r < 0) throw EOFException("verify: ${pf.file.name} is now shorter")
                        off += r
                    }
                    var i = 0
                    while (i < n) {
                        if (got[i] != buf[i]) throw IOException("verify failed: ${pf.file.name} LBA $lba")
                        i++
                    }
                    left -= n
                    doneBytes += n
                    if (totalBytes > 0) onProgress((doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f))
                    lba += wantBlocks
                }
                if (input.read() >= 0) throw IOException("verify: ${pf.file.name} is now longer")
            }
        }
        onProgress(1f)
    }

    private fun writeFile(
        layout: IsoLayout,
        pf: PlacedFile,
        device: SectorDevice,
        writeChunk: (Long, ByteArray, Int, Int) -> Unit,
        check: () -> Unit,
        packet: Int,
    ) {
        val src = pf.file.source ?: return
        val total = pf.file.size
        if (total == 0L) {
            src.open().use { input ->
                if (input.read() >= 0) throw IOException("${pf.file.name} grew during reading")
            }
            return
        }
        val chunkBytes = if (packet > 1) SECTOR * packet else SECTOR * 32
        var left = total
        var lba = pf.lba
        src.open().use { input ->
            val buf = ByteArray(chunkBytes)
            while (left > 0) {
                check()
                val n = minOf(left, chunkBytes.toLong()).toInt()
                var off = 0
                while (off < n) {
                    val r = input.read(buf, off, n - off)
                    if (r < 0) throw EOFException("${pf.file.name} ended prematurely")
                    off += r
                }
                // 数据包盘上，最后不满的数据也以 0 填充，作为一个数据包写入。
                // 布局侧已把文件大小向上取整到数据包边界。
                val blocks = if (packet > 1) packet else (n + SECTOR - 1) / SECTOR
                java.util.Arrays.fill(buf, n, blocks * SECTOR, 0)
                writeChunk(lba, buf, 0, blocks)
                left -= n
                lba += blocks
            }
            if (left == 0L && input.read() >= 0) {
                throw IOException("${pf.file.name} grew during reading")
            }
        }
    }

    private class DirPlan(
        val dir: IsoDir,
        val parent: DirPlan?,
        val isoId: ByteArray,
        val jolietId: ByteArray,
        var isoNumber: Int,
        var jolietNumber: Int,
        val depth: Int,
    ) {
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

    private class FilePlan(val file: IsoFile, val isoId: ByteArray, val jolietId: ByteArray)

    private enum class Dot { SELF, PARENT, NONE }

    private class RecordSpec(
        val name: ByteArray,
        val isDir: Boolean,
        val mtime: Long,
        val rrName: ByteArray?,
        val dirPlan: DirPlan? = null,
        val filePlan: FilePlan? = null,
        val dot: Dot = Dot.NONE,
        val rootDot: Boolean = false,
        /** multi-extent 时相对于文件开头的起始扇区 */
        val extentSectorOffset: Long = 0,
        /** 该记录表示的字节数；-1 表示整个文件 */
        val recordSize: Long = -1,
        /** 还有后续 extent（flag 0x80） */
        val multiExtent: Boolean = false,
    )

    private fun buildSpecs(
        dp: DirPlan,
        dirByNode: IdentityHashMap<IsoDir, DirPlan>,
        fileByNode: IdentityHashMap<IsoFile, FilePlan>,
        joliet: Boolean,
        maxFileExtent: Long,
    ): List<RecordSpec> {
        val out = ArrayList<RecordSpec>()
        out.add(
            RecordSpec(
                byteArrayOf(0),
                true,
                dp.dir.modified,
                null,
                dirPlan = dp,
                dot = Dot.SELF,
                rootDot = dp.parent == null,
            ),
        )
        out.add(
            RecordSpec(
                byteArrayOf(1),
                true,
                dp.dir.modified,
                null,
                dirPlan = dp.parent ?: dp,
                dot = Dot.PARENT,
            ),
        )
        for (sub in dp.subdirs) {
            out.add(
                RecordSpec(
                    if (joliet) sub.jolietId else sub.isoId,
                    true,
                    sub.dir.modified,
                    if (joliet) null else sub.dir.name.toByteArray(Charsets.UTF_8),
                    dirPlan = sub,
                ),
            )
        }
        for (fp in dp.files) {
            if (fp.file.size <= maxFileExtent) {
                out.add(
                    RecordSpec(
                        if (joliet) fp.jolietId else fp.isoId,
                        false,
                        fp.file.modified,
                        if (joliet) null else fp.file.name.toByteArray(Charsets.UTF_8),
                        filePlan = fp,
                    ),
                )
            } else {
                var offset = 0L
                while (offset < fp.file.size) {
                    val length = minOf(maxFileExtent, fp.file.size - offset)
                    val last = offset + length >= fp.file.size
                    out.add(
                        RecordSpec(
                            if (joliet) fp.jolietId else fp.isoId,
                            false,
                            fp.file.modified,
                            if (joliet) null else fp.file.name.toByteArray(Charsets.UTF_8),
                            filePlan = fp,
                            extentSectorOffset = offset / SECTOR,
                            recordSize = length,
                            multiExtent = !last,
                        ),
                    )
                    offset += length
                }
            }
        }
        // "." 和 ".." 之后按标识符的字节顺序排列（ISO9660 的规定）
        val head = out.take(2)
        val rest = out.drop(2).sortedWith { a, b ->
            val n = minOf(a.name.size, b.name.size)
            var i = 0
            var cmp = 0
            while (i < n && cmp == 0) {
                cmp = (a.name[i].toInt() and 0xFF) - (b.name[i].toInt() and 0xFF)
                i++
            }
            if (cmp != 0) cmp else a.name.size - b.name.size
        }
        return head + rest
    }

    /** 目录记录不能跨越 2048 字节扇区；计算时也要把填充算进去。 */
    private fun directoryDataSize(
        specs: List<RecordSpec>,
        recordLength: (RecordSpec) -> Int,
    ): Long {
        var off = 0L
        for (spec in specs) {
            val len = recordLength(spec).toLong()
            if (off % SECTOR + len > SECTOR) off = align(off, SECTOR.toLong())
            off += len
        }
        return align(off, SECTOR.toLong())
    }

    private fun buildDirectory(
        dp: DirPlan,
        dirByNode: IdentityHashMap<IsoDir, DirPlan>,
        fileByNode: IdentityHashMap<IsoFile, FilePlan>,
        joliet: Boolean,
        rockRidge: Boolean,
    ): ByteArray {
        val specs = if (joliet) dp.jolietRecords else dp.isoRecords
        val out = ByteArrayOutputStream()
        for (spec in specs) {
            val (extent, size, isDir) = when {
                spec.dot == Dot.SELF -> Triple(
                    if (joliet) dp.jolietExtent else dp.isoExtent,
                    if (joliet) dp.jolietSize else dp.isoSize,
                    true,
                )
                spec.dot == Dot.PARENT -> Triple(
                    if (joliet) (dp.parent ?: dp).jolietExtent else (dp.parent ?: dp).isoExtent,
                    if (joliet) (dp.parent ?: dp).jolietSize else (dp.parent ?: dp).isoSize,
                    true,
                )
                spec.dirPlan != null -> Triple(
                    if (joliet) spec.dirPlan.jolietExtent else spec.dirPlan.isoExtent,
                    if (joliet) spec.dirPlan.jolietSize else spec.dirPlan.isoSize,
                    true,
                )
                else -> {
                    val fp = spec.filePlan!!
                    Triple(
                        fp.file.extent + spec.extentSectorOffset,
                        if (spec.recordSize >= 0) spec.recordSize else fp.file.size,
                        false,
                    )
                }
            }
            val rec = record(
                name = spec.name,
                extent = extent,
                size = size,
                isDir = isDir,
                mtime = spec.mtime,
                rrName = spec.rrName,
                rootDot = spec.rootDot,
                rockRidge = rockRidge,
                multiExtent = spec.multiExtent,
            )
            val remain = SECTOR - (out.size() % SECTOR)
            if (rec.size > remain) out.write(ByteArray(remain))
            out.write(rec)
        }
        val bytes = out.toByteArray()
        val size = align(bytes.size.toLong(), SECTOR.toLong()).toInt()
        if (size == bytes.size) return bytes
        val padded = ByteArray(size)
        bytes.copyInto(padded)
        return padded
    }

    private fun record(
        name: ByteArray,
        extent: Long,
        size: Long,
        isDir: Boolean,
        mtime: Long,
        rrName: ByteArray?,
        rootDot: Boolean,
        rockRidge: Boolean,
        multiExtent: Boolean,
    ): ByteArray {
        val base = 33 + name.size + (if (name.size % 2 == 0) 1 else 0)
        val body = ArrayList<ByteArray>()
        if (rockRidge) {
            if (rootDot) body.add(spEntry())
            body.add(pxEntry(if (isDir) 0x41ED else 0x81A4, if (isDir) 2 else 1, 0, 0, 0))
            body.add(tfEntry(mtime))
            // RR + NM。装不进 255 字节的名称只把 NM 侧缩短
            // 末尾可能还有偶数化的填充，因此留出 1 字节余量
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
        if (out.size > 255) throw IOException("directory record exceeds 255 bytes")
        out[0] = out.size.toByte()
        out[1] = 0
        both32(extent).copyInto(out, 2)
        both32(size).copyInto(out, 10)
        iso7(mtime).copyInto(out, 18)
        out[25] = ((if (isDir) 0x02 else 0x00) or (if (multiExtent) 0x80 else 0x00)).toByte()
        out[26] = 0
        out[27] = 0
        both16(1).copyInto(out, 28)
        out[32] = name.size.toByte()
        name.copyInto(out, 33)
        if (name.size % 2 == 0) out[33 + name.size] = 0
        susp.copyInto(out, base)
        return out
    }

    private fun recordLength(nameLen: Int, rrNameLen: Int?, rootDot: Boolean, rockRidge: Boolean): Int {
        val base = 33 + nameLen + (if (nameLen % 2 == 0) 1 else 0)
        if (!rockRidge) return base
        var susp = if (rootDot) 7 else 0
        susp += 44 + 12 + 5
        if (rrNameLen != null && rrNameLen > 0) {
            val maxName = (255 - base - susp - 5 - 1).coerceAtLeast(0)
            if (maxName > 0) susp += 5 + minOf(rrNameLen, maxName)
        }
        if (susp % 2 == 1) susp++
        return base + susp
    }

    private fun pathTable(dirPlans: List<DirPlan>, joliet: Boolean, little: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        for (dp in dirPlans) {
            val name = if (joliet) dp.jolietId else dp.isoId
            val extent = if (joliet) dp.jolietExtent else dp.isoExtent
            val parent = if (dp.parent == null) dp else dp.parent
            val rec = pathRecord(name, extent, if (joliet) parent.jolietNumber else parent.isoNumber, little)
            out.write(rec)
        }
        val bytes = out.toByteArray()
        val size = align(bytes.size.toLong(), SECTOR.toLong()).toInt()
        val padded = ByteArray(size)
        bytes.copyInto(padded)
        return padded
    }

    private fun pathRecord(name: ByteArray, extent: Long, parent: Int, little: Boolean): ByteArray {
        val size = 8 + name.size + (if (name.size % 2 == 1) 1 else 0)
        val out = ByteArray(size)
        out[0] = name.size.toByte()
        out[1] = 0
        putInt(out, 2, extent.toInt(), little)
        putShort(out, 6, parent, little)
        name.copyInto(out, 8)
        return out
    }

    private fun pathRecordSize(nameLen: Int): Int = 8 + nameLen + (if (nameLen % 2 == 1) 1 else 0)

    private fun volumeDescriptorPvd(
        opt: IsoWriteOptions,
        total: Long,
        pathSize: Long,
        pathL: Long,
        pathM: Long,
        root: DirPlan,
    ): ByteArray = volumeDescriptor(opt, total, pathSize, pathL, pathM, root, joliet = false)

    private fun volumeDescriptorSvd(
        opt: IsoWriteOptions,
        total: Long,
        pathSize: Long,
        pathL: Long,
        pathM: Long,
        root: DirPlan,
    ): ByteArray = volumeDescriptor(opt, total, pathSize, pathL, pathM, root, joliet = true)

    private fun volumeDescriptor(
        opt: IsoWriteOptions,
        total: Long,
        pathSize: Long,
        pathL: Long,
        pathM: Long,
        root: DirPlan,
        joliet: Boolean,
    ): ByteArray {
        val d = ByteArray(SECTOR)
        d[0] = (if (joliet) 2 else 1).toByte()
        "CD001".toByteArray(Charsets.US_ASCII).copyInto(d, 1)
        d[6] = 1
        if (joliet) ucs2(d, 8, 32, "MOBURN") else ascii(d, 8, 32, "MOBURN")
        if (joliet) ucs2(d, 40, 32, opt.volumeId) else ascii(d, 40, 32, opt.volumeId)
        // 72-79 未使用，80-87 是 Volume Space Size（8 字节、两端表示）
        both32(total).copyInto(d, 80)
        if (joliet) {
            "%/E".toByteArray(Charsets.US_ASCII).copyInto(d, 88)
        }
        both16(1).copyInto(d, 120)
        both16(1).copyInto(d, 124)
        both16(SECTOR).copyInto(d, 128)
        both32(pathSize).copyInto(d, 132)
        le32(d, 140, pathL)
        le32(d, 144, 0)
        be32(d, 148, pathM)
        be32(d, 152, 0)
        val rootRec = record(
            byteArrayOf(0),
            if (joliet) root.jolietExtent else root.isoExtent,
            if (joliet) root.jolietSize else root.isoSize,
            true,
            opt.now,
            null,
            false,
            false,
            false,
        )
        rootRec.copyInto(d, 156)
        // 190-317 volume set ID、318-445 publisher、446-573 data preparer、574-701 application ID
        if (joliet) {
            ucs2(d, 190, 128, "MOBURN")
            ucs2(d, 318, 128, "")
            ucs2(d, 446, 128, "")
            ucs2(d, 574, 128, opt.applicationId)
            // 702-738 copyright、739-775 abstract、776-812 bibliographic
            ucs2(d, 702, 37, "")
            ucs2(d, 739, 37, "")
            ucs2(d, 776, 37, "")
        } else {
            ascii(d, 190, 128, "MOBURN")
            ascii(d, 318, 128, "")
            ascii(d, 446, 128, "")
            ascii(d, 574, 128, opt.applicationId)
            ascii(d, 702, 37, "")
            ascii(d, 739, 37, "")
            ascii(d, 776, 37, "")
        }
        // 813 creation、830 modification、847 expiration、864 effective、881 file structure version
        iso17(opt.now).copyInto(d, 813)
        iso17(opt.now).copyInto(d, 830)
        iso17(0).copyInto(d, 847)
        iso17(0).copyInto(d, 864)
        d[881] = 1
        return d
    }

    private fun terminator(): ByteArray {
        val d = ByteArray(SECTOR)
        d[0] = 255.toByte()
        "CD001".toByteArray(Charsets.US_ASCII).copyInto(d, 1)
        d[6] = 1
        return d
    }

    private fun spEntry(): ByteArray = susp("SP", byteArrayOf(0xBE.toByte(), 0xEF.toByte(), 0))
    private fun rrEntry(flags: Int): ByteArray = susp("RR", byteArrayOf(flags.toByte()))
    private fun tfEntry(mtime: Long): ByteArray = susp("TF", byteArrayOf(0x02) + iso7(mtime))
    private fun nmEntry(name: ByteArray): ByteArray = susp("NM", byteArrayOf(0) + name)
    private fun pxEntry(mode: Int, links: Int, uid: Int, gid: Int, serial: Int): ByteArray =
        susp("PX", both32(mode.toLong()) + both32(links.toLong()) + both32(uid.toLong()) + both32(gid.toLong()) + both32(serial.toLong()))

    private fun susp(sig: String, body: ByteArray): ByteArray {
        require(body.size + 4 <= 255) { "SUSP entry too long" }
        val out = ByteArray(4 + body.size)
        out[0] = sig[0].code.toByte()
        out[1] = sig[1].code.toByte()
        out[2] = out.size.toByte()
        out[3] = 1
        body.copyInto(out, 4)
        return out
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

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
            val id = base
            if (used.add(id)) return id to id.toByteArray(Charsets.US_ASCII)
            n++
            val suffix = "_$n"
            base = (sanitize(name).take(8 - suffix.length).ifEmpty { "D" } + suffix).take(8)
        }
    }

    private fun uniqueJolietName(name: String, used: MutableSet<String>): ByteArray {
        var base = cleanJoliet(name).take(JOLIET_MAX_CHARS).ifEmpty { "X" }
        var n = 0
        while (true) {
            val s = if (n == 0) base else (base.take(JOLIET_MAX_CHARS - 3 - n.toString().length) + "~$n")
            val bytes = ucs2Bytes(s)
            val key = s.lowercase(Locale.US)
            if (used.add(key)) return bytes
            n++
        }
    }

    private fun cleanJoliet(s: String): String {
        val b = StringBuilder()
        for (ch in s) {
            b.append(if (ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' ||
                ch == '"' || ch == '<' || ch == '>' || ch == '|' || ch.code < 0x20
            ) '_' else ch)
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

    /** 截断到 max 字节以内，避免在 UTF-8 字符中间截断 */
    private fun truncateUtf8(bytes: ByteArray, max: Int): ByteArray {
        if (bytes.size <= max) return bytes
        var n = max.coerceAtLeast(0)
        while (n > 0 && n < bytes.size && (bytes[n].toInt() and 0xC0) == 0x80) n--
        return bytes.copyOf(n)
    }

    private fun align(v: Long, unit: Long): Long = ((v + unit - 1) / unit) * unit
    private fun sectorsFor(bytes: Long): Long = if (bytes <= 0) 0 else (bytes + SECTOR - 1) / SECTOR
    private fun sectorsFor(bytes: Int): Long = sectorsFor(bytes.toLong())
    private fun alignUp(v: Long, unit: Int): Long {
        val u = unit.coerceAtLeast(1).toLong()
        return ((v + u - 1) / u) * u
    }

    private fun ascii(d: ByteArray, off: Int, len: Int, s: String) {
        java.util.Arrays.fill(d, off, off + len, ' '.code.toByte())
        val b = s.toByteArray(Charsets.US_ASCII)
        b.copyInto(d, off, 0, minOf(b.size, len))
    }

    private fun ucs2(d: ByteArray, off: Int, len: Int, s: String) {
        java.util.Arrays.fill(d, off, off + len, ' '.code.toByte())
        // UCS-2 的空格是 0x00 0x20。偶数位置放 0x00，奇数位置放 0x20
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

    private fun le32(d: ByteArray, off: Int, v: Long) {
        d[off] = (v and 0xFF).toByte()
        d[off + 1] = ((v shr 8) and 0xFF).toByte()
        d[off + 2] = ((v shr 16) and 0xFF).toByte()
        d[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun be32(d: ByteArray, off: Int, v: Long) {
        d[off] = ((v shr 24) and 0xFF).toByte()
        d[off + 1] = ((v shr 16) and 0xFF).toByte()
        d[off + 2] = ((v shr 8) and 0xFF).toByte()
        d[off + 3] = (v and 0xFF).toByte()
    }

    private fun putInt(d: ByteArray, off: Int, v: Int, little: Boolean) {
        if (little) {
            d[off] = (v and 0xFF).toByte()
            d[off + 1] = ((v ushr 8) and 0xFF).toByte()
            d[off + 2] = ((v ushr 16) and 0xFF).toByte()
            d[off + 3] = ((v ushr 24) and 0xFF).toByte()
        } else {
            d[off] = ((v ushr 24) and 0xFF).toByte()
            d[off + 1] = ((v ushr 16) and 0xFF).toByte()
            d[off + 2] = ((v ushr 8) and 0xFF).toByte()
            d[off + 3] = (v and 0xFF).toByte()
        }
    }

    private fun putShort(d: ByteArray, off: Int, v: Int, little: Boolean) {
        if (little) {
            d[off] = (v and 0xFF).toByte()
            d[off + 1] = ((v shr 8) and 0xFF).toByte()
        } else {
            d[off] = ((v shr 8) and 0xFF).toByte()
            d[off + 1] = (v and 0xFF).toByte()
        }
    }

    private fun iso7(epoch: Long): ByteArray {
        val c = Calendar.getInstance().apply { timeInMillis = epoch * 1000 }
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
        val c = Calendar.getInstance().apply { timeInMillis = epoch * 1000 }
        val offset = (c.get(Calendar.ZONE_OFFSET) + c.get(Calendar.DST_OFFSET)) / (15 * 60 * 1000)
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
        return s.toByteArray(Charsets.US_ASCII) + byteArrayOf(offset.toByte())
    }
}