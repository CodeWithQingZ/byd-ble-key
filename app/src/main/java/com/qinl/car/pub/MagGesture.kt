package com.qinl.car.pub

/**
 * 磁力手势（3.26.70 从 MediaBtProbe 拆出，媒体蓝牙链路删除后唯一保留的配置项）。
 *
 * 这里的键全部沿用 [CredentialManager] 的 `CAR_BT_MAG_*` / `CAR_BT_SUP_MAG_*`：
 * 用户升级后原有的磁力开关与阈值原样生效，不需要重新设置。
 *
 * 语义分两类，互不相干：
 *   · `magSuppress*` = **抑制**：磁力判在车内时，拦自动解锁 / 自动锁车；
 *   · `magTrigger*`  = **触发**：磁力翻转本身作为解锁 / 锁车的发起判据。
 */
object MagGesture {

    /** 「磁力解锁」抑制是否开启（默认开）。 */
    fun magSuppressUnlock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK, 1) == 1
    } catch (_: Throwable) { true }

    /** 「磁力上锁」抑制是否开启（默认开）。 */
    fun magSuppressLock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_LOCK, 1) == 1
    } catch (_: Throwable) { true }

    fun setMagSuppressUnlock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力解锁 → " + (if (on) "开启（磁力判在车内时不自动解锁）" else "关闭"))
    }

    fun setMagSuppressLock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_LOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力上锁 → " + (if (on) "开启（磁力判在车内时不自动锁车）" else "关闭"))
    }

    /** 磁力抑制阈值（μT，默认 30）。 */
    fun magUnlockUt(): Float = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK_UT, 0)
            .takeIf { it in 10..500 }?.toFloat() ?: 30f
    } catch (_: Throwable) { 30f }

    fun magLockUt(): Float = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_LOCK_UT, 0)
            .takeIf { it in 10..500 }?.toFloat() ?: 30f
    } catch (_: Throwable) { 30f }

    fun setMagUnlockUt(v: Int) {
        val n = v.coerceIn(10, 500)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK_UT, n) } catch (_: Throwable) {}
    }

    fun setMagLockUt(v: Int) {
        val n = v.coerceIn(10, 500)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_LOCK_UT, n) } catch (_: Throwable) {}
    }

    /** 「磁力解锁」触发：磁力 out→in 翻转时执行一次自动解锁（默认关）。 */
    fun magTriggerUnlock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_UNLOCK, 0) == 1
    } catch (_: Throwable) { false }

    /** 「磁力上锁」触发：磁力 in→out 翻转时执行一次自动锁车（默认关）。 */
    fun magTriggerLock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_LOCK, 0) == 1
    } catch (_: Throwable) { false }

    fun setMagTriggerUnlock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_UNLOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力解锁 → " + (if (on) "开启（磁力判进车内时执行一次自动解锁，仅蓝牙）" else "关闭"))
    }

    fun setMagTriggerLock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_LOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力上锁 → " + (if (on) "开启（磁力判离车内时执行一次自动锁车，仅蓝牙）" else "关闭"))
    }

    /** 触发阈值：200ms 内跳变幅度 ≥ 本值（μT）。默认 200，范围 100~3000。 */
    fun magTrigUt(): Int = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_UT_DELTA, 200).coerceIn(100, 3000)
    } catch (_: Throwable) { 200 }

    fun setMagTrigUt(v: Int) {
        val n = v.coerceIn(100, 3000)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_UT_DELTA, n) } catch (_: Throwable) {}
        AppLog.add("磁力触发阈值（200ms 内跳变）→ $n μT")
    }

    /** 磁力手势的蓝牙信号门槛（dBm）。默认 -75，范围 -100 ~ -40。 */
    fun magTrigRssi(): Int = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_RSSI, -75).coerceIn(-100, -40)
    } catch (_: Throwable) { -75 }

    fun setMagTrigRssi(v: Int): Int {
        val n = v.coerceIn(-100, -40)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_RSSI, n) } catch (_: Throwable) {}
        AppLog.add("磁力手势信号门槛 → 强于 $n dBm 才执行")
        return n
    }
}
