package com.qinl.car.pub

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ★★★ 3.16.x（用户定案「托管扫描」）：**offloaded 托管扫描结果接收器**。
 *
 *  托管扫描 = `BluetoothLeScanner.startScan(filters, settings, PendingIntent)`，
 *  它的注册归**系统**、匹配由**蓝牙芯片**执行 ⇒ 熄屏 / Doze / 进程被杀仍持续投递。
 *  系统每有匹配就把结果塞进本 PendingIntent（显式指向本 receiver），这里转交给
 *  [BleScanService.onOffloadScanResults]，与进程内回调**共用同一条判定链**。
 *
 *  两种 extra：
 *   · [BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT] —— 命中的扫描结果；
 *   · [BluetoothLeScanner.EXTRA_ERROR_CODE]      —— 注册/运行错误。
 *
 *  ⚠ 本 receiver 只做"搬运"，不做任何判定 —— 判定统一在 [BleScanService.consumeScanResult]。
 */
class BleOffloadReceiver : BroadcastReceiver() {

    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        try {
            // ① 错误优先（错误时通常不带结果列表）。
            val err = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, -1)
            if (err >= 0) {
                BleScanService.onOffloadScanFailed(err)
                return
            }
            // ② 命中结果 —— 传给服务处理（活着的实例直接投喂，不在则暂存 + 尝试拉起）。
            val results = intent.getParcelableArrayListExtra<ScanResult>(
                BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT
            )
            if (results != null && results.isNotEmpty()) {
                BleScanService.onOffloadScanResults(context, ArrayList(results))
            } else {
                // ★★★ 3.16.58 新增：**收到广播但没结果** —— 这是 3.16.57「纯托管零信号」的形状。
                //   根因 = 投递用的 PendingIntent 是 IMMUTABLE，系统 send() 时把结果 extras
                //   整包丢掉（见 BleScanService.offloadScanIntent 注释）。以前这里静默 return，
                //   日志上完全看不出「托管在投递空包」，只能靠零样本反推。
                noteEmptyHit()
            }
        } catch (_: Throwable) {
            // 任何解析异常都吞掉 —— 托管扫描是兜底通道，绝不能让它的异常冒到系统。
        }
    }

    companion object {
        private var emptyHits = 0L
        @Volatile private var emptyLastLogAt = 0L

        /** 空包计数 + 限频日志（60s 一条，避免刷爆 500 行窗口）。 */
        private fun noteEmptyHit() {
            emptyHits++
            val now = System.currentTimeMillis()
            if (now - emptyLastLogAt < 60_000L) return
            emptyLastLogAt = now
            val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date())
            AppLog.add("[$ts] ⚠ 托管扫描收到广播但无结果（累计 ${emptyHits} 次）" +
                " → 结果 extras 是空的。本版 PendingIntent 已经是 MUTABLE（3.16.58 修过），" +
                "所以这不是旧那个 flags bug，而是本机系统/ROM 在 send() 时仍剥离了扫描结果" +
                "（进程内扫描仍在跑，托管这一路当它不存在，别再按 IMMUTABLE 排查）")
        }
    }
}
