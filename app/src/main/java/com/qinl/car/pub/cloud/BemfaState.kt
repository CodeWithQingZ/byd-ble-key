package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog

/**
 * ★★★ 客户需求（2026-10-29）：「巴法云要双向」。
 *
 * ## 现状（改之前是**单向**的）
 *   · 巴法云 → App：一直有 —— 12 张卡 + 自定义卡订阅，收到 `on` 就控车（[BemfaMqtt.handlePublish]）；
 *   · App → 巴法云：**一条都没有** —— `publishPacket` 全仓只有一处调用，就是收到 `on` 之后
 *     把开关自复位成 `off`。也就是说巴法云那边**永远不知道车现在什么状态、指令执行成没成**。
 *   ⇒ 本类补的就是这一个方向：把车况与执行结果推上去。
 *
 * ## 上报到哪
 *   专用状态 topic [TOPIC]（`carstat004`，末三位 004 = 巴法云的传感器类型）。
 *   **不复用车卡 topic**：那些是 `006` 开关型，只认 on/off，塞车况会把卡片的开关语义搞坏。
 *
 * ## 为什么要有 [MIN_GAP_MS] 和"内容不变也要发一次"
 *   · 车况每 0.5 秒都在刷（RSSI）但车况本身变化很慢 ⇒ 原样重发只会白耗流量与电量；
 *   · 可完全不发也不行 —— 巴法云界面会一直停在很旧的值上（小爱做自动化时也会拿旧值）。
 *   ⇒ 两档：**内容变了且距上次 ≥5 秒**立刻发；**内容没变但已过 5 分钟**补发一次保活。
 */
object BemfaState {

    /** 状态 topic（末三位 004 = 传感器型）。要在巴法云账号里真实存在才有意义 —— 见 BemfaCards.ALL。 */
    const val TOPIC = "carstat004"

    /** 内容变化的**最小间隔**（防门反复开关时刷屏 / 刷流量）。 */
    private const val CHANGE_GAP_MS = 5_000L

    /** 内容不变时的**补发间隔**（让巴法云那边不至于停在几小时前的值）。 */
    private const val HEARTBEAT_MS = 300_000L

    @Volatile
    private var lastText = ""

    @Volatile
    private var lastAt = 0L

