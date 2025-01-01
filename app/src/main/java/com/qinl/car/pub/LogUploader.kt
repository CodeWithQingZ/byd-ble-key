package com.qinl.car.pub

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 运行日志 —— **只写本机**，不上传任何地方。
 *
 *   · 按天写进 App 私有目录 `filesDir/logs/app-yyyyMMdd.txt`
 *     （其它 App 和 adb shell 都读不到，卸载即清）。
 *   · 界面上可以「读取 / 复制全部」，遇到问题把日志复制出来发给开发者即可。
 *   · 批量低频：内存缓冲，每 30 秒 / 每满 40 条 flush 一次（避免每次 add 都开文件）。
 *   · 内容沿用 AppLog 现有策略：动作 + 状态 + 错误码，**不含账号/密码/密钥原文**。
 *   · 全程静默：任何异常吞掉，绝不影响控车主链路；单线程串行写。
 *   · 只保留最近 7 天的文件，超出自动删（别把用户存储吃满）。
 *
 * ⚠ 公开发布版**没有**任何「上传到服务器/电脑」的能力：日志不会离开你的手机。
 */
object LogUploader {

    private const val MAX_BUFFER = 400          // 内存缓冲上限
    private const val FLUSH_INTERVAL_SEC = 30L  // 定时 flush 周期
    private const val FLUSH_THRESHOLD = 40      // 缓冲满这么多条就提前 flush
    private const val KEEP_DAYS = 7             // 日志文件保留天数

    private val buf = ArrayList<String>()
    private val exec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "LogWriter").apply { isDaemon = true }
    }

    @Volatile private var appCtx: Context? = null
    @Volatile private var started = false

    /** 由 QinlApp.onCreate 调一次 */
    fun start(ctx: Context) {
        if (started) return
        started = true
        appCtx = ctx.applicationContext
        exec.scheduleWithFixedDelay({ flush() }, FLUSH_INTERVAL_SEC, FLUSH_INTERVAL_SEC, TimeUnit.SECONDS)
    }

    /** AppLog.add() 里回调；只是入缓冲，绝不抛 */
    fun enqueue(line: String) {
        try {
            synchronized(buf) {
                buf.add(line)
                while (buf.size > MAX_BUFFER) buf.removeAt(0)
                if (buf.size >= FLUSH_THRESHOLD) flushAsync()
            }
        } catch (_: Throwable) {}
    }

    /** 立即把缓冲写盘（后台线程） */
    fun flushAsync() {
        try {
            exec.execute { flush() }
        } catch (_: Throwable) {
        }
    }

    private fun dir(): File? {
        return try {
            val c = appCtx ?: return null
            File(c.filesDir, "logs").apply { if (!exists()) mkdirs() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun todayFile(): File? {
        return try {
            val d = dir() ?: return null
            File(d, "app-" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()) + ".txt")
        } catch (_: Throwable) {
            null
        }
    }

    private fun flush() {
        val snapshot = synchronized(buf) {
            if (buf.isEmpty()) {
                ArrayList<String>()
            } else {
                val out = ArrayList<String>(buf)
                buf.clear()
                out
            }
        }
        if (snapshot.isEmpty()) return
        try {
            val f = todayFile()
            if (f != null) {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                f.appendText(snapshot.joinToString("\n") { "[$ts] $it" } + "\n", Charsets.UTF_8)
                sweepOld()
            }
        } catch (_: Throwable) {
            // 写盘失败：塞回缓冲（保底不丢），只留最新一部分
            synchronized(buf) {
                buf.addAll(0, snapshot)
                while (buf.size > MAX_BUFFER) buf.removeAt(buf.size - 1)
            }
        }
    }

    /** 删掉超过 [KEEP_DAYS] 天的日志文件 */
    private fun sweepOld() {
        try {
            val d = dir() ?: return
            val cut = System.currentTimeMillis() - KEEP_DAYS * 24 * 3600 * 1000L
            d.listFiles()?.forEach { if (it.isFile && it.lastModified() < cut) it.delete() }
        } catch (_: Throwable) {}
    }

    /**
     * 读出最近若干行日志（给界面「读取 / 复制全部」按钮用）。
     * 今天的读完不够就往前翻一天，最多翻 7 天。
     */
    fun readRecent(maxLines: Int = 400): String {
        return try {
            val d = dir() ?: return ""
            val files = d.listFiles()?.filter { it.isFile && it.name.startsWith("app-") }
                ?.sortedByDescending { it.name } ?: return ""
            val out = ArrayList<String>()
            for (f in files) {
                val lines = f.readLines(Charsets.UTF_8)
                out.addAll(0, lines)          // 老文件在前面
                if (out.size >= maxLines) break
            }
            if (out.size > maxLines) out.subList(out.size - maxLines, out.size).joinToString("\n")
            else out.joinToString("\n")
        } catch (_: Throwable) { "" }
    }
}
