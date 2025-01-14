package com.qinl.car.pub

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.*

/**
 * 全局崩溃捕获 —— 任何未捕获异常都**静默**落盘到 `filesDir/crash.log`（App 私有）。
 *
 * ★★★ 3.14.156（用户 2026-10-07：「他自动拉起 会判定为APP闪退。然后一直弹窗
 *   去掉闪退检测。去掉闪退弹窗。」）：**去掉两条"面向用户"的通道** ——
 *     · 原②：往公共「下载」目录写 `qinl_crash.txt`。用户会在文件管理器的"下载"里
 *       看到这个文件，很容易理解成"App 闪退留了证据"（正是"判定为闪退"的观感来源之一）；
 *     · 以及 `QinlApp` 启动时那句「上次运行崩溃过」的 Toast + 日志。
 *
 * ★ 保留的是**完全静默**的私有落盘 + 上传核对：
 *     · `LogUploader.uploadPending()` 会把 crash.log 前置进上传内容
 *       （而且**只有用户自己点「上传日志」时才发**）；
 *     · 「导出日志」也会带上它（`AppLog.lastCrash` → `reportBody()`）。
 *   真出问题时仍有得查，但**平时一个字都不提示**。
 *
 * ⚠ 它**不会**把"服务被自动拉起"判成崩溃 —— 只有**真正未捕获的异常**才会写进来。
 *   用户看到的"自动拉起 → 判定闪退"其实是另一半原因：crash.log **累积写、从不清**，
 *   只要历史上崩过一次就永远非空，而 QinlApp **每次冷启动都读到历史记录并提示**。
 *   那条提示已随 3.14.156 去掉。
 *
 * 存在的理由：用户反馈"点设置闪退"时手机不在电脑边、拿不到 logcat，光读代码猜不出真凶。
 */
object CrashHandler {

    private const val FILE = "crash.log"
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
            // ★ 3.14.156：不再往公共「下载」目录写 qinl_crash.txt（见类注释）——
            //   只留私有 crash.log：静默、无任何用户可见痕迹。
            old?.uncaughtException(thread, ex)
        }
    }

    /** 最近一次崩溃栈（累积）；没有崩溃则返回空串。 */
    fun lastCrash(ctx: Context): String = try {
        val f = File(ctx.filesDir, FILE)
        if (f.exists()) f.readText() else ""
    } catch (_: Throwable) {
        ""
    }

    /** ★ 3.14.156：publicHint() 已删除（不再向用户提示"去哪找崩溃文件"）。 */

    fun clear(ctx: Context) {
        try {
            File(ctx.filesDir, FILE).delete()
        } catch (_: Throwable) {
        }
    }
}
