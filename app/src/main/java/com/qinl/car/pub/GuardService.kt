package com.qinl.car.pub

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * ★★ 3.14.30 双进程互拉守护（跑在 `:guard` 独立进程）。
 *
 * 用户 2026-09-27 原话：
 *   「我需要的是它保护——就是我后台划掉它也可以保护，这个好像能办到。
 *     并且它要能在后台检测蓝牙，我主要 App 就是做这个的。
 *     现在直接划掉后台之后，虽然保活了，但是它不搜索蓝牙、不发送任何东西。」
 *
 * ── 为什么单靠 START_STICKY + 心跳闹钟不够 ──
 *   · 划掉任务后进程被杀，**闹钟本身也可能被 ROM 一起清掉**；
 *   · 国产 ROM 的省电管控会冻结整包，闹钟到点也醒不过来；
 *   · 心跳间隔是分钟级 —— 中间那段空窗里，走近不解锁、走远不锁车。
 *
 * ── 双进程互拉的价值 ──
 *   **两个进程互为对方的目击证人**：任一方消失，另一方的 binder 立刻断开，
 *   随即把对方重新拉起来。反应是毫秒级（vs 闹钟的分钟级），
 *   而且不依赖闹钟是否幸存 —— 这是"划掉后台也能继续检测蓝牙"的关键。
 *
 * ⚠ 为什么 GuardService **不做前台服务**：
 *   做了就会有两个常驻通知。它靠「主服务（前台）绑定它」获得足够的进程优先级 ——
 *   被绑定服务只要还有活着的客户端，就不会被 Android 8+ 的后台服务限制回收。
 *
 * ⚠ 拉起必须有节流：万一主服务因为权限被撤等原因起不来，
 *   两边无限互拉会变成耗电黑洞，还会被系统的广播/后台启动配额记账。
 */
class GuardService : Service() {

