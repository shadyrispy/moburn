package com.uyatame.ucrt.burn

import com.uyatame.ucrt.R
import com.uyatame.ucrt.S
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoLayout
import com.uyatame.ucrt.iso.IsoReader
import com.uyatame.ucrt.iso.IsoWriteOptions
import com.uyatame.ucrt.iso.IsoWriter
import com.uyatame.ucrt.iso.SessionMerger
import com.uyatame.ucrt.usb.ScsiException
import com.uyatame.ucrt.usb.UsbScsiDrive
import com.uyatame.ucrt.udf.UdfReader
import com.uyatame.ucrt.hfs.HfsReader
import com.uyatame.ucrt.hfs.HfsClassicReader
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** 数据盘的状态。用于写入前的判断 */
class DataDiscState(
    val driveName: String,
    val profile: Int,
    val profileName: String,
    /** 0 = 空、1 = 可追加写入、2 = 已关闭 */
    val status: Int,
    /** 最后一个会话的状态（0=空、1=未完成、2=预约/损伤、3=完成） */
    val lastSessionState: Int,
    val erasable: Boolean,
    val isDvd: Boolean,
    val capacitySectors: Long,
    /** 既有最后一个会话的起始位置（空盘为 0） */
    val oldSessionStart: Long,
    /** READ DISC INFORMATION 的最后一个读出区位置（未知时为 0） */
    val lastLeadOut: Long,
    /** 新会话的写入起始位置（CD 的 NWA / DVD 的预约轨道开头） */
    val nextSessionStart: Long,
    val nwa: Long,
    val lastTrack: Int,
    val sessions: Int,
    /** 最后一个会话的第一个轨道号（未知时为 0） */
    val lastSessionFirstTrack: Int,
    val freeBlocks: Long,
    /** 该介质是否支持数据写入 */
    val supported: Boolean,
    /** 能否读取既有会话 */
    val readable: Boolean,
    /** 从追加写入位置看，已使用扇区数的估计值 */
    val usedSectors: Long,
    /**
     * 可覆写盘（DVD-RW RO / DVD+RW / DVD-RAM / BD-RE）。
     * 不增加会话，在原地把 ISO 逐步扩展（保留旧文件的实际数据）。
     */
    val overwrite: Boolean,
    /** 是否为可擦除（初始化）的盘 */
    val canErase: Boolean,
    /** 已写入的最后一个块（寻找 VAT 的线索） */
    val lastRecorded: Long = 0,
    /** 没有 ISO9660、只有 UDF 的盘（只读） */
    val udfOnly: Boolean = false,
    /** 只有 HFS+ / HFSX 的盘（只读） */
    val hfsOnly: Boolean = false,
    /** 检测到的文件系统显示名 */
    val filesystem: String = "",
    /** 只是残留了一个空的预约轨道，可以照常继续追加写入 */
    val resumable: Boolean = false,
) {
    val blank: Boolean get() = status == 0

    /** 盘上是否存在可读取的 ISO9660 卷。擦除后的 DVD-RW 可能仍报告非空状态。 */
    val hasIso: Boolean get() = filesystem.startsWith("ISO9660")

    /** 盘上是否存在 UDF 卷（包括 ISO+UDF bridge）。 */
    val hasUdf: Boolean get() = filesystem.contains("UDF")

    val appendable: Boolean get() = when {
        overwrite -> status in 1..2 && readable
        udfOnly || hfsOnly -> false
        else -> status == 1
    }
    val closed: Boolean get() = status == 2

    /** 当前状态能否使用 ISO9660 写入器。 */
    val canBurnIso: Boolean get() = supported && writable && !udfOnly && !hfsOnly &&
        !(hasIso && hasUdf) &&
        (hasIso || status == 0 || (overwrite && !hasIso))

    /** 当前状态能否把预生成镜像写到 LBA 0（空白/擦除后的可覆写盘）。 */
    val canWriteRawImage: Boolean get() = supported && writable && !udfOnly && !hfsOnly &&
        (status == 0 || (overwrite && !hasIso))

    val writable: Boolean get() = when {
        overwrite -> status in 0..2
        udfOnly || hfsOnly -> false
        else -> status in 0..1
    }
}

enum class DataFilesystem {
    ISO9660,
    UDF_BRIDGE,
    UDF_1_02,
    UDF_2_01,
    UDF_2_50,
    UDF_2_60,
    UDF_VAT,
}

class DataBurnOptions(
    /** 写入后关闭盘面（之后无法追加写入）。为 false 时保持可追加写入的状态 */
    val finalize: Boolean = false,
    val testWrite: Boolean = false,
    val verify: Boolean = true,
    /** 写入速度（倍速）。为 0 时使用偏安全的默认值（CD 8x / DVD 4x） */
    val speedX: Int = 0,
    val volumeId: String = "MOBURN_DATA",
    /** 测试用的覆写指定。-1 时由驱动器决定 */
    val sessionStartOverride: Long = -1,
    /** 文件系统。ISO9660 以外的类型会生成 UDF 镜像并进行 raw 写入 */
    val filesystem: DataFilesystem = DataFilesystem.ISO9660,
)

class DataBurnResult(
    val state: DataDiscState,
    val layout: IsoLayout,
    val sessionStart: Long,
    /** 文件名被截断等：写入成功但应告知用户的注意事项 */
    val warnings: List<String> = emptyList(),
)

/** 调试用 raw 镜像写入的结果 */
class RawImageBurnResult(
    val state: DataDiscState,
    val sessionStart: Long,
    val sectors: Int,
    val udfVersion: String?,
    val topLevel: List<String>,
    val verifyError: String? = null,
)

/**
 * 数据盘的写入。
 *
 * - 空盘：单会话
 * - 追加写入：用 IsoReader 读取既有会话，只把新文件写入新会话
 * - CD-R 用 TAO + 2048 字节；DVD-R/DVD+R/BD 等按对应数据包大小写入。
 * - 写入后关闭会话（finalize=false 时保持可追加写入）。
 */
