package com.qinl.car.pub

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * ★★★ 3.21.27：**多发射器信号处理**（BLE5）。
 *
 * ## 背景
 * 仰望 App 的蓝牙钥匙里有一套原生的「无感定位」：
 * `initRssiLocation / setRssiLocationThreshold / sendRssiLocationArea / getRssiLocationOutputArea`，
 * 底层 so 里是 `rssiInput → rssiDownSampleProces → rssiMidProcessInterface → areaProcessByRssi`，
 * 中间用 Kalman（`init_kalman_filter`）和矩阵运算（`matrix_multiply / vector_dot`）做**多路信号融合**，
 * 参数由云端下发（`SenselessLocationParasData` + `...Version`）。它输出的不是"距离"，是**区域**
 * （`SenselessSetting` / 区域变化帧只在区域跳变时下发）。
 *
 * 我们没有那套 so，也不需要复刻：**一台车在手机侧能拿到的只有「若干条广播的 RSSI」**。
 * 本类解决三件事：
 *
 *  ① **采集**：附近所有比亚迪车机的广播都进「环境源表」（去重、限频、限数量）。
 *     以前这些帧在 [BleScanService.onScanResult] 里被 MAC 排他直接丢掉 —— 数据本来就在手上。
 *  ② **归组**：从环境源里认出「同一台车的第二个发射器」。唯一可用的判据是**信号相关性**：
 *     人朝车走，同车各发射器一起变强；路边别的车与你的移动无关。
 *  ③ **融合**：只对已归组的同车源做 **max 融合，且只在解锁方向**。
 *     理由：任一发射器变强 = 人靠近车（车体任何一点都算"车"）；
 *     但走远时必须**所有**源都弱，用 max 会让锁车变慢，所以锁车方向坚持只看主源。
 *
 * ## 红线
 * - **主源永远是本车 MAC / 真身命中的那一帧**。环境源只能"加强靠近"，不能"制造靠近"。
 * - 未启用 / 无同车源 / 同车源过期 ⇒ [blend] 原样返回主源值，**与旧版逐位等价**。
 * - 融合上限：最多比主源强 [MAX_BOOST_DB]，防单源异常把判定拉飞。
 *
 * 线程模型：`@Synchronized`。写入来自扫描回调线程，读取来自判定主循环。
 */
object MultiSourceRssi {

    /** 环境源表上限（附近同时出现的比亚迪车不会多到这个量级，超了就丢最旧的）。 */
    private const val MAX_SRC = 16

    /** 每个源参与相关性计算的最大配对数。 */
    private const val PAIR_MAX = 24

    /** 配对窗口：环境帧到来时，主源读数在这个时间内才算"同一时刻"。 */
    private const val PAIR_WINDOW_MS = 5_000L

    /** 融合最多比主源强这么多 dB。 */
    private const val MAX_BOOST_DB = 20

    /** 判同车所需的最小配对数 —— 少于这个数一律不认（宁缺勿滥）。 */
    private const val MIN_PAIRS = 8

    private class Src(val mac: String) {
        var advId: String = ""
        var rssi: Int = Int.MIN_VALUE
        var ema: Double = 0.0
        var lastAt: Long = 0L
        var firstAt: Long = 0L
        var hits: Int = 0
        var sameCar: Boolean = false
        var corr: Double = 0.0
        var meanDiff: Double = 0.0
        val pairs = ArrayDeque<IntArray>()

        fun feed(v: Int) {
            rssi = v
            ema = if (hits == 0) v.toDouble() else ema * 0.7 + v * 0.3
            hits++
        }
    }

    private val srcs = LinkedHashMap<String, Src>()

    private var primaryMac = ""
    private var primaryRssi = Int.MIN_VALUE
    private var primaryAt = 0L

    /** 开关缓存（每 2 秒从 AdvancedConfig 刷新一次，避免 200ms 主循环频繁读 prefs）。 */
    private var enAt = 0L
    private var enVal = false

