package com.uyatame.ucrt

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import java.util.Locale

/**
 * 按当前语言从 res/values/strings.xml（英语）和 res/values-zh-rCN/strings.xml（中文）读取文案；
 * 其他语言环境回退到英语。保留应用 Context，供界面和引擎处理共用。
 * 文案文件位于 ucrt-disc-core/src/main/res，由 app 使用。
 */
object Strings {
    private lateinit var app: Context
    @Volatile private var cached: Pair<Locale, Resources>? = null

    fun init(ctx: Context) {
        app = ctx.applicationContext
    }

    /** 当前显示语言（Locale.getDefault()）的 Resources，也匹配应用内语言设置 */
    fun res(): Resources {
        val loc = Locale.getDefault()
        cached?.let { if (it.first == loc) return it.second }
        // 指定语言的 Resources 从 Android 4.2 开始支持；更早版本使用应用 Resources（系统语言）
        val r = if (Build.VERSION.SDK_INT >= 17) {
            val conf = Configuration(app.resources.configuration)
            conf.setLocale(loc)
            app.createConfigurationContext(conf).resources
        } else {
            app.resources
        }
        cached = loc to r
        return r
    }
}

/** 读取文案 */
fun S(id: Int): String = Strings.res().getString(id)

/** 读取带占位符的文案（strings.xml 中写成 %1$s） */
fun S(id: Int, vararg args: Any?): String = Strings.res().getString(id, *args)
