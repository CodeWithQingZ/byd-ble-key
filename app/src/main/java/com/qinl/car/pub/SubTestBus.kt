package com.qinl.car.pub

/**
 * ★★★ 3.26.21：**订阅测试页的帧总线**（[SubTestActivity] ↔ [com.qinl.car.pub.bluetooth.BleDirectSession]）。
 *
 * 存在的理由：测试页要看到「车机到底回不回、回什么字节」，但它不应该把正式链路的状态机拖进来。
 * 所以这里只做一根**单向、只读**的管子：
 * ```
 * BleDirectSession.onNotify ──frame()──▶ SubTestBus ──▶ SubTestActivity（UI 线程）
 * BleDirectSession.xxx       ──note()───▶
 * ```
 *
 * ## 四条硬约束（用户 2026-11-23 定）
 * 1. **不发任何云端数据** —— 本类不引用 WatchApi / CloudCmdQueue，测试页也不会调它们。
 * 2. **不检测 0x3D** —— `BleDirectSession` 照样把 0x3D 交给正式链路，但**不往这里送**；
 *    测试页唯一会显示 0x3D 的时刻，只有你主动点「查询车况」之后 3 秒内的应答（只显示原文）。
 * 3. **不影响正式订阅** —— 测试页发的订阅帧不碰 `stateSubFrameSentAt` / `stateSubBlocked` /
 *    `stateSubExtraVeto`，车机拒绝也不会把正式订阅停掉。
 * 4. **sink 为空时零成本** —— 页面没打开时每条帧只多一次 `sink != null` 判断。
 */
object SubTestBus {

    interface Sink {
        /** 收到一条下行帧（`pl[0]` = 帧类型）。在 BLE 回调线程上调用，实现方自己转 UI 线程。 */
        fun onFrame(type: Int, pl: ByteArray, ts: Long)

        /** 一条人看的说明（写帧成功/失败、状态变化）。可能在任意线程。 */
        fun onNote(line: String)
    }

    @Volatile
    var sink: Sink? = null

    /** 页面是否在前台（仅用于日志判断，不做任何行为分支）。 */
    @Volatile
    var active: Boolean = false

    /**
     * ★ 只有为 true 时，`0x3D`（CarConditionStatus）才允许进测试页。
     *
     * 用户的硬约束是「**不要检测 0x3D**」—— 所以默认 false，`0x3D` 在 `onNotify` 里
     * 直接被挡在总线外面，测试页看不到任何 0x3D 广播。
     * 唯一放行的场景：你**主动点了「蓝牙查询车况」**，3 秒内等的就是那条应答。
     * 到点自动复位（见 [com.qinl.car.pub.SubTestActivity] 的 armInquiryWindow）。
     */
    @Volatile
    var awaitInquiry3D: Boolean = false

    fun note(line: String) {
        val s = sink ?: return
        try {
            s.onNote(line)
        } catch (_: Throwable) {
        }
    }

    fun frame(type: Int, pl: ByteArray, ts: Long) {
        val s = sink ?: return
        try {
            s.onFrame(type, pl, ts)
        } catch (_: Throwable) {
        }
    }
}
