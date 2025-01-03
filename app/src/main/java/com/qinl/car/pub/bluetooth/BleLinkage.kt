package com.qinl.car.pub.bluetooth

import android.content.Context
import android.util.Log

import com.qinl.car.pub.CredentialManager

/**
 * ★★★ 3.14.38：蓝牙侧「锁车联动」。
 *
 * 用户 2026-09-28 原话：
 *   「蓝牙上锁 —— 为什么我的只是上锁？我不是要求了联动吗。
 *     蓝牙不需要云端那么久的延时，不牵扯风控。」
 *
 * ── 问题 ──
 *   服务器侧 `qinl_actions.py` 的锁车链是
 *       carlock006 的「关」= ["off", "ac_off", "windows", "lock"]
 *   即 **先熄火 → 关空调 → 关车窗 → 最后锁车**（2026-09-25 用户定案，
 *   原顺序 ["lock","off","windows"] 是反的，已修正）。
 *   ★ 2026-10-04 用户定案：锁车走**联动**，顺序为
 *       关空调 → 熄火 → 关车窗 → 锁车
 *     （相比服务器原链，把「关空调」提早到「熄火」之前）。
 *   ★★★ 2026-10-09（3.14.194）用户又定案：**去掉「关空调」**（比亚迪熄火即关空调，这一步冗余），
 *     ⇒ 最终顺序 = **熄火 → 关车窗 → 锁车**（三联动）。见 [lockChain] 的完整说明。
 *   而蓝牙直控此前**只发一个 0x07（上锁）** —— 两条通道行为不一致，
 *   这就是用户看到的「蓝牙上锁只是上锁」。
 *
 * ── 本模块做的事 ──
 *   把同一条链搬到蓝牙侧：**全部在手机本地用 BLE 直控逐条发送**，
 *   不经过云端、不进风控队列、不需要服务器的 `CHAIN_GAP=2s` +
 *   `WINDOW_AFTER_OFF_WAIT=8s`（云端为了等车真熄火防 code=283 额外加的 8 秒）。
 *
 * ── 两个必须保留的约束 ──
 *   ① **顺序不能乱，但不要空等**：三条是三个独立的 GATT 会话
 *      （一次会话只允许发一帧车控 —— 见 `BydBleSignClient.sendCtrlFrame` 的 `ctrlSent` 门闩），
 *      本来就是**串行 await**：上一步拿到执行结果帧才发下一步 —— 天然有序、不会并发。
 *      ★ 3.14.104（用户：「联动指令中间不要加延时了」）：**去掉了原来步骤间 3 秒的等待**。
 *      每步 `executeSignedCommand` 自己就会等到车端回执行结果帧才返回，
 *      再额外空等 3 秒只是白慢（整条锁车链白慢 6 秒，解锁体感最明显）。
 *      现在：上一步一返回，立刻发下一步。
 *   ② **降级绝不盲发**：任一动作的车控码取不到（so 未加载 / 返回 ≤0）就**跳过该条**
 *      并在结果里如实说明。错码可能触发完全相反的动作 —— 宁少做，不冒险。
 *
 * ── 顺序为什么不能颠倒 ──
 *   先锁车再熄火 → 部分车型会拒绝熄火（车已锁）；先关窗后熄火 → 车端 code=283 拒关窗。
 *   所以熄火必须在关窗之前；本链顺序：**off → windows → lock**（3.14.194 起去掉了 ac_off）。
 */
object BleLinkage {

    private const val TAG = "BleLinkage"

    /**
     * 联动链里的一步。
     *
     * ★ 3.15.11（合并自测试版线）：`tolerantNoAck` —— 车机**不回执行结果帧**也算「跳过」而非「失败」。
     *   只给「熄火」这一步打开，理由见 [runLockChain]：车**已熄火**时车机对熄火帧幂等无回执。
     */
    data class Step(
        val action: String,
        val label: String,
        val code: Int,
        val tolerantNoAck: Boolean = false
    )

