package com.qinl.car.pub

/* ★ 3.25.05：「点亮前现拉云端」要用协程 —— `launch` 是 CoroutineScope 的扩展函数，
   必须 import 才解析得到（写 `kotlinx.coroutines.launch` 全限定名也照样不行）。 */
import kotlinx.coroutines.launch

/**
 * ★★★ 3.24.90：**遥控通道微动解锁**（把测试台 3.24.50-mon 定案的那套搬进正式版）。
 *
 * 依据文档：`_work/qinl-car-obd/docs/微动解锁-指令白名单.md`（v1，commit 3964bc6）。
 *
 * ## 为什么需要这条通道（和 MicroSwitchGate 不是一回事）
 * ★ 3.24.91 起「0x3D 成对帧」那条通道已删除（用户「微动 0x3d 删 没用了」），
 * 微动**只剩这一条**：
 *
 *   · 遥控通道点亮后按微动：车机先推一条 `A5 5A 23`（事件帧），随后 **1 秒内**
 *     主动掐断 BLE（`status=19`，对端终止）。这个组合是微动最硬的指纹。
 *     ⚠ 掐链意味着"这一秒内发的任何蓝牙指令都发不出去" ⇒ 解锁只能走云端。
 *
 *   · 遥控通道没点亮时按微动：车机不发 0x3D 之外的任何东西（003844 实测两条 0x3D）。
 *     那条路不再补解锁 —— 人拉门把手车自己会解，App 再补一脚本来就是多事。
 *
 * ## 判定四条（缺一不解锁）
 *   ① `status == 19` —— 对端主动终止，不是 8（超时/走远）；
 *   ② 断链前 **3 秒内**见过 `A5 5A 23`（实测间隔 0~1 秒，留 3 秒余量）；
 *   ③ 断开前 RSSI **严格大于 -85 dBm** —— 人得确实贴在车边；
 *   ④ 距上次微动解锁 **超过 8 秒** —— 同一次按压只算一次。
 *
 * 前三条任一不满足 ⇒ 判为「非微动断链」，绝不解锁。
 *
 * ## ★★★ 3.24.94：这台车根本不发 0x23 —— 微动的回执是「掐链」本身
 *
 * 三份真车诊断（2026-11-22 09:27 / 09:40 / 10:09）逐帧核对，铁的事实：
 *   · `A5 5A 23` 一帧都没有（RAW 是全量打印，不是抽样）；
 *   · 断链码 28 次里 27 次是 **0**、1 次 133，**从来没有 19**；
 *   · 按下把手那一秒，车机**一个字节都不发**，直接掐链；掐链前 23 秒纯静默；
 *   · 人贴着车站 40 秒（-38~-61 晃动）**一次都不掐**；只要按一下，立刻就掐。
 * 用户 2026-11-22 确认：「断链一次 = 按一下，一一对应」。
 *
 * ⇒ 判据改成：**通道已点亮 + 断链 + 断前信号够强 + 车况是「熄火且已锁」**。
 *   `0x23 + status=19` 那条旧指纹保留（别的车型/测试台可能真发），不冲突。
 *
 * ## 非微动断链 → 补点亮（用户 2026-11-22 新增）
 * 遥控通道的"点亮"状态绑在**认证会话**上：会话断了，通道就没了。
 * 所以只要是认证后的非微动断链（模块重启 / 别的钥匙抢占 / 0x23 没抓全），
 * 重连成功后**立刻**补发一次左转把通道重新点亮，不等车况判据 —— 这是恢复，不是新开。
 * 限制：只有断链前**确实点亮过**才补，避免把"压根没进过遥控"的连接也点亮。
 *
 * ## 允许下发的指令只有三条（白名单，别扩）
 *   · 左转 `0x10` —— 点亮遥控通道（单发一次，车不动；遥控行驶要按住才走）
 *   · 退出通道 `0x43` —— 解锁完成后收尾
 *   · 云端 `unlock` —— 解锁本身（BLE 已被车机掐断，只能走云端）
 *
 * ⚠ 禁止清单见文档第 5 节：前进/后退/右转/急停/进通道/功能开启/设备就绪 一律不发。
 *
 * ## ★★★ 3.25.08（2026-11-22「核对版」，用户「出包发聊天窗口，别发布」）
 *
 * 两份真车诊断 + 官方 9.18.1 报告对完，结论：**3.25.06 不是阈值问题，是判据从没被满足。**
 *
 *   · PLATE_0003（DK）：点亮 5 次、4 次拿到车机 `0x40 result=1`；但 15 次断链
 *     **全部是「未认证掉线」**（连接都没建成）⇒ `onDrop` 第一句 `if (!wasLive) return` 全丢。
 *     断链码 0×24 / 133×11 / 147×7 → **19 一次都没有**。
 *   · PLATE_0030（legacy）：唯一一次「亮着被掐」是 `status=8`、-77dBm，不在 `{0,19}` 里，
 *     被判「非微动」还吃了 5 分钟封禁。
 *   · 两包合计 40 分钟：`0x23` 0 帧、`0x25` 0 帧、`0x27/0x28/0x36/0x37` **0 帧**。
 *
 * 三个动作（**都不改判定口径，先核对**）：
 *   ① 保持期起点跟着通道一起清（[onDrop] 清、[tick] 点亮那拍写），修「亮起同一秒被判 2 分钟到期」；
 *   ② 服务重建后 6 秒内、且 45 秒内刚点亮过 ⇒ 不重复发 0x40（车机不理 + 掉链）；
 *   ③ 点亮后任何断链都落一条 `[微动·核对]`（断链码/耗时/RSSI/0x23/RPA帧/车况/抑制/判定结果），
 *      并把 `0x28` 的 **p[14]**（官方口径 = smallSwitchState 微动按下态）一起抄下来。
 *
 * 为什么不直接把 `8` 加进 [DROP_STATUS_OK]：那两次 `status=8` 分不清是「人按了微动」
 * 还是「车机等不到下一步握手自己超时」。没有样本就放宽 = 拿误解锁换手感。
 * 官方报告 §1.5B 给了权威路：`0x28` p[14] 直接就是「按了没」，但车机只在手机
 * **每 2 秒主动请求**时才回（`REQ_PERIOD_STATES=2`）。这一版先把「到底有没有帧」验出来。
 */
object MicroRemoteGate {

    // ══════════════════════════════════════════════════════════════════════
    // 判定参数（判定类阈值一律写死，不进设置界面）
    // ══════════════════════════════════════════════════════════════════════

    /** 断链前多久内见过 0x23 才算微动。实测 0~1 秒，3 秒是余量。 */
    private const val MIC23_WINDOW_MS = 3_000L

    /** 同一次按压的去重窗口：8 秒内只解一次。 */
    private const val DEDUP_MS = 8_000L

    /**
     * 信号门槛：**严格大于**它。
     * 用户 2026-11-22 定案 `-85`（比测试台的 -75 宽 —— 测试台现场 RSSI 全在 -52~-58，
     * 正式版要照顾手机放兜里、隔着车门的情况）。
     */
    const val RSSI_MIN = -85

    /**
     * ★★★ 3.24.94：**「掐链式微动」的信号门槛** —— 断链前 RSSI 必须 ≥ 它。
     *
     * 默认 **-55**（用户 2026-11-22 要求「微动的信号一直要能设置」⇒ 已进设置页
     * `micro.rssiMin`，这里只是默认值与兜底）。
     *
     * 数据（三份真车诊断 28 次断链）：
     *   · 贴车边按压 20 次：-34 ~ -45；
     *   · 走开中 2 次：-65 / -72；
     *   · 走远 6 次：-92 ~ -103。
     * 取 **-55**：比按压最低值（-45）留 10dB 余量，又把 -65/-72 及以上全部挡住。
     *
     * ⚠ 设置页允许往下调（-70），但那是"人在走开"的区间，误判成解锁是真事故 ——
     *   文案里已经写明，日志里也会记下当次门槛值，方便回看。
     */
    private const val RSSI_DROP_MIN_DEF = -55

    /**
     * 设置页可调（`micro.rssiMin`）。
     * 只接受 -95 ~ -30 这个区间；填 0、填正数、留空、填超出范围 ⇒ **一律按默认 -55**，
     * 免得一次手滑把整条微动链废掉（-30 等于永远不触发，-95 等于谁都触发）。
     */
    private fun rssiDropMin(): Int = try {
        val v = AdvancedConfig.int("micro.rssiMin")
        if (v in -95..-30) v else RSSI_DROP_MIN_DEF
    } catch (_: Throwable) {
        RSSI_DROP_MIN_DEF
    }

    /**
     * ★★★ 3.25.02：「通道已点亮」的退出迟滞。
     *
     * 进通道线 = `micro.rssiMin`；**退出线 = 进通道线 - 15dB**。
     * 中间这段是死区，防止人站在门槛上下抖动时反复点亮 —— 每点亮一次车就「嘀」一声，
     * 反复响比没反应更像故障。
     */
    private const val CH_LOST_HYSTERESIS_DB = 15

    /**
     * ★★★ 3.24.94：认哪些断链码。
     *
     * `0` = 对端干净断开（**这台车机掐链就是这个**，27/28 次）；
     * `19` = 对端主动终止（测试台口径，留着兼容）。
     * 不收 `8`（超时/走远）、不收 `133`（GATT 错误）—— 那两个跟把手无关。
     */
    private val DROP_STATUS_OK = intArrayOf(0, 19)

    /** 解锁成功后静默：这段时间不重新点亮，避免刚解完又点亮一轮。 */
    private const val MUTE_AFTER_UNLOCK_MS = 120_000L

    /** 认证成功稳定多久才做首次车况判据（云端判据要 5~8 秒，这里只等链路稳）。 */
    private const val LIVE_STABLE_MS = 1_200L

    /** 退出通道的补发间隔与总放弃时限。 */
    private const val EXIT_RETRY_MS = 600L
    private const val EXIT_GIVEUP_MS = 60_000L

    /** 点亮失败后的重试间隔（链路抖动时别每 500ms 打一枪）。 */
    private const val LIGHT_RETRY_MS = 3_000L

    /**
     * ★ 3.26.10：点亮时信号低于它就在日志里警告。
     * 取 -70 —— 用户自己实测的口径：「贴车边 -34~-45；隔一扇车门 -55~-70；走出几米 -90 以下」。
     * -70 以外就是「人不在车边」，车机大概率不回 0x40 回执（diag 18:35:23 就是 -81）。
     */
    private const val WEAK_LIGHT_WARN_DB = -70

    /**
     * ★★★ 3.25.08：**服务重建后的「别急着重发 0x40」窄门。**
     *
     * 现场（PLATE_0030 / 3.25.06，2026-11-22 19:59）：
     *   19:59:47 点亮 → 车机回执 `0x40 result=1`（通道建好了）
     *   19:59:52 服务重建（日志记「用户主动关闭」）
     *   19:59:59 服务一起来又点亮一次 → **这次车机不回执**
     *   20:00:08 ATT 保活读被拒（133）→ 断链 status=8
     *
     * 车机的遥控通道状态并不严格跟着 BLE 连接走：链路断了，它那边可能还停在
     * 「已进遥控」态，再来一个 0x40 就是重复命令，它不理，随后整条链路被它丢掉。
     *
     * ⇒ 只在这一个很窄的窗口里拦：**刚重建完 [REBUILD_SETTLE_MS] 内**，
     *   且**上一次成功点亮还在 [REPEAT_LIGHT_GUARD_MS] 以内** ⇒ 不新开一轮。
     *   正常「走开再走回来」不受影响（那时早就超过 6 秒），
     *   [needRelight]（真断链后的补点亮）也不走这道门。
     */
    private const val REBUILD_SETTLE_MS = 6_000L
    private const val REPEAT_LIGHT_GUARD_MS = 45_000L

    /**
     * ★★★ 3.25.04：**「点亮完就被车机掐链」= 它不接受，必须停手。**
     *
     * 判定窗口：点亮后这么久之内断链，且这次断链判不成微动 ⇒ 认定为车机拒绝。
     * 现场（PLATE_0028）是点亮后 6 秒断链（status=8），完全落在窗口内。
     */
    private const val LIGHT_REJECT_WINDOW_MS = 45_000L

    /**
     * ★★★ 3.25.04：被拒绝后的静默时长。
     *
     * 为什么必须有这条：车况判据在「车机不推 0x3D + 云端没刷新」时判不出熄火，
     * 按原设计要放行；放行就会在**行驶中**发方向码，车机一路弹「遥控驾驶暂停使用」。
     * 车况靠不住的时候，只能靠「车机自己的反应」当判据 —— 它掐链就是拒绝。
     *
     * 5 分钟：足够覆盖一次红绿灯/一段路况，又不会把「停车后回来」的正常微动拖没
     * （停车到人走回来通常早超过 5 分钟）。
     */
    private const val LIGHT_REJECT_BAN_MS = 5 * 60_000L

    /* ★★★ 3.26.79（用户 2026-11-26「把用车速判定的前置条件全部取消」）：
       `MICRO_SPEED_MAX_KMH`（3.26.01 定的「车速<1 才进通道」）已删除 ——
       云端车速带行程残值，误拦远多于真拦。微动的「车在不在跑」改由
       0x28 未启动 / 0x23·0x32·0x36 电源挡位 / 0x3D·云端熄火记忆三条实时源保证。 */

    /**
     * ★★★ 3.25.06（用户 2026-11-22 定案）：「**遥控通道只保持 2 分钟**」。
     *
     * 为什么必须有这条：通道只要开着，车机就一直处于「遥控待命」，
     * 人走开了也没人收尾 —— 一直挂着既费电，又让后面每次靠近都判不准
     * （车机那边的通道状态和 App 的 `armed` 会越飘越远）。
     *
     * 到期动作：发 0x43 退出 + `armed=false` + [noReArmUntilDrop]=true
     * （**人还在车边也不许原地再点一次**，否则就是无限循环亮着、每 2 分钟响一声）。
     * 只有信号跌出通道范围（人真的走开）才允许下一轮重新点亮。
     */
    private const val CHANNEL_HOLD_MS = 120_000L

    /** 蓝牙补发解锁的总时限：重连最长要 50 秒，给 120 秒余量。 */
    private const val BLE_UNLOCK_GIVEUP_MS = 120_000L

    /** ★ 3.26.13：点亮后这段时间内的 0x23 视为「自家指令回响」（见 [noteFrame23]）。 */
    private const val SELF_ECHO_MS = 3_000L

    /** ★ 3.26.16：微动去重（同一帧的重复回调）。比原来的 8 秒短得多 —— 用户要「抓到就发」。 */
    private const val MICRO_DEDUP_MS = 2_000L

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.32（用户 2026-11-24「**方案只保留 0x10 和 0x28 其余删除**」）

         方案 1 = 0x28：被动。等车况帧 0x28 从「未就绪」跳到真实值（车被碰醒）→ 蓝牙发码。
                        不发任何方向码，不需要信号门槛。
         方案 2 = 0x10：主动。发一次左转 0x10 让车机进遥控等待态，之后按把手才会在
                        0x23 里报「微动=01」→ 蓝牙发码。需要信号进门槛。

        方案 3（官方 12B 应答）已整条删除 —— 本车机实测拒绝，且 3.26.07 那套应答
        会让链路掉进重认证。
        ══════════════════════════════════════════════════════════════════════ */
    /* ★★★ 3.26.56（用户 2026-11-25「回退到没有改动0x10的版本 就是发空帧这个方案作废了」）：
       3.26.54 把方案二点亮帧换成自造明文 12B 的实验作废回退 —— 双端实测
       （diag-082846 空帧 14 发 0 回执 0 反应；鸿蒙对照同样静默丢弃）证明
       车机根本不收明文裸帧。点亮帧恢复 **密封 0x10**（so 出码 → buildCtrlFrame
       20B），链路其余不变；熄火态报警（双闪+鸣笛）是点亮的物理回执，照旧。 */
    const val MODE_SUB_WAKE = 1
    const val MODE_SUB_TURN = 2

    /** 当前方案。★ 3.26.40 默认/非法值一律回落 1（0x28 被动，车不响）——与前端默认对齐。 */
    fun microMode(): Int = try {
        val v = AdvancedConfig.int("micro.mode")
        if (v in MODE_SUB_WAKE..MODE_SUB_TURN) v else MODE_SUB_WAKE
    } catch (_: Throwable) {
        MODE_SUB_WAKE
    }

    /**
     * ★★★ 3.26.203：旧标记迁移。
     *
     * 旧版（≤3.26.202）语义是「=1 即判死」且把方案强行切到 0x28；新版语义 =1 只是
     * 「0x10 直发被拒，改两步点亮」。所以升级后第一次进通道时，凡标记 =1 但方案还卡在
     * 0x28 的车，自动把方案切回 0x10，让两步流程真正跑起来（QL-20261211-016 那台车）。
     * 两步再被拒 ⇒ markTurnUnsupported 走第二级写 2 判死。
     */
    fun migrateTurnUnsupported() {
        if (turnUnsupported() == 1 && microMode() == MODE_SUB_WAKE) {
            try { AdvancedConfig.set("micro.mode", MODE_SUB_TURN.toString()) } catch (_: Throwable) {}
            AppLog.add(
                "[微动·遥控] ↺ 旧标记「0x10直发被拒」→ 方案已从 0x28 切回 0x10，" +
                    "本轮起走两步点亮（先 0x40 进入遥控通道，再 0x10）"
            )
        }
    }

    /**
     * ★★★ 3.26.63（用户 2026-11-25「微动功能再做个两个单选框 云端发送 蓝牙发送
     *   默认蓝牙 选哪个就直接用哪个」）：**解锁指令的发送通道二选一。**
     *
     * 为什么给这个选择：微动确认（车机报「微动=01」/ 掐链）之后，指令要从手机发出去 ——
     * 蓝牙通道受连接质量摆布：车身遮挡时读数 -90~-95dBm、写帧慢、断链重连要几秒，
     * 用户站在车边拉把手车没反应（「罚站」）。云端通道（比亚迪云）不依赖蓝牙写帧，
     * 只要手机有网就能发 —— 罚站问题在选云端的用户身上直接消失。
     *
     * 口径：
     *   · **只选发送通道，判定照旧** —— 微动确认、方向判定（锁着开/开着锁）、
     *     车况闸、去重、静默期全部不变；点亮通道（0x10/0x28 方案）也照旧走蓝牙
     *     （那是收帧的前提，不是指令本身）。
     *   · **选哪个就用哪个，不混合** —— 云端模式下蓝牙 0x05/0x07 一帧不发，
     *     蓝牙模式下也不设云端兜底（3.26.16 口径不变）。
     *   · 默认 **1 = 蓝牙**（与原行为一致，不改变存量用户体感）。
     */
    const val CH_BLE = 1
    const val CH_CLOUD = 2

    fun sendChannel(): Int = try {
        val v = AdvancedConfig.int("micro.sendChannel")
        if (v == CH_BLE || v == CH_CLOUD) v else CH_BLE
    } catch (_: Throwable) {
        CH_BLE
    }

