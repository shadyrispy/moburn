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
import java.io.IOException

/** データディスクの状態。書き込み前の判断に使う */
class DataDiscState(
    val driveName: String,
    val profile: Int,
    val profileName: String,
    /** 0 = 空、1 = 追記できる、2 = 閉じている */
    val status: Int,
    /** 最後のセッションの状態(0=空、1=未完了、2=予約/損傷、3=完了) */
    val lastSessionState: Int,
    val erasable: Boolean,
    val isDvd: Boolean,
    val capacitySectors: Long,
    /** 既存の最後のセッションの先頭(空盤は 0) */
    val oldSessionStart: Long,
    /** READ DISC INFORMATION の最後のリードアウト位置(分からなければ 0) */
    val lastLeadOut: Long,
    /** 新しいセッションを書き始める位置(CD の NWA / DVD の予約トラック先頭) */
    val nextSessionStart: Long,
    val nwa: Long,
    val lastTrack: Int,
    val sessions: Int,
    /** 最後のセッションの最初のトラック番号(分からなければ 0) */
    val lastSessionFirstTrack: Int,
    val freeBlocks: Long,
    /** このメディアにデータ書き込みできるか */
    val supported: Boolean,
    /** 既存のセッションを読めるか */
    val readable: Boolean,
    /** 追記位置から見た使用済みセクターの目安 */
    val usedSectors: Long,
    /**
     * 上書き可能な盤(DVD-RW restricted overwrite / DVD+RW)。
     * セッションを増やさず、ISO をその場で育てる(旧ファイルの実データは残す)。
     */
    val overwrite: Boolean,
    /** 消去(初期化)できる盤か */
    val canErase: Boolean,
    /** 書き込み済みの最後のブロック(VAT を探す手がかり) */
    val lastRecorded: Long = 0,
    /** ISO9660 が無く、UDF だけの盤(読み取り専用) */
    val udfOnly: Boolean = false,
    /** HFS+ / HFSX だけの盤(読み取り専用) */
    val hfsOnly: Boolean = false,
    /** 検出したファイルシステムの表示名 */
    val filesystem: String = "",
    /** 空の予約トラックが残っているだけで、そのまま追記を続けられる */
    val resumable: Boolean = false,
) {
    val blank: Boolean get() = status == 0
    val appendable: Boolean get() = when {
        overwrite -> status in 1..2 && readable
        udfOnly || hfsOnly -> false
        else -> status == 1
    }
    val closed: Boolean get() = status == 2
    val writable: Boolean get() = when {
        overwrite -> status in 0..2
        udfOnly || hfsOnly -> false
        else -> status in 0..1
    }
}

class DataBurnOptions(
    /** 書き込み後に盤を閉じる(以後追記できない)。false なら追記できる状態を残す */
    val finalize: Boolean = false,
    val testWrite: Boolean = false,
    val verify: Boolean = true,
    /** 書き込み速度(倍速)。0 なら安全寄りの既定値(CD 8x / DVD 4x) */
    val speedX: Int = 0,
    val volumeId: String = "UCRT_DATA",
    /** テスト用の上書き。-1 ならドライブから決める */
    val sessionStartOverride: Long = -1,
)

class DataBurnResult(
    val state: DataDiscState,
    val layout: IsoLayout,
    val sessionStart: Long,
    /** 名前の切り詰めなど、書き込みは成功したが利用者に伝えるべき注意 */
    val warnings: List<String> = emptyList(),
)

/**
 * データディスクの書き込み。
 *
 * - 空盤: 単一セッション
 * - 追記: 既存セッションを IsoReader で読み、新規ファイルだけを新しいセッションに書く
 * - CD-R は TAO + 2048 バイト、DVD-R は RESERVE TRACK + 2048 バイト
 * - 書き込み後はセッションを閉じる(finalize=false なら追記可能なまま)
 */
