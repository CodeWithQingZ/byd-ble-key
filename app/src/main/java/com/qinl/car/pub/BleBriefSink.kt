package com.qinl.car.pub

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ★★★ 3.21.50（用户 2026-11-06）：「3d 我上次不是说实时接收吗？接收了，为什么不更新 APP 数据和
 *   桌面卡片数据，还有媒体卡片数据？」
 *
 * ## 之前为什么不动
 *   `BleDirectSession.onCarCondition` 收到 0x3D 后**只写内存**（`latestBriefJson` /
 *   `CarStateGate.recordBle` / `Micro3dMonitor`），一行显示层刷新都没有。真正的推送全挂在
 *   `WebBridge.doStatus()` 里，而 `doStatus` 由 WebView 的 `setInterval` 驱动 ——
 *   **WebView 一进后台/息屏，定时器被系统挂起，整条链路就停了**。
 *   而靠近解锁、锁车这些场景恰恰都发生在息屏状态 ⇒ 数据实时到了，界面和卡片却一直是旧的。
 *
 * ## 本类做什么
 *   把「0x3D 已更新」这件事**直接**接到三个出口上，不再等前端轮询：
 *     ① 主界面  → [com.qinl.car.pub.wui.WebBridge.pushBriefFromBle]（实例不在就跳过）
 *     ② 桌面卡片 → `CarWidgetProvider.updateAll`
 *     ③ 媒体卡片 → `BleScanService.requestNotifyRefresh`
 *
 * ## 三条硬约束（与 3.20.68 的省电结论一致，不许改）
 *   ① **落盘先于推送**：卡片和通知读的都是 `qinl_runtime/last_brief`，不先写盘刷了也白刷；
 *   ② **合并成 1.5 秒一拍**：0x3D 是"变化主动推"，开关车窗时一秒好几条，每条都重绘四个
 *      小组件 + 重建通知纯属白耗电；首条即时排，后续合并进来；
 *   ③ **不碰 `last_brief_at`**：那个时间戳代表"云端数据是什么时候拿到的"，蓝牙刷它等于
 *      拿几小时前的电量冒充刚读到的（与 `mergeBleBrief` 同一口径）。
 *
 * ## 与 `WebBridge.mergeBleBrief` 的关系
 *   合并规则完全一致（蓝牙字段覆盖云端同名字段，云端独有的电量/续航/里程全部保留）。
 *   这里读盘写盘而不是用 WebBridge 实例字段，是为了在没有界面时也能工作；
 *   WebBridge 那边下次 `pushBleStatus()` 会再走一遍自己的合并，结果相同，前端按指纹跳过重绘。
 */
object BleBriefSink {

    /** 显示层刷新合并窗（与 `WebBridge.pokeStatusUi` 同值，两处别各调各的）。 */
    private const val UI_MERGE_MS = 1_500L

    private const val PREFS = "qinl_runtime"
    private const val KEY_BRIEF = "last_brief"

    private val handler = Handler(Looper.getMainLooper())
    private val uiPending = AtomicBoolean(false)

    private val uiFlush = Runnable {
        uiPending.set(false)
        val ctx = QinlApp.appContext ?: return@Runnable
        try { com.qinl.car.pub.widget.CarWidgetProvider.updateAll(ctx) } catch (_: Throwable) {}
        try { com.qinl.car.pub.BleScanService.requestNotifyRefresh() } catch (_: Throwable) {}
    }

    /**
     * 0x3D 车况帧到达后调用。**不阻塞、不抛异常**（内部全吞）—— 调用方是 BLE notify 回调线程，
     * 这里任何耗时或异常都不能影响车况解析主流程。
     *
     * @param bleJson `BleDirectSession.latestBriefJson`（与云端同键名的蓝色 brief）
     * @param bleAt   这份读数的时刻
     */
    fun onBleCondition(bleJson: String?, bleAt: Long) {
        if (bleJson.isNullOrBlank() || bleAt <= 0L) return
        try {
            val merged = mergeAndPersist(bleJson, bleAt) ?: return
            // ① 主界面在就推（锁屏/后台时 live 为 null，跳过 —— 回前台会自己拉一次）
            try { com.qinl.car.pub.wui.WebBridge.pushBriefFromBle(merged) } catch (_: Throwable) {}
            // ②③ 卡片 + 通知，1.5 秒合并一拍
            pokeUi()
        } catch (_: Throwable) {
        }
    }

