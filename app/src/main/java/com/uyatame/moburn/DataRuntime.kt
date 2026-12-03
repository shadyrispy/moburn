package com.uyatame.moburn

import com.uyatame.ucrt.R
import com.uyatame.ucrt.S
import com.uyatame.ucrt.Strings

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

class DataApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Strings.init(this)
    }
}

class DataMainActivity : ComponentActivity() {
    private val vm: DataViewModel by viewModels()
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            DataTheme(dark) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
                        DataScreen(vm)
                    }
                }
            }
        }
        handleDebugIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // 回到前台时刷新盘片状态；不做定时轮询。
        vm.refreshDataDiscState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDebugIntent(intent)
    }

    /** 供 adb 实机测试用。非调试构建下不做任何事 */
    private fun handleDebugIntent(i: Intent?) {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        when (i?.action) {
            ACTION_DEBUG_BURN -> vm.debugQueueAndBurn(testWrite = i.getBooleanExtra("test", false))
            ACTION_DEBUG_RAW_BURN -> vm.debugBurnRawImage(i.getStringExtra("path") ?: "")
            ACTION_DEBUG_CLOSE -> vm.debugCloseEmptyTrack()
            ACTION_DEBUG_ERASE -> vm.eraseDisc(quick = !i.getBooleanExtra("full", false))
            ACTION_DEBUG_REPAIR -> vm.repairDisc()
            ACTION_DEBUG_QUEUE -> vm.debugQueueFiles(i.getIntExtra("count", 6))
            ACTION_DEBUG_MESSAGE -> vm.debugMessage(i.getStringExtra("text") ?: "覆盖式错误提示测试")
        }
    }

    companion object {
        const val ACTION_DEBUG_BURN = "com.uyatame.moburn.DEBUG_BURN"
        const val ACTION_DEBUG_RAW_BURN = "com.uyatame.moburn.DEBUG_RAW_BURN"
        const val ACTION_DEBUG_CLOSE = "com.uyatame.moburn.DEBUG_CLOSE"
        const val ACTION_DEBUG_ERASE = "com.uyatame.moburn.DEBUG_ERASE"
        const val ACTION_DEBUG_REPAIR = "com.uyatame.moburn.DEBUG_REPAIR"
        const val ACTION_DEBUG_QUEUE = "com.uyatame.moburn.DEBUG_QUEUE"
        const val ACTION_DEBUG_MESSAGE = "com.uyatame.moburn.DEBUG_MESSAGE"
    }
}

/** 与既有 UI 相同的留白思路。本应用已在外层预留 systemBars，因此为 0。 */
fun barInset(): Dp = 0.dp

/** 仅在写入时启动的前台服务（应用退到后台也不容易被杀掉） */
class DataBurnService : Service() {
    companion object {
        private const val ID = 41
        private const val CH = "data-burn"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PCT = "pct"

        fun start(ctx: Context, text: String) = send(ctx, text, 0)

        // 每次进度都调用 startForegroundService 的话，服务会被逐个包重新
        // 启动一遍。这里直接更新已启动的通知。
        fun update(ctx: Context, text: String, pct: Int) {
            // Android 13+ 用户可能拒绝通知权限；此时进度更新失败不应影响刻录。
            if (
                Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            runCatching { NotificationManagerCompat.from(ctx).notify(ID, buildNotification(ctx, text, pct)) }
        }

        @android.annotation.SuppressLint("ImplicitSamInstance")
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, DataBurnService::class.java))

        private fun send(ctx: Context, text: String, pct: Int) {
            val i = Intent(ctx, DataBurnService::class.java).putExtra(EXTRA_TEXT, text).putExtra(EXTRA_PCT, pct)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        private fun buildNotification(ctx: Context, text: String, pct: Int): Notification {
            val open = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, DataMainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val indeterminate = pct < 0
            return NotificationCompat.Builder(ctx, CH)
                .setContentTitle(text)
                .setContentText(if (indeterminate) "" else "$pct%")
                .setSmallIcon(R.drawable.ic_notification_mark)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(if (indeterminate) 0 else 100, if (indeterminate) 0 else pct.coerceIn(0, 100), indeterminate)
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH, S(R.string.data_disc), NotificationManager.IMPORTANCE_LOW))
        }
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: S(R.string.data_disc_writing)
        val pct = intent?.getIntExtra(EXTRA_PCT, 0) ?: 0
        val n = buildNotification(this, text, pct)
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching { startForeground(ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
                .onFailure { startForeground(ID, n) }
        } else startForeground(ID, n)
        return START_NOT_STICKY
    }
}
