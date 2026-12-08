package com.qinl.car.pub

import android.os.Build
import java.text.SimpleDateFormat
import java.util.*

/**
 * 全局运行日志 —— **纯内存、不落盘、不上传**。
 *
 * ★★★ 3.21.76（用户 2026-11-09）：「取消日志自动上传，取消日志自动保存功能，
 *   清理用户手机上历史的日志。我发现占用内存非常高。只保留导出诊断日志。」
 *
 *   ⇒ 本对象从此只有两个动作：**在内存里滚一行**；**被诊断导出读一次**。
 *     · 不再 `LogUploader.enqueue()`（自动上传的入口已删）；
 *     · 不再有任何文件写入（落盘在 LogUploader，已整体停掉）；
 *     · 不再写 logcat（`Log.i` 每条一次 IPC，日志密集时是实打实的掉帧源，
 *       且日志内容会留在系统环形缓冲里 —— 与"只保留导出"的口径不符）。
 *
 *   保留的唯一出口 = 设置页「导出诊断包」→ `DiagExport`，由用户主动触发、写到用户自己选的位置。
 *
 * ⚠ 日志策略（用户 2026-09-18）：正常只记「动作 + 状态 + 状态码」，
 *   不要把整个响应体灌进去；只有真报错时才展开完整信息。
 */
object AppLog {

    /**
     * ★★★ 3.24.56（用户「日志为什么要读？」）：**缓存，不再每条日志读一次 SharedPreferences。**
     *
     * 原来 `private val MAX_LINES: Int get() = AdvancedConfig.int("log.maxLines")` 是
     * `get()` 属性 —— **每次访问都执行**。而 [add] 里 `val cap = MAX_LINES`，
     * 等于每条日志一次 `getString + toIntOrNull`，还发生在 `synchronized(lines)` 里面。
     * 扫描 16Hz 时就是每秒 16 次全局锁 + prefs 查找，调用方大量在主线程。
     *
     * 日志上限本来就不需要实时生效（改完下次裁剪时用新值就够），所以缓存。
     * 设置页改完调 [refreshCaps]（或重启服务）即可。
     */
    @Volatile private var maxLinesCache: Int = -1

    private val MAX_LINES: Int
        get() {
            val c = maxLinesCache
            if (c >= 0) return c
            val v = try { AdvancedConfig.int("log.maxLines") } catch (_: Throwable) { 8000 }
            maxLinesCache = v
            return v
        }

    /** 配置变更后让上限重新读一次（幂等，可随时调）。 */
    fun refreshCaps() {
        maxLinesCache = -1
    }

    /**
     * ★ 3.14.168：**单行字符上限**。
     *
     *   实测有一次性把 110+ 个字段拼成一行的日志（4000+ 字符）—— 一条这样的行要吃掉
     *   500 行窗口里的 8 行，而它的信息密度远低于"同等行数的 8 条短行"。
     *   截断（而不是整条丢掉）既保住头部信息，又不让它挤占窗口。
     *
     * ★ 3.21.76：2000 → **1000**。日志不再落盘后，内存是唯一存储，
     *   而最坏情况的占用 = 行数 × 行宽。2000 行 × 1000 字符 ≈ 4MB（UTF-16），
     *   比以前 8000 × 2000（32MB 上限）低一个数量级。
     */
    private const val MAX_LINE_CHARS = 1_000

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

    /**
     * ★★★ 3.26.83（用户 2026-11-27「冷启动太慢」）：
     * 从**进程诞生**到此刻的毫秒数（含 Application 初始化 / WebView 创建 / 页面解析）。
     *
     * 日志时间戳只有秒，原来根本分不清「慢在原生初始化」还是「慢在网页」——
     * 3.26.82 只量到 loadUrl→首帧 227ms，但那之前还有 Application 与 WebView 两段黑箱。
     * 把 uptime 差值直接写进启动打点，下一份诊断包就能一眼看出时间花在哪一段。
     * API 24+ 才有 Process.getStartUptimeMillis()，本包 minSdk 25，安全。
     */
    fun bootElapsedMs(): Long = try {
        val s = android.os.Process.getStartUptimeMillis()
        if (s > 0L) android.os.SystemClock.uptimeMillis() - s else 0L
    } catch (_: Throwable) {
        0L
    }