    private fun ensureEnabled(now: Long) {
        if (now - enAt < 2_000L) return
        enAt = now
        enVal = try { AdvancedConfig.bool("ble5.multiSrc") } catch (_: Throwable) { true }
    }

    /** 参数（每轮现读，改完即生效）。 */
    private fun corrMin(): Double = try {
        AdvancedConfig.double("ble5.corrMin").coerceIn(0.0, 1.0)
    } catch (_: Throwable) { 0.70 }

    private fun maxDiffDb(): Int = try {
        AdvancedConfig.int("ble5.maxGapDb").coerceAtLeast(2)
    } catch (_: Throwable) { 12 }

    private fun ttlMs(): Long = try {
        AdvancedConfig.long("ble5.envTtlMs").coerceAtLeast(5_000L)
    } catch (_: Throwable) { 60_000L }

    fun isEnabled(now: Long): Boolean {
        ensureEnabled(now)
        return enVal
    }

    /** 主源（本车）每来一帧就登记一次 —— 相关性以它为基准。 */
    @Synchronized
    fun onPrimary(mac: String, rssi: Int, now: Long) {
        primaryMac = mac
        primaryRssi = rssi
        primaryAt = now
    }

    /**
     * 环境源（被 MAC 排他拒掉的比亚迪广播）登记。
     *
     * @param mac   广播地址（可能是随机地址，会变 —— 变了当新源，旧的靠 TTL 逐出）
     * @param advId 广播里的「真身」MAC（有则用，作为更强的去重键）
     */
    @Synchronized
    fun onEnv(mac: String, advId: String, rssi: Int, now: Long) {
        ensureEnabled(now)
        if (!enVal || mac.isEmpty() || rssi !in -127..-1) return
        if (mac.equals(primaryMac, ignoreCase = true)) return
        if (advId.isNotEmpty() && advId.equals(primaryMac, ignoreCase = true)) return

        val key = if (advId.isNotEmpty()) advId.uppercase() else mac.uppercase()
        var s = srcs[key]
        if (s == null) {
            if (srcs.size >= MAX_SRC) {
                // 丢最久没更新的
                val oldest = srcs.entries.minByOrNull { it.value.lastAt }
                if (oldest != null) srcs.remove(oldest.key)
            }
            s = Src(mac)
            s.firstAt = now
            srcs[key] = s
        }
        if (advId.isNotEmpty()) s.advId = advId
        s.feed(rssi)
        s.lastAt = now

        // 与主源配对（只在两者都新鲜时）
        if (primaryAt > 0L && now - primaryAt <= PAIR_WINDOW_MS && primaryRssi in -127..-1) {
            s.pairs.addLast(intArrayOf(rssi, primaryRssi))
            while (s.pairs.size > PAIR_MAX) s.pairs.removeFirst()
            recompute(s)
        }
    }

    /** Pearson 相关 + 平均差 → sameCar。 */
    private fun recompute(s: Src) {
        val n = s.pairs.size
        if (n < MIN_PAIRS) {
            s.sameCar = false
            return
        }
        var sx = 0.0; var sy = 0.0
        for (p in s.pairs) { sx += p[0]; sy += p[1] }
        val mx = sx / n
        val my = sy / n
        var cov = 0.0; var vx = 0.0; var vy = 0.0
        var dsum = 0.0
        for (p in s.pairs) {
            val dx = p[0] - mx
            val dy = p[1] - my
            cov += dx * dy
            vx += dx * dx
            vy += dy * dy
            dsum += abs(p[0] - p[1])
        }
        val den = sqrt(vx * vy)
        s.corr = if (den <= 1e-6) 0.0 else cov / den
        s.meanDiff = dsum / n
        s.sameCar = s.corr >= corrMin() && s.meanDiff <= maxDiffDb()
    }

