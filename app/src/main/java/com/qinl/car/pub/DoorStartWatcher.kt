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
 *   ⚠ 底层事实：native 码表电源类只有 0x02 一个码，所以当初那个「启动」和现在的「上电」
 *     车上效果相同，差别只在链路（详见 [BleRuntime.DOOR_START_CMD_POWER] 的注释）。
 *
 * ## 用户原话（本文件的需求来源，不加任何额外条件）
 *   「自动上电 指令0x02 或者 开空调指令 做成2选1。**只要确保蓝牙连接状态**，
 *     用户拉车门，**获取到这个拉车门这个状态就可以**。然后用户选择指令 0x02，
 *     或者开空调，这里去发送启动。」
 *
 * ## 它做什么（三句话）
 *   1. **本 App 发起的解锁**（首页/云端/走近自动解锁）之后**布防** [BleRuntime.DOOR_START_WINDOW_MS]；
 *      ★ 3.26.117 曾误删「走近自动解锁」的布防，3.26.119 已恢复 ——
 *        靠近解锁是主线功能，解锁后拉主驾门上电必须保留；门沿仍只认主驾门。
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
 *   1 = 关 / 2 = 开。证据链：车况摘要打 `门[LF=…]`；
 *   四门全关实测 `门[LF=1 RF=1 LR=1 RR=1 尾=1 盖=1]`；同族车窗 `doorWindowPercent*` 同编码。
 *
 * ## 一次布防只发一次
 *   命中即撤防。要再触发必须等下一次解锁重新布防 —— 否则用户上车后开个门、关个门，
 *   就会变成反复点火。
 */
object DoorStartWatcher {

    /**
     * ★ 3.26.163：**下车冷却期**——熄火沿后这段时间内不布防（见 [arm] 内注释）。
     * ★ 3.26.164（用户 2026-12-08「15分钟改成3分钟就行」）：15 分钟 → **3 分钟**。
     * 3 分钟：只覆盖「下车即走 / 接送上下客」的最短下车时长——误上电链（行车落锁
     * 开门解联翻转 0x32 → 被当外部解锁 → 拉门命中）就发生在熄火后头几秒到几十秒；
     * 停 3 分钟以上回来，「熄火沿」早已超出冷却窗，正常布防上电不受影响。
     */
    private const val PARK_COOLDOWN_MS: Long = 3 * 60_000L

    private const val DOOR_CLOSED = 1
    private const val DOOR_OPEN = 2

    /** 基线车况帧最多允许多旧（毫秒）。比这更旧的帧不拿来做「布防瞬间门是开是关」的判断。 */
    private const val BASELINE_FRESH_MS = 15_000L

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

    /* ★★★ 3.24.03（用户 2026-11-17）：「拉门上电 现在是所有门开，任意一个门开都会上电，
     *   这样不对，应该是主驾驶门开才上电；如果已经是上电状态就不上电」。
     *
     * 原来只跟踪左前门 —— 主判据虽然写着「只认左前门」，但**其它门在干什么我们一无所知**，
     * 于是两种误触发没法定位、也没法拦：
     *   ① 布防后第一帧（prev = -1）兜底：只要那一帧 LF 是 2 就当「刚拉开」，
     *      不管这扇门是刚开的还是开了一分钟；
     *   ② 车机把多门聚合上报时，开任意门 LF 都变 2 —— 光看 LF 一个字段分不出来。
     * 现在四门全部逐帧跟踪，命中时把「同一帧还有哪些门在动」写进日志：
     *   只有**左前门单独出现 关→开 沿**才触发；其它门有沿、左前门没有 ⇒ 明确拒绝并留证。
     */
    /** 四门上一帧值：0=左前 1=右前 2=左后 3=右后；-1 = 还没读到过。 */
    @Volatile private var lastDoors = intArrayOf(-1, -1, -1, -1)

    /** 三个非主驾门里，有没有哪一扇在这一帧出现 关→开（用于日志与拒绝判据）。 */
    private fun otherDoorEdge(opened: BooleanArray): String {
        val names = arrayOf("右前门", "左后门", "右后门")
        val hit = (1..3).filter { opened[it] }
        return hit.joinToString("、") { names[it - 1] }
    }

    @Volatile private var lastStalled: Boolean? = null
    @Volatile private var lastFrameAt = 0L
    @Volatile private var loggedPowered = false
    @Volatile private var fired = false

    /** ★ 3.20.26：本次布防用的是云端判据？（onCondition 据此拒绝 0x3D 帧，两套判据不许同时开火） */
    @Volatile private var cloudMode = false

    /** ★ 3.24.80：老钥匙强制云端的一次性说明（60 秒限频，避免每次布防都刷）。 */
    @Volatile private var lastForceCloudLogAt = 0L

    /** ★ 3.24.13：上一次「解锁即上电」的发送时刻（5 秒防重，避免走近判据连发几遍 0x02）。 */
    @Volatile private var lastUnlockFireAt = 0L

    /* ★ 3.26.182：原 lastSelfUnlockAt / SELF_UNLOCK_GRACE_MS（外部解锁的「自己人」豁免）
       随外部解锁布防入口一并删除 —— 外部解锁现在一律不布防，不再需要豁免判断。 */

