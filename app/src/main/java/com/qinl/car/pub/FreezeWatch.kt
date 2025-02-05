package com.qinl.car.pub

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject

/**
 * ★★★ 3.22.23（用户 2026-11-12）：「我们软件应该能区分是线程冻结还是进程被杀吧」
 *   →「所以能区分就能准确告诉用户是吧」。
 *
 * ## 判据（物理上成立，不靠猜）
 * 每 [HB_MS] 往 SharedPreferences 落一次"心跳"，同时记三个量：
 *   · `elapsedRealtime()` —— **含深睡**的系统钟（suspend 期间照走）
 *   · `uptimeMillis()`    —— **不含深睡**的 CPU 钟（suspend 期间停走）
 *   · `Process.getStartElapsedRealtime()` —— 进程的出生时刻（进程一换必变）
 *
 * 进程下次醒来（或被新进程读到）时，与上一次心跳对比：
 *
 * | 现象 | 判据 | 结论 |
 * |---|---|---|
 * | 进程换了 | `startEl` 变了 | **被杀 / 被系统回收**（kill -9 没有回调，只能这样抓） |
 * | dEl ≈ dUp 且两者都很大 | `dEl - dUp ≤ [FREEZE_TOL_MS]` | **冻结**：CPU 在走、本进程零执行（App Freezer / cgroup freeze） |
 * | dEl ≫ dUp | `dEl - dUp > FREEZE_TOL_MS` | **深睡**：CPU 停机（Doze / 熄屏 suspend），属正常 |
 * | 两者都小 | — | 正常心跳 |
 *
 * 这就是"冻结 vs 被杀"的分界：**冻结时系统钟和 CPU 钟一起走**（系统活着，只是不给我们 CPU），
 * **被杀时进程身份变了**，而**深睡时只有系统钟走**。三者互斥，不需要任何权限。
 *
 * ## 它不做
 *   · 不保活、不重启服务、不弹窗 —— 只做**如实记账**。
 *     冻→自动重启服务→再冻 是恶性循环，这条明确不做。
 *   · 不参与判定，不写业务状态。
 *
 * 结果进「导出诊断包」（见 [reportText]），用户发出来就能一句说清：
 * 「昨晚有 3 次冻结、1 次被杀」，而不是笼统的"App 没反应"。
 */
object FreezeWatch {

    private const val PREFS = "qinl_freeze_watch"

    private const val K_EL = "hb_el"
    private const val K_UP = "hb_up"
    private const val K_START = "hb_start"
    private const val K_N_FREEZE = "n_freeze"
    private const val K_N_SLEEP = "n_sleep"
    private const val K_N_KILL = "n_kill"
    private const val K_MS_FREEZE = "ms_freeze"
    private const val K_MS_SLEEP = "ms_sleep"
    private const val K_H_2_5 = "h_2_5"
    private const val K_H_5_15 = "h_5_15"
    private const val K_H_15_60 = "h_15_60"
    private const val K_H_60 = "h_60"
    private const val K_LAST_KIND = "last_kind"
    private const val K_LAST_MS = "last_ms"
    private const val K_LAST_AT = "last_at"

    /** 心跳间隔。60 秒足够抓住"几分钟级"的冻结，又不至于自己把电耗光。 */
    private const val HB_MS = 60_000L
    /** 间隔超过这么久才算"异常"（= 漏了至少两拍）。 */
    private const val ANOMALY_MS = 120_000L
    /** 两钟差值在这个范围内 ⇒ 判冻结（超过就是 suspend 造成的，属深睡）。 */
    private const val FREEZE_TOL_MS = 5_000L

    private var prefs: SharedPreferences? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var started = false

    fun init(ctx: Context) {
        if (started) return
        started = true
        val p = try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
        prefs = p
        /* 先结算"上次心跳到这次启动"这段空档 —— 这一段恰恰是最有价值的：
           应用被杀/被冻期间没有人记账，只能靠下次醒来时补这一笔。 */
        classifyAndBook()
        beat()
        schedule()
    }

    private fun schedule() {
        main.postDelayed(object : Runnable {
            override fun run() {
                try {
                    classifyAndBook()
                    beat()
                } catch (_: Throwable) {
                }
                main.postDelayed(this, HB_MS)
            }
        }, HB_MS)
    }

    /** 写当前心跳。 */
    private fun beat() {
        val p = prefs ?: return
        try {
            p.edit()
                .putLong(K_EL, SystemClock.elapsedRealtime())
                .putLong(K_UP, SystemClock.uptimeMillis())
                .putLong(K_START, Process.getStartElapsedRealtime())
                .apply()
        } catch (_: Throwable) {
        }
    }

    private enum class Kind { NONE, FREEZE, SLEEP, KILL }

