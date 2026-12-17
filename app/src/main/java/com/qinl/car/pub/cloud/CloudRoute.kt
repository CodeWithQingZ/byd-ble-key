package com.qinl.car.pub.cloud

import com.qinl.car.pub.byd.BydLocal

/**
 * ★★★ 3.22.21：**云端通道唯一判据入口**。
 *
 * ## 为什么必须有这个文件
 *
 * 全工程有两套云端通道，彼此独立、凭据也不同源：
 *
 *   · [BydLocal]   —— 账号直连（`BYD_USERNAME` + `BYD_PASSWORD` 换 token）；
 *   · [WatchCloud] —— 扫码授权（watch 域 `sign_token` / `encry_token`，12 个端点）。
 *
 * 在这之前，「云端能不能用」这件事被**各自为政地判了十几遍**，而且判据互相矛盾：
 * `BleScanService` 一处按账号判、一处按扫码判；`CloudLockChain` 三处直接调 `BydLocal.awaitState`
 * （账号域专有）；`WebBridge` 一处按账号判就把整条后续路径 return 掉。
 *
 * 后果是**扫码用户被系统性地判成"未配云端"**：
 *   · 弱信号时不敢跳云端，硬着头皮拿去建连（必超时）；
 *   · 锁车复核、关窗 283 等待全部抛 `NotConfigured`，一律走 catch 的 false 分支；
 *   · 检查更新直接 return。
 *
 * ★★★ 3.26.131（用户 2026-12-06）**优先级反转**：「把云端改成账户登录版本 ——
 * 账户登录这边云端服务器是好的，手表（扫码）这边的服务器有问题」。
 * 之前的「账户线以后也不会走」是 2026-11-12 的旧口径，作废。
 * 现在：**有账户就走账户**（车况 / 云端控车 / 蓝牙钥匙都走账户直连），
 * 扫码（watch 域）只在两处用：①账户对这台车没有蓝牙钥匙权限时的授权兜底；
 * ②本机根本没有账户凭据的老扫码用户。判据仍是本文件的 [ready] / [label]。
 *
 * ## 铁律
 *
 * 1. **不准再用 `BYD_USERNAME.isNotBlank()` 当"云端可用"** —— 它只是账号线的半个条件
 *    （有用户名没密码也返回 true，实际必失败）。要问就 `CloudRoute.ready()`。
 * 2. 扫码判据用 [WatchCloud.hasSession]（严格版：验 `sign_token` + `encry_token` 都在），
 *    **不用** `WatchQrService.hasSession()`（宽松版：key 非空即 true，会话作废也照样 true）。
 * 3. 通道优先级：**有账户走账户**；没有账户才走扫码（见 3.26.131 说明）。
 */
object CloudRoute {

    /**
     * ★★★ 3.26.169（用户拍板「做下」）：**账号线会话失效登记**（9002/9003 收口的账号线半边）。
     * 9002/9003 是**端点级、不可自愈**的「登录失效，请重新登录」——再打多少次都不会变好
     * （扫码线同款语义 3.24.16 已登记进 [WatchCloud.isLoginLost]，账号线一直没登记）。
     * 登记后 [ready] 立即翻 false：所有「要不要跳云端」的路径不再空跑。
     * 自愈唯一途径 = 一条 code=0 的成功响应（重新登录后第一个请求即清）。
     */
    @Volatile private var accountLostAt: Long = 0L

    fun markAccountLost() {
        if (accountLostAt == 0L) {
            accountLostAt = System.currentTimeMillis()
            com.qinl.car.pub.AppLog.add("[云] ⚠ 账号线会话失效（9002/9003）→ 云端通道判定收口：不再跳云端，直到重新登录成功")
        }
    }

    fun markAccountOk() {
        if (accountLostAt != 0L) {
            accountLostAt = 0L
            com.qinl.car.pub.AppLog.add("[云] ✓ 账号线请求成功 → 会话失效解除")
        }
    }

    /** 账号线是否处于「已判失效」状态。 */
    fun accountLost(): Boolean = accountLostAt > 0L

