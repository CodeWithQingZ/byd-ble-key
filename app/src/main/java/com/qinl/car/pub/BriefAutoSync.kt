package com.qinl.car.pub

import android.content.Context
import com.qinl.car.pub.cloud.CloudRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ★★★ 3.26.141+（2026-12-08 用户）——**后台自动取车况落盘**（桌面卡片时间不再停在旧值）。
 *
 * ══ 为什么需要这个文件 ══
 *   桌面卡片只读 `qinl_runtime/last_brief` 缓存渲染，自己不联网（见 README 代码组织约定）。
 *   卡片上那个 HH:mm 取的是 `last_brief_at` = **缓存落盘时刻**。以前缓存只在三种情况更新：
 *     ① 点开 App 强制刷新；② 点卡片刷新钮；③ 控车完成复核。
 *   人离开车、又不点开 App 时，这三样都不会发生 ⇒ 车况缓存不动 ⇒ 卡片时间停在几小时前。
 *
 *   官方 App 有一条 `AlarmManager` 精确定时取数的通道（见 wb-skills/BYDOFFICIAL_WIDGET_REVERSE.md）。
 *   本文件就是对齐这条：**在 App 侧（不是 widget 侧）定时取一趟车况并落盘**；
 *   落盘走 [BleBriefSink.publishCloud] —— 它已经包办了「写盘 → 推卡片 → 刷通知」，
 *   widget 无需任何改动，时间自然往前走。
 *
 * ══ 两个触发源 ══
 *   1. [onHeartbeatTick] —— 挂在 `BleScanService` 心跳（2~3 分钟一拍），按间隔节流后取一趟；
 *   2. [onNetworkRestored] —— 网络恢复（WiFi 连上 / 移动数据回来）时立刻取一趟。
 *
 * ══ 省电 + 防打扰（务必保持）══
 *   · ★ 不唤醒车机：后台取数传 `wake=false`（经 CloudRoute→BydLocal），从根上短路 BydCar.awake()
 *     —— 光 force=false 不够：它只把唤醒地板放宽到 5min，后台 15min 一拍必然越过，
 *     车休眠时仍会每 15min 被叫醒一次。唤醒车是耗电+扰民大头，只留给用户主动刷新；
 *   · ★ 缓存新鲜就跳过：last_brief_at 距现在不到 [FRESH_SKIP_MS] 就一次网络都不打，
 *     避免刚点开 App / 刚控车刷过、心跳又重复打云；
 *   · 最小间隔节流：默认 [MIN_GAP_MS]，避免每次心跳都打云、撞 code=224 限频；
 *   · 空壳 / stale 不落：[publishCloud] 自带判断，不拿"云端没上报"盖掉好数据；
 *   · 无凭据静默跳过：账户 / 扫码都没有就不发请求；
 *   · 全局互斥：上一趟没回来不重复发；硬超时防挂死；
 *   · 只在有桌面卡片时取数：没放卡片就不花这份流量和电（与亮屏刷新同口径）。
 *
 *   心跳本身是 60s 固定一拍（[BleScanService.kt] HEARTBEAT_INTERVAL_MS），
 *   Doze 下被系统 Alarm 批处理延迟 —— 天然省电，15min 节流只是再压一层。
 */
object BriefAutoSync {

    /** 两次自动刷新的最小间隔（毫秒）—— 默认 15 分钟。
     *  比官方 30 分钟系统兜底积极，但远低于限频阈值，且心跳 60s 一拍，够用。 */
    private const val MIN_GAP_MS = 15 * 60 * 1000L

    /** 网络恢复这条路的独立节流（比定时短）—— 1 分钟。
     *  防止 WiFi 抖动 / 网络反复可用导致短时间连打云端。 */
    private const val NET_GAP_MS = 60 * 1000L

    /** ★ 省电：缓存新鲜度闸。车况刚落过盘（用户刚开 App / 刚控车）就跳过，不重复打云。
     *  比 widget 亮屏刷新的 60s 闸放宽到 5min，避免定时/网络恢复/前台刷新三者叠加。 */
    private const val FRESH_SKIP_MS = 5 * 60 * 1000L