    private fun pokeUi() {
        if (!uiPending.compareAndSet(false, true)) return
        try { handler.postDelayed(uiFlush, UI_MERGE_MS) } catch (_: Throwable) { uiPending.set(false) }
    }

    /* ═══════════════════════════════════════════════════════════════════════════
       ★★★ 3.22.13（用户 2026-11-11「每次获取到车况 云端有效车况 蓝牙车况
       都同步更新到桌面卡片」）

       之前的洞口：云端取到**有效车况**的路径不止 WebBridge.saveBrief 一条 ——
         · 后台扫码线（自动锁车复核 / 临时下车）`BleScanService.rememberTempParkBrief`
           只写盘，指望 QinlApp 的 SP 监听器去推卡片；
         · 锁屏卡 / 通知按钮后的云端真值校正 `CarActionRunner.refreshStateAfterAction`
           只写 CarStateGate + 刷通知，**卡片读的 last_brief 根本没动**。
       监听器是"锦上添花"，不能当唯一通道（3.20.83 已经栽过一次：后台写盘时监听器
       没触发，卡片停在几小时前的数据）。所以这里给云端也开一个**显式出口**，
       落盘 + 卡片 + 通知一次做完，任何取数路径拿到真车况都调它，不再各写各的。
       ═══════════════════════════════════════════════════════════════════════════ */

    /** 云端快照整份覆盖时，允许蓝牙动作态字段优先的窗口（与 WebBridge 原口径一致） */
    private const val BLE_OVERLAY_MS = 30_000L

    /**
     * 蓝牙动作态字段 —— 只有这几类允许覆盖云端。
     *
     * 云端是"车机上一次上报"，物理上一定比直连旧；电量/续航/里程反过来只有云端有。
     * ★ 3.20.87：**故意不含 `air_on`** —— 0x3D 的 airConditionerStatus 只是 AC 档，
     *   空调总开关只能由云端风量判定，放进白名单会把 AC 档当总开关盖掉云端真值。
     */
    val BLE_ACTION_KEYS = arrayOf(
        "locked", "engine_on", "power_gear", "air_con_on", "trunk_open", "gear",
        "windows", "windows_open_n", "windows_known",
        // ★★★ 3.24.24：0x3D 里补出来的 6 个字段（见 BleDirectSession.buildBrief）。
        //   它们**只有蓝牙能给**（云端 brief 没有这些键），进白名单不会盖掉任何云端真值。
        "sunroof_pct", "sunroof_open", "sunroof_loc",
        "hood_open", "trunk_locked", "ready"
    )

    /**
     * 云端快照落盘前，把 30 秒内的蓝牙动作态覆盖上去（`null` 不算读到）。
     * 与 `WebBridge.overlayFreshBle` 同一份实现 —— 那边现在直接委托到这里。
     */
    fun overlayFreshBle(brief: JSONObject) {
        try {
            val j = com.qinl.car.pub.bluetooth.BleDirectSession.latestBriefJson ?: return
            val at = com.qinl.car.pub.bluetooth.BleDirectSession.lastCarConditionAt
            if (at <= 0L || System.currentTimeMillis() - at > BLE_OVERLAY_MS) return
            val ble = JSONObject(j)
            var n = 0
            for (k in BLE_ACTION_KEYS) {
                val v = ble.opt(k)
                if (v == null || v == JSONObject.NULL) continue
                brief.put(k, v)
                n++
            }
            if (n > 0) {
                brief.put("ble_at", at)
                brief.put("merged", true)
            }
        } catch (_: Throwable) {
        }
    }