    /**
     * 融合：返回实际用于**解锁方向**判定值。
     *
     * 未启用 / 无同车源 / 同车源过期 ⇒ 原样返回 [primary]（与旧版逐位等价）。
     */
    @Synchronized
    fun blend(primary: Int, now: Long): Int {
        ensureEnabled(now)
        if (!enVal) return primary
        if (primary !in -127..-1) return primary
        val ttl = ttlMs()
        var best = primary
        var bestMac = ""
        for (s in srcs.values) {
            if (!s.sameCar) continue
            if (now - s.lastAt > ttl) continue
            val v = s.ema.toInt()
            if (v in -127..-1 && v > best) {
                best = v
                bestMac = s.mac
            }
        }
        if (best <= primary) return primary
        val boosted = minOf(best, primary + MAX_BOOST_DB)
        if (boosted > primary && bestMac.isNotEmpty()) lastBoostMac = bestMac
        return boosted
    }

    @Volatile
    var lastBoostMac: String = ""
        private set

    /** 当前有几条"同车"源（界面/日志用）。 */
    @Synchronized
    fun sameCarCount(now: Long): Int {
        val ttl = ttlMs()
        return srcs.values.count { it.sameCar && now - it.lastAt <= ttl }
    }

    /** 环境源总数（含未归组的）。 */
    @Synchronized
    fun envCount(now: Long): Int {
        val ttl = ttlMs()
        return srcs.values.count { now - it.lastAt <= ttl }
    }

    /** 周期落日志/给界面用的一行摘要。 */
    @Synchronized
    fun summary(now: Long): String {
        val ttl = ttlMs()
        val live = srcs.values.filter { now - it.lastAt <= ttl }
        if (live.isEmpty()) return "环境源 0"
        val sb = StringBuilder()
        sb.append("环境源 ").append(live.size)
        sb.append("｜同车 ").append(live.count { it.sameCar })
        live.sortedByDescending { it.rssi }.take(6).forEach { s ->
            sb.append("｜").append(s.mac.takeLast(5))
                .append(' ').append(s.rssi)
                .append(if (s.sameCar) "★r=" + String.format("%.2f", s.corr) else " r=" + String.format("%.2f", s.corr))
        }
        return sb.toString()
    }

    /** 结构快照给前端（JSON 字符串）。 */
    @Synchronized
    fun json(now: Long): String {
        val ttl = ttlMs()
        val sb = StringBuilder()
        ensureEnabled(now)
        // 扫描是否真的在跑（60 秒内收到过任意广播）—— 已绑定车机且没开「保活低频扫描」时扫描是停的，
        // 这时源表必然为空，界面要如实说"扫描已停"，否则会被误读成"车上只有一个发射器"。
        val scanOn = try {
            val ago = com.qinl.car.pub.BleScanService.lastBroadcastAgoMs()
            ago in 0..60_000L
        } catch (_: Throwable) { false }
        sb.append("{\"enabled\":").append(if (enVal) 1 else 0)
        sb.append(",\"scan\":").append(if (scanOn) 1 else 0)
        sb.append(",\"n\":").append(envCount(now))
        sb.append(",\"same\":").append(sameCarCount(now))
        sb.append(",\"srcs\":[")
        var first = true
        srcs.values.filter { now - it.lastAt <= ttl }
            .sortedByDescending { it.rssi }
            .forEach { s ->
                if (!first) sb.append(',')
                first = false
                sb.append("{\"mac\":\"").append(s.mac)
                    .append("\",\"rssi\":").append(s.rssi)
                    .append(",\"hits\":").append(s.hits)
                    .append(",\"corr\":").append(String.format("%.2f", s.corr))
                    .append(",\"diff\":").append(String.format("%.1f", s.meanDiff))
                    .append(",\"same\":").append(if (s.sameCar) 1 else 0)
                    .append(",\"ago\":").append(now - s.lastAt)
                    .append('}')
            }
        sb.append("]}")
        return sb.toString()
    }

    /** 清空（换车 / 解绑时调用）。 */
    @Synchronized
    fun reset() {
        srcs.clear()
        primaryMac = ""
        primaryRssi = Int.MIN_VALUE
        primaryAt = 0L
        lastBoostMac = ""
    }
}
