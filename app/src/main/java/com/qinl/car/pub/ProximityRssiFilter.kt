package com.qinl.car.pub

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * ★★★ 3.15.100：**RSSI 净化 + 曲率判定核**。
 *
 * 结构（净化后的值才进判定，抗抖与抗突变）：
 *  ① **线性回归外推**（[regressionPrediction]）：取最近 N 点做最小二乘，
 *     外推到**当前时刻**的 RSSI —— 补偿采集延迟，走动中也能拿到「此刻真实距离」。
 *  ② **连续野值阻尼**（[feed]）：实测值与回归预测值相差超过 [outlierDb] 门限
 *     判为野值，用**降低的 alpha** 平滑；连续达 [maxReject] 次后强制接受并清空窗口。
 *  ③ **二阶曲率**（[curvatureD2] / [curvatureRadius]）：最近 3 个净化样本的**弯折量**
 *     `d2y = v2 - 2*v1 + v0`（直线 = 0，尖峰 = 大）。**两个层次都用它**：
 *       · **净化层**（[feed]）：本点弯折超过 [prox.curvFilterDb] ⇒ 向上一帧回拉（抹平尖峰）；
 *       · **判定层**：穿越边界那一步弯折超过门限 ⇒ 判为突变，拦掉、不自动控车
 *         （见 BleScanService 判定链；走近/走远用**两条独立门限**）。
 *     ★★★ 3.16.x（用户 2026-10-15 定案·判定重写）：**取代 3.15.100 的「一阶斜率」**
 *     （[slopeDps] / [slopeUsable] 已删）。一阶斜率只回答「在变强还是变弱」，管不了
 *     「这一步是不是突变」；二阶差分才直接度量「拐得急不急」。
 *     ⚠ 曲率半径 R=(1+dy²)^1.5/|d2y| **只用于日志展示**，不做判据 —— 在 dB 刻度下它把
 *       越大的尖峰算成越大的 R（分子 dy² 顶上去），方向反了，判据用 |d2y|。
 *  ④ **单步跳变**（[stepDeltaDb]）：相邻两个净化样本的差。一帧跳变超过 [prox.stepJumpDb]
 *     判为突变（野值 / 换面 / 反射），判定侧直接拦，**与采样密度无关**，是拦瞬时误触发的
 *     第一道闸（与 ③ 叠加：|dy| 单步 + |d2y| 弯折 双条件）。
 *     （3.15.100 起 3.15.85 的「自适应迟滞偏移」整体移除——用户定案：与曲率定位重叠。）
 *
 * 线程模型：**非线程安全**，调用方固定在同一个线程（本工程 = BleScanService 的主循环 handler）。
 */
class ProximityRssiFilter {

    data class Point(val t: Long, val dbm: Int)

    private val window = ArrayDeque<Point>()
    private var ema: Double? = null
    private var rejections = 0

    private var lastFeedAt = 0L

    /** ★ 曲率窗（最近几个净化样本，供 [lastTriple] / [curvatureD2] 算二阶差分）。 */
    private val slopeWin = ArrayDeque<Point>()

    /**
     * ★★★ 3.16.21（用户实锤·揣兜/遮挡补偿）：**近期最小值窗**，供解锁方向的
     * 「相对提升量」判据（[recentMinDb]）使用。
     *
     *  为什么另开一条窗、不复用 [slopeWin]：[slopeWin] 有 [SLOPE_WIN_MAX_POINTS]（32）点上限，
     *  密采样（4Hz+）下只覆盖 ~8 秒；而本判据需要十几~几十秒的跨度，才装得下「人从远处
     *  走到车边」的全过程。
     */
    /** ★ 3.16.43：二阶差分只在相邻三点间隔都不超过 [CURV_D2_MAX_GAP_MS] 时才算（见 [pathBend]）。 */

    private val minWin = ArrayDeque<Point>()

    // ── 参数（每轮现读 ⇒ 高级设置改完下一轮即生效）────────────────────────
    private fun alpha(): Double = AdvancedConfig.double("prox.emaAlpha").coerceIn(0.02, 1.0)
    private fun regWindow(): Int = AdvancedConfig.int("prox.regWindow").coerceAtLeast(3)
    private fun outlierDb(): Int = AdvancedConfig.int("prox.outlierDb").coerceAtLeast(0)
    private fun maxReject(): Int = AdvancedConfig.int("prox.maxReject").coerceAtLeast(1)

