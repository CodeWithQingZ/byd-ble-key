package com.qinl.car.pub

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.byd.ble.channel.CarConditionStatus
import com.qinl.car.pub.bluetooth.BleDirectSession
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.wui.BleRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ★★★ 3.20.22（用户 2026-10-25 定案）：**拉车门自动上电 / 开空调**。
 *
 * ★★★ 3.20.27（用户 2026-10-27）：「开门上电加入，现在是上电、开空调，做成选项按钮
 *   **启动 / 上电 / 开空调 三选一**」，并明确「（启动 = ）APP 首页的启动控制」。
 * ★★★ 3.20.29（用户 2026-10-27）：「**取消启动 保留上电 开空调**」⇒ 收回二选一。
 *   ⇒ 选项两个，走哪条由「判据来源」决定（★ 3.20.35：双向锁死，不许兜底）：
 *     · 判据蓝牙车况 ⇒ 上电 0x02 / 开空调 0x03，**只走蓝牙**，失败如实记，不转云端；
 *     · 判据云端车况 ⇒ 上电 / 开空调**只走云端**，一个蓝牙帧都不发。
 *   ⚠ 底层事实：官方 so 电源类只有 0x02 一个码，所以当初那个「启动」和现在的「上电」
 *     车上效果相同，差别只在链路（详见 [BleRuntime.DOOR_START_CMD_POWER] 的注释）。
 *
 * ## 用户原话（本文件的需求来源，不加任何额外条件）
 *   「自动上电 指令0x02 或者 开空调指令 做成2选1。**只要确保蓝牙连接状态**，
 *     用户拉车门，**获取到这个拉车门这个状态就可以**。然后用户选择指令 0x02，
 *     或者开空调，这里去发送启动。」
 *
 * ## 它做什么（三句话）
 *   1. 自动解锁（或手动解锁）之后**布防** [BleRuntime.DOOR_START_WINDOW_MS]；
 *   2. 布防窗内从 **0x3D 车况帧**里拿到「左前门 关(1) → 开(2)」这个**状态变化**；
 *   3. 命中就按用户选的指令发**一次**（启动 / 上电 / 开空调），走 [CarActionRunner]
 *      （与手动控车同一条路：车况门控 → 蓝牙优先 → 云端兜底；上电只走蓝牙）。
 *
 * ## 为什么不判「车况帧」之外的东西
 *   用户明确说「获取到这个拉车门这个状态就可以」—— 所以**门开这个沿就是唯一主判据**，
 *   不要求 RSSI、不要求人在车内、不要求连续多帧。只加一条**安全闸**：
 *   若车况明确显示「已上电/已启动」（`isCarStalled() == false`），就不再补发 0x02 ——
 *   车都着着还去点火，既没意义也不安全；这一条只做**否决**，不额外要求任何前置条件。
 *
 * ## 门编码（实测标定，别改）
 *   1 = 关 / 2 = 开。证据链：官方 `CarConditionStatus.toChineseSummary()` 打 `门[LF=…]`；
 *   四门全关实测 `门[LF=1 RF=1 LR=1 RR=1 尾=1 盖=1]`；同族车窗 `doorWindowPercent*` 同编码。
 *
 * ## 一次布防只发一次
 *   命中即撤防。要再触发必须等下一次解锁重新布防 —— 否则用户上车后开个门、关个门，
 *   就会变成反复点火。
 */
object DoorStartWatcher {

    private const val DOOR_CLOSED = 1
    private const val DOOR_OPEN = 2

    /** 基线车况帧最多允许多旧（毫秒）。比这更旧的帧不拿来做「布防瞬间门已开」的判断。 */
    private const val BASELINE_FRESH_MS = 15_000L