    /**
     * ★★★ 3.24.75（用户 2026-11-21）：「**他俩不能同时发，不然车机只能认一个**」。
     *
     * ## 为什么必须留这个间隔
     * 控车帧是 `WRITE_TYPE_NO_RESPONSE`（没有链路层确认），背靠背写帧时后一帧
     * 很容易被车机丢掉 —— 这条在 [com.qinl.car.pub.bluetooth.BleDirectSession] 的
     * `SEND_GAP_MS`（260ms）注释里已经写过一次。
     * 260ms 是「同一批帧之间」的最小间隔，够让蓝牙栈把上一帧吐出去，
     * **不等于车机已经把「解锁」这件事处理完**：解锁后车机要更新门锁状态、回一帧 0x3D，
     * 有些车型还要等钥匙在车内 / 刹车信号才允许上电。
     *
     * 解锁帧写出 → 立刻发 0x02，等于把「解锁」和「上电」压在同一个处理窗口里。
     * 车机只会认一件（现场表现就是「解了锁但没上电」）。
     *
     * ## 取 1.5 秒的理由
     * · 人从解锁到拉开车门，实测都在 5 秒以上（`DOOR_START_WINDOW_MS` 之所以定 30 秒）；
     * · 1.5 秒对体验几乎无感，但足够让车机走完「解锁 → 门锁状态更新 → 允许上电」；
     * · 比它更长（3 秒+）会让「拉门」和「上电」两个动作在时间上撞到一起，反而更乱。
     */
    private const val UNLOCK_START_DELAY_MS = 1_500L

    /** 等 [UNLOCK_START_DELAY_MS] 的那一发（可被撤防 / 新的解锁 / 锁车取消）。 */
    @Volatile private var pendingUnlockStart: Runnable? = null

    /* ★★★ 3.24.28（用户 2026-11-18 截图 1794968598441）：**上电不能硬撞上一条控车指令**。
     *
     * ## 现场
     *   `09:40:34 开空调｜解锁上电触发｜蓝牙直连·失败`
     *   → `蓝牙长连接写帧失败：上一条控车指令还在写帧，稍后再发`
     *   （这句文案来自 `BleDirectSession.sendCommandNoWait` 的 `cmdBusy.compareAndSet` 失败分支）
     *
     * ## 为什么会撞
     *   **解锁 / 上电 / 联动链三条路共用同一个 `cmdBusy` 闸门**（同一条车机连接只能串行写），
     *   而 [onUnlockSent] 就挂在解锁协程「帧确已写出」的下一行，
     *   紧接着 `fire()` → `CarActionRunner.run` → `scope.launch` 里还有车况门控等异步步骤，
     *   真正落帧时链路上可能正有别的写帧在跑（上一次判定的补发观察窗 / 联动链 / 刚结束的解锁收尾）。
     *   ⇒ 上电这一个帧被拒，用户看到的就是「解锁了但没上电」。
     *   ⚠ 这里不臆断"必然是解锁帧自己占着"：`sendCommandNoWait` 返回时 busy 已释放，
     *     撞的是**并发窗口**，不是固定时序。是谁占的不重要 —— 正确做法都是等它写完再发。
     *
     * ## 修法
     *   发之前先问 [BleDirectSession.isCtrlBusy]，忙就隔 [CTRL_BUSY_POLL_MS] 再问，
     *   最多等 [CTRL_BUSY_MAX_TRIES] 次（约 6 秒）。等到空了才发 —— 不乱插帧、也不丢掉这次上电。
     *   云端源（cloudMode）不占蓝牙写通道，不用等。
     */
    private const val CTRL_BUSY_POLL_MS = 250L
    private const val CTRL_BUSY_MAX_TRIES = 24

    /** 待发的上电任务（等链路空闲中）。撤防时要能摘掉。 */
    @Volatile private var pendingSend: Runnable? = null

    /** 布防中？（供界面/诊断查询） */
    fun isArmed(): Boolean = armedAt > 0L && !fired && System.currentTimeMillis() < deadline

    /**
     * ★★★ 3.24.14（用户 2026-11-17）：**解锁上电** —— 严格等于
     *   「**我们 App 的解锁指令确实写出去了**之后，立刻发一次上电」。
     *
     * ## 为什么不能放在 [arm] 里
     *   自动解锁的调用顺序是 `arm()` → 协程里才写解锁帧。原来在 arm 里 fire，
     *   等于**上电帧排在解锁帧前面**，而且解锁帧没写出去时也照样上电 —— 两头都不对。
     *   现在只由三个「解锁已确认发出」的点调用：
     *     · 自动解锁蓝牙帧写出后（[com.qinl.car.pub.BleScanService]）
     *     · 手动解锁蓝牙帧写出后 / 云端受理成功后（[com.qinl.car.pub.wui.WebBridge]）
     *
     * ## 为什么不会把「车主自己解锁」算进来
     *   实体钥匙 / 门把手解锁**不经过本 App 的任何发送路径**，这三个调用点一个都不会命中。
     *   只有本 App 发的 unlock（走近自动 / 界面手动 / 语音）才会走到这里。
     *
     * @param why 触发来源，只用于日志（「自动解锁」/「手动解锁」）。
     */
    fun onUnlockSent(ctx: Context, why: String) {
        val app = ctx.applicationContext
        if (!BleRuntime.unlockStart(app)) return
        val now = System.currentTimeMillis()
        // 走近判据会连着命中好几次（同一次靠近重复判定），防抖 5 秒，避免 0x02 连发。
        if (now - lastUnlockFireAt < 5_000L) {
            AppLog.add("解锁上电：${(now - lastUnlockFireAt) / 1000}s 内已发过 → 本次跳过（$why）")
            return
        }
        lastUnlockFireAt = now
        // ★ 3.24.36：纯云端指令总开关开启 ⇒ 强制云端判据（不碰蓝牙）
        cloudMode = BleRuntime.doorStartSource(app) == BleRuntime.DOOR_START_SOURCE_CLOUD ||
            BleRuntime.pureCloudAll(app)
        fired = false

        /* ★★★ 3.24.75：**不许和上电帧背靠背**（见 [UNLOCK_START_DELAY_MS] 注释）。
           同一时刻只留一发待发任务：新的解锁顶掉旧的，撤防/锁车把它摘掉。 */
        pendingUnlockStart?.let { try { handler.removeCallbacks(it) } catch (_: Throwable) {} }
        pendingUnlockStart = null

        val self = object : Runnable {
            override fun run() {
                if (pendingUnlockStart !== this) return      // 被撤防 / 被新的解锁顶掉
                pendingUnlockStart = null
                if (fired) {
                    AppLog.add("解锁上电：等间隔期间已由「拉门上电」发出 → 本次跳过（$why）")
                    return
                }
                AppLog.add("解锁上电：已等 ${UNLOCK_START_DELAY_MS}ms 让车机处理完解锁 → 发上电（$why）")
                fire(app, "解锁上电")
            }
        }
        pendingUnlockStart = self
        AppLog.add(
            "解锁上电：解锁指令已发出 → ${UNLOCK_START_DELAY_MS}ms 后上电" +
                "（不跟解锁帧背靠背，否则车机只认一个；$why）"
        )
        handler.postDelayed(self, UNLOCK_START_DELAY_MS)
    }

