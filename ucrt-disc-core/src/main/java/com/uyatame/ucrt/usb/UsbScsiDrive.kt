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

class ScsiException(val senseKey: Int, val asc: Int, val ascq: Int, message: String) : Exception(message) {
    /** 统一错误码（如 SCSI-2-04-08）。 */
    val code: String get() = ScsiErrorText.code(this)

    /** 用户的可读描述。 */
    val description: String get() = ScsiErrorText.describe(this)
}

data class TocTrack(val number: Int, val startLba: Int, val endLba: Int, val isAudio: Boolean)

/** GESN 的 media 事件快照；eventCode 为 0 表示无变化。 */
data class MediaEventState(val eventCode: Int, val present: Boolean, val doorOpen: Boolean)

/**
 * READ FORMAT CAPACITIES 的结果。formattedState 取描述符头 2 位：
 * 0=未格式化/空白，1=格式化中，2=已格式化，3=中间态（quick-blanked 的 DVD-RW）。
 */
data class FormatCapacityState(
    val formattedState: Int,
    val currentBlocks: Long,
    val maxBlocks: Long,
    /** Quick Grow 描述符（type 13h）给出的可扩展块数；无描述符为 -1。 */
    val quickGrowBlocks: Long = -1,
)

private fun cdb(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

private fun be32(d: ByteArray, o: Int): Long =
    ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
        ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)

