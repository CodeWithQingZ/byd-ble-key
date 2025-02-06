package com.qinl.car.pub

import com.byd.ble.channel.CarConditionStatus

/**
 * ★★★ 3.20.92：**微动按下识别**（依据实车抓包结论，非猜测）。
 *
 * ## 车端事实（2024 款唐 DM-i 荣耀版，王朝高配 PEPS 固件）
 *   · 车端**不存在** cmdType=0x25 的报文；`micro=0x25` 只是 App 内部标记。
 *   · 0x3D 是**事件驱动**推送，不是周期轮播：鉴权完成、静置、不碰门把手 ⇒ 车不发 0x3D。
 *   · 门把手微动 / 后备箱微动 / 门锁车窗变化 ⇒ PEPS 立即产生事件，**成对推两条 0x3D**
 *     （实车现象：一条车窗全开快照、一条车窗全关快照），两帧间隔极短。
 *   · 主动查询得到的 0x3D 应答包结构相同，但**不是事件** —— 用它做触发会误解锁。
 *
 * ## 本类的职责（只做一件事）
 *   在「**Notify 回调**」来源的 0x3D 上判断「是否成对爆发」：
 *   相邻两帧间隔 ≤ [PAIR_WINDOW_DEFAULT]ms ⇒ 判定为一次物理按压事件。
 *   ⚠ 查询应答必须由调用方传 `fromNotify=false`，根本不进本类 —— 这是文档点名的坑 5.3。
 *
 * ## 它不是万能判据
 *   遥控钥匙锁车/解锁也会推成对 0x3D（文档测试用例 6.4），两者在报文上无法区分。
 *   所以本类只负责「说有人按了东西」，**是否真的解锁由业务层再叠三道门**
 *   （已上锁 / RSSI 达标 / 开关打开），见 BleScanService.handleMicroPressed。
 */
object MicroSwitchGate {

    /** 成对窗口默认值（ms）。实车两帧几乎同时到，500ms 足够且能滤掉零星的周期补发。 */
    const val PAIR_WINDOW_DEFAULT = 500

    /** 同一轮按压的冷却：成对的 2 条只算一次，避免第 3 条 / 重发再触发一次解锁。 */
    private const val FIRE_COOLDOWN_MS = 3_000L

    /** 四门锁位三态（见 [lockState]）。常量必须定义在使用它的属性之前，否则 Kotlin 报未初始化。 */
    private const val LOCK_UNKNOWN = 0
    private const val LOCK_OPEN = 1
    private const val LOCK_CLOSED = 2

    fun interface Sink {
        /**
         * @param preLocked **按压发生之前**车是否四门全锁（= 2）。
         *   业务层必须用它判「已上锁」，**不能**用 `st` 里的锁位 —— 见下方 3.21.09 注释。
         */
        fun onMicroPressed(st: CarConditionStatus, gapMs: Long, preLocked: Boolean)
    }

    /** 业务层注册（BleScanService 在 onCreate 时挂上）。 */
    @Volatile
    var sink: Sink? = null

    @Volatile private var lastNotifyAt = 0L
    @Volatile private var lastFireAt = 0L

    /** 上一帧的锁位状态（见 [lockState]）—— 还没确认它到底是不是「按压序列的第一帧」。 */
    @Volatile private var prevLockState = LOCK_UNKNOWN
    @Volatile private var hasPrev = false

