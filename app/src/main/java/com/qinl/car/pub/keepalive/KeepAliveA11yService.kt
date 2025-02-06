package com.qinl.car.pub.keepalive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.BleScanService

/**
 * ★★★ 3.16.62：**无障碍保活**（参照 DriveLinkPro v1.4.1 的核心手段）。
 *
 * ══════════════════════════════════════════════════════════════════════════
 * ── 为什么它能保活，而前台服务不行 ──
 * ══════════════════════════════════════════════════════════════════════════
 *   ① **系统级重启**：无障碍服务一旦被用户开启，`AccessibilityManagerService` 会记住它。
 *      进程被杀 → 系统**主动**重新 bind 它。这是普通 Service / 前台服务都拿不到的待遇
 *      （前台服务被杀后只能靠 START_STICKY 或闹钟，都有延迟和成功率问题）。
 *   ② **进程优先级**：无障碍服务属于"可感知服务"级别，OOM adj 比普通后台进程低得多，
 *      低内存回收时基本排在最后。
 *   ③ **1×1 覆盖层**：`TYPE_ACCESSIBILITY_OVERLAY`(2032) 的窗口只要还挂着，
 *      系统就认为该进程"正在显示 UI"，进一步抬高优先级。
 *      这一条是 DriveLinkPro 里 `windowManager.addView(view, 1×1)` 的真正用途 ——
 *      **不是遮罩，是续命**。
 *
 * ══════════════════════════════════════════════════════════════════════════
 * ── 为什么不需要悬浮窗权限 ──
 * ══════════════════════════════════════════════════════════════════════════
 *   `TYPE_ACCESSIBILITY_OVERLAY` 是**专供无障碍服务**的窗口类型，
 *   由无障碍框架授权，**不需要 SYSTEM_ALERT_WINDOW**。
 *   （DriveLinkPro 的 Manifest 里确实没有 SYSTEM_ALERT_WINDOW —— 用的就是这个 type。）
 *
 * ══════════════════════════════════════════════════════════════════════════
 * ── 为什么不伪装成 Google 的包名 ──
 * ══════════════════════════════════════════════════════════════════════════
 *   DriveLinkPro 把服务放在 `com.google.android.accessibility.selecttospeak` 包下，
 *   属于伪装成系统组件的典型恶意特征，且**对保活没有任何加成** ——
 *   起到作用的只有 `isAccessibilityTool="true"` + 覆盖层 + 系统重启。
 *   本类用自己包名，效果一样，也不会让应用市场/安全软件判成木马。
 *
 * ══════════════════════════════════════════════════════════════════════════
 * ── 代价（必须让用户知道）──
 * ══════════════════════════════════════════════════════════════════════════
 *   开启后系统设置里会显示"此应用可查看屏幕内容"。我们**不读任何内容**：
 *   `canRetrieveWindowContent="false"`、只收 `typeWindowStateChanged`、`onAccessibilityEvent` 空实现。
 *   设置页的文案必须写清楚这一点，否则用户会以为我们在偷看屏幕。
 */
class KeepAliveA11yService : AccessibilityService() {

