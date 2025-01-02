package com.qinl.car.pub

import org.json.JSONObject

/**
 * ★★★ 3.15.29（2026-10-10，用户指令）——**控车前·车况门控**。
 *
 * 用户原话：「解锁上锁前判定一下。车辆是不是已上锁已解锁？用 1 秒的时间来判定。
 *          超时默认执行。车辆运行中一律不执行任何远程控制命令。」
 *
 * 落地成三条判据（按优先级，命中即返回）：
 *   ① **车辆运行中**（已上电/未熄火）→ **一律拒绝**任何远程控制命令（`Block`）；
 *   ② `unlock` 且已知「当前已解锁」→ 目标已达成，跳过（`Done`）；
 *   ③ `lock`   且已知「当前已上锁」→ 目标已达成，跳过（`Done`）；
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
 *   · `engine_on`  = true  ⇔ powerGear == 3（PowerGear.ON，已上电）—— 见 BydLocal 定案
 *   · `power_gear` = 3     ⇔ 已上电/运行
 *   · `speed`      > 0     ⇔ 正在行驶（更强的"运行中"证据）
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
    private const val FRESH_MS = 20_000L

    @Volatile
    private var briefJson: String = ""

    @Volatile
    private var briefAt: Long = 0L

    /** 车况刷新**成功**时登记（只登记真刷新的；冷启动读盘的旧数据不登记）。 */
    fun record(json: String, atMs: Long) {
        briefJson = json
        briefAt = atMs
    }

    /** 换账号 / 换车时清空（与 WebBridge.resetVehicleCache 同寿）。 */
    fun clear() {
        briefJson = ""
        briefAt = 0L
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
        // 缓存过期 / 没有 / 时间戳无效 → 判不出 ⇒ 默认放行（= 用户要的「超时默认执行」）
        if (briefJson.isBlank() || briefAt <= 0L || now - briefAt > FRESH_MS) return Decision.Pass

        val o = try {
            JSONObject(briefJson)
        } catch (_: Throwable) {
            return Decision.Pass
        }

        // ① 车辆运行中 → 一律拒绝（最高优先级，对任何 action 都生效）
        val engineOn = if (o.isNull("engine_on")) null else o.optBoolean("engine_on")
        val powerGear = if (o.isNull("power_gear")) -1 else o.optInt("power_gear", -1)
        val speed = if (o.isNull("speed")) 0.0 else o.optDouble("speed", 0.0)
        if (engineOn == true || powerGear == 3 || speed > 0.0) {
            val why = "车辆运行中（未熄火/已上电）→ 一律不执行远程控制"
            AppLog.add("[车况门控] ✗ 拒绝 $action：$why" +
                "（engine_on=$engineOn power_gear=$powerGear speed=$speed）")
            return Decision.Block(why)
        }

        // ② / ③ 幂等：目标状态已达成 → 跳过
        val locked = if (o.isNull("locked")) null else o.optBoolean("locked")
        when (action) {
            "unlock" -> if (locked == false) {
                val why = "车辆已是解锁状态，无需重复解锁"
                AppLog.add("[车况门控] ○ 跳过 $action：$why")
                return Decision.Done(why)
            }
            "lock" -> if (locked == true) {
                val why = "车辆已是上锁状态，无需重复上锁"
                AppLog.add("[车况门控] ○ 跳过 $action：$why")
                return Decision.Done(why)
            }
        }
        return Decision.Pass
    }
}