/** 在 USB Bulk-Only Transport 上直接发出 SCSI/MMC 命令的光学驱动器控制类 */
class UsbScsiDrive private constructor(
    private val connection: UsbDeviceConnection,
    private val itf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    val name: String,
    /** USB 设备的名称（用于辨别拔出的是不是这个驱动器） */
    val deviceName: String,
) {
    private var tag = 0x100
    private var sectorType = 0x04

    // libburn 的重试策略：NOT READY 类错误重试同一命令，等待逐步加长。
    private var retryCount = 0
    private var gesnSupported: Boolean? = null
    var logger: ((String) -> Unit)? = null
    @Volatile var verbose = false

    companion object {
        /** 查找 Bulk-Only（protocol 0x50）的大容量存储接口 */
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

        /** 是否只有 UAS（protocol 0x62）接口 */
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
            0x0B, 0x11 -> "DVD-R"
            0x13, 0x14 -> "DVD-RW"
            0x12 -> "DVD-RAM"
            0x1A -> "DVD+RW"
            0x1B -> "DVD+R"
            0x1C -> "reserved 0x001C"
            0x2B -> "DVD+R DL"
            0x40 -> "BD-ROM"
            0x41, 0x42 -> "BD-R"
            0x43 -> "BD-RE"
            else -> S(R.string.unknown_0x, p)
        }
    }

    /**
     * 关闭。如果其他线程的命令还在执行中，会等到它结束
     * （在传输中途关闭，可能用到 OS 中已释放的内存而导致崩溃）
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
     * Bulk-Only Mass Storage 的复位。在驱动器卡在上一个命令中途时使用。
     * 规范要求复位后等待约 5 秒，因此用 settleMs 等待。
     * 有时不用重新插拔也能恢复。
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

    /** BOT Reset Recovery：通信卡住时的恢复 */
    private fun resetRecovery() {
        resetBot(5000)
    }

    /**
     * 向驱动器发送数据的命令（WRITE、MODE SELECT、SEND CUE SHEET 等）。
     * 失败时抛出 ScsiException（带 sense key）
     */
    @Synchronized
    fun executeOut(cdb: ByteArray, out: ByteArray, off: Int = 0, len: Int = out.size, timeout: Int = 60000) {
        val cbw = ByteArray(31)
        val bb = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        val t = tag++
        bb.putInt(0x43425355)
        bb.putInt(t)
        bb.putInt(len)
        bb.put(0.toByte()) // 主机 → 驱动器
        bb.put(0.toByte())
        bb.put(cdb.size.toByte())
        bb.put(cdb)
        val op = "cmd=0x%02X".format(cdb[0].toInt() and 0xFF)
        if (connection.bulkTransfer(epOut, cbw, 31, timeout) != 31) {
            resetRecovery()
            throw ScsiException(-1, 0, 0, S(R.string.usb_send_failed_2))
        }
        // libburn：WRITE 类命令在 NOT READY/ becoming ready 时重试同一条命令，
        // 等待从 0 开始按 2ms 递增，封顶 25ms（spc.h Libburn_scsi_write_retry_*）。
        val isWrite = cdb[0] == 0x2A.toByte() || cdb[0] == 0xAA.toByte()
        var attempt = 0
        while (true) {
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
            }
            val cswOk = r == 13 && ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN).int == 0x53425355
            val residue = if (cswOk) ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN).getInt(8) else 0
            val status = if (cswOk) csw[12].toInt() else -1
            if (cswOk && status == 0 && !dataFail && residue == 0) return
            if (cswOk && status == 2) {
                resetRecovery()
                throw ScsiException(-1, 0, 0, S(R.string.usb_phase_error))
            }
            val s = runCatching {
                execute(cdb(0x03, 0, 0, 0, 18, 0), 18, withSense = false).copyOf(18)
            }.getOrNull()
            val key = s?.get(2)?.toInt()?.and(0x0F) ?: -1
            val asc = s?.get(12)?.toInt()?.and(0xFF) ?: 0
            val ascq = s?.get(13)?.toInt()?.and(0xFF) ?: 0
            // libburn 的 RETRY 规则：NOT READY（key=2，含 04/08 long write in
            // progress）、UNIT ATTENTION（key=6）、ABORTED COMMAND（key=B）与
            // 通信类（asc=08h）重试；介质/写入错误不重试。
            val retryable = key == 2 || key == 6 || key == 0x0B || asc == 0x08
            if (!retryable || attempt >= 40) {
                if (!cswOk) {
                    resetRecovery()
                    logger?.invoke(S(R.string.csw_receive_failed, op))
                    throw ScsiException(-1, 0, 0, S(R.string.usb_receive_failed_drive_may))
                }
                val msg = S(R.string.scsi_error_key_asc, key, asc, ascq) + " ($op)"
                logger?.invoke(msg)
                throw ScsiException(key, asc, ascq, msg)
            }
            attempt++
            retryCount++
            logger?.invoke("retry #$attempt ($op) sense=$key/$asc/$ascq")
            if (isWrite) Thread.sleep(minOf(25L, attempt * 2L)) else Thread.sleep(100L)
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
            // 刚连接时第 1 次容易失败，但会自动恢复，因此仅在详细日志时记录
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
        val bbCsw = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        if (bbCsw.int != 0x53425355 || bbCsw.getInt(4) != t) {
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
            val msg = S(R.string.scsi_error_key_asc, key, asc, ascq) + " ($op)"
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

    /** growisofs 同款：读当前格式状态判断盘是否真的可写（快速擦除 ≠ 已格式化）。 */
    fun readFormatCapacities(): FormatCapacityState {
        val d = execute(ScsiCdb.readFormatCapacities(), 64)
        if (d.size < 12) throw ScsiException(-1, 0, 0, S(R.string.scsi_command_failed))
        val listLen = ((d[3].toInt() and 0xFF)) - 8
        // 当前容量描述符在 8..16；当前状态在 8 号字节的高 2 位。
        val current = ((d[8].toInt() and 0xFF) shl 24) or ((d[9].toInt() and 0xFF) shl 16) or
            ((d[10].toInt() and 0xFF) shl 8) or (d[11].toInt() and 0xFF)
        val state = (d[8].toInt() shr 6) and 0x03
        var max = 0L
        var quickGrow = -1L
        var i = 16
        while (i + 8 <= 8 + listLen && i < d.size) {
            val type = (d[i + 4].toInt() shr 2) and 0x3F
            if (max == 0L && (type == 0x00 || type == 0x10 || type == 0x15)) {
                max = ((d[i].toLong() and 0xFF) shl 24) or ((d[i + 1].toLong() and 0xFF) shl 16) or
                    ((d[i + 2].toLong() and 0xFF) shl 8) or (d[i + 3].toLong() and 0xFF)
            }
            if (type == 0x13) {
                quickGrow = ((d[i].toLong() and 0xFF) shl 24) or ((d[i + 1].toLong() and 0xFF) shl 16) or
                    ((d[i + 2].toLong() and 0xFF) shl 8) or (d[i + 3].toLong() and 0xFF)
            }
            i += 8
        }
        return FormatCapacityState(state, current.toLong() and 0x03FF_FFFF, max, quickGrow)
    }

    /** 执行 Quick Grow（IMMED），随后由调用方用 TUR 等待完成。 */
    fun formatQuickGrow() {
        executeOut(ScsiCdb.formatUnitQuickGrow(), ByteArray(0))
    }

    /** 让处于 stopped 状态的光驱启动；不支持时由调用方忽略。 */
    fun startUnit() { execute(ScsiCdb.startUnit(), 0, timeout = 5000) }

    /** （总扇区数，块大小） */
    fun readCapacity(): Pair<Long, Int> {
        val d = execute(cdb(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0), 8)
        if (d.size < 8) throw ScsiException(-1, 0, 0, S(R.string.invalid_usb_response))
        return (be32(d, 0) + 1) to be32(d, 4).toInt()
    }

    fun currentProfile(): Int {
        // 响应很快返回的命令。为避免长时间等待卡住的驱动器，超时设得较短。
        val d = execute(cdb(0x46, 0x02, 0, 0, 0, 0, 0, 0, 8, 0), 8, timeout = 5000)
        if (d.size < 8) return 0
        return ((d[6].toInt() and 0xFF) shl 8) or (d[7].toInt() and 0xFF)
    }

    /** 曲目列表与导出区 LBA。LBA 形式失败时改用 MSF 形式重试。 */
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

    /** speedKbps = 0 表示最大速度（1x = 176 kB/s） */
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
            // 面向不接受扇区类型指定（CD-DA）的驱动器：去掉类型指定重试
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

    // ---- 写入（CD-R / CD-RW） ----

    /** 盘的状态（READ DISC INFORMATION） */
    class DiscInfo(
        /** 0 = 空，1 = 可追加写入，2 = 已写入（已关闭） */
        val status: Int,
        /** 可擦除（CD-RW） */
        val erasable: Boolean,
        /** 可写的最后位置（导出区起始 LBA。未知时为 0） */
        val lastLeadOut: Long,
        /** 最后一个会话的状态（0=空，1=未完成，2=预留/损坏，3=完成） */
        val lastSessionState: Int = 0,
    )

    /**
     * READ DISC INFORMATION。msf = true 表示 CD（20～23 为 MSF），false 表示 DVD（20～23 为 LBA）。
     * 20～23 是“可写入的最后导出区起始位置”，即使是空盘也能得知盘的容量。
     */
    fun readDiscInfo(msf: Boolean = true): DiscInfo {
        val d = execute(ScsiCdb.readDiscInfo(msf), 34)
        if (d.size < 24) throw ScsiException(-1, 0, 0, S(R.string.disc_information_response_too_short))
        val status = d[2].toInt() and 0x03
        val lastSessionState = (d[2].toInt() shr 2) and 0x03
        val erasable = (d[2].toInt() and 0x10) != 0
        // 20～23：可写入的最后导出区位置。CD 为 MSF，DVD 为 LBA。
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

    /** READ TRACK INFORMATION（0x52）的响应。用于获取 DVD-R 的会话/下一个可写位置 */
    class TrackInfo(
        val track: Int,
        val session: Int,
        /** 0 = 2ch 音频，4 = 数据 等 */
        val trackMode: Int,
        /** byte5 bit5：轨道已损坏 */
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

    /** 在 DVD-R/-RW 上预留下一个轨道（RESERVE TRACK）。size 是 2048 字节的块数 */
    fun reserveTrack(sizeBlocks: Long) {
        execute(ScsiCdb.reserveTrack(sizeBlocks), 0, timeout = 60_000)
    }

    /** 禁止/允许取出介质（防止写入中的误拔出） */
    fun preventMediumRemoval(prevent: Boolean) {
        execute(ScsiCdb.preventMediumRemoval(prevent), 0)
    }

    /** READ DISC STRUCTURE（0xAD）。获取 DVD 的物理格式、book type 等 */
    fun readDiscStructure(format: Int, mediaType: Int = 0, layer: Int = 0, length: Int = 2052): ByteArray =
        execute(ScsiCdb.readDiscStructure(format, mediaType, layer, length), length)

    /** 用 GET CONFIGURATION（0x46）查询驱动器是否支持该 feature */
    fun hasFeature(code: Int): Boolean {
        val d = execute(cdb(0x46, 0x02, 0, code, 0, 0, 0, 0, 16, 0), 16)
        if (d.size < 12) return false
        val found = ((d[8].toInt() and 0xFF) shl 8) or (d[9].toInt() and 0xFF)
        return found == code
    }

    /** READ TOC format 1 的多会话信息 */
    class TocLastSession(
        val firstSession: Int,
        val lastSession: Int,
        /** 最后一个会话的第一个轨道号 */
        val firstTrack: Int,
        /** 最后一个会话的起始 LBA */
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

    /** 当前 profile（0x0002 CD-R、0x0011 DVD-R 等）的显示名称 */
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
        0x001C -> "reserved 0x001C"
        0x002B -> "DVD+R DL"
        else -> "profile 0x%04X".format(profile)
    }

    /**
     * 轻量查询托盘/介质事件。轮询模式；不支持 GESN 的驱动只尝试一次，
     * 之后返回 null，由调用方回退到手动刷新/操作前 probe。
     */
    fun pollMediaEvent(): MediaEventState? {
        if (gesnSupported == false) return null
        val d = try {
            execute(ScsiCdb.getEventStatusNotification(8), 8)
        } catch (e: ScsiException) {
            if (e.senseKey == 5 && (e.asc == 0x20 || e.asc == 0x24)) {
                gesnSupported = false
                logger?.invoke("GESN is not supported by this drive")
                return null
            }
            // 托盘打开/无盘时可能是 NOT READY；这本身也是状态变化。
            if (e.senseKey == 2) {
                return MediaEventState(0, present = false, doorOpen = true)
            }
            return null
        }
        gesnSupported = true
        if (d.size < 8) return null
        return MediaEventState(
            eventCode = d[4].toInt() and 0x0F,
            present = (d[5].toInt() and 0x02) != 0,
            doorOpen = (d[5].toInt() and 0x01) != 0,
        )
    }

    /** 设置写入条件（模式页 05h） */
    fun setWriteParameters(
        writeType: Int,
        testWrite: Boolean,
        multiSession: Boolean = false,
        /** 0 = 2352 字节 raw，8 = 2048 字节 Mode 1 */
        blockType: Int = 0,
        /** 0 = CD-ROM/CD-DA，0x10 = CD-I 等 */
        sessionFormat: Int = 0,
        /** 0 = 2ch 音频，4 = 数据 */
        trackMode: Int = 0,
        /** TAO 轨道间的静音（扇区） */
        taoGap: Int = 150,
        /** MMC 的当前 profile。用于正确组装 DVD 的页 05h */
        profile: Int = 0,
    ) {
        // DVD+RW / DVD+R 不使用 MODE SELECT（与 libburn 相同）。
        // 在这里发送页 05h 的话，部分驱动器会导致写入失败。
        if (profile == 0x1A || profile == 0x1B || profile == 0x1C || profile == 0x2B ||
            profile == 0x12 || profile == 0x41 || profile == 0x42 || profile == 0x43
        ) return
        val sense = execute(cdb(0x5A, 0x08, 0x05, 0, 0, 0, 0, 0, 0xFF, 0), 0xFF)
        if (sense.size < 8 + 16) throw ScsiException(-1, 0, 0, S(R.string.cannot_read_write_parameters))
        val bdl = ((sense[6].toInt() and 0xFF) shl 8) or (sense[7].toInt() and 0xFF)
        val p = 8 + bdl
        // 对于不返回页 05h（不支持写入）的驱动器，避免读取超出范围
        if (p + 2 > sense.size || (sense[p].toInt() and 0x3F) != 0x05) {
            throw ScsiException(-1, 0, 0, S(R.string.cannot_read_write_parameters))
        }
        val plen = (sense[p + 1].toInt() and 0xFF) + 2
        val page = sense.copyOfRange(p, minOf(sense.size, p + plen))
        if (page.size < 16) throw ScsiException(-1, 0, 0, S(R.string.cannot_read_write_parameters))
        page[0] = (page[0].toInt() and 0x3F).toByte() // 不回送 PS 位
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

    /**
     * 写入速度（kB/s，0 表示最大）。DVD/BD 用 SET STREAMING（libburn 行为），
     * 不支持时回退 SET CD SPEED；CD 直接用 SET CD SPEED。
     */
    fun setWriteSpeed(writeKbps: Int, endLba: Long = 2_294_920L) {
        val profile = runCatching { currentProfile() }.getOrDefault(0)
        val isDvdBd = profile in 0x10..0x2F || profile in 0x40..0x43
        if (isDvdBd) {
            val ok = runCatching {
                executeOut(ScsiCdb.setStreaming(writeKbps, endLba), ByteArray(0))
                true
            }.getOrElse { false }
            if (ok) return
        }
        val w = if (writeKbps <= 0) 0xFFFF else writeKbps.coerceAtMost(0xFFFF)
        execute(cdb(0xBB, 0, 0xFF, 0xFF, (w shr 8) and 0xFF, w and 0xFF, 0, 0, 0, 0, 0, 0), 0)
    }

    /** 发送 SAO 的 CUE sheet */
    fun sendCueSheet(cue: ByteArray) {
        executeOut(cdb(0x5D, 0, 0, 0, 0, 0, (cue.size shr 16) and 0xFF, (cue.size shr 8) and 0xFF, cue.size and 0xFF, 0), cue)
    }

    /** 下一个可写位置（TAO。查询尚未写入轨道的 READ TRACK INFORMATION） */
    fun nextWritableAddress(): Int {
        val d = execute(cdb(0x52, 0x01, 0, 0, 0, 0xFF, 0, 0, 36, 0), 36)
        if (d.size < 16) throw ScsiException(-1, 0, 0, S(R.string.track_information_response_too_short))
        val nwaValid = (d[7].toInt() and 0x01) != 0
        if (!nwaValid) throw ScsiException(-1, 0, 0, S(R.string.no_writable_address_found))
        return be32(d, 12).toInt()
    }

    /** 写入 count 个 2352 字节的扇区（lba 可以为负：SAO 开头的静音） */
    fun write10(lba: Int, data: ByteArray, off: Int, count: Int) {
        executeOut(ScsiCdb.write10(lba.toLong(), count), data, off, count * 2352)
    }

    /** 数据用的 WRITE(10)。blockSize 需与模式页 05h 的 Data Block Type 一致 */
    fun writeData10(lba: Long, blockSize: Int, data: ByteArray, off: Int, count: Int) {
        require(count in 0..0xFFFF) { "WRITE(10) count out of range: $count" }
        executeOut(ScsiCdb.write10(lba, count), data, off, count * blockSize)
    }

    /** 大传输量用的 WRITE(12)（48 位 LBA）。用于 DVD 的长写入 */
    fun writeData12(lba: Long, blockSize: Int, data: ByteArray, off: Int, count: Long) {
        require(count in 0..0xFFFF_FFFFL)
        require(count * blockSize <= Int.MAX_VALUE) { "WRITE(12) transfer too large: $count x $blockSize" }
        executeOut(ScsiCdb.write12(lba, count), data, off, (count * blockSize).toInt())
    }

    /** 把驱动器缓冲区中的内容写完到盘上 */
    fun synchronizeCache() {
        execute(cdb(0x35, 0x02, 0, 0, 0, 0, 0, 0, 0, 0), 0, timeout = 600_000)
    }

    /** TAO：关闭轨道（func=1）和会话（func=2） */
    fun closeTrackSession(func: Int, track: Int = 0, immed: Boolean = true) {
        execute(ScsiCdb.closeTrackSession(func, track, immed), 0, timeout = 600_000)
    }

    /**
     * DVD+RW 的 Basic Format（Format Type 26h）。
     * quick=true 时置 Quick Start 位，进行后台格式化。
     */
    fun formatDvdPlusRw(quick: Boolean = true) {
        executeOut(
            cdb(0x04, 0x11, 0, 0, 0, 0),
            dvdPlusRwFormatList(quick),
            timeout = if (quick) 60_000 else 45 * 60_000,
        )
    }

    /**
     * BD-RE 的 Quick Reformat（Format Type 30h，subtype 0）。
     * 发送与 libburn 相同的 12 字节 Format List。
     */
    fun formatBdRe(blocks: Long = 0x00B87400L) {
        executeOut(
            cdb(0x04, 0x11, 0, 0, 0, 0),
            ScsiFormat.bdRe(blocks),
            timeout = 45 * 60_000,
        )
    }

    /** DVD-RAM 的 Full Format（Format Type 00h）。 */
    fun formatDvdRam(blocks: Long) {
        executeOut(
            cdb(0x04, 0x11, 0, 0, 0, 0),
            ScsiFormat.dvdRam(blocks),
            timeout = 45 * 60_000,
        )
    }

    /** CD-RW / DVD-RW 的擦除（minimal = 只擦除目录的快速擦除） */
    fun blank(minimal: Boolean) {
        // 完全擦除在 4.7GB 上需要 15～30 分钟。若 10 分钟就中断，
        // 驱动器还在擦除中，而应用却按失败处理。
        val timeout = if (minimal) 10 * 60_000 else 45 * 60_000
        execute(ScsiCdb.blank(minimal), 0, timeout = timeout)
    }

    fun eject() {
        runCatching { execute(cdb(0x1E, 0, 0, 0, 0, 0), 0) }
        execute(cdb(0x1B, 0, 0, 0, 0x02, 0), 0)
    }
}

/**
 * 组装 Write Parameters Mode Page 05h 中与写入方式相关的字节。
 * DVD-R/RW sequential 若省略 LS_V / FP / 包大小，即使预留通过，
 * 也可能在第一个 WRITE 就失败，只留下一个空的未完成会话。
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
            // DVD-R / DVD-R sequential / DVD-RW sequential / DVD-R DL:
            // Incremental Streaming
            0x0B, 0x11, 0x14, 0x15 -> {
                if (writeType == 2) {
                    // DAO（Disc-at-Once）。面向无法使用 Feature 21h 的驱动器。
                    // 不附加 LS_V / FP / 包大小（与 libburn 相同）。
                    page[2] = (0x40 or (if (testWrite) 0x10 else 0) or 2).toByte()
                    page[3] = 5
                    page[4] = 8
                    page[5] = 0
                    page[8] = (sessionFormat and 0xFF).toByte()
                    page[13] = 0
                    page[14] = 0
                    page[15] = 0
                } else {
                    // 2: BUFE + LS_V + 测试写入 + 写入方式
                    page[2] = (0x40 or 0x20 or (if (testWrite) 0x10 else 0) or (writeType and 0x0F)).toByte()
                    // 3: 多会话 + FP（固定包） + 轨道模式 5
                    page[3] = ((if (multiSession) 0xC0 else 0) or 0x20 or 5).toByte()
                    page[4] = 8 // 2048 字节 Mode 1
                    page[5] = 16 // 链接长度
                    page[8] = (sessionFormat and 0xFF).toByte()
                    page[13] = 16 // 32 KiB 包
                    page[14] = 0
                    page[15] = 0
                }
            }
            // DVD-RW restricted overwrite：无 LS_V、固定包、轨道模式 5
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
                // CD: BUFE（缓冲区欠载保护）、测试写入、写入方式
                page[2] = (0x40 or (if (testWrite) 0x10 else 0) or (writeType and 0x0F)).toByte()
                // 3: 多会话、轨道模式（0 = 2ch 音频，4 = 数据）
                page[3] = ((if (multiSession) 0xC0 else 0) or (trackMode and 0x0F)).toByte()
                // 4: 数据块的格式（0 = 原始 2352 字节，8 = 2048 字节 Mode 1）
                page[4] = (blockType and 0xFF).toByte()
                page[8] = (sessionFormat and 0xFF).toByte()
                page[14] = ((taoGap shr 8) and 0xFF).toByte()
                page[15] = (taoGap and 0xFF).toByte()
            }
        }
    }
}
