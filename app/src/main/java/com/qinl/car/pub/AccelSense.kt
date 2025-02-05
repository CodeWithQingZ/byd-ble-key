package com.qinl.car.pub

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * ★★★ 3.23.43（用户 2026-11-14）：「持续的加速度 也能判断呀」+「每条判断显示出来
 *   用户按你的意思去测试 让用户自己选正确和错误」
 *
 * ## 它只负责测，不负责判
 *   加速度是这套车内外判据里**唯一能直接看到「人做了什么动作」**的信号：
 *     · 上车 ⇒ 坐下：|a| 相对重力有一个 0.5~1.5 秒的脉冲，之后彻底静止
 *     · 下车 ⇒ 起身 + 跨步 + 步态：1.2~2.5 Hz 的周期性波动，持续数秒
 *     · 开门拿东西 ⇒ 短促前倾，没有位移、没有坐下、没有步态
 *   磁力被手机自身位置变化淹没（车内 146 / 车外 140，差 6 μT，而手持挪动就是几十），
 *   气压只反映门这个动作、反映不了人。所以判据重心必须落在加速度上。
 *
 * ## 为什么用 SENSOR_DELAY_UI（约 16 Hz）
 *   坐下脉冲持续 0.5 秒以上、步态周期 0.4~0.9 秒 —— 16 Hz 每周期能采到 7~14 个点，
 *   足够算过零率和峰值；再高只是白耗电。工程里磁力计用的也是这一档。
 *
 * ## 权限
 *   [Sensor.TYPE_ACCELEROMETER] 与 [Sensor.TYPE_PRESSURE] 都**不需要**任何运行时权限
 *   （和 PocketSense 用的距离/照度一样）。计步那套才要 ACTIVITY_RECOGNITION，见 [MotionGate]。
 *
 * ## 判据阈值是**初值，不是结论**
 *   下面的 2.0 m/s² / 0.55 / 1.1~2.8 Hz 全部是拍出来的量级，靠 3.23.43 的标注面板
 *   跑二十组现场数据再定。在此之前它们只用于「显示」，不接任何控车行为。
 */
object AccelSense {

    /** 环形缓冲长度：256 帧 @16Hz ≈ 16 秒。
     *  ★ 3.23.44：从 128 加到 256 —— 现场出现过 12 秒的窗口（diag-20261114-120249
     *  11:52:24 那次），8 秒缓冲会把窗口前半段直接截掉。 */
    private const val WIN = 256

    private const val G = 9.80665f

    private var sm: SensorManager? = null
    private var accSensor: Sensor? = null
    private var prsSensor: Sensor? = null
    private var grvSensor: Sensor? = null
    private var listening = false

    /* 重力方向（设备坐标系）。TYPE_GRAVITY 由系统融合给出；没有就用加速度慢速 EMA 估。 */
    @Volatile private var gX = 0f
    @Volatile private var gY = 0f
    @Volatile private var gZ = 9.80665f
    @Volatile var hasGravitySensor = false

    @Volatile var hasAccel = false
    @Volatile var hasPressure = false
    /** 采样是否在跑 —— 与 [hasAccel] 分开：关掉时界面上不能报「本机没有加速度计」。 */
    @Volatile var isOn = false
    @Volatile var lastAt = 0L
    /** 当前帧的 ||a| − g|，单位 m/s²。静置时接近 0。 */
    @Volatile var dev = 0f
    @Volatile var pressureHpa = 0f
    @Volatile var pressureAt = 0L

    private val dBuf = FloatArray(WIN)

    /**
     * 带符号的**垂直**加速度（m/s²），正 = 向上、负 = 向下。
     *
     * ★★★ 3.23.44（diag-20261114-120249 实证）：16 个窗口里 10 个「坐下=内 且 步态=外」，
     *   两条判据同时给出相反结论。根因是 `dev = |a| - g` **把方向扔了**：
     *     坐下 ⇒ 垂直加速度 −2.0 m/s²
     *     站起 ⇒ 垂直加速度 +2.0 m/s²
     *   取模之后两个都是 +2.0，物理上不可分。
     *   现在把加速度投影到重力轴：
     *     vert = (a · ĝ) − |g|
     *   静止恒为 0；坐下先负后正；站起先正后负。
     */
    private val vBuf = FloatArray(WIN)
    private val tBuf = LongArray(WIN)

    /* ★ 3.23.43 审计修复：这两个由**传感器线程**写、由 WebBridge 线程读，
       不加 @Volatile 时读线程可能永远看不到新值（表现为面板一直显示 0.00，
       而传感器其实在跑）。 */
    @Volatile private var head = 0
    @Volatile private var n = 0

