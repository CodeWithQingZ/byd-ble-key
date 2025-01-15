package com.qinl.car.pub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ★★★ 3.20.68（用户 2026-10-30）：「APP 最耗电的是 CPU 唤醒。能不能在限制的情况下
 * 把 CPU 也降低？」
 *
 * ══ 旧做法为什么费电 ══
 *   WiFi 停扫期间每 5 分钟一颗 `getForegroundService(BleScanService, AUTO_RECHECK)`：
 *   到点系统把**整个前台服务**拉起来一次 —— `onCreate` 要恢复接近状态、建通知渠道、
 *   起扫描看门狗、连巴法云 MQTT、初始化凭据、读一次服务创建计数…… `onStartCommand`
 *   里再发现"还在停扫" → `stopSelf()`。为了做一个"还该不该停"的布尔判断，
 *   先把整个 App 启动一遍。停扫本来是为了省电，结果复核自己成了耗电源头。
 *
 * ══ 现在 ══
 *   闹钟改成 `getBroadcast` 指向本接收器：进程会被拉起，但**只跑这一个 onReceive**
 *   —— 不建前台服务、不进通知栏、不连 MQTT、不起任何循环。读完 WiFi 判定完就走人。
 *   间隔还会按"连续几次结论都是仍该停"往后放（5→10→20 分钟，见
 *   [AutoPause.recheckIntervalMs]）；信号贴到门槛边上时不退避。
 *
 * ══ 边界 ══
 *   · 只有**确实该恢复**（判定为不停）时才调 [AutoPause.sync]，由它把服务拉回来；
 *   · 仍该停 ⇒ 只重排下一颗闹钟，**绝不 startService**；
 *   · `goAsync()` 只包住"读 WiFi + 判定"这几毫秒，不在这里做任何 IO 大活。
 */
class BgRecheckReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RECHECK = "com.qinl.car.pub.BG_RECHECK"
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != ACTION_RECHECK) return
        val app = (context ?: return).applicationContext
        val pending = goAsync()
        try {
            // 轻量重判：只读当前 WiFi 链路 + 场景配置（prefs），毫秒级。
            val wifiStop = try {
                com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(app)
            } catch (_: Throwable) {
                false
            }
            val schedStop = try {
                com.qinl.car.pub.wui.BleRuntime.schedPauseActive(app)
            } catch (_: Throwable) {
                false
            }
            // ★ 3.21.15：第三条停采条件 —— 充电中（开关开着才生效）
            val chargeStop = try {
                com.qinl.car.pub.wui.BleRuntime.chargePauseActive(app)
            } catch (_: Throwable) {
                false
            }
            // 用户总开关关着的话，服务本来就该停 —— 这种情况下"复核"没有意义。
            val userOff = try {
                com.qinl.car.pub.wui.BleRuntime.userPauseOn(app)
            } catch (_: Throwable) {
                false
            }

            if (userOff || wifiStop || schedStop || chargeStop) {
                // 仍该停：只排下一颗，不进服务
                AutoPause.bumpRecheckStreak(app)
                AutoPause.scheduleWifiRecheck(app)
                AutoPause.scheduleChargeRecheck(app)
                // ★ 3.20.82：若「定时段还没结束」就触发了这颗复核（相邻 / 重叠时段，
                //   上一时段到点时下一时段已经生效），重新排一颗定时恢复闹钟；
                //   否则下一时段结束不会有任何东西来拉起后台，等于白停半天。
                if (schedStop) try {
                    AutoPause.scheduleResume(app, "定时段未结束·复核兜底")
                } catch (_: Throwable) {}
                // ★ 3.20.68：进程刚被这颗广播拉起来 —— 顺手把显著运动监听重新武装
                //   （`TriggerEventListener` 的注册跟着进程走，进程死过就没了）。
                try { MotionWake.arm(app) } catch (_: Throwable) {}
                val n = AutoPause.recheckIntervalMs(app) / 60_000
                AppLog.add(
                    "停扫复核：仍该停（" +
                        (if (userOff) "后台采集总开关关"
                         else if (chargeStop && !wifiStop && !schedStop) "手机正在充电"
                         else com.qinl.car.pub.wui.BleRuntime.wifiVerdict) +
                        "）→ ${n} 分钟后再看，期间不启服务"
                )
            } else {
                // 该恢复了：清退避计数，交给 sync 把服务拉回来（它会走 stop→start 的既有路径）
                AutoPause.resetRecheckStreak(app)
                AppLog.add("停扫复核：条件已解除（${com.qinl.car.pub.wui.BleRuntime.wifiVerdict}）→ 恢复后台采集")
                AutoPause.sync(app, "WiFi复核")
            }
        } catch (t: Throwable) {
            AppLog.add("停扫复核异常：" + (t.message ?: t.javaClass.simpleName))
        } finally {
            try { pending.finish() } catch (_: Throwable) {}
        }
    }
}
