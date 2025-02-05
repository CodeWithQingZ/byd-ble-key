package com.qinl.car.pub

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
 *   这套链不是比亚迪的行为（官方 autokey / 林枢 / 磁贴里锁车都是**单条**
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

    /** 链里的一步。
     * ★ 3.16.34：`guarded` 不再写死 =（action=="lock"），改由 [chain]/[run] 按调用路径传入 ——
     *   自动路径 true（保留靠近自动的风控/频控保护）；手动路径 false（见 [run] 注释）。 */
    data class Step(val action: String, val label: String, val guarded: Boolean = false)

    /** 一次联动的执行结果。 */
    data class Outcome(
        val okCount: Int,
        val total: Int,
        val detail: String,
        /** 关键步（lock）是否成功 —— 上层据此决定"锁上没有" / 是否回落其他通道。 */
        val keyOk: Boolean
    )

    /**
     * 联动链定义。顺序即执行顺序 —— **★ 3.20.39 起由 [CredentialManager.lockChainOrder] 决定**：
     *   · `lock`（默认）：锁车 → 熄火 → 关车窗
     *   · `off`         ：熄火 → 锁车 → 关车窗
     * 关车窗恒在最后（云端关窗有「必须已熄火」的前置校验，否则固定回 code=283）。
     *
     * ⚠ 3.20.39 之前这里写死的是「熄火 → 关车窗 → 锁车」（锁车恒在最后），
     *   与蓝牙腿 3.16.87 起就改成「锁车第一」的顺序**长期不一致** ——
     *   同一份配置，蓝牙先锁车、云端兜底却最后锁车。现在三通道同源，以默认值为准即对齐蓝牙。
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
    fun chain(guarded: Boolean = true, only: Set<String>? = null): List<Step> {
        // ★★★ 3.20.39（用户 2026-10-27）：「锁车和熄火的顺序做成可调的，让用户可以选择先做哪个，
        //   但最后一步一定是关车窗。这个顺序用户改完之后，云端和蓝牙都要做出相对应的变化。」
        //   ⇒ 顺序统一由 [CredentialManager.lockChainOrder] 给出（蓝牙腿读的是同一函数），
        //   这里不再自己写死"熄火→关窗→锁车"。
        //   · "lock"（默认）：锁车 → 熄火 → 关车窗
        //   · "off"         ：熄火 → 锁车 → 关车窗
        //
        //   `only`：★★★ 3.20.39（同轮）：「云端发送只发送用户选择的联动动作里面失败的。
        //   如果没有选择的动作，不进行重发」—— 复核发现只有部分项没达成时，
        //   补发**只发失败的那几步**，不做整链重发（整链重发会把已经成功的步骤再做一遍，
        //   既慢又可能把刚锁上的车重新唤醒）。null = 按配置全链（正常锁车路径）。
        //   ⚠ `only` 里给 "lock" 也只会发锁车，不会顺带熄火/关窗。
        val order = CredentialManager.lockChainOrder()
        return buildList {
            for (id in order) {
                if (only != null && !only.contains(id)) continue
                when (id) {
                    "lock" -> add(Step("lock", "锁车", guarded))
                    "off" -> add(Step("off", "熄火"))
                    // ★ 3.15.62（用户 2026-10-11「部分车型熄火命令执行不了，只有关空调命令才能熄火」）
                    //   `ac_off` = 底层动作仍是关空调（CLOSEAIR），只是显示名叫「熄火候选」。
                    "ac_off" -> add(Step("ac_off", "熄火候选"))
                    "windows" -> add(Step("windows", "关车窗"))
                }
            }
            // 兜底：正常全链（only == null）至少要有锁车这一步。
            if (isEmpty() && only == null) add(Step("lock", "锁车", guarded))
        }
    }

    /**
     * 逐条执行锁车联动链（全云端）。
     *
     * @param onStep 每完成一步回调一行人话（写日志 / 通知用），可空
     * @param guarded ★★★ 3.16.34（用户 2026-10-18 报「手动控制为什么要报错，不是取消拦截了吗」）：
     *   **手动路径必须传 false**。旧实现把「锁车步的风控/频控保护」写死在 Step 上
     *   （`guarded = action=="lock"`），而手动点按钮也走这条链 ⇒ 手动锁车照样过
     *   [CloudCmdQueue.guard] —— 自动路径撞过 224 的冷却期、或 10 秒内重复点按钮，
     *   手动锁车直接被拦在入队前（「锁车✗」，实际根本没发出去）。3.16.31 取消的是
     *   「下发前拉车况预检」，guard 这层漏了。现在语义归位：
     *     · **自动路径**（BleScanService 走远落锁/复核补发）不传 = true，保护保留；
     *     · **手动路径**（WebBridge 控车面板）传 false，点多少次都直接发。
     * @param manual ★★★ 3.16.44（用户 2026-10-18：「手动只锁车 自动保持联动」）：
     *   **手动路径传 true —— 只发单条 lock，忽略熄火/关车窗等可选联动步**。
     *   联动（收拾车：熄火→关窗→锁上）是**自动**离车落锁的语义；用户手动点「锁车」
     *   就该是单条 LOCKDOOR（与官方 APP 一致），不该顺手把车熄火关窗。
     *   手动想要联动 → 用设置里的多选 + 自动路径，或者将来给手动加独立配置。
     */
    suspend fun run(
        onStep: ((String) -> Unit)? = null,
        guarded: Boolean = true,
        manual: Boolean = false,
        only: Set<String>? = null
    ): Outcome {
        val steps = if (manual) listOf(Step("lock", "锁车", guarded)) else chain(guarded, only)
        var okCount = 0
        var lockOk = false
        /** ★ 3.14.181：链内短路标记（只对"超时取消"生效，详见循环里的说明）。 */
        var aborted = false
        /** ★ 3.14.181：最近一次 `runStep` 的结果是否为「超时取消」（通道卡住）。 */
        var lastCancelled = false
        val notes = ArrayList<String>(steps.size)

        // ★★★ 3.20.27（用户 2026-10-27 原话：「锁车联动自定义延时云端发送和蓝牙发送都要生效云端，
        //   把这个也改一下」）：**步骤间隔在云端腿也要生效**。
        //
        //   以前只有蓝牙腿读它（[com.qinl.car.pub.bluetooth.BleLinkage.runLockChain] 的
        //   `if (i > 0 && gapMs > 0L) delay(gapMs)`），云端腿完全忽略 ⇒ 用户把「步骤间隔」
        //   填了 1500，蓝牙锁车按 1.5s 走、云端兜底锁车还是背靠背连发 —— 同一台车、同一个
        //   配置，两个通道两种行为，兜底那条反而是最容易失败的那条。
        //
        //   口径**直接复用** [com.qinl.car.pub.bluetooth.BleLinkage.lockStepGapMs]（0~3000 夹取），
        //   不在这里另写一套读法 —— 否则两处上限/默认值迟早漂。
        //
        //   ⚠ 语义与蓝牙腿对齐：**第 2 步起**，每步真正下发前等 gapMs；默认 0 = 不等待
        //     （= 3.20.26 的行为，没填的人体感不变）。
        //   ⚠ 只在"真要发这一步"时等 —— `⊘跳过` 的步骤不等，否则白等 N 个间隔。
        //   ⚠ 云端本来就 `await` 车端终态（CloudCmdQueue 轮询到结果 / 30s 超时），
        //     这里的间隔是**再加一段**给车机留处理窗口：云端的失败症状与蓝牙同源
        //     （车机执行完一条有处理窗口，紧跟的第二条容易被拒 / 关窗撞 283）。
        val gapMs = com.qinl.car.pub.bluetooth.BleLinkage.lockStepGapMs()
        if (!manual && steps.size > 1 && gapMs > 0L) {
            onStep?.invoke("联动链：${steps.size} 步，步骤间隔 ${gapMs}ms（蓝牙/云端同一份配置）")
        }
        /** 已经真正下发过几步 —— 间隔从第 2 步开始算。 */
        var sentSteps = 0

        // ★★★ 3.14.179：把"提交 + 等结果"抽成局部函数 —— 撞 283 时要能原样再跑一次。
        // ★★★ 3.16.87（用户 2026-10-22「把这个防风控的代码 把自动操作的兜底拦截去掉」）：
        //   `force = true` ⇒ **这一步不吃 `CloudCmdQueue.guard` 的 10 秒同动作频控**。
        //   只给"兜底性质的补发"用，见下方 lock 步的幂等重发。
        suspend fun runStep(step: Step, force: Boolean = false): Pair<Boolean, String> {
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
            }, guarded = step.guarded && !force)
            return done.await()
        }

        for ((stepIdx, step) in steps.withIndex()) {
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
            // ★★★ 3.20.27：步骤间隔（见 gapMs 处注释）。放在这里 = 只对**真要下发**的步生效，
            //   已被 `⊘跳过` 的步骤不会白等；重试（283 / 幂等重发）属于同一步的补发，不再等。
            if (sentSteps > 0 && gapMs > 0L) {
                onStep?.invoke("等 ${gapMs}ms 再发「${step.label}」（给车机留处理窗口）")
                delay(gapMs)
            }
            sentSteps++
            // ★★★ 3.16.31（用户 2026-10-17：「我不是让你把蓝牙控制的、云端获取的这个验证取消了吗」）：
            //   **删掉「下发前先拉车况、已达标就跳过」的预检。**
            //
            //   这段是 3.15.83+ 加的（当时为了省重复下发），但它带来两类必翻的错误：
            //     ① **空壳车况被当成"已完成"**（PLATE_0007 实证）：`awaitState` 首帧取的是
            //        EP_REALTIME_REQUEST 的受理回执 —— 114 字段、onlineStatus=-1、time=0、全 0。
            //        四窗全 0（未上报）恰好让 `windows_open_n==0` 成立 ⇒ 判"已关窗"跳过；
            //        2 秒后同一台车的 RESULT 报文才显示 leftFrontWindow=2（真开着）⇒ 窗压根没关。
            //     ② **车机推云滞后**：缓存报旧态，把"没做"挡成"跳过" = 漏做。
            //   两类的共同点：**拿一个不可信的观测去否决一个必需的动作**。锁车链里每一步都是
            //   用户明确勾选要做的，宁可多发一次（车端幂等），也不能凭一次读不准的车况跳过。
            //   ⚠ 保留：aborted 短路（链路已不通时省掉中间可选项的白等）、锁车必发、
            //     关车窗撞 283 后的 awaitState("off") 等待（那是"等前置成立"，不是"跳过动作"）。
            var (good, why) = runStep(step)

            // ★★★ 3.14.179（云端提速的前置保护）：「关车窗」在云端有「**必须已熄火**」的前置校验 ——
            //   车没熄火就发，固定回 code=283「关闭车窗失败，请在车辆熄火状态下使用远程关闭功能」。
            //   本轮把执行确认轮询 8 轮 → 2 轮（见 BydCar.CONTROL_POLL_TIMES），熄火不再等满 12 秒
            //   ⇒ 关窗有可能"发早了"。这里撞 283 就**退避 2.5 秒重试**（最多 2 次）——
            //   熄火迟早会生效，等它一下就能自愈，不必为此把整条链再拖慢。
            //   ⚠ 只对 windows 这一步做（283 只可能是它的前置），其余步骤语义一字不变。
            // ★★★ 3.16.3 修（用户 2026-10-16「用户不候选熄火 / 手动熄火 / 自动解锁不会关闭车窗」）：
            //   复现路径 = **锁车动作里没勾「熄火」**，用户自己手动熄火后离车，自动锁车；此时
            //   链路里没有任何人为他等"熄火已生效"，关车窗一头撞上云端的硬前置（code=283
            //   「请在车辆熄火状态下使用远程关闭功能」）。
            //   旧实现撞 283 只是 `delay(2.5s)` 再原样重发，最多 2 次 —— 共 5 秒。
            //   但**手动静止熄火**后云端车况刷新常常比 5 秒慢得多（车辆休眠、状态上报稀疏），
            //   于是 5 秒后重发仍是"未熄火" ⇒ 关窗静默失败，用户看到的就是「锁上了、窗没关」。
            //   现在改为：撞 283 ⇒ **先等车况自己确认熄火**（awaitState("off")），
            //   确认到熄火再重发（这才是真正让前置条件成立的等法）；确认不到就如实报出来，
            //   不再盲目连发。⚠ 只有 windows 步、且**已经失败之后**才付出这段等待 ——
            //   正常路径（车已熄火，首帧就达标）一秒都不多花。
            if (!good && step.action == "windows" && why.contains("283")) {
                var tries = 0
                while (!good && tries < 2) {
                    tries++
                    // 第一轮多等（手动静止熄火后状态普遍滞后），第二轮收敛，别把锁车拖太久
                    val waitMs = if (tries == 1) 6_000L else 3_000L
                    val offOk = try {
                        com.qinl.car.pub.cloud.CloudRoute.awaitState("off", waitMs, 1_000L)
                    } catch (_: Throwable) { false }
                    onStep?.invoke(
                        if (offOk) "关车窗 撞「需先熄火」(283)：车况已确认熄火 → 重发（第 $tries 次）"
                        else "关车窗 撞「需先熄火」(283)：等了 ${waitMs / 1000} 秒车况仍未报熄火 → 重发（第 $tries 次）"
                    )
                    if (!offOk) delay(RETRY_283_WAIT_MS)   // 没确认到熄火，再补一小段退避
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

                // ★★★ 3.16.44（PLATE_0010 实锤的「云端锁车假成功」）：
                //   watch 通道 remoteControl 对 lock 的响应是无 uuid 空载荷（3.15.113 实测常态），
                //   「云端已受理」≠「车端执行」—— PLATE_0010 17:16 三条全✓、车况 DoorLock 始终=1（未锁），
                //   官方 APP 同样锁不上（TBOX 链路问题）。3.15.26 的「受理即成功」在这里就变成谎报。
                //   ⇒ lock 步「下发成功」后**用真实车况验收**：触发车况 + 每秒轮询，最多 6s。
                //     · 车况确认 locked → 维持成功（多一层实证，不亏）；
                //     · 车况确认未锁 → **幂等重发一条 lock**（车端可能没收到）再验 5s；
                //       仍未锁 → keyOk=false，如实报「车辆未执行」，上层通知/台账不再谎报成功；
                //     · 复查本身拉不到车况（异常/离线）→ 不冤枉这条已受理的指令，维持原判，
                //       detail 注明「车况复查失败，结果未确认」。
                //   ★ 3.16.44 二次修正（用户：「手动不复核」）：复查**只做在自动路径**（manual=false）——
                //     手动点「锁车」保持一键即回，不等车况（快是手动的第一体验）；自动落锁是无人
                //     监督的关键动作，必须复核。手动假成功的风险由用户点完后的车况页自行印证。
                //   ★★★ 3.20.40（用户 2026-10-27「顺序可调」之后的老用户核查）：**只在 lock 是
                //   链上最后一步时才做这段车况复验**。
                //   为什么必须加这个条件：3.20.39 把顺序改成默认「锁车第一」之后，这段复验
                //   （最长 6s，未锁时还要幂等重发 + 再验 5s）就从"链尾收尾"挪到了"链中间"，
                //   把后面的熄火、关窗整体推迟 6~11 秒 —— 那时车已经锁上、人已经走远，
                //   TBOX 正在休眠，云端关窗正好撞上「需先熄火 / 车机不响应」，**顺序设置等于失效**。
                //   日志实证（补发路径 5 次全中）：
                //     10-26 12:36:22 / 13:27:20(×2) / 17:39:27、10-18 19:57:15
                //     ⇒「锁车：车况复查失败，结果未确认」**5/5 全是失败**，
                //   说明这 6 秒在补发场景里从来没换来任何信息，纯白等。
                //   而且这条幂等重发并不损失：lock 之后外层 [com.qinl.car.pub.BleScanService]
                //   的「三态复核」会真的去查 locked，没锁上就只补发 lock 一步（3.20.39 起）。
                //   ⇒ lock 在链尾（只锁车 / 手动 / 熄火在前）时行为与老版本**一字不差**。
                if (step.action == "lock" && !manual && stepIdx == steps.lastIndex) {
                    val recheck = try {
                        com.qinl.car.pub.cloud.CloudRoute.awaitState("lock", 6_000L, 1_200L)
                    } catch (_: Throwable) { null }
                    when (recheck) {
                        true -> onStep?.invoke("锁车：车况已确认锁上")
                        null -> onStep?.invoke("锁车：车况复查失败，结果未确认")
                        false -> {
                            onStep?.invoke("锁车：车况确认未锁上 → 幂等重发一次 lock")
                            // ★★★ 3.16.87（用户 2026-10-22「把自动操作的兜底拦截去掉」）：
                            //   **必须 force**。上面 `awaitState("lock", 6s)` 已经花掉 6 秒，
                            //   而 `CloudCmdQueue.GUARD_MS` 默认 10 秒 ⇒ 这条"补一把"以前 100% 被
                            //   `guard()` 拦在入队之前（拦下来还不算 cancelled，直接判业务失败）⇒
                            //   车没锁上、日志写「锁车：已下发但车辆未执行」。
                            //   这是**同一次自动锁车意向内的幂等重发**，不是"用户连点两次"，
                            //   本来就该免于频控 —— 风控要拦的是短时间内反复无脑重发。
                            val again = runStep(step, force = true)
                            val recheck2 = try {
                                com.qinl.car.pub.cloud.CloudRoute.awaitState("lock", 5_000L, 1_200L)
                            } catch (_: Throwable) { null }
                            if (recheck2 != true) {
                                lockOk = false
                                okCount--
                                notes[notes.size - 1] = "锁车：已下发但车辆未执行"
                                onStep?.invoke(
                                    if (recheck2 == null) "锁车：重发后车况复查失败，结果未确认"
                                    else "锁车：重发后车况仍未锁上（车辆可能离线/TBOX 未执行）"
                                )
                            } else {
                                onStep?.invoke("锁车：重发后车况已确认锁上")
                            }
                        }
                    }
                }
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
