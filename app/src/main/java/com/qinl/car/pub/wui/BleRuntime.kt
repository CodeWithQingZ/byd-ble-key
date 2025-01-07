package com.qinl.car.pub.wui

import android.content.Context

/**
 * 界面/蓝牙 运行期开关（非敏感，用普通 SharedPreferences 存）。
 *
 * 为什么不用 CredentialManager：这些是「显示偏好」不是凭据，走 Keystore 加密是浪费；
 * 而且 BleScanService（前台服务）读它们要尽量便宜。
 */
object BleRuntime {
    const val PREFS = "qinl_runtime"

    /** 走近是否自动解锁 */
    const val AUTO_NEAR = "ble_auto_near"

    /** 离开是否自动锁车 */
    const val AUTO_FAR = "ble_auto_far"

    /**
     * ★★★ 3.15.73（用户 2026-10-11：「非运动状态下禁止锁车」）：
     *   开启后，**离开自动锁车**执行前必须过一次运动闸门 —— 最近 1 秒内有运动才锁，
     *   没有运动（如手机被落在车里、人已走）就挡掉，不锁车。默认**关**（保持原行为）。
     *   只作用于「自动锁车」；手动点锁车不拦（人要主动锁车时手机常在支架上静止，
     *   计步器/显著运动都不会触发，拦了会导致「点锁车没反应」）。
     */
    const val LOCK_NEED_MOTION = "ble_lock_need_motion"

    /** 当前钥匙来源（「内置」/「服务器」），仅用于界面显示 —— 不存密钥本身 */
    const val KEY_SRC = "ble_key_src"

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoNear(ctx: Context): Boolean = prefs(ctx).getBoolean(AUTO_NEAR, true)
    fun autoFar(ctx: Context): Boolean = prefs(ctx).getBoolean(AUTO_FAR, true)

    /** 自动化总状态：两个开关都开才算开。 */
    fun autoAll(ctx: Context): Boolean = autoNear(ctx) && autoFar(ctx)

    /** 一键开关「走近解锁 + 离开锁车」。@return 切换后的状态 */
    fun setAutoAll(ctx: Context, on: Boolean): Boolean {
        prefs(ctx).edit()
            .putBoolean(AUTO_NEAR, on)
            .putBoolean(AUTO_FAR, on)
            .apply()
        return on
    }

    /** ★ 3.15.73：离开自动锁车是否要求「1 秒内有运动」（默认关）。 */
    fun lockNeedMotion(ctx: Context): Boolean = prefs(ctx).getBoolean(LOCK_NEED_MOTION, false)
}
