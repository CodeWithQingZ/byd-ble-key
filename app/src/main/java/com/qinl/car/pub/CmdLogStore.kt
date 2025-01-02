package com.qinl.car.pub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★ 2026-09-29（用户：「添加app控制日志」）
 *
 * **控制日志**：只记「控车动作」这一件事 —— 什么时候、对车下了什么指令、
 * 走的哪条通道（蓝牙 / 云端）、成功还是失败、花了多久、服务器回了什么话。
 *
 * 与 AppLog 的分工：
 *   · AppLog   = 排障用的**运行日志**（扫描、会话、异常……什么都往里塞，只在内存里留 500 行）；
 *   · CmdLog   = 给用户看的**操作台账**，只装控车结果，**持久化到本机**，
 *                杀进程 / 重启手机都还在，界面可以直接翻。
 *
 * ★ 3.14.113（用户：「控制记录 蓝牙的也加入，详细记录 解锁类型 / 信号值 /
 *   手机什么状态 / 返回值 / 用时」）：在原有「通道 + 结果 + 耗时」之外，
 *   每条记录再带上**触发类型**（自动走近 / 自动离开 / 手动）、**信号值**（RSSI）、
 *   **手机当时状态**（亮屏 / 锁屏 / 熄屏）。
 *
 * ⚠ 只存在本机 SharedPreferences 里，不上传、不进任何备份。
 * ⚠ 上限 200 条滚动覆盖（再多就拖慢首屏了）。
 */
object CmdLogStore {

    private const val PREFS = "qinl_cmdlog"
    private const val KEY = "items"
    private const val MAX = 200

    /** 一条控制记录 */
    data class Item(
        val ts: Long,          // 完成时刻（毫秒）
        val action: String,    // lock / unlock / ac_on / booking_air …
        val cn: String,        // 中文动作名
        val via: String,       // 蓝牙直控 / 云端
        val ok: Boolean,
        val detail: String,    // 返回值 / 失败原因（车机或服务器回的原文，已是人话）
        val costMs: Long,      // 用时（毫秒）
        // ── ★ 3.14.113 新增三列 ──
        val trigger: String = "",  // 触发类型：自动·走近 / 自动·离开 / 手动
        val rssi: Int = 0,         // 触发时的信号值 dBm（0 = 无/未知；真实 RSSI 恒为负）
        val phone: String = "",    // 手机当时状态：亮屏 / 锁屏 / 熄屏
        /**
         * ★★★ 3.15.19（#230，用户 2026-10-10）：「云端解锁其实是成功的，但状态显示的是失败」。
         *
         * `ok=false` 其实承载了**两种截然不同**的含义，界面与随日志上传的那行必须分开：
         *   · `uncertain=false` → **真失败**（没下发 / 被风控拦下 / 云端明确报错）；
         *   · `uncertain=true`  → **已下发，但没等到车端执行确认** —— 既不是成功也不是失败。
         *     （`/control/remoteControlResult` 常年只回空载荷 ⇒ 车端终态本来就不一定拿得到，
         *       「没确认」是链路的客观现状，不是"没锁上 / 没解锁"。）
         *
         * 改之前统一记 `失败` ⇒ 台账里一整排「解锁 ✗」，把「已发出、只是没回执」报成了「没解锁」，
         * 用户据此认定云端解锁坏了。现在前端显示**黄色「未确认」**，上传日志那行也写「未确认」。
         *
         * ⚠ 只加字段、不动 `ok` 的既有语义 —— 老记录没有这个键，反序列化默认 false（= 老口径不变）。
         * ⚠ 放在**参数表末尾并带默认值**，任何位置参数调用都不受影响。
         */
        val uncertain: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ts", ts)
            put("action", action)
            put("cn", cn)
            put("via", via)
            put("ok", ok)
            put("detail", detail)
            put("cost", costMs)
            put("trigger", trigger)
            put("rssi", rssi)
            put("phone", phone)
            put("uncertain", uncertain)
        }

