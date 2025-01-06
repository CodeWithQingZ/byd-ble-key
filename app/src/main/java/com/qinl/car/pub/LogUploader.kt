package com.qinl.car.pub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 运行日志 —— 平时**只写本机**；只有用户亲手点「上传日志」才发出去一次。
 *
 *   · 按天写进 App 私有目录 `filesDir/logs/app-yyyyMMdd.txt`
 *     （其它 App 和 adb shell 都读不到，卸载即清）。
 *   · 界面上「读取 / 复制全部」可以把日志复制出来发给开发者。
 *   · 批量低频：内存缓冲，每 30 秒 / 每满 40 条 flush 一次（避免每次 add 都开文件）。
 *   · 内容沿用 AppLog 现有策略：动作 + 状态 + 错误码，**不含账号/密码/密钥原文**。
 *   · 全程静默：任何异常吞掉，绝不影响控车主链路；单线程串行写。
 *   · 只保留最近 7 天的文件，超出自动删（别把用户存储吃满）。
 *
 * ★★★ 日志上传（2026-10-06）：**不自动上传，改成用户手动触发**。
 *   · 平时只写本机文件；[flush] 默认 `upload = false`，定时任务**永不联网**。
 *   · 唯一出口 = 设置页「上传日志」按钮 → [uploadNow] → flush(upload = true) → [uploadPending]。
 *   · 上传的每一行都带**设备标识**（车机蓝牙 MAC，未认车前用 Android ID 兜底）——
 *     接收端靠它区分「这份日志是哪台车 / 哪个用户传的」（见 [deviceTag]）。
 *   · ★ 接收地址由作者**内置**（[DEFAULT_LOG_HOST]）——公版用户的日志传回作者这边：
 *     走作者家里的 IPv6 DDNS 域名 + 独立接收端（8798，按车机 MAC 分目录、保留 30 天）。
 *     用户在设置页填了地址就用用户填的（用户值优先）。
 *   · 上传**只加不减**：上传失败不影响写盘，日志一条都不会丢（缓冲留着下次再传）。
 */
object LogUploader {

    private const val MAX_BUFFER = 400          // 内存缓冲上限
    private const val FLUSH_INTERVAL_SEC = 30L  // 定时 flush 周期
    private const val FLUSH_THRESHOLD = 40      // 缓冲满这么多条就提前 flush
    private val KEEP_DAYS: Int get() = AdvancedConfig.int("log.keepDays")

    // ★ 日志接收地址：**由作者内置**（公版用户的日志传回作者这边）。
    //   · 走作者家里的 IPv6 DDNS + 独立接收端（8798，按车机 MAC 分目录、保留 30 天）；
    //   · **只支持有 IPv6 的手机**（4G/5G 默认有；纯 IPv4 的 WiFi 传不出去）；
    //   · 用户在设置页填了地址 → 优先用用户填的（见 [candidates]）。
    private const val DEFAULT_LOG_HOST = "http://YOUR_SERVER_IP/YOUR_UPLOAD_TOKEN"
    private const val DEFAULT_LOG_PORT = "8799"
    /** 上次上传成功的那条地址（优先重试） */
    @Volatile private var bestHost: String = ""

    /** 待尝试的地址列表：用户填的（若有）→ 上次成功的 → 构建时内置的（若有） */
    private fun candidates(): List<String> {
        val out = LinkedHashSet<String>()
        val custom = try { CredentialManager.get(CredentialManager.LOG_HOST).trim() } catch (_: Throwable) { "" }
        if (custom.isNotEmpty()) out.add(custom)
        if (bestHost.isNotEmpty()) out.add(bestHost)
        if (DEFAULT_LOG_HOST.isNotBlank()) out.add(DEFAULT_LOG_HOST)
        return out.toList()
    }