    /* ═══════════════════════════════════════════════════════════════════════════
       ★★★ 3.24.64（用户 2026-11-20「桌面卡片：为什么老能获取到一部分，另一部分
       获取不到，是我们解析失败了，还是解析成功误少填了一部分？」）

       ## 现象
         卡片「胎压 --」，而电量/续航/里程全正常；App 首页门窗那几行也时不时缺。

       ## 根因（**解析完全成功，是落盘那一步把数组压成了字符串**）
         `BydLocal.toAppBrief` 里这几个字段是 Kotlin `List`：
             tires / tire_temp / doors / windows        （doors_open 是显式 JSONArray，没事）
         Android 的 `org.json.JSONObject.put(String, Object)` **不做类型转换**，直接塞进
         `nameValuePairs`；`toString()` 时 `JSONStringer.value(Object)` 只认 JSONArray /
         JSONObject / Number / Boolean / String，`List` 落到最后的 `string(v.toString())`
         ⇒ 输出成 **字符串** `"tires":"[240, 237, 242, 242]"`，不是数组。

         卡片 `CarWidgetProvider.tireStatus()` 用 `optJSONArray("tires")` 读 ⇒ 类型不符
         返回 null ⇒ 直接 `return "胎压 --"`。前端 `app.js` 的 `b.tires[i]` 拿到的是 `"["`,
         `Number("[")` = NaN ⇒ 四格全 "--"。

       ## 为什么是"有时好、有时坏"
         落盘有两条口径：
           · `WebBridge.doStatus` 走 `putAny()`（`Iterable` → `JSONArray`）⇒ **正确**；
           · 其余 6 处直接 `JSONObject().put(k, v)` ⇒ **压成字符串**：
               BleScanService.rememberTempParkBrief / CarActionRunner ×2 /
               CloudAckConfirm ×2 / WebBridge.applyBriefFromConfirm。
         前台刷新一次就修好，后台扫码线/动作复核一落盘又坏 —— 用户看到的就是"时有时无"。
         更糟的是 `mergeAndPersist` 以磁盘为底、只覆盖蓝牙真读到的键，`tires` 不在
         蓝牙白名单里 ⇒ **字符串版会一直躺在盘上**，直到下一次前台刷新。

       ## 修法（两道）
         ① 所有入口统一走 [mapToJson]（递归 wrap，`Iterable`/数组 → JSONArray），不再裸 put；
         ② [publishCloud] / [mergeAndPersist] 落盘前跑 [heal] —— 把盘上存量那种
            `"tires":"[240, 237, …]"` 就地还原成真数组，用户不用等下一次前台刷新。
       ═══════════════════════════════════════════════════════════════════════════ */

    /** 数组型字段：被裸 put 压成字符串后需要还原的键（与 `BydLocal.toAppBrief` 对齐）。 */
    private val ARRAY_KEYS = arrayOf("tires", "tire_temp", "doors", "windows")

