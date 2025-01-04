package com.qinl.car.pub

import android.Manifest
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
 * ★★★ 3.14.196（用户 2026-10-09）：
 *   「**运动检测要灵敏。通知栏和前端显示都要同步跟上。不然用户以为这个检测不灵敏。
 *     运动状态立马拉起扫描。运动停止，30 秒后自动关闭扫描。**」
 *
 *   ⇒ 两处升级（193 那版只有「显著运动」一个源、窗口 120 秒，正是"不灵敏"的原因）：
 *     ① **加计步传感器**（`TYPE_STEP_DETECTOR`）—— 走一步报一次，比「显著运动」
 *        （要走好几步 / 明显位移才触发）灵敏得多，而且同样跑在硬件 hub 里、耗电极低。
 *        代价：Android 10+ 需要 `ACTIVITY_RECOGNITION` 运行时权限 ⇒ 界面上给授权入口
 *        （见设置页「保活 → 运动识别」，没给就自动退回下面的兜底源，功能不会消失）。
 *     ② 窗口从 **120 秒缩到 30 秒** —— 它就是「运动停止 30 秒」这个阈值：
 *        `isMoving()` 为 false 持续 30 秒 ⇒ 上层关扫描（见 [BleScanService.maybeEnterSleep]）。
 *
 * ── 双源并存，缺一不可 ──
 *   · 计步器（灵敏档）：有权限 + 硬件支持才注册；
 *   · 显著运动（兜底档）：零权限、几乎所有手机都有 —— 没给权限时仍能"一动就唤醒"，
 *     不把功能做没了（铁律：缺前置条件要给恢复路径，见 3.14.152→155 的教训）。
 *   两个源都触发同一个 [noteMotion]，**谁先到算谁**。
 *   两个都没有（极罕见）⇒ [isAvailable] 为 false ⇒ 上层**永不关扫描**，行为与没有本功能时一致。
 *
 * ── 回调只在「静止 → 运动」的跃变时发一次 ──
 *   走路时计步器每秒报 2~3 次，若每次都回调上层（要刷通知 + 推前端）会刷爆；
 *   而"还在运动中"由 [isMoving] 自己维持（每次触发都会推后 [lastMotionAt]）。
 *   ⇒ 只在跃变时通知一次，既灵敏又不抖。
 */
object MotionGate {

    /**
     * ★ 3.14.196：运动新鲜度窗口 = **运动停止判定阈值**（30 秒）。
     *   用户原话：「运动停止，30 秒后自动关闭扫描」。
     */
    val FRESH_MS: Long get() = AdvancedConfig.long("motion.freshMs")

    private var started = false

    /** 有没有**任何**可用的运动源（没有 ⇒ 上层不许关扫描）。 */
    @Volatile private var sensorOk = false

    /** 灵敏档（计步器）是否真的用上了。 */
    @Volatile private var stepOk = false

    @Volatile private var lastMotionAt = 0L

    /** 最近一次触发来自哪个源（日志/界面用）。 */
    @Volatile private var lastReason = ""

    private var sm: SensorManager? = null
    private var triggerSensor: Sensor? = null
    private var stepSensor: Sensor? = null

    /** 运动回调（**触发线程**）—— 上层用它把扫描/探针立刻叫回来 + 刷新显示。 */
    @Volatile var onMotion: (() -> Unit)? = null

