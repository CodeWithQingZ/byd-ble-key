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
 *   ★ 2026-10-04 用户定案：锁车走**四联动**，顺序为
 *       关空调 → 熄火 → 关车窗 → 锁车
 *     （相比服务器原链，把「关空调」提早到「熄火」之前）。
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
 *   所以熄火必须在关窗之前；本链顺序：**ac_off → off → windows → lock**。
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
     * 锁车联动链：**关空调 → 熄火 → 关车窗 → 锁车**（用户 2026-10-04 定案，四联动）。
     *
     * ⚠ 蓝牙侧「关空调」用的是官方 so 的 `TURN_OFF_AC` 码（未单独实车标定）。
     *   开空调**不能**走蓝牙（BLE 控制帧没有参数位，放不下温度/时长），
     *   但**关**空调不需要任何参数，帧能装下，所以这一步可以走 BLE；
     *   码值取自官方 so（不是手工推断），且在白名单内。
     *
     * 关空调 / 熄火 / 关窗的码缺失时会自动从链中剔除（并在 [Outcome.detail] 里说明），
     * 但**锁车这一步永远在**（0x07 已真机标定）。
     *
     * ★ 3.14.150：受「锁车四联动」总开关（[CredentialManager.LOCK_CHAIN]）控制 ——
     *   关掉时**直接退化成单条上锁**（只有 0x07），与云端侧 [com.qinl.car.pub.CloudLockChain]
     *   共用同一个开关，保证蓝牙/云端行为一致。
     */
    fun lockChain(): List<Step> {
        // 用户在界面关掉「锁车四联动」→ 单上锁：不关空调、不熄火、不关窗。
        if (!CredentialManager.lockChainEnabled()) return listOf(Step("lock", "锁车", 0x07))
        return buildList {
            codeOf("TURN_OFF_AC")?.let { add(Step("ac_off", "关空调", it)) }
            // ★ 3.15.11：车**已熄火**时车机对熄火帧(0x09)**零应答**（同会话 0x05/0x0c/0x07 都秒回），
            //   会误报「熄火失败」。这里把熄火标记为「宽容无回执」——只对"未回执行结果"宽容，
            //   连接断开/认证不通/码被拒仍照常报失败（真故障不能被吞）。
            codeOf("STALL_VEHICLE")?.let { add(Step("off", "熄火", it, tolerantNoAck = true)) }
            codeOf("RISE_AUTO_WINDOW")?.let { add(Step("windows", "关车窗", it)) }
            add(Step("lock", "锁车", 0x07))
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
        val notes = ArrayList<String>(chain.size)

        chain.forEachIndexed { i, step ->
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
                }
            }
            Log.i(TAG, "锁车联动 ${i + 1}/${chain.size} ${step.label}(0x%02x) -> ${if (good) "OK" else "FAIL"}"
                .format(step.code))
        }

        // ★ 3.14.150：开关关掉时链里**本来就只有锁车**，不该报"码未取到，本步跳过"
        //   （那会让人误以为漏做了联动）。只有开关开着、且码确实缺失时才如实说明。
        val chainOn = CredentialManager.lockChainEnabled()
        val skipped = buildList {
            if (chainOn) {
                if (codeOf("TURN_OFF_AC") == null) add("关空调")
                if (codeOf("STALL_VEHICLE") == null) add("熄火")
                if (codeOf("RISE_AUTO_WINDOW") == null) add("关车窗")
            }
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
