package com.qinl.car.pub

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.qinl.car.pub.bluetooth.BleDirectSession
// ★ 3.16.70：GattProbe 已无任何启动点、本文件不再引用其任何成员 ⇒ import 一并删除。
import kotlinx.coroutines.*
import kotlin.math.abs
import java.text.SimpleDateFormat
import java.util.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * BLE 扫描前台服务
 * - ★ 3.1414 感应判定采用成熟保活服务的思路（用户指令「照那一套」）：
 *     · 走近：系统托管扫描 FIRST_MATCH 一票通过（MAC 命中即解锁，不拿熄屏下失真的 RSSI 判阈值）
 *     · 走远：RSSI ≤ 锁车阈值 / 扫不到熬过宽限期，**稳定 2 秒**才锁车（防路过误锁）
 *     · 蓝牙解锁 / 落锁**无时间冷却**（用户 3.14.111 定案）；冷却只保留在云端兜底那一段
 *     · 动作本体在**手机本地用蓝牙直控**完成（毫秒级）；蓝牙失败才回落云端
 * - ★ 3.14.14 按用户指令移除「媒体蓝牙抑制」（该功能无用）
 * - ★ 3.14.14 每次动作后由 [ActionFeedback] 发通知 + 播对应音效
 *
 * ═══════════════ 3.14.38 双通道扫描架构（用户：熄屏/划掉后台也必须能扫）═══════════════
 *
 * **两个通道，各管一段，缺一不可**：
 *
 *   ① 托管扫描（offloaded，`startScan(filters, settings, PendingIntent)`）
 *      · 匹配由**蓝牙芯片**完成，注册归**系统**持有 —— 熄屏 / Doze / 进程被杀都继续工作；
 *      · 命中后由系统启动本服务 ⇒ 这是「划掉后台还能解锁」的唯一支点；
 *      · 参数：`SCAN_MODE_LOW_POWER` + `FIRST_MATCH` + `AGGRESSIVE`；
 *      · 注册时机：`onCreate` / `onStartCommand` / 托管回调 / `onTaskRemoved` / 亮屏广播
 *        —— **全部**补一次（`ensureHostedScan()`，幂等）。
 *
 *   ② 进程内扫描（in-app，`startScan(null, ..., scanCallback)`）
 *      · 拿到**高频真实 RSSI**，供去极值平均做出稳的靠近/远离判定；
 *      · 随进程死亡而消失，且后台会被系统限流 —— 只当前台高精度用。
 *
 * **3.14.38 修的三个硬伤**（用户原话：「熄屏或者划掉后台后，蓝牙照样不会扫描」）：
 *   1. 托管扫描原来**只在扫描协程里注册** ⇒ 协程没跑起来就永远没有托管扫描。已解耦。
 *   2. 「划掉后台自愈」的闹钟原来走 `AlarmManager → 广播 → startForegroundService`，
 *      而 targetSdk 34 下 **Android 12+ 禁止从广播启动前台服务** —— 这条链路从未生效过。
 *      已改为 `AlarmManager → PendingIntent.getForegroundService`（系统豁免路径）。
 *   3. 熄屏 / 解锁 / 蓝牙被关开之后**没有任何触发器**去重建扫描注册。已补动态广播。
 */
class BleScanService : Service() {
    companion object {
        const val TAG = "BleScanService"

        // ★ 3.14.30：渠道升到 v2 —— 为了让「锁屏可见」一定生效（见 createNotificationChannel）。
        // ★★★ 3.24.76（用户 2026-11-21：「所有通知…为什么还是锁屏界面显示不了？」）：
        //   再升到 **v4**。渠道属性（importance / lockscreenVisibility）创建后 immutable，
        //   而 MIUI 对「删了立刻重建同名渠道」按"更新已有渠道"处理 —— immutable 属性会被
        //   静默忽略，所以 _v2 的 lockscreenVisibility=PUBLIC 其实一直没写进去。
        //   换新 id 是唯一能让老用户生效的手段（v3 是历史媒体渠道，跳过避免撞号）。
        const val CHANNEL_ID = "qinl_ble_service_v4"

        // ★ 3.15.88：媒体形态用的渠道（DEFAULT 级，锁屏才露媒体按钮）。渠道 immutable，
        //   所以与普通形态（v4/LOW）各用一个 id，开关切换时删旧建新。
        /** ★ 3.23.8：媒体形态渠道**已废弃**，只在建普通渠道时顺手删掉（老用户升级清理）。 */
        const val CHANNEL_ID_MEDIA = "qinl_ble_service_v3"
        const val NOTIFICATION_ID = 1

        /** 旧服务渠道（v1/v2 + 历史媒体渠道 v3）—— 建新渠道时一并清掉，设置里不留脏项。 */
        val CHANNEL_ID_OLD = arrayOf(
            "qinl_ble_service", "qinl_ble_service_v2", "qinl_ble_service_v3"
        )

        /* ★ 3.15.17（#228，用户 2026-10-10「删除锁车失败警告」）：
           原「锁车告警」三件常量（ALARM_NOTIFICATION_ID / ALARM_CHANNEL_ID /
           ACTION_STOP_LOCK_ALARM）连同整条链路已删除，详见下方 scheduleLockVerify 处的说明。 */

        /**
         * ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP 保活状态。
         *   我被用户问烦了。如果说他的保活没做到位，就提醒他自己去做保活」）：
         *   通知栏**「不再提醒」**按钮 → 静音保活提醒 7 天（只静音提醒，**不碰服务**）。
         *
         *   ⚠ 「去设置保活」不走服务 —— 那是 Activity 的 PendingIntent（直接跳到系统页），
         *     服务只管"静音"这一个动作，避免在 onStartCommand 里做跳 Activity 这种脆弱事。
         */
        const val ACTION_KEEPALIVE_MUTE = "com.qinl.car.pub.KEEPALIVE_MUTE"

        /** ★ 3.24.19：临时下车常驻通知上的「结束」按钮（见 [com.qinl.car.pub.TempAwayNotify]）。
         *  走 Service 而不是 Activity —— 后台起 Activity 会被系统拦（Android 10+）。 */
        const val ACTION_TEMP_AWAY_END = "com.qinl.car.pub.TEMP_AWAY_END"

        /** ★★★ 3.14.197：通知栏三颗 PendingIntent 的统一 flags（minSdk 25 ⇒ IMMUTABLE 恒可用）。 */
        private val PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        /**
         * ★★★ 3.15.88：切「通知媒体形态」开关后，让前台服务立刻按新开关重刷通知
         *   （渠道 immutable ⇒ 必须删旧建新，走 onStartCommand 里 goForeground 这一条）。
         *   由 [com.qinl.car.pub.wui.WebBridge.setMediaStyle] 通过 [requestNotifyRefresh] 触发。
         */
        const val ACTION_NOTIFY_REFRESH = "com.qinl.car.pub.NOTIFY_REFRESH"

        /** ★ 3.20.51（用户）：通知栏「隐藏 / 显示」按钮 —— 翻转精简模式并重刷通知。 */
        const val ACTION_NOTIFY_HIDE = "com.qinl.car.pub.NOTIFY_HIDE"

        /**
         * ★★★ 3.16.57-OFFLOAD（用户：「给我出个纯托管版本，不需要任何进程调用扫描，
         *   纯托管扫描，不管是亮屏还是息屏，我看一下采样」）：
         *
         *   **实验开关**。true = 进程内 `ScanCallback` 通道完全关闭，判定链输入只剩
         *   托管扫描（`startScan(filters, settings, PendingIntent)`，芯片执行，LOW_POWER），
         *   亮屏 / 息屏一视同仁 —— 目的就是实测托管通道到底能给出多密的采样。
         *
         *   关闭的位置（共 5 处，全部由本开关控制，改回 false 即恢复双通道）：
         *     ① 主循环不再调 [ensureContinuousScan]；
         *     ② [restartScanning] 不再 stop/start 进程内扫描，只重挂托管；
         *     ③ [ensureScanAlive] 关掉 warmup / stall 两类进程内重建；
         *     ④ [onOffloadScanResults] 关掉 1.5s 去重（纯托管下 lastAnyCbAt 由托管帧自己写，
         *        去重会把相邻两批托管帧整批丢掉）；
         *     ⑤ [onDestroy] 保留托管注册（进程重启后系统继续投递，不再每轮付 2 次配额）。
         *
         *   ⚠ 纯托管下「靠近 / 远离」的平滑穿越判定精度必然下降（0.2~0.3Hz vs 5Hz），
         *     这是**实验版**，不是可发布版本。
         */
        const val PURE_OFFLOAD = false

        /** 服务持有的 Application Context（onCreate 赋值），供静态方法 [requestNotifyRefresh] 用。 */
        @Volatile
        private var appCtx: android.content.Context? = null

        /**
         * ★★★ 3.16.x（用户定案「托管扫描」）：**托管扫描结果 action**。
         *
         *   托管扫描（`startScan(filters, settings, PendingIntent)`）由**系统 + 蓝牙芯片**持有，
         *   命中后按本 PendingIntent 投递结果 → BleOffloadReceiver 收下 → 转交本服务。
         *   它与进程内扫描是**两条独立通道**：进程内负责亮屏高帧率，托管负责熄屏/Doze/进程被杀
         *   时的持续可见性（芯片执行，不依赖进程存活）。
         */
        const val ACTION_OFFLOAD_SCAN = "com.qinl.car.pub.OFFLOAD_SCAN"

        /** ★ 3.20.51：后台自动停扫的恢复闹钟（AutoPause 排、到点把服务拉回来）。 */
        const val ACTION_AUTO_RESUME = "com.qinl.car.pub.AUTO_RESUME"

        /**
         * ★★★ 3.20.63：**WiFi 停扫期间的信号复核**（AutoPause 每 5 分钟排一颗）。
         * 与 [ACTION_AUTO_RESUME] 的区别只是语义：那个是"时段到点了，该恢复"，
         * 这个是"信号可能已经掉出门槛了，重判一次"。两者都只是**把服务拉起来**，
         * 真正的判定统一在 onStartCommand 开头的 `AutoPause.sync` 里，不在这里分叉。
         */
        const val ACTION_AUTO_RECHECK = "com.qinl.car.pub.AUTO_RECHECK"

        // ══════════════════════════════════════════════════════════════════════
        // ★★★ 3.21.22（用户 2026-11-04「秒级唤醒 + 降耗电」）
        //
        // 旧实现：自动停采（WiFi / 定时 / 充电）= **把服务 stop 掉**。
        //   代价是「停」很彻底、「起」很昂贵 —— 恢复要走
        //   `startForegroundService → onCreate 全套（凭据/渠道/MQTT/状态恢复）→ onStartCommand
        //   → 起协程 → 建连 → 认证`，端到端 8~30 秒，且 Android 12+ 后台还可能直接被拒。
        //   现场证据：diag-20261104-203510 拔线后 20 分钟没连上，台账上就是这条链断在第 1 环。
        //
        // 现在：**停采不停服务**。
        //   · 服务保持前台常驻（通知栏那条一直在），只是自己进入「休眠态」：
        //     停判定协程 / 断直连 / 注销托管扫描 / 停 RSSI 轮询 / 停媒体探测 —— 全是内存操作，毫秒级；
        //   · 条件解除 ⇒ 原地唤醒：恢复扫描 + 立刻主动连接 + 认证，实测 1~3 秒；
        //   · 用户总开关（BG_PAUSE）仍然**真停服务** —— 那是用户明说要它彻底安静。
        //
        // ⚠ 休眠态仍保留托管扫描（芯片侧 LOW_POWER）是**故意的**：
        //   它是「进程被系统杀掉」这一种场景下唯一还能把我们从系统里拽起来的通道
        //   （PendingIntent 由蓝牙栈持有，不依赖进程存活）。停掉它 = 被杀之后只能等 3 分钟心跳。
        // ══════════════════════════════════════════════════════════════════════

        /** 进入休眠（停采集、保服务）。[AutoPause] 在停采条件命中时发这条。 */
        const val ACTION_IDLE_ON = "com.qinl.car.pub.IDLE_ON"

        /** 退出休眠（恢复采集 + 立刻主动连接）。条件解除时发这条。 */
        const val ACTION_IDLE_OFF = "com.qinl.car.pub.IDLE_OFF"

        /** 服务当前是否处于「休眠态（停采但活着）」。 */
        @Volatile
        private var svcIdle: Boolean = false

        /** 休眠起始时刻（0 = 未休眠）。 */
        @Volatile
        private var svcIdleSince: Long = 0L

        /** 休眠原因（只用于通知 / 日志，取最近一次）。 */
        @Volatile
        private var svcIdleReason: String = ""

        /** 服务实例当前是否活着（不看 isRunning —— 那个要 onStartCommand 才置真）。 */
        fun isAliveNow(): Boolean = svcRef != null

        /** 服务是否在**休眠态**。服务不在 ⇒ 一定不是休眠（进程都没了）。 */
        fun isIdleNow(): Boolean = svcRef != null && svcIdle

        fun idleReason(): String = svcIdleReason

        fun idleSinceAt(): Long = svcIdleSince

        /**
         * 请求服务进入休眠态。
         *
         * ⚠ 服务**已在跑**时用 `startService`（前台服务存活期间应用处于前台服务态，
         *   Android 8+ 允许；只有「纯后台应用 startService」才被拒）。
         * 服务不在时才退到 `startForegroundService` —— 那条在 Android 12+ 后台可能抛
         *   ForegroundServiceStartNotAllowedException，所以 catch 住之后补一颗 1.5 秒的
         *   FGS 闹钟（系统豁免路径）兜底，绝不让「停采」变成「服务随机消失」。
         */
        fun enterIdle(ctx: Context, why: String) {
            svcIdleReason = why
            val alive = svcRef != null
            val i = Intent(ctx, BleScanService::class.java)
                .setAction(ACTION_IDLE_ON)
                .putExtra("why", why)
            try {
                if (alive) {
                    ctx.startService(i)
                } else {
                    ContextCompat.startForegroundService(ctx, i)
                }
            } catch (t: Throwable) {
                AppLog.add("请求休眠失败（" + t.javaClass.simpleName + "）：" + (t.message ?: "") +
                    " → 排 1.5 秒后由系统闹钟拉起")
                try { ServiceWatchdogReceiver.schedule(ctx, 1500L) } catch (swE: Throwable) { AppLog.swallow("ble.scan:240", swE) }
            }
        }

        /**
         * 请求服务退出休眠态（恢复采集 + 立刻主动连接 + 认证）。
         * 服务不在时等价于一次正常启动 —— [start] 里会把「自动停采不算拒绝」放行。
         */
        fun exitIdle(ctx: Context, why: String) {
            if (svcRef == null) {
                start(ctx)
                return
            }
            try {
                ctx.startService(
                    Intent(ctx, BleScanService::class.java)
                        .setAction(ACTION_IDLE_OFF)
                        .putExtra("why", why)
                )
            } catch (t: Throwable) {
                AppLog.add("请求恢复采集失败（" + t.javaClass.simpleName + "）：" + (t.message ?: ""))
                start(ctx)
            }
        }

        /** 当前存活的 [BleScanService] 实例（onCreate 赋值 / onDestroy 清空）。
         *  托管扫描结果优先**直接投喂**给活着的实例，避免无谓地拉起服务。 */
        @Volatile
        private var svcRef: BleScanService? = null

        /** 服务不在时暂存的托管扫描结果（onCreate 时消费）。 */
        private val pendingOffloadResults = java.util.concurrent.ConcurrentLinkedQueue<ScanResult>()

        /** ★ 3.16.x：托管帧去重窗口 —— 进程内回调这么"新"就说明它在正常工作，托管帧直接丢。 */
        const val OFFLOAD_DEDUP_MS = 1500L

        /**
         * ★★★ 3.16.x：**托管扫描结果的静态转交口**（由 BleOffloadReceiver 于主线程调用）。
         *
         *   两条路，各司其职：
         *    · 服务**活着**（熄屏被掐的只是进程内 ScanCallback 的投递，进程还在）⇒
         *      把结果 post 到主线程，喂进与进程内回调**同一条**判定链（零启动开销、零扫描配额）；
         *    · 服务**已死**（进程不在）⇒ 暂存结果并尝试拉起前台服务（被系统拒绝也无妨，
         *      START_STICKY + 心跳链兜底）。
         */
        fun onOffloadScanResults(ctx: Context, results: ArrayList<ScanResult>) {
            val svc = svcRef
            // ★★★ 3.21.23：休眠态**直接丢弃**托管帧，连记账都不做 ——
            //   否则每一批投递都要唤醒一次进程，而「停采」的全部意义就是不要醒。
            if (svc != null && svc.idleMode) return
            if (svc != null) {
                // ★★★ 3.16.x：**活性记账必须放在去重之前**。
                //   下面那条去重会在「进程内 1.5s 内有回调」时把托管帧整批丢弃（亮屏时的常态）
                //   ⇒ 记在去重之后就永远看不到托管投递，托管注册哑掉了也测不出来。
                svc.offloadLastHitAt = System.currentTimeMillis()
                svc.handler.post {
                    // 进程内回调仍然活跃 ⇒ 托管帧是重复的，丢弃（同一帧喂两次会把 dy 拉平，
                    // 污染「平滑穿越」判定；进程内通道更密，优先信它）。
                    // ★ 纯托管实验版：进程内通道已关，lastAnyCbAt 由托管帧自己写 ⇒
                    //   这里必须**跳过去重**，否则相邻两批（<1.5s）会被整批丢掉。
                    // ★ 3.16.58：一旦纯托管自动降级（进程内通道已补挂）⇒ 去重必须恢复，
                    //   否则同一帧被两条通道各喂一次会把 dy 拉平。
                    if ((!PURE_OFFLOAD || svc.pureOffloadFallenBack) &&
                        System.currentTimeMillis() - svc.lastAnyCbAt < OFFLOAD_DEDUP_MS) return@post
                    svc.noteOffloadSample(results)
                    for (r in results) {
                        try { svc.consumeScanResult(r) } catch (swE: Throwable) { AppLog.swallow("ble.scan:306", swE) }
                    }
                }
                return
            }
            // ★★★ 3.21.74（用户 2026-11-09「APP 非常卡」）：**总开关关着就别拉起。**
            //   这是托管扫描这条死循环的第一道闸。即使 stopScan 没生效、
            //   蓝牙栈仍在投递旧注册的命中结果，也不会再把服务叫起来跑一遍 onCreate。
            //   不暂存结果 —— 开关关着时存下来也不会有人消费，只会白占内存。
            if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx)) return
            pendingOffloadResults.addAll(results)
            try {
                ContextCompat.startForegroundService(
                    ctx, Intent(ctx, BleScanService::class.java).setAction(ACTION_OFFLOAD_SCAN)
                )
            } catch (_: Throwable) {
            }
        }

        /** ★★★ 3.16.x：托管扫描侧的错误回调（由 BleOffloadReceiver 于主线程转来）。 */
        fun onOffloadScanFailed(errorCode: Int) {
            val svc = svcRef ?: return
            svc.handler.post { svc.noteOffloadScanFailed(errorCode) }
        }

        /**
         * ★★★ 3.15.88：从任意线程请求前台服务刷新一次通知。
         *   实现 = 给运行中的服务补一个 [ACTION_NOTIFY_REFRESH] 的 startService：
         *   onStartCommand 里处理该 action 走 goForeground（重建渠道 + 重发通知），
         *   媒体形态开关当场生效。服务没在跑时静默忽略（下次 onCreate 自会按新开关建）。
         */
        fun requestNotifyRefresh() {
            val ctx = appCtx ?: return
            try {
                ctx.startService(
                    android.content.Intent(ctx, BleScanService::class.java)
                        .setAction(ACTION_NOTIFY_REFRESH)
                )
            } catch (_: Throwable) {
            }
        }

        /**
         * ★★★ 3.14.149：心跳周期（60s，沿用 3.14.125 删除前的原值）。
         *
         * 服务每被拉起一次 / 每轮心跳都**续排**一次 —— 这条闹钟链一旦断掉，
         * 下次服务真被杀就再也拉不起来了（3.14.125 删掉它之后就是这个下场：
         * 划掉后台静默 52s / 64s，只能手动打开 App 恢复）。
         */
        const val HEARTBEAT_INTERVAL_MS = 60 * 1000L

        /**
         * ★★★ 3.21.22（用户「秒级唤醒并且要降耗电」）：心跳分两档，**按服务实际状态选**。
         *
         * 60 秒一次的心跳是 diag-20261104-203510 里最大的单项耗电：18:08~20:12 共 128 次唤醒，
         * 每次都要走一遍 onStartCommand 自检 + 续排 —— 这一下不打日志、不动扫描、不碰连接，
         * 纯粹是「确认自己还活着」。而它唯一的价值是「服务被杀后到点把它拉回来」。
         *
         * ⇒ 服务**活着**时没必要每分钟自证一次：拉到 3 分钟（正常采集）/ 5 分钟（休眠态）。
         *   真被杀掉的那一刻，最后那颗 3~5 分钟的闹钟就是复活点；同时还有
         *   ① 托管扫描（芯片侧 PendingIntent，进程死了照样投递 —— 车一出现就秒级拉起）；
         *   ② START_STICKY；
         *   ③ 25 分钟远期兜底心跳。
         *   四条线里三条不依赖"高频"，把 60s 压到 180s 是纯赚。
         *
         * ⚠ [HEARTBEAT_INTERVAL_MS] 不再是"恒定间隔"，而是**服务不在时的追赶间隔**
         *   （onDestroy / 划掉后台 / 阶梯那几处仍然是越短越好）。
         */
        const val HEARTBEAT_ALIVE_MS = 3 * 60 * 1000L

        /**
         * 服务活着且处于休眠态（停采保服务）时的心跳间隔。
         * ★★★ 3.24.56（用户「兜底 5 分钟太长了，2 分钟」）：5min → **2min**。
         * 3.24.56 起停采期不再持锁轮询，这一跳是「广播被 ROM 吞掉」时唯一的自我纠正，
         * 5 分钟意味着人站在车边可能干等 5 分钟，2 分钟是可接受的折中。
         */
        const val HEARTBEAT_IDLE_MS = 2 * 60 * 1000L

        /**
         * ★★★ 3.26.81（QL-20261126-002 / diag-20261126-132627：`保持 2124s｜未认证掉线`）：
         * **直连卡死的绝对时长兜底** —— 非 LIVE 阶段（CONNECTING/DISCOVERING/AUTHING）
         * 持续超过本值就强制重建 GATT。
         *
         * 为什么需要它：三道 Handler 看门狗（32s / 5s / 2.5s）在息屏冻结期间全都不执行，
         * 醒来后链路仍停在 CONNECTING，没有任何判据再检查它。
         * 为什么是 4 分钟：正常盲连最长一档 120s + 建连挂死预算 32s ≈ 152s，留 1 倍余量；
         * 心跳 3 分钟一次，实际会在 4~7 分钟内收口。
         */
        private const val STUCK_ABSOLUTE_MS = 240_000L

        /**
         * ★★★ 3.26.169（QL-20261207-004 治本）：连续这么多次「强制重建 GATT」仍卡死
         * （期间从未进 LIVE）⇒ 判服务实例级状态污染 → 心跳处自杀重建整个服务。
         * 2 次 ≈ 两次 4 分钟兜底全部无效（总时长约 8~11 分钟）——远好于「卡死到进程被杀」。
         */
        private const val STUCK_SELFDESTRUCT_AFTER = 2

        /**
         * ★★★ 3.16.79：缺权限时的「复活探针」间隔（30 分钟）。
         *   权限被系统自动撤销后，服务会 stopSelf 且各处都不排自愈 —— 没有这条就是永久等死。
         *   30min 足够低频（不构成自杀循环），又能在用户授权后半小时内自动恢复。
         */
        const val PERMISSION_RETRY_MS = 30 * 60 * 1000L

        // ═══════════ ★★★ 3.16.79：心跳间隔**回到固定 60s**（取消自适应拉长）═══════════
        //   用户 2026-10-21：「蓝牙问题好像解决了，但是后台保护不稳定，没有之前的稳定」
        //
        //   3.16.x 那轮省电优化把间隔做成自适应：连续 5 轮健康 → 拉长到 5 分钟。
        //   代价是**服务被杀后最坏 5 分钟才回来**；再叠上 Doze 的
        //   「allow-while-idle 闹钟最多 15 分钟一次」⇒ 体感就是"划掉后拉不起来"。
        //
        //   而心跳这一下到底干什么？只跑一遍 onStartCommand 的自检 + 续排下一轮，
        //   不打日志、不动扫描、不碰 BleDirectSession 的连接 —— **对蓝牙零影响**。
        //   60s 一次的唤醒成本，远小于"蓝牙守护掉线半小时"的代价，不值得为它省电。
        @Suppress("unused")
        const val HEARTBEAT_RELAXED_MS = 5 * 60 * 1000L   // 已停用（仅留档，别再拿它改间隔）
        const val HEARTBEAT_HEALTHY_NEEDED = 5
        @Volatile var heartbeatGapMs: Long = HEARTBEAT_INTERVAL_MS
        @Volatile private var healthyBeats: Int = 0

        /** 心跳轮结束时的健康评估 —— ★ 3.16.79 起只记数；★ 3.21.22 起间隔改由
         *  [HEARTBEAT_ALIVE_MS] / [HEARTBEAT_IDLE_MS] / [HEARTBEAT_INTERVAL_MS] 三档按状态决定，
         *  本函数不再回写 [heartbeatGapMs]（那条"强制掰回 60s"的兜底正是本轮要拆掉的耗电项）。 */
        fun noteHeartbeatHealth(healthy: Boolean) {
            if (healthy) healthyBeats++ else healthyBeats = 0
        }

        // ★ 3.16.x 耗电修复：screenScan / diagScope 两把 WakeLock 的租约时长。
        //   原来都是 acquire() 无超时 —— 主循环一旦卡死/协程死掉，锁会一直悬挂到服务销毁。
        //   改成 10 分钟租约 + 主循环每轮滚动续租：正常路径永远续着，异常路径最迟 10 分钟自动放。
        const val WAKELOCK_LEASE_MS = 10 * 60 * 1000L

        const val SCAN_DURATION = 2000L  // 窗口扫 2 秒（学习阶段用）
        // ★★★ 3.14.145（用户 2026-10-06：「我到车跟前 2 秒钟，他才解锁」）：**提速到 500ms 一轮**。
        //   原来 1s 一轮 ⇒ 光「连续 2 轮确认」就要 2 秒；再叠上中位窗滞后，实测**3 秒**才解锁：
        //     phone-20261006.log 17:38:10 首个强样本(-42) → 17:38:11 中位仍被旧值拖在 -76（白等一轮）
        //     → 17:38:12 近1 → 17:38:13 近2 → 才判「靠近」。
        //   ⚠★★★ 3.15.92 纯广播模式：下述「连上→停扫/autoConnect 常连」连接模型已废——无 GATT 连接，GattProbe 已删。
        //   配套三处（缺一不可，否则只是把窗口缩短、锁车会变敏感）：
        //     · 探针 RSSI 采样同步 1s → 500ms（GattProbe 的轮询间隔）；
        //     · 锁车侧 CONN_WINDOW / CONN_FAR_CONFIRM 同步翻倍（3→6），时间跨度维持 3 秒不变；
        //       ⚠ 3.15.1 起 CONN_FAR_CONFIRM 已**删除**（改读设置页「去抖次数」）—— 此句仅记当时做法。
        //     · 解锁判定改用**最新样本**而非中位数（中位窗对「刚走近」天然滞后一轮，见下方 ③ 段）。
        // ★★★ 3.15.1（用户 2026-10-09：「为什么是 0.5？我之前让你不是 200ms 以内吗」）：
        //   **回到 200ms 一轮**。演变：200ms（2026-10-02 我自己的记录）→ 换成 GATT 判定源时变 1s
        //   → 3.14.145 提速到 500ms 就停住了。用户要的是 **200ms 以内**，本次归位。
        //   ★ 3.15.92 起纯广播模式：采样节奏由扫描回调决定（真身命中即得），判定轮询独立设速。
        //   时间语义（★★ 3.15.8 起）：**确认不再按"轮数"算** —— 判定窗口 = M 组
        //     （M = 用户设的**防抖秒数**），而每 5 个 200ms 采样 = 1 组 = 1 秒。
        //   ⚠ 历史坑（3.15.7）：那时的确认写成"每轮 +1"，可主循环是 **200ms 一轮** ⇒
        //     标称「3 秒 / 8 秒」实际只有 **0.6 秒 / 1.6 秒** ⇒ 迟滞与慢速通道形同虚设，
        //     实机（用户那台，10-09）出现「锁完 10 秒又解锁」「人在车边(-59)被判远离又锁」。
        //     3.15.8 把判定单位整体换成「组」（1 秒），时间语义与设置页的"秒"直接对齐。
        // ★★★ 3.15.82（用户「高级设置」）：本块带 AdvancedConfig 的常量 = **现场可调** ——
        //   改值写进 prefs，下一次读该常量即为新值（多数为每轮现读 ⇒ 无需重启）。
        //   ★ 3.15.103（用户「去掉解锁和锁车防抖和轮数」）：**这段话里的"确认"机制已整体删除** ——
        //     不再按"轮数/组数"确认，判定 = 单帧命中即触发（防误触发靠净化 + 曲率闸 + 跳变闸）。
        //     以下 3.15.8 的组值描述仅作历史留档。
        // ★★★ 3.16.x（用户 2026-10-15 定案）：判定采样**内置死值、取消自定义**。
        // ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：**已绑定车机只剩一档** ——
        //   判定源恒为直连连接态读数，节奏恒 [ROUND_MS_CONN]（500ms）；原来按广播信号强弱
        //   分「3s / 1s / 0.2s」三档的策略（3.16.x 只在广播模式下生效）**整段作废**，
        //   `ROUND_MS_INSIDE`（1s）随之删除（已无任何引用）。
        //   仍在用的两个：
        //     · [ROUND_MS_NOSIGNAL] —— **未绑定车机**（认车阶段，只能靠广播）的轮询间隔；
        //     · [ROUND_MS_APPROACH] —— [evaluateProximity] 的 roundGapMs 默认值（首次调用兜底）。
        const val ROUND_MS_NOSIGNAL = 3000L
        const val ROUND_MS_APPROACH = 200L
        /** ★ 3.16.70 纯直连：判定节奏 = 直连的 RSSI 读数节奏。
         *  [com.qinl.car.pub.bluetooth.BleDirectSession] 的 `RSSI_POLL_MS` 提供读数；
         *  判定轮询比它更快只会重复读到同一个值（newFrame 去重会挡掉），比它更慢则会漏样本
         *  ⇒ **两者必须同频**，所以这里直接读同一个参数。
         *  ★★★ 3.20.9（用户 2026-10-25）：从硬编码 500ms 改为跟随用户可调的
         *  `scan.rssiPollMs`。
         *  ★ 3.24.67：钳位改为与 [com.qinl.car.pub.bluetooth.BleDirectSession.RSSI_POLL_MS]
         *  完全一致的 500~3000（默认仍是 500）。3000 时 5s 曲率窗只剩 1~2 点 ——
         *  那是 RSSI 侧注释认可的边界，不是这里另立一套。
         *  ⚠ 3.16.72：原来这里的三档常量（`ROUND_MS_NOSIGNAL/INSIDE/APPROACH`）已不参与
         *  已绑定车机的节奏（恒走本值）；`ROUND_MS_NOSIGNAL` 仍用于「未绑定车机」的认车轮询。 */
        val ROUND_MS_CONN: Long
            get() = try {
                /* ★★★ 3.24.67（用户 2026-11-20「不影响灵敏度的情况下怎么省电」）：
                   **钳位必须与 BleDirectSession.RSSI_POLL_MS 完全一致（500~3000）。**
                   同一个 `scan.rssiPollMs`，这里旧写死 100~1000、RSSI 那边 500~3000：
                     · 正常路径不受影响 —— 参数的默认值恒 500（3.22.22 起界面撤了入口、
                       prefs 里的键被一次性清掉 ⇒ `defOf` 的 "500" 生效），两边都是 500，同频；
                     · 但 advSet / 诊断包仍能写这个键（参数本体保留）。一旦被写到 1200，
                       RSSI 每 1200ms 出一个新值，判定却按 1000ms 跑 ⇒ 每 6 次判定有 1 次
                       读到同一个值、被 newFrame 去重挡掉后仍然跑完整套计算（纯空转）。
                   现在两边同一个范围、同一个默认 ⇒ 无论键被写成多少，判定节奏都跟采样节奏锁死。 */
                AdvancedConfig.int("scan.rssiPollMs").toLong().coerceIn(500L, 3000L)
            } catch (_: Throwable) {
                500L
            }

        // ═══════════════════════════════════════════════════════════════════
        // ★★★ 3.16.64（用户定案「常连模式下不扫描」）：**广播扫描的起停判据**
        //
        //   常连模式的真相（`GattProbe`）：
        //     · connectGatt(autoConnect=true) —— 系统底层等车机出现即连，**不依赖应用层扫描**；
        //     · 每 MAX_HOLD_MS=20s **主动断**一次（赶在车机 24s 强拆墙前），300ms 起手重连，
        //       实测 1~2s 回来 ⇒ 如果「断开就扫」，每 20s 一次 startScan，30s 窗口 2 次，
        //       配额必爆（系统 5 次/30s，我们还自我限在 3~4）。
        //     · GATT 连着时车机**不广播** ⇒ 扫描挂着是零帧，白占注册位、白抢射频。
        //   ⇒ 判据不是「是否断开」，而是「**断了还回不来**」：
        //     ① 连着 → 停扫；
        //     ② 20s 主动断的 1~2s 空窗 → 什么都不做；
        //     ③ 回不来（下列任一成立）→ 起扫描兜底。
        // ═══════════════════════════════════════════════════════════════════

        /** 断开后这么久仍未恢复 ⇒ 判定「不是正常重连」，起扫描兜底（正常 1~2s，留 5 倍余量）。 */
        private const val GATT_SILENT_FALLBACK_SEC = 10L
        /** 连续重连失败达到这么多次 ⇒ 起扫描兜底（车开走了 / 蓝牙被强占）。 */
        private const val GATT_FAIL_FALLBACK_COUNT = 3
        /** 断开前最后一次有效读数低于此值 ⇒ 认定「真的走远」，直接起扫描兜底。 */
        private const val GATT_WEAK_BEFORE_DROP = -85

        // ═══════════════════════════════════════════════════════════════════
        // ★★★ 3.15.33（用户 2026-10-10）：「扫0.5 停3秒测试」
        // ═══════════════════════════════════════════════════════════════════
        // 取代 3.15.2-dc1 的「直连模式完全不扫描」：已绑定车机、但**未连接**时，
        // 不再干等 autoConnect，而是**低频主动发现扫** ——
        //   每轮扫一个 500ms 窗口，窗口之间停 3000ms（周期 ≈3.5s、占空比 ≈14%）。
        //   · 扫到车机 → 连上 → 下一轮走"停扫"分支（判定改走连接态 RSSI，与扫描无关）；
        //   · 扫不到   → 停 3 秒再来一轮，直到连上 / 触发结束（静止 30 秒 → 休眠停扫）；
        //   · 保留 GattProbe 的 autoConnect 常连：扫描让系统"见过"车机地址，
        //     帮 autoConnect 更稳地连上（Android 对"从没见过的地址"调 connectGatt 可能 133）。
        // ⚠ 装配要求：[ensureScanAlive] 里三条"按无扫描回调重建扫描"的规则必须跳过 ——
        //   本模式大部分时间窗口外**没有回调**是设计如此，不跳过会被当成"扫描卡住"→ 刷日志风暴。
        // ⚠ 未绑定车机（MAC 空）仍走 2 秒窗口扫（学习/认车阶段），不受此处影响。
        // ★ 3.16.72（用户 2026-10-21「看一下还有什么功能是没有用的？也去掉」）：
        //   `DISCOVER_SCAN_WINDOW_MS` / `DISCOVER_SCAN_GAP_MS` 两个 getter **删除** ——
        //   3.16.x 删掉「窗口扫」之后全仓库零引用，纯死代码（AdvancedConfig 里的对应 Param 同删）。

        // ★ 3.14.14 默认阈值定标（解锁 -70 / 锁车 -80）：
        //   用户报「走到车跟前不解锁」—— 旧默认 -60 太苛刻，车机广播穿门/口袋普遍在 -65~-75。
        //   已存过自定义值的用户不受影响（只有从未设置时才用默认值）。
        const val DEFAULT_RSSI_ENTER = -70
        const val DEFAULT_RSSI_EXIT = -80

        /**
         * ★★★ 3.15.84（用户 2026-10-12「蓝牙联动白等 19.3s」）：
         * **走远锁车时「蓝牙还能不能干活」的连接 RSSI 下限**。
         *
         * 依据：该车 08:41 走远锁车，连接 RSSI 中位 **-91 dBm**，探针刚秒连上、
         * 5 秒后整条 ACL 就断（连一次心跳都没成功：0/0）⇒ 蓝牙直控只会白等一次超时
         * （熄火帧 + 必选锁车帧各超时一次 = 19.3s），而**同一时刻云端 4.4s 就锁上了**。
         * ⇒ 连接信号弱于本值时判定「蓝牙无望」，直接走云端（前提：云端账号可用，见 [skipBleFar]）。
         *
         * ⚠ -85 比锁车线（默认 -80/-77）更低，只吃掉「已经弱到必失败」的极端段；
         *   正常在车边走动（-40~-75）不受影响。
         */
        const val BLE_USABLE_MIN = -85

        const val RSSI_INVALID = 100          // 哨兵：> 0 = 本轮没扫到真实广播

        /**
         * ★★ 3.14.30：扫描器「疑似被系统停掉」的判定线。
         *
         * 用户报「划掉后台后保活了，但不搜索蓝牙、不发送任何东西」——
         * 那种状态有两种形态，这是第二种：scanJob 还在 while 循环里转，
         * 但系统已经把 BLE scanner 静默掐掉，**任何扫描回调都不再来**。
         * 判据 = 距最后一次收到扫描回调超过这个时长（见 [ensureScanAlive]）。
         * 带 MAC 过滤时「车不在附近」也会长时间没回调，所以重建有节流，不会抖。
         *
         * ★★★ 3.16.x（用户定案）：**固定 10s**（取消用户自定义，AdvancedConfig 已删本参数）。
         *   改用可 offload 的服务 UUID 过滤后，熄屏不再必然被掐；本阈值退化为纯兜底 ——
         *   即便真被系统掐掉（权限/配额/Doze），也在 10 秒内拉回，不再罚站。
         *   （历史：3.14.140 曾由 120s 改 50s，当时的盲区 ≈ 阈值本身。）
         */
        const val SCAN_STALL_MS = 10_000L

        /**
         * ★★ 3.14.34：**扫描注册失败**后的重建节流。
         *
         * `onScanFailed` 一旦触发，回调就一条都不会来 —— 等 `SCAN_STALL_MS` 那么久才重建太久了。
         * 失败后立刻重建通常就能好（注册超限、蓝牙栈内部错误都是重试可解的），
         * 但必须节流，否则「重建→又失败→再重建」会变成耗电死循环。
         */
        val SCAN_REBUILD_MIN_GAP_MS: Long get() = AdvancedConfig.long("scan.rebuildMinGapMs")

        /** ★ 3.14.34：`onScanFailed` 之后多久内仍视为「最近失败过」（用于通知诊断显示）。 */
        const val SCAN_FAIL_GRACE_MS = 60 * 1000L

        /**
         * ★★★ 3.14.183（日志实锤：17 用户 / 1254 次）：**扫描注册失败后的冷却**。
         *
         * ## 现场（`pub-logs`）
         *   · `unbound-anon0003` 一次上传的 600 行里，**第 0~553 行全是同一条**
         *     「✗ 蓝牙扫描注册失败（errorCode=2）」—— 5 秒内 550 条（38/89/160/195/68）；
         *   · `249F8943D23B`（nubia NX809J）：113 条，与
         *     「⚡ 检测到信号 → 切持续扫描」**交替**出现。
         *
         * ## 根因（两个条件同时成立才触发）
         *   ① 该机型的蓝牙栈**拒绝注册**（errorCode=2 = 全系统最多 5 个扫描注册，已超限）；
         *   ② `GattProbe.isConnected()` 在 true/false 之间抖动（历史成因，GattProbe 已删） ⇒ [startScanning] 的 while
         *      每轮（500ms）在 [stopContinuousScan] / [ensureContinuousScan] 之间来回切；
         *      每次切回都 `startScan` → 又被拒 → 又记一条日志 ⇒ **2 条/秒、永不停止**。
         *   [ensureContinuousScan] 里 `continuous = true` 是在 `startScan` **之后无条件**设的
         *   —— 系统拒绝走的是**异步回调**，同步这一层根本不知道失败，于是"假记住"了。
         *
         * ## 修法（只作用于「已经失败」的设备）
         *   收到 `onScanFailed` 后进入本冷却：冷却期内 [ensureContinuousScan] /
         *   [lowPowerWindowScan] **直接返回、不再调 startScan**；日志另按
         *   [SCAN_FAIL_LOG_GAP_MS] 降噪（同一 errorCode 至少隔 30 秒才记一条）。
         *
         * ## 为什么「其他用户零影响」
         *   正常设备**永远收不到 `onScanFailed`** ⇒ 冷却值恒为 0 ⇒ 全部门控恒为 false ⇒
         *   行为与本版之前**完全一致**。冷却只在「注册确实被系统拒绝」的设备上生效，
         *   而那些设备在此之前**本来就一条广播都没扫到过**，不存在"变差"。
         *
         * ⚠ 冷却到期后会自动再试一次（自然恢复），不是永久停扫。
         */
        const val SCAN_REG_FAIL_COOLDOWN_MS = 30 * 1000L

        /** ★ 3.14.183：注册失败日志降噪 —— 同一 errorCode 至少隔这么久才记一条。 */
        const val SCAN_FAIL_LOG_GAP_MS = 30 * 1000L

        /**
         * ★★★ 3.15.108（罚站实锤）：MAC 过滤被「无回调」回退后，多久内不允许 onScanResult 重新启用。
         *
         * 现场（13:10:00 一秒内）：`ensureScanAlive` 因 GATT 后车机静默判定「MAC 过滤 50s
         * 无回调」→ 回退 UUID 过滤 + bump；同一秒车机恢复广播、帧到达 → `noteMacFilterUsable`
         * 又判定「静态地址」→ 启用 MAC 过滤 + 再 bump ⇒ 1 秒两次 stopScan+startScan。
         *
         * 后果：白烧 startScan 配额（系统限 5 次/30s，撞限额期间零投递 = 真罚站），
         * 且刚挂上的 UUID 过滤瞬间被换成 MAC 过滤，稳定性全无。
         *
         * 本常量 = 该横跳的冷静期。回退后先用 UUID 过滤正常收帧（本来就能收到），
         * 冷静期过了若地址仍恒同，再启用 MAC 过滤不迟。
         */
        const val MAC_FILTER_RETRY_COOLDOWN_MS = 30 * 1000L

        /**
         * ★★★ 3.14.36：**开扫后多久内一条广播都没有，就判定为「注册没真正投递」并重建**。
         *
         * 用户 22:33 截图核对：进程重启后 41 秒「尚未扫到 / 41s 内无广播」。
         * `startScan` 没抛异常、`onScanFailed` 也没来，但底层就是不回调 ——
         * 进程刚重启、蓝牙栈重绑、或 `stopScan`/`startScan` 贴太近被栈吞掉都会这样。
         *
         * 原来只有 [SCAN_STALL_MS]（120s）一条兜底，而 30 秒的看门狗要跑四轮才够 120 秒，
         * 对「走到车边要解锁」来说等于白等两分钟。15 秒足够排除「车机 1~2 秒播一次」的抖动。
         *
         * ★★★ 3.16.x（用户定案）：**固定 6s**（取消用户自定义，AdvancedConfig 已删本参数）。
         *   改用可 offload 的 UUID 过滤后，开扫零回调主要剩「蓝牙栈重绑 / 注册被吞」这类瞬时态，
         *   6 秒足以判定并重建，进一步压缩盲区。
         */
        const val SCAN_WARMUP_MS = 6_000L

        /** 同一次进程内「开扫零回调」最多重建几次 —— 防止附近真没设备时无限重建。 */
        val WARMUP_REBUILD_MAX: Int get() = AdvancedConfig.int("scan.warmupRebuildMax")

        /**
         * ★★ 3.14.31：前台通知的刷新节流。
         *
         * 快档 200ms 一轮判定，若每轮都刷新通知会过密 —— 2 秒一次既能让用户
         * 在通知栏/锁屏上看到「信号在跳、状态在动」，开销也可以忽略。
         */
        val NOTIF_REFRESH_MS: Long get() = AdvancedConfig.long("scan.notifRefreshMs")

        /**
         * ★★★ 3.14.197（由实例变量上移而来）：本服务实例的创建时刻。
         *
         *   · 通知里显示「已守护 X 分钟」—— 「后台还在跑」最直观的证据；
         *   · WebBridge 的「后台运行」读数（[com.qinl.car.pub.wui.WebBridge.runtimeState]）
         *     也要读它 ⇒ 必须能静态访问，故放 companion。
         *   ⚠ 服务被重建时 `onCreate` 会重新赋值为当前时间 —— 那本来就是"新一轮守护"的起点，
         *     也正是 [com.qinl.car.pub.KeepAliveHelper.runtime] 用来算"连续运行了多久"的输入。
         */
        @Volatile
        var serviceStartedAt = 0L
        // ⚠ 只应由 onCreate 写（那是"新一轮守护"的起点）；别处一律只读。

        /** ★★★ 3.14.197：当前这一轮服务**连续存活**了多久（0 = 服务没在跑 / 未知）。 */
        fun serviceUptimeMs(): Long =
            if (serviceStartedAt > 0L) System.currentTimeMillis() - serviceStartedAt else 0L

        /**
         * ★★ 3.14.32：**服务内**扫描看门狗周期。
         *
         * ★ 3.14.125：原先与 `:guard` 的 60 秒探活互补（`:guard` 管「服务进程还在不在」）；
         *   `:guard` 已随保活三件套移除，本看门狗（进程内，主线程 Handler）独立负责
         *   「**扫描协程**还在不在」。
         * 关键差别：扫描协程一旦死掉，`pushState()` 就不再被调用，
         * **进程内就再没有任何东西能发现这件事** —— 除非有一个不依赖扫描协程的计时器。
         * 所以它在主线程上无条件跑，30 秒一轮去捅 `ensureScanAlive()`。
         */
        val SCAN_WATCHDOG_MS: Long get() = AdvancedConfig.long("scan.watchdogMs")

        /** 用户是否在界面上主动点了「断开守护」——主动关的不许自动复活 */
        @Volatile
        var userStopped: Boolean = false

        // ★★★ 3.14.125（方案二瘦身）：删除 guardBound（双进程守护在岗状态）——
        //   GuardService 已整体移除，"双进程守护"这一行也不再在界面显示。

        /**
         * ★ 3.14.35：服务实例被创建过多少次（持久化）。
         * 划掉后台后如果这个数字一直往上蹦，说明**进程在被反复杀死重启** ——
         * 那是保活问题，不是扫描问题，两者的排查方向完全不同。
         */
        @Volatile
        var bootCount: Int = 0

        const val KEY_LAST_REPORTED_STATE = "ble_last_reported_state"
        /** ★ 3.15.108：最近一次**成功**的自动锁车时刻（冷却用，见 [LOCK_COOLDOWN_MS]）。 */
        const val KEY_LAST_AUTO_LOCK_AT = "ble_last_auto_lock_at"

        /**
         * ★★★ 3.16.54（用户 2026-10-18 指出「60 秒把解锁的时间也判定进去了」）：
         * **解锁成功 ⇒ 上一次锁车的防重复冷却彻底作废**。
         * 冷却防的是「同一秒连做两遍」（3.15.108 误锁链同秒双发），不是「锁车后 60 秒内
         * 发生的一切都不许再锁」。用户手动解锁 → 拿东西 → 离开，是**全新的锁车意向**；
         * 旧实现在"手动解锁"（不走自动判定状态机、activeActionDir 残留 lock）时不清冷却
         * ⇒ 第二次真实锁车被"还剩 XXs"挡掉。供手动路径（WebBridge）与自动路径共同调用。
         */
        fun clearAutoLockCooldown(why: String) {
            try {
                val had = appCtx?.getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE)
                    ?.getLong(KEY_LAST_AUTO_LOCK_AT, 0L) ?: 0L
                appCtx?.getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE)
                    ?.edit()?.remove(KEY_LAST_AUTO_LOCK_AT)?.commit()
                // ★ 3.21.80：清冷却要留痕 —— 「锁车间隔不生效」的现场十有八九是
                //   解锁/转向把冷却擦了（3.16.54 语义），没有这行日志就只能靠猜。
                if (had > 0L) {
                    try {
                        AppLog.add("锁车冷却已清除（$why）—— 上次锁车 " +
                            ((System.currentTimeMillis() - had) / 1000) + "s 前")
                    } catch (swE: Throwable) { AppLog.swallow("ble.scan:734", swE) }
                }
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:736", swE) }
        }
        /** ★ 3.14.35：服务实例被创建次数的持久化键（见 [bootCount]）。 */
        const val KEY_BOOT_COUNT = "ble_boot_count"
        const val RUNTIME_PREFS = "qinl_runtime"

        /**
         * ★★★ 3.14.174（用户：「部分用户反馈后台保活不住，华为用户居多」）：
         *   **最近一次服务实例被创建的时刻**（持久化）。界面「保活体检」直接显示它 ——
         *   「服务最后一次活过来是什么时候」是"保活链到底有没有在工作"最直接的读数。
         */
        @Volatile
        var lastStartAt: Long = 0L

        /**
         * ★★★ 3.14.174：**最近一次拉起来源** —— `托管扫描唤醒` / `心跳闹钟` / `阶梯重试` /
         *   `Activity 或系统重启` / 具体 action。
         *
         *   为什么必须有它：用户报"保活不住"时必须在**一分钟内**分清两种完全不同的故障 ——
         *     (a) 服务一直在、只是判定/扫描不工作； (b) 服务根本没被拉起来过。
         *   没有这个读数，两者在日志里长得**一模一样**（都是"静默"）。
         */
        @Volatile
        var lastStartReason: String = ""

        /** 最近一次服务实例创建时刻的持久化键（见 [lastStartAt]）。 */
        const val KEY_LAST_START_AT = "ble_last_start_at"
        /** 最近一次拉起来源的持久化键（见 [lastStartReason]）。 */
        const val KEY_LAST_START_REASON = "ble_last_start_reason"

        // ★★★ 3.14.111（用户定案：「蓝牙解锁和落锁不需要冷却，只有云端才需要」）：
        //   这个冷却**只作用于云端兜底那一段**（蓝牙失败后才会走到）。
        //   蓝牙是实时判定 + 状态门控（已在「靠近」态就不再触发解锁），
        //   不需要、也不该用时间冷却去拖慢它。
        val AUTO_ACTION_COOLDOWN_MS: Long get() = AdvancedConfig.long("scan.autoActionCooldownMs")

        // ★★★ 3.15.44（用户：「App 划掉后台拉起后为什么会执行锁车或者解锁动作」）：
        //   currentState 原是**纯实例变量**（初值 UNKNOWN），服务一旦重建就归零 ——
        //   重建后第一轮就把「你现在在不在车边」当成一次全新的走近/走远事件动作。
        //   两道护栏：
        //     · 【方案 A】把 NEAR/FAR **持久化**，重建时读回（连同写入时刻，太旧则作废）；
        //     · 【方案 B】重建后 [REBUILD_SILENT_MS] 内**只喂状态机、不执行自动控车**。
        const val KEY_PROX_STATE = "ble_prox_state"           // 持久化的靠近状态名（NEAR/FAR）
        const val KEY_PROX_STATE_AT = "ble_prox_state_at"     // 该状态的落盘时刻
        /**
         * ★★★ 3.26.60（工单 QL-20261125-001「微动开关只会解锁不锁车」）：
         * 最近一次「物理上人在车边」的落盘时刻（目前只有微动按压会写）。
         *
         * 为什么必须落盘：[nearLineAt] 是内存变量，服务被系统重建就归零；而开关屏保活、
         * 看门狗拉起都可能在「微动解锁 → 人走开」这几分钟之间发生（现场日志里 16:47:45
         * 就有一次自愈拉起）。只记内存 ⇒ 重建后位置前提又变空 ⇒ 照样不锁车。
         * 读回上限与 [LOCK_NEAR_PREREQ_MS] 同口径（15 分钟），过期的证据不再采信。
         */
        const val KEY_NEAR_PROOF_AT = "ble_near_proof_at"
        /** 恢复上限：状态保存超过这么久（服务停机太久）⇒ 视为失效，重置为 UNKNOWN。 */
        const val PROX_STATE_RESTORE_MAX_MS = 10 * 60 * 1000L

        /**
         * ★★★ 3.21.34：靠近状态**落盘心跳**。
         *
         *   原来 [persistProximityState] 被 [pushState] 每秒调一次，每次都
         *   `statePrefs.edit()…apply()` —— 而 `statePrefs` 就是 `qinl_runtime`，
         *   **同一个文件里还躺着前端 60KB 的 localStorage 快照**（ConfSnapshot.putLsSnapshot）。
         *   于是每秒钟都要把整份 60KB+ 的 prefs 序列化重写一遍：
         *     · SharedPreferences 的 apply() 是"整文件重写"，不是"改一行"；
         *     · 写盘排队与 WebView 加载 asset、LogUploader 落盘抢同一个 IO 队列
         *       ⇒ 用户滑动时的"发黏"就是它（3.21.32 现场：每 3 分钟一次进程重建，
         *       重建后 WebView 正在加载，这个每秒 60KB 写入正好压在同一个窗口上）。
         *
         *   现在只在**状态真的翻转**时写；状态长时间不变（人一直远离）时，
         *   每 3 分钟补一次时间戳，保证 [PROX_STATE_RESTORE_MAX_MS]（10 分钟）内的
         *   服务重建仍然恢复得出来。写盘频率从 1/秒 降到 1/180 秒。
         */
        const val PROX_STATE_HEARTBEAT_MS = 3 * 60 * 1000L
        /** 服务重建后的自动动作静默期（用户定 3 秒）。 */
        const val REBUILD_SILENT_MS = 3_000L

        /**
         * ★★★ 3.16.78：直控开始前「等长连接就绪」的上限。
         *   之所以要等：长连接正在连接/认证中时，**不要打断它**（认证完复用 = 几十毫秒；
         *   掐掉重来 = 1.5~3s 握手 + 吃车机未认证连接 24s 清理墙的配额）。
         *   之所以有上限：车机拒凭据 / 车不在范围时，无限等会把手动控车卡死。
         *
         * ★★★ 3.21.29：3.21.28 把它改成了 6s，现随整版回退撤销，恢复 4s。
         */
        const val ACTION_READY_WAIT_MS = 4_000L

        var isRunning = false
            private set

        @Volatile
        var handshakeVerified = false
            private set

        /**
         * ★★★ 3.14.134 建；★ 3.16.x（用户 2026-10-15）：**固定死 -95，取消自定义。**
         *   弱于 -95（-96 ~ -99）的帧一律按「没扫到」处理（不参与阈值判定，也不进界面动画）——
         *   那种几乎收不到的极弱帧若被当真实值比阈值，会出现「最后一帧恰好极弱 ⇒ 直接判远离 ⇒ 锁车」。
         */
        const val RSSI_VALID_MIN = -95

        /**
         * ★★★ 3.24.93（用户 2026-11-22，诊断包 diag-20261122-083130「走远不锁车也不报警」）
         *   —— **连接态读数单独一个下限，-110。**
         *
         * 病根（日志铁证，08:22:26~08:28:25）：
         *   · `[直连] RSSI 健康(60s)：请求 120｜回调 120｜末次 -101 或 -102` ——
         *     连接**每 500ms 都在回读数**，链路是活的；
         *   · 同一时刻「靠近诊断」却写 `源=无｜RSSI=无｜净化=无` —— 因为 -101 < -95
         *     被 [RSSI_VALID_MIN] 当成「没扫到」，整批丢掉；
         *   · 于是判定曲线在这 6 分钟**没有任何点**（不是"有值没画"，是值被扔了），
         *     状态一直停在 NEAR，阈值路径与断联判锁都拿不到证据 ⇒ 没锁车、没报警；
         *   · 直到 08:28:46 人走回 -94（重新进 -95 以内）才判出 FAR —— **返回车边才锁车**。
         *
         * 为什么 -95 对广播成立、对连接不成立：
         *   广播本车约 30s 一帧，单帧极弱可能是遮挡/丢帧，用它一帧就判远离确实会误锁（3.16.x 的结论）；
         *   连接是**同一条链路每 500ms 一次**的连续测量，走到 -101 是"人确实在远处"的正常读数，
         *   把它丢掉等于「越走远越没有数据」—— 恰好把锁车方向最需要的证据删了。
         *
         * ⇒ 广播 / 信标仍用 -95（一行不动）；只有**连接态**放宽到 -110。
         *   -110 以下按 -110 记（`-127` 之类的哨兵照旧不进），既保住"很弱"这个结论，又不上曲线出框。
         */
        const val RSSI_CONN_VALID_MIN = -110

        /**
         * ★★★ 3.20.82：**「这一拍没有样本」的显式哨兵**，替换原来的 `-100`。
         *
         * ## 为什么必须换
         * `-100` 是**合法的 dBm 量纲**：它和真实读数同型，下游谁都分不出「测到 -100」
         * 和「没测到」。于是它被当成实测值一路带进界面、通知、日志：
         *   · 通知栏「RSSI -100 dBm ｜ 指令已发出」—— 编出来的读数；
         *   · 失联日志「末帧 -100dBm」—— 读日志的人以为真采到了 -100；
         *   · 下发日志「自动解锁 开始下发（RSSI=-100）」；
         *   · 前端拿它画曲线 ⇒ **一条贴着底边的死线**，看着像「信号没了 = 蓝牙断了」。
         * 而真实情况往往是：autoConnect 把车连着、车机停发可连接广播、连接态读数又被拒，
         * 于是「没有样本」被画成「信号极差」—— 用户以为蓝牙坏了。
         *
         * ## 语义
         * - 本值 = 没有样本，**不是**一个读数；任何展示都必须走 [rssiText]，不得直接拼数字；
         * - 判定链本来就不吃它（`judged == null` 在阈值判定前 return），这里只治展示/上报/日志；
         * - 取 `Int.MIN_VALUE` 而不是 `0`：0 在 dBm 里是不可能的近场值，但仍在 Int 域里；
         *   用最小值让任何「漏改的旧比较」都落到最显眼的一侧而不是悄悄成立。
         */
        const val RSSI_NO_SAMPLE = Int.MIN_VALUE

        // ═══════════════════════════════════════════════════════════════════════════
        // ★★★ 3.20.45（用户 2026-10-28）自动锁车复核节奏 —— 四个数字全部来自用户口述：
        //   「这个是所有联动执行完成之后再去读取车况。这次做成3秒后开始。每2秒一次。一共5次。」
        //
        //   为什么要这么改（PLATE_0003 10-28 16:40 实证）：
        //     · 锁车帧 16:40:27 写出，车机**当秒**就用 0x3D 报了四门锁=2（已锁）；
        //     · 而 16:40:28 拉的云端车况 `locked=false`（车云还没同步），
        //       4 秒后复核必然判「没锁上」⇒ 白补发一次云端，台账写成「蓝牙锁车失败」；
        //     · 16:40:35 云端才追上 —— 那 8 秒的同步延迟才是真凶，不是蓝牙失败。
        //   同一台车把复核延时改成 20 秒后立刻判成功（16:41:10），反证了这一点。
        // ═══════════════════════════════════════════════════════════════════════════

        /** 等联动链（熄火→锁车→关窗）跑完的上限；超时不再等，照常复核。 */
        const val BLE_CHAIN_WAIT_MS = 15_000L

        /** 联动完成后多久采第一次（⚠ 3.24.17 起实际节奏看 [RECHECK_AT_MS]，本常量只留作语义基准）。 */
        const val RECHECK_FIRST_MS = 3_000L

        /** 两次采样之间的基准间隔（⚠ 3.24.17 起已改为递增退避，见 [RECHECK_AT_MS]）。 */
        const val RECHECK_GAP_MS = 2_000L

        /* ★★★ 3.24.17（用户 2026-11-17）：**锁车云复核的采样节奏改成递增退避**。

           现场（diag-20261115-143346 / PLATE_0032）：五次采样全是
           `[WatchCloud] 车况触发 DNS 失败且确认无网络`，时间点 3/5/7/9/11s
           **全部落在「屏=灭」区间**；14:33:03 屏一亮，云端立刻受理。

           为什么固定 2 秒一条救不了：息屏后系统先掐 WiFi、再进 Doze，
           这个过程是**渐进**的 —— 3~11 秒整段都在"网络正在断下去"的谷底，
           再多打几次也只是在同一个死窗口里重复失败，还把日志刷满。

           改成递增退避 3 / 6 / 10 / 15 / 21 秒：
             · 前两次仍在最快窗口（体感不变，正常情况第 1 次就成）；
             · 后三次拖到 15s、21s，跨过"手机刚放进口袋 → 系统完成省电切换"这段，
               并且有机会撞上「用户抬手看一眼屏幕」那一刻（屏亮即联网）。
           总窗口 21s，最坏代价是台账晚 10 秒落结论 —— 比"复核永远失败、每次都补发一次云端锁车"划算。

           ⚠ 实际等待时刻只看 [RECHECK_AT_MS]（按下标取，改节奏只改这一个数组），
             [RECHECK_FIRST_MS] / [RECHECK_GAP_MS] 已不再参与计算，只留作文档基准。 */
        val RECHECK_AT_MS = longArrayOf(3_000L, 6_000L, 10_000L, 15_000L, 21_000L)

        /** 一共采几次。 */
        const val RECHECK_SAMPLES = 5

        /**
         * 云端快照 `time` 是**秒级**、本地 `logTs` 是毫秒，两者时钟不同源（云端有校时 offset）。
         * 判「这份快照是不是锁车之后产生的」时留 1 秒容差 —— 宁可少判一秒，也不接受更旧的。
         */
        const val RECHECK_CLOCK_SLACK_MS = 1_000L

        /* ★★★ 3.24.75（用户 2026-11-21 定案）——**门态拦下后的「3 分钟布防补锁」**。

           原话：「这个被拦截一次后 做布防 3分钟 每次 dk钥匙用0x3d 老钥匙用云端
                  检测到门关或者后备箱关后10秒处于上锁线下方就补发锁车」

           旧行为是**当场干等**最多 10 分钟（3.21.16），拦下的这一刻台账不落、告警不发 ——
           人已经走远，App 一声不吭。现在拦截立刻成立（日志/告警照发），补锁交给后台布防。 */
        /** 布防总时长。 */
        const val LOCK_GUARD_MS = 180_000L
        /** 布防期间每一轮看一次门/箱（DK 读 0x3D；老钥匙现拉云端）。 */
        const val LOCK_GUARD_STEP_MS = 10_000L
        /** 门/箱确认关好之后**再等**这么久，信号仍在上锁线下方才补发（人可能只是带上门又走回来）。
         *  ★ 3.26.91（用户 2026-11-27 定案）：10 秒 → 3 秒。原话「不需要等 10 秒。3 秒就行」。
         *  这 3 秒只是防「门带上又立刻拉回来」，不是防人走远 —— 那件事由 [isBelowLockLine] 判。 */
        const val LOCK_GUARD_AFTER_CLOSED_MS = 3_000L

        /* ★★★ 3.24.75（用户 2026-11-21）——**老钥匙的锁车复核单独一套节奏**。
           原话：「老钥匙复核只复核一次 10秒后 新鲜度30秒」。

           老钥匙蓝牙不推 0x3D ⇒ 复核只有云端一个信息源，而车云同步本身要 3~6 秒；
           3/6/10/15/21s 连采 5 次在这条线上是纯白等（前两次必然读到锁车前的旧快照）。
           ⚠ 3.24.75 的解法开错了药：把「新鲜度 30 秒」落成 `now - 30s`，
           等于把闸门关掉（锁车**之前**的快照全放行）。3.26.121 只放宽窗口、不动基准：
             · 基准恒为 logTs（锁车帧时刻），早于它的快照一律丢弃并换新串号重触发；
             · 窗口靠多采几轮覆盖上报延迟 —— 10s / 20s 各采一次，每次云端 pollMax=4
               （≈2.5s 唤醒 + 4 轮 × 1.2s ≈ 6s）⇒ 覆盖到 26 秒左右，拿到就停。
           代价：老钥匙复核请求从「1 次触发 × 2 轮」涨到「2 次 × 4 轮」，
           换来真能判出锁没锁，而不是拿旧快照瞎判再白补发。 */
        val LEGACY_RECHECK_AT_MS = longArrayOf(10_000L, 20_000L)

        /** 老钥匙每次采样的云端轮询次数（DK 固定 2 轮：有 0x3D/0x32/0x36 实时帧兜底，云端只是辅证）。 */
        const val LEGACY_CLOUD_POLL = 4





        // ══════════════════════════════════════════════════════════════════
        // ★★★ 3.14.143（用户 2026-10-06：「去掉广播 专注连接 开始做」）
        //
        //   判定链的数据源从「广播 RSSI」整体换成「GATT 连接态 RSSI」。
        //
        //   依据（3.14.142 实测，不是推测）：探针一连上车机，车机就**停止广播**
        //   （BLE 标准行为）⇒ 广播扫描整整 3 分钟一条都收不到（同期别的比亚迪车能收到，
        //   证明扫描通道是活的，是本车不播）⇒ 判定链拿到的 `RSSI=-62` 是 3 分钟前的缓存值。
        //   而连接态 RSSI 是：**每秒一个值、有效 175/175、3 分钟零断开、熄屏也照样读**。
        //
        //   ★★★ 3.15.92（用户定案「只用扫描 去掉gatt」）：回到纯广播 —— 扫描就是判定数据源
        //   （真身命中的广播 RSSI），已绑车机挂持续扫描（LOW_LATENCY），不再建 GATT 探针连接。
        // ══════════════════════════════════════════════════════════════════

        /** 中位数窗口长度。★ 3.14.145：3 → 6（轮询提到 0.5s/轮后，6 个样本仍 = 3 秒窗）。
         *  ★ 3.15.1：轮询回到 200ms/轮后，6 个样本 = **1.2 秒窗**（不是跟随缩到 3 秒）。
         *  故意**保持是 6 个样本**：中位数的作用是抗单点野值（穿墙/口袋导致的偶发低 RSSI），
         *  6 个样本里 1~2 个野值不影响中位，所以**按样本数**保留比按时长放大更合适；
         *  顺带让"走远"反应更快（这正是用户要的方向）。 */
        val CONN_WINDOW: Int get() = AdvancedConfig.int("scan.connWindow")

        // ══════════ ★★★ 3.15.103（用户：「去掉解锁和锁车防抖和轮数」）══════════
        //
        //  原来**两套「轮数」**叠加在判定上：
        //    · CONN_NEAR_CONFIRM（解锁：需连续 N 轮达标，默认 2）；
        //    · DEBOUNCE_COUNT_V2（锁车：需连续 N 轮达标，默认 5，界面「去抖次数」）。
        //  两者 3.15.103 一起删除 ⇒ 判定 = **单帧命中即触发**。
        //  取而代之的防误触发手段是 [ProximityRssiFilter] 这条链：
        //    净化（回归外推 + 野值阻尼 + EMA）+ 曲率反向突变拦截 + 单步跳变拦截 + 中位窗诊断。
        //  ⇒ 不再有「轮数」「去抖次数」任何参数（前端输入框、原生桥方法、凭据键都已移除）。

        /**
         * ★ 连接失联多久 → 判「走远」→ 锁车。
         *
         * 走远时 BLE 连接必然先恶化再断（物理规律），而**断连 / 读不回 RSSI**
         * 本身就是「人已经离开」的强信号 —— 这正是 KeyGo 的
         * 「BLE 意外断连也触发锁车（兜底保护）」。
         *
         * ★ 3.15.92 纯广播模式：语义 = 「曾经扫到过本车广播、但失联超过这么久 → 判走远锁车」。
         *   活性时间戳 = lastAdvHitAt（最近一次真身命中）；从没扫到过（App 刚启动/车不在附近）
         *   时不判，维持原状态不动。
         */
        val CONN_LOST_LOCK_MS: Long get() = AdvancedConfig.long("scan.connLostLockMs")

        /**
         * ★ 3.15.107（「connLostLockMs 30s vs 广播新鲜期 45s 不自洽，一失联立刻锁车」）：
         * 失联判锁在「样本新鲜期」之外的额外余量。★ 用户 2026-10-15 定案：失联判锁基准 60s
         * ⇒ 余量 30s→15s，使 lostFloor = 45000 + 15000 = 60000，不再把 60s 顶回 75s。
         *
         * 失联判锁是「彻底没帧」的兜底路径；「真走远」由阈值路径负责（净化值 ≤ 离开阈值，
         * 信号渐弱判锁）。兜底路径的宽限必须 ≥ advFallbackMs + 一个广播周期，否则就是
         * 「样本还新鲜（45s 内）就判走远」——广播偶发丢 1~2 帧（Doze 冻结 / 扫描卡顿 /
         * 兜里遮挡）都会误锁。
         */
        const val CONN_LOST_EXTRA_MS = 15 * 1000L

        /**
         * ★★★ 3.15.108（用户 2026-10-14 09:32 车内误锁两次·熄火+关车窗+锁车）：**锁车持续确认**。
         *
         * judged 要**持续**低于离开阈值这么久才真正锁车（0 = 关闭，回到单帧即锁）。
         *
         * 为什么必须有：删掉「连续确认轮数」（3.15.103 用户指令）后，锁车 = 单帧命中即触发；
         * 而阈值窗只有 10dB（默认进-70/离-80），兜里遮挡造成的缓降（实测 judged -62→-81，
         * 17 秒）末帧超阈 1dB 就锁 —— 曲率闸拦突变、拦不住渐变，跳变闸同理。
         * 现场铁证：锁车后 7 秒信号就恢复到 -78、20 秒到 -58，人一直在车里。
         *
         * 只作用于锁车方向；解锁路径不受影响（走近的灵敏度是刚需）。
         */
        val FAR_CONFIRM_MS: Long get() = AdvancedConfig.long("prox.farConfirmMs")

        /**
         * ★★★ 3.21.59（用户 2026-11-07「锁车 95 以下算断联」）：**锁车方向的「断联线」**。
         *
         * 语义（3.20.76 起演进）：
         *   · ≤ 本阈值（默认 **-95dBm**）⇒ 视为「已断联」——车已经不在可通信范围，
         *     与「彻底没帧」同等对待，直接按远离执行；
         *   · 不再要求确认窗先建好、也不再要求「必须有 judged」（旧版 -90 打断要求
         *     `judged != null`，而真断联时 judged 恒 null ⇒ 那条判据在断联现场永远不成立，
         *     这正是「平滑掉到线下、差几秒没满 5s 就断联 → 不锁车」的根因）。
         * 只在锁车方向生效（解锁路径一个字不动）。可经 `prox.lockInterruptRssi` 调，0 ⇒ 用默认 -95。
         */
        val LOCK_INTERRUPT_RSSI: Int get() {
            val v = try { AdvancedConfig.int("prox.lockInterruptRssi") } catch (_: Throwable) { 0 }
            return if (v == 0) -95 else v
        }

        /**
         * ★★★ 3.21.59：断联判锁的**持续下限**。
         *
         * 单帧掉到断联线以下、或单个广播周期偶发丢帧，都不该立刻锁车（野值 / 瞬时遮挡）。
         * 持续 1 秒（正常轮询 200ms ⇒ 至少 3~5 轮）才是「真的没信号了」。
         */
        const val LOCK_BREAK_HOLD_MS = 1000L

        /**
         * ★★★ 3.21.82（用户 2026-11-09「远离靠近的第一时间为什么发一次锁车」）：
         * **断联判锁可用的读数新鲜期**。
         *
         * `rssiFilter.value()` 在断开后**不清空**，保留断连前最后一个 EMA。
         * 连接刚建立、首次 readRemoteRssi 还没回来时，这个残留值会被当成"当前读数"，
         * 于是"人正在走近、只是还没读到第一帧"被误判成"车已经不在范围"。
         * 现场（PLATE_0001 07:35:00）：残留 -98 ≤ 断联线 -95，1 秒就锁了车。
         *
         * 3 秒 = 与 [probeFresh] 同口径（连接态读数本来就 500ms 一个点，3 秒足够）。
         */
        const val JUDGED_FRESH_MS = 3_000L

        /**
         * ★★★ 3.16.43（用户 2026-10-18：「锁车曲率压根没生效」）：**锁车穿越余量**（dB）。
         *
         * 判「进入远侧」时必须**真的掉到阈值以下这么深**，否则只认「坡度确实在往下走」。
         * 为什么：PLATE_0001 15:40:36 实测净化 -81 vs 离开阈值 -80，只低 1dB、坡度≈0，
         * 却靠「持续 5 秒」锁了车 —— 那就是噪声贴着阈值线抖，不是人走远。
         * 6dB ≈ 半个阈值窗，也与「解锁要涨够 needRise(≥4.8dB)」对称。
         */
        private const val FAR_MARGIN_DB = 6

        /**
         * ★ 3.16.44：自动动作蓝牙重试的**总预算**（毫秒）。
         *  超过它立即放弃蓝牙转云端 —— 防止「重试」变成新的罚站（云端兜底也要时间）。
         */

        /**
         * ★ 3.16.44：解锁成功后的**锁车抑制窗**（毫秒）。
         *  防「解了又锁」：解锁动作会打断判定链，judged 短暂沿用旧低值（现场：前 80 秒
         *  一直平在 -80，解锁后 6 秒被判「≤-80 持续 5s」反手锁车 —— 而信号其实在 -48 往上冲）。
         *  解锁后立刻跑远的场景：8 秒后正常累计锁车确认（5s），慢 8 秒无感。
         */
        private const val UNLOCK_LOCK_SUPPRESS_MS = 8_000L

        /**
         * ★★★ 3.24.28：NEAR 状态下「可以再算一次走近」的**武装**标记（见 unlockFresh / nearHitTrust）。
         *
         * 置位：净化值跌到**离开阈值**以下（= 用户自己设的「走远」线）。
         * 消费：一次「走近」判定成立并被状态机采纳（currentState 置 NEAR）。
         * 初值 true：会话刚开始时 currentState 可能是继承来的 NEAR（人一直没走远、没有 FAR 帧），
         *   第一次真上穿必须放行 —— 这正是 3.24.27 要修的那个 bug。
         *
         * 为什么不用时间冷却：3.24.27 用「距上次解锁成功够久」，而自动解锁一直被别的守卫
         * 拦着时永远不成功 ⇒ 冷却永不生效 ⇒ 阈值附近抖一下就触发一次（现场 14 分钟 99 次）。
         * 用滞回才有物理意义：**没真的走远，就不算又走近。**
         */
        @Volatile private var nearRearmed: Boolean = true

        /* ★★★ 3.24.73（用户 2026-11-21）：
           **信标独立通道。**
           硬件的真实布局：原车发射器在车上（耳朵/后视镜一带），自己配的第三方信标在
           后备箱右侧 —— 两个点，不是一圈。因此：
             · 解锁：两条腿各自判「靠近」，任一条成立就解锁（**或**）；
             · 锁车：车机和信标都不构成「在近侧」时才建窗；
             · 信标**永远不能单独触发锁车** —— 它只盖住车尾 2~3 米，从车头走开时
               它立刻变弱，让它决定锁车等于「从车头离开必锁不上/乱锁」。
           为什么不再把信标折算成车机量纲（3.24.63 的 bcnCal）：PLATE_0029 实测，
           站后备箱时车机 -72（被车身挡住）、信标 -28，差 44dB；在那个位置学出来的
           「偏置」是遮蔽差不是设备差，折算后「人在后备箱」反被判成 8~10 米外。
           ★ 3.24.74：3.24.73 的「环绕保护窗」已按用户指令整块撤除，见锁车分支。
           ★★★ 3.24.84（用户：「谁强肯定用谁」「为什么额外增强的信标要设置车外的阈值」）：
           **偏置折算整块取消，融合改成纯 `maxOf(车机, 信标)`。**
           PLATE_0001 实证：信标原始 -25 dBm，被 21dB 偏置减成 -46 —— 用户原话
           「那你配置信标的意义何在」。现在谁的 dBm 大就用谁，两边都是 500ms 级新帧。
           同时删掉 3.24.73 的「车机很远时信标不许开门」否决 —— 它分不清「人走到 10 米外」
           和「人绕到车尾被车身挡住」，PLATE_0029 22:20:39 就是后者被判成走远而锁了车。 */

        /** 信标连续达标（≥ 它自己的门槛）的起点。0 = 当前不达标。 */
        @Volatile private var bcnNearSince = 0L

        /** 信标最近一次「低于 门槛-6dB」的时刻 —— 上穿判据（5 秒内必须有过低点）。 */
        @Volatile private var bcnLowAt = 0L

        /** 信标解锁被闸挡下后的重试时刻（3s 一次，防 1Hz 刷判定）。 */
        @Volatile private var bcnRetryAfter = 0L

        /** 信标达标要连续这么久才算「在车边」——防冷启动单帧 -28 直接开门。 */
        private const val BCN_NEAR_HOLD_MS = 1_500L

        /** 上穿判据：5 秒内必须先低于「门槛−6dB」，否则视为「一直贴着」不重复开门。 */
        private const val BCN_UP_GAP_DB = 6
        private const val BCN_UP_WINDOW_MS = 5_000L

        /** 信标这条腿的重新武装线：跌破 门槛−8dB ＝ 人确实离开过那台信标。 */
        private const val BCN_REARM_GAP_DB = 8

        /**
         * ★★★ 3.24.39（用户 2026-11-19「**远离靠近前几个信号出现在上锁线下面 不能参与锁车判断
         *   没有超过锁车线的，一律不应该加入判断**」，diag-20261119-072257 / 074305）：
         * **锁车方向的「人在近侧」位置前提。**
         *
         * 现场（PLATE_0001 / 3.24.37）：人从 20 米外慢慢走向车，40 秒里净化 -90 → -85 一路爬，
         *   **全程压在锁车线 -80 下面、从没超过**。旧判据只看「状态≠FAR + 现在在远侧 + 平滑」，
         *   于是人越走越近的那一段被当成「人正在走远」⇒ 在信号谷底锁了车（示波器上橙色
         *   「锁车」标记就在谷底）。vivo 那台同症：3 小时零采样后第一帧 -91 ⇒ 立刻建远离窗。
         *
         * 物理事实：**只有先到过锁车线上方，才有资格"离开"它。** 因此：
         *   · 每帧净化值 > 离开阈值（= 锁车线）就刷新本时间戳；
         *   · 直连 LIVE（连得上 = 车就在射频范围内）同样刷新；
         *   · 建远离确认窗 / 断联判锁都要求本时间戳在 [LOCK_NEAR_PREREQ_MS] 内。
         *
         * 代价与护栏：信号天生压在锁车线下方的极端姿态（手机贴地/深兜）会锁不上车 ——
         *   但那种姿态连解锁线都够不着，判定层本来就"看不见"这个人，锁不了比误锁安全。
         */
        @Volatile private var nearLineAt: Long = 0L

        /**
         * ★★★ 3.26.174（工单 QL-20261209-008「远离无法锁车」）：**恢复后远侧连续帧计数**。
         *
         * 背景：3.24.39 的位置前提 [nearLineAt] 是「15 分钟内确认过在锁车线上方」。
         * 手机被 Doze 冻结 20+ 分钟后恢复，人在车边 → 走远的**过渡全程发生在冻结期**，
         * 恢复后第一帧就已经在线下方（-87 → -90 → -95，30s 一帧持续渐弱）——
         * [nearLineAt] 停在冻结前（> 15 分钟），前提过期 ⇒ 远离确认窗永远建不起来
         * ⇒ 自动锁车永不触发（diag-20261209-184027：18:28:53/18:29:23/18:29:53 三连拦）。
         *
         * 重建判据：本计数 ≥ [POST_GAP_FAR_STREAK_NEED]（连续两帧净化值都在锁车线下方）
         * ⇒ 用**新鲜证据**替代过期的「靠近时间戳」。安全锚保留 [nearLineAt] > 0：
         * 本次会话从没确认过靠近的（App 刚启动人就在远处 / 首帧就是弱值）照样被 3.24.39 挡住。
         *
         * 维护点：每帧判定后——净化值回到锁车线上方（> 离开阈值）⇒ 归零（人回来了）；
         * 在线下方（≤ 离开阈值）⇒ +1；judged == null（无新帧）⇒ 不动（冻结/失联期间保持）。
         * 只喂锁车方向的前提重建，解锁路径一个字不沾。
         */
        @Volatile private var postGapFarStreak: Int = 0

        /**
         * ★★★ 3.26.93（工单 QL-20261127-007）：**微动按压把 FAR 归位成 NEAR 的时刻**（0 = 无）。
         *
         * 只服务于「解锁后 8 秒内不判锁车」这一道网（[lockSuppressedAfterUnlock]）。
         *
         * 为什么必须单独记：归位后 `currentState == NEAR`，断联判锁（[breakHit]）立刻具备
         * 前置条件。而微动按压的典型形态就是**车机掐链**（无帧），`silentHeldMs` 1 秒就满 ——
         * 云端回包还没回来（`lastUnlockOkAt` 尚未更新），车会被判定成「人已走远」当场锁上。
         * 拿按压时刻起算 8 秒，正好覆盖「掐链 → 云端回包 → 车真解锁」这段空窗。
         */
        @Volatile private var microFlipAt: Long = 0L

        /**
         * ★ 3.26.93：锁车方向的「刚解锁/刚微动解锁」抑制。
         *
         * 两个来源取其一：真正解锁成功（[ActionFeedback.lastUnlockOkAt]）与微动归位
         * （[microFlipAt]）。后者是为了盖住"解锁指令还在路上"的空窗，见该字段注释。
         * 只拦锁车方向的建窗/断联判锁，不影响解锁与手动操作。
         */
        private fun lockSuppressedAfterUnlock(now: Long): Boolean {
            if (now - ActionFeedback.lastUnlockOkAt < UNLOCK_LOCK_SUPPRESS_MS) return true
            return microFlipAt > 0L && now - microFlipAt < UNLOCK_LOCK_SUPPRESS_MS
        }

        /** ★ 3.24.39：被「近侧前提」拦下的日志限频（30s 一条，防刷屏）。 */
        @Volatile private var nearPrereqLogAt: Long = 0L

        /** ★ 3.24.41：被「链路刚建立、读数未沉淀」拦下的日志限频（30s 一条）。 */
        @Volatile private var linkSettleLogAt: Long = 0L

        /**
         * ★★★ 3.24.77（致命回归修复）：**本连接第一条读数的时刻**。
         *
         * 3.24.74 把沉淀期起点写成了 `probeAliveAt`（= [BleDirectSession.lastAliveAt]），
         * 可那是**最后一次** RSSI 回调 —— 探针 500ms 刷一次 ⇒ `now - 起点` 永远是 0~0.5s
         * `< 4s` ⇒ `linkSettle` 恒真 ⇒ 远离确认窗一辈子建不起来 ⇒ **永不自动锁车**。
         *
         * 铁证 diag-20261121-192814：链路 19:25:10 就 LIVE，
         *   19:26:21 / 19:26:51 / 19:27:45 三次「沉淀中 0s」（当时已连续 40 秒净化 < -80，
         *   5 秒确认窗早该兑现）；状态全程停在 NEAR，连「远离」都没进去过。
         *
         * 现在：连接序号（[connConnectedAt]）一变就清零，本连接拿到**第一条**读数时钉死一次。
         */
        @Volatile private var settleConnAt: Long = 0L
        @Volatile private var settleFirstAt: Long = 0L

        /**
         * ★★★ 3.21.82（用户 2026-11-09 定案）：**媒体蓝牙断开后的「解锁 / 布防」静默窗**。
         *
         * 「如果是媒体蓝牙断开拉起的采集，10 秒内的解锁和启动不生效就好了呀」
         *
         * 车机熄火/下电 ⇒ A2DP 立刻断 ⇒ 这是「人正在下车」的物理事实。
         * 窗内：不自动解锁、不布防「拉门上电」。
         * 10 秒的依据：人从驾驶位出来、关门口袋里挪动，正常 3~5 秒走完；
         * 留一倍余量，既盖住读数台阶（现场 5 秒后才跳），又不至于让人走回车边白等。
         */
        const val MEDIA_LOST_MUTE_MS = 10_000L

        /**
         * ★★★ 3.24.46：「车没锁就不做自动解锁」这道闸，只认**这么新鲜**的「未锁」证据
         * （见 [com.qinl.car.pub.MicroSwitchGate.lockedFreshNow]）。
         *
         * 为什么必须有上限：锁位三路来源里有两路是「上一次知道的状态」，可能停在
         * 「用钥匙锁车之前那次未锁」。拿陈旧的「未锁」去拦，就变成「锁好车回来解不开」。
         * 车内熄火那一刻，0x3D / 云端都在几十秒内说过「未锁」，3 分钟足够覆盖
         * 「停好车、在车里坐一会儿才熄火」；而钥匙锁车走开再回来，早已过期 ⇒ 不拦。
         */
        const val UNLOCKED_EVIDENCE_MS = 180_000L

        /* ★★★ 3.26.79（用户 2026-11-26「把用车速判定的前置条件全部取消。云端车速判定很容易导致误判」）：
           **临时下车的「每 30 秒拉云端行驶数据、车速 ≥5 就取消临停」整条链路删除。**
           云端 `speed` 是快照值，会带着上一段行程的残值推上来（3.22.07 已有实证：
           刚熄火 19 秒报 38 km/h），拿它当「车开走了」的判据 ⇒ 人在车边买个东西也被取消临停。
           现在临停只按自己的时间窗走，不再被车速打断。 */

        /**
         * ★★★ 3.18.1（用户 2026-10-24「为什么进入会先上锁」）：**归位后的锁车免疫窗**（毫秒）。
         *
         * 现场铁证（diag-20261024-074003）：
         *   07:37:37 状态归位（连续两帧 ≥ -80，原状态=FAR，只改状态不动作）
         *   07:37:37 **同一秒**「远离确认窗开始」（judged=-78 ≤ -70，且 -78 ≤ -76 命中 farDeep 免检）
         *   07:37:42 累计满 5s → 蓝牙锁车（此时窗斜率 **+0.30dB/s** —— 人在往车边走）
         *   07:37:52 趋势解锁 -70 → -59
         * ⇒ 人走近 → 先被锁一次（还熄火）→ 10 秒后才解锁。归位本身就是「人已经到近侧」的证明，
         *   这一秒起锁车判定就该闭嘴，等它安静一会儿。
         *
         * 12 秒的依据：归位/解锁之后人若真要走，正常步速 3 秒出 3 米、8 秒已掉 15dB 以上；
         * 免疫窗只挡「建窗」，窗内掉得够深够快的话 12 秒后照样一次建窗 + 5 秒确认，全程不误事。
         */
        private const val LOCK_AFTER_RELOCATE_MS = 12_000L

        /**
         * ★★★ 3.18.1：锁车确认窗内「实际回升」的作废门限（dB）。
         *
         * 确认窗建窗那一刻记下当时的净化值（[farBaseJudged]），窗内**相对建窗值**回升超过这个数
         * ⇒ 人掉头往回走 ⇒ 计时清零。
         * 为什么用「相对建窗值的净值」而不是只看坡度：慢速掉头（坡度只有 +0.2dB/s）坡度门永远够不着，
         * 但这 5 秒里净值照样能爬 1~2dB，再等 5 秒就是净涨 4~5dB —— 净值会说话，坡度不会。
         * 3dB 取在「噪声单帧摆动（±2dB）之上、真折返（≥4dB）之下」，且只用于**作废已建好的窗**
         * （不是用于准入），所以不会像「净涨否决准入」那样把真走远卡死。
         */
        private const val LOCK_ABORT_RISE_DB = 3

        /**
         * ★★★ 3.15.108：**自动锁车最小间隔**（跨重启 / 跨服务实例，prefs 持久）。
         *
         * 09:32:45 现场：一次误锁链完成后的**同一秒**又触发第二次（熄火+关车窗+锁车连做两遍）。
         * 触发路径有两条，都靠本项兜住：
         *   ① 同状态重复触发 —— 链执行期间 actionBusy 挂着判定，链完那一刻状态还没翻，
         *      下一轮 FAR 再次命中（autoAction 的「动作链在执行」互斥只挡进行中的 job）；
         *   ② START_STICKY 与看门狗拉起**两个服务实例**并存，各跑一条判定循环、各锁一次。
         * 「熄火 / 关车窗」是不可逆动作，绝不允许连做 —— 所以用 prefs 而不是实例变量。
         */
        /**
         * ★★★ 3.22.22（用户 2026-11-12「取消两次锁车间隔 删除代码」）：
         *   **设置项与参数已删**（AdvancedConfig 的 `scan.lockCooldownMs` 整条移除、界面撤掉入口），
         *   但**护栏本身保留并固定 60 秒** —— 它挡的不是"用户手滑"，而是下面这两条真实故障：
         *     ① 同状态重复触发：链执行期间 actionBusy 挂着判定，链完那一刻状态还没翻，
         *        下一轮 FAR 再次命中；
         *     ② START_STICKY 与看门狗拉起**两个服务实例**并存，各跑一条判定循环、各锁一次。
         *   「熄火 / 关车窗」不可逆，连做两次的后果远大于"多等一分钟"。
         *   ⇒ 删除的是旋钮，不是保险丝。
         */
        private const val LOCK_COOLDOWN_MS: Long = 60_000L

        /**
         * ★★★ 3.14.144（用户 2026-10-06「我在车里他还反复锁车」）：**防冻结护栏**。
         *
         * 本轮距上一轮超过这个值 ⇒ 主循环刚被系统冻过（正常 1s 一轮，留 5 倍富余）。
         * 实测 13:42:22~13:43:29 整个进程被 Doze 冻了 67 秒（那 67 秒连每秒一条的
         * 「靠近诊断」都没有 ⇒ 是整进程停摆，不是探针单独坏），一睁眼就拿 67 秒前的
         * 旧时间戳判「人走了」→ 误锁。冻结期间 lastAdvHitAt（广播命中）不会更新，
         * 所以那一轮的失联计时**必然是陈旧值，不可信**。
         */
        const val CONN_FREEZE_GAP_MS = 5 * 1000L

        /**
         * 最近一次**真实**读到的 RSSI（[RSSI_NO_SAMPLE] = 这一拍没有样本）。
         *
         * ★★★ 3.20.82：初值与「无样本」写入值都从 `-100` 改成 [RSSI_NO_SAMPLE]。
         *   旧写法把「没读到」编码进 dBm 数值域，下游（通知 / 日志 / 前端 JSON）只能靠范围猜，
         *   猜错一次就变成「RSSI -100 dBm」这种编出来的实测值。
         */
        @Volatile
        var lastRssi: Int = RSSI_NO_SAMPLE
            private set

        // ★ 3.14.26：去极值平均后的 RSSI（NaN = 当前窗内没有有效样本）。
        //   界面用它驱动信号动画 —— 平均值的抖动远小于瞬时值，动画才「稳」。
        @Volatile
        var lastRssiAvg: Double = Double.NaN
            private set

        // ★★★ 3.15.104（用户：「自动控车判断为什么用的不是处理后的曲线值？」）：
        //   **判定实际比较的那个值**（[ProximityRssiFilter] 输出的净化值 judged）。
        //   Int.MIN_VALUE = 本轮没有有效样本 ⇒ 判定链没跑，界面曲线该断开而不是画假值。
        //   在此之前 bleState 只下发 rssi(原始) 与 rssiAvg(功率域平均窗 med)，而前端把
        //   rssiAvg 当「判定曲线」实时画 ⇒ **界面上实时那段画的根本不是判定用的值**
        //   （只有从原生历史读回的那段是）。现在曲线、阈值线、判定三者同源。
        @Volatile
        var lastJudged: Int = Int.MIN_VALUE
            private set

        /**
         * ★★★ 3.21.18（用户 2026-11-04「信号丢失2秒后直接上锁」）：
         * 最后一次拿到**有效判定信号**的时刻（ms）。0 = 本会话从来没有过。
         *
         *   为什么不能只看 [lastJudged]：没有样本时它被写成 [Int.MIN_VALUE]，
         *   分不出「1 秒前刚丢」和「10 分钟没信号」—— 而这两者对锁车决策完全相反：
         *   前者是刚离开（再等等），后者是人/车已经失联（直接锁）。
         */
        @Volatile
        var lastJudgedAt: Long = 0L
            private set

        // ★ 3.14.26：本轮是否真的扫到目标广播（供界面区分「实扫」与「没扫到」）
        @Volatile
        var lastFound: Boolean = false
            private set

        // ★★ 3.14.27（用户：「我在车里他老是自动锁车」「有时候走云端，不走蓝牙」）：
        //   把「最近一次真扫到目标的时刻」提到 companion，让 WebBridge 也能读到 ——
        //   锁车是否值得先试蓝牙，靠的就是它（见 WebBridge.cmd 与 autoAction）。
        @Volatile
        var lastSeenAt: Long = 0L
            private set

        /** 记录「刚刚真扫到目标」。信号新鲜度 = now - lastSeenAt 越小越新鲜。 */
        fun markSeen() { lastSeenAt = System.currentTimeMillis() }

        /**
         * 扫描"挂载代次"：绑/解绑后 +1，扫描主循环发现代次变了就重挂一次扫描
         * （filter 从「无过滤」↔「UUID」切换，判定分支也跟着换）。
         */
        @Volatile
        var scanFilterEpoch: Int = 0
            private set

        /**
         * ★ 3.14.169 建 / 3.15.13 改：**外部改了 [CredentialManager.BLE_TARGET_MAC] 之后，让扫描 filter 重挂**。
         *   登录直连备料（[com.qinl.car.pub.byd.BydLoginKeyFetch]）在**服务之外**写 MAC，
         *   原来只有 [bindCar] 会 `++` ⇒ 自动绑定/重绑的新 MAC 要等下一轮才发现。
         */
        fun bumpScanFilterEpoch() { scanFilterEpoch++ }

        /**
         * ★★★ 3.15.9x（用户）：示波器「息屏取样本」诊断开关。
         *   开启后：①持 PARTIAL_WAKE_LOCK 防 Doze 冻结 CPU（息屏后 GATT 探针的 handler 轮询照跑）；
         *           ②扫描恒开（不因静止/开车停扫描）。
         *   用途：把手机息屏放兜里走一圈，回来打开示波器看完整波形，
         *   用来区分「信号问题 / 滤波设置 / 控制指令」到底卡在哪一环。只采样、不发任何控制指令。
         */
        @Volatile
        var diagMode: Boolean = false
            set(value) {
                field = value
                try { diagSink?.invoke(value) } catch (swE: Throwable) { AppLog.swallow("ble.scan:1386", swE) }
            }
        /** 息屏取样本开关的持久化 key（值 "1"/"0"）。 */
        const val DIAG_MODE_KEY: String = "diag.scopeKeepAwake"

        /* ★★★ 3.24.05：趋势解锁专用常量整块删除 —— TREND_POCKET_MARGIN_DB / LOCK_RSSI_KEY /
           NEAR_FLOOR_MARGIN_DB 三个只有趋势通道读，而该通道自 3.22.22 起 `trendOn = false`
           恒不可达，没有任何活引用。 */

        /**
         * ★★★ 3.20.62：口袋遮挡**学习延迟** —— 翻转后等这么久再算「遮挡衰减量」。
         *
         *   翻转瞬间本身是一段 10~15dB 的台阶（几百毫秒到 2 秒），它不属于"正常遮挡后的稳定读数"。
         *   所以要避开它：前窗取翻转前 3 秒，后窗取翻转后 1.5~4 秒（见 maybeLearnPocket）。
         *   4 秒也是本车机 500ms 采样周期下的 8 个样本，够算中位数。
         */
        const val POCKET_LEARN_DELAY_MS: Long = 4_000L

        /**
         * ★★★ 3.16.33（用户 2026-10-18）：趋势解锁的**曲率尖峰门**（窗内最大 |二阶差分|）。
         *   掏出手机 = 信号「台阶」：1~2 秒陡升 20~40dB 后横住不动 —— 台阶的二阶差分
         *   是一对 ±30dB 级的尖峰；真走近是连续爬坡，二阶差分全程 ±1~5。
         *   窗内只要冒出超过本值的曲率尖峰 ⇒ 整窗形状判「含突变」，本窗拒判。
         *   （与 [prox.stepJumpDb] 互补：那个拦「这一帧」，这个拦「整个窗」——
         *     净化层把台阶摊薄、单步门漏网的场合由它兜住。）
         */
        const val TREND_SPIKE_DB: Int = 10

        /**
         * ★★★ 3.16.33：趋势解锁的**两窗确认 + 空档拦截**参数。
         *   · 相邻前一个窗也满足形状条件（D>0、R≤门限、无尖峰）才真触发（防单窗抖动）；
         *   · 窗内相邻样本间隔超过本值 ⇒ 视为「扫描空窗后的第一窗」，不判
         *     （冀E 实锤：14s 空窗后信号从 -89 跳上 -75 平台，裸判据会提前 65s 误解锁）。
         *   广播低帧率模式（帧间隔可到 5s）不会被误拦：门限取 max(本值, 窗长/2)。
         */
        const val TREND_GAP_MS: Long = 2500L
        const val TREND_MIN_WINDOW_COVER: Double = 0.5

        /**
         * ★★★ 3.16.40（用户 2026-10-18）：**绝对阈值通道的空档拦截**（新帧间隔上限）。
         *
         *   实锤（PLATE_0002 / 20261018.log 13:01:53~13:02:03）：扫描断了 11 秒，
         *   帧率恒定 0.0Hz、RSSI 一路复读 -73；13:02:05 恢复后**第一帧直接跳到 -66**。
         *   绝对阈值通道只看 [newFrame]，不看中间断了多久 ⇒ 空窗后第一帧的假跳变
         *   只要跨过进入阈值就立刻判解锁（趋势通道有 TREND_GAP_MS 兜着，阈值通道一条都没有）。
         *
         *   本值 = 相邻两个**新帧**之间允许的最大间隔。超过 ⇒ 该帧只更新显示，不参与
         *   「上穿」判定（等下一帧正常节奏再判）。
         *   取 3s：正常广播 1~16Hz、常连探针 2Hz，都远小于它；只有真断档才会超。
         */
        const val FRAME_GAP_MAX_MS: Long = 3000L

        /**
         * ★★★ 3.26.89：帧周期学习的上限。
         *
         *   超过它的一律先当**真断档**，不写进周期史 —— 否则一次 30 秒断线就能把门限
         *   拉到几十秒，之后真正的断链再也判不出来（空窗保护被打穿）。
         *   老钥匙 0x28 最慢 5s/帧，6s 足够覆盖；真有 >6s 周期的车，靠
         *   [learnFrameGap] 的「连续 3 帧同量级」兜底（约 20~60s 收敛）。
         */
        const val GAP_LEARN_MAX_MS: Long = 6_000L

        /** 空窗门限 = 周期中位数 × 2.5。1Hz 车算出来 2500 < 3000，仍走 [FRAME_GAP_MAX_MS]。 */
        const val GAP_LIMIT_FACTOR_NUM = 5L
        const val GAP_LIMIT_FACTOR_DEN = 2L

        /**
         * ★★★ 3.26.90：原始样本「单帧跳变」闸。
         *
         *   现场（2026-11-27 截图）：净化曲线 5 秒内从 -96 跳到 -20、再回 -96。
         *   RSSI 差 76dB ≈ 距离差 4000 倍（30 米 ↔ 7 毫米），人不可能 5 秒走完来回 ——
         *   这是假读数（车机连接态功率档 / PHY 切换、协议栈校准表切换、或强干扰）。
         *
         *   **为什么现有单步闸拦不住**：`prox.stepJumpDb = 20` 比的是**净化值**的相邻差，
         *   而 EMA(α=0.2) 把 76dB 的台阶摊成每步 15~19dB —— 每一步都 < 20，闸门全程不触发，
         *   4~5 帧后净化值真的爬到 -20，上穿成立 ⇒ 误解锁。3.24.84 取消信标 +6dB 上限后，
         *   任何一路冒出极强读数都会直接进融合，这条路更容易被踩。
         *
         *   **策略**：在**原始样本层**识别，不在净化层。跳变超过 [RAW_JUMP_DB] ⇒
         *   [RAW_JUMP_HOLD_MS] 内不判「自动」锁/解锁（人为动作、微动、磁力、手势不受影响）。
         *   跳变后若信号**继续增强**（人真的在走近）则提前解除，避免误伤口袋取出 / 遮挡解除。
         */
        const val RAW_JUMP_DB = 30
        const val RAW_JUMP_HOLD_MS = 8_000L
        /** 跳变后继续增强这么多 ⇒ 认定人在走近，提前解除冷却。 */
        const val RAW_JUMP_RELEASE_DB = 12
        /** 跳到贴天线区间（> -30dBm）绝不提前解除 —— 那不是"人走近"能达到的电平。 */
        const val RAW_JUMP_ABS_CEIL = -30
        /** 幅度超过这个数的跳变一律不提前解除：人走近 50dB ≈ 距离差 316 倍，同样不可能。 */
        const val RAW_JUMP_MAX_RELEASABLE_DB = 50
        /** 跳变后信号仍停在跳变值这个范围内 ⇒ 判为「平台未散」，冷却到期继续封。 */
        const val RAW_JUMP_PLATEAU_DB = 5
        /** 平台型假高点最多封到跳变后这么久（防止无限延长）。 */
        const val RAW_JUMP_MAX_HOLD_MS = 30_000L
        /** 每次到期发现平台还在，续封这么久。 */
        const val RAW_JUMP_EXTEND_MS = 3_000L

        /**
         * ★★★ 3.16.41（用户 2026-10-18）：**空窗恢复观察期**。
         *
         *   只拦「空窗后的第一帧」不够 —— 真凶是恢复后把一次跳变拆成两步：
         *   PLATE_0002 13:02:58~13:03:04 零帧 7s → 首帧 -57（断前 -85，跳 28dB）
         *   → 第二帧 -72，这一帧的「跨步」只有 4dB，`平滑上穿 -73` 成立 ⇒ 误解锁（13:03:07 门开了）。
         *   图上那段是**空白**（采样点只有真帧才画），空白后面直接冒出解锁标注 —— 就是这条路径。
         *
         *   本值 = 恢复后多久内整段不判解锁。3s 足够让跳变收敛（正常帧率 1~10Hz 至少 3 帧）。
         *   代价：真走近若恰好赶上一次空窗，最多晚 3 秒开门；换来「断线后不回跳误开」。
         */
        const val GAP_RECOVER_MS: Long = 3000L

        /**
         * ★★★ 3.22.22（用户 2026-11-12）：「App 不是采集停止导致的无采样 5 分钟后 突然出现
         *   采样点在解锁线上方 默认靠近解锁」。
         *
         * 5 分钟是"非计划空窗"的门槛：正常广播 30s 一帧、常连探针 0.5~2s 一帧，
         * 到这个量级只可能是**进程被冻/被杀重启、BLE 栈掉线、或本机蓝牙真的关了** ——
         * 全都不是"用户走了一段路"能解释的。这类空窗后的首点即使落在解锁线上方，
         * 也**不能当"走近"的证据**，见 [suddenGapAt] 的说明。
         */
        const val UNEXPECTED_GAP_MS: Long = 5 * 60_000L

        /** 计划内恢复的认定窗口：退出休眠后这么久内的空窗算"用户自己要采的"，允许归位直通。 */
        const val RESUMED_TRUST_MS: Long = 60_000L

        /* ★★★ 3.23.2：冷启动归位补判的位置门（见 [relocatedColdStrong]）。
           · 归位那一刻要比进入阈值高 10dB（-65 ⇒ -55）—— 车机在 3 米外都到不了这个值；
           · 补判时允许回落到 +6dB（-59），防人站定时手挡住手机掉几点。 */
        const val COLD_RELOCATE_STRONG_DB: Int = 10
        const val COLD_RELOCATE_HOLD_DB: Int = 6
        /** 归位后要求持续这么久再补判（给"人走到门口又走开"留反悔窗口）。 */
        const val COLD_RELOCATE_HOLD_MS: Long = 3_000L
        const val COLD_RELOCATE_WIN_MS: Long = 60_000L
        /** 只有服务起来后的前 N 帧才算"首帧即强"（再多就说明状态机是活的，走正常通路）。 */
        const val COLD_RELOCATE_FIRST_FRAMES: Int = 3
        /** 帧间隔超过这个值 = 长期失联后的首帧（正常广播 30s 一帧、连接态 1s 一帧）。 */
        const val COLD_RELOCATE_GAP_MS: Long = 60_000L

        /**
         * ★★★ 3.16.67（用户 2026-10-20 定值 10 秒）：「**阈值通道归位补判**」的有效窗口。
         *
         *   现场（PLATE_0007 22:29 / PLATE_0008 22:21，3.16.66 双车同症）：
         *     锁车联动三步（熄火→关窗→锁车）各自重连握手，探针让路 ⇒ 10~20s 零帧；
         *     用户此时走回，信号 -100 → -70 陡升；
         *     恢复首帧 `frameAfterGap` + 之后 3s `inGapRecovery` 整段不判
         *     ⇒ `crossedNear`（v1<阈值 且 现值≥阈值）**永远不会再成立**；
         *     归位逻辑把状态翻 NEAR（只改显示不动作）⇒ 阈值通道彻底断流，绿线一根都不出现。
         *
         *   修法：归位后本窗口内，只要「帧新 + 平滑 + 现值 ≥ 进入阈值」就补判解锁。
         *   护栏：要求 [seenBelowEnterAt]（最后一次低于阈值）也在本窗口内 ⇒
         *     必须「刚刚真的在阈值下方待过」，冷启动人坐车里不会误解锁。
         *
         *   用户原话：「不用 1 分钟。我们断档不会有那么长时间，只需要在 10 秒内我都感觉可以了。」
         */
        const val ABS_RELOCATE_MS: Long = 10_000L

        /**
         * ★★★ 3.26.151（用户 2026-12-07「补，但是不能误判」）：**归位后持续爬升补判**。
         *
         * 现场（QL-20261207-003 / diag 12:06）：
         *   12:06:22 重连后首帧 -80 == 进阈值 -80 ⇒ 状态归位（原状态 FAR，只归位不动作）；
         *   12:06:24 -72、12:06:25 -57、12:06:26 -67、12:06:27 -76 —— 人已经走到车边，
         *   但 `crossedNear` 要求「上一帧在阈值下方」，归位后所有帧都在上方 ⇒ 永不再成立，
         *   一次都没解锁。
         *
         * 与 3.24.99 删掉的那四条补判的区别（那四条被删是因为「只看位置、不看过程」）：
         *   这一条**只认过程**，且过程必须同时满足：
         *     · 归位后至少 [RELOC_CLIMB_MIN_N] 个**新帧**（不是一帧窜上来）；
         *     · 相对归位点净升 ≥ [RELOC_CLIMB_DB]（不是站定抖动）；
         *     · 中途最低点不得比归位点低 [RELOC_CLIMB_TOL] 以上（是"一路上来"不是"掉下去又弹回"）；
         *     · 每一帧都过单步平滑闸（[smoothNear]，跳变不算）；
         *     · 当前值必须 ≥ 进阈值（位置门不放松）；
         *     · 只补一次（[relocFixUsed]），动作真发出后立刻作废。
         *   再加两道来源门：只认「原状态 = FAR 的归位」（[relocatedFromFar]）且
         *   不是非计划长空窗（[relocatedFromSuddenGap]）—— 冷启动/服务重建的"第一眼就在车边"
         *   没有爬升过程，天然进不来。
         */
        const val RELOC_CLIMB_WIN_MS: Long = 8_000L
        const val RELOC_CLIMB_MIN_N: Int = 3
        const val RELOC_CLIMB_DB: Int = 6
        const val RELOC_CLIMB_TOL: Int = 3

        /* ★★★ 3.26.197 首帧持续确认窗（见 [holdFixAt] 注释）。
           WIN = 窗总寿命（要盖过空窗恢复观察期 GAP_RECOVER_MS=3s）；MIN = 最短持续时长；
           N = 最少帧数；TOL = 容差（窗内跌到 解锁线-TOL 以下即作废）。
           时序类旋钮不给界面，写死。 */
        const val HOLD_CONFIRM_WIN_MS: Long = 15_000L
        const val HOLD_CONFIRM_MIN_MS: Long = 2_000L
        const val HOLD_CONFIRM_MIN_N: Int = 3
        const val HOLD_CONFIRM_TOL_DB: Int = 3

        /**
         * ★★★ 3.24.49（用户 2026-11-19「连续解锁 3 次」diag-20261119-214055）：
         * **「重新武装」的最小滞回宽度（dB）。** —— 见 [nearRearmed]。
         *
         * 现场：阈值填成 **进-88 / 离-88**（同一个数），净化在 -90 ↔ -88 之间抖：
         *   21:32:14 -90→-88 解锁①；21:32:15 -90→-88 解锁②；21:32:18 -89→-88 解锁③。
         *   3.24.28 的武装条件是 `judged <= exitThreshold`，进/离相等时滞回宽度 = 0 ——
         *   跌 1~2dB 就算"真的走远了"，下一帧回到线上又算一次"走近"。
         *   而 3.24.28 同时把时间冷却整段删掉了（换成重新武装），所以零滞回时没有任何第二道网。
         *
         * 修法：武装线 = `min(离阈值, 进阈值 - 本值)`：
         *   · 进-80 / 离-88（常规，相差 8dB）→ 武装线仍是 -88，行为一字不变；
         *   · 进-88 / 离-88（相等）        → 武装线 -91，抖动不再触发；
         *   · 进-78 / 离-80（只差 2dB）    → 武装线 -81，补足到 3dB。
         * 只作用于 [nearRearmed]；[farZone] / 锁车窗口 / 失联判锁一律仍用离阈值。
         */
        const val NEAR_REARM_GAP_DB: Int = 3

        /**
         * ★★★ 3.24.54（用户 2026-11-19「解锁成 ×19 合适吗？车辆一直执行解锁命令，
         *   寿命使用情况你考虑过没？」）：**自动动作硬限流**（见 [autoAction]）。
         *
         * 为什么必须有：判定层再严密，也是靠 RSSI 这种本身就在抖的量在做决定。
         * 一旦哪天又出现一个没想到的组合（口袋补偿、归位抢跑、零滞回…前三次都是这么来的），
         * 后果不是"波形难看"，是**车门电机被连敲十几下**。所以要在最外层加一道与判定
         * 完全无关的闸：同方向 GAP 之内只允许真的下发一次。
         *
         * 取值依据：正常「走远锁车 → 再走近解锁」的物理过程远大于 30 秒（下车、走开、
         * 再回来），30 秒不会挡住任何真实使用；而抖动连发是"秒级"的，一刀全拦。
         * 动作方向分开计时：解锁后被立刻判定要锁车（或反之）不受影响。
         */
        const val AUTO_UNLOCK_MIN_GAP_MS: Long = 30_000L
        const val AUTO_LOCK_MIN_GAP_MS: Long = 20_000L
        /**
         * ★★★ 3.24.55：**自动锁车后的冷静期** —— 见 [autoAction]。
         *
         * 刚自动锁完车、人正在走远，这时候判到"走近"只能是信号假象。
         * 真要回来拿东西，走回来也要十几秒；真有人回来按门把手，微动解锁照样开。
         */
        const val AUTO_UNLOCK_AFTER_LOCK_MS: Long = 20_000L

        /**
         * ★★★ 3.26.97（工单 QL-20261127-011「离开不锁车」）：**被「车辆启动状态拦截」
         *   挡下的锁车，多久后重判一次**（见 [lockRetryAt] / [lockBlockedByEngine]）。
         *
         * 现场 14:23:38 远离判定成立 → autoAction 被熄火闸拦下；判定层却已把状态置 FAR、
         * 窗口清空 ⇒ 14:26 熄火后也再没有任何路径能补锁（FAR 状态下断联判锁要求 NEAR、
         * 60 秒兜底要求 != FAR、建窗同样要求 != FAR）。
         *
         * 10 秒：判定的空闲轮询是 200ms~3s，重判太密会刷日志和动作台账；
         * 太慢则熄火后要干等。10 秒既不会重复下发（真下发过一次就有 20 秒硬限流兜着），
         * 也能让「车一熄火就补锁」落在用户可感知的范围内。
         */
        const val LOCK_ENGINE_RETRY_MS: Long = 10_000L

        /**
         * ★★★ 3.24.78：锁后冷静期「补判」的最长等待（见 [unlockRetryAt]）。
         *
         * 冷静期一过就补，但只认「人还在车边」（净化 ≥ 进入阈值且本帧平滑）；
         * 没人、没读数、读数掉回去，都在这条窗口内自然作废。30 秒足够覆盖
         * 一次断联重连 + 首帧迟到，又不会把一个早已离开的人补开一次门。
         */
        const val UNLOCK_RETRY_WIN_MS: Long = 30_000L

        /**
         * ★★★ 3.24.99（用户 2026-11-22「谁让你关的？啥时候授权你把这个给我取消了」
         *   ＋「我让你取消的是信号突然出现在解锁线上方，这种发解锁指令的这个代码」）：
         *   **走近自动解锁恢复开启。3.24.95 整条停用是理解错了 ——**
         *   用户要去掉的是「信号凭空出现在解锁线上方就发解锁」那几条补判，
         *   不是「走近解锁」这个功能本身。
         *
         * 开关保留（true），三处触发点照常：
         *   ① 主上穿（净化上穿进入阈值）
         *   ② 锁后冷静期补判
         *   ③ 信标独立通道
         * 「凭空出现」那一类已在 [nearHit] 处整条剔除（只留 nearHitAbs）。
         */
        const val AUTO_UNLOCK_NEAR_ENABLED: Boolean = true

        /**
         * ★★★ 3.24.39：「人在近侧」证据的有效期 —— 见 [nearLineAt]。
         *
         * 取 15 分钟而不是几秒：正常「下车走远」几秒内就建窗，几秒足够；
         * 但要容忍**息屏托管采样**（实测均值 143s、最长可到 180s）与**服务重建**把
         * 中间那段采样吃掉 —— 只要 15 分钟内确认过"在锁车线上方"，就承认这是"离开"。
         *
         * 反方向的风险：在车边晃了 10 分钟再走开，照样能锁（正确）；
         * 早上第一次走到车前（上次在车里是几小时前）则**不建窗**（正确，本函数要挡的就是它）。
         */
        const val LOCK_NEAR_PREREQ_MS: Long = 15 * 60_000L

        /**
         * ★★★ 3.26.174（工单 QL-20261209-008）：位置前提「恢复重建」所需的**远侧连续帧数**。
         *
         * 取 2 不取 1：恢复后第一帧可能恰好是弱值野帧（芯片缓存 / 遮挡瞬断），
         * 两帧连续在锁车线下方（30s 广播节拍下 = 持续 ≥30s）才承认「人确实在远侧」。
         * 与 3.24.74 方向闸（dy ≤ 0 不升）、5 秒持续确认窗、回升作废叠加生效，
         * 不新增任何 UI 旋钮。
         */
        const val POST_GAP_FAR_STREAK_NEED: Int = 2

        /**
         * ★ 3.24.41：直连链路刚建立后的**读数沉淀期** —— 这段时间内不新建远离确认窗。
         *
         * 刚连上那几秒 `readRemoteRssi` 常给出极低值（链路协商/缓存），而常连模式下它是
         * 唯一采样源，没有任何东西能校正它。diag-1119-161529 16:14:37 就是"刚 LIVE 报 -95"
         * 直接建窗、7 秒后锁车（人还在车边）。
         *
         * 取 4 秒：500ms 一轮的 RSSI 回调足够刷新 8 次，正常车机的首个有效值都在 1 秒内；
         * 同时远短于「走远」所需的确认窗（5 秒），不影响真离开。
         */
        const val LINK_SETTLE_MS: Long = 4_000L

        /* ★★★ 3.24.05：effectiveNearFloor / rememberLockRssi（趋势通道「动态地板」）删除 ——
           唯一调用点就在趋势解锁分支内（trendOn 恒 false），锁车侧从未读过它。 */

        // ═══════════ ★★★ 3.15.91（用户）：示波器原生侧采样缓冲 + 触发标注 ═══════════
        //   划掉后台后前端 WebView 进程死，localStorage 那套存不下划掉期间的波形；
        //   原生（前台服务保活）在采样循环里持续记录 + 落盘，重开 App 拉回完整波形。
        //   触发标注 = 「判定达成（本该发解锁/锁车）」时刻，无论自动控制开关都记 ——
        //   没开自动控制时只在波形上画竖线标注，不发任何指令（与 autoAction 完全解耦）。
        /* ★★★ 3.23.78（用户 2026-11-16）：「双显示信号曲线和采样曲线」——
           `bcn` = 同一时刻「车外增强信标」的实时 RSSI（0 = 这一拍没有信标读数）。
           和 raw/filt 同一条时间轴，前端画第二条线即可叠在同一张示波器上。
           不单独开缓冲：同一个点、同一个落盘、同一份增量接口，天然对齐。 */
        data class ScopePoint(val t: Long, val raw: Int, val filt: Int, val bcn: Int = 0)
        data class ScopeTrigger(val t: Long, val action: String)

        private val scopeBuf = java.util.concurrent.ConcurrentLinkedQueue<ScopePoint>()
        // ★★★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
        //   媒体曲线的独立缓冲（scopeMedia 队列）/ 抽稀常量 / lastMediaScopeAt **整块删除** ——
        //   示波器只剩「原始采样 / 判定曲线 / 进入阈值 / 离开阈值」四要素。
        private val scopeTriggers = java.util.concurrent.ConcurrentLinkedQueue<ScopeTrigger>()

        private var scopeLastSaveAt = 0L

        /** ★ 3.21.77：示波器波形落盘专用线程（daemon，随进程走）。见 [scopeSave]。 */
        private val scopeSaveExec: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "qinl-scope-save").apply { isDaemon = true }
            }

        /** ★ 3.21.77：同一时刻只允许一轮落盘在飞（上一轮没写完就跳过，避免排队堆积）。 */
        private val scopeSaving = java.util.concurrent.atomic.AtomicBoolean(false)

        // ★★★ 3.16.0（用户「蓝牙断开了，判定曲线怎么还稳在 -70」）：最近一次波形点的时刻。
        //   失联判定：距上点 ≥5s 仍无新鲜样本 → 插一个 raw=filt=0 的**断点**（有效 RSSI 恒为负，
        //   0 不可能是真样本），前端画线遇断点断开 —— 失联段不再被连线填成「旧值平线」。
        @Volatile private var lastScopeWaveAt = 0L

        // ★★★ 3.15.104（用户）：波形记录时长 3 分钟 → **10 分钟**（前端可捏合缩放到 15s~10min）。
        //   点数上限按 10 分钟 @200ms/轮 = 3000 点，留 20% 余量。
        //   落盘节流 2s → 10s：10 分钟满窗约 3300 点、序列化后 ~130KB，2 秒写一次
        //   = 每秒钟往 flash 写 60KB+（eMMC 磨损 + 耗电都很实在）；10s 一次丢的最多是
        //   「划掉后台瞬间的最后 10 秒波形」，对判读无影响。触发标注仍即时落盘（不节流）。
        val SCOPE_WINDOW_MS = 600_000L
        val SCOPE_MAX_POINTS = 3600
        val SCOPE_SAVE_MS = 10_000L
        val SCOPE_TRIGGER_MAX = 200

        // ★★★ 3.15.93：扫描启动预算器 —— 系统对同 App 的 startScan 有 ~5次/30s 静默配额
        //   （超限后不回调、不报 onScanFailed，纯零投递）。真机日志实证（2026-10-13 23:02~23:09，
        //   3.15.92）：划掉后台 → 服务重建 + diagMode 恢复 + 亮屏广播 + 自愈重建
        //   在 30s 内连环 startScan ≥5 次 → 配额惩罚 → 「源=无」死循环；自愈每 15~20s
        //   重建一次反而反复续杯，永不恢复。预算器：30s 滑窗内最多放行 4 次真实启动，
        //   超了暂缓（主循环每轮都会重试，窗口滑出即自动恢复）。
        private val scanStartTimes = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        @Volatile private var lastBudgetLogAt = 0L

        /** 滑窗宽度与系统配额（5 次/30s）之间留 1 次余量。 */
        private const val SCAN_BUDGET_WINDOW_MS = 30_000L
        private const val SCAN_BUDGET_TOTAL = 4

        /**
         * ★★★ 3.16.x（用户定案「配额优先给托管」）：**普通路径上限 = 3，最后 1 次专留托管**。
         *
         *   旧行为：所有路径共用 `< 4` 且托管排在进程内之后 ⇒ 进程内先烧、托管捡剩；
         *   预算打满时**托管反而注册不上**，而托管是唯一「熄屏 / 进程死亡仍存活」的通道。
         *   现在：普通路径（进程内持续扫 / 各类重建）最多用 3 次，托管任何时候都能拿到第 4 次。
         *
         * ★★★ 3.16.64（托管已摘除，把保留格还回来）：托管扫描在 3.16.63 已完全不注册，
         *   原先"专留给托管的第 4 格"**没有任何调用方**，等于把系统给的 5 次/30s
         *   自我压到 3 次 —— 白白少了一次重建机会（划掉后台 / 服务重建 / stall 自愈都会用到）。
         *   现在普通路径直接用满 [SCAN_BUDGET_TOTAL]=4，与系统 5 次/30s 之间仍留 1 次余量。
         */
        private const val SCAN_BUDGET_ORDINARY = 4

        private fun scanStartBudgetOk(reserveForOffload: Boolean = false): Boolean {
            val now = System.currentTimeMillis()
            while (true) {
                val h = scanStartTimes.peek() ?: break
                if (now - h < SCAN_BUDGET_WINDOW_MS) break
                scanStartTimes.poll()
            }
            val cap = if (reserveForOffload) SCAN_BUDGET_TOTAL else SCAN_BUDGET_ORDINARY
            return scanStartTimes.size < cap
        }
        /**
         * 记一次真实启动。
         * ★ 3.16.64：返回**当前 30s 窗口内已用次数** —— 让每次注册的日志都带上配额水位
         *   （原来只有"被拦下"那一刻才打日志，诊断包里根本看不出这 30s 到底用了几次）。
         */
        private fun noteScanStart(): Int {
            val now = System.currentTimeMillis()
            scanStartTimes.add(now)
            while (true) {
                val h = scanStartTimes.peek() ?: break
                if (now - h < SCAN_BUDGET_WINDOW_MS) break
                scanStartTimes.poll()
            }
            return scanStartTimes.size
        }

        private fun scopeFile(): java.io.File {
            val ctx = appCtx ?: return java.io.File("/dev/null")
            return java.io.File(ctx.filesDir, "scope_history.json")
        }

        /** 采样循环每轮调用：追加一个原生侧采样点（节流落盘）。 */
        fun scopeAddPoint(t: Long, raw: Int, filt: Int, bcn: Int = 0) {
            scopeBuf.add(ScopePoint(t, raw, filt, bcn))
            while (scopeBuf.size > SCOPE_MAX_POINTS) scopeBuf.poll()
            val cutoff = System.currentTimeMillis() - SCOPE_WINDOW_MS
            while (true) {
                val h = scopeBuf.peek() ?: break
                if (h.t >= cutoff) break
                scopeBuf.poll()
            }
            if (t - scopeLastSaveAt >= SCOPE_SAVE_MS) { scopeLastSaveAt = t; scopeSave() }
        }

        /** 判定达成时刻调用：记录触发标注（解锁/锁车），并立即落盘。 */
        fun scopeAddTrigger(t: Long, action: String) {
            scopeTriggers.add(ScopeTrigger(t, action))
            while (scopeTriggers.size > SCOPE_TRIGGER_MAX) scopeTriggers.poll()
            scopeSave()
        }

        private fun scopeSave() {
            /* ★★★ 3.21.77（用户 2026-11-09）：**落盘改到后台单线程。**
             *
             * 这段原本是在主线程跑的 —— `scopeAddPoint` 由 [evaluateProximity] 调用，
             * 而 `evaluateProximity` 统一经 `handler.post` 投递到主线程。
             * 代价：满窗 3600 点 ⇒ 构造 3600 个 JSONObject + 序列化成 ~130KB 字符串 +
             * `File.writeText`（open/write/close 三次 syscall），**每 10 秒在主线程完整做一遍**。
             * 采样与判定就挂在这条消息队列后面 ⇒ 表现为「划界面周期性顿一下」，
             * 后台整晚则是实打实的 flash 写入与 CPU 唤醒。
             *
             * 现在主线程只做一次 CAS + 派发；真正的构造与写盘在 `qinl-scope-save` 线程。
             * 并发安全：scopeBuf / scopeTriggers 都是 ConcurrentLinkedQueue，弱一致性遍历够用
             * （波形是"最近 10 分钟"，短暂漏掉最新一两个点无影响）。
             * 上一轮还没写完就直接跳过本次（数据在内存里，不会丢，只是文件稍旧）。
             */
            if (!scopeSaving.compareAndSet(false, true)) return
            val f = scopeFile()
            try {
                scopeSaveExec.execute {
                    try {
                        val buf = JSONArray()
                        for (p in scopeBuf) {
                            buf.put(JSONObject().apply { put("t", p.t); put("raw", p.raw); put("filt", p.filt); put("bcn", p.bcn) })
                        }
                        val trig = JSONArray()
                        for (q in scopeTriggers) {
                            trig.put(JSONObject().apply { put("t", q.t); put("action", q.action) })
                        }
                        // ★ 3.16.12：媒体曲线已删除 ⇒ 不再落盘 `media` 段。
                        f.writeText(
                            JSONObject().apply {
                                put("buf", buf); put("triggers", trig)
                            }.toString()
                        )
                    } catch (_: Throwable) {
                    } finally {
                        scopeSaving.set(false)
                    }
                }
            } catch (_: Throwable) {
                scopeSaving.set(false)
            }
        }

        private fun scopeLoad() {
            try {
                val f = scopeFile()
                if (!f.exists()) return
                val root = JSONObject(f.readText())
                val cutoff = System.currentTimeMillis() - SCOPE_WINDOW_MS
                val arr = root.optJSONArray("buf")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val t = o.optLong("t", 0L)
                        if (t < cutoff) continue
                        scopeBuf.add(ScopePoint(t, o.optInt("raw"), o.optInt("filt"), o.optInt("bcn", 0)))
                        if (t > lastScopeWaveAt) lastScopeWaveAt = t   // ★ 3.16.0：同步恢复断点基准
                    }
                }
                val trig = root.optJSONArray("triggers")
                if (trig != null) {
                    for (i in 0 until trig.length()) {
                        val o = trig.optJSONObject(i) ?: continue
                        scopeTriggers.add(ScopeTrigger(o.optLong("t", 0L), o.optString("action")))
                    }
                }
                // ★ 3.16.12：媒体曲线读回段已删除（不再有 `media` 数组）。
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:1863", swE) }
        }

        /** WebBridge 拉取：把原生缓冲 + 触发标注整体给前端（重开 App 恢复波形用）。 */
        fun scopeHistoryJson(): String = try {
            val buf = JSONArray()
            for (p in scopeBuf) {
                buf.put(JSONObject().apply { put("t", p.t); put("raw", p.raw); put("filt", p.filt); put("bcn", p.bcn) })
            }
            val trig = JSONArray()
            for (q in scopeTriggers) {
                trig.put(JSONObject().apply { put("t", q.t); put("action", q.action) })
            }
            // ★ 3.16.12：媒体曲线已删除 ⇒ 不再导出 `media` 字段。
            JSONObject().apply { put("buf", buf); put("triggers", trig) }
                .toString()
        } catch (_: Throwable) { "{\"buf\":[],\"triggers\":[]}" }

        /**
         * ★★★ 3.20.17（用户「为什么不能跟息屏情况一样直接读取历史记录？」）：
         *   增量拉取：只返回 t > sinceMs 的点。前台实时段同源化用 —— 前端不再自己
         *   从 bleState 补点（那里读失败会被写成 -100 哨兵），改成每 500ms 从这里
         *   拉新点。scopeAddPoint 只在真收到新帧（读成功）时记点，-100 永远进不了
         *   波形；断开段由采样循环 ≥5s 插的 (0,0) 断点哨兵表达，前端遇 0 自动断线。
         *   triggers 数量少（有上限），直接全量返回。
         */
        fun scopeHistorySinceJson(sinceMs: Long): String = try {
            val buf = JSONArray()
            for (p in scopeBuf) {
                if (p.t <= sinceMs) continue
                buf.put(JSONObject().apply { put("t", p.t); put("raw", p.raw); put("filt", p.filt); put("bcn", p.bcn) })
            }
            val trig = JSONArray()
            for (q in scopeTriggers) {
                trig.put(JSONObject().apply { put("t", q.t); put("action", q.action) })
            }
            JSONObject().apply { put("buf", buf); put("triggers", trig) }
                .toString()
        } catch (_: Throwable) { "{\"buf\":[],\"triggers\":[]}" }

        /** WebBridge 拉取：触发标注（bleState 里带上，供前端实时画竖线）。 */
        fun scopeTriggersJson(): String = try {
            val trig = JSONArray()
            for (q in scopeTriggers) {
                trig.put(JSONObject().apply { put("t", q.t); put("action", q.action) })
            }
            trig.toString()
        } catch (_: Throwable) { "[]" }

        /**
         * ★★★ 3.23.75：**直接给 JSONArray，不再走字符串中转。**
         *
         * 旧路径 `put("triggers", JSONArray(scopeTriggersJson()))` 是三轮 JSON 往返：
         *   ① 构造 200 个 JSONObject → toString 成字符串
         *   ② JSONArray(String) 把这个字符串**重新 parse 回来**
         *   ③ 外层 JSONObject.toString() 再把它序列化一遍
         * 而这条路径挂在 `bleState()` 上 —— `MainActivity.onResume` 每次回前台跑一遍、
         * 示波器页每 200ms 跑一遍。三轮里有两轮纯属白做。
         *
         * ⚠ 返回的是**值拷贝**（新建的 JSONArray），调用方随便怎么改都不影响内部队列。
         */
        fun scopeTriggersArray(): JSONArray = try {
            val trig = JSONArray()
            for (q in scopeTriggers) {
                trig.put(JSONObject().apply { put("t", q.t); put("action", q.action) })
            }
            trig
        } catch (_: Throwable) { JSONArray() }

        /** 当前触发标注条数（埋点用：判断 bleState 慢是不是数据量造成的）。 */
        fun scopeTriggerCount(): Int = try { scopeTriggers.size } catch (_: Throwable) { 0 }

        /** 诊断开关的落点 —— onCreate 注册实例方法，供静态入口（WebBridge）调用。 */
        @Volatile
        private var diagSink: ((Boolean) -> Unit)? = null

        /**
         * ★ 3.15.80：最后一次收到**任意** BLE 广播距今毫秒（-1 = 从未收到）。
         *   诊断用 —— 区分「扫描根本没在收信」和「车机不在广播」。
         */
        fun lastBroadcastAgoMs(): Long {
            val t = sLastAnyCbAt
            return if (t <= 0L) -1L else System.currentTimeMillis() - t
        }

        @Volatile private var sLastAnyCbAt = 0L



        /**
         * 写下目标 MAC（绑定）。调用方：
         *  · ★ 3.14.169 起**主路径 = 云端直绑**（登录直连备料时用云端返回的
         *    `bluetoothMacAddress` 写，见 `BydLoginKeyFetch.prepareLegacyLogin`）；
         *  · 兜底 = [autoLearn] 扫到车机 + 握手验证通过**自动绑定**（本函数）。
         * 用户不再手动选择（3.14.164 的手动点选入口已随 2026-10-12 用户要求删除）。
         * 写完后 `scanFilterEpoch++` 触发扫描重挂（filter 与判定分支都要按新 MAC 走）。
         */
        fun bindCar(mac: String, name: String) {
            // ★ 3.14.169：统一走 normMac 规范化（脏值写进去 = 永远连不上，比不绑还糟）。
            val m = CredentialManager.normMac(mac)
            if (m.isBlank()) {
                // companion object 里没有实例方法 log，走全局日志。
                AppLog.add("⚠ 忽略非法车机地址（$mac）—— 未绑定")
                return
            }
            CredentialManager.put(CredentialManager.BLE_TARGET_MAC, m)
            CredentialManager.put(CredentialManager.BLE_WATCH_MAC, m)
            val nm = name.trim().ifBlank { "BYD 车机" }
            CredentialManager.put(CredentialManager.BLE_TARGET_NAME, nm)
            scanFilterEpoch++
            // ★ 169：这条诊断日志一直是老钥匙日志分析（analyze_logs.py）里"用户到底绑了哪台车"
            //   的依据，重写本函数时必须保留（原来漏了 = 分析侧看不到绑定动作）。
            AppLog.add("已绑定车机：$nm（$m）")
        }

        // ★★★ 2026-10-12（用户要求）：原 unbindCar()（界面「解绑」）已删除 —— 前端已无入口
        //   （bleUnbind 桥一并移除）。车机绑定由蓝牙钥匙全自动管理，不提供手动解绑。

        /**
         * ★★★ 3.15.67：车机**换了广播地址** → 把绑定地址跟到当前活地址。
         *
         *   触发条件（见 onScanResult）：广播里的「真身」等于我们的车 ⇒ 是同一台车，
         *   但它当前的广播地址 ≠ 绑定地址（车机用随机地址，换个会话就变）。
         *   以前这种情况**永远匹配不上**（只按地址比）⇒ 表现为「找不到车 / 走近解锁失效」。
         *
         *   真身单独存 [CredentialManager.BLE_CAR_IDENTITY]，所以它下次再换地址也认得出来。
         *   节流 8 秒：地址变更不该刷屏，也不该反复重挂扫描。
         */
        @Volatile
        private var lastAutoRebindAt = 0L
        fun rebindToLiveAddress(liveMac: String, identity: String) {
            val now = System.currentTimeMillis()
            if (now - lastAutoRebindAt < 8_000L) return
            lastAutoRebindAt = now
            val id = CredentialManager.normMac(identity)
            if (id.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_CAR_IDENTITY, id)
            CredentialManager.put(CredentialManager.BLE_TARGET_MAC, liveMac)
            // ★ 3.16.x（用户定案）：真身过滤已停用（带厂商数据、不可 offload、熄屏零投递）——
            //   进程内扫描一律走可 offload 的服务 UUID 过滤，这里不再切换过滤方式。
            scanFilterEpoch++
            AppLog.add("车机蓝牙地址已更新：$liveMac（真身 ${id.ifEmpty { "未知" }} 未变 —— 车机换的是广播地址）")
        }


        // ★★ 3.14.29：蓝牙直控（GATT 连接）**执行期间挂起靠近判定**。
        //   执行 `executeSignedCommand` 要建 GATT 连接，会抢占/抑制 BLE 扫描回调，
        //   期间 lastSeenAt 不再刷新 —— 若不挂起，就会被「长时间无信号」兜底误判成走远。
        //   （用户 2026-09-27 截图：解锁 -52 dBm 与锁车 -52 dBm 同一分钟 ——
        //     就是解锁占用扫描 → 12 秒后 lostLong → 立刻又锁车。）
        //   自动动作与 WebBridge 的手动控车都要**成对**包住 begin/end。
        @Volatile
        var actionBusy: Boolean = false

        /**
         * 蓝牙直控开始：挂起判定（不再累计弱信号计时）。
         *
         * ★★★ 3.24.72（diag-20261121-085048 / PLATE_0011）：[readyWaitMs] 可传 0 跳过这一层等待。
         *
         * ## 现场（08:46:23 → 08:46:33）
         *   判定成立 08:46:23 → 台账当场记「成功 13ms」→ 协程才进来调本方法：
         *     08:46:23  进 while，`!isLive()`（车机在 AUTHING）→ 空等
         *     08:46:27  等满 [ACTION_READY_WAIT_MS] 4 秒退出 → 这才去 `executeSignedCommand`
         *     08:46:33  下游那 6 秒也等满 → 放弃 → 转云端
         *   判定到放弃一共 10 秒，其中前 4 秒**纯空等**，这 4 秒里连一次认证重试都没跑。
         *
         * ## 为什么自动解锁可以传 0
         *   非 LIVE 时下游走 [BydBleSignClient.executeSignedCommand]，它自己就带
         *   [BydBleSignClient.DIRECT_READY_WAIT_MS] 的等待，且 `nudgeReconnect` 会跳过
         *   CONNECTING/AUTHING **不打断握手** ⇒ 两段等待是**重复的同一件事**。
         *   传 0 之后窗口口径从 4+6=10s 收敛成 6s：等不到就转云端，比原来早 4 秒。
         *   ⚠ 只有自动解锁传 0 —— 锁车链（[com.qinl.car.pub.bluetooth.BleLinkage]）
         *     是先写完帧再判结果，没有下游等待兜着，**必须保留这 4 秒**；
         *     手动链（WebBridge）也保持默认值，行为一个字不改。
         */
        suspend fun beginAction(readyWaitMs: Long = ACTION_READY_WAIT_MS) {
            actionBusy = true
            // ★★★ 3.16.30（方案 A）：直控前先停常连探针。
            //   车机对**未认证的 BLE 连接**有 24s 清理墙（日志实证 `status=8｜保持 24s`）。
            //   探针是「只连不认证」的常驻连接，平时每 24s 被踢一次再自己重连；直控建连
            //   若正好落在这个窗口里，就会被车机的清理动作一起断送。
            //   （PLATE_0001 熄火失败即此因：锁车单独重试成功、35s 后手动熄火成功。）
            //   直控期间靠近判定已被 actionBusy 挂起、也不读探针 RSSI ⇒ 停它零副作用。
            // ★★★ 3.16.53（用户 2026-10-18 拍板）：**停 ≠ 断** —— 旧 stop() 只是本地销毁
            //   客户端，ACL 断链在蓝牙栈里异步进行 ⇒ 主控 connectGatt 撞上没释放干净的
            //   旧连接，车机沉默、主控干等 45s「蓝牙通信超时」（PLATE_0006 实锤）。
            //   现在主动 disconnect 并**等到断开回调**（≤2s 兜底）才放行主控；
            //   探针未运行（广播模式）时立即返回，零开销。自动/手动路径同一入口，都受益。
            // ★★★ 3.16.78（用户 2026-10-21）：「**为什么要断掉重新连？**」—— 不断了。
            //   原实现：`isRunning() && !isLive()` ⇒ `stop() + delay(300)`。
            //   注意 `!isLive()` 覆盖了「**正在连接 / 正在认证中**」这个状态 ⇒
            //   控车一开始就把认证到一半的会话掐掉，然后从零再握手一遍
            //   （MTU → 服务发现 → AppRnd/VehicleRnd → 认证 → 控车帧）。
            //
            //   历史背景（为什么要改）：3.16.53 那套「撞上没释放干净的旧 ACL → 车机沉默 → 干等 45s」
            //   是**双连接并存**时代的病 —— 当时还有一个只连不认证的 GattProbe 常驻，
            //   两条连接互相踢。现在全仓库只剩 BleDirectSession 一条（GattProbe 已无启动点），
            //   那个前提早就不存在 ⇒ 这条用来防旧病的 stop() 本身成了新问题。
            //
            //   现在：等它就绪（≤ ACTION_READY_WAIT_MS），等不到就交给 `executeSignedCommand`
            //   继续等（它同样只会等这一条连接），**绝不主动掐断一条正在认证的连接**。
            //
            // ★★★ 3.20.42（用户 2026-10-28「车机只能有一条连接呀」）：
            //   原来这里还有一步 `BydBleSignClient.waitForIdle(2s)` —— 等"上一条控车会话"
            //   的 GATT 收尾。控车已全部收敛到主长连接、不再有一次性会话，
            //   `gattBusy`/`waitForIdle` 一并删除，这一步随之作废（否则只是空等）。
            try {
                if (readyWaitMs > 0L &&
                    BleDirectSession.isRunning() && !BleDirectSession.isLive()
                ) {
                    val until = System.currentTimeMillis() + readyWaitMs
                    while (System.currentTimeMillis() < until && !BleDirectSession.isLive()) delay(120L)
                }
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:2075", swE) }
        }

        /** 蓝牙直控结束：把新鲜度基准重置为「现在」，并恢复判定。
         *  占用期的「没扫到」不是信号变弱的证据，不能算进走远判定。 */
        fun endAction() {
            markSeen()
            actionBusy = false
            // ★ 3.16.30：直控结束后再把直连会话拉起来。
            //   顺序要求：先复位 actionBusy 再启动，否则首帧回调会被当成「动作中」丢掉。
            //
            // ★★★ 3.16.70 残留清理（用户「详细检查，确保没有残留」）：
            //   **这里原来起的是已废弃的 GattProbe** —— 而 3.16.69 起常连模式已由
            //   BleDirectSession 接管，3.16.72 起模式判断本身也删了（恒纯直连）：
            //   现在只确保**直连会话**活着（幂等）。
            try {
                appCtx?.let { BleDirectSession.ensureStarted(it) }
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:2092", swE) }
        }

        @Volatile
        // ★ 3.14.30/3.14.32：未判定时显示「安全区域」—— 不再用「未知」
        //   （用户：「老在状态栏或者锁屏或者 app 界面显示个未知，能不能改成安全区域」）。
        //   ⚠ 这行在 3.14.30 那轮被并发的 Edit 覆盖过一次，导致用户在 3.14.32 上
        //     看到「未知 · 等待车机 · 守护中」。改完必须 grep 复核。
        var proximityState: String = "安全区域"
            private set

        /**
         * ★★★ 3.16.55：最近一次「状态归位到 NEAR」的时刻（0 = 无）。
         * PLATE_0001 21:40 实锤：人走近时信号 -80→-49 一路涨，但形状窗被绕路比连拒 20s，
         * 期间「连续两帧 ≥ -70」触发状态归位（仅归位、不动作）—— 这一下把状态翻成 NEAR，
         * 之后趋势形状终于合格，「平滑上穿 -70」**在数学上永远不会再发生**（判定值已在
         * 阈值上方）⇒ 永不解锁，用户罚站 25s 掏手机手动解。
         * 归位时刻起 2 分钟内：形状合格 + 帧级平滑 + 位置在地板之上 ⇒ 直接补判解锁
         * （绝对位置由归位判据「连续两帧 ≥ 进入阈值」背书，不是盲信形状）。
         */
        @Volatile
        var relocatedNearAt: Long = 0L

        /**
         * ★★★ 3.24.49：**只记「状态归位」这一刻**（不含服务重建时的状态恢复）。
         *
         * 用途见 `nearJustRelocated`：归位把 currentState 翻成 NEAR，会让「恢复直通」的
         * `currentState != NEAR` 条件失效（3 帧 vs 归位 2 帧，天生慢一帧）。
         * 这里单独留一个时间戳而不是复用 [relocatedNearAt]，是为了**不**把服务重建后
         * `restoreProximityState()` 恢复 NEAR 的那条路一起放宽（那条有自己的冷启动补判门）。
         */
        @Volatile
        var stateFixNearAt: Long = 0L

        /**
         * ★★★ 3.20.39（用户 2026-10-27「他靠近了不解锁」）：**这次归位的原状态是不是 FAR**。
         *
         * 为什么需要它：归位补判（见 `absRelocatedHit`）要防「人一直在车里 / 冷启动从存储
         * 恢复成 FAR」被凭空解锁。原来打算用 [seenBelowEnterAt] 当护栏（"归位前确实低于过阈值"），
         * 但实测不成立 —— 人走到车边往往信号还在 -82~-86 抖（diag-20261027-214845 21:42 段），
         * 归位后仍会刷新 seenBelowEnterAt，判据立刻失效，等于没护栏。
         *
         * 归位判据本身已经含「原状态 ≠ NEAR」，所以只要记下「原状态是不是 FAR」就够了：
         *   · FAR  → 说明刚刚被真正判过「人走远了」，现在回来了 ⇒ 允许直通解锁；
         *   · UNKNOWN / 其他 → 冷启动或服务重建，没见过"走远"这个事实 ⇒ 不直通（稳妥）。
         */
        @Volatile
        var relocatedFromFar: Boolean = false

        /**
         * ★★★ 3.22.22（用户 2026-11-12）：「App 不是采集停止导致的无采样 5 分钟后 突然出现
         *   采样点在解锁线上方 默认靠近解锁」。
         *
         * 现象：5 分钟没有任何帧（进程被冻、BLE 栈掉线、广播彻底丢），恢复瞬间第一个点就落在
         * 解锁线上方 ⇒ 触发「状态归位（原状态 FAR）」⇒ `relocatedFromFar=true` ⇒
         * [absRelocatedHit] 立刻判解锁。**但这一下没有任何"人走过来"的证据** ——
         * 可能人一直坐车里，也可能手机就在车边被冻着，还可能车在楼下、人已上楼。
         *
         * 归位直通本来是给「停采恢复」（3.21.54：WiFi 停采 47 分钟，人走到车边要能开门）用的，
         * 那条路径由 [resumedFromIdleAt] 背书。**非计划的空窗**不该享受它：
         *   · [suddenGapAt]        = 最近一次「非计划长空窗」的恢复时刻；
         *   · [relocatedFromSuddenGap] = 这次归位是不是就发生在那个空窗头上。
         * 命中 ⇒ 归位只改状态、不给解锁直通；之后真出现"下穿再上穿"才照常开门。
         */
        @Volatile
        var suddenGapAt: Long = 0L

        @Volatile
        var relocatedFromSuddenGap: Boolean = false

        /**
         * ★★★ 3.26.151：**归位后爬升补判的过程记账**（见 [RELOC_CLIMB_WIN_MS]）。
         *
         * 归位那一刻记下当时的净化值 [relocFixRssi] 与时刻 [relocFixAt]；
         * 之后每个新帧更新「累计帧数 [relocClimbN]」与「过程中的最低点 [relocClimbLow]」。
         * 只补一次：[relocFixUsed] 置位后本段归位证据永久作废（下次归位才重置）。
         */
        @Volatile
        var relocFixAt: Long = 0L

        @Volatile
        var relocFixRssi: Int = 0

        @Volatile
        var relocClimbN: Int = 0

        @Volatile
        var relocClimbLow: Int = 0

        @Volatile
        var relocFixUsed: Boolean = false

        /**
         * ★★★ 3.26.197（用户 2026-12-11「把信号出现在解锁键上方这个问题搞定」）：
         *   **首帧持续确认窗** —— 3.24.99 剔除四条「凭空补判」后留下的死角的窄通路。
         *
         *   死角：断帧超限（长时间空窗）恢复的**首帧**直接站在解锁线上方 ⇒
         *   [crossedNear] 永远成立不了（v1 不存在 / 空窗门整段拦），[RELOC_CLIMB_DB] 爬升补判
         *   又要求「起点在下方 + 净升 6dB」——人**站定在车边**时两条都凑不齐，只能罚站
         *   （3.16.41 现场：316s 空窗恢复，-84→-80→-76 一次不解，此后永远武装不上；
         *   QL-20261211-002 同族）。
         *
         *   与被剔除四条的本质区别：它们「某一帧在上方就开」（单帧凭空 = 用户要禁的）；
         *   本条要求**过程持续** —— 恢复后连续多帧、持续 ≥ [HOLD_CONFIRM_MIN_MS] 全程压在
         *   解锁线上方，任何一帧跌出「解锁线-[HOLD_CONFIRM_TOL_DB]」立即作废。
         *   单帧毛刺 / 下行途中 / 走远衰减都凑不齐 —— 是「位置 + 时间」双证据，不是凭空一帧。
         *
         *   只开在 [frameAfterGap]（断帧超限恢复首帧）：**冷启动首帧不进** ——
         *   3.24.64（红绿灯车内解锁）那一案的全部上下文都是冷的，不碰；
         *   充电停采恢复 / 媒体断开（熄火下车）恢复不进（既有闸口径原样遵守）；
         *   「已锁 + 未熄火（人在车里）」明确反证照 relocClimbHit 口径拦；
         *   空窗恢复观察期（GAP_RECOVER_MS）内只攒证据不发动作，观察期过了才放行。
         *   参数写死不给界面（时序类旋钮不给界面）。
         */
        @Volatile
        var holdFixAt: Long = 0L

        @Volatile
        var holdFixRssi: Int = 0

        @Volatile
        var holdN: Int = 0

        @Volatile
        var holdLow: Int = 0

        /**
         * ★★★ 3.26.203（QL-20261211-014「坐在车里，自动解锁了车辆」）：**断联前基线窗**。
         *
         * 机理（014 诊断包实锤）：人坐在车里，RSSI 一直 -51~-56（20:07~20:08 连续记录，
         * 全在解锁线 -70 上方）→ 链路抖断 3 分钟 → 恢复首帧 -67 在线上 → 3.26.197
         * 首帧确认窗 6s 补判解锁。人根本没走远，「重连」被当成了「走近」。
         *
         * 判据（用户定案）：**断联前最近一段的净化值最低点都压在解锁线上方 = 人从未离开
         * → 这次恢复只是链路恢复，不算走近 → 不开首帧确认窗**。
         *
         * 窗口在链路活着时滚动（近 [PRE_GAP_WIN_MS]，只留时刻/值），空窗期冻结不裁剪；
         * 恢复首帧判定完基线即清空重建（一次空窗一次证据）。门槛：
         *   · 帧数 ≥ [PRE_GAP_MIN_N] 且 窗口尾距断链时刻 ≤ [PRE_GAP_TAIL_MAX_MS]
         *     （断链前采样一直活着，基线才可信）；
         *   · 最低点 ≥ 解锁线（整段都在上方）；
         *   · 空窗 ≤ [PRE_GAP_MAX_GAP_MS]（太久人可能走了又回来，基线不作数）。
         */
        private const val PRE_GAP_WIN_MS = 12_000L
        private const val PRE_GAP_MIN_N = 8
        private const val PRE_GAP_TAIL_MAX_MS = 3_000L
        private const val PRE_GAP_MAX_GAP_MS = 180_000L

        private val preGapTimes = ArrayDeque<Long>()
        private val preGapVals = ArrayDeque<Int>()

        /**
         * ★★★ 3.23.2（用户 2026-11-13 diag-20261113-114526「早上罚站」）：
         *   **冷启动归位**——服务重建后「第一眼就是强信号」这一种情形的窄通路。
         *
         * 现场（本包）：11:18~11:44 全程无帧（源=无，0.0Hz），直连盲连 130→212 次全失败；
         *   11:44:59 终于连上，11:45:00 首帧 RSSI=-34，触发
         *   `状态归位：连续两帧 ≥ -65（-34/-34）但原状态=UNKNOWN，仅归位、不动作`；
         *   此后每帧 -34~-30，一直 NEAR，**一次解锁都没发**，人站在车边干等。
         *
         * 为什么三路全灭：
         *   · [absRelocatedHit]  要 `relocatedFromFar || seenBelowEnterAt 30s 内`——
         *     3.21.59 定案「FAR 不恢复，降级 UNKNOWN」⇒ 服务重建后原状态必是 UNKNOWN；
         *     而 26 分钟无帧 ⇒ seenBelowEnterAt 远在 30 秒之外。两条都不满足。
         *   · （当时还有第三条 trendRelocatedHit，已随趋势解锁删除）
         *   · `crossedNear` 上穿事件 —— 首帧就已经在阈值上方，没有"从下往上穿"这个过程。
         *
         * 修法（**只加一条窄通路，不改任何既有判据**）：
         *   「长期失联后的第一眼」（本服务有效帧 ≤ 3，或帧间隔 ≥ 60s）归位到 NEAR，
         *   且那一刻判定值比进入阈值高 [COLD_RELOCATE_STRONG_DB] 以上 ⇒ 记下 [relocatedColdStrong]；
         *   3 秒后若仍高于阈值 [COLD_RELOCATE_HOLD_DB] 以上，补判一次解锁。
         *
         * ⚠ 为什么必须认「帧间隔 ≥ 60s」这一种：日志里状态是 UNKNOWN 而服务并没重启
         *   ——5428 行的失联兜底（失联 ≥ 60s 且 `lastPurified == null`）会把 FAR 也清成 UNKNOWN，
         *   于是"昨晚确实走远"这个证据被抹掉，早上回来时既不是 FAR、也没有近期低帧。
         *
         * 为什么"服务刚起来前 3 帧就强"能当证据：车机 BLE 在远处根本连不上（本包 26 分钟
         *   盲连全失败就是实证），能在这个时刻拿到 -34dBm，只可能是人已经贴着车。
         *   唯一残留场景是「服务重启时人正好坐在车里」——那时解锁一次也无实际危害。
         * ⚠ 这条不参与 [relocatedFromSuddenGap] 的判定：长空窗护栏照常生效，
         *   它只在"重启 + 首帧即强"这个组合下开一个口子。
         */
        @Volatile
        var relocatedColdStrong: Boolean = false

        /** 本服务实例内收到的有效帧数（只增；「首帧即强」判定用）。 */
        private var advFrameCount: Int = 0

        /** 计划内的恢复时刻（退出休眠 / 用户手动启动采集）—— 这类空窗允许归位直通。 */
        @Volatile
        var resumedFromIdleAt: Long = 0L
        /* ★★★ 3.23.6（用户 2026-11-13「车内长时间充电，停止采集；拔掉充电器的瞬间会解锁」）：
           **充电停采的恢复时刻要单独记**，不能和 WiFi / 定时停采共用一份"计划内恢复"信任。

           为什么：3.21.54 给"停采恢复后首帧"开了归位直通（`absRelocatedHit`）——
           那是为「人走出 WiFi 覆盖、走到车边」这一场景写的，恢复即解锁是对的。
           但充电停采时**人就在车里/车边**，拔线那一刻恢复采集，首帧必然是强信号，
           于是被当成"人走过来了" → 当场解锁。这不是走近，这是拔了个插头。

           ⇒ 充电停采恢复后，归位直通（absRelocatedHit / coldRelocatedHit）一律不给，
             只做状态归位；真要解锁，等下一次真实的上穿事件。 */
        var chargeResumeAt: Long = 0L

        /**
         * ★★★ 3.16.67（用户 2026-10-20）：**最后一次「判定值低于进入阈值」的时刻**。
         *
         * 用途：阈值通道的归位补判护栏。
         *   现场（PLATE_0007 / PLATE_0008，3.16.66 双车同症）：
         *     锁车联动（熄火+关窗+锁车，三步各自重连握手）期间探针让路 ⇒ **10~20s 零帧**；
         *     用户正好这时走回，信号从 -100 陡升到 -70；
         *     恢复首帧 `frameAfterGap=true`、之后 `GAP_RECOVER_MS=3s` 整段不判
         *     ⇒ `crossedNear` 永远不会成立（v1 已在阈值上方）；
         *     随后归位逻辑把状态翻成 NEAR（不动作）⇒ **绝对阈值通道彻底断流，永不解锁**。
         *   波形上就是用户说的「明明上穿解锁线了，为什么不不解锁」——绿线一根都不出现。
         *
         * 护栏意义：只允许「刚刚真的在阈值下方待过」的归位补判，
         *   否则 App 冷启动、人正坐在车里（状态从存储恢复成 FAR、判定值一直 -60）会被误解锁。
         */
        @Volatile
        var seenBelowEnterAt: Long = 0L

        private val logListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

        fun addLogListener(listener: (String) -> Unit) {
            if (!logListeners.contains(listener)) logListeners.add(listener)
        }

        fun removeLogListener(listener: (String) -> Unit) { logListeners.remove(listener) }

        // ★ 3.14.14 状态监听（UI 即时刷新）：RSSI/靠近远离每次变化都推给界面，
        //   不再等界面轮询 —— 用户报「UI 刷新太缓慢、信号值更新慢」的根因就是纯轮询。
        private val stateListeners = java.util.concurrent.CopyOnWriteArrayList<(Int, String, Boolean) -> Unit>()

        fun addStateListener(listener: (Int, String, Boolean) -> Unit) {
            if (!stateListeners.contains(listener)) stateListeners.add(listener)
        }

        fun removeStateListener(listener: (Int, String, Boolean) -> Unit) { stateListeners.remove(listener) }

        fun start(ctx: Context) {
            // ★★★ 3.21.22：**只有用户总开关会拒绝启动**。
            //   自动停采（WiFi / 定时 / 充电）不再拒启 —— 它现在是"服务活着、采集休眠"，
            //   服务本身必须起得来（否则又回到「停采 = 服务消失 = 恢复要走整条冷启动」的老路）。
            //   拉起后 onStartCommand 读到的 bgPaused=true 会自动把服务切进休眠态。
            //
            //   ⚠ 开启时必须走 [CarActionRunner] 的 bg_toggle 分支：它先
            //     setBgPaused(false) 再 ContextCompat.startForegroundService（不经过本方法），
            //     所以不会被这条拦下来。
            //   ⚠ 页面手动控车不依赖本服务（走 BleDirectSession 长连接的 ensureStarted），
            //     所以关采集只牺牲"后台自动"，不影响人在车前手动操作。
            if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx)) {
                // 拒绝之前先重判一次（3.21.21 保留）：停采条件可能已经解除，只是没有事件通知我们。
                try { com.qinl.car.pub.AutoPause.sync(ctx, "启动前校准") } catch (swE: Throwable) { AppLog.swallow("ble.scan:2285", swE) }
            }
            if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx)) {
                AppLog.add("拉起蓝牙服务被拒：后台采集总开关是关的（bg_pause=on）")
                return
            }
            userStopped = false
            try {
                val i = Intent(ctx, BleScanService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (t: Throwable) {
                // ★★★ 3.14.149：以前这里是**静默**吞异常 —— Android 12+ 在后台调用
                //   startForegroundService 会被拒（ForegroundServiceStartNotAllowedException），
                //   于是用户只看到「划掉后台没反应」，日志里连个线索都没有。
                //   现在落一条，下次上传的日志能直接看出是哪一级被 ROM 挡住了。
                AppLog.add("拉起蓝牙服务失败（" + t.javaClass.simpleName + "）：" + (t.message ?: ""))
            }
        }

        fun stop(ctx: Context) {
            /* ★★★ 3.21.51（用户 2026-11-07）：「**用户手动停止 = 所有前台后台全停**，启动必须手动」。
             *
             * 这个方法是「手动停」的唯一出口（桌卡 bg_toggle / 示波器停止采集 / 旧 keeperStop
             * 都汇到这里）。所以「总开关」必须在这里落盘 —— 不能只靠调用方记得写。
             *
             * 落盘的意义：bg_pause 在 SharedPreferences 里，进程被杀、手机重启、ROM 拉活，
             * 服务都读得到它 —— [onStartCommand] 第一道闸（`userPauseOn`）会把任何一条
             * 拉起路径（心跳/阶梯/托管扫描/开机/BootReceiver/看门狗）立刻踢回去。
             * 只在内存里置 userStopped 的话，进程一换就忘，"关了又自己起来"。
             */
            // ★ 3.14.30：用户主动关 → 打标记，onDestroy 里不再自动复活
            userStopped = true
            try { com.qinl.car.pub.wui.BleRuntime.setBgPaused(ctx, true) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2318", swE) }
            try { ctx.stopService(Intent(ctx, BleScanService::class.java)) } catch (_: Throwable) {
            }
            // ★★★ 3.14.149：用户主动关时**必须撤掉已排的闹钟** —— 否则到点它会把服务
            //   违背用户意愿地又拉回来（这是"关了还自己起来"的成因）。
            try { ServiceWatchdogReceiver.cancel(ctx) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2323", swE) }
            try { ServiceWatchdogReceiver.cancelLadder(ctx) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2324", swE) }
        }

        @Volatile
        private var candMac: String = ""

        @Volatile
        private var candName: String = ""

        @Volatile
        private var candRssi: Int = -1000

        private fun resetCandidate() {
            candMac = ""
            candName = ""
            candRssi = -1000
        }

        private fun noteCandidate(mac: String, name: String, rssi: Int) {
            if (rssi > candRssi) {
                candRssi = rssi
                candMac = mac
                candName = name
            }
        }

        /**
         * ★★★ 3.21.61（用户 2026-11-07「把这个定位权限完全取消」）：
         *   **Android 12(API 31) 及以上，任何阶段都不再需要定位** ——
         *   已绑定走直连（readRemoteRssi，不碰扫描）；未绑定的认车扫描靠
         *   `BLUETOOTH_SCAN + neverForLocation`（Manifest 已恢复），系统不再按定位管辖。
         *
         *   历史包袱（已清）：3.16.71 时因为 2026-09-22 去掉了 neverForLocation，
         *   未绑定的认车扫描被系统按「定位能力」管，所以那时"认车阶段仍要定位"。
         *   3.21.61 恢复 neverForLocation 后这个前提不存在了。
         *
         *   SDK < 31：没有 BLUETOOTH_* 运行时权限，扫描本身就必须定位 ⇒ 只有这一档保留。
         */
        private fun requiredPerms(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                /* ★★★ 3.21.61（用户「把这个定位权限完全取消」）：
                   Android 12+ 恢复 neverForLocation ⇒ 扫描（含未绑定时的全量认车扫描）
                   **不再需要定位**。这里原先「未绑定就把 ACCESS_FINE_LOCATION 算进去」
                   的分支整段删除 —— 它是 12+ 上反复索要定位的最后一个代码来源。 */
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                // SDK < 31：平台硬限制，BLE 扫描只认定位，没有替代路径
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }

        /**
         * ★★★ 3.16.91（用户 2026-10-23「修」）：**把「服务能不能起来」和「能不能扫描」拆开**。
         *
         * 老写法只有一个 `requiredPerms()`，未绑定车机时把 `ACCESS_FINE_LOCATION` 也算进去，
         * 而它同时被当成**服务启动门槛**（QinlApp / MainActivity 启动④ / 服务内自检 /
         * onDestroy 自愈全用它）⇒ 用户只要拒绝「位置信息」（这个权限名跟控车八竿子打不着，
         * 拒绝率极高），蓝牙守护就**一次都起不来**：定位拒绝两次后系统不再弹框，
         * 代码里又没有第二条补拉路径 ⇒ 永久死锁，除了去系统设置手动开没有出路。
         *
         * 现在拆成两层：
         *   · [hasPermissions]（**硬权限**）= 只决定"服务能不能跑"：SCAN + CONNECT；
         *     已绑定车机走纯直连，本来就不需要定位；未绑定也要让它跑起来 ——
         *     服务里还有直连、通知栏、保活、日志、点按控车，认不到车只是少一条路，
         *     由通知栏/界面提示"请打开系统定位"，而不是把整个功能挡在门外。
         *   · [canScan]（**扫描权限**）= 未绑定时额外要求定位，只用于"能不能开扫"。
         */
        private fun hardPerms(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                // SDK < 31 没有 BLUETOOTH_* 运行时权限，扫描靠定位授权 ⇒ 定位就是硬权限
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }

        fun hasPermissions(ctx: Context): Boolean =
            hardPerms().all {
                ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED
            }

        /** 能不能真的开扫（未绑定车机时额外要定位，见 [requiredPerms]） */
        fun canScan(ctx: Context): Boolean =
            requiredPerms().all {
                ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED
            }

        /**
         * ★ 3.14.43：后台定位探针。
         *
         * ★★★ 3.21.64（用户「Wifi 的定位权限恢复到 50 版本」）：**恢复真实检查，12+ 也查。**
         *   3.21.61 曾让它 12+ 恒 true（理由是"扫描已与定位脱钩"），但那条理由只对 BLE 成立，
         *   对 WiFi 名不成立 —— 没有「始终允许」时，划掉后台 `getSSID()` 就是 `<unknown ssid>`，
         *   WiFi 停扫必然失效。恒 true 会把这个问题藏起来，让人以为是别的原因。
         *   现在如实反映：有就是有，没有就是没有。
         */
        fun hasBackgroundLocation(ctx: Context): Boolean =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) true
            else ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        /**
         * ★★★ 3.15.81（用户 2026-10-11「在车里一直扫不到」）：**系统「位置信息」总开关**。
         *
         * 官方《蓝牙权限》文档把「配套设备关联」场景写成"不需要位置权限"，但**实测/社区结论相反**：
         * 只要 App 声明了 `BLUETOOTH_SCAN` 而**没有** `neverForLocation`（本工程 2026-09-22 为修
         * 小米 HyperOS 权限弹窗 bug 正是这么改的 —— 去掉 neverForLocation、保留 ALL_FINE），
         * 系统就把 BLE 扫描当「定位能力」管：**系统定位总开关一关，`startScan` 静默零回调**
         * （不报错、不抛异常），表现和「车不在附近」一模一样。
         *
         * 证据链（2026-10-11 查证）：
         *   · 小米官方 FAQ：「若手动关闭了应用定位权限，可能导致无法自动发现设备」；
         *   · StackOverflow 原帖结论原文：「即使使用 CompanionDeviceManager，也必须在设备上
         *     启用位置访问。App 不再需要位置权限，但**必须启用它**。」
         *   · 真机日志：未认车时走的是**无过滤全量扫描**（`inAppFilters()` 空 MAC 返回 null），
         *     却「开扫 20s 未收到任何蓝牙广播」—— 周围不可能一台 BLE 设备都没有 ⇒ 系统级零投递。
         *
         * 用途：通知栏/状态行/诊断面板据此直接告诉用户"去开定位"，而不是干等。
         */
        fun systemLocationOn(ctx: Context): Boolean = try {
            /* ★★★ 3.21.61：12+ 恢复 neverForLocation 后，系统定位总开关**不再影响 BLE 扫描**
               ⇒ 这里直接返回 true，通知栏不会再出现「请打开系统定位」（12+ 上开着也没用、
               关了也不影响，提示它只会误导用户）。11 及以下保持原判据。 */
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) true
            else {
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
                lm?.isLocationEnabled == true
            }
        } catch (_: Throwable) { false }

        fun missingPermissions(ctx: Context): List<String> =
            requiredPerms().filter {
                ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
            }

        fun broadcastLog(msg: String) {
            for (l in logListeners) {
                try {
                    l(msg)
                } catch (t: Throwable) {
                    Log.w(TAG, "日志监听器异常", t)
                }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    /**
     * ★★★ 3.21.74：总开关关闭期间 onCreate 早退日志的限频戳。
     *
     * 为什么必须限频：开关关着的时候托管扫描的旧注册还在投递，服务可能一秒被拉起一次
     * （diag-20261109-073404：68 分钟 134 次）。若不限频，这条日志本身就成了新的刷屏源 ——
     * 而 AppLog 只有 500 行窗口，几分钟就能把有用的现场证据全冲掉。
     */
    @Volatile private var pausedCreateLoggedAt = 0L

    /**
     * ★★★ 3.21.74：本实例是「onCreate 早退」的空壳（总开关关闭时被拉起）。
     *
     * 用来让 [onDestroy] 走极简路径 —— 否则每一轮都会走到末尾的
     * `log("服务停止（用户主动关闭）→ 撤销自动复活闹钟")` + `log("服务已停止")`，
     * 一秒两条地灌进只有 500 行窗口的 AppLog，几分钟就把真实现场冲干净。
     */
    @Volatile private var pausedAtCreate = false

    // ★★★ 3.16.x（用户定案「事件驱动 / 提到帧率」）：**每收到一帧本车广播就立即判一次**，
    //   采样率 = 车机真实帧率上限，不再被主循环 500ms 轮询丢掉中间帧。
    //   · 投递到主线程 ⇒ 与主循环的周期判定**串行**（[ProximityRssiFilter] 非线程安全，
    //     所有 feed / 判定必须落在同一线程；onScanResult 在 BLE 回调线程，故必须 post）；
    //   · [judgeScheduled] 去重：主线程已有待处理判定时不再堆叠（车机狂发也不爆队列）。
    @Volatile private var judgeScheduled = false

    /** ★ 3.16.x：近窗本车帧时间戳（帧率诊断用；onScanResult 写、诊断行读）。 */
    private val advFrameTimes = java.util.concurrent.ConcurrentLinkedQueue<Long>()

    /** ★ 3.16.x：把一次判定投递到主线程（事件驱动入口，见 onScanResult）。 */
    /* ★★★ 3.24.56（用户「第一个频率不是用户自定义的吗？为什么要内置」）：
       **判定最小间隔** —— **固定 [JUDGE_MIN_GAP_MS] = 500ms，不给界面旋钮。**
       （用户 2026-11-20：「那个按钮还是不加回来，默认500」——
         和 3.22.22 撤掉「信号采样间隔」同一个理由：这类时序旋钮调错了，
         后果全落在 App 头上「走近解锁慢半拍」。500ms 与采样栅格的 500ms 一格天然对齐，
         一格判一次，不多算也不少算。）

       原来这里只有"已在队列就跳过"的去重，没有最小间隔 ⇒ 判定频率 = 扫描回调频率。
       现场实测（MIUI 电量详情 8:00~12:00）：保持唤醒 79 分钟、CPU 实际 18 分钟（7.5%），
       而扫描回调 16Hz ⇒ 4 小时跑了 23 万次 evaluateProximity。
       3.24.55 起采样栅格已经 500ms 一格，判定却 62.5ms 一次 —— 同一个格被算 8 遍，
       7 遍纯白烧电。

       为什么用 postDelayed 而不是直接丢帧：帧不能丢（丢帧 = 判定漏一次上穿），
       但可以**合并** —— 窗口内来多少帧都只算一次，用最后那个时刻的采样值算。
       注意 `judgeScheduled` 仍然占位，所以窗口内不会堆多个 delayed 任务。 */
    /** ★ 3.24.57：判定最小间隔 —— 固定 500ms，与采样栅格 [RssiSampleGrid.GRID_MS] 同拍。 */
    private val judgeMinGapMs: Long get() = JUDGE_MIN_GAP_MS

    private var lastJudgeAt = 0L

    /** ★ 3.24.57：判定最小间隔（ms）。固定值，不开放配置 —— 见 [judgeMinGapMs] 的注释。 */
    private val JUDGE_MIN_GAP_MS = 500L

    private fun postJudge() {
        if (judgeScheduled) return
        judgeScheduled = true
        val gap = judgeMinGapMs
        val wait = (lastJudgeAt + gap) - System.currentTimeMillis()
        if (wait > 0L) {
            handler.postDelayed({
                judgeScheduled = false
                lastJudgeAt = System.currentTimeMillis()
                try { evaluateProximity() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2539", swE) }
            }, wait)
        } else {
            handler.post {
                judgeScheduled = false
                lastJudgeAt = System.currentTimeMillis()
                try { evaluateProximity() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2545", swE) }
            }
        }
    }

    // ★★★ 3.14.197：`serviceStartedAt` 已**上移到 companion** ——
    //   WebBridge 的「后台运行」读数也要读它，必须能静态访问。见 companion 里的同名声明。

    /**
     * ★★ 3.14.32 扫描看门狗（进程内）。
     * ★ 3.14.125：`:guard` 已移除，本看门狗独立负责「扫描协程还在不在」，见 [SCAN_WATCHDOG_MS]。
     */
    private val scanWatchdog = object : Runnable {
        override fun run() {
            try { ensureScanAlive() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2559", swE) }
            try { refreshNotification() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2560", swE) }
            handler.postDelayed(this, SCAN_WATCHDOG_MS)
        }
    }
    private var scanJob: Job? = null

    private val statePrefs by lazy { getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE) }
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var currentState: State = State.UNKNOWN

    /** ★★★ 3.15.44：服务重建后的自动动作静默截止时刻（方案 B）。
     *  在这之前 [autoAction] 一律直接返回 —— 状态机照常更新，只是不发控车命令。 */
    @Volatile
    private var rebuildSilentUntil = 0L

    // ★★★ 3.14.111：蓝牙判定层的时间冷却全部移除（用户定案「蓝牙不需要冷却」）。
    //   只留一个「云端动作时间」—— 冷却只对云端兜底生效，蓝牙实时判定不吃冷却。
    private var lastCloudActionAt = 0L  // 上次**云端**动作时间（仅云端兜底冷却用）

    // ★★★ 3.14.126：动作链互斥 / 最新意向覆盖（见 autoAction）。
    //   · activeActionDir ：当前正在跑的链方向 "lock" / "unlock" / ""（空=无链）；
    //   · activeActionJob ：那条链的协程 Job —— 反方向新意向来时 cancel 它，
    //     云端已下的命令撤不回，但至少不再继续执行到「锁车」那一步。
    @Volatile private var activeActionJob: Job? = null
    @Volatile private var activeActionDir: String = ""

    /* ★ 3.15.17（#228）：原 lockVerifyJob（60 秒云端复核）/ alarmPlayer（循环告警铃）
       两个字段随「锁车告警」整条链路删除。 */
    // ★ 3.14.27：lastSeenAt 已上移到 companion object（WebBridge 也要读），此处不再重复声明。

    // ★★★ 3.14.143 建 / ★ 3.15.103 定性：连接态样本的**功率域平均窗**。
    //   ⚠ 纯广播模式（3.15.92 起）下它**已不参与任何判定**：判定输入是 [rssiFilter] 的净化值，
    //     本窗只剩两个用途 —— ① 界面信号动画（[lastRssiAvg]，功率域平均比瞬时值稳）；
    //     ② 诊断日志里的「中位=xx dBm」对照位。想改判定只动 [ProximityRssiFilter]。
    private val connWindow = ArrayDeque<Int>()

    // ★★★ 3.15.85 建 / 3.15.103 扩 ——
    //   **RSSI 净化 + 曲率**（详见 [ProximityRssiFilter]）：回归外推 + 连续野值阻尼 + EMA，
    //   再加曲率（趋势）与单步跳变两道突变闸门。判定输入 = 净化后的 EMA（[judged]）。
    private val rssiFilter = ProximityRssiFilter()

    /* ★★★ 3.24.55（用户「你采样都不稳定，采样的曲线波动那么大，你加什么判断有什么用」）：
       **采样栅格** —— 原始样本先按 500ms 分格取中位数，只有格闭合才喂 [rssiFilter]。
       顺序是「先统计、后平滑」：格内中位数把 ±7dB 的单帧噪声压掉，
       EMA 面对的已经是稳定格值，不必再靠加大平滑系数硬压（那会迟钝）。
       详见 [RssiSampleGrid] 类注释。 */
    private val sampleGrid = RssiSampleGrid()

    /** ★ 3.24.63：融合源（0=车机 / 1=仅信标 / 2=虚拟）。变了就整条作废重建。 */
    private var lastFusionSrc = -1

    /** ★ 3.24.87：信标「想要当主导源」的起始时刻；0 = 当前不想要。见 [fusedFromBcn] 的换源滞回。 */
    private var bcnSrcSince = 0L

    /** ★ 3.24.63：上一次喂进栅格的增强信标原始读数（去重用）。-1 = 还没喂过。 */
    private var lastFedBcnRaw = -1

    /* ★ 3.24.84：`BCN_MAX_GAIN_DB = 6`（增强信号最多比车机高 6dB）已删除 ——
       用户定案「谁强肯定用谁」，融合改成 maxOf(车机, 信标)，不再给信标设上限。 */

    // ═══════════════ ★★★ 3.20.62：口袋遮挡自动补偿（配合 [PocketSense]）═══════════════
    //   翻转后的静默期：塞进兜/掏出那一刻信号有 10~15dB 台阶，两个方向都不能判。
    @Volatile private var pocketGuardUntil = 0L

    /** 最近的判定值（t → judged），只留 15 秒，供「翻转前后各 3 秒中位数之差」学习遮挡量。 */
    private val pocketSamples = ArrayDeque<Pair<Long, Int>>()

    /** 待学习的窗口：翻转时刻 + 翻转后是否进了兜（0 = 没有待算的）。 */
    private var pocketLearnAt = 0L
    private var pocketLearnIn = false

    // ★★★ 3.15.103：**最后一次喂进 [rssiFilter] 的广播帧时间戳**。
    //   主循环 200ms 一轮，同一帧在新鲜期内会被反复读到 —— 只有 lastAdvHitAt 变了才喂，
    //   否则曲率窗会被「同值伪样本」灌满（斜率和跳变恒 0，两道闸门全废）。见 evaluateProximity。
    private var lastFedFrameAt = 0L

    /** ★ 3.16.28：常连模式下最后喂进滤器的探针读数时间戳（探针每 500ms 刷新一次 lastAliveAt）。 */
    private var lastProbeFedAt = 0L

    /** ★★★ 3.24.41：最后一次喂进滤器的「5 路最强广播值」—— 它变了也算新帧，否则更强的
     *  那一路进来了、滤器却还拿着旧的连接态值不动。 */
    private var lastFedAdvBest = 0

    // ★★★ 3.16.40：上一个**新帧**到达的系统时刻（据 now 计算，不依赖广播时间戳的时钟基准）。
    //   用途 = 绝对阈值通道的空档拦截：新帧间隔 > FRAME_GAP_MAX_MS ⇒ 该帧不参与上穿判定。
    private var lastNewFrameAt = 0L

    /**
     * ★★★ 3.26.89：**真实帧周期史**（最近 4 个，取中位数），空窗门限的唯一依据。
     *
     *   旧实现用指数平滑平均（`avgFrameGapMs`），且只在 `!frameAfterGap` 时更新 ——
     *   与门限本身构成死锁：帧周期 3.2s 的车，第一帧就超 3s ⇒ 判空窗 ⇒ 不学 ⇒
     *   平均值永远是 0 ⇒ 门限永远是 3000 ⇒ **每一帧都判空窗**。
     *   后果不是"偶尔误判"：`rssiFilter.reset()` / `farSinceAt = 0` / `resumeHitStreak = 0`
     *   每帧执行一次 —— 净化链全废、远离确认窗永远攒不满（= 自动锁车永不触发）。
     *   现场：002 整包 78 条「采集恢复登记」，其中 74 条间隔就是 3s 的正常节奏。
     *
     *   中位数而不是平均：一次 30 秒断链只占 4 个样本里的 1 个，撼不动门限。
     *   只统计**车机帧**（与 3.24.63 同一分账）：信标 500ms 一帧绝不参与，否则会把门限压到 3s。
     */
    private val gapHist = LongArray(4)
    private var gapHistN = 0
    private var gapHistIdx = 0

    /** 当前空窗门限。初值 3s；学到真实周期后 = max(3s, 中位数 × 2.5)。 */
    private var gapLimitMs = FRAME_GAP_MAX_MS

    /** 超上限间隔的「同量级连续帧」计数：连续 3 帧同量级 ⇒ 认定是真实周期，不是断链。 */
    private var gapSlowVal = 0L
    private var gapSlowStreak = 0

    /** 门限首次收敛只记一条日志（避免又变成刷屏源）。 */
    private var gapLimitLogged = false

    /** ★ 3.26.90：原始样本单帧跳变的冷却状态（见 [RAW_JUMP_DB]）。 */
    private var lastFusedRaw = 0          // 上一帧的融合原始值（只在真新帧上更新）
    private var rawJumpFrom = 0           // 跳变前电平
    private var rawJumpTo = 0             // 跳变后电平
    private var rawJumpAt = 0L            // 跳变时刻
    private var rawJumpHoldUntil = 0L     // 冷却截止时刻（0 = 无冷却）
    private var rawJumpTotal = 0          // 本次运行累计跳变次数（诊断用）

    /** ★ 3.16.41：最近一次「空窗恢复」的时刻。恢复后 GAP_RECOVER_MS 内整段不判解锁。 */
    private var gapRecoverAt = 0L

    /** ★ 3.15.103：最近一次算出的功率域平均值（两次广播之间沿用，供界面动画与诊断对照）。 */
    private var lastMedV = Int.MIN_VALUE

    // ★★★ 3.15.108（用户在车里被误锁两次）：**锁车持续确认计时**。
    //   judged 首次低于离开阈值的时刻；持续 [prox.farConfirmMs] 不中断才真正锁车。
    //   信号回上阈值 / 被曲率·跳变闸拦掉 / 判走近 ⇒ 清零重新攒。
    //   0 = 关闭（回到 3.15.103 的单帧即锁，参数 prox.farConfirmMs 可调）。
    private var farSinceAt = 0L

    /** 锁车确认的**硬下限**：用户把确认窗设成 0 也不许低于这个时间（防单帧即锁）。 */
    private val FAR_CONFIRM_FLOOR_MS = 1_500L

    /** ★ 3.15.108：「远离确认中」日志的节流（2s 一条，防刷屏）。 */
    private var farConfirmLogAt = 0L

    /**
     * ★★★ 3.16.89（用户 2026-10-23「Ac」· C 项）：本次远离确认窗内已经预热过几次链路。
     *   上限 2 次（见 [BleDirectSession.warmUpForLockChain]），确认窗重启时归零。
     */
    private var farWarmCount = 0

    /**
     * ★★★ 3.18.1：建「远离确认窗」那一刻的净化值（dBm）。
     *   用途只有一个 —— 窗内**相对建窗值**回升 ≥ [LOCK_ABORT_RISE_DB] 就判定「人掉头往回走」，
     *   把计时清零（见 evaluateProximity 锁车分支）。建窗时写入，窗作废/锁车成功后置 null。
     */
    private var farBaseJudged: Int? = null

    /* ★★★ 3.24.16（用户 2026-11-17）：「**开了口袋，蓝牙自动锁车会失败**」的根因修复。

       原来的行为（3.20.62 起）：口袋翻转 ⇒ `farSinceAt = 0`（走远确认窗整个作废）。
       后果是一条**连锁延迟**：
         人往车外走 → 确认窗开始攒（要 [FAR_CONFIRM_MS]，用户这台设 2s）
         → 走到一半手机塞进兜 → 翻窗清零 → 静默 3s（`pocket.guardMs`）
         → 从头再攒 2s → 才建窗 → 建窗时才 `warmUpForLockChain()` 预热链路
         → 老钥匙「新建连接 + 认证」实测 3.4s，而锁车步预算只有 3000ms ⇒ 必然超时。
       即：**口袋翻转把「锁车触发时刻」往后推了 5 秒，正好推出链路预算之外。**

       修法（不放松任何防误锁判据）：
         · 翻转时**不再作废确认窗**，改为**冻结**——[pocketPauseStartAt] 记翻转时刻，
           出静默后把这段时长累加进 [pocketPausedMs]，[heldMs] 计算时扣掉。
         · 静默期内**不允许新建窗**（`!pocketGuard && farEnter`）—— 塞兜那一下信号
           直掉 10~15dB，绝不能让它成为"走远"的起点。这是原来 `!pocketGuard` 的本意，保留。
         · 静默期内**允许延续已有窗**，只是不累计时长 —— 窗外那 2 秒不能白攒。
       ⇒ 总延迟从「清零重攒」变成「只冻结静默那 3 秒」，预热时间点跟着回到人真走远时。 */

    /** 口袋静默开始时刻（0 = 当前不在静默期）。 */
    private var pocketPauseStartAt = 0L

    /** 本次走远确认窗已经因口袋静默冻结掉的累计时长（ms）。窗作废/锁车成功时归零。 */
    private var pocketPausedMs = 0L

    /** ★ 3.24.16：最近一次**生效过的**口袋补偿量（dB）。解除遮挡时 offsetDb() 会回到 0，
     *  但「阈值是从多少还原的」必须知道 —— 否则无法把 [farBaseJudged] 平移回去。 */
    @Volatile private var lastPocketDb = 0

    /** ★ 3.24.50：「口袋补偿被限幅」这条日志的节流（60s 一条，别刷屏）。 */
    @Volatile private var lastPocketCapLogAt = 0L

    // ★★★ 3.15.103：原 nearStreak / farStreak（连续确认轮数）已删除 ——
    //   「解锁确认轮数」与「去抖次数」两个参数随用户指令整块移除，判定改为单帧命中即触发；
    //   防误触发的职责由 [ProximityRssiFilter] 的净化 + 曲率 + 跳变拦截承担。

    // ★★★ 3.14.144：主循环上一轮的时间戳。用来量「本轮间隔」——
    //   正常 1s；被 Doze 冻过就是几十秒。见 evaluateProximity 的失联护栏。
    @Volatile
    private var lastTickAt = 0L

    enum class State { NEAR, FAR, UNKNOWN }

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：「现在用户手动开起来牙和关闭蓝牙。能不能自动唤醒？」
     *
     * **系统蓝牙开关广播**。改之前全工程零监听（`ACTION_STATE_CHANGED` 零匹配），后果不是
     * "连不上"这么温和：用户手动关一次蓝牙，如果系统没回调断开（`autoConnect=true`
     * 的托管连接经常不回调），`BleDirectSession` 的 phase 会**冻结在 LIVE** —— 而
     * `setPhase(LIVE)` 那一刻已经把重连定时器从 handler 里摘掉了 ⇒ 连 20 分钟兜底都没机会
     * 触发，运动唤醒也在 LIVE 时早退 ⇒ 只能杀进程重开。
     *
     * · 关（TURNING_OFF / OFF）：停掉一切连接请求与扫描注册。蓝牙关着时这些注册全失效，
     *   留着只会刷失败日志、白烧电。
     * · 开（ON）：重建直连 client（旧 client 随蓝牙关闭被系统销毁，控制器白名单登记也没了，
     *   不重建一定连不上）+ 重挂扫描 + 刷新通知栏文案。
     *
     * ⚠ 注册用动态注册、跟着服务生命周期走（服务是常驻前台服务，本身就是全链路的载体，
     *   服务没了也就没有"唤醒"可言）；`RECEIVER_NOT_EXPORTED` 收系统广播没问题，
     *   而且能挡掉第三方伪造（伪造 STATE_ON 最多让我们重建一次连接，不致命但不干净）。
     */
    /**
     * ★★★ 3.21.22：**动态注册**的充电插拔监听 —— 「拔线到恢复采集」压进同一秒的关键。
     *
     * 静态 [ChargeReceiver] 只在**进程不在**时才有价值；进程在时（服务常驻是常态）
     * 它仍可能被 ROM 的省电策略延迟投递几十秒 —— 现场 diag-20261104-203510 就是
     * 20:34 拔线、日志里一条 `ACTION_POWER_DISCONNECTED` 都没有。
     * 动态注册走应用内分发，系统广播一到就同步回调，没有静态广播的那段排队。
     *
     * ⚠ ACTION_POWER_* 在 Android 8+ 的隐式广播豁免名单里，动态 + 静态并存互不干扰：
     *   进程活着走动态这条（快），进程死了走静态那条（能起来就行）。
     */
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val a = intent?.action ?: return
            if (a != Intent.ACTION_POWER_CONNECTED && a != Intent.ACTION_POWER_DISCONNECTED) return
            val why = if (a == Intent.ACTION_POWER_CONNECTED) "插上充电（动态广播）" else "拔掉充电（动态广播）"
            // ★ 3.21.23：先把"刚插上"落成事实（系统电源状态要几秒才翻，见 BleRuntime.notePowerEvent）
            try {
                com.qinl.car.pub.wui.BleRuntime.notePowerEvent(a == Intent.ACTION_POWER_CONNECTED)
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:2792", swE) }
            log("🔌 $why → 现场立即重判停采条件")
            try { com.qinl.car.pub.AutoPause.sync(this@BleScanService, why) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2794", swE) }
            // 保险：sync 有重入闸（另一条链路正在 sync 时本次直接 return）。
            // 这种情况下不能让"拔线"这个事件被吞掉，所以再独立确认一次 —— exitIdle 幂等。
            try {
                if (!com.qinl.car.pub.wui.BleRuntime.bgPaused(this@BleScanService)) {
                    com.qinl.car.pub.BleScanService.exitIdle(this@BleScanService, "电池广播复核")
                }
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:2801", swE) }
        }
    }

    /**
     * ★★★ 3.21.52（用户 2026-11-07）：「**采集启动延时**」的根治入口。
     *
     * ## 现场证据（diag-20261107-062550，3.21.48，小米 24129PN74C / Android 16）
     *   06:06:19 屏=亮 → 保活读判死 → 断开
     *   06:06:20 ~ 06:24:38 **35 次 connectGatt，35 次零回调，0 次成功**（期间屏幕一直灭）
     *   06:24:21 屏=亮（5 秒）→ 06:24:29 出现 status=133（**回调恢复了**）
     *   06:25:04 屏=亮 → 06:25:10 status=0 → 06:25:11 认证通过（**6 秒连上**）
     *
     * ## 结论
     *   息屏（尤其深睡）时系统把 BLE 的 `onConnectionStateChange` 投递**整个挂起** ——
     *   connectGatt 返回了对象，但回调一个都不来。这不是"建链慢"，是"结果送不到"。
     *   亮屏那一刻通道立刻恢复。托管扫描（PendingIntent 那条）在同一台机器上同样零投递，
     *   说明这不是应用层能绕过的 Doze 限制。
     *
     * ## 所以
     *   ① 亮屏 = 最高优先级重连信号（比计步准，比广播快），必须**立即**催一次；
     *   ② 息屏时把盲连阶梯降频（见 BleDirectSession.blindRetryGapMs），
     *      反正发了也拿不到回调，少发 = 少耗电 + 不给控制器制造脏状态；
     *   ③ 连续零回调到阈值就停手等亮屏（见 ZERO_STREAK_LIMIT），不再空转。
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    try { BleDirectSession.onScreenState(true) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2830", swE) }
                    // ★ 3.21.54：亮屏是最便宜的「人要用车了」信号 —— 系统投递这条广播时
                    //   会持自己的 wakelock，所以即便 CPU 在睡也能叫醒进程。
                    //   休眠期顺手重判一次停采条件，把「掏出手机」变成秒级恢复。
                    if (idleMode) {
                        try { AutoPause.sync(this@BleScanService, "亮屏") } catch (swE: Throwable) { AppLog.swallow("ble.scan:2835", swE) }
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    try { BleDirectSession.onScreenState(false) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2839", swE) }
                }
            }
        }
    }

    private val btSwitchReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    log("⌁ 系统蓝牙已关闭 → 暂停连接请求与扫描，等用户重新打开")
                    try { BleDirectSession.onSystemBluetoothOff() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2851", swE) }
                    try { scanJob?.cancel() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2852", swE) }
                    scanJob = null
                    try {
                        bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
                    } catch (swE: Throwable) { AppLog.swallow("ble.scan:2856", swE) }
                    scanRegistered = false
                    offloadRegistered = false
                    // ★ 3.20.68：**把接近判定的中间状态作废**。
                    //   关蓝牙多半就在"人还在车边"的时候发生；如果这一刻正好落在
                    //   「远离确认窗」（farSinceAt 已记了 2 秒、还要再 3 秒才锁车），
                    //   恢复后第一帧 RSSI 若偏低，陈旧时间戳会让它**立刻判定锁车** ——
                    //   人站在车边被锁，正是历史投诉过的"车里被误锁"。宁可重新攒。
                    farSinceAt = 0L
                    farWarmCount = 0
                    farBaseJudged = null
                    // 「本轮间隔」也清：Doze/蓝牙中断后再算就是几十秒，会被失联护栏当异常
                    lastTickAt = 0L
                    // 「蓝牙已关闭」这条通知文案是被动算出来的，不会自己刷新
                    try { refreshNotification(force = true) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2870", swE) }
                }

                BluetoothAdapter.STATE_ON -> {
                    log("⌁ 系统蓝牙已打开 → 重建直连 client + 重挂扫描")
                    // ★ 3.20.68：同上，OFF 广播万一没收到，这里再作废一次判定中间态。
                    farSinceAt = 0L
                    farWarmCount = 0
                    farBaseJudged = null
                    lastTickAt = 0L
                    // ★ 套用既有的「重建静默期」（3.15.44）：蓝牙刚回来，第一帧 RSSI 往往是
                    //   链路功率未稳的垃圾读数（BleDirectSession.onReadRemoteRssi 也有同款防护）。
                    //   3 秒内只喂状态机、不执行自动锁车/解锁 —— 否则"开蓝牙"这一个动作就可能
                    //   当场触发一次误解锁或误锁。
                    rebuildSilentUntil = System.currentTimeMillis() + REBUILD_SILENT_MS
                    try { BleDirectSession.onSystemBluetoothOn(this@BleScanService) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2885", swE) }
                    // 广播扫描与托管扫描的注册都随蓝牙关闭被系统销毁 ⇒ 必须重挂。
                    // startScanning 自己幂等（scanJob 还活着就跳过）；ensureOffloadScan 同样幂等
                    // （注册还在时 startScan 回 ALREADY_STARTED，不会叠第二份）。
                    try { startScanning() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2889", swE) }
                    try { bluetoothAdapter?.let { a -> ensureOffloadScan(a) } } catch (swE: Throwable) { AppLog.swallow("ble.scan:2890", swE) }
                    try { refreshNotification(force = true) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2891", swE) }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        appCtx = applicationContext
        // ★★★ 3.16.39（用户 2026-10-18 日志：自动走近解锁 `蓝牙失败→云端` 报
        //   「App 上下文未就绪，请重试」·耗时 0.0s ⇒ 云控根本没发出去）：
        //   **根因**：WatchCloud 的 ctx 只在 WebBridge（主界面）创建时才 attach。
        //   息屏 / App 被系统回收后由前台服务独占运行（自动解锁正是这种场景），
        //   WebBridge 从未创建过 ⇒ WatchCloud.appCtx 为 null ⇒ 云端通道直接抛错。
        //   服务是**常驻**的、且一定持有 applicationContext，所以在 onCreate 就 attach ——
        //   从此息屏自动控车的云端兜底不再依赖界面上一次打开过。
        try { com.qinl.car.pub.cloud.WatchCloud.attach(applicationContext) } catch (swE: Throwable) { AppLog.swallow("ble.scan:2907", swE) }
        // ★★★ 3.21.74（用户 2026-11-09「APP 非常卡」）：**总开关关着 ⇒ onCreate 一律不装配。**
        //
        //   现场铁证（diag-20261109-073404，小米 24129PN74C）：
        //     23:52:53 用户关掉「后台采集」→ 托管扫描的 PendingIntent 仍在投递 →
        //     系统每秒拉起一次服务：
        //       第 154 次(23:52:53) → 第 287 次(01:01:15)，68 分钟 134 次重建。
        //     每一轮都完整跑：恢复靠近状态 / 建通知渠道 / 注册系统蓝牙广播 /
        //     电池广播 / 屏幕广播 / 运动传感器（计步）/ **枚举全部 105 个传感器**（口袋遮挡探针）…
        //     然后在 onStartCommand 读到开关关闭 → stopSelf。建了拆、拆了建，CPU 一直被占着。
        //
        //   旧写法把「开关关闭」的早退放在 onStartCommand（顺序上确实最早到达业务逻辑），
        //   但 **onCreate 的重活早就干完了** —— 早退得再早也白搭。
        //   ⇒ 真正的闸必须在这里。onStartCommand 那条 userPauseOn 分支照旧保留，
        //     它负责先满足 5 秒前台契约再 stopSelf（少一行就会抛
        //     ForegroundServiceDidNotStartInTimeException 打死进程）。
        //
        //   ⚠ 这里刻意**不设 svcRef** —— 让 onOffloadScanResults 的 svc==null 分支
        //     走「开关关着就别拉起」的闸，而不是往一个马上要死的实例里 post。
        if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(applicationContext)) {
            pausedAtCreate = true
            // 顺手把蓝牙栈里那份托管扫描注销掉。
            // ⚠ 本实例从没挂过，但系统里可能还留着上一份（onDestroy 的旧写法因为
            //   `offloadRegistered=false` 直接 return，永远注销不掉）——
            //   这里每被拉起一次就再注销一次，直到系统真的停止投递为止。
            //   PendingIntent 是按 requestCode + intent 匹配的，本实例新建的那个与旧的在
            //   filterEquals 上完全一致 ⇒ stopScan 能命中它。
            try {
                val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                stopOffloadScan(ad)
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:2937", swE) }
            // ★ 3.21.77：渠道兜底 —— 早退实例没走 createNotificationChannel，
            //   而 onStartCommand 的 userPauseOn 分支**必须**先 startForeground 再 stopSelf
            //   （5 秒契约）。渠道不存在时那条会抛 → 进程被打死，这里先把洞补上。
            ensureChannel()
            val now = System.currentTimeMillis()
            if (now - pausedCreateLoggedAt > 60_000L) {
                pausedCreateLoggedAt = now
                log("⏭ 服务被拉起，但后台采集总开关关闭 → onCreate 直接收工（不装配传感器/不建渠道/不恢复状态）")
            }
            /* ★★★ 3.26.88（用户 2026-11-27「各种停止采集……要么不停止」）：
               **空壳实例也必须把「上一轮的残留」清干净。**

               旧版这里只撤通知 + 注销托管扫描就 return。可上一个实例如果没走 onDestroy
               （进程被 kill -9 / ROM 直接停服务 / 冷启动换实例），它持有的 GATT 连接、
               直连重连循环、口袋/运动两个传感器监听都还在 ——
               服务明明"收工"了，车况帧照样 1Hz 往日志里灌，用户看到的就是
               「关掉后台采集了，还在采」（diag-20261127-080206 08:00~08:01 实证）。

               三个调用都自带幂等闸，真没在跑时零日志、零开销。 */
            try { com.qinl.car.pub.bluetooth.BleDirectSession.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2957", swE) }
            try { MotionGate.onMotion = null; MotionGate.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2958", swE) }
            try { PocketSense.onFlip = null; PocketSense.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:2959", swE) }
            return
        }
        // ★★★ 3.16.x（用户定案「托管扫描」）：登记当前实例 —— 托管扫描结果经
        //   [onOffloadScanResults] 直接投喂给活着的实例（不再每次拉起服务）。
        svcRef = this
        /* ★★★ 3.24.91（用户 2026-11-22「微动 0x3d 删 没用了」）：
           **0x3D 成对帧的微动通道整条删除** —— 原来这里注册 MicroSwitchGate.sink，
           判出"两帧间隔 ≤500ms 的成对 0x3D"就补一脚蓝牙解锁。
           现在微动只剩遥控通道那一条（见下），MicroSwitchGate 退化成纯锁位记忆。 */
        /* ★★★ 3.24.90（用户 2026-11-22「把现有的微动开关里面的内容换成这个」）：
           **遥控通道微动** —— 车机先推 `A5 5A 23`、1 秒内 `status=19` 掐链。
           链路已被掐断，蓝牙发不出去 ⇒ 解锁只能走云端。
           判定与状态机全在 [com.qinl.car.pub.MicroRemoteGate]，这里只做执行（发 0x10 / 0x43 / 云端）。 */
        try {
            com.qinl.car.pub.MicroRemoteGate.sink =
                object : com.qinl.car.pub.MicroRemoteGate.Sink {
                    override fun onMicroUnlock(src: String) {
                        handler.post { microRemoteUnlock(src) }
                    }

                    /* ★★★ 3.26.18（用户「解锁要立马发，不要有延迟，不然它会断掉」）：
                       在收到 0x23 的回调线程里**直接**发起 0x05，不再等 500ms 采样巡检。
                       实测 `_fz2056`：抓到 → 写帧之间 0~6000ms，慢的全耗在等巡检 + 等重连。 */
                    override fun onMicroBleNow(src: String) {
                        microRemoteBleUnlock()
                    }

                    /* ★★★ 3.26.63（用户「云端发送 蓝牙发送 默认蓝牙 选哪个就直接用哪个」）：
                       发送通道选「云端」时，微动确认按**方向**走云端 —— 复用云端解锁
                       同一条 CloudCmdQueue 直发通道（台账/音效/通知同一套），蓝牙一帧不发。 */
                    override fun onMicroCloudNow(action: String, src: String) {
                        handler.post { microRemoteCloud(action, src) }
                    }

                    /* ★★★ 3.26.60（工单 QL-20261125-001）：微动按压 = 人在车边。
                       登记锁车方向的位置前提（否则微动解锁后走远永远不建远离确认窗）。 */
                    override fun onMicroNearProof(src: String, unlockDir: Boolean) {
                        this@BleScanService.onMicroNearProof(src, unlockDir)
                    }

                    /* ★★★ 3.26.48（用户「刹车自动上电」）：老钥匙熄火踩刹车 → 上电。
                       ★★★ 3.26.49（用户「三个上电统一云端上电」）：发送通道从直写蓝牙 0xFA
                       改成 **云端上电**（CarActionRunner "start" + forceCloud），与拉门上电 /
                       解锁上电同一条云端通道；台账/音效/通知由执行器统一出。 */
                    override fun onBrakePowerNow() {
                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                CarActionRunner.run(
                                    this@BleScanService,
                                    "start",
                                    "刹车上电触发",
                                    forceCloud = true
                                )
                            } catch (t: Throwable) {
                                log("[微动·上电] 云端上电异常：${t.message ?: t.javaClass.simpleName}")
                            }
                        }
                    }
                }
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3019", swE) }
        startMicroRemoteLoop()
        // ★★★ 3.15.44（用户：「划掉后台拉起后为什么会执行锁车或者解锁动作」）：
        //   ① 方案 A —— 读回上次的靠近状态，别让重建把「当前在不在车边」抹成 UNKNOWN；
        //   ② 方案 B —— 无论恢复成败，先开 [REBUILD_SILENT_MS] 静默期，
        //      这段时间内状态机照常收敛，但不执行任何自动锁车/解锁（见 [autoAction]）。
        restoreProximityState()
        /* ★★★ 3.26.60（工单 QL-20261125-001）：把「微动按压过」这条位置前提一起读回 ——
           否则重建后微动解锁的证据丢失，人走远依旧不锁车。 */
        restoreNearProof()
        rebuildSilentUntil = System.currentTimeMillis() + REBUILD_SILENT_MS
        log("重建静默期：${REBUILD_SILENT_MS / 1000}s 内不执行自动锁车/解锁（先喂稳状态机）")
        createNotificationChannel()
        // ★★★ 3.14.197（用户 2026-10-09：「**检测我们 APP 是否在后台运行**，
        //   如果不能就让用户自己去做后台保活」）：
        //   服务每次**创建**都记一笔 —— 这是"后台到底有没有保住"的**唯一判据**。
        //   ⚠ 服务已在跑时 startForegroundService 是幂等的、不会走 onCreate，
        //     所以这里记到的每一次都真的是"服务被重建"（不是 60 秒心跳闹钟的噪音）。
        try { KeepAliveHelper.noteServiceLaunch(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3037", swE) }
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bm.adapter
        CredentialManager.init(this)
        // ★★★ 3.24.41（用户「桌面卡片亮屏的时候自动刷新」）：桌面的屏幕接收器在这里兜底挂载。
        //   原因：SCREEN_ON/OFF 是隐式广播，写进 AndroidManifest 在 Android 8+ 收不到
        //   （3.24.35 的亮屏节拍因此从未启动过）。本服务常驻，进程在 → 接收器就在。
        try { com.qinl.car.pub.widget.CarWidgetProvider.ensureScreenReceiver(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3044", swE) }
        // ★★★ 3.20.68（用户 2026-10-30）：**系统蓝牙开关广播**（详见 [btSwitchReceiver]）。
        //   有它才能做到"用户手动关掉再打开，App 自己回来"—— 之前只能等 20 分钟兜底，
        //   而那个兜底在 phase 冻结于 LIVE 时连触发机会都没有。
        try {
            val f = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btSwitchReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(btSwitchReceiver, f)
            }
            // ★★★ 3.21.22：**电池插拔动态注册**（详见 [powerReceiver]）。
            //   这是「拔掉充电器 → 1 秒内开始扫描并主动连接」的关键一环：
            //   静态 ChargeReceiver 在进程活着时也可能被 ROM 延迟几十秒，动态这条不会。
            try {
                val pf = IntentFilter().apply {
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(powerReceiver, pf, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(powerReceiver, pf)
                }
            } catch (t: Throwable) {
                log("电池广播注册失败（${t.javaClass.simpleName}）→ 只能靠静态接收器与兜底复核闹钟")
            }
            // ★★★ 3.21.52：**屏幕亮灭动态注册**（详见 [screenReceiver]）。
            //   亮屏是 BLE 回调恢复投递的唯一可靠信号 —— 也是"早上罚站"的救命入口。
            try {
                val sf = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(screenReceiver, sf, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(screenReceiver, sf)
                }
                // 注册瞬间的屏幕状态要补一次 —— 服务可能在亮屏时被拉起，
                // 那时收不到 SCREEN_ON 广播（事件已经过去了），不补就永远以为在息屏。
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    BleDirectSession.onScreenState(pm?.isInteractive == true, silent = true)
                } catch (swE: Throwable) { AppLog.swallow("ble.scan:3088", swE) }
            } catch (t: Throwable) {
                log("屏幕广播注册失败（${t.javaClass.simpleName}）→ 亮屏催连失效，只能等阶梯")
            }
            // ⚠ 这里**不主动启动**直连会话：正常路径是 onStartCommand → BleDirectSession.start()，
            //   在 onCreate 就插手会和它抢时序（此时 CredentialManager 刚 init、MAC 可能还没读出来）。
            //   只有"服务起来了但蓝牙还没开"这一种情况要留痕 —— 开机自启时开机广播比蓝牙栈早，
            //   那时 start() 会把 btOff 置真直接返回，等下面这个广播把它真正叫起来。
            if (bluetoothAdapter?.isEnabled != true) {
                log("⌁ 服务启动时蓝牙未开启 → 等系统蓝牙打开广播后再启动直连")
            }
        } catch (t: Throwable) {
            log("蓝牙开关监听注册失败：${t.javaClass.simpleName}（手动开关蓝牙后将只能靠慢轮询自愈）")
        }
        // ★ 3.16.x（用户定案）：真身过滤已停用（不可 offload、熄屏零投递）——
        //   进程内扫描一律走可 offload 的服务 UUID 过滤，服务重建后无需恢复过滤方式。
        // ★ 3.14.32：启动服务内的扫描看门狗（不依赖扫描协程，见 SCAN_WATCHDOG_MS 说明）
        serviceStartedAt = System.currentTimeMillis()
        handler.postDelayed(scanWatchdog, SCAN_WATCHDOG_MS)
        // ★★★ 3.16.x（用户定案「删掉屏幕事件重建」）：**不再注册熄屏/亮屏广播**。
        //   历史：3.14.136 靠「屏幕一变就重建扫描注册」抵消熄屏被掐投递。
        //   现在两件事让它变成纯粹的配额浪费：
        //     ① 托管通道（芯片侧执行，`ensureOffloadScan`）在服务存活期间一直挂着，
        //        设计上熄屏/Doze 全程投递，用来填熄屏空窗；
        //     ② 进程内扫描的**注册并没有失效**，被掐的只是回调投递，亮屏后系统自己恢复。
        //   而每次亮屏+熄屏各重建一次 = 每次 2 次 startScan 配额（实测PLATE_0006
        //   六分钟 3 次亮灭 = 6 次重建，正好打满 30s 窗口），换来的是零能力提升。
        //   ⚠ 3.24.10 修正：① 的「全程投递」在小米 14U / Android 16 上**实测不成立** ——
        //     diag-20261117-075526 息屏 27 分钟托管同样零投递（详见 OUTSIDE 与
        //     ensureOffloadScan 的能力日志）。所以现在靠「主循环每轮补挂托管 + 能力检测」
        //     来判断这条通道到底有没有作用，而不是假设它必然有效。

        // ★ 3.14.35：累计服务创建次数（持久化）—— 划掉后台后这个数字一直涨，
        //   说明进程在被反复杀死重启（保活问题），而不是扫描问题。诊断用。
        try {
            val sp = getSharedPreferences(RUNTIME_PREFS, MODE_PRIVATE)
            bootCount = sp.getInt(KEY_BOOT_COUNT, 0) + 1
            // ★★★ 3.14.174：同时落「最近一次服务创建时刻」—— 界面「保活体检」用它显示
            //   「服务最后一次活过来是什么时候」（与 [lastStartReason] 配对读）。
            lastStartAt = System.currentTimeMillis()
            sp.edit()
                .putInt(KEY_BOOT_COUNT, bootCount)
                .putLong(KEY_LAST_START_AT, lastStartAt)
                .apply()
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3132", swE) }
        log("服务创建（第 $bootCount 次）")
        // ★ 2026-09-29：结算上一段会话的保活在线率（服务重建 = 上一段会话结束）。
        //   与 bootCount 同一位置打点，两者合计就能看出「被杀得多不多、断了多久」。

        // 示波器「息屏取样本」开关的落点。
        diagSink = { on -> handler.post { applyDiagMode(on) } }
        // ★★★ 3.21.83（用户 2026-11-09）：「息屏取样本这个按钮取消 无实际意义」——
        //   UI 入口已整块删除（它和示波器自身的采样窗口完全重叠，开着只是纯耗电）。
        //   这里同时**清掉历史持久化**：老用户上一次若开着，服务重建后会自动续上恒扫 +
        //   WakeLock，而界面上已经没有任何地方能关它 —— 等于永久偷偷耗电。
        try {
            if (CredentialManager.get(DIAG_MODE_KEY, "0") != "0") {
                CredentialManager.put(DIAG_MODE_KEY, "0")
                log("诊断模式 ▶ 历史「息屏取样本」标记已清除（该开关已删除，不再恒扫）")
            }
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3148", swE) }
        // ★★★ 3.15.91：恢复原生侧波形缓冲 + 触发标注（划掉后台不丢）。
        scopeLoad()

        // ★★★ 3.15.13（交接文档 §5）：**冷启动 / 服务重建时补一次「蓝牙直连材料」**。
        //   覆盖的场景：老用户升级到本版后，本机从没有过 pwd14 / uid11 首选
        //   —— 他们**不会**重新去点一次「保存账号」，所以只靠 saveConfig 的钩子会漏掉他们。
        //   判据严格（见 BydLoginKeyFetch.needsAutoPrepare）：有账号 + 无 DK 钥匙 + 缺材料
        //   ⇒ 材料齐 / 走 DK 链路的用户，**一次网络都不打**；另有 10 分钟节流防抖。
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // ★★★ 2026-10-12（U8 实修）：先清旧版遗留的「强制 legacy」协议开关
                //   （扫码 DK 用户被旧版写死 legacy ⇒ 认证 code=40 恒拒；详见 reconcileProtoModeResidue）。
                com.qinl.car.pub.byd.BydLoginKeyFetch.reconcileProtoModeResidue()
                // ★★★ 3.16.19 撤销（用户 2026-10-16：「账户和扫码完完全全是分开的」）：
                //   3.16.18 曾在此无条件调 ensureOwnerPhone() 挖车主手机号 —— 那是把扫码线的
                //   命门 uid11 重新拴回账号体系，方向错误，已整体移除。
                //   uid11 现由「扫码授权」时从扫码响应自身取（WatchQrService：键直取 + 全文正则候选），
                //   不依赖任何账号输入；下面这行只负责老钥匙材料（pwd14/MAC）的自动补齐。
                com.qinl.car.pub.byd.BydLoginKeyFetch.autoPrepareThrottled(force = false)
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:3168", swE) }
        }
        // ★ 3.15.24（规格 v2 §3#3）：原「无条件校正协议开关」（reconcileProtoMode）已删除 ——
        //   统一走老钥匙后，"legacy" 是目标态，不需要再把它清掉。
        //   ★ 2026-10-12 变更：改为上面的「条件清理」（仅扫码 DK 机器清残留，见 reconcileProtoModeResidue）。

        // ★★★ 3.16.x（用户定案「托管扫描」）：消费「服务不在时」由托管扫描暂存的结果 ——
        //   进程刚被系统按托管扫描的广播拉起时，头几帧在这里补喂进判定链，不丢。
        handler.post {
            var n = 0
            while (n < 64) {
                val r = pendingOffloadResults.poll() ?: break
                try { consumeScanResult(r) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3180", swE) }
                n++
            }
            pendingOffloadResults.clear()
        }

        // ★★★ 3.16.86（用户 2026-10-22「计步唤醒进程，不是换新扫描」）：
        //   把运动传感器挂上 —— 它只做两件事：叫醒进程、催直连重连。
        //   ⚠ 千万别在这里或回调里加任何 startScan / 换扫描的逻辑：扫描只归本类主循环管。
        try {
            MotionGate.onMotion = { why -> onMotionWake(why) }
            MotionGate.ensureStarted(this)
        } catch (t: Throwable) {
            log("运动唤醒装配失败（不影响其他功能）：" + (t.message ?: t.javaClass.simpleName))
        }

        // ★★★ 3.20.62（用户 2026-10-29「加入口袋遮挡自动调节信号值功能」）：
        //   距离传感器判「手机在兜里/包里」，判定循环按它把进出场阈值整体下移。
        //   只装配传感器监听，本身不做任何判定；偏移量的应用在 evaluateProximity 的阈值取值处。
        try {
            PocketSense.onFlip = { inPocket -> handler.post { onPocketFlip(inPocket) } }
            PocketSense.ensureStarted(this)
        } catch (t: Throwable) {
            log("口袋遮挡装配失败（不影响其他功能）：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    // ═══════════════ ★★★ 3.20.62：口袋遮挡翻转处理 ═══════════════
    //
    //  为什么翻转要"停一下"：塞进兜 / 掏出手机的那一两秒，RSSI 会**整体台阶式跳 10~15dB**
    //  （人体遮挡突然出现/消失）。这一跳：
    //    · 塞进兜 ⇒ 看起来像"迅速走远" ⇒ 曲率/净跌全都合格 ⇒ 误锁车；
    //    · 掏出来 ⇒ 看起来像"迅速走近" ⇒ 误解锁（人还在十米外）。
    //  所以翻转后 [AdvancedConfig] `pocket.guardMs`（默认 3s）内两个方向都不判，
    //  并把净化窗整窗丢弃重建（台阶不许进曲率窗），进行中的锁车确认窗一并作废。
    //  同时排队一次"遮挡量学习"：翻转后 4 秒用翻转前后各 3 秒的中位数之差估算衰减量。
    private fun onPocketFlip(inPocket: Boolean) {
        val now = System.currentTimeMillis()
        val guardMs = try { AdvancedConfig.long("pocket.guardMs") } catch (_: Throwable) { 3000L }
        pocketGuardUntil = now + maxOf(0L, guardMs)

        try { rssiFilter.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3221", swE) }
        try { sampleGrid.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3222", swE) }
        /* ★★★ 3.24.16（用户 2026-11-17）：**确认窗不再作废，改为冻结**。
           原来这里 `farSinceAt = 0` 是「开了口袋，自动锁车必失败」的直接原因：
           清零 ⇒ 静默 3s 后从头再攒 [FAR_CONFIRM_MS] ⇒ 建窗时才预热链路 ⇒
           触发锁车那一刻链路还没 LIVE（老钥匙新建+认证 3.4s > 预算 3s）。
           现在只冻结静默期：窗还在，[heldMs] 扣掉冻结时长，出静默即可继续累计。 */
        if (farSinceAt > 0L) {
            pocketPauseStartAt = now
        }
        /* 口袋让整体电平下移 offsetDb（进兜）/ 上移（掏出）。净化值整体平移时，
           「相对建窗值净涨」这条判据会被平移本身骗到（掏出那一刻凭空 +8dB ⇒ 误判成"人掉头"），
           所以基线跟着平移同样的量，保持 farNetRise 不变。
           ⚠ 解除遮挡时 offsetDb() 已经回到 0，必须用 [lastPocketDb] 记住"刚才补了多少"。 */
        val compDb = if (inPocket) pocketDbEffective() else 0
        val shift = if (inPocket) {
            if (compDb > 0) lastPocketDb = compDb
            -compDb
        } else {
            val db = lastPocketDb
            lastPocketDb = 0
            db
        }
        if (shift != 0) farBaseJudged = farBaseJudged?.plus(shift)
        // 记一笔"刚从一个方向翻过来"，排队学习
        pocketLearnAt = now + POCKET_LEARN_DELAY_MS
        pocketLearnIn = inPocket
        log(
            "口袋遮挡翻转 → " + (if (inPocket) "进入遮挡" else "解除遮挡") +
                "｜补偿 " + compDb + "dB｜静默 " + (guardMs / 1000.0) + "s" +
                "（净化窗已重建；走远确认窗" +
                (if (farSinceAt > 0L) "保留（已攒 ${(now - farSinceAt) / 1000}s，预热 $farWarmCount 次）" else "本来就没建") +
                (if (shift != 0) "；基线平移 ${if (shift > 0) "+" else ""}${shift}dB" else "") + "）"
        )
    }

    /**
     * 学「这台手机的遮挡衰减量」：翻转前后位置几乎没动（人在走路），
     * 所以两段窗口的中位数之差 ≈ 纯粹的遮挡衰减。样本各 ≥3 个、差值在 3~25dB 内才采纳。
     * 结果交给 [PocketSense.saveLearnDb]（内部夹在 0~maxOffsetDb 并落盘）。
     */
    private fun maybeLearnPocket(now: Long, judged: Int?) {
        val at = pocketLearnAt
        if (at <= 0L || now < at) return
        pocketLearnAt = 0L
        if (judged == null) return
        // 采样按时间窗切：翻转前 3 秒 / 翻转后 1.5~4 秒（避开翻转瞬间的台阶本身）
        val flipAt = at - POCKET_LEARN_DELAY_MS
        val before = ArrayList<Int>()
        val after = ArrayList<Int>()
        for ((t, x) in pocketSamples) {
            if (t in (flipAt - 3000L) until flipAt) before.add(x)
            else if (t in (flipAt + 1500L)..(flipAt + POCKET_LEARN_DELAY_MS)) after.add(x)
        }
        if (before.size < 3 || after.size < 3) {
            log("口袋遮挡学习：样本不足（前 ${before.size} / 后 ${after.size}）→ 本次跳过")
            return
        }
        before.sort()
        after.sort()
        val mb = before[before.size / 2]
        val ma = after[after.size / 2]
        // 进兜 ⇒ 后比前低；出兜 ⇒ 后比前高。两种都折算成"正值 = 遮挡造成的衰减"
        val drop = if (pocketLearnIn) mb - ma else ma - mb
        if (drop < 3 || drop > 25) {
            log("口袋遮挡学习：差值 ${drop}dB 不合理（前 $mb / 后 $ma）→ 丢弃，不污染学习值")
            return
        }
        val old = PocketSense.learnDb().let { if (it in 1..40) it else PocketSense.DEFAULT_OFFSET_DB }
        val next = Math.round(old * 0.7 + drop * 0.3).toInt()
        PocketSense.saveLearnDb(next)
        log("口袋遮挡学习：翻转前中位 ${mb}dBm / 翻转后 ${ma}dBm → 本次衰减 ${drop}dB｜学习值 ${old}→${next}dB")
    }

    // ═══════════════ ★★★ 3.16.86：运动唤醒（计步 → 叫醒进程 → 催重连）═══════════════
    //
    //  为什么需要它（用户 2026-10-22「为什么 3.15.27 保活好」的收尾动作）：
    //    3.16.70 起判定/控车/车况全走 BleDirectSession 常连，广播扫描在已绑定后整条停掉。
    //    好处是省电、不抢射频；代价是进程在息屏期**没有任何硬件事件**喂它 ——
    //    App Freezer / 省电策略更容易把它划进「空闲」并冻住，人走到车边才解冻，
    //    体感就是「走到车前要等一会儿才解锁」。
    //    3.15.27 靠「常驻扫描 + 计步 + CDM + 10 分钟强制唤醒」四条通道活得好，其中
    //    **计步**是最便宜、最可靠的一条（硬件传感器事件能把冻结进程临时解冻）。
    //
    //  只取这一条，且严格限定职责：唤醒 + 重连，**不换扫描**。

    /** 运动唤醒时持锁的租约（够走完一次 GATT 重连 + 认证握手的前半段）。 */
    private val MOTION_WAKE_LEASE_MS = 8_000L

    /** 「运动唤醒」日志限频水位 —— 人走路时每 3 秒就会唤醒一次，不能每次都写一行。 */
    private var lastMotionWakeLogAt = 0L

    /** 运动唤醒累计次数（诊断/界面用；不落盘）。 */
    @Volatile private var motionWakeCount = 0

    /**
     * [MotionGate] 的回调落地：投递到主线程后依次做「持锁 → 拉直连 → 拉活协程」。
     *
     * ⚠ 严格边界：**不调用 [ensureContinuousScan] / [startScan]** —— 扫描注册一次都不碰。
     */
    private fun onMotionWake(why: String) {
        handler.post {
            try {
                // ★★★ 3.21.23：**休眠态只重判条件，绝不拉连接/协程**。
                //   休眠期间人一动（在屋里走动也会计步）如果照旧拉直连，停采就等于没停。
                //   这里只做一件事：让 AutoPause 按当前条件重判一次 —— 条件真解除了它会走 exitIdle。
                if (idleMode) {
                    try { com.qinl.car.pub.AutoPause.sync(this, "休眠期运动唤醒·重判") } catch (swE: Throwable) { AppLog.swallow("ble.scan:3328", swE) }
                    return@post
                }
                motionWakeCount++
                // ① 短租约唤醒锁：传感器事件只是把进程**临时**解冻，CPU 可能马上又睡回去，
                //    而 GATT 重连 / 认证握手是异步的，必须有锁兜住这几秒。
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qinl:motionWake")
                    wl?.setReferenceCounted(false)
                    wl?.acquire(MOTION_WAKE_LEASE_MS)
                } catch (swE: Throwable) { AppLog.swallow("ble.scan:3339", swE) }

                // ② 直连会话：没启动就起来（幂等）；启动了但不在 LINK 上 → 掐掉退避立刻重连。
                val liveBefore = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
                try { BleDirectSession.ensureStarted(this@BleScanService) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3343", swE) }
                try { BleDirectSession.nudgeReconnect(why) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3344", swE) }

                // ③ 判定协程死了才拉活 —— 走既有 startScanning()，与「扫描自愈」同一条路径，
                //    不新增任何扫描逻辑（已绑定时它内部本来就会停扫）。
                val jobDead = scanJob?.isActive != true
                if (jobDead) {
                    log("🏃 运动唤醒（$why）→ 判定协程不在运行，拉活")
                    startScanning()
                }

                // ④ 日志限频：60 秒最多一条，只说结论不说过程。
                val now = System.currentTimeMillis()
                if (now - lastMotionWakeLogAt >= 60_000L) {
                    lastMotionWakeLogAt = now
                    log(
                        "🏃 运动唤醒（$why）→ 已持锁 ${MOTION_WAKE_LEASE_MS / 1000}s 并催直连重连" +
                            "（唤醒前" + (if (liveBefore) "链路正常" else "无活链路") +
                            "；累计 $motionWakeCount 次；不动扫描）"
                    )
                }
            } catch (t: Throwable) {
                // 唤醒逻辑绝不能把主线程搞崩
                try { log("运动唤醒处理异常（已忽略）：" + (t.message ?: t.javaClass.simpleName)) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3366", swE) }
            }
        }
    }

    /**
     * ★★★ 3.14.44：进前台统一走这里 —— **显式传 foregroundServiceType**。
     *
     * Manifest 里 BleScanService 声明的是 connectedDevice。Android 14(API 34) 起，
     * targetSdk 34 的应用创建前台服务时系统会校验「声明的类型 + 对应权限」，
     * 显式传三参版本是最稳的写法（三参 startForeground 自 API 29 起可用）。
     */
    private fun goForeground(text: String) {
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, n,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        /* ★★★ 客户需求（2026-10-29）：「桌卡 / 媒体卡的走近开关 → 开采集 / 关采集更省电」。
         *   用户定案原话：「**关直接停后台所有动作，开重新拉起**。」
         *
         *   放在**最前面**（连"记这次被谁拉起"之前）：暂停状态下任何一条拉起路径
         *   （心跳闹钟 / 阶梯重试 / 托管扫描 / 开机自启 / 进程重建补拉 / 看门狗）
         *   都必须立刻退出，不能在后台留下任何一个循环 —— 否则"关了还在跑"。
         *
         *   ⚠ 5 秒前台契约：被 startForegroundService 拉起时，不先 startForeground 就
         *     stopSelf 会抛 ForegroundServiceDidNotStartInTimeException 打死进程
         *     （3.15.89 的教训，用户日志 unbound-... 实证）。所以照"缺权限"那条的写法，
         *     先补一次前台，再 stopSelf。
         *   ⚠ 只在**被拉起**时走到这里；用户点"开采集"时 setBgPaused(false) 已经先落盘，
         *     紧接着的 startForegroundService 进来读到的就是 false，不会误杀。
         */
        // ★ 3.20.51：自动停扫校准 —— 每次被拉起（心跳/看门狗/托管/开机）都顺带查一次。
        //   「定时停扫」的**开始时刻**没有专门的闹钟，到点能不能停就靠这条：
        //   服务还在跑时心跳照常来 → sync 发现时段到了 → 把服务真停掉 + 排恢复闹钟。
        //   （sync 幂等，条件没变化时只读两次 prefs，零开销。）
        try { com.qinl.car.pub.AutoPause.sync(this, "服务拉起校准") } catch (swE: Throwable) { AppLog.swallow("ble.scan:3410", swE) }

        /* ★★★ 3.21.22：**显式休眠指令** —— 服务保持前台，只把采集停掉。
         *   到这里必须已经能进前台（被 startForegroundService 拉起时有 5 秒契约），
         *   所以先 goForeground 再进休眠；任何一步失败都不 stopSelf（休眠态本身就是合法状态）。 */
        // ★ 3.21.77：总开关关着时，休眠请求一律不作数 —— 让它落到下面的 userPauseOn 分支，
        //   走「先 startForeground 满足 5 秒契约，再 stopSelf」的真停路径。
        //   否则会出现「用户把总开关关了，通知栏却还挂着一条常驻通知、采集却也没在跑」的假象。
        if (intent?.action == ACTION_IDLE_ON &&
            !com.qinl.car.pub.wui.BleRuntime.userPauseOn(this)) {
            val why = intent.getStringExtra("why") ?: "外部请求"
            try { goForeground(notificationText()) } catch (_: Throwable) {
                try { startForeground(NOTIFICATION_ID, buildNotification(notificationText())) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3422", swE) }
            }
            isRunning = true
            enterIdleMode(why)
            return START_STICKY
        }

        /* ★ 3.20.51：自动停扫校准 —— 每次被拉起（心跳/看门狗/托管/开机）都顺带查一次。
         *   「定时停扫」的**开始时刻**没有专门的闹钟，到点能不能停就靠这条：
         *   服务还在跑时心跳照常来 → sync 发现时段到了 → 把服务切进休眠态 + 排恢复闹钟。
         *   （sync 幂等，条件没变化时只读两次 prefs，零开销。）
         *
         * ★★★ 3.21.22：这里从「stopSelf + START_NOT_STICKY」改成「常驻 + 休眠」。
         *   旧的写法让「停采」= 服务消失：恢复要靠 startForegroundService 冷启动整条链
         *   （onCreate 全套 + 起协程 + 建连 + 认证），端到端 8~30 秒，Android 12+ 后台还可能直接拒。
         *   现场 diag-20261104-203510：20:13 插电停采 → 20:34 拔线 → 20 分钟没连上，就是断在这一环。
         *   现在停采只是内存里的状态切换（毫秒级），条件解除原地恢复（1~3 秒）。
         */
        if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(this)) {
            // ── 用户总开关：真停（用户 2026-10-28 定案「关直接停后台所有动作」）──
            // ★ 3.21.74：onCreate 早退的空壳实例已经打过「直接收工」那条（60s 限频），
            //   这里再打一次就变成"限频白做"—— 一秒一轮照样刷屏。
            if (!pausedAtCreate) {
                log("⏸ 后台采集总开关关闭 → 本次拉起（${intent?.action ?: "默认"}）直接退出，不启动任何循环")
            }
            // ★ 3.20.63：这次如果是「WiFi 信号复核」闹钟把我们叫起来的，说明还在停扫
            //   （信号还没掉出门槛 / 或者用户总开关还关着）⇒ 重排下一颗，别让复核链断掉。
            //   ⚠ 必须在 stopSelf 之前排：stopSelf 之后进程可能随时被收走。
            if (intent?.action == ACTION_AUTO_RECHECK) {
                try { com.qinl.car.pub.AutoPause.scheduleWifiRecheck(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3451", swE) }
            }
            try {
                startForeground(
                    NOTIFICATION_ID, buildNotification(notificationText()),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } catch (_: Throwable) {
                try { startForeground(NOTIFICATION_ID, buildNotification(notificationText())) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3459", swE) }
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (com.qinl.car.pub.wui.BleRuntime.bgPaused(this)) {
            // ── 自动停采（WiFi / 定时 / 充电）：服务常驻、采集休眠 ──
            val why = autoPauseWhy()
            log("⏸ 自动停采生效（$why）→ 服务常驻、采集休眠（条件解除后 1~3 秒恢复，不再冷启动）")
            if (intent?.action == ACTION_AUTO_RECHECK) {
                try { com.qinl.car.pub.AutoPause.scheduleWifiRecheck(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3469", swE) }
            }
            try {
                startForeground(
                    NOTIFICATION_ID, buildNotification(notificationText()),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } catch (_: Throwable) {
                try { startForeground(NOTIFICATION_ID, buildNotification(notificationText())) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3477", swE) }
            }
            isRunning = true
            enterIdleMode(why)
            // ★ 3.21.23：休眠分支直接 return，正常流程那条"主 + 远期兜底"不会执行 ⇒ 这里补一条兜底，
            //   否则休眠期间主心跳链一断就彻底静默（休眠态本来就没有托管扫描帮忙拉起了）。
            try { ServiceWatchdogReceiver.scheduleBackup(this, HEARTBEAT_IDLE_MS * 3) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3483", swE) }
            // ★ 3.21.22：**必须是 START_STICKY** —— 休眠态也要求系统在内存回收后把我们重建
            //   （重建后 onStartCommand 再读一次 bgPaused，自然回到休眠，行为闭合）。
            return START_STICKY
        }
        /* ★★★ 3.26.81（QL-20261126-002：`保持 2124s｜未认证掉线` / 另一包 1902s）：
           认证卡死的**绝对时长兜底**。

           三道 Handler 看门狗（建连 32s / 未进 LIVE 5s / 认证 2.5s）在息屏 + 进程被冻时
           一个都不会执行；醒来后链路仍停在 CONNECTING，没有任何判据再检查它 ⇒ 现场连接
           挂了 31~35 分钟，期间 0x23/0x32/0x36 全部写不出去，人走了也不锁车。

           落点选心跳（AlarmManager → onStartCommand，3 分钟一次）：系统投递，进程冻醒后
           必定补跑，不依赖任何 Handler 长延时。
           **不需要「车在附近」这个前提**：正常盲连最长一档 120s + 建连预算 32s ≈ 152s，
           4 分钟还停在 CONNECTING ⇒ 一定不是正常节奏（Handler 卡了 / 链路挂了）；
           重建成本与盲连阶梯同级，只重建 GATT，不碰锁位 / 车况 / 微动任何判定。 */
        try {
            val stuckMs = com.qinl.car.pub.bluetooth.BleDirectSession.stuckPhaseMs()
            if (stuckMs >= STUCK_ABSOLUTE_MS) {
                val advAgo = if (lastAdvHitAt > 0L) System.currentTimeMillis() - lastAdvHitAt else -1L
                val r = com.qinl.car.pub.bluetooth.BleDirectSession.forceRebuildIfStuck(STUCK_ABSOLUTE_MS)
                if (r.isNotEmpty()) {
                    log("直连卡死兜底：$r（最近广播 " +
                        (if (advAgo >= 0L) "${advAgo / 1000}s 前" else "无记录") + "）→ 已强制重建")
                    /* ★★★ 3.26.169（QL-20261207-004 治本）：连续 2 次强制重建后仍卡死
                       （期间从未进过 LIVE）⇒ 同进程怎么重建客户端都救不回来，是服务实例级
                       状态污染（diag 实锤：重建 1451 次无效，服务 onDestroy/onCreate 一轮
                       第一次 connectGatt 就成功）⇒ 服务自杀重建：先 startService 排队
                       （stopSelf 后系统处理 pending start → onCreate 重建），再 stopSelf。
                       只发生在失败恢复路径，正常连接/解锁节拍一个字没动。 */
                    if (com.qinl.car.pub.bluetooth.BleDirectSession.stuckRebuildCount >= STUCK_SELFDESTRUCT_AFTER) {
                        com.qinl.car.pub.bluetooth.BleDirectSession.resetStuckRebuildCount()
                        log("直连卡死：连续 $STUCK_SELFDESTRUCT_AFTER 次强制重建仍卡死 → 服务自杀重建（实例级状态污染兜底）")
                        try {
                            startService(
                                android.content.Intent(this, BleScanService::class.java)
                                    .setAction(ServiceWatchdogReceiver.ACTION_HEARTBEAT)
                            )
                            stopSelf()
                            return START_STICKY
                        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3524", swE) }
                    }
                }
            }
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3528", swE) }

        // ★ 3.16.x 耗电修复（心跳自适应）：本轮是否为「健康心跳」的两个证据位。
        //   hbServiceWasAlive = 心跳到达时服务本来就在跑（false = 本轮是闹钟拉起来的）；
        //   scanWasAliveBeforeHeal = ensureScanAlive 之前扫描协程还活着（false = 本轮做了自愈）。
        var hbServiceWasAlive = false
        var scanWasAliveBeforeHeal = true
        // ★ 3.15.17（#228）：原「停止告警」action 分支（ACTION_STOP_LOCK_ALARM → stopLockAlarm）
        //   随「锁车告警」整条链路删除。
        // ★★★ 3.14.197：通知栏「不再提醒」—— 静音保活提醒 7 天，然后把通知刷成新样子。
        //   ⚠ 放在权限检查**之前**：用户点了这个按钮却因为缺权限被 stopSelf，
        //     会看起来"点了没反应"（而它其实已经落盘了）—— 那是最让人恼火的一种反馈。
        if (intent?.action == ACTION_KEEPALIVE_MUTE) {
            KeepAliveHelper.muteKeepAlive(this)
            log("保活提醒已静音 7 天（用户在通知栏点了「不再提醒」）")
            try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3543", swE) }
            return START_STICKY
        }
        /* ★ 3.24.19：临时下车通知栏的「结束」按钮。
           ⚠ 先 goForeground 再收尾：服务可能已被系统杀掉、这是 PendingIntent 重新拉起，
             不挂前台就 return 会触发 ForegroundServiceDidNotStartInTimeException。 */
        if (intent?.action == ACTION_TEMP_AWAY_END) {
            try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3550", swE) }
            val done = try {
                com.qinl.car.pub.InCarProbe.cancelTempAway("通知栏「结束」")
            } catch (_: Throwable) { false }
            /* ★ 3.26.115：窗口已经不在（进程被杀后点旧通知）也要把残留通知撤掉，
               否则点「结束」只打一行日志、通知还挂着，看起来"点了没反应"。 */
            if (!done) {
                try { com.qinl.car.pub.TempAwayNotify.dismiss(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3557", swE) }
            }
            log(if (done) "临时下车已在通知栏结束" else "通知栏「结束」：临时下车本来就没开")
            return START_STICKY
        }
        // ★★★ 3.15.88：切「媒体形态」开关后由 [requestNotifyRefresh] 补的这条 ——
        //   只刷通知（buildNotification 内部会按新开关删旧建新渠道），不做其它任何事。
        if (intent?.action == ACTION_NOTIFY_REFRESH) {
            try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3565", swE) }
            return START_STICKY
        }
        // ★ 3.20.51（用户）：通知栏「隐藏 / 显示」按钮 —— 翻转精简模式、立刻重刷。
        if (intent?.action == ACTION_NOTIFY_HIDE) {
            val now = !notifyHidden()
            setNotifyHidden(now)
            log("通知栏点了「${if (now) "隐藏" else "显示"}」→ 精简模式 ${if (now) "开" else "关"}")
            try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3573", swE) }
            return START_STICKY
        }
        // ★★★ 3.14.174（用户：「后台保活不住，华为用户居多」）：**记下"这次是被谁拉起来的"**。
        //
        //   放在**最早处**（权限检查之前）：连"缺权限导致拉起失败"这种也要留下痕迹。
        //   ⚠ 只落盘、**不打日志** —— 心跳闹钟每 60s 就来一次，在这里打日志等于往
        //     500 行的窗口里灌噪音（3.14.168 刚把日志噪声从 42% 降下来，不能又加回去）。
        //     界面「保活体检」直接读这个落盘值。
        try {
            val why = when (intent?.action) {
                ACTION_OFFLOAD_SCAN -> "托管扫描唤醒（蓝牙芯片命中）"
                ServiceWatchdogReceiver.ACTION_HEARTBEAT -> "心跳闹钟（固定 60s，3.16.79 起不再自适应拉长）"
                ServiceWatchdogReceiver.ACTION_LADDER -> "阶梯重试（15/60/180s）"
                null -> "Activity 或系统重启（无 action）"
                else -> intent.action.toString()
            }
            lastStartReason = why
            getSharedPreferences(RUNTIME_PREFS, MODE_PRIVATE)
                .edit().putString(KEY_LAST_START_REASON, why).apply()
            // ★★★ 3.16.71（用户「通知栏有时候会显示后台没有保住」）：**给本次重建定性**。
            //   只有下面三条 action 才可能由**系统在后台**发出 —— 它们到达即说明进程
            //   真的被清过、我们又自己爬回来了，这才是「保活没做到位」的真凭据。
            //   用户点开 App（无 action）/ 开机自启（BOOT 广播先起服务，action 也可能是 null）/
            //   覆盖安装 都**不算**，否则正常用户会被误报（旧口径就是这么误报的）。
            val killedBySystem = intent?.action == ACTION_OFFLOAD_SCAN ||
                intent?.action == ServiceWatchdogReceiver.ACTION_HEARTBEAT ||
                intent?.action == ServiceWatchdogReceiver.ACTION_LADDER
            KeepAliveHelper.markLaunchKind(this, killedBySystem)
        } catch (_: Throwable) {
        }
        // ★★★ 3.14.152（修「打开几秒就闪退」）：**缺权限就当场收工，绝不尝试进前台**。
        //   证据（用户 unbound-anon0001 / 20261007.log，App 3.14.151）：
        //     08:57:48 服务创建（第 1 次）→ ✗ 缺蓝牙权限 → 进前台失败（FGS 权限校验）
        //       → 服务被回收 → 排 2 秒自动复活 → 第 2 次 …… 第 4 次，48 秒里一直在连轴转。
        //   危害不止刷日志：
        //     · 每一轮都要走 startForegroundService；只要有一轮没能在 5 秒内进前台，
        //       系统就抛 "did not start in time" 把进程打死 ⇒ 用户看到的「打开几秒自己闪退」；
        //     · 2 秒一轮的闹钟会不停唤醒进程，白耗电。
        //   现在：缺权限 → 记一条可执行的指引 → stopSelf，并且 onDestroy 那边也不再排自愈
        //   （见那里的同款判断）。
        //   ⚠ 3.15.89 修正旧结论：「stopSelf 就踩不到 5 秒契约」是错的 —— 只要服务是被
        //   startForegroundService 拉起的，即便立刻 stopSelf，只要没调过 startForeground，
        //   系统照样抛 ForegroundServiceDidNotStartInTimeException 打死进程（用户日志
        //   unbound-... / 20261013 实证）。所以下方 stopSelf 前必须先补一次
        //   startForeground 满足契约。
        //   ⚠ 权限属于"等人去授权"的状态，重试没有意义 —— 所以这里**不做任何退避/重试**。
        if (!hasPermissions(this)) {
            log("✗ 缺少蓝牙权限，服务无法启动 —— 请到「系统设置 → 应用 → BYD 控车 → 权限」里允许「附近的设备」（授权后重开 App 即可；本次不再自动重试）")
            // ★★★ 3.15.89（修 FGS 崩溃）：stopSelf 之前必须先满足前台契约——
            //   startForegroundService 拉起的服务若在 5 秒内没调 startForeground，系统会抛
            //   ForegroundServiceDidNotStartInTimeException 打死进程（用户「打开几秒闪退」）。
            //   缺 BLUETOOTH_CONNECT 时带 connectedDevice 类型会抛 SecurityException，降级
            //   为不带类型版本；都失败就吞掉（能救多少救多少，至少不因异常中断 stopSelf）。
            try {
                startForeground(
                    NOTIFICATION_ID, buildNotification(notificationText()),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } catch (_: Throwable) {
                try { startForeground(NOTIFICATION_ID, buildNotification(notificationText())) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3633", swE) }
            }
            stopSelf()
            // ★★★ 3.16.79（用户 2026-10-21「后台保护不稳定，没有之前的稳定」）：
            //   **权限被系统撤掉后不能永久等死。** Android 11+ 有「未使用应用自动撤销权限」，
            //   BLUETOOTH_SCAN / CONNECT（附近的设备）一旦被撤，原来这里是三条路同时堵死：
            //     ① 本方法 stopSelf + START_NOT_STICKY；
            //     ② onDestroy 里同款 hasPermissions 判断 ⇒ 不排自愈；
            //     ③ QinlApp 进程创建补拉同样要权限 ⇒ 不拉。
            //   ⇒ 只能等用户自己打开 App 重新授权。几天没开 App 之后最容易命中，
            //     体感就是"后台彻底死了、拉不起来"。
            //   补一条 30 分钟后的探针：用户去授权了但没开 App，也能自动恢复。
            //   频率 30min 是刻意的 —— 缺权限时重试本身没有收益，绝不能回到
            //   3.14.152 之前那种 2 秒一轮、把进程反复打死又唤醒的自杀循环。
            try { ServiceWatchdogReceiver.schedule(this, PERMISSION_RETRY_MS) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3647", swE) }
            return START_NOT_STICKY
        }
        // ★★★ 3.16.x（用户定案「托管扫描」）：托管扫描由**系统按芯片命中**拉起服务 ——
        //   能走到这里就是「熄屏/进程不在时，托管通道真的把我们从系统拽起来」的实证。
        if (intent?.action == ACTION_OFFLOAD_SCAN) {
            log("★[托管扫描] 系统按蓝牙芯片命中唤醒服务（屏=${if (isScreenOn()) "亮" else "灭"}）")
            try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3654", swE) }
        }
        // ★★★ 3.14.149：心跳 / 看门狗闹钟到达（由 ServiceWatchdogReceiver 排）——
        //   服务是**被系统从闹钟拉起来**的，这条日志是「自愈真的生效了」的直接证据。
        if (intent?.action == ServiceWatchdogReceiver.ACTION_HEARTBEAT ||
            intent?.action == ServiceWatchdogReceiver.ACTION_LADDER
        ) {
            // ★ 3.16.x 心跳自适应：进入本分支时 isRunning 仍为 false ⇒ 这轮心跳
            //   真的是「拉起」（不健康）；服务本来活着 = 健康候选。
            hbServiceWasAlive = isRunning
            log("★[自愈] 看门狗闹钟拉起成功 → 服务已恢复（屏=${if (isScreenOn()) "亮" else "灭"}）")
            try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3665", swE) }
            /* ★ 3.26.65：服务被闹钟拉起来时，信标扫描可能还停在「bgScanning=true 但零投递」
               的僵尸态（10:20:15 拉起后 10:20:51 心跳仍是 0 帧）。亮屏 = 人在手机边，
               顺手按“最后收帧年龄”重建一次；熄屏不碰，交给 90 秒看门狗。 */
            if (isScreenOn()) {
                try { com.qinl.car.pub.InCarProbe.onAppForeground("看门狗拉起服务") } catch (swE: Throwable) { AppLog.swallow("ble.scan:3670", swE) }
            }
        }
        // ★★★ 3.14.155：这里原来还有一段「val ok = hasPermissions() → 缺权限就停」的**重复**判断
        //   （151 的老写法），现已被开头的同款前置检查（3.14.152）完整覆盖，删掉 ——
        //   同一件事只留一个出口，否则两份判断将来必然分叉。
        //   走到这里 `hasPermissions` 必然为真（缺权限在上面就 return 了）。
        try {
            // ★ 3.14.31：不再写死/不再取裸状态词 —— 统一走实时仪表盘文本。
            //   （这两个调用点就是「通知一直显示未知」被反复重置的地方：
            //    :guard 每分钟触发一次 onStartCommand，每次都会走到这里。）
            // ★ 3.14.44：改走 goForeground()，顺手把 foregroundServiceType 显式声明上。
            goForeground(notificationText())
        } catch (e: Throwable) {
            log("后台蓝牙服务没能进前台：" + (e.message ?: e.javaClass.simpleName))
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        /* ★ 3.26.70：媒体蓝牙链路（A2DP/HFP 连接态探测）整条删除。
           车内外 / 熄火 / 在车边全部由蓝牙车况帧（0x23 门位·刹车·电源）与信标判定承担。 */
        /* ★★★ 3.22.18：车内判定测试探针也在这里 init（幂等）。
         *
         *   为什么必须在**服务启动时**读一次落盘参数：用户打开测试页的总开关后，
         *   参数落在 SharedPreferences；若之后 App 被系统回收、由前台服务独自拉起，
         *   而测试页再也没打开过 —— 不 init 的话 `enabled` 永远是字段初始值 false，
         *   抑制口静默失效。这正是"代码改了、用户那儿还是老样子"的经典死法。 */
        try { com.qinl.car.pub.InCarProbe.init(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3697", swE) }
        /* ★★★ 3.26.133：每日自动签到。心跳每 60s 一拍，这里只比一个日期字符串（不联网、
           不建闹钟、不额外耗电）；今天没签且账户可用才真正发一次请求，失败 10 分钟后重试。 */
        try { com.qinl.car.pub.sign.SignInClient.tick(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3700", swE) }
        /* ★★★ 3.26.141+：后台定时取车况落盘（桌面卡片时间不再停在旧值）。
           逻辑全在独立的 BriefAutoSync.kt；心跳每拍调一下，内部按 15 分钟节流，
           无卡片 / 无凭据 / 上一趟没回来都会静默跳过，零额外负担。 */
        try { com.qinl.car.pub.BriefAutoSync.onHeartbeatTick(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3701", swE) }
        /* ★★★ 3.23.53：车内/车外状态机（磁力手势分流用）。同样是幂等 init + 落盘恢复 ——
           用户装完 App 重启、服务被系统单独拉起时，状态不能回到"未知"，
           否则车内碰磁铁会被当成解锁，把坐在车里的人锁在外面。 */
        try { com.qinl.car.pub.CabinPresence.init(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3704", swE) }
        scanWasAliveBeforeHeal = scanJob?.isActive == true
        // ★★★ 3.21.22：走到这里 = 采集应当正常工作。
        //   若上一轮处于休眠态（条件解除 / 用户下发 ACTION_IDLE_OFF），**先原地唤醒**：
        //   恢复判定协程 + 立刻主动连接 + 认证。这是「秒级恢复」的唯一入口 ——
        //   全程不重建服务、不重建通知渠道、不重连 MQTT，1~3 秒内完成建连与认证。
        if (idleMode) {
            exitIdleMode(intent?.getStringExtra("why") ?: "条件解除")
        }
        // ★ 3.14.30：改用幂等的 ensureScanAlive() —— 服务被系统反复拉起时
        //   绝不能因为"已经启动过"就跳过扫描（那正是「保活了但不搜蓝牙」的样子）。
        ensureScanAlive()
        // ★★★ 3.14.149（**恢复 3.14.125 被删掉的原设计**）：服务每活着一次就**续排一次心跳闹钟**。
        //   由系统按「指向 Service 的 PendingIntent」拉起前台服务
        //   （getForegroundService，Android 12+ 官方豁免路径）——
        //   这就是「被杀 → 到点拉回」整条链的每一环；链断一次，下次被杀就真回不来了。
        //   ⚠ 服务已在跑时 startForegroundService 是幂等的，多排几次无害（只会多走一遍本方法）。
        // ★ 3.16.x 耗电修复：间隔自适应 —— 心跳轮健康（服务本来就活着 && 没做扫描自愈）
        //   连续 5 次拉长到 5 分钟，异常立即回 60s；非心跳轮沿用当前间隔、不评估。
        if (intent?.action == ServiceWatchdogReceiver.ACTION_HEARTBEAT ||
            intent?.action == ServiceWatchdogReceiver.ACTION_LADDER
        ) {
            noteHeartbeatHealth(hbServiceWasAlive && scanWasAliveBeforeHeal)
        }
        // ★★★ 3.21.22：**按状态选心跳档位**（旧版恒 60s，是 diag-203510 里最大的单项耗电）。
        //   服务活着的时候，这一下只是"自证还活着"；真正需要高频的是"服务被杀之后"，
        //   那条路由托管扫描（芯片侧，进程死了也投递）+ START_STICKY + 远期兜底一起扛。
        val nextGap = if (idleMode) HEARTBEAT_IDLE_MS else HEARTBEAT_ALIVE_MS
        try { ServiceWatchdogReceiver.schedule(this, nextGap) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3732", swE) }
        // ★★★ 3.16.79（用户「后台保护不稳定」）：**远期兜底心跳** —— 主心跳是"续排单链"，
        //   任何一环丢了以后就再没有下一次（ROM 清理闹钟 / 排闹钟抛异常 / 系统丢弃 PendingIntent）。
        //   多排一条 3 倍间隔、不同 requestCode 的独立闹钟，最坏情况也能自己爬回来。
        //   服务活着时它到点只是多跑一次自检，零副作用；已被杀时它就是第二根救命线。
        try { ServiceWatchdogReceiver.scheduleBackup(this, nextGap * 3) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3737", swE) }
        return START_STICKY
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ★★★ 3.21.22（用户 2026-11-04「秒级唤醒 + 降耗电」）：休眠态
    //
    // 只有两个动作：enterIdleMode（停采集，毫秒级）/ exitIdleMode（起采集 + 连 + 认证，1~3 秒）。
    // 两者都**不碰服务生命周期** —— 服务、通知、MQTT、凭据全部原样保留。
    //
    // 为什么这样能快：
    //   · 冷启动恢复 = startForegroundService → onCreate 全套（createNotificationChannel /
    //     CredentialManager.init / 恢复接近状态 / 读 bootCount …）→ onStartCommand
    //     → 起协程 → connectGatt → 服务发现 → 认证。每一步都有若干百毫秒，端到端 8~30 秒。
    //   · 原地唤醒 = 起协程（≈0ms）+ connectGatt（1~2s）+ 认证（1~2s）。
    // ══════════════════════════════════════════════════════════════════════════

    /** 当前这份停采是哪个条件触发的（只用于日志 / 通知，不影响判定）。 */
    private fun autoPauseWhy(): String = try {
        val rt = com.qinl.car.pub.wui.BleRuntime
        /* ★★★ 2026-12-07 补回 141 升级遗漏：围栏这条停采判据在
           AutoPause.active / bgPaused / stopReasonCode / BgRecheckReceiver 四处都补回了，
           唯独这里的「停采原因」展示漏了 —— 表现是围栏抑制生效、服务日志/通知却只写
           「自动停采」，用户看不出是围栏停的。与 stopReasonCode 同序：
           WiFi → 地理围栏 → 定时 → 充电，命中即停、同一次只报一条。 */
        when {
            rt.wifiPauseActive(this) -> "连着停采 WiFi（${rt.wifiVerdict}）"
            com.qinl.car.pub.GeoFence.suppresses(this) -> "离开地理围栏"
            rt.schedPauseActive(this) -> "处于停采时段"
            rt.chargePauseActive(this) -> "手机正在充电"
            else -> "自动停采"
        }
    } catch (_: Throwable) {
        "自动停采"
    }

    /**
     * 进入休眠：把「采集」全部停掉，服务与通知保留。
     *
     * 停的清单（每一项都是内存操作，整体毫秒级）：
     *   ① 判定协程 [scanJob]；
     *   ② 进程内扫描注册 [scanCallback]；
     *   ③ 直连会话 [BleDirectSession]（连接 + 认证 + RSSI 轮询 + 活性读表）；
     *   ④ 媒体蓝牙探测；
     *   ⑤ 扫描看门狗 [scanWatchdog]；
     *   ⑥ 息屏保活锁。
     *
     * **故意保留**的：
     *   · 前台服务 + 通知栏（这是 Android 上「不被随手杀掉」的唯一凭据）；
     *   · 托管扫描注册（芯片侧 LOW_POWER，进程被杀后仍由系统投递 —— 这是"被杀也能秒级回来"的唯一通道）；
     */
    private fun enterIdleMode(why: String) {
        svcIdle = true
        svcIdleReason = why
        if (idleMode) {
            // 已经在休眠：只更新原因 + 刷一次通知（条件从"充电"变"充电+WiFi"这类无意义变化不重复刷步骤）
            // ⚠ 心跳链必须在这里续上：onStartCommand 的休眠分支会直接 return，
            //   不续排的话"每分钟/每 5 分钟一次自检"这根线在第二次休眠请求处就断了。
            try { refreshNotification(force = true) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3789", swE) }
            try { ServiceWatchdogReceiver.schedule(this, HEARTBEAT_IDLE_MS) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3790", swE) }
            // ★ 3.21.54：休眠期秒级轮询必须一直续上（否则第二次休眠请求会把这条线弄断）
            startIdlePoll()
            return
        }
        val wasLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
        idleMode = true
        svcIdleSince = System.currentTimeMillis()
        // ① 判定协程
        try { scanJob?.cancel() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3799", swE) }
        scanJob = null
        // ② 进程内扫描
        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3802", swE) }
        scanRegistered = false
        continuous = false
        continuousIdle = false
        continuousSparse = false
        // ③ 直连（会一并停掉认证 / RSSI 轮询 / 活性读表）
        try { BleDirectSession.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3808", swE) }
        // ④ 扫描看门狗
        try { handler.removeCallbacks(scanWatchdog) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3810", swE) }
        // ⑤b 托管扫描：**休眠必须注销**。
        //   现场（diag-215929）它每 2 秒投一批（0.54Hz），既持续唤醒进程，又会把直连重新拉起来。
        //   「被杀也能秒级」的价值只在**采集中**成立；休眠期本来就要求安静，
        //   条件解除有静态充电广播 / 定时恢复闹钟 / 心跳三条独立通道，不靠托管扫描。
        try { stopOffloadScan(bluetoothAdapter) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3815", swE) }
        // ⑥ 息屏保活锁（休眠态不该再持有 CPU 锁）
        try { screenScanWakeLock?.release() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3817", swE) }
        screenScanWakeLock = null
        // ⑦ 传感器（运动 / 口袋遮挡）——
        //   停采期间这两个监听交给 [MotionWake] 接管（它只用硬件 Trigger，成本更低）；
        //   不停的话同一颗传感器会挂两份监听，既费电又会让 AutoPause 的武装白做。
        try { MotionGate.onMotion = null; MotionGate.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3822", swE) }
        try { PocketSense.onFlip = null; PocketSense.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3823", swE) }
        // 通知立刻改文案
        try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3825", swE) }
        log("⏸ 进入休眠（$why）｜已停：判定协程 / 进程内扫描 / 直连" + (if (wasLive) "（原 LIVE）" else "") +
            " / 媒体探测 / 看门狗 / 息屏保活锁；保留：前台服务 + 条件轮询（${IDLE_POLL_MS}ms）")
        try { ServiceWatchdogReceiver.schedule(this, HEARTBEAT_IDLE_MS) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3828", swE) }
        /* ★ 3.21.54 / 3.24.56 / 3.24.67：开启休眠期条件轮询。
           ⚠ 不持 CPU 锁（3.24.56）；周期 2 分钟（3.24.67，与 HEARTBEAT_IDLE_MS 同频）。
           条件解除的主通道是广播，这里只是「CPU 恰好醒着就顺手看一眼」的兜底。 */
        startIdlePoll()
    }

    /**
     * 退出休眠：恢复采集，**并且立刻主动连接 + 认证**（不等心跳、不等下一帧广播）。
     *
     * ⚠ 这里不 call [startScanning] 而走 [ensureScanAlive]：后者按"有没有绑定车机"决定
     *   起扫描还是只拉活协程，与正常路径完全同构，不会在已绑定车机时白开一路广播扫描。
     */
    private fun exitIdleMode(why: String) {
        val idleMs = if (svcIdleSince > 0L) System.currentTimeMillis() - svcIdleSince else 0L
        /* ★★★ 3.22.22：这是一次**计划内**的恢复（停采条件解除 / 用户手动启动采集）。
           记下时刻 ⇒ 紧接着出现的空窗不按「非计划长空窗」处理，归位直通照旧可用。 */
        resumedFromIdleAt = System.currentTimeMillis()
        // ★ 3.23.6：充电停采的恢复单独标记 —— 它不享受"归位直通解锁"
        // ★ 审查报告2-1（3.26.207）：只看**解除**why 会漏 —— 拔线广播被 ROM 吞掉后，
        //   实际解除走的是「电池广播复核 / 休眠期轮询 / 周期自检 / 亮屏 / 复核解除…」
        //   这些不含"充"字的路径 → chargeResumeAt 不打 → 恢复首帧被当「走近」误解锁。
        //   进休眠原因 svcIdleReason（enterIdleMode 存的「手机正在充电」等）此刻还没清，
        //   两个来源任一命中都按充电恢复处理。
        if (why.contains("充") || svcIdleReason.contains("充")) {
            chargeResumeAt = System.currentTimeMillis()
            log("🔌 充电停采恢复 → 本次首帧只做状态归位，不按「走近」解锁（人本来就在车边）")
        }
        idleMode = false
        svcIdle = false
        svcIdleSince = 0L
        svcIdleReason = ""
        // ★ 3.21.54：停掉秒级轮询、放掉休眠唤醒锁（恢复采集后由息屏保活锁接管）
        stopIdlePoll()
        // 看门狗重新武装（enterIdleMode 里被摘掉了）
        try {
            handler.removeCallbacks(scanWatchdog)
            handler.postDelayed(scanWatchdog, SCAN_WATCHDOG_MS)
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3861", swE) }
        // 判定协程 + 扫描
        try { ensureScanAlive() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3863", swE) }
        // 托管扫描重新挂回（休眠时注销掉了；已注册则系统回 ALREADY_STARTED，幂等）
        try { bluetoothAdapter?.let { ensureOffloadScan(it) } } catch (swE: Throwable) { AppLog.swallow("ble.scan:3865", swE) }
        // ★ 立刻主动连接（3.21.20 起 autoConnect=false，connectGatt 当场发 LE_Create_Connection，
        //   1~2 秒必有结果；连上即服务发现 → 认证，再 1~2 秒）
        try { BleDirectSession.ensureStarted(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3868", swE) }
        // 传感器重新挂回（休眠时交出去的）
        try {
            MotionGate.onMotion = { w -> onMotionWake(w) }
            MotionGate.ensureStarted(this)
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3873", swE) }
        try {
            PocketSense.onFlip = { inPocket -> handler.post { onPocketFlip(inPocket) } }
            PocketSense.ensureStarted(this)
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:3877", swE) }
        try { goForeground(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3878", swE) }
        log("▶ 退出休眠（$why，休眠 ${idleMs / 1000}s）→ 已恢复采集 + 立即发起主动连接与认证")
        try { ServiceWatchdogReceiver.schedule(this, HEARTBEAT_ALIVE_MS) } catch (swE: Throwable) { AppLog.swallow("ble.scan:3880", swE) }
    }

    /**
     * ★★ 3.14.30：**扫描自愈**。
     *
     * 用户报「划掉后台后保活了，但不搜索蓝牙、不发送任何东西」——
     * 那种状态就是「服务实例还在，但扫描协程早就没了」。
     * 任何"服务还活着"的信号（onStartCommand / onTaskRemoved / 心跳）都该顺手调它一次，
     * 而不是只做启动时的动作。
     */
    private fun ensureScanAlive() {
        /* ★ 3.23.28：顺手看护信标常驻扫描（幂等）。信标判据是独立的一条 BLE 注册，
           本类这里只负责"定期叫它自检一次"，具体起停仍全在 InCarProbe 内决定。 */
        try { com.qinl.car.pub.InCarProbe.syncBeaconScan() } catch (swE: Throwable) { AppLog.swallow("ble.scan:3894", swE) }
        /* ★★★ 3.16.44（用户「按用户体验优先级修复」#3）：**常连模式下不再做 stall 重建**。
           判据：SCAN_STALL_MS=10s 无任何扫描回调 ⇒ 「疑似被系统停掉」→ 强制重建。
           但常连模式的判定源 = GATT 探针的**连接态 RSSI**，广播扫描本来就不该有回调
           ⇒ diag-20261018-164035（荣耀 ELP-AN00）实测：**每 10 秒必打一条**「扫描器疑似
           被系统停掉 → 强制重建扫描」并切 LOW_LATENCY 持续扫描 —— 纯空转、白耗电，
           还与控车的 GATT 连接抢射频（探针每 ~24s 被 status=8 踢一次，与重建时刻相关）。
           现改：已绑定车机（判定源＝直连）时只做「协程死了拉活」，stall / warmup / 注册失败三类重建全跳过。
           直连自己的断开重连有独立机制（日志可见 ✗断开 → ✓已连接 2s），不依赖这里。

           ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：判据从**模式**改成
             **有没有绑定车机** —— 原来读 `alwaysConnected()`（恒 true）⇒ 未绑定车机的用户
             也被当成「有直连、不用扫」，扫描真卡死时只拉活协程、永不重建 ⇒ **认车阶段卡死**。
             现在：绑定了 ⇒ 只拉活（扫描本来就已停掉）；没绑定 ⇒ 保留完整的扫描自愈
             （未绑定阶段广播扫描是唯一数据源）。 */
        val bound = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()
        } catch (_: Throwable) { false }
        // ★★★ 3.21.29：3.21.28 的「断开就常驻扫描」已整段回退，这里恢复「绑定即早退」。
        //   已绑定且没开保活 ⇒ 本来就不该有扫描在跑，绝不能让它去重建扫描
        //   （否则等于把拆掉的常驻扫描偷偷装回来，又变成「60 秒一次重建、每次烧一次配额」）。
        //   只保证判定协程活着；扫描的事由主循环按 keepAliveLowScan 决定。
        if (bound) {
            if (scanJob?.isActive != true) {
                log("判定协程不在运行 → 重新启动（已绑定+纯直连：仅拉活，不做 stall 重建、不碰扫描）")
                startScanning()
            }
            return
        }
        if (scanJob?.isActive != true) {
            log("扫描协程不在运行 → 重新启动扫描")
            startScanning()
            return
        }
        // ★★★ 3.15.92（纯广播模式）：删掉「已绑跳过」「连接态跳过」两条 return ——
        //   扫描现在是已绑用户**唯一**的判定数据源，被系统静默掐掉 = 判定断流 = 误判失联锁车，
        //   所以下面的 stall/warmup 重建规则必须对已绑用户同样生效。
        //   车不在附近时长时间无回调是常态 —— 既有护栏照旧兜底：重建节流 + warmup 上限 +
        //   不会无限重建刷日志。
        // ★★ 3.14.30：协程活着 ≠ 扫描器在工作 —— 这是「保活了但不搜蓝牙」的第二种形态。
        //   scanJob 还在 while 循环里转，但系统已经把 BLE scanner 静默掐掉：
        //   回调彻底不来 → 判定链拿不到任何新数据 → 「不发送任何东西」。
        //   判据：距最后一次**任意**扫描回调超过 SCAN_STALL_MS。
        //   （车不在附近 + 带 MAC 过滤时也会长时间无回调，所以重建有节流，不会来回抖。）
        val now = System.currentTimeMillis()
        // ★★ 3.14.34：**注册失败要立刻重建**，不能等 SCAN_STALL_MS 的 120 秒 ——
        //   系统拒绝注册时一条回调都不会来，120 秒空窗里通知还写着「等待车机」，
        //   看起来像"车不在附近"。重建注册本身能解决多数成因（注册超限 / 蓝牙栈内部错误）。
        if (lastScanFailCode != 0 && now - lastScanFailAt <= SCAN_FAIL_GRACE_MS &&
            now - lastScanRebuildAt >= SCAN_REBUILD_MIN_GAP_MS) {
            lastScanRebuildAt = now
            log("扫描注册失败过（errorCode=$lastScanFailCode）→ 立即重建扫描注册")
            restartScanning()
            return
        }
        val base = if (lastAnyCbAt > 0L) lastAnyCbAt else if (lastScanStartAt > 0L) lastScanStartAt else now
        val idle = now - base
        // ★★★ 3.14.36：**开扫 SCAN_WARMUP_MS 内零回调 ⇒ 立刻重建**，不等 SCAN_STALL_MS 的 120 秒。
        //   用户 22:33 截图核对：进程重启后「已守护 41 秒 / 尚未扫到 / 41s 内无广播」——
        //   41 秒一条广播都没来。这不是「车不在附近」（附近一般总有别的 BLE 设备），
        //   典型是「startScan 返回成功但底层没投递」：进程刚重启、蓝牙栈还在重绑、
        //   或上一轮的 stopScan/startScan 贴太近被栈吞掉。
        //   30 秒的看门狗跑两轮才够 120 秒 —— 对「走到车边要解锁」来说等于白等两分钟。
        //   重建是幂等且无副作用的，提前做没有代价；最多连做 WARMUP_REBUILD_MAX 次，
        //   之后不再用这条规则（避免附近真没设备时无限重建、刷日志）。
        if (lastAnyCbAt <= 0L && lastScanStartAt > 0L &&
            warmupRebuildCount < WARMUP_REBUILD_MAX &&
            now - lastScanStartAt >= SCAN_WARMUP_MS &&
            now - lastScanRebuildAt >= SCAN_REBUILD_MIN_GAP_MS) {
            lastScanRebuildAt = now
            warmupRebuildCount++
            log("开扫 ${(now - lastScanStartAt) / 1000}s 仍未收到任何蓝牙广播" +
                "（第 $warmupRebuildCount/$WARMUP_REBUILD_MAX 次）→ 重建扫描注册")
            restartScanning()
            return
        }
        if (idle >= SCAN_STALL_MS && now - lastScanRebuildAt >= SCAN_STALL_MS) {
            lastScanRebuildAt = now
            log("扫描器疑似被系统停掉（${idle / 1000}s 无任何扫描回调）→ 强制重建扫描")
            restartScanning()
        }
    }

    /**
     * ★ 3.14.30：彻底重建扫描链路。
     *
     * 不是简单地重启协程 —— 还要 `stopScan(scanCallback)` 把底层扫描注册一并注销，
     * 否则重建出来的协程会复用一个已经被系统判死的 scanner 注册，照样收不到回调。
     */
    @SuppressLint("MissingPermission")
    private fun restartScanning() {
        // ★★★ 3.16.57-OFFLOAD（纯托管实验版）：没有进程内注册可重建 ——
        //   这里只做两件事：协程死了拉活、托管被撤销就补挂（幂等；注册还活着时
        //   startScan 会回 errorCode=1 ALREADY_STARTED，不会叠出第二份注册）。
        if (PURE_OFFLOAD && !pureOffloadFallenBack) {
            log("纯托管模式：跳过进程内扫描重建（只校验托管注册 + 协程存活）")
            if (scanJob?.isActive != true) startScanning()
            bluetoothAdapter?.let { ensureOffloadScan(it) }
            return
        }
        // ★★★ 3.16.x（用户定案「配额优先给托管」）：**预算不够就绝不动现有扫描**。
        //   旧顺序是「先 stopScan → 300ms 后 startScan」，而 startScan 可能被预算器挡下 ⇒
        //   旧扫描已停、新扫描没起，lastAnyCbAt 又被清 0 ⇒ 10s 后 stall 判定再次成立
        //   ⇒ 再重建 ⇒ **停摆震荡**（这正是「30 秒内反复重建」的自激回路）。
        //   配额不够时保留现状：进度差一点，总好过彻底空窗。
        if (!scanStartBudgetOk()) {
            val offloadAlive = offloadRegistered && lastAdvHitAt > 0L &&
                System.currentTimeMillis() - lastAdvHitAt < 60_000L
            log("⏸ 重建被配额器挡下（30s 内可用额度已满）→ 保留现有扫描不动" +
                (if (offloadAlive) "；托管通道仍在投递，判定链不断流" else ""))
            return
        }
        try { scanJob?.cancel() } catch (swE: Throwable) { AppLog.swallow("ble.scan:4006", swE) }
        scanJob = null
        continuous = false
        continuousIdle = false
        continuousSparse = false
        // ★ 3.14.35：重建期间把「注册有效」标记清掉 —— 否则通知会拿旧的 true
        //   骗我们说是「附近没广播」，而其实是这次注册根本没成功。
        scanRegistered = false
        // ★★★ 3.16.57（PLATE_0006 02:00:00:00:00:06 实锤）：**不再每次换新实例**。
        //   3.14.36 当年换新实例，是为了绕开「同一实例 stop/start 贴太近被栈吞」。
        //   代价现在暴露了：旧实例若 stopScan 没生效（异常被静默吞掉），会**永久占住**
        //   框架侧的扫描注册表（同应用上限约 5 个）；占满后 startScan 恒失败
        //   `errorCode=2 SCAN_FAILED_APPLICATION_REGISTRATION_FAILED`。
        //   该用户 10-14~10-15 共 12 次注册失败，且失败后连续出现
        //   `源=无｜RSSI=无｜状态=UNKNOWN｜连=否`（扫描零投递）—— 正是注册表被占满的表现，
        //   不是「车不在附近」。
        //   现在：**单实例复用**（startScan / stopScan 严格同一个对象），
        //   靠既有的 300ms 错峰避免「贴太近」，注销失败则重试一次。
        val old = scanCallback
        val stopped = try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(old)
            true
        } catch (t: Throwable) {
            log("⚠ stopScan 异常（${t.javaClass.simpleName}）→ 300ms 后重试注销（防注册表泄漏）")
            false
        }
        if (!stopped) {
            handler.postDelayed({
                try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(old) } catch (swE: Throwable) { AppLog.swallow("ble.scan:4034", swE) }
            }, 300L)
        }
        lastAnyCbAt = 0L
        // ★★★ 3.14.176：重建 = **一次全新的注册尝试** ⇒ 把上一次的失败码清掉。
        //   否则走「上次 onScanFailed(errorCode=2) → 重建其实成功、但附近没设备」这条路时，
        //   lastScanFailCode 会一直留着 2，5 秒后的结果判定就会把**成功**读成「仍未生效 ✗」。
        //   清掉不影响别的判断：真的又失败时 onScanFailed 会立刻重设这个值（见其实现）。
        lastScanFailCode = 0
        // ★ 3.14.136（路 1 验证）：重建时把**屏幕状态**一并记下 —— 这是判断
        //   「重建到底能不能在熄屏下把扫描救回来」的核心证据（以前只能靠猜）。
        log("重建扫描注册（屏=${if (isScreenOn()) "亮" else "灭"}）")
        // 5 秒后判定这次重建到底成没成 —— ★★★ 3.14.176 **换判据**（这是这条日志最大的坑）：
        //
        //   旧判据 `recovered = lastSeenAt >= rebuiltAt`（有没有收到**车机广播**）是错的：
        //   · 3.14.143 起判定源已经是 **GATT 连接态**，广播只是"重连发现器"；
        //   · 车机**不广播**恰恰是最常见的情况 —— 车不在附近、或探针已连着车机（连着就不广播）。
        //   实测（71 个用户 / 79 份日志）这条 ✗ 共 **249 次 / 36 个用户**，其中：
        //     96% 发生时探针「连=否」（车不在附近 = 正常状态）、53% 正在反复重连、45% 连探针进程都没有。
        //   ⇒ 这条 ✗ 几乎全在报「车不在附近」这个**正常状态**，把真问题淹掉了。
        //
        //   正确判据本文件里就有（见 [scanRegistered] 的注释）：
        //     · `scanRegistered == true` 却收不到 ⇒ **环境问题**（附近真没 BLE 广播）—— 不是重建失败；
        //     · 系统回报了注册失败（onScanFailed / lastScanFailCode != 0）⇒ **注册/权限问题** —— 这才是失败。
        //   ⇒ 现在**只在系统明确回报注册失败时才打 ✗**（并带 errorCode）；其余一律不打 ——
        //     重建这个动作本身已在上一条日志留痕，成功是预期结果，只记异常才不刷屏。
        //
        //   ⚠ 判据**故意只看 lastScanFailCode**，不看 scanRegistered：
        //     `scanRegistered == false` 的良性原因太多 —— 探针连着车机时本服务会**主动停扫**
        //     （3.14.143：连着就停，省电）、还没认车时走无过滤的低功耗窗口扫描、重建前刚清过。
        //     拿它判失败必然大面积误报。系统对「注册到底成没成」的权威回答只有 onScanFailed。
        handler.postDelayed({
            if (lastScanFailCode != 0) {
                log("重建结果（屏=${if (isScreenOn()) "亮" else "灭"}）：扫描注册仍未生效 ✗" +
                    "（errorCode=$lastScanFailCode）")
            }
        }, 5_000L)
        // 错开 300ms：蓝牙栈对「同一个扫描器刚 stop 就 start」很敏感。
        startScanning(delayMs = 300L)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // App 被从后台划掉：靠前台服务 + START_STICKY 保活，判定协程继续自愈。
        // ★ 3.16.70：文案改准确 —— 纯直连（已绑定 MAC）下扫描是**停的**，
        //   继续保持的是「直连常驻连接 + 判定协程」，不是扫描。
        log("App 已从后台划掉 → 蓝牙守护继续保持（纯直连常驻连接）")
        /* ★★★ 3.23.47：划掉这一刻是系统给的最后一个"还能跑"的机会 —— 立刻把最近 250 行落盘。
           很多机型（小米 HyperOS / 鸿蒙容器）连本回调都不派，那就是派到就赚到。 */
        try { DeathSnapshot.save(this, "被从最近任务划掉（onTaskRemoved）") } catch (swE: Throwable) { AppLog.swallow("ble.scan:4082", swE) }
        // ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP 保活状态」）：
        //   划掉后台这一刻**立刻**刷一次通知 —— 用户划完抬头看通知栏，
        //   那一刻的读数必须是最新的（默认 2 秒节流会让他看到划掉**之前**的旧状态）。
        //   ⚠ 实测部分 ROM（小米 HyperOS）划掉任务时连本回调都不派 ——
        //     那也没关系：心跳闹钟每 60 秒会走 onStartCommand，那边同样会刷新。
        try { refreshNotification(force = true) } catch (swE: Throwable) { AppLog.swallow("ble.scan:4088", swE) }
        try {
            // ★★★ 3.14.149（**恢复 3.14.125 删掉的原设计**）：划掉后台后把服务拉回来。
            //   这个闹钟是 AlarmManager → PendingIntent.getForegroundService **直指本服务**
            //   （Android 12+ 系统豁免路径），到点由系统替我们启动前台服务 ——
            //   这是划掉后台后唯一能真正复活服务的通道。
            //   ⚠ 实测部分 ROM（小米 HyperOS）划掉任务时**连 onTaskRemoved 都不派**，
            //     所以这条是"派到就赚到"；兜底还有 onDestroy 的 2s 闹钟 + Application 补拉。
            //   ★ 3.20.52（用户实测：划掉后断连几秒、通知退出几秒、运行时长归零）：
            //     首发从 5s 提到 1.2s —— 派到的机型上，断连空档直接从"几秒"压到 1~2 秒；
            //     不派的机型（进程直接被杀）不受影响，走 START_STICKY + 阶梯。
            ServiceWatchdogReceiver.schedule(this, 1200L)
            // ★★★ 3.20.76（用户 2026-11-01「划掉后台有时候拉不起来保活」）：
            //   额外排一条 setAlarmClock 即时复活（最抗 ROM 后台清理，见其注释），
            //   把划完那一下到服务拉回的断档压到 1~2 秒，且不再"有时候拉不起来"。
            ServiceWatchdogReceiver.scheduleRespawnNow(this, 1500L)
            // ★★★ 3.16.79（用户「后台保护不稳定，没有之前的稳定」）：
            //   原来这里**只排一次** 5s 闹钟 —— 那一次被 ROM 挡住 / 车机蓝牙栈还没就绪就再没有下文，
            //   表现就是"有时候划掉还能用、有时候彻底没反应"。现在补上 15/60/180s 三级阶梯
            //   （`scheduleLadder` 早就写好了，但此前**只有开机广播在用**，这条路径一直是裸的单发）。
            ServiceWatchdogReceiver.scheduleLadder(this)
        } catch (t: Throwable) {
            log("划掉后台后的自动恢复没能排上：" + FriendlyError.fromException(t))
        }
        super.onTaskRemoved(rootIntent)
    }

    /* ★★★ 3.26.79：临时下车的「云端车速核查」整条删除（见上方常量处的说明）。
       原来这里有一条 30 秒轮询：车速 ≥5 km/h 就取消临停。云端车速带残值 ⇒ 误取消。 */

    @SuppressLint("MissingPermission")
    private fun startScanning(delayMs: Long = 0L) {
        // ★ 3.16.91：这里判「扫描权限」而不是「服务权限」—— 未绑车 + 没给定位时，
        //   服务该活着（直连/通知/保活都在），只是开不了扫。给一条能照做的指引，
        //   别再写成笼统的"缺少蓝牙权限"（用户会以为是"附近的设备"没给）。
        if (!canScan(this)) {
            // ★ 3.21.61：12+ 缺的是「附近的设备」，11 及以下才是定位 —— 分版本给指引，别让人白找。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                log("缺少扫描权限（Android 12+ 只需要「附近的设备」）→ 本轮不开扫，服务继续运行；" +
                    "请到 系统设置 → 应用 → BYD 控车 → 权限 打开「附近的设备」")
            } else {
                log("缺少扫描权限（Android 11 及以下平台强制要求定位）→ 本轮不开扫，服务继续运行；" +
                    "请到 系统设置 → 应用 → BYD 控车 → 权限 打开「位置信息」")
            }
            return
        }
        // 幂等：服务被反复拉起时不叠出多条扫描协程
        if (scanJob?.isActive == true) {
            log("扫描已在运行，跳过重复启动")
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            log("蓝牙未开启")
            return
        }
        log("开始蓝牙钥匙监听守护")
        if (PURE_OFFLOAD) {
            log("★★ 纯托管实验版（3.16.57-OFFLOAD）：进程内扫描已关闭，判定输入 = 托管扫描" +
                "（芯片执行，LOW_POWER），亮屏息屏同一条路径。采样日志前缀 🛟 托管采样。")
        } else {
            log("★★ 纯直连版（3.16.70）：判定唯一数据源 = 直连会话的连接态 RSSI（readRemoteRssi）；" +
                "广播扫描只在**未绑定车机地址**时用于认车，已绑定后整条停掉。")
        }
        // ★★★ 3.15.33：未连接车机时用「低频发现扫」——扫 0.5s / 停 3s（见主循环）。
        log("判定协程已启动：纯直连（未绑定 → 先用广播扫描认车；已绑定 → 停扫，全走直连）")
        lastScanStartAt = System.currentTimeMillis()
        scanJob = CoroutineScope(Dispatchers.IO).launch {
            if (delayMs > 0L) delay(delayMs)
            while (isActive) {
                try {
                    // ★★★ 3.16.x（用户定案）：采样密度跟**信号档位**走（固定三档、内置死值）——
                    //   无连接 → 3s；解锁阈值往上（人已在车内）→ 1s；有信号到解锁阈值（车外走近）→ 0.2s。
                    //   不再看亮屏/息屏：车外走近这一段最需要抓准「平滑穿越」，无论屏幕开关都密采；
                    //   无连接 3s 本身已最省、车内 1s 亦省。诊断模式下三档同样适用。
                    // ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：
                    //   模式判断整段删除 —— 恒纯直连 ⇒ 已绑车机的判定节奏**固定 500ms**
                    //   （= BleDirectSession 的 readRemoteRssi 节奏）。
                    //   原来这里还有三档「按广播新鲜度分档（3s / 1s / 0.2s）」的分支，纯直连下
                    //   永远走不到（`alwaysConnected()` 恒 true），是死分支，一并删掉。
                    //   未绑定车机（认车阶段，走上面 mac.isEmpty() 分支）本来就不用这个值。
                    /* ★★★ 3.24.40（用户 2026-11-19「改一下吧」）：静止期把判定轮询放到 3 秒。
                       判据用上一轮写下的 [stillPausedAt]（≤10s 新鲜）：进入静止的那一轮
                       仍是 500ms，下一轮才放宽 —— 延迟 ≤1 秒，感知不到；一动/亮屏立刻回来。 */
                    val stillRound = stillPausedAt > 0L &&
                        System.currentTimeMillis() - stillPausedAt <= 10_000L
                    val roundMs = if (stillRound) ROUND_MS_STILL else ROUND_MS_CONN
                    // ★★★ 3.14.164：用户绑 / 解绑车机后，filter 与判定分支都得按新 MAC 走 ——
                    //   检测到「挂载代次」变化就先把当前扫描注销，下一轮自动按新状态重挂。
                    if (lastFilterEpoch != scanFilterEpoch) {
                        lastFilterEpoch = scanFilterEpoch
                        stopContinuousScan(adapter)
                        log("车机绑定已变更 → 重新挂载扫描（目标=" +
                            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").ifBlank { "未绑定" } + "）")
                    }
                    // 巡检钩子（SimSignals）：模拟器无真蓝牙广播，认车走不通 ——
                    //   sim.mac 非空时直接以它进"已绑车"分支，让 500ms 判定 tick 跑起来
                    //   （判定采样由 sim.rssi 注入；直连/扫描全部连不上是无妨的）。
                    val mac = run {
                        val simMac = SimSignals.mac()
                        if (simMac.isNotBlank()) simMac
                        else CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
                    }
                    if (mac.isEmpty()) {
                        // ★★★ 3.16.x（用户定案「删掉窗口扫」）：未认车不再走「扫 2s / 停 3s」的
                        //   低功耗窗口扫 —— 它每 5s 一轮 startScan，一家就把 4 次/30s 预算吃满，
                        //   把真正有用的重建全挡在门外；而「未认车」= 用户正站在车边配对，
                        //   恰恰是最不该按省电逻辑跑的阶段。
                        //   改为与已认车同构：常驻托管 + 常驻进程内（未认车时 inAppFilters() 返回
                        //   null ⇒ 全量扫，正好适合认车），整段生命周期只付 2 次配额。
                        // ★★★ 3.16.63（用户定案「纯进程扫描」）：托管扫描已摘除（理由见已认车分支）。
                        // ensureOffloadScan(adapter)
                        // ★ 3.16.57-OFFLOAD：纯托管实验版 —— 进程内扫描不挂（见 PURE_OFFLOAD）。
                        // ★ 3.16.58：纯托管自动降级后必须补挂回来。
                        if (!PURE_OFFLOAD || pureOffloadFallenBack) ensureContinuousScan(adapter, idle = true)
                        autoLearn()
                        delay(ROUND_MS_NOSIGNAL)
                    } else {
                        // 已知车机 MAC
                        // ★★★ 3.15.92（用户定案「只用扫描 去掉gatt」）：**纯广播持续扫**。
                        //   不再建 GATT 探针连接 —— 车机对未认证连接按 24s 定期清理（真机日志
                        //   实证：每 24s status=8 断一次），且连接期间车机不广播、会跟
                        //   / 官方 App / 手表钥匙抢「车机可见性」。纯扫描：
                        //     · 不 stop 的扫描 session 不受系统 startScan 5次/30s 配额限制；
                        //     · 真身命中即得 RSSI（判定源 = evaluateProximity 的 advFresh）。
                        // ★★★ 3.16.x（用户定案「配额优先给托管」）：**托管先挂、进程内后挂**。
                        //   两者共用同一个 App 级配额账本，谁先谁占坑 —— 旧顺序是进程内先跑，
                        //   预算紧张时托管（唯一熄屏/进程死亡仍存活的通道）反而注册不上。
                        // ★★★ 3.16.63（用户定案「纯进程扫描」）：**托管扫描已摘除** ——
                        //   实测依据（diag-20261020-192416）：88 批托管采样中「屏=亮」88 批、
                        //   「屏=灭」0 批 ⇒ 息屏后托管通道 100% 零投递，当判定主源是死路；
                        //   且它是**独立一次 startScan 注册**，白占系统 5次/30s 配额里的一格，
                        //   反过来挤压进程内扫描的重挂预算。
                        //   判定唯一数据源 = 进程内 ScanCallback（LOW_LATENCY）。
                        //   函数 ensureOffloadScan() 保留不删，将来要恢复只需放开本行 + PURE_OFFLOAD。
                        // ensureOffloadScan(adapter)
                        // ★★★ 3.16.64（用户定案「常连模式下不扫描」）：按探针「能不能连上」决定扫不扫 ——
                        //   连着 → 停扫（GATT 连着车机不广播，扫了也是零帧，白占配额 + 白抢射频）；
                        //   20s 主动断的 1~2s 空窗 → 什么都不做（300ms 起手重连，自己会回来）；
                        //   回不来 → 起广播扫描兜底。详见 GATT_SILENT_FALLBACK_SEC 那组常量。
                        /* ★★★ 3.16.70（用户 2026-10-21「改成纯直连模式。不给用户选择权利」）：
                           **MAC 已绑定 + 纯直连 ⇒ 广播扫描整条停掉。**
                           判定（连接态 readRemoteRssi，500ms 一个值）/ 控车（同一条已认证连接
                           直接写帧）/ 车况（0x04 帧）全部由 BleDirectSession 承担，扫描在这里
                           已经拿不到任何输入：
                             · 车机被连着时**不广播**（3.14.142 实测 3 分钟零帧）；
                             · 继续挂着只白吃 startScan 配额（系统 5 次/30s）、白抢射频，还会让
                               「扫描器疑似被系统停掉」的告警一直误报。
                           ⚠ 带 MAC 过滤的注册本来也无法 offload（见 3.14.137 注释），
                             熄屏后零投递 —— 留着它没有任何收益。
                           ⚠ 直连失败也**不回退扫描**：无样本时判定链走失联护栏（更保守），
                             比拿广播残影误判"人在车边"安全。
                           ★★ 3.16.72（用户「不用区分直连和公用了」）：原来这里还套了一层
                             `if (alwaysConnected())` + `else 起扫描` + `maybeRescanAfterGatt()`，
                             模式判断删掉后那两条分支永远走不到，一并清理 —— 现在无条件停扫。 */
                        // ★★★ 3.21.05：上一版（3.21.04）在这里加了「60s 无证据就保留扫描」，
                        //   已撤回 —— 服务器日志核实后没有任何证据支持它有效（版本对比显示
                        //   3.20.43/3.20.80/3.20.82 的未连接比例 44%/43%/46% 无差异），
                        //   却会实打实多一路常驻扫描耗电，还会和微动解锁抢射频。
                        // ★★★ 3.21.29：**3.21.28 的「断开就常驻扫描」已整段回退。**
                        //   现场证伪（diag-20261105-165721）：车机未连接时广播约 1 帧/分钟
                        //   （16:55:50 那分钟 68 帧里只有 1 帧是本车，-96），息屏后台还被系统
                        //   压到连续 6 分钟零回调。它既发现不了车，又一直吃 startScan 配额和射频。
                        //   ⇒ 已绑定就停扫，回到 3.21.27 的语义；保活开关仍可单独开一路喂活源。
                        /* ★★★ 3.23.98（用户 2026-11-16「红米 K50/K70、华为部分机型 息屏靠近不解锁」）：
                           **「已绑定」不再等于「停扫」—— 改成按直连活不活动态决定，并换成可 offload 的稀疏档。**

                           现场（27 个诊断包，Xiaomi 24117RK2CC）：息屏 30s 以上 connectGatt 成功率 6%，
                           5 分钟以上 **0/67**；但同一批包里的 3.14.x 注释有反向实证 ——
                           「19:01~19:03 息屏 2 分钟，靠近诊断每秒都在打，RSSI -38~-94」
                           ⇒ **息屏不是拿不到样本，是 3.16.70 把样本源整条停了，只剩一条永远连不上的直连。**

                           策略（三层，任一层活着都能判）：
                             · 直连 LIVE                → 不扫（车机被连着不广播，扫了纯耗电）；
                             · 直连挂了 + 15s 无本车帧 → 稀疏采样档（LOW_POWER，芯片 offload，息屏仍投递）；
                             · 用户/车机世代要求保活    → 也走稀疏采样档（比原 BALANCED 更可能在息屏下投递）。
                           为什么必须换 LOW_POWER 而不是继续 BALANCED：见 [scanSettingsOffload]。 */
                        val nowScan = System.currentTimeMillis()
                        /* ★★★ 3.24.05（用户 2026-11-17，用户反馈「小米 14 Ultra 息屏状态没采样」）：
                         *   现场（PLATE_0035 / 02:00:00:00:00:29 / Android 16）：
                         *   07:27:13 息屏后连续 **27 分钟**，1690 条靠近诊断里
                         *   `直连=CONNECTING/WAIT_RETRY 源=无`，屏灭区间 1626 条**没有一条帧率非 0**。
                         *   扫描漏斗那 27 分钟没打印，是因为它只在「命中本车」时才输出；
                         *   但它 07:54:30 打出的 `帧=39` 是从上次打印起累计的全部帧（含别车）
                         *   —— 27 分钟只累计到 39，而亮屏后 60 秒就有 38 帧别车 ⇒ **真的几乎零投递**。
                         *   **扫描注册还在（continuous=true、scanRegistered=true），但系统把回调整个掐了**。
                         *   直到 07:54:30 因「车机绑定已变更」重挂了一次，立刻恢复 39 帧/60s。
                         *   ⇒ 结论：息屏/省电策略会**静默停掉已注册的扫描**，而我们没有任何判据
                         *     能发现「注册着但零投递」——重建全靠绑定变更这种偶然事件。
                         *
                         *   现在补一条：**本次扫描注册之后连续 8 分钟一帧都没收到**
                         *   ⇒ 判定扫描已被系统静默停掉，主动 stop + 下一轮 ensure 重挂。
                         *
                         *   ★★★ 3.24.16（用户 2026-11-17，diag-20261117-191049 PLATE_0040）：
                         *   原条件还带 `lastAnyCbAt > 0L`（必须"曾经收到过帧"），理由是不想
                         *   在附近真空旷时白烧 startScan 配额。现场证明这个前提是**致命**的：
                         *     18:13:27 已认证链路掉线（RSSI -101）→ 之后 5 分钟 60+ 次盲连全灭，
                         *     到 18:18:19 才因「亮屏 + 步数」双触发连回来。
                         *   那 5 分钟里扫描**注册着、零投递**，而这条自愈一次都没触发 ——
                         *   因为**纯直连机型平时根本不扫广播，lastAnyCbAt 恒 0**，条件永远不成立。
                         *   于是"能发现系统掐扫描"的机制，在最需要它的机型上完全失明。
                         *
                         *   ⇒ 改成「**注册之后一帧都没收到**」（`lastAnyCbAt < scanRegAt`），
                         *     不再要求"曾经收到过"。重挂频率天然被 scanRegAt 限制在 8 分钟一次，
                         *     附近真没 BLE 时也就是每 8 分钟多一次 startScan，谈不上烧配额。
                         */
                        run {
                            if (continuous && scanRegAt > 0L &&
                                nowScan - scanRegAt > SCAN_ZERO_CB_REBUILD_MS &&
                                lastAnyCbAt < scanRegAt
                            ) {
                                AppLog.add(
                                    "⚠ 扫描已注册 ${(nowScan - scanRegAt) / 1000}s 且这期间零回调" +
                                        (if (lastAnyCbAt > 0L)
                                            "（上次回调在注册之前）"
                                        else "（本次进程从未收到任何 BLE 回调 —— 纯直连机型常见）") +
                                        "→ 判定为系统静默掐掉（常见于息屏/省电），强制重挂扫描"
                                )
                                stopContinuousScan(adapter)
                                scanRegAt = 0L
                            }
                        }
                        val directLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
                        /* ★★★ 3.24.20：**LIVE ≠ 真的在收数据**。
                           息屏后厂商把 GATT 回调冻住，连接对象还活着（phase=LIVE），
                           但 RSSI/notify 一个都不来 —— 原来只看 `directLive` 就停广播扫描，
                           于是「到车跟前零采样、亮屏才恢复」。现在多判一条：
                           LIVE 却 45 秒没有任何活证据 ⇒ 判假活 ⇒ 照样挂低频扫描。 */
                        val directQuiet = try { BleDirectSession.quietForMs() } catch (_: Throwable) { Long.MAX_VALUE }
                        val directStale = directLive && directQuiet > DIRECT_STALE_MS
                        val blindNoFrame = lastAdvHitAt <= 0L || nowScan - lastAdvHitAt > SPARSE_TRIGGER_MS
                        /* ★★★ 3.24.21（用户 2026-11-17：「能不能把这个选项改成 3.15 版本的扫描版本 /
                           用户开启了就让他用 3.15 的扫描逻辑，扫描到之后就用现在版本的直连模式」）：

                           旧语义（3.16.86 起）= 「稀疏采样的加强档」：开关只把 wantSparse 钉成恒真，
                           挂的仍是 LOW_POWER / 芯片 offload 那一档（≈4.5s 才一帧）。用户开了它，
                           息屏到车边照样要等好几秒才有第一帧 —— 那不是 3.15 的样子。

                           3.15 的样子（3.15.92「只用扫描 去掉 gatt」）：**进程内广播扫描一直挂着不 stop**，
                           车机广播一到就拿到 RSSI（LOW_LATENCY，帧密到几百毫秒一帧），
                           由 onScanResult 里的 `BleDirectSession.onCarDiscovered()` 直接催建连
                           —— 那条链 3.21.04 就接好了，扫到车 ⇒ 建 GATT ⇒ 直连接手控车/车况。

                           所以现在拆成两条互斥的路：
                             · 用户开关开（[legacyScanOn]）→ **3.15 档**：进程内 LOW_LATENCY 常驻，
                               不问直连死活（假 LIVE 也照样有样本）；扫到 → onCarDiscovered → 直连；
                             · 开关关（绝大多数用户）→ 维持 3.23.98 + 3.24.20 的稀疏采样：
                               只在「直连不 LIVE 或假 LIVE」且 15s 无本车帧时挂 LOW_POWER 那一档。
                           ⇒ `keepAliveLowScan`（含 BLE5 强制）只留给稀疏档，不再影响这一档的选择。 */
                        val legacyScan = legacyScanOn
                        /* ★★★ 3.24.39（用户 2026-11-19「运动判定停止 1 分钟后，不建立直连和扫描」）：
                           静止闸 —— 人已经 60 秒没动过（计步/显著运动都没来），且屏灭、也不是
                           "刚扫到车"的那几秒 ⇒ 停掉**进程内**广播扫描（直连那侧同闸，见
                           BleDirectSession.stillGateBlocked）。
                           ⚠ 三条豁免，任何一条成立都不停：
                             · 运动判据不可用（stillMs = -1：没传感器 / 本次进程还没收到过运动事件）
                               ⇒ 完全退回原行为（用户原话「没有运动判定的手机按正常来」）；
                             · 亮屏（用户正在看手机 / 可能马上点控车）；
                             · 30 秒内扫到过本车帧（车就在旁边，哪怕人是坐着不动）。 */
                        val stillMsNow = try {
                            com.qinl.car.pub.MotionGate.stillMs()
                        } catch (_: Throwable) { -1L }
                        val carFrameFresh = lastAdvHitAt > 0L && nowScan - lastAdvHitAt <= 30_000L
                        val stillStop = stillMsNow >= STILL_STOP_MS && !isScreenOn() && !carFrameFresh
                        stillPausedAt = if (stillStop) nowScan else 0L
                        val wantSparse = !legacyScan && sparseSampleEnabled &&
                            (keepAliveLowScan || ((!directLive || directStale) && blindNoFrame))
                        if (stillStop) {
                            if (continuous && nowScan - lastStillLogAt > 60_000L) {
                                lastStillLogAt = nowScan
                                log("😴 静止 ${stillMsNow / 1000}s（≥${STILL_STOP_MS / 1000}s）→ 停进程内扫描（3.24.39 省电；" +
                                    "托管扫描保留；一动/亮屏/扫到车即恢复）")
                            }
                            stopContinuousScan(adapter)
                        } else {
                        if (directStale && wantSparse && nowScan - lastStaleLogAt > 60_000L) {
                            lastStaleLogAt = nowScan
                            log(
                                "🫧 直连假 LIVE（phase=LIVE 但 ${(directQuiet / 1000).coerceAtLeast(0)}s 无 RSSI/notify）" +
                                    " → 判定为息屏后被系统冻住，补挂 LOW_POWER 扫描把样本源接回来"
                            )
                        }
                        if (legacyScan) {
                            // 3.15 档：常驻快档扫描。已在跑就是空操作（ensureContinuousScan 幂等）。
                            if (!continuous) {
                                if (nowScan - lastLegacyScanLogAt > 60_000L) {
                                    lastLegacyScanLogAt = nowScan
                                    val whyScan = try {
                                        if (AdvancedConfig.bool("keepalive.lowScan")) "保活开关开"
                                        else "连接加速开"
                                    } catch (_: Throwable) { "开关开" }
                                    log(
                                        "🅿 3.15 常驻扫描档（$whyScan）：进程内 LOW_LATENCY 一直扫，" +
                                            "扫到本车即催建直连（当前直连=" +
                                            (if (directLive) "LIVE" else "未连") + "）"
                                    )
                                }
                            }
                            ensureContinuousScan(adapter)
                        } else if (wantSparse) {
                            if (!continuous) {
                                // ★ 3.23.98：限频 60s —— 配额不足时 ensureContinuousScan 会静默返回，
                                //   若每 500ms 打一条，光这一条就能把日志窗口和 relay 一起打爆。
                                if (nowScan - lastSparseLogAt > 60_000L) {
                                    lastSparseLogAt = nowScan
                                    log(
                                        "🫧 稀疏采样：直连未建立且 " +
                                            (if (blindNoFrame && lastAdvHitAt > 0L)
                                                "已 ${(nowScan - lastAdvHitAt) / 1000}s 无本车帧"
                                            else if (blindNoFrame) "从未收到本车帧"
                                            else "BLE5 车机强制") +
                                            " → 起 LOW_POWER 广播采样（芯片执行，息屏仍投递）"
                                    )
                                }
                            }
                            ensureContinuousScan(adapter, sparse = true)
                        } else {
                            if (continuous) log("📴 直连已可用（或稀疏采样关闭）→ 停掉广播扫描")
                            stopContinuousScan(adapter)
                        }
                        }
                        /* ★★★ 3.24.10：**托管扫描搬进主循环**（幂等，注册还在就直接返回）。
                           diag-20261117-075526 复盘发现：它原来只在「蓝牙开关打开 / 退出休眠」
                           两处挂，平时全靠那两次偶然事件 —— 而 2432 行的注释却写着「从服务启动
                           一直挂到销毁」，与代码不符。结果「息屏下托管通道到底在不在」这件事
                           根本无从判断：27 分钟零帧时，分不清是托管挂了不投递、还是压根没挂。
                           现在每轮都过一遍：挂不上会记日志，挂着就一直保持。
                           ⚠ 必须放在 ensureContinuousScan 之后 —— 托管要抢专属配额名额，
                             先让进程内那一次把普通额度用掉，别互相挤。 */
                        try { ensureOffloadScan(adapter) } catch (swE: Throwable) { AppLog.swallow("ble.scan:4417", swE) }
                        // ★★★ 3.14.144：量出「本轮距上一轮过了多久」再睡。
                        //   被 Doze 冻结时这个值会飙到几十秒 → evaluateProximity 靠它认出
                        //   「这不是车走了，是我刚被冻醒」（见那里的失联护栏）。
                        val tickAt = System.currentTimeMillis()
                        val roundGapMs = if (lastTickAt > 0L) tickAt - lastTickAt else roundMs
                        lastTickAt = tickAt
                        delay(roundMs)
                        // ★★★ 3.16.x 事件驱动：判定统一投递到主线程（与 onScanResult 的 postJudge
                        //   串行 ⇒ rssiFilter 始终单线程访问）。本轮的职责退化为「失联判锁 +
                        //   状态推送 + 扫描自愈」；新帧的即时判定由扫描回调触发。
                        handler.post {
                            try { evaluateProximity(roundGapMs) } catch (swE: Throwable) { AppLog.swallow("ble.scan:4429", swE) }
                            // ★ 3.16.x 息屏保活：判定更新完 lastAdvHitAt 之后顺带维护 WakeLock
                            try { updateScreenKeepAlive() } catch (swE: Throwable) { AppLog.swallow("ble.scan:4431", swE) }
                            pushState()
                        }
                    }
                    // 扫描自愈：协程活着但扫描器被系统掐掉时重建
                    ensureScanAlive()
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    log("本轮扫描出错，已跳过并继续守护：" + FriendlyError.fromException(t))
                    delay(3000L)
                }
            }
        }
    }

    // ★ 3.14.27 持续扫描状态。快档下一直扫、不 stopScan —— 见 startScanning 里的说明。
    /**
     * ★★★ 3.21.22：**休眠态**（停采不停服务）。
     * true ⇒ 判定协程 / 进程内扫描 / 直连 / 媒体探测全部已停，服务与通知仍在。
     * 与 companion 的 [svcIdle] 同步维护（后者供 [AutoPause] 静态查询）。
     */
    @Volatile
    private var idleMode = false

    private var continuous = false

    /**
     * ★★★ 3.16.86（用户 2026-10-22）：「**低频扫描做成保活设置里可选项**」。
     *
     *   落点 = 设置页「保活」卡里的开关（[AdvancedConfig] 的 `keepalive.lowScan`，默认关）。
     *   **每轮现读**（不缓存）：用户点一下开关，下一轮主循环（≈500ms 后）就生效，不用重启。
     *
     *   ⚠ 只影响「已绑定车机 + 纯直连」这条分支：未绑定时广播扫描本来就是认车的唯一手段，
     *     与这个开关无关（那边恒定按省电档常驻）。
     *
     *   ★★★ 3.24.21（用户 2026-11-17）：**用户开关已经从这条判据里搬走了** ——
     *     现在它表示「3.15 常驻扫描档」（见 [legacyScanOn]），挂的是进程内 LOW_LATENCY 常驻扫描。
     *     这里只剩「BLE5 车机强制稀疏采样」这一条：BLE5 车息屏后进程被冻得早，需要一路
     *     芯片 offload 的 LOW_POWER 采样兜住靠近第一帧。
     */
    private val keepAliveLowScan: Boolean
        get() = try {
            // ★★★ 3.21.83（用户 2026-11-09）：「低频扫描 这个是 BLE5 强制开启 和普通用户有什么关系？」
            //   BLE5 车机（广播世代已在 [noteCarGeneration] 落盘）**一律开**，用户开关不参与 ——
            //   这类车息屏后进程被冻得早，少这一路喂活源靠近解锁第一帧就会丢。
            CredentialManager.isBle5Car()
        } catch (_: Throwable) { false }

    /**
     * ★★★ 3.24.21（用户 2026-11-17）：「用户开启了，就让他用 3.15 的扫描逻辑，
     *   扫描到之后就用现在版本的直连模式」。
     *
     * 3.15.92 的做法 = **进程内广播扫描一直挂着不 stop**（LOW_LATENCY 快档），
     * 车机广播一到就拿到 RSSI，由 onScanResult → `BleDirectSession.onCarDiscovered()`
     * 催建 GATT；建上之后控车/车况全交给直连（那是 3.16 之后的事，现在原样保留）。
     *
     * ⚠ 与 BLE5 强制无关：BLE5 车机即便这个开关是关的，也仍走稀疏采样档（[keepAliveLowScan]）。
     * ⚠ 耗电是实打实的（满速扫描 + 直连并存抢射频），所以默认关、只给「息屏到车边零采样」的机型用。
     */
    private val legacyScanOn: Boolean
        get() = try {
            /* ★★★ 3.26.100：**连接加速档**（AdvancedConfig `ble.fastConnect`）也走这条路 ——
               它的第一条就是「常驻快扫」。两个开关任一开 = 3.15 档，理由一样：
               默认档要「直连没连上 + 15 秒无本车帧」才挂 LOW_POWER 稀疏采样（≈4.5s 一帧），
               走到车边第一帧就可能晚 4~5 秒；常驻 LOW_LATENCY 是几百毫秒一帧，
               扫到本车立刻 onCarDiscovered → 建连。 */
            AdvancedConfig.bool("keepalive.lowScan") || AdvancedConfig.bool("ble.fastConnect")
        } catch (_: Throwable) { false }

    /** ★ 3.24.21：「3.15 常驻扫描档已启用」日志的限频水位。 */
    private var lastLegacyScanLogAt = 0L

    /** ★★★ 3.15.33：上一次「低频发现扫」窗口结束的时刻（控制"停 3 秒"）。 */
    private var lastDiscoverScanAt = 0L

    // ★★★ 3.14.137（用户 2026-10-05 选「路 A」）：**车机广播采样**（纯诊断，不改 filter）。
    //   为什么需要它 —— 当前扫描挂的 filter 是**设备地址(MAC)**，而 Android 明确规定
    //   **带设备地址的 filter 无法 offload 到蓝牙芯片**；熄屏后系统切到 offload 模式，
    //   这种注册就一条都投递不到 ⇒ 这正是「重建后只能撑 17~44 秒」的疑因。
    //   正确做法是按广播的 service UUID(`42594420-…` = ASCII "BYD AUTO")
    //   + 厂商 ID(`0x3494`) 做**精确过滤**发现车机（见 BydBleSignClient 的常量注释）。
    //   ⚠ 本版**只采样、绝不改 filter** —— 万一用户这台 DK 车的广播不带该 UUID，
    //     换成 service-UUID 过滤会一条都扫不到（重演"完全改废"）。先拿到实测再改。
    private var lastAdvDumpAt = 0L
    private val ADV_DUMP_MS = 30_000L

    /** ★ 3.14.138：filter 放宽到 Service UUID 后，「名字命中但 MAC 不符」告警的限频水位。 */
    private var lastMacMismatchLogAt = 0L

    /**
     * 把车机广播的**完整内容**打出来（限频 30 秒一条），并**预演**「换成可 offload 的 filter 会不会命中」。
     * 拿到这条日志后就能确定下一版 filter 该怎么改（service UUID / 厂商 ID / 维持 MAC）。
     */
    private fun dumpAdvertisement(r: ScanResult) {
        val now = System.currentTimeMillis()
        if (now - lastAdvDumpAt < ADV_DUMP_MS) return
        lastAdvDumpAt = now
        val rec = r.scanRecord
        val uuids = try {
            rec?.serviceUuids?.joinToString(",") { it.uuid.toString() } ?: ""
        } catch (_: Throwable) { "" }
        val mfr = try {
            val m = rec?.manufacturerSpecificData
            if (m == null || m.size() == 0) ""
            else (0 until m.size()).joinToString(",") { i ->
                "0x%04X".format(m.keyAt(i)) + ":" +
                    (m.valueAt(i)?.joinToString("") { b -> "%02X".format(b) } ?: "")
            }
        } catch (_: Throwable) { "" }
        val raw = try {
            rec?.bytes?.joinToString("") { b -> "%02X".format(b) } ?: ""
        } catch (_: Throwable) { "" }
        // 预演：换 filter 后能否命中（决定下一版怎么改）
        val hitUuid = try {
            rec?.serviceUuids?.any {
                it.uuid == com.qinl.car.pub.bluetooth.BydBleSignClient.BYD_CAR_SERVICE_UUID
            } == true
        } catch (_: Throwable) { false }
        val hitMfr = try {
            (rec?.manufacturerSpecificData
                ?.indexOfKey(com.qinl.car.pub.bluetooth.BydBleSignClient.BYD_MANUFACTURER_ID) ?: -1) >= 0
        } catch (_: Throwable) { false }
        log("车机广播采样 rssi=${r.rssi} name=${rec?.deviceName ?: r.device?.name ?: ""} " +
            "uuids=[$uuids] mfr={$mfr} tx=${rec?.txPowerLevel} " +
            "预演:UUID过滤=${if (hitUuid) "命中✓" else "未命中✗"} " +
            "厂商ID过滤=${if (hitMfr) "命中✓" else "未命中✗"} raw=$raw")
    }

    /**
     * ★★★ 3.15.67（仰望 U8「找不到车」）：**未识别设备的广播采样**。
     *
     *   原来「不像 BYD」的设备在 onScanResult 里**直接 return**，一行日志都不留 ——
     *   U8 若用新广播特征（第二套服务 UUID / 新厂商 ID / 新名字），就永远抓不到证据。
     *   这里补上：按 MAC 去重（10 分钟一次）+ 全局限频（60 秒一条），把原始广播打出来。
     *   拿到这条日志 = 知道 U8 到底广播什么 ⇒ 下一版才能精准认它。
     */
    private val seenUnknownAt = HashMap<String, Long>()
    private var lastUnknownDumpAt = 0L
    private fun dumpUnknownDevice(r: ScanResult) {
        val now = System.currentTimeMillis()
        val mac = r.device?.address ?: return
        if (now - lastUnknownDumpAt < 60_000L) return
        if (now - (seenUnknownAt[mac] ?: 0L) < 10 * 60_000L) return
        lastUnknownDumpAt = now
        seenUnknownAt[mac] = now
        if (seenUnknownAt.size > 300) seenUnknownAt.clear()
        val rec = r.scanRecord
        val uuids = try {
            rec?.serviceUuids?.joinToString(",") { it.uuid.toString() } ?: ""
        } catch (_: Throwable) { "" }
        val mfr = try {
            val m = rec?.manufacturerSpecificData
            if (m == null || m.size() == 0) ""
            else (0 until m.size()).joinToString(",") { i ->
                "0x%04X".format(m.keyAt(i)) + ":" +
                    (m.valueAt(i)?.joinToString("") { b -> "%02X".format(b) } ?: "")
            }
        } catch (_: Throwable) { "" }
        val raw = try {
            rec?.bytes?.joinToString("") { b -> "%02X".format(b) } ?: ""
        } catch (_: Throwable) { "" }
        log("未识别设备广播 mac=$mac rssi=${r.rssi} name=${rec?.deviceName ?: r.device?.name ?: ""} " +
            "uuids=[$uuids] mfr={$mfr} raw=$raw")
    }

    // ★★★ 3.16.x（用户定案）：**屏幕事件重建已整体删除**（原 screenReceiver / lastScreenRebuildAt）。
    //   它曾是「30 秒内 6 次重建」的头号来源：每次亮灭各 restart 一次 = 2 次 startScan 配额，
    //   而这两次换来的能力是零 —— 熄屏由托管通道兜住，亮屏由系统自动恢复投递。
    //   现在扫描的生命周期只由「注册是否真的失效」决定，与屏幕状态完全解耦。

    /** 屏幕当前是否亮着（诊断日志共用）。 */
    private fun isScreenOn(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    } catch (_: Throwable) { true }

    /**
     * ★★★ 3.16.x（息屏保活）：屏灭且车在身边时持 PARTIAL_WAKE_LOCK —— 息屏后系统会
     *   冻结进程/掐断扫描投递（实测重建后只能撑 17~44s），导致息屏下解锁/锁车失效。
     *   · 车在身边判据：5 分钟内收到过本车广播（宽窗防抖 —— 广播 30s 一帧，
     *     用 ADV_FALLBACK_MS 太短会反复抖动，绝不能拿它当持锁窗）。
     *   · 每轮主循环都调（幂等，内部自判该持还是该放）；任何异常都吞掉，绝不崩主循环。
     */
    private fun updateScreenKeepAlive() {
        try {
            val now = System.currentTimeMillis()
            // 车在身边：广播新鲜（1 分钟宽窗）⇒ 刷新「最近在身边」时刻
            val advNear = lastAdvHitAt > 0L && now - lastAdvHitAt <= 60_000L
            // ★★★ 3.16.66（用户「两个模式分开」的连带修正）：
            //   常连模式下广播扫描是**停的** ⇒ lastAdvHitAt 不再更新 ⇒ 只看它的话，60 秒后
            //   shouldHold 恒 false，「息屏保活」在常连模式下等于**永远不持锁**（开关亮着不干活）。
            //   既然这个开关放进公用区，判据就必须两种模式都认：常连下用连接态最后读数。
            //
            // ★★★ 3.16.70 残留清理（用户「详细检查，确保没有残留」）：
            //   连接态读数源已换成 **BleDirectSession**（GattProbe 不再启动）——
            //   旧写法只看 `GattProbe.lastAliveAt`，它恒 0 ⇒ gattNear 恒 false；
            //   而 3.16.70 起「MAC 已绑定就停广播扫描」，advNear 也只剩停扫前那 60 秒有效
            //   ⇒ lastCarNearAt 不再刷新 ⇒ shouldHold 恒 false ⇒ **息屏保活彻底不持锁**
            //   ⇒ 息屏后系统冻结进程 ⇒ 息屏自动解锁/自动锁车失效（直接砸「静默执行」这条死命令）。
            //   现在唯一源 = BleDirectSession（探针已无启动点，读它恒 0，兜底一起删掉）。
            val connAlive = try { BleDirectSession.lastAliveAt } catch (_: Throwable) { 0L }
            val gattNear = connAlive > 0L && now - connAlive <= 60_000L
            if (advNear || gattNear) lastCarNearAt = now

            /* ★★★ 3.24.09 回退 3.24.06 的「等重连也必须持锁」。
               3.24.06 当时的判断是「屏灭后 60s 放锁 → 进程被冻结 → 重连协程停摆」，
               依据是 diag-20261117-075526 里 27 分钟零采样。但**同一份包**的保活诊断写着
               「冻结 0 次 / 深睡 0 次 / 进程重启 0 次」，且那 27 分钟每秒一条靠近诊断、
               看门狗闹钟 6 次拉起服务 —— 进程从没被冻过。真正零投递的是**扫描回调**
               （屏灭区间 1626 条诊断无一帧，连附近别车的广播都收不到；亮屏 1 秒收 39 帧）。
               那属于系统侧掐掉「蓝牙栈 → 应用」的投递，持锁管不到，只会让 CPU 整夜不睡。
               ⇒ 恢复原判据：只有「车在身边有数据」才值得持锁。 */
            /* ★★★ 3.24.56（用户「最近 RSSI 大于负九十」）：
               **加判定值门槛** —— 原来只看「60 秒内有过读数」，车在 -100 的远端残帧
               也能把 lastCarNearAt 刷上来，CPU 就整夜不睡（现场实测后台 94.6 mA）。

               为什么用 [lastJudged]（净化值）而不是原始 RSSI：单帧噪声 ±7dB，
               -91 和 -89 只差一个毛刺，拿单帧判"近"会来回抖。
               净化值已经是 EMA + 中位窗的结果，且 [lastJudgedAt] 保证它不是几十秒前的旧值。

               -90 的物理含义：有遮挡时约 12~15 米。比 -85 宽松一档 ——
               车停楼下、人在屋里走动时能及时放锁；真走近了由 offload 低频扫描
               （LOW_POWER，1~3 mA）发现，不靠这把锁。 */
            val judgedFresh = lastJudgedAt > 0L && now - lastJudgedAt <= 10_000L
            val judgedNear = judgedFresh && lastJudged != Int.MIN_VALUE &&
                lastJudged > SCREEN_HOLD_MIN_RSSI
            /* ★★★ 3.24.67（用户 2026-11-20「不影响灵敏度的情况下怎么省电」）：
               **手机静止时不持锁。**
               现场（3.24.56 加 -90 门槛那次）：后台 94.6 mA，场景是「手机放床头、
               车停楼下」—— 屏灭、车在 12~15 米内、判定值偶尔过 -90 ⇒ CPU 整夜不睡。
               但「走近车」这个动作必然伴随运动：手机静止 5 分钟 = 人没在移动
               = 不可能正在走近。人一动，MotionWake 的 TYPE_SIGNIFICANT_MOTION
               硬件 Trigger 会唤醒 AP，下一轮主循环立刻把锁拿回来。
               ⚠ stillMs = -1（无传感器 / 本次进程还没收到过运动事件）⇒ **必须当"在动"**，
                 退回原行为；绝不能因为"判不出"就永远不持锁 —— 那等于息屏后解不了锁。 */
            val stillMs = try { com.qinl.car.pub.MotionGate.stillMs() } catch (_: Throwable) { -1L }
            val moving = stillMs < 0L || stillMs < SCREEN_HOLD_STILL_MS
            /* ⚠ 放锁的**前提**：必须有一条「芯片级发现通道」在跑 ——
               即 LOW_POWER / offload 稀疏采样档（continuousSparse）。
               没有它，放锁 = CPU 进 suspend = 人走到车边也没人叫醒 AP ⇒ 不解锁。
               有它，芯片每 4.5s 一轮窗口自己扫，命中车机广播才唤醒 AP（3.23.98 定案），
               走近的发现延迟被这条通道兜住，不依赖应用层 CPU 醒着。
               ⇒ 稀疏档没起（比如直连 LIVE / 配额冷却 / 刚启动）时一律保守持锁。 */
            val sparseOn = continuous && continuousSparse
            val shouldHold = !isScreenOn() && (moving || !sparseOn) &&
                now - lastCarNearAt <= 60_000L && judgedNear
            // ★ 3.16.72（用户 2026-10-21）：「息屏保活这个设置也去掉。因为必须得熄屏保活嘛。
            //   不让用户自定义了。」⇒ 原来这里还 `&& AdvancedConfig.bool("keepalive.screenScan")`，
            //   现在**恒定持锁**、参数与开关一并删除。
            //   为什么不再给用户关掉的权利：关掉 = 息屏后进程被冻结 / 投递被掐 ⇒ 走近不解锁、
            //   离开不锁车（直接砸「静默执行」这条死命令）。省下那 5%~10% 电量换不回功能失效。
            if (shouldHold && screenScanWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qinl:screenScan")
                wl.setReferenceCounted(false)
                wl.acquire(WAKELOCK_LEASE_MS)
                screenScanWakeLock = wl
                log("🔒 息屏保活：持锁（屏灭+车在身边）")
            } else if (shouldHold && screenScanWakeLock?.isHeld != true) {
                // ★ 3.16.x：租约到期滚动续租（主循环每轮检查，正常路径永不断）
                try { screenScanWakeLock?.acquire(WAKELOCK_LEASE_MS) } catch (swE: Throwable) { AppLog.swallow("ble.scan:4690", swE) }
            } else if (!shouldHold && screenScanWakeLock != null) {
                try { screenScanWakeLock?.release() } catch (swE: Throwable) { AppLog.swallow("ble.scan:4692", swE) }
                screenScanWakeLock = null
                log("🔓 息屏保活：释放（亮屏或车已远离）")
            }
            // ★ 3.16.x：diagScope 锁同租约续期（诊断模式开着时主循环每轮检查）
            if (diagMode && diagWakeLock?.isHeld != true) {
                try {
                    diagWakeLock?.release()
                    diagWakeLock = (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qinl:diagScope")
                        ?.apply { setReferenceCounted(false); acquire(WAKELOCK_LEASE_MS) }
                } catch (swE: Throwable) { AppLog.swallow("ble.scan:4703", swE) }
            }
        } catch (_: Throwable) {
            // 保活逻辑绝不能把主循环带崩
        }
    }

    // ★★★ 3.14.97：靠近诊断日志的限频水位（见 evaluateProximity）。
    //   原来是 0 条 RSSI 日志 —— 「走到车边不解锁」时无从判断是收不到广播还是 RSSI 不够。
    // ★★★ 3.14.133（用户 2026-10-05）：「每秒钟打印一次，蓝牙值 3 分钟删一次日志。
    //   这样就能实时看到蓝牙的变化，也不会导致日志文件太大。」
    //   ⇒ 改成**每秒一条**（主循环本来就 1s 一轮）；文件不涨的责任交给 LogUploader 的
    //     3 分钟滚动裁剪（见 LogUploader.KEEP_RECENT_MS），所以这里加频率不会写爆文件。
    private var lastProxDiagAt = 0L

    /**
     * ★★★ 3.21.57（用户 2026-11-07：「我为什么要触发重判呀？……这就是个选项，识别连接蓝牙、
     *   暂停采集很难吗？」）：
     *
     *   之前所有停采判据都靠**事件**（勾选 / 广播 / 亮屏 / 心跳）去触发 [AutoPause.sync]。
     *   事件一漏（A2DP 代理没回调、ROM 吞广播、进程刚重启），勾选之后就再也没有人重算过 ——
     *   用户必须"取消再勾一次"才可能生效，这本身就是设计错误。
     *
     *   ⇒ 采集在跑的时候，每 15 秒自己重算一次。**勾上就生效，不用任何操作。**
     *   sync 是幂等的：结论没变时只读几次 prefs 就返回，开销可忽略。
     */
    private var lastAutoPauseTickAt = 0L

    /**
     * ★★★ 3.26.75（用户「WiFi 抑制要灵敏」连问三次）：
     * 自检节拍的**动态值** —— 开了 WiFi 停采判据就 2 秒，其余 15 秒。
     *
     * 15 秒这条在 WiFi 场景下太钝：RSSI 是渐变量，系统不一定发 `onCapabilitiesChanged`，
     * 无事件时只能等这一拍；叠上 3 秒 WiFi 缓存就是最坏 ~18 秒才翻转，
     * 体感正是"开了没停 / 走了没恢复"。
     * 每 10 秒重算一次开关状态（prefs 只读，成本远低于一拍 BLE 扫描）。
     */
    private var lastAutoGapAt = 0L
    private var autoGapMs = 15_000L
    private val PROX_DIAG_MS = 1000L

    /**
     * ★★★ 3.14.43（用户报「切后台/熄屏扫描压根不动作」的根因③）：
     * 进程内扫描原来**全部无过滤**（`startScan(null, …)`）——
     * Android 的硬规则：**熄屏后无过滤扫描一律不投递结果**（防应用后台探测位置）。
     * ⇒ 没认车时保持无过滤（学习阶段，仅前台），认车后一律带过滤。
     *
     * ★★★ 3.14.138/139（2026-10-05）：过滤条件**改用「广播 Service UUID `42594420-…`」**
     *   （不用设备地址 —— Android 明确规定**带设备地址的 filter 无法 offload 到蓝牙芯片**）。
     *   实测与争议（phone-logs 2026-10-05 18:58~19:03）：
     *     ① 18:58~18:59 熄屏下**断过 120 秒**（`扫描器疑似被系统停掉` → 重建后恢复）；
     *     ② 但 18:59:44 重建后，在**用户确认全程息屏**的 19:01~19:03 约 2 分钟里，
     *        `靠近诊断` 每秒都在打、RSSI 持续变化（-38 ~ -94）⇒ **熄屏下扫描确实在投递**。
     *   ⇒ 画像修正：**熄屏不是「一律不投递」，而是「会不定时断一段」**；
     *     UUID 过滤可能正是让重建后窗口从 17~44 秒延长到数分钟的原因（待干净实验验证）。
     *   · ⚠ **代价**：UUID 是比亚迪通用的 ⇒ 附近**别的比亚迪车**也会进来
     *     （实测 `02:00:00:00:00:23`、`02:00:00:00:00:24`，RSSI -86~-93）
     *     ⇒ 因此 [onScanResult] **已改为只认本车 MAC**（不再用名字兜底）。
     *   · ⚠ 3.14.43 那句「有过滤的扫描熄屏仍会正常回调」**已被实测推翻**（挂 MAC filter 也断过），勿再引用。
     */
    private fun inAppFilters(): List<ScanFilter>? {
        val mac = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        } catch (_: Throwable) { "" }
        if (mac.isEmpty()) return null   // 还没认车 → 无过滤（学习阶段，仅前台使用）

        // ★★★ 3.16.x（用户定案）：「熄屏后被掐」的根因 = 挂的 filter 无法被蓝牙芯片 offload。
        //   实测（2026-10-15 22:04 熄屏）：MAC+真身过滤下，熄屏约 40s 后帧率塌到 0，
        //   连续 46s 零回调才触发重建；回退服务 UUID 过滤 + 重建后立刻恢复收帧。
        //   Android 硬规则：**带设备地址/厂商数据的 filter 无法 offload 到蓝牙芯片**，
        //   熄屏后系统把扫描下放芯片 ⇒ 过滤条件执行不了 ⇒ 一条都投递不到。
        //   ⇒ 已认车后**一律走可 offload 的服务 UUID 三组过滤**（[uuidOnlyFilters]），
        //     亮屏/熄屏行为一致；「附近的别的比亚迪车」由 onScanResult 的 MAC 排他挡住。
        return uuidOnlyFilters()
    }

    /** ★ 3.15.97：服务 UUID 三组过滤（车机广播的服务，任一命中即投递）。
     *  芯片可 offload ⇒ 息屏后仍持续投递（诊断模式/息屏取样本专用，也作兜底）。 */
    private fun uuidOnlyFilters(): List<ScanFilter> {
        val S = com.qinl.car.pub.bluetooth.BydBleSignClient
        return listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(S.BYD_CAR_SERVICE_UUID)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(S.BYD_SERVICE_UUID_NEW)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(S.BYD_SERVICE_UUID_NEW16)).build()
        )
    }

    /**
     * ★★★ 3.16.x（用户定案）：**已停用**。改用可 offload 的 UUID 过滤后，进程内扫描不再在
     *   MAC 过滤 / UUID 过滤之间横跳（横跳会白烧 startScan 配额，且 MAC 过滤熄屏零投递）。
     *   保留本函数仅为兼容旧调用点（[onScanResult] 里的调用），实际不做任何事。
     */
    private fun noteMacFilterUsable(@Suppress("UNUSED_PARAMETER") usable: Boolean) {
        // 已停用：不再切换过滤方式。
    }

    /**
     * ★★★ 3.14.97（用户：「蓝牙靠近控制功能检测不灵敏」）。
     *
     *   持续扫描原来用 `SCAN_MODE_BALANCED` —— 占空比很低，而车机广播间隔本身就有
     *   1~2 秒 ⇒ 走近车边时平均要等 1~3 秒才来一个样本，判定又要求「连续 2 个强样本」
     *   ⇒ 一次解锁被拖到 4~8 秒，体感就是「走到车跟前了还不解锁」。
     *
     *   改成 `SCAN_MODE_LOW_LATENCY`：几乎连续接收，样本 0.5~1 秒内到位，
     *   解锁响应随之进入 1~2 秒量级。代价是耗电上升 —— 所以它只在
     *   「钥匙就绪 + MAC 已知」时才启用（`startScanning` 的 else 分支会 stopContinuousScan）。
     *
     *   ⚠ 车机广播间隔是物理下限，车机自己 2 秒才播一次的话再快也得等它播。
     *     所以同时加了 evaluateProximity 里的「靠近诊断」日志，用真机数据区分
     *     「收不到广播」和「RSSI 没到 -70」—— 这两项此前**完全没有可观测性**。
     */
    /**
     * ★★★ 3.21.29：**PHY 收回 1M，不再全 PHY 扫描。**
     *
     *   3.21.27 起这里是 `setPhy(PHY_LE_ALL_SUPPORTED)` —— 1M / 2M / Coded 三个 PHY 一起听。
     *   意图是「车机若用 Coded PHY 广播，只听 1M 收不到」。但代价被低估了：
     *   控制器的扫描窗口是固定预算，分给三个 PHY 就只剩三分之一；而 Coded 的符号时长
     *   是 1M 的 8 倍（S=8），实际占用远超三分之一 ⇒ **真正在用的 1M 反而被挤掉**。
     *
     *   秦L 车机用的是 1M 传统广播（现场 `车机广播采样` 日志里 raw 包就是 1M legacy），
     *   全 PHY 对它是纯亏：为了一个用不上的波段，把能用的那个波段的监听时间砍掉大半
     *   ⇒ 漏帧变多 ⇒ 走到车跟前迟迟触发不了建连。
     *
     *   ⇒ 只挂 1M。`setLegacy(false)` 保留（那只是「同时上报扩展广播」，不切分窗口，
     *     对 1M legacy 广播的接收没有任何影响）。
     *
     *   ⚠ 真遇到 Coded PHY 的车机再说 —— 那时应该单独开一路短时快扫去听，而不是
     *     让常驻扫描一直分三份。
     */
    private fun buildScanSettings(scanMode: Int): ScanSettings {
        val b = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setReportDelay(0)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val extOn = try { AdvancedConfig.bool("ble5.extScan") } catch (_: Throwable) { true }
            if (extOn) {
                try {
                    b.setLegacy(false)
                    // 常量在 BluetoothDevice 里（PHY_LE_1M_MASK = 1）；ScanSettings 只提供
                    // PHY_LE_ALL_SUPPORTED 这一个「全都要」的别名，单 PHY 必须用 mask。
                    b.setPhy(android.bluetooth.BluetoothDevice.PHY_LE_1M_MASK)
                } catch (swE: Throwable) { AppLog.swallow("ble.scan:4844", swE) }
            }
        }
        return b.build()
    }

    private val scanSettingsContinuous: ScanSettings
        get() = buildScanSettings(ScanSettings.SCAN_MODE_LOW_LATENCY)

    /**
     * ★★★ 3.16.x：**未认车时的常驻省电档**（替代已删除的「扫 2s / 停 3s」窗口扫）。
     *
     *   删掉窗口扫之后，未认车也变成常驻扫描 —— 若仍用 LOW_LATENCY + 无过滤全量扫，
     *   就等于「装了 App 没绑车」的用户全程满速扫描，耗电明显。
     *   这里用 BALANCED + 不 stop：占空比低一个量级，但**注册只付一次配额**，
     *   且命中率远高于原来那个 2 秒短窗口（原窗口因占空比太低几乎扫不到设备）。
     *   认车后走 filterEpoch 变更路径重挂成 LOW_LATENCY 快档。
     */
    private val scanSettingsIdle: ScanSettings
        get() = buildScanSettings(ScanSettings.SCAN_MODE_BALANCED)

    /**
     * ★★★ 3.23.98（用户 2026-11-16「红米 K50/K70、华为部分机型 息屏靠近不解锁」）：
     *   **已绑定车机、直连挂不上时的广播采样档 —— 可 offload 到蓝牙芯片的那一档。**
     *
     * 为什么必须**另起一档**，不能复用 [scanSettingsIdle]：
     *   · [buildScanSettings] 默认 `setLegacy(false)` + `setPhy(PHY_LE_1M_MASK)`。
     *     `setLegacy(false)` = 「legacy 和扩展广播都要上报」，**多数控制器在 offload 通道里
     *     不支持这个组合 —— startScan 返回成功，芯片却一条都不命中**。
     *     3.16.63 判「托管扫描 88 批全是亮屏、息屏 0 批」很可能就是它，而不是托管通道本身无效。
     *   · BALANCED 在 MIUI/HyperOS、EMUI 上息屏后普遍被降频到零（用户实测红米 K50/K70、
     *     华为部分机型全中）；LOW_POWER 是 Android 专门为「交给芯片扫」提供的档位：
     *     芯片按 ≈500ms 窗口 / 4.5s 间隔自己扫，命中才唤醒 AP —— **这才是「手机在兜里、
     *     屏幕黑着、人已经走到车边」唯一还能拿到帧的通道**。
     *
     * ⚠ 只收 legacy（不调 `setLegacy(false)`）、不指定 PHY：秦L 与绝大多数车机是 1M legacy
     *   广播，offload 里指定单一 PHY 反而会把芯片的扫描窗口切碎。
     */
    private val scanSettingsOffload: ScanSettings
        get() = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setReportDelay(0)
            .build()

    /**
     * ★ 3.23.98：**是否允许在「已绑定 + 直连挂不上」时挂一路芯片级广播采样**。
     *
     * 这是 3.16.70「已绑定就停扫」的唯一例外口子，触发条件写死在
     * [SPARSE_TRIGGER_MS]：**只有直连不 LIVE 且最近这么久没有本车帧**才开。
     * 直连连上 ⇒ 立刻停（车机被连着不广播，扫了纯耗电）。
     *
     * 为什么值得开：用户现场（diag-20261113-222626 等 27 个包）里，息屏 5 分钟以上
     * connectGatt 的成功率是 **0/67**，而同一时段进程内扫描一旦挂上就能收到车机帧
     * （3.14.x 注释里的实证：「19:01~19:03 息屏 2 分钟，靠近诊断每秒都在打，
     * RSSI -38 ~ -94」）。也就是说**息屏不是拿不到样本，是我们自己把样本源停了**。
     */
    private val sparseSampleEnabled: Boolean
        get() = try { AdvancedConfig.bool("ble.offloadSample") } catch (_: Throwable) { true }

    /** ★ 3.23.98：直连不 LIVE 且这么久没有本车帧 ⇒ 起稀疏采样（车机广播 1~2s 一帧，15s 足够证明“真没在收”）。 */
    private val SPARSE_TRIGGER_MS = 15_000L

    /**
     * ★★★ 3.24.20（用户 2026-11-17：「到车跟前没有采样，亮屏之后才有」）：
     *   **直连「假 LIVE」的判定门槛** —— phase 还是 LIVE，但这么久没有任何活证据
     *   （RSSI 读数 / notify 收帧 / ATT 应答，见 `BleDirectSession.quietForMs()`）。
     *
     *   现场链条：人离开车 → 手机息屏 → 厂商省电把 GATT 回调冻住，但**连接并没有断**，
     *   phase 一直停在 LIVE ⇒ 主循环判 `directLive` 为真 ⇒ `wantSparse` 永远不成立 ⇒
     *   那一路「LOW_POWER / 芯片 offload、息屏仍投递」的稀疏扫描**从头到尾没挂过**。
     *   结果就是：人走到车边，直连收不到任何东西、广播又没人收 → 零采样；
     *   直到亮屏，系统把回调放开，采样才突然回来。
     *
     *   45 秒的依据：健康链路下车机 RSSI/notify 远密于此；而息屏静默通常以分钟计，
     *   取 45s 既不会误判健康链路，又能在一分钟内把样本源接回来。
     */
    private val DIRECT_STALE_MS = 45_000L

    /**
     * ★★★ 3.24.39（用户 2026-11-19「**运动检测正常的手机改成：运动判定停止 1 分钟后，
     *   不建立直连和扫描；没有运动判定的手机按正常来。恢复运动后按目前的间隔**」）：
     * **静止停采门槛 = 60 秒。**
     *
     * 判据只有一条：本机有可用的运动传感器、**且本次进程真的收到过运动事件**
     * （[com.qinl.car.pub.MotionGate.stillMs] 返回 -1 就一律不启用 —— 传感器哑的机器退回原行为）。
     *
     * 停什么：
     *   · 进程内广播扫描（LOW_LATENCY / 稀疏档都停）—— 这是静止时最大的一笔耗电；
     *   · 直连发起（见 BleDirectSession 的 stillGateBlocked）—— 车不在旁边时每 20~30 秒一次的盲连。
     * 留什么：
     *   · **托管扫描（芯片侧 LOW_POWER）保留** —— 微安级，且它是「车出现就把我叫醒」的唯一路径
     *     （老钥匙息屏长久扫描的用户靠它）；
     *   · 已建立的直连不主动断（人在车里、车在充电，链路本来就有用）。
     * 怎么恢复：动一下（计步 / 显著运动）/ 亮屏 / 扫到本车帧 —— 下一轮主循环（≤1s）立刻恢复，
     *   重连节奏仍走原来的盲连阶梯，一个字没改。
     */
    private val STILL_STOP_MS = 60_000L

    /**
     * ★★★ 3.24.56（用户「最近 RSSI 大于负九十」）：息屏保活锁的判定值门槛。
     * 有遮挡时约 12~15 米。低于它就不值得钉住 CPU —— 车确实太远了。
     */
    private val SCREEN_HOLD_MIN_RSSI = -90

    /**
     * ★★★ 3.24.67：息屏保活锁的**静止放锁**门槛。
     *
     * 手机静止超过这么久 ⇒ 人没在移动 ⇒ 不可能正在「走近车」⇒ 放掉 CPU 锁让它睡。
     * 人一动，MotionWake 的 TYPE_SIGNIFICANT_MOTION 硬件 Trigger 会唤醒 AP，
     * 下一轮主循环 `moving` 变 true，锁立刻拿回来 —— 解锁灵敏度不受影响。
     *
     * 5 分钟的依据：从「拿起手机 / 起身」到「走到车边」通常 20~90 秒，
     * 5 分钟给了足够余量；再短（如 1 分钟）会让「坐着不动但车就在旁边」频繁放锁重拿，
     * 反而增加开销。
     */
    private val SCREEN_HOLD_STILL_MS = 5 * 60_000L

    /** ★ 3.24.39：静止停扫日志的限频水位。 */
    private var lastStillLogAt = 0L

    /**
     * ★★★ 3.24.40：**静止期的判定轮询间隔 = 3 秒**（正常 500ms，见 [ROUND_MS_CONN]）。
     *
     * 为什么：500ms 一轮 = 每夜约 57600 次 CPU 唤醒，每次都要跑 evaluateProximity +
     * pushState + 前台通知刷新 —— 这是静止时比 BLE 射频更大的一笔耗电。
     * 为什么是 3s 而不是更久：evaluateProximity 的「解冻识别」门限是
     * CONN_FREEZE_GAP_MS = 5s，轮询间隔必须留在它下面，否则正常轮询会被误判成
     * 「刚被 Doze 冻醒」而把整轮判定跳过。
     * 恢复：一动 / 亮屏 → stillPausedAt 归零 → 下一轮立刻回 500ms，解锁判定不受影响
     * （新帧的即时判定走扫描回调，本来就不经过这条定时器）。
     */
    private val ROUND_MS_STILL = 3_000L

    /**
     * ★ 3.24.39：**最近一次被静止闸停掉进程内扫描的时刻**（0 = 没停）。
     * 主循环每轮刷新；evaluateProximity 靠它把「失联判锁」的 hitAt 归零 ——
     * 扫描停着的时候「没有帧」不携带任何信息，拿冻结的时间戳比 60 秒门限
     * 就是误锁（与 3.16.70 常连停扫那条同一个道理，见那里的长注释）。
     * 用时刻而不是布尔：主循环万一没跑（进程被冻），旧值会自然过期，不会永久关掉判锁。
     */
    @Volatile private var stillPausedAt: Long = 0L

    /** ★ 3.23.98：「稀疏采样已启动」日志的限频水位（见调用处说明）。 */
    private var lastSparseLogAt = 0L

    /** ★ 3.24.20：「直连假 LIVE」日志的限频水位（与上面那条各管各的，别互相吃掉配额）。 */
    private var lastStaleLogAt = 0L

    /**
     * ★ 3.23.98：**广播帧驱动建连的最低信号**（低于它只做判定、不催连接）。
     *
     * 为什么必须有：`BleDirectSession` 的 `CONNECT_HANG_MS=5s` + 「命中即重建」的 2s 节流，
     * 配上稀疏采样 4.5s 一帧 ⇒ 每一帧都会撞一次重建，形成每 5 秒一次的连接风暴。
     * 门槛替掉的是**楼上/楼下那种 -88~-100 的残帧**，人在车边的正常区间（-50~-80）不受影响。
     */
    private val ADV_CONNECT_MIN_RSSI = -85

    /** 当前持续扫描是否处于「未认车省电档」（BALANCED）。 */
    private var continuousIdle = false

    /** ★ 3.23.98：当前持续扫描是否处于「已绑定稀疏采样档」（LOW_POWER / 芯片 offload）。 */
    private var continuousSparse = false

    /** 进入「持续扫描」。已经在跑且档位一致就什么都不做。 */
    @SuppressLint("MissingPermission")
    private fun ensureContinuousScan(
        adapter: BluetoothAdapter,
        idle: Boolean = false,
        sparse: Boolean = false
    ) {
        if (continuous && continuousIdle == idle && continuousSparse == sparse) return
        // ★ 档位切换（未认车 ↔ 已认车 ↔ ★3.23.98 稀疏采样）必须重挂一次 —— 这是有意为之的一次配额，
        //   发生在「档位真的变了」那一刻，不是状态抖动。
        //   ⚠ 额度不够时**不停旧档**：停了却起不来等于空窗，宁可这轮还是旧档位。
        if (continuous && (continuousIdle != idle || continuousSparse != sparse)) {
            if (!scanStartBudgetOk()) return
            stopContinuousScan(adapter)
        }
        // ★★★ 3.14.183：**注册失败冷却期内不再尝试 startScan**（见 [SCAN_REG_FAIL_COOLDOWN_MS]）。
        //   系统已明确拒绝注册，这里每 500ms 撞一次只会刷屏 + 打爆 relay。
        //   正常设备永远收不到 `onScanFailed` ⇒ 冷却恒为 0 ⇒ 本行永不生效（零行为变化）。
        if (System.currentTimeMillis() < scanRegFailCooldownUntil) return
        val scanner = adapter.bluetoothLeScanner ?: return
        // ★ 3.15.93：过预算器 —— 配额惩罚期间不硬撞（撞了也是零投递，还续杯）。
        if (!scanStartBudgetOk()) {
            val now = System.currentTimeMillis()
            if (now - lastBudgetLogAt > 30_000L) {
                lastBudgetLogAt = now
                log("⏸ 扫描启动预算保护：30s 内启动次数已满，本次暂缓重挂（防系统扫描配额掐投递，窗口滑出后自动恢复）")
            }
            return
        }
        try {
            val settings = when {
                sparse -> scanSettingsOffload
                idle -> scanSettingsIdle
                else -> scanSettingsContinuous
            }
            scanner.startScan(inAppFilters(), settings, scanCallback)
            val quotaUsed = noteScanStart()
            continuous = true
            continuousIdle = idle
            continuousSparse = sparse
            scanRegistered = true          // ★ 3.14.35：注册调用成功
            scanRegAt = System.currentTimeMillis()   // ★ 3.24.05：零投递自愈的起算点
            // ★ 3.16.64：每次注册都带配额水位 —— 诊断包里能直接数出这 30s 用了几次
            val quotaTxt = "｜配额 ${quotaUsed}/${SCAN_BUDGET_TOTAL}（30s 窗口）"
            if (sparse) {
                log("🫧 稀疏采样档扫描（LOW_POWER，芯片 offload 可执行 —— 息屏/进程被冻仍投递）$quotaTxt")
            } else if (idle) {
                log("⚡ 未认车 → 常驻省电档扫描（BALANCED，一直扫不停）$quotaTxt")
            } else {
                log("⚡ 切持续扫描（LOW_LATENCY 快档）$quotaTxt")
            }
        } catch (t: Throwable) {
            log("持续扫描启动失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** 退出「持续扫描」。 */
    @SuppressLint("MissingPermission")
    private fun stopContinuousScan(adapter: BluetoothAdapter) {
        if (!continuous) return
        continuous = false
        continuousIdle = false
        continuousSparse = false
        scanRegistered = false          // ★ 3.14.35：停扫后注册即失效
        try { adapter.bluetoothLeScanner?.stopScan(scanCallback) } catch (swE: Throwable) { AppLog.swallow("ble.scan:5071", swE) }
        log("⏸ 持续扫描已退出（等待重挂）")
    }

    // ═══════════════ ★★★ 3.16.x（用户定案「托管扫描」）═══════════════
    //
    //  背景（2026-10-15 22:04 熄屏实锤）：进程内扫描的 filter 即便换成可 offload 的
    //  服务 UUID，熄屏后系统仍可能把**进程内 ScanCallback 的投递**整体掐掉
    //  （实测：零回调连续 46s，靠 50s 兜底重建才恢复 ⇒ 罚站）。
    //  真正能"熄屏继续工作"的通道是**托管扫描**：`startScan(filters, settings, PendingIntent)`,
    //  注册归系统持有、匹配由蓝牙芯片完成 ⇒ 熄屏 / Doze / 进程被杀都继续投递。
  //
    //  与进程内通道的分工：
    //    · 进程内（ensureContinuousScan）：亮屏高帧率（LOW_LATENCY），抓「平滑穿越」；
    //    · 托管（ensureOffloadScan）：一直挂着，熄屏/被掐时保命 + 把结果喂进同一条判定链
    //      （consumeScanResult）。
    //
    //  ⚠ 与进程内扫描是两个独立注册（配额各算一个），互不干扰；停止进程内扫描时**不停它**。

    /** 托管扫描是否已注册（幂等）；错误回调/销毁时复位。 */
    @Volatile private var offloadRegistered = false
    /** ★ 3.24.10：托管能力检测是否已打过日志（只打一次，防每轮刷屏）。 */
    @Volatile private var offloadCapLogged = false
    /** 托管扫描注册失败后的重试水位（避免失败后每轮硬撞、刷屏 + 烧配额）。 */
    @Volatile private var offloadRetryAfter = 0L
    private val OFFLOAD_RETRY_GAP_MS = 60_000L
    private val RC_OFFLOAD_SCAN = 4201

    /**
     * 托管扫描用的 PendingIntent（显式指向 BleOffloadReceiver，explicit ⇒ 不受隐式广播限制）。
     *
     * ★★★ 3.16.58 **致命 bug 修复**（2026-10-20「改完直接没信号、重连也不行」实锤）：
     *
     *   这里原来是 `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE` —— **托管扫描必须 mutable**。
     *   系统蓝牙栈投递结果是 `callbackIntent.send(ctx, code, intentWithResults)`，
     *   对 **IMMUTABLE** 的 PendingIntent，`send()` 只发**创建时那个原始 intent**，
     *   系统塞进去的 extras **整包被丢弃**（不抛异常、不回调 errorCode）。
     *   于是 BleOffloadReceiver 每次都收到一条**没有** `EXTRA_LIST_SCAN_RESULT` 的空广播
     *   → `results == null` → 静默 return ⇒ 零样本、零日志、`startScan` 还返回成功。
     *
     *   这正是 3.16.57 纯托管版「330 秒零投递 / 重启无效 / 波形全空」的**唯一根因**：
     *   进程内通道被 PURE_OFFLOAD 关掉了，唯一数据源（托管）又被 immutable 弄哑。
     *   ⚠ 不是车的问题、不是 ROM 的问题、更不是「托管不可行」—— 是这一行 flags。
     */
    private val offloadScanIntent by lazy {
        PendingIntent.getBroadcast(
            this, RC_OFFLOAD_SCAN,
            Intent(this, BleOffloadReceiver::class.java).setAction(ACTION_OFFLOAD_SCAN),
            PendingIntent.FLAG_UPDATE_CURRENT or mutablePiFlag()
        )
    }

    /** API 31+ 才需要显式 mutable；低版本没有 immutable 概念，补 0 即可。 */
    private fun mutablePiFlag(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("InlinedApi")
            PendingIntent.FLAG_MUTABLE
        } else 0

    /** 托管最近一次投递时刻。★ 必须由 [onOffloadScanResults] 在**去重之前**写入。 */
    @Volatile var offloadLastHitAt = 0L

    /**
     * ★★★ 3.16.58 兜底开关：纯托管实验版下，托管注册成功但**长时间零投递**时
     *  自动降级回双通道（补挂进程内扫描）。
     *
     *   动机：immutable 那个 bug 让「托管注册成功」和「托管真的在投递」彻底脱钩 ——
     *   日志上一切正常（🛟 已挂托管扫描、无 errorCode），界面上却全空。
     *   实验版可以容忍「采样稀疏」，但不能容忍「彻底没信号还不自救」。
     *   一旦降级就永久保持（本次进程内不再回到纯托管），避免反复震荡。
     */
    @Volatile private var pureOffloadFallenBack = false

    /** 纯托管零投递多久自动降级（车机广播 30s 一帧，60s 足够证明托管哑了）。 */
    private val PURE_OFFLOAD_FALLBACK_MS = 60_000L

    /** 本次托管注册成功的时刻（从未收到过投递时的活性基准）。 */
    @Volatile private var offloadRegAt = 0L

    /**
     * ★★★ 3.16.x：**托管注册多久没投递才算「被系统撤销」**。
     *
     *   force-stop / 蓝牙关开 / 部分 ROM 深度 Doze 会清掉 offload 注册，而系统
     *   **不会**给已死进程派 `onScanFailed` ⇒ `offloadRegistered` 永远是 true，
     *   托管静静哑掉、毫无迹象。只能靠投递沉默来自证。
     *
     *   3 分钟的依据：车机广播间隔 1~2s，LOW_POWER 占空比虽低也能到秒级；
     *   且判据额外要求「车就在身边（进程内 60s 内仍在收本车帧）」——
     *   车不在附近时托管零投递是完全正常的，绝不能当失效。
     */
    private val OFFLOAD_SILENT_REVOKE_MS = 180_000L

    private fun offloadAnchorAt(): Long = if (offloadLastHitAt > 0L) offloadLastHitAt else offloadRegAt

    private fun isOffloadSilentlyRevoked(now: Long): Boolean {
        val anchor = offloadAnchorAt()
        if (anchor <= 0L) return false
        if (now - anchor < OFFLOAD_SILENT_REVOKE_MS) return false
        // 车确实在广播（进程内通道仍在收本车帧）⇒ 托管此刻必然也该命中，零投递即失效
        return lastAdvHitAt > 0L && now - lastAdvHitAt <= 60_000L
    }

    /**
     * ★★★ 3.16.x（用户定案「托管扫描，做完打包」）：**挂一段 offloaded 托管扫描**。
     *
     *  · 触发条件：由主循环每轮调用，已注册则直接返回（幂等）；
     *  · scanMode = LOW_POWER：PendingIntent 版扫描只接受低功耗档（其余档系统会降级），
     *    交给芯片执行正是我们要的 ——「熄屏后不依赖进程」；
     *  · filter 用**可 offload 的服务 UUID 三组**（与进程内同源，见 uuidOnlyFilters）；
     *  · 失败只记日志 + 60s 重试，**绝不影响进程内扫描**；
     *  · **配额优先级最高**：用 `reserveForOffload = true` 的专属名额（第 4 次），
     *    任何情况下都不会因为进程内扫描把账吃满而注册不上。
     */
    @SuppressLint("MissingPermission")
    private fun ensureOffloadScan(adapter: BluetoothAdapter) {
        // PendingIntent 版本的 startScan 自 API 26（Android 8.1）起提供。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val now = System.currentTimeMillis()
        /* ★★★ 3.24.10：**先报一次能力**——这是「托管到底是不是真托管」的唯一前置判据。
           Android 只在芯片支持 offloaded filtering 时，才把 PendingIntent 版 startScan
           真正下放给控制器；不支持时系统会**静默退化成进程内处理**：startScan 返回成功、
           回调照收（亮屏时），但「进程被挂起 / 息屏后继续投递」这个唯一价值不存在。
           现场 diag-20261117-075526 恰好无法区分这两种情况（27 分钟零帧，
           但当时没能力字段，看不出是真托管零投递、还是假托管理所当然零投递）。
           只打一次，避免每轮刷屏。 */
        if (!offloadCapLogged) {
            offloadCapLogged = true
            val batchOk = try { adapter.isOffloadedScanBatchingSupported } catch (_: Throwable) { false }
            val filterOk = try { adapter.isOffloadedFilteringSupported } catch (_: Throwable) { false }
            log("🛟 托管能力：过滤下放=${filterOk} 批处理下放=${batchOk}" +
                if (filterOk) "（芯片侧真托管：熄屏后仍应由系统投递）"
                else "（⚠ 芯片不支持过滤下放 ⇒ PendingIntent 会退化成进程内，熄屏必被掐，别指望这条通道）")
        }
        if (offloadRegistered) {
            // ★★★ 3.16.58 兜底：纯托管 + 注册后 60s 一次投递都没有 ⇒ 托管压根没在工作
            //   （不是「被系统撤销」，也不是「车不在附近」—— 这里判的是注册后从未收到过任何帧）。
            //   自动降级补挂进程内扫描，别再让用户对着全空波形干等。
            if (PURE_OFFLOAD && !pureOffloadFallenBack) {
                val regAt = offloadRegAt
                if (offloadLastHitAt <= 0L && regAt > 0L && now - regAt >= PURE_OFFLOAD_FALLBACK_MS) {
                    pureOffloadFallenBack = true
                    log("⚠ 纯托管扫描注册 ${(now - regAt) / 1000}s 零投递 → 自动降级：补挂进程内扫描（判定改回双通道）")
                    ensureContinuousScan(adapter)
                }
            }
            // ★★★ 活性自证：注册标记是 true 不代表注册还活着（见 OFFLOAD_SILENT_REVOKE_MS）。
            // ★ 3.16.57-OFFLOAD：纯托管版没有进程内通道做「车就在身边」的旁证，只能按
            //   投递沉默判。代价 = 车不在附近时每 3 分钟盲试一次（活着就回 ALREADY_STARTED，
            //   不产生第二份注册；对 5 次/30s 配额无实质影响），换来真被撤销时能自己活过来。
            val revoked = if (PURE_OFFLOAD) {
                val anchor = offloadAnchorAt()
                anchor > 0L && now - anchor >= OFFLOAD_SILENT_REVOKE_MS &&
                    now - offloadRegAt >= OFFLOAD_SILENT_REVOKE_MS
            } else {
                isOffloadSilentlyRevoked(now)
            }
            if (revoked) {
                log("托管扫描 ${(now - offloadAnchorAt()) / 1000}s 零投递" +
                    if (PURE_OFFLOAD) " → 纯托管模式盲重挂一次"
                    else "，而车就在身边、进程内仍在收帧 → 判定注册已被系统撤销，重挂")
                offloadRegistered = false
            } else {
                return
            }
        }
        if (now < scanRegFailCooldownUntil) return
        if (now < offloadRetryAfter) return
        val scanner = adapter.bluetoothLeScanner ?: return
        // ★★★ 托管优先：走专属名额（普通路径最多 3 次，第 4 次只留给这里）。
        if (!scanStartBudgetOk(reserveForOffload = true)) return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            /* ★★★ 3.24.10：reportDelay 0 → **5000ms 批量投递**。
               原注释写「托管扫描要求 0（非 0 会抛 IllegalArgumentException）」—— 这条是错的：
               真正会抛异常的组合是「reportDelay > 0 且 callbackType = CALLBACK_TYPE_FIRST_MATCH」，
               我们用的是 ALL_MATCHES，reportDelay>0 完全合法。
               为什么要改（社区实证，2026-11）：
                 · 系统/ROM 在息屏时最不愿意付的成本是「每收到一包就唤醒一次 host」。
                   reportDelay=0 = 逐包唤醒 ⇒ 最容易被整体暂停（我们 27 分钟零投递正是这个形状）。
                 · 小米 12T 息屏实测：不是完全不投递，而是**每 5 分钟批量到一次**（Nordic DevZone 反馈）。
                   说明系统愿意保留「芯片缓冲 + 批量上交」，不愿意保留「逐包唤醒」。
                 · Android 官方 BluetoothLeScanner 文档也把 PendingIntent + 批量投递列为
                   「进程可能被挂起时该走的路」。
               ⇒ 改成 5 秒一批：托管通道本来只负责「认车 / 兜底」，最多慢 5 秒；
                  实时判定仍由亮屏时的进程内 LOW_LATENCY 扫描负责，不受影响。 */
            .setReportDelay(5_000)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        try {
            scanner.startScan(uuidOnlyFilters(), settings, offloadScanIntent)
            offloadRegistered = true
            offloadRegAt = now          // ★ 活性基准：注册成功这一刻
            noteScanStart()
            log("🛟 已挂托管扫描（offloaded，由蓝牙芯片执行 —— 熄屏 / 进程内回调被掐时仍持续投递）")
        } catch (t: Throwable) {
            offloadRetryAfter = now + OFFLOAD_RETRY_GAP_MS
            log("托管扫描注册失败（60s 内不再重试）→ " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** ★★★ 3.16.x：托管扫描侧错误（由 BleOffloadReceiver 经 [onOffloadScanFailed] 转来）。 */
    private fun noteOffloadScanFailed(errorCode: Int) {
        // errorCode=1（ALREADY_STARTED）= 我们要的那份已经在跑 ⇒ 视为正常（同进程内回调的处理）。
        if (errorCode == 1) {
            offloadRegistered = true
            if (offloadRegAt <= 0L) offloadRegAt = System.currentTimeMillis()
            // ★ 纯托管：注册其实还在 ⇒ 把活性基准推到当下，别每 3 分钟再盲试一次。
            else if (PURE_OFFLOAD) offloadRegAt = System.currentTimeMillis()
            return
        }
        offloadRegistered = false
        offloadRetryAfter = System.currentTimeMillis() + OFFLOAD_RETRY_GAP_MS
        log("托管扫描回调错误（errorCode=$errorCode）→ 不影响进程内扫描，60s 后重试")
    }

    /** ★★★ 3.16.x：注销托管扫描（仅服务销毁时调用）。 */
    private fun stopOffloadScan(adapter: BluetoothAdapter?) {
        // ★★★ 3.21.74（用户 2026-11-09「APP 非常卡」）：**不能再拿 `offloadRegistered` 当门。**
        //
        //   那个标志只记「**本实例**挂过没有」。而关采集的路径是：
        //     系统投递托管命中 → startForegroundService → 新实例 onCreate →
        //     onStartCommand 读到开关关闭 → stopSelf → onDestroy → 本方法。
        //   这一路**从来没调过 startOffloadScan** ⇒ `offloadRegistered == false` ⇒ 旧写法直接 return
        //   ⇒ 蓝牙栈里那份**系统持有的旧注册永远注销不掉** ⇒ 下一批投递又拉起一个新实例。
        //
        //   现场：23:52:53 → 01:01:15 共 68 分钟、134 次重建（每秒约 1 次），
        //   CPU 全耗在「枚举 105 个传感器 → 建通知 → 自杀」的循环上 —— 用户看到的「APP 非常卡」。
        //
        //   现在无条件 stopScan：对不存在的注册是空操作，零副作用。
        offloadRegistered = false
        try { adapter?.bluetoothLeScanner?.stopScan(offloadScanIntent) } catch (swE: Throwable) { AppLog.swallow("ble.scan:5301", swE) }
    }

    // ═══════════ ★★★ 3.16.57-OFFLOAD：纯托管采样观测 ═══════════
    //   托管通道没有进程内回调那种帧率面板，这里按**批次**记账：
    //   一条日志 = 一批投递，带 间隔 / 均值(Hz) / 最长间隔 / RSSI / 屏态。
    //   看三件事就够：① 亮屏 vs 息屏的间隔差多少；② 有没有长空档；③ 稳态采样率。
    private var offloadSamplePrevAt = 0L
    private var offloadSampleN = 0L
    private var offloadGapSumMs = 0L
    private var offloadGapMaxMs = 0L

    internal fun noteOffloadSample(results: List<ScanResult>) {
        val now = System.currentTimeMillis()
        val prev = offloadSamplePrevAt
        offloadSamplePrevAt = now
        offloadSampleN++
        val gap = if (prev > 0L) now - prev else 0L
        if (gap > 0L) {
            offloadGapSumMs += gap
            if (gap > offloadGapMaxMs) offloadGapMaxMs = gap
        }
        val avgMs = if (offloadSampleN > 1) offloadGapSumMs / (offloadSampleN - 1) else 0L
        val hz = if (avgMs > 0L) 1000.0 / avgMs.toDouble() else 0.0
        val rssi = results.firstOrNull()?.rssi ?: RSSI_INVALID
        log("🛟 托管采样 #$offloadSampleN 批=${results.size}帧" +
            (if (gap > 0L) " 间隔=%.1fs".format(gap / 1000.0) else " 间隔=—") +
            " 均值=%.1fs(%.2fHz)".format(avgMs / 1000.0, hz) +
            " 最长=%.1fs".format(offloadGapMaxMs / 1000.0) +
            " RSSI=$rssi 屏=${if (isScreenOn()) "亮" else "灭"}")
    }


    // ★★★ 3.16.x（用户定案「删掉窗口扫」）：`lowPowerWindowScan` 已整体删除。
    //
    //   它是 3.14.111 的省电优化（那时还没有托管扫描），做法是「扫 2s / 停 3s」——
    //   每轮 startScan 一次 ⇒ 5s 一轮、30s 六轮，一家就把 4 次/30s 的预算吃满，
    //   把所有故障重建（注册失败、stall）全挡在门外；而它保护的场景是「久无信号」，
    //   这个场景现在由托管通道（芯片侧 LOW_POWER，本来就最省）覆盖。
    //   现在未认车 / 久无信号一律走常驻通道，整段生命周期只付 2 次配额。

    /**
     * ★★★ 3.14.169 建 / 2026-10-12 改：**认车自动落库**（用户要求「跟老版本一样自动选」）。
     *
     * 扫到"本轮信号最强的比亚迪设备"就握手 → 通过就把 MAC 写死。
     * 3.14.164 一度改成"只做验证、绑定交给用户点选"，2026-10-12 用户要求撤销手动选择、回到自动
     * —— 于是这里就是自动绑定路径：**握手验证通过 = 密码学证明"这把钥匙真能开这台车" ⇒ 直接绑定**。
     * 「附近有别的比亚迪车会绑错」的风险由握手互证消除（UUID / 名字都相同也分得清）。
     *
     * ⚠ 仍然只在"还没绑车"时跑；已绑定用户不需要这份验证，也不该被无谓握手打扰。
     */
    @SuppressLint("MissingPermission")
    private fun autoLearn() {
        if (CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()) return
        val mac = candMac
        // 门限放宽到 -85（原 -70 太严，站在车边也只 -75 的会永远验不到）。
        if (mac.isEmpty() || candRssi < -85) return
        // 同一台车机 30 秒内只验一次 —— 握手要建 GATT 连接，不能每轮都打。
        val now = System.currentTimeMillis()
        if (mac.equals(lastVerifyMac, ignoreCase = true) && now - lastVerifyAt < 30_000L) return
        val keyMgr = com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(this)
        // ★ 3.14.79：老钥匙可用也要认车 —— 认车的握手本来就走 legacy 帧，与 dk 无关。
        if (!keyMgr.isKeyReady && !com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()) return
        lastVerifyMac = mac
        lastVerifyAt = now
        log("发现疑似车机 ${candName.ifBlank { mac }}（$candRssi dBm），验证是否为本车钥匙…")
        val ok = try {
            val sc = com.qinl.car.pub.bluetooth.BydBleSignClient.getInstance(this)
            kotlinx.coroutines.runBlocking { sc.verifyVehicleHandshake(mac) }.getOrDefault(false)
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            // ★★★ 3.14.169（用户 2026-10-07：「不让用户手动选择。用户手动选择。全是问题。」）：
            //   **握手验证通过 = 密码学证明"这把钥匙真能开这台车"** ⇒ 直接自动绑定。
            //
            //   这是「云端直绑」失效时（云端没给 `bluetoothMacAddress`）的唯一兜底 ——
            //   比"让用户手动点选"安全得多：手动选择看的是**信号强弱 / 名字**，而附近几台都叫
            //   `BYD BLE3`、UUID 也一样，人根本分不清（那正是 164「选错车」的根源）；
            //   握手是钥匙与车机的**密码学互证**，认错的可能性不存在。
            //
            //   ⚠ 本函数开头就有「已绑定则 return」⇒ 走到这里 MAC 必然是空的，
            //     所以这里**只会补上空白，绝不覆盖任何既有绑定**。
            val cur = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            if (cur.isEmpty()) {
                bindCar(mac, candName)
                log("✓ 验证通过：$mac 是本车钥匙能开的车机 → **已自动绑定**（不需要手动选择）")
            } else {
                log("✓ 验证通过：$mac 是本车钥匙能开的车机（本机已绑定 $cur，未改动）")
            }
        } else {
            log("验证未通过：$mac（可能不是本车，或蓝牙钥匙还没准备好）")
        }
    }

    /** ★ 3.14.164：autoLearn 的同机节流（30s 内不重复对同一台车机握手验证）。 */
    private var lastVerifyMac: String = ""
    private var lastVerifyAt: Long = 0L

    /** ★ 3.14.164：本实例已应用的「扫描挂载代次」（与 companion 的 scanFilterEpoch 比对，变了就重挂）。 */
    private var lastFilterEpoch: Int = -1

    /** 最近一次真身命中时车机广播里的 RSSI（[RSSI_NO_SAMPLE] = 还没有过）。 */
    private var targetRssi: Int = RSSI_NO_SAMPLE

    // ★★★ 3.15.90：**广播 RSSI 缓存**（判定源回退用）。
    //   症状（实测车 · 2026-10-13 铁证）：车机静置一夜后 autoConnect 整早连不上
    //   （挂 90s×N 重建、心跳 0/0），靠近判定 825 条诊断全「源=无｜状态=FAR」——
    //   3.15.8 起判定只吃连接 RSSI，连不上 ⇒ 永远 FAR ⇒ 走近不解锁 ⇒「罚站」。
    //   修法：未连接时若最近命中过本车广播（真身验证），用广播 RSSI 参与判定——
    //   这是 3.15.8 之前老版本的行为回归，连接 RSSI 仍优先。
    //   ★ 3.16.x：加 @Volatile —— 主循环（Dispatchers.IO）要读它决定采样档位，
    //     而写入在 BLE 回调线程（onScanResult），跨线程须保证可见性。
    @Volatile
    private var lastAdvRssi: Int = RSSI_NO_SAMPLE

    /* ★★★ 3.24.41（用户 2026-11-19「BLE5 不选信标加强，识别到的信号永远是 -8 十几，
       所以不可能是 5 个信号的最强」）：
       车机 BLE5 有 **5 个发射器**，共用同一个真身、各自用不同的随机地址广播。
       旧实现 `lastAdvRssi = rssi` 是「**最后一帧**最强」—— 5 路里哪一路最后到就用哪一路，
       而一路弱帧就足以把判定压在 -8x；连上之后更是完全只看连接态那一路。
       ⇒ 现在按「发射器 → 最近读数」逐路记账，判定取样时在新鲜窗口内**取最强**。
       这才是"同源信号按最强算"：同一台车的多个天线，最强的那路才代表真实距离，
       弱的只是被人体/座椅挡住了。 */
    /* ★★★ 3.24.63（用户 2026-11-20「ble5 多发射器怎么解决？」）：
       5 路是**同一台车的 5 根天线**，不是 5 个独立测距点。

       旧实现每帧取最强 —— 问题是「哪一路最强」每秒都可能换（人转身、座椅遮挡、
       握持姿势），赢家一换曲线就跳一格；而单路自己还有 ±7dB 的跳频噪声。
       ⇒ 两条改动：
         ① **每路自己先过 3 点中位数**（把单路噪声压掉，别让两路的毛刺在同一格里打架）；
         ② **锁主路**：平时只用锁定的那一路，只有
            · 锁定的路 6 秒没帧（失活）→ 立刻换；
            · 另一路强 ≥ 12dB（明显被遮挡）→ 立刻换（救援，不能等）；
            · 另一路连续 3 秒都强 ≥ 6dB（真的换了一根更好的天线）→ 才换。
       这样既保留「多天线抗遮挡」的好处，也不会让曲线在 5 路之间蹦。
       ⚠ 不改成「跨路取中位数」：用户的阈值是按"最强那一路"调的，
         改成中位数会把整条曲线压低 10dB 以上，所有阈值都得重调。
     */
    private class EmitterSample(@Volatile var rssi: Int, @Volatile var at: Long) {
        private val recent = IntArray(2)
        private var rc = 0

        /** 这一路的 3 点中位数（判定只读它，不读瞬时 rssi）。 */
        @Volatile
        var smooth: Int = rssi
            private set

        @Synchronized
        fun push(v: Int) {
            rssi = v
            when (rc) {
                0 -> { recent[0] = v; rc = 1; smooth = v }
                1 -> { recent[1] = v; rc = 2; smooth = v }
                else -> {
                    smooth = med3(recent[0], recent[1], v)
                    recent[0] = recent[1]
                    recent[1] = v
                }
            }
        }

        private fun med3(x: Int, y: Int, z: Int): Int = when {
            x >= y -> if (y >= z) y else if (x >= z) z else x
            else -> if (x >= z) x else if (y >= z) z else y
        }
    }

    private val carEmitters = java.util.concurrent.ConcurrentHashMap<String, EmitterSample>()

    /** 单路发射器读数的新鲜窗口。车机广播 1~2s 一帧、稀疏档 ~4.5s 一轮，6s 够跨一轮。 */
    private val EMITTER_FRESH_MS = 6_000L

    /* ★★★ 3.24.97（用户 2026-11-22「取4秒的窗口 去掉两个最低值 其他的做居中」）：
       **锁车方向专用判定值：4 秒窗 · 去掉 2 个最低 · 其余取中位。**

       为什么单独做一层，而不是改 EMA：
         · EMA 是流式的，等效滞后 1~3 秒，且对「向上跳」跟得比「向下走」快；
         · 4 秒窗取中位，等效滞后 2 秒，但要的是**抗跳** —— 去掉 2 个最弱的，
           正是剔掉「人体遮挡 / 多径低谷」那一类瞬时下落。
       ⚠ 只喂锁车方向（farZone / farNetRise / 建窗基准），解锁与走近一个字不动 ——
         「走近该多快还是多快」这条铁律不许碰（见 3.15.108 注释）。
       ⚠ 样本不足（≤ [FAR_RAW_DROP] 个）时**退回 EMA 值**，绝不放行。 */
    private val farRawWin = ArrayDeque<Pair<Long, Int>>()
    private val FAR_RAW_WIN_MS = 4_000L
    private val FAR_RAW_DROP = 2
    private val FAR_RAW_MAX = 64

    /** 往 4 秒窗里塞一个**原始**样本（8~10Hz，未平滑）。 */
    private fun farRawWinPush(now: Long, v: Int) {
        farRawWin.addLast(now to v)
        while (farRawWin.isNotEmpty() && now - farRawWin.first().first > FAR_RAW_WIN_MS) {
            farRawWin.removeFirst()
        }
        while (farRawWin.size > FAR_RAW_MAX) farRawWin.removeFirst()
    }

    /** 4 秒窗 · 去 2 个最低 · 取中位。样本不够返回 null（调用方退回 EMA）。 */
    private fun farRawWinTrimmed(now: Long): Int? {
        while (farRawWin.isNotEmpty() && now - farRawWin.first().first > FAR_RAW_WIN_MS) {
            farRawWin.removeFirst()
        }
        if (farRawWin.size <= FAR_RAW_DROP) return null
        val v = farRawWin.map { it.second }.sorted().subList(FAR_RAW_DROP, farRawWin.size)
        return v[v.size / 2]
    }

    /* ★★★ 3.24.73（用户 2026-11-21「Ble5 用之前的方案」）曾把这里改成「换路门槛 10dB/8s」。
       ★★★ 3.24.83：**锁主路整条撤销** —— 判定值改成「所有新鲜路里取最强」，
       换路门槛不再需要（见 [carAdvBest]）。留此注释只为说明历史，别再把它加回来：
       现场结论是「强天线只在零星几帧冒头 ⇒ 既不够触发换路、也进不了判定值」，
       于是判定线常年贴在最弱那一路（-80）上。 */

    /** 这一轮用的是哪一路（只作诊断 ★ 标记，不参与判定）。 */
    @Volatile
    private var lockedEmitter: String = ""

    private var emitterSwitchSince = 0L

    private fun emitterTag(mac: String): String = mac.replace(":", "").takeLast(4)

    /** 本车发射器的判定读数；null = 6 秒内一帧都没有。主路锁定见上面的注释。 */
    /* ★★★ 3.24.75（用户 2026-11-21）：`positionOnlyUnlockBlocked()` 与它的节流字段
       **整段删除** —— 「上穿就解锁，不加云端判定」。
       原实现（3.24.64，留档）：补判解锁前先看锁态，锁态读不到就「无从排除人在车里」→ 不动作。
       老钥匙蓝牙不推 0x3D ⇒ 锁态恒读不到 ⇒ 这条护栏在老钥匙车上等于永久禁止补判解锁。 */

    /**
     * ★★★ 3.24.83（用户 2026-11-21「Ble5 为什么在 82 版本选了最弱的蓝牙？之前的都是强的呀」）
     *   —— **撤销 3.24.73 的「按真身合并」和 3.24.63 的「锁主路」，恢复「多路取最强」。**
     *
     * 3.24.73 现场（PLATE_0033，diag 3.24.82）到底发生了什么：
     *   · 5 根天线按**真身**合并成一条序列后，[EmitterSample] 那套「3 点中位数」就变成了
     *     **跨天线取中位数**：样本交错成 -56 / -80 / -58 / -82 / -84 …，任意 3 个的中位数
     *     基本都落在 -80 一档 ⇒ **每隔 3 帧就把最强的两根天线投票投掉了**；
     *   · 再叠上 3.24.63 的「锁主路」（锁定路还在投递就只返回它自己的值），
     *     以及 3.24.73 把换路门槛抬到 10dB/8s —— 强天线只在零星几帧里冒头，
     *     既不够触发换路、也进不了判定值。
     *   ⇒ 判定线常年贴在 -80，示波器上却能看到 -56 的采样点（诊断包里就是这个形状：
     *     `各路=BE1B:-80@0s★`，而蓝点是 -82 一大片 + 零星 -56）。
     *   而 3.24.67（用户说"强"的那版）之前**没有合并**，每根天线各一条序列 + 取最强，
     *   所以永远拿得到 -5x。
     *
     * 现在：
     *   ① 发射器**按广播地址建路**（撤销按真身合并）——一根天线一条序列，
     *      3 点中位数只压同一根天线自己的跳频噪声，语义才对；
     *   ② **不再锁主路**，判定值 = 所有新鲜路里**最强**的那条（同源多天线，最强那路才代表距离）；
     *      曲线的抖动交给下游既有的净化链（EMA 0.2 + 12 点回归 + 野值门限）去压，
     *      那条链本来就是为这件事设计的；
     *   ③ 真身仍然用于**认车**（`mfrIdentityMac`），只是不再拿它当发射器的 key。
     */
    private fun carAdvBest(nowMs: Long): Int? {
        var bestMac = ""
        var bestVal = Int.MIN_VALUE
        for ((mac, v) in carEmitters) {
            if (nowMs - v.at > EMITTER_FRESH_MS) continue
            if (v.smooth !in RSSI_VALID_MIN..-1) continue
            if (v.smooth > bestVal) { bestVal = v.smooth; bestMac = mac }
        }
        if (bestMac.isEmpty()) {
            lockedEmitter = ""
            emitterSwitchSince = 0L
            return null
        }
        /* lockedEmitter 只留作诊断里的 ★ 标记（表示"这一轮用的是哪一路"），不再参与判定。 */
        if (lockedEmitter != bestMac) {
            if (lockedEmitter.isNotEmpty()) {
                val prev = carEmitters[lockedEmitter]
                val lead = bestVal - (prev?.smooth ?: bestVal)
                if (lead >= 6) {
                    log("BLE5 多发射器 → 主路 ${emitterTag(lockedEmitter)} → ${emitterTag(bestMac)}（强 ${lead}dB）")
                }
            }
            lockedEmitter = bestMac
        }
        emitterSwitchSince = 0L
        return bestVal
    }

    /**
     * ★★★ 3.24.56：**逐路明细** —— 每个发射器各自的读数与年龄。
     *
     * 原来诊断只打「路=2/最强-58」＝ 6 秒内有 2 路在投递、最强 -58。
     * 可"最强"一变，就分不清是**原来那路变强了**还是**新冒出来一路**——
     * 这两种情况的物理含义完全相反（人走近 / 换了根天线），判据却只能靠猜。
     * 所以先把每一路摊开：`地址后4位:rssi@年龄s`，按强弱排，最多 5 路。
     */
    private fun emitterDigest(now: Long): String {
        val rows = carEmitters.entries
            .map { it.key to it.value }
            .sortedByDescending { it.second.rssi }
            .take(5)
        if (rows.isEmpty()) return "—"
        return rows.joinToString(",") { (addr, v) ->
            val tag = addr.replace(":", "").takeLast(4)
            "$tag:${v.smooth}@${((now - v.at) / 1000L).coerceAtLeast(0L)}s" +
                (if (addr == lockedEmitter) "★" else "")
        }
    }

    /** ★ 3.20.1：失联兜底被「未越过远离线」拦下时的日志节流时间戳（30s 一条） */
    private var lostBlockLogAt: Long = 0L

    /**
     * ★★★ 3.21.59（用户「锁车 95 以下算断联」）：
     * 「已断联」的起始时刻 —— 判据 = 净化值 ≤ [LOCK_INTERRUPT_RSSI] **或** 本轮完全没样本。
     * 0 = 当前没处于断联。持续 [LOCK_BREAK_HOLD_MS] 才真正按远离执行。
     */
    private var silentSinceAt: Long = 0L

    /** 3.21.59：上一次「因断联触发锁车」的时刻 —— 30 秒内不重复触发（冷却 60s 之外的第二道）。 */
    private var silentLockAt: Long = 0L

    /**
     * ★★★ 3.26.97（QL-20261127-011）：被「车辆启动状态拦截」挡下后的**重判闸**。
     *
     * 上一轮已被熄火闸挡下、而此刻车**还确认着着** ⇒ 本轮不再走一遍动作链
     * （否则每 10 秒重复一条「自动锁车 → 已抑制：车辆处于启动状态」），
     * 只把 [lockRetryAt] 往后推，日志 5 分钟一条。
     *
     * 车一熄火（或 15 秒内读不到启动态）⇒ 返回 false，立刻放回动作链重判 ——
     * 这正是 [lockRetryAt] 要兑现的「熄火即补锁」。
     *
     * @return true = 本轮跳过（车还着着）；false = 可以放行。
     */
    private fun holdForEngineGuard(now: Long, what: String): Boolean {
        if (!lockBlockedByEngine) return false
        val running = try {
            com.qinl.car.pub.wui.BleRuntime.engineRunningNow()
        } catch (_: Throwable) { null }
        if (running != true) return false
        lockRetryAt = now + LOCK_ENGINE_RETRY_MS
        if (now - lockEngineLogAt >= 300_000L) {
            lockEngineLogAt = now
            log("$what：车仍处于启动状态（「车辆启动状态拦截自动锁车」已开），" +
                "保留远离证据、继续等熄火（熄火即补锁）")
        }
        return true
    }

    /** ★ 3.22.06：断联判锁条件已满足、但因「状态不是 NEAR」被拦下时的日志节流（30s 一条）。 */
    private var breakSkipLogAt: Long = 0L

    /**
     * ★★★ 3.26.97（工单 QL-20261127-011「离开不锁车」）：
     * **被「车辆启动状态拦截」挡下的这次锁车，最早什么时候重判。**
     *
     * 现场（11-27 14:23:38）：阈值/断联三条路都判出「远离」，`autoAction("lock")` 被
     * 「车未熄火」挡下返回 false —— 但三条路**在调用之前**就把 `currentState` 置成了 FAR、
     * 把确认窗清掉了。于是 14:26:26 云端已确认熄火、14:28:00 状态仍是 FAR、净化 -91、
     * 再没有任何一条锁车路径能成立（断联判锁要求 NEAR，60 秒兜底要求 != FAR，
     * 新建确认窗也要求 != FAR）⇒ 用户看到的就是「离开一直不锁车，只能远程锁」。
     *
     * 这颗开关的注释自己写着「车一熄火，这颗开关自动失效、回到正常判定」，
     * 而判定层把这次「远离」一次性消费掉了，那句话根本没落地。
     * ⇒ 被它挡下时**不消费证据**，保留确认窗/状态，[LOCK_ENGINE_RETRY_MS] 后再判一次。
     */
    private var lockRetryAt: Long = 0L

    /** ★ 3.26.97：上一次 autoAction("lock") 的 false 是不是「车辆启动状态拦截」造成的（只认这一种）。 */
    @Volatile
    private var lockBlockedByEngine = false

    /** ★ 3.26.97：「仍在等熄火」的日志节流（同一条原因 5 分钟一条，避免 10s 重判刷屏）。 */
    private var lockEngineLogAt: Long = 0L

    /** 最近一次「真身命中的本车广播」时刻（onScanResult 写入，evaluateProximity 读）。 */
    @Volatile
    private var lastAdvHitAt: Long = 0L

    /** 广播样本的新鲜期：覆盖「发现扫 0.5s/停 3s」一整个周期 ⇒ 命中一次即可供完一轮确认。 */
    private val ADV_FALLBACK_MS: Long get() = AdvancedConfig.long("scan.advFallbackMs")

    // ★★★ 3.16.x（息屏保活）：屏灭期间持 PARTIAL_WAKE_LOCK，防止系统冻结进程/掐断 BLE
    //   扫描投递 —— 息屏断流 = 息屏下解锁/锁车全失效，这是生死问题。
    //   持锁条件 = 屏灭 && 车在身边（5 分钟宽窗）&& 开关打开；车不在身边立刻放锁省电。
    private var screenScanWakeLock: PowerManager.WakeLock? = null

    // ═══════════ ★★★ 3.21.54：休眠期秒级轮询 ═══════════
    //
    //  用户 2026-11-07：「所有的采集拉起 我要的是秒级。」
    //
    //  在此之前，休眠（停采）会**把唤醒锁一起放掉**（见 enterIdleMode ⑥）——
    //  CPU 随即进 suspend，handler 全停，只剩 AlarmManager 和传感器中断能叫人。
    //  实测代价（diag-20261107-115902）：WiFi 停采期间 11:43:54 → 11:48:53 有整整
    //  5 分钟**一行日志都没有**（连 MQTT 心跳都停了）＝ CPU 真的在睡；
    //  退避排到 20 分钟后，人站到车边只能干等。
    //
    //  现在：休眠期保留一个 PARTIAL_WAKE_LOCK + 每 2 秒一次的**纯条件检查**
    //  （只读 prefs / WiFi / 媒体蓝牙缓存，不做扫描、不建连接、不跑判定）。
    //  ⇒ 任何一条停采条件解除，最迟 2 秒内 exitIdleMode。
    //
    //  ⚠ 代价是真的：WiFi 停采（人在家里，可能几小时）期间 CPU 不再进 suspend。
    //    但停采本身已经省掉了判定循环 / 扫描 / GATT 连接这些大头，剩下的空转极轻。
    private var idlePollWakeLock: PowerManager.WakeLock? = null

    /**
     * ★★★ 3.24.56（用户「停采不轮询行不行，等系统喂」「兜底 5 分钟太长，2 分钟」）：
     * 休眠期条件检查周期 **2 秒 → 30 秒**，并且**不再持 CPU 锁**。
     *
     * ★★★ 3.24.67（用户 2026-11-20「不影响灵敏度的情况下怎么省电」）：**30 秒 → 2 分钟**。
     *   30 秒仍然偏密 —— 它每轮都要读一次 prefs / WiFi 状态，而条件解除的四条通道
     *   **全都有事件源**，轮询从来不是主通道：
     *   · 充电：ACTION_POWER_CONNECTED / DISCONNECTED（动态 + 静态双注册，BleScanService:2370/2579）
     *   · WiFi：ConnectivityManager 回调 + BgRecheckReceiver 闹钟（AutoPause:470）
     *   · 定时：AlarmManager.setExactAndAllowWhileIdle（AutoPause:474）
     *   · 临时下车 / 媒体：蓝牙连接状态广播
     * 再叠上 [HEARTBEAT_IDLE_MS]（2 分钟）的服务心跳兜底 —— 广播万一被 ROM 吞掉，
     * 最坏 2 分钟内自己醒一次重判。现在两者同周期，不再一个 30s 一个 120s 互相空跑。
     *
     * ⚠ 2 分钟这一轮只做「读 prefs / WiFi 状态」这种零成本检查，不扫描、不建连。
     *   不持锁 ⇒ CPU 该睡就睡，postDelayed 被推迟也无所谓，心跳会补。
     * ⚠ 恢复延迟的真实变化：主通道（广播）**完全不受影响**；只有「广播被 ROM 吞掉」
     *   这条兜底路径从最坏 30s 变最坏 120s —— 那种情况本来就已经在异常路径上了。
     */
    private val IDLE_POLL_MS: Long = 120_000L

    /**
     * ★ 3.26.73（用户「WiFi 抑制停启不灵敏」）：WiFi 停采时把休眠轮询压到 20 秒。
     * ★ 3.26.75：20 秒仍然钝 —— **再压到 5 秒**。
     *
     * 为什么只对 WiFi 收紧：WiFi 的信号是渐变量、网络回调也可能被 ROM 延迟，
     * 「走出覆盖区 → 该恢复采集」这条路径没有可靠的系统事件；停采期主循环是停的，
     * 这一拍就是唯一的重判点。5 秒 = 最坏 5 秒恢复扫描，自动解锁不会站在车边干等。
     * 充电 / 定时都有明确的广播或到点闹钟，仍走 2 分钟。
     * ⚠ 这一拍只读 prefs + WiFi 链路（3 秒缓存），不扫描、不建连、不持 CPU 锁，成本可控。
     */
    private fun idlePollGap(): Long = try {
        if (com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(this)) 5_000L else IDLE_POLL_MS
    } catch (_: Throwable) {
        IDLE_POLL_MS
    }

    private val idlePollTick = object : Runnable {
        override fun run() {
            if (!idleMode) return
            /* ★★★ 3.24.56：**不再持 CPU 锁**。停采的本意就是「让它睡」，
               持着锁每 2 秒醒一次等于白停。条件解除靠广播 + 2 分钟心跳，
               本 tick 只是"CPU 恰好醒着就顺手看一眼"的便宜补充。 */
            val still = try { AutoPause.active(this@BleScanService) } catch (_: Throwable) { true }
            if (!still) {
                log("⚡ 休眠期轮询：停采条件已解除 → 立即恢复采集")
                try { AutoPause.sync(this@BleScanService, "休眠期轮询") } catch (swE: Throwable) { AppLog.swallow("ble.scan:5743", swE) }
                return
            }
            /* ★★★ 3.23.77：休眠期也要叫一次信标扫描自检 ——
               「断联满 60 秒就停」这条判据必须有人定期执行。休眠时判定协程已经停了，
               ensureScanAlive() 不再跑，不在这里补一刀，信标扫描会一直开着不关。
               ★★★ 3.24.67：**这里现在的作用是「确认它已经停了」，不再是「维持它继续扫」。**
               3.24.32~3.24.66 期间 syncBeaconScan 对自动停采做了豁免，休眠期反而
               把一条 LOW_LATENCY 全量扫描一直撑到最后（整夜满速射频）；3.24.67 撤销豁免后
               休眠期 need=false ⇒ 本次调用把残留的扫描停掉，并保持停着。
               （恢复不靠这里 —— exitIdleMode → ensureScanAlive → syncBeaconScan 立刻重开。） */
            try { com.qinl.car.pub.InCarProbe.syncBeaconScan() } catch (swE: Throwable) { AppLog.swallow("ble.scan:5754", swE) }
            /* ★ 3.26.73：WiFi 停采期间 20 秒一轮，其余 2 分钟。 */
            handler.postDelayed(this, idlePollGap())
        }
    }

    private fun startIdlePoll() {
        try {
            handler.removeCallbacks(idlePollTick)
            handler.postDelayed(idlePollTick, idlePollGap())
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:5764", swE) }
    }

    private fun stopIdlePoll() {
        try { handler.removeCallbacks(idlePollTick) } catch (swE: Throwable) { AppLog.swallow("ble.scan:5768", swE) }
        try { idlePollWakeLock?.release() } catch (swE: Throwable) { AppLog.swallow("ble.scan:5769", swE) }
        idlePollWakeLock = null
    }

    /** 最近一次确认「车在身边」的时刻（收到本车广播即刷新；息屏保活的持锁宽窗判据）。 */
    @Volatile
    private var lastCarNearAt = 0L

    /**
     * ★★★ 3.24.06（用户 2026-11-17）：「**停止采集后 1 分钟内 / 无信号 1 分钟后，
     *   突然出现的信号在解锁线上方，都要发解锁**」。
     *
     * 记录「采集刚恢复」的时刻（空窗后的第一帧）。用途 = [resumeFirstHit] 的唯一基准：
     * 恢复后的头几帧只要已经站在解锁线上方，就直通解锁，不再等一个永远不会再发生的「上穿」。
     *
     * 为什么必须有这条：停采/冻结期间 `v1` 停在断前值，恢复首帧要么被 `frameAfterGap`
     * 直接拒判（首帧不判上穿），要么 3 秒观察期内信号早已站上阈值 ⇒ `crossedNear`
     * 要求「v1 < 阈值 且 judged ≥ 阈值」永远不成立；而 `absRelocatedHit` 要求
     * 「30 秒内有过低帧」，长时间无信号时这条时间戳早过期。三道门全关 ⇒ 罚站。
     */
    @Volatile
    private var collectResumeAt: Long = 0L

    /**
     * 恢复直通窗口：采集恢复后这么久内的帧，只要已在解锁线上方就直接解锁。
     *
     * ★ 3.24.07（用户 2026-11-17）：「**充电采集恢复后 1 分钟内出现的第一个信号在解锁线上方
     *   要照样能解锁** —— 现在停机、手机恢复都是秒级的，1 分钟余量足够」。
     *   ⇒ 15s → **60s**，并把充电停采恢复一并纳入（原来整段排除）。
     *   为什么 1 分钟是安全的：停采/恢复本身是秒级事件，一旦超过 1 分钟，
     *   说明不是「刚恢复」而是人在正常走动 —— 那时该走的是常态阈值通道。
     */
    private val RESUME_UNLOCK_WIN_MS = 60_000L

    /**
     * ★★★ 3.24.16（用户 2026-11-17）：**恢复直通要连续站稳 3 帧，不再"首帧即解锁"。**
     *
     * 原口径（3.24.06）是「恢复后第一帧在解锁线上方就开门」，理由是"用户要的就是第一帧就开"。
     * 但现场反馈：**没信号时采样点突然冒出来一个，就在解锁线上方，App 立刻发一次解锁** ——
     * 这一次极可能是误识别：
     *   · 空窗后第一帧是**断档恢复的孤立点**，周围没有任何前后帧佐证（净化链刚被 reset，
     *     本帧就是全部证据）；
     *   · 车机广播/直连 RSSI 首帧本来就有 ±10dB 抖动，单点站上 -75 完全可能只是噪声尖峰；
     *   · 人其实还没到车边（在楼道、在车尾另一侧），门"啪"一下就开了。
     *
     * ⇒ 改成**连续 [RESUME_HIT_NEED] 帧**都 ≥ 进入阈值才发解锁：
     *   · 直连 500ms 一帧 ⇒ 约 3 秒；稀疏广播 4.5s 一帧 ⇒ 约 27 秒。
     *   · 全部落在 [RESUME_UNLOCK_WIN_MS]（60s）窗口内，不会因此错过真走近。
     *   · 中途任何一帧掉回阈值下方 ⇒ 计数归零重数（"忽高忽低"本来就不算站稳）。
     * 代价：真·到车边多等 2~3 秒。收益：单点毛刺不再开门。
     *
     * ★★★ 3.26.117（用户 2026-12-02）：「其他的逻辑都可以，但是**持续 6 帧**吧」
     *   ⇒ 3 → 6。其余条件（60 秒窗 / 新帧才计数 / 掉线归零 / 媒体断开恢复不直通）一字不动。
     */
    private val RESUME_HIT_NEED = 6

    /** 采集恢复后「连续 ≥ 进入阈值」的帧数（见 [RESUME_HIT_NEED]）。非新帧不计数。 */
    @Volatile private var resumeHitStreak: Int = 0

    /**
     * ★★★ 3.26.141（用户 2026-12-06）：上一次**计入** [resumeHitStreak] 的时刻。
     *
     * 「连续 6 帧」里「连续」二字的唯一证据 —— 相邻两次计数之间不允许出现断档。
     * 间隔上限用自适应空窗门限 [gapLimitMs]（不是写死 500ms）：
     *   · 直连 500ms 一帧 ⇒ 上限至少 3s，正常抖一两帧不会被清；
     *   · 稀疏广播 4.5s 一帧 ⇒ 门限学到 11s 左右，正常广播不会被误清；
     *   · 真断联/停采 ⇒ 恢复首帧本身就带 frameAfterGap，直接清零（见下方计数处）。
     */
    @Volatile private var lastResumeHitAt: Long = 0L

    /**
     * ★★★ 3.26.192：判定否决日志的限频状态（QL-20261210-005 建议）。
     *
     * 数值上穿成立但被 crossedNear 的门拦掉时打一条否决日志；
     * 贴线抖动可能连续多帧同因 ⇒ 同原因 10s 一条，原因切换立即打。
     * 纯核对：只打日志，不参与任何判定。
     */
    @Volatile private var lastVetoSig: String = ""
    @Volatile private var lastVetoAt: Long = 0L

    /**
     * ★★★ 3.24.46（用户 2026-11-19「我不是说过媒体采集后出现的信号在解锁线上方不动作吗？
     *   为什么还能发生？」）：**「这次采集恢复是不是媒体蓝牙断开拉起的」**。
     *
     * 用户 2026-11-17 定的「停止采集后 1 分钟内 / 无信号 1 分钟后，突然出现的信号在解锁线
     * 上方要发解锁」（3.24.06 / [resumeFirstHit]）说的是**人从远处回来**那种恢复。
     * 而「媒体蓝牙断开」拉起的恢复完全是另一回事 —— 那是**熄火**：
     * 车机断电 ⇒ 车机蓝牙断 ⇒ 以「蓝牙连着」为前提的停采（临时下车 / 媒体抑制）解除 ⇒
     * 采集恢复。此刻人可能还坐在车里，手机就在车机旁边，信号**必然**在解锁线上方 ——
     * 这时按「恢复直通」开门，就是「人在车里熄火，车自己解了锁还布防等拉门启动」。
     *
     * ⇒ 媒体断开拉起的这次恢复，[resumeFirstHit] 整段不成立（只禁用这条直通，
     *   常态阈值通道不受影响：真要走远再回来，信号会先掉下去再上穿）。
     *
     * ⚠ 判据是**两件事同时成立**（见下方计算处）：
     *   ① 这次解除的是「媒体连着」那条停采判据（AutoPause.pausedByMedia）；
     *   ② 最近一次车机蓝牙断开就在刚才。
     *   只看 ② 会误伤：深睡时 ACL 广播会迟到几十秒甚至几分钟才投递，一次**跟断开无关**的
     *   恢复（WiFi 停采恢复 / 系统冻结后唤醒）也会被扣上「媒体断开」的帽子，
     *   那就正好打死 3.21.54（走出 WiFi 覆盖要能开门）与 3.24.06（息屏 27 分钟后到车边要能开门）。
     */
    @Volatile private var resumeFromMediaLost = false

    /**
     * 判断「这次恢复是不是媒体断开拉起的」时，往前看多久。
     *
     * ⚠ 这是**关联性**窗口，不是行为窗口 —— 只用来回答「刚断过吗」，
     * 不参与「解不解锁」的时间判定。60 秒覆盖「断开 → 停采解除 → 服务起来 → 首帧」
     * 这条链的任何正常延迟；再久就说明这次恢复跟断开没关系了。
     */
    private val RESUME_MEDIA_LOST_LINK_MS = 60_000L

    // ★★ 3.14.30 扫描器健康探针（见 ensureScanAlive / restartScanning）：
    //   lastAnyCbAt   —— 最后一次收到**任意** BLE 扫描回调的时刻（不分是不是目标车机）。
    //                    用 null 过滤器扫全量时，周围只要有 BLE 设备就会持续刷新它，
    //                    所以它是「scanner 到底还在不在工作」的直接证据。
    //   lastScanStartAt —— 最近一次启动扫描的时刻，作为 lastAnyCbAt 还没被写过的兜底基准。
    //   lastScanRebuildAt —— 最近一次强制重建扫描的时刻（节流用）。
    @Volatile private var lastAnyCbAt = 0L
    @Volatile private var lastScanStartAt = 0L
    @Volatile private var lastScanRebuildAt = 0L


    // ★ 3.16.72：原 `gattRescanPendingAt`（待主动重挂扫描的时刻）已随
    //   maybeRescanAfterGatt / onGattSessionFinished 整条链删除 —— 纯直连下没有扫描可重挂。

    // ★★ 3.14.34（用户：「App 打开时通知正常，一划掉就不正常」）：
    //   加这个之前，**扫描注册失败是完全静默的** —— `ScanCallback` 只实现了 onScanResult，
    //   没实现 onScanFailed。系统拒绝注册（最常见 errorCode=2
    //   SCAN_FAILED_APPLICATION_REGISTRATION_FAILED，同时最多 5 个扫描注册）
    //   时我们既不知道、也不重建，表现就是「服务活着、通知正常、但永远扫不到车」。
    @Volatile private var lastScanFailCode = 0
    @Volatile private var lastScanFailAt = 0L

    // ★★★ 3.14.183：注册失败**冷却到什么时候** + 失败日志上次落盘时刻
    //   （见 [SCAN_REG_FAIL_COOLDOWN_MS] 的完整根因）。默认 0 = 从未失败 = 全部门控恒 false。
    @Volatile private var scanRegFailCooldownUntil = 0L
    @Volatile private var lastScanFailLogAt = 0L

    // ★★★ 3.14.36：「开扫零回调」这条规则已经重建过几次。收到任何广播即清零（见 onScanResult）。
    @Volatile private var warmupRebuildCount = 0

    /**
     * ★ 3.24.05：**这一次扫描是什么时候注册成功的**（[ensureContinuousScan] 里写）。
     *
     * 只服务于「注册着但零投递」这条自愈判据 —— 和 [lastAnyCbAt] 取 max 当基准：
     * 刚注册还没收到帧时用注册时刻起算，收到帧之后改用收帧时刻起算。
     */
    @Volatile private var scanRegAt = 0L

    /**
     * 已注册的扫描连续这么久**一帧都没收到** ⇒ 判定被系统静默停掉，强制重挂。
     *
     * 现场依据（diag-20261117-075526，小米 14 Ultra / Android 16）：07:27:13 息屏 →
     * 07:54:30 之间 27 分钟 `fnlTotal` 恒为 0，连「别的 BYD 车」的帧都没有；
     * 同一时段 61 次重建全部「建连 5000ms 零回调」。07:54:30 重挂一次，当分钟就 39 帧
     * ⇒ 重挂本身是有效的，问题只是**等太久**。
     *
     * ★ 3.24.09 退回 8 分钟（3.24.06 曾缩到 90 秒，已撤）：
     *   07:29 看门狗把服务整个重建过（启动 #5/#6/#7，扫描必然重挂），之后依然 0 帧 ——
     *   说明息屏下重挂也救不回来，90 秒一次只是整夜空转烧射频。
     *   ⚠ 仍要求「曾经收到过帧」—— 附近真空旷时重挂多少次都没用，只会白烧配额。
     */
    private val SCAN_ZERO_CB_REBUILD_MS = 8 * 60_000L

    /**
     * ★ 3.14.35：**扫描注册当前是否有效**。
     *
     * 用来区分两种「收不到数据」：
     *   · `scanRegistered == true` 却收不到 ⇒ **环境问题**（附近真的没有 BLE 广播）；
     *   · `scanRegistered == false`        ⇒ **注册/权限问题**（系统没让我们扫）。
     * 两者的排查方向完全不同，通知上必须能分开。
     */
    @Volatile private var scanRegistered = false

    // ★★★ 3.20.76：扫描漏斗计数 —— 区分「车不在附近」与「帧被静默丢掉」（今日云端日志分析印证：
    //   79% 诊断采样「源=无」，需漏斗才能分辨是车真不在、还是扫描侧把帧吞了）。每 60s 汇总一行。
    @Volatile private var fnlTotal = 0L
    @Volatile private var fnlHit = 0L       // 真身命中本车
    @Volatile private var fnlRejMac = 0L    // 地址/真身不符（别的比亚迪车）被拒
    @Volatile private var fnlRejOther = 0L  // 不像 BYD 被拒
    @Volatile private var lastFunnelLogAt = 0L

    // ★★★ 3.14.36：改成**可重建**的回调实例。
    //
    //   原来是一个 `val` 实例用到底，`restartScanning()` 里 `stopScan(同一个实例)`
    //   紧跟着再 `startScan(同一个实例)` —— Android 的 BluetoothLeScanner 是按
    //   callback **对象**索引内部注册表的：同一个实例在 stop/start 贴太近（同一毫秒级）
    //   时，栈会把它当成"重复注册"直接吞掉（既不回调、也不报 onScanFailed）。
    //   表现就是用户截图那种「开扫 41 秒、一条广播都没有、但一切显示正常」。
    //   每次重建换一个全新实例，从根上绕开这个坑。
    @Volatile private var scanCallback: ScanCallback = buildScanCallback()

    private fun buildScanCallback(): ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            // ★★★ 3.16.x（用户定案「托管扫描」）：主体已抽到外层方法 consumeScanResult ——
            //   托管扫描（BleOffloadReceiver）收到结果时走同一段，判定链完全共用，不产生第二套逻辑。
            consumeScanResult(result)
        }

        /**
         * ★★ 3.14.34：**扫描注册失败回调（之前完全缺失）**。
         *
         * 这是「服务活着、通知正常、却永远扫不到车」最隐蔽的一种成因：
         * 系统**拒绝**了 startScan 的注册，于是回调一条都不会来，
         * 而我们的所有自愈判据（lastAnyCbAt 变旧）要等 120 秒才反应，
         * 期间通知还显示「等待车机」—— 看起来像"车不在附近"，其实是扫描根本没注册上。
         *
         * errorCode 含义（android.bluetooth.le.ScanCallback）：
         *   1 SCAN_FAILED_ALREADY_STARTED      已有一个相同的注册
         *   2 SCAN_FAILED_APPLICATION_REGISTRATION_FAILED  **注册超限**（全系统最多 5 个）或权限问题
         *   3 SCAN_FAILED_INTERNAL_ERROR       蓝牙栈内部错误
         *   4 SCAN_FAILED_FEATURE_UNSUPPORTED  硬件不支持
         *   5 SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES 硬件资源耗尽
         *
         * 记下来 → [ensureScanAlive] 见到失败会**立即**重建，不等 120 秒。
         */
        override fun onScanFailed(errorCode: Int) {
            // ★★★ 3.14.131：errorCode==1（SCAN_FAILED_ALREADY_STARTED，"已有相同注册"）
            //   **不是失败** —— 它恰恰说明我们想要的注册**已经生效**（系统按 callback 对象 +
            //   filter/settings 判重，回这个码即"你要的那份已经在跑了"）。
            //   真因链：probeRealRssi→quickScanRssi 曾复用本回调做短扫；持续扫描在跑时
            //   用同一实例再 startScan 相同 filter ⇒ 系统回本码；旧逻辑把它当失败
            //   ⇒ ensureScanAlive() 立即 restartScanning()，反把**工作着的扫描停掉**
            //   ⇒ 通知一直「注册未生效（正在自动重建）」无限循环。
            //   （3.14.131 已把短扫隔离到独立 probeScanCallback，本码正常不会再出现；
            //     万一某些 ROM 仍投递，也必须当正常，绝不触发重建。）
            if (errorCode == 1) {
                scanRegistered = true
                log("ℹ 蓝牙扫描已是相同注册（errorCode=1）→ 视为正常，不重建")
                return
            }
            val nowFail = System.currentTimeMillis()
            lastScanFailCode = errorCode
            lastScanFailAt = nowFail
            lastAnyCbAt = 0L
            /* ★ 审查报告2-2（3.26.207）：startScan 入队时乐观置了 scanRegistered=true（5149），
               系统异步回 onScanFailed 时必须翻回来 —— 否则所有"扫描活着吗"的判据全被
               这个假注册骗住：走近解锁依赖广播判定，扫描其实没注册上，失效要拖满整个
               冷却窗（分钟级）才被自愈兜住。冷却闸（下面那行）已经挡住了重试风暴，
               这里翻转是安全的。 */
            scanRegistered = false
            // ★★★ 3.14.183：**进入冷却** —— 冷却期内 [ensureContinuousScan] /
            //   [lowPowerWindowScan] 都不再调 startScan。系统已经明确拒绝，
            //   逐个撞墙只会 2 条/秒地刷日志、把日志窗口和 relay 一起打爆
            //   （见 [SCAN_REG_FAIL_COOLDOWN_MS] 的完整根因与现场数据）。
            scanRegFailCooldownUntil = nowFail + SCAN_REG_FAIL_COOLDOWN_MS
            val why = when (errorCode) {
                2 -> "注册超限（系统同时只允许 5 个扫描）或权限不足"
                3 -> "蓝牙栈内部错误"
                4 -> "硬件不支持该扫描参数"
                5 -> "蓝牙硬件资源耗尽"
                else -> "未知错误"
            }
            // ★★★ 3.14.183：日志降噪 —— 同一 errorCode 每 [SCAN_FAIL_LOG_GAP_MS] 只记一条。
            //   改前实况：同一秒 195 条一模一样；`unbound-anon0003` 一次上传 600 行里
            //   550 行是它，把版本号/机型/真正有用的行全挤出了上传窗口（relay 也被打爆）。
            if (nowFail - lastScanFailLogAt >= SCAN_FAIL_LOG_GAP_MS) {
                lastScanFailLogAt = nowFail
                log(
                    "✗ 蓝牙扫描注册失败（errorCode=$errorCode，$why）→ 已进入 " +
                        "${SCAN_REG_FAIL_COOLDOWN_MS / 1000}s 冷却（冷却期内不再重试注册；" +
                        "同一错误在此期间不重复记录）"
                )
            }
        }
    }

    /**
     * ★★★ 3.16.x（用户定案「托管扫描」）：**扫描结果的统一消费入口**。
     *
     *   · 进程内扫描回调（buildScanCallback）与**托管扫描**（offloaded PendingIntent scan，
     *     结果经 BleOffloadReceiver 转来）**共用本方法** —— 两条通道喂同一条判定链，
     *     不存在第二套逻辑；
     *   · ⚠ 仅应在**主线程**调用：进程内回调在 BLE 回调线程直接进来（本版现状如此），
     *     托管路径由 onOffloadScanResults 统一 post 到主线程 —— 两条路径都会读写本实例的
     *     lastAdvRssi / advFrameTimes 等字段，必须串行，否则判定链被并发污染。
     */
    /**
     * ★★★ 3.21.83（用户 2026-11-09）：「低频扫描 这个是 BLE5 强制开启，和普通用户有什么关系？」
     *
     *   **车机世代**由广播本身决定，与用户设置无关 —— 在**第一次认出本车**时判一次、落盘
     *   （扫码绑定那一刻就会走到这里，所以不需要额外加一轮判定）：
     *     · `ScanRecord.isLegacy == false`                  ⇒ 车机在发 BLE5 扩展广播
     *     · serviceUuids 含 `00003008-427D-…`（新服务 UUID）⇒ 同一类车机
     *   任一命中记 "5"；否则记 ""（传统广播）。**普通用户完全不受影响。**
     *
     *   为什么必须判：BLE5 车机息屏后进程被冻得更早，没有一路常驻低频扫描喂活，
     *   靠近解锁的第一帧会丢 —— 这类车只能强制开，让用户关掉等于把人关在车外。
     *
     *   幂等：与已落盘的值一致就直接返回，不刷日志。
     */
    private fun noteCarGeneration(result: ScanResult) {
        val rec = result.scanRecord ?: return
        val is5 = try {
            // ⚠ `ScanRecord.isLegacy` 在本工程的 compileSdk 下解析不到（Kotlin 不认这个布尔 getter），
            //   这里走**反射**取 —— 拿不到就当 false，绝不让它影响判定的主路径。
            val extAdv = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && try {
                !(rec.javaClass.getMethod("isLegacy").invoke(rec) as Boolean)
            } catch (_: Throwable) { false }
            val newUuid = rec.serviceUuids?.any {
                val u = it.uuid
                u == com.qinl.car.pub.bluetooth.BydBleSignClient.BYD_SERVICE_UUID_NEW ||
                    u == com.qinl.car.pub.bluetooth.BydBleSignClient.BYD_SERVICE_UUID_NEW16
            } == true
            extAdv || newUuid
        } catch (_: Throwable) { false }
        /* ★★★ 3.25.08：传统广播这一档改成落盘 `"3"`（以前是空串）。
           为什么不写空串：空串同时代表「传统」和「还没判定过」，示波器右上角要显示
           `BLE3` / `BLE5` 时无法区分 —— 新装用户在扫到车之前会被标成 BLE3，截图就误导人。
           现在三态清楚：`"5"` / `"3"` / 空串（未判定）。[CredentialManager.isBle5Car] 只认 "5"，
           其它逻辑不受影响。 */
        val want = if (is5) "5" else "3"
        val cur = try { CredentialManager.get(CredentialManager.BLE_CAR_GEN, "") } catch (_: Throwable) { "" }
        if (cur == want) return
        try { CredentialManager.put(CredentialManager.BLE_CAR_GEN, want) } catch (_: Throwable) { return }
        log(
            // ★ 3.24.21：BLE5 强制的现在只剩「稀疏采样档」（keepAliveLowScan）；
            //   用户那个开关改走 3.15 常驻扫描档，两者互不影响。
            if (is5) "✓ 车机世代：BLE5（扩展广播 / 新服务 UUID）→ 稀疏采样强制开启（用户开关是另一套 3.15 档）"
            else "✓ 车机世代：BLE3（传统广播）→ 稀疏采样按需触发；3.15 常驻扫描档按用户开关"
        )
    }

    private fun consumeScanResult(result: ScanResult) {
            // ★★★ 3.21.23（diag-215929 实证）：**休眠态一律丢弃扫描帧**。
            //   现场 21:55:57 定时停采进休眠 → 21:56:03 一帧车机广播就把直连重新拉起来、
            //   21:56:06 又 LIVE —— 休眠形同虚设。原因是休眠只停了「谁去消费」，没堵「帧还能进来」。
            //   这里是最窄的入口（进程内 + 托管两条通道最后都汇到这里），堵它一处即可。
            if (idleMode) return
            // ★ 3.14.30：先无条件记账 —— 哪怕这台设备不是我们的车，
            //   它也证明了「扫描器此刻确实在工作」。
            lastAnyCbAt = System.currentTimeMillis()
            fnlTotal++   // ★★★ 3.20.76：漏斗「收到一帧」计数
            sLastAnyCbAt = lastAnyCbAt   // ★ 3.15.80：镜像到静态量，供诊断面板跨实例读取
            // ★ 3.14.34：收到回调 = 扫描注册已经好了，把失败标记清掉。
            lastScanFailCode = 0
            // ★★★ 3.14.36：只要收到过哪怕一条广播，扫描链路就是通的 ⇒
            //   「开扫零回调」的重建预算恢复满格（否则跑满 5 次后就再也不提前重建了）。
            warmupRebuildCount = 0
            val device = result.device ?: return
            val rssi = result.rssi
            val name = device.name ?: "未知"
            val mac = device.address ?: ""

            val targetMac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "")
            // ★★★ 3.15.67：车机「真身」——比亚迪车机把自身 6 字节 MAC 写进广播的厂商数据里
            //   （实测 raw=…07FF D3 54 DA 57 FA AD）。广播**地址**是随机的、会变；真身不变
            //   ⇒ 它是唯一可靠的身份，云端 bluetoothMacAddress 给的就是它。
            val advId = com.qinl.car.pub.bluetooth.BydBleSignClient.mfrIdentityMac(result.scanRecord)
            val identityMac = CredentialManager.get(CredentialManager.BLE_CAR_IDENTITY, "").trim()
            // ★★★ 3.20.77：广播「车Id/VIN 维度」(官方 L3) —— 厂商 payload 完整十六进制。
            //   仅当配置了 prox.boundCarIdHex / prox.allowedCarIds 才参与判定；未配置则恒为空串、
            //   走原 MAC真身 匹配，对现有用户**零行为变化**。
            val advCarIdHex = com.qinl.car.pub.bluetooth.BydBleSignClient.mfrPayloadHex(result.scanRecord)
            val boundCarIdHex = try { com.qinl.car.pub.AdvancedConfig.text("prox.boundCarIdHex") } catch (_: Throwable) { "" }.trim().lowercase()
            val allowedCarIds = try { com.qinl.car.pub.AdvancedConfig.text("prox.allowedCarIds") } catch (_: Throwable) { "" }
                .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val carIdConfigured = boundCarIdHex.isNotEmpty() || allowedCarIds.isNotEmpty()

            // ★★★ 3.16.71：`looksBydForList` 仅用于下面「真身匹配失败时是否按名字兜底」的判断
            //   —— 原「收进发现表供用户点选」链路已随 CDM / 手动选车机一起删除。
            val looksBydForList = com.qinl.car.pub.bluetooth.BydBleSignClient.looksLikeBydCar(
                name,
                result.scanRecord?.serviceUuids?.map { it.uuid },
                result.scanRecord?.manufacturerSpecificData?.let { d ->
                    (0 until d.size()).map { d.keyAt(it) }
                }
            )

            if (targetMac.isNotEmpty()) {
                // ★★★ 3.14.139：**只认本车**（原先是「MAC 或名字匹配，任一即放行」）。
                //   原因：filter 已放宽到比亚迪通用 UUID，附近**别的比亚迪车**（名字同样叫
                //   `BYD BLE3`）会被一并收进来；名字兜底会把它们**当成本车**写进 RSSI/lastSeenAt
                //   ⇒ 判定链被污染 ⇒ 车里出现「1 分钟内 8 次锁车又 8 次解锁」的反复横跳
                //   （2026-10-05 19:01~19:03 实测）。MAC 是本车唯一可靠的身份。
                // ★★★ 3.15.67：但**车机的广播地址会变**（随机地址），所以身份改按「真身」认：
                //   地址等于绑定地址  或  广播里的真身等于绑定地址/已记的真身  ⇒ 都是本车。
                var macMatch = mac.equals(targetMac, ignoreCase = true) ||
                    (advId.isNotEmpty() && (
                        advId.equals(targetMac, ignoreCase = true) ||
                            (identityMac.isNotEmpty() && advId.equals(identityMac, ignoreCase = true))
                        ))
                // ★★★ 3.20.77：车Id/VIN 维度 (官方 L3)。作为 MAC真身 之外的**第二身份因子**：
                //   配置后，**MAC 或 车Id前缀 任一命中即本车**（与官方「任一即放行」一致），
                //   MAC 未知/变化但车Id在，也能认；两者都不中才拒。未配置时 carIdConfigured=false，
                //   advCarIdHex 不参与，行为与原版完全一致。
                if (!macMatch && carIdConfigured && advCarIdHex.isNotEmpty()) {
                    val carIdMatch = (boundCarIdHex.isNotEmpty() && advCarIdHex.startsWith(boundCarIdHex)) ||
                        (allowedCarIds.isNotEmpty() && allowedCarIds.any { advCarIdHex.startsWith(it) })
                    if (carIdMatch) {
                        // 记录一次「经车Id维度认出本车」，便于排障时确认 carId 维度在生效。
                        log("✓ 车Id维度认出本车（MAC未直接命中，但车Id前缀匹配：${advCarIdHex.take(12)}…）")
                        macMatch = true
                    }
                }
                //   ⚠ targetMac 为空（还没认车）时走下面的 looksLikeBydCar + 发现表，不受影响。
                if (!macMatch) {
                    fnlRejMac++   // ★★★ 3.20.76：漏斗「地址/真身不符被拒」
                    // 3.21.27 曾在这里把别车广播「收进环境源表」供多发射器融合用；
                    //   3.23.51 多发射器整条链删除（现场 0 次识别到第二个发射器，纯空转），
                    //   现在这里只剩**限流打一行日志**，不影响任何判定。
                    val n = System.currentTimeMillis()
                    if (n - lastMacMismatchLogAt >= 60_000L) {
                        lastMacMismatchLogAt = n
                        log("· 已忽略别的比亚迪车广播：实际=$mac（目标=$targetMac" +
                            (if (advId.isNotEmpty()) "，其真身=$advId" else "") + "）")
                    }
                    return
                }
                // ★ 3.21.83：认出本车 ⇒ 顺手判一次「车机世代」（BLE5 车要强制常挂低频扫描）。
                //   放在这里而不是绑定流程里，是因为扫码绑定那一刻扫到的也是这条路径。
                noteCarGeneration(result)
                // ★★★ 3.15.85（P3）：观察该车机是否用**静态广播地址**（广播地址 == 绑定地址）。
                //   静态 ⇒ 进程内扫描可改用 MAC 单过滤（入口干净、不再收别的比亚迪车）；
                //   随机 ⇒ 只能继续用服务 UUID 过滤（MAC 过滤对随机地址会一条都扫不到）。
                noteMacFilterUsable(mac.equals(targetMac, ignoreCase = true))
                // 命中、但当前地址 ≠ 绑定地址 ⇒ 车机换了广播地址：把绑定地址跟到活地址。
                if (!mac.equals(targetMac, ignoreCase = true) && mac.isNotEmpty()) {
                    log("✓ 认出本车（真身 ${advId.ifEmpty { identityMac }} 匹配）：广播地址 = $mac → 跟随更新")
                    rebindToLiveAddress(mac, advId.ifEmpty { identityMac })
                }
            } else {
                if (!looksBydForList) {
                    fnlRejOther++   // ★★★ 3.20.76：漏斗「不像 BYD 被拒」
                    // ★ 3.15.67：未认车时，把「不像 BYD、但信号够强」的设备也采样一次（限频），
                    //   专为抓 U8 这类**新广播特征**的车机 —— 否则它们连一行证据都不留，
                    //   "扫不到车"就永远无从定位（原来直接 return）。
                    if (rssi in -85..-1) dumpUnknownDevice(result)
                    return
                }
                // ★ 3.21.83：还没绑定 ⇔ 正在扫码绑定，正是判「车机世代」的时机。
                noteCarGeneration(result)
                noteCandidate(mac, name, rssi)
            }

            // ★★★ 3.20.76：漏斗「命中本车」计数 + 每 60s 汇总（区分车不在 vs 帧被吞）
            fnlHit++
            run {
                val nowF = System.currentTimeMillis()
                if (nowF - lastFunnelLogAt >= 60_000L) {
                    lastFunnelLogAt = nowF
                    val t = fnlTotal; val h = fnlHit; val rm = fnlRejMac; val ro = fnlRejOther
                    if (t > 0) {
                        log("扫描漏斗(60s)：帧=$t 命中本车=$h(${(h * 100 / t)}%) 拒MAC/别车=$rm 拒非BYD=$ro")
                    }
                    fnlTotal = 0; fnlHit = 0; fnlRejMac = 0; fnlRejOther = 0
                }
            }

            // ★ 3.14.111：真实 BLE RSSI 恒为负；127/正数/0 都是无效哨兵（曾被当超强信号误解锁）。
            // ★★★ 3.14.126：同时记「新帧」—— frameSeq / lastFrameAt 是判定链判断
            //   「这一轮到底有没有收到新数据」的唯一依据（见 evaluateProximity 的喂样本条件与帧新鲜门）。
            // ★★ 3.15.92 纯广播模式：判定源 = 本车广播 RSSI，写入 targetRssi 供判定与界面。
            //   （历史注：3.14.143 曾令 lastRssi 专属「连接态」、由 GattProbe 每秒写入——GattProbe 已删，描述作废。）
            //   否则未连接时界面会在「广播值 ↔ 无读数」之间来回闪。
            // ★★★ 3.20.82：非法帧仍写 [RSSI_INVALID]（100）标记「这一帧不能用」，
            //   但下游只认 `in -127..-1`，100 和 [RSSI_NO_SAMPLE] 一样都进不了任何读数位。
            targetRssi = if (rssi in -127..-1) rssi else RSSI_INVALID
            // ★★★ 3.15.90：真身命中 ⇒ 广播 RSSI 进缓存（未连接时判定源回退用，见 ADV_FALLBACK_MS）。
            if (rssi in RSSI_VALID_MIN..-1) {
                lastAdvRssi = rssi
                lastAdvHitAt = System.currentTimeMillis()
                /* ★★★ 3.24.41：逐路记账 —— 5 个发射器各存一份，判定取最强（见 carAdvBest）。 */
                if (mac.isNotEmpty()) {
                    /* ★★★ 3.24.83（用户 2026-11-21「82 版本选了最弱的蓝牙」）：
                       **改回按广播地址建路，撤销 3.24.73 的「按真身合并」。**
                       合并后 5 根天线的样本交错进同一条序列，[EmitterSample] 的 3 点中位数
                       变成了跨天线取中位数 —— 任意 3 帧里最强的那两根每次都被投票投掉，
                       判定线于是长年贴在 -80（诊断包 diag 3.24.82 的形状：
                       `各路=BE1B:-80@0s★` + 蓝点里零星 -56）。
                       详见 [carAdvBest] 的注释。
                       ⚠ 地址轮换也没问题：每换一个地址就是一条新路，取最强照样拿到最好的那帧；
                         旧路 6 秒后自然失活（[EMITTER_FRESH_MS]），不会无限增长。 */
                    val key = mac.uppercase()
                    val em = carEmitters[key]
                    if (em == null) {
                        carEmitters[key] = EmitterSample(rssi, lastAdvHitAt).also { it.push(rssi) }
                    } else {
                        em.at = lastAdvHitAt
                        em.push(rssi)
                    }
                    /* ★ 3.24.83：上限从 12 提到 24 —— 按地址建路后，轮换会留下更多短命路。 */
                    if (carEmitters.size > 24) {
                        carEmitters.entries.removeIf { lastAdvHitAt - it.value.at > 60_000L }
                    }
                }
                // ★★★ 3.21.04（用户 2026-11-04「大量人在车边却显示待命」）：
                //   **扫到本车 = 本车此刻就在射频范围里** —— 这是最硬的在场证据，必须拿它
                //   去驱动连接。改造前这里只更新 RSSI/判定，**不做任何连接动作**；
                //   而已绑定用户广播扫描默认是停的（3.16.70），连接只剩 autoConnect 托管一条路，
                //   托管在息屏/Doze 下不落地 ⇒ 人在车边也永远停在 WAIT_RETRY（界面「待命」）。
                //   现场：849 台设备 193 台全天 0 次连接，单台重挂 446 次仍 0 次。
                //
                // ★★★ 3.23.98（用户 2026-11-16「耗电呢？」）：
                //   **必须加 RSSI 门槛，否则这版会变成连接风暴。**
                //   `BleDirectSession` 侧 `CONNECT_HANG_MS=5s`：建连 5 秒零回调即销毁重建；
                //   而本处「命中即重建」的节流只有 `DISCOVER_NUDGE_GAP_MS=2s`。
                //   稀疏采样是 4.5s 一帧 ⇒ 每一帧都在 2s 节流窗之外 ⇒ **每 5 秒重建一次**，
                //   原来的退避节奏是 26 秒一次（41 次 / 18 分钟）—— 5 倍连接尝试，比扫描本身耗电得多。
                //   门槛取 -85：人在车边（-50~-80）照常催连；只是楼上/楼下那种 -88~-100 的远端残帧
                //   不再去撞控制器。**判定链不受影响**：下面 lastAdvRssi / lastAdvHitAt 照样写，
                //   该判 FAR 判 FAR、该锁车锁车，只是不再拿它去发起连接。
                if (rssi >= ADV_CONNECT_MIN_RSSI) {
                    try { com.qinl.car.pub.bluetooth.BleDirectSession.onCarDiscovered(rssi) } catch (swE: Throwable) { AppLog.swallow("ble.scan:6257", swE) }
                }
                // ★★★ 3.16.x 事件驱动：本车新帧 ⇒ 记帧时间（帧率诊断）+ **立即投递判定**
                //   （不再等主循环 500ms 轮询；判定在被投递到主线程后执行）。
                advFrameTimes.add(lastAdvHitAt)
                postJudge()
                // ★ 3.16.12（用户「删除关于媒体蓝牙的信号检测」）：
                //   媒体侧已**完全不再读 RSSI**（3.16.11 的 feedMainScan 调用已删）——
                //   本路（车钥匙主扫描）只服务车钥匙判定；媒体抑制只看 A2DP 连接态
                //   （见 [MediaBtProbe.inCar]），与本路的 RSSI 没有任何关系。
            }
            // ★ 3.14.27：记录「最近一次真命中」的时刻 —— 判定链的新鲜度基准，
            //   也是「人在不在附近」的唯一可信依据（见 evaluateProximity）。
            //   ⚠ 这里**不再 pushState()**：持续扫描时 callback 会每几十~几百毫秒回调一次，
            //     逐个推送会把 WebView 打爆；改由主循环每轮统一推一次。
            // ★ 3.14.137：车机广播采样（限频 30s，纯诊断，不碰任何状态/判定）
            dumpAdvertisement(result)
            markSeen()
            // ★★★ 3.15.92（纯广播模式）：扫到只取 RSSI（上面已进 lastAdvRssi），不再拉 GATT 探针。
    }

    /** 把最新 RSSI/状态即时推给界面（WebBridge → JS onBleState） */
    private fun pushState() {
        persistProximityState()   // ★ 3.15.44：状态变化即落盘（方案 A）
        for (l in stateListeners) {
            try { l(lastRssi, proximityState, handshakeVerified) } catch (swE: Throwable) { AppLog.swallow("ble.scan:6282", swE) }
        }
        // ★ 3.14.31：顺手把前台通知也刷成最新实测值（2 秒节流）。
        //   这样「通知栏/锁屏上信号在跳」本身就是「后台真的在工作」的证据。
        refreshNotification()
    }

    /**
     * ★★★ 3.15.44（方案 A）：服务重建时读回上次的靠近状态。
     *
     *  · 有记录且未过期（≤ [PROX_STATE_RESTORE_MAX_MS]）⇒ 恢复为 NEAR / FAR；
     *  · 无记录 / 已过期 / 值非法 ⇒ 保持 UNKNOWN（并打日志说明）。
     *
     *  为什么必须做：`currentState` 是实例变量，重建即归 UNKNOWN，
     *  于是第一轮就把「你现在在不在车边」当成一次**全新的**走近/走远事件 → 误触发。
     */
    private fun restoreProximityState() {
        try {
            val name = statePrefs.getString(KEY_PROX_STATE, null) ?: return
            val at = statePrefs.getLong(KEY_PROX_STATE_AT, 0L)
            val age = System.currentTimeMillis() - at
            if (at <= 0L || age < 0L || age > PROX_STATE_RESTORE_MAX_MS) {
                log("靠近状态未恢复（保存于 ${age / 1000}s 前，超过 ${PROX_STATE_RESTORE_MAX_MS / 1000}s）→ 重置为 UNKNOWN")
                return
            }
            currentState = try { State.valueOf(name) } catch (_: Throwable) { return }
            /* ★★★ 3.21.59（用户「部分用户偶发：锁车线以下信号消失不锁车」）：
               **FAR 不恢复**。FAR 是吸收态 —— 只有「看到强信号」才能出去（见状态归位），
               而信号消失时 judged=null，归位条件永远不成立 ⇒ 一旦恢复 FAR 就永久不锁车。
               落盘 FAR 最多只是「10 分钟前走得远」，不是本轮证据；恢复成 UNKNOWN 才能重新判。 */
            if (currentState == State.FAR) {
                currentState = State.UNKNOWN
                proximityState = "未知"
                log("靠近状态恢复：落盘为 FAR（保存于 ${age / 1000}s 前）→ 降级 UNKNOWN" +
                    "（FAR 是吸收态，直接恢复会导致「信号消失后永久不锁车」）")
                return
            }
            /* ★★★ 3.23.98（用户 2026-11-16「红米 K50/K70、华为部分机型 息屏靠近不解锁」）：
               **恢复出来的 NEAR 不是本轮判的，必须给它一次「重新证明自己」的机会。**

               现场（diag-20261113-222626，27 个包里唯一「零解锁」的那个）：
                 服务重启 → 读到 10 分钟内的 NEAR → currentState = NEAR；
                 人走到车边，信号 -48~-58 全程在两条阈值上方 ⇒ 四条通路全灭：
                   · `crossedNear`    要「从下往上穿」—— 首帧就已经在线上方，没有这个过程；
                   · `coldRelocatedHit` 要 `relocatedColdStrong`——只有「状态归位（原状态≠NEAR）」才设，
                     NEAR 根本不归位；
                   · `absRelocatedHit` 要 `relocatedFromFar` 或 30s 内的低帧 —— 空窗期没有采样；
                 同一份日志里的成功对照（20261116-083337）：08:31:21 归位（原状态=UNKNOWN）
                 → 08:31:24 冷启动补判 → 解锁。**UNKNOWN 有补判，NEAR 没有。**

               修法（复用 3.23.2 的既有通道，不新增判据）：把 [relocatedNearAt] 定在恢复时刻、
               [relocatedColdStrong] 置真 ⇒ 3 秒后只要仍是强帧（≥ 进入阈值 + COLD_RELOCATE_HOLD_DB）
               就补判一次解锁。风险面与 3.23.2 相同 —— 服务重启时人正好坐在车里，多解一次锁，
               无实际危害（注释见 [relocatedColdStrong]）。 */
            if (currentState == State.NEAR) {
                relocatedNearAt = System.currentTimeMillis()
                /* ★★★ 3.24.39：把「人在近侧」证据一起接过来 —— 落盘的 NEAR 本身就是
                   「≤ 10 分钟前人在车边」的证据（[KEY_PROX_STATE_AT] 的落盘时刻即上限）。
                   不接的话：人在车里（NEAR）→ 服务被杀重建 → 下车走远 → **永远不锁车**。
                   用落盘时刻而不是 now：证据的年龄必须真实，否则又变成"随时都算近侧"。 */
                nearLineAt = at
                relocatedColdStrong = true
                relocatedFromFar = false
                relocatedFromSuddenGap = false
                log("靠近状态恢复：落盘为 NEAR（保存于 ${age / 1000}s 前）→ 保留状态，但**开放一次补判窗口**" +
                    "（${COLD_RELOCATE_WIN_MS / 1000}s 内出现 ≥ ${COLD_RELOCATE_HOLD_DB}dB 强帧即补判解锁）")
            }
            proximityState = when (currentState) {
                State.NEAR -> "靠近"
                State.FAR -> "远离"
                else -> "未知"
            }
            log("靠近状态已恢复：$currentState（保存于 ${age / 1000}s 前）")
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:6355", swE) }
    }

    /**
     * ★★★ 3.26.60（工单 QL-20261125-001「微动开关只会解锁不锁车」）：
     * **微动按压登记「人在车边」—— 锁车方向的位置前提。**
     *
     * 由 [com.qinl.car.pub.MicroRemoteGate] 在确认按了门把手时回调（0x23/0x28 抓到微动、
     * 断链回执命中、0x23 微动事件直发）。
     *
     * 为什么这是必需的证据：[nearLineAt] 原本只有两个来源 —— 净化值越过锁车线、
     * 状态归位。而微动解锁时手机贴着车门、车身遮挡让直连读数长期停在 -90~-95dBm
     * （现场 QL-20261125-001：16:49:06「净化 -95 ≤ 离开阈值 -85，但本次会话从未确认过
     * 在锁车线上方」），或链路压根没认证上、走的是补发/云端路径。两种情形下净化值都
     * 不可能越过锁车线 ⇒ 位置前提恒空 ⇒ 人走远后不建远离确认窗 ⇒ 自动锁车永不触发。
     *
     * 语义边界：这是**物理动作**证据，不是读数证据 —— 车机报告「微动被按下」
     * 只可能发生在人站在车门边拉把手的时候，比 RSSI 可靠。
     * 它只写时间戳、只放宽锁车方向（让「离开」有机会成立），不触发任何动作，
     * 也不会让车误锁：真正建窗仍要净化值持续低于离开阈值 + 方向/平滑/沉淀全部通过。
     */
    private fun onMicroNearProof(src: String, unlockDir: Boolean) {
        val now = System.currentTimeMillis()
        val prev = nearLineAt
        nearLineAt = now
        try { statePrefs.edit().putLong(KEY_NEAR_PROOF_AT, now).apply() } catch (swE: Throwable) { AppLog.swallow("ble.scan:6380", swE) }
        /* ★★★ 3.26.93（工单 QL-20261127-007「微动解锁，方案2，云端，远离不锁车」）：
           **解锁方向：把卡在 FAR 的状态归位成 NEAR。**

           现场：判定态分布 `NEAR 4 / FAR 102`，全程 FAR。3.26.60 只补了 [nearLineAt]
           （位置前提），但建远离确认窗的外层条件还有 `currentState != State.FAR`
           ⇒ 前提成立也不会建窗 ⇒ 人走远永远不锁车。

           微动按压是**物理动作**证据（车机报告门把手被按下），比 RSSI 可靠 ——
           人此刻必然在车边，此时还挂着 FAR 就是错判，必须纠正。

           三条边界（缺一条都会引入新问题）：
             · 只翻 FAR→NEAR。UNKNOWN 本来就不挡建窗，不动；已是 NEAR 不动。
             · **不写 [relocatedNearAt]** —— unlockFresh 里有一条
               「relocatedNearAt 120 秒内」恒真，写了会让同一份按压证据在 2 分钟内
               再补判一次解锁（重复开门）。
             · **[nearRearmed] = false** —— 这次「走近」已由微动动作本身体现，
               不许 0x23 的同一帧再触发一次自动解锁；人真离开会跌破离开阈值重新武装。

           不会「解了又锁」：解锁成功 → [UNLOCK_LOCK_SUPPRESS_MS] 8 秒不建窗（已有），
           之后还要过链路沉淀 4 秒 + 方向闸 + 平滑 + 5 秒持续确认，才可能锁车；
           中途开门上车由锁车布防的门位等待接管（3.26.91）。 */
        var flipped = false
        if (unlockDir && currentState == State.FAR) {
            currentState = State.NEAR
            proximityState = "靠近"
            nearRearmed = false
            flipped = true
            /* ★ 3.26.93：归位后 NEAR 会立刻满足断联判锁的前置 —— 而微动按压的常态
               就是车机掐链无帧。用按压时刻起算 8 秒抑制锁车，盖住「云端回包未归」的空窗。 */
            microFlipAt = now
            try { persistProximityState() } catch (swE: Throwable) { AppLog.swallow("ble.scan:6411", swE) }
        }
        /* 限频 30s：一次按压可能同时走 0x23 / 断链 两条路径，日志不必刷两遍。 */
        if (prev <= 0L || now - prev > 30_000L || flipped) {
            log("[靠近前提] ✓ 微动按压（$src）→ 记一次「人在车边」，锁车位置前提已成立" +
                (if (flipped) "；状态 FAR→NEAR 归位（否则远离确认窗永远不建）" else "") +
                "（3.26.60/3.26.93）")
        }
    }

    /**
     * ★★★ 3.26.60：服务重建后把「微动按压」的位置前提读回来。
     *
     * 不读回的话：微动解锁 → 服务被看门狗/系统拉起 → [nearLineAt] 归零 → 人走开仍不锁车。
     * 过期（> [LOCK_NEAR_PREREQ_MS]）的证据不采信，与 [restoreProximityState] 的年龄口径一致。
     */
    private fun restoreNearProof() {
        try {
            val at = statePrefs.getLong(KEY_NEAR_PROOF_AT, 0L)
            if (at <= 0L) return
            val age = System.currentTimeMillis() - at
            if (age < 0L || age > LOCK_NEAR_PREREQ_MS) {
                log("锁车位置前提未恢复（微动按压保存于 ${age / 1000}s 前，超过 ${LOCK_NEAR_PREREQ_MS / 60_000} 分钟）")
                return
            }
            if (at > nearLineAt) nearLineAt = at
            log("锁车位置前提已恢复：${age / 1000}s 前微动按压过（人在车边）→ 走远可以正常建远离确认窗")
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:6438", swE) }
    }

    /** ★★★ 3.15.44（方案 A）：把当前靠近状态 + 时刻落盘，供服务重建时读回。
     *
     * ★★★ 3.21.34：**状态没变就不写盘**（理由见 [PROX_STATE_HEARTBEAT_MS]）。
     *   原来这个方法被 [pushState] 每秒调一次，每次都把含前端 60KB 快照的
     *   `qinl_runtime` 整份重写 —— 这是界面滑动发黏的一个直接来源。
     *
     *   逻辑：状态翻转 ⇒ 立即写；状态不变 ⇒ 每 [PROX_STATE_HEARTBEAT_MS] 补一次时间戳（保证 10 分钟内重建能恢复）。
     *   ⚠ 这两个字段是**实例**变量：服务重建后归零 ⇒ 第一次调用必写，正是需要的。 */
    @Volatile private var lastPersistedState = ""
    @Volatile private var lastPersistAtMs = 0L

    private fun persistProximityState() {
        try {
            val now = System.currentTimeMillis()
            val name = currentState.name
            val changed = name != lastPersistedState
            if (!changed && now - lastPersistAtMs < PROX_STATE_HEARTBEAT_MS) return
            lastPersistedState = name
            lastPersistAtMs = now
            statePrefs.edit()
                .putString(KEY_PROX_STATE, name)
                .putLong(KEY_PROX_STATE_AT, now)
                .apply()
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:6464", swE) }
    }

    /**
     * ★★ 3.14.26 判定（用户 2026-09-27：「防抖改回原来的思路」+「信号要极稳」）：
     *
     * 恢复用户 3.14.10 定案的防抖语义 —— **采 N 次、去掉一个最大一个最小再取平均，
     * 用平均出来的值决定进没进入 / 离没离开**（[RssiDebounce.average]）。
     *
     * 被取代的 3.14.14「一票通过式」有两处致命点，正是「一会锁上一会解开」的根因：
     *   · 走近 = **一票通过** —— 任何一次飙高的野值立刻解锁，而 RSSI 野值极常见；
     *   · 当时采样固定 3 秒/轮、且每轮夹一次 GATT 握手，一轮 6~10 秒，
     *     平均值根本来不及攒，单点事实上成了判据。
     * ★ 3.14.132：去极值平均 / 连续轮确认已全部删除，只保留信号阈值判定。
     *
     * ★★★ 3.15.7（用户 2026-10-09 定案）：**判据从「阈值」整体换成「RSSI 趋势」**。
     *   全部历史沿革（3.14.26 去极值平均 → 3.14.132 只留阈值 → 3.14.143 改连接态 RSSI
     *   → 3.14.144/145 冻结核验与中位窗 → 3.14.196 运动门控）都只在这条注释里留档；
     *   现行实现 = 见下方 ①②③ 三步。
     *
     * 保留的护栏：状态门控（已在「靠近/远离」态不重复动作）+ 控车期间挂起判定（actionBusy）。
     * ★ 3.14.111：蓝牙侧时间冷却全部移除；冷却只保留在云端兜底（见 autoAction）。
     */
    private fun evaluateProximity(roundGapMs: Long = ROUND_MS_APPROACH) {
        // ★★★ 3.14.143（用户 2026-10-06：「去掉广播 专注连接 开始做」）：
        //
        //   广播那条路在连接建立后必然收不到（车机被连着就不广播，3.14.142 实测 3 分钟零收获），
        //   而连接态 RSSI 是每秒一个值、100% 有效、3 分钟零断开、熄屏也照样读。
        //
        //   ★★★ 3.15.92（用户定案「删干净」）：趋势判定已整块删除 —— 判据只剩
        //     阈值方案（进入/离开阈值；3.15.103 起去抖次数也已删，单帧命中），无任何叠加开关。
        if (actionBusy) return           // 直控执行中，本轮跳过

        val now = System.currentTimeMillis()

        // ★★★ 3.16.28：「常连模式」下先把探针拉起来（幂等，MAC 未知时静默等待）。
        //   受限机型（一加/ColorOS）应用层扫描被吞，靠扫描一切皆废；探针走 autoConnect，不看扫描结果。
        //
        // ★★★ 3.16.69（用户 2026-10-21「纯直连版本」）：常连模式下**改由 [BleDirectSession] 接手**。
        //   它包含探针的全部能力（autoConnect 直连 + readRemoteRssi 判距离 + 6s 心跳 + 断线自愈），
        //   并且在同一条连接上把认证也做掉 ⇒ 控车不再建第二条连接、车况也走这条链路。
        //   ⚠ 车机 BLE 是**单连接**：两者绝不能同时连同一台车机（会互相踢），
        //     所以启动直连会话后必须把探针收掉。
        // ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：模式判断删除 ——
        //   恒纯直连 ⇒ 每轮无条件确保直连会话活着（幂等；未绑定车机时它自己静默等待）。
        //   原来还有个 `else 收掉直连` 的分支（用户切回广播模式时用），纯直连下永不成立，删掉。
        try {
            BleDirectSession.ensureStarted(this)
        } catch (_: Throwable) {
        }

        // ── 判定参数（★ 3.15.103：只剩两个阈值 —— 去抖次数/确认轮数已整体删除）──────
        val enterThresholdBase = CredentialManager.getInt(CredentialManager.RSSI_ENTER, DEFAULT_RSSI_ENTER)
        val exitThresholdBase = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)

        /* ★★★ 3.20.62（用户 2026-10-29「加入口袋遮挡自动调节信号值功能」）：
           **有效阈值 = 用户设的基准 − 当前遮挡补偿**。

           只在这一处下移，下游（crossedNear / nearHitAbs / farZone / 日志）全部自动跟着走
           —— 不允许再另开第二套"补偿后的阈值"，
           那必然会出现"某条判据还按老阈值算"的不一致。

           ★ 3.24.17 更正：**只有进场阈值下移，离场阈值不动**（见下面 3.22.22 段）。
             原来这里写「两条一起下移 ⇒ 迟滞带宽度不变」是 3.20.62 的老口径，
             3.22.22 定案「锁车方向不补偿」之后就已经不成立了 —— 现在实际是
             迟滞带**被拉宽**（enter 下移 pocketDb，exit 不动），这本身是想要的效果：
             兜里更容易解锁，但走远锁车仍按物理距离严格判。
           补偿量由 [PocketSense] 自动学习（掏出/塞回的信号差），不是写死值。 */
        val pocketDb = pocketDbEffective()
        // ★★★ 3.20.72（用户反馈「口袋补偿按钮关闭不了」的"实际还在管"那一半）：
        //   关掉开关后必须**彻底不参与判定**。原来 offsetDb()==0 只是不下移阈值，
        //   而 pocketGuard 照样生效 ——
        //     ① pocketGuard：塞兜/掏兜那 3 秒两个方向都不判。
        //   ⇒ 用户"关了"却还能感觉到它在管判定，反馈就成了"关不掉"。
        val pocketOn = try { com.qinl.car.pub.AdvancedConfig.bool("pocket.enable") } catch (_: Throwable) { false }
        /* ★★★ 3.22.22（用户 2026-11-12「口袋模式…默认仅解锁 取消这个选项 锁车不补偿」）：
           「仅解锁」不再是选项 —— 补偿**只作用于解锁方向**，锁车方向永远用基准离开阈值。
           为什么改成固定：兜里锁车本来就该严格按物理距离判，补偿下移阈值只会漏锁；
           而解锁方向遭遮挡才是真痛点。两个方向不可能同时正确，就没有"让用户选"的意义。 */
        val enterThreshold = enterThresholdBase - pocketDb
        /* ★ 3.24.17：清理死分支 —— 3.22.22 之后「仅解锁」不是选项了，
           原来那个 `if (pocketUnlockOnly) ... else 基准 − pocketDb` 的 else 永远走不到。
           现行语义：**离场阈值恒等于用户设的基准值**，口袋补偿只影响进场。 */
        val exitThreshold = exitThresholdBase
        // ★ 3.24.16：记住"生效过的补偿量"，供解除遮挡时把 farBaseJudged 平移回去。
        if (pocketDb > 0) lastPocketDb = pocketDb
        // 翻转（塞进兜 / 掏出）后的一小段"静默期"：这期间信号必然有 10~15dB 台阶，
        // 任何方向的判定都不可信（塞进去会被当成"走远"锁车，掏出来会被当成"走近"解锁）。
        val pocketGuard = pocketOn && now < pocketGuardUntil

        // ── 取样本（★★★ 3.15.92 纯广播模式：唯一判定源 = 新鲜期内的本车广播 RSSI）──
        //   广播是真身命中（onScanResult 排他 + inAppFilters 入口过滤），不是别的车；
        //   复用旧值偏弱（保守）⇒ 宁慢勿误。新鲜期 = [ADV_FALLBACK_MS]。
        val advFresh =
            lastAdvHitAt > 0L && now - lastAdvHitAt <= ADV_FALLBACK_MS &&
            lastAdvRssi in RSSI_VALID_MIN..-1

        // ★★★ 3.16.28 常连模式：判定源改用**连接态 RSSI**（探针每 500ms 一个值）。
        //   3 秒内的读数才算新鲜 —— 断开后立刻退回广播/无样本，不会拿残影当"人在车边"。
        // ★★★ 3.16.69：常连模式已由 [BleDirectSession] 接手 ⇒ 优先取它的读数，
        // ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：模式判断删除 ——
        //   `alwaysMode` 现在表示「**判定源是不是直连**」，判据从「用户选的模式」改成
        //   「**有没有绑定车机**」：
        //     · 已绑定 ⇒ 纯直连（连接态 readRemoteRssi）—— 广播扫描此时已停；
        //     · 未绑定 ⇒ 只有广播（认车阶段，BleDirectSession 没有 MAC、不连）。
        //   ⚠ 原来读 BleRuntime.alwaysConnected()（3.16.70 起恒 true）会把未绑定用户也当成
        //     直连——那时 ds 没有数据，`hitAt` / `probeBlind` 全走直连口径，是错的。
        //     本函数余下的 alwaysMode 用法语义不变（true = 走直连口径）。
        val alwaysMode = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()
        } catch (_: Throwable) { false }
        //   只有在它没启动/没读数时才回落到探针（两者都不是广播，口径完全一致）。
        val dsRssi = try { BleDirectSession.rssi } catch (_: Throwable) { Int.MIN_VALUE }
        val dsAlive = try { BleDirectSession.lastAliveAt } catch (_: Throwable) { 0L }
        val dsConnected = try { BleDirectSession.lastConnectedAt } catch (_: Throwable) { 0L }
        // ★★★ 3.16.70 残留清理：**不再读 GattProbe 的任何字段**。
        //   探针类已无任何启动点（全仓库 grep `GattProbe.ensureStarted/start` 均为 0 处），
        //   它的 rssi / lastAliveAt / lastConnectedAt 恒为哨兵值（INVALID_RSSI / 0），
        //   留着「直连优先、探针兜底」的三元只会制造死分支、误导后来人以为还有第二条路。
        //   唯一数据源 = 已认证的 [BleDirectSession] 连接。
        val connConnectedAt = dsConnected
        /* ★★★ 3.24.93：连接态读数先做一次「下限归一」，再进后面所有判断。
           病根与口径见 [RSSI_CONN_VALID_MIN]：-96~-110 是"人确实在远处"的正常读数，
           原来被 -95 的广播门槛整批丢掉，导致走远那段判定曲线一个点都没有。
           低于 -110 归一到 -110（-127 之类哨兵仍旧算无效，不上曲线）；
           INVALID_RSSI（哨兵）原样透传，别被 maxOf 变成 -110。 */
        val probeRssi = if (dsRssi in -127..-1) dsRssi.coerceAtLeast(RSSI_CONN_VALID_MIN) else dsRssi
        val probeAliveAt = dsAlive
        val probeFresh = alwaysMode && probeRssi in RSSI_CONN_VALID_MIN..-1 &&
            probeAliveAt > 0L && now - probeAliveAt <= 3_000L

        /* ★ sim 虚拟蓝牙信号（模拟器巡检专用，见 [SimSignals]）：sim.rssi ≠ 0 时
           本值就是本轮判定采样，且每轮都按"新帧"喂净化链（EMA/中位窗/坡度/滞回
           全部真实工作）—— 这就是"虚拟蓝牙信号"的注入点。 */
        val simRssi = SimSignals.rssi()
        val simActive = simRssi != 0
        val bleValid = probeFresh || advFresh || simActive
        /* ★★★ 3.24.91（用户 2026-11-22「锁车后信号值会突然跳上去。我正常离远的时候，
           他不可能出现这么个信号」）—— **3.24.41 / 3.24.83 的「连接 + 各路广播取最强」整条撤销。**

           现场（diag-20261122-034118，03:40:03~:07）：
             · 人已走远，连接态 RSSI -81~-84，净化 -80，判远离并已发出锁车；
             · **锁车指令发出前 1 秒**（03:40:03）来了一帧本车广播，RSSI **-55/-58**
               （比同一秒的连接读数高 26dB）；同一时刻还有「托管采样 批=10帧 间隔=1133.8s」，
               说明这帧来自芯片 offload 的批次，可能是缓存旧帧（19 分钟前人在车边时收的）。
             · 旧逻辑 maxOf(-81, -55) = -55 ⇒ 栅格吃进 -55（n1 低置信）⇒ 净化 5 秒内
               从 -81 抬到 -57 ⇒ 状态 FAR 翻 NEAR，连"锁车确认"都被「信号回升」作废。

           为什么广播不能参与距离判定（只写到日志能证的程度）：
             广播和连接是**两条不同的测量路径** —— 发射功率档、PHY、天线增益、扫描模式都可能不同，
             offload 批量回调还可能把**旧帧**当成新样本（上面那次就同时出现了 1133.8s 的批次间隔）。
             日志能证的只有「同一时刻两条路差 26dB」；**证不出差在哪**（那帧比锁车还早 1 秒、
             整个窗口只有 1 帧、广播包里也没有 TX Power 字段）—— 所以不能靠"给广播加补偿"去修，
             只能按路径分流。连接态 RSSI 是**同一条链路**每 500ms 一次的连续测量，才是"人-车距离"的代理。

           新规则两条：
             ① 连接读数 10 秒内出现过（[probeStale]）⇒ **只信连接**，广播一律不参与。
                3 秒（probeFresh）到 10 秒之间只是"连接暂时没回调"，沿用连接残影 ——
                不能因为一次回调空档就切到另一条射频路径（这次就是这么翻的）。
             ② 连接超过 10 秒彻底没读数 ⇒ 才允许广播兜底（射频真的断了）。

           ⚠ 手机在兜里/被身体挡住导致连接 -8x 的场景，由「口袋补偿」处理，
             不许再用"换射频路径取最强"来绕 —— 用户 2026-11-22 明确：
             「千万注意不要把 BLE5 和信标加强，这两个思路又改乱了」。 */
        val advBest = carAdvBest(now)
        val probeStale = alwaysMode && probeRssi in RSSI_CONN_VALID_MIN..-1 &&
            probeAliveAt > 0L && now - probeAliveAt <= 10_000L
        val rawSample = when {
            probeStale -> probeRssi
            advBest != null -> advBest
            else -> lastAdvRssi
        }
        /* ★★★ 3.23.78（用户 2026-11-16「车外增强信标 和车钥匙采样取最好的信号值采样
           然后再做过滤 最后再做判断」）：
           融合顺序严格按这句话来 —— **先取最好 → 再过滤 → 最后判定**：
             · bcnSample = 车外「增强」信标的实时读数（0 = 没配 / 没收到）；
             · fusedSample = 两者取**更强**那个（车钥匙没读数时由信标顶上来）；
             · 下面的 rssiFilter.feed()/judged 全部只认 fusedSample，
               raw / filt 两条曲线也画它，所以"曲线过绿线 = 判定成立"依然成立。
           ⚠ 只有车钥匙完全没读数时才让信标单独顶（见 fused 的 !bleValid 分支），
             避免纯信标在车钥匙失联时凭空造出一个"很近"的假读数触发误解锁。

           ★★★ 3.24.60（用户 diag-20261120-125226「波动还是太大」）—— **已被 3.24.63 取代，留作病史**：
           「信标不许抢主导 —— 两台不同设备的绝对电平不可比。」

           现场（12:51:29 起，配了 1 台 boost 信标）：
             · 车机连接态 RSSI 全程 -51~-56（±3dB），很稳；
             · 信标读数 -23~-45（±11dB），绝对值比车机「高 25dB」；
             · 旧逻辑 maxOf(rawSample, bcnSample) 恒选信标，于是：
                 ① 12:51:29 那条 25dB 垂直阶跃（上一版误记成「车机换功率档」）；
                 ② 之后净化 -28~-33 抖 ±5dB，就是信标自身抖动原样穿过滤波器；
                 ③ 冷启动归位补判拿 -30 这种「贴脸」读数当「≥ -60」，5 秒判了 115 次解锁。
           信标的价值是「车外补盲」—— 人走到车外、连接态掉到 -80 甚至断开，它还能给 -50，
           那个场景由下面的 !bleValid 分支覆盖。连接态活着的时候，车机直连就是最准的：
           同一台设备、同一条链路，量纲天然一致。
           ⇒ 当时改成「连接态有效时判定只认连接态」。 */
        /* ★★★ 3.24.84（用户 2026-11-21 定案）：**融合 = 谁的 dBm 大用谁，不再折算、不再限幅。**

           演进（别再把老版本的做法当结论）：
             · 3.24.60 连接态活着时只认车机 —— 因为信标比车机高 25dB 会造 25dB 假阶跃；
             · 3.24.63 用「(信标 − 车机) 慢均值」学偏置，把它换算到车机量纲，再压 +6dB 上限；
             · 3.24.84 两者全部取消。理由（用户原话）：
                 「谁强肯定用谁」「在这个时间段里面哪个信号强用那个」
                 「为什么额外增强的信标要设置车外的阈值」
                 「你现在优化了这么多版，反倒是给我把信标的信号给我压下去」
               PLATE_0001 现场（22:45:29）：信标原始 -25 dBm，被 21dB 偏置减成 -46，
               再被 +6dB 上限夹住 —— 用户花力气装的信标，在判定里几乎没有贡献。

           现在的口径：
             · fused = maxOf(车机, 信标)，两边都是 500ms 级的新鲜帧，谁强说明手机离谁近；
             · 车机彻底没读数时信标单独顶（`!bleValid` 分支）；
             · 毛刺不靠压电平，靠下游四道净化（EMA / 12 点回归 / 野值 8dB / 单步 20dB）；
             · 只有「换源」判定留 6dB 滞回（见 [fusedFromBcn]），防止 -52/-53 的噪声差把滤器
               每拍重建一次。 */
        val bcnBest = runCatching { com.qinl.car.pub.InCarProbe.bcnOutBest() }.getOrNull()
        val bcnSample = bcnBest?.rssi ?: 0
        /* ★★★ 3.24.84：**停止学习偏置**。
           3.24.63 的「(信标 − 车机) 慢均值」原本用来把信标换算成车机量纲，
           用户定案「谁强肯定用谁」之后这个换算整体取消，学它只是白耗 CPU 和存储。
           [InCarProbe.noteBcnPair] 保留（老数据还能读），但不再有新样本写入。 */
        /* ★★★ 3.24.84（用户 2026-11-21 定案，原话：「谁强肯定用谁」「在这个时间段里面哪个信号强用那个」
           「为什么额外增强的信标要设置车外的阈值」「你现在优化了这么多版，反倒是给我把信标的信号给我压下去」）：

           **取消偏置折算。** 3.24.63 学的「(信标 − 车机) 慢均值」是拿两台设备的固定差去换算量纲，
           现场代价是信标 -25 dBm 被减成 -46（偏置 21dB）—— 用户体感就是「我把信标配了，你却把信号压下去」。
           信标和车机各自的 RSSI 本来就是同一物理量（dBm），谁强就说明手机离谁近，不需要换算。
           ⇒ bcnCal 恒等于原始读数，偏置不参与任何判定。 */
        val bcnCal = if (bcnSample != 0) bcnSample else 0

        /* ★★★ 3.24.73：**信标独立通道** —— 用它自己的刻度判「在不在车边」。
           两条腿并存：
             · 主链：fused = max(车机, 信标)，走下面正常的净化 / 上穿判定（3.24.84 起）；
             · 本段：车机被车身挡住、主链因空窗/重建而暂时判不出时，用信标的绝对门槛兜底。
           ⚠ 如果这台 boost 其实就是本车发射器（真身 == 本车真身），不走这里 ——
             它已经在 carEmitters 里当多发射器了，再判一次等于重复。 */
        /* ★★★ 3.24.89（用户 2026-11-22「你把这个按钮删掉，我求你了。车机蓝牙信号不好的
           时候不是有信标吗？车机蓝牙没有认证的时候，发云端不就好了吗？」）：

           **车外「增强」信标那个「单独兜底门槛」输入框删了，门槛统一用 [enterThreshold]。**

           为什么删得掉：3.24.84 融合已经是 `maxOf(车机, 信标)`，而 3.24.87 的换源在
           `!bleValid` 时直接 `fusedFromBcn = true` ⇒ 车机没读数时，主链拿的就是信标本体，
           和车机走的是同一把尺子（进入线 -66 那套）。那个独立输入框只是把同一件事
           又用另一个数（-50）判了一遍 —— 两条腿互相打脸：主链按 -66 判「到了」，
           独立腿按 -50 说「还远」。
           用户的原话就是「这个按钮没有意义」——他是对的，删。

           这里保留独立腿（纯布尔 + 1.5 秒持续，比主链的净化链更鲁棒，单帧 25dB 抖动
           不会被野值过滤器丢掉），但**门槛必须是同一个数**：
             「车机认为到了」和「信标认为到了」必须是同一件事。
           ⚠ `b.thr` 字段还留在配置里（老数据兼容、车内信标仍用它判在不在车内），
             但**车外增强不再读它**，更不会拿它压任何信号。 */
        val bcnThr = enterThreshold
        val bcnIsCarItself = bcnBest != null && bcnBest.key.isNotEmpty() &&
            bcnBest.key.equals(com.qinl.car.pub.InCarProbe.carIdentity(), ignoreCase = true)
        val bcnOwn = bcnBest != null && !bcnIsCarItself &&
            /* ★ 3.24.85：3 秒 → 8 秒。稀疏广播（4~20 秒一帧）在 3 秒窗口内大部分时间是 null，
               独立腿永远不成立 —— PLATE_0029 现场「不点开始扫描信标就不参与」的一半原因。 */
            bcnBest.ageMs <= 8_000L && bcnSample in RSSI_VALID_MIN..-1
        val bcnNearRaw = bcnOwn && bcnSample >= bcnThr
        if (bcnOwn && bcnSample <= bcnThr - BCN_UP_GAP_DB) bcnLowAt = now
        if (bcnNearRaw) {
            if (bcnNearSince == 0L) bcnNearSince = now
        } else {
            bcnNearSince = 0L
        }
        val bcnNearHeld = bcnNearSince > 0L && now - bcnNearSince >= BCN_NEAR_HOLD_MS
        /* ★ 3.24.73：**信标这条腿自己也要能把「武装」放回来**。
           车机那条腿靠 `judged ≤ nearRearmLine` 重新武装，可车机完全没读数时它永远不成立
           ⇒ 信标解锁过一次之后 `nearRearmed` 一直是 false ⇒ 从后备箱走开再回来不会解第二次。
           判据：跌破门槛 8dB（约 2.5 倍距离）＝ 人确实离开过那台信标。 */
        if (bcnOwn && bcnSample <= bcnThr - BCN_REARM_GAP_DB) nearRearmed = true
        /* 上穿：5 秒内必须先有过低点；冷启动时（本次进程还没见过低点）用 3 秒持续代替。 */
        val bcnRising = (bcnLowAt > 0L && now - bcnLowAt <= BCN_UP_WINDOW_MS) ||
            (bcnLowAt == 0L && bcnNearSince > 0L && now - bcnNearSince >= 3_000L)

        val fusedSample = when {
            simActive -> simRssi                        // ★ sim：虚拟信号直接当本轮采样
            bcnCal == 0 -> rawSample                    // 没配 / 没读到
            !bleValid -> bcnCal                          // 车机没读数 ⇒ 信标单独顶
            /* ★★★ 3.24.84（用户：「谁强肯定用谁」「两个频率基本都是 500ms 为什么就做不到」）：
               取消 `min(bcnCal, rawSample + 6dB)` 那个 +6dB 上限 —— 它就是把信标压住的第二道手。
               两边都是 500ms 量级的新鲜读数，同一时刻取强者 = 取「离手机更近的那台设备」。
               毛刺不靠这行压，靠下游既有的四道净化（EMA + 12 点回归 + 野值 8dB + 单步跳变 20dB）。 */
            else -> maxOf(rawSample, bcnCal)
        }
        /* ★ 3.24.63：判定样本的有效性 —— 车机有读数，或「校准过的信标」有读数。 */
        val sampleValid = bleValid || bcnCal != 0
        /* 示波器橙线：有校准值就画校准值（与判定同量纲），否则画原始读数。 */
        val bcnDraw = if (bcnCal != 0) bcnCal else bcnSample
        /* ★★★ 3.24.84：**「谁提供这一拍的判定值」要按融合结果重新算。**

           3.24.83 及之前这里只看 `!bleValid` —— 车机一 LIVE 就永远标「连接」，
           哪怕信标 -25、车机 -52，实际判定用的是信标。
           后果不只是诊断写错：`srcNow` 不变 ⇒ 净化链不重建 ⇒ 信标电平比车机高 25dB 时，
           第一帧会被「单步跳变 20dB」当成毛刺拦掉，曲线要爬好几秒才跟上。

           这里用 **6dB 滞回**判主导源：信标比车机强 6dB 以上才算「换源」。
           为什么不是 0dB：两个 -52/-53 的噪声差会让源每拍翻一次、滤器被无限重建。
           ⚠ 融合值本身仍然是 `maxOf`（谁强用谁，1dB 也算），滞回只管"要不要重建滤器"。 */
        /* ★★★ 3.24.87（用户 2026-11-21「信标扫描好好的用着 他自己停了」· diag-20261121-232624）：

           **换源滞回改成真滞回。** 3.24.84 只写了「信标比车机强 6dB 就换源」，没有回退门槛
           —— 信标原始读数抖 25dB 时（-30 ↔ -52），这个条件每秒都在 true/false 之间翻，
           日志里 23:20:22~23:21:29 打了 **30+ 条「采样源切换（信标）→ 净化链作废重建」**，
           净化链等于被无限清空，判定曲线永远起不来。

           现在：
             · 切到信标：信标 > 车机 + 6dB **且持续 3 秒**（bcnSrcSince）
             · 已经用信标：只有信标 < 车机 − 3dB 才切回（两个门槛之间 9dB 死区）
           ⚠ 3.24.86 的 2 秒均值已经把抖动压到 ±5dB，这里是第二道保险。 */
        val bcnWantsSrc = bcnCal != 0 && (!bleValid || bcnCal > rawSample + 6)
        if (!bcnWantsSrc) bcnSrcSince = 0L
        else if (bcnSrcSince == 0L) bcnSrcSince = now
        val fusedFromBcn = when {
            bcnCal == 0 -> false
            !bleValid -> true
            // ★ 3.24.91：`lastFusionSrc` 的编码改了（0=连接 1=广播 2=信标 3=虚拟），
            //   信标从 1 变 2 —— 这行必须跟着改，否则"已经在信标源"的分支永远进不去。
            lastFusionSrc == 2 -> bcnCal > rawSample - 3     // 已在信标源：要明显更弱才切回
            else -> bcnWantsSrc && now - bcnSrcSince >= 3_000L
        }
        val srcTag = when {
            simActive -> "虚拟"          // ★ sim
            fusedFromBcn -> "信标"
            probeFresh -> "连接"
            /* ★ 3.24.91：连接刚掉一拍、还在用残影 —— 必须标出来，
               否则会像 3.24.71 那次一样被读成"车机在广播、信号差"，把排查带偏。 */
            probeStale -> "连接(残影${(now - probeAliveAt) / 1000L}s)"
            advFresh -> "广播"
            else -> "无"
        }
        /* ★★★ 3.24.71（diag-20261121-085048 / PLATE_0011）：**广播源必须标出年龄**。
           现场：08:46:04~08:46:35 一直连着车机（CONNECTING/DISCOVERING/AUTHING），
           诊断行却连打 30 秒「源=广播｜RSSI=-92」，被读成"车机在广播、只是信号差"。
           实际那是 **08:45:56 那一帧的保持值**（`各路=58FB:-92@41s` 写了 41s，
           但「源=广播」三个字先把人带偏）。
           事实：BLE 连接态下从设备**不发广播**（标准行为）；本车机未连接时也是
           **30~54 秒才一帧**（[ADV_FALLBACK_MS] 的 3.15.97 实证）⇒ 45 秒新鲜期里
           的广播值绝大多数是陈旧的，"新鲜期"≠"这一轮有新帧"。
           ⇒ 诊断行单独用 [srcTagDiag]：超过 3 秒就写「广播(陈旧Ns)」，一眼看出
             本轮判定**没有新广播帧**，别再拿保持值当实时读数。
           ⚠ 只改诊断文案 —— [srcTag] 本身仍用于「采样源切换」等事件日志，语义不变。 */
        val srcTagDiag = if (srcTag == "广播" && lastAdvHitAt > 0L && now - lastAdvHitAt > 3_000L) {
            "广播(陈旧${(now - lastAdvHitAt) / 1000L}s)"
        } else srcTag
        /* ★ 3.24.63：换源（连接 ↔ 广播 ↔ 信标）必然带绝对电平跳变 —— 整条作废重建，
           否则 3 点中位窗会把上一台设备的旧值和新值平均出一个谁都没报过的中间值。
           ★★★ 3.24.91：**连接 ↔ 广播 也算换源**。3.24.63 那版只分了 信标/其它，
           连接(-81)切到广播(-55)时滤器不重置 ⇒ 26dB 的阶跃被当成"同一条链路的抖动"
           直接吃进 EMA，这是「锁车后信号突然跳上去」的第二层原因（第一层见 rawSample）。 */
        val srcNow = when {
            simActive -> 3
            fusedFromBcn -> 2
            probeStale -> 0     // 连接（含 10 秒内的残影）—— 同一条射频路径
            advFresh -> 1       // 广播 —— 另一条射频路径，电平不可比
            else -> -1
        }
        if (sampleValid && srcNow >= 0 && srcNow != lastFusionSrc) {
            if (lastFusionSrc >= 0) {
                try { rssiFilter.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:6824", swE) }
                try { sampleGrid.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:6825", swE) }
                lastFedBcnRaw = -1
                log("采样源切换（$srcTag）→ 净化链与栅格作废重建（不跨设备取中位）")
            }
            lastFusionSrc = srcNow
        }

        // ★ 连接活着 ⇒ 车机此刻确实在附近 ⇒ 刷新「新鲜度」
        //   （lastSeenAt 的语义从此是「最近一次确认车在附近」，不再只由广播刷新；
        //     WebBridge 判断"锁车值不值得先试蓝牙"就是读它。）
        if (bleValid) markSeen()

        // ★★★ 3.15.103 修（关键）：**只在真收到新广播帧时**才喂净化链。
        //
        //   主循环 200ms 一轮，而广播 30s 才一帧 ⇒ 同一帧在新鲜期（45s）内会被读到 ~225 次。
        //   旧实现每轮都 `feed(now, rawSample)` ⇒ 往滤器里灌入大量「同值、不同时刻」的伪样本：
        //     · 斜率窗内全是同一个值 ⇒ 斜率恒 ≈0、单步跳变恒 0 ⇒ **曲率闸与跳变闸双双失效**
        //       （这正是「曲率明明写了却拦不住突变」的第二层原因，第一层是 3.15.100 的密度门控）；
        //     · EMA 被同值反复拉平 ⇒ 判定曲线贴死原始采样（用户看到的「两条线几乎重合」）。
        //   现在：只有 lastAdvHitAt 真的变了才喂，滤器看到的就是真实帧序列（30s 间隔）。
        // ★ 3.16.28：常连模式下探针每 500ms 出一个新的 lastAliveAt ⇒ 每个新读数都算"新帧"。
        //
        // ★★★ 3.16.70 残留清理（用户「详细检查，确保没有残留」）：
        //   新帧判据必须跟**实际取到的那个源**走 —— 即 probeAliveAt（上面刚按
        //   「直连优先、探针兜底」选出来的），**不能写死 GattProbe.lastAliveAt**。
        //   旧写法在纯直连下必然出错：GattProbe 不再启动 ⇒ lastAliveAt 恒 0，
        //   而 lastProbeFedAt 也从没被置过（下面那行同样读 GattProbe）⇒ `0 != 0` 恒 false
        //   ⇒ **newFrame 永不成立** ⇒ rssiFilter.feed() 一次都不会调：
        //     · 净化链（EMA / 曲率 / 跨步跳变闸）全部失效，判据退化成原始采样值；
        //     · 空窗保护（frameGap / frameAfterGap / 平均帧间隔）整段失灵；
        //   也就是「曲率明明写了却拦不住突变」「空窗后误解锁」会原封不动复发。
        /* ★ 3.24.63：车机帧与信标帧分开算 —— 空窗门限（[gapLimitMs]）只认**车机帧**。
           否则信标 1 秒一帧会把平均间隔拉到 1s，车机 4.5s 的广播每一帧都被判成"空窗恢复"，
           解锁会被 GAP_RECOVER 永久拦住（这是"信标并进判定"最容易踩的坑）。 */
        val carNewFrame = simActive || (
            if (probeFresh) (probeAliveAt != lastProbeFedAt ||
                /* ★★★ 3.24.41：5 路里更强的一路进来了，也必须喂 —— 连接态这轮没刷新，
                   但采样值已经变了（-84 → -62），不喂的话滤器还停在旧值上。 */
                (advBest != null && advBest != lastFedAdvBest))
            else lastAdvHitAt != lastFedFrameAt
            )
        val bcnNewFrame = bcnCal != 0 && bcnSample != lastFedBcnRaw
        val newFrame = sampleValid && (carNewFrame || bcnNewFrame)
        // ★★★ 3.16.40：**新帧间隔**（空档检测）。0 = 本服务首次收到帧，无从比较。
        //   与 newFrame 同源：只有真来了新帧才算间隔，同一帧在新鲜期内复用不算。
        val frameGapMs = if (carNewFrame && lastNewFrameAt > 0L) now - lastNewFrameAt else 0L
        /* 空窗门限 = max(3s, 周期中位数 × 2.5)，见 [learnFrameGap]。
           ★ 3.16.41：**不能写死 3s** —— 低频广播车机（帧间隔可到 5s）会被判成"永远处于空窗"，
           解锁彻底失效。
           ★★★ 3.26.89：**学习必须在判定之前，且不能有"只有非空窗才学"的前置条件** ——
           旧写法正是死锁根源（3.2s 周期的车每帧超 3s ⇒ 永不学 ⇒ 门限永远 3000）。 */
        if (carNewFrame && frameGapMs > 0L) learnFrameGap(frameGapMs)
        val gapLimitNow = gapLimitMs
        // 空窗后的第一帧：间隔超限 ⇒ 不参与上穿判定（见 FRAME_GAP_MAX_MS）。
        val frameAfterGap = newFrame && frameGapMs > gapLimitNow
        if (carNewFrame) { lastNewFrameAt = now; advFrameCount++ }
        /* ★★★ 3.26.90：原始样本单帧跳变 → 冷却（见 [RAW_JUMP_DB]）。
           · 只在**非空窗**的新帧上判：断链 / 停采恢复首帧本来就该跳，由 GAP_RECOVER 与
             「恢复直通」管，这里再设一道会打死 3.24.06 的「停采恢复 1 分钟内直通解锁」。
           · 基准每帧都更新（含空窗帧），否则断链恢复后的下一帧会拿几十秒前的旧值再跳一次。 */
        if (newFrame && sampleValid) {
            val jumpMag = if (lastFusedRaw != 0) abs(fusedSample - lastFusedRaw) else 0
            if (!frameAfterGap && lastFusedRaw != 0 && jumpMag > RAW_JUMP_DB) {
                rawJumpFrom = lastFusedRaw
                rawJumpTo = fusedSample
                rawJumpAt = now
                rawJumpHoldUntil = now + RAW_JUMP_HOLD_MS
                rawJumpTotal++
                log("⚠ 信号单帧跳变 ${jumpMag}dB（$lastFusedRaw → $fusedSample，本次第 ${rawJumpTotal} 次）" +
                    " → ${RAW_JUMP_HOLD_MS / 1000}s 内不判自动锁/解锁" +
                    "（人为动作、微动、磁力、手势不受影响；继续增强 ${RAW_JUMP_RELEASE_DB}dB 提前解除）")
            } else if (rawJumpHoldUntil > 0L) {
                /* 冷却中 / 到期：
                   · 继续增强 ⇒ 人真的在走近（口袋取出 / 遮挡解除）⇒ 提前解除；
                   · 到期时仍停在跳变值附近 ⇒ 假高点没散，续封（只对「变强」方向，最多 30s）；
                   · 到期且已离开跳变电平 ⇒ 放行。 */
                val mag = abs(rawJumpTo - rawJumpFrom)
                val stillOnPlateau = abs(fusedSample - rawJumpTo) <= RAW_JUMP_PLATEAU_DB
                if (mag <= RAW_JUMP_MAX_RELEASABLE_DB &&
                    rawJumpTo < RAW_JUMP_ABS_CEIL &&
                    fusedSample - rawJumpTo >= RAW_JUMP_RELEASE_DB
                ) {
                    log("信号跳变冷却提前解除：跳变后 ${(now - rawJumpAt) / 1000}s 继续增强" +
                        " ${fusedSample - rawJumpTo}dB（$rawJumpTo → $fusedSample）→ 认定人在走近")
                    rawJumpHoldUntil = 0L
                    unlockRetryAt = maxOf(unlockRetryAt, now + 1_000L)
                } else if (now >= rawJumpHoldUntil) {
                    if (stillOnPlateau && rawJumpTo > rawJumpFrom &&
                        now < rawJumpAt + RAW_JUMP_MAX_HOLD_MS
                    ) {
                        rawJumpHoldUntil = minOf(now + RAW_JUMP_EXTEND_MS, rawJumpAt + RAW_JUMP_MAX_HOLD_MS)
                        log("信号跳变冷却延长：跳变后 ${(now - rawJumpAt) / 1000}s 仍停在 " +
                            "$rawJumpTo 附近（±${RAW_JUMP_PLATEAU_DB}dB）→ 判为持续假高点，" +
                            "再封 ${RAW_JUMP_EXTEND_MS / 1000}s（最多到跳变后 ${RAW_JUMP_MAX_HOLD_MS / 1000}s）")
                    } else {
                        rawJumpHoldUntil = 0L
                        log("信号跳变冷却到期：信号已离开跳变电平（当前 $fusedSample，跳变 $rawJumpTo）→ 恢复自动判定")
                    }
                }
            }
            lastFusedRaw = fusedSample
        }
        // 空窗后的**观察期**：真凶不是"空窗那一帧"，而是空窗恢复后把跳变拆成两步 ——
        //   实锤 PLATE_0002 13:02:58~13:03:04 零帧 7s → 13:03:05 首帧 -57（相对断前 -85 跳 28dB）
        //   → 13:03:06 第二帧 -72，跨步只算 4dB，「平滑上穿 -73」成立 → 误解锁。
        //   所以只拦首帧不够，恢复后 GAP_RECOVER_MS 内整段不判解锁，等信号自己站稳。
        if (frameAfterGap) {
            gapRecoverAt = now
            /* ★★★ 3.22.22：区分「计划内恢复」与「非计划长空窗」——
               · 计划内（exitIdleMode 之后 RESUMED_TRUST_MS 内）＝用户自己要采的，
                 照 3.21.54 的定案允许归位直通（走出去 WiFi 覆盖那一次必须能开门）；
               · 非计划且 ≥ UNEXPECTED_GAP_MS ＝ 冻结/掉线/杀进程重启，恢复首点落在
                 解锁线上方**不算靠近**，只归位不给解锁直通（见 [suddenGapAt]）。 */
            // ★ 3.23.6：充电停采恢复不算"计划内走近" —— 人本来就在车边，拔插头 ≠ 走到车前
            val chargeJustResumed = chargeResumeAt > 0L && now - chargeResumeAt <= RESUMED_TRUST_MS
            val plannedResume = resumedFromIdleAt > 0L && now - resumedFromIdleAt <= RESUMED_TRUST_MS &&
                !chargeJustResumed
            /* ★★★ 3.24.06（用户 2026-11-17）：「停止采集后 1 分钟内 / 无信号 1 分钟后，
               突然出现的信号在解锁线上方，都要发解锁」。
               ⇒ [suddenGapAt] 只保留「不让它冒充『走近』去走形状判据」的原意，
                 **不再连解锁一起禁** —— 解锁另有 [resumeFirstHit] 直通，见 nearHit 处。
               ⚠ 充电停采恢复仍排除（人本来就在车边，拔插头 ≠ 走到车前，3.23.6 现场）。 */
            if (frameGapMs >= UNEXPECTED_GAP_MS && !plannedResume) {
                suddenGapAt = now
                log("⚠ 非计划长空窗（${frameGapMs / 1000}s，非停采）→ 恢复首点按「采集恢复」处理" +
                    "（已在解锁线上方则直接解锁，见「恢复直通」）")
            }
            /* ★ 3.24.06：登记「采集恢复」时刻 —— 恢复直通（resumeFirstHit）的唯一基准。
               ★ 3.24.07：**充电停采恢复也登记**（用户「充电恢复后 1 分钟内首个信号在解锁线上方
                 要照样解锁」）。原 3.23.6 为「拔插头即开门」整段排除，现改用**时间窗**兜：
                 1 分钟内的首帧才直通，超过就回到常态判定 —— 足够覆盖"拔线顺手拉门"，
                 又不会把"充电一整晚后早上上车"错当成走近直通。 */
            collectResumeAt = now
            resumeHitStreak = 0   // ★ 3.24.16：新的一次「采集恢复」⇒ 连续帧计数从头数
            lastResumeHitAt = 0L  // ★ 3.26.141：连续性基准一并清掉，不许跨这次恢复接续
            /* ★★★ 3.24.46：判定这次恢复的「来因」——
               紧跟在一次媒体蓝牙断开之后的恢复，是**熄火**拉起的，不是人从远处走回来。
               这种恢复里人在车里 / 就在车机旁边，信号恒在解锁线上方，[resumeFirstHit]
               必须整段失效（否则就是「人在车里熄火，车自己解锁 + 布防等拉门启动」）。
               只禁用这一条直通；常态阈值通道照旧 —— 真要走远再回来，信号会先掉下去再上穿。 */
            /* ★ 3.26.70：媒体蓝牙链路已删除 ⇒ 本闸退役（恒 false）。
               「熄火后人还在车里」现在由车况帧（0x23 电源/门位）与信标车内外判定表达，
               不再依赖 A2DP 掉线的时序。 */
            resumeFromMediaLost = false
            log("▶ 采集恢复登记（间隔 ${frameGapMs / 1000}s，" +
                (if (chargeJustResumed) "充电停采" else if (plannedResume) "计划内停采" else "非计划空窗") +
                "）→ 仅登记恢复事件（★3.24.99 起「恢复直通」已从解锁判定剔除，此行不再承诺直通解锁）")
            /* ★★★ 3.22.07（用户 2026-11-10 diag-190434：「中间为什么信号断了？差不多 30 秒」）：
               实测 19:03:06→19:03:32 进程被冻结 26 秒，恢复首帧 -58，而日志报「净化=-77」——
               原因是 EMA 从一个 26 秒前的旧值（-82）一步爬过来（alpha 0.2 ⇒ -82*0.8-58*0.2=-77.2），
               滤器自带的断流保护 STALE_MS=40s 是为广播模式（30/32s 一帧）定的，26 秒够不着。
               后果：净化值/中位数被旧窗污染，坡度、弯折、跨步全是假的 —— 24 秒的空白被当成
               「信号在慢慢变强」。这里补一刀：**断档恢复即整条作废**，用当前帧重新起算，
               净化值直接等于原始值，不插值。中位窗同理（功率域平均会把 -82 和 -58 平均成 -70）。 */
            try { rssiFilter.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:6979", swE) }
            try { sampleGrid.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:6980", swE) }
            connWindow.clear()
            lastMedV = Int.MIN_VALUE
            log("空窗恢复（间隔 " + (frameGapMs / 1000) + "s）→ 净化链与中位窗已作废重建，" +
                "本帧起重新积累（不跨空窗插值）")
            /* ★★★ 3.24.41（用户 2026-11-19「信号刚连上，为什么要锁车？」diag-1119-161529）：
               **空窗恢复必须把「远离确认窗」一起作废。**

               现场：16:14:37 建窗（直连报 -95）→ 16:14:38~43 **零帧**（诊断 源=无）→
               16:14:44 恢复首帧。上面刚写完"净化链与中位窗已作废重建"，同一秒却在锁车分支里
               判出「已持续 7s ≥ 5s」⇒ 直接锁车 —— 因为 `heldMs = now - farSinceAt` 是**墙钟时间**，
               把根本没有采样的 7 秒也算成了"已持续在远处"。
               没在采样的时候，"没帧"不能当作"车走了"（与 3.24.39 静止闸同一条原则）。
               ⇒ 空窗恢复一律清零，从本帧重新攒满确认窗再说。 */
            if (farSinceAt > 0L) {
                log("锁车计时清零：空窗 ${frameGapMs / 1000}s 内没有任何采样，" +
                    "不计入远离确认（3.24.41 防「刚恢复就锁车」）")
            }
            farSinceAt = 0L
            farBaseJudged = null
            farWarmCount = 0
            pocketPausedMs = 0L
            pocketPauseStartAt = 0L
        }
        val inGapRecovery = gapRecoverAt > 0L && now - gapRecoverAt < GAP_RECOVER_MS
        // ★★★ 3.26.89：原「平均间隔只在正常帧上更新」整块已删除 ——
        //   它就是死锁的另一半（空窗帧不学 ⇒ 门限永远学不到 ⇒ 永远空窗）。
        //   周期学习上移到判定之前，见 [learnFrameGap]。
        val judged: Int? = if (!sampleValid) null else if (newFrame) {
            // ★★★ 3.16.70：记「已喂过的帧时刻」也要用实际源（probeAliveAt），与上面 newFrame 同源，
            //   否则喂过了却记成 0 ⇒ 下一轮仍判"新帧" ⇒ 同一读数被反复灌进滤器（3.15.103 修过的那类污染）。
            if (carNewFrame) {
                if (probeFresh) lastProbeFedAt = probeAliveAt else lastFedFrameAt = lastAdvHitAt
                /* ★★★ 3.24.41：把「5 路最强值」也记下来（0 = 这轮没有广播读数）。 */
                lastFedAdvBest = advBest ?: 0
            }
            if (bcnNewFrame) lastFedBcnRaw = bcnSample
            /* ★★★ 3.24.55：原始样本先进采样栅格，**格闭合了才喂净化链**。
               格内 3~8 个样本先取中位数（压掉 ±7dB 单帧噪声），再交给 EMA 做趋势。
               格没闭合 ⇒ 沿用上一格的值（最多滞后 500ms），
               **绝不把同一格里拆出来的多帧反复灌进滤器** —— 那会把 EMA 拉平、
               再让下一格造成假阶跃（diag-20261120-100735 的 -83→-58 就是这么来的）。 */
            val cell = sampleGrid.push(now, fusedSample)
            if (cell != null) rssiFilter.feed(cell.t, cell.dbm)
            /* ★★★ 3.24.97：原始样本同时进「锁车方向 4 秒窗」——
               窗里要的是**未平滑**的 8~10Hz 原始值，才能做「去 2 个最低 + 取中位」。
               喂在 sampleGrid 之后：格值给 EMA 做趋势，原始值给锁车做抗跳，两条互不影响。 */
            farRawWinPush(now, fusedSample)
            rssiFilter.value() ?: fusedSample
        } else {
            // 旧帧：沿用上一次的净化值（同一帧，值本就不变），不重复污染滤器
            rssiFilter.value() ?: fusedSample
        }
        // ★★★ 3.16.67（用户 2026-10-20）：记「最后一次判定值到过阈值下方」的时刻。
        //   归位补判（见 nearHit）靠它当护栏：只有在 10 秒内真的在 -80 以下待过，
        //   才允许「上穿被空窗门吞掉」之后补判解锁 —— 防冷启动人在车里误解锁。
        if (judged != null && judged < enterThreshold) seenBelowEnterAt = now
        /* ★★★ 3.24.39：刷新「人在近侧」证据（锁车方向的位置前提，见 [nearLineAt]）。
           · 净化值在**锁车线上方**（> 离开阈值）⇒ 就算"此刻人在近侧"；
           · 直连活着（probeFresh = 3 秒内有 RSSI 回调）⇒ 连得上就说明车在射频范围内。
           两个来源都只写时间戳，不做任何动作 —— 判定动作仍在 farEnter / 断联分支里。 */
        if (judged != null && judged > exitThreshold) nearLineAt = now
        /* ★★★ 3.26.174（工单 QL-20261209-008）：维护「恢复后远侧连续帧」计数（见 [postGapFarStreak]）。
           位置前提的重建证据——冻结空窗后人在远侧、净化值持续在线下方，靠这里的连续帧数承认。
           只数**新帧**（newFrame）：两次广播之间旧帧沿用 judged，按秒轮询不许重复累计。 */
        if (newFrame && judged != null) {
            if (judged > exitThreshold) postGapFarStreak = 0
            else postGapFarStreak += 1
        }
        /* ★★★ 3.24.74（用户 2026-11-21「靠近都会发一次上锁」）：
           **原来这里还有一句 `else if (probeFresh) nearLineAt = now`，已删除。**

           它把「直连还活着」当成「人在近侧」的证据 —— 而首帧读数 -95 时 probeFresh 照样为真，
           于是锁车那条路的「位置前提」被自己架空：
           PLATE_0011 12:24:08 首帧 -95，同一秒靠这句话把 nearLineAt 刷成「刚刚还在车边」，
           紧接着就建窗锁车；PLATE_0002 12:36:41 首帧 -94 同样如此。
           位置前提的本意是「人确实在锁车线上方待过」，那就只能由**读数**证明，
           不能由「链路还能读到数」证明 —— 读到 -95 恰恰是在证明人不在车边。 */

        /* ★★★ 3.24.16（用户 2026-11-17）：恢复直通的**连续帧计数**。
           只有落在 60 秒恢复窗口内、且这一帧是**新帧**（旧帧沿用不重复计）、
           且净化值 ≥ 进入阈值 才 +1；任何一条不满足就归零。
           为什么要在这里维护而不是在 nearHit 处：nearHit 只在"要判解锁"时才跑到，
           而计数必须**每一帧**都过一遍，否则漏一帧就等于漏一次归零。 */
        /* ★★★ 3.26.141（用户 2026-12-06 追问「断联后波形直接出现在上方怎么判」）：
           **「连续 6 帧」必须真的是连续 6 帧。**

           旧写法只有 `newFrame` 就给 streak +1 —— 空窗恢复帧（frameAfterGap）照样算一帧，
           于是断联前后、几次断档各自冒出来的孤立帧可以在 60 秒窗内拼够 6 帧，
           「连续」名存实亡：等于拿断联前的读数给断联后的动作背书。
           现在两条硬约束（任一不满足即清零，重新从头数）：
             · `!frameAfterGap` —— 空窗恢复的那一帧不计入。它正是「断了一段时间后
               凭空出现在解锁线上方」的那个点，绝不能当连续证据；
             · 相邻两次计数间隔 ≤ [gapLimitMs] —— 中间只要有断档（哪怕没超空窗门限），
               也说明不是同一段连续采样，清零。
           代价：人真在车边时若链路一直不稳，直通会一直数不满 ⇒ 继续罚站。
           这是有意的取舍：宁可不开，不可误开（2026-11-22 定案「只留平滑上穿」）。 */
        if (newFrame) {
            val inResumeWin = collectResumeAt > 0L && now - collectResumeAt <= RESUME_UNLOCK_WIN_MS
            val contiguous = resumeHitStreak == 0 || now - lastResumeHitAt <= gapLimitNow
            val hitOk = !frameAfterGap && inResumeWin && contiguous &&
                judged != null && judged >= enterThreshold
            if (hitOk) {
                resumeHitStreak = minOf(resumeHitStreak + 1, 99)
                lastResumeHitAt = now
            } else {
                resumeHitStreak = 0
                lastResumeHitAt = 0L
            }
        }
        // 功率域平均（只喂新帧；两次广播之间沿用上次值）—— 界面动画 + 诊断对照，不参与判定
        val med = if (!bleValid) Int.MIN_VALUE else if (newFrame) {
            pushConnSample(fusedSample).also { lastMedV = it }
        } else lastMedV

        // ★★★ 3.15.91：原生侧波形采样点 —— raw=瞬时原始采样。
        // ★★★ 3.15.99 修：filt 原来画的是 [med]（功率域平均窗），与判定用的 [judged] 不是一回事 ——
        //   结果是 ① 调「平滑系数(emaAlpha)」波形一个像素都不变（它只作用于 judged）；
        //   ② 用户看着曲线过没过阈值线，实际判定比的是另一条值，完全对不上。
        //   现在 filt = judged（判定实际用的净化值）：曲线与阈值线同源，
        //   「曲线过绿线」= 解锁判据成立，「曲线掉到橙线以下」= 锁车判据成立，一眼就对得上。
        // ★★★ 3.16.0（用户「蓝牙断开了，曲线怎么还稳在 -70」）：**波形 ≠ 判定，画法分离**。
        //   旧实现：只要新鲜期（45s）内就每 200ms 把 EMA 保持值重画一遍 → 同值密集点；
        //   失联 >45s 后又不加点 → 断档被前端两点连线直接填平 → 用户看到「车机失联 50s，
        //   判定曲线还稳在 -70 的假平线」。现在：
        //     · 真值点只在**真收到新广播帧**时画（真实帧序列，约 30s 一帧）；
        //     · 失联后 ≥5s 插 raw=filt=0 断点，前端遇断点断线 —— 断了就是断了，残影消失。
        //   判定本身不受影响：judged 在新鲜期内的保持/复用规则原样（宁慢勿误）。
        /* ★★★ 3.22.07（用户 2026-11-10：「中间为什么信号断了？差不多 30 秒」+ 截图里那段
           26 秒空白被蓝线一条斜线连过去）：
           下面那条「失联 ≥5s 插断点」的哨兵**依赖本函数在跑** —— 可 19:03:06~19:03:32 是
           **整条判定协程被系统冻结**，这段代码一次都没执行，于是空窗里 0 个断点，
           前端只好把 26 秒前的点和恢复帧直接连线，画出那条骗人的斜线。
           ⇒ 恢复时补一个断点，时间放在空窗开始后 1 秒处：
             此刻队列尾部正是 lastScopeWaveAt 那个点，补进去顺序仍然单调递增。 */
        if (newFrame && frameAfterGap && lastScopeWaveAt > 0L) {
            scopeAddPoint(lastScopeWaveAt + 1_000L, 0, 0)
        }
        if (newFrame && judged != null) {
            /* ★★★ 3.23.78：每个采样点顺手带上「车外增强信标」的实时读数 —— 双曲线同轴。 */
            /* ★★★ 3.24.55：raw 那一路画**格中位数**，不再画瞬时单点。
               示波器上的散点带立刻收窄，用户看到的"采样值"就是真正喂进判定的那个数。 */
            scopeAddPoint(now, sampleGrid.lastClosed()?.dbm ?: fusedSample, judged, bcnDraw)
            lastScopeWaveAt = now
        } else if (!bleValid && lastScopeWaveAt > 0L && now - lastScopeWaveAt >= 5_000L) {
            scopeAddPoint(now, 0, 0)   // 断点哨兵
            lastScopeWaveAt = now
        }

        // ★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
        //   媒体曲线的喂点（scopeAddMediaPoint 调用）已整块删除 —— 示波器不再有媒体那条线。

        // ── 对外状态（界面/通知读的就是这几个，语义与旧版一致）──────
        // ★★★ 3.20.82：无样本写 [RSSI_NO_SAMPLE]（Int.MIN_VALUE），**不再写 -100** ——
        //   那是个合法的 dBm 值，下游分不出「测到 -100」和「没测到」，一路冒充实测读数。
        lastRssi = if (bleValid) fusedSample else RSSI_NO_SAMPLE
        lastRssiAvg = if (bleValid) med.toDouble() else Double.NaN
        // ★ 3.15.104：判定值对外（界面「判定曲线」与「信号」格都读它，与判定同源）
        lastJudged = if (sampleValid && judged != null) judged else Int.MIN_VALUE
        // ★ 3.21.18：顺手记「最后一次有效判定信号」的时刻，供锁车门验证窗判「信号是否丢了 2 秒」。
        // ★ 审查报告3-2（3.26.207）：只认**真收到新帧**的时刻 —— 原来新鲜期内沿用旧 EMA
        //   的每个判定拍也刷新它，断帧 10~44s 内旧值被三个消费点（息屏持锁/断联静默/
        //   离开布防复核）当「刚刚确认」：锁该断不断、该停采不停、布防复核误判「人还在」。
        if (newFrame && judged != null) lastJudgedAt = now
        lastFound = bleValid
        handshakeVerified = bleValid

        // ★★★ 3.20.62：口袋遮挡 —— ① 留 15 秒采样供学习 ② 到点算一次遮挡衰减量。
        //   采样与判定同线程（本函数恒在主线程 handler 上跑）⇒ 不用加锁。
        if (judged != null && sampleValid) {
            pocketSamples.addLast(now to judged)
            while (pocketSamples.isNotEmpty() && now - pocketSamples.first().first > 15_000L) {
                pocketSamples.removeFirst()
            }
            try { maybeLearnPocket(now, judged) } catch (swE: Throwable) { AppLog.swallow("ble.scan:7144", swE) }
        }

        // ★★★ 3.16.28 常连模式：**失联基准**也要跟着换源 —— 探针读数不写 lastAdvHitAt，
        //   若仍只看它，常连模式下会恒为 0 ⇒「失联判锁」这条兜底永不触发 ⇒ 车开走都不锁。
        //   取两者最新值：哪条路活着就以哪条为准（定义提前，诊断行也读它）。
        // ★★★ 3.16.53（PLATE_0006 diag-20261018-200333 实锤「广播已失联 143s → 蓝牙锁车」）：
        //   **探针盲窗护栏**：常连模式下探针在运行、但**从未读到过有效读数**（lastAliveAt=0
        //   ⇒ 心跳/RSSI 全 0）⇒ hitAt 只能来自控车占用前的陈旧基准，"失联 143s"其实是
        //   "探针刚重启还没第一帧"，拿它判走远锁车 = 拿最脏的数据做最危险的决策。
        //   豁免窗 = 探针最近一次连上后 45s 内（连上后 500ms 就该有读数，45s 仍没有 = 探针
        //   真瞎，此时不再豁免、恢复失联兜底，"宁可漏锁窗口短、不可误锁零界"）。
        // ★★★ 3.16.70 残留清理：「探针盲窗」护栏要**跟着实际源**判，不能写死 GattProbe ——
        //   旧写法 `GattProbe.isRunning()` 在纯直连下恒 false ⇒ 护栏永不生效；
        //   而现在 hitAt 已经能来自直连，护栏必须能认出「刚连上 45s 内还没第一帧」。
        /* ★★★ 3.21.82（用户 2026-11-09）：**探针盲窗改按"连接后有没有新读数"判**。
           旧写法只豁免 `probeAliveAt == 0`（从来没连过）。而真正出问题的是"连过、有旧值"：
           重连建立后 probeAliveAt 还是上一轮的时间戳（>0），豁免不成立，于是拿断连残留的
           净化值判 deepSilent ⇒ 1 秒锁车（PLATE_0001 07:35:00 实证）。
           现在：只要"最近一次有效读数早于本次连接建立的时刻"，就还是"连接后一帧没读到"，
           同样豁免 45 秒。连上后拿到读数（probeAliveAt > connConnectedAt）立即恢复正常判定。 */
        val noSampleSinceConnect = probeAliveAt <= 0L || probeAliveAt < connConnectedAt
        val probeBlind = alwaysMode && connConnectedAt > 0L &&
            noSampleSinceConnect && now - connConnectedAt < 45_000L
        // ★★★ 3.16.64（常连停扫的连带修正）：常连模式下广播扫描会被主动停掉（见主循环）。
        //   扫描一停，lastAdvHitAt 就**冻结在停扫那一刻**；此时若仍取 max(广播, 探针)，
        //   探针一断（20s 主动断 / 真走远）就变成「两个陈旧值取最大」⇒ 最坏情况拿几小时前的
        //   广播时间戳去和 60s 门限比 ⇒ 直接误判"远离"锁车。
        //   现在：扫描在跑 → 两源取最新；扫描停了（常连接管）→ **只认探针**。
        //   边界：常连且探针从未连上 ⇒ hitAt=0 ⇒ 下方 `hitAt > 0L` 拦住，不判锁（宁可漏锁不误锁）。
        // ★★★ 3.16.70 残留清理（这条最要命）：原写法 `hitAt = GattProbe.lastAliveAt` ——
        //   探针已不启动 ⇒ 恒 0 ⇒ 下面 `hitAt > 0L` 永远不成立 ⇒ **「失联判锁」兜底永不触发**
        //   （人带手机走远、车不锁）。而 3.16.70 起 MAC 已绑定时广播扫描也停了 ⇒ lastAdvHitAt
        //   会冻结在停扫那一刻，也不能再拿它比 60s 门限（否则把几小时前的时间戳当"刚失联"）。
        //   现在三级：连接态有读数 → 只认它；没有但扫描在跑 → 用广播；两源都没有 → 0（不判，宁可漏锁不误锁）。
        /* ★★★ 3.24.39：静止闸停扫期间，lastAdvHitAt 冻结在停扫那一刻 —— 与 3.16.70 常连停扫
           同一条道理：**没在听的时候，「没帧」不能当作「车走了」**。此时 hitAt 一律归零，
           失联判锁不触发（宁可漏锁，不可误锁）；一动/亮屏/扫到车，扫描恢复，判定照旧。 */
        val stillPausedNow = stillPausedAt > 0L && now - stillPausedAt <= 10_000L
        val hitAt = if (stillPausedNow) 0L
            else if (!alwaysMode) lastAdvHitAt
            else if (probeAliveAt > 0L) probeAliveAt
            else if (continuous) lastAdvHitAt
            else 0L

        // ── 诊断日志（1 秒一条，这是判读本版的主要窗口）──────────────
        //
        //   ★ 3.15.8 起把**整条组值序列**打出来：出问题一眼能看出「是滑动窗还没换完
        //     （混着旧值）还是真判反了」，以及「静止组数够没够（静止门控是否生效）」。
        // ★ 3.21.57：停采条件周期自检 —— 不依赖任何事件，勾上就自动生效。
        // ★ 3.26.75：开了 WiFi 判据 ⇒ 2 秒一拍（WiFi 信号渐变，等不到系统事件）；
        //   没开 ⇒ 仍 15 秒，不给普通用户白耗。
        if (now - lastAutoGapAt >= 10_000L) {
            lastAutoGapAt = now
            autoGapMs = try {
                if (com.qinl.car.pub.AutoPause.wifiWatchOn(this@BleScanService)) 2_000L else 15_000L
            } catch (_: Throwable) { 15_000L }
        }
        if (now - lastAutoPauseTickAt >= autoGapMs) {
            lastAutoPauseTickAt = now
            try {
                com.qinl.car.pub.AutoPause.sync(this@BleScanService, "周期自检")
            } catch (_: Throwable) {
            }
        }
        if (now - lastProxDiagAt >= PROX_DIAG_MS) {
            lastProxDiagAt = now
            val aliveTxt = if (hitAt > 0L)
                "${(now - hitAt) / 1000}s" else "从未"
            // ★★★ 3.16.x 帧率诊断：近 5s 收到的**本车广播帧数**（车机真实广播频率）。
            //   用来验证「事件驱动」是否真把采样率提到了帧率上限（原来主循环 500ms 会丢帧）。
            while (true) {
                val h = advFrameTimes.peek() ?: break
                if (now - h > 5000L) advFrameTimes.poll() else break
            }
            val frameRateTxt = if (alwaysMode) {
                // ★ 3.26.192：直连 LIVE 时扫描是停的，advFrameTimes 恒 0 —— 纯直连态显示
                //   直连读数频率才有意义（QL-20261210-005：原来恒 0.0Hz，
                //   判断不了连接读数有没有进来/进滤器）。广播口径原样保留，两者不混算。
                val connN = try { BleDirectSession.recentConnRssiCount() } catch (_: Throwable) { 0 }
                "直连%.1fHz(近5s %d读)｜广播%.1fHz(近5s %d帧)".format(
                    connN / 5.0, connN, advFrameTimes.size / 5.0, advFrameTimes.size)
            } else {
                "%.1fHz(近5s %d帧)".format(advFrameTimes.size / 5.0, advFrameTimes.size)
            }
            /* ★ 3.16.40：方案字段**原先写死「纯广播」** —— 常连模式下日志照样写"纯广播"，
               排查时被彻底带偏：现场就出现过「用户开着常连，日志写着纯广播 + 源=无」，
               被误判成"模式没开"。现在按实际 alwaysMode 如实写，并带上探针活性，
               一眼能分清「没开常连」和「开了但探针没读数」。
               ★ 3.16.40：**解锁判据**也要如实写（趋势/阈值）—— 原来不管趋势开没开，
               一律写「阈值」，PLATE_0002 就是被这行带偏成"趋势没生效"。 */
            val modeTxt = if (alwaysMode) "纯直连" else "纯广播"
            /* ★★★ 3.24.05：判据恒为阈值（趋势解锁连同 nearTrend 读写入口已删除）。
               这里写死字符串，绝不读 prefs —— 老手机里可能还残留 ble_near_trend=true，
               读它会让日志写「趋势」而实际走阈值，正是 3.16.40 抱怨过的"日志把排查带偏"。 */
            val schemeTxt = "阈值($modeTxt)"
            /* ★ 3.16.43：诊断行也要能看到**坡度**（当前窗的走向）——
               否则用户只能看到「弯折=0」却不知道当前到底在不在坡上。
               ★ 3.22.22：窗长固定 5 秒（原读趋势跨度，该开关已删）。 */
            val diagWinMs = 5_000L
            val diagBend = try { rssiFilter.pathBend(diagWinMs) } catch (_: Throwable) { null }
            // ★★★ 3.16.70 残留清理：原来这里打「探针=未启动」—— 探针已废弃，这一行会让人
            //   误判成"常连没开 / 连接没工作"（正是 3.16.40 抱怨过的"日志把排查带偏"）。
            //   现在如实反映**直连会话**：阶段 + 读数新鲜度。
            val probeTxt = if (!alwaysMode) "" else {
                val dsPhaseTxt = try { BleDirectSession.phase.name } catch (_: Throwable) { "?" }
                val rssiTxt = when {
                    probeFresh -> "新鲜"
                    probeAliveAt > 0L -> "陈旧${(now - probeAliveAt) / 1000}s"
                    else -> "无读数"
                }
                "｜直连=$dsPhaseTxt/$rssiTxt"
            }
            log("靠近诊断 方案=$schemeTxt$probeTxt｜源=$srcTagDiag｜帧率=$frameRateTxt｜RSSI=" +
                (if (sampleValid) "${rawSample}dBm" else "无") +
                /* ★★★ 3.24.41：把「5 路发射器」的实际证据打出来 ——
                   路 = 6 秒内还在投递的发射器数，最强 = 其中最强那路。
                   排查时一眼能分清「只有 1 路（另 4 路没扫到）」和「5 路都在但都很弱」。 */
                "｜路=${carEmitters.values.count { now - it.at <= EMITTER_FRESH_MS }}" +
                (advBest?.let { "/最强${it}dBm" } ?: "") +
                /* ★★★ 3.24.56：逐路摊开 —— 换路 / 新路上线 一眼可见。 */
                "｜各路=${emitterDigest(now)}" +
                /* ★★★ 3.24.55：采样栅格 —— 格值 + 格内样本数。
                   n < 3 时这一格拢不到 3 个样本，中位数没有统计意义 ⇒ 直接标「低置信」，
                   排查时不会再把一个噪声点当成真采样。 */
                "｜格=" + (sampleGrid.lastClosed()?.let {
                    "${it.dbm}dBm/" + (if (it.n < 3) "n${it.n}低置信" else "n${it.n}")
                } ?: "—") +
                /* ★★★ 3.24.84：不再显示「原始→折算」和「偏置」—— 折算已取消，两者恒等，
                   写出来只会让人以为还有一道减法在压信标。现在只报原始 dBm 和它自己的判定态。 */
                "｜信标=" + (if (bcnSample == 0) "—" else
                    "${bcnSample}dBm(2s均)" +
                        /* ★ 3.24.73：独立通道（自己的门槛）的状态 —— 一眼看出它到底参没参判 */
                        (if (bcnOwn) (
                            if (bcnNearHeld) "/近${(now - bcnNearSince) / 1000}s(门${bcnThr})"
                            else if (bcnNearRaw) "/达标待确认"
                            else "/远(门${bcnThr})") else "")) +
                "｜净化=${judged ?: "无"}｜中位=${if (med != Int.MIN_VALUE) "${med}dBm" else "无"}" +
                "｜阈值 进$enterThreshold/离$exitThreshold" +
                /* ★★★ 3.24.05：删掉「弯折=」「半径R=」两个字段 —— 曲率判据 3.22.22 已恒关，
                   d2 与半径都不参与任何判定，写在诊断行里只会让人以为「弯折超了才没解锁」。
                   保留「坡度/涨」：nearCrossSlopeOk（拦毛刺上穿）真的在用它。 */
                "｜坡度=${diagBend?.let { "%.2f".format(it.slope) } ?: "—"}dB/s(窗${diagWinMs / 1000}s/" +
                "涨${diagBend?.D ?: 0}dB)" +
                "｜跨步=${rssiFilter.stepDeltaDb()}dB" +
                "｜状态=$currentState" +
                "｜距上次命中=$aliveTxt" +
                "｜屏=${if (isScreenOn()) "亮" else "灭"}" +
                "｜锁=${if (screenScanWakeLock != null) "持" else "无"}" +
                // ★ 3.16.41：空窗恢复期如实标注 —— 排查时一眼看出「这段为什么不判解锁」
                (if (inGapRecovery) "｜空窗恢复中${(GAP_RECOVER_MS - (now - gapRecoverAt)) / 1000}s" else "") +
                (if (rebuildSilentUntil > now) "｜静默剩${(rebuildSilentUntil - now) / 1000}s" else ""))
        }

        // ══════════════════════════════════════════════════════════════════
        //  ★★★ 3.15.21（#231）：**阈值方案**（用户「把原来的阈值方案还原」）
        //   代码还原自 3.15.6 / `_bak_3157_qinl-car-pub/BleScanService.kt`，
        //   逐字搬回，只把「读参数」提到函数开头（与趋势参数并列）。
        // ══════════════════════════════════════════════════════════════════

        // ── ① 失联超时 → 判走远（连接特有的强信号）──────────────────
        //
        //   ★★★ 3.14.144（用户 2026-10-06「我在车里他还反复锁车」）：**这条判据会被系统冻结骗**
        //   实测 phone-20261006.log 13:42:22~13:43:29：屏灭 + 52 分钟无交互 ⇒ 整个进程被 Doze
        //   冻了 67 秒（那 67 秒**连每秒一条的「靠近诊断」都没有** ⇒ 是整进程停摆，不是探针单独坏）。
        //   一睁眼，这一条就拿 67 秒前的旧时间戳判「人走了」→ 误锁；而同一轮诊断里 RSSI 明明是
        //   -55dBm、连=是（人就在车边！）⇒ 车「锁了 2 秒又开」。
        //   两条护栏（**都只作用于「锁车」方向，解锁路径一个字不动**）：
        //     ① 本轮有有效样本 ⇒ 根本不算失联（连接活着、RSSI 读得到 ⇒ 人就是在附近）；
        //     ② 刚解冻的那一轮不判（roundGapMs 远超正常轮询间隔）。
        //
        //   ⚠ 3.15.7 曾因「这两条护栏没堵住全部路径」而把本判据整块删掉；3.15.21 按用户要求
        //     随阈值方案一起还原 —— 护栏仍是这两条，已知局限同上（实例变量重新归零时会漏护栏）。
        val thawed = roundGapMs > CONN_FREEZE_GAP_MS
        if (thawed) {
            // ★ 3.15.107：正常轮询 ≤1s（均远小于
            //   CONN_FREEZE_GAP_MS 5s），日志不再写死单一数值，避免息屏时对不上。
            log("靠近诊断·疑似解冻恢复（本轮间隔 ${roundGapMs / 1000}s，" +
                "正常轮询 ≤1s）→ 失联判据不可信，本轮不判锁车")
        }

        /* ★★★ 3.21.59（用户 2026-11-07「锁车 95 以下算断联」）：
         *   锁车方向把「净化值 ≤ 断联线（默认 -95dBm）」与「彻底没帧」合并成同一个语义：
         *   **车已经不在可通信范围**。任一成立并持续 [LOCK_BREAK_HOLD_MS]（1s，防单帧野值）
         *   ⇒ 直接按远离执行，不再等满 5 秒确认窗、也不等 60 秒失联兜底。
         *
         *   现场为什么必须补这条：断联前波形稳定、平滑下穿锁车线，但离满 FAR_CONFIRM_MS
         *   还差一点就断联 ⇒ judged 变 null ⇒ 本函数在 `if (judged == null) return` 处
         *   **整段阈值判定直接退出** ⇒ 确认窗（farSinceAt）虽然还在，却再没有任何代码去推进它
         *   ⇒ 只剩 60 秒失联兜底；而兜底又要求「末净化 ≤ 离开阈值」且 currentState != FAR
         *   ⇒ 两条同时失效 ⇒ 不锁车。旧版 -90 打断同样救不了（它要求 judged != null，
         *   真断联时恒 null）。
         *
         *   证据链（满足任一即可）：
         *     ① 确认窗已建（farSinceAt > 0 = 断联前已平滑下穿锁车线）；
         *     ② 净化值本身已深到断联线以下（95 以下就是断联，不依赖确认窗）。
         *   ⚠ 只作用于锁车方向；解锁路径、阈值路径、七道闸、60s 冷却全部原样。
         *
         *   ★★★ 3.21.60（用户 2026-11-07「给我锁了五六次」·diag-210123 实锤）：
         *   **必须带 `currentState != State.FAR`。** 20:57:50 阈值路径已正常锁过一次
         *   （状态置 FAR），之后 20:59:10 / 20:59:40 / 21:00:11 / 21:00:37 又连锁四次 ——
         *   因为断联状态一直成立（-95 / 无帧），而这条判据当时没看状态，只靠 30s 节流，
         *   30s 一到就再发一遍「熄火+关窗+锁车」，用户体感就是"锁了五六次"。
         *   语义：FAR = 这一次离开**已经判过远离**，只允许动作一次；要重新允许，
         *   必须先回到 NEAR（人回来过）。用户最初报的「差几秒没满 5s 就断联」场景里，
         *   状态还是 NEAR（从未置过 FAR）⇒ 本判据照常生效，不受这条影响。 */
        val lastSeenDb = try { rssiFilter.value() } catch (_: Throwable) { null }
        /* ★★★ 3.21.82（用户 2026-11-09 截图实证「远离靠近的第一时间发一次锁车」）：
           **断联判锁必须用新鲜证据，不能拿断连残留值当"车已经不在可通信范围"。**

           现场（PLATE_0001 · 07:35:00 波形）：曲线刚出现第一批数据（-98），
           橙色「锁车」竖线正好压在数据起跳的那一刻。链条：
             服务/链路刚重建 → 落盘 FAR 被降级 UNKNOWN（4527 行）→
             连接建立，但首次 readRemoteRssi 还没回来（probeFresh=false）→
             rssiFilter.value() 保留断连前 EMA=-98 ⇒ deepSilent 成立 ⇒
             silentSinceAt 从"还没有样本"起累计 1s ⇒ 断联判锁 → 锁车。

           三条护栏，缺一条都会漏：
             ① deepSilent 只认**新鲜**读数（[JUDGED_FRESH_MS] 内），旧残留一律不算；
             ② probeBlind 改按新鲜度判 —— 连接建立后还没拿到过新读数就豁免，
                不再只认 probeAliveAt==0（恰恰"连过、有旧值"的用户会被漏掉）；
             ③ silentSinceAt 只在**曾经有过新鲜样本之后**才开始累计 —— 服务刚起来
                时的"没样本"是初始状态，不是"刚刚失联"，不许自带 1 秒进度。 */
        val judgedFresh = lastJudgedAt > 0L && now - lastJudgedAt <= JUDGED_FRESH_MS
        val deepSilent = judgedFresh && lastSeenDb != null && lastSeenDb <= LOCK_INTERRUPT_RSSI
        val hadFreshEver = lastJudgedAt > 0L
        if (deepSilent || (!sampleValid && hadFreshEver)) {
            if (silentSinceAt <= 0L) silentSinceAt = now
        } else {
            silentSinceAt = 0L
        }
        val silentHeldMs = if (silentSinceAt > 0L) now - silentSinceAt else 0L
        val unlockSuppressNow = lockSuppressedAfterUnlock(now)
        val relocateBlockNow =
            relocatedNearAt > 0L && now - relocatedNearAt < LOCK_AFTER_RELOCATE_MS
        /* ★★★ 3.22.06（用户 diag-20261110-172619「我离车很远 为什么他会上锁？？？」）：
           **断联判锁的前置从「不是 FAR」收紧成「必须是 NEAR」。**

           现场（PLATE_0001 · 17:25:56）：整份 16 分钟日志 `RSSI=无` **917 次、有效读数 1 次**，
           示波器那张图上也只有一个点，橙色「锁车」竖线正压在那一点上。链条：
             全程无读数 ⇒ 状态一直是 UNKNOWN（从没确认过"人靠近"）；
             17:25:55 掉下来一个 -95dBm（正好等于断联线），
             17:25:56 立刻无帧 ⇒ silentHeldMs 满 1s ⇒ `deepSilent` 成立 ⇒ 直接锁车。
           也就是说：**一台从没判定过"人在靠近"的车，凭空跳到了"远离"并执行锁车。**
           状态机语义上这是不成立的 —— 判"走远"的前提是先确认过"在近处"。

           原判据只写 `currentState != State.FAR`，本意是防重复锁（3.21.60 修"锁了五六次"），
           它挡住了 FAR→FAR，却没挡住 UNKNOWN→FAR。

           ⚠ 收紧后不会漏锁：这个场景若状态是 UNKNOWN，下面的 60 秒失联兜底仍会处理 ——
             它要求「末次净化值已越过远离线（≤ exitThreshold）」才锁，那天末净化 -95 满足，
             所以只是从"1 秒就锁"变成"60 秒后按规矩锁"，而不是不锁。 */
        val breakHit = !thawed && hitAt > 0L && !probeBlind && !pocketGuard &&
            !unlockSuppressNow && !relocateBlockNow &&
            silentSinceAt > 0L && silentHeldMs >= LOCK_BREAK_HOLD_MS &&
            (farSinceAt > 0L || deepSilent) &&
            now - silentLockAt >= 30_000L
        if (breakHit && currentState != State.NEAR) {
            // 条件齐了但"从没确认过靠近" ⇒ 不锁，留一条日志（限频 30s，防刷屏）
            if (now - breakSkipLogAt >= 30_000L) {
                breakSkipLogAt = now
                log("断联判锁条件已满足，但状态=$currentState（没确认过靠近）→ 本次不锁车，" +
                    "交给 60 秒失联兜底（要求末净化已越过远离线）")
            }
        }
        if (breakHit && currentState == State.NEAR && now >= lockRetryAt) {
            if (holdForEngineGuard(now, "断联判锁仍未锁")) return
            val windowTxt = if (farSinceAt > 0L) "已建 ${(now - farSinceAt) / 1000}s" else "未建"
            val wasState = currentState
            /* ★★★ 3.26.97（QL-20261127-011）：与阈值路径同一条口径 —— 先发动作，
               真发起了才把状态推到 FAR / 清窗口。被熄火闸挡下时保留 NEAR 与确认窗，
               10 秒后重判（否则熄火之后既不能重连判锁、也不能走 60 秒兜底）。 */
            val dispatched = autoAction("lock")
            if (!dispatched && lockBlockedByEngine) {
                lockRetryAt = now + LOCK_ENGINE_RETRY_MS
                log("断联判锁条件已成立（${windowTxt}），但车未熄火 → 本次不锁；" +
                    "保留状态 NEAR，" + "${LOCK_ENGINE_RETRY_MS / 1000}s 后重判（熄火即补锁）")
                return
            }
            silentLockAt = now
            silentSinceAt = 0L
            farSinceAt = 0L
            farBaseJudged = null
            currentState = State.FAR
            proximityState = "远离"
            log(">>> 远离（断联判锁：${if (!sampleValid) "无帧" else "净化 ${lastSeenDb}dBm ≤ 断联线 $LOCK_INTERRUPT_RSSI"} " +
                "已持续 ${"%.1f".format(silentHeldMs / 1000.0)}s，" +
                "确认窗=$windowTxt，原状态=$wasState）→ 蓝牙锁车 <<<")
            refreshNotification(force = true)
            pushState()
            /* ★★★ 3.24.70（用户 2026-11-21）：「**未执行的不再显示到示波器和控制日志中**」。
               竖线从「判定达成就打」改成「**真的发起了才打**」——
               autoAction 返回 false 表示被静默期 / 硬限流 / 车况门控 / 媒体抑制等门槛挡下，
               那一下既没发蓝牙也没发云端，波形上就不该留一条看起来像"锁过车"的竖线。
               时间戳仍用判定时刻 now，不随后续执行耗时而偏移。 */
            if (dispatched) scopeAddTriggerIfEnabled(now, "lock")
            return
        }
        // ★★★ 3.16.28 常连模式：失联基准 hitAt 见上方定义（广播/连接两源头取最新）。
        if (!sampleValid && !thawed && hitAt > 0L && !probeBlind) {
            val aliveMs = now - hitAt
            // ★ 3.16.x（用户 2026-10-15 定案）：**删除「强信号宽限 ×N」判定**。
            //   原设计（3.15.101）= 最后一帧够强就宽限 ×3 防误锁。实测无用：广播断了就是断了，
            //   延长宽限只是把「该锁不锁」拖长，判定正确率一点没提高。失联判锁现在只看一个门限。
            // ★ 3.15.107：下限 = 新鲜期 + 半个广播周期（15s，用户 2026-10-15 定案失联基准 60s）。早于这个值就是「样本还新鲜就锁车」——
            //   advFallbackMs（默认 45s）内的帧仍是有效判定样本，30s 就判走远自相矛盾；
            //   本车广播 30s 一帧，偶发丢 1~2 帧（Doze/扫描卡顿/遮挡）不该锁车。
            //   真走远由阈值路径（judged ≤ exitThreshold 渐弱）锁，这条只兜「彻底没帧」。
            val lostFloor = ADV_FALLBACK_MS + CONN_LOST_EXTRA_MS
            val lostLimit = maxOf(CONN_LOST_LOCK_MS, lostFloor)
            /* ★★★ 3.20.1（用户 2026-10-24）：「锁车没信号，60 秒兜底 **改成远离锁车线之后
               丢失信号，60 秒后兜底锁车**」。

               旧行为 = 只要断帧满 60s 就无条件判走远锁车。问题：人就在车边（末帧 -55dBm），
               信号被地库 / 车身遮挡 / Doze 一挡，60s 后车自己锁了 —— 人还在旁边，纯误锁。
               新规则 = **末次净化值必须已经越过「远离锁车线」（≤ 离开阈值）**，才允许兜底：
                 · 人真走远、信号渐弱出去 → 末值早已 ≤ 阈值 ⇒ 兜底照常锁（不漏锁）；
                 · 人还在附近、信号突然全断     → 末值在阈值以上 ⇒ **不锁**，等信号回来。
               ⚠ 只收紧「锁车」方向，解锁路径一个字不动。 */
            val lastPurified = rssiFilter.value()
            val crossedFarLine = lastPurified != null && lastPurified <= exitThreshold
            /* ★★★ 3.24.39：60 秒兜底同样要过「近侧前提」（见 [nearLineAt]）。
               否则「第一次走到车前、信号本来就压在锁车线下、走两步信号断了」会被兜底锁车 ——
               与 farEnter 那条是同一个根因，两处必须同改。
               ★ 3.26.174（工单 QL-20261209-008）：同 farEnter 一道，允许「恢复后的持续远侧
               证据」重建前提（[postGapFarStreak] ≥ [POST_GAP_FAR_STREAK_NEED]）——
               冻结空窗后走远、末净化停在线下方且随后彻底没帧的场景，只有这条兜底能锁；
               [nearLineAt] > 0 锚不变，从未确认过靠近的照样不锁。 */
            val nearPreOkLost = (nearLineAt > 0L && now - nearLineAt <= LOCK_NEAR_PREREQ_MS) ||
                (nearLineAt > 0L && postGapFarStreak >= POST_GAP_FAR_STREAK_NEED)
            /* ★★★ 3.21.60（diag-210123 实锤）：`currentState != State.FAR` 必须保留。
               3.21.59 曾为修「FAR 卡死不锁」把它放宽成 `|| crossedFarLine`，结果 21:00:37
               在已经锁过 2 次之后又走了一次 60s 兜底（用户"锁了五六次"的最后一发）。
               FAR = 这次离开已判过远离 ⇒ 不再重复动作。FAR 卡死的真正修法在
               restoreProximityState（落盘 FAR 不恢复），而不是放开这里。 */
            if (aliveMs >= lostLimit && currentState != State.FAR) {
                // ★★★ 3.21.04（用户 2026-11-04「大批量人在车边显示待命」）：
                //   **从来没有过有效净化值（lastPurified == null）不许继续挂着 NEAR。**
                //
                //   3.20.1 的判据是「末值必须越过远离线才兜底锁车」，方向对（别误锁），
                //   但它把「从没读到过」当成了「可能在附近」。现场后果（中继 2026-11-04）：
                //     · `D0B6EBD46B8E`：距上次命中 **108469s（30 小时）**，`RSSI=无`、
                //       `净化=无`，状态仍写 `NEAR` ⇒ 界面一直像"人就在车边"；
                //     · `D4ACDF11017F`：19028s（5.3 小时）同样卡 NEAR。
                //   这会让用户和售后都误判成"App 认为人在车边但连不上"，实际是状态从未更新。
                //   这种"零证据"只能判未知，不能判近也不能判远（判远会误锁，故不锁车）。
                if (lastPurified == null && currentState != State.UNKNOWN) {
                    currentState = State.UNKNOWN
                    proximityState = "未知"
                    farSinceAt = 0L
                    persistProximityState()
                    log("失联 ${aliveMs / 1000}s 且从未读到过有效信号（净化=无）→ 状态由 NEAR 改回「未知」（不锁车）")
                    refreshNotification(force = true)
                    pushState()
                }
                if (crossedFarLine && nearPreOkLost && now >= lockRetryAt) {
                    if (holdForEngineGuard(now, "失联兜底仍未锁")) return
                    /* ★★★ 3.26.97（QL-20261127-011）：同上 —— 先发动作，真发起了才消费证据。
                       被熄火闸挡下时**不清净化链**（清了下次连末值都没得比），保留状态重判。 */
                    val dispatched = autoAction("lock")
                    if (!dispatched && lockBlockedByEngine) {
                        lockRetryAt = now + LOCK_ENGINE_RETRY_MS
                        log("失联兜底条件已成立（末净化 ${lastPurified}dBm ≤ 远离线 $exitThreshold），" +
                            "但车未熄火 → 本次不锁；保留判定样本，" +
                            "${LOCK_ENGINE_RETRY_MS / 1000}s 后重判（熄火即补锁）")
                        return
                    }
                    currentState = State.FAR
                    farSinceAt = 0L
                    proximityState = "远离"
                    // 失联 = 无样本 ⇒ 净化链（含曲率窗）清空
                    rssiFilter.reset()
                    sampleGrid.reset()
                    // ★★★ 3.20.82：末帧可能是「从来没有过」（lastAdvRssi 初值即无样本哨兵），
                    //   以前会打印「末帧 -100dBm」—— 读日志的人会当成真采到了 -100。
                    //   现在无帧就明写「末帧 无读数」。
                    log(">>> 远离（广播已失联 ${aliveMs / 1000}s ≥ ${lostLimit / 1000}s，" +
                        "末帧 ${rssiText(lastAdvRssi)} / 末净化 ${lastPurified}dBm ≤ 远离线 $exitThreshold）→ 蓝牙锁车 <<<")
                    refreshNotification(force = true)
                    pushState()
                    // ★ 3.24.70：真的发起了才打标（未执行不画，见上一条注释）
                    if (dispatched) scopeAddTriggerIfEnabled(now, "lock")
                    return
                }
                // 未越过远离线 ⇒ 只打日志（30s 一次，别刷屏），继续往下走正常判定
                if (crossedFarLine && !nearPreOkLost && now - lostBlockLogAt >= 30000L) {
                    lostBlockLogAt = now
                    log("失联 ${aliveMs / 1000}s ≥ ${lostLimit / 1000}s 且末净化 ${lastPurified}dBm ≤ 远离线，" +
                        "但 " + (if (nearLineAt <= 0L) "本次会话从未确认过在锁车线上方"
                                 else "${(now - nearLineAt) / 1000}s 前才有") +
                        "（恢复后远侧连续 ${postGapFarStreak} 帧 < ${POST_GAP_FAR_STREAK_NEED}）" +
                        " → 不兜底锁车（3.24.39：人还没到过车边，不算离开）")
                } else if (!crossedFarLine && now - lostBlockLogAt >= 30000L) {
                    lostBlockLogAt = now
                    log("失联 ${aliveMs / 1000}s ≥ ${lostLimit / 1000}s，但末次净化值 " +
                        "${lastPurified?.toString() ?: "—"}dBm 未越过远离线 $exitThreshold " +
                        "→ 不兜底锁车（人可能还在附近，只是信号被遮）")
                }
            }
        }

        // ── ② 没有有效样本 → 不动（失联但还没到超时，就等它重播回来）──
        if (judged == null) return

        // ── ③ 判定（★ 3.16.x 重写：曲率「平滑穿越」准入 —— 值语义 → 事件语义）──────────
        //
        //   三条线把信号分成三区：
        //     近侧   = 净化值 ≥ 进入阈值（默认 -70，信号够强）
        //     安全区 = 两条阈值之间（默认 -70 ~ -80）—— **不动作**
        //     远侧   = 净化值 ≤ 离开阈值（默认 -80，信号够弱）
        //
        //   只有信号**从另一侧平滑穿过边界线**，才算一次真实的走近/走远事件：
        //     · 平滑**上穿**进入阈值（安全区/远侧 → 近侧）⇒ 解锁
        //     · 平滑**下穿**离开阈值（安全区/近侧 → 远侧）⇒ 锁车
        //   穿越那一步若不平滑（突变窜过），拦掉、不动作，重新待命。
        //
        //   「平滑」= 两个条件同时成立：
        //     · 单步不跳：|dy|  ≤ [prox.stepJumpDb]   （dy  = v2 - v1）
        //     · 弯折不急：|d2y| ≤ [prox.curvMaxDb]    （d2y = v2 - 2*v1 + v0，二阶差分）
        //   ⚠ 曲率用**二阶差分 |d2y|**，不用「曲率半径 R」—— R 在 dB 刻度下会把越大的尖峰
        //     算成越大的 R（方向反），理由见 [ProximityRssiFilter.curvatureRadius]。
        //   ⚠ 二阶差分需 3 个真实帧；纯广播 30s 一帧 ⇒ 服务刚起/恢复后头两帧（≈60s）d2y 不可用，
        //     此时**降级**为只看单步 |dy|（不空等、不误拦）。
        /* ★★★ 3.16.43（用户 2026-10-18）：「3 让曲率变成真正的曲率 —— 拦截突变，
           也不能让太平缓的作为信号。用户只需要设定一个曲率，我们就应该生成一个曲率范围。
           只动作曲率范围内的，这个范围，并且要大。」

           ── 为什么以前「曲率压根没生效」 ──────────────────────────────────
             旧的三个参数（走近准入 8dB / 走远准入 25dB / 尖峰门 10dB）全都只当**上限闸**用：
             `|d2y| > 门限 ⇒ 本次不判`。它只拦「太陡」，从不要求「必须有坡」。
             平线上 |d2y| 恒在 0~3dB，永远 < 8/25 ⇒ 闸门永远放行 ⇒ 效果上等于不存在。
             PLATE_0001 2026-10-18 15:40 实测：全程 |d2y| 最大 3dB、净化值 -75~-81（平线），
             却靠「5 秒内净涨 2dB、R=1.00」解了锁，又靠「-81 贴线 5 秒」锁了车。

           ── 现在：一个基准 → 一个**区间**（上下限都有）──────────────────
             base = [prox.curvBaseDb]（用户唯一旋钮，默认 8dB）
             W    = 当前趋势跨度（秒）
               · 净涨幅下限 needRise = max(3, base×0.6)      ← 拦「太平缓」
               · 坡度下限  slopeLo   = needRise / W           ← 每秒至少涨这么多
               · 坡度上限  slopeHi   = slopeLo × 4            ← 拦「突变」；4 倍刻意放宽
               · 弯折上限  bendMax   = base × 2               ← 拦「掏手机」式拐点
             只有落在 [slopeLo, slopeHi] 且 D ≥ needRise 且 maxD2 ≤ bendMax 的窗口才动作。
             **范围要宽**：base=8 / W=5s ⇒ 坡度 0.96~3.84 dB/s（等效 5 秒涨 4.8~19.2dB），
             正常走近（哪怕慢）都落在里面；被排除的只有「根本没在走」和「一步窜过去」。 */
        /* ★★★ 3.22.22（用户 2026-11-12）：「曲率判定 趋势解锁取消 代码删除」。
           ★★★ 3.24.05：趋势解锁的**死代码已物理删除** —— trendOn / trendWinMs / bendMax /
             shapeOk / prevShapeOk / trendTakeover / trendRelocatedHit / trendPocketOk /
             动态地板（effectiveNearFloor）全部清掉。该通道自 3.22.22 起 `trendOn = false`
             恒不可达，留着只会让读代码的人以为它还活着。
           保留的只有**锁车侧护栏**真正在用的推导：
             · curvBase → needRise → slopeLo → slopeHi → `nearCrossSlopeOk`
               （两个方向共用的「窗斜率门控」，拦单帧毛刺上穿，不是曲率判据）；
             · lockCurvBase → lockNeedFall → lockSlopeLo / lockSlopeHi（锁车方向坡度区间）。
           曲率判定（prox.curvEnable）自 3.22.22 起同样恒关，d2 不参与判定。 */
        val curvBase = 8.0
        val lockCurvBase = 6.0
        /* 曲率窗长固定 5 秒（「趋势跨度」用户旋钮已删）。 */
        val curvWinMs = 5_000L
        val needRise = maxOf(3.0, curvBase * 0.6)
        /* 锁车侧同款公式，但基准独立：净跌幅下限由 lockCurvBase 推导。 */
        val lockNeedFall = maxOf(3.0, lockCurvBase * 0.6)
        val stepJump = AdvancedConfig.int("prox.stepJumpDb").coerceAtLeast(1)
        val tri = rssiFilter.lastTriple()                 // (v2,v1,v0) 或 null
        val v1 = tri?.second ?: rssiFilter.prevValue()    // 上一帧净化值（可无）
        val dy = if (tri != null) tri.first - tri.second else rssiFilter.stepDeltaDb()
        val stepOk = abs(dy) <= stepJump
        /* 逐帧「穿越那一步」的平滑性：单步（+ 曲率开启时的方向校验）。
           ★★★ 3.20.71（用户 2026-10-30）：「曲率可以不用设置了。只用判断正负就行 …
              曲率设置默认关 … 不判断曲率，直接判断上穿或者下穿。」
           ⇒ 曲率从「必过的一道闸」降级为**可选开关**，默认关：
             · 关（prox.curvEnable = 0，默认）⇒ d2 完全不参与判定：
               上穿进入阈值就解锁、下穿离开阈值就锁车，只留单步跳变闸（抗干扰，不是曲率）；
             · 开 ⇒ 只看**正负**、不再比量值：
               走近上穿那一步不许是下弯（d2 < 0 = 正在掉头 ⇒ 拒判），
               走远下穿那一步不许是上弯（d2 > 0 = 折返 ⇒ 拒判）。
           旧版的 bendMaxDb / lockBendMaxDb「量值区间」判据仍保留在**趋势解锁**的形状判据里
           （该开关已于 3.22.22 删除，相关判据与常量在 3.24.05 一并清掉）。 */
        // ★★★ 3.24.05：curvOn 常量删除 —— 3.22.22 起恒关，直接收敛成「只卡单步跳变」。
        val smoothNear = stepOk
        val smoothFar = stepOk

        var usedWinMs = curvWinMs
        var bend = try { rssiFilter.pathBend(usedWinMs) } catch (_: Throwable) { null }
        if (bend == null || bend.n < 3) {
            usedWinMs = curvWinMs * 2
            bend = try { rssiFilter.pathBend(usedWinMs) } catch (_: Throwable) { null }
        }
        if (bend == null || bend.n < 3) {
            usedWinMs = curvWinMs * 3
            bend = try { rssiFilter.pathBend(usedWinMs) } catch (_: Throwable) { null }
        }
        val effSec = usedWinMs / 1000.0
        val slopeLo = needRise / effSec
        /* 上限 = 下限 × 4（**刻意放宽**：「范围要大」）。5 秒窗 ⇒ 最多 24dB / 5s 仍算走近；
           真正一帧窜 28dB 的突变由单步闸（stepJump 20dB）先拦，这里只是第二道。 */
        val slopeHi = slopeLo * 4.0
        /* ★ 3.18.1：锁车侧坡度区间。下限 = 锁车基准净跌幅 ÷ 实际窗长；上限 = 下限 × 8
           （比解锁侧更宽 —— 走远是「衰减 + 人体遮挡 + 多径」三重叠加，掉得比走近快得多，
            卡 4 倍会出现「干脆利索走远反而锁不上」；一帧窜几十 dB 的突变由单步闸先拦掉）。 */
        val lockSlopeLo = lockNeedFall / effSec
        val lockSlopeHi = lockSlopeLo * 8.0

        /* ★ 3.16.90：窗形状计算整体上移到穿越判定之前 —— 曲率方向门控（nearCrossSlopeOk）
           要用窗斜率 bend / slopeHi，原来它在穿越判定之后才算，引用会编译不过。 */
        // 穿越（只在**真收到新广播帧**时可能成立：同一帧在新鲜期内复用 ⇒ v1==v2 不跨线）
        // ★ 3.16.40：解锁方向再叠两道**空窗门** ——
        //   ① 空窗（断帧超限）后的第一帧不判上穿；
        //   ② 恢复后 GAP_RECOVER_MS 内整段不判（拆成两步的跳变也拦得住）。
        //   实锤：PLATE_0002 断 7s 后 -85→-57→-72，首帧 -66 不判、第二帧却"跨步只 4dB"照过 ⇒ 误开门。
        /* ★ 3.16.90：曲率方向门控 —— 窗内斜率明显下行（≤ −slopeHi，正走远途中）时，
           单帧毛刺上穿不判解锁（真走近的窗斜率不会是深负）。bend=null（数据不足）不拦。 */
        val nearCrossSlopeOk = !(bend != null && bend.slope <= -slopeHi)
        /* ★ 3.20.62：口袋遮挡翻转后的静默期内，两个方向的"跨线"一律不成立 ——
           那一段的 10~15dB 台阶既不表示走近也不表示走远。 */
        val crossedNear = newFrame && !frameAfterGap && !inGapRecovery && !pocketGuard &&
            v1 != null && v1 < enterThreshold && judged >= enterThreshold &&
            nearCrossSlopeOk
        /* ★★★ 3.26.192：判定否决核对（QL-20261210-005/012 两单的翻车帧都是
           「数值上穿成立但被门拦掉」，而 crossedNear=false 时代码一条日志都不打，
           「这一帧为什么没解锁」在包里查不到，只能靠重放反推）。
           条件 = 本帧数值上确实从下方跨到上方（v1 < 进阈值 ≤ judged），但 crossedNear=false
           —— 被哪道门拦下如实写。限频：同原因 10s 一条（贴线抖动会连续多帧同因），
           原因切换立即打。纯核对：不参与任何判定。 */
        if (newFrame && v1 != null && v1 < enterThreshold && judged >= enterThreshold && !crossedNear) {
            val vetoReason = when {
                pocketGuard -> "口袋遮挡静默期"
                inGapRecovery -> "空窗恢复期（GAP_RECOVER_MS 内整段不判）"
                frameAfterGap -> "空窗后首帧（断帧超限不判穿越）"
                !nearCrossSlopeOk -> "窗斜率深负（下行途中毛刺）"
                else -> "未知门（出现即异常，请回报）"
            }
            val vetoNow = System.currentTimeMillis()
            if (vetoReason != lastVetoSig || vetoNow - lastVetoAt >= 10_000L) {
                lastVetoSig = vetoReason
                lastVetoAt = vetoNow
                log("判定否决：数值上穿 $v1 → $judged 已跨 $enterThreshold，" +
                    "被「$vetoReason」拦下（crossedNear=false；3.24.99 后无凭空补判）")
            }
        }
        val crossedFar = newFrame && !pocketGuard &&
            v1 != null && v1 > exitThreshold && judged <= exitThreshold

        /* ★★★ 3.24.05：趋势解锁死代码整块删除 ——
           trendOn / trendWinMs / bendMaxX10 / trendRLimitX10 / slopeOk / riseOk / gapLimitMs /
           shapeOk / prevShapeOk / relLiftOk / crossedNearRel 全部清掉
           （trendOn 恒 false ⇒ relLiftOk、crossedNearRel 恒 false）。
           保留 `bend`：nearCrossSlopeOk（拦单帧毛刺上穿）与锁车侧 farRising 仍在读它。 */

        // ⚠ 平滑穿越不成立 ⇒ 如实记一笔（否则「曲线上没穿过线却开门」又是悬案）
        if (newFrame && crossedNear && !smoothNear) {
            log("判定拦截：跨步=${dy}dB（只卡单步 ≤ $stepJump dB）｜" +
                "靠近方向 平滑穿越未成立（净化 $v1 → $judged 跨线）")
        }
        if (newFrame && crossedFar && !smoothFar) {
            log("判定拦截：跨步=${dy}dB（只卡单步 ≤ $stepJump dB）｜" +
                "远离方向 平滑穿越未成立（净化 $v1 → $judged 跨线）")
        }
        val nearHitAbs = crossedNear && smoothNear

        /* ★★★ 3.26.151：**归位后持续爬升补判** —— 只补「有过程」的那一种。
           背景与本条的防误判条件见 [RELOC_CLIMB_WIN_MS] 注释。
           这里先累积过程证据，再判本条是否成立；不成立时不影响任何既有通路。 */
        if (newFrame && judged != null && relocFixAt > 0L && !relocFixUsed) {
            if (now - relocFixAt > RELOC_CLIMB_WIN_MS) {
                relocFixAt = 0L          // 窗口过期，本段归位证据作废（下次归位重新记）
            } else {
                relocClimbN++
                if (judged < relocClimbLow) relocClimbLow = judged
            }
        }
        /* ★ 3.26.151：防误判第三道 —— 车况**明确**「已锁 + 未熄火」（人在车里 / 怠速）
           就不补判。读到 null 一律放行：老钥匙不推锁态，不能因为读不到让人罚站
           （3.24.75 的教训）。这里只在有明确反证时拦。 */
        val cabinLockedEngineOn = try {
            com.qinl.car.pub.CarStateGate.lockedMemo() == true &&
                com.qinl.car.pub.CarStateGate.engineOffMemo() == false
        } catch (_: Throwable) {
            false
        }
        val relocClimbHit = !relocFixUsed && relocFixAt > 0L &&
            now - relocFixAt <= RELOC_CLIMB_WIN_MS &&
            relocatedFromFar && !relocatedFromSuddenGap &&
            !cabinLockedEngineOn &&
            relocClimbN >= RELOC_CLIMB_MIN_N &&
            judged != null && judged >= enterThreshold &&
            (judged - relocFixRssi) >= RELOC_CLIMB_DB &&
            relocClimbLow >= relocFixRssi - RELOC_CLIMB_TOL &&
            smoothNear
        /* ★★★ 3.24.05：趋势接管（trendTakeover）删除 —— trendOn 恒 false ⇒ 该值恒 false，
           下面 nearHit 一直是 else 分支在跑，留着只会误导。 */
        /* ★★★ 3.16.67（用户 2026-10-20）：「**明明上穿解锁线了，为什么不不解锁**」——
           阈值通道（趋势解锁=关，也是绝大多数人的默认态）的归位补判。
           三处证据（3.16.66 双车）：
             · PLATE_0007 22:29:40 锁车三步占用 → 22:30 信号 -100→-70 陡升 → 波形上绿线一根没有；
             · PLATE_0008 22:21 同样一次上穿无绿线（第二次 22:22:25 才开）；
             · 两车设置里「趋势解锁」都是关（该开关已于 3.22.22 删除）⇒ 3.16.55 那条补判
               当时写在 trendTakeover 分支里，对它们**完全不生效**（nearHit 直接等于 nearHitAbs）。
           条件（全部满足才补判）：
             · 归位发生在 ABS_RELOCATE_MS 内；
             · 归位前 30 秒内确实低于过进入阈值（[seenBelowEnterAt] 护栏 = ABS_RELOCATE_MS × 3：
               断档本身就要吃掉 ~10s，若护栏与补判窗口同宽，正好卡在边界外判不过）；
             · 本帧是新帧、帧级平滑、现值 ≥ 进入阈值。
           防误开：归位本身要求「连续两帧 ≥ 进入阈值」，本就已证明位置在近侧；
             再加 seenBelowEnterAt 窗口 ⇒ 冷启动/人在车里（从没低于过阈值）永远不会补判。

        ★★★ 3.21.54（用户 2026-11-07「采集开始时人已经在车边了，没解锁，手动解的」）：
           **停采恢复后的第一帧必须能开门 —— 原来这里必死。**

           现场（diag-20261107-115902 / PLATE_0020 / 荣耀 BKQ-AN90）：
             · 11:43:54 起 WiFi 停采，休眠 2851 秒（47.5 分钟）；
             · 11:53:30 走出 WiFi 覆盖 → 恢复采集 → 11:53:30 connectGatt → 11:53:31 首个 RSSI=-48；
             · 11:53:31 `状态归位：连续两帧 ≥ -80（-48/-49）但原状态=FAR，仅归位、不动作`；
             · 之后每帧都在阈值上方 ⇒ **一次都没解锁，用户手动按的钥匙**。

           为什么三条路全死：
             · `crossedNear`（上穿事件）—— 恢复时第一帧就已经在阈值上方，没有"从下往上穿"这个过程；
             · `absRelocatedHit` —— 要求 seenBelowEnterAt 在 30 秒内，而**休眠期间没有采样**，
               这个时间戳永远是 0（或几十分钟前）；
             · （当时还有第三条 `trendRelocatedHit`，已随趋势解锁于 3.22.22 删除）

           即：「停采/休眠越久，恢复后越不可能解锁」，与"停采省电"直接冲突。
           修法：归位时原状态是 FAR（= 上一次判定确实是"走远"），这本身就是
             「人从远侧走到了近侧」的完整证据 —— 与 seenBelowEnterAt 等价，且不依赖
             休眠期间的数据。位置门（judged ≥ enterThreshold）原样保留，不放松。 */
        // ★ 3.23.6：充电停采恢复窗口内，一切"归位直通"都不给（拔插头 ≠ 走近）
        val chargeResumeGuard = chargeResumeAt > 0L && now - chargeResumeAt <= RESUMED_TRUST_MS
        val absRelocatedHit = !relocatedFromSuddenGap && !chargeResumeGuard &&
            relocatedNearAt > 0L && now - relocatedNearAt <= ABS_RELOCATE_MS &&
            (relocatedFromFar ||
                (seenBelowEnterAt > 0L && now - seenBelowEnterAt <= ABS_RELOCATE_MS * 3)) &&
            newFrame && smoothNear && judged != null && judged >= enterThreshold
        /* ★★★ 3.23.2：冷启动归位补判（见 [relocatedColdStrong]）。
           与 [absRelocatedHit] 并列、互不覆盖：那条要求"真的在阈值下待过"，这条只认
           "服务重启后第一眼就在车边"。位置门更严（+10dB 归位 / +6dB 补判）。
           ★ 3.23.6：**充电停采恢复必须排除** —— 否则「车内充电 → 拔插头」会被当成
             "服务冷启动后第一眼就在车边"，3 秒后自动解锁。现场就是拔线即开门。 */
        val coldRelocatedHit = relocatedColdStrong && !chargeResumeGuard &&
            relocatedNearAt > 0L &&
            now - relocatedNearAt >= COLD_RELOCATE_HOLD_MS &&
            now - relocatedNearAt <= COLD_RELOCATE_WIN_MS &&
            newFrame && smoothNear && judged != null &&
            judged >= enterThreshold + COLD_RELOCATE_HOLD_DB
        /* ★★★ 3.24.05：nearHit 只剩三条阈值通道（trendTakeover 分支已随趋势解锁删除）——
           平滑上穿（主） / 归位后 10s 补判 / 冷启动归位 3~60s 补判。 */
        /* ★★★ 3.24.06（用户 2026-11-17）：「**停止采集后 1 分钟内 / 无信号 1 分钟后，
           突然出现的信号在解锁线上方，都要发解锁**」。

           现场：小米 14 Ultra 息屏 27 分钟零采样，人一直站在车边（-63dBm），
           系统恢复采集时首帧已经在解锁线上方 —— 三条老通路全灭：
             · `crossedNear`  要「v1 < 阈值 且 本帧 ≥ 阈值」，恢复首帧 v1 是断前旧值，没有上穿过程；
             · `absRelocatedHit` 要「30 秒内有过低帧」，空窗期没有采样 ⇒ 时间戳早过期；
             · `coldRelocatedHit` 要「首帧比阈值还高 6dB 且等 3 秒」，人站定后信号常在
               阈值 ±3dB 抖动 ⇒ 够不着那个 +6dB。
           ⇒ 单开一条「恢复直通」：恢复后 60 秒窗口内，只要**连续 3 帧**都站在解锁线上方就开门。
             不要求「低于过阈值」、不要求「高 6dB」、不等 3 秒。

           ★ 3.24.16（用户 2026-11-17）：**从"首帧即解锁"改成"连续 3 帧"**。
             原因：没信号时突然冒出一个采样点就开门，单点毛刺被当成走近，误解锁太容易。
             计数见上面 [resumeHitStreak]（在 judged 算完后维护）。

           护栏（保命不保误）：
             · 只认「采集刚恢复」这一刻起 [RESUME_UNLOCK_WIN_MS]（60 秒）内的帧，
               常态走近仍走阈值通道；
             · ★ 3.24.46：这次恢复若是**媒体蓝牙刚断开**拉起的（= 熄火，人在车里 /
               就在车机旁边，信号恒在解锁线上方）⇒ 整段不成立，见 [resumeFromMediaLost]；
             · 当前状态不能是 NEAR（已在近侧就没有"恢复直通"可言，避免重复解锁）；
             · 仍要过帧级平滑闸（stepOk），一帧窜几十 dB 的假峰不算；
             · ★ 3.24.07：充电停采恢复**不再整段排除**，同样受 60 秒窗口约束
               （用户「停机/恢复都是秒级，1 分钟余量足够」）。 */
        /* ★★★ 3.24.49（用户 2026-11-19「靠近不解锁」diag-20261119-225005）：
           **「状态归位」只要 2 帧，恢复直通要 3 帧 —— 恢复直通天生慢一帧，必被归位抢先吞掉。**
           现场（22:48，阈值 进-85/离-88）：
             · 22:48:41 非计划长空窗 316s 恢复（`collectResumeAt` 登记）；
             · 22:48:43 净化 -84（streak=1）；
             · 22:48:44 净化 -80（streak=2）—— 同帧先跑「状态归位（原状态 FAR，仅归位不动作）」
               ⇒ currentState 变 NEAR，`relocatedFromSuddenGap` 又让归位补判失效；
             · 22:48:45 净化 -76（streak=3）—— 其余条件全成立，只被 `currentState != NEAR` 否掉。
               ⇒ 一次都没解锁；此后人一直站在车边（全程在线上方），永远武装不上、永远不再判。
           归位只是"改显示"，它翻出来的 NEAR **不是"已经解过锁"**的证据 ⇒ 不能拿它否掉恢复直通。
           证据用专用的 [stateFixNearAt]（只有「状态归位」会写），不复用 [relocatedNearAt] ——
           后者在服务重建恢复 NEAR 时也会写，那条路有它自己的冷启动补判门，不能顺带放宽。
           动作真发出去后 `stateFixNearAt` 立即清零（见下发成功分支），
           所以这条不会让同一次走近反复解锁；10 秒窗口只为容忍丢 1~2 帧。 */
        val nearJustRelocated = stateFixNearAt > 0L && now - stateFixNearAt <= 10_000L
        val resumeFirstHit = newFrame &&
            collectResumeAt > 0L && now - collectResumeAt <= RESUME_UNLOCK_WIN_MS &&
            !resumeFromMediaLost &&          // ★ 3.24.46：媒体断开的恢复（熄火）不吃直通
            !relocatedFromSuddenGap &&       // ★ 3.26.141：非计划长空窗恢复首点在上方不算靠近（3.22.22）
            !chargeResumeGuard &&            // ★ 3.26.141：充电停采恢复不给直通（3.23.6）
            (currentState != State.NEAR || nearJustRelocated) &&   // ★ 3.24.49：归位抢跑不算"已解过锁"
            resumeHitStreak >= RESUME_HIT_NEED &&
            judged != null && judged >= enterThreshold &&
            smoothNear

        /* ★★★ 3.24.64（用户 2026-11-20 diag-20261120-163604「开车停下来等红绿灯解锁」）：
           「只有位置、没有过程」的补判，必须先证明车在等人开门。

           现场：16:34:32 vivo 把进程杀了（第 87 次冷启动），
             4 秒后广播首帧 -54dBm；落盘状态恢复 NEAR
             ⇒ coldRelocatedHit 成立 ⇒ 直接发解锁。人在开车等灯，四门被解。

           为什么 CarStateGate 没拦住：进程刚重启，brief 是空的
             ⇒ 「缓存过期 / 没有 ⇒ 判不出 ⇒ 默认放行」直接 Pass。
             「位置证据」在车里和刚走到车边是一模一样的，只有车况能分。

           判据（只拦这两条，真上穿与 absRelocatedHit 不受影响）：
             · 锁状态读不到（null）⇒ 无从排除「人在车里」，不动作；
             · 已锁 + 未熄火（明确判出）⇒ 人在车里锁着门开车 / 怠速，不动作。
           熄火状态读不到（null）时放行 —— 那是「你真的走到车边了」的正常路径，
           不能因为车况没刷新就罚站。 */
        /* ★★★ 3.24.75（用户 2026-11-21 定案，原话）：
           「**不管是老钥匙还是新钥匙。只要上穿就解锁、下穿就上锁。不加云端判定，除非抑制拦截。**」

           原来这里对「只有位置、没有过程」的补判加了一道 3.24.64 护栏
           （锁状态读不到 / 已锁+未熄火 ⇒ 不动作）。它在老钥匙车上是**永久生效**的：
           老钥匙蓝牙不推 0x3D，锁态只能从云端拿，云端又是 3~6 秒同步 + 5 秒新鲜闸
           ⇒ 读到 null ⇒ 人走到车边也**不解锁**（PLATE_0011 08:46:22
             「补判解锁被拦：锁状态读不到（车况未到 / 刚重启）」实证）。

           ⇒ 整条撤除。误判风险交回波形自己承担：连续上升沿 + 越过进入阈值 +
             之前确实在离开线下方（这三条本来就是"人从远处走过来"的物理证据），
             不再拿一份读不到的车况当门槛。 */
        /* ★★★ 3.24.99（用户 2026-11-22「我让你取消的是**信号突然出现在解锁线上方**，
           这种发解锁指令的这个代码」）：
           **只留平滑上穿 [nearHitAbs]，下面四条补判全部剔除。**

           它们共同的特征就是用户说的那一句 —— 不要求「人从下面走上来」，
           只要某一帧读数已经站在解锁线上方，就发解锁：
             · [absRelocatedHit]  —— 空窗归位：只要 30s 内有过低帧 + 现在在上方
             · [coldRelocatedHit] —— 冷启动归位：服务刚起来第一帧在上方就开
             · [resumeFirstHit]   —— 采集恢复直通：停采恢复后连续几帧在上方就开
             · [nearHitTrust]     —— 状态异常时单帧上穿也认（并入 unlockFresh 后仍受 nearRearmed 约束）

           主上穿仍要三条硬证据，一条都不少：
             ① crossedNear  上一帧在阈值**下方**（真的穿过来了）
             ② smoothNear   本帧跨步不超标（不是跳变）
             ③ nearRearmed  之前真的跌破过离开阈值（人确实离开过）

           ⚠ 代价：手机冷启动 / 长时间空窗恢复后，第一次走近可能要等信号
             真的从下方走上来才解锁（不再"开机就在车边直接开"）。这是用户要的方向。 */

        /* ★★★ 3.26.203：断联前基线窗维护 —— 链路活着时滚动（窗口裁剪），恢复首帧判定完清空。
           恢复首帧那一拍：窗口内容还是断链前的记录（空窗期冻结不裁剪）——
           ★ 3.26.203a 修正：先取基线快照**再**清空（原实现先 clear 后读=闸读空表恒不触发）。 */
        var preGapN = 0
        var preGapLow: Int? = null
        var preGapTail = Long.MAX_VALUE
        if (newFrame && judged != null) {
            if (frameAfterGap) {
                preGapN = preGapVals.size
                preGapLow = if (preGapN >= PRE_GAP_MIN_N) preGapVals.min() else null
                preGapTail = preGapTimes.lastOrNull()?.let { now - it } ?: Long.MAX_VALUE
                preGapTimes.clear(); preGapVals.clear()
            } else {
                preGapTimes.addLast(now); preGapVals.addLast(judged)
                while (preGapTimes.isNotEmpty() && now - preGapTimes.first() > PRE_GAP_WIN_MS) {
                    preGapTimes.removeFirst(); preGapVals.removeFirst()
                }
            }
        }

        /* ★★★ 3.26.197：首帧持续确认窗状态机（证据攒取 / 作废，见 [holdFixAt] 注释）。
           开窗只在恢复首帧；窗内每拍复评：跌落 / 口袋 / 超时作废，新帧在线上则计数。 */
        if (newFrame && holdFixAt == 0L && judged != null && judged >= enterThreshold &&
            frameAfterGap && !pocketGuard && !resumeFromMediaLost && !chargeResumeGuard
        ) {
            /* ★★★ 3.26.203（QL-20261211-014）：断联前基线闸 ——
               断链前近 12s 最低点都在解锁线上方 = 人从未走远（坐车内/站车边），
               重连只是链路恢复不是走近 → 不开确认窗、不补判解锁。 */
            if (preGapLow != null && preGapLow >= enterThreshold &&
                preGapTail <= frameGapMs + PRE_GAP_TAIL_MAX_MS && frameGapMs <= PRE_GAP_MAX_GAP_MS
            ) {
                log("首帧确认窗不开：断联前 $preGapN 帧最低 ${preGapLow}dBm 仍压在解锁线 " +
                    "$enterThreshold 上方（人未离开）→ 重连只恢复链路，不算走近（空窗 ${frameGapMs / 1000}s）")
            } else {
            holdFixAt = now
            holdFixRssi = judged
            holdN = 1
            holdLow = judged
            log("首帧确认窗开：恢复首帧 $judged 已在解锁线 $enterThreshold 上方 → 需持续 " +
                "${HOLD_CONFIRM_MIN_MS / 1000}s（≥${HOLD_CONFIRM_MIN_N} 帧在线上）才补判解锁，" +
                "跌出 $enterThreshold - ${HOLD_CONFIRM_TOL_DB}dB 即作废")
            }
        } else if (holdFixAt > 0L) {
            when {
                judged != null && judged < enterThreshold - HOLD_CONFIRM_TOL_DB -> {
                    log("首帧确认窗作废：信号 $holdLow → $judged 跌出解锁线容差（人不在车边 / 走远中）")
                    holdFixAt = 0L; holdN = 0
                }
                pocketGuard -> {
                    log("首帧确认窗作废：口袋遮挡静默期")
                    holdFixAt = 0L; holdN = 0
                }
                now - holdFixAt > HOLD_CONFIRM_WIN_MS -> {
                    log("首帧确认窗超时作废（${HOLD_CONFIRM_WIN_MS / 1000}s 内未凑齐持续证据）")
                    holdFixAt = 0L; holdN = 0
                }
                newFrame && judged != null && judged >= enterThreshold -> {
                    holdN++
                    if (judged < holdLow) holdLow = judged
                }
            }
        }
        /* 放行门：持续证据（N 帧 + 时长）齐了、当前仍在线上、观察期已过、无口袋、
           无「人在车里」明确反证（锁态+熄火读得到才拦，null 放行 —— 3.24.75 口径）。 */
        val firstHoldHit = holdFixAt > 0L &&
            holdN >= HOLD_CONFIRM_MIN_N && now - holdFixAt >= HOLD_CONFIRM_MIN_MS &&
            judged != null && judged >= enterThreshold &&
            !inGapRecovery && !pocketGuard && !cabinLockedEngineOn

        val nearHit = nearHitAbs || relocClimbHit || firstHoldHit

        // ── 解锁：平滑上穿进入阈值（+ 两档归位补判）──
        /* ★★★ 3.24.73（用户 2026-11-21「从远距离靠近任何一个方向都能够解锁」）：
           **信标独立通道的解锁腿** —— 车机那条腿走下面，这条腿走这里，任意一条成立就开门。
           为什么必须单独一条：车机发射器只在车上一处（耳朵/后视镜一带），从车尾方向走来
           时车身把车机信号压到 -72~-85（低于 -71 进入线），而信标就在后备箱 1 米内、读数
           -45 —— 旧版把信标折算成车机量纲后被 44dB 的「遮蔽偏置」吃掉，等于没有。
           这里直接用信标自己的门槛判：≥ 门槛 且 5 秒内有过低点（上穿）且持续 1.5 秒。 */
        /* ★★★ 3.24.84（用户 2026-11-21「谁强肯定用谁」）：**删掉「车机很远时信标不许开门」这道否决。**

           3.24.73 的护栏本意是防「车机 -89、信标 -69，10 米外误开」。但它分不清两种 -89：
             · 人真的走到 10 米外（信标也该跟着弱下去）
             · 人绕到车尾，车身把车机挡住（信标就在旁边 -25）
           PLATE_0029 现场（22:20:39）就是后者：从车头绕到车尾，车机 -70→-93，被判「走远」锁车；
           站到后备箱前时 carVeryFar 恒成立 ⇒ 信标这条腿永远被否 ⇒ 再也解不开。

           现在融合已经 `maxOf(车机, 信标)`（见上面的 fusedSample），"车机低但信标高"这件事
           在融合层就已经正确表达成「人在信标近处」。这里再拦一次等于把刚取到的强者又扔掉。
           ⇒ 否决撤除。信标腿只保留「门槛 + 上穿 + 持续 1.5 秒」三条物理证据。 */
        if (bcnNearHeld && bcnRising && nearRearmed &&
            currentState != State.NEAR && !pocketGuard && now >= bcnRetryAfter
        ) {
            log(">>> 靠近（源=信标 独立通道 ${bcnSample}dBm ≥ 门槛 ${bcnThr}dBm，" +
                "已持续 ${(now - bcnNearSince) / 1000}s）→ " +
                (if (AUTO_UNLOCK_NEAR_ENABLED) "蓝牙解锁" else "走近解锁已停用，只更新状态") + " <<<")
            /* ★ 3.24.73：**先发动作，真发起了才置 NEAR**。
               置了 NEAR 又被闸挡下，`nearRearmed` 已清 ⇒ 这一次靠近就永远丢了
               （3.24.39 在车机那条腿上踩过同一个坑）。挡下时只推 3 秒重试，
               不置状态，避免 1Hz 刷判定。 */
            // ★ 3.24.95：停用期间照常把状态推到 NEAR（否则每帧重判、日志刷屏），但不发指令。
            val dispatched = if (AUTO_UNLOCK_NEAR_ENABLED) autoAction("unlock") else true
            if (dispatched) {
                currentState = State.NEAR
                proximityState = "靠近"
                nearRearmed = false
                refreshNotification(force = true)
                pushState()
                if (AUTO_UNLOCK_NEAR_ENABLED) scopeAddTriggerIfEnabled(now, "unlock")
            } else {
                bcnRetryAfter = now + 3_000L
                log("信标解锁被闸挡下 → 3 秒后若仍在车边再判一次（不丢这一次靠近）")
            }
            return
        }

        // ── 解锁：平滑上穿进入阈值（+ 两档归位补判）──
        //   ★ 3.16.55：归位补判窗口内状态已是 NEAR 也允许进门（进门后立刻清标记，
        //     恢复"状态 NEAR 不重复解锁"的常态；标记只活 2 分钟）。
        /* ★★★ 3.24.27（用户 2026-11-18 diag-20261118-090828「靠近不解锁，解锁线上传了没有解锁」）：
           **继承来的 NEAR 把一个真上穿活活吞掉了。**

           现场：08:34~09:03 直连盲连 83 次全部「建连 5000ms 零回调」，30 分钟零采样；
           人下车走远时没法判 FAR（没帧），currentState 就一直停在 NEAR（上次会话继承的）。
           09:04:04 净化 -80 → -76 真上穿 -78：crossedNear / smoothNear / nearHitAbs 全部成立，
           但 unlockFresh = (currentState != NEAR) = false ⇒ 直接跳过，日志「控车 0 成 0 败」。

           修法：**真上穿本身就是"人从阈值下方走到上方"的硬证据**，不该被一个继承来的
           NEAR 否掉。加一条并列通路 nearHitTrust。
           位置门（judged ≥ enterThreshold）、平滑闸（smoothNear）、曲率方向门控原样保留。

           ## ★★★ 3.24.28 修正（用户 2026-11-18「波形很稳定 为什么会反复触发解锁」
              diag-20261118-101335）：
           3.24.27 的冷却挂在 `ActionFeedback.lastUnlockOkAt`（**上次解锁成功**）上 ——
           自动解锁一直被别的守卫拦着（临时下车 / 开关关闭）时它永远是 0，
           `now - 0` 恒大于 60 秒 ⇒ 冷却形同虚设。
           现场：阈值 进-76 / 离-88，净化在 -77 ↔ -76 之间抖，抖一次就 `crossedNear` 一次，
           一个 14 分钟的包里连打 99 行「>>> 靠近」（都被临时下车拦下、一帧没发，但判定层不该这么抖）。
           ⇒ 把「时间冷却」换成**重新武装**（滞回）：状态已是 NEAR 时，净化必须真的跌到
             **离开阈值以下**（= 用户自己设的「走远」线）再上穿，才算一次新的「走近」。
             · 阈值附近 ±1dB 抖：永远武装不上 ⇒ 不再触发、也不再刷日志；
             · 真走远(-87)又走回来(-73)：跌破 -88 ⇒ 武装 ⇒ 上穿 ⇒ 正常解锁。
           见 [nearRearmed]。 */
        val nearHitTrust = nearHitAbs && nearRearmed
        /* ★ 3.26.197：firstHoldHit 并入 unlockFresh —— 空窗恢复时落盘状态若已是 NEAR
           （人一直在车边，只是断链），firstHoldHit 必须能武装这一轮；它是一次性窗口
           （发出即清），不会造成重复解锁。 */
        val unlockFresh = currentState != State.NEAR || nearHitTrust ||
            (nearJustRelocated && resumeFirstHit) ||      // ★ 3.24.49：归位抢跑后仍允许恢复直通收尾
            (relocatedNearAt > 0L && now - relocatedNearAt < 120_000L) ||
            firstHoldHit
        if (!unlockFresh && nearHit) {
            log("解锁被拦：判定已成立但状态已是 NEAR，且本轮还没跌到离开阈值以下（未重新武装）→ 不重复解锁")
        }
        /* ★★★ 3.24.78：**锁后冷静期到期补判**（见 [unlockRetryAt]）。
           19:54:00 那次上穿被冷静期挡下后，`currentState` 已置 NEAR、`nearRearmed` 已清，
           上穿事件本身又只发生一帧 ⇒ 不补判就永远开不了门。 */
        if (unlockRetryAt > 0L && now >= unlockRetryAt) {
            if (judged != null && judged < enterThreshold) {
                unlockRetryAt = 0L
                unlockBlockAt = 0L                 // ★ 3.24.79：这次没成，延迟说明作废
                unlockBlockReason = ""
                log("锁后冷静期补判作废：人已不在车边（净化 $judged < $enterThreshold）")
            } else if (now - unlockRetryAt > UNLOCK_RETRY_WIN_MS) {
                unlockRetryAt = 0L
                unlockBlockAt = 0L
                unlockBlockReason = ""
                log("锁后冷静期补判超时（${UNLOCK_RETRY_WIN_MS / 1000}s 内没等到可用读数）")
            } else if (judged != null && smoothNear && newFrame) {
                /* ★★★ 3.26.208（审查 3-1）：**先发动作，真发起才消费证据。**
                   原来 unlockRetryAt / nearRearmed 在 autoAction 之前就清掉，动作链被 TEMP 闸
                   （重建静默 / 硬限流 / 忙）挡下后补判意图直接丢 —— 真走近再也不解锁，只能手动拉门。
                   与 3.24.39「先发动作真放行才清证据」同一哲学，3.24.78 当时漏了这一处。
                   TEMP 挡下：保留补判证据 1s 后重试（窗口仍由 retryBase+WIN 封顶，不无限循环）；
                   「人已离开 / 超时没读数」两个作废分支在上方，口径不变。 */
                val retryBase = unlockRetryAt
                val ok = if (AUTO_UNLOCK_NEAR_ENABLED) autoAction("unlock") else true
                if (ok) {
                    unlockRetryAt = 0L
                    currentState = State.NEAR
                    proximityState = "靠近"
                    nearRearmed = false
                    log(">>> 靠近（锁后冷静期已过，人还在 $judged ≥ $enterThreshold，本帧平滑）→ " +
                        (if (AUTO_UNLOCK_NEAR_ENABLED) "补发蓝牙解锁" else "走近解锁已停用，只更新状态") + " <<<")
                    refreshNotification(force = true)
                    pushState()
                    if (AUTO_UNLOCK_NEAR_ENABLED) scopeAddTriggerIfEnabled(now, "unlock")
                    relocatedNearAt = 0L
                    stateFixNearAt = 0L
                    relocatedFromFar = false
                    relocatedFromSuddenGap = false
                    relocatedColdStrong = false
                    relocFixUsed = true
                    relocFixAt = 0L
                    holdFixAt = 0L; holdN = 0        // ★ 3.26.197：动作已补发，首帧窗一并清
                } else {
                    unlockBlockAt = 0L
                    unlockBlockReason = ""
                    if (now - retryBase <= UNLOCK_RETRY_WIN_MS) {
                        unlockRetryAt = maxOf(unlockRetryAt, now + 1_000L)
                        log("锁后冷静期补判：动作链被 TEMP 闸挡下 → 保留补判证据，1s 后重试" +
                            "（窗口剩 ${(UNLOCK_RETRY_WIN_MS - (now - retryBase)) / 1000}s）")
                    } else {
                        unlockRetryAt = 0L
                        log("锁后冷静期补判：动作链持续被挡下超过 ${UNLOCK_RETRY_WIN_MS / 1000}s 窗口，作废")
                    }
                }
                return
            }
        }
        if (unlockFresh && nearHit) {
            // ★★★ 3.20.39：**先把归位时刻存下来再清零** —— 原来先 `relocatedNearAt = 0L`
            //   再在日志里写 `(now - relocatedNearAt)/1000`，打出来是 17 亿秒这种鬼数字
            //   （等于把纪元秒当成了"多少秒前"）。日志要能用来复盘，这种值一眼就把人带偏。
            val relocAt = relocatedNearAt
            currentState = State.NEAR
            proximityState = "靠近"
            nearRearmed = false                 // ★ 3.24.28：这次「走近」已被采纳，等下次跌破离开阈值再武装
            /* ★★★ 3.24.39（用户 2026-11-19「全改」，diag-20261119-074305）：
               **先发动作，动作真被放行才清证据。**
               现场：41:21 归位补判成立 → 41:21 自动解锁被「服务刚重建静默期剩余 2s」拦下，
               而证据（relocatedNearAt / relocatedColdStrong）在拦下**之前**就被清成 0
               ⇒ 静默期结束后同一份证据已经没了，之后 13 分钟一次解锁判定都没有，
               41:34 用户手动解锁。
               ⇒ [autoAction] 改成返回「有没有真的往下走」：被闸挡下就**保留证据**，
                 下一帧（静默期最多还剩几秒）闸一开，同一条通路立刻补发。
                 证据本身有窗口（归位 10s / 冷启动 60s），不会无限重试。 */
            // ★ 3.26.192：nearHit = nearHitAbs || relocClimbHit（3.24.99 / 3.26.151），进了这个
            //   unlockFresh && nearHit 分支就只有这两条可达 —— 原 viaText 里
            //   resumeFirstHit / coldRelocatedHit / else「上穿被空窗吞掉」三个分支**不可达**
            //   （QL-20261210-012 审计：外层已 nearHit 门控），删除防误导。
            //   ★ 3.26.197：nearHit 加了第三条 firstHoldHit（首帧持续确认），viaText 补齐。
            val viaText = if (nearHitAbs) "平滑上穿 $enterThreshold"
                else if (relocClimbHit) "★3.26.151 归位后持续爬升（归位 ${(now - relocAt) / 1000}s 前，" +
                    "起点 $relocFixRssi → 本帧 $judged，$relocClimbN 帧平滑上行，" +
                    "净升 ${judged - relocFixRssi}dB / 要求 ${RELOC_CLIMB_DB}dB）"
                else "★3.26.197 首帧持续确认（恢复首帧 $holdFixRssi → 本帧 $judged，" +
                    "$holdN 帧持续 ${(now - holdFixAt) / 1000}s 压在 $enterThreshold 上方）"
            log(">>> 靠近（源=$srcTag 净化 $v1 → $judged $viaText，跨步=${dy}dB）→ " +
                (if (AUTO_UNLOCK_NEAR_ENABLED) "蓝牙解锁" else "走近解锁已停用，只更新状态") + " <<<")
            refreshNotification(force = true)
            pushState()
            /* ★ 3.24.70：竖线只在**真的发起**时才打（未执行 / 被闸挡下不画）。
               dispatched 已经是 autoAction 的真实结果，直接拿来用，不重复调用。 */
            /* ★ 3.24.39：见上方注释 —— 被闸挡下时不清证据，闸放开后同一条通路自动补判。 */
            val dispatched = if (AUTO_UNLOCK_NEAR_ENABLED) autoAction("unlock") else true
            if (dispatched && AUTO_UNLOCK_NEAR_ENABLED) scopeAddTriggerIfEnabled(now, "unlock")
            if (dispatched) {
                relocatedNearAt = 0L
                stateFixNearAt = 0L                // ★ 3.24.49：归位证据用过即弃，否则恢复直通会连续补发
                relocatedFromFar = false           // ★ 3.20.39：归位直通的证据用完即弃，不跨次复用
                relocatedFromSuddenGap = false      // ★ 3.22.22：同上，长空窗的"不算走近"只用一次
                relocatedColdStrong = false         // ★ 3.23.2：冷启动证据同样只用一次
                relocFixUsed = true                 // ★ 3.26.151：爬升补判只给一次，动作发出后作废
                relocFixAt = 0L
                holdFixAt = 0L; holdN = 0           // ★ 3.26.197：首帧确认窗一次性，发出即清
            } else {
                /* ★★★ 3.24.43（用户 2026-11-19 diag-20261119-173500）：
                   **被「媒体蓝牙刚断开」挡下 ≠ 被临时闸挡下。**
                   临时闸（服务重建静默期 / 等认证）挡下时证据要留着，闸一开立刻补判（3.24.39）；
                   但这道闸说的是「这次靠近根本不是靠近 —— 人正在熄火下车」，
                   留着证据只会在 10 秒后把同一次误解锁重放一遍（现场 17:32:26 被挡，
                   闸到 17:32:32 放开，冷启动补判窗口还有 50 秒 ⇒ 又解一次）。
                   ⇒ 这一种挡下，证据当场作废。 */
                if (lastSkipUnlocked) {
                    /* ★★★ 3.24.60（用户 diag-20261120-125226「解锁×115」）：
                       **车本来就是解锁的 ⇒ 这次「靠近」作废，不留证据。**

                       3.24.39 的「保留证据等闸放开」只对会自己消失的闸成立
                       （静默期 / 等认证 / 硬限流）。这道闸是状态性的：
                       人一直在车里、车本来就没锁 —— 等再久它也不会变成「该解锁」。
                       留着只会下一帧重新判一次：现场 12:51:27~12:52:26 攒了 115 条
                       「>>> 靠近」，全部被挡，示波器标成「解锁×115」（一次都没真发）。
                       ⇒ 同 3.24.43 对媒体闸的处理：证据当场作废，绝不复用。 */
                    relocatedNearAt = 0L
                    stateFixNearAt = 0L
                    relocatedFromFar = false
                    relocatedFromSuddenGap = false
                    relocatedColdStrong = false
                    relocFixUsed = true
                    relocFixAt = 0L
                    holdFixAt = 0L; holdN = 0        // ★ 3.26.197：车本就解锁 ⇒ 首帧窗一并作废
                    log("解锁证据作废：车本来就是解锁状态（不是走近，是多余动作）→ 不再补判")
                } else {
                    log("解锁已判定但动作链被闸挡下 → 归位证据保留（3.24.39），闸放开后自动再判")
                }
            }
            return
        }

        // ── 锁车：平滑进入远侧 + 持续确认（★ 3.15.108 车内误锁护栏保留；解冻轮不判锁）──
        //
        //   起点 = 平滑地处于远侧（[farEnter]，含「下穿那一刻」与「之后平稳停在远侧」）；
        //   起点后只要值仍在远侧就继续累计，累计够 [FAR_CONFIRM_MS] 才真锁。
        //   信号回上安全区 ⇒ 计时清零、下次重新攒。
        //   为什么保留「持续确认」：兜里遮挡造成的缓降（judged -62→-81）本身是**平滑**的，
        //   光靠曲率拦不住，必须靠「降下去又回来不算数」兜。⚠ 只加在锁车方向（解锁一字不拖）。
        //   ★★★ 3.16.43（用户 2026-10-18：「锁车曲率压根没生效」）：
        //     判「进入远侧」不再只看「值 ≤ 离开阈值」——那会**贴着线抖也算**。
        //     PLATE_0001 15:40:36 实测：净化 -81 vs 阈值 -80，只低 1dB、坡度≈0、弯折 -1dB ⇒ 锁了车。
        //     现在必须满足「曲线确实在往下走」：窗内回归斜率落在 [−lockSlopeHi, −lockSlopeLo]
        //     （**锁车专属区间**，太缓＝贴着线抖/站着漂移，太陡＝突变下坠/遮挡，两头都不算）。
        //   ★★★ 3.18.1（用户 2026-10-24「拆开 解锁和上锁的曲率分开 确定要用曲率判定」）：
        //     ① **曲率不再被「掉得够深」旁路**。旧版 `farCurvOk = farDeep || farSlopeOk`，
        //        farDeep（judged ≤ 阈值−6dB）单独就能放行 —— 而人走近时整段区间本来就在
        //        -75~-80，farDeep 恒真 ⇒ 曲率整条失效。diag-20261024-074003 铁证：
        //        07:37:42 锁车那一刻窗斜率是 **+0.30dB/s（正在上行）**，日志却照打
        //        「区间 -3.84~-0.96」照锁不误，10 秒后才靠趋势解锁救回来。
        //        现在 farCurvOk = farSlopeOk —— 一步一算，只认锁车侧斜率区间。
        //     ② 归位后的 [LOCK_AFTER_RELOCATE_MS] 免疫窗：归位本身就是「人在近侧」的证明，
        //        这一秒起不许建锁车窗（真走远 12 秒后照常建窗 + 5 秒确认，不误事）。
        val unlockSuppress = lockSuppressedAfterUnlock(now)
        /* ★★★ 3.24.97（用户 2026-11-22「取4秒的窗口 去掉两个最低值 其他的做居中」）：
           **锁车方向从这一行起换用 [lockJudged]，解锁/走近继续用 [judged]，两条彻底分开。**
           原因：EMA 的 judged 对「向上跳」跟得比「向下走」快 —— 人转身时 +20dB 一下就贴上去，
           再慢慢往下磨，锁车被拖十几秒；而 4 秒窗去 2 个最低正好把那一类瞬时低谷剔掉。
           样本不足（<3 个）时 [farRawWinTrimmed] 返回 null ⇒ 退回 judged，行为与旧版一致。 */
        val lockJudged: Int = farRawWinTrimmed(now) ?: judged
        val farZone = lockJudged <= exitThreshold
        /* ★ 3.24.28：见 [nearHitTrust] —— NEAR 状态下要用「真的跌破离开阈值」重新武装，
           才能再算一次走近。
           ★★★ 3.24.49（用户 2026-11-19「连续解锁 3 次」，现场 21:32:14/15/18 连解三次）：
           **进/离填同一个数时，原来的武装条件滞回宽度为 0。**
           21:32:14 解锁后 -90（跌破 -88 ⇒ 武装）→ -88（上穿 ⇒ 又解一次）
           → -89（又武装）→ -88（第三次）。3.24.28 已把时间冷却整个删掉，
           阈值相等时没有任何第二道网，所以一次走近解了三次锁。
           ⇒ 武装线在进入阈值下方强制留 [NEAR_REARM_GAP_DB] 的滞回，见该常量注释。
           只改武装；`farZone` 本身继续给锁车/失联判据用，一个字不动。 */
        val nearRearmLine = minOf(exitThreshold, enterThreshold - NEAR_REARM_GAP_DB)
        if (judged <= nearRearmLine) nearRearmed = true
        /* 仅用于日志/诊断：掉得够深**不再具备准入效力**（见上 ①）。 */
        val farDeep = judged <= exitThreshold - FAR_MARGIN_DB
        /* ★★★ 3.23.45：**锁车准入不再要求曲率**（`farCurvOk` / `farSlopeOk` 整条删除）。
           现场 diag-20261114-082739 铁证：08:26:42 净化 -84 → 08:27:21 -94，
           40 秒走远 10dB、人已到十米外，**一次远离确认窗都没建**，车没锁。
           原因就是这个准入：`farSlopeOk` 要求斜率 ≤ -0.72dB/s（lockNeedFall 3.6dB ÷ 5s），
           而正常步速走远的斜率只有 -0.2~-0.5dB/s ⇒ 永远不达标。
           更致命的是它必须和 `farZone` **同一秒**成立：斜率最大的那一刻还没到远侧
           （08:26:42 坡度 -1.04 但净化 -84 > 离阈值 -86），等跨到远侧斜率已经平了
           （08:26:48 净化 -85、坡度 0.00）—— 两条永远错开，只有恰好快走穿过阈值才锁得上。
           这与用户 2026-10-30 的定案「曲率可以不用设置了，只用判断正负 …
           曲率设置默认关」也直接冲突：`curvOn` 早已恒 false，只有这条没跟着关。
           ⇒ 建窗条件恢复成「在远侧 + 单步跳变不超标」；防误锁继续由后面
             5 秒持续确认（`prox.farConfirmMs`）+ 回升作废（`farRising`）负责。 */
        /* ★ 3.18.1：归位（原状态 FAR 被纠正回 NEAR）之后一段时间内不建锁车窗。 */
        val lockAfterRelocate =
            relocatedNearAt > 0L && now - relocatedNearAt < LOCK_AFTER_RELOCATE_MS
        /* ★ 3.18.1：本轮**自身**就要归位（连续两帧已回到近侧）⇒ 更不许建锁车窗。
           归位判定写在锁车分支之后（见下方「状态归位」），不在这里提前挡一下，
           就会出现现场那一幕：07:37:37 归位与「远离确认窗开始」落在同一秒。 */
        val willRelocate = !pocketGuard && currentState != State.NEAR && v1 != null &&
            v1 >= enterThreshold && judged != null && judged >= enterThreshold
        /* ★★★ 3.24.39（用户 2026-11-19「**没有超过锁车线的，一律不应该加入判断**」）：
           锁车方向的位置前提 —— 15 分钟内必须确认过「人在锁车线上方」（见 [nearLineAt]）。
           挡住的两类现场（都是把人**走近**误判成**走远**）：
             · PLATE_0001 07:21: 人从远处走来，净化 -90→-85 全程在锁车线 -80 下方 ⇒ 旧版在谷底锁车；
             · vivo 887 40:57: 3 小时零采样后第一帧 -91 ⇒ 旧版立刻建远离确认窗。
           真下车走远不受影响：人刚从车里出来，那一刻净化值远在线上方，证据是新鲜的。
           ★★★ 3.26.174（工单 QL-20261209-008「远离无法锁车」）：**前提可由恢复后的持续远侧证据重建。**
           现场（diag-20261209-184027）：Doze 冻结 22 分钟（18:05→18:27），走远过渡全程发生在冻结期，
           恢复后首帧 -87 已在线下、随后 -90/-95 持续渐弱 —— [nearLineAt] 停在冻结前，
           15 分钟窗口过期 ⇒ 3.24.39 三连拦 ⇒ 确认窗永远建不起来 ⇒ 自动锁车永不触发。
           重建判据 = [postGapFarStreak] ≥ [POST_GAP_FAR_STREAK_NEED]（连续两帧在锁车线下方），
           安全锚保留 [nearLineAt] > 0：本次会话从未确认过靠近的照样被挡（上面两类现场不变）。 */
        val nearPreOkFresh = nearLineAt > 0L && now - nearLineAt <= LOCK_NEAR_PREREQ_MS
        val nearPreOkRebuilt = nearLineAt > 0L && postGapFarStreak >= POST_GAP_FAR_STREAK_NEED
        val nearPrereqOk = nearPreOkFresh || nearPreOkRebuilt
        /* ★★★ 3.24.41（用户 2026-11-19「信号刚连上，为什么要锁车？」diag-1119-161529）：
           **链路刚建立的那几秒，连接读数不代表距离。**

           现场：16:14:37 直连刚 LIVE，第一帧 `源=连接 RSSI=-95dBm`（人还在车边），
           立刻被判「净化 ≤ -80」建了远离确认窗；3 秒后扫描断掉、7 秒后恢复首帧，
           旧逻辑拿墙钟时长判「已持续 7s」直接锁车。

           连接刚建立时 `readRemoteRssi` 给的往往是链路协商阶段的低值/滞后值，
           而常连模式下它又是**唯一**的采样源（广播被停扫），没有别的路能校正它。
           ⇒ 给连接读数一个 4 秒沉淀期：沉淀期内**不新建**远离确认窗。
           不影响的逻辑：
             · 已建好的窗照常累计/作废（只拦"新建"，不拦"延续"）；
             · 真走远还有「断联判锁」兜底（净化 ≤ -95 或彻底没帧 + 确认窗已建 ⇒ 1 秒锁定），
               以及 60 秒失联兜底 —— 4 秒沉淀不会让"人真走了"变成不锁。 */
        /* ★★★ 3.24.74（用户 2026-11-21）：**沉淀期改从「本连接第一条读数」起算。**
           原来从 `connConnectedAt`（= 连接建立）起算，可首帧经常晚 1~26 秒才到：
             · PLATE_0011 12:23:46 已连接/LIVE → **21 秒零读数** → 12:24:08 首帧 -95；
             · PLATE_0002 12:36:36 已连接 → 12:36:41 首帧 -94。
           等首帧到的时候 4 秒早过了 ⇒ 沉淀期形同虚设，首帧那些「链路协商低值/缓存值」
           直接建窗，一秒后就锁车。
           现在：拿到本连接的第一条读数后**再等 4 秒**，让控制器把协商阶段的低值吐干净。
           连接建立后一直没读数 ⇒ 一直沉淀（本来也没有判定样本可建窗）。 */
        /* ★★★ 3.24.77：沉淀期起点 = 本连接**第一条**读数（3.24.74 误用了 lastAliveAt，
           等于把"刚收到一条读数"当成"刚连上"，沉淀期永不结束 ⇒ 永不锁车）。 */
        if (connConnectedAt != settleConnAt) {
            settleConnAt = connConnectedAt
            settleFirstAt = 0L
        }
        val firstProbeAt = if (connConnectedAt > 0L && probeAliveAt > connConnectedAt) {
            if (settleFirstAt <= 0L) settleFirstAt = probeAliveAt
            settleFirstAt
        } else 0L
        val linkSettle = alwaysMode && connConnectedAt > 0L &&
            (firstProbeAt == 0L || now - firstProbeAt < LINK_SETTLE_MS)
        /* ★★★ 3.24.74（用户 2026-11-21）：**环绕保护窗整块撤除。**
           3.24.73 曾在这里加「最近 10 秒任一条腿在车边 ⇒ 不许建锁车窗」，
           用户当场否掉：「第 3 条 +10 秒的这个环绕不能做。」
           原因（他给的口径）：环绕不该靠"延长锁车时间"来保，
           那等于把所有用户的走远锁车都拖慢 10 秒，换来的是"绕车不一定锁"。
           现在走远照物理判据走：离开阈值 + 确认窗，一个字不加。 */
        /* ★★★ 3.24.74（用户 2026-11-21「靠近都会发一次上锁」）：**锁车建窗的方向闸。**

           两个包的现场（PLATE_0002 / PLATE_0011）读数全是**上升**的：
             12:36:41 -94 → 12:36:42 -91 → 12:36:45 -88 → 12:37:19 -81（上穿解锁）
             12:24:08 -95 → 12:24:11 -92 → 12:24:49 -78（上穿解锁）
           也就是说：**人正在走近，而 App 把"在离开线下方"当成了"在走远"，锁了一脚。**
           旧建窗条件只有 `farZone && smoothFar` —— 只看"此刻在不在线下"，不问"往哪个方向去"。

           ⇒ 建窗必须同时满足两条：
             ① `v1 != null`：本连接至少已经有过**两个**读数（首帧没有可比对象，不算；
                两个包里首帧 -94/-95 正是"链路刚建立"的协商值，不能直接建窗）；
             ② `dy <= 0`：这一帧不比上一帧强。上升（dy > 0）＝ 人在靠近，绝不建窗。
           这条和"三帧"解决的是同一个病，但更直接：帧数拦不住 `-95 × 4`
           （四帧一模一样照样数得过），方向能拦住 —— 因为它问的是"人在往哪走"。
           真走远时读数必是下降的（-80 → -85 → -90），`dy < 0` 照常建窗，不受影响。 */
        val farDirOk = v1 != null && dy <= 0
        val farEnter = farZone && smoothFar && farDirOk && !unlockSuppress &&
            !lockAfterRelocate && !willRelocate && nearPrereqOk && !linkSettle
        /* 被位置前提挡下时要留痕（限频 30s）—— 否则"人在车边却不锁车"永远查不出原因。 */
        if (farZone && smoothFar && linkSettle && nearPrereqOk && !unlockSuppress &&
            !lockAfterRelocate && !willRelocate && now - linkSettleLogAt >= 30_000L
        ) {
            linkSettleLogAt = now
            /* ★ 3.24.75：沉淀期 3.24.74 起是「从本连接第一条读数」算的，
               所以这里不能再打 `now - connConnectedAt` —— 会打出「刚建立 79s (< 4s)」这种自相矛盾的日志。
               有首帧就打首帧之后的时长，没有就打「还没拿到首帧」。 */
            val settleTxt = if (firstProbeAt > 0L) "${(now - firstProbeAt) / 1000}s" else "还没拿到首帧"
            log("锁车被拦：蓝牙链路沉淀中 $settleTxt " +
                "(< ${LINK_SETTLE_MS / 1000}s)，连接读数还没沉淀（刚连上常报极低值）→ 暂不建远离确认窗（3.24.41）")
        }
        if (farZone && smoothFar && !nearPrereqOk && !unlockSuppress &&
            !lockAfterRelocate && !willRelocate && now - nearPrereqLogAt >= 30_000L
        ) {
            nearPrereqLogAt = now
            log("锁车被拦：净化 $judged ≤ 离开阈值 $exitThreshold，但 " +
                (if (nearLineAt <= 0L) "本次会话从未确认过在锁车线上方"
                 else "${(now - nearLineAt) / 1000}s 前才有" +
                     "（> ${LOCK_NEAR_PREREQ_MS / 60_000} 分钟）") +
                "（恢复后远侧连续 ${postGapFarStreak} 帧 < ${POST_GAP_FAR_STREAK_NEED}）" +
                " → 视为「人在远处/刚出现」，不建远离确认窗（3.24.39）")
        }
        /* ★★★ 3.18.1：确认期内「人掉头往回走」的两条作废判据（都换成**锁车侧**的量）：
             ① 窗斜率 ≥ +lockSlopeLo —— 明显上行（等效窗内净涨够 lockNeedFall）；
             ② 相对**建窗那一刻**的净化值回升 ≥ [LOCK_ABORT_RISE_DB] —— 慢速掉头也兜得住。
           旧版 ① 借的是解锁侧 slopeLo（+0.96dB/s），实测 +0.30 的上行永远够不着 ⇒
           确认期一秒不停地累计到 5s，一路锁过去（这正是本次误锁的直接成因）。
           ② 只用于**作废已建好的窗**、不参与准入，所以不会像「净涨否决准入」那样把真走远卡死。 */
        /* ★★★ 3.24.16：口袋静默结算 —— 静默结束那一刻把冻结时长记进 [pocketPausedMs]，
           之后 [heldMs] 一律扣掉它。这样「塞兜 3 秒」只耽误 3 秒，不会把已攒的进度清零。 */
        if (pocketPauseStartAt > 0L && !pocketGuard) {
            pocketPausedMs += (now - pocketPauseStartAt).coerceAtLeast(0L)
            pocketPauseStartAt = 0L
            if (farSinceAt > 0L) {
                log("口袋静默结束 → 锁车确认窗继续累计（已冻结 ${pocketPausedMs / 1000}s，不作废）")
            }
        }
        val pocketPausedNow = pocketPausedMs +
            (if (pocketPauseStartAt > 0L) (now - pocketPauseStartAt).coerceAtLeast(0L) else 0L)
        val farBase = farBaseJudged
        val farNetRise = if (farBase != null) lockJudged - farBase else 0
        val farRising = (bend != null && bend.slope >= lockSlopeLo) ||
            (farBase != null && farNetRise >= LOCK_ABORT_RISE_DB)
        /* ★ 3.24.16：入口条件改了 —— 原来 `!pocketGuard` 是**整条**否决（静默期连已建好的窗
           都不许延续），现在拆成两半：
             · 静默期**不许新建窗**（`!pocketGuard && farEnter`）—— 塞兜那一下掉 10~15dB
               绝不能被当成"走远的起点"，这条护栏原样保留；
             · 静默期**允许延续已有窗** —— 窗外的人已经真走了几秒，不能因为手机进兜就白攒。 */
        if (!thawed && currentState != State.FAR && !unlockSuppress && !lockAfterRelocate &&
            !willRelocate &&
            ((!pocketGuard && farEnter) || (farSinceAt > 0L && farZone && !farRising))) {
            if (farSinceAt <= 0L) {
                farSinceAt = now
                farWarmCount = 0
                pocketPausedMs = 0L   // ★ 3.24.16：新窗从零开始，不带上一轮冻结残留
                // ★ 3.18.1：记下建窗时的净化值，供「回升作废」判据比对。
                farBaseJudged = lockJudged
                // ★★★ 3.16.89（用户 2026-10-23「Ac」· C 项）：**把远离确认窗用来预热蓝牙链路**。
                //
                //   为什么必须提前（diag-20261023-082953 铁证）：锁车触发那一刻直连是
                //   WAIT_RETRY，锁车步只能「新建连接 + 老钥匙认证」，实测 3.4~6.5s，
                //   而 `BleLinkage` 给锁车步的预算是 3000ms ⇒ 4 次自动锁车 4 次全灭。
                //   顺序怎么排都救不了 —— 能救的只有「让触发时链路已经 LIVE」。
                //
                //   确认窗（`prox.farConfirmMs`，默认 5000ms）本来就是干等 5 秒，
                //   现在拿它跑两轮「掐掉退避 → 立即重连」。锁上时走复写帧（0.3s），
                //   就不用再赌那 3 秒能不能建连认证。
                //
                //   ⚠ 只在没有动作占用时催（actionBusy 中催 = 自己踢自己的连接）。
                if (!actionBusy &&
                    com.qinl.car.pub.bluetooth.BleDirectSession.warmUpForLockChain()
                ) {
                    farWarmCount++
                    log("远离确认窗开始：已开始预热蓝牙链路（把 5 秒确认窗用来重连，希望锁车触发时已 LIVE）")
                }
            }
            val heldMs = (now - farSinceAt - pocketPausedNow).coerceAtLeast(0L)
            /* ★★★ 3.21.59：这里原有的「确认期内净化 ≤ LOCK_INTERRUPT_RSSI 立即打断确认」
               分支已删除 —— 它要求 `judged != null`，而真断联时 judged 恒 null，
               现场根本走不到（这正是「差几秒没满 5s 就断联 → 不锁车」的根因）。
               现在统一由本函数前段的「断联判锁」块处理：
               净化 ≤ 断联线(-95) 或彻底没帧 + 确认窗已建 ⇒ 持续 1 秒直接锁。 */
            // 确认窗内第二次预热（第一次在建窗那一刻；间隔由 WARM_GAP_MS 再兜一层）
            if (heldMs >= 2_400L && farWarmCount == 1 && !actionBusy &&
                com.qinl.car.pub.bluetooth.BleDirectSession.warmUpForLockChain()
            ) {
                farWarmCount++
                log("远离确认中（${heldMs / 1000}s）：第二次预热蓝牙链路")
            }
            /* ★★★ 3.24.74（用户 2026-11-21）：**确认窗硬下限 1.5 秒。**
               用户把 `prox.farConfirmMs` 设成 0 / 1000ms 时，一帧就能锁
               （PLATE_0002 12:36:41 首帧 -94 当帧锁、PLATE_0011 首帧 -95 一秒后锁）。
               这个参数的本意是「让用户选多稳」，不是「关掉安全网」 ——
               0 应该解释成「用最短的合理窗口」，不是「不需要确认」。
               1.5 秒 ≈ 连接态 1~2 个读数，足够让"方向闸"看到第二个点；广播态远小于帧间隔，不增加延迟。 */
            val farNeedMs = maxOf(FAR_CONFIRM_MS, FAR_CONFIRM_FLOOR_MS)
            if (heldMs >= farNeedMs && now >= lockRetryAt) {
                if (holdForEngineGuard(now, "远离确认仍未锁")) return
                /* ★★★ 3.26.97（QL-20261127-011）：**先发动作，真发起了才消费这次「远离」**。
                   原来先置 FAR、清确认窗，再调 autoAction —— 被「车辆启动状态拦截」挡下
                   （11-27 14:23:38 现场：0x23=3 + 0x36=3 + 0x32=3，车未熄火）时，
                   这次远离已经被吃掉：之后熄火（14:26:26 云端已确认）也再没有任何路径能补锁。
                   现在只有「熄火闸」这一种挡下会保留证据并 10 秒后重判；
                   其它闸（限流 / 跳变冷却 / 车况门控…）维持旧行为，避免语义变化。 */
                val dispatched = autoAction("lock")
                if (!dispatched && lockBlockedByEngine) {
                    lockRetryAt = now + LOCK_ENGINE_RETRY_MS
                    log("远离已确认（净化 $judged ≤ $exitThreshold 已持续 ${heldMs / 1000}s），" +
                        "但车未熄火 → 本次不锁；**保留确认窗**，" +
                        "${LOCK_ENGINE_RETRY_MS / 1000}s 后重判（熄火即补锁）")
                    return
                }
                currentState = State.FAR
                proximityState = "远离"
                log(">>> 远离（源=$srcTag 平滑进入远侧 $exitThreshold → 净化 $judged" +
                    "，已持续 ${heldMs / 1000}s，跨步=${dy}dB" +
                    "，锁车曲率 基准=${lockCurvBase.toInt()}dB 净跌下限=${"%.1f".format(lockNeedFall)}dB（3.23.45 起仅作参考，不参与准入）" +
                    " 坡度=${bend?.let { "%.2f".format(it.slope) } ?: "—"}dB/s" +
                    (if (farDeep) "，已低于阈值 ${FAR_MARGIN_DB}dB" else "") + "）→ 蓝牙锁车 <<<")
                // ★ 3.18.1：窗用完即清基准值。
                farBaseJudged = null
                pocketPausedMs = 0L          // ★ 3.24.16：窗已兑现，冻结账单清零
                pocketPauseStartAt = 0L
                refreshNotification(force = true)
                pushState()
                // ★ 3.24.70：真的发起了才打标（未执行不画）
                if (dispatched) scopeAddTriggerIfEnabled(now, "lock")
                return
            } else if (heldMs >= farNeedMs) {
                /* 3.26.97：被熄火闸挡下后的等待期 —— 不重复打「确认中」，也不重复调动作。 */
            } else if (now - farConfirmLogAt >= 2000L) {
                farConfirmLogAt = now
                log("远离确认中：净化=$judged ≤ $exitThreshold 已持续 ${heldMs / 1000}s" +
                    "｜锁车曲率 坡度=${bend?.let { "%.2f".format(it.slope) } ?: "—"}dB/s" +
                    "（参考区间 ${"%.2f".format(-lockSlopeHi)}~${"%.2f".format(-lockSlopeLo)}，3.23.45 起不参与准入）" +
                    " 相对建窗净涨=${farNetRise}dB（≥$LOCK_ABORT_RISE_DB 即作废）" +
                    "（需 ${farNeedMs / 1000}s 才锁车；信号回上则重新计时）")
            }
        } else if (pocketGuard && farSinceAt > 0L) {
            /* ★★★ 3.24.16：口袋静默期内，已建好的确认窗**原样保留**（既不累计也不作废）。
               原来这里会走到下面的 `farSinceAt = 0L`，把人在塞兜前已经走的那几秒全抹掉 ——
               这正是「开了口袋，自动锁车必失败」的完整链条。 */
        } else {
            // 信号回上阈值 / 不平滑被拦 / 已置 FAR / **解锁后 8s 抑制窗** ⇒ 持续确认作废，下次重新攒
            if (unlockSuppress && farSinceAt > 0L) {
                log("解锁后 ${UNLOCK_LOCK_SUPPRESS_MS / 1000}s 抑制窗内，锁车计时清零（防「解了又锁」）")
            }
            // ★ 3.18.1：归位免疫窗内建过窗 ⇒ 立刻作废（归位＝「人已经到近侧」的证明刚发生）
            if (lockAfterRelocate && farSinceAt > 0L) {
                log("锁车计时清零：${(now - relocatedNearAt) / 1000}s 前刚归位为「靠近」，" +
                    "${LOCK_AFTER_RELOCATE_MS / 1000}s 内不判锁车（3.18.1 防「走近先上锁」）")
            }
            // ★ 3.18.1：确认期内信号回升 = 人掉头往回走，锁车计时清零（锁车侧曲率方向门控）
            if (farRising && farSinceAt > 0L) {
                log("锁车确认作废：确认期内信号回升（坡度 " +
                    "%.2f".format(bend?.slope ?: 0.0) + "dB/s，阈值 +" + "%.2f".format(lockSlopeLo) +
                    "dB/s；相对建窗值净涨 " + farNetRise + "dB，阈值 " + LOCK_ABORT_RISE_DB +
                    "dB）＝ 正在走近/掉头，不锁车（3.18.1 锁车曲率方向门控）")
            }
            farSinceAt = 0L
            farBaseJudged = null   // ★ 3.18.1：窗作废，建窗基准值同步清空
            farWarmCount = 0   // ★ 3.16.89 C 项：确认窗作废，预热次数跟着归零
            pocketPausedMs = 0L       // ★ 3.24.16：窗作废，冻结账单一起清
            pocketPauseStartAt = 0L
        }

        // ── 状态归位（**只改状态/显示，不发任何控车命令**）──────────────────────────
        //   ★★★ 3.16.x（实锤修，2026-10-16）：原来只对 UNKNOWN 归位 ⇒ **状态一旦是 FAR 就永远卡死**。
        //     现场（PLATE_0001 / 20261016.log 00:44~01:04）：442 条诊断状态恒为 FAR，而
        //     01:02~01:04 人已在车内（净化 -50~-65、帧率 4.4Hz）⇒ 界面显示「远离」。
        //     机制：解锁只认「上穿事件」（v1 < 进入阈值 && judged ≥ 进入阈值），而人在车里时
        //     v1 本来就在阈值之上 ⇒ crossedNear 永远 false ⇒ 永远不置 NEAR；
        //     叠加服务重建时 restoreProximityState() 读回上次下车留下的 FAR ⇒ 卡死。
        //     危害不止显示：状态恒 FAR 时锁车判据 `currentState != State.FAR` 恒 false
        //     ⇒ **下车也不会锁车**（功能失效，不只是显示错）。
        //   归位判据与 UNKNOWN 同款（连续两帧稳定在近侧），保险起见仍**不发动作** ——
        //   解锁必须「从安全区平滑上穿」这条用户定案一字不改。
        if (currentState != State.NEAR && v1 != null &&
            v1 >= enterThreshold && judged >= enterThreshold) {
            val was = currentState
            currentState = State.NEAR
            proximityState = "靠近"
            // ★ 3.16.55：记录归位时刻 —— 归位 = 「上穿事件已被这次到达提前完成」，
            //   归位后 10s / 3~60s 两档补判窗口都靠它（见 absRelocatedHit / coldRelocatedHit）。
            //   ★ 3.20.39：同时记下"原状态是不是 FAR"（归位直通的护栏，见 relocatedFromFar 注释）。
            relocatedNearAt = System.currentTimeMillis()
            stateFixNearAt = relocatedNearAt      // ★ 3.24.49：只给「恢复直通」放宽用，见 [stateFixNearAt]
            /* ★ 3.24.39：归位 = 「连续两帧在进入阈值上方」⇒ 也是「人在近侧」的硬证据。 */
            nearLineAt = relocatedNearAt
            relocatedFromFar = (was == State.FAR)
            /* ★★★ 3.22.22：这次归位若正踩在**非计划长空窗**头上（5 分钟无帧后首个点就在线上），
               它不构成"走近"的证据 ⇒ 后面所有归位直通/补判通路一并对它关门。
               窗口取 GAP_RECOVER_MS×2：空窗恢复首帧不会判穿越，归位就发生在它前后几秒内。 */
            relocatedFromSuddenGap = suddenGapAt > 0L && now - suddenGapAt <= GAP_RECOVER_MS * 2
            /* ★★★ 3.26.151：记下这次归位的「起点」，供「归位后持续爬升」补判使用。
               N 从 0 起算 —— 归位帧本身不算爬升过程，后续新帧才计数。 */
            relocFixAt = relocatedNearAt
            relocFixRssi = judged
            relocClimbN = 0
            relocClimbLow = judged
            relocFixUsed = false
            /* ★★★ 3.23.2：冷启动归位 —— 原状态 UNKNOWN + 长期失联后的第一眼 + 远高于阈值。
               这不是"人走过来"的过程证据，而是"人在车边、刚恢复链路"的位置证据；
               补判另有 3 秒持续门，见 [relocatedColdStrong]。
               ⚠ 长期失联有两种形态，必须都认：
                 · 服务被杀重启 → `advFrameCount` 从 0 起算（帧间隔算不出来）；
                 · 服务没死但整夜无帧 → 失联兜底（本函数 5428 行）把状态清成 UNKNOWN，
                   `advFrameCount` 已经是几百 ⇒ 只能靠 `frameGapMs` 认。 */
            val longLostBefore = advFrameCount <= COLD_RELOCATE_FIRST_FRAMES ||
                frameGapMs >= COLD_RELOCATE_GAP_MS
            /* ★★★ 3.24.66（用户 2026-11-20 diag-20261120-191237「车内解锁了」）：
               19:10:52 拔掉手机充电线 → 充电停采恢复 → 19:10:54 归位（原状态 UNKNOWN，-48）；
               归位那一刻人**就在车里**，车还锁着四门、READY 通电。旧代码只把「补判命中那一刻」
               挡在充电恢复 60 秒内（chargeResumeGuard），而冷启动补判窗口本身就是 60 秒：
               19:11:52（归位后 58 秒）闸刚好过期，同一份「拔插头」证据照样把门开了。
               ⇒ 证据本身就不成立：归位若踩在充电恢复窗口里，直接不置冷启动标记。
               ⚠ 只掐这一条（位置证据）；真上穿（crossedNear）与「跌到离阈值以下再上穿」不受影响。 */
            val chargeJustResumed = chargeResumeAt > 0L && now - chargeResumeAt <= RESUMED_TRUST_MS
            relocatedColdStrong = was == State.UNKNOWN && longLostBefore && !chargeJustResumed &&
                v1 >= enterThreshold + COLD_RELOCATE_STRONG_DB &&
                judged >= enterThreshold + COLD_RELOCATE_STRONG_DB
            if (!relocatedColdStrong && chargeJustResumed && was == State.UNKNOWN && longLostBefore) {
                log("归位踩在充电停采恢复窗口内 → 不置冷启动补判（拔插头 ≠ 走近，3.24.66）")
            }
            if (relocatedColdStrong) {
                log("归位疑似「失联后首帧即强」（第 ${advFrameCount} 帧，帧间隔 ${frameGapMs / 1000}s，" +
                    "$judged ≥ ${enterThreshold + COLD_RELOCATE_STRONG_DB}）→ 3 秒持续后补判解锁")
            }
            log("状态归位：连续两帧 ≥ $enterThreshold（$v1/$judged）但原状态=$was，仅归位、不动作" +
                "（解锁只认平滑上穿 / 归位后持续爬升补判；★3.24.99 起无归位直通）")
        } else if (currentState == State.UNKNOWN && v1 != null &&
            v1 <= exitThreshold && judged <= exitThreshold && farSinceAt <= 0L) {
            /* ★★★ 3.26.60（工单 QL-20261125-001）：**远离确认窗正在建的时候，别把状态抢跑成 FAR。**
               这条同步本来是「值已经在远侧、但状态还是未知」时只改显示。可它会把
               `currentState` 从 UNKNOWN 改成 FAR，而**建窗与延续窗的外层条件都要求
               `currentState != State.FAR`** ⇒ 同一秒内先建窗、再被这条抢跑 ⇒ 窗立刻冻死，
               3 秒确认永远走不完 ⇒ 不锁车。
               现场（QL-20261125-001）：16:49:06 建窗被位置前提拦下，16:49:07 就命中这条同步
               把状态写成 FAR，之后即使前提成立也不会再建窗 —— 属于同一个 bug 的第二道锁。
               `farSinceAt > 0` 说明窗已经在跑，真正的「远离」会由窗兑现时统一置 FAR 并锁车；
               这里让一步，只影响这 1~3 秒的显示。 */
            currentState = State.FAR
            proximityState = "远离"
            log("远离状态同步：连续两帧 ≤ $exitThreshold（$v1/$judged），仅归位、不动作")
        }
    }

    // ═══════════ ★★★ 3.14.193 建 / 3.14.196 升级：运动门控（扫描直接跟随运动）═══════════
    //
    /**
     * ★★★ 3.15.9x（用户）：示波器「息屏取样本」—— 开启/关闭诊断模式。
     *   只采样本、不发任何控制指令；开启后持 WakeLock + 恒扫，息屏也持续采样推送。
     */
    private fun applyDiagMode(on: Boolean) {
        // ★★★ 3.15.9x：持久化 —— 划掉后台杀进程后，服务重建时据此恢复，而不是丢开关。
        try { CredentialManager.put(DIAG_MODE_KEY, if (on) "1" else "0") } catch (swE: Throwable) { AppLog.swallow("ble.scan:8430", swE) }
        if (on) {
            try {
                diagWakeLock?.release()
                diagWakeLock = (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qinl:diagScope")
                    ?.apply { setReferenceCounted(false); acquire(WAKELOCK_LEASE_MS) }
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:8437", swE) }
            // ★ 3.15.93：不再 restartScanning —— 持续扫描本来就不断，重启只是白烧一次
            //   startScan 配额（服务重建恢复 diagMode 时正是配额风暴的一环）。
            // ★ 3.15.97：过滤器换成可 offload 的 UUID 组 ⇒ bump 纪元让主循环重挂（不重启扫描）。
            bumpScanFilterEpoch()
            log("诊断模式 ▶ 息屏取样本：持 WakeLock + 恒扫 + UUID 过滤（息屏可存活，已持久化）")
        } else {
            try { diagWakeLock?.release() } catch (swE: Throwable) { AppLog.swallow("ble.scan:8444", swE) }
            diagWakeLock = null
            bumpScanFilterEpoch()   // ★ 3.15.97：切回真身/MAC 过滤
            log("诊断模式 ■ 已关闭：恢复恒扫（已持久化）")
        }
    }

    /**
     * ★★★ 3.26.89：学一帧的间隔，更新空窗门限（[gapLimitMs]）。
     *
     *   与判定**解耦**：每一帧都学，不再看本帧是否被判成空窗 —— 这正是旧实现的死锁点。
     *   但学习本身有两条护栏，防止把"真断链"当成"新周期"：
     *     ① 超过 [GAP_LEARN_MAX_MS] 的间隔不进周期史；
     *     ② 连续的超限间隔要"同量级"（相差 ≤20%）累计 3 次才采纳，
     *        覆盖真有大周期的车（否则它会被永久判空窗，症状与本次修的问题一模一样）。
     *
     *   只由 [carNewFrame] 调用 —— 信标帧间隔不参与（3.24.63 分账）。
     */
    private fun learnFrameGap(g: Long) {
        if (g <= 0L) return
        if (g > GAP_LEARN_MAX_MS) {
            val d = if (g > gapSlowVal) g - gapSlowVal else gapSlowVal - g
            gapSlowStreak = if (gapSlowVal > 0L && d * 5 <= gapSlowVal) gapSlowStreak + 1 else 1
            gapSlowVal = g
            if (gapSlowStreak < 3) return      // 先当断链，不污染周期史
        }
        gapSlowVal = 0L
        gapSlowStreak = 0
        gapHist[gapHistIdx] = g
        gapHistIdx = (gapHistIdx + 1) % gapHist.size
        if (gapHistN < gapHist.size) gapHistN++
        val a = gapHist.copyOf(gapHistN)
        a.sort()
        val med = a[gapHistN / 2]              // 偶数取偏大那个：宁宽勿严，不误伤慢速车
        val lim = maxOf(FRAME_GAP_MAX_MS,
            med * GAP_LIMIT_FACTOR_NUM / GAP_LIMIT_FACTOR_DEN)
        if (lim != gapLimitMs) {
            gapLimitMs = lim
            if (!gapLimitLogged) {
                gapLimitLogged = true
                log("⏱ 帧周期基线：中位数 ${med}ms × ${GAP_LIMIT_FACTOR_NUM / GAP_LIMIT_FACTOR_DEN}" +
                    " → 空窗门限 ${lim}ms（本帧起生效，只影响断档判定）")
            }
        }
    }

    /** ★ 3.14.143（3.15.9x 改次方平滑）：把连接态样本喂进窗口，返回**功率域平均**。
     *  RSSI 是 dBm（对数刻度），直接算术平均（中位数/去极值平均都算）会被对数刻度扭曲、
     *  中位数还会"样本一换台阶跳"（曲线锯齿）。正确做法是**次方函数**：先 10^(dBm/10)
     *  转回线性功率，在功率域求平均，再 10·log10 转回 dBm —— 连续、平滑、且天然抗野值
     *  （野值在功率域占比极小，不像 dB 域那样直接左右中位）。 */
    private fun pushConnSample(v: Int): Int {
        connWindow.addLast(v)
        while (connWindow.size > CONN_WINDOW) connWindow.removeFirst()
        var sum = 0.0
        for (r in connWindow) {
            sum += Math.pow(10.0, r / 10.0)
        }
        val avgP = sum / connWindow.size
        return Math.round(10.0 * Math.log10(avgP)).toInt()
    }

    // ═══════════ ★★★ 3.16.14：被挡的自动控车也要留痕 ═══════════
    //
    //   用户 2026-10-16 质疑：「如果被挡了，为什么被挡的 **控车日志里面应该有显示**才对吧？」
    //
    //   背景（真因）：波形上的「锁车/解锁」竖线是 `scopeAddTrigger()` 打的标注，
    //     3.16.14 时它与是否真发起控车**完全解耦**（判定达成就打）；而 [autoAction] 里任何
    //     一道门槛过去都是 `return` 了事、一行都不落 ⇒ 用户看到「波形上有条线、控制日志里
    //     一条都没有」，直接判定 App 坏了。
    //
    //   ★★★ 3.24.70（用户 2026-11-21）推翻了这个口径：
    //     「**未执行的不再显示到示波器和控制日志中，只保留在诊断日志中**」
    //     ⇒ 竖线改成「真的发起才打」（见 4 处 `if (autoAction(...)) scopeAddTrigger(...)`）；
    //     ⇒ 「未执行」不再进 [CmdLogStore]（不落台账、历史也过滤），只写下面这一行诊断日志。

    /** ★ 3.16.14：上一次「未执行」台账记录（原因 key + 时刻），用于同因去重。 */
    @Volatile private var skipLogKey = ""
    @Volatile private var skipLogAt = 0L

    /** ★ 3.16.14：同一原因写台账的最小间隔（ms）—— 判定循环 200ms 一轮，不去重会刷屏。 */
    private val SKIP_LOG_DEDUP_MS = 60_000L

    /**
     * ★★★ 3.16.14（用户 2026-10-16）：「被挡」这件事**必须落控车台账**。
     *
     * 语义：`skipped=true` = 本该动作、但被门槛挡下 —— **既非成功、也非失败**（界面显示灰色「未执行」）。
     *
     * 去重：同一 `key`（原因类别，含方向）在 [SKIP_LOG_DEDUP_MS] 内**只记一条**；
     *   不同原因（如先"静默期"后"车况门控"）各记各的，便于用户顺着时间线还原现场。
     */
    /**
     * ★★★ 3.26.132（用户 2026-12-06「云端全部走账户登录」）：下面 3.16.32 那条
     *   「只走扫码线」的产品前提**已作废**。现在本函数统一走 [CloudRoute]（账户优先），
     *   扫码仅作为没有账户凭据时的兜底。账户用户若仍只认扫码会话，这里恒 null ⇒
     *   临时下车不豁免、锁车复核无云端 —— 正是 3.26.131 之后的主要投诉面。
     *
     * ★★★ 3.16.32（用户 2026-10-17 21:25「我要的是纯扫码功能的。我这个 APP 就是为了去除账户登录的」）：
     *   **「临时下车」判熄火只走扫码线 —— 账户线彻底不参与，不再"账户优先 + 扫码兜底"。**
     *
     *   实证（PLATE_0003 · 02:00:00:00:00:03）当初失败的原因：
     *     `…拉车况异常：还没填比亚迪账号 / 密码` → `无车况不豁免，照常自动锁车`
     *   本 App 的产品前提就是**不要 BYD 账号密码**、只有扫码会话
     *   （signToken/encryToken）。留一条账户线 = 给一条永远走不通的路留入口，
     *   日志里还会冒「还没填比亚迪账号/密码」这种与产品定位相反的噪音。
     *
     *   唯一通道：`WatchCloud.brief()` —— watch 域，只要扫码会话，
     *   产出与账户线 `BydLocal.toAppBrief` **完全同构**（含 engine_on），判定零改动。
     *
     *   拿不到（没扫码会话 / 无网 / 超时）⇒ 返回 null ⇒ 无车况不豁免、照常锁车，
     *   与 3.16.29「必须真实获取到车况才豁免」的口径一致。
     *   取到的真车况顺手写进 [CarStateGate] 缓存 —— 下次 20 秒内直接命中，零网络。
     */
    /**
     * 拉一份云端车况（扫码线）。
     *
     * ★★★ 3.20.45（用户 2026-10-28「不要和上次一样，云端重复拉取，读取的是第一次的缓存。
     *   每次都拉新的」）：新增 [minTimeMs] / [pollMax] 两个参数，透传给 [WatchCloud.brief]。
     *   · [minTimeMs] > 0 ⇒ 早于该时刻的快照一律丢弃并换新串号重触发（锁车复核用）；
     *   · [pollMax]   ⇒ 本次最多查几轮（锁车复核一轮只给 2 轮，保证 2 秒节奏）。
     *   默认值 = 老行为，其它调用方不受影响。
     */
    /* ★★★ 3.25.10（用户 2026-11-22「为什么会出现这种情况」）：
       下面这个函数的失败原因**原来全被吞掉了** —— 内部 catch 后 `return null`，
       外层 `catch (t: Throwable) { lastErr = ... }` 因此永远不触发，`lastErr` 恒为空。
       结果 5 种完全不同的故障（手机没网 / 云端拒绝 / 车机没推新数据 / 车机彻底不在线 /
       没有扫码授权）在台账里被压成同一句「云端联网失败」，用户和售后都无法自查。
       现在每次失败都把原因写进来，复核文案直接带出去。 */
    @Volatile private var lastBriefErr: String = ""

    private suspend fun fetchBriefAnyRoute(
        minTimeMs: Long = 0L,
        pollMax: Int = 6,
    ): Map<String, Any?>? {
        lastBriefErr = ""
        // ★★★ 3.26.132：**通道由 CloudRoute 决定（账户优先）**。
        //   3.16.32 那句「本 App 不走账户登录」的产品前提已经翻过来了（3.26.131 起账户是主线），
        //   继续只认扫码会话的直接后果：账户用户在这里恒 null ⇒ 临时下车不豁免、锁车复核无云端。
        val route = try { com.qinl.car.pub.cloud.CloudRoute.label() } catch (_: Throwable) { "none" }
        if (route == "none") {
            lastBriefErr = "本机既没登录账户，也没有扫码授权"
            log("…没有云端凭据（账户 / 扫码都没有）→ 取不到车况")
            return null
        }
        return try {
            val b = withContext(Dispatchers.IO) {
                // 账户线不需要 WatchCloud 上下文；扫码线需要 —— attach 是幂等赋值，两条都能安全调。
                com.qinl.car.pub.cloud.WatchCloud.attach(this@BleScanService)
                // 复核/临时下车要的是「这一刻的真值」→ 显式 force（账号线跳过 8 秒地板）。
                com.qinl.car.pub.cloud.CloudRoute.brief(
                    force = true, minTimeMs = minTimeMs, pollMax = pollMax)
            }
            if (b.isEmpty()) {
                lastBriefErr = "云端返回空车况"
                log("…$route 线返回空车况")
                null
            } else {
                log("…$route 线取到车况（${b.size} 字段）")
                rememberTempParkBrief(b)
            }
        } catch (t: Throwable) {
            val why = t.message ?: t.javaClass.simpleName
            lastBriefErr = why
            log("…$route 线取车况失败（$why）")
            null
        }
    }

    /** 把 [lastBriefErr] 抬成人话（台账 detail 用）。空 = 一次都没取到过（连错都没记）。 */
    private fun briefErrHuman(): String {
        val e = lastBriefErr.trim()
        return when {
            e.isEmpty() -> "云端没取到车况"
            e.contains("陈旧快照") -> "车况还是锁车前的旧快照，车机还没把新状态推上云"
            e.contains("轮询超时") -> "车机没向云端上报（车机可能刚关机 / 没联网）"
            e.contains("requestSerial") -> "云端没受理车况请求（云端繁忙或车机不在线）"
            e.contains("没有扫码授权") -> "本机没有扫码授权记录"
            e.contains("Timeout") || e.contains("timeout") || e.contains("timed out") ->
                "手机请求云端超时（手机网络不稳）"
            e.contains("Unable to resolve host") || e.contains("UnknownHost") ->
                "手机解析不了云端域名（手机没网）"
            e.contains("Connection reset") || e.contains("Connection refused") ||
                e.contains("SocketException") -> "手机到云端的连接被断开（手机网络不稳）"
            else -> e
        }
    }

    /** 把车况写进 [CarStateGate]（空壳不写）—— 下次判定直接吃 20s 新鲜缓存，不再拉云端。 */
    private fun rememberTempParkBrief(b: Map<String, Any?>): Map<String, Any?> {
        try {
            if (b["stale"] != true) {
                // ★ 3.24.64：必须走 mapToJson —— 裸 put 不会把 List 转 JSONArray，
                //   tires / tire_temp / doors / windows 会被 toString 成 "[240, 237, …]" 字符串，
                //   卡片 optJSONArray 读不到 ⇒ 胎压恒 "--"。
                val j = com.qinl.car.pub.BleBriefSink.mapToJson(b)
                CarStateGate.record(j.toString(), System.currentTimeMillis())
                // ★★★ 3.20.73（用户「不论如何…把桌面小卡片同步更新一下」）：
                //   后台扫码线取到的真车况，也写进 qinl_runtime/last_brief（与 App 主刷新同源），
                //   桌面卡片才能跟着后台取数刷新 —— 否则只有 App 在前台点刷新才会更新。
                //   ⚠ 只写非空壳（empty 不写，避免用"云端没数"覆盖旧缓存）；时间戳一并更新。
                //   ★★★ 3.22.13（用户「每次获取到车况…都同步更新到桌面卡片」）：
                //   原来这里只写盘、指望 QinlApp 的 SP 监听器去推卡片 —— 后台/主线程忙时
                //   监听器不是可靠通道（3.20.83 就是这么漏的）。改走 BleBriefSink.publishCloud：
                //   **落盘 + 桌面卡片 + 通知一次做完**，不再依赖任何监听器。
                try { com.qinl.car.pub.BleBriefSink.publishCloud(this@BleScanService, j) } catch (swE: Throwable) { AppLog.swallow("ble.scan:8648", swE) }
            }
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:8650", swE) }
        return b
    }

    /**
     * @param fromMicro true = 这次是「按门把手微动」触发的（★ 3.21.15）—— 台账的「来源」要如实写
     *   **微动·把手**，不能再写成「自动·走近」。现场：用户按微动解开，控制日志却记成"走近解锁"，
     *   查问题时会把两条完全不同的链路混在一起（走近靠 RSSI 判定、微动靠 0x3D 成对帧）。
     */
    private fun logAutoSkipped(action: String, key: String, reason: String, fromMicro: Boolean = false,
                               visible: Boolean = false) {
        try {
            val k = "$action|$key|${if (fromMicro) "micro" else "auto"}"
            val now = System.currentTimeMillis()
            if (k == skipLogKey && now - skipLogAt < SKIP_LOG_DEDUP_MS) return
            skipLogKey = k
            skipLogAt = now
            CmdLogStore.add(this, CmdLogStore.Item(
                ts = now,
                action = action,
                cn = ActionFeedback.cn(action),
                via = "未执行",
                ok = false,
                /* ★★★ 3.24.75（用户 2026-11-21「**拦截的控制日志要显示** 警告正常发」）：
                   3.24.70 定的「未执行一律不落台账」对**门/箱拦锁车**这一条破例 ——
                   这是用户唯一必须看见的"车没锁上"原因，藏进诊断日志等于没告警。
                   其它被挡原因（静默期 / 冷却 / 开关关闭…）仍按 3.24.70 不显示。 */
                skipped = !visible,
                detail = reason,
                costMs = 0L,
                trigger = if (fromMicro) "微动·把手"
                          else if (action == "unlock") "自动·走近" else "自动·离开",
                rssi = rssiForLog(),
                phone = CmdLogStore.phoneState(this),
            ))
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:8685", swE) }
    }

    /**
     * ★★★ 3.24.92（用户 2026-11-22）：「**自动靠近解锁关闭后，示波器仍然会出现解锁发出的线，
     * 控制日志是没有显示的 —— 这个不对，示波器应该也不显示**」。
     *
     * 病根：[autoAction] 返回 true 只代表它自己那几道闸（限流 / 锁后冷静期 / 服务重建静默）
     * 放行了；真正的「走近解锁 / 离开锁车」开关是在**下游协程**里才检查的（本文件 dispatch 段），
     * 被开关挡下时只落一条 `skipped=true` 的台账 —— 3.24.70 起这种条目界面上不显示。
     * 于是示波器画了竖线、控制日志里却什么都没有，两边对不上。
     *
     * 现在竖线和台账共用同一把尺子：开关关着就不打标注。
     * ⚠ 微动 / 磁力不走这里 —— 它们是用户显式动作，本来就不受这两个开关约束。
     */
    private fun scopeAddTriggerIfEnabled(now: Long, action: String) {
        val on = try {
            if (action == "unlock") com.qinl.car.pub.wui.BleRuntime.autoNear(this)
            else com.qinl.car.pub.wui.BleRuntime.autoFar(this)
        } catch (_: Throwable) { true }
        if (on) scopeAddTrigger(now, action)
    }

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.24.90：遥控通道微动（0x23 + status=19）—— 执行侧
    //
    //   判定与状态机都在 [com.qinl.car.pub.MicroRemoteGate]，这里只负责把
    //   它吐出来的动作真的发出去。三条指令是白名单，见 MicroRemoteGate 类注释。
    // ══════════════════════════════════════════════════════════════════════

    /** 状态机节拍。500ms 与判定栅格同拍，对 8 秒去重 / 120 秒静默的精度绰绰有余。 */
    private val MICRO_REMOTE_TICK_MS = 500L

    @Volatile private var microRemoteLoopOn = false

    private val microRemoteTicker = object : Runnable {
        override fun run() {
            if (!microRemoteLoopOn) return
            try {
                when (com.qinl.car.pub.MicroRemoteGate.tick()) {
                    com.qinl.car.pub.MicroRemoteGate.Act.LIGHT -> microRemoteLight()
                    com.qinl.car.pub.MicroRemoteGate.Act.LIGHT_FORCE -> microRemoteLight(true)
                    com.qinl.car.pub.MicroRemoteGate.Act.EXIT -> microRemoteExit()
                    com.qinl.car.pub.MicroRemoteGate.Act.BLE_UNLOCK -> microRemoteBleUnlock()
                    com.qinl.car.pub.MicroRemoteGate.Act.WINDOW_CLOSE -> microRemoteWindowClose()
                    else -> {}
                }
            } catch (t: Throwable) {
                log("[微动·遥控] 状态机异常：${t.javaClass.simpleName} ${t.message}")
            }
            handler.postDelayed(this, MICRO_REMOTE_TICK_MS)
        }
    }

    private fun startMicroRemoteLoop() {
        if (microRemoteLoopOn) return
        /* ★ 服务重建时先把上一轮的「通道已点亮」清掉 —— 那个状态是绑在**上一条连接**上的，
           进程被杀没走 onDestroy 时会残留成 true ⇒ 新连接永远不重发 0x10，微动静默失效。 */
        try { com.qinl.car.pub.MicroRemoteGate.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:8743", swE) }
        /* ★ 3.26.203：旧标记迁移 —— ≤3.26.202 把「=1 且方案切到 0x28」的车升级后
           自动回 0x10 方案，让两步点亮（0x40+0x10）真正跑起来。幂等，服务每次启动跑一次。 */
        try { com.qinl.car.pub.MicroRemoteGate.migrateTurnUnsupported() } catch (swE: Throwable) { AppLog.swallow("ble.scan:migrate", swE) }
        microRemoteLoopOn = true
        handler.postDelayed(microRemoteTicker, MICRO_REMOTE_TICK_MS)
        log("微动·遥控通道：状态机已启动（${MICRO_REMOTE_TICK_MS}ms 一拍）")
    }

    /**
     * 点亮遥控通道：**只发一次左转 0x10**。
     *
     * 单发一次方向码车不会动 —— 遥控行驶是「按住才走」，按下即松开等于没按。
     * 失败由状态机 3 秒后重试，不会连发。
     */
    /** 默认点亮码 0x10（左转）。这个值没有任何编辑入口 —— 见下面 [microLightCode]。 */
    private val MIC_LIGHT_CODE_DEF = 0x10

    /**
     * ★★★ 3.24.96（用户 2026-11-22「只放一个左转」）：**只发左转 0x10，绝不换码。**
     *
     * 上一版读了 `micro.lightCode`（允许 14~17），等于把前进 0x0E / 后退 0x0F
     * 也放给用户选 —— 那两个码会让车真的动。现在：
     *   · 不读任何配置；
     *   · SO 取到左转码就用，取不到就用 0x10；
     *   · **SO 返回的不是 0x10 则直接放弃点亮（返回 0）** —— 宁可微动不工作，
     *     也不能因为一个错码把车开出去。
     */
    private fun microLightCode(): Int {
        val so = try {
            com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.getCtrlCodeAutoTurnLeft()
        } catch (_: Throwable) {
            0
        }
        return when (so) {
            0 -> MIC_LIGHT_CODE_DEF          // SO 没给，用实测值
            MIC_LIGHT_CODE_DEF -> so         // 正常
            else -> 0                        // 不是左转 ⇒ 不发
        }
    }

    /**
     * ★★★ 3.26.203（QL-20261211-016 微动开关无效，用户「先发一次进入遥控通道，
     *   然后再发送 0x10，有可能能行」）：**0x40 进入遥控通道**（getCtrlCodeStartTcpEnter，
     *   拉起 RPA TCP / 车况回传通道）。so 出码，取不到返回 0（跳过前置帧，不阻断整条链）。
     *   只在「0x10 直发被拒」的车上作前置帧用（turnUnsupported()==1），秦L 正常车不发
     *   （3.26.32 定案：0x40 对秦L 是多余帧）。
     */
    private fun microEnterCode(): Int = try {
        com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.getCtrlCodeStartTcpEnter()
    } catch (_: Throwable) {
        0
    }

    /** 方向码的人话名（日志用）。只会出现 0x10。 */
    private fun microLightName(c: Int): String =
        if (c == 0x10) "左转 0x10" else "0x%02X".format(c)

    /**
     * ★★★ 3.26.32（用户 2026-11-24「**不用发 0x40，直接发 0x10**」「**删除所有 0x40**」）：
     * 点亮 = **只发一帧左转 0x10**。
     *
     * 实证（`_083319`）：
     *   · 08:29:46 发过 0x10 → 08:31:07 按把手，车机当场在 0x23 里报「微动=01」；
     *   · 08:31:13 只发了 0x40（0x10 被 30 秒闸跳过）→ 之后整整两分钟**零微动上报**。
     *   ⇒ 让车机进遥控等待态的是 0x10，0x40 只是个多余的帧。
     *
     * @param force true = 车内→车外 + 已熄火那一次（锁车用），不再复判启动/档位，
     *              只保留「熄火」这一条硬前提（由状态机在排队时判过，这里再兜一次）。
     */
    /* ★★★ 3.26.56（用户 2026-11-25「回退到没有改动0x10的版本 就是发空帧这个方案作废了」）：
       3.26.54 把点亮帧换成自造明文 12B 的实验**作废回退** —— 双端实测（diag-082846
       空帧 14 发 0 回执 0 反应；鸿蒙对照同样静默丢弃）证明车机根本不收明文裸帧，
       方案二等于空转。点亮帧恢复 3.26.52 口径：**so 出码 0x10 → 密封 20B**。
       代价照旧：熄火态发密封 0x10 = 车机真执行左转 → 报警（双闪+鸣笛一声），
       这就是「通道点亮成功」的物理回执，二次确认警示继续保留。 */
    private fun microRemoteLight(force: Boolean = false) {
        val t0 = System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            /* 最后一刻复判：非强制路径按状态机的统一口径再判一次（启动/档位/行驶）。 */
            if (!force) {
                val gateNow = try {
                    com.qinl.car.pub.MicroRemoteGate.dirGateReason()
                } catch (_: Throwable) {
                    null
                }
                if (gateNow != null) {
                    handler.post {
                        com.qinl.car.pub.MicroRemoteGate.markLightResult(false)
                        log("[微动·遥控] ⏸ $gateNow → 放弃发 0x10（未发任何帧）")
                    }
                    return@launch
                }
            } else {
                /* 强制那一帧也不能在「启动」时落地 —— 用户「启动状态一律拦截 0x10，不管车内外」。 */
                val powered = try {
                    com.qinl.car.pub.CarStateGate.poweredFresh(15_000L)
                } catch (_: Throwable) {
                    null
                }
                if (powered != false) {
                    handler.post {
                        com.qinl.car.pub.MicroRemoteGate.markLightResult(false)
                        log("[微动·遥控] ⏸ 车外锁车那一帧没发：熄火已不成立（" +
                            com.qinl.car.pub.CarStateGate.powerWhy + "）")
                    }
                    return@launch
                }
            }
            /* ★ 3.26.56：点亮帧恢复密封 0x10（so 出码）；自造明文帧实测车机静默丢弃，作废。 */
            /* ★★★ 3.26.203（QL-20261211-016）：0x10 直发被拒过的车（turnUnsupported()==1）
               改**两步点亮**：先 0x40 进入遥控通道（拉起 RPA TCP），180ms 后再发 0x10
               —— 3.26.31 的现成序列（两帧间 180ms 是写回调要回来的硬间隔，3.23.93 教训）。
               0x40 拿不到码或写失败都退回只发 0x10，不阻断。秦L 正常车（=0）维持只发 0x10。 */
            val twoStep = try {
                com.qinl.car.pub.MicroRemoteGate.turnUnsupported() == 1
            } catch (_: Throwable) {
                false
            }
            var enter = 0
            var enterOk = false
            if (twoStep) {
                enter = microEnterCode()
                if (enter > 0) {
                    enterOk = try {
                        com.qinl.car.pub.bluetooth.BleDirectSession
                            .sendCommandNoWait(enter, 160L, confirm = false).isSuccess
                    } catch (_: Throwable) {
                        false
                    }
                    if (enterOk) {
                        /* ★ 3.26.203：0x40 真写出去 → 记入拒绝窗参照（0x40 后被掐要能进阶梯）。 */
                        com.qinl.car.pub.MicroRemoteGate.markEnterWritten()
                        delay(180L)
                    }
                }
            }
            val code = microLightCode()
            var ok = false
            if (code > 0) {
                ok = try {
                    com.qinl.car.pub.bluetooth.BleDirectSession
                        .sendCommandNoWait(code, 200L, confirm = false).isSuccess
                } catch (_: Throwable) {
                    false
                }
            }
            val cost = System.currentTimeMillis() - t0
            handler.post {
                com.qinl.car.pub.MicroRemoteGate.markLightResult(ok)
                val tag = if (force) "车外锁车" else "点亮"
                if (twoStep) {
                    log(
                        "[微动·遥控] %s：两步｜通道 0x%02X %s → %s %s（共 %dms）".format(
                            tag,
                            if (enter > 0) enter else 0,
                            when {
                                enter <= 0 -> "无码·跳过"
                                enterOk -> "已写入"
                                else -> "写失败"
                            },
                            microLightName(code),
                            if (ok) "已写入" else "写失败",
                            cost
                        )
                    )
                } else {
                    log(
                        "[微动·遥控] %s：%s %s（共 %dms）".format(
                            tag,
                            if (code <= 0) "✗ 方向码=0（so 没给）" else microLightName(code),
                            if (ok) "已写入" else "写失败",
                            cost
                        )
                    )
                }
                if (ok) microRemoteAskCondition()
            }
        }
    }

    /**
     * ★★★ 3.25.05（用户 2026-11-22「**为什么要用 0x3D？我都说了老钥匙它不支持 0x3D。
     * 他那个车辆通讯中是有车况的呀**」）：
     * **点亮后主动问一次车况 —— 老钥匙不主动推，但会答查询。**
     *
     * 以前的错：整条微动链只盯着车机「主动推」的 0x3D，老钥匙一次都不推 ⇒ 判据永远空着
     * ⇒ 只能盲发方向码，行驶中就是一轮轮报警。用户指出的这条路一直躺着没用：
     * 原厂 so 的 `createVehicleStatusInquiryFrame` 能造查询帧，车机回的正是
     * `CarConditionStatus`（`onCarCondition` 那条现成通路直接吃）。
     *
     * 只在**老钥匙**上发（[com.qinl.car.pub.bluetooth.BleDirectSession.isLegacyKeyNow]）：
     * DK / 手表域会话里混用 so 查询帧会把会话作废（3.20.33 PLATE_0004 实证）。
     *
     * 两拍（600ms / 1.8s）：第一拍赶在通道刚建立，第二拍兜第一次丢帧；
     * 查询帧只有一帧 20B，不存在刷屏。答回来的 0x3D 进 `MicroRemoteGate.onCarCondition`，
     * 判到「已上电」立刻退通道 + 退避。
     *
     * ★★★ 3.25.06 补充（用户「连接遥控通道……车辆通讯中是有车况的」）：
     *   这条 BLE 查询是**兜底**，不是主路径。真正的主路径是 0x40 拉起的 RPA TCP 通道，
     *   车机在那条链路上推 `0x27 / 0x28 / 0x36 / 0x37`（`AutoTcpStates`）。
     *   本版先把这四种帧**原样打进诊断包**（见 BleDirectSession.onNotify 的核对点），
     *   字段含义等真车确认后再接判据 —— 绝不编。
     */
    private fun microRemoteAskCondition() {
        val legacy = try {
            com.qinl.car.pub.bluetooth.BleDirectSession.isLegacyKeyNow()
        } catch (_: Throwable) {
            false
        }
        if (!legacy) {
            log("[微动·遥控] 新钥匙（DK）→ 不发车况查询（会作废手表域会话，3.20.33）")
            return
        }
        handler.postDelayed({
            try {
                com.qinl.car.pub.bluetooth.BleDirectSession.queryCarConditionNow("微动进通道")
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:8900", swE) }
        }, 600L)
        handler.postDelayed({
            try {
                com.qinl.car.pub.bluetooth.BleDirectSession.queryCarConditionNow("微动进通道·补")
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:8905", swE) }
        }, 1_800L)
    }

    /**
     * 退出遥控通道（0x43）。解锁发出后收尾。
     * 失败由状态机 600ms 后重试，60 秒发不出去就放弃（避免永久占着一条待办）。
     */
    private fun microRemoteExit() {
        val code = try {
            com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.getCtrlCodeTcpExit()
        } catch (t: Throwable) {
            log("[微动·遥控] 退出通道码取不到（${t.javaClass.simpleName}）")
            com.qinl.car.pub.MicroRemoteGate.markExitResult(false)
            return
        }
        if (code <= 0) {
            com.qinl.car.pub.MicroRemoteGate.markExitResult(false)
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            val ok = try {
                com.qinl.car.pub.bluetooth.BleDirectSession
                    .sendCommandNoWait(code, 160L, confirm = false).isSuccess
            } catch (_: Throwable) {
                false
            }
            handler.post {
                com.qinl.car.pub.MicroRemoteGate.markExitResult(ok)
                if (ok) log("[微动·遥控] ✓ 已退出遥控通道（0x%02X）".format(code))
                else log("[微动·遥控] 退出写失败 → 600ms 后重试")
            }
        }
    }

    /**
     * 微动确认 → **云端解锁**（主路径）。
     *
     * 为什么不发蓝牙 0x05：车机按微动后 1 秒内必踢 BLE（status=19），
     * 等重新认证再发就太慢（实测 3 秒起，撞上握手要 52 秒）。云端与 BLE 状态无关。
     */
    /**
     * ★★★ 3.26.63：微动云端发送（发送通道=云端）—— 按方向发 unlock/lock。
     * 由 [microRemoteUnlock]（旧回调，恒 unlock）与本版新增 [MicroRemoteGate.Sink.onMicroCloudNow] 调用。
     * CloudCmdQueue 直发不经 autoAction/CarActionRunner，台账/示波器竖线/音效在这里补齐。
     */
    private fun microRemoteCloud(action: String, src: String) {
        val act = if (action == "lock") "lock" else "unlock"
        val actCn = if (act == "lock") "云端锁车" else "云端解锁"
        val failCn = if (act == "lock") "云端锁车失败" else "云端解锁失败"
        /* ★★★ 3.26.142（QL-20261206-557 现场）：
           用户把「微动发送通道」选成云端，而扫码授权会话早就 9002 失效 ——
           指令照样 submit 出去，回来一句「已下发给云端」，紧接着红条报「登录失效」，
           用户看到的就是「微动解锁后报 9003 / 云端登录已失效」。
           ⇒ 扫码头已经明确失效时，**先在这里一次说清**：不发、也别让台账写"已下发"。
             有账号线（BydLocal）时不走这条判断 —— 账号线与扫码会话是两套凭据。 */
        if (com.qinl.car.pub.cloud.CloudRoute.label() == "watch" &&
            com.qinl.car.pub.cloud.WatchCloud.isLoginLost()
        ) {
            val t = System.currentTimeMillis()
            val phoneSt = try { CmdLogStore.phoneState(this) } catch (_: Throwable) { "" }
            val rssiAt = rssiForLog()
            val why = "扫码授权的登录已失效（云端不可用）→ 本次不发；到账户页「钥匙授权」重扫一次，" +
                "或把「微动发送通道」改成蓝牙"
            log("[微动·遥控] ✗ $failCn：$why")
            try {
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = t, action = act,
                    cn = ActionFeedback.cn(act), via = "云端", ok = false,
                    uncertain = false, detail = "微动发送失败：$why",
                    costMs = 0L, trigger = "微动·把手", rssi = rssiAt, phone = phoneSt))
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:8976", swE) }
            try { ActionFeedback.autoResult(this@BleScanService, act, false, "微动发送失败 · $why", sound = false) } catch (swE: Throwable) { AppLog.swallow("ble.scan:8977", swE) }
            return
        }
        log("[微动·遥控] $actCn 下发中…（$src）")
        /* ★★★ 3.24.92（用户 2026-11-22）：「**微动触发的，控制日志却没有显示，示波器也没有显示。
           这个也不对，这个应该要显示的**」。
           微动走的是 CloudCmdQueue 直发，不经过 autoAction / CarActionRunner ——
           那条路上的「[控制] 台账」和示波器竖线都在这儿缺席了。
           ⇒ 竖线打在**按下那一刻**（t0，波形上正好是微动那一下），但只有云端真回成功才画；
             台账同理只记真结果，失败也记（失败是用户要知道的事实）。
           ⚠ 微动是用户显式动作，不受「走近自动解锁」开关约束，所以这里直接 scopeAddTrigger。 */
        val t0 = System.currentTimeMillis()
        val phoneSt = try { CmdLogStore.phoneState(this) } catch (_: Throwable) { "" }
        val rssiAt = rssiForLog()
        CloudCmdQueue.submit(act, emptyMap(), object : CloudCmdQueue.Callback {
            override fun onQueued(id: Int, ahead: Int) {
                if (ahead > 0) log("[微动·遥控] $actCn 排队（前面 $ahead 条）")
            }

            override fun onRunning(id: Int) {}

            override fun onDone(
                id: Int, ok: Boolean, note: String, detail: String,
                cancelled: Boolean, costMs: Long
            ) {
                val d = when {
                    cancelled -> CloudCmdQueue.CANCEL_TEXT
                    detail.isNotBlank() -> detail
                    note.isNotBlank() -> note
                    ok -> "已下发"
                    else -> "未执行"
                }
                log("[微动·遥控] ${if (ok) "✓ $actCn" else "✗ $failCn"}：$d（${costMs}ms）")
                val good = ok && !cancelled
                if (good) {
                    try { scopeAddTrigger(t0, act) } catch (swE: Throwable) { AppLog.swallow("ble.scan:9012", swE) }
                }
                /* 控制台账：微动云端发送（触发来源写清「微动·把手」，不能混成「自动·走近」）。 */
                try {
                    CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                        ts = System.currentTimeMillis(), action = act,
                        cn = ActionFeedback.cn(act), via = "云端", ok = good,
                        uncertain = false,
                        detail = if (good) "微动发送：$d" else "微动发送失败：$d",
                        costMs = if (costMs > 0) costMs else System.currentTimeMillis() - t0,
                        trigger = "微动·把手", rssi = rssiAt, phone = phoneSt))
                } catch (swE: Throwable) { AppLog.swallow("ble.scan:9023", swE) }
                try {
                    ActionFeedback.autoResult(
                        this@BleScanService, act, ok,
                        if (ok) "微动发送 · $d" else "微动发送失败 · $d",
                        sound = true,
                    )
                } catch (swE: Throwable) { AppLog.swallow("ble.scan:9030", swE) }
            }
        })
    }

    /** ★ 3.26.16 遗留回调（恒 unlock）：现在只是 [microRemoteCloud] 的退化调用。 */
    private fun microRemoteUnlock(src: String) {
        microRemoteCloud("unlock", src)
    }

    /**
     * ★★★ 3.26.30（用户「微动锁车指令不要用联动锁，用泊车锁或者遥控锁」）：
     * **微动的上锁 = 单帧直锁**，不碰「熄火→关窗→锁车」联动链。
     *
     * 用的是 so 的 `getCtrlCodeLock()`（本车实测 0x07），一帧写完就算，
     * 不等待、不串行、不熄火、不关窗 —— 就是遥控器上那颗锁车键。
     */
    private suspend fun microDirectLock(why: String): Boolean {
        val code = try {
            com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.getCtrlCodeLock()
        } catch (t: Throwable) {
            log("[微动·遥控] 锁车码取不到（${t.javaClass.simpleName}）")
            0
        }
        if (code <= 0) {
            log("[微动·遥控] ✗ 锁车码=0（so 没给）→ 直锁失败")
            return false
        }
        val r = try {
            com.qinl.car.pub.bluetooth.BleDirectSession
                .sendCommandNoWait(code, 220L, confirm = true)
        } catch (t: Throwable) {
            log("[微动·遥控] ✗ 直锁写帧异常：${t.javaClass.simpleName} ${t.message}")
            return false
        }
        val ok = r.isSuccess
        val d = if (ok) "直锁 0x%02X 已写入（不走联动）".format(code and 0xFF)
        else "直锁 0x%02X 写失败".format(code and 0xFF)
        log("[微动·遥控] ${if (ok) "✓" else "✗"} $d｜$why")
        try {
            CmdLogStore.add(this, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = "lock",
                cn = ActionFeedback.cn("lock"), via = "蓝牙", ok = ok,
                uncertain = false, detail = "微动直锁：$d",
                costMs = 0L, trigger = "微动·直锁", rssi = rssiForLog(),
                phone = try { CmdLogStore.phoneState(this) } catch (_: Throwable) { "" }))
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:9076", swE) }
        try {
            ActionFeedback.autoResult(this, "lock", ok, "微动直锁 · $d", sound = true)
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:9079", swE) }
        /* ★ 3.26.31：锁车不联动关窗，改成「等认证稳定后补一帧关窗」。 */
        if (ok) {
            try { com.qinl.car.pub.MicroRemoteGate.requestWindowCloseAfterLock() } catch (swE: Throwable) { AppLog.swallow("ble.scan:9082", swE) }
        }
        return ok
    }

    /**
     * ★★★ 3.26.31（用户「如果微动发的锁车指令 直发锁车 等认证稳定后补发关窗」）：
     * 补发一帧关窗（`getCtrlCodeRiseAutoWindow`，本车实测 0x0C）。
     *
     * 触发时机由 [com.qinl.car.pub.MicroRemoteGate.tick] 把关：直锁满 1.5 秒、
     * 且链路已回到 LIVE 稳定 1.2 秒才返回 `Act.WINDOW_CLOSE` —— 车机常把
     * 紧跟在锁车后面的那一帧丢掉，所以不能贴着发。
     */
    private fun microRemoteWindowClose() {
        CoroutineScope(Dispatchers.IO).launch {
            val code = try {
                com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils.getCtrlCodeRiseAutoWindow()
            } catch (t: Throwable) {
                log("[微动·遥控] 关窗码取不到（${t.javaClass.simpleName}）")
                0
            }
            var ok = false
            if (code > 0) {
                ok = try {
                    com.qinl.car.pub.bluetooth.BleDirectSession
                        .sendCommandNoWait(code, 200L, confirm = false).isSuccess
                } catch (_: Throwable) {
                    false
                }
            }
            handler.post {
                log(
                    if (code <= 0) "[微动·遥控] ✗ 补发关窗跳过：关窗码=0（so 没给）"
                    else "[微动·遥控] ${if (ok) "✓" else "✗"} 直锁后补发关窗 0x%02X %s"
                        .format(code and 0xFF, if (ok) "已写入" else "写失败")
                )
                com.qinl.car.pub.MicroRemoteGate.markWindowCloseResult(ok)
            }
        }
    }

    /**
     * 蓝牙补发解锁 —— 云端没授权时的兜底：等重连 LIVE 后用蓝牙 0x05 补。
     *
     * 走 [autoAction] 而不是裸 `sendCommandNoWait(0x05)`，是为了保留它那套
     * 结果反馈 / 控制台账 / 智能跳过（车已经是解锁态就不重复发）。
     */
    private fun microRemoteBleUnlock() {
        /* ★★★ 3.26.27（用户「微动开关要判断门锁 锁着开 开着锁」）：
           动作在 [MicroRemoteGate.beginBleUnlock] 里就定好了（DK 读 0x32 新鲜锁态，
           3.26.39 起老钥匙读方向状态机），这里只负责发。 */
        val act = try { com.qinl.car.pub.MicroRemoteGate.pendingBleAction() } catch (_: Throwable) { "unlock" }
        val why = try { com.qinl.car.pub.MicroRemoteGate.lastActionWhy } catch (_: Throwable) { "" }
        val actCn = if (act == "lock") "上锁" else "解锁"
        /* ★★★ 3.26.43（用户「锁车解锁。不要发云端兜底。不要发云端都点。第一次卡到间隔没发出去。
           重新连接后，立马发。」）：
           **云端兜底整条删掉（3.26.42 的那一发也不发了）—— 微动上锁/解锁只走蓝牙。**
           现场（diag-20261124-213336，PLATE_0003）暴露的两件事：
             ① 微动直锁撞上「通道被上一帧占着」5 连拒（write=false 1/5~5/5）→ 判失败 →
                云端 lock 补一发 + 蓝牙 3s 重试**两路并行**——用户明确不要云端这条路；
             ② 真实时序：掐链(status=19)与 0x23 微动位几乎同一拍出现，帧写不出去是链路
                正在死，不是动作被判错。
           新口径：写失败 = 只排蓝牙重试（[MicroRemoteGate.markBleUnlockResult] 置
           bleRetryAt）；**链路一回到 LIVE，tick 立即清掉 3s 等待、下一拍（≤500ms）就重发**
           —— 不等固定间隔、绝不发云端。3s 数值保留为「链路一直回不来」时的兜底拍，
           让超时放弃（BLE_UNLOCK_GIVEUP_MS）仍有机会走到。 */
        log("[微动·遥控] 蓝牙${actCn}下发（$why；走活连接优先）")
        val t0 = System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            val ok = try {
                /* ★★★ 3.26.30（用户「**微动锁车指令不要用联动锁，用泊车锁或者遥控锁**」）：
                   上锁走**单帧直锁**（`getCtrlCodeLock`），绝不进 autoAction 的
                   联动链（熄火→关窗→锁车）—— 人就在车边按了一下把手，
                   不该顺带把车熄火、把窗全升上去。解锁仍然是 0x05 单帧。 */
                if (act == "lock") microDirectLock(why) else autoAction("unlock", fromMicro = true)
            } catch (t: Throwable) {
                log("[微动·遥控] 蓝牙${actCn}异常：${t.javaClass.simpleName} ${t.message}")
                false
            }
            if (!ok) {
                /* ★ 3.26.43：不发云端。重试由状态机排（markBleUnlockResult 已置 bleRetryAt），
                   链路回到 LIVE 那一拍 tick 会立即清等待重发（见 MicroRemoteGate.tick）。 */
                log("[微动·遥控] 蓝牙没发成（耗时 ${System.currentTimeMillis() - t0}ms）→ 不发云端，链路回来立即重发")
            }
            handler.post {
                /* ★ 3.24.92：示波器竖线补上 —— 台账由 autoAction 那条链写（trigger=微动·把手），
                   但竖线只在本文件的自动判定点打，微动这条不会经过它们。 */
                if (ok) { try { scopeAddTrigger(t0, if (act == "lock") "lock" else "unlock") } catch (swE: Throwable) { AppLog.swallow("ble.scan:9169", swE) } }
                com.qinl.car.pub.MicroRemoteGate.markBleUnlockResult(ok)
            }
        }
    }

    /**
     * ★ 3.14.14 自动动作：**本地蓝牙直控优先**（动作在手机上完成）；
     * 蓝牙失败（没钥匙/握手不过/被拒）→ 云端兜底。
     * 用户指令「蓝牙解锁成功了就别走云端」—— 成功即 return，绝不重复发。
     */

    /**
     * ★★★ 3.24.50（用户 2026-11-19「多次解锁那个是不是口袋补偿导致的？」—— **是**）：
     * **口袋补偿的生效值：绝不能把「进/离」之间的迟滞带压到 3dB 以下。**
     *
     * 现场（diag-20261119-214055）：
     *   · 基准 进 -80 / 离 -88（8dB 迟滞）；
     *   · 21:31:33 手机进兜 → 补偿 8dB → **生效进入阈值 -88**，与离开阈值完全重合；
     *   · 21:32:14 / :15 / :18 净化在 -90 ↔ -88 之间抖，每抖一次都构成
     *     「跌破离开线（重新武装）→ 上穿进入线（判定走近）」⇒ 一次走近解了 3 次锁。
     *   · 补偿上限 8dB 是默认值 ⇒ 只要用户的迟滞带 ≤ 8dB 就会被压成 0
     *     （默认 10dB 也只剩 2dB）—— 这是系统性问题，不是这一台车的配置问题。
     *
     * 取舍：兜里解锁比原设计晚 [NEAR_REARM_GAP_DB] dB（本机 -85 而不是 -88），
     *   换来迟滞带永不为 0。要更灵敏就调小 [NEAR_REARM_GAP_DB]，但别调回 0。
     */
    private fun pocketDbEffective(): Int {
        val raw = try { com.qinl.car.pub.PocketSense.offsetDb() } catch (_: Throwable) { 0 }
        if (raw <= 0) return 0
        val enter = CredentialManager.getInt(CredentialManager.RSSI_ENTER, DEFAULT_RSSI_ENTER)
        val exit = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)
        val room = maxOf(0, enter - exit - NEAR_REARM_GAP_DB)
        val eff = minOf(raw, room)
        if (eff < raw) {
            val t = System.currentTimeMillis()
            if (t - lastPocketCapLogAt >= 60_000L) {
                lastPocketCapLogAt = t
                log("口袋补偿限幅：${raw}dB → ${eff}dB（进$enter/离$exit 之间必须留 " +
                    "${NEAR_REARM_GAP_DB}dB 迟滞，否则贴线抖 1dB 就会重复解锁）")
            }
        }
        return eff
    }

    /**
     * ★★★ 3.21.16：当前「离开 / 上锁」阈值 —— 与主判定循环 [evaluateProximity] 的
     * `exitThreshold` **同源**（口径见 3.20.62 / 3.20.80 的说明）。
     *
     *   抽成函数是为了让「锁车前复判」与「门没关时的 10 秒验证窗」用同一个数，
     *   避免一处补偿、一处不补偿，把合法锁车误撤掉。
     */
    private fun exitThresholdNow(): Int {
        val base = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)
        val pocketOn = try { com.qinl.car.pub.AdvancedConfig.bool("pocket.enable") } catch (_: Throwable) { false }
        // ★ 3.22.22：恒为「仅解锁」—— 锁车方向永不补偿（选项已删）。
        val unlockOnly = pocketOn
        val db = try { PocketSense.offsetDb() } catch (_: Throwable) { 0 }
        return base - (if (unlockOnly) 0 else db)
    }

    /**
     * @param fromMicro true = 这次解锁是「按门把手微动」触发的，**不受「走近自动解锁」开关约束**。
     *
     * ★★★ 3.21.05（用户 2026-11-04「自动靠近解锁开关 不要影响微动功能」）：
     *   微动解锁和走近解锁共用本方法，所以原来这里的两道闸会**顺带把微动也关掉**。
     *   ⇒ 微动来源只保留它自己的闸门（`micro.unlockEnable` 开关 + [com.qinl.car.pub.MicroRemoteGate]
     *     那四条判定）；「走近自动解锁」开关那道闸对微动不生效（`!!fromMicro`）。
     * ⚠ 3.21.15 起**媒体蓝牙抑制对微动同样生效**（用户：「也要加入媒体抑制」）——
     *   人已经坐在车里连着车机媒体时，按把手也不需要补解锁。
     * ★ 3.24.91：0x3D 通道删除后，fromMicro 只剩「云端不可用 ⇒ 蓝牙补发」这一条来源。
     */

    /**
     * ★★★ 3.23.14（用户 2026-11-13）：「我让你做的磁力解锁和上锁功能呢」
     *
     * `fromMag = true` 表示这一脚是**磁力翻转**发起的（不是 RSSI 判出来的）。
     * 只允许蓝牙：蓝牙不在线就直接放弃，绝不回落云端 —— 用户 3.23.10 原话
     * 「只允许蓝牙 不允许云端指令」。磁力是本地推断，不该在蓝牙不通时还去惊动云端。
     */
    /** ★ 3.24.54：自动解锁 / 自动锁车各自的上一次**真的下发**时刻（硬限流用，见 [autoAction]）。 */
    @Volatile private var lastAutoUnlockAt: Long = 0L
    @Volatile private var lastAutoLockAt: Long = 0L

    /**
     * ★★★ 3.24.78（用户 2026-11-21「又不自动解锁」diag-20261121-195430）：
     *   **锁后冷静期挡下的那次靠近，要等到期补发，不能当场吃掉。**

     * 现场（同一份日志）：
     *   · 19:53:33 ~ 19:53:40 信号 12 秒内从 -49 崩到 -95 → 断联判锁，正常锁车；
     *   · 19:53:45 起人走回来，净化 -87 → -84 → -74 → -70 → -68；
     *   · 19:54:00 上穿 -66，判定成立 → 被「锁后冷静期 20s」挡下（只差 1 秒）；
     *   · 下一帧 `currentState = NEAR`、`nearRearmed = false` 已经生效
     *     （这两行在 [autoAction] 之前就写了）⇒ 从此再也判不出第二次靠近，
     *     人要开车门只能自己按把手（19:54:15 车自己解锁，那就是用户手动开的）。
     *
     * 冷静期本身是对的（3.24.55 那个「锁完 7 秒假高点」必须挡），错的是「挡下即作废」。
     * 现在：被这道闸挡下时记一个到期时刻，到点人还在车边就补发一次；
     * 人走了（净化掉回进入阈值以下）就作废，不无限重试（窗口 [UNLOCK_RETRY_WIN_MS]）。
     */
    @Volatile private var unlockRetryAt: Long = 0L

    /**
     * ★★★ 3.24.79（用户 2026-11-21「在控制日志里面写清楚解锁延迟的原因，不要太长」）：
     *   **本次自动解锁第一次被时间型闸挡下的时刻 + 原因**，只用于给控车日志补一句
     *   「（延迟 3s · 锁后冷静期）」。
     *
     * 只认会自动消失的闸（冷静期 / 限流 / 重建静默 / 上一动作未完成）——
     * 状态型闸（车本来就没锁 / 判在车内 / 开关关着）不是"延迟"，永远等不到，不记。
     * 只记第一次：真正的延迟要从第一次被挡算起，不能被后面几次刷新成更短。
     */
    @Volatile private var unlockBlockAt: Long = 0L
    @Volatile private var unlockBlockReason: String = ""

    /**
     * ★★★ 3.24.60（用户 diag-20261120-125226「解锁×115」）：
     *   **本次 autoAction 是不是被「车本来就是解锁状态」这道闸挡下的。**
     *
     * 为什么要把「哪种闸」告诉判定层：
     *   3.24.39 定的是「动作被闸挡下就保留证据，闸放开后自动再判」—— 那条针对的是
     *   **会自己消失的闸**（服务重建静默期 3 秒、等待认证、硬限流 20 秒），留证据是对的。
     *   「车本来就是解锁状态」不是这种闸：它不是「暂时关着」，它是**这件事根本不该做**
     *   —— 人一直在车里 / 车本来就没锁，等 10 秒、100 秒它也不会变成「该做」。
     *   留着证据 ⇒ 下一帧重新成立 ⇒ 500ms 判一次，一直判到人走远为止。
     *
     *   现场：12:51:24 服务重启读到落盘 NEAR（3.23.98 会置 relocatedColdStrong 并开 60 秒补判窗）
     *         ⇒ 12:51:27 起每帧「>>> 靠近」⇒ 每帧被车已解锁挡下 ⇒ 每帧「证据保留」
     *         ⇒ 到 12:52:26 攒了 115 条，示波器把同簇竖线合并标成「解锁×115」。
     *         115 次**一次都没真发出去**（每一条都有「未执行」台账），但判定层不该这么判。
     *
     * ⇒ autoAction 进入时清零；只有「车本来就是解锁状态」那一支置真；
     *   判定层读到它就把冷启动/归位证据当场作废（同 3.24.43 对「媒体蓝牙刚断开」的处理）。
     */
    @Volatile private var lastSkipUnlocked: Boolean = false

    /**
     * ★★★ 3.24.54（用户 2026-11-19）：「你感觉解锁成 ×19 合适吗？解锁要这么高的频率吗？
     *   蓝牙信号本来就波动大。你这样搞，车辆一直执行解锁命令，车辆的寿命使用情况你考虑过没？」
     *
     *   **他说得对，我上一版只修了"怎么画"，没修"为什么会发生"。** 波形好看不等于车没挨 19 脚。
     *
     *   这里加的是**最终闸门**，与判定逻辑彻底解耦：只要上游把同方向的自动动作判出来，
     *   不管它是阈值抖动、补偿串味、状态归位还是别的什么把戏，GAP 之内只允许真的下发一次。
     *   判得再错，车门电机也只挨一下 —— 这是"宁可少解一次，也不连解十九次"的取舍，
     *   和 3.21.82「媒体断开闸」同一性质：拿"可能晚一点"换"绝不狂解"。
     *
     *   只管**自动**（走近 / 离开）。微动、磁力、手势是用户当场主动做的，一律不拦。
     *   时间戳只在**真的动过**（Inner 返回 true）时才记 —— 被车内判定 / 静默期 / 媒体抑制
     *   挡回去的那些，不占窗口，免得"该解的时候被自己的限流挡住"。
     */
    private fun autoAction(action: String, fromMicro: Boolean = false, fromMag: Boolean = false, fromGesture: Boolean = false): Boolean {
        /* ★ 3.26.97（QL-20261127-011）：每次重新判定「这次 false 是不是熄火闸造成的」，
           避免上一轮的值串到别的闸（限流 / 跳变冷却 / 车况门控）头上。 */
        lockBlockedByEngine = false
        val autoPath = !fromMicro && !fromMag && !fromGesture
        if (!autoPath) {
            return autoActionInner(action, fromMicro, fromMag, fromGesture)
        }
        val unlock = action == "unlock"
        val now = System.currentTimeMillis()
        lastSkipUnlocked = false      // ★ 3.24.60：每轮重置，只有「车本来就是解锁」那一支会置真
        /* ★★★ 3.26.90：**信号单帧跳变的冷却期**（见 [RAW_JUMP_DB]）。
           与下面「锁后冷静期」同一个物理前提：人不可能在几秒内把距离改变几十倍，
           所以这种台阶只能是假读数（功率档 / PHY 切换、校准表切换、强干扰）。
           冷却期内自动锁 / 自动解锁都不判；人为动作（微动 / 磁力 / 手势）在上面
           `!autoPath` 分支就返回了，永远不经过这里。 */
        if (rawJumpHoldUntil > 0L && now < rawJumpHoldUntil) {
            val sec = ((rawJumpHoldUntil - now) / 1000L).coerceAtLeast(1L)
            val mag = abs(rawJumpTo - rawJumpFrom)
            log("自动${if (unlock) "解锁" else "锁车"} → 已抑制：信号刚发生 ${mag}dB 单帧跳变" +
                "（$rawJumpFrom → $rawJumpTo），冷却还剩 ${sec}s（人为动作不受影响）")
            if (unlock) {
                noteUnlockBlocked("信号跳变冷却")
                /* 冷却到期后重新判一次：人要是真走到车边了，那时补发；
                   假高点到那时早已回落，补判自然不成立（见 [unlockRetryAt] 的 judged 检查）。 */
                unlockRetryAt = maxOf(unlockRetryAt, rawJumpHoldUntil)
            }
            logAutoSkipped(action, "jump",
                "信号 ${mag}dB 单帧跳变，冷却 ${RAW_JUMP_HOLD_MS / 1000}s（防假高点 / 假跌落）", fromMicro)
            return false
        }
        /* ★★★ 3.24.55（用户 diag-20261120-100735「走远了，锁车又解锁」）：
           **锁车后的冷静期 —— 这段时间里"走近"只能是假信号。**

           现场（10:05）：
             · 10:05:39 -74 判远离 → 熄火 + 锁车，10:05:43 0x3D 确认达成；
             · 10:05:43 屏幕点亮 + 车机换广播地址，
               连接 RSSI 从 -83 一步蹦到 -58，而**同一时刻广播采样还是 -85**；
             · 10:05:46 净化 -59 上穿 -60 ⇒ 解锁（锁车后 **7 秒**）；
             · 10:05:50 真实值掉回 -91 —— 人根本没回来，就是一个 4 秒的假高点。

           人刚走远、车刚锁上，"又走近"在物理上至少也要十几秒；7 秒就上穿一定是信号作怪。
           所以自动锁车后 20 秒内，自动解锁一律不判（手动微动 / 桌面 / 语音不受影响，
           真有人回来按门把手照样开）。与 [AUTO_LOCK_MIN_GAP_MS] 同值，双向对称。
         */
        if (unlock && lastAutoLockAt > 0L && now - lastAutoLockAt < AUTO_UNLOCK_AFTER_LOCK_MS) {
            val sec = ((now - lastAutoLockAt) / 1000L).coerceAtLeast(0L)
            /* ★ 3.24.78：挡下 ≠ 作废 —— 记下到期时刻，到点人还在车边就补发（见 [unlockRetryAt]）。 */
            unlockRetryAt = lastAutoLockAt + AUTO_UNLOCK_AFTER_LOCK_MS
            noteUnlockBlocked("锁后冷静期")
            log("自动解锁 → 已抑制：距上次自动锁车仅 ${sec}s" +
                "（锁后冷静期 ${AUTO_UNLOCK_AFTER_LOCK_MS / 1000}s，防锁车瞬间的信号假高点）" +
                " → 已排 ${(unlockRetryAt - now) / 1000}s 后补判（人还在车边才补）")
            logAutoSkipped(action, "after_lock",
                "距上次自动锁车仅 ${sec}s —— 锁后冷静期 ${AUTO_UNLOCK_AFTER_LOCK_MS / 1000}s（防信号假高点）", fromMicro)
            return false
        }
        val lastAt = if (unlock) lastAutoUnlockAt else lastAutoLockAt
        val gapMs = if (unlock) AUTO_UNLOCK_MIN_GAP_MS else AUTO_LOCK_MIN_GAP_MS
        if (lastAt > 0L && now - lastAt < gapMs) {
            val sec = ((now - lastAt) / 1000L).coerceAtLeast(0L)
            val dir = if (unlock) "解锁" else "锁车"
            log("自动${dir} → 已抑制：距上次自动${dir}仅 ${sec}s（硬限流 ${gapMs / 1000}s，" +
                "保护车门电机，防阈值抖动连发）")
            if (unlock) noteUnlockBlocked("解锁限流")
            logAutoSkipped(action, "rate",
                "距上次自动${dir}仅 ${sec}s —— 硬限流 ${gapMs / 1000}s（车门电机保护）", fromMicro)
            return false
        }
        val ok = autoActionInner(action, fromMicro, fromMag, fromGesture)
        if (ok) {
            if (unlock) {
                lastAutoUnlockAt = System.currentTimeMillis()
                unlockRetryAt = 0L        // ★ 3.24.78：解开了，补判意图自然作废
            } else {
                lastAutoLockAt = System.currentTimeMillis()
                unlockRetryAt = 0L        // ★ 3.24.78：新一轮锁车，旧的补判意图一律作废
                unlockBlockAt = 0L        // ★ 3.24.79：延迟说明也作废，别把上一轮的账记到这一轮
                unlockBlockReason = ""
            }
        }
        return ok
    }

    /** ★ 3.24.79：记「本次自动解锁第一次被时间型闸挡下」——只记第一次，见 [unlockBlockAt]。 */
    private fun noteUnlockBlocked(reason: String) {
        if (unlockBlockAt <= 0L) {
            unlockBlockAt = System.currentTimeMillis()
            unlockBlockReason = reason
        }
    }

    /** 自动动作的真实实现（限流见 [autoAction]）。 */
    private fun autoActionInner(action: String, fromMicro: Boolean = false, fromMag: Boolean = false, fromGesture: Boolean = false): Boolean {
        // ★★★ 3.24.36（用户）：纯云端指令 —— 自动解锁/锁车本轮是否不碰蓝牙。
        //   总开关 || 各自单独开关（见 BleRuntime.PURE_CLOUD_* 注释）。磁力手势也放行。
        /* ★★★ 3.26.16（用户「微动……发蓝牙的。不走云端通道」）：
           **微动不受「纯云端指令」开关影响** —— 它是用户手按门把手的显式动作，
           本来就该走蓝牙；再被这个"不碰蓝牙"的开关一把推去云端，等于违背指令。 */
        val pureCloudAuto = if (fromMicro) false else if (action == "unlock")
            com.qinl.car.pub.wui.BleRuntime.autoUnlockCloudOnly(this)
        else com.qinl.car.pub.wui.BleRuntime.autoLockCloudOnly(this)
        if (fromMag && !pureCloudAuto) {
            var live = false
            try { live = BleDirectSession.isLive() } catch (swE: Throwable) { AppLog.swallow("ble.scan:9423", swE) }
            if (!live) {
                log("磁力${if (action == "unlock") "解锁" else "上锁"} → 放弃：蓝牙未直连（只允许蓝牙，不走云端）")
                logAutoSkipped(action, "mag_nolink",
                    "磁力触发但蓝牙未直连 —— 只走蓝牙，不回落云端", fromMicro)
                return false
            }
        }
        /* ★★★ 3.22.28（用户 2026-11-12）：「如果用户 从车外进到车内 就取消临时下车」。
         *
         * 放在**函数第一行**：只要解锁方向被判定出来，就说明人已经回到车边，
         * 临停「人还要回来」的前提结束了。3.22.25/26 原来挂在下游「解锁意向确立」处，
         * 结果被静默期 / 车内判定 / 媒体蓝牙 / 链接刚断 这些**前面的** return 全部漏掉 ——
         * 人明明坐进车里了，临停还在，锁车一直不执行。 */
        if (action == "unlock") {
            try {
                if (com.qinl.car.pub.InCarProbe.cancelTempAway(
                        if (fromMicro) "已上车（微动解锁命中）" else "已上车（自动解锁命中）")) {
                    log("临时下车 → 已取消：解锁判定命中，人已回到车边")
                }
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:9443", swE) }
        }

        // ★★★ 3.15.44（方案 B）：服务刚重建的静默期内**不执行自动控车**。
        //   状态机此时已把 currentState 收敛到正确档位（见调用点），静默期过后不会补发，
        //   所以这一刀只吃掉「重建瞬间的误触发」，不影响真正的走近/离开事件。
        val silentLeft = rebuildSilentUntil - System.currentTimeMillis()
        /* ★★★ 3.26.18（用户「微动……直接发送优先级最高」）：**微动不吃重建静默期。**
           静默期是给「自动走近/离开」喂稳状态机用的；微动是人手按门把手的显式动作，
           抓到就该发 —— 被这条 5 秒的闸吞掉，用户看到的是"按了没反应"。 */
        if (silentLeft > 0L && !fromMicro) {
            log("自动${if (action == "unlock") "解锁" else "锁车"} → 已抑制：服务刚重建，" +
                "静默期剩余 ${(silentLeft + 999) / 1000}s（方案 B）")
            if (action == "unlock") noteUnlockBlocked("服务重建静默")
            // ★ 3.16.14：被挡也要进控车台账（用户「被挡的应该有显示」）
            logAutoSkipped(action, "silent",
                "服务刚重建，静默期剩余 ${(silentLeft + 999) / 1000}s（先喂稳状态机，故本次不执行）", fromMicro)
            return false
        }
        val isUnlock = action == "unlock"

        // ★ 3.20.22：锁车方向一律撤防「拉门上电」—— 车都锁了，再拉门不该点火
        //   ★★★ 3.24.05：原来的 rememberLockRssi()（趋势解锁的「动态地板」基线）已随该通道删除。
        if (!isUnlock) {
            try { DoorStartWatcher.disarm("自动锁车") } catch (swE: Throwable) { AppLog.swallow("ble.scan:9467", swE) }
        }

        /* ★★★ 3.22.18（用户 2026-11-12）「车内抑制自动功能」：车内判定**测试探针**的抑制口。
         *
         *   与下面 3.16.12 的「车机蓝牙抑制」是**两套独立判据**，谁命中谁拦，互不覆盖：
         *     · 旧路（MediaBtProbe）= 手机连着绑定的车机蓝牙
         *     · 新路（InCarProbe）  = 信标 RSSI 手填阈值判定（总开关默认关）
         *
         *   为什么新开一条而不是改旧判据：这套东西还在**测试阶段**，阈值靠用户手填，
         *   误判成本是"该解锁不解锁"。所以它必须能被一个总开关整体关掉，
         *   而且不参与、不影响任何既有判据。总开关关 ⇒ suppressUnlockNow() 恒 false。
         *
         *   ⚠ 解锁方向**不吃**临时下车（[com.qinl.car.pub.InCarProbe.suppressUnlockNow] 只看车内判定）——
         *     人回到车边就该解，这条和 3.16.14 的结论一致。
         */
        /* ★★★ 3.24.46（用户 2026-11-19「现在人在车里面，熄火了，媒体蓝牙不拦截了，
           会不会出现信号出现在解锁线上方导致解锁启动？」）：

           **会，而且是必现的，所以这里补一刀：车没锁就不做自动解锁。**

           为什么必现：人在车里熄火 ⇒ 车机蓝牙断 ⇒ 「临时下车 / 媒体抑制」两条
           以「蓝牙连着」为前提的车内判据同时失效 ⇒ 停采解除 ⇒ 采集恢复 ⇒
           `frameAfterGap` 登记 ⇒ `resumeFirstHit`（3.24.16 采集恢复直通）在
           连续 3 帧 ≥ 解锁阈值后直接判「走近」—— 而人在车里，手机就在车机旁边，
           信号恒在解锁线上方。接着 [DoorStartWatcher.arm] 布防，一拉门就上电启动。

           为什么「车锁状态」是这里唯一还能用的事实：
             · 人在车里熄火 ⇒ 车是**解锁**状态（刚停车，四门未锁）；
             · 人从外面走近 ⇒ 车是**锁着**的。
           它不依赖蓝牙，也不随时间衰减，正好补上「蓝牙断了以后所有车内判据全失效」这个洞。

           ⚠ 判定要联合两源，单看车况帧会误伤：
             · 0x3D 的锁位帧只在车机通电/有事时才推，熄火下车后可能一直停在「未锁」，
               直接拿来拦，就会变成「锁好车走开、回来解不开」。这是用户最不能接受的。
             · 所以「**锁车之后没再解锁过**」（`lastLockOkAt > lastUnlockOkAt`）
               这一条已知事实要能覆盖车况：刚锁过车 ⇒ 车一定是锁着的。
             · ★ 3.24.46：另外只认**新鲜**的「未锁」证据（[UNLOCKED_EVIDENCE_MS] /
               `MicroSwitchGate.lockedFreshNow`）—— 锁位三路里有两路是「上一次知道的状态」，
               可能停在「用钥匙锁车之前那次未锁」，陈旧值一律不算。
           ⚠ 锁状态读不到 / 不够新鲜（null）⇒ **放行**（宁可少拦一次，也不能让真走近解不开）。
           ⚠ 微动 / 磁力手势不吃这条：那是用户显式动作。 */
        if (isUnlock && !fromMicro && !fromGesture) {
            /* ★ 3.24.46：**只认「新鲜」的未锁证据**（[MicroSwitchGate.lockedFreshNow]）。
               原来用 lockedNow()，它还会吃「上一次知道的状态」（lockedMemo / stableLocked）——
               那可能是「用钥匙锁车之前那次未锁」，拿它拦就成了「锁好车回来解不开」。 */
            val locked = try { com.qinl.car.pub.MicroSwitchGate.lockedFreshNow(UNLOCKED_EVIDENCE_MS) } catch (_: Throwable) { null }
            if (locked == false) {
                val lockAt = ActionFeedback.lastLockOkAt
                val unlockAt = ActionFeedback.lastUnlockOkAt
                val lockedByUs = lockAt > 0L && lockAt > unlockAt
                if (!lockedByUs) {
                    /* 顺手把「采集恢复直通」的证据清掉：人一直在车里，信号恒在解锁线上方，
                       不清的话这 60 秒窗口内每一帧都会重新判出走近、每帧刷一条日志。 */
                    resumeHitStreak = 0
                    lastResumeHitAt = 0L   // ★ 3.26.143：连续性基准跟着一起清，别留跨恢复的旧时刻
                    collectResumeAt = 0L
                    resumeFromMediaLost = false
                    lastSkipUnlocked = true      // ★ 3.24.60：状态性闸，判定层读到就要作废证据
                    log("自动解锁 → 已抑制：车现在是解锁状态（人在车里 / 本来就没锁）→ " +
                        "自动解锁是多余动作，且会带出「拉门上电」布防 → 不执行")
                    logAutoSkipped(action, "unlocked",
                        "车本来就是解锁状态 —— 不需要自动解锁，也不布防拉门", fromMicro)
                    return false
                }
            }
        }

        /* ★★★ 3.26.18（用户「微动……直接发送优先级最高」）：**微动不吃车内判定。**
           人在车外按门把手时，手机若还连着车机音频，[InCarProbe] 有概率判成"在车内"
           ⇒ 按了把手一点反应都没有。微动是显式动作，不再让这条软判据拦。 */
        if (isUnlock && !fromGesture && !fromMicro && com.qinl.car.pub.InCarProbe.suppressUnlockNow()) {
            val why = com.qinl.car.pub.InCarProbe.inCarWhy().ifEmpty { "车内判定命中" }
            log(if (fromMicro) "微动解锁 → 已抑制：$why（不补解锁）"
                else "自动解锁 → 已抑制：$why（不自动解锁）")
            logAutoSkipped(action, "incar",
                "$why —— 判定在车内，不自动解锁", fromMicro)
            return false
        }

        /* ★ 3.26.70：媒体蓝牙抑制（解锁方向）整条删除。
           「人跟车在一起就别自动解锁」现在只由信标/磁力车内外判定（见上一闸）表达，
           不再依赖 A2DP/HFP 连接态 —— 车况帧标定比媒体链路稳定。 */

        /* ★★★ 3.22.18：锁车方向的**车内判定**抑制口（与上面解锁那条对称）。
         *
         *   两个来源任一命中就拦：
         *     ① 判在车内（信标 / 磁力）—— 人跟车在一起，此时判"走远"多半是信号衰减误判
         *     ② **临时下车**窗口内（磁力突变累计 N 次自动进入，或界面手动开）——
         *        用户原话「临时下车 3次磁力变化开启 时长自定义分钟」，语义就是
         *        "我下了车但车还在原地、人还要回来"，这段时间绝不自动锁车。
         *
         *   ⚠ 只拦这个方向；解锁方向由上面那条独立处理，临时下车**不拦解锁**。
         */
        if (!isUnlock && !fromGesture && com.qinl.car.pub.InCarProbe.suppressLockNow()) {
            val why = when {
                com.qinl.car.pub.InCarProbe.inCarNow() ->
                    com.qinl.car.pub.InCarProbe.inCarWhy().ifEmpty { "车内判定命中" }
                else -> "临时下车窗口内（碰磁铁触发）"
            }
            log("自动锁车 → 已抑制：$why（不自动锁车）")
            logAutoSkipped(action, "incar", "$why —— 不自动锁车", fromMicro)
            return false
        }

        /* ★★★ 3.24.88（用户 2026-11-21「媒体抑制上面增加一个 车辆启动状态拦截自动锁车的选项
           车辆熄火取消拦截」）：

           **车还着着就不自动锁车。** 车一熄火，这颗开关自动失效、回到正常判定 ——
           不需要用户回来手动关。

           为什么单独一颗开关而不是并进「车内外拦截」：
             车内外拦截判的是「人在不在车里」，这里判的是「车还在不在运转」，
             两个事实可以同时不成立（人下车了、但车没熄火等人 / 空调还开着）。
           为什么只认新鲜车况（四源 15 秒窗；0x3D 快照 90 秒内）：
             [BleDirectSession.latestBriefJson] 在直连断开后还留着最后一份快照。
             拿几分钟前的「未熄火」去拦锁车，人真走远了车就永远锁不上 ——
             误锁只是麻烦，锁不上是事故。
           ⚠ 只拦**自动锁车**：微动（fromMicro）、磁力手势（fromGesture）、
             手动控车（卡片 / 小爱 / 主界面）一律不受影响。 */
        if (!isUnlock && !fromMicro && !fromGesture) {
            val guardOn = try {
                com.qinl.car.pub.wui.BleRuntime.engineGuardLock(this)
            } catch (_: Throwable) { false }
            if (guardOn) {
                val running = try {
                    com.qinl.car.pub.wui.BleRuntime.engineRunningNow()
                } catch (_: Throwable) { null }
                if (running == true) {
                    /* ★★★ 3.26.107（用户 2026-11-28「用户联动里面选熄火，不影响启动拦截
                       选项啊 —— 启动拦截开启后不应该拦截锁车指令吗？」）：

                       **联动里勾没勾熄火，跟这颗闸无关。车着着就拦，勾了熄火也拦。**

                       3.26.99 曾在这里按 lockSteps() 含 off / ac_off 整条放行，今天的
                       结论是错的，回退：
                         · 这颗闸防的正是「车没熄火、人走开几步」——典型场景是车里有人
                           吹空调。放行等于让联动关掉空调再把车锁上，恰好是用户开这颗闸
                           要避免的事；
                         · 「熄火候选」发的是关空调（0x08），多数车不会真熄火 ——
                           放行之后车还着着就锁了，闸等于没开；
                         · 两个设置冲突时安全闸必须赢。要「走远自动熄火并锁车」，
                           先关掉这颗开关，而不是让联动把闸旁路掉。

                       日志把「为什么没熄火」写明白，免得下一单又变成「为什么不熄火」。 */
                    val offWanted = try {
                        CredentialManager.lockSteps().any { it == "off" || it == "ac_off" }
                    } catch (_: Throwable) { false }
                    /* 判据来源如实写：四源说启动 → 带 powerWhy（如 `0x23=3`）；
                       四源判不出、是 0x3D 快照兜底 → 写「0x3D 快照」。
                       不能无条件读 powerWhy —— 它可能是上一轮「都没有新鲜帧」的残留文案。 */
                    val why = try {
                        if (com.qinl.car.pub.CarStateGate.poweredFresh() == true)
                            com.qinl.car.pub.CarStateGate.powerWhy else "0x3D 快照"
                    } catch (_: Throwable) { "" }
                    log("自动锁车 → 已抑制：车辆处于启动状态" +
                        (if (why.isBlank()) "" else "（$why）") +
                        (if (offWanted) "；联动里的熄火本次也不执行（要自动熄火请先关掉这颗开关）" else "") +
                        "（熄火后自动恢复）→ 本次不执行")
                    logAutoSkipped(action, "engineon",
                        "「车辆启动状态拦截自动锁车」已开，车未熄火 —— 不自动锁车")
                    /* ★ 3.26.97（QL-20261127-011）：让判定层知道「这次是该重判的挡下」，
                       而不是「已经被消费掉的远离」—— 见 [lockRetryAt]。 */
                    lockBlockedByEngine = true
                    return false
                }
                /* ★ 3.26.61（QL-20261125-007）：**判不出也要留一行**。
                   上一单的死法就是「闸在、判据恒 null、日志全静默」—— 用户只能说
                   "抑制没起作用"，而我们分不清是开关没勾、还是车况读不到。
                   现在两种情形在日志里各有一行，下一份诊断包能直接定责。 */
                if (running == null) {
                    val why = try { com.qinl.car.pub.CarStateGate.powerWhy } catch (_: Throwable) { "" }
                    log("自动锁车：启动状态拦截已开，但此刻读不到启动状态（" +
                        (if (why.isBlank()) "0x23/0x36/0x32/0x3D 均无新鲜帧" else why) +
                        "）→ 判不出不拦，照常锁车")
                }
            }
        }

        /* ★ 3.26.70：媒体抑制·上锁（= 临时下车）整条删除。
           「人还在车边 / 车没熄火，就别自动锁车」改由蓝牙车况（0x23 电源·门位）与信标判定承担，
           不再依赖车机音频连接态（A2DP/HFP 熄火后常挂着不掉，反而不准）。 */

        /* ★★★ 3.21.82（用户 2026-11-09 定案）：
           「如果是**媒体蓝牙断开拉起的采集**，**10 秒内的解锁和启动不生效**就好了呀」。

           为什么这条比任何信号判据都硬：车机一熄火 / 一下电，A2DP 立刻断 ——
           这个广播就是「人正在下车」的物理事实，不需要猜 RSSI。
           而人下车那一两秒，手机从车厢里出来，连接重建 + 车机功率变化会让读数
           出现 10dB 级的台阶（现场：-75 → -63，跨步 12dB），任何"平滑上穿"
           都会把它当成走近 ⇒ 自动解锁 ⇒ 顺手布防「拉门上电」⇒ 用户拉门下车
           ⇒ 命中「左前门 关→开」⇒ 发一次启动。用户体感就是"熄火下车开个门，车又着了"。

           只挡**自动解锁**（手动解锁照常，那是用户明确意图）；
           布防那边另有一道独立闸（DoorStartWatcher.arm），手动解锁也不会带出启动。

           ★★★ 3.24.44/45（用户 2026-11-19 21:11:16 现场）：
           **判据改成因果，且不再加任何时间窗口**（用户「不要再加时间窗口了。
           APP 都锁车熄火了，你为什么还要临时下车呢？」）。

           现场：熄火锁车 110 秒后人走到车边，闸却报「9.8 秒前刚断开」——
           熄火后车机蓝牙不可能再连回来（用户「熄火车机蓝牙会掉啊，怎么可能会连接呀？」），
           所以那 9.8 秒只能是 ACL_DISCONNECTED 广播被系统排队几十秒才投递。
           ⇒ 见 [MediaBtProbe.mediaLostMuteActive]：**断开记到的时刻晚于锁车成功 ⇒ 不算下车**
             （熄火下车的因果顺序必然是「熄火 → 蓝牙断 → 人下车 → 锁车」）。
             这就是「都锁车熄火了，就不该再有临时下车」。 */
        /* ★★★ 3.26.19（`_fz2124` 实证）：**微动不吃「媒体蓝牙刚断开」这道闸。**
           21:22:15 方案① 抓到微动，0ms 就发起了蓝牙解锁，却被这一闸挡死：
           「媒体蓝牙 3295ms 前刚断开（人正在下车，10s 内不自动解锁）」。
           而这道闸成立的原因恰恰是**你按了门把手** —— 车被唤醒、A2DP 掉线，
           于是每一次真实按压都会在按压那一刻触发它。等于微动永远解不开。
           微动是显式动作，不吃这条。 */
        /* ★ 3.26.70：原「媒体蓝牙刚断开 10 秒内不自动解锁」闸随媒体链路删除。
           「人正在下车 ⇔ 不该解锁」这条语义改由车况帧承担：
           熄火/电源 OFF 时 CarStateGate 的加锁前置与信标车内判定会拦；微动是显式动作，本就不受此闸约束。 */

        /* ★★★ 3.20.22（用户 2026-10-25 定案）：**解锁意向一确立就布防「拉门上电」。**
           放在媒体蓝牙抑制之后 —— 被抑制说明手机正连着车机媒体蓝牙（人在车里），
           本来就不需要「拉门」这个动作。布防本身不改任何控车行为，只是开一个监听窗，
           窗内从 0x3D 帧里等「左前门 关→开」，命中才发用户选的那条指令。
           ★ 3.26.119（用户 2026-12-04）：3.26.117 删掉这条是错的，已恢复 ——
           走近解锁是主线功能，解锁后拉主驾门上电必须跟着回来。 */
        if (isUnlock) {
            try { DoorStartWatcher.arm(this, "自动解锁") } catch (swE: Throwable) { AppLog.swallow("ble.scan:9690", swE) }
        }

        // ★★★ 3.15.108（车内误锁实锤 09:32:45）：**自动锁车最小间隔**（prefs，跨重启/跨实例）。
        //   现场：一次误锁链（熄火+关车窗+锁车）完成后的同一秒又触发第二次 ——
        //   判定循环同状态重复触发 / START_STICKY 与看门狗两个实例各判一次。
        //   只作用于锁车（熄火/关车窗不可逆，绝不允许连做）；
        //   解锁是安全方向，一个字不加（走近该多快解锁还是多快）。
        if (!isUnlock && !fromGesture && LOCK_COOLDOWN_MS > 0L) {
            val coolLast = try { statePrefs.getLong(KEY_LAST_AUTO_LOCK_AT, 0L) } catch (_: Throwable) { 0L }
            if (coolLast > 0L) {
                val left = LOCK_COOLDOWN_MS - (System.currentTimeMillis() - coolLast)
                if (left > 0L) {
                    log("自动锁车 → 已抑制：距上次成功锁车不足 ${LOCK_COOLDOWN_MS / 1000}s" +
                        "（还剩 ${(left + 999) / 1000}s）—— 防重复控车 / 双实例补刀")
                    // ★ 3.16.14：被挡也要进控车台账
                    logAutoSkipped(action, "lockcool",
                        "距上次成功锁车不足 ${LOCK_COOLDOWN_MS / 1000}s（还剩 ${(left + 999) / 1000}s）—— 防重复控车", fromMicro)
                    return false
                }
            }
        }

        // 动作链互斥 + 最新意向覆盖（保留：防止重复/并发控车）
        val prevDir = activeActionDir
        if (prevDir.isNotEmpty() && prevDir != action) {
            log("动作链转向：$prevDir → $action，取消上一条未完成的链")
            try { activeActionJob?.cancel() } catch (swE: Throwable) { AppLog.swallow("ble.scan:9717", swE) }
            activeActionJob = null
            lastCloudActionAt = 0L               // 反方向是「最新意向」，旧冷却不再适用
            lastReportedStateClear()             // 让新方向不被「状态未变」挡下
        } else if (prevDir == action && activeActionJob?.isActive == true) {
            log("动作链已在执行（$action），本次跳过以免重复控车")
            if (action == "unlock") noteUnlockBlocked("上一动作未完成")
            // ★ 3.16.14：被挡也要进控车台账（同因 60s 去重，不会刷屏）
            logAutoSkipped(action, "busy", "同类动作链还在执行中，本次跳过以免重复控车", fromMicro)
            return false
        }
        activeActionDir = action

        /* ★★★ 3.24.30（模拟器 22 场景实测 E1 定案）：这里原来就打 6 秒微动静默
           （noteSelfCommand），但后面还有车况门控 / 锁车复判 / 开关闸 —— 被**任何一道拦下**
           的轮次指令根本没发出去，6 秒静默却照样生效 ⇒ 这 6 秒里用户真拉把手，
           微动解锁被"防自触"吞掉（模拟器 E1 实锤：开关关走近被拦，2 秒后拉门微动无反应）。
           ⇒ 静默改到**指令真正发出**的三处打：
             ① 自动链蓝牙帧发出（本文件「发出即成功」记账处）；
             ② 自动链云端兜底发送（reportGate）；
             ③ CarActionRunner.execute 过完门控、确定要发（手动/卡片/锁屏/云端兜底共用）。
           被闸拦下的轮次不再误伤真拉门。 */

        val job = CoroutineScope(Dispatchers.IO).launch {
            val t0 = System.currentTimeMillis()
            // ★ 3.21.15：微动触发的解锁在台账里必须写清来源，不能再混成「自动·走近」。
            val trig = if (fromMag) "磁力·触发"
                       else if (fromMicro) "微动·把手"
                       else if (isUnlock) "自动·走近" else "自动·离开"
            /* ★★★ 3.23.53：自动动作是"人在车外"的强锚点 —— 走近才解锁、走远才锁车，
               两者都只可能从车外发起。磁力/微动/界面发起的动作**不在这里**（可能发生在车内）。 */
            try { com.qinl.car.pub.CabinPresence.noteAutoAction(action, trig) } catch (swE: Throwable) { AppLog.swallow("ble.scan:9748", swE) }
            val phoneSt = CmdLogStore.phoneState(this@BleScanService)

            /* ★★★ 3.21.17（用户 2026-11-04 指令「取消锁车前的车速判定」）：
             *   这里原来有一段「自动锁车前先现拉一次云端车速」——**整段删除**。
             *   车速判据对锁车已彻底失效（见 CarStateGate.gate 的 `action != "lock"`），
             *   再去拉这一发只会白等最多 8 秒、白打一次云触发，然后把结果丢掉。
             *   解锁方向本来就不拉。
             */

            // ★★★ 3.15.29（用户 2026-10-10）：**自动控车同样过车况门控** ——
            //   目标状态已达成则跳过；判不出（缓存过期/没有）→ 默认执行。判据与手动路径**同源**（CarStateGate）。
            //   ★ 3.21.17：锁车不再受车速判据约束；解锁等其它动作仍然「运行中一律不执行」。
            when (val g = try { CarStateGate.gate(action) } catch (_: Throwable) { null }) {
                is CarStateGate.Decision.Block -> {
                    // ★★★ 3.16.82（用户 2026-10-22「B：被拦时现拉一次车况」）：
                    //   门控里的「后备箱开着」读的是**独立长记忆**（默认 15 分钟窗），
                    //   只由车况刷新更新 ⇒「开完箱→关好→走人」常常仍被拦，用户体感就是「延时」。
                    //   这里在**真被后备箱挡住时**现拉一次车况：新读数说已关 ⇒ 立刻放行继续锁车。
                    //   · 拉不到（无网/无扫码会话）⇒ 维持拦截（宁可少锁一次，也不把开着箱的车锁了）
                    //   · 只为后备箱这一条拉，其它拦截理由（运行中/已达成）不浪费云请求
                    val why = g.why
                    /* ★★★ 3.24.75（用户 2026-11-21，推翻 3.21.16 的「当场干等 10 分钟」）：
                       「后备箱 门态锁车逻辑不能删 拦截的控制日志要显示 警告正常发
                         这个被拦截一次后 做布防 3分钟 每次 dk钥匙用0x3d 老钥匙用云端
                         检测到门关或者后备箱关后10秒处于上锁线下方就补发锁车」

                       旧行为：拦下 → 主链停在原地每 2 秒看一次，最多等 10 分钟。
                       这 10 分钟里**台账没有拦截记录、告警也没发** —— 用户已经走远，
                       App 一声不吭，只在日志里留一句"取消"。

                       新行为拆成两件事，互不阻塞：
                         · 拦截/告警**立即**落（下面的 blocked 分支一行没改）；
                         · 补锁交给后台布防 [armLockGuard]：3 分钟 × 10 秒一轮，
                           门/箱关好 + 再等 10 秒仍在上锁线下方 → 补发一次锁车。 */
                    if (!isUnlock && (why.contains("后备箱") || why.contains("车门未关好"))) {
                        if (System.currentTimeMillis() > lockGuardRetryUntil) armLockGuard()
                        else log("锁车布防：本次是布防补发又被门态拦下 → 不再重复布防（防递归）")
                    }
                    /* ── 拦截立即成立（3.24.75：不再当场干等）── */
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 已阻止：$why")
                    /* ★★★ 3.21.88（用户 2026-11-10「拦截的指令不发送提示音」）：
                       走 blocked()，只发通知 + 落台账，**不播失败音**。门控拦下 = 压根没发指令，
                       不是执行失败；自动控车被拦时人往往已经离开车，这一声只有惊吓没有信息。
                       ⚠ 下面 AlarmCenter 那条**不受影响** —— 那是"车门/后备箱没关好、人已走远"的
                         主动告警，走独立铃声通道，属于必须让用户知道的场景，保留。 */
                    ActionFeedback.blocked(this@BleScanService, action, "车况门控", why)
                    /* ★★★ 客户需求（2026-10-29）「报警要通知栏 + 首页警示」：
                       自动锁车因为**门/箱没关好**没做成 —— 人已经走远、看不见车，
                       这种情况必须主动告知，否则用户以为车锁上了就走了。
                       ⚠ 「车辆运行中」被拦**不报警**：那多半是人还在车上（或刚上车），
                         报警只会变成噪音；而且"运行中不控车"本身就是设计行为。
                       ⚠ 报警只陈述**已确认的事实**（门确实开着），不猜"可能锁失败"——
                         3.15.17 那版锁车告警就是被误报投诉删掉的。
                       ★ 3.24.75：告警照发（「警告正常发」），同时上面已经布防 3 分钟，
                         门/箱关好后会自动补锁一次 —— 文案仍让用户知道现在没锁上。 */
                    if (!isUnlock && (why.contains("后备箱") || why.contains("车门未关好"))) {
                        try {
                            AlarmCenter.raise(
                                this@BleScanService,
                                AlarmCenter.alarmKeyLockBlocked,
                                "车没锁上：" + (if (why.contains("后备箱")) "后备箱还开着" else "车门没关好"),
                                "自动锁车已取消，已布防 3 分钟：关好" +
                                    (if (why.contains("后备箱")) "后备箱" else "车门") +
                                    "后若你已走远会自动补锁一次；也可在 App 首页点「锁车」补锁。"
                            )
                        } catch (_: Throwable) {
                        }
                    }
                    // ★ 3.16.14（用户「被挡的应该有显示」）：车况门控挡住 = 最典型的"被挡"，
                    //   过去只发通知、**控车台账里一行都没有**，用户完全看不到为什么没执行。
                    // ★ 3.24.75：门/箱拦锁车这一条**必须显示在控制日志里**（用户原话
                    //   「拦截的控制日志要显示」）—— visible=true 破 3.24.70 的"未执行不落台账"。
                    logAutoSkipped(action, "gate_block", "车况门控阻止：$why", fromMicro,
                        visible = !isUnlock && (why.contains("后备箱") || why.contains("车门未关好")))
                    return@launch
                }
                is CarStateGate.Decision.Done -> {
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 跳过：${g.why}")
                    // ★ 3.16.14：目标状态已达成 → 同样落一条"未执行"，别让用户以为没反应
                    logAutoSkipped(action, "gate_done", "目标状态已达成，无需动作：${g.why}", fromMicro)
                    return@launch
                }
                else -> {
                    /* ★★★ 3.26.122（工单「左前门开着走远，App 没提示也没锁」）：
                       **门位判不出 ≠ 门是关的。**

                       现场：蓝牙 33 秒没认证成功（doorBleAt=0）+ 云端 connectState=-1
                       （3.26.95 把门位整份清空）⇒ doorOpenFreshN()=null ⇒ 门控判「不知道」
                       ⇒ 默认放行 ⇒ 不进上面的 Block 分支 ⇒ 一次布防都没启动。
                       结果门开着、车没锁、App 一声不吭。

                       这里补的是「双源同时失效」这一档：锁车照发（和以前一样），
                       同时盲布防 3 分钟 —— 门真关好且人已走远才补发，不会乱锁。 */
                    val blind = !isUnlock &&
                        System.currentTimeMillis() > lockGuardRetryUntil &&
                        try { CarStateGate.doorStateUnknown() } catch (_: Throwable) { false }
                    if (blind) {
                        log("自动锁车 → 门位无任何可信读数（蓝牙无帧 / 云端离线）→ 照发锁车，" +
                            "并盲布防 ${LOCK_GUARD_MS / 1000}s 等门真的关好")
                        armLockGuard()
                    }
                }
            }
            /* ★★★ 3.26.52（diag-20261125-005947 实锤）：**实时锁位已锁 → 自动锁车跳过**。
               现场：00:56:01 微动直锁 → 00:56:05 车机 0x32 推「已上锁」→ 00:56:12
               「自动·离开」没吃实时锁位闸照发第二把 0x07（幂等但重复锁车动作）。
               为什么不用 gate() 里那条「已锁跳过」：那条 2026-10-17 被删 —— 当时判据是
               briefJson，会被 markLocal 写乐观值自证（第一把锁刚发出就把 locked=true
               写进 brief，真正需要补锁时反而被乐观值拦死）。现在的判据换成**干净的
               0x32 实时帧**（只由 onLockFrame 写入，不吃 markLocal），8 秒窗
               （DK 订阅 0x32 约 4s 一帧）：
                 · 0x32 明确说「已上锁」→ 跳过（车已是锁态，再发就是重复动作）；
                 · 判不出（老钥匙没 0x32 / 帧过期）→ 照旧执行，绝不拦。
               ⚠ 只拦推断类来源（自动·离开 / 布防补发）；磁力手势（fromGesture）是
               用户显式指令，不拦；微动直锁走 microDirectLock 不进本函数。 */
            if (!isUnlock && !fromGesture) {
                val rtLock = try { CarStateGate.lockedLiveFresh(8_000L) } catch (_: Throwable) { null }
                if (rtLock == true) {
                    log("自动锁车 → 跳过：实时帧锁位=已上锁（0x32 刚刚确认车已是锁态）")
                    logAutoSkipped(action, "rt_locked",
                        "实时帧（0x32）锁位=已上锁 —— 车已是锁态，跳过重复锁车", fromMicro)
                    return@launch
                }
            }
            // ★★★ 3.15.108（车内误锁第三道保险）：**锁车前复判判定信号**。
            //   持续确认（10s）保证触发时信号是持续低的，但「触发后人把手机从兜里掏出来」
            //   （信号数秒内回上）仍可能发生 —— 熄火/关窗是不可逆动作，发链前再看一眼：
            //   判定值已回到「离开阈值 + 2dB」以上 ⇒ 人在车边，整个链跳过。
            //   （解锁方向不加 —— 解锁是安全方向，宁可多解一次不可困人。）
            if (!isUnlock && !fromGesture) {
                /* ★ 3.20.62（3.20.80 修正）：这里的"离开阈值"必须与 evaluateProximity 的
                   exitThreshold 同源 —— 仅解锁模式下主判定循环对锁车方向**不补偿**（用基准离开阈值），
                   本复判也得用同一口径。原来这里无条件减去 PocketSense.offsetDb()，
                   导致仅解锁时：主循环按基准阈值判了锁车，本复判却拿"补偿后更低阈值"去比，
                   把刚判定的锁车误撤（现象＝开了仅解锁、锁车方向仍被补偿管着，开关形同虚设）。
                   ⚠ 默认（仅解锁关）仍必须补偿：揣兜走远信号天然低 10~15dB，不补偿会误撤合法锁车。 */
                val exitNow = exitThresholdNow()
                val j = lastJudged
                if (j != Int.MIN_VALUE && j > exitNow + 2) {
                    log("自动锁车 → 已中止：判定信号已回上 ${j}dBm（离开阈值 $exitNow）—— 人在车边，不发锁车链")
                    // ★ 3.16.14：被挡也要进控车台账
                    logAutoSkipped(action, "far_rebound",
                        "判定信号已回上 ${j}dBm（离开阈值 $exitNow）—— 人在车边，不发锁车链", fromMicro)
                    return@launch
                }
            }
            // 开关：走近解锁 / 离开锁车可单独关
            /* ★ 3.24.30：原来这里的「临时下车」闸（3.24.26 起）已**整体上移到布防闸之前**
               并与原「媒体抑制·上锁」闸合并（判据等价 + 位置前移 + 空调窗口径统一，
               完整理由见上方 3.24.30 注释块）。这里不再重复拦 —— 留注释防回退。 */
            // ★★★ 3.21.05：微动来源不受「走近自动解锁」开关约束（见 [autoAction] 的 fromMicro）
            // ★★★ 3.23.34：磁力手势（fromGesture）同理 —— 用户既然单独开了「磁力·解锁/上锁」，
            //   就不该再被「走近/走远自动」这两个**推断类**开关二次否决（diag-20261113-220330：
            //   每次碰磁铁都卡在这里，日志只有一行「走近自动解锁已关闭，跳过」）。
            if (isUnlock && !fromMicro && !fromGesture &&
                !com.qinl.car.pub.wui.BleRuntime.autoNear(this@BleScanService)
            ) {
                log("走近自动解锁已关闭，跳过")
                // ★ 3.16.14：被挡也要进控车台账
                logAutoSkipped(action, "sw_near", "「走近自动解锁」开关已关闭")
                return@launch
            }
            if (!isUnlock && !fromGesture &&
                !com.qinl.car.pub.wui.BleRuntime.autoFar(this@BleScanService)
            ) {
                log("离开自动锁车已关闭，跳过")
                // ★ 3.16.14：被挡也要进控车台账
                logAutoSkipped(action, "sw_far", "「离开自动锁车」开关已关闭")
                return@launch
            }

            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            val keyOk = try {
                // 老钥匙（账号+密码）可用即视为就绪 —— 自动解锁/锁车不再被 dk 门控挡住。
                com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(this@BleScanService).isKeyReady ||
                    com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()
            } catch (_: Throwable) { false }

            // ★★★ 3.14.132（用户 2026-10-05 定案）：**不再有任何仲裁 / 兜底判据** ——
            //   有钥匙就试蓝牙；蓝牙不可用或失败 → 直接走云端。删掉的判据包括：
            //   座椅占用闸门、媒体蓝牙仲裁、bleWorthTrying 三分支、媒体蓝牙闭环重发。
            //
            // ★★★ 3.15.92（纯广播模式）：旧判据「GATT 没连上 → 锁车直接云端」（3.14.181）与
            //   「GATT 连着但 RSSI ≤ -85 → 云端」（3.15.84）合并简化 —— 不再有连接态，
            //   "没连上"恒真会让所有自动锁车绕过蓝牙（纯蓝牙用户直接锁不上车），必须删。
            //   只保留信号维度：**锁车方向 && 广播 RSSI ≤ [BLE_USABLE_MIN](-85) && 云端可用
            //   → 跳过蓝牙直接云端**（弱信号下蓝牙建连+握手大概率白等超时，3.15.84 实测）。
            //   ⚠ 必须「云端可用」才跳过 —— 否则纯蓝牙用户（没配云端账号）会被这条判据锁不上车。
            //   ★★★ 3.22.21：判据统一换成 CloudRoute.ready()（账号 或 扫码会话，任一可用）。
            //   旧写法只读 `BYD_USERNAME.isNotBlank()`，两个毛病：
            //     ① 漏了扫码会话 ⇒ 扫码用户（唯一在用的通道）被当成"未配云端"，
            //        弱信号下不敢跳云端、硬去建连（必超时），这是延迟连接的一部分成因；
            //     ② 只要求用户名、不要求密码 ⇒ 有用户名没密码也判"云端可用"，
            //        跳过蓝牙后云端必抛 NotConfigured，两头全丢。
            val connRssi = lastRssi
            val bleTooWeak = connRssi in RSSI_VALID_MIN..BLE_USABLE_MIN
            val cloudReady = com.qinl.car.pub.cloud.CloudRoute.ready()
            /* ★★★ 3.23.45：跳过蓝牙之前，必须确认「云端**真的**能用」—— 凭据就绪 ≠ 有网。
               现场 diag-20261114-082739 铁证（08:25:04）：判锁时 RSSI -89 ⇒ bleTooWeak；
               扫码会话在 ⇒ cloudReady；于是跳过蓝牙直接走云端。结果云端回
               「手机当前没有可用网络」，锁车 ✗ / 熄火候选 ✗ / 关车窗 ✗ 三条全灭，
               车从头到尾没锁上。
               而同一份日志里 08:25:05 起 `直连=LIVE/新鲜` 一直保持，08:25:41 人走回来
               自动解锁 **5ms** 就把帧写出去了 —— 链路一直是好的，"信号弱"并不等于
               "蓝牙发不出去"。跳过蓝牙的唯一理由是「蓝牙大概率白等超时」，
               不能用「云端有凭据」来担保，得用「系统验证过能上网」。
               ⇒ 追加 NET_CAPABILITY_VALIDATED（Android 会真去探测能不能上网；
                 只连上 WiFi 但没外网时它是 false，正是本次现场）。
               拿不到能力/无网/未验证 ⇒ 一律**不跳**，照旧试蓝牙；
               蓝牙真失败后面还有云端兜底那条路，不会比以前更差。 */
            val netOk = netValidated()
            /* ★★★ 3.23.48（用户 2026-11-14 16:2x「为什么要走云端 蓝牙都是连接的，你为什么要走云端呢」）：
               **判据只看广播 RSSI，完全没看链路是否已经就绪** —— 这是错的。
               [BLE_USABLE_MIN]=-85 是 3.15.84 定的，当年前提是「蓝牙直控要等熄火帧+锁车帧
               各一次超时 = 白等 19.3s」，所以宁可直接云端。
               **但 3.20.18 已经把蓝牙改成「发出即成功」**：fire-and-forget、不等回执、
               不重试、不因回执超时改判，主链立即记账 —— 白等的代价早就没了，
               这条 -85 门槛却原样留在原地成了僵尸判据。
               `BleDirectSession.isLive()` = 已认证、可以直发控车帧（车机握手都过了），
               链路能发帧却因为"广播读数弱"判它无望，是拿一个间接指标否决一个直接事实。
               ⇒ 已认证(LIVE) 一律不跳云端，直接把帧写下去；
                 写完照样走 3.20.18 的云端复核，真没锁上还有补发兜底，不会比以前差。 */
            val bleLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
            val skipBleFar = !isUnlock && bleTooWeak && cloudReady && netOk && !bleLive
            if (!isUnlock && bleTooWeak && bleLive) {
                log("自动锁车：广播信号 $connRssi dBm 很弱，但**蓝牙已认证就绪(LIVE)**—— 不跳云端，直接写帧（3.23.48）")
            }
            if (!isUnlock && bleTooWeak && cloudReady && !netOk) {
                log("自动锁车：广播信号 $connRssi dBm 很弱，但云端**无可用网络**（只连了链路、未通过联网验证）—— 不跳蓝牙，照旧试蓝牙（避免两头全丢）")
            }
            if (!isUnlock && bleTooWeak && !cloudReady) {
                log("自动锁车：广播信号 $connRssi dBm 很弱、但云端不可用（无账号也无扫码会话）—— 仍试蓝牙（避免锁不上）")
            }

            // ★★★ 3.15.3（2026-10-09，用户「Ab」）：蓝牙失败**真因**要带到云端兜底的文案里。
            //   否则台账/通知只显示云端那句（如"还没填比亚迪账号 / 密码"），
            //   把蓝牙的真因（如"车机不认这把蓝牙钥匙"）盖掉 —— 用户看不出哪一环坏了。
            //   作用域必须盖到下面的 reportGate，所以在 if 之外声明。
            var bleFailWhy = ""
            // ★ 3.16.37：本次失败台账的时间戳（0 = 蓝牙那段没跑，没有台账可改判）
            // ★ 4-1（审查报告）：原实现 bleLogTs 声明后从未赋值恒 0 ⇒ 复核链全废：
            //   unlockAfterLock>logTs 护栏恒跳过（手动解锁后仍补发锁车）、minTime=0 吃旧快照、
            //   蓝牙证据查询恒 null。修 = 云端兜底入口时刻即复核基准（蓝牙没写成，
            //   「锁车帧时刻」不存在，兜底下发时刻就是这轮裁决的基准）。
            var bleLogTs = 0L
            // ── ★★★ 3.20.18（用户 2026-10-25 定案）自动控车链路重构：**蓝牙发出即成功** ──
            //   规则（逐条照做）：
            //     ① 蓝牙指令发送就算成功：不等执行回执、不重试、不因回执超时改判失败；
            //     ② ★ 3.20.25：**解锁不做云端复核**（用户定案「取消解锁的云端复核，只保留上锁的」）；
            //        锁车 → 用户设定时间（高级设置「锁车复核延时」）后复核；
            //     ③ 复核 = 纯云端车况（★ 3.20.19：蓝牙 0x3D 复核整条删除 —— 蓝牙不参与判定）；
            //        ★ 3.20.24：回执若**提前**回来且 result=1 → 立刻判达成，不等满时间、不打扰云端；
            //        云端取不到 → 立即重取一次 → 还没有 → 打日志「云端联网失败 复核未成功」；
            //     ④ 复核失败 → 云端发送**一次**指令（补发，见 scheduleLockRecheck）；
            //     ⑤ 复核成功 → 改判成功收工，**不允许再次发送任何指令**。
            //   蓝牙发送放独立协程 fire-and-forget：主链立即记账 + 定复核时刻，
            //   不被「建连/认证/等回执」（最坏 12s+）拖住 —— 用户立刻听到成功反馈。
            //   删除：解锁 3 次退避重试、锁车整链重试、isReplyTimeout 分支（3.20.18 全部退役）。
            if (pureCloudAuto) {
                log("自动${if (isUnlock) "解锁" else "锁车"}：纯云端指令已开启 → 不碰蓝牙，直接走云端")
            }
            if (!pureCloudAuto && mac.isNotEmpty() && keyOk && !skipBleFar) {
                val chainOn = try { CredentialManager.lockChainEnabled() } catch (_: Throwable) { true }
                val delayMs = lockRecheckDelayMs()
                // ★★★ 3.20.36（用户 2026-10-27 14:34：「我之前是不是说过了 自动解锁不用复核
                //   不用等车况。你为什么又给我改回去了？」）
                //   ⇒ 3.20.33 让自动解锁「等 1.5 秒回执 + 被拒转云端补发」，**这就是改回去，已撤**。
                //   自动解锁恢复 3.20.18/3.20.19 定案：**发出即成功** —— 不等回执、不等车况、
                //   不因回执改判、不补发、不惊动云端。车机若明确拒绝，只在**后台日志**里如实记一行
                //   （不阻塞主链、不改判：记录是为了能诊断，不是为了兜底）。
                // ★★★ 3.20.57：`logTs` 提到协程之前声明 —— 协程内要拿它去 revise 改判（见下面的失败分支）。
                //   `logAdded` 保证 revise 一定排在主链 `CmdLogStore.add` **之后**：
                //   add 是主链同步执行的，但协程是并发排队的，不设闸就有概率 revise 扑空（idx<0 直接 return）。
                val logTs = System.currentTimeMillis()
                val logAdded = java.util.concurrent.CountDownLatch(1)
                /* ★★★ 3.23.93：联动链里**锁车这一步到底发出去没有**，由协程写、由复核协程 join 后读。
                   diag-20261115-143346 实证：锁车帧被栈连拒 3 次，主链却照样记「复核成功」。 */
                val lockKeyOk = java.util.concurrent.atomic.AtomicReference<Boolean>(null)
                // ★★★ 3.24.34：联动链「整链 0 回执 = 链路半死」标记（协程写、复核协程 join 后读）。
                //   false ⇒ 复核走快速通道：3s 首采未确认 → 立即云端补发，不等 21s 全程退避。
                val chainAckRef = java.util.concurrent.atomic.AtomicReference<Boolean>(true)
                // ★ 3.26.208（审查 4-3）：解锁尝试前的**锁车冷却快照**。主链下面的
                //   setLastReportedState("near") 会无条件 clearAutoLockCooldown（3.16.54），
                //   而帧没写出走回滚时必须把这份冷却**原样写回** —— 否则一次失败的解锁
                //   就把防重复锁车闸抹掉，人再走远立刻又跑一遍锁车链（熄火/关窗连发）。
                //   0 = 本来就没冷却，回滚时不凭空造。
                val autoLockAtBeforeUnlock = try {
                    statePrefs.getLong(KEY_LAST_AUTO_LOCK_AT, 0L)
                } catch (_: Throwable) { 0L }
                // ★★★ 3.20.45（用户 2026-10-28）：把这个 Job 交给下面的复核协程 ——
                //   复核必须**等整条联动链跑完**再开始（原来并行跑，读到的是半成品状态）。
                val bleJob = CoroutineScope(Dispatchers.IO).launch {
                    // 直控期间挂起靠近判定（actionBusy），避免 GATT 占用期被误判。
                    // ★ 3.24.72：自动解锁传 0 —— 非 LIVE 时下游 executeSignedCommand 自带 6s 等待，
                    //   两段串行＝白等 10s（本包 08:46:23 判定、08:46:33 才放弃，前 4s 空转）。
                    //   锁车链没有下游等待兜着，仍用默认 4s。
                    beginAction(if (isUnlock) 0L else ACTION_READY_WAIT_MS)
                    try {
                        if (isUnlock) {
                            /* ★★★ 3.24.08（用户 2026-11-17）：「第一帧直通，指令也要在认证之后发送呀，不然也是白发」。
                               这一层本来就只认**认证完成的连接**，恢复直通只负责判定：
                                 · `BleDirectSession.sendCommandNoWait()` 第一行 `if (!isLive())` → 直接拒写；
                                 · `isLive()` == `phase == LIVE`，LIVE 只在握手+认证跑完之后进入；
                                 · 非 LIVE 走 `executeSignedCommand`，语义就是「催重连 → 等 LIVE（上限 6s）→ 写帧」，
                                   等不到返回 failure，**不提前发、不另开第二条连接**。
                               所以不会白发 —— 缺的只是「看得见」。下面把「等认证」单独打一行，
                               和后面的「帧已写出 / 没写出去」连成一条能读懂的链。 */
                            if (!BleDirectSession.isLive()) {
                                val stageNow = try { BleDirectSession.statusText() } catch (_: Throwable) { "?" }
                                log("自动解锁：直连未认证（$stageNow）→ 先等认证完成再写帧（上限 6s）；" +
                                    "认证没过之前一个字节都不发")
                            }
                            val r = try {
                                // 已认证的活连接直接写帧，不建连、不重跑认证（3.16.69 路径不变）
                                if (BleDirectSession.isLive()) {
                                    // ★★★ 3.20.41（用户 2026-10-28：「蓝牙不等回执 只发送」）：
                                    //   原来这里 `sendCommand(0x05, 1500)` 死等 1.5 秒回执 ——
                                    //   注释自己都写着"这 1.5 秒只服务于后台日志"，结果本来也不看。
                                    //   代价却是实打实的：`cmdBusy` 被占 1.5 秒、GATT 会话被占 1.5 秒，
                                    //   紧接着的任何写帧（联动链 / 拉门）都可能 `write=false`。
                                    //   现在改成写帧即返回：判据 = 帧有没有交给蓝牙栈。
                                    BleDirectSession.sendCommandNoWait(0x05)
                                } else {
                                    // ★★★ 3.20.42（用户 2026-10-28「车机只能有一条连接呀」）：
                                    //   非 LIVE 时**不再新建连接** —— 交给长连接自己重连。
                                    //   这个调用只做「催重连 + 等它 LIVE + 写帧」，等不到如实返回失败，
                                    //   绝不另开第二条把车机那条唯一连接踢掉。
                                    com.qinl.car.pub.bluetooth.BydBleSignClient.getInstance(this@BleScanService)
                                        .executeSignedCommand(mac, 0x05)
                                }
                            } catch (t: Throwable) { Result.failure(t) }
                            val ex = r.exceptionOrNull()
                            if (ex is BleDirectSession.SessionRevokedException) {
                                // ★ 3.20.36：只记日志，不补发、不改判（用户：自动解锁不等车况/不复核）
                                log("自动解锁：车机明确拒绝（${ex.message}）→ 按「发出即执行」口径" +
                                    "不改判、不补发（这行只作诊断用）")
                            } else if (r.isSuccess) {
                                log("自动解锁：蓝牙帧已写出（不等回执，发出即执行）")
                                /* ★★★ 3.24.72（diag-20261121-085048 / PLATE_0011）：**这个副作用
                                   以前挂在主链上**（launch 之后、协程之外同步执行），于是 08:46:23
                                   判定一成立就布下了上电窗 —— 而解锁帧 08:46:40 才写出去、
                                   云端解锁 08:46:41 才落地。
                                   本包的直接后果：拉门上电窗 08:46:23 起算 30 秒，用户 08:46:53
                                   拉门时只剩 0 秒（日志「第 24 次」命中，再晚 1~2 秒就白拉）。
                                   ⇒ 「解锁上电」必须晚于解锁帧，且窗从**此刻**起算。 */
                                if (isUnlock) {
                                    try {
                                        DoorStartWatcher.onUnlockSent(this@BleScanService, "自动解锁")
                                    } catch (swE: Throwable) { AppLog.swallow("ble.scan:10085", swE) }
                                }
                            } else {
                                // ★ 3.20.41：帧真没写出去也要如实记
                                val why = ex?.message ?: "未知原因"
                                // ★ 3.24.08：把「认证没等到」和「认证过了但写帧被拒」分开说 ——
                                //   恢复直通最容易撞上的是前者（人刚到车边，握手还没跑完）。
                                //   现场日志必须一眼能分出「压根没发」和「发了车机没动」。
                                val authGaveUp = why.contains("未就绪") || why.contains("未重连成功")
                                log("自动解锁：蓝牙帧没写出去（$why）→ 判失败（指令未到达车机）" +
                                    if (authGaveUp) "｜认证未在等待窗口内完成，指令被拦在发帧之前（没白发，是没发）" else "")
                                // ★★★ 3.20.57（铁律「不许显示层掩盖底层失败」）：
                                //   「发出即执行」的前提是**帧真的发出去了**。这条分支是"一帧都没写出去"
                                //   （断线重连中 / 未 LIVE / 写帧被拒），车机连字节都没收到 —— 原来照样
                                //   记 ok=true、通知「车辆蓝牙解锁成功」，是纯假账。
                                //   10-28 13:12:13 那次就是它：日志写着 `蓝牙长连接未就绪（断线重连中（失败 1 次））
                                //   → 本次未发送`，界面报成功。后果不是难看，是**用户看过的历史成功记录全部不可信**。
                                //   ⇒ 只改这一条：没写出去 = 判失败（台账就地改判 + 通知覆盖成失败，同一条）。
                                //   **发出后仍然不判** —— 用户 3.20.36 定案「自动解锁不等回执、不复核」原样保留。
                                try {
                                    logAdded.await(2, java.util.concurrent.TimeUnit.SECONDS)
                                    CmdLogStore.revise(
                                        this@BleScanService, logTs, ok = false, via = "蓝牙直控",
                                        detail = "蓝牙帧未写出：$why（指令未到达车机）",
                                        costMs = System.currentTimeMillis() - t0)
                                    ActionFeedback.autoResult(
                                        this@BleScanService, action, false,
                                        "车辆蓝牙解锁失败：指令未发出（$why）")
                                    // ★★★ 3.20.58：失败不能只改台账 —— **主链刚写下的派生状态也得退回去**，
                                    //   否则一次"没发出去"的动作会继续污染后面的判定（改台账只是让它好看）：
                                    //   ① `lastUnlockOkAt` 已被 `ActionFeedback.report(ok=true)` 记成"刚刚"，
                                    //      ⇒ 紧接着 8 秒的锁车抑制窗白开（车本来就锁着，人再走远也不判锁）；
                                    //   ② `lastReportedState` 已被写成 "near" ⇒ 下次走近被「状态未变」挡下，
                                    //      等于这次失败还要拖死下一次（`BleScanService.kt`）。
                                    //   只退这两项 + 4-3：锁车冷却本来「不碰」，但
                                    //   setLastReportedState("near") 已经把它无条件清掉了 ——
                                    //   回滚要把快照原样写回，才是真正的「不碰」。
                                    ActionFeedback.clearLastUnlockOk()
                                    rollbackReportedState(autoLockAtBeforeUnlock)
                                    // ★★★ 3.20.85（⑤ 自动解锁补云端兜底）：
                                    //   走到这里 = 车机**一个字节都没收到**（未 LIVE 等 6s 超时 / 写帧被拒 /
                                    //   重连补发也没成）。旧行为到「改判失败」就停 —— 对用户而言等价于
                                    //   「走近了、门没开、还没人管」，正是 11-01 夜里那条静默失败。
                                    //   现在补一发云端兜底：BLE 判定与灵敏度**原样不动**，只在
                                    //   「帧确定没发出去」这一种结局上加一条出路。
                                    //   · `SessionRevokedException`（车机**明确拒绝**）不走这里 —— 那说明
                                    //     车机收到了并拒绝执行，云端再发一次既无效也不该发；上面分支已 return。
                                    //   · 冷却与云端兜底主路径同一把尺（AUTO_ACTION_COOLDOWN_MS +
                                    //     lastCloudActionAt），不会变成连环补发。
                                    //   · 开关 `ble.unlockCloudFallback`（默认开）：现场要回旧行为置 0 即可。
                                    if (AdvancedConfig.bool("ble.unlockCloudFallback")) {
                                        val nowMs0 = System.currentTimeMillis()
                                        if (nowMs0 - lastCloudActionAt < AUTO_ACTION_COOLDOWN_MS) {
                                            log("自动解锁：蓝牙帧未发出 → 云端兜底被冷却挡下" +
                                                "（${(nowMs0 - lastCloudActionAt) / 1000}s/${AUTO_ACTION_COOLDOWN_MS / 1000}s），本次不补发")
                                        } else {
                                            lastCloudActionAt = nowMs0
                                            log("自动解锁：蓝牙帧未发出（车机没收到任何字节）→ 云端兜底补发一次解锁")
                                            reportGate("near", bleWhy = why)
                                            /* ★ 3.26.119：云端兜底补发解锁同样布防「拉门上电」
                                               （3.26.117 误删，已恢复）。
                                               ★ 3.24.72（diag-20261121-085048 / PLATE_0011）：**窗要从兜底
                                               发出时重新计时** —— 蓝牙一直认证不过、由云端把车解开时，
                                               用户可能正走到门边，若沿用 08:46:23 那次 arm 的 30 秒窗，
                                               08:46:53 拉门时窗只剩 0 秒就白拉了。arm() 可重复调用、每次重算。 */
                                            try { DoorStartWatcher.arm(this@BleScanService, "自动解锁·云端兜底") } catch (swE: Throwable) { AppLog.swallow("ble.scan:10148", swE) }
                                        }
                                    }
                                } catch (swE: Throwable) { AppLog.swallow("ble.scan:10151", swE) }
                            }
                        } else {
                            val oc = com.qinl.car.pub.bluetooth.BleLinkage
                                .runLockChain(this@BleScanService, mac, onStep = { m -> log("自动锁车：" + m) })
                            /* ★★★ 3.20.19：车有没有锁上仍由云端复核说了算 —— 但"锁车帧有没有发出去"
                               是**本地事实**，必须如实往上报（3.23.93）。原来这里把整条链的结果
                               直接丢弃，于是"锁车帧 3 次被拒收"照样被上层当成成功。 */
                            lockKeyOk.set(oc.keyOk)
                            // ★ 3.24.34：整链 0 回执 = 链路半死 → 复核快速通道标记（见 scheduleLockRecheck）
                            chainAckRef.set(oc.anyAck)
                            if (oc.keyOk) {
                                log("自动锁车：蓝牙链已发出（只发送，不判结果）")
                            } else {
                                log("自动锁车：⚠ 蓝牙链里【锁车】这一步没发出去（${oc.detail}）" +
                                    "→ 只能靠云端复核裁决，别把这次当已锁")
                            }
                        }
                    } finally {
                        endAction()
                        // ★ 3.16.72：onGattSessionFinished 已删（3.20.16 基线，见历史注释）
                    }
                }
                // ★★★ 3.20.36：**解锁不再 join**（3.20.33 的「等 1.5 秒 + 被拒转云端补发」整段已删）。
                //   主链立即记账 —— 用户定案：自动解锁发出即成功，不复核、不等车况。
                // ★ 3.20.57：`logTs` 已上移到协程声明之前（协程内的失败改判要用）。
                // ★ 3.20.25：复核时间用户可填（可能是 500ms 这种非整秒值），按实际单位说人话
                // ★ 3.20.45：`delayTxt` 已删 —— 主动锁车不再按「用户填的延时」复核，
                //   改成「联动完成后固定 3s 首采 + 每 2s×5」。用户填的值只影响云端兜底路径。
                log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙指令发出即视为执行（不等回执），" +
                    (if (isUnlock) "解锁不复核、不补发"
                     else if (dkKeyReady()) "**等联动链全部执行完成**后按 " +
                         RECHECK_AT_MS.joinToString("/") { "${it / 1000}s" } + " 递增退避采样共 $RECHECK_SAMPLES 次" +
                         "（每次都是全新拉取，不吃旧快照）；任一次达成 → 收工不再发；" +
                         "全未达成 → 云端补发一次"
                     else "**等联动链全部执行完成**后 " +
                         LEGACY_RECHECK_AT_MS.joinToString("/") { "${it / 1000}s" } + " 复核（老钥匙不推 0x3D，只认云端）" +
                         "；快照必须晚于锁车帧（不吃锁车前的快照）；" +
                         "未确认已锁 → 云端补发一次"))
                // ★★★ 3.20.20（用户定案）：台账一条贯穿 —— 发出时只预写「复核中」+ 贯穿通道标签，
                //   复核结果出来由 scheduleLockRecheck revise 成「自动锁车复核结果：…」结论句；
                //   耗时 = 发出时刻 → 复核结果落笔（revise 带 costMs 改判）。
                // ★★★ 3.24.75（用户 2026-11-21）：**改掉了"一条贯穿"** —— 这条只写控车事实，
                //   复核结论另起一条（scheduleLockRecheck 的 writeRecheck）。
                /* ★★★ 3.24.79（用户 2026-11-21「在控制日志里面写清楚解锁延迟的原因，不要太长」）：
                   只在**真的被挡过**时补一句，格式固定成「（延迟 3s · 锁后冷静期）」，
                   没被挡过的正常解锁一个字不加；不占行、不加字段，控制日志一眼能看懂。 */
                val delayTxt = if (isUnlock && unlockBlockAt > 0L) {
                    val d = ((System.currentTimeMillis() - unlockBlockAt) / 1000L).coerceAtLeast(0L)
                    // > 120s 的「延迟」已经跨了一整个场景，写出来只会误导，宁可不写
                    if (d in 1L..120L) "（延迟 ${d}s · $unlockBlockReason）" else ""
                } else ""
                if (isUnlock) {
                    unlockBlockAt = 0L
                    unlockBlockReason = ""
                }
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = logTs, action = action,
                    cn = ActionFeedback.cn(action),
                    // ★ 3.21.15：微动来源单独标出来（走的是同一条蓝牙直控，但触发方式不同）
                    // ★★★ 3.24.75（用户 2026-11-21「新老钥匙蓝牙锁车单独发控制日志不显示复核
                    //   …… 只是把上锁和复核控制日志区分开」）：锁车这条就是**控车日志**，
                    //   写「指令已发出」当场定稿；复核结论另起一条（见 scheduleLockRecheck），
                    //   不再把这条改判成「复核中」→「复核结果」。
                    via = if (isUnlock) (if (fromMicro) "蓝牙直控·微动" else "蓝牙直控")
                    else if (chainOn) "蓝牙联动" else "蓝牙直控",
                    ok = true,
                    detail = if (isUnlock) "蓝牙解锁指令已发出。$delayTxt" else "蓝牙锁车指令已发出。",
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                // 发出即成功 → 立刻播音效反馈（3.20.15 自定义音链路不变）；
                // ★ 3.20.20：锁车通知不发过程文案 —— 等云端复核结果出来由 autoResult 发唯一一条，
                //   与台账同一句话（「✓ 自动锁车 · 车辆蓝牙锁车成功」）。
                // ★★★ 3.20.82：无样本时写「RSSI 无读数」—— 不再编一个「RSSI -100 dBm」。
                //   这条是**发到通知栏/锁屏**的，用户唯一看得见的一手信息，绝不能是编的。
                ActionFeedback.report(this@BleScanService, action, true,
                    if (fromMicro) "蓝牙直控·微动" else "蓝牙直控·自动",
                    if (isUnlock) "RSSI ${rssiText(lastRssi)} ｜ 指令已发出"
                    else "RSSI ${rssiText(lastRssi)} ｜ 指令已发出，联动完成后复核", notif = false)
                setLastReportedState(if (isUnlock) "near" else "far")
                if (!isUnlock) markAutoLockAt()
                if (isUnlock) {
                    // ★★★ 3.20.25（用户 2026-10-26「取消解锁的云端复核，只保留上锁的就行」）：
                    //   解锁到此结束 —— 不拉云端车况、不判失败、不补发。
                    //   理由：解锁失败没有安全后果（车没开，用户拉门/掏手机都能开），而复核
                    //   只会因为「车云同步没跟上」把明明成功了的事报成失败，甚至白补发一次解锁。
                    // ★★★ 3.24.14（用户：「解锁上电 是**我们 APP 发出解锁指令后** 上电」）：
                    //   自动解锁的解锁帧到这里才**确实写出去了**，此刻才是「解锁上电」的正确时机。
                    //   放在 arm 里会变成"上电早于解锁"，且解锁帧没写出去时也照样上电 —— 两头都不对。
                    // ★★★ 3.24.72：`onUnlockSent` 已挪进协程的 r.isSuccess —— 3.24.14 的意图
                    //   原来只写在注释里，代码仍在主链（launch 之后同步执行），等于没落地。
                    ActionFeedback.autoResult(this@BleScanService, action, true, "车辆蓝牙解锁成功")
                    // ★ 3.20.57：**成功通知发完才放闸** —— 否则协程的「帧没写出→判失败」改判
                    //   可能被这条成功通知覆盖回去，变成又一条假账（同 id 通知，后写者赢）。
                    logAdded.countDown()
                    return@launch
                }
                logAdded.countDown()
                scheduleLockRecheck(action, claimOk = true, logTs = logTs,
                    delayMs = delayMs, afterJob = bleJob, claimRef = lockKeyOk,
                    chainAckRef = chainAckRef)
                return@launch
            } else {
                val whyBle = when {
                    // ★ 3.24.36：纯云端开启时走这里不是"蓝牙坏了"，是用户主动要求不碰蓝牙
                    pureCloudAuto -> "纯云端指令已开启"
                    mac.isEmpty() -> "未发现车钥匙"
                    !keyOk -> "钥匙未授权"
                    // ★ 3.14.181（改法「B」）：走远时连都没连上 —— 试蓝牙只会白等一次超时。
                    else -> "车机未连接（已远离）"
                }
                log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙不可用（$whyBle），跳过蓝牙直接走云端")
            }

            // ── 云端兜底 ──
            /* ★★★ 3.26.16（用户「不走云端通道」）：**微动解锁到此为止，绝不下发云端。**
               走到这里说明蓝牙没写成（链路被 0x10 踢断 / 未认证 / 没钥匙）。
               微动的唯一出口是蓝牙 0x05，由 `MicroRemoteGate` 每 3 秒重试一次、
               最长 120 秒；这里直接收工，让那条重试继续跑。 */
            if (fromMicro && isUnlock) {
                log("微动解锁：蓝牙没写成 → 不走云端（按指令只走蓝牙，等链路回连重试）")
                logAutoSkipped(action, "micro_ble_only",
                    "微动只走蓝牙：本次蓝牙未写成，按指令不回落云端", fromMicro)
                return@launch
            }
            // 时间冷却只在这一段生效（蓝牙是实时判定 + 状态门控，不需要冷却）。
            val key = if (isUnlock) "near" else "far"
            val nowMs = System.currentTimeMillis()
            bleLogTs = nowMs
            if (nowMs - lastCloudActionAt < AUTO_ACTION_COOLDOWN_MS) {
                log("云端动作冷却中（${(nowMs - lastCloudActionAt) / 1000}s/${AUTO_ACTION_COOLDOWN_MS / 1000}s），本次不下发")
                // ★ 3.16.14：被挡也要进控车台账
                logAutoSkipped(action, "cloud_cool",
                    "云端动作冷却中（${(nowMs - lastCloudActionAt) / 1000}s/${AUTO_ACTION_COOLDOWN_MS / 1000}s），本次不下发", fromMicro)
                // ★ 3.16.37：被冷却挡下，但蓝牙那次是失败的 ⇒ 仍要 5 秒后拿真车况裁决，
                //   否则"冷却是为了防止重复"，却变成"没人管车到底锁没锁"。
                // ★ 3.20.25：解锁不复核（只保留上锁的云端复核）
                if (!isUnlock) scheduleLockRecheck(action, claimOk = false, logTs = bleLogTs)
                return@launch
            }
            if (lastReportedState() == key) {
                log("云端状态未变（$key 已执行过），跳过以免重复控车")
                // ★ 3.16.14：被挡也要进控车台账
                logAutoSkipped(action, "cloud_same",
                    "云端状态未变（${if (isUnlock) "已解锁" else "已锁车"}过），跳过以免重复控车", fromMicro)
                // ★ 3.20.25：解锁不复核（只保留上锁的云端复核）
                if (!isUnlock) scheduleLockRecheck(action, claimOk = false, logTs = bleLogTs)
                return@launch
            }
            lastCloudActionAt = nowMs
            reportGate(key, bleFailed = mac.isNotEmpty() && keyOk, bleWhy = bleFailWhy)

            // ★★★ 3.16.37（用户 2026-10-18「自动锁车后 5 秒调用一次云端检查车辆状态，没成功就云端
            //   兜底」）：**不管蓝牙/云端怎么报，5 秒后一律拿云端真车况裁决一次**。
            //   ★ 3.24.75：复核结论**另起一条台账**（[CmdLogStore.add]，cn="锁车复核"），
            //   不再改判那条控车记录。
            // ★ 3.20.25：解锁不复核（只保留上锁的云端复核）
            if (!isUnlock) scheduleLockRecheck(action, claimOk = false, logTs = bleLogTs)
        }
        // 记录本链的 Job 并挂完成回调 —— 只有「自己仍是当前链」时才清方向标记。
        activeActionJob = job
        job.invokeOnCompletion {
            if (activeActionJob === job) activeActionDir = ""
        }
        /* ★★★ 3.24.39：返回值语义 = 「这一步有没有真的往下走」。
           false = 被某道闸挡下（静默期 / 车内 / 媒体蓝牙 / 冷却 / 忙）⇒ **判据证据不许清**，
                   等闸放开后同一份证据还能再判一次（现场 41:21 归位补判被静默期吃掉，
                   证据又被清掉，之后整段再也没有解锁判定 —— 见 unlock 处的注释）。
           true  = 已交给动作链（哪怕它随后失败），证据按正常节奏消费掉。 */
        return true
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.24.75（用户 2026-11-21 定案）门态拦下后的「3 分钟布防补锁」
       ══════════════════════════════════════════════════════════════════════ */

    /** 布防补锁只允许一条 —— 重复拦截不叠时间、不并发拉云端。 */
    @Volatile private var lockGuardJob: Job? = null

    /** 补发那一趟的时间戳上界：期间再被门态拦下**不再布防**（防递归）。 */
    @Volatile private var lockGuardRetryUntil: Long = 0L

    /** 当前是不是 DK（新钥匙）：是 ⇒ 门态读 0x3D；否（老钥匙 0x3D 恒无）⇒ 每轮现拉云端。 */
    private fun dkKeyReady(): Boolean = try {
        com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(this).isKeyReady
    } catch (_: Throwable) { false }

    /**
     * 布防判据：**仍在上锁线下方**（人还没回来）。
     *
     * 用最新判定值 [lastJudged] 比离开阈值 [exitThresholdNow] —— 与主判定链同源。
     * 读数过期（>15 秒）/ 从没有过样本 ⇒ 视为「已远离」：布防的前提就是人已经走开，
     * 这时候判不出更可能是"手机进兜 / 人走远了"，而不是"人站在车边"。
     */
    private fun isBelowLockLineNow(exitTh: Int): Boolean {
        val j = lastJudged
        val at = lastJudgedAt
        if (at <= 0L || j == Int.MIN_VALUE) return true
        if (System.currentTimeMillis() - at > 15_000L) return true
        return j < exitTh
    }

    /**
     * ★★★ 3.24.75（用户 2026-11-21）——**锁车被门/箱拦下后的「3 分钟布防」**。
     *
     * 原话：「这个被拦截一次后 做布防 3分钟 每次 dk钥匙用0x3d 老钥匙用云端
     *        检测到门关或者后备箱关后10秒处于上锁线下方就补发锁车」
     *
     * 与旧 3.21.16 的区别：旧版是**主链当场干等**（每 2 秒一轮、最多 10 分钟），
     * 这期间台账不落、告警不发。现在拦截立即成立，补锁在后台跑，互不阻塞。
     *
     * 一轮（[LOCK_GUARD_STEP_MS] = 10 秒）：
     *   · DK → 读 0x3D（车机主动推的真值）；老钥匙 → 现拉云端（0x3D 恒无）；
     *   · 四门 + 后备箱**都明确读到关闭** ⇒ 再等 [LOCK_GUARD_AFTER_CLOSED_MS]（10 秒）；
     *   · 仍在「上锁线」下方（[isBelowLockLineNow]）⇒ 补发一次锁车（走正常自动链）；
     *     回到线上方 ⇒ 不补（人在车边，本来就不该锁）；
     *   · 跑满 [LOCK_GUARD_MS]（3 分钟）⇒ 收工，只留一条日志。
     *
     * ⚠ 布防**不认**「信号丢失就直接锁」（forceLock=false）—— 门还开着时锁车必然被车机拒掉。
     * ⚠ 补发那一趟自己不再布防（[lockGuardRetryUntil]），否则门态记忆一旧就无限递归。
     */
    private fun armLockGuard() {
        val prev = lockGuardJob
        if (prev != null && prev.isActive) {
            log("锁车布防：已在布防中（${LOCK_GUARD_MS / 1000}s 窗口）→ 本次拦截不重复布防")
            return
        }
        /* ★ 3.26.91：门位来源不再看「是不是 DK 钥匙」。
           0x23 i4 / 0x28 mCarDoorState 从 3.26.64 起就是每帧写进 noteDoorsBle 的实时门位，
           老钥匙一样有。旧写法 useBle = dkKeyReady() 会让老钥匙走 !useBle 分支，
           每轮无条件现拉云端 —— 拉回来后 doorAt=now 比 doorBleAt 新，
           于是**云端那份滞后值反过来盖掉手里 1Hz 的蓝牙真值**（006 就这样白等 100 秒）。
           链路一断 doorBleLive()=false ⇒ 内部照样每轮回落云端，行为不变。 */
        val useBle = true
        val exitTh = exitThresholdNow()
        log("锁车布防：已布防 ${LOCK_GUARD_MS / 1000}s —— 每 ${LOCK_GUARD_STEP_MS / 1000}s 看一次门/箱" +
            "（蓝牙门位优先，链路一断就每轮拉云端）；" +
            "门/箱关好 + ${LOCK_GUARD_AFTER_CLOSED_MS / 1000}s 后仍在上锁线（${exitTh}dBm）下方 → 补发锁车")
        lockGuardJob = CoroutineScope(Dispatchers.IO).launch {
            val res = try {
                CarStateGate.awaitDoorsClosed(
                    stepMs = LOCK_GUARD_STEP_MS,
                    maxMs = LOCK_GUARD_MS,
                    useBle = useBle,
                    /* ★ 3.26.64/3.26.68：门位来源已经是 0x23/0x28 实时帧，不再只认 0x3D。
                       人走远、链路一断，订阅帧就停 —— 这时手里只有断链前那一帧快照，
                       「人走了、别人把门关上」这个场景必须靠云端兜底，否则白等 3 分钟。 */
                    refreshIfUnknown = true,
                    /* 蓝牙门位还在推（6 秒内有帧）⇒ 不打扰云端；停了 ⇒ 每轮拉一次。 */
                    linkAlive = {
                        try { CarStateGate.doorBleLive() } catch (_: Throwable) { false }
                    },
                    afterClosedMs = LOCK_GUARD_AFTER_CLOSED_MS,
                    requireBelowLockLine = true,
                    isBelowLockLine = { isBelowLockLineNow(exitTh) },
                    /* ★ 只认「门真的关好」——人走远了门还开着，这时候锁车只会被车机拒掉。 */
                    forceLock = { false },
                    /* ★★★ 3.26.122：盲布防时门位一次都没读到也必须继续等 —— 否则第一轮
                       就因为 !doorUsable 直接判 CLOSED，10 秒后补发一把必然被拒的锁车，
                       然后 60 秒内不再布防，比不布防更糟。 */
                    requireDoorKnown = true,
                    /* ★ 3.26.122：盲布防最常见的结局是「锁车其实成功了、只是门位读不到」——
                       这时 3 分钟空转（18 轮云端刷新）纯属浪费。**只认实时锁位帧**
                       （0x32 明确说已锁）才提前收工；lastLockOkAt 在「受理」时就写，
                       拿它当判据会让盲布防在锁车帧刚发出就自我了断（549 同型错误）。 */
                    shouldStop = {
                        try { CarStateGate.lockedLiveFresh(8_000L) == true }
                        catch (_: Throwable) { false }
                    },
                    refresh = {
                        /* ★★★ 3.26.122：窗口从 1.6s/1 轮放宽到 8s/4 轮。
                           549 现场：车机从「收到唤醒」到「把新快照推上云」用了 12 秒，
                           1.6 秒的刷新在这条链上必然空手 ⇒ 门态一直判不出 ⇒ 3 分钟白等。
                           轮间隔 10s + 单次最多 4 轮 ⇒ 最晚第二轮（20s）必能拿到新鲜快照。 */
                        try {
                            withTimeoutOrNull(8_000L) {
                                fetchBriefAnyRoute(
                                    minTimeMs = System.currentTimeMillis() - 120_000L,
                                    pollMax = 4)
                            }
                        } catch (swE: Throwable) { AppLog.swallow("ble.scan:10430", swE) }
                    }
                )
            } catch (t: Throwable) {
                log("锁车布防：检查异常（${t.message ?: t.javaClass.simpleName}）→ 收工")
                CarStateGate.DoorWait.TIMEOUT
            }
            when (res) {
                CarStateGate.DoorWait.CLOSED -> {
                    /* ★★★ 3.26.122：这里原来用 lastLockOkAt 判「期间已有一次成功锁车」——
                       但那个时刻在**锁车帧发出去（受理）**时就写了（见 ActionFeedback.autoResult
                       的注释），549 现场正是「受理 ≠ 落锁」。用它会把「车其实没锁」当成
                       「已经锁好」直接放弃补发。
                       改为实时锁位帧：0x32 明确说已锁才算；老钥匙没有 0x32 ⇒ null ⇒ 照常补发
                       （就算期间手动锁过，多补一把也是幂等的，车机会忽略已锁态）。 */
                    val rtLocked = try {
                        CarStateGate.lockedLiveFresh(8_000L)
                    } catch (_: Throwable) { null }
                    if (rtLocked == true) {
                        log("锁车布防：布防期间实时帧已确认「已上锁」→ 不再补发")
                        return@launch
                    }
                    /* 补发的这一趟不能撞上「自动锁车硬限流」（20 秒车门电机保护）——
                       布防最快也要 10s 一轮 + 10s 观察 = 20s，正好卡在边界上。 */
                    val sinceLast = System.currentTimeMillis() - lastAutoLockAt
                    if (lastAutoLockAt > 0L && sinceLast < AUTO_LOCK_MIN_GAP_MS + 1_000L) {
                        kotlinx.coroutines.delay(AUTO_LOCK_MIN_GAP_MS + 1_000L - sinceLast)
                    }
                    log("锁车布防：条件达成（门/箱已关 + 信号仍在上锁线下方）→ 补发一次锁车")
                    lockGuardRetryUntil = System.currentTimeMillis() + 60_000L
                    try {
                        autoAction("lock")
                    } catch (t: Throwable) {
                        log("锁车布防：补发调用异常（${t.message ?: t.javaClass.simpleName}）")
                    }
                }
                CarStateGate.DoorWait.ABORTED ->
                    log("锁车布防：门/箱已关，但信号回到上锁线上方（人在车边）→ 不补发")
                CarStateGate.DoorWait.FORCE_LOCK ->
                    log("锁车布防：信号丢失兜底命中 → 补发一次锁车")
                CarStateGate.DoorWait.TIMEOUT -> {
                    /* ★ 3.26.122：盲布防会跑满 3 分钟（门位一直判不出）。这期间如果实时帧
                       已确认上锁，就不是「没锁好」，日志要写对 —— 免得下一份诊断包把超时当故障。
                       仍只用实时锁位帧（lastLockOkAt 是「受理时刻」，不代表落锁）。 */
                    val rtLocked = try {
                        CarStateGate.lockedLiveFresh(8_000L)
                    } catch (_: Throwable) { null }
                    if (rtLocked == true) {
                        log("锁车布防：${LOCK_GUARD_MS / 1000}s 到点，但期间实时帧已确认上锁 → 收工")
                    } else {
                        log("锁车布防：${LOCK_GUARD_MS / 1000}s 到点仍未确认门/箱关好 → 收工，不再补发")
                    }
                }
            }
        }
    }

    /**
     * ★★★ 3.20.19（用户 2026-10-25 定案·复核全面简化）：**蓝牙只发送，一切判定交给云端。**
     *   · 蓝牙不等回执、不判回执、也不用蓝牙 0x3D 判车况 —— 指令写出去，蓝牙的任务就完成了；
     *     这样蓝牙侧永远不存在「失败→重试→整链再跑」，从根上杜绝蓝牙重复执行；
     *   · 复核 = 云端车况：用户设定的时间后现拉（见 [lockRecheckDelayMs]）——
     *     取不到 → **立即重取一次**；第二次还没有 → 日志打出「云端联网失败 复核未成功」，收工不补发；
     *   · 复核未达成 → 云端补发**一次**；复核达成 → 改判成功，**绝不允许再次发送**；
     *   · 台账**两条记录**：控车（发出即定稿）｜复核（另起一条）—— ★ 3.24.75 起分开。
     *     （旧口径是"一条记录贯穿、revise 改判"，用户 2026-11-21 定案改成
     *       「新老钥匙蓝牙锁车单独发控制日志不显示复核 …… 把上锁和复核控制日志区分开」。）
     *
     * ★★★ 3.20.24（用户 2026-10-26「蓝牙不等待返回，但是如果返回值就停掉云端」）：
     *   发送照旧不等回执，但回执异步回来时登记时间戳（`BleDirectSession.lastAckOkAt`）；
     *   复核时若发现"本次动作之后、0x07 回过成功"就直接判达成、不补发、不拉车况。
     *
     * ★★★ 3.20.25（用户 2026-10-26「取消云端复核的自动学习…取消解锁的云端复核，只保留上锁的」）：
     *   · 本函数**只服务锁车**，解锁不再进入（autoAction 里 isUnlock 直接收工，不拉车况不补发）；
     *   · 连带删除 3.20.21「复核延时自动学习」三件套（recheckRecord / recheckDir / recheckDelayMs）
     *     —— 实测一次都没生效过（全日志 `复核延时自适应` 0 条），且样本要好几天才攒够；
     *   · 复核延时改由用户在高级设置里自己填（[lockRecheckDelayMs]）；
     *   · 等待方式从「死等满时间」改成「边等边瞄回执」（[awaitAckOrDelay]）——
     *     回执一到立刻收工，所以用户把时间填到 3 秒也不会拖慢体感。
     *
     * ⚠ 兜底只发幂等动作，后备箱开启中仍不补锁车（3.15.50 规则不变）。
     */
    /**
     * @param claimOk 蓝牙侧"声称成功"的初值。★ 3.23.93：如果传了 [claimRef]，
     *   以它为准（联动链跑完才知道锁车步到底发没发出去）—— 见 diag-20261115-143346：
     *   锁车帧 3 次被栈拒收，台账却照样写「成功」，用户看到的是一条假账。
     * @param claimRef 联动链的「锁车步是否成功」。协程 join 之后读，null = 还没写（当 true）。
     * @param chainAckRef ★★★ 3.24.34：联动链「整链有没有收到任何车机回执」。false = 链路半死
     *   （21:18:50 现场：三帧全无回执、2 秒后断开）⇒ 复核改快速通道：3s 首采未确认
     *   → **立即云端补发**，不再 3/6/10/15/21s 全程退避（那次等满 21s 才补发）。
     */
    private fun scheduleLockRecheck(action: String, claimOk: Boolean, logTs: Long,
                                    delayMs: Long = lockRecheckDelayMs(),
                                    afterJob: Job? = null,
                                    claimRef: java.util.concurrent.atomic.AtomicReference<Boolean>? = null,
                                    chainAckRef: java.util.concurrent.atomic.AtomicReference<Boolean>? = null) {
        CoroutineScope(Dispatchers.IO).launch {
            /* ★★★ 3.24.75（用户 2026-11-21「老钥匙复核只复核一次 10秒后 新鲜度30秒」）：
               老钥匙蓝牙不推 0x3D ⇒ 复核只有云端一个信息源，车云同步本身要 3~6 秒，
               3/6/10/15/21s 连采 5 次前两次必然读到锁车前的快照（纯白等 + 误导）。
               ⇒ 老钥匙：10 秒后采一次、快照新鲜度放宽到 30 秒。DK 走原来的节奏，一点没动。 */
            val legacy = !dkKeyReady()
            /* ★ 3.24.75：复核结论**另起一条台账**，不再 revise 那条控车记录。 */
            /* ★★★ 3.25.10（用户 2026-11-22）：加 [uncertain]。
               原来 `ok` 一个字段同时承担两种含义，复核失败的分支传 `claim`
               （claim = 锁车帧发没发出去）⇒ 台账绿色「成功」、正文却写
               「复核未成功」，用户直接看懵（3.24.89 现场截图）。
               `ok=false + uncertain=true` = 黄色「未确认」：指令发出去了，但没等到确认。 */
            fun writeRecheck(ok: Boolean, via: String, detail: String, uncertain: Boolean = false) {
                try {
                    val now = System.currentTimeMillis()
                    CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                        ts = now, action = action, cn = "锁车复核",
                        via = via, ok = ok, detail = detail,
                        costMs = if (logTs > 0L) now - logTs else 0L,
                        trigger = "自动·复核", rssi = rssiForLog(),
                        phone = CmdLogStore.phoneState(this@BleScanService),
                        uncertain = uncertain))
                } catch (swE: Throwable) { AppLog.swallow("ble.scan:10548", swE) }
            }
            /* ★★★ 3.24.17：复核窗口持一把 PARTIAL_WAKE_LOCK。
               现场（PLATE_0032）五次采样全在「屏=灭」区间 DNS 失败，屏一亮立刻成功 ——
               说明是 CPU/网络进了省电态，不是云端真的连不上。
               锁只覆盖复核这 21 秒（带超时自动释放，40s 上限兜底），不改变任何常驻功耗。 */
            val recheckWl = acquireRecheckWakeLock()
            try {
                // ★★★ 3.20.24：蓝牙链路照旧 fire-and-forget 不等回执（等回执会拖慢体感，3.20.18 定案）；
                //   但回执是**异步自己回来的** —— 只要它在复核时刻之前回来了且 result=1，
                //   就说明车机已明确回"执行成功"，这时**根本不用去打扰云端**：
                //     · 不补发（车机都说成了，云端那句"没锁上"只是车云同步没跟上）；
                //     · 连车况都不用拉（少一次网络请求，结论还更快）。
                //   实证 13:27:12：0x07 回执同秒到、0x3D 同秒显示四门已锁，云端 3 秒后仍说没锁
                //   ⇒ 旧逻辑白补发一次，还把台账从"成功"改成"补发"。
                // ★★★ 3.20.39（用户 2026-10-27）：「锁车之后云端复核，一定要把三个状态全部复核出来」。
                //
                //   ⚠ 这里**删掉了 3.20.24 的回执捷径**。原来 0x07 回执一到就
                //   `return@launch`，理由是"车机都说成功了，云端那句没锁上只是同步没跟上"。
                //   实锤它错得离谱（diag-20261027-213216，PLATE_0009）：
                //     21:22:26 锁车 → 21:22:27 回执 0x07「结果=1 门位=0x00」→ 判达成、不复核；
                //     21:32:13 云端车况：左前/右前/右后门锁 **全是 1（未锁）** —— 车根本没锁上。
                //   `result=1` 只代表**车机受理**（BleLinkage 3.16.85 注释早已写明），
                //   不等于「门已落锁」。用受理当执行，等于把最关键的复核摘掉了。
                //
                //   现在回执只用来**缩短等待**（[awaitAckOrDelay] 一到就返回，体感不变），
                //   复核照做、三项照查。
                // ★★★ 3.20.45（用户 2026-10-28）本段整条重写，三句话三条改动：
                //   ①「这个是所有联动执行完成之后再去读取车况」
                //     ⇒ 先 `afterJob.join()` 等联动链（熄火→锁车→关窗）全部跑完。
                //        原来复核与 runLockChain **并行**：实测 16:03:50 链开始、16:03:52 就
                //        拉了车况、16:03:53 链才结束 —— 读到的是"半成品"状态。
                //   ②「这次做成3秒后开始。每2秒一次。一共5次」
                //     ⇒ 固定节奏：联动完成后 3s 首采，之后每 2s 一次，共 5 次（3/5/7/9/11s）。
                //        删掉 [awaitAckOrDelay]：回执只代表「车机受理」（3.20.39 PLATE_0009 实证），
                //        缩短等待换不来判据，反而打乱固定节奏。
                //   ③「不要和上次一样，云端重复拉取，读取的是第一次的缓存。每次都拉新的」
                //     ⇒ `minTimeMs = 锁车帧时刻`，早于它的快照一律丢弃并**换新串号重触发**
                //        （[WatchCloud.brief] 的新鲜度闸）。彻底杜绝"重取 N 次读的还是同一份"。
                var b: Map<String, Any?>? = null
                var bleVerdict: JSONObject? = null
                /** ★ 3.20.69：最后一帧 0x3D（不管达成没达成）—— 云端拉不到时拿它当证据继续判。 */
                var bleEv: JSONObject? = null
                /** ★ 3.26.49：bleVerdict 是订阅帧实时证据（true）还是 0x3D（false）—— 台账 viaTag 区分。 */
                var verdictViaLive = false
                /** ★ 3.26.50：实时帧已确认「锁位/熄火」但勾了车窗 ⇒ 收工交给云端 —— 云端收工时台账标「蓝牙+云端」。 */
                var rtConfirmed = false
                var lastErr = ""

                if (afterJob != null) {
                    val j0 = System.currentTimeMillis()
                    val done = withTimeoutOrNull(BLE_CHAIN_WAIT_MS) { afterJob.join(); true } ?: false
                    /* ★ 3.24.34：节奏文案按 chainAck 动态 —— 半死链路走 3s 单采快速通道。
                       ★ 3.26.121：老钥匙改成 10s/20s 两次（只放宽窗口，基准仍是锁车帧）。 */
                    val chainAckNow = chainAckRef?.get() ?: true
                    val rhythmTxt = when {
                        legacy -> LEGACY_RECHECK_AT_MS.joinToString("/") { "${it / 1000}s" } +
                            " 各复核一次（老钥匙不推 0x3D，只认云端；快照须晚于锁车帧）"
                        chainAckNow ->
                            "按 " + RECHECK_AT_MS.joinToString("/") { "${it / 1000}s" } +
                                " 递增退避采样共 $RECHECK_SAMPLES 次"
                        else ->
                            "⚠ 整链 0 回执（链路半死）→ ${RECHECK_AT_MS.first() / 1000}s 首采未确认即云端补发"
                    }
                    log("自动复核（锁车）：联动链${if (done) "已全部执行完成" else "等待超时（${BLE_CHAIN_WAIT_MS}ms）"}" +
                        "（${System.currentTimeMillis() - j0}ms）→ $rhythmTxt（持短命 WakeLock 防息屏断网）")
                } else if (delayMs > 0L && !legacy) {
                    // 没有联动链可等（云端兜底进来的路径）⇒ 沿用用户设定的延时
                    // ★ 3.24.75：老钥匙不在这里等 —— 它固定 10 秒后单采（见 [recheckAt]）。
                    delay(delayMs)
                }

                /* ★★★ 3.23.93：联动链已经跑完，此刻才知道「锁车帧到底发出去没有」。
                   现场（diag-20261115-143346）锁车帧被栈连拒 3 次，台账却因为初值
                   claimOk=true 一路写成「复核成功」，用户看到的就是"锁了但没锁"。
                   ⇒ 用链的真实结果覆盖它。null（链没写/等超时）= 沿用入参。 */
                val claim = claimRef?.get() ?: claimOk
                if (claimRef?.get() == false) {
                    log("自动复核（锁车）：蓝牙联动链报告【锁车这一步没发出去】→ 复核基准记为未成功，云端补发才算数")
                }
                /* ★★★ 3.24.34：链路半死快速通道。联动链整程车机 0 回执 ⇒ 连接大概率已是
                   半开死链（21:18:50 现场：3 帧全发出、0 回执、2 秒后 status=8 断开），
                   蓝牙帧不可能生效，复核只需确认一次「确实没锁上」就补发，不用等满 21s。
                   节奏从 3/6/10/15/21s 共 5 次改成 **3s 单次采样**：未确认 → 立即走补发。 */
                val chainAck = chainAckRef?.get() ?: true
                /* ★★★ 3.26.121（2026-12-05）：老钥匙**只放宽窗口，不放宽基准**。
                   3.24.75 把老钥匙写成 `minTime = now - 30s`，闸门对锁车场景等于没开：
                   锁车 14:46:59、10 秒后采样 → 门槛算成 14:46:39 ⇒ 锁车**之前**
                   20 秒的快照全部合格，旧状态照样拿来判。
                   现在两种钥匙同一基准：`logTs`（锁车帧发出时刻）；时间不够就多等几轮。
                   DK 走原节奏（3/6/10/15/21s × 5；链路半死 = 3s 单采快速通道）。 */
                val recheckAt = when {
                    legacy -> LEGACY_RECHECK_AT_MS
                    chainAck -> RECHECK_AT_MS
                    else -> longArrayOf(RECHECK_AT_MS.first())
                }
                if (!chainAck && !legacy) {
                    log("自动复核（锁车）：⚠ 联动链全程 0 回执（链路半死）→ 复核改快速通道：" +
                        "${recheckAt.first() / 1000}s 首采未确认即云端补发（不再等满 21s）")
                }

                // ★★★ 3.20.69（用户 2026-10-30「锁车联动复核 要确定所有联动动作完成才算成功」）：
                //   判据从「四门已锁就收工」改成「**用户勾选的每一步都达成**才收工」。
                //   实证 diag-20261030-124528（PLATE_0001）：12:40:05 第 1 次采样 0x3D 报四门已锁
                //   ⇒ 旧代码当场 break 收工，而此时车窗正停在 LF=2%/RF=4%（熄火后关窗被下电断电），
                //   复核文案「（已熄火）→ 蓝牙锁车成功，不补发」就这么把留缝的窗判成了成功。
                //   ⇒ 现在：门锁只是其中一步；熄火 / 车窗各自按勾选参与判定，全达成才收工。
                val pickedAll = CredentialManager.lockSteps()
                val baseAt = System.currentTimeMillis()
                /* ★ 3.24.34：快速通道只采 1 次（3s）—— 未确认直接落到补发分支，不连拉 5 次云端。
                   ★ 3.26.121：采样次数直接由节奏数组长度决定（DK 5 / 老钥匙 2 / 半死 1），
                     不再用 if 三目各写一遍，避免改节奏忘了改次数。 */
                val samples = recheckAt.size
                for (i in 1..samples) {
                    /* ★ 3.24.17：递增退避（3/6/10/15/21s），不再固定 2 秒 —— 见 [RECHECK_AT_MS]。 */
                    val atOff = recheckAt.getOrElse(i - 1) { recheckAt.last() }
                    val waitMs = baseAt + atOff - System.currentTimeMillis()
                    if (waitMs > 0L) delay(waitMs)

                    /* ① 新钥匙专享：0x3D 是车机**主动推**的车况真值 —— 不走网络、不受云端
                          同步延迟影响。只认「锁车帧发出之后」收到的 0x3D（[bleLockEvidenceSince]）。
                          老钥匙永远收不到 0x3D ⇒ 恒为 null ⇒ 自动落到 ② 的云端分支。
                          这正是用户要的：「新钥匙直接获取 0x3D，如果没有 0x3D 就和老钥匙一样」。 */
                    val ev = bleLockEvidenceSince(logTs)
                    if (ev != null) {
                        bleEv = ev
                        val evGaps = lockChainGaps(pickedAll, ev)
                        log("自动复核（锁车）：第 $i/$samples 次采样 · 0x3D 已刷新 → " +
                            (if (evGaps.isEmpty()) "联动动作全部达成（命中）"
                            else "未达成【${gapNames(evGaps)}】→ 继续采样"))
                        if (evGaps.isEmpty()) { bleVerdict = ev; break }
                    }

                    /* ①′ 订阅帧实时证据（3.26.49）：0x3D 没刷出来时，用 1~2Hz 连推的
                          0x32/0x23/0x36 实时帧判锁位/熄火（只认锁车帧之后的帧，不吃乐观值）。
                          勾了 windows 时不在此收工 —— 订阅帧没有车窗数据，留给云端。 */
                    val rt = realtimeLockEvidenceSince(logTs)
                    if (rt != null) {
                        bleEv = rt
                        val rtGaps = lockChainGaps(pickedAll, rt)
                        val needCloudWin = pickedAll.contains("windows")
                        val rtFinish = rt.has("locked") && rtGaps.isEmpty() && !needCloudWin
                        /* ★ 3.26.50：实时帧已确认「锁位/熄火」——
                           云端收工时台账如实标「蓝牙+云端」，不再让整条看着像纯云端复核。 */
                        if (rt.has("locked") && rtGaps.isEmpty()) rtConfirmed = true
                        log("自动复核（锁车）：第 $i/$samples 次采样 · 实时帧车况（0x32/0x23/0x36）→ " + when {
                            !rt.has("locked") -> "锁位未上报，继续采样"
                            rtFinish -> "勾选项全部达成（命中）"
                            rtGaps.isEmpty() -> "锁位/熄火已确认，勾了车窗→等云端复核"
                            else -> "未达成【${gapNames(rtGaps)}】→ 继续采样"
                        })
                        if (rtFinish) { bleVerdict = rt; verdictViaLive = true; break }
                    }

                    /* ② 云端：每次都重新触发；minTimeMs 把「锁车之前那一份快照」全挡在外面。
                       ★ 3.26.121：两种钥匙**同一个基准**——logTs（锁车帧时刻），
                       且固定不滚动。3.24.75 老钥匙用的 `now - 30s` 会让锁车前的
                       快照也判成合格，已删（那是关闸门，不是放宽窗口）。 */
                    val minTime = if (logTs > 0L) logTs - RECHECK_CLOCK_SLACK_MS else 0L
                    val x = try {
                        fetchBriefAnyRoute(
                            minTimeMs = minTime,
                            pollMax = if (legacy) LEGACY_CLOUD_POLL else 2)
                    } catch (t: Throwable) {
                        lastErr = t.message ?: t.javaClass.simpleName
                        null
                    }
                    if (x == null) {
                        log("自动复核（锁车）：第 $i/$samples 次采样没取到新鲜车况" +
                            (if (lastErr.isNotBlank()) "（$lastErr）" else ""))
                        continue
                    }
                    b = x
                    // ★ 3.20.69：云端也从「locked 就 break」改成「勾选的每一步都达成才 break」。
                    //   否则云端只要抢先报一句已锁，同样会把没关的窗、没熄的火漏掉。
                    if (lockChainGaps(pickedAll, x).isEmpty()) break
                }

                // ③ 0x3D 已证死「勾选的联动动作全部达成」⇒ 直接收工，云端都不用再判、更不补发。
                //   ★ 3.20.69：能走到这里 = [lockChainGaps] 已为空（一个勾选项都没落下），
                //     不再像旧代码那样"只看 locked 就收工"。文案按用户勾选项动态拼，与云端成功口径一致。
                if (bleVerdict != null) {
                    val bid = bleVerdict
                    val bEngineOn = if (bid.has("engine_on")) bid.optBoolean("engine_on", true) else null
                    val bWinOpen = (bid.opt("windows_open_n") as? Number)?.toInt()
                    val extra = ArrayList<String>(2)
                    if (pickedAll.any { it == "off" || it == "ac_off" } && bEngineOn == false) {
                        extra.add("已熄火")
                    }
                    if (pickedAll.contains("windows") && bWinOpen != null && bWinOpen <= 0) {
                        extra.add("车窗已关")
                    }
                    val extraTxt = if (extra.isEmpty()) "" else "（${extra.joinToString("、")}）"
                    // ★ 3.24.75：复核条目的通道标签 —— 与那条「蓝牙锁车指令已发出」分开
                    //   ★ 3.26.49：证据来自订阅帧实时车况时标「蓝牙复核」（0x3D 与实时帧共用收工分支）
                    val viaTag = when {
                        pickedAll.isEmpty() && verdictViaLive -> "蓝牙复核"
                        pickedAll.isEmpty() -> "0x3D复核"
                        verdictViaLive -> "蓝牙复核·联动"
                        else -> "0x3D复核·联动"
                    }
                    log("自动复核（锁车）：0x3D 确认联动动作全部达成$extraTxt → 蓝牙锁车成功，不补发")
                    if (logTs > 0) writeRecheck(true, viaTag,
                        "自动锁车复核结果：车辆蓝牙锁车成功$extraTxt。")
                    ActionFeedback.autoResult(this@BleScanService, action, true, "车辆蓝牙锁车成功$extraTxt")
                    /* ★★★ 3.24.72（用户 2026-11-21「用户的上锁日志上明明显显的写着车辆已复核
                       ……为什么我们的卡片上不显示呢？复核的情况都出来，说明云端的数据
                       已经拿回来了，为什么不反馈呢？」）：

                       **复核确认的这一份车况，必须当场推给卡片。**

                       本分支走的是 0x3D：车机主动推的真值，比云端快照新、也比它准。
                       但 `BleBriefSink.onBleCondition` 只在 0x3D **到达那一刻**触发，
                       而复核循环里 0x3D 命中就 `break`，云端可能一次都没拉 ——
                       如果到达那一下的推送被合并窗/主线程忙吞掉（或那份 brief 还没合并好），
                       卡片就永远停在旧状态：日志写着「车辆蓝牙锁车成功」，卡片还显示未锁。
                       ⇒ 在这里用**同一份 bleVerdict** 再推一次，幂等（merge 以磁盘为底，
                         只覆盖 BLE_ACTION_KEYS），代价可忽略。 */
                    try {
                        com.qinl.car.pub.BleBriefSink.onBleCondition(
                            bid.toString(), System.currentTimeMillis())
                    } catch (swE: Throwable) { AppLog.swallow("ble.scan:10769", swE) }
                    /* ★ 3.20.70：0x3D 确认全达成 ⇒ 之前那两条"没锁上 / 锁车没做完"的报警一并解除。
                       原来只有云端成功分支会解除 lock_blocked，走 0x3D 快路径收工时报警会一直挂着。 */
                    try { AlarmCenter.clear(this@BleScanService, AlarmCenter.alarmKeyLockBlocked) } catch (swE: Throwable) { AppLog.swallow("ble.scan:10772", swE) }
                    try { AlarmCenter.clear(this@BleScanService, AlarmCenter.alarmKeyLockFailed) } catch (swE: Throwable) { AppLog.swallow("ble.scan:10773", swE) }
                    return@launch
                }
                // ★★★ 3.20.69：云端 5 次都没拉到时，只要 0x3D 已经明确「有哪一步没达成」，
                //   就拿 0x3D 当证据继续往下判、该补发就补发 —— 不许因为没网就放过一个开着的窗。
                //   （0x3D 是车机主动推的实际状态，判「没达成」用它是硬证据；这里只是用它触发补发。）
                val evFallback = bleEv
                if (b == null && evFallback != null && !lockChainGaps(pickedAll, evFallback).isEmpty()) {
                    b = briefMapOf(evFallback)
                    log("自动复核（锁车）：云端没取到新鲜车况 → 改用 0x3D 车况证据继续判" +
                        "（0x3D 已显示【${gapNames(lockChainGaps(pickedAll, evFallback))}】）")
                }
                if (b == null) {
                    /* ★★★ 3.25.10（用户 2026-11-22）：**原因必须带出来**。
                       原来这五种完全不同的故障 —— 手机没网 / 手机到云端超时 / 云端不受理 /
                       车况还是锁车前的旧快照 / 车机彻底没上报 —— 全被压成同一句
                       「云端联网失败」，用户没法自查，售后也没法定位。 */
                    val why = briefErrHuman()
                    log("自动复核（锁车）：复核未成功（$samples 次采样都没拿到新鲜车况：$why）" +
                        if (rtConfirmed) "；锁位/熄火已由实时帧确认，车窗未确认" else "")
                    /* ★★★ 3.26.121（用户 2026-12-05「云端既然获取不到车况，应该重复发一次」）：
                       **取不到车况 ≠ 发不出锁车指令** —— 这是两个互不依赖的接口：
                         · vehicleRealTime*  车机把快照推上云；车机休眠/没联网就是 29 / 超时
                         · 云端锁车下发       走 T-Box 下行通道，**不需要车机上报任何东西**
                       老钥匙现场（QL-20261205-002，PLATE_0044）14:47:14 正是这条：
                       蓝牙 0x07 车机只回「受理」（result=1 不是落锁），0x23 解不出锁态（锁=无），
                       云端 2 轮采样全 29 ⇒ 走到这里直接 return，**补发一次都没发**，车可能一直没锁。
                       ⇒ 现在：车况取不到也补发一次锁车（只补 lock；熄火/车窗没有证据说没做，
                         且原样重发会把已经成功的步骤再做一遍）。 */
                    val unlockedAfter = try { ActionFeedback.lastUnlockOkAt } catch (_: Throwable) { 0L }
                    if (logTs > 0L && unlockedAfter > logTs) {
                        // 3.24.39 硬规则：期间用户已手动解锁 ⇒ 不许把车再锁回去
                        log("自动复核（锁车）：${(unlockedAfter - logTs) / 1000}s 前已手动解锁（晚于本次锁车帧）" +
                            "→ 车况取不到也不补发")
                        if (logTs > 0) writeRecheck(false, "云端复核",
                            "复核作废：期间用户已手动解锁，本次自动锁车不再补发。")
                        return@launch
                    }
                    val trunkOn0 = try { CarStateGate.trunkOpenKnown() } catch (_: Throwable) { null } == true
                    if (trunkOn0) {
                        log("自动复核（锁车）：车况取不到，但后备箱开启中 → 不补发锁车（3.15.50）")
                        if (logTs > 0) writeRecheck(false, "云端复核",
                            "自动锁车复核结果：车况未取到，后备箱开启不补发。")
                        return@launch
                    }
                    log("自动复核（锁车）：车况取不到（$why）→ 云端下发不依赖车机上报，补发一次锁车")
                    val ocMiss = try {
                        CloudLockChain.run(
                            onStep = { m -> log("自动复核补发锁车（车况未取到）：" + m) },
                            guarded = false,
                            only = setOf("lock")
                        )
                    } catch (t: Throwable) {
                        log("自动复核补发锁车（车况未取到）异常：" + (t.message ?: t.javaClass.simpleName))
                        null
                    }
                    if (ocMiss != null && ocMiss.total > 0 && ocMiss.okCount == ocMiss.total) {
                        log("自动复核（锁车）：车况未取到，云端补发锁车已受理 → 按「已补发」落账（仍非已确认）")
                        if (logTs > 0) writeRecheck(false, "云端复核",
                            "自动锁车复核结果：车况未取到（$why），已云端补发锁车一次（云端受理，未确认车已落锁）。",
                            uncertain = true)
                        ActionFeedback.autoResult(this@BleScanService, action, claim,
                            "车况未取到，已云端补发锁车")
                        return@launch
                    }
                    log("自动复核（锁车）：车况未取到，云端补发锁车也没发出去（${ocMiss?.detail ?: "通道不可用"}）")
                    // ★ 3.20.20 场景8：一句话结论（用户审核定案文案），耗时=发出→落笔
                    /* ★★★ 3.25.10：三态。`ok=false + uncertain=claim`
                       ⇒ 帧发出去 = 黄色「未确认」；帧没发出去 = 红色「失败」。
                       不再借 claim 写成绿色「成功」（正文却写"复核未成功"）。
                       ★ 3.26.50：实时帧已确认锁位/熄火时如实带出（勾窗场景云端没拉到
                         ⇒ 只有窗没确认，整体仍是未确认，但不许把蓝牙已确认的部分埋掉）。 */
                    if (logTs > 0) writeRecheck(false, "云端复核",
                        "自动锁车复核结果：指令已发出，但复核未成功（$why）" +
                            if (rtConfirmed) "；锁位/熄火已由蓝牙实时帧确认，车窗未确认。" else "。",
                        uncertain = claim)
                    /* ⚠ 通知与 [ActionFeedback.lastLockOkAt] 仍按 `claim` 走 —— 那个时刻只表示
                       「锁车帧发出去了、人走了」，被 DoorStartWatcher / MediaBtProbe 用来判断
                       "刚锁车离开多久"，不代表云端确认过。 */
                    ActionFeedback.autoResult(this@BleScanService, action, claim, "复核未成功（$why）")
                    /* ★★★ 3.23.93（diag-20261115-143346）：**蓝牙锁车帧确定没发出去 + 云端也复核不了**
                       ⇒ 这次锁车等于根本没做。原来到这一行就静默结束 —— 用户车上没锁、App 一声不吭。
                       现在至少报一条警，并明确告诉他回首页手动补一次。 */
                    if (claimRef?.get() == false) {
                        try {
                            AlarmCenter.raise(
                                this@BleScanService, AlarmCenter.alarmKeyLockFailed,
                                "自动锁车没成功",
                                "蓝牙锁车指令没发出去（链路/写通道被占），云端也连不上、无法复核 —— " +
                                    "请回首页手动锁一次。"
                            )
                        } catch (swE: Throwable) { AppLog.swallow("ble.scan:10864", swE) }
                    }
                    return@launch
                }
                val locked = b["locked"] as? Boolean
                // ★★★ 3.20.39（用户 2026-10-27）：「锁车之后云端复核，一定要把三个状态全部复核出来。」
                //   ⇒ 门锁 / 熄火 / 车窗 **三项无条件全查、全打日志**（勾没勾都查 —— 排查时
                //     "因为没勾所以没看"是最要命的信息缺口）。
                //   ⇒ 但「算不算没达成」「要不要补发」只认**用户勾过的动作**：
                //     「云端发送只发送用户选择的联动动作里面失败的。如果没有选择的动作，不进行重发」。
                val picked = pickedAll      // ★ 3.20.69：与采样期同一份勾选，不会前后判据不一致
                // 熄火那一步用户勾的到底是哪个（off = 熄火帧 / ac_off = 关空调熄火）——
                // 补发必须用**同一个**动作，不能拿 off 去补一个勾了 ac_off 的用户。
                val wantOffStep = when {
                    picked.contains("off") -> "off"
                    picked.contains("ac_off") -> "ac_off"
                    else -> null
                }
                val wantOff = wantOffStep != null
                val wantWin = picked.contains("windows")
                val engineOn = b["engine_on"] as? Boolean
                val winOpen = (b["windows_open_n"] as? Number)?.toInt()
                val winKnown = (b["windows_known"] as? Number)?.toInt() ?: 0
                val skyOpen = b["skylight"] as? Boolean
                val powerGearV = b["powerGear"]

                // ① 三项状态全量打印（不管有没有勾）
                val lockStateTxt = when (locked) { true -> "已锁"; false -> "未锁"; null -> "未上报" }
                val offStateTxt = when (engineOn) { false -> "已熄火"; true -> "未熄火"; null -> "未上报" }
                val winStateTxt = when {
                    winKnown <= 0 -> "未上报"
                    (winOpen ?: 0) <= 0 -> "已关"
                    else -> "开着 ${winOpen} 扇"
                }
                log("自动复核（锁车）：三项状态 —— 门锁=$lockStateTxt（locked=$locked）｜" +
                    "熄火=$offStateTxt（engine_on=$engineOn powerGear=$powerGearV）｜" +
                    "车窗=$winStateTxt（开=${winOpen ?: "—"} 已知=$winKnown 天窗=" +
                    (when (skyOpen) { true -> "开"; false -> "关"; null -> "未上报" }) + "）｜" +
                    "勾选=${picked.ifEmpty { listOf("仅锁车") }.joinToString("+")}" +
                    " 顺序=${CredentialManager.lockOrder()}" +
                    " 数据标记=${if (b["stale"] == true) "旧数据(stale)" else "新鲜"}")

                // ② 只把**勾过且已被证伪没达成**的项收进补发清单。
                //   ★ 3.20.69：判据统一走 [lockChainGaps]（与蓝牙 0x3D 那条路同一份规则），
                //     不再这里手写一遍 —— 两份判据迟早会分叉，这次就是分叉出来的事故。
                //     LinkedHashSet ⇒ 顺序 = lock → off → windows，与链执行顺序同源，补发时不会乱。
                val unmetSteps = lockChainGaps(picked, b)
                val unmet = ArrayList<String>(3)
                if (unmetSteps.contains("lock")) unmet.add("没锁上")
                if (unmetSteps.contains("off") || unmetSteps.contains("ac_off")) unmet.add("没熄火")
                if (unmetSteps.contains("windows")) unmet.add("窗没关(${winOpen ?: "?"} 扇)")

                // ★ 判"全部达成"的门槛从 `unmet.isEmpty() && judged` 收紧成 `locked == true`：
                //   门锁没取到（locked=null）时**不许**顺势报成功 —— 那正是 3.20.24 误报的老路。
                if (unmet.isEmpty() && locked == true) {
                    /* ★★★ 3.26.176（工单 QL-20261209-010 实锤）：怠速发电态判定盲区兜底。
                       背景：老钥匙联动「熄火」步蓝牙发的是 0x08 关空调（3.24.34：legacy 车机
                       不认 0x09，发必然无回执），真熄火设计上靠「复核判未达成 → 云端兜底整链」。
                       但复核判据是 engine_on（powerGear 推出）—— DM-i 混动**怠速发电态**
                       powerGear 恒 OFF 但发动机在转（diag-20261209-191039 全程实锤）：
                       复核判「已熄火达成」→ 云端兜底永远不触发 → 发动机一直转，
                       台账还报「已熄火 成功」= 谎报。
                       已全量验证（本地 348 文件 + 服务器 2.6 万日志）：powerGear=1/
                       engineStatus=0/vehicleState=0/1/2/speed=0 在怠速发电与正常停放
                       **完全一致** —— 云端车况没有任何字段能识别这个态，判据路线判死。
                       修法（不依赖判据）：老钥匙 + 勾了「熄火」（off，不是 ac_off）的联动，
                       复核判成功后**无条件补发一次云端熄火**。3.26.188 定案（用户两次拍板）：
                       账户域 off 一律只发关空调（CLOSEAIR），车端自动下电；不发下电指令。 */
                    if (wantOffStep == "off" &&
                        (try { com.qinl.car.pub.CredentialManager.keyFamily() } catch (_: Throwable) { "unknown" }) == "legacy" &&
                        (try { com.qinl.car.pub.cloud.CloudRoute.ready() } catch (_: Throwable) { false })
                    ) {
                        log("自动复核（锁车）：老钥匙联动勾了熄火 → 补发云端熄火=只发关空调（CLOSEAIR），车端自动下电")
                        try {
                            val t0 = System.currentTimeMillis()
                            com.qinl.car.pub.cloud.CloudRoute.command("off", emptyMap())
                            CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                                ts = System.currentTimeMillis(), action = "off", cn = "熄火",
                                via = "云端·联动补发", ok = true,
                                detail = "联动熄火步补发云端熄火（只发关空调 CLOSEAIR，车端将自动下电；不下发熄火指令）",
                                costMs = System.currentTimeMillis() - t0,
                                trigger = "自动", rssi = rssiForLog(),
                                phone = CmdLogStore.phoneState(this@BleScanService)))
                        } catch (e: Throwable) {
                            log("自动复核（锁车）：云端熄火补发失败：" + (e.message ?: e.javaClass.simpleName) + "（锁车已成功，不影响本次结果）")
                        }
                    }
                    log("自动复核（锁车）：三项全部达成（门锁=$lockStateTxt 熄火=$offStateTxt 车窗=$winStateTxt）" +
                        "→ 成功，不再发送")
                    // ★ 3.20.20 场景1/4/5：一句话结论。勾了联动步骤才带括号，括号按勾选项动态拼。
                    //   ★ 3.20.40 回退：上一版这里无条件 `add("已锁")`，结果对「只锁车」的用户
                    //   （= 大多数老用户）把定案文案「车辆蓝牙锁车成功。」改成了「…成功（已锁）。」——
                    //   语义重复、且动了 3.20.20 审过的文案。日志核对：
                    //     10-27 20:07:38 / 20:36:01 / 21:47:21 三条都是光杆结论（没勾联动），
                    //     10-26 13:27:48 才是「（已熄火、车窗已关）」。恢复原判据即可，三项已在上一条日志全打。
                    val okParts = ArrayList<String>(2)
                    if (wantOff && engineOn == false) okParts.add("已熄火")
                    if (wantWin && (winKnown <= 0 || (winOpen ?: 0) <= 0)) okParts.add("车窗已关")
                    val extra = if (okParts.isEmpty()) "" else "（${okParts.joinToString("、")}）"
                    /* ★★★ 3.26.50（用户 2026-11-25「复核有蓝牙车况为什么还是走的云端」）：
                       勾了车窗时窗数据只有云端快照有（订阅帧 0x23 是门开合、0x32 是锁位、0x36
                       是档位，都没有窗）⇒ 收工必然在云端分支，台账原来跟着写「云端复核·联动」
                       —— 但锁位/熄火其实 3s 首采就被实时帧确认过了（diag-20261125-004200
                       :1443 实锤），标签不反映就是误导。实时帧确认过 ⇒ 如实标「蓝牙+云端」。 */
                    val viaTag = when {
                        (wantOff || wantWin) && rtConfirmed -> "蓝牙+云端复核·联动"
                        wantOff || wantWin -> "云端复核·联动"
                        else -> "云端复核"
                    }
                    if (logTs > 0) writeRecheck(true, viaTag,
                        "自动锁车复核结果：车辆蓝牙锁车成功$extra。")
                    ActionFeedback.autoResult(this@BleScanService, action, true, "车辆蓝牙锁车成功$extra")
                    /* ★ 客户需求（2026-10-29）：锁车**确认成功** ⇒ 上一次"车没锁上"的报警自动解除。
                       （只清报警不等于清台账 —— 台账是历史记录，各管各的。） */
                    try { AlarmCenter.clear(this@BleScanService, AlarmCenter.alarmKeyLockBlocked) } catch (swE: Throwable) { AppLog.swallow("ble.scan:10946", swE) }
                    // ★ 3.20.70：复核确认全达成 ⇒ 之前"锁车没做完"的报警也一并解除。
                    try { AlarmCenter.clear(this@BleScanService, AlarmCenter.alarmKeyLockFailed) } catch (swE: Throwable) { AppLog.swallow("ble.scan:10948", swE) }
                    return@launch
                }
                if (unmet.isEmpty() && locked == null) {
                    log("自动复核（锁车）：三项里门锁态没上报（熄火=$offStateTxt 车窗=$winStateTxt）" +
                        "→ 不下结论、保留原结论（不补发）")
                    return@launch
                }
                val unmetTxt = unmet.joinToString("、")
                /* ★★★ 3.24.39（用户 2026-11-19「全改」，diag-20261119-074305 42:01 现场）：
                   **复核不许把用户刚手动解开锁的车又锁回去。**

                   现场：41:02 靠近时误判锁车（云端「far 已执行过」跳过，其实一帧没发）
                   → 41:34 用户手动解锁 → 42:01 这轮复核拉车况，看到「未锁 / 未熄火」
                   （正是他 27 秒前手动解的）⇒ 判「锁车失败」⇒ **补发 lock + off**：
                   人正要上车，车被重新锁上并熄火。

                   判据：解锁成功时刻晚于**本次锁车帧时刻**（logTs）⇒ 中间状态已被人为改写，
                   「锁没锁上」这个问题本身失效 —— 直接作废，不补发、不报警、不播失败音。 */
                val unlockAfterLock = try { ActionFeedback.lastUnlockOkAt } catch (_: Throwable) { 0L }
                if (logTs > 0L && unlockAfterLock > logTs) {
                    log("自动复核（锁车）：${(unlockAfterLock - logTs) / 1000}s 前已手动解锁（晚于本次锁车帧）" +
                        "→ 复核作废，不补发（3.24.39：不能把用户刚解开的车再锁上）")
                    writeRecheck(false, "云端复核",
                        "复核作废：期间用户已手动解锁，本次自动锁车不再补发。")
                    return@launch
                }
                // ★ 3.15.50：后备箱开启中绝不补发锁车（复核独立判，不经过 gate）
                val trunkOn = when {
                    b["trunk_open"] != null -> b["trunk_open"] == true
                    else -> try { CarStateGate.trunkOpenKnown() } catch (_: Throwable) { null } == true
                }
                if (trunkOn) {
                    log("自动复核（锁车）：$unmetTxt，但后备箱开启中 → 不补发锁车")
                    // ★ 3.20.20 场景9：一句话结论
                    if (logTs > 0) writeRecheck(false, "云端复核",
                        "自动锁车复核结果：$unmetTxt，后备箱开启不补发。")
                    ActionFeedback.autoResult(this@BleScanService, action, false, "$unmetTxt，后备箱开启不补发")
                    // ★★★ 3.20.70（用户 2026-10-30「改」）：复核**已确认**没达成 ⇒ 必须报警。
                    //   `alarmKeyLockFailed` 此前只有定义、全项目零调用 —— 复核失败只会发一条
                    //   静默的「动作反馈」通知（3 秒就没人看了），人已经走远，根本不知道车没锁好。
                    //   ⚠ 只报"已确认"的（unmet 里有硬证据）；"未确认/没上报"那条路（上面 `locked == null`
                    //     ／下面联网失败）一律不报 —— 3.15.17 循环响铃被投诉就是拿未确认当失败。
                    try {
                        AlarmCenter.raise(
                            this@BleScanService, AlarmCenter.alarmKeyLockFailed,
                            lockFailTitle(unmetSteps),
                            "缺少：$unmetTxt。后备箱开着，已停止补发 —— 关好后回 App 首页点「锁车」补一次。"
                        )
                    } catch (swE: Throwable) { AppLog.swallow("ble.scan:10997", swE) }
                    return@launch
                }
                // ★★★ 3.20.39：补发**只发失败的那几步**（`only = unmetSteps`），不做整链重发。
                //   整链重发会把已经成功的步骤再做一遍 —— 既慢，还可能把刚锁上的车重新唤醒 /
                //   把用户没勾的动作顺手做了（直接违背"没选择的动作不重发"）。
                log("自动复核（锁车）：复核发现【$unmetTxt】→ 只补发【${unmetSteps.joinToString("+")}】" +
                    "（只补勾过且失败的动作，没勾的不重发）")
                // ★ 3.16.87：兜底 guarded=false —— 复核已证实没达成，防风控的 10 秒重复门
                //   不许把这一刀拦死在入队之前（只放开自动兜底这一条）。
                val oc = CloudLockChain.run(
                    onStep = { m -> log("自动复核补发锁车：" + m) },
                    guarded = false,
                    only = unmetSteps
                )
                // ⚠ 只补窗/熄火时链里没有 lock 步 ⇒ `oc.keyOk` 恒 false，那是"没跑"不是"失败"。
                //   所以整体成败按「要补的项有没有全部成功」判，锁车本身单看 locked。
                //   ★ 3.20.40 修（老用户核查发现）：原来写的是 `locked == true`，但这一支可能是
                //   「locked 未上报 + 勾了熄火且没熄火」（unmet 非空、locked=null）——
                //   此时只补熄火成功也会因为 `locked == true` 为假被记成**失败**。
                //   门锁没取到 ≠ 门锁没锁上，按「未被证伪」处理：locked==true 或 null 都不算失败。
                val allOk = oc.total > 0 && oc.okCount == oc.total
                val lockFinalOk = if (unmetSteps.contains("lock")) oc.keyOk else (locked != false)
                log("自动复核补发锁车 → ${if (allOk) "补发项全部成功" else "补发有失败"}：${oc.detail}")
                if (lockFinalOk) { setLastReportedState("far"); markAutoLockAt() }
                // ★ 3.20.20 场景6/7：一句话结论，按「门锁本身成没成」分流。
                val endTxt = if (allOk) "成功。" else "失败（${oc.detail}）。"
                val missTxt = unmetSteps.filter { it != "lock" }
                    .map { if (it == "windows") "车窗未关" else "未熄火" }
                    .joinToString("、")
                val detailTxt = if (!unmetSteps.contains("lock")) {
                    "自动锁车复核结果：车辆已锁，${missTxt}，云端补发$endTxt"
                } else {
                    // ★★★ 3.20.45（用户 2026-10-28）：原来这里写「车辆蓝牙锁车失败」——
                    //   **这是编的**。我们只知道「$RECHECK_SAMPLES 次采样（0x3D + 云端）都没
                    //   确认到已锁」，并不知道蓝牙那条指令到底执行没执行：
                    //     · 新钥匙：0x3D 没在锁车后刷新过 ⇒ 车机压根没报，不是"失败"；
                    //     · 老钥匙：0x3D 恒无 ⇒ 只有云端一个信息源，车云同步慢就必然"未确认"。
                    //   实测 16:40:27 蓝牙当秒就锁上了，云端 8 秒后才追上，旧文案把成功写成失败。
                    //   现在只陈述观测到的事实 + 做了什么，不再替蓝牙下结论。
                    "自动锁车复核结果：${samples} 次采样未确认已锁，云端补发锁车$endTxt"
                }
                if (logTs > 0) writeRecheck(lockFinalOk && allOk, "云端复核", detailTxt)
                ActionFeedback.autoResult(this@BleScanService, action, lockFinalOk && allOk,
                    detailTxt.removePrefix("自动锁车复核结果："))
                // ★★★ 3.20.70：补发结果与报警联动 —— 全成 ⇒ 解除；发了但没全成 ⇒ 报警。
                //   `oc.total == 0` = 一条都没发出去（通道不可用）⇒ 属于**未确认**，不许报警。
                if (lockFinalOk && allOk) {
                    try { AlarmCenter.clear(this@BleScanService, AlarmCenter.alarmKeyLockFailed) } catch (swE: Throwable) { AppLog.swallow("ble.scan:11045", swE) }
                } else if (oc.total > 0) {
                    try {
                        AlarmCenter.raise(
                            this@BleScanService, AlarmCenter.alarmKeyLockFailed,
                            lockFailTitle(unmetSteps),
                            "缺少：$unmetTxt。已自动补发一次仍未成功（${oc.detail}）—— 请回 App 首页手动补一次。"
                        )
                    } catch (swE: Throwable) { AppLog.swallow("ble.scan:11053", swE) }
                } else {
                    log("自动复核（锁车）：补发一条都没发出去（通道不可用）→ 属未确认，不报警")
                }
            } catch (t: Throwable) {
                log("自动复核异常（锁车）：" + (t.message ?: t.javaClass.simpleName))
            } finally {
                // ★ 3.24.17：复核结束必放锁（带超时的锁到期也会自动放，这里只是提前收）
                try { if (recheckWl?.isHeld == true) recheckWl.release() } catch (swE: Throwable) { AppLog.swallow("ble.scan:11061", swE) }
            }
        }
    }

    /**
     * ★ 3.24.17：复核窗口专用的短命 WakeLock。
     *
     * 只在 [`scheduleLockRecheck`] 的协程里持有（最长 40s，正常 21s 就结束）。
     * 为什么需要：息屏后系统先进 WiFi 省电、再进 Doze，`UnknownHost` 就是那个过程的症状 ——
     * 而那 21 秒恰好是"人锁完车把手机塞回兜里"的时刻。持锁能保证 CPU 不被挂起，
     * 让五次采样都真的跑完（而不是被 Doze 折叠成一次）。
     */
    @android.annotation.SuppressLint("WakelockTimeout")
    private fun acquireRecheckWakeLock(): android.os.PowerManager.WakeLock? = try {
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "qinl:lockRecheck")?.also {
            it.setReferenceCounted(false)
            it.acquire(40_000L)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * ★★★ 3.20.69（用户 2026-10-30「锁车联动复核 要确定所有联动动作完成才算成功」）
     *
     * 锁车联动复核的**唯一判据** —— 蓝牙 0x3D 与云端车况共用同一份规则，
     * 不再各判各的（这次的事故就是两条路判据分叉：云端会查车窗、蓝牙只看门锁）。
     *
     * @return 「用户勾选过、且已被证伪没达成」的步骤 id 集合（`lock` / `off` / `ac_off` / `windows`）。
     *         空集 = 勾选的每一步都达成，**或者该项数据源本来就没上报**。
     *
     * 三条规则，每条都对应一次实锤：
     *   1. 门锁：`locked == false` 才算没锁上；`null`（没上报）不判 —— 3.20.39 PLATE_0009 的教训。
     *   2. 熄火：勾了 off / ac_off 且 `engine_on == true` 才算没熄火；`null` 不判。
     *   3. 车窗：勾了 windows、车况确实报了四窗（`winKnown > 0`）、且还有扇数开着（`winOpen > 0`）
     *      才算没关。`winKnown == 0` = 这车没有这个数据源，不判 —— 否则没有窗数据的老车型
     *      每次锁车都会被判"未达成"，那是把**数据缺失**误判成**执行失败**。
     *
     * ⚠ 本函数只回答"有没有被证伪"，**不回答"能不能算成功"**。调用方判成功还另需
     *   `locked == true`（3.20.39 收紧的那条），两者缺一不可 —— 门锁没上报时不许顺势报成功。
     */
    private fun lockChainGaps(
        picked: List<String>,
        locked: Boolean?,
        engineOn: Boolean?,
        winKnown: Int,
        winOpen: Int?,
    ): LinkedHashSet<String> {
        val gaps = LinkedHashSet<String>(3)
        if (locked == false) gaps.add("lock")
        if (engineOn == true) {
            when {
                picked.contains("off") -> gaps.add("off")
                picked.contains("ac_off") -> gaps.add("ac_off")
            }
        }
        if (picked.contains("windows") && winKnown > 0 && (winOpen ?: 0) > 0) gaps.add("windows")
        return gaps
    }

    /** 0x3D 帧版（键名与云端 brief 同构，见 `BleDirectSession.buildBrief`）。 */
    private fun lockChainGaps(picked: List<String>, o: JSONObject): LinkedHashSet<String> =
        lockChainGaps(
            picked,
            o.optBoolean("locked", false),
            if (o.has("engine_on")) o.optBoolean("engine_on", true) else null,
            (o.opt("windows_known") as? Number)?.toInt() ?: 0,
            (o.opt("windows_open_n") as? Number)?.toInt(),
        )

    /** 云端 brief 版。 */
    private fun lockChainGaps(picked: List<String>, m: Map<String, Any?>): LinkedHashSet<String> =
        lockChainGaps(
            picked,
            m["locked"] as? Boolean,
            m["engine_on"] as? Boolean,
            (m["windows_known"] as? Number)?.toInt() ?: 0,
            (m["windows_open_n"] as? Number)?.toInt(),
        )

    /** 步骤 id → 人话（日志里的未达成清单）。 */
    private fun gapNames(steps: Collection<String>): String = steps.joinToString("、") {
        when (it) {
            "lock" -> "没锁上"
            "windows" -> "窗没关"
            "off", "ac_off" -> "没熄火"
            else -> it
        }
    }

    /**
     * ★ 3.20.70：锁车复核失败的报警标题（[AlarmCenter.alarmKeyLockFailed]）。
     *   门本身没锁上 = 最严重，标题直说「车没锁上」；只有窗/熄火没做完 = 「锁车没做完」。
     */
    private fun lockFailTitle(steps: Collection<String>): String =
        if (steps.contains("lock")) "车没锁上" else "锁车没做完"

    /** 0x3D 帧 → 与云端 brief 同构的 Map（云端拉不到时拿它继续判 / 补发）。 */
    private fun briefMapOf(o: JSONObject): Map<String, Any?> {
        val m = HashMap<String, Any?>(o.length())
        for (k in o.keys()) m[k] = o.opt(k)
        return m
    }

    /**
     * ★★★ 3.20.25（用户 2026-10-26「把车复合时间放出来，让用户自己填写」）：
     * 锁车云端复核延时 = 高级设置里的用户值（[AdvancedConfig] `auto.recheckLockMs`，默认 3000ms）。
     * 越界一律夹回 500~20000ms —— 防手写 prefs 塞进 0（等于不复核）或一小时（等于永远延迟）。
     */
    private fun lockRecheckDelayMs(): Long =
        try { AdvancedConfig.long("auto.recheckLockMs").coerceIn(500L, 20_000L) }
        catch (_: Throwable) { 3_000L }

    /**
     * ★★★ 3.20.45（用户 2026-10-28「新钥匙直接获取 0x3D，如果没有 0x3D 就和老钥匙一样」）：
     * 取「锁车帧发出之后」收到的蓝牙车况（0x3D），没有就返回 null。
     *
     * ## 为什么这样判就是天然分型，不需要显式 `hasDk`
     *   · 车机只在**新钥匙**（`authProto=1` + `hasDk=true`）认证通过的会话里推 0x3D；
     *     老钥匙认证后蓝牙侧静默，`0x3D` 零条（2026-10-28 实测 10 台：
     *     74 条 0x3D 全在 3 台新钥匙车上，老钥匙 3 台全 0）。
     *   · 所以「[lastCarConditionAt] 在 [sinceMs] 之后」这个条件，在新钥匙车上会成立，
     *     在老钥匙车上**永远不成立**（时间戳停在 0 或很早的值）⇒ 自动返回 null
     *     ⇒ 调用方落到云端分支，与改造前行为一致。
     *   · 反过来，新钥匙车如果这次没收到 0x3D（链路没 LIVE 等）也返回 null，同样落云端。
     *     **不猜、不补值**。
     *
     * ## 为什么可以用它当锁车证据（与 3.20.39 删掉的「回执捷径」不是一回事）
     *   · 3.20.39 删的是 **0x07 回执** `result=1` —— 那只是「车机受理」（PLATE_0009 实证：
     *     回执成功但云端四门锁全 1，车根本没锁上）。
     *   · 这里读的是 **0x3D 车况帧里的锁位**（`BtJniUtils.isDoorLockLocked`，1=未锁 2=已锁），
     *     是车机**主动上报的实际锁态**，正是复核要的那个事实。
     *
     * @return 含 `locked` 等键的 brief（键名与云端 brief 同构，见 `buildBrief`）；
     *         null = 没有可用的 0x3D 证据。
     */
    private fun bleLockEvidenceSince(sinceMs: Long): JSONObject? {
        return try {
            if (sinceMs <= 0L) return null
            val at = BleDirectSession.lastCarConditionAt
            if (at <= 0L || at < sinceMs) return null
            val js = BleDirectSession.latestBriefJson ?: return null
            val o = JSONObject(js)
            // `buildBrief` 只在 `isDoorLockLocked` 判得出来时才写这个键 —— 没有就是判不出，不猜。
            if (!o.has("locked")) return null
            o
        } catch (_: Throwable) { null }
    }

    /**
     * ★★★ 3.26.49（用户 2026-11-25「为什么现在解锁锁车复核都用的云端」）：
     * 订阅帧实时车况当锁车复核证据（0x32 锁位 + 四源电源挡位）。
     *
     * ## 背景（diag-20261125-000818 实锤）
     *   复核证据源原来只认 0x3D，而 0x3D 在现车上基本命不中：
     *   问车机不答（实测 4 次 0 回应）、车机主动推要 12.5 分钟一次 ——
     *   锁车后 `lastCarConditionAt` 停在锁车前 ⇒ [bleLockEvidenceSince] 恒 null
     *   ⇒ 每次复核都落到云端 3/6s 采样（台账永远写「云端复核·联动」，costMs 9752ms）。
     *   而 3.26.08 起订阅帧 0x23/0x32/0x36 是 1~2Hz 连推的车况实时根 ——
     *   复核却一口不吃，等于把「蓝牙车况秒回」的优势全让给了云端。
     *
     * ## 证据构造（键名与云端 brief 同构，直接复用 [lockChainGaps] 判据）
     *   · `locked`    = [CarStateGate.lockLiveSince]（0x32 真值，只认锁车后的帧，
     *                   不吃 markLocal 乐观值）；
     *   · `engine_on` = [CarStateGate.powerOffSince]（四源，只认锁车后的帧）；
     *   · **不写** `windows_known` / `windows_open_n` —— 订阅帧没有窗数据，
     *     lockChainGaps 里窗项按「数据缺失不判」跳过；勾了 windows 的收工拦截在调用侧做。
     *
     * ## 为什么锁位判不出就不给证据（而不是给半份）
     *   [bleVerdict] 收工分支的兜底（`bleEv`）在云端拉不到时会继续判并可能触发补发 ——
     *   半份证据（只有熄火没有锁位）`locked` 键缺失会被 optBoolean("locked", false)
     *   当成 false ⇒ 无端把「云端没拉到」升级成「补发锁车」。老钥匙（无 0x32）
     *   在这里恒返回 null，复核路径与 3.24.75 定案一字不差。
     */
    private fun realtimeLockEvidenceSince(sinceMs: Long): JSONObject? {
        if (sinceMs <= 0L) return null
        return try {
            val lock = com.qinl.car.pub.CarStateGate.lockLiveSince(sinceMs) ?: return null
            val o = JSONObject()
            o.put("locked", lock)
            val off = com.qinl.car.pub.CarStateGate.powerOffSince(sinceMs)
            if (off != null) o.put("engine_on", !off)
            o
        } catch (_: Throwable) { null }
    }

    /**
     * ★ 3.20.45：只服务「云端兜底路径」（没有联动链可等）。主动锁车路径已改用固定采样节奏，
     * 见 [scheduleLockRecheck]；本函数保留作历史实现（[BleDirectSession.lastAckOkAt] 仍由收帧侧维护）。
     */
    @Suppress("unused")
    private suspend fun awaitAckOrDelay(cmd: Int, logTs: Long, maxMs: Long): Long {
        if (logTs <= 0L) { delay(maxMs); return 0L }
        val step = 100L
        var waited = 0L
        while (waited < maxMs) {
            val at = try { BleDirectSession.lastAckOkAt(cmd) } catch (_: Throwable) { 0L }
            if (at >= logTs) return at
            delay(step)
            waited += step
        }
        return try {
            val at = BleDirectSession.lastAckOkAt(cmd)
            if (at >= logTs) at else 0L
        } catch (_: Throwable) { 0L }
    }


    /* ★ 3.15.17（#228，用户 2026-10-10「删除锁车失败警告」）：
       原 3.14.130 的「锁车后 60 秒云端复核 + 没锁上就循环响铃 + 通知栏告警」整条链路已删除
       （`scheduleLockVerify` / `queryLockedFromCloud` / `startLockAlarm` / `lockAlarmSoundAllowed`
        / `stopLockAlarm` / `buildLockAlarmNotification` 六个函数一并移除）。
       为什么删：
         · 复核读的是**云端车况**，而车机上报有滞后 —— 锁车后 60 秒车上还没把新状态推上去时，
           拿到的是上一帧的 `locked=false` ⇒ **把「其实锁上了」报成「没锁上」**，误报率高；
         · 锁车结果本来就进控制台账（CmdLogStore）和通知栏状态/日志，用户看得到，
           不需要再来一声循环铃把人吵醒。
       保留：锁车成功/失败照旧记录与显示；只是不再有独立的「告警铃 + 告警通知」。
       注：老用户手机里已建过的 `qinl_lock_alarm` 渠道会自然闲置（不再有人往里发通知）。 */

    /* ★ 3.15.17（#228）：startLockAlarm / lockAlarmSoundAllowed / stopLockAlarm /
       buildLockAlarmNotification 四个函数随「锁车告警」整条链路删除（原因见上方说明）。 */

    private fun lastReportedState(): String =
        try {
            statePrefs.getString(KEY_LAST_REPORTED_STATE, "") ?: ""
        } catch (t: Throwable) {
            ""
        }

    /** ★ 3.14.126：动作链转向时清掉「上次已上报状态」，避免新方向被「状态未变」护栏挡下。 */
    private fun lastReportedStateClear() {
        try { statePrefs.edit().remove(KEY_LAST_REPORTED_STATE).commit() } catch (swE: Throwable) { AppLog.swallow("ble.scan:11295", swE) }
        // ★ 3.15.108：动作链转向（如走近解锁）时一并清掉锁车冷却 ——
        //   「人走远→锁→人走近→解→人又走远」是完整的新意向，旧冷却不该挡住新的锁车。
        try { statePrefs.edit().remove(KEY_LAST_AUTO_LOCK_AT).commit() } catch (swE: Throwable) { AppLog.swallow("ble.scan:11298", swE) }
    }

    /**
     * ★★★ 3.20.58：把「上次已上报状态」退回**未上报**。
     *
     * 与 [lastReportedStateClear] 的分工：那个是「动作链转向」（人真的换了方向），会连带清掉
     * 自动锁车冷却；这里是「本次动作根本没发出」（帧没写出去），只该退掉它冒充的那个状态。
     *
     * 为什么必须退：`setLastReportedState("near")` 是主链在帧写出**之前**就写下的（主链不能等，
     * 一等就违背「立即反馈」）；帧没写出去时它就变成假状态，会把**下一次**走近判成「状态未变」跳过。
     *
     * ★ 3.26.208（审查 4-3）：`setLastReportedState("near")` 还会无条件 [clearAutoLockCooldown]
     *   （3.16.54 口径「上报 near ⇒ 上次锁车冷却作废」）—— 帧没写出去时这个「作废」就是纯误伤：
     *   冷却没了，人随即走远，防重复锁车闸不再生效，立刻再跑一遍锁车链。
     *   所以回滚要把调用方传入的快照 [autoLockAtBefore] **原样写回**：
     *   写回旧时刻 = 冷却窗口原封不动继续走完，才是注释承诺的「不碰」。
     *   0 表示本来就没冷却，**不凭空造**（不能写成 now，否则白造一个 60s 闸）。
     */
    private fun rollbackReportedState(autoLockAtBefore: Long = 0L) {
        try { statePrefs.edit().remove(KEY_LAST_REPORTED_STATE).commit() } catch (swE: Throwable) { AppLog.swallow("ble.scan:11312", swE) }
        if (autoLockAtBefore > 0L) {
            try { statePrefs.edit().putLong(KEY_LAST_AUTO_LOCK_AT, autoLockAtBefore).commit() } catch (swE: Throwable) { AppLog.swallow("ble.scan:11313", swE) }
            log("自动解锁失败回滚：恢复上次自动锁车冷却（原时刻 " +
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(autoLockAtBefore)) + "）")
        }
    }

    /**
     * ★ 3.14.113：给控制记录用的**有效**信号值。
     *   真实 BLE RSSI 恒为负；无样本（[RSSI_NO_SAMPLE]）/ 无效哨兵 / 正数一律记 0
     *   （界面显示成「--」），不把失真值写进台账误导判断。
     */
    private fun rssiForLog(): Int = if (lastRssi in RSSI_CONN_VALID_MIN..-1) lastRssi else 0

    /**
     * ★★★ 3.20.82：**任何给人看的地方唯一的 RSSI 文案入口**。
     *
     * 无样本就说「无读数」—— 不许把 `-100` / `Int.MIN_VALUE` 拼进句子。
     * 通知栏、动作反馈、诊断行全走它，改文案只改这一处。
     */
    private fun rssiText(v: Int): String = if (v in RSSI_CONN_VALID_MIN..-1) "$v dBm" else "无读数"

    private fun setLastReportedState(v: String) {
        try {
            statePrefs.edit().putString(KEY_LAST_REPORTED_STATE, v).commit()
        } catch (t: Throwable) {
            log("状态记忆没能写入（不影响本次控车，但重启后可能重复上报）")
        }
        // ★ 3.16.54：任何路径上报「已解锁」⇒ 上一次锁车的防重复冷却作废
        //   （蓝牙直控 / 云端兜底 / 5 秒复核改判，全部汇聚在这个写入口）。
        if (v == "near") clearAutoLockCooldown("上报 near（解锁成功/状态校准）")
    }

    /** ★ 3.15.108：记下「刚刚成功自动锁车」的时刻（[LOCK_COOLDOWN_MS] 冷却的写入侧）。 */
    /**
     * ★ 3.16.44：当前手机网络状态（一句话）。
     *  用途：控车失败台账里写明「蓝牙失败那一刻手机到底有没有网」——
     *  现场（PLATE_0002 16:32:26）云端兜底 0.0s 报「解析不了域名」，
     *  文案让用户「检查 WiFi/移动数据」，其实连真实状态都没看就甩锅了。
     *  有这一条，用户/作者一眼分清「真没网」vs「DNS 没起来（等一下就好）」。
     */
    private fun netStateText(): String = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val n = cm?.activeNetwork
        if (n == null) "无可用网络"
        else {
            val cap = cm.getNetworkCapabilities(n)
            when {
                cap == null -> "网络未就绪"
                cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi已连"
                cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "数据已连"
                else -> "有网络(其他传输)"
            }
        }
    } catch (_: Throwable) { "网络状态未知" }

    /**
     * ★★★ 3.23.45：手机当前是否**真的能上网**（不是"链路连着"）。
     *
     * 为什么不能只看 `activeNetwork != null`：diag-20261114-082739 里
     * `linkUp=true` 但 `ssid=<unknown>`、`rssi=-127` —— WiFi 连着，没有外网。
     * 这种状态 `activeNetwork` 非空、`TRANSPORT_WIFI` 也有，但云端一定失败。
     * `NET_CAPABILITY_VALIDATED` 是系统真的探测过（能解析/能连通）才置位，正对场景。
     *
     * 拿不到（无网 / 无能力 / 异常）一律当 false ⇒ 调用方不跳过蓝牙。
     * 这是保守方向：多试一次蓝牙最多白等一次超时，跳过蓝牙却是直接锁不上车。
     */
    private fun netValidated(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return false
            val n = cm.activeNetwork ?: return false
            val cap = cm.getNetworkCapabilities(n) ?: return false
            cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Throwable) {
            false
        }
    }

    private fun markAutoLockAt() {        try {
            statePrefs.edit().putLong(KEY_LAST_AUTO_LOCK_AT, System.currentTimeMillis()).commit()
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:11390", swE) }
    }

    /**
     * ★★★ 2026-09-29 本地化：门禁事件**不再上报服务器让服务器去控车**，
     *   App 自己直接下发（BydLocal → 比亚迪云）。
     *
     *   原来这一步是 `ServerApi.reportEvent(state, rssi, mac)`：
     *   把「我靠近了 / 走远了」告诉服务器，由服务器跑它的动作链（chain 数组）。
     *   服务器整条砍掉之后，动作链没有落点了，所以这里改成往 [CloudCmdQueue]
     *   提交一条 lock / unlock —— 与手动点按钮**完全同一条链路**，
     *   排队、30 秒超时、云端业务码翻译全都照样享受到。
     *
     *   蓝牙直控成功时**不会**走到这里（见 autoAction）：直控优先，这里是兜底。
     */
    private suspend fun reportGate(state: String, bleFailed: Boolean = false, bleWhy: String? = null) {
        // ★★★ 3.20.82：这里原来是 `val rssi = targetRssi`，而 targetRssi 初值 -100、
        //   非法帧写 RSSI_INVALID(100) ⇒ 日志里出现过「自动解锁 开始下发（RSSI=-100）」
        //   这种**根本没采到**的读数。现在只在真有效时带数字，否则明写「无」。
        val rssi = if (targetRssi in -127..-1) targetRssi else RSSI_NO_SAMPLE
        // ★★★ 3.14.116（用户 2026-10-04 定案「熄火 → 关窗 → 锁车 联动」，★3.14.194 起去掉关空调）：
        //   自动落锁（走远）不再单发一条 lock —— 改跑云端联动链（见 CloudLockChain）。
        //   单条 LOCKDOOR 正是用户看到的「远离自动落锁只下发一个命令」的根因。
        if (state == "far") {
            val phoneSt = CmdLogStore.phoneState(this@BleScanService)
            val t0 = System.currentTimeMillis()
            val oc = com.qinl.car.pub.CloudLockChain.run(onStep = { m -> log("自动锁车：" + m) })
            val good = oc.keyOk
            val d = oc.detail
            log("自动锁车 → ${if (good) "成功" else "失败"}：$d")
            // ★ 锁车**确认成功**才记「已锁」—— 免得没锁上却把状态记成 far，下次走远被静默跳过。
            if (good) {
                setLastReportedState("far")
                markAutoLockAt()
            }
            // ★★★ 3.20.20 场景10/11（用户审核定案）：云端直发也是一句话结论，
            //   通道标签统一「云端直发」，通知与台账同一句。
            val resultTxt = if (good) "云端锁车成功（蓝牙未连接）" else "云端锁车失败（$d）"
            CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = "lock",
                cn = ActionFeedback.cn("lock"), via = "云端直发", ok = good,
                detail = "自动锁车复核结果：$resultTxt。", costMs = System.currentTimeMillis() - t0,
                trigger = "自动·离开", rssi = rssiForLog(), phone = phoneSt))
            /* ★★★ 3.24.41（用户 2026-11-19「自动锁车 音效有问题，查一下」）：
               这条是**走远自动锁车 · 蓝牙不可用 ⇒ 整链云端**的分支：没有「发出」阶段，
               也就不存在"发出时已经播过一声"。上一版漏了 `sound = true`（默认静音）——
               于是**同样的自动锁车，蓝牙在线时有声、蓝牙离线时一声不响**，
               用户听到的就是"音效时有时无"。与下面 near/far 那条（`sound = true`）对齐。 */
            ActionFeedback.autoResult(this@BleScanService, "lock", good, resultTxt, sound = true)
            return
        }
        val action = if (state == "near") "unlock" else "lock"
        val word = if (state == "near") "解锁" else "锁车"
        // ★ 3.14.113：控制台账要的现场 —— 触发类型 / 通道 / 手机状态 / 起始时刻
        val trig = if (state == "near") "自动·走近" else "自动·离开"
        val phoneSt = CmdLogStore.phoneState(this@BleScanService)
        val t0 = System.currentTimeMillis()
        CloudCmdQueue.submit(action, emptyMap(), object : CloudCmdQueue.Callback {
            override fun onQueued(id: Int, ahead: Int) {
                if (ahead > 0) log("自动$word 已排队（前面还有 $ahead 条）")
            }
            override fun onRunning(id: Int) {
                // ★★★ 3.20.82：无样本写「RSSI=无」，不再把 -100 / 100 这些哨兵打进日志。
                log("自动$word 开始下发（RSSI=${if (rssi in -127..-1) "$rssi" else "无"}）")
            }
            override fun onDone(
                id: Int, ok: Boolean, note: String, detail: String,
                cancelled: Boolean, costMs: Long
            ) {
                // ★★ 2026-10-02（用户：「先把云端反馈修好」）：`note` 现在承载「执行确认」档位
                //   （车端已确认 / 未收到执行确认）—— 优先显示它，别再一律写成"已下发云端"。
                val cloudD = when {
                    cancelled -> CloudCmdQueue.CANCEL_TEXT
                    detail.isNotBlank() -> detail
                    note.isNotBlank() -> "$note（${costMs}ms）"
                    ok -> "已下发云端（${costMs}ms）"
                    else -> "未执行"
                }
                // ★★★ 3.15.3（2026-10-09，用户「Ab」）：失败时把**蓝牙真因**一起说 ——
                //   只报云端那句（如"还没填账号"）会把真因（如"车机不认这把钥匙"）盖掉。
                val d = if (!ok && !cancelled && !bleWhy.isNullOrBlank())
                    "蓝牙：$bleWhy ｜ 云端：$cloudD" else cloudD
                // ★★★ 3.15.26（用户 2026-10-10「云端返回的操作值全是未确认」）：
                //   云端受理成功即成功 —— 实测远端（触发 + 轮询）都回空载荷、从不给终态
                //   （详见 WebBridge 同处与 CloudCmdQueue 注释）。原来按"未收到车端执行确认"
                //   降级成「已下发·未确认」，结果**每条云端操作都变黄**、毫无信息量。
                val verdict = when {
                    cancelled || !ok -> "失败"
                    else -> "成功"
                }
                log("自动$word → $verdict：$d")
                // ★ 3.14.103：只有**真的发出去了**（已受理 / 超时但已在飞）才记状态；
                //   被风控保护拦下（ok=false 且非 cancelled）**不记** —— 风控是暂时的、
                //   状态记忆是永久的；记错了，下次真需要解锁时会被这条闸门静默跳过（门打不开）。
                if (ok || cancelled) setLastReportedState(state)
                // ★★★ 3.20.20 场景10/11（用户审核定案）：云端直发一句话结论（蓝牙未连接），
                //   通知同文；这一路没有「发出」阶段，音效在结果出来时才播（sound=true）。
                val good = ok && !cancelled
                val resultTxt = if (good) "云端${word}成功（蓝牙未连接）" else "云端${word}失败（$d）"
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action,
                    cn = ActionFeedback.cn(action), via = "云端直发",
                    ok = good,
                    uncertain = false,
                    detail = "自动${word}复核结果：$resultTxt。",
                    costMs = if (costMs > 0) costMs else System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                ActionFeedback.autoResult(this@BleScanService, action, good, resultTxt, sound = true)
                // ★ 3.24.14：云端这条也只在**受理成功**后才算「我们的解锁指令发出了」。
                if (good && action == "unlock") {
                    try { DoorStartWatcher.onUnlockSent(this@BleScanService, "自动解锁（云端）") } catch (swE: Throwable) { AppLog.swallow("ble.scan:11500", swE) }
                }
            }
        }, guarded = true)   // ★ 3.14.104：**只有这条自动路径**受风控保护（手动 / 小爱不受）
    }

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "[$ts] $msg"
        Log.i(TAG, line)
        AppLog.add(line)
        broadcastLog(line)
    }

    /**
     * ★★ 3.14.31（用户：「通知栏那个『BYD 蓝牙控车』一直显示未知」）：
     * **通知文本 = 实时仪表盘**，不再是「状态词快照」。
     *
     * 根因两条，都在这一个函数里解决：
     *   ① 原来文本直接取 `proximityState`，而它**只在靠近/远离切换的那一刻才变**；
     *      没判定出结果时就永远停在初始值（老版本是「未知」）。
     *   ② 更隐蔽：`:guard` 每 60 秒 `startService` 捅一次主服务 → `onStartCommand`
     *      每次都 `startForeground(…, buildNotification(proximityState…))` ——
     *      **把通知重置回快照值**，哪怕中间已经刷出过「靠近」也会被抹掉。
     *      所以「未知」才会看起来「一直」不变。现在所有调用点统一走本函数现拼。
     *
     * 另外把「为什么可能不动作」的硬阻塞直接写进通知（未绑定车机 / 钥匙未就绪 /
     * 蓝牙已关闭）—— 出问题时用户截一张通知就能定位，不用翻日志。
     */
    private fun notificationText(): String {
        // ★★★ 3.14.194（用户 2026-10-09：「再看一下通知栏的状态能不能精简一点？文字信息太多了。
        //   用户好多，他不明白也没必要。」）：
        //   **主文案（通知折叠时那一行）只留「状态 + 在不在动」**，最多 6 个字。
        //   以前的「远离 · 信号 -81 dBm · 守护中」三截，对普通用户是**噪音**：
        //     · 信号数字他自己会看界面里的圆环/仪表盘，不需要在通知里再抄一遍；
        //     · 「守护中」永远是这三个字，说了等于没说。
        //   而**硬阻塞**（未绑定 / 缺权限 / 蓝牙关 / 钥匙没就绪）必须留着 ——
        //   那才是"为什么不动"的唯一答案，且**去掉「安全区域 ·」前缀**（省 5 个字，更醒目）。
        // ★★★ 3.14.197（用户 2026-10-09 二次澄清：「**我们不是去检测权限有没有给到，
        //   还是检测我们 APP 是否在后台运行**，如果不能就让用户自己去做后台保活」）：
        //   **判据 = 我们自己被系统重建了多少次**（[KeepAliveHelper.runtime]），
        //   不是查权限、也不是查系统设置 —— 那是"药方"，只在判出问题后才用来指路。
        //   后台没保住 = 这个 App 随时会失效（界面显示得再正常也没用）⇒ 它**抢占主文案**，
        //   排在状态词 / 休眠之前。静音期内不抢（用户点过「不再提醒」），
        //   但展开视图里仍照实说明。
        val kaRuntime = try {
            if (KeepAliveHelper.keepAliveMuted(this)) null
            else KeepAliveHelper.runtime(this, serviceUptimeMs())
        } catch (_: Throwable) {
            null
        }
        // ★★★ 3.21.54（用户 2026-11-07）：「点这里修复」是**死链**。
        //   点通知只会把 App 拉到前台 —— 用户在那儿找不到任何"修复"按钮，
        //   因为我们本来就没有能一键改系统保活设置的入口（各家 ROM 页面还不一样）。
        //   触发阈值也从 4 抬到 20，见 [KeepAliveHelper.UNSTABLE_LAUNCHES]。
        //   ⇒ 主文案只说**事实**：次数过多。怎么改，展开视图里指路（去设置保活按钮）。
        if (kaRuntime != null && !kaRuntime.stable) {
            return "⚠ 系统强杀次数过多"
        }
        // ★★★ 3.21.22：**休眠态必须让用户看见**。
        //   旧版"停采 = 停服务"，通知栏那条会消失，用户默认"App 没在跑"；
        //   现在服务常驻、通知一直在，如果不改文案，他会以为采集还在跑（其实已经停了）。
        //   这一行同时承担"反过来"的告知：服务还活着、只是没在采，条件解除会自己回来。
        if (idleMode) {
            var r = svcIdleReason.ifBlank { "自动停采" }
            /* ★★★ 2026-12-09（用户反馈「添加了 WiFi 停采，通知栏还是显示地理围栏停采」）：
               通知栏文案走的是 svcIdleReason（进入休眠时调用方随手写的自由文本 why），
               和角标用的 stopReasonCode 短路链是两条独立链路。GMS 围栏 EXIT 事件会
               safeSync(ctx,"离开地理围栏") 把 svcIdleReason 覆盖成围栏，即使此刻 WiFi 停采
               已生效（WiFi 优先级更高、GeoFence.suppresses() 已因此 return false）。
               这里按现有短路链校正：svcIdleReason 声称围栏原因、但 stopReasonCode 说当前
               真正生效的是更高优先级（wifi/sched/charge/manual）时，改用 autoPauseWhy()
               （同样 WiFi 优先、带 verdict 的现成文案）。复用现有口径，不自造文案。 */
            try {
                if (r.contains("围栏") &&
                    com.qinl.car.pub.AutoPause.stopReasonCode(this) != "geofence") {
                    r = autoPauseWhy()
                }
            } catch (_: Throwable) {}
            return "⏸ 已暂停采集 · " + (if (r.length > 12) r.take(12) + "…" else r)
        }
        // ★★ 3.14.32 显示层兜底：`ifBlank` 挡不住「未知」（它不是空串）——
        //   只要上游有人把状态写回「未知」，旧文案就会原样漏到通知栏/锁屏/界面。
        //   这里显式把「未知」也映射成「安全区域」，**让这个字从用户可见面上绝迹**。
        val st = proximityState.let { if (it.isBlank() || it == "未知") "安全区域" else it }
        return try {
            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            when {
                // ★ 3.14.35：权限被撤也要说清楚 —— 少了 BLUETOOTH_SCAN 时
                //   startScan 直接抛 SecurityException / onScanFailed，一条回调都没有，
                //   表现出来和「车不在附近」一模一样。
                !hasPermissions(this) -> "缺少蓝牙权限（附近的设备）"
                // ★★★ 3.16.70 残留清理：下面两条定位提示**只在「还没认车」时才有意义** ——
                //   3.16.70 起纯直连（MAC 已绑定）走 GATT 连接、**根本不扫描**，定位权限关掉
                //   照样连车、控车、取车况。旧写法不分场景：用户一切正常，通知栏却一直挂着
                //   「请打开系统定位 / 请把定位设为始终允许」，等于让他去改一个无关的开关。
                //   而未认车阶段确实必须扫（autoLearn 认车）⇒ 那时定位缺失才是真阻塞，
                //   所以这两条必须排在「未绑定车机」**之前**，否则用户只看到「未绑定」，
                //   永远猜不到是定位没开。
                mac.isEmpty() && !systemLocationOn(this) -> "请打开系统定位"
                mac.isEmpty() && !hasBackgroundLocation(this) -> "请把定位设为「始终允许」"
                mac.isEmpty() -> "未绑定车机"
                bluetoothAdapter?.isEnabled != true -> "蓝牙已关闭"
                // ★ 3.14.79：老钥匙可用也算就绪 —— 否则登录后通知栏一直挂「钥匙未就绪」，误导。
                (!com.qinl.car.pub.bluetooth.BydBleKeyManager
                    .getInstance(this).isKeyReady &&
                    !com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()) -> "钥匙未就绪"
                else -> st
            }
        } catch (t: Throwable) {
            st
        }
    }

    // ───────────── 3.14.32：扫描健康度（把「凭什么说它在工作」摊开）─────────────

    /** 距最后一次收到**任意** BLE 广播过了多久 —— 扫描器是否仍在工作的直接证据。 */
    private fun scanIdleMs(): Long {
        val now = System.currentTimeMillis()
        val base = if (lastAnyCbAt > 0L) lastAnyCbAt
                   else if (lastScanStartAt > 0L) lastScanStartAt else now
        return now - base
    }

    /**
     * ★★★ 3.14.194（用户：「通知栏状态精简一点，文字太多了，用户不明白也没必要」）：
     * **只在扫描真的出问题时才返回一行**；一切正常 ⇒ **返回空串**（不占版面）。
     *
     * 以前不管正常与否都印「扫描：正常（3s 前收到蓝牙广播）」——
     *   · "蓝牙广播"是什么，普通用户根本不知道；
     *   · 每看一眼都被告知"正常"，等于噪音。
     * 异常口径一个都没丢（注册被拒 / 开扫零回调 / 长时间无回调），只是**正常时不说话**。
     * ⇒ 通知展开的默认形态从 6 行降到 4 行，出问题时才长出第 5 行。
     */
    private fun scanHealthText(): String {
        // ★ 3.14.34：注册失败优先报出来 —— 这是「扫不到车」里最容易被误判成
        //   「车不在附近」的一种成因（回调一条都不来，但服务一切正常）。
        if (lastScanFailCode != 0 &&
            System.currentTimeMillis() - lastScanFailAt <= SCAN_FAIL_GRACE_MS) {
            return "⚠ 扫描被系统拒绝（错误码 $lastScanFailCode），正在自动重建"
        }
        if (lastScanStartAt <= 0L) return ""
        // ⚠ `scanRegistered == false` **不当异常**：良性原因太多（探针连着时本服务会主动停扫）。
        //   系统真的拒绝了注册，上面那条错误码分支已经覆盖。
        if (!scanRegistered) return ""
        // ★★★ 3.14.36：**开扫至今一条广播都没收到** —— 这是真异常（开扫即静默）。
        if (lastAnyCbAt <= 0L) {
            /* ★★★ 3.21.54（用户 2026-11-07 截图：「开扫 16076s 仍收不到蓝牙广播」）：
               **已绑定车机时，这条必须失效。**

               3.14.36 写这条规则时，进程内扫描是**无过滤全量扫** ——「周围不可能一台
               BLE 设备都没有」说得通。现在早就是另一种形态：
                 · 已绑定 + 纯直连 ⇒ 广播扫描本该整条停掉；
                 · 只有开了「低频扫描保活」才挂一路 BALANCED + **UUID 过滤**的扫描，
                   它只匹配比亚迪车机的服务 UUID ⇒ **车不在附近时天然零回调**。
               于是「车停在家里/公司，人没在车边」= 零回调 = 通知栏永久挂一行
               「⚠ 开扫 16076s 仍收不到蓝牙广播，正在自动重建」，数字还一直涨。
               而这条扫描本来就不是判定源（判定/控车全走直连 GATT），零回调
               对功能零影响 —— 纯噪音，还会让用户以为 App 坏了。

               ⇒ 已绑定：不报。未绑定（全量扫、正在认车）：照旧报，那才是真异常。 */
            val bound = try {
                CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()
            } catch (_: Throwable) { false }
            if (bound) return ""
            val s = (System.currentTimeMillis() - lastScanStartAt) / 1000
            return if (s >= SCAN_WARMUP_MS)
                "⚠ 开扫 ${s}s 仍收不到蓝牙广播，正在自动重建" else ""
        }
        val idle = scanIdleMs()
        return if (idle >= SCAN_STALL_MS) "⚠ 扫描已停 ${idle / 1000}s，正在自动重建" else ""
    }

    /**
     * ★ 3.14.32：通知**展开视图**（锁屏 / 下拉展开时可见）。
     *
     * ★★★ 3.14.194（用户：「通知栏的状态能不能精简一点？文字信息太多了，用户好多，他不明白也没必要」）：
     *   **默认只留 4 行，全是人话**：
     *     ① 摘要（= 主文案：状态 + 在不在动）
     *     ② 车机多久前扫到
     *     ③ 运动状态
     *     ④ 已守护多久
     *   **异常才长出来**：扫描被拒/停摆 一行、电池白名单没加 一行。
     *   砍掉的（对用户是噪音、对排障也不是必需）：
     *     · 「第 N 次启动」——「已守护 3 秒」本身就说明刚重启过；
     *     · 常态的「扫描：正常（3s 前收到蓝牙广播）」——"蓝牙广播"用户看不懂；
     *     · 常态的「电池优化：已加白（划掉后仍可后台运行）」——正常就别念了。
     */
    private fun notificationDetail(summary: String): String {
        // ⚠ [up] 自带「已守护」前缀，下面**不能再拼** ——
        //   旧版拼成了「已守护：已守护 2 分 13 秒」，这次顺手修掉。
        val up = if (serviceStartedAt > 0L) {
            val s = (System.currentTimeMillis() - serviceStartedAt) / 1000
            when {
                s >= 3600 -> "已守护 ${s / 3600} 小时 ${(s % 3600) / 60} 分"
                s >= 60 -> "已守护 ${s / 60} 分钟"
                else -> "已守护 ${s} 秒"
            }
        } else "已守护"
        // ★★★ 3.16.70 残留清理：这两句还是**纯广播时代**的话术 ——
        //   「扫描监测中（纯广播）」在纯直连下是假的（已绑定 MAC 就整条停扫了），
        //   「N 秒前扫到」也不对（这个时刻现在由直连的 RSSI 读数刷新，不是广播）。
        //   改为按直连会话的真实状态写：连着就说连着，没连就说最后一次信号多久前。
        // ★★★ 3.20.82：三态与 App 内「环」同源（[LinkTruth] 的 live / standby / down）。
        //   以前这里只有「isLive ⇒ 已连接 / 其余 ⇒ 未连接」两档，而 autoConnect 常连之后
        //   绝大多数时间停在「客户端登记着、等车出现」或「连上了、认证中」——
        //   通知栏于是常驻一句「车机：未连接」，和界面上的「待命」自相矛盾。
        //   用户看通知栏的时间比看 App 长，这一句谎报的杀伤力和环一样。
        val dsLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
        val dsConn = try { BleDirectSession.isConnected() } catch (_: Throwable) { false }
        val dsClient = try { BleDirectSession.hasClient() } catch (_: Throwable) { false }
        val lastSeen = when {
            dsLive -> "车机：已连接（直连）"
            dsConn -> "车机：已连接 · 认证中"
            dsClient -> "车机：已登记待命（车一出现就自动连）"
            lastSeenAt <= 0L -> "车机：等待连接（纯直连）"
            else -> {
                val s = (System.currentTimeMillis() - lastSeenAt) / 1000
                "车机：未连接 · 最后信号 " + (if (s < 60) "${s} 秒前" else "${s / 60} 分钟前")
            }
        }
        return buildString {
            append(summary).append('\n')
            append(lastSeen).append('\n')
            append(up)
            // ★ 仅**异常**时才长出来（正常时 scanHealthText() 返回空串）。
            val warn = scanHealthText()
            if (warn.isNotEmpty()) append('\n').append(warn)
            // ★★★ 3.14.197（用户 2026-10-09：「**检测我们 APP 是否在后台运行**，
            //   如果不能就让用户自己去做后台保活」）：
            //   **后台运行状态总是占一行** —— 保住了就报"已连续运行 N"（正面证据），
            //   没保住就报"今日被系统清理 N 次" + 去哪儿点。
            //   ⚠ 这一条**覆盖 3.14.194 的"正常就别念"口径** —— 那是当时"文字太多"的诉求；
            //     现在用户明确要求把后台运行状态摊出来，两害相权取其新。
        }
    }

    /**
     * ★★★ 3.14.197（由 3.14.194 的 `keepAliveWarn` 两度升级而来）：**后台运行**一行。
     *
     *   用户 2026-10-09 两次把口径收窄：
     *     ① 「APP 结束后台后，通知栏，强制通知 APP 保活状态。我被用户问烦了。
     *        如果说他的保活没做到位，就提醒他自己去做保活」；
     *     ② **（关键）**「我们不是去检测权限有没有给到，**还是检测我们 APP 是否在后台运行**，
     *        如果不能就让用户自己去做后台保活」。
     *   ⇒ 这一行报的是**我们自己的运行事实**（[KeepAliveHelper.runtime]）：
     *     · 保住了：`后台：✓ 已连续运行 2 小时 13 分`
     *       —— 这是正面证据，直接回答用户心里那句"它到底还在不在后台跑"；
     *     · 没保住：`后台：⚠ 24 小时内被系统强杀 23 次 → 请检查保活设置`
     *       （24 小时窗口，与 [KeepAliveHelper.kills24h] 同一口径；阈值 20 次）。
     *   ⚠ 系统设置读数（电池白名单 / 自启动 / 省电模式）不再出现在这里 ——
     *     它是"药方"，由「去设置保活」那颗按钮负责把用户带到那一项，不再堆进通知正文。
     */
    private fun runtimeLine(): String = try {
        val r = KeepAliveHelper.runtime(this, serviceUptimeMs())
        val muted = KeepAliveHelper.keepAliveMuted(this)
        when {
            // ★★★ 3.16.71：数字改用 kills（只数「被系统清掉后自愈」的次数）——
            //   旧的 launches 把开机、覆盖安装、用户自己划掉都算进去，报出来的数不是真相。
            r.stable -> "后台：✓ 已连续运行 " + KeepAliveHelper.humanDuration(r.uptimeMs)
            // ★★★ 3.21.54：措辞统一为「系统强杀」——「被系统清理」听起来像我们主动打扫。
            muted -> "后台：⚠ 24 小时内被系统强杀 ${r.kills} 次（提醒已静音）"
            else -> "后台：⚠ 系统强杀次数过多（24 小时内 ${r.kills} 次）→ 请检查保活设置"
        }
    } catch (_: Throwable) {
        ""
    }

    private var lastNotifAt = 0L

    /* ═══════════ ★★★ 3.23.8（用户 2026-11-13）：**媒体卡片整条删除** ═══════════
       原实现（3.15.88 起）＝ MediaStyle 通知 + 一个无音频的常驻 MediaSession，
       目的是让锁屏直接露出四颗控车大按钮；当时附带的唯一额外收益是
       「媒体会话能多拿一层 Doze 豁免」（见 AdvancedConfig 里 notify.mediaStyle 的描述）。

       用户定案去掉。删掉的东西（全部，一处不留）：
         · 媒体通知渠道 CHANNEL_ID_MEDIA / currentMediaChannel / mediaStyleOn()
         · buildMediaNotification / mediaHeadText / lockPlaybackState / coverArt
         · ensureCarMediaSession / buildPlaybackState / carTransportActions / CUSTOM_ACT_PREFIX
         · carMediaAct / carNearForMedia / 媒体动作去重字段
         · MediaCardCfg（整个类）、WebBridge.setMediaStyle、AdvancedConfig 的 media.* 参数
         · 前端「卡片中心 → 媒体卡片四键」配置项
       ⚠ 连带影响（已向用户说明）：锁屏/通知栏上**不再有控车大按钮**，
         常驻通知回到普通形态（展开仍是多行车况仪表盘）。这是二者不可拆的取舍 ——
         系统只对媒体控制类通知在锁屏渲染可点大按钮。

       保留下来的（与媒体形态无关，别误删）：
         · buildPlainNotification（普通前台通知，含「隐藏 / 显示」「去设置保活」按钮）
         · carAction / plainAction / carActionIntent（其他入口仍在用）
         · diagWakeLock（示波器息屏采样）
       ═══════════════════════════════════════════════════════════════════════ */

    /** ★ 示波器「息屏取样本」的 CPU 唤醒锁（防 Doze 冻结采样循环）。 */
    private var diagWakeLock: android.os.PowerManager.WakeLock? = null

    /** 按当前实测数据刷新前台通知（默认 2 秒节流；状态切换时传 force=true 立刻刷）。 */
    private fun refreshNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifAt < NOTIF_REFRESH_MS) return
        lastNotifAt = now
        try { updateNotification(notificationText()) } catch (swE: Throwable) { AppLog.swallow("ble.scan:11786", swE) }
    }

    private fun updateNotification(text: String) {
        val notification = buildNotification(text)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(text: String = notificationText()): Notification {
        // ★ 3.23.8：媒体形态已整条移除（见 [lastNotifAt] 下方的删除说明）—— 恒走普通通知。
        return buildPlainNotification(text)
    }

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：「**再检查一下通知栏。APP 图标没有跟随用户自定义**」
     *
     * 通知**左侧 / 状态栏**那枚是 `smallIcon`，3.20.67 只换了右侧的 `largeIcon`
     * ⇒ 用户看通知栏第一眼还是那辆白车。现在 smallIcon = 当前图标的**单色剪影**
     * （形状来自用户那张图；系统只取 alpha 通道、不能彩色，见 [IconSwitcher.smallIcon]）。
     * 剪不出可辨识形状（纯色块 / 几乎全空）时退回内置车形 —— 不给用户一坨白方块。
     */
    private fun smallBmp(): android.graphics.Bitmap? = try {
        com.qinl.car.pub.IconSwitcher.smallBitmap(this)
    } catch (_: Throwable) {
        null
    }

    private fun smallIconOf(): androidx.core.graphics.drawable.IconCompat {
        val b = smallBmp()
        return if (b != null) androidx.core.graphics.drawable.IconCompat.createWithBitmap(b)
        else androidx.core.graphics.drawable.IconCompat.createWithResource(this, R.drawable.ic_w_cover_car)
    }

    /** 普通形态（默认）：BigTextStyle 多行仪表盘 + 后台未保住时的两个保活按钮。
     *  ★ 3.20.51：隐藏模式（notify_hidden=true）= 一句「后台运行中」+ 锁屏不显示，
     *  仪表盘、车况、保活按钮全不挂；按钮变「显示」用于恢复。 */
    private fun buildPlainNotification(text: String): Notification {
        val hidden = notifyHidden()
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("BYD 蓝牙控车")
            .setContentText(if (hidden) "后台运行中" else text)
            // ★ 3.14.30：长文本用 BigTextStyle —— 锁屏上才能完整展开显示状态，
            //   而不是被系统截成一行省略号。
            // ★ 3.14.32：展开视图不再复述摘要，改成多行仪表盘（扫描健康度 / 上次扫到车机 /
            //   双进程守护 / 已守护时长），见 notificationDetail。
            // ★ 3.20.51：隐藏模式不挂仪表盘（那正是要藏的东西）。
            .setStyle(
                if (hidden) NotificationCompat.BigTextStyle().bigText("后台运行中")
                else NotificationCompat.BigTextStyle().bigText(notificationDetail(text))
            )
            // ★★★ 3.20.67（用户 2026-10-30）：「**通知和媒体卡片显示的 app 图标要和用户自定义的图标
            //   保持一致**」。原来 small 图标是系统自带的 `ic_dialog_info`（一个 ⓘ），
            //   跟 App 一点关系都没有。现在：
            //     · smallIcon = 白色车形线稿（状态栏只能渲染单色剪影，这是唯一可行的形态）；
            //     · largeIcon = **用户当前图标**（自定义图优先，否则当前那套内置）——
            //       通知列表右侧那块图就是用户在设置页选的图，视觉上真正"一致"。
            .setSmallIcon(smallIconOf())
            .setLargeIcon(com.qinl.car.pub.IconSwitcher.activeBitmap(this))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            /* ★★★ 3.24.76：原来是 `.setSilent(true)`。渠道本来就是 LOW + 无声音，
               这条是多余的；而 MIUI/HyperOS 会把 sound=null & vibrate=null 的通知归进
               「静默通知」分组，锁屏默认折叠。换成 setOnlyAlertOnce（同一条只提醒一次），
               语义等价，但不会被当成静默通知。 */
            .setOnlyAlertOnce(true)
            // ★★ 3.14.30（用户：「锁屏界面能不能也显示控制内容」）：
            //   原来是 VISIBILITY_SECRET —— 那等于**锁屏上完全隐藏**，就是用户看不到的原因。
            //   改成 PUBLIC。最终能否显示还受两项系统设置约束：
            //     ① 系统「设置 → 通知 → 锁屏通知」要允许；
            //     ② 渠道的 lockscreenVisibility 必须是 PUBLIC（见 createNotificationChannel）。
            // ★ 3.20.51：隐藏模式 → 锁屏完全不显示（SECRET）；常态保持 PUBLIC（3.14.30）。
            .setVisibility(
                if (hidden) NotificationCompat.VISIBILITY_SECRET
                else NotificationCompat.VISIBILITY_PUBLIC
            )
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP 保活状态」）：
            //   旧通知**完全没有 contentIntent** —— 点一下毫无反应。这是"被用户问烦"的
            //   一半原因：看到「⚠ 未加入电池白名单」却无处可去。
            //   现在点通知本体 = 打开 App 并**直接落到「设置」页的保活区**。
            .setContentIntent(openAppForKeepAliveIntent())
        if (hidden) {
            // 隐藏模式只给一颗「显示」—— 点了恢复完整通知。
            b.addAction(0, "显示", notifHideIntent())
            return b.build()
        }
        // 按钮只在**判定"后台没保住"**时挂 —— 判据是我们自己的重建次数
        // （[KeepAliveHelper.runtime]），不是系统设置读数（那是"药方"，由按钮负责指路）。
        val unstable = try {
            !KeepAliveHelper.keepAliveMuted(this) &&
                !KeepAliveHelper.runtime(this, serviceUptimeMs()).stable
        } catch (_: Throwable) {
            false
        }
        if (unstable) {
            b.addAction(0, "去设置保活", fixSettingsIntent())
            b.addAction(0, "不再提醒", muteKeepAliveIntent())
        }
        // ★ 3.20.51：「隐藏」恒挂 —— 点了收成一句「后台运行中」，锁屏也不再出现。
        b.addAction(0, "隐藏", notifHideIntent())
        return b.build()
    }

    /** 非控车按钮（保活类）的 Notification.Action。 */
    private fun plainAction(iconRes: Int, title: String, pi: PendingIntent): Notification.Action =
        Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, iconRes),
            title,
            pi
        ).build()

    // ═══════════ ★★★ 3.14.197：通知栏的三颗 PendingIntent ═══════════
    //    requestCode 必须两两不同 —— 否则后建的会覆盖先建的，
    //    "点「去设置保活」却打开了 App"就是这么来的。

    /** 点通知本体 → 打开 App 的「设置」页（保活区就在那儿）。extra 由 [MainActivity] 消费。 */
    private fun openAppForKeepAliveIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("openKeepAlive", true)
        }
        return PendingIntent.getActivity(this, 4101, i, PI_FLAGS)
    }

    /**
     * 「去设置保活」→ **直接跳到最该修的那一项**的系统页面（顺序见 [KeepAliveHelper.openFixSettings]）。
     * 走一个透明 Activity：从通知 PendingIntent 起 Activity 是后台启动限制的豁免路径，
     * 用户看到的效果就是"点完直接到了系统设置页"，中间不闪自家界面。
     */
    private fun fixSettingsIntent(): PendingIntent {
        val i = Intent(this, KeepAliveFixActivity::class.java)
        return PendingIntent.getActivity(this, 4102, i, PI_FLAGS)
    }

    /** 「不再提醒」→ 回到本服务静音 7 天（走 Service，避免在后台起 Activity）。 */
    private fun muteKeepAliveIntent(): PendingIntent {
        val i = Intent(this, BleScanService::class.java).setAction(ACTION_KEEPALIVE_MUTE)
        return PendingIntent.getService(this, 4103, i, PI_FLAGS)
    }

    // ═══ 3.20.51（用户）：通知栏「隐藏」按钮 ═════════════════════════════
    //  诉求：通知上直接给个按钮，点了把保活通知收成一句「后台运行中」——
    //  车况细节（接近状态/扫描健康度/已守护时长这些）不再挂在通知栏和锁屏上。
    //  ⚠ 前台服务的通知**不能彻底消失**（Android 8+ startForeground 必须挂一条，
    //    删了系统立刻补回来），「隐藏」能做到的极限就是：
    //    ① 内容精简成一句话，不露任何车况；② 锁屏可见性降为 SECRET（锁屏不出现）；
    //    ③ 展开的 BigText 仪表盘不挂。按钮变成「显示」，点回来即恢复。
    private fun notifyHidden(): Boolean = try {
        getSharedPreferences("qinl_runtime", MODE_PRIVATE).getBoolean("notify_hidden", false)
    } catch (_: Throwable) {
        false
    }

    private fun setNotifyHidden(h: Boolean) {
        try {
            getSharedPreferences("qinl_runtime", MODE_PRIVATE)
                .edit().putBoolean("notify_hidden", h).apply()
        } catch (_: Throwable) {
        }
    }

    /** 通知上的「隐藏 / 显示」按钮 → 回到本服务翻转状态并立刻重刷通知。 */
    private fun notifHideIntent(): PendingIntent {
        val i = Intent(this, BleScanService::class.java).setAction(ACTION_NOTIFY_HIDE)
        return PendingIntent.getService(this, 4104, i, PI_FLAGS)
    }

    /**
     * ★★★ 3.21.77：**只补缺，不删不建**。
     *
     * [createNotificationChannel] 是「删旧建新」——每调一次，用户在系统里对这条通知
     * 做过的设置（静音 / 关闭横幅）都会被重置回默认。3.21.74 把渠道创建放到了
     * 采集总开关闸门**之后**，于是「总开关关着 + 从没正常启动过」这一种状态里，
     * onStartCommand 的 startForeground 会因「no channel」抛异常 → 5 秒契约破 →
     * 系统杀进程。这里给那条路径一个零副作用的兜底：渠道不存在才建，存在就什么都不做。
     */
    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // ★ 3.23.8：媒体渠道已删，只剩普通渠道 CHANNEL_ID
            if (nm.getNotificationChannel(CHANNEL_ID) == null) createNotificationChannel()
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:11969", swE) }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // ★ 3.14.30：把锁屏可见性升级成 PUBLIC；lockscreenVisibility 在不同 ROM 上
            //   「原地更新旧渠道」行为不一致，所以用换渠道 id 的方式切（**不是**删了重建同名 id：
            //   MIUI 会把那种情况当"更新已有渠道"，immutable 属性直接忽略 —— 见 CHANNEL_ID 注释）。
            try { CHANNEL_ID_OLD.forEach { nm.deleteNotificationChannel(it) } } catch (swE: Throwable) { AppLog.swallow("ble.scan:11978", swE) }
            /* ★★★ 3.24.76：**已存在就不动**。
               本函数在每次 onCreate 都会被调用，而服务会被频繁重建 —— 原来那样每启动一次
               就 delete+create 一遍，等于把用户在系统里对这个渠道的设置反复冲掉，而且
               MIUI 的"删了立刻重建"根本不改 immutable 属性。现在：v4 第一次创建时带上
               正确属性，之后一律保持（用户真去关了，自检会提示，不再偷偷改回来）。 */
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID, "蓝牙控车服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "BLE 信号扫描与自动控车"
                // ★ 3.24.80 注：这一行是**系统保留字段**（AOSP NotificationChannel：
                //   Only modifiable by the system and notification ranker），App 写不进、
                //   读回恒 -1000。锁屏可见靠通知本体的 setVisibility(PUBLIC) + 系统两个开关，
                //   不要拿渠道这个读数当判据。
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
            // ★ 3.15.17（#228）：原「锁车告警」通知渠道（qinl_lock_alarm）已删除。
        }
    }

    override fun onDestroy() {
        isRunning = false
        // ★ 3.24.90：微动·遥控通道状态机随服务一起收掉，别留下孤儿 500ms 循环。
        microRemoteLoopOn = false
        try { handler.removeCallbacks(microRemoteTicker) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12008", swE) }
        try { com.qinl.car.pub.MicroRemoteGate.reset() } catch (swE: Throwable) { AppLog.swallow("ble.scan:12009", swE) }
        try { com.qinl.car.pub.MicroRemoteGate.sink = null } catch (swE: Throwable) { AppLog.swallow("ble.scan:12010", swE) }
        /* ★★★ 3.23.47：服务被回收 / 被 stop 时也留一份现场。
           ⚠ 这里分不清"系统回收"与"用户主动停"，所以只写原因不做判断 ——
             下次启动看到「服务 onDestroy」就知道是这条路径，结合前后日志能分辨。 */
        try { DeathSnapshot.save(this, "服务 onDestroy（系统回收或被停）") } catch (swE: Throwable) { AppLog.swallow("ble.scan:12014", swE) }
        /* ★★★ 3.21.51（用户 2026-11-07）：「**手动停止必须把前台通知也撤掉**」。
         *
         * 以前全项目没有任何一处 `stopForeground`（grep 0 结果），通知完全靠
         *   `stopService` 隐式撤除。三个 ROM 会漏：
         *   ① 通知已被用户手动划掉 → 服务仍在 → 后续 startForeground 复活一张；
         *   ② stopService 与 onDestroy 之间进程被收 → 通知残留成"僵尸卡片"；
         *   ③ 同进程有两个 startId 时，最后一个 stopSelf 才撤，中间态露出通知。
         * 显式 REMOVE 是唯一确定的写法。放在**方法最前面**：后面任何一步抛异常都不影响它。
         */
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (swE: Throwable) { AppLog.swallow("ble.scan:12031", swE) }
        // ★★★ 3.21.74（用户 2026-11-09「APP 非常卡」）：**空壳实例的销毁走极简路径。**
        //   onCreate 早退（总开关关闭）时什么都没装配：没有 receiver、没有传感器、
        //   没有媒体会话、没有复活闹钟。这里再走完整清理只会产出两条无意义日志
        //   （「服务停止（用户主动关闭）」「服务已停止」）—— 一秒两条，就是刷屏源本身。
        //   只做两件真正必要的事：撤通知（满足前台契约）、确保托管扫描处于注销态。
        if (pausedAtCreate) {
            pausedAtCreate = false
            try {
                val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                stopOffloadScan(ad)
            } catch (swE: Throwable) { AppLog.swallow("ble.scan:12042", swE) }
            svcRef = null
            super.onDestroy()
            return
        }
        // ★ 3.21.23：先给"死前是否在休眠"留快照 —— 下面决定托管注册要不要保留时要用。
        val wasIdle = idleMode
        // ★ 3.21.22：休眠标记必须在这里清掉 —— 它属于**实例**状态，
        //   不清的话下一次服务重建会被误判成「还在休眠」，AutoPause 的状态修复闸门会空转。
        idleMode = false
        svcIdle = false
        svcIdleSince = 0L
        svcIdleReason = ""
        // ★ 3.20.68：反注册系统蓝牙开关监听（服务都没了，收到广播也没有可唤醒的对象）
        try { unregisterReceiver(btSwitchReceiver) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12056", swE) }
        // ★ 3.21.52：反注册屏幕亮灭监听（同上）
        try { unregisterReceiver(screenReceiver) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12058", swE) }
        // ★ 3.21.22：反注册电池广播（动态注册；静态那条 ChargeReceiver 仍在，进程起来照样收）
        try { unregisterReceiver(powerReceiver) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12060", swE) }
        // ★★★ 3.16.86：运动唤醒随服务一起收（传感器监听挂在进程上，不停会泄漏 listener）
        try { MotionGate.onMotion = null; MotionGate.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:12062", swE) }
        // ★ 3.20.62：口袋遮挡传感器随服务一起收（注销监听 + 补偿还原 0）
        try { PocketSense.onFlip = null; PocketSense.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:12064", swE) }
        // ★★★ 3.16.69：直连常连会话随服务一起收（它自己也有重连循环，不主动停会一直重连）
        try { BleDirectSession.stop() } catch (swE: Throwable) { AppLog.swallow("ble.scan:12066", swE) }
        // ★ 3.16.70：GattProbe 已无启动点，onDestroy 里的 stop() 是 no-op，随残留清理一并删除。
        // ★ 3.15.88：释放媒体会话与封面（随服务销毁一并收，避免泄漏）
        // ★ 3.23.8：媒体卡片已删 —— 不再有 MediaSession / 封面位图需要释放
        diagSink = null
        diagMode = false
        try { diagWakeLock?.release() } catch (swE: Throwable) { AppLog.swallow("ble.scan:12072", swE) }
        diagWakeLock = null
        // ★ 3.16.x 息屏保活锁随服务销毁一并释放（防泄漏）
        try { screenScanWakeLock?.release() } catch (swE: Throwable) { AppLog.swallow("ble.scan:12075", swE) }
        screenScanWakeLock = null
        // ★ 3.21.54：休眠期秒级轮询与它的唤醒锁一并收掉
        stopIdlePoll()
        // 停掉扫描看门狗（Service 都没了，留着它没有意义）
        // ★ 3.16.70：这里原来还有一句「常连探针随服务销毁一并收（GattProbe.stop）」，已删（探针无启动点）。
        try { handler.removeCallbacks(scanWatchdog) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12081", swE) }
        // ★ 3.16.x：屏幕广播已不再注册（见 onCreate 的说明），这里也不再反注册。
        scanJob?.cancel()
        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
        // ★★★ 3.16.x（用户定案「托管扫描」）：注销托管扫描 + 摘掉实例引用 ——
        //   否则旧实例被静态量持有会泄漏，且新旧实例的判定链会互相打架。
        //   ⚠ 注意：托管扫描是「划掉后台还能扫」的支点，这里仅在服务真正销毁时注销；
        //     正常运行时它一直挂着（不随 continuous 档位起停）。
        // ★★★ 3.16.57-OFFLOAD（纯托管实验版）：**服务销毁也不注销托管注册**。
        //   托管注册归系统持有，进程重启后系统照旧投递 ⇒ 新一轮服务只需认领
        //   （startScan 回 ALREADY_STARTED），不付「注销 + 重挂」的两次配额，
        //   也不留空窗 —— 正好用来观察「托管到底能连续投递多久」。
        //   仅用户主动关闭（userStopped）时才真正注销。
        // ★★★ 3.21.22：**保留托管扫描注册**（只有用户主动关 / 总开关关时才注销）。
        //   托管注册由蓝牙栈持有，进程被杀后系统照旧把命中结果投给 BleOffloadReceiver
        //   ⇒ 车机一出现就把进程/服务拉起来。这是「被系统杀了也能秒级回来」唯一不依赖进程的通道，
        //   而在车机不广播时它是零投递、零开销（LOW_POWER，芯片侧）。
        // ★★★ 3.21.23：**休眠态除外**。休眠本来就是"别采集"，保留注册只会持续唤醒进程、
        //   还会把直连重新拉起来（diag-215929 实证）；而休眠期的恢复另有静态充电广播、
        //   定时恢复闹钟、心跳三条通道，不缺这一条。
        val keepOffload = !wasIdle && !userStopped && !com.qinl.car.pub.wui.BleRuntime.userPauseOn(this)
        if (keepOffload) {
            log("服务销毁，保留托管扫描注册（车机一出现由蓝牙芯片直接拉起，不依赖进程存活）")
        } else {
            stopOffloadScan(bluetoothAdapter)
            if (wasIdle) log("服务销毁（休眠态）→ 一并注销托管扫描（条件解除时由广播/闹钟拉起）")
        }
        svcRef = null
        // ★★★ 3.14.149（**恢复 3.14.125 删掉的原设计**）：
        //   · 不是用户主动关 → 排一次「2 秒后自动复活」的闹钟：AlarmManager →
        //     PendingIntent.getForegroundService 直指本服务（Android 12+ 官方豁免路径，
        //     "广播中转"那条旧写法在 Android 12+ 必然失败）。
        //   · 用户主动关 → **必须撤掉已排的闹钟**，否则到点它会违背用户意愿把服务拉回来。
        // ★★★ 2026-10-29：「关采集 = 停后台所有动作」⇒ 与「用户主动关」同等对待。
        //   不加这条的话，stopService 触发的 onDestroy 会走 !userStopped 分支，
        //   乖乖排一个 2 秒后复活的闹钟 —— 关掉的服务 2 秒后自己又起来了。
        // ★★★ 3.21.22：判据从 bgPaused 收窄到 **userStopped / 用户总开关**。
        //   自动停采（WiFi / 定时 / 充电）现在是「服务常驻 + 采集休眠」，本来就不该走到 onDestroy；
        //   一旦真走到这里（ROM 杀进程 / 内存回收），恰恰**必须**排复活闹钟 ——
        //   复活后 onStartCommand 读到 bgPaused=true 会自己回到休眠态，行为闭合。
        //   旧写法跟着 bgPaused 一起不排，等于自动停采期间被杀就永久静默，只剩手动开 App 一条路。
        val userAskedOff = userStopped || com.qinl.car.pub.wui.BleRuntime.userPauseOn(this)
        if (!userAskedOff) {
            // ★★★ 3.14.152（修「打开几秒就闪退」的循环）：**没权限就别排自愈**。
            //   以前这里无条件是「2 秒后复活」—— 可每复活一次又会因为没权限立刻 stopSelf，
            //   于是成了 2 秒一轮的自杀循环（用户日志 08:57:48~08:58:36 实证：第 1~4 次连轴转）。
            //   权限缺失是**等用户去授权**的状态，重试没有任何意义，只会把进程反复唤醒、
            //   并反复触碰 startForegroundService 的 5 秒契约（那才是真会杀进程的雷）。
            if (!hasPermissions(this)) {
                log("服务被回收，但缺少蓝牙权限 → 不排自愈（避免 2 秒一次的自杀循环；授权后重开 App 即可）")
            } else {
                // ★★★ 3.16.79（用户「后台保护不稳定」）：2s 单发 + 15/60/180s 三级阶梯。
                //   单发被 ROM 挡一次就彻底静默的情况太多了 —— 这里的 onDestroy 可能是**最后一次**
                //   能排闹钟的机会（真被 kill -9 时连本方法都不执行，只剩心跳那两根线）。
                log("服务被系统回收 → 排定自动复活（2 秒后）+ 阶梯重试（15/60/180s）")
                try { ServiceWatchdogReceiver.schedule(this, 2000L) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12136", swE) }
                try { ServiceWatchdogReceiver.scheduleLadder(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12137", swE) }
            }
        } else {
            log("服务停止（${if (userStopped) "用户主动关闭" else "后台采集已关闭"}）→ 撤销自动复活闹钟")
            try { ServiceWatchdogReceiver.cancel(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12141", swE) }
            try { ServiceWatchdogReceiver.cancelLadder(this) } catch (swE: Throwable) { AppLog.swallow("ble.scan:12142", swE) }
        }
        log("服务已停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
