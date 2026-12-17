package com.qinl.car.pub

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
                var lastOkAt = SystemClock.elapsedRealtime()
                while (true) {
                    val sentAt = SystemClock.elapsedRealtime()
                    val answered = AtomicBoolean(false)
                    try { h.post { answered.set(true) } } catch (_: Throwable) { return@Thread }
                    try {
                        Thread.sleep(TICK_MS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    /* ★★★ 3.22.23：**先看我们自己有没有被冻**。
                       进程被 App Freezer / cgroup 冻住时，这个看门狗线程和主线程一起停 ——
                       恢复后 posted 的任务当然"还没执行"，旧写法就记成
                       「主线程已连续阻塞 595000ms」，把一次系统冻结误报成 App 卡死。
                       判据：这一轮 sleep 实际睡了多久。睡超 3 个 tick 就说明**是整条线程被冻**，
                       不是主线程卡 —— 这一轮直接跳过、不记日志，并把 lastOkAt 推到 wokeAt：
                       ★ 14-5（审查报告订正）：注释旧说「不刷新」是错的 —— 冻结期主线程一起冻，
                       若不刷新，醒来 blockedMs 立即 ≥ LAG_MS，**必误报一次「主线程卡 N 分钟」**；
                       刷新到 wokeAt 让 blockedMs 重新计，下一轮 answered 正常后照常走。 */
                    val wokeAt = SystemClock.elapsedRealtime()
                    val sleptMs = wokeAt - sentAt
                    if (sleptMs > TICK_MS * 3) {
                        lastOkAt = wokeAt
                        continue
                    }
                    if (answered.get()) {
                        lastOkAt = sentAt
                        continue
                    }
                    /* ⚠ 计时基准必须是 elapsedRealtime（含深睡、不含用户改表），
                       绝不能用 currentTimeMillis —— 后者会被系统对时/时区改动跳变。 */
                    val blockedMs = wokeAt - lastOkAt
                    if (blockedMs < LAG_MS) continue
                    if (wokeAt - lastReportAt < COOLDOWN_MS) continue
                    lastReportAt = wokeAt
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
