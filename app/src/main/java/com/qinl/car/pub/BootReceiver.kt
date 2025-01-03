package com.qinl.car.pub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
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
 *   系统对 FGS 启动限制有一份**豁免清单**，其中「AlarmManager 闹钟持有的
 *   PendingIntent.getForegroundService」是明确豁免的 —— 由系统在闹钟到点时替我们启动前台服务，
 *   不走「App 从后台启动 FGS」这条路。所以这里排一个 8 秒后的闹钟，指向 BleScanService。
 *
 * ★★★ 3.14.125（方案二瘦身）：原先这里调用 `ServiceWatchdogReceiver.schedule()`，
 *   但该心跳看门狗已随保活三件套（双进程互拉 / 心跳闹钟 / 唤醒协议）一并移除。
 *   为保住「开机自启」这一项成本极低、收益明确的能力，把「排一次 FGS 豁免闹钟」的写法
 *   **内联**到本接收器 —— 它只在开机/升级时排**一次**，不是周期性心跳，几乎零开销。
 *
 *   另：开机无 UI、无法弹窗申请权限。Android 14 起 connectedDevice 类型的前台服务
 *   必须有 BLUETOOTH_SCAN/BLUETOOTH_CONNECT 运行时授权，否则 startForeground() 抛
 *   SecurityException。所以权限不齐时直接跳过，绝不硬起（用户 2026-09-18 实测崩过）。
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"

        /** 与旧心跳闹钟不冲突的独立 requestCode */
        private const val REQUEST_CODE = 3100

        /** 开机后稍等几秒再拉服务 —— 等系统蓝牙栈就绪，避开开机瞬间的资源争抢。 */
        private const val DELAY_MS = 8000L

        /** 只用于日志辨识的 action（服务端 onStartCommand 不区分它） */
        const val ACTION_BOOT_START = "com.qinl.car.pub.BOOT_START"
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            val a = intent.action ?: return
            if (a != Intent.ACTION_BOOT_COMPLETED && a != Intent.ACTION_MY_PACKAGE_REPLACED) return

            if (!BleScanService.hasPermissions(context)) {
                Log.i(TAG, "自启跳过：缺少蓝牙「附近的设备」权限，请先打开 App 授权")
                return
            }
            scheduleStart(context)
        } catch (t: Throwable) {
            // 接收器里绝不能抛出（会被系统记账，累计还会限制广播投递）
            Log.w(TAG, "开机自启安排失败", t)
        }
    }

    /**
     * 用「AlarmManager → PendingIntent.getForegroundService」的**系统豁免路径**延迟拉起服务。
     *
     * 用 `setAndAllowWhileIdle`（不是 setExactAndAllowWhileIdle）—— 它不需要
     * SCHEDULE_EXACT_ALARM 授权，Doze 下同样能唤醒，只是时间有几秒偏差；
     * 对「开机后把服务拉起来」这个用途完全够用，也省掉一个权限。
     */
    private fun scheduleStart(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val i = Intent(ctx, BleScanService::class.java).setAction(ACTION_BOOT_START)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(ctx, REQUEST_CODE, i, flags)
            } else {
                PendingIntent.getService(ctx, REQUEST_CODE, i, flags)
            }
            val triggerAt = System.currentTimeMillis() + DELAY_MS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            Log.i(TAG, "已排定 ${DELAY_MS / 1000}s 后拉起蓝牙守护服务（FGS 豁免路径）")
        } catch (t: Throwable) {
            Log.w(TAG, "排定自启闹钟失败", t)
        }
    }
}
