package com.qinl.car.pub

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.*

/**
 * 全局崩溃捕获 —— 任何未捕获异常都落盘，**两条路同时写**：
 *
 *   ① `filesDir/crash.log`（App 私有）—— 「设置 → 导出日志」会带上它。
 *   ② **公共「下载」目录 `qinl_crash.txt`**（API 29+，MediaStore，免权限）
 *      —— 这条是关键：**如果 App 一打开就闪退、界面根本进不去**，
 *      用户仍能用系统「文件管理 → 下载」把这个文件取出来发给开发者。
 *
 * ★ 2026-09-26 为什么加②：用户反馈「闪退」，但之前 crash.log 只写私有目录 +
 *   **全工程没有任何地方读它** —— 于是崩溃栈永远到不了人手里，只能靠猜。
 *   现在由 QinlApp 在下次启动时读回来注入 AppLog（导出日志必带）。
 *
 * 存在的理由：用户反馈"点设置闪退"，但手机不在电脑边、拿不到 logcat，
 * 光靠读代码猜不出真凶。有了它，闪退后重开 App 就能在导出日志里看到完整堆栈。
 */
object CrashHandler {

    private const val FILE = "crash.log"
    private const val PUB_NAME = "qinl_crash.txt"
    private const val MAX_KEEP = 12000   // 只留最后 12000 字符，够看栈顶

    fun install(ctx: Context) {
        val appCtx = ctx.applicationContext
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
            val sw = StringWriter()
            ex.printStackTrace(PrintWriter(sw))
            val record = buildString {
                append("==== ").append(
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                ).append("  v=").append(AppLog.appVersion)
                    .append("  thread=").append(thread.name)
                    .append("  ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(" / Android ").append(Build.VERSION.RELEASE)
                    .append(" (API ").append(Build.VERSION.SDK_INT).append(")")
                    .append(" ====\n")
                // ★ 附上崩溃前的内存日志：能直接看出「走到哪一步崩的」，
                //   比只有异常栈好定位得多（尤其是启动即崩、栈顶全在系统类里那种）。
                try {
                    val tail = AppLog.all().takeLast(3000)
                    if (tail.isNotBlank()) {
                        append("---- 崩溃前最后的运行日志 ----\n").append(tail)
                        if (!tail.endsWith("\n")) append("\n")
                        append("\n")
                    }
                } catch (_: Throwable) {
                }
                append("---- 异常堆栈 ----\n")
                append(sw.toString())
            }
            // ① 私有目录（导出日志用，累积保留）
            try {
                val f = File(appCtx.filesDir, FILE)
                val merged = ((if (f.exists()) f.readText() else "") + record + "\n\n")
                f.writeText(merged.takeLast(MAX_KEEP))
            } catch (_: Throwable) {
                // 崩溃处理本身绝不能再抛，否则会把原始异常吞掉
            }
            // ② 公共下载目录（覆盖写，只留最近一次；免权限，界面进不去也能取）
            try {
                writePublic(appCtx, record)
            } catch (_: Throwable) {
            }
            old?.uncaughtException(thread, ex)
        }
    }

    /**
     * 写公共「下载」目录 —— API 29+ 用自己的 MediaStore 条目，**无需任何权限**。
     * API 28 及以下需要 WRITE_EXTERNAL_STORAGE，本 App 没申请，直接跳过（那些机器用私有目录）。
     */
    private fun writePublic(appCtx: Context, record: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val cr = appCtx.contentResolver
        val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        // 先删同名旧文件，避免下载目录里堆一串
        try { cr.delete(col, MediaStore.Downloads.DISPLAY_NAME + "=?", arrayOf(PUB_NAME)) } catch (_: Throwable) {}
        val uri = cr.insert(col, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, PUB_NAME)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        }) ?: return
        cr.openOutputStream(uri)?.use { it.write(record.toByteArray(Charsets.UTF_8)) }
    }

    /** 最近一次崩溃栈（累积）；没有崩溃则返回空串。 */
    fun lastCrash(ctx: Context): String = try {
        val f = File(ctx.filesDir, FILE)
        if (f.exists()) f.readText() else ""
    } catch (_: Throwable) {
        ""
    }

    /** 公共副本的路径提示，用于界面/Toast 告诉用户去哪拿 */
    fun publicHint(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "下载/qinl_crash.txt" else "App 私有目录 crash.log"

    fun clear(ctx: Context) {
        try {
            File(ctx.filesDir, FILE).delete()
        } catch (_: Throwable) {
        }
    }
}
