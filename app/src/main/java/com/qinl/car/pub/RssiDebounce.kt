package com.qinl.car.pub

/**
 * ★ 3.14.10 RSSI 防抖判定（用户定案语义）：
 *
 *   旧语义（3.14.9 及以前）：连续 N 次 RSSI 越阈 → 计数翻转。坏处：单次野值
 *   （干扰、路过的手机、广播丢帧）会把计数顶上去，或者把该翻的状态拖住。
 *
 *   新语义（用户 2026-09-26 14:20 口述，原话照搬）：
 *     「防抖次数 N，每一次检测每 1 秒一次，采 N 次，去掉一个最大一个最小再取平均，
 *      平均出来的值才决定进没进入 / 离没离开。」
 *     边界：N=1 → 直接取这 1 次；N=2 → 2 次平均（没有可去的极值）；N≥3 → 去掉
 *     **一个**最大 + **一个**最小，剩下的取平均。
 *
 * 纯函数无副作用，selfTest() 固定向量自检，结果进启动日志可查。
 */
object RssiDebounce {

    /**
     * @param samples 实测到的 RSSI 样本（无效样本由调用方剔除后再传入）
     * @return 去极值平均；空样本返回 null
     */
    fun average(samples: List<Int>): Double? {
        if (samples.isEmpty()) return null
        val s = samples.sorted()
        val trimmed = if (s.size >= 3) s.subList(1, s.size - 1) else s
        return trimmed.map { it.toDouble() }.average()
    }

    /** 固定向量自检。返回 null = 全过；否则返回失败描述。 */
    fun selfTest(): String? {
        val cases = listOf(
            listOf(7) to 7.0,                 // N=1 → 直接取
            listOf(-50, -60) to -55.0,        // N=2 → 平均
            listOf(1, 2, 3, 4, 5) to 3.0,     // N=5 → 去 1 和 5，(2+3+4)/3
            listOf(10, 10, 10) to 10.0,       // 全相同
            listOf(-90, -40, -70) to -70.0,   // 去 -90(最小) 和 -40(最大)
            listOf(-55, -58, -90, -57, -56) to -56.5  // 实战形态：一个 -90 野值被剔除
        )
        for ((input, expect) in cases) {
            val got = average(input) ?: return "样本 $input 返回 null"
            if (Math.abs(got - expect) > 1e-9) return "样本 $input 期望 $expect 实得 $got"
        }
        return null
    }
}