    /**
     * ★★★ 3.21.53：「布防时门已经开着」还能算「用户刚拉开」的最大时长。
     *
     * 这条兜底本来是为**竞态**写的 —— 蓝牙解锁到布防之间只有几十毫秒，云端解锁可以差几秒，
     * 用户手快于程序很正常。但「**熄火下车**」这条链上，门是先开的、布防是后到的
     * （手机随人出车厢，RSSI 上升被判成「走近」→ 自动解锁 → 布防），
     * 这时若还无条件当「刚拉开」，就会在车已经熄火停好的情况下再发一次 0x02 把车点着。
     *
     * 5 秒 = 竞态可能的最大宽度（云端解锁 → 布防 → 下一帧 0x3D 的延迟）。
     * 超过 5 秒还开着，只能是"本来就开着"——不认，等下一次真正的「关→开」沿。
     */
    private const val DOOR_EDGE_GRACE_MS = 5_000L

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var deadlineTask: Runnable? = null

    /** ★ 3.20.26：云端判据的轮询协程（判据=云端时才存在；蓝牙判据下恒 null）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var cloudJob: Job? = null

    @Volatile private var armedAt = 0L
    @Volatile private var deadline = 0L
    @Volatile private var why = ""
    @Volatile private var frames = 0

    /* ★★★ 3.21.53（用户 2026-11-07）：「**熄火下车又上一次电**」的根治点。
     *
     * ## 现场链条
     *   车内熄火 → 人下车 → **左前门此时一直是开着的（LF=2）** → 手机随人从车内到车外、
     *   RSSI 上升 → App 判定「走近」→ 自动解锁 → [arm] 布防 → 基线帧读到 LF=2
     *   → 命中下面 R3 那条「布防时门已开 ⇒ 立刻开火」的兜底 → **补发 0x02 把车点着了**。
     *
     * ## 为什么 [lastLf] 要**常驻**
     *   原来 `arm()` 里把它重置成 -1，于是"门已经开了多久"这个信息每次布防都被抹掉，
     *   只剩"门当前是开的"这一个事实 —— 分不清「用户刚拉开」和「本来就开着」。
     *   现在它跨布防周期连续跟踪，配合 [lastDoorAt] 就能算出这个时长。
     */
    @Volatile private var lastLf = -1
    @Volatile private var lastDoorAt = 0L
    /** 是否已经记录过至少一次有效门值。false = 服务刚起来，[lastDoorAt] 不可信。 */
    @Volatile private var doorKnown = false

    @Volatile private var lastStalled: Boolean? = null
    @Volatile private var lastFrameAt = 0L
    @Volatile private var loggedPowered = false
    @Volatile private var fired = false

    /** ★ 3.20.26：本次布防用的是云端判据？（onCondition 据此拒绝 0x3D 帧，两套判据不许同时开火） */
    @Volatile private var cloudMode = false

    /** 布防中？（供界面/诊断查询） */
    fun isArmed(): Boolean = armedAt > 0L && !fired && System.currentTimeMillis() < deadline

