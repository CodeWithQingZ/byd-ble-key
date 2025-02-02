package com.qinl.car.pub

import android.app.Activity
import android.os.Bundle

/**
 * ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP 保活状态。
 *   我被用户问烦了。如果说他的保活没做到位，就提醒他自己去做保活」）
 *
 * 只做一件事：被通知栏「去设置保活」按钮拉起后，**跳到最该修的那一项**的系统设置页，
 * 然后立刻把自己关掉（见 [KeepAliveHelper.openFixSettings]）。
 *
 * 为什么单独开一个 Activity 而不复用 MainActivity：
 *   · 复用 MainActivity 会把 App 界面推上来、再跳走 —— 用户看到"闪一下界面"，像是出了 bug；
 *   · 这个 Activity 是**透明无界面**的（主题 `Theme.Translucent.NoTitleBar`），
 *     点完按钮的效果就是"直接到了系统设置页"，中间不出现任何多余画面。
 *
 * ⚠ 从通知的 PendingIntent 启动 Activity 是 Android 10+ 后台启动限制的**豁免路径**
 *   （用户主动点通知），所以这里不会踩 `ForegroundServiceStartNotAllowedException` 那类雷。
 */
class KeepAliveFixActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            KeepAliveHelper.openFixSettings(this)
            AppLog.add("通知栏「去设置保活」→ 已跳转系统设置页（"
                + (KeepAliveHelper.issuesSummary(this).ifEmpty { "已就绪" }) + "）")
        } catch (t: Throwable) {
            AppLog.add("通知栏「去设置保活」跳转失败：" + (t.message ?: t.javaClass.simpleName))
        }
        finish()
        // 不留过渡动画 —— 这个页面只是"通道"，不该有任何存在感。
        @Suppress("DEPRECATION")
        try { overridePendingTransition(0, 0) } catch (_: Throwable) {}
    }
}
