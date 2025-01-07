package com.qinl.car.pub

import com.qinl.car.pub.byd.BydLocal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/**
 * ★★★ 3.14.116：云端锁车联动链 —— **熄火 → 关车窗 → 锁车**（★3.14.194 起为**三联动**）。
 *
 * 用户 2026-10-04 定案：锁车走联动（顺序即上面）。
 * ★ 3.14.194（用户 2026-10-09）：「比亚迪的熄火，和关空调的执行结果是一样。所以锁车联动中
 *   去掉关空调，只留熄火关窗锁车，四联动全部改成三联动」⇒ **关空调一步已删除**。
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
 *   **业务失败**不中止整条链，继续往下发（每一步是独立动作）：
 *     · 关空调 / 熄火失败 → 记 ✗，继续；车窗那步若因此撞 283，会如实报出来；
 *     · 锁车失败 → `Outcome.keyOk` = false，上层据此判断"到底锁上没有"。
 *   理由：车可能本就已经熄火/空调已关，那一步"失败"是正常现象，不该连累锁车。
 *
 *   ★★★ 3.14.181（用户 2026-10-08 授权改法「A」· 云端侧）：**通道层失败要短路** ——
 *     若某步是「**超时取消**」（`cancelled`，= 风控/网络/队列卡住，非车端业务拒绝），
 *     继续发下一步大概率同样卡到超时（每步最长 30s），纯白等 ⇒ 立即中止整链，
 *     并给未执行的步骤标 `⊘跳过`。**业务失败照旧不短路**（语义未变）。
 */
object CloudLockChain {

