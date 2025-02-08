package com.qinl.car.pub

import com.byd.ble.channel.CarConditionStatus

/**
 * 车锁状态记忆（**只记锁位，不判微动**）。
 *
 * ## 3.24.91 起只做这一件事
 * 用户 2026-11-22：「微动 0x3d 删 没用了」。
 * 0x3D 成对帧那套微动判定整条删除 —— 车没点亮遥控时按微动只推两条 0x3D，
 * 但那条路已经被「遥控通道微动」（[MicroRemoteGate]，0x23 + status=19）完全覆盖：
 * 点了通道走 0x23，没点通道时人拉门把手车自己会解，App 再补一脚本来就是多事。
 *
 * 现在只剩「车**现在**锁没锁」这一个职责，给三处用：
 *   · [MicroRemoteGate.gatePass] —— 首次点亮遥控通道前确认车已上锁；
 *   · `BleScanService.magPulseTrigger` —— 磁力手势按锁位定方向（锁着=解锁，开着=上锁）；
 *   · `BleScanService` 的「车内熄火误解锁」闸 —— 只认新鲜未锁证据。
 *
 * ## 三级来源（优先级从高到低）
 *   ① [latestLocked] —— 0x3D 帧 / 云端车况 / 本机动作成功后写入，10 分钟有效；
 *   ② `CarStateGate.lockedFresh` —— 云端快照（含新鲜度闸门）；
 *   ③ `CarStateGate.lockedMemo` —— 锁位长记忆（不吃 5 秒新鲜度窗）。
 * 锁位是慢变量，半小时前说"已锁"现在仍然算数；真证据一到就覆盖。
 */
object MicroSwitchGate {

    /** 四门锁位三态。 */
    private const val LOCK_UNKNOWN = 0
    private const val LOCK_OPEN = 1
    private const val LOCK_CLOSED = 2

    /**
     * 「车**现在**锁着吗」的最新一帧完整锁位。
     *
     * ★ 3.23.29（diag-20261113-211936 实证）：不能靠"等两帧追认"——
     *   这台车机是纯被动推、静置时根本不推，单帧会话下"追认"永远不成立，
     *   `lockedNow()` 会恒为 null，磁力手势 100% 被跳过。
     */
    @Volatile private var latestLocked: Boolean? = null

    /** [latestLocked] 的采集时刻（elapsedRealtime）。 */
    @Volatile private var latestLockedAt = 0L

    /** 锁状态有效期：门锁不会自己变，但太久以前的不能代表"现在"。 */
    private const val LOCK_INFO_TTL_MS = 10 * 60_000L

