package com.qinl.car.pub

/**
 * ★★★ 3.26.92：**被动帧台账** —— 车机主动推来的每一帧，不管认不认识，都留一份。
 *
 * ## 为什么要有它
 *
 * 蓝牙链路上车机推的帧类型远不止 `0x23 / 0x28 / 0x32 / 0x36`。旧代码对这些之外的
 * 类型只有一句 `else -> "[直连] ← 下行帧 type=0x%02x（忽略）"`，**看过就丢**。
 * 于是「某台车的后备箱 / 门位 / 档位在哪条帧哪一位」这件事，只能靠改代码去试。
 *
 * 实际上：**主动推的帧不需要订阅，收下来零成本**。会拖垮车机的是「订阅」（3.26.20
 * 退掉 `0x28 / 0x27` 的订阅就是为此），不是「收」。本类只做后者。
 *
 * ## 硬约束
 *
 * 1. **不订阅任何东西** —— 只记已经到手的帧，绝不因为台账里缺某条就去订。
 * 2. **不解析、不判据、不回调** —— 纯记录。任何判定读它都是只读快照。
 * 3. **有上限** —— 最多 [MAX_TYPES] 个类型，每个只留最后一帧的 hex（≤ [HEX_MAX] 字节），
 *    满了就不再收新类型（已知类型照常计数），内存上限约 32 × 100B ≈ 3KB。
 * 4. **异常吞掉** —— 台账坏掉不能影响主链路。
 *
 * ## 谁在读
 *
 * · [DiagExport]：诊断包里列「本车到底推哪些类型、各多少帧、最后一帧长什么样」
 * · [SubTestActivity]：标定页的「数据源」从写死三条改成台账里实际收到的全部类型
 */
object PassiveFrameBook {

    /** 最多记多少个帧类型。超过就不再收新类型（老类型继续计数）。 */
    private const val MAX_TYPES = 32

    /** hex 最多留多少字节 —— 够看清帧结构，又不至于把内存撑大。 */
    private const val HEX_MAX = 32

    class Entry internal constructor() {
        /** 最后一帧的 hex（最多 [HEX_MAX] 字节）。 */
        @Volatile var hex: String = ""

        /** 最后一帧的真实长度（可能大于 hex 记录的长度）。 */
        @Volatile var size: Int = 0

        /** 累计收到多少帧。 */
        @Volatile var count: Long = 0L

        /** 第一次收到 / 最近一次收到。 */
        @Volatile var firstAt: Long = 0L
        @Volatile var lastAt: Long = 0L

        /** 最后一帧的原始字节（≤ [HEX_MAX]），标定页差分用。 */
        @Volatile var tail: ByteArray = ByteArray(0)
    }

    private val map = java.util.concurrent.ConcurrentHashMap<Int, Entry>()

    /**
     * 记一帧。在 BLE 回调线程上调用，必须极快、绝不抛。
     *
     * @param type 帧类型（`payload[0]`）
     * @param pl   原始 payload（含帧头）
     */
    fun note(type: Int, pl: ByteArray, atMs: Long = System.currentTimeMillis()) {
        if (type <= 0 || type > 0xFF || pl.isEmpty()) return
        try {
            var e = map[type]
            if (e == null) {
                if (map.size >= MAX_TYPES) return
                e = Entry()
                e.firstAt = atMs
                map[type] = e
            }
            e.count += 1L
            e.lastAt = atMs
            e.size = pl.size
            val n = minOf(pl.size, HEX_MAX)
            val tail = ByteArray(n)
            System.arraycopy(pl, 0, tail, 0, n)
            e.tail = tail
            e.hex = hexOf(tail)
        } catch (_: Throwable) {
        }
    }

    /** 只读快照：类型 → 条目（按类型升序）。 */
    fun snapshot(): List<Pair<Int, Entry>> {
        val keys = try { map.keys.toList().sorted() } catch (_: Throwable) { return emptyList() }
        val out = ArrayList<Pair<Int, Entry>>(keys.size)
        for (k in keys) {
            val e = map[k] ?: continue
            out.add(k to e)
        }
        return out
    }

    /** 某个类型的最后一帧（≤ [HEX_MAX] 字节）；没收到过返回 null。 */
    fun lastOf(type: Int): ByteArray? {
        val e = map[type] ?: return null
        val t = e.tail
        return if (t.isEmpty()) null else t.copyOf()
    }

    /** 收到过的全部类型（升序）。 */
    fun types(): IntArray {
        val keys = try { map.keys.toList().sorted() } catch (_: Throwable) { return IntArray(0) }
        return keys.toIntArray()
    }

    /**
     * ★ 3.26.92：**最近 [ms] 毫秒内出现过**的类型。
     *
     * 标定页采基准时用它判断「本车常推的帧到齐没有」——
     * 用 [types] 会把只在按微动 / 开后备箱那一瞬间才推的类型也算进来，永远等不齐；
     * 只看最近活跃的，才既保证基准完整、又不会被偶发帧卡住。
     */
    fun typesWithin(ms: Long, now: Long = System.currentTimeMillis()): IntArray {
        val out = ArrayList<Int>()
        for ((t, e) in snapshot()) {
            if (e.lastAt > 0L && now - e.lastAt <= ms) out.add(t)
        }
        return out.toIntArray()
    }

    /** 诊断 / 标定页共用的一行式汇总。空台账返回空串。 */
    fun summaryText(): String {
        val list = snapshot()
        if (list.isEmpty()) return ""
        val sb = StringBuilder()
        for ((t, e) in list) {
            if (sb.isNotEmpty()) sb.append("  ")
            sb.append("0x%02X×%d".format(t, e.count))
        }
        sb.append("（共 ${list.size} 类）")
        return sb.toString()
    }

    /** 诊断导出用的多行明细。 */
    fun detailLines(): List<String> {
        val list = snapshot()
        if (list.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val out = ArrayList<String>(list.size + 1)
        out.add("被动帧台账（车机主动推、只收不订阅；hex 最多 32 字节）")
        for ((t, e) in list) {
            val age = if (e.lastAt > 0L) (now - e.lastAt) / 1000L else -1L
            out.add(
                "  0x%02X  帧数=%-6d 长度=%-3d 最近=%ss前  %s".format(
                    t, e.count, e.size, if (age < 0) "?" else age.toString(), e.hex
                )
            )
        }
        return out
    }

    private fun hexOf(b: ByteArray): String {
        if (b.isEmpty()) return ""
        val sb = StringBuilder(b.size * 3)
        for (i in b.indices) {
            if (i > 0) sb.append(' ')
            val v = b[i].toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v).uppercase())
        }
        return sb.toString()
    }
}
