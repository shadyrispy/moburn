package com.uyatame.moburn

import com.uyatame.ucrt.R
import com.uyatame.ucrt.S
import com.uyatame.ucrt.Strings

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.ContentValues
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.uyatame.ucrt.burn.DataBurner
import com.uyatame.ucrt.burn.DataDiscState
import com.uyatame.ucrt.burn.DataFilesystem
import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SparseDiscDevice
import com.uyatame.ucrt.burn.UsbSectorDevice
import com.uyatame.ucrt.iso.FileIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import com.uyatame.ucrt.iso.IsoReader
import com.uyatame.ucrt.iso.SessionMerger
import com.uyatame.ucrt.iso.walkFiles
import com.uyatame.ucrt.udf.UdfReader
import com.uyatame.ucrt.udf.UdfRevision
import com.uyatame.ucrt.udf.UdfTimestamp
import com.uyatame.ucrt.udf.UdfWriter
import com.uyatame.ucrt.hfs.HfsReader
import com.uyatame.ucrt.hfs.HfsClassicReader
import com.uyatame.ucrt.usb.ScsiException
import com.uyatame.ucrt.usb.UsbScsiDrive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

private fun pendingFlags(): Int =
    if (android.os.Build.VERSION.SDK_INT >= 31) {
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    } else PendingIntent.FLAG_UPDATE_CURRENT

