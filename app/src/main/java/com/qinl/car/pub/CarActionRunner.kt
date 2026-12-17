package com.qinl.car.pub

import android.content.Context
import com.qinl.car.pub.bluetooth.BleDirectSession
import com.qinl.car.pub.bluetooth.BydBleKeyManager
import com.qinl.car.pub.bluetooth.BydBleSignClient
import com.qinl.car.pub.bluetooth.BydNativeBtBridge
import com.qinl.car.pub.bluetooth.LegacyBleFrames
import com.qinl.car.pub.wui.BleRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ★★★ 3.15.86（用户 2026-10-12）：「锁屏控车卡片」的执行器。
 *
 * ## 它解决什么
 * 锁屏/通知栏按钮**没有 Activity** —— 主界面那套 `WebBridge`（构造需要 Activity + WebView）
 * 在这里用不了。所以把「手动执行一个控车动作」这件事抽成本 object：只依赖 ApplicationContext。
 *
 * ## 执行顺序（与手动路径同源，不另起一套判据）
 *   1. **车况门控** [CarStateGate] —— 车辆运行中一律不执行；目标状态已达成则跳过。
 *   2. **蓝牙直控优先（带物理连接门控）** —— 有车钥匙（新/老）、已知 MAC、**且 GATT 链路
 *      真的活着**（与主界面 bleLive 同源）才发蓝牙帧；人不在车边直接走云端，不白等 15s。
 *   3. **云端兜底** —— 蓝牙不可用 / 失败 → [CloudCmdQueue]。
 *
 * 台账 [CmdLogStore] / 通知+音效 [ActionFeedback] 与主界面手动控车完全相同。
 */
object CarActionRunner {

    const val ACTION_UNLOCK = "unlock"
    const val ACTION_LOCK = "lock"
    const val ACTION_TRUNK = "trunk_open"

    /**
     * ★★★ 3.26.141+：智能一键锁车的**锁车侧**动作 id。
     *   与 [ACTION_LOCK]（单发 0x07）不同，这一条走「离开锁车」的完整联动链
     *   （熄火 → 关窗 → 锁车 + 云端兜底），见 [runLockChainManual]。
     */
    const val ACTION_LOCK_CHAIN = "lock_chain"

    /** 卡片第四格：自动化总开关（走近解锁 + 离开锁车），不是控车指令。 */
    const val ACTION_AUTO = "auto_toggle"

    /** ★ 3.16：媒体卡「下一曲」键改成「临时下车」开关（暂停走近解锁/离开锁车），不是控车指令。 */
    const val ACTION_TEMP_PARK = "temp_park_toggle"

    /** ★ 3.16.90 二修（用户「包括…靠近解锁是否生效的选项」）：走近解锁 / 离开锁车单独开关 */
    const val ACTION_NEAR = "near_unlock_toggle"
    const val ACTION_FAR = "far_lock_toggle"

    /**
     * ★★★ 客户需求（2026-10-29）：「智能上电加卡片里」= 把**拉门自动上电**这个功能的开关放上卡片。
     *
     *   ⚠ 这里只是**翻转开关**，不是发控车命令。真正的 0x02 由 `DoorStartWatcher` /
     *     `BleScanService` 在布防窗内读到「左前门 关→开」时发出（见 [com.qinl.car.pub.wui.BleRuntime.DOOR_START]）。
     *     所以它归 TOGGLE 类，和 [ACTION_NEAR] / [ACTION_TEMP_PARK] 同一套处理。
     */
    const val ACTION_DOOR_START = "door_start_toggle"

    /**
     * ★★★ 客户需求（2026-10-29）：「桌面卡片和媒体卡片的走近开关，做成**开采集 / 关采集**更省电」。
     *
     *   用户定案（问他"关到什么程度"时的原话）：「**关直接停后台所有动作，开重新拉起**。」
     *   ⇒ 这不是降频，是硬停：
     *     · 关 → 断长连接 + 停 [BleScanService]（服务里进门就 stopSelf，看门狗拉起来也立刻停）；
     *     · 开 → 重新拉起服务，服务自己把长连接接回来。
     *   ⚠ 关掉后走近解锁 / 离开锁车全部失效（没有 RSSI 就判不出远近），手动控车改走云端。
     */
    const val ACTION_BG_TOGGLE = "bg_toggle"

    /** 卡片四个格子，顺序固定：解锁 / 锁车 / 开后备箱 / 自动化。 */
    val SLOTS = listOf(ACTION_UNLOCK, ACTION_LOCK, ACTION_TRUNK, ACTION_AUTO)

    // 车控码回落值（硬编码标定表；★ 3.16.74 起改为「native 码表优先、取不到才用它」）
    private const val BLE_UNLOCK = 0x05
    private const val BLE_LOCK = 0x07
    private const val BLE_TRUNK = 0x1a
    private const val BLE_TRUNK_CLOSE = 0x18   // 已真机标定
    private const val BLE_LOCATE = 0x0a        // 闪灯鸣笛 = 寻车

    /** ★ 3.20.58：蓝牙可用性的时间窗，与主界面 `WebBridge.cmd()` 的 `gateFreshMs` 保持同一个数。
     *  两边必须是同一个常量值 —— 口径一旦分叉，同一个"车在不在旁边"会给出两个答案。 */
    private const val BLE_GATE_FRESH_MS = 90_000L

    /**
     * ★★★ 3.26.77：**本 App 自己最后发「上电/启动」的时刻**（0 = 从没发过）。
     *
     * 用途：`CarStateGate` 新增的「上电 ⇒ 车内」硬沿必须排除自己发的上电 ——
     * 拉门上电 / 解锁上电 / 刹车上电 / 首页启动这四种都是「人可能还在车外」的形态，
     * 拿它当车内证据会把微动通道整条抑制掉。
     */
    @Volatile
    var lastStartCmdAt: Long = 0L
        private set

    /** ★ 3.26.77：**所有「上电 / 启动」出口都要调一次** —— CarStateGate 的「上电⇒车内」要排除自己发的。 */
    fun noteSelfStart() {
        lastStartCmdAt = System.currentTimeMillis()
    }

    /** ★ 3.20.58：蓝牙适配器是否开着（取不到就当开着，与 WebBridge 同款 fail-open）。 */
    private fun btAdapterOn(ctx: Context): Boolean = try {
        val am = ctx.getSystemService(Context.BLUETOOTH_SERVICE)
            as? android.bluetooth.BluetoothManager
        am?.adapter?.isEnabled == true
    } catch (_: Throwable) { true }