        companion object {
            fun fromJson(o: JSONObject): Item = Item(
                ts = o.optLong("ts"),
                action = o.optString("action"),
                cn = o.optString("cn"),
                via = o.optString("via"),
                ok = o.optBoolean("ok"),
                detail = o.optString("detail"),
                costMs = o.optLong("cost"),
                trigger = o.optString("trigger"),
                rssi = o.optInt("rssi", 0),
                phone = o.optString("phone"),
                // ★ 3.15.19（#230）：老记录没有这个键 → false = 老口径（就是"失败"），不变。
                uncertain = o.optBoolean("uncertain", false),
            )
        }
    }

    /**
     * ★ 3.14.113：手机「此刻」的屏幕状态 —— 亮屏 / 锁屏 / 熄屏。
     *   熄屏时 `isInteractive=false`，锁屏但亮着时 `isKeyguardLocked=true`。
     *   用来回答「这次控车发生时手机是什么状态」，判定熄屏/后台链路到底灵不灵。
     */
    fun phoneState(ctx: Context): String = try {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        when {
            pm?.isInteractive != true -> "熄屏"
            km?.isKeyguardLocked == true -> "锁屏"
            else -> "亮屏"
        }
    } catch (_: Throwable) { "未知" }

    fun add(ctx: Context, item: Item) {
        try {
            val list = load(ctx).toMutableList()
            list.add(0, item)                       // 新的在前
            while (list.size > MAX) list.removeAt(list.size - 1)
            val arr = JSONArray()
            for (i in list) arr.put(i.toJson())
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
        } catch (_: Throwable) {}
        // ★★★ 3.14.181（用户 2026-10-08 授权改法「C」）：**台账同时写一行运行日志**。
        //
        //   为什么：控制台账只存本机 SharedPreferences、**不上传**（见文件头注释），
        //   于是「用户报故障 → 我们查不到现场」会一直复发 ——
        //   今天用户发来的那张控制日志截图（锁车 123.2s · `关空调✗→熄火✗→关车窗✗→锁车✗`）
        //   在服务端**一条都查不到**，正是这个原因（该用户 16:34~16:47 的记录从未上传）。
        //
        //   这里补一行紧凑文本进 [AppLog]（内存 500 行），随日志自动上传即可见。
        //   ⚠ 只加日志、不动台账本身的写入逻辑（上面那段一字未改）；
        //   ⚠ 文案控制在 120 字以内，别把 AppLog 的窗口挤满（3.14.168 降噪的教训）。
        try {
            val rssiTxt = if (item.rssi == 0) "--" else "${item.rssi}"
            // ★★★ 3.15.19（#230）：三态 —— 「未确认」既不是成功也不是失败，别再写成「失败」。
            //   现场原文（pub-logs，2026-10-09）：
            //     [控制] 解锁｜蓝牙失败→云端｜失败｜已下发（未收到车端执行确认，请看下车辆状态）｜1767ms
            //   这条被用户读成"云端解锁失败"，实际是"已下发、只是没等到车端回执"。
            val resTxt = when {
                item.ok -> "成功"
                item.uncertain -> "未确认"
                else -> "失败"
            }
            AppLog.add(
                "[控制] ${item.cn}｜${item.via}｜${resTxt}｜" +
                    "${item.detail.take(120)}｜${item.costMs}ms｜信号 ${rssiTxt}｜${item.trigger}｜${item.phone}"
            )
        } catch (_: Throwable) {}
    }

    fun load(ctx: Context): List<Item> {
        return try {
            val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
            if (s.isBlank()) return emptyList()
            val arr = JSONArray(s)
            val out = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(Item.fromJson(o))
            }
            out
        } catch (_: Throwable) { emptyList() }
    }

    fun clear(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
        } catch (_: Throwable) {}
    }

    /** 给前端的 JSON（界面直接翻这个） */
    fun toJsonArray(ctx: Context): String {
        val arr = JSONArray()
        for (i in load(ctx)) arr.put(i.toJson())
        return arr.toString()
    }
}
