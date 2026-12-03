package com.uyatame.moburn

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地滚动日志。logcat 只保留短期缓冲区，排障需要持久化。
 * 位置：files/logs/moburn.log，超过 1 MiB 轮换到 moburn.log.1。
 */
object AppLog {
    private const val TAG = "MOBURN-DATA"
    private const val MAX_BYTES = 1_000_000L
    private const val FILE_NAME = "moburn.log"

    private var dir: File? = null
    private val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        val d = File(ctx.filesDir, "logs")
        dir = d
        d.mkdirs()
        val version = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull() ?: "?"
        d(ctx, "app start version=$version device=${android.os.Build.MODEL} android=${android.os.Build.VERSION.RELEASE}")
    }

    @Synchronized
    fun d(ctx: Context, message: String) {
        Log.d(TAG, message)
        val base = dir ?: File(ctx.filesDir, "logs").also { dir = it; it.mkdirs() }
        val file = File(base, FILE_NAME)
        runCatching {
            if (file.length() > MAX_BYTES) {
                val backup = File(base, "$FILE_NAME.1")
                backup.delete()
                file.renameTo(backup)
            }
            val line = "${time.format(Date())} $message\n"
            FileOutputStream(file, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
        }
    }

    fun path(ctx: Context): File = File(dir ?: File(ctx.filesDir, "logs"), FILE_NAME)
}