    /**
     * ★★★ 3.26.32（用户「车机拒绝退避这个 **连续两次** 直接在微动下面红字标注
     *   **用 0x28 方案 不支持 0x10 不允许这种车用 0x10**」）
     *
     * 连续两次「点亮后 45 秒内被车机掐链」⇒ 这台车不接受 0x10 直发。
     *
     * ★★★ 3.26.203（QL-20261211-016 微动开关无效，用户「先发一次进入遥控通道，
     *   然后再发送 0x10，有可能能行」）：改成**两级阶梯**，不再一步判死：
     *   · 0 = 正常（只发 0x10，秦L 口径，3.26.32 定案不变）；
     *   · 1 = 0x10 直发被拒（连续两次掐链）→ **不判死**，点亮改两步：
     *     先发 0x40（getCtrlCodeStartTcpEnter 进入遥控通道 / 拉起 RPA TCP），
     *     180ms 后再发 0x10（两步序列 = 3.26.31 被删的现成实现，真车验证过）；
     *   · 2 = 两步点亮仍连续两次被掐 → 判死，切 0x28 方案、一颗方向码都不发。
     */
    fun turnUnsupported(): Int = try {
        AdvancedConfig.int("micro.turnUnsupported")
    } catch (_: Throwable) {
        0
    }

    private var rejectStreak = 0

    private fun markTurnUnsupported(now: Long) {
        rejectStreak = 0
        val cur = try { AdvancedConfig.int("micro.turnUnsupported") } catch (_: Throwable) { 0 }
        if (cur < 1) {
            /* 第一级：直发被拒 → 下轮起两步点亮，方案留在 0x10。 */
            try { AdvancedConfig.set("micro.turnUnsupported", "1") } catch (_: Throwable) {}
            AppLog.add(
                "[微动·遥控] ⛔ 连续两次 0x10 直发即被车机掐链 → 这台车改用两步点亮：" +
                    "先发 0x40 进入遥控通道，再发 0x10（下轮靠近生效）"
            )
        } else {
            /* 第二级：两步仍被拒 → 判死切 0x28（3.26.32 原判死口径）。 */
            try { AdvancedConfig.set("micro.turnUnsupported", "2") } catch (_: Throwable) {}
            try { AdvancedConfig.set("micro.mode", MODE_SUB_WAKE.toString()) } catch (_: Throwable) {}
            AppLog.add(
                "[微动·遥控] ⛔ 两步点亮（0x40 进入遥控通道 + 0x10）仍连续两次被掐 → " +
                    "判定这台车不支持 0x10，已自动切到 0x28 方案（之后不再发任何方向码）"
            )
        }
    }

    /**
     * ★★★ 3.26.01：**通道保持期间刷新车况的间隔。**
     *
     * 为什么必须有：点亮前现拉的那份 brief 只有 20 秒新鲜窗（`CarStateGate.FRESH_MS`），
     * 而通道要挂 2 分钟。不刷新的话，20 秒后 `speedFresh()` / `engineOffCloudMemo()`
     * 全部返回 null ⇒ 巡检变成"判不出"。而「车况一变就强制关闭」这条又要求能判出"变了"。
     * 30 秒一拉：2 分钟里拉 4 次，既能发现"车启动了"，又不会把云端打出请求风暴。
     *
     * ⚠ 拉取失败**不影响**通道（[pullBeforeLight] 只是记账）；真正拆通道的仍然是
     *   明确的「车速 ≥ 1 / 未熄火 / 没锁」三种结论。
     */
    private const val ARMED_REFRESH_MS = 30_000L

    /**
     * ★★★ 3.25.05（用户 2026-11-22「在发送左转的时候 必须要拉一次」）：
     * **点亮遥控通道（发左转 0x10）之前，必须现拉一次云端车况。**
     *
     * 为什么非拉不可：行驶中弹「遥控驾驶暂停使用」那次（PLATE_0028 / 3.24.93），
     * 点亮那一刻 `engineOffCloudMemo` 是空的 —— 云端上一次 brief 已经是几分钟前，
     * 里面根本没有 `speed`；车机又不推 0x3D。没有实时判据就只能盲发，
     * 车机每收到一次方向码就弹一次报警，断链重连后又点，一路循环。
     *
     * 超时 **3 秒**（不是 8 秒）：这是用户站在车边等那一声「嘀」的时间，
     * 超过 3 秒体感就是「按了没反应」。拉不到按判不出处理（放行），
     * 因为拦死会让「车机不推 0x3D + 网络差」的用户整条微动全废。
     */
    private const val PULL_TIMEOUT_MS = 3_000L

    /**
     * 一次现拉的有效期：这么久之内不重复拉。
     *
     * 只要 ≥ 拉取耗时 + 一拍即可（防 500ms 循环里重复打网络）；
     * 点亮成功后 [markLightResult] 会把 `pullAt` 清零，**下一次点亮必定重新拉**。
     */
    private const val PULL_VALID_MS = 4_000L

    // ══════════════════════════════════════════════════════════════════════
    // 对外契约
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 业务层（BleScanService）注册：判定为微动时回调。
     *
     * ★★★ 3.26.18：**加第二个回调 [onMicroBleNow]** —— 用户 2026-11-23
     * 「微动按完之后解锁要立马发。不要有延迟，不然它会断掉，导致车辆拿不到解锁信号」。
     *
     * 原来判定完只置 `pendingBleUnlock`，真正的下发要等 500ms 采样巡检走到
     * [tick] 才返回 [Act.BLE_UNLOCK] —— 最多白等半秒，而车机掐链只给 ~180ms。
     * 现在在**收到 0x23 的那个回调线程里**直接把「发 0x05」这件事交出去，
     * 巡检那条路退化成兜底（重试用）。
     */
    interface Sink {
        /** 云端解锁（3.26.16 起微动已不走云端，保留给旧调用）。 */
        fun onMicroUnlock(src: String)

        /** ★ 3.26.18：抓到微动的当拍就发蓝牙 0x05 —— 不等巡检、不进队列。 */
        fun onMicroBleNow(src: String) {}

        /**
         * ★★★ 3.26.63（用户「云端发送 蓝牙发送 默认蓝牙 选哪个就直接用哪个」）：
         * 发送通道选「云端」时，抓到微动当拍按**方向**走云端
         * （[action] = "unlock" / "lock"，与 [pendingAction] 同源）。
         * 蓝牙 0x05/0x07 一帧不发 —— 选哪个就用哪个，不混合。
         */
        fun onMicroCloudNow(action: String, src: String) {}

        /** ★ 3.26.48/49：老钥匙熄火踩刹车 → 上电（3.26.49 起统一走云端，见 [onBrakePressed]）。 */
        fun onBrakePowerNow() {}

        /**
         * ★★★ 3.26.60（工单 QL-20261125-001「微动开关只会解锁不锁车」）：
         * **微动按压被确认 = 人此刻就在车边**，请业务层补记锁车方向的位置前提。
         *
         * 为什么必须要这一条：`BleScanService` 的自动锁车要求本会话曾确认过
         * 「人在锁车线上方」（3.24.39 的 nearLineAt，见该字段注释）。微动解锁时
         * 手机可能正贴着车门、直连读数只有 -90~-95dBm（车身遮挡），甚至根本没连上
         * （云端/补发路径）—— 两种情形下净化值永远不会越过锁车线 ⇒ 位置前提恒为空
         * ⇒ 人走远后不建远离确认窗 ⇒ **永远不会自动锁车**。
         * 现场（QL-20261125-001 16:49:06）：「净化 -95 ≤ 离开阈值 -85，但 本次会话
         * 从未确认过在锁车线上方 → 不建远离确认窗」。
         *
         * ★★★ 3.26.93（工单 QL-20261127-007「微动解锁，方案2，云端，远离不锁车」）：
         * @param unlockDir true = 本次微动方向是**解锁**。
         *   业务层据此把卡在 FAR 的状态归位成 NEAR —— 只补 nearLineAt 不够，
         *   建窗的外层条件还有 `currentState != State.FAR`（现场判定态 NEAR 4 / FAR 102）。
         *   锁车方向不翻状态（人本来就准备走，翻 NEAR 只会让走远多跑一遍判定链）。
         *
         * 只写时间戳/改状态，不做任何动作；判定逻辑仍在业务层。
         */
        fun onMicroNearProof(src: String, unlockDir: Boolean) {}
    }

    /**
     * ★★★ 3.26.60（工单 QL-20261125-001）：把「这次按压 = 人在车边」交给业务层。
     *
     * 三个调用点都是**已经确认按了门把手**的位置：0x23/0x28 抓到微动（[beginBleUnlock]）、
     * 断链回执判定命中（[onDrop]）、0x23 微动事件直发（[onMicroEvent23]）。
     * 被车况闸 / 信号闸拦下的候选**不算** —— 那不是"确认按压"，只是"疑似"。
     */
    private fun markNearProof(src: String, unlockDir: Boolean) {
        val s = sink ?: return
        try {
            s.onMicroNearProof(src, unlockDir)
        } catch (t: Throwable) {
            AppLog.add("[微动·遥控] 位置前提登记异常：${t.javaClass.simpleName} ${t.message}")
        }
    }

    /**
     * ★★★ 3.26.63：发送通道 = 云端时的统一出口 —— 方向指令交业务层走云端，
     * 蓝牙 0x05/0x07 一帧不发。调用点：[beginBleUnlock] / [onDrop] / [onMicroEvent23]
     * 三个确认按压入口，都在方向判定完成之后。
     */
    private fun sendViaCloud(action: String, src: String) {
        val s = sink
        if (s == null) {
            AppLog.add("[微动·遥控] ✗ 通道=云端但服务未绑定 → 本次放弃")
            return
        }
        try {
            s.onMicroCloudNow(action, src)
        } catch (t: Throwable) {
            AppLog.add("[微动·遥控] 云端下发异常：${t.javaClass.simpleName} ${t.message}")
        }
    }

    /** 刹车自动上电的冷却（发一次后这么久内不再发；车真上电后由熄火闸自然挡住）。 */
    private const val BRAKE_POWER_COOLDOWN_MS = 20_000L

    @Volatile private var brakePowerCooldownUntil = 0L

    /**
     * ★★★ 3.26.48（用户 2026-11-24「老钥匙车辆 在解锁这个标签里面加一个可选择按钮
     *   刹车自动上电。前提是车辆必须是熄火状态。踩刹车自动上电。」「0xFA 遥控启停 100% 可以」）：
     *
     * 由 [com.qinl.car.pub.CarStateGate.recordCabin23] 在**刹车按下沿**调用（i6 bit3=0
     * 且 i6≠0x00，3.26.33 口径；沿 = 上一帧未踩、这一帧踩下，唤醒垃圾帧不触发）。
     *
     * 四道前提（任一不满足直接忽略，无日志刷屏）：
     *   ① 「刹车自动上电」开关开（默认关）；
     *   ② 老钥匙车（keyFamily=="legacy"）—— DK 车有蓝牙启动 0x02，不需要这条路；
     *   ③ 车辆**熄火**（0x23 i1 电源挡位 == 1 / OFF）；
     *   ④ 20 秒冷却（防刹车点按连发；车真上电后 ③ 自然挡住）。
     *
     * 发送走 [Sink.onBrakePowerNow] —— ★ 3.26.49 起统一走**云端上电**
     * （CarActionRunner "start" + forceCloud，与拉门上电 / 解锁上电同通道；
     *   3.26.48 原实现是活连接直写 0xFA，已换）。失败不重试，下一脚刹车过了冷却还能发。
     *
     * @param powerGear 0x23 i1 电源挡位原始字节（1 = OFF 熄火）
     */
    fun onBrakePressed(powerGear: Int, now: Long = System.currentTimeMillis()) {
        val on = try { AdvancedConfig.bool("micro.brakePower") } catch (_: Throwable) { false }
        if (!on) return
        if (!isLegacyCar()) return
        if (powerGear != 1) return
        if (now < brakePowerCooldownUntil) return
        brakePowerCooldownUntil = now + BRAKE_POWER_COOLDOWN_MS
        AppLog.add("[微动·上电] 熄火 + 踩刹车 → 云端上电（与拉门/解锁上电同通道）")
        val s = sink
        if (s != null) {
            try {
                s.onBrakePowerNow()
            } catch (t: Throwable) {
                AppLog.add("[微动·上电] 下发异常：${t.javaClass.simpleName} ${t.message}")
            }
        }
    }

    @Volatile
    var sink: Sink? = null

    /** [tick] 的返回值：本轮要做的动作。 */
    enum class Act {
        NONE,
        /** 点亮遥控通道（左转 0x10） */
        LIGHT,
        /** ★ 3.26.32：车内→车外 + 已熄火 → 发一次 0x10（锁车用，不被任何闸拦截） */
        LIGHT_FORCE,
        /** 退出遥控通道（0x43） */
        EXIT,
        /** 云端不可用时，重连后改用蓝牙 0x05 补发解锁 */
        BLE_UNLOCK,
        /** ★ 3.26.31：微动直锁后，等认证稳定补发一次关窗（0x0C） */
        WINDOW_CLOSE,
    }

    // ══════════════════════════════════════════════════════════════════════
    // 观测
    // ══════════════════════════════════════════════════════════════════════

    /** 最近一次看到 `A5 5A 23` 的时刻（墙钟）。0 = 本次进程还没见过。 */
    @Volatile private var last23At = 0L

    /** 最近一次微动解锁的时刻（8 秒去重用）。 */
    @Volatile private var lastFireAt = 0L

    /** 解锁后静默到什么时候。 */
    @Volatile private var muteUntil = 0L

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.27（用户 2026-11-24）：
         「遥控通道发出后 检测到微动按下发出解锁后 30 秒内不能再发 0x10 了」（★ 3.26.36 改 15 秒）
         「微动开关要判断门锁：**锁着开（解锁）、开着锁（上锁）**」
         「车辆 D 和 R 挡不能再激活遥控通道了」

       现场（`_20261124_074028`，07:38 车速 38km/h 在跑）：
         07:38:41 `[微动·遥控] ▶ 已连接（LIVE 稳定）→ 连接遥控通道（无前置条件…）`
         07:38:42 `连接通道 0x40 已写入 → 左转 0x10 已写入（共 591ms）`
       ⇒ 3.26.14 把车速/熄火/锁位全部撤掉之后，行驶中也会点亮通道 + 甩方向码，
         车会「嘀」并进入遥控待命。这必须收回来，但只收「行驶」这一条。
       ══════════════════════════════════════════════════════════════════════ */

    /**
     * 微动动作完成后，多久之内不许再发方向码 0x10。
     *
     * 为什么是 0x10 而不是 0x40：0x40 只把遥控通道拉起来（车不响），0x10 才是
     * 让车「嘀」一声、触发报警的那一帧。解完锁 / 上完锁的静默期里人还在车边，
     * 这时重连 → 重新点亮 → 再甩一帧 0x10 = 车连着响，用户会当成故障。
     * ★ 3.26.36（用户「把微动30秒改成15秒」）：30s → 15s。
     */
    private const val DIR_LOCK_MS = 15_000L

    /** 方向码闸门的截止时刻（微动动作完成时置位）。 */
    @Volatile private var dirBlockedUntil = 0L

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.31（用户 2026-11-24「**如果微动发的锁车指令 直发锁车 等认证稳定后补发关窗**」）

       微动上锁走的是**单帧直锁**（车机收到就落锁），但锁车时窗没关是常态。
       以前靠 autoAction 的「锁车联动」顺手关窗 —— 现在明确不要联动链，
       所以拆成两拍：**先落锁（不等待）→ 等链路重新认证到 LIVE 稳定 → 补一帧关窗**。
       这样既不会因为等关窗把锁车推迟，也不至于锁完车窗户还开着。
       ══════════════════════════════════════════════════════════════════════ */

    /** 待补发的关窗（0 = 无待办；否则是直锁写成功的时刻）。 */
    @Volatile private var windowCloseAt = 0L

    /** 微动直锁成功后调用 —— 记下"等认证稳定后补一帧关窗"。
     *  ★ 3.26.35（用户「微动锁车后 车窗是否要发送根据用户的选择」）：
     *  关车窗改成用户可选 —— 闸门收在这一个点，所有调用路径自动被闸住。
     *  默认开（保持 3.26.31 行为）；关掉就只锁车、不动车窗。 */
    fun requestWindowCloseAfterLock(now: Long = System.currentTimeMillis()) {
        val on = try { AdvancedConfig.bool("micro.winClose") } catch (_: Throwable) { true }
        if (!on) {
            windowCloseAt = 0L
            AppLog.add("[微动·遥控] 直锁已发 → 未勾选「锁车后自动关车窗」→ 不补发关窗")
            return
        }
        windowCloseAt = now
        AppLog.add("[微动·遥控] 直锁已发 → 已排「认证稳定后补发关窗」")
    }

    /** 是否还有待补发的关窗（诊断/测试页用）。 */
    fun windowClosePending(): Boolean = windowCloseAt > 0L

    /** Service 写完关窗后回写。 */
    fun markWindowCloseResult(ok: Boolean) {
        windowCloseAt = 0L
        if (!ok) AppLog.add("[微动·遥控] ⚠ 补发关窗失败（车窗可能还开着）")
    }

    /** 现在是否处在「微动后 15 秒内（3.26.36 由 30 秒改），不许发 0x10」的窗口。 */
    fun dirBlockedNow(now: Long = System.currentTimeMillis()): Boolean =
        dirBlockedUntil > 0L && now < dirBlockedUntil

    /** 方向码闸门还剩多少毫秒（0 = 没有闸门）。 */
    fun dirBlockLeftMs(now: Long = System.currentTimeMillis()): Long =
        if (dirBlockedUntil <= 0L) 0L else (dirBlockedUntil - now).coerceAtLeast(0L)

    /**
     * 本次微动要发的动作：**锁位相反** —— 锁着发解锁，开着发上锁。
     *
     * ★★★ 3.26.30（用户 2026-11-24「**执行锁位相反的指令**」）：
     * 3.26.29 的「只解锁」撤销。锁位优先吃 `0x32` 实时值（`lockedFresh` 已把它排第一），
     * 其次 `0x3D` / 云端；读不到按**解锁**兜底（人按把手的第一诉求是开门）。
     *
     * ⚠ 上锁走**直锁**（`getCtrlCodeLock` 单帧），**不是**「熄火→关窗→锁车」联动链。
     */
    @Volatile private var pendingAction: String = "unlock"

    fun pendingBleAction(): String = pendingAction

    /** 最近一次微动动作的判定依据（日志/测试页用）。 */
    @Volatile var lastActionWhy: String = "锁位读不到 → 按解锁兜底"
        private set

    /** 本轮 LIVE 的起点；0 = 当前不在 LIVE。 */
    @Volatile private var liveSince = 0L

    /** ★ 3.26.14：本次连接是否已经连过遥控通道 —— 一次连接只点一次，断开才重置。 */
    @Volatile private var litThisLink = false

    /** 本轮会话里遥控通道是否点亮过（断链时据此决定要不要补点亮）。 */
    @Volatile var armed = false
        private set

