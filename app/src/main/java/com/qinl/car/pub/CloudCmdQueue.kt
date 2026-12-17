package com.qinl.car.pub

import com.qinl.car.pub.byd.BydException
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.cloud.WatchCloud
import com.qinl.car.pub.cloud.WatchQrService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * ★★★ 2026-09-29（用户：「云端指令发送 延时去掉 改成排队 超时30s取消」）
 *
 * 云端（走服务器）控车指令的**串行队列**。
 *
 * ## 为什么要有它
 * 改之前每点一次按钮就立刻发一条 HTTP：
 *   · 服务器那边 push_and_wait(wait=8) 会把请求**挂起最多 8 秒**等车机取走 ——
 *     连点三条就是 8+8+8 秒，界面只能干等，用户以为卡死；
 *   · 多条指令并发打到车机/比亚迪云，风控和抢会话（code=2 网络繁忙）全来了；
 *   · 某一条迟迟不回时，**没有任何机制放弃它**，UI 一直转圈。
 *
 * 改之后：
 *   · **这里**负责排队：同一时刻只跑一条，后面的老实排队；
 *   · 每条**总时长 30 秒**封顶，到点就是「已取消」，立刻让位给下一条，
 *     并把「为什么取消」如实报给用户（不是编一个成功、也不装没发生过）。
 *
 * ★★ 2026-09-29 再改：砍掉服务器之后，队列里跑的不再是「发一条 HTTP 给服务器」，
 *   而是 `BydLocal.command()` —— **App 直连比亚迪云**（PIN 校验 → 唤醒 → 下发）。
 *   排队这件事因此更重要了：比亚迪云对连发指令有明确风控（code=2 网络繁忙），
 *   串行 + 30 秒封顶正好是它的解药。
 *   ⚠ 现在没有 OkHttp 的 callTimeout 可用（走的是 HttpURLConnection，readTimeout 20s），
 *     所以 30 秒靠协程 `withTimeoutOrNull` 兜；IO 阻塞打不断，最坏多等它一次读完。
 *
 * ## 「取消」能做到什么程度（别吹牛，如实说）
 * 服务器端没有「按 id 撤销已入队指令」的接口，队列项靠 CMD_TTL=90 秒自然过期。
 * 所以这里的「取消」= **App 侧放弃这次等待并给用户明确交代**；
 * 超时后如果请求其实还在飞，OkHttp 的 callTimeout 会把它真的掐断（见 ServerApi）。
 * 已经下发到车机、车机正要执行的那一条，撤不回来 —— 这是客观限制，
 * 界面文案必须写「已取消（30 秒未返回结果）」，而不是「已撤销」。
 */
object CloudCmdQueue {

    /** 每条指令的总时限（含排队等待） */
    val TIMEOUT_MS: Long get() = AdvancedConfig.long("cloud.timeoutMs")

    /**
     * ★ 3.14.101：**排队上限**。
     *
     *   日志实测（phone-20261002 14:51~14:53）：一次操作被反复触发时，队列里能积压 20+ 条，
     *   每条最长 30 秒 ⇒ 最后进来的那条（ac_on）从入队到跑完 **50 秒**。
     *   排队本身没错，错的是**让队列无限长** —— 用户早就忘了前面几条，后面的还在慢慢跑。
     *
     *   8 条 ≈ 最坏 8 × 短等待，超过就如实拒绝，不再假装"已受理"。
     *   （正常使用——小爱一次一条链——永远到不了这个上限。）
     */
    val MAX_WAITING: Int get() = AdvancedConfig.int("cloud.maxWaiting")

    /** 队列排满时的提示文案 */
    val BUSY_TEXT: String get() = "前面排队太多（已达 $MAX_WAITING 条），这条没有排队 —— 请稍等几秒再试"

