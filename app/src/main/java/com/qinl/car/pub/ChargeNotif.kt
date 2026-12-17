package com.qinl.car.pub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject

/**
 * ★★★ 3.26.169（用户 2026-12-08 拍板：「充电状态在充电的时候能不能在通知栏显示」）：
 * **充电中 → 通知栏常驻一条**（功率 / 剩余时间 / 电量%），不充了自动撤。
 *
 * 数据源 = 云端车况 brief（`charge_phase` / `charge_left_min` / `charge_rate` / `battery`），
 * 与首页「充电」行、桌面卡片智能格同源同口径（app.js:1180 的 phase 推导）。
 *
 * 喂数点（三处，都是车况真的到达时）：
 *  ① WebBridge 云端轮询成功落盘处（lastBriefJson 更新点）—— App 前台/轮询主链路；
 *  ② WebBridge.chargeNotif JSI ← app.js onStatus —— 蓝牙线/其他 onStatus 通道也喂一份。
 *  ③ ★ 3.26.170 **原生兜底轮询**：charging 档启动本机线程每 60 秒拉一次 CloudRoute.brief()
 *     —— 5 秒轮询是 WebView 里的 JS 定时器，切后台/息屏会被系统节流挂起（app.js:9847 实证），
 *     没有它充电进度在后台就冻结；这条原生线程不依赖 WebView，息屏照样跑。off/gun 自动停。
 *
 * App 进程被杀后没有数据源，通知自然不再更新（不是保活场景，不违背 3.26.162「不做保活」）。
 *
 * 状态机（phase 变化动通知；charging 期间内容签名变了也更新，避免电量%/剩余时间卡死在首帧）：
 *  · charging → 发/更新常驻通知（ongoing，setOnlyAlertOnce 防反复响）；
 *  · off / gun → 撤通知 + 停轮询；
 *  · unknown / 空档位 → **不动**（蓝牙线 out 不带 charge_phase，别把云端刚发的通知顶掉）。
 */
object ChargeNotif {

    private const val CHANNEL_ID = "charge_status_v1"
    private const val NOTIF_ID = 17235

    /** ★ 3.26.170：充电期间原生兜底轮询周期。 */
    private const val POLL_MS = 60_000L
    /** 连续失败 ≥3 次 → 退避到 5 分钟（云端繁忙/没网时别硬顶）。 */
    private const val FAIL_BACKOFF_MS = 300_000L

    @Volatile private var lastPhase = ""
    /** 内容签名（电量%|剩余分|功率0.1kW）—— charging 期间变了才重发通知，防 5s 喂数刷屏。 */
    @Volatile private var lastSig = ""

    @Volatile private var appCtx: Context? = null
    @Volatile private var pollRun = false
    @Volatile private var pollThread: Thread? = null
    @Volatile private var pollFails = 0

    /** phase 与 app.js:1180 同口径：charge_phase 优先，charging bool 兜底。 */
    private fun phaseOf(b: JSONObject): String {
        val p = b.optString("charge_phase", "").trim()
        if (p.isNotEmpty()) return p
        val c = b.opt("charging")
        return when (c) {
            true -> "charging"
            false -> "off"
            else -> "unknown"
        }
    }

    fun check(ctx: Context, brief: JSONObject) {
        try {
            if (appCtx == null) appCtx = ctx.applicationContext
            apply(brief)
        } catch (_: Throwable) {}
    }

    /** 状态机主体（check 与原生轮询共用；synchronized 防 JSI 线程与轮询线程竞态）。 */
    private fun apply(b: JSONObject) {
        synchronized(this) {
            val phase = phaseOf(b)
            when (phase) {
                "charging" -> {
                    val sig = contentSig(b)
                    val phaseChanged = phase != lastPhase
                    if (phaseChanged || sig != lastSig) {
                        if (!phaseChanged) {
                            AppLog.add("[充电通知] 进度更新：签名=$sig")
                        }
                        lastPhase = phase
                        lastSig = sig
                        appCtx?.let { notify(it, b) }
                    }
                    startPoll()
                }
                "off", "gun" -> {
                    lastPhase = phase
                    lastSig = ""
                    stopPoll()
                    appCtx?.let { cancel(it) }
                }
                else -> { /* unknown：不动 */ }
            }
        }
    }