    /** 非微动断链 → 重连后要补点亮。 */
    @Volatile private var needRelight = false

    /** 解锁已发 → 要退出通道。 */
    @Volatile private var needExit = false

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.32（用户 2026-11-24「**车况内转外 且车辆熄火 发一次 0x10
       不能被拦截 这个是锁车用的**」）

       人下车 → 车内外结论从「车内」翻到「车外」→ 立刻排一次 0x10。
       这一帧是让车机进遥控等待态的，不排就永远收不到「按把手」的信号（= 锁车没法用）。
       它**不走** 30 秒闸 / 一次连接只点一次 / 2 分钟 noReArm / 行驶闸 —— 只要求：
         · 熄火（0x23+0x36+0x32 任一说启动就放弃）
         · 信号进门槛（用户「没进入阈值的禁止发」⇒ 没到就挂着等，不丢弃）
       ══════════════════════════════════════════════════════════════════════ */
    @Volatile private var cabinFlipSeen: Long = 0L
    @Volatile private var outLockPendingAt: Long = 0L
    @Volatile private var lastOutLightAt: Long = 0L
    @Volatile private var outLockNote: String = ""

    fun outLockPending(): Boolean = outLockPendingAt > 0L
    fun outLockWaitMs(now: Long = System.currentTimeMillis()): Long =
        if (outLockPendingAt <= 0L) 0L else (now - outLockPendingAt).coerceAtLeast(0L)

    /** 测试台用：微动链当前状态一行话。 */
    fun stateLine(): String {
        val sb = StringBuilder()
        sb.append(if (microMode() == MODE_SUB_TURN) "方案0x10" else "方案0x28")
        sb.append(if (armed) "｜通道已点亮" else "｜通道未点亮")
        if (outLockPendingAt > 0L) sb.append("｜车外待发0x10（等信号）")
        if (dirBlockedNow()) sb.append("｜15s闸剩").append((dirBlockLeftMs() + 999) / 1000).append("s")
        /* ★ 3.26.203：1=0x10 直发被拒（改两步点亮，不是死）；2=两步也拒（判死）。 */
        if (turnUnsupported() >= 2) sb.append("｜本车不支持0x10")
        else if (turnUnsupported() == 1) sb.append("｜0x10直发被拒→两步点亮")
        if (!enabled()) sb.append("｜开关关")
        return sb.toString()
    }

    /**
     * 微动已确认、但云端不可用 → 等重连后用蓝牙 0x05 补发。
     *
     * 为什么必须留这条：车机掐链后蓝牙发不出去，云端是主路径；但**没登录账号 / 没扫码授权**
     * 的用户云端必失败，这时候整条微动解锁就死了。重连虽然慢（3~50 秒），但一定到得了。
     */
    @Volatile private var pendingBleUnlock = false

    /** [pendingBleUnlock] 的起始时刻（超时放弃）。 */
    @Volatile private var pendingBleAt = 0L

    /** ★ 3.26.09：这次蓝牙解锁是不是「0x23 事件直通」发的（决定失败后要不要退回去重位）。 */
    @Volatile private var micro23Issued = false

    /** ★ 3.26.13：本轮点亮后被当成「自家回响」丢掉的 0x23 条数（只为日志去重）。 */
    @Volatile private var echo23Ignored = 0

    /** 蓝牙补发正在执行（防 500ms 一拍重复发）。 */
    @Volatile private var bleUnlocking = false

    /** 蓝牙补发失败后的重试时刻。 */
    @Volatile private var bleRetryAt = 0L

    /**
     * ★★★ 3.26.16（用户 2026-11-23「微动发送解锁指令……发蓝牙的。不走云端通道」）：
     **云端兜底整个删掉。** 3.26.12 的「蓝牙先行 2.5s、没写成再云端兜一次」不再存在 ——
     `cloudFallbackAt` / `cloudFallbackSrc` 两个字段连同 [tick] 里的分支一起移除。
     现在微动的唯一出口是蓝牙 0x05：写成即成功，写不成 3 秒后重试，最长
     [BLE_UNLOCK_GIVEUP_MS] 放弃。断网/云端不可用与这条链无关。
     */

    /** 退出通道下一次可发的时刻。 */
    @Volatile private var exitAt = 0L

    /** 退出请求的起始时刻（算放弃时限）。 */
    @Volatile private var exitReqAt = 0L

    /** 点亮失败后，下一次允许重试的时刻。 */
    @Volatile private var lightRetryAt = 0L

    /** ★ 3.25.04：本次成功点亮遥控通道的时刻（判「点亮完就被掐」用）。 */
    @Volatile private var lastLightAt = 0L

    /** ★ 3.26.203：0x40 进入遥控通道帧**真写出去**的时刻。两步点亮的车在 0x40 就被掐时，
     *  [lastLightAt] 不会置位（它只在 0x10 写成功才写）——拒绝计数会漏掉这一型，
     *  且 tick 的「活过被掐窗口」清零闸每拍把 streak 清零 → 第二级判死永远到不了。
     *  与 [lastLightAt] 同口径参与 45s 拒绝窗（见 onDrop / tick 两处 maxOf）。 */
    @Volatile private var lastEnterAt = 0L

    /** ★ 3.26.203：0x40 真写出去时由 BleScanService 回调（两步点亮路径）。 */
    fun markEnterWritten() { lastEnterAt = System.currentTimeMillis() }

    /** ★ 3.25.04：车机拒绝过 → 这个时刻之前不再点亮（任何路径都不许绕）。 */
    @Volatile private var forbidLightUntil = 0L

    /** ★ 3.25.05：最近一次「点亮前现拉云端」完成的时刻（成功/失败都记，0 = 本次进程还没拉过）。 */
    @Volatile private var pullAt = 0L

    /** ★ 3.25.05：现拉正在跑（防 500ms 一拍重复发请求）。 */
    @Volatile private var pullBusy = false

    /** ★ 3.25.05：现拉的起始时刻（卡死兜底）。 */
    @Volatile private var pullStartedAt = 0L

    /** ★ 3.25.05：现拉序号，防止迟到的旧回调覆盖新一轮的结果。 */
    private var pullSeq = 0

    /** ★ 3.25.06：本次遥控通道建立的时刻（算 2 分钟保持期）。0 = 当前没有通道。 */
    @Volatile private var lightStartedAt = 0L

    /**
     * ★ 3.25.06：2 分钟到期后「本次靠近不再点亮」的闸。
     * 只有信号跌出通道范围（人真的走开）才清 —— 否则人会站在车边被每 2 分钟响一次。
     */
    @Volatile private var noReArmUntilDrop = false

    /**
     * ★★★ 3.26.00（用户 2026-11-23「开启条件必须远距离靠近，曲线必须是由解锁线以下往上走」）：
     *
     * ## 这是本类唯一一个「必须是曲线」的判据
     *   原来点亮只看**瞬时** RSSI 到没到门槛（[rssiPass]）⇒ 只要 App 一启动时人正好站在
     *   车边（-40/-45 一路在上面），第一拍就点亮、车就「嘀」一声 —— 人根本没"走过来"。
     *   手机搁在车里、搁在车边充电，重建服务后又会亮一次，用户感觉是"车自己乱叫"。
     *
     * ## 口径
     *   · 本轮 LIVE 里**必须真的出现过** `RSSI < rssiDropMin()`（解锁线以下）的点；
     *   · 之后信号再进到门槛以内，才允许点亮 —— 这就是「曲线从解锁线以下往上穿」；
     *   · 点亮一次就**消费掉**（置 false），并且 [noReArmUntilDrop] 同时置 true ⇒
     *     同一轮靠近只会亮一次，要下一轮必须**先跌到退出线以下**（[CH_LOST_HYSTERESIS_DB]）
     *     再重新穿上来 —— 这就是「非再次靠近不会开启」。
     *
     * ## 为什么不直接拿 `r <= exitLine` 当置位条件
     *   用户的原话是「由解锁线以下往上走」。用解锁线本身置位才符合字面；
     *   抖动（-54↔-57）由「点亮后必须跌到退出线以下才允许重新置位」这一半挡住，
     *   两半合起来既忠实描述、又不会在门槛上下反复点亮。
     *
     * ⚠ **服务重建不清**（[reset] 里没有它）：人可能就站在车边，清了就永远等不到
     *   "从下面上来"那一段，整条微动得等用户走开再回来 —— 那是把一次系统回收
     *   变成用户可见的故障。清它只发生在「点亮消费」和「真的跌到退出线以下」两种情形。
     */
    @Volatile private var seenBelowLine = false

    /**
     * ★ 3.25.07：上一次的抑制原因（去重日志用 —— 抑制往往持续几分钟，
     * 500ms 一拍不能每拍刷一行，否则诊断包会被灌满）。
     */
    @Volatile private var lastSupNote: String = ""
    /* ★ 3.26.34：媒体抑制放行日志去重位（车况帧判车外时只打一行，why 变了才再打） */
    @Volatile private var lastOutReleaseWhy: String = ""

    /** 行驶闸的日志去重（500ms 一拍不能每拍刷一行）。 */
    @Volatile private var lastDriveNote: String = ""

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.25.08（用户 2026-11-22「核对版」）：RPA 状态帧计数。

       为什么加：官方 9.18.1 报告实证 `0x28` 帧 **p[14] = smallSwitchState**
       （人是否按下 DM 微动开关），语义等于 `getSmallSwitchPressed()` ——
       这是车机侧「按了没」的唯一权威落点，不用猜断链码。

       但 2026-11-22 两份真车诊断（PLATE_0003 / PLATE_0030，共 40 分钟）里
       `0x27/0x28/0x36/0x37` **一帧都没有**。官方做法是**手机每 2 秒主动发一次**
       状态上传请求（`REQ_PERIOD_STATES=2` + `createNTAutoTCPStateUploadFrameV3`），
       车机才回；我们不请求 ⇒ 车机不推。

       这一版**只核对不动作**：先把「到底有没有帧、p[14] 是多少」拿到手，
       下一版才敢拿它当判据。计数跨会话保留（不在 [reset] 里清），
       方便一次靠近没赶上、下次还能看到累计值。
       ══════════════════════════════════════════════════════════════════════ */

    /** `0x28` 全量状态帧（非域控老格式）收到几条。 */
    @Volatile private var rpa28 = 0

    /** `0x36` 域控整帧状态收到几条。 */
    @Volatile private var rpa36 = 0

    /** `0x37` 非域控增量状态收到几条。 */
    @Volatile private var rpa37 = 0

    /**
     * ★ 3.25.08：`0x28` 帧 **p[14]**（smallSwitchState）最近一次读到的值。
     * -1 = 还没读到过（或这一帧长度不够 15 字节）。
     *
     * 官方报告 §1.5 B 段：非域控 `0x28` 是「一字段一字节」，
     * p[14] 就是小开关按下态。我们只记数，不据此动作。
     */
    @Volatile private var rpa28p14 = -1