    /** 结算"上一次心跳 → 现在"这段，按判据归类记账。 */
    private fun classifyAndBook() {
        val p = prefs ?: return
        val lastEl = p.getLong(K_EL, 0L)
        if (lastEl <= 0L) return
        val lastUp = p.getLong(K_UP, 0L)
        val lastStart = p.getLong(K_START, 0L)
        val nowEl = SystemClock.elapsedRealtime()
        val nowUp = SystemClock.uptimeMillis()
        val startEl = Process.getStartElapsedRealtime()

        val gap = nowEl - lastEl
        if (gap < ANOMALY_MS) return            // 正常心跳（或刚启动的那一拍）

        val kind: Kind = when {
            /* 进程出生时刻变了（或比上次心跳还晚）⇒ 中间换过进程 = 被杀/被回收。 */
            startEl != lastStart || startEl > lastEl + 1_000L -> Kind.KILL
            nowUp - lastUp <= gap - FREEZE_TOL_MS -> Kind.SLEEP
            else -> Kind.FREEZE
        }
        val ed = p.edit()
        when (kind) {
            Kind.FREEZE -> ed.putInt(K_N_FREEZE, p.getInt(K_N_FREEZE, 0) + 1)
                .putLong(K_MS_FREEZE, p.getLong(K_MS_FREEZE, 0L) + gap)
            Kind.SLEEP -> ed.putInt(K_N_SLEEP, p.getInt(K_N_SLEEP, 0) + 1)
                .putLong(K_MS_SLEEP, p.getLong(K_MS_SLEEP, 0L) + gap)
            Kind.KILL -> ed.putInt(K_N_KILL, p.getInt(K_N_KILL, 0) + 1)
            Kind.NONE -> return
        }
        /* 间隔分布 —— 光有"几次"看不出严重程度，得知道是 2 分钟还是 6 小时。 */
        when {
            gap >= 60 * 60_000L -> ed.putInt(K_H_60, p.getInt(K_H_60, 0) + 1)
            gap >= 15 * 60_000L -> ed.putInt(K_H_15_60, p.getInt(K_H_15_60, 0) + 1)
            gap >= 5 * 60_000L -> ed.putInt(K_H_5_15, p.getInt(K_H_5_15, 0) + 1)
            else -> ed.putInt(K_H_2_5, p.getInt(K_H_2_5, 0) + 1)
        }
        ed.putString(K_LAST_KIND, kind.name)
            .putLong(K_LAST_MS, gap)
            .putLong(K_LAST_AT, System.currentTimeMillis())
            .apply()

        val what = when (kind) {
            Kind.FREEZE -> "冻结（CPU 在走、本进程零执行）"
            Kind.SLEEP -> "深睡（CPU 停机，正常）"
            Kind.KILL -> "进程重启（被杀 / 被系统回收）"
            Kind.NONE -> ""
        }
        AppLog.add("❄ 保活诊断 ▶ 上次心跳中断 ${fmt(gap)}：$what")
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return when {
            s >= 3600 -> "${s / 3600}h${(s % 3600) / 60}m"
            s >= 60 -> "${s / 60}m${s % 60}s"
            else -> "${s}s"
        }
    }

    /** 诊断包里的那一段。字段少、全内存 + 一次 prefs 读，随时可调。 */
    fun reportText(): String {
        val p = prefs ?: return " （保活诊断未初始化）"
        val nF = p.getInt(K_N_FREEZE, 0)
        val nS = p.getInt(K_N_SLEEP, 0)
        val nK = p.getInt(K_N_KILL, 0)
        val msF = p.getLong(K_MS_FREEZE, 0L)
        val msS = p.getLong(K_MS_SLEEP, 0L)
        val lastKind = p.getString(K_LAST_KIND, "") ?: ""
        val lastMs = p.getLong(K_LAST_MS, 0L)
        val lastAt = p.getLong(K_LAST_AT, 0L)
        val sb = StringBuilder()
        sb.appendLine(" 判据：elapsedRealtime（含深睡）vs uptimeMillis（不含深睡）vs 进程出生时刻")
        sb.appendLine(" 冻结（CPU 在走、本进程零执行）：$nF 次，累计 ${fmt(msF)}")
        sb.appendLine(" 深睡（CPU 停机，正常）        ：$nS 次，累计 ${fmt(msS)}")
        sb.appendLine(" 进程重启（被杀 / 被回收）      ：$nK 次")
        sb.appendLine(
            " 间隔分布：2~5min ${p.getInt(K_H_2_5, 0)} 次 / " +
                "5~15min ${p.getInt(K_H_5_15, 0)} 次 / " +
                "15~60min ${p.getInt(K_H_15_60, 0)} 次 / " +
                ">1h ${p.getInt(K_H_60, 0)} 次"
        )
        if (lastKind.isNotEmpty() && lastAt > 0L) {
            val ago = (System.currentTimeMillis() - lastAt) / 1000
            sb.appendLine(" 最近一次：$lastKind ${fmt(lastMs)}（${ago}s 前）")
        } else {
            sb.appendLine(" 最近一次：暂无异常")
        }
        return sb.toString().trimEnd()
    }

    /** 给界面/桥用的 JSON。 */
    fun statusJson(): String {
        val o = JSONObject()
        val p = prefs
        if (p == null) {
            o.put("ok", 0)
            return o.toString()
        }
        o.put("ok", 1)
        o.put("freezeN", p.getInt(K_N_FREEZE, 0))
        o.put("sleepN", p.getInt(K_N_SLEEP, 0))
        o.put("killN", p.getInt(K_N_KILL, 0))
        o.put("freezeMs", p.getLong(K_MS_FREEZE, 0L))
        o.put("sleepMs", p.getLong(K_MS_SLEEP, 0L))
        o.put("lastKind", p.getString(K_LAST_KIND, "") ?: "")
        o.put("lastMs", p.getLong(K_LAST_MS, 0L))
        return o.toString()
    }
}
