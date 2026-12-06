package com.qinl.car.pub

/**
 * ★★★ 3.21.11（用户 2026-11-04「给我出个测试版本，实时检测 0x3D」）：
 * **0x3D 实时监视缓冲** —— 给 [com.qinl.car.pub.wui.Micro3dActivity] 用的内存环形表。
 *
 * ## 为什么要单独存一份
 *   · AppLog 是**日志文件**，要导出才能看；微动这种"按一下才知道有没有帧"的问题，
 *     必须**按下去当场就能看到车有没有推帧、推了什么**，才不会来回导出三次日志都猜错。
 *   · 只存内存、只留最近 [CAP] 条：既不写盘（不影响性能/隐私），也够看清一次按压的前后几帧。
 *
 * ## 记录口径
 *   每一帧 0x3D 都记（Notify 事件 + 主动查询应答都记），用 [Entry.fromNotify] 区分 ——
 *   这一点很关键：查询应答**不是**事件，不能当作"有人按了把手"。
 *
 * ⚠ 线程模型：写入方是 BLE 回调线程，读取方是 UI 线程 ⇒ 全部 synchronized 同一把锁。
 *   数据量小（每帧几十字节），锁竞争可以忽略。
 */
object Micro3dMonitor {

    /** 最多保留多少帧。一次按压通常 2~4 帧，300 条够看前面十几分钟的操作。 */
    const val CAP = 300

    /** 判定旁路最多保留多少条。 */
    const val CAP_NOTE = 60

    class Entry(
        /** 收到时刻（epoch ms）。 */
        val at: Long,
        /** true = GATT Notify 被动收到（车主动推的事件）；false = 我方主动查询的应答。 */
        val fromNotify: Boolean,
        /** 与上一帧的间隔（ms）。第一帧 = -1。 */
        val gapMs: Long,
        /** 原始 payload（已 hex 化，省得 UI 再算）。 */
        val hex: String,
        /** 四门锁位（LF / LR / RF / RR），原始字节值：1=未锁 2=已锁 0=未上报。 */
        val locks: IntArray,
        /** 四门开合（1=关 0=开）。 */
        val doors: IntArray,
        /** 四门窗位。 */
        val windows: IntArray,
        /** 判出来的「这一帧四门是否全锁」。 */
        val allLocked: Boolean,
    )

    private val buf = ArrayDeque<Entry>(CAP)
    @Volatile private var lastAt = 0L

    /** 帧总数（不清零 —— 用来确认"到底有没有帧"）。 */
    @Volatile
    var total: Long = 0L
        private set

    /** 最近一次 Notify 事件的时刻（0 = 从没收到过）—— 面板据此显示"多久没事件了"。 */
    @Volatile
    var lastNotifyAt: Long = 0L
        private set

    /** 记录一帧。BLE 线程调用，必须便宜。 */
    fun push(
        at: Long,
        fromNotify: Boolean,
        hex: String,
        locks: IntArray,
        doors: IntArray,
        windows: IntArray,
    ) {
        val prev = lastAt
        val gap = if (prev > 0L) at - prev else -1L
        lastAt = at
        val entry = Entry(
            at = at,
            fromNotify = fromNotify,
            gapMs = gap,
            hex = hex,
            locks = locks,
            doors = doors,
            windows = windows,
            allLocked = locks.size == 4 && locks.all { it == 2 },
        )
        synchronized(buf) {
            if (buf.size >= CAP) buf.removeFirst()
            buf.addLast(entry)
        }
        total += 1
        if (fromNotify) lastNotifyAt = at
    }

    /** 取最近 [n] 条（新的在后）。UI 线程调用。 */
    fun snapshot(n: Int = CAP): List<Entry> = synchronized(buf) {
        if (buf.isEmpty()) return emptyList()
        val skip = (buf.size - n).coerceAtLeast(0)
        buf.drop(skip)
    }

    fun clear() = synchronized(buf) {
        buf.clear()
        lastAt = 0L
        total = 0L
        lastNotifyAt = 0L
        synchronized(notes) { notes.clear() }
        noteTotal = 0L
    }

    // ── 判定旁路（★ 3.21.11）────────────────────────────────────────────
    //   光有帧还不够：用户要的是"为什么没解锁"。把 [微动] 那几行判定结论也摊到面板上，
    //   按完把手当场就能看到「按压前=未上锁」还是「信号未达门槛」，不用再导日志。

    class Note(val at: Long, val text: String)

    private val notes = ArrayDeque<Note>(CAP_NOTE)

    /** 判定条数总计（不清零以外自增；UI 用它判断"要不要重绘"）。 */
    @Volatile
    var noteTotal: Long = 0L
        private set

    fun note(text: String) {
        synchronized(notes) {
            if (notes.size >= CAP_NOTE) notes.removeFirst()
            notes.addLast(Note(System.currentTimeMillis(), text))
        }
        noteTotal += 1
    }

    fun notesSnapshot(n: Int = 12): List<Note> = synchronized(notes) {
        if (notes.isEmpty()) return emptyList()
        notes.drop((notes.size - n).coerceAtLeast(0))
    }
}
