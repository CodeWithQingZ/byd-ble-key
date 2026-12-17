package com.qinl.car.pub

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Build

/**
 * ★★★ 3.16.86（用户 2026-10-22）：
 *
 *   「**计步唤醒进程，不是换新扫描**。」
 *
 * ## 它只做一件事
 *   人一动（走一步 / 手机被拿起）⇒ **把进程从「冻结 / 断连」里拉回来**：
 *     · 拿一份几秒的 PARTIAL_WAKE_LOCK（保证回调处理期间 CPU 不被立刻睡回去）；
 *     · 调 [com.qinl.car.pub.bluetooth.BleDirectSession.ensureStarted] / `nudgeReconnect()`
 *       把直连会话拉活或立刻重连；
 *     · 判定协程若已经死了，拉活它（[com.qinl.car.pub.BleScanService] 侧处理）。
 *
 * ## 它**绝不**做的事（这是与 3.15.27 的关键差别）
 *   · **不 startScan**、不停/换任何扫描注册 —— 扫描归 BleScanService 一处管；
 *   · 不参与判定、不喂 RSSI、不改阈值。
 *   ⇒ 3.15.27 的写法是 `onMotion → 立刻拉起扫描`（扫描是它的判定主源，所以合理）；
 *     现在判定主源是**直连连接态 RSSI**，运动只该负责「叫人起来干活」。
 *
 * ## 为什么它真能唤醒
 *   进程被 App Freezer / cgroup 冻结后，普通定时器一起被冻住（闹钟也会被 Doze 削），
 *   但**硬件传感器事件**由 sensor HAL 直接投递，送达时内核会把进程临时解冻 ——
 *   这是旧版 3.15.27「熄屏后一动就活」的真实机制。
 *
 * ## 传感器选型（与旧版一致，实测可用）
 *   · 首选 [Sensor.TYPE_STEP_DETECTOR]（计步器，走一步一个事件，最灵敏）；
 *     需要 `ACTIVITY_RECOGNITION` 运行时权限（Android 10 / API 29 起），缺权限则自动退回下一条；
 *   · 兜底 [Sensor.TYPE_SIGNIFICANT_MOTION]（显著运动，Trigger 型、零成本，触发后需重新武装）。
 *   两者都拿不到 ⇒ 本模块静默不启用（绝不影响任何既有行为）。
 *
 * ## 线程
 *   回调在系统传感器线程上来，本类**只做节流 + 抛给上层**，
 *   真正的动作由 BleScanService 投递到自己的主线程 handler 执行。
 */
object MotionGate {

    /** 两次回调的最小间隔：走一步就醒一次会把 CPU 叫得太勤，3 秒足够。 */
    private const val MIN_GAP_MS = 3_000L

    /** 对外暴露「最近一次运动」的时间窗（诊断/日志用）。 */
    const val FRESH_MS = 30_000L

    @Volatile private var lastMotionAt = 0L
    @Volatile private var lastReason = ""
    @Volatile private var started = false
    @Volatile private var stepOk = false
    @Volatile private var triggerOk = false

    /** 上层注入：收到运动事件时调用（**只应做「唤醒 + 重连」，不许动扫描**）。 */
    @Volatile var onMotion: ((String) -> Unit)? = null

    private var sm: SensorManager? = null
    private var stepSensor: Sensor? = null
    private var triggerSensor: Sensor? = null