    /**
     * 布防。可重复调用 —— 每次都重新计时（走近解锁本来就可能连着来几次判定）。
     *
     * @param why 触发来源，只用于日志（「自动解锁」/「手动解锁」）。
     */
    fun arm(ctx: Context, why: String) {
        val app = ctx.applicationContext
        if (!BleRuntime.doorStart(app)) return

        /* ★★★ 3.21.82（用户 2026-11-09 定案）：
           「如果是媒体蓝牙断开拉起的采集，**10 秒内的解锁和启动不生效**就好了呀」。

           为什么布防也要单独拦一道：自动解锁那边已经拦了，但**手动解锁**同样会走到这里。
           媒体蓝牙刚断 = 人正在下车，此时开窗等到的「左前门 关→开」一定是**下车开门**，
           不可能是"上车拉门"。现场（PLATE_0014 15:28）：锁车联动跑完 5 秒后信号从
           -75 跳到 -63（跨步 12dB）被误判走近 → 自动解锁 → 布防 → 两秒后拉门就把车点着了。

           窗长与自动解锁同一常量，语义一致。 */
        if (MediaBtProbe.linkLostWithin(BleScanService.MEDIA_LOST_MUTE_MS)) {
            val ago = MediaBtProbe.linkLostAgoMs()
            AppLog.add(
                "拉门上电：媒体蓝牙 ${if (ago >= 0L) "${ago}ms" else "刚刚"} 前刚断开" +
                    "（人正在下车）→ 不布防（${BleScanService.MEDIA_LOST_MUTE_MS / 1000}s 静默窗，$why）"
            )
            return
        }

        val now = System.currentTimeMillis()

        cancelDeadline()
        armedAt = now
        deadline = now + BleRuntime.DOOR_START_WINDOW_MS
        this.why = why
        frames = 0
        // ★★★ 3.21.53：**不再重置 lastLf**。
        //   门状态必须跨布防周期连续，否则"门开了多久"永远算不出来 —— 这正是
        //   「熄火下车又上一次电」的根源（旧代码每轮布防都把它抹成 -1，等于永远"刚开"）。
        lastStalled = null
        lastFrameAt = 0L
        loggedPowered = false
        fired = false

        val cmd = BleRuntime.doorStartCmd(app)

        // ★★★ 3.20.26（用户 2026-10-26）：判据来源二选一 —— **云端 / 蓝牙**。
        //   云端 = 不依赖 0x3D 帧，改拉云端 leftFrontDoor；蓝牙 = 3.20.22 原逻辑，一字未动。
        cloudMode = BleRuntime.doorStartSource(app) == BleRuntime.DOOR_START_SOURCE_CLOUD
        if (cloudMode) {
            armCloud(app, why, cmd)
            return
        }

        val live = try { BleDirectSession.isLive() } catch (_: Throwable) { false }

        // ★ R2（用户原话「只要确保蓝牙连接状态」）：布防的这一刻就把链路状态打出来。
        //   不 LIVE 就幂等拉一次会话（ensureStarted 在 enabled 时是空转，安全），
        //   剩下交给它自己的重连定时器 —— 3.20.14 的教训：不许在这里主动抢连接。
        if (!live) {
            try { BleDirectSession.ensureStarted(app) } catch (_: Throwable) {}
        }

        // ★ R4 诊断：布防首帧的原始字段，出问题能一眼看出是「门值不认识」还是「根本没连上」
        val st0 = try { BleDirectSession.lastCarCondition } catch (_: Throwable) { null }
        val at0 = try { BleDirectSession.lastCarConditionAt } catch (_: Throwable) { 0L }
        val fresh = st0 != null && at0 > 0L && (now - at0) <= BASELINE_FRESH_MS
        val lf0 = if (fresh) (st0!!.doorLeftFront.toInt() and 0xFF) else -1
        val stalled0 = if (fresh) runCatching {
            com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.isCarStalled(st0!!)
        }.getOrNull() else null

        AppLog.add(
            "拉门上电：布防（$why）｜窗 ${BleRuntime.DOOR_START_WINDOW_MS / 1000}s｜" +
                "指令=${BleRuntime.doorStartCmdCn(cmd)}｜蓝牙=${statusText()}｜" +
                "基线 LF=${lfTxt(lf0)} 熄火=${stalledTxt(stalled0)}" +
                if (fresh) "" else "（无新鲜车况帧，等推送）"
        )

        // ★ R3（布防竞态）：布防瞬间门**已经**是开的，且那时车是熄火的
        //   ⇒ 用户拉门发生在布防之前（蓝牙解锁 → 布防之间只有几十毫秒，但云端解锁可以差几秒）。
        //
        // ★★★ 3.21.53：**这条兜底必须带时长约束** —— 只认「5 秒内刚开的门」。
        //   否则「车内熄火 → 下车（门本来开着）→ 手机出车厢 RSSI 上升 → 判走近 → 自动解锁 → 布防」
        //   这条链会把一辆已经停好的车重新点着。用户 2026-11-07 报的就是这个。
        if (fresh && lf0 == DOOR_OPEN) {
            lastStalled = stalled0
            val openedAgo = if (doorKnown && lastDoorAt > 0L) now - lastDoorAt else -1L
            if (stalled0 == false) {
                loggedPowered = true
                AppLog.add("拉门上电：布防时门已开，但车况显示已上电（熄火=false）→ 不补发")
            } else if (openedAgo >= 0L && openedAgo > DOOR_EDGE_GRACE_MS) {
                // 门已经开了很久 ⇒ 不是"刚拉开"，是"本来就开着"（熄火下车 / 人还在车里）
                AppLog.add(
                    "拉门上电：布防时门已开 ${openedAgo / 1000}s（>${DOOR_EDGE_GRACE_MS / 1000}s，判为「本来就开着」不是刚拉的）" +
                        " → 不补发，等下一次「关→开」沿"
                )
            } else {
                AppLog.add(
                    "拉门上电：布防时门刚开（" +
                        (if (openedAgo < 0L) "无历史·按基线判" else "${openedAgo}ms") +
                        "）且未上电 → 按「$why」命中"
                )
                fire(app)
                return
            }
        }

        // 布防到期：打一条**可诊断**的收尾日志（有没有收到帧、最后一帧长什么样）
        val t = Runnable {
            if (armedAt > 0L && !fired) {
                val n = frames
                val tail = if (n == 0) "期间一个车况帧都没收到 → 车机没推 0x3D（蓝牙=${statusText()}）"
                else "期间收到 $n 个车况帧，最后一帧 LF=${lfTxt(lastLf)} 熄火=${stalledTxt(lastStalled)}"
                AppLog.add("拉门上电：布防窗 ${BleRuntime.DOOR_START_WINDOW_MS / 1000}s 到期未触发（$tail）")
                armedAt = 0L
                deadline = 0L
            }
        }
        deadlineTask = t
        handler.postDelayed(t, BleRuntime.DOOR_START_WINDOW_MS)
    }

