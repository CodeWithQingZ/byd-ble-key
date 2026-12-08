package com.qinl.car.pub

import org.json.JSONObject

/**
 * ★ 2026-12-08（逻辑收口）：**空壳判定只留一处**。
 *
 * 改之前这件事在两个文件里各写了一遍，逐字相同：
 *   · `wui/WebBridge.kt`  → `private fun isEmptyShell`
 *   · `widget/CarWidgetProvider.kt` → 同名私有函数，注释里自己写着
 *     "Mirror of WebBridge.isEmptyShell"
 * 两份拷贝没有编译期约束，谁改了哪一份都不会有人知道 —— 而它决定的是
 * "云端这份数据能不能拿来刷界面 / 要不要退避"，桌面小组件和界面各按各的判，
 * 表现就是"界面是对的、桌面卡片显示电量 0"这类对不上号的差异。
 *
 * 逻辑本身**一个字符都没改**（判据故意取得很粗）：
 *   电量 0 + 里程 0 + 不在线 ⇒ 这不是"车没电没跑过"，是云端压根没给数
 *   （触发后车机没上报，回的是 114 字段全 0 的壳，onlineStatus=-1）。
 *   真车不可能同时满足这三条。
 */
object BriefJudge {

    /** 全 0 空壳（云端没上报）不算数据。见 [isEmptyShell] 上方说明。 */
    fun isEmptyShell(b: JSONObject): Boolean {
        val mileage = b.optDouble("mileage", 0.0)
        val battery = b.optDouble("battery", 0.0)
        val online = b.optBoolean("online", false)
        return mileage <= 0.0 && battery <= 0.0 && !online
    }
}
