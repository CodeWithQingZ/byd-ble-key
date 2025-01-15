package com.qinl.car.pub

import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主线程卡顿看门狗。
 *
 * ★★★ 3.21.03（用户 2026-11-04：「不可能是因为他手机太垃圾，应该是我们 APP 自己卡死的，
 *   界面没有刷新也点不了」）。
 *
 * 为什么需要它：主线程一旦被某个同步操作占住（网络、Ble 连接、锁竞争、大 JSON 解析），
 * WebView 的画面与点击会**一起**停摆，用户看到的就是"界面不刷新、点什么都没反应"。
 * 这种问题靠肉眼和猜是定不了位的 —— 必须知道当时主线程**停在哪个方法上**。
 *
 * 做法：后台线程每秒往主线程 post 一个空任务。
 *   · 任务按时执行 ⇒ 主线程通畅，什么都不做（开销是一个空消息，可忽略）；
 *   · 超过 [LAG_MS] 还没执行 ⇒ 判定卡顿，取主线程当前调用栈写进 AppLog。
 * 同一轮卡顿只记一次（[COOLDOWN_MS] 冷却），不会刷屏。
 *
 * 写进 AppLog 之后，用户从「设置 → 诊断导出」把日志发出来，就能直接看到
 * `[卡顿] 主线程已连续阻塞 5230ms` 后面跟着的那串 `at com.qinl.car.pub.xxx` —— 责任方法一目了然。
 */
object MainThreadWatchdog {

    private const val TICK_MS = 1_000L
    private const val LAG_MS = 2_500L
    private const val COOLDOWN_MS = 15_000L

    @Volatile private var started = false
    @Volatile private var lastReportAt = 0L

    fun start() {
        if (started) return
        started = true
        val mainThread = Looper.getMainLooper().thread
        try {
            Thread({
                val h = Handler(Looper.getMainLooper())
                var lastOkAt = System.currentTimeMillis()
                while (true) {
                    val sentAt = System.currentTimeMillis()
                    val answered = AtomicBoolean(false)
                    try { h.post { answered.set(true) } } catch (_: Throwable) { return@Thread }
                    try {
                        Thread.sleep(TICK_MS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (answered.get()) {
                        lastOkAt = sentAt
                        continue
                    }
                    val blockedMs = System.currentTimeMillis() - lastOkAt
                    if (blockedMs < LAG_MS) continue
                    val now = System.currentTimeMillis()
                    if (now - lastReportAt < COOLDOWN_MS) continue
                    lastReportAt = now
                    val stack = try {
                        mainThread.stackTrace.take(14).joinToString("\n") { "    at $it" }
                    } catch (_: Throwable) {
                        "    （取不到调用栈）"
                    }
                    try {
                        AppLog.add("[卡顿] 主线程已连续阻塞 ${blockedMs}ms，当前调用栈：\n$stack")
                    } catch (_: Throwable) {
                    }
                }
            }, "main-watchdog").apply { isDaemon = true }.start()
        } catch (_: Throwable) {
            started = false
        }
    }
}
