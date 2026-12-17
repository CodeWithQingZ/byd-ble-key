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

    /**
     * ★★★ 3.20.66（用户 2026-10-30）：「**媒体卡片或者桌面卡片。点击按钮 控制日志必须同步显示**。
     *   然后反映个别按钮点击执行后控制日志没有显示。」
     *
     * 台账一变就通知界面重渲染（WebBridge 在构造时挂上来、destroy 时摘掉）。
     * 改之前控制日志面板只在「进设置页 / 手动点刷新」时读一次 ⇒ 桌面卡片、锁屏媒体卡、
     * 通知栏这些**不经过界面的入口**点了以后，面板里一直看不到新记录，观感就是"没执行"。
     * 挂回调而不是让 CmdLogStore 直接依赖 WebView：本类在包根、要保持可被任何入口调用。
     */
    @Volatile
    private var onChange: (() -> Unit)? = null

    fun setOnChange(cb: (() -> Unit)?) {
        onChange = cb
    }

    private fun fireChange() {
        try {
            onChange?.invoke()
        } catch (_: Throwable) {
        }
    }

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
        /**
         * ★★★ 3.16.14（用户 2026-10-16 质疑）：
         *   「**如果被挡了，为什么被挡的 控车日志里面应该有显示才对吧？**」
         *
         * `skipped=true` = **这次自动控车压根没发起** —— 既不是成功、也不是失败，而是被一道门槛挡下：
         *   服务刚重建的静默期 / 媒体蓝牙抑制 / 锁车冷却 / 车况门控（运行中、已锁）/ 锁车信号回上 /
         *   临时下车豁免 / 走近·离开自动开关关闭 / 云端冷却 / 云端状态未变 …
         *
         * 改之前：这些分支**只写运行日志（AppLog）、一行台账都不落**。而波形上的「锁车/解锁」
         *   竖线是「判定达成（本该发指令）」的标注、与是否真发起控车**完全解耦**（见
         *   BleScanService 3.15.91 注释）—— 于是用户看到「波形有条线、控制日志里啥都没有」，
         *   误以为 App 坏了。
         * 现在：每个「被挡」都把原因落进台账，界面显示**灰色「未执行」**（既非红也非黄）。
         *
         * ⚠ 放在**参数表末尾并带默认值**，任何位置参数调用都不受影响。
         * ⚠ 原生侧写入时**同一原因 60s 内只记一条**（见 BleScanService.logAutoSkipped），避免刷屏。
         */
        val skipped: Boolean = false,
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
            put("skipped", skipped)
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
                // ★ 3.16.14：老记录没有这个键 → false = 「已发起过的动作」，口径不变。
                skipped = o.optBoolean("skipped", false),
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

    /**
     * ★★★ 3.22.01：**就地改判**一条已有记录（按 ts 匹配）。
     *
     * 为什么需要：手动「启动」发出去时只能知道"帧交给蓝牙栈了"，车到底起没起，
     * 要 2~3 秒后拉一次车况才知道。以前的做法是再补一条记录 —— 一条指令变两条，
     * 用户看到的台账就乱了（用户：「你做的不符合的这个逻辑太乱了」）。
     * 现在：发出时落一条（成功），后台复核发现没生效就**把这一条改判**，
     * 台账始终一条指令一行。
     */
    fun updateByTs(
        ctx: Context,
        ts: Long,
        ok: Boolean,
        detail: String,
        uncertain: Boolean = false,
    ) {
        try {
            val list = load(ctx).toMutableList()
            val i = list.indexOfFirst { it.ts == ts }
            if (i < 0) return
            list[i] = list[i].copy(ok = ok, detail = detail, uncertain = uncertain)
            val arr = JSONArray()
            for (x in list) arr.put(x.toJson())
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
            fireChange()
            AppLog.add("[台账] 复核改判 ts=$ts → ${if (ok) "成功" else "未生效"}：$detail")
        } catch (_: Throwable) {}
    }

    fun add(ctx: Context, item: Item) {
        /* ★★★ 3.24.70（用户 2026-11-21）：「**未执行的不再显示到示波器和控制日志中，
           只保留在诊断日志中**」。
           `skipped=true` = 本该动作、但被门槛挡下（静默期 / 冷却 / 车况门控 / 媒体抑制 …），
           既非成功也非失败。这类条目现在**不落台账**：
             · 控制日志列表不再出现灰色「未执行」；
             · 任何读台账的界面（含导出）都看不到它；
             · 但下面那段 [控制] 诊断日志照旧写 —— 诊断包里仍能查到"那一下为什么没动"。
           ⚠ 写入口拦 + [load] 过滤历史残留，双保险。 */
        if (!item.skipped) {
            try {
                val list = load(ctx).toMutableList()
                list.add(0, item)                       // 新的在前
                while (list.size > MAX) list.removeAt(list.size - 1)
                val arr = JSONArray()
                for (i in list) arr.put(i.toJson())
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY, arr.toString()).apply()
            } catch (_: Throwable) {}
        }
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
            // ★★★ 3.16.14：**四态** —— 再加一档「未执行」（被门槛挡下、根本没发起控车）。
            //   顺序要紧：skipped 必须排在 uncertain 之前 —— 被挡的记录 ok=false 但语义是
            //   "没做"，不是"没等到回执"，两者不能混。
            val resTxt = when {
                item.ok -> "成功"
                item.skipped -> "未执行"
                item.uncertain -> "未确认"
                else -> "失败"
            }
            AppLog.add(
                "[控制] ${item.cn}｜${item.via}｜${resTxt}｜" +
                    "${item.detail.take(120)}｜${item.costMs}ms｜信号 ${rssiTxt}｜${item.trigger}｜${item.phone}"
            )
        } catch (_: Throwable) {}
        // ★ 3.24.70：未执行不落台账 ⇒ 也没有"新增"要通知界面，别白刷一次列表。
        if (!item.skipped) fireChange()
    }

    fun load(ctx: Context): List<Item> {
        return try {
            val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
            if (s.isBlank()) return emptyList()
            val arr = JSONArray(s)
            val out = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val it = Item.fromJson(o)
                /* ★★★ 3.24.70：**历史里的「未执行」一并隐藏**（含旧版本已经写进去的）。
                   用户口径是"不再显示"，那就不能只拦新写入 —— 老条目还躺在盘上，
                   控制日志一翻还是能看到一串灰行。
                   这里只过滤不删盘：下一次 [add] 落新记录时会把过滤后的列表整表写回，
                   残留自然被清掉；不落新记录也不影响功能（只是多占几十字节）。 */
                if (it.skipped) continue
                out.add(it)
            }
            out
        } catch (_: Throwable) { emptyList() }
    }

    /**
     * ★★★ 3.16.37（用户 2026-10-18：「失败就是失败，成功就是成功」+「自动锁车后 5 秒调用一次云端
     *   检查车辆状态，没成功就云端兜底」）：**把某一条记录的最终结论改判**。
     *
     * 场景：自动锁车时蓝牙报成功/失败都不算数 —— 5 秒后拉一次云端真车况才是裁决：
     *   · 云端说已锁 ⇒ 这条记**成功**（不管蓝牙当时怎么报）；
     *   · 云端说没锁 ⇒ 云端兜底再发一次，按兜底结果记**成功/失败**。
     * 改判后就地覆盖 `ok / via / detail`，**不新增一条** —— 台账一条记录只留最终真相，
     * 用户不会看到"先失败后成功"两条互相打架。
     *
     * @param ts     原记录的时间戳（[add] 时用的同一个值）
     * @param ok     最终结论
     * @param via    最终通道（如「蓝牙联动→云端兜底」）
     * @param detail 最终说明
     * @param costMs ★ 3.20.20（用户 2026-10-25 定案）：耗时改判 —— 自动复核链路的耗时
     *   是「蓝牙指令发出 → 云端复核结果落笔」全程；传 -1 = 不更新（旧调用方行为不变）。
     */
    fun revise(
        ctx: Context,
        ts: Long,
        ok: Boolean,
        via: String,
        detail: String,
        costMs: Long = -1L,
        /* ★★★ 3.25.10（用户 2026-11-22）：第四态必须能从 revise 传进来。
           原来这里硬写 `uncertain = false` —— 复核分支传 `ok = claim`
           （claim = 锁车帧发没发出去）就成了绿色「成功」，而正文写着
           「复核未成功」，自相矛盾。现在调用方可以明确说「已下发、但没确认」。 */
        uncertain: Boolean = false,
    ) {
        try {
            val list = load(ctx).toMutableList()
            val idx = list.indexOfFirst { it.ts == ts }
            if (idx < 0) return
            val old = list[idx]
            list[idx] = old.copy(
                ok = ok, via = via, detail = detail,
                costMs = if (costMs >= 0) costMs else old.costMs,
                uncertain = uncertain, skipped = false,
            )
            val arr = JSONArray()
            for (i in list) arr.put(i.toJson())
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
            try {
                AppLog.add("[控制·复核] ${old.cn}｜$via｜${if (ok) "成功" else "失败"}｜${detail.take(100)}")
            } catch (_: Throwable) {}
        } catch (_: Throwable) {}
        fireChange()
    }

    /**
     * ★★★ 3.20.11（用户 2026-10-25：「云端操作什么都是未回执，改」）：
     *   **按「动作 + 时间窗」改判**，不需要调用方预先知道那条记录的 `ts`。
     *
     * 为什么需要它（与 [revise] 的分工）：
     *   · [revise] 要求传**精确的 ts** —— 调用方自己写台账时顺手把 ts 存下来（BleScanService
     *     的自动复核就是这种：`logTs` 一直在手边）。
     *   · 而云控的台账是**各调用方在 onDone 回调里各自写的**（CarActionRunner / WebBridge /
     *     BleScanService 三条路，ts 是它们各自 `System.currentTimeMillis()`），
     *     队列拿不到那个 ts ⇒ 只能按「动作 + 时间窗」反查。
     *
     * 时间窗取 `[onDone-50ms, onDone+3s]`：台账必然是 onDone **之后**几毫秒内写的；
     * 3 秒的余量覆盖慢机器 / 主线程排队的极端情况。窗口内**取最新一条**（list 是倒序存的，
     * 第一个命中的就是最新的），所以「1 秒内连点两次同动作」也不会改错到上一条。
     *
     * @return true = 真改到了一条；false = 窗口内没找到（调用方据此决定要不要再等一轮）
     */
    fun reviseRecent(
        ctx: Context,
        action: String,
        fromTs: Long,
        toTs: Long,
        ok: Boolean,
        via: String,
        detail: String,
        uncertain: Boolean = false,
    ): Boolean {
        return try {
            val list = load(ctx).toMutableList()
            val idx = list.indexOfFirst {
                it.action == action && it.ts in fromTs..toTs
            }
            if (idx < 0) return false
            val old = list[idx]
            list[idx] = old.copy(
                ok = ok, via = via, detail = detail,
                uncertain = uncertain && !ok, skipped = false,
            )
            val arr = JSONArray()
            for (i in list) arr.put(i.toJson())
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
            try {
                val resTxt = when {
                    ok -> "成功"
                    uncertain -> "未确认"
                    else -> "失败"
                }
                AppLog.add("[控制·复核] ${old.cn}｜$via｜$resTxt｜${detail.take(100)}")
            } catch (_: Throwable) {}
            // ★ 14-1（审查报告）：改判也推前端 —— 原来只有 add/clear 会 fireChange，
            //   复核改判（成功↔失败↔未确认）后界面与卡片停在旧结论。
            fireChange()
            true
        } catch (_: Throwable) { false }
    }

    fun clear(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
        } catch (_: Throwable) {}
        fireChange()
    }

    /** 给前端的 JSON（界面直接翻这个） */
    fun toJsonArray(ctx: Context): String {
        val arr = JSONArray()
        for (i in load(ctx)) arr.put(i.toJson())
        return arr.toString()
    }
}
