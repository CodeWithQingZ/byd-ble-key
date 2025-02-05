package com.qinl.car.pub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * ★★★ 3.14.149：**从 git 历史原样恢复**（自用版 4909eba「3.14.125 方案二瘦身」把它连同
 *   调用点一起删了，注释里说"改由托管扫描兜底"，但那段托管扫描代码在工程里**从未落地**）。
 *
 * 心跳看门狗 —— 负责「服务被系统杀掉之后，把它拉回来」。
 *
 * ★ 为什么需要它（用户 2026-09-18 反馈：「App 划到后台就解锁不了」）：
 *   Android 上没有任何办法保证一个后台服务永远活着 —— 内存紧张、省电模式、
 *   国产 ROM 的后台清理都会把它杀掉。能做的只有「定期自检 + 死了就复活」。
 *   本接收器就是那个定时闹钟的落点：到点后尝试把服务拉起来。
 *
 * ★ 为什么不必担心重复启动：服务已经在跑时 startForegroundService 是幂等的，
 *   系统只会再走一次 onStartCommand，不会起第二个实例。所以这里无脑拉起即可。
 *
 * ★ 为什么不能只靠 START_STICKY：START_STICKY 只在「系统因内存回收进程」时有效，
 *   而且系统可以拖很久才重启；厂商的后台清理更是完全不理它。定时闹钟可靠得多。
 *
 * ── 3.14.149 实测证据（用户车机 02:00:00:00:00:20，3.14.148，划掉后台后）──
 *   · 20:11:04 → 20:11:56 静默 52 秒（连每秒一条的「靠近诊断」都停）；
 *   · 20:12:11 → 20:13:15 静默 64 秒（进程活着但服务没起）；
 *   · 全程 0 条 `[CDM探针]`、0 条「App 已从后台划掉」⇒ onTaskRemoved 与 CDM（已于 3.16.71 移除）都没被调用。
 *   ⇒ 唯一可靠的复活通道就是这里排的「指向 Service 的 PendingIntent 闹钟」。
 */
class ServiceWatchdogReceiver : BroadcastReceiver() {

