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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDebugIntent(intent)
    }

    /** adb からの実機テスト用。デバッグビルド以外では何もしない */
    private fun handleDebugIntent(i: Intent?) {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        when (i?.action) {
            ACTION_DEBUG_BURN -> vm.debugQueueAndBurn(testWrite = i.getBooleanExtra("test", false))
            ACTION_DEBUG_ERASE -> vm.eraseDisc(quick = !i.getBooleanExtra("full", false))
            ACTION_DEBUG_REPAIR -> vm.repairDisc()
            ACTION_DEBUG_QUEUE -> vm.debugQueueFiles(i.getIntExtra("count", 6))
            ACTION_DEBUG_MESSAGE -> vm.debugMessage(i.getStringExtra("text") ?: "覆盖式错误提示测试")
        }
    }

    companion object {
        const val ACTION_DEBUG_BURN = "com.uyatame.moburn.DEBUG_BURN"
        const val ACTION_DEBUG_ERASE = "com.uyatame.moburn.DEBUG_ERASE"
        const val ACTION_DEBUG_REPAIR = "com.uyatame.moburn.DEBUG_REPAIR"
        const val ACTION_DEBUG_QUEUE = "com.uyatame.moburn.DEBUG_QUEUE"
        const val ACTION_DEBUG_MESSAGE = "com.uyatame.moburn.DEBUG_MESSAGE"
    }
}

/** 既存 UI と同じ余白の考え方。このアプリは systemBars を外側で確保しているので 0。 */
fun barInset(): Dp = 0.dp

/** 書き込み中だけ出す前面サービス(アプリが裏に回っても止まりにくくする) */
class DataBurnService : Service() {
    companion object {
        private const val ID = 41
        private const val CH = "data-burn"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PCT = "pct"

        fun start(ctx: Context, text: String) = send(ctx, text, 0)

        // 進捗のたびに startForegroundService を呼ぶと、パケットごとにサービスが
        // 起動し直される。開始済みの通知を直接更新する。
        fun update(ctx: Context, text: String, pct: Int) {
            runCatching { NotificationManagerCompat.from(ctx).notify(ID, buildNotification(ctx, text, pct)) }
        }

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