    // ── ★ 3.14.104：云端风控保护（**只保护「靠近自动落锁 / 靠近自动解锁」**）──────────
    //
    //  用户 2026-10-02 划定边界（3.14.103 我理解错了，只按动作名保护，太宽）：
    //    ✅ 要保护：**靠近判定自动触发的**解锁 / 锁车（BleScanService 的自动兜底路径）
    //    ❌ 不保护：手动点按钮的解锁 / 锁车、小爱语音的解锁 / 锁车、
    //              以及**所有其他控车动作**（空调 / 闪灯 / 寻车 / 后备箱 / 启动熄火）
    //
    //  为什么必须按「来源」而不是按「动作名」判：unlock / lock 这三个来源共用同一个
    //  动作名，光看名字分不开。所以 [submit] 多了 `guarded` 开关，**默认 false**，
    //  只有靠近自动那条路径显式传 true。
    //
    //  保护内容（只对自动路径）：
    //    ① 同动作最小间隔 [GUARD_MS]：短时间内重复 → 拦在入队之前（不打云端、不占队列位），
    //       如实告知原因，而不是照发一遍去撞风控（撞上后风控期内更糟）；
    //    ② 撞 224/2 之后冷却 [RISK_COOLDOWN_MS]：冷却期内不再重复打，越打越黑。
    //
    //  ⚠ 只拦"短时间内重复"。冷却是自愈的（到点自动放行），不会把功能永久焊死。

    /** 同动作的最小下发间隔（仅自动路径） */
    val GUARD_MS: Long get() = AdvancedConfig.long("cloud.guardMs")

    /** 撞上 224/2 之后的冷却时长（仅自动路径） */
    val RISK_COOLDOWN_MS: Long get() = AdvancedConfig.long("cloud.riskCooldownMs")

    /** 上次提交（= 已决定要打云端）的时刻，按动作记 */
    private val lastSubmitAt = HashMap<String, Long>()

    /** 风控冷却截止时刻，按动作记 */
    private val riskUntil = HashMap<String, Long>()

    /** 给用户看的中文动作名（只有自动这条路径会用到） */
    private fun cn(a: String): String = if (a == "unlock") "靠近自动解锁" else "离开自动锁车"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()

    @Volatile
    private var seq = 0
    private val waiting = AtomicInteger(0)   // 还没开始执行的条数（不含正在跑的那条）

    /** 当前排队等待的条数（正在执行的那条不算） */
    fun waitingCount(): Int = waiting.get()

    /** 队列是否忙（有在跑的或有在等的） */
    fun busy(): Boolean = gate.isLocked || waiting.get() > 0

    /** 一条指令从入队到结束的所有回调。全部在主线程之外（IO 线程）回调，调用方自己切线程。 */
    interface Callback {
        /** 入队：id = 本次序号，ahead = 前面还有几条 */
        fun onQueued(id: Int, ahead: Int)
        /** 轮到它了，正在下发 */
        fun onRunning(id: Int)
        /** 结束。cancelled=true 表示 30 秒超时被取消 */
        fun onDone(id: Int, ok: Boolean, note: String, detail: String, cancelled: Boolean, costMs: Long)
    }