    /** 账号直连是否可用（用户名 + 密码都齐）。 */
    fun hasAccount(): Boolean = try {
        BydLocal.isConfigured()
    } catch (_: Throwable) {
        false
    }

    /** 扫码授权会话是否可用（严格版）。 */
    fun hasWatch(): Boolean = try {
        WatchCloud.hasSession()
    } catch (_: Throwable) {
        false
    }

    /**
     * 云端任意通道可用 —— **这是全工程唯一应该用来判断"要不要跳云端"的入口**。
     *
     * 旧代码里的 `CredentialManager.get(BYD_USERNAME).isNotBlank()` 必须全部换成它。
     *
     * ★★★ 3.26.169：ready() 从「凭据在不在」升级为「凭据在不在 **且该线没被判失效**」。
     * 两条线各自独立判死：账号失效不影响扫码、扫码失效不影响账号（2026-12-06 请示、
     * 2026-12-08 用户拍板）。失效后这里直接 false，调用方不再发起注定失败的云端往返。
     */
    fun ready(): Boolean =
        (hasAccount() && !accountLost()) || (hasWatch() && !WatchCloud.isLoginLost())

    /** 当前实际会走哪条：`account` / `watch` / `none`。只用于日志。 */
    fun label(): String = when {
        hasAccount() && !accountLost() -> "account"
        hasWatch() && !WatchCloud.isLoginLost() -> "watch"
        else -> "none"
    }

    /**
     * 拉一份车况。产出与 [BydLocal.toAppBrief] 同构，界面零改动。
     *
     * @param force     仅账号线有意义（跳过 8 秒刷新地板）；扫码线忽略。
     * @param minTimeMs 仅扫码线有意义（要求快照晚于该时刻，锁车复核用）。
     *                  账号线需要「这一刻的真值」时请显式传 `force = true` —— 不要把
     *                  minTimeMs 当 force 用：门控验证窗每 2 秒一轮，account 线若每轮都
     *                  真触发就是 30 秒内十几次云端往返，必撞 code=224。
     * @param pollMax   仅扫码线有意义（本次最多查几轮）；账号线由 BydLocal 内部节流决定。
     *
     * ★★★ 3.26.132：**车况一律走这里**。之前 `BleScanService` / `CarActionRunner` /
     * `WebBridge` / `MicroRemoteGate` 共有 5 处直接 `WatchCloud.brief()` —— 账户登录
     * 用户没有扫码会话，这些路径恒失败：后备箱门位空、锁车复核无云端、临时下车不豁免。
     * 账户登录是现在的主线，这些地方必须按 CloudRoute 自选通道。
     */
    suspend fun brief(
        force: Boolean = false,
        minTimeMs: Long = 0L,
        pollMax: Int = 6,
        wake: Boolean = true,   // ★ 3.26.141+：false=后台静默取数，绝不唤醒车机（账号线有效，扫码线忽略）
    ): Map<String, Any?> =
        if (hasAccount() && !accountLost()) BydLocal.brief(force, wake)
        else WatchCloud.brief(minTimeMs, pollMax)

    /**
     * ★★★ 2026-12-07：车辆位置（地理围栏数据源）—— 与车况同口径，**账号域优先**。
     *
     * 之前 [com.qinl.car.pub.LocationScheduler] 里是「watch 优先、失败回退账号域」：
     * 账户登录是当前主线（3.26.131 起，watch 服务器有问题），账户用户根本没有扫码
     * 会话 ⇒ watch 必失败一次才回退，白跑一趟 + 日志噪声。现在按本文件铁律统一成
     * 「有账户走账户」：
     *   · 有账户 → [BydLocal.gps]（账号域 `/vehicleInfo/gps/locationRequestService`）；
     *   · 无账户的老扫码用户 → [WatchCloud.gpsLocation]（watch 域兜底）。
     *   （收敛后由 [com.qinl.car.pub.VehicleLocation.fetch] 统一实现此选择。）
     *
     * 两条线返回 Map 的键名已对齐（`latitude` / `longitude` / `gpsTimeStamp`），
     * 上层 LocationScheduler 的多字段兼容解析无需改动。异常照旧向上抛，
     * 由 LocationScheduler 的 fail-open catch 兜底，不在这里吞。
     *
     * ★★★ 收敛（见 VehicleLocation）：通道选择与去重缓存已上移到唯一内核
     *   [com.qinl.car.pub.VehicleLocation.fetch]，本方法退化为薄转发，保持调用点不变。
     *   force 语义透传：用户主动/围栏关键事件=true 跳过去重窗。
     */
    suspend fun vehicleLocation(force: Boolean = false): Map<String, Any?> =
        com.qinl.car.pub.VehicleLocation.fetch(force)