    /** 净化后的判定值（EMA 取整）；无样本时 null。 */
    fun value(): Int? = ema?.roundToInt()

    /** 全清（失联 / 服务重建 / 换信号源时调用）。 */
    fun reset() {
        window.clear()
        ema = null
        rejections = 0
        lastFeedAt = 0L
        slopeWin.clear()
        minWin.clear()
    }

    /** 只清回归窗与野值计数（保留 EMA）——「强制接受」后重开窗口用。 */
    private fun resetWindow() {
        window.clear()
        rejections = 0
    }

    /**
     * 喂一个**有效域内**的样本，返回净化后的判定值（EMA 取整）。
     *
     * @param now 采样时刻（ms）
     * @param raw 原始 RSSI（调用方须已判有效：`-127..-1`）
     */
    fun feed(now: Long, raw: Int): Int {
        // 采样中断过久 ⇒ 整条链作废重来（否则拿几十秒前的旧窗外推 = 误判）
        if (lastFeedAt > 0L && now - lastFeedAt > STALE_MS) reset()
        lastFeedAt = now

        val w = regWindow()
        window.addLast(Point(now, raw))
        while (window.size > w + 1) window.removeFirst()

        val pred = regressionPrediction(now, w)
        var a = alpha()
        if (pred != null && abs(raw - pred) > outlierDb()) {
            rejections++
            if (rejections >= maxReject()) {
                // 连续野值达上限 ⇒ 强制接受并清窗（真实突变不能被一直压住）
                resetWindow()
                val cur0 = ema
                ema = if (cur0 == null) raw.toDouble() else cur0 + alpha() * (raw - cur0)
                val v0 = ema!!.roundToInt()
                // ★ 3.15.103 修：强制接受这一帧此前**没进斜率窗**（早退漏调）⇒ 曲率看不到突变帧。
                slopeFeed(now, v0)
                minFeed(now, v0)          // ★ 3.16.21：最小值窗同样不能漏喂（早退路径）
                return v0
            }
            // 降 alpha 阻尼：连续第 n 次野值用 n×0.024，夹在 [0.02, alpha]
            a = (rejections * 0.024).coerceIn(0.02, alpha())
        } else {
            rejections = 0
        }
        val cur = ema
        ema = if (cur == null) raw.toDouble() else cur + a * (raw - cur)
        var v = ema!!.roundToInt()
        // ★★★ 3.16.x（用户定案「曲率加在示波器过滤上」）：**曲率并入净化层**。
        //   新点 v 与已输出的前两点 (v1, v0) 构成的弯折 d2y = v - 2*v1 + v0 超过
        //   [prox.curvFilterDb] ⇒ 判为急拐（突变），把这一步向 v1 回拉（只保留 CURV_PULL
        //   比例的越界步长）⇒ 曲线本身被抹平，示波器上不再出现尖峰。
        //   ⚠ 与判定层的「平滑穿越准入」是两个层次：这里是**改波形**（净化），
        //     那边是**判动作**（解锁/锁车）。先滤平，再判；两处门限独立可调。
        //   ⚠ 只在常规路径做，「连续野值强制接受」那条早退路径**不做** —— 那正是
        //     「确认是真突变」的时刻，不该再压。
        /* ★★★ 3.20.71（用户 2026-10-30「曲率设置默认关 … 不判断曲率」）：
           `prox.curvEnable` 关（默认）⇒ 这一层也不抹平尖端 —— 曲率关必须**整条链都不起作用**，
           否则「关掉了曲率」但波形还被曲率回拉着，属于暗地里生效。 */
        if (slopeWin.size >= 2 && AdvancedConfig.bool("prox.curvEnable")) {
            val v1 = slopeWin.last().dbm
            val v0 = slopeWin[slopeWin.size - 2].dbm
            val d2 = v - 2 * v1 + v0
            val guard = AdvancedConfig.int("prox.curvFilterDb").coerceAtLeast(1)
            if (abs(d2) > guard) {
                ema = v1 + (v - v1) * CURV_PULL
                v = ema!!.roundToInt()
            }
        }
        slopeFeed(now, v)
        minFeed(now, v)               // ★ 3.16.21：喂近期最小值窗（供「相对提升量」判据）
        return v
    }

