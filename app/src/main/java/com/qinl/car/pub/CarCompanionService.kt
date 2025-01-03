package com.qinl.car.pub

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/**
 * ★★★ 3.14.44：配套设备服务 —— 系统级的「车机一进范围就把 App 唤醒」通道。
 *
 * 这是 Google 官方为「车辆 / 手表 / 耳机」这类配套设备准备的标准组件
 * （AOSP CompanionDeviceService 源码注释原话：
 *   "The app will be kept alive for as long as the device is nearby.
 *    If the app is not running at the time device gets connected, the app will be woken up."）。
 *
 * ── 工作方式 ──
 *   1. 用户在界面上点一次「开启后台常驻」→ CarCompanion.associate() 弹系统对话框选中车机；
 *   2. 关联成功后调 CompanionDeviceManager.startObservingDevicePresence(车机MAC)；
 *   3. 此后**由系统自己去扫这个 MAC**（我们的进程死没死都不影响）；
 *   4. 车机进入 BLE 范围 → 系统 bind 本服务 → 回调 [onDeviceAppeared]；
 *   5. 在回调里凭 Manifest 声明的
 *      REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND 权限
 *      **合法地**启动 BleScanService（Android 12+ 后台启动限制的官方豁免条件之一），
 *      于是蓝牙认证 / 靠近解锁恢复正常。
 *
 * ── 额外收益 ──
 *   被系统 bind 期间，本服务所在进程的 oom_adj 被提升，低内存杀手不会优先干掉它，
 *   比双进程互拉 / 心跳闹钟（分钟级）可靠得多。
 *
 * 仅 Android 12(API 31)+ 存在这个 API；低版本设备上系统不认识下面的 intent-filter，
 * 不会加载本类，也不会调用任何回调。
 */
@RequiresApi(Build.VERSION_CODES.S)
class CarCompanionService : CompanionDeviceService() {

    /** 车机进入 BLE 范围（系统唤醒了我们） */
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        val mac = associationInfo.deviceMacAddress?.toString().orEmpty()
        AppLog.add("★ CDM 系统唤醒：车机进入范围 ${AppLog.maskId(mac)} → 凭豁免权拉起蓝牙服务")
        // ★ 3.14.127：登记「系统级判定：车机在范围」。BleScanService 用它一票否决
        //   「进程内扫描没收到广播 = 走远」——这是两次「车自己熄火」的根治点（详见那边注释）。
        BleScanService.markCdmPresent()
        wakeBleService()
    }

    /** 车机离开 BLE 范围 */
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        val mac = associationInfo.deviceMacAddress?.toString().orEmpty()
        AppLog.add("CDM：车机离开范围 ${AppLog.maskId(mac)}")
        // ★ 3.14.127：撤销上面的信任 —— 车机真走了，得让 lostLong 正常工作（该锁就锁）。
        BleScanService.markCdmGone()
    }

    /**
     * 启动蓝牙前台服务。
     *
     * ★ 这里之所以能从「App 已被划掉 / 处于后台」的状态直接 startForegroundService 而不抛
     *   ForegroundServiceStartNotAllowedException，唯一原因就是 Manifest 里声明了
     *   REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND
     *   —— 官方文档把它列为 Android 12+ 后台启动前台服务的豁免条件，并注明「优先用它」。
     */
    private fun wakeBleService() {
        try {
            val i = Intent(this, BleScanService::class.java)
                .setAction(BleScanService.ACTION_CDM_WAKE)
            ContextCompat.startForegroundService(this, i)
        } catch (t: Throwable) {
            AppLog.add("CDM：拉起蓝牙服务失败 → " + (t.message ?: t.javaClass.simpleName))
            // 兜底：服务已经在跑（前台服务重复 start 是幂等的），只是没走成 FGS 通道
            try {
                startService(Intent(this, BleScanService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