    /**
     * ★★★ 3.20.3（用户 2026-10-24：「主页上 8 个按钮，都有蓝牙和云端指令，不可能没有，这个是测试过的」）：
     *   **不是协议不行，是这个执行器漏了 8 个动作的码。**
     *
     *   主界面 `WebBridge.cmd()` 一直对**全部**动作走蓝牙 —— 码来自 native 码表
     *   （`BydNativeBtBridge.getCommandCodes()` 的 11 个键：空调开/关、锁车、解锁、
     *   尾箱开/关、升窗、闪灯、寻车、启动、熄火）。
     *   而这里原来只放行「解锁 / 锁车 / 开后备箱」三码（见下方旧注释），其余 8 个
     *   被判成「蓝牙无此指令码」强制走云端 ⇒ 锁屏卡片点开空调 / 关窗 / 闪灯
     *   要白等云端 2~3 秒。
     *
     *   ⇒ 判定口径改成与主界面**逐条一致**：能取到码就走蓝牙，取不到（so 未加载
     *     或返回 ≤0）才回落云端。
     *   ⚠ 参数限制不变：蓝牙控制帧 DATA 只有一个指令字节，放不下 temp / min / wind
     *     ⇒ 蓝牙开空调按车机上次设定开；精切温度 / 时长仍走云端（失败自动回落）。
     *   ⚠ 尾箱开 / 寻车 沿用真机标定值（so 里没有对得上的导出，不动）。
     */
    private fun bleCodeOf(action: String): Int? = try {
        val m = BydNativeBtBridge.getCommandCodes()
        fun so(k: String): Int? = m[k]?.takeIf { it in 1..0xFE }
        when (action) {
            ACTION_UNLOCK -> so("UNLOCK_FOUR_DOORS") ?: BLE_UNLOCK
            ACTION_LOCK -> so("LOCK") ?: BLE_LOCK
            ACTION_TRUNK -> BLE_TRUNK                        // 0x1a 已真机标定
            "trunk_close" -> BLE_TRUNK_CLOSE                 // 0x18 已真机标定
            "find" -> BLE_LOCATE                             // 0x0a 闪灯鸣笛
            "flash" -> so("FLASH_LIGHT")                     // 实测 0x16
            "windows" -> so("RISE_AUTO_WINDOW")              // 关车窗
            "start" -> so("START_ENGINE")                    // 远程启动
            "off" -> so("STALL_VEHICLE")                     // 熄火
            "ac_on" -> so("TURN_ON_AC")                      // 开空调
            "ac_off" -> so("TURN_OFF_AC")                    // 关空调
            else -> null
        }
    } catch (_: Throwable) {
        // so 未加载 / JNI 异常：仍保底那三个已真机标定过的码
        when (action) {
            ACTION_UNLOCK -> BLE_UNLOCK
            ACTION_LOCK -> BLE_LOCK
            ACTION_TRUNK -> BLE_TRUNK
            else -> null
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun cn(action: String): String = when (action) {
        ACTION_UNLOCK -> "解锁"
        ACTION_LOCK -> "锁车"
        ACTION_TRUNK -> "开后备箱"
        ACTION_AUTO -> "自动化"
        ACTION_TEMP_PARK -> "临时下车"
        ACTION_NEAR -> "走近解锁"
        ACTION_FAR -> "离开锁车"
        ACTION_DOOR_START -> "拉门自动上电"
        ACTION_BG_TOGGLE -> "后台采集"
        else -> ActionFeedback.cn(action)
    }

    /** 锁屏/通知卡片按钮点击的入口。非阻塞，执行结果走台账 + 通知。
     *
     *  ★★★ 3.20.27（用户 2026-10-27）：新增 [bleOnly] —— 「拉门后发送」里的**上电**用它。
     *   （3.20.29 起选项收回「上电 / 开空调」二选一，[bleOnly] 的用法不变：上电 = 只走蓝牙。）
     *   理由：拉门的人一定在车边，蓝牙必然在范围内；云端那条要 2~3 秒、还要进风控队列，
     *   对「拉门立刻上电」没有意义。`bleOnly=true` ⇒ 蓝牙不通就如实记失败，**不静默改走云端**。
     *   ⚠ 默认 false ⇒ 其余所有调用点（首页按钮 / 锁屏卡 / 通知 / 自动化）行为一字不变。
     *
     *  ★★★ 3.20.35（用户 2026-10-27，第三次强调）：「**这个功能和主页按钮功能区分开。
     *   这个里面他选蓝牙就只能走蓝牙，不允许转云端；选云端就只能走云端，不能走蓝牙**。」
     *
     *   ⇒ 新增 [noCloudFallback]：**把这个动作锁死在蓝牙通道上**，任何情况都不许转云端 ——
     *     包括「本车已自学判定不支持蓝牙启动」（[pwrUnsup] 在这个模式下不生效）。
     *   与 [bleOnly] 的区别（别再混用）：
     *     · [bleOnly]        = 「优先蓝牙，蓝牙没成功就不发云端」，但 `pwrUnsup` 仍会放行云端；
     *     · [noCloudFallback]= 「**只许**蓝牙」，`pwrUnsup` 也不放行 —— 拉门功能专用。
     *   ⚠ 默认 false ⇒ 首页按钮 / 锁屏卡 / 通知 / 语音 的「蓝牙失败转云端」一字不变。 */
    fun run(
        ctx: Context,
        action: String,
        trigger: String = "锁屏卡",
        bleOnly: Boolean = false,
        forceCloud: Boolean = false,
        noCloudFallback: Boolean = false
    ) {
        val app = ctx.applicationContext
        /* ★★★ 3.20.78 → ★ 3.23.8：媒体卡片已整条删除，`MediaCardCfg.NONE` 不复存在。
           但「动作 id 是空串」这个形态仍可能出现（旧配置残留 / 调用方漏传）——
           拦一道空动作，避免把 "" 当成指令发出去。 */
        if (action.isBlank()) {
            AppLog.add("$trigger：动作 id 为空，已忽略，不发任何指令")
            return
        }
        /* ★ 3.26.77：记下「这次上电是自己发的」—— CarStateGate 的「上电⇒车内」要排除。
           ★ 15/18（审查报告）：原在这里（门控之前）打点 —— 被忙闸/静默期/pwrUnsup 等
           拦下的启动也占了 120s 硬沿排除窗，真实电源沿被判成「App 自己发的」，
           用户踩刹车也不上电。现挪到**真正发出**之后（蓝牙 ok 分支 / 云端 onDone ok）。 */
        /* ★★★ 3.26.152：**App 发起的解锁都要建立「拉门上电」窗。**
           以前只有 WebBridge（App 界面手动解锁）和 BleScanService（走近自动解锁）两处 arm；
           桌面小部件 / 锁屏卡 / 通知走的是本执行器，从不布防 —— 12-02 工单
           QL-20261202-014 实测「App 后台 + 小部件解锁 → 拉门不动作」。
           放在发指令之前：窗从「解锁意向」开始算，与手动解锁同口径。
           ⚠ 走近自动解锁不走本执行器（自带 arm），不会重复。 */
        if (action == ACTION_UNLOCK) {
            try { DoorStartWatcher.arm(app, "${trigger}解锁") } catch (_: Throwable) {}
        }
        if (action == ACTION_AUTO) {
            val on = BleRuntime.setAutoAll(app, !BleRuntime.autoAll(app))
            AppLog.add("$trigger：自动化 → ${if (on) "开" else "关"}（走近解锁 + 离开锁车）")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_AUTO, cn = "自动化",
                via = "开关", ok = true, detail = if (on) "已开启（走近解锁 + 离开锁车）" else "已关闭",
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_UNLOCK, true, "自动化",
                if (on) "走近解锁 / 离开锁车 已开启" else "走近解锁 / 离开锁车 已关闭")
            return
        }
        if (action == ACTION_TEMP_PARK) {
            /* ★★★ 3.23.10（用户 2026-11-13）：「磁力上锁这个标签删除 代码也删除」。
             *   桌面卡片目录里已不再提供这一格；这里保留一个**空壳**，
             *   只为了老卡片配置（已拖到桌面的那张）点下去不致崩。
             *   真正要切开关请进 App → 蓝牙 → 抑制 → 媒体抑制。 */
            AppLog.add("$trigger：「磁力上锁」桌面按钮已在 3.23.10 移除（请到 App「抑制」页操作），本次点击已忽略")
            ActionFeedback.report(app, ACTION_TEMP_PARK, false, "开关", "该按钮已移除，请到 App「抑制」页操作")
            return
        }
        if (action == ACTION_NEAR) {
            val on = !BleRuntime.autoNear(app)
            BleRuntime.setAutoNear(app, on)
            AppLog.add("$trigger：走近解锁 → ${if (on) "开" else "关"}")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_NEAR, cn = "走近解锁",
                via = "开关", ok = true,
                detail = if (on) "走近解锁已开启" else "走近解锁已关闭（离开锁车不受影响）",
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_NEAR, true, "开关",
                if (on) "走近解锁已开启" else "走近解锁已关闭（离开锁车不受影响）")
            return
        }
        if (action == ACTION_FAR) {
            /* ★ 3.24.80（用户 2026-11-21）：卡片这颗按钮原来绑的是 `sup_lock_toggle`
               （媒体抑制·上锁 = 连着车机音频时不自动锁车），用户以为"车不会自动锁了"，
               实际人走远、蓝牙一断照样锁。现在改绑本动作（离开自动锁车主闸）。
               老用户之前把旧抑制点开了的，顺手清掉 —— 否则他会遇到"点了不自动锁车、
               却还是被锁"的第二重困惑。抑制页那颗照旧可单独开。 */
            /* ★ 3.26.70：媒体抑制链路删除，这里不再需要清理旧开关。 */
            val on = !BleRuntime.autoFar(app)
            BleRuntime.setAutoFar(app, on)
            AppLog.add("$trigger：离开锁车 → ${if (on) "开" else "关"}")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_FAR, cn = "离开锁车",
                via = "开关", ok = true,
                detail = if (on) "离开锁车已开启" else "离开锁车已关闭（走近解锁不受影响）",
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_FAR, true, "开关",
                if (on) "离开锁车已开启" else "离开锁车已关闭（走近解锁不受影响）")
            return
        }
        if (action == ACTION_DOOR_START) {
            /* ★★★ 客户需求（2026-10-29）：「智能上电加卡片里」。
             *
             * 卡片上这一格只翻**开关**（[BleRuntime.DOOR_START]，与设置页同一份 prefs），
             * 不发 0x02 —— 真正上电要等解锁后布防窗内读到「左前门 关→开」，
             * 由 DoorStartWatcher / BleScanService 按用户选的指令（上电 / 开空调）发一次。
             * 文案把这条说清楚，否则用户点了会以为"刚才已经上电了"。
             */
            val on = !BleRuntime.doorStart(app)
            BleRuntime.setDoorStart(app, on)
            val cmdCn = BleRuntime.doorStartCmdCn(BleRuntime.doorStartCmd(app))
            val detail = if (on)
                "已开启（解锁后 30 秒内拉主驾门 → 自动$cmdCn）" else "已关闭（拉门不再自动$cmdCn）"
            AppLog.add("$trigger：拉门自动上电 → ${if (on) "开" else "关"}（指令=$cmdCn）")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_DOOR_START, cn = "拉门自动上电",
                via = "开关", ok = true, detail = detail,
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_DOOR_START, true, "开关", detail)
            return
        }
        if (action == ACTION_BG_TOGGLE) {
            /* ★★★ 客户需求（2026-10-29）：「开采集 / 关采集」，关 = 停后台全部动作，开 = 重新拉起。
             *
             * 顺序很重要：**先断长连接再停服务** —— 反过来的话服务 onDestroy 里还会去碰 GATT，
             * 而车机只有一条 BLE 连接（用户定案），残留的连接会让后面重新拉起时连不上。
             *
             * ⚠ 不清凭据（BLE_TARGET_MAC / 钥匙），重新打开要能立刻恢复，不用重新认车。 */
            // ★ 3.21.22：判据改用**用户总开关**。原来读 bgPaused，而 bgPaused 还包含
            //   WiFi / 定时 / 充电三种自动停采 —— 那三种开着时，用户点「开采集」会被算成
            //   「关」的反面（pause=false），总开关状态纹丝不动，点了等于没点。
            val pause = !BleRuntime.userPauseOn(app)
            BleRuntime.setBgPaused(app, pause)
            if (pause) {
                try { BleDirectSession.stop() } catch (_: Throwable) {}
                // 走 BleScanService.stop() 而不是裸 stopService：它顺手把自愈闹钟 / 阶梯闹钟
                // 一起撤掉，避免关了之后还有闹钟到点来敲门（虽然 start() 里也拦，但少一次
                // 无谓的进程唤醒 = 少耗一次电）。
                try { BleScanService.stop(app) } catch (_: Throwable) {}
            } else {
                // 走 start()：它会复位 userStopped（否则下面 onDestroy 会认为"用户要求关"，
                // 之后系统杀进程就不再自动复活）。此刻 bgPaused 已置 false，不会被自己的拦截挡住。
                try { BleScanService.start(app) } catch (_: Throwable) {}
            }
            val detail = if (pause)
                "已关闭（后台全部停止：长连接已断、不再轮询、看门狗拉起也会立刻退出）"
            else
                "已开启（服务已重新拉起，正在连接车机）"
            AppLog.add("$trigger：后台采集 → ${if (pause) "关" else "开"}（${if (pause) "停服务+断连" else "拉起服务"}）")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_BG_TOGGLE, cn = "后台采集",
                via = "开关", ok = true, detail = detail,
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_BG_TOGGLE, true, "开关", detail)
            return
        }
        // ★★★ 3.26.141+：智能一键锁车（锁车侧）—— 走完整联动链，与单发 lock 分开执行体。
        if (action == ACTION_LOCK_CHAIN) {
            runLockChainManual(app, trigger)
            return
        }
        scope.launch { execute(app, action, trigger, bleOnly, forceCloud, noCloudFallback) }
    }

    /**
     * ★★★ 3.26.141+（用户：「桌面组件增加一个快捷键 智能一键锁车…一是走离开锁车的锁车动作」）：
     * **手动触发一次「离开锁车」的完整联动锁车链** —— 与自动离车落锁同源：
     *
     *   ① 车况门控 [CarStateGate]（复用 `gate("lock")`：后备箱/车门开着一律拦，安全方向）；
     *   ② 蓝牙联动链 [com.qinl.car.pub.bluetooth.BleLinkage.runLockChain] `manual=false`
     *      —— 按用户配置的 LOCK_STEPS 发 熄火→关窗→锁车（顺序/取舍同源，不是单发 0x07）；
     *   ③ 云端兜底 [CloudLockChain.run] `guarded=false, manual=false` —— 蓝牙锁车步没发出去时补一整条；
     *   ④ beginAction/endAction 挂起靠近判定，避免联动期间被误判走远/走近；
     *   ⑤ 台账 [CmdLogStore] + 反馈 [ActionFeedback] + 刷车况，与手动控车同口径。
     *
     * ⚠ 非阻塞：本方法内部自己 `scope.launch`，发完立刻返回（与 [run] 其他动作一致）。
     */
    fun runLockChainManual(ctx: Context, trigger: String = "桌面小组件") {
        val app = ctx.applicationContext
        scope.launch {
            val t0 = System.currentTimeMillis()
            val phoneSt = try { CmdLogStore.phoneState(app) } catch (_: Throwable) { "" }
            // ── ① 车况门控（与 lock 同源：后备箱 / 四门开着 → 拦；已锁不再发） ──
            when (val g = try { CarStateGate.gate("lock") } catch (_: Throwable) { null }) {
                is CarStateGate.Decision.Block -> {
                    AppLog.add("$trigger 一键联动锁车 → 已阻止：${g.why}")
                    CmdLogStore.add(app, CmdLogStore.Item(
                        ts = System.currentTimeMillis(), action = ACTION_LOCK_CHAIN, cn = "一键锁车",
                        via = "已阻止·车况门控", ok = false, detail = g.why,
                        costMs = 0L, trigger = trigger, rssi = 0, phone = phoneSt))
                    ActionFeedback.blocked(app, ACTION_LOCK_CHAIN, "车况门控", g.why)
                    return@launch
                }
                is CarStateGate.Decision.Done -> {
                    AppLog.add("$trigger 一键联动锁车 → 跳过：${g.why}")
                    return@launch
                }
                else -> {}
            }
            // ── ② 蓝牙联动链（带物理连接门控；人不在车边则不白等，直走云端） ──
            val mac = try { CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim() }
            catch (_: Throwable) { "" }
            val keyOk = try {
                BydBleKeyManager.getInstance(app).isKeyReady || LegacyBleFrames.isLegacyReady()
            } catch (_: Throwable) { false }
            val btOn = try {
                (app.getSystemService(Context.BLUETOOTH_SERVICE)
                    as? android.bluetooth.BluetoothManager)?.adapter?.isEnabled == true
            } catch (_: Throwable) { true }
            val directLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
            val bleLive = btOn && BleScanService.isRunning && (
                directLive || run {
                    val seenAt = try {
                        maxOf(BleScanService.lastSeenAt, BleDirectSession.lastAliveAt,
                            BleDirectSession.lastConnectedAt, BleDirectSession.lastDropAt)
                    } catch (_: Throwable) { 0L }
                    seenAt > 0L && System.currentTimeMillis() - seenAt <= BLE_GATE_FRESH_MS
                })
            val pureCloud = try { BleRuntime.pureCloudAll(app) } catch (_: Throwable) { false }

            var lockOk = false
            var via = "云端联动链"
            var detail = ""
            val steps = ArrayList<String>()

            if (!pureCloud && mac.isNotEmpty() && keyOk && bleLive) {
                try {
                    com.qinl.car.pub.BleScanService.beginAction()
                    val oc = com.qinl.car.pub.bluetooth.BleLinkage.runLockChain(
                        app, mac, onStep = { m -> steps.add(m) }, manual = false)
                    lockOk = oc.keyOk
                    detail = oc.detail
                    via = "蓝牙联动链"
                    AppLog.add("$trigger 一键联动锁车 → 蓝牙链：${if (lockOk) "锁车步已发出" else "锁车步未发出"}（$detail）")
                } catch (t: Throwable) {
                    AppLog.add("$trigger 一键联动锁车 → 蓝牙链异常：${t.message} → 转云端兜底")
                } finally {
                    try { com.qinl.car.pub.BleScanService.endAction() } catch (_: Throwable) {}
                }
            } else {
                val why = when {
                    pureCloud -> "纯云端指令已开启"
                    mac.isEmpty() -> "未发现车钥匙"
                    !keyOk -> "钥匙未授权"
                    else -> "车机蓝牙链路未连接（人车不在同一范围）"
                }
                AppLog.add("$trigger 一键联动锁车 → $why → 直接走云端联动链")
            }

            // ── ③ 云端兜底：蓝牙没把「锁车」这步发出去 ⇒ 云端补一整条联动链 ──
            if (!lockOk) {
                try {
                    val oc = CloudLockChain.run(
                        onStep = { m -> steps.add(m) }, guarded = false, manual = false)
                    lockOk = oc.keyOk
                    val cloudDetail = oc.detail
                    detail = if (detail.isNotBlank()) "$detail ｜ 云端：$cloudDetail" else cloudDetail
                    via = if (via == "蓝牙联动链") "蓝牙失败→云端联动链" else "云端联动链"
                    AppLog.add("$trigger 一键联动锁车 → 云端链：${if (lockOk) "锁车步成功" else "锁车步失败"}（$cloudDetail）")
                } catch (t: Throwable) {
                    AppLog.add("$trigger 一键联动锁车 → 云端链异常：${t.message}")
                    detail = if (detail.isNotBlank()) "$detail ｜ 云端异常：${t.message}" else "云端异常：${t.message}"
                }
            }
            if (steps.isNotEmpty()) detail = "$detail（${steps.joinToString(" → ")}）"

            // ── ⑤ 台账 + 反馈 + 刷车况 ──
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_LOCK_CHAIN, cn = "一键锁车",
                via = via, ok = lockOk, detail = detail,
                costMs = System.currentTimeMillis() - t0,
                trigger = trigger, rssi = 0, phone = phoneSt))
            ActionFeedback.report(app, ACTION_LOCK_CHAIN, lockOk, via, detail)
            try { refreshStateAfterAction("lock", app) } catch (_: Throwable) {}
        }
    }

    /**
     * ★ 3.26.208（审查 12-2）：手动启停的后台复核入口（WebBridge 手动路径发帧成功后调用）。
     *
     * 原来 [scheduleVerify] 只在 run() 的 `trigger == "手动"` 分支可达，而全仓没有任何
     * 调用方传「手动」—— 主界面手动 start/off 走 WebBridge 自有发送链，
     * 车机没执行时台账永远停在「成功」，0x02/0x09 的「本车不支持」自学习也学不到失败。
     * 判据/改判/一条台账不新增等口径全部沿用 [scheduleVerify]，不另造一套。
     */
    fun verifyManualPower(app: Context, action: String, logTs: Long, beforeOff: Boolean?) {
        scheduleVerify(app, action, cn(action), logTs, beforeOff)
    }

    /**
     * ★★★ 3.22.01（用户「手动指令复核吧」）：手动启动/熄火的**后台复核**。
     *
     * 设计原则（针对上一版"逻辑太乱"）：
     *   · **不阻塞**：调用方发完就返回，这条协程自己跑；
     *   · **不新增记录**：改判原来那一条（`CmdLogStore.updateByTs`），台账永远一条指令一行；
     *   · **不加中间态**：没有"未确认/复核中"这种第三状态，要么成功、要么改判未生效；
     *   · **不瞎判**：动作前快照拿不到 / 3 秒后车况还拿不到 ⇒ 保持原判，只写运行日志。
     *
     * 时机：1.5s 先主动要一次车况（对不推 0x3D 的老车），再等 1.5s 读结果。
     * 判据：`CarStateGate.engineOffMemo()` 有没有从 before 翻过去。
     */
    private fun scheduleVerify(
        app: Context,
        action: String,
        name: String,
        logTs: Long,
        before: Boolean?,
    ) {
        if (before == null) {
            AppLog.add("[复核] 动作前车况未知 → 本次不复核，保持原判")
            return
        }
        // ★ 3.23.5：动作前的车况刷新时刻 —— 用来区分"车机说没变"和"根本没新数据"
        val condAtBefore = try { CarStateGate.lastCondAt() } catch (_: Throwable) { 0L }
        scope.launch {
            try {
                delay(1_500L)
                try {
                    BleDirectSession.queryCarConditionNow("手动$name 后复核")
                } catch (_: Throwable) {}
                delay(1_500L)
                val now = CarStateGate.engineOffMemo()
                val condAt = try { CarStateGate.lastCondAt() } catch (_: Throwable) { 0L }
                if (now == null) {
                    AppLog.add("[复核] $name：3s 后仍无车况 → 无法判定，保持原判")
                    return@launch
                }
                if (now == before) {
                    AppLog.add("[复核] $name 未生效：engineOff 仍为 $before → 改判「未生效」")
                    CmdLogStore.updateByTs(
                        app, logTs, ok = false,
                        detail = "已发出，但 3 秒后车况未变（$name 未生效）",
                        uncertain = true,
                    )
                    /* ★★★ 3.23.5：**把这条证据交给自学习**。
                       以前这里只改台账，学习计数完全不知道 —— 于是"发了→判成功→清零"
                        、"3 秒后未生效→只改台账"，两边永远对不上，学成条件永远不成立。
                       加一道闸：只有车况**真的刷新过**（condAt 前进）才记 ——
                       否则 now == before 可能只是"车机没推新数据"，不是"车机没执行"。 */
                    if (condAt > condAtBefore) {
                        noteBlePower(app, action, false)
                        AppLog.add("[复核] $name 未生效且车况已刷新（condAt +${(condAt - condAtBefore) / 1000}s）→ 计入自学习失败")
                    } else {
                        AppLog.add("[复核] $name 未生效但车况未刷新 → 无新证据，不计入自学习")
                    }
                } else {
                    AppLog.add("[复核] $name 已执行：engineOff $before → $now")
                }
            } catch (_: Throwable) {}
        }
    }

    private suspend fun execute(
        app: Context,
        action: String,
        trigger: String,
        bleOnly: Boolean = false,
        forceCloud: Boolean = false,
        noCloudFallback: Boolean = false
    ) {
        val t0 = System.currentTimeMillis()
        // ★ 3.16.39：本路径（锁屏卡 / 通知动作）不一定启动过主界面 ⇒ 云端通道的 ctx 得就地补上，
        //   否则 WatchCloud 会抛「App 上下文未就绪」。
        try { com.qinl.car.pub.cloud.WatchCloud.attach(app) } catch (_: Throwable) {}
        val phoneSt = try { CmdLogStore.phoneState(app) } catch (_: Throwable) { "" }
        val name = cn(action)

        // ── 1) 车况门控（与手动 / 自动路径同源） ──
        when (val g = try { CarStateGate.gate(action) } catch (_: Throwable) { null }) {
            is CarStateGate.Decision.Block -> {
                // ★★★ 3.16.82（用户 2026-10-22「B」）：后备箱被拦时现拉一次车况 ——
                //   记忆窗里那个「开」可能是旧的，刚关好箱就该立刻能锁。逻辑与 WebBridge 同口径。
                if (action == "lock" && (g.why.contains("后备箱") || g.why.contains("车门未关好"))) {
                    /* ★★★ 3.21.16（用户 2026-11-04）：与 App 首页、自动锁车同一口径 ——
                       不立即拦截，10 秒验证窗（5 次 × 2 秒），期间每次现拉车况看门关没关；
                       到期仍未确认关好 ⇒ 取消，不发云端兜底锁车。
                       （锁屏卡 / 通知动作没有人盯着界面，这一句会多等 10 秒，是预期代价。） */
                    AppLog.add("$trigger$name → 门控说${if (g.why.contains("后备箱")) "后备箱开着" else "有车门没关好"}" +
                        " → 每 2 秒看一次，最多等 30 秒")
                    val res = try {
                        CarStateGate.awaitDoorsClosed(
                            stepMs = 2_000L,
                            maxMs = 30_000L,   // 手动场景有界面反馈，不必像自动锁车那样一直等
                            /* ★ 3.24.75：手动路径是**人就站在车边点按钮**，不看信号、不等观察期 ——
                               只要门/箱确认关好就放行（否则"信号没掉下去"会让手动锁车永远被拦）。 */
                            /* ★ 3.26.68：人就在车边，蓝牙门位是 1~2Hz 的实时真值 —— 门一关
                               立刻放行，比每轮干等云端快；蓝牙停推（老钥匙不推）时自动回落云端。 */
                            useBle = true,
                            refreshIfUnknown = true,
                            linkAlive = {
                                try { CarStateGate.doorBleLive() } catch (_: Throwable) { false }
                            },
                            afterClosedMs = 0L,
                            requireBelowLockLine = false,
                            refresh = {
                                try {
                                    withTimeoutOrNull(1_600L) {
                                        /* ★ 3.26.132：账户优先 —— 账户用户也要能拿到云端门位 */
                                        com.qinl.car.pub.cloud.CloudRoute.brief(
                                            minTimeMs = System.currentTimeMillis() - 120_000L, pollMax = 1)
                                    }
                                } catch (_: Throwable) { null }?.let { f ->
                                    if (f.isNotEmpty() && f["stale"] != true) {
                                        val at = System.currentTimeMillis()
                                        try {
                                            // ★ 3.24.64：mapToJson 保数组类型（见 BleBriefSink 注释）
                                            val jo = com.qinl.car.pub.BleBriefSink.mapToJson(f)
                                            CarStateGate.record(jo.toString(), at)
                                            /* ★ 3.23.8：这条「等门关好」的验证窗每 2 秒拉一次真车况，
                                               最长 30 秒。原来只写门控缓存 —— 用户在门外等着开门/关门，
                                               桌面卡片却一直停在按下去之前的状态（门开着）。
                                               现在每拉到一份真数据就同步落盘 + 刷卡片，门关上的那一刻卡片当场变。 */
                                            try {
                                                com.qinl.car.pub.BleBriefSink.publishCloud(app, jo, at)
                                            } catch (_: Throwable) {}
                                        } catch (_: Throwable) {}
                                    }
                                }
                            }
                        )
                    } catch (_: Throwable) { CarStateGate.DoorWait.TIMEOUT }
                    if (res != CarStateGate.DoorWait.CLOSED) {
                        val why = "车门/后备箱一直没确认关好 → 锁车已取消（不回落云端）"
                        AppLog.add("$trigger$name → 已阻止：$why")
                        CmdLogStore.add(app, CmdLogStore.Item(
                            ts = System.currentTimeMillis(), action = action, cn = name,
                            via = "已阻止·车况门控", ok = false, detail = why,
                            costMs = 0L, trigger = trigger, rssi = 0, phone = phoneSt))
                        ActionFeedback.blocked(app, action, "车况门控", why)
                        return
                    }
                    AppLog.add("$trigger$name → 验证窗内确认四门与后备箱已关 → 解除拦截，继续控车")
                } else {
                    AppLog.add("$trigger$name → 已阻止：${g.why}")
                    CmdLogStore.add(app, CmdLogStore.Item(
                        ts = System.currentTimeMillis(), action = action, cn = name,
                        via = "已阻止·车况门控", ok = false, detail = g.why,
                        costMs = 0L, trigger = trigger, rssi = 0, phone = phoneSt))
                    ActionFeedback.blocked(app, action, "车况门控", g.why)
                    return
                }
            }
            is CarStateGate.Decision.Done -> {
                AppLog.add("$trigger$name → 跳过：${g.why}")
                return
            }
            else -> {}
        }

        // ── 2) 蓝牙直控优先（带物理连接门控） ──
        val mac = try { CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim() }
        catch (_: Throwable) { "" }
        val keyOk = try {
            BydBleKeyManager.getInstance(app).isKeyReady || LegacyBleFrames.isLegacyReady()
        } catch (_: Throwable) { false }

        // ★★★ 3.15.89（用户 2026-10-13 锁屏日志实证：「用户都不在车旁边哪来的蓝牙」）：
        //   3.15.86 这里只判「有 MAC + 钥匙就绪」就发蓝牙帧 —— 车不在蓝牙范围时
        //   链路超时白等 15s 才转云端（实测车：锁屏解锁 15s 超时 + 2.3s 云端）。
        //   主界面手动路径早有同款门控（WebBridge bleLive，3.14.66 用户就提过），
        //   锁屏执行器漏了。判据与主界面同源：GATT 连接活着 + RSSI 有效（bleValid）。
        //   不满足 ⇒ 跳过蓝牙直接云端（云端 2~3s），锁屏场景一次就成。
        // ★★★ 3.16.69（用户 2026-10-21「纯直连 + 蓝牙验证」）：
        //   第一优先是**直连常连会话**（BleDirectSession）—— 已认证的活连接，直接写帧，
        //   不用建连、不用重跑认证、不等云端确认。控车结果只看蓝牙回执（parseCtrlCmdResult==1）。
        //   直连没就绪才回落到「一次性会话」老路径（BydBleSignClient，每次建连+认证+800ms 后断）。
        val directLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }

        /* ★★★ 3.20.58：这条判据终于**真的**和主界面同源了（原来注释写着"与 WebBridge 逐字同源"，
           实际差一整代）。
           旧：`isRunning && (lastFound || handshakeVerified)`。这两个字段只是「当轮 bleValid」的
           复制（`BleScanService:3650  lastFound = bleValid`），而 `bleValid = probeFresh || advFresh`，
           **已绑定 MAC 时广播扫描是停掉的 ⇒ advFresh 恒 false**，于是它退化成
           "那条长连接 3 秒内给过 RSSI 没有" —— 认证期 RSSI 心跳一断就 false，
           锁屏/通知卡控车**直接跳云端、一次蓝牙都不试**，且不会自愈（广播扫描不会自己回来）。
           主界面 3.16.78 就把这里换成了 90 秒四源时间窗，锁屏这条路一直没跟。
           现在逐字同源：`蓝牙适配器开着 && 服务在跑 && (直连 LIVE || 90 秒内四源见过车机)`。 */
        val bleLive = btAdapterOn(app) && BleScanService.isRunning && (
            directLive || run {
                val seenAt = try {
                    maxOf(
                        BleScanService.lastSeenAt,
                        BleDirectSession.lastAliveAt,
                        BleDirectSession.lastConnectedAt,
                        BleDirectSession.lastDropAt
                    )
                } catch (_: Throwable) { 0L }
                seenAt > 0L && System.currentTimeMillis() - seenAt <= BLE_GATE_FRESH_MS
            })

        var bleWhy = ""
        /* ★ 3.20.3：判定口径与主界面 `WebBridge.cmd()` 完全一致 —— 取得到蓝牙码就走蓝牙。
           原来这里写死「只认解锁/锁车/开后备箱三码」，把空调/关窗/闪灯/寻车/启动/熄火/
           关尾箱 8 个明明有码的动作全赶去云端（用户 2026-10-24 实测纠正）。 */
        val bleCode = bleCodeOf(action)

        // ★★★ 3.20.32（用户 2026-10-27）：「自学习 首页启动获取到三次连续 0x02 失败后
        //   以后强制走云端。熄火也一样」
        //   学成后这里**一次蓝牙都不试** —— 老车型车机不认 0x02/0x09，试一次的代价不只是
        //   白等 8 秒回执超时，还会触发「判定长连接被车机回收 → 主动断开重连」，把好好的
        //   LIVE 链路掐掉重认证。判定与计数都在 [BleRuntime]（启动 0x02 / 熄火 0x09 各自独立学）。
        // ★★★ 3.20.35：`noCloudFallback`（拉门功能）下自学结论**不生效** ——
        //   用户选「蓝牙车况」就是只要蓝牙，本车不支持蓝牙启动也照发，失败了如实记账，
        //   不许借"本车不支持"偷偷换成云端（那就违背了"选蓝牙只能走蓝牙"）。
        // ★★★ 3.24.18（用户 2026-11-17：「拿钥匙 star off 直接走云端」）：
        //   老钥匙车（keyFamily = legacy）车机就不认 0x02/0x09（启动/熄火）。
        //   3.20.32 的自学习要“连续 3 次发出去但无回执”才能学到，那三次代价很高
        //   （每次都会触发长连接被车机回收 → 重连 → LIVE 链路被掐）。老钥匙是硬事实，
        //   直接归入 pwrUnsup，一次蓝牙都不试。
        //   ⚠ 只认 keyFamily == "legacy"，不用 CabinPresence.isOldKeyCar()：
        //     后者在“三样全空”时会退化成 !hasTelemetry()，把刚装没连过的 DK 车
        //     误判成老钥匙，而那些车的蓝牙启动本来是好的。
        val legacyPwr = (action == "start" || action == "off") &&
            (try { CredentialManager.keyFamily() } catch (_: Throwable) { "unknown" } == "legacy")
        val pwrUnsup = when {
            noCloudFallback -> false
            action == "start" -> legacyPwr || BleRuntime.bleStartUnsupported(app)
            action == "off" -> legacyPwr || BleRuntime.bleOffUnsupported(app)
            else -> false
        }
        // ★★★ 3.24.36（用户）：纯云端指令总开关 —— 卡片/锁屏发出的指令也不碰蓝牙，直接云端。
        val pureCloud = try { BleRuntime.pureCloudAll(app) } catch (_: Throwable) { false }
        if (pureCloud) {
            AppLog.add("$trigger$name → 纯云端指令已开启 → 跳过蓝牙，直接走云端")
        } else if (forceCloud) {
            // 3.20.32：door-start 选了「云端」⇒ 取车况、发指令都走云端，一个蓝牙帧都不试。
            // ★ 3.24.82：WiFi 补锁也走这条 —— 人已经到家/到公司，蓝牙必然不在范围，
            //   让它先试 4 秒蓝牙只是白等（日志里要能一眼看出是谁要求的纯云端）。
            val why = if (trigger == "WiFi补锁") "WiFi 补锁（人不在车边，不试蓝牙）"
            else "拉门设置选「云端」"
            AppLog.add("$trigger$name → 云端判据（$why）→ 取车况/发指令都走云端，跳过蓝牙")
        } else if (pwrUnsup) {
            val _why = if (legacyPwr)
                "老钥匙车（keyFamily=legacy）车机不认 0x02/0x09"
            else
                "本车已判定不支持蓝牙$name（连续 ${BleRuntime.BLE_POWER_FAIL_N} 次无应答）"
            AppLog.add("$trigger$name → $_why → 强制走云端，不试蓝牙")
        } else if (bleCode == null) {
            AppLog.add("$trigger$name → 无蓝牙指令码（so 未就绪）→ " +
                (if (noCloudFallback) "只走蓝牙模式下无法发送，如实记失败" else "直接走云端"))
        } else if (action == "off") {
            /* ★★★ 3.26.183/188（用户定案「熄火一律换关空调」）：卡片/锁屏熄火**不走蓝牙 0x09**。
               与主页 WebBridge.cmd 同口径：熄火一律走云端（CloudRoute → BydLocal），
               云端只会发关空调（CLOSEAIR）等车端自动下电，不下发熄火指令。
               蓝牙 0x09 是车机本地真熄火码，绕开关空调口径，两条链行为分裂。 */
            AppLog.add("$trigger$name → 熄火=关空调（云端）→ 跳过蓝牙直发")
        } else if (mac.isNotEmpty() && keyOk && bleLive) {
            val code = bleCode
            /* ★ 3.22.01：**动作前**车况快照 —— 后台复核要用它和动作后对比。
               拿不到（15 分钟没上报）就明确"本次不复核"，绝不拿空值瞎判。 */
            val beforeOff = try { CarStateGate.engineOffMemo() } catch (_: Throwable) { null }
            BydNativeBtBridge.dumpCodesOnce("卡片控车 action=$action")
            AppLog.add("$trigger$name → 蓝牙码 0x%02x".format(code))
            /* ★ 3.24.42（用户 2026-11-19「认证成没成功，我们自己不知道吗？等认证成功之后再发」）：
               **只有用户亲手点的那一下**才按认证状态等（LIVE=成功立刻发；认证判死才放弃）。
               自动解锁 / 联动链 / 门把手仍用原来的 6 秒口径 —— 它们等不到就该立刻转云端。 */
            val awaitAuth = trigger == "桌面小组件" || trigger == "锁屏卡" || trigger.startsWith("手动")
            val r = try {
                // ★★★ 3.20.41（用户 2026-10-28「蓝牙不等回执 只发送」）：复用活连接时**只写帧**。
                //   原来这 8 秒回执除了拖住 UI/`actionBusy`、把 `cmdBusy` 占满，
                //   什么也没换来 —— 车机对幂等动作常常压根不回，等满 8 秒照样得判"不知道"。
                //   现在判据 = 帧有没有交给蓝牙栈。
                // ★★★ 3.20.42：写帧失败也**不再新建连接**，交给同一条长连接重连后补发
                //   （3.16.77 的「新建连接重发」整条退役 —— 那是车机双连接互踢的根源）。
                //   ⚠ `noteBlePower` 的失败计数因此只在**真的没发出去**时才累加 ——
                //     否则"发出即成功"会让 0x02/0x09 的自动学习永远学不到"本车不支持"
                //     （那个判定依赖"发了但没回"，见 BleRuntime）。
                if (directLive) {
                    val first = BleDirectSession.sendCommandNoWait(code)
                    if (first.isFailure) {
                        // ★★★ 3.20.42：不再"新建连接重发" —— 交给 executeSignedCommand 等同一条
                        //   长连接重连后补发。车机只允许一条 BLE 连接，另开一条只会互踢。
                        AppLog.add("$trigger$name → 写帧失败（${first.exceptionOrNull()?.message ?: "未知"}）→ 等长连接重连后补发（不新建连接）")
                        BydBleSignClient.getInstance(app).executeSignedCommand(mac, code, awaitAuth = awaitAuth)
                    } else first.map { "已发出（不等回执）" }
                } else BydBleSignClient.getInstance(app).executeSignedCommand(mac, code, awaitAuth = awaitAuth)
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val via = if (directLive) "蓝牙直连" else "蓝牙直控"
            val ok = r.isSuccess && r.getOrNull()?.isNotBlank() == true
            val d = r.getOrNull() ?: FriendlyError.fromException(r.exceptionOrNull())
            if (ok) {
                AppLog.add("$trigger$name → $via 成功")
                if (action == "start") noteSelfStart()   // 15/18：帧真发出才占硬沿排除窗
                noteBlePower(app, action, true)   // 3.20.32：成功一次 ⇒ 清失败计数（并撤销不支持判定）
                val logTs = System.currentTimeMillis()
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = logTs, action = action, cn = name,
                    via = via, ok = true, detail = d,
                    costMs = logTs - t0,
                    trigger = trigger, rssi = 0, phone = phoneSt))
                /* ★★★ 3.22.01（用户「手动指令复核吧，你做的这个逻辑太乱了」）：
                   **一条指令只落一行**。发出时先记成功（帧确实交给蓝牙栈了），
                   然后后台复核 2.5 秒后的车况：手动 start/off 若状态没翻过去，
                   就把**这一条**改判成「未生效」—— 不新增记录、不加中间态。
                   复核判据用动作前后同一个 `engineOff` 记忆，不另造一套。 */
                if (trigger == "手动" && via.startsWith("蓝牙") && (action == "start" || action == "off")) {
                    scheduleVerify(app, action, name, logTs, beforeOff)
                }
                ActionFeedback.report(app, action, true, via, d)
                refreshStateAfterAction(action, app)
                return
            }
            bleWhy = d
            // 3.20.32：蓝牙**真的发了**但没回执 ⇒ 才算一次失败（跳过蓝牙不算，见下面 else 分支）
            noteBlePower(app, action, false)
            AppLog.add("$trigger$name → $via 失败：$d，转云端兜底")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = action, cn = name,
                via = "$via·失败", ok = false, detail = d,
                costMs = System.currentTimeMillis() - t0,
                trigger = trigger, rssi = 0, phone = phoneSt))
        } else {
            AppLog.add("$trigger$name → 蓝牙不可用（" +
                (when {
                    mac.isEmpty() -> "未发现车钥匙"
                    !keyOk -> "钥匙未授权"
                    else -> "车机蓝牙链路未连接（人车不在同一范围），跳过蓝牙直走云端"
                }) + "）")
            // ⚠ 跳过蓝牙 ≠ 蓝牙失败：bleWhy 保持空，台账 via 仍显示「云端」，
            //   云端失败文案里也不混入蓝牙原因（蓝牙根本没试，谈不上失败）。
        }

        // ★★★ 3.20.35（用户 2026-10-27）：「拉门」这个功能**只走它自己选的那条通道**。
        //   `noCloudFallback=true` ⇒ 走到这里（蓝牙没成功、或压根没有蓝牙通道）就到终点：
        //   如实记失败，**一步云端都不发** —— 不看 `pwrUnsup`、不看云端凭据有没有。
        //   ⚠ 只有 DoorStartWatcher 在「蓝牙车况」模式下传这个参数，首页按钮/锁屏卡/通知/语音
        //     全都还在走 3.20.32 的「蓝牙 → 云端兜底」，两套逻辑互不影响。
        if (noCloudFallback && !forceCloud) {
            if (bleWhy.isBlank()) {
                val why = if (bleCode == null) "无蓝牙指令码（so 未就绪），只走蓝牙模式下无法发送"
                          else "蓝牙链路未就绪（人车不在范围内 / 钥匙未授权），只走蓝牙，未发云端"
                AppLog.add("$trigger$name → $why")
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action, cn = name,
                    via = "蓝牙", ok = false, detail = why,
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trigger, rssi = 0, phone = phoneSt))
                ActionFeedback.report(app, action, false, "蓝牙", why)
            } else {
                AppLog.add("$trigger$name → 只走蓝牙（拉门设置选「蓝牙车况」，不允许转云端），蓝牙已失败：$bleWhy")
            }
            return
        }

        // ★★★ 3.20.27（用户 2026-10-27）：`bleOnly` = 「上电」这条路的终点。
        //   走到这里说明蓝牙没成功（成功的话上面早就 return 了）。只在蓝牙**根本没发出去**
        //   （未连接 / 钥匙未就绪）时补一条失败台账 —— 蓝牙发了但失败的情况上面已经记过了，
        //   不重复记。云端一步都不走：拉门时人在车边，云端 2~3 秒且要过风控队列，没有意义。
        // ★ 3.20.32：`pwrUnsup` ⇒ 即使调用方要求「只走蓝牙」也放行到云端 —— 自学习的结论就是
        //   「本车压根不支持蓝牙启动」，再死守只走蓝牙只会必然失败。日志上面已写明原因。
        if (bleOnly && !pwrUnsup && !forceCloud) {
            if (bleWhy.isBlank()) {
                val why = "蓝牙链路未就绪（人车不在范围内 / 钥匙未授权），上电只走蓝牙，未发云端"
                AppLog.add("$trigger$name → $why")
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action, cn = name,
                    via = "蓝牙", ok = false, detail = why,
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trigger, rssi = 0, phone = phoneSt))
                ActionFeedback.report(app, action, false, "蓝牙", why)
            } else {
                AppLog.add("$trigger$name → 只走蓝牙（不做云端兜底），蓝牙已失败：$bleWhy")
            }
            return
        }

        // ── 3) 云端兜底（配了服务器 ⇒ 由服务器下发） ──
        // ★ 3.24.36：ac_on 按首页空调预设组参数（AirPreset）—— 卡片智能空调 /
        //   拉门上电·解锁上电云端源开空调不再回落云端默认 22℃；没同步过时仍是空参数（行为不变）。
        CloudCmdQueue.submit(action, com.qinl.car.pub.AirPreset.args(action, app), object : CloudCmdQueue.Callback {
            override fun onQueued(id: Int, ahead: Int) {
                if (ahead > 0) AppLog.add("$trigger$name 已排队（前面还有 $ahead 条）")
            }

            override fun onRunning(id: Int) {
                AppLog.add("$trigger$name 开始下发")
            }

            override fun onDone(
                id: Int, ok: Boolean, note: String, detail: String,
                cancelled: Boolean, costMs: Long
            ) {
                val cloudD = when {
                    cancelled -> CloudCmdQueue.CANCEL_TEXT
                    detail.isNotBlank() -> detail
                    note.isNotBlank() -> "$note（${costMs}ms）"
                    ok -> "已下发云端（${costMs}ms）"
                    else -> "未执行"
                }
                val d = if (!ok && !cancelled && bleWhy.isNotBlank())
                    "蓝牙：$bleWhy ｜ 云端：$cloudD" else cloudD
                AppLog.add("$trigger$name → ${if (ok && !cancelled) "成功" else "失败"}：$d")
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action, cn = name,
                    via = if (bleWhy.isNotBlank()) "蓝牙失败→云端" else "云端",
                    ok = ok && !cancelled, uncertain = false, detail = d,
                    costMs = if (costMs > 0) costMs else System.currentTimeMillis() - t0,
                    trigger = trigger, rssi = 0, phone = phoneSt))
                ActionFeedback.report(app, action, ok && !cancelled, "云端", d)
                if (ok && !cancelled) {
                    if (action == "start") noteSelfStart()   // 15/18：云端真受理才占硬沿排除窗
                    refreshStateAfterAction(action, app)
                }
            }
        }, guarded = false)   // 锁屏 = 用户主动点击 ⇒ 不受「靠近自动」那套风控保护
    }

    /**
     * ★★★ 3.20.32（用户 2026-10-27）：「自学习 首页启动获取到三次连续 0x02 失败后以后强制走云端。
     *   熄火也一样」。
     *
     * 只记**走蓝牙那条腿**的真实结果 —— 云端成败不参与学习（云端本来就会成功，学不到车机认不认 0x02）。
     * 也只记「帧发出去了但没回执」，链路未就绪（人车不在范围 / 钥匙未授权）不算：
     * 那是人不在车边，不是车机不认码。
     */
    private fun noteBlePower(app: Context, action: String, ok: Boolean) {
        try {
            when (action) {
                "start" -> BleRuntime.noteBleStartResult(app, ok)
                "off" -> BleRuntime.noteBleOffResult(app, ok)
            }
        } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.20.4（用户 2026-10-25）：「中间的播放和暂停按一次后要**调用云端车况、
     *   ���新按钮状态**，不然会重复操作」。
     *
     * 事故形态：锁屏媒体卡片没有界面，按了解锁/锁车之后卡片上**一个字都不变** ——
     *   用户看不出到底成没成，只能再点一次，于是同一动作发两遍（还可能把刚开的锁又锁上）。
     *
     * 修复分两步，先快后准：
     *   ① **乐观更新**（毫秒级）：[CarStateGate.markLocal] 只改这个动作必然导致的那个键，
     *      立刻刷新通知 ⇒ 媒体卡标题当场从「已锁车」变「未锁车」；
     *   ② **云端真值校正**（2~3 秒）：拉一次 `WatchCloud.brief()`，成功就覆盖写入
     *      [CarStateGate] 再刷一次；拉不到（未登录/网络差）就**保留 ① 的值**，
     *      不清零、不回退 —— 停在旧状态才是用户重复操作的根源。
     */
    private fun refreshStateAfterAction(action: String, ctx: android.content.Context? = null) {
        /* ★ 3.26.152：解锁确实发出去了 ⇒ 补「解锁上电」的发送时机。
           小部件 / 锁屏卡 / 通知走本执行器，以前这条路从不调 onUnlockSent，
           开了「解锁即上电」也不会发（只在 WebBridge / 自动解锁两处有）。
           内部自带开关判断与 5 秒防抖，非「解锁上电」模式是空转。 */
        if (action == ACTION_UNLOCK) {
            val c = ctx ?: QinlApp.appContext
            if (c != null) {
                try { DoorStartWatcher.onUnlockSent(c, "解锁（执行器）") } catch (_: Throwable) {}
            }
        }
        // ① 先本地改，让卡片立刻有反馈
        try {
            CarStateGate.markLocal(action)
            BleScanService.requestNotifyRefresh()
        } catch (_: Throwable) {}
        /* ★★★ 3.23.30：把「这次动作让车锁变成什么」写进 MicroSwitchGate。
           这台车机 0x3D 只在状态变化时推、查询也不回，所以「等一帧」经常等不到；
           而我们自己的动作是**已知事实**。磁力手势靠它定方向（锁着→解 / 开着→锁）。 */
        try {
            when (action) {
                "lock" -> com.qinl.car.pub.MicroSwitchGate.noteSelfAction(true, "本机锁车成功")
                "unlock" -> com.qinl.car.pub.MicroSwitchGate.noteSelfAction(false, "本机解锁成功")
            }
        } catch (_: Throwable) {}
        // ② 再拉云端校正
        scope.launch {
            try {
                val fresh = withTimeoutOrNull(8_000L) {
                    /* ★ 3.26.132：账户优先（原来写死扫码域，账户用户恒失败） */
                    com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
                } ?: return@launch
                if (fresh.isEmpty() || fresh["stale"] == true) return@launch
                // ★ 3.24.64：mapToJson 保数组类型（见 BleBriefSink 注释）
                val jo = com.qinl.car.pub.BleBriefSink.mapToJson(fresh)
                CarStateGate.record(jo.toString(), System.currentTimeMillis())
                /* ★★★ 3.22.13（用户「每次获取到车况 云端有效车况 蓝牙车况 都同步更新到桌面卡片」）：
                   这里拿到的是**云端有效车况**，以前只写 CarStateGate + 刷通知 ——
                   锁屏媒体卡片变了，桌面小组件读的 `last_brief` 一个字没动，还是控车前的状态。
                   现在统一走 BleBriefSink.publishCloud：落盘（含 30 秒内蓝牙动作态覆盖）
                   + 桌面卡片 + 通知，一次做完。 */
                try { com.qinl.car.pub.BleBriefSink.publishCloud(ctx ?: com.qinl.car.pub.QinlApp.appContext, jo) } catch (_: Throwable) {}
                AppLog.add("卡片状态已刷新（$action）：锁车=${fresh["locked"]} 尾箱=${fresh["trunk_open"]}")
                BleScanService.requestNotifyRefresh()
            } catch (_: Throwable) {}
        }
    }
}
