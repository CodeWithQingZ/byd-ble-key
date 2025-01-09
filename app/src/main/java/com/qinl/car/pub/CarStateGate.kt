package com.qinl.car.pub

import org.json.JSONObject

/**
 * ★★★ 3.15.29（2026-10-10，用户指令）——**控车前·车况门控**。
 *
 * 用户原话：「解锁上锁前判定一下。车辆是不是已上锁已解锁？用 1 秒的时间来判定。
 *          超时默认执行。车辆运行中一律不执行任何远程控制命令。」
 *
 * 落地成四条判据（按优先级，命中即返回）：
 *   ① **车辆运行中**（= 有时速，speed > 0）→ **一律拒绝**任何远程控制命令（`Block`）；
 *      ⚠ 上电（power_gear==3 / engine_on==true）**不算**运行中 —— 见下方字段口径与 3.15.42 说明。
 *   ② `unlock` 且已知「当前已解锁」→ 目标已达成，跳过（`Done`）；
 *   ③ `lock`   且已知「当前已上锁」→ 目标已达成，跳过（`Done`）；
 *   ④ `lock`   且已知「**后备箱开启中**」→ **拒绝锁车**（`Block`，3.15.50）。
 *      后备箱开着时锁车可能夹人/夹物、也常锁不上 —— 用户 2026-10-11 指令「后备箱开启的状态不进
 *      行锁车指令」。后备箱状态**单独记忆**（见 [trunkOpenFresh]），不随 20 秒新鲜窗口一起过期，
 *      这样"人已走远、车况缓存过期"时仍能挡住锁车。
 *   没有命中（状态未知 / 缓存过期 / 超时）→ **放行**（`Pass`）。
 *
 * ═══ 为什么「1 秒判定」读的是**缓存**，而不是现拉一次车况 ═══════════════════════
 *   这不是偷懒，是物理约束：
 *     · 车把数据推上云要 **3~6 秒**（见 `BydLocal.brief` 顶部注释），
 *       任何实时请求都**不可能**在 1 秒内拿到新车况 —— 现拉等 1 秒只会白等；
 *     · 现拉一次要占 `BydLocal.realtimeGate`、多打**一发云触发**（界面本身已每 2~20 秒
 *       轮询车况），控车时再叠一发 = **请求翻倍 → 更容易撞死云端风控**（code=2/224）。
 *   ⇒ 判定 = 读**最近一次车况缓存**（内存，瞬时完成，远小于 1 秒）；给它一道**新鲜窗口**
 *     （[FRESH_MS]，与界面 `STATUS_CACHE_MS` 同口径）。缓存过期 / 没有 / 读不出 = "判不出"
 *     ⇒ **默认放行** —— 正是用户要的「超时默认执行」。
 *
 * ═══ 数据来源（单一真源）═══════════════════════════════════════════════════
 *   只由 [WebBridge] 在**车况刷新成功**时 `record(...)`（`doStatus` 里 `lastBriefJson` 赋值处）。
 *   冷启动从磁盘读回的旧车况**不登记** —— 那份可能放了几小时，不该被当"新鲜"拿来判控车。
 *   换账号 / 换车时由 [WebBridge.resetVehicleCache] 调 [clear] 一并清掉。
 *
 * ═══ 字段口径（都来自 BydLocal.toAppBrief 的归一化 brief）═══════════════════════
 *   · `speed`      > 0     ⇔ **正在行驶 —— 3.15.42 起这是"运行中"的唯一判据**
 *   · `engine_on`  = true  ⇔ powerGear == 3（PowerGear.ON，已上电）—— 仅用于日志诊断，不再参与判定
 *   · `power_gear` = 3     ⇔ 已上电（**不代表运行中**；停车通电/开空调时会 = 3）
 *   · `locked`     = true  ⇔ 四门门锁全部 == 2（已上锁）；false = 至少一门未锁（未锁/解锁中）
 */
object CarStateGate {

    /** 门控裁决 */
    sealed class Decision {
        /** 放行 —— 照常执行控制。 */
        object Pass : Decision()

        /** 拒绝 —— 车辆运行中，任何远程控制都不执行。 */
        data class Block(val why: String) : Decision()

        /** 跳过 —— 目标状态已达成（已解锁 / 已上锁），无需重复。 */
        data class Done(val why: String) : Decision()
    }

    /**
     * 缓存可供判定的**新鲜窗口**。超过这个岁数就"判不出"→ 放行（超时默认执行）。
     * 取 20 秒 = 与界面 `STATUS_CACHE_MS` 同口径（界面认为"这段缓存还算新鲜"的标准）。
     */
    private val FRESH_MS: Long get() = AdvancedConfig.long("carstate.freshMs")

    /**
     * ★ 3.15.50：后备箱状态**记忆窗口** —— 比车况新鲜窗口（[FRESH_MS]=20s）长得多。
     *   理由：后备箱开/关变化很慢，而"走远锁车"那一刻用户多半不在首页、车况早已停止刷新，
     *   若按 20 秒新鲜窗口判，几乎每次都判不出 ⇒ 后备箱开着照样锁车，门控等于没有。
     */
    private val TRUNK_MEMO_MS: Long get() = AdvancedConfig.long("carstate.trunkMemoMs")