    private var overlay: View? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        connectedAt = System.currentTimeMillis()
        inst = this
        AppLog.add("无障碍保活：服务已连接")
        applyOverlayPolicy()
        // 顺手把蓝牙守护服务叫起来（此时代码已在跑，属于"App 正在运行"的合法启动）
        // ★ 3.21.79：改走统一入口 BleScanService.start —— 它自带总开关闸
        //   （用户关了后台采集时不再白拉一次服务再被闸停掉），也保证
        //   前台启动的合规路径（旧写法是裸 startService，绕过了这两层）。
        try {
            BleScanService.start(this)
        } catch (t: Throwable) {
            Log.w(TAG, "拉起 BleScanService 失败", t)
        }
    }

    /**
     * ★★★ 3.24.48（用户 2026-11-19：「只有 APP 在前台的时候才会出现这个问题」）：
     *   **App 界面在前台时把 1×1 覆盖层摘掉。**
     *
     * 为什么可以摘：覆盖层的唯一作用是「抬高进程优先级」（见类注释 ③）。
     * 界面在前台时，进程已经是前台优先级，覆盖层一点用都没有 —— 而它是我们唯一
     * 往系统窗口层里塞的东西，也是唯一能在「界面在前台」这个特定状态下干扰
     * 别的系统级 UI（小爱同学的唤醒/应答界面）的东西。
     *
     * 摘掉之后：界面在前台 ⇒ 只剩无障碍服务本身（系统重启通道照旧）；
     * 界面一退到后台（onPause，含锁屏）⇒ 立刻挂回去，保活强度不降。
     */
    private fun applyOverlayPolicy() {
        if (uiForeground) {
            if (overlay != null) {
                detachOverlay()
                AppLog.add("无障碍保活：界面在前台 → 覆盖层已摘掉（前台已有优先级，不需要它）")
            }
        } else {
            attachOverlay()
        }
    }

    /**
     * 挂 1×1 覆盖层。**这是保活的本体，不是为了显示什么。**
     * 失败不抛（某些 ROM 会拦），失败了也一样有"系统重启"这条通道兜底。
     */
    private fun attachOverlay() {        if (overlay != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val v = View(this)
        val lp = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY   // 2032
            format = PixelFormat.TRANSLUCENT                              // -3
            // FLAG_NOT_FOCUSABLE(8) | FLAG_NOT_TOUCHABLE(16) = 24
            // 不抢焦点、不挡触摸 —— 用户完全感觉不到它存在
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            gravity = Gravity.TOP or Gravity.START                        // 0x800033
            width = 1
            height = 1
        }
        try {
            wm.addView(v, lp)
            overlay = v
            AppLog.add("无障碍保活：1×1 覆盖层已挂上")
        } catch (t: Throwable) {
            overlay = null
            AppLog.add("无障碍保活：覆盖层挂载失败（不影响系统重启通道）→ " + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun detachOverlay() {
        val v = overlay ?: return
        overlay = null
        try {
            (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.removeView(v)
        } catch (_: Throwable) { }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 故意空实现：我们不读屏幕，只借这个服务的位置保活。
    }

    override fun onInterrupt() {
        AppLog.add("无障碍保活：服务被中断")
        detachOverlay()
    }

    override fun onDestroy() {
        super.onDestroy()
        connectedAt = 0L
        if (inst === this) inst = null
        AppLog.add("无障碍保活：服务已销毁（系统通常会马上重启它）")
        detachOverlay()
    }

    companion object {
        private const val TAG = "QinlA11y"

        /** 存活的实例（空 = 服务没连上，此时改策略没有任何效果）。 */
        @Volatile private var inst: KeepAliveA11yService? = null

        /** App 界面是否在前台（见 [applyOverlayPolicy]）。 */
        @Volatile private var uiForeground = false

        /**
         * ★ 3.24.48：由 MainActivity 的 onResume / onPause 调用。
         * 界面在前台 ⇒ 摘覆盖层；界面退到后台（含锁屏）⇒ 挂回去。
         */
        fun setUiForeground(on: Boolean) {
            if (uiForeground == on) return
            uiForeground = on
            try { inst?.applyOverlayPolicy() } catch (_: Throwable) {}
        }

        /** 服务连接时刻（0 = 当前未连接）。设置页据此显示"已生效"而不是"已开启开关"。 */
        @Volatile
        var connectedAt: Long = 0L
            private set

        /**
         * 用户是否在系统设置里勾选了我们。
         * 注意：这只是"开关打开了"，不代表服务正在跑 —— 真正的存活判据是 [connectedAt]。
         */
        fun isEnabled(ctx: Context): Boolean {
            return try {
                val s = Settings.Secure.getString(
                    ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val me = ctx.packageName + "/" + KeepAliveA11yService::class.java.name
                s.split(':').any { it.equals(me, ignoreCase = true) }
            } catch (_: Throwable) {
                false
            }
        }

        /** 打开系统无障碍设置页（各 ROM 页面名不同，逐个兜底）。 */
        fun openSettings(ctx: Context) {
            val cands = listOf(
                Intent("android.settings.ACCESSIBILITY_SETTINGS"),
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                Intent("com.android.settings.ACCESSIBILITY_SETTINGS"),
            )
            for (i in cands) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(i)
                    return
                } catch (_: Throwable) { }
            }
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) { }
        }
    }
}
