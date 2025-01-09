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
     * ★★★ 3.16.22（需求方 2026-10-16）：「**趋势解锁**」开关 —— 解锁方向改用
     * **趋势 + 曲率**判定（不看绝对信号强度），并隐藏示波器上的解锁阈值线。
     *
     *  需求方原话：「加个按钮。如果用户选了趋势解锁，就隐藏解锁阈值的设置线，然后用趋势加曲率来判定。
     *            他选了之后就给他放出一个可以自定义趋势跨度的输入框。」
     *  以及：「好多人是可以用的呀，只是有部分人出现了这个问题，**你不能一刀直接切**。」
     *  ⇒ **默认关**。只有「手机揣兜 / 被遮挡 → 贴到车边也不解锁（罚站）」的用户自己开。
     */
    const val NEAR_TREND = "ble_near_trend"

    /** ★ 3.16.22：趋势跨度（回看多久算「提升量」）的自定义值，毫秒。 */
    const val NEAR_TREND_WIN = "ble_near_trend_win"

    /**
     * ★★★ 3.16.28（需求方 2026-10-17）：「**蓝牙连接方式**」二选一 —— 用户自己选，不一刀切。
     *
     *  背景：3.15.92 起公版走「纯广播模式」（判定源 = 广播 RSSI，连接按需建）。
     *  但一加/ColorOS 这类机型会把应用层 BLE 扫描整段限流：
     *  日志实锤「开扫 16s 仍未收到任何蓝牙广播」⇒ 扫不到 → 连接起不来 / 20s 认证超时被踢。
     *  3.15.83 用的是另一套「常连模式」（常驻 autoConnect GATT + 连接态 RSSI），那套在受限机型上照常工作。
     *  ⇒ 两种并存，出按钮让用户切：
     *    0 = 广播模式（默认，省电；绝大多数机型正常）
     *    1 = 常连模式（兼容受限机型；略费电，但判定与连接都不依赖扫描）
     */
    const val BLE_MODE = "ble_conn_mode"

    /** 0 = 广播模式，1 = 常连模式。 */
    fun bleMode(ctx: Context): Int = prefs(ctx).getInt(BLE_MODE, 0).coerceIn(0, 1)

    fun setBleMode(ctx: Context, mode: Int) {
        prefs(ctx).edit().putInt(BLE_MODE, mode.coerceIn(0, 1)).apply()
    }

    /** 常连模式是否开启。 */
    fun alwaysConnected(ctx: Context): Boolean = bleMode(ctx) == 1

    /** ★ 3.16.22：趋势跨度默认值（毫秒）。见 [nearTrendWinMs]。
     *  ⚠ 2026-10-16 需求方定：**默认 10 秒**（3.16.22 初版曾为 40 秒）。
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
