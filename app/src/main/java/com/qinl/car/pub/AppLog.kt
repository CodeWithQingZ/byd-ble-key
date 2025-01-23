package com.qinl.car.pub

import android.os.Build
import java.text.SimpleDateFormat
import java.util.*

/**
 * 全局运行日志。
 *
 * 原来日志只存在 MainActivity 的私有 List 里，设置页拿不到，
 * 所以「发送日志到邮箱」做不了。这里提成全局单例，主页面和设置页共用一份。
 *
 * ⚠ 日志策略（用户 2026-09-18）：正常只记「动作 + 状态 + 状态码」，
 *   不要把整个响应体灌进去；只有真报错时才展开完整信息。
 */
object AppLog {

    private const val MAX_LINES = 500

    /**
     * ★ 3.14.168：**单行字符上限**。
     *
     *   实测有一次性把 110+ 个字段拼成一行的日志（4000+ 字符）—— 一条这样的行要吃掉
     *   500 行窗口里的 8 行，而它的信息密度远低于"同等行数的 8 条短行"。
     *   截断（而不是整条丢掉）既保住头部信息，又不让它挤占窗口。
     *   ⚠ 真正要紧的异常/堆栈行通常都在 200 字符内，2000 是很宽的余量。
     */
    private const val MAX_LINE_CHARS = 2_000

    private val lines = Collections.synchronizedList(mutableListOf<String>())

    /**
     * App 版本号，由 QinlApp 启动时注入。
     * ⚠ 别在这里用 BuildConfig —— AGP 8 默认关闭 buildConfig，直接引用会编译失败。
     */
    @Volatile
    var appVersion: String = "未知"

    /**
     * 上次崩溃栈（由 QinlApp 启动时从 CrashHandler 读回注入）。
     * ★ 2026-09-26：以前崩溃只写文件、没人读，导出日志里永远看不到栈 ——
     *   闪退问题因此查不动。现在它会被 reportBody() 附在最前面。
     */
    @Volatile
    var lastCrash: String = ""

    fun add(msg: String) {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        var line = "[$ts] $msg"
        // ★ 3.14.168：超长行截断（见 [MAX_LINE_CHARS]）。
        if (line.length > MAX_LINE_CHARS) {
            val full = line.length
            line = line.take(MAX_LINE_CHARS) + "…（本行共 $full 字符，已截断）"
        }
        synchronized(lines) {
            lines.add(line)
            while (lines.size > MAX_LINES) lines.removeAt(0)
        }
        // ★ 3.14.16 恢复日志上云（用户指令「日志直接上云端，分析更快」）：
        //   批量低频 POST 到自己服务器的 /applog，静默失败不影响任何主链路。
        try { LogUploader.enqueue(line) } catch (_: Throwable) {}
    }

    fun all(): String = synchronized(lines) { lines.joinToString("\n") }

    /**
     * ★ 2026-09-30：取最近 n **条**日志（不拆行）。
     *
     * 为什么需要它：一条 `add` 里可能带整段堆栈（多行）。诊断原来用
     * `all().lines().takeLast(60)` —— 按**行**截，结果堆栈顶部
     * （异常类名 + message，最要紧的两行）被切掉了，只剩一堆 `at ...`。
     * 按条目取就永远不会切掉头部。
     */
    fun recent(n: Int): String = synchronized(lines) {
        lines.takeLast(n).joinToString("\n")
    }

    fun clear() = synchronized(lines) { lines.clear() }

    /**
     * ★ 3.14.73（安全审计 run-1）：**标识符进日志前必须过这一道**。
     *
     * 背景：日志会被 [LogUploader] 写进本机文件，用户手动上传时以**明文 HTTP** 发出；
     * 还会被 [CrashHandler] 内嵌进崩溃记录并落盘。而 VIN / 车机蓝牙 MAC / 手表 uid /
     * 蓝牙钥匙 dk 都是能把「这台设备」关联到「哪辆车、哪个车主」的标识符 ——
     * 一旦进了日志，就等于明文外发（审计记录的 confirmed #2）。
     *
     * 用法：`AppLog.add("vin=${AppLog.maskId(vin)}")`。
     *
     * ⚠ 只脱敏**进日志**的那一份。界面/回执该显示完整值就显示完整值 ——
     *   那是用户自己的屏幕，不是外发通道。
     *
     * ★ 唯一例外：日志**行首的设备标识**（[LogUploader.deviceTag]）有意用完整的
     *   车机蓝牙 MAC —— 那是给接收端区分"哪台车传的"用的，是开发者明确要求的。
     */
    fun maskId(s: String?): String {
        val v = s?.trim().orEmpty()
        return when {
            v.isEmpty() -> ""
            v.length <= 4 -> "****"
            else -> v.take(2) + "****" + v.takeLast(2)
        }
    }

    /** 邮件正文：设备信息 + 日志，方便拿到就能直接定位问题 */
    fun reportBody(): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        return buildString {
            append("BYD 控车 App 运行日志\n")
            append("时间：$time\n")
            append("机型：${Build.MANUFACTURER} ${Build.MODEL}\n")
            append("系统：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
            append("App 版本：$appVersion\n")
            append("—".repeat(30)).append("\n\n")
            if (lastCrash.isNotBlank()) {
                append("【上次崩溃堆栈】\n")
                append(lastCrash.takeLast(6000)).append("\n")
                append("—".repeat(30)).append("\n\n")
            }
            append(if (lines.isEmpty()) "（本次暂无日志）" else all())
        }
    }
}