    /** 净化样本进曲率窗（剔帧龄过大的），供 [lastTriple] 取最近 3 点。 */
    private fun slopeFeed(now: Long, v: Int) {
        slopeWin.addLast(Point(now, v))
        while (slopeWin.size > SLOPE_WIN_MAX_POINTS) slopeWin.removeFirst()
        val cutoff = now - SLOPE_WIN_MS
        while (true) {
            val h = slopeWin.firstOrNull() ?: break
            if (h.t >= cutoff) break
            slopeWin.removeFirst()
        }
    }

    /**
     * ★★★ 3.16.21（用户实锤·揣兜 / 遮挡补偿）：净化样本进**近期最小值窗**。
     *  与 [slopeFeed] 同为「喂了才准」——两条出口（常规路径 / 连续野值强制接受早退）都要调。
     *  裁剪 = 时间窗 [MIN_WIN_MS] + 点数上限 [MIN_WIN_MAX_POINTS]，双保险。
     */
    private fun minFeed(now: Long, v: Int) {
        minWin.addLast(Point(now, v))
        while (minWin.size > MIN_WIN_MAX_POINTS) minWin.removeFirst()
        val cutoff = now - MIN_WIN_MS
        while (true) {
            val h = minWin.firstOrNull() ?: break
            if (h.t >= cutoff) break
            minWin.removeFirst()
        }
    }

    /**
     * ★★★ 3.16.21 / 3.16.22（用户实锤）：最近 [windowMs] 内的**最低净化值**，供解锁方向的
     * 「趋势解锁」判据使用（判定侧算 `judged - recentMinDb(趋势跨度)`）。
     *
     *  用途：手机揣兜 / 被身体遮挡时，**同一物理位置**的 RSSI 会整体下移 10~15dB
     *  （用户实测：手拿到车边 -63dBm、揣兜只有 -73~-78dBm）—— 绝对阈值判定会「罚站」；
     *  而「这段时间里信号提升了多少」**不受整体偏移影响**。
     *
     *  ⚠ Android **没有**公开的「是否在口袋里」API，距离 / 光线传感器只能做辅助且精度有限；
     *    本方法给的是**纯信号侧**判据：零额外权限、零额外耗电、息屏照常工作。
     *  ⚠ 本方法**只在「趋势解锁」开关打开时**被调用（[BleRuntime.nearTrend]）；
     *    开关关闭时判定完全走老路（绝对阈值），本窗只是白白维护、不参与任何决策。
     *
     *  @param windowMs 回看窗口 = 界面上那个「**趋势跨度**」（默认 10 秒，用户可改 5~300 秒）
     *  @return 窗口内最低净化值；窗内无样本 ⇒ null（判定侧据此「不启用」本判据）。
     */
    fun recentMinDb(windowMs: Long = 10000L): Int? {
        if (minWin.isEmpty()) return null
        val cutoff = lastFeedAt - windowMs
        var m: Int? = null
        for (p in minWin) {
            if (p.t < cutoff) continue
            if (m == null || p.dbm < m) m = p.dbm
        }
        return m
    }

