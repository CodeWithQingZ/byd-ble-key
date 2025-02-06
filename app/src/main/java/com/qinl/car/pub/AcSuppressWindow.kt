package com.qinl.car.pub

/**
 * ★★★ 3.21.83（用户 2026-11-09）：**空调开启后的「媒体抑制豁免窗口」**。
 *
 * 用户原话：
 *   「空调远程开启或者预约后 半小时内不做媒体抑制；中途解锁、取消这个设定」
 *   「空调开启成功开始计算」「只要是解锁 或者车况车门开都算」
 *   「空调预约取消抑制是针对开启了空调预约后会启动车机，用户如果开启了媒体蓝牙抑制，
 *     靠近会无法解锁，体验感变差」
 *
 * ## 为什么需要它
 * 远程开空调 / 预约到点，车机会被唤醒并**抢占车机音频通道**（A2DP/HFP 跟着连上）。
 * 而「媒体抑制」的判据正是「车机音频连着 ⇒ 人跟车在一起，不做自动解锁」
 * （见 [MediaBtProbe.inCar]）。于是用户走到车边时：音频连着 → 抑制生效 → 不开锁，
 * 人只能在门外站着。用户要的正是把这段体验补回来。
 *
 * ## 规则（三条，照用户原话实现）
 *   ① 空调**开启成功**那一刻起算，窗口 = 30 分钟；
 *   ② 窗口内 [MediaBtProbe] 的解锁/上锁抑制**一律当没选**；
 *      「媒体抑制全选 ⇒ 停采」那条同步豁免 —— 不停采才谈得上靠近解锁；
 *   ③ 窗口内只要发生 **解锁**（自动/手动都算）或 **车况读到车门开**，
 *      说明人已经到车并进车了 ⇒ 立刻结束窗口，后续恢复原有抑制。
 *
 * ## 边界
 *   · 只影响「媒体抑制」这一个判定，不碰蓝牙 / RSSI / 阈值 / 任何其它链路；
 *   · 落盘在已加密的 [CredentialManager]（不新增明文 prefs），进程被杀重启窗口仍有效；
 *   · 到期自动失效，不需要任何定时器 —— 每次查询比对时间戳即可。
 */
object AcSuppressWindow {

    /** 到期时间戳（毫秒字符串；""/"0" = 没有窗口）。 */
    private const val KEY_UNTIL = "ac.exempt.until"

    /** 窗口长度：30 分钟（用户原话「半小时内」）。 */
    const val WINDOW_MS: Long = 30 * 60_000L

    /** 空调开启成功 → 起算。@param why 触发来源（进日志，便于对照哪一次开空调起的算） */
    fun arm(why: String) {
        val until = System.currentTimeMillis() + WINDOW_MS
        try { CredentialManager.put(KEY_UNTIL, until.toString()) } catch (_: Throwable) {}
        AppLog.add("空调豁免：已起算 —— 接下来 30 分钟内不执行媒体抑制（$why）")
    }

    private fun untilAt(): Long =
        try { CredentialManager.get(KEY_UNTIL, "").trim().toLongOrNull() ?: 0L } catch (_: Throwable) { 0L }

    /** 当前是否在豁免窗口内。 */
    fun active(): Boolean {
        /* ★ sim 虚拟信号（模拟器巡检专用，默认 -1 不干预，见 [SimHooks]）。 */
        when (SimHooks.acWindow()) {
            1 -> return true
            0 -> return false
        }
        return remainMs() > 0L
    }

    /** 剩余毫秒（<=0 表示没有窗口）。 */
    fun remainMs(): Long {
        val until = untilAt()
        if (until <= 0L) return 0L
        val left = until - System.currentTimeMillis()
        return if (left > 0) left else 0L
    }

    /** 提前结束窗口（解锁 / 车况车门开）。幂等：没有窗口时什么都不做。 */
    fun clear(why: String) {
        if (remainMs() <= 0L) return
        try { CredentialManager.put(KEY_UNTIL, "0") } catch (_: Throwable) {}
        AppLog.add("空调豁免：提前结束 —— $why（后续恢复媒体抑制）")
    }
}
