package com.qinl.car.pub

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * ★★★ 3.14.47：「唤醒请求 + 回执」协议 —— 借鉴迪控（`com.ble.control`）的保活设计。
 *
 * ── 为什么要有这一层（用户：「另一个窗口那套的保护协议做得非常好」）──
 *
 * 我们原来的跨进程拉起是**盲发**：
 *   `:guard` 进程发现主服务没了 → 直接 `startService/startForegroundService`
 *   → 成没成？不知道。Android 12+ 还会直接抛 `ForegroundServiceStartNotAllowedException`，
 *   异常被吃掉，只在日志留一行 —— 于是「拉起来了没有」根本不可观测。
 *
 * 迪控的做法（已从它内嵌的 `keepalive_daemon` 源码逐行确认）是把它做成一个**协议**：
 *   · 显式广播把"唤醒请求"投递给对方的一个**静态注册** Receiver
 *     （静态注册 = 对方进程死了也能被系统拉起来投递，这是关键）；
 *   · 用 `sendOrderedBroadcast(..., resultReceiver, ...)` ——
 *     **有序广播**，接收方 `setResultCode/setResultData`，发送方拿到**回执**；
 *   · 带一个 `token` 防伪造（别的 App 猜不到，不能恶意唤醒）；
 *   · 接收方回执语义明确：已受理 / 本来就在跑 / 令牌不符 / 开关已关。
 *
 * ⇒ 本文件就是这套协议：**发请求 → 拿回执 → 知道到底发生了什么**。
 *   （迪控还多一个"独立守护 APK"，那是第 3 步的事，本次只做协议与重试。）
 *
 * ⚠ 与迪控的一处关键差别：**我们不用无障碍**。
 *   它靠 `getInstalledAccessibilityServiceList()` 找自己的无障碍服务来判定
 *   "保活目标"（没有就"无事可做"）。用户已明确否决无障碍路线（耗电、常驻、不静默），
 *   所以这里的目标判定一律走 `BleScanService.isRunning` 与显式拉起，不碰无障碍。
 */
object WakeProtocol {

    /** 唤醒请求的 action（显式广播：由本对象发送，由 [WakeRequestReceiver] 接收） */
    const val ACTION_WAKEUP = "com.qinl.car.pub.action.KEEPALIVE_WAKEUP"

    /** 防伪令牌的 extra key */
    const val EXTRA_TOKEN = "token"

    // ── 回执语义（接收方 setResultData 的取值）──

    /** 已受理：服务当时不在跑，已安排拉起 */
    const val RESULT_OK = "ok"

    /** 蓝牙服务本来就在跑，无需拉起 */
    const val RESULT_RUNNING = "running"

    /** 令牌不匹配 → 已忽略（防止外部 App 伪造唤醒） */
    const val RESULT_TOKEN = "token"

    /** 用户主动关掉了守护 → 已忽略（不能违背用户意愿把它拉回来） */
    const val RESULT_DISABLED = "disabled"

    /** 发送方的兜底初值：没收到任何回执 */
    const val RESULT_NO_ACK = "no_ack"

    private const val TAG = "QinlWake"
    private const val PREFS = "qinl_wake"
    private const val KEY_TOKEN = "wake_token"

    /**
     * 协议令牌 —— 首次调用时随机生成并落盘，之后双方共用。
     * 不是安全强度的凭据，只是**让别的 App 猜不到**，避免被随意唤醒。
     */
    fun token(ctx: Context): String {
        return try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var t = sp.getString(KEY_TOKEN, "") ?: ""
            if (t.isEmpty()) {
                t = java.util.UUID.randomUUID().toString().replace("-", "")
                sp.edit().putString(KEY_TOKEN, t).apply()
            }
            t
        } catch (t: Throwable) {
            ""
        }
    }

    /**
     * 发送唤醒请求。
     *
     * ★ 用**有序广播**（不是普通广播）—— 这是能拿到回执的唯一方式。
     * ★ `setPackage(自己的包名)` 让广播只在本 App 内投递（也避开 Android 8+ 隐式广播限制）。
     * ★ 用静态注册的 [WakeRequestReceiver] 接收：**对方进程即便已经死了，
     *   系统也会为了投递这条广播把它拉起来**，这正是我们需要的"叫醒"能力。
     *
     * @param reason   谁发起的（进日志，便于回看是哪条链路起效）
     * @param onResult 回执回调 (resultCode, resultData)；data 取值见本类 RESULT_* 常量
     * @return 广播是否成功发出（不代表对方已受理，受理与否看回执）
     */
    fun sendWakeup(
        ctx: Context,
        reason: String,
        onResult: ((Int, String) -> Unit)? = null
    ): Boolean {
        return try {
            val i = Intent(ACTION_WAKEUP).setPackage(ctx.packageName)
            i.putExtra(EXTRA_TOKEN, token(ctx))

            val cb = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, r: Intent?) {
                    val code = resultCode
                    val data = resultData ?: RESULT_NO_ACK
                    Log.d(TAG, "唤醒回执 code=$code data=$data reason=$reason")
                    AppLog.add("[唤醒] $reason → ${describe(data)}")
                    onResult?.invoke(code, data)
                }
            }
            // 有序广播：结果接收器在 handleSendFinished 时收到对方 setResult* 的值
            ctx.sendOrderedBroadcast(
                i,
                null,       // 不需要权限
                cb,
                Handler(Looper.getMainLooper()),
                Activity.RESULT_CANCELED,   // 初值：没回执就算取消
                RESULT_NO_ACK,
                null
            )
            Log.d(TAG, "唤醒广播已发送 reason=$reason")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "发送唤醒广播失败", t)
            AppLog.add("[唤醒] 发送失败：" + (t.message ?: t.javaClass.simpleName))
            false
        }
    }

    /** 回执语义翻成人话（日志 / 界面用） */
    fun describe(data: String): String = when (data) {
        RESULT_OK -> "已受理 → 安排拉起蓝牙服务"
        RESULT_RUNNING -> "蓝牙服务本来就在跑（健康）"
        RESULT_TOKEN -> "令牌不匹配，已忽略"
        RESULT_DISABLED -> "守护已关闭，已忽略"
        else -> "未收到回执（可能被系统限制投递）"
    }
}
