package com.qinl.car.pub

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * ★★★ 2026-12-02 车辆位置拉取调度器
 *
 * 详细设计见 /workspace/位置拉取与距离判断-详细设计.md。
 *
 * 核心判据：距离 = 手机位置（本地实时）↔ 车位（云端缓存）。车停着时车位是常量 ——
 * 拉云端车位的唯一正当理由是「车可能挪位了」。所以**事件驱动，不按时间轮询**。
 *
 * 三条铁律：
 *   1. fail-open：任何失败都不抑制采集（不写 outside=true、不停 BLE）；
 *   2. 逐级门禁：WiFi 抑制中 / 采到车 / 并发中 / 无 token / 冷却未到 → 直接跳过，不发请求；
 *   3. 异步旁支：拉取结果只更新缓存 + 推界面，不进入采集决策的关键路径。
 *
 * 触发来源：
 *   P0 冷启动 / WiFi 抑制解除；P1 GMS 围栏 ENTER/EXIT；
 *   P2 进页面 / 回前台（仅边界区 + 冷却）；P3 极长保底（6~12h）。
 */
object LocationScheduler {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** 并发重入标志（内存态）。 */
    @Volatile private var pulling = false

    /** 上次成功拉取的本机时刻（毫秒），用于 P2/P3 冷却判断。 */
    @Volatile private var lastFetchWallMs = 0L

    /** 触发原因常量。 */
    const val R_COLD = "冷启动"
    const val R_WIFI_RESUME = "WiFi抑制解除"
    const val R_GEOFENCE = "围栏进出"
    const val R_MANUAL = "手动同步"
    const val R_FOREGROUND = "回前台"
    const val R_PERIODIC = "1h兜底"
    const val R_DISPLACEMENT = "位移触发"

    /**
     * 拉取入口。所有触发（手动按钮 / 广播 / 前台）统一走这里。
     * @param force 手动同步=true 时忽略冷却门禁（用户主动要拉，尊重）；
     *              GMS 进出=false 时也强制（这是关键事件）。
     */
    fun pull(reason: String, force: Boolean = false) {
        val ctx = QinlApp.appContext ?: run {
            AppLog.add("[位置] 拉取跳过：$reason（无全局 Context）")
            return
        }
        // ── 前置门禁（任一命中则跳过，不发请求）──
        // 手动模式(force)跳过时给界面推一条 ok=false，避免按钮停在"正在同步…"
        fun skip(msg: String) {
            AppLog.add("[位置] 拉取跳过：$reason（$msg）")
            if (force) {
                com.qinl.car.pub.wui.WebBridge.pushVehicleLocation(
                    JSONObject().put("ok", false).put("msg", msg).put("reason", reason).toString()
                )
            }
        }
        if (pulling) { skip("并发中"); return }
        // ★ v1087：抑制解除类事件（WiFi 断开 / 围栏恢复）豁免三道门禁。
        //   原逻辑对"抑制刚解除"又判一次抑制态，自相矛盾：临界时刻 WiFi 状态回摆、
        //   信号迟滞(wifiRssiAbove+hold)或 3 秒缓存 race 都会让它再次返回 true，
        //   把这次恢复该做的车位刷新整条 skip —— 现场表现就是"抑制停了却没重新拉位置"。
        //   抑制是否解除已由 sync / 停扫复核确认，恢复后刷一次车位是幂等且无害的(fail-open)，
        //   不该被这道门禁再拦一次。
        // ★ v1089（grill 分支4）：位移 / 1h 兜底**不再豁免** WiFi 抑制中与采到车门禁——
        //   "算距离"零成本可频繁做，但"拉云端"是网络请求：WiFi 停采期车位不可能变、
        //   采到车时车位就在身边，这俩状态下拉一次纯属浪费且违背省电初衷。位移/兜底
        //   只豁免「冷却」一道（它们是低频触发，本就不该被 60s 冷却挡掉；兜底顺延到
        //   条件解除后的下一次心跳补拉）。
        val resumeExempt = reason == R_WIFI_RESUME || reason == R_GEOFENCE
        if (!force && !resumeExempt) {
            try {
                if (com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(ctx)) {
                    skip("WiFi 抑制中，采集已停"); return
                }
            } catch (_: Throwable) {}
        }
        // 采到车（近区）：BLE RSSI 是真相，拉了浪费。手动同步 / 抑制解除类除外。
        if (!force && !resumeExempt) {
            try {
                val seenAgo = com.qinl.car.pub.bluetooth.BleDirectSession.carSeenAgoMs(ctx)
                if (seenAgo in 0..120_000L) {
                    skip("${seenAgo/1000}s 前扫到车，在车边"); return
                }
            } catch (_: Throwable) {}
        }
        // 冷却：仅普通事件（回前台等）判；冷启动/围栏/WiFi恢复/位移/兜底/手动 不判
        if (!force && !resumeExempt && reason != R_COLD &&
            reason != R_PERIODIC && reason != R_DISPLACEMENT) {
            val cool = 60_000L.coerceAtLeast(GeoFence.fetchIntervalMs(ctx))
            if (System.currentTimeMillis() - lastFetchWallMs < cool) {
                skip("冷却中，间隔 ${cool/1000}s"); return
            }
        }

        pulling = true
        scope.launch {
            try {
                doPull(ctx, reason)
            } finally {
                pulling = false
            }
        }
    }

