package com.qinl.car.pub

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * ★★★ 3.20.62（用户 2026-10-29 23:24「加入口袋遮挡自动调节信号值功能」）：
 *
 *   **手机揣兜/放包里 ⇒ 自动把进出场阈值往下挪，掏出手机立刻还原。**
 *
 * ## 为什么需要（这是既有实锤，不是猜的）
 *   同一物理位置，手机揣兜里比拿在手上 RSSI 低 **10~15dB**（用户实测：手拿到车边 -63dBm，
 *   揣兜只有 -73~-78dBm）。而判定窗只有 10dB（进 -70 / 离 -80）⇒ 揣兜走近永远上穿不了
 *   -70，人贴到车边也不解锁（"罚站"）。
 *   之前的三处兜底全是**固定值**：`NEAR_FLOOR_MARGIN_DB=8`（动态地板）、
 *   `TREND_POCKET_MARGIN_DB=8`（趋势通道位置容差）。固定值只对"刚好差 8dB"的人生效，
 *   差 14dB 的人照样罚站，差 2dB 的人反而被放得太松。
 *   本模块把它变成**按真实遮挡量自动调节**。
 *
 * ## 怎么判断"在口袋里"（只用硬件传感器，不靠猜 RSSI）
 *   ① 主判据 [Sensor.TYPE_PROXIMITY]：距离传感器被遮挡（把手机放进兜/包/抽屉，红外被挡住）。
 *      它是 on-change 型、硬件中断、μA 级功耗 —— 常驻不耗电，符合「静默执行」。
 *   ② 兜底 [Sensor.TYPE_LIGHT]：照度 < [DARK_LUX] 且**屏幕熄灭**。
 *      仅当本机没有距离传感器、或距离传感器注册失败时启用。
 *   ③ **必须同时屏幕熄灭**：亮屏手持靠近脸也会挡住距离传感器（打电话姿势），那不是口袋。
 *      加这一条把绝大多数误判挡掉，且不影响真实场景（人在兜里走路时屏幕必然是灭的）。
 *   ④ 状态翻转要**连续稳定 [STABLE_MS]** 才算数：手在口袋边碰一下、掏出来看一眼又放回去，
 *      都不该触发阈值跳变 —— 每次跳变都会带来判定期重置（[com.qinl.car.pub.BleScanService.resumeAfterPocketFlip]）。
 *
 * ## 补偿量怎么来（自动学习，不写死）
 *   翻转前后**位置几乎没动**（人还在原地走），所以「翻转前 3 秒」和「翻转后 3 秒」的
 *   净化值中位数之差 ≈ 纯粹的遮挡衰减。用这个差值慢速 EMA 学习（α=0.3），
 *   夹在 [0, pocket.maxOffsetDb] 内落盘。学不到（样本不足）就用默认 [DEFAULT_OFFSET_DB]。
 *   ⚠ 学习在主判定循环里做（它有净化值），本类只负责"什么时候翻了"。
 *
 * ## 边界（写死，不许含糊）
 *   · 本机没有可用传感器 ⇒ **完全不启用**，补偿恒 0，行为与 3.20.61 一字不差；
 *   · 补偿**只动阈值**（进/离同时下移，迟滞带宽度不变），不动净化层、不动曲率判据；
 *   · 补偿只在**熄屏 + 遮挡**时生效，亮屏时不生效（哪怕传感器说被挡住）。
 */
object PocketSense {

    /** 照度低于此值（lux）视为"暗"。裤兜/包里通常 0~2 lux，室内桌面 80~300 lux。 */
    private const val DARK_LUX = 10f

    /** 距离传感器：读数 < maxRange × 本比例即"被挡住"。 */
    private const val COVER_RATIO = 0.6f

    /** 翻转稳定期：连续这么久的候选状态一致才提交。 */
    private const val STABLE_MS = 800L

    /** 未学习到实际遮挡量之前的保守默认补偿（用户实测 10~15dB 的下沿）。 */
    const val DEFAULT_OFFSET_DB = 10

    /** 学习值落盘键（Int，单位 dB；0 / 缺省 = 还没学过）。 */
    private const val KEY_LEARN_DB = "pocket_learn_db"

    @Volatile var inPocket: Boolean = false
        private set

