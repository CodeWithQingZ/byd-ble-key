package com.qinl.car.pub

import android.content.Intent
import android.util.Log

/**
 * 开机 / 覆盖安装后把蓝牙守护服务拉回来。
 *
 * ★★★ 2026-09-26 关键修复（用户报「闪退」的头号嫌疑）：
 *   Android 12+ 起，系统**禁止**从 BOOT_COMPLETED / MY_PACKAGE_REPLACED 这类
 *   后台广播里直接调用 startForegroundService()，会抛
 *     ForegroundServiceStartNotAllowedException:
 *       Starting FGS from BOOT_COMPLETED is not allowed
 *   这个异常在广播接收器里没人接 → 进程崩溃 → 用户看到「BYD 控车 已停止运行」。
 *   表现就是「重启手机 / 装完新版本后闪退」。
 *
 *   系统对 FGS 启动限制有一份**豁免清单**，其中「AlarmManager 精确闹钟触发的回调」
 *   是明确豁免的。所以这里不再直接起服务，而是排一个 8 秒后的闹钟，
 *   由 ServiceWatchdogReceiver 去拉（它自己也有 try/catch 兜底）。
 *
 *   另：开机无 UI、无法弹窗申请权限。Android 14 起 connectedDevice 类型的前台服务
 *   必须有 BLUETOOTH_SCAN/BLUETOOTH_CONNECT 运行时授权，否则 startForeground() 抛
 *   SecurityException。所以权限不齐时直接跳过，绝不硬起（用户 2026-09-18 实测崩过）。
 */
class BootReceiver : android.content.BroadcastReceiver() {

    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
        try {
            val a = intent.action ?: return
            if (a != Intent.ACTION_BOOT_COMPLETED && a != Intent.ACTION_MY_PACKAGE_REPLACED) return

            if (!BleScanService.hasPermissions(context)) {
                Log.i("BootReceiver", "自启跳过：缺少蓝牙「附近的设备」权限，请先打开 App 授权")
                return
            }
            // ★ 不直接 startForegroundService（Android 12+ 会崩），改排闹钟走豁免路径。
            ServiceWatchdogReceiver.schedule(context, 8000L)
            Log.i("BootReceiver", "已排定 8 秒后拉起蓝牙守护服务（避开 FGS 后台启动限制）")
        } catch (t: Throwable) {
            // 接收器里绝不能抛出（会被系统记账，累计还会限制广播投递）
            Log.w("BootReceiver", "开机自启安排失败", t)
        }
    }
}
