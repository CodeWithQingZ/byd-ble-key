package com.qinl.car.pub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.cloud.CloudRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★★ 3.21.83（用户 2026-11-09）：**一键备车**。
 *
 * 用户需求（原话逐条）：
 *   · 「加入一键备车功能」；「备车是远程功能 不是蓝牙功能」；
 *   · 「本地定时到前 10 分钟交给云端啊 要什么精确闹钟」；
 *   · 「手机没网这种延迟下发 云端预约 超过定时时间后不发」；
 *   · 「云端只能预约 24 小时以内的」；
 *   · 「用户本地取消 云端必须取消」；
 *   · 「空调温度 空调风量 空调 ac 做冬天和夏天备车双选项；
 *      座椅加热 方向盘加热 座椅通风 这个按照冬天和夏天区分」；
 *   · 「可选星期 定时；每个星期可以单独设置也可以统一设置」；
 *   · 「备车日志控制日志要显示 通知栏也要显示」。
 *
 * ## 实现口径
 *   ★★★ 3.21.91 架构转向（用户 2026-11-10「**如果说云端确定用不了 我们 APP 都是后台常驻的，
 *   那用我们本地发送命令就行 不用精确到秒，精确到分钟就可以呀**」）：
 *   **不再走云端预约（BOOKINGAIR），改为本地闹钟到点直接下发「开空调」（OPENAIR）。**
 *
 *   为什么换：
 *     · 云端预约这条路从 3.21.83 用到 3.21.90，改了四版都没真正生效过
 *       （报文键集、通道、字段语义全在猜；3.14 的可用版本与现在也未必是同一套云端行为）。
 *     · 而**手动开空调是同一条云链路、一直能用** —— 本地到点发同一句 ac_on 就行，
 *       一次都不需要赌 BOOKINGAIR。
 *     · 顺带消掉一堆约束：不用提前 10 分钟、不用管云端 24 小时上限、不用 bookingId 取消。
 *
 *   代价（如实说）：**手机必须在到点时能连云**。App 后台常驻 + 已有的保活，
 *   这是用户明确接受的前提；没网就在 [FIRE_WINDOW_MS] 内每分钟重试。
 *
 * ## 其余口径不变
 *   · 闹钟精度：用户「精确到分钟就可以」⇒ 有精确闹钟权限用 `setExactAndAllowWhileIdle`，
 *     没有就退回 `setAndAllowWhileIdle`（差几分钟也能补，见 FIRE_WINDOW_MS）。
 *   · 冬/夏两套参数存在同一张计划里，**按月份自动选**（5~9 月用夏，其余用冬）。
 *   · 删计划时若历史上还有交给过云端的预约，照样补发取消（兼容老数据）。
 */
object CarPrep {

    private const val KEY_PLANS = "prep.plans"
    /** ★ 3.24.41：卡片 / 一键备车自己的参数（season + 夏冬两套），与任何计划无关。 */
    private const val KEY_MANUAL = "prep.manual"
    private const val KEY_LAST_ARM = "prep.lastArm"       // 已执行/已交给云端的记录：JSON 数组
    private const val KEY_LAST_RESULT = "prep.lastResult" // 最近一次执行结果（notification 用）

    /** ★ 3.21.91：不再有"提前量" —— 到点由本机直接发。留着常量只为兼容外部引用。 */
    const val LEAD_MS: Long = 0L

    /** ★ 3.21.91：到点后允许补发的窗口。闹钟晚几分钟、或当时没网，5 分钟内都补。 */
    private const val FIRE_WINDOW_MS: Long = 5 * 60_000L

    /** ★ 3.21.91：到点前 1 分钟容忍（系统可能提前叫醒，不该提前发）。 */
    private const val EARLY_MS: Long = 60_000L

    /** 闹钟请求码（与其它模块错开）。 */
    private const val REQ_ALARM = 4620

    /** 云端预约最长只能 24 小时（用户定案）。 */
    private const val CLOUD_MAX_AHEAD_MS: Long = 24 * 60 * 60_000L

    // ── 数据模型 ───────────────────────────────────────────────────────

    /** 一套座舱参数（夏 / 冬各一份）。 */
    data class Params(
        val temp: Double = 24.0,
        val wind: Int = 5,          // 0~7
        val cycle: Int = 1,         // 1 外 / 2 内
        val minutes: Int = 20,      // timeSpan（分钟）
        /* ★ 3.26.147：值域是 0~3 —— 命令尺 **1=高 2=低 3=关 0=不参与**。
           以前写「0 关 / 1 高 / 2 低」且 coerceIn(0,2)，把 3 砍成 2，
           于是 UI 上根本没有「真关」这条路径（点关=不参与，什么都不发）。 */
        val seatHeat: Int = 0,      // 0 不动 / 1 高 / 2 低 / 3 关
        val seatVent: Int = 0,      // 0 不动 / 1 高 / 2 低 / 3 关
        val swHeat: Int = 0,        // 0 不动 / 1 开 / 3 关（方向盘没有高低档）
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("temp", temp); put("wind", wind); put("cycle", cycle)
            put("minutes", minutes)
            put("seatHeat", seatHeat); put("seatVent", seatVent); put("swHeat", swHeat)
        }

