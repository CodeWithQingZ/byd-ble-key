package com.qinl.car.pub

/**
 * 磁力手势（走近解锁 / 离车上锁）的状态读写。
 *
 * ★ 3.26.117 合并：严格照 117 原版 com.qinl.car.pub.MagGesture 复刻。
 * 117 里它纯靠 CredentialManager(prefs) 读写，无 native/JNI 依赖；
 * release 在 3.26.99 把磁力四格整段删了，这里恢复以支持卡片 mag_* 按钮。
 *
 * 只暴露卡片需要的四个开关状态（trigger/suppress × lock/unlock），
 * 阈值三项（Ut/Rssi/UT delta）按 117 的默认值与取值域一并保留。
 */
object MagGesture {
    private val cm = CredentialManager

    /** 上锁磁力触发开关，默认关(0)。 */
    fun magTriggerLock(): Boolean = try {
        cm.getInt("car_bt_mag_trig_lock", 0) == 1
    } catch (_: Throwable) { false }

    fun setMagTriggerLock(on: Boolean) {
        try { cm.putInt("car_bt_mag_trig_lock", if (on) 1 else 0) } catch (_: Throwable) {}
    }

    /** 解锁磁力触发开关，默认关(0)。 */
    fun magTriggerUnlock(): Boolean = try {
        cm.getInt("car_bt_mag_trig_unlock", 0) == 1
    } catch (_: Throwable) { false }

    fun setMagTriggerUnlock(on: Boolean) {
        try { cm.putInt("car_bt_mag_trig_unlock", if (on) 1 else 0) } catch (_: Throwable) {}
    }

    /** 上锁抑制（磁力不自动上锁），默认开(1)。 */
    fun magSuppressLock(): Boolean = try {
        cm.getInt("car_bt_sup_mag_lock", 1) == 1
    } catch (_: Throwable) { true }

    fun setMagSuppressLock(on: Boolean) {
        try { cm.putInt("car_bt_sup_mag_lock", if (on) 1 else 0) } catch (_: Throwable) {}
    }

    /** 解锁抑制（磁力不自动解锁），默认开(1)。 */
    fun magSuppressUnlock(): Boolean = try {
        cm.getInt("car_bt_sup_mag_unlock", 1) == 1
    } catch (_: Throwable) { true }

    fun setMagSuppressUnlock(on: Boolean) {
        try { cm.putInt("car_bt_sup_mag_unlock", if (on) 1 else 0) } catch (_: Throwable) {}
    }

    /** 解锁磁力阈值（秒），默认 30f，取值域 [10,500)，越界回落默认。 */
    fun magUnlockUt(): Float = try {
        val v = cm.getInt("car_bt_sup_mag_unlock_ut", 0)
        if (v in 10..<501) v.toFloat() else 30f
    } catch (_: Throwable) { 30f }

    /** 上锁磁力阈值（秒），默认 30f，取值域 [10,500)，越界回落默认。 */
    fun magLockUt(): Float = try {
        val v = cm.getInt("car_bt_sup_mag_lock_ut", 0)
        if (v in 10..<501) v.toFloat() else 30f
    } catch (_: Throwable) { 30f }

    /** 触发 RSSI 门限，默认 -75，取值域 [-100,-40]。 */
    fun magTrigRssi(): Int = try {
        cm.getInt("car_bt_mag_trig_rssi", -75).coerceIn(-100, -40)
    } catch (_: Throwable) { -75 }

    /** 触发 UT 增量，默认 200，取值域 [100,3000]。 */
    fun magTrigUt(): Int = try {
        cm.getInt("car_bt_mag_trig_ut_delta", 200).coerceIn(100, 3000)
    } catch (_: Throwable) { 200 }
}
