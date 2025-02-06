package com.qinl.car.pub

import android.content.Context

/**
 * ★★★ 3.24.36（用户 2026-11-18「用户反映 桌面小卡片的智能空调、开门上电、解锁上电
 *   想开空调，空调温度等配置和首页空调用户预设的值不一样」）：
 *
 * **首页空调预设的后端镜像** —— 卡片按钮 / 自动化链路（CarActionRunner 云端兜底）发
 * `ac_on` 时按这份预设组参数，不再发空参数让云端回落默认 22℃。
 *
 * 数据源与写入方：
 *   · 首页空调面板的 温度滑条 / 内外循环 chips / 时长 chips 每次变动时，
 *     前端经 [com.qinl.car.pub.wui.WebBridge.setAirPreset] 写进来（qinl_runtime 落盘）；
 *   · **没有同步过 ⇒ 返回空 map（= 现状行为，云端默认）**，绝不编一个温度出来。
 *
 * ⚠ 温度必须是**整数字符串**（3.21.96 教训：`"28.0"` 会被 WatchCloud.airParams 的
 *   toIntOrNull 解析失败 → 静默回落 22℃）。落盘时前端传的就是整数串，这里再兜一层。
 */
object AirPreset {

    private const val SP = "qinl_runtime"
    private const val K_TEMP = "air_preset_temp"
    private const val K_CYCLE = "air_preset_cycle"
    private const val K_MIN = "air_preset_min"

    /** 前端同步进来的三个值；都合法才落（任何一个非法就整套不动，避免半套预设）。 */
    fun save(ctx: Context, temp: Int, cycle: Int, min: Int): Boolean {
        if (temp !in 17..33 || min !in 1..60 || cycle !in 1..2) return false
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putInt(K_TEMP, temp)
            .putInt(K_CYCLE, cycle)
            .putInt(K_MIN, min)
            .putLong("air_preset_at", System.currentTimeMillis())
            .apply()
        AppLog.add("空调预设 ▶ 已同步（温度 $temp℃ · ${if (cycle == 2) "内" else "外"}循环 · $min 分钟）—— 卡片/自动化开空调按这份发")
        return true
    }

    /**
     * 动作 → 云端参数。只有 `ac_on` 带预设；其余动作（含 ac_off）返回空 map。
     * 从未同步过（老用户 / 新装）→ 空 map，保持云端默认，行为不变。
     */
    fun args(action: String, ctx: Context?): Map<String, String> {
        if (action != "ac_on" || ctx == null) return emptyMap()
        val p = try {
            ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        } catch (_: Throwable) { return emptyMap() }
        val t = p.getInt(K_TEMP, -1)
        if (t !in 17..33) return emptyMap()     // 没同步过 / 脏数据 → 云端默认
        val c = p.getInt(K_CYCLE, 1).let { if (it == 2) 2 else 1 }
        val m = p.getInt(K_MIN, -1).takeIf { it in 1..60 } ?: 20
        return linkedMapOf(
            "temp" to t.toString(),
            "min" to m.toString(),
            "cycle" to c.toString(),
        )
    }
}
