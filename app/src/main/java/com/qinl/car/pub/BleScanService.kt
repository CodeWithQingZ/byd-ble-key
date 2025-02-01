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
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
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
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.*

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
        const val NOTIFICATION_ID = 1

        /** ★★★ 3.14.130（用户 2026-10-04 需求）：锁车告警 —— 独立通知 id，别覆盖前台服务通知。 */
        const val ALARM_NOTIFICATION_ID = 2
        /** ★★★ 3.14.130：锁车告警专用渠道（HIGH：锁屏可见、可悬浮；声音另由 MediaPlayer 循环播）。 */
        const val ALARM_CHANNEL_ID = "qinl_lock_alarm"
        /** ★★★ 3.14.130：通知栏「停止告警」按钮的 action（回到本服务 onStartCommand）。 */
        const val ACTION_STOP_LOCK_ALARM = "com.qinl.car.pub.STOP_LOCK_ALARM"

        /**
         * ★★★ 3.14.141（用户 2026-10-05：「做一版 CDM 和 GATT 的版本」）：
         *   CDM 唤醒本服务用的 action，由 [CarCompanionService.onDeviceAppeared] 发来。
         *
         *   那条路凭 Manifest 里声明的
         *   `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND` 豁免权，
         *   是 Android 12+ **官方允许**的「从后台启动前台服务」通道
         *   （官方《Restrictions on starting a foreground service from the background》豁免清单原文：
         *    "Your app uses the Companion Device Manager and declares the
         *     REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND permission..."）。
         *
         *   ⚠ 本版是**纯探针版**：收到后只记日志，不做任何判定、不改任何状态。
         */
        const val ACTION_CDM_WAKE = "com.qinl.car.pub.CDM_WAKE"

        /**
         * ★★★ 3.14.149：心跳周期（60s，沿用 3.14.125 删除前的原值）。
         *
         * 服务每被拉起一次 / 每轮心跳都**续排**一次 —— 这条闹钟链一旦断掉，
         * 下次服务真被杀就再也拉不起来了（3.14.125 删掉它之后就是这个下场：
         * 划掉后台静默 52s / 64s，只能手动打开 App 恢复）。
         */
        const val HEARTBEAT_INTERVAL_MS = 60 * 1000L

        const val SCAN_DURATION = 2000L  // 窗口扫 2 秒（学习阶段用）
        // ★★★ 3.14.145（用户 2026-10-06：「我到车跟前 2 秒钟，他才解锁」）：**提速到 500ms 一轮**。
        //   原来 1s 一轮 ⇒ 光「连续 2 轮确认」就要 2 秒；再叠上中位窗滞后，实测**3 秒**才解锁：
        //     phone-20261006.log 17:38:10 首个强样本(-42) → 17:38:11 中位仍被旧值拖在 -76（白等一轮）
        //     → 17:38:12 近1 → 17:38:13 近2 → 才判「靠近」。
        //   配套三处（缺一不可，否则只是把窗口缩短、锁车会变敏感）：
        //     · 探针 RSSI 采样同步 1s → 500ms（GattProbe.RSSI_POLL_MS）；
        //     · 锁车侧 CONN_WINDOW / CONN_FAR_CONFIRM 同步翻倍（3→6），时间跨度维持 3 秒不变；
        //     · 解锁判定改用**最新样本**而非中位数（中位窗对「刚走近」天然滞后一轮，见下方 ③ 段）。
        const val SCAN_ROUND_MS = 500L   // ★ 3.14.145：判定轮询间隔（0.5s 一轮）

        // ★ 3.14.14 默认阈值改用林枢同款（解锁 -70 / 锁车 -80）：
        //   用户报「走到车跟前不解锁」—— 旧默认 -60 太苛刻，车机广播穿门/口袋普遍在 -65~-75。
        //   已存过自定义值的用户不受影响（只有从未设置时才用默认值）。
        const val DEFAULT_RSSI_ENTER = -70
        const val DEFAULT_RSSI_EXIT = -80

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
         * ★★★ 3.14.140（用户 2026-10-05）：**120s → 50s**。
         *   实测（19:21~19:25）：熄屏后系统只给约 **55~60 秒**的扫描窗口就被整体掐掉
         *   （那之后连「别的比亚迪车」都收不到 ⇒ 是系统掐扫描，不是车机停播）。
         *   ★ 关键：**盲区 = 本阈值本身**（判据是「距最后一次回调多久」，到点才动手），
         *   所以 120s 阈值 = **约 125 秒盲区**（实测 19:23:00 断 → 19:25:05 才恢复）。
         *   改成 50s ⇒ 盲区降到约 55 秒。
         *   · 误触发风险已排除：车机在广播范围内时「最近扫到」通常 0~5 秒，够不到 50s。
         *   · 已知代价（用户知情并选「简单版 A」）：**人车分离**（车机不在附近 / 不广播）时
         *     会每 50s 重建一次 ⇒ 耗电上升 + 频繁 startScan（有前台服务的 App 通常不受配额
         *     限制，且实测每次重建都成功，但 MIUI 是否另有卡口未验证）。若日后要省电，可改「两档」。
         */
        const val SCAN_STALL_MS = 50 * 1000L

        /**
         * ★★ 3.14.34：**扫描注册失败**后的重建节流。
         *
         * `onScanFailed` 一旦触发，回调就一条都不会来 —— 等 `SCAN_STALL_MS` 那么久才重建太久了。
         * 失败后立刻重建通常就能好（注册超限、蓝牙栈内部错误都是重试可解的），
         * 但必须节流，否则「重建→又失败→再重建」会变成耗电死循环。
         */
        const val SCAN_REBUILD_MIN_GAP_MS = 20 * 1000L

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
         *   ② `GattProbe.isConnected()` 在 true/false 之间抖动 ⇒ [startScanning] 的 while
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
         * ★★★ 3.14.36：**开扫后多久内一条广播都没有，就判定为「注册没真正投递」并重建**。
         *
         * 用户 22:33 截图核对：进程重启后 41 秒「尚未扫到 / 41s 内无广播」。
         * `startScan` 没抛异常、`onScanFailed` 也没来，但底层就是不回调 ——
         * 进程刚重启、蓝牙栈重绑、或 `stopScan`/`startScan` 贴太近被栈吞掉都会这样。
         *
         * 原来只有 [SCAN_STALL_MS]（120s）一条兜底，而 30 秒的看门狗要跑四轮才够 120 秒，
         * 对「走到车边要解锁」来说等于白等两分钟。15 秒足够排除「车机 1~2 秒播一次」的抖动。
         */
        const val SCAN_WARMUP_MS = 15 * 1000L

        /** 同一次进程内「开扫零回调」最多重建几次 —— 防止附近真没设备时无限重建。 */
        const val WARMUP_REBUILD_MAX = 5

        /**
         * ★★ 3.14.31：前台通知的刷新节流。
         *
         * 快档 200ms 一轮判定，若每轮都刷新通知会过密 —— 2 秒一次既能让用户
         * 在通知栏/锁屏上看到「信号在跳、状态在动」，开销也可以忽略。
         */
        const val NOTIF_REFRESH_MS = 2000L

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
        const val SCAN_WATCHDOG_MS = 30 * 1000L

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
         * ★★★ 3.14.174：**最近一次拉起来源** —— `CDM 唤醒` / `心跳闹钟` / `阶梯重试` /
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
        const val AUTO_ACTION_COOLDOWN_MS = 15000L   // 云端动作冷却 15s（防短时间重复下发）

        var isRunning = false
            private set

        @Volatile
        var handshakeVerified = false
            private set

        /**
         * ★★★ 3.14.134（用户 2026-10-05：「好 95」）：**有效 RSSI 的下界**。
         *   原来判有效用的是 `RSSI_VALID_MIN..-1`，可 -99 其实是「几乎收不到」的极弱帧。
         *   拿它当真实值去比阈值，就会出现「最后一次扫到的恰好是极弱帧 ⇒ 直接判远离 ⇒ 触发锁车」。
         *   收紧到 -95：**-96 ~ -99 一律按「没扫到」处理**（不参与阈值判定，也不进界面动画）。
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
        //   广播扫描**没有删掉**，只是从"判定数据源"降级为"重连发现器"：
        //   未连接时开（用来发现车机、喂 [GattProbe.ensureStarted]），连上即停（省电 + 减少干扰）。
        // ══════════════════════════════════════════════════════════════════

        /** 中位数窗口长度。★ 3.14.145：3 → 6（轮询提到 0.5s/轮后，6 个样本仍 = 3 秒窗）。 */
        const val CONN_WINDOW = 6

        /** 连续 N 轮中位数 ≥ 进入阈值才判「靠近」→ 解锁（每秒 1 轮 ⇒ 约 N 秒）。 */
        const val CONN_NEAR_CONFIRM = 2

        /** 连续 N 轮中位数 ≤ 离开阈值才判「远离」→ 锁车。
         *  ★ 3.14.145：3 → 6。轮询提到 0.5s/轮后 6 轮仍 = 3 秒，**判锁时间与提速前等价** ——
         *  本次提速只加在**解锁**方向（用户抱怨的是解锁慢），锁车行为一个字节都不改。 */
        const val CONN_FAR_CONFIRM = 6

        /**
         * ★ 连接失联多久 → 判「走远」→ 锁车。
         *
         * 走远时 BLE 连接必然先恶化再断（物理规律），而**断连 / 读不回 RSSI**
         * 本身就是「人已经离开」的强信号 —— 这正是 KeyGo 的
         * 「BLE 意外断连也触发锁车（兜底保护）」。
         *
         * 给 30 秒宽限是为了区分「真的走远」与「偶尔一次重连」：
         * 期间 [GattProbe] 每 10 秒重连一次，能连回来就恢复实时判定、不进锁车分支。
         *
         * ⚠ 前提是「曾经连上过」（`GattProbe.lastAliveAt > 0`）——
         *   从没连上过（App 刚启动/车不在附近）时**不判**，维持原状态不动。
         */
        const val CONN_LOST_LOCK_MS = 30 * 1000L

        /**
         * ★★★ 3.14.144（用户 2026-10-06「我在车里他还反复锁车」）：**防冻结护栏**。
         *
         * 本轮距上一轮超过这个值 ⇒ 主循环刚被系统冻过（正常 1s 一轮，留 5 倍富余）。
         * 实测 13:42:22~13:43:29 整个进程被 Doze 冻了 67 秒（那 67 秒连每秒一条的
         * 「靠近诊断」都没有 ⇒ 是整进程停摆，不是探针单独坏），一睁眼就拿 67 秒前的
         * 旧时间戳判「人走了」→ 误锁。冻结期间 [GattProbe.lastAliveAt] 不会更新，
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

        // ══════════════════════════════════════════════════════════════════
        // ★★★ 3.14.164（用户 2026-10-07：「能不能出一个手动选择蓝牙？新老用户都不自动
        //   绑定。手动选择。好多用户反馈。选错车了。」）
        //
        //   背景：老版本靠 [autoLearn] 扫到"疑似比亚迪车机"就**自动写死** BLE_TARGET_MAC。
        //   问题是附近常有**别的比亚迪车**（广播 Service UUID 是通用的，名字也都叫
        //   `BYD BLE3`），一旦先扫到别人的车就会绑错 ⇒ 用户报「选错车了」「连不上蓝牙」。
        //
        //   定案：**不再自动绑定**。扫描过程中把所有"像比亚迪车机"的设备收进下面这张
        //   发现表，由用户在 App 蓝牙页**自己点选**要绑的那台（界面按信号强弱排序 ——
        //   站在自己车旁信号最强的那台一般就是它）。
        //
        //   ⚠ 只做加法：**已经绑好的老用户不动**（BLE_TARGET_MAC 保留原值），
        //     绝不因为这次改动把现有可用状态清掉（见 [bindCar] 的注释）。
        // ══════════════════════════════════════════════════════════════════

        /** 一条「附近车机」采样。 */
        data class DiscoveredCar(
            val mac: String,
            val name: String,
            val rssi: Int,
            val at: Long,
            /** 是否已通过数字加签握手证明"是本车钥匙"（界面上优先建议选它）。 */
            val verified: Boolean
        )

        /** 附近车机发现表（key = MAC 大写）。扫描回调持续写入；[carDiscoveryJson] 按信号降序读。 */
        private val discoveredCars = LinkedHashMap<String, DiscoveredCar>()

        /** 发现表里一项多久算过期（界面只展示这个窗口内的）。 */
        const val DISCOVERY_TTL_MS = 60 * 1000L

        /** 最近一次「扫描附近车机」的时刻（诊断/界面用）。 */
        @Volatile
        var discoveryStartedAt: Long = 0L
            private set

        /**
         * 扫描"挂载代次"：绑/解绑后 +1，扫描主循环发现代次变了就重挂一次扫描
         * （filter 从「无过滤」↔「UUID」切换，判定分支也跟着换）。
         */
        @Volatile
        var scanFilterEpoch: Int = 0
            private set

        /**
         * ★ 3.14.169：**外部改了 [CredentialManager.BLE_TARGET_MAC] 之后，让扫描 filter 重挂**。
         *   扫码链路（[com.qinl.car.pub.cloud.WatchQrService]）在**服务之外**写 MAC，
         *   原来只有 [bindCar]/[unbindCar] 会 `++` ⇒ 扫码绑定的新 MAC 要等下一轮才发现。
         */
        fun bumpScanFilterEpoch() { scanFilterEpoch++ }

        /**
         * ★★★ 3.14.169：**此刻附近有没有车机** —— 用来决定"要不要弹 CDM 关联框"。
         *
         *   为什么需要它：CDM 的系统选择框列的是**那一刻能扫到的设备**。而用户第一次打开 App
         *   往往是在家 / 在办公室（车不在旁边）⇒ 框里**一个设备都没有**，用户只能取消
         *   ⇒ 白白用掉一次机会（配合"点了就算问过"的老逻辑 ⇒ 后台常驻**永久开不成**，
         *   这正是用户 2026-10-07 指出的缺陷）。现在**弹框前先问这一句**：
         *   没有车就干脆不弹，把机会留到用户真站在车边的时候。
         */
        fun hasNearbyCar(): Boolean {
            // 车机正连着 = 人肯定在附近（最直接、且不依赖扫描是否在跑）。
            if (GattProbe.isConnected()) return true
            // 否则看「附近车机」发现表里有没有新鲜样本（未绑定用户常态扫描会持续填它）。
            return try {
                val now = System.currentTimeMillis()
                synchronized(discoveredCars) {
                    discoveredCars.values.any { now - it.at <= DISCOVERY_TTL_MS }
                }
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * 记一条附近车机（扫描回调调用）。
         * 只在 `looksLikeBydCar` 通过时调用 —— 不是比亚迪设备的不进表。
         */
        fun noteDiscovered(mac: String, name: String, rssi: Int) {
            if (mac.isBlank()) return
            val key = mac.uppercase()
            synchronized(discoveredCars) {
                val old = discoveredCars[key]
                discoveredCars[key] = DiscoveredCar(
                    mac = key,
                    name = name.ifBlank { old?.name ?: "BYD 车机" },
                    rssi = if (rssi in RSSI_VALID_MIN..-1) rssi else (old?.rssi ?: RSSI_INVALID),
                    at = System.currentTimeMillis(),
                    verified = old?.verified ?: false
                )
                // 只留最近活跃的 12 台，防止表无限涨（按 at 淘汰最旧的）
                while (discoveredCars.size > 12) {
                    discoveredCars.entries.minByOrNull { it.value.at }?.let { discoveredCars.remove(it.key) }
                }
            }
        }

        /** 标记某台车机「握手验证通过」（[autoLearn] 的识别结果写回表里）。 */
        fun markDiscoveredVerified(mac: String) {
            if (mac.isBlank()) return
            val key = mac.uppercase()
            // ★ 3.14.164：验证结果单独存 [verifiedMacs] —— 用户点「重新扫描」会清空发现表，
            //   但"这台是本人钥匙能开的车"这个结论不该被清掉（清了还得再握一次手）。
            synchronized(verifiedMacs) { verifiedMacs.add(key) }
            synchronized(discoveredCars) {
                val old = discoveredCars[key]
                discoveredCars[key] = DiscoveredCar(
                    mac = key,
                    name = old?.name ?: "BYD 车机",
                    rssi = old?.rssi ?: RSSI_INVALID,
                    at = System.currentTimeMillis(),
                    verified = true
                )
            }
        }

        /** 「已验证是本车钥匙」的车机 MAC 集合（独立于发现表，清列表不会丢）。 */
        private val verifiedMacs = LinkedHashSet<String>()

        /** 该 MAC 是否已验证过是本车钥匙。 */
        fun isVerifiedMac(mac: String): Boolean =
            if (mac.isBlank()) false else synchronized(verifiedMacs) { verifiedMacs.contains(mac.uppercase()) }

        /**
         * 用户点「扫描附近车机」：清空旧表、记下开始时刻，并**顺手拉起服务**确保扫描在跑。
         * 不阻塞、不等结果 —— 界面自行轮询 [carDiscoveryJson]。
         */
        fun startCarDiscovery(ctx: Context) {
            synchronized(discoveredCars) { discoveredCars.clear() }
            discoveryStartedAt = System.currentTimeMillis()
            // 未绑定时本就无过滤扫描；已绑定时主循环走"持续扫描"（UUID 过滤是比亚迪通用，
            // 别的 BYD 车照样进得来）⇒ 两种状态都能收集。这里只保证服务活着。
            try {
                if (!isRunning) {
                    val it = Intent(ctx, BleScanService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(it)
                    else ctx.startService(it)
                } else {
                    // 已在跑也要重挂一次（可能正处在"连接态停扫"）—— 让发现表能拿到新广播
                    scanFilterEpoch++
                }
            } catch (_: Throwable) {}
        }

        /** 发现表 → JSON 数组（按信号从强到弱，过期的丢掉）。 */
        fun carDiscoveryJson(): String {
            val now = System.currentTimeMillis()
            val rows = synchronized(discoveredCars) {
                discoveredCars.values.filter { now - it.at <= DISCOVERY_TTL_MS }.sortedByDescending { it.rssi }
            }
            val sb = StringBuilder("[")
            rows.forEachIndexed { i, c ->
                if (i > 0) sb.append(',')
                sb.append("{\"mac\":\"").append(c.mac)
                    .append("\",\"name\":\"").append(c.name.replace("\"", "'"))
                    .append("\",\"rssi\":").append(c.rssi)
                    .append(",\"verified\":").append(if (isVerifiedMac(c.mac)) "true" else "false")
                    .append(",\"ageMs\":").append(now - c.at)
                    .append('}')
            }
            return sb.append(']').toString()
        }

        /**
         * 写下目标 MAC（绑定）。调用方：
         *  · ★ 3.14.169 起**主路径 = 扫码**（[com.qinl.car.pub.cloud.WatchQrService] 直接用云端
         *    `bluetoothMacAddress` 写，不再走这里）；
         *  · 这里现在只服务 [autoLearn] 的**握手验证通过**兜底。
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

        /** 用户点「解绑」：清掉目标 MAC（不碰钥匙材料 —— 那只由扫码/换账号管）。 */
        fun unbindCar() {
            CredentialManager.put(CredentialManager.BLE_TARGET_MAC, "")
            CredentialManager.put(CredentialManager.BLE_WATCH_MAC, "")
            CredentialManager.put(CredentialManager.BLE_TARGET_NAME, "")
            scanFilterEpoch++
        }

        /** 目标车机 MAC（大写，空串=未绑定）。 */
        fun boundMac(): String = CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim()

        // ★★ 3.14.28（用户定的迟滞三段）：当前是否处在「中间段」（exit < 强度 < enter）。
        //   中间段的语义是**不做任何动作**，界面上标出来，用户一眼就能确认判定对不对
        //   （他就是靠「信号 -38 却显示已远离」发现问题的，显示必须如实反映判定）。
        @Volatile
        var inHysteresis: Boolean = false
            private set

        fun setHysteresis(v: Boolean) { inHysteresis = v }

        // ★★ 3.14.29：蓝牙直控（GATT 连接）**执行期间挂起靠近判定**。
        //   执行 `executeSignedCommand` 要建 GATT 连接，会抢占/抑制 BLE 扫描回调，
        //   期间 lastSeenAt 不再刷新 —— 若不挂起，就会被「长时间无信号」兜底误判成走远。
        //   （用户 2026-09-27 截图：解锁 -52 dBm 与锁车 -52 dBm 同一分钟 ——
        //     就是解锁占用扫描 → 12 秒后 lostLong → 立刻又锁车。）
        //   自动动作与 WebBridge 的手动控车都要**成对**包住 begin/end。
        @Volatile
        var actionBusy: Boolean = false

        /** 蓝牙直控开始：挂起判定（不再累计弱信号计时）。 */
        fun beginAction() { actionBusy = true }

        /** 蓝牙直控结束：把新鲜度基准重置为「现在」，并恢复判定。
         *  占用期的「没扫到」不是信号变弱的证据，不能算进走远判定。 */
        fun endAction() {
            markSeen()
            actionBusy = false
        }

        @Volatile
        // ★ 3.14.30/3.14.32：未判定时显示「安全区域」—— 不再用「未知」
        //   （用户：「老在状态栏或者锁屏或者 app 界面显示个未知，能不能改成安全区域」）。
        //   ⚠ 这行在 3.14.30 那轮被并发的 Edit 覆盖过一次，导致用户在 3.14.32 上
        //     看到「未知 · 等待车机 · 守护中」。改完必须 grep 复核。
        var proximityState: String = "安全区域"
            private set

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

        private fun requiredPerms(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }

        fun hasPermissions(ctx: Context): Boolean =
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

    /** 服务实例创建时刻 —— 通知里显示「已守护 X 分钟」，是「后台还在跑」最直观的证据。 */
    private var serviceStartedAt = 0L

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

    // ★★★ 3.14.111：蓝牙判定层的时间冷却全部移除（用户定案「蓝牙不需要冷却」）。
    //   只留一个「云端动作时间」—— 冷却只对云端兜底生效，蓝牙实时判定不吃冷却。
    private var lastCloudActionAt = 0L  // 上次**云端**动作时间（仅云端兜底冷却用）

    // ★★★ 3.14.126：动作链互斥 / 最新意向覆盖（见 autoAction）。
    //   · activeActionDir ：当前正在跑的链方向 "lock" / "unlock" / ""（空=无链）；
    //   · activeActionJob ：那条链的协程 Job —— 反方向新意向来时 cancel 它，
    //     云端已下的命令撤不回，但至少不再继续执行到「锁车」那一步。
    @Volatile private var activeActionJob: Job? = null
    @Volatile private var activeActionDir: String = ""

    // ★★★ 3.14.130（用户 2026-10-04 需求）上锁后云端校验 + 持续告警：
    //   · lockVerifyJob ：上锁命令发出后 60s 的「车到底锁上没有」云端复核任务；
    //   · alarmPlayer   ：告警铃声（MediaPlayer 循环）；非空 = 告警中。
    private var lockVerifyJob: Job? = null
    private var alarmPlayer: MediaPlayer? = null
    // ★ 3.14.27：lastSeenAt 已上移到 companion object（WebBridge 也要读），此处不再重复声明。

    // ★★★ 3.14.143（用户「去掉广播 专注连接」）：连接态判定的去抖状态（见 evaluateProximity）。
    //   · connWindow ：最近 CONN_WINDOW 个**连接态** RSSI，取中位数抗单点野值；
    //   · nearStreak / farStreak ：连续「够近 / 够远」的轮数，凑满才动手
    //     （原来是单包超阈值就动作 —— 用户实测过「差 1 dBm 就触发锁车」的抖动）。
    private val connWindow = ArrayDeque<Int>()
    private var nearStreak = 0
    private var farStreak = 0

    // ★★★ 3.14.144：主循环上一轮的时间戳。用来量「本轮间隔」——
    //   正常 1s；被 Doze 冻过就是几十秒。见 evaluateProximity 的失联护栏。
    @Volatile
    private var lastTickAt = 0L

    enum class State { NEAR, FAR, UNKNOWN }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bm.adapter
        CredentialManager.init(this)
        // ★ 3.14.32：启动服务内的扫描看门狗（不依赖扫描协程，见 SCAN_WATCHDOG_MS 说明）
        serviceStartedAt = System.currentTimeMillis()
        handler.postDelayed(scanWatchdog, SCAN_WATCHDOG_MS)
        // ★ 3.14.136（路 1）：注册熄屏/亮屏广播 —— 熄屏那一刀用"重新注册扫描"抵消。
        //   Android 14 起动态注册必须显式给导出标志；这里只收系统广播，用 NOT_EXPORTED。
        try {
            ContextCompat.registerReceiver(
                this, screenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            log("已注册熄屏/亮屏重建广播")
        } catch (t: Throwable) {
            log("注册熄屏广播失败：" + (t.message ?: t.javaClass.simpleName))
        }

        // ★★★ 2026-09-29 本地化：**小爱语音的 MQTT 长连挂在这里**。
        //   原来这一步是服务器上的 bridge.py 常驻订阅巴法云，现在服务器没了，
        //   App 自己连。挂在 BleScanService 上是故意的 —— 它已经是常驻前台服务
        //   （有通知栏 + 托管扫描 + CDM 唤醒），MQTT 跟着它活就行，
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
        // ★★★ 3.14.130：通知栏「停止告警」按钮 → 停铃声 + 撤通知。
        if (intent?.action == ACTION_STOP_LOCK_ALARM) {
            log("收到「停止告警」→ 停止铃声与通知")
            // 告警本就由本服务在响；若进程刚被重建，先满足「getForegroundService 5s 进前台」的契约。
            try { goForeground(notificationText()) } catch (_: Throwable) {}
            stopLockAlarm()
            if (!isRunning) stopSelf()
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
                ACTION_CDM_WAKE -> "CDM 唤醒（系统级）"
                ServiceWatchdogReceiver.ACTION_HEARTBEAT -> "心跳闹钟（60s）"
                ServiceWatchdogReceiver.ACTION_LADDER -> "阶梯重试（15/60/180s）"
                null -> "Activity 或系统重启（无 action）"
                else -> intent.action.toString()
            }
            lastStartReason = why
            getSharedPreferences(RUNTIME_PREFS, MODE_PRIVATE)
                .edit().putString(KEY_LAST_START_REASON, why).apply()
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
        //   现在：缺权限 → 记一条可执行的指引 → 立即 stopSelf（没进前台就踩不到 5 秒契约），
        //   并且 onDestroy 那边也不再排自愈（见那里的同款判断）。
        //   ⚠ 权限属于"等人去授权"的状态，重试没有意义 —— 所以这里**不做任何退避/重试**。
        if (!hasPermissions(this)) {
            log("✗ 缺少蓝牙权限，服务无法启动 —— 请到「系统设置 → 应用 → BYD 控车 → 权限」里允许「附近的设备」（授权后重开 App 即可；本次不再自动重试）")
            stopSelf()
            return START_NOT_STICKY
        }
        // ★★★ 3.14.141（CDM 探针）：系统唤醒通道到达 —— **只记日志，不做任何判定/动作**。
        //   能走到这里本身就证明「系统在后台合法拉起前台服务」这条通道是通的
        //   （凭 Manifest 的 REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND 豁免）。
        if (intent?.action == ACTION_CDM_WAKE) {
            log("★[CDM探针] 系统唤醒到达 → 前台服务已就绪（屏=${if (isScreenOn()) "亮" else "灭"}）")
            try { goForeground(notificationText()) } catch (_: Throwable) {}
        }
        // ★★★ 3.14.149：心跳 / 看门狗闹钟到达（由 ServiceWatchdogReceiver 排）——
        //   服务是**被系统从闹钟拉起来**的，这条日志是「自愈真的生效了」的直接证据。
        if (intent?.action == ServiceWatchdogReceiver.ACTION_HEARTBEAT ||
            intent?.action == ServiceWatchdogReceiver.ACTION_LADDER
        ) {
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
        // ★ 3.14.30：改用幂等的 ensureScanAlive() —— 服务被系统反复拉起时
        //   绝不能因为"已经启动过"就跳过扫描（那正是「保活了但不搜蓝牙」的样子）。
        ensureScanAlive()
        // ★★★ 3.14.149（**恢复 3.14.125 被删掉的原设计**）：服务每活着一次就**续排一次心跳闹钟**。
        //   60s 后由系统按「指向 Service 的 PendingIntent」拉起前台服务
        //   （getForegroundService，Android 12+ 官方豁免路径）——
        //   这就是「被杀 → 到点拉回」整条链的每一环；链断一次，下次被杀就真回不来了。
        //   ⚠ 服务已在跑时 startForegroundService 是幂等的，多排几次无害（只会多走一遍本方法）。
        try { ServiceWatchdogReceiver.schedule(this, HEARTBEAT_INTERVAL_MS) } catch (_: Throwable) {}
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
        if (scanJob?.isActive != true) {
            log("扫描协程不在运行 → 重新启动扫描")
            startScanning()
            return
        }
        // ★★★ 3.14.143（用户「去掉广播 专注连接」）：**连接态跳过「扫描器重建」这条自愈**。
        //   连接建立后扫描已被主动停掉（车机被连着就不广播，扫了也收不到），
        //   于是 lastAnyCbAt 必然一直是旧的 ⇒ 不跳过就会「重建扫描 → 下一轮又被停掉」死循环。
        //   ⚠ 上面那条「协程不在运行 → 重启」**不能跳** —— 判定循环就跑在扫描协程里。
        if (GattProbe.isConnected()) return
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
        try { scanJob?.cancel() } catch (_: Throwable) {}
        scanJob = null
        continuous = false
        // ★ 3.14.35：重建期间把「注册有效」标记清掉 —— 否则通知会拿旧的 true
        //   骗我们说是「附近没广播」，而其实是这次注册根本没成功。
        scanRegistered = false
        // ★★★ 3.14.36：用**旧实例**注销，再换一个**全新实例**重建（见 buildScanCallback 的说明）。
        //   旧的注销失败也无所谓 —— 反正新注册用的是另一个对象，不会撞上"重复注册"。
        val old = scanCallback
        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(old) } catch (_: Throwable) {}
        scanCallback = buildScanCallback()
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
        // App 被从后台划掉：靠前台服务 + START_STICKY 保活，扫描看门狗继续自愈。
        log("App 已从后台划掉 → 蓝牙扫描继续保持")
        try {
            // ★★★ 3.14.149（**恢复 3.14.125 删掉的原设计**）：划掉后台后 **5 秒**把服务拉回来。
            //   这个闹钟是 AlarmManager → PendingIntent.getForegroundService **直指本服务**
            //   （Android 12+ 系统豁免路径），到点由系统替我们启动前台服务 ——
            //   这是划掉后台后唯一能真正复活服务的通道。
            //   ⚠ 实测部分 ROM（小米 HyperOS）划掉任务时**连 onTaskRemoved 都不派**，
            //     所以这条是"派到就赚到"；兜底还有 onDestroy 的 2s 闹钟 + Application 补拉。
            ServiceWatchdogReceiver.schedule(this, 5000L)
        } catch (t: Throwable) {
            log("划掉后台后的自动恢复没能排上：" + FriendlyError.fromException(t))
        }
        super.onTaskRemoved(rootIntent)
    }

    @SuppressLint("MissingPermission")
    private fun startScanning(delayMs: Long = 0L) {
        if (!hasPermissions(this)) {
            log("缺少蓝牙权限")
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
        log("开始原厂数字签名钥匙监听守护")
        lastScanStartAt = System.currentTimeMillis()
        scanJob = CoroutineScope(Dispatchers.IO).launch {
            if (delayMs > 0L) delay(delayMs)
            while (isActive) {
                try {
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
                        // 还没认车 → 无过滤窗口扫一次；autoLearn 只做身份验证，不再自动绑定
                        lowPowerWindowScan(adapter)
                        autoLearn()
                    } else {
                        // 已知车机 MAC
                        // ★★★ 3.14.143：**连接已建立就停扫**。
                        //   车机被连着时不广播（BLE 标准行为），扫了也收不到本车；
                        //   扫描在这里的职责只剩「重连发现器」—— 未连接时开（发现车机 → 拉起探针），
                        //   连上即停（省电，也少一份和连接抢蓝牙栈的东西）。
                        if (GattProbe.isConnected()) {
                            stopContinuousScan(adapter)
                        } else {
                            ensureContinuousScan(adapter)
                        }
                        // ★★★ 3.14.144：量出「本轮距上一轮过了多久」再睡。
                        //   被 Doze 冻结时这个值会飙到几十秒 → evaluateProximity 靠它认出
                        //   「这不是车走了，是我刚被冻醒」（见那里的失联护栏）。
                        val tickAt = System.currentTimeMillis()
                        val roundGapMs = if (lastTickAt > 0L) tickAt - lastTickAt else SCAN_ROUND_MS
                        lastTickAt = tickAt
                        delay(SCAN_ROUND_MS)
                        evaluateProximity(roundGapMs)
                        pushState()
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

    // ★★★ 3.14.134（用户 2026-10-05：「再看一下息屏为什么扫描不到」）：
    //   **卡住快照**。一旦「超过 60 秒没扫到目标广播」，每 30 秒打一行环境快照 ——
    //   这样下次直接在日志里看到底是哪一层卡住（屏幕灭 / Doze / 定位权限 / 电池白名单 / 进程被冻结）。
    //   只在"卡住"时打，正常时不产生任何额外日志，也不参与任何判定。
    private var lastStuckDiagAt = 0L
    private val STUCK_AFTER_MS = 60_000L
    private val STUCK_DIAG_MS = 30_000L

    // ★★★ 3.14.135（2026-10-05 实测后补）：**卡住探针**的在途标记。
    //   为什么必须有它 —— 「最近扫到」涨到 60 秒时，日志里**分不清**下面两件事：
    //     (a) 扫描器被系统停了（一条回调都没有）；
    //     (b) 扫描器好好的，只是**车机没在广播**（车机侧 / 距离太远）。
    //   原因：`lastAnyCbAt`（自愈判据）在 [buildScanCallback] 里是无条件记的，注释也写着
    //   「哪怕这台设备不是我们的车」—— 但**那是无 filter 时代的假设**。现在扫描挂了
    //   MAC 过滤（[inAppFilters]），onScanResult 只会收到车机 ⇒ `lastAnyCbAt` 与
    //   `lastSeenAt` 实际上是同一个东西，两个病因此就再也分不开了。
    private var probeBusy = false

    // ★★★ 3.14.137（用户 2026-10-05 选「路 A」）：**车机广播采样**（纯诊断，不改 filter）。
    //   为什么需要它 —— 当前扫描挂的 filter 是**设备地址(MAC)**，而 Android 明确规定
    //   **带设备地址的 filter 无法 offload 到蓝牙芯片**；熄屏后系统切到 offload 模式，
    //   这种注册就一条都投递不到 ⇒ 这正是「重建后只能撑 17~44 秒」的疑因。
    //   官方手表 App 的做法是按广播的 service UUID(`42594420-…` = ASCII "BYD AUTO")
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

    // ★★★ 3.14.136（路 1 验证）：**熄屏/亮屏事件 → 主动重建扫描注册**。
    //   实测（2026-10-05 12:08~12:10）：熄屏后系统把扫描回调整个掐掉，120 秒一条都没有；
    //   而 120 秒后自愈重建 → 立刻恢复 ⇒ 那一刀用「重新注册」来抵消。
    //   触发频率极低（熄屏是低频事件），不会碰 Android 的后台扫描配额；
    //   外加 5 秒防抖，防止反复快速开关屏幕时连着重启。
    private var lastScreenRebuildAt = 0L
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val on = intent?.action == Intent.ACTION_SCREEN_ON
            val now = System.currentTimeMillis()
            if (now - lastScreenRebuildAt < 5_000L) return
            lastScreenRebuildAt = now
            // ★★★ 3.14.143：连接态不需要重建扫描 —— 扫描此刻本来就是停着的（判定已由连接接管）。
            if (GattProbe.isConnected()) {
                log(if (on) "收到亮屏广播（连接态 → 无需重建扫描）"
                    else "收到熄屏广播（连接态 → 无需重建扫描）")
                return
            }
            log(if (on) "收到亮屏广播 → 重建扫描注册"
                else "收到熄屏广播 → 重建扫描注册（实测熄屏后系统会掐掉扫描投递）")
            restartScanning()
        }
    }

    /** 屏幕当前是否亮着（诊断日志共用）。 */
    private fun isScreenOn(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    } catch (_: Throwable) { true }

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
     *     （实测 `02:00:00:00:00:23`、`02:00:00:00:00:24`，RSSI -86~-93）
     *     ⇒ 因此 [onScanResult] **已改为只认本车 MAC**（不再用名字兜底）。
     *   · ⚠ 3.14.43 那句「有过滤的扫描熄屏仍会正常回调」**已被实测推翻**（挂 MAC filter 也断过），勿再引用。
     */
    private fun inAppFilters(): List<ScanFilter>? {
        val mac = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        } catch (_: Throwable) { "" }
        if (mac.isEmpty()) return null   // 还没认车 → 无过滤（学习阶段，仅前台使用）
        // ★ 3.14.139：保留 Service-UUID 过滤（可能对熄屏存活有功）；「别的车」由 onScanResult 的 MAC 排他挡住。
        return listOf(
            ScanFilter.Builder()
                .setServiceUuid(
                    ParcelUuid(com.qinl.car.pub.bluetooth.BydBleSignClient.BYD_CAR_SERVICE_UUID)
                )
                .build()
        )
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

    /** 进入「持续扫描」（快档）。已经在跑就什么都不做。 */
    @SuppressLint("MissingPermission")
    private fun ensureContinuousScan(adapter: BluetoothAdapter) {
        if (continuous) return
        // ★★★ 3.14.183：**注册失败冷却期内不再尝试 startScan**（见 [SCAN_REG_FAIL_COOLDOWN_MS]）。
        //   系统已明确拒绝注册，这里每 500ms 撞一次只会刷屏 + 打爆 relay。
        //   正常设备永远收不到 `onScanFailed` ⇒ 冷却恒为 0 ⇒ 本行永不生效（零行为变化）。
        if (System.currentTimeMillis() < scanRegFailCooldownUntil) return
        val scanner = adapter.bluetoothLeScanner ?: return
        try {
            scanner.startScan(inAppFilters(), scanSettingsContinuous, scanCallback)
            continuous = true
            scanRegistered = true          // ★ 3.14.35：注册调用成功
            log("⚡ 检测到信号 → 切持续扫描（LOW_LATENCY，每 200ms 判定一次）")
        } catch (t: Throwable) {
            log("持续扫描启动失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** 退出「持续扫描」（回到窗口扫描，省电）。 */
    @SuppressLint("MissingPermission")
    private fun stopContinuousScan(adapter: BluetoothAdapter) {
        if (!continuous) return
        continuous = false
        scanRegistered = false          // ★ 3.14.35：停扫后注册即失效
        try { adapter.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Throwable) {}
        log("⏸ 信号已丢失 → 退出持续扫描，改回窗口扫描")
    }

    /**
     * ★★★ 3.14.111 省电：**一次低功耗窗口扫**（久无信号 / 人车分离时用）。
     *   替代「全程 LOW_LATENCY 持续扫描」—— 只在需要时扫一小段就停，占空比低得多。
     *   期间若扫到车（目标 MAC 命中，见 onScanResult → markSeen），下一轮 scanTier 立刻
     *   回到 0/1，startScanning 会重新 ensureContinuousScan 切回快档。
     *   ⚠ 这里是 suspend 上下文（由扫描协程调用），内部 delay 请勿在别处复用。
     */
    @SuppressLint("MissingPermission")
    private suspend fun lowPowerWindowScan(adapter: BluetoothAdapter) {
        // ★★★ 3.14.183：**注册失败冷却期内不注册，但仍照常跑一轮判定** ——
        //   判定源是 GATT 连接态（不以广播为准），所以跳过扫描注册不影响判定；
        //   而"继续调 startScan"只会被系统再拒一次、再刷一条日志（见 SCAN_REG_FAIL_COOLDOWN_MS）。
        //   正常设备冷却恒为 0 ⇒ 本分支永不进入（零行为变化）。
        if (System.currentTimeMillis() < scanRegFailCooldownUntil) {
            evaluateProximity()
            return
        }
        stopContinuousScan(adapter)
        val scanner = adapter.bluetoothLeScanner ?: return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setReportDelay(0)
            .build()
        resetCandidate()
        try {
            scanner.startScan(inAppFilters(), settings, scanCallback)
            delay(SCAN_DURATION)
            scanner.stopScan(scanCallback)
        } catch (_: Throwable) {
            try { scanner.stopScan(scanCallback) } catch (_: Throwable) {}
        }
        evaluateProximity()
    }

    /**
     * ★★★ 3.14.164（用户 2026-10-07：「新老用户都不自动绑定，手动选择」）：
     * **认车不再自动落库**。
     *
     * 老版本扫到"本轮信号最强的比亚迪设备"就握手 → 通过就把 MAC 写死；
     * 附近有**别的比亚迪车**时会绑错（用户报「选错车了」「连不上蓝牙」）。
     *
     * 现在这里只做一件事：**把本轮候选车机跑一次数字加签握手做"身份验证"，
     * 结果（verified）写回发现表** —— 用户在蓝牙页看到哪台打了 ✅「已验证」，
     * 就知道那是自己车的钥匙能开的那台。**绑定动作交给用户点选**（[bindCar]）。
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
            markDiscoveredVerified(mac)
            // ★★★ 3.14.169（用户 2026-10-07：「不让用户手动选择。用户手动选择。全是问题。」）：
            //   **握手验证通过 = 密码学证明"这把钥匙真能开这台车"** ⇒ 直接自动绑定。
            //
            //   这是「扫码即绑定」失效时（云端没给 `bluetoothMacAddress`）的唯一兜底 ——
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
            log("验证未通过：$mac（可能不是本车，或钥匙还没扫码授权）")
        }
    }

    /** ★ 3.14.164：autoLearn 的同机节流（30s 内不重复对同一台车机握手验证）。 */
    private var lastVerifyMac: String = ""
    private var lastVerifyAt: Long = 0L

    /** ★ 3.14.164：本实例已应用的「扫描挂载代次」（与 companion 的 scanFilterEpoch 比对，变了就重挂）。 */
    private var lastFilterEpoch: Int = -1

    private var targetRssi: Int = -100

    // ★★ 3.14.30 扫描器健康探针（见 ensureScanAlive / restartScanning）：
    //   lastAnyCbAt   —— 最后一次收到**任意** BLE 扫描回调的时刻（不分是不是目标车机）。
    //                    用 null 过滤器扫全量时，周围只要有 BLE 设备就会持续刷新它，
    //                    所以它是「scanner 到底还在不在工作」的直接证据。
    //   lastScanStartAt —— 最近一次启动扫描的时刻，作为 lastAnyCbAt 还没被写过的兜底基准。
    //   lastScanRebuildAt —— 最近一次强制重建扫描的时刻（节流用）。
    @Volatile private var lastAnyCbAt = 0L
    @Volatile private var lastScanStartAt = 0L
    @Volatile private var lastScanRebuildAt = 0L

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
            // ★ 3.14.30：先无条件记账 —— 哪怕这台设备不是我们的车，
            //   它也证明了「扫描器此刻确实在工作」。
            lastAnyCbAt = System.currentTimeMillis()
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

            // ★★★ 3.14.164：**手动选择车机** —— 不管有没有绑定过，只要这台像 BYD 车机，
            //   就收进发现表（供界面「扫描附近车机」列表展示，用户自己选要绑哪台）。
            //   ⚠ 必须放在下面 macMatch 排他判断**之前** —— 否则已绑定用户的列表里
            //     永远只剩本车一台，"选错车想改"时看不到别的候选。
            val looksBydForList = com.qinl.car.pub.bluetooth.BydBleSignClient.looksLikeBydCar(
                name,
                result.scanRecord?.serviceUuids?.map { it.uuid },
                result.scanRecord?.manufacturerSpecificData?.let { d ->
                    (0 until d.size()).map { d.keyAt(it) }
                }
            )
            if (looksBydForList) noteDiscovered(mac, name, rssi)

            if (targetMac.isNotEmpty()) {
                val macMatch = mac.equals(targetMac, ignoreCase = true)
                // ★★★ 3.14.139：**只认本车 MAC**（原先是「MAC 或名字匹配，任一即放行」）。
                //   原因：filter 已放宽到比亚迪通用 UUID，附近**别的比亚迪车**（名字同样叫
                //   `BYD BLE3`）会被一并收进来；名字兜底会把它们**当成本车**写进 RSSI/lastSeenAt
                //   ⇒ 判定链被污染 ⇒ 车里出现「1 分钟内 8 次锁车又 8 次解锁」的反复横跳
                //   （2026-10-05 19:01~19:03 实测）。MAC 是本车唯一可靠的身份。
                //   ⚠ targetMac 为空（还没认车）时走下面的 looksLikeBydCar + 发现表，不受影响。
                if (!macMatch) {
                    val n = System.currentTimeMillis()
                    if (n - lastMacMismatchLogAt >= 60_000L) {
                        lastMacMismatchLogAt = n
                        log("· 已忽略别的比亚迪车广播：实际=$mac（目标=$targetMac）")
                    }
                    return
                }
            } else {
                if (!looksBydForList) return
                noteCandidate(mac, name, rssi)
            }

            // ★ 3.14.111：真实 BLE RSSI 恒为负；127/正数/0 都是无效哨兵（曾被当超强信号误解锁）。
            // ★★★ 3.14.126：同时记「新帧」—— frameSeq / lastFrameAt 是判定链判断
            //   「这一轮到底有没有收到新数据」的唯一依据（见 evaluateProximity 的喂样本条件与帧新鲜门）。
            // ★★★ 3.14.143：**广播 RSSI 不再写进 lastRssi** —— lastRssi 现在专属于「连接态」
            //   （由 evaluateProximity 每秒从 GattProbe 写入）。广播值只留 targetRssi 供诊断用；
            //   否则未连接时界面会在「广播值 ↔ -100」之间来回闪。
            targetRssi = if (rssi in -127..-1) rssi else RSSI_INVALID
            // ★ 3.14.27：记录「最近一次真命中」的时刻 —— 判定链的新鲜度基准，
            //   也是「人在不在附近」的唯一可信依据（见 evaluateProximity）。
            //   ⚠ 这里**不再 pushState()**：持续扫描时 callback 会每几十~几百毫秒回调一次，
            //     逐个推送会把 WebView 打爆；改由主循环每轮统一推一次。
            // ★ 3.14.137：车机广播采样（限频 30s，纯诊断，不碰任何状态/判定）
            dumpAdvertisement(result)
            markSeen()
            // ★★★ 3.14.141（CDM + GATT 探针版）：车机一被扫到，就确保 GATT 探针已经起来。
            //   幂等 —— 已运行就是一次布尔判断，开销可忽略。
            //   放在这里而不是 onCreate，是因为探针要拿 MAC 才能连，而 MAC 是「认车」之后才有的。
            GattProbe.ensureStarted(this@BleScanService)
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

    /** 把最新 RSSI/状态即时推给界面（WebBridge → JS onBleState） */
    private fun pushState() {
        for (l in stateListeners) {
            try { l(lastRssi, proximityState, handshakeVerified) } catch (_: Throwable) {}
        }
        // ★ 3.14.31：顺手把前台通知也刷成最新实测值（2 秒节流）。
        //   这样「通知栏/锁屏上信号在跳」本身就是「后台真的在工作」的证据。
        refreshNotification()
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
     * 保留的护栏：状态门控（已在「靠近」态不重复解锁）+ 控车期间挂起判定（actionBusy）。
     * ★ 3.14.111：蓝牙侧时间冷却全部移除；冷却只保留在云端兜底（见 autoAction）。
     */
    private fun evaluateProximity(roundGapMs: Long = SCAN_ROUND_MS) {
        // ★★★ 3.14.143（用户 2026-10-06：「去掉广播 专注连接 开始做」）：
        //
        //   数据源 = **[GattProbe] 的 GATT 连接态 RSSI**，不再读广播。
        //   广播那条路在连接建立后必然收不到（车机被连着就不广播，3.14.142 实测 3 分钟零收获），
        //   而连接态 RSSI 是每秒一个值、100% 有效、3 分钟零断开、熄屏也照样读。
        //
        //   三段迟滞仍然保留（用户 3.14.132 定案「只保留信号阈值判定」），
        //   在此基础上只加两样**必要的**护栏：
        //     ① **中位数窗口**（CONN_WINDOW 个样本取中位）—— 抗单点野值；
        //     ② **连续 N 轮确认**（解锁 2 轮 / 锁车 3 轮）—— 原来单包超阈值就动作，
        //        实测出过「差 1 dBm 就触发锁车」的抖动。
        //   这两样都不是新发明：KeyGo 用的就是「尖峰丢弃 + 连续 N 次确认」。
        //
        //   另加一条连接特有的强信号：**失联超时**（CONN_LOST_LOCK_MS）→ 判走远。
        //   走远时 BLE 连接必然先恶化再断，断连本身就是「人已离开」的硬证据。
        if (actionBusy) return           // 直控执行中（探针会被控车流程牵连），本轮跳过

        val now = System.currentTimeMillis()
        val enterThreshold = CredentialManager.getInt(CredentialManager.RSSI_ENTER, DEFAULT_RSSI_ENTER)
        val exitThreshold = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)

        // ── 取连接态样本 ────────────────────────────────────────────
        val connOk = GattProbe.isConnected()
        val rawConn = GattProbe.lastConnRssi
        val sampleValid = connOk && rawConn in RSSI_VALID_MIN..-1

        // ★ 连接活着 ⇒ 车机此刻确实在附近 ⇒ 刷新「新鲜度」
        //   （lastSeenAt 的语义从此是「最近一次确认车在附近」，不再只由广播刷新；
        //     WebBridge 判断"锁车值不值得先试蓝牙"就是读它。）
        if (sampleValid) markSeen()

        val med = if (sampleValid) pushConnSample(rawConn) else Int.MIN_VALUE

        // ── 对外状态（界面/通知读的就是这几个，语义与旧版一致）──────
        //   lastRssi 从此 = 连接态 RSSI ⇒ WebBridge 与通知的显示自动跟着变，无需改它们。
        lastRssi = if (sampleValid) rawConn else -100
        lastRssiAvg = if (sampleValid) med.toDouble() else Double.NaN
        lastFound = sampleValid
        handshakeVerified = sampleValid

        // ── 诊断日志（每秒一条，这是判读本版的主要窗口）──────────────
        if (now - lastProxDiagAt >= PROX_DIAG_MS) {
            lastProxDiagAt = now
            val aliveTxt = if (GattProbe.lastAliveAt > 0L)
                "${(now - GattProbe.lastAliveAt) / 1000}s" else "从未"
            log("靠近诊断 源=连接｜RSSI=" +
                (if (sampleValid) "${rawConn}dBm" else "无") +
                "｜中位=${if (med != Int.MIN_VALUE) "${med}dBm" else "无"}" +
                "｜阈值 进$enterThreshold/离$exitThreshold｜状态=$currentState" +
                "｜连=${if (connOk) "是" else "否"}｜失联=$aliveTxt｜确认 近$nearStreak/远$farStreak" +
                "｜屏=${if (isScreenOn()) "亮" else "灭"}")
        }

        // ── ① 失联超时 → 判走远（连接特有的强信号）──────────────────
        //
        // ★★★ 3.14.144（用户 2026-10-06「我在车里他还反复锁车」）：**这条判据原来会被系统冻结骗**
        //
        //   实测 phone-20261006.log 13:42:22~13:43:29：屏灭 + 52 分钟无交互 ⇒ 整个进程被 Doze
        //   冻了 67 秒（那 67 秒**连每秒一条的「靠近诊断」都没有** ⇒ 是整进程停摆，不是探针单独坏；
        //   而且能看到它是渐进冻的：读数间隔 1s→1s→5s→8s→67s）。
        //   一睁眼，这一条就拿 67 秒前的旧时间戳判「人走了」→ 误锁；
        //   而**同一轮诊断里 RSSI 明明是 -55dBm、中位 -55dBm、`连=是`**（人就在车边！），
        //   锁车动作自带 WakeLock 把系统彻底唤醒 → 2 秒后判「靠近」→ 又解锁 ⇒ 车「锁了 2 秒又开」。
        //
        //   两条护栏（**都只作用于「锁车」方向，解锁路径一个字不动**）：
        //     ① **本轮有有效样本 ⇒ 根本不算失联**。连接活着、RSSI 读得到，人就是在附近；
        //        中间那段读不到是我们自己被冻了，不是车走了。
        //     ② **刚解冻的那一轮不判**（roundGapMs 远超正常轮询间隔）—— 冻结期间
        //        [GattProbe.lastAliveAt] 不更新，那一轮的失联计时必然是陈旧值。
        //        这是兜「冻结时连接也断了」的组合：若只靠①，连接断了就仍会误锁。
        val thawed = roundGapMs > CONN_FREEZE_GAP_MS
        if (thawed) {
            log("靠近诊断·疑似解冻恢复（本轮间隔 ${roundGapMs / 1000}s，" +
                "正常 ${SCAN_ROUND_MS}ms）→ 失联判据不可信，本轮不判锁车")
        }
        if (!sampleValid && !thawed && GattProbe.lastAliveAt > 0L) {
            val aliveMs = now - GattProbe.lastAliveAt
            if (aliveMs >= CONN_LOST_LOCK_MS && currentState != State.FAR) {
                currentState = State.FAR
                proximityState = "远离"
                nearStreak = 0
                farStreak = 0
                log(">>> 远离（连接已失联 ${aliveMs / 1000}s ≥ ${CONN_LOST_LOCK_MS / 1000}s）→ 蓝牙锁车 <<<")
                refreshNotification(force = true)
                pushState()
                autoAction("lock")
                return
            }
        }

        // ── ② 没有有效样本 → 不动（失联但还没到超时，就等它重连回来）──
        if (med == Int.MIN_VALUE) return

        // ── ③ 三段迟滞 + 连续确认 ────────────────────────────────────
        //
        // ★★★ 3.14.145（用户 2026-10-06「我到车跟前 2 秒钟，他才解锁」）：
        //   **解锁改用最新样本，锁车仍用中位数**。
        //   中位窗对「刚走近」是**滞后**而不是保护：人已到跟前、最新样本 -42，窗里却还压着
        //   两个 -76 的旧值 ⇒ 中位数仍是 -76 ⇒ **白白多等一轮**（实测 phone-20261006.log
        //   17:38:11 那一轮就是被这么浪费掉的，-42 却判「不靠近」）。
        //   解锁误判的代价（车自己开了）本来就远小于误锁，而下面**照样要求连续 CONN_NEAR_CONFIRM
        //   轮** ⇒ 单点野值依然过不去（野值是一秒强一秒弱，连不过两轮）。
        //   锁车方向相反：继续用中位窗抗野值 + CONN_FAR_CONFIRM 轮 ⇒ 判锁时间与提速前等价。
        val nearHit = sampleValid && rawConn >= enterThreshold
        val farHit = med != Int.MIN_VALUE && med <= exitThreshold
        when {
            nearHit -> { nearStreak++; farStreak = 0 }
            farHit -> { farStreak++; nearStreak = 0 }
            else -> { nearStreak = 0; farStreak = 0 }   // 中间段必须清零，否则会累积成误判
        }

        if (currentState != State.NEAR && nearStreak >= CONN_NEAR_CONFIRM) {
            currentState = State.NEAR
            proximityState = "靠近"
            log(">>> 靠近（连接 RSSI=$rawConn ≥ 进入阈值 $enterThreshold，连续 $nearStreak 轮）→ 蓝牙解锁 <<<")
            refreshNotification(force = true)
            pushState()
            autoAction("unlock")
            return
        }

        if (currentState != State.FAR && farStreak >= CONN_FAR_CONFIRM) {
            currentState = State.FAR
            proximityState = "远离"
            log(">>> 远离（连接 RSSI 中位=$med ≤ 离开阈值 $exitThreshold，连续 $farStreak 轮）→ 蓝牙锁车 <<<")
            refreshNotification(force = true)
            pushState()
            autoAction("lock")
        }
    }

    /** ★ 3.14.143：把连接态样本喂进中位数窗口，返回当前中位数。 */
    private fun pushConnSample(v: Int): Int {
        connWindow.addLast(v)
        while (connWindow.size > CONN_WINDOW) connWindow.removeFirst()
        return connWindow.sorted()[connWindow.size / 2]
    }

    /**
     * ★★★ 3.14.134（用户 2026-10-05：「再看一下息屏为什么扫描不到」）：
     *   一行说清「现在到底卡在哪一层」。只在「超过 60 秒没扫到目标广播」时由
     *   [evaluateProximity] 打出，正常时不产生任何日志，**也不参与任何判定**。
     *
     *   要能一眼区分三种完全不同的病因：
     *     · 屏=亮 且 一切正常 → 是「车真的不在附近」，不是故障；
     *     · 屏=灭 + Doze=是 / 省电=开 → 是系统省电把进程按住（Doze / HyperOS 省电策略）；
     *     · 屏=灭 + 后台定位=无 → 是 Android 10+ 的硬规则：后台扫描结果被整个丢弃，
     *       必须在设置里把定位授成「始终允许」；
     *     · 电池白名单=无 → 白名单没生效，Doze / App Standby 会照样冻结。
     */
    private fun stuckSnapshot(now: Long): String {
        val pm = try { getSystemService(Context.POWER_SERVICE) as? PowerManager } catch (_: Throwable) { null }
        val screenOn = try { pm?.isInteractive ?: true } catch (_: Throwable) { true }
        val dozing = try { pm?.isDeviceIdleMode ?: false } catch (_: Throwable) { false }
        val powerSave = try { pm?.isPowerSaveMode ?: false } catch (_: Throwable) { false }
        val ignoringOpt = try { pm?.isIgnoringBatteryOptimizations(packageName) ?: false } catch (_: Throwable) { false }
        val bgLoc = hasBackgroundLocation(this)
        val gap = if (lastSeenAt > 0L) (now - lastSeenAt) / 1000 else -1L
        return "卡住诊断 已停${gap}s｜屏=${if (screenOn) "亮" else "灭"}" +
            "｜Doze=${if (dozing) "是" else "否"}" +
            "｜省电=${if (powerSave) "开" else "关"}" +
            "｜后台定位=${if (bgLoc) "有" else "无"}" +
            "｜电池白名单=${if (ignoringOpt) "有" else "无"}"
    }

    /**
     * ★★★ 3.14.135（2026-10-05 实测后补）：**卡住探针**。
     *
     *   只做一件事：在"卡住"时用一个**不带任何 filter** 的 2 秒扫描，数一下周围到底
     *   有几个 BLE 设备。这是把「扫不到」拆成两种病因的唯一手段：
     *     · 探针扫到 ≥1 个设备 ⇒ **扫描器活着** ⇒ 是**车机没在广播**（车机侧休眠 / 距离 / 遮挡）；
     *     · 探针一个都扫不到   ⇒ **本机扫描通道被系统停了** ⇒ 系统层问题（省电 / 配额 / 蓝牙栈）。
     *
     *   ⚠ 屏幕灭时不跑：Android 对**无过滤**扫描在熄屏下根本不投递结果，跑了只会得到
     *     一个假阴性（"0 个设备"），反而误导。
     *   ⚠ 纯诊断：2 秒后自动 stopScan，结果只进日志，**不影响判定、不常驻**。
     */
    @SuppressLint("MissingPermission")
    private fun probeSurroundings() {
        if (probeBusy) return
        val pm = try { getSystemService(Context.POWER_SERVICE) as? PowerManager } catch (_: Throwable) { null }
        if (pm?.isInteractive != true) return          // 熄屏跑无过滤扫描必假阴性
        val scanner = try { bluetoothAdapter?.bluetoothLeScanner } catch (_: Throwable) { null } ?: return
        probeBusy = true
        val seen = java.util.Collections.synchronizedSet(HashSet<String>())
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                result?.device?.address?.let { seen.add(it) }
            }
        }
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, cb)      // 无过滤：周围有什么就收什么
            handler.postDelayed({
                try { scanner.stopScan(cb) } catch (_: Throwable) {}
                probeBusy = false
                val n = seen.size
                log("卡住探针：周围 2s 内扫到 $n 个 BLE 设备 → " +
                    if (n > 0) "扫描器活着，是车机没在广播（车机侧/距离问题）"
                    else "本机一条广播都收不到，扫描通道被系统停了")
            }, 2000L)
        } catch (t: Throwable) {
            probeBusy = false
            log("卡住探针异常：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * ★ 3.14.14 自动动作：**本地蓝牙直控优先**（林枢式，动作在手机上完成）；
     * 蓝牙失败（没钥匙/握手不过/被拒）→ 云端兜底。
     * 用户指令「蓝牙解锁成功了就别走云端」—— 成功即 return，绝不重复发。
     */
    private fun autoAction(action: String) {
        val isUnlock = action == "unlock"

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
            return
        }
        activeActionDir = action

        val job = CoroutineScope(Dispatchers.IO).launch {
            val t0 = System.currentTimeMillis()
            val trig = if (isUnlock) "自动·走近" else "自动·离开"
            val phoneSt = CmdLogStore.phoneState(this@BleScanService)
            // 开关：走近解锁 / 离开锁车可单独关
            if (isUnlock && !com.qinl.car.pub.wui.BleRuntime.autoNear(this@BleScanService)) {
                log("走近自动解锁已关闭，跳过")
                return@launch
            }
            if (!isUnlock && !com.qinl.car.pub.wui.BleRuntime.autoFar(this@BleScanService)) {
                log("离开自动锁车已关闭，跳过")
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
            //   座椅占用闸门、媒体蓝牙仲裁、CDM 复核、bleWorthTrying 三分支、媒体蓝牙闭环重发。
            //
            // ★★★ 3.14.181（用户 2026-10-08 授权改法「B」）：**只给"走远锁车"补回一条最小判据** ——
            //   **本机与车机当前根本没连上（GATT 探针未连接）时，不试蓝牙、直接走云端**。
            //
            //   现场依据（用户控制台账）：
            //     16:47:09 锁车（自动·离开）蓝牙联动·失败 `关空调✗→熄火✗→关车窗✗→锁车✗` 123.2s · **-95 dBm**
            //   走远锁车的触发本身就是"信号衰减 / 失联"；此刻若连都没连上，蓝牙直控还要先
            //   重新建连 + 握手，弱信号下大概率失败，纯白等一次超时；而云端通道是通的 ⇒
            //   直接走云端更快、更稳（手动路径 3.14.66 早就是这条判据，本次只是把它补回自动路径）。
            //
            //   ⚠ 三重保守设计，确保不倒退：
            //     ① **只在锁车方向**（isUnlock == false）生效 —— 走近时人正在靠近、探针常在
            //        重连间隙，用连接态判会误伤"车就在跟前"的秒级解锁；
            //     ② **探针必须确实在运行**（`GattProbe.isRunning()`）才用它做判据 ——
            //        探针没跑（异常状态）时保持原行为，绝不因判据缺数据把蓝牙整条挡掉；
            //     ③ 判据与界面角标 / 手动路径同源（都是 GATT 连接态），不另起一套。
            val gattRunning = try { GattProbe.isRunning() } catch (_: Throwable) { false }
            val gattConn = try { GattProbe.isConnected() } catch (_: Throwable) { true }
            val skipBleFar = !isUnlock && gattRunning && !gattConn

            if (mac.isNotEmpty() && keyOk && !skipBleFar) {
                // 直控期间挂起靠近判定（actionBusy），避免 GATT 占用期被误判。
                beginAction()
                var bleOk = false
                var bleDetail = ""
                // ★ 3.14.150：锁车四联动开关 —— 关掉时上锁只发单条 0x07，台账/通知标签也要跟着改
                //   （再写"蓝牙联动"会让人以为空调 / 发动机 / 车窗都处理过了）。
                var lockChainOn = true
                try {
                    if (isUnlock) {
                        val r = try {
                            com.qinl.car.pub.bluetooth.BydBleSignClient.getInstance(this@BleScanService)
                                .executeSignedCommand(mac, 0x05)
                        } catch (t: Throwable) {
                            Result.failure(t)
                        }
                        bleOk = r.isSuccess && r.getOrNull()?.isNotBlank() == true
                        bleDetail = r.getOrNull() ?: r.exceptionOrNull()?.message ?: "未知"
                    } else {
                        // 自动锁车走上锁链：开关开 = 关空调 → 熄火 → 关车窗 → 锁车；关 = 只发锁车。
                        lockChainOn = CredentialManager.lockChainEnabled()
                        val oc = com.qinl.car.pub.bluetooth.BleLinkage
                            .runLockChain(this@BleScanService, mac) { m -> log("自动锁车：" + m) }
                        bleOk = oc.keyOk
                        bleDetail = oc.detail
                    }
                } finally {
                    endAction()
                }
                if (bleOk) {
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙直控成功（不发云端）")
                    ActionFeedback.report(
                        this@BleScanService, action, true, "蓝牙直控·自动",
                        "RSSI $lastRssi dBm"
                    )
                    CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                        ts = System.currentTimeMillis(), action = action,
                        cn = ActionFeedback.cn(action),
                        via = if (isUnlock) "蓝牙直控"
                        else if (lockChainOn) "蓝牙联动" else "蓝牙锁车",
                        ok = true, detail = bleDetail,
                        costMs = System.currentTimeMillis() - t0,
                        trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                    setLastReportedState(if (isUnlock) "near" else "far")
                    // 蓝牙上锁成功 → 60s 云端复核（没锁上则告警）
                    if (!isUnlock) scheduleLockVerify()
                    return@launch
                }
                log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙直控失败：" +
                    bleDetail + "，转云端兜底")
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action,
                    cn = ActionFeedback.cn(action),
                    via = if (isUnlock) "蓝牙直控·失败"
                    else if (lockChainOn) "蓝牙联动·失败" else "蓝牙锁车·失败",
                    ok = false, detail = bleDetail,
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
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
                return@launch
            }
            if (lastReportedState() == key) {
                log("云端状态未变（$key 已执行过），跳过以免重复控车")
                return@launch
            }
            lastCloudActionAt = nowMs
            reportGate(key, bleFailed = mac.isNotEmpty() && keyOk)
        }
        // 记录本链的 Job 并挂完成回调 —— 只有「自己仍是当前链」时才清方向标记。
        activeActionJob = job
        job.invokeOnCompletion {
            if (activeActionJob === job) activeActionDir = ""
        }
    }

    // ═══════════ ★★★ 3.14.130（用户 2026-10-04 需求）上锁后云端校验 + 持续告警 ═══════════
    //
    // 用户原话：「上锁完成后，云端一定要检查。除非车机不在线。只要车机在线，发出命令，
    //   1 分钟后检查一下。如果发现没有上锁成功，就发出持续的警告声，通知栏可以点击停止警告。」
    //
    // 两个 60s 定时任务：
    //   · [scheduleLockVerify] —— 上锁命令发出后的云端复核（没锁上就持续告警）。
    // 车况取不到（车机离线 / 网络不通）→ 按用户「除非车机不在线」**跳过**，不误告警。

    /** 上锁后云端复核延迟（用户定：1 分钟）。 */
    private val lockVerifyDelayMs = 60_000L

    /**
     * ★★★ 3.14.130（用户需求）：**上锁命令发出后 60s 云端复核**。
     *
     * 车机在线（`BydLocal.brief()` 能解出 `locked`）且**没锁上** → 持续告警；
     * 已锁 → 收工；取不到车况（车机离线 / 网络不通）→ 按用户「除非车机不在线」跳过。
     */
    fun scheduleLockVerify() {
        try { lockVerifyJob?.cancel() } catch (_: Throwable) {}
        lockVerifyJob = CoroutineScope(Dispatchers.IO).launch {
            delay(lockVerifyDelayMs)
            when (queryLockedFromCloud()) {
                null -> log("锁后校验：车况取不到（车机可能离线 / 网络不通）→ 不告警")
                true -> {
                    log("锁后校验：车已锁 ✓")
                    stopLockAlarm()
                }
                false -> {
                    log("锁后校验：⚠ 车仍未锁！→ 持续告警（通知栏可停）")
                    startLockAlarm()
                }
            }
        }
    }

    /** 云端查「车是否已锁」：true/false = 车机在线且拿到状态；null = 取不到（离线 / 异常）。 */
    private suspend fun queryLockedFromCloud(): Boolean? = try {
        val st = com.qinl.car.pub.byd.BydLocal.brief(force = true)
        st["locked"] as? Boolean
    } catch (t: Throwable) {
        log("锁后校验取车况异常：${t.message ?: t.javaClass.simpleName}")
        null
    }

    /** 起告警：循环铃声 + 通知栏「停止告警」（已在告警则不重复起）。 */
    private fun startLockAlarm() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(ALARM_NOTIFICATION_ID, buildLockAlarmNotification())
        } catch (t: Throwable) {
            log("告警通知发送失败：${t.message ?: t.javaClass.simpleName}")
        }
        // ★★★ 3.14.152（用户 2026-10-07：「加入锁车失败发声的开关 有些用户他不想让出声」）：
        //   铃声受开关门控 —— 静音时**只保留上面那条通知**（车没锁上的事实不能瞒着用户，
        //   否则就变成了"静音=假装锁好了"）。用户随时能在设置页把这枚开关打开。
        if (!lockAlarmSoundAllowed()) {
            log("告警：按设置静音（通知照常保留，点通知栏「停止告警」可关）")
            return
        }
        if (alarmPlayer == null) {
            try {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                if (uri != null) {
                    alarmPlayer = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        setDataSource(this@BleScanService, uri)
                        isLooping = true
                        prepare()
                        start()
                    }
                    log("告警铃声已开始（循环）")
                }
            } catch (t: Throwable) {
                log("告警铃声播放失败：${t.message ?: t.javaClass.simpleName}")
                alarmPlayer = null
            }
        }
    }

    /**
     * ★ 3.14.152：告警铃声是否允许响 —— **两个开关同时满足**才响：
     *   · 本版新增的「锁车失败告警音」（[CredentialManager.LOCK_ALARM_SOUND]），默认开；
     *   · 主页那个全局音效开关（[com.qinl.car.pub.ActionFeedback.soundEnabled]），默认开。
     * 这样 🔇 一键静音对"所有声音"都成立（符合用户直觉），
     * 而新开关让"只想干掉告警铃、保留其它操作音"的用户也能单独关。
     * 任一步读值失败 → 按**开**处理（安全类提醒不因存储故障静默失效）。
     */
    private fun lockAlarmSoundAllowed(): Boolean = try {
        com.qinl.car.pub.CredentialManager.lockAlarmSoundEnabled() &&
            com.qinl.car.pub.ActionFeedback.soundEnabled(this)
    } catch (_: Throwable) {
        true
    }

    /** 停告警：停铃声 + 撤通知。 */
    private fun stopLockAlarm() {
        try { alarmPlayer?.stop() } catch (_: Throwable) {}
        try { alarmPlayer?.release() } catch (_: Throwable) {}
        alarmPlayer = null
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(ALARM_NOTIFICATION_ID)
        } catch (_: Throwable) {}
    }

    /** 告警通知：点「停止告警」回到本服务的 [ACTION_STOP_LOCK_ALARM]。 */
    private fun buildLockAlarmNotification(): Notification {
        val i = Intent(this, BleScanService::class.java).setAction(ACTION_STOP_LOCK_ALARM)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stopPi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 2, i, flags)
        } else {
            PendingIntent.getService(this, 2, i, flags)
        }
        return NotificationCompat.Builder(this, ALARM_CHANNEL_ID)
            .setContentTitle("⚠ 车没锁上")
            .setContentText("云端复核发现车辆仍未上锁，请检查。点「停止告警」可关闭。")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "云端复核（上锁后 60 秒）发现车辆仍未上锁。\n" +
                "请手动确认车门是否锁好。\n点「停止告警」可关闭铃声与通知。"))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(0, "停止告警", stopPi)
            .build()
    }

    private fun lastReportedState(): String =
        try {
            statePrefs.getString(KEY_LAST_REPORTED_STATE, "") ?: ""
        } catch (t: Throwable) {
            ""
        }

    /** ★ 3.14.126：动作链转向时清掉「上次已上报状态」，避免新方向被「状态未变」护栏挡下。 */
    private fun lastReportedStateClear() {
        try { statePrefs.edit().remove(KEY_LAST_REPORTED_STATE).commit() } catch (_: Throwable) {}
    }

    /**
     * ★ 3.14.113：给控制记录用的**有效**信号值。
     *   真实 BLE RSSI 恒为负；-100/-127/正数都是「没扫到 / 无效哨兵」，
     *   一律记 0（界面显示成「--」），不把失真值写进台账误导判断。
     */
    private fun rssiForLog(): Int = if (lastRssi in RSSI_VALID_MIN..-1) lastRssi else 0

    /** 当前锁车阈值（走远判定线；低于它=车不在身边，蓝牙尝试没有意义） */
    private fun exitThresholdOf(): Int =
        CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)

    private fun setLastReportedState(v: String) {
        try {
            statePrefs.edit().putString(KEY_LAST_REPORTED_STATE, v).commit()
        } catch (t: Throwable) {
            log("状态记忆没能写入（不影响本次控车，但重启后可能重复上报）")
        }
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
    private suspend fun reportGate(state: String, bleFailed: Boolean = false) {
        val rssi = targetRssi
        // ★★★ 3.14.116（用户 2026-10-04 定案「关空调 → 熄火 → 关窗 → 锁车 四联动」）：
        //   自动落锁（走远）不再单发一条 lock —— 改跑云端四联动链（见 CloudLockChain）。
        //   单条 LOCKDOOR 正是用户看到的「远离自动落锁只下发一个命令」的根因。
        if (state == "far") {
            val phoneSt = CmdLogStore.phoneState(this@BleScanService)
            val t0 = System.currentTimeMillis()
            // ★ 3.14.150：受「锁车四联动」开关控制 —— 关掉时 CloudLockChain 只发一条 lock，
            //   台账 / 通知标签随之改成"云端锁车"，不再谎称"联动"。
            val lockChainOn = CredentialManager.lockChainEnabled()
            val viaTag = if (lockChainOn) "云端联动" else "云端锁车"
            val oc = com.qinl.car.pub.CloudLockChain.run { m -> log("自动锁车：" + m) }
            val good = oc.keyOk
            val d = oc.detail
            log("自动锁车 → ${if (good) "成功" else "失败"}：$d")
            // ★ 3.14.130：无论四联动整体成败都安排「锁后云端校验」—— 失败更可能真没锁上，更需要告警。
            scheduleLockVerify()
            // ★ 锁车**确认成功**才记「已锁」—— 免得没锁上却把状态记成 far，下次走远被静默跳过。
            if (good) {
                setLastReportedState("far")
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
                val d = when {
                    cancelled -> CloudCmdQueue.CANCEL_TEXT
                    detail.isNotBlank() -> detail
                    note.isNotBlank() -> "$note（${costMs}ms）"
                    ok -> "已下发云端（${costMs}ms）"
                    else -> "未执行"
                }
                // unconfirmed（已受理但没等到终态）既不是成功也不是失败 → 单独一档，别混进"成功"。
                val settled = ok && !cancelled && !note.contains("未收到车端执行确认")
                val verdict = when {
                    cancelled || !ok -> "失败"
                    settled -> "成功"
                    else -> "已下发·未确认"
                }
                log("自动$word → $verdict：$d")
                // ★ 3.14.103：只有**真的发出去了**（已受理 / 超时但已在飞）才记状态；
                //   被风控保护拦下（ok=false 且非 cancelled）**不记** —— 风控是暂时的、
                //   状态记忆是永久的；记错了，下次真需要解锁时会被这条闸门静默跳过（门打不开）。
                if (ok || cancelled) setLastReportedState(state)
                // ★ 3.14.113：云端兜底（含「蓝牙失败→云端」）同样进控制台账。
                //   ok 记 settled —— 与手动云端口径一致：未收到车端执行确认不算成功。
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action,
                    cn = ActionFeedback.cn(action), via = viaTag,
                    ok = settled, detail = d,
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
        // ★★ 3.14.32 显示层兜底：`ifBlank` 挡不住「未知」（它不是空串）——
        //   只要上游有人把状态写回「未知」，旧文案就会原样漏到通知栏/锁屏/界面。
        //   这里显式把「未知」也映射成「安全区域」，**让这个字从用户可见面上绝迹**，
        //   哪怕将来又有人误改默认值也不会再露出来。
        val st = proximityState.let { if (it.isBlank() || it == "未知") "安全区域" else it }
        // 硬阻塞优先报出来（这些状态下判定链根本不会产生动作）
        return try {
            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            when {
                mac.isEmpty() -> "$st · 未绑定车机"
                // ★ 3.14.35：权限被撤也要说清楚 —— 少了 BLUETOOTH_SCAN 时
                //   startScan 直接抛 SecurityException / onScanFailed，一条回调都没有，
                //   表现出来和「车不在附近」一模一样。
                !hasPermissions(this) -> "$st · 缺少蓝牙权限"
                // ★ 3.14.43：后台定位没给「始终允许」→ 切后台/熄屏后系统把扫描结果整个掐掉，
                //   表现就是「前台正常、一进后台就不动作」。必须在通知里把这事说破。
                !hasBackgroundLocation(this) -> "$st · 定位请设为始终允许（后台扫描必需）"
                bluetoothAdapter?.isEnabled != true -> "$st · 蓝牙已关闭"
                // ★ 3.14.79：老钥匙可用也算就绪 —— 否则登录后通知栏一直挂「钥匙未就绪」，误导。
                (!com.qinl.car.pub.bluetooth.BydBleKeyManager
                    .getInstance(this).isKeyReady &&
                    !com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()) -> "$st · 钥匙未就绪"
                else -> {
                    val avg = lastRssiAvg
                    val cur: Double? = when {
                        !avg.isNaN() -> avg
                        lastSeenAt > 0L && lastRssi >= RSSI_VALID_MIN -> lastRssi.toDouble()
                        else -> null
                    }
                    // ★★ 3.14.32（用户：「划掉后台之后就显示等待信号…」）：
                    //   没有信号值时**必须说清是「车不在附近」还是「扫描停了」** ——
                    //   原来只写「等待信号」，用户划掉后看到它无从判断正常还是坏了。
                    //   判据用 [scanIdleMs]（最后一次收到**任意** BLE 广播距今多久）。
                    when {
                        cur != null -> "$st · 信号 ${cur.toInt()} dBm · 守护中"
                        scanStalled() -> "$st · 扫描异常·正在重建 · 守护中"
                        else -> "$st · 等待车机 · 守护中"
                    }
                }
            }
        } catch (t: Throwable) {
            "$st · 守护中"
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
     * 扫描器是否已不正常（会被 [ensureScanAlive] 重建）。
     * ★ 3.14.34：除了「长时间无回调」，**注册失败**也算 —— 后者一条回调都不会来，
     *   光等 120 秒太长，而且它在通知上必须和「车不在附近」区分开。
     */
    private fun scanStalled(): Boolean = scanIdleMs() >= SCAN_STALL_MS ||
        (lastScanFailCode != 0 &&
            System.currentTimeMillis() - lastScanFailAt <= SCAN_FAIL_GRACE_MS)

    /** 一行的扫描健康描述（进通知的展开视图）。 */
    private fun scanHealthText(): String {
        // ★ 3.14.34：注册失败优先报出来 —— 这是「扫不到车」里最容易被误判成
        //   「车不在附近」的一种成因（回调一条都不来，但服务一切正常）。
        if (lastScanFailCode != 0 &&
            System.currentTimeMillis() - lastScanFailAt <= SCAN_FAIL_GRACE_MS) {
            return "扫描：注册失败（错误码 $lastScanFailCode，正在自动重建）"
        }
        if (lastScanStartAt <= 0L) return "扫描：尚未启动"
        // ★ 3.14.35：注册标记是 false ⇒ 系统压根没接受我们的扫描请求。
        //   这时无论等多久都不会有回调，和「附近没有蓝牙设备」是两码事。
        if (!scanRegistered) return "扫描：注册未生效（正在自动重建）"
        // ★★★ 3.14.36：**开扫至今一条广播都没收到** —— 必须如实说。
        //   以前靠 lastAnyCbAt 被填成 lastScanStartAt 混过去，显示成「0s 前收到」。
        if (lastAnyCbAt <= 0L) {
            val s = (System.currentTimeMillis() - lastScanStartAt) / 1000
            return "扫描：已开 ${s}s，尚未收到任何蓝牙广播"
        }
        val idle = scanIdleMs()
        return when {
            idle <= 10_000L -> "扫描：正常（${idle / 1000}s 前收到蓝牙广播）"
            // ★ 3.14.36：去掉「正常」二字 —— 半分钟收不到广播不是「正常」，
            //   写「正常」会让用户以为一切安好，从而放过真正的扫描停摆。
            idle < SCAN_STALL_MS -> "扫描：无广播（最近一次在 ${idle / 1000}s 前，附近可能没有蓝牙设备）"
            else -> "扫描：异常（已 ${idle / 1000}s 无回调，正在自动重建）"
        }
    }

    /**
     * ★ 3.14.32：通知**展开视图**（锁屏 / 下拉展开时可见）。
     *
     * 把「凭什么说后台还在工作」全部摊开：扫描健康度、上次扫到车机多久前、
     * 双进程守护是否在岗、服务已持续运行多久。
     * 这样用户划掉后台后，**看一眼通知展开就能自己判断**，不用截日志问我。
     */
    private fun notificationDetail(summary: String): String {
        val up = if (serviceStartedAt > 0L) {
            val s = (System.currentTimeMillis() - serviceStartedAt) / 1000
            when {
                s >= 3600 -> "已守护 ${s / 3600} 小时 ${(s % 3600) / 60} 分"
                s >= 60 -> "已守护 ${s / 60} 分 ${s % 60} 秒"
                else -> "已守护 ${s} 秒"
            }
        } else "已守护"
        val lastSeen = if (lastSeenAt <= 0L) {
            "车机：尚未扫到"
        } else {
            val s = (System.currentTimeMillis() - lastSeenAt) / 1000
            if (s < 60) "车机：${s}s 前扫到" else "车机：${s / 60} 分 ${s % 60} 秒前扫到"
        }
        // ★ 3.14.35：启动次数一直涨 ⇒ 进程在被反复杀死重启（保活问题，不是扫描问题）
        val boot = if (bootCount > 0) " · 第 ${bootCount} 次启动" else ""
        return buildString {
            append(summary).append('\n')
            append(scanHealthText()).append('\n')
            append(lastSeen).append('\n')
            // ★ 3.14.125：删「双进程守护」行（GuardService 已移除），改显示已守护时长。
            append("已守护：").append(up).append(boot)
            // ★★★ 3.14.36：加「电池优化」一行。
            //   用户「第 1 次启动 → 第 2 次启动」（进程被杀）的头号成因就是这个，
            //   而它**不在「权限」列表里**，光看权限页永远看不出来。必须摊在通知上。
            append('\n').append(KeepAliveHelper.statusText(this@BleScanService))
        }
    }

    private var lastNotifAt = 0L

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
        return NotificationCompat.Builder(this, CHANNEL_ID)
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
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // ★ 3.14.30：把锁屏可见性升级成 PUBLIC。
            //   lockscreenVisibility 在不同 ROM（MIUI / EMUI / ColorOS）上「原地更新旧渠道」
            //   的行为并不一致，为了一次到位，直接启用新渠道 v2，并把旧渠道删掉（避免设置里留脏项）。
            try { nm.deleteNotificationChannel("qinl_ble_service") } catch (_: Throwable) {}
            val channel = NotificationChannel(
                CHANNEL_ID, "蓝牙控车服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "BLE 信号扫描与自动控车"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC   // ★ 锁屏可见
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)

            // ★★★ 3.14.130：锁车告警渠道 —— HIGH（锁屏可见 + 可悬浮）。
            //   铃声**不用**渠道自带 sound（那样只在发通知时响一次），改由 MediaPlayer 循环播。
            val alarm = NotificationChannel(
                ALARM_CHANNEL_ID, "锁车告警",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "自动上锁后云端复核未锁上时的持续告警"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(true)
                enableVibration(true)
            }
            nm.createNotificationChannel(alarm)
        }
    }

    override fun onDestroy() {
        isRunning = false
        // 本地化：服务没了就把小爱语音的 MQTT 一起收掉（线程是 daemon，不收会一直重连）
        try { com.qinl.car.pub.cloud.BemfaMqtt.stop() } catch (_: Throwable) {}
        // 停掉扫描看门狗（Service 都没了，留着它没有意义）
        try { handler.removeCallbacks(scanWatchdog) } catch (_: Throwable) {}
        // ★ 3.14.136：反注册熄屏/亮屏广播
        try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
        scanJob?.cancel()
        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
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
                log("服务被系统回收 → 排定自动复活（2 秒后）")
                try { ServiceWatchdogReceiver.schedule(this, 2000L) } catch (_: Throwable) {}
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
