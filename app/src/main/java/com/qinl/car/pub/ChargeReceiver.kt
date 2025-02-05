package com.qinl.car.pub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ★★★ 3.21.15（用户 2026-11-04「加入手机充电关闭采集开关，默认关，
 * 和定时 WiFi 功能一样 —— 不充电就开始采集」）：
 * **插拔充电器的即时开关**。
 *
 * ## 为什么单独一个静态接收器
 *   「充电时停采」这条与 WiFi / 定时不同：它没有"到点"可言，靠的就是插拔这个动作。
 *   而停采期间 `BleScanService` 已经被 stop 掉了 —— 服务里的动态接收器一个都不在了。
 *   ⇒ 必须静态注册，进程起来跑一个 onReceive 就够（与 [BgRecheckReceiver] 同款轻量路径：
 *     只拉进程、不起服务、不连 MQTT）。
 *
 * ## 为什么这两个广播能静态注册
 *   `ACTION_POWER_CONNECTED` / `ACTION_POWER_DISCONNECTED` 在 Android 8+ 的**隐式广播豁免名单**里，
 *   静态注册照常能收到。国产 ROM 仍有概率吞（尤其省电模式下），所以停采期间还排了
 *   15 分钟的兜底复核闹钟（见 [AutoPause.scheduleChargeRecheck]）。
 *
 * ⚠ 只做一件事：调 [AutoPause.sync] 按当前条件把服务停掉或拉回来。它本身幂等。
 */
class ChargeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_POWER_CONNECTED &&
            action != Intent.ACTION_POWER_DISCONNECTED
        ) {
            return
        }
        val app = (context ?: return).applicationContext
        val why = if (action == Intent.ACTION_POWER_CONNECTED) "插上充电" else "拔掉充电"
        // ★ 3.21.23：**先把"刚插上"这件事落成事实**，再让判定去读。
        //   系统电源状态在广播到达时往往还没翻转（现场实测延迟 >60 秒），
        //   只靠 BatteryManager.isCharging 会让这次广播白跑。
        try {
            com.qinl.car.pub.wui.BleRuntime.notePowerEvent(action == Intent.ACTION_POWER_CONNECTED)
        } catch (_: Throwable) {}
        // ★ 3.21.21：**留一行到达证据**。现场（diag-20261104-203510）拔线后日志里一条记录都没有，
        //   无法判断是"广播被 ROM 吞了"还是"判定没解除"。有这行下次一眼就能分清。
        try { AppLog.add("充电广播：$why → 重判停采条件") } catch (_: Throwable) {}
        try {
            AutoPause.sync(app, why)
        } catch (_: Throwable) {
        }
    }
}