    /**
     * ★★★ 3.16.33（用户定案·区间曲率）：**绕路比** R = L / D。
     *
     *  - L = 窗内相邻净化样本之差的绝对值之和（信号实际走过的「路程」）
     *  - D = 末值 − 窗内最低值（净提升）
     *  - R ≈ 1 ⇒ 一条直坡（真在走近）；R 很大 ⇒ 来回折返（站定漂移）。
     *  - 另返回 [Bend.maxD2]（窗内最大二阶差分尖峰）与 [Bend.maxGapMs]（窗内最大采样空档），
     *    供判定侧拦「掏出手机式台阶跳变」与「扫描空窗后的第一窗」。
     *
     *  ⚠ 本量**不含任何 dB 幅度门槛** —— 不问「涨了多少」，只问「形状直不直、有没有还在涨」。
     *    跑着靠近还是挪着靠近，R 都 ≈ 1，速度彻底无关。
     *
     *  @param windowMs 回看窗口 = 界面上的「趋势跨度」。
     *  @return 窗内样本 < 3 ⇒ null（判定侧据此不启用）。
     */
    data class Bend(
        val n: Int,          // 窗内样本数
        val base: Int,       // 窗内最低值（比较基准）
        val D: Int,          // 净提升 = 末值 − base
        val L: Int,          // 路程 = Σ|相邻差|
        val maxD2: Int,      // 窗内最大 |二阶差分|（曲率尖峰）
        val maxGapMs: Long,  // 窗内相邻样本最大间隔（空档）
        /* ★★★ 3.16.43（用户 2026-10-18）：「3 让曲率变成真正的曲率 —— 拦截突变，
           也不能让太平缓的作为信号」。
           一阶斜率（dB/秒，最小二乘）。**这是区分「平线」和「坡」的唯一量** ——
           二阶差分对「平线」和「匀速直坡」都是 0，永远分不开（这正是 3.16.42 之前
           「平线上 2dB 抖动被判成走近」的根因）。曲率区间 = 用本值卡上下限。 */
        val slope: Double
    ) {
        /** 绕路比 R = L/D；D≤0 时无意义（判定侧先用 D>0 拦）。 */
        val R: Double get() = if (D > 0) L.toDouble() / D else Double.MAX_VALUE
    }

    fun pathBend(windowMs: Long = 10000L): Bend? {
        if (minWin.isEmpty()) return null
        val cutoff = lastFeedAt - windowMs
        val pts = minWin.filter { it.t >= cutoff }
        if (pts.size < 3) return null
        var base = pts[0].dbm
        var L = 0
        var maxD2 = 0
        var maxGap = 0L
        for (i in pts.indices) {
            if (pts[i].dbm < base) base = pts[i].dbm
            if (i > 0) {
                L += abs(pts[i].dbm - pts[i - 1].dbm)
                val gap = pts[i].t - pts[i - 1].t
                if (gap > maxGap) maxGap = gap
            }
            /* ★ 3.16.43：二阶差分只在**相邻三点时间连续**时才算。
               实测（甘0000000 15:40）常连探针约 4 秒才一个点，17 秒视窗仅 4 点 ——
               此时"相邻三点"横跨 8 秒，算出来的不是曲率、是两段无关落差的混合。
               稀疏样本下的突变改由 [slope] 上限拦（见 BleScanService 曲率区间）。 */
            if (i >= 2 &&
                pts[i].t - pts[i - 1].t <= CURV_D2_MAX_GAP_MS &&
                pts[i - 1].t - pts[i - 2].t <= CURV_D2_MAX_GAP_MS
            ) {
                val d2 = pts[i].dbm - 2 * pts[i - 1].dbm + pts[i - 2].dbm
                if (abs(d2) > maxD2) maxD2 = abs(d2)
            }
        }
        return Bend(pts.size, base, pts.last().dbm - base, L, maxD2, maxGap, leastSlope(pts))
    }

    /**
     * 最小二乘斜率（dB/秒）。
     *
     * 为什么不用「末值−首值 ÷ 时间」：单个点的噪声会直接变成斜率误差（±2dB 噪声 / 5 秒
     * = 0.4dB/s 的假坡度，足以跨过判据下限）。回归把窗内所有点都用上，对噪声不敏感。
     * 时间跨度 < 1 秒 ⇒ 返回 0（样本太挤，斜率没有意义）。
     */
    private fun leastSlope(pts: List<Point>): Double {
        val n = pts.size
        if (n < 2) return 0.0
        val t0 = pts[0].t
        var sx = 0.0; var sy = 0.0
        for (p in pts) { sx += (p.t - t0) / 1000.0; sy += p.dbm }
        val mx = sx / n; val my = sy / n
        var sxy = 0.0; var sxx = 0.0
        for (p in pts) {
            val x = (p.t - t0) / 1000.0
            sxy += (x - mx) * (p.dbm - my)
            sxx += (x - mx) * (x - mx)
        }
        if (sxx < 0.25) return 0.0
        return sxy / sxx
    }

