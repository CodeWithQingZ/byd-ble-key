package com.qinl.car.pub

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * ★★★ 3.15.85（用户 2026-10-12：「参考咚咚钥匙的过滤，非常稳定」）：**RSSI 净化 + 自适应迟滞判定核**。
 *
 * 逐条移植自参考 App「咚咚钥匙」(`com.pangpang.dongdong_key`, 2.0.3-double-rssi-test) 的
 * `feature/auto/AutoProximityForegroundService` 判定引擎 —— 它把「离车多远」做得稳，
 * 靠的就是下面三件事，而我们此前只有「中位窗 + 连续确认」，缺这两层：
 *
 *  ① **线性回归外推**（`computeRegressionPrediction`）：取最近 N 点做最小二乘，
 *     外推到**当前时刻**的 RSSI —— 补偿采集延迟，走动中也能拿到「此刻真实距离」，
 *     而不是「一秒前那批样本的中位」。
 *  ② **连续野值阻尼**（`onGattRssiSample`）：实测值与回归预测值相差超过 [outlierDb] 门限
 *     判为野值，用**降低的 alpha** 平滑（越连续越小）；连续达 [maxReject] 次后
 *     **强制接受并清空窗口**——防「真实突变（人突然快步走开）被一直当噪声压住」。
 *  ③ **自适应迟滞偏移**（`onWeakBoundaryHysteresisAfterSuccess` / `decayDynamicOffset`）：
 *     每次「弱边界」成功动作后，按 generation 步进调整一个偏移量（夹在 ±[offsetMax]），
 *     再每隔 [decaySec] 秒衰减 1dB 直至归零 —— 停车位置/环境变化时自动重新标定阈值。
 *
 * 线程模型：**非线程安全**，调用方固定在同一个线程（本工程 = BleScanService 的主循环 handler）。
 */
class ProximityRssiFilter {

    data class Point(val t: Long, val dbm: Int)

    private val window = ArrayDeque<Point>()
    private var ema: Double? = null
    private var rejections = 0

    /**
     * 自适应迟滞偏移（dB）：判定阈值 = 用户设阈值 **+ 本偏移**。
     *  · > 0（上锁成功后累积）⇒ 阈值抬高 ⇒ 更难判「近」（防止刚锁又解锁）；
     *  · < 0（解锁成功后累积）⇒ 阈值压低 ⇒ 更难判「远」（防止刚解锁又锁车）。
     */
    var offsetDbm: Int = 0
        private set

    private var hystGen = 0
    private var decayAccum = 0.0
    private var lastFeedAt = 0L

    // ── 参数（每轮现读 ⇒ 高级设置改完下一轮即生效）────────────────────────
    private fun alpha(): Double = AdvancedConfig.double("prox.emaAlpha").coerceIn(0.02, 1.0)
    private fun regWindow(): Int = AdvancedConfig.int("prox.regWindow").coerceAtLeast(3)
    private fun outlierDb(): Int = AdvancedConfig.int("prox.outlierDb").coerceAtLeast(0)
    private fun maxReject(): Int = AdvancedConfig.int("prox.maxReject").coerceAtLeast(1)
    private fun offsetMax(): Int = AdvancedConfig.int("prox.hystOffsetMax").coerceAtLeast(0)
    private fun decaySec(): Int = AdvancedConfig.int("prox.hystDecaySec").coerceAtLeast(1)

    /** 净化后的判定值（EMA 取整）；无样本时 null。 */
    fun value(): Int? = ema?.roundToInt()

    fun hasValue(): Boolean = ema != null

    fun debug(): String =
        "EMA=${ema?.roundToInt() ?: "—"}/窗口${window.size}/野值连$rejections/偏移$offsetDbm"

    /** 全清（失联 / 服务重建 / 换信号源时调用）。 */
    fun reset() {
        window.clear()
        ema = null
        rejections = 0
        lastFeedAt = 0L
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
                return ema!!.roundToInt()
            }
            // 降 alpha 阻尼：连续第 n 次野值用 n×0.024，夹在 [0.02, alpha]
            a = (rejections * 0.024).coerceIn(0.02, alpha())
        } else {
            rejections = 0
        }
        val cur = ema
        ema = if (cur == null) raw.toDouble() else cur + a * (raw - cur)
        return ema!!.roundToInt()
    }

    /**
     * 最近 [w] 点（最多 [w] 个）最小二乘线性回归，**外推到 [now]** 的预测值。
     * 点数 < 3 或斜率退化 ⇒ 返回最后一点（咚咚同款兜底）。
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

    /**
     * 「弱边界成功动作」后的自适应迟滞（咚咚 `onWeakBoundaryHysteresisAfterSuccess`）。
     *
     * @param isUnlock true  = 解锁成功（偏移往**负**走 ⇒ 更难再判远/锁车）
     *                 false = 上锁成功（偏移往**正**走 ⇒ 更难再判近/解锁）
     */
    fun onSuccess(isUnlock: Boolean) {
        hystGen++
        val max = offsetMax()
        offsetDbm = if (isUnlock) {
            (offsetDbm - hystGen).coerceIn(-max, max)
        } else {
            (offsetDbm + (hystGen + 5)).coerceIn(-max, max)
        }
        decayAccum = 0.0
    }

    /** 每轮调用一次：偏移按 [decaySec] 秒每周期衰减 1dB，直至归零（咚咚 `decayDynamicOffset`）。 */
    fun decay(elapsedMs: Long) {
        if (offsetDbm == 0) {
            decayAccum = 0.0
            hystGen = 0
            return
        }
        if (elapsedMs <= 0L) return
        decayAccum += elapsedMs.toDouble() / (decaySec() * 1000.0)
        val n = decayAccum.toInt()
        if (n <= 0) return
        decayAccum -= n
        offsetDbm = if (offsetDbm > 0) (offsetDbm - n).coerceAtLeast(0)
        else (offsetDbm + n).coerceAtMost(0)
        if (offsetDbm == 0) {
            hystGen = 0
            decayAccum = 0.0
        }
    }

    companion object {
        /** 采样中断超过这么久 ⇒ 整条链作废（与 BleScanService.TREND_STALE_MS 同量级）。 */
        const val STALE_MS = 5000L
    }
}
