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
 * 落地成四条判据（按优先级，命中即返回）：
 *   ① **车辆运行中**（= 车速 > [SPEED_BLOCK_KMH]=2 km/h）→ **一律拒绝**任何远程控制命令（`Block`）；
 *      ⚠ 上电（power_gear==3 / engine_on==true）**不算**运行中 —— 见下方字段口径与 3.15.42 说明。
 *   ② `unlock` 且已知「当前已解锁」→ 目标已达成，跳过（`Done`）；
 *   ③ `lock`   且已知「当前已锁车」→ 目标已达成，跳过（`Done`）；
 *   ④ `lock`   且已知「**后备箱开启中**」→ **拒绝锁车**（`Block`，3.15.50）。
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
 *   · `speed`      > 2     ⇔ **正在行驶 —— "运行中"的唯一判据；阈值见 [SPEED_BLOCK_KMH]**
 *                            （3.15.42 起判速度不看上电；3.21.09 把 > 0 放宽到 > 2，滤掉 1 km/h 抖动）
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

    /**
     * ★ 3.21.09（用户 2026-11-04 指令）：「运行中」的车速门槛，单位 km/h，**严格大于**才拦。
     *
     * 由 3.15.42 的 `> 0` 放宽到 `> 2`：云端 speed 有 0.5~1.5 km/h 的静态抖动，
     * 停车怠速/通电时常被读成 1 km/h，导致「车停着也把所有远程控制全拒」。
     * ⇒ 阈值只在这里定义一处，调用方一律读它，别再写死数字。
     */
    const val SPEED_BLOCK_KMH = 2.0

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

    /**
     * ★★★ 3.23.10（用户 2026-11-13）：「**0x3d云端都15秒内**」。
     *
     *   「临时下车」判熄火只认 **15 秒内**的结论 —— 0x3D 与云端两路**同一个窗口**。
     *   理由：这条判据决定"要不要临时豁免自动锁车"，用 15 分钟长记忆等于
     *   「半小时前车没熄火」也能豁免现在这一趟，风险太大；15 秒足够覆盖
     *   "人走远、判定刚触发"这个瞬间，超时就走下一条判据（现拉云端 / 媒体蓝牙）。
     *
     *   ⚠ 与 [ENGINE_MEMO_MS]（15 分钟）**不是**同一件事：
     *     · [ENGINE_MEMO_MS] 仍给「启动/熄火自学习复核」用（[engineOffMemo]），要跨整段行程；
     *     · 本窗口只给「临时下车」用（[engineOffBleMemo] / [engineOffCloudMemo]）。
     */
    private val TEMPPARK_FRESH_MS: Long get() = AdvancedConfig.long("carstate.tempparkEngineFreshMs")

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
     * ★★★ 3.16.8（用户 2026-10-16）：「车辆是否已熄火」的**独立记忆**。
     *
     *   为什么需要它：原话「临时下车勾选后，必须是在**车辆没有熄火**的前提下，才不进行自动锁车；
     *   如果车辆他自己已经熄火了，这个必须得锁车。」
     *   ⇒ 锁车豁免要读熄火状态，而它必须在**人已经走远、车况早已停刷**时仍然有效 ——
     *     20 秒新鲜窗（[FRESH_MS]）根本兜不住，所以照 [trunkOpen] 的办法单独长时间记忆。
     *   null = 从未上报过；值由 [record] 在车况真带 `engine_on` 时更新。
     */
    @Volatile
    private var engineOff: Boolean? = null

    /** ★ 3.16.8：上面这个读数的时间戳（用于 [engineOffMemo] 判记忆是否过期）。 */
    @Volatile
    private var engineOffAt: Long = 0L

    /* ★★★ 3.23.9（用户 2026-11-13）：「0x3d 数据优先 云端数据次之 最后才是媒体」。
     *
     *   熄火结论必须能**分清是谁给的** —— 0x3D 是车机实时帧（车还通电就一直在推），
     *   云端 brief 是车机推上云的快照（可能落后十几秒、也可能是上一段行程的残值）。
     *   两笔写进同一个字段的话，后写的会把先写的盖掉，优先级就无从谈起。
     *   ⇒ 按来源各存一份 + 各带时间戳，判定时按 [engineOffBleMemo] → [engineOffCloudMemo] 取。
     *
     *   ⚠ [engineOff] / [engineOffAt] 仍保留 —— 它们是「最近一次任一来源」的影子值，
     *     只给 [lastCondAt] 这类"有没有新证据"的判断用，不再作为熄火判据本身。
     */
    @Volatile
    private var engineOffBle: Boolean? = null

    @Volatile
    private var engineOffBleAt: Long = 0L

    @Volatile
    private var engineOffCloud: Boolean? = null

    @Volatile
    private var engineOffCloudAt: Long = 0L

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
        /* ★ 3.23.34：锁位在闸门**之前**采信 —— 见 [lockMemo] 的注释。
           慢变量不该被 5 秒闸门连坐；这份快照的其它字段照旧按原规则整份丢弃。 */
        try {
            val o0 = JSONObject(json)
            if (!o0.isNull("locked")) noteLock(o0.optBoolean("locked"), atMs)
        } catch (_: Throwable) {}

        val snapMs = cloudSnapMs(json)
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
            if (!o.isNull("trunk_open")) {
                trunkOpen = o.optBoolean("trunk_open")
                trunkAt = atMs
            }
            // ★ 2026-10-29「5 门验证」：车门开合也进独立长记忆。
            //   只认「车机真的报过至少一扇门」的读数（door_open_known > 0）——
            //   未上报（known=0）时 open_n 恒为 0，照收就会把"不知道"记成"全关"，
            //   那这条拦截对老钥匙/车机休眠的车等于没有。
            val openKnown = if (o.isNull("door_open_known")) -1 else o.optInt("door_open_known", -1)
            if (openKnown > 0 && !o.isNull("door_open_n")) {
                val openNow = o.optInt("door_open_n", 0).coerceIn(0, 4)
                doorOpenN = openNow
                doorAt = atMs
                // ★★★ 3.21.83（用户）：「车况车门开」也算人已到车 ⇒ 空调豁免窗口提前结束。
                if (openNow > 0) {
                    try { AcSuppressWindow.clear("车况读到车门开（$openNow 扇）") } catch (_: Throwable) {}
                }
            }
            // ★ 3.16.8：`engine_on == false` ⇔ 已熄火 / 下电（口径同 BydLocal 里 `off` 指令的前置判定）。
            // ★ 3.23.9：同时写「云端来源」那一份，供「0x3D 优先」的熄火判据分级使用。
            if (!o.isNull("engine_on")) {
                val offNow = !o.optBoolean("engine_on")
                engineOffCloud = offNow
                engineOffCloudAt = atMs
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
     *   · `locked`     ← `isDoorLockLocked(s)`（官方 so 的语义判定，不猜字节位）
     *   · `engine_on`  ← `!isCarStalled(s)`（同一套 so 语义）
     *   · `power_gear` ← `s.powerGear`（3 = ON / 已上电）
     *
     * ⚠ **车速拿不到**：`CarConditionStatus` 的 24 个字段里**没有车速**，
     *   而「运行中一律拒绝」的唯一判据是 `speed > 0`（3.15.42 定案）。
     *   ⇒ 蓝牙车况**无法**独立承担「运行中拒绝」，那一关仍必须靠云端 time 同步下来的 speed。
     *     这是原厂 so 的结构限制，不是实现偷懒 —— 所以这里绝不编一个 speed 出来。
     *
     * 新鲜度处理：云端 brief 若已过期（超 [FRESH_MS]），**不继承它的旧键**（尤其旧 `speed`），
     *   直接只装蓝牙字段重建 —— 否则会把几分钟前的 speed 当"现在"用，误拒一切指令。
     *
     * @param s    官方 so 解出的车况
     * @param atMs 收帧时刻
     */
    fun recordBle(s: CarConditionStatus, atMs: Long) {
        try {
            val locked = runCatching { BtJniUtils.isDoorLockLocked(s) }.getOrNull()
            val stalled = runCatching { BtJniUtils.isCarStalled(s) }.getOrNull()
            val gear = s.powerGear.toInt() and 0xFF

            // 独立长记忆：熄火状态（与 record() 同口径，供「临时下车豁免」使用）
            // ★ 3.23.9：这一笔是 **0x3D 来源**，优先级最高（见 [engineOffBleMemo]）。
            val engineOn = stalled?.let { !it }
            if (engineOn != null) {
                engineOffBle = !engineOn
                engineOffBleAt = atMs
                engineOff = !engineOn
                engineOffAt = atMs
            }

            // ★★★ 3.16.82（用户 2026-10-22「A」）：**后备箱也能被蓝牙刷新**。
            //
            //   之前这里只写 locked/engine_on/power_gear，trunk 只有云端 brief 能更新
            //   ⇒ 「开过后备箱→关好→锁车」要等云端某次刷新才解锁拦截，最长 15 分钟。
            //   官方 so 的 24 字段里 `doorRearDoor` 就是尾门（`toChineseSummary` 打 `尾=`），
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
        doorOpenN = null
        doorAt = 0L
        engineOff = null
        engineOffAt = 0L
        engineOffBle = null
        engineOffBleAt = 0L
        engineOffCloud = null
        engineOffCloudAt = 0L
    }

    /** 后备箱是否**已知且仍在有效记忆窗口内**开启（null = 判不出 / 过期）。 */
    private fun trunkOpenFresh(): Boolean? {
        if (trunkAt <= 0L) return null
        if (System.currentTimeMillis() - trunkAt > TRUNK_MEMO_MS) return null
        return trunkOpen
    }

    /**
     * ★ 2026-10-29「5 门验证」：四门里**已知且仍在记忆窗口内开着的门数**（null = 判不出 / 过期）。
     *   记忆窗口与后备箱同一个（[TRUNK_MEMO_MS]，默认 15 分钟）。
     */
    private fun doorOpenFreshN(): Int? {
        if (doorAt <= 0L) return null
        if (System.currentTimeMillis() - doorAt > TRUNK_MEMO_MS) return null
        return doorOpenN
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
     *   · 看门态：DK 读 0x3D（[useBle]=true，车机主动推的真值）；
     *     老钥匙 0x3D 恒无 ⇒ [useBle]=false，每轮现拉一次云端（[refresh]）；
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
         * ★ 3.24.75：`useBle=true`（DK 读 0x3D）时，**判不出门态就现拉一次云端**再判。
         *
         *   为什么需要：DK 的 0x3D 只在蓝牙连着时才推。人走远、链路一断，0x3D 就停 ——
         *   而「布防补锁」要解决的恰恰就是「人走了、别人把门关上」这件事。
         *   没有这条回落，DK 车上布防会 3 分钟全程「车门=判不出」，形同虚设。
         *   0x3D 有真值就绝不去打扰云端（主通道仍是车机主动帧）。
         */
        refreshIfUnknown: Boolean = false,
        afterClosedMs: Long = 10_000L,
        requireBelowLockLine: Boolean = true,
        isBelowLockLine: () -> Boolean = { true },
        forceLock: () -> Boolean = { false },
        refresh: suspend () -> Unit = {},
    ): DoorWait {
        val step = stepMs.coerceAtLeast(500L)
        var elapsed = 0L
        var round = 0
        while (elapsed < maxMs) {
            kotlinx.coroutines.delay(step)
            elapsed += step
            round++
            if (forceLock()) {
                AppLog.add("[车门验证] ⚡ 第 ${round} 轮（${elapsed / 1000}s）：信号已丢失 ≥2 秒 → 不再等门状态，直接上锁")
                return DoorWait.FORCE_LOCK
            }
            /* DK 走 0x3D（车机主动推，已在 store 里）；老钥匙 0x3D 恒无 ⇒ 每轮现拉一次云端。 */
            if (!useBle) { try { refresh() } catch (_: Throwable) {} }
            var doorOpen = anyDoorOpenKnown()          // true=开 / false=关 / null=判不出
            var trunkOpen = trunkOpenKnown()
            if (useBle && refreshIfUnknown && (doorOpen == null || trunkOpen == null)) {
                AppLog.add("[车门验证] … 第 ${round} 轮（${elapsed / 1000}s）：0x3D 判不出门态" +
                    "（链路可能已断）→ 现拉一次云端再判")
                try { refresh() } catch (_: Throwable) {}
                doorOpen = anyDoorOpenKnown()
                trunkOpen = trunkOpenKnown()
            }
            AppLog.add("[车门验证] … 第 ${round} 轮（${elapsed / 1000}s，源=${if (useBle) "0x3D" else "云端"}）：" +
                "车门=${when (doorOpen) { true -> "开着"; false -> "已关"; else -> "判不出" }}" +
                " 后备箱=${when (trunkOpen) { true -> "开着"; false -> "已关"; else -> "判不出" }}")
            if (doorOpen == false && trunkOpen == false) {
                /* ★ 用户口径：关好之后再看 10 秒 —— 人可能只是把门带上又走回来。 */
                if (afterClosedMs > 0L) {
                    kotlinx.coroutines.delay(afterClosedMs)
                    elapsed += afterClosedMs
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
        if (briefJson.isBlank() || briefAt <= 0L) return null
        if (System.currentTimeMillis() - briefAt > maxAgeMs) return null
        return try {
            val o = JSONObject(briefJson)
            if (o.isNull("locked")) null else o.optBoolean("locked")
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
                else -> return          // 其余动作（空调/闪灯/启动…）brief 里没有对应键，不动
            }
            record(o.toString(), System.currentTimeMillis())
        } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.23.9（用户 2026-11-13）：「0x3d数据优先」。**0x3D 帧给过的熄火结论**。
     *
     *   0x3D 是车机实时帧（车一通电就按秒推），比云端快照真得多 —— 它说没熄火就是没熄火，
     *   不该再被云端一份可能落后十几秒的快照覆盖。
     *
     * ★★★ 3.23.10：「0x3d云端都15秒内」—— 窗口由 15 分钟收紧到 **15 秒**（[TEMPPARK_FRESH_MS]）。
     *   15 秒内没有新的 0x3D 帧 ⇒ 判不出，交给现拉云端 / 媒体蓝牙兜底。
     *
     * @return true = 0x3D 说已熄火 / false = 0x3D 说未熄火 / null = 15 秒内没有 0x3D 结论
     */
    fun engineOffBleMemo(): Boolean? {
        if (engineOffBleAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffBleAt > TEMPPARK_FRESH_MS) return null
        return engineOffBle
    }

    /**
     * ★★★ 3.23.9：**云端 brief 给过的熄火结论**（0x3D 之后才轮到它）。
     * ★ 3.23.10：窗口同样收紧到 **15 秒**（[TEMPPARK_FRESH_MS]）。
     *
     * @return true = 云端说已熄火 / false = 未熄火 / null = 15 秒内没有云端结论
     */
    fun engineOffCloudMemo(): Boolean? {
        if (engineOffCloudAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffCloudAt > TEMPPARK_FRESH_MS) return null
        return engineOffCloud
    }

    /**
     * ★★★ 3.16.8（用户 2026-10-16）：车辆是否**已知处于熄火 / 下电状态**。
     *
     *   判据：`engine_on == false`（等价 `power_gear != 3`）。
     *   ⚠ 与 [trunkOpenFresh] 同理，走**长记忆窗口**（[ENGINE_MEMO_MS]，默认 15 分钟），
     *     不用 20 秒的新鲜窗 —— 要判定的场景恰恰是「人已走远、车况早已停刷」，
     *     20 秒窗必然判不出，「车熄火了就必须锁车」这条需求就落空了。
     *
     *   用途：`BleScanService` 里「临时下车」的**不锁车豁免**必须先过这一关 ——
     *   车已熄火 ⇒ 临时下车场景结束 ⇒ 豁免失效、照常锁车。
     *
     *   ★ 3.23.9：**按来源分级** —— 0x3D（[engineOffBleMemo]）优先，云端（[engineOffCloudMemo]）次之。
     *     两笔来源在写入时就分开了，这里只是按优先级取第一个非 null 的。
     *   ★ 3.23.10：本函数回到**长记忆**（[ENGINE_MEMO_MS] 15 分钟），不再走 15 秒窗口 ——
     *     它的调用方是「启动/熄火自学习复核」，要跨整段行程判"这一趟动作有没有生效"；
     *     15 秒窗口会把整段行程的复核全判成"判不出"。15 秒窗口只给临时下车用。
     *
     * @return true = 已熄火 / false = 未熄火（通电中）/ null = 判不出（从未上报或记忆过期）
     */
    fun engineOffMemo(): Boolean? {
        if (engineOffAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffAt > ENGINE_MEMO_MS) return null
        return engineOff
    }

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
                val freshSaysAllClosed = try {
                    if (briefJson.isNotBlank() && briefAt > 0L && now - briefAt <= FRESH_MS) {
                        val o = JSONObject(briefJson)
                        val known = if (o.isNull("door_open_known")) -1 else o.optInt("door_open_known", -1)
                        val opened = if (o.isNull("door_open_n")) -1 else o.optInt("door_open_n", -1)
                        known > 0 && opened == 0
                    } else false
                } catch (_: Throwable) { false }
                if (!freshSaysAllClosed) {
                    val why = "车门未关好（$openDoors 扇开着）→ 不执行锁车（请先关好车门）"
                    AppLog.add("[车况门控] ✗ 拒绝 $action：$why")
                    return Decision.Block(why)
                }
                AppLog.add("[车况门控] ✓ 车门记忆=$openDoors 扇开，但 ${now - briefAt}ms 前的车况=**已全关** → 以新鲜为准放行 $action")
            }
        }

        // 缓存过期 / 没有 / 时间戳无效 → 判不出 ⇒ 默认放行（= 用户要的「超时默认执行」）
        if (briefJson.isBlank() || briefAt <= 0L || now - briefAt > FRESH_MS) return Decision.Pass

        val o = try {
            JSONObject(briefJson)
        } catch (_: Throwable) {
            return Decision.Pass
        }

        // ① 车辆运行中 → 拒绝（★ 3.21.17：**锁车不再看车速**）
        //   ★ 3.15.42（用户 2026-10-10 指令）：**"运行中"唯一判据 = 有时速**。
        //     「上电不能判定为运行中」—— power_gear==3 / engine_on==true 只代表"已上电"，
        //     停车通电/车里开空调时这两个都会命中；旧版据此把用户上车通电当成"运行中"→
        //     所有远程控制被全拒，是错的。现在只看车速。
        //   ★ 3.21.09（用户 2026-11-04 指令）：阈值由 `> 0` 放宽到 `> 2` km/h ——
        //     车速传感器/云端上报有 0.5~1.5 km/h 的静态抖动，停车怠速时常被读成 1 km/h，
        //     结果「车明明停着」也把解锁拦掉。2 km/h 以内一律视为静止。
        //   ★★★ 3.21.17（用户 2026-11-04 指令「取消锁车前的车速判定」）：
        //     **锁车方向彻底不看车速** —— 自动离开锁车那一刻人已经走远，云端那份 speed
        //     本来就常常是旧快照/取不到，用它拦锁车的实际效果是「车停着也锁不上」。
        //     车速判据只对其它动作（解锁/空调/闪灯…）保留。
        val speed = if (o.isNull("speed")) 0.0 else o.optDouble("speed", 0.0)
        if (action != "lock" && speed > SPEED_BLOCK_KMH) {
            val engineOn = if (o.isNull("engine_on")) null else o.optBoolean("engine_on")
            val powerGear = if (o.isNull("power_gear")) -1 else o.optInt("power_gear", -1)
            /* ★★★ 3.22.07（用户 2026-11-10 截图：13:53:02 刚锁车成功，13:53:21 解锁被
               「有时速 38.0 km/h」拦住 —— 19 秒前才熄火锁车，车不可能在跑 38）：
               车速这条判据本身是对的（行驶中一律不远程控制），问题在**数据自洽性**：
               云端车况里 speed 会带着上一段行程的残值/错配值推上来，而它旁边那两个
               「车到底动不动」的字段是可信的。所以加一道自洽闸 ——
               **只有车速与动力态同时成立才算「真的在跑」**：
                 · engine_on==true（燃油/混动在跑） 或
                 · power_gear==3（EV READY / 行驶挡）
               两者都不成立却报 38 km/h ⇒ 判为坏数据，放行并留日志（不静默）。
               ⚠ 仍然遵守 3.15.42「运行中唯一判据 = 有时速」：真正在跑时两个动力字段必然
                 对得上，这道闸不会放过任何一辆真在行驶的车。 */
            val powerConsistent = (engineOn == true) || powerGear == 3
            if (!powerConsistent) {
                AppLog.add("[车况门控] ⚠ 放行 $action：车速 $speed km/h 与动力态矛盾" +
                    "（engine_on=$engineOn power_gear=$powerGear）→ 判为陈旧/错配数据，不拦")
            } else {
                val why = "车辆运行中（有时速 $speed km/h）→ 一律不执行远程控制"
                AppLog.add("[车况门控] ✗ 拒绝 $action：$why" +
                    "（speed=$speed engine_on=$engineOn power_gear=$powerGear）")
                return Decision.Block(why)
            }
        }

        // ② / ③ 「已达成跳过」**已按用户 2026-10-17 指令取消**：
        //   「蓝牙锁车取消网络验证」「取消自动手动 锁车 解锁前网络验证车辆锁车状态」。
        //   为什么取消：车机把新锁态推上云有 3~6 秒滞后，控车前查到的常是**旧状态** ——
        //   车明明没锁上、缓存却报已锁 ⇒ Done 跳过 ⇒ **真没锁上**（用户实锤的丢锁场景）。
        //   ⇒ 锁车/解锁一律照发：蓝牙指令车机侧幂等，云端重复下发有 lastReportedState
        //     冷却兜底（cloud_same），防重复不靠这里。
        //   仍保留的两条 **安全护栏**（与"验证锁车状态"无关，继续生效）：
        //     · 车辆行驶中一律拒绝任何远程控制（上方 ①）；
        //     · 后备箱开启中拒绝锁车（上方入口处，3.15.50 防夹）。
        //
        //   —— 原实现（3.15.29，已废弃，留档）：
        //     "unlock" 且 locked==false → Done(「车辆已是解锁状态，无需重复解锁」)；
        //     "lock"   且 locked==true  → Done(「车辆已是锁车状态，无需重复锁车」)。
        return Decision.Pass
    }
}
