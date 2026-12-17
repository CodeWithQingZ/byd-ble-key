package com.qinl.car.pub

import android.content.Context
import android.content.SharedPreferences
import com.byd.ble.channel.CarConditionStatus

/**
 * ★★★ 3.23.91（用户 2026-11-16）：「**新老钥匙的车内外全部取消判定  只用信标做车内外的判定**」
 *
 * ## 现状：本类已退场
 *   3.23.53 起这里用「READY 上电 / 主驾门序 / 步数 / 静置 / 5 秒车速」推导人在车内还是车外。
 *   实车跑下来误判太多（用户连续三轮要求收缩：先撤媒体蓝牙当结论、再把老钥匙摘出去、
 *   最后是这一版——全体取消），所以现在起**一条判据都不跑**：
 *     · [isInside] 恒返回 null；落盘结论在 [init] 里清掉，不再写；
 *     · [onCarCondition] 只更新「最近有没有 0x3D」的时间戳；
 *     · [onStep] / [noteAutoAction] 空实现（保留签名给既有调用点）。
 *
 * ## 车内/车外现在只由信标回答
 *   [InCarProbe.beaconVerdict]（车内 / 车外信标 + RSSI 门槛）是唯一判据：
 *     · [InCarProbe.inCarNow] = 「车内外拦截」开关开着 且 信标判在车内；
 *     · 磁力手势的分流（碰磁铁进临时下车 vs 按车锁状态解/锁）也只看信标。
 *
 * ## 本类还剩下什么
 *   · [isInterceptOn] / [setInterceptOn]：那颗「车内外拦截」总闸（现在管的是信标）；
 *   · [hasTelemetry]：这台车会不会回 0x3D（诊断与 [isOldKeyCar] 兜底用）；
 *   · [isOldKeyCar] / [keyFamily]：钥匙类型（磁力手势"老钥匙只解锁"仍要靠它）。
 *
 * ⚠ 下面保留的那些常量 / 字段（READY_HOLD_MS、stepTotal 等）是历史判据的遗物，
 *   3.23.91 起不再参与任何判断；留着是为了让 diff 小、也方便哪天要回滚。
 */
object CabinPresence {

    private const val SP_NAME = "qinl_cabin_presence"
    private const val K_INSIDE = "inside"
    private const val K_INSIDE_AT = "inside_at"
    private const val K_SAW_OPEN = "saw_open"
    private const val K_LAST_EVENT = "last_event"
    private const val K_INTERCEPT_ON = "intercept_on"

    /** READY 要持续这么久才算锚点 A（排除远程开空调短暂上电）。 */
    private const val READY_HOLD_MS = 60_000L

    /** 连续这么久没有任何 0x3D ⇒ 锚点 B（人不可能在车里待这么久）。 */
    private const val IDLE_OUT_MS = 6 * 3600_000L

    /** 步数窗口：窗口内走够 [STEP_TRIGGER] 步 ⇒ 人在走动 ⇒ 车外。 */
    private const val STEP_WINDOW_MS = 60_000L
    private const val STEP_TRIGGER = 20

    /**
     * ★★★ 3.23.89（用户 2026-11-16 定案）：
     *
     *   「**媒体蓝牙不能作为车内的绝对判据**，它只能作为条件之一。
     *     正确的是用**开门 + 步数判定 + 5 秒内有效车速**判定。」
     *
     * ⇒ 三条判据的分工：
     *   · **5 秒内有效车速 > 2km/h** —— 铁证。车在跑就必然有人在开，且必须是驾驶位。
     *     5 秒是**防脏数据**的门槛（不是要求随时有数）：云端 speed 会带上一段行程的残值，
     *     3.22.07 就撞过「19 秒前刚熄火锁车，车况却报 38km/h」，拿旧快照判会把状态写反。
     *     阈值 2km/h 与 [CarStateGate] 的 `SPEED_BLOCK_KMH` 同口径（1km/h 是停车怠速抖动）。
     *   · **步数** —— 与车无关（手机自己的传感器），老钥匙车也吃得到。走动 ⇒ 车外。
     *   · **主驾门「关→开→关」** —— **方向由步数决定**，不再无条件取反：
     *     开门到关门这段没走够 [DOOR_STEP_TRIGGER] 步 ⇒ 上车坐下了；走够了 ⇒ 下车走人。
     *     原来无条件取反，在「下车后又开门拿东西」这种连着两次开门时会把方向翻错。
     *   · **媒体蓝牙** —— 只做辅助提示（[brief] 里显示），**不单独决定状态**。
     *
     * ⚠ 步数不可用（无权限 / 无计步传感器）时，门序翻转退回原来的「取反」，
     *   否则会永远判「上车」⇒ 恒车内 ⇒ 走近不解锁（罚站，硬约束）。
     */
    private const val DOOR_STEP_TRIGGER = 6

