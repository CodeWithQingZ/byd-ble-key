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

    /** ★ 3.15.114「临时下车」：勾选时**暂停**走近自动解锁 / 离开自动锁车
     *  （不熄火、不动用户的 autoNear/autoFar 原设置；取消勾选即恢复原行为）。 */
    const val TEMP_PARK = "ble_temp_park"

    /**
     * ★★★ 3.16.22（用户 2026-10-16）：「**趋势解锁**」开关 —— 解锁方向改用
     * **趋势 + 曲率**判定（不看绝对信号强度），并隐藏示波器上的解锁阈值线。
     *
     *  用户原话：「加个按钮。如果用户选了趋势解锁，就隐藏解锁阈值的设置线，然后用趋势加曲率来判定。
     *            他选了之后就给他放出一个可以自定义趋势跨度的输入框。」
     *  以及：「好多人是可以用的呀，只是有部分人出现了这个问题，**你不能一刀直接切**。」
     *  ⇒ **默认关**。只有「手机揣兜 / 被遮挡 → 贴到车边也不解锁（罚站）」的用户自己开。
     */
    const val NEAR_TREND = "ble_near_trend"

    /** ★ 3.16.22：趋势跨度（回看多久算「提升量」）的自定义值，毫秒。 */
    const val NEAR_TREND_WIN = "ble_near_trend_win"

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
    //   ⚠ 默认值是 `start`（0x02），与官方 App「远程启动」同一个码 —— 见
    //     `BydNativeBtBridge.getCommandCodes()["START_ENGINE"]`。
    // ══════════════════════════════════════════════════════════════════

    /** 拉门自动上电总开关（默认关）。 */
    const val DOOR_START = "ble_door_start"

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
     * ⚠ 必须如实记一笔：官方 so 里**电源类只有一个码** `getCtrlCodeStartEngineNotToDrive` = 0x02
     *   （实车效果：档位 1→3），云端也只有 `RUNENGINENODRIVE`（启动引擎不挂挡）。
     *   所以曾经那个「启动」和现在的「上电」发出去的都是 0x02，**车上的效果一样**。
     *   差别只在链路：上电只发蓝牙（拉门的人就在车边，快、不进风控队列；蓝牙不通就如实记失败）。
     *   如果哪天拿到真正的「只通电不启动」独立码，改这里一处即可。
     */
    const val DOOR_START_CMD_POWER = "power"

    const val DOOR_START_CMD_AC = "ac_on"

    /**
     * 布防窗时长（毫秒）—— 解锁后多久之内拉门还算「这次上车的动作」。
     *
     * ★ 用户 2026-10-26 定案：「蓝牙默认 60 秒就够了」⇒ **180s → 60s**。
     *   实测正常上车从解锁到拉门都在十几秒内；1 分钟的窗足够，再长只是在拉长
     *   「误判成这次上车」的时间面。**只作用于蓝牙判据**（云端判据有自己的常量
     *   [DOOR_START_CLOUD_WINDOW_MS]，3.20.31 起两边都是 60 秒，语义统一）。
     */
    const val DOOR_START_WINDOW_MS = 60_000L

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.20.26（用户 2026-10-26）：「**云端 / 蓝牙 二选一**」
    //
    //   用户原话：「那就出个选项 云端蓝牙二选一。如果选云端，就让用户自定义解锁后延迟多少秒
    //             开始调取云端车况，默认3秒，之后间隔一秒一次，直到车辆开主驾驶门，
    //             最多调用5次。选蓝牙就默认现在的状态。自定义延时只出现在选云端后。」
    //
    //   背景（2026-10-26 三台车实证）：0x3D 车况帧不是每台车机都推 ——
    //     PLATE_0011 推（175 帧，拉门上电 6 次命中全成功）；
    //     PLATE_0007 / PLATE_0010 **一帧 0x3D 都没有**，35 次 op=0x01 查询连 0x2b 都不回。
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
     *   ⇒ 与蓝牙判据同一个 60 秒窗（[DOOR_START_WINDOW_MS]），语义统一：
     *   「解锁后 60 秒内拉门算这次上车的动作」。
     *
     *   旧版这里是「延迟 3s + 5 次×1s + 2s 余量 = 9s」——不是窗口，是**读完 5 次就收摊**，
     *   9 秒后 `armedAt=0` 彻底放弃、同一轮不再布防。两起现场都死在这个 9 秒上。
     */
    const val DOOR_START_CLOUD_WINDOW_MS = 60_000L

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

    /** ★ 3.16.22：趋势跨度默认值（毫秒）。见 [nearTrendWinMs]。
     *  ⚠ 2026-10-16 用户定：**默认 10 秒**（3.16.22 初版曾为 40 秒）。
     *     窗越短 ⇒ 基准越接近当前值 ⇒ 提升量越难达标 ⇒ 判据更**严**、更不容易误解锁；
     *     窗越长 ⇒ 基准更容易取到远处低值 ⇒ 更容易触发。默认取 10s = 偏保守。 */
    const val NEAR_TREND_WIN_DEF_MS = 10000L

    /** ★ 3.16.22：趋势跨度的合法区间（毫秒）—— 5 秒 ~ 5 分钟。 */
    const val NEAR_TREND_WIN_MIN_MS = 5000L
    const val NEAR_TREND_WIN_MAX_MS = 300000L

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

    /** 「临时下车」是否勾选（默认不勾 = 自动控制照常）。 */
    fun tempPark(ctx: Context): Boolean = prefs(ctx).getBoolean(TEMP_PARK, false)

    fun setTempPark(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(TEMP_PARK, on).apply()
    }

    /** ★ 3.16.22「趋势解锁」是否开启（**默认关** —— 不动存量用户的既有行为）。 */
    fun nearTrend(ctx: Context): Boolean = prefs(ctx).getBoolean(NEAR_TREND, false)

    fun setNearTrend(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(NEAR_TREND, on).apply()
    }

    /** ★ 3.16.22：趋势跨度（毫秒），默认 [NEAR_TREND_WIN_DEF_MS]，读写都夹在合法区间内。 */
    fun nearTrendWinMs(ctx: Context): Long =
        prefs(ctx).getLong(NEAR_TREND_WIN, NEAR_TREND_WIN_DEF_MS)
            .coerceIn(NEAR_TREND_WIN_MIN_MS, NEAR_TREND_WIN_MAX_MS)

    fun setNearTrendWinMs(ctx: Context, ms: Long) {
        prefs(ctx).edit()
            .putLong(NEAR_TREND_WIN, ms.coerceIn(NEAR_TREND_WIN_MIN_MS, NEAR_TREND_WIN_MAX_MS))
            .apply()
    }

    /** 自动化总状态：两个开关都开、且未勾「临时下车」才算开。 */
    fun autoAll(ctx: Context): Boolean = autoNear(ctx) && autoFar(ctx) && !tempPark(ctx)

    /** 一键开关「走近解锁 + 离开锁车」。@return 切换后的状态 */
    fun setAutoAll(ctx: Context, on: Boolean): Boolean {
        prefs(ctx).edit()
            .putBoolean(AUTO_NEAR, on)
            .putBoolean(AUTO_FAR, on)
            .apply()
        return on
    }

    // ── ★★★ 3.20.22：拉车门自动上电（2 选 1 指令） ──────────────────

    /** 拉门自动上电是否开启（**默认关**）。 */
    fun doorStart(ctx: Context): Boolean = prefs(ctx).getBoolean(DOOR_START, false)

    fun setDoorStart(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(DOOR_START, on).apply()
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

    /** 拉门判据来源。只认 [DOOR_START_SOURCE_CLOUD] / [DOOR_START_SOURCE_BLE]，其它一律按 `ble`。 */
    fun doorStartSource(ctx: Context): String =
        if (prefs(ctx).getString(DOOR_START_SOURCE, DOOR_START_SOURCE_BLE) == DOOR_START_SOURCE_CLOUD)
            DOOR_START_SOURCE_CLOUD else DOOR_START_SOURCE_BLE

    fun setDoorStartSource(ctx: Context, v: String) {
        prefs(ctx).edit()
            .putString(DOOR_START_SOURCE,
                if (v == DOOR_START_SOURCE_CLOUD) DOOR_START_SOURCE_CLOUD else DOOR_START_SOURCE_BLE)
            .apply()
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
     * ⚠ 3.20.31 之前是硬编码 5 次 ⇒ 8 秒读完就放弃，两起现场（PLATE_0002 / PLATE_0007）
     *   都是「人还没走到车门，窗已经关了」。
     *
     * ★ 3.20.38 注：60 是**查询次数**；真采样次数约 30 次（每采到值要换新串号，见
     *   [DOOR_START_CLOUD_INTERVAL_MS] 注释）。别把 60 当成"看了 60 个不同时刻的车况"。
     */
    fun doorStartCloudMaxPolls(): Int =
        ((DOOR_START_CLOUD_WINDOW_MS - DOOR_START_CLOUD_DELAY_MS) / DOOR_START_CLOUD_INTERVAL_MS)
            .toInt().coerceAtLeast(1)

    /** 云端判据的布防窗 = [DOOR_START_CLOUD_WINDOW_MS]（固定 60s，与蓝牙判据同口径）。 */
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
                .apply()
        } catch (_: Throwable) {}
    }

    private fun log(msg: String) {
        try { com.qinl.car.pub.AppLog.add(msg) } catch (_: Throwable) {}
    }
}