    /**
     * 车况出口。[b] 就是 [com.qinl.car.pub.byd.BydLocal.toAppBrief] 那份 Map
     * （云端 / 扫码两条线都是它，字段名见那里的 `out["xxx"]`）。
     *
     * ★★★ 3.20.61（用户 2026-10-29 23:1x）：「**八法云状态回传这个按钮没用 删掉**」。
     *   设置页那颗开关（`swBemfaSync`）已删，前端也不再调 `setBemfaSync` ⇒
     *   [com.qinl.car.pub.wui.BleRuntime.bemfaSync] 恒为默认 false，本函数**实际不会发出任何一条**。
     *
     * ★★★ 3.20.83（用户）：「获取完车况卡片**不自动同步**」—— 病根就是上面那道死门
     *   （三条取数线里只有后台扫码线调过 push，还被恒 false 挡死；网页取数 / 卡片刷新
     *   两条线连调用点都没有）。本次把门改成「配了巴法云 UID 就推」，并新增
     *   [notifyBriefChanged] 显式同步总线，三条取数线都改为直推总线。
     *   推送 / 限频 / 建 topic 逻辑原样保留，作为总线的第二道闸（5s 变化窗 / 300s 保活窗）。
     */
    fun push(ctx: Context, b: Map<String, Any?>) {
        try {
            // ★ 3.20.83：门由 `BleRuntime.bemfaSync`（开关已删、恒 false 的死路）
            //   改为「巴法云 UID 非空」—— 没配 UID 推了也没意义，配了就自动同步。
            if (BemfaCards.uid().isEmpty()) return
            if (b["stale"] == true) return          // 陈旧壳（114 字段全 0）不上报，免得把"全 0"当真
            val text = build(b)
            if (text.isEmpty()) return
            val now = System.currentTimeMillis()
            val changed = text != lastText
            val gap = now - lastAt
            if (changed && gap < CHANGE_GAP_MS) return
            if (!changed && gap < HEARTBEAT_MS) return
            if (!BemfaMqtt.isConnected()) return
            if (BemfaMqtt.publish(TOPIC, text)) {
                lastText = text
                lastAt = now
                // 只在"内容真的变了"时落日志，5 分钟一次的心跳不刷日志
                if (changed) AppLog.add("巴法云：状态已上报 $text")
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 拼一行纯 ASCII 的 `key=value`（巴法云、小爱、米家都按纯文本读，
     * 中文在里面会被当字符串值，做自动化取值时不好用，所以一律用数字/英文）。
     *
     * 约定：`1/0` 是布尔，**`-1` = 车机没上报（未知）**，绝不拿 0 冒充"关闭/未锁"。
     */
    private fun build(b: Map<String, Any?>): String {
        fun tri(v: Any?, yes: Int = 2, no: Int = 1): Int = when (v) {
            true -> yes
            false -> no
            else -> -1
        }

        fun int(v: Any?): Int = when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: -1
            else -> -1
        }

        val parts = ArrayList<String>(9)
        // locked：云端语义 2=已锁 1=未锁 ⇒ 这里统一成 1=已锁 0=未锁 -1=未知
        val locked = when (b["locked"]) {
            true -> 1
            false -> 0
            else -> -1
        }
        parts.add("lock=$locked")
        parts.add("door=" + int(b["door_open_n"]))
        parts.add("trunk=" + tri(b["trunk_open"], 1, 0))
        parts.add("win=" + int(b["windows_open_n"]))
        parts.add("soc=" + int(b["battery"]))
        parts.add("rng=" + int(b["ev_range"]))
        parts.add("spd=" + int(b["speed"]))
        parts.add("eng=" + tri(b["engine_on"], 1, 0))
        parts.add("chg=" + tri(b["charging"], 1, 0))
        parts.add("ts=" + (System.currentTimeMillis() / 1000L))
        return parts.joinToString(" ")
    }

    /** 用户点了"状态同步"开关 / 改了 UID ⇒ 清掉指纹，下一次车况立刻上报（不用等 5 分钟）。 */
    fun reset() {
        lastText = ""
        lastAt = 0L
        pendingBrief = null      // ★ 3.20.83：待发的旧车况一并作废（换 UID 后不该把旧车发上去）
    }

    // ── 3.20.83 显式同步总线 ─────────────────────────────────────────────
    //
    //   病根：三条「取车况」线 —— 网页取数（WebBridge.doStatus → saveBrief）、
    //   后台扫码（BleScanService.rememberTempParkBrief）、卡片刷新
    //   （CarWidgetProvider.refreshBrief）—— 拿到车况后都只写
    //   `qinl_runtime/last_brief`，谁也不碰巴法云；全仓唯一的 push 调用点
    //   （后台扫码线）又被恒 false 的 bemfaSync 门挡成死路。
    //   ⇒ 改为显式总线：三条线在取到车况那一刻各自调 [notifyBriefChanged] 直推，
    //   总线内做两层收敛：
    //     · [BUS_MERGE_MS]（250ms）合并窗 —— 窗口内连来的多份车况只派发最新一份
    //       （RSSI / 连环刷新不放大成连环上报）；
    //     · [BUS_MIN_GAP_MS]（1.2s）限流窗 —— 距上次实际派发不足 1.2s 就顺延到窗尾。
    //   派发最终仍走 [push]（5s 变化窗 / 300s 保活窗 / stale 过滤原样保留，作第二道闸），
    //   实际网络写在独立单线程上（[busExec]），主线程 Handler 只做计时。

    /** 合并窗：窗口内的多次取数合并成一次派发（只发最新一份）。 */
    private const val BUS_MERGE_MS = 250L

    /** 限流窗：两次实际派发之间的最小间隔。 */
    private const val BUS_MIN_GAP_MS = 1_200L

    @Volatile
    private var pendingBrief: Map<String, Any?>? = null

    @Volatile
    private var busScheduled = false

    @Volatile
    private var lastBusAt = 0L

    private val busHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val busExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "bemfa-state-bus").apply { isDaemon = true }
    }

    /**
     * 显式同步总线的唯一入口：网页取数 / 后台扫码 / 卡片刷新三条线拿到车况后各调一次。
     * 幂等 —— 同一时刻只挂一个待发任务，新事件只替换待发内容；250ms 后由
     * [dispatchBus] 派发（限流窗内自动顺延到窗尾，仍发最新一份）。
     */
    fun notifyBriefChanged(ctx: Context, b: Map<String, Any?>) {
        try {
            // 没配巴法云 UID 就整个短路（连待发任务都不挂，零开销）
            if (BemfaCards.uid().isEmpty()) return
            pendingBrief = b
            if (busScheduled) return
            busScheduled = true
            busHandler.postDelayed({ dispatchBus(ctx.applicationContext) }, BUS_MERGE_MS)
        } catch (_: Throwable) {
        }
    }

    /** 便于只有 JSON 串的调用方（网页取数线落盘的就是 JSON）走同一总线。 */
    fun notifyBriefJson(ctx: Context, json: String) {
        try {
            if (json.isBlank()) return
            val o = org.json.JSONObject(json)
            val m = LinkedHashMap<String, Any?>()
            val ks = o.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                m[k] = o.opt(k)
            }
            notifyBriefChanged(ctx, m)
        } catch (_: Throwable) {
        }
    }

    /** 到点派发：限流窗内则带着最新 pending 顺延到窗尾；否则交 [push]（后台线程）。 */
    private fun dispatchBus(ctx: Context) {
        busScheduled = false
        val b = pendingBrief ?: return
        val now = System.currentTimeMillis()
        val gap = now - lastBusAt
        if (gap in 0 until BUS_MIN_GAP_MS) {
            // 限流窗内：pendingBrief 保留（期间来的新事件会覆盖它），排到窗尾发最新一份
            if (!busScheduled) {
                busScheduled = true
                busHandler.postDelayed({ dispatchBus(ctx) }, BUS_MIN_GAP_MS - gap)
            }
            return
        }
        pendingBrief = null
        lastBusAt = now
        busExec.execute { push(ctx, b) }
    }
}
