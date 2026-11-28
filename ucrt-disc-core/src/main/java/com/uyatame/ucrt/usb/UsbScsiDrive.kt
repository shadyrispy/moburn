package com.uyatame.ucrt.usb

import com.uyatame.ucrt.R
import com.uyatame.ucrt.S

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScsiException(val senseKey: Int, val asc: Int, val ascq: Int, message: String) : Exception(message)

data class TocTrack(val number: Int, val startLba: Int, val endLba: Int, val isAudio: Boolean)

private fun cdb(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

private fun be32(d: ByteArray, o: Int): Long =
    ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
        ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)

/** USB Bulk-Only Transport 上で SCSI/MMC コマンドを直接発行する光学ドライブ制御クラス */
class UsbScsiDrive private constructor(
    private val connection: UsbDeviceConnection,
    private val itf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    val name: String,
    /** USB 機器の名前(取り外されたのがこのドライブかを見分ける) */
    val deviceName: String,
) {
    private var tag = 0x100
    private var sectorType = 0x04
    var logger: ((String) -> Unit)? = null
    @Volatile var verbose = false

    companion object {
        /** Bulk-Only(protocol 0x50)のマスストレージIFを探す */
        fun findInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val f = device.getInterface(i)
                if (f.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && f.interfaceProtocol == 0x50) {
                    var hasIn = false
                    var hasOut = false
                    for (j in 0 until f.endpointCount) {
                        val ep = f.getEndpoint(j)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true else hasOut = true
                        }
                    }
                    if (hasIn && hasOut) return f
                }
            }
            return null
        }

        /** UAS(protocol 0x62)しか持たないか */
        fun isUasOnly(device: UsbDevice): Boolean {
            var uas = false
            for (i in 0 until device.interfaceCount) {
                val f = device.getInterface(i)
                if (f.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && f.interfaceProtocol == 0x62) uas = true
            }
            return uas && findInterface(device) == null
        }

        fun describe(dev: UsbDevice): String {
            val sb = StringBuilder("USB %04X:%04X %s".format(dev.vendorId, dev.productId, UsbCompat.productName(dev) ?: ""))
            for (i in 0 until dev.interfaceCount) {
                val f = dev.getInterface(i)
                sb.append("\n  IF#%d alt=%d class=%d sub=%d proto=0x%02X ep=%d".format(
                    f.id, UsbCompat.alternate(f), f.interfaceClass, f.interfaceSubclass, f.interfaceProtocol, f.endpointCount,
                ))
            }
            return sb.toString()
        }

        fun open(manager: UsbManager, device: UsbDevice): UsbScsiDrive {
            val itf = findInterface(device) ?: throw IllegalStateException(S(R.string.no_bulk_only_interface_found))
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (i in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
                }
            }
            if (epIn == null || epOut == null) throw IllegalStateException(S(R.string.no_bulk_endpoints_found))
            val conn = manager.openDevice(device) ?: throw IllegalStateException(S(R.string.cannot_open_device))
            if (!conn.claimInterface(itf, true)) {
                conn.close()
                throw IllegalStateException(S(R.string.cannot_claim_interface))
            }
            UsbCompat.setInterface(conn, itf)
            val n = listOfNotNull(UsbCompat.manufacturerName(device), UsbCompat.productName(device))
                .joinToString(" ").ifBlank { device.deviceName }
            return UsbScsiDrive(conn, itf, epIn, epOut, n, device.deviceName)
        }

        fun profileName(p: Int): String = when (p) {
            0x00 -> S(R.string.no_media)
            0x08 -> "CD-ROM / CD-DA"
            0x09 -> "CD-R"
            0x0A -> "CD-RW"
            0x10 -> "DVD-ROM"
            0x11 -> "DVD-R"
            0x13, 0x14 -> "DVD-RW"
            0x1A -> "DVD+RW"
            0x1B -> "DVD+R"
            0x2B -> "DVD+R DL"
            0x40 -> "BD-ROM"
            0x41, 0x42 -> "BD-R"
            0x43 -> "BD-RE"
            else -> S(R.string.unknown_0x).format(p)
        }
    }

    /**
     * 閉じる。ほかのスレッドがコマンドの途中なら、それが終わるまで待つ
     * (転送の途中で閉じると、OS の中で解放済みの領域を使ってしまい、落ちることがある)
     */
    @Synchronized
    fun close() {
        runCatching { connection.releaseInterface(itf) }
        runCatching { connection.close() }
    }

    private fun clearHalt(ep: UsbEndpoint): Boolean =
        runCatching { connection.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 2000) >= 0 }
            .getOrDefault(false)

    /**
     * Bulk-Only Mass Storage のリセット。ドライブが前のコマンドの途中で止まったときに使う。
     * 仕様ではリセット後 5 秒ほど待つ必要があるので、settleMs で待つ。
     * 抜き差ししなくても復帰できることがある。
     */
    @Synchronized
    fun resetBot(settleMs: Int = 5000) {
        val r = runCatching {
            connection.controlTransfer(0x21, 0xFF, 0, itf.id, null, 0, 2000)
        }.getOrDefault(-1)
        val hi = clearHalt(epIn)
        val ho = clearHalt(epOut)
        logger?.invoke("usb: BOT reset r=$r in=$hi out=$ho, wait ${settleMs}ms")
        if (settleMs > 0) Thread.sleep(settleMs.toLong())
    }

    /** BOT Reset Recovery: 通信が詰まったときの復旧 */
    private fun resetRecovery() {
        resetBot(5000)
    }

    /**
     * データをドライブへ送るコマンド(WRITE・MODE SELECT・SEND CUE SHEET など)。
     * 失敗したら ScsiException(センスキー付き)
     */
    @Synchronized
    fun executeOut(cdb: ByteArray, out: ByteArray, off: Int = 0, len: Int = out.size, timeout: Int = 60000) {
        val cbw = ByteArray(31)
        val bb = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        val t = tag++
        bb.putInt(0x43425355)
        bb.putInt(t)
        bb.putInt(len)
        bb.put(0.toByte()) // ホスト → ドライブ
        bb.put(0.toByte())
        bb.put(cdb.size.toByte())
        bb.put(cdb)
        val op = "cmd=0x%02X".format(cdb[0].toInt() and 0xFF)
        if (connection.bulkTransfer(epOut, cbw, 31, timeout) != 31) {
            resetRecovery()
            throw ScsiException(-1, 0, 0, S(R.string.usb_send_failed_2))
        }
        var sent = 0
        var dataFail = false
        while (sent < len) {
            val n = minOf(16384, len - sent)
            val r = UsbCompat.bulk(connection, epOut, out, off + sent, n, timeout)
            if (r <= 0) {
                dataFail = true
                runCatching { clearHalt(epOut) }
                break
            }
            sent += r
        }
        val csw = ByteArray(13)
        var r = connection.bulkTransfer(epIn, csw, 13, timeout)
        if (r != 13) {
            runCatching { clearHalt(epIn) }
            r = connection.bulkTransfer(epIn, csw, 13, timeout)
            if (r != 13) {
                resetRecovery()
                logger?.invoke(S(R.string.csw_receive_failed, op))
                throw ScsiException(-1, 0, 0, S(R.string.usb_receive_failed_drive_may))
            }
        }
        if (ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN).int != 0x53425355) {
            resetRecovery()
            throw ScsiException(-1, 0, 0, S(R.string.invalid_usb_response))
        }
        val status = csw[12].toInt()
        // 8〜11: 転送できなかったバイト数。書き込みでは 0 でなければ失敗
        val residue = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN).getInt(8)
        if (status == 2) {
            resetRecovery()
            throw ScsiException(-1, 0, 0, S(R.string.usb_phase_error))
        }
        if (status != 0 || dataFail || residue != 0) {
            val s = try {
                execute(cdb(0x03, 0, 0, 0, 18, 0), 18, withSense = false).copyOf(18)
            } catch (e: Exception) {
                throw ScsiException(-1, 0, 0, S(R.string.scsi_command_failed))
            }
            val key = s[2].toInt() and 0x0F
            val asc = s[12].toInt() and 0xFF
            val ascq = s[13].toInt() and 0xFF
            val msg = S(R.string.scsi_error_key_asc).format(key, asc, ascq) + " ($op)"
            logger?.invoke(msg)
            throw ScsiException(key, asc, ascq, msg)
        }
    }

    @Synchronized
    fun execute(cdb: ByteArray, inLen: Int, timeout: Int = 30000, withSense: Boolean = true): ByteArray {
        val data = ByteArray(inLen)
        val cbw = ByteArray(31)
        val bb = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        val t = tag++
        bb.putInt(0x43425355)
        bb.putInt(t)
        bb.putInt(inLen)
        bb.put(if (inLen > 0) 0x80.toByte() else 0.toByte())
        bb.put(0.toByte())
        bb.put(cdb.size.toByte())
        bb.put(cdb)
        val op = "cmd=0x%02X".format(cdb[0].toInt() and 0xFF)
        if (connection.bulkTransfer(epOut, cbw, 31, timeout) != 31) {
            resetRecovery()
            // 接続直後は1回目が失敗しやすいが自動で復旧するため、詳細ログのときだけ記録
            if (verbose) logger?.invoke(S(R.string.usb_send_failed, op))
            throw ScsiException(-1, 0, 0, S(R.string.usb_send_failed_2))
        }
        var got = 0
        var dataFail = false
        while (got < inLen) {
            val n = minOf(16384, inLen - got)
            val r = UsbCompat.bulk(connection, epIn, data, got, n, timeout)
            if (r < 0) {
                dataFail = true
                runCatching { clearHalt(epIn) }
                break
            }
            got += r
            if (r < n) break
        }
        val csw = ByteArray(13)
        var r = connection.bulkTransfer(epIn, csw, 13, timeout)
        if (r != 13) {
            runCatching { clearHalt(epIn) }
            r = connection.bulkTransfer(epIn, csw, 13, timeout)
            if (r != 13) {
                resetRecovery()
                logger?.invoke(S(R.string.csw_receive_failed, op))
                throw ScsiException(-1, 0, 0, S(R.string.usb_receive_failed_drive_may))
            }
        }
        if (ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN).int != 0x53425355) {
            resetRecovery()
            throw ScsiException(-1, 0, 0, S(R.string.invalid_usb_response))
        }
        val status = csw[12].toInt()
        if (status == 2) {
            resetRecovery()
            throw ScsiException(-1, 0, 0, S(R.string.usb_phase_error))
        }
        if (status != 0 || dataFail) {
            if (!withSense) throw ScsiException(-1, 0, 0, S(R.string.scsi_command_failed))
            val s = try {
                execute(cdb(0x03, 0, 0, 0, 18, 0), 18, withSense = false).copyOf(18)
            } catch (e: Exception) {
                throw ScsiException(-1, 0, 0, S(R.string.scsi_command_failed))
            }
            val key = s[2].toInt() and 0x0F
            val asc = s[12].toInt() and 0xFF
            val ascq = s[13].toInt() and 0xFF
            val msg = S(R.string.scsi_error_key_asc).format(key, asc, ascq) + " ($op)"
            logger?.invoke(msg)
            throw ScsiException(key, asc, ascq, msg)
        }
        return if (got == inLen) data else data.copyOf(got)
    }

    fun inquiry(): String {
        val d = execute(cdb(0x12, 0, 0, 0, 36, 0), 36)
        if (d.size < 32) return name
        val type = d[0].toInt() and 0x1F
        return (String(d, 8, 8).trim() + " " + String(d, 16, 16).trim() + " (type=$type)").trim()
    }

    fun testUnitReady() { execute(cdb(0, 0, 0, 0, 0, 0), 0) }

    /** (総セクタ数, ブロックサイズ) */
    fun readCapacity(): Pair<Long, Int> {
        val d = execute(cdb(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0), 8)
        if (d.size < 8) throw ScsiException(-1, 0, 0, S(R.string.invalid_usb_response))
        return (be32(d, 0) + 1) to be32(d, 4).toInt()
    }

    fun currentProfile(): Int {
        // 応答はすぐ返るコマンド。詰まったドライブを長く待たないよう短めにする。
        val d = execute(cdb(0x46, 0x02, 0, 0, 0, 0, 0, 0, 8, 0), 8, timeout = 5000)
        if (d.size < 8) return 0
        return ((d[6].toInt() and 0xFF) shl 8) or (d[7].toInt() and 0xFF)
    }

    /** トラック一覧とリードアウトLBA。LBA形式で失敗したらMSF形式で再試行する。 */
    fun readToc(): Pair<List<TocTrack>, Int> {
        var msf = false
        val d = try {
            execute(ScsiCdb.readToc(0, 1, 804), 804)
        } catch (e: ScsiException) {
            if (e.senseKey == -1) throw e
            msf = true
            execute(ScsiCdb.readToc(0, 1, 804, msf = true), 804)
        }
        if (d.size < 4) throw ScsiException(-1, 0, 0, S(R.string.toc_response_too_short))
        val len = ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF)
        val cnt = (len - 2) / 8
        val e = ArrayList<Triple<Int, Int, Int>>()
        for (i in 0 until cnt) {
            val o = 4 + i * 8
            if (o + 8 > d.size) break
            val lba = if (msf) {
                ((d[o + 5].toInt() and 0xFF) * 60 + (d[o + 6].toInt() and 0xFF)) * 75 +
                    (d[o + 7].toInt() and 0xFF) - 150
            } else be32(d, o + 4).toInt()
            e.add(Triple(d[o + 2].toInt() and 0xFF, d[o + 1].toInt() and 0x0F, lba))
        }
        val leadOut = e.firstOrNull { it.first == 0xAA }?.third ?: 0
        val real = e.filter { it.first in 1..99 }
        if (real.isEmpty()) throw ScsiException(-1, 0, 0, S(R.string.no_tracks_in_toc))
        val tracks = real.mapIndexed { i, t ->
            val audio = (t.second and 0x4) == 0
            val next = real.getOrNull(i + 1)
            var end = next?.third ?: leadOut
            if (audio && next != null && (next.second and 0x4) != 0) {
                end = (next.third - 11400).coerceAtLeast(t.third + 1)
            }
            TocTrack(t.first, t.third, end, audio)
        }
        return tracks to leadOut
    }

    /** speedKbps = 0 で最大速度 (1x = 176 kB/s) */
    fun setSpeed(speedKbps: Int) {
        execute(ScsiCdb.setSpeed(speedKbps), 0)
    }

    private fun readCdRaw(lba: Int, count: Int, c2: Boolean): ByteArray {
        val size = count * (if (c2) 2646 else 2352)
        return execute(
            cdb(
                0xBE, sectorType,
                (lba shr 24) and 0xFF, (lba shr 16) and 0xFF, (lba shr 8) and 0xFF, lba and 0xFF,
                (count shr 16) and 0xFF, (count shr 8) and 0xFF, count and 0xFF,
                if (c2) 0x12 else 0x10, 0, 0,
            ),
            size,
        )
    }

    fun readCd(lba: Int, count: Int, c2: Boolean): ByteArray {
        try {
            return readCdRaw(lba, count, c2)
        } catch (e: ScsiException) {
            // セクタータイプ指定(CD-DA)を受け付けないドライブ向け: タイプ指定なしで再試行
            if (e.senseKey == 5 && e.asc == 0x24 && sectorType != 0) {
                sectorType = 0
                logger?.invoke(S(R.string.read_cd_switched_to_no))
                return readCdRaw(lba, count, c2)
            }
            throw e
        }
    }

    fun read10(lba: Long, count: Int, block: Int): ByteArray = execute(
        cdb(
            0x28, 0,
            ((lba shr 24) and 0xFF).toInt(), ((lba shr 16) and 0xFF).toInt(),
            ((lba shr 8) and 0xFF).toInt(), (lba and 0xFF).toInt(),
            0, (count shr 8) and 0xFF, count and 0xFF, 0,
        ),
        count * block,
    )

    // ---- 書き込み(CD-R / CD-RW) ----

    /** ディスクの状態(READ DISC INFORMATION) */
    class DiscInfo(
        /** 0 = 空、1 = 追記できる、2 = 書き込み済み(閉じている) */
        val status: Int,
        /** 消去できる(CD-RW) */
        val erasable: Boolean,
        /** 書き込める最後の位置(リードアウトの始まりの LBA。分からなければ 0) */
        val lastLeadOut: Long,
        /** 最後のセッションの状態(0=空、1=未完了、2=予約/損傷、3=完了) */
        val lastSessionState: Int = 0,
    )

    /**
     * READ DISC INFORMATION。msf = true は CD(20〜23 が MSF)、false は DVD(20〜23 が LBA)。
     * 20〜23 は「書き込める最後のリードアウト開始位置」で、空盤でも盤の容量が分かる。
     */
    fun readDiscInfo(msf: Boolean = true): DiscInfo {
        val d = execute(cdb(0x51, 0, 0, 0, 0, 0, 0, 0, 34, 0), 34)
        if (d.size < 24) throw ScsiException(-1, 0, 0, S(R.string.disc_information_response_too_short))
        val status = d[2].toInt() and 0x03
        val lastSessionState = (d[2].toInt() shr 2) and 0x03
        val erasable = (d[2].toInt() and 0x10) != 0
        // 20〜23: 書き込める最後のリードアウトの位置。CD は MSF、DVD は LBA。
        val raw = be32(d, 20)
        val lo = if (raw == 0xFFFF_FFFFL) {
            0L
        } else if (msf) {
            val m = d[21].toInt() and 0xFF
            val s = d[22].toInt() and 0xFF
            val f = d[23].toInt() and 0xFF
            ((m * 60 + s) * 75 + f - 150).toLong()
        } else {
            raw
        }
        return DiscInfo(status, erasable, lo, lastSessionState)
    }

    /** READ TRACK INFORMATION(0x52)の応答。DVD-R のセッション/次に書ける位置の取得に使う */
    class TrackInfo(
        val track: Int,
        val session: Int,
        /** 0 = 2ch オーディオ、4 = データ など */
        val trackMode: Int,
        /** byte5 bit5: トラックが損傷している */
        val damage: Boolean,
        val blank: Boolean,
        val packet: Boolean,
        val dataMode: Int,
        val nwaValid: Boolean,
        val nwa: Long,
        val freeBlocks: Long,
        val trackStart: Long,
        val trackSize: Long,
        val lraValid: Boolean,
        val lra: Long,
    )

    fun readTrackInfo(track: Int = 0xFF): TrackInfo {
        val d = execute(ScsiCdb.readTrackInfo(track), 36)
        if (d.size < 32) throw ScsiException(-1, 0, 0, S(R.string.track_information_response_too_short))
        // MMC: byte 7 bit0 = NWA_V、bit1 = LRA_V
        val nwaValid = (d[7].toInt() and 0x01) != 0
        val lraValid = (d[7].toInt() and 0x02) != 0
        val free = be32(d, 16)
        return TrackInfo(
            track = d[2].toInt() and 0xFF,
            session = d[3].toInt() and 0xFF,
            trackMode = d[5].toInt() and 0x0F,
            damage = (d[5].toInt() and 0x20) != 0,
            blank = (d[6].toInt() and 0x40) != 0,
            packet = (d[6].toInt() and 0x20) != 0,
            dataMode = d[6].toInt() and 0x0F,
            nwaValid = nwaValid,
            nwa = if (nwaValid) be32(d, 12) else -1,
            freeBlocks = if (free == 0xFFFF_FFFFL) -1 else free,
            trackStart = be32(d, 8),
            trackSize = if (d.size >= 28) be32(d, 24) else 0,
            lraValid = lraValid,
            lra = if (lraValid) be32(d, 28) else -1,
        )
    }

    /** DVD-R/-RW で次のトラックを予約する(RESERVE TRACK)。size は 2048 バイトのブロック数 */
    fun reserveTrack(sizeBlocks: Long) {
        execute(ScsiCdb.reserveTrack(sizeBlocks), 0, timeout = 60_000)
    }

    /** 媒体の取り出しを禁止/許可する(書き込み中の誤抜去を防ぐ) */
    fun preventMediumRemoval(prevent: Boolean) {
        execute(ScsiCdb.preventMediumRemoval(prevent), 0)
    }

    /** READ DISC STRUCTURE(0xAD)。DVD の物理形式・book type などの取得 */
    fun readDiscStructure(format: Int, mediaType: Int = 0, layer: Int = 0, length: Int = 2052): ByteArray =
        execute(ScsiCdb.readDiscStructure(format, mediaType, layer, length), length)

    /** GET CONFIGURATION(0x46)で、ドライブがその feature を持っているか */
    fun hasFeature(code: Int): Boolean {
        val d = execute(cdb(0x46, 0x02, 0, code, 0, 0, 0, 0, 16, 0), 16)
        if (d.size < 12) return false
        val found = ((d[8].toInt() and 0xFF) shl 8) or (d[9].toInt() and 0xFF)
        return found == code
    }

    /** READ TOC format 1 のマルチセッション情報 */
    class TocLastSession(
        val firstSession: Int,
        val lastSession: Int,
        /** 最後のセッションの最初のトラック番号 */
        val firstTrack: Int,
        /** 最後のセッションの先頭 LBA */
        val startLba: Long,
    )

    fun readTocLastSession(): TocLastSession? {
        val d = execute(ScsiCdb.readToc(1, 0, 12), 12)
        if (d.size < 12) return null
        val firstSession = d[2].toInt() and 0xFF
        val lastSession = d[3].toInt() and 0xFF
        val firstTrack = d[6].toInt() and 0xFF
        if (firstTrack == 0) return null
        return TocLastSession(firstSession, lastSession, firstTrack, be32(d, 8))
    }

    /** 現在のプロファイル(0x0002 CD-R、0x0011 DVD-R など)の表示名 */
    fun profileName(profile: Int): String = when (profile) {
        0x0008 -> "CD-ROM"
        0x0009 -> "CD-R"
        0x000A -> "CD-RW"
        0x000B -> "DVD-R sequential"
        0x0010 -> "DVD-ROM"
        0x0011 -> "DVD-R"
        0x0012 -> "DVD-RAM"
        0x0013, 0x0014 -> "DVD-RW"
        0x001A -> "DVD+RW"
        0x001B -> "DVD+R"
        0x001C -> "DVD+R DL"
        0x002B -> "DVD-R DL"
        else -> "profile 0x%04X".format(profile)
    }

    /** 書き込みの条件(モードページ 05h)を設定する */
    fun setWriteParameters(
        writeType: Int,
        testWrite: Boolean,
        multiSession: Boolean = false,
        /** 0 = 2352 バイト raw、8 = 2048 バイト Mode 1 */
        blockType: Int = 0,
        /** 0 = CD-ROM/CD-DA、0x10 = CD-I など */
        sessionFormat: Int = 0,
        /** 0 = 2ch オーディオ、4 = データ */
        trackMode: Int = 0,
        /** TAO のトラック間の無音(セクター) */
        taoGap: Int = 150,
        /** MMC の現在のプロファイル。DVD のページ 05h を正しく組むために使う */
        profile: Int = 0,
    ) {
        // DVD+RW / DVD+R は MODE SELECT を使わない(libburn と同じ)。
        // ここでページ 05h を送ると、ドライブによっては書き込みが失敗する。
        if (profile == 0x1A || profile == 0x1B || profile == 0x2B || profile == 0x12) return
        val sense = execute(cdb(0x5A, 0x08, 0x05, 0, 0, 0, 0, 0, 0xFF, 0), 0xFF)
        if (sense.size < 8 + 16) throw ScsiException(-1, 0, 0, S(R.string.cannot_read_write_parameters))
        val bdl = ((sense[6].toInt() and 0xFF) shl 8) or (sense[7].toInt() and 0xFF)
        val p = 8 + bdl
        // ページ 05h が返らない(書き込みに非対応の)ドライブでは、範囲の外を読まないように
        if (p + 2 > sense.size || (sense[p].toInt() and 0x3F) != 0x05) {
            throw ScsiException(-1, 0, 0, S(R.string.cannot_read_write_parameters))
        }
        val plen = (sense[p + 1].toInt() and 0xFF) + 2
        val page = sense.copyOfRange(p, minOf(sense.size, p + plen))
        if (page.size < 16) throw ScsiException(-1, 0, 0, S(R.string.cannot_read_write_parameters))
        page[0] = (page[0].toInt() and 0x3F).toByte() // PS は送り返さない
        ScsiWritePage5.compose(
            page,
            writeType = writeType,
            testWrite = testWrite,
            multiSession = multiSession,
            blockType = blockType,
            sessionFormat = sessionFormat,
            trackMode = trackMode,
            taoGap = taoGap,
            profile = profile,
        )
        val data = ByteArray(8) + page
        executeOut(cdb(0x55, 0x10, 0, 0, 0, 0, 0, (data.size shr 8) and 0xFF, data.size and 0xFF, 0), data)
    }

    /** 書き込みの速さ(kB/s。0 で最大)。読み込みは最大のまま */
    fun setWriteSpeed(writeKbps: Int) {
        val w = if (writeKbps <= 0) 0xFFFF else writeKbps.coerceAtMost(0xFFFF)
        execute(cdb(0xBB, 0, 0xFF, 0xFF, (w shr 8) and 0xFF, w and 0xFF, 0, 0, 0, 0, 0, 0), 0)
    }

    /** SAO の CUE シートを送る */
    fun sendCueSheet(cue: ByteArray) {
        executeOut(cdb(0x5D, 0, 0, 0, 0, 0, (cue.size shr 16) and 0xFF, (cue.size shr 8) and 0xFF, cue.size and 0xFF, 0), cue)
    }

    /** 次に書き込める位置(TAO。まだ書いていないトラックの READ TRACK INFORMATION) */
    fun nextWritableAddress(): Int {
        val d = execute(cdb(0x52, 0x01, 0, 0, 0, 0xFF, 0, 0, 36, 0), 36)
        if (d.size < 16) throw ScsiException(-1, 0, 0, S(R.string.track_information_response_too_short))
        val nwaValid = (d[7].toInt() and 0x01) != 0
        if (!nwaValid) throw ScsiException(-1, 0, 0, S(R.string.no_writable_address_found))
        return be32(d, 12).toInt()
    }

    /** 2352 バイトのセクターを count 個書き込む(lba は負でもよい: SAO の最初の無音) */
    fun write10(lba: Int, data: ByteArray, off: Int, count: Int) {
        executeOut(ScsiCdb.write10(lba.toLong(), count), data, off, count * 2352)
    }

    /** データ用の WRITE(10)。blockSize はモードページ 05h の Data Block Type に合わせる */
    fun writeData10(lba: Long, blockSize: Int, data: ByteArray, off: Int, count: Int) {
        require(count in 0..0xFFFF) { "WRITE(10) の count が範囲外: $count" }
        executeOut(ScsiCdb.write10(lba, count), data, off, count * blockSize)
    }

    /** 大きな転送用の WRITE(12)(48 ビット LBA)。DVD の長い書き込みに使う */
    fun writeData12(lba: Long, blockSize: Int, data: ByteArray, off: Int, count: Long) {
        require(count in 0..0xFFFF_FFFFL)
        require(count * blockSize <= Int.MAX_VALUE) { "WRITE(12) の転送が大きすぎます: $count x $blockSize" }
        executeOut(ScsiCdb.write12(lba, count), data, off, (count * blockSize).toInt())
    }

    /** ドライブのバッファーの中身をディスクに書き終える */
    fun synchronizeCache() {
        execute(cdb(0x35, 0x02, 0, 0, 0, 0, 0, 0, 0, 0), 0, timeout = 600_000)
    }

    /** TAO: トラック(func=1)・セッション(func=2)を閉じる */
    fun closeTrackSession(func: Int, track: Int = 0, immed: Boolean = true) {
        execute(ScsiCdb.closeTrackSession(func, track, immed), 0, timeout = 600_000)
    }

    /**
     * DVD+RW の Basic Format (Format Type 26h)。
     * quick=true は Quick Start を立て、背景フォーマットにする。
     */
    fun formatDvdPlusRw(quick: Boolean = true) {
        executeOut(
            cdb(0x04, 0x11, 0, 0, 0, 0),
            dvdPlusRwFormatList(quick),
            timeout = if (quick) 60_000 else 45 * 60_000,
        )
    }

    /** CD-RW / DVD-RW の消去(minimal = 目次だけ消す速い消去) */
    fun blank(minimal: Boolean) {
        // 完全消去は 4.7GB で 15〜30 分かかる。10 分で切ると、ドライブは
        // まだ消去中なのにアプリだけ失敗扱いになる。
        val timeout = if (minimal) 10 * 60_000 else 45 * 60_000
        execute(cdb(0xA1, 0x10 or (if (minimal) 0x01 else 0x00), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0, timeout = timeout)
    }

    fun eject() {
        runCatching { execute(cdb(0x1E, 0, 0, 0, 0, 0), 0) }
        execute(cdb(0x1B, 0, 0, 0, 0x02, 0), 0)
    }
}

