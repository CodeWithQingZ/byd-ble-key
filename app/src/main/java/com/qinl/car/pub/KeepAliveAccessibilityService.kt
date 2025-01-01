package com.qinl.car.pub

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat

/**
 * ★★★ 无障碍保活锚点（2026-10-02，用户：「无障碍也行，能确保后台完全存活就行」）。
 *
 * ── 为什么它是国产 ROM 上唯一还稳的一条 ──
 *   Android 8 以后，普通后台服务/广播/闹钟/双进程被厂商 ROM 逐条掐掉：
 *     · startService 在后台直接被拒（IllegalStateException）；
 *     · 静态广播被「省电管控」过滤，闹钟在 Doze 下最短 9 分钟一次，还可能被整包冻结时一起清掉；
 *     · 双进程互拉只能防 OOM，防不了厂商的"整包冻结"。
 *   AccessibilityService 不一样 —— 它是**由 system_server 亲自 bind** 的组件：
 *     ① 进程 adj 优先级天然高于普通后台进程，低内存杀手不优先选它；
 *     ② **进程被杀后系统会重新 bind**，等于自带复活，不需要我们写任何拉起逻辑；
 *     ③ 开机后系统按已启用的无障碍列表自动重新绑定（比 BOOT_COMPLETED 广播可靠得多）。
 *
 * ── 它到底会看我的屏幕吗 ──
 *   **不会**。配置见 res/xml/qinl_accessibility.xml：
 *     · canRetrieveWindowContent = false → 不读取任何屏幕内容
 *     · canPerformGestures       = false → 不模拟任何点击
 *     · 事件类型只有 typeWindowStateChanged（切窗口），且本类里 onAccessibilityEvent
 *       **只做一件事**：低频确认主服务还在不在，不解析任何事件内容。
 *
 * ── 边界（必须说清，别让人以为开了就无敌）──
 *   · 用户在系统设置里**手动关闭**无障碍 → 立刻失效，只能靠前台服务 + 双进程继续撑；
 *   · 用户在「应用信息」里点**强行停止** → 系统冻结整个包，无障碍同样停摆（这是 Android 的设计，
 *     任何非 root 方案都绕不过）；
 *   · 它保的是"**进程活着**"，不保证"蓝牙扫描注册有效" ——
 *     后者由 BleScanService 自己的 ensureScanAlive() / 托管扫描负责，两条链路互补。
 */
class KeepAliveAccessibilityService : AccessibilityService() {

    companion object {
        const val TAG = "QinlAccKeepAlive"

        /**
         * 保活锚点当前是否已连接。
         *
         * 为什么单独记一个变量而不是每次都查系统：进程刚被系统重新拉起、bind 尚未完成的那一小段
         * 时间里，系统查询会短暂返回"未启用"，界面就会闪一下"未开启"，很误导。
         */
        @Volatile
        var connected: Boolean = false
            private set

        /** 上一次"顺手确认主服务"的时间 —— 事件回调可能很频繁，必须节流 */
        @Volatile
        private var lastPullAt = 0L

        /** 两次确认之间的最小间隔。5 分钟足够，开销可忽略，也不会被 ROM 记成"频繁唤醒" */
        private const val PULL_MIN_GAP_MS = 5 * 60 * 1000L

        /**
         * 无障碍保活是否已开启。
         *
         * 两条判据取「或」：
         *   · 运行时连接状态（最准，能反映"刚被系统重绑"）；
         *   · 系统已启用的无障碍服务列表（进程被杀、还没重连时也能查到，界面不会误报未开启）。
         */
        fun isEnabled(ctx: Context): Boolean {
            if (connected) return true
            return try {
                val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                    ?: return false
                am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                    .any { it?.resolveInfo?.serviceInfo?.packageName == ctx.packageName }
            } catch (_: Throwable) {
                false
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        AppLog.add("[无障碍] 保活锚点已连接 —— 系统会长期保留本进程，被杀后也会自动重绑")
        pullMain("无障碍连接")
    }

    /**
     * ★ 刻意不处理任何事件内容。
     *
     * 本服务只用「被系统绑定」这一条能力：不读屏、不解析、不模拟操作。
     * 但既然回调来了，就顺手确认一次主服务是否还在岗 —— 5 分钟最多一次。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        if (now - lastPullAt < PULL_MIN_GAP_MS) return
        pullMain("无障碍事件")
    }

    override fun onInterrupt() {
        // 系统要求实现，本服务不响应中断
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        AppLog.add("[无障碍] 保活锚点被解绑（用户关闭无障碍 / 系统回收）—— 系统稍后会尝试重绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        AppLog.add("[无障碍] 保活锚点被销毁")
        super.onDestroy()
    }

    /**
     * 顺手确认蓝牙主服务在岗。
     *
     * 三级退路，与 GuardService 的 pullMain 同构（都建立在已验证过的两条通道上）：
     *   ① 直接 startForegroundService —— 无障碍进程被系统 bind，成功率明显高于普通后台进程；
     *   ② 唤醒协议（静态广播 + 回执）—— 进程即便已被杀，系统也会为投递广播把它拉起来；
     *   ③ FGS 豁免闹钟兜底 —— 前两条都被拒时（少见），排一次闹钟让系统稍后拉起。
     */
    private fun pullMain(reason: String) {
        lastPullAt = System.currentTimeMillis()
        try {
            ContextCompat.startForegroundService(this, Intent(this, BleScanService::class.java))
            return
        } catch (t: Throwable) {
            AppLog.add(
                "[无障碍] 直接启动蓝牙服务被拒（$reason）：" +
                    t.javaClass.simpleName + " —— 改走唤醒协议"
            )
        }
        try {
            val sent = WakeProtocol.sendWakeup(this, "acc-pull") { _, data ->
                if (data != WakeProtocol.RESULT_OK && data != WakeProtocol.RESULT_RUNNING) {
                    try { ServiceWatchdogReceiver.schedule(this, 1000L) } catch (_: Throwable) {}
                    try { ServiceWatchdogReceiver.scheduleLadder(this) } catch (_: Throwable) {}
                }
            }
            if (!sent) {
                try { ServiceWatchdogReceiver.schedule(this, 1000L) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            try { ServiceWatchdogReceiver.schedule(this, 1000L) } catch (_: Throwable) {}
        }
    }
}
