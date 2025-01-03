package com.qinl.car.pub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 保活在线率统计 —— 用**真实数据**回答「MQTT 到底能不能一直活着」。
 *
 * ★ 为什么要做这个（2026-09-29 用户决定「全部本地化、砍掉服务器」）：
 *   把 MQTT + 比亚迪云客户端搬进 App 之后，小爱语音的可用性就**绑定在手机是否活着**上。
 *   而 Android 上没有任何第三方 App 能保证进程 100% 不死（这是系统限制，不是实现问题）。
 *   所以**不能靠嘴保证**，只能靠数据：本类把每一次「断档」都记下来，
 *   算出一个**在线率**，让用户自己看着数字决定要不要继续依赖手机。
 *
 * 原理（不引入任何新机制，复用现有 60 秒心跳）：
 *   · [beat] 由 BleScanService 的心跳每分钟写一次时间戳（`last_beat_at`）；
 *   · [onProcessStart] 在服务创建时算一次 gap = now - last_beat_at：
 *       - gap ≤ 阈值   → 进程没死透，把这段时间计入**在线**；
 *       - gap > 阈值   → 中间被杀过，超出部分计入**断档**，死亡次数 +1，并记一条事件。
 *   · 在线率 = 在线总时长 / (在线 + 断档)。
 *
 * ⚠ 统计口径是「**进程级**在线率」——正是 MQTT 长连接关心的那个指标
 *   （MQTT 是进程级资源，进程死 socket 即断，见 skill §7.13 注释）。
 */
object UptimeTracker {

    private const val PREFS = "qinl_uptime"
    private const val KEY_LAST_BEAT = "last_beat_at"
    private const val KEY_TOTAL_UP = "total_up_ms"
    private const val KEY_TOTAL_DOWN = "total_down_ms"
    private const val KEY_DEATHS = "death_count"
    private const val KEY_EVENTS = "events"

    /** 事件列表最多留多少条 —— 够看近期趋势即可，避免 SP 无限膨胀 */
    private const val EVENT_MAX = 40

    /**
     * 心跳间隔基准（3.14.125 前与 BleScanService.HEARTBEAT_INTERVAL_MS 对齐的 60 秒）。
     * ★ 3.14.125：周期心跳闹钟已随保活三件套移除 —— UptimeTracker.beat() 改由服务被拉起时打点，
     *   本值仅作为「断档判定」的时间基准保留。
     */
    private const val HEARTBEAT_MS = 60 * 1000L