    /**
     * ★ 3.16.8：「熄火」状态的**记忆窗口** —— 与 [TRUNK_MEMO_MS] 同理，比 [FRESH_MS] 长得多。
     *   理由：判定「临时下车豁免是否失效」发生在**人走远那一刻**，车况缓存必已过期；
     *   用 20 秒新鲜窗会永远判不出 ⇒ 需求落空。默认 15 分钟足够覆盖「买瓶水 / 取个件」。
     */
    private val ENGINE_MEMO_MS: Long get() = AdvancedConfig.long("carstate.engineMemoMs")

    @Volatile
    private var briefJson: String = ""

    @Volatile
    private var briefAt: Long = 0L

    /** ★ 3.15.50：最近一次已知的「后备箱是否开启」（null = 从未上报过）。 */
    @Volatile
    private var trunkOpen: Boolean? = null

    /** ★ 3.15.50：上面这个读数的时间戳（用于 [trunkOpenFresh] 判记忆是否过期）。 */
    @Volatile
    private var trunkAt: Long = 0L

    /**
     * ★★★ 3.16.8（需求方 2026-10-16）：「车辆是否已熄火」的**独立记忆**。
     *
     *   为什么需要它：原话「临时下车勾选后，必须是在**车辆没有熄火**的前提下，才不进行自动上锁；
     *   如果车辆他自己已经熄火了，这个必须得上锁。」
     *   ⇒ 锁车豁免要读熄火状态，而它必须在**人已经走远、车况早已停刷**时仍然有效 ——
     *     20 秒新鲜窗（[FRESH_MS]）根本兜不住，所以照 [trunkOpen] 的办法单独长时间记忆。
     *   null = 从未上报过；值由 [record] 在车况真带 `engine_on` 时更新。
     */
    @Volatile
    private var engineOff: Boolean? = null

    /** ★ 3.16.8：上面这个读数的时间戳（用于 [engineOffMemo] 判记忆是否过期）。 */
    @Volatile
    private var engineOffAt: Long = 0L

    /** 车况刷新**成功**时登记（只登记真刷新的；冷启动读盘的旧数据不登记）。 */
    fun record(json: String, atMs: Long) {
        briefJson = json
        briefAt = atMs
        // ★ 3.15.50 / 3.16.8：顺带更新**独立记忆** —— 只在车况**真带了这个字段**时更新（不编）。
        try {
            val o = JSONObject(json)
            if (!o.isNull("trunk_open")) {
                trunkOpen = o.optBoolean("trunk_open")
                trunkAt = atMs
            }
            // ★ 3.16.8：`engine_on == false` ⇔ 已熄火 / 下电（口径同 BydLocal 里 `off` 指令的前置判定）。
            if (!o.isNull("engine_on")) {
                engineOff = !o.optBoolean("engine_on")
                engineOffAt = atMs
            }
        } catch (_: Throwable) {
        }
    }

    /** 换账号 / 换车时清空（与 WebBridge.resetVehicleCache 同寿）。 */
    fun clear() {
        briefJson = ""
        briefAt = 0L
        trunkOpen = null
        trunkAt = 0L
        engineOff = null
        engineOffAt = 0L
    }

    /** 后备箱是否**已知且仍在有效记忆窗口内**开启（null = 判不出 / 过期）。 */
    private fun trunkOpenFresh(): Boolean? {
        if (trunkAt <= 0L) return null
        if (System.currentTimeMillis() - trunkAt > TRUNK_MEMO_MS) return null
        return trunkOpen
    }

    /**
     * ★★★ 3.16.13（需求方 2026-10-16）：车辆是否**已知处于熄火 / 下电状态**，**只要新鲜读数**。
     *
     *   与 [engineOffMemo] 的区别：这个走 [FRESH_MS]（20 秒）新鲜窗，**不**走 15 分钟长记忆。
     *   用途是给「临时下车」当**第一道判据** —— 新鲜窗内有读数就直接用（省一次云请求）；
     *   没有 / 过期 ⇒ 调用方**主动拉一次云端车况**（需求方原话「获取一次云端车况」），
     *   现拉也拿不到才回落到 [engineOffMemo] 的长记忆做最后兜底。
     *
     * @return true = 已熄火 / false = 未熄火（通电中）/ null = 判不出（从未上报或读数已不新鲜）
     */
    fun engineOffFresh(): Boolean? {
        if (engineOffAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffAt > FRESH_MS) return null
        return engineOff
    }

