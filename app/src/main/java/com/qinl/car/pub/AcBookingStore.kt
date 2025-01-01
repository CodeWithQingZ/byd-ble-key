package com.qinl.car.pub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★ 2026-09-29（用户：「添加空调预约记录 可以撤销删除空调预约指令」）
 *
 * **空调预约台账**：每次下发「预约开启」（BOOKINGAIR）都记一条，界面能翻、能撤销、能删除。
 *
 * ⚠ 为什么需要本地台账：比亚迪云端只给「创建预约」这条通道，**没有**
 *   「按时间戳查我刚才那条」的接口（只有 getBookingList 拉全量，且要 bookingId 才能删）。
 *   本机不记下来，用户就完全不知道自己约了几点、约了几次、还能不能撤。
 *
 * ## 撤销到底撤的是什么（说清楚，别让用户误会）
 * 官方协议里 BOOKINGAIR 的 remoteMode 有三个值（pybyd_china/models/control.py 明写）：
 *     1 = 新建   2 = 修改（要 bookingId）   3 = 删除（要 bookingId）
 *   + 官方 APK 里确实有 `control/rc/getBookingList`、`control/rc/getBookingResultList`
 *     两个端点可以拉回 bookingId。
 *   ⇒ **真正的撤销 = getBookingList 拿到 bookingId → remoteMode=3 下发**。
 *   这条链路要等本 App 直连比亚迪云（BydCar）接上之后才走得通；
 *   在那之前，点「撤销」会：① 标记本地记录为已撤销 ② 下发一次「关空调」
 *     —— 预约若已到点启动，能立刻把它关掉；没到点则只清本地记录。
 *   界面文案如实写「已撤销（并已下发关空调）」，不含糊。
 *
 * status：pending = 还没到点 / done = 已执行 / cancelled = 已撤销
 */
object AcBookingStore {

    private const val PREFS = "qinl_acbook"
    private const val KEY = "items"
    private const val MAX = 50

    const val PENDING = "pending"
    const val DONE = "done"
    const val CANCELLED = "cancelled"

    data class Item(
        val id: Long,          // 本地序号（自增）
        val createdAt: Long,   // 记录创建时刻（毫秒）
        val runAtSec: Long,    // 预约执行时刻（Unix 秒）
        val temp: String,      // 设定温度（℃）
        val wind: String,      // 风量档（1-7，空=不带）
        val minutes: String,   // 运行时长
        val status: String,    // PENDING / DONE / CANCELLED
        val via: String,       // 下发通道：云端 / 蓝牙
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("createdAt", createdAt)
            put("runAtSec", runAtSec)
            put("temp", temp)
            put("wind", wind)
            put("minutes", minutes)
            put("status", status)
            put("via", via)
        }

        companion object {
            fun fromJson(o: JSONObject): Item = Item(
                id = o.optLong("id"),
                createdAt = o.optLong("createdAt"),
                runAtSec = o.optLong("runAtSec"),
                temp = o.optString("temp"),
                wind = o.optString("wind"),
                minutes = o.optString("minutes"),
                status = o.optString("status", PENDING),
                via = o.optString("via"),
            )
        }
    }

    private fun read(ctx: Context): MutableList<Item> {
        return try {
            val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
            if (s.isBlank()) return mutableListOf()
            val arr = JSONArray(s)
            val out = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(Item.fromJson(o))
            }
            out
        } catch (_: Throwable) { mutableListOf() }
    }

    private fun write(ctx: Context, list: List<Item>) {
        try {
            val arr = JSONArray()
            for (i in list) arr.put(i.toJson())
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
        } catch (_: Throwable) {}
    }

    fun add(ctx: Context, item: Item) {
        val list = read(ctx)
        list.add(0, item)
        while (list.size > MAX) list.removeAt(list.size - 1)
        write(ctx, list)
    }

    fun nextId(ctx: Context): Long = (read(ctx).maxOfOrNull { it.id } ?: 0L) + 1L

    fun list(ctx: Context): List<Item> = read(ctx)

    fun remove(ctx: Context, id: Long) {
        write(ctx, read(ctx).filter { it.id != id })
    }

    fun setStatus(ctx: Context, id: Long, status: String) {
        val list = read(ctx)
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) {
            list[idx] = list[idx].copy(status = status)
            write(ctx, list)
        }
    }

    /** 到点的自动标记成已执行（界面刷新时调用） */
    fun sweep(ctx: Context) {
        val now = System.currentTimeMillis() / 1000
        val list = read(ctx)
        var dirty = false
        for (i in list.indices) {
            if (list[i].status == PENDING && list[i].runAtSec <= now) {
                list[i] = list[i].copy(status = DONE)
                dirty = true
            }
        }
        if (dirty) write(ctx, list)
    }

    fun toJsonArray(ctx: Context): String {
        sweep(ctx)
        val arr = JSONArray()
        for (i in read(ctx)) arr.put(i.toJson())
        return arr.toString()
    }
}