    /**
     * 判定「死过一次」的 gap 阈值。
     * 取 3 分钟 = 心跳的 3 倍：给 Doze 下心跳延迟留足余量，
     * 避免把「系统把闹钟推迟了几十秒」误判成断档。
     */
    private const val GAP_THRESHOLD_MS = 3 * HEARTBEAT_MS

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 进程（服务）启动时调用 —— 结算上一段会话，并开始本次会话。
     * 放在 [BleScanService.onCreate] 里（已在统计 bootCount 的同一位置）。
     */
    fun onProcessStart(ctx: Context) {
        try {
            val p = sp(ctx)
            val now = System.currentTimeMillis()
            val lastBeat = p.getLong(KEY_LAST_BEAT, 0L)
            val e = p.edit()

            if (lastBeat > 0L) {
                val gap = now - lastBeat
                if (gap <= GAP_THRESHOLD_MS) {
                    // 正常范围内 → 这段算在线（进程只是被重启，没有长时间失联）
                    e.putLong(KEY_TOTAL_UP, p.getLong(KEY_TOTAL_UP, 0L) + gap)
                } else {
                    // 被杀过 → 超出一个心跳的量算断档
                    val down = gap - HEARTBEAT_MS
                    e.putLong(KEY_TOTAL_DOWN, p.getLong(KEY_TOTAL_DOWN, 0L) + down)
                    e.putInt(KEY_DEATHS, p.getInt(KEY_DEATHS, 0) + 1)
                    appendEvent(p, now, down)
                }
            }
            e.putLong(KEY_LAST_BEAT, now).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 心跳打点 —— 由 [BleScanService] 的心跳路径每分钟调用一次。
     * 只更新时间戳；真正的结算在下次 [onProcessStart] 里做（避免频繁写 SP）。
     */
    fun beat(ctx: Context) {
        try {
            sp(ctx).edit().putLong(KEY_LAST_BEAT, System.currentTimeMillis()).apply()
        } catch (_: Throwable) {
        }
    }

    /** 供界面展示的统计快照 */
    fun stats(ctx: Context): JSONObject {
        val out = JSONObject()
        try {
            val p = sp(ctx)
            val now = System.currentTimeMillis()
            val up = p.getLong(KEY_TOTAL_UP, 0L)
            val down = p.getLong(KEY_TOTAL_DOWN, 0L)

            // 本次会话也算进在线（否则刚启动时在线率会偏低）
            val lastBeat = p.getLong(KEY_LAST_BEAT, 0L)
            val curSession = if (lastBeat > 0L && now > lastBeat) now - lastBeat else 0L
            val upAll = up + curSession
            val total = upAll + down

            out.put("ok", true)
            out.put("deaths", p.getInt(KEY_DEATHS, 0))
            out.put("upMs", upAll)
            out.put("downMs", down)
            out.put("totalMs", total)
            out.put("ratePct", if (total > 0) upAll * 100.0 / total else 100.0)

            // 最近 24 小时的断档事件
            val arr = JSONArray(p.getString(KEY_EVENTS, "[]"))
            var n24 = 0
            var d24 = 0L
            val dayAgo = now - 24L * 3600 * 1000
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val at = o.optLong("at")
                if (at >= dayAgo) {
                    n24++
                    d24 += o.optLong("down")
                }
            }
            out.put("breaks24h", n24)
            out.put("downMs24h", d24)

            // 最近一次断档（用于界面显示"上次什么时候断的"）
            if (arr.length() > 0) {
                val lastO = arr.optJSONObject(arr.length() - 1)
                if (lastO != null) {
                    out.put("lastBreakAt", lastO.optLong("at"))
                    out.put("lastBreakMs", lastO.optLong("down"))
                }
            }
        } catch (t: Throwable) {
            out.put("ok", false)
            out.put("err", t.message ?: t.javaClass.simpleName)
        }
        return out
    }

    /** 清空统计（界面提供「重新开始统计」入口 —— 换机/调 ROM 设置后想看干净数据） */
    fun reset(ctx: Context) {
        try {
            sp(ctx).edit()
                .remove(KEY_TOTAL_UP).remove(KEY_TOTAL_DOWN)
                .remove(KEY_DEATHS).remove(KEY_EVENTS)
                .putLong(KEY_LAST_BEAT, System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {
        }
    }

    // ── 内部 ─────────────────────────────────────────────────────────────

    /** 追加一条断档事件（环形，最多 [EVENT_MAX] 条），调用方持有同一份 SP 编辑事务外的读。 */
    private fun appendEvent(p: android.content.SharedPreferences, at: Long, down: Long) {
        try {
            val arr = JSONArray(p.getString(KEY_EVENTS, "[]"))
            arr.put(JSONObject().put("at", at).put("down", down))
            // 超出上限就裁掉最旧的
            val keep = JSONArray()
            val start = if (arr.length() > EVENT_MAX) arr.length() - EVENT_MAX else 0
            for (i in start until arr.length()) keep.put(arr.get(i))
            p.edit().putString(KEY_EVENTS, keep.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    /** 一行人类可读的摘要（进日志 / 通知） */
    fun summaryText(ctx: Context): String {
        val s = stats(ctx)
        if (!s.optBoolean("ok")) return "保活统计：暂无数据"
        val rate = String.format(java.util.Locale.US, "%.2f", s.optDouble("ratePct", 100.0))
        return "保活在线率 $rate%（被杀 ${s.optInt("deaths")} 次 · 近24h断 ${s.optInt("breaks24h")} 次）"
    }
}
