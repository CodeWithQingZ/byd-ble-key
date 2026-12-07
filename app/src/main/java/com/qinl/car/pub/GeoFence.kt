package com.qinl.car.pub

import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.os.Build
import org.json.JSONObject

/**
 * ★★★ 地理围栏抑制（分级短路抑制链第 2 级）
 *
 * 设计（用户 2026-12-01 定案）：
 *   采集决策按耗电从低到高逐级短路：
 *     第 1 级 WiFi 停采（BleRuntime.wifiPauseActive，零成本）→ 命中即停采、不查围栏；
 *     第 2 级 本围栏（GMS 系统级低功耗）→ 离车超半径即停采、不采集；
 *     第 3 级 都不抑制才真正跑 BLE 采集。
 *
 * ## 为什么用"事件驱动 + 状态位"而不是实时查位置
 *   [BleRuntime.bgPaused] 是同步判定函数，被主循环每 2~15 秒调一次。若每次都去查 GPS，
 *   就是主动开定位 —— 比 WiFi 方案费电几十倍，违背整个短路链的初衷。
 *   所以围栏判定是**事件驱动**的：
 *     · GMS GeofencingClient 在系统层托管围栏，只在 ENTER/EXIT 那一刻唤醒一个广播；
 *     · 广播把"是否离开围栏"写进本机状态位 [setOutside]；
 *     · bgPaused 只读这个状态位（一次 SharedPreferences 读，零射频、零定位）。
 *
 * ## 数据源
 *   围栏中心 = 车机上报坐标，来自账号域 `/vehicleInfo/gps/locationRequestService`
 *   （见 BydCloud.EP_VEHICLE_LOCATION / BydLocal.vehicleLocation）。
 *   坐标由前端取到后调用 [setCenter] 落盘；本模块不主动打网络。
 *
 * ## GMS 不可用降级（用户选"跳过该级"）
 *   [gmsAvailable] 为 false 时，[suppresses] 恒返回 false —— 围栏这一级等于不存在，
 *   退化成"只有 WiFi 抑制"。所有 GMS 类型引用都包在 try 里，无 GMS 设备不会类加载失败。
 */
object GeoFence {

    private const val PREFS = "qinl_runtime"
    private const val K_ON = "geo_on"            // 围栏开关
    private const val K_LAT = "geo_lat"          // 中心纬度
    private const val K_LNG = "geo_lng"          // 中心经度
    private const val K_RADIUS = "geo_radius"    // 半径（米）
    private const val K_OUTSIDE = "geo_outside"  // 状态位：当前是否离开围栏（GMS 广播写）
    private const val K_LOC_TIME = "geo_loc_time"// 车机上报时间戳（毫秒）
    private const val K_CENTER_SRC = "geo_center_src" // 中心来源：car=车机上报 / phone=手机定位兜底

    // ★★★ 2026-12-02 位置拉取调度（详见 /workspace/位置拉取与距离判断-详细设计.md）
    private const val K_FETCH_INTERVAL = "geo_fetch_interval_ms" // 事件冷却窗口（UI「周期」显示 + 事件冷却）
    private const val K_FAIL_STREAK = "geo_fail_streak"         // 连续失败次数（历史保留，退避已取消）

    // ★★★ v1088 位移触发拉取：基准点 = 上次成功拉取车位时手机所在位置
    private const val K_PULL_BASE_LAT = "geo_pull_base_lat"
    private const val K_PULL_BASE_LNG = "geo_pull_base_lng"
    private const val K_LAST_PULL_MS = "geo_last_pull_ms"       // 上次成功拉取的本机时刻（1h 兜底计时）
    private const val K_NEED_BASE = "geo_need_base"             // 待补建基准点：拉取成功时无定位 → 标记,等有定位缓存的心跳补拉一次;不写计时避免空转

    const val DEF_FETCH_INTERVAL_MS = 60_000L
    const val MAX_FETCH_INTERVAL_MS = 3_600_000L

    /** 1 小时兜底：距上次成功拉取超过这个值，无论位移都拉一次（防止车位长期不更新）。 */
    const val FALLBACK_PULL_MS = 3_600_000L
    /** 位移阈值的比例：手机到车距离的一半。车远时按此值，避免远距离下迟迟不拉。 */
    const val DISPLACE_RATIO = 0.5f
    /** 位移阈值下限（米）：车就在附近时"距离一半"太小，用此下限防频繁拉取（用户 2026-12-02 定案：频繁拉取没意义）。 */
    const val MIN_DISPLACE_M = 500f

    const val DEF_RADIUS = 200
    const val MIN_RADIUS = 50
    const val MAX_RADIUS = 10000

    const val ACTION_GEOFENCE = "com.qinl.car.pub.GEOFENCE_TRANSITION"
    const val REQ_ID = 8101

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ────────────────────────── 配置读写 ──────────────────────────

    fun on(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ON, false)
    fun setOn(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(K_ON, v).apply()
        invalidateDistanceCache()   // 开关变化后实时判定必须立刻重算，不吃 TTL 旧值
    }