    private val stepListener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        override fun onSensorChanged(event: SensorEvent?) {
            /* ★★★ 3.23.54：每一步同时喂「人在车内/车外」状态机。
               ⚠ 走这里、**不走 [noteMotion]** —— 那条路有 [MIN_GAP_MS] 节流（连走 3 秒只叫一次），
                 用来数步数会把绝大多数步数吃掉。
               口径只做「走动 ⇒ 车外」，见 CabinPresence.onStep 的注释。 */
            try { CabinPresence.onStep() } catch (_: Throwable) {}
            noteMotion("步数")
        }
    }

    private val trigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            noteMotion("显著运动")
            // Trigger 型传感器是一次性的 —— 触发后必须重新武装，否则只灵一次。
            rearm()
        }
    }

    /** 幂等；服务 onCreate 调一次。 */
    fun ensureStarted(ctx: Context) {
        if (started) return
        started = true
        apply(ctx.applicationContext)
    }

    /** 开关/权限变化后重新装配（幂等，可重复调用）。 */
    fun refresh(ctx: Context) {
        if (!started) {
            ensureStarted(ctx)
            return
        }
        apply(ctx.applicationContext)
    }

    fun stop() {
        if (!started) return
        started = false
        stepOk = false
        triggerOk = false
        // ★ 14-3（审查报告）：停表时把运动时刻一并清零 —— 否则重启后
        //   stillForMs 读到停用期间的旧时刻，被误判「已静止 N 分钟」不建连。
        //   0 = 「没收到过事件」⇒ lastMotionAgoMs()=-1 ⇒ 按注释口径退回正常行为。
        lastMotionAt = 0L
        try { sm?.unregisterListener(stepListener) } catch (_: Throwable) {}
        try { sm?.cancelTriggerSensor(trigger, triggerSensor) } catch (_: Throwable) {}
        AppLog.add("[运动唤醒] ■ 已停止")
    }

    fun isAvailable(): Boolean = stepOk || triggerOk

    fun isSensitive(): Boolean = stepOk

    fun modeLabel(): String = when {
        stepOk -> "计步（灵敏）"
        triggerOk -> "显著运动（基础）"
        else -> "无"
    }

    fun lastMotionAgoMs(): Long {
        val t = lastMotionAt
        return if (t <= 0L) -1L else System.currentTimeMillis() - t
    }

    /**
     * ★★★ 3.24.39（用户 2026-11-19「**运动检测正常的手机改成：运动判定停止 1 分钟后，
     *   不建立直连和扫描；没有运动判定的手机按正常来**」）：
     * **已经静止了多久（毫秒）；-1 = 这个判断不敢用。**
     *
     * 返回 -1 的两种情形（都必须退回"正常行为"，绝不据此停任何东西）：
     *   · 本机没有可用的运动传感器（[isAvailable] = false）；
     *   · 本次进程**还没收到过任何一个运动事件** —— 传感器注册成功 ≠ 它真会来事件
     *     （个别 ROM 注册成功但零投递）。没拿到过一手证据就敢停扫描/停建连，
     *     万一传感器是哑的，人就永远连不上车了。
     *
     * 为什么用「最后运动时刻」而不是"连续 N 秒无事件"：
     *   计步器只在**走一步**时来事件，坐着不动本来就没有事件 ——
     *   "多久没动"是唯一有物理意义的量。
     */
    fun stillMs(): Long {
        if (!isAvailable()) return -1L
        val t = lastMotionAt
        if (t <= 0L) return -1L
        return System.currentTimeMillis() - t
    }

    /** ★ 3.24.39：静止是否已超过 [thresholdMs]（-1 = 判断不可用 ⇒ 恒 false）。 */
    fun isStill(thresholdMs: Long): Boolean {
        val s = stillMs()
        return s >= 0L && s >= thresholdMs
    }

    fun lastMotionReason(): String = lastReason

    // ──────────────────────────────────────────────────────────────

    private fun apply(ctx: Context) {
        val mgr = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sm = mgr
        if (mgr == null) {
            stepOk = false
            triggerOk = false
            AppLog.add("[运动唤醒] 没有传感器服务 → 不启用（行为与之前完全一致）")
            return
        }
        // 先全部注销，再按当前权限状态重装（refresh 也走这里）。
        try { mgr.unregisterListener(stepListener) } catch (_: Throwable) {}
        try { mgr.cancelTriggerSensor(trigger, triggerSensor) } catch (_: Throwable) {}

        triggerSensor = try { mgr.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) } catch (_: Throwable) { null }
        stepSensor = try { mgr.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) } catch (_: Throwable) { null }

        val canStep = stepSensor != null && hasActivityPermission(ctx)
        stepOk = if (canStep) {
            try {
                // SENSOR_DELAY_NORMAL(3)：计步器本身是「事件型」，delay 只是上限提示，
                // 与旧版 3.15.27 完全一致（registerListener(listener, sensor, 3)）。
                mgr.registerListener(stepListener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL)
                true
            } catch (t: Throwable) {
                AppLog.add("[运动唤醒] 计步器注册失败（" + t.javaClass.simpleName + "）→ 退回显著运动")
                false
            }
        } else {
            if (stepSensor != null && !hasActivityPermission(ctx)) {
                AppLog.add("[运动唤醒] 计步器需要「运动识别」权限 → 当前用显著运动兜底（可在设置页授予）")
            }
            false
        }

        triggerOk = false
        if (!stepOk && triggerSensor != null) {
            triggerOk = rearm()
        }

        if (!stepOk && !triggerOk) {
            AppLog.add("[运动唤醒] 本机没有可用的运动传感器 → 不启用（行为与之前完全一致）")
            return
        }
        AppLog.add("[运动唤醒] ▶ 就绪｜源=" + modeLabel() + "｜只用于唤醒进程 + 拉直连重连（不改扫描）")
    }

    private fun rearm(): Boolean {
        val mgr = sm ?: return false
        val s = triggerSensor ?: return false
        return try {
            mgr.requestTriggerSensor(trigger, s)
            true
        } catch (t: Throwable) {
            AppLog.add("[运动唤醒] 显著运动注册失败（" + t.javaClass.simpleName + "）")
            false
        }
    }

    /**
     * 收到运动事件：节流 + 抛给上层。
     * ⚠ 这里**只调 [onMotion]** —— 任何「顺手动一下扫描」的念头都必须打住（见类注释）。
     */
    private fun noteMotion(reason: String) {
        val now = System.currentTimeMillis()
        val gap = now - lastMotionAt
        lastMotionAt = now
        lastReason = reason
        if (gap in 0 until MIN_GAP_MS) return   // 连续走路时 3 秒内只叫一次
        try {
            onMotion?.invoke(reason)
        } catch (_: Throwable) {
        }
    }

    private fun hasActivityPermission(ctx: Context): Boolean = try {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ctx.checkSelfPermission("android.permission.ACTIVITY_RECOGNITION") == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }
}
