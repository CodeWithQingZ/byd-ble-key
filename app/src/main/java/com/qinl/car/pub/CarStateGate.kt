package com.qinl.car.pub

import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.byd.ble.channel.CarConditionStatus
import org.json.JSONObject

/**
 * ★★★ 3.15.29（2026-10-10，用户指令）——**控车前·车况门控**。
 *
 * 用户原话：「解锁锁车前判定一下。车辆是不是已锁车已解锁？用 1 秒的时间来判定。
 *          超时默认执行。车辆运行中一律不执行任何远程控制命令。」
 *
 * ★★★ 3.26.79（用户 2026-11-26「把用车速判定的前置条件全部取消。云端车速判定很容易导致误判」）：
 *   **① 车辆运行中（车速阈值）已整体移除** —— 云端 speed 会带行程残值，误拦远多于真拦。
 *   现在的判据只剩「门/箱关好没有」这几条：
 *   ① `lock`   且已知「**后备箱开启中**」→ **拒绝锁车**（`Block`，3.15.50）。
 *      后备箱开着时锁车可能夹人/夹物、也常锁不上 —— 用户 2026-10-11 指令「后备箱开启的状态不进
 *      行锁车指令」。后备箱状态**单独记忆**（见 [trunkOpenFresh]），不随 20 秒新鲜窗口一起过期，
 *      这样"人已走远、车况缓存过期"时仍能挡住锁车。
 *   ⑤ `lock`   且已知「**有车门开着**」→ **拒绝锁车**（`Block`，客户需求 2026-10-29「上锁加入
 *      5 门验证」）。与 ④ 合成「5 门」= 四门 + 后备箱。同样走独立长记忆（[doorOpenFreshN]）。
 *      ⚠ 引擎盖不在其中：0x3D 帧里**确实有** `doorFrontEngine`，但云端 brief 没有这个字段，
 *        而且客户当时选的就是「四门+后备箱」。要做随时可加，只是要先确认云端口径。
 *   没有命中（状态未知 / 缓存过期 / 超时）→ **放行**（`Pass`）。
 *
 * ═══ 为什么「1 秒判定」读的是**缓存**，而不是现拉一次车况 ═══════════════════════
 *   这不是偷懒，是物理约束：
 *     · 车把数据推上云要 **3~6 秒**（见 `BydLocal.brief` 顶部注释），
 *       任何实时请求都**不可能**在 1 秒内拿到新车况 —— 现拉等 1 秒只会白等；
 *     · 现拉一次要占 `BydLocal.realtimeGate`、多打**一发云触发**（界面本身已每 2~20 秒
 *       轮询车况），控车时再叠一发 = **请求翻倍 → 更容易撞死云端风控**（code=2/224）。
 *   ⇒ 判定 = 读**最近一次车况缓存**（内存，瞬时完成，远小于 1 秒）；给它一道**新鲜窗口**
 *     （[FRESH_MS]，与界面 `STATUS_CACHE_MS` 同口径）。缓存过期 / 没有 / 读不出 = "判不出"
 *     ⇒ **默认放行** —— 正是用户要的「超时默认执行」。
 *
 * ═══ 数据来源（单一真源）═══════════════════════════════════════════════════
 *   只由 [WebBridge] 在**车况刷新成功**时 `record(...)`（`doStatus` 里 `lastBriefJson` 赋值处）。
 *   冷启动从磁盘读回的旧车况**不登记** —— 那份可能放了几小时，不该被当"新鲜"拿来判控车。
 *   换账号 / 换车时由 [WebBridge.resetVehicleCache] 调 [clear] 一并清掉。
 *
 * ═══ 字段口径（都来自 BydLocal.toAppBrief 的归一化 brief）═══════════════════════
 *   · `speed`      —— **不再参与任何判定**（仅界面展示；3.26.79 起车速闸整体取消）
 *   · `engine_on`  = true  ⇔ powerGear == 3（PowerGear.ON，已上电）—— 仅用于日志诊断，不再参与判定
 *   · `power_gear` = 3     ⇔ 已上电（**不代表运行中**；停车通电/开空调时会 = 3）
 *   · `locked`     = true  ⇔ 四门门锁全部 == 2（已锁车）；false = 至少一门未锁（未锁/解锁中）
 */
object CarStateGate {

    /** 门控裁决 */
    sealed class Decision {
        /** 放行 —— 照常执行控制。 */
        object Pass : Decision()

        /** 拒绝 —— 车辆运行中，任何远程控制都不执行。 */
        data class Block(val why: String) : Decision()

        /** 跳过 —— 目标状态已达成（已解锁 / 已锁车），无需重复。 */
        data class Done(val why: String) : Decision()
    }

    /**
     * 缓存可供判定的**新鲜窗口**。超过这个岁数就"判不出"→ 放行（超时默认执行）。
     * 取 20 秒 = 与界面 `STATUS_CACHE_MS` 同口径（界面认为"这段缓存还算新鲜"的标准）。
     */
    private val FRESH_MS: Long get() = AdvancedConfig.long("carstate.freshMs")

    /* ★★★ 3.26.79（用户 2026-11-26「把用车速判定的前置条件全部取消。云端车速判定很容易导致误判」）：
       `SPEED_BLOCK_KMH`（「运行中一律拒绝远程控制」的车速阈值）已删除，
       见 [gate] 里 ① 那一段的说明。 */

    /**
     * ★ 3.15.50：后备箱状态**记忆窗口** —— 比车况新鲜窗口（[FRESH_MS]=20s）长得多。
     *   理由：后备箱开/关变化很慢，而"走远锁车"那一刻用户多半不在首页、车况早已停止刷新，
     *   若按 20 秒新鲜窗口判，几乎每次都判不出 ⇒ 后备箱开着照样锁车，门控等于没有。
     */
    private val TRUNK_MEMO_MS: Long get() = AdvancedConfig.long("carstate.trunkMemoMs")

    /**
     * ★ 3.16.8：「熄火」状态的**记忆窗口** —— 与 [TRUNK_MEMO_MS] 同理，比 [FRESH_MS] 长得多。
     *   理由：判定「临时下车豁免是否失效」发生在**人走远那一刻**，车况缓存必已过期；
     *   用 20 秒新鲜窗会永远判不出 ⇒ 需求落空。默认 15 分钟足够覆盖「买瓶水 / 取个件」。
     */
    private val ENGINE_MEMO_MS: Long get() = AdvancedConfig.long("carstate.engineMemoMs")

    @Volatile
    private var briefJson: String = ""

    @Volatile
    private var briefAt: Long = 0L

    /** ★ 3.15.50：最近一次已知的「后备箱是否开启」（null = 从未上报过）。 */
    @Volatile
    private var trunkOpen: Boolean? = null

    /** ★ 3.15.50：上面这个读数的时间戳（用于 [trunkOpenFresh] 判记忆是否过期）。 */
    @Volatile
    private var trunkAt: Long = 0L

    /**
     * ★ 3.26.73：后备箱读数是不是**蓝牙实时帧**给的（标定页量出来的位）。
     * 只用来给界面判「这份后备箱状态新不新鲜」，不参与锁车门控的长记忆。
     */
    @Volatile
    private var trunkBleAt: Long = 0L

    /**
     * ★★★ 客户需求（2026-10-29）：「上锁加入 5 门验证」—— 四扇车门里**开着几扇**。
     *
     *   5 门 = 四门 + 后备箱（后备箱走独立的 [trunkOpen]，引擎盖不在这条里，见下）。
     *   与 [trunkOpen] 同一套做法：**独立长记忆**（[TRUNK_MEMO_MS]，默认 15 分钟），
     *   不随 20 秒新鲜窗过期 —— 要判的就是「开门下车、人已走远」那一刻，缓存必然早过期。
     *
     *   null = 从未上报；0 = 四门全关；1..4 = 开着的门数。
     *   ⚠ 只记"车机真的报过几扇"（[doorOpenKnown] > 0）的读数 —— 未上报不能当"关着"。
     */
    @Volatile
    private var doorOpenN: Int? = null

    /** [doorOpenN] 的时间戳（判记忆是否过期）。 */
    @Volatile
    private var doorAt: Long = 0L

    /**
     * ★★★ 3.26.64（用户 2026-11-26「老钥匙不是能蓝牙获取到门况了吗」）：
     * **0x23 / 0x28 实时门位图**（bit=1 开，0x3F/0xFF=未就绪）。
     *
     *   数据本来就一直在收（老钥匙 0x23 1~2Hz，历史包 `收到 0x23×1354`；
     *   11-25 21:24:25 `i4=0x01` 时 App 自己打了「主驾门开(i4=0x01)」），
     *   但之前只喂了[车内外]和[拉门上电基线]，**没进锁车门控** ——
     *   [doorOpenFreshN] 只读云端/0x3D 那份记忆 ⇒ 锁车布防在蓝牙门态明明新鲜时
     *   仍拿十几秒前的云端快照判「开着」，白等 33 秒（工单 20261126010346）。
     *
     *   编码：低 4 位 = 四门（bit0 主驾，已实证；bit1~3 待标定），bit=1 开、0 关；
     *   `0x3F`（145 帧全出现在车机刚醒、档位态=FF 时）与 `0xFF` 一律当未就绪，不采信。
     */
    @Volatile
    private var doorBleN: Int? = null

    /** [doorBleN] 的时刻（实时窗 [DOOR_BLE_FRESH_MS] / 快照窗 [DOOR_BLE_MEMO_MS]）。 */
    @Volatile
    private var doorBleAt: Long = 0L

    /**
     * ★ 3.26.91：门位或后备箱**状态发生变化**的时刻（值真的变了才写，不是每帧写）。
     *
     * 布防 [awaitDoorsClosed] 原来是 `delay(10 秒)` 盲等 —— 门在轮询中途关上时，
     * 最坏要等满一整轮才发现。有了这个时间戳，布防改成 300ms 小步看它有没有变，
     * 一变就立刻复判（不新增任何指令、不订阅任何东西，只是让已经在用的真值早点被看到）。
     */
    private var doorBoxChangeAt: Long = 0L

    /** 门/箱状态变化时刻。0 = 本次进程还没见过任何变化。 */
    fun doorBoxChangeStamp(): Long = doorBoxChangeAt

    /** [doorBleN] 的来源（"0x23" / "0x28"），只用于日志与诊断。 */
    @Volatile
    private var doorBleSrc: String = ""

    /** 蓝牙门位的「实时」判定窗：订阅帧 0.4~1 秒一帧，超过它就说明这条链路已经停了。 */
    private val DOOR_BLE_FRESH_MS: Long get() = 6_000L

    /**
     * ★★★ 3.26.68：蓝牙门位的**快照记忆窗**（与后备箱同一口径）。
     *
     *   为什么不能停在 6 秒：自动锁车是「人走远」触发的，**那时候 BLE 链路已经断了**，
     *   0x23/0x28 早在断链那一刻就停推。6 秒窗必然过期 ⇒ 门控退回十几秒前的云端快照
     *   （工单 20261126010346 白等 33 秒）。
     *   断链前最后一帧才是「人下车后到底关没关门」的真值，所以它必须能活到锁车那一刻。
     */
    private val DOOR_BLE_MEMO_MS: Long get() = TRUNK_MEMO_MS

    /**
     * ★★★ 3.16.8（用户 2026-10-16）：「车辆是否已熄火」的**独立记忆**。
     *
     *   用途：现役只有「启动/熄火自学习复核」与 [lastCondAt]（判"有没有新证据"）读它。
     *   ⚠ 「临时下车」**不读**：那条 3.22.25 起是纯时间窗（[com.qinl.car.pub.InCarProbe.tempAwayActive]），
     *     与熄火无关 —— 早期版本曾用它判临停豁免，3.26.113 已把那段死代码清掉。
     *   null = 从未上报过；值由 [record] / [recordBle] 在车况真带 `engine_on` 时更新。
     */
    @Volatile
    private var engineOff: Boolean? = null

    /** ★ 3.16.8：上面这个读数的时间戳（用于 [engineOffMemo] 判记忆是否过期）。 */
    @Volatile
    private var engineOffAt: Long = 0L

    /**
     * ★ 3.26.163：**电源 ON→OFF 沿时刻**（真实看到的「上一读未熄火 → 本读熄火」翻转）。
     *   下车冷却期（拉门上电防「下车拉门被上电」）用：刚熄火几分钟内出现的
     *   0x32 锁态翻转 / 主驾门开沿属于「下车开门解联」，不是「人回来上车」。
     *   ⚠ 冷启动首帧就是熄火**不记沿**（engineOff 从 null→true 无翻转）——
     *     停车几小时后打开 App 回来上车的场景不受影响。
     *   0 = 本会话从未见过真实熄火沿。云端 [record] 与蓝牙 [recordBle] 共用一份。
     */
    @Volatile
    private var engineOffSince: Long = 0L

    /** ★ 3.21.18：旧快照日志去重（同一批只打一行，别刷满诊断包）。 */
    private var lastStaleDropLogAt = 0L

    /* ★★★ 3.23.34（用户 2026-11-13 22:02，diag-20261113-220330「磁力没反应」）：
     *
     * 现场：22:02:01 / 22:02:05 / 22:02:19 / 22:03:22 四次碰磁铁，**全部**倒在
     *   「磁力手势 → 跳过：解锁/上锁都开着，但车锁状态未知（等一帧 0x3D 再试）」
     *
     * 三级来源一个都没值，原因是两条独立的路同时断开：
     *   · 云端：22:01:57 明明取到了 106 字段、锁是全 2（已锁），但紧接着
     *     「✗ 丢弃缓存快照：车机上报时间比本次刷新早 170s（闸门 5s）」⇒ 整份 return，
     *     briefJson 一个字都没写 ⇒ lockedFresh() 恒 null。
     *   · 蓝牙：认证进 LIVE 了，但车静止、车机不推 0x3D（帧率 0.0Hz）
     *     ⇒ latestLocked / stableLocked 也空。
     *
     * 问题在于**闸门挡错了东西**：它要防的是"把 170 秒前的车速 / 门未关当现在用"，
     * 那两项是快变量、确实会在这段时间里变。**锁位是慢变量** —— 车不会自己解锁，
     * 有人开门锁会推 0x3D、云端也会有新快照。170 秒前的"已锁"仍然是有效信息。
     * ⇒ 锁位单独存一份「长记忆」，**不参与** 5 秒新鲜度闸门，只吃自己的 30 分钟绝对时效。
     *   任何真证据（云端新快照 / 0x3D 帧 / 本机动作）到达即覆盖。
     *
     * ⚠ 不放进 briefJson：那会让 `gate()` 的 speed / door 判据也吃到旧快照，得不偿失。
     *   这是**只给锁状态**开的一条窄路。
     */
    @Volatile
    private var lockMemo: Boolean? = null

    @Volatile
    private var lockMemoAt = 0L

    private const val LOCK_MEMO_MS = 30 * 60_000L

    private fun noteLock(v: Boolean?, atMs: Long) {
        if (v == null) return
        val changed = lockMemo == null || lockMemo != v
        lockMemo = v
        lockMemoAt = if (atMs > 0L) atMs else System.currentTimeMillis()
        /* ★★★ 3.26.39（用户老钥匙微动方向状态机）：**任意途径检测到门锁**
           ⇒ 下次微动 = 解锁方向。锁态来源：云端 brief 的 locked（noteLock 的唯一调用方
           就是云端/蓝牙 brief 落库）。仅老钥匙方向状态机消费。 */
        if (v) {
            try { com.qinl.car.pub.MicroRemoteGate.onLegacyLockedSeen() } catch (_: Throwable) {}
        }
        /* 只在「第一次 / 值变了 / 隔了 5 分钟」时记一行 —— 这条是 3.23.34 那次
           「磁力没反应」唯一缺的证据：锁位到底有没有学到、值是多少。 */
        val now = System.currentTimeMillis()
        if (changed || now - lastLockLogAt > 5 * 60_000L) {
            lastLockLogAt = now
            AppLog.add("[锁位记忆] 学到「${if (v) "已锁" else "未锁"}」" +
                "（来源时刻距今 ${(now - lockMemoAt) / 1000}s，记忆窗 ${LOCK_MEMO_MS / 60_000} 分钟）")
        }
    }

    private var lastLockLogAt = 0L

    /**
     * 锁位 —— **不吃 [record] 的新鲜度闸门**，只吃 [maxAgeMs] 的绝对时效。
     *
     * 给 `MicroSwitchGate.lockedNow()` 的第三来源用：磁力手势必须先知道"现在锁没锁"
     * 才能定方向（锁着→解锁、开着→上锁），而车机不推帧、云端快照又可能整份被判过期。
     *
     * @return true = 已锁；false = 未锁；null = 从没有过读数 / 超出时效
     */
    fun lockedMemo(maxAgeMs: Long = LOCK_MEMO_MS): Boolean? {
        val v = lockMemo
        val at = lockMemoAt
        if (v == null || at <= 0L) return null
        if (System.currentTimeMillis() - at > maxAgeMs) return null
        return v
    }