    /**
     * READY 结束后这么久之内**不采信步数**。
     *
     * 依据：行车中手机放支架上，路面颠簸会被计步算法误计成步数（真实存在）。
     * 90 秒足够覆盖"刚停稳还在晃"的余波，又不会把"下车走人"这段真实步数挡掉。
     */
    private const val STEP_MUTE_AFTER_READY_MS = 90_000L


    private var prefs: SharedPreferences? = null

    /**
     * ★★★ 3.23.57（用户 2026-11-15）：「这个开关是用来做 抑制的  它不影响车内和车外的判决
     *   但是他影响的是 判决之后是否拦截  打开就拦截  关闭就不能拦截  避免部分用户使用中
     *   判据车内外有问题  然后又找不到关闭按钮，导致不能用这个软件了」
     *
     *   ⇒ 只决定**判出来之后拦不拦**。判定本身照跑：[isInside] 不受影响，示波器判定格照显示。
     *     · 开（默认）⇒ 判在车内就拦自动解锁 / 自动锁车；磁力手势按车内/车外分流
     *       （车内 ⇒ 碰磁铁进临时下车；车外 ⇒ 按车锁状态解/锁）。
     *     · 关 ⇒ 判定照跑照显示，但不拿它拦任何动作 —— 磁力手势一律按车锁状态解/锁，
     *       自动解锁 / 锁车也不看这条（回到 3.23.52 的手感）。
     *
     *   ⚠ 只关「这条判据的拦截」：信标判据、「临时下车」窗口（用户显式动作）、
     *     老钥匙车的「媒体蓝牙连着 ⇒ 临停」都不受影响。
     */
    @Volatile private var interceptOn = true

    /** powerGear 首次变成 3 的时刻（0 = 当前不是 READY）。 */
    @Volatile private var readySinceAt = 0L
    /** 最后一次收到任何 0x3D 的时刻（锚点 B 用）。 */
    @Volatile private var lastEventAt = 0L
    @Volatile private var lastPersistedEventAt = 0L
    /** 主驾门当前是否处于"开过、还没关上"的状态（翻转的边沿记忆）。 */
    @Volatile private var sawOpen = false

    /** null = 从未建立过（新装 / 老钥匙车 / 会话太短）。 */
    @Volatile private var inside: Boolean? = null
    @Volatile private var insideAt = 0L
    /** 当前状态是怎么定下来的 —— 只给日志看，判断时不用。 */
    @Volatile private var basis = "未建立"

    /** 最后一次确认 READY（powerGear=3）的时刻 —— 步数采信的静默窗用。 */
    @Volatile private var lastReadyAt = 0L
    /** 步数滑动窗口起点 / 窗口内计数。 */
    @Volatile private var stepWinStart = 0L
    @Volatile private var stepWinCount = 0
    /** ★ 3.23.89：只增不减的总步数 —— 门序翻转要算「开门这段时间走了几步」，
     *  用 [stepWinCount] 不行：它到 [STEP_TRIGGER] 就清零，差值会变成负数。 */
    @Volatile private var stepTotal = 0L
    /** ★ 3.23.89：主驾门「开」的那一刻的 [stepTotal]，关门时用来算这段走了几步。 */
    @Volatile private var doorOpenStepBase = 0L

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        prefs = p
        interceptOn = p.getBoolean(K_INTERCEPT_ON, true)
        lastEventAt = p.getLong(K_LAST_EVENT, 0L)
        lastPersistedEventAt = lastEventAt
        sawOpen = false