/**
 * Write Parameters Mode Page 05h のうち、書き込み方式に関わるバイトを組み立てる。
 * DVD-R/RW sequential は LS_V / FP / パケットサイズを省くと、予約は通っても
 * 最初の WRITE で失敗し、空の未完了セッションだけが残ることがある。
 */
internal object ScsiWritePage5 {
    fun compose(
        page: ByteArray,
        writeType: Int,
        testWrite: Boolean,
        multiSession: Boolean,
        blockType: Int,
        sessionFormat: Int,
        trackMode: Int,
        taoGap: Int,
        profile: Int,
    ) {
        when (profile) {
            // DVD-R / DVD-RW sequential / DVD-R DL: Incremental Streaming
            0x11, 0x14, 0x15 -> {
                if (writeType == 2) {
                    // DAO (Disc-at-Once)。Feature 21h が使えないドライブ向け。
                    // LS_V / FP / パケットサイズは付けない (libburn と同じ)。
                    page[2] = (0x40 or (if (testWrite) 0x10 else 0) or 2).toByte()
                    page[3] = 5
                    page[4] = 8
                    page[5] = 0
                    page[8] = (sessionFormat and 0xFF).toByte()
                    page[13] = 0
                    page[14] = 0
                    page[15] = 0
                } else {
                    // 2: BUFE + LS_V + テスト書き込み + 書き込み方式
                    page[2] = (0x40 or 0x20 or (if (testWrite) 0x10 else 0) or (writeType and 0x0F)).toByte()
                    // 3: マルチセッション + FP(固定パケット) + トラックモード 5
                    page[3] = ((if (multiSession) 0xC0 else 0) or 0x20 or 5).toByte()
                    page[4] = 8 // 2048 バイト Mode 1
                    page[5] = 16 // リンクサイズ
                    page[8] = (sessionFormat and 0xFF).toByte()
                    page[13] = 16 // 32 KiB パケット
                    page[14] = 0
                    page[15] = 0
                }
            }
            // DVD-RW restricted overwrite: LS_V なし、固定パケット、トラックモード 5
            0x13 -> {
                page[2] = (0x40 or (if (testWrite) 0x10 else 0) or (writeType and 0x0F)).toByte()
                page[3] = (0x20 or 5).toByte()
                page[4] = 8
                page[5] = 16
                page[8] = (sessionFormat and 0xFF).toByte()
                page[13] = 16
                page[14] = 0
                page[15] = 0
            }
            else -> {
                // CD: BUFE(バッファーアンダーラン防止)・テスト書き込み・書き込み方式
                page[2] = (0x40 or (if (testWrite) 0x10 else 0) or (writeType and 0x0F)).toByte()
                // 3: マルチセッション・トラックモード(0 = 2ch オーディオ、4 = データ)
                page[3] = ((if (multiSession) 0xC0 else 0) or (trackMode and 0x0F)).toByte()
                // 4: データブロックの形式(0 = 生の 2352 バイト、8 = 2048 バイト Mode 1)
                page[4] = (blockType and 0xFF).toByte()
                page[8] = (sessionFormat and 0xFF).toByte()
                page[14] = ((taoGap shr 8) and 0xFF).toByte()
                page[15] = (taoGap and 0xFF).toByte()
            }
        }
    }
}
