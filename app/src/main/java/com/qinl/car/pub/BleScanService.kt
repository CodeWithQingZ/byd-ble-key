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
 * - ★ 3.1414 感应判定全面照搬林枢 BleKeeperService（用户指令「照那一套」）：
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
 *      · 参数：`SCAN_MODE_LOW_POWER` + `FIRST_MATCH` + `AGGRESSIVE`（林枢同款）；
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
        const val CHANNEL_ID = "qinl_ble_service_v2"
        // ★ 3.15.88：媒体形态用的渠道（DEFAULT 级，锁屏才露媒体按钮）。渠道 immutable，
        //   所以与普通形态（v2/LOW）各用一个 id，开关切换时删旧建新。
        const val CHANNEL_ID_MEDIA = "qinl_ble_service_v3"
        const val NOTIFICATION_ID = 1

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

        /** ★★★ 3.14.197：通知栏三颗 PendingIntent 的统一 flags（minSdk 25 ⇒ IMMUTABLE 恒可用）。 */
        private val PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        /**
         * ★★★ 3.15.88：切「通知媒体形态」开关后，让前台服务立刻按新开关重刷通知
         *   （渠道 immutable ⇒ 必须删旧建新，走 onStartCommand 里 goForeground 这一条）。
         *   由 [com.qinl.car.pub.wui.WebBridge.setMediaStyle] 通过 [requestNotifyRefresh] 触发。
         */
        const val ACTION_NOTIFY_REFRESH = "com.qinl.car.pub.NOTIFY_REFRESH"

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
                        try { svc.consumeScanResult(r) } catch (_: Throwable) {}
                    }
                }
                return
            }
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

        /** 心跳轮结束时的健康评估 —— ★ 3.16.79 起**只记数、不再改间隔**（间隔恒 60s）。
         *  计数仍留给诊断看：连续健康次数越多，说明自愈链路越稳。 */
        fun noteHeartbeatHealth(healthy: Boolean) {
            if (healthy) healthyBeats++ else healthyBeats = 0
            // 兜底：万一将来有代码把 heartbeatGapMs 改歪了，每轮都掰回 60s
            if (heartbeatGapMs != HEARTBEAT_INTERVAL_MS) {
                heartbeatGapMs = HEARTBEAT_INTERVAL_MS
                AppLog.add("心跳间隔被改歪 → 强制掰回 60s（3.16.79 定案：固定间隔，不省这份电）")
            }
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
         *  `scan.rssiPollMs`（默认 500，范围 100~1000）。上限 1000 仍能保证 5s 曲率窗有 5 点，
         *  不会把 `leastSlope` / `pathBend` 逼到降级区。
         *  ⚠ 3.16.72：原来这里的三档常量（`ROUND_MS_NOSIGNAL/INSIDE/APPROACH`）已不参与
         *  已绑定车机的节奏（恒走本值）；`ROUND_MS_NOSIGNAL` 仍用于「未绑定车机」的认车轮询。 */
        val ROUND_MS_CONN: Long
            get() = try {
                AdvancedConfig.int("scan.rssiPollMs").toLong().coerceIn(100L, 1000L)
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

        // ★ 3.14.14 默认阈值改用林枢同款（解锁 -70 / 锁车 -80）：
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
        fun clearAutoLockCooldown() {
            try {
                appCtx?.getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE)
                    ?.edit()?.remove(KEY_LAST_AUTO_LOCK_AT)?.commit()
            } catch (_: Throwable) {}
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
        /** 恢复上限：状态保存超过这么久（服务停机太久）⇒ 视为失效，重置为 UNKNOWN。 */
        const val PROX_STATE_RESTORE_MAX_MS = 10 * 60 * 1000L
        /** 服务重建后的自动动作静默期（用户定 3 秒）。 */
        const val REBUILD_SILENT_MS = 3_000L

        /**
         * ★★★ 3.16.78：直控开始前「等长连接就绪」的上限。
         *   之所以要等：长连接正在连接/认证中时，**不要打断它**（认证完复用 = 几十毫秒；
         *   掐掉重来 = 1.5~3s 握手 + 吃车机未认证连接 24s 清理墙的配额）。
         *   之所以有上限：车机拒凭据 / 车不在范围时，无限等会把手动控车卡死。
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
        private const val BLE_RETRY_BUDGET_MS = 12_000L

        /**
         * ★ 3.16.44：解锁成功后的**锁车抑制窗**（毫秒）。
         *  防「解了又锁」：解锁动作会打断判定链，judged 短暂沿用旧低值（现场：前 80 秒
         *  一直平在 -80，解锁后 6 秒被判「≤-80 持续 5s」反手锁车 —— 而信号其实在 -48 往上冲）。
         *  解锁后立刻跑远的场景：8 秒后正常累计锁车确认（5s），慢 8 秒无感。
         */
        private const val UNLOCK_LOCK_SUPPRESS_MS = 8_000L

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
        val LOCK_COOLDOWN_MS: Long get() = AdvancedConfig.long("scan.lockCooldownMs")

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

        @Volatile
        var lastRssi: Int = -100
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
                try { diagHook?.invoke(value) } catch (_: Throwable) {}
            }
        /** 息屏取样本开关的持久化 key（值 "1"/"0"）。 */
        const val DIAG_MODE_KEY: String = "diag.scopeKeepAwake"

        /**
         * ★★★ 3.16.32（用户 2026-10-18）：最近一次**自动锁车时**的净化值（dBm）。
         *   用途 = 趋势解锁的「动态地板」：兜里锁车的人信号基线本就低（-90 以下），
         *   不该逼他涨到固定的 -80 才认，而该按「锁车时基线 + 余温」算。
         *   持久化（跨服务重建），0 = 无记录（回退旧行为，地板 = 离开阈值）。
         */
        const val LOCK_RSSI_KEY: String = "ble.lockRssiDb"

        /**
         * ★★★ 3.16.32：动态地板余温 = 锁车基线之上再多涨这么多，就算「已脱离远侧」。
         *   太小 ⇒ 兜里抖动一下就解；太大 ⇒ 回到固定地板的罚站。8dB 与遮挡造成的
         *   10~15dB 下移同量级，是「补齐遮挡偏移」的最小够用量。
         */
        const val NEAR_FLOOR_MARGIN_DB: Int = 8

        /**
         * ★★★ 3.20.7（用户 2026-10-25 00:58「趋势解锁在现有逻辑上恢复」）：
         *   **趋势通道的「位置容差」** —— 允许在多低的净化值上开门。
         *
         *   ── 为什么必须恢复（3.16.44 把这条通道废了）────────────────────────
         *   3.16.22 加「趋势解锁」的**唯一动机**：手机揣兜 / 被身体遮挡时，同一物理位置的
         *   RSSI 整体下移 10~15dB（用户实测：手拿到车边 -63dBm，揣兜只有 -73~-78dBm）
         *   ⇒ 揣兜走近永远上穿不了 -70，人贴到车边也不解锁（罚站）。
         *   3.16.44 为了拦「电梯里 -88 → -76 误解锁」，把开门条件改成
         *   `crossedNearRel && nearHitAbs` —— 而 nearHitAbs 本身就要求**上穿 -70**。
         *   两条一叠加，趋势解锁就只剩「已经上穿 -70 之后」才能生效 ——
         *   而那种情况纯阈值通道本来就会开门 ⇒ **这个开关事实上等于不存在**。
         *
         *   ── 现在：位置门用「阈值 − 容差」，不用「阈值」──────────────────────
         *   形状判据（六条：净涨够 / 坡度在区间 / 绕路比 / 单步 / 尖峰 / 无空档）一条不减，
         *   两条确认（本窗 + 前一窗）一条不减，动态地板（[effectiveNearFloor]）一条不减；
         *   只把最后的「绝对位置」从 `≥ enterThreshold`（-70）放宽到
         *   `≥ enterThreshold − 本值`（-78），用来兜住揣兜造成的 10~15dB 偏移。
         *
         *   ── 为什么取 8 而不是更大 ────────────────────────────────────────
         *   · 3.16.44 那条误解锁的实锤值是 **-76**（形状对了但位置还远）；取 8 ⇒ 门槛 -78，
         *     比它更严，那条场景仍然拦得住；
         *   · 与 [NEAR_FLOOR_MARGIN_DB] 同量级（都是「补齐遮挡偏移的最小够用量」）；
         *   · 实际下限还受动态地板压着（`judged > nearFloor`，而 nearFloor ≤ -80），
         *     所以 -78 只是上限，揣兜锁车更狠的用户实际由地板兜。
         *   ⚠ 解锁是**安全方向**（多解一次不会把人困在车外），锁车方向一个字不动。
         */
        const val TREND_POCKET_MARGIN_DB: Int = 8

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
         * ★★★ 3.16.67（用户 2026-10-20 定值 10 秒）：「**阈值通道归位补判**」的有效窗口。
         *
         *   现场（PLATE_0005 22:29 / PLATE_0008 22:21，3.16.66 双车同症）：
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
         * ★★★ 3.16.32（用户 2026-10-18）：趋势解锁的「**动态地板**」。
         *
         *   旧行为：`judged > exitThreshold`（固定 -80）。问题 = 兜里/包里锁车的人
         *   基线本就 -88~-95（遮挡下移 10~15dB），-80 这条线他永远先卡在「地板」上，
         *   哪怕趋势提升量早就够了也不解 —— PLATE_0008 罚站的第二重原因。
         *
         *   新行为：地板 = min(离开阈值, 上次锁车基线 + [NEAR_FLOOR_MARGIN_DB])。
         *   即「比锁车时明显强了」就算脱离远侧。**只放宽、不收紧**（min 保证）。
         *   无记录 / 记录不合理 ⇒ 原样返回离开阈值（存量行为零变化）。
         */
        fun effectiveNearFloor(exitThreshold: Int): Int {
            val memo = try { CredentialManager.getInt(LOCK_RSSI_KEY, 0) } catch (_: Throwable) { 0 }
            if (memo == 0 || memo > -40 || memo < -120) return exitThreshold
            return minOf(exitThreshold, memo + NEAR_FLOOR_MARGIN_DB)
        }

        /**
         * ★★★ 3.16.32：自动锁车那一刻记下净化基线，供 [effectiveNearFloor] 使用。
         *   只在锁车方向调用；数值不合理（无样本 / 明显在车内）就不覆盖旧值。
         */
        fun rememberLockRssi() {
            val v = lastJudged
            if (v == Int.MIN_VALUE || v > -40 || v < -120) return
            try { CredentialManager.putInt(LOCK_RSSI_KEY, v) } catch (_: Throwable) {}
        }

        // ═══════════ ★★★ 3.15.91（用户）：示波器原生侧采样缓冲 + 触发标注 ═══════════
        //   划掉后台后前端 WebView 进程死，localStorage 那套存不下划掉期间的波形；
        //   原生（前台服务保活）在采样循环里持续记录 + 落盘，重开 App 拉回完整波形。
        //   触发标注 = 「判定达成（本该发解锁/锁车）」时刻，无论自动控制开关都记 ——
        //   没开自动控制时只在波形上画竖线标注，不发任何指令（与 autoAction 完全解耦）。
        data class ScopePoint(val t: Long, val raw: Int, val filt: Int)
        data class ScopeTrigger(val t: Long, val action: String)

        private val scopeBuf = java.util.concurrent.ConcurrentLinkedQueue<ScopePoint>()
        // ★★★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
        //   媒体曲线的独立缓冲（scopeMedia 队列）/ 抽稀常量 / lastMediaScopeAt **整块删除** ——
        //   示波器只剩「原始采样 / 判定曲线 / 进入阈值 / 离开阈值」四要素。
        private val scopeTriggers = java.util.concurrent.ConcurrentLinkedQueue<ScopeTrigger>()
        /** ★3.16.33 趋势解锁「两窗确认」：上一帧的形状判定结果（D>0 ∧ R≤门限 ∧ 无尖峰 ∧ 无空档）。 */
        @Volatile private var lastTrendShapeOk: Boolean = false

        private var scopeLastSaveAt = 0L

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
        fun scopeAddPoint(t: Long, raw: Int, filt: Int) {
            scopeBuf.add(ScopePoint(t, raw, filt))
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
            try {
                val buf = JSONArray()
                for (p in scopeBuf) {
                    buf.put(JSONObject().apply { put("t", p.t); put("raw", p.raw); put("filt", p.filt) })
                }
                val trig = JSONArray()
                for (q in scopeTriggers) {
                    trig.put(JSONObject().apply { put("t", q.t); put("action", q.action) })
                }
                // ★ 3.16.12：媒体曲线已删除 ⇒ 不再落盘 `media` 段。
                scopeFile().writeText(
                    JSONObject().apply {
                        put("buf", buf); put("triggers", trig)
                    }.toString()
                )
            } catch (_: Throwable) {}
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
                        scopeBuf.add(ScopePoint(t, o.optInt("raw"), o.optInt("filt")))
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
            } catch (_: Throwable) {}
        }

        /** WebBridge 拉取：把原生缓冲 + 触发标注整体给前端（重开 App 恢复波形用）。 */
        fun scopeHistoryJson(): String = try {
            val buf = JSONArray()
            for (p in scopeBuf) {
                buf.put(JSONObject().apply { put("t", p.t); put("raw", p.raw); put("filt", p.filt) })
            }
            val trig = JSONArray()
            for (q in scopeTriggers) {
                trig.put(JSONObject().apply { put("t", q.t); put("action", q.action) })
            }
            // ★ 3.16.12：媒体曲线已删除 ⇒ 不再导出 `media` 字段。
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

        /** 诊断开关的落点 —— onCreate 注册实例方法，供静态入口（WebBridge）调用。 */
        @Volatile
        private var diagHook: ((Boolean) -> Unit)? = null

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

        /** 蓝牙直控开始：挂起判定（不再累计弱信号计时）。 */
        suspend fun beginAction() {
            actionBusy = true
            // ★★★ 3.16.30（方案 A）：直控前先停常连探针。
            //   车机对**未认证的 BLE 连接**有 24s 清理墙（日志实证 `status=8｜保持 24s`）。
            //   探针是「只连不认证」的常驻连接，平时每 24s 被踢一次再自己重连；直控建连
            //   若正好落在这个窗口里，就会被车机的清理动作一起断送。
            //   （PLATE_0001 熄火失败即此因：锁车单独重试成功、35s 后手动熄火成功。）
            //   直控期间靠近判定已被 actionBusy 挂起、也不读探针 RSSI ⇒ 停它零副作用。
            // ★★★ 3.16.53（用户 2026-10-18 拍板）：**停 ≠ 断** —— 旧 stop() 只是本地销毁
            //   客户端，ACL 断链在蓝牙栈里异步进行 ⇒ 主控 connectGatt 撞上没释放干净的
            //   旧连接，车机沉默、主控干等 45s「蓝牙通信超时」（PLATE_0003 实锤）。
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
            //   现在：等它就绪（≤ ACTION_READY_WAIT_MS），等不到就交给上层走新建连接，
            //   **绝不主动掐断一条正在认证的连接**。
            try {
                if (BleDirectSession.isRunning() && !BleDirectSession.isLive()) {
                    val until = System.currentTimeMillis() + ACTION_READY_WAIT_MS
                    while (System.currentTimeMillis() < until && !BleDirectSession.isLive()) delay(120L)
                }
            } catch (_: Throwable) {}
            // ★★★ 3.16.54（用户 2026-10-18「不管是哪个模式，控制前必须断开重连」）：
            //   广播模式没有常驻探针，但可能残留**上一条控车链的 GATT 会话**（链被取消时
            //   收尾是异步的）。等它真正空闲（≤2s）再放行，保证本条动作链拿到一条干净
            //   的新连接 —— 与常连模式的「探针让路」合起来，两种模式控车前都是先断干净。
            try { com.qinl.car.pub.bluetooth.BydBleSignClient.waitForIdle(2_000L) } catch (_: Throwable) {}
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
            } catch (_: Throwable) {}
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
         * ★★★ 3.16.67（用户 2026-10-20）：**最后一次「判定值低于进入阈值」的时刻**。
         *
         * 用途：阈值通道的归位补判护栏。
         *   现场（PLATE_0005 / PLATE_0008，3.16.66 双车同症）：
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
            // ★ 3.14.30：用户主动关 → 打标记，onDestroy 里不再自动复活
            userStopped = true
            try { ctx.stopService(Intent(ctx, BleScanService::class.java)) } catch (_: Throwable) {
            }
            // ★★★ 3.14.149：用户主动关时**必须撤掉已排的闹钟** —— 否则到点它会把服务
            //   违背用户意愿地又拉回来（这是"关了还自己起来"的成因）。
            try { ServiceWatchdogReceiver.cancel(ctx) } catch (_: Throwable) {}
            try { ServiceWatchdogReceiver.cancelLadder(ctx) } catch (_: Throwable) {}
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
         * ★★★ 3.16.71（用户 2026-10-21「定位权限需不需要？不需要就去掉」）：
         *   **绑好车之后不再需要定位权限**（也就不会再弹「位置信息」授权框）。
         *
         *   为什么可以不要：3.16.70 起判定 / 控车 / 车况全部走**已认证的 GATT 直连**
         *   （[BleDirectSession] 的 readRemoteRssi、0x05/0x04 帧），而主循环里
         *   「MAC 已绑定 + 纯直连 ⇒ 广播扫描整条停掉」—— 也就是说已绑定用户根本
         *   **不跑 startScan**，定位权限对他没有任何作用（它只影响扫描结果投递）。
         *
         *   为什么未绑定还要：没有 MAC 时唯一的路是扫广播认车（见主循环 mac.isEmpty() 分支），
         *   而本工程 2026-09-22 为修小米 HyperOS 弹窗 bug 去掉了 BLUETOOTH_SCAN 的
         *   neverForLocation ⇒ 扫描被系统按「定位能力」管辖，没有定位就是静默零投递
         *   （见 [systemLocationOn] 的证据链）。所以**认车阶段**仍要定位。
         *
         *   SDK < 31：没有 BLUETOOTH_* 运行时权限，扫描本身就必须定位 ⇒ 仍要求定位。
         */
        private fun requiredPerms(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val bound = try {
                    CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()
                } catch (_: Throwable) { false }
                if (bound) {
                    arrayOf(
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT
                    )
                } else {
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT
                    )
                }
            } else {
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
         * ★ 3.14.43（根因②的探针）：后台定位（ACCESS_BACKGROUND_LOCATION /「始终允许」）。
         * 2026-09-22 为修小米 HyperOS 弹窗 bug 去掉了 BLUETOOTH_SCAN 的 neverForLocation，
         * 从此 BLE 扫描依赖定位权限 —— 而 Android 10+ 的定位权限在**后台**要「始终允许」才生效：
         * 只有「仅使用期间允许」时，App 一进后台，系统就把 BLE 扫描结果整个丢弃。
         * Manifest 已声明 ACCESS_BACKGROUND_LOCATION，这里做运行时探针供通知/界面提示。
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
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            lm?.isLocationEnabled == true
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

    // ★★★ 3.16.x（用户定案「事件驱动 / 提到帧率」）：**每收到一帧本车广播就立即判一次**，
    //   采样率 = 车机真实帧率上限，不再被主循环 500ms 轮询丢掉中间帧。
    //   · 投递到主线程 ⇒ 与主循环的周期判定**串行**（[ProximityRssiFilter] 非线程安全，
    //     所有 feed / 判定必须落在同一线程；onScanResult 在 BLE 回调线程，故必须 post）；
    //   · [judgeScheduled] 去重：主线程已有待处理判定时不再堆叠（车机狂发也不爆队列）。
    @Volatile private var judgeScheduled = false

    /** ★ 3.16.x：近窗本车帧时间戳（帧率诊断用；onScanResult 写、诊断行读）。 */
    private val advFrameTimes = java.util.concurrent.ConcurrentLinkedQueue<Long>()

    /** ★ 3.16.x：把一次判定投递到主线程（事件驱动入口，见 onScanResult）。 */
    private fun postJudge() {
        if (judgeScheduled) return
        judgeScheduled = true
        handler.post {
            judgeScheduled = false
            try { evaluateProximity() } catch (_: Throwable) {}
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
            try { ensureScanAlive() } catch (_: Throwable) {}
            try { refreshNotification() } catch (_: Throwable) {}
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

    // ★★★ 3.15.103：**最后一次喂进 [rssiFilter] 的广播帧时间戳**。
    //   主循环 200ms 一轮，同一帧在新鲜期内会被反复读到 —— 只有 lastAdvHitAt 变了才喂，
    //   否则曲率窗会被「同值伪样本」灌满（斜率和跳变恒 0，两道闸门全废）。见 evaluateProximity。
    private var lastFedFrameAt = 0L

    /** ★ 3.16.28：常连模式下最后喂进滤器的探针读数时间戳（探针每 500ms 刷新一次 lastAliveAt）。 */
    private var lastProbeFedAt = 0L

    // ★★★ 3.16.40：上一个**新帧**到达的系统时刻（据 now 计算，不依赖广播时间戳的时钟基准）。
    //   用途 = 绝对阈值通道的空档拦截：新帧间隔 > FRAME_GAP_MAX_MS ⇒ 该帧不参与上穿判定。
    private var lastNewFrameAt = 0L

    /** ★ 3.16.41：平均新帧间隔（指数平滑，只统计正常帧）。空窗门限的自适应基准。 */
    private var avgFrameGapMs = 0L

    /** ★ 3.16.41：最近一次「空窗恢复」的时刻。恢复后 GAP_RECOVER_MS 内整段不判解锁。 */
    private var gapRecoverAt = 0L

    /** ★ 3.15.103：最近一次算出的功率域平均值（两次广播之间沿用，供界面动画与诊断对照）。 */
    private var lastMedV = Int.MIN_VALUE

    // ★★★ 3.15.108（用户在车里被误锁两次）：**锁车持续确认计时**。
    //   judged 首次低于离开阈值的时刻；持续 [prox.farConfirmMs] 不中断才真正锁车。
    //   信号回上阈值 / 被曲率·跳变闸拦掉 / 判走近 ⇒ 清零重新攒。
    //   0 = 关闭（回到 3.15.103 的单帧即锁，参数 prox.farConfirmMs 可调）。
    private var farSinceAt = 0L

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

    // ★★★ 3.15.103：原 nearStreak / farStreak（连续确认轮数）已删除 ——
    //   「解锁确认轮数」与「去抖次数」两个参数随用户指令整块移除，判定改为单帧命中即触发；
    //   防误触发的职责由 [ProximityRssiFilter] 的净化 + 曲率 + 跳变拦截承担。

    // ★★★ 3.14.144：主循环上一轮的时间戳。用来量「本轮间隔」——
    //   正常 1s；被 Doze 冻过就是几十秒。见 evaluateProximity 的失联护栏。
    @Volatile
    private var lastTickAt = 0L

    enum class State { NEAR, FAR, UNKNOWN }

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
        try { com.qinl.car.pub.cloud.WatchCloud.attach(applicationContext) } catch (_: Throwable) {}
        // ★★★ 3.16.x（用户定案「托管扫描」）：登记当前实例 —— 托管扫描结果经
        //   [onOffloadScanResults] 直接投喂给活着的实例（不再每次拉起服务）。
        svcRef = this
        // ★★★ 3.15.44（用户：「划掉后台拉起后为什么会执行锁车或者解锁动作」）：
        //   ① 方案 A —— 读回上次的靠近状态，别让重建把「当前在不在车边」抹成 UNKNOWN；
        //   ② 方案 B —— 无论恢复成败，先开 [REBUILD_SILENT_MS] 静默期，
        //      这段时间内状态机照常收敛，但不执行任何自动锁车/解锁（见 [autoAction]）。
        restoreProximityState()
        rebuildSilentUntil = System.currentTimeMillis() + REBUILD_SILENT_MS
        log("重建静默期：${REBUILD_SILENT_MS / 1000}s 内不执行自动锁车/解锁（先喂稳状态机）")
        createNotificationChannel()
        // ★★★ 3.14.197（用户 2026-10-09：「**检测我们 APP 是否在后台运行**，
        //   如果不能就让用户自己去做后台保活」）：
        //   服务每次**创建**都记一笔 —— 这是"后台到底有没有保住"的**唯一判据**。
        //   ⚠ 服务已在跑时 startForegroundService 是幂等的、不会走 onCreate，
        //     所以这里记到的每一次都真的是"服务被重建"（不是 60 秒心跳闹钟的噪音）。
        try { KeepAliveHelper.noteServiceLaunch(this) } catch (_: Throwable) {}
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bm.adapter
        CredentialManager.init(this)
        // ★ 3.16.x（用户定案）：真身过滤已停用（不可 offload、熄屏零投递）——
        //   进程内扫描一律走可 offload 的服务 UUID 过滤，服务重建后无需恢复过滤方式。
        // ★ 3.14.32：启动服务内的扫描看门狗（不依赖扫描协程，见 SCAN_WATCHDOG_MS 说明）
        serviceStartedAt = System.currentTimeMillis()
        handler.postDelayed(scanWatchdog, SCAN_WATCHDOG_MS)
        // ★★★ 3.16.x（用户定案「删掉屏幕事件重建」）：**不再注册熄屏/亮屏广播**。
        //   历史：3.14.136 靠「屏幕一变就重建扫描注册」抵消熄屏被掐投递。
        //   现在两件事让它变成纯粹的配额浪费：
        //     ① 托管通道（芯片侧执行，`ensureOffloadScan`）从服务启动一直挂到销毁，
        //        熄屏/Doze 全程投递 —— 熄屏的空窗已经被它填掉了；
        //     ② 进程内扫描的**注册并没有失效**，被掐的只是回调投递，亮屏后系统自己恢复。
        //   而每次亮屏+熄屏各重建一次 = 每次 2 次 startScan 配额（实测PLATE_0003
        //   六分钟 3 次亮灭 = 6 次重建，正好打满 30s 窗口），换来的是零能力提升。

        // ★★★ 2026-09-29 本地化：**小爱语音的 MQTT 长连挂在这里**。
        //   原来这一步是服务器上的 bridge.py 常驻订阅巴法云，现在服务器没了，
        //   App 自己连。挂在 BleScanService 上是故意的 —— 它已经是常驻前台服务
        //   （有通知栏 + 托管扫描），MQTT 跟着它活就行，
        //   **不再新起一个服务**：多一个常驻进程就多一份耗电，也多一个被系统杀的理由。
        //   没填巴法云 UID 时 start() 直接返回 false，一个线程都不起（零耗电）。
        try {
            com.qinl.car.pub.cloud.BemfaMqtt.onState = { c, note ->
                if (c) log("小爱语音已在线：$note") else log("小爱语音离线：$note")
            }
            com.qinl.car.pub.cloud.BemfaMqtt.start(this)
        } catch (_: Throwable) {
        }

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
        } catch (_: Throwable) {}
        log("服务创建（第 $bootCount 次）")
        // ★ 2026-09-29：结算上一段会话的保活在线率（服务重建 = 上一段会话结束）。
        //   与 bootCount 同一位置打点，两者合计就能看出「被杀得多不多、断了多久」。

        // 示波器「息屏取样本」开关的落点。
        diagHook = { on -> handler.post { applyDiagMode(on) } }
        // ★★★ 3.15.9x：划掉后台杀进程后，服务重建时恢复「息屏取样本」——
        //   读持久化标志，若上次开着就自动续上恒扫 + WakeLock，不让用户重开一次。
        try {
            if (CredentialManager.get(DIAG_MODE_KEY, "0") == "1") {
                diagMode = true
                handler.post { applyDiagMode(true) }
                log("诊断模式 ▶ 已从持久化恢复（上次息屏取样本未关）")
            }
        } catch (_: Throwable) {}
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
            } catch (_: Throwable) {}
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
                try { consumeScanResult(r) } catch (_: Throwable) {}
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
                motionWakeCount++
                // ① 短租约唤醒锁：传感器事件只是把进程**临时**解冻，CPU 可能马上又睡回去，
                //    而 GATT 重连 / 认证握手是异步的，必须有锁兜住这几秒。
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qinl:motionWake")
                    wl?.setReferenceCounted(false)
                    wl?.acquire(MOTION_WAKE_LEASE_MS)
                } catch (_: Throwable) {}

                // ② 直连会话：没启动就起来（幂等）；启动了但不在 LINK 上 → 掐掉退避立刻重连。
                val liveBefore = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
                try { BleDirectSession.ensureStarted(this@BleScanService) } catch (_: Throwable) {}
                try { BleDirectSession.nudgeReconnect(why) } catch (_: Throwable) {}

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
                try { log("运动唤醒处理异常（已忽略）：" + (t.message ?: t.javaClass.simpleName)) } catch (_: Throwable) {}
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
            try { goForeground(notificationText()) } catch (_: Throwable) {}
            return START_STICKY
        }
        // ★★★ 3.15.88：切「媒体形态」开关后由 [requestNotifyRefresh] 补的这条 ——
        //   只刷通知（buildNotification 内部会按新开关删旧建新渠道），不做其它任何事。
        if (intent?.action == ACTION_NOTIFY_REFRESH) {
            try { goForeground(notificationText()) } catch (_: Throwable) {}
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
                try { startForeground(NOTIFICATION_ID, buildNotification(notificationText())) } catch (_: Throwable) {}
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
            try { ServiceWatchdogReceiver.schedule(this, PERMISSION_RETRY_MS) } catch (_: Throwable) {}
            return START_NOT_STICKY
        }
        // ★★★ 3.16.x（用户定案「托管扫描」）：托管扫描由**系统按芯片命中**拉起服务 ——
        //   能走到这里就是「熄屏/进程不在时，托管通道真的把我们从系统拽起来」的实证。
        if (intent?.action == ACTION_OFFLOAD_SCAN) {
            log("★[托管扫描] 系统按蓝牙芯片命中唤醒服务（屏=${if (isScreenOn()) "亮" else "灭"}）")
            try { goForeground(notificationText()) } catch (_: Throwable) {}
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
            try { goForeground(notificationText()) } catch (_: Throwable) {}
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
        // ★★★ 3.16.x（用户「加入媒体蓝牙抑制自动控制」）：媒体蓝牙探测随服务的扫描生命期启停。
        //   init 只预取 A2DP/HFP proxy（拿连接态）；syncState 在「开关开 && 绑定了车机媒体蓝牙 MAC」
        //   时才真正起那一路无过滤低功耗扫描 —— 存量用户默认关，零影响。
        try { MediaBtProbe.init(this); MediaBtProbe.syncState() } catch (_: Throwable) {}
        scanWasAliveBeforeHeal = scanJob?.isActive == true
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
        try { ServiceWatchdogReceiver.schedule(this, heartbeatGapMs) } catch (_: Throwable) {}
        // ★★★ 3.16.79（用户「后台保护不稳定」）：**远期兜底心跳** —— 主心跳是"续排单链"，
        //   任何一环丢了以后就再没有下一次（ROM 清理闹钟 / 排闹钟抛异常 / 系统丢弃 PendingIntent）。
        //   多排一条 3 倍间隔（180s）、不同 requestCode 的独立闹钟，最坏情况也能自己爬回来。
        //   服务活着时它到点只是多跑一次自检，零副作用；已被杀时它就是第二根救命线。
        try { ServiceWatchdogReceiver.scheduleBackup(this, heartbeatGapMs * 3) } catch (_: Throwable) {}
        return START_STICKY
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
        try { scanJob?.cancel() } catch (_: Throwable) {}
        scanJob = null
        continuous = false
        continuousIdle = false
        // ★ 3.14.35：重建期间把「注册有效」标记清掉 —— 否则通知会拿旧的 true
        //   骗我们说是「附近没广播」，而其实是这次注册根本没成功。
        scanRegistered = false
        // ★★★ 3.16.57（PLATE_0003 02:00:00:00:00:03 实锤）：**不再每次换新实例**。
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
                try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(old) } catch (_: Throwable) {}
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
        // ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP 保活状态」）：
        //   划掉后台这一刻**立刻**刷一次通知 —— 用户划完抬头看通知栏，
        //   那一刻的读数必须是最新的（默认 2 秒节流会让他看到划掉**之前**的旧状态）。
        //   ⚠ 实测部分 ROM（小米 HyperOS）划掉任务时连本回调都不派 ——
        //     那也没关系：心跳闹钟每 60 秒会走 onStartCommand，那边同样会刷新。
        try { refreshNotification(force = true) } catch (_: Throwable) {}
        try {
            // ★★★ 3.14.149（**恢复 3.14.125 删掉的原设计**）：划掉后台后 **5 秒**把服务拉回来。
            //   这个闹钟是 AlarmManager → PendingIntent.getForegroundService **直指本服务**
            //   （Android 12+ 系统豁免路径），到点由系统替我们启动前台服务 ——
            //   这是划掉后台后唯一能真正复活服务的通道。
            //   ⚠ 实测部分 ROM（小米 HyperOS）划掉任务时**连 onTaskRemoved 都不派**，
            //     所以这条是"派到就赚到"；兜底还有 onDestroy 的 2s 闹钟 + Application 补拉。
            ServiceWatchdogReceiver.schedule(this, 5000L)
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

    @SuppressLint("MissingPermission")
    private fun startScanning(delayMs: Long = 0L) {
        // ★ 3.16.91：这里判「扫描权限」而不是「服务权限」—— 未绑车 + 没给定位时，
        //   服务该活着（直连/通知/保活都在），只是开不了扫。给一条能照做的指引，
        //   别再写成笼统的"缺少蓝牙权限"（用户会以为是"附近的设备"没给）。
        if (!canScan(this)) {
            log("缺少扫描权限（未绑定车机时扫描需要定位）→ 本轮不开扫，服务继续运行；" +
                "请到 系统设置 → 应用 → BYD 控车 → 权限 打开「位置信息」")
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
                    val roundMs = ROUND_MS_CONN
                    // ★★★ 3.14.164：用户绑 / 解绑车机后，filter 与判定分支都得按新 MAC 走 ——
                    //   检测到「挂载代次」变化就先把当前扫描注销，下一轮自动按新状态重挂。
                    if (lastFilterEpoch != scanFilterEpoch) {
                        lastFilterEpoch = scanFilterEpoch
                        stopContinuousScan(adapter)
                        log("车机绑定已变更 → 重新挂载扫描（目标=" +
                            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").ifBlank { "未绑定" } + "）")
                    }
                    val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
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
                        if (keepAliveLowScan) {
                            // ★★★ 3.16.86（用户 2026-10-22「低频扫描做成保活设置里可选项」）：
                            //   已绑定车机 + 纯直连（判定/控车/车况全走 BleDirectSession）时，
                            //   可选保留**一路低频广播扫描**当「喂活源」：
                            //     · 档位 = BALANCED（[scanSettingsIdle]），占空比低一个量级；
                            //     · 过滤 = 可 offload 的服务 UUID（[uuidOnlyFilters]），息屏也被芯片执行；
                            //     · 幂等注册 —— 只付一次 startScan 配额，不参与 stall 重建
                            //       （[ensureScanAlive] 在已绑定时早退），不会来回震荡。
                            //   目的**不是**换判定源（判定仍看直连 RSSI，[probeFresh] 优先）：车机广播
                            //   每命中一帧就驱动一次 onScanResult ⇒ 进程持续有活干，在系统的省电/冻结
                            //   评分里不算「闲着」，被冻住后也更快解冻 —— 这正是 3.15.27 保活好的机制之一。
                            //   代价：多一路常驻扫描 + 略耗电 ⇒ 所以是**可选项、默认关**。
                            if (!continuous) log("🫀 保活低频扫描：已绑定车机仍保留一路 BALANCED 广播扫描（只喂活，不做判定主源）")
                            ensureContinuousScan(adapter, idle = true)
                        } else {
                            if (continuous) log("📴 纯直连：车机地址已绑定 → 停掉广播扫描（判定/控车/车况全走直连）")
                            stopContinuousScan(adapter)
                        }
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
                            try { evaluateProximity(roundGapMs) } catch (_: Throwable) {}
                            // ★ 3.16.x 息屏保活：判定更新完 lastAdvHitAt 之后顺带维护 WakeLock
                            try { updateScreenKeepAlive() } catch (_: Throwable) {}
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
    private var continuous = false

    /**
     * ★★★ 3.16.86（用户 2026-10-22）：「**低频扫描做成保活设置里可选项**」。
     *
     *   落点 = 设置页「保活」卡里的开关（[AdvancedConfig] 的 `keepalive.lowScan`，默认关）。
     *   **每轮现读**（不缓存）：用户点一下开关，下一轮主循环（≈500ms 后）就生效，不用重启。
     *
     *   ⚠ 只影响「已绑定车机 + 纯直连」这条分支：未绑定时广播扫描本来就是认车的唯一手段，
     *     与这个开关无关（那边恒定按省电档常驻）。
     */
    private val keepAliveLowScan: Boolean
        get() = try { AdvancedConfig.bool("keepalive.lowScan") } catch (_: Throwable) { false }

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
            val shouldHold = !isScreenOn() &&
                now - lastCarNearAt <= 60_000L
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
                try { screenScanWakeLock?.acquire(WAKELOCK_LEASE_MS) } catch (_: Throwable) {}
            } else if (!shouldHold && screenScanWakeLock != null) {
                try { screenScanWakeLock?.release() } catch (_: Throwable) {}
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
                } catch (_: Throwable) {}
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
     *     （实测 `02:00:00:00:00:07`、`02:00:00:00:00:08`，RSSI -86~-93）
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
    private val scanSettingsContinuous = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        .setReportDelay(0)
        .build()

    /**
     * ★★★ 3.16.x：**未认车时的常驻省电档**（替代已删除的「扫 2s / 停 3s」窗口扫）。
     *
     *   删掉窗口扫之后，未认车也变成常驻扫描 —— 若仍用 LOW_LATENCY + 无过滤全量扫，
     *   就等于「装了 App 没绑车」的用户全程满速扫描，耗电明显。
     *   这里用 BALANCED + 不 stop：占空比低一个量级，但**注册只付一次配额**，
     *   且命中率远高于原来那个 2 秒短窗口（原窗口因占空比太低几乎扫不到设备）。
     *   认车后走 filterEpoch 变更路径重挂成 LOW_LATENCY 快档。
     */
    private val scanSettingsIdle = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
        .setReportDelay(0)
        .build()

    /** 当前持续扫描是否挂着省电档（档位变化要重挂，标记必须跟着走）。 */
    private var continuousIdle = false

    /** 进入「持续扫描」。已经在跑且档位一致就什么都不做。 */
    @SuppressLint("MissingPermission")
    private fun ensureContinuousScan(adapter: BluetoothAdapter, idle: Boolean = false) {
        if (continuous && continuousIdle == idle) return
        // ★ 档位切换（未认车 ↔ 已认车）必须重挂一次 —— 这是有意为之的一次配额，
        //   发生在「认车成功」那一刻，不是状态抖动。
        //   ⚠ 额度不够时**不停旧档**：停了却起不来等于空窗，宁可这轮还是旧档位。
        if (continuous && continuousIdle != idle) {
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
            scanner.startScan(inAppFilters(), if (idle) scanSettingsIdle else scanSettingsContinuous, scanCallback)
            val quotaUsed = noteScanStart()
            continuous = true
            continuousIdle = idle
            scanRegistered = true          // ★ 3.14.35：注册调用成功
            // ★ 3.16.64：每次注册都带配额水位 —— 诊断包里能直接数出这 30s 用了几次
            val quotaTxt = "｜配额 ${quotaUsed}/${SCAN_BUDGET_TOTAL}（30s 窗口）"
            if (idle) log("⚡ 未认车 → 常驻省电档扫描（BALANCED，一直扫不停）$quotaTxt")
            else log("⚡ 切持续扫描（LOW_LATENCY 快档）$quotaTxt")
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
        scanRegistered = false          // ★ 3.14.35：停扫后注册即失效
        try { adapter.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Throwable) {}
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
            .setReportDelay(0)      // 托管扫描要求 0（非 0 会抛 IllegalArgumentException）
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
        if (!offloadRegistered) return
        offloadRegistered = false
        try { adapter?.bluetoothLeScanner?.stopScan(offloadScanIntent) } catch (_: Throwable) {}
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

    private var targetRssi: Int = -100

    // ★★★ 3.15.90：**广播 RSSI 缓存**（判定源回退用）。
    //   症状（实测车 · 2026-10-13 铁证）：车机静置一夜后 autoConnect 整早连不上
    //   （挂 90s×N 重建、心跳 0/0），靠近判定 825 条诊断全「源=无｜状态=FAR」——
    //   3.15.8 起判定只吃连接 RSSI，连不上 ⇒ 永远 FAR ⇒ 走近不解锁 ⇒「罚站」。
    //   修法：未连接时若最近命中过本车广播（真身验证），用广播 RSSI 参与判定——
    //   这是 3.15.8 之前老版本的行为回归，连接 RSSI 仍优先。
    //   ★ 3.16.x：加 @Volatile —— 主循环（Dispatchers.IO）要读它决定采样档位，
    //     而写入在 BLE 回调线程（onScanResult），跨线程须保证可见性。
    @Volatile
    private var lastAdvRssi: Int = -100

    /** ★ 3.20.1：失联兜底被「未越过远离线」拦下时的日志节流时间戳（30s 一条） */
    private var lostBlockLogAt: Long = 0L

    /** 最近一次「真身命中的本车广播」时刻（onScanResult 写入，evaluateProximity 读）。 */
    @Volatile
    private var lastAdvHitAt: Long = 0L

    /** 广播样本的新鲜期：覆盖「发现扫 0.5s/停 3s」一整个周期 ⇒ 命中一次即可供完一轮确认。 */
    private val ADV_FALLBACK_MS: Long get() = AdvancedConfig.long("scan.advFallbackMs")

    // ★★★ 3.16.x（息屏保活）：屏灭期间持 PARTIAL_WAKE_LOCK，防止系统冻结进程/掐断 BLE
    //   扫描投递 —— 息屏断流 = 息屏下解锁/锁车全失效，这是生死问题。
    //   持锁条件 = 屏灭 && 车在身边（5 分钟宽窗）&& 开关打开；车不在身边立刻放锁省电。
    private var screenScanWakeLock: PowerManager.WakeLock? = null

    /** 最近一次确认「车在身边」的时刻（收到本车广播即刷新；息屏保活的持锁宽窗判据）。 */
    @Volatile
    private var lastCarNearAt = 0L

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
     * ★ 3.14.35：**扫描注册当前是否有效**。
     *
     * 用来区分两种「收不到数据」：
     *   · `scanRegistered == true` 却收不到 ⇒ **环境问题**（附近真的没有 BLE 广播）；
     *   · `scanRegistered == false`        ⇒ **注册/权限问题**（系统没让我们扫）。
     * 两者的排查方向完全不同，通知上必须能分开。
     */
    @Volatile private var scanRegistered = false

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
    private fun consumeScanResult(result: ScanResult) {
            // ★ 3.14.30：先无条件记账 —— 哪怕这台设备不是我们的车，
            //   它也证明了「扫描器此刻确实在工作」。
            lastAnyCbAt = System.currentTimeMillis()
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
                val macMatch = mac.equals(targetMac, ignoreCase = true) ||
                    (advId.isNotEmpty() && (
                        advId.equals(targetMac, ignoreCase = true) ||
                            (identityMac.isNotEmpty() && advId.equals(identityMac, ignoreCase = true))
                        ))
                //   ⚠ targetMac 为空（还没认车）时走下面的 looksLikeBydCar + 发现表，不受影响。
                if (!macMatch) {
                    val n = System.currentTimeMillis()
                    if (n - lastMacMismatchLogAt >= 60_000L) {
                        lastMacMismatchLogAt = n
                        log("· 已忽略别的比亚迪车广播：实际=$mac（目标=$targetMac" +
                            (if (advId.isNotEmpty()) "，其真身=$advId" else "") + "）")
                    }
                    return
                }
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
                    // ★ 3.15.67：未认车时，把「不像 BYD、但信号够强」的设备也采样一次（限频），
                    //   专为抓 U8 这类**新广播特征**的车机 —— 否则它们连一行证据都不留，
                    //   "扫不到车"就永远无从定位（原来直接 return）。
                    if (rssi in -85..-1) dumpUnknownDevice(result)
                    return
                }
                noteCandidate(mac, name, rssi)
            }

            // ★ 3.14.111：真实 BLE RSSI 恒为负；127/正数/0 都是无效哨兵（曾被当超强信号误解锁）。
            // ★★★ 3.14.126：同时记「新帧」—— frameSeq / lastFrameAt 是判定链判断
            //   「这一轮到底有没有收到新数据」的唯一依据（见 evaluateProximity 的喂样本条件与帧新鲜门）。
            // ★★ 3.15.92 纯广播模式：判定源 = 本车广播 RSSI，写入 targetRssi 供判定与界面。
            //   （历史注：3.14.143 曾令 lastRssi 专属「连接态」、由 GattProbe 每秒写入——GattProbe 已删，描述作废。）
            //   否则未连接时界面会在「广播值 ↔ -100」之间来回闪。
            targetRssi = if (rssi in -127..-1) rssi else RSSI_INVALID
            // ★★★ 3.15.90：真身命中 ⇒ 广播 RSSI 进缓存（未连接时判定源回退用，见 ADV_FALLBACK_MS）。
            if (rssi in RSSI_VALID_MIN..-1) {
                lastAdvRssi = rssi
                lastAdvHitAt = System.currentTimeMillis()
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
            try { l(lastRssi, proximityState, handshakeVerified) } catch (_: Throwable) {}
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
            proximityState = when (currentState) {
                State.NEAR -> "靠近"
                State.FAR -> "远离"
                else -> "未知"
            }
            log("靠近状态已恢复：$currentState（保存于 ${age / 1000}s 前）")
        } catch (_: Throwable) {}
    }

    /** ★★★ 3.15.44（方案 A）：把当前靠近状态 + 时刻落盘，供服务重建时读回。 */
    private fun persistProximityState() {
        try {
            statePrefs.edit()
                .putString(KEY_PROX_STATE, currentState.name)
                .putLong(KEY_PROX_STATE_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {}
    }

    /**
     * ★★ 3.14.26 判定（用户 2026-09-27：「防抖改回原来的思路」+「信号要极稳」）：
     *
     * 恢复用户 3.14.10 定案的防抖语义 —— **采 N 次、去掉一个最大一个最小再取平均，
     * 用平均出来的值决定进没进入 / 离没离开**（[RssiDebounce.average]）。
     *
     * 被取代的 3.14.14「林枢式」有两处致命点，正是「一会锁上一会解开」的根因：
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
        val enterThreshold = CredentialManager.getInt(CredentialManager.RSSI_ENTER, DEFAULT_RSSI_ENTER)
        val exitThreshold = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)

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
        val probeRssi = dsRssi
        val probeAliveAt = dsAlive
        val probeFresh = alwaysMode && probeRssi in RSSI_VALID_MIN..-1 &&
            probeAliveAt > 0L && now - probeAliveAt <= 3_000L

        val bleValid = probeFresh || advFresh
        val sampleValid = bleValid
        val rawSample = if (probeFresh) probeRssi else lastAdvRssi
        val srcTag = when {
            probeFresh -> "连接"
            advFresh -> "广播"
            else -> "无"
        }

        // ★ 连接活着 ⇒ 车机此刻确实在附近 ⇒ 刷新「新鲜度」
        //   （lastSeenAt 的语义从此是「最近一次确认车在附近」，不再只由广播刷新；
        //     WebBridge 判断"锁车值不值得先试蓝牙"就是读它。）
        if (sampleValid) markSeen()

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
        val newFrame = sampleValid && (
            if (probeFresh) probeAliveAt != lastProbeFedAt
            else lastAdvHitAt != lastFedFrameAt
            )
        // ★★★ 3.16.40：**新帧间隔**（空档检测）。0 = 本服务首次收到帧，无从比较。
        //   与 newFrame 同源：只有真来了新帧才算间隔，同一帧在新鲜期内复用不算。
        val frameGapMs = if (newFrame && lastNewFrameAt > 0L) now - lastNewFrameAt else 0L
        /* 空窗门限 = max(3s, 平均帧间隔×3)。
           ★ 3.16.41：**不能写死 3s** —— 低频广播车机（帧间隔可到 5s）会被判成"永远处于空窗"，
           解锁彻底失效。用平均间隔自适应，正常节奏永远进不了空窗分支。 */
        val gapLimitNow = maxOf(FRAME_GAP_MAX_MS, avgFrameGapMs * 3)
        // 空窗后的第一帧：间隔超限 ⇒ 不参与上穿判定（见 FRAME_GAP_MAX_MS）。
        val frameAfterGap = newFrame && frameGapMs > gapLimitNow
        if (newFrame) lastNewFrameAt = now
        // 空窗后的**观察期**：真凶不是"空窗那一帧"，而是空窗恢复后把跳变拆成两步 ——
        //   实锤 PLATE_0002 13:02:58~13:03:04 零帧 7s → 13:03:05 首帧 -57（相对断前 -85 跳 28dB）
        //   → 13:03:06 第二帧 -72，跨步只算 4dB，「平滑上穿 -73」成立 → 误解锁。
        //   所以只拦首帧不够，恢复后 GAP_RECOVER_MS 内整段不判解锁，等信号自己站稳。
        if (frameAfterGap) gapRecoverAt = now
        val inGapRecovery = gapRecoverAt > 0L && now - gapRecoverAt < GAP_RECOVER_MS
        // 平均间隔只在正常帧上更新（空窗帧会把平均值带偏，反而放过下一次空窗）
        if (newFrame && frameGapMs > 0L && !frameAfterGap) {
            avgFrameGapMs = if (avgFrameGapMs <= 0L) frameGapMs
                           else (avgFrameGapMs * 7 + frameGapMs) / 8
        }
        val judged: Int? = if (!sampleValid) null else if (newFrame) {
            // ★★★ 3.16.70：记「已喂过的帧时刻」也要用实际源（probeAliveAt），与上面 newFrame 同源，
            //   否则喂过了却记成 0 ⇒ 下一轮仍判"新帧" ⇒ 同一读数被反复灌进滤器（3.15.103 修过的那类污染）。
            if (probeFresh) lastProbeFedAt = probeAliveAt else lastFedFrameAt = lastAdvHitAt
            rssiFilter.feed(now, rawSample)
        } else {
            // 旧帧：沿用上一次的净化值（同一帧，值本就不变），不重复污染滤器
            rssiFilter.value() ?: rawSample
        }
        // ★★★ 3.16.67（用户 2026-10-20）：记「最后一次判定值到过阈值下方」的时刻。
        //   归位补判（见 nearHit）靠它当护栏：只有在 10 秒内真的在 -80 以下待过，
        //   才允许「上穿被空窗门吞掉」之后补判解锁 —— 防冷启动人在车里误解锁。
        if (judged != null && judged < enterThreshold) seenBelowEnterAt = now
        // 功率域平均（只喂新帧；两次广播之间沿用上次值）—— 界面动画 + 诊断对照，不参与判定
        val med = if (!bleValid) Int.MIN_VALUE else if (newFrame) {
            pushConnSample(rawSample).also { lastMedV = it }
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
        if (newFrame && judged != null) {
            scopeAddPoint(now, rawSample, judged)
            lastScopeWaveAt = now
        } else if (!bleValid && lastScopeWaveAt > 0L && now - lastScopeWaveAt >= 5_000L) {
            scopeAddPoint(now, 0, 0)   // 断点哨兵
            lastScopeWaveAt = now
        }

        // ★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
        //   媒体曲线的喂点（scopeAddMediaPoint 调用）已整块删除 —— 示波器不再有媒体那条线。

        // ── 对外状态（界面/通知读的就是这几个，语义与旧版一致）──────
        lastRssi = if (bleValid) rawSample else -100
        lastRssiAvg = if (bleValid) med.toDouble() else Double.NaN
        // ★ 3.15.104：判定值对外（界面「判定曲线」与「信号」格都读它，与判定同源）
        lastJudged = if (sampleValid && judged != null) judged else Int.MIN_VALUE
        lastFound = bleValid
        handshakeVerified = bleValid

        // ★★★ 3.16.28 常连模式：**失联基准**也要跟着换源 —— 探针读数不写 lastAdvHitAt，
        //   若仍只看它，常连模式下会恒为 0 ⇒「失联判锁」这条兜底永不触发 ⇒ 车开走都不锁。
        //   取两者最新值：哪条路活着就以哪条为准（定义提前，诊断行也读它）。
        // ★★★ 3.16.53（PLATE_0003 diag-20261018-200333 实锤「广播已失联 143s → 蓝牙锁车」）：
        //   **探针盲窗护栏**：常连模式下探针在运行、但**从未读到过有效读数**（lastAliveAt=0
        //   ⇒ 心跳/RSSI 全 0）⇒ hitAt 只能来自控车占用前的陈旧基准，"失联 143s"其实是
        //   "探针刚重启还没第一帧"，拿它判走远锁车 = 拿最脏的数据做最危险的决策。
        //   豁免窗 = 探针最近一次连上后 45s 内（连上后 500ms 就该有读数，45s 仍没有 = 探针
        //   真瞎，此时不再豁免、恢复失联兜底，"宁可漏锁窗口短、不可误锁零界"）。
        // ★★★ 3.16.70 残留清理：「探针盲窗」护栏要**跟着实际源**判，不能写死 GattProbe ——
        //   旧写法 `GattProbe.isRunning()` 在纯直连下恒 false ⇒ 护栏永不生效；
        //   而现在 hitAt 已经能来自直连，护栏必须能认出「刚连上 45s 内还没第一帧」。
        val probeBlind = alwaysMode && connConnectedAt > 0L &&
            probeAliveAt == 0L && now - connConnectedAt < 45_000L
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
        val hitAt = if (!alwaysMode) lastAdvHitAt
            else if (probeAliveAt > 0L) probeAliveAt
            else if (continuous) lastAdvHitAt
            else 0L

        // ── 诊断日志（1 秒一条，这是判读本版的主要窗口）──────────────
        //
        //   ★ 3.15.8 起把**整条组值序列**打出来：出问题一眼能看出「是滑动窗还没换完
        //     （混着旧值）还是真判反了」，以及「静止组数够没够（静止门控是否生效）」。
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
            val frameRateTxt = "%.1fHz(近5s %d帧)".format(advFrameTimes.size / 5.0, advFrameTimes.size)
            /* ★ 3.16.40：方案字段**原先写死「纯广播」** —— 常连模式下日志照样写"纯广播"，
               排查时被彻底带偏：现场就出现过「用户开着常连，日志写着纯广播 + 源=无」，
               被误判成"模式没开"。现在按实际 alwaysMode 如实写，并带上探针活性，
               一眼能分清「没开常连」和「开了但探针没读数」。
               ★ 3.16.40：**解锁判据**也要如实写（趋势/阈值）—— 原来不管趋势开没开，
               一律写「阈值」，PLATE_0002 就是被这行带偏成"趋势没生效"。 */
            val modeTxt = if (alwaysMode) "纯直连" else "纯广播"
            val diagTrendOn = try {
                com.qinl.car.pub.wui.BleRuntime.nearTrend(this@BleScanService)
            } catch (_: Throwable) { false }
            val schemeTxt = (if (diagTrendOn) "趋势" else "阈值") + "($modeTxt)"
            /* ★ 3.16.43：诊断行也要能看到**坡度**（曲率区间的核心量）——
               否则用户只能看到「弯折=0」却不知道当前到底在不在坡上。 */
            val diagWinMs = try {
                val w = com.qinl.car.pub.wui.BleRuntime.nearTrendWinMs(this@BleScanService)
                if (w > 0L) w else 5_000L
            } catch (_: Throwable) { 5_000L }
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
            log("靠近诊断 方案=$schemeTxt$probeTxt｜源=$srcTag｜帧率=$frameRateTxt｜RSSI=" +
                (if (sampleValid) "${rawSample}dBm" else "无") +
                "｜净化=${judged ?: "无"}｜中位=${if (med != Int.MIN_VALUE) "${med}dBm" else "无"}" +
                "｜阈值 进$enterThreshold/离$exitThreshold" +
                "｜弯折=${rssiFilter.curvatureD2()?.let { "${it}dB" } ?: "样本<3(降级)"}" +
                "｜坡度=${diagBend?.let { "%.2f".format(it.slope) } ?: "—"}dB/s(窗${diagWinMs / 1000}s/" +
                "涨${diagBend?.D ?: 0}dB)" +
                "｜半径R=${rssiFilter.curvatureRadius()?.let { r -> if (r >= 1e12) "∞" else "%.0f".format(r) } ?: "—"}" +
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
        //   代码还原自 3.15.6 / `_bak_3157_qinl-car-pub/BleScanService`，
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
            if (aliveMs >= lostLimit && currentState != State.FAR) {
                if (crossedFarLine) {
                    currentState = State.FAR
                    farSinceAt = 0L
                    proximityState = "远离"
                    // 失联 = 无样本 ⇒ 净化链（含曲率窗）清空
                    rssiFilter.reset()
                    log(">>> 远离（广播已失联 ${aliveMs / 1000}s ≥ ${lostLimit / 1000}s，" +
                        "末帧 ${lastAdvRssi}dBm / 末净化 ${lastPurified}dBm ≤ 远离线 $exitThreshold）→ 蓝牙锁车 <<<")
                    refreshNotification(force = true)
                    pushState()
                    scopeAddTrigger(now, "lock")   // ★ 3.15.91：失联判锁标注
                    autoAction("lock")
                    return
                }
                // 未越过远离线 ⇒ 只打日志（30s 一次，别刷屏），继续往下走正常判定
                if (now - lostBlockLogAt >= 30000L) {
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
        val trendOn = try {
            com.qinl.car.pub.wui.BleRuntime.nearTrend(this@BleScanService)
        } catch (_: Throwable) { false }
        val trendWinMs = if (trendOn) {
            try { com.qinl.car.pub.wui.BleRuntime.nearTrendWinMs(this@BleScanService) }
            catch (_: Throwable) { 10000L }
        } else 0L
        val curvBase = AdvancedConfig.int("prox.curvBaseDb").coerceIn(3, 30).toDouble()
        /* ★★★ 3.18.1（用户 2026-10-24「拆开 解锁和上锁的曲率分开 确定要用曲率判定」）：
           锁车方向的曲率基准**独立**，不再借解锁侧的 [prox.curvBaseDb]。
           为什么要拆：走近和走远的信号物理形状压根不对称 ——
             · 走近：人主动逼近，信号整体上行，幅度大（10~20dB），但也有「停一下看手机」的平台；
             · 走远：人背对车走，身体遮挡 + 多径衰减同时发生，下行**更缓更碎**（同一段距离掉得比走近慢），
               而且走到半路回头、绕车尾、开后备箱都会造出上行段。
           共用一个基准的结果就是二选一：基准按走近定（8dB）⇒ 慢慢走远攒不够 4.8dB，锁不了车；
           按走远定（小）⇒ 走近时的正常平台被当成「已经走远」。所以必须两套。 */
        val lockCurvBase = AdvancedConfig.int("prox.curvBaseDbLock").coerceIn(3, 30).toDouble()
        /* 曲率窗长：趋势解锁开了就用「趋势跨度」（用户已经理解这个时间尺度）；
           没开也要有 —— **锁车方向同样要走曲率区间**（用户原话「这个解锁曲率和锁车曲率
           压根没生效啊」），默认给 5 秒。 */
        val curvWinMs = if (trendWinMs > 0L) trendWinMs else 5_000L
        val needRise = maxOf(3.0, curvBase * 0.6)
        val bendMaxDb = (curvBase * 2.0).toInt().coerceAtLeast(6)
        /* 锁车侧同款公式，但基准独立：净跌幅下限 / 弯折上限都由 lockCurvBase 推导。 */
        val lockNeedFall = maxOf(3.0, lockCurvBase * 0.6)
        val lockBendMaxDb = (lockCurvBase * 2.0).toInt().coerceAtLeast(6)
        val stepJump = AdvancedConfig.int("prox.stepJumpDb").coerceAtLeast(1)
        val tri = rssiFilter.lastTriple()                 // (v2,v1,v0) 或 null
        val v1 = tri?.second ?: rssiFilter.prevValue()    // 上一帧净化值（可无）
        val dy = if (tri != null) tri.first - tri.second else rssiFilter.stepDeltaDb()
        val d2 = tri?.let { it.first - 2 * it.second + it.third }
        val stepOk = abs(dy) <= stepJump
        /* 逐帧「穿越那一步」的平滑性：单步 + 弯折。
           走近用 bendMax，走远放宽 1.5 倍（人离开是衰减＋遮挡＋多径，二阶差分天然更大）。 */
        /* ★★★ 3.16.90（用户 2026-10-23「一个是正曲率一个是负曲率，你是不是把两个判定写的一样？」）：
           曲率正负从此生效。d2 > 0 = 上弯（加速上升 = 靠近方向）；d2 < 0 = 下弯（加速下降 = 走远方向）。
           旧版两边都写 abs(d2) —— 拦「急弯」该两头拦（毛刺双向都有），但 abs 同时放行了两个本不该
           发生的形状：靠近上穿那一步带着急下弯（掉头/回落）、走远下穿那一步带着急上弯（信号回升）。
           默认阈值分离时方向由穿越起点背书、abs 无害；阈值一旦贴近/交叉（-80/-70 反设），
           两个方向的假穿越全都「平滑」过关 —— 曲率闸形同虚设。现在方向化：
             · 靠近上穿：d2 ≤ +bendMax（拦台阶）且 d2 ≥ −bendMax/2（不许明显下弯 = 正在掉头，拒判）；
             · 走远下穿：d2 ≥ −1.5×bendMax（原放宽保留）且 d2 ≤ +0.6×bendMax（走远中急回升 = 折返，不算下穿）。 */
        val smoothNear = stepOk && (d2 == null ||
            (d2 <= bendMaxDb && d2 >= -(bendMaxDb / 2)))
        /* ★ 3.18.1：走远方向改用它自己的弯折上限（lockBendMaxDb），不再借解锁侧的 bendMaxDb。 */
        val smoothFar = stepOk && (d2 == null ||
            (d2 >= -((lockBendMaxDb * 3) / 2) && d2 <= (lockBendMaxDb * 3) / 5))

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
        val crossedNear = newFrame && !frameAfterGap && !inGapRecovery &&
            v1 != null && v1 < enterThreshold && judged >= enterThreshold &&
            nearCrossSlopeOk
        val crossedFar = newFrame && v1 != null && v1 > exitThreshold && judged <= exitThreshold

        // ★★★ 3.16.22（用户 2026-10-16）：「**趋势解锁**」—— 做成**用户开关**（默认**关**），
        //   不再内置默认开。用户原话：「好多人是可以用的呀，只是有部分人出现了这个问题，
        //   **你不能一刀直接切**。」
        //
        //   问题（只影响一部分用户）：判定窗只有 10dB（进 -70 / 离 -80），而手机**揣兜 /
        //   被身体遮挡**会让**同一物理位置**的 RSSI 整体下移 10~15dB（用户实测：手拿到车边
        //   -63dBm，揣兜只有 -73~-78dBm）⇒ 揣兜走近永远上穿不了 -70，人贴到车边也不解锁（罚站）。
        //   （Android 没有公开的「是否在口袋里」API；传感器只能做辅助，见 AdvancedConfig 说明。）
        //
        //   开关语义：
        //     · **关（默认）** ⇒ 本判据整块不生效，判定 100% 走原来的绝对阈值 —— 存量用户零变化；
        //     · **开** ⇒ 解锁方向改用「**趋势 + 曲率**」，★3.16.33 判据**六条**（用户定案），
        //       全部是**形状 / 时间 / 位置**量，**没有一条问「涨了多少 dB」**（跑走快慢彻底无关）：
        //       ① **方向朝上**：D = 末值 − 窗内最低值 > 0（窗内最低 = 比较基准，不受兜里整体下移影响）；
        //       ② **形状直**：绕路比 R = L/D ≤ 门限（L = 相邻差绝对值之和＝实际路程；
        //          R≈1 直坡＝真走近，R 很大＝来回折返＝站定漂移。门限 = [prox.trendBendMaxX10]/10，
        //          默认 1.6，**这就是用户调解锁灵敏度的曲率旋钮**）；
        //       ③ **单步不跳**：|dy| ≤ [prox.stepJumpDb]（拦一帧内的暴跳）；
        //       ④ **位置够近**：judged > 动态地板（[effectiveNearFloor]：比锁车基线明显强了即脱离远侧）；
        //       ⑤ **防空窗/单窗抖动**：窗内相邻样本间隔 ≤ max(2.5s, 跨度/2)（扫描空窗后的第一窗不判，
        //          冀E 实锤：14s 空窗后 -89 跳上 -75 平台，裸判据会提前 65s 误解锁），
        //          且**相邻前一窗**也满足形状条件（两窗确认）；
        //       ⑥ **窗内无曲率尖峰**：max|d2y| < [prox.trendSpikeDb]（掏出手机式「台阶」
        //          的二阶差分是 ±30dB 级尖峰，真走近全程 ±1~5 —— 整窗拒判，净化摊薄也兜得住）。
        //       反直觉点：台阶的 R 也是 1.0，**拦台阶不能靠 R**，靠 ⑤持续性 + ⑥尖峰 + ③单步三道。
        //       「趋势跨度」= 时间旋钮（窗越长越不灵敏），②门限 = 形状旋钮，两旋钮正交。
        //       同时示波器隐藏解锁阈值线（那条线对趋势判定已无意义）。
        //
        //   为什么安全：
        //     ① 解锁是**安全方向**（多解一次不会把人困在车外）；
        //     ② 深远区漂移全部卡在 ④ 地板上（6 用户 3160 样本回放：漂移触发 180 次，误解锁 0）；
        //     ③ 掏出手机（台阶）：⑥ 整窗拒判 + 之后平台 D=0 永不触发 —— 不会掏个手机就解锁；
        //     ④ 锁车方向一字不动（不可逆方向，防误锁确认照旧）。
        //   ⚠ [prox.trendBendMaxX10] = 0 ⇒ 连趋势路径也关掉（留作高级设置里的兜底）。
        //   ★ 3.16.43：trendOn / trendWinMs / 曲率区间已在函数前段统一读好（曲率区间要用跨度换算坡度）。
        // ★ 3.16.33：绕路比门限（×10 存整数，16 = 1.6）。0 = 停用趋势判据。
        // ★★★ 3.16.51（用户 2026-10-18 20:05「我要的是一个曲率」）：绕路比独立旋钮已从设置页删除，
        //   门限改为**由「曲率基准」自动推导**：基准×2（默认 8 → 16 = R≤1.6，与原默认完全一致，
        //   行为零变化）。基准 3~30 ⇒ R 上限 0.6~6.0；coerceAtLeast(10) 保证 R≥1.0（L≥D 物理下限）。
        //   旧 prefs 里残留的 trendBendMaxX10 自定义值不再读取。
        val bendMaxX10 = if (trendOn) maxOf(10, (curvBase * 2.0).toInt()) else 0
        /* ★★★ 3.16.55（PLATE_0001 21:40 罚站 25s 实锤）：**大涨幅放宽绕路比**。
           窗内净涨 ≥15dB 的真走近，绕路比门限 ×2 —— 车边多径/遮挡会让窗内带折返抖动，
           净涨 30dB 的真实走近被 R=1.67~2.73 连拒 20s（「折返/漂移形状」）。
           小幅缓坡仍按原门限严判（防误锁一点不放松）；单步/尖峰/空窗三道闸照旧全过才动作。 */
        val trendRLimitX10: (Double) -> Int = { rise ->
            if (rise >= 15.0) bendMaxX10 * 2 else bendMaxX10
        }
        // ★ 3.16.32：动态地板 —— 见 [effectiveNearFloor]。
        val nearFloor = effectiveNearFloor(exitThreshold)
        // ★ 3.16.33：每帧都算窗形状（两窗确认需要上一帧的形状结果）。
        //   ★ 3.16.43：**与趋势开关解耦** —— 锁车方向也要用这个窗（锁车曲率同理要生效）。
        //
        //   ⚠ 采样稀疏时窗口自动放大：PLATE_0001 15:40 实测常连探针约 **4 秒一个点**，
        //     「趋势跨度 5 秒」的窗里只有 1~2 点 ⇒ pathBend 返回 null ⇒ 趋势解锁彻底失效（罚站）。
        //     所以不够 3 点就按 2× / 3× 扩窗，坡度用**实际窗长**换算（见下方 effSec）——
        //     判据仍是「每秒涨多少」，扩窗不改变语义，只保证有足够的点算出这条斜率。
        val slopeOk = bend != null && bend.slope in slopeLo..slopeHi
        val riseOk = bend != null && bend.D >= needRise
        val gapLimitMs = maxOf(TREND_GAP_MS, trendWinMs / 2)
        /* ★★★ 3.16.43：**曲率区间**（见上方 base → 区间的推导）。
             ⑥ 条判据里，原来的「D>0」「maxD2<spikeMax」升级成：
               · D ≥ needRise      —— 涨得够（平线/漂移过不去）
               · slope ∈ [lo, hi]  —— 坡度在区间内（太缓=没在走，太陡=突变）
               · maxD2 ≤ bendMax   —— 没台阶
             R（绕不绕）与 stepJump（单步暴跳）保持不变，两者与本区间正交。 */
        val shapeOk = bend != null && bend.D > 0 &&
            riseOk &&
            slopeOk &&
            bend.R <= trendRLimitX10(bend.D.toDouble()) / 10.0 &&
            abs(dy) <= stepJump &&
            bend.maxD2 <= bendMaxDb &&
            bend.maxGapMs <= gapLimitMs
        val prevShapeOk = lastTrendShapeOk
        lastTrendShapeOk = shapeOk
        // ★ 趋势路径 = 六条判据缺一不可（帧级「平滑穿越」准入 smoothNear 继续叠加保留）。
        val relLiftOk = newFrame && trendOn && shapeOk && prevShapeOk && judged > nearFloor
        val crossedNearRel = relLiftOk && smoothNear

        // ⚠ 若被相对提升判据兜住了，就不打「判定拦截」（否则日志自相矛盾：拦了又立刻解锁）
        if (newFrame && crossedNear && !smoothNear && !crossedNearRel) {
            log("判定拦截：跨步=${dy}dB 弯折=${d2?.let { "${it}dB" } ?: "—"}（靠近方向允许 ${-(bendMaxDb / 2)}~${bendMaxDb}dB，" +
                "正=上弯/靠近 负=下弯/掉头）｜靠近方向 平滑穿越未成立（净化 $v1 → $judged 跨线）")
        }
        // ★ 3.16.33：形状条件差哪条，如实写日志（免得开了「趋势解锁」却不动作、日志一片空白）。
        if (newFrame && trendOn && !shapeOk && bend != null) {
            val why = when {
                bend.D <= 0 -> "窗内没有净提升（末值 ${bend.base + bend.D} ≤ 基准 ${bend.base}）"
                !riseOk -> "净涨幅 ${bend.D}dB < 下限 ${"%.1f".format(needRise)}dB（太平缓，只在噪声里抖）"
                !slopeOk -> "坡度 ${"%.2f".format(bend.slope)}dB/s 不在区间 ${"%.2f".format(slopeLo)}~${"%.2f".format(slopeHi)}（" +
                    (if (bend.slope < slopeLo) "太缓=没在走" else "太陡=突变") + "）"
                bend.R > trendRLimitX10(bend.D.toDouble()) / 10.0 ->
                    "绕路比 R=${"%.2f".format(bend.R)} > 门限 ${trendRLimitX10(bend.D.toDouble()) / 10.0}" +
                        (if (bend.D >= 15) "（大涨幅已放宽 ×2）" else "") + "（折返/漂移形状）"
                abs(dy) > stepJump -> "单步 ${dy}dB > $stepJump"
                bend.maxD2 > bendMaxDb -> "窗内曲率尖峰 ${bend.maxD2}dB > $bendMaxDb（台阶/突变形状）"
                else -> "窗内采样空档 ${bend.maxGapMs / 1000.0}s > ${gapLimitMs / 1000.0}s（空窗后的第一窗不判）"
            }
            log("趋势形状未过：$why ｜ 窗=${usedWinMs / 1000.0}s 样本=${bend.n} 地板=$nearFloor")
        }
        if (newFrame && crossedFar && !smoothFar) {
            log("判定拦截：跨步=${dy}dB 弯折=${d2?.let { "${it}dB" } ?: "—"}（远离方向允许 ${-((lockBendMaxDb * 3) / 2)}~${(lockBendMaxDb * 3) / 5}dB）｜" +
                "远离方向 平滑穿越未成立（净化 $v1 → $judged 跨线）")
        }
        val nearHitAbs = crossedNear && smoothNear
        /* ★★★ 3.16.40（用户 2026-10-18）：**趋势接管时关掉绝对阈值通道**。
           原实现 3.16.22 起一直是 `nearHit = nearHitAbs || crossedNearRel`（并联），
           与「趋势解锁：已开启（解锁改用趋势+曲率判定，**解锁阈值线隐藏**）」的开关
           文案完全矛盾 —— 阈值线藏起来了，判定却照跑，用户看到的就是：
           **阈值线上明明没有曲线穿过，门却开了**。

           实锤（PLATE_0002 / 20261018.log）：
             · 13:02:34 解锁 → 「净化 -74 → -73 平滑上穿 -73」= 绝对阈值通道，**只差 1dB**；
             · 13:03:31 解锁 → 「趋势解锁：净化 -88 → -76 提升 12dB，未上穿绝对阈值 -73」。
           同一次下车两条通道各开一次门 ⇒ 长下坡上「锁了又开」。

           现在改成**互斥**：趋势生效则只认形状判据；趋势参数被关（bendMaxX10=0）
           或形状窗拿不到（bend=null：样本不足/异常）时，**退回**绝对阈值通道，
           保证任何情况下都有一条解锁路径存在，不会把用户关在车外。 */
        val trendTakeover = trendOn && bendMaxX10 > 0 && bend != null
        /* ★★★ 3.16.44（用户 2026-10-18 18:53「趋势靠近解锁也加入阈值判定」）：
           3.16.40 的互斥改成**双条件** —— 趋势接管时必须「形状过 + 净化值平滑上穿解锁阈值」
           两条都成立才解锁。实锤动机：PLATE_0002 13:03:31「-88 → -76 提升 12dB」在未上穿
           -73 的情况下被趋势通道开门 —— 形状对了但绝对位置还远（电梯里下行？隔墙位姿变化？）
           就是误解锁源。现在趋势只负责"形状像走近"，最终开门仍要值真的够近（≥ enterThreshold）。
           ⚠ 与 3.16.40 记录的"长下坡锁了又开"不冲突：那条是**锁车方向**的事，解锁方向
           加阈值只会让门更难开、不会更难关。
           ⚠ 保证仍有解锁路径：形状窗拿不到（bend=null）时退回纯阈值通道，同 3.16.40。 */
        /* ★★★ 3.16.67（用户 2026-10-20）：「**明明上穿解锁线了，为什么不不解锁**」——
           阈值通道（趋势解锁=关，也是绝大多数人的默认态）的归位补判。
           三处证据（3.16.66 双车）：
             · PLATE_0005 22:29:40 锁车三步占用 → 22:30 信号 -100→-70 陡升 → 波形上绿线一根没有；
             · PLATE_0008 22:21 同样一次上穿无绿线（第二次 22:22:25 才开）；
             · 两车设置里「趋势解锁」都是关 ⇒ 3.16.55 那条 relocatedRecently 补判
               写在 trendTakeover 分支里，对它们**完全不生效**（nearHit 直接等于 nearHitAbs）。
           条件（全部满足才补判）：
             · 趋势未接管（接管时走原双条件，不动它）；
             · 归位发生在 ABS_RELOCATE_MS 内；
             · 归位前 30 秒内确实低于过进入阈值（[seenBelowEnterAt] 护栏 = ABS_RELOCATE_MS × 3：
               断档本身就要吃掉 ~10s，若护栏与补判窗口同宽，正好卡在边界外判不过）；
             · 本帧是新帧、帧级平滑、现值 ≥ 进入阈值。
           防误开：归位本身要求「连续两帧 ≥ 进入阈值」，本就已证明位置在近侧；
             再加 seenBelowEnterAt 窗口 ⇒ 冷启动/人在车里（从没低于过阈值）永远不会补判。 */
        val absRelocatedHit = !trendTakeover &&
            relocatedNearAt > 0L && now - relocatedNearAt <= ABS_RELOCATE_MS &&
            seenBelowEnterAt > 0L && now - seenBelowEnterAt <= ABS_RELOCATE_MS * 3 &&
            newFrame && smoothNear && judged != null && judged >= enterThreshold
        val nearHit = if (trendTakeover) {
            // ★★★ 3.16.55：归位补判 —— 归位（连续两帧 ≥ 进入阈值）已证明"人确实到了近侧"，
            //   归位后 2 分钟内趋势形状合格的帧直接算过：等一个不可能再发生的"上穿"
            //   是把解锁事件吞在归位护栏里（PLATE_0001 21:40 罚站 25s 的真凶）。
            val relocatedRecently = relocatedNearAt > 0L && now - relocatedNearAt < 120_000L
            /* ★★★ 3.20.7（用户 2026-10-25「趋势解锁在现有逻辑上恢复」）：
               **第三条通路：纯形状 + 位置容差**（见 [TREND_POCKET_MARGIN_DB]）。
               3.16.44 的 `crossedNearRel && nearHitAbs` 要求"形状过 + 上穿 -70"，
               而揣兜的人永远上不到 -70 ⇒ 这开关等于没用。现在把位置门放宽到
               `enterThreshold − 8`（-78），形状 / 两窗确认 / 动态地板 / 平滑穿越
               全部原样保留 —— 只补"揣兜偏移"，不放松"像不像走近"。
               ⚠ 只有 trendOn 且形状窗算得出来（trendTakeover）才走这里；
                 趋势关闭的人仍然是纯阈值通道，行为零变化。 */
            val trendPocketOk = crossedNearRel && judged >= enterThreshold - TREND_POCKET_MARGIN_DB
            (crossedNearRel && nearHitAbs) || (crossedNearRel && relocatedRecently) || trendPocketOk
        } else nearHitAbs || absRelocatedHit
        // ★ 3.16.44：趋势形状过了但没上穿阈值 ⇒ 如实记一笔（原来是"阈值通道已关"，语义已变）。
        //   ★ 3.16.55：归位补判窗口内不再打这条（形状过即解锁，日志换到解锁行）。
        //   ★ 3.20.7：位置容差内（会开门）时也不再打这条 —— 否则日志自相矛盾。
        val relocatedRecently = relocatedNearAt > 0L && now - relocatedNearAt < 120_000L
        val withinPocketMargin = judged >= enterThreshold - TREND_POCKET_MARGIN_DB
        if (newFrame && trendTakeover && crossedNearRel && !nearHitAbs && !relocatedRecently && !withinPocketMargin) {
            log("趋势形状已过：窗 ${usedWinMs / 1000.0}s 内 ${bend?.base} → $judged 净涨 ${bend?.D}dB，" +
                "但位置 $judged 低于「阈值 ${enterThreshold} − 容差 ${TREND_POCKET_MARGIN_DB}」=" +
                "${enterThreshold - TREND_POCKET_MARGIN_DB} ⇒ **不判解锁**（形状对了但绝对位置还远）")
        }

        // ── 解锁：平滑上穿进入阈值（或 ★3.16.22 趋势解锁：提升量达标）──
        //   ★ 3.16.55：归位补判窗口内状态已是 NEAR 也允许进门（进门后立刻清标记，
        //     恢复"状态 NEAR 不重复解锁"的常态；标记只活 2 分钟）。
        val unlockFresh = currentState != State.NEAR ||
            (relocatedNearAt > 0L && now - relocatedNearAt < 120_000L)
        if (unlockFresh && nearHit) {
            currentState = State.NEAR
            proximityState = "靠近"
            relocatedNearAt = 0L
            // ★ 3.16.40：日志分支跟**判定来源**严格一致（原来用 nearHitAbs 判断，
            //   趋势接管时两条判据同时成立会误写成「平滑上穿」，又一次把人带偏）。
            if (!trendTakeover) {
                // ★ 3.16.67：区分「真上穿」与「归位补判」—— 后者是上穿被空窗门吞掉后的补偿，
                //   日志必须写清来历，否则又变成「曲线上没穿过线却开门」的悬案。
                val viaText = if (nearHitAbs) "平滑上穿 $enterThreshold"
                    else "★归位补判（上穿被空窗吞掉：归位 ${(now - relocatedNearAt) / 1000}s 前，" +
                        "低于阈值 ${(now - seenBelowEnterAt) / 1000}s 前）"
                log(">>> 靠近（源=$srcTag 净化 $v1 → $judged $viaText，跨步=${dy}dB 弯折=${d2?.let { "${it}dB" } ?: "—"}）→ 蓝牙解锁 <<<")
            } else {
                log(">>> 靠近（源=$srcTag **趋势解锁**：窗 ${usedWinMs / 1000.0}s 内 ${bend?.base} → $judged " +
                    "净涨 ${bend?.D}dB（下限 ${"%.1f".format(needRise)}）路程 ${bend?.L}dB" +
                    " 坡度 ${bend?.let { "%.2f".format(it.slope) } ?: "—"}dB/s（区间 ${"%.2f".format(slopeLo)}~${"%.2f".format(slopeHi)}）" +
                    " 绕路比 R=${bend?.let { "%.2f".format(it.R) } ?: "—"}≤${trendRLimitX10((bend?.D ?: 0).toDouble()) / 10.0}" +
                    " 尖峰 ${bend?.maxD2}dB≤$bendMaxDb；" +
                    (if (nearHitAbs) "已平滑上穿解锁阈值 $enterThreshold"
                     else if (relocatedRecently) "★3.16.55 归位补判（位置已由归位判据背书）"
                     else "★3.20.7 趋势通道（未上穿阈值，位置 $judged ≥ ${enterThreshold - TREND_POCKET_MARGIN_DB}，" +
                         "兜住揣兜/遮挡造成的 ${TREND_POCKET_MARGIN_DB}dB 整体下移）") +
                    "）→ 蓝牙解锁 <<<")
            }
            refreshNotification(force = true)
            pushState()
            scopeAddTrigger(now, "unlock")   // ★ 3.15.91：解锁标注
            autoAction("unlock")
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
        val unlockSuppress =
            (System.currentTimeMillis() - ActionFeedback.lastUnlockOkAt) < UNLOCK_LOCK_SUPPRESS_MS
        val farZone = judged <= exitThreshold
        /* 仅用于日志/诊断：掉得够深**不再具备准入效力**（见上 ①）。 */
        val farDeep = judged <= exitThreshold - FAR_MARGIN_DB
        val farSlopeOk = bend != null && bend.slope <= -lockSlopeLo && bend.slope >= -lockSlopeHi
        val farCurvOk = farSlopeOk
        /* ★ 3.18.1：归位（原状态 FAR 被纠正回 NEAR）之后一段时间内不建锁车窗。 */
        val lockAfterRelocate =
            relocatedNearAt > 0L && now - relocatedNearAt < LOCK_AFTER_RELOCATE_MS
        /* ★ 3.18.1：本轮**自身**就要归位（连续两帧已回到近侧）⇒ 更不许建锁车窗。
           归位判定写在锁车分支之后（见下方「状态归位」），不在这里提前挡一下，
           就会出现现场那一幕：07:37:37 归位与「远离确认窗开始」落在同一秒。 */
        val willRelocate = currentState != State.NEAR && v1 != null &&
            v1 >= enterThreshold && judged != null && judged >= enterThreshold
        val farEnter = farZone && smoothFar && farCurvOk && !unlockSuppress &&
            !lockAfterRelocate && !willRelocate
        /* ★★★ 3.18.1：确认期内「人掉头往回走」的两条作废判据（都换成**锁车侧**的量）：
             ① 窗斜率 ≥ +lockSlopeLo —— 明显上行（等效窗内净涨够 lockNeedFall）；
             ② 相对**建窗那一刻**的净化值回升 ≥ [LOCK_ABORT_RISE_DB] —— 慢速掉头也兜得住。
           旧版 ① 借的是解锁侧 slopeLo（+0.96dB/s），实测 +0.30 的上行永远够不着 ⇒
           确认期一秒不停地累计到 5s，一路锁过去（这正是本次误锁的直接成因）。
           ② 只用于**作废已建好的窗**、不参与准入，所以不会像「净涨否决准入」那样把真走远卡死。 */
        val farBase = farBaseJudged
        val farNetRise = if (farBase != null && judged != null) judged - farBase else 0
        val farRising = (bend != null && bend.slope >= lockSlopeLo) ||
            (farBase != null && farNetRise >= LOCK_ABORT_RISE_DB)
        if (!thawed && currentState != State.FAR && !unlockSuppress && !lockAfterRelocate &&
            !willRelocate &&
            (farEnter || (farSinceAt > 0L && farZone && !farRising))) {
            if (farSinceAt <= 0L) {
                farSinceAt = now
                farWarmCount = 0
                // ★ 3.18.1：记下建窗时的净化值，供「回升作废」判据比对。
                farBaseJudged = judged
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
            val heldMs = now - farSinceAt
            // 确认窗内第二次预热（第一次在建窗那一刻；间隔由 WARM_GAP_MS 再兜一层）
            if (heldMs >= 2_400L && farWarmCount == 1 && !actionBusy &&
                com.qinl.car.pub.bluetooth.BleDirectSession.warmUpForLockChain()
            ) {
                farWarmCount++
                log("远离确认中（${heldMs / 1000}s）：第二次预热蓝牙链路")
            }
            if (heldMs >= FAR_CONFIRM_MS) {
                currentState = State.FAR
                proximityState = "远离"
                log(">>> 远离（源=$srcTag 平滑进入远侧 $exitThreshold → 净化 $judged" +
                    "，已持续 ${heldMs / 1000}s，跨步=${dy}dB 弯折=${d2?.let { "${it}dB" } ?: "—"}" +
                    "，锁车曲率 基准=${lockCurvBase.toInt()}dB 净跌下限=${"%.1f".format(lockNeedFall)}dB" +
                    " 坡度=${bend?.let { "%.2f".format(it.slope) } ?: "—"}dB/s（区间 ${"%.2f".format(-lockSlopeHi)}~${"%.2f".format(-lockSlopeLo)}）" +
                    (if (farDeep) "，已低于阈值 ${FAR_MARGIN_DB}dB" else "") + "）→ 蓝牙锁车 <<<")
                // ★ 3.18.1：窗用完即清基准值。
                farBaseJudged = null
                refreshNotification(force = true)
                pushState()
                scopeAddTrigger(now, "lock")   // ★ 3.15.91：锁车标注
                autoAction("lock")
                return
            } else if (now - farConfirmLogAt >= 2000L) {
                farConfirmLogAt = now
                log("远离确认中：净化=$judged ≤ $exitThreshold 已持续 ${heldMs / 1000}s" +
                    "｜锁车曲率 坡度=${bend?.let { "%.2f".format(it.slope) } ?: "—"}dB/s" +
                    "（准入区间 ${"%.2f".format(-lockSlopeHi)}~${"%.2f".format(-lockSlopeLo)}）" +
                    " 相对建窗净涨=${farNetRise}dB（≥$LOCK_ABORT_RISE_DB 即作废）" +
                    "（需 ${FAR_CONFIRM_MS / 1000}s 才锁车；信号回上则重新计时）")
            }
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
            //   2 分钟内形状合格的帧可以直接补判解锁（见 nearHit 计算处的 relocatedRecently）。
            relocatedNearAt = System.currentTimeMillis()
            log("状态归位：连续两帧 ≥ $enterThreshold（$v1/$judged）但原状态=$was，仅归位、不动作" +
                "（★3.16.55 归位后 2 分钟内趋势形状合格将补判解锁）")
        } else if (currentState == State.UNKNOWN && v1 != null &&
            v1 <= exitThreshold && judged <= exitThreshold) {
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
        try { CredentialManager.put(DIAG_MODE_KEY, if (on) "1" else "0") } catch (_: Throwable) {}
        if (on) {
            try {
                diagWakeLock?.release()
                diagWakeLock = (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qinl:diagScope")
                    ?.apply { setReferenceCounted(false); acquire(WAKELOCK_LEASE_MS) }
            } catch (_: Throwable) {}
            // ★ 3.15.93：不再 restartScanning —— 持续扫描本来就不断，重启只是白烧一次
            //   startScan 配额（服务重建恢复 diagMode 时正是配额风暴的一环）。
            // ★ 3.15.97：过滤器换成可 offload 的 UUID 组 ⇒ bump 纪元让主循环重挂（不重启扫描）。
            bumpScanFilterEpoch()
            log("诊断模式 ▶ 息屏取样本：持 WakeLock + 恒扫 + UUID 过滤（息屏可存活，已持久化）")
        } else {
            try { diagWakeLock?.release() } catch (_: Throwable) {}
            diagWakeLock = null
            bumpScanFilterEpoch()   // ★ 3.15.97：切回真身/MAC 过滤
            log("诊断模式 ■ 已关闭：恢复恒扫（已持久化）")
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

    // ═══════════ ★★★ 3.16.14：被挡的自动控车也要进控车台账 ═══════════
    //
    //   用户 2026-10-16 质疑：「如果被挡了，为什么被挡的 **控车日志里面应该有显示**才对吧？」
    //
    //   背景（真因）：波形上的「锁车/解锁」竖线是 `scopeAddTrigger()` 打的**判定达成**标注，
    //     它与是否真发起控车**完全解耦**（见 3.15.91 注释）。而 [autoAction] 里任何一道门槛
    //     过去都是 `return` 了事、**一行台账都不落** ⇒ 用户看到「波形上有条线、控制日志里
    //     一条都没有」，直接判定 App 坏了。这不是"没锁上"，是"根本没发起、还没人告诉你"。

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
     * ★★★ 3.16.32（用户 2026-10-17 21:25「我要的是纯扫码功能的。我这个 APP 就是为了去除账户登录的」）：
     *   **「临时下车」判熄火只走扫码线 —— 账户线彻底不参与，不再"账户优先 + 扫码兜底"。**
     *
     *   实证（PLATE_0004 · 02:00:00:00:00:04）当初失败的原因：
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
    private suspend fun fetchBriefScanOnly(): Map<String, Any?>? {
        val hasQr = try { com.qinl.car.pub.cloud.WatchCloud.hasSession() } catch (_: Throwable) { false }
        if (!hasQr) {
            log("…本机没有扫码授权记录（本 App 不走账户登录）→ 取不到车况")
            return null
        }
        return try {
            val b = withContext(Dispatchers.IO) {
                com.qinl.car.pub.cloud.WatchCloud.attach(this@BleScanService)
                com.qinl.car.pub.cloud.WatchCloud.brief()
            }
            if (b.isEmpty()) {
                log("…扫码线返回空车况")
                null
            } else {
                log("…扫码线取到车况（${b.size} 字段）")
                rememberTempParkBrief(b)
            }
        } catch (t: Throwable) {
            log("…扫码线取车况失败（" + (t.message ?: t.javaClass.simpleName) + "）")
            null
        }
    }

    /** 把车况写进 [CarStateGate]（空壳不写）—— 下次判定直接吃 20s 新鲜缓存，不再拉云端。 */
    private fun rememberTempParkBrief(b: Map<String, Any?>): Map<String, Any?> {
        try {
            if (b["stale"] != true) {
                val j = JSONObject()
                for ((k, v) in b) {
                    try { j.put(k, v) } catch (_: Throwable) { }
                }
                CarStateGate.record(j.toString(), System.currentTimeMillis())
            }
        } catch (_: Throwable) { }
        return b
    }

    private fun logAutoSkipped(action: String, key: String, reason: String) {
        try {
            val k = "$action|$key"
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
                skipped = true,
                detail = reason,
                costMs = 0L,
                trigger = if (action == "unlock") "自动·走近" else "自动·离开",
                rssi = rssiForLog(),
                phone = CmdLogStore.phoneState(this),
            ))
        } catch (_: Throwable) {}
    }

    /**
     * ★ 3.14.14 自动动作：**本地蓝牙直控优先**（林枢式，动作在手机上完成）；
     * 蓝牙失败（没钥匙/握手不过/被拒）→ 云端兜底。
     * 用户指令「蓝牙解锁成功了就别走云端」—— 成功即 return，绝不重复发。
     */
    private fun autoAction(action: String) {
        // ★★★ 3.15.44（方案 B）：服务刚重建的静默期内**不执行自动控车**。
        //   状态机此时已把 currentState 收敛到正确档位（见调用点），静默期过后不会补发，
        //   所以这一刀只吃掉「重建瞬间的误触发」，不影响真正的走近/离开事件。
        val silentLeft = rebuildSilentUntil - System.currentTimeMillis()
        if (silentLeft > 0L) {
            log("自动${if (action == "unlock") "解锁" else "锁车"} → 已抑制：服务刚重建，" +
                "静默期剩余 ${(silentLeft + 999) / 1000}s（方案 B）")
            // ★ 3.16.14：被挡也要进控车台账（用户「被挡的应该有显示」）
            logAutoSkipped(action, "silent",
                "服务刚重建，静默期剩余 ${(silentLeft + 999) / 1000}s（先喂稳状态机，故本次不执行）")
            return
        }
        val isUnlock = action == "unlock"

        // ★★★ 3.16.32：锁车方向先记下「此刻的净化基线」—— 下次解锁用动态地板判，
        //   兜里 -94 锁车的，涨到 -86 就算脱离远侧，不用贴到 -70。
        //   放在静默期 return 之后：重建静默期里没真锁车，不该覆盖基线。
        if (!isUnlock) rememberLockRssi()

        // ★★★ 3.16.12（用户 2026-10-16 原话：「**只保留媒体蓝牙抑制开关**。
        //   **如果媒体蓝牙已连接，就不执行自动解锁**，这样不就好了吗？」）：**媒体蓝牙抑制**。
        //   判据（[MediaBtProbe.inCar]）：开关开 + 已绑车机媒体蓝牙 + 手机**此刻正连着**
        //   那台车机的媒体蓝牙（A2DP/HFP）。★ 不再看任何信号值 / 阈值 —— 就是一个布尔量。
        //   ⚠ 抑制的是**自动解锁**方向（严格按用户原话实现；语义 = 媒体蓝牙还连着 ⇒ 人跟车
        //     在一起，不做「自动解锁」这个多余动作）。
        //   开关默认关、未绑定 MAC 时空转 ⇒ 存量用户零影响。
        if (isUnlock && MediaBtProbe.inCar()) {
            val why = MediaBtProbe.inCarWhy().ifEmpty { "媒体蓝牙抑制生效" }
            log("自动解锁 → 已抑制：$why（媒体蓝牙已连接，不自动解锁）")
            // ★ 3.16.14：被挡也要进控车台账
            logAutoSkipped(action, "mediabt", "媒体蓝牙已连接（$why）—— 已开「媒体蓝牙抑制」，不自动解锁")
            return
        }

        // ★★★ 3.15.108（车内误锁实锤 09:32:45）：**自动锁车最小间隔**（prefs，跨重启/跨实例）。
        //   现场：一次误锁链（熄火+关车窗+锁车）完成后的同一秒又触发第二次 ——
        //   判定循环同状态重复触发 / START_STICKY 与看门狗两个实例各判一次。
        //   只作用于锁车（熄火/关车窗不可逆，绝不允许连做）；
        //   解锁是安全方向，一个字不加（走近该多快解锁还是多快）。
        if (!isUnlock && LOCK_COOLDOWN_MS > 0L) {
            val coolLast = try { statePrefs.getLong(KEY_LAST_AUTO_LOCK_AT, 0L) } catch (_: Throwable) { 0L }
            if (coolLast > 0L) {
                val left = LOCK_COOLDOWN_MS - (System.currentTimeMillis() - coolLast)
                if (left > 0L) {
                    log("自动锁车 → 已抑制：距上次成功锁车不足 ${LOCK_COOLDOWN_MS / 1000}s" +
                        "（还剩 ${(left + 999) / 1000}s）—— 防重复控车 / 双实例补刀")
                    // ★ 3.16.14：被挡也要进控车台账
                    logAutoSkipped(action, "lockcool",
                        "距上次成功锁车不足 ${LOCK_COOLDOWN_MS / 1000}s（还剩 ${(left + 999) / 1000}s）—— 防重复控车")
                    return
                }
            }
        }

        // 动作链互斥 + 最新意向覆盖（保留：防止重复/并发控车）
        val prevDir = activeActionDir
        if (prevDir.isNotEmpty() && prevDir != action) {
            log("动作链转向：$prevDir → $action，取消上一条未完成的链")
            try { activeActionJob?.cancel() } catch (_: Throwable) {}
            activeActionJob = null
            lastCloudActionAt = 0L               // 反方向是「最新意向」，旧冷却不再适用
            lastReportedStateClear()             // 让新方向不被「状态未变」挡下
        } else if (prevDir == action && activeActionJob?.isActive == true) {
            log("动作链已在执行（$action），本次跳过以免重复控车")
            // ★ 3.16.14：被挡也要进控车台账（同因 60s 去重，不会刷屏）
            logAutoSkipped(action, "busy", "同类动作链还在执行中，本次跳过以免重复控车")
            return
        }
        activeActionDir = action

        val job = CoroutineScope(Dispatchers.IO).launch {
            val t0 = System.currentTimeMillis()
            val trig = if (isUnlock) "自动·走近" else "自动·离开"
            val phoneSt = CmdLogStore.phoneState(this@BleScanService)
            // ★★★ 3.15.29（用户 2026-10-10）：**自动控车同样过车况门控** ——
            //   车辆运行中一律不执行任何远程控制（走近不解锁 / 走远不锁车）；目标状态已达成则跳过；
            //   判不出（缓存过期/没有）→ 默认执行。判据与手动路径**同源**（CarStateGate），不另起一套。
            when (val g = try { CarStateGate.gate(action) } catch (_: Throwable) { null }) {
                is CarStateGate.Decision.Block -> {
                    // ★★★ 3.16.82（用户 2026-10-22「B：被拦时现拉一次车况」）：
                    //   门控里的「后备箱开着」读的是**独立长记忆**（默认 15 分钟窗），
                    //   只由车况刷新更新 ⇒「开完箱→关好→走人」常常仍被拦，用户体感就是「延时」。
                    //   这里在**真被后备箱挡住时**现拉一次车况：新读数说已关 ⇒ 立刻放行继续锁车。
                    //   · 拉不到（无网/无扫码会话）⇒ 维持拦截（宁可少锁一次，也不把开着箱的车锁了）
                    //   · 只为后备箱这一条拉，其它拦截理由（运行中/已达成）不浪费云请求
                    var why = g.why
                    var blocked = true
                    if (!isUnlock && why.contains("后备箱")) {
                        log("自动锁车：门控说后备箱开着 → 现拉一次车况确认…")
                        val fresh = try {
                            withTimeoutOrNull(8_000L) { fetchBriefScanOnly() }
                        } catch (_: Throwable) { null }
                        val stillOpen = when {
                            fresh?.get("trunk_open") != null -> fresh["trunk_open"] == true
                            // 拉到了但没这个字段 / 根本没拉到 → 回落到写进缓存后的记忆判据
                            else -> try { CarStateGate.trunkOpenKnown() } catch (_: Throwable) { null } == true
                        }
                        if (!stillOpen) {
                            log("自动锁车：现拉车况显示后备箱**已关** → 解除拦截，继续锁车")
                            blocked = false
                        } else {
                            why = "后备箱开启中 → 不执行锁车（刚现拉车况确认仍开着，请先关好后备箱）"
                        }
                    }
                    if (blocked) {
                        log("自动${if (isUnlock) "解锁" else "锁车"} → 已阻止：$why")
                        ActionFeedback.report(this@BleScanService, action, false, "车况门控", why)
                        // ★ 3.16.14（用户「被挡的应该有显示」）：车况门控挡住 = 最典型的"被挡"，
                        //   过去只发通知、**控车台账里一行都没有**，用户完全看不到为什么没执行。
                        logAutoSkipped(action, "gate_block", "车况门控阻止：$why")
                        return@launch
                    }
                }
                is CarStateGate.Decision.Done -> {
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 跳过：${g.why}")
                    // ★ 3.16.14：目标状态已达成 → 同样落一条"未执行"，别让用户以为没反应
                    logAutoSkipped(action, "gate_done", "目标状态已达成，无需动作：${g.why}")
                    return@launch
                }
                else -> {}
            }
            // ★★★ 3.15.108（车内误锁第三道保险）：**锁车前复判判定信号**。
            //   持续确认（10s）保证触发时信号是持续低的，但「触发后人把手机从兜里掏出来」
            //   （信号数秒内回上）仍可能发生 —— 熄火/关窗是不可逆动作，发链前再看一眼：
            //   判定值已回到「离开阈值 + 2dB」以上 ⇒ 人在车边，整个链跳过。
            //   （解锁方向不加 —— 解锁是安全方向，宁可多解一次不可困人。）
            if (!isUnlock) {
                val exitNow = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)
                val j = lastJudged
                if (j != Int.MIN_VALUE && j > exitNow + 2) {
                    log("自动锁车 → 已中止：判定信号已回上 ${j}dBm（离开阈值 $exitNow）—— 人在车边，不发锁车链")
                    // ★ 3.16.14：被挡也要进控车台账
                    logAutoSkipped(action, "far_rebound",
                        "判定信号已回上 ${j}dBm（离开阈值 $exitNow）—— 人在车边，不发锁车链")
                    return@launch
                }
            }
            // 开关：走近解锁 / 离开锁车可单独关
            // ★ 3.15.114「临时下车」：勾选后暂停自动控制（不熄火、不清用户原开关），
            //   放在两个单独开关之前 —— 取消勾选即恢复原行为，用户不用重新设 autoNear/autoFar。
            // ★★★ 3.16.8（用户 2026-10-16）：「临时下车」豁免**以车辆未熄火为前提** ——
            //   勾选的前提本就是「人临时下车、车不熄火、别锁我」；一旦车辆已熄火，
            //   该场景即结束（人已真正离开/已下电），**锁车方向必须照常执行**，
            //   否则车停在外、人走远、门还开着且永不自动锁车（安全缺口）。
            //   · 车已熄火（engineOffMemo()==true）⇒ 对**锁车**方向豁免失效，继续往下走正常锁车链；
            //   · 未熄火 / 判不出（null）⇒ 维持豁免（**只暂停锁车**，见下）；
            //   ~~· **解锁方向不受熄火影响**：勾着就继续暂停自动解锁（人还在车边，避免解了又走、反复动作）。~~
            // ★★★ 3.16.21（用户 2026-10-16 定案·**推翻上面那句**）：「临时下车」**只豁免锁车方向，
            //   不再拦解锁**。用户原话：「临时下车不应该只拦截锁车，解锁功能不能被拦截吧」。
            //   实锤（v3.16.14 截图）：`10-16 21:31:14 解锁｜自动·走近｜未执行｜信号 -63 dBm`
            //   —— 人已贴到车边（-63dBm）却只因勾着临时下车被拦掉 ⇒ 站在门外罚站。
            //   原理由「人还在车边，避免解了又走、反复动作」被证伪：车没熄火 ≠ 人没走远，
            //   而人一定**会**回来。⇒ 解锁方向**完全不受** tempPark 管辖（照常走近解锁）；
            //   锁车方向完整保留 3.16.8 / 3.16.13 的熄火判据。
            //   ⚠ 因此本块内 isUnlock **恒为 false**（下面不再判它）。
            if (!isUnlock && com.qinl.car.pub.wui.BleRuntime.tempPark(this@BleScanService)) {
                // ★★★ 3.16.29（用户 2026-10-17 三条指令，**整体重写**）：
                //   「蓝牙锁车取消网络验证」→ 未勾临时下车时锁车零网络（现状已满足，不动）；
                //   「临时下车。一定要获取到车辆状态」→ **豁免必须建立在真实获取到的车况上**：
                //     ① 20s 内的新鲜车况有 → 直接用（零网络，省一发云请求）；
                //     ② 没有 → 现拉一次云端车况（force=true，8 秒超时）—— 这就是"一定要获取"；
                //     ③ **拉不到（无云端账号 / 无网 / 超时）→ 不再维持豁免，照常走自动锁车链**。
                //        旧实现（3.16.13）拿"判不出"当豁免、还回落 15 分钟长记忆，
                //        实锤后果 = 网络差 / 没配云端账号的车 **永远不自动锁**（用户报的丢锁场景）。
                //   判定结果：未熄火 → 豁免（暂停锁车）；已熄火 / 拉不到 → 照常锁车。
                //   ⚠ 只对锁车方向（本块入口已限定 !isUnlock）；解锁方向根本不进这里。
                var engineOn: Boolean? = try {
                    CarStateGate.engineOffFresh()?.let { !it }
                } catch (_: Throwable) { null }
                if (engineOn == null) {
                    log("已勾「临时下车」→ 正在获取一次车况（判定车辆是否已熄火）…")
                    val b = try {
                        withTimeoutOrNull(8000L) { fetchBriefScanOnly() }
                    } catch (t: Throwable) {
                        log("…拉车况异常：" + (t.message ?: t.javaClass.simpleName))
                        null
                    }
                    engineOn = b?.get("engine_on") as? Boolean
                    if (engineOn != null) {
                        log("…车况已取到：engine_on=$engineOn ⇒ " +
                            if (engineOn) "车辆未熄火" else "车辆已熄火")
                    } else if (b != null) {
                        log("…车况取到了但读不出熄火状态（engine_on 未上报）→ 无判据不豁免，照常自动锁车")
                    } else {
                        log("…车况没取到（账号线 / 扫码线都不可用，或超时）→ 无车况不豁免，照常自动锁车")
                    }
                }
                when (engineOn) {
                    true -> {
                        log("已勾「临时下车」且车辆未熄火 → 暂停自动锁车")
                        // ★ 3.16.14：被挡也要进控车台账（临时下车是最常见的"看着没反应"场景）
                        logAutoSkipped(action, "temppark", "已勾「临时下车」，车辆未熄火 → 暂停自动锁车")
                        return@launch
                    }
                    false -> log("已勾「临时下车」但车辆已熄火 → 豁免失效，照常自动锁车")
                    else -> log("已勾「临时下车」但车况未获取到 → 无车况不豁免，照常自动锁车")
                }
            }
            if (isUnlock && !com.qinl.car.pub.wui.BleRuntime.autoNear(this@BleScanService)) {
                log("走近自动解锁已关闭，跳过")
                // ★ 3.16.14：被挡也要进控车台账
                logAutoSkipped(action, "sw_near", "「走近自动解锁」开关已关闭")
                return@launch
            }
            if (!isUnlock && !com.qinl.car.pub.wui.BleRuntime.autoFar(this@BleScanService)) {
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
            //   ⚠ 必须「云端账号可用」才跳过 —— 否则纯蓝牙用户（没配云端账号）会被这条判据锁不上车。
            //   云端账号判定同源：CredentialManager.BYD_USERNAME 非空（登录直连 / 账户页保存过即有）。
            val connRssi = lastRssi
            val bleTooWeak = connRssi in RSSI_VALID_MIN..BLE_USABLE_MIN
            val cloudReady = try {
                CredentialManager.get(CredentialManager.BYD_USERNAME).isNotBlank()
            } catch (_: Throwable) { false }
            val skipBleFar = !isUnlock && bleTooWeak && cloudReady
            if (!isUnlock && bleTooWeak && !cloudReady) {
                log("自动锁车：广播信号 $connRssi dBm 很弱、但未配云端账号 —— 仍试蓝牙（避免锁不上）")
            }

            // ★★★ 3.15.3（2026-10-09，用户「Ab」）：蓝牙失败**真因**要带到云端兜底的文案里。
            //   否则台账/通知只显示云端那句（如"还没填比亚迪账号 / 密码"），
            //   把蓝牙的真因（如"车机不认这把蓝牙钥匙"）盖掉 —— 用户看不出哪一环坏了。
            //   作用域必须盖到下面的 reportGate，所以在 if 之外声明。
            var bleFailWhy = ""
            // ★ 3.16.37：本次失败台账的时间戳（0 = 蓝牙那段没跑，没有台账可改判）
            var bleLogTs = 0L
            if (mac.isNotEmpty() && keyOk && !skipBleFar) {
                // 直控期间挂起靠近判定（actionBusy），避免 GATT 占用期被误判。
                beginAction()
                var bleOk = false
                var bleDetail = ""
                // ★ 3.14.150：锁车联动开关 —— 关掉时锁车只发单条 0x07，台账/通知标签也要跟着改
                //   （再写"蓝牙联动"会让人以为空调 / 发动机 / 车窗都处理过了）。
                var lockChainOn = true
                try {
                    if (isUnlock) {
                        /* ★★★ 3.16.44（用户「按用户体验优先级修复」#6/#1 降级版）：
                           自动解锁蓝牙失败 **退避重试**，不再一次就放弃。
                           实锤（diag-20261018-164035 / PLATE_0002 16:32:26）：
                             · 息屏自动解锁 0.4s 报「连接断开」→ 立即转云端 → 云端也没网 → 双灭；
                             · 11 秒后用户手动点解锁（同一条链路）2.4s 成功。
                           ⇒ 链路本身可用，缺的是「断开后立刻重连会撞车机旧连接未释放」的时序
                             —— 隔 1~2 秒再连就通（16:39:15 秒败 → 16:39:22 隔 7s 就成功）。
                           预算：最多 3 次尝试、退避 1s/2s、总预算 12s（[BLE_RETRY_BUDGET_MS]）
                             —— 超预算立即转云端，不许把「转云端」拖成新的罚站。
                           ⚠ 只有**链路级**失败才重试（[BleLinkage.isLinkLevelFail]）；
                             业务级（车机拒绝码/零回执）重发一次还是被拒，直接转云端。 */
                        var attempt = 0
                        val tBle0 = System.currentTimeMillis()
                        while (true) {
                            attempt++
                            val r = try {
                                // ★★★ 3.16.69（用户「纯直连 + 蓝牙验证」）：已认证的活连接直接写帧，
                                //   不建连、不重跑认证、不等云端确认 —— 这是自动解锁最快的路径。
                                //   直连未就绪才回落到一次性会话（老路径）。
                                if (BleDirectSession.isLive()) {
                                    BleDirectSession.sendCommand(0x05)
                                } else {
                                    com.qinl.car.pub.bluetooth.BydBleSignClient.getInstance(this@BleScanService)
                                        .executeSignedCommand(mac, 0x05)
                                }
                            } catch (t: Throwable) {
                                Result.failure(t)
                            }
                            bleOk = r.isSuccess && r.getOrNull()?.isNotBlank() == true
                            bleDetail = r.getOrNull() ?: r.exceptionOrNull()?.message ?: "未知"
                            if (bleOk) break
                            val link = com.qinl.car.pub.bluetooth.BleLinkage.isLinkLevelFail(bleDetail)
                            val elapsed = System.currentTimeMillis() - tBle0
                            // ★★★ 3.16.81：**回执超时不重试** —— 车机大概率已经执行了，
                            //   只是没回帧；再发一次 = 车再解一次（用户看到的"执行两次"）。
                            if (!link || isReplyTimeout(bleDetail) || attempt >= 3 ||
                                elapsed > BLE_RETRY_BUDGET_MS) break
                            val wait = if (attempt == 1) 1000L else 2000L
                            log("自动解锁：蓝牙第 $attempt 次失败（$bleDetail）→ ${wait / 1000}s 后重试" +
                                "（第 ${attempt + 1}/3 次；仅链路级失败重试，总预算 12s）")
                            delay(wait)
                        }
                    } else {
                        /* ★★★ 3.16.44：自动锁车链 —— 链路级失败且**整链失败得快**（<15s）时
                           整链重试一次。16:39 现场：熄火 1s 秒败（「连接已断开」没被旧关键词
                           匹配上 ⇒ 没短路）→ 关车窗/锁车每步干等 23s，总 69.7s。
                           链内短路靠 [BleLinkage.isLinkLevelFail]（3.16.44 修好漏匹配后真能触发，
                           锁车是必选步仍会单独再试 —— 3.14.192 契约不变）。
                           这里补的是另一种情况：整链很快全灭（连车机都没给机会），
                           隔 2s 整链重来一次 —— 与解锁重试同一时序逻辑。
                           ⚠ 业务级失败绝不重试；整链第一次就跑了 15s 以上的也不重试
                            （那说明每步都在等超时，重来一次只会再罚一站，直接交云端）。 */
                        var attempt = 0
                        val tBle0 = System.currentTimeMillis()
                        while (true) {
                            attempt++
                            lockChainOn = CredentialManager.lockChainEnabled()
                            val oc = com.qinl.car.pub.bluetooth.BleLinkage
                                .runLockChain(this@BleScanService, mac, onStep = { m -> log("自动锁车：" + m) })
                            bleOk = oc.keyOk
                            bleDetail = oc.detail
                            if (bleOk) break
                            val link = com.qinl.car.pub.bluetooth.BleLinkage.isLinkLevelFail(bleDetail)
                            val elapsed = System.currentTimeMillis() - tBle0
                            // ★★★ 3.16.81：回执超时**不整链重试** —— 熄火/关窗/锁车会全部再跑一遍，
                            //   用户听到的是"咔哒"两轮。超时=结果未知，交给 5 秒复核用真车况判。
                            if (!link || isReplyTimeout(bleDetail) || attempt >= 2 ||
                                elapsed > BLE_RETRY_BUDGET_MS) break
                            log("自动锁车：蓝牙整链第 $attempt 次失败（链路级，耗时 ${elapsed / 1000}s）" +
                                "→ 2s 后整链重试一次（总预算 12s）")
                            delay(2000)
                        }
                    }
                } finally {
                    endAction()
                    // ★★★ 3.16.72（用户 2026-10-21「看一下还有什么功能是没有用的？也去掉」）：
                    //   原 `onGattSessionFinished()`（标记「2s 后主动重挂扫描」）**删除** ——
                    //   它是 3.15.108 为解决「GATT 直控结束后车机静默 25s、扫描要干等 50s 才重挂」
                    //   而加的补丁。3.16.70 起纯直连**根本不停扫也不再重挂扫描**（已绑 MAC 直接
                    //   stopContinuousScan），这条候选重挂永远没有消费者 ⇒ 与
                    //   maybeRescanAfterGatt / gattRescanPendingAt 一整条链一起清掉。
                }
                if (bleOk) {
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙直控成功（不发云端，5 秒后云端复核一次）")
                    // ★★★ 3.16.91（用户 2026-10-23「修」）：**锁车链里「熄火/关窗」失败不许被
                    //   一句"锁车成功"盖掉。**
                    //   现场（EF65A713C2D0 10-23 16:26）：链结果是 `熄火✗ → 关车窗✗ → 锁车✓`，
                    //   `bleOk=true`（车确实锁上了），于是这里发的是成功音 + 通知正文只写
                    //   「RSSI -80 dBm」—— 用户压根不知道**窗还开着**，第二天发现车里进灰/进雨。
                    //   台账里那串 ✗ 只有翻日志才看得到，通知栏什么都看不到。
                    //   ⇒ 锁车方向、且链里任何一步 ✗ 时，把链结果原样带进通知正文；
                    //     `ok` 仍然是 true（锁车结论不被污染：车确实锁上了，不会触发云端补锁）。
                    val chainMiss = !isUnlock && bleDetail.isNotBlank() &&
                        (bleDetail.contains("熄火✗") || bleDetail.contains("熄火候选✗") ||
                            bleDetail.contains("关车窗✗"))
                    val fbDetail = if (chainMiss) {
                        bleDetail + " ｜ 车已锁上，但车窗/熄火未完成（车内别放贵重物品）"
                    } else {
                        "RSSI $lastRssi dBm"
                    }
                    ActionFeedback.report(
                        this@BleScanService, action, true, "蓝牙直控·自动",
                        fbDetail
                    )
                    if (chainMiss) log("自动锁车：锁车成功，但链路有未完成步骤（$bleDetail）—— 已写进通知")
                    // ★★★ 3.16.37（用户：「自动锁车后 5 秒后调用一次云端检查车辆状态，如果没有执行
                    //   成功，云端兜底操作」）：**蓝牙自称成功也要复核** —— 蓝牙的"成功"只是拿到
                    //   执行结果帧，不等于车真锁上了（关窗被跳过的现场就有）。复核拿云端真车况裁决，
                    //   不达成则云端兜底，并把这条台账改判成最终结论。
                    val logTs = System.currentTimeMillis()
                    CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                        ts = logTs, action = action,
                        cn = ActionFeedback.cn(action),
                        via = if (isUnlock) "蓝牙直控"
                        else if (lockChainOn) "蓝牙联动" else "蓝牙锁车",
                        ok = true, detail = bleDetail,
                        costMs = System.currentTimeMillis() - t0,
                        trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                    setLastReportedState(if (isUnlock) "near" else "far")
                    if (!isUnlock) markAutoLockAt()
                    scheduleAutoRecheck(action, isUnlock, claimOk = true, logTs = logTs)
                    return@launch
                }
                // ★★★ 3.16.81（用户 2026-10-22「自动解锁/锁车为什么有时候会执行两次」）：
                //   **回执超时 ≠ 没做成。** 车机常常已经执行了、只是没回帧（3.16.77 / 10-21 21:17 实锤：
                //   cmd=0x07 写出去后零下行帧）。而 [BleLinkage.isLinkLevelFail] 的关键词表含
                //   「超时 / timeout」⇒ 这种超时被当成链路级失败 ⇒ 自动解锁最多重试 3 次、
                //   自动锁车整链再跑一遍（熄火→关窗→锁车）⇒ 车真的动了好几次。
                //   ⇒ 现在：超时**不重试、也不马上转云端兜底**（云端再发一次同样会重复），
                //     记一条"待核实"，交给 5 秒复核用真车况裁决：
                //       · 已达成（蓝牙新 0x3D / 云端确认）→ 改判成功，不发第二遍；
                //       · 没达成 → 复核才补发一次（这时补发是对的）。
                if (isReplyTimeout(bleDetail)) {
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙回执超时（车机可能已执行）→ " +
                        "不重试、不重复下发，5 秒后按真车况核实")
                    bleLogTs = System.currentTimeMillis()
                    CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                        ts = bleLogTs, action = action,
                        cn = ActionFeedback.cn(action),
                        via = if (isUnlock) "蓝牙直控·待核实"
                        else if (lockChainOn) "蓝牙联动·待核实" else "蓝牙锁车·待核实",
                        ok = false, uncertain = true,
                        detail = "蓝牙回执超时（车机未应答）：不重复下发，等 5 秒真车况核实",
                        costMs = System.currentTimeMillis() - t0,
                        trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                    scheduleAutoRecheck(action, isUnlock, claimOk = false, logTs = bleLogTs)
                    return@launch
                }
                bleFailWhy = bleDetail
                // ★★★ 3.16.85（用户 2026-10-22「Ac 做完后发布」·方案 C）：
                //   **蓝牙链失败不再立刻整链再打一遍云端。**
                //
                //   84 版现场（用户截图 11:58）：蓝牙链失败 → `reportGate` 立刻推云端整链 →
                //   同一分钟内 5 秒复核又来一次云端兜底 ⇒ 两轮请求撞在一起，
                //   第一轮被并发/频率拒绝（`云端兜底：熄火✓ 关窗✓ 锁车✗`），第二轮才成功。
                //   而"同一分钟打两轮"对车没有任何好处 —— 云端控车本身就不该被打成并发的。
                //
                //   ⇒ 现在：只留**一条**兜底路径 —— 5 秒后拿真车况裁决，不达成才由
                //     `CloudLockChain.run` 补发**一次**。蓝牙失败 ≠ 车没锁（回执丢帧常见），
                //     先核实再补发，比"立刻盲打第二遍"既快又稳。
                log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙失败：" + bleDetail +
                    "，不立即重复下发云端，5 秒后按真车况核实再兜底")
                bleLogTs = System.currentTimeMillis()
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = bleLogTs, action = action,
                    cn = ActionFeedback.cn(action),
                    via = if (isUnlock) "蓝牙直控·失败"
                    else if (lockChainOn) "蓝牙联动·失败" else "蓝牙锁车·失败",
                    ok = false, detail = bleDetail + " ｜ 网络=" + netStateText(),
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                scheduleAutoRecheck(action, isUnlock, claimOk = false, logTs = bleLogTs)
                return@launch
            } else {
                val whyBle = when {
                    mac.isEmpty() -> "未发现车钥匙"
                    !keyOk -> "钥匙未授权"
                    // ★ 3.14.181（改法「B」）：走远时连都没连上 —— 试蓝牙只会白等一次超时。
                    else -> "车机未连接（已远离）"
                }
                log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙不可用（$whyBle），跳过蓝牙直接走云端")
            }

            // ── 云端兜底 ──
            // 时间冷却只在这一段生效（蓝牙是实时判定 + 状态门控，不需要冷却）。
            val key = if (isUnlock) "near" else "far"
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastCloudActionAt < AUTO_ACTION_COOLDOWN_MS) {
                log("云端动作冷却中（${(nowMs - lastCloudActionAt) / 1000}s/${AUTO_ACTION_COOLDOWN_MS / 1000}s），本次不下发")
                // ★ 3.16.14：被挡也要进控车台账
                logAutoSkipped(action, "cloud_cool",
                    "云端动作冷却中（${(nowMs - lastCloudActionAt) / 1000}s/${AUTO_ACTION_COOLDOWN_MS / 1000}s），本次不下发")
                // ★ 3.16.37：被冷却挡下，但蓝牙那次是失败的 ⇒ 仍要 5 秒后拿真车况裁决，
                //   否则"冷却是为了防止重复"，却变成"没人管车到底锁没锁"。
                scheduleAutoRecheck(action, isUnlock, claimOk = false, logTs = bleLogTs)
                return@launch
            }
            if (lastReportedState() == key) {
                log("云端状态未变（$key 已执行过），跳过以免重复控车")
                // ★ 3.16.14：被挡也要进控车台账
                logAutoSkipped(action, "cloud_same",
                    "云端状态未变（${if (isUnlock) "已解锁" else "已锁车"}过），跳过以免重复控车")
                scheduleAutoRecheck(action, isUnlock, claimOk = false, logTs = bleLogTs)
                return@launch
            }
            lastCloudActionAt = nowMs
            reportGate(key, bleFailed = mac.isNotEmpty() && keyOk, bleWhy = bleFailWhy)

            // ★★★ 3.16.37（用户 2026-10-18「自动锁车后 5 秒调用一次云端检查车辆状态，没成功就云端
            //   兜底」）：**不管蓝牙/云端怎么报，5 秒后一律拿云端真车况裁决一次**。
            //   复核结果会**改判**上面那条台账（[CmdLogStore.revise]），最终只留一个明确结论。
            scheduleAutoRecheck(action, isUnlock, claimOk = false, logTs = bleLogTs)
        }
        // 记录本链的 Job 并挂完成回调 —— 只有「自己仍是当前链」时才清方向标记。
        activeActionJob = job
        job.invokeOnCompletion {
            if (activeActionJob === job) activeActionDir = ""
        }
    }

    /**
     * ★★★ 3.16.37（用户 2026-10-18 明确要求，取代 3.15.48 的「只针对未成功的」）：
     *   **自动锁车/解锁后 5 秒，一律调一次云端检查车辆真实状态；没达成就走云端兜底。**
     *
     *   为什么连"蓝牙自称成功"也要查：蓝牙的成功=拿到车端执行结果帧，不等于车真锁上了
     *   （现场：`熄火候选✗ → 关车窗⊘跳过 → 锁车✓` 报"成功"，窗其实没关）。
     *   而 3.15.48 只查失败路径 ⇒ 假成功永远查不出来。
     *
     *   流程：延迟 [AUTO_RECHECK_DELAY_MS]（5 秒，用户指定）→ 现拉云端车况（force）→
     *     · 已达成（解锁 → locked=false / 锁车 → locked=true）→ **改判成功**（不论前面怎么报）；
     *     · 未达成 → **云端兜底发一次**（解锁单条 / 锁车走云端链）→ 按兜底结果**改判成功/失败**；
     *     · 车况没取到 / 拿不到门锁字段 → 保留原结论，日志写明"复核未能取到车况"。
     *
     *   ⚠ 5 秒是用户指定值；车把状态推上云要 3~6 秒，所以必须现拉、不能读缓存。
     *   ⚠ 兜底只发幂等动作（锁/解锁），不碰后备箱/闪灯；后备箱开启中仍不补锁车。
     *   ⚠ 改判走 [CmdLogStore.revise]：台账一条记录只留**最终**结论，不出现"先失败后成功"两条。
     */
    private fun scheduleAutoRecheck(action: String, isUnlock: Boolean, claimOk: Boolean, logTs: Long) {
        val word = if (isUnlock) "解锁" else "锁车"
        // ★★★ 3.16.81（用户 2026-10-22 断网实测：蓝牙锁/解锁后主界面立刻刷新出真状态）：
        //   复核的**参照时刻** = 本次控车发出的时刻。只有这一刻**之后**收到的车况才算"这次操作的结果"，
        //   控车前那帧旧值正是"明明锁上了却判没锁上 → 再补发一次"（用户看到的"执行两次"）的元凶。
        val cmdAt = if (logTs > 0L) logTs else System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            delay(AUTO_RECHECK_DELAY_MS)
            try {
                // ★★★ 3.16.81（用户：「蓝牙能返回车况，蓝牙没问题就别走云端」）：
                //   **先蓝牙、后云端** —— 蓝牙在线且拿到的是「本次控车之后」的新读数，就直接用它裁决；
                //   蓝牙没连 / 读数不新鲜 / 不是控车后的 → 才回落到扫码线云端车况。
                //   收益：① 断网、地下车库也能复核（原来直接 return"没取到车况"）；
                //        ② 不再等云端 3~6 秒同步，避免读旧值误判 → 避免重复补发。
                val rb = recheckBrief(cmdAt)
                val b = rb.first
                val srcWord = if (rb.second == "ble") "蓝牙" else "云端"
                if (b == null) {
                    log("自动复核（$word）：没取到车况（蓝牙未连 / 读数不是本次控车后的 / 扫码线不可用）→ 保留原结论")
                    return@launch
                }
                val locked = b["locked"] as? Boolean
                val wantLocked = !isUnlock
                // ★★★ 3.16.38（用户 2026-10-18：「比如说用户选了熄火和关车窗，云端复核会不会复查
                //   出来没有熄火或者关车窗，然后复执行一次？」）：
                //   **必须逐项复查，不能只看门锁。** 勾了哪几步就查哪几步：
                //     · 熄火   → 云端 `engine_on`（powerGear 映射）必须为 false；为 true ⇒ 没熄火；
                //     · 关车窗 → 云端 `windows_open_n` 必须为 0（且 `windows_known>0` 才算有数据）；>0 ⇒ 窗还开着；
                //     · 锁车   → `locked` 必须为 true。
                //   任何一项没达成就走**云端兜底整链再执行一次**（云端链本身按勾选跑 熄火→关窗→锁车）。
                val picked = if (isUnlock) emptySet() else CredentialManager.lockSteps()
                val wantOff = picked.contains("off")
                val wantWin = picked.contains("windows")
                val engineOn = b["engine_on"] as? Boolean
                val winOpen = (b["windows_open_n"] as? Number)?.toInt()
                val winKnown = (b["windows_known"] as? Number)?.toInt() ?: 0

                val unmet = ArrayList<String>(3)
                if (locked != null && locked != wantLocked) {
                    unmet.add(if (isUnlock) "没解锁" else "没锁上")
                }
                // ★★★ 3.16.81：**蓝牙车况只有「门锁」这一项是实证过的**（用户断网实测：锁/解锁
                //   主界面刷新正确，来源就是 0x3D）。而 `engine_on`（官方 isCarStalled）与四窗百分比
                //   在秦L 上的口径**没有实证**，一旦拿它们判"没熄火 / 窗没关"就触发云端整链再跑一遍
                //   ⇒ 正好制造出用户抱怨的"执行两次"。所以蓝牙裁决只碰门锁，熄火/关窗仍以云端为准。
                val srcIsBle = rb.second == "ble"
                if (!srcIsBle) {
                    if (wantOff && engineOn == true) unmet.add("没熄火")
                    if (wantWin && winKnown > 0 && (winOpen ?: 0) > 0) unmet.add("窗没关(${winOpen}扇)")
                } else if (wantOff || wantWin) {
                    log("自动复核：本次用蓝牙车况，熄火/关窗两项口径未实证 → 这次不据此补发" +
                        "（locked=$locked 已够判锁车）")
                }

                // 「有判据」= 拿到门锁态；云端那份还可能带熄火/窗，所以云端分支放宽
                val judged = locked != null || (!srcIsBle && (wantOff || wantWin))
                if (unmet.isEmpty() && judged) {
                    // 全部达成（或门锁未知但勾选项都达成）⇒ 以复核为准记成功
                    log("自动复核（$word）：${srcWord}确认已达成（locked=$locked, engine_on=$engineOn, 窗开=${winOpen ?: "—"}/${winKnown}）→ 成功")
                    if (logTs > 0) {
                        CmdLogStore.revise(
                            this@BleScanService, logTs, true,
                            if (isUnlock) "蓝牙直控·复核确认" else "蓝牙联动·复核确认",
                            "5 秒${srcWord}复核：车辆已${word}" +
                                (if (wantOff) "、已熄火" else "") +
                                (if (wantWin) "、车窗已关" else "") +
                                "（此前蓝牙报${if (claimOk) "成功" else "失败"}，以复核为准）",
                        )
                    }
                    return@launch
                }
                if (unmet.isEmpty() && locked == null) {
                    log("自动复核（$word）：车况没取到门锁态 → 保留原结论")
                    return@launch
                }
                val unmetTxt = unmet.joinToString("、")
                // ★★★ 3.15.50（用户 2026-10-11「后备箱开启的状态。不进行锁车指令」）：
                //   复核补发锁车**同样**守这条 —— 后备箱开启中就绝不补发（与 CarStateGate 同规则，
                //   这里独立判是因为复核用自己的 force 车况、不经过 gate）。
                // ★★★ 3.16.81：蓝牙 brief 里**没有** `trunk_open`（官方 24 字段里尾门语义未实证），
                //   若这次裁决用的是蓝牙读数，就退回 CarStateGate 的**后备箱长记忆**（15 分钟窗口）来判 ——
                //   否则"蓝牙复核"这条路会把「后备箱开着不补锁车」这条护栏整条绕过。
                val trunkOn = when {
                    b["trunk_open"] != null -> b["trunk_open"] == true
                    else -> try { CarStateGate.trunkOpenKnown() } catch (_: Throwable) { null } == true
                }
                if (!isUnlock && trunkOn) {
                    log("自动复核（锁车）：$unmetTxt，但后备箱开启中 → 不补发锁车")
                    if (logTs > 0) {
                        CmdLogStore.revise(
                            this@BleScanService, logTs, false, "蓝牙联动·失败",
                            "5 秒${srcWord}复核：$unmetTxt（后备箱开启中，按规则不补锁车）",
                        )
                    }
                    return@launch
                }
                log("自动复核（$word）：复核发现【$unmetTxt】→ **云端兜底再执行一次**")
                if (isUnlock) {
                    val d = CompletableDeferred<Pair<Boolean, String>>()
                    CloudCmdQueue.submit("unlock", emptyMap(), object : CloudCmdQueue.Callback {
                        override fun onQueued(id: Int, ahead: Int) {}
                        override fun onRunning(id: Int) {}
                        override fun onDone(
                            id: Int, ok: Boolean, note: String, detail: String,
                            cancelled: Boolean, costMs: Long
                        ) {
                            d.complete((ok && !cancelled) to detail.ifBlank { note })
                        }
                    })
                    val (good, why) = d.await()
                    log("自动复核兜底解锁 → ${if (good) "成功" else "失败"}：$why")
                    if (logTs > 0) CmdLogStore.revise(
                        this@BleScanService, logTs, good, "蓝牙失败→云端兜底", "云端兜底解锁：" + why,
                    )
                } else {
                    // ★★★ 3.16.87（用户 2026-10-22「把这个防风控的代码 把自动操作的兜底拦截去掉」）：
                    //   **兜底整链必须 `guarded = false`。**
                    //
                    //   现场根因（本次排查实锤）：5 秒复核判定「没锁上」→ 走到这里 → 兜底链的
                    //   lock 步带着 `guarded = true` → `CloudCmdQueue.guard()` 发现 5~8 秒前
                    //   刚发过一次 lock（主链那一轮）→ `10 秒内不重复发` → **拦在入队之前，
                    //   云端连请求都没见到** → 回调 `ok=false / cancelled=false` →
                    //   兜底链判 `锁车✗` → 台账写"失败"。
                    //
                    //   ⇒ 用户看到的「云兜底也没锁上」，真相是**兜底那一下根本没发出去**：
                    //     防风控的代码把兜底给防死了。
                    //
                    //   为什么可以免控：能走到这里的前提是「真车况确认没锁上」，而且主链
                    //   已经隔了 5 秒以上、兜底整链只跑**一次**。风控要拦的是"一秒发三遍"
                    //   这种无脑重复，不是这种"查证后补一把"。撞 224 的 20 秒冷却同样跳过
                    //   （guarded=false ⇒ [CloudCmdQueue.markRisk] 不记、[CloudCmdQueue.guard] 不调用）。
                    //
                    //   ⚠ 只放开**自动兜底**这一条：reportGate 主链、手动按钮、小爱语音
                    //     全都照旧（主链仍带 true 用于防抖）。
                    val oc = CloudLockChain.run(
                        onStep = { m -> log("自动复核兜底锁车：" + m) },
                        guarded = false
                    )
                    log("自动复核兜底锁车 → ${if (oc.keyOk) "成功" else "失败"}：${oc.detail}")
                    if (oc.keyOk) { setLastReportedState("far"); markAutoLockAt() }
                    if (logTs > 0) CmdLogStore.revise(
                        this@BleScanService, logTs, oc.keyOk, "蓝牙失败→云端兜底",
                        "5 秒${srcWord}复核发现【$unmetTxt】→ 云端兜底：" + oc.detail,
                    )
                }
            } catch (t: Throwable) {
                log("自动复核异常（$word）：" + (t.message ?: t.javaClass.simpleName))
            }
        }
    }

    /**
     * ★★★ 3.16.81（用户 2026-10-22「蓝牙能返回车况，为什么全走云端复核」）：
     *   **复核取数：先蓝牙、后云端。**
     *
     *   依据（用户断网实测）：断网后蓝牙解锁/锁车，主界面照样刷新出对应状态 ⇒ 车机确实回了
     *   0x3D 车况帧（`BleDirectSession.onCarCondition`），而且内容是真值（界面只认 `brief.locked`，
     *   前端无任何本地乐观置位，已逐行核对）。
     *
     *   ⇒ 修正 3.16.75 的措辞：不是「车机不答 0x3D」，而是「车机**不答主动查询帧**（op=0x01 →
     *     只回 0x2b），但**状态变化后会主动推 0x3D**」。所以 5 秒复核完全可以让蓝牙自己裁决。
     *
     *   为什么必须要求「读数时刻 > 控车时刻」（[cmdAt]）：
     *     控车前收到的那帧 0x3D 是**旧状态**（比如还显示未锁）。拿它当复核依据，
     *     就会把"已经锁上了"判成"没锁上" → 立刻补发一次云端锁车 ⇒ **用户看到执行两次**。
     *     这也是 3.16.37 用云端复核时反复出现的误判来源（车推云本来就慢 3~6 秒）。
     *
     *   @return first = 车况（键名同云端 brief，直接喂后面的判定）；second = "ble" / "cloud"
     */
    private suspend fun recheckBrief(cmdAt: Long): Pair<Map<String, Any?>?, String> {
        val ble = bleRecheckBrief(cmdAt)
        if (ble != null) return ble to "ble"
        val cloud = try { fetchBriefScanOnly() } catch (_: Throwable) { null }
        return cloud to "cloud"
    }

    /**
     * 从蓝牙直连的最近一帧车况（0x3D）取复核用 brief。
     *
     * @return null = 蓝牙不可用 / 没有读数 / 读数早于本次控车 / 读数已过期
     */
    private fun bleRecheckBrief(cmdAt: Long): Map<String, Any?>? {
        return try {
            if (!com.qinl.car.pub.bluetooth.BleDirectSession.isLive()) return null
            val at = com.qinl.car.pub.bluetooth.BleDirectSession.lastCarConditionAt
            if (at <= 0L) return null
            // ★ 关键：必须是**本次控车之后**收到的读数；否则是旧值，会把成功误判成失败并补发
            if (at <= cmdAt) {
                log("自动复核：蓝牙最新车况早于本次控车（${cmdAt - at}ms 前）→ 不用它裁决，转云端")
                return null
            }
            val age = System.currentTimeMillis() - at
            if (age > BLE_RECHECK_FRESH_MS) {
                log("自动复核：蓝牙车况已 ${age / 1000}s 未更新（>${BLE_RECHECK_FRESH_MS / 1000}s）→ 转云端")
                return null
            }
            val j = com.qinl.car.pub.bluetooth.BleDirectSession.latestBriefJson ?: return null
            val o = org.json.JSONObject(j)
            val m = HashMap<String, Any?>()
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                m[k] = if (o.isNull(k)) null else o.get(k)
            }
            log("自动复核：采用蓝牙车况（${age}ms 前，locked=${m["locked"]} engine_on=${m["engine_on"]}）")
            m
        } catch (t: Throwable) {
            log("自动复核：蓝牙车况不可用（" + (t.message ?: t.javaClass.simpleName) + "）→ 转云端")
            null
        }
    }

    /** 复核用蓝牙读数的最大可接受年龄（超过就回云端，绝不拿旧值下结论）。 */
    private val BLE_RECHECK_FRESH_MS = 20_000L

    /**
     * ★★★ 3.16.81 —— 这条失败是不是「控车帧已经发出去、只是没等到回执」。
     *
     * 为什么要单独判：这种超时**结果未知**（车机很可能已经执行）。若按链路级失败处理，
     * 上层会重试 / 转云端兜底，等于让车再执行一遍 —— 用户看到的就是「自动锁车执行了两次」。
     *
     * 只认明确表示"帧已发、等回执超时"的措辞：
     *   · 直连路径：`控车回执超时 8000ms（车机未应答）`（BleDirectSession 实现）；
     *   · 其它等价写法：`应答超时`。
     * ⚠ 连接超时 / 握手无应答**不算** —— 那种帧其实没发出去，重试是对的。
     */
    private fun isReplyTimeout(why: String): Boolean {
        val s = why.lowercase()
        if (s.contains("握手") || s.contains("连接")) return false
        return s.contains("回执超时") || s.contains("应答超时")
    }

    /** ★ 3.15.48：自动控车"未成功"后的云端复核延时（用户指定 5 秒）。 */
    private val AUTO_RECHECK_DELAY_MS = 5_000L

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
        try { statePrefs.edit().remove(KEY_LAST_REPORTED_STATE).commit() } catch (_: Throwable) {}
        // ★ 3.15.108：动作链转向（如走近解锁）时一并清掉锁车冷却 ——
        //   「人走远→锁→人走近→解→人又走远」是完整的新意向，旧冷却不该挡住新的锁车。
        try { statePrefs.edit().remove(KEY_LAST_AUTO_LOCK_AT).commit() } catch (_: Throwable) {}
    }

    /**
     * ★ 3.14.113：给控制记录用的**有效**信号值。
     *   真实 BLE RSSI 恒为负；-100/-127/正数都是「没扫到 / 无效哨兵」，
     *   一律记 0（界面显示成「--」），不把失真值写进台账误导判断。
     */
    private fun rssiForLog(): Int = if (lastRssi in RSSI_VALID_MIN..-1) lastRssi else 0

    private fun setLastReportedState(v: String) {
        try {
            statePrefs.edit().putString(KEY_LAST_REPORTED_STATE, v).commit()
        } catch (t: Throwable) {
            log("状态记忆没能写入（不影响本次控车，但重启后可能重复上报）")
        }
        // ★ 3.16.54：任何路径上报「已解锁」⇒ 上一次锁车的防重复冷却作废
        //   （蓝牙直控 / 云端兜底 / 5 秒复核改判，全部汇聚在这个写入口）。
        if (v == "near") clearAutoLockCooldown()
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

    private fun markAutoLockAt() {        try {
            statePrefs.edit().putLong(KEY_LAST_AUTO_LOCK_AT, System.currentTimeMillis()).commit()
        } catch (_: Throwable) {}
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
        val rssi = targetRssi
        // ★★★ 3.14.116（用户 2026-10-04 定案「熄火 → 关窗 → 锁车 联动」，★3.14.194 起去掉关空调）：
        //   自动落锁（走远）不再单发一条 lock —— 改跑云端联动链（见 CloudLockChain）。
        //   单条 LOCKDOOR 正是用户看到的「远离自动落锁只下发一个命令」的根因。
        if (state == "far") {
            val phoneSt = CmdLogStore.phoneState(this@BleScanService)
            val t0 = System.currentTimeMillis()
            // ★ 3.14.150：受「锁车联动」开关控制 —— 关掉时 CloudLockChain 只发一条 lock，
            //   台账 / 通知标签随之改成"云端锁车"，不再谎称"联动"。
            val lockChainOn = CredentialManager.lockChainEnabled()
            val viaTag = if (lockChainOn) "云端联动" else "云端锁车"
            val oc = com.qinl.car.pub.CloudLockChain.run(onStep = { m -> log("自动锁车：" + m) })
            val good = oc.keyOk
            val d = oc.detail
            log("自动锁车 → ${if (good) "成功" else "失败"}：$d")
            // ★ 3.15.17（#228）：原「无论成败都安排锁后云端校验（没锁上就告警）」已删除。
            // ★ 锁车**确认成功**才记「已锁」—— 免得没锁上却把状态记成 far，下次走远被静默跳过。
            if (good) {
                setLastReportedState("far")
                markAutoLockAt()
            }
            CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = "lock",
                cn = ActionFeedback.cn("lock"), via = viaTag, ok = good,
                detail = d, costMs = System.currentTimeMillis() - t0,
                trigger = "自动·离开", rssi = rssiForLog(), phone = phoneSt))
            ActionFeedback.report(this@BleScanService, "lock", good, "$viaTag·自动", d)
            return
        }
        val action = if (state == "near") "unlock" else "lock"
        val label = if (bleFailed) "蓝牙失败→云端·自动" else "云端·自动"
        val word = if (state == "near") "解锁" else "锁车"
        // ★ 3.14.113：控制台账要的现场 —— 触发类型 / 通道 / 手机状态 / 起始时刻
        val trig = if (state == "near") "自动·走近" else "自动·离开"
        val viaTag = if (bleFailed) "蓝牙失败→云端" else "云端"
        val phoneSt = CmdLogStore.phoneState(this@BleScanService)
        val t0 = System.currentTimeMillis()
        CloudCmdQueue.submit(action, emptyMap(), object : CloudCmdQueue.Callback {
            override fun onQueued(id: Int, ahead: Int) {
                if (ahead > 0) log("自动$word 已排队（前面还有 $ahead 条）")
            }
            override fun onRunning(id: Int) {
                log("自动$word 开始下发（RSSI=$rssi）")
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
                // ★ 3.14.113：云端兜底（含「蓝牙失败→云端」）同样进控制台账。
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action,
                    cn = ActionFeedback.cn(action), via = viaTag,
                    // ★★★ 3.15.26：云端受理成功即记成功（见上）。uncertain 恒 false ⇒ 不再有"未确认"档。
                    ok = ok && !cancelled,
                    uncertain = false,
                    detail = d,
                    costMs = if (costMs > 0) costMs else System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                // ★ 3.14.14：云端兜底同样要「让用户知道它干了什么」
                ActionFeedback.report(this@BleScanService, action, ok && !cancelled, label, d)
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
        if (kaRuntime != null && !kaRuntime.stable) {
            return "⚠ 后台没保住 · 点这里修复"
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
        val dsLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }
        val lastSeen = when {
            dsLive -> "车机：已连接（直连）"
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
     *     · 没保住：`后台：⚠ 今日被系统清理 3 次 → 点「去设置保活」`
     *       （"今日"= 最近 24 小时窗口，与 [KeepAliveHelper.launches24h] 同一口径）。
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
            muted -> "后台：⚠ 24 小时内被系统清理 ${r.kills} 次（提醒已静音）"
            else -> "后台：⚠ 24 小时内被系统清理 ${r.kills} 次 → 点「去设置保活」"
        }
    } catch (_: Throwable) {
        ""
    }

    private var lastNotifAt = 0L

    // ═══════════ ★★★ 3.15.88：媒体形态通知（可选）═══════════

    /** 当前已建的渠道是不是「媒体形态」—— null 表示还没建过。与开关不一致时重建渠道。 */
    private var currentMediaChannel: Boolean? = null

    /** 懒建的唯一一个 MediaSession；随服务生命周期存活（onDestroy 里 release）。 */
    private var carMediaSession: android.media.session.MediaSession? = null

    /** ★ 3.16.93：当前播放态（重设 PlaybackState 时要用它，否则会把 ▶/⏸ 图标重置）。 */
    private var carPlaybackState = android.media.session.PlaybackState.STATE_PAUSED

    /** 懒建的媒体卡片封面位图（512×512，只生成一次）。 */
    private var carCoverArt: android.graphics.Bitmap? = null
    /** ★ 示波器「息屏取样本」的 CPU 唤醒锁（防 Doze 冻结采样循环）。 */
    private var diagWakeLock: android.os.PowerManager.WakeLock? = null

    private fun mediaStyleOn(): Boolean = AdvancedConfig.bool("notify.mediaStyle")

    /** 按当前实测数据刷新前台通知（默认 2 秒节流；状态切换时传 force=true 立刻刷）。 */
    private fun refreshNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifAt < NOTIF_REFRESH_MS) return
        lastNotifAt = now
        try { updateNotification(notificationText()) } catch (_: Throwable) {}
    }

    private fun updateNotification(text: String) {
        val notification = buildNotification(text)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(text: String = notificationText()): Notification {
        val media = mediaStyleOn()
        // 渠道形态与开关不一致 ⇒ 先切渠道（渠道 immutable，只能删旧建新）
        if (currentMediaChannel != media) createNotificationChannel()
        return if (media) buildMediaNotification(text) else buildPlainNotification(text)
    }

    /**
     * ★★★ 3.20.4（用户 2026-10-25）：「中间的播放和暂停按一次后要调用云端车况更新按钮状态，
     *   不然会重复操作」——媒体卡**首行显示锁车状态**。
     *
     *   原来首行只有「靠近 / 远离」这类接近状态，**锁没锁完全看不出来**：
     *   按一次解锁，卡片上没有任何变化 ⇒ 用户以为没生效又按一次（重复操作），
     *   甚至把刚解开的锁又锁回去。
     *   现在首行 = 「已锁车 · 靠近」/「未锁车 · 靠近」，配合
     *   [com.qinl.car.pub.CarActionRunner] 动作成功后的乐观更新 + 云端校正，
     *   按下去当场就能看到字变。
     *   ⚠ 锁车状态拿不到（从未上报 / 超过 20s 新鲜窗）就**只显示接近状态**，绝不编一个出来。
     */
    private fun mediaHeadText(text: String): String {
        // 显示用途 ⇒ 记忆窗放宽到 10 分钟：车况 20 秒不刷新也不会让标题来回跳
        val locked = try { com.qinl.car.pub.CarStateGate.lockedFresh(10 * 60_000L) }
            catch (_: Throwable) { null } ?: return text
        return (if (locked) "已锁车" else "未锁车") + " · " + text
    }

    /**
     * ★★★ 3.20.6（用户 2026-10-25）：「车辆现在是锁着的……那个按钮不应该一直是暂停按钮，
     *   因为下一波肯定是要解锁的呀，不是用来上锁的」。
     *
     *   ── 中间那颗键的图标是谁决定的 ────────────────────────────────────
     *   锁屏媒体卡片的 ▶/⏸ 图标**不看我们挂的图标**，只看 MediaSession 的 PlaybackState：
     *     · STATE_PLAYING ⇒ 系统画 ⏸（语义「点一下会停」= 点一下会锁车）
     *     · STATE_PAUSED  ⇒ 系统画 ▶（语义「点一下会播」= 点一下会解锁）
     *   而 [carPlaybackState] 原来只在**按键那一刻**按动作改（onPlay→PLAYING、onPause→PAUSED），
     *   车锁状态变了它完全不知道 ⇒ 按过一次解锁之后图标永远停在 ⏸，
     *   哪怕车早被自动锁上、哪怕这次解锁根本没执行成功（实锤见 2026-10-25 00:38 截图：
     *   首行「已锁车 · 远离」+ 报错「车不在附近，已跳过」，中间键却还是 ⏸）。
     *
     *   现在改成**按真实锁车状态推导**：图标 = 下一步真正会发生的那件事。
     *   锁车状态拿不到（从未上报 / 超过 10 分钟）⇒ 保持原值，不猜一个出来。
     */
    private fun lockPlaybackState(): Int {
        val locked = try { com.qinl.car.pub.CarStateGate.lockedFresh(10 * 60_000L) }
            catch (_: Throwable) { null }
        return when (locked) {
            true -> android.media.session.PlaybackState.STATE_PAUSED    // 已锁车 ⇒ ▶ = 下一步解锁
            false -> android.media.session.PlaybackState.STATE_PLAYING  // 未锁车 ⇒ ⏸ = 下一步上锁
            else -> carPlaybackState
        }
    }


    /** 普通形态（默认）：BigTextStyle 多行仪表盘 + 后台未保住时的两个保活按钮。 */
    private fun buildPlainNotification(text: String): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("BYD 蓝牙控车")
            .setContentText(text)
            // ★ 3.14.30：长文本用 BigTextStyle —— 锁屏上才能完整展开显示状态，
            //   而不是被系统截成一行省略号。
            // ★ 3.14.32：展开视图不再复述摘要，改成多行仪表盘（扫描健康度 / 上次扫到车机 /
            //   双进程守护 / 已守护时长），见 notificationDetail。
            .setStyle(NotificationCompat.BigTextStyle().bigText(notificationDetail(text)))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            // ★★ 3.14.30（用户：「锁屏界面能不能也显示控制内容」）：
            //   原来是 VISIBILITY_SECRET —— 那等于**锁屏上完全隐藏**，就是用户看不到的原因。
            //   改成 PUBLIC。最终能否显示还受两项系统设置约束：
            //     ① 系统「设置 → 通知 → 锁屏通知」要允许；
            //     ② 渠道的 lockscreenVisibility 必须是 PUBLIC（见 createNotificationChannel）。
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP 保活状态」）：
            //   旧通知**完全没有 contentIntent** —— 点一下毫无反应。这是"被用户问烦"的
            //   一半原因：看到「⚠ 未加入电池白名单」却无处可去。
            //   现在点通知本体 = 打开 App 并**直接落到「设置」页的保活区**。
            .setContentIntent(openAppForKeepAliveIntent())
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
        return b.build()
    }

    /**
     * ★★★ 3.15.88：媒体形态（可选，开关 notify.mediaStyle 打开才走这里）。
     *
     *   锁屏上普通通知默认折叠、且不渲染 action 按钮；只有媒体控制（MediaStyle + MediaSession）
     *   这一种形态，系统才允许锁屏直接露出可点大按钮。所以用 framework 的 MediaStyle
     *   （零新增依赖）+ 一个无音频的常驻 MediaSession，把这条通知渲染成"媒体卡片"。
     *
     *   ⚠ 代价：系统会把它当"媒体"渲染，媒体面板/车机/耳机可能看到"有个媒体在播"；
     *   且不再有 BigTextStyle 多行仪表盘（状态精简为一行 contentText）。
     */
    @Suppress("DEPRECATION")
    private fun buildMediaNotification(text: String): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID_MEDIA)
        else
            Notification.Builder(this)

        // ★ 3.20.4：首行带锁车状态（已锁车 / 未锁车），动作按下去当场能看到字变
        val head = mediaHeadText(text)
        b.setContentTitle("BYD 控车")
            .setContentText(head)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openAppForKeepAliveIntent())

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            b.setPriority(Notification.PRIORITY_LOW)
        }

        // 四颗控车键：requestCode 两两不同（4301-4304），否则后建的覆盖先建的。
        // ★ 3.16.90（用户「媒体卡片按钮功能自定义」）：按钮动作/图标/文案改从 [MediaCardCfg] 读，
        //   设置页「卡片中心」可把每颗键换成 12 项控车 + 临时下车 / 自动化开关 中任意一个。
        //   键4 若是「自动化开关」仍按车况显「靠近 开/关」；其余动作按 MediaCardCfg.labelOf 显示。
        val b4 = MediaCardCfg.action("btn4")
        val b4Title = if (b4 == CarActionRunner.ACTION_AUTO) {
            val autoOn = try { com.qinl.car.pub.wui.BleRuntime.autoAll(this) } catch (_: Throwable) { false }
            if (autoOn) "靠近 开" else "靠近 关"
        } else MediaCardCfg.labelOf(b4)
        b.addAction(carAction(MediaCardCfg.iconOf(MediaCardCfg.action("btn1")),
            MediaCardCfg.labelOf(MediaCardCfg.action("btn1")), MediaCardCfg.action("btn1"), 4301))
        b.addAction(carAction(MediaCardCfg.iconOf(MediaCardCfg.action("btn2")),
            MediaCardCfg.labelOf(MediaCardCfg.action("btn2")), MediaCardCfg.action("btn2"), 4302))
        b.addAction(carAction(MediaCardCfg.iconOf(MediaCardCfg.action("btn3")),
            MediaCardCfg.labelOf(MediaCardCfg.action("btn3")), MediaCardCfg.action("btn3"), 4303))
        b.addAction(carAction(MediaCardCfg.iconOf(b4), b4Title, b4, 4304))

        // 后台没保住时才挂保活按钮
        val unstable = try {
            !KeepAliveHelper.keepAliveMuted(this) &&
                !KeepAliveHelper.runtime(this, serviceUptimeMs()).stable
        } catch (_: Throwable) {
            false
        }
        if (unstable) {
            b.addAction(plainAction(android.R.drawable.ic_menu_preferences, "去设置保活", fixSettingsIntent()))
            b.addAction(plainAction(android.R.drawable.ic_menu_close_clear_cancel, "不再提醒", muteKeepAliveIntent()))
        }

        // MediaStyle：系统据此在锁屏渲染成"媒体卡片"，锁屏才给按钮
        val session = ensureCarMediaSession()
        try {
            // ★ 3.16.90 修订（用户）：副标题与用户选的**通知四钮**对齐（媒体会话键不再单独配置）
            val sub = "▶ " + MediaCardCfg.labelOf(MediaCardCfg.action("btn1")) +
                " · ⏸ " + MediaCardCfg.labelOf(MediaCardCfg.action("btn2")) +
                " · ⏮ " + MediaCardCfg.labelOf(MediaCardCfg.action("btn3")) +
                " · ⏭ " + MediaCardCfg.labelOf(MediaCardCfg.action("btn4"))
            val md = android.media.MediaMetadata.Builder()
                // ★ 3.20.4：锁屏卡片的首行 = 「已锁车 · 靠近」，动作生效与否一眼可见
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, head)
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, sub)
                .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE, head)
                .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, sub)
            coverArt()?.let { art ->
                md.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                md.putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, art)
            }
            session.setMetadata(md.build())
            // ★★★ 3.16.93（用户「自定义之后的控制指令也要生效」）：**每次重建通知都刷一遍
            //   PlaybackState** —— 用户改完卡片中心后走 requestNotifyRefresh → 本函数，
            //   如果不重设，媒体面板扩展菜单里那四颗的 **label 还是改名前的旧文字**
            //   （= 用户以为"改了没生效"）。这正是 buildPlaybackState 存在的意义。
            // ★★★ 3.20.6：顺手把 ▶/⏸ 也校准一次 —— 图标必须反映**真实锁车状态**，而不是
            //   上一次按了什么（见 [lockPlaybackState]）。
            carPlaybackState = lockPlaybackState()
            session.setPlaybackState(buildPlaybackState(carPlaybackState))
        } catch (_: Throwable) {}
        b.setStyle(
            Notification.MediaStyle()
                .setMediaSession(session.sessionToken)
                .setShowActionsInCompactView(0, 1, 2)
        )
        return b.build()
    }

    /** 控车按钮的 Notification.Action（framework）。 */
    private fun carAction(iconRes: Int, title: String, action: String, reqCode: Int): Notification.Action =
        Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, iconRes),
            title,
            carActionIntent(action, reqCode)
        ).build()

    /** 非控车按钮（保活类）的 Notification.Action。 */
    private fun plainAction(iconRes: Int, title: String, pi: PendingIntent): Notification.Action =
        Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, iconRes),
            title,
            pi
        ).build()

    /** 通知栏控车按钮 → [CarActionReceiver]（转发给 [CarActionRunner]）。 */
    private fun carActionIntent(action: String, reqCode: Int): PendingIntent {
        val i = Intent(this, CarActionReceiver::class.java).apply {
            this.action = CarActionReceiver.ACTION
            putExtra(CarActionReceiver.EXTRA_ACTION, action)
            putExtra(CarActionReceiver.EXTRA_TRIGGER, "锁屏卡")
            // ★★★ 3.16.93（用户「自定义之后的控制指令也要生效」）：PendingIntent 的判等
            //   **只看 action/data/type/component/categories，不看 extras**。原来只靠
            //   FLAG_UPDATE_CURRENT 刷 extras，个别 ROM 上已投递的通知会继续拿旧 extras
            //   ⇒ 用户明明改成了「开空调」，点下去还是「解锁」。把动作写进 data 后，
            //   动作一变就是另一个 PendingIntent，从根上避免命中旧缓存。
            //   （Receiver 是显式组件投递，data 不参与路由，无副作用。）
            data = android.net.Uri.parse("qinl://card/$reqCode/$action")
        }
        return PendingIntent.getBroadcast(this, reqCode, i, PI_FLAGS)
    }

    /** 媒体卡片的方形封面：深色渐变 + 居中白车形；失败返回 null（只是没封面，不影响控车）。 */
    private fun coverArt(): android.graphics.Bitmap? {
        carCoverArt?.let { return it }
        return try {
            val size = 512
            val bmp = android.graphics.Bitmap.createBitmap(
                size, size, android.graphics.Bitmap.Config.ARGB_8888
            )
            val c = android.graphics.Canvas(bmp)
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            p.shader = android.graphics.LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                intArrayOf(0xFF1B2130.toInt(), 0xFF0A0D13.toInt()),
                null, android.graphics.Shader.TileMode.CLAMP
            )
            c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), p)
            p.shader = null
            val d = try { resources.getDrawable(R.drawable.ic_w_cover_car, null) } catch (_: Throwable) { null }
            if (d != null) {
                val pad = (size * 0.22f).toInt()
                d.setBounds(pad, pad, size - pad, size - pad)
                try { d.setTint(0xFFFFFFFF.toInt()) } catch (_: Throwable) {}
                d.draw(c)
            }
            carCoverArt = bmp
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    /** 建 / 取常驻 MediaSession（无真实音频，只为让系统认它是"媒体控制"，锁屏才渲染卡片）。 */
    private fun ensureCarMediaSession(): android.media.session.MediaSession {
        var s = carMediaSession
        if (s == null) {
            s = android.media.session.MediaSession(this, "qinl_car_ctrl").apply {
                setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS)
                setPlaybackState(buildPlaybackState(android.media.session.PlaybackState.STATE_PAUSED))
                // ★★★ 3.15.91（用户）：媒体会话的播放 / 暂停回调直接接到控车。
                // ★ 3.16.90 修订（用户：「通知四按没有任何意义，通知显示的和用户选择的对齐」）：
                //   播放→键1、暂停→键2、⏮→键3、⏭→键4，**与通知四钮一一对应**（sesAction），
                //   不再单独配置 —— 锁屏播放器键执行什么，就是通知上显示的那颗键。
                setCallback(object : android.media.session.MediaSession.Callback() {
                    override fun onPlay() = carMediaAct(
                        MediaCardCfg.sesAction("play"),
                        android.media.session.PlaybackState.STATE_PLAYING
                    )
                    override fun onPause() = carMediaAct(
                        MediaCardCfg.sesAction("pause"),
                        android.media.session.PlaybackState.STATE_PAUSED
                    )
                    override fun onStop() = carMediaAct(
                        MediaCardCfg.sesAction("pause"),
                        android.media.session.PlaybackState.STATE_PAUSED
                    )
                    override fun onPlayFromMediaId(mediaId: String?, extras: android.os.Bundle?) =
                        carMediaAct(
                            MediaCardCfg.sesAction("play"),
                            android.media.session.PlaybackState.STATE_PLAYING
                        )
                    override fun onSkipToPrevious() =
                        carMediaAct(MediaCardCfg.sesAction("prev"), null)
                    override fun onSkipToNext() =
                        carMediaAct(MediaCardCfg.sesAction("next"), null)
                    /**
                     * ★★★ 3.16.93（用户 2026-10-23「自定义之后的控制指令也要生效」）：
                     *   锁屏 / 媒体面板的**四点菜单**里那四颗自定义动作的落点。
                     *   v1（transport 槽位）只有三颗位置，第 4 颗永远轮不上；CustomAction
                     *   是官方给的唯一补充通道，四颗都能列出来、都能点。
                     */
                    override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                        val a = action
                        if (!a.startsWith(CUSTOM_ACT_PREFIX)) return
                        val n = a.removePrefix(CUSTOM_ACT_PREFIX).toIntOrNull() ?: return
                        if (n !in 1..4) return
                        carMediaAct(MediaCardCfg.action("btn$n"), null)
                    }
                })
                isActive = true
            }
            carMediaSession = s
        }
        return s
    }

    /**
     * ★★★ 3.16.93：构造带「四颗自定义动作」的 PlaybackState。
     *
     *   为什么必须加：媒体卡片走 transport 槽位渲染，锁屏/紧凑态**最多三颗**（本文件
     *   5449 行的 setShowActionsInCompactView(0,1,2) 也是同一条限制的另一面）⇒ 用户在
     *   「卡片中心」改的第 4 颗，在锁屏上根本没有位置，改了等于没改。
     *   把四颗都挂成 CustomAction 后，系统媒体面板的三点菜单会按 **label = 用户选的动作名**
     *   列全四颗，四颗都能点、都能执行 —— 自定义才真正全程生效。
     */
    private fun buildPlaybackState(state: Int): android.media.session.PlaybackState {
        val b = android.media.session.PlaybackState.Builder()
            .setState(state, 0L, 1f)
            .setActions(carTransportActions())
        for (i in 1..4) {
            val id = try { MediaCardCfg.action("btn$i") } catch (_: Throwable) { continue }
            val label = try { MediaCardCfg.labelOf(id) } catch (_: Throwable) { id }
            val icon = try { MediaCardCfg.iconOf(id) } catch (_: Throwable) { android.R.drawable.ic_menu_compass }
            try {
                b.addCustomAction(
                    android.media.session.PlaybackState.CustomAction.Builder(
                        CUSTOM_ACT_PREFIX + i, label, icon
                    ).build()
                )
            } catch (_: Throwable) {}
        }
        return b.build()
    }

    /** 媒体面板自定义动作名的前缀（后接键号 1..4）。 */
    private val CUSTOM_ACT_PREFIX = "qinl_card_btn"

    /**
     * 媒体卡片能认的 transport 动作集合。
     *
     * ★★★ 3.15.94（用户 2026-10-12：「锁屏还是只有一个播放按钮」）：
     *   原来只声明 PLAY / PAUSE / PLAY_PAUSE / STOP —— 系统把 PLAY 与 PAUSE **合并渲染成
     *   一个**播放/暂停切换键，STOP 基本不占槽 ⇒ 锁屏上就只看到一个键。这是槽位声明的问题。
     *   要凑出三颗，必须显式声明**上一首 / 下一首**这两个独立槽位：
     *     ⏮ 上一首 → 后备箱     ▶/⏸ 播放暂停 → 开锁 / 锁车     ⏭ 下一首 → 临时下车
     *   锁屏是紧凑态，系统只取前三个槽位 —— 正好三颗。
     */
    private fun carTransportActions(): Long =
        android.media.session.PlaybackState.ACTION_PLAY or
            android.media.session.PlaybackState.ACTION_PAUSE or
            android.media.session.PlaybackState.ACTION_PLAY_PAUSE or
            android.media.session.PlaybackState.ACTION_STOP or
            android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT

    /**
     * ★★★ 3.16.93（用户 2026-10-23「显示了 但是我点播放这种按钮它没发指令」）：
     *   「车在附近」判据修正 —— 这是媒体卡片整体失效的**根因**。
     *
     *   事故链路：3.15.92 的门控只看 `lastAdvHitAt`（广播时间戳）。而 **3.16.70 起
     *   「MAC 已绑定就停广播扫描」** ⇒ 该时间戳从此**冻结**（本文件 3465 行自己也写着
     *   「3.16.70 起 MAC 已绑定时广播扫描也停了 ⇒ lastAdvHitAt 冻结在停扫那一刻」）。
     *   ⇒ 已绑定用户（= 绝大多数真实用户）点锁屏媒体卡的**任何**键，都被判「车不在附近」
     *   直接 return，只留一行日志，用户端零反馈 —— 表现就是「按钮显示了，点了没发指令」。
     *   这也解释了用户说的「以前刚加的时候是可以的」：那时广播扫描还在跑，时间戳是新鲜的。
     *
     *   现在三源取或（任一新鲜即放行），覆盖三种运行形态：
     *     ① 未绑定 / 低扫保活：广播帧（lastAdvHitAt）
     *     ② 已绑定常连（3.16.70 后的默认）：直连会话读数（BleDirectSession.lastAliveAt）
     *     ③ 主循环综合判定的「最近在身边」时刻（lastCarNearAt，已含上面两者）
     *   三源全无 ⇒ 仍然拦截（保留 3.15.89 凌晨自动解锁事故的安全边界）。
     */
    private fun carNearForMedia(now: Long): Boolean {
        val win = 120_000L
        if (lastAdvHitAt > 0L && now - lastAdvHitAt <= win) return true
        val conn = try { BleDirectSession.lastAliveAt } catch (_: Throwable) { 0L }
        if (conn > 0L && now - conn <= win) return true
        if (lastCarNearAt > 0L && now - lastCarNearAt <= win) return true
        return false
    }

    /** 拦截提示最近一次播报时刻（5 秒静音窗，防止系统连发事件时刷屏/连响）。 */
    private var lastMediaBlockAt = 0L
    /** 媒体卡片动作去重：同一动作 2.5 秒内只执行一次（系统可能同时派发 onPlay + onPlayFromMediaId）。 */
    private var lastMediaActKey = ""
    private var lastMediaActAt = 0L

    /**
     * ★★★ 3.15.91 / 3.15.94：锁屏 / 通知栏**媒体卡片按钮**的统一控车入口。
     *   两颗键各执行什么，由「卡片中心」的配置决定（MediaCardCfg.sesAction）：
     *   ▶ → 键1、⏸ → 键2、⏮ → 键3、⏭ → 键4。
     */
    private fun carMediaAct(action: String, newState: Int?) {
        val now = System.currentTimeMillis()
        // ★★★ 3.15.92 安全边界（3.16.93 修正判据，理由见 carNearForMedia）
        if (!carNearForMedia(now)) {
            log("锁屏媒体控车已拦截（$action）：车不在附近（防系统自动触发，3.15.89 凌晨解锁事故）")
            // ★★★ 3.16.93：拦截**必须让用户看见** —— 以前静默 return，用户只会得出
            //   「点了没反应 / 这功能没用」的结论（用户本次反馈就是这个）。5 秒静音窗防刷屏。
            if (now - lastMediaBlockAt > 5_000L) {
                lastMediaBlockAt = now
                try {
                    ActionFeedback.report(
                        this, action, false, "媒体卡片",
                        "车不在附近，已跳过（锁屏媒体键只在车边生效；也可以直接进 App 手动控制）"
                    )
                } catch (_: Throwable) {}
            }
            return
        }
        // ★★★ 3.16.93：同一动作 1.5s 内去重 —— 部分 ROM 会把一次点击同时派发成
        //   onPlay + onPlayFromMediaId（或 onPause + onStop），不去重 = 同一指令发两遍。
        //   窗口取 1.5s（不是 2.5s）：双发在同一瞬间发生，而用户连点两颗键通常 > 1.5s，
        //   窗口过大会把「解锁 → 马上又点一下」误吞，观感又变回「点了没反应」。
        if (action == lastMediaActKey && now - lastMediaActAt < 1_500L) {
            log("锁屏媒体控车去重（$action）：1.5s 内重复触发，已忽略")
            return
        }
        lastMediaActKey = action
        lastMediaActAt = now
        log("锁屏媒体控车 → $action（${MediaCardCfg.labelOf(action)}）")
        try {
            val i = Intent(this, CarActionReceiver::class.java).apply {
                this.action = CarActionReceiver.ACTION
                putExtra(CarActionReceiver.EXTRA_ACTION, action)
                putExtra(CarActionReceiver.EXTRA_TRIGGER, "锁屏")
            }
            sendBroadcast(i)
        } catch (_: Throwable) {}
        if (newState == null) return
        carPlaybackState = newState
        try {
            carMediaSession?.setPlaybackState(buildPlaybackState(newState))
        } catch (_: Throwable) {}
    }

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

    private fun createNotificationChannel() {
        val media = mediaStyleOn()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // ★ 3.14.30：把锁屏可见性升级成 PUBLIC；lockscreenVisibility 在不同 ROM 上
            //   「原地更新旧渠道」行为不一致，所以用删旧建新的方式切渠道。
            try { nm.deleteNotificationChannel("qinl_ble_service") } catch (_: Throwable) {}
            if (media) {
                // 媒体形态 ⇒ DEFAULT 级 + v3 渠道（锁屏才露媒体按钮）
                try { nm.deleteNotificationChannel(CHANNEL_ID) } catch (_: Throwable) {}
                val channel = NotificationChannel(
                    CHANNEL_ID_MEDIA, "蓝牙控车服务",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "BLE 信号扫描与自动控车（锁屏可显示控车按钮）"
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            } else {
                // 普通形态 ⇒ LOW 级 + v2 渠道（原行为）
                try { nm.deleteNotificationChannel(CHANNEL_ID_MEDIA) } catch (_: Throwable) {}
                val channel = NotificationChannel(
                    CHANNEL_ID, "蓝牙控车服务",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "BLE 信号扫描与自动控车"
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            }
            // ★ 3.15.17（#228）：原「锁车告警」通知渠道（qinl_lock_alarm）已删除。
        }
        currentMediaChannel = media
    }

    override fun onDestroy() {
        isRunning = false
        // ★★★ 3.16.86：运动唤醒随服务一起收（传感器监听挂在进程上，不停会泄漏 listener）
        try { MotionGate.onMotion = null; MotionGate.stop() } catch (_: Throwable) {}
        // ★★★ 3.16.69：直连常连会话随服务一起收（它自己也有重连循环，不主动停会一直重连）
        try { BleDirectSession.stop() } catch (_: Throwable) {}
        // ★ 3.16.70：GattProbe 已无启动点，onDestroy 里的 stop() 是 no-op，随残留清理一并删除。
        // ★ 3.15.88：释放媒体会话与封面（随服务销毁一并收，避免泄漏）
        try { carMediaSession?.release() } catch (_: Throwable) {}
        carMediaSession = null
        try { carCoverArt?.recycle() } catch (_: Throwable) {}
        carCoverArt = null
        diagHook = null
        diagMode = false
        try { diagWakeLock?.release() } catch (_: Throwable) {}
        diagWakeLock = null
        // ★ 3.16.x 息屏保活锁随服务销毁一并释放（防泄漏）
        try { screenScanWakeLock?.release() } catch (_: Throwable) {}
        screenScanWakeLock = null
        // 本地化：服务没了就把小爱语音的 MQTT 一起收掉（线程是 daemon，不收会一直重连）
        try { com.qinl.car.pub.cloud.BemfaMqtt.stop() } catch (_: Throwable) {}
        // 停掉扫描看门狗（Service 都没了，留着它没有意义）
        // ★ 3.16.x：媒体蓝牙探测随服务一起收 —— 停掉那路无过滤扫描，清掉残值。
        try { MediaBtProbe.stopProbe() } catch (_: Throwable) {}
        // ★ 3.16.70：这里原来还有一句「常连探针随服务销毁一并收（GattProbe.stop）」，已删（探针无启动点）。
        try { handler.removeCallbacks(scanWatchdog) } catch (_: Throwable) {}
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
        if (PURE_OFFLOAD && !userStopped) {
            log("纯托管：服务销毁，但保留托管扫描注册（重启后由系统继续投递，不重挂）")
        } else {
            stopOffloadScan(bluetoothAdapter)
        }
        svcRef = null
        // ★★★ 3.14.149（**恢复 3.14.125 删掉的原设计**）：
        //   · 不是用户主动关 → 排一次「2 秒后自动复活」的闹钟：AlarmManager →
        //     PendingIntent.getForegroundService 直指本服务（Android 12+ 官方豁免路径，
        //     "广播中转"那条旧写法在 Android 12+ 必然失败）。
        //   · 用户主动关 → **必须撤掉已排的闹钟**，否则到点它会违背用户意愿把服务拉回来。
        if (!userStopped) {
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
                try { ServiceWatchdogReceiver.schedule(this, 2000L) } catch (_: Throwable) {}
                try { ServiceWatchdogReceiver.scheduleLadder(this) } catch (_: Throwable) {}
            }
        } else {
            log("服务停止（用户主动关闭）→ 撤销自动复活闹钟")
            try { ServiceWatchdogReceiver.cancel(this) } catch (_: Throwable) {}
            try { ServiceWatchdogReceiver.cancelLadder(this) } catch (_: Throwable) {}
        }
        log("服务已停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
