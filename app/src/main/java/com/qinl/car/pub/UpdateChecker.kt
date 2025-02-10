package com.qinl.car.pub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 自动检测更新 —— 3.14.155（用户 2026-10-07：「加入自动检测更新 每次版本更新需要我通过
 * 你才能下发更新通知 并且要带更新内容 不强制」）。
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * 用户那四条要求，逐条落地：
 *
 *   ① **自动检测** —— App 启动后 15 秒自动查一次；每次回到前台也会查（内部按 24 小时节流，
 *      打开 App 再勤也不会反复去打作者服务器）。设置页另有「检查更新」按钮随时手动查。
 *
 *   ② **"每次版本更新需要我通过，才能下发更新通知"** —— 发布闸门放在**服务端**：
 *      清单来源 = 作者自己的接收端（与「上传日志」同一台机器、同一个 token）
 *          GET <日志地址>/update  →  原样返回同目录下的 update.json
 *      **没有这个文件 = 404 = 所有 App 一律不提示。**
 *      所以：作者把 update.json 放上去 = 放行；改它 = 换文案/换链接；删掉它 = 撤回。
 *      ★ 全程**不用重新编译 App** —— 这道闸门就是你手里的开关。
 *
 *   ③ **要带更新内容** —— update.json 里的 `changelog` 原样透传到界面（按行渲染）。
 *
 *   ④ **不强制** —— 「稍后再说」会把该版本号记在本机，之后**不再自动弹**；
 *      App 不会因为版本旧就禁用任何功能。设置页永远留着入口，用户随时能自己去看。
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * 清单格式（UTF-8 JSON，作者手写即可）：
 *
 *   {
 *     "enabled": true,                    // 可省，缺省 true；false = 文件在但不提示
 *     "versionCode": 257,                 // ★ 必须比用户本机大才提示
 *     "versionName": "3.14.155",
 *     "changelog": "· 修复主动锁车…\n· 新增检测更新",   // 换行分条，界面按行渲染
 *     "apkUrl": "https://…/qinl-car-pub-3.14.155-release.apk"   // 「立即更新」打开它
 *   }
 *
 * ⚠ 网络前提与「上传日志」完全一致：作者端走家庭 IPv6 + DDNS，
 *   **只有手机自己拿到 IPv6 时才连得上**（4G/5G 一般有；纯 IPv4 的 WiFi 连不上）。
 *   连不上时本模块**静默当作"没有更新"**，绝不弹错、绝不影响任何其它功能。
 */
object UpdateChecker {

    private const val PREFS = "qinl_runtime"        // 与 ActionFeedback 同一份（非敏感数据）
    private const val K_IGNORED_VC = "update_ignored_vc"
    private const val K_LAST_CHECK = "update_last_check"
    /* ★★★ 3.15.56（用户 2026-10-11「更新完之后就不显示更新公告。用户好多都不懂了」）：
       本版更新公告**自动提示过的版本号** —— 自动检查只要弹过一次（不管用户点没点按钮），
       之后不再重复弹，避免每次开 App 都来一遍把用户烦到。
       ≠ K_IGNORED_VC（那是"用户点过稍后再说"）；本键是"系统已提示过"。
       手动「检查更新」不受此约束（用户主动问，照常给结果 + 可再看弹层）。 */
    private const val K_SHOWN_VC = "update_shown_vc"

    /** 自动检查的最小间隔：24 小时 */
    private const val AUTO_INTERVAL_MS = 24 * 60 * 60 * 1000L

