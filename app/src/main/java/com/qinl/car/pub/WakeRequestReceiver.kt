package com.qinl.car.pub

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * ★★★ 3.14.47：唤醒请求的**接收端**（协议的另一半，配 [WakeProtocol]）。
 *
 * ── 为什么必须是**静态注册**（写在 AndroidManifest 里）──
 *
 * 这是整条链路的关键：静态注册的 receiver 由**系统**保管，
 * 即使本 App 的进程早已被杀掉，系统也会为了投递这条广播**把进程拉起来**
 * 再执行 [onReceive] —— 这正好就是我们要的"叫醒"能力。
 *
 * 如果改成动态注册（代码里 registerReceiver），进程死了注册就没了，
 * 广播会被直接丢弃，也就永远叫不醒。
 *
 * ── 为什么这里不能直接 startForegroundService ──
 *
 * Android 12+ 禁止在广播接收器里启动前台服务（`ForegroundServiceStartNotAllowedException`）。
 * 正确姿势是**排一个指向 Service 的 PendingIntent**
 * （`PendingIntent.getForegroundService`）—— 由系统在闹钟到点时替我们启动，
 * 这条路径在系统的豁免清单里。见 [ServiceWatchdogReceiver.schedule]。
 *
 * ⇒ 所以本接收器的职责是：**校验 → 判定 → 安排 → 回执**，四步，绝不自己起服务。
 */
class WakeRequestReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // 后台广播里抛异常会被系统记账（累计会限制该 App 的广播投递），整段包住
        try {
            if (intent.action != WakeProtocol.ACTION_WAKEUP) return

            // ── ① 防伪令牌：别的 App 猜不到，就不能随意把我们唤醒 ──
            val got = intent.getStringExtra(WakeProtocol.EXTRA_TOKEN).orEmpty()
            val want = WakeProtocol.token(context)
            if (want.isEmpty() || got != want) {
                setResultCode(Activity.RESULT_CANCELED)
                setResultData(WakeProtocol.RESULT_TOKEN)
                AppLog.add("[唤醒] 收到唤醒请求但令牌不匹配 → 忽略")
                return
            }

            // ── ② 服务到底在不在跑（回执要用，决定之后的动作）──
            val running = try {
                BleScanService.isRunning
            } catch (_: Throwable) {
                false
            }

            // ── ③ 安排拉起（幂等；服务已在跑时也排一次，让它走一遍 onStartCommand 自检）──
            try {
                ServiceWatchdogReceiver.schedule(context, 800L)
                // 不在跑 ⇒ 再加一组阶梯重试（15s/60s/180s），防止一次不成就算了
                if (!running) ServiceWatchdogReceiver.scheduleLadder(context)
            } catch (_: Throwable) {
            }

            // ── ④ 回执：发送方据此判断到底是"本来就健康"还是"需要拉起"──
            setResultCode(Activity.RESULT_OK)
            setResultData(if (running) WakeProtocol.RESULT_RUNNING else WakeProtocol.RESULT_OK)
            AppLog.add(
                "[唤醒] 已受理（蓝牙服务" + (if (running) "本来在跑" else "不在跑，已安排拉起") + "）"
            )
        } catch (t: Throwable) {
            Log.w("QinlWake", "WakeRequestReceiver.onReceive 失败", t)
        }
    }
}