    /**
     * ★★★ 3.20.26（用户 2026-10-26）：**云端判据**的布防。
     *
     * 用户原话：「如果选云端，就让用户自定义解锁后延迟多少秒开始调取云端车况，默认3秒，
     *           之后间隔一秒一次，直到车辆开主驾驶门，最多调用5次。」
     * ★★★ 3.20.31 修订（用户 2026-10-27）：「云端开门上电窗口期 60 秒，延迟 3 秒固定，
     *   不再显示延时自定义输入」⇒ **窗口固定 60 秒、每秒一次拉满整窗**。
     * ★ 3.20.36（用户 2026-10-27 14:26）：「把开门上电延时 3 秒取消，因为 60 秒的窗口期
     *   3 秒的延时已经不重要了」⇒ **延迟 0，解锁即开始，整窗 60 次**。
     *   「最多调用 5 次」作废 —— 那是把 5 次当成了窗口（读完 8 秒就放弃），
     *   实测（PLATE_0002 / PLATE_0005）人还没走到车门窗就关了。
     *
     * 流程：解锁 → 立即拉云端车况 [BleRuntime.doorStartCloudMaxPolls] 次、每次间隔
     *   [BleRuntime.DOOR_START_CLOUD_INTERVAL_MS] → 读到 `leftFrontDoor == 1` 立即 [fire]。
     *
     * ## 为什么这里**完全不碰** 0x3D
     *   选云端的前提就是「这台车机不推 0x3D」（PLATE_0005 / PLATE_0012 / PLATE_0001 实测一帧都没有，
     *   op=0x01 查询 30+ 次连 0x2b 都不回）。两套判据同时开火只会重复点火，
     *   所以 [onCondition] 在云端模式下直接 return。
     *
     * ## ★★★ 通道：**扫码线**（`WatchCloud`），不是账户线
     *   3.20.26 第一版错走了 `BydLocal`（账户域，要求填比亚迪账号密码），
     *   现场 `diag-20261026-235333` 六次全是 `云端判据异常：还没填比亚迪账号 / 密码`，
     *   而同一分钟 `[WatchCloud] 车况 OK：106 字段` 说明扫码线是通的 ⇒ 通道选错，已改。
     *   与 3.16.32「临时下车判熄火只走扫码线」同一口径：本 App 不要账号密码。
     *
     * ## 失败必须说清是"哪种失败"
     *   N 次读完没命中，意味着**三种可能**：车主没拉门 / 云端还没刷新 / 字段没上报。
     *   日志如实写"没读到"，不写"没开门" —— 不能拿推断冒充事实。
     */
    private fun armCloud(app: Context, why: String, cmd: String) {
        val delayMs = BleRuntime.doorStartCloudDelayMs()
        // ★★★ 3.20.31（用户 2026-10-27）：窗 = **固定 60 秒**（与蓝牙判据同一口径）。
        //   旧版是「延迟 + 5×间隔 + 2s = 9s」，读完 5 次就 armedAt=0 彻底放弃 ——
        //   PLATE_0002 10:44:17 解锁、10:44:25 放弃，那时人离车还有 20dB（几米），
        //   9 秒后的整个 60 秒里再也没有第二次机会。
        val windowMs = BleRuntime.doorStartCloudWindowMs()
        val maxPolls = BleRuntime.doorStartCloudMaxPolls()
        deadline = armedAt + windowMs
        // ★ 3.20.36（用户 2026-10-27 14:26）：「把开门上电延时 3 秒取消，因为 60 秒的窗口期
        //   3 秒的延时已经不重要了」⇒ 延迟常量已改 0，这里日志按实际情况写「立即」而不是「0ms」。
        val startTxt = if (delayMs > 0L) "解锁后 ${delayMs}ms 开始查" else "解锁后立即开始查"
        AppLog.add(
            "拉门上电：布防（云端判据·扫码线，$why）｜窗 ${windowMs / 1000}s｜" +
                startTxt + "云端车况，每 " +
                "${BleRuntime.DOOR_START_CLOUD_INTERVAL_MS}ms 查一次、每次换新串号" +
                "（约 2s 一次真采样）×$maxPolls｜指令=" +
                BleRuntime.doorStartCmdCn(cmd)
        )

        val at = armedAt
        cloudJob?.cancel()
        cloudJob = scope.launch {
            try {
                if (delayMs > 0L) delay(delayMs)
                // 延迟期间可能被重新布防 / 撤防 / 已触发 —— 这一轮就作废
                if (armedAt != at || fired) return@launch

                val res = try {
                    com.qinl.car.pub.cloud.WatchCloud.attach(app)
                    com.qinl.car.pub.cloud.WatchCloud.awaitDriverDoorOpen(
                        maxPolls,
                        BleRuntime.DOOR_START_CLOUD_INTERVAL_MS
                    )
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    /* ★★★ 3.20.38（用户 2026-10-27）：**正常撤销不是故障，不许写进日志**。
                       病灶：重新布防 / 撤防 / 已触发时本协程被 cancel()，内部的 delay()
                       抛 CancellationException，被下面那个 `catch (Throwable)` 接住，
                       打成「拉门上电：云端判据取不到车况 → StandaloneCoroutine was cancelled」。
                       实测 diag-20261027-191114 18:27:38、diag-20261027-192238 19:20:55
                       都出现这条 —— 那两次都是用户自己切判据 / 自动锁车撤防，跟"取不到车况"无关，
                       留着只会把下一次排查带偏。
                       ⚠ 必须 rethrow：吞掉会让协程的取消语义失效（job 不真正结束）。 */
                    throw ce
                } catch (t: Throwable) {
                    // ★ 如实区分"通道不可用"和"没读到门开"：前者要用户去扫码授权，后者只是这次没触发
                    val why2 = t.message ?: t.javaClass.simpleName
                    AppLog.add(
                        "拉门上电：云端判据取不到车况 → $why2" +
                            if (why2.contains("扫码")) "（到「账户 / 钥匙授权」扫一次即可）" else ""
                    )
                    BydLocal.DoorProbeResult(false, null, 0)
                }
                if (armedAt != at || fired) return@launch

                if (res.open) {
                    // ★ 安全闸（3.20.22 同一条，不能因为换了判据就丢）：云端同一条报文说
                    //   powerGear==3（已上电）就不补发；未上报(null) 才按用户原意「读到门开就发」。
                    if (res.powered == true) {
                        AppLog.add(
                            "拉门上电：云端第 ${res.polls} 次读到主驾驶门开，但同一份车况显示**已上电**" +
                                "（powerGear=3）→ 不补发"
                        )
                    } else {
                        AppLog.add(
                            "拉门上电：云端第 ${res.polls} 次读到主驾驶门开（上电=" +
                                (if (res.powered == false) "false" else "未上报") +
                                "，布防来源=$why）→ 发送"
                        )
                        fire(app)
                        return@launch
                    }
                } else {
                    AppLog.add(
                        "拉门上电：云端窗 ${windowMs / 1000}s 内 ${res.polls} 次都没读到主驾驶门开 → 放弃" +
                            "（可能是没拉门 / 云端未刷新 / 字段未上报，不是「确认没开门」）" +
                            "；看上一行「采信/陈旧」次数：陈旧多 = 云端一直在给旧数据"
                    )
                }
                armedAt = 0L
                deadline = 0L
            } finally {
                cloudJob = null
            }
        }
    }