    /** 一次联动的执行结果。 */
    data class Outcome(
        val okCount: Int,
        val total: Int,
        val detail: String,
        /** 关键步（lock）是否成功 —— 上层据此决定要不要回落云端。 */
        val keyOk: Boolean
    )

    /** 官方 so 是车控码唯一真值来源；取不到返回 null。 */
    private fun codeOf(nativeName: String): Int? =
        try {
            BydNativeBtBridge.getCommandCodes()[nativeName]?.takeIf { it in 1..0xFF }
        } catch (_: Throwable) {
            null
        }

    /**
     * 锁车联动链：**熄火 → 关车窗 → 锁车**（★3.14.194 起为**三联动**）。
     *
     * ── 3.14.194（用户 2026-10-09）：「比亚迪的熄火，和关空调的执行结果是一样。
     *    所以锁车联动中去掉关空调，只留熄火关窗锁车，四联动全部改成三联动。」──
     *   「关空调」这一步**已从链里删除**：比亚迪上熄火本身就把空调关掉，它是冗余的。
     *   代价还不小 —— 蓝牙侧每一步都是一次**完整重连 + 握手**，弱信号下最常挂的正是第一步
     *   （实测锁车链失败里第一步占大头），去掉它就少一次白等的机会。
     *   ⚠ 删的只是链里这一步：手动按钮 / 小爱 `caracoff006` 照旧能单独关空调。
     *
     * 关窗 / 熄火的码缺失时会自动从链中剔除（并在 [Outcome.detail] 里说明），
     * 但**锁车这一步永远在**（0x07 已真机标定）。
     *
     * ★★★ 3.14.177（用户 2026-10-08：「锁车是必选项，剩下的三个按钮是多选项」）：
     *   受**多选配置** [CredentialManager.LOCK_STEPS]（经 [CredentialManager.lockSteps] 读）控制 ——
     *   勾了哪步就发哪步；都不勾 = 只发一条 0x07 上锁。
     *   与云端侧 [com.qinl.car.pub.CloudLockChain] 共用**同一份**配置。
     *
     *   ⚠ 老用户兼容在 [CredentialManager.lockSteps] 里：没写过新键就回落旧开关
     *     （开 = 全勾，关 = 只锁车）。老配置里遗留的 `ac_off` 会在那里被自动过滤掉。
     */
    fun lockChain(): List<Step> {
        val steps = CredentialManager.lockSteps()
        return buildList {
            // ★ 3.14.194：`ac_off`（关空调）曾从链里移除（"熄火即关空调"）。
            // ★ 3.15.11：车**已熄火**时车机对熄火帧(0x09)**零应答**（同会话 0x05/0x0c/0x07 都秒回），
            //   会误报「熄火失败」。这里把熄火标记为「宽容无回执」——只对"未回执行结果"宽容，
            //   连接断开/认证不通/码被拒仍照常报失败（真故障不能被吞）。
            if (steps.contains("off")) codeOf("STALL_VEHICLE")?.let { add(Step("off", "熄火", it, tolerantNoAck = true)) }
            // ★★★ 3.15.62（用户 2026-10-11「部分车型熄火命令执行不了，只有关空调命令才能熄火」）：
            //   恢复 `ac_off` 这一步，界面显示名「熄火候选」—— 发的仍是**关空调**蓝牙码（TURN_OFF_AC）。
            if (steps.contains("ac_off")) codeOf("TURN_OFF_AC")?.let { add(Step("ac_off", "熄火候选", it)) }
            if (steps.contains("windows")) codeOf("RISE_AUTO_WINDOW")?.let { add(Step("windows", "关车窗", it)) }
            add(Step("lock", "锁车", 0x07))     // ★ 必选：永远在
        }
    }