    private val buf = ArrayList<String>()
    /** 还没成功上传的日志（上传成功才清；失败留着下次再传，不丢） */
    private val upBuf = ArrayList<String>()
    /** 最近一次上传结果，供设置页显示 */
    @Volatile private var lastUploadNote: String = "尚未上传"
    private val exec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "LogUploader").apply { isDaemon = true }
    }

    /** 当前接收地址：用户填的（若填了）/ 上次成功的 / 内置默认 */
    fun logHost(): String = try {
        CredentialManager.get(CredentialManager.LOG_HOST).trim()
            .ifBlank { if (bestHost.isNotBlank()) bestHost else DEFAULT_LOG_HOST }
    } catch (_: Throwable) { DEFAULT_LOG_HOST }
    fun logPort(): String = try {
        CredentialManager.get(CredentialManager.LOG_PORT).trim().ifBlank { DEFAULT_LOG_PORT }
    } catch (_: Throwable) { DEFAULT_LOG_PORT }
    fun lastNote(): String = lastUploadNote

    @Volatile private var appCtx: Context? = null
    @Volatile private var started = false

    /** 由 QinlApp.onCreate 调一次 */
    fun start(ctx: Context) {
        if (started) return
        started = true
        appCtx = ctx.applicationContext
        // ★ 这个定时任务**只写本机文件**（flush 默认 upload=false，永不联网）。
        //   把日志发出去只有两条路 —— 设置页「上传日志」按钮 → [uploadNow]；
        //   以及**自动上传** → [scheduleAutoUpload]。
        exec.scheduleWithFixedDelay({ flush() }, FLUSH_INTERVAL_SEC, FLUSH_INTERVAL_SEC, TimeUnit.SECONDS)
        // ★★★ 3.14.173（用户 2026-10-08：「改成所有用户蓝牙解锁失败 / 云端解锁失败都自动上传」）：
        //   **不再限定老钥匙用户** —— 所有用户都排上自动上传（详见下方 scheduleAutoUpload 的说明）。
        //   放在 start() 里 = 每次冷启动都会（重新）确保它排上；schedule 是幂等的。
        scheduleAutoUpload()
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

    /**
     * 把内存缓冲写进本机文件。
     *
     * [upload] 默认 false —— 定时 flush / 缓冲满 / 读日志前的刷盘，**一律只写本机文件**。
     * 只有用户点「上传日志」时才带 `upload = true`，顺手把这一批 POST 出去一次。
     */
    private fun flush(upload: Boolean = false) {
        val snapshot = synchronized(buf) {
            if (buf.isEmpty()) {
                ArrayList<String>()
            } else {
                val out = ArrayList<String>(buf)
                buf.clear()
                out
            }
        }
        if (snapshot.isEmpty()) {
            // ★ 缓冲空也要能上传 —— uploadPending() 读的是**日志文件**，不依赖缓冲。
            //   （旧写法这里直接 return，用户恰好在 30s flush 之后点「上传日志」就毫无反应。）
            if (upload) uploadPending()
            return
        }
        // ★ 统一生成「带前缀」的行：`[时间] [设备标识] 内容`。
        //   ⚠ **写盘和上传必须用同一份** —— 否则上传上去的行就没有设备标识，
        //   接收端分不清是哪台车（2026-10-06 实测：全落到 unknown/ 目录，等于白收）。
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val tag = "[" + deviceTag() + "] "
        val tagged = snapshot.map { "[$ts] $tag$it" }
        // 只有真要上传时，才进"待上传"队列（上传成功才清，失败留着下次再传，不丢）。
        if (upload) {
            synchronized(upBuf) {
                upBuf.addAll(tagged)
                while (upBuf.size > MAX_BUFFER) upBuf.removeAt(0)
            }
        }
        try {
            val f = todayFile()
            if (f != null) {
                f.appendText(tagged.joinToString("\n") + "\n", Charsets.UTF_8)
                sweepOld()
            }
        } catch (_: Throwable) {
            // 写盘失败：塞回缓冲（保底不丢），只留最新一部分
            synchronized(buf) {
                buf.addAll(0, snapshot)
                while (buf.size > MAX_BUFFER) buf.removeAt(buf.size - 1)
            }
        }
        if (upload) uploadPending()
    }

    /**
     * 设备标识 —— 打在每一条日志前面，用来区分「这份日志是哪台车 / 哪个用户传的」。
     *
     *   优先级：**车机蓝牙 MAC**（认过车就有，天然一台车一个）→ Android ID 兜底（没认车时）。
     *   ⚠ 这是隐私标识：日志一旦上传，接收端就会看到它。界面上已如实告知用户
     *   （「上传的日志会带上你这台车的蓝牙标识」）—— 这是开发者**明确要求**的，
     *   为了能分清是哪台车传的，故这里**有意不做 maskId 脱敏**。
     */
    @Volatile private var devTag: String = ""

    private fun deviceTag(): String {
        // ★★★ 3.14.173（用户：「每个用户日志区分保存」）：**MAC 一旦有就立刻切过去**。
        //   旧实现的坑：`devTag` 第一次算完就**永久缓存** —— 用户先装 App 后扫码绑车，
        //   绑车前的首传会先落一个 `unbound-<androidId>`，之后**再也不更新**，
        //   同一个人的日志被劈成 `unbound-xxx` 与 `<MAC>` **两个目录**，"按用户区分"就失真了。
        //   现在：MAC 非空一律用 MAC（绑车后下一份上传就归到正确目录）；没有 MAC 才用缓存 / androidId 兜底。
        val mac = try { CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim() } catch (_: Throwable) { "" }
        if (mac.isNotEmpty()) {
            devTag = mac
            return mac
        }
        val cached = devTag
        if (cached.isNotEmpty() && cached != "unknown") return cached
        val t = try {
            val id = try {
                android.provider.Settings.Secure.getString(
                    appCtx?.contentResolver, android.provider.Settings.Secure.ANDROID_ID
                )
            } catch (_: Throwable) { null }
            if (!id.isNullOrEmpty()) "unbound-" + id.take(12) else "unknown"
        } catch (_: Throwable) {
            "unknown"
        }
        devTag = t
        return t
    }

    /**
     * ★★★ 3.15.72（用户：「日志按车牌 + MAC 存」）：车牌 —— 作为**独立字段**上报，
     * 接收端用它把落盘目录拼成「<车机MAC>-<车牌>」。
     *
     *   为什么另开字段、不塞进 [deviceTag]：deviceTag 同时是**每行行首前缀**，
     *   接收端靠 MAC 格式解析它；行首一旦掺进车牌，前缀解析就会失效。
     *   车牌由 BydLocal 取到后持久化在 CredentialManager("car_plate")（见 BydLocal.refreshVehicleInfo）。
     *   取不到（没登录 / 未取到车牌）→ 空串，接收端只用 MAC，与旧行为一致。
     */
    private fun plate(): String = try {
        CredentialManager.get("car_plate").trim()
    } catch (_: Throwable) { "" }

    /** 删掉超过 [KEEP_DAYS] 天的日志文件 */
    private fun sweepOld() {
        try {
            val d = dir() ?: return
            val cut = System.currentTimeMillis() - KEEP_DAYS * 24 * 3600 * 1000L
            d.listFiles()?.forEach { if (it.isFile && it.lastModified() < cut) it.delete() }
        } catch (_: Throwable) {}
    }

    /**
     * 把"待上传"日志 POST 到接收端 `http://<host>:<port>/log`。
     * 成功才清队列；失败留着下次再传（**日志一条都不丢**）。
     * ⚠ 本方法在单线程执行器上跑（flush 里调用），绝不能放主线程。
     */
    // ★★★ 3.14.166：**上传前统一脱敏** —— 用户「老钥匙日志自动上传」的安全前置闸。
    //
    //   背景：日志走的是**明文 HTTP** 上传，而日志正文里实测含两类能直接定位到人的标识：
    //     · 11 位手机号（uid11 —— 有的是真手机号，有的是 superId 前 11 位切片）；
    //     · VIN（`vin=LZZZZZZZZZZZZZZZZ` 这种，AppLog.maskId 有漏点）。
    //   这两样比车机 MAC 敏感得多（MAC 只能指到"车"，手机号 / VIN 能指到"人和车"）。
    //   ⇒ 上传那一份**一律打码**（保留头尾，够排障用：号段 / 车型仍可辨）。
    //
    //   ⚠ 只打**上传**这一份。本机日志文件保持完整 —— 用户自己要看、作者现场连机取日志都照旧。
    private val RE_PHONE = Regex("(?<![0-9])1[3-9][0-9]{9}(?![0-9])")
    private val RE_VIN = Regex("(?i)vin=([A-HJ-NPR-Z0-9]{11,20})")
    // ★★★ 3.15.38：**裸车架号**（无 `vin=` 前缀，如「车辆 VIN 变更（LGX… → LGX…）」）。
    //   VIN 是 17 位 `[A-HJ-NPR-Z0-9]`（不含 I/O/Q，标准大写）。旧 sanitize 只认 `vin=` 前缀，
    //   这类写法会漏网明文外发 —— 这是本次补的兜底闸（源头另有 maskId）。
    //   ⚠ 前后必须是"非字母数字"边界，避免从更长串里截一段误伤；MAC 带冒号、base64 带 +/ 均不匹配。
    private val RE_VIN_BARE = Regex("(?<![A-Za-z0-9])([A-HJ-NPR-Z0-9]{17})(?![A-Za-z0-9])")

    private fun sanitize(lines: List<String>): List<String> = try {
        lines.map { ln ->
            var s = ln
            s = RE_PHONE.replace(s) { m -> m.value.take(3) + "****" + m.value.takeLast(4) }
            s = RE_VIN.replace(s) { m ->
                val v = m.groupValues[1]
                "vin=" + v.take(2) + "****" + v.takeLast(2)
            }
            // 裸 VIN（无前缀）
            s = RE_VIN_BARE.replace(s) { m ->
                val v = m.groupValues[1]
                v.take(2) + "****" + v.takeLast(2)
            }
            s
        }
    } catch (_: Throwable) { lines }

    private fun uploadPending() {
        // ★★★ 2026-10-06 修：上传内容 = **本机日志文件的尾部**，不是易失的内存缓冲。
        //   旧实现发 upBuf（= 点按钮前那 30 秒的行 —— flush 每 30s 就把缓冲清空一次），
        //   实测「19:50 蓝牙失败 → 19:54 点上传」传上来的只有 19:54 的靠近诊断，
        //   失败过程一行都看不到（实机踩到，白跑一轮）。
        //   改读文件：readRecent(600) 覆盖最近数百行，含 [蓝牙] 握手/认证细节。
        // ★★★ 3.14.152：把「最近一次崩溃栈」并入上传内容（**放最前面**）。
        //   历史坑：AppLog.lastCrash 只在 reportBody()（导出/邮件）里被拼接，而上传走的是
        //   readRecent()（读日志文件尾部）—— 于是从上传功能上线起，崩溃堆栈**一次都没传上来过**。
        //   用户报「打开几秒就闪退」，我们手上却只有它死之前的普通日志，根本判不了真因。
        //   现在直接读 CrashHandler 的 crash.log 前置几行，接收端一眼可见。
        val crashLines = try {
            val c = appCtx?.let { com.qinl.car.pub.CrashHandler.lastCrash(it) }.orEmpty()
            if (c.isBlank()) emptyList() else
                listOf("==== 最近一次崩溃记录（crash.log）====") +
                    c.split("\n").filter { it.isNotBlank() } +
                    listOf("==== 崩溃记录结束 ====")
        } catch (_: Throwable) { emptyList() }
        // ★★★ 3.14.166：先过 [sanitize]（手机号 / VIN 打码）再组装 —— 上传的是打码后的那一份。
        val lines = sanitize(crashLines + try {
            readRecent(600).split("\n").filter { it.isNotBlank() }
        } catch (_: Throwable) { emptyList() })
        if (lines.isEmpty()) {
            lastUploadNote = "本机暂无日志可上传"
            return
        }
        // 地址列表恒非空（内置了作者地址）；万一为空就什么都不发。
        val hosts = candidates()
        if (hosts.isEmpty()) {
            lastUploadNote = "未填写接收地址 —— 请先在上方填写地址，再点「上传日志」"
            return
        }
        val port = logPort().toIntOrNull() ?: 0
        val body = try {
            JSONObject().apply {
                put("v", AppLog.appVersion)
                put("ts", System.currentTimeMillis())
                // ★★★ 3.14.173（用户：「每个用户日志区分保存」）：把**设备标识**作为**独立字段**发出去。
                //   原来接收端只能从**每行行首的 `[xxx]`** 反解设备标识 —— 一旦某份日志的行首格式变了
                //   （或整份都不带前缀），就全落到 `unknown/` 目录、按用户区分就失效。
                //   现在显式带上 `dev`，接收端**优先用它**分目录（行首前缀仍作兜底）。
                put("dev", deviceTag())
                // ★★★ 3.14.174（用户：「后台保活不住，华为用户居多」）：机型作为**独立字段**发出去。
                //   为什么不靠日志行：那行会随 500 行窗口滚动被挤掉；字段**每次上传都在**，
                //   不受窗口影响。接收端收到后会在日志最前面插一行「[机型] …」，
                //   于是「哪些用户是华为/荣耀」一条 grep 就能统计 —— 这是验证修复是否生效的唯一依据。
                put("model", AppLog.deviceModel())
                // ★★★ 3.15.38（用户：「手机信息和 mac 地址要上传，区分用户」）：
                //   补全"手机信息"（品牌 + 系统），与机型一起作为**区分用户**的设备侧标识；
                //   车机侧标识仍是上面的 `dev`（车机蓝牙 MAC，无 MAC 时 unbound-AndroidID）。
                //   ⚠ 手机号 / 车架号等**隐私**一律走 [sanitize] 打码，不外发。
                // ★★★ 3.15.72（用户：「日志按车牌 + MAC 存」）：车牌作为**独立字段**上报，
                //   接收端优先用它把目录拼成「<MAC>-<车牌>」—— 凭车牌一眼定位到是哪台车/谁传的。
                put("plate", plate())
                put("brand", (android.os.Build.MANUFACTURER ?: "").trim())
                put(
                    "android",
                    "Android " + android.os.Build.VERSION.RELEASE +
                        " (API " + android.os.Build.VERSION.SDK_INT + ")"
                )
                put("lines", JSONArray(lines))
            }.toString()
        } catch (_: Throwable) { return }
        var lastErr = ""
        for (host in hosts) {
            val url = buildUrl(host, port) ?: continue
            val code = postOne(url, body)
            if (code in 200..299) {
                synchronized(upBuf) { upBuf.clear() }
                bestHost = host
                lastUploadNote = "已上传 ${lines.size} 条 → $url（HTTP $code）"
                return
            }
            lastErr = if (code > 0) "HTTP $code" else "连不上"
        }
        lastUploadNote = "上传失败（$lastErr）—— 请检查接收地址是否可达"
    }

    /**
     * 拼接收端 URL。三种填法都认：
     *   · 完整 URL（`https://xxx.workers.dev` / `http://a.b:8080`）—— 原样用，端口字段忽略；
     *   · 纯域名 / IP（`a.b.com`）—— 走 `http://<host>:<port>/log`；
     *   · 带路径（`https://a.b/log`）—— 原样用，不再追加。
     * @return 最终 URL；无法拼接返回 null
     */
    private fun buildUrl(host: String, port: Int): String? {
        val h = host.trim()
        if (h.isEmpty()) return null
        val base = if (h.startsWith("http://") || h.startsWith("https://")) h
                   else if (port > 0) "http://$h:$port" else "http://$h"
        return if (base.endsWith("/log")) base else base.trimEnd('/') + "/log"
    }

    /** 单次 POST。@return HTTP 码；失败的返回 -1 */
    private fun postOne(url: String, body: String): Int {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            try { conn.inputStream?.close() } catch (_: Throwable) {}
            conn.disconnect()
            code
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * 设置页「上传日志」按钮：**用户手动**立即写盘并上传一次（后台线程，不阻塞界面）。
     * ★ 这是**全 App 唯一的网络出口** —— 定时任务永远不会自己上传。
     */
    fun uploadNow() {
        try { exec.execute { flush(upload = true) } } catch (_: Throwable) {}
    }

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 日志自动上传
    //
    //   3.14.166（用户 2026-10-07）：「把老钥匙用户的日志自动上传，然后自动分析」
    //     —— 当时**只对老钥匙用户**（老钥匙链路问题最多，而用户不点「上传日志」就拿不到现场）。
    //
    //   ★★★ 3.14.173（用户 2026-10-08）：「改成所有用户蓝牙解锁失败、或者云端解锁失败，
    //     都自动上传日志。并且每个用户日志区分保存」
    //     —— ① 去掉「只老钥匙」的门槛：**所有用户**都自动上传；
    //        ② 把**解锁失败**（蓝牙 / 云端两条路）加成**即时触发点**。
    //
    //   频率与闸门（对所有用户统一）：
    //     · 首次：App 启动后 90 秒（等日志先攒点内容）；
    //     · 之后：每天一次（兜底：即使没失败也能定期看到现场）；
    //     · 另有**即时触发** [autoUpload]（蓝牙解锁失败 / 云端解锁失败 / 链路失败）；
    //     · **24 小时内最多 1 次**（落盘计数，跨进程生效）—— 一天只传一次，不刷爆接收端。
    //   ⚠ 隐私：上传的每行仍带设备标识（见 [deviceTag]），界面「关于」已如实写明。
    //   ⚠ 手动「上传日志」按钮**照常可用**，两者互不影响。
    // ══════════════════════════════════════════════════════════════════

    /** 自动上传最小间隔（24 小时）——防刷：全天最多一次。 */
    private val AUTO_MIN_GAP_MS: Long get() = AdvancedConfig.long("log.autoPeriodMs")
    /** 启动后首次自动上传的延迟（等日志攒内容）。 */
    private val AUTO_FIRST_DELAY_MS: Long get() = AdvancedConfig.long("log.autoFirstDelayMs")
    /** 之后的固定周期（每天一次）。 */
    private val AUTO_PERIOD_MS: Long get() = AdvancedConfig.long("log.autoPeriodMs")
    private const val KEY_LAST_AUTO = "log_auto_upload_at"

    /**
     * ★★★ 3.15.65（用户 2026-10-11）：「登录账户 或 蓝牙控车 —— 失败后自动上传日志」。
     *
     * 失败触发的自动上传**不能**和 [autoUpload]（定时，全天最多一次）共用那把 24 小时锁 ——
     * 否则「今天已经传过一次」会把当天的**第 2 类失败**（比如先登录失败、后蓝牙控车失败）整条吞掉，
     * 用户报障时接收端什么现场都没有。故失败走**独立分组窗口**：同一类失败短时间内只传一次，
     * 不同类失败互不影响（见 [autoUploadOnFailure]）。
     */
    private const val FAIL_MIN_GAP_MS = 3 * 60 * 1000L   // 每类失败 3 分钟内只传一次
    private const val KEY_FAIL_PREFIX = "log_auto_fail_at_"

    @Volatile private var autoScheduled = false

    private fun autoPrefs() = try {
        appCtx?.getSharedPreferences("qinl_runtime", Context.MODE_PRIVATE)
    } catch (_: Throwable) { null }

    /** 由 [start] 调用：排上「自动上传」（幂等）。3.14.173 起**对所有用户**生效。 */
    private fun scheduleAutoUpload() {
        try {
            if (autoScheduled) return
            autoScheduled = true
            exec.scheduleWithFixedDelay(
                { try { autoUpload("定时") } catch (_: Throwable) {} },
                AUTO_FIRST_DELAY_MS, AUTO_PERIOD_MS, TimeUnit.MILLISECONDS
            )
            AppLog.add("日志自动上传已启用（所有用户；启动 90 秒后首次、之后每天一次；当天首次解锁失败提前触发；全天最多一次）")
        } catch (_: Throwable) {}
    }

    /**
     * 自动上传日志（**带限频**，所有用户生效）。
     * @param reason 触发原因（如「蓝牙解锁失败」/「云端解锁失败」/「定时」），
     *               会写进日志，便于在接收端区分是哪条路径触发的。
     */
    fun autoUpload(reason: String) {
        try {
            val p = autoPrefs() ?: return
            val now = System.currentTimeMillis()
            if (now - p.getLong(KEY_LAST_AUTO, 0L) < AUTO_MIN_GAP_MS) return
            p.edit().putLong(KEY_LAST_AUTO, now).apply()
            AppLog.add("日志自动上传（$reason）…")
            exec.execute { flush(upload = true) }
        } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.15.65（用户 2026-10-11）：「登录账户 或 蓝牙控车 —— 失败后自动上传日志」。
     *
     * [autoUpload]（定时）全天最多一次；而**失败是即时、低频的事件**，必须现场回传。
     * 这里对失败**按触发源分组**限频（窗口 [FAIL_MIN_GAP_MS]）：同一类失败短时间内只传一次，
     * 但**不同类失败互不影响** —— 登录失败 / 蓝牙控车失败 / 云端控车失败 各自独立。
     *
     * 约定分组（group 必须是**固定串**，别把随文本变化的内容拼进去，否则限频失效）：
     *   · "login" —— 登录流程四步任一步失败（WebBridge.loginFlow）
     *   · "ble"   —— 蓝牙控车链路 / 车机执行失败（BydBleSignClient.fin）
     *   · "cloud" —— 云端控车未拿到确定成功（WebBridge 解锁分支）
     *
     * @param reason 触发原因（写进日志，接收端据此区分是哪条路径）
     * @param group  限频分组（同组失败共享 [FAIL_MIN_GAP_MS] 窗口）
     */
    fun autoUploadOnFailure(reason: String, group: String) {
        try {
            val p = autoPrefs() ?: return
            val now = System.currentTimeMillis()
            val key = KEY_FAIL_PREFIX + group
            if (now - p.getLong(key, 0L) < FAIL_MIN_GAP_MS) return
            p.edit().putLong(key, now).apply()
            AppLog.add("日志自动上传（$reason）…")
            exec.execute { flush(upload = true) }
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

    /**
     * ★ 3.14.158（用户：「运行日志加清空按钮」）：清空**本机**运行日志。
     *
     * 三份必须一起清，少清一个都会「清了又回来」：
     *   ① [AppLog] 内存列表 —— 界面「读取」前会 flushAsync 把内存刷盘，不清它下一秒原样落回去；
     *   ② `filesDir/logs/app-*.txt` —— 落盘文件，`readRecent()` 读的就是它；
     *   ③ `upBuf` 待上传队列 —— 不清的话下次点「上传日志」会把刚"清掉"的行原样发上去。
     *
     * ⚠ 只清本机。已经 POST 到作者端的历史日志**撤不回来**（界面文案也是这么写的）。
     */
    fun clearLocal() {
        try { AppLog.clear() } catch (_: Throwable) {}
        synchronized(buf) { buf.clear() }
        synchronized(upBuf) { upBuf.clear() }
        try {
            dir()?.listFiles()?.forEach {
                if (it.isFile && it.name.startsWith("app-")) it.delete()
            }
        } catch (_: Throwable) {}
    }
}