    /**
     * ★ 3.21.18：从云端 brief 里取「车机推上云的时刻」（ms）。取不到返回 0。
     *   兼容两种键名：`ts`（`BydLocal.toAppBrief` 写的那份）/ `time`（`WatchCloud.brief` 原样返回的那份）。
     *   秒 / 毫秒自适应：小于 1e11 按秒处理。
     */
    private fun cloudSnapMs(json: String): Long = try {
        val o = JSONObject(json)
        val raw = when {
            !o.isNull("ts") -> o.optLong("ts", 0L)
            !o.isNull("time") -> o.optLong("time", 0L)
            else -> 0L
        }
        when {
            raw <= 0L -> 0L
            raw < 100_000_000_000L -> raw * 1000L
            else -> raw
        }
    } catch (_: Throwable) { 0L }

    /** 车况刷新**成功**时登记（只登记真刷新的；冷启动读盘的旧数据不登记）。 */
    fun record(json: String, atMs: Long) {
        val snapMs = cloudSnapMs(json)
        /* ★★★ 3.26.46（PLATE_0034「云端显示未锁车」diag-20261124-221632，多人复现）：
           **锁位采信加「绝对时效」门槛 —— 3.23.34 的「闸门前采信」只防了 5 秒闸门
           误伤慢变量，没防「车机长时间离线后云端缓存里的旧锁位」。**
           现场：车机 TBOX 离线 9.2 小时（上报时间比刷新早 32997s），云端整条都是
           最后一条缓存，锁位=9.2 小时前的「未锁」→ 3.23.34 那条"闸门前采信"把它
           当实时值学到记忆（日志顺序铁证：先「学到未锁 0s」→ 后「丢弃缓存快照」
           —— 丢弃只挡了 briefJson，挡不住已经学进锁位记忆的值）→ 卡片显示「未锁车」，
           与实际（已锁）不一致，且 30 分钟记忆窗内一直错。
           处理：上报时间比 [LOCK_MEMO_MS]（30 分钟）还旧的快照，锁位连「慢变量」
           都算不上（学了也立即过期，只会污染）→ 不学；5s~30min 之间的照学
           （3.23.34 初衷保留：170 秒前的「已锁」仍有效）。 */
        if (snapMs <= 0L || atMs - snapMs <= LOCK_MEMO_MS) {
            try {
                val o0 = JSONObject(json)
                if (!o0.isNull("locked")) noteLock(o0.optBoolean("locked"), atMs)
            } catch (_: Throwable) {}
        }
        /* ★★★ 3.21.18（用户 2026-11-04）：「云端不是能判断最后更新时间吗？在所有需要判定的工作中
         *   调取的云端信息如果最后更新时间跟我们刷新的时间差 5 秒以上视为缓存信息，不作为判据」。
         *
         *   快照里的 `time`（BydLocal 那边叫 `ts`）是**车机推上云的时刻**。它比"我们收到"的时刻
         *   早 5 秒以上，说明车机根本没在这次刷新里推新数据 —— 拿它判锁位/门/熄火就是拿历史当现在。
         *   这种整份丢：不更新 briefJson、不更新门/箱/熄火记忆，任何判据都不吃它。
         *
         *   ⚠ 只有真带了 time 才判；没这个字段的老线路（老钥匙 brief）保持原样放行（snapMs=0）。
         *   ⚠ 时钟偏差：车机比手机慢 5 秒以上的车型会被一直判过期 —— 用
         *     `carstate.cloudStaleMs` 调大或填 0 关闸（AdvancedConfig 里有说明）。
         */
        /* ★ 3.23.34 → ★ 3.26.46：锁位采信已上移到函数开头并加绝对时效门槛
           （见上方 3.26.46 注释），此处不再重复采信。 */

        if (snapMs > 0L) {
            val lag = atMs - snapMs
            val maxLag = try { AdvancedConfig.long("carstate.cloudStaleMs") } catch (_: Throwable) { 5000L }
            if (maxLag > 0L && lag > maxLag) {
                val now = System.currentTimeMillis()
                if (now - lastStaleDropLogAt > 10_000L) {     // 去重：同一批旧快照只记一行
                    lastStaleDropLogAt = now
                    AppLog.add("[车况] ✗ 丢弃缓存快照：车机上报时间比本次刷新早 ${lag / 1000}s" +
                        "（闸门 ${maxLag / 1000}s）→ 锁位/门/箱/熄火 一律不采信")
                }
                return
            }
        }
        briefJson = json
        briefAt = atMs
        // ★ 3.15.50 / 3.16.8：顺带更新**独立记忆** —— 只在车况**真带了这个字段**时更新（不编）。
        try {
            val o = JSONObject(json)
            // ★ 条7（审查报告，护栏提前）：车机离线判定提到最前 —— 离线快照是冻结值，
            //   门位（下方 3.26.95）之外，后备箱/熄火两条长记忆同口径不采信，
            //   否则「后备箱开着/仍熄火」的冻结值写回会拦住锁车（群友实测）。
            val carOffline = !o.isNull("connect_state") && o.optInt("connect_state", 0) == -1
            if (!o.isNull("trunk_open") && !carOffline) {
                trunkOpen = o.optBoolean("trunk_open")
                trunkAt = atMs
            }
            // ★ 2026-10-29「5 门验证」：车门开合也进独立长记忆。
            //   只认「车机真的报过至少一扇门」的读数（door_open_known > 0）——
            //   未上报（known=0）时 open_n 恒为 0，照收就会把"不知道"记成"全关"，
            //   那这条拦截对老钥匙/车机休眠的车等于没有。
            /* ★★★ 3.26.95（工单「锁车为什么失败 日志没显示也没警报」·PLATE_0001 13:08~13:10）：
               **车机离线时云端门位是冻结快照，绝不能进长记忆。**

               现场：connectState 连续 -1（TBOX 离线），报文里 leftFrontDoor=0 / leftRearDoor=0，
               但另外两扇被算成"开着" ⇒ 门控写「2 扇开着」⇒ 拒绝 lock ⇒ 30 秒验证窗连续
               15 轮读同一份冻结值 ⇒ 13:08:55 与 13:09:52 两次取消锁车。
               蓝牙当时 RSSI=-98 连不上（status=147 每 30 秒断一次），没有第二源可校。

               判据只认**明确 -1**：字段缺失（老车型/老 brief）一律当"不报"，行为与以前完全一致。
               清空后 [doorOpenFreshN] 返回 null ⇒ 门控判「不知道」⇒ 按既定原则放行，
               由车机自己决定收不收 —— 门真开着时车机会拒并回执，用户至少能看到失败原因。 */
            val openKnown = if (o.isNull("door_open_known")) -1 else o.optInt("door_open_known", -1)
            if (carOffline) {
                val was = doorOpenN
                if (was != null && was > 0) {
                    AppLog.add("[车况] ⚠ 车机离线(connectState=-1)：云端门位「${was} 扇开着」是冻结快照" +
                        " → 清空门位记忆，不再据此拦锁车（改由蓝牙实时门位判）")
                }
                doorOpenN = null
                doorAt = 0L
            } else if (openKnown > 0 && !o.isNull("door_open_n")) {
                val openNow = o.optInt("door_open_n", 0).coerceIn(0, 4)
                doorOpenN = openNow
                doorAt = atMs
            }
            // ★ 3.16.8：`engine_on == false` ⇔ 已熄火 / 下电（口径同 BydLocal 里 `off` 指令的前置判定）。
            // ★ 3.23.9：同时写「云端来源」那一份，供「0x3D 优先」的熄火判据分级使用。
            // ★ 条7：离线冻结快照同口径不采信。
            if (!o.isNull("engine_on") && !carOffline) {
                val offNow = !o.optBoolean("engine_on")
                // ★ 3.26.163：熄火沿（上一读未熄火 → 本读熄火）—— 下车冷却期的时钟起点
                if (offNow && engineOff == false) engineOffSince = atMs
                engineOff = offNow
                engineOffAt = atMs
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.16.69（2026-10-21，用户：「如果蓝牙在线的话，获取车况的话也采用蓝牙」）
     * —— **蓝牙车况落库**。
     *
     * 为什么走这里而不是另起一套 store：门控 [gate] 只认 [briefJson]，
     * 若蓝牙另存一份，两套状态会互相打脸（蓝牙说已锁、云端说没锁，谁说了算？）。
     * 所以蓝牙只做「**补键**」：把它确实知道的键写进同一份 brief。
     *
     * 字段口径（与 `BydLocal.toAppBrief` 的云端 brief 同名同义）：
     *   · `locked`     ← `isDoorLockLocked(s)`（native 语义判定，不猜字节位）
     *   · `engine_on`  ← `!isCarStalled(s)`（同一套 so 语义）
     *   · `power_gear` ← `s.powerGear`（3 = ON / 已上电）
     *
     * ⚠ **车速拿不到**：`CarConditionStatus` 的 24 个字段里**没有车速**，
     *   而「运行中一律拒绝」的唯一判据是 `speed > 0`（3.15.42 定案）。
     *   ⇒ 蓝牙车况**无法**独立承担「运行中拒绝」，那一关仍必须靠云端 time 同步下来的 speed。
     *     这是 native 层的结构限制，不是实现偷懒 —— 所以这里绝不编一个 speed 出来。
     *
     * 新鲜度处理：云端 brief 若已过期（超 [FRESH_MS]），**不继承它的旧键**（尤其旧 `speed`），
     *   直接只装蓝牙字段重建 —— 否则会把几分钟前的 speed 当"现在"用，误拒一切指令。
     *
     * @param s    native 解出的车况
     * @param atMs 收帧时刻
     */
    fun recordBle(s: CarConditionStatus, atMs: Long) {
        try {
            val locked = runCatching { BtJniUtils.isDoorLockLocked(s) }.getOrNull()
            val stalled = runCatching { BtJniUtils.isCarStalled(s) }.getOrNull()
            val gear = s.powerGear.toInt() and 0xFF

            // 独立长记忆：熄火状态（与 record() 同口径，供自学习复核 / lastCondAt 使用）
            val engineOn = stalled?.let { !it }
            if (engineOn != null) {
                // ★ 3.26.163：熄火沿（上一读未熄火 → 本读熄火）—— 与云端 record 同口径
                if (!engineOn && engineOff == false) engineOffSince = atMs
                engineOff = !engineOn
                engineOffAt = atMs
            }

            // ★★★ 3.16.82（用户 2026-10-22「A」）：**后备箱也能被蓝牙刷新**。
            //
            //   之前这里只写 locked/engine_on/power_gear，trunk 只有云端 brief 能更新
            //   ⇒ 「开过后备箱→关好→锁车」要等云端某次刷新才解锁拦截，最长 15 分钟。
            //   24 字段车况里 `doorRearDoor` 就是尾门（车况摘要打 `尾=`），
            //   实测关门态为 1、编码与车窗同族（1=关 / 2=开）。
            //   仍守「不猜」：只有 1/2 才写；其它值（未上报/车型差异）不动记忆。
            val rearDoor = s.doorRearDoor.toInt() and 0xFF
            if (rearDoor == 1 || rearDoor == 2) {
                trunkOpen = rearDoor == 2
                trunkAt = atMs
            }

            /* ★★★ 客户需求（2026-10-29）「上锁加入 5 门验证」：0x3D 帧里**四门开合是现成的**。
             *
             *   官方 `CarConditionStatus` 的 24 字段里 doorLeftFront / doorRightFront /
             *   doorLeftRear / doorRightRear（还有 doorFrontEngine 引擎盖）一应俱全。
             *   编码与尾门同族：**1=关 / 2=开**（实测日志：114 次全 1；28 次 LF=2；
             *   各 1 次 RF=2 / LR=2 —— 没有第三种取值）。
             *
             *   ⚠ 只收 1/2，其它值（未上报 / 车型差异）不算已知，绝不把"不知道"记成"关着"。
             */
            val doorBytes = listOf(s.doorLeftFront, s.doorRightFront, s.doorLeftRear, s.doorRightRear)
                .map { it.toInt() and 0xFF }
            val doorKnown = doorBytes.count { it == 1 || it == 2 }
            val doorOpened = doorBytes.count { it == 2 }
            if (doorKnown > 0) {
                doorOpenN = doorOpened
                doorAt = atMs
            }

            val cloudFresh = briefJson.isNotBlank() && briefAt > 0L && (atMs - briefAt) <= FRESH_MS
            val out = if (cloudFresh) {
                runCatching { JSONObject(briefJson) }.getOrNull() ?: JSONObject()
            } else {
                JSONObject()
            }
            if (locked != null) out.put("locked", locked)
            noteLock(locked, atMs)          // ★ 3.23.34：锁位长记忆（蓝牙是实时帧，最权威）
            if (engineOn != null) out.put("engine_on", engineOn)
            if (gear in 1..9) out.put("power_gear", gear)
            // ★ 3.16.82：蓝牙读数也进同一份 brief，界面/复核读到的 trunk 口径一致
            if (rearDoor == 1 || rearDoor == 2) out.put("trunk_open", rearDoor == 2)
            // ★ 2026-10-29：四门开合同样补进 brief（蓝牙是实时帧，比云端那份新，直接覆盖）
            if (doorKnown > 0) {
                out.put("door_open_n", doorOpened)
                out.put("door_open_known", doorKnown)
            }
            out.put("src", "ble")

            briefJson = out.toString()
            briefAt = atMs
        } catch (t: Throwable) {
            AppLog.add("[车况门控] ⚠ recordBle 失败：" + t.javaClass.simpleName + ": " + t.message)
        }
    }

    /** 换账号 / 换车时清空（与 WebBridge.resetVehicleCache 同寿）。 */
    fun clear() {
        briefJson = ""
        briefAt = 0L
        trunkOpen = null
        trunkAt = 0L
        trunkBleAt = 0L
        doorOpenN = null
        doorAt = 0L
        doorBleN = null
        doorBleAt = 0L
        doorBleSrc = ""
        engineOff = null
        engineOffAt = 0L
        engineOffSince = 0L
        asPowerGear = -1
        asStartNewEnergy = -1
        asStartOil = -1
        asSmallSwitch = -1
        asAt = 0L
        asGearAt = 0L
        asStartAt = 0L
        asSmallAt = 0L
        asCount = 0
        asLastType = 0
        asLockState = -1
        asLockAt = 0L
        asLockCount = 0
        /* ★ 3.26.208（审查 7-2）：锁位长记忆也是「这一辆车」的 —— 换车/换账号不清，
           新车首帧前 30 分钟窗里会拿上一辆车的锁位当真值（跨车状态污染）。 */
        lockMemo = null
        lockMemoAt = 0L
        clearCabin()
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.07：**状态帧（0x23 主状态 / 0x28 辅助状态A）的独立记账。**

       ## 为什么要单独存
        这两个帧是**订阅**来的（认证后主动下发，车机按 interval 连推），
        与 0x3D 的「状态变化触发」是两回事：
          · 14:12:40 熄火推 0x3D，下一次 14:25:10 —— 中间 12.5 分钟一条没有；
          · 订阅帧则是每 2 秒一条，档位 / 启动态 / 微动全在里面。
        它们能补上「车静置时没有车况」这个洞，也就是「罚站」的根。

       ## 为什么先独立存、不并进 briefJson
        这一版的任务是**验证链路**（帧到底来不来、这台车吃 0x23 还是 0x28、订阅会不会让车有反应）。
        直接并进 briefJson 会立刻改变 `gate()` / `stateBlockReason()` 的判据，
        一旦字段语义猜错，罚站还没好、又添新错，且分不清是哪一半的问题。
        ⇒ 先独立存 + 打日志，实测确认字段口径后，下一版再决定并进哪一项。

       ⚠ `-1` = 这一帧没带该字段（so 的 bean 默认值），**不是 0**，绝不能当「P 档 / 已熄火」用。
       ══════════════════════════════════════════════════════════════════════ */

    /** 最近一帧状态帧的档位（1=P / 2=R / 3=N / 4=D，见官方 `mp.r()`；-1 = 未上报）。 */
    @Volatile
    private var asPowerGear: Int = -1

    /** 最近一帧状态帧的「新能源启动态」（-1 = 未上报；语义待实测确认，本版只记录）。 */
    @Volatile
    private var asStartNewEnergy: Int = -1

    /** 最近一帧状态帧的「燃油启动态」。 */
    @Volatile
    private var asStartOil: Int = -1

    /** 最近一帧状态帧的微动开关按下态（-1 = 未上报）。 */
    @Volatile
    private var asSmallSwitch: Int = -1

    /** 最近一帧状态帧的时刻。 */
    @Volatile
    private var asAt: Long = 0L

    /**
     * ★★★ 3.26.151：**字段级时刻** —— 每条订阅可被用户单独关掉，字段必须各自记账。
     *
     * 原来只有一个 [asAt]：任何状态帧（0x23 / 0x28 / 0x36）都会把它刷新，
     * 于是「关掉 0x28、但 0x36 还在推」时，微动字段的旧值会被当成刚更新过的值继续参与判定。
     * ⇒ 档位 / 启动 / 微动 各记各的时刻，读取只认自己那一刻；
     *   某条通道被关掉后，对应字段在新鲜窗过后自然变成「判不出」，不会拿旧值顶着。
     *
     * · [asGearAt]  —— 0x23 / 0x28 / 0x36 任一带了有效档位就更新（三条都真的有档位）；
     * · [asStartAt] —— 同上（启动态三条都带）；
     * · [asSmallAt] —— **只由 0x28 更新**：微动位在本车的权威落点就是 0x28 p[14]
     *   （见 project 记忆与 3.25.08 实证），0x23/0x36 的同名字段不可信，不能拿来续命。
     */
    @Volatile
    private var asGearAt: Long = 0L

    @Volatile
    private var asStartAt: Long = 0L

    @Volatile
    private var asSmallAt: Long = 0L

    /** 累计收到多少条状态帧（0x23 + 0x28 合计）。 */
    @Volatile
    private var asCount: Int = 0

    /** 最近一帧的类型（0x23 / 0x28）。 */
    @Volatile
    private var asLastType: Int = 0

    /**
     * 记录一条状态帧。**只写独立字段，不动 briefJson / 锁位 / 熄火任何一项。**
     *
     * @param type 0x23 或 0x28
     * @param a    0x23 的解析结果（type=0x28 时传 null）
     * @param b    0x28 的解析结果（type=0x23 时传 null）
     */
    fun recordAutoStates(
        type: Int,
        a: com.byd.aeri.projectCore.bluetooth.bean.AutoStates?,
        b: com.byd.aeri.projectCore.bluetooth.bean.NTAutoTcpStates?,
        atMs: Long
    ) {
        try {
            val gear: Int
            val startNe: Int
            val startOil: Int
            val micro: Int
            if (a != null) {
                gear = a.mPowerGear.toInt() and 0xFF
                startNe = a.mNewEnergyAutoStartState.toInt() and 0xFF
                startOil = a.mOilAutoStartState.toInt() and 0xFF
                micro = a.mSmallSwitchState.toInt() and 0xFF
            } else if (b != null) {
                gear = b.mPowerGear.toInt() and 0xFF
                startNe = b.mNewEnergyAutoStartState.toInt() and 0xFF
                startOil = b.mOilAutoStartState.toInt() and 0xFF
                micro = b.mSmallSwitchState.toInt() and 0xFF
            } else {
                return
            }
            /* 0xFF 也是「未上报」的等价写法（so 初始化用 -1，机器上是 0xFF）。 */
            if (gear in 1..9) { asPowerGear = gear; asGearAt = atMs }
            if (startNe != 0xFF) { asStartNewEnergy = startNe; asStartAt = atMs }
            if (startOil != 0xFF) { asStartOil = startOil; asStartAt = atMs }
            /* ★ 3.26.151：微动位**只认 0x28**（p[14]，见 3.25.08 实证）。
               0x23 / 0x36 的同名字段不可信，不能拿来给 [asSmallAt] 续命 ——
               否则用户关掉 0x28 后，微动还会被别的帧刷成「新鲜」。 */
            if (type == 0x28 && micro != 0xFF) { asSmallSwitch = micro; asSmallAt = atMs }
            asAt = atMs
            asLastType = type
            asCount++
        } catch (t: Throwable) {
            AppLog.add("[车况门控] ⚠ recordAutoStates 失败：" + t.javaClass.simpleName + ": " + t.message)
        }
    }

    /** 有没有收到过状态帧 —— 订阅是否真的生效，只认这一条。 */
    fun stateFrameSeen(): Boolean = asCount > 0
    /** 累计收到多少条状态帧（诊断用）。 */
    fun stateFrameCount(): Int = asCount

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.22：**0x32 车况帧B（锁态）的独立记账。**
       协议标定口径：`bArr[2]` 锁态（00=已上锁 / 0F=已解锁）。
       **只独立存，不并进 briefJson** —— 与 recordAutoStates 同一条纪律：先实测确认口径，
       再决定接哪个判据。谁要读，用 [autoLockFresh]。
       ══════════════════════════════════════════════════════════════════════ */

    /** 0x32 锁态：1 = 已上锁 / 0 = 已解锁 / -1 = 没收到过。 */
    @Volatile
    private var asLockState: Int = -1

    /** 0x32 最近一帧的时刻。 */
    @Volatile
    private var asLockAt: Long = 0L

    /** 0x32 累计帧数。 */
    @Volatile
    private var asLockCount: Int = 0

    /**
     * 记录一条 0x32 的锁态。`lock` 传原始字节（-1 = 该帧太短没带）。
     *
     * ★ 3.26.71：锁态映射先问 [CabinCalib.mapLock] —— 用户标定过就用本车量出来的
     * 「锁/解」两个字节值；没标定仍走实测硬编码 00/0F。
     */
    fun recordLock(lock: Int, atMs: Long) {
        try {
            val locked = try { CabinCalib.mapLock(lock) } catch (_: Throwable) { null }
            if (locked != null) {
                asLockState = if (locked) 1 else 0
                /* ⚠ 只有**认得出的锁态**才推进时刻 —— 否则旧结论会被新帧时刻"续命"，
                   `autoLockFresh` 会拿一个几分钟前的锁态冒充"刚才读到的"。 */
                asLockAt = atMs
            }
            asLockCount++
        } catch (_: Throwable) {
        }
    }

    /** 新鲜的锁态（默认 15 秒窗）。null = 没有 0x32 / 值未知。 */
    fun autoLockFresh(maxAgeMs: Long = FRESH_MS): Boolean? {
        if (asLockAt <= 0L) return null
        if (System.currentTimeMillis() - asLockAt > maxAgeMs) return null
        return when (asLockState) {
            1 -> true
            0 -> false
            else -> null
        }
    }

    /** 0x32 累计帧数（诊断用）。 */
    fun lockWindowCount(): Int = asLockCount

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.23：**车内外判据（正式链路，不依赖测试页）。**

       用户 2026-11-24 定：
         · **踩一脚刹车 ⇒ 车内**（锁存）
         · **P 挡 + 主驾车门开 ⇒ 车外**（锁存）
         · **其它门不算** —— 只认主驾位（`i4 bit0`）。

       字段出处（0x23 主状态，全部实测）：
         · `i1` 档位：`01` = P / `03` = N（`_fz0047` 熄火挂 P 是 01，23:49 挂 N 是 03）
         · `i4` 车门位图：`00` 全关 / `01` 主驾开（`_fz0047` 00:45:17 开门实证）
         · `i6` 不允许原因：**bit3 = 0 表示刹车踩下**（`F7` 踩 / `FF`、`3E` 未踩）
       两个都是**锁存**：条件成立才改，条件消失保持上一次结论。
       ══════════════════════════════════════════════════════════════════════ */

    /** 车内外：0 = 未知 / 1 = 车内 / 2 = 车外。 */
    @Volatile
    private var cabinVerdict: Int = 0

    /** 判定依据（直接展示给人看）。 */
    @Volatile
    var cabinWhy: String = ""
        private set

    /** 最近一帧 0x23 的时刻。 */
    @Volatile
    private var cabinAt: Long = 0L

    /* ★★★ 3.26.206（工单 QL-20261212-002「上午11.36离开不锁车」）：**支撑当前结论的那一帧**。

       现场（用户包 3.26.205，12-12 11:36:16）：
         · 11:36:16 判出走远（净化 -89，持续 3s），日志已打「>>> 远离 … → 蓝牙锁车」；
         · 最后一刻被 suppressLockNow() 掐掉：「车况帧判在车内（刹车踩下（i6=0xF7 命中标定 mask=0x08））」；
         · 而窗口内（11:31:13–11:36:01）**10 条 0x23 帧全部 i6=0xEB/E9/FB/FF（bit3=1 未踩）**，
           0xF7 一帧都不在 —— 支撑「车内」的那一帧在窗口之前，抑制时年龄 ≥303 秒；
         · 最后一帧却是 11:36:01（15 秒前）⇒ `cabinAt` 是新鲜的 ⇒ 3.26.114 的 60 秒有效期**没生效**。

       根因：3.26.114 的 CABIN_EVIDENCE_MS 拿 `cabinAt`（**任意一帧**到达时刻）计时。
       只要 0x23 还在流，哪怕内容早已不支持这个结论（每帧都在说「没踩刹车」），
       计时就被不断刷新，一条几十分钟前的「车内」永远算新鲜 ⇒ 永远拦锁车。
       QL-20261201-007 的回执里已经把这条列为遗留风险，本单就是它的现场。

       ⇒ 「车内」方向改按**支撑帧**计时：刹车踩下 / 上电硬沿成立的帧、
         或把结论锁定为车外的清场帧，才刷新 `cabinSupportAt`；
         帧在流但不支持结论 ⇒ 60 秒后结论作废（`cabinVerdict` 本身仍是锁存，不动）。
       ⚠ 只改「车内」方向：车外结论不拦任何动作，没必要跟着严格化（保持 3.26.114 口径）。
       ⚠ 车外 → 车内 的翻转本来就靠刹车/上电硬沿，所以 `cabinSupportAt` 在翻转那一刻
         一定等于翻转帧时刻，不会出现「新结论却没有支撑时刻」。 */
    @Volatile
    private var cabinSupportAt: Long = 0L

    /* ★★★ 3.26.32（用户「车况内转外 且车辆熄火 发一次0x10 这个是锁车用的」）：
       每次结论翻转打一个序号 —— 微动链按序号判断「有没有发生一次 车内→车外」，
       比每拍轮询结论可靠：两拍之间翻两次也不会漏。 */
    @Volatile var cabinFlipSeq: Long = 0L
        private set
    @Volatile var cabinFlipFrom: Int = 0
        private set
    @Volatile var cabinFlipTo: Int = 0
        private set
    @Volatile var cabinFlipAt: Long = 0L
        private set

    fun cabinVerdict(): Int = cabinVerdict

    fun cabinAtMs(): Long = cabinAt

    /* ★★★ 3.26.114（工单 QL-20261130-006「不上锁」）：**给车内外结论加证据有效期**。

       现场（用户包 3.26.112，14:15:10）：
         · 人已经走远（-78 → -90，持续 5 秒，跨步/曲率全过，日志已打「本要发蓝牙锁车」）；
         · 最后一刻被 suppressLockNow() 掐掉，理由是「车况帧判在车内（刹车踩下 i6=0xF7）」；
         · 而那一帧的年龄是 **415 秒** —— 0x23 早就断流了（14:13:47 写帧失败、扫描注册被撤销）。

       根因：`cabinVerdict` 是**锁存**的（3.26.39 粘滞化的设计），所有翻转路径都写在
       [recordCabin23] 里面 —— 帧一断，状态机就没有任何一次被执行的机会，结论永远冻在
       最后一次。而 `cabinVerdict()` 自己不带时间，调用方（[InCarProbe.suppressLockNow] /
       [InCarProbe.suppressUnlockNow]）也无从知道这结论有多旧。

       ⇒ 「帧还在」才认。最后一帧 0x23 超过 [CABIN_EVIDENCE_MS] 没来 ⇒ 当作**判不出**，
         不再拦锁车 / 解锁。粘滞态本身不动（帧一恢复，旧结论照旧有效），
         所以 3.26.39「刹车上下踩不要锯齿」的收益不受影响。

       ⚠ 为什么敢在「人在车内」时也作废：走远判锁的前提是信号**持续**低于离开阈值，
         人在车里手机离车机很近，根本走不到那条线；反之帧断了还硬信「车内」，
         代价就是 006 这种「人走远了死活不锁」——两害相权，取可信度。
       ⚠ 60 秒的取法：0x23 正常是按秒推的（变化即推 + 周期推），60 秒一帧都没有 = 链路
         已经出问题（断连 / 写帧失败 / 车机休眠）。真休眠时人也早走了，正是该让它失效的时刻。 */
    const val CABIN_EVIDENCE_MS: Long = 60_000L

    /**
     * 车内外结论（**带证据有效期**）。
     *
     * 「车内」：按**支撑帧**（[cabinSupportAt]，3.26.206）计时 —— 0x23 在流、但内容不支持
     *          这个结论时，60 秒后作废。这正是 QL-20261212-002 的现场。
     * 「车外」：按**最后一帧**（[cabinAt]）计时 —— 与 3.26.114 相同；车外不拦任何动作。
     *
     * 所有拿结论去**拦动作**的地方都必须用这个，不要用 [cabinVerdict]。
     */
    fun cabinVerdictLive(): Int {
        val v = cabinVerdict
        if (v == 0) return 0
        val at = if (v == 1) cabinSupportAt else cabinAt
        if (at <= 0L) return 0
        if (System.currentTimeMillis() - at > CABIN_EVIDENCE_MS) return 0
        return v
    }

    /** 结论因为证据过期被判「不作数」时，给日志一句人话（否则现场只看到「没拦」很懵）。 */
    fun cabinStaleNote(): String {
        val v = cabinVerdict
        if (v == 0) return ""
        val at = if (v == 1) cabinSupportAt else cabinAt
        if (at <= 0L) return ""
        val now = System.currentTimeMillis()
        val age = (now - at) / 1000L
        if (age <= CABIN_EVIDENCE_MS / 1000L) return ""
        /* ★ 3.26.206：车内方向说清楚「帧还在来、只是不支持这个结论」——
           否则很容易被看成 3.26.114「0x23 断流」那一种。 */
        if (v == 1) {
            val frameAge = if (cabinAt > 0L) (now - cabinAt) / 1000L else 0L
            return "车况帧已 %d 秒没有支持「车内」的证据（最后一帧 0x23 在 %d 秒前，内容不支持该结论）→ 结论作废、不参与拦截"
                .format(age, frameAge)
        }
        val what = if (v == 2) "车外" else "未知"
        return "车况帧已 %d 秒没更新（最后一次判「%s」）→ 结论作废、不参与拦截".format(age, what)
    }

    /** ★ 3.26.39：刹车松开保持粘滞态的降噪日志节流位。 */
    @Volatile private var lastBrakeReleaseLogAt: Long = 0L

    /** ★ 3.26.39：上一帧刹车状态（true=踩下）—— 只给「刹车按下沿」检测用。 */
    @Volatile private var prevBrakeDown: Boolean = false

    /** ★ 3.26.51：最近一帧 0x23 的主驾门位（1=关 / 2=开，与 0x3D doorLeftFront 同编码）。 */
    @Volatile private var driverDoor23: Int = -1
    @Volatile private var driverDoor23At: Long = 0L

    /* ★★★ 3.26.77（用户 2026-11-26「第一次刹车上电了，为什么没有判定车内？需要踩第二次刹车」）：

       现场 `_225152`（3.26.76）：22:50:20 主驾门开 → 22:50:21 关 → **22:50:31 上电**
       （0x23 i1: 1→3、0x36 p1: 1→3），但 0x23 的刹车位（i6 bit3）直到 22:50:35 才出现
       —— 车机 1Hz 采样，一脚短踩很容易整段落在两帧之间。旧口径「车内」只有刹车一条
       硬证据，于是一次真实的「上车 → 关门 → 踩刹车 → 上电」被判成判不出，
       用户要再踩一脚刹车才认。

       ⇒ 补一条**上电硬沿**：主驾门刚开合过（3 分钟窗）+ 电源挡位 OFF/ACC → ON/START
         + 车门已关 ⇒ 车内。三个条件同时成立时，绝不可能是「远程上电」
         （远程上电不会有人开主驾门），所以不会误判。
       ⚠ 本 App 自己发的上电（拉门上电 / 解锁上电 / 刹车上电 / 首页启动）要排除：
         那些是「人还在车外」的形态，不能当成车内证据。 */
    @Volatile private var lastDriverDoorOpenAt: Long = 0L
    @Volatile private var prevI1: Int = -1

    /* ★★★ 3.26.87（用户 2026-11-27「老车没有档位数据……档位只是判定不了车外」）：
       **主驾门「开→关」关门沿 + N 秒内没踩刹车 ⇒ 车外**（N 可在标定页调，默认 8 秒）。
       这条完全不依赖档位，专门补「通电/READY 状态开门下车」——旧口径只有
       「驻车挡 + 主驾门开」，i1=3 时一条都不成立，人下车了还一直判在车内。

       上车：开门 → 坐下 → 关门 → 踩刹车（窗口内）⇒ 撤销 → 判车内；
       下车：开门 → 下车 → 关门 → 走人（窗口内无刹车）⇒ 判车外。 */
    @Volatile private var prevDriverDoorOpen: Boolean = false
    @Volatile private var driverDoorClosedAt: Long = 0L
    @Volatile private var doorEdgePending: Boolean = false


    /** ★ 3.26.51：0x23 的主驾门位（[maxAgeMs] 窗）。null = 没有 / 过期。编码同 0x3D（1=关/2=开）。 */
    fun driverDoorLive(maxAgeMs: Long = 5_000L): Int? {
        if (driverDoor23At <= 0L) return null
        if (System.currentTimeMillis() - driverDoor23At > maxAgeMs) return null
        return driverDoor23
    }

    /** ★ 3.26.51：主驾门位那一帧的时刻（布防基线校准判「多新鲜」用，0 = 没有）。 */
    fun driverDoor23AtMs(): Long = driverDoor23At

    /**
     * 记录一条 0x23 并推进车内外状态机。**只在结论翻转时写日志**（2Hz 全打会刷屏）。
     *
     * ★★★ 3.26.25（用户 2026-11-24「N 挡和 P 挡 都算 P。为什么在启动状态？主驾驶门开了，
     * 不判断车外？」）：**驻车挡判定放宽到 P **或** N。**
     *
     * 上一版只认 `i1 == 1`(P)，而本车上电/启动后 `i1` 是 `03`(N)（`_fz0047` 00:46:42 之后
     * 全是 03），于是「启动状态 + 主驾门开」永远不成立 —— 这就是"没判车外"的真因。
     * 用户定的口径：**N 和 P 都当驻车**，两种挡位下主驾门开都判车外。
     *
     * @param gear       `i1` 档位原始字节（1 = P，3 = N，两种都算驻车）
     * @param doorByte   `i4` 车门位图（bit0 = 主驾）
     * @param reasonByte `i6` 不允许遥控行驶原因（bit3 = 0 ⇒ 刹车踩下）
     */
    fun recordCabin23(gear: Int, doorByte: Int, reasonByte: Int, atMs: Long) {
        try {
            /* ★★★ 3.26.69：**标定优先**。测试页「车况标定」量出来的位掩码在这里生效；
               未标定（0）就保持原口径（bit0 主驾门 / bit3 刹车），老用户不受影响。 */
            val calDoorMask = try { CabinCalib.doorMask() } catch (_: Throwable) { 0 }
            val calBrakeMask = try { CabinCalib.brakeMask() } catch (_: Throwable) { 0 }
            val calBrakeDown = try { CabinCalib.brakeDownValue() } catch (_: Throwable) { 0 }
            val doorMask = if (calDoorMask != 0) calDoorMask else 0x01
            cabinAt = atMs
            /* ★ 审查报告7-4（3.26.207）：门位占位字节（0x3F 刚醒全 1 / 0xFF 没上报 / 0x7F）
               绝不能当「主驾门开」—— noteDoorsBle 同款过滤早就有，这里漏了。
               占位帧门位按「维持上一拍」处理，不推进状态机。 */
            val doorUnready = when (doorByte and 0xFF) { 0x7F, 0x3F, 0xFF -> true; else -> false }
            if (!doorUnready) {
                driverDoor23 = if ((doorByte and doorMask) != 0) 2 else 1
                driverDoor23At = atMs
                /* ★ 3.26.77：记住「最后一次看到主驾门开」的时刻 —— 上电硬沿要用。 */
                if (driverDoor23 == 2) lastDriverDoorOpenAt = atMs
            }
            /* ★★★ 3.26.33（用户 2026-11-24「刚连接上显示车内」`_101912`）：
               **i6 = 0x00 是「刚醒来无数据」，不是刹车踩下。**
               现场：车在无信号处放了半小时，靠近重连，车机刚醒的前 159 条 0x23 全是
               `23 01 00 00 00 00 00 00`（i6=0x00）—— 所有位全 0 = 未就绪的默认值。
               旧规则「bit3=0 ⇒ 刹车踩下」被它命中 ⇒ 一连上就锁存「车内」⇒
               抑制闸拦死整条微动链（不发 0x10），10:17:56 走近的自动解锁也被拦。
               真正的踩下值实测只有 0xF7（其它位有 1）；正常未踩 0xFF/0x3E/0x3A/0x3C。
               ⇒ **刹车踩下必须同时满足：bit3=0 且 i6 != 0x00。** */
            /* ★★★ 3.26.106（工单 QL-20261127-022「走近不解锁」）：
               **0xFE 不是刹车，按「无数据」处理。**
               现场 `走近不解锁-20261127-131834`（用户包 3.26.79）：0x23 全帧 i6=0xFE
               （bit0 置位的另一种「不允许原因」，本车熄火空闲时的常态值；bit3=1 ⇒
               按文档本来就不是踩下）。而日志同一段既报「车内 ← 刹车踩下（i6=0xFE）」
               又报「刹车松开（i6=0xFE）」—— 同一个字节不可能既是踩下又是松开，
               只有 legacy 刹车标定（mask=0x01 / down=0，FE 与 FF 只差 bit0）能造出这种
               自相矛盾。后果：每次唤醒都锁存「车内」⇒ 13:16:01 走近（信号 -64 已上穿
               -70）的自动解锁被 `InCarProbe.suppressUnlockNow()` 抑制。
               ⇒ 0xFE 不参与刹车判定（未知帧，与 i6=0x00 同处理）；坏标定由
                 [CabinCalib.brakeMask] 的实测未踩集合校验自愈。 */
            val brakeIdle = reasonByte == 0xFE
            val brakeRaw = !brakeIdle && reasonByte != 0x00 &&
                (if (calBrakeMask != 0) (reasonByte and calBrakeMask) == calBrakeDown
                 else (reasonByte and 0x08) == 0)
            /* ★★★ 3.26.114（工单 QL-20261130-003「开门状况都不能标定」）：
               **电源没上（i1 ≤ 1 = OFF/ACC）时，这一位不算「刹车踩下」。**

               现场：该车 0x23 只来过 **1 帧**，内容是
                 `23 01 00 FF 00 00 7E 00 55 55 FF …`（i1=0x01 熄火、i4=0x00 门全关、i6=0x7E）。
               0x7E 的 bit3=0，按旧规则命中「刹车踩下」⇒ 一帧就把车内外锁死成「车内」，
               之后 348 秒没有第二帧来纠错 ⇒ 走近解锁被 suppressUnlockNow() 拦、标定页也读不到门位。

               物理约束：熄火锁车状态下人不可能坐在车里踩刹车（踩了车就上电了）。
               i1=1 时出现的 bit3=0，只可能是「刚醒来未就绪帧」——与 3.26.33 的 i6=0x00
               同一类问题，这里只是换了字节。
               ⚠ 只收紧「车内外判据」这一处：**刹车自动上电（[brakePressEdge]）仍用原值**
                 —— 那条的前提恰恰是「熄火时踩一脚」，不能被这条卡掉。 */
            val brake = brakeRaw && gear >= 2
            val brakeUnknown = reasonByte == 0x00 || brakeIdle
            /* ★★★ 3.26.48（用户「刹车自动上电」）：**刹车按下沿** —— 上一帧未踩、这一帧踩下
               才触发一次（i6=0x00 未知帧既不构成「踩下」也不构成「松开」，保持原值，
               防刚醒来那串垃圾帧造出假沿）。闸门/去重都在 BrakeStart.onBrakePressed 内。 */
            val brakePressEdge = brakeRaw && !prevBrakeDown
            prevBrakeDown = if (brakeUnknown) prevBrakeDown else brakeRaw
            if (brakePressEdge) {
                try {
                    com.qinl.car.pub.MicroRemoteGate.onBrakePressed(gear, atMs)
                } catch (_: Throwable) {}
            }
            /* ★★★ 3.26.32（用户「P 挡 + 主驾门开 ⇒ 车外」）：
               **驻车挡改吃真档位**（0x36 p[2] / 0x32 p[10]，1=P / 3=N），
               不再拿 i1 顶 —— i1 是电源挡位，上电时也是 3，会把「车里开门」误判成车外。
               ★★★ 3.26.87（用户「老车没有档位数据……档位只是判定不了车外」）：
                 档位只是**车外**的一条可选判据。老钥匙订阅只有 0x23+0x28，没有 0x32/0x36
                 ⇒ `gearFresh()` 恒 null。这时车外改走另外两条（不依赖档位）：
                   ① 熄火 + 主驾门开
                   ② 主驾门关好后 N 秒内没踩刹车（通电/READY 下车也认）
                 三条都在标定页由用户勾选（[CabinCalib.outModes]），任一成立即车外。
                 ⚠ 不能按 keyFamily 一刀切 —— 部分老用户的车机照样推 0x32/0x36，
                   有档位数据就参与，没数据自动不参与（`realGear != null` 才成立）。 */
            val realGear = try { gearFresh(15_000L) } catch (_: Throwable) { null }
            /* ★ 只认主驾位 —— 用户「其他门不能作为判决」；标定后改用本车掩码。 */
            val driverDoorOpen = (doorByte and doorMask) != 0
            val outModes = try { CabinCalib.outModes() } catch (_: Throwable) { 7 }
            val parkedByGear = (outModes and CabinCalib.OUT_PARK_GEAR) != 0 &&
                realGear != null && (realGear == 1 || realGear == 3)
            /* 熄火判据接电源标定（0x23 i1 + i2/i3 + 0x32 p4 + 0x36 p1 四源合并）。
               全部没过期都没有时，退回旧口径 i1==1，避免刚连上判不出。 */
            val powerOff = try { poweredFresh(15_000L) } catch (_: Throwable) { null }
            val parkedByOff = (outModes and CabinCalib.OUT_OFF_POWER) != 0 &&
                (powerOff == false || (powerOff == null && gear == 0x01))
            val parked = parkedByGear || parkedByOff
            /* ★ 3.26.87：主驾门「开→关」记账。门又打开 ⇒ 上一次下车等待作废；
               刚看到关上 ⇒ 开始计 N 秒（刹车踩下会撤销，见下）。 */
            if (driverDoorOpen) {
                prevDriverDoorOpen = true
                doorEdgePending = false
            } else if (prevDriverDoorOpen) {
                prevDriverDoorOpen = false
                driverDoorClosedAt = atMs
                doorEdgePending = (outModes and CabinCalib.OUT_DOOR_EDGE) != 0
            }
            /* ★ 踩刹车是更强的「人在车里」证据 —— 撤销本次下车等待（上车形态）。 */
            if (brake) doorEdgePending = false
            /* ★★★ 3.26.77：**上电硬沿** —— i1 从 OFF/ACC（0/1）跳到 ON/START（>=2）。
               与「主驾门刚开合过 + 此刻门已关 + 不是本 App 自己发的上电」三条合起来才认，
               见上方字段注释。i1 是电源挡位（1=OFF，3=ON/START），不是真档位。 */
            val i1Prev = prevI1
            val poweredEdge = i1Prev in 0..1 && gear >= 2
            prevI1 = gear
            val selfStartAgo = atMs - com.qinl.car.pub.CarActionRunner.lastStartCmdAt
            val powerInEvidence = poweredEdge && !driverDoorOpen &&
                lastDriverDoorOpenAt > 0L && atMs - lastDriverDoorOpenAt in 1..180_000L &&
                selfStartAgo > 120_000L
            /* ★★★ 3.26.78（用户 2026-11-26「可以加」）：**车已锁 + 已熄火 ⇒ 车外**。
               专治「跨会话粘住的陈旧车内」：车停着、蓝牙断着的时候没人去清结论，
               下次走近开车门会被当成「下车」，顺带发一次锁车用的 0x10（`_225152` 22:50:21 实证）。
               只清 1→2（不从 0 强判 —— 「不知道」不该被猜成车外）；
               刹车踩下 / 上电硬沿成立时不参与（那两条是更强的「人在车里」证据）。
               ⚠ 故意**不推进 cabinFlipSeq**：车本来就锁着，不需要再发一次锁车帧，
                 MicroRemoteGate 的「车内→车外发 0x10」不该被这条清场规则触发。 */
            val lockedNow = try { lockedFresh(15_000L) } catch (_: Throwable) { null }
            val clearedByLock = cabinVerdict == 1 && lockedNow == true &&
                !driverDoorOpen && gear <= 1 && !brake && !powerInEvidence
            val gearTxt = when {
                !parkedByGear -> "已熄火"
                realGear == 1 -> "P"
                realGear == 3 -> "N"
                realGear != null -> gearName(realGear)
                else -> "驻车"
            }
            /* ★ 3.26.33：自愈 —— 「车内」的唯一证据是刹车，若后续帧明确说刹车没踩
               （bit3=1），说明那次「车内」是被唤醒垃圾帧骗出来的，回退到未知。
               （真在车内、脚已离开刹车的情况：车必然是启动态，0x10 由启动闸拦着，放回未知无害。） */
            /* ★★★ 3.26.39（用户「车内状态稳不住……要么是车内要么是车外，判决一定要稳」）：
               **粘滞化 —— 判出后永不回未知。**
               3.26.33 的「刹车松开 → 车内结论作废回未知」就是抖动源：人开车途中刹车上
               上下下，verdict 在 1 ↔ 0 之间反复横跳，示波器和测试页全是锯齿。
               新规则：车内态**保持**（人在车里不需要一直踩刹车），翻转只走五条硬路径 ——
                 · 车内 → 车外：驻车/熄火 + 主驾门开（人下车必开门，硬沿）
                 · 车内 → 车外：主驾门关好后 N 秒内没踩刹车（★3.26.87，通电下车）
                 · 车内 → 车外：车已锁 + 已熄火 + 门全关（★3.26.78 清跨会话陈旧车内，不发 0x10）
                 · 车外 → 车内：刹车踩下（上车必踩，硬证据）
                 · 车外 → 车内：主驾门刚开合过 + 电源 OFF→ON（★3.26.77，短踩漏帧的兜底）
               唤醒垃圾帧骗出的车内，同样由「车外硬沿」纠错（3.26.33 的主修复
               i6=0x00 不判刹车仍保留），不再需要回退未知。 */
            /* ★ 3.26.106：判据必须与上面 `brake` 同一个 —— 旧写法固定看 bit3，标定生效时
               会出现「3.26.79 那样同一字节既报踩下又报松开」的自相矛盾日志。 */
            if (cabinVerdict == 1 && !clearedByLock && !brakeUnknown && !brake) {
                val now0 = System.currentTimeMillis()
                if (now0 - lastBrakeReleaseLogAt > 30_000L) {
                    lastBrakeReleaseLogAt = now0
                    AppLog.add("[车内外] 刹车松开（i6=0x%02X）→ 保持「车内」粘滞态".format(reasonByte and 0xFF))
                }
            }
            val next: Int
            val why: String
            if (clearedByLock) {
                /* 清场：只改结论，不动翻转序号（见上方字段注释）。 */
                cabinVerdict = 2
                cabinWhy = "已锁车 + 已熄火（i1=%d）+ 车门全关".format(gear)
                cabinAt = atMs
                cabinSupportAt = atMs
                AppLog.add("[车内外] 车外 ← 已锁车 + 已熄火 → 清掉上次留下的「车内」（不发 0x10）")
                return
            }
            if (brake) {
                next = 1
                /* ★ 3.26.106：标定生效时如实写「标定命中」，不再一律谎报 bit3=0
                   （QL-20261127-022 的日志就是被这行带偏成「0xFE 的 bit3=0」）。 */
                why = if (calBrakeMask != 0)
                    "刹车踩下（i6=0x%02X 命中标定 mask=0x%02X）"
                        .format(reasonByte and 0xFF, calBrakeMask and 0xFF)
                else
                    "刹车踩下（i6 bit3=0，i6=0x%02X）".format(reasonByte and 0xFF)
            } else if (powerInEvidence) {
                next = 1
                why = "上电（电源挡位 %d→%d，主驾门 %d 秒前刚开合、此刻已关）".format(
                    i1Prev, gear, (atMs - lastDriverDoorOpenAt) / 1000L)
            } else if (parked && driverDoorOpen) {
                next = 2
                why = if (parkedByGear)
                    "%s 挡 + 主驾门开(i4=0x%02X)".format(gearTxt, doorByte and 0xFF)
                else
                    "已熄火 + 主驾门开(i4=0x%02X)".format(doorByte and 0xFF)
            } else if (doorEdgePending &&
                atMs - driverDoorClosedAt >=
                (try { CabinCalib.outWaitMs() } catch (_: Throwable) { 8000L })) {
                /* ★ 3.26.87：关门后 N 秒内没踩刹车 ⇒ 人已经下车（通电/READY 也成立）。
                   窗口、开关都在标定页由用户定，见 [CabinCalib.outWaitMs]。 */
                doorEdgePending = false
                next = 2
                why = "主驾门已关好 %d 秒、期间没踩刹车".format(
                    (atMs - driverDoorClosedAt) / 1000L)
            } else {
                return
            }
            /* ★ 3.26.206：这一帧就是**支撑结论的证据**（刹车踩下 / 上电硬沿 / 驻车开门 /
               关门窗口 / 清场）。同一结论被新帧再次确认时也刷新 —— 例如一直踩着刹车、
               主驾门一直开着，不能让「支撑帧」停在第一帧上。 */
            cabinSupportAt = atMs
            if (next == cabinVerdict) return
            cabinFlipFrom = cabinVerdict
            cabinVerdict = next
            cabinWhy = why
            cabinFlipSeq++
            cabinFlipTo = next
            cabinFlipAt = atMs
            AppLog.add("[车内外] " + (if (next == 1) "车内" else "车外") + " ← " + why)
            /* ★★★ 3.26.39（用户老钥匙微动方向状态机）：**车内 → 车外 且 已熄火**
               ⇒ 下次微动 = 锁车方向（「人刚下车按把手是想锁车」）。
               熄火判据 = 电源挡位 i1 == 1（OFF，3.26.33 同款口径）。
               仅老钥匙方向状态机消费（MicroRemoteGate 内部再判 keyFamily）。 */
            if (next == 2 && cabinFlipFrom == 1) {
                try {
                    if (pow23 == 1) com.qinl.car.pub.MicroRemoteGate.onLegacyCabinExitOff()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
        }
    }

    /** 换账号 / 换车时清空车内外结论。 */
    fun clearCabin() {
        cabinVerdict = 0
        cabinWhy = ""
        cabinAt = 0L
        cabinSupportAt = 0L
        lastDriverDoorOpenAt = 0L
        prevI1 = -1
        prevDriverDoorOpen = false
        driverDoorClosedAt = 0L
        doorEdgePending = false
        drive23 = -1
        drive23Why = ""
        drive23At = 0L
        gearVal = -1
        gearSrc = ""
        gearAt = 0L
        lockLive = null
        lockLiveAt = 0L
        lockLiveLogged = false
        pow23 = -1
        pow23At = 0L
        pow23Why = ""
        pow23Logged = false
        powSrc23 = -1
        powSrc23At = 0L
        powSrc36 = -1
        powSrc36At = 0L
        powSrc32 = -1
        powSrc32At = 0L
        powerWhy = ""
        /* ★ 3.26.208（审查 7-2）：车内外翻转序号与刹车按下沿同为「这一辆车/这一条链」的
           运行态 —— 换车不清：① 新车首次翻转会被当成「车内→车外」给微动链发信号；
           ② 新车首次刹车采样被旧沿吞掉（prevBrakeDown 残留 true），上电沿漏判。 */
        cabinFlipSeq = 0L
        cabinFlipFrom = 0
        cabinFlipTo = 0
        cabinFlipAt = 0L
        prevBrakeDown = false
        lastBrakeReleaseLogAt = 0L
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.27（用户 2026-11-24「**车辆 D 和 R 挡不能再激活遥控通道了**」）

       ## 为什么不能直接看 `i1`
       `i1` 不是变速箱挡位，是**电源挡位**：`0=OFF / 1=ACC / 2=ON / 3=START`
       （协议标定口径：「电源档位」）。实测两个包：
         · `_fz0047` 熄火挂 P → `i1=01`；上电驻车（允许遥控行驶=1）→ `i1=03`；
         · `_20261124_074028` **在跑 21→38km/h** → `i1=03`，允许遥控行驶=0。
       ⇒ 「i1==3 就是 N/P」是错的 —— 同一台车，驻车和行驶都是 3。

       ## 行驶推断口径（本车实测两包都吻合）
       协议标定：`电源档位 >= 3 && 允许遥控驾驶 == 0` ⇒ 可能行驶中。
         驻车（_fz0047）3/1 → 非行驶；行驶（_074028）3/0 → 行驶。
       ⇒ 我们再补一个 `R=2`（倒车一定在动），其余（P=1 / 读不到）一律不拦。

       ## 口径（宁可直接放行，不可误挡）
       只在**明确看到**行驶时返回 true；0x23 超过 15 秒没来 / 字段是 0xFF 一律算未知。
       这与 3.26.14「先取消微动所有前置条件」不冲突：只加这一条用户点名要的，
       车速/熄火/锁位仍然不参与。
       ══════════════════════════════════════════════════════════════════════ */

    /** 0x23 行驶推断：-1 未知 / 0 非行驶 / 1 可能行驶。 */
    @Volatile
    private var drive23: Int = -1

    @Volatile
    var drive23Why: String = ""
        private set

    @Volatile
    private var drive23At: Long = 0L

    /**
     * 记录一条 0x23 的行驶推断。
     *
     * @param gear  `i1` 电源挡位（1=P / 2=R / 3=START / 0xFF=未上报）
     * @param allow `i5` 是否允许遥控行驶（0 / 1 / 0xFF=未上报）
     */
    fun recordDrive23(gear: Int, allow: Int, atMs: Long) {
        try {
            if (gear == 0xFF) return
            drive23At = atMs
            /* 0xFF 是「未上报」哨兵，不能当成 0 用（否则一到哨兵就判行驶）。 */
            val allowKnown = allow == 0x00 || allow == 0x01
            val moving = (gear == 0x02 || gear >= 0x03) && allowKnown && allow == 0x00
            val next = if (moving) 1 else 0
            if (next != drive23) {
                drive23 = next
                drive23Why = if (moving) {
                    "电源挡位=%d%s + 不允许遥控行驶=0".format(
                        gear, if (gear == 0x02) "(R)" else "")
                } else {
                    "电源挡位=%d 允许遥控行驶=%s".format(
                        gear, if (allowKnown) allow.toString() else "—")
                }
                AppLog.add("[行驶判定] " + (if (moving) "可能行驶中" else "非行驶") + " ← " + drive23Why)
            }
        } catch (_: Throwable) {
        }
    }

    /** 最近一次 0x23 行驶推断（-1 未知 / 0 非行驶 / 1 行驶）。 */
    fun drive23Verdict(): Int = drive23

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.27（用户 2026-11-24「**档位用 0x32 和 0x36 判断** 现在测试台档位没有变化
       我真是切换档位，他们也没有变化。但是 0x32 和 0x36 就是有变化的」）

       ## 为什么 0x23 的 i1 不能当档位
       它是**电源挡位**（0=OFF 1=ACC 2=ON 3=START），换挡根本不动它：
       `_074028` 全程 38km/h 在跑，i1 恒为 3；`_fz0047` 熄火挂 P 反而是 1。

       ## 真正的档位在这两条帧里
         · `0x36` `p[2] bit0-3`  —— 协议文档 §1.5A 的「档位态」，位域打包；
         · `0x32` `p[10]`        —— 同一套编码（实测两包一致）。
       枚举（协议标定）：**1=P / 2=R / 3=N / 4=D**。
       实测对照：
         `_fz0047` 熄火 P 挡：0x32 `32 00 0F 0E 01 00 40 00 00 F0 **01** 00 …` → 1(P)
         `_074028` 行驶 38：  0x32 `32 00 00 0E 0B 02 40 00 00 F0 **04** 00 …` → 4(D)
       两帧谁后到用谁；不一致时以 **0x36** 为准（官方报告有明确位域定义），并记一行日志。
       ══════════════════════════════════════════════════════════════════════ */

    /** 档位（-1 未知 / 1=P / 2=R / 3=N / 4=D）。 */
    @Volatile
    private var gearVal: Int = -1

    /** 档位来自哪条帧（日志/测试页）。 */
    @Volatile
    var gearSrc: String = ""
        private set

    @Volatile
    private var gearAt: Long = 0L

    fun gearName(v: Int): String = when (v) {
        1 -> "P"; 2 -> "R"; 3 -> "N"; 4 -> "D"; else -> "—"
    }

    /**
     * 记录一条档位。
     *
     * @param gear 1=P / 2=R / 3=N / 4=D；其它值（含 0xF 未上报）直接丢
     * @param src  `0x32 p[10]` / `0x36 p[2]`
     */
    fun recordGear(gear: Int, src: String, atMs: Long) {
        try {
            /* ★ 3.26.74：先进标定映射 —— 本车若把 P 报成 0、D 报成 3（整体偏移的固件），
               标定页量过之后就按量出来的值纠正；没标定则原样按 1~4 处理。 */
            val g = try { CabinCalib.mapGear(gear) } catch (_: Throwable) { gear }
            if (g !in 1..4) return
            /* 0x36 是权威位域；0x32 只在 0x36 没来过 / 已过期时补位。
               两条同时新鲜且值不同 ⇒ 以 0x36 为准，但把矛盾写进日志（诊断要看得到）。 */
            val conflict = gearVal in 1..4 && gearVal != g
            if (conflict && src.startsWith("0x32") && gearSrc.startsWith("0x36")) {
                AppLog.add("[档位] ⚠ 0x32 与 0x36 不一致（本次原始=%d，已记录=%d）→ 以 0x36 为准".format(gear, gearVal))
                return
            }
            val changed = g != gearVal
            gearVal = g
            gearSrc = src
            gearAt = atMs
            if (changed) AppLog.add("[档位] %s(%d) ← %s".format(gearName(g), g, src))
        } catch (_: Throwable) {
        }
    }

    /** 新鲜档位：null = 15 秒内没有 0x32/0x36。 */
    fun gearFresh(maxAgeMs: Long = FRESH_MS): Int? {
        if (gearAt <= 0L) return null
        if (System.currentTimeMillis() - gearAt > maxAgeMs) return null
        return if (gearVal in 1..4) gearVal else null
    }

    /** 最近一次档位原值（不管新鲜度；-1 = 没收到过）。 */
    fun gearLast(): Int = gearVal

    fun gearAtMs(): Long = gearAt

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.29（用户 2026-11-24「**为什么连接后的车辆实时反馈的订阅我们不用呢。
       非要等到车况变化才用？**」）

       0x23 / 0x32 / 0x36 是**认证后车机按 1~2Hz 连推**的实时帧（本包 1216 条 / 4 分钟），
       而 `0x3D` 只在"状态变化"时推、云端 brief 还是快照。
       以前锁位只认 0x3D、启动只认云端 ⇒ 车机不推 0x3D 时就一直用旧值。
       现在把这两条实时帧直接接进车况记忆：
         · 0x32 p[2] → 锁位（0x00 已上锁 / 0x0F 已解锁）；
         · 0x23 i2/i3 → 启动态（新能源启动 / 燃油启动，都为 0 才算熄火）。
       新鲜度 5 秒（帧 1~2Hz，5 秒没更新就当过期）。
       ══════════════════════════════════════════════════════════════════════ */

    @Volatile private var lockLive: Boolean? = null
    @Volatile private var lockLiveAt: Long = 0L
    private var lockLiveLogged = false

    /**
     * 0x32 锁态入车况（同时喂锁位长记忆，供磁力手势判方向）。
     *
     * @return true = 这一帧是「**已上锁 → 已解锁**」的跳变。
     *   ★ 3.26.152：外部解锁（NFC 卡 / 实体钥匙）不经过 App，
     *   [com.qinl.car.pub.DoorStartWatcher] 只能靠这个跳变观察「车刚被解开」来布防拉门上电。
     */
    fun onLockFrame(locked: Boolean, atMs: Long): Boolean {
        try {
            val prev = lockLive
            lockLive = locked
            lockLiveAt = atMs
            noteLock(locked, atMs)
            if (!lockLiveLogged) {
                lockLiveLogged = true
                AppLog.add("[实时订阅] 0x32 锁态已接入车况（不等 0x3D）：现在=${if (locked) "已上锁" else "已解锁"}")
            }
            return prev == true && !locked
        } catch (_: Throwable) {
            return false
        }
    }

    /** 0x32 的锁态（5 秒窗）。null = 没有 / 过期。 */
    fun lockedLiveFresh(maxAgeMs: Long = 5_000L): Boolean? {
        val v = lockLive ?: return null
        if (lockLiveAt <= 0L) return null
        if (System.currentTimeMillis() - lockLiveAt > maxAgeMs) return null
        return v
    }

    /**
     * ★★★ 3.26.51（用户 2026-11-25「DK 现在拿不到 0x3D 了」）：
     * **这台车见过 DK 专属订阅帧吗** —— 0x32 锁位 / 0x36 档位 / 0x32 p4 电源挡位。
     *
     * 为什么必须是这三个源：0x23/0x28 是新老钥匙订阅**都有**的帧，
     * 见过它们分不出钥匙类型；0x32/0x36 只有 DK（自密封订阅）会推，
     * 老钥匙订阅走 so 密封只有 0x23+0x28。⇒ 见过任一 = 新车机 / 认码。
     *
     * 用途：启动/熄火自学习的「新车机永不参与」闸门（原判据 cond3dSeen 在
     * 订阅时代失效 —— DK 车机基本不再推 0x3D，见过标记永远打不上，
     * 偶发丢帧就会被误学成「本车不支持蓝牙启动」→ 之后启动全走云端）。
     */
    fun dkLiveSeen(): Boolean = lockLiveAt > 0L || powSrc32At > 0L || powSrc36At > 0L

    /** ★ 3.26.51：订阅实时帧最近一次到达时刻（新老钥匙都算；卡片/界面实时推送用，0 = 没有过）。 */
    fun liveFrameAtMs(): Long = maxOf(lockLiveAt, powSrc32At, powSrc36At, powSrc23At, pow23At, cabinAt)

    @Volatile private var pow23: Int = -1          // -1 未知 / 0 熄火 / 1 启动
    @Volatile private var pow23At: Long = 0L
    @Volatile var pow23Why: String = ""
        private set
    private var pow23Logged = false

    /**
     * 0x23 启动态入车况。
     *
     * @param ne  新能源启动（0=关 / 1=开 / 其它=未上报）
     * @param oil 燃油启动（0=关 / 1..3=各种运行态 / 0xFF=未上报）
     */
    fun recordPower23(ne: Int, oil: Int, atMs: Long) {
        try {
            if (ne !in 0..1 && oil == 0xFF) return
            val on = (ne == 1) || (oil in 1..3)
            pow23At = atMs
            pow23 = if (on) 1 else 0
            pow23Why = "新能源启动=%s 燃油启动=%s".format(
                if (ne == 0xFF) "—" else ne.toString(),
                if (oil == 0xFF) "—" else oil.toString())
            if (!pow23Logged) {
                pow23Logged = true
                AppLog.add("[实时订阅] 0x23 启动态已接入车况（不等云端）：现在=${if (on) "启动" else "熄火"}")
            }
        } catch (_: Throwable) {
        }
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.32（用户 2026-11-24「**启动用 0x36 和 0x32 判定 任意满足都可以**」）

       三条帧里的电源挡位是同一套编码（低 3 位）：0=OFF / 1=ACC / 2=ON / 3=START。
       实测 `_083319`：
         · 上电：`36 0B 01 …`（p[1]&7=3）、`32 00 00 0E 0B …`（p[4]&7=3）
         · 熄火：`36 01 01 …`（p[1]&7=1）、`32 00 0F 0E 01 …`（p[4]&7=1）
       合并规则（用户「任意满足」）：
         · 任一新源 >= 2             ⇒ **启动**（true，一票否决）
         · 没有源说启动，有一源 <=1  ⇒ **熄火**（false）
         · 全都没有 / 全过期          ⇒ **判不出**（null）
       ══════════════════════════════════════════════════════════════════════ */
    @Volatile private var powSrc23: Int = -1       // 0x23 p[1]（i1）
    @Volatile private var powSrc23At: Long = 0L
    @Volatile private var powSrc36: Int = -1       // 0x36 p[1] & 0x07
    @Volatile private var powSrc36At: Long = 0L
    @Volatile private var powSrc32: Int = -1       // 0x32 p[4] & 0x07
    @Volatile private var powSrc32At: Long = 0L

    /** 最近一次启动判定的依据（直接展示给人看）。 */
    @Volatile var powerWhy: String = ""
        private set

    fun recordPowerSrc23(v: Int, atMs: Long) {
        if (v in 0..7) { powSrc23 = v; powSrc23At = atMs }
    }

    fun recordPowerSrc36(v: Int, atMs: Long) {
        if (v in 0..7) { powSrc36 = v; powSrc36At = atMs }
    }

    fun recordPowerSrc32(v: Int, atMs: Long) {
        if (v in 0..7) { powSrc32 = v; powSrc32At = atMs }
    }

    /** 启动态（15 秒窗，三源任一满足）。null = 三源都读不到 / 全过期。 */
    fun poweredFresh(maxAgeMs: Long = 15_000L): Boolean? {
        val now = System.currentTimeMillis()
        var on = false
        var off = false
        val why = StringBuilder()
        /**
         * @param calibrated true = 这个源是 0x23 i1，标定页量过就查表（★3.26.76）。
         *   本车若把「熄火 / 上电」编成别的值，默认的 `>=2` 会判反 —— 标定优先。
         */
        fun add(name: String, v: Int, at: Long, calibrated: Boolean = false) {
            if (at <= 0L || now - at > maxAgeMs) return
            val m = if (calibrated) try { CabinCalib.mapPower(v) } catch (_: Throwable) { null } else null
            if (m == true || (m == null && v >= 2)) {
                on = true
                if (why.isNotEmpty()) why.append(" + ")
                why.append(name).append("=").append(v)
            } else if (m == false || (m == null && v <= 1)) {
                off = true
                if (why.isEmpty()) why.append(name).append("=").append(v).append("(熄火)")
            }
        }
        add("0x23", powSrc23, powSrc23At, calibrated = true)
        add("0x36", powSrc36, powSrc36At)
        add("0x32", powSrc32, powSrc32At)
        /* 第四源：0x23 的 i2/i3（新能源启动 / 燃油启动）—— 老包只有它一直在动 */
        if (pow23At > 0L && now - pow23At <= maxAgeMs) {
            if (pow23 == 1) {
                on = true
                if (why.isNotEmpty()) why.append(" + ")
                why.append("0x23 i2=1")
            } else if (pow23 == 0) {
                off = true
            }
        }
        powerWhy = when {
            on -> why.toString()
            off -> if (why.isEmpty()) "0x23 i2=0(熄火)" else why.toString()
            else -> "三源都没有 15 秒内的帧"
        }
        return when {
            on -> true
            off -> false
            else -> null
        }
    }

    /**
     * ★★★ 3.26.49（用户 2026-11-25「为什么现在解锁锁车复核都用的云端」）：
     * 锁车复核专用的 0x32 实时锁位 —— **只认 [sinceMs]（锁车帧时刻）之后收到的帧**。
     *
     * 为什么必须带 [sinceMs]：0x32 是 1~2Hz 连推，复核采样时 5 秒窗内几乎必然有帧，
     * 但那帧可能是**锁车动作之前**推的（还是"已解锁"）—— 拿它当复核证据就是拿旧状态
     * 否定刚发的指令。锁车后车机 1~2 秒内会推新锁位，`lockLiveAt >= sinceMs` 天然过滤。
     *
     * 为什么不走 [lockedFresh]：它排在第二位的 briefJson 会被 [markLocal] 写乐观值
     * （锁车动作刚发出就把 locked=true 写进 brief），拿来复核等于「自己给自己作证」。
     * [lockLive] 只由 [onLockFrame]（真实 0x32 帧）写入，干净。
     *
     * 老钥匙：订阅只有 0x23+0x28，没有 0x32 ⇒ 恒 null ⇒ 复核照旧落云端（3.24.75 定案不动）。
     *
     * @return true=已锁 / false=未锁 / null=没有晚于 [sinceMs] 的帧或已过期
     */
    fun lockLiveSince(sinceMs: Long, maxAgeMs: Long = 5_000L): Boolean? {
        if (sinceMs <= 0L) return null
        val v = lockLive ?: return null
        if (lockLiveAt <= 0L || lockLiveAt < sinceMs) return null
        if (System.currentTimeMillis() - lockLiveAt > maxAgeMs) return null
        return v
    }

    /**
     * ★★★ 3.26.49：锁车复核专用的熄火判据 —— 口径同 [poweredFresh]（四源任一），
     * 但**每源只认 [sinceMs]（锁车帧时刻）之后收到的帧**，防旧帧冒充。
     *
     * @return true=已熄火 / false=未熄火（任一新鲜源说启动，一票否决） / null=判不出
     */
    fun powerOffSince(sinceMs: Long, maxAgeMs: Long = 8_000L): Boolean? {
        if (sinceMs <= 0L) return null
        val now = System.currentTimeMillis()
        var on = false
        var off = false
        fun add(v: Int, at: Long) {
            if (at <= 0L || at < sinceMs || now - at > maxAgeMs) return
            if (v >= 2) on = true else if (v <= 1) off = true
        }
        add(powSrc23, powSrc23At)
        add(powSrc36, powSrc36At)
        add(powSrc32, powSrc32At)
        if (pow23At > 0L && pow23At >= sinceMs && now - pow23At <= maxAgeMs) {
            if (pow23 == 1) on = true else if (pow23 == 0) off = true
        }
        return when {
            on -> false
            off -> true
            else -> null
        }
    }

    /** 新鲜行驶推断：null = 15 秒内没有 0x23 / 判不出。 */
    fun drive23Maybe(maxAgeMs: Long = FRESH_MS): Boolean? {
        if (drive23At <= 0L) return null
        if (System.currentTimeMillis() - drive23At > maxAgeMs) return null
        return when (drive23) {
            1 -> true
            0 -> false
            else -> null
        }
    }

    /**
     * 新鲜档位（默认 15 秒窗）。
     *
     * @return 1..9 = 档位；null = 15 秒内没有状态帧 / 帧里没带档位
     */
    fun autoPowerGearFresh(maxAgeMs: Long = FRESH_MS): Int? {
        if (asGearAt <= 0L) return null
        if (System.currentTimeMillis() - asGearAt > maxAgeMs) return null
        return if (asPowerGear in 1..9) asPowerGear else null
    }

    /** 新鲜微动按下值（默认 15 秒窗）。null = 判不出。 */
    fun autoSmallSwitchFresh(maxAgeMs: Long = FRESH_MS): Int? {
        /* ★ 3.26.151：只认 0x28 的到达时刻 —— 用户关掉 0x28 后这里必须变成 null，
           而不是拿上一次的值继续判「微动被按了」。 */
        if (asSmallAt <= 0L) return null
        if (System.currentTimeMillis() - asSmallAt > maxAgeMs) return null
        return if (asSmallSwitch >= 0) asSmallSwitch else null
    }

    /**
     * ★★★ 3.26.09：**「车没启动 ⇒ 必然静止」的实时判据**（0x28 / 0x23 状态帧自带，不碰云端）。
     *
     * 现场（diag 11-23 17:46）：车机 2Hz 连推 0x28，帧里 `新能源启动=0 燃油启动=0`，
     * 而微动闸门却连续三次去拉云端、三次都因快照过期被丢弃，白白等了 6 秒。
     * ⇒ 只要状态帧新鲜且两个启动态都是 0，就能直接判「熄火 + 车速 0」，云拉可以整段跳过。
     *
     * @param maxAgeMs 新鲜窗。默认 5 秒 —— 0x28 是 2Hz，5 秒没帧说明订阅已经断了，
     *                 这时不能拿旧值当实时（判不出就回退旧逻辑）。
     * @return true = 明确未启动；false = 明确已启动；null = 没有新鲜帧 / 字段缺失（判不出）
     */
    fun autoStoppedFresh(maxAgeMs: Long = 5_000L): Boolean? {
        if (asCount == 0 || asStartAt <= 0L) return null
        if (System.currentTimeMillis() - asStartAt > maxAgeMs) return null
        val ne = asStartNewEnergy
        val oil = asStartOil
        if (ne < 0 || oil < 0) return null
        return ne == 0 && oil == 0
    }

    /** 诊断页/日志一行摘要。 */
    fun autoStatesSummary(): String {
        if (asCount == 0) return "状态帧=0（订阅未生效或车机不认明文订阅）"
        val age = System.currentTimeMillis() - asAt
        return "状态帧=${if (asLastType == 0x23) "0x23" else "0x28"}×$asCount" +
            "（${age}ms 前）｜档位=${if (asPowerGear in 1..9) asPowerGear.toString() else "—"}" +
            "｜启动[新能源=${if (asStartNewEnergy >= 0) asStartNewEnergy.toString() else "—"}" +
            " 燃油=${if (asStartOil >= 0) asStartOil.toString() else "—"}]" +
            "｜微动=${if (asSmallSwitch >= 0) asSmallSwitch.toString() else "—"}"
    }

    /** 后备箱是否**已知且仍在有效记忆窗口内**开启（null = 判不出 / 过期）。 */
    private fun trunkOpenFresh(): Boolean? {
        if (trunkAt <= 0L) return null
        if (System.currentTimeMillis() - trunkAt > TRUNK_MEMO_MS) return null
        return trunkOpen
    }

    /**
     * ★ 2026-10-29「5 门验证」：四门里**已知且仍在记忆窗口内开着的门数**（null = 判不出 / 过期）。
     *
     * ★★★ 3.26.68：**两条记忆取「时刻更新」的那一份**，不再让蓝牙 6 秒后一律作废。
     *   蓝牙那份断链后是快照（人下车最后那一刻的门态），云端那份是车机上报。
     *   谁的时刻更晚谁就是真值 —— 否则就会出现「云端 13 秒前的旧值把断链前的新值盖掉」，
     *   这也是 20261126010346 里白等 33 秒的直接原因。
     */
    private fun doorOpenFreshN(): Int? {
        val now = System.currentTimeMillis()
        val bleOk = doorBleAt > 0L && now - doorBleAt <= DOOR_BLE_MEMO_MS
        val cldOk = doorAt > 0L && now - doorAt <= TRUNK_MEMO_MS
        return when {
            bleOk && cldOk -> if (doorBleAt >= doorAt) doorBleN else doorOpenN
            bleOk -> doorBleN
            cldOk -> doorOpenN
            else -> null
        }
    }

    /** ★ 3.26.95：把「2 扇开着」落到具体哪几扇 —— 拦截文案要让用户一眼知道去关哪扇门。 */
    private fun doorOpenNames(): String {
        return try {
            val o = JSONObject(briefJson)
            val arr = o.optJSONArray("doors_open") ?: return ""
            val names = listOf("左前门", "右前门", "左后门", "右后门")
            names.filterIndexed { i, _ -> arr.optBoolean(i, false) }.joinToString("、")
        } catch (_: Throwable) { "" }
    }

    /** ★ 3.26.68：蓝牙门位是否**还在推**（6 秒内有过有效帧）。false = 已断链，手里只剩快照。 */
    fun doorBleLive(): Boolean {
        val now = System.currentTimeMillis()
        return doorBleAt > 0L && now - doorBleAt <= DOOR_BLE_FRESH_MS
    }

    /**
     * ★★★ 3.26.64：记一条**蓝牙实时门位图**（0x23 的 i4 / 0x28 的 mCarDoorState）。
     *
     * @param doorByte 原始门位字节（bit=1 开）
     * @param src      来源标记（"0x23" / "0x28"），只进日志
     */
    fun noteDoorsBle(doorByte: Int, src: String, atMs: Long = System.currentTimeMillis()) {
        try {
            val v = doorByte and 0xFF
            /* 未就绪：0x3F 是车机刚醒时的全 1 默认值（历史包 145 帧，档位态同时是 FF），
               0xFF 是 so 的「没上报」。这两种绝不能当成"四门全开"或"全关"。 */
            if (v == 0x7F || v == 0x3F || v == 0xFF) return
            /* ★ 3.26.72：四门位图掩码优先 —— 标定过的车按本车量出来的位统计，
               没标定仍按低 4 位（bit0~3 = 四门）。 */
            val calMask = try { CabinCalib.doorAllMask() } catch (_: Throwable) { 0 }
            val bits = if (calMask != 0) v and calMask else v and 0x0F
            val n = Integer.bitCount(bits).coerceIn(0, 4)
            val prev = doorBleN
            doorBleN = n
            doorBleAt = atMs
            doorBleSrc = src
            if (prev != n) {
                doorBoxChangeAt = atMs
                AppLog.add(
                    "[车况门控] 蓝牙门位 $src=0x%02X → %s（锁车门控即时生效）"
                        .format(v, if (n == 0) "四门已关" else "开着 $n 扇")
                )
            }
        } catch (_: Throwable) {}
    }

    /**
     * ★ 3.26.73：把 0x23 / 0x32 / 0x36 的原始帧喂给后备箱判据。
     *
     * 后备箱位不在协议文档的固定字段里（0x3D 的 `doorRearDoor` 在 DK 车上又不来），
     * 所以由标定页用「开门前后逐位差分」量出它在哪条帧、第几字节、哪一位，存进
     * [CabinCalib]。这里每帧调用一次，映射不到就直接返回（未标定 = 零成本）。
     *
     * @param type 帧类型（payload[0]）
     * @param pl   原始 payload（含帧头，与标定时的下标对齐）
     */
    fun noteTrunkBle(type: Int, pl: ByteArray, atMs: Long = System.currentTimeMillis()) {
        try {
            val open = CabinCalib.mapTrunkOpen(type, pl) ?: return
            val prev = trunkOpen
            trunkOpen = open
            trunkAt = atMs
            trunkBleAt = atMs
            if (prev != open) {
                doorBoxChangeAt = atMs
                AppLog.add(
                    "[后备箱] " + (if (open) "已打开" else "已关闭") +
                        " ← 蓝牙实时帧 0x%02X".format(type and 0xFF)
                )
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 蓝牙实时帧给的后备箱状态（只认 [maxAgeMs] 内的帧）。
     * null = 没有标定 / 这份读数不是蓝牙给的 / 已过期。
     */
    fun trunkBleFresh(maxAgeMs: Long = 8_000L): Boolean? {
        if (trunkBleAt <= 0L) return null
        if (System.currentTimeMillis() - trunkBleAt > maxAgeMs) return null
        return trunkOpen
    }

    /** ★ 3.26.64：当前门态判定用的来源 + 年龄（布防日志用，别再一律写"0x3D"）。 */
    fun doorFreshSourceText(): String {
        val now = System.currentTimeMillis()
        val bleOk = doorBleAt > 0L && now - doorBleAt <= DOOR_BLE_MEMO_MS
        val cldOk = doorAt > 0L && now - doorAt <= TRUNK_MEMO_MS
        val bleText = "$doorBleSrc " + (if (now - doorBleAt <= DOOR_BLE_FRESH_MS) "实时" else "快照") +
            "(${(now - doorBleAt) / 1000}s)"
        val cldText = "云端/0x3D(${(now - doorAt) / 1000}s)"
        return when {
            bleOk && cldOk -> (if (doorBleAt >= doorAt) bleText else cldText) + " · 取较新者"
            bleOk -> bleText
            cldOk -> cldText
            else -> "无"
        }
    }

    /**
     * ★★★ 3.16.81（用户 2026-10-22）—— 给「5 秒复核」用的后备箱判据（长记忆窗口）。
     *
     * 为什么需要单独开一个口：复核改成「先蓝牙」之后，蓝牙 brief 里**没有** `trunk_open`
     * （官方 24 字段里尾门语义未实证，不给就是不给），若只读 brief 就会把
     * 「后备箱开着 → 不补发锁车」这条护栏整条绕过。这里复用 [trunkOpenFresh] 的 15 分钟记忆，
     * 语义与门控完全同源，不另起一套判据。
     *
     * @return true = 已知开启；false = 已知关闭；null = 从没上报过 / 记忆过期
     */
    fun trunkOpenKnown(): Boolean? = trunkOpenFresh()

    /**
     * ★ 3.26.91：后备箱这一维**到底有没有数据源**（区别于"这一拍判不出"）。
     *
     * 三种来源任一存在过 ⇒ true：
     *   · 标定过（[CabinCalib.trunkAt] > 0，标定页量出它在哪条帧哪一位）
     *   · 蓝牙实时帧喂进来过（[trunkAt] 被 [noteTrunkBle] 写过）
     *   · 云端 / 0x3D 带过 `trunk_open`（也写 [trunkAt]）
     *
     * false = 这车根本不报后备箱，也没有人标定过它。这时**不能**让它把锁车永久挡住：
     * 旧行为下一辆"门位报、后备箱不报"的车会 3 分钟全程 TIMEOUT，一次都不补锁
     * （放行条件是 `doorOpen == false && trunkOpen == false`，而 trunkOpen 恒 null）。
     */
    fun trunkEverKnown(): Boolean =
        trunkAt > 0L || try { CabinCalib.trunkAt() > 0L } catch (_: Throwable) { false }

    /**
     * ★ 3.26.91：门位这一维有没有数据源。与 [trunkEverKnown] 同理，用于布防放行条件。
     *
     * 实际上门位判不出的车在锁车前就被门控放行了（`openDoors != null && > 0` 才拦），
     * 进不了布防；这里加上只是防止以后别的入口调 [awaitDoorsClosed] 时踩到同一个坑。
     */
    fun doorEverKnown(): Boolean = doorBleAt > 0L || doorAt > 0L

    /**
     * ★ 3.23.41（用户 2026-11-14）：**四门里已知开着的门数**（null = 判不出 / 记忆过期）。
     *
     * 给「磁力把手·锁车」用。现场（diag-20261114-001102）00:10:06）：
     *   用户 00:09:48 微动解锁 → 00:10:04 拉开左前门（LF=2）进车 → 00:10:06 手还在把手上
     *   ⇒ 磁力增量 163μT 命中 ⇒ 「车未锁」分支 ⇒ 发了一条自动锁车。
     *   当时那个分支**根本不看门的状态**，只靠下游「车况门控」拦 ——
     *   拦得住动作，拦不住那条日志。现在提到源头。
     */
    fun doorsOpenCount(): Int? = doorOpenFreshN()

    /**
     * ★ 2026-10-29「5 门验证」：四门里是否有**已知且仍在记忆窗口内**开着的（null = 判不出 / 过期）。
     *
     *   与 [trunkOpenKnown] 同一用途：门控把锁车拦下之后，调用方现拉一次车况确认，
     *   拉到了但没带 `door_open_n` 时回落到这条记忆判据，避免"刚关好门仍被拦"。
     */
    fun anyDoorOpenKnown(): Boolean? {
        val n = doorOpenFreshN() ?: return null
        return n > 0
    }

    /**
     * ★★★ 3.26.122：**门位这一维此刻没有任何可信读数**（蓝牙没帧 + 云端离线/没上报/已过期）。
     *
     * 用途：自动离开锁车时，「判不出」在门控里等于**放行** —— 车照锁，但门可能正开着。
     * 这时候必须盲布防一次，等门真关好再补锁；否则双源同时失效（蓝牙没认证 + TBOX 离线）
     * 就会出现「门开着、App 一声不吭、也没人布防」。
     *
     * ⚠ 只认「读不到」：读到「关」不算。门位有值但值是关的，说明有数据源在报，
     *   不重复布防（那种情况锁车本来就会成功，布防只会白耗云端请求）。
     */
    fun doorStateUnknown(): Boolean = doorOpenFreshN() == null

    /** [awaitDoorsClosed] 的结果。 */
    enum class DoorWait {
        /** 四门与后备箱都已确认关闭 → 可以继续锁车。 */
        CLOSED,
        /** 判定信号回到上锁阈值以上 —— 人回到车边，本趟锁车作废（不报警）。 */
        ABORTED,
        /** 信号丢失超过窗口（[awaitDoorsClosed] 的 forceLock 命中）→ **直接锁车**。 */
        FORCE_LOCK,
        /** 跑到安全上限仍未确认关好 → 取消锁车，调用方按"门没关好"报警/记账。 */
        TIMEOUT,
    }

    /**
     * ★★★ 3.24.75（用户 2026-11-21 定案）——**锁车被门态拦下后的「3 分钟布防补锁」**。
     *
     * 原话：「这个被拦截一次后 做布防 3分钟 每次 dk钥匙用0x3d 老钥匙用云端
     *        检测到门关或者后备箱关后10秒处于上锁线下方就补发锁车」
     *
     * 每一轮（[stepMs]，默认 5 秒）：
     *   · [forceLock] 命中（信号丢失 ≥2 秒 = 人已走远）→ [DoorWait.FORCE_LOCK] 直接锁；
     *   · 看门态：蓝牙门位（0x23 i4 / 0x28 mCarDoorState / 0x3D）优先，云端做兜底；
     *     ★ 3.26.68：链路一断（[linkAlive]=false）就每轮现拉云端 —— 断链后手里只剩快照；
     *   · 四门 + 后备箱都**明确读到关闭** ⇒ 再等 [afterClosedMs]（10 秒）：
     *       - 仍在上锁线下方（[isBelowLockLine]）⇒ [DoorWait.CLOSED]（调用方补发锁车）；
     *       - 回到线上方 ⇒ [DoorWait.ABORTED]（人在车边，不补）；
     *   · 跑满 [maxMs]（3 分钟）⇒ [DoorWait.TIMEOUT]（调用方按"门没关好"记账/报警）。
     *
     * ⚠ 手动路径传 [requireBelowLockLine]=false、[afterClosedMs]=0、[maxMs]=30s：
     *   人就站在车边点按钮，不能因为"信号没掉下去"就不补。
     * ⚠ 只认**明确读到关闭**：`null`（没上报 / 记忆过期 / 现拉失败）不算关，继续下一轮。
     */
    suspend fun awaitDoorsClosed(
        stepMs: Long = 5_000L,
        maxMs: Long = 180_000L,
        useBle: Boolean = true,
        /**
         * ★ 3.24.75：`useBle=true`（DK 读订阅帧）时，**判不出门态就现拉一次云端**再判。
         *
         *   为什么需要：0x23/0x28/0x3D 只在蓝牙连着时才推。人走远、链路一断，它们就停 ——
         *   而「布防补锁」要解决的恰恰就是「人走了、别人把门关上」这件事。
         *   没有这条回落，DK 车上布防会 3 分钟全程「车门=判不出」，形同虚设。
         *   有真值就绝不去打扰云端（主通道仍是车机主动帧）。
         */
        refreshIfUnknown: Boolean = false,
        afterClosedMs: Long = 10_000L,
        requireBelowLockLine: Boolean = true,
        isBelowLockLine: () -> Boolean = { true },
        forceLock: () -> Boolean = { false },
        refresh: suspend () -> Unit = {},
        /**
         * ★★★ 3.26.68：**蓝牙链路是否还在推门位**（[doorBleLive]）。
         *
         *   false ⇒ 手里那份门位只是断链前的快照，车内的门随时可能被人关上而我们看不到，
         *   每轮必须现拉云端，否则「门已经关了、布防还在等」会一直等到 3 分钟超时
         *   （20261126010346 那 33 秒就是这么来的）。
         *   链路还在推 ⇒ 不拉云端，省掉每轮 1.6 秒的网络等待。
         */
        linkAlive: () -> Boolean = { false },
        /**
         * ★★★ 3.26.122：**四门必须「读到过关」才允许补发**（盲布防用）。
         *
         *   false（旧行为）：`doorUsable=false`（这车从没报过门）时按「这一维不存在」放行 ——
         *   适合「车本来就锁得上、只是顺手再确认一下」的场景。
         *   true：门位一次都没读到也算「没关好」，继续等。盲布防（锁车时门位判不出）必须这样：
         *   否则第一轮就会因为 `!doorUsable` 直接判 CLOSED，10 秒后补发一把必然被车机拒掉的锁车，
         *   然后 60 秒内不再布防 —— 比不布防还糟。
         */
        requireDoorKnown: Boolean = false,
        /**
         * ★★★ 3.26.122：**布防提前收工**（每轮开头判一次）。
         *
         * 盲布防会被「锁车其实已经成功、只是门位读不到」的场景触发 —— 那种情况没必要
         * 空转满 3 分钟（3 分钟 ≈ 18 轮云端刷新）。蓝牙/云端任一确认锁成功就立刻退出。
         */
        shouldStop: () -> Boolean = { false },
    ): DoorWait {
        val step = stepMs.coerceAtLeast(500L)
        var elapsed = 0L
        var round = 0
        while (elapsed < maxMs) {
            /* ★ 3.26.91：盲等一整轮 → 300ms 小步 + 门/箱一变就醒。
               delay 是协程挂起，300ms 只是看一眼时间戳（[doorBoxChangeStamp]），
               不占 CPU、不耗电、不新增任何指令或订阅 —— 只是让手里已有的真值早点被看到。
               旧写法门在轮询中途关上时，最坏要等满一整轮（10 秒）才发现。 */
            val seen = doorBoxChangeStamp()
            var waited = 0L
            while (waited < step && elapsed + waited < maxMs) {
                val slice = minOf(300L, step - waited, maxMs - elapsed - waited)
                if (slice <= 0L) break
                kotlinx.coroutines.delay(slice)
                waited += slice
                if (doorBoxChangeStamp() != seen) break
            }
            elapsed += waited
            round++
            if (shouldStop()) {
                /* 走 CLOSED：调用方用**实时锁位帧**复核「已锁就不补发」，不认 lastLockOkAt
                   （那个时刻在锁车帧发出时就写，549 现场证明「受理 ≠ 落锁」）。 */
                AppLog.add("[车门验证] ✓ 第 ${round} 轮（${elapsed / 1000}s）：实时帧已确认上锁 → 布防提前收工")
                return DoorWait.CLOSED
            }
            if (forceLock()) {
                AppLog.add("[车门验证] ⚡ 第 ${round} 轮（${elapsed / 1000}s）：信号已丢失 ≥2 秒 → 不再等门状态，直接上锁")
                return DoorWait.FORCE_LOCK
            }
            var doorOpen = anyDoorOpenKnown()          // true=开 / false=关 / null=判不出
            var trunkOpen = trunkOpenKnown()
            var doorUsable = doorEverKnown()
            var trunkUsable = trunkEverKnown()
            /* ★ 3.26.68：拉云端的条件从「判不出」放开到「链路已断 / 快照不新」。
               人走远 = BLE 断开 = 订阅帧停推，这时手上只有断链前那一帧，
               门被人关上我们根本看不到 —— 必须问一次云端。 */
            val bleDead = !linkAlive()
            /* ★ 3.26.91：这一维**根本没有数据源**（没标定、云端也不带）时，不算「判不出」，
               不为它拉云端，也不让它挡住放行 —— 否则一辆不报后备箱的车会 3 分钟全程 TIMEOUT。 */
            val staleOrUnknown = (doorUsable && doorOpen == null) ||
                (trunkUsable && trunkOpen == null) || bleDead
            /* 第一轮无条件问一次云端：只有问过才知道这车到底带不带后备箱字段（最多多花 1.6 秒一次）。 */
            val probeFirst = round == 1 && refreshIfUnknown
            /* ⚠ `!useBle` 必须**独立于** refreshIfUnknown：手动路径（[com.qinl.car.pub.CarActionRunner]）
               传 useBle=false 但没传 refreshIfUnknown，按旧行为它每轮都要现拉云端。 */
            if (!useBle || (refreshIfUnknown && (staleOrUnknown || probeFirst))) {
                val why = when {
                    !useBle -> "本次不走蓝牙门位"
                    probeFirst && !staleOrUnknown -> "第一轮先确认这车报不报门/箱"
                    bleDead -> "蓝牙门位已停推（人走远了），手上只有快照"
                    else -> "门态判不出"
                }
                AppLog.add("[车门验证] … 第 ${round} 轮（${elapsed / 1000}s）：$why → 现拉一次云端再判")
                try { refresh() } catch (_: Throwable) {}
                doorOpen = anyDoorOpenKnown()
                trunkOpen = trunkOpenKnown()
                doorUsable = doorEverKnown()
                trunkUsable = trunkEverKnown()
            }
            AppLog.add("[车门验证] … 第 ${round} 轮（${elapsed / 1000}s，源=${doorFreshSourceText()}）：" +
                "车门=${when (doorOpen) { true -> "开着"; false -> "已关"; else -> if (doorUsable) "判不出" else "这车不报" }}" +
                " 后备箱=${when (trunkOpen) { true -> "开着"; false -> "已关"; else -> if (trunkUsable) "判不出" else "没标定/不报" }}")
            /* ★ 3.26.91：判不出且**没有数据源**的维度不参与放行判定。
               标定过的后备箱仍严格等它关好；没标定也不报的，不能永远挡住锁车。
               ★ 3.26.122：[requireDoorKnown]=true 时四门反过来 —— 没数据源 = 没确认关好，
               继续等（盲布防的兜底，理由见参数注释）。 */
            val doorClosedOk = if (requireDoorKnown) doorOpen == false
                               else (doorOpen == false || !doorUsable)
            if (doorClosedOk && (trunkOpen == false || !trunkUsable)) {
                /* ★ 用户口径（3.26.91 改成 3 秒）：关好之后再看一会儿 —— 人可能只是把门带上又走回来。
                   这 3 秒同样小步走：门又被拉开就立刻放弃，别等满再锁。 */
                if (afterClosedMs > 0L) {
                    val seen2 = doorBoxChangeStamp()
                    var w2 = 0L
                    while (w2 < afterClosedMs) {
                        val s2 = minOf(300L, afterClosedMs - w2)
                        kotlinx.coroutines.delay(s2)
                        w2 += s2
                        if (doorBoxChangeStamp() != seen2) break
                    }
                    elapsed += w2
                }
                if (!requireBelowLockLine || isBelowLockLine()) {
                    AppLog.add("[车门验证] ✓ 门/箱已关 + ${afterClosedMs / 1000}s 后仍在上锁线下方 → 补发锁车")
                    return DoorWait.CLOSED
                }
                AppLog.add("[车门验证] ✗ 门/箱已关，但信号回到上锁线上方（人在车边）→ 不补发锁车")
                return DoorWait.ABORTED
            }
        }
        AppLog.add("[车门验证] ✗ 已跑满安全上限 ${maxMs / 1000}s 仍未确认关好 → 取消本次锁车")
        return DoorWait.TIMEOUT
    }

    /**
     * ★★★ 3.20.4（用户 2026-10-25）：「中间的播放和暂停按一次后要调用云端车况更新按钮状态，
     *   不然会重复操作」——配套的两件事之一：**锁车状态（新鲜窗内）**。
     *
     * 用途：锁屏 / 媒体卡片没有界面，动作生效与否用户看不见；把 `locked` 直接印到媒体卡标题上
     * （见 `BleScanService.buildMediaNotification`），按完一眼就知道生效没生效。
     *
     * @return true = 已锁车；false = 未锁车；null = 从没上报过 / 读数超出 [maxAgeMs]
     *
     * ⚠ [maxAgeMs] 默认仍是车况新鲜窗 [FRESH_MS]（20s），**门控类判定必须用默认值**；
     *   显示类场景（锁屏卡片标题）可以放宽 —— 否则车况 20 秒没刷新，卡片标题就会在
     *   「已锁车 · 靠近」与「靠近」之间来回跳，比不显示更难看。
     */
    fun lockedFresh(maxAgeMs: Long = FRESH_MS): Boolean? {
        /* ★ 3.26.29：0x32 实时帧优先 —— 它 1~2Hz 连推，比 brief（0x3D/云端）新。 */
        lockedLiveFresh(5_000L)?.let { return it }
        if (briefJson.isBlank() || briefAt <= 0L) return null
        if (System.currentTimeMillis() - briefAt > maxAgeMs) return null
        return try {
            val o = JSONObject(briefJson)
            if (o.isNull("locked")) null else o.optBoolean("locked")
        } catch (_: Throwable) { null }
    }

    /**
     * ★★★ 3.26.51（用户「DK 现在拿不到 0x3D 了，全部改成蓝牙实时车况判据」）：
     * 用**订阅帧实时值**构造一份「动作态 brief」（键名与 0x3D brief / 云端同构）。
     *
     * 0x3D 时代车机基本不再推它 ⇒ `BleDirectSession.latestBriefJson` 会停在很旧的时刻，
     * 界面「蓝牙优先」路径（pushBleStatus）按新鲜窗判旧后整条失效，车况全落云端。
     * 实时帧能给的动作态就两项 —— 锁位（0x32）与熄火（0x23/0x36/0x32 三源）——
     * 够「30 秒内动作态以蓝牙为准」和首页卡片刷新用；电量/车速等云端专属键不在其内，
     * 由 mergeBleBrief 以云端快照为底做字段级合并（键缺省不覆盖）。
     *
     * @return Pair(该帧时刻, JSON)；两个动作态都判不出时返回 null（不猜）。
     */
    fun liveActionBrief(): Pair<Long, String>? {
        val lock = lockedLiveFresh(5_000L)
        val off = poweredFresh(8_000L)
        val nowB = System.currentTimeMillis()
        /* ★ 3.26.64：0x23/0x28 的门位进动作态 brief。
           ★★★ 3.26.68：**只有「蓝牙这份比云端记忆新」才写** —— mergeBleBrief 是字段级覆盖，
           写旧快照会把云端刚刷到的新门态盖回去（人已经关门，卡片还显示开着）。 */
        val doors = if (doorBleAt > 0L && nowB - doorBleAt <= DOOR_BLE_MEMO_MS &&
            (doorAt <= 0L || doorBleAt >= doorAt)
        ) doorBleN else null
        /* ★ 3.26.73：档位 / 后备箱 —— 蓝牙实时帧能给的两项车况。
           档位只认 0x32 p[10] / 0x36 p[2]（1P/2R/3N/4D）；后备箱只认标定页量出来的位。
           两个都只在新鲜窗内写，过期不写（宁可不显示，也不拿旧值冒充现在）。 */
        val gear = try { gearFresh(5_000L) } catch (_: Throwable) { null }
        val trunk = try { trunkBleFresh(8_000L) } catch (_: Throwable) { null }
        if (lock == null && off == null && doors == null &&
            gear == null && trunk == null
        ) return null
        return try {
            val o = JSONObject()
            if (lock != null) o.put("locked", lock)
            if (off != null) o.put("engine_on", off)
            /* ★ 3.26.64：0x23/0x28 的门位也进动作态 brief（界面/卡片即刻跟手）；
               bit 位图有效 ⇒ 四门都算已知（door_open_known=4）。 */
            if (doors != null) {
                o.put("door_open_n", doors)
                o.put("door_open_known", 4)
            }
            /* ★ 3.26.73：档位（1P/2R/3N/4D）与后备箱（标定位）。键名与云端同族：
               gear 是真实挡位，trunk_open 是尾门开合 —— 都只写蓝牙真读到的值。 */
            if (gear != null) o.put("gear", gear)
            if (trunk != null) o.put("trunk_open", trunk)
            /* ⚠ 不写 ble_at —— mergeBleBrief(bleJson, bleAt) 自带时刻参数；
               写进去会让 JSON 每帧都变、pushBleStatus 的去重失效（1~2Hz 重绘白耗电）。
               ★ 3.26.68：时间戳把门位那份也算进去 —— 只有 0x28 在推（DK 常见）时
               liveFrameAtMs() 可能停在上一条锁态帧，前端会把新门态当旧数据丢掉。 */
            Pair(maxOf(liveFrameAtMs(), doorBleAt, gearAt, trunkBleAt), o.toString())
        } catch (_: Throwable) { null }
    }

    /**
     * ★★★ 3.25.05（用户 2026-11-22「在发送左转的时候 必须要拉一次」）：
     * 微动链点亮前的车况复判要用到**车速**，但 [gate] 第一行对 `unlock` 直接 Pass，
     * 微动链自己拿不到这个判据；而 [engineOffCloud] 是 `!engine_on` ——
     * 纯电行驶时 `engine_on` 可能是 false（只有 `power_gear==3`），判不出在跑。
     * ⇒ 单独暴露一个新鲜车速读数，口径与 [gate] 内部完全一致（同一个 briefJson / FRESH_MS）。
     *
     * @return 车速 km/h；没有读数 / 已过期 / 没有这个键 ⇒ null（判不出）
     */
    fun speedFresh(maxAgeMs: Long = FRESH_MS): Double? {
        if (briefJson.isBlank() || briefAt <= 0L) return null
        if (System.currentTimeMillis() - briefAt > maxAgeMs) return null
        return try {
            val o = JSONObject(briefJson)
            if (o.isNull("speed")) null else o.optDouble("speed", 0.0)
        } catch (_: Throwable) { null }
    }

    /**
     * ★★★ 3.20.46（用户 2026-10-29「那就全部改用云端。**上电不能作为依据**」）
     * —— **自动锁车前必须吃到的车速，只有云端能给**。
     *
     * 背景：需求是「非 P 档不允许锁车」。判据几经确认，最后定死两条：
     *   ① **不看 `power_gear` / `engine_on`（上电）** —— 停车通电、车里开空调都会 = 3/true，
     *      拿它拦锁车等于"上车通电就锁不上"，用户明确否掉；
     *   ② **只看云端 `speed`** —— 0x3D 帧（`CarConditionStatus`）里根本没有车速字段，
     *      原厂 so 也没吐变速箱档位（P/R/N/D 从来没有过），所以蓝牙态**结构上**判不出"在不在跑"。
     *
     * 由此产生的调用约束（用户 2026-10-29 选择）：
     *   · **自动离开锁车（走远触发）→ 强制现拉**：那一刻人已走远、界面早停刷，车况缓存
     *     必然超出 20 秒新鲜窗，[gate] 里的 speed 判据等于不存在 ⇒ 必须先刷一次。
     *   · **手动点锁车 → 不拉**：照旧只吃 20 秒内缓存，过期就直接锁（用户体感优先）。
     *   · **拉不到 ⇒ 照锁，不拦**（用户原话「正常锁就行」），日志如实写「车速未知，未拦截」。
     *     ⚠ 绝不用 `power_gear` 兜这个缺口 —— 那正是被否掉的做法。
     *
     * @return 车况距今毫秒数；-1 = 从没有过读数（冷启动未刷新 / 刚 clear 过）
     */
    fun freshAgeMs(): Long {
        if (briefJson.isBlank() || briefAt <= 0L) return -1L
        val age = System.currentTimeMillis() - briefAt
        return if (age < 0L) 0L else age
    }

    /** 车况新鲜窗（毫秒）。给调用方判"要不要先现拉一次"用，口径与 [gate] 内部一致。 */
    fun freshWindowMs(): Long = FRESH_MS

    /**
     * ★★★ 3.20.4（用户 2026-10-25）：动作**成功后**的**乐观更新** —— 只改这一个动作能确定的键。
     *
     *   为什么需要：锁屏/媒体卡片走 [CarActionRunner]，没有 WebView 界面；动作发出去了，
     *   卡片上却什么变化都没有 ⇒ 用户以为没生效，再点一次（重复操作）。
     *   云端车况要 2~3 秒才回来（拉失败可能更久），所以先本地把能确定的键改掉让状态立刻对上，
     *   随后 [record] 会用云端真值覆盖；**拉不到云端就保留这份乐观值**（总比停在旧状态强）。
     *
     *   ⚠ 只改「这个动作必然导致」的键，绝不顺手改别的（不编 speed / engine_on 之类）。
     *   ⚠ 只在动作**已判定成功**时调用，失败不调 —— 否则会把失败显示成成功。
     */
    fun markLocal(action: String) {
        /* ★ 3.23.34：锁位**先记** —— 原来这里一句 `if (briefJson.isBlank()) return`
           让冷启动后（还没拉过云端）的第一次本机锁/解锁彻底学不到锁状态。 */
        when (action) {
            "unlock" -> noteLock(false, System.currentTimeMillis())
            "lock" -> noteLock(true, System.currentTimeMillis())
            else -> {}
        }
        if (briefJson.isBlank()) return
        try {
            val o = JSONObject(briefJson)
            when (action) {
                "unlock" -> o.put("locked", false)
                "lock" -> o.put("locked", true)
                "trunk_open" -> o.put("trunk_open", true)
                "trunk_close" -> o.put("trunk_open", false)
                /* ★ 3.26.147（3.26.146 漏改）：前备箱与后备箱同一套「画目标状态」——
                   成功后不乐观翻一下，卡片要等云端车况回来（2~3 秒，失败更久）才换图标，
                   用户会以为没生效再点一次。 */
                "frunk_open" -> o.put("frunk_open", true)
                "frunk_close" -> o.put("frunk_open", false)
                else -> return          // 其余动作（空调/闪灯/启动…）brief 里没有对应键，不动
            }
            record(o.toString(), System.currentTimeMillis())
        } catch (_: Throwable) {}
    }


    /**
     * ★★★ 3.16.8（用户 2026-10-16）：车辆是否**已知处于熄火 / 下电状态**。
     *
     *   判据：`engine_on == false`（等价 `power_gear != 3`）。
     *   ⚠ 与 [trunkOpenFresh] 同理，走**长记忆窗口**（[ENGINE_MEMO_MS]，默认 15 分钟），
     *     不用 20 秒的新鲜窗 —— 要判定的场景恰恰是「人已走远、车况早已停刷」，
     *     20 秒窗必然判不出，「车熄火了就必须锁车」这条需求就落空了。
     *
     *   用途：**「启动/熄火自学习复核」**——要跨整段行程判"这一趟动作有没有生效"，
     *   所以走长记忆（[ENGINE_MEMO_MS] 15 分钟），不用 20 秒新鲜窗。
     *   ⚠ 「临时下车」**不读**这个函数：它 3.22.25 起是纯时间窗（[InCarProbe.tempAwayActive]），
     *     只有「上车（自动/手动解锁命中）」与「到点」会结束它，与熄火无关。
     *
     * @return true = 已熄火 / false = 未熄火（通电中）/ null = 判不出（从未上报或记忆过期）
     */
    fun engineOffMemo(): Boolean? {
        if (engineOffAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffAt > ENGINE_MEMO_MS) return null
        return engineOff
    }

    /* ★★ 3.26.130（微动回归版）：微动链（[MicroRemoteGate]）的熄火前置判据沿用 98 版的
       两个入口名，供调用点保持可读。3.26.99 起云端与蓝牙已共用 `engineOff/engineOffAt`
       这一份结论（两个 record 入口都写它，最后写入者生效），所以这里统一转给
       [engineOffMemo]，不再维护两套互相打脸的副本。 */
    fun engineOffBleMemo(): Boolean? = engineOffMemo()

    fun engineOffCloudMemo(): Boolean? = engineOffMemo()

    /**
     * ★ 3.26.163：最近一次**真实熄火沿**（电源 ON→OFF）的时刻；0 = 本会话没见过。
     *   供拉门上电「下车冷却期」读：刚熄火几分钟内的锁态翻转 / 门开沿属于
     *   「下车开门解联」，不是「人回来上车」。
     */
    fun engineOffSinceAt(): Long = engineOffSince

    /**
     * ★ 3.23.5：车况**最后一次真刷新**的时刻（brief 或熄火记忆，取较新的那个）。
     *
     * 用途：手动指令的事后复核要靠它区分两种"没变化"——
     *   · 刷新时间前进了 + engineOff 没变 ⇒ 车机明确说"没启动"（真·没执行，可记学习失败）；
     *   · 刷新时间没动 ⇒ 压根没有新证据（链路/推送的问题，不许记失败，否则误学）。
     */
    fun lastCondAt(): Long = maxOf(briefAt, engineOffAt)

    /**
     * 控车前门控。
     *
     * @param action 与 [WebBridge.cmd] / [BleScanService] 自动控车同名
     *               （"unlock" / "lock" / "trunk_open" / "start" / "off" / "ac_on" …）。
     *               "运行中拒绝"对**所有** action 生效；"已达成跳过"只对 unlock / lock 生效。
     * @return [Decision.Pass]（放行）/ [Decision.Block]（运行中拒绝）/ [Decision.Done]（已达成跳过）
     */
    fun gate(action: String): Decision {
        /* ★★★ 3.24.75（用户 2026-11-21，两句话合起来才是定案）：
             · 「不管是老钥匙还是新钥匙。只要上穿就解锁、下穿就上锁。**不加云端判定**，
                除非抑制拦截」→ **解锁方向全部放开**；
             · 「**后备箱 门态锁车逻辑不能删**。拦截的控制日志要显示，警告正常发」
                → **锁车方向保留门/箱拦截**（安全方向，宁可少锁一次也不能夹着门锁）。

           ⇒ 这里只短路 unlock；lock 继续走下面的「后备箱 / 四门开着 → Block」。
           ⚠ 车道「已锁就跳过」那条仍然是删掉的（2026-10-17 指令），别加回来。 */
        if (action == "unlock") return Decision.Pass

        val now = System.currentTimeMillis()

        // ★★★ 3.15.50（用户 2026-10-11「后备箱开启的状态。不进行锁车指令」）：
        //   **后备箱开启中 → 拒绝锁车**。放在最前面 —— 它读的是**独立记忆**（[trunkOpenFresh]，
        //   15 分钟窗口），**不受**下面 20 秒车况新鲜窗口限制，所以"人已走远、车况早已停刷"时
        //   照样挡得住。只对 `lock` 生效，其它动作一律不受影响。
        if (action == "lock") {
            val trunk = trunkOpenFresh()
            if (trunk == true) {
                // ★★★ 3.16.82（用户 2026-10-22「B」）：**新鲜读数优先于长记忆**。
                //
                //   记忆窗是「人走远、车况早已停刷」时的兜底，代价是它是个**旧值**：
                //   用户在箱边把后备箱关上、车况刚刷过一次（≤20 秒），记忆却还写着「开着」——
                //   这一版之前就照旧拦，用户看到的就是"关好了还锁不上，过一会儿才行"。
                //   现在只要**新鲜窗内**的车况明确说 `trunk_open == false`，就以它为准放行。
                //   ⚠ 只有在「明确读到 false」时才放行；读不到 / 没有这个键 / 已过期 ⇒ 维持拦截。
                val freshSaysClosed = try {
                    if (briefJson.isNotBlank() && briefAt > 0L && now - briefAt <= FRESH_MS) {
                        val o = JSONObject(briefJson)
                        !o.isNull("trunk_open") && !o.optBoolean("trunk_open")
                    } else false
                } catch (_: Throwable) { false }
                if (!freshSaysClosed) {
                    val why = "后备箱开启中 → 不执行锁车（请先关好后备箱）"
                    AppLog.add("[车况门控] ✗ 拒绝 $action：$why")
                    return Decision.Block(why)
                }
                AppLog.add("[车况门控] ✓ 后备箱记忆=开，但 ${now - briefAt}ms 前的车况=**已关** → 以新鲜为准放行 $action")
            }

            /* ★★★ 客户需求（2026-10-29）：「上锁加入 5 门验证」。
             *
             *   5 门 = 四扇车门 + 后备箱。后备箱那段在上面（3.15.50 就有），这里补四门。
             *   数据来源两条，同一份记忆：云端 `door_open_n`/`door_open_known`，
             *   蓝牙 0x3D 的 doorLeftFront/RightFront/LeftRear/RightRear（1=关 / 2=开）。
             *
             *   为什么用长记忆而不是 20 秒新鲜窗：要拦的正是「开门下车、人已走远」那一刻，
             *   车况缓存必然早过期，用新鲜窗这条拦截对自动锁车等于不存在。
             *
             *   同时参照后备箱 3.16.82 的**新鲜优先**规则：记忆说开着、但 20 秒内的车况
             *   明确说四门全关 ⇒ 以新鲜为准放行。否则用户「关好门站在车边锁车」会被旧值
             *   拦到 15 分钟，体感就是"门明明关了锁不上"。
             */
            val openDoors = doorOpenFreshN()
            if (openDoors != null && openDoors > 0) {
                /* ★★★ 3.26.68：**只有比门位记忆更新的 brief 才有资格放行。**
                   以前只判「brief 在 20 秒内」，于是蓝牙 1 秒前刚读到门开，
                   会被 18 秒前的云端「全关」放行 —— 车机照样拒锁，用户看到的是"点了没反应"。
                   现在要求 briefAt 晚于产生 openDoors 的那份记忆。 */
                val doorMemAt = maxOf(doorBleAt, doorAt)
                val freshSaysAllClosed = try {
                    if (briefJson.isNotBlank() && briefAt > doorMemAt && now - briefAt <= FRESH_MS) {
                        val o = JSONObject(briefJson)
                        val known = if (o.isNull("door_open_known")) -1 else o.optInt("door_open_known", -1)
                        val opened = if (o.isNull("door_open_n")) -1 else o.optInt("door_open_n", -1)
                        known > 0 && opened == 0
                    } else false
                } catch (_: Throwable) { false }
                if (!freshSaysAllClosed) {
                    /* ★ 3.26.95：能定位到具体门就点名 —— 用户看到的不能只是「2 扇开着」。 */
                    val names = doorOpenNames()
                    val why = if (names.isNotEmpty())
                        "车门未关好（$names 开着）→ 不执行锁车（请先关好车门）"
                    else
                        "车门未关好（$openDoors 扇开着）→ 不执行锁车（请先关好车门）"
                    AppLog.add("[车况门控] ✗ 拒绝 $action：$why")
                    return Decision.Block(why)
                }
                AppLog.add("[车况门控] ✓ 车门记忆=$openDoors 扇开，但 ${now - briefAt}ms 前的车况=**已全关** → 以新鲜为准放行 $action")
            }
        }

        // 缓存过期 / 没有 / 时间戳无效 → 判不出 ⇒ 默认放行（= 用户要的「超时默认执行」）
        if (briefJson.isBlank() || briefAt <= 0L || now - briefAt > FRESH_MS) return Decision.Pass

        /* ★★★ 3.26.79（用户 2026-11-26「把用车速判定的前置条件全部取消。云端车速判定很容易导致误判」）：
           **「运行中 ⇒ 拒绝」整段删除。**

           历史包袱：3.15.42 起「运行中」的唯一判据就是云端 `speed`（>0，3.21.09 放宽到 >2）。
           为此还叠过一层「自洽闸」（3.22.07：speed 与 engine_on / power_gear 矛盾就判坏数据）。
           为什么还是要去掉：
             · 云端 speed 是**快照**，会带着上一段行程的残值推上来 —— 熄火锁车 19 秒后
               报 38 km/h 有实证（3.22.07 那张截图），自洽闸也救不了
               （停车通电时 power_gear 本来就是 3，矛盾判据直接失效）；
             · 网络差 / 云端不推时 speed 缺失，闸门形同不存在，行为前后不一致；
             · 它拦的都是「人已经在车边、想解锁/开空调」的时刻 —— 误拦一次体感就是"点了没反应"。
           ⇒ 现在远程控制不再看车速。真正的安全边界仍在：
             · 锁车看车门/后备箱是否关好（上方门控）；
             · 微动通道看 0x28 未启动 / 电源挡位 / 熄火记忆（MicroRemoteGate.stateBlockReason）；
             · 车机侧对行驶中的遥控本身也会拒绝（这是车自己的硬保护，App 拦不拦都改不了它）。 */

        // ② / ③ 「已达成跳过」**已按用户 2026-10-17 指令取消**：
        //   「蓝牙锁车取消网络验证」「取消自动手动 锁车 解锁前网络验证车辆锁车状态」。
        //   为什么取消：车机把新锁态推上云有 3~6 秒滞后，控车前查到的常是**旧状态** ——
        //   车明明没锁上、缓存却报已锁 ⇒ Done 跳过 ⇒ **真没锁上**（用户实锤的丢锁场景）。
        //   ⇒ 锁车/解锁一律照发：蓝牙指令车机侧幂等，云端重复下发有 lastReportedState
        //     冷却兜底（cloud_same），防重复不靠这里。
        //   仍保留的 **安全护栏**（与"验证锁车状态"无关，继续生效）：
        //     · 后备箱 / 车门开启中拒绝锁车（上方入口处，3.15.50 + 5 门验证）。
        //   ⚠ 「车辆行驶中一律拒绝」已按 3.26.79 指令删除（车速判据整体取消）。
        //
        //   —— 原实现（3.15.29，已废弃，留档）：
        //     "unlock" 且 locked==false → Done(「车辆已是解锁状态，无需重复解锁」)；
        //     "lock"   且 locked==true  → Done(「车辆已是锁车状态，无需重复锁车」)。
        return Decision.Pass
    }
}
