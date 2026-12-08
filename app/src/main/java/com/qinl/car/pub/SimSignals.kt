package com.qinl.car.pub

/**
 * ★★★ 模拟器巡检专用「虚拟信号」钩子（用户 2026-11-18：
 *      「多模拟场景 各种抑制 上车下车 APP所有能涉及到的场景全部模拟一遍
 *        可以使用模拟器 使用虚拟蓝牙信号」）。
 *
 * ## 是什么
 *   一组 `sim.*` 前缀的注入键，让判定链/动作链在**没有真实车机蓝牙**的模拟器上
 *   也能完整跑起来。只有 [com.qinl.car.pub.wui.WebBridge.simSet] 能写这些键
 *   （其它写入口一律拒绝 `sim.` 前缀），界面上没有任何入口，普通用户碰不到。
 *
 * ## 键位一览（值全部走 CredentialManager 字符串存储，空/未设 = 不干预）
 *   sim.carLinked     -1 未设(真实) / 0 强制"车机蓝牙断开" / 1 强制"车机蓝牙连着"
 *                     → 吃它的：inCar()、tempParkLinked()、supAllLinked()、
 *                       停采层 tempPark/mediaSupAll、动作链 7008/7049/7329 三道闸
 *   sim.inCarNow      -1 未设 / 0 强制"不在车内" / 1 强制"在车内"
 *                     → 吃它的：6987/7032 两道车内判定闸 + CabinPresence
 *   sim.tempAway      -1 未设 / 0 强制"临时下车窗口不在" / 1 强制"在"
 *                     → 吃它的：7032 的 tempAwayActive()
 *   sim.acWindow      -1 未设 / 0 强制"空调豁免窗不在" / 1 强制"在"
 *                     → 吃它的：AutoPause 停采层 + 动作链 7008/7049 的 !AcSuppressWindow
 *   sim.linkLostAgoMs ≥0 = 伪造"媒体蓝牙 X 毫秒前断开"（-1 = 真实）
 *                     → 吃它的：7071 媒体断开静默窗、arm() 的布防静默窗
 *   sim.rssi          ≠0 = 本值就是本轮判定采样（0 = 真实）
 *                     → 吃它的：evaluateProximity 的 fusedSample（每轮按"新帧"喂滤波器，
 *                       EMA/中位窗/坡度/滞回全部真实工作）—— 这就是"虚拟蓝牙信号"
 *   sim.frameOk       0 真实 / 1 控车帧假成功 / 2 控车帧假失败
 *                     → 吃它的：sendCommandNoWait + executeSignedCommand 入口
 *                       （cmdBusy 照常占用 ⇒ 解锁上电的 isCtrlBusy 等待链可实测）
 *   sim.frameDelayMs  ≥0 = 假写帧耗时（模拟"上一条指令还在写帧"的碰撞窗口）
 *   sim.mac           非空 = 伪造已绑定车机 MAC（模拟器无真蓝牙广播，认车走不通；
 *                       有了它主循环才进"已绑车"分支、500ms 判定 tick 才会跑起来）
 *
 * ## 原则
 *   · 每个钩子默认值都必须等价于"不存在"—— 真实路径一行行为都不变；
 *   · 只做"改判据读数"，不做"跳过代码段"（闸门顺序本身必须原样跑）。
 */
object SimSignals {

    private fun raw(key: String): String = try {
        CredentialManager.get(key, "").trim()
    } catch (_: Throwable) {
        ""
    }

    /** 通用读取：未设/空 = [def]。 */
    fun int(key: String, def: Int = -1): Int {
        val s = raw(key)
        return if (s.isEmpty()) def else s.toIntOrNull() ?: def
    }

    fun carLinked(): Int = int("sim.carLinked")
    fun inCarNow(): Int = int("sim.inCarNow")
    fun tempAway(): Int = int("sim.tempAway")
    fun acWindow(): Int = int("sim.acWindow")
    fun linkLostAgoMs(): Long = int("sim.linkLostAgoMs", -1).toLong()
    fun rssi(): Int = int("sim.rssi", 0)
    /** ★ 默认必须是 0（0=真实/不干预）—— 3.24.29 曾写成 int() 的默认 -1，
     *  真机上「键未设」返回 -1 ≠ 0 误进 sim 分支，全部蓝牙控车帧假失败（885 发布事故）。 */
    fun frameOk(): Int = int("sim.frameOk", 0)
    fun frameDelayMs(): Long = int("sim.frameDelayMs", 0).toLong()
    fun mac(): String = raw("sim.mac")

    /** 一次清掉全部注入（巡检结束复位，避免带着假信号真用车）。 */
    fun resetAll() {
        for (k in ALL_KEYS) {
            try { CredentialManager.put(k, "") } catch (_: Throwable) {}
        }
        AppLog.add("(sim) 已清除全部虚拟信号")
    }

    val ALL_KEYS = arrayOf(
        "sim.carLinked", "sim.inCarNow", "sim.tempAway", "sim.acWindow",
        "sim.linkLostAgoMs", "sim.rssi", "sim.frameOk", "sim.frameDelayMs",
        "sim.mac",
    )
}