    companion object {
        const val TAG = "QinlGuard"

        /** 最近一次心跳/互拉动作时间（两个方向共用节流基准，跨进程靠各自实例） */
        private const val PULL_THROTTLE_MS = 4000L

        /**
         * ★★ 3.14.30：定时探活周期。
         *
         * 只有「binder 断连」驱动是不够的 —— 主服务**活着**但扫描协程已经死了
         * （或扫描器被系统静默掐掉）时 binder 不会断，:guard 就永远不会去捅它一下，
         * 这正是用户说的「保活了，但不搜索蓝牙、不发送任何东西」。
         * 所以每 [ALIVE_TICK_MS] 无条件触发一次主服务的 onStartCommand，
         * 让它走到 ensureScanAlive() 自检扫描链路。
         *
         * 60 秒是折中：探活开销极小（一次 onStartCommand），但足够把空窗压到 1 分钟内。
         */
        private const val ALIVE_TICK_MS = 60 * 1000L

        /** `:guard` 进程是否活着 —— 界面用它显示保活状态 */
        @Volatile
        var alive: Boolean = false
            private set

        /**
         * 把守护进程拉起来（幂等：已在跑就什么都不做）。
         *
         * ★ 3.14.35：**这条调用在后台会失败，而原来被静默吞掉了** ——
         *   Android 8+ 禁止后台 App 用 `startService` 启动「非前台服务」，会抛
         *   `IllegalStateException: Not allowed to start service … app is in background`。
         *   `GuardService` 特意不做前台服务（避免出现第二条常驻通知），
         *   所以 App 一旦在后台，这里必然抛异常。
         *   ⇒ 真正负责在后台把它拉起的是调用方的
         *     `bindService(…, BIND_AUTO_CREATE)`（**绑定不受后台启动限制**）。
         *     这里只把失败记进日志，不再无声无息。
         */
        fun start(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, GuardService::class.java))
            } catch (t: Throwable) {
                AppLog.add(
                    "[守护] startService 被系统拒绝（后台启动限制）：" +
                        (t.message ?: t.javaClass.simpleName) +
                        " —— 改由 bindService 拉起"
                )
            }
        }

        /** 用户主动关闭守护时调用 —— 别让它把主服务又拉回来 */
        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, GuardService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    /** 绑定用的占位 Binder：不需要 IPC 能力，只要"绑得上"就能拿到断连回调 */
    private val binder = Binder()

    private var lastPullAt = 0L

    /** 主服务是否还连着（binder 状态）—— 决定拉起它时用 startService 还是 startForegroundService */
    @Volatile private var mainConnected = false

    private val handler by lazy { Handler(Looper.getMainLooper()) }

    /** 定时探活：无条件周期性捅一下主服务，让它走到 ensureScanAlive() 自检扫描链路 */
    private val aliveTick = object : Runnable {
        override fun run() {
            try { ensureMainStarted() } catch (_: Throwable) {}
            handler.postDelayed(this, ALIVE_TICK_MS)
        }
    }

    private val mainConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            mainConnected = true
            AppLog.add("[守护] :guard 已与蓝牙服务建立连接")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mainConnected = false
            AppLog.add("[守护] 蓝牙服务断了 → 立即拉起")
            pullMain()
        }

        override fun onBindingDied(name: ComponentName?) {
            mainConnected = false
            pullMain()
        }

        override fun onNullBinding(name: ComponentName?) {
            mainConnected = false
            pullMain()
        }
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        AppLog.add("[守护] :guard 进程启动")
        pullMain()
        handler.postDelayed(aliveTick, ALIVE_TICK_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        pullMain()
        // 被系统回收后自动重建（虽然在 :guard 进程里意义有限，但无害）
        return START_STICKY
    }

    /**
     * 起主服务。
     * · 主服务**已在跑** → 用 `startService`：只投递一次 onStartCommand（走到它的
     *   `ensureScanAlive()` 自检），不新建前台服务 ⇒ 绕开 Android 12+「后台启动 FGS」限制。
     * · 主服务**不在** → 必须 `startForegroundService`，否则它进不了前台会被立刻回收。
     */
    private fun ensureMainStarted() {
        val svc = Intent(this, BleScanService::class.java)
        try {
            if (mainConnected) startService(svc)
            else ContextCompat.startForegroundService(this, svc)
        } catch (_: Throwable) {
            // ★★★ 3.14.38：Android 12+ 起，**从后台进程直接 startForegroundService 会被系统拒绝**
            //   （`ForegroundServiceStartNotAllowedException`）。`startService`（非前台服务）
            //   在后台同样被禁。原来这里只是一句 `catch (_: Throwable) {}` 吞掉 ——
            //   于是「:guard 发现主服务没了 → 立刻拉回来」这条互拉链路在后台其实是哑的。
            //
            // ★★★ 3.14.47：改走**唤醒协议**（有序广播 + 回执，见 [WakeProtocol]）。
            //   为什么它更靠谱：定位到本包的广播能唤醒**静态注册**的 receiver，
            //   系统会为此把主进程拉起来（本地 startService 会直接被后台启动限制拒绝）；
            //   而且**能拿到回执** —— 从此知道对方是"本来就在跑"还是"已安排拉起"，
            //   不再是盲发（这是迪控那套协议最值得学的点）。
            //   回执没到 / 被拒时，再退到 FGS 豁免闹钟 + 阶梯重试。
            //
            // ⚠ 不用唤醒协议里的"靠前壳"和"无障碍"：前者要额外装 APK（下一步再说），
            //   后者用户已明确否决。
            val sent = WakeProtocol.sendWakeup(this, "guard-pull") { _, data ->
                if (data != WakeProtocol.RESULT_OK && data != WakeProtocol.RESULT_RUNNING) {
                    try { ServiceWatchdogReceiver.schedule(this, 1000L) } catch (_: Throwable) {}
                    try { ServiceWatchdogReceiver.scheduleLadder(this) } catch (_: Throwable) {}
                }
            }
            if (!sent) {
                try { ServiceWatchdogReceiver.schedule(this, 1000L) } catch (_: Throwable) {}
            }
        }
    }

    private fun bindMain() {
        try {
            bindService(
                Intent(this, BleScanService::class.java), mainConn, Context.BIND_AUTO_CREATE
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * 拉起主服务并绑定它。
     * 两种手段都上：start（Foreground）Service 保证 onStartCommand 走到（会 ensureScanAlive），
     * bindService 保证**立刻拿到断连回调**（这是互拉的"眼睛"）。
     */
    private fun pullMain() {
        val now = System.currentTimeMillis()
        if (now - lastPullAt < PULL_THROTTLE_MS) return
        lastPullAt = now
        ensureMainStarted()
        bindMain()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        alive = false
        handler.removeCallbacks(aliveTick)
        try { unbindService(mainConn) } catch (_: Throwable) {}
        AppLog.add("[守护] :guard 进程被回收（会自动重建）")
        super.onDestroy()
    }
}
