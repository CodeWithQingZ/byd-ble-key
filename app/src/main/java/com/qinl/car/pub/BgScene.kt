package com.qinl.car.pub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★★ 3.20.68（用户 2026-10-30）：「WiFi 和定时 功能 做成一个按钮…这个里面可以设置多场景。
 * 每一个场景选一个 WiFi，每个场景信号值单独设置。定时功能也分多个场景。
 * 这两个都默认是一个场景。但是用户可以点 WiFi 或者定时下面的添加场景，来添加更多的场景。」
 *
 * ══ 为什么要独立一层 ══
 *   3.20.51~3.20.63 的两条配置是**单值**的：`bg_wifi_ssids`（逗号拼的名单 + 一个全局门槛
 *   `bgstop.wifiRssi`）、`bg_sched_off`（一个 "HH:mm-HH:mm"）。
 *   "每个场景各自一个门槛"用单值模型根本表达不了 —— 家里路由器 -50、公司 AP -70，
 *   一个全局门槛必然一头误停一头白扫。所以换成**结构化列表**，一个场景 = 一个 SSID + 它自己的门槛。
 *
 * ══ 兼容（不许让老配置丢） ══
 *   新 key 不存在时，从旧 key 现场迁移：名单拆成多条场景、各自继承那个全局门槛；
 *   定时段转成一条。**迁移结果是读出来的，不是写盘的** —— 读一次算一次，
 *   用户没进设置页改过就一个字节都不落盘（老版本回退也不会看到半新半旧的状态）。
 *
 * ══ 约定 ══
 *   · `ssid` 为空 ⇒ 这条场景是"占位"，不参与判定（刚装上就是这样一条空场景，界面要显示出来）；
 *   · `on` = 这条场景是否启用（界面上的开关）。**判定只认 on=true 且非空的**；
 *   · 判定是"或"：任一场景命中 ⇒ 停扫。
 */
object BgScene {

    private const val PREFS = "qinl_runtime"
    private const val KEY_WIFI = "bg_wifi_scenes"
    private const val KEY_TIME = "bg_sched_scenes"

    /** 旧版单值 key（迁移来源 + 回写目标，保持诊断/快照等老读点不炸）。 */
    private const val KEY_WIFI_LEGACY = "bg_wifi_ssids"
    private const val KEY_TIME_LEGACY = "bg_sched_off"

    /** 场景上限。上限存在的意义不是"省空间"，是防止误触长按/循环点把列表撑到几百条。 */
    const val MAX_SCENES = 8

    /** 默认门槛（= `bgstop.wifiRssi` 的默认值，迁移时也用它）。 */
    const val DEF_RSSI = -70

    data class WifiScene(val ssid: String, val rssi: Int, val on: Boolean) {
        /** 能不能参与判定：启用 + 名字非空。 */
        val usable: Boolean get() = on && ssid.isNotBlank()
    }

    data class TimeScene(val start: String, val end: String, val on: Boolean) {
        val usable: Boolean get() = on && start.isNotBlank() && end.isNotBlank()
    }

    // ────────────────────────── 读 ──────────────────────────

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** WiFi 场景表。**永远不会返回空列表**：没配过 = 一条空场景（界面要有东西可填）。 */
    fun wifi(ctx: Context): List<WifiScene> {
        val raw = try { prefs(ctx).getString(KEY_WIFI, null) } catch (_: Throwable) { null }
        if (raw != null) {
            parseWifi(raw)?.let { return if (it.isEmpty()) listOf(WifiScene("", DEF_RSSI, true)) else it }
        }
        return migrateWifi(ctx)
    }

    /** 定时场景表。同上，至少一条。 */
    fun times(ctx: Context): List<TimeScene> {
        val raw = try { prefs(ctx).getString(KEY_TIME, null) } catch (_: Throwable) { null }
        if (raw != null) {
            parseTimes(raw)?.let { return if (it.isEmpty()) listOf(TimeScene("", "", true)) else it }
        }
        return migrateTimes(ctx)
    }

