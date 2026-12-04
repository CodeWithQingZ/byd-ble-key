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
 * 用户 2026-11-12 定案：「账户登录这条线以后也不会走」——扫码是唯一入口。
 * 所以本文件不是"再加一层封装"，而是把散落的判据**收成一个**，
 * 以后任何地方要问"云端能用吗 / 走哪条"，只能问 [ready] 和 [label]。
 *
 * ## 铁律
 *
 * 1. **不准再用 `BYD_USERNAME.isNotBlank()` 当"云端可用"** —— 它只是账号线的半个条件
 *    （有用户名没密码也返回 true，实际必失败）。要问就 `CloudRoute.ready()`。
 * 2. 扫码判据用 [WatchCloud.hasSession]（严格版：验 `sign_token` + `encry_token` 都在），
 *    **不用** `WatchQrService.hasSession()`（宽松版：key 非空即 true，会话作废也照样 true）。
 * 3. 通道优先级：有账号走账号（老用户兼容），否则走扫码。
 */
object CloudRoute {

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
     */
    fun ready(): Boolean = hasAccount() || hasWatch()

    /** 当前实际会走哪条：`account` / `watch` / `none`。只用于日志。 */
    fun label(): String = when {
        hasAccount() -> "account"
        hasWatch() -> "watch"
        else -> "none"
    }

    /**
     * 拉一份车况。产出与 [BydLocal.toAppBrief] 同构，界面零改动。
     *
     * @param force 账号线跳过 8 秒刷新地板；扫码线 3.26.141+ 同样透传，强制真拉、绕过短缓存
     *              （小组件手动刷新 / 云控落地核实 / WiFi 重连补锁等需要终态真值的场景）。
     *              不传（默认 false）的展示型调用在扫码线会吃 10s 短缓存。
     */
    suspend fun brief(force: Boolean = false): Map<String, Any?> =
        if (hasAccount()) BydLocal.brief(force) else WatchCloud.brief(force = force)

    /** 下发一条云端指令。两条线的 `command` 签名一致（name + args）。 */
    suspend fun command(action: String, args: Map<String, String>): Map<String, Any?> =
        if (hasAccount()) BydLocal.command(action, args) else WatchCloud.command(action, args)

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
        if (hasAccount()) BydLocal.awaitState(what, timeoutMs, intervalMs)
        else WatchCloud.awaitState(what, timeoutMs, intervalMs)
}
