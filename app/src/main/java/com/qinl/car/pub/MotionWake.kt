package com.qinl.car.pub

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.Looper

/**
 * ★★★ 3.20.68（用户 2026-10-30）：「**按照你说的，把运动检测给放出来。他本来也没有多费电。**」
 *
 * ══ 背景：停扫期间运动唤醒是断的 ══
 *   [MotionGate] 注册在 `BleScanService.onCreate`，`onDestroy` 里 `stop()`；
 *   而「定时 / WiFi 停扫」做的第一件事就是把那个服务 **真停掉**（见 [AutoPause.sync]）。
 *   ⇒ 停扫期间：服务没了 → 运动监听没了 → 人走到车旁这一段**没有任何东西会把 App 叫醒**，
 *     只能等复核闹钟（WiFi 信号退避后最长 20 分钟）。这与"到车旁要能自动解锁"直接冲突。
 *
 * ══ 这个对象干什么 ══
 *   停扫生效期间，**脱离服务**单独武装 `TYPE_SIGNIFICANT_MOTION`（显著运动，Trigger 型）。
 *   它由 sensor HAL 直接投递，**不占 CPU、不轮询**（这就是用户说"本来也没多费电"的原因：
 *   传感器在芯片侧挂着，只有真动了才唤醒一次 CPU）。
 *   触发后只做一件事：让 [AutoPause.sync] 立刻重判一次 ——
 *     · 条件已解除（走出 WiFi 覆盖 / 时段结束）⇒ 它会把服务拉回来，自动解锁照常；
 *     · 条件仍在 ⇒ 什么都不动，但把复核退避**重置回 5 分钟**（人已经在动了，
 *       这时候还按 20 分钟退避就是白白错过一次机会）。
 *
 * ══ 与 [MotionGate] 的分工（别混）══
 *   · MotionGate：**服务活着时**用，负责把冻结的进程/连接拉回来（自己不做扫描）；
 *   · MotionWake：**服务停着时**用，负责把"停扫"重新判一次。
 *   两者注册的是同一个传感器但不同 listener，天然互斥（服务的生死就是开关）。
 *
 * ══ 诚实的边界（不许把它说成万灵药）══
 *   `TriggerEventListener` 的注册**活在进程里**：进程被 ROM 杀掉后，监听随之失效。
 *   所以它不是保证，而是"多一层机会"：每次进程被任何原因拉起来（复核广播 / 用户开 App /
 *   闹钟）都会 [armIfPaused] 重新武装一次。真正兜底的仍然是 [AutoPause] 的复核闹钟。
 */
object MotionWake {

    /** 两次响应之间的最小间隔 —— 走路时传感器会连续触发，别把 CPU 反复叫醒。 */
    private const val MIN_GAP_MS = 12_000L

    @Volatile private var appCtx: Context? = null
    @Volatile private var armed = false
    @Volatile private var lastFireAt = 0L
    @Volatile private var lastWhy = ""

    private var sm: SensorManager? = null
    private var sensor: Sensor? = null
    private val main = Handler(Looper.getMainLooper())

    /**
     * ⚠ `SensorManager` 对 listener 是**弱引用** —— 必须由本对象长期持有这个实例，
     *   否则一轮 GC 后触发就再也不会回调（而且不会报错，极难排查）。
     */
    private val trigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            armed = false
            val now = System.currentTimeMillis()
            val gap = now - lastFireAt
            lastFireAt = now
            val ctx = appCtx
            if (ctx == null) return
            if (gap in 0 until MIN_GAP_MS) {
                // 连动中：只是重新武装，不再重复重判
                rearm()
                return
            }
            lastWhy = "显著运动"
            AppLog.add("[运动唤醒·停扫] 检测到运动 → 立即重判停扫条件（不等复核闹钟）")
            main.post {
                try {
                    // ① 先重判：条件解除了它会自己把服务拉回来
                    AutoPause.sync(ctx, "运动唤醒")
                } catch (_: Throwable) {
                }
                try {
                    // ② 仍在停扫 ⇒ 把复核退避清零，回到 5 分钟（人已经在动了，别退到 20 分钟）
                    if (AutoPause.active(ctx)) {
                        AutoPause.resetRecheckStreak(ctx)
                        AutoPause.scheduleWifiRecheck(ctx)
                    }
                } catch (_: Throwable) {
                }
                // ③ Trigger 型传感器一次性 —— 用完必须重新武装
                rearm()
            }
        }
    }

    /** 当前是否已武装（诊断用）。 */
    fun isArmed(): Boolean = armed

    fun lastReason(): String = lastWhy

    /**
     * **停扫生效时**武装；没在停扫就什么都不做（服务活着的话由 [MotionGate] 负责）。
     * 幂等：已武装直接返回。
     */
    fun armIfPaused(ctx: Context) {
        try {
            if (!AutoPause.active(ctx)) return
            arm(ctx)
        } catch (_: Throwable) {
        }
    }

    /** 武装。已武装 / 没有传感器 ⇒ 静默返回。 */
    fun arm(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (armed) return
        val mgr = sm ?: (app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager).also { sm = it }
        if (mgr == null) return
        val s = sensor ?: (try { mgr.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) } catch (_: Throwable) { null })
            .also { sensor = it }
        if (s == null) {
            AppLog.add("[运动唤醒·停扫] 本机没有显著运动传感器 → 停扫期间只能等复核闹钟")
            return
        }
        if (rearm()) {
            AppLog.add("[运动唤醒·停扫] ▶ 已武装（停扫期间人一动就重判一次）")
        }
    }

    /** 解除（停扫条件消失、服务恢复后调用；不解除也不影响正确性，只是白挂一个监听）。 */
    fun disarm(ctx: Context) {
        if (!armed) {
            appCtx = ctx.applicationContext
            return
        }
        try {
            sm?.cancelTriggerSensor(trigger, sensor)
        } catch (_: Throwable) {
        }
        if (armed) AppLog.add("[运动唤醒·停扫] ■ 已解除（停扫结束，交回服务内的运动唤醒）")
        armed = false
    }

    private fun rearm(): Boolean {
        val mgr = sm ?: return false
        val s = sensor ?: return false
        return try {
            mgr.requestTriggerSensor(trigger, s)
            armed = true
            true
        } catch (t: Throwable) {
            armed = false
            AppLog.add("[运动唤醒·停扫] 注册失败（" + t.javaClass.simpleName + "）")
            false
        }
    }
}