    /**
     * 下发一条云端指令。两条线的 `command` 签名一致（name + args）。
     *
     * ★★★ 3.26.175：返回值带 `_via`（实际走的通道 "account"/"watch"）。
     *   `off` 两条线**能力不同**——账户域 REMOTEPOWER 是真下电，扫码域 CLOSEAIR 只关空调；
     *   车况复核（CloudAckConfirm）必须按实际通道判语义，否则就会拿「空调关」
     *   给「发动机还开着」的账户域熄火谎报成功（工单 QL-20261209 反馈实锤）。
     *   仅 command 挂这个键；brief/awaitState 不需要（它们的语义两条线一致）。
     */
    suspend fun command(action: String, args: Map<String, String>): Map<String, Any?> {
        val via = if (hasAccount() && !accountLost()) "account" else "watch"
        val r = if (via == "account") BydLocal.command(action, args)
        else WatchCloud.command(action, args)
        return LinkedHashMap(r).apply { put("_via", via) }
    }

    /**
     * 等车况到达目标状态。
     *
     * 账号线 [BydLocal.awaitState] 走 realtime 端点、每秒轮询同一串号（轻量）；
     * 扫码线 [WatchCloud.awaitState] 只能整份 `brief` 重取（重一些，但语义一致）。
     *
     * ⚠ 两条线在"通道完全不可用"时都**抛异常**（`NotConfigured` / `WatchApiError`），
     *   调用方沿用原来的 try/catch 即可，不要在这里吞掉 —— 上层要靠异常区分
     *   "复查失败(result=null)" 和 "确认未达成(false)"。
     */
    suspend fun awaitState(
        what: String,
        timeoutMs: Long = 10_000L,
        intervalMs: Long = 1_000L
    ): Boolean =
        if (hasAccount() && !accountLost()) BydLocal.awaitState(what, timeoutMs, intervalMs)
        else WatchCloud.awaitState(what, timeoutMs, intervalMs)

    /**
     * ★★★ 3.26.172（用户 2026-12-08）：**「拉门判据」（等主驾驶门开）也由本类选通道**。
     *
     * 定案原话：「云端优先走，账户线路呀。如果登录账户了，用账户的云端呀，不用手表端的。
     *           如果说没有登录账户的话，那没办法降级用，手表端。」
     *
     * 改前：`DoorStartWatcher.armCloud` 硬绑 `WatchCloud.awaitDriverDoorOpen()`（扫码线）。
     * 后果（诊断 拉门-20261208-174835 实锤）：账户线好端端的（界面「云端通道=可用（account）」），
     * 扫码会话一过期就 `code=9003` ⇒ 拉门上电整条判据 1 秒自杀，而用户完全看不出哪里坏了。
     *
     * @param channel "account" / "watch" / "none"，只用于日志与"该不该布防"的判断
     */
    fun doorProbeChannel(): String = when {
        hasAccount() && !accountLost() -> "account"
        hasWatch() && !WatchCloud.isLoginLost() -> "watch"
        else -> "none"
    }

    /** 等主驾驶门开。账户优先，没账户才降级扫码线（两条线返回同构结果）。 */
    suspend fun awaitDriverDoorOpen(
        maxPolls: Int = 30,
        intervalMs: Long = 1_000L,
    ): BydLocal.DoorProbeResult =
        if (hasAccount() && !accountLost()) BydLocal.awaitDriverDoorOpenAccount(maxPolls, intervalMs)
        else {
            // 扫码线内部要 attach 过上下文才能读会话（幂等；账户线不需要）
            WatchCloud.awaitDriverDoorOpen(maxPolls, intervalMs)
        }
}