    private val listener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        override fun onSensorChanged(e: SensorEvent?) {
            val ev = e ?: return
            when (ev.sensor.type) {
                Sensor.TYPE_GRAVITY -> {
                    gX = ev.values[0]
                    gY = ev.values[1]
                    gZ = ev.values[2]
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    val x = ev.values[0]
                    val y = ev.values[1]
                    val z = ev.values[2]
                    val m = sqrt(x * x + y * y + z * z)
                    dev = abs(m - G)
                    /* 没有重力传感器时，用加速度自身慢速逼近当重力（低通），
                       只影响"带符号"的精度，不影响模长那一路。 */
                    if (!hasGravitySensor) {
                        val a = 0.05f
                        gX += a * (x - gX)
                        gY += a * (y - gY)
                        gZ += a * (z - gZ)
                    }
                    val gm = sqrt(gX * gX + gY * gY + gZ * gZ)
                    val vert = if (gm > 1f) (x * gX + y * gY + z * gZ) / gm - gm else 0f
                    vertNow = vert
                    lastAt = SystemClock.elapsedRealtime()
                    dBuf[head] = dev
                    vBuf[head] = vert
                    tBuf[head] = lastAt
                    head = (head + 1) % WIN
                    if (n < WIN) n++
                }
                Sensor.TYPE_PRESSURE -> {
                    pressureHpa = ev.values[0]
                    pressureAt = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    fun start(ctx: Context): String {
        if (listening) return "已在采样"
        val m = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return "没有传感器服务"
        sm = m
        accSensor = try { m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } catch (_: Throwable) { null }
        prsSensor = try { m.getDefaultSensor(Sensor.TYPE_PRESSURE) } catch (_: Throwable) { null }
        grvSensor = try { m.getDefaultSensor(Sensor.TYPE_GRAVITY) } catch (_: Throwable) { null }
        hasAccel = accSensor != null
        hasPressure = prsSensor != null
        hasGravitySensor = grvSensor != null
        if (accSensor == null) return "本机没有加速度计"
        return try {
            m.registerListener(listener, accSensor, SensorManager.SENSOR_DELAY_UI)
            grvSensor?.let { m.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
            prsSensor?.let { m.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
            listening = true
            isOn = true
            head = 0
            n = 0
            "已开始" + (if (hasPressure) "（含气压）" else "（无气压计）") +
                (if (hasGravitySensor) "（重力轴=系统）" else "（重力轴=EMA 估算）")
        } catch (t: Throwable) {
            "启动失败：" + (t.message ?: t.javaClass.simpleName)
        }
    }

    fun stop() {
        if (!listening) return
        try { sm?.unregisterListener(listener) } catch (_: Throwable) {}
        listening = false
        isOn = false
        hasAccel = false
        hasPressure = false
        n = 0
        head = 0
    }

    fun isRunning(): Boolean = listening

    /** 缓冲里实际有多少帧（上限 [WIN]）。 */
    fun sampleCount(): Int = n

    // ───────────────────────── 特征 ─────────────────────────

    /** 只遍历最近 [ageMs] 内的样本；样本不足或没有返回 null。 */
    private inline fun <T> each(ageMs: Long, fn: (Float) -> T): List<T> {
        val c = n
        if (c == 0) return emptyList()
        val h = head
        val now = SystemClock.elapsedRealtime()
        val out = ArrayList<T>(c)
        var i = h - 1
        var k = 0
        while (k < c) {
            if (i < 0) i = WIN - 1
            if (now - tBuf[i] <= ageMs) out.add(fn(dBuf[i])) else break
            i--
            k++
        }
        return out
    }

    /** 最近 [ageMs] 内 ||a|−g| 的峰值。 */
    fun peak(ageMs: Long): Float {
        var mx = 0f
        val c = n
        val h = head
        val now = SystemClock.elapsedRealtime()
        var i = h - 1
        var k = 0
        while (k < c) {
            if (i < 0) i = WIN - 1
            if (now - tBuf[i] > ageMs) break
            if (dBuf[i] > mx) mx = dBuf[i]
            i--
            k++
        }
        return mx
    }

    /** 最近 [ageMs] 内的方差。静置应 < 0.1。 */
    fun variance(ageMs: Long): Float {
        val v = each(ageMs) { it }
        if (v.size < 4) return 0f
        var sum = 0f
        for (x in v) sum += x
        val mean = sum / v.size
        var s2 = 0f
        for (x in v) {
            val d = x - mean
            s2 += d * d
        }
        return s2 / v.size
    }

    /** 最近 [ageMs] 内的 RMS。步态时明显抬起来，静置接近 0。 */
    fun rms(ageMs: Long): Float {
        val v = each(ageMs) { it }
        if (v.isEmpty()) return 0f
        var s = 0f
        for (x in v) s += x * x
        return sqrt(s / v.size)
    }

    /**
     * 最近 [ageMs] 内的过零率换算成的等效频率（Hz）。
     *
     * 只做「讯号穿过均值」的简单计数：步态 1.2~2.5 Hz ⇒ 3 秒内约 7~15 次穿越。
     * 不做 FFT —— 判定只看是不是落在这个区间，够用。
     */
    fun zcr(ageMs: Long): Float {
        val c = n
        if (c < 8) return 0f
        val h = head
        val now = SystemClock.elapsedRealtime()
        val vals = FloatArray(c)
        var i = h - 1
        var k = 0
        var m = 0
        var newest = 0L
        var oldest = 0L
        while (k < c) {
            if (i < 0) i = WIN - 1
            if (now - tBuf[i] > ageMs) break
            vals[m] = dBuf[i]
            if (m == 0) newest = tBuf[i]
            oldest = tBuf[i]
            m++
            i--
            k++
        }
        if (m < 8) return 0f
        /* ★ 3.23.43 审计修复：原来写 `spanSec = 样本数 / 16f` —— 那是**假设**采样率
           恰好 16Hz。SENSOR_DELAY_UI 在多数机型是 60~66ms（15~16.7Hz），但系统降频、
           省电模式、低端 sensor hub 都可能给到 10Hz，此时频率会算高 60%，
           步态判据直接把「站着晃」判成「在走」。改成用真实时间跨度。 */
        val spanSec = (newest - oldest) / 1000f
        if (spanSec <= 0.3f) return 0f
        var sum = 0f
        for (x in 0 until m) sum += vals[x]
        val mean = sum / m
        var cross = 0
        for (x in 1 until m) {
            if ((vals[x - 1] - mean) * (vals[x] - mean) < 0f) cross++
        }
        // 一次完整周期含两次穿越 ⇒ 频率 = 穿越数 / 2 / 时长
        return cross / 2f / spanSec
    }

    // ───────────────────── 窗口判据（3.23.44 新增） ─────────────────────

    /** 实时带符号垂直加速度（m/s²）。正=向上，负=向下。 */
    @Volatile var vertNow = 0f

    /**
     * 取 [fromElapsed, toElapsed] 这段内的垂直分量极值。
     * @return `[最负值(<=0), 最正值(>=0), 样本数]`；样本不足返回 null。
     */
    fun vertExtremes(fromElapsed: Long, toElapsed: Long): FloatArray? {
        val c = n
        if (c == 0) return null
        val h = head
        var i = h - 1
        var k = 0
        var mn = 0f
        var mx = 0f
        var cnt = 0
        while (k < c) {
            if (i < 0) i = WIN - 1
            val t = tBuf[i]
            if (t < fromElapsed) break
            if (t <= toElapsed) {
                val v = vBuf[i]
                if (v < mn) mn = v
                if (v > mx) mx = v
                cnt++
            }
            i--
            k++
        }
        if (cnt < 8) return null
        return floatArrayOf(mn, mx, cnt.toFloat())
    }

    /**
     * 门开→门关窗口的车内外判定（三态互斥：`in` / `out` / ``）。
     *
     * ## 为什么现在才可能分开
     *   坐下 = 垂直加速度**向下为主**（先负后正，负的那一段幅度更大）；
     *   站起 = **向上为主**（先正后负）。
     *   用带符号的垂直分量，这两个是镜像，不再同形。
     *
     * ## 阈值是初值
     *   1.6 m/s² / 1.3 倍差 —— 靠 3.23.44 的标注重新标定。日志会把
     *   `vert−` / `vert+` 原样打出来，方便直接对着调。
     *
     * @return `in` = 坐下（在车内）；`out` = 站起（在车外）；`` = 判不出
     */
    fun windowJudge(fromElapsed: Long, toElapsed: Long): String {
        if (!hasAccel) return ""
        val e = vertExtremes(fromElapsed, toElapsed) ?: return ""
        val neg = e[0]          // 最负（往下）
        val pos = e[1]          // 最正（往上）
        val down = -neg         // 向下的幅度
        val up = pos            // 向上的幅度
        return when {
            down >= 1.6f && down > up * 1.3f -> "in"
            up >= 1.6f && up > down * 1.3f -> "out"
            else -> ""
        }
    }

    // ───────────────────────── 两个证据量（不参与统计） ─────────────────────────

    /**
     * 坐下特征 ⇒ 判在车内。
     *
     * 条件：最近 3 秒出现过 ≥ 2.0 m/s² 的偏离（坐下的那一下），且最近 1 秒已经稳住
     * （方差 ≤ 0.55）—— 只认「动完就静」这个组合，单看峰值会把走路也算进来。
     */
    fun sitJudge(): String {
        if (!hasAccel || n < 30) return ""
        if (SystemClock.elapsedRealtime() - lastAt > 3_000L) return ""
        val pk = peak(3_000L)
        val v1 = variance(1_000L)
        return if (pk >= 2.0f && v1 <= 0.55f) "in" else ""
    }

    /**
     * 步态特征 ⇒ 判在车外。
     *
     * 条件：最近 3 秒等效频率落在 1.1~2.8 Hz，且 RMS ≥ 0.7。
     * 掏手机、翻身这类短促动作没有持续周期性，过零率上不去。
     */
    fun gaitJudge(): String {
        if (!hasAccel || n < 60) return ""
        if (SystemClock.elapsedRealtime() - lastAt > 3_000L) return ""
        val f = zcr(3_000L)
        val r = rms(3_000L)
        return if (f >= 1.1f && f <= 2.8f && r >= 0.7f) "out" else ""
    }
}