    fun add(msg: String) {
        val ts = tsFormat.get().format(Date())
        var line = "[$ts] $msg"
        // ★★★ 3.21.76：**不再写 logcat**（原来这里有一句 `Log.i("QinlApp", line)`）。
        //   两个理由：
        //     ① 每条一次 Binder/IPC 写系统日志缓冲，日志密集时（「靠近诊断」每秒 1 条）
        //        是实打实的主线程掉帧源；
        //     ② logcat 里的内容会长期留在系统环形缓冲，任何有日志权限的进程都读得到 ——
        //        与「只保留导出诊断」的口径不符。
        //   要临时抓现场：把下面这行改成 true 再出调试包。
        if (LOG_TO_LOGCAT) {
            try { android.util.Log.i("QinlApp", line) } catch (_: Throwable) {}
        }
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
        // ★★★ 3.21.76：`LogUploader.enqueue(line)` 调用**已删除** —— 那是自动上传的唯一入口，
        //   也是自动保存（写 filesDir/logs/app-*.txt）的唯一入口。
        //   ⚠ 别再加回来：用户明确要求"只保留导出诊断日志"。
    }

    /** ★ 3.21.76：默认关闭。只有出调试包排障时才临时打开（见 [add] 的说明）。 */
    private const val LOG_TO_LOGCAT = false

    fun all(): String = synchronized(lines) { lines.joinToString("\n") }

    /**
     * ★★★ 3.23.47：**原样并入一行**（不补本进程的时间戳）。
     *
     * 只给「上个进程死前现场」回放用（[DeathSnapshot.consumeInto]）。
     * 不能用 [add]：那会给旧行盖上**现在**的时间，整段现场的时间轴就废了。
     */
    fun raw(line: String) {
        val l = if (line.length > MAX_LINE_CHARS) {
            line.take(MAX_LINE_CHARS) + "…（本行共 ${line.length} 字符，已截断）"
        } else line
        synchronized(lines) {
            lines.add(l)
            val cap = MAX_LINES
            if (cap > 0 && lines.size > cap + (cap / 10)) {
                val drop = lines.size - cap
                val keep = lines.subList(drop, lines.size).toMutableList()
                lines.clear()
                lines.addAll(keep)
            }
        }
    }

    /** ★★★ 3.23.47：取最后 [n] 行（死前快照落盘用）。 */
    fun tail(n: Int): String = synchronized(lines) {
        if (n <= 0 || lines.isEmpty()) ""
        else lines.subList(maxOf(0, lines.size - n), lines.size).joinToString("\n")
    }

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

    // ==================================================================================
    // ★★★ 2026-12-08（可观测化改造）：**吞异常记账**。
    //
    //   背景（客观指标，不是猜测）：全仓有 **1733** 处 `catch (_: Throwable)`，其中
    //   749 处连体都是空的 `{}`。真连不上 / 云端返回空壳 / 解绑后仍提示成功 —— 这类
    //   现场的异常一落地就被丢掉，日志里一个字都不留，每轮红蓝对抗只能临时加日志复现。
    //
    //   [swallow] 只做两件事：**计数 + 节流打印**。它不改变任何控制流 —— 调用方原来
    //   返回什么兜底值还返回什么，原来不抛的现在也不抛。所以它可以机械地替换那些
    //   「空体」catch 而不引入行为差异（其余带兜底逻辑的 catch 一处没动）。
    //
    //   两条硬约束（都是这个仓库已经踩过的坑）：
    //     ① **必须节流**。相当多的 catch 是预期内分支（可选字段缺失、权限探测、解析
    //        兜底），全打会把日志窗口刷爆，反而把真信号挤出去 —— [add] 上面那段注释
    //        写的正是"日志密集导致主线程掉帧"。故按 `站点#异常类` 开 60s 窗口，
    //        窗口内只累加，超窗打一条汇总；记录点总数封顶，防内存增长。
    //     ② **必须脱敏**。异常 message 里可能带 VIN / 车机蓝牙 MAC / token，而这些日志
    //        会被导出成诊断包外发。与 [maskId] 同一口径：**只脱敏进日志的那一份**。
    // ==================================================================================

