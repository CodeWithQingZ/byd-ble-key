package com.qinl.car.pub

import kotlinx.coroutines.CompletableDeferred

/**
 * ★★★ 3.14.116：云端锁车四联动链 —— **关空调 → 熄火 → 关车窗 → 锁车**。
 *
 * 用户 2026-10-04 定案：锁车走四联动（顺序即上面）。
 *
 * ── 来源 ──
 *   这套链不是比亚迪的行为（官方 autokey / 林枢 / 磁贴参考实现里锁车都是**单条**
 *   `LOCKDOOR`；见 BydCommands.LOCK），是**我们项目自己加**的定制：
 *     · 服务器侧 `cloud/qinl_actions.py` 的 `carlock006` = ["off","ac_off","windows","lock"]
 *     · 本地侧 `local/car_hub.py` `run_lock_chain()` = off → wait_off → ac_off → windows → lock
 *   改成 App 直连比亚迪云（BydLocal）之后，这条链**没有搬过来** —— 云端锁车退化成
 *   单条 `LOCKDOOR`，这就是用户「远离自动落锁只下发一个命令」的根因。本对象把它补回来。
 *
 * ── 为什么是"串行 await"而不是"一把发四条" ──
 *   ① **顺序不能乱**：云端「关车窗」有前置校验——车辆必须在**熄火状态**，
 *      否则固定回 code=283。所以熄火必须在关窗之前（本链满足）。
 *   ② **不加空等**（用户："联动指令中间不要加延时"）：[CloudCmdQueue] 每条都会轮询
 *      `/control/remoteControlResult` 直到车端终态（或 30s 超时）才回调，所以上一步
 *      一返回就发下一步，天然有序、不需要 sleep。
 *
 * ── 失败策略 ──
 *   任一步失败**不中止整条链**，继续往下发（每一步是独立动作）：
 *     · 关空调 / 熄火失败 → 记 ✗，继续；车窗那步若因此撞 283，会如实报出来；
 *     · 锁车失败 → [Outcome.keyOk] = false，上层据此判断"到底锁上没有"。
 *   理由：车可能本就已经熄火/空调已关，那一步"失败"是正常现象，不该连累锁车。
 */
object CloudLockChain {

    /** 链里的一步。 */
    data class Step(val action: String, val label: String) {
        /** 只有「锁车」这一步受靠近自动路径的云端风控保护（见 CloudCmdQueue.guard）。 */
        val guarded: Boolean get() = action == "lock"
    }

    /** 一次联动的执行结果。 */
    data class Outcome(
        val okCount: Int,
        val total: Int,
        val detail: String,
        /** 关键步（lock）是否成功 —— 上层据此决定"锁上没有" / 是否回落其他通道。 */
        val keyOk: Boolean
    )

    /**
     * 四联动链定义。顺序即执行顺序。
     *
     * ★ 3.14.150：受「锁车四联动」总开关（[CredentialManager.LOCK_CHAIN]）控制 ——
     *   关掉时退化成**单条锁车**（只发 `lock`），与蓝牙侧
     *   [com.qinl.car.pub.bluetooth.BleLinkage.lockChain] 共用同一开关。
     */
    fun chain(): List<Step> {
        // 用户在界面关掉「锁车四联动」→ 单上锁：不关空调、不熄火、不关窗。
        if (!CredentialManager.lockChainEnabled()) return listOf(Step("lock", "锁车"))
        return listOf(
            Step("ac_off", "关空调"),
            Step("off", "熄火"),
            Step("windows", "关车窗"),
            Step("lock", "锁车"),
        )
    }

    /** 仅用于展示：本链的中文步骤名（不含码值）。 */
    fun labels(): List<String> = chain().map { it.label }

    /**
     * 逐条执行锁车联动链（全云端）。
     *
     * @param onStep 每完成一步回调一行人话（写日志 / 通知用），可空
     */
    suspend fun run(onStep: ((String) -> Unit)? = null): Outcome {
        val steps = chain()
        var okCount = 0
        var lockOk = false
        val notes = ArrayList<String>(steps.size)

        for (step in steps) {
            // 用 CompletableDeferred 把 CloudCmdQueue 的异步回调变回"可 await 的一步"，
            // 这样才能保证「上一步真的跑完才发下一步」，且不用任何 sleep。
            val done = CompletableDeferred<Pair<Boolean, String>>()
            CloudCmdQueue.submit(step.action, emptyMap(), object : CloudCmdQueue.Callback {
                override fun onQueued(id: Int, ahead: Int) {}
                override fun onRunning(id: Int) {}

                override fun onDone(
                    id: Int, ok: Boolean, note: String, detail: String,
                    cancelled: Boolean, costMs: Long
                ) {
                    val good = ok && !cancelled
                    val why = when {
                        cancelled -> "超时取消"
                        ok -> note.ifBlank { "已执行" }
                        else -> detail.ifBlank { "失败" }
                    }
                    done.complete(good to why)
                }
            }, guarded = step.guarded)

            val (good, why) = done.await()
            if (good) {
                okCount++
                if (step.action == "lock") lockOk = true
                notes.add(step.label + "✓")
                onStep?.invoke("${step.label} 完成")
            } else {
                notes.add(step.label + "✗")
                onStep?.invoke("${step.label} 失败：$why")
            }
        }

        return Outcome(okCount, steps.size, notes.joinToString(" → "), lockOk)
    }
}