    /**
     * ★★★ 3.16.8（需求方 2026-10-16）：车辆是否**已知处于熄火 / 下电状态**。
     *
     *   判据：`engine_on == false`（等价 `power_gear != 3`）。
     *   ⚠ 与 [trunkOpenFresh] 同理，走**长记忆窗口**（[ENGINE_MEMO_MS]，默认 15 分钟），
     *     不用 20 秒的新鲜窗 —— 要判定的场景恰恰是「人已走远、车况早已停刷」，
     *     20 秒窗必然判不出，「车熄火了就必须上锁」这条需求就落空了。
     *
     *   用途：`BleScanService` 里「临时下车」的**不锁车豁免**必须先过这一关 ——
     *   车已熄火 ⇒ 临时下车场景结束 ⇒ 豁免失效、照常上锁。
     *
     *   ★ 3.16.13：现在它是**兜底**（第三道），第一道是 [engineOffFresh]，第二道是现拉云端车况。
     *
     * @return true = 已熄火 / false = 未熄火（通电中）/ null = 判不出（从未上报或记忆过期）
     */
    fun engineOffMemo(): Boolean? {
        if (engineOffAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffAt > ENGINE_MEMO_MS) return null
        return engineOff
    }

    /**
     * 控车前门控。
     *
     * @param action 与 [WebBridge.cmd] / [BleScanService] 自动控车同名
     *               （"unlock" / "lock" / "trunk_open" / "start" / "off" / "ac_on" …）。
     *               "运行中拒绝"对**所有** action 生效；"已达成跳过"只对 unlock / lock 生效。
     * @return [Decision.Pass]（放行）/ [Decision.Block]（运行中拒绝）/ [Decision.Done]（已达成跳过）
     */
    fun gate(action: String): Decision {
        val now = System.currentTimeMillis()

        // ★★★ 3.15.50（用户 2026-10-11「后备箱开启的状态。不进行锁车指令」）：
        //   **后备箱开启中 → 拒绝锁车**。放在最前面 —— 它读的是**独立记忆**（[trunkOpenFresh]，
        //   15 分钟窗口），**不受**下面 20 秒车况新鲜窗口限制，所以"人已走远、车况早已停刷"时
        //   照样挡得住。只对 `lock` 生效，其它动作一律不受影响。
        if (action == "lock") {
            val trunk = trunkOpenFresh()
            if (trunk == true) {
                val why = "后备箱开启中 → 不执行锁车（请先关好后备箱）"
                AppLog.add("[车况门控] ✗ 拒绝 $action：$why")
                return Decision.Block(why)
            }
        }

        // 缓存过期 / 没有 / 时间戳无效 → 判不出 ⇒ 默认放行（= 用户要的「超时默认执行」）
        if (briefJson.isBlank() || briefAt <= 0L || now - briefAt > FRESH_MS) return Decision.Pass

        val o = try {
            JSONObject(briefJson)
        } catch (_: Throwable) {
            return Decision.Pass
        }

        // ① 车辆运行中 → 一律拒绝（最高优先级，对任何 action 都生效）
        //   ★ 3.15.42（用户 2026-10-10 指令）：**"运行中"唯一判据 = 有时速（speed > 0）**。
        //     「上电不能判定为运行中」—— power_gear==3 / engine_on==true 只代表"已上电"，
        //     停车通电/车里开空调时这两个都会命中；旧版据此把用户上车通电当成"运行中"→
        //     所有远程控制被全拒，是错的。现在只看车速。
        val speed = if (o.isNull("speed")) 0.0 else o.optDouble("speed", 0.0)
        if (speed > 0.0) {
            val engineOn = if (o.isNull("engine_on")) null else o.optBoolean("engine_on")
            val powerGear = if (o.isNull("power_gear")) -1 else o.optInt("power_gear", -1)
            val why = "车辆运行中（有时速 $speed km/h）→ 一律不执行远程控制"
            AppLog.add("[车况门控] ✗ 拒绝 $action：$why" +
                "（speed=$speed engine_on=$engineOn power_gear=$powerGear）")
            return Decision.Block(why)
        }

        // ② / ③ 「已达成跳过」**已按需求方 2026-10-17 指令取消**：
        //   「蓝牙锁车取消网络验证」「取消自动手动 锁车 解锁前网络验证车辆锁车状态」。
        //   为什么取消：车机把新锁态推上云有 3~6 秒滞后，控车前查到的常是**旧状态** ——
        //   车明明没锁上、缓存却报已锁 ⇒ Done 跳过 ⇒ **真没锁上**（用户实锤的丢锁场景）。
        //   ⇒ 锁车/解锁一律照发：蓝牙指令车机侧幂等，云端重复下发有 lastReportedState
        //     冷却兜底（cloud_same），防重复不靠这里。
        //   仍保留的两条 **安全护栏**（与"验证锁车状态"无关，继续生效）：
        //     · 车辆行驶中一律拒绝任何远程控制（上方 ①）；
        //     · 后备箱开启中拒绝锁车（上方入口处，3.15.50 防夹）。
        //
        //   —— 原实现（3.15.29，已废弃，留档）：
        //     "unlock" 且 locked==false → Done(「车辆已是解锁状态，无需重复解锁」)；
        //     "lock"   且 locked==true  → Done(「车辆已是上锁状态，无需重复上锁」)。
        return Decision.Pass
    }
}
