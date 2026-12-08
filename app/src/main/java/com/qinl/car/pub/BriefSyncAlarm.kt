package com.qinl.car.pub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ★★★ 3.26.141+（2026-12-08 用户）——**桌面卡片取数的独立定时闹钟**（对齐官方 WIDGET_ALARM_NOTIFY）。
 *
 * ══ 为什么单独起一条闹钟，不挂 BleScanService 心跳 ══
 *   诊断包 2121 实证：21:20:48 服务起来后，21:21~22:11 整整 50 分钟，
 *   日志里只有「位置 5min 心跳」「运动唤醒·停扫」，服务心跳（ACTION_HEARTBEAT）
 *   一次都没到，导致挂在心跳上的 BriefAutoSync.onHeartbeatTick 从未被调用 ——
 *   诊断快照显示「从未自动刷新过」。休眠态 + MIUI 保活下，服务心跳不可靠。
 *
 *   官方 App 有一条独立的 `WIDGET_ALARM_NOTIFY` 精确闹钟专门刷 widget，
 *   不依赖主服务心跳。本文件就是对齐这条：**AlarmManager 精确定时 → 直接触发 BriefAutoSync**，
 *   与 BleScanService 心跳完全解耦，谁活着都能刷。
 *
 * ══ 省电（务必保持）══
 *   · setExactAndAllowWhileIdle：Doze 下也能到点，系统批处理合并，不持 CPU 锁；
 *   · 15 分钟一次（与 BriefAutoSync.MIN_GAP_MS 同频），远低于云端限频；
 *   · 触发后仍走 BriefAutoSync 全部前置闸（缓存新鲜<5min 跳过 / 没卡片跳过 / 无凭据跳过），
 *     真正打云的频次比闹钟次数还低；
 *   · 闹钟广播内不起前台服务、不联网 —— 只调一个协程入口，毫秒级返回。
 */
class BriefSyncAlarm : BroadcastReceiver() {

    companion object {
        private const val ACTION_TICK = "com.qinl.car.pub.BRIEF_SYNC_ALARM"
        private const val REQ_CODE = 2107
        private const val GAP_MS = 15 * 60 * 1000L

        /** 由 QinlApp.onCreate 调一次：注册后立刻排下一拍。重复调用幂等（PendingIntent 同码覆盖）。 */
        fun schedule(ctx: Context) {
            try {
                val pi = pendingIntent(ctx)
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val triggerAt = System.currentTimeMillis() + GAP_MS
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } catch (_: Throwable) {}
        }

        private fun pendingIntent(ctx: Context): PendingIntent =
            PendingIntent.getBroadcast(
                ctx.applicationContext, REQ_CODE,
                Intent(ctx.applicationContext, BriefSyncAlarm::class.java).setAction(ACTION_TICK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TICK) return
        // ⚠ 广播里抛异常会被系统记账，整段包住；只调协程入口，不联网不起服务。
        try {
            com.qinl.car.pub.BriefAutoSync.onAlarm(context.applicationContext)
        } catch (_: Throwable) {}
        // 续排下一拍（保证闹钟链不因一次投递失败而断）。
        schedule(context)
    }
}
