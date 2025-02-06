package com.qinl.car.pub

/**
 * ★★★ 3.24.55（用户 2026-11-20「**你采样都不稳定。你采样的曲线波动那么大。
 *   你加什么判断有什么用**」）：**RSSI 采样栅格** ——
 *   把「来一个样本画一个点」改成「每 500ms 强制出一格，格内取中位数」。
 *
 * ── 为什么必须这么做 ────────────────────────────────────────────
 *  现场示波器（diag-20261120-100735）同一条曲线上：
 *    · 10:05:21~25  一秒十几个点（连接态 16Hz），同一秒内点在 -62~-48 之间垂直散布 14dB；
 *    · 10:05:44~47  五秒只有两个点（连接态掉到 0.4Hz），被拉成一条平线。
 *  「一个点」代表的时间从 60ms 到 2.5 秒不等 —— 横轴是时间、采样时钟却不是。
 *  ⇒ 曲线在时间轴上不可比；斜率(dB/s)、跨步(dB/帧)、EMA 全都在拿不同尺度的量互相比。
 *
 *  同时：单点噪声 ±7dB（BLE 37 个数据信道跳频的多径差异）被**逐点**灌进 EMA，
 *  要压住只能加大平滑系数，一加大就迟钝 —— 这就是「调不出既稳又快」的死结。
 *
 * ── 做法（只做统计，不做判定）────────────────────────────────────
 *  · 每 [GRID_MS] 强制闭合一格，格内**所有原始样本取中位数**；
 *    中位数天然抗散点：7 个样本里 3 个野值都带不跑（均值会被直接拽走）。
 *  · 格内样本数 n 一并带出 —— n 小 ⇒ 这一格不可信（调用方**只画不判**，不做任何动作）。
 *  · 一格一个样本都没有 ⇒ 不产生 Cell ⇒ 调用方画断点（断了就是断了，不留残影）。
 *
 * ── ★★★ 3.24.60 追加：**格内中位数在纯直连下是空转的** ──────────────
 *  现场（diag-20261120-125226）每一个格都是 `n1 低置信`：
 *    · 栅格 500ms 一格，纯直连的 readRemoteRssi 轮询也是 **500ms**
 *      （scan.rssiPollMs 3.22.22 起固定 500）⇒ 平均每格就 1 个样本，
 *      边界漂移时偶尔进 2 个 —— 中位数 = 那个样本本身，**一次都没生效**。
 *    · 用户看到的就是原始信号原样穿过：-23/-45/-36/-30/-40/-29 一路抖 ±11dB。
 *  ⇒ 在「格」之前先过一道 **3 点滑动中位数**（跨样本，不看时间）。
 *    注意「Hampel（偏离窗中位数 > X dB 才替换）」在这里是无效的 —— 第一版就是这么写的，
 *    实测输出与输入一字不差：现场是**双向白噪声**（-27/-29/-28/-24/-27/-28/-30/-29），
 *    不是孤立毛刺，每个新值离 3 点中位数都不超过 3dB，门限永远不触发。
 *    ⇒ 直接取中位数、不设门限：每个输出都是最近 3 个原始样本的中间值。
 *     · 现场序列 -54,-27,-29,-28,-24,-27,-28,-30,-29,-30,-26,-30,-29,-31,-23,-28
 *       输出 -29,-28,-28,-27,-27,-28,-29,-30,-29,-30,-29,-30,-29,-28
 *       —— 跨度 8dB 压到 3dB；
 *     · 延迟只有 1 个样本（500ms）：输出 = 前两帧与新帧的中间值；
 *     · 真实阶跃（人真的走远）第 2 帧就跟上，不压死。
 *
 * ⚠ 本类**不含任何阈值、闸门、冷静期、滞回**。它只回答两个问题：
 *    「这段时间的信号中位数是多少」「这一格拢共几个样本」。
 *
 * 线程模型：非线程安全，调用方固定在判定主循环同一个线程（与 [ProximityRssiFilter] 相同）。
 */
class RssiSampleGrid(private val gridMs: Long = GRID_MS) {

    /**
     * 一个已闭合的栅格。
     *
     * @param t    闭合时刻（ms）—— 作为滤器的采样时刻，格内样本共享这一个时间轴刻度
     * @param dbm  格内样本的**中位数**
     * @param n    格内样本数（置信度：n 越大越可信）
     */
    data class Cell(val t: Long, val dbm: Int, val n: Int)

