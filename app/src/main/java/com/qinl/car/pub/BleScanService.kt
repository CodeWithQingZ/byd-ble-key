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
        // ★ 3.15.88：媒体形态用的渠道（DEFAULT 级，锁屏才露媒体按钮）。渠道 immutable，
        //   所以与普通形态（v2/LOW）各用一个 id，开关切换时删旧建新。
        const val CHANNEL_ID_MEDIA = "qinl_ble_service_v3"
        const val NOTIFICATION_ID = 1

        /* ★ 3.15.17（#228，用户 2026-10-10「删除上锁失败警告」）：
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
         * ★★★ 3.15.88：切「通知媒体形态」开关后，让前台服务立刻按新开关重刷通知
         *   （渠道 immutable ⇒ 必须删旧建新，走 onStartCommand 里 goForeground 这一条）。
         *   由 [com.qinl.car.pub.wui.WebBridge.setMediaStyle] 通过 [requestNotifyRefresh] 触发。
         */
        const val ACTION_NOTIFY_REFRESH = "com.qinl.car.pub.NOTIFY_REFRESH"

        /** 服务持有的 Application Context（onCreate 赋值），供静态方法 [requestNotifyRefresh] 用。 */
        @Volatile
        private var appCtx: android.content.Context? = null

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

        const val SCAN_DURATION = 2000L  // 窗口扫 2 秒（学习阶段用）
        // ★★★ 3.14.145（用户 2026-10-06：「我到车跟前 2 秒钟，他才解锁」）：**提速到 500ms 一轮**。
        //   原来 1s 一轮 ⇒ 光「连续 2 轮确认」就要 2 秒；再叠上中位窗滞后，实测**3 秒**才解锁：
        //     phone-20261006.log 17:38:10 首个强样本(-42) → 17:38:11 中位仍被旧值拖在 -76（白等一轮）
        //     → 17:38:12 近1 → 17:38:13 近2 → 才判「靠近」。
        //   配套三处（缺一不可，否则只是把窗口缩短、锁车会变敏感）：
        //     · 探针 RSSI 采样同步 1s → 500ms（GattProbe 的轮询间隔）；
        //     · 锁车侧 CONN_WINDOW / CONN_FAR_CONFIRM 同步翻倍（3→6），时间跨度维持 3 秒不变；
        //       ⚠ 3.15.1 起 CONN_FAR_CONFIRM 已**删除**（改读设置页「去抖次数」）—— 此句仅记当时做法。
        //     · 解锁判定改用**最新样本**而非中位数（中位窗对「刚走近」天然滞后一轮，见下方 ③ 段）。
        // ★★★ 3.15.1（用户 2026-10-09：「为什么是 0.5？我之前让你不是 200ms 以内吗」）：
        //   **回到 200ms 一轮**。演变：200ms（2026-10-02 我自己的记录）→ 换成 GATT 判定源时变 1s
        //   → 3.14.145 提速到 500ms 就停住了。用户要的是 **200ms 以内**，本次归位。
        //   配套（缺一不可）：[GattProbe.setPollMs] 同步 500 → 200，否则判定每轮读到同一个值、纯白转。
        //   ★★★ 3.15.1 二次（用户 2026-10-09：「拿不到运动传感器就把 200 改成 500」）：
        //     有运动传感器 = 200ms（[SCAN_ROUND_MS]）；没有 = 500ms（[SCAN_ROUND_MS_NO_SENSOR]），
        //     主循环每轮算一次 [roundMs] 并同步给探针。
        //   时间语义（★★ 3.15.8 起）：**确认不再按"轮数"算** —— 判定窗口 = M 组
        //     （M = 用户设的**防抖秒数**），而每 5 个 200ms 采样 = 1 组 = 1 秒。
        //   ⚠ 历史坑（3.15.7）：那时的确认写成"每轮 +1"，可主循环是 **200ms 一轮** ⇒
        //     标称「3 秒 / 8 秒」实际只有 **0.6 秒 / 1.6 秒** ⇒ 迟滞与慢速通道形同虚设，
        //     实机（用户那台，10-09）出现「锁完 10 秒又解锁」「人在车边(-59)被判远离又锁」。
        //     3.15.8 把判定单位整体换成「组」（1 秒），时间语义与设置页的"秒"直接对齐。
        // ★★★ 3.15.82（用户「高级设置」）：本块带 AdvancedConfig 的常量 = **现场可调** ——
        //   改值写进 prefs，下一次读该常量即为新值（多数为每轮现读 ⇒ 无需重启）。
        val SCAN_ROUND_MS: Long get() = AdvancedConfig.long("scan.roundMs")

        // ★★★ 3.15.1 二次（用户 2026-10-09）：「2 如果拿不到运动传感器。就把 200ms 改成 500」。
        //   拿不到运动传感器 ⇒ 运动门控整套失效（[maybeEnterSleep] 直接返回、永不关扫描），
        //   那种机器只能靠**降频**省电：判定轮询与探针采样都降到 500ms。
        //   （不是"不扫"——不扫就永远发现不了车，解锁/锁车全废。）
        val SCAN_ROUND_MS_NO_SENSOR: Long get() = AdvancedConfig.long("scan.roundMsNoSensor")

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
        val DISCOVER_SCAN_WINDOW_MS: Long get() = AdvancedConfig.long("scan.discoverWindowMs")
        val DISCOVER_SCAN_GAP_MS: Long get() = AdvancedConfig.long("scan.discoverGapMs")

        // ★ 3.14.14 默认阈值改用林枢同款（解锁 -70 / 锁车 -80）：
        //   用户报「走到车跟前不解锁」—— 旧默认 -60 太苛刻，车机广播穿门/口袋普遍在 -65~-75。
        //   已存过自定义值的用户不受影响（只有从未设置时才用默认值）。
        const val DEFAULT_RSSI_ENTER = -70
        const val DEFAULT_RSSI_EXIT = -80

        /**
         * ★★★ 3.15.84（用户 2026-10-12「PLATE_1004 蓝牙联动白等 19.3s」）：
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
        val SCAN_STALL_MS: Long get() = AdvancedConfig.long("scan.stallMs")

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
        val SCAN_WARMUP_MS: Long get() = AdvancedConfig.long("scan.warmupMs")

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
        val RSSI_VALID_MIN: Int get() = AdvancedConfig.int("scan.rssiValidMin")

        /**
         * ★★★ 3.15.85（P3）：**已认车且车机用静态广播地址**（实测广播地址 == 绑定地址）时，
         * 进程内扫描改用「按设备地址(MAC)」单条过滤 —— 入口就干净（命中即回调，
         * 不会收进附近别的比亚迪车），无需再靠 onScanResult 排他。
         *
         * ⚠ 随机广播地址的车机**不能**用 MAC 过滤（会一条都扫不到）⇒ 由 onScanResult
         * 观察「广播地址是否 == 绑定地址」自适应切换；一旦启用后长时间无回调，
         * [ensureScanAlive] 会回退（见该处注释）。
         */
        @Volatile
        var macFilterUsable: Boolean = false
            private set

        /** ★ 3.15.85：切换 MAC 过滤可用性；**返回是否真的翻转了**（调用方据此决定要不要重挂扫描）。 */
        fun setMacFilterUsable(usable: Boolean): Boolean {
            if (usable == macFilterUsable) return false
            macFilterUsable = usable
            return true
        }

        /**
         * ★★★ 3.15.87（用户「多车场景扫描慢一定要解决」）：**随机地址车型按「真身」做硬件过滤**。
         *
         * 随机地址车型（BLE3）不能用 MAC filter（地址会变），但它的 6 字节「真身」稳定写进
         * 广播厂商数据 ⇒ 可用 [BydBleSignClient.buildIdentityFilter] 做精确过滤，入口同样干净。
         * 若 ROM/芯片不支持 manufacturerData 过滤（表现为挂上后无回调），[ensureScanAlive] 会回退。
         */
        @Volatile
        var identityFilterUsable: Boolean = false
            private set

        /** 切换「真身过滤」可用性；返回是否真的翻转了（调用方据此决定要不要重挂扫描）。 */
        fun setIdentityFilterUsable(usable: Boolean): Boolean {
            if (usable == identityFilterUsable) return false
            identityFilterUsable = usable
            return true
        }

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

        /** 中位数窗口长度。★ 3.14.145：3 → 6（轮询提到 0.5s/轮后，6 个样本仍 = 3 秒窗）。
         *  ★ 3.15.1：轮询回到 200ms/轮后，6 个样本 = **1.2 秒窗**（不是跟随缩到 3 秒）。
         *  故意**保持是 6 个样本**：中位数的作用是抗单点野值（穿墙/口袋导致的偶发低 RSSI），
         *  6 个样本里 1~2 个野值不影响中位，所以**按样本数**保留比按时长放大更合适；
         *  顺带让"走远"反应更快（这正是用户要的方向）。 */
        val CONN_WINDOW: Int get() = AdvancedConfig.int("scan.connWindow")

        /** 连续 N 轮中位数 ≥ 进入阈值才判「靠近」→ 解锁（每秒 1 轮 ⇒ 约 N 秒）。 */
        val CONN_NEAR_CONFIRM: Int get() = AdvancedConfig.int("scan.connNearConfirm")

        /** 连续 N 轮中位数 ≤ 离开阈值才判「远离」→ 锁车（★ 3.15.21 起 N 由用户在设置页定，见下）。
         *  ★ 3.14.145：3 → 6。轮询提到 0.5s/轮后 6 轮仍 = 3 秒，**判锁时间与提速前等价** ——
         *  本次提速只加在**解锁**方向（用户抱怨的是解锁慢），锁车行为一个字节都不改。
         */
        // ══════════ ★★★ 3.15.21（用户 2026-10-10：「把原来的阈值方案还原，两套方案做成
        //            按钮切换 默认阈值方案」）══════════
        //
        //   **3.15.7 删掉的三个常量原样恢复**，语义 =「取样**次数**」（范围 3~15，默认 5）——
        //   它们**只服务于阈值方案**；趋势方案走的是「秒」（[DEBOUNCE_SECS_*]）。
        //   两套参数各自独立、互不影响，用户可在设置页切换方案（默认阈值）。
        //
        //   ⚠ 用 key [CredentialManager.DEBOUNCE_COUNT_V2]（不是老的 `debounce_count`）：
        //     老 key 默认 3 且**从未生效过**（判定当年写死 6），沿用会把老用户瞬间变成
        //     「3 次 = 0.6 秒」⇒ 误锁暴增。老 key 一律忽略。
        const val DEFAULT_DEBOUNCE_COUNT = 5
        const val MIN_DEBOUNCE_COUNT = 3
        const val MAX_DEBOUNCE_COUNT = 15

        // ══════════ ★★★ 3.15.73（用户 2026-10-11）：自动锁车前的「运动闸门」══════════
        //   开启「非运动不锁车」后，离开自动锁车前要求**最近 [MOTION_LOCK_WINDOW_MS] 内有过运动**
        //   （[MotionGate.lastMotionAgoMs]），否则挡掉不锁 —— 治「手机落在车里、人走了却被自动锁车」。
        /** 运动闸门的观察窗：1 秒内有运动才放行锁车。 */
        val MOTION_LOCK_WINDOW_MS: Long get() = AdvancedConfig.long("motion.lockWindowMs")
        /** 被挡掉时记日志/台账的节流间隔（静止时每轮都会挡，不节流会刷爆）。 */
        const val MOTION_BLOCK_LOG_MS = 10_000L

        // ══════════ ★★★ 3.15.8（用户 2026-10-09 定案）：趋势判定 =「组 + 滑动窗口」══════════
        //
        //  演进（3.15.7 → 3.15.8，全部按用户现场口径改）：
        //    3.15.7 =「1 秒聚合 1 个样本 × 10 个 = 10 秒窗」+「连续 N 个样本确认」。两个毛病
        //    （10-09 实机日志实锤）：
        //      ① 采样被我擅自降到 1 秒（违背用户原话「1 秒采集 5 个样本」）；
        //      ② 确认计数写的是「每轮 +1」，而主循环 **200ms 一轮** ⇒ 标称
        //         `TREND_CONFIRM=3` 实际只有 **0.6 秒**、慢速通道 8 只有 **1.6 秒** ⇒
        //         迟滞带与慢速通道形同虚设。实机后果（用户那台机 20:27 / 20:29）：
        //           · 20:27:01 锁车 → 20:27:11 **又解锁**（窗口滑过、Δ 从 -29 漂回 +8.9）；
        //           · 20:29:46 人还在车边（RSSI -59dBm）被判「远离」**又锁一次**。
        //
        //  3.15.8 结构（用户逐条定，原话见各常量注释）：
        //    · 采样 **200ms**；
        //    · 每 [TREND_GROUP_SAMPLES]=5 个采样打成 **1 组**（= 1 秒），组值 = 组内 5 点**中位**；
        //    · 判定窗口 = **最近 M 组**（M = 用户设的**防抖秒数**，**5~10**，默认 5），
        //      **滑动**推进：每建好 1 个新组就重算一次（用户「1 2 3 4 5 → 23456 → 34567」）；
        //    · 判定量 = 组值序列的最小二乘**斜率 = 变化速率**（dB/s）—— ★ 3.15.12 改，
        //      改前是「斜率 × (M−1) = 等效总变化量」，见常量区 [TREND_RATE_MIN] 上方注释；
        //    · 迟滞带**两侧不对称**（[TREND_RATE_HYST_LOCK]=5.0 / [TREND_RATE_HYST_UNLOCK]=2.5 dB/s，
        //      取值依据 = 用户那台机 10-09 的真实序列回放，见常量区注释）；
        //    · 静止门控（用户「±2 就是波动」「连续 5 次没有波动就不算采样数据」）：
        //      相邻**组值**差 ≤ [TREND_STILL_STEP] ⇒ 记一次静止；连续 [TREND_STILL_GROUPS] 组
        //      都静止 ⇒ 判「人车无相对运动」⇒ **不控车**（同时供运动门控决定要不要停扫描）。
        //
        //  ★ 为什么静止判据落在**组值**上、而不是原始 200ms 点：实测静止段（用户那台机，
        //    10-09 20:29，人没走）组值相邻差 = 2,6,3,1,1,2,0,0,1,0,1,1,1,1,5,0,2,0,7… ——
        //    有**连续 8 组 ≤2** 可判「人没动」；原始点噪声更大，±2 会被一直击穿。

        /** 一个「组」= 每这么多个 200ms 采样（[TREND_GROUP_SAMPLES] × 200ms = **1 秒**）。 */
        val TREND_GROUP_SAMPLES: Int get() = AdvancedConfig.int("trend.groupSamples")

        /** ★★★ 3.15.12（用户 2026-10-09 定案）：「这个滑动条。**第一个是为了调整解锁和上锁的
         *  时间。第二个是为了稳数值。**」—— 这两句就是它的验收标准，下面用**速率判定**同时满足：
         *    · 时间：窗口越长 ⇒ 斜率估计对"刚开始变化"的滞后越大 ⇒ **触发越晚**（实测 3.3s→7.4s）；
         *    · 稳数值：窗口越长 ⇒ 斜率估计方差越小 ⇒ **噪声越不容易凑出趋势**（实测误触 0%）。
         *
         *  ⚠ 3.15.12 把下限从 **2 提到 5**（默认仍是 5）——**这是实测逼出来的，不是拍脑袋**：
         *     _uitest/_sim315.py 蒙特卡洛（σ=3.9dB，200 次）：
         *       M=2 ⇒ 静止期误触发率 **234%**（每次跑平均误触发 2.3 次解锁！）
         *       M=3 ⇒ **62%**   M=5 ⇒ **0%**   M=6~10 ⇒ 全 0%
         *     根因：窗口越短，最小二乘斜率的噪声越大（σ_斜率 ∝ √(12/(M(M²−1))) × σ_组）：
         *       M=2 → σ≈3.1dB/s、M=5 → σ≈0.69、M=10 → σ≈0.24。固定速率阈值在 M≤3 时**低于噪声**，
         *       于是「站在原地不动」也会被判成"正在快速接近"⇒ 误解锁。**2~4 秒档在物理上不可用。**
         *     ⇒ 范围收成 **5~10**（对应触发延迟约 3.3s ~ 7.4s，2.2 倍可调）。
         *  ⚠ 老用户存过 <5 的值 ⇒ 下面 [maxGroups] 的 coerceIn 会自动夹到 5，不会出问题。 */
        const val DEBOUNCE_SECS_DEFAULT = 5
        const val DEBOUNCE_SECS_MIN = 5
        const val DEBOUNCE_SECS_MAX = 10

        /** 静止判据：相邻**组值**差 ≤ 这个值（dB）⇒ 这一组判「静止」。
         *  用户原话：「±2 就是采样。波动」—— 超过 ±2 才算「在动」。 */
        val TREND_STILL_STEP: Int get() = AdvancedConfig.int("trend.stillStep")

        /** 连续这么多组都静止 ⇒ 判「人车无相对运动」⇒ 不控车。
         *  用户原话：「如果连续 5 次没有波动，就不能算作采样数据」。 */
        val TREND_STILL_GROUPS: Int get() = AdvancedConfig.int("trend.stillGroups")

        /** 采样中断超过这么久 ⇒ **整条组链作废重来**。
         *  没有它，断开前攒的老组会混进断开后的新窗口 —— 复现 3.15.7 那种
         *  「拿很久以前的旧值当真判方向」（典型：走远断连 → 回来一连上就误判）。 */
        val TREND_STALE_MS: Long get() = AdvancedConfig.long("trend.staleMs")

        // ══════════ ★★★ 3.15.12（用户 2026-10-09）：判定量从「总变化量」改成「**速率**」══════════
        //
        //  改前的公式（3.15.8~3.15.11）：Δ = 最小二乘斜率(dB/组) × (M−1) = 「窗口的等效总变化量」，
        //  阈值是**写死的绝对值**。后果（用户当场指出，实测也证实）：
        //    · 窗口越长，Δ 被放大得越多 ⇒ **越容易过阈值** ⇒ 调大反而更灵敏、更容易误触发；
        //    · 于是这个滑条**根本调不动响应时间**：真实日志重放（_uitest/_sim314.py）M=2 vs M=10
        //      首次解锁只差 1 秒（21:14:11 / 21:14:12）；
        //    · 与用户给这个滑条定的两个目的（① 调时间 ② 稳数值）**方向相反**。
        //
        //  改后：**窗口内组值序列的最小二乘斜率**，单位 = dB/组；因为 1 组恒 = 1 秒
        //  （[TREND_GROUP_SAMPLES] × 200ms），所以数值上就是 **dB/s（变化速率）**。
        //  阈值同时按基准窗口 M=5 换算（8/(5−1)=2.0 等）⇒ **M=5 时与改前逐条等价**
        //  （真实序列重放已验：21:14:03 lock / 21:14:11 unlock，一字不差）。
        //
        //  这样两个目的自然同时成立（合成序列 200 次蒙特卡洛，_uitest/_sim315.py）：
        //      M :   5     6     7     8     9     10
        //      延迟: 3.3s  4.3s  5.0s  5.8s  6.6s  7.4s   ← ① 时间单调可调
        //      误触: 0%    0%    0%    0%    0%    0%    ← ② 稳数值
        //  对比改前：延迟 3.4~3.8s（几乎不动）、且 M=2/3 时误触 234%/62%。

        /** 判定方向所需的**变化速率**下限（dB/s）。= 旧阈值 8.0 ÷ (基准窗口 5 − 1)。 */
        val TREND_RATE_MIN: Double get() = AdvancedConfig.double("trend.rateMin")

        // ── ★★★ 迟滞带：**反向翻转**所需的更大变化（dBm → 3.15.12 起是 dB/s）—— 两侧**不对称** ──
        //
        //  为什么必须不对称（★ 用用户那台机 10-09 20:26:55~20:29:45 的真实组值序列回放得出，
        //  脚本 _uitest/_sim309c.py；下表是那次回放里的**等速率**读数）：
        //    真值：站车边(-51) → 走远(-92) → 又走回(-55) → 停在车边(-55)
        //    实测各段的等效速率：
        //      · 走远首秒            -27.2 dB/s（再下一秒 -42.4）
        //      · 走回                +11.2 → **+13.2** → +14.8 → +17.6
        //      · 原地小跳(-72/-71)   -6.0 → **-18.0**   ← 野生负向尖峰，必须挡住
        //      · 停稳在车边          -8.3               ← 窗口跨接残留，必须挡住
        //  ⇒ 两侧的「真信号」和「假尖峰」大小正好是错开的：
        //      负向：真 -27.2 / 假 -18.0   ⇒ 门槛落在 (18, 27.2) 之间
        //      正向：真 +13.2 / 假（无）    ⇒ 门槛落在 (8, 13.2) 之间
        //  ⇒ 用同一个数值必然一头卡死（对称 25 = 走回来一次都不解锁；对称 8 = 原地小跳误锁）。
        //     换算到 3.15.12 的速率刻度（÷ 基准窗口 4）：20/4=5.0、10/4=2.5。
        //
        //  ★ 这两个值来自**一台车一次现场**，是**可调参数**不是定律；换车型/环境要重新看日志校准。

        /** 已在「近处」时，再判**远离**（锁车）所需的反向速率。挡的是走远途中/停稳后的野生负向尖峰。 */
        val TREND_RATE_HYST_LOCK: Double get() = AdvancedConfig.double("trend.hystLock")

        /** 已在「远处」时，再判**靠近**（解锁）所需的正向速率。比锁车侧低 —— 走回来的正向
         *  趋势本来就比走远时弱（远场 dB 梯度平缓），门槛给 5.0 会把「真走回来」也卡死。 */
        val TREND_RATE_HYST_UNLOCK: Double get() = AdvancedConfig.double("trend.hystUnlock")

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
        val CONN_LOST_LOCK_MS: Long get() = AdvancedConfig.long("scan.connLostLockMs")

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
        // ★★★ 2026-10-12（用户要求「不让用户手动选择蓝牙地址，跟老版本一样自动选」）：
        //   撤销 3.14.164 的「发现表 + 用户点选」手动选择链路。
        //   车机地址只由蓝牙钥匙自动带下来（登录直取 = 云端 bluetoothMacAddress；
        //   扫码授权 = 扫码返回地址；都无时由 [autoLearn] 握手验证通过自动绑）。
        //
        //   发现表 [discoveredCars] 仍保留：被 [hasNearbyCar]（CDM 关联框弹不弹）用来做
        //   「附近有没有车机」的存在性判断，不再面向"让用户点选"。
        // ══════════════════════════════════════════════════════════════════

        /** 一条「附近车机」采样。 */
        data class DiscoveredCar(
            val mac: String,
            val name: String,
            val rssi: Int,
            val at: Long
        )

        /** 附近车机发现表（key = MAC 大写）。扫描回调持续写入；仅用于 [hasNearbyCar] 的存在性判断。 */
        private val discoveredCars = LinkedHashMap<String, DiscoveredCar>()

        /** 发现表里一项多久算过期。 */
        val DISCOVERY_TTL_MS: Long get() = AdvancedConfig.long("scan.discoveryTtlMs")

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

        // ═══════════ ★★★ 3.14.193 建 / 3.14.196 升级：运动门控（扫描直接跟随运动）═══════════
        //
        //  用户原话（2026-10-09）：「**运动检测要灵敏。通知栏和前端显示都要同步跟上。不然用户以为
        //  这个检测不灵敏。运动状态立马拉起扫描。运动停止，30 秒后自动关闭扫描。**」
        //
        //  实现（196 按他的口径收敛成"只看运动"）：
        //    · **一动 ⇒ 立刻拉扫描**：计步器（灵敏档）/ 显著运动（兜底档）任一触发都算，
        //      见 [MotionGate] 的 onMotion 回调 —— 同一时刻把运动状态刷到**通知栏 + 前端**；
        //    · **运动停止满 30 秒 ⇒ 关扫描**：[maybeEnterSleep]，判定只剩这一条；
        //    · **兜底**：最长 [SLEEP_MAX_MS]（30 分钟）强制唤醒一次；
        //      服务被系统拉起 / 进程重启 ⇒ [sleepMode] 直接归 false（它**不落盘**）⇒ 无条件恢复；
        //    · **铁底**：拿不到任何运动传感器 ⇒ **永不**关扫描（行为与没有本功能时一致）。
        //
        //  ⚠ 省电省的是哪一段：不是"靠近时的高频扫描"（那段已按需提速、且必须留着），
        //    而是**人走远之后还在徒劳重连**的那一段 —— 日志实录里探针连着重连到第 3083 次
        //    全失败（车早就远了，还在每 2 秒试一次）。那才是纯烧电的部分。

        /** 当前是否已关扫描（省电）。进程重启后归 false ⇒ 服务拉起即无条件恢复。 */
        @Volatile
        var sleepMode: Boolean = false
            private set

        /** 本次休眠的开始时刻（0 = 未休眠）。 */
        @Volatile
        var sleepSinceAt: Long = 0L
            private set

        /** 休眠期"请求唤醒"的钩子 —— onCreate 注册实例方法，供静态入口（界面/手动控车）调用。 */
        @Volatile
        private var wakeHook: ((String) -> Unit)? = null

        /**
         * 外部请求「把扫描叫回来」（用户点「扫描附近车机」/ 手动控车 / 自动绑定）。
         * 只在**休眠中**才真的动作；没休眠时是空操作（当次 requestWake 无副作用）。
         */
        fun requestWake(reason: String) {
            try { wakeHook?.invoke(reason) } catch (_: Throwable) {}
        }

        /**
         * ★★★ 3.14.169：**此刻附近有没有车机** —— 用来决定"要不要弹 CDM 关联框"。
         *
         *   为什么需要它：CDM 的系统选择框列的是**那一刻能扫到的设备**。而用户第一次打开 App
         *   往往是在家 / 在办公室（车不在旁边）⇒ 框里**一个设备都没有**，用户只能取消
         *   ⇒ 白白用掉一次机会（配合"点了就算问过"的老逻辑 ⇒ 后台常驻**永久开不成**，
         *   这正是用户 2026-10-07 指出的缺陷）。现在**弹框前先问这一句**：
         *   没有车就干脆不弹，把机会留到用户真站在车边的时候。
         */
        /**
         * ★ 3.15.80：最后一次收到**任意** BLE 广播距今毫秒（-1 = 从未收到）。
         *   诊断用 —— 区分「扫描根本没在收信」和「车机不在广播」。
         */
        fun lastBroadcastAgoMs(): Long {
            val t = sLastAnyCbAt
            return if (t <= 0L) -1L else System.currentTimeMillis() - t
        }

        @Volatile private var sLastAnyCbAt = 0L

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
                    at = System.currentTimeMillis()
                )
                // 只留最近活跃的 12 台，防止表无限涨（按 at 淘汰最旧的）
                while (discoveredCars.size > 12) {
                    discoveredCars.entries.minByOrNull { it.value.at }?.let { discoveredCars.remove(it.key) }
                }
            }
        }

        // ★★★ 2026-10-12（用户要求「不让用户手动选择蓝牙地址」）：原「手动选车机」相关的
        //   markDiscoveredVerified / verifiedMacs / isVerifiedMac / startCarDiscovery /
        //   carDiscoveryJson（发现表 → JSON 供界面点选）**整体删除**。
        //   发现表本身保留给 [hasNearbyCar] 做「附近有没有车机」的存在性判断。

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
            // ★★★ 3.15.87：认到真身 ⇒ 启用「按真身做厂商数据过滤」（随机地址车型车多场景也入口干净）。
            if (id.isNotEmpty() && setIdentityFilterUsable(AdvancedConfig.bool("scan.mfrFilter"))) {
                AppLog.add("✓ 认到真身 $id → 进程内扫描改用真身过滤（随机地址车型车多场景不再慢）")
            }
            scanFilterEpoch++
            AppLog.add("车机蓝牙地址已更新：$liveMac（真身 ${id.ifEmpty { "未知" }} 未变 —— 车机换的是广播地址）")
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

        /**
         * ★★★ 3.15.81（用户 2026-10-11「在车里一直扫不到」）：**系统「位置信息」总开关**。
         *
         * 官方《蓝牙权限》把「配套设备管理（CDM）」写成"不需要位置权限"，但**实测/社区结论相反**：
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

    // ★★★ 3.14.193/196：运动门控的两条支撑（完整说明见 companion 的 [sleepMode]）：
    //   · [SLEEP_MAX_MS]    —— 最长静默兜底。传感器万一长时间不触发（放包里 / 硬件抽风），
    //                          也必须醒一次看一眼，绝不能"睡死"。
    //   · [sleepWatchdog]   —— 那个兜底闹钟本体。
    //
    //   ★★★ 3.15.9：30 分钟 → **10 分钟**。现场（10-09）实测这个兜底太钝：
    //     20:29:47 停扫描 → **20:59:47** 才醒（整整 1800s），21:00:17 停 → 21:13:28 才醒（791s）。
    //     兜底期间**什么都不会发生**（走远不锁、走近不解），用户看到的就是"功能死了"。
    //     10 分钟一次的成本只是"扫 30 秒 + 连一次 GATT"，比起功能不可用完全值得。
    private val SLEEP_MAX_MS = 10 * 60_000L

    /**
     * ★★★ 3.15.9：「手机在动 + 人车无相对位移 ⇒ 在开车」这个判据**必须持续成立**才算数。
     *
     *   用户 2026-10-09 的判据本身是对的：「手机处于运动状态，但手机和车辆没有位移，这种不就是
     *   在开车吗」。漏洞在**"在动"的实现**：`MotionGate.isMoving()` 的语义是
     *   **"最近 [MotionGate.FRESH_MS]（30 秒）内动过"**，不是"此刻在动"
     *   ⇒ **人刚走到车边站住的那 30 秒**，条件会被误命中。
     *   现场（10-09，`pub-logs/EEF69C61EF12`）：21:14:14 走到车边站住 → **21:14:18 就判"在开车"**
     *   （只停了 4 秒）；20:27:24 那次同理（解锁后 13 秒）。两次都是**人在车边**被停掉扫描+探针。
     *
     *   区分维度 = **持续时长**（RSSI 分不开"站车边"和"坐在车里"——两者都是连着 + 位置不变 + 手机在动）：
     *     · 真开车 = 「在动 + 无位移」**分钟级持续**；
     *     · 站车边 = 最多撑 30 秒（此后 `isMoving()` 变 false，条件自己断掉，计时清零）。
     *   ⇒ 连续保持 [DRIVING_HOLD_MS] 才允许判"在开车"。站车边**永远凑不满**。
     */
    private val DRIVING_HOLD_MS = 120_000L

    /** 「在开车」判据连续成立的起点（0 = 当前不成立）。 */
    private var drivingLikeSince = 0L

    /**
     * ★ 3.14.196：**60 秒宽限期已废弃**（193 引入、196 按用户口径去掉）。
     *
     *   193 的进睡条件是「已远离 + 车已锁 + 已静止」+ 这个宽限期；
     *   用户 2026-10-09 的反馈是「**运动检测要灵敏…不然用户以为这个检测不灵敏**」——
     *   他站在车边不动时"已远离"永远不成立 ⇒ 扫描照旧一直跑，看起来像功能没生效。
     *   ⇒ 196 把判定收敛成**只看运动**（停止满 30 秒就停扫描，见 [maybeEnterSleep]）；
     *     既然阈值本身就是 30 秒，再叠 60 秒宽限期只会让"30 秒"名不副实。
     *   [lastWakeAt] 仍记录唤醒时刻，仅用于日志（不再参与门控）。
     */
    private var lastWakeAt = 0L

    /**
     * ★★★ 3.15.1 二次（用户 2026-10-09）：「4 服务被系统拉起…如果不是运动状态 30 秒后停止扫描。」
     *   「5 五和四的改动方式一样。」⇒ **每次"恢复扫描"都给一个 30 秒观察窗**：
     *   · 服务被创建（[onCreate]）；
     *   · 从省电休眠里被叫回来（[exitSleep] —— 运动 / 外部请求 / 30 分钟兜底三条路都算）。
     *
     *   窗内 [maybeEnterSleep] 不睡 —— 等价于"刚恢复就当作刚动过"，30 秒内没运动才停。
     *   为什么不直接 seed [MotionGate.lastMotionAt]：那会连**界面读数**（"运动中"）一起伪造，
     *   用户会在通知栏看到假的"运动中"。这里只影响睡眠判定，不碰展示。
     */
    @Volatile
    private var scanGraceUntil = 0L

    /** 开一个 [MotionGate.FRESH_MS]（30 秒）的观察窗。 */
    private fun grantScanGrace() {
        scanGraceUntil = System.currentTimeMillis() + MotionGate.FRESH_MS
    }

    private val sleepWatchdog = object : Runnable {
        override fun run() {
            if (sleepMode) {
                log("运动门控 ⏰ 已停扫描满 ${SLEEP_MAX_MS / 60_000} 分钟 → 强制唤醒查一次（兜底：传感器可能长时间未触发）")
                exitSleep("定时兜底")
            }
        }
    }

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

    // ★★★ 3.14.143（用户「去掉广播 专注连接」）：连接态样本的中位数窗口（见 evaluateProximity）。
    //   · connWindow ：最近 CONN_WINDOW 个**连接态** RSSI，取中位数抗单点野值。
    //   ⚠ 3.15.7：「阈值 + nearStreak/farStreak 三段迟滞」曾整块退役（改成 RSSI 趋势判定）。
    //   ★ 3.15.21（#231）：**阈值方案重新启用中位窗参与判定**（锁车方向比中位）；
    //     趋势方案下它仍只作诊断显示（`中位=xx dBm`）—— 同一条窗口，两种用法。
    private val connWindow = ArrayDeque<Int>()

    // ★★★ 3.15.85（用户 2026-10-12：「参考咚咚钥匙的过滤，非常稳定」）——
    //   **RSSI 净化 + 自适应迟滞**（详见 [ProximityRssiFilter]）：回归外推 + 连续野值阻尼 + 自适应偏移。
    //   判定输入从「原始连接值 / 中位数」升级为「净化后的 EMA」，抗抖与抗突变都更强。
    private val rssiFilter = ProximityRssiFilter()

    // ★★★ 3.15.21（#231，用户「把原来的阈值方案还原」）：**阈值方案的连续确认计数**，
    //   3.15.7 删掉、现按要求原样恢复。
    //   · nearStreak ：连续「够近」（**最新样本** ≥ 进入阈值）的轮数，凑满 [CONN_NEAR_CONFIRM] 判靠近；
    //   · farStreak  ：连续「够远」（**中位** ≤ 离开阈值）的轮数，凑满用户设的去抖次数判远离。
    //   ★ 3.15.49：判定方案二选一已取消 ⇒ 不再需要"切方案清零"那套（[proxModeApplied] 已删）。
    private var nearStreak = 0
    private var farStreak = 0

    // ★★★ 3.15.8（趋势判定，见 [evaluateProximity]）：取代 3.15.7 的「1 秒聚合样本」。
    //   · groupAccum  ：当前正在攒的那一组（最多 [TREND_GROUP_SAMPLES]=5 个 200ms 读数）
    //   · trendGroups ：已建好的**组值**（每组 = 组内 5 点中位），滑动保留最近 M 个
    //   · stillGroups ：连续「静止」的组数 —— 相邻组值差 ≤ [TREND_STILL_STEP] 就 +1，否则清零
    //   · rssiTrendDir：方向（1=递增 / -1=递减 / 0=**人车无相对运动**），运动门控读它
    private val groupAccum = ArrayDeque<Int>()
    private val trendGroups = ArrayDeque<Int>()
    private var stillGroups = 0

    /**
     * ★★★ 3.15.73（用户 2026-10-11「非运动状态下禁止锁车…锁车前必须判断一次运动状态，
     *   1 秒内有运动就执行，没有就挡掉」）：
     *   「非运动不锁车」闸门 —— 开启后，**离开自动锁车**被挡掉时给它记一条日志/台账的节流时刻。
     *   自动锁车的判定每轮都会跑，静止时会被**连续**挡掉；不节流会把日志刷爆。
     */
    private var lockMotionBlockLogAt = 0L

    /** 上一个**有效**采样的时刻 —— 用来识别"中断太久"（见 [TREND_STALE_MS]）。 */
    private var lastSampleAt = 0L
    @Volatile
    private var rssiTrendDir = 0

    /** 判定窗口的组数 M = 用户设的**防抖秒数**（2~10，默认 5）。 */
    private fun maxGroups(): Int =
        CredentialManager.getInt(CredentialManager.DEBOUNCE_SECS, DEBOUNCE_SECS_DEFAULT)
            .coerceIn(DEBOUNCE_SECS_MIN, DEBOUNCE_SECS_MAX)

    /**
     * 把本轮 200ms 的 RSSI 喂进分组链：**每满 [TREND_GROUP_SAMPLES] 个就落 1 个组值**
     * （= 组内读数的中位），返回"本轮是否刚落了一个新组"。
     *
     *  ⚠ 判定必须**只在新组落袋的那一轮**做：主循环 200ms 一轮、而组是 1 秒一个 ——
     *    否则同一批组会被重复判 5 次（3.15.7 的「确认计数按轮次 +1」踩的就是这个坑，
     *    标称 3 秒实际 0.6 秒）。
     */
    private fun feedTrend(rawRssi: Int): Boolean {
        groupAccum.addLast(rawRssi)
        if (groupAccum.size < TREND_GROUP_SAMPLES) return false
        val g = groupAccum.sorted()[groupAccum.size / 2]   // 5 取中位，抗单点野值
        groupAccum.clear()
        // 静止判定：与**上一个组值**比 —— 用户「±2 就是采样。波动」（超过 ±2 才算在动）。
        val prev = trendGroups.peekLast()
        stillGroups = if (prev != null && kotlin.math.abs(g - prev) <= TREND_STILL_STEP)
            stillGroups + 1 else 0
        trendGroups.addLast(g)
        val m = maxGroups()
        while (trendGroups.size > m) trendGroups.removeFirst()
        return true
    }

    /** 组数是否已够 M 个 —— 不够就判不了方向（用户「不能算作采样数据」）。 */
    private fun trendReady(): Boolean = trendGroups.size >= maxGroups()

    // ★★★ 3.14.144：主循环上一轮的时间戳。用来量「本轮间隔」——
    //   正常 1s；被 Doze 冻过就是几十秒。见 evaluateProximity 的失联护栏。
    @Volatile
    private var lastTickAt = 0L

    enum class State { NEAR, FAR, UNKNOWN }

    override fun onCreate() {
        super.onCreate()
        appCtx = applicationContext
        // ★★★ 3.14.193：服务每次创建 = **无条件退出省电休眠**（三条铁底之一）。
        //   [sleepMode] 是进程内静态量：服务实例被销毁后又被拉起时它会残留 ——
        //   不清就会出现「新起的服务永不扫描」（比不省电严重得多，等于功能坏了）。
        sleepMode = false
        sleepSinceAt = 0L
        // ★★★ 3.15.44（用户：「划掉后台拉起后为什么会执行锁车或者解锁动作」）：
        //   ① 方案 A —— 读回上次的靠近状态，别让重建把「当前在不在车边」抹成 UNKNOWN；
        //   ② 方案 B —— 无论恢复成败，先开 [REBUILD_SILENT_MS] 静默期，
        //      这段时间内状态机照常收敛，但不执行任何自动锁车/解锁（见 [autoAction]）。
        restoreProximityState()
        rebuildSilentUntil = System.currentTimeMillis() + REBUILD_SILENT_MS
        log("重建静默期：${REBUILD_SILENT_MS / 1000}s 内不执行自动锁车/解锁（先喂稳状态机）")
        // ★★★ 3.15.1 二次（用户 2026-10-09）：「4 服务被系统拉起。再判断一次运动状态。
        //   如果不是运动状态 30 秒后停止扫描。」⇒ 起来后给 30 秒观察窗，窗内先扫着。
        //   ⚠ 没这个窗会变成"0 秒后停"：进程内的 [MotionGate.lastMotionAt] 初值是 0，
        //     [MotionGate.isMoving] 里 `t > 0` 不成立 ⇒ 第一轮 maybeEnterSleep 就直接睡。
        grantScanGrace()
        handler.removeCallbacks(sleepWatchdog)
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
        // ★★★ 3.15.87：服务重建后，若已认到「真身」（BLE_CAR_IDENTITY），立即恢复真身过滤——
        //   否则随机地址车型要等下一次 rebind 才切回真身过滤，重启后第一次「车多扫描」又慢。
        val ident = CredentialManager.get(CredentialManager.BLE_CAR_IDENTITY, "").trim()
        setIdentityFilterUsable(ident.isNotEmpty() && AdvancedConfig.bool("scan.mfrFilter"))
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

        // ★★★ 3.14.193 建、3.14.196 升级：**运动门控**接线。
        //   用户 2026-10-09：「**运动检测要灵敏。通知栏和前端显示都要同步跟上。不然用户以为
        //     这个检测不灵敏。运动状态立马拉起扫描。运动停止，30 秒后自动关闭扫描。**」
        //   · ensureStarted 幂等；拿不到任何运动传感器 ⇒ isAvailable()=false ⇒ 上层**永不关扫描**
        //     （行为与没有本功能时一致，见 [MotionGate] 的注释）；
        //   · onMotion 现在做两件事：**立刻拉扫描**（睡中则醒）+ **立刻把运动状态刷到通知栏与前端**
        //     —— 后者是用户特别点名的「同步跟上」，否则界面还停在旧状态，看着就像"检测不灵敏"；
        //   · 回调可能在主线程之外 ⇒ 统一 post 到主线程再动服务状态。
        try {
            MotionGate.onMotion = {
                handler.post {
                    if (sleepMode) exitSleep("检测到运动") else refreshMotionUi("检测到运动")
                }
            }
            MotionGate.ensureStarted(this)
            if (!MotionGate.isAvailable()) {
                log("运动门控：本机没有可用的运动传感器 → 不按运动停扫描（行为与之前一致）")
            } else {
                log("运动门控：源=" + MotionGate.modeLabel() +
                    "（" + (if (MotionGate.isSensitive()) "灵敏" else "基础，授予「运动识别」可更灵敏") + "）" +
                    "｜运动停止 ${MotionGate.FRESH_MS / 1000}s 后停扫描，一动立刻恢复")
            }
        } catch (t: Throwable) {
            log("运动门控启动失败（不影响扫描）：" + (t.message ?: t.javaClass.simpleName))
        }
        // 静态入口（界面「扫描附近车机」/ 手动控车）请求唤醒的落点。
        wakeHook = { reason ->
            handler.post { if (sleepMode) exitSleep(reason) }
        }

        // ★★★ 3.15.13（交接文档 §5）：**冷启动 / 服务重建时补一次「蓝牙直连材料」**。
        //   覆盖的场景：老用户升级到本版后，本机从没有过 pwd14 / uid11 首选
        //   —— 他们**不会**重新去点一次「保存账号」，所以只靠 saveConfig 的钩子会漏掉他们。
        //   判据严格（见 BydLoginKeyFetch.needsAutoPrepare）：有账号 + 无 DK 钥匙 + 缺材料
        //   ⇒ 材料齐 / 走 DK 链路的用户，**一次网络都不打**；另有 10 分钟节流防抖。
        CoroutineScope(Dispatchers.IO).launch {
            try {
                com.qinl.car.pub.byd.BydLoginKeyFetch.autoPrepareThrottled(force = false)
            } catch (_: Throwable) {}
        }
        // ★ 3.15.24（规格 v2 §3#3）：原「无条件校正协议开关」（reconcileProtoMode）已删除 ——
        //   统一走老钥匙后，"legacy" 是目标态，不需要再把它清掉。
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
        // ★★★ 3.14.193：省电休眠中 —— 扫描协程是被我们**主动**停掉的，不是"不在运行"。
        //   绝不能在这里把它拉回来，否则心跳闹钟每 60 秒就会把休眠打断一次（=白睡）。
        //   退出休眠只有三条路：检测到运动 / 外部请求唤醒 / 定时兜底（见 exitSleep）。
        if (sleepMode) return
        if (scanJob?.isActive != true) {
            log("扫描协程不在运行 → 重新启动扫描")
            startScanning()
            return
        }
        // ★★★ 3.15.33：已绑定车机、未连接时走「低频发现扫」（扫 0.5s / 停 3s）——
        //   窗口外**没有扫描回调是设计如此**，下面是三条"按【无扫描回调】判定扫描坏了 → 重建"
        //   的规则，不跳过就会把正常当故障：反复 restartScanning + 刷日志风暴。
        //   ⇒ 已绑车机一律跳过（未绑车机仍走 2 秒窗口学习扫，那套自愈照旧生效）。
        if (CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()) return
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
            // ★★★ 3.15.85：MAC 过滤下开扫零回调 ⇒ 很可能是「车机地址与绑定值不符」，先回退 UUID 过滤
            if (setMacFilterUsable(false)) {
                bumpScanFilterEpoch()
                log("MAC 过滤下开扫无回调 → 回退服务 UUID 过滤（地址可能不对）")
            }
            // ★★★ 3.15.87：真身过滤下开扫零回调 ⇒ 很可能是 ROM 不支持 manufacturerData 过滤，回退 UUID
            if (setIdentityFilterUsable(false)) {
                bumpScanFilterEpoch()
                log("真身过滤下开扫无回调 → 回退服务 UUID 过滤（ROM 可能不支持厂商数据过滤）")
            }
            log("开扫 ${(now - lastScanStartAt) / 1000}s 仍未收到任何蓝牙广播" +
                "（第 $warmupRebuildCount/$WARMUP_REBUILD_MAX 次）→ 重建扫描注册")
            restartScanning()
            return
        }
        if (idle >= SCAN_STALL_MS && now - lastScanRebuildAt >= SCAN_STALL_MS) {
            lastScanRebuildAt = now
            // ★★★ 3.15.85：MAC 过滤下长时间零回调 ⇒ 车机可能换了广播地址（MAC 过滤收不到）
            //   ⇒ 先回退服务 UUID 过滤再重建，避免「MAC 过滤挂在旧地址上永远扫不到」的死锁。
            if (setMacFilterUsable(false)) {
                bumpScanFilterEpoch()
                log("MAC 过滤下 ${idle / 1000}s 无回调 → 回退服务 UUID 过滤（疑似车机换了广播地址）")
            }
            // ★★★ 3.15.87：真身过滤下长时间零回调 ⇒ 回退 UUID（ROM 不支持厂商数据过滤 / 真身漂移）
            if (setIdentityFilterUsable(false)) {
                bumpScanFilterEpoch()
                log("真身过滤下 ${idle / 1000}s 无回调 → 回退服务 UUID 过滤（疑似 ROM 不支持厂商数据过滤）")
            }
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
        // ★★★ 3.15.33：未连接车机时用「低频发现扫」——扫 0.5s / 停 3s（见主循环）。
        log("低频发现扫已启用：未连接时扫 ${DISCOVER_SCAN_WINDOW_MS}ms / 停 ${DISCOVER_SCAN_GAP_MS}ms")
        lastScanStartAt = System.currentTimeMillis()
        scanJob = CoroutineScope(Dispatchers.IO).launch {
            if (delayMs > 0L) delay(delayMs)
            while (isActive) {
                try {
                    // ★★★ 3.15.1 二次（用户 2026-10-09）：「2 如果拿不到运动传感器。就把 200ms 改成 500」。
                    //   有传感器 = 200ms 快档（运动门控会按运动停扫）；
                    //   没有传感器 = 500ms 慢档（运动门控整套失效，只能靠降频省电）。
                    val roundMs = if (MotionGate.isAvailable()) SCAN_ROUND_MS else SCAN_ROUND_MS_NO_SENSOR
                    GattProbe.setPollMs(roundMs)   // 探针采样必须与判定同频，否则每轮读的是同一个值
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
                            // 已连接：停扫（判定走连接态 RSSI，不依赖广播）。
                            stopContinuousScan(adapter)
                        } else {
                            // ★★★ 3.15.33（用户 2026-10-10）：「扫0.5 停3秒」。
                            //   未连接 → 低频发现扫：每轮一个 500ms 窗口，窗口之间停 3000ms。
                            //   只在"距上次窗口结束 ≥3 秒"时才发起新一轮；扫到车机即连上，
                            //   下一轮走上面的"停扫"分支。
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastDiscoverScanAt >= DISCOVER_SCAN_GAP_MS) {
                                lowPowerWindowScan(adapter, DISCOVER_SCAN_WINDOW_MS)
                                lastDiscoverScanAt = System.currentTimeMillis()
                            }
                            // 探针幂等自启（主循环每轮调一次，开销可忽略）——保留 autoConnect 常连。
                            GattProbe.ensureStarted(this@BleScanService)
                        }
                        // ★★★ 3.14.144：量出「本轮距上一轮过了多久」再睡。
                        //   被 Doze 冻结时这个值会飙到几十秒 → evaluateProximity 靠它认出
                        //   「这不是车走了，是我刚被冻醒」（见那里的失联护栏）。
                        val tickAt = System.currentTimeMillis()
                        val roundGapMs = if (lastTickAt > 0L) tickAt - lastTickAt else roundMs
                        lastTickAt = tickAt
                        delay(roundMs)
                        evaluateProximity(roundGapMs)
                        pushState()
                    }
                    // ★★★ 3.15.1 二次（第 1 条，用户 2026-10-09「把 1 做了」）：
                    //   **从 else 里挪到外面**。以前只有"已绑定车机 MAC"的分支才会判睡眠，
                    //   于是**没绑车机的新用户永远不进睡眠、一直扫**（用户报的耗电大头）。
                    //   ⚠ 位置仍有讲究：必须放在**主循环**里而不是 evaluateProximity 末尾 ——
                    //     那条函数里有两处"没有有效样本就 return"（失联 / 连接断），而"人已远离"
                    //     恰恰总走那两条路，放它末尾等于永远判不到。
                    maybeEnterSleep()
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

    /** ★★★ 3.15.33：上一次「低频发现扫」窗口结束的时刻（控制"停 3 秒"）。 */
    private var lastDiscoverScanAt = 0L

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

    // ★★★ 3.14.136（路 1 验证）：**熄屏/亮屏事件 → 主动重建扫描注册**。
    //   实测（2026-10-05 12:08~12:10）：熄屏后系统把扫描回调整个掐掉，120 秒一条都没有；
    //   而 120 秒后自愈重建 → 立刻恢复 ⇒ 那一刀用「重新注册」来抵消。
    //   触发频率极低（熄屏是低频事件），不会碰 Android 的后台扫描配额；
    //   外加 5 秒防抖，防止反复快速开关屏幕时连着重启。
    private var lastScreenRebuildAt = 0L
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val on = intent?.action == Intent.ACTION_SCREEN_ON
            // ★ 3.14.193：省电休眠中 → 熄屏/亮屏不重建扫描。
            //   休眠的前提就是"人已远离 + 已锁车 + 人已静止"，此时熄屏/亮屏只是用户在别处用手机，
            //   与车无关；把它当成"扫描卡住"去重建，等于顺手把休眠打断。
            if (sleepMode) return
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

        // ★★★ 3.15.87（用户「多车场景扫描慢一定要解决」）：**随机地址车型按真身过滤（最高优先级）**。
        //   随机地址车型广播地址会变、不能用 MAC filter；但它 6 字节「真身」稳定写进厂商数据
        //   ⇒ 用 setManufacturerData 精确匹配，入口就干净（车多也只回调本车）。
        //   真身来源 = BLE_CAR_IDENTITY（rebind 时写入、云端 bluetoothMacAddress 权威值）。
        if (identityFilterUsable && AdvancedConfig.bool("scan.mfrFilter")) {
            val identity = try {
                CredentialManager.get(CredentialManager.BLE_CAR_IDENTITY, "").trim()
            } catch (_: Throwable) { "" }
            if (identity.isNotEmpty()) {
                com.qinl.car.pub.bluetooth.BydBleSignClient.buildIdentityFilter(identity)?.let {
                    return listOf(it)
                }
            }
        }

        // ★★★ 3.15.85（P3）：已认车 + 车机用**静态广播地址**（实测广播地址==绑定地址）⇒ 
        //   改用「按设备地址(MAC)」单条过滤：命中即回调，**入口就干净**（不再收进附近别的比亚迪车），
        //   也就不再依赖 onScanResult 的 MAC 排他兜底。地址字符串非法时回落 UUID 分支。
        if (macFilterUsable && AdvancedConfig.bool("scan.macFilter")) {
            try {
                return listOf(ScanFilter.Builder().setDeviceAddress(mac).build())
            } catch (_: Throwable) {
                // 地址不合法（历史脏值）⇒ 走 UUID 过滤，别把扫描整个搞废
            }
        }

        // ★ 3.14.139：保留 Service-UUID 过滤（可能对熄屏存活有功）；「别的车」由 onScanResult 的 MAC 排他挡住。
        // ★ 3.15.67：新车机（U8 等）广播的是**第二套服务 UUID**（00003008 系）—— 只挂 42594420
        //   会把它们整个滤掉（表现就是「找不到车」）⇒ 三组都挂，任一命中即投递（多 filter 之间是「或」）。
        val S = com.qinl.car.pub.bluetooth.BydBleSignClient
        return listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(S.BYD_CAR_SERVICE_UUID)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(S.BYD_SERVICE_UUID_NEW)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(S.BYD_SERVICE_UUID_NEW16)).build()
        )
    }

    /**
     * ★★★ 3.15.85（P3）：**进程内扫描过滤方式自适应切换**。
     *
     * 判据 = onScanResult 观察到的「广播地址是否 == 绑定地址」：
     *  · 恒等 ⇒ 该车机用**静态广播地址** ⇒ 可安全改用 MAC 单过滤（[macFilterUsable] = true）；
     *  · 不等（真身匹配、地址变）⇒ **随机地址** ⇒ 必须回退服务 UUID 过滤（MAC 过滤会一条都收不到）。
     *
     * 切换后 `bumpScanFilterEpoch()` 让扫描主循环重挂 filter。只在状态真正翻转时记日志，避免刷屏。
     */
    private fun noteMacFilterUsable(usable: Boolean) {
        val want = usable && AdvancedConfig.bool("scan.macFilter")
        if (!setMacFilterUsable(want)) return
        bumpScanFilterEpoch()
        if (want) {
            log("✓ 车机用静态广播地址 → 进程内扫描改用 MAC 过滤（入口更干净，不再收别的比亚迪车）")
        } else {
            log("· 车机广播地址会变（随机地址）→ 进程内扫描回退服务 UUID 过滤")
        }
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
    private suspend fun lowPowerWindowScan(adapter: BluetoothAdapter, windowMs: Long = SCAN_DURATION) {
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
            // ★★★ 3.15.80（用户 2026-10-11「没登录还是扫不到」）：**LOW_POWER → BALANCED**。
            //   根因：0.5s 的短窗口 + LOW_POWER 占空比极低（窗口内有效接收不足 100ms），
            //   而 BLE 广播间隔本身 1~2s ⇒ 命中率极低（真机日志实证：无过滤扫 20s「未收到任何
            //   蓝牙广播」= 一条都没命中）。BALANCED 在同样的短窗口内有效接收 ~40% 时间，
            //   命中率提高一个量级；总占空比仍受短窗口限制（0.5s / 3s），耗电可控。
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setReportDelay(0)
            .build()
        resetCandidate()
        try {
            scanner.startScan(inAppFilters(), settings, scanCallback)
            delay(windowMs)
            scanner.stopScan(scanCallback)
        } catch (_: Throwable) {
            try { scanner.stopScan(scanCallback) } catch (_: Throwable) {}
        }
        evaluateProximity()
    }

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
            sLastAnyCbAt = lastAnyCbAt   // ★ 3.15.80：镜像到静态量，供 CDM 诊断面板跨实例读取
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
    private fun evaluateProximity(roundGapMs: Long = SCAN_ROUND_MS) {
        // ★★★ 3.14.143（用户 2026-10-06：「去掉广播 专注连接 开始做」）：
        //
        //   数据源 = **[GattProbe] 的 GATT 连接态 RSSI**，不再读广播。
        //   广播那条路在连接建立后必然收不到（车机被连着就不广播，3.14.142 实测 3 分钟零收获），
        //   而连接态 RSSI 是每秒一个值、100% 有效、3 分钟零断开、熄屏也照样读。
        //
        //   ★★★ 3.15.49（用户 2026-10-11）：判定方案二选一**已取消**。本函数只保留**阈值方案**
        //     （3.15.6 及以前的「三段迟滞 + 连续确认」，参数 = 进入/离开阈值 + 去抖次数）；
        //     趋势判定改为叠加在阈值之上的**两个可选开关**（见下方 [unlockTrend] / [leaveTrend]）。
        if (actionBusy) return           // 直控执行中（探针会被控车流程牵连），本轮跳过

        val now = System.currentTimeMillis()

        // ══════════ ★★★ 3.15.49（用户 2026-10-11）：趋势判定改为**两个可选开关** ══════════
        //   阈值方案**永远生效、不可取消**；趋势只作为叠加选项（见下方判定分流）：
        //     · unlockTrend ⇒ 解锁走**串联**（阈值达标 ∧ 趋势递增）
        //     · leaveTrend  ⇒ 锁车走**并联**（阈值达标 ∨ 趋势递减）
        //   默认全关 ⇒ 行为 = 3.15.6 阈值方案（零回归）。开关每轮现读 ⇒ 改了下一轮即生效。
        //   ⚠ 趋势链（[feedTrend] / [trendGroups] / [rate]）**无条件喂养**、不依赖开关 ——
        //     开关只在判定时决定"要不要用趋势结果"，所以中途开/关不需要重建窗口。
        val unlockTrend = CredentialManager.trendUnlock()
        val leaveTrend = CredentialManager.trendLeave()

        // ── 两套参数（各自独立；只读自己那套，另一套仅用于诊断日志展示）─────
        //   阈值方案：进入阈值 / 离开阈值 / 去抖**次数**（3~15，默认 5）
        val enterThreshold = CredentialManager.getInt(CredentialManager.RSSI_ENTER, DEFAULT_RSSI_ENTER)
        val exitThreshold = CredentialManager.getInt(CredentialManager.RSSI_EXIT, DEFAULT_RSSI_EXIT)
        //   ★ 用新 key（[_V2]）：旧 `debounce_count` 默认 3 且**从未生效过**（判定当年写死 6），
        //     沿用会把老用户瞬间变成「3 次 = 0.6 秒」⇒ 误锁暴增。老 key 一律忽略。
        val farConfirm = CredentialManager
            .getInt(CredentialManager.DEBOUNCE_COUNT_V2, DEFAULT_DEBOUNCE_COUNT)
            .coerceIn(MIN_DEBOUNCE_COUNT, MAX_DEBOUNCE_COUNT)

        // ── 取样本（连接态 RSSI）──
        val connOk = GattProbe.isConnected()
        val rawConn = GattProbe.lastConnRssi
        val bleValid = connOk && rawConn in RSSI_VALID_MIN..-1
        val sampleValid = bleValid
        val rawSample = rawConn
        val srcTag = if (bleValid) "BLE" else "无"

        // ★ 连接活着 ⇒ 车机此刻确实在附近 ⇒ 刷新「新鲜度」
        //   （lastSeenAt 的语义从此是「最近一次确认车在附近」，不再只由广播刷新；
        //     WebBridge 判断"锁车值不值得先试蓝牙"就是读它。）
        if (sampleValid) markSeen()

        // ★★★ 3.15.8：**有效样本喂进分组链**（趋势链，保持不变；无效 / 未连上不喂）。
        //   ⚠ 中断超过 [TREND_STALE_MS] 之后的第一帧：**整条链作废重来**。
        if (bleValid) {
            if (lastSampleAt > 0L && now - lastSampleAt > TREND_STALE_MS) {
                groupAccum.clear(); trendGroups.clear(); stillGroups = 0
            }
            lastSampleAt = now
            feedTrend(rawConn)
        }

        // ★★★ 3.15.85：**净化**（回归外推 + 连续野值阻尼 + EMA）—— 判定输入升级为 [judged]。
        val judged = if (sampleValid) rssiFilter.feed(now, rawSample) else null
        // 自适应迟滞偏移按轮间隔衰减（每 hystDecaySec 秒减 1dB，直至归零）
        rssiFilter.decay(roundGapMs)

        val med = if (bleValid) pushConnSample(rawConn) else Int.MIN_VALUE

        // ── 对外状态（界面/通知读的就是这几个，语义与旧版一致）──────
        lastRssi = if (bleValid) rawConn else -100
        lastRssiAvg = if (bleValid) med.toDouble() else Double.NaN
        lastFound = bleValid
        handshakeVerified = bleValid

        // ── 趋势（3.15.12 核心量）：组值序列的**最小二乘斜率 = 变化速率**(dB/s)；
        //    组数不够 M 个为 NaN。
        //    窗口越长 ⇒ 斜率估计的方差越小（更稳）、对"刚开始变化"的滞后越大（更慢）。
        //    ★ 3.15.49：趋势只在两个可选开关打开时作为判据使用（见下方阈值分支）——
        //      此处**无条件求速率**供其取用，与开关无关（开关改动不影响窗口重建）。
        val rate = trendRate()

        // ── 诊断日志（1 秒一条，这是判读本版的主要窗口）──────────────
        //
        //   ★ 3.15.8 起把**整条组值序列**打出来：出问题一眼能看出「是滑动窗还没换完
        //     （混着旧值）还是真判反了」，以及「静止组数够没够（静止门控是否生效）」。
        if (now - lastProxDiagAt >= PROX_DIAG_MS) {
            lastProxDiagAt = now
            val aliveTxt = if (GattProbe.lastAliveAt > 0L)
                "${(now - GattProbe.lastAliveAt) / 1000}s" else "从未"
            // ★ 3.15.49（用户 2026-10-11）：判定诊断窗口（只剩阈值方案）—— 调参（进入/离开阈值、
            //   去抖次数）与两个趋势开关的效果都看这一行。趋势开关字段：串=解锁串联 / 并=离开并联。
            val swTxt = "解锁=" + (if (unlockTrend) "串" else "关") +
                        " 离开=" + (if (leaveTrend) "并" else "关")
            log("靠近诊断 方案=阈值｜源=$srcTag｜RSSI=" +
                (if (sampleValid) "${rawSample}dBm" else "无") +
                "｜净化=${judged ?: "无"}｜中位=${if (med != Int.MIN_VALUE) "${med}dBm" else "无"}" +
                "｜阈值 进$enterThreshold/离$exitThreshold(偏移${rssiFilter.offsetDbm})" +
                "｜确认 近$nearStreak·远$farStreak｜趋势 $swTxt" +
                "｜速率=${if (rate.isNaN()) "—" else "%.1f".format(rate)}dB/s" +
                "｜状态=$currentState｜连=${if (connOk) "是" else "否"}" +
                "｜失联=$aliveTxt" +
                "｜屏=${if (isScreenOn()) "亮" else "灭"}" +
                (if (rebuildSilentUntil > now) "｜静默剩${(rebuildSilentUntil - now) / 1000}s" else ""))
        }

        // ★★★ 3.15.49（用户 2026-10-11）：原「趋势方案」整块（①~⑤：组+滑动窗口+速率判定）已移除
        //   —— 趋势不再作为与阈值并列的独立方案，改为叠加在阈值之上的**两个可选开关**
        //   （unlockTrend 串联 / leaveTrend 并联），判定逻辑见下方阈值分支。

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
            log("靠近诊断·疑似解冻恢复（本轮间隔 ${roundGapMs / 1000}s，" +
                "正常 ${SCAN_ROUND_MS}~${SCAN_ROUND_MS_NO_SENSOR}ms）→ 失联判据不可信，本轮不判锁车")
        }
        if (!sampleValid && !thawed && GattProbe.lastAliveAt > 0L) {
            val aliveMs = now - GattProbe.lastAliveAt
            if (aliveMs >= CONN_LOST_LOCK_MS && currentState != State.FAR) {
                currentState = State.FAR
                proximityState = "远离"
                nearStreak = 0
                farStreak = 0
                rssiTrendDir = -1
                // ★ 3.15.85：失联 = 无样本 ⇒ 净化链清空；同记一次「上锁成功」的迟滞
                rssiFilter.reset()
                rssiFilter.onSuccess(false)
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
        //   ★★★ 3.14.145（用户 2026-10-06「我到车跟前 2 秒钟，他才解锁」）：
        //   **解锁改用最新样本，锁车仍用中位数**。中位窗对「刚走近」是**滞后**而不是保护：
        //   人已到跟前、最新样本 -42，窗里却还压着两个 -76 的旧值 ⇒ 中位数仍是 -76 ⇒ 白等一轮。
        //   解锁误判的代价（车自己开了）本来就远小于误锁，而下面**照样要求连续 CONN_NEAR_CONFIRM
        //   轮** ⇒ 单点野值依然过不去（野值是一秒强一秒弱，连不过两轮）。
        //   锁车方向相反：继续用中位窗抗野值 + 连续确认轮 ⇒ 判锁时间与提速前等价。
        // ★★★ 3.15.85：**自适应迟滞偏移**生效 —— 实际阈值 = 用户设阈值 + 动态偏移（咚咚同款）。
        val enterEff = enterThreshold + rssiFilter.offsetDbm
        val exitEff = exitThreshold + rssiFilter.offsetDbm
        // 解锁：取「原始样本 ∨ 净化值」的较大者 —— 不牺牲走近时的响应速度；
        // 锁车：用**净化值**（EMA）—— 抗连续野值造成的误锁（原中位窗只能抗单点）。
        val nearHit = sampleValid && judged != null &&
            (rawSample >= enterEff || judged >= enterEff)
        val farHit = judged != null && judged <= exitEff
        when {
            // ★★★ 3.15.84（用户 2026-10-12）：**解冻轮（thawed）的采样整体不可信 —— 两个方向都不累积**。
            //   现象：08:41:30 检测到运动刚恢复扫描（间隔 23s ≫ 正常 200~500ms），日志已打
            //   「失联判据不可信，本轮不判锁车」；但同一个采样照样走进下面 farHit 累积判定 ⇒
            //   一边说不可信、一边用不可信的单点（中位 = 单样本 -91）**同一轮判了「远离→锁车」**。
            //   修法：这一轮既不判近、也不判远（清零两个 streak），要求**解冻后重新攒满确认轮**
            //   （正常轮隔 200/500ms ⇒ 锁车最多晚一轮，不会漏锁）。趋势判据同理由 [lockHit] 的
            //   `!thawed` 挡掉（趋势速率在刚解冻那轮也是拿旧窗算的，不可信）。
            thawed -> { nearStreak = 0; farStreak = 0 }
            nearHit -> { nearStreak++; farStreak = 0 }
            farHit -> { farStreak++; nearStreak = 0 }
            else -> { nearStreak = 0; farStreak = 0 }   // 中间段必须清零，否则会累积成误判
        }

        // 对外方向（[isDrivingLike] 读它）：正在攒「靠近」= 递增；正在攒「远离」= 递减；否则 0。
        rssiTrendDir = when {
            nearStreak > 0 -> 1
            farStreak > 0 -> -1
            else -> 0
        }

        // ★★★ 3.15.49（用户 2026-10-11）：两个可选趋势开关的判据。
        //   · trendUp   = 递增（rate ≥ +[TREND_RATE_MIN]=2.0 dB/s）
        //   · trendDown = 强递减（rate ≤ −[TREND_RATE_HYST_LOCK]=5.0 dB/s，与迟滞带一致）
        //   速率为 NaN（窗口未就绪 / 样本不足）⇒ 视为"趋势暂不可用"，两个条件都不成立。
        val trendUp = !rate.isNaN() && rate >= TREND_RATE_MIN
        val trendDown = !rate.isNaN() && rate <= -TREND_RATE_HYST_LOCK

        // ── 解锁：阈值连续确认（必过）**∧**（若开「解锁趋势判定」）趋势递增 —— **串联** ──
        //   串上趋势后：人在远处、只是转身动了一下（RSSI 无上升趋势，或根本没到进入阈值）⇒ 不解锁。
        if (currentState != State.NEAR && nearStreak >= CONN_NEAR_CONFIRM && (!unlockTrend || trendUp)) {
            currentState = State.NEAR
            proximityState = "靠近"
            // ★ 3.15.85：解锁成功 → 动态偏移往**负**走（更难再判远/锁车），防刚解锁又锁
            rssiFilter.onSuccess(true)
            log(">>> 靠近（源=$srcTag RSSI=$rawSample 净化=$judged ≥ 进入阈值 $enterEff，近$nearStreak" +
                (if (unlockTrend) "｜趋势+${"%.1f".format(rate)}dB/s" else "") + "）→ 蓝牙解锁 <<<")
            refreshNotification(force = true)
            pushState()
            autoAction("unlock")
            return
        }

        // ── 锁车：阈值连续确认 **∨**（若开「离开趋势判定」）趋势强递减 —— **并联** ──
        //   并上趋势后：远场梯度平缓、慢速走远时阈值上不去，趋势递减可提前放行，治"走出范围还不锁"。
        //   ★★★ 3.15.84：外加 `!thawed` —— 刚解冻那轮的**趋势速率**同样是拿解冻前的旧窗算的，
        //   不可信；阈值那条已靠 streak 清零挡住，这里补上趋势那条（两条判据都要挡全）。
        if (currentState != State.FAR && !thawed && (farStreak >= farConfirm || (leaveTrend && trendDown))) {
            currentState = State.FAR
            proximityState = "远离"
            // ★ 3.15.85：上锁成功 → 动态偏移往**正**走（更难再判近/解锁），防刚锁又解锁
            rssiFilter.onSuccess(false)
            log(">>> 远离（源=$srcTag 净化=$judged ≤ 离开阈值 $exitEff，远$farStreak/$farConfirm" +
                (if (leaveTrend && trendDown) "｜趋势${"%.1f".format(rate)}dB/s" else "") + "）→ 蓝牙锁车 <<<")
            refreshNotification(force = true)
            pushState()
            autoAction("lock")
        }
    }

    /**
     * ★★★ 3.15.12：窗口 [trendGroups] 的**最小二乘斜率 = 变化速率**（dB/s）。
     *
     *   · 组数不够 M 个 ⇒ 返回 [Double.NaN]（调用方据此"不判定"）；
     *   · 纯噪声窗口斜率≈0 ⇒ 返回 ~0.0（自然落进"无趋势"档，不会误判方向）。
     *
     *   x 取组在窗口内的序号 0..M-1（等间隔，**1 组恒 = 1 秒**）⇒ 斜率单位 = dB/组，
     *   数值上就等于 **dB/s**，所以阈值可以直接按速率写（[TREND_RATE_MIN] 等）。
     *
     *   ⚠ 3.15.8~3.15.11 这里曾经再乘一个 `(n-1)`（「等效总变化量」）——那会让窗口越长
     *     阈值相对越松（放大 Δ），滑条调大反而更容易触发、更易误触，且响应时间调不动。
     *     3.15.12 去掉该因子，理由与实测见常量区 [DEBOUNCE_SECS_MIN] 上方的注释。
     */
    private fun trendRate(): Double {
        val n = trendGroups.size
        if (n < maxGroups()) return Double.NaN
        var sx = 0.0; var sy = 0.0; var sxy = 0.0; var sxx = 0.0
        var i = 0
        for (v in trendGroups) {
            val x = i.toDouble()
            sx += x; sy += v.toDouble(); sxy += x * v; sxx += x * x
            i++
        }
        val den = n * sxx - sx * sx
        if (den == 0.0) return 0.0
        return (n * sxy - sx * sy) / den
    }

    // ═══════════ ★★★ 3.14.193 建 / 3.14.196 升级：运动门控（扫描直接跟随运动）═══════════
    //
    //  用户原话（2026-10-09）：「**运动检测要灵敏。通知栏和前端显示都要同步跟上。不然用户以为
    //  这个检测不灵敏。运动状态立马拉起扫描。运动停止，30 秒后自动关闭扫描。**」
    //
    //  193 那版把"不动"当**唤醒器**（能不能睡另有"已远离 + 车已锁 + 静止"三条 + 60 秒宽限期），
    //  用户实测的感受是**不灵敏** —— 他站在车边不动时"已远离"不成立，扫描照旧一直跑。
    //  ⇒ 196 按他的口径改成**直接跟随运动**：
    //      一动 ⇒ 立刻拉起扫描（[MotionGate] 的 onMotion 回调）；
    //      停止满 [MotionGate.FRESH_MS]（30 秒）⇒ 关扫描（[maybeEnterSleep]）。
    //    灵敏度由**计步器**兜住（用户在设置页授予「运动识别」即生效，见 [MotionGate]）。
    //
    //  ★★★ 3.15.7（用户 2026-10-09 第 4 条）：在"跟随运动"之上再加一条 ——
    //    **"手机在动"未必是"人在走"**：人在开车时手机随车一起动，传感器照样报"在动"，
    //    于是扫描一直跑、白耗电。区分办法 = 看**人车相对运动趋势**：
    //      有趋势（递增/递减）⇒ 人在走近/走远 ⇒ 该扫；
    //      趋势恒为 0 且车一直连得上 ⇒ 人和车一起在动 = **在开车** ⇒ 不该扫。
    //    实现集中在 [shouldKeepScanning]（两个调用点共用，避免两处条件不一致）。
    //
    //  ★★★ 3.15.9：上面这条 ⑤ **必须"持续成立" [DRIVING_HOLD_MS] 才认**。现场实锤（10-09）：
    //    21:14:14 走到车边站住 → **21:14:18 就判"在开车"**（只停了 4 秒）、20:27:24 同理（13 秒），
    //    两次都把"人在车边"停掉扫描+探针 ⇒ 之后走远不锁、走近不解。
    //    根因 = `MotionGate.isMoving()` 是"最近 [MotionGate.FRESH_MS]=30 秒内动过"，**不是"此刻在动"**。

    /**
     * ★★★ 3.15.7：**"现在该不该继续扫描"的唯一判据**（[maybeEnterSleep] 与 [enterSleep] 共用）。
     *
     *  返回 true = 继续扫；false = 可以睡（停扫描 + 停探针）。
     *
     *  三条铁底（缺条件就不许把功能做没）：
     *    ① App 在前台 ⇒ 恒 true（用户正开着界面，什么都不用判断，长扫描 —— 3.15.1 定案）；
     *    ② 拿不到任何运动传感器 ⇒ 恒 true（[MotionGate.isAvailable]）；
     *    ③ 刚被叫回来的观察窗内 ⇒ 恒 true（[scanGraceUntil]）。
     *
     *  然后是"有没有必要扫" —— **扫描的目的只有一个：发现人车相对运动**。
     *    ④ 手机静止满 [MotionGate.FRESH_MS]（30 秒）⇒ 没必要扫；
     *    ⑤ ★★★ **手机在动、但"人车无相对运动"（趋势恒为 0）⇒ 这是"在开车"的特征**
     *       （人和手机一起随车动，与车的位置从来没变）⇒ 也没必要扫。
     *       用户 2026-10-09 第 4 条原话：「没有趋势说明人和车辆不做相对运动。这个就不能再去控车了，
     *       运动感知的逻辑也要把这一块加上，不然人在开车的过程中，他还是会一直扫描，费电，
     *       所以运动状态要确保是人运动。而不是在开车。」（不控车那一半在 [evaluateProximity]）
     *
     *  ⚠ ⑤ 的成立条件很**严**，必须三条同时满足**且连续保持 [DRIVING_HOLD_MS]（120 秒）**，
     *    才敢判"在开车"：
     *       [trendReady]（组数够 M 个）+ `rssiTrendDir == 0`（无相对运动）+ [GattProbe.isConnected]。
     *     —— 人在走路时趋势会变（递增/递减）⇒ 不睡；
     *        人还没走到车边、根本连不上车 ⇒ 也不睡（保守，宁可多扫一会儿）；
     *        ★ 人**站在车边**，最多撑 30 秒（此后 `isMoving()` 变 false ⇒ 条件断、计时清零）
     *          ⇒ **永远凑不满 120 秒**，不会再被误判成"在开车"。
     *        只有"连得好好的、位置又一直不变"这一种情况才判"在开车"。
     */
    private fun shouldKeepScanning(): Boolean {
        if (QinlApp.appInForeground) return true
        if (!MotionGate.isAvailable()) return true
        if (System.currentTimeMillis() < scanGraceUntil) return true
        if (!MotionGate.isMoving()) return false              // ④ 静止 ⇒ 可以睡
        // ⑤ 在动：再区分"人在走"与"人在开车"
        //
        //   ★★★ 3.15.9：**必须"持续成立" [DRIVING_HOLD_MS] 才认**（原先是当轮成立就当开车）。
        //     为什么：`isMoving()` = "最近 30 秒内动过" ≠ "此刻在动" ⇒ 人**刚走到车边站住**的那
        //     30 秒里条件会被误命中（现场 21:14:18 只站了 4 秒就被判"在开车"、20:27:24 同理）。
        //     站车边最多撑 30 秒就会因 `isMoving()` 变 false 而自动清零 ⇒ 永远凑不满 120 秒；
        //     真开车是分钟级持续 ⇒ 照常省电。
        val drivingLike = trendReady() && rssiTrendDir == 0 && GattProbe.isConnected()
        if (!drivingLike) {
            drivingLikeSince = 0L
            return true
        }
        val nowMs = System.currentTimeMillis()
        if (drivingLikeSince == 0L) drivingLikeSince = nowMs
        return nowMs - drivingLikeSince < DRIVING_HOLD_MS
    }

    /** ★ 3.15.7：把"为什么可以睡"写成一行，给日志和通知用。 */
    private fun sleepWhyText(): String {
        if (!MotionGate.isMoving()) {
            val ago = MotionGate.lastMotionAgoMs()
            return "已静止 " + (if (ago >= 0) "${ago / 1000}s" else "—")
        }
        val held = if (drivingLikeSince > 0L)
            (System.currentTimeMillis() - drivingLikeSince) / 1000 else 0L
        return "在动但人车无相对运动（趋势=0）已持续 ${held}s ≥ ${DRIVING_HOLD_MS / 1000}s，判为在开车"
    }

    /**
     * 每轮判定后问一次：「该不该继续扫？」不该就关扫描省电。
     *
     *  ⚠ 真正的动作在 [enterSleep]，而且**必须 post 到主线程** ——
     *    本函数是在扫描协程里调的，而 enterSleep 要 cancel 的正是那条协程自己。
     */
    private fun maybeEnterSleep() {
        if (sleepMode) return
        if (shouldKeepScanning()) return
        handler.post { enterSleep() }
    }

    /**
     * 关扫描（省电）：停扫描 + 停探针，只留运动传感器在监听（计步/显著运动都跑在硬件 hub 里，很省电）。
     *
     * ⚠ 只在**主线程**执行（[maybeEnterSleep] 与唤醒钩子都 post 过）。
     */
    @Synchronized
    private fun enterSleep() {
        if (sleepMode) return
        // 再确认一次：post 排队期间状态可能已变 ⇒ 那就别关。
        if (shouldKeepScanning()) return
        sleepMode = true
        sleepSinceAt = System.currentTimeMillis()
        val why = sleepWhyText()
        log("运动门控 ▶ 停扫描（$why）→ 停扫描、停探针；一动立刻恢复；最长 ${SLEEP_MAX_MS / 60_000} 分钟自动唤醒")
        // ★★★ 3.15.9：**睡下去的同时把运动门控"重新武装"**。
        //   不重新武装的后果（10-09 现场）：若是在"运动途中"睡的（人刚走到车边站住被判在开车），
        //   MotionGate 里 `lastMotionAt` 还是新鲜的 ⇒ 之后一路走远都**不算跃变** ⇒ onMotion 永不触发
        //   ⇒ 扫描永远叫不回来，只能等 30 分钟兜底。清零后：睡中走一步就立刻醒。
        try { MotionGate.rearmOnSleep() } catch (_: Throwable) {}
        try { scanJob?.cancel() } catch (_: Throwable) {}
        scanJob = null
        continuous = false
        scanRegistered = false
        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Throwable) {}
        try { GattProbe.stop() } catch (_: Throwable) {}
        // ★ 3.14.196：通知栏与前端**立刻**显示"已停扫描（省电）"，不等下一轮。
        refreshMotionUi("运动停止 · $why")
        handler.removeCallbacks(sleepWatchdog)
        handler.postDelayed(sleepWatchdog, SLEEP_MAX_MS)
    }

    /**
     * 恢复扫描：把扫描与探针叫回来。三条触发路径 ——
     *   ① 检测到运动（[MotionGate] 的 onMotion 回调）—— **主要路径**；
     *   ② 外部请求唤醒（打开 App / 点「扫描附近车机」/ 手动控车 / 自动绑定，走 [requestWake]）；
     *   ③ 定时兜底（[sleepWatchdog]，最长 30 分钟，防传感器长时间不触发）。
     *
     * ⚠ 服务被拉起 / 进程重启**不走这里** —— 那条路在 [onCreate] 里直接把 sleepMode 清成 false。
     */
    @Synchronized
    private fun exitSleep(reason: String) {
        if (!sleepMode) return
        val slept = if (sleepSinceAt > 0L) (System.currentTimeMillis() - sleepSinceAt) / 1000 else 0L
        sleepMode = false
        sleepSinceAt = 0L
        lastWakeAt = System.currentTimeMillis()
        // ★★★ 3.15.1 二次（第 5 条「五和四的改动方式一样」）：**每次被叫回都给 30 秒观察窗**。
        //   没有它，30 分钟兜底唤醒（sleepWatchdog）之后 lastMotionAt 还是 30 分钟前那个值
        //   ⇒ isMoving() 立刻 false ⇒ 下一轮马上又睡回去 = "醒了等于没醒"。
        grantScanGrace()
        handler.removeCallbacks(sleepWatchdog)
        log("运动门控 ■ 恢复扫描（$reason）｜停了 ${slept}s → 扫描与探针已叫回")
        if (isRunning) {
            restartScanning()
            try { GattProbe.ensureStarted(this) } catch (_: Throwable) {}
        }
        // ★ 3.14.196：通知栏/前端**立刻**从"已停扫描"切回"运动中 · 扫描中"。
        refreshMotionUi("运动恢复（$reason）")
    }

    /**
     * ★★★ 3.14.196：把「运动 / 扫描」的实时状态**立刻**同步到通知栏与前端。
     *
     *  为什么要一个专用入口 —— 用户点名「**通知栏和前端显示都要同步跟上**」：
     *  原有的刷新都挂在**扫描循环**里（每轮 pushState + 2 秒节流的 refreshNotification），
     *  而"运动开始"与"运动停止满 30 秒"这两个关键时刻**恰好都不在那条链上**
     *  （一个发生在睡中、扫描循环没跑；另一个刚把循环停掉）⇒ 界面/通知会停在旧状态，
     *  看起来就像"这个检测不灵敏"。
     *
     *  [pushState] 内部虽也调 refreshNotification，但它有 2 秒节流；这里**再直接 updateNotification
     *  一次**，保证通知栏与前端同一拍更新；[reason] 非空时额外留一行日志便于回看。
     */
    private fun refreshMotionUi(reason: String?) {
        try { pushState() } catch (_: Throwable) {}
        try { updateNotification(notificationText()) } catch (_: Throwable) {}
        if (reason != null) {
            try { log("运动状态同步：$reason") } catch (_: Throwable) {}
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
        // ★★★ 3.15.44（方案 B）：服务刚重建的静默期内**不执行自动控车**。
        //   状态机此时已把 currentState 收敛到正确档位（见调用点），静默期过后不会补发，
        //   所以这一刀只吃掉「重建瞬间的误触发」，不影响真正的走近/离开事件。
        val silentLeft = rebuildSilentUntil - System.currentTimeMillis()
        if (silentLeft > 0L) {
            log("自动${if (action == "unlock") "解锁" else "锁车"} → 已抑制：服务刚重建，" +
                "静默期剩余 ${(silentLeft + 999) / 1000}s（方案 B）")
            return
        }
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
            // ★★★ 3.15.29（用户 2026-10-10）：**自动控车同样过车况门控** ——
            //   车辆运行中一律不执行任何远程控制（走近不解锁 / 走远不锁车）；目标状态已达成则跳过；
            //   判不出（缓存过期/没有）→ 默认执行。判据与手动路径**同源**（CarStateGate），不另起一套。
            when (val g = try { CarStateGate.gate(action) } catch (_: Throwable) { null }) {
                is CarStateGate.Decision.Block -> {
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 已阻止：${g.why}")
                    ActionFeedback.report(this@BleScanService, action, false, "车况门控", g.why)
                    return@launch
                }
                is CarStateGate.Decision.Done -> {
                    log("自动${if (isUnlock) "解锁" else "锁车"} → 跳过：${g.why}")
                    return@launch
                }
                else -> {}
            }
            // 开关：走近解锁 / 离开锁车可单独关
            if (isUnlock && !com.qinl.car.pub.wui.BleRuntime.autoNear(this@BleScanService)) {
                log("走近自动解锁已关闭，跳过")
                return@launch
            }
            if (!isUnlock && !com.qinl.car.pub.wui.BleRuntime.autoFar(this@BleScanService)) {
                log("离开自动锁车已关闭，跳过")
                return@launch
            }

            // ★★★ 3.15.73（用户 2026-10-11：「非运动状态下禁止锁车。有些用户手机放在车里、
            //   人走了，但是有时候会锁车。开启这个选项后，锁车之前必须判断一次运动状态：
            //   1 秒内有运动就执行，没有运动就挡掉」）：
            //   自动锁车前的**运动闸门** —— 只作用于「离开自动锁车」，手动锁车不拦
            //   （人要主动锁车时手机常在支架上静止，计步器/显著运动都不会触发，拦了会变成
            //   「点锁车没反应」）。取不到运动传感器 ⇒ 闸门不生效、照常锁车（否则会永久锁不了车）。
            if (!isUnlock && com.qinl.car.pub.wui.BleRuntime.lockNeedMotion(this@BleScanService)) {
                if (MotionGate.isAvailable()) {
                    val ago = MotionGate.lastMotionAgoMs()
                    if (ago < 0L || ago > MOTION_LOCK_WINDOW_MS) {
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lockMotionBlockLogAt > MOTION_BLOCK_LOG_MS) {
                            lockMotionBlockLogAt = nowMs
                            val why = if (ago < 0L) "未检测到运动"
                            else "最近运动在 ${ago}ms 前（>${MOTION_LOCK_WINDOW_MS}ms）"
                            log("离开自动锁车 → **挡掉**：非运动状态（$why）—— 「非运动不锁车」已开启")
                            CmdLogStore.add(this@BleScanService, CmdLogStore.Item(
                                ts = nowMs, action = action,
                                cn = ActionFeedback.cn(action),
                                via = "已挡掉·非运动", ok = false,
                                detail = "非运动不锁车：$why",
                                costMs = 0L, trigger = trig, rssi = rssiForLog(), phone = phoneSt))
                        }
                        return@launch
                    }
                    log("离开自动锁车 → 运动闸门通过（最近运动 ${ago}ms 前）")
                } else {
                    log("离开自动锁车 → 运动闸门**未生效**：本机无可用运动传感器（照常锁车）")
                }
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
            // ★★★ 3.15.84（用户 2026-10-12「PLATE_1004 蓝牙联动白等 19.3s」）：**判据补上「信号」这一维**。
            //   旧判据只看「GATT 是否连着」—— 本例探针秒连上（gattConn=true）⇒ 照试蓝牙 ⇒ 但那条
            //   连接 RSSI -91、5 秒就断（心跳 0/0）⇒ 白等 19.3s（熄火 + 锁车各超时一次），
            //   而**同一时刻云端 4.4s 就锁上了**。
            //   新增：GATT 虽连着、但**连接 RSSI 已 ≤ [BLE_USABLE_MIN]**(-85) 时判「蓝牙无望」，直接走云端。
            //   ⚠ 必须「云端账号可用」才跳过 —— 否则**纯蓝牙用户（没配云端账号）会被这条判据锁不上车**。
            //   云端账号判定同源：CredentialManager.BYD_USERNAME 非空（登录直连 / 账户页保存过即有）。
            val connRssi = lastRssi
            val bleTooWeak = gattConn && connRssi in RSSI_VALID_MIN..BLE_USABLE_MIN
            val cloudReady = try {
                CredentialManager.get(CredentialManager.BYD_USERNAME).isNotBlank()
            } catch (_: Throwable) { false }
            val skipBleFar = !isUnlock && gattRunning && (!gattConn || (bleTooWeak && cloudReady))
            if (!isUnlock && gattRunning && bleTooWeak && !cloudReady) {
                log("自动锁车：连接信号 $connRssi dBm 很弱、但未配云端账号 —— 仍试蓝牙（避免锁不上）")
            }

            // ★★★ 3.15.3（2026-10-09，用户「Ab」）：蓝牙失败**真因**要带到云端兜底的文案里。
            //   否则台账/通知只显示云端那句（如"还没填比亚迪账号 / 密码"），
            //   把蓝牙的真因（如"车机不认这把蓝牙钥匙"）盖掉 —— 用户看不出哪一环坏了。
            //   作用域必须盖到下面的 reportGate，所以在 if 之外声明。
            var bleFailWhy = ""
            if (mac.isNotEmpty() && keyOk && !skipBleFar) {
                // 直控期间挂起靠近判定（actionBusy），避免 GATT 占用期被误判。
                beginAction()
                var bleOk = false
                var bleDetail = ""
                // ★ 3.14.150：锁车联动开关 —— 关掉时上锁只发单条 0x07，台账/通知标签也要跟着改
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
                    return@launch
                }
                bleFailWhy = bleDetail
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
            reportGate(key, bleFailed = mac.isNotEmpty() && keyOk, bleWhy = bleFailWhy)

            // ★★★ 3.15.48（用户 2026-10-11 指令「自动控车整套控制走完 5 秒后云端复核一次，
            //   只针对未成功的」）：
            //   能走到这里 = 本次自动控车**没有**被蓝牙确认成功（成功分支已在上面 return@launch）。
            //   —— 蓝牙"未回执 / 失败 / 不可用"时云端虽已兜底，但云端本身也常拿不到车端终态
            //   （见 reportGate 注释），所以再给一次**确定性收口**：5 秒后读真车况，
            //   目标未达成才补发一次（幂等），已达成则不动。成功路径绝不进这里（= 只针对未成功的）。
            scheduleAutoRecheck(action, isUnlock)
        }
        // 记录本链的 Job 并挂完成回调 —— 只有「自己仍是当前链」时才清方向标记。
        activeActionJob = job
        job.invokeOnCompletion {
            if (activeActionJob === job) activeActionDir = ""
        }
    }

    /**
     * ★★★ 3.15.48（用户 2026-10-11 指令）：**自动控车整套走完 5 秒后，云端复核一次，只针对未成功的**。
     *
     *   触发：只由 [autoAction] 的"**未成功**"路径调用（蓝牙确认成功会 `return@launch`，永不进这里）。
     *   流程：延迟 [AUTO_RECHECK_DELAY_MS] → `BydLocal.brief(force=true)` 拉**新鲜**云端车况 →
     *     · 目标已达成（解锁 → locked=false / 锁车 → locked=true）→ 不动（云端兜底已生效）；
     *     · 目标未达成 → **云端补发一次**（幂等：解锁 = 单条 unlock；锁车 = 云端锁车链）；
     *     · 车况判不出（locked 为 null）→ 不动（宁可不补，也不拿缺字段误判）。
     *
     *   ⚠ 5 秒是用户指定值；车把状态推上云要 3~6 秒，所以复核**必须** `force=true` 现拉，
     *     不能读缓存（缓存是控车前的旧状态，会把"其实成了"误判成"没成"）。
     *   ⚠ 复核补发的两个动作天然幂等（锁/解锁重复发无害），不引入非幂等动作（后备箱/闪灯）。
     */
    private fun scheduleAutoRecheck(action: String, isUnlock: Boolean) {
        val word = if (isUnlock) "解锁" else "锁车"
        CoroutineScope(Dispatchers.IO).launch {
            delay(AUTO_RECHECK_DELAY_MS)
            try {
                val b = try {
                    com.qinl.car.pub.byd.BydLocal.brief(force = true)
                } catch (t: Throwable) {
                    log("自动复核（$word）：拉车况异常 → " + (t.message ?: t.javaClass.simpleName))
                    return@launch
                }
                val locked = b["locked"] as? Boolean
                val wantLocked = !isUnlock
                when {
                    locked == null -> log("自动复核（$word）：车况没取到门锁态，跳过补发")
                    locked == wantLocked -> log("自动复核（$word）：车况已达成（locked=$locked），无需补发")
                    else -> {
                        // ★★★ 3.15.50（用户 2026-10-11「后备箱开启的状态。不进行锁车指令」）：
                        //   复核补发锁车**同样**守这条 —— 后备箱开启中就绝不补发（与 CarStateGate 同规则，
                        //   这里独立判是因为复核用自己的 force 车况、不经过 gate）。
                        if (!isUnlock && b["trunk_open"] == true) {
                            log("自动复核（锁车）：后备箱开启中 → 不补发锁车")
                            return@launch
                        }
                        log("自动复核（$word）：车况 locked=$locked ≠ 目标 $wantLocked → 云端补发一次")
                        if (isUnlock) {
                            CloudCmdQueue.submit("unlock", emptyMap(), object : CloudCmdQueue.Callback {
                                override fun onQueued(id: Int, ahead: Int) {}
                                override fun onRunning(id: Int) {}
                                override fun onDone(
                                    id: Int, ok: Boolean, note: String, detail: String,
                                    cancelled: Boolean, costMs: Long
                                ) {
                                    log("自动复核补发解锁 → ${if (ok && !cancelled) "成功" else "失败"}：" +
                                        detail.ifBlank { note })
                                }
                            })
                        } else {
                            val oc = CloudLockChain.run { m -> log("自动复核补发锁车：" + m) }
                            log("自动复核补发锁车 → ${if (oc.keyOk) "成功" else "失败"}：${oc.detail}")
                            if (oc.keyOk) setLastReportedState("far")
                        }
                    }
                }
            } catch (t: Throwable) {
                log("自动复核异常（$word）：" + (t.message ?: t.javaClass.simpleName))
            }
        }
    }

    /** ★ 3.15.48：自动控车"未成功"后的云端复核延时（用户指定 5 秒）。 */
    private val AUTO_RECHECK_DELAY_MS = 5_000L

    /* ★ 3.15.17（#228，用户 2026-10-10「删除上锁失败警告」）：
       原 3.14.130 的「上锁后 60 秒云端复核 + 没锁上就循环响铃 + 通知栏告警」整条链路已删除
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
            val oc = com.qinl.car.pub.CloudLockChain.run { m -> log("自动锁车：" + m) }
            val good = oc.keyOk
            val d = oc.detail
            log("自动锁车 → ${if (good) "成功" else "失败"}：$d")
            // ★ 3.15.17（#228）：原「无论成败都安排锁后云端校验（没锁上就告警）」已删除。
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
        // ★ 3.14.196：停扫描的文案要**说清"为什么现在不扫了"**，否则用户会以为是坏了。
        //   口径跟着判定走：运动停止满 30 秒 ⇒ 停扫描省电（一动立刻恢复）。
        if (sleepMode) return "已静止 ${MotionGate.FRESH_MS / 1000} 秒 · 停扫描省电（一动即恢复）"
        // ★★ 3.14.32 显示层兜底：`ifBlank` 挡不住「未知」（它不是空串）——
        //   只要上游有人把状态写回「未知」，旧文案就会原样漏到通知栏/锁屏/界面。
        //   这里显式把「未知」也映射成「安全区域」，**让这个字从用户可见面上绝迹**。
        val st = proximityState.let { if (it.isBlank() || it == "未知") "安全区域" else it }
        return try {
            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            when {
                mac.isEmpty() -> "未绑定车机"
                // ★ 3.14.35：权限被撤也要说清楚 —— 少了 BLUETOOTH_SCAN 时
                //   startScan 直接抛 SecurityException / onScanFailed，一条回调都没有，
                //   表现出来和「车不在附近」一模一样。
                !hasPermissions(this) -> "缺少蓝牙权限"
                // ★★★ 3.15.81（用户「在车里一直扫不到」）：**系统定位总开关**没开时，
                //   BLE 扫描静默零回调（见 systemLocationOn 注释）。它比"后台定位"更前置 ——
                //   总开关一关，前台后台都收不到，所以排在「始终允许」前面先报。
                !systemLocationOn(this) -> "请打开系统定位"
                // ★ 3.14.43：后台定位没给「始终允许」→ 切后台/熄屏后系统把扫描结果整个掐掉，
                //   表现就是「前台正常、一进后台就不动作」。必须在通知里把这事说破。
                !hasBackgroundLocation(this) -> "请把定位设为「始终允许」"
                bluetoothAdapter?.isEnabled != true -> "蓝牙已关闭"
                // ★ 3.14.79：老钥匙可用也算就绪 —— 否则登录后通知栏一直挂「钥匙未就绪」，误导。
                (!com.qinl.car.pub.bluetooth.BydBleKeyManager
                    .getInstance(this).isKeyReady &&
                    !com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()) -> "钥匙未就绪"
                // ★ 3.14.194：正常态 = 「远离 · 运动中」这两截，就够用户判断了。
                else -> "$st · ${motionShort()}"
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
        // 休眠是**正常安排**（不是故障），主文案已经说了 —— 这里不再提。
        if (sleepMode) return ""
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
        val lastSeen = if (GattProbe.isConnected()) {
            "车机：已连接"
        } else if (lastSeenAt <= 0L) {
            "车机：未连接 · 低频搜索中（扫 0.5s / 停 3s）"
        } else {
            val s = (System.currentTimeMillis() - lastSeenAt) / 1000
            "车机：未连接 · " + (if (s < 60) "${s} 秒前扫到" else "${s / 60} 分钟前扫到")
        }
        return buildString {
            append(summary).append('\n')
            append(lastSeen).append('\n')
            // ★★★ 3.14.194（用户 2026-10-09：「我得知道他是不是在运动状态。通知栏它也得显示」）
            append(motionText()).append('\n')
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
            append('\n').append(runtimeLine())
            // ★★★ 3.15.71（用户 2026-10-11「写到通知栏上」）：系统级后台常驻（CDM）—— 见 companionLine()
            val cm = companionLine()
            if (cm.isNotEmpty()) append('\n').append(cm)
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
            r.stable -> "后台：✓ 已连续运行 " + KeepAliveHelper.humanDuration(r.uptimeMs)
            muted -> "后台：⚠ 今日被系统清理 ${r.launches} 次（提醒已静音）"
            else -> "后台：⚠ 今日被系统清理 ${r.launches} 次 → 点「去设置保活」"
        }
    } catch (_: Throwable) {
        ""
    }

    /**
     * ★★★ 3.15.71（用户 2026-10-11：「（CDM 状态）写到通知栏上」）：**系统级后台常驻**一行。
     *
     *   原先这个状态只有 [CarCompanion.statusText]，而它**全项目没有调用点** ——
     *   用户在界面、通知栏里都看不到"划掉后台还能不能被系统唤醒"，只能翻日志。
     *   这一行把它摊到通知展开视图里，回答「从哪里能看到它有没有连接」。
     *
     *   判据：[CarCompanion.isAssociated]（关联过 = 系统已接管该车机的进出观测）。
     *   未关联时再分「还有没有自动弹框的机会」（[CarCompanion.canAutoAsk]）——
     *   失败/取消累计到上限后会「停手」，不至于让用户一直等一个不会来的框。
     */
    private fun companionLine(): String = try {
        val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        when {
            !CarCompanion.canObserve() -> "常驻：系统不支持（需 Android 13+）"
            mac.isBlank() -> "常驻：待认车（先连一次车机）"
            CarCompanion.isAssociated(this, mac) -> "常驻：✓ 已开启（划掉后台也能被唤醒）"
            !CarCompanion.canAutoAsk(this) -> "常驻：✗ 未开启（自动弹框已停手）"
            else -> "常驻：✗ 未开启（走到车旁会自动弹框）"
        }
    } catch (_: Throwable) {
        ""
    }

    /**
     * ★★★ 3.14.194 建、3.14.196 改口径：**运动状态**一行（进通知展开视图；主文案另有 [motionShort] 短标）。
     *
     * 用户要的：「我得知道他是不是在运动状态」+「通知栏和前端显示都要同步跟上」。
     * 四种情形都要能一眼分清 —— 它就是「扫描到底开没开、为什么」的答案：
     *   · 运动：正在走动 · 扫描中        —— 扫描正在跑；
     *   · 运动：静止 · N 秒后停扫描      —— 还在扫，倒计时中（让"检测在工作"看得见）；
     *   · 运动：已静止 30 秒 · 扫描已停   —— 这就是"为什么现在不扫了"（一动即恢复）；
     *   · 本机不支持                     —— 不按运动停扫描（行为与没有本功能时一致）。
     */
    private fun motionText(): String = try {
        when {
            !MotionGate.isAvailable() -> "运动：本机不支持（不按运动停扫描）"
            MotionGate.isMoving() -> "运动：正在走动 · 扫描中"
            sleepMode -> "运动：已静止 ${MotionGate.FRESH_MS / 1000} 秒 · 扫描已停（一动即恢复）"
            else -> {
                val left = MotionGate.movingLeftMs() / 1000
                "运动：静止 · ${left} 秒后停扫描"
            }
        }
    } catch (_: Throwable) {
        "运动：未知"
    }

    /** ★ 3.14.194：运动状态**短标**（进通知主文案，通知折叠时也能一眼看到）。 */
    private fun motionShort(): String = try {
        when {
            !MotionGate.isAvailable() -> "无运动传感器"
            MotionGate.isMoving() -> "运动中"
            else -> "静止"
        }
    } catch (_: Throwable) {
        "运动未知"
    }

    private var lastNotifAt = 0L

    // ═══════════ ★★★ 3.15.88：媒体形态通知（可选）═══════════

    /** 当前已建的渠道是不是「媒体形态」—— null 表示还没建过。与开关不一致时重建渠道。 */
    private var currentMediaChannel: Boolean? = null

    /** 懒建的唯一一个 MediaSession；随服务生命周期存活（onDestroy 里 release）。 */
    private var carMediaSession: android.media.session.MediaSession? = null

    /** 懒建的媒体卡片封面位图（512×512，只生成一次）。 */
    private var carCoverArt: android.graphics.Bitmap? = null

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

        b.setContentTitle("BYD 控车")
            .setContentText(text)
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

        // 四颗控车键：requestCode 两两不同（4301-4304），否则后建的覆盖先建的
        val autoOn = try { com.qinl.car.pub.wui.BleRuntime.autoAll(this) } catch (_: Throwable) { false }
        b.addAction(carAction(R.drawable.ic_w_play, "解锁", CarActionRunner.ACTION_UNLOCK, 4301))
        b.addAction(carAction(R.drawable.ic_w_pause, "上锁", CarActionRunner.ACTION_LOCK, 4302))
        b.addAction(carAction(android.R.drawable.ic_menu_upload, "后备箱", CarActionRunner.ACTION_TRUNK, 4303))
        b.addAction(carAction(android.R.drawable.ic_menu_manage,
            if (autoOn) "靠近 开" else "靠近 关", CarActionRunner.ACTION_AUTO, 4304))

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
            val sub = "▶ 解 · ⏸ 锁 · ⏮ 尾箱 · ⏭ 靠近"
            val md = android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, text)
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, sub)
                .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE, text)
                .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, sub)
            coverArt()?.let { art ->
                md.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                md.putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, art)
            }
            session.setMetadata(md.build())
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
            putExtra(CarActionReceiver.EXTRA_TRIGGER, "锁屏")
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

    /** 建 / 取常驻 MediaSession（无真实音频，只为让系统认它是"媒体控制"）。 */
    private fun ensureCarMediaSession(): android.media.session.MediaSession {
        var s = carMediaSession
        if (s == null) {
            s = android.media.session.MediaSession(this, "qinl_car_ctrl").apply {
                setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS)
                setPlaybackState(
                    android.media.session.PlaybackState.Builder()
                        .setState(android.media.session.PlaybackState.STATE_PAUSED, 0L, 1f)
                        .setActions(carTransportActions())
                        .build()
                )
                setCallback(object : android.media.session.MediaSession.Callback() {
                    override fun onPlay() = carMediaAct(
                        CarActionRunner.ACTION_UNLOCK,
                        android.media.session.PlaybackState.STATE_PLAYING
                    )
                    override fun onPause() = carMediaAct(
                        CarActionRunner.ACTION_LOCK,
                        android.media.session.PlaybackState.STATE_PAUSED
                    )
                    override fun onStop() = carMediaAct(
                        CarActionRunner.ACTION_LOCK,
                        android.media.session.PlaybackState.STATE_PAUSED
                    )
                    override fun onPlayFromMediaId(mediaId: String?, extras: android.os.Bundle?) =
                        carMediaAct(
                            CarActionRunner.ACTION_UNLOCK,
                            android.media.session.PlaybackState.STATE_PLAYING
                        )
                    override fun onSkipToPrevious() =
                        carMediaAct(CarActionRunner.ACTION_TRUNK, null)
                    override fun onSkipToNext() =
                        carMediaAct(CarActionRunner.ACTION_AUTO, null)
                })
                isActive = true
            }
            carMediaSession = s
        }
        return s
    }

    /** 媒体卡片能认的 transport 动作集合（凑出 ⏮ / ▶⏸ / ⏭ 三颗独立键）。 */
    private fun carTransportActions(): Long =
        android.media.session.PlaybackState.ACTION_PLAY or
            android.media.session.PlaybackState.ACTION_PAUSE or
            android.media.session.PlaybackState.ACTION_PLAY_PAUSE or
            android.media.session.PlaybackState.ACTION_STOP or
            android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT

    /** 媒体卡片按钮的统一控车入口；newState 非空时同步翻转播放/暂停态。 */
    private fun carMediaAct(action: String, newState: Int?) {
        try {
            val i = Intent(this, CarActionReceiver::class.java).apply {
                this.action = CarActionReceiver.ACTION
                putExtra(CarActionReceiver.EXTRA_ACTION, action)
                putExtra(CarActionReceiver.EXTRA_TRIGGER, "锁屏")
            }
            sendBroadcast(i)
        } catch (_: Throwable) {}
        if (newState == null) return
        try {
            carMediaSession?.setPlaybackState(
                android.media.session.PlaybackState.Builder()
                    .setState(newState, 0L, 1f)
                    .setActions(carTransportActions())
                    .build()
            )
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
        // ★ 3.15.88：释放媒体会话与封面（随服务销毁一并收，避免泄漏）
        try { carMediaSession?.release() } catch (_: Throwable) {}
        carMediaSession = null
        try { carCoverArt?.recycle() } catch (_: Throwable) {}
        carCoverArt = null
        // ★★★ 3.14.193：把休眠这一套一起收掉 —— 服务都要没了，钩子和兜底闹钟不能留
        //   （否则它们会握着已销毁实例的引用）。sleepMode 一并清掉，新实例 onCreate 还会再清一次。
        wakeHook = null
        sleepMode = false
        sleepSinceAt = 0L
        try { handler.removeCallbacks(sleepWatchdog) } catch (_: Throwable) {}
        try { MotionGate.onMotion = null } catch (_: Throwable) {}
        try { MotionGate.stop() } catch (_: Throwable) {}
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