    @Volatile var proxAvailable: Boolean = false
        private set

    @Volatile var lightAvailable: Boolean = false
        private set

    /** 最近一次翻转的时刻（0 = 从未翻过）。 */
    @Volatile var lastFlipAt: Long = 0L
        private set

    /** 翻转回调：参数 = 翻转后是否处于遮挡态。**在传感器线程上调用**，上层自己切主线程。 */
    @Volatile var onFlip: ((Boolean) -> Unit)? = null

    @Volatile private var proxCovered = false
    @Volatile private var lightDark = false
    @Volatile private var started = false
    @Volatile private var proximityRaw = -1f
    @Volatile private var lightRaw = -1f

    private var sm: SensorManager? = null
    private var proxSensor: Sensor? = null
    private var lightSensor: Sensor? = null

    /** 只在 apply() 里存 applicationContext（不持有 Activity，不会泄漏）。 */
    @Volatile private var appCtx: Context? = null

    private val h = Handler(Looper.getMainLooper())
    private var pendingWant: Boolean? = null

    private val commitTask = Runnable { commit() }

    private val listener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        override fun onSensorChanged(event: SensorEvent?) {
            val e = event ?: return
            when (e.sensor.type) {
                Sensor.TYPE_PROXIMITY -> {
                    val v = e.values.firstOrNull() ?: return
                    proximityRaw = v
                    val max = try { e.sensor.maximumRange } catch (_: Throwable) { 5f }
                    proxCovered = v <= 0f || v < max * COVER_RATIO
                }
                Sensor.TYPE_LIGHT -> {
                    val v = e.values.firstOrNull() ?: return
                    lightRaw = v
                    lightDark = v < DARK_LUX
                }
                else -> return
            }
            schedule()
        }
    }

    // ──────────────────────────────────────────────────────────────

    /** 幂等；服务 onCreate 调一次。 */
    fun ensureStarted(ctx: Context) {
        if (started) return
        started = true
        apply(ctx.applicationContext)
    }

    /** 系统开关/参数变化后重新装配（幂等）。 */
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
        try { sm?.unregisterListener(listener) } catch (_: Throwable) {}
        h.removeCallbacks(commitTask)
        pendingWant = null
        proxAvailable = false
        lightAvailable = false
        AppLog.add("[口袋遮挡] ■ 已停止（补偿还原为 0）")
    }

    fun isAvailable(): Boolean = proxAvailable || lightAvailable

    /** 诊断/界面用的一句话状态。 */
    fun stateLabel(): String {
        if (!isAvailable()) return "本机无传感器（不启用）"
        val src = if (proxAvailable) "距离" else "光感"
        val on = if (inPocket) "遮挡中" else "未遮挡"
        val pv = if (proximityRaw >= 0f) "${proximityRaw.toInt()}cm" else "—"
        val lv = if (lightRaw >= 0f) "${lightRaw.toInt()}lx" else "—"
        return "$on（$src｜距离 $pv｜光照 $lv）"
    }

    /**
     * 当前应该给阈值做多少 dB 的**向下位移**。0 = 不补偿。
     *
     * 优先级：功能关 / 不在遮挡态 ⇒ 0；用户设了固定补偿 ⇒ 用它；否则用学习值（没学过用默认）。
     */
    fun offsetDb(): Int {
        if (!isAvailable()) return 0
        if (!inPocket) return 0
        if (!AdvancedConfig.bool("pocket.enable")) return 0
        val fixed = AdvancedConfig.int("pocket.offsetDb")
        if (fixed > 0) return fixed.coerceIn(0, maxOffsetDb())
        val learned = try { CredentialManager.getInt(KEY_LEARN_DB, 0) } catch (_: Throwable) { 0 }
        val v = if (learned in 1..40) learned else DEFAULT_OFFSET_DB
        return v.coerceIn(0, maxOffsetDb())
    }

    fun learnDb(): Int = try { CredentialManager.getInt(KEY_LEARN_DB, 0) } catch (_: Throwable) { 0 }

    fun maxOffsetDb(): Int = try {
        AdvancedConfig.int("pocket.maxOffsetDb").let { if (it <= 0) 12 else it }
    } catch (_: Throwable) { 12 }

    /** 学习结果落盘（由判定循环调用）。只在合理区间内才写。 */
    fun saveLearnDb(db: Int) {
        if (db !in 1..40) return
        val capped = db.coerceIn(1, maxOffsetDb())
        try {
            if (CredentialManager.getInt(KEY_LEARN_DB, 0) != capped) {
                CredentialManager.putInt(KEY_LEARN_DB, capped)
                AppLog.add("[口袋遮挡] 学到的遮挡衰减 → $capped dB（0=关自动时用这个数下移阈值）")
            }
        } catch (_: Throwable) {
        }
    }

    // ──────────────────────────────────────────────────────────────

    private fun apply(ctx: Context) {
        appCtx = ctx
        val mgr = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sm = mgr
        try { mgr?.unregisterListener(listener) } catch (_: Throwable) {}
        if (mgr == null) {
            proxAvailable = false
            lightAvailable = false
            AppLog.add("[口袋遮挡] 没有传感器服务 → 不启用（行为与之前完全一致）")
            return
        }
        proxSensor = try { mgr.getDefaultSensor(Sensor.TYPE_PROXIMITY) } catch (_: Throwable) { null }
        lightSensor = try { mgr.getDefaultSensor(Sensor.TYPE_LIGHT) } catch (_: Throwable) { null }

        proxAvailable = if (proxSensor != null) {
            try {
                mgr.registerListener(listener, proxSensor, SensorManager.SENSOR_DELAY_NORMAL)
                true
            } catch (t: Throwable) {
                AppLog.add("[口袋遮挡] 距离传感器注册失败（${t.javaClass.simpleName}）")
                false
            }
        } else false

        // 光感只在没有距离传感器时才注册（省一路回调；有距离传感器时它已经够用）。
        lightAvailable = if (!proxAvailable && lightSensor != null) {
            try {
                mgr.registerListener(listener, lightSensor, SensorManager.SENSOR_DELAY_NORMAL)
                true
            } catch (t: Throwable) {
                AppLog.add("[口袋遮挡] 光感注册失败（${t.javaClass.simpleName}）")
                false
            }
        } else false

        if (!proxAvailable && !lightAvailable) {
            AppLog.add("[口袋遮挡] 本机没有可用的距离/光感传感器 → 不启用（补偿恒 0）")
            return
        }
        AppLog.add(
            "[口袋遮挡] ▶ 就绪｜源=" + (if (proxAvailable) "距离传感器" else "光感+息屏") +
                "｜遮挡时阈值下移 " + offsetDb() + "dB（学习值=" + learnDb() +
                "dB，0=未学习用默认 " + DEFAULT_OFFSET_DB + "dB）"
        )
        schedule()
    }

    /** 当前是否"应该"处于遮挡态（还没过稳定期）。 */
    private fun want(): Boolean {
        if (AdvancedConfig.bool("pocket.enable").not()) return false
        if (!isScreenOff()) return false
        return if (proxAvailable) proxCovered else (lightAvailable && lightDark)
    }

    private fun isScreenOff(): Boolean {
        return try {
            val ctx = appCtx ?: return false
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive == false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 候选状态变了就重新计时；稳定满 [STABLE_MS] 才提交。
     * ⚠ 距离传感器是 on-change 型：状态不变就**不再有回调**，所以提交必须靠定时器，
     *    不能"等下一个事件来了再判"（那样永远等不到）。
     */
    private fun schedule() {
        val w = want()
        if (w == inPocket) {
            pendingWant = null
            h.removeCallbacks(commitTask)
            return
        }
        if (pendingWant == w) return   // 同一个候选已经在计时
        pendingWant = w
        h.removeCallbacks(commitTask)
        h.postDelayed(commitTask, STABLE_MS)
    }

    private fun commit() {
        val w = pendingWant ?: return
        pendingWant = null
        // 提交前再确认一次（稳定期内可能已经变回去了）
        if (want() != w || w == inPocket) return
        inPocket = w
        lastFlipAt = System.currentTimeMillis()
        AppLog.add(
            "[口袋遮挡] " + (if (w) ">>> 进入遮挡（口径：阈值整体下移 " + offsetDb() + "dB）"
            else "<<< 遮挡解除（阈值还原）") + "｜" + stateLabel()
        )
        try { onFlip?.invoke(w) } catch (_: Throwable) {}
    }
}