@SuppressLint("StaticFieldLeak")
class DataViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context = app
    private val usb by lazy { ctx.getSystemService(Context.USB_SERVICE) as UsbManager }
    private var drive: UsbScsiDrive? = null
    private var opening = false
    private var job: Job? = null
    private var readJob: Job? = null
    private var driveLost = false
    private var scanLogged = false
    private val permAction = "com.uyatame.moburn.data.USB_PERMISSION"

    private companion object {
        /** 连接后重试读取失败的次数 */
        const val PROBE_RETRIES = 4
    }

    var discEvent by mutableIntStateOf(0)
        private set

    // ---- 数据光盘 ----
    var dataBurnRoot by mutableStateOf(IsoDir(""))
        private set
    var dataBurnCount by mutableIntStateOf(0)
        private set
    var dataBurnHasItems by mutableStateOf(false)
        private set
    var dataBurnBytes by mutableLongStateOf(0L)
        private set

    /** 目录树内容被修改的次数。children 是普通列表，用它触发 UI 重绘 */
    var dataBurnRevision by mutableIntStateOf(0)
        private set
    var dataBurnMessage by mutableStateOf("")
        private set
    var dataBurnBusy by mutableStateOf(false)
        private set
    var dataEraseBusy by mutableStateOf(false)
        private set
    var dataEraseProgress by mutableFloatStateOf(0f)
        private set
    var dataRepairBusy by mutableStateOf(false)
        private set
    var dataBurnScanning by mutableStateOf(false)
        private set
    var dataDiscState by mutableStateOf<DataDiscState?>(null)
        private set
    var dataDiscError by mutableStateOf("")
        private set
    var dataDiscProbing by mutableStateOf(false)
        private set
    private var lastMediaEvent: com.uyatame.ucrt.usb.MediaEventState? = null
    var ripOverall by mutableFloatStateOf(0f)
        private set

    class DataBurnResultInfo(
        val files: Int,
        val bytes: Long,
        val sessions: Int,
        val succeeded: Boolean,
        val message: String,
        val warnings: List<String> = emptyList(),
    )
    var dataBurnResult by mutableStateOf<DataBurnResultInfo?>(null)
        private set
    private var dataBurnWake: android.os.PowerManager.WakeLock? = null

    // ---- 盘片读取复制 ----
    class DiscEntry(val path: String, val name: String, val isDir: Boolean, val size: Long, val file: IsoFile?)
    var discEntries by mutableStateOf<List<DiscEntry>>(emptyList())
        private set
    var discReadLoading by mutableStateOf(false)
        private set
    var discReadError by mutableStateOf("")
        private set
    var discReadWarning by mutableStateOf("")
        private set
    var discCopyBusy by mutableStateOf(false)
        private set
    var discCopyProgress by mutableFloatStateOf(0f)
        private set
    var discCopyMessage by mutableStateOf("")
        private set
    private var copyJob: Job? = null

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val dev = androidx.core.content.IntentCompat.getParcelableExtra(i, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && dev != null) openDevice(dev)
            else dataDiscError = S(R.string.usb_access_was_denied)
        }
    }
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val dev = androidx.core.content.IntentCompat.getParcelableExtra(i, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            val d = drive ?: return
            if (dev != null && dev.deviceName != d.deviceName) return
            closeDrive()
        }
    }
    private val attachReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { scan() }
    }

    init {
        Strings.init(ctx)
        AppLog.init(ctx)
        ContextCompat.registerReceiver(ctx, permReceiver, IntentFilter(permAction), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(
            ctx, detachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            ctx, attachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scan()
    }

    fun scan() {
        if (drive != null || opening) {
            log("scan: skip drive=${drive != null} opening=$opening")
            refreshDataDiscState(); return
        }
        val devices = usb.deviceList.values.toList()
        log("scan: devices=${devices.size}")
        if (!scanLogged && devices.isNotEmpty()) {
            scanLogged = true
            devices.forEach { log(UsbScsiDrive.describe(it)) }
        }
        val dev = devices.firstOrNull { UsbScsiDrive.findInterface(it) != null }
        if (dev == null) {
            dataDiscState = null
            dataDiscError = if (devices.any { UsbScsiDrive.isUasOnly(it) }) {
                S(R.string.this_drive_only_supports_uas)
            } else S(R.string.no_drive_found)
            return
        }
        if (usb.hasPermission(dev)) {
            log("scan: permission ok, opening ${dev.deviceName}")
            openDevice(dev)
        } else {
            log("scan: no permission, requesting")
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent(permAction).setPackage(ctx.packageName), pendingFlags())
            dataDiscError = S(R.string.waiting_for_usb_permission)
            usb.requestPermission(dev, pi)
        }
    }

    private fun openDevice(dev: UsbDevice) {
        if (opening || drive?.deviceName == dev.deviceName) { refreshDataDiscState(); return }
        opening = true
        viewModelScope.launch {
            var opened: UsbScsiDrive? = null
            var committed = false
            try {
                val old = drive
                log("open: ${dev.deviceName}")
                opened = withContext(Dispatchers.IO) { UsbScsiDrive.open(usb, dev) }
                opened.logger = { log(it) }
                // 上次应用退出等原因可能让光驱停留在等待命令的状态。
                // 打开后立即发送 BOT 重置，无需插拔即可恢复。
                withContext(Dispatchers.IO) { opened.resetBot(200) }
                drive = opened
                committed = true
                driveLost = false
                log("open: ok")
                if (old != null && old !== opened) withContext(Dispatchers.IO) { old.close() }
                discEvent++
                dataDiscError = ""
                refreshDataDiscState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("open: failed ${e.message}")
                dataDiscError = S(R.string.data_disc_connect_failed, describeError(e))
            } finally {
                opening = false
                val failed = opened
                if (failed != null && !committed) withContext(Dispatchers.IO) { failed.close() }
            }
        }
    }

    private fun closeDrive() {
        driveLost = true
        job?.cancel()
        copyJob?.cancel()
        readJob?.cancel()
        val d = drive
        log("close: drive=${d != null}")
        drive = null
        dataDiscState = null
        dataDiscError = S(R.string.drive_was_disconnected)
        if (d != null) Thread({ d.close() }, "moburn-data-close").start()
    }

    fun refreshDataDiscState() {
        if (dataBurnBusy || dataEraseBusy || dataRepairBusy || dataDiscProbing) {
            log("refresh: skip busy=$dataBurnBusy erase=$dataEraseBusy repair=$dataRepairBusy probing=$dataDiscProbing")
            return
        }
        val d = drive
        if (d == null) {
            log("refresh: no drive")
            dataDiscState = null
            dataDiscError = S(R.string.data_disc_connect)
            return
        }
        log("refresh: probing")
        viewModelScope.launch {
            dataDiscProbing = true
            try {
                // 刚连接时第一条命令可能失败（等待光驱转动等）。
                // 不要失败一次就停留在「请连接」状态，稍等片刻再重试。
                dataDiscState = withContext(Dispatchers.IO) {
                    var last: Throwable? = null
                    for (attempt in 0..PROBE_RETRIES) {
                        try {
                            return@withContext DataBurner(d) { log(it) }.probe()
                        } catch (e: Throwable) {
                            last = e
                            if (attempt < PROBE_RETRIES) {
                                // 通信本身卡住时，先发送 BOT 重置再重试。
                                // 这样常常无需插拔即可恢复。
                                if (e is ScsiException && e.senseKey == -1) {
                                    log("disc: communication error, reset BOT")
                                    d.resetBot(2000)
                                }
                                log("disc: probe retry ${attempt + 1}: ${e.message}")
                                Thread.sleep(800)
                            }
                        }
                    }
                    throw last ?: IllegalStateException(S(R.string.data_disc_connect))
                }
                dataDiscError = ""
            } catch (e: Throwable) {
                log("disc: probe failed: ${e.message}")
                dataDiscState = null
                if (DataBurner.isNoMediaError(e)) {
                    dataDiscError = S(R.string.data_disc_insert_disc)
                } else {
                    // 技术细节只写日志，界面不显示 SCSI 错误码。
                    dataDiscError = S(R.string.data_disc_read_state_failed)
                }
            } finally {
                dataDiscProbing = false
            }
        }
    }

    /** GESN 轻量检查；只有托盘/介质状态变化时才重新 probe。 */
    fun pollDiscMediaChange() {
        if (dataBurnBusy || dataEraseBusy || dataRepairBusy || dataDiscProbing ||
            dataBurnScanning || discReadLoading || discCopyBusy
        ) {
            return
        }
        val d = drive ?: return
        val event = runCatching { d.pollMediaEvent() }.getOrNull() ?: return
        val previous = lastMediaEvent
        lastMediaEvent = event
        if (previous != null && previous != event) {
            log("disc: media event changed: $previous -> $event")
            refreshDataDiscState()
        }
    }

    private fun refreshDataBurn() {
        dataBurnCount = DataDiscFiles.countFiles(dataBurnRoot)
        dataBurnBytes = DataDiscFiles.totalBytes(dataBurnRoot)
        dataBurnHasItems = dataBurnRoot.children.isNotEmpty()
        dataBurnRevision++
    }

    fun addDataFiles(uris: List<Uri>) {
        if (uris.isEmpty() || dataBurnScanning) return
        dataBurnMessage = ""
        viewModelScope.launch {
            dataBurnScanning = true
            try {
                val merged = withContext(Dispatchers.IO) {
                    val tmp = IsoDir("")
                    DataDiscFiles.addFiles(ctx, uris, tmp)
                    DataDiscFiles.mergeUnique(dataBurnRoot, tmp)
                }
                dataBurnCount += merged.files
                dataBurnBytes += merged.bytes
                dataBurnHasItems = dataBurnRoot.children.isNotEmpty()
                dataBurnRevision++
                if (merged.files < uris.size) {
                    dataBurnMessage = S(R.string.data_disc_files_skipped, uris.size - merged.files)
                }
            } catch (e: Throwable) {
                val msg = S(R.string.data_disc_read_failed, describeError(e))
                dataBurnMessage = msg
            } finally {
                dataBurnScanning = false
            }
        }
    }

    fun addDataFolder(uri: Uri) {
        if (dataBurnScanning) return
        dataBurnMessage = ""
        viewModelScope.launch {
            dataBurnScanning = true
            try {
                val (merged, scanned) = withContext(Dispatchers.IO) {
                    val tmp = IsoDir("")
                    DataDiscFiles.addFolder(ctx, uri, tmp)
                    val n = DataDiscFiles.countFiles(tmp)
                    DataDiscFiles.mergeUnique(dataBurnRoot, tmp) to n
                }
                dataBurnCount += merged.files
                dataBurnBytes += merged.bytes
                dataBurnHasItems = dataBurnRoot.children.isNotEmpty()
                dataBurnRevision++
                if (merged.files < scanned) {
                    dataBurnMessage = S(R.string.data_disc_files_skipped, scanned - merged.files)
                }
            } catch (e: Throwable) {
                dataBurnMessage = S(R.string.data_disc_read_failed, describeError(e))
            } finally {
                dataBurnScanning = false
            }
        }
    }

    fun removeDataItem(name: String) {
        if (dataBurnScanning || dataBurnBusy || dataEraseBusy || dataRepairBusy) {
            dataBurnMessage = S(R.string.data_disc_busy)
            return
        }
        val child = dataBurnRoot.find(name) ?: return
        dataBurnRoot.children.remove(child)
        refreshDataBurn()
    }

    fun clearDataBurn() {
        if (dataBurnScanning || dataBurnBusy || dataEraseBusy || dataRepairBusy) {
            dataBurnMessage = S(R.string.data_disc_busy)
            return
        }
        dataBurnRoot = IsoDir("")
        dataBurnMessage = ""
        dataBurnResult = null
        refreshDataBurn()
    }

    fun dismissDataBurnResult() {
        dataBurnResult = null
        dataBurnMessage = ""
    }

    /** 供 adb 实机测试用。没有光驱也能确认队列 UI */
    fun debugQueueFiles(count: Int) {
        if (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val root = IsoDir("")
        for (i in 1..count.coerceIn(1, 30)) {
            val f = java.io.File(ctx.cacheDir, "moburn_queue_$i.txt")
            if (!f.exists()) f.writeText("MOBURN test file $i\n")
            root.add(IsoFile(f.name, f.lastModified() / 1000, f.length(), FileIsoSource(f)))
        }
        dataBurnRoot = root
        refreshDataBurn()
    }

    /** 供 adb 实机测试用。确认错误提示的叠加方式 */
    fun debugMessage(text: String) {
        if (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        dataBurnResult = null
        dataBurnMessage = text
    }

    /**
     * 供 adb 实机测试用。仅在调试构建下生效。
     * 例: adb shell am start -n com.esc.moburn/com.uyatame.moburn.DataMainActivity \
     *       -a com.uyatame.moburn.DEBUG_BURN --ez test false
     */
    fun debugQueueAndBurn(testWrite: Boolean = false) {
        if (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        viewModelScope.launch {
            // 启动后 USB 的打开和 probe 可能尚未完成
            var waited = 0
            while (drive == null && waited < 30_000) {
                delay(500)
                waited += 500
            }
            if (drive == null) {
                dataBurnMessage = S(R.string.data_disc_connect)
                return@launch
            }
            val f = java.io.File(ctx.cacheDir, "moburn_debug_${System.currentTimeMillis()}.txt")
            withContext(Dispatchers.IO) {
                f.outputStream().buffered().use { out ->
                    val buf = ByteArray(8192) { ('A'.code + (it % 26)).toByte() }
                    var written = 0L
                    while (written < 2L * 1024 * 1024) {
                        out.write(buf)
                        written += buf.size
                    }
                }
            }
            val root = IsoDir("")
            root.add(IsoFile(f.name, f.lastModified() / 1000, f.length(), FileIsoSource(f)))
            dataBurnRoot = root
            refreshDataBurn()
            startDataBurn(finalize = false, testWrite = testWrite, verify = true)
        }
    }

    /** 供 adb 实机测试用: 把现成的 UDF/ISO 镜像原样写入 */
    fun debugBurnRawImage(path: String) {
        if (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        if (path.isBlank()) {
            dataBurnMessage = "raw image path is empty"
            return
        }
        if (dataBurnBusy || dataEraseBusy || dataRepairBusy || dataDiscProbing) {
            dataBurnMessage = "raw image: another operation is running"
            return
        }
        job = viewModelScope.launch {
            // 启动后 USB 的打开和 probe 可能尚未完成
            var waited = 0
            while (drive == null && waited < 30_000) {
                delay(500)
                waited += 500
            }
            val d = drive ?: run {
                dataBurnMessage = S(R.string.data_disc_connect)
                return@launch
            }
            val f = java.io.File(path)
            if (!f.isFile) {
                val msg = "raw image not found: $path"
                log(msg)
                dataBurnMessage = msg
                return@launch
            }
            dataBurnBusy = true
            dataBurnMessage = "raw image: start"
            var wake: android.os.PowerManager.WakeLock? = null
            try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                wake = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "moburn-data:raw",
                ).apply {
                    setReferenceCounted(false)
                    acquire(60 * 60_000L)
                }
                runCatching { DataBurnService.start(ctx, "raw image") }
                    .onFailure { log("raw image: foreground service unavailable: ${it.message}") }
                val result = withContext(Dispatchers.IO) {
                    DataBurner(d) { log(it) }.burnRawImage(
                        f,
                        finalize = true,
                        verify = true,
                        onProgress = { p ->
                            runCatching {
                                DataBurnService.update(
                                    ctx,
                                    "raw image ${(p * 100).toInt()}%",
                                    (p * 100).toInt(),
                                )
                            }
                        },
                        check = { if (!isActive) throw CancellationException("cancelled") },
                    )
                }
                val text = "raw burn: status=${result.state.status} version=${result.udfVersion} " +
                    "top=${result.topLevel} verify=${result.verifyError ?: "ok"}"
                log(text)
                dataBurnMessage = text
                dataBurnResult = null
            } catch (e: Throwable) {
                val msg = "raw burn failed: ${e.message ?: e.javaClass.simpleName}"
                log(msg)
                dataBurnMessage = msg
            } finally {
                dataBurnBusy = false
                runCatching { wake?.release() }
                runCatching { DataBurnService.stop(ctx) }
                refreshDataDiscState()
            }
        }
    }

    /** 供 adb 实机测试用: 关闭空轨道并结束会话 */
    fun debugCloseEmptyTrack() {
        if (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        if (dataBurnBusy || dataEraseBusy || dataRepairBusy || dataDiscProbing) {
            dataBurnMessage = "debug close: another operation is running"
            return
        }
        viewModelScope.launch {
            val d = drive ?: run {
                dataBurnMessage = S(R.string.data_disc_connect)
                return@launch
            }
            dataRepairBusy = true
            dataBurnMessage = "debug close: start"
            try {
                runCatching { DataBurnService.start(ctx, "debug close") }
                    .onFailure { log("debug close: foreground service unavailable: ${it.message}") }
                val state = withContext(Dispatchers.IO) {
                    DataBurner(d) { log(it) }.debugCloseEmptyTrackAndSession(
                        check = { if (!isActive) throw CancellationException("cancelled") },
                    )
                }
                val text = "debug close: status=${state.status} fs=${state.filesystem} " +
                    "lastSession=${state.lastSessionState}"
                log(text)
                dataBurnMessage = text
            } catch (e: Throwable) {
                val msg = "debug close failed: ${e.message ?: e.javaClass.simpleName}"
                log(msg)
                dataBurnMessage = msg
            } finally {
                dataRepairBusy = false
                runCatching { DataBurnService.stop(ctx) }
                refreshDataDiscState()
            }
        }
    }

    fun startDataBurn(
        finalize: Boolean,
        testWrite: Boolean,
        verify: Boolean,
    ) {
        if (dataBurnBusy || dataBurnScanning || dataEraseBusy || dataRepairBusy ||
            dataDiscProbing || discCopyBusy || discReadLoading
        ) {
            dataBurnMessage = S(R.string.data_disc_busy)
            return
        }
        val d = drive ?: run {
            dataBurnMessage = S(R.string.data_disc_connect)
            return
        }
        if (dataBurnCount == 0) return
        val maxFileSize = dataBurnRoot.walkFiles().maxOfOrNull { it.size } ?: 0L
        val filesystem = DataWritePolicy.choose(dataDiscState, maxFileSize)
        if (testWrite && filesystem != DataFilesystem.ISO9660) {
            dataBurnMessage = S(R.string.data_disc_udf_test_write_not_supported)
            return
        }
        if (maxFileSize > DataWritePolicy.fileLimit(filesystem)) {
            dataBurnMessage = S(R.string.data_disc_file_too_large)
            return
        }
        dataBurnMessage = ""
        dataBurnResult = null
        dataBurnBusy = true
        ripOverall = 0f
        val root = dataBurnRoot
        val doneFiles = dataBurnCount
        val doneBytes = dataBurnBytes
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            dataBurnWake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "moburn-data:burn").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        }
        DataBurnService.start(ctx, S(R.string.data_disc_writing))
        job = viewModelScope.launch {
            var success = false
            var udfImage: java.io.File? = null
            try {
                if (filesystem == DataFilesystem.ISO9660) {
                    val result = withContext(Dispatchers.IO) {
                        DataBurner(d) { log(it) }.burn(
                            root,
                            com.uyatame.ucrt.burn.DataBurnOptions(finalize, testWrite, verify),
                            onProgress = { p ->
                                ripOverall = p
                                DataBurnService.update(ctx, S(R.string.data_disc_writing), (p * 100).toInt())
                            },
                            check = { if (!isActive) throw CancellationException("cancelled") },
                        )
                    }
                    val msg = S(if (testWrite) R.string.data_disc_test_done else R.string.data_disc_done)
                    dataBurnMessage = msg
                    val sessions = when {
                        testWrite -> result.state.sessions
                        result.state.overwrite -> 1
                        result.state.appendable -> result.state.sessions + 1
                        else -> 1
                    }
                    dataBurnResult = DataBurnResultInfo(doneFiles, doneBytes, sessions, true, msg, result.warnings)
                    success = true
                } else {
                    val st = dataDiscState ?: withContext(Dispatchers.IO) {
                        DataBurner(d) { log(it) }.probe()
                    }
                    val file = withContext(Dispatchers.IO) {
                        writeUdfImage(filesystem, root, doneBytes, st.capacitySectors)
                    }
                    udfImage = file
                    withContext(Dispatchers.IO) {
                        DataBurner(d) { log(it) }.burnRawImage(
                            file,
                            finalize = true,
                            verify = verify,
                            onProgress = { p ->
                                ripOverall = p
                                DataBurnService.update(ctx, S(R.string.data_disc_writing), (p * 100).toInt())
                            },
                            check = { if (!isActive) throw CancellationException("cancelled") },
                        )
                    }
                    val msg = S(R.string.data_disc_done)
                    dataBurnMessage = msg
                    dataBurnResult = DataBurnResultInfo(doneFiles, doneBytes, 1, true, msg)
                    success = true
                }
            } catch (e: CancellationException) {
                val msg = S(if (driveLost) R.string.data_disc_drive_lost else R.string.data_disc_stopped)
                dataBurnMessage = msg
                dataBurnResult = DataBurnResultInfo(doneFiles, doneBytes, 0, false, msg)
                throw e
            } catch (e: Throwable) {
                log("data burn failed: ${e.message}")
                val msg = if (e is ScsiException && e.senseKey == 5 && e.asc == 0x64) {
                    S(R.string.data_disc_need_full_erase)
                } else {
                    S(R.string.data_disc_failed, describeError(e))
                }
                dataBurnMessage = msg
                dataBurnResult = DataBurnResultInfo(doneFiles, doneBytes, 0, false, msg)
            } finally {
                runCatching { udfImage?.delete() }
                dataBurnWake?.release()
                dataBurnWake = null
                dataBurnBusy = false
                if (success && !testWrite) {
                    dataBurnRoot = IsoDir("")
                    refreshDataBurn()
                }
                DataBurnService.stop(ctx)
                refreshDataDiscState()
            }
        }
    }

    private fun writeUdfImage(
        filesystem: DataFilesystem,
        root: IsoDir,
        bytes: Long,
        maxCapacity: Long,
    ): java.io.File {
        val file = java.io.File(ctx.cacheDir, "moburn_udf_${System.currentTimeMillis()}.iso")
        var capacity = maxOf(4096L, (bytes + 8L * 1024 * 1024 + 2047) / 2048)
        if (maxCapacity > 0) capacity = minOf(capacity, maxCapacity)
        val timestamp = UdfTimestamp.fromEpochSeconds(System.currentTimeMillis() / 1000L)
        while (true) {
            runCatching { file.delete() }
            try {
                SparseDiscDevice(file, blockSize = 2048, capacitySectors = capacity).use { dev ->
                    when (filesystem) {
                        DataFilesystem.UDF_1_02 -> UdfWriter.write(dev, "MOBURN_DATA", timestamp, root, UdfRevision.UDF_1_02)
                        DataFilesystem.UDF_2_01 -> UdfWriter.write(dev, "MOBURN_DATA", timestamp, root, UdfRevision.UDF_2_01)
                        DataFilesystem.UDF_BRIDGE -> UdfWriter.writeBridge(dev, "MOBURN_DATA", timestamp, root)
                        DataFilesystem.UDF_2_50 -> UdfWriter.writeMetadata(dev, "MOBURN_DATA", timestamp, root, UdfRevision.UDF_2_50)
                        DataFilesystem.UDF_2_60 -> UdfWriter.writeMetadata(dev, "MOBURN_DATA", timestamp, root, UdfRevision.UDF_2_60)
                        DataFilesystem.UDF_VAT -> UdfWriter.writeVat(dev, "MOBURN_DATA", timestamp, root, UdfRevision.UDF_2_01)
                        DataFilesystem.ISO9660 -> throw IOException("ISO9660 is not supported for UDF image generation")
                    }
                }
                return file
            } catch (e: IOException) {
                if (capacity >= maxCapacity || maxCapacity <= 0) throw e
                capacity = minOf(maxCapacity, capacity * 2)
            }
        }
    }

    fun cancelDataBurn() { if (dataBurnBusy) job?.cancel() }

    /** 修复写入中途未能关闭的会话 */
    fun repairDisc() {
        if (dataBurnBusy || dataEraseBusy || dataRepairBusy || dataDiscProbing || discCopyBusy || discReadLoading) {
            dataBurnMessage = S(R.string.data_disc_repair_busy)
            return
        }
        val d = drive ?: run {
            dataBurnMessage = S(R.string.data_disc_connect)
            return
        }
        dataBurnMessage = ""
        dataBurnResult = null
        dataRepairBusy = true
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            dataBurnWake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "moburn-data:repair").apply {
                setReferenceCounted(false)
                acquire(20 * 60_000L)
            }
        }
        DataBurnService.start(ctx, S(R.string.data_disc_repairing))
        job = viewModelScope.launch {
            try {
                val after = withContext(Dispatchers.IO) {
                    DataBurner(d) { log(it) }.repairIncompleteSession(
                        check = { if (!isActive) throw CancellationException("cancelled") },
                    )
                }
                dataBurnMessage = if (after.status == 1) {
                    S(R.string.data_disc_repair_done_appendable)
                } else {
                    S(R.string.data_disc_repair_done_finalized)
                }
            } catch (e: CancellationException) {
                dataBurnMessage = S(if (driveLost) R.string.data_disc_drive_lost else R.string.data_disc_stopped)
                throw e
            } catch (e: Throwable) {
                dataBurnMessage = if (driveLost) S(R.string.data_disc_drive_lost)
                else S(R.string.data_disc_repair_failed, describeError(e))
            } finally {
                dataBurnWake?.release()
                dataBurnWake = null
                dataRepairBusy = false
                DataBurnService.stop(ctx)
                refreshDataDiscState()
            }
        }
    }

    /** 弹出光驱托盘。读取/复制过程中不执行 */
    fun ejectDisc() {
        if (dataBurnBusy || dataEraseBusy || dataRepairBusy || dataDiscProbing || discCopyBusy || discReadLoading) {
            dataBurnMessage = S(R.string.data_disc_eject_busy)
            return
        }
        val d = drive ?: run {
            dataDiscError = S(R.string.data_disc_connect)
            return
        }
        dataBurnMessage = ""
        dataBurnResult = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { d.eject() }
                dataDiscState = null
                dataDiscError = S(R.string.data_disc_ejected)
                dataBurnMessage = S(R.string.data_disc_ejected)
            } catch (e: Throwable) {
                dataBurnMessage = S(R.string.data_disc_eject_failed, describeError(e))
            }
        }
    }

    /** 擦除 RW 盘片。quick = 只擦除目录信息的快速擦除 */
    fun eraseDisc(quick: Boolean) {
        if (dataBurnBusy || dataEraseBusy || dataRepairBusy || dataDiscProbing || dataBurnScanning) return
        val d = drive ?: run {
            dataBurnMessage = S(R.string.data_disc_connect)
            return
        }
        dataBurnMessage = ""
        dataBurnResult = null
        dataEraseBusy = true
        dataEraseProgress = 0f
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            dataBurnWake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "moburn-data:erase").apply {
                setReferenceCounted(false)
                acquire(if (quick) 15 * 60_000L else 2 * 60 * 60_000L)
            }
        }
        DataBurnService.start(ctx, S(R.string.data_disc_erasing))
        job = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    DataBurner(d) { log(it) }.erase(
                        quick,
                        onProgress = { p ->
                            dataEraseProgress = p
                            DataBurnService.update(ctx, S(R.string.data_disc_erasing), -1)
                        },
                        check = { if (!isActive) throw CancellationException("cancelled") },
                    )
                }
                dataBurnMessage = S(R.string.data_disc_erased)
            } catch (e: CancellationException) {
                dataBurnMessage = S(if (driveLost) R.string.data_disc_drive_lost else R.string.data_disc_stopped)
                throw e
            } catch (e: Throwable) {
                dataBurnMessage = if (driveLost) S(R.string.data_disc_drive_lost)
                else S(R.string.data_disc_erase_failed, describeError(e))
            } finally {
                dataBurnWake?.release()
                dataBurnWake = null
                dataEraseBusy = false
                DataBurnService.stop(ctx)
                refreshDataDiscState()
            }
        }
    }

    // ---- 读取 ----
    fun loadDiscTree() {
        if (discReadLoading || discCopyBusy || dataBurnBusy || dataEraseBusy ||
            dataRepairBusy || dataBurnScanning || dataDiscProbing
        ) {
            discReadError = S(R.string.data_disc_busy)
            return
        }
        val d = drive ?: run { discReadError = S(R.string.data_disc_connect); return }
        discReadLoading = true
        discReadError = ""
        discReadWarning = ""
        discEntries = emptyList()
        readJob = viewModelScope.launch {
            try {
                val st = withContext(Dispatchers.IO) { DataBurner(d) { log(it) }.probe() }
                if (!st.readable) throw IOException(S(R.string.data_read_empty))
                if (st.filesystem.isEmpty()) {
                    val audio = st.profile in setOf(0x0008, 0x0009, 0x000A)
                    throw IOException(S(if (audio) R.string.data_disc_audio_cd else R.string.data_disc_unsupported_fs))
                }
                val (tree, warnings) = withContext(Dispatchers.IO) {
                    val warnings = ArrayList<String>()
                    val device = UsbSectorDevice(d, st.capacitySectors)
                    val t = when {
                        st.hfsOnly -> if (st.filesystem == "HFS") {
                            HfsClassicReader.read(device, st.capacitySectors)
                        } else {
                            HfsReader.read(device, st.capacitySectors)
                        }
                        st.udfOnly -> UdfReader.read(
                            device, st.lastRecorded, st.capacitySectors, { log(it) }, warnings,
                        )
                        else -> {
                            // Kylin burner 在大于 2GB 时用 genisoimage -udf 生成
                            // ISO+UDF bridge。优先读 UDF 视图，避免 ISO 侧被
                            // -allow-limited-size 截断；失败再回退 ISO。
                            if (st.hasUdf) {
                                try {
                                    UdfReader.read(
                                        device, st.lastRecorded, st.capacitySectors, { log(it) }, warnings,
                                    )
                                } catch (e: Throwable) {
                                    log("disc: UDF bridge read failed, fallback to ISO: ${e.message}")
                                    IsoReader.read(device, st.oldSessionStart)
                                }
                            } else {
                                IsoReader.read(device, st.oldSessionStart)
                            }
                        }
                    }
                    t to warnings
                }
                val out = ArrayList<DiscEntry>()
                flatten(tree, "", out)
                discEntries = out
                val unsupported = tree.walkFiles().count { it.readError != null }
                discReadWarning = when {
                    warnings.isNotEmpty() -> S(R.string.data_read_partial, warnings.size)
                    unsupported > 0 -> S(R.string.data_read_unsupported_files, unsupported)
                    else -> ""
                }
                if (out.isEmpty()) discReadError = S(R.string.data_read_empty)
            } catch (e: Throwable) {
                discReadError = if (driveLost) S(R.string.data_disc_drive_lost)
                else S(R.string.data_read_failed, describeError(e))
            } finally {
                discReadLoading = false
                readJob = null
            }
        }
    }

    fun copyDiscAll(dest: Uri) = copyDiscEntries(discEntries, dest)

    /** 只把选中的文件复制到指定文件夹 */
    fun copyDiscSelected(paths: Set<String>, dest: Uri) {
        copyDiscEntries(discEntries.filter { !it.isDir && it.path in paths }, dest)
    }

    /** 只把选中的文件复制到 Download/MOBURN（不经 SAF 的文件夹选择） */
    fun copyDiscSelectedToDownloads(paths: Set<String>) {
        copyDiscEntries(discEntries.filter { !it.isDir && it.path in paths }, null)
    }

    private fun copyDiscEntries(entries: List<DiscEntry>, dest: Uri?) {
        if (discCopyBusy || entries.isEmpty() || dataBurnBusy || dataEraseBusy ||
            dataRepairBusy || dataBurnScanning || dataDiscProbing || discReadLoading
        ) {
            if (entries.isNotEmpty()) discCopyMessage = S(R.string.data_disc_busy)
            return
        }
        val d = drive ?: run { discCopyMessage = S(R.string.data_disc_connect); return }
        discCopyBusy = true
        discCopyProgress = 0f
        discCopyMessage = S(R.string.data_read_copying)
        copyJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val st = DataBurner(d) { log(it) }.probe()
                    if (!st.readable) throw IOException(S(R.string.data_read_empty))
                    val reader = DataReader(UsbSectorDevice(d, st.capacitySectors))
                    val total = entries.sumOf { it.size }.coerceAtLeast(1)
                    var done = 0L
                    val onFileProgress: (Long, Float) -> Unit = { size, p ->
                        discCopyProgress = ((done + (size * p).toLong()).toFloat() / total).coerceIn(0f, 1f)
                    }
                    if (dest == null) {
                        if (android.os.Build.VERSION.SDK_INT < 29) {
                            throw IOException(S(R.string.data_read_need_folder))
                        }
                        copyToDownloads(entries, reader, {
                            if (!isActive) throw CancellationException("cancelled")
                        }, onFileProgress) { size -> done += size }
                    } else {
                        val root = DocumentFile.fromTreeUri(ctx, dest)
                            ?: throw IOException(S(R.string.data_read_failed, "folder"))
                        val dirs = HashMap<String, DocumentFile>()
                        dirs[""] = root
                        val dirsOnly = entries.filter { it.isDir }.sortedBy { it.path.count { c -> c == '/' } }
                        for (e in dirsOnly) {
                            val parentPath = e.path.substringBeforeLast('/', "")
                            val parent = dirs.getOrPut(parentPath) { root }
                            dirs[e.path] = findOrCreateDir(parent, e.name)
                        }
                        for (e in entries.filter { !it.isDir }) {
                            if (!isActive) throw CancellationException("cancelled")
                            val f = e.file ?: continue
                            val parentPath = e.path.substringBeforeLast('/', "")
                            val parent = dirs.getOrPut(parentPath) { root }
                            val name = uniqueFileName(parent, e.name)
                            val doc = parent.createFile("application/octet-stream", name)
                                ?: throw IOException(S(R.string.data_read_failed, e.name))
                            ctx.contentResolver.openOutputStream(doc.uri, "w")?.use { out ->
                                reader.copy(f, out,
                                    check = { if (!isActive) throw CancellationException("cancelled") },
                                    onProgress = { p -> onFileProgress(f.size, p) },
                                )
                            } ?: throw IOException(S(R.string.data_read_failed, e.name))
                            done += f.size
                            discCopyProgress = (done.toFloat() / total).coerceIn(0f, 1f)
                        }
                    }
                }
                discCopyMessage = S(R.string.data_read_done, entries.count { !it.isDir })
                discCopyProgress = 1f
            } catch (e: CancellationException) {
                discCopyMessage = S(if (driveLost) R.string.data_disc_drive_lost else R.string.data_disc_stopped)
                throw e
            } catch (e: Throwable) {
                discCopyMessage = if (driveLost) S(R.string.data_disc_drive_lost)
                else S(R.string.data_read_failed, describeError(e))
            } finally {
                discCopyBusy = false
            }
        }
    }

    fun cancelDiscCopy() { if (discCopyBusy) copyJob?.cancel() }

    /**
     * 直接复制到 Download/MOBURN（Android 10 及以上）。
     * 不弹出 SAF 的文件夹选择，因此也无需新建文件夹。
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun copyToDownloads(
        entries: List<DiscEntry>,
        reader: DataReader,
        check: () -> Unit,
        onFileProgress: (Long, Float) -> Unit,
        onFileDone: (Long) -> Unit,
    ) {
        val resolver = ctx.contentResolver
        for (e in entries) {
            check()
            val f = e.file ?: continue
            val relDir = buildString {
                append(Environment.DIRECTORY_DOWNLOADS)
                append("/MOBURN")
                val dir = e.path.substringBeforeLast('/', "")
                if (dir.isNotEmpty()) {
                    append('/')
                    append(dir)
                }
            }
            val name = uniqueMediaName(resolver, relDir, e.name)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException(S(R.string.data_read_failed, name))
            try {
                resolver.openOutputStream(uri, "w")?.use { out ->
                    reader.copy(f, out, check = check, onProgress = { p -> onFileProgress(f.size, p) })
                } ?: throw IOException(S(R.string.data_read_failed, name))
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                onFileDone(f.size)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }
    }

    /** Download/MOBURN 中存在同名文件时追加 (2) 等后缀 */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun uniqueMediaName(resolver: ContentResolver, relDir: String, name: String): String {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val withSlash = if (relDir.endsWith("/")) relDir else "$relDir/"
        val withoutSlash = withSlash.trimEnd('/')
        fun exists(candidate: String): Boolean {
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?) AND " +
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
            resolver.query(collection, projection, selection, arrayOf(withSlash, withoutSlash, candidate), null)
                ?.use { return it.moveToFirst() }
            return false
        }
        if (!exists(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (exists("$base ($n)$ext")) n++
        return "$base ($n)$ext"
    }

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private fun flatten(dir: IsoDir, prefix: String, out: MutableList<DiscEntry>) {
        for (child in dir.sortedChildren()) {
            val path = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            when (child) {
                is IsoDir -> {
                    out.add(DiscEntry(path, child.name, true, 0, null))
                    flatten(child, path, out)
                }
                is IsoFile -> out.add(DiscEntry(path, child.name, false, child.size, child))
            }
        }
    }

    private fun findOrCreateDir(parent: DocumentFile, name: String): DocumentFile {
        val existing = parent.findFile(name)
        if (existing != null && existing.isDirectory) return existing
        val unique = uniqueDirName(parent, name)
        return parent.createDirectory(unique) ?: throw IOException(S(R.string.data_read_failed, name))
    }

    private fun uniqueDirName(parent: DocumentFile, name: String): String {
        if (parent.findFile(name) == null) return name
        var n = 2
        while (parent.findFile("$name ($n)") != null) n++
        return "$name ($n)"
    }

    private fun uniqueFileName(parent: DocumentFile, name: String): String {
        if (parent.findFile(name) == null) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (parent.findFile("$base ($n)$ext") != null) n++
        return "$base ($n)$ext"
    }

    /** 界面统一展示：SCSI 用「错误码 + 可读描述」，其他异常用自带消息。 */
    private fun describeError(e: Throwable): String = when (e) {
        is com.uyatame.ucrt.usb.ScsiException -> "${e.code}: ${e.description}"
        else -> e.message ?: ""
    }

    private fun log(msg: String) { AppLog.d(ctx, msg) }

    override fun onCleared() {
        job?.cancel()
        copyJob?.cancel()
        dataBurnWake?.release()
        dataBurnWake = null
        DataBurnService.stop(ctx)
        runCatching { ctx.unregisterReceiver(permReceiver) }
        runCatching { ctx.unregisterReceiver(detachReceiver) }
        runCatching { ctx.unregisterReceiver(attachReceiver) }
        val d = drive
        drive = null
        if (d != null) Thread({ d.close() }, "moburn-data-close").start()
        super.onCleared()
    }
}