class DataBurner(
    private val drive: UsbScsiDrive,
    private val log: (String) -> Unit = {},
) {
    companion object {
        // MMC 的当前 profile（0x0009 = CD-R、0x000A = CD-RW 等）
        const val CD_R = 0x0009
        const val CD_RW = 0x000A
        const val DVD_R = 0x0011
        /** DVD-R sequential recording。写入步骤与 DVD-R 相同，但 profile 不同 */
        const val DVD_R_SEQ = 0x000B
        const val DVD_RW_SEQ = 0x0014
        const val DVD_RW_RESTRICTED = 0x0013
        const val DVD_RAM = 0x0012
        const val DVD_PLUS_RW = 0x001A
        const val DVD_PLUS_R = 0x001B
        /** MMC 的 DVD+R DL 只有 0x002B；0x001C..0x001F 是保留值。 */
        const val DVD_PLUS_R_DL = 0x002B
        const val BD_R = 0x0041
        /** BD-R RRM（随机记录模式）；不是双层专用 profile。 */
        const val BD_R_2 = 0x0042
        const val BD_RE = 0x0043

        private const val CD_CAPACITY = 360_000L // 80 分钟
        private const val DVD_CAPACITY = 2_298_496L // 4.7GB 单面单层
        private const val DVD_DL_CAPACITY = 4_173_824L // 8.5GB 双层
        private const val DVD_RAM_CAPACITY = 2_295_104L
        private const val BD_CAPACITY = 12_219_392L // 25GB 单面单层
        private const val BD_DL_CAPACITY = 24_438_784L

        private fun isDvdProfile(p: Int) =
            p in setOf(0x000B, 0x0010, 0x0011, 0x0012, 0x0013, 0x0014, DVD_PLUS_RW, 0x001B, 0x002B) ||
                isBdProfile(p)

        private fun isBdProfile(p: Int) = p == BD_R || p == BD_R_2 || p == BD_RE

        /**
         * 支持写入的 profile。某些驱动器会把可写入的 CD-R/DVD-R
         * 报告成 CD-ROM/DVD-ROM，因此盘未关闭时也放行。
         * 可覆写的 RW 盘即使处于关闭状态（status=2）也能在原地扩展。
         */
        /** SCSI 的 no media / not ready 错误。 */
        fun isNoMediaError(e: Throwable): Boolean =
            e is ScsiException && e.senseKey == 2 && (e.asc == 0x3A || e.asc == 0x04)

        internal fun isSupportedProfile(p: Int, status: Int): Boolean = when (p) {
            CD_R, DVD_R, DVD_R_SEQ, DVD_RW_SEQ, DVD_RW_RESTRICTED, DVD_PLUS_RW,
            DVD_RAM, DVD_PLUS_R, DVD_PLUS_R_DL,
            BD_R, BD_R_2, BD_RE,
            -> status in 0..2
            CD_RW -> status in 0..2
            0x0008, 0x0010 -> status in 0..1
            else -> false
        }

        /** 可覆写的盘（不增加会话，原地扩展 ISO） */
        private fun isOverwriteProfile(p: Int) =
            p == DVD_RW_RESTRICTED || p == DVD_PLUS_RW || p == DVD_RAM || p == BD_RE

        /** 可擦除（初始化）的盘 */
        private fun isErasableProfile(p: Int) =
            p == CD_RW || p == DVD_RW_SEQ || p == DVD_RW_RESTRICTED || p == DVD_PLUS_RW ||
                p == DVD_RAM || p == BD_RE

        /** 即使驱动器对空盘的 READ CAPACITY 返回 1，也按盘片类型取常识性的容量 */
        fun chooseCapacity(
            isDvd: Boolean,
            lastLeadOut: Long,
            readCapacity: Long,
            profile: Int = 0,
        ): Long = when {
            isBdProfile(profile) -> when {
                lastLeadOut in 8_000_000..40_000_000 -> lastLeadOut
                readCapacity in 8_000_000..40_000_000 -> readCapacity
                readCapacity > 20_000_000 -> BD_DL_CAPACITY
                else -> BD_CAPACITY
            }
            profile == DVD_RAM -> when {
                lastLeadOut in 1_000_000..3_000_000 -> lastLeadOut
                readCapacity in 1_000_000..3_000_000 -> readCapacity
                else -> DVD_RAM_CAPACITY
            }
            profile == DVD_PLUS_R_DL -> when {
                lastLeadOut in 3_000_000..5_000_000 -> lastLeadOut
                readCapacity in 3_000_000..5_000_000 -> readCapacity
                else -> DVD_DL_CAPACITY
            }
            isDvd -> when {
                lastLeadOut in 1_000_000..3_000_000 -> lastLeadOut
                readCapacity in 1_000_000..3_000_000 -> readCapacity
                else -> DVD_CAPACITY
            }
            else -> when {
                lastLeadOut in 100_000..450_000 -> lastLeadOut
                readCapacity in 100_000..450_000 -> readCapacity
                else -> CD_CAPACITY
            }
        }
    }

    /**
     * 有些光驱在 stopped/刚上电时会把「GET CONFIGURATION」直接报成无介质，
     * 但盘其实在托盘里。先发一次 START UNIT，再重试几次；无效则按无盘处理。
     */
    private fun openProfile(): Int {
        val first = try {
            drive.currentProfile()
        } catch (e: Throwable) {
            if (!isNoMediaError(e)) throw e
            0
        }
        if (first != 0) return first
        // 新 DVD-R 空盘的启动/识别可能明显慢于普通读取。growisofs 也会
        // 在「无介质」时先 LOAD TRAY 再 wait_for_unit；这里给到 ~20 秒。
        repeat(10) {
            runCatching { drive.startUnit() }
            // TUR 的 NOT READY（2/04 becoming ready）也要等，不能只看 profile。
            val ready = runCatching { drive.testUnitReady() }.isSuccess
            val p = runCatching { drive.currentProfile() }.getOrDefault(0)
            if (p != 0 && ready) return p
            if (p != 0) {
                // profile 已有但未 ready：继续等 ready，避免读到一半放弃。
                runCatching { waitReady(40) }
                return p
            }
            Thread.sleep(1500)
        }
        return 0
    }

    private fun noMediaState(): DataDiscState = DataDiscState(
        driveName = drive.name,
        profile = 0,
        profileName = S(R.string.no_media),
        status = 0,
        lastSessionState = 0,
        erasable = false,
        isDvd = false,
        capacitySectors = 0,
        oldSessionStart = 0,
        lastLeadOut = 0,
        nextSessionStart = 0,
        nwa = -1,
        lastTrack = 0,
        sessions = 0,
        lastSessionFirstTrack = 0,
        freeBlocks = -1,
        supported = false,
        readable = false,
        usedSectors = 0,
        overwrite = false,
        canErase = false,
        filesystem = "",
    )

    fun probe(): DataDiscState {
        val profile = openProfile()
        if (profile == 0) return noMediaState()
        val feature21 = runCatching { drive.hasFeature(0x21) }.getOrNull()
        if (feature21 != null) log("disc: feature 21h (incremental streaming)=$feature21")
        val isDvd = isDvdProfile(profile)
        val info = try {
            drive.readDiscInfo(msf = !isDvd)
        } catch (e: Throwable) {
            if (!isNoMediaError(e)) throw e
            // 新盘偶发 2/3A 抖动：再等一轮再读；仍失败才按无介质处理。
            runCatching { drive.startUnit() }
            runCatching { waitReady(60) }
            val retry = try {
                drive.readDiscInfo(msf = !isDvd)
            } catch (e2: Throwable) {
                if (isNoMediaError(e2)) return noMediaState()
                throw e2
            }
            retry
        }
        val readCap = runCatching {
            val (blocks, _) = drive.readCapacity()
            // READ CAPACITY 的块数就是扇区数。不因 2352/2048 的差异而虚增
            blocks
        }.getOrElse {
            log("disc: READ CAPACITY failed: ${it.message}")
            -1L
        }
        // 有些驱动器对空盘的 READ CAPACITY 会返回 1 等值。CD 优先使用 DISC INFORMATION 的
        // 「最后可写入的读出区位置」（ATIP 容量），只有没有该值时才用默认容量。
        val capacity = chooseCapacity(isDvd, info.lastLeadOut, readCap, profile)
        val formatDevice = UsbSectorDevice(drive, capacity)
        val hasIso = runCatching { IsoReader.volumeSectors(formatDevice, 0) > 0 }.getOrDefault(false)
        val udfVersion = UdfReader.detect(formatDevice, capacity)
        val hfsVersion = if (!hasIso && udfVersion == null) {
            HfsReader.detect(formatDevice, capacity)
                ?: HfsClassicReader.detect(formatDevice, capacity)
        } else {
            null
        }
        // growisofs 同款：用 READ FORMAT CAPACITIES 判断 DVD-RW/BD-RE 的真实
        // 格式状态。快速擦除后的盘可能 status=0 但描述符状态不是「已格式化」。
        var formatState = -1
        if (profile == DVD_RW_SEQ || profile == DVD_RW_RESTRICTED || profile == BD_RE) {
            runCatching { drive.readFormatCapacities() }
                .onSuccess { formatState = it.formattedState }
                .onFailure { log("disc: read format capacities failed: ${it.message}") }
            if (formatState >= 0) log("disc: format state=$formatState (2=formatted)")
            if (formatState in 0..1) {
                log("disc: media reports blank but format state is $formatState; writing may need a full format")
            }
        }
        val udfOnly = udfVersion != null && !hasIso
        val hfsOnly = hfsVersion != null && !hasIso && udfVersion == null
        val filesystem = when {
            hasIso && udfVersion != null -> "ISO9660 + UDF $udfVersion"
            hasIso -> "ISO9660"
            udfOnly -> "UDF $udfVersion"
            hfsOnly -> hfsVersion
            else -> ""
        }

        val overwrite = isOverwriteProfile(profile) && !udfOnly && !hfsOnly
        // DVD-RW RO / DVD+RW 在某些驱动器上无法使用 0xFF 的轨道信息。
        // 根据既有 ISO 的卷大小，决定下一次写入的位置。
        val volumeEnd = if (overwrite && info.status != 0) {
            runCatching { IsoReader.volumeSectors(formatDevice, 0) }
                .onFailure { log("disc: volume size read failed: ${it.message}") }
                .getOrDefault(0L)
        } else 0L

        val track = runCatching { drive.readTrackInfo(0xFF) }.getOrElse {
            log("disc: READ TRACK INFORMATION(FF) failed: ${it.message}")
            null
        }
        val track1 = runCatching { drive.readTrackInfo(1) }.getOrNull()
        val tocLeadOut = runCatching { drive.readToc() }.getOrNull()?.second?.toLong() ?: 0
        // 有些驱动器的 0xFF 会返回偏向读出区的值。把 track 1 的 LRA 和
        // TOC 的读出区也列为候选，使用其中最小的「已写入末尾」。
        var lastRecorded = listOfNotNull(
            track?.takeIf { it.lraValid }?.lra,
            track1?.takeIf { it.lraValid }?.lra,
            tocLeadOut.takeIf { it > 0 },
        ).filter { it in 1 until capacity }.minOrNull() ?: (capacity - 1)
        var oldStart = 0L
        var nextStart = track?.let { if (it.nwaValid) it.nwa else it.trackStart } ?: 0L
        var sessions = track?.session ?: 0
        var lastTrack = track?.track ?: 0
        var lastSessionFirstTrack = 0

        if (info.status != 0) {
            // CD/DVD 都先查看 TOC format 1 的多会话信息。
            // DVD-RW 的部分驱动器不返回 READ TRACK INFORMATION。
            val last = runCatching { drive.readTocLastSession() }.getOrNull()
            if (last != null) {
                lastSessionFirstTrack = last.firstTrack
                oldStart = last.startLba
                sessions = last.lastSession
            }
            // 有些驱动器的 0xFF 响应不可靠，因此沿实际轨道查找最后一个会话。
            // DVD 必定使用，CD 则作为 TOC format 1 不可用时的兜底。
            if ((isDvd || lastSessionFirstTrack == 0) && oldStart <= 0) {
                val fromTracks = lastSessionFromTracks(drive)
                if (fromTracks != null) {
                    oldStart = fromTracks.first
                    sessions = fromTracks.second
                    lastSessionFirstTrack = fromTracks.third
                }
            }
            if (oldStart <= 0 && lastSessionFirstTrack == 0) {
                // 面向 TOC format 1 不可用的驱动器：也从 TOC 的最后一个轨道查找
                val toc = runCatching { drive.readToc() }.getOrNull()
                val last = runCatching { drive.readTocLastSession() }.getOrNull()
                if (toc != null) {
                    oldStart = if (last != null) {
                        last.startLba
                    } else {
                        toc.first.firstOrNull { it.number == lastTrack }?.startLba?.toLong() ?: 0L
                    }
                }
            }
        }

        if (info.status == 0) {
            oldStart = 0
            if (nextStart < 0) nextStart = 0
        }

        if (sessions > 1) {
            // 从第 2 个会话起，track 1 的 LRA 是最初会话的末尾。
            // 最后会话的末尾是 0xFF 的 LRA 或 TOC 的读出区，
            // 若选较小的值会覆盖前一个会话。
            lastRecorded = listOfNotNull(
                track?.takeIf { it.lraValid }?.lra,
                tocLeadOut.takeIf { it > 0 },
            ).filter { it in 1 until capacity }.maxOrNull() ?: (capacity - 1)
        }

        var resumableTrack = false
        if (isDvd && info.status != 0) {
            val lastReal = lastTrackNumber()
            // 该驱动器的 READ DISC INFORMATION 会话数有时是旧值。
            // 数据盘 1 个会话 1 条轨道，因此用实际轨道数补足。
            if (lastReal > sessions) sessions = lastReal
            val nt = (lastReal + 1).coerceAtMost(99)
            val tiNext = runCatching { drive.readTrackInfo(nt) }.getOrNull()
            resumableTrack = tiNext != null && tiNext.blank && tiNext.nwaValid && tiNext.nwa > lastRecorded
            if (tiNext != null) {
                log(
                    "disc: track$nt session=${tiNext.session} start=${tiNext.trackStart} " +
                        "nwa=${tiNext.nwa}/${tiNext.nwaValid} lra=${tiNext.lra}/${tiNext.lraValid} " +
                        "blank=${tiNext.blank} free=${tiNext.freeBlocks} size=${tiNext.trackSize}",
                )
            } else {
                log("disc: track$nt read failed")
            }
        }

        if (!overwrite && isDvd && info.status == 1) {
            // 在 READ TRACK INFORMATION 不可用的驱动器上，第一个会话的
            // 起始为 0，仅凭 oldSessionStart 无法得知下一个位置。
            // 把从已写入末尾拉开读出区距离的位置作为下一个会话。
            val afterData = ((lastRecorded + 1 + 2048 + 15) / 16) * 16
            if (nextStart <= oldStart || nextStart <= lastRecorded) {
                nextStart = afterData.coerceAtMost(capacity - 1)
            }
        }

        if (overwrite) {
            // 可覆写的盘按「单会话」处理。旧文件的实际数据
            // 原样保留，把新会话放在 ISO 卷大小之后。
            oldStart = 0
            if (info.status == 0) {
                nextStart = 0
                sessions = 0
            } else {
                // 读不到 ISO 卷大小时不决定追加位置（以免损坏开头）
                nextStart = if (volumeEnd > 0) ((volumeEnd + 15) / 16) * 16 else 0
                sessions = 1
                if (lastTrack == 0) lastTrack = 1
                if (lastSessionFirstTrack == 0) lastSessionFirstTrack = 1
            }
        }

        log(
            "disc state: profile=0x%04X status=%d lastSessionState=%d erasable=%b overwrite=%b capacity=%d "
                .format(profile, info.status, info.lastSessionState, info.erasable, overwrite, capacity) +
                "oldSession=%d lastLeadOut=%d next=%d nwa=%d lastTrack=%d sessions=%d firstTrack=%d free=%d volumeEnd=%d "
                    .format(
                        oldStart, info.lastLeadOut, nextStart, track?.nwa ?: -1, lastTrack, sessions,
                        lastSessionFirstTrack, track?.freeBlocks ?: -1, volumeEnd,
                    ) +
                "fs=$filesystem udfOnly=$udfOnly lastRecorded=$lastRecorded",
        )

        return DataDiscState(
            driveName = drive.name,
            profile = profile,
            profileName = drive.profileName(profile),
            status = info.status,
            lastSessionState = info.lastSessionState,
            erasable = info.erasable,
            isDvd = isDvd,
            capacitySectors = capacity,
            oldSessionStart = oldStart,
            lastLeadOut = info.lastLeadOut,
            nextSessionStart = nextStart,
            nwa = if (overwrite) nextStart else track?.nwa ?: -1,
            lastTrack = lastTrack,
            sessions = sessions,
            lastSessionFirstTrack = lastSessionFirstTrack,
            freeBlocks = track?.freeBlocks ?: -1,
            supported = isSupportedProfile(profile, info.status),
            readable = info.status in 1..2,
            usedSectors = when {
                udfOnly || hfsOnly -> lastRecorded + 1
                overwrite -> nextStart
                info.status == 1 -> nextStart.coerceAtLeast(0)
                info.status == 2 -> oldStart
                else -> 0
            },
            overwrite = overwrite,
            canErase = info.erasable && isErasableProfile(profile),
            lastRecorded = lastRecorded,
            udfOnly = udfOnly,
            hfsOnly = hfsOnly,
            filesystem = filesystem,
            resumable = !overwrite && info.status == 1 && filesystem.isNotEmpty() && resumableTrack,
        )
    }

    /**
     * 从 1 开始依次读取实际轨道，返回最后一个会话的起始 LBA、会话号和第一个轨道号。
     * 数据盘 1 个会话 1 条轨道，因此这样可以避开 0xFF 的歧义。
     */
    private fun lastSessionFromTracks(drive: UsbScsiDrive): Triple<Long, Int, Int>? {
        val limit = 99
        var bestSession = 0
        var bestStart = Long.MAX_VALUE
        var bestFirstTrack = 0
        var misses = 0
        for (t in 1..limit) {
            val ti = runCatching { drive.readTrackInfo(t) }.getOrNull()
            if (ti == null) {
                // 空盘时从 1 开始会全部失败。不询问满 99 次。
                misses++
                if (misses >= 3) break
                continue
            }
            misses = 0
            if (ti.damage) return null
            if (ti.blank) continue
            if (ti.session > bestSession || (ti.session == bestSession && ti.trackStart < bestStart)) {
                if (ti.session > bestSession) {
                    bestSession = ti.session
                    bestStart = ti.trackStart
                    bestFirstTrack = t
                } else {
                    bestStart = minOf(bestStart, ti.trackStart)
                    bestFirstTrack = minOf(bestFirstTrack, t)
                }
            }
        }
        if (bestSession <= 0) return null
        return Triple(bestStart, bestSession, bestFirstTrack)
    }

    /**
     * 没有数据的未完成会话。写入刚开始就失败的盘会处于此状态，
     * 照旧会以「上一个会话未正常关闭」为由永远无法再写。
     * 只有在确认其中没有内容时，才擦除并恢复为空盘。
     */
    /**
     * 空、未完成的会话。写入刚开始就失败的盘会处于此状态。
     * DVD-R（0x11）无法擦除，保持拒绝；DVD-RW sequential（0x14）快速擦除后
     * 也是这个状态，但可以直接用增量写入重写，growisofs 同款行为。
     */
    private fun isEmptyOpenSession(s: DataDiscState): Boolean =
        !s.overwrite && s.status == 1 && s.lastSessionState == 1 &&
            s.sessions == 0 && s.oldSessionStart <= 0 && s.lastSessionFirstTrack == 0 &&
            s.lastTrack == 0 && s.usedSectors == 0L && s.lastLeadOut == 0L &&
            s.filesystem.isEmpty() && !s.udfOnly && !s.hfsOnly &&
            s.lastRecorded >= s.capacitySectors - 1 &&
            s.profile != DVD_RW_SEQ

    fun burn(
        added: IsoDir,
        opt: DataBurnOptions,
        onProgress: (Float) -> Unit = {},
        check: () -> Unit = {},
    ): DataBurnResult {
        // 刚放入盘时旋转可能尚未稳定
        waitReady(60, check)
        var state = probe()
        log(
            "data disc: ${state.profileName} status=${state.status} capacity=${state.capacitySectors} " +
                "oldSession=${
                    state.oldSessionStart
                } next=${state.nextSessionStart} nwa=${state.nwa} sessions=${state.sessions}",
        )
        if (isEmptyOpenSession(state)) {
            // 快速擦除无法修复。DVD-RW sequential 需完全擦除后重写。
            log("data disc: empty unfinished session; full erase required")
            throw IOException(S(R.string.data_disc_need_full_erase))
        }
        if (!isSupportedProfile(state.profile, state.status)) {
            throw IOException("data writing to this media is not supported yet: ${state.profileName}")
        }
        if (state.udfOnly) {
            throw IOException(S(R.string.data_disc_udf_readonly))
        }
        if (state.hfsOnly) {
            throw IOException(S(R.string.data_disc_hfs_readonly))
        }
        if (!state.writable) {
            throw IOException("cannot write to this disc (status=${state.status}). Erase it first")
        }
        if (!DataBurnRules.canBurnIso(state)) {
            throw IOException("disc has no writable ISO volume in the current state")
        }
        // 快速擦除后的 DVD-RW：
        // - sequential（0x14）：快速擦除本来就是为增量写入设计的，直接写；
        // - restricted overwrite（0x13）：中间态需 Quick Grow 扩展边界
        //   （growisofs minus_rw_quickgrow 同款）。无描述符才要求完全擦除。
        if (state.profile == DVD_RW_RESTRICTED) {
            val fc = runCatching { drive.readFormatCapacities() }.getOrNull()
            if (fc != null && fc.formattedState != 2) {
                when {
                    // 中间态可用 Quick Grow 扩展边界。
                    fc.quickGrowBlocks >= 0 -> {
                        log("data disc: quick grow format (state=${fc.formattedState}, grow=$fc.quickGrowBlocks)")
                        runCatching { drive.formatQuickGrow() }
                            .onFailure { throw IOException("quick grow format failed: ${it.message}") }
                        if (!waitUnitAttention(check, maxSeconds = 180)) {
                            throw IOException("quick grow format did not complete (timeout)")
                        }
                        log("data disc: quick grow done")
                    }
                    else -> throw IOException(
                        "DVD-RW is quick-blanked but the drive offers no Quick Grow format " +
                            "(format state=${fc.formattedState}). Use full erase before writing",
                    )
                }
            }
        }
        if (state.overwrite && opt.testWrite) {
            throw IOException("test writing is not available on this RW disc")
        }
        // 因追加写入失败而只残留空预约轨道的盘，可以直接重写到该轨道。
        val resumableReserved = state.resumable
        if (resumableReserved) log("data disc: resumable blank reserved track found")
        // DVD-RW sequential 快速擦除后盘上没有文件系统且未闭合会话
        //（unformatted/blank），这是可直接增量写入的状态，growisofs 同款放行；
        // 只有 DVD-R（写一次、无擦除）才必须拒绝。
        val blankSequential =
            state.profile == DVD_RW_SEQ && state.status != 0 && state.filesystem.isEmpty()
        if (!state.overwrite && state.appendable && !resumableReserved && !blankSequential &&
            (state.lastSessionState == 1 || state.lastSessionState == 2 ||
                (state.lastSessionState == 0 && state.filesystem.isEmpty()))
        ) {
            throw IOException("previous session was not closed properly. Aborting write")
        }

        val capacity = state.capacitySectors
        val device = UsbSectorDevice(drive, capacity)
        // DVD-RW sequential 下不支持 Incremental Streaming (feature 21h) 的
        // 驱动器，与 growisofs 一样切换到 DAO。DAO 无法追加写入。
        val feature21 = runCatching { drive.hasFeature(0x21) }.getOrDefault(true)
        val dao = state.isDvd && state.profile == DVD_RW_SEQ && !feature21 && !state.overwrite
        if (dao) log("data disc: feature 21h is off; using DAO (no append)")
        // DVD-RW 的 restricted/sequential 实际上都以 32 KiB 数据包写入。
        // 避免 full erase 后回到 sequential (0x14) 的盘逐扇区写入而失败。
        // DAO 不使用数据包。
        val packetSectors = when {
            dao -> 1
            isBdProfile(state.profile) -> 32
            state.profile == DVD_PLUS_R || state.profile == DVD_PLUS_R_DL -> 16
            state.profile == DVD_R || state.profile == DVD_R_SEQ -> 16
            state.overwrite || state.profile == DVD_RW_SEQ -> 16
            else -> 1
        }

        if (state.appendable && !state.overwrite && state.oldSessionStart <= 0) {
            // 除第一个会话外，oldSessionStart 应大于 0。
            // 若未能确定（lastSessionFirstTrack == 0）则不追加写入。
            if (state.lastSessionFirstTrack != 1) {
                throw IOException("cannot locate the last session (aborting append)")
            }
        }
        // 读取既有会话（第一个会话也可能从 LBA 0 开始）
        // 可覆写的盘是单会话，因此始终从 LBA 0 读取。
        val existing = when {
            // 只有真正存在 ISO 卷时才读取旧树；擦除后的可覆写盘按空白处理。
            DataBurnRules.canOverwriteIso(state) -> IsoReader.read(device, 0)
            DataBurnRules.canAppendIso(state) -> IsoReader.read(device, state.oldSessionStart)
            else -> null
        }
        val merged = SessionMerger.merge(existing, added)
        // 先确认读取来源（这里失败就不会碰盘面）
        IsoWriter.preflight(merged, check)

        val leadOutMargin = if (state.isDvd) 2048L else 7000L
        val writeType = when {
            dao -> 2
            state.isDvd -> 0
            else -> 1
        }
        val unitKbps = if (state.isDvd) 1350 else 176
        // 没有速度指定时，选用数据写入留有余量的速度（最大速度容易失败）
        val speedX = if (opt.speedX > 0) opt.speedX else if (state.isDvd) 4 else 8
        val multi = if (state.overwrite) true else if (dao) false else !opt.finalize

        var sessionStart = 0L
        var dataTrack = 0
        var layout: IsoLayout? = null
        var locked = false
        var closeAttempted = false
        try {
            // 1. 防止误弹出
            drive.preventMediumRemoval(true)
            locked = true
            // 2. 速度（失败也继续）
            runCatching { drive.setWriteSpeed(speedX * unitKbps) }
                .onFailure { log("data disc: set speed failed: ${it.message}") }
            // 3. 写入条件（失败则不写）
            runCatching {
                drive.setWriteParameters(
                    writeType = writeType,
                    testWrite = opt.testWrite,
                    multiSession = multi,
                    blockType = 8, // 2048-byte Mode 1
                    sessionFormat = 0,
                    trackMode = if (state.isDvd) 5 else 4,
                    taoGap = if (state.isDvd) 0 else 150,
                    profile = state.profile,
                )
            }.onFailure {
                log("data disc: set write parameters failed: ${it.message}")
                throw IOException("failed to set write parameters: ${it.message}", it)
            }

            // 4. 新会话的起始位置
            sessionStart = when {
                opt.sessionStartOverride >= 0 -> opt.sessionStartOverride
                // 空白盘必须从 LBA 0 开始；某些驱动器会残留旧的 NWA/轨道信息。
                state.status == 0 -> 0L
                else -> state.nextSessionStart
            }
            if (state.overwrite) {
                // DVD-RW RO / DVD+RW: 不使用预约轨道，直接写在 ISO 之后。
                // 为能以 32 KiB 单位写入，对齐数据包边界。
                // 由 DataBurnRules.checkAppendStart 统一处理。
                if (sessionStart % 16L != 0L) {
                    throw IOException("session start is not on a 16-sector boundary: $sessionStart")
                }
                log("data disc: overwrite (grow) from $sessionStart")
            } else if (state.isDvd) {
                val relative = IsoWriter.plan(
                    merged,
                    IsoWriteOptions(0, opt.volumeId, packetSectors = packetSectors),
                    capacity,
                )
                val provisional = when {
                    opt.sessionStartOverride >= 0 -> opt.sessionStartOverride
                    // 空白盘即使残留旧的轨道/NWA，也必须从 LBA 0 开始。
                    state.status == 0 -> 0L
                    state.nextSessionStart > state.oldSessionStart -> state.nextSessionStart
                    state.oldSessionStart > 0 ->
                        maxOf(state.oldSessionStart, state.lastRecorded) + leadOutMargin
                    else -> 0L
                }
                if (provisional + relative.sessionSectors + leadOutMargin > capacity) {
                    throw IOException(
                        "not enough capacity (before reserve): need ${provisional + relative.sessionSectors + leadOutMargin} sectors, disc has $capacity sectors",
                    )
                }
                if (state.appendable && provisional <= state.lastRecorded) {
                    // 在预约前先拦截。若放行，旧会话之上只会残留一个空的
                    // 预约轨道，导致盘无法再写入。
                    throw IOException(
                        "invalid append start (before reserve): next=$provisional last=${state.lastRecorded}",
                    )
                }
                if (opt.testWrite || dao) {
                    // 测试写入和 DAO 不预约轨道
                    sessionStart = provisional
                } else {
                    // 追加写入时，上次失败可能残留空的预约轨道。
                    // 直接使用它即可，无需新增轨道就能重写。
                    val newTrack = (lastTrackNumber() + 1).coerceAtMost(99)
                    dataTrack = newTrack
                    val pre = if (state.appendable) {
                        runCatching { drive.readTrackInfo(newTrack) }.getOrNull()
                    } else null
                    val preUsable = pre != null && pre.blank && pre.nwaValid && pre.nwa > state.lastRecorded
                    if (preUsable) {
                        sessionStart = pre!!.nwa
                        log("data disc: reuse reserved track $newTrack at $sessionStart")
                    } else {
                        // DVD-R 的预约按 ECC 块（16 扇区）为单位向上取整
                        val reserve = (relative.sessionSectors + 15) and -16L
                        log("data disc: reserve $reserve blocks")
                        drive.reserveTrack(reserve)
                        log("data disc: reserve done")
                        // 有些驱动器不返回 0xFF（不可见轨道）。
                        // 追加写入时查看新的轨道号（track 1 属于旧会话）。
                        val ti = runCatching { drive.readTrackInfo(0xFF) }.getOrElse {
                            log("data disc: READ TRACK INFO(FF) failed: ${it.message}")
                            null
                        }
                        val tiNew = runCatching { drive.readTrackInfo(newTrack) }.getOrElse {
                            log("data disc: READ TRACK INFO($newTrack) failed: ${it.message}")
                            null
                        }
                        val ti1 = if (state.appendable) null else runCatching { drive.readTrackInfo(1) }.getOrElse {
                            log("data disc: READ TRACK INFO(1) failed: ${it.message}")
                            null
                        }
                        sessionStart = when {
                            // 只要能拿到新轨道的 NWA，它就是唯一正确的位置。
                            tiNew?.nwaValid == true &&
                                (!state.appendable || tiNew.nwa > state.lastRecorded) -> tiNew.nwa
                            // 追加写入拿不到 NWA 时，不做猜测性写入。
                            state.appendable -> throw IOException(
                                "cannot obtain append position (READ TRACK INFORMATION($newTrack) unavailable)",
                            )
                            ti?.nwaValid == true -> ti.nwa
                            ti1?.nwaValid == true -> ti1.nwa
                            ti1 != null -> ti1.trackStart
                            else -> provisional
                        }
                    }
                    sessionStart = ((sessionStart + 15) / 16) * 16
                }
                if (sessionStart < 0) sessionStart = 0
                if (state.status == 0 && sessionStart != 0L) {
                    throw IOException(
                        "blank disc did not return start LBA 0 (actual start: $sessionStart); " +
                            "refusing to write",
                    )
                }
                if (sessionStart % 16L != 0L) {
                    throw IOException("DVD session start is not on a 16-sector boundary: $sessionStart")
                }
                if (sessionStart + relative.sessionSectors + leadOutMargin > capacity) {
                    throw IOException(
                        "not enough capacity: start $sessionStart + need ${relative.sessionSectors} + margin $leadOutMargin > disc $capacity",
                    )
                }
            }
            if (sessionStart < 0) sessionStart = 0
            DataBurnRules.checkAppendStart(state, sessionStart)?.let { throw IOException(it) }

            // 5. 最终布局与容量
            val planned = IsoWriter.plan(
                merged,
                IsoWriteOptions(
                    sessionStart,
                    opt.volumeId,
                    packetSectors = packetSectors,
                ),
                capacity,
            )
            planned.warnings.forEach { log("data disc: $it") }
            layout = planned
            val capacityMargin = if (state.overwrite) 0L else leadOutMargin
            if (planned.totalSectors + capacityMargin > capacity) {
                throw IOException(
                    "not enough capacity (including lead-out): need ${planned.totalSectors + capacityMargin} sectors, disc has $capacity sectors",
                )
            }
            log("data disc: sessionStart=$sessionStart sessionSectors=${planned.sessionSectors} total=${planned.totalSectors}")

            // 6. 写入
            var dataWritten = false
            var closed = false
            try {
                log("data disc: write start lba=$sessionStart packets=$packetSectors")
                IsoWriter.write(planned, device, { p -> onProgress(p * 0.9f) }, check) {
                    dataWritten = true
                }
                log("data disc: data written")
                drive.synchronizeCache()
                if (state.overwrite) {
                    if (sessionStart > 0) {
                        // 先备份旧的卷描述符，再把新会话的卷描述符复制到开头。
                        // 复制失败则还原，让旧 ISO 保持可读。
                        val backup = device.read(16, 16)
                        log("data disc: copy volume descriptors from ${sessionStart + 16} to 16")
                        try {
                            IsoWriter.copyVolumeDescriptors(device, sessionStart)
                        } catch (e: Throwable) {
                            runCatching {
                                device.write(16, backup)
                                device.sync()
                            }.onFailure { log("data disc: restore volume descriptors failed: ${it.message}") }
                            throw e
                        }
                        if (IsoReader.volumeSectors(device, 0) <= 0) {
                            throw IOException("cannot read back the written ISO from the beginning")
                        }
                    }
                    // 可覆写盘也必须有已关闭的会话，桌面系统/内核才会识别
                    // 这张盘的文件系统；只 sync 会留下未完成会话。
                    dataTrack = state.lastTrack.coerceAtLeast(1)
                    closeAttempted = true
                    closeSessionWithWait(state.isDvd, check, track = dataTrack)
                    closed = true
                } else if (!opt.testWrite) {
                    // 关闭会话。即使 finalize=false，也会写读出区并保持可追加写入的状态
                    log("data disc: close session finalize=${opt.finalize}")
                    closeAttempted = true
                    closeSessionWithWait(state.isDvd, check, track = dataTrack)
                    closed = true
                    if (opt.finalize || dao) {
                        val after = probe()
                        if (after.status != 2) {
                            throw IOException("failed to finalize the disc (status=${after.status})")
                        }
                    }
                }
                // 关闭后读回校验（有的驱动器读不了保持打开的轨道）
                if (opt.verify && !opt.testWrite) {
                    log("data disc: verify")
                    IsoWriter.verify(planned, device, check) { p -> onProgress(0.9f + p * 0.1f) }
                    // 不仅读文件，还要重新读取新会话的 ISO 结构
                    val readBack = IsoReader.read(device, if (state.overwrite) 0 else sessionStart)
                    log("data disc: read back ${readBack.children.size} top-level items")
                }
            } catch (e: Throwable) {
                val cancel = e is java.util.concurrent.CancellationException
                if (!opt.testWrite && !state.overwrite && !cancel && !closed) {
                    runCatching { drive.synchronizeCache() }
                        .onFailure { log("data disc: sync after failure failed: ${it.message}") }
                    // 失败后缓冲仍在写盘；等 UA 结束再返回，避免下一次操作撞 04/08。
                    if (!waitUnitAttention(check, maxSeconds = 120)) {
                        log("data disc: post-failure ready wait timed out")
                    }
                    if (dataWritten) {
                        // 若已写完全部数据，能关闭的话盘就可读
                        closeAttempted = true
                        runCatching { closeSessionWithWait(state.isDvd, check, 5 * 60_000L, dataTrack) }
                            .onFailure { log("data disc: close after failure failed: ${it.message}") }
                    } else {
                        // 只写了一部分：不关闭（避免把残缺的树变成「可读的盘」）
                        log("data disc: session left open after incomplete write (will not append)")
                    }
                }
                throw e
            }
        } finally {
            if (closeAttempted) runCatching { waitReady(60) }
            if (locked) runCatching { drive.preventMediumRemoval(false) }
        }
        onProgress(1f)
        return DataBurnResult(state, layout!!, sessionStart, layout!!.warnings)
    }

    /**
     * 把现成的 UDF/ISO 镜像作为单个会话写入空白 write-once 盘，
     * 或写入已格式化的空白可覆写盘。App 的 UDF 写入路径使用该入口。
     */
    fun burnRawImage(
        image: File,
        finalize: Boolean = true,
        verify: Boolean = true,
        onProgress: (Float) -> Unit = {},
        check: () -> Unit = {},
    ): RawImageBurnResult {
        require(image.isFile) { "image not found: ${image.path}" }
        val length = image.length()

        waitReady(60, check)
        val state = probe()
        log(
            "raw image: ${state.profileName} status=${state.status} capacity=${state.capacitySectors} " +
                "next=${state.nextSessionStart} overwrite=${state.overwrite}",
        )
        val plan = RawImagePlanner.plan(length, state)
        val sectors = plan.sectors
        val padded = plan.paddedSectors
        val packet = plan.packetSectors
        val sessionStart = if (state.overwrite) {
            val s = state.nextSessionStart.coerceAtLeast(0)
            if (s % 16L != 0L) throw IOException("overwrite start is not on a 16-sector boundary: $s")
            RawImagePlanner.requireSessionStartZero(s)
            s
        } else {
            0L
        }

        var locked = false
        try {
            drive.preventMediumRemoval(true)
            locked = true
            runCatching { drive.setWriteSpeed(if (state.isDvd) 4 * 1350 else 8 * 176) }
                .onFailure { log("raw image: set speed failed: ${it.message}") }
            drive.setWriteParameters(
                writeType = if (state.isDvd) 0 else 1,
                testWrite = false,
                multiSession = state.overwrite || !finalize,
                blockType = 8,
                sessionFormat = 0,
                trackMode = if (state.isDvd) 5 else 4,
                taoGap = if (state.isDvd) 0 else 150,
                profile = state.profile,
            )

            var start = sessionStart
            var dataTrack = 1
            if (!state.overwrite) {
                log("raw image: reserve $padded blocks")
                drive.reserveTrack(padded.toLong())
                // 有的盘在擦除后仍残留旧轨道。不看预约新增的最后一条
                // 轨道的话，会写到旧轨道的 NWA(=0) 上。
                var highest = 0
                var misses = 0
                for (t in 1..99) {
                    val ti = runCatching { drive.readTrackInfo(t) }.getOrNull()
                    if (ti == null) {
                        misses++
                        if (misses >= 3) break
                        continue
                    }
                    misses = 0
                    highest = t
                    log(
                        "raw image: track$t start=${ti.trackStart} nwa=${ti.nwa}/${ti.nwaValid} " +
                            "lra=${ti.lra}/${ti.lraValid} blank=${ti.blank}",
                    )
                }
                val tiNew = if (highest > 0) runCatching { drive.readTrackInfo(highest) }.getOrNull() else null
                val tiAny = runCatching { drive.readTrackInfo(0xFF) }.getOrNull()
                start = when {
                    tiNew?.nwaValid == true -> tiNew.nwa
                    tiNew != null && tiNew.trackStart > 0 -> tiNew.trackStart
                    tiAny?.nwaValid == true -> tiAny.nwa
                    else -> 0L
                }
                dataTrack = maxOf(highest, 1)
                // 该 UDF 镜像的 VRS/AVDP 以 LBA 0 为基准，写到会话起始
                // 不为 0 的盘上会无法读取。写入前先拦截。
                if (state.status == 0 && start != 0L) {
                    throw IOException(
                        "blank disc did not return start LBA 0 (actual start: $start); " +
                            "refusing to write",
                    )
                }
                RawImagePlanner.requireSessionStartZero(start)
                if (start % 16L != 0L) {
                    throw IOException("write start is not on a 16-sector boundary: $start")
                }
            }
            log("raw image: write start=$start track=$dataTrack sectors=$sectors padded=$padded")

            RandomAccessFile(image, "r").use { raf ->
                var written = 0
                while (written < padded) {
                    check()
                    val n = minOf(packet, padded - written)
                    val buf = ByteArray(n * 2048)
                    val actual = minOf(n, sectors - written)
                    if (actual > 0) raf.readFully(buf, 0, actual * 2048)
                    drive.writeData10(start + written, 2048, buf, 0, n)
                    written += n
                    onProgress(written.toFloat() / padded)
                }
            }
            drive.synchronizeCache()
            log("raw image: data written")

            closeSessionWithWait(state.isDvd, check, 5 * 60_000L, dataTrack)
            log("raw image: session closed")

            val after = probe()
            var version: String? = null
            var topLevel = emptyList<String>()
            var verifyError: String? = null
            if (verify) {
                try {
                    val device = UsbSectorDevice(drive, state.capacitySectors)
                    val edge = minOf(16, sectors)
                    val expectedHead = ByteArray(edge * 2048)
                    val expectedTail = ByteArray(edge * 2048)
                    RandomAccessFile(image, "r").use { raf ->
                        raf.readFully(expectedHead)
                        raf.seek((sectors - edge).toLong() * 2048L)
                        raf.readFully(expectedTail)
                    }
                    val head = device.read(start, edge)
                    val tail = device.read(start + sectors - edge, edge)
                    if (!head.contentEquals(expectedHead)) {
                        verifyError = "head ${edge} sectors do not match on read-back"
                    } else if (!tail.contentEquals(expectedTail)) {
                        verifyError = "tail ${edge} sectors do not match on read-back"
                    }
                    if (verifyError == null) {
                        version = UdfReader.detect(device, state.capacitySectors)
                        val tree = UdfReader.read(device, sectors - 1L, state.capacitySectors)
                        topLevel = tree.children.map { it.name }
                        log("raw image: verify version=$version top=$topLevel")
                    } else {
                        log("raw image: verify failed: $verifyError")
                    }
                } catch (e: Throwable) {
                    verifyError = e.message ?: e.javaClass.simpleName
                    log("raw image: verify failed: $verifyError")
                }
            }
            onProgress(1f)
            return RawImageBurnResult(after, start, sectors, version, topLevel, verifyError)
        } finally {
            if (locked) runCatching { drive.preventMediumRemoval(false) }
        }
    }

    /**
     * 修复写入途中未能关闭会话的盘。
     * 数据保持不动，只写入轨道/会话的读出区，
     * 使盘可以被其他设备读取。未完成的文件保持不完整。
     */
    fun repairIncompleteSession(check: () -> Unit = {}): DataDiscState {
        waitReady(120, check)
        val before = probe()
        if (before.overwrite) {
            throw IOException("this disc is an overwritable RW. Erase and rewrite it if needed")
        }
        if (before.status == 2 && before.lastSessionState == 3) {
            return before
        }
        if (before.status != 1 || before.lastSessionState == 3) {
            throw IOException(
                "this disc cannot be repaired (status=${before.status}, last=${before.lastSessionState})",
            )
        }
        var locked = false
        try {
            drive.preventMediumRemoval(true)
            locked = true
            runCatching { drive.synchronizeCache() }
                .onFailure { log("repair: sync failed: ${it.message}") }
            // 与正常写入一样，先启用多会话再关闭。
            // 不这样做的话，驱动器会判定为「最后一个会话」而将盘
            // finalize 成 DVD-ROM，导致无法追加写入。
            val writeType = if (before.isDvd) 0 else 1
            runCatching {
                drive.setWriteParameters(
                    writeType = writeType,
                    testWrite = false,
                    multiSession = true,
                    blockType = 8,
                    sessionFormat = 0,
                    trackMode = if (before.isDvd) 5 else 4,
                    taoGap = if (before.isDvd) 0 else 150,
                    profile = before.profile,
                )
            }.onFailure { log("repair: set multi-session parameters failed: ${it.message}") }
            closeSessionWithWait(before.isDvd, check, 10 * 60_000L, lastTrackNumber())
            waitReady(1200, check)
            val after = probe()
            log("repair: status=${after.status} lastSessionState=${after.lastSessionState}")
            if (after.lastSessionState != 3 && after.status != 2) {
                throw IOException("session closed but the disc is not finalized yet")
            }
            return after
        } finally {
            if (locked) runCatching { drive.preventMediumRemoval(false) }
        }
    }

    /**
     * 调试用：先关闭写入途中残留的空轨道，再关闭会话。
     * 正常的 [repairIncompleteSession] 会忽略空轨道，
     * 用于确认以 72/04 (empty session) 失败的盘。
     */
    fun debugCloseEmptyTrackAndSession(check: () -> Unit = {}): DataDiscState {
        waitReady(300, check)
        val before = probe()
        log("debug close: status=${before.status} lastSession=${before.lastSessionState} profile=0x%04X".format(before.profile))
        val tracks = ArrayList<Pair<Int, UsbScsiDrive.TrackInfo>>()
        var misses = 0
        for (t in 1..99) {
            val ti = runCatching { drive.readTrackInfo(t) }.getOrNull()
            if (ti == null) {
                misses++
                if (misses >= 3) break
                continue
            }
            misses = 0
            tracks += t to ti
            log(
                "debug close: track$t start=${ti.trackStart} nwa=${ti.nwa}/${ti.nwaValid} " +
                    "lra=${ti.lra}/${ti.lraValid} blank=${ti.blank}",
            )
        }
        val highest = tracks.maxOfOrNull { it.first } ?: 1
        var locked = false
        try {
            drive.preventMediumRemoval(true)
            locked = true
            for (t in highest downTo 1) {
                runCatching { drive.closeTrackSession(1, track = t, immed = false) }
                    .onSuccess { log("debug close: track$t closed") }
                    .onFailure { log("debug close: track$t close failed: ${it.message}") }
            }
            closeSessionWithWait(before.isDvd, check, 5 * 60_000L, highest)
            waitReady(300, check)
            val after = probe()
            log("debug close: after status=${after.status} lastSession=${after.lastSessionState} fs=${after.filesystem}")
            return after
        } finally {
            if (locked) runCatching { drive.preventMediumRemoval(false) }
        }
    }

    /**
     * 擦除 RW 盘。quick = true 时是只清目录的快速擦除。
     * BLANK 以 IMMED 方式立即返回，因此用 TEST UNIT READY 和
     * READ DISC INFORMATION 确认直到盘变空。
     */
    fun erase(quick: Boolean, onProgress: (Float) -> Unit = {}, check: () -> Unit = {}) {
        val profile = drive.currentProfile()
        if (!isErasableProfile(profile)) {
            throw IOException("this media cannot be erased: ${drive.profileName(profile)}")
        }
        val isDvd = isDvdProfile(profile)
        // DVD-RW sequential 快速擦除后会变成「fast-blanked」状态，
        // 下一次 WRITE 会以 ILLEGAL MODE FOR THIS TRACK (5/64) 失败。
        // 要恢复到可重写的状态需要完全擦除。
        val fullBlank = !quick || profile == DVD_RW_SEQ
        if (quick && fullBlank) log("data disc: DVD-RW sequential needs full blank; ignoring quick")
        log("data disc: erase profile=0x%04X quick=%b full=%b".format(profile, quick, fullBlank))
        var locked = false
        try {
            drive.preventMediumRemoval(true)
            locked = true
            if (profile == DVD_PLUS_RW) {
                drive.formatDvdPlusRw(quick)
            } else if (profile == BD_RE) {
                val blocks = runCatching { drive.readCapacity().first }
                    .getOrDefault(0x00B87400L)
                    .coerceIn(1L, 0xFFFF_FFFFL)
                drive.formatBdRe(blocks)
            } else if (profile == DVD_RAM) {
                drive.formatDvdRam(DVD_RAM_CAPACITY)
            } else {
                drive.blank(minimal = !fullBlank)
            }
            val t0 = System.currentTimeMillis()
            val limit = if (fullBlank) 60 * 60_000L else 10 * 60_000L
            while (System.currentTimeMillis() - t0 < limit) {
                check()
                val ready = runCatching { drive.testUnitReady() }.isSuccess
                val status = runCatching { drive.readDiscInfo(msf = !isDvd).status }.getOrNull()
                if (ready && status == 0) {
                    log("data disc: erase done in ${(System.currentTimeMillis() - t0) / 1000}s")
                    onProgress(1f)
                    return
                }
                onProgress(((System.currentTimeMillis() - t0).toFloat() / limit).coerceIn(0f, 0.99f))
                Thread.sleep(1000)
            }
            throw IOException("erase did not finish in time")
        } finally {
            if (locked) runCatching { drive.preventMediumRemoval(false) }
        }
    }

    /**
     * 关闭会话。写入刚结束时驱动器可能处于「长时间写入中」状态，
     * 对 CLOSE(0x5B) 返回 NOT READY(04/08)，因此等待就绪后重试。
     */
    private fun closeSessionWithWait(
        isDvd: Boolean,
        check: () -> Unit,
        timeoutMs: Long = 15 * 60_000L,
        track: Int = 0,
    ) {
        // 先等写入缓存稳定。即使失败也会尝试 CLOSE 本身。
        runCatching { waitReady(300, check) }
            .onFailure { log("data disc: wait before close failed: ${it.message}") }
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: Throwable? = null
        var waited = 0
        var trackCloseTried = false
        while (System.currentTimeMillis() < deadline) {
            check()
            try {
                drive.closeTrackSession(2, immed = false)
                // 该命令要写完读出区才会返回。即便如此，有的驱动器
                // 状态会延迟变化，因此再确认一次。
                if (waitSessionSettled(isDvd, check, 2 * 60_000L)) return
                log("data disc: close not settled; retrying")
            } catch (e: ScsiException) {
                last = e
                if (e.senseKey == 2 && e.asc == 0x04) {
                    // 04/08 = 长时间写入中，04/07 = 处理中
                    waited++
                    if (waited == 1 || waited % 10 == 0) {
                        log("data disc: close waiting (${waited}s): ${e.message}")
                    }
                    Thread.sleep(1000)
                    continue
                }
                if (e.senseKey == 5 && e.asc == 0x24) {
                    // 面向已关闭的驱动器。等待状态稳定。
                    if (waitSessionSettled(isDvd, check, 2 * 60_000L)) return
                }
                if (e.senseKey == 5 && e.asc == 0x72 && e.ascq == 0x03 && !trackCloseTried) {
                    // 72/03 = 会话内存在未关闭的轨道。
                    // 自动准备的预约轨道有时尺寸未确定，
                    // 不先关闭轨道就无法关闭会话。
                    trackCloseTried = true
                    log("data disc: incomplete track in session; closing track")
                    runCatching { drive.closeTrackSession(1, track = track, immed = false) }
                        .onFailure { log("data disc: close track failed: ${it.message}") }
                    continue
                }
                throw e
            }
        }
        throw IOException("failed to close session (drive remained in writing state)", last)
    }

    /** 最后一条（编号最大的）实际轨道。用于 CLOSE TRACK。 */
    private fun lastTrackNumber(): Int {
        var best = 0
        var misses = 0
        for (t in 1..99) {
            val ti = runCatching { drive.readTrackInfo(t) }.getOrNull()
            if (ti == null) {
                misses++
                if (misses >= 3) break
                continue
            }
            misses = 0
            if (!ti.blank) best = maxOf(best, t)
        }
        return best
    }

    /**
     * libburn 的 spc_wait_unit_attention：纯 TEST UNIT READY 轮询。
     * 2/04（ becoming ready / long write）、6/28（介质可能变化）继续等；
     * 2/3A（无介质）视为结束；6/29（复位）重试。返回是否就绪。
     */
    private fun waitUnitAttention(check: () -> Unit, maxSeconds: Int = 120): Boolean {
        val deadline = System.currentTimeMillis() + maxSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            check()
            try {
                drive.testUnitReady()
                return true
            } catch (e: ScsiException) {
                if (e.senseKey == 2 && e.asc == 0x04) { Thread.sleep(500); continue }
                if (e.senseKey == 6 && (e.asc == 0x28 || e.asc == 0x29)) { Thread.sleep(500); continue }
                if (e.senseKey == 2 && e.asc == 0x3A) return true // 无介质：视为结束
                return false
            } catch (e: Throwable) {
                Thread.sleep(500)
            }
        }
        return false
    }

    /** 会话是否已关闭。lastSessionState 为 1（未完成）/2（预约/损伤）期间尚未关闭。 */
    private fun waitSessionSettled(isDvd: Boolean, check: () -> Unit, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastState = -1
        while (System.currentTimeMillis() < deadline) {
            check()
            val info = runCatching { drive.readDiscInfo(msf = !isDvd) }.getOrNull()
            if (info != null) lastState = info.lastSessionState
            if (info != null && info.lastSessionState != 1 && info.lastSessionState != 2) return true
            Thread.sleep(500)
        }
        log("data disc: close settle timeout lastSessionState=$lastState")
        return false
    }

    private fun waitReady(tries: Int = 240, check: () -> Unit = {}) {
        var last: Throwable? = null
        for (i in 0 until tries) {
            check()
            try {
                drive.testUnitReady()
                return
            } catch (e: Throwable) {
                last = e
                if (e is ScsiException &&
                    (e.senseKey == 6 || (e.senseKey == 2 && (e.asc == 0x04 || e.asc == 0x3A)))
                ) {
                    Thread.sleep(500)
                    continue
                }
                if (e is ScsiException && e.senseKey == -1) throw e
                throw e
            }
        }
        throw IOException("drive did not become ready (timeout)", last)
    }
}