    /**
     * ★★★ 3.26.58（用户 2026-11-25「以后不强制更新」）：
     * **强制提醒永久下线 —— 99999 = 大于一切存量版本号 ⇒ forceBand 恒 false。**
     *
     * 历史：3.26.00/3.26.01 曾把这里设为 0 —— 当时车况订阅默认值与准入条件大改
     * （默认关 / 车速门槛收 1 / 判不出不进通道），旧用户升上来会以旧预期解释新行为，
     * 所以全量强制升级。那个迁移窗口已过，恢复「只提醒不强制」的原始口径。
     *
     * ## 口径
     *   `forceBand = curVc >= 99999 && …` 恒 false ⇒
     *   · 回包 force=false，前端不再隐藏「稍后再说」、不再换强制标题；
     *   · ignoredVc / shownVc 两个节流恢复正常生效（自动提示过就不再弹）。
     *
     * ## 以后想再开强制（ Hopefully 不会再有 ）
     *   把这里改成一个**小于最旧存量版本**的数（比如 0）即可；不要删判断本身 ——
     *   删掉后 `curVc >= 0` 恒成立，等于永久强制，跑偏方向正好相反。
     */
    private const val FORCE_UPDATE_FROM_VC = 99999

    private const val CH_ID = "qinl_update"
    private const val NOTIF_ID = 8101
    private const val REQ_CODE = 8102

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "UpdateChecker").apply { isDaemon = true }
    }

    // ───────────────────────── 本机版本 ─────────────────────────

    @Suppress("DEPRECATION")
    private fun pkgInfo(ctx: Context) = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    } catch (_: Throwable) {
        null
    }

    fun currentVersionCode(ctx: Context): Int = pkgInfo(ctx)?.versionCode ?: 0
    fun currentVersionName(ctx: Context): String = pkgInfo(ctx)?.versionName ?: "?"

    // ───────────────────────── 记忆（本机） ─────────────────────────

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ignoredVc(ctx: Context): Int =
        try { prefs(ctx).getInt(K_IGNORED_VC, 0) } catch (_: Throwable) { 0 }

    /** 「稍后再说」：记下这个版本号，之后不再**自动**打扰（手动检查仍看得到） */
    fun ignore(ctx: Context, vc: Int) {
        try { prefs(ctx).edit().putInt(K_IGNORED_VC, vc).apply() } catch (_: Throwable) {}
    }

    private fun shownVc(ctx: Context): Int =
        try { prefs(ctx).getInt(K_SHOWN_VC, 0) } catch (_: Throwable) { 0 }

    /** 自动提示过某版本的更新公告 → 记下，之后同版本不再自动弹（见 K_SHOWN_VC 注释） */
    private fun markShown(ctx: Context, vc: Int) {
        try { prefs(ctx).edit().putInt(K_SHOWN_VC, vc).apply() } catch (_: Throwable) {}
    }

    // ───────────────────────── 地址 ─────────────────────────

    /**
     * ★★★ 3.15.64（用户 2026-10-11）：更新清单改走**腾讯云轻量服务器自建 relay**
     * ——独立于家用 IPv6 通道、IPv4+IPv6 全覆盖、固定公网地址、systemd 常驻。
     * 演进：最初从日志地址派生（作者家庭 IPv6 DDNS）——纯 IPv4 的 WiFi 连不上；
     *       3.15.63 试过腾讯云 COS 静态托管，但 COS 禁止默认域名分发 APK（403）；
     *       3.15.64 定为云服务器（与日志同源），走 /update 路由。
     * 地址固定写死；若拉不到，再回退日志地址派生地址。
     */
    private const val UPDATE_BASE = "http://YOUR_SERVER_IP/YOUR_RELAY_TOKEN"

    /** 依次尝试的清单地址：云服务器（主）→ 日志地址派生（备） */
    private fun updateUrls(): List<String> {
        val out = LinkedHashSet<String>()
        if (UPDATE_BASE.isNotBlank()) out.add("$UPDATE_BASE/update")
        try {
            val base = LogUploader.logHost().trim().trimEnd('/')
            if (base.isNotEmpty()) {
                val b = if (base.endsWith("/log")) base.dropLast(4) else base
                out.add("$b/update")
            }
        } catch (_: Throwable) {}
        return out.toList()
    }

    private fun fetchJson(url: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != 200) return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (text.isBlank()) null else JSONObject(text)
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    // ───────────────────────── 主流程 ─────────────────────────

    /**
     * 检查更新（异步，**回调在后台线程**；调用方若要更新 UI 请自行切主线程）。
     *
     * @param manual true = 用户主动点「检查更新」：不受 24 小时节流、也不受"已忽略"影响，
     *               并且一定会回调（含"已是最新"/"连不上"这类明确结论）。
     *               false = 自动检查：受节流与"已忽略"约束，**条件不满足时直接不回调**。
     * @param cb 结果 JSON（见下方注释）
     */
    /**
     * ★ 3.21.37：加 [force] —— 「每天 6:00 / 19:00 定时检查」必须能绕过 24 小时节流，
     *   否则晚上 7 点那次永远被早上 6 点那次挡掉（两次间隔只有 13 小时）。
     *   force 只影响节流判断，其余按「自动检查」处理（同版本不会重复打扰）。
     */
    fun check(ctx: Context, manual: Boolean, force: Boolean = false, cb: (JSONObject) -> Unit) {
        val app = ctx.applicationContext
        val curVc = currentVersionCode(app)
        val curVn = currentVersionName(app)

        val now = System.currentTimeMillis()
        if (!manual && !force) {
            // 自动检查的节流：24 小时内查过就不再查（失败也计时 —— 网络差时别每开一次 App 都打）
            val last = try { prefs(app).getLong(K_LAST_CHECK, 0L) } catch (_: Throwable) { 0L }
            if (now - last < AUTO_INTERVAL_MS) return
        }
        try { prefs(app).edit().putLong(K_LAST_CHECK, now).apply() } catch (_: Throwable) {}

        val urls = updateUrls()
        if (urls.isEmpty()) {
            if (manual) cb(JSONObject().put("has", false).put("cur", curVn).put("err", "更新地址未配置"))
            return
        }

        try {
            exec.execute {
                var obj: JSONObject? = null
                /* ★ 3.21.80（用户「服务器更新老是不稳定」）：服务端排查无故障（YOUR_SERVER_IP
                   负载 0.08、本机回环 1.3ms、无入侵痕迹），服务端日志里的失败全是
                   「客户端中途断流」（弱网/基站切换）⇒ 弱网下单次握手常超时。
                   改成两轮轮询：所有地址各试一遍，全失败再补一轮；自动检查有 24h 节流，
                   多一轮不会造成请求风暴。 */
                for (round in 0 until 2) {
                    for (u in urls) { obj = fetchJson(u); if (obj != null) break }
                    if (obj != null) break
                }
                val out = JSONObject()
                when {
                    obj == null -> {
                        // ★ 404（作者没放清单）与"网络连不上"在这里是同一结果 —— 一律不提示。
                        //   只有用户手动点时，才如实告诉他一个原因。
                        out.put("has", false).put("cur", curVn)
                        if (manual) out.put("err", "没有取到更新信息（作者尚未发布新版本，或当前网络连不上更新服务器）")
                    }

                    !obj.optBoolean("enabled", true) -> {
                        out.put("has", false).put("cur", curVn)
                        if (manual) out.put("err", "作者暂未开放这一版更新")
                    }

                    else -> {
                        val vc = obj.optInt("versionCode", 0)
                        val vn = obj.optString("versionName", "").ifBlank { "#$vc" }
                        /* ★★★ 3.26.00/3.26.01 曾全量强制提醒（当时车况订阅默认值大改）。
                           ★★★ 3.26.58（用户 2026-11-25「以后不强制更新」）：强制提醒下线，
                           FORCE_UPDATE_FROM_VC = 99999 ⇒ forceBand 恒 false ——
                           任何旧版本用户都只提醒不强制；ignoredVc / shownVc 节流恢复生效。
                           force 字段照常下发（恒 false），前端不再据此渲染强制口径。 */
                        val forceBand = curVc >= FORCE_UPDATE_FROM_VC && curVc < vc
                        if (vc <= curVc) {
                            out.put("has", false).put("cur", curVn).put("curVc", curVc)
                            /* ★★★ 3.24.23（用户 2026-11-18 截图：更新日志卡片点「夸克网盘」弹
                               「这个网盘还没给链接，换另一个试试」）：
                               已是最新版本时也把两个网盘链接带出去 —— `has` 仍然是 false
                               （不会弹更新框、不会发通知），只是让「更新日志 → 安装包」
                               那两个按钮在"我已经是最新了、就想重下一份"时也能点开。
                               以前这两个字段只在 has=true 的分支里塞，导致这个按钮
                               在最新版本上必然点不动。 */
                            out.put("apkUrl", obj.optString("apkUrl", ""))
                                .put("apkUrlXl", obj.optString("apkUrlXl", ""))
                            if (manual) out.put("err", "已是最新版本（$curVn）")
                        } else if (!manual && !forceBand && vc == ignoredVc(app)) {
                            // 用户点过「稍后」—— 自动检查就闭嘴；手动检查照样能看到
                            /* ★ 3.26.00：`forceBand` 时**不吃这条豁免** —— 3.24.93~最新 这一段
                               必须每开一次 App 都提醒到，直到真的装上新版。 */
                            out.put("has", false).put("cur", curVn).put("curVc", curVc).put("ignored", true)
                        } else if (!manual && !forceBand && vc == shownVc(app)) {
                            // ★ 3.15.56：这一版的更新公告**已经自动提示过一次** → 不再重复弹。
                            //   （手动检查不受此约束 —— 用户主动问，就必须给结果。）
                            // ★ 3.26.00：同上，`forceBand` 也不吃这一条。
                            out.put("has", false).put("cur", curVn).put("curVc", curVc).put("ignored", true)
                        } else {
                            out.put("has", true)
                                .put("versionCode", vc)
                                .put("versionName", vn)
                                .put("changelog", obj.optString("changelog", ""))
                                .put("apkUrl", obj.optString("apkUrl", ""))
                                // ★ 3.24.12：迅雷网盘渠道（与夸克并列）。空串 = 该渠道未提供，
                                //   前端据此隐藏按钮，不做任何兜底猜测。
                                .put("apkUrlXl", obj.optString("apkUrlXl", ""))
                                .put("cur", curVn)
                                /* ★ 3.26.00：前端要做两件事 ——
                                   ① `force=true` ⇒ 隐藏「稍后再说」、换成强制口径的提示；
                                   ② `curVc` 让它能在日志/诊断里对上下限。 */
                                .put("curVc", curVc)
                                .put("force", forceBand)
                            maybeNotify(app, out)
                            // ★ 3.15.56：自动检查弹过一次就记下 —— 同版本之后不再自动弹，
                            //   不再每次开 App 都来一遍（装好新版本后 vc<=curVc 本就不弹）。
                            if (!manual) markShown(app, vc)
                        }
                    }
                }
                cb(out)
            }
        } catch (_: Throwable) {
            if (manual) cb(JSONObject().put("has", false).put("cur", curVn).put("err", "检查更新失败"))
        }
    }

    /** 打开下载页（系统浏览器 / 应用商店）—— 不加任何额外权限，也不做静默安装 */
    fun openDownload(ctx: Context, url: String): Boolean = try {
        val u = url.trim()
        if (u.isEmpty()) false else {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(u)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        }
    } catch (_: Throwable) {
        false
    }

    // ───────────────────────── 通知 ─────────────────────────

    /**
     * 有新版本时顺手发一条通知 —— 用户没打开 App 也看得到（非强制，划掉即可）。
     * 与「控车动作反馈」分开一条渠道：用户可以在系统设置里单独关掉更新提醒。
     */
    private fun maybeNotify(ctx: Context, info: JSONObject) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel(CH_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CH_ID, "版本更新", NotificationManager.IMPORTANCE_DEFAULT).apply {
                            description = "有新版本时提醒一次（不强制更新，可随时忽略）"
                            setShowBadge(true)
                        }
                    )
                }
            }
            // Android 13+ 通知权限没给就不发（启动时会请求；不给也不崩）
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return

            val vn = info.optString("versionName", "")
            val chg = info.optString("changelog", "").trim()
            val pi = PendingIntent.getActivity(
                ctx, REQ_CODE,
                Intent(ctx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("openUpdate", true)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val text = "点开查看更新内容（不强制更新）"
            val n: Notification = NotificationCompat.Builder(ctx, CH_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("BYD 控车有新版本 $vn")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(if (chg.isBlank()) text else chg))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (_: Throwable) {
        }
    }
}
