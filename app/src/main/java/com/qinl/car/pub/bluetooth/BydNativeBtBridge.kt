package com.qinl.car.pub.bluetooth

import android.util.Log
import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils

/**
 * 原生比亚迪蓝牙协议与指令封装测试门面
 */
object BydNativeBtBridge {
    private const val TAG = "BydNativeBtBridge"
    private var isLoaded = false

    init {
        try {
            System.loadLibrary("wbsk_crypto_tool")
            System.loadLibrary("JniBtLib")
            isLoaded = true
            Log.i(TAG, "比亚迪原生 JniBtLib / wbsk_crypto_tool 动态库加载成功")
        } catch (t: Throwable) {
            Log.e(TAG, "动态库加载失败: ${t.message}")
        }
    }

    fun isReady(): Boolean = isLoaded

    /**
     * 读取比亚迪车机原厂 BLE 核心 UUID
     */
    fun getBleUuids(): Map<String, String> {
        if (!isLoaded) return emptyMap()
        return mapOf(
            "ServiceUUID" to (runCatching { BtJniUtils.getServiceUUID() }.getOrNull() ?: ""),
            "SendCharacteristicUUID" to (runCatching { BtJniUtils.getSendCharacteristicUUID() }.getOrNull() ?: ""),
            "ReceiveCharacteristicUUID" to (runCatching { BtJniUtils.getReceiveCharacteristicUUID() }.getOrNull() ?: ""),
            "ObdReadServiceUUID" to (runCatching { BtJniUtils.getObdReadServiceUUID() }.getOrNull() ?: ""),
            "ObdWriteServiceUUID" to (runCatching { BtJniUtils.getObdWriteServiceUUID() }.getOrNull() ?: "")
        )
    }

    /**
     * 获取标准指令编码
     *
     * ★★★ 3.14.38（用户：「主界面的所有功能优先蓝牙控制你也没有做的啊」）：
     *   这里现在是**主界面所有车控动作的蓝牙码真值来源** —— 不再只当"自检门面"用。
     *   `WebBridge.cmd()` 对每个动作（解锁/上锁/闪灯/寻车/关窗/启动/熄火/空调/尾箱）
     *   都先来这里取码，取到就走 BLE 直控，取不到（so 未加载 / 返回 ≤0）才回落云端。
     *
     *   为什么以 so 为准、而不是我们手工推断：so 是比亚迪自己发布的实现，
     *   返回值就是车端认的码；手工推断（如协议导出里 0x03 开空调 / 0x08 熄火）
     *   全是"未实车验证"的推测值，盲发可能触发完全相反的动作。
     *
     *   补齐项：3.14.38 新增 `FLASH_LIGHT`（getCtrlCodeFlashLight）——
     *   「只闪灯」此前因协议表里没有单独编码而被迫走云端（同一张表的 0x0a 是"闪灯鸣笛"），
     *   而官方 so 一直都有这个函数（见 byd_jni_exports.txt #132），只是没被桥接进来。
     */
    fun getCommandCodes(): Map<String, Int> {
        if (!isLoaded) return emptyMap()
        return mapOf(
            "TURN_ON_AC" to (runCatching { BtJniUtils.getCtrlTurnOnAC() }.getOrDefault(-1)),
            "TURN_OFF_AC" to (runCatching { BtJniUtils.getCtrlTurnOffAC() }.getOrDefault(-1)),
            "LOCK" to (runCatching { BtJniUtils.getCtrlCodeLock() }.getOrDefault(-1)),
            "UNLOCK_FOUR_DOORS" to (runCatching { BtJniUtils.getCtrlCodeUnlockFourDoors() }.getOrDefault(-1)),
            "OPEN_REAR_DOOR" to (runCatching { BtJniUtils.getCtrlCodeOpenEleRearDoor() }.getOrDefault(-1)),
            "CLOSE_REAR_DOOR" to (runCatching { BtJniUtils.getCtrlCodeCloseEleRearDoor() }.getOrDefault(-1)),
            "RISE_AUTO_WINDOW" to (runCatching { BtJniUtils.getCtrlCodeRiseAutoWindow() }.getOrDefault(-1)),
            "FLASH_LIGHT" to (runCatching { BtJniUtils.getCtrlCodeFlashLight() }.getOrDefault(-1)),
            "SEARCH_AUTO" to (runCatching { BtJniUtils.getCtrlCodeSearchAuto() }.getOrDefault(-1)),
            "START_ENGINE" to (runCatching { BtJniUtils.getCtrlCodeStartEngineNotToDrive() }.getOrDefault(-1)),
            "STALL_VEHICLE" to (runCatching { BtJniUtils.getCtrlVehicleStalling() }.getOrDefault(-1))
        )
    }
}
