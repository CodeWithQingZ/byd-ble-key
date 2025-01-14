package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.wui.BleRuntime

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
     *   逻辑一行没改：留着这条路是因为它本来就是"开关打开才工作"的附加功能，
     *   将来要重新开只需把开关加回去，不用重写推送/限频/建 topic。
     *   本次**没有**顺手改成"总是推" —— 那会在他不知情的情况下开始往巴法云发车况。
     */
    fun push(ctx: Context, b: Map<String, Any?>) {
        try {
            if (!BleRuntime.bemfaSync(ctx)) return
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
    }
}