    /**
     * ★ 3.16.x：最近 3 个净化样本，供判定侧做「**平滑穿越**」准入。
     *  返回 (v2, v1, v0)：v2 = 最近一帧、v1 = 上一帧、v0 = 上上帧。样本 <3 ⇒ null。
     *
     *  派生量（判定侧自算）：
     *    dy  = v2 - v1             最近一步跨步（dB）——「跳变」用它
     *    d2y = v2 - 2*v1 + v0      二阶差分（dB）——「弯折 / 突变」用它
     *
     *  ⚠ 二阶差分需 3 个真实帧；纯广播 30s 一帧 ⇒ 服务刚起 / 失联恢复后头两帧（≈60s）
     *    返回 null，判定侧降级为只看单步跳变。
     */
    fun lastTriple(): Triple<Int, Int, Int>? {
        if (slopeWin.size < 3) return null
        val n = slopeWin.size
        return Triple(slopeWin[n - 1].dbm, slopeWin[n - 2].dbm, slopeWin[n - 3].dbm)
    }

    /**
     * ★ 3.16.x：**二阶差分**（弯折量）`d2y = v2 - 2*v1 + v0`。
     *  直线 = 0（最平滑）；尖峰 / 突跳 = 大。判定侧用它拦「不平滑的穿越」。样本 <3 ⇒ null。
     */
    fun curvatureD2(): Int? {
        val t = lastTriple() ?: return null
        return t.first - 2 * t.second + t.third
    }

    /**
     * ★ 3.16.x：曲率半径（以点索引为 x）`R = (1+dy²)^1.5 / |d2y|`；直线（|d2y|→0）返回
     *  [Double.MAX_VALUE]；样本 <3 ⇒ null。
     *
     *  ⚠ **仅用于日志展示，不做判据**：该公式在 dB 刻度下方向反直觉 —— 尖峰越大 dy 越大，
     *    分子 `(1+dy²)^1.5` 把 R 顶得越大。真值算例：尖峰 (dy=34, d2y=32) → R≈1230，
     *    而平滑加速段 (dy=6, d2y=-2) → R≈112 ⇒「R ≥ 门槛算平滑」会放过尖峰、拦掉平滑段。
     *    判定用 [curvatureD2] 的绝对值。
     */
    fun curvatureRadius(): Double? {
        val t = lastTriple() ?: return null
        val dy = (t.first - t.second).toDouble()
        val d2y = t.first - 2 * t.second + t.third
        val den = abs(d2y).toDouble()
        if (den < 1e-6) return Double.MAX_VALUE
        return Math.pow(1.0 + dy * dy, 1.5) / den
    }

    /** ★ 3.16.x：上一帧净化值（倒数第 2 个样本）。样本 <2 ⇒ null（判定侧据此判「有没有可比的上一帧」）。 */
    fun prevValue(): Int? = if (slopeWin.size < 2) null else slopeWin[slopeWin.size - 2].dbm

    /**
     * ★ 3.15.103：最近两个净化样本的差（dB，正 = 这一帧比上一帧强）。
     *  样本 <2 时返回 0。判定侧用它拦「一帧跳变过大」的突变（与采样密度无关）。
     */
    fun stepDeltaDb(): Int {
        if (slopeWin.size < 2) return 0
        return slopeWin.last().dbm - slopeWin[slopeWin.size - 2].dbm
    }

    /**
     * 最近 [w] 点（最多 [w] 个）最小二乘线性回归，**外推到 [now]** 的预测值。
     * 点数 < 3 或斜率退化 ⇒ 返回最后一点兜底。
     *
     * ⚠ 热路径：直接迭代 [window]（最多 w+1 个点），跳过最旧的多余点，
     *   不再 `toList().takeLast(w)` 每轮分配两次 List。
     */
    private fun regressionPrediction(now: Long, w: Int): Int? {
        if (window.isEmpty()) return null
        if (window.size < 3) return window.last().dbm
        var skip = if (window.size > w) window.size - w else 0
        var t0 = 0.0
        var n = 0
        var sx = 0.0; var sy = 0.0; var sxy = 0.0; var sxx = 0.0
        for (p in window) {
            if (skip > 0) { skip--; continue }
            if (n == 0) t0 = p.t.toDouble()
            val x = p.t - t0
            val y = p.dbm.toDouble()
            sx += x; sy += y; sxy += x * y; sxx += x * x
            n++
        }
        if (n < 3) return window.last().dbm
        val dn = n.toDouble()
        val den = dn * sxx - sx * sx
        if (abs(den) < 1e-9) return window.last().dbm
        val slope = (dn * sxy - sx * sy) / den
        val intercept = (sy - slope * sx) / dn
        val pred = slope * (now - t0) + intercept
        return pred.roundToInt().coerceIn(-120, 0)
    }

