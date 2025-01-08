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

    /**
     * ★★★ 3.14.149：系统 bind 本服务时（进程刚被唤醒）**先拉一次蓝牙服务**。
     *
     * 为什么不只在 [onDeviceAppeared] 里拉（用户车机 3.14.148 日志给出的教训）：
     *   · 日志里 `[CDM探针] ★ 设备出现` **一次都没出现** —— 因为车机**一直在范围内**，
     *     没有"出现"这个状态跳变 ⇒ onDeviceAppeared 永远不来；
     *   · 但系统 bind 进程的那一刻，onCreate **一定**会跑 —— 这才是可靠的挂载点。
     *
     * 放在这里后，"系统因 CDM 把进程唤醒"的每一次都会顺带把蓝牙守护服务补回来。
     */
    override fun onCreate() {
        super.onCreate()
        // ★ 3.16.39：进程可能只被 CDM 绑起、主界面从未创建 —— 云端通道的 ctx 在这里兜底补上。
        try { com.qinl.car.pub.cloud.WatchCloud.attach(applicationContext) } catch (_: Throwable) {}
        AppLog.add("[CDM探针] 服务被系统绑定（进程已唤醒）→ 拉起蓝牙服务")
        wakeBleService()
    }

    /**
     * 车机进入 BLE 范围 —— 系统把我们唤醒了。
     *
     * ★★★ 3.14.141（用户：「做一版 CDM 和 GATT 的版本」）：本版是**纯探针**，
     *   这里只记日志 + 拉起服务，**不做任何判定**
     *   （3.14.127 那句「CDM 命中即信、一票否决误锁」属于判定逻辑，
     *    按用户「先不加判断」的要求本版不启用）。
     *
     *   判读重点：这条日志**在息屏时来不来** —— 来，就说明「让系统替我们盯车」这条路走得通。
     */
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        val mac = associationInfo.deviceMacAddress?.toString().orEmpty()
        AppLog.add("[CDM探针] ★ 设备出现（系统级）：${AppLog.maskId(mac)}｜屏=" + screenWord())
        wakeBleService()
    }

    /** 车机离开 BLE 范围 —— 系统告诉我们它走了。 */
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        val mac = associationInfo.deviceMacAddress?.toString().orEmpty()
        AppLog.add("[CDM探针] ✗ 设备消失（系统级）：${AppLog.maskId(mac)}｜屏=" + screenWord())
    }

    /** 当前屏幕是否亮着 —— 「熄屏时 CDM 还灵不灵」是本次测试的核心，必须记进日志。 */
    private fun screenWord(): String = try {
        val pm = getSystemService(POWER_SERVICE) as? android.os.PowerManager
        if (pm?.isInteractive == true) "亮" else "灭"
    } catch (_: Throwable) {
        "?"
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
        // ★★★ 3.15.89（修「打开几秒闪退 / 前台服务没及时 startForeground」崩溃）：
        //   缺蓝牙权限时，startForegroundService 会把 BleScanService 以前台方式拉起，
        //   而服务在 onStartCommand 里因缺权限直接 stopSelf、没在 5 秒内 startForeground
        //   ⇒ 系统抛 ForegroundServiceDidNotStartInTimeException 打死整个进程。
        //   缺权限时拉起 FGS 毫无意义（起来也只会停），在源头拦掉最干净。
        if (!BleScanService.hasPermissions(this)) {
            AppLog.add("[CDM探针] 缺少蓝牙权限，跳过拉起前台服务（授权后由界面补拉）")
            return
        }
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