    /**
     * 布防。可重复调用 —— 每次都重新计时（手动解锁可能连点）。
     * ★ 3.26.119：调用方 = App 手动解锁（WebBridge 两处）+ 走近自动解锁（BleScanService 两处）。
     *   3.26.117 曾只留手动解锁，导致「靠近解锁后拉门不上电」的功能退化，已恢复。
     *
     * @param why 触发来源，只用于日志（「手动解锁」/「自动解锁」/「手动解锁（云端）」等）。
     *   ★ 3.26.182：原 fromExternal 参数（3.26.155 外部解锁·门已开 immediate-fire）随
     *   外部解锁布防入口一并删除 —— 布防来源只剩 App 自己的解锁，门已开一律走
     *   「布防时主驾门已开 → 放弃」闸，不再有「外部解锁=用户已拉门」的例外。
     */
    fun arm(ctx: Context, why: String) {
        val app = ctx.applicationContext
        /* ★★★ 3.24.14（用户 2026-11-17）：**arm 只管「拉门上电」**。
           「解锁上电」不走这里 —— 它是「我们的解锁指令发出去之后立刻上电」，
           必须由 [onUnlockSent] 在**解锁帧确实写出之后**调用，不能在这里抢先发，
           否则顺序会变成「先上电后解锁」，而且解锁失败也照样上电。 */
        if (!BleRuntime.doorStart(app)) return

        /* ★★★ 3.26.163（用户 2026-12-08「为什么下车拉门也会上电了？」）：**下车冷却期**。
           现场链路：车开了「行车自动落锁」→ 熄火停车后拉内把手开门 → 车辆开门解联
           （P/N 挡自动解锁）→ 0x32「已锁→已解锁」翻转 → 布防 → 此时主驾门已开 →
           直接上电。（3.26.182 起外部解锁已不再布防，冷却期继续兜 App 解锁路径：
           熄火沿后几分钟内 App 端偶发的解锁/布防也不许拉门上电。）
           拉门上电的场景定义是「车停了很久、人回来上车」—— 熄火后几分钟内出现的
           锁态翻转 / 门开沿只可能是「下车开门解联」。⇒ 熄火沿（电源 ON→OFF，
           [CarStateGate.engineOffSinceAt]）后冷却期内一律不布防，入口在这里
           一处收口（onCondition 门沿都以 armedAt=0 为前提）。
           ⚠ 冷启动首帧就是熄火不记沿（engineOff null→true 无翻转），所以
             「停车几小时后打开 App 回来上车」不受冷却期影响。 */
        run {
            val offSince = try { CarStateGate.engineOffSinceAt() } catch (_: Throwable) { 0L }
            val nowGate = System.currentTimeMillis()
            if (offSince > 0L && nowGate - offSince < PARK_COOLDOWN_MS) {
                AppLog.add(
                    "拉门上电：熄火后 $((nowGate - offSince) / 60_000L) 分钟（下车冷却期内）" +
                        "→ 本次「$why」不布防（防下车开门解联被当成拉门上电）"
                )
                cancelDeadline()
                cloudJob?.cancel()
                cloudJob = null
                armedAt = 0L
                deadline = 0L
                return
            }
        }

        /* ★ 3.26.70：原「媒体蓝牙刚断开 10 秒内不布防」闸随媒体链路删除。
           熄火下车的时序改由车况帧（电源 OFF / 门位）在动作链前置判断。 */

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
        //   ★ 3.24.36：纯云端指令总开关开启 ⇒ 强制云端判据（不碰蓝牙）。
        //   ★ 3.24.80：老钥匙同样强制云端（[BleRuntime.doorStartSource] 内归一）——
        //     老钥匙车机不认 0x02 上电帧，蓝牙判据读到了门位也上不了电。
        cloudMode = BleRuntime.doorStartSource(app) == BleRuntime.DOOR_START_SOURCE_CLOUD ||
            BleRuntime.pureCloudAll(app)
        if (cloudMode && BleRuntime.forceCloudForLegacy(app) &&
            BleRuntime.doorStartSourceStored(app) == BleRuntime.DOOR_START_SOURCE_BLE &&
            now - lastForceCloudLogAt > 60_000L
        ) {
            lastForceCloudLogAt = now
            AppLog.add(
                "拉门上电：本车是老钥匙（车机不认上电帧）→ 判据与上电强制走云端" +
                    "（存值还是「蓝牙车况」，界面显示云端是正确的，3.24.80）"
            )
        }
        if (cloudMode) {
            /* ★★★ 3.26.73（用户 2026-11-26「三种自动上电条件优先用蓝牙车况」）：
               **云端判据不再把蓝牙判据挡掉** —— 两条同时布防，谁先命中谁发（fire 里有 fired 闸）。
               BLE 实时帧（0x23 1~2Hz）天然比云端轮询快，所以实际就是「蓝牙优先、云端兜底」。
               只有蓝牙链路不在 / 车机不推帧时，云端那一路才有机会先到。 */
            AppLog.add(
                "拉门上电：判据=云端，同时布防蓝牙实时帧（0x23 门沿）—— 优先用蓝牙车况，云端兜底"
            )
            armCloud(app, why, cmd)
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
        /* ★★★ 3.26.51（用户「DK 现在拿不到 0x3D 了」）：0x3D 无新鲜基线时，
           用 0x23 实时帧的主驾门位补位（i4 bit0 → 1=关/2=开，与 0x3D 同编码）。
           没有校准的话 lastDoors[0] 可能停在 -1：门「关」的第一帧造不出沿
           （-1≠关）反而安全，但门「开」的第一帧会像"刚拉开"一样命中 ——
           那正是 3.24.14 删掉的误判源。校准后判定只剩真实的「关→开」沿。 */
        val lf0Raw = if (fresh) (st0!!.doorLeftFront.toInt() and 0xFF) else -1
        val lf0 = if (lf0Raw == DOOR_CLOSED || lf0Raw == DOOR_OPEN) lf0Raw
        else (try { com.qinl.car.pub.CarStateGate.driverDoorLive(5_000L) } catch (_: Throwable) { null }) ?: -1
        val lf0From23 = (lf0Raw != DOOR_CLOSED && lf0Raw != DOOR_OPEN && lf0 > 0)
        if (lf0From23) {
            AppLog.add("拉门上电：0x3D 无新鲜基线 → 用实时帧 0x23 主驾门=${lfTxt(lf0)} 校准")
        }
        val stalled0 = if (fresh) runCatching {
            com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.isCarStalled(st0!!)
        }.getOrNull() else null
        /* ★ 3.24.03：基线也把「其它三个门」和 powerGear 一起读出来 ——
           R3 兜底（布防时门已开）以前只看 LF，分不清「主驾门刚被拉开」还是「人下车后四门开着」。 */
        val gear0 = if (fresh) (st0!!.powerGear.toInt() and 0xFF) else -1
        val others0 = if (fresh) intArrayOf(
            st0!!.doorRightFront.toInt() and 0xFF,
            st0!!.doorLeftRear.toInt() and 0xFF,
            st0!!.doorRightRear.toInt() and 0xFF,
        ) else intArrayOf(-1, -1, -1)
        val others0Open = others0.count { it == DOOR_OPEN }

        AppLog.add(
            "拉门上电：布防（$why）｜窗 ${BleRuntime.DOOR_START_WINDOW_MS / 1000}s｜" +
                "指令=${BleRuntime.doorStartCmdCn(cmd)}｜蓝牙=${statusText()}｜" +
                "基线 LF=${lfTxt(lf0)} 熄火=${stalledTxt(stalled0)} powerGear=$gear0" +
                (if (fresh) " 其它门开=$others0Open" else "") +
                if (fresh) "" else "（无新鲜车况帧，等推送）"
        )

        /* ★★★ 3.24.14（用户 2026-11-17）：「**别把车主自己从车内拉门 或者解锁 误判了**」。
         *
         * 布防的唯一场景是「人在车外、车锁着、我发了解锁 → 等人拉门上车」。
         * 所以布防瞬间**主驾门必须是关着的**：
         *   · 门已经开着 ⇒ 人已经在车里（或门一直开着），接下来任何「开」都不是"上车拉门"，
         *     而是车主自己从车内开门下车 —— 这正是把停好的车重新点着的那条链。
         *
         * ⇒ 旧版 R3 那条「布防时门已开 → 5 秒内算刚拉开就补发」的兜底**整条删除**。
         *   它本身就是误判源：蓝牙解锁到布防之间只有几十毫秒，用户根本来不及把门拉开，
         *   能命中这条的只剩「门本来就开着」一种情况。
         *   从此判定只认**布防后本窗内的「关→开」沿**，不认任何"布防时已经开着"的单点。
         * ★ 3.26.182：原 3.26.155「外部解锁 + 门已开 → 立即上电」例外块随外部解锁
         *   布防入口一并删除 —— 现在唯一能到这里的来源都是 App 自己的解锁，
         *   门已开=「人已在车内/门本来就开着」，没有例外，一律放弃（防熄火后开门误上电）。
         */
        if (fresh && lf0 == DOOR_OPEN) {
            AppLog.add(
                "拉门上电：布防时主驾门已开（LF=2，其它门开=$others0Open，熄火=${stalledTxt(stalled0)}）" +
                    "→ 不是「从外拉门」，不布防（$why）"
            )
            armedAt = 0L
            deadline = 0L
            /* ★ 3.26.73：云端判据现在会先启动轮询，这里放弃布防时必须一并取消，
               否则它还会在后台拉 60 秒，甚至把「人已经在车里」当成拉门开火。 */
            cloudJob?.cancel()
            cloudJob = null
            return
        }

        /* ★ 3.24.14：布防时门是关着的 ⇒ 用这一帧把门历史校准成「关」。
           不校准的话 prevDoors[0] 可能还是服务启动时的 -1，下一帧读到 2 就分不清
           是"本窗内刚拉开"还是"布防前就开着" —— 那正是误判的来源。
           校准后，判定只剩一个入口：本窗内真实的「关→开」沿。 */
        if (fresh && lf0 == DOOR_CLOSED) {
            if (lastLf != lf0) { lastLf = lf0; lastDoorAt = now }
            doorKnown = true
            lastDoors = intArrayOf(lf0, others0[0], others0[1], others0[2])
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
     * ★★★ 3.26.182（用户定案）：**外部解锁一律不布防拉门上电**。
     *
     * 3.26.152 加这个入口是为了「NFC 解锁 → 拉门上电」，但它同时打开了另一条链：
     *   **人在车内熄火后按解锁 / 开门解联** → 0x32「已锁→已解锁」翻转 → 布防 →
     *   布防时主驾门已开 → immediate-fire 直接上电 —— 「熄火后开门又重新上电」的现场。
     * 其后的防线（下车冷却期 3min / 车内外判定 / 已上电闸）都是**判得出才拦**，
     * 车况判不出、熄火沿没记到、车内外空 ⇒ 全放行，拦不全。
     *
     * 现在从根上收口：**布防只认「App 自己发出解锁指令」**（手动解锁 / 走近自动解锁 /
     * 云端解锁三个来源，各自 arm + onUnlockSent）；0x32 观察到的非 App 解锁一律
     * 取消布防资格，不再进门沿判定，也不参与 immediate-fire。
     * 代价：NFC / 实体钥匙解锁后拉门不上电（3.26.152 的原始诉求退回），
     * 用户 2026-12-10 明确接受——防误上电优先。
     */
    fun onExternalUnlock(ctx: Context) {
        AppLog.add(
            "拉门上电：检测到外部解锁（NFC/钥匙/车机按键/开门解联）→ " +
                "3.26.182 起一律不布防（布防只认 App 自己发出的解锁，防车内熄火后开门误上电）"
        )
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
        /* ★★★ 3.26.172（用户 2026-12-08）：「云端优先走账户线路，登录账户了就用账户的云端，
           不用手表端的；没登录账户再降级用扫码线」。
           ⇒ 「该不该布防」不再按"扫码线是否失效"判，改由 CloudRoute 统一回答：
             账户可用 → 账户线；账户不可用但扫码可用 → 扫码线；两条都没有 → 才不布防。
           改前（3.26.142）只认扫码线：账户用户扫码会话一过期，拉门上电就被整条拒掉。 */
        val probeChannel = try {
            com.qinl.car.pub.cloud.CloudRoute.doorProbeChannel()
        } catch (_: Throwable) { "none" }
        if (probeChannel == "none") {
            AppLog.add(
                "拉门上电：本机既没登录账户、也没有可用的扫码授权 → 本次不布防云端判据" +
                    "（到「账户 / 钥匙授权」登录或扫一次即恢复）；本次只靠蓝牙车况帧"
            )
            return
        }
        if (probeChannel == "watch") {
            AppLog.add("拉门上电：没有可用的账户登录 → 云端判据降级走扫码线（手表端）")
        }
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
            "拉门上电：布防（云端判据·${if (probeChannel == "account") "账户线" else "扫码线"}，$why）｜窗 ${windowMs / 1000}s｜" +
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
                    // ★ 3.26.172：通道由 CloudRoute 选（账户优先，没账户才降级扫码线）
                    com.qinl.car.pub.cloud.WatchCloud.attach(app)
                    com.qinl.car.pub.cloud.CloudRoute.awaitDriverDoorOpen(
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
                    /* ★ 3.26.172：通道级异常（没凭据 / 端点不可用 / 网络）**不再当成"整窗没命中"**。
                       以前这里返回 false，下面就把 armedAt 清零 —— 蓝牙 0x23 门沿跟着一起死，
                       正是 12-08「拉门没反应」那条链。现在标 aborted：蓝牙那条继续撑到窗末。 */
                    val why2 = t.message ?: t.javaClass.simpleName
                    AppLog.add(
                        "拉门上电：云端判据通道不可用（${probeChannel} 线）→ $why2" +
                            (if (probeChannel == "watch" && why2.contains("扫码"))
                                "（到「账户 / 钥匙授权」扫一次即可）" else "") +
                            "｜蓝牙帧判据继续"
                    )
                    BydLocal.DoorProbeResult(false, null, 0, aborted = true)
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
                } else if (res.aborted) {
                    /* ★★★ 3.26.172：**通道死了 ≠ 整窗读完**。
                       诊断 拉门-20261208-174835：17:44:22 布防 → 17:44:23 扫码会话 9003 →
                       旧代码在这一秒就把整条布防撤了 → 17:44:26 门真的开了却没人看。
                       现在只停云端这一路，armedAt/deadline 原样保留，让 0x23 门沿撑满窗口。 */
                    val left = ((deadline - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                    AppLog.add(
                        "拉门上电：云端判据第 ${res.polls} 次因通道失效中止（不是「整窗读完没命中」）" +
                            "→ 不再拉云端；蓝牙帧判据继续，窗剩 ${left}s"
                    )
                    return@launch
                } else {
                    AppLog.add(
                        "拉门上电：云端窗 ${windowMs / 1000}s 读完 ${res.polls} 次都没读到主驾驶门开 → 放弃" +
                            "（可能是没拉门 / 云端未刷新 / 字段未上报，不是「确认没开门」）" +
                            "；看上一行「采信/陈旧」次数：陈旧多 = 云端一直在给旧数据"
                    )
                }
                armedAt = 0L
                deadline = 0L
            } finally {
                // ★ 审查报告12-4（3.26.207）：旧协程的 finally 不能清掉**新布防**的 job 引用
                //   —— 撤防→立即重新布防时，旧协程 finally 后到，把 cloudJob 里的新 job 抹成 null，
                //   之后再撤防 cancel 不到 → 轮询在撤防后继续跑。只清「自己还是现任」时。
                if (cloudJob === coroutineContext[Job]) cloudJob = null
            }
        }
    }

    /** 撤防（用户关开关、锁车、已触发时调用）。 */
    fun disarm(reason: String = "") {
        /* ★ 3.24.28：还在等链路空闲的上电任务也要摘掉，否则撤防了还会偷偷发。
           ⚠ 必须放在 `armedAt == 0L` 早退之前 —— fire() 已经把 armedAt 清零，
             排在后面就永远走不到，等于这道保险是空的。 */
        pendingSend?.let { try { handler.removeCallbacks(it) } catch (_: Throwable) {} }
        pendingSend = null
        /* ★ 3.24.75：还在等 1.5 秒的那一发也要摘掉 —— 否则撤防/锁车之后它还会把车打着。 */
        pendingUnlockStart?.let { try { handler.removeCallbacks(it) } catch (_: Throwable) {} }
        pendingUnlockStart = null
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
        val curDoors = intArrayOf(
            lfRaw,
            st.doorRightFront.toInt() and 0xFF,
            st.doorLeftRear.toInt() and 0xFF,
            st.doorRightRear.toInt() and 0xFF,
        )
        val prevDoors = lastDoors
        val opened = BooleanArray(4) { i ->
            prevDoors[i] == DOOR_CLOSED && curDoors[i] == DOOR_OPEN
        }
        lastDoors = curDoors

        if (lfRaw == DOOR_CLOSED || lfRaw == DOOR_OPEN) {
            if (lastLf != lfRaw) {
                lastLf = lfRaw
                lastDoorAt = now
            }
            doorKnown = true
        }

        if (armedAt == 0L || fired) return
        /* ★ 3.26.73：云端判据也接受蓝牙实时帧（先到先用，fired 闸保证只发一次）。 */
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

        /* ★★★ 3.24.03（用户 2026-11-17）：「**应该是主驾驶门开才上电**」。
         *
         * 主判据是「左前门 关(1) → 开(2) 的沿」，但命中前要先回答一个问题：
         * 这一帧里**别的门**是不是也在动？
         *
         *   · 只有左前门有沿            → 确定是拉主驾门，触发；
         *   · 左前门有沿 + 别的门也有沿  → 可能人同时开了两扇，也可能是车机把多门聚合上报，
         *                                按「主驾门确实开了」处理（触发，但把明细打进日志）；
         *   · 只有别的门有沿、左前门没动  → **明确不是拉主驾门 ⇒ 不发**。
         *
         * ★★★ 3.24.14（用户：「别把车主自己从车内拉门 或者解锁 误判了」）：
         *   **旧的首帧兜底（布防后第一帧读到 LF=2 就当刚拉开）整条删除。**
         *   它和 R3 同一个毛病：只看了"门现在是开的"这一个单点，分不清这一帧是刚开的
         *   还是布防前就开着 —— 而「车内熄火→下车→RSSI 抖一下→误判走近→自动解锁→布防」
         *   这条链上，门恰恰是布防前就开着的。删掉后判定只剩真正的「关→开」沿。
         *   （arm 已用基线帧把 lastDoors 校准成"关"，起点是准的。）
         */
        val edge = opened[0]
        if (!edge) {
            val other = otherDoorEdge(opened)
            if (other.isNotEmpty()) {
                AppLog.add(
                    "拉门上电：$other 开了（LF=$lfRaw），主驾驶门没动 → 不触发" +
                        "（只认主驾驶门本帧的「关→开」沿）"
                )
            }
            return
        }

        // ★ 安全闸（3.20.22 原条 + 3.24.03 补强）：车况明确「已上电」就不再点火。
        //   ★ 3.24.03：原来只问 native 的 isCarStalled —— 它对本车型可能返回 null
        //   （`powerState/startState/isStart` 在云端报文里全是 null，同一个家族），
        //   null 不做否决 ⇒ 「已经上电了还再发一次 0x02」。现在补一道**字节直判**：
        //   0x3D 帧自带 powerGear，3 = ON（与云端 `powerGear==3` 同一口径）。
        val gear = st.powerGear.toInt() and 0xFF
        val poweredByGear = (gear == 3)
        if (stalled == false || poweredByGear) {
            if (!loggedPowered) {
                loggedPowered = true
                AppLog.add(
                    "拉门上电：检测到拉门（LF $prev→$lfRaw），但车已上电" +
                        "（熄火=${stalledTxt(stalled)} powerGear=$gear）→ 不发"
                )
            }
            return
        }

        AppLog.add(
            "拉门上电：拉门命中（LF ${if (prev == -1) "首帧" else prev}→$lfRaw，" +
                "熄火=${stalledTxt(stalled)} powerGear=$gear，蓝牙=${statusText()}，" +
                "布防来源=$why" +
                otherDoorEdge(opened).let { if (it.isEmpty()) "" else "｜同帧还有 $it 在开（多门齐开）" } +
                "）"
        )
        fire(app)
    }

    /**
     * ★★★ 3.26.51（用户 2026-11-25「DK 现在拿不到 0x3D 了，全部改成蓝牙实时车况判据」）：
     * **拉门上电的蓝牙门沿第二来源 —— 0x23 主状态帧**（由 [BleDirectSession] 0x23 解析处转发）。
     *
     * 背景：原蓝牙判据 [onCondition] 只吃 0x3D，而订阅帧开启后 DK 车机基本不再推
     * 0x3D（问 4 次 0 回应、主动推 12.5 分钟一次，diag 实锤）⇒ 蓝牙判据整条死掉，
     * 「拉门上电」在选了蓝牙判据的车上等于永远白等，只剩云端轮询一条路。
     * 0x23 是 1~2Hz 连推的实时帧，i4 bit0 就是主驾门开合 —— 信息与 0x3D 的
     * doorLeftFront 完全同源，只是编码不同（bit=1 开）。
     *
     * 与 [onCondition] 共用同一套门历史（[lastLf] / [lastDoors]，编码统一成 1=关/2=开），
     * 两个来源谁先推谁更新，判定逻辑只有一份：
     *   · 布防中（[armedAt] > 0、未 fire、非云端判据、窗内）；
     *   · 主驾门本帧「关→开」沿（[lastDoors][0] == 关 && 本帧 == 开）；
     *   · 安全闸：0x23 i1 电源挡位按标定查表；未标定时 ≥ 2（ON/START）= 已上电，不发。
     *     （i1=1 是熄火态，与「刹车自动上电」的 powerGear==1 同口径。）
     *
     * ⚠ 0x23 只有主驾门位图（bit0），没有其它三门 → [otherDoorEdge] 那套
     *   「只有别的门动了就不触发」在 0x23 上无从判起，直接跳过 —— 主判据
     *   本来就只认主驾门（3.24.03 定案），缺其它门数据不影响触发判定。
     * ⚠ 未布防时同样零开销（只更新门历史就 return）。
     *
     * @param doorByte  0x23 i4 车门位图原始字节（bit0 = 主驾，1 = 开）
     * @param gear      0x23 i1 电源挡位原始字节（1 = 熄火态 / ≥2 = 已上电）
     */
    fun onCabinFrame23(ctx: Context?, doorByte: Int, gear: Int, now: Long) {
        /* ★ 3.26.72：主驾门位优先用标定值（标定页量出来的那一位），没标定仍按 bit0。 */
        val dm = try { CabinCalib.doorMask() } catch (_: Throwable) { 0 }
        val lfBit = if (dm != 0) dm else 0x01
        val lfRaw = if ((doorByte and lfBit) != 0) DOOR_OPEN else DOOR_CLOSED
        /* 门历史常驻跟踪 —— 与 [onCondition] 同一套变量（编码已统一 1/2）。 */
        val prevLf = lastLf
        lastDoors[0] = lfRaw          // 其它三门 0x23 没有，保留 0x3D/云端的历史值
        if (lastLf != lfRaw) {
            lastLf = lfRaw
            lastDoorAt = now
        }
        doorKnown = true

        if (armedAt == 0L || fired) return
        if (now > deadline) {
            armedAt = 0L
            return
        }
        val app = ctx?.applicationContext ?: return

        frames++
        lastFrameAt = now

        /* 主驾门「关→开」沿 —— 与 [onCondition] 同判据。 */
        if (!(prevLf == DOOR_CLOSED && lfRaw == DOOR_OPEN)) return

        /* 安全闸：0x23 i1 ≥ 2 = 已上电（ON/START）→ 不发（与 0x3D 的 powerGear==3 同意图）。
           ★ 3.26.152：与 [CarStateGate.poweredFresh] 同口径 —— 标定页量过本车的电源挡位
           就按标定查表（`CabinCalib.mapPower`），否则「本车 1=上电 / 3=熄火」这类编码
           会被 >=2 判反：该拦的不拦、不该拦的（拉门时刚好挂在 ACC/ON 编码不同）被拦死。 */
        val gearCal = try { CabinCalib.mapPower(gear) } catch (_: Throwable) { null }
        if (gearCal == true || (gearCal == null && gear >= 2)) {
            if (!loggedPowered) {
                loggedPowered = true
                AppLog.add(
                    "拉门上电：检测到拉门（实时帧 0x23，LF $prevLf→$lfRaw），但车已上电" +
                        "（电源挡位=$gear）→ 不发"
                )
            }
            return
        }

        AppLog.add(
            "拉门上电：拉门命中（实时帧 0x23，LF ${if (prevLf == -1) "首帧" else prevLf}→$lfRaw，" +
                "电源挡位=$gear，蓝牙=${statusText()}，布防来源=$why）"
        )
        fire(app)
    }

    // ──────────────────────────────────────────────────────────────────

    /**
     * @param trigger 触发来源，只用于日志与台账（「拉门上电」/「解锁上电」）。
     *   ★ 3.24.13 加这个参数：解锁即上电复用同一套发送逻辑，日志里不能都写成「拉门上电」。
     */
    private fun fire(app: Context, trigger: String = "拉门上电") {
        if (fired) return
        /* ★★★ 3.26.73：**三种上电共用一道「已上电」闸，且优先看蓝牙车况。**
           解锁上电 / 刹车上电原来没有这道门，车已经上电还会再发一次；
           现在统一问 0x23/0x32/0x36（5 秒新鲜窗），明确已上电就不发。
           判不出来（null）不拦 —— 与原来「拿不到数据就按用户原意发」同口径。 */
        val powered = try { com.qinl.car.pub.CarStateGate.poweredFresh(5_000L) } catch (_: Throwable) { null }
        if (powered == true) {
            AppLog.add("$trigger：蓝牙车况显示已上电 → 不再发")
            cancelDeadline()
            armedAt = 0L
            deadline = 0L
            return
        }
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
        // ★★★ 3.26.49（用户 2026-11-25「三个上电统一云端上电」）：
        //   执行通道与判据来源**拆开** —— 判据（拉门沿 / 解锁后延时）照旧按用户选择
        //   走蓝牙帧或云端轮询（蓝牙判据快，不动）；**上电这一发统一走云端**
        //   （拉门上电 / 解锁上电 / 刹车上电三处一致，forceCloud=true）。
        //   原「选蓝牙判据 ⇒ 0x02 只走蓝牙」的 3.20.35 双向锁死就此放开执行端。
        //   ⚠ 只对上电（isPower）—— 拉门开空调不在「三个上电」里，仍按用户选择走。
        val cloudSrc = cloudMode || isPower
        val code = when {
            cloudSrc -> if (isPower) "云端上电（只走云端：不试蓝牙）" else "云端开空调（只走云端：不试蓝牙）"
            isPower -> "0x02 上电（只走蓝牙：不转云端）"
            else -> "0x03 开空调（只走蓝牙：不转云端）"
        }

        cancelDeadline()
        armedAt = 0L
        deadline = 0L

        AppLog.add("$trigger：→ 发送$name（$code）｜音效/台账/通知由执行器统一出")

        // ★★★ 3.20.35（用户 2026-10-27，第三次强调）：
        //   「**这个功能和主页按钮功能区分开。改这个功能不能影响主页按钮功能。这个里面他选
        //     蓝牙就只能走蓝牙，不允许转云端。选云端就只能走云端，不能走蓝牙。**」
        //   ⇒ 判据来源 = 发指令通道，**双向锁死**，任何兜底都不许越过：
        //     · 云端：`forceCloud = true` ⇒ 执行器连 0x02/0x03 都不试，只发云端；
        //     · 蓝牙：`noCloudFallback = true` ⇒ 只试蓝牙，失败就如实记失败，**绝不转云端**
        //       （上电和开空调都算；连"本车不支持蓝牙启动"的自学结论也不放行 —— 那是首页的事）。
        //   ⚠ 首页按钮 / 锁屏卡 / 通知 / 语音 不传这两个参数 ⇒ 仍走 3.20.32 的
        //     「蓝牙优先、失败转云端」，本功能改动对它们零影响。
        /* ★★★ 3.24.28：交给 dispatch —— 蓝牙源先等控车链路空闲，别硬撞上一条帧。 */
        dispatch(app, trigger, isPower, cmd, cloudSrc, 0)
    }

    /**
     * 真正发出。蓝牙源且链路还忙 ⇒ 延后重试（见 [CTRL_BUSY_POLL_MS]）。
     *
     * @param attempt 已重试次数（上限 [CTRL_BUSY_MAX_TRIES]）。
     */
    private fun dispatch(
        app: Context,
        trigger: String,
        isPower: Boolean,
        cmd: String,
        cloudSrc: Boolean,
        attempt: Int
    ) {
        if (!cloudSrc) {
            val busy = try { BleDirectSession.isCtrlBusy() } catch (_: Throwable) { false }
            if (busy) {
                if (attempt >= CTRL_BUSY_MAX_TRIES) {
                    pendingSend = null
                    AppLog.add(
                        "$trigger：等了 ${CTRL_BUSY_POLL_MS * CTRL_BUSY_MAX_TRIES / 1000}s，控车链路仍在写帧 → " +
                            "本次上电不发（不往正在写的通道里插帧）"
                    )
                    return
                }
                if (attempt == 0) {
                    AppLog.add(
                        "$trigger：控车链路还在写上一条指令 → " +
                            "等它写完再发（每 ${CTRL_BUSY_POLL_MS}ms 查一次，上限 " +
                            "${CTRL_BUSY_POLL_MS * CTRL_BUSY_MAX_TRIES / 1000}s）"
                    )
                }
                val self = object : Runnable {
                    override fun run() {
                        if (pendingSend !== this) return   // 被撤防 / 被新任务顶掉
                        dispatch(app, trigger, isPower, cmd, cloudSrc, attempt + 1)
                    }
                }
                pendingSend = self
                handler.postDelayed(self, CTRL_BUSY_POLL_MS)
                return
            }
            pendingSend = null
            if (attempt > 0) {
                AppLog.add("$trigger：控车链路已空闲（等了约 ${attempt * CTRL_BUSY_POLL_MS}ms）→ 发送")
            }
        }
        try {
            CarActionRunner.run(
                app,
                if (isPower) BleRuntime.DOOR_START_CMD_START else cmd,
                "${trigger}触发",
                noCloudFallback = !cloudSrc,
                forceCloud = cloudSrc
            )
        } catch (t: Throwable) {
            AppLog.add("$trigger：⚠ 执行器异常：${t.message}")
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