    /** 失败后的短退避（回退 lastAt 用）：网络瞬时故障 2 分钟后即可重试，不再干等 15 分钟。 */
    private const val RETRY_GAP_MS = 2 * 60 * 1000L

    /** 单趟云端取数的硬超时 */
    private const val FETCH_TIMEOUT_MS = 25 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var running = false
    @Volatile private var lastAt = 0L
    /** 诊断日志节流：5min 最多一条，避免被跳过分支刷屏。 */
    @Volatile private var lastDiagAt = 0L

    /**
     * 心跳驱动：每 [MIN_GAP_MS] 取一趟。
     * 由 `BleScanService` 心跳每拍调用；内部自行节流，调用方无需判断。
     */
    fun onHeartbeatTick(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastAt < MIN_GAP_MS) return
        diag("心跳到点：lastAt 距今 ${(now - lastAt) / 1000}s，进入 trigger")
        trigger(ctx, "心跳定时", MIN_GAP_MS)
    }

    /** 诊断日志（5min 节流，防刷屏）—— 让"为什么没刷"在诊断包里可查。 */
    private fun diag(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastDiagAt < 5 * 60 * 1000L) return
        lastDiagAt = now
        log("[诊断] $msg")
    }

    /**
     * 网络恢复驱动：立刻取一趟（独立 1 分钟节流，不受 15 分钟定时节流影响）。
     * 由 `QinlApp` 的 ConnectivityManager.NetworkCallback.onAvailable 调用。
     */
    fun onNetworkRestored(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastAt < NET_GAP_MS) return
        trigger(ctx, "网络恢复", NET_GAP_MS)
    }

    /**
     * ★ 3.26.141+（对齐官方 WIDGET_ALARM_NOTIFY）：独立闹钟驱动。
     *   由 [com.qinl.car.pub.BriefSyncAlarm] 每 15 分钟广播触发 —— **不依赖 BleScanService 心跳**。
     *   诊断包 2121 实证：休眠态 + MIUI 保活下服务心跳 50 分钟一次都没到，
     *   只挂心跳的自动刷新等于没有。这条独立闹钟是取数链路的可靠兜底。
     *   仍复用 [trigger] 的全部前置闸（新鲜度/卡片/凭据/互斥），不额外耗电。
     */
    fun onAlarm(ctx: Context) {
        trigger(ctx, "定时闹钟", MIN_GAP_MS)
    }

    private fun trigger(ctx: Context, reason: String, gapMs: Long) {
        if (running) return
        val app = ctx.applicationContext ?: ctx

        // ★ 省电① 缓存新鲜就跳过：车况刚落过盘（开 App / 控车 / 上一趟自动刷过），
        //   一次网络往返都不打 —— 与 widget 亮屏刷新同口径，只是放宽到 5 分钟。
        val freshAt = try {
            app.getSharedPreferences("qinl_runtime", android.content.Context.MODE_PRIVATE)
                .getLong("last_brief_at", 0L)
        } catch (_: Throwable) { 0L }
        if (freshAt > 0L && System.currentTimeMillis() - freshAt < FRESH_SKIP_MS) {
            diag("新鲜度闸：last_brief_at 距今 ${(System.currentTimeMillis() - freshAt) / 1000}s < 5min，跳过")
            return
        }

        // 没放桌面卡片就不花流量/电（与亮屏刷新同口径）。
        // ★ 3.26.141+ 修复：必须查全部 4 种组件 —— 之前只查 CarWidgetProvider(4×2)，
        //   用户放 4×3 / 4×1 / 1×1 时这里恒为 false → 自动刷新一次都不触发（卡片时间停旧值）。
        val placed = try {
            val mgr = android.appwidget.AppWidgetManager.getInstance(app)
            mgr != null && arrayOf(
                com.qinl.car.pub.widget.CarWidgetProvider::class.java,
                com.qinl.car.pub.widget.CarWidgetProvider4x3::class.java,
                com.qinl.car.pub.widget.CarWidgetProvider4x1::class.java,
                com.qinl.car.pub.widget.CarWidgetProvider1x1::class.java,
            ).any { cls ->
                try {
                    mgr.getAppWidgetIds(android.content.ComponentName(app, cls))?.isNotEmpty() == true
                } catch (_: Throwable) { false }
            }
        } catch (_: Throwable) { false }
        if (!placed) {
            diag("没放桌面卡片（4 种组件全查为空），跳过")
            return
        }
        // 无凭据静默跳过
        val hasAny = try {
            CloudRoute.hasAccount() || com.qinl.car.pub.cloud.WatchCloud.hasSession()
        } catch (_: Throwable) { false }
        if (!hasAny) {
            diag("无账户/扫码凭据，跳过")
            return
        }
        diag("前置闸全过 → 发起云端取数（wake=false）")

        if (!running) {
            running = true
            lastAt = System.currentTimeMillis()   // 先占位，防并发；失败时下面回退成短退避
        }
        scope.launch {
            var success = false
            try {
                // ★ 省电② wake=false：后台静默取数，从根上短路 BydCar.awake() 唤醒车机。
                //   force=false 只放宽地板到 5min 挡不住 15min 周期，必须 wake=false 才彻底不唤醒；
                //   取不到就跳过，绝不为刷个时间叫醒车（耗电+扰民大头）。
                val map = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    CloudRoute.brief(force = false, wake = false)
                }
                if (map.isNullOrEmpty()) {
                    log("自动刷新（$reason）：云端无车况，跳过")
                    record(app, "云端无车况", "取到的车况为空，未落盘；多半是车机未上报新快照")
                    return@launch
                }
                val at = System.currentTimeMillis()
                val brief = BleBriefSink.mapToJson(map)
                success = BleBriefSink.publishCloud(app, brief, at)
                val msg = if (success) "已落盘并推卡片" else "空壳/stale，未落盘"
                log("自动刷新（$reason）：$msg")
                if (success) record(app, "成功", "已落盘并推卡片（$reason）")
                else record(app, "空壳/stale 未落盘", "车况为空壳或被判过期，保留上次好数据")
            } catch (t: Throwable) {
                val raw = t.message ?: t.javaClass.simpleName
                val (kind, human) = classify(t, raw)
                log("自动刷新（$reason）失败：$human")
                record(app, kind, human)
            } finally {
                // ★ 失败回退：网络瞬间故障（DNS/网络繁忙）时别把 lastAt 占死 15 分钟，
                //   改成 2 分钟短退避，下次心跳就能重试 —— 但仍有节流，不会打爆云端。
                if (!success) lastAt = System.currentTimeMillis() - (MIN_GAP_MS - RETRY_GAP_MS)
                running = false
            }
        }
    }

    /**
     * 注册**默认网络**恢复监听（WiFi + 移动数据都覆盖）。
     * 由 `QinlApp.onCreate` 调一次；监听对象由本文件自持，QinlApp 无需持有的引用。
     * 只在"从无网到有网"的那一刻触发（用 available 标志去重），网络抖动不刷。
     */
    fun installNetworkObserver(ctx: Context) {
        try {
            val app = ctx.applicationContext ?: ctx
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return
            // 只关心"有网"能力的默认网络，WiFi / 蜂窝都算
            val req = android.net.NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                // ★ 用 INIT 态区分"注册时本来就有网"与"真·从无网恢复"：
                //   Android 会在 registerDefaultNetworkCallback 时**立即**回调一次当前网络，
                //   那不算"恢复"。只有先 onLost 过（或显式经历无网）再 onAvailable 才算。
                @Volatile private var everLost = false
                override fun onAvailable(network: android.net.Network) {
                    if (everLost) {
                        everLost = false
                        onNetworkRestored(app)
                    }
                }
                override fun onLost(network: android.net.Network) {
                    everLost = true
                }
            })
        } catch (_: Throwable) {}
    }

    /**
     * ★ 3.26.141+（对齐官方 NetworkErrorInfo）：失败原因分类 —— 把技术异常翻成"为什么没刷"。
     *  只为诊断包落盘用，不展示到卡片（后台静默刷新失败绝不打扰用户，这是与官方 getWidgetErrorInfo
     *  显示错误态的关键区别：官方是前台可见，我们是后台静默，只在诊断包可查）。
     */
    private fun classify(t: Throwable, raw: String): Pair<String, String> {
        val lower = raw.lowercase()
        // 网络层：DNS 解析失败（这次诊断包 20:19 命中的就是这类）
        if (lower.contains("unable to resolve host") || lower.contains("unknownhost") ||
            lower.contains("resolve host")) {
            return "DNS 解析失败" to "域名解析失败（手机 DNS/WiFi 问题），车机/账号无恙，网络恢复会自动重试"
        }
        if (lower.contains("timeout") || lower.contains("timed out") ||
            lower.contains("failed to connect") || lower.contains("network is unreachable")) {
            return "网络不通" to "网络连接超时/不可达（手机网络问题），网络恢复会自动重试"
        }
        // 业务层：复用 WebBridge.bydFriendly 已确立的码语义（2/224/226 笼统繁忙、22/1002 登录态失效）
        val code = (t as? com.qinl.car.pub.byd.BydException)?.code
            ?: Regex("code=(\\d+)").find(raw)?.groupValues?.get(1)
        if (code in setOf("2", "224", "226")) {
            return "云端繁忙($code)" to "云端返回 code=$code（繁忙/太频繁），已自动短退避，不密集重试"
        }
        if (code in setOf("22", "1002", "1005", "1010")) {
            return "登录态失效($code)" to "账号登录态失效，需重新登录/扫码授权；这类失败重试无用"
        }
        return "其他(${t.javaClass.simpleName})" to raw.take(120)
    }

    /**
     * 把每次自动刷新的结果分类 + 原因 + 连续失败次数落盘到 qinl_runtime，
     * 供 DiagExport 快照段直接展示——下次诊断包一眼看出"上次为什么没刷、失败几次"。
     * 成功即清零失败计数。异步 apply、无异常外泄。
     */
    private fun record(app: Context, kind: String, detail: String) {
        try {
            val p = app.getSharedPreferences("qinl_runtime", android.content.Context.MODE_PRIVATE)
            val streak = if (kind == "成功") 0 else p.getInt("auto_refresh_fail_streak", 0) + 1
            p.edit()
                .putString("auto_refresh_last_kind", kind)
                .putString("auto_refresh_last_detail", detail)
                .putLong("auto_refresh_last_at", System.currentTimeMillis())
                .putInt("auto_refresh_fail_streak", streak)
                .apply()
        } catch (_: Throwable) {}
    }

    /** 供诊断包读取：上次自动刷新结果的可读摘要（对齐官方"错误可查"）。 */
    fun statusText(ctx: Context): String {
        val p = try {
            ctx.applicationContext.getSharedPreferences("qinl_runtime", android.content.Context.MODE_PRIVATE)
        } catch (_: Throwable) { return "（读取失败）" }
        val kind = p.getString("auto_refresh_last_kind", null) ?: return "从未自动刷新过"
        val detail = p.getString("auto_refresh_last_detail", "") ?: ""
        val at = p.getLong("auto_refresh_last_at", 0L)
        val streak = p.getInt("auto_refresh_fail_streak", 0)
        val ago = if (at > 0L) "${(System.currentTimeMillis() - at) / 60_000} 分钟前" else "未知时间"
        return if (kind == "成功") {
            "成功（$ago）"
        } else {
            "上次失败[$kind] $ago · 连续失败 $streak 次\n$detail"
        }
    }

    private fun log(msg: String) {
        try { AppLog.add("[自动刷新] $msg") } catch (_: Throwable) {}
    }
}