    private val buf = IntArray(MAX_SAMPLES)
    private var cnt = 0
    private var cellStart = 0L

    /** ★ 3.24.60：最近 2 个**原始**样本（连同新值 = 3 点中位数窗）。
     *  存原始值而不是输出值 —— 中位数本身抗野值，用输出值回填会让窗自我强化、阶跃跟不动。 */
    private val recent = IntArray(2)
    private var recentCnt = 0

    /** 最近一次闭合的格（本轮没闭格时，调用方沿用它的值）。 */
    private var lastCell: Cell? = null

    /** 本格已积累的样本数（诊断用：`格=…/n`）。 */
    fun pendingCount(): Int = cnt

    /** 最近闭合的格；null = 还没闭合过任何一格。 */
    fun lastClosed(): Cell? = lastCell

    /**
     * 喂一个**真实新样本**（调用方须已按 `newFrame` 去重 —— 同一读数重复喂会把中位数和置信度
     * 一起搞假，这正是 3.15.103 修过的那类污染）。
     *
     * @return 刚好闭合的格；未到 [gridMs] ⇒ null（调用方继续用 [lastClosed]）。
     */
    fun push(now: Long, raw: Int): Cell? {
        if (cellStart == 0L) cellStart = now
        val v = median3(raw)
        if (cnt < MAX_SAMPLES) buf[cnt++] = v
        if (now - cellStart < gridMs) return null
        return close(now)
    }

    /**
     * 3 点滑动中位数（★ 3.24.60）：输出 = 最近 3 个**原始**样本的中间值。
     *
     * 不做门限、不做条件替换 —— 就是纯中位数。理由见类注释：
     * 现场是双向白噪声，任何「偏离多少才替换」的门限都会因为偏离量本身很小而永不触发。
     * 头两个样本窗未满 ⇒ 直通（没有第三个数可比较）。
     */
    private fun median3(raw: Int): Int {
        if (recentCnt == 0) {
            recent[0] = raw
            recentCnt = 1
            return raw
        }
        if (recentCnt == 1) {
            recent[1] = raw
            recentCnt = 2
            return raw
        }
        val out = medianOf3(recent[0], recent[1], raw)
        recent[0] = recent[1]
        recent[1] = raw
        return out
    }

    private fun medianOf3(x: Int, y: Int, z: Int): Int = when {
        x >= y -> if (y >= z) y else if (x >= z) z else x
        else -> if (x >= z) x else if (y >= z) z else y
    }

    /** 强制闭合（停采 / 换源 / 服务重建前收尾）。格内没样本 ⇒ null。 */
    fun forceClose(now: Long): Cell? = if (cnt == 0) null else close(now)

    private fun close(now: Long): Cell? {
        if (cnt == 0) {
            cellStart = now
            return null
        }
        val a = buf.copyOf(cnt)
        a.sort()
        /* 奇数取正中；偶数取中间两个的均值（向下取整前的四舍五入，避免系统性偏低 1dB）。 */
        val med = if (cnt % 2 == 1) a[cnt / 2] else (a[cnt / 2 - 1] + a[cnt / 2] + 1) / 2
        val c = Cell(now, med, cnt)
        lastCell = c
        cnt = 0
        cellStart = now
        return c
    }

    /** 整条作废（失联 / 空窗恢复 / 换源时与 [ProximityRssiFilter.reset] 同步调用）。 */
    fun reset() {
        cnt = 0
        cellStart = 0L
        lastCell = null
        recentCnt = 0          // ★ 3.24.60：换源/空窗恢复后旧窗不再代表当前环境
    }

    companion object {
        /**
         * 栅格周期 = 2Hz。
         * 依据：现场实测连接态 0.4~16Hz、广播态 3~4Hz —— 2Hz 落在两者之间，
         * 密采样时每格能拢 3~8 个点（中位数生效），稀采样时退化成原样（不变差）。
         */
        const val GRID_MS = 500L

        /** 单格最多收集的样本数（16Hz × 500ms ≈ 8，留 8 倍冗余防异常高频灌入）。 */
        const val MAX_SAMPLES = 64

    }
}