    /**
     * ★★★ 3.21.09（用户 2026-11-04「微动开关解锁失败的日志，没有成功的」）：
     * **已确认的「按压前」锁位状态**。
     *
     * 现场（diag-20261104-1119 全量 25 次微动事件，0 次成功）：
     *   24 次死在「车未上锁」。可那台车当时明明是锁着的 ——
     *   因为**按压这个动作本身就会先把锁位从 2 改成 1**：
     *     `11:03:48 锁位=1,2,2,2`（左前先解、其余还是锁的）、紧跟 `1,1,1,1`（全解）。
     *   业务层原来拿**当前帧**的锁位判「已上锁」，读到的永远是"按压之后"的状态，
     *   所以这道门在物理上不可能成立 —— 不是灵敏度问题，是判据取错了时间点。
     *
     * ## 为什么不能简单取「上一帧」
     *   成对的两条 0x3D **都是按压之后**的状态（A=1,2,2,2 / B=1,1,1,1）。
     *   触发发生在 B，此时"上一帧"是 A，A 已经是按压后的 ⇒ 取上一帧仍然判不出。
     *   ⇒ 必须再往前退一帧：**只有在「上一帧与这一帧间隔 > 配对窗」时，上一帧才被追认成
     *     稳定状态**（它后面没有紧跟的帧 = 它没参与任何配对 = 它是真实的状态上报）。
     *     这个"追认"发生在下一帧到来时，所以永远比按压序列晚一步，恰好取到按压前的值。
     *
     * 时序示例（锁着车 → 按压）：
     *   L(-3min) 2,2,2,2   ← 上次锁车时推的
     *   A        1,2,2,2   ← 按压第 1 帧；此时 L 与 A 间隔大 ⇒ 追认 stable = L = 已锁 ✔
     *   B        1,1,1,1   ← 与 A 间隔 121ms ⇒ 配对命中，preLocked = stable = true → 解锁成功
     */
    @Volatile private var stableLocked = false
    @Volatile private var hasStable = false

    /**
     * ★★★ 3.23.29（用户 2026-11-13，diag-20261113-211936 实证）：
     * **「最近一次真实上报的完整锁位」** —— 给 [lockedNow] 用，与上面那对
     * `hasStable/stableLocked`（专给"按压前状态"用）严格分开。
     *
     * 病灶（日志原文）：
     *   21:18:32 `[直连] 0x3D 首帧 len=16` + `锁[LF=2 RF=2 LR=2 RR=2 尾=2]` —— 锁位明明是全 2（已锁）；
     *   21:18:59 `磁力手势 ▶ 瞬时 1058 μT ≥ 阈值 1000 μT` 之后立刻
     *   `磁力手势 → 跳过：解锁/上锁都开着，但车锁状态未知（等一帧 0x3D 再试）`。
     *
     * 为什么"明明有帧还说未知"：
     *   `stableLocked` 只会在**下一帧到来且间隔 > 配对窗**时被追认（[onNotify3d] 的追认分支），
     *   而[seed] 又依赖"查询应答"，本车机是纯被动推、不发查询（见 AdvancedConfig 的
     *   「蓝牙主动查车况周期 = 0」）。⇒ **整个会话只有一帧时，hasStable 永远是 false**，
     *   `lockedNow()` 恒为 null，磁力手势有 100% 的概率被跳过。
     *   这不是"再等一帧"能解决的，等多久都要等来**第二帧**，而车机静置时根本不推。
     *
     * 语义区分（别混）：
     *   · [stableLocked] = "做这个动作**之前**车锁着吗"（要被按压序列污染，故滞后一拍）；
     *   · [latestLocked] = "车**现在**锁着吗"（磁力手势定方向用，就该是最新一帧）。
     */
    @Volatile private var latestLocked: Boolean? = null
    /** [latestLocked] 的采集时刻（elapsedRealtime）。太旧就不能用来定方向了。 */
    @Volatile private var latestLockedAt = 0L
    /** 锁状态的有效期：车门锁不会自己变，但太久以前的不能代表"现在"。 */
    private const val LOCK_INFO_TTL_MS = 10 * 60_000L