    fun radius(ctx: Context): Int = prefs(ctx).getInt(K_RADIUS, DEF_RADIUS)
    fun setRadius(ctx: Context, v: Int): Int {
        val r = v.coerceIn(MIN_RADIUS, MAX_RADIUS)
        prefs(ctx).edit().putInt(K_RADIUS, r).apply()
        invalidateDistanceCache()
        return r
    }

    fun center(ctx: Context): Pair<Double, Double>? {
        val p = prefs(ctx)
        val lat = p.getFloat(K_LAT, Float.NaN).toDouble()
        val lng = p.getFloat(K_LNG, Float.NaN).toDouble()
        if (lat.isNaN() || lng.isNaN()) return null
        if (lat == 0.0 && lng == 0.0) return null
        return lat to lng
    }

    /** 中心坐标落盘。lat/lng 都用 double 存（float 精度约米级，够用且省 prefs）。
     *  @param src 中心来源："car"=车机上报云端坐标 / "phone"=手机定位兜底；用于界面显示"当前定位类型"。 */
    fun setCenter(ctx: Context, lat: Double, lng: Double, locTimeMs: Long = 0L, src: String = "car") {
        prefs(ctx).edit()
            .putFloat(K_LAT, lat.toFloat())
            .putFloat(K_LNG, lng.toFloat())
            .putLong(K_LOC_TIME, locTimeMs)
            .putString(K_CENTER_SRC, src)
            .apply()
        invalidateDistanceCache()   // 中心变了，距离判定立刻重算
    }

    fun locTime(ctx: Context): Long = prefs(ctx).getLong(K_LOC_TIME, 0L)

    /** 围栏中心来源："car"=车机上报 / "phone"=手机定位兜底。用于界面显示"当前使用定位的类型"。 */
    fun centerSrc(ctx: Context): String = prefs(ctx).getString(K_CENTER_SRC, "car") ?: "car"

    // ────────────────────────── 拉取调度状态（2026-12-02）──────────────────────────

    /** 当前拉取周期档位（毫秒）—— UI「上报·周期」行的「周期」值。 */
    fun fetchIntervalMs(ctx: Context): Long =
        prefs(ctx).getLong(K_FETCH_INTERVAL, DEF_FETCH_INTERVAL_MS)
    fun setFetchIntervalMs(ctx: Context, v: Long) {
        val ms = v.coerceIn(DEF_FETCH_INTERVAL_MS, MAX_FETCH_INTERVAL_MS)
        prefs(ctx).edit().putLong(K_FETCH_INTERVAL, ms).apply()
    }

    /** 连续失败次数（历史字段，退避逻辑取消后仅保留诊断用）。 */
    fun failStreak(ctx: Context): Int = prefs(ctx).getInt(K_FAIL_STREAK, 0)
    fun setFailStreak(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt(K_FAIL_STREAK, v.coerceIn(0, 20)).apply()
    }

    // ────────────────────────── 位移触发拉取（v1088）──────────────────────────
    // 触发条件（满足其一就拉一次车位）：
    //   ① 位移触发：手机当前位置 ↔ 上次拉车位时手机位置的位移 > max(500m, 当前手机到车距离×0.5)
    //      车远时按"距离一半"（不用等走很远就能发现车被挪），车近时用 500m 下限防走两步就拉。
    //   ② 1h 兜底：距上次成功拉取 > 1 小时，无论位移都拉一次（防车位长期不更新）。
    // 每次成功拉取后重置基准点 + 计时。GMS 读定位缓存 + 球面计算，零主动定位、零额外耗电。

    /** 记录一次成功拉取：更新位移基准点（手机当前位置）+ 兜底计时。
     *  ★★ v1089 修复「拉取成功但那一刻无定位 → 计时重置、基准点没建 → 位移触发永久失效」：
     *    有定位才写基准点+计时+清待补标记；无定位则**不写计时**、仅标记 K_NEED_BASE，
     *    让 displacementPullReason 优先补拉（且只在有定位缓存时才补，避免空转）。 */
    fun markPulled(ctx: Context) {
        val loc = lastPhoneLocation(ctx)
        val e = prefs(ctx).edit()
        if (loc != null) {
            e.putLong(K_LAST_PULL_MS, System.currentTimeMillis())
            e.putFloat(K_PULL_BASE_LAT, loc.latitude.toFloat())
            e.putFloat(K_PULL_BASE_LNG, loc.longitude.toFloat())
            e.putBoolean(K_NEED_BASE, false)
        } else {
            // 不写 K_LAST_PULL_MS：兜底判断保持成立，等有定位时补拉建立基准点
            e.putBoolean(K_NEED_BASE, true)
        }
        e.apply()
    }

    fun lastPullMs(ctx: Context): Long = prefs(ctx).getLong(K_LAST_PULL_MS, 0L)