    /**
     * `Map` → `JSONObject`，**递归**把 `Iterable` / 数组转成 `JSONArray`。
     *
     * 存在的唯一理由：`org.json.JSONObject.put(String, Object)` 不会 wrap 集合类型，
     * `List` 会被 `toString()` 变成 `"[a, b]"` 这样一个字符串。凡是「云端 Map → 落盘」的
     * 路径都必须走这里，不许再手写 `for ((k, v) in m) o.put(k, v)`。
     */
    fun mapToJson(m: Map<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in m) {
            try { o.put(k, wrapAny(v)) } catch (_: Throwable) {}
        }
        return o
    }

    private fun wrapAny(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is JSONObject, is JSONArray, is String, is Boolean -> v
        is Number -> if (v is Double && !v.isFinite()) JSONObject.NULL else v
        is Map<*, *> -> {
            val o = JSONObject()
            for ((kk, vv) in v) if (kk is String) o.put(kk, wrapAny(vv))
            o
        }
        is Iterable<*> -> {
            val a = JSONArray()
            for (x in v) a.put(wrapAny(x))
            a
        }
        is Array<*> -> {
            val a = JSONArray()
            for (x in v) a.put(wrapAny(x))
            a
        }
        is IntArray -> JSONArray().also { a -> for (x in v) a.put(x) }
        is LongArray -> JSONArray().also { a -> for (x in v) a.put(x) }
        is DoubleArray -> JSONArray().also { a -> for (x in v) if (x.isFinite()) a.put(x) else a.put(JSONObject.NULL) }
        is BooleanArray -> JSONArray().also { a -> for (x in v) a.put(x) }
        else -> v.toString()
    }

    /**
     * 存量自愈：把已被压成字符串的数组字段就地还原成 `JSONArray`。
     *
     * 只认 [ARRAY_KEYS]，且只在「当前类型是 String 且形如 `[...]`」时动手 ——
     * 真数组原样放过，其它字符串（比如以后某字段真就是字符串）不碰。
     *
     * @return 实际还原了几个键（>0 时调用方可以打一条日志，方便诊断包对账）
     */
    fun heal(o: JSONObject): Int {
        var n = 0
        for (k in ARRAY_KEYS) {
            val raw = o.opt(k) ?: continue
            if (raw is JSONArray) continue
            if (raw !is String) continue
            val arr = parseLooseArray(raw) ?: continue
            try { o.put(k, arr); n++ } catch (_: Throwable) {}
        }
        return n
    }

    /** `"[240, null, 242, 242]"` / `"[true, false]"` → JSONArray；不像数组就返回 null。 */
    private fun parseLooseArray(s: String): JSONArray? {
        val t = s.trim()
        if (t.length < 2 || !t.startsWith("[") || !t.endsWith("]")) return null
        val body = t.substring(1, t.length - 1).trim()
        val a = JSONArray()
        if (body.isEmpty()) return a
        for (part in body.split(",")) {
            val p = part.trim()
            when {
                p.isEmpty() || p == "null" -> a.put(JSONObject.NULL)
                p == "true" -> a.put(true)
                p == "false" -> a.put(false)
                else -> {
                    val d = p.toDoubleOrNull()
                    if (d != null && d.isFinite()) a.put(d) else a.put(p)
                }
            }
        }
        return a
    }

    /**
     * **云端有效车况**的统一出口：落盘 → 桌面卡片 → 通知。
     *
     * @param brief 云端真值（空壳 / stale 一律不落，避免拿"云端没上报"盖掉好数据）
     * @param at    这份读数拿到的时刻（写 `last_brief_at`，语义 = 云端数据何时取到）
     * @return true = 真的落盘并推了
     */
    fun publishCloud(ctx: Context?, brief: JSONObject, at: Long = System.currentTimeMillis()): Boolean {
        if (ctx == null || brief.length() == 0) return false
        return try {
            if (brief.optBoolean("empty", false) || brief.optBoolean("stale", false)) return false
            val c = ctx.applicationContext ?: ctx
            val healed = heal(brief)
            if (healed > 0) {
                // 只在真的修了东西时记一条 —— 修好之后就不会再出现，不刷屏。
                try { AppLog.add("车况落盘自愈：$healed 个数组字段由字符串还原为数组（${
                    ARRAY_KEYS.filter { brief.opt(it) is JSONArray }.joinToString("/")
                }）") } catch (_: Throwable) {}
            }
            overlayFreshBle(brief)
            if (brief.optLong("cloud_at", 0L) <= 0L) brief.put("cloud_at", at)
            val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_BRIEF, brief.toString())
                .putLong("last_brief_at", at)
                .apply()
            // 云端车况是十秒级、低频，不需要 1.5 秒合并窗 —— 直接同步推，省得拖
            try { com.qinl.car.pub.widget.CarWidgetProvider.updateAll(c) } catch (_: Throwable) {}
            try { com.qinl.car.pub.BleScanService.requestNotifyRefresh() } catch (_: Throwable) {}
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 把蓝牙 brief 并进 `last_brief` 并落盘，返回合并后的 JSON。
     *
     * 合并规则与 `WebBridge.mergeBleBrief` 一字不差：以磁盘上的快照为底，只覆盖蓝牙
     * **真的读到**的键（`null` 不算读到）；`src/ble_at/merged` 三个标记照旧写上。
     */
    private fun mergeAndPersist(bleJson: String, bleAt: Long): String? {
        val ctx = QinlApp.appContext ?: return null
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_BRIEF, "") ?: ""
        val base = try {
            if (raw.isBlank()) JSONObject() else JSONObject(raw)
        } catch (_: Throwable) {
            JSONObject()
        }
        // 云端那份的年龄：第一次合并前记下来，之后一直带着（与 mergeBleBrief 一致）
        if (base.optLong("cloud_at", 0L) <= 0L) {
            val at = prefs.getLong("last_brief_at", 0L)
            if (at > 0L) base.put("cloud_at", at)
        }
        // ★ 3.24.64：盘上存量若是被裸 put 压成字符串的数组（tires / doors / windows …），
        //   这里就地还原。否则它以「底」的身份一直留着，蓝牙再怎么合并也修不好。
        heal(base)
        val ble = JSONObject(bleJson)
        val keys = ble.keys()
        var n = 0
        while (keys.hasNext()) {
            val k = keys.next()
            val v = ble.opt(k)
            if (v == null || v == JSONObject.NULL) continue
            base.put(k, v)
            n++
        }
        if (n == 0) return null
        base.put("src", "ble")
        base.put("ble_at", bleAt)
        base.put("merged", true)
        val s = base.toString()
        // 只写 last_brief，**不动 last_brief_at**（见类注释第 ③ 条）
        try { prefs.edit().putString(KEY_BRIEF, s).apply() } catch (_: Throwable) { return null }
        return s
    }
}
