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
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
        const val ACTION_HOSTED_SCAN = "com.qinl.car.pub.HOSTED_SCAN_RESULT"

        /**
         * ★★★ 3.14.44：来自系统「配套设备」通道的唤醒 ——
         * 由 CarCompanionService.onDeviceAppeared() 发出（车机进入 BLE 范围，系统 bind 了我们）。
         * 收到它意味着两件事：车机就在旁边；而且我们是被**系统**叫起来的，
         * 手上握着 REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND 的豁免权
         * （Android 12+ 后台启动前台服务的官方豁免条件，见 AndroidManifest 注释）。
         */
        const val ACTION_CDM_WAKE = "com.qinl.car.pub.CDM_WAKE"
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
        const val SCAN_INTERVAL = 3000L  // 扫描间隔 3 秒（旧固定档，仅作兜底保留）
        const val SCAN_DURATION = 2000L  // 每次扫 2 秒

        // ★★ 3.14.26（用户 2026-09-27）动态扫描节奏：
        //   「检测到蓝牙就 200ms（或 50ms）快扫一次，检测不到就 1 秒 / 5 秒慢扫，
        //     这样信号就稳了。」
        //   为什么必须动态：旧实现固定 3 秒一轮 + 每轮夹一次 GATT 握手（数秒），
        //   实测一轮 6~10 秒 ⇒ 防抖要 3 个样本得等 30 秒；判定期内 RSSI 早翻了好几轮
        //   ⇒ 解锁/锁车来回翻烧饼（用户：「一会儿锁上了一回解开了」）。
        //   快扫把采样密度提上去，「去极值平均」才有意义。
        const val SCAN_FAST_MS = 200L        // 档0：本轮扫到目标 → 200ms 一轮
        const val SCAN_MID_MS = 1000L        // 档1：近期见过（4~40 秒内）→ 1s
        const val SCAN_SLOW_MS = 5000L       // 档2：长时间无信号 → 5s（省电）
        const val NEAR_RECENT_MS = 4000L     // 「刚刚扫到」阈值 → 快档
        const val SEEN_RECENT_MS = 40000L    // 「近期见过」阈值 → 中档

        // 短扫窗口随档位收缩：快档不能还扫 1.2 秒（那样 200ms 周期根本压不下来）
        const val QUICK_SCAN_FAST_MS = 150L
        const val QUICK_SCAN_MID_MS = 600L
        const val QUICK_SCAN_SLOW_MS = 1200L

        // ★ GATT 握手降频：握手要好几秒，快扫循环里没必要每轮都做，
        //   否则一轮被它拖长数秒 —— 快扫就废了。改成按轮数摊薄。
        //
        // ★★★ 3.14.68：15 → **100**。
        //
        // ★★★ 2026-10-01（F6 修复，纠正一处**会误导重构者的注释**）：
        //   这里原来写的是「handshakeVerified **只用于界面展示、不参与任何判定**（3.14.15 已定案）」。
        //   **这句话现在是错的。** 3.14.27 改自动锁车的通道判据时，把它引进了判定：
        //     · `:1598`  autoFar 的 bleWorthTrying —— `freshHit || handshakeVerified || lastRssi > …`
        //                （决定"走远锁车时走蓝牙还是直接云端"）
        //     · `WebBridge` 手动控车的 bleLive 门控
        //     · `WebBridge` 界面"蓝牙/云端"通道标签
        //   为什么会这样：同一份代码里留了两套互相矛盾的"事实"，这正是"越改越乱"的生成机制 ——
        //   照旧注释去重构的人会以为删掉它无副作用，实际会改掉自动锁车走哪条通道。
        //   ⚠ 结论：它**确实参与判定**（判"蓝牙通道此刻可不可用"），但**不参与远近判定**
        //     （远近只看 RSSI 样本，见 computeProximity 的 avg/阈值）。
        //   降频到 100 仍然安全：它不是唯一的通道判据，`lastFound` 由扫描回调高频维护，
        //   两者是 `或` 关系。
        const val HANDSHAKE_EVERY_N = 100L

        // ★ 解锁侧连续确认轮数：配合去极值平均，替代 3.14.14 的「一票通过」
        //   （一票通过 = 单次野值就能解锁，是翻烧饼的另一半根因）。
        const val STRONG_NEEDED = 2

        // ★ 3.14.27：样本进窗的最小间隔 —— 快档 200ms 一轮，不节流的话 3 个样本只覆盖
        //   600ms，「去极值平均」形同虚设。强制 400ms 间隔，样本窗才代表一段时间。
        const val SAMPLE_MIN_GAP_MS = 400L

        // ★★ 3.14.27（用户亲自纠正判定语义）：信号**彻底丢失**多久才算「离开」。
        //   迟滞双阈值的正确语义是「只有真实强度弱于离开阈值才算离开」，
        //   而「扫不到广播」只是**强度未知**，既不属于强也不属于弱 ——
        //   丢帧 / 遮挡 / 穿墙都会短暂扫不到，直接据此判离开就是在车里也会误锁。
        //   ⇒ 扫不到必须先熬过这个宽限期（≥ 3 个 holdSec 周期），才按「极弱」兜底处理。
        const val LOST_CONFIRM_MS = 12000L

        // ★ 3.14.14 默认阈值改用林枢同款（解锁 -70 / 锁车 -80）：
        //   用户报「走到车跟前不解锁」—— 旧默认 -60 太苛刻，车机广播穿门/口袋普遍在 -65~-75。
        //   已存过自定义值的用户不受影响（只有从未设置时才用默认值）。
        const val DEFAULT_RSSI_ENTER = -70
        const val DEFAULT_RSSI_EXIT = -80
        const val DEFAULT_DEBOUNCE = 3

        const val RSSI_INVALID = 100          // 哨兵：> 0 = 本轮没扫到真实广播
        const val QUICK_SCAN_MS = 1200L       // 拿真 RSSI 的短扫窗口

        // ★★★ 3.14.112（用户：「熄屏下怎么才能拿到蓝牙钥匙的真实信号强度」）：
        //   托管扫描命中后**主动去拿真实 RSSI** 的参数 —— 这是让「进入阈值」重新生效的关键。
        //   · 先短扫：进程刚被 PendingIntent 拉起，进程内扫描若已恢复，几百毫秒就能拿到真实广播；
        //   · 都拿不到 → 退回「命中即解锁」兜底（行为不劣于旧版）。
        // ★ 3.14.125：已删 RSSI_HANDSHAKE_ONLY（死常量）与 PROBE_TIMEOUT_MS（判定期零连接后
        //   不再连 GATT 读 RSSI，该常量在 BleScanService 侧无引用）。
        const val PROBE_SHORTSCAN_MS = 600L   // 托管命中后先短扫的窗口
        const val PROBE_MIN_GAP_MS = 2000L    // 两次短扫探测的最小间隔（防重复短扫；**不是动作冷却**）

        // ★★★ 3.14.115（用户：「车就在跟前，解完锁立马给我上锁了」＋「优先蓝牙，云端保底」）：
        //   熄屏下广播 RSSI **严重失真**（实测同一位置：熄屏 -73/-91、亮屏 -62，差十几 dB），
        //   拿它判「走远」必然误锁 ⇒ 熄屏时**弱值不作为走远依据**，只认「广播消失」；
        //   且消失之后还要**连一次车机真值复核**（连得上 = 车还在 = 不锁）。
        //   ★★★ 3.14.124（用户定案：「检测蓝牙强度根本不用连接」「连接只在执行动作时才连」）：
        //     旧版靠「消失后连一次车机真值复核」兜底 —— 那是**判定期建连**，划后台/Doze 下
        //     连接必被系统回收，判定随之失能，这正是历史「不稳」的根因。本版**判定期零连接**：
        //     广播真实性改由「扫描窗口持 WakeLock」（见 scanWakeLock）保证，走远只认广播消失。
        //   ⇒ 没有真值复核兜底了，宽限必须够长才能防「解完锁立刻又锁」⇒ 与亮屏同为 12s。
        const val LOST_CONFIRM_SCREENOFF_MS = 12000L

        // ★★★ 3.14.127（用户 2026-10-04 两次「车自己熄火」：19:43:57 / 19:49:27）：
        //   **CDM（系统配套设备）说「车机在范围」时，进程内广播消失不能当走远。**
        //   两次事件的日志都是同一个模式：
        //     · CDM 报 `★ CDM 系统唤醒：车机进入范围`（**系统蓝牙芯片级** MAC 命中 ⇒ 车机确实在广播）；
        //     · 可**进程内扫描**十几秒收不到任何帧（手机侧扫描失效）⇒ lostLong 触发 ⇒ 判「远离」；
        //     · 于是发起锁车四联动（关空调→熄火→关车窗→锁车），「熄火」就这么自己来了。
        //   CDM 是系统级命中，可信度高于「进程内扫描这段时间没回调」，故用它一票否决 lostLong。
        //   ⚠ 必须配合 [markCdmGone]：CDM 报「离开范围」立刻清零，否则车机真走了也不会锁车。
        const val CDM_PRESENCE_TRUST_MS = 90_000L

        /** CDM 最近一次报「车机在范围」的时刻（0 = 不在 / 已离开）。见 [markCdmPresent]。 */
        @Volatile
        var cdmPresentAt: Long = 0L
            private set

        /** CarCompanionService.onDeviceAppeared 调用：车机在范围（系统级命中）。 */
        fun markCdmPresent() { cdmPresentAt = System.currentTimeMillis() }

        /** CarCompanionService.onDeviceDisappeared 调用：车机已离开范围，撤销上面的信任。 */
        fun markCdmGone() { cdmPresentAt = 0L }

        // ★★★ 3.14.124：扫描窗口 WakeLock（对齐迪控 Bluekey:BleScan）。
        //   熄屏后 CPU 进 suspend 会把 BLE 广播回调延迟/丢掉、芯片托管 RSSI 被压到 -99~-105；
        //   持 PARTIAL_WAKE_LOCK 让扫描期间 CPU 不完全休眠 ⇒ 广播正常投递、RSSI 恢复真实。
        //   这是「判定期零连接」后仍能靠广播判定的前提。循环每轮续期，超时自动释放，绝不泄漏。
        const val WAKE_LOCK_SCAN_MS = 120_000L

        // ★★★ 3.14.125（方案二瘦身）：删除 HEARTBEAT_INTERVAL_MS —— 心跳看门狗已移除。

        // ★★★ 3.14.125（用户定案 · 熄屏降频）：熄屏时**只在两种确定状态**下降频省电，
        //   其余情况（正在走近 / 正在判定）一律维持原档位，绝不因为省电拖慢判定：
        //     ① 「长时间无信号」—— 人车分离，没有"要立刻解锁"的理由；
        //     ② 「解锁成功后持续处于稳定的强信号值」—— 人已上车、信号稳，无需满速扫。
        //   ⚠ 一旦「长时间无信号」突然扫到信号，必须**立即拉满** —— 这一点由 scanTier()
        //     天然保证：窗口扫命中 → markSeen() 刷新 lastSeenAt → 下一轮 tier 回到 0，
        //     降频条件不再成立（② 也要求持续强信号），于是自动切回持续扫描 + 200ms 判定。
        //   两个常量是「降频后每轮之间的等待时长」，不是动作冷却。
        const val SCREENOFF_IDLE_MS = 13_000L     // 熄屏 + 无信号：窗口扫 2s + 再等 13s ≈ 15s/轮
        const val SCREENOFF_STABLE_MS = 8_000L    // 熄屏 + 解锁后稳定强：窗口扫 2s + 再等 8s ≈ 10s/轮
        // 「稳定强信号」判据里，要求最近扫到距今不超过此值（信号还在持续来的证据）。
        const val STABLE_STRONG_FRESH_MS = 8_000L

        /**
         * ★★ 3.14.30：扫描器「疑似被系统停掉」的判定线。
         *
         * 用户报「划掉后台后保活了，但不搜索蓝牙、不发送任何东西」——
         * 那种状态有两种形态，这是第二种：scanJob 还在 while 循环里转，
         * 但系统已经把 BLE scanner 静默掐掉，**任何扫描回调都不再来**。
         * 判据 = 距最后一次收到扫描回调超过这个时长（见 [ensureScanAlive]）。
         * 带 MAC 过滤时「车不在附近」也会长时间没回调，所以重建有节流，不会抖。
         */
        const val SCAN_STALL_MS = 120 * 1000L

        /**
         * ★★ 3.14.34：**扫描注册失败**后的重建节流。
         *
         * `onScanFailed` 一旦触发，回调就一条都不会来 —— 等 `SCAN_STALL_MS` 的 120 秒太久了。
         * 失败后立刻重建通常就能好（注册超限、蓝牙栈内部错误都是重试可解的），
         * 但必须节流，否则「重建→又失败→再重建」会变成耗电死循环。
         */
        const val SCAN_REBUILD_MIN_GAP_MS = 20 * 1000L

        /** ★ 3.14.34：`onScanFailed` 之后多久内仍视为「最近失败过」（用于通知诊断显示）。 */
        const val SCAN_FAIL_GRACE_MS = 60 * 1000L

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

        // ★★★ 3.14.111（用户定案：「蓝牙解锁和落锁不需要冷却，只有云端才需要」）：
        //   这个冷却**只作用于云端兜底那一段**（蓝牙失败后才会走到）。
        //   蓝牙是实时判定 + 状态门控（已在「靠近」态就不再触发解锁），
        //   不需要、也不该用时间冷却去拖慢它。
        const val AUTO_ACTION_COOLDOWN_MS = 15000L   // 云端动作冷却 15s（防短时间重复下发）

        // ★ 3.14.111：锁车确认时长（秒）。用户定案「稳定 2 秒」——
        //   真实测到的弱信号（或扫不到熬过 LOST_CONFIRM_MS 宽限）连续稳定这么久才落锁。
        //   原来它复用样本窗大小（DEBOUNCE_COUNT=3 秒），现在与样本窗**解耦**，独立 2 秒。
        const val LOCK_CONFIRM_SEC = 2L

        // ★★★ 3.14.126（用户 2026-10-04 日志核对）—— 三层防「单帧 / 偶发弱值误锁」：
        //
        //   ① 弱帧确认数 WEAK_NEEDED：解锁侧早有 STRONG_NEEDED=2（连续 2 轮强），锁车侧却只靠
        //      「稳定 2 秒」—— 而**单个样本**就能撑起 avg，1 帧假值 + 旧值重复喂即可凑满 2 秒。
        //      这里补上对称的确认：走远必须真收到 ≥ 2 个不同的弱广播帧。
        //   ② 帧新鲜门 FRAME_FRESH_MS：判定只认「最近这段时间内收到过的新帧」。超时说明强度
        //      **未知**（不是弱）⇒ judge=null ⇒ 走 lostLong(12s) 兜底 —— 不再拿 8 秒前的
        //      旧 -82 当「现在就是弱」（这正是 19:17:12 的直接病根）。
        //   ③ 样本过期线 SAMPLE_STALE_MS：原来复用 hitFreshMs()（档1 12s，旧帧长期冒充当前信号）。
        const val WEAK_NEEDED = 2
        const val FRAME_FRESH_MS = 4000L
        const val SAMPLE_STALE_MS = 6000L

        var isRunning = false
            private set

        @Volatile
        var handshakeVerified = false
            private set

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

        // ★★★ 2026-10-04：媒体蓝牙闭环校验的后台任务（同一时刻只允许一个在跑）。
        //   新动作开始 / 新的校验启动时会 cancel 掉旧的，避免「解锁校验」与「锁车校验」叠着跑互相打架。
        @Volatile
        var mediaVerifyJob: Job? = null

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
            } catch (_: Throwable) {
            }
        }

        fun stop(ctx: Context) {
            // ★ 3.14.30：用户主动关 → 打标记，onDestroy 里不再自动复活
            userStopped = true
            try { ctx.stopService(Intent(ctx, BleScanService::class.java)) } catch (_: Throwable) {
            }
            // ★ 3.14.125：守护进程 / 心跳闹钟已随保活三件套移除，这里无需再收尾。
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
    private var hostedPi: PendingIntent? = null
    private var hostedMac: String? = null

    private val statePrefs by lazy { getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE) }
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var currentState: State = State.UNKNOWN

    // ★ 3.14.14 判定状态
    private var weakSince = 0L          // 连续弱信号起点（0 = 不在弱信号序列中）
    // ★★★ 3.14.111：蓝牙判定层的时间冷却全部移除（用户定案「蓝牙不需要冷却」）。
    //   只留一个「云端动作时间」—— 冷却只对云端兜底生效，蓝牙实时判定不吃冷却。
    private var lastCloudActionAt = 0L  // 上次**云端**动作时间（仅云端兜底冷却用）

    // ★★ 3.14.26：统一「连续越阈轮数」计数（原 foldStrong 并入此处），
    //   并新增 RSSI 样本窗 —— 去极值平均（RssiDebounce.average）的数据源。
    //   为什么要有窗：用户定的防抖语义就是「采 N 次、去掉一个最大一个最小再取平均，
    //   用平均出来的值决定进没进入 / 离没离开」。单点 RSSI 野值太常见（干扰、丢帧、
    //   路过的手机），只靠它判必然翻烧饼。
    private var strongStreak = 0        // 连续满足「平均越阈」的轮数
    private data class RssiSample(val rssi: Int, val at: Long)
    private val rssiWindow = ArrayDeque<RssiSample>()

    // ★★★ 3.14.126（用户 2026-10-04 日志核对 —— 19:17:12「-82 却锁车」误判根因）：
    //   判定链原来用「最近扫到还新不新」（hitFresh，档1 长达 12s）当作「这一轮有没有新数据」，
    //   于是**同一帧**会在 12 秒里被反复喂进样本窗 —— 17:12 日志「样本=3/3 全 -82」，
    //   实际只有 19:17:04 收过的**一帧** -82。改成帧级记账：
    //     · frameSeq        ：扫描回调每收到一帧新广播 +1（跨线程 → volatile）；
    //     · lastFrameAt     ：最近一帧的时刻（帧新鲜门基准）；
    //     · lastFedFrameSeq ：上次喂样本消费到的帧序号（同一帧只喂一次）。
    @Volatile private var frameSeq = 0L
    @Volatile private var lastFrameAt = 0L
    private var lastFedFrameSeq = -1L

    // ★ 3.14.126：弱信号「确认帧数」（对称解锁侧的 strongStreak）——
    //   走远必须真收到 ≥ WEAK_NEEDED 个**不同**的弱帧，单帧 / 重复帧不算数。
    private var weakFrames = 0
    private var lastWeakFrameSeq = -1L

    // ★★★ 3.14.126：动作链互斥 / 最新意向覆盖（见 autoAction）。
    //   · activeActionDir ：当前正在跑的链方向 "lock" / "unlock" / ""（空=无链）；
    //   · activeActionJob ：那条链的协程 Job —— 反方向新意向来时 cancel 它，
    //     云端已下的命令撤不回，但至少不再继续执行到「锁车」那一步。
    @Volatile private var activeActionJob: Job? = null
    @Volatile private var activeActionDir: String = ""

    // ★★★ 3.14.130（用户 2026-10-04 需求）上锁后云端校验 + 持续告警：
    //   · lockVerifyJob ：上锁命令发出后 60s 的「车到底锁上没有」云端复核任务；
    //   · lockRetryJob  ：媒体蓝牙仲裁「暂不锁」后的 60s 复查（人真走了就补锁）；
    //   · alarmPlayer   ：告警铃声（MediaPlayer 循环）；非空 = 告警中。
    private var lockVerifyJob: Job? = null
    private var lockRetryJob: Job? = null
    private var alarmPlayer: MediaPlayer? = null
    // ★ 3.14.27：lastSeenAt 已上移到 companion object（WebBridge 也要读），此处不再重复声明。

    enum class State { NEAR, FAR, UNKNOWN }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bm.adapter
        CredentialManager.init(this)
        // ★★★ 2026-10-04（用户要求重新加回并改造）：媒体蓝牙闭环校验。
        //   这里 init 一次拿 A2DP/HFP 的 profile proxy —— 之后 isConnectedToCar() 的查询才是同步可用的。
        CarBtSuppressor.init(this)
        //
        // ★★★ 3.14.125（方案二瘦身）：删除双进程互拉（GuardService.start + bindToGuard）。
        //   保活只保留 CDM（配套设备唤醒）+ 托管扫描 + 开机自启。
        // ★ 3.14.32：启动服务内的扫描看门狗（不依赖扫描协程，见 SCAN_WATCHDOG_MS 说明）
        serviceStartedAt = System.currentTimeMillis()
        handler.postDelayed(scanWatchdog, SCAN_WATCHDOG_MS)

        // ★★★ 3.14.38（用户：「熄屏或者划掉后台后，蓝牙照样不会扫描」）：
        //   对齐林枢 BleKeeperService.onCreate —— 它注册了 SCREEN_ON / USER_PRESENT /
        //   蓝牙 STATE_CHANGED 三个广播，**收到就立刻重新武装扫描注册**。
        //
        //   为什么这是必需品而不是加分项：
        //     国产 ROM（HyperOS / EMUI / ColorOS）在**熄屏进入后台**的瞬间，会把本进程的
        //     BLE 扫描注册静默注销 —— `scanJob` 还在 while 里转，但回调一条都不再来。
        //     此时唯一能"立刻"恢复的时机，就是**用户亮屏 / 解锁的那一刻**（人往往正好走向车）。
        //     只靠 30 秒看门狗或 60 秒心跳，等人到车边早已错过。
        //
        //   ⚠ 只能**动态注册**：`ACTION_SCREEN_ON` / `ACTION_USER_PRESENT` 不在
        //     Android 8+ 隐式广播豁免清单里，写进 Manifest 是收不到的（林枢同样是动态注册）。
        //     进程被系统杀死时，靠**托管扫描（PendingIntent）** 与 **CDM（配套设备）** 把服务拉回来
        //     （3.14.125：原先走 AlarmManager 心跳闹钟，心跳看门狗已随保活三件套移除）。
        registerWakeReceiver()

        // ★★★ 3.14.38：**服务一起来就把托管扫描注册上**。
        //   原来它只在扫描协程里注册（见 startScanning），协程没跑起来 / 被延时卡住，
        //   托管扫描就永远不存在 —— 而这正是「熄屏 + 划掉后台」下唯一还活着的扫描通道。
        ensureHostedScan()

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
            sp.edit().putInt(KEY_BOOT_COUNT, bootCount).apply()
        } catch (_: Throwable) {}
        log("服务创建（第 $bootCount 次）")
        // ★ 2026-09-29：结算上一段会话的保活在线率（服务重建 = 上一段会话结束）。
        //   与 bootCount 同一位置打点，两者合计就能看出「被杀得多不多、断了多久」。
        UptimeTracker.onProcessStart(this)
    }

    // ───────────── 3.14.38：亮屏 / 解锁 / 蓝牙开关 → 立即重新武装扫描 ─────────────

    private var wakeReceiverOn = false

    /**
     * 监听「屏幕点亮 / 用户解锁 / 蓝牙被关开」——任一发生就重建扫描注册。
     *
     * 对应林枢 BleKeeperService 的三个 intent-filter action。为什么是这三个：
     *   · `SCREEN_ON`     —— 熄屏期间被 ROM 掐掉的扫描注册，此刻必须补回来；
     *   · `USER_PRESENT`  —— 解锁后是"用户真的要用车了"的最强信号，值得多一次强制重建；
     *   · `STATE_CHANGED` —— 蓝牙被关掉再打开后，所有旧扫描注册都已失效，必须重注册
     *                       （否则表现就是"开着蓝牙却永远扫不到车"）。
     */
    private fun registerWakeReceiver() {
        if (wakeReceiverOn) return
        try {
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(wakeReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(wakeReceiver, f)
            }
            wakeReceiverOn = true
        } catch (t: Throwable) {
            log("屏幕/蓝牙状态广播注册失败（不影响托管扫描）：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    private val wakeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val a = intent?.action ?: return
            if (a == BluetoothAdapter.ACTION_STATE_CHANGED) {
                // 只有蓝牙真正「已开启」才重建 —— 关闭时的回调重建毫无意义
                val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                if (st != BluetoothAdapter.STATE_ON) return
            }
            log("📶 收到 $a → 重新武装蓝牙扫描（补托管注册 + 强制重建进程内扫描）")
            try { ensureHostedScan() } catch (_: Throwable) {}
            try { restartScanning() } catch (_: Throwable) {}
        }
    }

    // ★★★ 3.14.125（方案二瘦身）：删除双进程互拉（guardConn / bindToGuard / pullGuard / lastGuardPullAt）——
    //   GuardService 已整体移除。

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
        val isHosted = intent?.action == ACTION_HOSTED_SCAN
        // ★ 3.14.44：系统「配套设备」通道的唤醒。它和托管扫描一样属于
        //   「我们被系统从死里拉起来了」，补齐动作也一致；区别是它**没有扫描结果 extras**，
        //   所以不能走 handleHostedScanResult，而是直接发起一次靠近判定。
        val isCdmWake = intent?.action == ACTION_CDM_WAKE
        if ((isHosted || isCdmWake) && isRunning) {
            try { goForeground(notificationText()) } catch (_: Throwable) {}
            // ★★★ 3.14.38：托管扫描回调 = **系统把我们从「死」里拉起来了**的最硬证据。
            //   这一刻进程可能是刚被重建的，什么都不齐 —— 顺手补齐：
            //     · 补一次托管扫描注册（幂等，注册在就不会重复）；
            //     · bootCount 打点已在 onCreate 做过。
            // ★ 3.14.125：原先这里还要"续一次心跳闹钟"，心跳看门狗已随保活三件套移除。
            try { ensureHostedScan() } catch (_: Throwable) {}
            if (isCdmWake) {
                // ★★★ 3.14.127：CDM 是**系统蓝牙芯片级**命中 ⇒ 车机确实在广播。
                //   若此刻进程内扫描却已很久收不到任何帧，那就是**扫描注册挂了（手机侧）**，
                //   不能等 120s 看门狗 —— 立刻强制重建。这正是 19:43 / 19:49 两次
                //   「CDM 说车机在范围、进程内却判广播消失 → 误锁车」的根治点。
                val sinceFrame = if (lastFrameAt > 0L)
                    System.currentTimeMillis() - lastFrameAt else Long.MAX_VALUE
                if (sinceFrame > 15_000L) {
                    log("CDM 命中但进程内扫描 " +
                        (if (sinceFrame == Long.MAX_VALUE) "从未" else "${sinceFrame / 1000}s") +
                        " 无帧 → 强制重建扫描注册")
                    try { restartScanning() } catch (_: Throwable) {}
                }
                // 车机就在旁边，不等扫描回调：补一次扫描协程 + 立刻判定一次
                try { ensureScanAlive() } catch (_: Throwable) {}
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val a = bluetoothAdapter
                        if (a != null && a.isEnabled) evaluateProximity(a)
                    } catch (_: Throwable) {}
                }
            } else {
                CoroutineScope(Dispatchers.IO).launch { handleHostedScanResult(intent) }
            }
            return START_STICKY
        }
        val ok = hasPermissions(this)
        if (!ok) {
            log("✗ 缺少蓝牙权限，服务无法启动 —— 请到「系统设置 → 应用 → BYD 控车 → 权限」里允许「附近的设备」")
        }
            try {
            // ★ 3.14.31：不再写死/不再取裸状态词 —— 统一走实时仪表盘文本。
            //   （这两个调用点就是「通知一直显示未知」被反复重置的地方：
            //    :guard 每分钟触发一次 onStartCommand，每次都会走到这里。）
            // ★ 3.14.44：改走 goForeground()，顺手把 foregroundServiceType 显式声明上。
            goForeground(if (ok) notificationText() else "缺少蓝牙权限，已暂停")
        } catch (e: Throwable) {
            log("后台蓝牙服务没能进前台：" + (e.message ?: e.javaClass.simpleName))
            stopSelf()
            return START_NOT_STICKY
        }
        if (!ok) {
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        // ★ 3.14.30：改用幂等的 ensureScanAlive() —— 服务被系统反复拉起时
        //   绝不能因为"已经启动过"就跳过扫描（那正是「保活了但不搜蓝牙」的样子）。
        ensureScanAlive()
        // ★★★ 3.14.38：托管扫描是「熄屏 / 划掉后台」下唯一还活着的通道，
        //   每次服务被拉起都必须确认它还注册着（幂等）。
        ensureHostedScan()
        // ★ 3.14.38：亮屏/解锁广播也要确保在（服务被系统重建后动态注册会丢）。
        registerWakeReceiver()
        if (isHosted) {
            val it2 = intent
            CoroutineScope(Dispatchers.IO).launch { handleHostedScanResult(it2) }
        }
        // ★★★ 3.14.125（方案二瘦身）：删除"把守护进程叫着 + 排心跳闹钟"。
        // ★ 2026-09-29：本次心跳上报 —— 在线率统计的「进程活着」打点。
        UptimeTracker.beat(this)
        // ★★★ 3.14.44：对齐一次「配套设备」观察注册（幂等）。
        //   这是 Android 12+ 上真正让「划掉后台也能被唤醒」成立的那条通道：
        //   已关联 → 请系统继续盯着车机 MAC；未关联 → 什么都不做（界面会提示去关联）。
        //   系统可能因为用户撤销关联而丢掉注册，所以每次服务起来都确认一遍。
        try { CarCompanion.ensureObserving(this) } catch (_: Throwable) {}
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
        // 错开 300ms：蓝牙栈对「同一个扫描器刚 stop 就 start」很敏感。
        startScanning(delayMs = 300L)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // ★★ 3.14.30（用户：「我后台划掉它也要能保护」）：
        //   划掉任务时必须确保扫描协程还活着（"保活了但不搜蓝牙"就死在这一步）。
        // ★ 3.14.125（方案二瘦身）：原先还要"叫守护进程 + 排短心跳"，二者已随保活三件套移除；
        //   划掉后的复活改由托管扫描（PendingIntent）+ CDM（配套设备）两条系统级通道负责。
        log("App 已从后台划掉 → 蓝牙扫描继续保持（托管扫描 + CDM 兜底）")
        try {
            // ★★ 3.14.34：划掉任务时**强制重建一次扫描注册**。
            //   部分 ROM（华为 EMUI / 小米 HyperOS）在任务被划掉的瞬间会重置
            //   本进程的蓝牙扫描注册 —— 此时 `scanJob` 是活的、`ensureScanAlive()`
            //   会认为"扫描没问题"而放过，实际回调已经断了。
            //   这正好对应用户报的「App 打开时正常，一划掉就不正常」。
            //   `restartScanning()` 会 stopScan + 重建协程，代价只有一次重建。
            restartScanning()
            // ★★★ 3.14.38：**托管扫描必须在这里补注册**。
            //   划掉任务的瞬间，部分 ROM 会把这个进程的一切 BLE 注册（含托管扫描）一起注销，
            //   但 `hostedPi` 字段还留着旧值 —— `ensureHostedScan()` 见到 `hostedMac == mac`
            //   会直接跳过。所以这里先清掉本地记账，强制重新注册一次。
            try { hostedPi = null; hostedMac = null } catch (_: Throwable) {}
            ensureHostedScan()
            // ★★★ 3.14.125（方案二瘦身）：删除"拉守护进程 + 排 5s 心跳"（GuardService /
            //   ServiceWatchdogReceiver 已移除）。划掉后台后由**托管扫描（PendingIntent）**
            //   与 **CDM（配套设备）** 两条系统级通道负责把服务拉回来。
        } catch (t: Throwable) {
            log("划掉后台后的自动恢复没能排上：" + FriendlyError.fromException(t))
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * ★★★ 3.14.38：**托管扫描常驻注册**（幂等；任何服务启动/自检时机都该调它一次）。
     *
     * 为什么单独抽一个函数：原来托管扫描**只在扫描协程内部**注册
     * （`startScanning` 的 while 里），这意味着
     *   「协程没跑起来 / 被 delay 卡住 / 抛过异常」⇒ **托管扫描根本不存在**。
     * 而托管扫描恰恰是熄屏 + 划掉后台 + Doze 下**唯一**还能工作的扫描通道，不能有任何依赖。
     * 现在把「何时注册」与「谁在扫」彻底解耦：服务一起步、被闹钟拉起、被托管回调唤醒、
     * 划掉任务后的自愈 —— 每个时机都补一次（已在同 MAC 上注册则直接返回，无副作用）。
     */
    private fun ensureHostedScan() {
        if (!hasPermissions(this)) return
        val mac = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        } catch (_: Throwable) { "" }
        if (mac.isEmpty()) return
        if (hostedMac == mac && hostedPi != null) return
        registerHostedScan(mac)
    }

    /**
     * 系统托管扫描（照林枢 BleKeeperService）：
     * PendingIntent + ScanFilter(MAC) + FIRST_MATCH + AGGRESSIVE。
     * 匹配在蓝牙芯片做，熄屏/Doze/进程被杀都会由系统拉起本服务处理回调。
     */
    @SuppressLint("MissingPermission")
    private fun registerHostedScan(mac: String) {
        if (hostedMac == mac && hostedPi != null) return
        // ★ 3.14.38：**先取 scanner，取不到就直接返回** —— 不要先 stopHostedScan。
        //   原顺序是「先 stop 旧的、再取 scanner」：若此刻适配器刚被关掉，
        //   `bluetoothLeScanner` 为 null 会 `?: return` —— 结果是**把已有注册拆了却不重建**，
        //   凭空制造一个"托管扫描消失"的窗口。
        val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        stopHostedScan()
        try {
            val pi = PendingIntent.getForegroundService(
                this, 2002,
                Intent(this, BleScanService::class.java).setAction(ACTION_HOSTED_SCAN),
                // ★★★ 3.14.43（用户报「切后台/熄屏扫描压根不动作」的根因①）：
                //   FLAG_IMMUTABLE → **FLAG_MUTABLE**。Android 12+ 的蓝牙栈每次投递结果
                //   都要往这个 PendingIntent 里 **fillIn 扫描结果 extras**，IMMUTABLE 直接禁止
                //   fillIn ⇒ 注册时 rc=0 看似成功，但**每一次投递都在蓝牙进程里静默抛
                //   SecurityException** —— App 侧一条回调都收不到，也无任何失败痕迹。
                //   熄屏/Doze/进程被杀后唯一还能工作的通道就这样被废了。
                //   官方要求 BLE 扫描 PendingIntent 必须可变（系统要写入结果）。
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val settings = ScanSettings.Builder()
                // ★★★ 3.14.38：`BALANCED` → **`LOW_POWER`**，这是 offloaded（PendingIntent）扫描的
                //   官方推荐档，也是林枢同款（`z5 ? LOW_LATENCY : LOW_POWER`）。
                //   原因：托管的过滤与匹配由**蓝牙芯片**完成，芯片只在命中时才唤醒应用处理器。
                //   用 BALANCED 会被系统当成"应用内扫描"来调度 —— 熄屏后降级成稀疏窗口扫描，
                //   Doze 下直接停摆，表现就是用户说的「息屏后照样不扫描」。
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                // ★★★ 3.14.38：`FIRST_MATCH or MATCH_LOST` → 只留 **`FIRST_MATCH`**（林枢同款）。
                //   `MATCH_LOST` 在 offloaded 扫描下多数 ROM 不投递，或投递"空 extras"
                //   （`LIST_SCAN_RESULT` 为空）—— 拿到空回调反而可能把 RSSI 错误地刷成 -100。
                //   「走远」判定本来就该由**进程内扫描 + LOST_CONFIRM_MS 宽限**负责，
                //   托管理只接管「车到了，快把 App 叫起来」这一段。
                .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(1)
                .setReportDelay(0)
                .build()
            val filter = ScanFilter.Builder().setDeviceAddress(mac).build()
            val rc = scanner.startScan(listOf(filter), settings, pi)
            if (rc == 0 || rc == 1) {
                hostedPi = pi
                hostedMac = mac
                log("🛰️ 系统托管扫描已注册：仅匹配 " + mac.takeLast(5) +
                    "，熄屏/Doze 由系统发现并拉起（" + (if (rc == 1) "沿用系统注册" else "新注册") + "）")
            } else {
                log("⚠️ 系统托管扫描注册失败：rc=$rc（继续用轮询循环）")
            }
        } catch (t: Throwable) {
            log("⚠️ 系统托管扫描注册异常：" + (t.message ?: t.javaClass.simpleName) + "（继续用轮询循环）")
        }
    }

    private fun stopHostedScan() {
        hostedPi?.let { try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) } catch (_: Throwable) {} }
        hostedPi = null
        hostedMac = null
    }

    /** 托管扫描回调处理：把系统投递的 ScanResult 喂进同一套判定。 */
    private suspend fun handleHostedScanResult(intent: Intent?) {
        try {
            val ct = intent?.getIntExtra("android.bluetooth.le.extra.CALLBACK_TYPE", -1) ?: -1
            val list: ArrayList<ScanResult>? =
                if (Build.VERSION.SDK_INT >= 33)
                    intent?.getParcelableArrayListExtra("android.bluetooth.le.extra.LIST_SCAN_RESULT", ScanResult::class.java)
                else
                    @Suppress("DEPRECATION")
                    intent?.getParcelableArrayListExtra("android.bluetooth.le.extra.LIST_SCAN_RESULT")
            val sr = list?.firstOrNull()
            val adapter = bluetoothAdapter ?: return
            when {
                ct == ScanSettings.CALLBACK_TYPE_MATCH_LOST -> {
                    // ★ 3.14.38：托管扫描现在只注册 FIRST_MATCH（见 registerHostedScan），
                    //   正常情况下这个分支不会再被走到。即便某些 ROM 仍投递 MATCH_LOST，
                    //   也**绝不能**把 lastRssi / targetRssi 改写成 -100 ——
                    //   那等于凭空伪造一个"极弱信号"，会把「走远判定」直接点着 ⇒ 人还在车里就锁车。
                    //   真正的"走远"由进程内扫描 + LOST_CONFIRM_MS 宽限负责。
                    log("🛰️ 系统托管：收到 MATCH_LOST（仅记录，不参与判定）")
                }
                sr != null -> {
                    // ★★★ 3.14.112（用户：「熄屏下怎么才能拿到蓝牙钥匙的真实信号强度」）：
                    //   托管扫描是**蓝牙芯片级 MAC 匹配** —— 命中即「本车就在 BLE 范围」的可靠证据。
                    //   但熄屏/Doze 下芯片报的 RSSI 严重失真（实测 -99~-105），**不能**拿来判阈值；
                    //   FIRST_MATCH 又只会回调**一次**，也攒不够「连续 N 轮」。
                    //   ⇒ 命中后**主动去拿真实 RSSI**（短扫 → GATT 连接态），再按**用户的进入阈值**判。
                    val raw = sr.rssi
                    markSeen()
                    pushState()
                    log("🛰️ 系统托管：MAC 命中（芯片 RSSI=" +
                        (if (raw in -127..-1) "$raw dBm" else "$raw 无效值") + "）→ 探测真实信号强度…")
                    // 节流：短时间内重复命中不重复建连（**非动作冷却**，不影响解锁判定）。
                    val nowP = System.currentTimeMillis()
                    val real: Int? = if (nowP - lastProbeAt < PROBE_MIN_GAP_MS) {
                        log("  · 距上次探测不足 ${PROBE_MIN_GAP_MS / 1000}s，跳过探测，走兜底")
                        null
                    } else {
                        lastProbeAt = nowP
                        probeRealRssi(adapter)
                    }
                    if (real != null && real in -127..-1) {
                        // 拿到真实强度 → 注入判定链，**按进入阈值判**（够近才解锁）。
                        rssiWindow.clear()   // 清掉探测前的残留样本，避免污染判断
                        targetRssi = real
                        lastRssi = real
                        targetFound = true
                        markSeen()
                        // ★ 3.14.126：把探测到的真值也登记为一帧 —— 否则帧新鲜门（frameFresh）
                        //   会把它当「没有新数据」而不认，探测出来的真实强度反而被丢掉。
                        frameSeq++
                        lastFrameAt = System.currentTimeMillis()
                        lastFedFrameSeq = frameSeq - 1   // 让本次 evaluate 立刻消费这一帧
                        hostedHitPending = false
                        hostedProbeHit = true
                        log("  · 真实信号强度 = $real dBm → 按进入阈值判定")
                    } else {
                        // 拿不到真实强度 → 退回「命中即解锁」兜底（行为不劣于旧版）。
                        targetFound = true
                        hostedProbeHit = false
                        hostedHitPending = true
                        log("  · 拿不到真实信号强度 → 退回「命中即解锁」兜底")
                    }
                    try { evaluateProximity(adapter) } finally {
                        hostedHitPending = false
                        hostedProbeHit = false
                        // ★ 3.14.112：探测后确保**进程内扫描协程**在跑 —— 否则「命中时还差一点、
                        //   继续走近」这段就没有后续样本，永远等不到解锁。
                        //   托管命中把进程拉起来，正是重建进程内扫描的最佳时机
                        //   （注意 onStartCommand 的 isHosted 分支此前缺这一步，只有 CDM 分支有）。
                        try { ensureScanAlive() } catch (_: Throwable) {}
                    }
                }
                else -> log("🛰️ 系统托管：收到空回调 callbackType=$ct")
            }
        } catch (t: Throwable) {
            log("托管扫描回调处理异常：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * ★★★ 3.14.124（用户定案：「检测蓝牙强度根本不用连接」）：
     *   托管命中后只走**广播短扫**拿真实 RSSI —— **不再连 GATT 读 readRemoteRssi**。
     *
     *   为什么去掉 GATT 兜底：判定期建连会被系统在划后台 / Doze 下回收，判定随之失能
     *   （这是历史「不稳」的根因）。广播 RSSI 的真实性改由「扫描窗口持 WakeLock」保证
     *   （见 ensureScanWakeLock）。短扫拿不到 → 返回 null，由调用方走「命中即解锁」兜底（行为不变）。
     */
    private suspend fun probeRealRssi(adapter: BluetoothAdapter): Int? {
        val q = withContext(Dispatchers.IO) {
            try { quickScanRssi(adapter, PROBE_SHORTSCAN_MS) } catch (_: Throwable) { RSSI_INVALID }
        }
        if (q in -127..-1) {
            log("  · 短扫拿到真实广播 RSSI = $q dBm")
            return q
        }
        log("  · 短扫未拿到广播 RSSI → 走「命中即解锁」兜底（不再连 GATT 探测）")
        return null
    }

    // ★★★ 3.14.124（用户定案）：
    //   `maybeFarConfirm`（熄屏「走远」真值复核 —— 连一次车机）已**删除**。
    //   它属于「判定期建连」：划后台 / Doze 下连接会被系统回收 ⇒ 判定随之失能。
    //   走远判定改为**纯广播**：「广播消失 + LOST_CONFIRM_SCREENOFF_MS(12s) 宽限」，
    //   见 evaluateProximity 的 ④ 段。广播真实性由扫描窗口 WakeLock 保证。

    @SuppressLint("MissingPermission")
    private fun startScanning(delayMs: Long = 0L) {
        if (!hasPermissions(this)) {
            log("缺少蓝牙权限")
            return
        }
        // ★ 3.14.30：幂等 —— 原来每次调用都会新建一个 scanJob，
        //   服务被系统反复拉起时会叠出好几条扫描协程（重复扫描、互相抢回调）。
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
        // ★★★ 3.14.36（用户 22:33 截图核对）：这里**绝对不能**把 lastAnyCbAt 填成 lastScanStartAt。
        //
        //   填了之后，「从开扫到现在一条广播都没收到」会被算成「0 秒前刚收到」——
        //   通知上就写成「扫描：正常（41s 内无广播，附近可能没有蓝牙设备）」，
        //   把最该报警的状态伪装成最健康的样子。
        //   更迷惑的是它会和「已守护 41 秒」显示成两个一模一样的数字（用户截图上就是），
        //   看着像巧合，实际是同一个来源 —— 都是 lastScanStartAt。
        //
        //   保持 0 ⇒ 由 scanHealthText() 的「尚未收到任何蓝牙广播」分支如实报出来。
        scanJob = CoroutineScope(Dispatchers.IO).launch {
            // ★★★ 3.14.36：重建时错开一点再 startScan，避开蓝牙栈对「刚 stop 就 start」的敏感期。
            //   注意延时必须在幂等检查**之后**（已经在前面判过 scanJob），所以这里直接睡。
            if (delayMs > 0L) delay(delayMs)
            var round = 0L
            while (isActive) {
                // ★ 3.14.124：**熄屏才持锁**（每轮续期）—— 亮屏时 CPU 本就活跃、广播正常，
                //   无需 WakeLock；熄屏时才需要它让广播继续投递（替代旧的 GATT 真值探测）。
                // ★ 3.14.125：先算出本轮是否降频（基于上一轮状态）；降频轮会在 delay 期间放锁让 CPU 能睡。
                val throttled = screenOffThrottle()
                if (screenOn()) releaseScanWakeLock() else ensureScanWakeLock()
                try {
                    val targetMac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
                    if (targetMac.isNotEmpty() && hostedMac != targetMac) registerHostedScan(targetMac)
                    val keyMgr = com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(this@BleScanService)
                    // ★ 3.14.79：老钥匙（账号+密码）也算就绪 —— 否则登录后界面/扫描全按「钥匙未就绪」走。
                    val keyReady = keyMgr.isKeyReady ||
                        com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()

                    if (targetMac.isNotEmpty() && keyReady) {
                        // ★★ 3.14.26 动态节奏：按「上一次扫到目标距今多久」决定本轮档位
                        val tier = scanTier()

                        // ① 采样
                        //   ★★ 3.14.27 快档改「持续扫描」：原来每轮 startScan+sleep(150ms)+stopScan，
                        //     即每秒 5 次启停 —— Android BLE 栈会限流/丢回调，实测大量轮次根本扫不到，
                        //     于是 lastSeenAt 变旧 → 被判「无信号」→ 人在车里也被判走远 → 误锁车。
                        //     改成检测到信号后**一直扫、不 stop**，callback 持续刷新 RSSI，
                        //     主循环只每 200ms 读一次快照做判定。省电由退出快档时 stop 保证。
                        // ★★★ 3.14.34：**扫描常开**，档位只调「判定频率」，不再启停扫描。
                        //
                        //   原来 tier != 0 时切回短窗扫描（窗口 150 / 600 / 1200ms +
                        //   间隔 1s / 5s），占空比只有 3%~19%。而车机广播间隔本身就有
                        //   1~2 秒（车机省电时更长）—— 于是：
                        //     **错过一次 → lastSeenAt 变旧 → 掉档 → 窗口更短/间隔更长
                        //       → 更容易错过 → 掉到最低档**，形成死亡螺旋。
                        //
                        //   这正好解释用户 2026-09-27 的现象：
                        //     「App 打开时通知正常，一划掉就不正常」——
                        //     界面开着时 lastSeenAt 常年新鲜（tier0，持续扫）；
                        //     一划到后台，只要断一次就再也爬不回 tier0，最后稳定在
                        //     「等不到信号」，通知写「等待车机」，看着像车不在附近。
                        //
                        //   ⇒ 现在扫描**永远开着**（BALANCED，约 50% 占空），
                        //     tier 只决定 `delay()` 长短与判定频率（省电改从这里省）。
                        //     `ensureContinuousScan` 本身是幂等的，重复调用无害。
                        //
                        // ★★★ 3.14.111 省电（用户：「还要省电」）：
                        //   持续扫描是 `LOW_LATENCY`（接近 100% 占空），最费电。**人车分离**
                        //   （久无信号，tier=2）时没有"要立刻解锁"的理由，没必要一直满占空扫。
                        //   ⇒ tier≤1（近期见过车）保持持续扫描；tier=2 退出，改低频窗口扫。
                        //   车一靠近：托管扫描（芯片级、超低功耗）会先命中 → 一票通过；
                        //   或窗口扫发现后立刻切回持续扫描。灵敏与省电各守一段。
                        // ★★★ 3.14.125（熄屏降频）：降频轮改用低功耗窗口扫，不再 LOW_LATENCY 满占空；
                        //   非降频时维持原逻辑（tier≤1 持续扫，tier=2 窗口扫）。
                        if (!throttled && tier <= 1) {
                            ensureContinuousScan(adapter)
                        } else {
                            lowPowerWindowScan(adapter)
                        }

                        // ★★★ 3.14.124（用户定案：「连接只需要在执行动作的时候才连接」）：
                        //   这里原来每 HANDSHAKE_EVERY_N 轮做一次 GATT 加签握手（verifyVehicleHandshake），
                        //   属于**判定期的周期性连接** —— 与「判定靠广播、连接只服务动作」冲突，已删除。
                        //   `handshakeVerified`（界面「蓝牙通道可用」标签 + 锁车走蓝牙还是云端的判据之一）
                        //   改由**广播新鲜度**驱动，见 evaluateProximity 里的赋值。
                        //   ⚠ 首次「认车」（autoLearn）仍保留一次握手 —— 那是绑定动作，不是周期判定。

                        // ③ 判定：内部按 lastSeenAt 新鲜度喂样本，用「去极值平均」决定状态
                        evaluateProximity(adapter)
                        pushState()

                        // ④ 动态间隔：检测到 → 200ms；刚丢失（近期见过）→ 1s；久无信号 → 5s
                        //   ★ 3.14.125：熄屏降频轮额外拉长（无信号 / 解锁后稳定强），其余不变。
                        round++
                        delay(nextDelayMs(throttled))
                        // 降频轮：窗口扫已结束 → 放掉扫描 WakeLock，让 CPU 在长间隔里真正睡下去。
                        if (throttled) releaseScanWakeLock()
                    } else {
                        stopContinuousScan(adapter)
                        // 钥匙未就绪时，常规低功耗短扫
                        val scanner = adapter.bluetoothLeScanner
                        if (scanner != null) {
                            val settings = ScanSettings.Builder()
                                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                                .setReportDelay(0)
                                .build()
                            resetCandidate()
                            try {
                                scanner.startScan(inAppFilters(), settings, scanCallback)   // ★ 3.14.43 挂 MAC 过滤
                            } catch (_: Exception) {}
                            delay(SCAN_DURATION)
                            try {
                                scanner.stopScan(scanCallback)
                            } catch (_: Exception) {}
                            autoLearn()
                            evaluateProximity(adapter)
                        }
                        delay(SCAN_SLOW_MS)
                    }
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

    // ★★★ 3.14.97：靠近诊断日志的限频水位（见 evaluateProximity）。
    //   原来是 0 条 RSSI 日志 —— 「走到车边不解锁」时无从判断是收不到广播还是 RSSI 不够。
    // ★ 5 秒一条：够看清「广播到达间隔」，长期常驻也不会把日志写爆。
    private var lastProxDiagAt = 0L
    private val PROX_DIAG_MS = 5000L

    // ★★★ 3.14.111：托管扫描「一票通过」标志 —— 芯片命中（MAC 匹配）时置 true，
    //   evaluateProximity 见它跳过「连续 N 轮确认」和 RSSI 阈值，直接判靠近 → 立即解锁。
    //   用完立即复位（caller 用 try/finally 包住 evaluateProximity）。
    @Volatile private var hostedHitPending = false

    // ★★★ 3.14.112：托管命中**且已探测到真实 RSSI** —— 与 hostedHitPending 的区别：
    //   · hostedHitPending：命中但拿不到真实强度（兜底）→ 命中即算强，直接解锁；
    //   · hostedProbeHit  ：命中且拿到真实强度 → 免「连续 N 轮」，但**仍按进入阈值判**（够近才解锁）。
    @Volatile private var hostedProbeHit = false

    // 上一次「真实 RSSI 探测」的时刻（防重复建连的节流，**非动作冷却**）。
    private var lastProbeAt = 0L

    // ★★★ 3.14.124：扫描窗口 WakeLock —— 对齐迪控（Bluekey:BleScan）。
    //   熄屏后 CPU 进 suspend 会把 BLE 广播回调延迟/丢掉、芯片托管 RSSI 被压到 -99~-105；
    //   持 PARTIAL_WAKE_LOCK 让扫描期间 CPU 不完全休眠 ⇒ 广播正常投递、RSSI 恢复真实。
    //   这是「判定期零连接」后仍能靠广播判定的前提。循环每轮续期，超时自动释放，绝不泄漏。
    private var scanWakeLock: android.os.PowerManager.WakeLock? = null

    private fun ensureScanWakeLock() {
        try {
            if (scanWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
                scanWakeLock = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK, "qinl:BleScan"
                ).apply { setReferenceCounted(false) }
            }
            scanWakeLock?.let { if (!it.isHeld) it.acquire(WAKE_LOCK_SCAN_MS) }
        } catch (_: Throwable) {}
    }

    private fun releaseScanWakeLock() {
        try { scanWakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
    }

    // ★★★ 3.14.124：`farChecking` / `farConfirmed` / `farCheckAt` 随 maybeFarConfirm 一并删除
    //   （熄屏走远不再做 GATT 真值复核，只认广播消失）。

    /** 屏幕是否亮着（亮屏广播可信、熄屏失真）。拿不到状态就按亮屏处理（退回原逻辑，求稳）。 */
    private fun screenOn(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive ?: true
    } catch (_: Throwable) {
        true
    }

    /**
     * ★★★ 3.14.43（用户报「切后台/熄屏扫描压根不动作」的根因③）：
     * 进程内扫描原来**全部无过滤**（`startScan(null, …)`）——
     * Android 的硬规则：**熄屏后无过滤扫描一律不投递结果**（防应用后台探测位置）。
     * 也就是说熄屏状态下进程内这条通道本来就是死的，全部指望托管扫描；
     * 而 MAC 已知时挂上 `ScanFilter(地址)`，**有过滤的扫描熄屏仍会正常回调**。
     * ⇒ MAC 已知就一律带过滤；只有还没学到 MAC 的学习阶段才保持无过滤（前台使用）。
     */
    private fun inAppFilters(): List<ScanFilter>? {
        val mac = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        } catch (_: Throwable) { "" }
        return if (mac.isNotEmpty()) {
            listOf(ScanFilter.Builder().setDeviceAddress(mac).build())
        } else null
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
        evaluateProximity(adapter)
    }

    /**
     * 「这一轮算不算还有信号」的新鲜度窗口（按档位放宽）。
     *
     * ★★ 3.14.27 调大（原 1500/3000/8000）：BLE 广播间隔本身就有 1~2 秒（车机不一定
     *   每 200ms 播一次），窗口比广播间隔还短 ⇒ 大量轮次「明明在附近却 hitFresh=false」
     *   ⇒ 样本断供、被判无信号 ⇒ 人在车里也被判走远误锁车。
     *   放到「快档 4 秒」可以覆盖 1~2 秒的广播间隔 + 丢帧抖动，信号连续性判得住。
     *   它同时是 [staleWindowMs]（样本过期线）的唯一基准。
     *   ⚠ 它**不再**参与「是不是无信号」的判定 —— 那个由 [LOST_CONFIRM_MS] 兜底
     *     （用户 2026-09-27 纠正：中间段不做动作，没扫到 ≠ 离开）。
     */
    private fun hitFreshMs(): Long = when (scanTier()) {
        0 -> 4000L
        1 -> 12000L
        else -> 30000L
    }

    /** 当前扫描档位：0=快（刚刚扫到）/ 1=中（近期见过）/ 2=慢（久无信号）。 */
    private fun scanTier(): Int {
        val now = System.currentTimeMillis()
        val since = if (lastSeenAt > 0L) now - lastSeenAt else Long.MAX_VALUE
        return when {
            since <= NEAR_RECENT_MS -> 0
            since <= SEEN_RECENT_MS -> 1
            else -> 2
        }
    }

    /** 短扫窗口（按档位收缩：快档 150ms，否则 200ms 周期压不下去）。 */
    private fun quickWindowFor(tier: Int): Long = when (tier) {
        0 -> QUICK_SCAN_FAST_MS
        1 -> QUICK_SCAN_MID_MS
        else -> QUICK_SCAN_SLOW_MS
    }

    /** 轮间等待（检测到蓝牙 → 200ms 快扫；检测不到 → 1s / 5s 慢扫）。 */
    private fun intervalFor(tier: Int): Long = when (tier) {
        0 -> SCAN_FAST_MS
        1 -> SCAN_MID_MS
        else -> SCAN_SLOW_MS
    }

    // ───────── ★★★ 3.14.125（用户定案）熄屏降频 ─────────

    /**
     * 熄屏时本轮是否降频。
     *
     * 用户原话：「息屏可以做降频，但是仅限于没有信号、或者解锁成功后一直处于稳定的强信号值
     *   这两个状态。一旦长时间无信号突然扫描到信号，必须拉满。」
     *
     * ⇒ 只有两种状态允许降频：
     *   ① 「长时间无信号」= scanTier()>=2（人车分离，没有"要立刻解锁"的理由）；
     *   ② 「解锁成功后持续稳定强信号」= stableStrongHold()（人已上车，信号稳）。
     * 其余（正在走近 / 判定中 / 亮屏）一律返回 false，绝不降频。
     *
     * ⚠ "突然扫到信号必须拉满"由 scanTier() 保证：窗口扫命中 → markSeen() → 下一轮 tier 回 0，
     *   本函数随之返回 false → 恢复持续扫描 + 200ms 判定。
     */
    private fun screenOffThrottle(): Boolean {
        if (screenOn()) return false
        if (scanTier() >= 2) return true            // ① 长时间无信号
        return stableStrongHold()                    // ② 解锁成功后稳定强信号
    }

    /**
     * 「解锁成功后一直处于稳定的强信号值」判据。
     *
     * · currentState == NEAR：已判定靠近（解锁已触发且尚未走远）；
     * · 最近扫到距今 ≤ [STABLE_STRONG_FRESH_MS]：信号确实还在持续来；
     * · 近期样本**全部** ≥ 进入阈值：是真"稳定强"，不是刚好卡线或掉进了迟滞中间段。
     * 三者同时成立才降频 —— 一旦信号变弱/丢失，任一条不成立，立刻退出降频（准备走远判定）。
     */
    private fun stableStrongHold(): Boolean {
        if (currentState != State.NEAR) return false
        val now = System.currentTimeMillis()
        if (lastSeenAt <= 0L || now - lastSeenAt > STABLE_STRONG_FRESH_MS) return false
        val enter = CredentialManager.getInt(CredentialManager.RSSI_ENTER, DEFAULT_RSSI_ENTER)
        val recent = rssiWindow.filter { now - it.at <= staleWindowMs() }
        if (recent.size < 2) return false
        return recent.all { it.rssi >= enter }
    }

    /**
     * 本轮扫描结束后到下轮的等待时长。
     * · 非降频 → 原动态档位（快 200ms / 中 1s / 慢 5s），与熄屏降频前完全一致；
     * · 降频 → 无信号用 [SCREENOFF_IDLE_MS]，解锁后稳定强用 [SCREENOFF_STABLE_MS]。
     */
    private fun nextDelayMs(throttled: Boolean): Long {
        if (!throttled) return intervalFor(scanTier())
        return if (scanTier() >= 2) SCREENOFF_IDLE_MS else SCREENOFF_STABLE_MS
    }

    /**
     * 自动认车：把本轮扫描里信号最强的比亚迪设备拿去跑一次真实数字加签握手，
     * 握手通过才把 MAC 落库（密码学证明，不会认错车）。
     */
    @SuppressLint("MissingPermission")
    private fun autoLearn() {
        if (CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()) return
        val mac = candMac
        if (mac.isEmpty() || candRssi < -70) return
        val keyMgr = com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(this)
        // ★ 3.14.79：老钥匙可用也要认车 —— 认车的握手本来就走 legacy 帧，与 dk 无关。
        if (!keyMgr.isKeyReady && !com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()) return
        log("发现疑似车钥匙 ${candName.ifBlank { mac }}（$candRssi dBm），正在握手确认…")
        val ok = try {
            val sc = com.qinl.car.pub.bluetooth.BydBleSignClient.getInstance(this)
            kotlinx.coroutines.runBlocking { sc.verifyVehicleHandshake(mac) }.getOrDefault(false)
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            CredentialManager.put(CredentialManager.BLE_TARGET_MAC, mac)
            CredentialManager.put(CredentialManager.BLE_WATCH_MAC, mac)
            CredentialManager.put(
                CredentialManager.BLE_TARGET_NAME,
                if (candName.isNotEmpty() && candName != "未知") candName else "BYD 车钥匙"
            )
            // ★ 本地化：原来这里还会 `BleKeySync.syncUp()` 把钥匙上传到服务器托管，
            //   服务器整条砍掉后这步没有落点了（托管功能已移除），直接删掉。
            log("✓ 握手通过，已自动绑定车钥匙（$mac）—— 以后无需任何配置")
        } else {
            log("握手未通过，暂不绑定（可能不是本车）")
        }
    }

    private var targetRssi: Int = -100
    private var targetFound = false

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
            val targetName = CredentialManager.get(CredentialManager.BLE_TARGET_NAME, "")

            if (targetMac.isNotEmpty()) {
                val macMatch = mac.equals(targetMac, ignoreCase = true)
                val nameMatch = targetName.isNotEmpty() && name.contains(targetName, ignoreCase = true)
                if (!macMatch && !nameMatch) return
            } else {
                val looksByd = com.qinl.car.pub.bluetooth.BydBleSignClient.looksLikeBydCar(
                    name,
                    result.scanRecord?.serviceUuids?.map { it.uuid },
                    result.scanRecord?.manufacturerSpecificData?.let { d ->
                        (0 until d.size()).map { d.keyAt(it) }
                    }
                )
                if (!looksByd) return
                noteCandidate(mac, name, rssi)
            }

            // ★ 3.14.111：真实 BLE RSSI 恒为负；127/正数/0 都是无效哨兵（曾被当超强信号误解锁）。
            // ★★★ 3.14.126：同时记「新帧」—— frameSeq / lastFrameAt 是判定链判断
            //   「这一轮到底有没有收到新数据」的唯一依据（见 evaluateProximity 的喂样本条件与帧新鲜门）。
            if (rssi in -127..-1) {
                targetRssi = rssi; lastRssi = rssi
                frameSeq++
                lastFrameAt = System.currentTimeMillis()
            } else { targetRssi = RSSI_INVALID }
            targetFound = true
            // ★ 3.14.27：记录「最近一次真命中」的时刻 —— 判定链的新鲜度基准，
            //   也是「人在不在附近」的唯一可信依据（见 evaluateProximity）。
            //   ⚠ 这里**不再 pushState()**：持续扫描时 callback 会每几十~几百毫秒回调一次，
            //     逐个推送会把 WebView 打爆；改由主循环每轮统一推一次。
            markSeen()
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
            lastScanFailCode = errorCode
            lastScanFailAt = System.currentTimeMillis()
            lastAnyCbAt = 0L
            val why = when (errorCode) {
                2 -> "注册超限（系统同时只允许 5 个扫描）或权限不足"
                3 -> "蓝牙栈内部错误"
                4 -> "硬件不支持该扫描参数"
                5 -> "蓝牙硬件资源耗尽"
                else -> "未知错误"
            }
            log("✗ 蓝牙扫描注册失败（errorCode=$errorCode，$why）→ 稍后自动重建")
        }
    }

    /**
     * ★★★ 3.14.131：**短扫/探测专用的独立回调**（与主扫描 `scanCallback` 彻底隔离）。
     *
     *   为什么必须独立（这是「扫描：注册未生效（正在自动重建）」死循环的根因）：
     *   `probeRealRssi → quickScanRssi` 原来复用**持续扫描同一个** `scanCallback` 实例做短扫。
     *   持续扫描在跑时（continuous=true），用同一实例 + 相同 filter/settings 再 `startScan`
     *   ⇒ 系统回 `onScanFailed(SCAN_FAILED_ALREADY_STARTED=1)`；且短扫结尾的
     *   `stopScan(scanCallback)` 会把**持续扫描**一起停掉，但 `continuous` 标志没清
     *   ⇒ `ensureContinuousScan` 见 continuous==true 直接 return ⇒ 进程内扫描**永久失能**。
     *   独立实例后：短扫只 stop 自己，主扫描（无论是窗口扫还是持续扫）完全不受影响；
     *   也不会再触发 errorCode=1。探测失败就返回 [RSSI_INVALID]，由调用方走兜底。
     */
    @Volatile private var probeScanCallback: ScanCallback = buildProbeScanCallback()
    private var probeFound = false
    private var probeRssi = RSSI_INVALID

    private fun buildProbeScanCallback(): ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            // filter 已挂目标 MAC（inAppFilters）；这里只认有效 RSSI，不碰主回调的
            // targetFound/targetRssi（避免与持续扫描的 onScanResult 争同一份状态）。
            val r = result.rssi
            if (r in -127..-1) { probeRssi = r; probeFound = true }
        }
        override fun onScanFailed(errorCode: Int) {
            // 短扫失败无妨：主扫描不受影响，本轮探测拿不到真值 → 调用方走兜底，不重建。
            log("· 短扫注册失败（errorCode=$errorCode）→ 本轮探测走兜底")
        }
    }

    /**
     * 短扫一次 BLE，拿真实广播 RSSI。
     * @param windowMs 扫描窗口：快档 150ms / 中档 600ms / 慢档 1200ms（由 [quickWindowFor] 给）。
     *                 窗口越短 → 采样越快，但单轮命中率越低；快档靠高频重复弥补。
     * @return 真实 RSSI；本轮没扫到任何匹配广播时返回 [RSSI_INVALID]
     */
    private fun quickScanRssi(adapter: BluetoothAdapter, windowMs: Long = QUICK_SCAN_MS): Int {
        val scanner = adapter.bluetoothLeScanner ?: return RSSI_INVALID
        // ★ 3.14.131：改用独立 probeScanCallback —— 绝不复用/停掉主扫描的 scanCallback。
        probeFound = false
        probeRssi = RSSI_INVALID
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setReportDelay(0)
            .build()
        return try {
            scanner.startScan(inAppFilters(), settings, probeScanCallback)   // ★ 3.14.43 挂 MAC 过滤
            Thread.sleep(windowMs)
            try { scanner.stopScan(probeScanCallback) } catch (_: Exception) {}
            if (probeFound) probeRssi else RSSI_INVALID
        } catch (_: Exception) {
            try { scanner.stopScan(probeScanCallback) } catch (_: Exception) {}
            RSSI_INVALID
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
     * 现在：快扫 200ms（见 [SCAN_FAST_MS]）+ 去极值平均 + 解锁侧连续 [STRONG_NEEDED] 轮确认。
     *
     * 保留的护栏：状态门控（已在「靠近」态不重复解锁）+ 控车期间挂起判定（actionBusy）。
     * ★ 3.14.111：蓝牙侧时间冷却全部移除；冷却只保留在云端兜底（见 autoAction）。
     */
    private fun evaluateProximity(adapter: BluetoothAdapter) {
        // ★★ 3.14.29：蓝牙直控执行中 → 扫描被 GATT 连接抢占，本轮数据不可信，直接跳过判定。
        //   （用户截图：解锁后立刻锁车，就是这段占用期被当成了「信号丢失」。）
        if (actionBusy) {
            log("蓝牙直控执行中，本轮判定跳过（扫描被 GATT 占用，数据不可信）")
            return
        }
        val now = System.currentTimeMillis()
        val enterThreshold = CredentialManager.getInt(CredentialManager.RSSI_ENTER, DEFAULT_RSSI_ENTER)
        val exitThreshold = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)
        val windowSize = CredentialManager.getInt(CredentialManager.DEBOUNCE_COUNT, DEFAULT_DEBOUNCE)
            .coerceIn(1, 8)
        // ★ 3.14.111：锁车确认时长与样本窗解耦，固定 2 秒（用户定案「稳定 2 秒」）。
        val holdSec = LOCK_CONFIRM_SEC

        // ① 喂样本窗：**按 lastSeenAt 的新鲜度**判断「这一轮有没有新命中」。
        //   ⚠ 不能再用 targetFound —— 持续扫描下 callback 会把它一直置为 true，
        //     信号真丢了它也还是 true（3.14.27 踩到，会导致人走远了还当在附近）。
        //   ⚠ 也不能在这里回写 lastSeenAt（它由 callback 维护），否则「信号已丢」会被自己刷成新鲜。
        val hitFresh = lastSeenAt > 0L && (now - lastSeenAt) <= hitFreshMs()
        // ★★★ 3.14.126：只在**真收到新广播帧**时才喂样本。
        //   旧逻辑拿 hitFresh（「最近扫到是否在 N 秒内」，档1 高达 12s）当「本轮有没有新数据」——
        //   同一帧会在 N 秒里被反复喂 ⇒ 制造「3 个样本 = 3 帧」的假象
        //   （19:17:12 实际只有 19:17:04 那一帧 -82，却被喂成样本 3/3 全 -82）。
        //   改用帧序号：同一帧只消费一次（lastFedFrameSeq）。
        val hasNewFrame = frameSeq != lastFedFrameSeq
        // ★ 3.14.27：采样节流 —— 快档 200ms 一轮，若每轮都灌样本，3 个样本只覆盖 600ms，
        //   去极值平均等于没有。强制两次样本间隔 ≥ SAMPLE_MIN_GAP_MS，样本窗才代表一段时间。
        val lastSampleAt = rssiWindow.lastOrNull()?.at ?: 0L
        if (hasNewFrame && hitFresh && targetRssi != RSSI_INVALID && targetRssi > -100 &&
            (now - lastSampleAt) >= SAMPLE_MIN_GAP_MS) {
            rssiWindow.addLast(RssiSample(targetRssi, now))
            lastFedFrameSeq = frameSeq        // 这一帧已消费，不再重复喂
        }
        while (rssiWindow.size > windowSize) rssiWindow.removeFirst()

        // 剔除过期样本（★ 3.14.126：过期线独立为 SAMPLE_STALE_MS，不再随档位放宽到 12/30 秒）
        val staleMs = staleWindowMs()
        val fresh = rssiWindow.filter { now - it.at <= staleMs }
        val avg = RssiDebounce.average(fresh.map { it.rssi })
        val avgTxt = avg?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "--"

        // ★★★ 3.14.97（用户：「蓝牙靠近控制功能检测不灵敏」）：**靠近诊断**日志。
        //   此前整条判定链一行 RSSI 都不打 ⇒ 真机上「走到车边不解锁」时，分不清是
        //     ⓐ 压根没收到广播（扫描没投递 / 车机播得太稀）、
        //     ⓑ 收到了但 RSSI 没到进入阈值、
        //     ⓒ 扫描被 GATT 占用而跳过判定。
        //   这里限频 3 秒一条，把判断所需的四项事实并排打出来：
        //     扫描档位 / 最近一次扫到距今 / 瞬时 RSSI / 去极值平均 / 样本窗 / 双阈值 / 当前状态
        //   ⇒ 下次实测只看这一行就能定位，不用再猜。正常解锁时它也不会刷屏。
        if (now - lastProxDiagAt >= PROX_DIAG_MS) {
            lastProxDiagAt = now
            val sinceSeen = if (lastSeenAt > 0L) "${(now - lastSeenAt) / 1000}s" else "从未"
            log("靠近诊断[档${scanTier()}] 最近扫到=${sinceSeen}前" +
                "｜瞬时=" + (if (targetRssi == RSSI_INVALID || targetRssi <= -100) "无" else "${targetRssi}dBm") +
                "｜平均=${avgTxt}dBm｜样本=${rssiWindow.size}/$windowSize" +
                "｜阈值 进${enterThreshold}/离${exitThreshold}｜状态=$currentState")
        }

        // ② 暴露给界面：**平均值**驱动动画（瞬时值抖，平均值稳）
        lastRssiAvg = avg ?: Double.NaN
        // ★ 3.14.27：found 必须叠加「信号新鲜」—— 持续扫描下 targetFound 会滞留为 true，
        //   信号早丢了界面还显示「已扫到」，两个状态量就对不上了。
        lastFound = targetFound && hitFresh
        // ★★★ 3.14.124：通道可用性改由**广播新鲜度**驱动（不再靠判定期的周期 GATT 握手）。
        //   语义 = 「最近扫到过本车广播」⇒ 蓝牙通道此刻可用。供界面标签与锁车通道决策使用。
        handshakeVerified = lastFound

        // ★★★ 3.14.27（用户 2026-09-27 亲自纠正，这是判定语义的最终定案，别再改回去）：
        //
        //   **迟滞双阈值（hysteresis）—— 三段，中间段什么都不做：**
        //     · 强 —— 实测强度 **≥ 进入阈值**（默认 -70）  → 判「靠近」→ 解锁
        //     · 弱 —— 实测强度 **≤ 离开阈值**（默认 -80）  → 判「离开」→ 锁车
        //     · 中间段（-80 与 -70 之间）                  → **不做任何动作**，保持现状
        //
        //   用户原话：「锁车是离开以后的那半段，信号比离开阈值还要弱的后半段才判定为离开；
        //             解锁是信号强度高于设定的进入阈值；中间那一段不做任何动作。」
        //
        //   ❌ 之前错在哪：把「这一轮没扫到广播」直接塞进离开判定（`noSignal`），
        //      等价于「没到进入阈值就算准备离开」—— 中间段被整个跳过。
        //      而「没扫到」只是**强度未知**，不是「弱」；结果是人在车里（信号 -38）
        //      只要偶尔丢几帧就被判走远 → 界面「已远离」+ 误锁车。
        //
        //   ✅ 现在：判「弱」只认**真实测到的强度越阈**；
        //      「完全扫不到」单独走 [LOST_CONFIRM_MS] 宽限，丢够久才按极弱兜底。
        //
        //   判定值：优先用去极值平均；样本窗还没攒够时退回最近一次实测值（同样是真扫到的）。
        // ★★★ 3.14.126 帧新鲜门：只有「最近 FRAME_FRESH_MS 内确实收到过新帧」才给出判定值。
        //   否则说明强度**未知**（不是弱）⇒ judge=null ⇒ 既不判强也不判弱，走 lostLong(12s) 兜底。
        //   这就是 19:17:12 的直接病根：19:17:04 一帧 -82 之后 8 秒无新帧，旧逻辑仍拿它判弱 → 误锁。
        val frameFresh = lastFrameAt > 0L && (now - lastFrameAt) <= FRAME_FRESH_MS
        val judge: Double? =
            if (frameFresh) (avg ?: if (lastRssi > -100) lastRssi.toDouble() else null) else null
        // ★★★ 3.14.112：托管扫描的两个入口信号，语义分开 ——
        //   · hostedHitPending（兜底）：命中但**拿不到**真实强度 → 命中即算强，直接解锁（不看阈值）；
        //   · hostedProbeHit （探测）：命中且**拿到**真实强度 → 免「连续 N 轮」，但**仍按进入阈值判**
        //     （够近才解锁，太远不解锁）。这正是「用户的进入阈值重新生效」的地方。
        val hostedAny = hostedHitPending || hostedProbeHit
        val strongNow = hostedHitPending || (judge != null && judge >= enterThreshold)
        val weakNow = judge != null && judge <= exitThreshold      // 弱：越离开阈值

        // 信号完全丢失：强度未知。丢够 LOST_CONFIRM_MS 才当「极弱」兜底。
        //
        // ★★ 3.14.29：光「丢得久」还不够 —— 还必须**最后已知强度也不强**。
        //   最后已知 -52（明明很强）却突然 12 秒扫不到，那是扫描被占用 / 干扰 / 遮挡，
        //   车根本没走远；拿它当「离开」就会解完锁立刻上锁（用户截图核对的那个 bug）。
        // ★★★ 3.14.115：熄屏时「广播消失」的宽限更短（熄屏弱值不可信，只剩「消失」这一条路，
        //   后面还有真值复核兜底，所以敢快）——见常量 [LOST_CONFIRM_SCREENOFF_MS]。
        val screenOff = !screenOn()
        val lostConfirmMs = if (screenOff) LOST_CONFIRM_SCREENOFF_MS else LOST_CONFIRM_MS
        val lostForMs = if (lastSeenAt > 0L) now - lastSeenAt else Long.MAX_VALUE
        // ★★★ 3.14.128：修 3.14.126 引入的**回归 bug** —— 上面加了「帧新鲜门」后，
        //   无新帧时 judge 恒为 null ⇒ 原 `judge == null || ...` 让本式**恒真**，
        //   把 3.14.29 的「最后已知强度也不强才当走远」这张保护网整条废掉。
        //   （19:43 误锁复盘：lastRssi=-50 明明很强，却因 12s 无新帧 judge=null 被判「不强」
        //     → lostLong 点火 → 蓝牙锁车 → 熄火。人就在车里。）
        //   改回用**最后实测值 lastRssi**（不受新鲜门影响）判断。
        val lastRealRssi = if (lastRssi in -99..-1) lastRssi else null
        val lastKnownNotStrong = lastRealRssi == null || lastRealRssi <= enterThreshold
        // ★★★ 3.14.127：**CDM 一票否决** —— 系统「配套设备」说车机在范围时，进程内扫描这段
        //   「没收到广播」只说明**手机侧扫描失效**（不是车机停播，更不是用户走远）。
        //   两次「车自己熄火」（19:43:57 / 19:49:27）都是：CDM 19:43:51 / 19:48:45 报「进入范围」，
        //   进程内扫描却十几秒无帧 ⇒ lostLong 点火 ⇒ 锁车四联动把「熄火」发了出去。
        //   ⚠ cdmPresentAt 由 CarCompanionService 的在范围/离开回调维护（离开即清零），
        //     所以车机真走远（CDM 报离开）时本否决自动失效，不会拖住正常锁车。
        val cdmSaysNear = cdmPresentAt > 0L && (now - cdmPresentAt) <= CDM_PRESENCE_TRUST_MS
        val lostLong = lostForMs >= lostConfirmMs && lastKnownNotStrong && !cdmSaysNear

        // ★ 中间段标记（exit < 强度 < enter，且确实测到了强度）→ 本轮不做任何动作。
        setHysteresis(judge != null && !strongNow && !weakNow)

        // ③ 走近：强于进入阈值 + 连续 N 轮确认；
        //   ★ 3.14.111：托管扫描命中（芯片级 MAC 匹配）走**一票通过** —— 不看 RSSI、不攒轮数。
        //   蓝牙侧**无时间冷却**（用户定案），重复触发由 `currentState != NEAR` 状态门控挡住。
        if (currentState != State.NEAR) {
            if (strongNow) {
                if (hostedAny) {
                    strongStreak = 0
                } else {
                    strongStreak++
                    if (strongStreak < STRONG_NEEDED) {
                        log("走近确认中：平均 $avgTxt dBm（$strongStreak/$STRONG_NEEDED）")
                        return
                    }
                    strongStreak = 0
                }
                currentState = State.NEAR
                proximityState = "靠近"
                weakSince = 0
                val judgeTxt = judge?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "--"
                log(">>> 靠近（" +
                    (if (hostedHitPending) "系统托管 MAC 命中·一票通过（真实强度未知）"
                     else if (hostedProbeHit) "托管命中·真实强度 $judgeTxt dBm ≥ 进入阈值 $enterThreshold"
                     else "去极值平均 $avgTxt dBm ≥ 进入阈值 $enterThreshold，确认 $STRONG_NEEDED 轮") +
                    "）→ 蓝牙解锁 <<<")
                // ★ 3.14.31：状态切换立刻刷新通知（不走 2 秒节流）——
                //   原来这里传的是「靠近车辆 (x dBm)」，会被下一次 onStartCommand 重置掉。
                refreshNotification(force = true)
                pushState()
                autoAction("unlock", hostedHit = hostedAny)
                return
            } else {
                strongStreak = 0
            }
        }

        // ④ 离开：**必须真实弱于离开阈值**（或信号丢够 [LOST_CONFIRM_MS]），且稳定 holdSec 秒才锁。
        //   ★ 中间段（exit < 强度 < enter）⇒ weak = false ⇒ 落在下面 `if (!weak)` 里清零计时，
        //     既不锁车也不解锁 —— 这就是用户要的「中间那一段不做任何动作」。
        // ★★★ 3.14.124：熄屏**弱值不作为走远依据**（广播会被压弱），只认「广播消失 + 宽限」；
        //   亮屏维持双阈值原逻辑。判定期**不再有任何连接**（真值复核已删除）。
        val weak = if (screenOff) lostLong else (weakNow || lostLong)
        if (currentState == State.NEAR && weak) {
            // ★★★ 3.14.111：解锁后的时间冷却已移除（用户定案「蓝牙不需要冷却」）。
            //   防「解完锁立刻又上锁」改由**非时间**机制保证：
            //     ① 控车期间 actionBusy 挂起判定（beginAction）；
            //     ② 动作结束 endAction 把「最后见到」重置为现在（markSeen）；
            //     ③ lostLong 要求「最后已知强度也不强」才当走远。
            //   ⇒ 解锁时车就在旁边（信号强），三者叠加下根本落不进 weak 分支。
            if (weakSince == 0L) { weakSince = now; weakFrames = 0; lastWeakFrameSeq = -1L }
            // ★ 3.14.126：每收到一个**新的**弱帧计一次确认（同一帧不重复计）。
            if (weakNow && frameSeq != lastWeakFrameSeq) { weakFrames++; lastWeakFrameSeq = frameSeq }
            val spanSec = (now - weakSince) / 1000L
            val lostTxt = if (lastSeenAt <= 0L) "从未扫到" else "${lostForMs / 1000}s"
            log("弱信号（$avgTxt dBm，越离开阈值=$weakNow，弱帧 $weakFrames/$WEAK_NEEDED，无信号 $lostTxt 需满 ${lostConfirmMs / 1000}s）持续 ${spanSec}s / 需 ${holdSec}s" +
                (if (screenOff) "｜熄屏：只认广播消失" else ""))
            // ★★★ 3.14.126：锁车条件 = 稳定 holdSec 秒，且
            //   · 走「弱值」路径 → 必须 ≥ WEAK_NEEDED 个不同弱帧确认（防单帧误锁）；
            //   · 走「广播消失」路径（lostLong）→ 本身已熬过 12s 宽限，不再加帧数限制。
            val framesOk = lostLong || weakFrames >= WEAK_NEEDED
            if (spanSec >= holdSec && framesOk) {
                val why = if (lostLong) "广播消失 ${lostForMs / 1000}s"
                          else "弱信号稳定 ${holdSec}s·${weakFrames}帧"
                currentState = State.FAR
                proximityState = "远离"
                weakSince = 0
                weakFrames = 0
                strongStreak = 0
                log(">>> 远离（$why）→ 蓝牙锁车 <<<")
                refreshNotification(force = true)
                pushState()
                autoAction("lock")
            }
            return
        }

        if (!weak) {
            // ★ 迟滞区 / 信号仍强：清零弱计时并**不做任何动作**（保持现状）。
            if (weakSince != 0L) {
                log("回到中间段（平均 $avgTxt dBm 落在 $exitThreshold ~ $enterThreshold 之间），保持当前状态不动作")
            }
            weakSince = 0
            weakFrames = 0
            strongStreak = 0
        }
    }

    /**
     * 样本有效窗口（去极值平均窗内样本的最大年龄）。
     * ★ 3.14.126：不再复用 hitFreshMs()（档1 高达 12s ⇒ 旧帧长期冒充「当前信号」）。
     *   独立 6 秒：足够覆盖车机 1~2 秒广播间隔 + 丢几帧，又不让旧帧污染判定。
     */
    private fun staleWindowMs(): Long = SAMPLE_STALE_MS

    /**
     * ★ 3.14.14 自动动作：**本地蓝牙直控优先**（林枢式，动作在手机上完成）；
     * 蓝牙失败（没钥匙/握手不过/被拒）→ 云端兜底。
     * 用户指令「蓝牙解锁成功了就别走云端」—— 成功即 return，绝不重复发。
     *
     * ★ 3.14.111：`hostedHit=true` 表示本次由**系统托管扫描芯片级 MAC 命中**触发 ——
     *   此时不看 RSSI 直接尝试蓝牙（熄屏下芯片报的 RSSI 失真，不能据此否决蓝牙）。
     *   时间冷却只在**云端兜底**那一段生效（用户定案「蓝牙不需要冷却」）。
     */
    private fun autoAction(action: String, hostedHit: Boolean = false) {
        val isUnlock = action == "unlock"

        // ★★★ 3.14.126（用户 2026-10-04 日志核对）**动作链互斥 + 最新意向覆盖**。
        //   病根：锁车链走云端四联动要 ~1 分钟（关空调→熄火→关车窗→锁车），
        //   期间 actionBusy=false（beginAction 只包了蓝牙段）⇒ 人走回来了，
        //   19:17:25 又触发一条「解锁」，两条链并发跑到最后，锁车链 19:18:16 才收尾
        //   ⇒ 用户站在车边（-47）却被锁车。规则：
        //     · 同方向已有链在跑 → 跳过（幂等，不重复下发）；
        //     · 反方向新意向 → cancel 旧链（云端已下的命令撤不回，但不再继续执行到最后一步
        //       「锁车」），并清掉云端冷却 / 状态记忆，让新意向立刻生效。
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
        // ★ 2026-10-04：新动作开始 → 停掉上一轮媒体蓝牙闭环校验，避免两条链路互相打架。
        try { mediaVerifyJob?.cancel() } catch (_: Throwable) {}

        val job = CoroutineScope(Dispatchers.IO).launch {
            // ★ 3.14.113（用户：「控制记录 蓝牙的也加入 …解锁类型 / 信号值 / 手机什么状态 / 用时」）：
            //   进入动作时抓一次现场 —— 手机状态与信号值代表**触发那一刻**，
            //   不是完成时才取（完成时手机可能已经被掏出来亮屏了，那样就测不出熄屏链路）。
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
            // 安全闸（判定链第一优先级）：座椅占用传感器说车内有人 → 绝不锁车
            if (!isUnlock && OccupancyCache.current() == true) {
                log("座椅传感器：车内有人，本次锁车跳过")
                ActionFeedback.report(this@BleScanService, "lock", false, "已拦截", "车内有人，未执行")
                return@launch
            }

            // ★★★ 3.14.128（用户 2026-10-04 定案）**媒体蓝牙仲裁** —— 仅在「已绑定车机媒体蓝牙」时启用：
            //   病根：BLE 钥匙广播消失（多半是手机侧扫描卡死）被当成「人走远」→ 蓝牙锁车
            //         → 蓝牙本来就发不出去 → 失败/半执行（车机偶尔收下熄火）→ 人在车里车却熄火。
            //   用户原话：「BLE 都断了，发蓝牙锁车有什么意义？只能走云端。这时候查一次媒体蓝牙
            //     连接态 —— 连着=人在车里(不锁)，断开=人已离开(走云端上锁)」。
            //   · 未绑定媒体蓝牙（或开关关）→ 本节整体跳过，**保持老方法**
            //     （BLE RSSI 判距离 + 广播消失兜底）。
            //   · 媒体蓝牙连着 → 人在车里 → **一票否决，不锁**（消除「人在车里被锁+熄火」）。
            //   · 媒体蓝牙断开 → 人已离开 → 跳过蓝牙尝试，**直接走云端上锁**。
            val mediaBtBound = CarBtSuppressor.enabled() && CarBtSuppressor.carMac().isNotEmpty()
            val mediaBtArbitrate = !isUnlock && mediaBtBound
            // ★★★ 3.14.130（用户 2026-10-04 实机定案）：判据**必须加上 CDM** ——
            //   「媒体蓝牙连着」只说明「手机还在车机经典蓝牙覆盖范围内」，**不等于人在车里**。
            //   2026-10-04 21:39 实测：人已走远（BLE 广播消失 14s、CDM 21:39:13 已报「离开范围」、
            //   -83dBm），但 A2DP 仍连着 ⇒ 旧判据（只看连接态）判「人在车内」→ 放弃锁车 →
            //   状态机已进 FAR ⇒ **永不补锁**（且 21:40~21:49 一直 FAR 也没再触发）。
            //   更糟的死循环：没锁 → 车机不断电 → 媒体蓝牙一直连着 → 永远判「人在车里」。
            //   ⇒ 只有「媒体蓝牙连着 **且** CDM（系统配套设备）报车机在范围」两个**独立系统**
            //     都指向车内，才判「人在车里」。任一说人不在 ⇒ 照常走云端上锁。
            val nowForCdm = System.currentTimeMillis()
            val cdmSaysNearNow = cdmPresentAt > 0L && (nowForCdm - cdmPresentAt) <= CDM_PRESENCE_TRUST_MS
            if (mediaBtArbitrate && CarBtSuppressor.isConnectedToCar() && cdmSaysNearNow) {
                log("媒体蓝牙连着 + CDM 报车机在范围（判定人在车内）→ 本次不锁车")
                ActionFeedback.report(this@BleScanService, "lock", false, "已拦截", "CDM+媒体蓝牙判定在车内")
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = "lock",
                    cn = ActionFeedback.cn("lock"), via = "媒体蓝牙仲裁",
                    ok = true, detail = "CDM + 媒体蓝牙均判定人在车内，暂不上锁",
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                setLastReportedState("near")
                // ★ 3.14.130：不永久封死 —— 60s 后复查，人真走了（CDM 离开 / 媒体蓝牙断开）就补锁。
                scheduleLockRetry()
                return@launch
            }

            // ★★★ 2026-10-04（用户：「如果已经连接到媒体蓝牙 就判定用户在车内 不允许重复解锁」）：
            //   已连车机媒体蓝牙 ⇒ 人在车内 ⇒ 本次走近**不再重复解锁**（写台账留痕）。
            if (isUnlock && CarBtSuppressor.enabled() && CarBtSuppressor.isConnectedToCar()) {
                log("媒体蓝牙已连接（判定人在车内）→ 不重复解锁")
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = "unlock",
                    cn = ActionFeedback.cn("unlock"), via = "媒体蓝牙抑制", ok = true,
                    detail = "已连车机媒体蓝牙，判定人在车内，未重复解锁",
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                setLastReportedState("near")
                return@launch
            }

            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            val keyOk = try {
                // ★ 3.14.79：老钥匙（账号+密码）可用即视为就绪 —— 自动解锁/锁车不再被 dk 门控挡住。
                com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(this@BleScanService).isKeyReady ||
                    com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()
            } catch (_: Throwable) { false }

            // ★ 3.14.15 热修（用户报「解锁云端太慢」）：蓝牙尝试超时预算 45 秒，
            //   人走远后还傻等它失败再回落云端 = 白白慢 45 秒。
            //   ⇒ 解锁：最近一次实测 RSSI ≤ 锁车阈值（车已明确不在身边）→ 直接走云端，不试蓝牙。
            //
            // ★★ 3.14.27（用户报「我在车里老是自动锁车，并且有时候走云端不走蓝牙」）：
            //   ⚠ 上面那条判据**只对解锁成立**。锁车场景套用它自相矛盾 ——
            //     锁车本来就是「信号弱到 ≤ 锁车阈值」才触发的，用同一条线判 ⇒ 永远 false
            //     ⇒ 锁车**永远**跳过蓝牙走云端。这就是「走云端不走蓝牙」的根因。
            //   ⇒ 锁车改看「信号新鲜度」：刚扫到过广播 / 握手通过 / 信号没彻底消失
            //      → 优先蓝牙（人在车旁刚下车，蓝牙通常还通，毫秒级比云端快得多）；
            //      真走远了（连广播都扫不到）→ 自然回落到云端，不白等。
            val sinceSeenMs =
                if (lastSeenAt > 0L) System.currentTimeMillis() - lastSeenAt else Long.MAX_VALUE
            val freshHit = sinceSeenMs <= 8000L
            val bleWorthTrying = if (isUnlock) {
                // ★ 3.14.111：托管命中 → 无条件试蓝牙（芯片级命中比失真 RSSI 可信）。
                hostedHit || lastRssi > exitThresholdOf()
            } else if (mediaBtArbitrate) {
                // ★ 3.14.128：绑了媒体蓝牙且**已断开**（连着的在上面已 return）⇒ 判定人已离开。
                //   BLE 广播大概率也断了，试蓝牙只会白等 ⇒ 直接走云端上锁。
                false
            } else {
                freshHit || handshakeVerified || lastRssi > (exitThresholdOf() - 12)
            }
            if (mac.isNotEmpty() && keyOk && bleWorthTrying) {
                // ★★ 3.14.29：GATT 直控期间**挂起靠近判定** —— 它会抢占/抑制 BLE 扫描，
                //   否则这段空窗会被 lostLong 当成「走远」→ 解完锁立刻又上锁（用户截图那个 bug）。
                //   finally 里 endAction() 恢复判定并把新鲜度基准重置为「现在」。
                // ★★★ 3.14.38：联动链的**每一步都在同一个区间内** —— 整条链（含中间间隔）
                //   期间都不许靠近判定插进来，否则链跑一半就被判"走远"再锁一次。
                beginAction()
                var bleOk = false
                var bleDetail = ""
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
                        // ★★★ 3.14.38：**自动锁车同样走联动链**（熄火 → 关窗 → 锁车）。
                        //   与手动锁车、与服务器 qinl_actions.cardoor009 三者行为一致。
                        //   原来这里只发一个 0x07 —— 用户问的「蓝牙上锁为什么只是上锁」，
                        //   手动与自动两条路径都是同一个原因。
                        val oc = com.qinl.car.pub.bluetooth.BleLinkage
                            .runLockChain(this@BleScanService, mac) { m -> log("自动锁车联动：" + m) }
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
                    // ★ 3.14.113：蓝牙通道（自动）进控制台账 —— 用户要「蓝牙的也加入」。
                    //   解锁走 executeSignedCommand → 蓝牙直控；锁车走联动链 → 蓝牙联动。
                    CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                        ts = System.currentTimeMillis(), action = action,
                        cn = ActionFeedback.cn(action),
                        via = if (isUnlock) "蓝牙直控" else "蓝牙联动",
                        ok = true, detail = bleDetail,
                        costMs = System.currentTimeMillis() - t0,
                        trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                    setLastReportedState(if (isUnlock) "near" else "far")
                    // ★ 2026-10-04：蓝牙**上锁**成功 → 启动媒体蓝牙闭环校验（没断开就重发上锁）。
                    //   解锁**不做**闭环校验（用户定案：媒体蓝牙只做解锁抑制，不能当解锁回执）。
                    if (!isUnlock) {
                        mediaBtLockVerify(mac)
                        // ★ 3.14.130：蓝牙上锁成功同样走「锁后云端校验」（60s 后复核，没锁上就告警）。
                        scheduleLockVerify()
                    }
                    return@launch
                }
                log("自动${if (isUnlock) "解锁" else "锁车"} → 蓝牙直控失败：" +
                    bleDetail + "，转云端兜底")
                // ★★★ 3.14.127：蓝牙直控失败**也要落台账**。否则像 19:49 那样
                //   ——这条链转云端后又被「动作链转向」取消——整件事在控制记录里一条都不剩，
                //   用户只看到车莫名熄火/锁车，却查不到任何来源。
                CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action,
                    cn = ActionFeedback.cn(action),
                    via = if (isUnlock) "蓝牙直控·失败" else "蓝牙联动·失败",
                    ok = false, detail = bleDetail,
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trig, rssi = rssiForLog(), phone = phoneSt))
            } else {
                val why = if (mediaBtArbitrate) "媒体蓝牙已断开（判定人已离开）"
                          else if (!bleWorthTrying) "信号已弱(RSSI=$lastRssi)"
                          else "蓝牙不可用（${if (mac.isEmpty()) "未发现车钥匙" else "钥匙未授权"}）"
                log("自动${if (isUnlock) "解锁" else "锁车"} → $why，跳过蓝牙直接走云端")
            }

            // ── 云端兜底 ──
            // ★★★ 3.14.111：**时间冷却只在这一段生效** —— 用户定案
            //   「蓝牙解锁和落锁不需要冷却，只有云端才需要」。蓝牙是实时判定 + 状态门控，
            //   不在冷却之列；走到这里的只有「蓝牙不可用 / 蓝牙失败」的情况。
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
            // ★ 3.14.103：状态记忆**挪进 reportGate 的 onDone** ——
            //   3.14.103 起「解锁 / 锁车」加了云端风控保护，可能在**发出之前**就被拦下；
            //   若还在这里先记「已执行」，被拦下的那一次会让后面真需要解锁时静默跳过（门打不开）。
            // ★ 3.14.113：把「蓝牙是否试过并失败」带进云端 —— 台账的通道列要如实写
            //   「蓝牙失败→云端」还是「云端」，不能一律标云端（否则看不出蓝牙到底顶没顶上）。
            reportGate(key, bleFailed = mac.isNotEmpty() && keyOk && bleWorthTrying)
        }
        // ★ 3.14.126：记录本链的 Job 并挂完成回调 —— 只有「自己仍是当前链」时才清方向标记，
        //   防止被同方向的新链接管后误清（同方向会撞名，必须用 Job 引用比较）。
        activeActionJob = job
        job.invokeOnCompletion {
            if (activeActionJob === job) activeActionDir = ""
        }
    }

    /**
     * ★★★ 2026-10-04（用户定案 · 修正版）**上锁**媒体蓝牙闭环校验。
     *
     * 用户原话（修正）：「解锁就解锁一次就行，媒体蓝牙只能做解锁的抑制，不能用作回执 ——
     *   不然人没上车，车就不会启动，媒体蓝牙永远连接不到，他就在那里一直解锁。落锁没啥问题。」
     *
     * 所以：
     *   · **解锁侧不做任何重发** —— 媒体蓝牙只在 [autoAction] 里当「人在车内 ⇒ 不重复解锁」的**抑制**用；
     *   · **仅上锁侧**做闭环：上锁四联动完成后每 [CarBtSuppressor.retryIntervalMs] 查一次**是否已断开**，
     *     没断开 → 重发整条上锁四联动 → 再查 → …
     *
     * 为什么解锁不能拿媒体蓝牙当回执：媒体蓝牙（A2DP/HFP）要**车机通电**才会回连，而人在车外时
     *   车机本来就没通电 → 永远等不到回连 → 会无限重发解锁。上锁方向没这个问题（人要走了车机才断电）。
     *
     * ⚠ 上锁重发仍必须封顶：无上限重发 = 反复控车（蓝牙耗电、云端撞风控），
     *   上限 [CarBtSuppressor.retryMax]（默认 5 次，可在设置页微调里改；0 = 不重试）。
     *
     * 通道由 [CarBtSuppressor.channel] 决定：`ble`（默认，仅蓝牙）/ `cloud`（蓝牙之外回落云端）。
     */
    private fun mediaBtLockVerify(mac: String) {
        if (!CarBtSuppressor.enabled()) return
        if (CarBtSuppressor.carMac().isEmpty()) {
            log("媒体蓝牙闭环校验跳过：还没绑定车机媒体蓝牙")
            return
        }
        val max = CarBtSuppressor.retryMax()
        if (max <= 0) return
        val useCloud = CarBtSuppressor.channel() == "cloud"
        if (mac.isEmpty() && !useCloud) {
            log("媒体蓝牙闭环校验跳过：没有可用的车钥匙 MAC")
            return
        }
        // 同一时刻只留一个校验任务（新动作开始时会先 cancel 一次）
        try { mediaVerifyJob?.cancel() } catch (_: Throwable) {}
        val self = this@BleScanService
        mediaVerifyJob = CoroutineScope(Dispatchers.IO).launch {
            val interval = CarBtSuppressor.retryIntervalMs()
            for (attempt in 1..max) {
                delay(interval)
                if (!isActive) return@launch
                if (!CarBtSuppressor.isConnectedToCar()) {
                    log("媒体蓝牙闭环校验通过（已断开，第 $attempt 次检查）")
                    return@launch
                }
                log("媒体蓝牙未断开（第 $attempt/$max 次）→ 重发上锁")
                beginAction()
                try {
                    if (useCloud) {
                        com.qinl.car.pub.CloudLockChain.run { m -> log("媒体蓝牙重发上锁：" + m) }
                    } else {
                        com.qinl.car.pub.bluetooth.BleLinkage
                            .runLockChain(self, mac) { m -> log("媒体蓝牙重发上锁：" + m) }
                    }
                } finally {
                    endAction()
                }
            }
            log("媒体蓝牙闭环校验：重试 $max 次仍未断开，停止（设置页连点开关 5 次可调）")
        }
    }

    // ═══════════ ★★★ 3.14.130（用户 2026-10-04 需求）上锁后云端校验 + 持续告警 ═══════════
    //
    // 用户原话：「上锁完成后，云端一定要检查。除非车机不在线。只要车机在线，发出命令，
    //   1 分钟后检查一下。如果发现没有上锁成功，就发出持续的警告声，通知栏可以点击停止警告。」
    //
    // 两个 60s 定时任务：
    //   · [scheduleLockRetry]  —— 媒体蓝牙仲裁「暂不锁」后的复查（人真走了就补锁）；
    //   · [scheduleLockVerify] —— 上锁命令发出后的云端复核（没锁上就持续告警）。
    // 车况取不到（车机离线 / 网络不通）→ 按用户「除非车机不在线」**跳过**，不误告警。

    /** 上锁后云端复核延迟（用户定：1 分钟）。 */
    private val lockVerifyDelayMs = 60_000L

    /** 仲裁「暂不锁」后的复查延迟。 */
    private val lockRetryDelayMs = 60_000L

    /**
     * ★★★ 3.14.130：媒体蓝牙仲裁「暂不锁」后的延迟复查。
     *
     * 背景（2026-10-04 21:39 实测）：仲裁把一次「远离锁车」一票否决后，状态机已进 FAR，
     *   若那次判定其实错了（媒体蓝牙连着 ≠ 人在车里），就**永远不会再补锁**。
     * 所以 60s 后复查一次，只要「不再指向车内」就补一次云端四联动。
     */
    private fun scheduleLockRetry() {
        try { lockRetryJob?.cancel() } catch (_: Throwable) {}
        lockRetryJob = CoroutineScope(Dispatchers.IO).launch {
            delay(lockRetryDelayMs)
            val nowMs = System.currentTimeMillis()
            val cdmNear = cdmPresentAt > 0L && (nowMs - cdmPresentAt) <= CDM_PRESENCE_TRUST_MS
            val btNear = CarBtSuppressor.enabled() && CarBtSuppressor.isConnectedToCar()
            if (cdmNear && btNear) {
                log("锁车复查：仍判定人在车内（CDM 在范围 + 媒体蓝牙连着）→ 不补锁")
                return@launch
            }
            if (currentState != State.FAR) {
                log("锁车复查：当前状态已不是远离（$proximityState）→ 不补锁")
                return@launch
            }
            log("锁车复查：人已离开（CDM/媒体蓝牙均不指向车内）→ 补发云端锁车")
            val t0 = System.currentTimeMillis()
            val oc = com.qinl.car.pub.CloudLockChain.run { m -> log("锁车复查联动：" + m) }
            log("锁车复查 → ${if (oc.keyOk) "成功" else "失败"}：${oc.detail}")
            if (oc.keyOk) setLastReportedState("far")
            CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = "lock",
                cn = ActionFeedback.cn("lock"), via = "锁车复查",
                ok = oc.keyOk, detail = oc.detail,
                costMs = System.currentTimeMillis() - t0,
                trigger = "自动·离开·复查", rssi = rssiForLog(),
                phone = CmdLogStore.phoneState(this@BleScanService)))
            ActionFeedback.report(this@BleScanService, "lock", oc.keyOk, "锁车复查", oc.detail)
            // ★ 补锁后同样进入「锁后云端校验」—— 没锁上一样要告警。
            scheduleLockVerify()
        }
    }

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
            when (val locked = queryLockedFromCloud()) {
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
    private fun rssiForLog(): Int = if (lastRssi in -99..-1) lastRssi else 0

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
            val oc = com.qinl.car.pub.CloudLockChain.run { m -> log("自动锁车联动：" + m) }
            val good = oc.keyOk
            val d = oc.detail
            log("自动锁车 → ${if (good) "成功" else "失败"}：$d")
            // ★ 3.14.130：无论四联动整体成败都安排「锁后云端校验」—— 失败更可能真没锁上，更需要告警。
            scheduleLockVerify()
            // ★ 锁车**确认成功**才记「已锁」—— 免得没锁上却把状态记成 far，下次走远被静默跳过。
            if (good) {
                setLastReportedState("far")
                // ★ 2026-10-04：上锁四联动完成后 → 启动媒体蓝牙闭环校验（没断开就重发上锁）。
                mediaBtLockVerify(CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim())
            }
            CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = "lock",
                cn = ActionFeedback.cn("lock"), via = "云端联动", ok = good,
                detail = d, costMs = System.currentTimeMillis() - t0,
                trigger = "自动·离开", rssi = rssiForLog(), phone = phoneSt))
            ActionFeedback.report(this@BleScanService, "lock", good, "云端联动·自动", d)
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
                        lastSeenAt > 0L && lastRssi > -100 -> lastRssi.toDouble()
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
        // ★ 3.14.124：释放扫描窗口 WakeLock（服务销毁 = 不再扫描）
        releaseScanWakeLock()
        // ★ 本地化：服务没了就把小爱语音的 MQTT 一起收掉（线程是 daemon，不收会一直重连）
        try { com.qinl.car.pub.cloud.BemfaMqtt.stop() } catch (_: Throwable) {}
        // ★ 3.14.32：停掉扫描看门狗（Service 都没了，留着它没有意义）
        try { handler.removeCallbacks(scanWatchdog) } catch (_: Throwable) {}
        scanJob?.cancel()
        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
        // ★★★ 3.14.38：注销亮屏/解锁广播（动态注册随 Service 一起走）。
        //   ⚠ 注意：**这里绝不能调用 stopHostedScan()**。
        //     托管扫描是本进程死掉之后，系统唯一还能把我们重新拉起来的通道 ——
        //     它的注册归系统（蓝牙芯片）所有，只要不显式 stopScan 就一直有效。
        //     谁要是在 onDestroy 里顺手把托管扫描停掉，就等于亲手掐断"死后复活"的路。
        if (wakeReceiverOn) {
            try { unregisterReceiver(wakeReceiver) } catch (_: Throwable) {}
            wakeReceiverOn = false
        }
        if (!userStopped) {
            // ★★★ 3.14.125（方案二瘦身）：删除"排心跳 + 拉守护进程"。
            //   被系统回收后，靠**托管扫描（PendingIntent）** 与 **CDM（配套设备）**
            //   两条系统级通道把服务拉回来 —— 它们注册归系统持有，不需要我们做任何事。
            log("服务被系统回收 → 交由托管扫描 / CDM 通道唤醒")
        } else {
            // 用户主动关 → 托管扫描也必须一起摘掉，否则系统还会因为匹配到车机把我们拉起来
            log("服务停止（用户主动关闭）")
            try { stopHostedScan() } catch (_: Throwable) {}
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
