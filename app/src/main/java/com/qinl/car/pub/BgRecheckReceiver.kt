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
            // ★★★ 3.21.35：第四条 —— 临时下车 + 媒体蓝牙还连着。
            //   ⚠ 这里走的是缓存判据（mediaLinkedCached），不查 binder。
            //     10 分钟一次的保底复核靠它才能便宜地重判。
            val tempStop = try {
                AutoPause.tempParkMediaActive(app)
            } catch (_: Throwable) {
                false
            }

            // ★★★ 3.21.32：**当场算出"到底是哪一条在让它停"，日志与恢复原因共用这一个字符串。**
            //
            //   以前这条日志写的是 `BleRuntime.wifiVerdict` —— 那是 WiFi 的判定文案，
            //   充电场景也照抄。于是充电停采在日志里长得和 WiFi 停扫一模一样，
            //   排查时会以为「是 WiFi 复查把它拉起来的」，其实是充电那条。这一句就是那个坑。
            val reason = when {
                userOff -> "后台采集总开关关"
                chargeStop && !wifiStop && !schedStop && !tempStop -> "手机正在充电"
                tempStop && !chargeStop && !wifiStop && !schedStop ->
                    "临时下车·媒体蓝牙连着"
                wifiStop && !chargeStop && !schedStop ->
                    "WiFi「${com.qinl.car.pub.wui.BleRuntime.wifiVerdict}」"
                else -> buildString {
                    if (wifiStop) append("WiFi「${com.qinl.car.pub.wui.BleRuntime.wifiVerdict}」")
                    if (chargeStop) { if (isNotEmpty()) append(" + "); append("手机正在充电") }
                    if (schedStop) { if (isNotEmpty()) append(" + "); append("处于停扫时段") }
                    if (tempStop) { if (isNotEmpty()) append(" + "); append("临时下车·媒体蓝牙连着") }
                }.ifEmpty { "停采条件" }
            }

            if (userOff || wifiStop || schedStop || chargeStop || tempStop) {
                // 仍该停：只排下一颗，不进服务
                AutoPause.bumpRecheckStreak(app)
                // ★★★ 3.21.32：**只排真正成立的那一颗；不成立的当场撤掉。**
                //
                // 两个 PendingIntent 的 requestCode 不同（4521 WiFi / 4522 充电），但指向
                // **同一个 receiver、同一个 action** ⇒ 互不覆盖、也互不撤销。以前的写法是
                // 无条件两颗都排一次，于是：
                //   · 用户关掉「充电时停止采集」后，队列里那颗 4522 不会消失，到点照样把进程
                //     拉起来重判一次（开关关了还会被唤醒，日志里看着像"自己又醒了"）；
                //   · WiFi 与充电同时成立时，两颗闹钟各拉一次进程 —— 同一件事唤醒两次。
                if (wifiStop && !userOff) AutoPause.scheduleWifiRecheck(app) else AutoPause.cancelWifiRecheck(app)
                if (chargeStop) AutoPause.scheduleChargeRecheck(app) else AutoPause.cancelChargeRecheck(app)
                if (tempStop) AutoPause.scheduleTempParkRecheck(app) else AutoPause.cancelTempParkRecheck(app)
                // ★ 3.20.82：若「定时段还没结束」就触发了这颗复核（相邻 / 重叠时段，
                //   上一时段到点时下一时段已经生效），重新排一颗定时恢复闹钟；
                //   否则下一时段结束不会有任何东西来拉起后台，等于白停半天。
                if (schedStop) try {
                    AutoPause.scheduleResume(app, "定时段未结束·复核兜底")
                } catch (_: Throwable) {}
                // ★ 3.20.68：进程刚被这颗广播拉起来 —— 顺手把显著运动监听重新武装
                //   （`TriggerEventListener` 的注册跟着进程走，进程死过就没了）。
                try { MotionWake.arm(app) } catch (_: Throwable) {}
                AutoPause.setPauseReason(app, reason)
                val n = AutoPause.recheckIntervalMs(
                    app, chargeStop = chargeStop, wifiStop = wifiStop, schedStop = schedStop
                ) / 60_000
                AppLog.add("停扫复核：仍该停（$reason）→ ${n} 分钟后再看，期间不启服务")
            } else {
                // 该恢复了：清退避计数，交给 sync 把服务拉回来（它会走 stop→start 的既有路径）
                AutoPause.resetRecheckStreak(app)
                // ★★★ 3.21.32：**恢复这一刻自己把两颗闹钟撤干净，不指望 sync 代劳。**
                //   sync 开头的 `if (want == had) return` 会让"状态早就对了、只是闹钟还挂着"
                //   这种情况直接返回 —— 那两颗残留闹钟不被撤，下次到点又会把进程拉起来一次。
                //   现场表现就是"已经恢复采集了，过一会儿又自己重启一下"。
                AutoPause.cancelWifiRecheck(app)
                AutoPause.cancelChargeRecheck(app)
                AutoPause.cancelTempParkRecheck(app)
                val last = AutoPause.pauseReason(app)
                AppLog.add(
                    "停扫复核：条件已解除（上次是${if (last.isEmpty()) "未知" else "「$last」"}）→ 恢复后台采集"
                )
                AutoPause.sync(app, "复核解除:" + if (last.isEmpty()) "停采条件" else last)
            }
        } catch (t: Throwable) {
            AppLog.add("停扫复核异常：" + (t.message ?: t.javaClass.simpleName))
        } finally {
            try { pending.finish() } catch (_: Throwable) {}
        }
    }
}
