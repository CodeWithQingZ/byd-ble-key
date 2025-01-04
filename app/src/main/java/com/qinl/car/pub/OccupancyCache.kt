package com.qinl.car.pub

import org.json.JSONObject

/**
 * 座椅占用（「车内有没有人」）缓存 —— 用户 2026-09-26 指定的解锁/锁车判定链第一优先级：
 *
 *   ① 座椅有人传感器（服务器车况里若能读到）→ 有人时禁止自动锁车
 *   ② 读不到 → 媒体蓝牙抑制（绑定了车机媒体蓝牙才生效）
 *   ③ 都没有 → 按靠近/远离阈值正常判断
 *
 * ★ 为什么是缓存：控车判定在 BLE 扫描线程，实时查车况要 10~30 秒，根本来不及。
 *   所以只能用「最近一次 App 拉车况」的结果（10 分钟内算新鲜），过期一律视为不可读。
 *   比亚迪车况接口是否上报占用字段因车型/固件而异 —— 读不到是常态，本缓存尽力而为。
 */
object OccupancyCache {

    /** true=车内有人 / false=确认无人 / null=暂无数据（判定链跳过本层） */
    @Volatile
    var occupied: Boolean? = null
        private set

    @Volatile
    private var ts: Long = 0L

    /** 结果有效期：超过就算「读不到」，避免拿一小时前的旧数据挡锁车 */
    private val FRESH_MS: Long get() = AdvancedConfig.long("occupancy.freshMs")

    /** 车况里可能的占用字段名（小写包含匹配；命中且值为真 = 有人） */
    private val OCC_KEY_HINTS = listOf("occup", "person", "incar", "in_car", "有人", "seatstate", "seat_state")

    /** 从服务器车况 brief 里找占用字段；找到就更新缓存，找不到不动旧值 */
    fun updateFromBrief(brief: JSONObject?) {
        if (brief == null) return
        try {
            val keys = brief.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val kl = k.lowercase()
                if (OCC_KEY_HINTS.none { kl.contains(it) }) continue
                val v = brief.opt(k) ?: continue
                val truthy = when (v) {
                    is Boolean -> v
                    is Number -> v.toInt() == 1
                    is String -> v == "1" || v.equals("true", true) || v.contains("有人")
                    else -> false
                }
                occupied = truthy
                ts = System.currentTimeMillis()
                return
            }
        } catch (_: Throwable) {
        }
    }

    /** 判定链取用：null = 数据缺失或过期（读不到） */
    fun current(): Boolean? =
        if (ts > 0 && System.currentTimeMillis() - ts <= FRESH_MS) occupied else null

    /**
     * ★ 2026-10-01（F2 修复配套）：清空缓存。
     *   换比亚迪账号 / 换 VIN 时必须调 —— 否则会拿**上一辆车**的座椅占用
     *   去拦**这一辆车**的自动锁车（旧车"有人"→ 新车该锁的不锁）。
     */
    fun clear() {
        occupied = null
        ts = 0L
    }
}