    /** 撤防（用户关开关、锁车、已触发时调用）。 */
    fun disarm(reason: String = "") {
        if (armedAt == 0L) return
        cancelDeadline()
        cloudJob?.cancel()
        cloudJob = null
        if (reason.isNotEmpty()) AppLog.add("拉门上电：撤防（$reason）")
        armedAt = 0L
        deadline = 0L
        fired = false
    }

    /**
     * 每一帧 0x3D 车况进来都调这里（由 [BleDirectSession.onCarCondition] 转发）。
     * 未布防时**零开销**直接返回。
     */
    fun onCondition(ctx: Context?, st: CarConditionStatus, now: Long) {
        /* ★★★ 3.21.53：**门状态常驻跟踪，放在"是否布防"之前**。
         *
         * 不布防时也要记 —— 否则「熄火下车」那条链上，布防发生在门已经开了之后，
         * 我们手里没有任何历史，只能看到"门是开的"，分不清「刚拉开」和「本来就开着」。
         * 0x3D 帧由车机主动推，频率很低，这段开销可以忽略。
         */
        val prevLf = lastLf
        val lfRaw = st.doorLeftFront.toInt() and 0xFF
        if (lfRaw == DOOR_CLOSED || lfRaw == DOOR_OPEN) {
            if (lastLf != lfRaw) {
                lastLf = lfRaw
                lastDoorAt = now
            }
            doorKnown = true
        }

        if (armedAt == 0L || fired) return
        // ★ 3.20.26：本次布防是云端判据 → 0x3D 帧一律不参与（两套判据绝不同时开火）
        if (cloudMode) return
        if (now > deadline) {
            armedAt = 0L
            return
        }
        val app = ctx?.applicationContext ?: return

        val lf = lfRaw
        val stalled = runCatching { com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.isCarStalled(st) }.getOrNull()

        frames++
        lastFrameAt = now
        lastStalled = stalled

        // 门值不是 1/2（车型不同 / 未上报）→ 不认，只留诊断（首帧打一次，别刷屏）
        if (lf != DOOR_CLOSED && lf != DOOR_OPEN) {
            if (frames == 1) {
                AppLog.add("拉门上电：车况门值不认识 LF=$lf（只认 1=关/2=开）→ 本帧跳过")
            }
            return
        }

        val prev = prevLf

        // ★ 主判据：左前门 关(1) → 开(2) 的**沿**。
        //   布防后第一帧就是 2 也算（用户拉门比布防快；基线不可信时的兜底）。
        val edge = lf == DOOR_OPEN && (prev == DOOR_CLOSED || prev == -1)
        if (!edge) return

        // ★ 唯一安全闸：车况明确「已上电/已启动」就不再点火（只否决，不追加条件）
        if (stalled == false) {
            if (!loggedPowered) {
                loggedPowered = true
                AppLog.add("拉门上电：检测到拉门（LF $prev→$lf），但车已上电（熄火=false）→ 不发")
            }
            return
        }

        AppLog.add(
            "拉门上电：拉门命中（LF ${if (prev == -1) "首帧" else prev}→$lf，" +
                "熄火=${stalledTxt(stalled)}，蓝牙=${statusText()}，布防来源=$why）"
        )
        fire(app)
    }