    /** ★ 3.25.05：现拉用的协程作用域（object 里没有现成的 scope）。 */
    private val pullScope by lazy {
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )
    }

    /**
     * ★★★ 3.25.08：本次进程里 [reset]（服务重建）发生的时刻。0 = 还没重建过。
     * 只用于「刚重建完别急着重复点亮」这一道窄门，不参与别的判定。
     */
    @Volatile private var rebuiltAt = 0L

    /** 最近一次动作的人话描述（给日志/诊断页用）。 */
    @Volatile var lastNote: String = ""
        private set

    // ══════════════════════════════════════════════════════════════════════
    // 输入
    // ══════════════════════════════════════════════════════════════════════

    private fun enabled(): Boolean = try {
        AdvancedConfig.bool("micro.unlockEnable")
    } catch (_: Throwable) {
        false
    }

    /**
     * 收到一条 `A5 5A 23` 帧（[com.qinl.car.pub.bluetooth.BleDirectSession.onNotify] 里扫到就调）。
     *
     * 只记时刻，不动作 —— 单看 0x23 分辨不出"这一下会不会踢链"，
     * 真正的判定在 [onDrop] 里做（0x23 + status=19 才是微动）。
     */
    fun noteFrame23(now: Long = System.currentTimeMillis()) {
        /* ★★★ 3.26.15：3.26.13 那条「点亮后 3 秒内的 0x23 = 自家指令回响」**已撤销**。
           反证（diag `_fz1836`）：0x10 在 18:35:23 发出，0x23 直到 18:36:11 才到（47.6s）；
           若 0x10 会回响，那一秒就该回来。按协议 0x23 就是微动事件来源。
           ⇒ 0x23 收到就记账，不再吞。 */
        last23At = now
    }

    /**
     * ★★★ 3.25.08：收到一条 RPA 状态帧（`0x27 / 0x28 / 0x36 / 0x37`）时记账。
     *
     * 由 [com.qinl.car.pub.bluetooth.BleDirectSession.onNotify] 在已有的
     * 「RPA TCP 状态帧」核对点调用 —— **只计数、只抄 p[14]，不参与任何判定**。
     *
     * @param type 原始类型字节（`payload[0]`，已 `and 0xFF`）。
     * @param pl   整帧 payload（用于取 `0x28` 的 p[14]）。
     */
    fun noteRpaStateFrame(type: Int, pl: ByteArray) {
        when (type) {
            0x28 -> {
                rpa28++
                if (pl.size > 14) rpa28p14 = pl[14].toInt() and 0xFF
            }
            0x36 -> rpa36++
            0x37 -> rpa37++
        }
    }

    /** ★ 3.25.08：诊断页/日志用的一行 RPA 帧摘要。 */
    fun rpaFrameSummary(): String =
        "28×$rpa28(p14=${if (rpa28p14 < 0) "—" else rpa28p14}) / 36×$rpa36 / 37×$rpa37"

    /**
     * 链路断开（[com.qinl.car.pub.bluetooth.BleDirectSession] 的 `STATE_DISCONNECTED` 分支调）。
     *
     * @param status           GATT 断开状态码。19 = 对端主动终止（微动/模块重启/被抢），8 = 超时。
     * @param wasLive          断开前是否已认证到 LIVE。没有认证过的断链不算"认证断了"。
     * @param rssiBeforeDrop   断开前最后一次读到的 RSSI（[Int.MIN_VALUE] 之类的无效值按不达标处理）。
     * @param selfClosed       是否本类主动关闭（主动关闭不算断链）。
     */
    fun onDrop(
        status: Int,
        wasLive: Boolean,
        rssiBeforeDrop: Int,
        selfClosed: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        if (selfClosed) return
        /* ★★★ 3.26.48：方向置位从入口挪到「③ 非微动断链」（见 ③ 分支）。
           3.26.39 原来在入口处无差别置「解锁」——把「按压掐链」也覆盖了：
           老钥匙下车熄火刚置了「锁车」方向，按把手 → 断链 → 先被这行改回「解锁」
           → 锁车方向永远发不出。995（PLATE_0031）修的是赋值反写，这处是同一根
           链条上的另一半。按压掐链在 ①② 分支就 return，只有「人走远/超时」
           这类非按压断链才折到解锁方向。 */
        // 通道状态绑在会话上：这一断就没了。先记下断前是否亮着，再清位。
        val armedBefore = armed
        armed = false
        /* ★★★ 3.25.08（PLATE_0030 20:05:09 事故）：**保持期起点必须跟着通道一起清。**
           现场：19:59:59 点亮 → 20:00:08 断链（`armed=false`，但 `lightStartedAt`
           还停在 19:59:59）→ 20:05:09 重新点亮，`markLightResult` 要等帧真写出去
           才回写，而 500ms 那一拍先看到「已保持 5 分 10 秒」⇒ 亮起同一秒就发 0x43 退出，
           车机刚回 `result=1` 的通道被自己拆掉，白丢一次机会。
           清在这里，`tick` 里点亮那一刻再写新值，两头都堵上。 */
        lightStartedAt = 0L
        liveSince = 0L
        if (!wasLive) return

        val r = rssiBeforeDrop
        val on = enabled()
        val has23 = last23At > 0L && now - last23At <= MIC23_WINDOW_MS
        val dedupOk = now - lastFireAt > DEDUP_MS
        val statusOk = DROP_STATUS_OK.contains(status)
        val rssiMin = rssiDropMin()          // ★ 3.24.94 设置页可调（micro.rssiMin）

        /* ① 旧指纹（测试台 / 别的车型）：0x23 + 对端主动终止 + 信号 > -85
           ★★ 3.26.130（微动回归版）**永久关闭**：0x23 自 3.26.109 起改为必订
           （刹车位只在它里面，启动拦截靠它），帧头因此恒在 ⇒ `has23` 恒 true ⇒
           任何 status=19 的断链（模块重启 / 被别的钥匙抢占 / 车机超时）都会被判成
           微动，直接半夜云端解锁。微动只能走 ② byDrop：通道亮着时被掐链。
           这条旧指纹只对「不订 0x23 的测试台」有意义，本包不适用。 */
        @Suppress("UNUSED_VARIABLE")
        val byFinger = false

        // ② 新主路径（这台车）：通道亮着时被车机掐链，且断前信号贴在车边。
        //    依据见文件头：掐链 = 按了一下把手，人站车边不按不会掐。
        val byDrop = armedBefore && statusOk && r >= rssiMin

        /* ★★★ 3.25.08（用户 2026-11-22「核对版」）：
           **点亮后只要断了，就先落一条核对行 —— 只记录，不改变任何判定。**

           为什么需要：3.25.06 的两份真车诊断里，PLATE_0003 的 15 次断链
           **全部是「未认证掉线」**（连接都没建成），PLATE_0030 唯一一次「亮着被掐」
           是 `status=8`（不是判据要的 0/19）。到这一步就分不清「人按了微动」
           和「车机等不到下一步握手自己超时」—— 没有样本，放开判据就是拿
           误解锁换手感。

           这一行把两组的全部特征（断链码 / 耗时 / RSSI / 0x23 / RPA 帧 / 车况 / 抑制）
           一次落全。下一版按「按了」和「没按」两组样本的分布定阈值，不猜。 */
        if (armedBefore) {
            val sinceLight = if (lastLightAt > 0L) now - lastLightAt else -1L
            val block = stateBlockReason()
            val sup = try {
                suppressedReason()
            } catch (_: Throwable) {
                null
            }
            val verdict = when {
                byDrop || byFinger -> "命中微动判据"
                !statusOk -> "非微动（断链码 $status 不在 ${DROP_STATUS_OK.joinToString("/")}）"
                r < rssiMin -> "非微动（信号 $r 不到门槛 $rssiMin）"
                else -> "非微动（其它）"
            }
            AppLog.add(
                "[微动·核对] 点亮后 " +
                    (if (sinceLight >= 0L) "%.1fs".format(sinceLight / 1000.0) else "未知") +
                    " 断链 status=$status RSSI=${r}dBm" +
                    "｜已认证=${if (wasLive) "是" else "否"}" +
                    "｜0x23=${if (has23) "有" else "无"}" +
                    "｜RPA帧 ${rpaFrameSummary()}" +
                    "｜车况=${block ?: "放行"}" +
                    "｜抑制=${sup ?: "无"}" +
                    "｜$verdict"
            )
        }

        /* ★★★ 3.26.09：**这次按压已经在收到 0x23 的那一刻解过锁了** → 只收尾，不重判。
           为什么要单列这一条：0x23 到掐链只隔 0.8 秒，而 [DEDUP_MS] 是 8 秒 ⇒ 走到
           [onDrop] 时 `dedupOk` 恒 false，会掉进「③ 非微动断链」分支，那里有一条
           「点亮后 45 秒内被掐 = 车机不接受 ⇒ 封 5 分钟」—— 明明是我们自己解完锁被车机掐的，
           却把下一轮微动也封掉。必须在核对之后、判定之前把它摘出来。 */
        if (lastFireAt > 0L && now - lastFireAt <= DEDUP_MS) {
            lastNote = "断链 status=$status：这次按压已在 0x23 那一刻用蓝牙处理过（方向见上一行）→ 只收尾，不重判、不封禁"
            AppLog.add("[微动·遥控] ✓ $lastNote（${now - lastFireAt}ms 前）")
            muteUntil = now + MUTE_AFTER_UNLOCK_MS
            if (armedBefore) {
                needExit = true
                exitReqAt = now
                exitAt = now + 4_000L
            }
            return
        }

        if ((byFinger || byDrop) && on && dedupOk) {
            /* ★★★ 3.26.48：**断链微动的方向在这里定** —— 原来这个分支根本不赋
               pendingAction，发码用的是上一次动作的残留值（P0-1）。
               口径与 [beginBleUnlock] / [onMicroEvent23] 完全一致（3.26.45）。 */
            val lockedE = pendingActionLockedNow()
            pendingAction = if (isLegacyCar()) legacyPendingAction()
            else if (lockedE == false) "lock" else "unlock"
            // 车况闸：必须「熄火 + 已锁」。门已经开了 / 车没锁 ⇒ 不用补，也别补。
            //   ★ 3.26.48：锁位条款按方向分流（forLock）—— 锁车方向「车没锁」是前提不是错。
            //   ★ 3.26.44：断链判定用巡检语义（strict=false），不再拦「判不出」。
            // ★★★ 3.26.44（用户「钛7微动1 2方案无效」diag-20261124-213248）：
            //   **断链判定改巡检语义（strict=false），不再拦「判不出」。**
            //   现场（PLATE_0036，21:32:01）铁证：按压 → 车机掐链(status=0) → onDrop 判定，
            //   此刻 0x23 已因断链停推 19s（stopped=null，5s 新鲜窗必过期）、云端车速
            //   又没拉到（华为机云路差）→ strict 恒回「车速读不到」→ 每次按压必撞墙，
            //   两方案全灭。断链时刻 0x23 停推是**结构性必然**，不是数据过期；
            //   拿「点亮准入」的 strict 口径套在断链判定上是错配。
            //   巡检语义仍然拦住所有「明确不满足」：断链前 0x23 最后帧若说启动=1、
            //   云端车速≥1、明确未锁 —— 照拦不误。安全边界不缩水。
            val block = stateBlockReason(strict = false, forLock = pendingAction == "lock")
            if (block != null) {
                lastNote = "微动候选被车况闸拦下（$block）→ 不解锁"
                AppLog.add("[微动·遥控] ✗ $lastNote（status=$status ${r}dBm）")
                /* ★★★ 3.26.00：**不补点亮**。车况已经不再满足「熄火且已锁」，
                   这时候重连再点亮就是拿方向码去试 —— 要开必须人重新走远靠近。 */
                if (armedBefore) {
                    noReArmUntilDrop = true
                    seenBelowLine = false
                }
                return
            }

            lastFireAt = now
            muteUntil = now + MUTE_AFTER_UNLOCK_MS
            // 解锁后要退出通道：车机刚掐了链，等重连 LIVE 再发 0x43。
            if (armedBefore) {
                needExit = true
                exitReqAt = now
                exitAt = now + 4_000L
            }
            val src = if (byFinger) {
                "0x23+断链(19, ${r}dBm)"
            } else {
                "断链回执(status=$status, ${r}dBm)"
            }
            /* ★★★ 3.26.60（工单 QL-20261125-001）：断链判据命中同样是「人按了把手」。
               ★★★ 3.26.93：解锁方向同时请求业务层把 FAR 归位 NEAR。 */
            markNearProof(src, pendingAction == "unlock")
            /* ★★★ 3.26.63：发送通道选「云端」→ 按方向直接走云端（链路刚被掐，
               蓝牙此刻本来也写不出 —— 云端正好是断链场景的解法）。 */
            if (sendChannel() == CH_CLOUD) {
                lastNote = "微动确认 → 云端发送（$src；发送通道=云端）"
                AppLog.add("[微动·遥控] ✓ $lastNote")
                sendViaCloud(pendingAction, src)
                return
            }
            /* ★★★ 3.26.16（用户「不走云端通道」）：**只排蓝牙，不排云端。**
               写不成由 [markBleUnlockResult] 排 3 秒后重试，最长 [BLE_UNLOCK_GIVEUP_MS] 放弃。 */
            pendingBleUnlock = true
            pendingBleAt = now
            bleUnlocking = false
            bleRetryAt = 0L
            lastNote = "微动确认 → 蓝牙解锁（$src，不走云端）"
            AppLog.add("[微动·遥控] ✓ $lastNote")
            return
        }

        // ③ 非微动断链
        val why = when {
            !on -> "微动解锁开关关着"
            !dedupOk -> "8 秒内已经解过一次"
            !statusOk -> "断链码 status=$status 不是掐链（0/19）"
            !armedBefore -> "通道本来没点亮"
            r < rssiMin -> "信号 ${r}dBm 不够（门槛 ≥ $rssiMin）"
            else -> "前 3s 没有 0x23"
        }
        lastNote = "非微动断链（status=$status，$why）"
        /* ★★★ 3.26.48：**人走远/超时的断链** ⇒ 老钥匙下次微动=解锁方向
           （3.26.39 口径，从 onDrop 入口挪到这里）——「人走远了链路断」是锁车后的
           常态事件，折返按把手就是想解锁。按压掐链在「只收尾」和命中分支已 return，
           不会到这里，不会再吃掉「下车熄火 → 锁车」的方向。 */
        if (isLegacyCar()) setLegacyDir(DIR_UNLOCK, "非微动断链（走远/超时，status=$status）")
        if (armedBefore) {
            /* ★★★ 3.25.04（事故：行驶中弹「遥控驾驶暂停使用」，PLATE_0028 / 3.24.93）：
               **刚点亮就被掐 = 车机不接受，必须停手，不许重连后又点一次。**

               现场：14:43:56 点亮 → 14:44:02 断链（6s，status=8，断前 -40dBm）
                     → 14:44:05 重连 → 14:44:10 又点亮 → 每 14 秒一轮，一路弹到停车。

               为什么不能只是「补点亮」：车况判据在「车机不推 0x3D + 云端没刷新」时判不出熄火，
               按设计放行；放行就继续发方向码。车况靠不住的时候，只能拿**车机自己的反应**当判据。
               正常微动不会走到这里 —— 微动在 [onDrop] 前半段就 return 了。 */
            /* ★ 3.26.203：两步点亮的车 0x40 后被掐也算「点亮即被掐」（lastLightAt 只在
               0x10 写成功才置位，罩不住 0x40 就被拒的车）。 */
            val rejRef = maxOf(lastLightAt, lastEnterAt)
            if (rejRef > 0L && now - rejRef <= LIGHT_REJECT_WINDOW_MS) {
                val sec = (now - rejRef) / 1000
                forbidLightUntil = now + LIGHT_REJECT_BAN_MS
                needRelight = false
                /* ★★★ 3.26.32（用户「**车机拒绝退避这个 连续两次** 直接在微动下面红字标注」）：
                   第一次只退避；**连续第二次**就判定这台车不吃 0x10 这一套 ——
                   标记落盘、方案自动切到 0x28、之后一颗方向码都不发。 */
                rejectStreak++
                if (rejectStreak >= 2) {
                    lastNote = "非微动断链（status=$status）→ 连续 ${rejectStreak} 次点亮即被掐"
                    AppLog.add("[微动·遥控] ⛔ $lastNote")
                    markTurnUnsupported(now)
                    return
                }
                lastNote = "非微动断链（status=$status）→ 点亮后 ${sec}s 就被掐，" +
                    "判定车机不接受：${LIGHT_REJECT_BAN_MS / 60_000} 分钟内不再点亮遥控通道" +
                    "（第 ${rejectStreak}/2 次）"
                AppLog.add("[微动·遥控] ⛔ $lastNote")
                return
            }
            /* ★★★ 3.26.00（用户 2026-11-23「非再次靠近不会开启」）：
               **不再「重连后补点亮」。**

               原来这里置 `needRelight`，重连成功就自动再发一次左转把通道点亮。
               实测问题（3.25.02/3.25.08 两轮现场）：补点亮时人常常已经站定了，
               通道"自己亮起来"、车"自己嘀一声"，用户完全不知道这一次是怎么来的；
               更糟的是车机拒绝时会一路循环（每 14 秒一次报警）。
               按用户现在的口径，通道断了就是断了 —— 要用，人重新走远再靠近，
               由 [seenBelowLine] 那条曲线重新判一次。 */
            noReArmUntilDrop = true
            seenBelowLine = false
            lastNote = "非微动断链（status=$status）→ 本轮通道作废；必须走远再靠近才会重开"
            AppLog.add("[微动·遥控] ✗ $lastNote")
            return
        }
        AppLog.add("[微动·遥控] ✗ $lastNote → 通道本来就没点亮，不动")
    }

    // ══════════════════════════════════════════════════════════════════════
    // 状态机
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 每 500ms 由 [com.qinl.car.pub.BleScanService] 调一次。
     *
     * @return 本轮要执行的动作。Service 执行完必须回写 [markLightResult] / [markExitResult]。
     */
    fun tick(now: Long = System.currentTimeMillis()): Act {
        val live = try {
            com.qinl.car.pub.bluetooth.BleDirectSession.isLive()
        } catch (_: Throwable) {
            false
        }
        if (!live) {
            liveSince = 0L
            /* ★ 3.26.14：断开 = 本次连接结束，下一次连上重新点一次通道。 */
            litThisLink = false
            return Act.NONE
        }
        if (liveSince == 0L) {
            liveSince = now
            /* ★★★ 3.26.43（用户「第一次卡到间隔没发出去 重新连接后 立马发」）：
               断链期间欠着的微动补发（上锁/解锁），链路一回到 LIVE 就把 3s 等待清零，
               **本拍立即重发**（tick 本身每 500ms 一拍，等效"重连完马上发"）。
               只清「还在未来」的等待时刻 —— 已经到点的本来就会发，不用动。 */
            if (pendingBleUnlock && !bleUnlocking && bleRetryAt > now) {
                bleRetryAt = 0L
                val cn2 = if (pendingAction == "lock") "上锁" else "解锁"
                lastNote = "链路刚回 LIVE → 立即重发蓝牙$cn2（不等 3s，不发云端）"
                AppLog.add("[微动·遥控] ⚡ $lastNote")
            }
        }

        /* ★ 3.26.32：点亮后活过「被掐窗口」就说明车机接受了 → 连续拒绝计数清零。
           ★ 3.26.203：两步点亮以 maxOf(lastLightAt, lastEnterAt) 为参照 ——
           0x40 后被掐的车 lastLightAt 恒过期，只看它会把 streak 每拍清零、阶梯永不收敛。 */
        run {
            val rejRef = maxOf(lastLightAt, lastEnterAt)
            if (rejRef > 0L && now - rejRef > LIGHT_REJECT_WINDOW_MS) {
                if (rejectStreak != 0) rejectStreak = 0
            }
        }

        /* ★★★ 3.26.32：**车内外「车内 → 车外」翻转检测**（每拍看一次序号，不轮询结论）。 */
        run {
            val seq = try { CarStateGate.cabinFlipSeq } catch (_: Throwable) { 0L }
            if (seq != cabinFlipSeen) {
                val from = try { CarStateGate.cabinFlipFrom } catch (_: Throwable) { 0 }
                val to = try { CarStateGate.cabinFlipTo } catch (_: Throwable) { 0 }
                cabinFlipSeen = seq
                if (from == 1 && to == 2) {
                    val power = try { CarStateGate.poweredFresh(15_000L) } catch (_: Throwable) { null }
                    when {
                        power == true -> {
                            outLockNote = "车内→车外，但车还启动着（${CarStateGate.powerWhy}）→ 不发 0x10"
                            AppLog.add("[微动·遥控] ⏸ $outLockNote")
                        }
                        power == null -> {
                            outLockNote = "车内→车外，但熄火确认不了 → 不发 0x10"
                            AppLog.add("[微动·遥控] ⏸ $outLockNote")
                        }
                        now - lastOutLightAt < 60_000L -> {
                            outLockNote = "车内→车外，但 60 秒内刚为车外发过一次 → 不重发"
                            AppLog.add("[微动·遥控] ⏸ $outLockNote")
                        }
                        else -> {
                            outLockPendingAt = now
                            outLockNote = "车内→车外 + 已熄火 → 排队发一次 0x10（锁车用，不拦）"
                            AppLog.add("[微动·遥控] ✓ $outLockNote")
                        }
                    }
                } else if (to == 1) {
                    /* 回到车内 ⇒ 还没发出去的那一帧作废。 */
                    if (outLockPendingAt > 0L) {
                        outLockPendingAt = 0L
                        AppLog.add("[微动·遥控] ⏸ 又回到车内 → 撤掉车外那一帧 0x10")
                    }
                }
            }
        }

        /* ★★★ 3.26.00（用户 2026-11-23「曲线必须是由解锁线以下往上走」）：
           **每拍记账：这一轮靠近，信号到底有没有到过解锁线以下。**

           为什么必须在 tick 里记账、而不是点亮时现看：
           「从远处走来」是一个**过程**，不是某一拍的属性。点亮那一刻信号当然在门槛以上
           （否则 [rssiPass] 先就拦了），只看当拍永远分不出「走过来」和「本来就站在这」。
           这一行就是那个过程唯一的观测点 —— 500ms 一拍的 RSSI 采样，
           只要有一拍落在 `rssiDropMin()` 以下，就记下「这个人是从远处来的」。

           退出线（门槛 -15dB）那一半：点亮之后 [noReArmUntilDrop] 会挡住原地再点，
           而它的解除条件正是「跌到退出线以下」。两半合起来 = 一次靠近只亮一次。 */
        run {
            val r = rssiNow()
            if (r < 0) {
                val line = rssiDropMin()
                val exitLine = line - CH_LOST_HYSTERESIS_DB
                if (r <= exitLine) {
                    /* 人已经在远处 ⇒ 下一轮可以从头算。这条同时负责把
                       「点亮过一轮」的痕迹彻底清干净（见 [noReArmUntilDrop] 的解闸段）。 */
                    seenBelowLine = true
                } else if (r < line && !noReArmUntilDrop) {
                    /* 只在「本轮还没点亮过」时接受门槛以下的上穿段：
                       点亮过一轮之后（noReArmUntilDrop=true）必须掉到退出线以下才算数。 */
                    seenBelowLine = true
                }
            }
        }

        /* ★★★ 3.25.02（真车 14:45:24 / 14:51:08 实证）：
           **信号跌出通道范围 ⇒ 本地「已点亮」作废，等重新进门槛再点。**

           为什么必须这样：`armed` 只是我们自己的标志，车机端的遥控等待态会随距离/时间消失。
           信号都掉到门槛以下了，车机那边早就不认这个通道，而我们还以为亮着
           ⇒ 之后人再走近、按门把手，车机不掐链 ⇒ 微动永远不会触发，而且不会自愈。

           退出线用 `门槛 - 15dB`（默认 -55 ⇒ -70）留一段迟滞：
           人站在车边信号在门槛上下抖（-54 ↔ -57）**不会**反复点亮，
           否则车会「嘀」「嘀」连着响，客户会以为坏了。
           无效 RSSI（100）不参与判断 —— 不能因为读数缺失就把通道拆了。 */
        if (armed) {
            val r = rssiNow()
            val exitLine = rssiDropMin() - CH_LOST_HYSTERESIS_DB
            if (r < 0 && r <= exitLine) {
                armed = false
                lightStartedAt = 0L
                /* 断链后信号掉下去是常态，这里不打日志刷屏；只有真在 LIVE 里掉出去才有意义，
                   而那正是要让用户能在诊断包里看到的那一条。 */
                lastNote = "信号 ${r}dBm 跌出通道范围（≤$exitLine）→ 通道作废，等重新进门槛"
                AppLog.add("[微动·遥控] ⏸ $lastNote")
            }
        }

        /* ★★★ 3.26.00（用户 2026-11-23）：
           「**车况变化后强制关闭此功能！非再次靠近不会开启！**」

           ## 为什么必须在 tick 里每拍判，不能只靠断链/计时器
             通道亮着的这 2 分钟里，车况是可能变的：车主拿钥匙解锁、有人上车启动、
             车子开始挪动。原来这三种情况里只有「0x3D 推了已上电」（[onCarCondition]）
             会被发现，而 0x3D **本来就不是必推的**（见 [onCarCondition] 的实证：
             同一台车 44 分钟一条都没有）。车况变了却还挂着遥控通道 =
             车已经不在「熄火锁车」这个前提下了，通道却还等着一条方向码。

           ## 判据复用 [stateBlockReason]，不新编
             它就是点亮前那道闸（车速 <5 / 熄火 / 已锁），点亮后再判一遍语义完全一致：
             **同一个前提，进的时候要成立，开着的时候也必须一直成立。**
             任一不成立 ⇒ 立刻退通道（0x43）+ [noReArmUntilDrop] 置位 ⇒ 必须走远再靠近。

           ## 位置
             放在「信号跌出通道范围」之后、`noReArmUntilDrop` 解闸之前：
             信号那一段是"人走了"，这一段是"车变了"，两者都要在动作收尾（① / ②）之前落地，
             否则 already-queued 的 0x43 会被后面的分支吞掉。 */
        /* ★★★ 3.26.14（用户 2026-11-23「先取消微动的所有前置条件。只要连接上就连接通道」）：
           **通道保持期不再判车况。** 原来这里每拍跑一次 `stateBlockReason(strict=false)`，
           车速 / 熄火 / 锁位任一变化就 0x43 强制退出 —— 现在整条删掉。
           理由：这一版就是要「连上就进通道」，再挂一道车况闸等于又加了个前置条件。 */

        /* ★★★ 3.25.06（用户「遥控通道只保持 2 分钟」）：
           **2 分钟到期后不许原地再点** —— 只有信号真的跌出通道范围（人走开）才解闸。
           否则人站在车边，每 2 分钟车就「嘀」一声，客户会以为坏了。 */
        if (noReArmUntilDrop) {
            val r = rssiNow()
            val exitLine = rssiDropMin() - CH_LOST_HYSTERESIS_DB
            if (r < 0 && r <= exitLine) {
                noReArmUntilDrop = false
                lastNote = "信号 ${r}dBm 已跌出通道范围 → 本次靠近结束，允许下一轮重新点亮"
                AppLog.add("[微动·遥控] ↺ $lastNote")
            }
        }

        /* ★ 3.26.31：微动直锁后的补关窗 —— 链路回到 LIVE 且稳定 [LIVE_STABLE_MS] 才发，
           避免刚锁完车就抢着写第二帧（车机常把紧跟着的那一帧丢掉）。
           直锁后 1.5 秒内不发，给锁车帧留落锁时间。 */
        if (windowCloseAt > 0L) {
            if (now - windowCloseAt > 120_000L) {
                windowCloseAt = 0L
                lastNote = "补发关窗超时放弃（2 分钟没等到认证稳定）"
                AppLog.add("[微动·遥控] ✗ $lastNote")
            } else if (now - windowCloseAt >= 1_500L && now - liveSince >= LIVE_STABLE_MS) {
                return Act.WINDOW_CLOSE
            }
        }

        // ① 蓝牙补发优先：云端不可用时，这是唯一能落地的方式。
        //   必须先于 EXIT —— 通道一旦被 0x43 关掉，0x05 也就发不出去了。
        if (pendingBleUnlock) {
            /* ★★★ 3.26.86：触发时人在车边（已过 [beginBleUnlock] 的距离闸），
               但补发还没开始人就走远了（写失败等重连 3s 那一档）⇒ **撤销**，
               不再拿一条「人不在时按的把手」去解锁。已经开始写的那一帧拦不住，不在这里管。 */
            if (!bleUnlocking) {
                val rChk = rssiNow()
                val lineChk = rssiDropMin()
                if (rChk < 0 && rChk < lineChk) {
                    pendingBleUnlock = false
                    lastNote = "补发前信号 ${rChk}dBm 已低于门槛 ${lineChk}dBm（人已离开）→ 撤销待发的微动指令"
                    AppLog.add("[微动·遥控] ⏸ $lastNote")
                    return Act.NONE
                }
            }
            /* ★★★ 3.26.16（用户「不走云端通道」）：**云端兜底分支已删。**
               原来这里等蓝牙 2.5 秒还没写成 → sink.onMicroUnlock() 走云端；
               现在只做两件事：到点发蓝牙、超时放弃。 */
            if (now - pendingBleAt > BLE_UNLOCK_GIVEUP_MS) {
                pendingBleUnlock = false
                lastNote = "蓝牙补发超时放弃（${BLE_UNLOCK_GIVEUP_MS / 1000}s 没重连上，不走云端）"
                AppLog.add("[微动·遥控] ✗ $lastNote")
                return Act.NONE
            }
            if (!bleUnlocking && now >= bleRetryAt) {
                bleUnlocking = true
                return Act.BLE_UNLOCK
            }
            return Act.NONE
        }

        // ② 退出优先：解锁已经发出，通道不能一直挂着
        if (needExit) {
            if (now - exitReqAt > EXIT_GIVEUP_MS) {
                needExit = false
                lastNote = "退出通道超时放弃（${EXIT_GIVEUP_MS / 1000}s 没发出去）"
                AppLog.add("[微动·遥控] $lastNote")
                return Act.NONE
            }
            if (now >= exitAt) {
                exitAt = now + EXIT_RETRY_MS
                return Act.EXIT
            }
            return Act.NONE
        }

        /* ★★★ 3.25.06（用户 2026-11-22 定案）：「**遥控通道只保持 2 分钟**」
           ⇒ 到期自动发 0x43 退出，并把 [noReArmUntilDrop] 关上 —— 人还在车边也不许原地再点。
           放在 ①（BLE 补发）和 ②（退出）之后：那两条是「已发生的动作在收尾」，
           不能被计时器打断。 */
        if (armed && lightStartedAt > 0L && now - lightStartedAt >= CHANNEL_HOLD_MS) {
            armed = false
            lightStartedAt = 0L
            needRelight = false
            needExit = true
            exitReqAt = now
            exitAt = 0L
            noReArmUntilDrop = true
            /* ★ 3.26.00：到期也是"本轮用掉"—— 想再亮必须重新走远靠近。 */
            seenBelowLine = false
            lastNote = "遥控通道已保持 ${CHANNEL_HOLD_MS / 60_000} 分钟 → 发 0x43 退出；" +
                "信号跌出通道范围前不再点亮"
            AppLog.add("[微动·遥控] ⏱ $lastNote")
            return Act.NONE
        }

        /* ★★★ 3.26.32：**车外锁车那一帧 —— 越闸执行**（用户「不能被拦截」）。
           只要求「熄火 + 信号进门槛」，其余闸门一概不看。 */
        if (outLockPendingAt > 0L) {
            if (!enabled()) {
                outLockPendingAt = 0L
                AppLog.add("[微动·遥控] ⏸ 微动解锁开关关着 → 车外那一帧不发")
            } else if (microMode() != MODE_SUB_TURN || turnUnsupported() >= 2) {
                outLockPendingAt = 0L
                AppLog.add("[微动·遥控] ⏸ 不是 0x10 方案（或这台车不支持 0x10）→ 车外那一帧不发")
            } else if (now - outLockPendingAt > 120_000L) {
                outLockPendingAt = 0L
                AppLog.add("[微动·遥控] ✗ 车外那一帧等了 2 分钟信号仍没进门槛 → 放弃")
            } else {
                val power = try { CarStateGate.poweredFresh(15_000L) } catch (_: Throwable) { null }
                if (power != false) {
                    outLockPendingAt = 0L
                    AppLog.add(
                        "[微动·遥控] ⏸ 车外那一帧作废：熄火不再成立（${CarStateGate.powerWhy}）"
                    )
                } else {
                    val r = rssiNow()
                    val min = rssiDropMin()
                    if (r >= 0 || r < min) {
                        /* 用户「没进入阈值的禁止发」⇒ 挂着等信号，不丢弃。 */
                        val n = "车外那一帧等信号进门槛（现在 " +
                            (if (r >= 0) "无读数" else "${r}dBm") + "，门槛 ${min}dBm）"
                        if (n != outLockNote) {
                            outLockNote = n
                            AppLog.add("[微动·遥控] ⏳ $n")
                        }
                        return Act.NONE
                    }
                    outLockPendingAt = 0L
                    lastOutLightAt = now
                    armed = true
                    litThisLink = true
                    lightStartedAt = now
                    lightRetryAt = now + LIGHT_RETRY_MS
                    lastNote = "车内→车外 + 熄火 + 信号 ${r}dBm → 发一次 0x10（锁车用，越闸）"
                    AppLog.add("[微动·遥控] ▶ $lastNote")
                    return Act.LIGHT_FORCE
                }
            }
        }

        /* ★★★ 3.25.07（用户 2026-11-22「所有的抑制状态都不允许进入微动通道」）：
           **任何抑制在跑，就绝不进通道；已经进了的立刻退。**

           放在 ①（BLE 补发）/ ②（退出）/ 2 分钟计时之后 —— 那三条都是「已经发生的动作在收尾」，
           不能被抑制打断（否则通道会一直挂着退不掉）。

           为什么必须在这里拦，而不是只在 autoActionInner 拦：
           抑制只拦最后那一步解锁 ⇒ 车照样「嘀」一声（通道点亮了），人按把手却没反应。
           用户看到的是"坏了"，实际是"白点亮"。通道本身不该开。 */
        val supNow = suppressedReason()
        if (supNow != null) {
            if (supNow != lastSupNote) {
                lastSupNote = supNow
                AppLog.add("[微动·遥控] ⏸ 抑制生效：$supNow → 不进遥控通道")
            }
            if (armed) {
                armed = false
                lightStartedAt = 0L
                needRelight = false
                needExit = true
                exitReqAt = now
                exitAt = 0L
                lastNote = "抑制生效（$supNow）→ 退出遥控通道，抑制解除前不点亮"
                AppLog.add("[微动·遥控] ⏸ $lastNote")
                return Act.NONE
            }
            lastNote = "抑制生效（$supNow）→ 不进遥控通道"
            return Act.NONE
        } else if (lastSupNote.isNotEmpty()) {
            lastSupNote = ""
            AppLog.add("[微动·遥控] ▶ 抑制已解除 → 恢复微动链（重新按门槛判点亮）")
        }

        /* ══════════════════════════════════════════════════════════════════════
           ★★★ 3.26.27（用户 2026-11-24「**车辆 D 和 R 挡不能再激活遥控通道了**」）

           现场（本包 `_20261124_074028`）：
             07:38:38 连接 LIVE
             07:38:40 车况 speed=38km/h
             07:38:41 `▶ 已连接（LIVE 稳定）→ 连接遥控通道（无前置条件：不判信号/车况/车速）`
             07:38:42 `连接通道 0x40 已写入 → 左转 0x10 已写入（共 591ms）`
           ⇒ 3.26.14 撤掉全部前置条件后，**行驶中也会点亮通道并甩方向码**。

           现在只加这一条用户点名要的闸：档位读到 D(4) / R(2) ⇒ 不点亮；已经亮着 ⇒ 立刻退。
           车速 / 熄火 / 锁位仍然不参与（3.26.14 的口径不变）。
           ══════════════════════════════════════════════════════════════════════ */
        val driveNow = drivingBlockReason(now)
        if (driveNow != null) {
            if (driveNow != lastDriveNote) {
                lastDriveNote = driveNow
                AppLog.add("[微动·遥控] ⏸ 行驶闸：$driveNow → 不进遥控通道")
            }
            if (needRelight) needRelight = false
            if (armed) {
                armed = false
                lightStartedAt = 0L
                needExit = true
                exitReqAt = now
                exitAt = 0L
                lastNote = "行驶闸（$driveNow）→ 退出遥控通道"
                AppLog.add("[微动·遥控] ⏸ $lastNote")
                return Act.NONE
            }
            lastNote = "行驶闸（$driveNow）→ 不进遥控通道"
            return Act.NONE
        } else if (lastDriveNote.isNotEmpty()) {
            lastDriveNote = ""
            val g = try { CarStateGate.gearFresh(15_000L) } catch (_: Throwable) { null }
            AppLog.add("[微动·遥控] ▶ 行驶闸解除（档位=${if (g == null) "—" else CarStateGate.gearName(g)}）→ 恢复微动链")
        }

        /* ★★★ 3.25.04：**车机拒绝过就彻底停手**（点亮 + 补点亮一起挡）。

           现场（PLATE_0028 / 3.24.93）：行驶中每 14 秒点亮一次，车机每收到一次方向码
           就弹「为了安全 遥控驾驶暂停使用」并掐链，重连后又点 —— 一路循环到停车。
           判据见 [onDrop] 的「点亮后 45 秒内被掐」。
           这里放在 ② 之后：BLE_UNLOCK / EXIT 是已完成动作的收尾，不受退避影响。 */
        if (now < forbidLightUntil) {
            /* 唯一豁免：**实时车况明确说已熄火**（15 秒窗，0x3D 或云端任一）。
               这条是为了「路边停车 → 熄火 → 5 分钟内想按微动开门」不被退避误伤；
               行驶中两个实时源都不会给出「已熄火」，所以豁免不了，安全不受影响。 */
            val clearlyOff = try {
                CarStateGate.engineOffBleMemo() == true || CarStateGate.engineOffCloudMemo() == true
            } catch (_: Throwable) {
                false
            }
            if (!clearlyOff) {
                if (needRelight) needRelight = false
                return Act.NONE
            }
        }

        // ③ 补点亮 = **同一轮点亮的失败重试**（不再承担"断链后恢复"的职责，见 [onDrop]）
        if (needRelight) {
            /* ★ 开关中途被关掉 ⇒ 放弃补点亮。否则"关了微动还发方向码"，
               用户会以为开关没生效。（静默期与 8 秒去重保留，不受影响。） */
            if (!enabled()) {
                needRelight = false
                return Act.NONE
            }
            if (now < lightRetryAt) return Act.NONE
            /* ★★★ 3.25.02（真车 14:45/14:51 实证）：
               **补点亮绝不能绕过信号闸 —— 这是「车响一声之后按微动没反应」的直接原因。**
                 · 14:45:24 首次点亮，RSSI=-88（状态 FAR）→ 车响了一声；
                 · 14:51:08 补点亮，RSSI=-79（还是 FAR）→ 车又响一声；
                 · 两次都在**人还没走到车边**就把方向码打出去。车机收到一帧普通遥控码，
                   只当「按了一下方向」执行（喇叭响），**没有进入遥控等待态**；
                   之后人贴到 -40 按门把手，车机根本不会掐链 ⇒ 微动判据永远拿不到输入。
               现在：信号没到 `micro.rssiMin` 就一直挂着 needRelight 等，
               人真走到门槛以内才补点亮 —— 那时点亮才建立得出遥控通道。 */
            /* ★ 3.26.14：补点亮同样不判信号/车况 —— 与首次点亮保持同一套口径。 */
            needRelight = false
            armed = true
            litThisLink = true
            /* ★ 3.25.08：保持期从「决定点亮」这一刻起算（不再只靠 markLightResult）——
               帧写出去要 600ms 左右，中间这一拍没有起点就会被旧值坑（见 [onDrop]）。 */
            lightStartedAt = now
            lightRetryAt = now + LIGHT_RETRY_MS
            lastNote = "点亮帧上次没写出去 → 重试这一轮点亮（不算新的一次靠近）"
            AppLog.add("[微动·遥控] ▶ $lastNote")
            return Act.LIGHT
        }

        /* ★★★ 3.25.06（用户定案）：
           「靠近的时候，达到微动阈值先拉一下云端。**如果车辆是熄火锁车 车速小于5
             就连接遥控通道。然后发送一次左转信号。等待微动。**」
           ★ 3.26.01 用户再收紧为「**车速<1，判定不了车辆熄火状态一律不进入通道**」。
           ⇒ ④ 的顺序按他说的排：
             ① 达到微动阈值（[rssiPass]）
             ② 先拉一次云端（[pullBeforeLight]）
             ③ 熄火 + 锁车 + 车速 < 1（[gatePass]，★ 3.26.01 起**判不出就拦**）
             ④ 连接遥控通道（0x40 → 0x10，由 Service 执行 [Act.LIGHT]）
             ⑤ 等待微动（通道只保持 [CHANNEL_HOLD_MS] 两分钟）
           本分支的执行条件。 */
        if (armed) return Act.NONE
        /* ★ 3.26.14：`noReArmUntilDrop`（必须走远再靠近）**不再参与点亮闸门**。
           保留字段本身：2 分钟到期 / 断链收尾时仍会置位，只用于日志与状态复位。 */
        /* ★★★ 3.26.15：**只有方案 2 连遥控通道。**
           方案 1（0x28 车况反转）不发任何遥控指令。 */
        if (microMode() != MODE_SUB_TURN) return Act.NONE
        /* ★ 3.26.14：一次连接只点一次 —— 断开重连才算新的一次。 */
        if (litThisLink) return Act.NONE
        if (now < lightRetryAt) return Act.NONE
        /* ★★★ 3.26.32：这台车已被判定「不支持 0x10」⇒ 一颗都不发。
           ★ 3.26.203：只有**两步点亮也连续两次被掐**（=2）才判死；=1 时放行，
             点亮流程改两步（0x40 进入遥控通道 + 0x10，见 BleScanService.microRemoteLight）。 */
        if (turnUnsupported() >= 2) {
            if (lastNote != "这台车不支持 0x10（已切 0x28 方案）→ 不发方向码") {
                lastNote = "这台车不支持 0x10（已切 0x28 方案）→ 不发方向码"
                AppLog.add("[微动·遥控] ⏸ $lastNote")
            }
            return Act.NONE
        }
        /* ★★★ 3.26.32（用户「**用户进入微动阈值 才能发 0x10**，没有进入阈值的禁止发」）：
           信号没进门槛就不发 —— 发了车机也不回执、不进遥控等待态，等于白甩一帧。 */
        run {
            val r = rssiNow()
            val min = rssiDropMin()
            if (r >= 0 || r < min) {
                val n = "还没进微动门槛（现在 " + (if (r >= 0) "无读数" else "${r}dBm") +
                    "，门槛 ${min}dBm）→ 不发 0x10，等人靠近"
                if (n != lastNote) {
                    lastNote = n
                    AppLog.add("[微动·遥控] ⏳ $n")
                }
                return Act.NONE
            }
        }
        /* ★★★ 3.26.32：微动动作后静默期不发 0x10（用户旧规矩，3.26.36 起 15 秒）。
           以前这一条在 Service 里执行 —— 结果 0x40 照发、通道以为亮了，实际没激活，
           白白吃掉 2 分钟保持期。现在**压根不许进入点亮**，把机会留给静默期过后。 */
        if (dirBlockedNow(now)) {
            val n = "微动动作后 ${DIR_LOCK_MS / 1000}s 内不发 0x10（还剩 ${(dirBlockLeftMs(now) + 999) / 1000}s）"
            if (n != lastNote) {
                lastNote = n
                AppLog.add("[微动·遥控] ⏸ $n")
            }
            return Act.NONE
        }
        /* ★★★ 3.25.08：服务刚重建 + 刚刚点过 ⇒ 不重复发（车机会不理并掉链）。 */
        if (rebuiltAt > 0L && now - rebuiltAt < REBUILD_SETTLE_MS &&
            lastLightAt > 0L && now - lastLightAt < REPEAT_LIGHT_GUARD_MS
        ) {
            if (lastNote != "刚重建完且 45s 内已点亮过 → 等这一轮过去再点") {
                lastNote = "刚重建完且 45s 内已点亮过 → 等这一轮过去再点"
                AppLog.add("[微动·遥控] ⏸ $lastNote（重建后 ${(now - rebuiltAt) / 1000}s，" +
                    "上次点亮 ${(now - lastLightAt) / 1000}s 前）")
            }
            return Act.NONE
        }
        if (!enabled()) return Act.NONE
        if (now - liveSince < LIVE_STABLE_MS) return Act.NONE

        armed = true
        litThisLink = true
        /* ★ 3.25.08：起点写在「决定点亮」这一拍。 */
        lightStartedAt = now
        lightRetryAt = now + LIGHT_RETRY_MS
        lastNote = "已连接 + 已熄火 + 信号进门槛 → 发一次 0x10"
        AppLog.add("[微动·遥控] ▶ $lastNote")
        return Act.LIGHT
    }

    /**
     * 车况闸（点亮 / 掐链式微动共用）。
     *
     * ★★★ 3.26.01（用户 2026-11-23「**判定不了车辆熄火状态 一律不进入通道**」）：
     *
     * ## 判据从「判不出就放行」改成「判不出就拦」
     *   3.25.x 的口径是：判不出（null）时放行，理由是"点亮只是发一条方向码、车不会动"，
     *   而拦死会让「一次车况都没拉到」的新装用户整条微动全废。
     *   用户现在明确否掉这个权衡：**判不出 = 不进通道**。理由很直：
     *   遥控通道不是"发一条方向码"这么轻 —— 车会「嘀」一声、整台车进入遥控待命，
     *   这时候如果车其实在通电/蠕行，风险不由 App 承担。可疑就不动，是唯一可解释的行为。
     *
     * ## 四条必须逐条明确成立（任一"不知道"都算不成立）
     *   ① **车速** 读到实数，且 `< 1 km/h`；
     *   ② **熄火** 由实时源明确说"已熄火"（0x3D 15 秒内，或云端 brief 15 秒内）；
     *      `engineOffMemo()` 的 15 分钟长记忆**不能**当"已熄火"的证据（可能来自十几分钟前），
     *      但它说"未熄火"时仍然拦（那一半是安全的）；
     *   ③ **已上锁** 明确读到 `true`；
     *   ④ 以上三条都是"明确成立"，不是"没读到就不管"。
     *
     * ## 代价（必须说清）
     *   现拉云端失败 / 车机不推 0x3D / 云端 brief 过期 ⇒ **这一轮就不点亮**，
     *   用户看到的是"走到车边，车没反应"。日志里会写明是哪一项判不出来。
     *   这是用户拍板接受的代价：宁可不动，也不在不知道车况的时候发方向码。
     *
     * @param strict `true` = **点亮前的准入**：任何一项"判不出"都不放行（用户 3.26.01 口径）。
     *               `false` = **通道亮着时的巡检**：只拦"明确不满足"（未熄火/没锁/在动），
     *               不拦"判不出" —— 否则云端 brief 一过 20 秒新鲜窗，通道就会被自己拆掉，
     *               2 分钟保持期直接变成 20 秒。
     * @param forLock ★★★ 3.26.48：本次动作是**锁车方向**（pendingAction=="lock"）。
     *               锁位条款按方向分流：解锁方向「车没锁」拦（没锁不用解）；
     *               锁车方向「车没锁」是**前提**不是错，改成明确「已锁」才拦
     *               （微动锁车=人站在车边按把手想落锁，被「车没锁」反拦是 995 之前
     *               老钥匙锁车全灭的第三根链条）。熄火/车速两条与方向无关，不分流。
     * @return null = 放行；否则是拦截原因（说人话，直接进日志）。
     */
    private fun stateBlockReason(strict: Boolean = true, forLock: Boolean = false): String? {
        /* ★★★ 3.25.04（行驶中弹「遥控驾驶暂停使用」事故，PLATE_0028 / 3.24.93）：
           **原来的第一句用的是 15 分钟长记忆，这是事故的直接原因。**

           `engineOffMemo()` 是为「启动/熄火自学习复核」设计的，窗口 15 分钟
           （要跨整段行程判「这一趟动作有没有生效」）。拿它当安全闸等于：
             · 车 14:38 熄火 → 记忆 = 已熄火；
             · 14:43 人已经开出去几公里，记忆还是「已熄火」；
             · 微动点亮 → 发方向码 → 车机弹「为了安全 遥控驾驶暂停使用」并掐链；
             · 掐链 ⇒ armed 清空 ⇒ 重连后又点亮 → **每 14 秒一次，一路弹到停车**。
           现场日志：14:43:56 / 14:44:10 / 14:44:24 三次点亮，每次断链前 RSSI=-40。

           ⇒ 3.25.04 起**实时结论优先**：15 秒窗的 0x3D（[CarStateGate.engineOffBleMemo]）
             与云端 brief（[CarStateGate.engineOffCloudMemo]）任何一个说「未熄火」就拦。
           ⇒ 3.26.01 起再加一条：**两个实时源都没说"已熄火"也不放行**。 */
        /* ★★★ 3.26.79（用户 2026-11-26「把用车速判定的前置条件全部取消。云端车速判定很容易导致误判」）：
           **车速闸整段删除。** 原来这里是第一句：
             · `speed >= 1 km/h` ⇒ 判「车辆行驶中」→ 拦；
             · 读不到车速（云端没有 / 过期）且状态帧没说未启动 ⇒ 也拦。
           实测这两个都是误判源：云端 `speed` 是快照，会带上一段行程的残值
           （3.22.07 实证：熄火锁车 19 秒后云端报 38 km/h），人站在车边按把手
           会被判成"车在跑"，整条微动直接废掉；网络差时更是常年"车速读不到"。
           ⇒ 车速不再参与微动闸门。「车在不在跑」由下面的实时源保证：
             0x28 未启动（2Hz）、0x23/0x32/0x36 电源挡位（[CarStateGate.poweredFresh]）、
             0x3D / 云端熄火记忆。三者任一说"在通电"就拦，比车速更快也更准。 */
        val stopped = try { CarStateGate.autoStoppedFresh() } catch (_: Throwable) { null }
        /* ★★★ 3.26.66（工单 QL-20261126-001「蓝牙能获取车况为什么不用」）：
           **0x36 p[1] / 0x32 p[4] / 0x23 的电源挡位，车机 2Hz 实推，比云端快、比长记忆准。**
           这条之前漏了：只看 0x3D（本车不推 ⇒ 恒 null）与云端 memo（不刷新就 null），
           最后落到 15 分钟长记忆上 —— 记忆里还是「已熄火」就放行。
           现场：0x36 电源=3 + 云端「发动机开」，微动照样下发 0x07。
           [CarStateGate.poweredFresh] 本来就是三源合一（v>=2 即通电），只是没人在这道闸里调它。 */
        val pw = try { CarStateGate.poweredFresh(15_000L) } catch (_: Throwable) { null }
        if (pw == true) return "车在通电/启动（${CarStateGate.powerWhy}）"
        if (pw == null && strict && stopped != true) {
            return "启动态读不到（0x23/0x36/0x32 都没有 15 秒内的帧）"
        }
        val bleOff = try { CarStateGate.engineOffBleMemo() } catch (_: Throwable) { null }
        if (bleOff == false) return "车还在通电（未熄火·0x3D 实时）"
        val cloudOff = try { CarStateGate.engineOffCloudMemo() } catch (_: Throwable) { null }
        if (cloudOff == false) return "车还在通电（未熄火·云端实时）"
        val off = try { CarStateGate.engineOffMemo() } catch (_: Throwable) { null }
        if (off == false) return "车还在通电（未熄火·长记忆）"
        /* ★ 3.26.01：**熄火必须被实时源明确证实**。
           长记忆（`off == true`）不参与这一句 —— 它可能来自十几分钟前，等于"不知道"。
           ⚠ 只在 `strict` 下拦：巡检时数据过期不代表车况变了，见函数注释。
           ★ 3.26.09：0x28 的 `新能源启动=0 && 燃油启动=0` 也算实时源（2Hz，比 0x3D 可靠）。 */
        if (bleOff != true && cloudOff != true && stopped != true) {
            if (strict) return "熄火状态确认不了（15 秒内没有实时的熄火读数）"
        }
        val locked = try { MicroSwitchGate.lockedNow() } catch (_: Throwable) { null }
        if (locked == null) {
            /* ★★★ 3.26.09：**锁位没有本地实时源，但「未启动」已经足够安全**。
               0x28 只带档位/启动态/门/微动，没有锁位（锁位在 0x3D / 0x32 / 云端）。
               以前这里一刀切「判不出就拦」⇒ 云端快照一过期，微动整条废掉，
               人站在门前 5 秒就是等这一条。
               现在：状态帧明确说「未启动」⇒ 车不可能在跑 ⇒ 点亮通道不会弹报警、
               也不会把车开走；此时锁位判不出只记日志，不拦。
               （车真没锁也不影响：车本来就开着，点一下通道没有任何副作用。） */
            if (stopped != true) {
                if (strict) return "锁车状态确认不了（三路来源都没读到）"
            }
        } else if (locked == false) {
            /* ★★★ 3.26.48：「车没锁」只拦**解锁**方向 —— 没锁本来就不需要解。
               锁车方向恰恰需要车没锁，原来不分方向一律拦，
               老钥匙/DK 的微动锁车全被这条反拦死。 */
            if (!forLock) return "车没锁"
        } else if (locked == true && forLock) {
            return "车已上锁，无需再锁"
        }
        return null
    }

    /**
     * ★★★ 3.26.09：**0x23 微动事件直通 —— 车机一推「把手按下」，立刻用活连接发 0x05 解锁。**
     *
     * ## 为什么这条路比现在快 2 秒以上
     * 现在（3.26.08）收到 0x23 之后什么都不做，要等车机把 BLE 掐掉（status=19）才判微动，
     * 判完再走云端 unlock（现场 705ms）。而 0x23 到掐链之间还有 0.8~1 秒 —— 全是白等。
     * 实测（diag 11-23 17:46）：
     *   17:46:46 车机推 `A5 5A 23 … 微动=01`（这就是「按了」的硬信号）
     *   17:46:47 才掐链 → 云端 unlock 705ms 受理
     * ⇒ 收到 0x23 的**当拍**就发 0x05，链路还是活的，能省掉「等掐链 + 云端往返」。
     *
     * ## 四道闸（与 [onDrop] 的口径一致，不新编）
     *   ① 信号到门槛（人确实贴在车边）—— [rssiPass]
     *   ② 车况闸通过（未启动 / 不在行驶 / 不是明确未锁）—— [stateBlockReason]
     *   ③ 8 秒去重 —— 同一次按压只解一次；也挡住随后 [onDrop] 的云端补发
     *   ④ 静默期 —— 刚解过锁不再连发
     *
     * ⚠ **不要求通道点亮**：如果车机没点亮也会推 0x23，这一条就顺手把「要不要发左转」
     *   这个问题验掉了（日志会写「未点亮」）。不推就照旧走点亮那条路，两不耽误。
     *
     * @param rssi 当前 RSSI（[com.qinl.car.pub.bluetooth.BleDirectSession.rssi]）
     * @return true = 已经排上蓝牙解锁
     */
    /** ★ 3.26.16：统一的「抓到微动 → 立刻蓝牙发码」入口（三方案共用，无云端）。 */

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.39（用户 2026-11-24 口径）：**老钥匙微动方向状态机** —— 与 DK 分开。

       ## 3.26.96 修订：**能拿到 0x32 锁态的，先信真值，状态机退回兜底**

       原判据（3.26.39）写的是「老钥匙蓝牙链没有锁态真值（0x23 无锁字段 / 0x28 不回 /
       0x32 无 so 帧函数）」。这条在 3.26.36 之后已经不成立了 —— 老钥匙订阅改成 so 密封
       的 0x23 + 0x28 + 0x32 + 0x36，0x32 的 p[2] 就是锁态（0x00 已上锁 / 0x0F 已解锁），
       1~2Hz 连推；3.26.71 还加了按本车标定的映射（CabinCalib.mapLock）。

       现场（QL-20261127-009 PLATE_0043，3.26.88）：熄火下车按把手，0x32 每一帧都是
       `32 00 0F 0F 01 …`（已解锁），方向状态机却因为没有「车内→车外」的翻转沿
       （连上时人已经下车、门已全关）停在默认值「解锁」⇒ 用户要锁车，App 发了 0x05
       解锁。车机同一份 0x32 在 12:33:27 发 0x07 之后 8 秒就翻成 `32 00 00 0F …`（已上锁）
       —— 真值不但有，而且准。

       ⇒ 方向优先级改为：
         ① 0x32 实时锁态（15 秒窗，覆盖一次断链重连）→ 取反当动作方向；
         ② 拿不到（本车不推 0x32 / 超过 15 秒没帧）→ 退回 3.26.39 事件状态机。

       事件状态机保留（它管的是「没有真值」的车型）：
         · 下次微动 = **锁车**：车内→车外 且 已熄火（人刚下车按把手是想锁车）
         · 下次微动 = **解锁**：信号断开 / 任意途径检测到门锁 / App 任一途径发出过锁车指令
         · 默认解锁方向（缺省按「已锁→按把手解锁」的安全默认）
       DK 车不受影响（本来就走 lockedFresh 真值，保持 3.26.30 判法）。
       ══════════════════════════════════════════════════════════════════════ */

    const val DIR_UNLOCK: Int = 0
    const val DIR_LOCK: Int = 1

    /** 下次微动的动作方向：0 = 解锁（默认）/ 1 = 锁车。 */
    @Volatile private var legacyDir: Int = DIR_UNLOCK

    /** 老钥匙判定（与 CarActionRunner:519 同口径：只认 keyFamily=="legacy"）。 */
    private fun isLegacyCar(): Boolean = try {
        com.qinl.car.pub.CredentialManager.keyFamily() == "legacy"
    } catch (_: Throwable) { false }

    /** 方向名（日志用）。 */
    private fun dirName(d: Int): String = if (d == DIR_LOCK) "锁车" else "解锁"

    private fun setLegacyDir(d: Int, why: String) {
        if (legacyDir == d) return
        legacyDir = d
        AppLog.add("[微动·遥控] ⟳ 方向状态机 → 下次微动=「${dirName(d)}」（$why）")
    }

    /** 车内 → 车外 且 已熄火（CarStateGate.recordCabin23 翻转沿调用）。 */
    fun onLegacyCabinExitOff() {
        if (!isLegacyCar()) return
        setLegacyDir(DIR_LOCK, "车内→车外 且 已熄火")
    }

    /** 任意途径检测到门锁 = 已锁（CarStateGate.noteLock(true) 调用，云端/蓝牙 brief 落库）。 */
    fun onLegacyLockedSeen() {
        if (!isLegacyCar()) return
        setLegacyDir(DIR_UNLOCK, "任意途径检测到门锁=已锁")
    }

    /** App 任一途径发出过锁车指令（BleDirectSession 0x07 写帧成功调用）。 */
    fun onLegacyLockSent() {
        if (!isLegacyCar()) return
        setLegacyDir(DIR_UNLOCK, "App 已发出锁车指令")
    }

    /**
     * ★★★ 3.26.96：0x32 实时锁态（15 秒窗）。null = 本车不推 0x32 / 太久没帧。
     *
     * 为什么是 15 秒：微动按压的常态就是车机掐链，一次断链 + 重连实测 3~5 秒
     * （QL-20261127-009 12:32:41 断 → 12:32:45 重连），5 秒窗会在按压那一刻刚好过期；
     * 15 秒和 DK 侧 [CarStateGate.lockedFresh] 的绝对时效同口径。
     * **只用 0x32，不掺云端 brief** —— 车机离线时云端是冻结快照（3.26.95 的教训）。
     */
    private fun legacyLiveLock(): Boolean? = try {
        com.qinl.car.pub.CarStateGate.lockedLiveFresh(15_000L)
    } catch (_: Throwable) {
        null
    }

    /**
     * 老钥匙：下一次微动要不要走「锁车」方向。
     * 优先 0x32 真值取反；拿不到才退回事件状态机 [legacyDir]。
     */
    private fun legacyWantLock(): Boolean {
        val live = legacyLiveLock()
        return if (live != null) !live else (legacyDir == DIR_LOCK)
    }

    /**
     * 老钥匙微动的动作方向。DK 车不走这里（见 [pendingActionLockedNow]）。
     * @return "lock" / "unlock"
     */
    private fun legacyPendingAction(): String = if (legacyWantLock()) "lock" else "unlock"

    /**
     * 动作方向判定（老钥匙 / DK 分流）。
     * · 老钥匙 → 事件状态机 [legacyDir]（无锁态真值可用）；
     * · DK     → 0x32/云端新鲜锁态取反（3.26.30「锁位相反」原判法）。
     */
    private fun pendingActionLockedNow(): Boolean? {
        return if (isLegacyCar()) {
            /* 语义提醒：老钥匙这里返回的是「要不要锁」，不是「车锁没锁」——
               调用点的老钥匙分支按这个语义写文案。3.26.45 就是在这里被反写过一次。 */
            legacyWantLock()
        } else {
            try { com.qinl.car.pub.CarStateGate.lockedFresh(15_000L) } catch (_: Throwable) { null }
        }
    }

    private fun beginBleUnlock(src: String, now: Long) {
        /* ★★★ 3.26.86（用户 2026-11-27）：「微动阈值现在只生效了进入 —— 一旦进入后人远离，
           微动一直处于检测状态。通道激活后没办法取消，但可以在人离开这个阈值时
           拦截掉微动控制指令。」

           ## 为什么必须补这一道
             `micro.rssiMin` 原来只用在两处：**进通道**（[rssiPass]）和**断链回执判定**
             （[onDrop] 的 `byDrop`）。而 0x28「车况反转（车被碰醒）」与
             [onMicroPressed] 这条直发路径**完全不看距离** —— 人已经走回家/进商场，
             手机与车的连接还在（车机维持着遥控等待态），这时别人碰一下车、洗车工拉一下门把手，
             车机照样推微动事件 ⇒ 我们照样发 0x05 解锁。这是真正的误解锁风险。

           ## 判据只用现成的门槛，不新编
             设置页文案本来就写着「按门把手那一下也按这个值判『你人在车边』」
             （AdvancedConfig `micro.rssiMin`），实测也标定过：贴车边 -34~-45、
             隔一扇车门 -55~-70、走出几米 -90 以下。⇒ 信号低于门槛 = 人不在车边，
             这一次微动不该执行。

           ## 为什么放在这里（而不是各个调用点）
             [onFrame28] / [onMicroPressed] / 旧接口 [Sink.onMicroUnlock] 三条路最后都汇到
             本函数；闸设在这里，一处覆盖全部，也不会漏掉以后新加的触发源。

           ## 无效读数（100）不拦
             `rssiNow()` 返回非负 = 链路没读数。判不出距离不等于人走远，
             而且这时蓝牙本来就写不出去；保持原行为（交给后续链路失败处理）。

           ⚠ 拦截**不占** [lastFireAt] 去重位 —— 人走回来 3 秒内再按，必须还能正常解锁。 */
        val rFar = rssiNow()
        val lineFar = rssiDropMin()
        if (rFar < 0 && rFar < lineFar) {
            lastNote = "抓到微动（$src）但信号 ${rFar}dBm 低于门槛 ${lineFar}dBm（人已离开）→ 拦截，不发任何指令"
            AppLog.add("[微动·遥控] ⏸ $lastNote")
            return
        }
        lastFireAt = now
        /* ★★★ 3.26.60（工单 QL-20261125-001）：抓到微动 = 人在车边。
           先登记位置前提，再做方向判定 —— 后面任何一条分支 return 都不影响这条证据。
           ★★★ 3.26.93：调用挪到方向判定之后（见下方），让业务层知道本次是不是解锁方向。 */
        pendingBleUnlock = true
        pendingBleAt = now
        /* ★ 3.26.18：先占住「正在发」这个位，随后 [tick] 就不会再排一次（防重复 0x05）。
           发失败时 [markBleUnlockResult] 会把它放回 false 并排 3 秒后重试。 */
        bleUnlocking = true
        bleRetryAt = 0L
        micro23Issued = false
        /* ★★★ 3.26.30（用户「执行锁位相反的指令」）+ ★★★ 3.26.39（老钥匙方向状态机）：
           锁着发解锁、开着发上锁；读不到按解锁兜底。
           DK 用 0x32/云端新鲜锁态；老钥匙用事件状态机（见 [legacyDir]）。 */
        val lockedNow: Boolean? = pendingActionLockedNow()
        /* ★★★ 3.26.45（PLATE_0031「按微动是锁车，没有解锁」diag-20261124-222039）：
           **老钥匙方向被 DK 语义反写 —— 本行原来只有 DK 的判断**
           （lockedNow==false ⇒ 车未锁 ⇒ 上锁），而老钥匙的 lockedNow 来自
           方向状态机（legacyDir==DIR_LOCK），语义相反：lockedNow==false 恰恰是
           状态机判了「解锁」。结果老钥匙车每次抓到微动，决策文案写「发解锁 0x05」、
           pendingAction 却被写成 "lock" → microRemoteBleUnlock 执行 microDirectLock
           → 发 0x07 锁车 —— 用户按一下把手，车反而锁上了。
           修复：老钥匙直接用 [legacyPendingAction]（状态机的本意），DK 保持原判法。 */
        pendingAction = if (isLegacyCar()) legacyPendingAction()
        else if (lockedNow == false) "lock" else "unlock"
        /* ★★★ 3.26.60 / 3.26.93（工单 QL-20261125-001 / QL-20261127-007）：
           抓到微动 = 人在车边 → 登记锁车位置前提。
           解锁方向同时请求业务层把 FAR 归位 NEAR（否则远离确认窗永远不建）；
           锁车方向只登记前提，不翻状态。 */
        markNearProof(src, pendingAction == "unlock")
        lastActionWhy = if (isLegacyCar()) {
            /* ★ 3.26.96：先看 0x32 真值有没有参与，日志里要能一眼分出是哪条判据。 */
            val live = legacyLiveLock()
            when {
                live == false -> "0x32 实时锁态=已解锁 → 发上锁 0x07（直锁，不走联动）"
                live == true -> "0x32 实时锁态=已上锁 → 发解锁 0x05"
                lockedNow == true -> "方向状态机=锁车（车内→车外 且 已熄火）→ 发上锁 0x07（直锁，不走联动）"
                lockedNow == false -> "方向状态机=解锁（断链/检测到已锁/发过锁车指令）→ 发解锁 0x05"
                else -> "方向状态机读不到 → 按解锁 0x05 兜底"
            }
        } else {
            when (lockedNow) {
                true -> "锁位=已上锁 → 发解锁 0x05"
                false -> "锁位=已解锁 → 发上锁 0x07（直锁，不走联动）"
                null -> "锁位读不到 → 按解锁 0x05 兜底"
            }
        }
        /* ★★★ 3.26.66（工单 QL-20261126-001）：**锁车方向必须先过车况闸。**
           3.26.16 定的是「抓到就发」——那是为了解锁速度，方向也是解锁；
           锁车方向沿用同一条「不判车况」，就会在未熄火时也照发 0x07，
           用户看到的就成了「按门把手锁了车，但车没熄」。
           解锁方向不判，保持抓到手就发的速度（红线：不许拖慢解锁）。 */
        if (pendingAction == "lock") {
            val block = try {
                stateBlockReason(strict = false, forLock = true)
            } catch (_: Throwable) { null }
            if (block != null) {
                pendingBleUnlock = false
                bleUnlocking = false
                lastNote = "微动锁车被车况闸拦下（$block）→ 不发"
                AppLog.add("[微动·遥控] ✗ $lastNote")
                return
            }
        }
        /* ★★★ 3.26.27（用户「发出解锁后静默期内不能再发 0x10」，3.26.36 起 15 秒）：从**动作确定**这一刻起算，
           不等发成功 —— 车机掐链就发生在这一两秒，等结果再算会漏掉最关键的窗口。 */
        dirBlockedUntil = now + DIR_LOCK_MS
        /* ★★★ 3.26.16（用户 2026-11-23「不走云端通道」）：**不设云端兜底。**
           写不成就等重连，120 秒内一直重试蓝牙；到点只记失败，绝不转云端。 */
        lastNote = "抓到微动（$src）→ $lastActionWhy（不走云端，${DIR_LOCK_MS / 1000}s 内不发 0x10）"
        AppLog.add("[微动·遥控] ✓ $lastNote")
        /* ★ 3.26.16：示波器打一根「微动」竖线 —— 在抓到的那一刻打，
           不是等解锁成功才打（这样失败也能在波形上看见）。 */
        try {
            BleScanService.scopeAddTrigger(now, "micro")
        } catch (_: Throwable) {}
        /* ★★★ 3.26.63（用户「云端发送 蓝牙发送 默认蓝牙 选哪个就直接用哪个」）：
           发送通道选「云端」→ 方向指令直接走云端，蓝牙 0x05/0x07 一帧不发。
           方向判定/车况闸/去重/静默全部照旧（都在到达这里之前完成）。 */
        if (sendChannel() == CH_CLOUD) {
            pendingBleUnlock = false
            bleUnlocking = false
            lastNote = "抓到微动（$src）→ $lastActionWhy（发送通道=云端）"
            AppLog.add("[微动·遥控] ✓ $lastNote")
            sendViaCloud(pendingAction, src)
            return
        }
        /* ★★★ 3.26.18（用户「解锁要立马发。不要有延迟」）：
           **就在这个回调里把 0x05 交出去**，不等 500ms 采样巡检。
           实测 20:53:41 抓到 → 20:53:46 才写，5 秒全耗在「等巡检 + 等重连」上。 */
        val s = sink
        if (s != null) {
            try {
                s.onMicroBleNow(src)
            } catch (t: Throwable) {
                AppLog.add("[微动·遥控] 立即下发异常：${t.javaClass.simpleName} ${t.message}")
            }
        } else {
            /* 服务没绑上（极少见）⇒ 交回巡检那条路，不要把 bleUnlocking 卡死。 */
            bleUnlocking = false
        }
    }

    /** 0x28「未就绪」记忆：-1 未知 / 0 就绪 / 1 未就绪。 */
    @Volatile private var last28NotReady = -1

    /**
     * ★★★ 3.26.15 方案 1 的判据：**0x28 从「未就绪」跳到真实值 = 车被人碰醒了。**
     *
     * 实测（2026-11-23 19:18:07 → 19:18:08，`_fz1918`）：
     * ```
     * 沉睡：新能源启动=255 档位态=FF 门=3F   （2Hz 连推，全同）
     * 苏醒：新能源启动=0   档位态=01 门=00   ← 同一秒三字段一起落地
     * ```
     * 用户确认「车况变化的那一次，就是我按微动导致的」。
     *
     * 为什么不用 0x23：0x23 是事件帧，要么被基线吃掉、要么被掐链时机拖走；
     * 0x28 是 2Hz 周期帧，跳变稳、可重复、不依赖通道。
     *
     * ⚠ 首次连上时如果车已经是醒着的（18:36 那种），不会出现跳变 ⇒ 本方案不触发。
     */
    fun onFrame28(notReady: Boolean, now: Long = System.currentTimeMillis()) {
        val prev = last28NotReady
        last28NotReady = if (notReady) 1 else 0
        if (microMode() != MODE_SUB_WAKE) return
        if (!enabled()) return
        /* 只认「未就绪 → 就绪」这一个方向，必须见过一次未就绪。 */
        if (prev != 1 || notReady) return
        if (lastFireAt > 0L && now - lastFireAt <= DEDUP_MS) return
        if (now < muteUntil) return
        beginBleUnlock("0x28 车况反转（车被碰醒）", now)
    }

    /**
     * ★★★ 3.26.15 方案 2 的入口：帧里的微动位变成按下值 → 蓝牙 0x05。
     *
     * @param src 0x28 / 0x23，只用于日志
     */
    fun onMicroPressed(src: String, now: Long = System.currentTimeMillis()): Boolean {
        /* ★★★ 3.26.16（用户 2026-11-23）：「三个方案都是如此。只要抓到了微动状态变化
           直接发解锁指令，发蓝牙的。直接发送优先级最高。」
           ⇒ 不再按方案分流、不再等静默期、不再判车况。
           这里只留 2 秒去重：同一帧重复回调（收到一次 01 会有多条日志路径）不该解两次。 */
        if (!enabled()) return false
        if (lastFireAt > 0L && now - lastFireAt <= MICRO_DEDUP_MS) return false
        beginBleUnlock(src, now)
        return true
    }

    fun onMicroEvent23(rssi: Int): Boolean {
        val now = System.currentTimeMillis()
        if (!enabled()) return false
        /* ★★★ 3.26.15：**只服务方案 2。** 方案 1/3 不碰 0x23 解锁。 */
        if (microMode() != MODE_SUB_TURN) return false
        /* ★★★ 3.26.15 撤掉 3.26.13 的「3 秒自家回响窗」。
           反证在 18:36 包：0x10 于 18:35:23 发出，0x23 直到 18:36:11 才来（47.6s）。
           如果 0x10 会回响，那一秒就该回来。⇒ 0x23 就是**人按把手**的事件帧，
           按协议它就是微动来源。原来那三条「1 秒内」的样本，
           是我们点亮的那一刻人正好在按把手。 */
        if (rssi >= 0 || rssi < rssiDropMin()) {
            lastNote = "0x23 微动事件：信号 ${rssi}dBm 未到门槛 ${rssiDropMin()}dBm → 不解锁"
            AppLog.add("[微动·遥控] ⏸ $lastNote")
            return false
        }
        if (lastFireAt > 0L && now - lastFireAt <= DEDUP_MS) {
            lastNote = "0x23 微动事件：${(now - lastFireAt) / 1000}s 内刚解过 → 忽略（去重 ${DEDUP_MS / 1000}s）"
            AppLog.add("[微动·遥控] ⏸ $lastNote")
            return false
        }
        if (now < muteUntil) return false
        /* ★★★ 3.26.48：**先定方向、再过闸** —— 车况闸的锁位条款按方向分流（forLock）。
           锁车发 0x07 直锁是安全方向，strict「判不出就拦」只适用于点亮准入；
           锁车这里用巡检语义（strict=false）：「明确未熄火/行驶中/已锁」照拦，判不出放行。
           老钥匙 0x28 不回 ⇒ stopped 恒 null，strict 会把锁车方向恒拦死（P0-3 的另一半）。 */
        val lockedE: Boolean? = pendingActionLockedNow()
        /* ★ 3.26.30：锁位相反（锁着开 / 开着锁）。
           ★ 3.26.39：老钥匙走方向状态机（分流在 [pendingActionLockedNow] 内）。
           ★ 3.26.45：老钥匙方向不能用 DK 语义判，否则状态机判「解锁」会被反写成
             "lock"（PLATE_0031 现场）。 */
        pendingAction = if (isLegacyCar()) legacyPendingAction()
        else if (lockedE == false) "lock" else "unlock"
        val forLock = pendingAction == "lock"
        val block = try {
            stateBlockReason(strict = !forLock, forLock = forLock)
        } catch (_: Throwable) { null }
        if (block != null) {
            lastNote = "0x23 微动事件被车况闸拦下（$block）→ 不发"
            AppLog.add("[微动·遥控] ✗ $lastNote")
            return false
        }
        lastFireAt = now
        muteUntil = now + MUTE_AFTER_UNLOCK_MS
        pendingBleUnlock = true
        pendingBleAt = now
        bleUnlocking = false
        bleRetryAt = 0L
        micro23Issued = true
        lastActionWhy = if (isLegacyCar()) {
            /* ★ 3.26.96：与 [beginBleUnlock] 同一套判据/文案，别只改一处。 */
            val live = legacyLiveLock()
            when {
                live == false -> "0x32 实时锁态=已解锁 → 发上锁 0x07（直锁，不走联动）"
                live == true -> "0x32 实时锁态=已上锁 → 发解锁 0x05"
                lockedE == true -> "方向状态机=锁车（车内→车外 且 已熄火）→ 发上锁 0x07（直锁，不走联动）"
                lockedE == false -> "方向状态机=解锁（断链/检测到已锁/发过锁车指令）→ 发解锁 0x05"
                else -> "方向状态机读不到 → 按解锁 0x05 兜底"
            }
        } else {
            when (lockedE) {
                true -> "锁位=已上锁 → 发解锁 0x05"
                false -> "锁位=已解锁 → 发上锁 0x07（直锁，不走联动）"
                null -> "锁位读不到 → 按解锁 0x05 兜底"
            }
        }
        dirBlockedUntil = now + DIR_LOCK_MS
        /* ★★★ 3.26.60（工单 QL-20261125-001）：0x23 微动事件 = 按了把手 = 人在车边。 */
        markNearProof("0x23 微动事件(${rssi}dBm)", pendingAction == "unlock")
        /* ★★★ 3.26.63：发送通道选「云端」→ 按方向直接走云端，蓝牙一帧不发。
           markNearProof 已在分流前完成（原位置上移）。 */
        if (sendChannel() == CH_CLOUD) {
            lastNote = "0x23 微动事件 → 云端发送（发送通道=云端；" +
                (if (armed) "通道已点亮" else "**通道未点亮也收到了 0x23**") + "，${rssi}dBm）"
            AppLog.add("[微动·遥控] ✓✓ $lastNote")
            sendViaCloud(pendingAction, "0x23 微动事件(${rssi}dBm)")
            return true
        }
        if (armed) {
            needExit = true
            exitReqAt = now
            exitAt = now + 4_000L
        }
        lastNote = "0x23 微动事件 → 立刻蓝牙 0x05 解锁（不等掐链、不走云端；" +
            (if (armed) "通道已点亮" else "**通道未点亮也收到了 0x23**") + "，${rssi}dBm）"
        AppLog.add("[微动·遥控] ✓✓ $lastNote")
        return true
    }

    /** 首次点亮前的车况闸门（包装 [stateBlockReason]）。 */
    private fun gatePass(): Boolean {        val why = stateBlockReason()
        if (why != null) {
            lastNote = "$why → 不点亮"
            return false
        }
        return true
    }

    /**
     * ★★★ 3.26.27（用户 2026-11-24「**车辆 D 和 R 挡不能再激活遥控通道了**」）：
     * **唯一的点亮前置条件** —— 明确看到在 D / R 挡就绝不进通道，其余（车速/熄火/锁位）一概不判。
     *
     * 两个来源，从硬到软：
     *   ① `0x32 p[10]` / `0x36 p[2]` 的档位（用户指定）—— 1=P 2=R 3=N 4=D；
     *   ② `0x23` 的行驶推断（电源挡位≥3 且 不允许遥控行驶=0）—— 档位帧还没来时的兜底。
     * 任一明确成立就拦；全都判不出 ⇒ 放行（守住 3.26.14「先取消所有前置条件」）。
     *
     * ★★★ 3.26.28（用户 2026-11-24「**不要判断云端车速**」）：**云端 speed 这一条已删。**
     * 理由：云端车况是快照，`time` 不同步时会带着上一段行程的残值（3.24.55 已经吃过一次亏：
     * 停车后 speed 还挂着十几分钟前的读数），拿它拦点亮等于「停车了也不让进门」。
     * 档位是车机 2Hz 实时推的，比云端硬。
     *
     * @return null = 放行；否则是拦截原因
     */
    /**
     * 现在能不能发 0x10。**只看 0x23 主状态帧**，不看遥控通道推的 0x32/0x36。
     *
     * ★★★ 3.26.30（用户 2026-11-24「**不要按照订阅的遥控状态来判断能不能发 0x10**」）：
     * `0x32 / 0x36` 是**遥控通道（RPA TCP）起来之后**才有内容的状态帧 ——
     * 通道没开时它们要么没有、要么还是上一轮的旧值。拿它们判「能不能点亮」等于
     * 先有鸡还是先有蛋：越判越点不亮。⇒ 整条判据退回只吃 `0x23`：
     *   ① 行驶推断：电源挡位 ≥ 3 且 允许遥控行驶 = 0（协议标定口径）；
     *   ② 启动态 + 判在车内（死规矩「启动 + 非 P/N + 车内不发 0x10」在没有真档位时的等价形式）。
     *
     * @return null = 放行；否则是拦截原因
     */
    private fun drivingBlockReason(now: Long): String? {
        /* ① 启动状态：**一律拦**（用户「启动状态一律拦截 0x10，不管车内外」）。
           三源合并：0x23 i1 / 0x36 p[1] / 0x32 p[4]，任一说启动就拦。
           读不到也拦 —— 刚连上还没收到帧的时候，就是 08:29:45 那次「刚建立连接就发左转」的根因。 */
        val powered = try { CarStateGate.poweredFresh(15_000L) } catch (_: Throwable) { null }
        if (powered == true) {
            return "启动状态（${CarStateGate.powerWhy}）→ 死规矩：不发 0x10"
        }
        if (powered == null) {
            return "启动状态读不到（0x23/0x36/0x32 都没有 15 秒内的帧）→ 不发 0x10"
        }
        /* ② 档位 R(2) / D(4)：一律拦（用户点名）。真档位来自 0x36 p[2] / 0x32 p[10]。 */
        val g = try { CarStateGate.gearFresh(15_000L) } catch (_: Throwable) { null }
        if (g == 2) return "档位=R（R 挡）→ 不发 0x10"
        if (g == 4) return "档位=D（D 挡）→ 不发 0x10"
        /* ③ 行驶推断：电源挡位 >= 3 且 允许遥控行驶 = 0（协议标定口径）。
           ⚠ 不能单用「允许遥控行驶=0」：**熄火时它也是 0**（`_083319` 08:31:40
             `23 01 00 00 01 00 3E 00`，i5=00）—— 单判会把车外锁车那条路堵死。 */
        try {
            if (CarStateGate.drive23Maybe(15_000L) == true) {
                return "0x23 行驶推断：${CarStateGate.drive23Why}"
            }
        } catch (_: Throwable) {}
        return null
    }

    /** 给 Service 侧的最后一刻复判用（口径与 [drivingBlockReason] 完全一致）。 */
    fun dirGateReason(now: Long = System.currentTimeMillis()): String? = drivingBlockReason(now)

    /**
     * ★★★ 3.25.01（用户 2026-11-22 定案）：
     *   「微动下面的那个阈值，是用户远离后靠近，信号达到后，才连接遥控通道。」
     *
     * ⇒ 设置页 `micro.rssiMin` 的**主语义 = 进遥控通道的信号门槛**：
     *   人在远处（信号低于门槛）时什么都不做；走近到门槛以内，才进通道。
     *
     * 同一个值也继续用于 [onDrop] 的掐链式微动判定 —— 语义是一致的：
     * 「信号够强 = 人确实贴在车边」。不要拆成两个数，客户会调错。
     *
     * 无效 RSSI（[100] 哨兵）一律**不放行**：判不出距离就不进通道，
     * 这是唯一安全的方向 —— 进通道意味着车会响喇叭、方向码会上线。
     */
    private fun rssiNow(): Int = try {
        com.qinl.car.pub.bluetooth.BleDirectSession.rssi
    } catch (_: Throwable) {
        com.qinl.car.pub.bluetooth.BleDirectSession.INVALID_RSSI
    }

    private fun rssiPass(): Boolean {
        val r = rssiNow()
        if (r >= 0) return false                      // 100 / 任何非负 = 无效
        val min = rssiDropMin()
        if (r < min) {
            lastNote = "信号 ${r}dBm 未到门槛 ${min}dBm → 不进遥控通道"
            return false
        }
        return true
    }

    /**
     * ★★★ 3.25.07（用户 2026-11-22「**所有的抑制状态都不允许进入微动通道**」）
     *
     * ## 为什么必须前移到「点亮」这一步
     *   以前的抑制闸全在 `BleScanService.autoActionInner`（发解锁指令那一层），
     *   通道点亮却不受约束 ⇒ 用户看到的是：**车「嘀」一声（通道亮了），按把手没反应**
     *   —— 因为最后那一步解锁被抑制拦掉了。白响一声比不响更让人以为坏了。
     *
     * ## 口径：与 autoActionInner 的抑制闸一一对应，不新编判据
     *   ① 停采 —— [AutoPause.stopReasonCode]（manual / sched / charge / wifi）
     *   ② 信标判在车内 —— [InCarProbe.suppressUnlockNow]（含「车内外拦截」总闸）
     *   ③ 媒体抑制·解锁 —— [MediaBtProbe.suppressUnlock] + 车机经典蓝牙仍连着
     *   ④ 媒体抑制·上锁（= 临时下车，双向拦）—— [MediaBtProbe.suppressLock] + 链路在
     *   ⑤ 车辆启动状态拦截 —— [com.qinl.car.pub.wui.BleRuntime.engineGuardLock] 且车未熄火
     *
     *   ⚠ ③④ 吃「空调豁免窗」：与 autoActionInner **同一条** `!AcSuppressWindow.active()`。
     *     两处口径必须一致，否则又会出现「这里拦、那里不拦」的自相矛盾。
     *   ★ 3.26.34：③④ 吃「车况帧判车外 ⇒ 放行」（[CarStateGate.cabinVerdict]==2），
     *     与 autoActionInner 的两处放行同口径。
     *   ⚠ 不把「靠近自动解锁开关」算进来 —— 3.21.05 定案：那是开关，不是抑制，
     *     关掉走近解锁不能连带废掉微动。
     *
     * @return null = 没有任何抑制；否则是第一条命中的原因（说人话，直接进日志）
     */
    private fun suppressedReason(): String? {
        val ctx = try { QinlApp.appContext } catch (_: Throwable) { null }

        // ① 停采
        if (ctx != null) {
            val code = try { AutoPause.stopReasonCode(ctx) } catch (_: Throwable) { "" }
            if (code.isNotEmpty()) {
                val cn = when (code) {
                    "manual" -> "手动停止采集"
                    "sched"  -> "定时停扫时段"
                    "charge" -> "充电中停采"
                    "wifi"   -> "WiFi 停扫"
                    else     -> code
                }
                return "停采中（$cn）"
            }
        }

        // ② 车内外判据判在车内（3.26.73 起：信标优先、蓝牙车况次之；不再只写「信标」）
        val inCarNow = try { InCarProbe.suppressUnlockNow() } catch (_: Throwable) { false }
        if (inCarNow) {
            val why = try { InCarProbe.inCarWhy() } catch (_: Throwable) { "" }
            return "判在车内" + if (why.isBlank()) "" else "（$why）"
        }

        /* ★ 3.26.70：③ 媒体抑制·解锁 / ④ 媒体抑制·上锁（临时下车）随媒体蓝牙链路删除。
           微动通道的抑制面只剩：停采 / 信标判车内 / 车辆启动态拦截。 */

        // ⑤ 车辆启动状态拦截
        if (ctx != null) {
            val guard = try {
                com.qinl.car.pub.wui.BleRuntime.engineGuardLock(ctx)
            } catch (_: Throwable) { false }
            if (guard) {
                val running = try {
                    com.qinl.car.pub.wui.BleRuntime.engineRunningNow()
                } catch (_: Throwable) { null }
                if (running == true) return "「车辆启动时拦截」生效（车未熄火）"
            }
        }
        return null
    }

    /**
     * ★★★ 3.25.05（用户 2026-11-22「在发送左转的时候 必须要拉一次」）：
     * **点亮前现拉云端车况 —— 两段式，不许阻塞 500ms 循环。**
     *
     * [tick] 是同步的：这一拍挂起拉取后返回 [Act.NONE]，拉完下一拍再按常规判据走。
     * 拉到的东西直接进 [CarStateGate.record]，后面 `gatePass()` /
     * [CarStateGate.speedFresh] 读的就是这份新数据。
     *
     * 失败一律**放行**（判不出不等于车在跑）：拦死会让「车机不推 0x3D + 云端拉不到」
     * 的用户整条微动全废 —— 那是比误发一次方向码更糟的失败。
     * 真正的兜底是 [onCarCondition]（进通道后车机自己吐状态）+ [forbidLightUntil]。
     *
     * @return null = 可以去点亮；[Act.NONE] = 这一拍先等拉取结果
     */
    private fun pullBeforeLight(now: Long, why: String = "点亮前现拉云端车况"): Act? {
        /* ★★★ 3.26.09（用户 2026-11-23「不通过云端，不通过 0x3D，能不能解决这个延迟」）：
           **状态帧已经说「没启动」⇒ 直接放行，云拉整段跳过。**

           现场（diag 11-23 17:46）三次云拉全白等：
             17:46:34 → 17:46:35「丢弃缓存快照：车机上报时间比本次刷新早 712s」→ 车速/熄火/锁位全「未知」；
             17:46:39 → 17:46:40 同样未知；
             17:46:44 → 17:46:45 第三次才拿到新鲜的 ⇒ 39s 到 45s **白等 6 秒**。
           而同一时段 0x28 每 500ms 一条、`新能源启动=0 燃油启动=0` —— 判据其实一直摆在眼前。

           为什么只认「未启动」：启动态为 0 ⇒ 车速必然是 0，这是硬逻辑，不是猜。
           启动态非 0 或没有新鲜帧 ⇒ 走原来的云拉（判不出仍然按旧口径处理）。 */
        val stopped = try { CarStateGate.autoStoppedFresh() } catch (_: Throwable) { null }
        if (stopped == true) {
            if (lastNote != "状态帧实时：未启动 → 跳过云拉") {
                lastNote = "状态帧实时：未启动 → 跳过云拉"
                AppLog.add("[微动·遥控] ⚡ $lastNote（$why 免了；${
                    try { CarStateGate.autoStatesSummary() } catch (_: Throwable) { "" }
                }）")
            }
            pullAt = now
            return null
        }
        if (pullBusy) {
            /* 卡死兜底：协程被杀 / 网络栈僵住时，不能让整条微动永远停在等网络。 */
            if (now - pullStartedAt <= PULL_TIMEOUT_MS + 1_000L) return Act.NONE
            pullBusy = false
            pullAt = now
            lastNote = "点亮前现拉云端卡住 → 放弃等待，按判不出处理"
            AppLog.add("[微动·遥控] ⚠ $lastNote")
            return null
        }
        if (pullAt > 0L && now - pullAt <= PULL_VALID_MS) return null

        pullBusy = true
        pullStartedAt = now
        pullSeq += 1
        val seq = pullSeq
        lastNote = why
        AppLog.add("[微动·遥控] ⟳ $lastNote")
        pullScope.launch {
            var note: String
            var ok = false
            try {
                val fresh = kotlinx.coroutines.withTimeoutOrNull(PULL_TIMEOUT_MS) {
                    /* ★ 3.26.132：账户优先（原来写死扫码域，账户用户恒超时） */
                    com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
                }
                note = when {
                    fresh == null ->
                        "现拉云端超时（${PULL_TIMEOUT_MS}ms）→ 判不出，按放行处理"
                    fresh.isEmpty() || fresh["stale"] == true ->
                        "现拉云端无有效数据（stale/空）→ 判不出，按放行处理"
                    else -> {
                        val jo = com.qinl.car.pub.BleBriefSink.mapToJson(fresh)
                        CarStateGate.record(jo.toString(), System.currentTimeMillis())
                        val sp = CarStateGate.speedFresh()
                        val off = CarStateGate.engineOffCloudMemo()
                        val lk = CarStateGate.lockedFresh()
                        ok = true
                        "现拉云端完成：车速=${sp?.let { "$it km/h" } ?: "未知"}" +
                            "｜熄火=${off?.let { if (it) "是" else "否" } ?: "未知"}" +
                            "｜已锁=${lk?.let { if (it) "是" else "否" } ?: "未知"}"
                    }
                }
            } catch (t: Throwable) {
                note = "现拉云端异常（${t.javaClass.simpleName}）→ 判不出，按放行处理"
            }
            /* 旧一轮的结果不许覆盖新一轮 —— 只在序号还对得上时落账。 */
            if (seq == pullSeq) {
                pullAt = System.currentTimeMillis()
                pullBusy = false
                lastNote = note
                AppLog.add("[微动·遥控] ${if (ok) "✓" else "⚠"} $note")
            }
        }
        return Act.NONE
    }

    /**
     * ★★★ 3.25.05（用户 2026-11-22「进入遥控通道后 是返回车辆的启动状态了呀。
     * 这个直接能作为判决的呀」）：
     * **车机主动推 0x3D 时，直接拿它判「车是不是已经上电/启动」。**
     *
     * ⚠ **必须先说清一件事：0x3D 不是遥控通道的回执，也不是 100% 会来。**
     *   用户 2026-11-22 追问「遥控通道的回执是 100% 确定的吧」，逐帧复核后答案是**否**：
     *
     *   · PLATE_0003 / 14:45:24 首次点亮（0x10）→ 车机同秒推 0x3D 首帧，
     *     随后 149ms / 1ms / 150ms / 240ms 连推 4 条变化帧
     *     （帧里锁位 0→2、窗位 0→1、空调 0→2 —— 是**状态变化**触发，不是 0x10 的应答）；
     *   · 同一台车 / 14:51:08 补点亮（同样的 0x10）→ 此后 44 分钟采样里
     *     **一条 0x3D 都没有**（全部 7 条 0x3D 都在 14:45:24 那一秒）；
     *   · PLATE_0028（行驶中报警那台）→ `见过0x3D=0`，97 分钟全程 0 帧。
     *
     *   ⇒ 正确口径：**0x3D 是「车机愿意推的时候才有的加分项」，不是判据的地基。**
     *     所以这里只做「有则用」的一层，绝不能拿它当唯一防线：
     *       ① 点亮前现拉云端 [pullBeforeLight]（3.25.05）—— 发射前拦截；
     *       ② 点亮后被车机掐链 ⇒ 5 分钟退避（3.25.04 [forbidLightUntil]）—— 不看 0x3D 的硬兜底；
     *       ③ 本条 —— 车机真推了，就提前到「不用等 6~45 秒断链」。
     *     三层任意一层命中即可，缺了 0x3D 只是慢一点，不会失效。
     *
     * 判据（与 [com.qinl.car.pub.DoorStartWatcher] 的「已上电」口径完全一致，绝不新编）：
     *   · `isCarStalled(st) == false` —— native 判没熄火；
     *   · 或 `powerGear == 3` —— 字节直判，兜住 so 返回 null 的车型（本车型就会 null）。
     *
     * ⚠ **绝不能用 `readyLight`**：实测熄火车的 READY 会从 0 跳到 3 / 1
     *   （14:45:24 那 4 条变化帧里 `[3]01→19` 就是它），那是**车灯/就绪指示**，
     *   不是发动机启动。拿它判会把正常熄火的车全拦死。
     *
     * 命中 ⇒ 立刻退通道（0x43）+ 5 分钟不再点亮。
     * 这是「点亮后被车机掐链才退避」的**前置快速路径**：不用等 6~45 秒的断链，
     * 也不会每 14 秒循环一轮报警。
     */
    fun onCarCondition(
        st: com.byd.ble.channel.CarConditionStatus,
        now: Long = System.currentTimeMillis(),
    ) {
        if (!armed) return
        val stalled = try {
            com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.isCarStalled(st)
        } catch (_: Throwable) {
            null
        }
        val gear = st.powerGear.toInt() and 0xFF
        val powered = (stalled == false) || (gear == 3)
        if (!powered) return

        armed = false
        needRelight = false
        forbidLightUntil = now + LIGHT_REJECT_BAN_MS
        needExit = true
        exitReqAt = now
        exitAt = 0L
        lastNote = "进通道后车机回状态=已上电（熄火=${stalled?.let { !it } ?: "未知"}" +
            " powerGear=$gear）→ 立即退通道，${LIGHT_REJECT_BAN_MS / 60_000} 分钟不再点亮"
        AppLog.add("[微动·遥控] ⛔ $lastNote")
    }


    /** 点亮结果回写。失败要回滚 [armed]，否则通道明明没亮却以为亮了。 */
    fun markLightResult(ok: Boolean, why: String = "") {
        if (ok) {
            /* ★ 3.25.04：记下这次成功点亮的时刻 —— 「点亮后 45 秒内被掐」就是车机拒绝的唯一证据。 */
            lastLightAt = System.currentTimeMillis()
            /* ★ 3.25.06（用户「遥控通道只保持 2 分钟」）：保持期从**帧真写出去**开始算。 */
            lightStartedAt = lastLightAt
            /* ★ 3.25.05：这一次带来的云端数据已经用过了 —— 清掉有效期，
               下一次点亮（含断链补点亮）必须重新现拉一次（用户「必须要拉一次」）。 */
            pullAt = 0L
            /* ★★★ 3.26.00：点亮成功 = **这一次靠近已经用掉**。
               想再亮一次只能走远再靠近（[seenBelowLine] 要重新攒）。
               这两行在 tick 的首次分支里已经写过一遍，这里再兜一次 ——
               [needRelight] 那条重试路径不经过首次分支。 */
            seenBelowLine = false
            noReArmUntilDrop = true
            return
        }
        armed = false
        lightStartedAt = 0L
        needRelight = true
        lightRetryAt = System.currentTimeMillis() + LIGHT_RETRY_MS
        lastNote = "点亮失败${if (why.isBlank()) "" else "（$why）"} → ${LIGHT_RETRY_MS / 1000}s 后重试"
        AppLog.add("[微动·遥控] ✗ $lastNote")
    }

    /** 退出结果回写。成功清标记，失败等下一拍重试。 */
    fun markExitResult(ok: Boolean) {
        if (ok) {
            needExit = false
            lastNote = "已退出遥控通道"
            AppLog.add("[微动·遥控] ✓ $lastNote")
        } else {
            exitAt = System.currentTimeMillis() + EXIT_RETRY_MS
        }
    }

    /** 蓝牙补发结果回写。成功清 pending；失败留 pending，3 秒后重试。 */
    fun markBleUnlockResult(ok: Boolean) {
        bleUnlocking = false
        /* ★ 3.26.32：文案按实际动作走 —— 上锁那一支不能再说「0x05 已写成」。 */
        val cn = if (pendingAction == "lock") "上锁 0x07（直锁）" else "解锁 0x05"
        if (ok) {
            pendingBleUnlock = false
            micro23Issued = false
            lastNote = "蓝牙${cn}已发出"
            AppLog.add("[微动·遥控] ✓ $lastNote")
        } else {
            bleRetryAt = System.currentTimeMillis() + LIGHT_RETRY_MS
            /* ★ 3.26.43（用户「重新连接后 立马发」）：3s 数值只作「链路一直回不来」的兜底拍；
               链路一回到 LIVE，tick 会立即清掉这个等待（见 tick 里 liveSince 置位处）。
               不发云端 —— 微动只有蓝牙一条路。 */
            lastNote = "蓝牙${cn}没发出去 → 链路回来立即重发（3s 一拍兜底，不发云端）"
            AppLog.add("[微动·遥控] ✗ $lastNote")
            /* ★★★ 3.26.09：**0x23 直通失败 ⇒ 把去重位退回**，让随后那条断链还能再判一次。
               ★ 3.26.16：退回后也不再排云端 —— 云端通道已整条摘除。 */
            if (micro23Issued) {
                micro23Issued = false
                lastFireAt = 0L
                AppLog.add("[微动·遥控] ↺ 0x23 直通没发出去 → 退回去重位（等待蓝牙重试）")
            }
        }
    }

    /** 服务重建 / 会话彻底重来时清干净（静默期与 8 秒去重保留，它们跨会话有效）。 */
    fun reset() {
        /* ★ 3.25.08：记下重建时刻 —— 只用给「刚重建完别急着重复点亮」那道窄门。 */
        rebuiltAt = System.currentTimeMillis()
        armed = false
        needRelight = false
        needExit = false
        exitAt = 0L
        exitReqAt = 0L
        liveSince = 0L
        lightRetryAt = 0L
        pendingBleUnlock = false
        pendingBleAt = 0L
        micro23Issued = false
        bleUnlocking = false
        bleRetryAt = 0L
        lastNote = ""
        /* ★ 3.25.05：新会话要有新数据 —— 清掉现拉有效期，下次点亮重新拉。
           ⚠ `pullBusy` / `pullSeq` **故意不清**：在跑的协程还要靠序号落账，
           清了会让它永远等不到结果（虽然有 4 秒卡死兜底，但没必要多等）。 */
        pullAt = 0L
        lightStartedAt = 0L
        /* ★ 3.25.07：抑制原因的日志去重位清掉 —— 服务重建后重新评估，
           真还在抑制就再落一行（诊断包里看得到"这一刻是被谁拦的"）。 */
        lastSupNote = ""
        /* ★ 3.25.06：`noReArmUntilDrop` **也不清** —— 服务重建时人可能还站在车边，
           清了就会立刻重新点亮、车又响一声。它只由「信号跌出通道范围」解除。 */
        /* ★ 3.25.04：`forbidLightUntil` / `lastLightAt` **故意不清** ——
           服务被系统重建（很常见）不等于车机改主意了。清了就等于退避作废，
           行驶中又是一轮 14 秒一次的报警循环。 */
    }

    /** 诊断用一行摘要。 */
    fun brief(): String {
        val now = System.currentTimeMillis()
        val s23 = if (last23At > 0L) "${now - last23At}ms 前" else "从没见过"
        val holdLeft = if (armed && lightStartedAt > 0L) {
            val left = CHANNEL_HOLD_MS - (now - lightStartedAt)
            if (left > 0L) "剩 ${left / 1000}s" else "已到期"
        } else "无"
        return "通道=${if (armed) "已写入点亮帧" else "未写入"}｜保持=$holdLeft｜0x23=$s23｜" +
            "补点亮=${if (needRelight) "待" else "无"}｜退出=${if (needExit) "待" else "无"}｜" +
            "蓝牙补发=${if (pendingBleUnlock) "待" else "无"}｜" +
            "现拉=${if (pullBusy) "进行中" else if (pullAt > 0L) "${now - pullAt}ms 前" else "无"}｜" +
            "拒绝退避=${if (now < forbidLightUntil) "${(forbidLightUntil - now) / 1000}s" else "无"}｜" +
            "抑制=${if (lastSupNote.isBlank()) "无" else lastSupNote}｜" +
            "RPA帧 ${rpaFrameSummary()}｜" +
            "本次靠近=${if (noReArmUntilDrop) "本轮已用·等走开" else "可点亮"}｜" +
            "上穿=${if (seenBelowLine) "已见解锁线以下" else "未见（不点亮）"}｜" +
            "静默=${if (now < muteUntil) "${(muteUntil - now) / 1000}s" else "无"}"
    }
}
