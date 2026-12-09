package com.qinl.car.pub

import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.cloud.CloudRoute
import com.qinl.car.pub.cloud.WatchCloud

/**
 * ★★★ 车辆位置取数内核 —— 全工程**唯一**的「云端车位坐标」取数入口。
 *
 * ## 为什么要有这个文件（一功能一文件约定）
 *
 * 合并官方 3.26.170 后，工程里同时存在两套**逐字等价**的账号域取数：
 *   · 官方 170 新增：`EP_GPS_LOCATION` → [BydCar.fetchGps] → [BydLocal.gps] → `WebBridge.gps()`（UI 展示）
 *   · 本项目定制：`EP_VEHICLE_LOCATION` → [BydCar.fetchVehicleLocation] → [BydLocal.vehicleLocation]
 *     → `CloudRoute.vehicleLocation()` → `LocationScheduler`（围栏判位）
 * 两个端点常量字符串完全相同、两个 fetch 除日志外逐字相同，且两条链路各自节流 ⇒
 * UI 查询与围栏拉取可能在同一时刻对同一端点**双发**，且端点变更要改两处。
 *
 * 本文件把「取数」这件事收口成单一真相源；「消费」仍留在各自链路：
 *   · UI 展示（`WebBridge.gps()`）：内核取数 → 拍平 data + 系统 Geocoder 逆地理 → `onGps`；
 *   · 围栏判位（`LocationScheduler`）：内核取数 → 坐标合法性 + 判挪位 + 重设圆心。
 *
 * ## 设计原则
 *
 * 1. **对官方 170 改动最小**：官方的 `BydLocal.gps()` / `fetchGps()` / `EP_GPS_LOCATION`
 *    一行不改，本文件只复用它们；定制侧那套等价实现（EP_VEHICLE_LOCATION /
 *    fetchVehicleLocation / BydLocal.vehicleLocation）改走本文件后删除。
 * 2. **通道口径与 CloudRoute 一致**：有账户走账号域（[BydLocal.gps]），无账户老扫码用户
 *    走 watch 兜底（[WatchCloud.gpsLocation]）——两年返回键名已对齐
 *    （latitude/longitude/gpsTimeStamp），上层解析无需改。
 * 3. **短去重窗消除双发**：[DEDUP_WINDOW_MS] 内第二次取数直接复用上一次结果，不重复打云端；
 *    `force=true`（用户主动点查询）或 VIN 变化（换车/换账号）绕过去重窗。
 *    去重窗刻意压得很短（8s），不影响围栏 60s 冷却、UI 60s 节流各自的业务语义。
 * 4. **fail-fast，不吞异常**：失败原样上抛，由各消费链路自己的 fail-open catch 兜底；
 *    失败时**不写缓存**，下一次调用会真去取（避免把失败态缓存 8 秒）。
 */
object VehicleLocation {

    /** 去重窗：8 秒内重复取数复用结果，只为消除 UI/围栏同一时刻的双发。 */
    private const val DEDUP_WINDOW_MS = 8_000L

    @Volatile private var cachedAt = 0L
    @Volatile private var cachedVin = ""
    @Volatile private var cached: Map<String, Any?>? = null

    /**
     * 车辆位置取数（挂 IO 线程调用；内部两条线自身已在 IO）。
     *
     * @param force 用户主动查询时传 true，跳过去重窗强制拉最新；围栏事件驱动传 false。
     * @return 原始 Map（data 嵌套原样保留，拍平交给 UI、坐标解析交给围栏）。
     */
    suspend fun fetch(force: Boolean = false): Map<String, Any?> {
        val vin = try { BydLocal.vin() } catch (_: Throwable) { "" }
        val now = System.currentTimeMillis()
        val hit = cached
        // 命中去重窗：VIN 未变、未过期、非强制 ⇒ 直接复用（消除双发）
        if (!force && hit != null && vin == cachedVin && now - cachedAt < DEDUP_WINDOW_MS) {
            AppLog.add("[位置·内核] 去重窗命中，复用 ${now - cachedAt}ms 前结果（不重复打云端）")
            return hit
        }
        // 唯一取数：有账户走账号域官方 gps()，无账户走 watch 兜底。
        val m = if (CloudRoute.hasAccount()) {
            BydLocal.gps()
        } else {
            WatchCloud.gpsLocation()
        }
        // 只有成功取到才写缓存；失败由上面 throw 出去，这里不会执行 ⇒ 失败态不缓存。
        cached = m
        cachedAt = System.currentTimeMillis()
        cachedVin = vin
        return m
    }

    /** 诊断用：当前是否有去重缓存（供诊断包观察，不影响行为）。 */
    fun cacheInfo(): String = if (cached == null) "无缓存" else
        "缓存 ${System.currentTimeMillis() - cachedAt}ms 前 vin=${cachedVin.take(6)}…"
}