    /** 仅用于展示：本机可用的联动链描述（不含码值）。 */
    fun lockChainLabels(): List<String> = lockChain().map { it.label }

    /**
     * 逐条执行锁车联动链。
     *
     * @param ctx    Android Context
     * @param mac    已绑定的车机 MAC
     * @param onStep 每完成一步回调一行人话（写日志 / 通知用），可空
     */
    suspend fun runLockChain(
        ctx: Context,
        mac: String,
        onStep: ((String) -> Unit)? = null
    ): Outcome {
        val chain = lockChain()
        val client = BydBleSignClient.getInstance(ctx)
        var okCount = 0
        var lockOk = false
        /** ★ 3.14.181：链内短路标记 —— 一旦判定链路不通，后面的步骤一步都不发。 */
        var aborted = false
        val notes = ArrayList<String>(chain.size)

        chain.forEachIndexed { i, step ->
            // ★★★ 3.14.181（用户 2026-10-08 授权改法「A」）：**链内短路**。
            //
            //   用户实测现场（控制台账）：
            //     锁车（自动·离开）蓝牙联动·失败 `关空调✗→熄火✗→关车窗✗→锁车✗` **123.2s** · 信号 -95 dBm
            //   —— 123.2s ≈ 4 × 45s（[BydBleSignClient.TIMEOUT_MS]），即**四步全在等超时**，
            //   期间车一直没锁上，用户干等两分钟。
            //
            //   判据：链路级失败（连不上 / 握手不通 / 认证被拒 / 超时）意味着**后续每一步都要
            //   重新建连 + 握手**，弱信号下只会更慢、更不可能成功 —— 继续发就是纯白等。
            //   已判定不通 ⇒ 整条链立即中止，把控制权尽快交给云端兜底。
            //
            //   兜底保证（车不会漏锁）：上层在蓝牙失败后必然转「蓝牙失败→云端」——
            //     · 自动：见 `BleScanService.autoAction` → `reportGate("far")` → `CloudLockChain.run`（含 lock）
            //     · 手动：见 `WebBridge` 控车 lock 失败分支 → 远程链路 `CloudLockChain.run`（含 lock）
            //   云端链里同样有「锁车」这一步，所以这里跳过 lock 不会让车漏锁，只是换了通道。
            // ★★★ 3.14.192（用户 2026-10-09「**蓝牙 80-99 锁车失败，这个问题要处理**」）：
            //   **链内短路不许把「锁车」一起吃掉**。
            //
            //   为什么必须改：锁车是**必选步**（关空调 / 熄火 / 关车窗 都只是可选项），
            //   而且是整条链里**唯一"不做就出事"**的一步 —— 车没锁 = 真丢了。
            //   用"前面某步失败"去连坐它，等于拿最关键的步骤给最不关键的步骤陪葬。
            //
            //   现场（pub-logs 2026-10-07~09 全量统计）：
            //     · 判定「远离」→ 蓝牙锁车链：**失败 25 次，其中「锁车✗」23 次（92%）**
            //     · 弱信号区（RSSI -80~-99）尤其严重：第一步「关空调」握手就要撞
            //       GATT 133（`2902 描述符写入结果 status=133`）/ 断开（`status=8`）
            //       —— 全库两天 `status=133` 出现 6372 次
            //     · 一步失败 ⇒ 181 的短路把它**后面全部跳过**（锁车也在内）⇒ `lockOk=false`
            //       ⇒ 转云端；而**云端链当时也有同样的短路**（同样吃掉锁车）
            //       ⇒ 两条路都没锁上（两天里"蓝牙失败 + 云端也失败"共 12 次）
            //
            //   改动语义：短路只用来省掉**中间三个可选项**的白等（181 的初衷：别白等 123 秒）；
            //   **「锁车」永远照发**。代价最多是这一步的一次握手 / 一次超时（≤45s），
            //   换来"车一定被锁"—— 这笔账怎么算都值。
            if (aborted && step.action != "lock") {
                notes.add(step.label + "⊘跳过")
                onStep?.invoke("${step.label} 跳过：蓝牙链路已不通，不再逐个白等（每步最长 45 秒）")
                return@forEachIndexed
            }
            if (aborted) {
                // 能走到这里 = aborted 且这一步是「锁车」：前面虽然放弃了，锁车单独再试一次。
                onStep?.invoke("锁车：（前面步骤已放弃）锁车是必选步，仍单独再试一次")
            }
            // ★ 3.14.104（用户：「联动指令中间不要加延时了」）：**步骤间不再等待**。
            //   顺序仍严格保证 —— 每步是独立 GATT 会话，且 executeSignedCommand 会等到
            //   车端回执行结果帧（最长 3 秒）才返回，所以下一步天然排在上一步之后，
            //   不会并发、不会乱序，只是不再额外空等。
            val r: Result<String> = try {
                client.executeSignedCommand(mac, step.code)
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val good = r.isSuccess && r.getOrNull()?.isNotBlank() == true
            val why = r.getOrNull()?.takeIf { it.isNotBlank() }
                ?: r.exceptionOrNull()?.message ?: "未知"
            // ★ 3.15.11（合并自测试版线）：车**已熄火**时车机对熄火帧**幂等无回执**（不是故障）——
            //   判据**收紧**为：这一步宽容 + 失败原因确为「未回执行结果」（控制帧已发出、车机没回结果帧）。
            //   ⚠ 连接断开 / 认证不通 / 码被拒（why 是别的）**仍走 else 报失败**，真故障绝不能被吞。
            val noAckSkipped = !good && step.tolerantNoAck && why.contains("未回执行结果")
            when {
                good -> {
                    okCount++
                    if (step.action == "lock") lockOk = true
                    notes.add(step.label + "✓")
                    onStep?.invoke("${step.label} 完成")
                }
                noAckSkipped -> {
                    notes.add(step.label + "⊘")
                    onStep?.invoke("${step.label} 跳过：车机未回执（车已熄火时车机不回执，视为已熄火）")
                }
                else -> {
                    notes.add("${step.label}✗")
                    onStep?.invoke("${step.label} 失败：$why")
                    // ★★★ 3.14.181（改法「A」）：**第一步失败即中止整条链**。
                    //   实测联动全超时会白等到 123 秒（当时四步 × 45s），而链路已不通时后面几步
                    //   只会重复同样的失败 —— 立刻收手，让上层尽快走云端兜底把车锁上。
                    if (i < chain.lastIndex) {
                        aborted = true
                        onStep?.invoke("蓝牙链路已不通，后面 ${chain.size - i - 1} 步不再白等，立即转云端兜底")
                    }
                }
            }
            Log.i(TAG, "锁车联动 ${i + 1}/${chain.size} ${step.label}(0x%02x) -> ${if (good) "OK" else "FAIL"}"
                .format(step.code))
        }

        // ★ 3.14.150 / 3.14.177：**没勾**的步骤不该报"码未取到，本步跳过"
        //   （那会让人误以为漏做了联动）。只有勾了、且码确实缺失时才如实说明。
        // ★ 3.14.194：`ac_off` 已从联动链移除，这里不再判它（[lockSteps] 也过滤掉了）。
        val want = CredentialManager.lockSteps()
        val skipped = buildList {
            if (want.contains("off") && codeOf("STALL_VEHICLE") == null) add("熄火")
            if (want.contains("windows") && codeOf("RISE_AUTO_WINDOW") == null) add("关车窗")
        }
        val detail = buildString {
            append(notes.joinToString(" → "))
            if (skipped.isNotEmpty()) {
                append("（")
                append(skipped.joinToString("/"))
                append(" 的蓝牙码未取到，本步跳过）")
            }
        }
        return Outcome(okCount, chain.size, detail, lockOk)
    }
}
