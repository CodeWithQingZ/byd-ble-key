package com.qinl.car.pub

/**
 * ★★★ 3.26.48（用户 2026-11-24「老钥匙车辆 在解锁这个标签里面加一个可选择按钮
 *   刹车自动上电。前提是车辆必须是熄火状态。踩刹车自动上电。」「0xFA 遥控启停 100% 可以」）：
 *
 * 由 [com.qinl.car.pub.CarStateGate.recordCabin23] 在**刹车按下沿**调用（i6 bit3=0
 * 且 i6≠0x00，3.26.33 口径；沿 = 上一帧未踩、这一帧踩下，唤醒垃圾帧不触发）。
 *
 * ★ 3.26.99：原实现挂在 MicroRemoteGate 里，微动功能整体删除后独立成这个小对象，
 *   判定口径与行为一字未改。
 *
 * 四道前提（任一不满足直接忽略，无日志刷屏）：
 *   ① 「刹车自动上电」开关开（默认关，存 AdvancedConfig `brake.power`）；
 *   ② 老钥匙车（keyFamily=="legacy"）—— DK 车有蓝牙启动 0x02，不需要这条路；
 *   ③ 车辆**熄火**（0x23 i1 电源挡位 == 1 / OFF）；
 *   ④ 20 秒冷却（防刹车点按连发；车真上电后 ③ 自然挡住）。
 *
 * 发送走 [Sink.onBrakePowerNow] —— 3.26.49 起统一走**云端上电**
 * （CarActionRunner "start" + forceCloud，与拉门上电 / 解锁上电同通道）。
 * 失败不重试，下一脚刹车过了冷却还能发。
 */
object BrakeStart {

    interface Sink {
        fun onBrakePowerNow()
    }

    @Volatile
    var sink: Sink? = null

    /** 发一次后这么久内不再发（车真上电后由熄火闸自然挡住）。 */
    private const val COOLDOWN_MS = 20_000L

    @Volatile
    private var cooldownUntil = 0L

    private fun isLegacyCar(): Boolean = try {
        CredentialManager.keyFamily() == "legacy"
    } catch (_: Throwable) {
        false
    }

    /**
     * @param powerGear 0x23 i1 电源挡位原始字节（1 = OFF 熄火）
     */
    fun onBrakePressed(powerGear: Int, now: Long = System.currentTimeMillis()) {
        val on = try { AdvancedConfig.bool("brake.power") } catch (_: Throwable) { false }
        if (!on) return
        if (!isLegacyCar()) return
        if (powerGear != 1) return
        if (now < cooldownUntil) return
        cooldownUntil = now + COOLDOWN_MS
        AppLog.add("[刹车上电] 熄火 + 踩刹车 → 云端上电（与拉门/解锁上电同通道）")
        val s = sink
        if (s != null) {
            try {
                s.onBrakePowerNow()
            } catch (t: Throwable) {
                AppLog.add("[刹车上电] 下发异常：${t.javaClass.simpleName} ${t.message}")
            }
        }
    }
}