    /**
     * 是否需要"位移触发 / 1h 兜底"拉取。
     * @return 拉车位的理由文案（可直接传给 LocationScheduler.pull），不需要时返回空串。
     *   fail-open：无定位权限 / 定位过旧 / 无车位中心 / 无基准点 ⇒ 只判 1h 兜底，不误判位移。
     */
    fun displacementPullReason(ctx: Context): String {
        val now = System.currentTimeMillis()
        val p = prefs(ctx)
        // ⓪ 待补建基准点（上次拉取成功但无定位，基准点没建起来）：
        //   只在**有有效定位缓存**时才补拉一次（拉取成功→markPulled 建基准点+计时）；
        //   无定位则静默返回，绝不空转（否则每 5min 都会因 last<=0 空拉一次云端）。
        if (p.getBoolean(K_NEED_BASE, false)) {
            val loc = lastPhoneLocation(ctx)
            if (loc != null && now - loc.time <= 15 * 60_000L) {
                AppLog.add("[位置] 位移核对：待补建基准点，本次定位有效 → 补拉一次")
                return LocationScheduler.R_PERIODIC
            }
            AppLog.add("[位置] 位移核对：待补建基准点，但无有效定位 → 静默等待")
            return ""
        }
        val last = lastPullMs(ctx)
        // ② 1h 兜底（不依赖任何定位，最可靠）
        if (last <= 0L || now - last >= FALLBACK_PULL_MS) {
            AppLog.add("[位置] 位移核对：1h兜底触发（距上次${if (last <= 0L) "从未" else "${(now-last)/60_000L}min"}）")
            return LocationScheduler.R_PERIODIC
        }
        // ① 位移触发：需要车位中心 + 手机当前位置 + 上次基准点
        val c = center(ctx) ?: return ""
        val loc = lastPhoneLocation(ctx) ?: return ""
        if (now - loc.time > 15 * 60_000L) return ""      // 定位过旧，fail-open
        val baseLat = p.getFloat(K_PULL_BASE_LAT, Float.NaN).toDouble()
        val baseLng = p.getFloat(K_PULL_BASE_LNG, Float.NaN).toDouble()
        if (baseLat.isNaN() || baseLng.isNaN()) return "" // 无基准点（老用户升级），等 1h 兜底建立

        // 当前手机 → 车机中心的距离（决定阈值比例）
        val toCarM = GeoCoord.distanceM(c.first, c.second, loc.latitude, loc.longitude)
        val threshold = kotlin.math.max(MIN_DISPLACE_M, toCarM * DISPLACE_RATIO)
        // 手机位移（当前 ↔ 上次拉取时的基准点）
        val movedM = GeoCoord.distanceM(baseLat, baseLng, loc.latitude, loc.longitude)
        val need = movedM > threshold
        /* ★★★ 2026-12-05：5min 心跳每拍都走这里 —— 旧版「不拉」也记一条详细流水
           （位移/阈值/车距/下限），一天 288 条全是同一句，淹掉真正有用的事件。
           现在只在「要拉取」时打一行核心；「不拉」是常态，静默。位移/阈值的细节
           导诊断时由现场快照统一补，不必刷流水。 */
        if (need) {
            AppLog.add("[位置] 位移触发：手机移动${movedM.toInt()}m 超阈值${threshold.toInt()}m → 拉车位")
        }
        return if (need) LocationScheduler.R_DISPLACEMENT else ""
    }

    /**
     * 上报时间 + 周期的展示文案（UI「上报·周期」行）。
     *   上报时间取车机 gpsTimeStamp（locTime），不用本机拉取时刻 —— 反映车位有多旧。
     *   ★★★ v1089：旧的「60s 起翻倍退避周期」已取消（用户：只保留位移触发 + 1h 兜底，
     *   其余定时逻辑不重要）。文案按用户要求不含「兜底」二字：有 GMS 显示「位移触发·每小时」，
     *   无 GMS 显示「本地2min」。
     */
    // ★ 这行说的是「车机坐标多久拉一次」（displacementPullReason → LocationPullReceiver 心跳），
    //   不是「围栏怎么判定」——判定方式在胶囊那行显示，两者别混。
    // ★★★ 2026-12-05 修正：实际机制是 v1088 定案的「位移触发 + 1h 兜底」，靠系统
    //   getLastKnownLocation 算位移，与 GMS 无关 —— 旧版无 GMS 显示「本地2min」是遗漏
    //   （那个 2min 定时轮询早已取消）。统一显示同一套；按用户要求文案不含「兜底」二字。
    fun fetchIntervalTxt(ctx: Context): String = "位移触发·每小时"

    /** 车是否挪位：新坐标与缓存中心的球面距离 > 50m。常用于拉取后决定是否重注册圆心。 */
    fun carMoved(ctx: Context, lat: Double, lng: Double, thresholdM: Float = 50f): Boolean {
        val c = center(ctx) ?: return true // 没有中心 ⇒ 视为需要建立
        return GeoCoord.distanceM(c.first, c.second, lat, lng) > thresholdM
    }