    // ──────────────────────────────────────────────────────────────────

    private fun fire(app: Context) {
        if (fired) return
        fired = true

        val cmd = BleRuntime.doorStartCmd(app)
        val name = BleRuntime.doorStartCmdCn(cmd)
        val isPower = (cmd == BleRuntime.DOOR_START_CMD_POWER)

        // ★★★ 3.20.32（用户 2026-10-27）：
        //   「拉车门上电 选云端拉取车况和发送指令必须走云端 因为老车型它是不支持蓝牙启动的。」
        //   「选蓝牙就走蓝牙不走云端 选云端就走云端不走蓝牙」
        //   ⇒ 判据来源与发指令通道**用同一个选择**（[cloudMode]，arm() 里按 DOOR_START_SOURCE 定）：
        //     · 云端：车况从云端拉，上电/开空调也**只走云端**，一个蓝牙帧都不发
        //       （老车型车机不认 0x02，试一次白等 8 秒还会把 LIVE 链路掐掉重连）；
        //     · 蓝牙：车况看 0x3D，上电/开空调**只走蓝牙**（noCloudFallback），不通如实记失败。
        val cloudSrc = cloudMode
        val code = when {
            cloudSrc -> if (isPower) "云端上电（只走云端：不试蓝牙）" else "云端开空调（只走云端：不试蓝牙）"
            isPower -> "0x02 上电（只走蓝牙：不转云端）"
            else -> "0x03 开空调（只走蓝牙：不转云端）"
        }

        cancelDeadline()
        armedAt = 0L
        deadline = 0L

        AppLog.add("拉门上电：→ 发送$name（$code）｜音效/台账/通知由执行器统一出")

        // ★★★ 3.20.35（用户 2026-10-27，第三次强调）：
        //   「**这个功能和主页按钮功能区分开。改这个功能不能影响主页按钮功能。这个里面他选
        //     蓝牙就只能走蓝牙，不允许转云端。选云端就只能走云端，不能走蓝牙。**」
        //   ⇒ 判据来源 = 发指令通道，**双向锁死**，任何兜底都不许越过：
        //     · 云端：`forceCloud = true` ⇒ 执行器连 0x02/0x03 都不试，只发云端；
        //     · 蓝牙：`noCloudFallback = true` ⇒ 只试蓝牙，失败就如实记失败，**绝不转云端**
        //       （上电和开空调都算；连"本车不支持蓝牙启动"的自学结论也不放行 —— 那是首页的事）。
        //   ⚠ 首页按钮 / 锁屏卡 / 通知 / 语音 不传这两个参数 ⇒ 仍走 3.20.32 的
        //     「蓝牙优先、失败转云端」，本功能改动对它们零影响。
        try {
            CarActionRunner.run(
                app,
                if (isPower) BleRuntime.DOOR_START_CMD_START else cmd,
                "拉门触发",
                noCloudFallback = !cloudSrc,
                forceCloud = cloudSrc
            )
        } catch (t: Throwable) {
            AppLog.add("拉门上电：⚠ 执行器异常：${t.message}")
        }
    }

    private fun cancelDeadline() {
        deadlineTask?.let { try { handler.removeCallbacks(it) } catch (_: Throwable) {} }
        deadlineTask = null
    }

    private fun statusText(): String =
        try { BleDirectSession.statusText() } catch (_: Throwable) { "未知" }

    private fun lfTxt(v: Int): String = when (v) {
        DOOR_CLOSED -> "1(关)"
        DOOR_OPEN -> "2(开)"
        -1 -> "--"
        else -> v.toString()
    }

    private fun stalledTxt(v: Boolean?): String = when (v) {
        true -> "true"
        false -> "false"
        null -> "--"
    }
}