    private fun putLatest(s: Int) {
        if (s == LOCK_UNKNOWN) return
        latestLocked = s == LOCK_CLOSED
        latestLockedAt = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * 四门锁位三态：全 2 = 已锁 / 全 1 = 未锁 / 其它 = 未知。
     *
     * 必须区分「未锁」和「未知」：`0,0,0,0` 是**这一帧没带锁位**，不是"车没锁"。
     * 把 0 当成未锁，一发这种帧就把"已上锁"的记忆冲掉。
     * 混合态（如 1,2,2,2，按压过程中的中间帧）同样不算稳定状态。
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

    /**
     * 收到一条 0x3D（Notify 或查询应答都行）—— **只更新锁位记忆**。
     *
     * @param rawVeh 车辆状态字节（0x20=熄火 / 0x22=上电），本类不用，留着是为了
     *               调用方不必改签名；真正的熄火判定在 [CarStateGate.engineOffMemo]。
     */
    fun noteCondition(st: CarConditionStatus, now: Long, rawVeh: Int = -1) {
        putLatest(lockState(st))
    }

    /**
     * 用权威来源校准锁位（云端车况 / 查询应答）。
     * 与 [noteCondition] 等价，留独立名字是因为调用方语义不同（一个是"收到帧"，一个是"主动拉"）。
     */
    fun seed(st: CarConditionStatus, now: Long) {
        putLatest(lockState(st))
    }

    /**
     * ★★★ 3.23.30：**本机动作成功后直接写锁位** —— 比任何传感器都准，且零成本。
     *
     * 覆盖范围 = 蓝牙锁车/解锁、云端锁车/解锁、小爱、桌面卡、手动画中控、磁力手势自身。
     * 现场依据：这台车机静置时不推 0x3D，只靠帧会长时间判不出锁位。
     */
    fun noteSelfAction(locked: Boolean, why: String = "") {
        latestLocked = locked
        latestLockedAt = android.os.SystemClock.elapsedRealtime()
        AppLog.add("车锁状态 ▶ 本机动作写入「${if (locked) "已上锁" else "已解锁"}」" +
            (if (why.isBlank()) "" else "（$why）"))
    }

    /**
     * 车**现在**锁没锁。null = 三路来源都没有足够新鲜的证据。
     */
    fun lockedNow(): Boolean? {
        val nowE = android.os.SystemClock.elapsedRealtime()
        val at = latestLockedAt
        if (latestLocked != null && at > 0L && nowE - at <= LOCK_INFO_TTL_MS) return latestLocked
        /* 第二来源 = 云端车况（含新鲜度闸门）。App 启动就会拉一次，动作后也会拉。 */
        val cm = try {
            CarStateGate.lockedFresh(LOCK_INFO_TTL_MS)
        } catch (_: Throwable) { null }
        if (cm != null) return cm
        /* 第三来源 = 锁位长记忆（不吃 5 秒新鲜度闸门）。
           现场：云端 22:01:57 取到锁位却因「快照落后 170s」被整份丢弃，
           蓝牙侧车静止、0x3D 零帧，前两级全空 ⇒ 每次碰磁铁都「跳过：车锁状态未知」。 */
        return try {
            CarStateGate.lockedMemo()
        } catch (_: Throwable) { null }
    }

    /**
     * ★ 3.23.34：锁状态的三级来源体检，只给日志用 ——
     * 翻三个诊断包才定位的坑，日志要能一眼看出「三路全空」还是「某一路有值但被判超时」。
     */
    fun lockSrcBrief(): String {
        val nowE = android.os.SystemClock.elapsedRealtime()
        val a = if (latestLocked != null && latestLockedAt > 0L &&
            nowE - latestLockedAt <= LOCK_INFO_TTL_MS
        ) "帧=${latestLocked}" else "帧=无"
        val b = try {
            CarStateGate.lockedFresh(LOCK_INFO_TTL_MS)?.let { "云端=$it" } ?: "云端=无"
        } catch (_: Throwable) { "云端=异常" }
        val c = try {
            CarStateGate.lockedMemo()?.let { "记忆=$it" } ?: "记忆=无"
        } catch (_: Throwable) { "记忆=异常" }
        return "$a｜$b｜$c"
    }

    /**
     * ★★★ 3.24.46：**新鲜版** [lockedNow] —— 只认「[withinMs] 内还能证明当前锁位」的两路：
     *   ① 0x3D / 云端最新完整锁位（[latestLocked]）；
     *   ② `CarStateGate.lockedFresh`。
     *
     * 明确**不吃** `lockedMemo` —— 那是「上一次知道的状态」，可能停在「用钥匙锁车之前那次未锁」。
     * 拿它拦自动解锁，就会变成「钥匙锁好车、走开、回来解不开」——用户最不能接受的那一类。
     *
     * @return null = 没有足够新鲜的证据（调用方应放行）
     */
    fun lockedFreshNow(withinMs: Long): Boolean? {
        val nowE = android.os.SystemClock.elapsedRealtime()
        val at = latestLockedAt
        if (latestLocked != null && at > 0L && nowE - at <= withinMs) return latestLocked
        return try {
            CarStateGate.lockedFresh(withinMs)
        } catch (_: Throwable) { null }
    }

    /** 断链 / 服务重建时清掉锁位记忆（新会话从零开始，靠 [seed]/[noteSelfAction] 重建）。 */
    fun reset() {
        latestLocked = null
        latestLockedAt = 0L
    }
}