    /**
     * 提交一条云端指令。
     * @param action  动作名（与 ServerApi 一致：lock/unlock/ac_on/…）
     * @param args    参数
     * @param guarded ★ 3.14.104：**只有「靠近判定自动触发」的解锁/锁车**才传 true
     *                （见 [GUARD_MS] 上方那段边界说明）。默认 false —— 手动按钮、
     *                小爱语音、其他所有动作都走默认值，**不受任何保护、行为一字不变**。
     */
    fun submit(action: String, args: Map<String, String>, cb: Callback, guarded: Boolean = false) {
        // ★★★ 3.15.111（用户 2026-10-14：「扫码登录账户之后…所有错误描述怎么都是关于
        //   账号没有登录？我们不是扫码方式吗？」）：**扫码会话也是合法云控凭据**。
        //   未登录账户不再一律拒绝 —— 有托管扫码会话就走 watch 域云控（WatchCloud），
        //   两条线互为备援：账户登录走 BydLocal，扫码授权走 watch。
        //   两边都没有 → 如实说明「还没授权」，并指出两条可行路径。
        // ★★★ 3.22.21：判据收敛到 CloudRoute.ready()。
        //   原来这里是 `!BydLocal.isConfigured() && !WatchQrService.hasSession()`，
        //   其中 WatchQrService.hasSession() 是**宽松版**（key 非空即 true）——
        //   扫码会话过期后 key 还在 ⇒ 判"已授权" ⇒ 指令照样入队 ⇒ 必失败，
        //   用户看到的却是"发了但没反应"。CloudRoute 用的是 WatchCloud.hasSession()
        //   （严格版：sign_token 与 encry_token 都在才算）。
        if (!com.qinl.car.pub.cloud.CloudRoute.ready()) {
            AppLog.add("控车→未授权（无账户凭据、无扫码会话），不发送云端请求：$action")
            cb.onDone(0, false, "", "尚未授权：请先在账户页「钥匙授权」扫一次码", false, 0L)
            return
        }
        val id = ++seq
        // ★ 3.14.104：风控保护（**只对靠近自动路径**，见 [guarded]）——
        //   拦在入队之前，既不打云端、也不占队列位置。
        if (guarded && (action == "unlock" || action == "lock")) guard(action)?.let {
            AppLog.add("控车风控保护（$action）：$it")
            // cancelled=false：这不是"超时取消"，就是**没发出去**（如实报原因，别混成一档）
            cb.onDone(id, false, "", it, false, 0L)
            return
        }
        val ahead = waiting.getAndIncrement()
        // ★ 3.14.101：队列排满 → 如实拒绝（见 [MAX_WAITING]）。
        //   先自增再判、超了再减回去，避免 get() 与入队之间的并发窗口。
        if (ahead >= MAX_WAITING) {
            waiting.decrementAndGet()
            AppLog.add("控车队列已满（$ahead 条在排队），拒绝：$action")
            cb.onDone(id, false, "", BUSY_TEXT, true, 0L)
            return
        }
        cb.onQueued(id, ahead)
        scope.launch {
            try {
                gate.withLock {          // ★ 串行：同时只有一条在跑
                    waiting.decrementAndGet()
                    cb.onRunning(id)
                    val t0 = System.currentTimeMillis()
                    var cancelled = false
                    var ok = false
                    var note = ""
                    var detail = ""
                    // 原始异常留一份（Result 是 value class，不能在下面用 res.exceptionOrNull()）
                    var rawEx: Throwable? = null
                    // ★★★ 3.20.11：云端受理但**没回执**时要后台跑「结果确认」的动作名
                    //   （null = 这条不用确认：动作不可判 / 已经拿到车端确认了）。
                    //   见 [CloudAckConfirm] 头注释：比亚迪的 remoteControlResult 不下发终态，
                    //   所以回执这条路已经放弃，改成下发后看车况。
                    var confirmAction: String? = null
                    // ★★★ 3.26.175：复核要按**实际通道**判语义（off 两条线能力不同），
                    //   从 command 返回的 `_via` 取（见 [CloudRoute.command]）。
                    var confirmVia = ""
                    // ★★★ 3.26.188：账户域 off 一律只发关空调（CLOSEAIR），返回恒带
                    //   `_off_mode=closeair`；复核判据跟着实际指令走（只认空调关）。
                    var confirmOffMode = ""
                    // ★ 2026-09-29：直连比亚迪云（PIN 校验 → 唤醒 → 下发，全在本机完成）
                    //   ★ 3.15.111：账户登录态走 BydLocal；否则（扫码会话）走 watch 域云控。
                    val res: Result<Map<String, Any?>>? = try {
                        withTimeoutOrNull(TIMEOUT_MS) {
                            runCatching {
                                // ★ 3.22.21：统一走 CloudRoute（内部按凭据自选通道）
                                com.qinl.car.pub.cloud.CloudRoute.command(action, args)
                            }
                        }
                    } catch (_: Throwable) { null }
                    val cost = System.currentTimeMillis() - t0
                    if (res == null) {
                        // 30 秒没跑完 → 取消
                        cancelled = true
                        detail = CANCEL_TEXT
                    } else if (res.isSuccess) {
                        // ★★★ 2026-10-02（用户：「你先把云端反馈修好」）：按**执行确认**分档，
                        //   不再一律报「已下发云端」。
                        //   `BydCar.sendCommand` 已经轮询过 `/control/remoteControlResult`：
                        //     ack="success"     → 车端**终态成功**；
                        //     ack="unconfirmed" → 云端已受理，但没等到终态 ⇒ 如实说「未确认」，
                        //                         **既不谎报成功，也不把受理误报成失败**。
                        //   （3.14.92 之前是假成功、3.14.92 是把受理当失败，两种都不可信。）
                        val ack = res.getOrNull()?.get("ack")?.toString().orEmpty()
                        ok = true
                        detail = ""
                        note = when (ack) {
                            "success" -> "已执行（车端已确认）"
                            // ★★★ 3.20.11（用户：「云端操作什么都是未回执」→「改」）：
                            //   实测定案 —— 比亚迪 `/control/remoteControlResult` **不下发执行终态**
                            //   （watch 域无 uuid、用 serial 查恒回 code=2；账户域 163 次全是
                            //   `code=0` + 4 个字段、不含 controlState/res）。所以这里**不再提"未回执"**：
                            //   那不是"出了问题"，是这条通道的固有行为。真正的确认交给
                            //   [CloudAckConfirm] 在后台用车况反推，十来秒后会**原地改判**这一条。
                            "unconfirmed" -> "已下发给云端（该通道不回执，正在用车况复核…）"
                            else -> "已下发云端"
                        }
                        if (ack == "unconfirmed" && CloudAckConfirm.supports(action)) {
                            confirmAction = action
                            confirmVia = res.getOrNull()?.get("_via")?.toString().orEmpty()
                            confirmOffMode = res.getOrNull()?.get("_off_mode")?.toString().orEmpty()
                        }
                        // ★ 13-2（审查报告）：删「cost >= TIMEOUT_MS-50 → cancelled=true」——
                        //   这是**成功分支**，云端已回话再把成功改判「超时取消」纯属自伤
                        //   （最后 50ms 到手的成功也被枪毙）。超时语义只该作用于没等到结果的路径。
                    } else {
                        val ex = res.exceptionOrNull()
                        rawEx = ex
                        val msg = ex?.message.orEmpty()
                        when {
                            ex is BydLocal.NotConfigured -> detail = ex.message ?: "还没配置比亚迪账号"
                            ex is BydException -> {
                                // ★ 3.14.104：**靠近自动路径**撞上 224 → 记冷却，别继续拿云端当靶子打
                                markRisk(guarded, action, ex.code)
                                // ★ 云端业务码**如实翻译**（这条以前被服务器吞了，见 byd_service.do_cmd 的 ok=True）
                                detail = when (ex.code) {
                                    // ★★★ 3.14.64：与 WebBridge.bydFriendly 统一口径 ——
                                    //   224 / 2 / 226 是**笼统业务码**（实测覆盖：参数/指令不被接受、
                                    //   车辆状态不允许、请求频次过高三类），云端不细分。
                                    //   ⚠ 用户 2026-09-26 明确纠正过「比亚迪不会挡指令，你别误判了」，
                                    //     所以这里**只摆云端原话，不做归因**。
                                    "2", "224", "226" -> "比亚迪云返回 code=${ex.code}：" +
                                        (ex.message?.substringAfter("message=", "")?.trim()
                                            ?.takeIf { it.isNotEmpty() } ?: "未说明原因")
                                    "283" -> "云端要求车辆熄火后才能执行（code=283）"
                                    "3008" -> "账号或密码不对，到设置页核对"
                                    // ★★★ 2026-10-02：控车轮询到**终态失败**（controlState=2 / res∉{1,2}）——
                                    //   这是车端**明确拒绝执行**，不是网络问题，重试也没用；
                                    //   云端 message 里通常带原因（例：283 需先熄火）。
                                    "ctrl_failed" -> "车端拒绝执行：" +
                                        (ex.message?.substringAfter("：", "")?.trim()
                                            ?.takeIf { it.isNotEmpty() } ?: "未说明原因")
                                    else -> "比亚迪云 code=${ex.code}：${ex.message ?: "未说明原因"}"
                                }
                            }
                            // ★★★ 3.15.113（用户截图：车况刷新失败 code=9001「已在其他手表
                            //   设备登录」）：扫码会话被其他手表顶掉 → 清掉死凭据 + 指引重扫。
                            //   云控线同理：不清的话下次还拿同一套死 token 打云端。
                            msg.contains("code=9001") -> {
                                WatchQrService.clearSession()
                                detail = "扫码授权已被其他设备顶掉，请到账户页「钥匙授权」重新扫码"
                            }
                            /* ★ 3.26.142（QL-20261206-557）：9002/9003 是扫码会话**过期失效**，
                               与"被别的设备顶掉"不同 —— 会话记录还在，只是云端不认了。
                               这里不清凭据（重扫会覆盖），但必须一句话说清：要重扫、蓝牙不受影响。
                               以前落到 else，界面显示「登录失效，请重新扫码登录」但没有主语，
                               用户以为是自己控车操作被拒（现场就是"微动解锁后报 9003"）。 */
                            msg.contains("code=9002") || msg.contains("code=9003") -> {
                                detail = "扫码授权的登录已失效（云端要重新扫码），蓝牙通道不受影响；" +
                                    "到账户页「钥匙授权」重扫一次即可恢复云端兜底与锁车复核"
                            }
                            msg.contains("timeout", true) || msg.contains("超时") -> {
                                cancelled = true
                                detail = CANCEL_TEXT
                            }
                            else -> detail = FriendlyError.fromException(ex)
                        }
                    }
                    // ★ 2026-09-30：失败一定要留原始异常，否则界面只有"原因不明"、日志也是空的
                    if (!ok) {
                        try {
                            AppLog.add("控车失败[$action]：$detail")
                            AppLog.add("↳ 原始异常：" + FriendlyError.detail(rawEx))
                        } catch (swE: Throwable) { AppLog.swallow("cloud.queue:283", swE) }
                    }
                    cb.onDone(id, ok, note, detail, cancelled, cost)
                    // ★★★ 3.20.11：台账已经在调用方的 onDone 里落盘了 → 立刻挂后台「结果确认」。
                    //   `anchor` 取 onDone **之后**这一瞬：调用方写台账用的 ts 就在它前面几毫秒，
                    //   [CmdLogStore.reviseRecent] 的 `[anchor-50, anchor+3000]` 窗口正好罩住。
                    //   ⚠ 只对「云端受理了但没回执」的动作挂；拿不到车端确认又不挂的话，
                    //     台账就永远停在"已下发"，用户看不出到底成没成。
                    confirmAction?.let { a ->
                        CloudAckConfirm.schedule(a, System.currentTimeMillis(), confirmVia, confirmOffMode)
                    }
                }
            } catch (t: Throwable) {
                // withLock 被取消/异常：无论如何都要给回调，否则 UI 永远转圈
                try {
                    AppLog.add("控车异常[$action]：" + FriendlyError.fromException(t))
                    AppLog.add("↳ 原始异常：" + FriendlyError.detail(t))
                } catch (swE: Throwable) { AppLog.swallow("cloud.queue:300", swE) }
                cb.onDone(id, false, "", FriendlyError.fromException(t), false, 0L)
            }
        }
    }