    /**
     * 旧配置 → 场景表。
     *
     * ⚠ 这里**只读不写**（见类注释）。门槛取 `bgstop.wifiRssi`（3.20.63 的全局门槛），
     *   这样老用户"升级后行为不变"：原来 -70 停扫，现在还是 -70。
     */
    private fun migrateWifi(ctx: Context): List<WifiScene> {
        val def = try { AdvancedConfig.int("bgstop.wifiRssi").coerceIn(-95, -40) } catch (_: Throwable) { DEF_RSSI }
        val legacy = try { prefs(ctx).getString(KEY_WIFI_LEGACY, "") ?: "" } catch (_: Throwable) { "" }
        val list = legacy.split(',').map { it.trim().removePrefix("\"").removeSuffix("\"") }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_SCENES)
            .map { WifiScene(it, def, true) }
        return if (list.isEmpty()) listOf(WifiScene("", def, true)) else list
    }

    private fun migrateTimes(ctx: Context): List<TimeScene> {
        val legacy = try { prefs(ctx).getString(KEY_TIME_LEGACY, "") ?: "" } catch (_: Throwable) { "" }
        val m = Regex("(\\d{1,2}):(\\d{2})\\s*-\\s*(\\d{1,2}):(\\d{2})").find(legacy)
        return if (m == null) {
            listOf(TimeScene("", "", true))
        } else {
            listOf(
                TimeScene(
                    pad(m.groupValues[1]) + ":" + m.groupValues[2],
                    pad(m.groupValues[3]) + ":" + m.groupValues[4],
                    true,
                )
            )
        }
    }

    private fun pad(h: String): String = try {
        val n = h.toInt()
        if (n < 10) "0$n" else n.toString()
    } catch (_: Throwable) {
        h
    }

    // ────────────────────────── 写 ──────────────────────────

    /**
     * 落盘 WiFi 场景（顺带回写旧 key，老读点不会看到"配置没了"）。
     *
     * ⚠ 空 SSID 的场景**也存**（它就是界面上那条"还没填"的占位）。
     *   判定层靠 [WifiScene.usable] 过滤，不靠"列表里有没有"。
     */
    fun saveWifi(ctx: Context, list: List<WifiScene>) {
        val cut = list.take(MAX_SCENES)
        val arr = JSONArray()
        cut.forEach { s ->
            arr.put(
                JSONObject()
                    .put("s", s.ssid.trim())
                    .put("r", s.rssi.coerceIn(-95, -40))
                    .put("on", s.on)
            )
        }
        try {
            val sp = prefs(ctx)
            sp.edit().putString(KEY_WIFI, arr.toString()).apply()
            // 旧 key = 全部启用且非空的 SSID 逗号拼 —— 保持 `bgStopStat` / 诊断 / 存档快照可读
            val legacy = cut.filter { it.usable }.joinToString(",") { it.ssid.trim() }
            sp.edit().putString(KEY_WIFI_LEGACY, legacy).apply()
            // 全局门槛跟着第一条"可用"场景走 —— 老参数项（高级设置页那一行）不至于显示一个
            // 跟实际判定无关的数字。
            cut.firstOrNull { it.usable }?.let {
                AdvancedConfig.set("bgstop.wifiRssi", it.rssi.coerceIn(-95, -40).toString())
            }
        } catch (_: Throwable) {
        }
    }

    fun saveTimes(ctx: Context, list: List<TimeScene>) {
        val cut = list.take(MAX_SCENES)
        val arr = JSONArray()
        cut.forEach { s ->
            arr.put(
                JSONObject()
                    .put("a", s.start.trim())
                    .put("b", s.end.trim())
                    .put("on", s.on)
            )
        }
        try {
            val sp = prefs(ctx)
            sp.edit().putString(KEY_TIME, arr.toString()).apply()
            // 旧 key 只能装一段 ⇒ 取第一条可用的，够老读点用
            val first = cut.firstOrNull { it.usable }
            sp.edit().putString(
                KEY_TIME_LEGACY,
                if (first == null) "" else first.start.trim() + "-" + first.end.trim()
            ).apply()
        } catch (_: Throwable) {
        }
    }

    // ────────────────────────── 解析 / 给前端 ──────────────────────────

    private fun parseWifi(raw: String): List<WifiScene>? = try {
        val arr = JSONArray(raw)
        val out = ArrayList<WifiScene>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                WifiScene(
                    o.optString("s", ""),
                    o.optInt("r", DEF_RSSI).coerceIn(-95, -40),
                    o.optBoolean("on", true),
                )
            )
        }
        out
    } catch (_: Throwable) {
        null
    }

    private fun parseTimes(raw: String): List<TimeScene>? = try {
        val arr = JSONArray(raw)
        val out = ArrayList<TimeScene>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                TimeScene(
                    o.optString("a", ""),
                    o.optString("b", ""),
                    o.optBoolean("on", true),
                )
            )
        }
        out
    } catch (_: Throwable) {
        null
    }

    /** 给前端的 WiFi 场景表（含 `usable`，前端不用自己再判一遍）。 */
    fun wifiJson(ctx: Context): JSONArray {
        val arr = JSONArray()
        wifi(ctx).forEach { s ->
            arr.put(
                JSONObject()
                    .put("ssid", s.ssid)
                    .put("rssi", s.rssi)
                    .put("on", s.on)
                    .put("usable", s.usable)
            )
        }
        return arr
    }

    fun timesJson(ctx: Context): JSONArray {
        val arr = JSONArray()
        times(ctx).forEach { s ->
            arr.put(
                JSONObject()
                    .put("start", s.start)
                    .put("end", s.end)
                    .put("on", s.on)
                    .put("usable", s.usable)
            )
        }
        return arr
    }

    // ────────────────────────── 时间工具 ──────────────────────────

    /** "HH:mm" → 当天第几分钟；格式坏 ⇒ -1。 */
    fun toMin(hhmm: String): Int {
        val m = Regex("^\\s*(\\d{1,2}):(\\d{2})\\s*$").find(hhmm) ?: return -1
        val h = m.groupValues[1].toIntOrNull() ?: return -1
        val mi = m.groupValues[2].toIntOrNull() ?: return -1
        if (h > 23 || mi > 59) return -1
        return h * 60 + mi
    }

    /**
     * 这个时段现在是否生效（支持跨午夜：23:00→06:30）。
     * 边界取闭区间 —— 与旧 `schedPauseActive` 一致，不为这一版悄悄改语义。
     */
    fun timeHit(start: String, end: String, nowMin: Int): Boolean {
        val s = toMin(start)
        val e = toMin(end)
        if (s < 0 || e < 0) return false
        if (s == e) return false          // 0 长度时段 = 空场景（不是"整天"）
        return if (s < e) nowMin in s..e else (nowMin >= s || nowMin <= e)
    }

    /** 当前时刻（当天第几分钟）。 */
    fun nowMin(): Int {
        val c = java.util.Calendar.getInstance()
        return c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
    }

    /**
     * 这个时段的**结束时刻**（epoch ms）。已过则顺延到明天。
     * 用于排"到点恢复扫描"的闹钟 —— 多段场景下要算的是"当前这一段"何时结束。
     */
    fun endEpoch(start: String, end: String): Long {
        val e = toMin(end)
        if (e < 0) return 0L
        val c = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, e / 60)
            set(java.util.Calendar.MINUTE, e % 60)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return c.timeInMillis
    }
}