    /** 状态位：当前是否离开围栏。GMS 围栏广播写，[reconcileOutsideByDistance] 距离兜底校正。 */
    fun outside(ctx: Context): Boolean = prefs(ctx).getBoolean(K_OUTSIDE, false)
    fun setOutside(ctx: Context, v: Boolean) {
        val old = outside(ctx)
        prefs(ctx).edit().putBoolean(K_OUTSIDE, v).apply()
        if (old != v) {
            AppLog.add("[围栏] 状态翻转：${if (v) "离开围栏→抑制采集" else "回到围栏→恢复采集"}")
        }
    }

    /**
     * ★★★ 2026-12-02 v1082 修复「离车 7km 仍显示围栏内 / 采集不停」：
     *   [outside] 原来只由 GMS 围栏广播写。但三处会让它恒为 false ——
     *     ① 注册围栏时手机已在围栏外（[register] 的 initialTrigger=0 不主动报）；
     *     ② ROM 吞掉 GMS 围栏广播；③ 围栏注册失败。
     *   表现就是「明明离车 7km，胶囊还显示围栏内·GMS，采集也不停」。更糟的是
     *   AutoPause.active() 虽已补围栏判据，但 [suppresses] 依赖 outside，状态位不翻
     *   则补了也白搭。
     *
     *   兜底判据：用**手机最后已知位置**（getLastKnownLocation 读缓存，不主动定位、
     *   零额外耗电，与前端「与车的距离」同一数据源）↔ 围栏中心算球面距离：
     *     · d > 半径         → outside=true（离开围栏）
     *     · d < 半径×0.8     → outside=false（回到围栏，留 20% 迟滞防抖）
     *     · 中间迟滞区       → 保持原值，不来回翻
     *   保护：围栏未开 / 无中心 / 无 GMS / 无定位权限 / 定位过旧(>15min) → 不动状态位（fail-open）；
     *   采到车(120s 内广播见过本车，RSSI 是真相) → 强制回到围栏内。
     *
     * @return 状态位是否翻转（调用方据此决定是否触发 AutoPause.sync）
     */
    fun reconcileOutsideByDistance(ctx: Context): Boolean {
        // ★★★ 3.26.141+：状态位校正同样不依赖 GMS（无 GMS 靠距离校正 outside 位）
        if (!on(ctx)) return false
        val c = center(ctx) ?: return false
        val loc = try {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED &&
                androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) return false
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
                ?: return false
            var best: android.location.Location? = null
            for (p in arrayOf(android.location.LocationManager.GPS_PROVIDER,
                              android.location.LocationManager.NETWORK_PROVIDER)) {
                val l = try { lm.getLastKnownLocation(p) } catch (_: Throwable) { null } ?: continue
                if (best == null || l.time > best.time) best = l
            }
            // ★ v1090：取数即转 GCJ-02，与车机中心同坐标系（详见 GeoCoord）。
            best?.let { GeoCoord.asGcj(it) }
        } catch (_: Throwable) { null } ?: return false
        // 定位过旧不动：旧位置可能把人误判到围栏外
        if (System.currentTimeMillis() - loc.time > 15 * 60_000L) return false
        val old = outside(ctx)
        // 采到车（近区）或直连 LIVE：人就在车边，RSSI/连接态是真相，强制在围栏内
        //   ★ 2026-12-05：补 isLive() —— 直连已认证但恰好这一拍没扫到广播帧时，
        //     也别把状态位校正成「围栏外」（否则卡片文案与「不抑制」自相矛盾）。
        val seenAgo = try { com.qinl.car.pub.bluetooth.BleDirectSession.carSeenAgoMs(ctx) }
                       catch (_: Throwable) { Long.MAX_VALUE }
        val live = try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() }
                   catch (_: Throwable) { false }
        if (live || seenAgo in 0..120_000L) {
            if (old) { setOutside(ctx, false); return true }
            return false
        }
        val d = GeoCoord.distanceM(c.first, c.second, loc.latitude, loc.longitude)
        val r = radius(ctx).toFloat()
        val new = when {
            d > r -> true
            d < r * 0.8f -> false
            else -> old
        }
        if (new != old) {
            AppLog.add("[围栏] 距离校正 outside：$old→$new（车(${"%.5f".format(c.first)},${"%.5f".format(c.second)})" +
                "→手机(${"%.5f".format(loc.latitude)},${"%.5f".format(loc.longitude)}) = ${d.toInt()}m, r=${r.toInt()}m）")
            setOutside(ctx, new)
            return true
        }
        return false
    }

    /** 清除坐标与状态（换车 / 用户清数据时）。 */
    fun clear(ctx: Context) {
        prefs(ctx).edit()
            .remove(K_LAT).remove(K_LNG).remove(K_LOC_TIME)
            .remove(K_OUTSIDE).remove(K_CENTER_SRC)
            .remove(K_FETCH_INTERVAL).remove(K_FAIL_STREAK)
            .remove(K_PULL_BASE_LAT).remove(K_PULL_BASE_LNG).remove(K_LAST_PULL_MS).remove(K_NEED_BASE).apply()
    }

    /**
     * 当前生效的"定位类型"（用户 2026-12-01：围栏卡最右边展示，如 GMS / 其他兜底方案）。
     *   · GMS 可用 → 系统级围栏为主方案，显示 GMS；
     *   · 无 GMS 但中心来自手机定位 → 显示"手机定位兜底"（仅作围栏中心来源，不是低频轮询）；
     *   · 其余（无 GMS / 未设中心）→ 跳过该级。
     * 返回 Pair(类型码, 展示名)。
     */
    fun locationType(ctx: Context): Pair<String, String> {
        val gms = gmsAvailable(ctx)
        if (gms) return "gms" to "GMS"
        /* ★★★ 3.26.141+：无 GMS 也能用距离判定 —— 有中心 + 定位权限就显示「距离判定」，
           不再误导成「无 GMS·跳过」。无中心仍跳过该级（fail-open）。 */
        if (on(ctx) && center(ctx) != null) {
            val fine = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val coarse = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (fine || coarse) return "distance" to "距离判定"
        }
        if (centerSrc(ctx) == "phone") return "phone" to "手机定位兜底"
        return "none" to "无 GMS · 跳过"
    }

    /**
     * 直连链路是否证明「人就在车边」——LIVE（已认证可发帧）或 120s 内采到本车。
     * 供 [suppresses] 短路围栏整级用。读内存状态，零成本。
     * 用 isLive() 而非 isConnected()：AUTHING/DISCOVERING 还没认证成功，
     * 那种"半连"状态不足以推翻围栏的省电判断；LIVE 才是真正在通讯。
     * carSeenAgoMs 补的是「直连还没建起来、但广播已扫到车」的窗口（与距离判定同口径）。
     */
    private fun directLinkActive(ctx: Context): Boolean = try {
        val live = com.qinl.car.pub.bluetooth.BleDirectSession.isLive()
        val seenAgo = com.qinl.car.pub.bluetooth.BleDirectSession.carSeenAgoMs(ctx)
        live || seenAgo in 0..120_000L
    } catch (_: Throwable) { false }

    /**
     * ★ 第 2 级抑制判定（供 [BleRuntime.bgPaused] / [AutoPause.active] 调用）。
     *   规则：开关开 + 有中心坐标 + 当前在围栏外 ⇒ 抑制。
     *   GMS 不可用 ⇒ 距离判定兜底（2026-12-05 起无 GMS 也走距离判定）。
     *   ★★★ 2026-12-05：直连 LIVE / 120s 内采到车 ⇒ 整级不抑制（人就在车边，见 [directLinkActive]）。
     *
     * ★★★ 2026-12-02 v1085 修复「围栏外开关围栏，采集一直不停」：
     *   旧版这里**只读 [outside] 状态位**，而状态位只靠 GMS 广播写 —— 现场诊断证实
     *   GMS 围栏注册失败（addGeofences 失败），广播永远不来 ⇒ outside 恒 false；
     *   距离校正又只在"切 tab / 拉取后"触发，**用户在围栏卡上直接开关围栏
     *   （geoFenceSet）根本没校正** ⇒ 人已在围栏外、开关来回拨，采集照跑不误。
     *   现在：状态位 OR 实时距离判定，任一命中即抑制。实时判定带 TTL 节流，
     *   getLastKnownLocation 读缓存 + 一次球面计算，零主动定位、零额外耗电。
     *   fail-open 保护沿用 [distanceOutside]：无权限/定位过旧/采到车 ⇒ 不误抑制。
     */
    fun suppresses(ctx: Context): Boolean {
        // ★★★ v1086：WiFi 停采零成本、优先级最高 —— 命中即停，围栏整级不参与
        //   （连手机缓存距离都不去算）。确保任何调用点 WiFi 都压过围栏，原因不串台。
        if (com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(ctx)) return false
        /* ★★★ 2026-12-05（用户定案：蓝牙已直连就别用围栏抑制采集）：
           围栏抑制的本意是「人走远了、车不在射频范围、没必要再扫 BLE」—— 省电。
           但直连会话 LIVE（已认证）或 120s 内采到本车，恰恰证明人就在车边/车里
           （典型场景：坐进车里准备开车）。此时手机定位缓存往往还是「上次下车的位置」，
           按它算出的「围栏外」是过期误判；真按这个误判停采，会把正在跑的直连掐掉、
           走近解锁/控车全断 —— 与围栏初衷完全相反。
           ⇒ 直连活着时围栏整级不抑制（连 GMS 状态位那条快速通道也一并压过），
             等直连真的断了、且 120s 内没再采到车，围栏才重新生效。
           口径与 [distanceOutside] 里「采到车强制围栏内」的 120s 保护一致；
           读内存状态，零成本、零射频。 */
        if (directLinkActive(ctx)) return false
        if (!on(ctx)) return false
        if (center(ctx) == null) return false
        /* ★★★ 3.26.141+ 调试：WiFi 命中时围栏整级不参与（短路链第1级）。诊断若见
           「WiFi停采」远多于「围栏判定」，说明人一直在 WiFi 区，围栏没机会表现——
           这是设计，不是 bug。此条日志由 distanceOutside 30s 节流承担，这里不重复刷屏。 */
        /* ★★★ 3.26.141+（诊断「地理围栏不工作-20261205」：无 GMS 小米机）：
           旧版这里 `if (!gmsAvailable) return false`，把整级围栏跳过了 —— 即便手机定位
           正常、距离算得出来也不抑制。用户「距离都有为什么不工作」说得对：距离判定
           只用 getLastKnownLocation + 球面计算，根本不需要 GMS；GMS 只是「事件驱动注册」
           那层（省电），不是判定本身。现在去掉 GMS 门槛：
             · GMS 广播写过的状态位（事件驱动，最及时）—— 仍可用；
             · 无 GMS / 广播没来 / 注册失败 —— 走距离兜底（TTL 节流 + fail-open）。
           两条路任一命中即抑制。安全网全在 distanceOutside() 里（无权限/定位过旧/
           采到车都不抑制），8s TTL 控耗电，故放开 GMS 门槛不会误停采、不会费电。 */
        // 快速通道：GMS 广播写过的状态位（事件驱动，最及时）
        if (gmsAvailable(ctx) && outside(ctx)) return true
        // 兜底：手机缓存位置实时判真实距离（无 GMS 也走这条）
        return distanceOutside(ctx)
    }

    /** 实时距离判定的最小间隔：主循环 10~15s 一拍，8s 内复用上次结果即可。 */
    private const val DIST_TTL_MS = 8_000L
    @Volatile private var distCheckAt = 0L
    @Volatile private var distCheckOut = false

    /* ★★★ 2026-12-05：卡片距离「没变化不推送」的位移检测。
       5min 心跳每次读手机缓存位置，和上次推卡片时的位置比一比 —— 位移不足阈值
       （卡片显示精度 0.01km，15m 内文案基本不变）就不推刷新信号，省一次跨桥 +
       避免无意义重绘。定位缓存没刷新（人没动/没新定位）时连续几次都不推，正合诉求。 */
    private const val DIST_PUSH_MIN_MOVE_M = 15f
    @Volatile private var lastDistPushLat = Double.NaN
    @Volatile private var lastDistPushLng = Double.NaN

    /** 手机自上次推卡片距离后是否实质移动。无定位返回 false（不推，fail-open）。首次返回 true 建基准。 */
    fun phoneMovedForCard(ctx: Context): Boolean {
        val loc = lastPhoneLocation(ctx) ?: return false
        val moved = if (lastDistPushLat.isNaN()) Float.MAX_VALUE
                    else GeoCoord.distanceM(lastDistPushLat, lastDistPushLng, loc.latitude, loc.longitude)
        if (moved < DIST_PUSH_MIN_MOVE_M) return false
        lastDistPushLat = loc.latitude
        lastDistPushLng = loc.longitude
        return true
    }
    // 调试日志节流：同一判定 30s 记一条，方便诊断包定位「围栏为何没停采」，又不会刷屏。
    @Volatile private var lastFenceDiagAt = 0L
    private const val FENCE_DIAG_MS = 30_000L

    /**
     * 用手机最后已知位置 ↔ 围栏中心算球面距离，判是否越界（纯判定，不写状态位）。
     * 带 8s TTL 节流；fail-open：无权限 / 定位过旧 / 采到车(120s) ⇒ false（不抑制）。
     * 与 [reconcileOutsideByDistance] 共用同一套判据，只是不落盘状态位。
     */
    private fun distanceOutside(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        if (now - distCheckAt < DIST_TTL_MS) return distCheckOut
        distCheckAt = now
        var r = false
        // ★★★ 3.26.141+ 调试日志：把「GMS 状态 + 每个判据 + 最终结论」写进诊断包，
        //   解决用户「确认有没有 gms / 为什么没停采」——旧诊断根本不导出围栏字段，
        //   只能蒙着眼猜。这里 30s 节流，只在实际计算的一拍记，不刷屏。
        val gms = gmsAvailable(ctx)
        var why = ""
        try {
            /* ★★★ 3.26.141+：距离判定不依赖 GMS —— 纯手机缓存位置 + 球面计算。
               旧版 `!gmsAvailable` 让无 GMS 设备恒 false，围栏级等于不存在。现放开。 */
            if (!on(ctx)) {
                why = "开关关"
            } else {
                val c = center(ctx)
                val loc = if (c != null) lastPhoneLocation(ctx) else null
                when {
                    c == null -> { why = "无中心坐标"; }
                    loc == null -> { why = "无手机定位(无权限/无缓存)" }
                    now - loc.time > 15 * 60_000L -> {
                        why = "手机定位过旧(${(now - loc.time) / 60_000L}min>15min)"
                    }
                    else -> {
                        // 采到车（近区）或直连 LIVE：人就在车边，强制围栏内（不抑制）
                        val seenAgo = try { com.qinl.car.pub.bluetooth.BleDirectSession.carSeenAgoMs(ctx) }
                                       catch (_: Throwable) { Long.MAX_VALUE }
                        val live = try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() }
                                   catch (_: Throwable) { false }
                        if (live || seenAgo in 0..120_000L) {
                            why = if (live) "直连LIVE(人在车边,强制围栏内)"
                                  else "${seenAgo / 1000}s前采到车(近区,强制围栏内)"
                        } else {
                            val dist = GeoCoord.distanceM(c.first, c.second, loc.latitude, loc.longitude)
                            val rad = radius(ctx).toFloat()
                            r = dist > rad
                            why = "车(${String.format("%.5f", c.first)},${String.format("%.5f", c.second)})" +
                                "↔手机(${String.format("%.5f", loc.latitude)},${String.format("%.5f", loc.longitude)})" +
                                "= ${dist.toInt()}m / 半径${rad.toInt()}m" +
                                " / src=${loc.provider} 定位${(now - loc.time) / 1000}s前" +
                                " → ${if (r) "围栏外·停采" else "围栏内·不停采"}"
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            why = "判定异常(${t.message ?: t.javaClass.simpleName})"
        }
        distCheckOut = r
        // 30s 节流日志：把结论落进诊断，供「围栏没工作」排障。
        val d = now - lastFenceDiagAt
        if (d >= FENCE_DIAG_MS) {
            lastFenceDiagAt = now
            AppLog.add("[围栏判定] GMS=${if (gms) "有" else "无"} 开关=${if (on(ctx)) "开" else "关"}" +
                " 状态位outside=${outside(ctx)} 直连活跃=${directLinkActive(ctx)} → $why")
        }
        return r
    }

    /** 配置变更（开关/半径/中心）后清 TTL，让实时距离判定立刻重算。 */
    fun invalidateDistanceCache() { distCheckAt = 0L }

    /** 读手机最后一次已知位置（GPS / 网络取最新），无权限返回 null。不主动定位。 */
    private fun lastPhoneLocation(ctx: Context): android.location.Location? {
        return try {
            val fine = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_FINE_LOCATION)
            val coarse = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION)
            if (fine != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                coarse != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
                ?: return null
            var best: android.location.Location? = null
            for (p in arrayOf(android.location.LocationManager.GPS_PROVIDER,
                              android.location.LocationManager.NETWORK_PROVIDER)) {
                val l = try { lm.getLastKnownLocation(p) } catch (_: Throwable) { null } ?: continue
                if (best == null || l.time > best.time) best = l
            }
            // ★ v1090：取数即转 GCJ-02，项目内部一律 GCJ（详见 GeoCoord）。
            best?.let { GeoCoord.asGcj(it) }
        } catch (_: Throwable) { null }
    }

    /** GMS 是否可用（无 GMS 设备 / 被裁掉的 ROM → false，围栏级跳过）。 */
    fun gmsAvailable(ctx: Context): Boolean = try {
        com.google.android.gms.common.GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(ctx.applicationContext) ==
            com.google.android.gms.common.ConnectionResult.SUCCESS
    } catch (_: Throwable) {
        false
    }

    /** 供界面展示的当前状态快照（JSON）。 */
    fun snapshot(ctx: Context): JSONObject = JSONObject().apply {
        val c = center(ctx)
        put("on", on(ctx))
        put("hasCenter", c != null)
        put("lat", c?.first ?: 0.0)
        put("lng", c?.second ?: 0.0)
        put("radius", radius(ctx))
        put("outside", outside(ctx))
        put("locTime", locTime(ctx))
        put("gms", gmsAvailable(ctx))
        put("centerSrc", centerSrc(ctx))
        val lt = locationType(ctx)
        put("locType", lt.first)
        put("locTypeName", lt.second)
        put("suppressing", suppresses(ctx))
        // ★ 2026-12-02 「上报·周期」合并行：周期数据（上报时间复用上面的 locTime）
        put("fetchIntervalMs", fetchIntervalMs(ctx))
        put("fetchIntervalTxt", fetchIntervalTxt(ctx))
        // ★ 2026-12-02 §4.1 算距离门禁：WiFi 抑制中 / 采到车（近区）—— 供前端决定是否算距离。
        //   ★★★ 2026-12-02 v1079 修复「距离算错」：collecting 原来错用 !bgPaused（采集服务在跑），
        //   导致只要采集没被抑制就恒 true → 距离行永远显示「采集中·车在附近」、从不算数字。
        //   正确语义 = 「真的采到车」（120s 内广播见过本车），与 LocationScheduler 拉取门禁同一判据。
        val seenAgo = try { com.qinl.car.pub.bluetooth.BleDirectSession.carSeenAgoMs(ctx) } catch (_: Throwable) { Long.MAX_VALUE }
        put("carSeenAgoMs", seenAgo)
        put("collecting", seenAgo in 0..120_000L)
        // ★ 2026-12-05：直连活跃时围栏不抑制——供诊断/前端核对「为何围栏没停采」。
        put("directLinkActive", directLinkActive(ctx))
        put("directLive", try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() } catch (_: Throwable) { false })
    }

    // ────────────────────────── GMS 围栏注册 ──────────────────────────

    /**
     * 注册 / 更新围栏。前端在拿到车机坐标、或改了半径后调用。
     *   必须在 IO 线程调用（GeofencingClient.addGeofences 是异步 API，这里用同步等待拿到结果）。
     *   GMS 不可用直接返回 false（跳过该级，不抛）。
     *
     * @return true=系统已接受围栏注册；false=GMS 不可用 / 注册失败 / 无坐标
     */
    fun register(ctx: Context): Boolean {
        if (!gmsAvailable(ctx)) return false
        val c = center(ctx) ?: return false
        // ★ v1090：项目内部中心是 GCJ-02，但 GMS GeofencingClient 契约要求 WGS-84，
        //   注册这一刻转回（唯一反向转换点）。不转则圆心偏约 500m，广播触发位置全错。
        val (wgsLat, wgsLng) = GeoCoord.gcj02ToWgs84(c.first, c.second)
        return try {
            val geofence = com.google.android.gms.location.Geofence.Builder()
                .setRequestId(REQ_ID.toString())
                .setCircularRegion(wgsLat, wgsLng, radius(ctx).toFloat())
                .setExpirationDuration(com.google.android.gms.location.Geofence.NEVER_EXPIRE)
                .setTransitionTypes(
                    com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_ENTER or
                        com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT
                )
                .build()
            val request = com.google.android.gms.location.GeofencingRequest.Builder()
                .setInitialTrigger(0) // 不主动触发初始事件：进程刚起时别急着判"离开"
                .addGeofence(geofence)
                .build()
            val pi = pendingIntent(ctx)
            val done = java.util.concurrent.CountDownLatch(1)
            val okHolder = booleanArrayOf(false)
            com.google.android.gms.location.LocationServices
                .getGeofencingClient(ctx.applicationContext)
                .addGeofences(request, pi)
                .addOnSuccessListener { okHolder[0] = true; done.countDown() }
                .addOnFailureListener { done.countDown() }
            done.await(5, java.util.concurrent.TimeUnit.SECONDS)
            AppLog.add("[围栏] 注册${if (okHolder[0]) "成功" else "失败"} 中心GCJ=(${c.first},${c.second})" +
                "→WGS=(${"%.5f".format(wgsLat)},${"%.5f".format(wgsLng)}) r=${radius(ctx)}m")
            okHolder[0]
        } catch (t: Throwable) {
            AppLog.add("[围栏] 注册异常：${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    fun unregister(ctx: Context) {
        if (!gmsAvailable(ctx)) return
        try {
            com.google.android.gms.location.LocationServices
                .getGeofencingClient(ctx.applicationContext)
                .removeGeofences(pendingIntent(ctx))
        } catch (_: Throwable) {}
    }

    private fun pendingIntent(ctx: Context): android.app.PendingIntent {
        val i = Intent(ctx.applicationContext, GeofenceReceiver::class.java).setAction(ACTION_GEOFENCE)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        else android.app.PendingIntent.FLAG_UPDATE_CURRENT
        return android.app.PendingIntent.getBroadcast(ctx.applicationContext, REQ_ID, i, flags)
    }
}

/**
 * GMS 围栏 Transition 广播接收器 —— 收到 ENTER/EXIT 就更新状态位，
 * 并触发 AutoPause.sync 走既有的停采/恢复 + 闹钟链。
 */
class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != GeoFence.ACTION_GEOFENCE) return
        val geofencingEvent = try {
            com.google.android.gms.location.GeofencingEvent.fromIntent(intent)
        } catch (_: Throwable) { null } ?: return
        if (geofencingEvent.hasError()) return
        // 一次 GeofencingEvent 只有一个 transition 类型（不是列表）。
        // GEOFENCE_TRANSITION_EXIT ⇒ 离车超半径 ⇒ 抑制；ENTER ⇒ 回到围栏 ⇒ 恢复。
        val type = geofencingEvent.geofenceTransition
        // 只认本应用的围栏：确认触发列表里有我们的 REQ_ID（防止别的 app 围栏误触发）
        val triggering = geofencingEvent.triggeringGeofences ?: emptyList()
        if (triggering.isNotEmpty() && !triggering.any { it.requestId == GeoFence.REQ_ID.toString() }) return
        val exiting = type == com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT
        val entering = type == com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_ENTER
        if (exiting) {
            GeoFence.setOutside(ctx.applicationContext, true)
            safeSync(ctx, "离开地理围栏")
        } else if (entering) {
            GeoFence.setOutside(ctx.applicationContext, false)
            safeSync(ctx, "回到地理围栏")
        }
        // ★ 2026-12-02 P1：进出围栏顺带拉一次车位，确认车是不是被挪走了
        //   （围栏圆心是注册时的静态坐标，车挪位必须靠拉取发现并重注册）。
        try {
            com.qinl.car.pub.LocationScheduler.pull(com.qinl.car.pub.LocationScheduler.R_GEOFENCE)
        } catch (_: Throwable) {}
    }

    private fun safeSync(ctx: Context, why: String) {
        try {
            com.qinl.car.pub.AutoPause.sync(ctx.applicationContext, why)
        } catch (_: Throwable) {}
    }
}