    /**
     * ★ 3.14.104：放行判定。返回 null = 可以发；返回文案 = 拦下并说明原因。
     *
     * 只有**靠近自动路径**会走到这里（调用方传了 `guarded = true`，见 [submit]）。
     */
    private fun guard(action: String): String? = synchronized(lastSubmitAt) {
        val now = System.currentTimeMillis()
        val until = riskUntil[action] ?: 0L
        val last = lastSubmitAt[action] ?: 0L
        when {
            now < until -> "云端刚判定风控（224），还有 ${(until - now + 999) / 1000} 秒才允许再发「${cn(action)}」"
            now - last < GUARD_MS ->
                "「${cn(action)}」${(now - last) / 1000} 秒前刚下发过，云端对这个动作有风控，${GUARD_MS / 1000} 秒内不重复发"
            else -> {
                lastSubmitAt[action] = now
                null
            }
        }
    }

    /**
     * ★ 3.14.104：**靠近自动路径**撞上风控 → 记一段冷却，冷却期内不再重复打云端。
     *   手动 / 小爱路径永远不记（`guarded=false`），它们的行为一字不变。
     */
    private fun markRisk(guarded: Boolean, action: String, code: String) {
        if (!guarded || (action != "unlock" && action != "lock")) return
        if (code != "224" && code != "2") return
        synchronized(lastSubmitAt) {
            riskUntil[action] = System.currentTimeMillis() + RISK_COOLDOWN_MS
        }
        AppLog.add("控车：${cn(action)} 撞云端风控（code=$code）→ 冷却 ${RISK_COOLDOWN_MS / 1000} 秒内不再重复发")
    }

    const val CANCEL_TEXT = "已取消：30 秒没等到执行结果（指令可能已下发，请看下车辆状态再决定要不要重发）"
}