    /** 电量%｜剩余分钟｜功率(0.1kW) —— 任一变了才算进度变了。 */
    private fun contentSig(b: JSONObject): String {
        val bat = b.optDouble("battery", -1.0)
        val left = b.optInt("charge_left_min", 0)
        val rate = b.optDouble("charge_rate", -1.0)
        return (if (bat in 0.0..100.0) bat.toInt() else -1).toString() + "|" + left +
            "|" + (if (rate >= 0) (rate * 10).toInt() else -1)
    }

    /**
     * ★ 3.26.170：原生兜底轮询线程（daemon）。charging 档才跑；off/gun 由 [apply] 停掉。
     * 失败不退出——连续 3 次后退避 5 分钟，成功即恢复 60 秒节奏。
     */
    private fun startPoll() {
        val old = pollThread
        if (old != null && old.isAlive) {
            if (pollRun) return
            try { old.join(800) } catch (_: Throwable) {}
            if (old.isAlive) return   // 上一轮还没退干净，下次喂数再启动
        }
        pollRun = true
        val t = Thread {
            AppLog.add("[充电通知] 原生兜底轮询启动（60 秒/次，充电结束自动停）")
            while (pollRun) {
                val sleepMs = if (pollFails >= 3) FAIL_BACKOFF_MS else POLL_MS
                try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { break }
                if (!pollRun) break
                val ctx = appCtx ?: break
                try {
                    val m = kotlinx.coroutines.runBlocking {
                        com.qinl.car.pub.cloud.CloudRoute.brief()
                    }
                    pollFails = 0
                    val o = JSONObject()
                    for ((k, v) in m) {
                        if (v == null) continue
                        try { o.put(k.toString(), v) } catch (_: Throwable) {}
                    }
                    apply(o)
                } catch (t: Throwable) {
                    pollFails++
                    AppLog.add("[充电通知] 兜底轮询失败×$pollFails：" +
                        (t.message ?: t.javaClass.simpleName).take(80))
                }
            }
        }
        t.isDaemon = true
        t.name = "charge-notif-poll"
        pollThread = t
        t.start()
    }

    private fun stopPoll() {
        if (!pollRun && pollThread?.isAlive != true) return
        pollRun = false
        try { pollThread?.interrupt() } catch (_: Throwable) {}
    }

    private fun notify(ctx: Context, b: JSONObject) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "充电状态", NotificationManager.IMPORTANCE_LOW).apply {
                            description = "充电中在通知栏常驻显示功率、剩余时间与电量（充电结束自动消失）"
                            setSound(null, null)
                            enableVibration(false)
                            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        }
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                AppLog.add("充电通知未发出（缺「通知权限」）——到 设置 → 保活 →「通知权限」补授")
                return
            }

            val bat = b.optDouble("battery", -1.0)
            val batTxt = if (bat in 0.0..100.0) " · 电量 ${bat.toInt()}%" else ""
            val leftMin = b.optInt("charge_left_min", 0)
            val rate = b.optDouble("charge_rate", -1.0)
            val parts = mutableListOf<String>()
            if (leftMin > 0) {
                val h = leftMin / 60; val m = leftMin % 60
                parts.add(if (h > 0) "预计 ${h}小时${if (m > 0) "${m}分钟" else ""}后充满" else "预计 ${m}分钟后充满")
            }
            // ★ 3.26.209（QL-20261212-007/008）：云端功率是整数 kW（chargingPower）——
            //   整数不带假小数位（显示 "3 kW" 而非 "3.0 kW"），真出现小数才显示一位。
            if (rate >= 0) parts.add(
                if (rate == Math.floor(rate)) String.format("%.0f kW", rate)
                else String.format("%.1f kW", rate)
            )
            val text = if (parts.isEmpty()) "车辆正在充电$batTxt" else parts.joinToString(" · ") + batTxt

            val tap = Intent(ctx, com.qinl.car.pub.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = android.app.PendingIntent.getActivity(
                ctx, NOTIF_ID, tap,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )

            val n = androidx.core.app.NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setContentTitle("正在充电$batTxt")
                .setContentText(text)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_STATUS)
                .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (_: Throwable) {}
    }

    private fun cancel(ctx: Context) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        } catch (_: Throwable) {}
    }
}
