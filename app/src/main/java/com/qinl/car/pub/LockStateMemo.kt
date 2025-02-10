package com.qinl.car.pub

import com.byd.ble.channel.CarConditionStatus

/**
 * 车锁状态记忆（**只记锁位**）。
 *
 * ★ 3.26.99：微动与磁力整体删除后，本对象只剩「车**现在**锁没锁」一个职责，
 * 名字也从 MicroSwitchGate 改成 LockStateMemo（行为一字未改）。
 *
 * 给两处用：
 *   · `BleScanService` 的「车内熄火误解锁」闸 —— 只认新鲜未锁证据（[lockedFreshNow]）；
 *   · `CarStateGate` 的锁位兜底。
 *
 * ## 三级来源（优先级从高到低）
 *   ① [latestLocked] —— 0x3D 帧 / 本机动作成功后写入，10 分钟有效；
 *   ② `CarStateGate.lockedFresh` —— 云端快照（含新鲜度闸门）；
 *   ③ `CarStateGate.lockedMemo` —— 锁位长记忆（不吃 5 秒新鲜度窗）。
 * 锁位是慢变量，半小时前说"已锁"现在仍然算数；真证据一到就覆盖。
 */
object LockStateMemo {

    /** 四门锁位三态。 */
    private const val LOCK_UNKNOWN = 0
    private const val LOCK_OPEN = 1
    private const val LOCK_CLOSED = 2

    /**
     * 「车**现在**锁着吗」的最新一帧完整锁位。
     *
     * ★ 3.23.29（diag-20261113-211936 实证）：不能靠"等两帧追认"——
     *   这台车机是纯被动推、静置时根本不推，单帧会话下"追认"永远不成立，
     *   锁位会恒为 null。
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
     * ★★★ 3.23.30：**本机动作成功后直接写锁位** —— 比任何传感器都准，且零成本。
     *
     * 覆盖范围 = 蓝牙锁车/解锁、云端锁车/解锁、小爱、桌面卡、手动画中控。
     * 现场依据：这台车机静置时不推 0x3D，只靠帧会长时间判不出锁位。
     */
    fun noteSelfAction(locked: Boolean, why: String = "") {
        latestLocked = locked
        latestLockedAt = android.os.SystemClock.elapsedRealtime()
        AppLog.add("车锁状态 ▶ 本机动作写入「${if (locked) "已上锁" else "已解锁"}」" +
            (if (why.isBlank()) "" else "（$why）"))
    }

    /**
     * 「车**现在**是未锁的吗」—— **只认新鲜证据**。
     *
     * 与直接读 [latestLocked] 的区别：三级来源里有两级是「上一次知道的状态」，
     * 可能停在「用钥匙锁车之前那次未锁」，陈旧值拿来拦解锁就是「锁好车回来解不开」。
     * 所以这里给一个明确的时间窗，超窗就当不知道（null）。
     *
     * @return true = 已锁 / false = 未锁 / null = 判不出
     */
    fun lockedFreshNow(withinMs: Long): Boolean? {
        val nowE = android.os.SystemClock.elapsedRealtime()
        val at = latestLockedAt
        if (latestLocked != null && at > 0L && nowE - at <= withinMs) return latestLocked
        return try {
            CarStateGate.lockedFresh(withinMs)
        } catch (_: Throwable) { null }
    }

    /** 断链 / 服务重建时清掉锁位记忆（新会话从零开始，靠 [noteCondition]/[noteSelfAction] 重建）。 */
    fun reset() {
        latestLocked = null
        latestLockedAt = 0L
    }
}