        /* ★★★ 3.23.91（用户 2026-11-16「**新老钥匙的车内外全部取消判定  只用信标做车内外的判定**」）：
           判定整体取消 —— 本类不再推断「人在车内还是车外」，一条判据都不跑。
           原因：这套推导（READY / 主驾门序 / 步数 / 静置 / 车速）在真车上误判太多，
           用户已经连续两轮要求收缩，现在是彻底退场，只留信标。
           所以这里把落盘结论清掉、不恢复、不写；[inside] 永远是 null。
           ⚠ 「车内外拦截」开关**保留**，语义改成「信标判在车内时拦不拦」（见 [isInterceptOn]）。
           ⚠ [InCarProbe.inCarNow] 现在只问信标，本类不再参与那条判据。 */
        val had = p.contains(K_INSIDE)
        inside = null
        insideAt = 0L
        basis = "判定已取消（车内/车外只由信标判定）"
        AppLog.add(
            if (had) "车内判定 ▶ 已取消：清掉落盘的旧结论（车内/车外只由信标判定）"
            else "车内判定 ▶ 已取消（车内/车外只由信标判定）"
        )
        if (had) {
            try {
                prefs?.edit()?.remove(K_INSIDE)?.remove(K_INSIDE_AT)?.apply()
            } catch (_: Throwable) {}
        }
    }

    /**
     * 每条解析成功的 0x3D 都喂进来。
     *
     * ★★★ 3.23.91：现在**只**用来更新 [lastEventAt]（[hasTelemetry] 与诊断行用），
     * 不再喂任何锚点 —— 判定已整体取消。
     */
    fun onCarCondition(st: CarConditionStatus) {
        lastEventAt = System.currentTimeMillis()
        // ★ 审查报告13-5（3.26.207）：lastEventAt 只在 setInside 时随 save() 落盘，
        //   进程被杀后重载的是旧值 → 重启后「距上次 0x3D」虚高、hasTelemetry() 误判无遥测。
        //   车况帧频率不低，加 60 秒节流：够用（秒级精度），又不至于每帧写盘。
        if (lastEventAt - lastPersistedEventAt >= 60_000L) {
            lastPersistedEventAt = lastEventAt
            save()
        }
    }


    /**
     * ★★★ 3.23.54（用户 2026-11-14「按照长时间步数也能找准的」）：**每一步都喂进来**。
     *
     * 这是第三条锚点，但只做**单向**修正：**走动 ⇒ 车外**。
     * 反向（不走动 ⇒ 车内）不成立 —— 人站在车外打电话同样一步不走。
     *
     * 为什么这条能补前面补不了的洞：门序判不出"门开着但人已经走了"（洗车四门全开、
     * 开门通风后走人、门虚掩），因为门没经历"关"这个动作。但人只要走了，步数就在涨。
     * 所以：门开着 + 步数在涨 ⇒ 人已经在外面 ⇒ 车外，把状态机拉回来。
     *
     * 阈值 [STEP_TRIGGER]=20 步 / [STEP_WINDOW_MS]=60 秒：正常步速 100~120 步/分，
     * 20 步约 10 秒，而下车的真实动作（开车门→迈出去→走到路边）通常 15~40 步。
     * 20 步也远大于"在车里挪一下身体"能触发的量。
     *
     * ⚠ 行车颠簸会被计步算法误计 —— 所以 READY 结束后 [STEP_MUTE_AFTER_READY_MS]
     *   之内整段不采信（见 [lastReadyAt]）。
     *
     * 调用方：[MotionGate] 的 `TYPE_STEP_DETECTOR` 回调，**绕过节流**直接调
     * （`noteMotion` 有 3 秒节流，数步数会被吃掉）。
     */
    fun onStep() {
        /* ★★★ 3.23.91（用户 2026-11-16「新老钥匙的车内外全部取消判定」）：
           **步数不再参与任何推断**。步数只能单向写「车外」（走动 ⇒ 不可能坐在车里），
           没有反向判据，写进去就是单向死值 —— 判定取消后这一步直接空转。
           保留这个函数是为了让 [MotionGate] 的调用点不用改。 */
    }

    /**
     * 自动控车**发起**时调用（不需要等成功）。只接受 `trig` 以「自动」开头的那两种：
     *
     *   · `自动·走近` 解锁 —— 走近才解锁，说明人从车外来 ⇒ 车外；
     *   · `自动·离开` 锁车 —— RSSI 掉了才锁，说明人已走远 ⇒ 车外。
     *
     * ⚠ 磁力手势 / 微动 / 界面按钮发起的**不在这里**：那些动作可能发生在车内，
     *   拿它们当锚点会把状态写反（3.21.10 那类"车内判成车外"的老坑）。
     */
    fun noteAutoAction(action: String, trig: String) {
        /* ★★★ 3.23.91：判定已取消，自动动作不再当锚点。保留签名给既有调用点。 */
    }

    /**
     * 人在车内吗。
     *
     * ★★★ 3.23.91（用户 2026-11-16「新老钥匙的车内外全部取消判定  只用信标做车内外的判定」）：
     *   **永远返回 null**。本类不再推断任何东西，车内/车外只由信标
     *   （[InCarProbe.beaconVerdict]）回答。
     *
     *   这里的 null = "本类没有结论"，调用方必须当"未知"处理 —— 也正好让所有
     *   `isInside() == true` 的旧判据自然失效，不用去逐个删调用点。
     *   顺手把可能残留的结论清掉（旧包升级上来 / 运行中改授权）。
     */
    fun isInside(): Boolean? {
        if (inside != null) {
            inside = null
            insideAt = 0L
            basis = "判定已取消（只看信标）"
            try {
                prefs?.edit()?.remove(K_INSIDE)?.remove(K_INSIDE_AT)?.apply()
            } catch (_: Throwable) {}
        }
        return null
    }

    /** 「车内外拦截」总闸（示波器判定格 / 设置页那颗开关回显用）。 */
    fun isInterceptOn(): Boolean = interceptOn

    /**
     * 打开 / 关闭「车内外拦截」。
     *
     * ★★★ 3.23.91：这颗开关是**总闸**；3.26.29 起判据从「只有信标」扩成
     *   「信标 + 蓝牙车况（0x23：踩刹车=车内 / 驻车挡开门=车外）」两条，都受它管：
     *   · 开（默认）⇒ 判在车内 ⇒ 拦自动解锁 / 自动锁车；磁力手势按同一结论分流。
     *   · 关 ⇒ 两条来源照判照显示，只是不拿它们拦任何动作（磁力手势一律按车锁状态解 / 锁）。
     */
    fun setInterceptOn(on: Boolean) {
        if (interceptOn == on) return
        interceptOn = on
        prefs?.edit()?.putBoolean(K_INTERCEPT_ON, on)?.apply()
        AppLog.add(
            "车内判定 ▶ 信标拦截" + (if (on)
                "已打开（判在车内就拦自动解锁/锁车）"
            else
                "已关闭（照判照显示，但不拦任何动作）")
        )
    }
    /**
     * ★★★ 3.23.56（用户 2026-11-15）：这台车**到底会不会上报车况**。
     *
     *   老钥匙车认证后蓝牙静默、零 0x3D ⇒ 永远 false，三个锚点全部收不到，
     *   [isInside] 恒 null，本类对它等于不存在。
     *
     *   ⚠ 这里只回答「有没有实时车况」，**不是钥匙类型** —— 判老钥匙车用 [isOldKeyCar]。
     *     3.23.63 之前这里写的是「判老钥匙车必须用它」，那是错的：DK 车没连过 / 车在睡时
     *     同样 false，会把 DK 车误判成老钥匙（用户报的"覆盖安装后识别错"就是它）。
     */
    fun hasTelemetry(): Boolean = lastEventAt > 0L

    /**
     * ★★★ 3.23.63（用户 2026-11-15：「覆盖安装的用户已经反映识别到错误的问题」）
     *   **这台车是不是老钥匙车** —— 自动解锁 / 磁力手势 / 界面文案的唯一口径。
     *
     *   以前三处都写 `oldKey = !hasTelemetry()`，把「有没有收到过 0x3D」当成了「钥匙类型」，
     *   这是两个维度：
     *     · DK 车还没连过车 / 车在睡 / 该车型不回 0x3D ⇒ 被误判成老钥匙
     *       （后果不只是文案：磁力手势变成"只解锁、绝不锁车"）；
     *     · 收到过一帧车况的老钥匙车 ⇒ 被误判成 DK（磁力会去上锁）。
     *
     *   现在优先问 [CredentialManager.keyFamily]（= 原生造控车帧时实际分叉用的那套判据，
     *   同源，且落在 SP 里、覆盖安装不丢）；只有「三样全空、根本没授权过」这种无法判断的
     *   情况才退回 hasTelemetry 猜。
     */
    fun isOldKeyCar(): Boolean {
        val fam = try { CredentialManager.keyFamily() } catch (_: Throwable) { "unknown" }
        return when (fam) {
            "legacy" -> true
            "dk" -> false
            else -> !hasTelemetry()
        }
    }

    /** 钥匙类型直读（"dk" / "legacy" / "unknown"），给界面与诊断用。 */
    fun keyFamily(): String = try { CredentialManager.keyFamily() } catch (_: Throwable) { "unknown" }

    /** 诊断页 / 日志用的一行话。 */
    fun brief(): String {
        /* ★★★ 3.23.91：判定已整体取消 —— 诊断行只说这一句，不再列步数 / 车速 / 门位
           （那些数一个都不采，列出来反而让人以为「在看但没触发」）。 */
        /* ★ 3.26.70：媒体蓝牙链路已删除，诊断行不再报它。 */
        val bcn = try {
            when (com.qinl.car.pub.InCarProbe.beaconVerdict()) {
                "in" -> "信标=车内"
                "out" -> "信标=车外"
                else -> "信标=无结论"
            }
        } catch (_: Throwable) { "信标=?" }
        return "车内/车外：信标优先 → 蓝牙车况（0x23/0x32/0x36）次之，不用云端" +
            "｜$bcn" +
            "｜距上次 0x3D ${if (lastEventAt > 0L) agoText(lastEventAt) else "无记录"}"
    }

    // ───────────────────────── 内部 ─────────────────────────

    private fun setInside(v: Boolean, why: String) {
        val old = inside
        inside = v
        insideAt = System.currentTimeMillis()
        basis = why
        save()
        if (old != v) {
            AppLog.add("车内判定 ▶ ${label(v)}（$why）")
        }
    }

    private fun label(v: Boolean?): String = when (v) {
        true -> "车内"
        false -> "车外"
        null -> "未知"
    }

    private fun agoText(at: Long): String {
        if (at <= 0L) return "—"
        val d = (System.currentTimeMillis() - at).coerceAtLeast(0L) / 1000L
        return when {
            d < 60 -> "${d}s 前"
            d < 3600 -> "${d / 60} 分钟前"
            else -> "${d / 3600} 小时 ${(d % 3600) / 60} 分前"
        }
    }

    private fun save() {
        val e = prefs?.edit() ?: return
        inside?.let {
            e.putBoolean(K_INSIDE, it)
            e.putLong(K_INSIDE_AT, insideAt)
        }
        e.putBoolean(K_SAW_OPEN, sawOpen)
        e.putLong(K_LAST_EVENT, lastEventAt)
        e.apply()
    }
}
