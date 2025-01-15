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

    /** ★ 3.21.18：旧快照日志去重（同一批只打一行，别刷满诊断包）。 */
    private var lastStaleDropLogAt = 0L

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
                doorOpenN = o.optInt("door_open_n", 0).coerceIn(0, 4)
                doorAt = atMs
            }
            // ★ 3.16.8：`engine_on == false` ⇔ 已熄火 / 下电（口径同 BydLocal 里 `off` 指令的前置判定）。
            if (!o.isNull("engine_on")) {
                engineOff = !o.optBoolean("engine_on")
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
            val engineOn = stalled?.let { !it }
            if (engineOn != null) {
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
     * ★★★ 3.21.16（用户 2026-11-04 定案）——**锁车门验证等待窗**。
     * ★★★ 3.21.18（用户 2026-11-04 追加定案）**取消 10 秒上限，改成"一直判"**：
     *   「取消10秒 没有锁车就一直判定 每2秒一次 上穿就取消 信号丢失2秒后直接上锁」
     *
     *   为什么不能立刻拦截：门控读的是**记忆**，「刚关好门、车况还没刷新」是常态 ——
     *   一看到旧值就取消，用户体感就是「门明明关了却锁不上」。
     *
     *   现在的循环（每 [stepMs]=2 秒一轮，直到出结果）：
     *     · [shouldAbort] 命中（信号回到上锁阈值以上，人回来了）→ [DoorWait.ABORTED]；
     *     · [forceLock] 命中（信号已丢失 ≥2 秒，人走远了/蓝牙断了）→ [DoorWait.FORCE_LOCK]
     *       —— **直接锁，不再等门状态**；
     *     · 四门 + 后备箱都确认关闭 → [DoorWait.CLOSED]；
     *     · 跑到 [maxMs] 安全上限（默认 10 分钟，防协程永挂）→ [DoorWait.TIMEOUT]。
     *
     *   ⚠ 只认**明确读到关闭**：`null`（从没上报 / 记忆过期 / 现拉失败）不算关，继续下一轮。
     *
     * @param stepMs      采样间隔，默认 2000ms
     * @param maxMs       安全上限，默认 10 分钟（不是业务窗口，只是防"永远不结束"）
     * @param shouldAbort 每轮询问：信号是否已回到上锁阈值以上
     * @param forceLock   每轮询问：信号是否已丢失 ≥2 秒（丢了就直接锁）
     * @param refresh     每轮刷新车况（调用方传现拉云端）
     */
    suspend fun awaitDoorsClosed(
        stepMs: Long = 2_000L,
        maxMs: Long = 600_000L,
        shouldAbort: () -> Boolean = { false },
        forceLock: () -> Boolean = { false },
        refresh: suspend () -> Unit = {},
    ): DoorWait {
        val step = stepMs.coerceAtLeast(200L)
        var elapsed = 0L
        var round = 0
        while (elapsed < maxMs) {
            kotlinx.coroutines.delay(step)
            elapsed += step
            round++
            if (shouldAbort()) {
                AppLog.add("[车门验证] ✗ 第 ${round} 轮（${elapsed / 1000}s）前中止：判定信号已回到上锁阈值以上（人在车边）")
                return DoorWait.ABORTED
            }
            if (forceLock()) {
                AppLog.add("[车门验证] ⚡ 第 ${round} 轮（${elapsed / 1000}s）：信号已丢失 ≥2 秒 → 不再等门状态，直接上锁")
                return DoorWait.FORCE_LOCK
            }
            try { refresh() } catch (_: Throwable) {}
            val doorOpen = anyDoorOpenKnown()          // true=开 / false=关 / null=判不出
            val trunkOpen = trunkOpenKnown()
            if (doorOpen == false && trunkOpen == false) {
                AppLog.add("[车门验证] ✓ 第 ${round} 轮（${elapsed / 1000}s）：四门与后备箱均已确认关闭 → 继续锁车")
                return DoorWait.CLOSED
            }
            AppLog.add("[车门验证] … 第 ${round} 轮（${elapsed / 1000}s）：" +
                "车门=${when (doorOpen) { true -> "开着"; false -> "已关"; else -> "判不出" }}" +
                " 后备箱=${when (trunkOpen) { true -> "开着"; false -> "已关"; else -> "判不出" }}" +
                " → 2 秒后再看")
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
     * ★★★ 3.16.13（用户 2026-10-16）：车辆是否**已知处于熄火 / 下电状态**，**只要新鲜读数**。
     *
     *   与 [engineOffMemo] 的区别：这个走 [FRESH_MS]（20 秒）新鲜窗，**不**走 15 分钟长记忆。
     *   用途是给「临时下车」当**第一道判据** —— 新鲜窗内有读数就直接用（省一次云请求）；
     *   没有 / 过期 ⇒ 调用方**主动拉一次云端车况**（用户原话「获取一次云端车况」），
     *   现拉也拿不到才回落到 [engineOffMemo] 的长记忆做最后兜底。
     *
     * @return true = 已熄火 / false = 未熄火（通电中）/ null = 判不出（从未上报或读数已不新鲜）
     */
    fun engineOffFresh(): Boolean? {
        if (engineOffAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffAt > FRESH_MS) return null
        return engineOff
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
     *   ★ 3.16.13：现在它是**兜底**（第三道），第一道是 [engineOffFresh]，第二道是现拉云端车况。
     *
     * @return true = 已熄火 / false = 未熄火（通电中）/ null = 判不出（从未上报或记忆过期）
     */
    fun engineOffMemo(): Boolean? {
        if (engineOffAt <= 0L) return null
        if (System.currentTimeMillis() - engineOffAt > ENGINE_MEMO_MS) return null
        return engineOff
    }

    /**
     * 控车前门控。
     *
     * @param action 与 [WebBridge.cmd] / [BleScanService] 自动控车同名
     *               （"unlock" / "lock" / "trunk_open" / "start" / "off" / "ac_on" …）。
     *               "运行中拒绝"对**所有** action 生效；"已达成跳过"只对 unlock / lock 生效。
     * @return [Decision.Pass]（放行）/ [Decision.Block]（运行中拒绝）/ [Decision.Done]（已达成跳过）
     */
    fun gate(action: String): Decision {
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
             *   同时照抄后备箱 3.16.82 的**新鲜优先**规则：记忆说开着、但 20 秒内的车况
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
            val why = "车辆运行中（有时速 $speed km/h）→ 一律不执行远程控制"
            AppLog.add("[车况门控] ✗ 拒绝 $action：$why" +
                "（speed=$speed engine_on=$engineOn power_gear=$powerGear）")
            return Decision.Block(why)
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
