package com.qinl.car.pub.wui

import android.content.Context

/**
 * 界面/蓝牙 运行期开关（非敏感，用普通 SharedPreferences 存）。
 *
 * 为什么不用 CredentialManager：这些是「显示偏好」不是凭据，走 Keystore 加密是浪费；
 * 而且 BleScanService（前台服务）读它们要尽量便宜。
 */
object BleRuntime {
    const val PREFS = "qinl_runtime"

    /** 走近是否自动解锁 */
    const val AUTO_NEAR = "ble_auto_near"

    /** 离开是否自动锁车 */
    const val AUTO_FAR = "ble_auto_far"

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.24.88（用户 2026-11-21）：
    //   「媒体抑制上面增加一个 车辆启动状态拦截自动锁车的选项 车辆熄火取消拦截」
    //
    //   语义：**车还着着（`engine_on == true`）时，不执行自动锁车**；
    //   熄火（`engine_on == false`）⇒ 拦截自动取消，回到正常判定。
    //
    //   为什么需要：车没熄火人临时下车（买水 / 拿快递 / 车里有人），
    //   走远判据照样成立 ⇒ 车被自动锁上，回来还得掏手机解一次；
    //   更糟的是空调还开着、车里有小孩/宠物时锁车会让人误以为车已停妥。
    //
    //   ⚠ 判据只认**新鲜**的启动态（[ENGINE_GUARD_FRESH_MS] / 四源 15 秒窗）：
    //     直连断开后最后一份 0x3D 快照会一直躺在 [com.qinl.car.pub.bluetooth.BleDirectSession.latestBriefJson] 里，
    //     若拿过期数据拦锁车，人真的走远了车永远锁不上 —— 那比误锁严重得多。
    //     ★ 3.26.61：四源（0x23/0x36/0x32）优先，0x3D 只作兜底 —— 本车 0x3D 一帧不来，
    //       旧写法导致本开关恒不生效（QL-20261125-007）。
    //   ⚠ 默认**关**：这颗开关会削弱防盗（车着着走远不锁），不能替用户做主。
    //   ⚠ 只拦「自动锁车」，手动（卡片/小爱/主界面）与磁力手势、微动一律不受影响。
    // ══════════════════════════════════════════════════════════════════

    /** 车辆启动状态拦截自动锁车（默认关）。 */
    const val ENGINE_GUARD_LOCK = "engine_guard_lock"

    /** `engine_on` 的有效期：超过它就当没读到，不拦锁车。 */
    const val ENGINE_GUARD_FRESH_MS = 90_000L

    fun engineGuardLock(ctx: Context): Boolean =
        prefs(ctx).getBoolean(ENGINE_GUARD_LOCK, false)

    fun setEngineGuardLock(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(ENGINE_GUARD_LOCK, on).apply()
    }

    /**
     * 此刻车是不是**着着**（true = 启动状态且数据新鲜）。
     *
     * ★★★ 3.26.61（工单 QL-20261125-007「远离自动锁车，车辆启动状态抑制不起作用」）：
     *   **先读四源实时启动态**（0x23 i1 / 0x23 i2 / 0x36 / 0x32，15 秒窗，
     *   [com.qinl.car.pub.CarStateGate.poweredFresh]）—— 与「启动状态一律不发 0x10」
     *   那道行驶闸同一判据、同一份缓存；四源判不出才回落到 0x3D 快照。
     *
     *   为什么顺序必须是这样（本单根因）：
     *     · 现场 diag-20261125-212735（PLATE_0037）全程 **0 条 0x3D**，日志明写
     *       「车况改为纯被动收：不发 op=0x01 查询（车机不答，30+ 次全回 0x2b、0 次 0x3d）」；
     *     · 同一段 21:25:39~21:25:52 直连 LIVE，0x23 每 250ms 一帧报
     *       `档位=3 新能源启动=1`（2Hz 连推，正是 3.26.08 起的车况主通道）；
     *     · 旧实现只认 `lastCarConditionAt`（只由 0x3D 写）⇒ 本车恒 0 ⇒ 判据恒 null
     *       ⇒ 21:25:52 车在启动态，仍然「自动锁车：锁车 完成」（纯云端）。
     *     即：这颗开关在老钥匙/不答 0x3D 的车上**等于没实现**。
     *
     *   ⚠ 判不出（四源都过期且 0x3D 也过期）仍返回 null = **不拦**。
     *     这条口径不放松：拿旧状态拦锁车会让「人真走远了车永远锁不上」——
     *     锁不上是事故，误锁只是麻烦。
     *
     * `engine_on` 缺失 / 不是布尔 / 快照过期 ⇒ 返回 null（**不拦**）。
     */
    fun engineRunningNow(): Boolean? = try {
        val live = try { com.qinl.car.pub.CarStateGate.poweredFresh() } catch (_: Throwable) { null }
        if (live != null) live
        else {
            val at = com.qinl.car.pub.bluetooth.BleDirectSession.lastCarConditionAt
            if (at <= 0L || System.currentTimeMillis() - at > ENGINE_GUARD_FRESH_MS) null
            else {
                val j = com.qinl.car.pub.bluetooth.BleDirectSession.latestBriefJson
                if (j.isNullOrBlank()) null
                else {
                    val o = org.json.JSONObject(j)
                    if (o.has("engine_on") && !o.isNull("engine_on")) o.optBoolean("engine_on", false) else null
                }
            }
        }
    } catch (_: Throwable) { null }

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.24.36（用户 2026-11-19）：**纯云端指令** 三开关（全部默认关）
    //
    //   用户原话：「在扫码授权界面 做一个纯云端指令 默认关闭 用户自己开启后
    //             所有指令全部走云端 包括自动功能」「自动解锁或者上锁功能里面
    //             也要可以单独选择纯云端功能」
    //
    //   · [PURE_CLOUD_ALL] 总开关（扫码授权页）：开 ⇒ **所有**控车指令不再碰蓝牙，
    //     手动（首页/卡片/锁屏）、自动（走近/离开/微动/磁力）、拉门/解锁上电，全部直接云端。
    //   · [PURE_CLOUD_NEAR] 只管「走近自动解锁」；[PURE_CLOUD_FAR] 只管「离开自动锁车」。
    //     单独开关**不影响手动控车** —— 手动只认总开关。
    //   · 纯云端语义是**严格执行**：云端不可用就如实失败（队列门控会回调失败），
    //     绝不偷偷回落蓝牙 —— 用户开这个开关就是要"一个蓝牙帧都不发"。
    // ══════════════════════════════════════════════════════════════════

    /** 纯云端指令总开关（扫码授权页，默认关）。 */
    const val PURE_CLOUD_ALL = "pure_cloud_all"

    /** 走近自动解锁单独纯云端（默认关）。 */
    const val PURE_CLOUD_NEAR = "pure_cloud_near"

    /** 离开自动锁车单独纯云端（默认关）。 */
    const val PURE_CLOUD_FAR = "pure_cloud_far"

    fun pureCloudAll(ctx: Context): Boolean = prefs(ctx).getBoolean(PURE_CLOUD_ALL, false)
    fun setPureCloudAll(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean(PURE_CLOUD_ALL, on).apply() }

    fun pureCloudNear(ctx: Context): Boolean = prefs(ctx).getBoolean(PURE_CLOUD_NEAR, false)
    fun setPureCloudNear(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean(PURE_CLOUD_NEAR, on).apply() }

    fun pureCloudFar(ctx: Context): Boolean = prefs(ctx).getBoolean(PURE_CLOUD_FAR, false)
    fun setPureCloudFar(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean(PURE_CLOUD_FAR, on).apply() }

    /** 自动解锁本轮是否纯云端 = 总开关 || 单独解锁开关。 */
    fun autoUnlockCloudOnly(ctx: Context): Boolean = pureCloudAll(ctx) || pureCloudNear(ctx)

    /** 自动锁车本轮是否纯云端 = 总开关 || 单独锁车开关。 */
    fun autoLockCloudOnly(ctx: Context): Boolean = pureCloudAll(ctx) || pureCloudFar(ctx)

    /* ══════════════════════════════════════════════════════════════════
     * ★★★ 3.24.82（用户 2026-11-21）：「WiFi 补锁」开关。
     *
     *   需求原话（抖音评论）：「连上 wifi 之后，如果还没锁车且已熄火就补锁车，
     *   这样可以在锁车失败回家或者到公司之后马上补上锁车」。
     *
     *   触发点只有 QinlApp 的 WiFi `onAvailable`，判定逻辑在 [com.qinl.car.pub.WifiRelock]。
     *   **匹配口径不另起一套**：用户在「WiFi 停扫」页配的是任意 WiFi 就按任意 WiFi，
     *   配的是特定场景就按那些场景的 SSID（复用 [BleRuntime.wifiSceneMatch]）。
     *   默认关 —— 这是兜底动作，不能让没开过的用户莫名其妙收到一条"已补锁"。
     * ══════════════════════════════════════════════════════════════════ */
    const val WIFI_RELOCK_ON = "wifi_relock_on"

    fun wifiRelockOn(ctx: Context): Boolean = try {
        prefs(ctx).getBoolean(WIFI_RELOCK_ON, false)
    } catch (_: Throwable) {
        false
    }

