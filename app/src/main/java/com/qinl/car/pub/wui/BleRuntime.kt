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

    /** ★ 3.15.114「临时下车」：勾选时**暂停**走近自动解锁 / 离开自动锁车
     *  （不熄火、不动用户的 autoNear/autoFar 原设置；取消勾选即恢复原行为）。 */
    const val TEMP_PARK = "ble_temp_park"

    /**
     * ★★★ 3.16.22（用户 2026-10-16）：「**趋势解锁**」开关 —— 解锁方向改用
     * **趋势 + 曲率**判定（不看绝对信号强度），并隐藏示波器上的解锁阈值线。
     *
     *  用户原话：「加个按钮。如果用户选了趋势解锁，就隐藏解锁阈值的设置线，然后用趋势加曲率来判定。
     *            他选了之后就给他放出一个可以自定义趋势跨度的输入框。」
     *  以及：「好多人是可以用的呀，只是有部分人出现了这个问题，**你不能一刀直接切**。」
     *  ⇒ **默认关**。只有「手机揣兜 / 被遮挡 → 贴到车边也不解锁（罚站）」的用户自己开。
     */
    const val NEAR_TREND = "ble_near_trend"

    /** ★ 3.16.22：趋势跨度（回看多久算「提升量」）的自定义值，毫秒。 */
    const val NEAR_TREND_WIN = "ble_near_trend_win"

    // ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：
    //   原 `BLE_MODE` 键 + `bleMode()` / `setBleMode()` / `alwaysConnected()` **全部删除**。
    //   它们是 3.16.28「广播模式 / 常连模式」二选一的产物；3.16.70 起两函数就已恒返回
    //   「纯直连」，3.16.72 起连调用点都清了（BleScanService 改成按"有没有绑定车机"判断），
    //   再留一个恒 true 的函数只会让人误以为还有第二条路。
    //   ⚠ 老用户 prefs 里残留的 `ble_conn_mode` 键不再被任何人读取（无害，也不清）。

    /** ★ 3.16.22：趋势跨度默认值（毫秒）。见 [nearTrendWinMs]。
     *  ⚠ 2026-10-16 用户定：**默认 10 秒**（3.16.22 初版曾为 40 秒）。
     *     窗越短 ⇒ 基准越接近当前值 ⇒ 提升量越难达标 ⇒ 判据更**严**、更不容易误解锁；
     *     窗越长 ⇒ 基准更容易取到远处低值 ⇒ 更容易触发。默认取 10s = 偏保守。 */
    const val NEAR_TREND_WIN_DEF_MS = 10000L

    /** ★ 3.16.22：趋势跨度的合法区间（毫秒）—— 5 秒 ~ 5 分钟。 */
    const val NEAR_TREND_WIN_MIN_MS = 5000L
    const val NEAR_TREND_WIN_MAX_MS = 300000L

    /** 当前钥匙来源（「内置」/「服务器」），仅用于界面显示 —— 不存密钥本身 */
    const val KEY_SRC = "ble_key_src"

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoNear(ctx: Context): Boolean = prefs(ctx).getBoolean(AUTO_NEAR, true)
    fun autoFar(ctx: Context): Boolean = prefs(ctx).getBoolean(AUTO_FAR, true)

    /** ★ 3.16.90 二修：走近解锁 / 离开锁车**单独**开关（媒体卡下拉「走近解锁开关/离开锁车开关」用） */
    fun setAutoNear(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(AUTO_NEAR, on).apply()
    }

    fun setAutoFar(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(AUTO_FAR, on).apply()
    }

    /** 「临时下车」是否勾选（默认不勾 = 自动控制照常）。 */
    fun tempPark(ctx: Context): Boolean = prefs(ctx).getBoolean(TEMP_PARK, false)

    fun setTempPark(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(TEMP_PARK, on).apply()
    }

    /** ★ 3.16.22「趋势解锁」是否开启（**默认关** —— 不动存量用户的既有行为）。 */
    fun nearTrend(ctx: Context): Boolean = prefs(ctx).getBoolean(NEAR_TREND, false)

    fun setNearTrend(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(NEAR_TREND, on).apply()
    }

    /** ★ 3.16.22：趋势跨度（毫秒），默认 [NEAR_TREND_WIN_DEF_MS]，读写都夹在合法区间内。 */
    fun nearTrendWinMs(ctx: Context): Long =
        prefs(ctx).getLong(NEAR_TREND_WIN, NEAR_TREND_WIN_DEF_MS)
            .coerceIn(NEAR_TREND_WIN_MIN_MS, NEAR_TREND_WIN_MAX_MS)

    fun setNearTrendWinMs(ctx: Context, ms: Long) {
        prefs(ctx).edit()
            .putLong(NEAR_TREND_WIN, ms.coerceIn(NEAR_TREND_WIN_MIN_MS, NEAR_TREND_WIN_MAX_MS))
            .apply()
    }

    /** 自动化总状态：两个开关都开、且未勾「临时下车」才算开。 */
    fun autoAll(ctx: Context): Boolean = autoNear(ctx) && autoFar(ctx) && !tempPark(ctx)

    /** 一键开关「走近解锁 + 离开锁车」。@return 切换后的状态 */
    fun setAutoAll(ctx: Context, on: Boolean): Boolean {
        prefs(ctx).edit()
            .putBoolean(AUTO_NEAR, on)
            .putBoolean(AUTO_FAR, on)
            .apply()
        return on
    }
}