        companion object {
            fun from(o: JSONObject?): Params {
                val d = Params()
                if (o == null) return d
                return Params(
                    // ★ 3.21.89：温度范围 16~30 → **17~33**（用户 3.21.87 要求，前端滑条已同步）
                    temp = o.optDouble("temp", d.temp).let { if (it in 17.0..33.0) it else d.temp },
                    wind = o.optInt("wind", d.wind).coerceIn(1, 7),
                    cycle = if (o.optInt("cycle", d.cycle) == 2) 2 else 1,
                    minutes = o.optInt("minutes", d.minutes).coerceIn(1, 60),
                    seatHeat = o.optInt("seatHeat", 0).coerceIn(0, 3),
                    seatVent = o.optInt("seatVent", 0).coerceIn(0, 3),
                    swHeat = o.optInt("swHeat", 0).coerceIn(0, 3),
                )
            }
        }
    }

    /** 一张备车计划：一组「星期 + 时刻」，配夏/冬两套参数。 */
    data class Plan(
        val id: Long = 0L,
        val on: Boolean = true,
        val days: List<Int> = listOf(1, 2, 3, 4, 5),   // ISO：1=周一 … 7=周日
        val time: String = "07:30",                    // "HH:mm"
        /* ★★★ 3.21.92（用户 2026-11-10「用户点冬季 下次打开就是默认冬季，
           不用去判断温度和时间了」）：这条计划用哪一套参数，由用户选的季节定。
           空串 = 老计划（3.21.91 及以前存的），执行时按日期兜底。 */
        val season: String = "",
        val summer: Params = Params(24.0, 5, 2, 20, 0, 1, 0),
        val winter: Params = Params(26.0, 3, 1, 20, 2, 0, 1),
    ) {
        /** true = 夏，false = 冬。存了 season 就按存的，没存才按日期。 */
        fun isSummer(nowMs: Long): Boolean = when (season) {
            "summer" -> true
            "winter" -> false
            else -> isSummerNow(nowMs)
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id); put("on", on)
            put("days", JSONArray(days))
            put("time", time)
            put("season", season)
            put("summer", summer.toJson()); put("winter", winter.toJson())
        }

        companion object {
            fun from(o: JSONObject): Plan {
                val days = mutableListOf<Int>()
                o.optJSONArray("days")?.let { a ->
                    for (i in 0 until a.length()) {
                        val d = a.optInt(i, 0)
                        if (d in 1..7 && !days.contains(d)) days.add(d)
                    }
                }
                val t = o.optString("time", "07:30").trim()
                return Plan(
                    id = o.optLong("id", 0L),
                    on = o.optBoolean("on", true),
                    days = if (days.isEmpty()) listOf(1, 2, 3, 4, 5) else days.sorted(),
                    time = if (Regex("^\\d{1,2}:\\d{2}$").matches(t)) t else "07:30",
                    season = o.optString("season", "").let {
                        if (it == "summer" || it == "winter") it else ""
                    },
                    summer = Params.from(o.optJSONObject("summer")),
                    winter = Params.from(o.optJSONObject("winter")),
                )
            }
        }
    }

    // ── 存取 ───────────────────────────────────────────────────────────

    /**
     * ★★★ 3.24.41（用户 2026-11-19「桌面卡片的备车 在 APP 的备车页面单独开一个界面。
     *   让设定这个值吧。**和定时备车区分开**，不然这两个功能有点混淆视听了」
     *   「**桌面卡片备车不需要定时**」）：
     *
     *   卡片 / 一键备车 = 「现在就用，就开」⇒ 它只要**一套参数**，压根没有星期 / 时刻 / 启用开关。
     *   原来靠「借第一条计划」拿参数（3.24.39），本质还是绑在定时上：
     *   用户想给卡片设 26℃、给早上 7:30 设 24℃，做不到 —— 两边抢同一份数据。
     *
     *   现在独立成这一份：season（存了就用，空 = 按月份）+ summer / winter 两套 [Params]。
     *   定时计划那一套（[KEY_PLANS]）一个字不动。
     */
    data class ManualCfg(
        val season: String = "",
        val summer: Params = Params(24.0, 5, 2, 20, 0, 1, 0),
        val winter: Params = Params(26.0, 3, 1, 20, 2, 0, 1),
    ) {
        fun isSummer(nowMs: Long): Boolean = when (season) {
            "summer" -> true
            "winter" -> false
            else -> isSummerNow(nowMs)
        }

        fun params(nowMs: Long): Params = if (isSummer(nowMs)) summer else winter

        fun toJson(): JSONObject = JSONObject().apply {
            put("season", season)
            put("summer", summer.toJson())
            put("winter", winter.toJson())
        }

        companion object {
            fun from(o: JSONObject?): ManualCfg {
                val d = ManualCfg()
                if (o == null) return d
                return ManualCfg(
                    season = o.optString("season", "").let {
                        if (it == "summer" || it == "winter") it else ""
                    },
                    summer = Params.from(o.optJSONObject("summer")),
                    winter = Params.from(o.optJSONObject("winter")),
                )
            }
        }
    }

    fun manualCfg(): ManualCfg = try {
        val raw = CredentialManager.get(KEY_MANUAL, "").trim()
        if (raw.isEmpty()) ManualCfg() else ManualCfg.from(JSONObject(raw))
    } catch (_: Throwable) { ManualCfg() }

    fun saveManual(c: ManualCfg) {
        try { CredentialManager.put(KEY_MANUAL, c.toJson().toString()) } catch (_: Throwable) {}
        val sn = when (c.season) { "summer" -> "夏"; "winter" -> "冬"; else -> "按季节自动" }
        AppLog.add("备车：已保存「卡片 / 一键备车」参数（$sn：" +
            "夏 ${c.summer.temp.toInt()}℃ 通风${c.summer.seatVent} ｜ " +
            "冬 ${c.winter.temp.toInt()}℃ 加热${c.winter.seatHeat} 方向盘${c.winter.swHeat}）")
    }

    fun plans(): List<Plan> = try {
        val raw = CredentialManager.get(KEY_PLANS, "").trim()
        if (raw.isEmpty()) emptyList() else {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { Plan.from(it) } }
        }
    } catch (_: Throwable) { emptyList() }

    fun save(list: List<Plan>) {
        val a = JSONArray()
        list.forEach { a.put(it.toJson()) }
        try { CredentialManager.put(KEY_PLANS, a.toString()) } catch (_: Throwable) {}
    }

    fun put(p: Plan): Plan {
        val id = if (p.id > 0L) p.id else System.currentTimeMillis()
        val np = p.copy(id = id)
        val all = plans().toMutableList()
        val i = all.indexOfFirst { it.id == id }
        /* ★★★ 3.21.91（用户 2026-11-10「新建和保存按钮是不是也有问题」）：
           原来新建的那条 `all.add(np)` **追加到末尾** —— 列表又长在面板顶部，
           用户点完「新建 → 保存」看到的是原来那几条，新建的沉在最后面，
           体感就是"点了保存什么都没发生"。改成**插到最前**：刚建的排第一，一眼能看到。 */
        if (i >= 0) all[i] = np else all.add(0, np)
        save(all)
        AppLog.add("备车：已保存计划 #$id（${dayCn(np.days)} ${np.time}）")
        return np
    }

    /** 删除计划，并**把已交给云端的预约一并取消**（用户原话「本地取消 云端必须取消」）。 */
    fun delete(ctx: Context, id: Long) {
        val all = plans().toMutableList()
        val hit = all.firstOrNull { it.id == id }
        all.removeAll { it.id == id }
        save(all)
        AppLog.add("备车：已删除计划 #$id" + (if (hit != null) "（${dayCn(hit.days)} ${hit.time}）" else ""))
        cancelCloudIfArmed(ctx, id)
        schedule(ctx)
    }

    // ── 冬 / 夏选择 ─────────────────────────────────────────────────────

    /**
     * 自动选季节：**5~9 月按夏天，其余按冬天**。
     * 用户手动改过的季节不落在计划里（保持"双选项"语义），所以每次执行前现算。
     */
    fun isSummerNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
        val m = c.get(java.util.Calendar.MONTH) + 1
        return m in 5..9
    }

    // ── 下一次触发时刻 ─────────────────────────────────────────────────

    /**
     * 这张计划「下一次该在什么时候真正执行」= **计划上写的那个时刻本身**。
     *
     * ★★★ 3.21.91：3.21.89 之前返回的是「时刻 - 10 分钟」（提前交给云端）。
     *   现在不再借助云端预约，本机到点直接发 ac_on，所以返回的就是目标时刻。
     *   已经执行过的（同一 计划+时刻 在 armed 记录里）跳过，避免重复发。
     */
    fun nextFireAt(p: Plan, nowMs: Long = System.currentTimeMillis()): Long {
        val hm = p.time.split(":")
        val hh = hm.getOrNull(0)?.toIntOrNull() ?: return 0L
        val mm = hm.getOrNull(1)?.toIntOrNull() ?: return 0L
        if (hh !in 0..23 || mm !in 0..59) return 0L
        val armed = readArmedList()
        for (d in 0..8) {
            val cal = java.util.Calendar.getInstance().apply {
                timeInMillis = nowMs
                add(java.util.Calendar.DAY_OF_YEAR, d)
                set(java.util.Calendar.HOUR_OF_DAY, hh)
                set(java.util.Calendar.MINUTE, mm)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            // Calendar 的 DAY_OF_WEEK：1=周日 … 7=周六；计划里是 ISO 1=周一
            val iso = cal.get(java.util.Calendar.DAY_OF_WEEK).let { if (it == 1) 7 else it - 1 }
            if (!p.days.contains(iso)) continue
            val target = cal.timeInMillis
            if (target <= nowMs) continue              // 这个点已经过了，看下一个匹配日
            val tSec = target / 1000
            if (armed.any { it.first == p.id && it.second == tSec }) continue   // 这个点已经执行过
            return target
        }
        return 0L
    }

    /** 全局最近的一次（所有启用的计划里最早的那个）。 */
    fun nextFireAny(nowMs: Long = System.currentTimeMillis()): Long {
        var best = 0L
        plans().filter { it.on }.forEach { p ->
            val t = nextFireAt(p, nowMs)
            if (t > 0L && (best == 0L || t < best)) best = t
        }
        return best
    }

    // ── 排闹钟（非精确 —— 用户明确「要什么精确闹钟」）───────────────────

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = alarmIntent(ctx)
        try { am.cancel(pi) } catch (_: Throwable) {}
        val at = nextFireAny()
        if (at <= 0L) {
            AppLog.add("备车：没有待执行的计划 → 不排闹钟")
            return
        }
        try {
            /* ★★★ 3.24.04（用户 2026-11-17，diag-20261117-083333）：
             *   「我都车开到公司了，他才给我补发；第一次失败，然后补发这么长时间」。
             *
             * 现场铁证：08:30 的档，闹钟到 **08:33:07** 才投递（晚 186s），
             * 而那三分钟里进程一直活着 —— 08:30:15 / 08:30:45 磁力采样、
             * 08:30:47 / 08:31:47 RSSI 健康，日志一秒没断，也没有任何冷启动。
             * ⇒ 不是进程被杀、不是没网，是 `setAndAllowWhileIdle` 这个**非精确**闹钟
             *   被系统对齐到了 08:33:07（App Standby 分桶 / 维护窗口都会这样推迟）。
             *
             * 5 分钟的补发窗只能兜住「发得出去」，兜不住「发得及时」。
             * ⇒ 有精确闹钟权限就走 `setExactAndAllowWhileIdle`（Doze 下也准点），
             *   没有才退回非精确，并在日志里写明是哪一种，不再让人猜。
             */
            val exact = canExact(am)
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            AppLog.add(
                "备车：已排下一次（${fmtMs(at)} 本机到点直发｜" +
                    (if (exact) "精确闹钟" else "非精确闹钟（无权限，系统可能晚几分钟）") + "）"
            )
        } catch (t: Throwable) {
            AppLog.add("备车：排闹钟失败（${t.javaClass.simpleName}：${t.message ?: ""}）")
        }
    }

    /** ★ 3.24.04：能不能用精确闹钟（Android 12+ 要用户在系统里给「闹钟和提醒」权限）。 */
    private fun canExact(am: AlarmManager): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
    } catch (_: Throwable) {
        false
    }

    /** ★ 3.21.91：排一次临时唤醒（系统提前叫醒、或补发重试用）。
     *  ★ 3.24.04：同样优先精确 —— 补发重试本来就在窗口边缘，再被推迟几分钟就白重试了。 */
    private fun armAt(ctx: Context, atMs: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            if (canExact(am)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, alarmIntent(ctx))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, alarmIntent(ctx))
        } catch (_: Throwable) {}
    }

    private fun alarmIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, CarPrepReceiver::class.java).setAction(CarPrepReceiver.ACTION_TICK)
        return PendingIntent.getBroadcast(
            ctx, REQ_ALARM, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    // ── 执行 ───────────────────────────────────────────────────────────

    /**
     * 闹钟到点：**本机直接下发开空调**。
     *
     * ★★★ 3.21.91（用户 2026-11-10「云端确定用不了，那用我们本地发送命令就行，
     *   不用精确到秒，精确到分钟就可以」）—— 窗口判据：
     *   · 目标时刻 T；[T-1min, T+5min] 都算这一档，5 分钟内都补发
     *   · 超过 T+5min 且这一档没登记 → 记「未执行」（只报一次，防刷屏）
     *   · 还没到 T-1min（系统提前叫醒）→ 交给 schedule() 重新排到 T
     */
    /**
     * ★★★ 3.24.35（用户 2026-11-18「有些用户他不想用定时。在桌面卡片里面增加一个一键备车按钮，
     *   当场发送备车指令」）：**手动一键备车** —— 不看计划时刻，当场就发。
     *
     *   参数口径：
     *     · 季节 = 第一条启用计划的 season（用户选的冬/夏优先）；没建计划或 season 空 ⇒ 按月份推断；
     *     · 座舱参数 = 该计划对应季节那套（夏=通风那路 / 冬=加热那路）；
     *       没建计划 ⇒ 出厂默认（夏 24℃ 内循环 20min 通风低档 / 冬 26℃ 外循环 20min
     *       座椅加热低档 + 方向盘加热低档，与 [Plan] 的默认两套完全一致）。
     *   执行链路与到点 [doFire] **同一条**：车已上电→跳过（不白开）、CloudCmdQueue
     *   串行队列、30 秒超时、车况复核、AcSuppressWindow 豁免、通知栏结果 —— 只是
     *   不做 markArmed（那是"到点档位"的补发去重台账，手动一键每次都该真发）。
     */
    fun sendNowManual(ctx: Context) {
        val app = ctx.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try { doManual(app) } catch (t: Throwable) {
                AppLog.add("备车：一键备车异常（${t.javaClass.simpleName}：${t.message ?: ""}）")
            }
        }
    }

    private suspend fun doManual(ctx: Context) {
        val now = System.currentTimeMillis()
        /* ★★★ 3.24.41（用户 2026-11-19「**桌面卡片备车不需要定时**」「和定时备车区分开」）：
           卡片 / 一键备车改用**自己那份参数**（[ManualCfg]），不再借任何计划的东西。

           上一版（3.24.39）取 `plans().firstOrNull()` 当参数源 —— 虽然已经不按 on 过滤、
           不看星期/时刻，但用户想在卡片上设 26℃、在早上 7:30 的计划里设 24℃，仍然做不到：
           两边抢同一份数据，改一个另一个跟着变，这就是"混淆视听"的另一半。
           现在两条线彻底分开：
             · 定时备车 = [plans]（启用开关 + 星期 + 时刻 + 夏/冬两套），[doFire] 一个字不动；
             · 卡片备车 = [manualCfg]（只有季节 + 夏/冬两套参数），**没有定时概念**。
           ⚠ 老用户升级后 manual 是空的 ⇒ 用 [ManualCfg] 的出厂默认（与计划默认同值），
             面板上可以直接改并保存，不需要先建计划。 */
        val cfg = manualCfg()
        val summer = cfg.isSummer(now)
        val q = cfg.params(now)
        val seasonCn = if (summer) "夏" else "冬"
        AppLog.add("备车：一键备车（手动·卡片参数，${seasonCn}季 温度${q.temp.toInt()}℃）")

        if (carAlreadyOn()) {
            AppLog.add("备车：一键备车跳过 —— 车已上电（人在车上 / 已开走）")
            notifyResult(ctx, "备车跳过", "车已经上电，不需要再开空调", ok = true)
            return
        }

        val what = "温度 ${q.temp.toInt()}℃ · ${if (q.cycle == 2) "内循环" else "外循环"} · ${q.minutes} 分钟"
        val r1 = viaQueue("ac_on", linkedMapOf(
            "temp" to q.temp.toInt().toString(),
            "min" to q.minutes.toString(),
            "cycle" to q.cycle.toString(),
        ))
        val ok = r1.first
        val why = r1.second
        AppLog.add("备车：一键备车 ${seasonCn}季参数下发 → " +
            if (ok) "成功（${why.ifBlank { "已下发" }}）" else "失败：${why.ifBlank { "未知" }}")
        if (ok) {
            /* ★ 3.26.70：空调豁免窗只服务媒体抑制，已随媒体链路删除。 */
        }
        // 空调结果先落（即时反馈，不让座椅那两条的云端往返把通知拖到几十秒后）
        notifyResult(ctx, if (ok) "备车已开启（手动·卡片）" else "备车下发失败（手动·卡片）",
            what, ok = ok, why = why, trigger = "手动·卡片")

        /* 座椅 / 方向盘：与到点执行同口径（0=这一路不参与，绝不发 3 把它关掉）。
           ★ 3.24.41（核对）：原来这两条的结果**只写 AppLog**，通知/台账里一个字都没有 ——
           用户点了卡片，空调开了、座椅没开，界面上完全看不出来。现在失败必补一条台账+通知
           （同 id 覆盖上一条，不堆通知；失败音照 3.21.88 的口径该响就响）。 */
        /* ★★★ 3.24.54：同 [sendSeatAndWheel] —— 两条命令带同一份目标态。 */
        val seatFail = sendSeatAndWheel(ctx, q, "备车：一键备车", trigger = "手动·卡片")
        if (seatFail.isNotEmpty()) {
            notifyResult(ctx, "备车座椅未全部开启（手动·卡片）",
                seatFail.joinToString(" · "), ok = false, trigger = "手动·卡片")
        }
        probeSeatAfter(q)
    }

    fun fire(ctx: Context) {
        // ⚠ Receiver 的 onReceive 跑在主线程：网络请求会直接 ANR。
        //   整个处理丢到 IO 线程，onReceive 立刻返回（系统允许的广播超时只有 10 秒）。
        val app = ctx.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try { doFire(app) } catch (t: Throwable) {
                AppLog.add("备车：处理异常（${t.javaClass.simpleName}：${t.message ?: ""}）")
            }
        }
    }

    private suspend fun doFire(ctx: Context) {
        val now = System.currentTimeMillis()
        val all = plans().filter { it.on }
        if (all.isEmpty()) {
            AppLog.add("备车：闹钟到点，但没有启用的计划")
            return
        }
        var retry = false
        for (p in all) {
            val t = targetAt(p, now) ?: continue
            if (isArmed(p.id, t / 1000)) continue          // 这一档已经执行过
            val d = now - t
            if (d < -EARLY_MS) continue                    // 系统提前叫醒 → 下面 schedule 重排到 T
            if (d > FIRE_WINDOW_MS) {
                /* ★★★ 3.22.05（用户 diag-20261110-172034）：
                   **这一档早于这条计划的创建时刻 ⇒ 不可能是"漏发"，一个字都别报。**
                   现场：17:11 这一轮 fire 里，一条 07:20 的计划被判「超过 5 分钟补发窗口」，
                   控制日志弹了一条红色「备车未执行（07:20）」—— 可那条计划是下午才建的，
                   早上 07:20 那会儿它根本还不存在。
                   原因：`targetAt` 取的是"离现在最近的一次应执行时刻"，对 07:20 的计划在 17:11
                   看到的就是**今天早上那一档**（已经过去 10 小时）。
                   只要用户白天新建一条早上时刻的计划，当天必然平白收一条失败通知。
                   `Plan.id` 就是创建时刻毫秒（`put()` 里 `System.currentTimeMillis()`），
                   拿它当分界线即可。 */
                if (p.id > 0L && t < p.id) {
                    AppLog.add("备车：计划 #${p.id}（${p.time}）${fmtMs(t)} 这一档早于建计划的时间 → 不算漏发，跳过")
                    continue
                }
                markArmed(p.id, t)                         // 登记，避免每次叫醒重复报
                notifyResult(
                    ctx, "备车未执行（${p.time}）",
                    "到点时没发出去（超过 ${FIRE_WINDOW_MS / 60_000} 分钟补发窗口）",
                    ok = false
                )
                AppLog.add("备车：计划 #${p.id}（${p.time}）${fmtMs(t)} 超过补发窗口 → 放弃")
                continue
            }
            if (!sendNow(ctx, p, t)) retry = true
        }
        if (retry) {
            // 还在补发窗口内：1 分钟后重试（窗口由 targetAt 收口，不会无限重试）
            armAt(ctx, now + 60_000L)
            return
        }
        schedule(ctx)
    }

    /**
     * 这张计划**离 `nowMs` 最近**的一次应执行时刻（可能是刚过去的一档）。
     * ★ 3.21.91：不再在这里做窗口过滤 —— 窗口判断留给 [doFire]，
     *   否则「系统把闹钟推迟到窗口外」这种情况会被静默漏掉，永远不报未执行。
     */
    private fun targetAt(p: Plan, nowMs: Long): Long? {
        val hm = p.time.split(":")
        val hh = hm.getOrNull(0)?.toIntOrNull() ?: return null
        val mm = hm.getOrNull(1)?.toIntOrNull() ?: return null
        if (hh !in 0..23 || mm !in 0..59) return null
        var best = 0L
        for (d in -2..2) {
            val cal = java.util.Calendar.getInstance().apply {
                timeInMillis = nowMs
                add(java.util.Calendar.DAY_OF_YEAR, d)
                set(java.util.Calendar.HOUR_OF_DAY, hh)
                set(java.util.Calendar.MINUTE, mm)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            // Calendar 的 DAY_OF_WEEK：1=周日 … 7=周六；计划里是 ISO 1=周一
            val iso = cal.get(java.util.Calendar.DAY_OF_WEEK).let { if (it == 1) 7 else it - 1 }
            if (!p.days.contains(iso)) continue
            val t = cal.timeInMillis
            if (best == 0L || kotlin.math.abs(t - nowMs) < kotlin.math.abs(best - nowMs)) best = t
        }
        return if (best == 0L) null else best
    }

    /**
     * 到点下发。★★★ 3.21.93（用户 2026-11-10「**本地发送了，为什么不用主界面的
     * 那个开空调指令啊**」）：不再直连 `BydLocal.command`，而是**走主界面同一个
     * `CloudCmdQueue`** —— 队列串行、30 秒超时、车况复核、失败文案、PIN 免密缓存全部一致。
     * 手动能成、备车不能，很大程度就是差在**没走同一条路、没有复核**。
     *
     * @return true = 已发出并登记；false = 失败，调用方 1 分钟后补发
     */
    private suspend fun sendNow(ctx: Context, p: Plan, targetMs: Long): Boolean {
        /* ★★★ 3.24.04（用户 2026-11-17，diag-20261117-083333）：
         *   「我都车开到公司了，他才给我补发」。
         *
         * 现场：08:30 的档 08:33:07 才投递（闹钟被推迟 186s，见 schedule() 的注释）；
         * 而 08:17:15 车就已经自动解锁、08:17:18 档位 1→3（上电），08:33 时人在路上。
         * 也就是说**这一档根本不该再发** —— 人已经在车里吹着空调了，
         * 再补一条 OPENAIR 只是把 30℃ / 20 分钟的设置硬塞给一辆正在开的车。
         *
         * 到点这一下，只认两条「已经不需要备车」的证据：
         *   ① 本地蓝牙车况 2 分钟内有效且 powerGear==3（0x3D 帧，最实时）；
         *   ② 蓝牙没帧就拉一次云端 brief（6 秒预算），engine_on / powerGear 任一为「已上电」。
         * 判不出来（没帧、没网）⇒ 照发，不能因为查不到就把备车废掉。
         */
        if (carAlreadyOn()) {
            markArmed(p.id, targetMs)
            AppLog.add("备车：到点（${p.time}）但车已上电（人在车上 / 已开走）→ 本次跳过，不再开空调")
            notifyResult(
                ctx, "备车跳过（${p.time}）",
                "车已经上电，不需要再开空调（闹钟可能晚到，人已在车里）",
                ok = true
            )
            return true
        }

        /* ★ 3.21.92：用**这条计划自己存的季节**，不再按执行时的日期推断 ——
           用户选了冬，七月份也照样发座椅加热。老计划（season 为空）才按日期兜底。 */
        val summer = p.isSummer(targetMs)
        val q = if (summer) p.summer else p.winter
        val seasonCn = if (summer) "夏" else "冬"
        val late = System.currentTimeMillis() - targetMs
        val lateTxt = if (late > 5_000L) "（晚 ${late / 1000}s 补发）" else ""
        val what = "温度 ${q.temp.toInt()}℃ · ${if (q.cycle == 2) "内循环" else "外循环"} · ${q.minutes} 分钟"

        // ★ 11-1（审查报告）：markArmed 原来在**下发之前**登记 —— 下发失败后
        //   doFire 的 1 分钟重试被 isArmed 挡掉，「补发」永不发生（QL-20261212-001
        //   备车工单同源）。现在挪到 ac_on 下发成功后；失败留在台账外等重试。

        // ① 开空调 —— 与主界面「开空调」完全同一条链路
        /* ★★★ 3.21.96（用户 2026-11-10「手动一点问题都没有，但备车温度就是没有生效」）：
           `Params.temp` 是 **Double**，`toString()` 出来是 `"28.0"`；
           而 WatchCloud.airParams 那一层用的是 `toIntOrNull()` —— `"28.0"` 解析失败 → null
           → 回落 `?: 22` → **备车温度恒为 22℃**，且完全静默（超范围提示只在非 null 时打）。
           手动走的是滑条原始字符串 `"28"`，所以手动正常。账户域用 toDoubleOrNull() 也正常。
           ⇒ 这里必须发整数串 `"28"`。 */
        val r1 = viaQueue("ac_on", linkedMapOf(
            "temp" to q.temp.toInt().toString(),
            "min" to q.minutes.toString(),
            "cycle" to q.cycle.toString(),
        ))
        val ok = r1.first
        val why = r1.second
        AppLog.add(
            "备车：" + seasonCn + "季参数下发" + lateTxt + "（" + p.time + "）→ " +
                if (ok) "成功（" + why.ifBlank { "已下发" } + "）"
                else "失败：" + why.ifBlank { "未知" }
        )
        /* ★★★ 3.22.07（用户 2026-11-10「App 点开空调或者预约空调 30 分钟内直到下次解锁事件期间
           不做媒体蓝牙解锁抑制」）：
           3.21.83 只在**手动开空调**的 onDone 里 arm 了豁免窗口（WebBridge），
           备车走的是 CloudCmdQueue.submit，压根不经过 WebBridge 的 onDone
           ⇒ 预约到点开的空调从来没有起算过窗口，人上车时照样被「媒体抑制·解锁」拦住。
           这里补同一句，来源写「备车」便于对照日志。 */
        if (ok) {
            markArmed(p.id, targetMs)
            /* ★ 3.26.70：同上，媒体抑制专用豁免窗已删。 */
        }
        notifyResult(
            ctx,
            if (ok) "备车已开启（" + p.time + "）" else "备车下发失败（" + p.time + "）",
            what + lateTxt,
            ok = ok,
            /* ★ 3.21.93：失败时把**云端原话**带进去。上一版只写了"温度/循环/时长"，
               真正原因（code=2 / 超时 / 未授权）全被盖掉，用户截图里那条"失败"就看不出为什么。 */
            why = why,
        )

        /* ② 座椅 / 方向盘：独立命令，空调之后补发。
              ★★★ 3.22.03（用户「检查方向盘加热 座椅功能 是否也对齐了」）：
              `chairType` **一次只能指定一个座位**（"1"主驾 / "2"副驾 / "5"方向盘），
              原来把主驾座椅和方向盘塞在同一条里、chairType 固定 "1"，方向盘那部分等于白发。
              现在拆成两条，各带自己的 chairType；**第二条要把主驾的档位原样带上**，
              否则默认值 3（关）会把刚开的主驾加热/通风又关掉。 */
        /* ★★★ 3.24.54：座椅 / 方向盘改成「同一份目标态、只换 chairType」，见 [sendSeatAndWheel]。 */
        val seatFail = sendSeatAndWheel(ctx, q, "备车")
        if (seatFail.isNotEmpty()) {
            AppLog.add("备车：座椅/方向盘未全部下发 —— " + seatFail.joinToString(" · "))
        }

        /* ★★★ 3.22.04：座椅**落地回读**（见 [probeSeatAfter]）。
           ★ 3.24.41：抽成公共函数 —— 卡片 / 一键备车原来没有这一步，
           同一条下发命令在两条线上却只有一条留证据，核对档位时永远缺半边。 */
        probeSeatAfter(q)
        return ok
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.24.54（用户 diag-20261120-091214「备车不开启座椅加热和方向盘加热」）：

       **两条命令带同一份目标态，只换 chairType。**

       两个硬约束撞在一起，逼出这个写法：

         ① `chairType` 一次只能指定一个座位（"1"主驾 / "2"副驾 / "5"方向盘），
            主驾和方向盘必然是**两条命令、两次云端往返**，落地顺序不保证；
         ② 云端要求**整包下发** —— 协议参数表 `SeatClimateParams` 原话：
            "The BYD API requires *all* seat climate values to be sent with every
            command."，所有座位字段一次带全，漏一个判非法。所以"不想动的那一路"
            不能省略，只能填一个值：**0 = 这一路不参与，3 = 去把它关掉**。

       原来的写法是两条各填各的：座椅那条把方向盘填 3（= 关），
       方向盘那条把主驾填 0。两条相隔 0.3 秒落地，谁先到不保证 ——
       等于每发一次都在改用户没要求的东西，"座椅和方向盘都没开"有一半这么来的。

       现在先算出**唯一一份目标态** [base]，两条命令原样复用，只有 chairType 不同。
       谁先落地、谁后落地、云控重试几次，结果都收敛到同一处。
       ══════════════════════════════════════════════════════════════════════ */
    private suspend fun sendSeatAndWheel(
        ctx: Context, q: Params, tag: String, trigger: String = "定时",
    ): List<String> {
        val fail = mutableListOf<String>()
        /* ★★★ 3.26.199（用户 2026-12-11「扫码授权用户点备车，你就直接给他提示」）：
           扫码（watch）域**根本没有座椅/通风/方向盘加热这条指令** —— 手表 App dex 全量扫描
           实锤 commandType 只有 7 个（LOCKDOOR/OPENDOOR/OPENAIR/CLOSEAIR/FINDCAR/
           OPENTRUNK/CLOSETRUNK），VENTILATIONHEATING 不在其中；云端对未知指令照回
           code=0，车端什么都不做 = 假成功（见 3.22.03 注释的反面教训）。
           所以扫码用户只要带了座椅/方向盘意图（1..3，含「关」—— 发了也白发），
           就**不下发**，直接弹提示指路账户登录。空调（OPENAIR）在扫码域是真的，照常发。 */
        val wantsSeat = q.seatHeat in 1..3 || q.seatVent in 1..3 || q.swHeat in 1..3
        if (wantsSeat && CloudRoute.label() == "watch") {
            AppLog.add("$tag：扫码授权通道不支持座椅加热/座椅通风/方向盘加热" +
                "（比亚迪 watch 域无此指令，发了也是假成功）→ 不下发，直接提示用户")
            notifyResult(ctx, "座椅/方向盘未执行（扫码通道）",
                "扫码授权不支持方向盘加热、座椅通风、座椅加热。如需使用，请在 App 内登录比亚迪账户。",
                ok = false, trigger = trigger)
            return fail   // 空列表：调用方不再重复报「未全部开启」，本条提示已足够明确
        }
        /* ★ 3.26.147：直接透传命令尺 —— **0 不参与 / 3 才是关**。
           旧写法 `if (v == 1) 1 else 2` 把 3 折成 2（低），
           方向盘 `if (v > 0) "1"` 更是把「关」折成「开」。 */
        val seatVal = { v: Int -> when (v) { 1 -> 1; 2 -> 2; 3 -> 3; else -> 0 } }
        val heat = seatVal(q.seatHeat).toString()
        val vent = seatVal(q.seatVent).toString()
        val sw = when (q.swHeat) { 1, 2 -> "1"; 3 -> "3"; else -> "0" }   // 1=开 3=关 0=不参与
        /* ★ 副驾不碰：`copilotHeat` 以前没显式传，落到 seatParams 的默认值 **3 = 关**，
           等于每开一次主驾就把副驾关一次。这里显式给 0（不参与）。 */
        val base = linkedMapOf(
            "heat" to heat, "vent" to vent, "swHeat" to sw,
            "copilotHeat" to "0", "copilotVent" to "0",
        )

        /* ★★★ 3.26.204（QL-20261211-018/019 唐 DM-p 座椅不执行）：单意图命令照 DriveLink 实证包对齐。

           背景：唐车主卡片备车「空调/座椅加热/方向盘三条全部已下发给云端」，019 视频=车端一个没动；
           而同一信封（端点/PIN/asyncControl）上的 OPENAIR 空调在唐上真执行 —— 断点收窄到
           VENTILATIONHEATING 的 controlParamsMap 本身。挖掘：官方 APK 静态路死（DEX 加密）、
           pybyd 无此功能；DriveLink Pro（同一套云协议、实车在用）**全程零车型分支**，
           座椅四动作 = VENTILATIONHEATING + 14 键整包，与我们三处差异：

             ① **不带 chairType**（我们发 "1"/"5"；秦L=方向盘的 "5" 在 7 座唐上语义未知）
             ② 非目标通道显式 **3=关**（我们发 0；协议口径 0=「该车无此功能」——
                对通风/副驾加热全存在的唐，可能整包被判非法丢弃）
             ③ remoteMode：**开加热=1，其余动作=0**（我们恒 1；B1/r.java 实证四动作映射）

           所以单意图（只加热 或 只通风）走 DriveLink 实证包；双意图（加热+通风同时）
           维持秦L 实证的双值包（heat/vent 同发 + chairType="1"）不动。 */
        if (q.seatHeat in 1..3 || q.seatVent in 1..3) {
            val lv = when (if (q.seatHeat in 1..3) q.seatHeat else q.seatVent) {
                1 -> "高"; 2 -> "低"; 3 -> "关"; else -> "不动"
            }
            val nm = if (q.seatHeat in 1..3) "座椅加热" else "座椅通风"
            /* 开加热=1，其余（关加热/开通风/关通风）=0 —— DriveLink B1/r.java 实证。 */
            val rMode = if (q.seatHeat in 1..3 && q.seatHeat != 3) "1" else "0"
            val a: LinkedHashMap<String, String> =
                if (q.seatHeat in 1..3 && q.seatVent in 1..3) {
                    /* 双意图：维持秦L 实证形状（remoteMode=1 + 双值 + chairType）。 */
                    LinkedHashMap(base).apply { put("chairType", "1") }
                } else {
                    /* 单意图：DriveLink 实证包 —— 无 chairType、非目标通道显式 3、方向盘 0。 */
                    linkedMapOf(
                        "heat" to (if (q.seatHeat in 1..3) heat else "3"),
                        "vent" to (if (q.seatVent in 1..3) vent else "3"),
                        "copilotHeat" to "3", "copilotVent" to "3",
                        "swHeat" to "0", "remoteMode" to rMode,
                    )
                }
            val r = viaQueue("seat_climate", a)
            if (!r.first) fail.add("$nm 失败（${r.second.ifBlank { "未知" }}）")
            AppLog.add("$tag：$nm$lv 下发（${
                if (q.seatHeat in 1..3 && q.seatVent in 1..3) "双值包 heat=$heat vent=$vent"
                else "DriveLink包 heat=${a["heat"]} vent=${a["vent"]} rMode=$rMode 无chairType"
            }）→ " +
                if (r.first) "成功（${r.second.ifBlank { "已下发" }}）"
                else "失败：${r.second.ifBlank { "未知" }}")
        }
        if (q.swHeat in 1..3) {
            val a = LinkedHashMap(base); a["chairType"] = "5"
            val r = viaQueue("seat_climate", a)
            if (!r.first) fail.add("方向盘加热 失败（${r.second.ifBlank { "未知" }}）")
            AppLog.add("$tag：方向盘加热 下发（${if (sw == "3") "关" else "开"} · chairType=5 · heat=$heat 原样带上，不按掉主驾）→ " +
                if (r.first) "成功（${r.second.ifBlank { "已下发" }}）"
                else "失败：${r.second.ifBlank { "未知" }}")
        }
        return fail
    }

    /**
     * 座椅 / 方向盘下发 **9 秒后**回读车机真实状态，记一行日志。
     *
     * 为什么非要有这一步：命令侧 1=高 / 2=低 / 3=关，状态侧 1=关 / 2=低 / 3=高 ——
     * 两条**相反的尺子**，只靠体感永远定不下来"到底是我发错了还是车没执行"。
     *   · 请求"高"、回读 3 ⇒ 语义一致；
     *   · 请求"高"、回读 1 ⇒ 这台车命令侧其实同向（1=关），映射要整体翻转；
     *   · 回读为空 ⇒ 该车不上报座椅状态，只能靠体感。
     *
     * ★ 3.22.05：不能只调 `BydLocal.brief`（扫码授权用户没有账户，会直接抛异常被吞）。
     *   统一走 [com.qinl.car.pub.cloud.CloudRoute]，**失败也留一行**，不再静默。
     */
    private fun probeSeatAfter(q: Params) {
        if (q.seatHeat <= 0 && q.seatVent <= 0 && q.swHeat <= 0) return
        val wantH = q.seatHeat; val wantV = q.seatVent; val wantS = q.swHeat
        CoroutineScope(Dispatchers.IO).launch {
            try {
                kotlinx.coroutines.delay(9_000L)
                // ★ 3.22.21：统一走 CloudRoute（原来写死"账号走 BydLocal 否则 WatchCloud"）
                val f = com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
                val gh = (f["seat_heat"] as? Number)?.toInt()
                val gv = (f["seat_vent"] as? Number)?.toInt()
                val gs = (f["sw_heat"] as? Number)?.toInt()
                if (gh == null && gv == null && gs == null) {
                    AppLog.add("备车座椅回读：该车未上报座椅状态（只能靠体感）")
                } else {
                    /* ★★★ 3.24.54：**两把尺子不能混用**（上一份诊断就是被这行带偏的）。
                       · 命令侧（我们发出去的）：1=高 2=低 3=关，**0=不参与**
                       · 状态侧（车机回读的）  ：1=关 2=低 3=高，**0=这次没数据**
                       原来把命令值也按状态尺印，于是"发了高档"被打成「请求关」。
                       方向盘更特殊（协议 `StearingWheelHeat`）：
                         状态 **-1/2 = 开，1 = 关，0/3 = 无数据** —— 不是座椅那套高低档。 */
                    fun cmdSeat(v: Int): String = when (v) {
                        1 -> "高(1)"; 2 -> "低(2)"; 3 -> "关(3)"; 0 -> "不参与(0)"; else -> v.toString()
                    }
                    fun cmdSw(v: Int): String = when (v) {
                        1, 2 -> "开(1)"; 3 -> "关(3)"; 0 -> "不参与(0)"; else -> v.toString()
                    }
                    fun stSeat(v: Int?): String = when (v) {
                        1 -> "关(1)"; 2 -> "低(2)"; 3 -> "高(3)"; 0 -> "无数据(0)"
                        null -> "未上报"; else -> "未知($v)"
                    }
                    fun stSw(v: Int?): String = when (v) {
                        -1, 2 -> "开($v)"; 1 -> "关(1)"; 0, 3 -> "无数据($v)"
                        null -> "未上报"; else -> "未知($v)"
                    }
                    AppLog.add(
                        "备车座椅回读（发=命令尺 1高2低3关 ｜ 回=状态尺 1关2低3高）：" +
                            "加热 发${cmdSeat(wantH)} → 车机${stSeat(gh)}｜" +
                            "通风 发${cmdSeat(wantV)} → 车机${stSeat(gv)}｜" +
                            "方向盘 发${cmdSw(wantS)} → 车机${stSw(gs)}｜" +
                            "通道=" + com.qinl.car.pub.cloud.CloudRoute.label()
                    )
                }
            } catch (t: Throwable) {
                AppLog.add("备车座椅回读：取车况失败（${t.javaClass.simpleName}：${t.message ?: ""}）")
            }
        }
    }

    /**
     * ★ 3.24.04：到点这一刻「车已经上电了吗」。
     *
     * 只做一件事 —— 回答是/否，判不出来就回 false（照发）。
     * 证据优先级：本地 0x3D 帧（2 分钟内） > 云端 brief（6 秒预算）。
     *
     * ⚠ 不要在这里改成「查不到就不发」。备车的价值恰恰是「人还没到、车先冷/热起来」，
     *   蓝牙不在线、云端慢都是常态，把它们当成「车已上电」会把整档备车吞掉。
     */
    private suspend fun carAlreadyOn(): Boolean {
        // ① 本地蓝牙车况：0x3D 帧里 powerGear 3 = ON
        try {
            val st = com.qinl.car.pub.bluetooth.BleDirectSession.lastCarCondition
            val at = com.qinl.car.pub.bluetooth.BleDirectSession.lastCarConditionAt
            if (st != null && at > 0L && System.currentTimeMillis() - at <= 120_000L) {
                if ((st.powerGear.toInt() and 0xFF) == 3) {
                    AppLog.add("备车：车况（蓝牙 0x3D，${(System.currentTimeMillis() - at) / 1000}s 前）powerGear=3 → 已上电")
                    return true
                }
            }
        } catch (_: Throwable) {}

        // ② 云端 brief 兜底（判定型：要知道引擎此刻到底启没启，必须真值不吃缓存）
        return try {
            val b = withTimeoutOrNull(6_000L) {
                com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
            } ?: return false
            val on = b["engine_on"] == true ||
                (b["power_gear"] as? Number)?.toInt() == 3 ||
                (b["powerGear"] as? Number)?.toInt() == 3
            if (on) {
                AppLog.add(
                    "备车：车况（云端）powerGear=" + (b["power_gear"] ?: b["powerGear"]) +
                        " engine_on=" + b["engine_on"] + " → 已上电"
                )
            }
            on
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 把一条云端指令交给 [CloudCmdQueue]，并挂起直到有结果。
     *
     * ★ 3.21.93：为什么不直接 `BydLocal.command`？
     *   那么做会绕过：① 串行铁闸（与手动操作同时发会互相打断）；
     *   ② 30 秒超时；③ 车况复核（CloudAckConfirm）；④ 云端业务码 → 中文的统一翻译。
     *   用户的疑问就是「为什么手动行、备车不行」 —— 两者就应该走同一条路。
     *
     * @return first = 是否成功；second = 结果说明（成功时是 note，失败时是原因）
     */
    private suspend fun viaQueue(
        action: String,
        args: Map<String, String>,
    ): Pair<Boolean, String> = suspendCancellableCoroutine { cont ->
        try {
            CloudCmdQueue.submit(action, args, object : CloudCmdQueue.Callback {
                override fun onQueued(id: Int, ahead: Int) {}
                override fun onRunning(id: Int) {}
                override fun onDone(
                    id: Int, ok: Boolean, note: String, detail: String,
                    cancelled: Boolean, costMs: Long
                ) {
                    val why = if (ok) note else detail.ifBlank { note }
                    if (cont.isActive) cont.resume(ok to why)
                }
            })
        } catch (t: Throwable) {
            if (cont.isActive) cont.resume(false to (t.message ?: t.javaClass.simpleName))
        }
    }

    // ── 云端取消 ───────────────────────────────────────────────────────

    /* ★★★ 3.21.89（用户 2026-11-10「**预约记录为什么只能预约一条？要能多次预约**」）：
       原来 `KEY_LAST_ARM` 只存**一条** `"planId|预约时刻秒"` —— 于是：
         · 两条计划先后交给云端，后者覆盖前者 ⇒ 前一条的预约再也取消不掉；
         · 删掉 A 计划时，如果最后一次 armed 是 B，`cancelCloudIfArmed` 直接 return，
           A 在云端那条预约就永远留在车上（用户会看到"删了还在备车"）。
       现在存成一个数组：每条「计划 → 已交给云端的预约时刻」都留档。
       同一张计划也可能有多个未来预约（今天 + 明天都排了），所以按 (planId, targetSec) 成对记。 */

    private fun readArmedList(): MutableList<Pair<Long, Long>> {
        val out = mutableListOf<Pair<Long, Long>>()
        val raw = try { CredentialManager.get(KEY_LAST_ARM, "").trim() } catch (_: Throwable) { "" }
        if (raw.isEmpty()) return out
        try {
            if (raw.startsWith("[")) {
                val a = JSONArray(raw)
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    val id = o.optLong("id", 0L)
                    val t = o.optLong("t", 0L)
                    if (id > 0L && t > 0L) out.add(id to t)
                }
            } else {
                // 兼容 3.21.88 及以前的单条格式 "planId|targetSec"
                val p = raw.split("|")
                val id = p.getOrNull(0)?.toLongOrNull() ?: 0L
                val t = p.getOrNull(1)?.toLongOrNull() ?: 0L
                if (id > 0L && t > 0L) out.add(id to t)
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun writeArmedList(list: List<Pair<Long, Long>>, cloudPlanIds: Set<Long> = emptySet()) {
        val a = JSONArray()
        list.forEach { (id, t) ->
            a.put(JSONObject().apply {
                put("id", id); put("t", t)
                if (cloudPlanIds.contains(id)) put("c", 1)   // ★ 3.21.95：真向云端下过单的才标
            })
        }
        try { CredentialManager.put(KEY_LAST_ARM, a.toString()) } catch (_: Throwable) {}
    }

    /**
     * 只取「确实向云端下过预约单」的那几个时刻（带 `c=1`）。
     * 旧格式（单条 `"id|sec"`）无法区分 —— 它只可能来自 3.21.88 及之前，
     * 那会儿确实是真的下过云端单，所以照旧当成 cloud 处理。
     */
    private fun readArmedCloud(planId: Long): List<Long> {
        val out = mutableListOf<Long>()
        val raw = try { CredentialManager.get(KEY_LAST_ARM, "").trim() } catch (_: Throwable) { "" }
        if (raw.isEmpty()) return out
        try {
            if (raw.startsWith("[")) {
                val a = JSONArray(raw)
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    if (o.optLong("id", 0L) != planId) continue
                    val t = o.optLong("t", 0L)
                    if (t > 0L && o.optInt("c", 0) == 1) out.add(t)
                }
            } else {
                val q = raw.split("|")
                val id = q.getOrNull(0)?.toLongOrNull() ?: 0L
                val t = q.getOrNull(1)?.toLongOrNull() ?: 0L
                if (id == planId && t > 0L) out.add(t)
            }
        } catch (_: Throwable) {}
        return out
    }

    /**
     * 登记「这一档已执行」（防重复发 · 下次计算目标时带着计算）。
     *
     * ★★★ 3.21.95：`cloud` = 这一档**是否真的向云端下过预约单**。
     *   3.21.91 起执行改成本机直发 ac_on，根本没有云端单；但之前无条件写入这张表，
     *   于是删计划时误以为“车上挂着云端预约”，发一次必然失败的 booking_air 取消 → 红字。
     *   扫码版没有账户 ⇒ NotConfigured ⇒ 每次删计划都报「备车取消失败」。
     */
    private fun markArmed(planId: Long, targetMs: Long, cloud: Boolean = false) {
        val t = targetMs / 1000
        val list = readArmedList().filter { !(it.first == planId && it.second == t) }.toMutableList()
        list.add(planId to t)

        /* ★ 3.21.95：把已有的「真下过云端单」标记**原样带回去** ——
           不然下一次 markArmed 会把老记录的 `c=1` 洗掉，那些真实云端单就取消不掉了。 */
        val keepCloud = mutableSetOf<Long>()
        try {
            val raw = CredentialManager.get(KEY_LAST_ARM, "").trim()
            if (raw.startsWith("[")) {
                val a = JSONArray(raw)
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    if (o.optInt("c", 0) == 1) keepCloud.add(o.optLong("id", 0L))
                }
            }
        } catch (_: Throwable) {}
        // ★ 条9（审查报告）：删掉 `else keepCloud.remove(planId)` —— 原来每次到点执行
        //   （cloud=false）重写台账时，都会把历史「真下过云端单」的 c=1 洗掉，
        //   之后删计划误判「没下过云端单」→ 不补发云端取消 → 车上旧预约仍在。
        //   该集合只允许 cloud=true 追加；删除走 clearArmed 清表的自然路径。
        if (cloud) keepCloud.add(planId)

        // 只留未来 2 天内的，别无限长（云端最长 24 小时，留 2 天足够覆盖时区误差）
        val cutoff = System.currentTimeMillis() / 1000 - 2 * 24 * 3600
        val kept = list.filter { it.second > cutoff }.takeLast(20)
        writeArmedList(kept, keepCloud.filter { id -> kept.any { it.first == id } }.toSet())
    }

    /** 这条预约是否**已经交给过云端**（同一 plan + 同一预约时刻）—— 防重发。 */
    private fun isArmed(planId: Long, targetSec: Long): Boolean =
        readArmedList().any { it.first == planId && it.second == targetSec }

    /** 解除这张计划所有「已交给云端」的登记（取消成功与否都解，避免反复尝试）。 */
    private fun clearArmed(planId: Long) {
        val list = readArmedList().filter { it.first != planId }
        writeArmedList(list)
    }

    /**
     * 这张计划若**真的向云端下过单** ⇒ 逐条补发 remoteMode=3（取消）。
     *
     * ★★★ 3.21.95（用户 2026-11-10 诊断包：删一条本地计划却弹「备车取消失败」）：
     *   3.21.91 起备车已经**不再向云端下预约单**（改本机到点直发 ac_on），
     *   却仍在删计划时直接用 `BydLocal.command("booking_air")` 发取消 —— 扫码版没有账户，
     *   必然抛 `NotConfigured`，于是每次删计划都报一条红字「云端请求异常」。
     *
     *   现在：
     *     ① 只看带 `c=1` 的记录（真的向云端下过单）。本地模式产生的记录带 `c=0`
     *       ⇒ 取消列表为空 ⇒ **一个请求都不发、一个错都不报**；
     *     ② 真有云端单时双凭据二选一（账户 → BydLocal；扫码 → WatchCloud）；
     *     ③ 只有**发送真失败**才写 AppLog；不再弹红字通知 —— 用户删的是本地计划，
     *       叫他们去官方 App 确认只会增加困惑。
     */
    fun cancelCloudIfArmed(ctx: Context, planId: Long) {
        val cloudSecs = readArmedCloud(planId)
        clearArmed(planId)
        if (cloudSecs.isEmpty()) return

        val hasAccount = try { BydLocal.isConfigured() } catch (_: Throwable) { false }
        // ★ 3.22.21：宽松版（key 非空即 true）→ 严格版（sign_token 与 encry_token 都在）
        val hasQr = try { com.qinl.car.pub.cloud.CloudRoute.hasWatch() } catch (_: Throwable) { false }
        if (!hasAccount && !hasQr) {
            AppLog.add("备车：计划 #$planId 有 ${cloudSecs.size} 条旧云端预约记录，但无任何云端凭据 → 无法补发取消")
            return
        }

        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            cloudSecs.forEach { t ->
                try {
                    val args = linkedMapOf(
                        "bookingMode" to "3",
                        "bookingTime" to t.toString(),
                    )
                    /* ★ 3.26.208（审查 11-3）：取消统一走 [CloudRoute.command]，删掉自造选线。
                       旧代码 `if (hasAccount) BydLocal else WatchCloud` 只看 isConfigured，
                       不看账号失效判定 —— 账号线已被 markAccountLost 判死时仍硬走账户域，
                       取消必失败且只写一行日志；全局路由的口径是
                       「账户在且未判失效 → account，否则 watch」，错误分类/回落一并沿用。 */
                    val r = com.qinl.car.pub.cloud.CloudRoute.command("booking_air", args)
                    val ok = r["ok"] == true
                    AppLog.add("备车：已向云端发取消（预约 ${fmtMs(t * 1000)}，via ${r["_via"]}）→ " +
                        if (ok) "云端已受理" else "云端返回：${r["detail"] ?: r}")
                } catch (th: Throwable) {
                    AppLog.add("备车：云端取消未发出（${th.javaClass.simpleName}：${th.message ?: ""}）→ 仅记日志")
                }
            }
        }
    }

    // ── 通知 / 文案 ─────────────────────────────────────────────────────

    /**
     * 备车结果落台账 + 通知。
     * ★ 3.21.89：加 `ok` 参数 —— 原来**永远写 ok=true、永远播成功音**，于是
     *   「备车下发失败 / 未执行」在控制日志里也是绿的、还响一声成功音，
     *   用户根本看不出预约到底成没成（这正是"备车到底有没有生效"长期说不清的原因之一）。
     */
    private fun notifyResult(
        ctx: Context, title: String, body: String, ok: Boolean = true, why: String = "",
        /* ★ 3.24.41：原来这里写死 `trigger = "定时"` —— 卡片 / 手动一键备车在控制台账里
           也标成「定时」，与真正的定时计划混在一起，看不出是哪条线发的。 */
        trigger: String = "定时",
    ) {
        /* ★ 3.21.93：失败时把原因接在后面（云端 code 的中文翻译）。
           上一版这里只有 title+body，用户看到「备车下发失败 · 温度 24℃…」根本不知道为什么。 */
        val detail = if (why.isBlank()) "$title · $body" else "$body · $why"
        try {
            CmdLogStore.add(ctx, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = "car_prep",
                cn = "备车", via = "云端", ok = ok, detail = detail,
                costMs = 0, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(ctx)))
        } catch (_: Throwable) {}
        try { ActionFeedback.report(ctx, "ac_on", ok, "备车", detail) } catch (_: Throwable) {}
        try { AppLog.add("备车通知：$detail") } catch (_: Throwable) {}
    }

    private fun dayCn(days: List<Int>): String {
        if (days.size == 7) return "每天"
        if (days.sorted() == listOf(1, 2, 3, 4, 5)) return "工作日"
        if (days.sorted() == listOf(6, 7)) return "周末"
        val n = arrayOf("一", "二", "三", "四", "五", "六", "日")
        return "周" + days.sorted().joinToString("") { n.getOrElse(it - 1) { "" } }
    }

    private fun fmtMs(ms: Long): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        return String.format(
            "%02d-%02d %02d:%02d",
            c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH),
            c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE)
        )
    }
}