    /** 显著运动是一次性的：触发后要重新武装，否则只报一次就哑了。 */
    private val trigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            noteMotion("显著运动")
            rearm()
        }
    }

    /** 计步器：每走一步回调一次（灵敏档）。 */
    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) { noteMotion("步数") }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** 传感器可用性 —— 上层据此决定"能不能按运动停扫描"。 */
    fun isAvailable(): Boolean = sensorOk

    /** 灵敏档是否在用（界面上说明"为什么灵敏度是这样"）。 */
    fun isSensitive(): Boolean = stepOk

    /** 当前运动源的名字（写进日志与界面）。 */
    fun modeLabel(): String = when {
        stepOk -> "计步（灵敏）"
        sensorOk -> "显著运动（基础）"
        else -> "无"
    }

    /** 最近 [FRESH_MS] 内动过没有。 */
    fun isMoving(): Boolean {
        val t = lastMotionAt
        return t > 0L && System.currentTimeMillis() - t < FRESH_MS
    }

    /** 距最近一次运动多久（毫秒）；从未动过返回 -1。 */
    fun lastMotionAgoMs(): Long {
        val t = lastMotionAt
        return if (t <= 0L) -1L else System.currentTimeMillis() - t
    }

    /**
     * 距离「判为静止（该关扫描了）」还剩多少毫秒。
     *   · 还在运动窗口内 ⇒ 返回剩余时间（>0）；
     *   · 已经超时 ⇒ 返回 0；
     *   · 从未动过 ⇒ 返回 0。
     * 前端拿它显示「静止 · 还有 N 秒停扫描」，让"检测在工作"看得见。
     */
    fun movingLeftMs(): Long {
        val t = lastMotionAt
        if (t <= 0L) return 0L
        val left = FRESH_MS - (System.currentTimeMillis() - t)
        return if (left > 0L) left else 0L
    }

    /** 幂等启动（服务每次起来都调一次，重复调用无副作用）。 */
    fun ensureStarted(ctx: Context) {
        if (started) return
        started = true
        apply(ctx)
    }

    /**
     * ★ 3.14.196：权限刚被授予 / 刚被撤销后重新评估一次（幂等）。
     *   `ACTIVITY_RECOGNITION` 是运行时权限 —— 用户在 App 里点「授予」之后，
     *   必须重来一遍才能把**计步器**这个灵敏源接上（否则要等下次服务重启）。
     */
    fun refresh(ctx: Context) {
        if (!started) { ensureStarted(ctx); return }
        apply(ctx)
    }

    private fun apply(ctx: Context) {
        val c = ctx.applicationContext
        sm = c.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val mgr = sm
        if (mgr == null) {
            sensorOk = false; stepOk = false
            AppLog.add("[运动闸门] 没有传感器服务 → 运动门控**不启用**（扫描行为与之前一致）")
            return
        }
        triggerSensor = mgr.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        stepSensor = mgr.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
        val canStep = stepSensor != null && hasActivityPermission(c)

        // 先全部摘掉，再按当前权限重挂 —— 权限被撤销时要把计步器摘干净（否则监听器白挂）。
        try { mgr.cancelTriggerSensor(trigger, triggerSensor) } catch (_: Throwable) {}
        try { mgr.unregisterListener(stepListener) } catch (_: Throwable) {}

        if (triggerSensor == null && !canStep) {
            sensorOk = false; stepOk = false
            AppLog.add("[运动闸门] 本机没有可用的运动传感器 → 运动门控**不启用**（扫描行为与之前一致）")
            return
        }
        sensorOk = true
        stepOk = canStep
        if (canStep) {
            try { mgr.registerListener(stepListener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL) }
            catch (t: Throwable) { stepOk = false; AppLog.add("[运动闸门] 计步器注册失败（${t.javaClass.simpleName}）→ 退回显著运动") }
        }
        if (!stepOk && stepSensor != null && !hasActivityPermission(c)) {
            AppLog.add("[运动闸门] 计步器需要「运动识别」权限（设置 → 保活 → 运动识别）→ 当前用显著运动兜底")
        }
        AppLog.add("[运动闸门] ▶ 就绪｜源=${modeLabel()}｜" +
            "运动停止 ${FRESH_MS / 1000}s 后关扫描，一动立刻恢复")
        rearm()
    }

    /** 有没有「运动识别」权限（Android 10+ 计步器需要；低版本视为已有）。 */
    fun hasActivityPermission(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) true
        else ctx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun stop() {
        if (!started) return
        started = false
        sensorOk = false
        stepOk = false
        try { sm?.cancelTriggerSensor(trigger, triggerSensor) } catch (_: Throwable) {}
        try { sm?.unregisterListener(stepListener) } catch (_: Throwable) {}
        AppLog.add("[运动闸门] ■ 已停止")
    }

    /**
     * 记一次「人在动」。
     * ⚠ 只在**跃变**（静止 → 运动）时回调上层：计步器每秒报 2~3 次，
     *   每次都刷通知 + 推前端会刷爆；"还在运动中"由 [isMoving] 自维持。
     */
    fun noteMotion(reason: String) {
        val now = System.currentTimeMillis()
        val wasMoving = lastMotionAt > 0L && now - lastMotionAt < FRESH_MS
        lastMotionAt = now
        lastReason = reason
        if (wasMoving) return      // 同一次运动过程内：只更新窗口，不重复通知
        AppLog.add("[运动闸门] 检测到运动（$reason）→ 立刻拉起扫描")
        try { onMotion?.invoke() } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.15.9：**进入休眠时调用** —— 把"最近动过"清零，让下一次任何运动都算
     *   「静止 → 运动」跃变，从而**必定**回调 [onMotion] 把扫描叫回来。
     *
     *   为什么必须做（10-09 现场实锤）：[noteMotion] 只在**跃变**时回调上层。
     *   若在**运动途中**被判睡 —— 21:14:18 走到车边解锁后站住、被判「在开车」而停扫描，
     *   此时 [lastMotionAt] 还是新鲜的 —— 之后他一路走远**都不会再产生跃变**
     *   ⇒ [onMotion] 永不触发 ⇒ 扫描永远叫不回来，最坏要等 [FRESH_MS] 之外那个
     *   兜底闹钟（原来 30 分钟）才会醒一次。用户感受就是「后面都解不了锁、上不了锁」。
     *
     *   清零之后：休眠期间哪怕只走一步 ⇒ 跃变成立 ⇒ 立刻唤醒。
     */
    fun rearmOnSleep() {
        lastMotionAt = 0L
        lastReason = ""
    }

    private fun rearm() {
        val s = sm ?: return
        val sn = triggerSensor ?: return
        try {
            s.requestTriggerSensor(trigger, sn)
        } catch (t: Throwable) {
            // 显著运动挂不上不算失败 —— 只要还有别的源，门控照常工作。
            if (!stepOk) {
                sensorOk = false
                AppLog.add("[运动闸门] 注册显著运动失败（${t.javaClass.simpleName}）且无计步器 → 运动门控不启用")
            }
        }
    }
}