class DataBurner(
    private val drive: UsbScsiDrive,
    private val log: (String) -> Unit = {},
) {
    companion object {
        // MMC の現在のプロファイル(0x0009 = CD-R、0x000A = CD-RW など)
        const val CD_R = 0x0009
        const val CD_RW = 0x000A
        const val DVD_R = 0x0011
        const val DVD_RW_SEQ = 0x0014
        const val DVD_RW_RESTRICTED = 0x0013

        private const val CD_CAPACITY = 360_000L // 80 分
        private const val DVD_CAPACITY = 2_298_496L // 4.7GB 片面 1 層

        private fun isDvdProfile(p: Int) =
            p in setOf(0x000B, 0x0010, 0x0011, 0x0012, 0x0013, 0x0014, 0x001A, 0x001B, 0x001C, 0x002B)

        /**
         * 書き込み対応のプロファイル。ドライブによっては書き込み可能な CD-R/DVD-R を
         * CD-ROM/DVD-ROM と報告することがあるので、閉じていない盤ならそれも許す。
         * 上書き可能な RW は、閉じた状態(status=2)でもその場で育てられる。
         */
        private fun isSupportedProfile(p: Int, status: Int): Boolean = when (p) {
            CD_R, DVD_R, DVD_RW_SEQ, DVD_RW_RESTRICTED, 0x001A -> status in 0..2
            CD_RW -> status in 0..2
            0x0008, 0x0010 -> status in 0..1
            else -> false
        }

        /** 上書き可能な盤(セッションを増やさず ISO を育てる) */
        private fun isOverwriteProfile(p: Int) = p == DVD_RW_RESTRICTED || p == 0x001A

        /** 消去(初期化)できる盤 */
        private fun isErasableProfile(p: Int) =
            p == CD_RW || p == DVD_RW_SEQ || p == DVD_RW_RESTRICTED || p == 0x001A

        /** 空盤で READ CAPACITY が 1 を返すドライブでも、盤種別ごとの常識的な容量にする */
        fun chooseCapacity(isDvd: Boolean, lastLeadOut: Long, readCapacity: Long): Long = if (isDvd) {
            when {
                lastLeadOut in 1_000_000..3_000_000 -> lastLeadOut
                readCapacity in 1_000_000..3_000_000 -> readCapacity
                else -> DVD_CAPACITY
            }
        } else {
            when {
                lastLeadOut in 100_000..450_000 -> lastLeadOut
                readCapacity in 100_000..450_000 -> readCapacity
                else -> CD_CAPACITY
            }
        }
    }

    fun probe(): DataDiscState {
        val profile = drive.currentProfile()
        val feature21 = runCatching { drive.hasFeature(0x21) }.getOrNull()
        if (feature21 != null) log("disc: feature 21h (incremental streaming)=$feature21")
        val isDvd = isDvdProfile(profile)
        val info = drive.readDiscInfo(msf = !isDvd)
        val readCap = runCatching {
            val (blocks, _) = drive.readCapacity()
            // READ CAPACITY のブロック数はセクター数。2352/2048 の違いで水増ししない
            blocks
        }.getOrElse {
            log("disc: READ CAPACITY failed: ${it.message}")
            -1L
        }
        // 空盤の READ CAPACITY は 1 などを返すドライブがある。CD は DISC INFORMATION の
        // 「最後に書けるリードアウト位置」(ATIP の容量)を優先し、それも無いときだけ既定値にする。
        val capacity = chooseCapacity(isDvd, info.lastLeadOut, readCap)
        val formatDevice = UsbSectorDevice(drive, capacity)
        val hasIso = runCatching { IsoReader.volumeSectors(formatDevice, 0) > 0 }.getOrDefault(false)
        val udfVersion = UdfReader.detect(formatDevice, capacity)
        val hfsVersion = if (!hasIso && udfVersion == null) HfsReader.detect(formatDevice, capacity) else null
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
        // DVD-RW RO / DVD+RW は 0xFF のトラック情報が使えないドライブがある。
        // 既存 ISO のボリュームサイズから、次に書く位置を決める。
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
        // 0xFF はリードアウト寄りの値を返すドライブがある。track 1 の LRA と
        // TOC のリードアウトも候補にし、一番小さい「書き込み済み末尾」を使う。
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
            // CD/DVD とも TOC format 1 のマルチセッション情報を先に見る。
            // DVD-RW の一部ドライブは READ TRACK INFORMATION を返さない。
            val last = runCatching { drive.readTocLastSession() }.getOrNull()
            if (last != null) {
                lastSessionFirstTrack = last.firstTrack
                oldStart = last.startLba
                sessions = last.lastSession
            }
            // 0xFF の応答が当てにならないドライブもあるので、実トラックを辿って最後のセッションを探す。
            // DVD は必ず、CD は TOC format 1 が使えなかったときの保険として使う。
            if ((isDvd || lastSessionFirstTrack == 0) && oldStart <= 0) {
                val fromTracks = lastSessionFromTracks(drive)
                if (fromTracks != null) {
                    oldStart = fromTracks.first
                    sessions = fromTracks.second
                    lastSessionFirstTrack = fromTracks.third
                }
            }
            if (oldStart <= 0 && lastSessionFirstTrack == 0) {
                // TOC format 1 が使えないドライブ向け: TOC の最後のトラックからも探す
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
            // 2 セッション目以降では track 1 の LRA は最初のセッションの末尾。
            // 最後のセッションの末尾は 0xFF の LRA か TOC のリードアウトなので、
            // 小さいほうを選ぶと前のセッションを上書きする。
            lastRecorded = listOfNotNull(
                track?.takeIf { it.lraValid }?.lra,
                tocLeadOut.takeIf { it > 0 },
            ).filter { it in 1 until capacity }.maxOrNull() ?: (capacity - 1)
        }

        var resumableTrack = false
        if (isDvd && info.status != 0) {
            val lastReal = lastTrackNumber()
            // このドライブは READ DISC INFORMATION のセッション数が古いことがある。
            // データディスクは 1 セッション 1 トラックなので、実トラック数で補う。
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
            // READ TRACK INFORMATION が使えないドライブでは、最初のセッションの
            // 先頭が 0 なので oldSessionStart だけでは次の位置が分からない。
            // 書き込み済み末尾からリードアウトぶん離した位置を次のセッションにする。
            val afterData = ((lastRecorded + 1 + 2048 + 15) / 16) * 16
            if (nextStart <= oldStart || nextStart <= lastRecorded) {
                nextStart = afterData.coerceAtMost(capacity - 1)
            }
        }

        if (overwrite) {
            // 上書き可能な盤は「単一セッション」として扱う。旧ファイルの実データは
            // そのまま残し、ISO のボリュームサイズの後ろに新しいセッションを置く。
            oldStart = 0
            if (info.status == 0) {
                nextStart = 0
                sessions = 0
            } else {
                // ISO のボリュームサイズが読めないときは追記位置を決めない(先頭を壊さない)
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
     * 実トラックを 1 から順に読み、最後のセッションの先頭 LBA・セッション番号・最初のトラック番号を返す。
     * データディスクは 1 セッション 1 トラックなので、これで 0xFF の曖昧さを避けられる。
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
                // 空盤では 1 から順に全部失敗する。99 回も問い合わせない。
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
     * データの無い未完了セッション。書き込み開始直後に失敗した盤がこの状態になり、
     * そのままでは「前回のセッションが正常に閉じていません」で永久に書き込めない。
     * 中身が無いことを確認できたときだけ、消去して空盤に戻す。
     */
    private fun isEmptyOpenSession(s: DataDiscState): Boolean =
        !s.overwrite && s.status == 1 && s.lastSessionState == 1 &&
            s.sessions == 0 && s.oldSessionStart <= 0 && s.lastSessionFirstTrack == 0 &&
            s.lastTrack == 0 && s.usedSectors == 0L && s.lastLeadOut == 0L &&
            s.filesystem.isEmpty() && !s.udfOnly && !s.hfsOnly &&
            s.lastRecorded >= s.capacitySectors - 1

    fun burn(
        added: IsoDir,
        opt: DataBurnOptions,
        onProgress: (Float) -> Unit = {},
        check: () -> Unit = {},
    ): DataBurnResult {
        // 入れた直後は回転が安定していないことがある
        waitReady(60, check)
        var state = probe()
        log(
            "data disc: ${state.profileName} status=${state.status} capacity=${state.capacitySectors} " +
                "oldSession=${
                    state.oldSessionStart
                } next=${state.nextSessionStart} nwa=${state.nwa} sessions=${state.sessions}",
        )
        if (isEmptyOpenSession(state)) {
            // クイック消去では直らない。DVD-RW sequential は完全消去してから書き直す。
            log("data disc: empty unfinished session; full erase required")
            throw IOException(S(R.string.data_disc_need_full_erase))
        }
        if (!isSupportedProfile(state.profile, state.status)) {
            throw IOException("このメディアへのデータ書き込みはまだ対応していません: ${state.profileName}")
        }
        if (state.udfOnly) {
            throw IOException(S(R.string.data_disc_udf_readonly))
        }
        if (state.hfsOnly) {
            throw IOException(S(R.string.data_disc_hfs_readonly))
        }
        if (!state.writable) {
            throw IOException("このディスクには書き込めません(status=${state.status})。先に消去してください")
        }
        if (state.overwrite && opt.testWrite) {
            throw IOException("この RW ディスクではテスト書き込みができません")
        }
        // 追記の失敗で空の予約トラックだけが残った盤は、そのトラックに書き直せる。
        val resumableReserved = state.resumable
        if (resumableReserved) log("data disc: resumable blank reserved track found")
        if (!state.overwrite && state.appendable && !resumableReserved &&
            (state.lastSessionState == 1 || state.lastSessionState == 2 ||
                (state.lastSessionState == 0 && state.filesystem.isEmpty()))
        ) {
            throw IOException("前回のセッションが正常に閉じていません。書き込みを中止します")
        }

        val capacity = state.capacitySectors
        val device = UsbSectorDevice(drive, capacity)
        // DVD-RW sequential で Incremental Streaming (feature 21h) が使えない
        // ドライブは、growisofs と同じく DAO に切り替える。DAO は追記できない。
        val feature21 = runCatching { drive.hasFeature(0x21) }.getOrDefault(true)
        val dao = state.isDvd && state.profile == DVD_RW_SEQ && !feature21 && !state.overwrite
        if (dao) log("data disc: feature 21h is off; using DAO (no append)")
        // DVD-RW は restricted/sequential とも実質 32 KiB パケットで書く。
        // full erase 後に sequential (0x14) へ戻った盤を、1 セクターずつ書いて
        // 失敗するのを防ぐ。DAO はパケットを使わない。
        val packetSectors = when {
            dao -> 1
            state.overwrite || state.profile == DVD_RW_SEQ -> 16
            else -> 1
        }

        if (state.appendable && !state.overwrite && state.oldSessionStart <= 0) {
            // 最初のセッション以外は oldSessionStart が 0 より後になるはず。
            // 特定できていない(lastSessionFirstTrack == 0)なら追記しない。
            if (state.lastSessionFirstTrack != 1) {
                throw IOException("最後のセッションの位置を特定できません(追記を中止します)")
            }
        }
        // 既存セッションを読む(最初のセッションが LBA 0 から始まる場合もある)
        // 上書き可能な盤は単一セッションなので、常に LBA 0 から読む。
        val existing = when {
            state.overwrite && state.status != 0 -> IsoReader.read(device, 0)
            state.appendable -> IsoReader.read(device, state.oldSessionStart)
            else -> null
        }
        val merged = SessionMerger.merge(existing, added)
        // 読み取り元を先に確認する(ここで失敗すれば盤に触らない)
        IsoWriter.preflight(merged, check)

        val leadOutMargin = if (state.isDvd) 2048L else 7000L
        val writeType = when {
            dao -> 2
            state.isDvd -> 0
            else -> 1
        }
        val unitKbps = if (state.isDvd) 1350 else 176
        // 速度指定が無いときは、データ書き込みで余裕のある速度にする(最大速度は失敗しやすい)
        val speedX = if (opt.speedX > 0) opt.speedX else if (state.isDvd) 4 else 8
        val multi = if (state.overwrite) true else if (dao) false else !opt.finalize

        var sessionStart = 0L
        var dataTrack = 0
        var layout: IsoLayout? = null
        var locked = false
        var closeAttempted = false
        try {
            // 1. 誤抜去を防ぐ
            drive.preventMediumRemoval(true)
            locked = true
            // 2. 速度(失敗しても続行)
            runCatching { drive.setWriteSpeed(speedX * unitKbps) }
                .onFailure { log("data disc: set speed failed: ${it.message}") }
            // 3. 書き込み条件(失敗したら書かない)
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
                throw IOException("書き込み条件を設定できません: ${it.message}", it)
            }

            // 4. 新しいセッションの開始位置
            sessionStart = if (opt.sessionStartOverride >= 0) opt.sessionStartOverride else state.nextSessionStart
            if (state.overwrite) {
                // DVD-RW RO / DVD+RW: 予約トラックは使わず、ISO の後ろにそのまま書く。
                // 32 KiB 単位で書けるよう、パケット境界にそろえる。
                if (state.status != 0 && sessionStart <= 0) {
                    throw IOException("追記位置を特定できません(ISO のボリュームサイズを読めませんでした)")
                }
                if (sessionStart % 16L != 0L) {
                    throw IOException("セッション開始位置が 16 セクター境界ではありません: $sessionStart")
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
                    state.nextSessionStart > state.oldSessionStart -> state.nextSessionStart
                    state.oldSessionStart > 0 ->
                        maxOf(state.oldSessionStart, state.lastRecorded) + leadOutMargin
                    else -> 0L
                }
                if (provisional + relative.sessionSectors + leadOutMargin > capacity) {
                    throw IOException(
                        "容量が足りません(予約前): 必要 ${provisional + relative.sessionSectors + leadOutMargin} セクター、盤 $capacity セクター",
                    )
                }
                if (state.appendable && provisional <= state.lastRecorded) {
                    // 予約する前に止める。ここを通すと、旧セッションの上に空の
                    // 予約トラックだけが残り、盤が書き込み不能になる。
                    throw IOException(
                        "追記の開始位置が不正です(予約前): next=$provisional last=${state.lastRecorded}",
                    )
                }
                if (opt.testWrite || dao) {
                    // テスト書き込みと DAO はトラックを予約しない
                    sessionStart = provisional
                } else {
                    // 追記のとき、前回の失敗で空の予約トラックが残っていることがある。
                    // それをそのまま使えば、新しいトラックを増やさずに書き直せる。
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
                        // DVD-R の予約は ECC ブロック(16 セクター)単位に切り上げる
                        val reserve = (relative.sessionSectors + 15) and -16L
                        log("data disc: reserve $reserve blocks")
                        drive.reserveTrack(reserve)
                        log("data disc: reserve done")
                        // 0xFF(不可視トラック)を返さないドライブがある。
                        // 追記では新しいトラック番号 (track 1 は旧セッション) を見る。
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
                            // 新しいトラックの NWA が分かれば、それが唯一の正しい位置。
                            tiNew?.nwaValid == true &&
                                (!state.appendable || tiNew.nwa > state.lastRecorded) -> tiNew.nwa
                            // 追記で NWA が取れないなら、推測で書かない。
                            state.appendable -> throw IOException(
                                "追記位置を取得できません(READ TRACK INFORMATION($newTrack) が使えません)",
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
                if (sessionStart % 16L != 0L) {
                    throw IOException("DVD のセッション開始位置が 16 セクター境界ではありません: $sessionStart")
                }
                if (sessionStart + relative.sessionSectors + leadOutMargin > capacity) {
                    throw IOException(
                        "容量が足りません: 開始 $sessionStart + 必要 ${relative.sessionSectors} + 余白 $leadOutMargin > 盤 $capacity",
                    )
                }
            }
            if (sessionStart < 0) sessionStart = 0
            if (state.appendable && sessionStart <= state.oldSessionStart) {
                throw IOException(
                    "追記の開始位置が不正です: next=$sessionStart old=${state.oldSessionStart}",
                )
            }

            // 5. 最終レイアウトと容量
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
                    "容量が足りません(リードアウト分を含む): 必要 ${planned.totalSectors + capacityMargin} セクター、盤 $capacity セクター",
                )
            }
            log("data disc: sessionStart=$sessionStart sessionSectors=${planned.sessionSectors} total=${planned.totalSectors}")

            // 6. 書き込み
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
                        // 旧い巻描述符を退避してから、新しいセッションのものを先頭へコピーする。
                        // コピーに失敗したら戻し、古い ISO を読めるままにする。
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
                            throw IOException("書き込み後の ISO を先頭から読めません")
                        }
                    }
                    closed = true
                } else if (!opt.testWrite) {
                    // セッションを閉じる。finalize=false でも、リードアウトは書いて追記可能な状態にする
                    log("data disc: close session finalize=${opt.finalize}")
                    closeAttempted = true
                    closeSessionWithWait(state.isDvd, check, track = dataTrack)
                    closed = true
                    if (opt.finalize || dao) {
                        val after = probe()
                        if (after.status != 2) {
                            throw IOException("盤を閉じられませんでした(status=${after.status})")
                        }
                    }
                }
                // 閉じたあとに読み返す(開いたままのトラックは読めないドライブもある)
                if (opt.verify && !opt.testWrite) {
                    log("data disc: verify")
                    IsoWriter.verify(planned, device, check) { p -> onProgress(0.9f + p * 0.1f) }
                    // ファイルだけでなく、新しいセッションの ISO 構造も読み直す
                    val readBack = IsoReader.read(device, if (state.overwrite) 0 else sessionStart)
                    log("data disc: read back ${readBack.children.size} top-level items")
                }
            } catch (e: Throwable) {
                val cancel = e is java.util.concurrent.CancellationException
                if (!opt.testWrite && !state.overwrite && !cancel && !closed) {
                    runCatching { drive.synchronizeCache() }
                        .onFailure { log("data disc: sync after failure failed: ${it.message}") }
                    if (dataWritten) {
                        // 全データを書き終えているなら、閉じられれば読める盤になる
                        closeAttempted = true
                        runCatching { closeSessionWithWait(state.isDvd, check, 5 * 60_000L, dataTrack) }
                            .onFailure { log("data disc: close after failure failed: ${it.message}") }
                    } else {
                        // 途中まで: 閉じない(欠けた木を「読める盤」にしない)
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
     * 書き込み途中でセッションを閉じられなかった盤を修復する。
     * データはそのままに、トラック/セッションのリードアウトだけを書き、
     * 他の機器から読める状態にする。未完了のファイルは不完全なまま。
     */
    fun repairIncompleteSession(check: () -> Unit = {}): DataDiscState {
        waitReady(120, check)
        val before = probe()
        if (before.overwrite) {
            throw IOException("この盤は上書き可能な RW です。必要なら消去して書き直してください")
        }
        if (before.status == 2 && before.lastSessionState == 3) {
            return before
        }
        if (before.status != 1 || before.lastSessionState == 3) {
            throw IOException(
                "この盤は修復できません(status=${before.status}, last=${before.lastSessionState})",
            )
        }
        var locked = false
        try {
            drive.preventMediumRemoval(true)
            locked = true
            runCatching { drive.synchronizeCache() }
                .onFailure { log("repair: sync failed: ${it.message}") }
            // 通常の書き込みと同じくマルチセッションを有効にしてから閉じる。
            // これをしないと、ドライブが「最後のセッション」と判断して DVD-ROM に
            // ファイナライズしてしまい、追記できなくなる。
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
                throw IOException("セッションを閉じましたが、盤はまだ完了状態ではありません")
            }
            return after
        } finally {
            if (locked) runCatching { drive.preventMediumRemoval(false) }
        }
    }

    /**
     * RW 盤を消去する。quick = true なら目次だけ消す速い消去。
     * BLANK は IMMED で戻るので、盤が空になるまで TEST UNIT READY と
     * READ DISC INFORMATION で確認する。
     */
    fun erase(quick: Boolean, onProgress: (Float) -> Unit = {}, check: () -> Unit = {}) {
        val profile = drive.currentProfile()
        if (!isErasableProfile(profile)) {
            throw IOException("このメディアは消去できません: ${drive.profileName(profile)}")
        }
        val isDvd = isDvdProfile(profile)
        // DVD-RW sequential はクイック消去すると「fast-blanked」になり、
        // 次の WRITE が ILLEGAL MODE FOR THIS TRACK (5/64) で失敗する。
        // 書き直せる状態に戻すには完全消去が要る。
        val fullBlank = !quick || profile == DVD_RW_SEQ
        if (quick && fullBlank) log("data disc: DVD-RW sequential needs full blank; ignoring quick")
        log("data disc: erase profile=0x%04X quick=%b full=%b".format(profile, quick, fullBlank))
        var locked = false
        try {
            drive.preventMediumRemoval(true)
            locked = true
            if (profile == 0x001A) {
                drive.formatDvdPlusRw(quick)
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
            throw IOException("消去が終わりませんでした")
        } finally {
            if (locked) runCatching { drive.preventMediumRemoval(false) }
        }
    }

    /**
     * セッションを閉じる。書き込み直後はドライブが「長い書き込み中」で
     * CLOSE(0x5B) に NOT READY(04/08) を返すことがあるので、準備できるまで待って再試行する。
     */
    private fun closeSessionWithWait(
        isDvd: Boolean,
        check: () -> Unit,
        timeoutMs: Long = 15 * 60_000L,
        track: Int = 0,
    ) {
        // まず書き込みキャッシュが落ち着くのを待つ。失敗しても CLOSE 自体は試す。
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
                // コマンドはリードアウトを書き終えるまで戻らない。それでも
                // ドライブによっては状態が遅れて変わるので、もう一度確認する。
                if (waitSessionSettled(isDvd, check, 2 * 60_000L)) return
                log("data disc: close not settled; retrying")
            } catch (e: ScsiException) {
                last = e
                if (e.senseKey == 2 && e.asc == 0x04) {
                    // 04/08 = 長い書き込み中、04/07 = 処理中
                    waited++
                    if (waited == 1 || waited % 10 == 0) {
                        log("data disc: close waiting (${waited}s): ${e.message}")
                    }
                    Thread.sleep(1000)
                    continue
                }
                if (e.senseKey == 5 && e.asc == 0x24) {
                    // すでに閉じているドライブ向け。状態が落ち着くまで待つ。
                    if (waitSessionSettled(isDvd, check, 2 * 60_000L)) return
                }
                if (e.senseKey == 5 && e.asc == 0x72 && e.ascq == 0x03 && !trackCloseTried) {
                    // 72/03 = セッション内に閉じていないトラックがある。
                    // 自動で用意された予約トラックはサイズが未確定なことがあり、
                    // 先にトラックを閉じないとセッションを閉じられない。
                    trackCloseTried = true
                    log("data disc: incomplete track in session; closing track")
                    runCatching { drive.closeTrackSession(1, track = track, immed = false) }
                        .onFailure { log("data disc: close track failed: ${it.message}") }
                    continue
                }
                throw e
            }
        }
        throw IOException("セッションを閉じられませんでした(ドライブが書き込み中のままです)", last)
    }

    /** 最後の(いちばん大きい番号の)実トラック。CLOSE TRACK に使う。 */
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

    /** セッションが閉じたか。lastSessionState 1(未完了)/2(予約・損傷) の間はまだ。 */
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
        throw IOException("ドライブが書き込み後に応答しません", last)
    }
}