    /**
     * ★ 3.14.179：关车窗撞「车辆必须已熄火」(code=283) 时的退避间隔。
     *
     *   本轮把执行确认轮询从 8 轮压到 2 轮（见 [com.qinl.car.pub.byd.BydCar.CONTROL_POLL_TIMES]），
     *   熄火那一步不再空等 12 秒 ⇒ 关窗可能"发早了"而撞 283。
     *   撞上就等这么久再重试（最多 2 次），熄火迟早生效、等它一下即可自愈。
     */
    private const val RETRY_283_WAIT_MS = 2_500L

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
     * 联动链定义。顺序即执行顺序（**熄火 → 关车窗 → 锁车**，锁车恒在最后）。
     *
     * ★★★ 3.14.194（用户 2026-10-09：「比亚迪的熄火，和关空调的执行结果是一样。所以锁车联动中
     *   去掉关空调，只留熄火关窗锁车，四联动全部改成三联动。」）：
     *   **「关空调」已从链里删除** —— 比亚迪上熄火本身就把空调关掉，这一步是冗余的；
     *   云端侧每步还要各自轮询执行结果，少一步就少一段白等。
     *   ⚠ 删的只是链里这一步：手动 `ac_off` / 小爱 `caracoff006` 照旧能单独关空调；
     *     老用户已落盘配置里的 `ac_off` 由 [CredentialManager.lockSteps] 的过滤自动失效。
     *
     * ★★★ 3.14.177（用户 2026-10-08：「锁车是必选项，剩下的三个按钮是多选项」）：
     *   受**多选配置** [CredentialManager.LOCK_STEPS]（经 [CredentialManager.lockSteps] 读）控制 ——
     *   勾了哪几步就发哪几步，都不勾 = 只发一条 `lock`。
     *   与蓝牙侧 [com.qinl.car.pub.bluetooth.BleLinkage.lockChain]、
     *   小爱侧 [com.qinl.car.pub.cloud.BemfaMqtt] 的 carlock006 共用**同一份**配置。
     *
     *   ⚠ 老用户兼容在 [CredentialManager.lockSteps] 里：没写过新键就回落旧开关
     *     （开 = 全勾，关 = 只锁车），所以这里不用再判旧开关。
     */
    fun chain(): List<Step> {
        val steps = CredentialManager.lockSteps()
        return buildList {
            // ★★★ 3.15.62（用户 2026-10-11：「部分车型熄火命令执行不了，只有关空调命令才能熄火」
            //   ⇒ 恢复关空调、名称改「熄火候选」、默认不勾、所有车型都显示）：
            //   `ac_off` **加回联动词**（顺序 熄火 → 熄火候选 → 关车窗 → 锁车，三通道一致）。
            //   底层动作仍是关空调（CLOSEAIR）；默认不勾 ⇒ [CredentialManager.lockSteps] 默认值不含它，
            //   体感与"三联动"时一致。
            if (steps.contains("off")) add(Step("off", "熄火"))
            if (steps.contains("ac_off")) add(Step("ac_off", "熄火候选"))
            if (steps.contains("windows")) add(Step("windows", "关车窗"))
            add(Step("lock", "锁车"))          // ★ 必选：永远在
        }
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
        /** ★ 3.14.181：链内短路标记（只对"超时取消"生效，详见循环里的说明）。 */
        var aborted = false
        /** ★ 3.14.181：最近一次 `runStep` 的结果是否为「超时取消」（通道卡住）。 */
        var lastCancelled = false
        val notes = ArrayList<String>(steps.size)

        // ★★★ 3.14.179：把"提交 + 等结果"抽成局部函数 —— 撞 283 时要能原样再跑一次。
        suspend fun runStep(step: Step): Pair<Boolean, String> {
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
                    lastCancelled = cancelled
                    val good = ok && !cancelled
                    val why = when {
                        cancelled -> "超时取消"
                        ok -> note.ifBlank { "已执行" }
                        else -> detail.ifBlank { "失败" }
                    }
                    done.complete(good to why)
                }
            }, guarded = step.guarded)
            return done.await()
        }

        for (step in steps) {
            // ★★★ 3.14.181（用户 2026-10-08 授权改法「A」· 云端侧）：**通道卡死就短路**。
            //   判据**只取「超时取消」** —— 那是通道层的问题（风控 / 网络 / 队列卡住），
            //   这种情况下继续发下一步大概率同样卡到超时，纯白等（每步最长 30s）。
            //   ⚠ **业务失败不短路**（如 code=283 / 车机拒绝）：那一步"失败"常常是
            //     "车本来就已经熄火 / 空调本来就关着"——属正常现象，绝不能连累锁车。
            //     这条是原注释就定下的语义，本次一字未改。
            // ★★★ 3.14.192（用户 2026-10-09「蓝牙 80-99 锁车失败，这个问题要处理」）
            //   —— 与蓝牙侧 [com.qinl.car.pub.bluetooth.BleLinkage] **对称**：
            //   **短路不许把「锁车」一起吃掉**。
            //
            //   锁车是必选步（关空调 / 熄火 / 关车窗 是可选项），也是唯一"不做就出事"的一步。
            //   181 引入短路是为了省掉"通道卡死时后面几步的白等"，但它顺带把锁车也省了 ——
            //   于是出现「因为空调没关成功，所以车不锁了」这种最坏的组合。
            //
            //   现场：2026-10-07~09 全量日志里，蓝牙链失败 25 次、其中「锁车✗」23 次（92%）；
            //   蓝牙转云端兜底后再失败 12 次 —— 那 12 次里有相当一部分就是这条短路造成的
            //   （通道一卡，锁车连发都没发）。
            //
            //   ⚠ 语义只动这一点：**中间可选项照旧短路**，`lock` 永远照发（多花 ≤30s 的通道超时）。
            if (aborted && step.action != "lock") {
                notes.add(step.label + "⊘跳过")
                onStep?.invoke("${step.label} 跳过：云端通道超时，不再逐个白等")
                continue
            }
            if (aborted) {
                // 能走到这里 = aborted 且这一步是「锁车」：前面虽已放弃，锁车单独再发一次。
                onStep?.invoke("锁车：（前面步骤已放弃）锁车是必选步，仍单独再发一次")
            }
            // ★★★ 3.15.83+（用户 2026-10-12）每步下发前先拉状态，已达标就跳过 ——
            //   避免「车已熄火 / 已关窗 / 用户已手动锁」时重复下发。
            //   ⚠ 锁车步也照检：检测到已锁 → 视为锁车成功（lockOk=true）并跳过；
            //     超时 / 拉不到 → 照常下发，绝不因"查不到状态"漏锁。
            val alreadyDone = try {
                BydLocal.awaitState(step.action)
            } catch (_: Throwable) { false }
            if (alreadyDone) {
                notes.add(step.label + "⊘已达成")
                onStep?.invoke("${step.label} 跳过：云端车况已${step.label}，无需重复下发")
                if (step.action == "lock") lockOk = true
                continue
            }
            var (good, why) = runStep(step)

            // ★★★ 3.14.179（云端提速的前置保护）：「关车窗」在云端有「**必须已熄火**」的前置校验 ——
            //   车没熄火就发，固定回 code=283「关闭车窗失败，请在车辆熄火状态下使用远程关闭功能」。
            //   本轮把执行确认轮询 8 轮 → 2 轮（见 BydCar.CONTROL_POLL_TIMES），熄火不再等满 12 秒
            //   ⇒ 关窗有可能"发早了"。这里撞 283 就**退避 2.5 秒重试**（最多 2 次）——
            //   熄火迟早会生效，等它一下就能自愈，不必为此把整条链再拖慢。
            //   ⚠ 只对 windows 这一步做（283 只可能是它的前置），其余步骤语义一字不变。
            if (!good && step.action == "windows" && why.contains("283")) {
                var tries = 0
                while (!good && tries < 2) {
                    tries++
                    onStep?.invoke("关车窗 需先熄火（code=283）→ 等 ${RETRY_283_WAIT_MS / 1000} 秒后重试（第 $tries 次）")
                    delay(RETRY_283_WAIT_MS)
                    val again = runStep(step)
                    good = again.first
                    why = again.second
                    if (good) onStep?.invoke("关车窗 重试成功")
                }
            }

            if (good) {
                okCount++
                if (step.action == "lock") lockOk = true
                notes.add(step.label + "✓")
                onStep?.invoke("${step.label} 完成")
            } else {
                notes.add(step.label + "✗")
                onStep?.invoke("${step.label} 失败：$why")
                // ★★★ 3.14.181（改法「A」· 云端侧）：**只有超时取消才短路**（见循环开头说明）。
                if (lastCancelled) {
                    aborted = true
                    onStep?.invoke("云端通道超时，后面步骤不再白等")
                }
            }
        }

        return Outcome(okCount, steps.size, notes.joinToString(" → "), lockOk)
    }
}