    /** 异步只读拉取 + 判挪位 + 推界面 + 失败退避，全程 fail-open。 */
    private suspend fun doPull(ctx: Context, reason: String) {
        try {
            val m = withContext(Dispatchers.IO) {
                // 优先 watch 域（实测可用），失败回退账号域
                try {
                    val r = com.qinl.car.pub.cloud.WatchCloud.gpsLocation()
                    if (!r.isNullOrEmpty() && (r["latitude"] != null || r["longitude"] != null)) r
                    else com.qinl.car.pub.byd.BydLocal.vehicleLocation()
                } catch (e: Throwable) {
                    AppLog.add("[位置] watch 域失败，回退账号域：" + (e.message ?: e.javaClass.simpleName).take(80))
                    com.qinl.car.pub.byd.BydLocal.vehicleLocation()
                }
            }
            val lat = num(m?.get("latitude")) ?: num(m?.get("lat"))
            val lng = num(m?.get("longitude")) ?: num(m?.get("lng"))
            if (lat == null || lng == null || lat !in -90.0..90.0 || lng !in -180.0..180.0) {
                throw IllegalStateException("云端无有效车位坐标")
            }
            val gpsTs = num(m?.get("gpsTimeStamp"))?.toLong() ?: 0L
            val locTimeMs = if (gpsTs > 1e12) gpsTs else if (gpsTs > 1e9) gpsTs * 1000 else System.currentTimeMillis()

            // 判挪位：车被开走/拖走 → 更新中心 + 重注册 GMS 圆心
            val moved = GeoFence.carMoved(ctx, lat, lng)
            if (moved) {
                GeoFence.setCenter(ctx, lat, lng, locTimeMs, "car")
                if (GeoFence.on(ctx) && GeoFence.gmsAvailable(ctx)) {
                    val registered = withContext(Dispatchers.IO) { GeoFence.register(ctx) }
                    AppLog.add("[位置] 车位挪动 → 重设中心+重注册圆心(${if (registered) "成功" else "失败"}) 原因=$reason")
                } else {
                    // ★ 3.26.141+：无 GMS 不是「围栏跳过」——中心已更新，距离判定照常生效，
                    //   只是不需要向 GMS 注册圆心（那层只为事件驱动省电）。日志说清楚免得误判。
                    AppLog.add("[位置] 车位挪动 → 重设中心（${if (!GeoFence.on(ctx)) "围栏未启用" else "无GMS·走距离判定"}，无需GMS注册）原因=$reason")
                }
            }
            // ★ v1088：定时翻倍退避已取消，只留「位移触发 + 1h 兜底」。
            //   每次成功拉取后重置位移基准点（手机当前位置）+ 兜底计时。
            GeoFence.markPulled(ctx)
            GeoFence.setFailStreak(ctx, 0)
            lastFetchWallMs = System.currentTimeMillis()

            // 推界面（复用 bridge 的静态 push，界面不在就落空，不影响缓存）
            val out = JSONObject().put("ok", true).put("src", "scheduler").put("reason", reason)
                .put("data", JSONObject(m ?: emptyMap<String, Any?>()))
            com.qinl.car.pub.wui.WebBridge.pushVehicleLocation(out.toString())
            AppLog.add("[位置] 拉取成功 原因=$reason lat=$lat lng=$lng moved=$moved")
        } catch (e: Throwable) {
            // ── 失败降级：fail-open，绝不抑制采集 ──
            // ★ v1088：不再翻倍退避（1h 兜底会再次尝试），只记连续失败次数供诊断。
            val streak = GeoFence.failStreak(ctx) + 1
            GeoFence.setFailStreak(ctx, streak)
            val err = (e.message ?: e.javaClass.simpleName).take(100)
            AppLog.add("[位置] 拉取失败 原因=$reason 连续${streak}次：$err（不影响采集，fail-open）")
            // 手动同步失败 → 给界面明确反馈，别停在"正在同步…"
            if (reason == R_MANUAL) {
                com.qinl.car.pub.wui.WebBridge.pushVehicleLocation(
                    JSONObject().put("ok", false).put("msg", "云端没有返回车辆位置：$err").put("reason", reason).toString()
                )
            }
        }
        // ★ 2026-12-02 v1082：拉到（可能更新的）车位后，用手机缓存位置按真实距离校正
        //   outside 状态位（GMS 广播没来/被吞时兜底），翻转则让采集停/恢复跟上。
        try {
            if (GeoFence.reconcileOutsideByDistance(ctx)) {
                com.qinl.car.pub.AutoPause.sync(ctx, "围栏距离校正·拉取后")
            }
        } catch (_: Throwable) {}
        // 无论成败都推一次围栏快照，让「上报·周期」行刷新
        try {
            com.qinl.car.pub.wui.WebBridge.pushGeoFence(GeoFence.snapshot(ctx).toString())
        } catch (_: Throwable) {}
    }

    private fun num(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull()
        else -> null
    }
}