    private const val SW_WINDOW_MS = 60_000L
    private const val SW_MAX_KEYS = 128
    private const val SW_SAMPLE_CHARS = 160

    private class SwState(var windowStart: Long, var window: Int, var total: Int, val sample: String)
    private val swLock = Any()
    private val swRec = HashMap<String, SwState>()
    private val swTotal = java.util.concurrent.atomic.AtomicLong(0)

    private val SW_MAC_RE = Regex("([0-9A-Fa-f]{2}[:\\-]){5}[0-9A-Fa-f]{2}")
    private val SW_VIN_RE = Regex("\\b[A-HJ-NPR-Z0-9]{17}\\b")
    private val SW_HEX_RE = Regex("\\b[0-9a-fA-F]{16,48}\\b")
    private val SW_PHONE_RE = Regex("\\b1[3-9]\\d{9}\\b")

    /** 进日志前对 message 做标识符脱敏（MAC / VIN / 长 hex / 手机号），口径同 [maskId]。 */
    fun redact(s: String?): String {
        var v = s.orEmpty()
        if (v.isEmpty()) return ""
        try {
            v = SW_MAC_RE.replace(v) { m -> maskId(m.value) }
            v = SW_VIN_RE.replace(v) { m -> maskId(m.value) }
            v = SW_HEX_RE.replace(v) { m -> maskId(m.value) }
            v = SW_PHONE_RE.replace(v) { m -> maskId(m.value) }
        } catch (_: Throwable) { }
        return v
    }

    /**
     * 异常被就地吞掉时调用。只记账、只节流打印，**绝不抛出**（记账自身出问题也不能
     * 把业务带崩 —— 那正是这些 catch 存在的原始动机）。
     *
     * @param site 人话站点名，格式 `链路:行号`，如 `"ble.sess:3210"`
     */
    fun swallow(site: String, t: Throwable?) {
        var pending: String? = null
        try {
            swTotal.incrementAndGet()
            val cls = t?.javaClass?.simpleName ?: "null"
            val key = site + "#" + cls
            val now = System.currentTimeMillis()
            synchronized(swLock) {
                val old = swRec[key]
                if (old == null) {
                    if (swRec.size < SW_MAX_KEYS) {
                        val s = redact(t?.message ?: "无信息").take(SW_SAMPLE_CHARS)
                        swRec[key] = SwState(now, 1, 1, s)
                        pending = "吞异常[$site] $cls: $s"
                    }
                } else {
                    old.window++
                    old.total++
                    if (now - old.windowStart >= SW_WINDOW_MS) {
                        pending = "吞异常[$site] $cls: ${old.sample}" +
                            "（前 ${SW_WINDOW_MS / 1000}s 累计 ${old.window} 次，此点总计 ${old.total} 次）"
                        old.windowStart = now
                        old.window = 0
                    }
                }
            }
        } catch (_: Throwable) { }
        // add() 持 lines 全局锁，刻意放到 swLock 外面调用，不让两把锁互相等。
        val p = pending
        if (p != null) { try { add(p) } catch (_: Throwable) { } }
    }

    /** 诊断包用：按累计次数倒序列出最能吞异常的点。 */
    fun swallowStats(n: Int = 12): String {
        return try {
            val total = swTotal.get()
            if (total == 0L) return "（本轮运行无吞异常记录）"
            val rows = synchronized(swLock) {
                val keys = swRec.size
                val body = swRec.entries.sortedByDescending { it.value.total }.take(n).joinToString("\n") { e ->
                    val at = e.key.indexOf('#')
                    val siteName = if (at > 0) e.key.substring(0, at) else e.key
                    val clsName = if (at > 0) e.key.substring(at + 1) else "?"
                    "  [$siteName] $clsName ×${e.value.total}  ${e.value.sample}"
                }
                "吞异常总计 $total 次 / 记录点 $keys 个（显示累计最多的前 $n 个）：\n$body"
            }
            rows
        } catch (_: Throwable) {
            "（吞异常统计读取失败）"
        }
    }

}