    companion object {
        const val TAG = "QinlWatchdog"
        const val ACTION_HEARTBEAT = "com.qinl.car.pub.HEARTBEAT"
        private const val REQUEST_CODE = 1001

        /** ★ 3.23.84：精确闹钟未授权的完整堆栈只打一次，避免 logcat 被刷屏。 */
        @Volatile private var exactWarned = false

        /**
         * ★★★ 3.16.79：远期兜底心跳的 requestCode。
         *   必须与 [REQUEST_CODE] 不同 —— `PendingIntent` 的相等性包含 requestCode，
         *   用同一个码会互相覆盖，兜底就变成"把主心跳往后推"，反而更糟。
         */
        private const val BACKUP_REQUEST_CODE = 1002

        /**
         * ★★★ 3.20.76（用户 2026-11-01「划掉后台有时候拉不起来保活」）：**划掉后台即时复活**。
         *   与 [REQUEST_CODE]/[BACKUP_REQUEST_CODE] 不同的 requestCode，三条独立 PendingIntent 互不覆盖。
         *   用 `setAlarmClock` —— 它是 Android 上**唯一不被 Doze / 电池优化 / 后台限制**影响的闹钟类型，
         *   划掉后台的瞬间立刻排一个 ~1.5s 后的 FGS 闹钟，系统到点必定把前台服务拉回。
         *   兜底仍走 [schedule]（setExactAndAllowWhileIdle）+ [scheduleLadder]（15/60/180s 三级），
         *   本方法只是把"划完那一下的断档"从几秒压到 1~2 秒，且更抗 ROM 后台清理。
         *   ⚠ setAlarmClock 会在状态栏显示一次闹钟图标（仅 1.5s，基本无感）；若系统版本过低则回退精确闹钟。
         */
        private const val RESPAWN_REQUEST_CODE = 1003

        /**
         * ★★★ 3.14.47：阶梯重试（15s / 60s / 180s）。
         * 闹钟**直接指向 BleScanService**（不经过本接收器），action 只用于日志辨识。
         */
        const val ACTION_LADDER = "com.qinl.car.pub.RETRY_START"
        private val LADDER_DELAYS_MS = longArrayOf(15_000L, 60_000L, 180_000L)
        private const val LADDER_REQUEST_CODE = 3000

        /**
         * 排一个 delayMs 毫秒后的心跳闹钟。
         *
         * ⚠ 优先用 setExactAndAllowWhileIdle（Doze 下也能准时唤醒），但它需要
         *   SCHEDULE_EXACT_ALARM 授权（Android 12+ 要用户在系统设置里允许「闹钟和提醒」），
         *   没授权会抛 SecurityException → 回退 setAndAllowWhileIdle。
         *   后者不需要任何授权、Doze 下同样能唤醒，只是时间会有几分钟偏差 ——
         *   对「看门狗」这个用途完全够用，我们本来就不要求毫秒级准时。
         */
        fun schedule(ctx: Context, delayMs: Long) {
            // ★★★ 3.21.22：**只看用户总开关**，不再用 bgPaused。
            //   bgPaused 包含 WiFi / 定时 / 充电三种「自动停采」——那三种现在是
            //   「服务常驻 + 采集休眠」，服务仍可能被系统杀掉，杀掉后正需要这条闹钟把它请回来
            //   （请回来后再进休眠）。跟着 bgPaused 一起掐掉，等于自动停采期间丢了保活链。
            //   只有用户亲手关掉总开关（明确要求彻底安静）才一条都不排。
            if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx)) return
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = pendingIntent(ctx, REQUEST_CODE, ACTION_HEARTBEAT) ?: return
                val triggerAt = System.currentTimeMillis() + delayMs
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    } catch (e: SecurityException) {
                        /* ★ 3.23.84：只在**第一次**打完整堆栈。
                           原来每次 schedule（半小时一次 + 各种重排）都 Log.i 一整段
                           SecurityException 栈，logcat 里 QinlWatchdog 刷屏，
                           真正有用的心跳行反而被埋掉。后续只留一行摘要。 */
                        if (!exactWarned) {
                            exactWarned = true
                            Log.w(TAG, "精确闹钟未授权，回退到非精确唤醒（本机只需看到这一次）", e)
                        } else {
                            Log.w(TAG, "精确闹钟仍未授权，继续用非精确唤醒")
                        }
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } catch (t: Throwable) {
                // 闹钟排不上绝不能连累调用方（服务 / 接收器），只留痕
                AppLog.add("心跳闹钟没能排上，后台自愈能力已下降：" + FriendlyError.fromException(t))
                Log.w(TAG, "schedule 失败", t)
            }
        }

        /**
         * ★★★ 3.14.47：**三级阶梯重试** —— 借鉴迪控 `StartReceiver.scheduleRetries()`
         * （15s / 60s / 180s，`setAndAllowWhileIdle`）。
         *
         * 为什么需要：单次拉起可能失败（后台限制、ROM 管控、Ble 栈还没就绪），
         * 原来失败就没有下文了；阶梯给三次越来越宽松的机会，把"一次不成就算了"
         * 变成"一段时间内一定会再试"。
         *
         * 三个闹钟都**直接指向 BleScanService**（`PendingIntent.getForegroundService`，
         * 系统豁免路径），到点由系统替我们启动前台服务 ——
         * 服务本身是幂等的（已在跑只会多走一次 onStartCommand 自检），多起几次无害。
         */
        fun scheduleLadder(ctx: Context) {
            // ★ 3.21.22：同 [schedule] —— 只认用户总开关（自动停采期间仍要保住服务）
            if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx)) return
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val now = System.currentTimeMillis()
                var ok = 0
                for ((i, d) in LADDER_DELAYS_MS.withIndex()) {
                    val pi = pendingIntent(ctx, LADDER_REQUEST_CODE + i, ACTION_LADDER) ?: continue
                    try {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + d, pi)
                        ok++
                    } catch (_: Throwable) {
                    }
                }
                AppLog.add("阶梯重试：已排 $ok/3 级（15s / 60s / 180s）拉起蓝牙服务")
            } catch (t: Throwable) {
                Log.w(TAG, "scheduleLadder 失败", t)
            }
        }

        /**
         * ★★★ 3.20.76：划掉后台的**即时复活**通道（见 [RESPAWN_REQUEST_CODE] 说明）。
         *   优先 setAlarmClock（最抗清理），低版本回退 setExactAndAllowWhileIdle。
         */
        fun scheduleRespawnNow(ctx: Context, delayMs: Long = 1500L) {
            if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx)) return
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = pendingIntent(ctx, RESPAWN_REQUEST_CODE, ACTION_HEARTBEAT) ?: return
                val triggerAt = System.currentTimeMillis() + delayMs
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, pi), pi)
                } else {
                    try {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    } catch (_: SecurityException) {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "scheduleRespawnNow 失败", t)
            }
        }

        /** 取消已排的阶梯重试（服务确认已在跑、或用户主动关闭时调用） */
        fun cancelLadder(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                for (i in LADDER_DELAYS_MS.indices) {
                    val pi = pendingIntent(ctx, LADDER_REQUEST_CODE + i, ACTION_LADDER) ?: continue
                    am.cancel(pi)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "cancelLadder 失败", t)
            }
        }

        /**
         * ★★★ 3.14.38 决定性修复（用户：「划掉后台或者熄屏后，蓝牙照样不会扫描」）。
         *
         * **根因**：本项目 targetSdk = 34。Android 12（API 31）起，系统**禁止**
         * 从广播接收器里启动前台服务，会抛
         *   `ForegroundServiceStartNotAllowedException`。
         *
         * 原来这条链路是：
         *   AlarmManager.setExactAndAllowWhileIdle( getBroadcast(ServiceWatchdogReceiver) )
         *     → onReceive → ContextCompat.startForegroundService(BleScanService)
         * 中间隔了一层广播 —— **这条路径在 Android 12+ 上是必然失败的**，
         * 异常被 `catch (t: Throwable)` 吞掉，只在日志里留一行。
         * 也就是说：「划掉后台自动复活」这个能力，在 Android 12+ 机型上**从来没有生效过**。
         *
         * **系统豁免清单里唯一可用的写法**：让 `AlarmManager` 直接持有
         * **指向 Service 的 PendingIntent**（`PendingIntent.getForegroundService`）——
         * 由系统在闹钟到点时替我们启动前台服务，不走「App 从后台启动 FGS」这条路。
         *
         * 这正是林枢 `BleKeeperService.onTaskRemoved()` 的写法（getForegroundService +
         * setAndAllowWhileIdle），它能在划掉后台后 5 秒把服务拉回来 —— 我们之前差的就是这一步。
         */
        private fun pendingIntent(ctx: Context, requestCode: Int, action: String): PendingIntent? {
            return try {
                val i = Intent(ctx, BleScanService::class.java).setAction(action)
                var flags = PendingIntent.FLAG_UPDATE_CURRENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    flags = flags or PendingIntent.FLAG_IMMUTABLE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(ctx, requestCode, i, flags)
                } else {
                    PendingIntent.getService(ctx, requestCode, i, flags)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "构造 PendingIntent 失败", t)
                null
            }
        }

        /**
         * ★★★ 3.16.79（用户 2026-10-21「后台保护不稳定，没有之前的稳定」）：
         *   **远期兜底心跳** —— 与主心跳同一个 action，但**不同 requestCode（1002）**，
         *   所以两者是两条独立的 PendingIntent，互不覆盖。
         *
         *   为什么需要：主心跳是一条"每次续排一次"的单链，任何一环丢了下一次就再也没有了 ——
         *   · ROM 在后台清理时把已排的 AlarmManager 闹钟一起抹掉（国产 ROM 常见）；
         *   · `setExact*` 抛 SecurityException 后回退失败被 catch 吞掉；
         *   · 目标进程被杀时系统丢弃指向它的 FGS PendingIntent（偶发）。
         *   多排一条 3 倍间隔的远期兜底，最坏情况下也能自己爬回来，而不是彻底静默到用户手动开 App。
         *
         *   到点后的处理路径与主心跳**完全一致**（onStartCommand 里按 ACTION_HEARTBEAT 分支），
         *   服务若本来活着就只是多跑一次自检，无副作用。
         */
        fun scheduleBackup(ctx: Context, delayMs: Long) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = pendingIntent(ctx, BACKUP_REQUEST_CODE, ACTION_HEARTBEAT) ?: return
                val triggerAt = System.currentTimeMillis() + delayMs
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } catch (_: SecurityException) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "scheduleBackup 失败", t)
            }
        }

        /** 取消已排的心跳（服务被用户主动关掉时调用，避免又被自动拉起） */
        fun cancel(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                // ⚠ 两条都要撤，且**不能因为第一条为 null 就 return** ——
                //   否则主心跳撤了、兜底没撤，用户点了"停止"几分钟后又被拉回来。
                pendingIntent(ctx, REQUEST_CODE, ACTION_HEARTBEAT)?.let { am.cancel(it) }
                pendingIntent(ctx, BACKUP_REQUEST_CODE, ACTION_HEARTBEAT)?.let { am.cancel(it) }
            } catch (t: Throwable) {
                Log.w(TAG, "cancel 失败", t)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        // ⚠ 后台广播里抛异常会被系统记账（累计会限制该 App 的广播投递），所以整段包住
        try {
            if (intent.action != ACTION_HEARTBEAT) return

            // ★★★ 3.14.38：**这里现在只处理"旧版本遗留的广播闹钟"**。
            //   新版 [pendingIntent] 已把闹钟直接指向 BleScanService（豁免路径），
            //   正常运行时根本不会再投递到本接收器。
            //   但用户覆盖安装时，系统里可能还挂着上一个版本用 getBroadcast 排的闹钟 ——
            //   它到点后仍会投到这里。此时**不能在这里 startForegroundService**
            //   （Android 12+ 必被拒），只能转发：排一个 1 秒后的「FGS 闹钟」替我们去做。
            //   排闹钟这个动作本身不受后台启动限制。
            AppLog.add("心跳自检：收到旧版广播闹钟 → 转交前台服务闹钟拉起（Android 12+ 广播内不能起 FGS）")
            schedule(context, 1000L)
        } catch (t: Throwable) {
            AppLog.add("后台服务自动恢复没成功：" + FriendlyError.fromException(t))
            Log.w(TAG, "onReceive 失败", t)
        }
    }
}
