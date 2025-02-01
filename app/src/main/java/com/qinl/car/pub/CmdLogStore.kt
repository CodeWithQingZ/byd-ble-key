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
            AppLog.add(
                "[控制] ${item.cn}｜${item.via}｜${if (item.ok) "成功" else "失败"}｜" +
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