    fun setWifiRelockOn(ctx: Context, on: Boolean) {
        try {
            prefs(ctx).edit().putBoolean(WIFI_RELOCK_ON, on).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * ★ 3.24.82：这个 SSID 是否命中「WiFi 停扫」里配的场景（**只比名字，不比信号**）。
     *
     * 为什么把 [ssidMatch] 包一层而不是放开成 public：
     *   匹配规则是 3.21.80 定死的（精确 + 频段后缀变体），以后要再收紧时
     *   只改一处就能同时覆盖「停扫」和「补锁」，不会出现两边口径打架。
     */
    fun wifiSceneMatch(ctx: Context, ssid: String): Boolean = try {
        if (ssid.isBlank()) false
        else com.qinl.car.pub.BgScene.wifi(ctx).any { it.usable && ssidMatch(ssid, it.ssid) }
    } catch (_: Throwable) {
        false
    }

    /**
     * ★★★ 3.26.108（用户「特定 WiFi 信号阈值设置不起作用」）：**命中的是哪一条场景**。
     *
     * 判定层（[wifiPauseActive]）用 `ssidMatch` 取第一条命中的场景；
     * 界面显示门槛（WebBridge.bgStopStat）原来自己写了一套宽松匹配（裸 endsWith），
     * 两边口径不一致时，界面上的门槛和真正拿来判的门槛就不是同一个数 ——
     * 用户改的那条"看着生效、实际没在判"。现在两边共用这一个入口。
     */
    fun wifiSceneHit(ctx: Context, ssid: String): com.qinl.car.pub.BgScene.WifiScene? = try {
        if (ssid.isBlank()) null
        else com.qinl.car.pub.BgScene.wifi(ctx).firstOrNull { it.usable && ssidMatch(ssid, it.ssid) }
    } catch (_: Throwable) {
        null
    }

    /** ★ 3.15.114「临时下车」：勾选时**暂停**走近自动解锁 / 离开自动锁车
     *  （不熄火、不动用户的 autoNear/autoFar 原设置；取消勾选即恢复原行为）。 */
    const val TEMP_PARK = "ble_temp_park"

    // ★★★ 3.24.05：NEAR_TREND / NEAR_TREND_WIN 两个 prefs 键删除 ——
    //   趋势解锁自 3.22.22 起判定侧恒关（BleScanService: trendOn = false），
    //   老手机 prefs 里残留的 ble_near_trend / ble_near_trend_win 不再被任何代码读取。
    //   ⚠ 存量值不清（无害），只是不再有读写入口。

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.20.22（用户 2026-10-25 定案）：**拉车门自动上电**
    //
    //   用户原话：「自动上电 指令0x02 或者 开空调指令 做成2选1。只要确保蓝牙连接状态
    //             用户拉车门。获取到这个拉车门这个状态就可以。然后用户选择指令
    //             零差零啊[0x02]，或者开空调这里去发送启动。」
    //
    //   语义（严格按上面的原话，不加任何额外条件）：
    //     · 开关**默认关**（`DOOR_START = false`）—— 不碰存量用户；
    //     · 开 ⇒ 自动解锁之后进入布防窗（[DOOR_START_WINDOW_MS]）；
    //     · 布防窗内从 **0x3D 车况帧**里拿到「左前门 关(1) → 开(2)」这个状态变化，
    //       就按用户选的指令发一次：`start`(0x02 上电) / `ac_on`(开空调)；
    //     · 一次布防只发一次（命中即撤防），不会反复点火。
    //   ⚠ 默认值是 `start`（0x02），与原厂 App「远程启动」同一个码 —— 见
    //     `BydNativeBtBridge.getCommandCodes()["START_ENGINE"]`。
    // ══════════════════════════════════════════════════════════════════

    /** 拉门自动上电总开关（默认关）。 */
    const val DOOR_START = "ble_door_start"

    /**
     * ★★★ 3.24.13（用户 2026-11-17）：「在拉门上电这个标签上方加一个解锁上电，
     *   **和拉门上电只能二选一**；上电方式**复用拉门上电里面的配置**。」
     *
     * ⇒ 解锁（自动 / 手动）那一刻直接发一次，不再等「左前门 关→开」。
     *   · 与 [DOOR_START] **互斥**：开这个自动关那个 —— 两个都开，一次上车会发两遍；
     *   · 发什么（[DOOR_START_CMD]：上电 0x02 / 开空调 0x03）与走哪条
     *     （[DOOR_START_SOURCE]：蓝牙 / 云端）**完全复用**拉门那两项配置，不另立一套；
     *   · 换句话说：这个开关只把「触发点」从「拉门」换成「解锁」，其余一律同源。
     */
    const val UNLOCK_START = "ble_unlock_start"

    /** 解锁即上电是否开启（**默认关**）。 */
    fun unlockStart(ctx: Context): Boolean = prefs(ctx).getBoolean(UNLOCK_START, false)

    /** 开/关「解锁即上电」—— 打开时**强制关掉**「拉门自动上电」（二选一）。 */
    fun setUnlockStart(ctx: Context, on: Boolean) {
        val e = prefs(ctx).edit().putBoolean(UNLOCK_START, on)
        if (on) e.putBoolean(DOOR_START, false)
        e.apply()
    }

    /* ★★★ 3.26.48：「刹车自动上电」不在这里存 —— 与 micro 组共用 AdvancedConfig
       的 `micro.brakePower` 键（[MicroRemoteGate.onBrakePressed] 读它），
       界面开关走 WebBridge.setBrakeStart → AdvancedConfig.set，单一存储源。 */

    /** 拉门后发哪条指令：`power` 上电 / `ac_on` 开空调（3.20.29 起二选一，`start` 已取消）。 */
    const val DOOR_START_CMD = "ble_door_start_cmd"

    /**
     * 「启动」——**3.20.29 起不再是用户选项**，仅作 [CarActionRunner] 里 0x02 的动作名保留。
     *
     * ★★★ 3.20.29（用户 2026-10-27）：「开门上电取消启动 保留上电 开空调」。
     *   取消的理由就是下面那条事实 —— 启动和上电发的是同一个码，两个选项只会让人纠结。
     *   上电仍把动作名还原成 `start` 传给执行器（0x02 只有这一个入口），
     *   靠 ★3.20.35 的 `noCloudFallback` 拦住云端兜底。
     */
    const val DOOR_START_CMD_START = "start"

    /**
     * 上电：0x02（`CarActionRunner.run(..., noCloudFallback = true)`）。
     * ★ 3.20.35：走哪条由「判据来源」决定 —— 蓝牙车况 ⇒ 只走蓝牙不转云端；云端车况 ⇒ 只走云端。
     * 3.20.29 起是「拉门后发送」的两个选项之一，且是**默认值**。
     *
     * ★★★ 3.20.27（用户 2026-10-27：「开门上电加入 现在是上电 开空调 做成选项按钮
     *   启动 上电 开空调 三选一」，并明确「启动 = APP首页的启动控制」）。
     * ★★★ 3.20.29（用户 2026-10-27：「取消启动 保留上电 开空调」）⇒ 三选一收回二选一。
     *
     * ⚠ 必须如实记一笔：native 码表里**电源类只有一个码** `getCtrlCodeStartEngineNotToDrive` = 0x02
     *   （实车效果：档位 1→3），云端也只有 `RUNENGINENODRIVE`（启动引擎不挂挡）。
     *   所以曾经那个「启动」和现在的「上电」发出去的都是 0x02，**车上的效果一样**。
     *   差别只在链路：上电只发蓝牙（拉门的人就在车边，快、不进风控队列；蓝牙不通就如实记失败）。
     *   如果哪天拿到真正的「只通电不启动」独立码，改这里一处即可。
     */
    const val DOOR_START_CMD_POWER = "power"

    const val DOOR_START_CMD_AC = "ac_on"

    /**
     * 布防窗时长（毫秒）—— **解锁指令发出后多久之内拉门还算「这次上车的动作」**。
     *
     * ★ 用户 2026-10-26 定案：「蓝牙默认 60 秒就够了」⇒ **180s → 60s**。
     * ★★★ 3.24.14（用户 2026-11-17）：「**拉门上电 解锁指令发出 30 秒内有效**」
     *   ⇒ **60s → 30s**，云端判据同步。理由：窗越长，「车主自己下车开门」落进窗内的
     *   概率越高；30 秒够正常人从车位走到车门（实测十几秒）。
     */
    const val DOOR_START_WINDOW_MS = 30_000L

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.20.26（用户 2026-10-26）：「**云端 / 蓝牙 二选一**」
    //
    //   用户原话：「那就出个选项 云端蓝牙二选一。如果选云端，就让用户自定义解锁后延迟多少秒
    //             开始调取云端车况，默认3秒，之后间隔一秒一次，直到车辆开主驾驶门，
    //             最多调用5次。选蓝牙就默认现在的状态。自定义延时只出现在选云端后。」
    //
    //   背景（2026-10-26 三台车实证）：0x3D 车况帧不是每台车机都推 ——
    //     PLATE_0003 推（175 帧，拉门上电 6 次命中全成功）；
    //     PLATE_0005 / PLATE_0012 **一帧 0x3D 都没有**，35 次 op=0x01 查询连 0x2b 都不回。
    //     ⇒ 那些车上「蓝牙判据」永远没有输入，功能等于不存在。
    //   云端判据是给这类车留的第二条路：靠云端 `leftFrontDoor` 字段（0=关 / 1=开 / -1=未上报）。
    //
    //   `ble`（默认）= 3.20.22 原逻辑，**一字未动**；
    //   `cloud` = 延迟 3 秒后每秒拉一次，直到读到开门或 60 秒窗到点（3.20.31 定稿：
    //     延时不让用户填、窗从 9 秒改成整 60 秒、轮询次数由窗口算出来 = 57 次）。
    // ══════════════════════════════════════════════════════════════════

    /** 拉门判据来源：`ble` = 0x3D 车况帧（默认）/ `cloud` = 云端车况轮询。 */
    const val DOOR_START_SOURCE = "ble_door_start_source"

    const val DOOR_START_SOURCE_BLE = "ble"
    const val DOOR_START_SOURCE_CLOUD = "cloud"

    /**
     * 选云端时：解锁后延迟多久开始拉车况。
     *
     * ★★★ 3.20.31（用户 2026-10-27）：「**云端开门上电窗口期 60 秒，延迟 3 秒固定，
     *   不再显示延时自定义输入**」⇒ 延迟**固定 3000ms**，界面上那一行连同输入框一起删掉。
     *
     *   为什么必须固定：diag-20261027-104653（PLATE_0002）实测 —— 解锁那一刻 RSSI -69、人还在走，
     *   3 秒后开始拉、5 次共 8 秒全落在「还没到车门」的时段，读完就放弃；
     *   而 20dB 之后（10:45:22，人已在车内）窗早关了。让用户自己填「延迟」等于
     *   让他在不知道自己要多久走到车门前瞎猜，猜错的代价是这次上电完全不触发。
     *
     *   ⚠ 旧键 `ble_door_start_cloud_delay_ms` 不再被读取（老用户存的 30000 之类一律无效，
     *     也不会被清 —— 无害的残留）。
     *
     * ★★★ 3.20.36（用户 2026-10-27 14:26）：「**把开门上电延时 3 秒取消，因为 60 秒的窗口期
     *   3 秒的延时已经不重要了**」⇒ 延迟改 **0**（解锁那一刻就开始拉）。
     *
     *   为什么原来那 3 秒本来也没用：云端车况本身滞后 3~10 秒，3 秒余量根本挡不住陈旧值，
     *   只是让整窗少掉 3 秒的可查时间。取消后窗仍是 60 秒、配额由窗口算出（60 次），
     *   头几次可能读到「解锁前」的旧快照（门=关）—— 判据是「门开」，读到旧值只是白费一次，
     *   不会误发，方向是安全的。
     */
    const val DOOR_START_CLOUD_DELAY_MS = 0L

    /**
     * ★★★ 3.20.31（用户 2026-10-27）：「云端开门上电**窗口期 60 秒**」
     *   ⇒ 与蓝牙判据同一个窗（[DOOR_START_WINDOW_MS]），语义统一。
     * ★★★ 3.24.14（用户 2026-11-17）：「拉门上电 解锁指令发出 30 秒内有效」
     *   ⇒ 两边同步 **60s → 30s**。
     *
     *   旧版这里是「延迟 3s + 5 次×1s + 2s 余量 = 9s」——不是窗口，是**读完 5 次就收摊**，
     *   9 秒后 `armedAt=0` 彻底放弃、同一轮不再布防。两起现场都死在这个 9 秒上。
     */
    const val DOOR_START_CLOUD_WINDOW_MS = 30_000L

    /**
     * 云端轮询节奏：间隔一秒一次（用户 2026-10-26 定），次数由窗口算出来，不给用户改。
     *
     * ★★★ 3.20.38（用户 2026-10-27，三个诊断包定案）：这个 1 秒**是"查一次"的节奏，
     *   不是"采一次新数据"的节奏**。以前每轮都查同一个 requestSerial，云端返回的是那一份
     *   固定快照 ⇒ 60 次轮询实质只有 1 次采样（diag-20261027-192238 量化：42 秒内
     *   request 0 次、result 40 次）。
     *   现在 `WatchCloud.awaitDriverDoorOpen` 每采到一份有效快照就重新触发新串号，
     *   节奏变成「触发 → 1s 后查到值 → 触发 → 1s 后查到值」⇒ **约 2 秒一次真采样**，
     *   60 次窗 ⇒ 约 30 次。本常量（1 秒）不用改。
     */
    const val DOOR_START_CLOUD_INTERVAL_MS = 1_000L

    // ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：
    //   原 `BLE_MODE` 键 + `bleMode()` / `setBleMode()` / `alwaysConnected()` **全部删除**。
    //   它们是 3.16.28「广播模式 / 常连模式」二选一的产物；3.16.70 起两函数就已恒返回
    //   「纯直连」，3.16.72 起连调用点都清了（BleScanService 改成按"有没有绑定车机"判断），
    //   再留一个恒 true 的函数只会让人误以为还有第二条路。
    //   ⚠ 老用户 prefs 里残留的 `ble_conn_mode` 键不再被任何人读取（无害，也不清）。

    /** 当前钥匙来源（「内置」/「服务器」），仅用于界面显示 —— 不存密钥本身 */
    const val KEY_SRC = "ble_key_src"

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoNear(ctx: Context): Boolean = prefs(ctx).getBoolean(AUTO_NEAR, true)
    fun autoFar(ctx: Context): Boolean = prefs(ctx).getBoolean(AUTO_FAR, true)

    /** ★ 3.16.90 二修：走近解锁 / 离开锁车**单独**开关（媒体卡下拉「走近解锁开关/离开锁车开关」用） */
    fun setAutoNear(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(AUTO_NEAR, on).apply()
    }

    fun setAutoFar(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(AUTO_FAR, on).apply()
    }

    /**
     * 「临时下车」原开关。
     *
     * ★★★ 3.23.9：**已彻底废弃，残留值不参与任何判据**。3.21.87 起「临时下车」并入
     *   「媒体抑制·上锁」（判据一律读 [com.qinl.car.pub.MediaBtProbe.suppressLock]），
     *   卡片 / 诊断包 / 自动化总开关在 3.23.9 全部改读新真值。这里只留读写函数防止
     *   旧页面缓存调用时崩溃，写进去也不再有任何效果。
     */
    fun tempPark(ctx: Context): Boolean = prefs(ctx).getBoolean(TEMP_PARK, false)

    fun setTempPark(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(TEMP_PARK, on).apply()
        // ★★★ 3.21.35：「临时下车·媒体蓝牙连着」是第四条停采条件，
        //   开关一翻就得当场重判。不在这里触发的话：勾上后要等下一次心跳（1 分钟）
        //   才停采、取消勾选要等下一次心跳才恢复 —— 用户体感就是「点了没反应」。
        //   AutoPause 自己有防重入闸（syncing）与「意图没变就只修状态」，这里直接调安全。
        try {
            com.qinl.car.pub.AutoPause.sync(ctx, "临时下车开关" + (if (on) "开" else "关"))
        } catch (_: Throwable) {
        }
    }

    /**
     * 自动化总状态：走近解锁 + 离开锁车两个主闸都开就算开。
     *
     * ★ 3.23.9：判据曾从 `!tempPark(ctx)` 换成 `!MediaBtProbe.suppressLock()` ——
     *   那时「临时下车」已并入「媒体抑制·上锁」，两个键必须一致。
     * ★★★ 3.26.06（用户 2026-11-23「媒体抑制是否脱钩了」审查）：
     *   **把 `!suppressLock()` 从总状态里摘掉。**
     *   3.24.80 起卡片那颗「不自动锁车」已改绑 [AUTO_FAR]（离开锁车主闸），
     *   并顺手清掉旧的抑制值；媒体抑制·上锁只剩设置页那两颗按钮在用。
     *   再让它参与总状态，会出现：两颗主闸都开着，总开关却显示「关」，
     *   点一下变成「开」但实际什么都没变 —— 用户以为总开关坏了。
     */
    fun autoAll(ctx: Context): Boolean = autoNear(ctx) && autoFar(ctx)

    /** 一键开关「走近解锁 + 离开锁车」。@return 切换后的状态 */
    fun setAutoAll(ctx: Context, on: Boolean): Boolean {
        prefs(ctx).edit()
            .putBoolean(AUTO_NEAR, on)
            .putBoolean(AUTO_FAR, on)
            .apply()
        return on
    }

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 客户需求（2026-10-29）：「桌面卡片和媒体卡片的走近开关，做成开采集/关采集更省电」
    //
    //   用户定案（追问"关到什么程度"时的原话）：「**关直接停后台所有动作，开重新拉起**」。
    //   所以这不是降频，是**硬停**：
    //     · 关 ⇒ BleScanService 不再自启（onStartCommand 进门就 stopSelf）、长连接断开、
    //       RSSI / 0x3D 轮询全停 ⇒ 后台彻底安静，耗电归零；
    //     · 开 ⇒ 重新 startForegroundService 拉起服务，服务自己 ensureStarted 把长连接接回来。
    //
    //   ⚠ 关掉之后**自动解锁 / 离开锁车全部失效**（没有 RSSI 就判不出远近），这是用户要的语义；
    //     手动控车不受影响（走云端），只是慢 2~3 秒、且不再有蓝牙快通道。
    //   ⚠ 绝不清 `BLE_TARGET_MAC` 等凭据 —— 重新打开要能立刻恢复，不用重新认车。
    // ══════════════════════════════════════════════════════════════════

    /** 后台采集总开关：true = 已暂停（后台全部动作停止）。默认 false。 */
    const val BG_PAUSE = "ble_bg_pause"

    /**
     * ★ 3.20.51（用户）：「连接特定 WiFi 停止后台扫描」——
     * 逗号分隔的 SSID 列表，**连上其中任一个就自动暂停后台**（车在家里，不需要扫描）；
     * 断开自动恢复。空串 = 功能关。
     * ⚠ Android 9+ 读 SSID 需要「精确定位」权限 + 系统位置服务开着；
     *   拿不到 SSID 时**不暂停**（宁可多扫，也不悄悄把自动化停了）。
     */
    const val BG_WIFI_SSIDS = "ble_bg_wifi_pause"

    /**
     * ★★★ 3.23.97（用户 2026-11-16「能不能做一个开关，打开就是不限制 WiFi 名，
     *   只检测是不是连接了 WiFi，这样就不用获取定位权限了」）：
     *
     * `true` = **WiFi 停采只认「有没有连着 WiFi」，不读名字、不比对场景、不看信号门槛**。
     * 好处：整条判定只用 `NetworkCapabilities.hasTransport(WIFI)`，那是 normal 级能力，
     *       **不需要 ACCESS_FINE_LOCATION，也不产生任何位置访问记录**。
     * 代价：语义从「连上家里这台」降级成「连着任何一个 WiFi 就停」——
     *       连公司 WiFi、连手机热点、连别人家 WiFi 都会停扫。
     *
     * ⚠ 但它**只解决「读 WiFi 名要定位」这一件事**：
     *   Android 11 及以下，BLE 扫描本身就必须 ACCESS_FINE_LOCATION（平台硬限制），
     *   那些机型开了这个开关照样得给定位，否则扫不到车。
     *   只有 Android 12+（`BLUETOOTH_SCAN` + neverForLocation）才能真正免掉定位。
     *
     * 默认 `false`（保持原有精确匹配行为）。
     */
    const val BG_WIFI_ANY = "ble_bg_wifi_any"

    fun bgWifiAny(ctx: Context): Boolean = try {
        prefs(ctx).getBoolean(BG_WIFI_ANY, false)
    } catch (_: Throwable) {
        false
    }

    fun setBgWifiAny(ctx: Context, on: Boolean) {
        try {
            prefs(ctx).edit().putBoolean(BG_WIFI_ANY, on).apply()
            invalidateWifiCache()
        } catch (_: Throwable) {
        }
    }

    /** ★ 3.20.51：「定时启动和停止后台扫描」—— "HH:mm-HH:mm"（如 01:30-07:00）。
     *  在这个时间段内自动暂停后台，出段自动恢复。支持跨午夜（23:00-06:30）。空串 = 功能关。 */
    const val BG_SCHED_OFF = "ble_bg_sched_off"

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.20.63（用户 2026-10-29 23:42）：「Wifi启停加入信号值判定」
    //
    //   WiFi 停扫原来只看「SSID 对得上」就停后台（3.20.51）。漏的是 **WiFi 边缘**：
    //   人已经走到楼道口 / 院子里 / 楼下，手机还挂在 -78~-85dBm 的弱信号上 ——
    //   SSID 没变，后台却早停了 ⇒ 这一路走出来**自动解锁是死的**，
    //   而且它压根不知道「我其实已经在离开家的覆盖区了」。
    //   ⇒ 再加一道信号值判定：名单 SSID **且** 信号够强（默认 >= -70dBm，视为人确实在家）
    //     才停扫；掉到门槛以下 ⇒ 当成已经离开家的覆盖区，照常后台扫描。
    //
    //   ① 迟滞：门槛一刀切会在门口反复翻（-69/-71 抖 ⇒ 服务停↔起 反复）。
    //      进入用门槛、**退出用「门槛 − 5dB」**。这里和口袋补偿「进/离同移」口径不同是
    //      有意的：那边要的是整体平移保持带宽，这边要的是**翻转抑制**。
    //   ② 读不到 RSSI（少数 ROM 第三方拿不到）⇒ 仍按 SSID 停扫，不因为读不到信号值
    //      就把整个功能废掉；诊断/日志里如实写「信号值不可读，仅按 SSID 判定」，不静默掩盖。
    //   ③ 门槛的真值在 AdvancedConfig 的 `bgstop.wifiRssi`（单一真相，诊断页/重置都走它），
    //      这里只做带默认值的封装读取。
    // ══════════════════════════════════════════════════════════════════

    /** 停扫门槛的默认值（dBm）。家里正常覆盖 -40~-65；出门/楼道 -75 以下。 */
    const val BG_WIFI_RSSI_DEF = -70

    /** 退出迟滞：已处于停扫时，信号要掉到「门槛 − 5dB」以下才恢复扫描。 */
    const val BG_WIFI_RSSI_HYST = 5

    /** 当前 WiFi 链路（SSID + RSSI）。[rssiKnown] = false 表示系统没给信号值。 */
    data class WifiLink(val ssid: String, val rssi: Int, val rssiKnown: Boolean)

    /** 进入停扫的信号门槛（dBm），取自 AdvancedConfig `bgstop.wifiRssi`。 */
    fun bgWifiRssi(ctx: Context): Int = try {
        com.qinl.car.pub.AdvancedConfig.int("bgstop.wifiRssi").coerceIn(-95, -40)
    } catch (_: Throwable) {
        BG_WIFI_RSSI_DEF
    }

    /**
     * 现在的 WiFi 链路；没连 WiFi / 拿不到 SSID ⇒ null（= 不按 WiFi 停扫）。
     *
     * ⚠ 为什么两条路读 RSSI：`transportInfo` 是 API 29+ 才有，老机型拿不到；
     *   `WifiManager.connectionInfo.rssi` 虽然 deprecated，但在所有版本上都能读。
     *   先 29+ 的现代路径，读不到（-127 / 0）再用老的兜一次。
     */
    /**
     * ★ 3.20.94：「读不到 WiFi 名」时该给用户什么指引。
     *
     * ★★★ 3.21.63（用户 2026-11-07「照提示开了还是不给名字」）：
     *   **3.20.94 / 3.21.61 这里的说法是错的，已按 Android 官方文档改正。**
     *
     *   官方原文（developer.android.com/develop/connectivity/wifi/wifi-permissions）：
     *     「Even when your app targets Android 13 or higher, **several Wi-Fi APIs require
     *       the ACCESS_FINE_LOCATION permission**. Examples: getScanResults(), startScan().」
     *   而 `WifiInfo` 的文档写着：
     *     「In the connected state, access to location sensitive fields requires **the same
     *       permissions as WifiManager.getScanResults**. If such access is not allowed,
     *       getSSID() will return WifiManager.UNKNOWN_SSID.」
     *
     *   ⇒ **读「当前连接的 WiFi 名」在 Android 12 及以上一律需要 ACCESS_FINE_LOCATION + 系统定位开启，
     *     没有任何免定位的替代路径。**
     *   `NEARBY_WIFI_DEVICES` 覆盖的是「连接已知 SSID / Wi-Fi Aware / P2P / 热点 / RTT」，
     *   **不覆盖读 SSID**；给它加 `neverForLocation` 更只是声明"不拿 WiFi 推位置"，
     *   对读名字零帮助。旧文案让用户去开「附近的设备 → WiFi」，开了也没用 —— 这是纯误导。
     *
     *   所以现在的指引必须是事实陈述：要名字 = 要定位，系统限制，绕不过去。
     */
    fun wifiNameHint(): String =
        if (android.os.Build.VERSION.SDK_INT >= 31)
            "系统设置 → 应用 → BYD 控车 → 权限 → 位置 → **始终允许**" +
                "（只给「仅在使用时允许」时，划掉后台就读不到 WiFi 名）"
        else
            "要开「精确定位」权限 + 系统定位服务"

    /** ★★★ 3.21.79：SSID 场景匹配 —— 精确相等，或**带分隔符边界**的前缀/后缀。
     *  规则（a = 实际连的，b = 场景里填的）：
     *  · a == b（各自 trim 后）→ 命中；
     *  · a 比 b 长且以 b 结尾，且交界字符是分隔符 → 命中（ROM 在尾部补 " " / "-x"）；
     *  · a 比 b 长且以 b 开头，且交界字符是分隔符 → 命中（填 "MyHome"，连上 "MyHome-5G"/"MyHome_Guest"）；
     *  · b 比 a 长且以 a 结尾，交界是分隔符 → 命中（极少见的短读）。
     *  否则一律不命中 —— 裸 endsWith 会把邻居家的 "xxHome" 算进你的 "Home" 场景。 */
    /**
     * ★★★ 3.21.80：**SSID 匹配收紧为「精确 + 频段后缀变体」**。
     *
     *   为什么不能模糊：用户实测「车载 WiFi 改了个名字，软件还识别着」——
     *   旧口径（≤3.21.78）是**双向裸 endsWith**，场景名和新 SSID 只要互为后缀就命中
     *   （场景 MyCar ↔ 新名 Car ⇒ 命中；场景 Home ↔ 邻居 xxHome ⇒ 命中）。
     *   3.21.79 的分隔符边界规则修了一半，但保留了双向前缀/后缀 ⇒ 改名后仍可能误命中。
     *
     *   现在只有两条路算命中：
     *     ① 去掉首尾空白后**精确相等**（SSID 官方语义大小写敏感，不忽略大小写）；
     *     ② 双频路由器变体：剥掉频段尾巴后相等 —— "-5G"/"_5G"/" 5G"/"-2.4G"/"-2G" 等，
     *       两边对称剥（场景填主名、连的是 5G 副名，或反过来，都行）。
     *   改名成不相干的名字 ⇒ 永远不再命中，必须回 App 重选场景 —— 这才是对的。
     */
    private fun ssidMatch(a0: String, b0: String): Boolean {
        val a = a0.trim(); val b = b0.trim()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        fun bandSuffix(s: String): String {
            // 找「分隔符 + 频段」结尾：5G/5g/5GHz/2.4G/2.4g/2G/2g/6G/6g
            val m = Regex("[\\-_ .－＿．]((5|2\\.4|2|6)[Gg](Hz)?)$").find(s) ?: return s
            return s.substring(0, m.range.first)
        }
        return bandSuffix(a) == bandSuffix(b)
    }

    /**
     * ★★★ 3.24.02（用户 2026-11-16「手机开启热点也会被识别成连接 WiFi」）：
     *   这个网络是不是**本机自己开的热点**（AP 接口）。
     *
     * 判据只看接口名，**不读任何位置敏感字段、不用反射、不要权限**：
     *   `ap0` / `ap1` / `softap0` / `swlan0`（三星）/ `wlan-ap0` / `p2p0`（直连）。
     *   这些名字是各家驱动约定俗成的，STA 接口叫 `wlan0`（少数 `wlan1`），不会撞。
     *
     * ⚠ 覆盖不到的机型：STA=`wlan0` + AP=`wlan1` 的高通方案 —— 名字上没有可区分的特征。
     *   那种机型靠 [wifiLink] 里的另一条判据兜底（STA 明确未连 ⇒ 所有 WiFi 网络都是热点），
     *   前提是用户给了定位权限（没给权限时 networkId 被脱敏，不敢下结论）。
     */
    private fun isSelfHotspotIface(
        cm: android.net.ConnectivityManager,
        n: android.net.Network,
    ): Boolean = try {
        val ifName = (cm.getLinkProperties(n)?.interfaceName ?: "").lowercase()
        ifName.startsWith("ap") || ifName.startsWith("softap") ||
            ifName.startsWith("swlan") || ifName.startsWith("p2p") ||
            ifName.contains("-ap")
    } catch (_: Throwable) { false }

    /**
     * ★★★ 3.24.41：**零权限**判「这条 WIFI 网络是真 STA 连接，不是本机热点」。
     *
     * 背景：没有定位权限时，部分 ROM（OnePlus/OPPO，API 37）`transportInfo` 直接给 null，
     * `rssi` 也拿不到 —— 3.24.33 把「无 rssi」等同于热点，真 STA 就被一起枪毙了。
     *
     * 热点 AP 接口是**网关本身**：它的 LinkProperties 里没有 DNS 服务器、也没有默认路由
     * （DNS / 默认路由都属于上游那一份）。真 STA 无论有没有外网，DHCP 都会给 DNS 和默认路由。
     * 两者都不占 ⇒ 不敢下结论，仍按热点跳过（宁可不停，也不误停）。
     */
    private fun looksLikeRealSta(
        cm: android.net.ConnectivityManager,
        n: android.net.Network,
    ): Boolean = try {
        val lp = cm.getLinkProperties(n)
        lp != null && (lp.dnsServers.isNotEmpty() || lp.routes.any { it.isDefaultRoute })
    } catch (_: Throwable) { false }

    fun wifiLink(ctx: Context): WifiLink? {
        /* ★★★ 3.21.61（用户「我就获取一个 WiFi 信号值，你一直在后台给我拉定位权限」）：
           两道闸，专治「系统权限管理里位置一直被访问」：

           ① **10 秒缓存**：判定循环 15 秒一轮、加上亮屏/心跳，实际每分钟要读 6~10 次。
              WiFi 信号变化本来就慢，10 秒缓存对判定没有任何影响；
              网络真变了（连上/断开）由 QinlApp 的 WiFi 广播调 [invalidateWifiCache] 立刻作废。
           ② **Android 13+ 不再走 `WifiManager.connectionInfo`**：
              那条是 deprecated 路径，系统仍按「位置」审计 —— 即使已经给了
              NEARBY_WIFI_DEVICES（neverForLocation），它每调一次就记一次位置访问。
              13+ 有 `transportInfo` 就够读 SSID/RSSI，直接跳过老路径。 */
        val nowMs = System.currentTimeMillis()
        if (wifiCacheValid && nowMs - wifiCacheAt in 0..WIFI_CACHE_MS) return wifiCache

        /* ★★★ 3.23.97 → 3.24.32（用户）修订：「不限 WiFi 名」模式从「完全不碰 transportInfo」
           改成「只读 `WifiInfo.rssi`、不读 `ssid`」。
           · 位置敏感的是 SSID/BSSID（脱敏、审计都在这上面）—— `getRssi()` 不是位置敏感字段，
             Android 9+ 无定位权限也能读，不触发位置访问记录；
           · 3.23.97 的旧口径让该模式下 rssi 恒 -127，用户设的 `bgstop.wifiRssi` 门槛形同虚设
             （诊断包 WIFI断扫失效-20261118 实锤：门槛 -80 设了等于没设）；
           · 3.24.02 的「本机热点不算连 WiFi」判定不受影响：接口名判据零成本且与 anyOnly 无关。 */
        val anyOnly = bgWifiAny(ctx)

        /* ★ 3.24.02：定位权限提前算 —— 决定 `connectionInfo` 这次能不能信（见 [staDisconnected]）。 */
        val hasFine = try {
            androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        /* ★★★ 3.24.02（用户 2026-11-16）：
              「选 WiFi 抑制开启，不选 WiFi 名这个按钮后，手机开启热点也会被识别成连接 WiFi」

            → 根因：手机自己开热点（AP 模式）时，系统也会给 AP 注册一个 `TRANSPORT_WIFI` 网络
              （接口 `ap0` / `swlan0` / `wlan1`…），遍历 `allNetworks` 就把它当成"连着 WiFi"。

            这里先问一句「STA 是不是明确没连」：AP 模式下 `WifiManager.connectionInfo.networkId == -1`。
              ⚠ **只在有定位权限时才敢读、才敢下结论** —— Android 12+ 没有定位权限时
                `networkId` 会被系统脱敏成 -1，照着判会把「真连着 WiFi」也当成没连，
                WiFi 停扫直接全废（这正是 3.21.61 当初绕开 connectionInfo 的原因）。
              没有权限 ⇒ 不读、不下结论（false），退回接口名判据。

            ★ **懒计算**：只有真遇到 WIFI 网络、且接口名不像 AP 时才读一次。
              没有连 WiFi 也没有热点的常态下，`connectionInfo` 一次都不会被调用 ——
              不能因为修这个 bug 又把 3.21.61 那个「后台一直拉定位」的投诉带回来。 */
        val staDisconnected: Boolean by lazy {
            if (!hasFine) false else try {
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                @Suppress("DEPRECATION")
                val id = wm?.connectionInfo?.networkId ?: -1
                id == -1
            } catch (_: Throwable) { false }
        }

        var ssid = ""
        var rssi = -127
        /** 只要确认「确实关联着某个 AP」就置真 —— 与能不能读到名字无关。 */
        var linkUp = false
        /* ★★★ 3.21.63：诊断用 —— 两条读取路径各自拿到的**原始 SSID 字符串**。
           只在「判定因为读不到名字而失败」时限频打进日志，平时不写，不刷屏。 */
        var tiRaw = "(未调用)"
        var ciRaw = "(未调用)"
        /* ★ 3.24.02：被识别成「本机热点」而跳过的 WiFi 网络数（诊断用）。 */
        var apSkips = 0
        /* ★ 3.24.33：anyOnly 下被跳过的「无有效信号」WIFI 网络数（诊断用，热点第二道判据）。 */
        var noSigSkips = 0

        // ── ① 现代路径：遍历**所有**网络找 WIFI transport。
        // ★★★ 3.20.72 修：这里原来只查 `cm.activeNetwork`，正是「连着 WiFi 却显示未连接」的本体。
        //   WiFi 连上但**没外网**（家里路由器没拨号 / 公司要 portal 认证 / 内网只有车机和 NAS /
        //   路由器只做局域网）时，Android 会把**默认网络**判给蜂窝，
        //   activeNetwork 就不再是 WiFi 了 ⇒ `hasTransport(WIFI)` = false ⇒ 返回 null
        //   ⇒ 界面写"未连 WiFi"、WiFi 停扫场景全部不命中、功能看着像坏的。
        //   **默认网络 ≠ 唯一网络**，必须遍历全部网络。
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            if (cm != null) {
                @Suppress("DEPRECATION")
                val nets = cm.allNetworks
                if (nets != null) {
                    for (n in nets) {
                        val cap = cm.getNetworkCapabilities(n) ?: continue
                        if (!cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                        /* ★ 3.24.02：本机热点不算「连着 WiFi」。两条判据任一条成立就跳过：
                             ① 接口名命中 AP 前缀（ap0 / softap0 / swlan0 / p2p0 / wlan-ap…）；
                             ② STA 明确未连（有定位权限时才可用，见上面 staDisconnected）。
                            用 continue 而不是 break —— 跳过 AP 之后可能还有真的 STA 网络。
                            ⚠ 顺序：先算接口名（零成本），**接口名命中就不去读 connectionInfo**
                              —— 少一次位置敏感字段访问。 */
                        val apIface = isSelfHotspotIface(cm, n)
                        if (apIface || staDisconnected) { apSkips++; continue }
                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                            val ti = try { cap.transportInfo as? android.net.wifi.WifiInfo } catch (_: Throwable) { null }
                            val tiRssi = if (ti == null) -127 else try { ti.rssi } catch (_: Throwable) { -127 }
                            /* ★★★ 3.24.33（诊断包「开了不限WiFi名后，启动手机热点，也会停止扫描
                               -20261118-195523」实锤，小米 24117RK2CC / API 37）：
                               anyOnly 下 transportInfo 拿不到 WifiInfo、或 rssi 无效（-127/0）的
                               WIFI 网络**不是真 STA 连接** —— 是本机热点 AP 网络。
                               · 3.24.02 的接口名判据覆盖不到热点叫 `wlan1` 的机型（小米高通方案
                                 STA=wlan0 / AP=wlan1，名字上没有 AP 特征）；
                               · STA 判据（connectionInfo.networkId==-1）需要定位权限，
                                 关权限用户用不了（脱敏 networkId 恒 -1，不敢下结论）；
                               · 该 AP 网络落到 anyOnly 降级「仅按连接停扫」→ 误停。
                               真凭据：rssi 是非位置敏感字段（3.24.32 已定案，Android 9+ 免权限），
                               真 STA 连接的 transportInfo 恒有 WifiInfo 且 rssi 有效；
                               热点 AP 网络两者都拿不到（诊断包实锤 transportInfo=(null) rssi=-127）。
                               → 跳过该网络继续找（continue 不 break —— 跳过 AP 后可能还有真 STA）。
                               ⚠ 只限 anyOnly：名单模式靠 SSID 匹配，rssi 无效时仍有「仅按 SSID 判定」
                                 兜底，行为不变。 */
                            if (anyOnly && (ti == null || tiRssi == -127 || tiRssi == 0)) {
                                /* ★★★ 3.24.41（用户 2026-11-19「3.24.12 不用开定位也能抑制，
                                   现在关定位后任意 WiFi 模式不停止了」）：
                                   3.24.33 这条「无 rssi ⇒ 一定是热点」太绝对。**没有定位权限时**
                                   有些 ROM（OnePlus/OPPO，API 37）的 transportInfo 直接给 null，
                                   真 STA 连接也会落进这里 ⇒ 被判成"未连 WiFi" ⇒ 任意模式永不生效。
                                   补一条**零权限**的真 STA 判据：接口名不像 AP，且这条链路
                                   有 DNS 或有默认路由（热点 AP 接口是网关本身，两样都没有）。
                                   命中 ⇒ 确认是真 STA，只是读不到 rssi（见 wifiPauseActive 的降级）。 */
                                if (looksLikeRealSta(cm, n)) {
                                    linkUp = true
                                    tiRaw = "(rssi不可读·按STA确认)"
                                    break
                                }
                                noSigSkips++
                                continue
                            }
                            linkUp = true
                            /* ★ 3.24.32：anyOnly 只取 rssi、不碰 ssid —— 名字才是位置敏感字段。
                               诊断串也不记原文，写「(不读名字)」占位。 */
                            tiRaw = if (anyOnly) "(不读名字)" else if (ti == null) "(null)" else try { ti.ssid ?: "(null)" } catch (_: Throwable) { "(异常)" }
                            if (ti != null) {
                                if (!anyOnly) try {
                                    val s = (ti.ssid ?: "").removeSurrounding("\"")
                                    if (s.isNotEmpty() && s != "<unknown ssid>") ssid = s
                                } catch (_: Throwable) {
                                }
                                rssi = tiRssi
                            }
                        } else {
                            linkUp = true
                        }
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        }

        // ── ② 兜底：WifiManager（**Android 13+ 一律跳过**）。
        // ★★★ 3.20.72 修：原来"ssid 读不到就直接 return null"，把这一整段兜底跳过了 ——
        //   API 29 以下根本没有 transportInfo，老机型等于**这条功能从来没生效过**。
        // ★★★ 3.21.61：13+ 上 `connectionInfo` 是 deprecated 且仍按位置审计 ——
        //   这是「一直在拉定位」的直接来源。
        // ★★★ 3.21.63：条件再改一次 —— **13+ 且没有定位权限**时才跳过。
        //   理由：定位权限一旦给了，`connectionInfo` 就不再产生"越权访问"记录，
        //   它可以作为 `transportInfo` 的对照（有些 ROM 的 TransportInfo 会被提前脱敏）。
        //   没有定位权限时仍然不调它 —— 那是纯粹的位置审计噪音，读到的也只会是
        //   `<unknown ssid>`，官方文档已明确。
        //   ★ 3.24.02：`hasFine` 已提到函数开头（判本机热点要用），这里不再重复定义。
        val skipLegacy = android.os.Build.VERSION.SDK_INT >= 33 && !hasFine
        if (!anyOnly && !skipLegacy) try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            if (wm != null) {
                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                if (info != null) {
                    ciRaw = try { info.ssid ?: "(null)" } catch (_: Throwable) { "(异常)" }
                    @Suppress("DEPRECATION")
                    val nid = info.networkId
                    if (nid != -1) linkUp = true
                    if (ssid.isEmpty()) {
                        try {
                            val s = (info.ssid ?: "").removeSurrounding("\"")
                            if (s.isNotEmpty() && s != "<unknown ssid>") ssid = s
                        } catch (_: Throwable) {
                        }
                    }
                    if (rssi == -127 || rssi == 0) {
                        try { rssi = info.rssi } catch (_: Throwable) {
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        val result = if (!linkUp) null else {
            // ★ 连着但名字读不到 ⇒ 返回空 ssid 的对象，**不许假装没连**：
            //   调用方要如实告诉用户"已连 WiFi，但系统不给名字，去开精确位置"，
            //   否则用户永远查不出为什么 WiFi 停扫不生效。
            val nameKnown = ssid.isNotEmpty() && ssid != "<unknown ssid>"
            WifiLink(if (nameKnown) ssid else "", rssi, rssi != -127 && rssi != 0)
        }
        // ★ 3.21.61：连同 null 一起缓存 —— 「没连 WiFi」也是稳定结论，同样不必 15 秒重读一次。
        wifiDiag = "linkUp=$linkUp｜transportInfo=$tiRaw｜connectionInfo=$ciRaw｜rssi=$rssi｜FINE=$hasFine" +
            "｜热点跳过=$apSkips｜无信号跳过=$noSigSkips" +
            // 只有真碰到热点相关判定时才回读 STA 状态（否则会白读一次 connectionInfo）
            (if (apSkips > 0) "｜STA未连=$staDisconnected" else "")
        wifiCache = result
        wifiCacheAt = System.currentTimeMillis()
        wifiCacheValid = true
        return result
    }

    /**
     * ★ 3.21.61：WiFi 读取缓存。
     * ★ 3.26.73（用户「WiFi 抑制停启不灵敏」）：10 秒 → **3 秒**。
     *   10 秒的代价在停采切换那一刻最明显：WiFi 刚连上 / 刚断开，判定仍读旧缓存，
     *   要等下一次网络事件或缓存过期才翻转 —— 体感就是"点了没反应"。
     *   3 秒对系统调用（allNetworks + capabilities）是可接受的开销，且网络事件仍会即时作废。
     */
    private const val WIFI_CACHE_MS = 3_000L

    @Volatile
    private var wifiCache: WifiLink? = null

    @Volatile
    private var wifiCacheAt = 0L

    @Volatile
    private var wifiCacheValid = false

    /** 网络连通性变化（连上/断开/切换）时调用 —— 下一次 wifiLink 立刻重新读，不吃缓存。 */
    fun invalidateWifiCache() {
        wifiCacheValid = false
    }

    /**
     * ★★★ 3.21.63：上一次 wifiLink 的原始读数（两条路径各自拿到的 SSID 原文）。
     *
     * 存在的唯一目的：**把「读不到 WiFi 名」从猜测变成可核对的事实**。
     * 判定失败时由 [wifiPauseActive] 限频（60s 一次）写进日志：
     *   · `transportInfo` 与 `connectionInfo` 都是 `<unknown ssid>` ⇒ 权限没给到位；
     *   · 一个有名字一个没有 ⇒ 该 ROM 在某条路径上额外脱敏，可按结果改走另一条；
     *   · 两个都有名字但判定仍失败 ⇒ 问题不在读取，在场景匹配（名字对不上）。
     */
    @Volatile
    var wifiDiag: String = ""
        private set

    /** 诊断日志节流（60 秒一次，避免 15 秒一轮的判定把日志刷满）。 */
    @Volatile
    private var wifiDiagLogAt = 0L

    /**
     * 停扫判定的**迟滞内存态**：true = 上一次判定为「信号够强，可以停扫」。
     * 只活在本进程内 —— 进程被杀后复位成 false（= 用进入门槛重新判一次），
     * 这是有意的：重启后宁可多扫一次，也不要继承一个可能已经过期的"继续停"决定。
     */
    @Volatile
    private var wifiRssiAbove = false

    /**
     * ★★★ 3.20.68：迟滞记忆**属于哪一条场景**。
     *
     * 多场景之后 `wifiRssiAbove` 不能再是全局的：家里门槛 -50、公司 -75，
     * 从家里走到公司时如果继承"信号够强"这个结论，公司的 -70 就会被当成可以停扫
     * ⇒ 人正在往车那边走，后台却停着。所以 SSID 一换就把记忆清掉，用新场景的进入门槛重判。
     */
    @Volatile
    private var wifiHoldSsid = ""

    /**
     * ★★★ 3.26.108（用户 2026-11-29「特定 WiFi 信号阈值设置不起作用」）：
     * **上一次判定用的门槛**。门槛一改就把迟滞重置，否则新门槛会被旧状态掩盖。
     *
     * 现场形状：已经在停扫（`wifiRssiAbove=true`）时把门槛从 -80 调到 -70，
     * 旧写法继续用「旧状态推出来的退出门槛 -75」判 —— 只要信号在 -75~-70 之间，
     * 判定结果和调门槛之前**一模一样**，用户看到的就是「改了没用」。
     * 现在门槛一变 ⇒ 清 `wifiRssiAbove`，按新的进入门槛重判一次（并落一条日志，
     * 让「设置有没有生效」以后不用猜）。
     */
    @Volatile
    private var wifiHoldThr = Int.MIN_VALUE

    /** 不限名字模式的迟滞 key（它没有 SSID，用一个不会撞名的占位）。 */
    private const val WIFI_HOLD_ANY = "#any"

    private fun noteHold(key: String, thr: Int) {
        if (wifiHoldSsid == key && wifiHoldThr == thr) return
        if (wifiHoldThr != Int.MIN_VALUE && wifiHoldThr != thr) {
            try {
                com.qinl.car.pub.AppLog.add(
                    "WiFi 停扫门槛变化：${if (key == WIFI_HOLD_ANY) "不限名字" else key} " +
                        "${wifiHoldThr} → $thr dBm，迟滞重置、按新门槛重判"
                )
            } catch (_: Throwable) {
            }
        }
        wifiHoldSsid = key
        wifiHoldThr = thr
        wifiRssiAbove = false
    }

    /**
     * ★★★ 3.20.68：**信号是不是正贴在门槛边上**（|rssi − hold| < 8dB）。
     *
     * 只给 [com.qinl.car.pub.AutoPause.recheckIntervalMs] 用：贴边说明人正在门口/楼道里
     * 往外走，这一段最需要及时恢复扫描（自动解锁就靠它）。这种时候复核闹钟不许退避，
     * 否则"为了省电把解锁掐掉"，本末倒置。
     */
    @Volatile
    var wifiNearEdge: Boolean = false
        private set

    /** 仅给诊断/日志用：上一次判定为什么停/不停。 */
    @Volatile
    var wifiVerdict: String = ""
        private set

    fun bgWifiSsids(ctx: Context): String = try {
        prefs(ctx).getString(BG_WIFI_SSIDS, "") ?: ""
    } catch (_: Throwable) {
        ""
    }

    fun setBgWifiSsids(ctx: Context, v: String) {
        try { prefs(ctx).edit().putString(BG_WIFI_SSIDS, v.trim()).apply() } catch (_: Throwable) {}
    }

    fun bgSchedOff(ctx: Context): String = try {
        prefs(ctx).getString(BG_SCHED_OFF, "") ?: ""
    } catch (_: Throwable) {
        ""
    }

    fun setBgSchedOff(ctx: Context, v: String) {
        try { prefs(ctx).edit().putString(BG_SCHED_OFF, v.trim()).apply() } catch (_: Throwable) {}
    }

    /**
     * 现在连着的 WiFi 在不在某个**可用场景**里，且信号够那条场景的门槛。
     *
     * ★★★ 3.20.68：从「一份名单 + 一个全局门槛」改成「多场景、每条自带门槛」。
     *   旧口径表达不了"家里路由器 -50 / 公司 AP -70"这种事，一个全局门槛必然一头误停一头白扫。
     *   现在是"或"：任一场景命中 ⇒ 停扫；SSID 不命中任何场景 ⇒ 照常扫描。
     */
    fun wifiPauseActive(ctx: Context): Boolean {
        wifiNearEdge = false

        /* ★ 3.24.32 定案修订（用户「只要用户用 WiFi 抑制，就不要占用蓝牙了」）：
           曾在此加过「直连 LIVE → 不停扫」豁免，**撤**。WiFi 抑制生效就是生效，
           直连该停就停（enterIdleMode 会一并停掉），锁车/解锁由云端兜底，不占蓝牙。
           门口抖动的正解是下面任意模式的信号门槛 + 5dB 迟滞（-90 < -80 本来就不停），
           不需要「直连豁免」来救。 */

        /* ★★★ 3.23.97 → 3.24.32（用户四条定案）：「不限 WiFi 名」模式也判信号值。
           旧口径只看「连着就停」，用户设的 `bgstop.wifiRssi` 门槛形同虚设
           （诊断包实锤：门槛 -80、门口 WiFi 实测 -90，照样停扫把 NEAR 掐死）。
           新口径：
           · 有信号值（API 29+，wifiLink 只读 rssi 不读名字，免定位权限）→
             用全局门槛 `bgstop.wifiRssi` + 进入/退出迟滞 + 贴边判定，
             与场景模式同一套逻辑（ BG_WIFI_RSSI_HYST / wifiNearEdge）；
           · 读不到信号值 → **不停**（★3.24.33：旧降级「仅按连接停扫」被小米热点实锤
             误停打穿 —— AP 网络读不到 rssi 却被当成连接。任意模式只认信号门槛，
             读不到就不停；wifiLink 已把无效网络跳过，这里是双保险）。 */
        if (bgWifiAny(ctx)) {
            val link = wifiLink(ctx)
            if (link == null) {
                wifiVerdict = "未连 WiFi（不限名字模式）"
                wifiRssiAbove = false
                wifiHoldSsid = ""
                return false
            }
            if (!link.rssiKnown) {
                /* ★★★ 3.24.41（用户 2026-11-19）：恢复 3.24.12 的兜底。
                   3.24.33 为了修「开热点被当成连 WiFi」，把「读不到 rssi」一律判成热点 ⇒
                   **关定位权限的真 STA 用户整条任意模式全废**（3.24.12 时只要连着就停）。
                   现在 wifiLink 已经用零权限判据（DNS / 默认路由）把真 STA 认出来了，
                   走到这里 = 确认连着真 WiFi、只是这条 ROM 不给 rssi ⇒ 按「已连 WiFi」停扫。
                   门槛无法校验（没有读数），诊断里如实写明，不假装判过。 */
                wifiVerdict = "已连 WiFi（信号值不可读，已确认是真 STA）→ 停扫（门槛无法校验）"
                wifiRssiAbove = false
                wifiHoldSsid = ""
                return true
            }
            val enter = bgWifiRssi(ctx)
            /* ★ 3.26.108：门槛改了就重置迟滞（否则新门槛被旧状态掩盖，看着像没生效）。 */
            noteHold(WIFI_HOLD_ANY, enter)
            val exit = enter - BG_WIFI_RSSI_HYST
            val hold = if (wifiRssiAbove) exit else enter
            val ok = link.rssi >= hold
            wifiNearEdge = kotlin.math.abs(link.rssi - hold) < 8
            /* ★★★ 3.24.65（用户 2026-11-20）：「描述里一直显示 80 和 85，两个数打架。」
               旧文案只写「门槛 $enter」，可实际比的是 $hold —— 已经在停采时 hold = enter−5
               ⇒ 界面上出现「-54dBm ≥ -85（门槛 -80）」，用户以为门槛被谁改了。
               现在把两个数各自说清：门槛 = 进入值，退出值 = 门槛 −5dB。 */
            wifiVerdict = if (ok) {
                "已连 WiFi ${link.rssi}dBm ≥ $hold → 停扫（门槛 $enter，退出值 $exit；" +
                    "已在停采时掉到 $exit 以下才恢复）"
            } else {
                "已连 WiFi ${link.rssi}dBm < $hold → 信号弱，照常扫描（门槛 $enter，退出值 $exit）"
            }
            wifiRssiAbove = ok
            wifiHoldSsid = ""
            return ok
        }

        val scenes = com.qinl.car.pub.BgScene.wifi(ctx).filter { it.usable }
        if (scenes.isEmpty()) {
            wifiVerdict = "未设 WiFi 场景"
            wifiRssiAbove = false
            wifiHoldSsid = ""
            return false
        }
        return try {
            val link = wifiLink(ctx)
            if (link == null) {
                wifiVerdict = "未连 WiFi"
                wifiRssiAbove = false
                wifiHoldSsid = ""
                return false
            }
            // ★★★ 3.20.72：连着但读不到名字 —— 不能当成"未连"（用户会以为 WiFi 功能坏了），
            //   也不能拿空 ssid 去 endsWith（恒真 ⇒ 随便哪个 WiFi 都命中场景 ⇒ 乱停后台）。
            if (link.ssid.isEmpty()) {
                /* ★★★ 3.21.63：这里必须把「为什么停不了」和「那怎么办」一次说清 ——
                   12+ 上这是**平台硬限制**（读 SSID 只认定位权限），不是用户没开某个开关。
                   旧文案让人去开「附近的设备 → WiFi」，开了也没用，属纯误导。 */
                val nowMs = System.currentTimeMillis()
                if (nowMs - wifiDiagLogAt >= 60_000L) {
                    wifiDiagLogAt = nowMs
                    val nearby = try {
                        androidx.core.content.ContextCompat.checkSelfPermission(
                            ctx, "android.permission.NEARBY_WIFI_DEVICES"
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    } catch (_: Throwable) { false }
                    val locOn = try {
                        (ctx.getSystemService(Context.LOCATION_SERVICE)
                            as? android.location.LocationManager)?.isLocationEnabled == true
                    } catch (_: Throwable) { false }
                    com.qinl.car.pub.AppLog.add(
                        "⚠ WiFi 名读不到 → 停扫无法匹配场景｜" + wifiDiag +
                            "｜附近的设备=" + nearby + "｜系统定位开关=" + locOn
                    )
                }
                wifiVerdict = "已连 WiFi，但读不到名字（" + wifiNameHint() +
                    "）→ WiFi 停扫无法匹配场景；可改用「定时停扫 / 充电停扫」"
                wifiRssiAbove = false
                wifiHoldSsid = ""
                return false
            }
            // ★★★ 3.21.79：SSID 场景匹配从「裸 endsWith」收紧成「带分隔符边界的前后缀」。
            //   旧口径三连等/后缀会把邻居家的 "xxHome" 也算进你的 "Home" 场景（乱停扫），
            //   反过来它声称能命中的「场景填 MyHome、实际连 MyHome-5G」其实 endsWith 根本
            //   匹配不上（前缀关系）。新规则见 [ssidMatch]。
            val hit = scenes.firstOrNull { ssidMatch(link.ssid, it.ssid) }
            if (hit == null) {
                wifiVerdict = "当前 ${link.ssid} 不在任何场景"
                wifiRssiAbove = false
                wifiHoldSsid = ""
                return false
            }
            // ★ 迟滞记忆跟着场景走（见 [wifiHoldSsid] / [wifiHoldThr]）
            noteHold(hit.ssid, hit.rssi)
            if (!link.rssiKnown) {
                // 读不到信号值：按 SSID 照旧停扫，但如实记下"没判信号"
                wifiVerdict = "${link.ssid}（信号值不可读，仅按 SSID 判定）"
                wifiRssiAbove = true
                return true
            }
            val enter = hit.rssi
            val exit = enter - BG_WIFI_RSSI_HYST
            val hold = if (wifiRssiAbove) exit else enter
            val ok = link.rssi >= hold
            // ★ 3.20.68：贴边判定（只喂复核退避，不参与"停不停"本身）
            wifiNearEdge = kotlin.math.abs(link.rssi - hold) < 8
            wifiVerdict = if (ok) {
                "${link.ssid} ${link.rssi}dBm ≥ $hold（本场景门槛 $enter）→ 停扫"
            } else {
                "${link.ssid} ${link.rssi}dBm < $hold（本场景门槛 $enter）→ 信号已弱，照常扫描"
            }
            wifiRssiAbove = ok
            ok
        } catch (t: Throwable) {
            wifiVerdict = "判定异常：" + (t.message ?: t.javaClass.simpleName)
            false
        }
    }

    /** 现在在不在**任一可用定时场景**里（支持跨午夜 + 星期；格式坏 ⇒ 该条不参与）。 */
    fun schedPauseActive(ctx: Context): Boolean {
        val now = com.qinl.car.pub.BgScene.nowMin()
        /* ★ 3.24.41：判定改用带星期的 timeHit(scene, …) ——
           「只在工作日停扫」现在真的只在周一到周五生效（周末照常扫描）。 */
        val dow = com.qinl.car.pub.BgScene.nowDow()
        return try {
            com.qinl.car.pub.BgScene.times(ctx).any {
                it.usable && com.qinl.car.pub.BgScene.timeHit(it, now, dow)
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 后台采集是否暂停 = 用户总开关 **或** 连着停扫 WiFi **或** 处于停扫时段。
     * ⚠ 追加在判定层（而不是改每个调用点）：onStartCommand 拒启、看门狗 return、
     *   onDestroy 不排复活闹钟 —— 所有现有判定点自动生效，一处不改。
     */
fun bgPaused(ctx: Context): Boolean {
    if (userPauseOn(ctx)) return true
    /* ★ 3.26.70：临时下车 / 媒体抑制全选两条停采判据已随媒体链路删除。 */
    /* ★★★ 分级短路抑制链（用户 2026-12-01 定案）—— 从省电到费电逐级短路：
         第 1 级 WiFi（零成本）：命中就停采，后面围栏/定时/充电一律不查。
         第 2 级 地理围栏（GMS 系统级低功耗）：离车超半径就停采，定时/充电不查。
         第 3 级 都不抑制：定时/充电，再往下才是真正 BLE 采集。
       ⚠ 必须写成显式 if 阶梯（不能用 || 连写）：|| 会连"后一级的判定"都执行，
         达不到"前一级拦住就不跑后一级"的省电目的。 */
    if (wifiPauseActive(ctx)) return true
    if (com.qinl.car.pub.GeoFence.suppresses(ctx)) return true
    return schedPauseActive(ctx) || chargePauseActive(ctx)
}

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.21.15（用户 2026-11-04）：「加入手机充电关闭采集开关，默认关，
    //   和定时 WiFi 功能一样 —— 不充电就开始采集」
    //
    // 语义：**开关打开后**，手机插着充电（充电中/已充满）⇒ 停采；
    //      拔掉充电器 ⇒ 立刻恢复采集。开关默认 **关**（= 这个功能不启用，充电也照采）。
    //
    // 为什么默认关：很多用户就是"上车把手机往无线充一放"，这时恰恰最需要采集
    //   （走近解锁、微动都要用）。只有明确"充电时别耗电"的人自己打开。
    // ══════════════════════════════════════════════════════════════════

    const val CHARGE_PAUSE = "ble_charge_pause"

    fun chargePauseOn(ctx: Context): Boolean =
        try { prefs(ctx).getBoolean(CHARGE_PAUSE, false) } catch (_: Throwable) { false }

    fun setChargePauseOn(ctx: Context, on: Boolean) {
        try { prefs(ctx).edit().putBoolean(CHARGE_PAUSE, on).apply() } catch (_: Throwable) {}
    }

    /** 手机此刻是否在充电（充电中 / 已充满都算）。读不到就当没充电（保守：别乱停）。 */
    fun isCharging(ctx: Context): Boolean = try {
        if (pluggedRecently()) {
            // ★★★ 3.21.23（用户 2026-11-04 诊断 diag-215929 实证）：
            //   **插上充电的那一刻，BatteryManager.isCharging 还是 false。**
            //   现场：21:53:23 收到 `ACTION_POWER_CONNECTED`，可系统电源状态要几秒后才翻转，
            //   于是当次判定 want=false ⇒ 什么都没停；一直到 72 秒后的心跳才补上休眠。
            //   ⇒ 广播到达后的 8 秒内直接按「在充电」算（拔线事件会把标记清零，不会反向误判）。
            true
        } else if (android.os.Build.VERSION.SDK_INT >= 23) {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            bm?.isCharging ?: false
        } else {
            val i = ctx.registerReceiver(
                null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
            )
            val st = i?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            st == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                st == android.os.BatteryManager.BATTERY_STATUS_FULL
        }
    } catch (_: Throwable) { false }

    /** 最近一次「插上充电」广播的时刻（0 = 从未 / 已拔）。 */
    @Volatile
    private var pluggedAt: Long = 0L

    /** 插电后的信任窗：这段时间内不再问系统电源状态（那时它还没翻过来）。 */
    private const val PLUG_TRUST_MS = 8_000L

    private fun pluggedRecently(): Boolean {
        val t = pluggedAt
        return t > 0L && System.currentTimeMillis() - t <= PLUG_TRUST_MS
    }

    /** 由充电广播接收器调用：插上置标记、拔掉清标记。 */
    fun notePowerEvent(connected: Boolean) {
        pluggedAt = if (connected) System.currentTimeMillis() else 0L
    }

    /**
     * ★★★ 3.21.31：**线还插着吗**（AC / USB / 无线，插着就算，不管电池此刻在不在充）。
     *
     * 现场（diag-20261105-192605 / PLATE_0027，19:15:58 插上充电）：
     *   19:17:58 正好 120 秒复核到点 → 判「条件已解除」→ 退出休眠 → 19:19:08 / 19:19:28 连采两次车况。
     *   而线一直插着（19:21:33 才拔）。
     *
     * 根因：原判据用 `BatteryManager.isCharging` —— 那是「电池此刻有没有电流进去」，
     *   不是「线插着没有」。77% 电量 + 120W 快充在功率调整/温控/涓流阶段会短暂返回 false，
     *   一瞬的 false 就足以让复核把休眠推翻。
     *
     * 改用 `ACTION_BATTERY_CHANGED` 粘性广播里的 `EXTRA_PLUGGED`：
     *   0=未插，1=AC，2=USB，4=无线 —— 只要不为 0 就是插着，语义和用户说的「充电时」一致。
     */
    fun isPlugged(ctx: Context): Boolean = try {
        if (pluggedRecently()) true
        else {
            val i = ctx.registerReceiver(
                null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
            )
            (i?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        }
    } catch (_: Throwable) { false }

    /** 充电停采是否**此刻生效** = 开关开着 且 线插着。 */
    fun chargePauseActive(ctx: Context): Boolean =
        chargePauseOn(ctx) && isPlugged(ctx)

    /** ★ 3.20.63：**用户总开关**是否关着（与 WiFi/定时那种"自动停"分开读）。
     *  只有总开关关的时候，WiFi 信号复核闹钟没必要排 —— 服务本来就该停，
     *  信号变强变弱结论都一样，排了就是每 5 分钟白唤醒一次。 */
    fun userPauseOn(ctx: Context): Boolean =
        try { prefs(ctx).getBoolean(BG_PAUSE, false) } catch (_: Throwable) { false }

    fun setBgPaused(ctx: Context, on: Boolean) {
        try { prefs(ctx).edit().putBoolean(BG_PAUSE, on).apply() } catch (_: Throwable) {}
    }

    // ── ★★★ 3.20.22：拉车门自动上电（2 选 1 指令） ──────────────────
    /** 拉门自动上电是否开启（**默认关**）。 */
    fun doorStart(ctx: Context): Boolean = prefs(ctx).getBoolean(DOOR_START, false)

    fun setDoorStart(ctx: Context, on: Boolean) {
        val e = prefs(ctx).edit().putBoolean(DOOR_START, on)
        /* ★ 3.24.13：二选一 —— 打开拉门上电就关掉解锁上电，反之亦然（见 [setUnlockStart]）。 */
        if (on) e.putBoolean(UNLOCK_START, false)
        e.apply()
    }

    /**
     * 拉门后发哪条指令：二选一，**默认上电**。
     * 存量值 `start`（3.20.27/3.20.28 存过的「启动」）与任何认不出的值一律归一成 [DOOR_START_CMD_POWER]，
     * 与前端 `app.js DOOR_START_CMDS` 的回落口径保持一致 —— 界面显示「上电」，实际发的也必须是上电那条路。
     */
    fun doorStartCmd(ctx: Context): String {
        val v = try { prefs(ctx).getString(DOOR_START_CMD, DOOR_START_CMD_POWER) } catch (_: Throwable) { null }
        return if (v == DOOR_START_CMD_AC) DOOR_START_CMD_AC else DOOR_START_CMD_POWER
    }

    fun setDoorStartCmd(ctx: Context, v: String) {
        val s = if (v == DOOR_START_CMD_AC) DOOR_START_CMD_AC else DOOR_START_CMD_POWER
        prefs(ctx).edit().putString(DOOR_START_CMD, s).apply()
    }

    /** 指令码的中文名（日志 / 台账 / 通知共用一套说法）。 */
    fun doorStartCmdCn(cmd: String): String = when (cmd) {
        DOOR_START_CMD_AC -> "开空调"
        else -> "上电"
    }

    // ── ★★★ 3.20.26：判据来源（云端 / 蓝牙 二选一）+ 云端起始延迟 ──────────

    /**
     * 拉门判据来源。只认 [DOOR_START_SOURCE_CLOUD] / [DOOR_START_SOURCE_BLE]，其它一律按 `ble`。
     *
     * ★★★ 3.24.80（用户 2026-11-21：「老要是判定只能走云端，车况这个建议我接受」）：
     *   **老钥匙 → 一律云端，无视存值。**
     *   不是偏好问题，是能力问题：老钥匙（`keyFamily=="legacy"`）的车机不认 0x02 上电帧
     *   （`CarActionRunner` 里 `legacyPwr` 直接跳过这一步），蓝牙判据哪怕读到
     *   「左前门 关→开」也上不了电 —— 用户选了「蓝牙车况」只会得到"拉门没反应"，
     *   而且这条路还白占着蓝牙写通道。
     *   ⚠ 只有 `legacy` 被强制：
     *     · `dk`      —— 一个字节都不动；
     *     · `unknown` —— 没授权过，判不出是不是老钥匙，不替用户决定。
     *   存值原样保留（[doorStartSourceStored]），换车/换钥匙类型后能自动恢复。
     */
    fun doorStartSource(ctx: Context): String {
        if (forceCloudForLegacy(ctx)) return DOOR_START_SOURCE_CLOUD
        return if (prefs(ctx).getString(DOOR_START_SOURCE, DOOR_START_SOURCE_BLE) == DOOR_START_SOURCE_CLOUD)
            DOOR_START_SOURCE_CLOUD else DOOR_START_SOURCE_BLE
    }

    /** ★ 3.24.80：原始存值（不套「老钥匙强制云端」）—— 只给日志 / 诊断说明用。 */
    fun doorStartSourceStored(ctx: Context): String =
        if (prefs(ctx).getString(DOOR_START_SOURCE, DOOR_START_SOURCE_BLE) == DOOR_START_SOURCE_CLOUD)
            DOOR_START_SOURCE_CLOUD else DOOR_START_SOURCE_BLE

    /** ★ 3.24.80：本车是否「老钥匙 ⇒ 上电只能云端」（见 [doorStartSource]）。 */
    fun forceCloudForLegacy(ctx: Context): Boolean =
        try { com.qinl.car.pub.CredentialManager.keyFamily() == "legacy" } catch (_: Throwable) { false }

    fun setDoorStartSource(ctx: Context, v: String) {
        val want = if (v == DOOR_START_SOURCE_CLOUD) DOOR_START_SOURCE_CLOUD else DOOR_START_SOURCE_BLE
        prefs(ctx).edit().putString(DOOR_START_SOURCE, want).apply()
        /* ★ 3.24.80：用户点「蓝牙车况」但本车是老钥匙 ⇒ 存下来（换车还能用），
           但当场告诉他这一版不会生效 —— 否则界面回跳会被当成"点了没反应"的 bug。 */
        if (want == DOOR_START_SOURCE_BLE && forceCloudForLegacy(ctx)) {
            try {
                com.qinl.car.pub.AppLog.add(
                    "拉门上电：已存「蓝牙车况」，但本车是老钥匙（车机不认上电帧）" +
                        "→ 运行期强制按云端执行（3.24.80）"
                )
            } catch (_: Throwable) {}
        }
    }

    fun doorStartSourceCn(ctx: Context): String =
        if (doorStartSource(ctx) == DOOR_START_SOURCE_CLOUD) "云端车况" else "蓝牙车况"

    /** 选云端时：解锁后延迟多久开始拉车况（毫秒）。★ 3.20.36 起 **0 = 解锁即开始**（见 [DOOR_START_CLOUD_DELAY_MS]）。 */
    fun doorStartCloudDelayMs(): Long = DOOR_START_CLOUD_DELAY_MS

    /**
     * 云端判据这一轮最多拉几次 —— 由窗口和节奏**算出来**，不再写死 5。
     *
     * 第 1 次在延迟到点那一刻立即拉，之后每 [DOOR_START_CLOUD_INTERVAL_MS] 一次
     * ⇒ 第 n 次的时刻 = 延迟 + (n-1)×间隔。要让最后一次不越过窗口：
     *   n_max = (窗 − 延迟) ÷ 间隔 = (60000 − 0) ÷ 1000 = **60 次**（最后一次落在 59s）。
     *
     * ⚠ 3.20.31 之前是硬编码 5 次 ⇒ 8 秒读完就放弃，两起现场（PLATE_0002 / PLATE_0005）
     *   都是「人还没走到车门，窗已经关了」。
     *
     * ★ 3.20.38 注：60 是**查询次数**；真采样次数约 30 次（每采到值要换新串号，见
     *   [DOOR_START_CLOUD_INTERVAL_MS] 注释）。别把 60 当成"看了 60 个不同时刻的车况"。
     */
    fun doorStartCloudMaxPolls(): Int =
        ((DOOR_START_CLOUD_WINDOW_MS - DOOR_START_CLOUD_DELAY_MS) / DOOR_START_CLOUD_INTERVAL_MS)
            .toInt().coerceAtLeast(1)

    /** 云端判据的布防窗 = [DOOR_START_CLOUD_WINDOW_MS]（固定 30s，与蓝牙判据同口径）。 */
    fun doorStartCloudWindowMs(): Long = DOOR_START_CLOUD_WINDOW_MS

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.20.32（用户 2026-10-27）：「自学习 首页启动获取到三次连续 0x02 失败后
    //   以后强制走云端。熄火也一样」
    //
    //   为什么需要：老车型车机**不认 0x02**（启动/上电）。实证（diag-20261027-104653，老钥匙）：
    //     同一条 LIVE 连路上 0x05 解锁 / 0x07 锁车 / 0x08 关空调 / 0x0c 关窗 回执全是
    //     `回显=xx 结果=1`，唯独 0x02 连续两次「控车回执超时 8000ms（车机未应答）」。
    //     ⇒ 不是链路问题、不是帧格式问题，是车机不认这个码。
    //   代价不只是白等 8 秒：一次超时会触发「判定长连接已被车机回收 → 主动断开重连」，
    //   把好好的 LIVE 链路掐掉（重新认证几秒）—— 现场点了两次启动，链路掉了两次。
    //
    //   学成口径（用户定：**连续 3 次失败**）：失败 +1、成功清零；满 3 次打上「不支持」标志，
    //   之后该动作**一次蓝牙都不试**、直接走云端。启动与熄火**各自独立**学（0x02 / 0x09 两个码）。
    //
    //   ⚠ 学成是**持久**的（存 prefs），但换车/清缓存会重新学 —— 见 WebBridge 的清缓存路径。
    // ══════════════════════════════════════════════════════════════════

    /** 连续失败几次判「本车蓝牙启动/熄火不可用」（用户定的 3 次） */
    const val BLE_POWER_FAIL_N = 3

    private const val BLE_START_FAIL_N = "ble_pwr_start_fail_n"
    private const val BLE_START_UNSUP = "ble_pwr_start_unsup"
    private const val BLE_OFF_FAIL_N = "ble_pwr_off_fail_n"
    private const val BLE_OFF_UNSUP = "ble_pwr_off_unsup"

    /**
     * ★★★ 3.21.81（用户 2026-11-09）：「支持 0x3D 的用户不加入这个判决 —— 因为支持 0x3D 的
     *   用户不会出现这种问题」。
     *
     * 0x3D 是车机主动推的车况帧；会推它 = 新车机 / 认码，`0x02`(启动) 与 `0x09`(熄火)
     * 都能正常受理，不存在「不认码」这个场景。对这种车做学习只会把偶然丢回执误判成
     * 「本车不支持」，所以**收到过一次 0x3D 就永久退出学习**（持久标记）。
     */
    private const val BLE_COND3D_SEEN = "ble_cond3d_seen"

    @Volatile private var cond3dSeenMem = false

    /** 本车是否收到过 0x3D（true ⇒ 启动/熄火自学习不参与）。 */
    fun cond3dSeen(ctx: Context): Boolean =
        cond3dSeenMem || try { prefs(ctx).getBoolean(BLE_COND3D_SEEN, false) } catch (_: Throwable) { false }

    /** 收到 0x3D 时置位（只写一次；内存短路后不再碰 prefs）。 */
    fun markCond3dSeen(ctx: Context) {
        if (cond3dSeenMem) return
        cond3dSeenMem = true
        try { prefs(ctx).edit().putBoolean(BLE_COND3D_SEEN, true).apply() } catch (_: Throwable) {}
        try { com.qinl.car.pub.AppLog.add("车机推过 0x3D（新车机）→ 启动/熄火自学习不参与") } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.26.51（用户 2026-11-25「DK 现在拿不到 0x3D 了，全部改成蓝牙实时车况判据」）：
     * 自学习「新车机永不参与」闸门的**订阅时代版**。
     *
     * 为什么必须有：原判据 [cond3dSeen] 靠「收到过 0x3D」置位，而订阅帧开启后
     * DK 车机基本不再推 0x3D ⇒ 标记永远打不上 ⇒ DK 偶发丢帧会被误学成
     * 「本车不支持蓝牙启动」→ 之后 start 全走云端（且持久，不重装清不掉）。
     *
     * 补充判据：见过 **DK 专属订阅帧**（0x32 锁位 / 0x36 档位 —— 老钥匙订阅走
     * so 密封只有 0x23+0x28，见 [com.qinl.car.pub.CarStateGate.dkLiveSeen]）。
     */
    fun condNewCarSeen(ctx: Context): Boolean =
        cond3dSeen(ctx) || try { com.qinl.car.pub.CarStateGate.dkLiveSeen() } catch (_: Throwable) { false }

    /** 本车蓝牙**启动**已判定不可用？（true ⇒ start 一律强制云端，一次蓝牙都不试） */
    fun bleStartUnsupported(ctx: Context): Boolean =
        try { prefs(ctx).getBoolean(BLE_START_UNSUP, false) } catch (_: Throwable) { false }

    /** 本车蓝牙**熄火**已判定不可用？ */
    fun bleOffUnsupported(ctx: Context): Boolean =
        try { prefs(ctx).getBoolean(BLE_OFF_UNSUP, false) } catch (_: Throwable) { false }

    /** 记一次**蓝牙启动**的实际结果（走蓝牙那条腿才调；云端结果不算）。 */
    fun noteBleStartResult(ctx: Context, ok: Boolean) = notePowerResult(ctx, ok, start = true)

    /** 记一次**蓝牙熄火**的实际结果。 */
    fun noteBleOffResult(ctx: Context, ok: Boolean) = notePowerResult(ctx, ok, start = false)

    /**
     * 失败累加 / 成功清零 / 满 [BLE_POWER_FAIL_N] 打标志。
     *
     * ★ 每次都要落一条 App 日志 —— 这是**它自己学出来的结论**，不许悄悄生效：
     *   用户看到"启动怎么突然走云端了"，日志里必须能查到是哪三次失败让他学的。
     */
    private fun notePowerResult(ctx: Context, ok: Boolean, start: Boolean) {
        val name = if (start) "启动" else "熄火"
        val kCnt = if (start) BLE_START_FAIL_N else BLE_OFF_FAIL_N
        val kUnsup = if (start) BLE_START_UNSUP else BLE_OFF_UNSUP
        val p = prefs(ctx)
        if (ok) {
            val had = p.getInt(kCnt, 0)
            val latched = p.getBoolean(kUnsup, false)
            if (had != 0 || latched) {
                p.edit().putInt(kCnt, 0).putBoolean(kUnsup, false).apply()
                log("蓝牙$name：成功一次 → 失败计数清零" + (if (latched) "，并撤销「本车不支持蓝牙$name」的判定" else "") + "（之前累计 $had 次）")
            }
            return
        }
        if (p.getBoolean(kUnsup, false)) return   // 已判定，不再刷日志
        val n = p.getInt(kCnt, 0) + 1
        if (n >= BLE_POWER_FAIL_N) {
            p.edit().putInt(kCnt, n).putBoolean(kUnsup, true).apply()
            log("蓝牙$name：连续 $n 次无应答 → **判定本车不支持蓝牙$name**，以后强制走云端（不再试蓝牙）")
        } else {
            p.edit().putInt(kCnt, n).apply()
            log("蓝牙$name：第 $n/$BLE_POWER_FAIL_N 次无应答（再失败 ${BLE_POWER_FAIL_N - n} 次就改走云端）")
        }
    }

    /** 换车 / 清缓存时把自学结论一并清掉（新车的车机能力未知，必须重新学） */
    fun resetPowerLearn(ctx: Context) {
        try {
            prefs(ctx).edit()
                .remove(BLE_START_FAIL_N).remove(BLE_START_UNSUP)
                .remove(BLE_OFF_FAIL_N).remove(BLE_OFF_UNSUP)
                .remove(BLE_COND3D_SEEN)
                .apply()
            cond3dSeenMem = false
        } catch (_: Throwable) {}
    }

    private fun log(msg: String) {
        try { com.qinl.car.pub.AppLog.add(msg) } catch (_: Throwable) {}
    }
}
