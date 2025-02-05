package com.qinl.car.pub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/**
 * ★★★ 3.21.37（用户 2026-11-06）：「每天早上 6 点、晚上 7 点，定时检查一次服务器更新。」
 *
 * 到点做三件事：
 *   ① 拉更新清单（有新版本就弹通知，走 [UpdateChecker] 现成的通道）；
 *   ② 拉更新日志 changelog.json；
 *   ③ 拉常见问题 qa.json。
 *
 * ══════════════ 为什么用 setExactAndAllowWhileIdle 而不是 setRepeating ══════════════
 *   setRepeating 在 Doze 里会被打成「大约每天一次、时间随机漂」，
 *   用户要的是「早上 6 点 / 晚上 7 点」，不是「差不多那会儿」。
 *   ⇒ 两个固定时刻各排一颗**一次性精确闹钟**，触发后自己排明天的同一时刻。
 *
 * ══════════════ 精确闹钟权限（Android 12+）══════════════
 *   清单里已声明 SCHEDULE_EXACT_ALARM。Android 13 起这个权限默认是**关**的，
 *   用户可以在「设置 → 应用 → 特殊应用权限 → 闹钟和提醒」里关掉。
 *   关掉时 setExact 会抛 SecurityException —— 这里**降级成 setAndAllowWhileIdle**
 *   （时间会晚几分钟到半小时，但功能还在），绝不因为权限没给就整个不排。
 *
 * ══════════════ 为什么 receiver 里再起线程 ══════════════
 *   onReceive 只给 10 秒左右（前台广播），而且 UpdateChecker 里已经自带线程池。
 *   这里只负责「叫一声」，真正的网络活交给它自己的 exec，不占广播时间片。
 */
class DailyCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val which = intent.getStringExtra(EXTRA_WHICH) ?: "?"
        try {
            AppLog.add("定时检查（$which）：开始")
        } catch (_: Throwable) {}

        try {
            // ① 更新清单：force = 绕过 24 小时节流（这本来就是一天两次的定时检查）
            UpdateChecker.check(app, false, force = true) { res ->
                try {
                    if (res.optBoolean("has")) {
                        AppLog.add("定时检查（$which）：发现新版本 " + res.optString("versionName"))
                    } else {
                        AppLog.add("定时检查（$which）：已是最新")
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}

        // ②③ 更新日志 + 常见问题
        try { DocsStore.refreshAll(app, "定时 $which") } catch (_: Throwable) {}

        // 触发完立刻排下一个 —— 不依赖下一次 App 启动
        try { schedule(app) } catch (_: Throwable) {}
    }

    companion object {
        private const val ACTION = "com.qinl.car.pub.DAILY_CHECK"
        private const val EXTRA_WHICH = "which"

        /** 两个固定时刻（小时，24 小时制）。 */
        private val HOURS = intArrayOf(6, 19)
        private val REQS = intArrayOf(6106, 6119)

        /**
         * 排下一次 —— 幂等，随便调多少次都只会覆盖成同一个时刻。
         * 调用点：QinlApp.onCreate（打开 App 兜一次）+ BootReceiver（重启后闹钟全丢）。
         */
        fun schedule(ctx: Context) {
            val app = ctx.applicationContext
            val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            for (i in HOURS.indices) {
                val at = nextAt(HOURS[i])
                val pi = pi(app, i)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                        // 精确闹钟权限被用户关掉：退化成"大致这个时间"，功能不丢
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                    } else {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                    }
                } catch (_: Throwable) {
                    try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) } catch (_: Throwable) {}
                }
            }
        }

        fun cancel(ctx: Context) {
            val app = ctx.applicationContext
            val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            for (i in HOURS.indices) {
                try { am.cancel(pi(app, i)) } catch (_: Throwable) {}
            }
        }

        /** 下一次 HH:00 的时间戳（今天还没到就是今天，过了就是明天）。 */
        private fun nextAt(hour: Int): Long {
            val c = Calendar.getInstance()
            c.set(Calendar.HOUR_OF_DAY, hour)
            c.set(Calendar.MINUTE, 0)
            c.set(Calendar.SECOND, 0)
            c.set(Calendar.MILLISECOND, 0)
            if (c.timeInMillis <= System.currentTimeMillis() + 30_000L) {
                c.add(Calendar.DAY_OF_YEAR, 1)
            }
            return c.timeInMillis
        }

        private fun pi(ctx: Context, idx: Int): PendingIntent {
            val i = Intent(ctx, DailyCheckReceiver::class.java).apply {
                action = ACTION
                putExtra(EXTRA_WHICH, String.format("%02d:00", HOURS[idx]))
            }
            return PendingIntent.getBroadcast(
                ctx, REQS[idx], i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
