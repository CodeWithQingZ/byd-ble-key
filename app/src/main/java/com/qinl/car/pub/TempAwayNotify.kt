package com.qinl.car.pub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * ★★★ 3.24.19（用户 2026-11-17）：「磁力临时下车加通知栏和自定义音效」。
 *
 * 为什么需要：临时下车进入后**车没熄火、人就在车边**，但手机进入停采（不自动上锁）。
 * 这是个"看不见的状态" —— 用户走开两步回头发现车没锁，或者反过来一直以为已经走了。
 * 现在挂在通知栏常驻：剩几分钟、为什么不开走、怎么退出，一眼能看到，不用掏 App。
 *
 * 设计取舍：
 *   · 渠道 IMPORTANCE_LOW + 无声音（渠道 setSound(null,null)）—— **通知本身不出声**。
 *     （3.24.76 起不再用 setSilent：MIUI/HyperOS 会把静默通知归组、锁屏折叠。）声音单独由
 *     [ActionFeedback.playTempAway] 播（用户可自定义），两者互不影响；
 *   · 常驻 + 不可划掉（ongoing）：状态还在，通知就该在，划掉了反而更迷糊；
 *   · 「结束」按钮走 [BleScanService] 的 startService action —— 在后台起 Activity
 *     会被系统拦（Android 10+），Service 没有这个限制。
 */
object TempAwayNotify {

    /** 渠道 id —— 与控车反馈（qinl_act）/ 车辆报警（qinl_alarm）分开，用户可单独关。
     *  ★ 3.24.76：升到 _v2 —— 同 ActionFeedback / AlarmCenter，渠道 immutable，
     *    旧 id 的 lockscreenVisibility 在 MIUI 上可能早已固化失效，只能换新 id 重建一次。 */
    const val CHANNEL_ID = "qinl_temp_away_v2"

    /** 旧渠道（3.24.76 前）：建新渠道时清掉。 */
    private const val CHANNEL_ID_OLD = "qinl_temp_away"

    /** 通知 id：进/出/更新都用同一个，天然覆盖旧那条。 */
    private const val NOTIF_ID = 7701

    private val PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun nm(ctx: Context): NotificationManager? =
        try { ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager } catch (_: Throwable) { null }

    private fun ensureChannel(ctx: Context) {
        val m = nm(ctx) ?: return
        try {
            try { m.deleteNotificationChannel(CHANNEL_ID_OLD) } catch (_: Throwable) {}
            if (m.getNotificationChannel(CHANNEL_ID) != null) return
            m.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "临时下车", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "磁力碰一下进入「临时下车」时的状态提示"
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        } catch (_: Throwable) {}
    }

    private fun openApp(ctx: Context): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("openTempAway", true)
        }
        return PendingIntent.getActivity(ctx, 7711, i, PI_FLAGS)
    }

    private fun endIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, BleScanService::class.java).setAction(BleScanService.ACTION_TEMP_AWAY_END)
        return PendingIntent.getService(ctx, 7712, i, PI_FLAGS)
    }

    /**
     * 进入 / 刷新剩余时间。同一条通知原地更新（不重复弹）。
     * @param leftSec 剩余秒数，≤0 时不显示"还剩"。
     */
    fun show(ctx: Context, leftSec: Long, by: String) {
        ensureChannel(ctx)
        val m = nm(ctx) ?: return
        val leftMin = ((leftSec.coerceAtLeast(0L) + 59) / 60).toInt()
        val title = if (leftMin > 0) "临时下车中 · 还剩 $leftMin 分钟" else "临时下车中"
        val src = if (by.startsWith("mag")) "碰磁铁进入" else "手动进入"
        /* ★ 3.24.80：只有「碰磁铁开临时下车」开着时，磁铁才是退出的手段
           （关掉它就是纯磁力手势，碰一下是解/锁车，不该在这里承诺）。 */
        val byMag = try { InCarProbe.magTempOn } catch (_: Throwable) { true }
        val body = "车未熄火，已暂停自动上锁与采集（$src）。点右侧「结束」" +
            (if (byMag) "或再碰一次磁铁" else "") + "即可退出。"
        val n: Notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_w_cover_car)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openApp(ctx))
            .addAction(0, "结束", endIntent(ctx))
            .build()
        try { m.notify(NOTIF_ID, n) } catch (_: Throwable) {}
    }

    /** 静默撤掉常驻通知（进过的下一次 show 会重新出现）。 */
    fun dismiss(ctx: Context) {
        try { nm(ctx)?.cancel(NOTIF_ID) } catch (_: Throwable) {}
    }

    /**
     * 已结束 —— 撤掉常驻，补一条**不常驻**的短提示说明原因
     * （到期 / 人回车上 / 开走了 / 手动结束）。
     */
    fun ended(ctx: Context, reason: String) {
        dismiss(ctx)
        ensureChannel(ctx)
        val m = nm(ctx) ?: return
        val body = "已恢复自动上锁与采集（$reason）"
        val n: Notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_w_cover_car)
            .setContentTitle("临时下车已结束")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openApp(ctx))
            .build()
        try { m.notify(NOTIF_ID + 1, n) } catch (_: Throwable) {}
    }

    /** 开关在 InCarProbe（`qinl_incar_probe` 的 temp_notify）—— 由调用方判，这里不管。 */
    fun channelExists(ctx: Context): Boolean =
        try { nm(ctx)?.getNotificationChannel(CHANNEL_ID) != null } catch (_: Throwable) { false }
}
