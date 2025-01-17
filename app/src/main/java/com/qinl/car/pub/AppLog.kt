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

    private val MAX_LINES: Int get() = AdvancedConfig.int("log.maxLines")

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
     * ★ 3.14.174（用户：「部分用户反馈后台保活不住，华为用户居多」）：
     *   **机型串（厂商 + 型号）** —— 重新理保活链之前必须先有的可观测性。
     *
     *   为什么必须加（这是本次改动的**前提**，不是"顺便"）：日志里原来**完全没有机型** ——
     *   服务端全库 grep `HUAWEI` / `EMUI` / `荣耀` 一条都命中不了。于是两件事都做不到：
     *     ① 「华为用户是否确实占多数」无法验证（只能听转述）；
     *     ② 改完之后无法验证有没有生效（分不清某条日志来自哪个厂商）。
     *   日志正文（手动导出 / 邮件 / 上传共用）里早就有机型，但**上传那条路没有** ——
     *   本函数是上传 body 与启动日志**共用的唯一来源**。
     *   ⚠ 机型指不到具体的人，不构成个人标识，故**不做** [maskId] 脱敏。
     */
    @Volatile
    private var deviceModelCache: String = ""

    fun deviceModel(): String {
        val c = deviceModelCache
        if (c.isNotEmpty()) return c
        val v = try {
            val s = ((Build.MANUFACTURER ?: "").trim() + " " + (Build.MODEL ?: "").trim()).trim()
            if (s.isEmpty()) "未知" else s.take(48)
        } catch (_: Throwable) {
            "未知"
        }
        deviceModelCache = v
        return v
    }

    /**
     * 上次崩溃栈（由 QinlApp 启动时从 CrashHandler 读回注入）。
     * ★ 2026-09-26：以前崩溃只写文件、没人读，导出日志里永远看不到栈 ——
     *   闪退问题因此查不动。现在它会被拼在日志正文的最前面。
     */
    @Volatile
    var lastCrash: String = ""

    /** ★ SimpleDateFormat 构造很重（加载 Locale/时区/编译 pattern），add 在高频路径上被调用，
     *  这里用 ThreadLocal 每线程复用一份（SimpleDateFormat 非线程安全，不能全局共享）。 */
    private val tsFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
    }

    fun add(msg: String) {
        val ts = tsFormat.get().format(Date())
        var line = "[$ts] $msg"
        // ★ 3.14.168：超长行截断（见 [MAX_LINE_CHARS]）。
        if (line.length > MAX_LINE_CHARS) {
            val full = line.length
            line = line.take(MAX_LINE_CHARS) + "…（本行共 $full 字符，已截断）"
        }
        synchronized(lines) {
            lines.add(line)
            // ★★★ 3.21.33：**批量裁剪，不再逐条 removeAt(0)**。
            //
            //   旧写法：`while (lines.size > MAX_LINES) lines.removeAt(0)`
            //   两个问题叠在一起：
            //     ① `MAX_LINES` 是个 `get()` 属性，**每次 while 判断都要读一次
            //        AdvancedConfig.int()** —— 而它底层是 `SharedPreferences.getString`
            //        （HashMap 查找 + 同步 + 字符串 toIntOrNull）。日志刷满窗口后，
            //        每写一条都要付一次这个开销，还带着全局 `synchronized(lines)` 锁。
            //     ② `mutableListOf()` 是 ArrayList，`removeAt(0)` 要把后面 **8000 个引用
            //        整体前移**（默认 log.maxLines=8000）。每写一条日志就搬一次 64KB。
            //   日志 10 条/秒时这两项都不致命，但它们全发生在**持有全局锁**的情况下，
            //   而 `AppLog.add` 的调用方大量在主线程 —— 与 WebView 桥调用（同步的
            //   @JavascriptInterface）抢同一把锁，表现就是"滑动掉帧"。
            //
            //   现在：上限只读一次；**超出 10% 才裁一次**，一次裁到上限，
            //   裁剪次数从「每条一次」降到「每 800 条一次」。
            val cap = MAX_LINES
            if (cap > 0 && lines.size > cap + (cap / 10)) {
                val drop = lines.size - cap
                val keep = lines.subList(drop, lines.size).toMutableList()
                lines.clear()
                lines.addAll(keep)
            }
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

}
