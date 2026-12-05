package com.qinl.car.pub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * ★★★ 2026-12-02 v1089：位移触发 / 1h 兜底的**独立心跳**（grill 分支1定案）。
 *
 * ══ 为什么独立、不复用心跳 ══
 *   位移判定 [GeoFence.displacementPullReason] 原先写好却**全项目零调用**（死代码）——
 *   设计文档标的"BgRecheckReceiver 待接线"一直没落地。而 BgRecheckReceiver 只在
 *   **停采期**由 WiFi/充电闹钟拉起，且间隔退避 5→10→20min：
 *     · 正常采集期（人还在车边）根本不跑；
 *     · 1h 兜底挂上去会漂到 1h~1h20min。
 *   用户定案：加一颗**独立 5min 广播心跳**，与停采退避彻底解耦，采集期/停采期都覆盖。
 *
 * ══ 每次 tick 做什么 ══
 *   只调 [GeoFence.displacementPullReason] —— 读几个 prefs + getLastKnownLocation 缓存
 *   + 一次球面距离计算，**零主动定位、零网络**；返回非空才 [LocationScheduler.pull]
 *   （拉取内部自带 WiFi/采到车门禁 + fail-open，在 LocationScheduler 里判）。
 *
 * ══ 自维持 ══
 *   onReceive 末尾再排下一颗（链式），进程被普通杀掉也能续上；
 *   QinlApp.onCreate / BootReceiver 各武装一次（幂等，同 requestCode 覆盖）。
 *   ⚠ Doze 深度休眠时 setExactAndAllowWhileIdle 会被系统批处理延迟（Android 对
 *     allow-idle 闹钟有最小间隔限制），实际 tick 可能 >5min —— 省电优先，可接受。
 */
class LocationPullReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != ACTION_TICK) return
        val app = (context ?: return).applicationContext
        try {
            val reason = GeoFence.displacementPullReason(app)
            if (reason.isNotEmpty()) {
                AppLog.add("[位置] 5min心跳命中：$reason → 触发拉取")
                LocationScheduler.pull(reason)
            }
        } catch (t: Throwable) {
            AppLog.add("[位置] 5min心跳异常：" + (t.message ?: t.javaClass.simpleName))
        } finally {
            // ★★★ 2026-12-05：心跳读手机缓存位置，仅当位置实质移动（≥15m）才推界面重算
            //   「与车的距离」卡片 —— 人没动/定位缓存没刷新时文案本就不会变，不推，省一次
            //   跨桥 + 无意义重绘。命中时前端 carDistance 复用同一份缓存位置，口径一致、
            //   零额外拉取。界面不在前台时 push 静默落空，无副作用。
            try {
                if (GeoFence.phoneMovedForCard(app) &&
                    com.qinl.car.pub.wui.WebBridge.pushDistTick()) {
                    AppLog.add("[位置] 5min心跳 → 人已移动，推界面重算「与车的距离」")
                }
            } catch (_: Throwable) {}
            // 链式自维持：无论本次判定结果如何，都排下一颗（幂等覆盖）。
            schedule(app)
        }
    }

    companion object {
        const val ACTION_TICK = "com.qinl.car.pub.LOCATION_PULL_TICK"
        private const val REQ = 4530          // 4520/4521/4522 已被 WiFi/充电/看门狗占用
        const val PERIOD_MS = 5 * 60_000L

        /** 武装 / 重排心跳。同 requestCode + FLAG_UPDATE_CURRENT ⇒ 幂等覆盖，不会累积。 */
        fun schedule(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = pi(ctx)
                val at = System.currentTimeMillis() + PERIOD_MS
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                    } else {
                        am.set(AlarmManager.RTC_WAKEUP, at, pi)
                    }
                } catch (e: SecurityException) {
                    // 极端 ROM 连 allowWhileIdle 都拒 → 退回普通闹钟（Doze 下会被延迟，仍可用）
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                }
            } catch (_: Throwable) {
            }
        }

        fun cancel(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                am.cancel(pi(ctx))
            } catch (_: Throwable) {
            }
        }

        private fun pi(ctx: Context): PendingIntent {
            val i = Intent(ctx, LocationPullReceiver::class.java).setAction(ACTION_TICK)
            return PendingIntent.getBroadcast(
                ctx, REQ, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