    private fun putLatest(s: Int) {
        if (s == LOCK_UNKNOWN) return
        latestLocked = s == LOCK_CLOSED
        latestLockedAt = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * ★★★ 3.23.33（用户 2026-11-13，diag-20261113-215438）：
     * **我们自己控车后，车机连推的那几帧 0x3D 绝不能被当成「按了把手」。**
     *
     * 现场（21:53:55 → 21:53:56）：
     *   21:53:55 磁力手势 → 上锁（0x07 已受理）
     *   21:53:56 车机推 0x3D 首帧（锁位 2,2,2,2）
     *   21:53:56 联动第 2 步发熄火 → 车机 571ms 后再推一帧、59ms 后又推一帧
     *   21:53:56 [微动] 按了一下把手：两帧间隔 59ms · 按之前车是锁着的 → **补发解锁**
     *   ⇒ 刚锁上的车当场被自己解开。
     *
     * 为什么 seqDirty 没拦住：那一串帧的**锁位/门位/窗位一个都没变**（全 2 / 全 1），
     * 变的只有 [3] 车辆状态位和 [15] 校验位 —— 判据只认锁/门/窗，认不出"这是我们自己干的"。
     * 既然如此，就别靠帧内容猜：**控车发出后的 6 秒内，微动判定整段作废**，
     * 配对基线一并清掉（否则跨动作还会配对）。
     */
    @Volatile private var selfCmdUntil = 0L
    private const val SELF_CMD_MUTE_MS = 6_000L

    fun noteSelfCommand(action: String) {
        selfCmdUntil = System.currentTimeMillis() + SELF_CMD_MUTE_MS
        hasPrev = false
        prevLockState = LOCK_UNKNOWN
        prevLocks = null
        prevDoors = null
        prevWinLoc = null
        seqDirty = false
        AppLog.add("微动判定 ▶ 本机 $action 已发出，${SELF_CMD_MUTE_MS / 1000} 秒内不作微动判定（防自触）")
    }

    /**
     * ★★★ 3.23.30（用户 2026-11-13：「0x3d 只有在车况发生变化的时候才会发」）：
     *
     * 这台车机**不主动推状态**：查询帧不回 0x3D（实测 30+ 次全回 0x2b），
     * 重连也未必推（diag-20261113-211936：21:18:32 认证通过推了首帧，
     * 21:18:42 再认证就一帧没有）。⇒ 光等帧，等不到。
     *
     * **但我们自己每次控车都是确定知道的**：`CarActionRunner` 判定动作成功后会调这里。
     * 锁车成功 ⇒ 车一定锁了；解锁成功 ⇒ 车一定开了。这比任何传感器都准，
     * 而且零成本、零延迟、无副作用（不需要闪灯、不需要拉云端）。
     * 覆盖范围 = 蓝牙锁车/解锁、云端锁车/解锁、小爱、桌面卡、手动画中控、磁力手势自身。
     */
    fun noteSelfAction(locked: Boolean, why: String = "") {
        latestLocked = locked
        latestLockedAt = android.os.SystemClock.elapsedRealtime()
        AppLog.add("车锁状态 ▶ 本机动作写入「${if (locked) "已上锁" else "已解锁"}」" +
            (if (why.isBlank()) "" else "（$why）"))
    }

    /**
     * ★★★ 3.21.13（用户 2026-11-04 13:32 实况截图「这才是真的按了微动开关后解锁的实况」）：
     * **这一串连续帧里，锁位有没有变过** —— 变了就说明按键时**车自己正在锁/解锁**，
     * 不是"车纹丝不动、只报一句有人碰了把手"的纯微动，绝不能插手。
     *
     * ## 两条实测数据的分界（同一个面板，相隔 20 分钟）
     *   · **真微动**（13:32:37，解锁成功）：连续 7 帧，锁位全程 `0,0,0,0`（这一串帧压根不带锁位），
     *     间隔 60~149ms。车的锁位自始至终没变 ⇒ 干净 ⇒ 可以让 App 补一脚解锁。
     *   · **假微动**（13:05~13:09 那批 5 组）：第一帧 `1,2,1,2`、第二帧 `2,2,2,2`，
     *     全是**锁车/解锁动作的过渡帧**。其中 13:09:55 那一组还让 App 在车已经解开之后
     *     又发了一次解锁（多余）。
     *
     * ## 不判这一条会出什么事（比"解不开"严重）
     *   锁车动作收尾时，车会连推两条 `2,2,2,2`（本次日志里 `.868` 与 `.925` 间隔 57ms，两帧完全一致）。
     *   两帧一致 + 历史状态"已锁" ⇒ 会被当成微动 ⇒ **刚锁上的车被自己解开**。
     *   ⇒ 只要这一串里锁位变过，整串作废（[SEQ_GAP_MS] 内的帧算同一串）。
     */
    @Volatile private var prevLocks: IntArray? = null
    /**
     * ★ 3.23.40（用户 2026-11-13「微动老是误触」）：
     * 0x3D payload 第 13 字节 = **车辆状态**（0x20=熄火 / 0x22=上电）。
     *
     * 23:44:20 那次误触的原始帧（相隔 46ms）：
     *   `3D 00 01 0B 55 A5 6A 55 00 00 00 00 00 20 00 A5`
     *   `3D 00 01 0B 55 A5 6A 55 00 00 00 00 00 22 00 8F`   ← 只有 [13] 20→2、[15]校验和在变
     * 锁/[门]/[窗] 全没动 ⇒ 旧的 seqDirty 看不到 ⇒ 被当成「按了一下把手」。
     * 而那一下实际是「上电 / 一键启动」—— 车机在状态变化时同样严格连推两帧。
     * 真微动的两帧（11-04 13:32 现场）[13] 都是 0x00，不会被误挡。
     */
    @Volatile private var prevVeh: Int = -1
    @Volatile private var prevDoors: IntArray? = null
    @Volatile private var prevWinLoc: IntArray? = null
    @Volatile private var seqDirty = false

    /** 同一串连续帧的时间窗：超过这个间隔再来帧就算"新的一串"。 */
    private const val SEQ_GAP_MS = 1_500L

    /** 门位 / 窗位上「这一帧没带」的填充值（不是"关"，是"未上报"）。 */
    private const val UNKNOWN_DOOR = 0
    private const val UNKNOWN_WIN_LOC = 0

    /**
     * 锁位：**严格比对**，两个值都得如实相等。
     *   ★ 3.21.18（用户 2026-11-04）保持严格是有意的：`0,0,0,0 → 2,2,2,2`
     *     （15:28:42 那次）正是「车自己在锁车」的形态，放开会把刚锁上的车解开。
     */
    private fun changedStrict(a: IntArray, b: IntArray): Boolean {
        for (i in a.indices) if (a[i] != b[i]) return true
        return false
    }

    /**
     * ★★★ 3.23.42（用户 2026-11-14 00:14:59，diag-20261114-001734）：**「未知 → 已知」也是在变**。
     *
     * 现场两帧（相隔 59ms，前一帧距上一次输出已经 69 秒）：
     *   A 门[0 0 0 0]（未上报） 锁[0 0 0 0] → B 门[1 1 1 1]（关） 锁[0 0 0 0]
     *   这是**车机从休眠唤醒、分两帧补齐状态**，不是微动。
     * 但 [changedWildUnknown] 把「一端是 0」当作「不知道」直接跳过 ⇒ seqDirty 看不见 ⇒
     * 两帧锁位又全是 0 ⇒ 命中 3.21.19 那条「只报事件 ⇒ 当微动」⇒ 误解锁。
     */
    private fun unknownToKnown(a: IntArray, b: IntArray, unknown: Int): Boolean {
        for (i in a.indices) {
            if (a[i] == unknown && b[i] != unknown) return true
        }
        return false
    }

    /**
     * ★★★ 3.21.18（用户 2026-11-04「微动开关的给定信号已经很明显了 为什么还会被判断拦截」）：
     *   门位 / 窗位比对时，**「未上报」当通配符** —— 一端是填充值就跳过该项。
     *
     *   3.21.14 那版是裸 `contentEquals`，于是下面这两次真微动全被误判成"车自己在锁/解锁"：
     *     · 14:32:01  门位 `0,0,0,0 → 1,1,1,1`（0 = 这一帧没带门位，1 = 门关）
     *     · 15:41:19  窗位 `0,0,0,0 → 1,1,0,0`（0 = 没带窗位，1 = 窗已到位）
     *   两例锁位自始至终没变，变的只是"车把字段补齐了" —— 那不是状态翻转，是信息从无到有。
     *
     *   只对门 / 窗放开、锁位不放，是有意的取舍：
     *     · 门 / 窗的 0 物理上就是"未携带"，补成 1 不可能是"车在锁车"；
     *     · 锁位的 0→2 既可能是补齐、也可能是车正在锁，分不清就按危险方向处理（仍拦）。
     */
    private fun changedWildUnknown(a: IntArray, b: IntArray, unknown: Int): Boolean {
        for (i in a.indices) {
            if (a[i] == unknown || b[i] == unknown) continue
            if (a[i] != b[i]) return true
        }
        return false
    }


    /**
     * 四门锁位三态：全 2 = 已锁 / 全 1 = 未锁 / 其它 = 未知。
     *
     * ★ 3.21.09：必须区分「未锁」和「未知」。现场日志（02:00:00:00:00:25 那台车）
     *   出现过 `四门锁位=0,0,0,0` —— 那是**这一帧没带锁位**，不是"车没锁"。
     *   若把 0 当成未锁，一发这种帧就把「按压前已上锁」的记忆冲掉，之后必然全失败。
     *   混合态（如 1,2,2,2，按压过程中的中间帧）同样不算稳定状态。
     */
    private fun lockState(st: CarConditionStatus): Int = try {
        val l = intArrayOf(
            st.doorLockLeftFront.toInt() and 0xFF,
            st.doorLockLeftRear.toInt() and 0xFF,
            st.doorLockRightFront.toInt() and 0xFF,
            st.doorLockRightRear.toInt() and 0xFF,
        )
        when {
            l.all { it == 2 } -> LOCK_CLOSED
            l.all { it == 1 } -> LOCK_OPEN
            else -> LOCK_UNKNOWN
        }
    } catch (_: Throwable) { LOCK_UNKNOWN }

    private fun pairWindow(): Long = try {
        AdvancedConfig.int("micro.pairMs").toLong()
    } catch (_: Throwable) {
        PAIR_WINDOW_DEFAULT.toLong()
    }.coerceIn(120L, 2_000L)

    /**
     * ★ 3.21.09：用**查询应答**（`fromNotify=false`）的权威锁位校准「按压前状态」。
     *
     * 为什么要它：服务刚起来、车还没推过任何事件帧时，[stableAllLocked] 是空的，
     * 冷启动后的**第一次**按压会因判不出"已上锁"而失败 —— 正是用户反馈的形态。
     * 查询应答是车机对"现在什么状态"的直接回答，用它打底最可靠。
     *
     * ⚠ 正在按压序列里时不要覆盖（那几帧本身就是按压后的状态，会把自己刷成未锁）。
     */
    fun seed(st: CarConditionStatus, now: Long) {
        if (lastNotifyAt > 0L && now - lastNotifyAt < pairWindow() * 2) return
        val s = lockState(st)
        if (s == LOCK_UNKNOWN) return          // 这一帧没带锁位，别拿"未知"当结论
        stableLocked = s == LOCK_CLOSED
        hasStable = true
        putLatest(s)                           // ★ 3.23.29
    }

    /**
     * 收到**一条 Notify 来源**的 0x3D 后调用。
     * @param st  已解析好的车况（只用于业务层诊断日志，锁位判据请用 preLocked）
     * @param now 收到时刻（ms）
     */
    fun onNotify3d(st: CarConditionStatus, now: Long, rawVeh: Int = -1) {
        val window = pairWindow()
        val cur = lockState(st)
        /* ★ 3.23.29：带完整锁位的帧立刻更新"当前锁状态"（磁力手势定方向用）。
           ⚠ 不影响下面那套 preLocked 配对逻辑 —— 那是"按压前状态"，照旧滞后一拍。 */
        putLatest(cur)
        /* ★ 3.23.33：本机刚控过车 —— 这几帧是我们自己动作的回声，不是微动。 */
        if (now < selfCmdUntil) {
            hasPrev = false
            prevLocks = null; prevDoors = null; prevWinLoc = null
            prevVeh = -1
            seqDirty = false
            return
        }
        val prev = lastNotifyAt
        val gap = if (prev > 0L) now - prev else Long.MAX_VALUE

        // ★ 3.21.14（用户 2026-11-04「前两帧车辆数据一定是一样的，并且车窗车门都是关闭的，
        //   用这个来区分其他情况的 0x3D，可以做到不误判」）：
        //   **判"这一串帧有没有在变"，不只看锁位，连车门、车窗一起看。**
        //   真微动（13:32 实测）：7 帧里前两帧的 锁/门/窗 逐项完全相同（锁 0,0,0,0、
        //   门 1111、窗 255/255/255/255），车一动没动；锁车/解锁那批则从第一帧就开始变。
        val locksNow = intArrayOf(
            st.doorLockLeftFront.toInt() and 0xFF,
            st.doorLockLeftRear.toInt() and 0xFF,
            st.doorLockRightFront.toInt() and 0xFF,
            st.doorLockRightRear.toInt() and 0xFF,
        )
        val doorsNow = intArrayOf(
            st.doorLeftFront.toInt() and 0xFF,
            st.doorLeftRear.toInt() and 0xFF,
            st.doorRightFront.toInt() and 0xFF,
            st.doorRightRear.toInt() and 0xFF,
        )
        val winNow = intArrayOf(
            st.doorWindowLocationLeftFront.toInt() and 0xFF,
            st.doorWindowLocationLeftRear.toInt() and 0xFF,
            st.doorWindowLocationRightFront.toInt() and 0xFF,
            st.doorWindowLocationRightRear.toInt() and 0xFF,
        )
        val pl = prevLocks
        val pd = prevDoors
        val pw = prevWinLoc
        if (pl == null || pd == null || pw == null || gap > SEQ_GAP_MS) {
            seqDirty = false                      // 静置后的新一串
        } else if (changedStrict(pl, locksNow) ||
            changedWildUnknown(pd, doorsNow, UNKNOWN_DOOR) ||
            /* ★ 3.23.42：门从「未上报(0)」变成「已知(1/2)」= 车机在补帧，不是微动。 */
            unknownToKnown(pd, doorsNow, UNKNOWN_DOOR) ||
            changedWildUnknown(pw, winNow, UNKNOWN_WIN_LOC) ||
            (rawVeh >= 0 && prevVeh >= 0 && rawVeh != prevVeh)
        ) {
            /* ★ 3.23.40：车辆状态变了 ⇒ 这是上电/启动/锁车完成的状态刷新，不是微动。 */
            seqDirty = true                       // 车在这一串里真动了（两端都已知且不同）
        }
        prevLocks = locksNow
        prevDoors = doorsNow
        prevWinLoc = winNow
        prevVeh = rawVeh

        // ★ 3.21.09：上一帧与这一帧隔得远 ⇒ 上一帧没参与配对 ⇒ 追认它是稳定状态。
        //   顺序必须在取值之前：本次要用的 preLocked 是「上一帧之前」的那个状态。
        //   上一帧是"未知"（没带锁位 / 混合态）⇒ 不追认，沿用更早已知的那次。
        if (hasPrev && gap > window && prevLockState != LOCK_UNKNOWN) {
            stableLocked = prevLockState == LOCK_CLOSED
            hasStable = true
        }
        /* ★★★ 3.21.19（用户 2026-11-04 17:42 截图「前面这两帧必定是微动发出来的呀」）：
         *   **这一对两帧都没带锁位（0,0,0,0）⇒ 直接当微动，不再查历史。**
         *
         *   为什么这条判据成立（而不是"放宽"）：
         *     · 车自己锁/解锁时，帧里**一定夹带锁位**（1 或 2）—— 日志里那批
         *       14:20 `2,1,2,1 → 1,1,1,1`、14:21 `1,2,1,2 → 2,2,2,2`、15:28 `0,0,0,0 → 2,2,2,2`
         *       全都带着锁位；
         *     · 两帧**都是 0** 说明车只报了「有人碰了一下」这个事件，一点状态都没带 ——
         *       物理上排除了"车正在锁/解锁"的可能。
         *   ⇒ 这种情况根本不需要历史状态。3.21.10 那版冷启动没历史时会落到
         *     「按这一对的第一帧判」，而第一帧锁位恰好是 0 ⇒ 判不出 ⇒ 不解锁，
         *     17:42 那次就是这么被卡掉的（车在 +27ms 后的第三帧才补出 2,2,2,2）。
         *
         *   ⚠ 15:28:42 那组 `0,0,0,0 → 2,2,2,2` **不满足**本条件（第二帧带了 2），
         *     仍然走历史判据 —— 那正是"车在锁车"的可疑形态，保持保守。
         */
        val bothUnknownLocks = locksNow.all { it == 0 } && (pl == null || pl.all { it == 0 })
        val preLocked = if (bothUnknownLocks) {
            true
        } else if (hasStable) {
            stableLocked
        } else {
            // ★ 3.21.10（用户 2026-11-04 12:00 实测日志）：**历史状态还没建立时，退回「本对第一帧」。**
            //   现场：服务刚起来，12:00:02 是本会话第一帧，一对两帧锁位都是 2,2,2,2（车明明锁着），
            //   但 hasStable=false ⇒ 判成"未知" ⇒ 第一次按压必然失败；第一次之后车已被解开，
            //   后面几次自然也对不了。而冷启动后的第一次按压恰恰是最常见形态（下车锁门→回来拉把手）。
            //   ⇒ 未知时用「这一对的第一帧」判：A/B 都在按压后，但**如果连 A 都还是全 2**，
            //     说明车没被这一下解开 ⇒ 按压前就是锁着的。混合态（1,2,2,2）/ 全 1 仍然挡掉。
            hasPrev && prevLockState == LOCK_CLOSED
        }

        if (cur != LOCK_UNKNOWN) prevLockState = cur
        hasPrev = true
        lastNotifyAt = now

        if (prev <= 0L) return                 // 第一条：只记时间，不能自己跟自己成对
        if (gap > window) return               // 不成对：只是普通的状态上报

        if (now - lastFireAt < FIRE_COOLDOWN_MS) return   // 同一次按压的后继帧

        // ★ 3.21.13：这一串里锁位变过 ⇒ 车自己在锁/解锁，不是纯微动。
        //   典型：锁车完成时连推两条 2,2,2,2（两帧一致、历史状态又恰好是"已锁"），
        //   不挡就会把刚锁上的车解开。
        if (seqDirty) {
            lastFireAt = now                    // 同串后续帧不再重复写日志
            /* ★ 3.21.18：日志必须写清**到底哪一项**在变 —— 3.21.14 那版只打印锁位，
               于是出现「锁 0,0,0,0 → 0,0,0,0」却说在变的自相矛盾，看日志的人无法判断。 */
            val msg = "跳过：这一串帧里 锁/门/窗/车辆 在变" +
                "（锁 ${pl?.joinToString(",") ?: "--"} → ${locksNow.joinToString(",")}；" +
                "门 ${pd?.joinToString("") ?: "--"} → ${doorsNow.joinToString("")}；" +
                "车辆 0x${if (prevVeh < 0) "--" else "%02X".format(prevVeh)} → 0x${if (rawVeh < 0) "--" else "%02X".format(rawVeh)}）" +
                "→ 是车自己在锁/解锁、上电或补帧，不插手"
            AppLog.add("[微动] $msg")
            Micro3dMonitor.note(msg)
            return
        }

        // ★ 3.21.14：真微动时四门全关（现场 13:32 那批 门=1111）。有门开着说明人已经在
        //   拉门/开门 —— 车自己会解，App 再补一脚纯属多余，而且容易和 PEPS 抢。
        if (doorsNow.any { it != 1 }) {
            lastFireAt = now
            val msg = "跳过：有车门没关（门 ${doorsNow.joinToString("")}）→ 已经在拉门/开门，不需要补解锁"
            AppLog.add("[微动] $msg")
            Micro3dMonitor.note(msg)
            return
        }

        lastFireAt = now
        // ★ 3.21.12（用户「触动触发的日志改一下」）：改成人话为主、参数为辅。
        //   ★ 3.21.13：真微动的帧**不带锁位**（全是 0），这一句要说清楚，否则看日志的人会以为车没锁。
        val lockStr = locksNow.joinToString(",")
        val noLocks = locksNow.all { it == 0 }
        val basis = when {
            bothUnknownLocks -> "（这一对帧没带锁位，车只报了事件 → 按微动处理）"
            hasStable -> ""
            else -> "（刚启动、还没有历史，按这一对的第一帧判）"
        }
        val verdict = "按了一下把手：两帧间隔 ${gap}ms · 按之前" +
            (if (preLocked) "车是锁着的" else "车是开着的/判不出") + basis +
            " · " + (if (noLocks) "这一对帧没带锁位（车只报了事件）" else "现在的锁位 $lockStr")
        AppLog.add("[微动] $verdict")
        Micro3dMonitor.note(verdict)
        try {
            sink?.onMicroPressed(st, gap, preLocked)
        } catch (t: Throwable) {
            AppLog.add("[微动] 业务层处理异常：${t.javaClass.simpleName} ${t.message}")
        }
    }

    /**
     * 车**现在**锁没锁。null = 从没收到过带完整锁位的帧。
     *
     * ★ 3.23.29：优先用 [latestLocked]（最新一帧的完整锁位）。
     *   旧实现读 `hasStable/stableLocked` —— 那是"最后一对按压**之前**的状态"，
     *   要等第二帧追认才成立，单帧会话恒为 null（见 [latestLocked] 的日志证据）。
     */
    fun lockedNow(): Boolean? {
        val at = latestLockedAt
        if (latestLocked != null && at > 0L &&
            android.os.SystemClock.elapsedRealtime() - at <= LOCK_INFO_TTL_MS
        ) return latestLocked
        /* ★ 3.23.30：第二来源 = 云端车况（`CarStateGate` 里的 `locked`）。
           App 启动就会拉一次云端车况，`CarActionRunner` 动作后也会拉——所以即使一次
           0x3D 都没来过、也从没在本机控过车，这里通常也有值。
           10 分钟窗与 [latestLocked] 对齐（门锁不会自己变，太久以前的不算）。 */
        val cm = try {
            com.qinl.car.pub.CarStateGate.lockedFresh(LOCK_INFO_TTL_MS)
        } catch (_: Throwable) { null }
        if (cm != null) return cm
        /* ★★★ 3.23.34（用户 2026-11-13 22:02，diag-20261113-220330「磁力没反应」）：
           第三来源 —— 锁位**长记忆**（`CarStateGate.lockedMemo`，不吃 5 秒新鲜度闸门）。
           现场：云端 22:01:57 取到锁位（全 2 = 已锁），却因「快照落后 170s」被整份丢弃，
           `lockedFresh()` 于是恒 null；蓝牙侧车静止、0x3D 零帧，前两级全空
           ⇒ 每次碰磁铁都「跳过：车锁状态未知」。
           锁位是慢变量，半小时前的是"已锁"现在仍然算数；真证据一到就覆盖。 */
        val cm2 = try {
            com.qinl.car.pub.CarStateGate.lockedMemo()
        } catch (_: Throwable) { null }
        if (cm2 != null) return cm2
        return if (hasStable) stableLocked else null
    }

    /**
     * ★ 3.23.34：锁状态的**三级来源体检**，只给日志用。
     * 为什么需要：这次「磁力没反应」翻了三个诊断包才定位 —— 日志只有一句
     * 「车锁状态未知」，看不出是三路全空，还是某一路有值但被判超时。
     */
    fun lockSrcBrief(): String {
        val nowE = android.os.SystemClock.elapsedRealtime()
        val a = if (latestLocked != null && latestLockedAt > 0L &&
            nowE - latestLockedAt <= LOCK_INFO_TTL_MS
        ) "帧=${latestLocked}" else "帧=无"
        val b = try {
            com.qinl.car.pub.CarStateGate.lockedFresh(LOCK_INFO_TTL_MS)?.let { "云端=$it" } ?: "云端=无"
        } catch (_: Throwable) { "云端=异常" }
        val c = try {
            com.qinl.car.pub.CarStateGate.lockedMemo()?.let { "记忆=$it" } ?: "记忆=无"
        } catch (_: Throwable) { "记忆=异常" }
        val d = if (hasStable) "稳定=$stableLocked" else "稳定=无"
        return "$a｜$b｜$c｜$d"
    }

    /**
     * ★★★ 3.24.46：**新鲜版** [lockedNow] —— 只认「[withinMs] 内还能证明当前锁位」的两路：
     *   ① 0x3D 最新完整锁位（[latestLocked]）；
     *   ② 云端车况（[CarStateGate.lockedFresh]）。
     *
     * 明确**不吃** [CarStateGate.lockedMemo] 与 [stableLocked]：那两个是「上一次知道的状态」，
     * 可能停在「用钥匙锁车之前那次未锁」。拿它拦自动解锁，就会变成
     * 「钥匙锁好车、走开、回来解不开」——用户最不能接受的那一类。
     *
     * 用途：BleScanService 的「车没锁就不做自动解锁」（车内熄火误解锁那道闸）。
     * 车内熄火那一刻，0x3D / 云端都在几十秒内说过「未锁」，新鲜判据足够；
     * 而钥匙锁车之后再回来，那些「未锁」早已过期 ⇒ 不拦。
     *
     * @return null = 没有足够新鲜的证据（调用方应放行）
     */
    fun lockedFreshNow(withinMs: Long): Boolean? {
        val nowE = android.os.SystemClock.elapsedRealtime()
        val at = latestLockedAt
        if (latestLocked != null && at > 0L && nowE - at <= withinMs) return latestLocked
        return try {
            com.qinl.car.pub.CarStateGate.lockedFresh(withinMs)
        } catch (_: Throwable) { null }
    }

    /** 断链 / 服务重建时清掉上一条时间戳，避免跨会话把两条不相干的帧判成一对。 */
    fun reset() {
        lastNotifyAt = 0L
        hasPrev = false
        prevLockState = LOCK_UNKNOWN
        hasStable = false
        stableLocked = false
        prevLocks = null
        prevDoors = null
        prevWinLoc = null
        seqDirty = false
    }
}