    companion object {
        /**
         * ★ 3.16.43：二阶差分（弯折）只在**相邻三点间隔都不超过**本值时才算。
         *  稀疏采样（甘0000000 实测约 4s 一点）时，5 秒窗里凑出的三点可能横跨 10 秒，
         *  直接用二阶差分会把「时间尺度不同」的两段拼在一起算，单位失真 ⇒ 弯折虚高/虚低。
         *  超过本值就跳过该点，弯折宁缺勿滥（缺了由坡度闸兜）。
         */
        private const val CURV_D2_MAX_GAP_MS = 1_500L

        /**
         * 采样中断超过这么久 ⇒ 整条链作废重来。
         * ★ 3.15.108 修（罚站实锤）：旧值 90s 从来 trigger 不了 —— GATT 控车后车机静默
         *   实测 53s（13:09:07 锁车 → 13:10:00 才来帧），53 < 90 ⇒ judged 被锚在 53s 前的
         *   旧值上，新帧 -41dBm 要吃野值阻尼好几帧才爬得到阈值（人就在车边却判 FAR）。
         *   且 feed 只吃新鲜样本（advFallbackMs 默认 45s），帧间隔 >40s 意味着至少丢了
         *   一整帧 ⇒ 旧 EMA / 回归窗 / 野值计数对「现在」没有参考价值。
         * 新值 = 40s：正常广播间隔（实测 30/32s）不触发；>40s 判定为断流，
         *   下一帧直接以新样本为基准（reset），恢复从「好几帧」压到「一帧」。
         * ⚠ 偶发的 54s 超长间隔也会 reset ⇒ judged==raw 几帧 —— 那正是断流恢复想要的行为，
         *   瞬时野值由后续的曲率 / 跳变闸拦截，不进判定放行面。
         */
        const val STALE_MS = 40000L

        /**
         * 曲率窗口时长：帧龄超过它的净化样本不再保留。[lastTriple] 只取最近 3 点，
         * 本窗只影响「历史能追多远」—— 360s 足够覆盖正常广播间隔（实测 30/32s）下的连续帧。
         * ⚠ 断流 > [STALE_MS] 时 [reset] 整条清空 ⇒ 不会跨断流拿几十秒前的旧点算差分。
         */
        const val SLOPE_WIN_MS = 360000L

        /** 曲率窗最多保留的样本数（密采样时防 List 无限增长）；只取尾部 3 点，留足冗余。 */
        const val SLOPE_WIN_MAX_POINTS = 32

        /**
         * ★★★ 3.16.21 / 3.16.22：**近期最小值窗**的保留时长（窗里最多装这么久的历史样本）。
         *
         *  ⚠ 它 **≠ 判定用的「趋势跨度」** —— 趋势跨度是用户在界面上自定义的
         *  （`BleRuntime.nearTrendWinMs`，5~300 秒），作为 `windowMs` 传进 [recentMinDb]。
         *  本常量只是**窗容量上限**，必须 ≥ 跨度上限（300s），否则用户把跨度调大后
         *  取不到那么久的历史、判据形同虚设。这里取 5 分钟 = 跨度上限。
         *  ⚠ 断流超 [STALE_MS] 会 [reset] 整条链（含本窗），不会跨断流拿几分钟前的旧点算提升量。
         */
        const val MIN_WIN_MS = 300000L

        /**
         * ★ 3.16.21 / 3.16.22：近期最小值窗的点数上限（密采样下防 ArrayDeque 无限增长）。
         *  2048 点 @ 4Hz ≈ 512 秒 > [MIN_WIN_MS]（300s），正常采样率下不会成为实际约束。
         *  最坏内存 ≈ 2048 × 24B ≈ 50KB，可忽略。
         */
        const val MIN_WIN_MAX_POINTS = 2048

        /**
         * ★ 3.16.x：净化层「急拐回拉」比例。新点弯折超过 [prox.curvFilterDb] 时，
         * 这一步只保留这么多比例的越界步长（其余回拉到上一帧）⇒ 抑制尖峰。
         * 0.35 = 保留 35% 的跳变，压低 65%。
         */
        const val CURV_PULL = 0.35
    }
}
