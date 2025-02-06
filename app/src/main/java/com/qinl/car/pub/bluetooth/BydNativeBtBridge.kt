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


    /**
     * 获取标准指令编码
     *
     * ★★★ 3.14.38（用户：「主界面的所有功能优先蓝牙控制你也没有做的啊」）：
     *   这里现在是**主界面所有车控动作的蓝牙码真值来源** —— 不再只当"自检门面"用。
     *   `WebBridge.cmd()` 对每个动作（解锁/锁车/闪灯/寻车/关窗/启动/熄火/空调/尾箱）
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
        /* ★★★ 3.24.24（静态分析 so 实证）：**0xFF 是指令码的「无效」哨兵值，不是命令**。
         *
         *   每个 `getCtrlCode*` / `getCtrl*` 的静态分析都是同一个形状（以
         *   `getCtrlCodeRiseAutoWindow @0x58f50` 为准）：
         *     ```
         *     adrp x8, #0x10f000 ; ldr x8,[x8,#0xf20]   ; 全局 appValid 指针
         *     ldr  w9, [x8]                              ; appValid
         *     cbnz w9, .valid
         *     mov  w8, #0xff                             ; ← appValid==0 → 返回 0xFF
         *   .valid:
         *     mov  w8, #0x0c                             ; ← 真码 0x0C（升窗）
         *     ```
         *   全表 42 个 getCtrlCode* 的真值都在 0x01~0xC0 区间（静态分析逐个验过），
         *   **没有任何一条指令是 0xFF** ⇒ 0xFF 可以安全地当"取不到"。
         *
         *   为什么必须归一：进程刚起 / so 已 dlopen 但 native 还没 init 时 appValid=0，
         *   这一瞬间取到的码**全是 0xFF**。调用方原来用 `in 1..0xFF` 判有效，
         *   0xFF 会被当成合法指令发出去（车机收到未知码，最坏触发相反动作）。
         *   ⇒ 这里统一在源头转成 -1，调用方再判 1..0xFE，双保险。
         */
        fun g(f: () -> Int): Int = runCatching { f() }.getOrDefault(-1).let { if (it == 0xFF) -1 else it }
        return mapOf(
            "TURN_ON_AC" to g { BtJniUtils.getCtrlTurnOnAC() },
            "TURN_OFF_AC" to g { BtJniUtils.getCtrlTurnOffAC() },
            "LOCK" to g { BtJniUtils.getCtrlCodeLock() },
            "UNLOCK_FOUR_DOORS" to g { BtJniUtils.getCtrlCodeUnlockFourDoors() },
            "OPEN_REAR_DOOR" to g { BtJniUtils.getCtrlCodeOpenEleRearDoor() },
            "CLOSE_REAR_DOOR" to g { BtJniUtils.getCtrlCodeCloseEleRearDoor() },
            "RISE_AUTO_WINDOW" to g { BtJniUtils.getCtrlCodeRiseAutoWindow() },
            "FLASH_LIGHT" to g { BtJniUtils.getCtrlCodeFlashLight() },
            "SEARCH_AUTO" to g { BtJniUtils.getCtrlCodeSearchAuto() },
            "START_ENGINE" to g { BtJniUtils.getCtrlCodeStartEngineNotToDrive() },
            "STALL_VEHICLE" to g { BtJniUtils.getCtrlVehicleStalling() }
        )
    }

    private var dumped = false

    /**
     * ★★★ 3.16.74：把官方 so 的车控码表**打进日志**（每个进程只打一次）。
     *
     * 起因（用户 2026-10-21：「解锁熄火上电都测试了啊，只有锁车不行」）：
     *   闪灯实测能行、码是 **0x16**；而 WebBridge 里硬编码的 `0x0a` 是协议导出表的「闪灯鸣笛」推断值。
     *   ⇒ 这张手工标定表本身就有错项，锁车硬编码的 `0x07` 因此同样可疑。
     *   把 so 真值打出来，一次实车就能比出「0x07 到底是不是锁车」。
     */
    fun dumpCodesOnce(why: String) {
        if (dumped) return
        dumped = true
        val m = getCommandCodes()
        val body = m.entries.joinToString(" ") { (k, v) ->
            if (v in 1..0xFE) "$k=0x%02x".format(v) else "$k=--"
        }
        Log.i(TAG, "车控码表（$why）：$body")
        try {
            com.qinl.car.pub.AppLog.add("[码表] 官方 so（$why）：$body")
        } catch (_: Throwable) {
        }
    }
}
