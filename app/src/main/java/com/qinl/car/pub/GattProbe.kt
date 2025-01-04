package com.qinl.car.pub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.util.UUID

/**
 * GATT 探针 —— **不"听车喊话"（扫广播），改成"跟车保持一通电话"（GATT 连接）**，
 * 然后用 `readRemoteRssi()` 量这通电话的信号质量，当"离得多远"用。
 *
 * ── 为什么做这个（GitHub 上的通行做法，不是我自己想的）──
 *   · `goodix-ble/BLE.REF.PEPS`（汇顶，车规 PEPS 参考）：
 *       "手机系统会自动与设备进行连接…设备与手机连接上后，设备端会周期性获取 RSSI 值"
 *   · `wild-civil/KeyGo`（手机当车钥匙的开源实现）：
 *       "App 持续连接设备，根据 RSSI 信号强度判断距离"；扫描**只**用于重连发现（亮屏后扫 8 秒）；
 *       并且明确记着一条教训：「旧方案每 2 分钟定时扫描 → 锁屏 2h 后被系统标记高耗电 App 杀死」。
 *   ⇒ 业界做"靠近自动解锁"**不用**"长时间扫广播"，载体是**连接**。
 *
 * ══════════════════════════════════════════════════════════════════════════
 * 演进史（每一步都是实测推出来的，不是猜的）
 * ══════════════════════════════════════════════════════════════════════════
 *
 * **3.14.141**：第一版探针（连上 + 每秒读 RSSI + 断开自动重连）。实测：
 *   ✅ **RSSI 读得出来**：`有效 441/441`（100%），值 -46~-57，**熄屏下照读**。
 *   ✅ **连接与扫描并存**（探针挂连接期间扫描侧仍有回调）。
 *   ❌ **每 24 秒被车机踢一次**（四次全部精确 24s，`status=8`）。
 *      成因：`readRemoteRssi()` 走 HCI 命令、**不在 ATT 链路上产生任何包** ⇒
 *      从车机看是"接通后一直没人说话"，空闲计时器走满就断。
 *
 * **3.14.142**：加「心跳」—— 每 10 秒读一次车机的**设备名特征**（`00002a00`），
 *   让 ATT 链路上一直有读请求，24 秒空闲墙进不来。实测：
 *   ✅✅ **24 秒墙拆掉了**：心跳跑到 #20，**零次断开**、`有效 175/175`，跨息屏/亮屏全程不断。
 *   ⚠ **代价**：车机被连着就不再广播（BLE 标准行为）⇒ 广播扫描**整整 3 分钟一条都收不到**
 *      （同期别的比亚迪车能收到 ⇒ 通道是活的，是本车不播）。
 *      ⇒ **探针与"广播判定"不能共存，必须二选一。**
 *
 * **3.14.143**（用户 2026-10-06：「去掉广播 专注连接 开始做」）：**本版**。
 *   判定链的数据源从「广播 RSSI」整体切到「连接态 RSSI」；
 *   广播扫描从"判定数据源"降级为"重连发现器"（只在未连接时开，连上即停）。
 *   本文件对外提供四个读数（供 [BleScanService.evaluateProximity] 直接读）：
 *   [isConnected] / [lastConnRssi] / [lastAliveAt] / [lastConnectedAt]。
 *
 * ── 仍然只做「连接 + 读强度」，不做任何控制 ──
 *   ✅ 做：connectGatt + 每秒 readRemoteRssi + 服务发现 + 每 10s 读设备名喂心跳 + 断开自动重连
 *   ❌ 不做：不写任何特征、不配对、**不发任何比亚迪的认证/控制帧**、不解锁、不上锁
 *      （参见 3.14.129「DK 车误走 legacy 会废掉车机侧 DK 认证」的教训）。
 *
 * ── 心跳为什么读「设备名」──
 *   `00002a00` 属于 **Generic Access 服务（`00001800`，蓝牙规范强制每个设备都实现）**，
 *   读它**不需要配对、不需要认证、碰不到比亚迪的任何私有服务**；我们**只读、不写**。
 *   ⚠ 3.14.141 刻意没调 `discoverServices()`，3.14.142 起**必须**调（不发现服务就拿不到特征句柄）——
 *     服务发现本身也只是 ATT 层的"读服务表"，是**只读**操作，风险远低于任何写/认证动作。
 *
 * ── 拿不到的东西（记下来免得再试）──
 *   `onConnectionUpdated`（能直接读出链路监督超时）在 `android.jar` 里是 **`@hide`**，
 *   普通 App 覆盖不了（Kotlin 报 `'onConnectionUpdated' overrides nothing`）
 *   ⇒ 拿不到链路参数，只能靠"断开时刻"判断。
 */
object GattProbe {

    /**
     * ★ 3.14.143：无效 RSSI 哨兵。
     *   与 [BleScanService.RSSI_INVALID] 取值一致（都是 100）——
     *   判定链以 `rssi in -127..-1` 为有效，正数一律当"没有样本"。
     */
    const val INVALID_RSSI = 100

    /**
     * 读 RSSI 的间隔。
     *
     * ★ 3.14.145（用户「我到车跟前 2 秒才解锁」）：1s → **500ms**，与主循环的
     * [BleScanService.SCAN_ROUND_MS] 同步 —— 判定一轮的粒度就是采样粒度，
     * 采样不加密则「连续 2 轮确认」永远要 2 秒。读 RSSI 只发一条 HCI 命令、
     * 不产生 ATT 包，成本可忽略（真正费电的是 BLE 扫描，而连接态下扫描已经停了）。
     */
    // ★★★ 3.15.1（用户要求轮询 ≤200ms）：500 → 200，与 [BleScanService.SCAN_ROUND_MS] 同步。
    //   探针采样必须至少和判定轮询一样快，否则判定每轮读到的是同一个值、纯白转。
    //
    // ★★★ 3.15.1 二次改动（用户 2026-10-09：「2 如果拿不到运动传感器。就把 200ms 改成 500」）：
    //   `const` → **可变**。没有运动传感器的机器上运动门控整套失效（永不关扫描），
    //   那种机器把采样放慢到 500ms 省电；[BleScanService] 每轮用 [setPollMs] 同步过来。
    @Volatile
    private var pollMs = 200L

    /** ★★★ 3.15.1：由 [BleScanService] 同步（有运动传感器 = 200ms，没有 = 500ms）。 */
    fun setPollMs(ms: Long) {
        if (ms > 0L && ms != pollMs) pollMs = ms
    }

    /** 断开后的重连尝试间隔（★ 3.14.146：10s → 2s；断开那一刻另有 RECONNECT_FAST_MS 的立即重连）。 */
    private val RECONNECT_MS: Long get() = AdvancedConfig.long("gatt.reconnectMs")

    // ═══════════════════════════════════════════════════════════════════════
    // ★★★ 3.15.2-dc1 **直连试验**（用户 2026-10-09：「这个不要扫描不行吗？检测到车机直接连接。
    //   和手表连手机这种一样。」）—— ⚠ **临时测试版，不进正式线**
    // ═══════════════════════════════════════════════════════════════════════
    //
    //   机制：`connectGatt(autoConnect = true)` = 把"等车机出现"交给**蓝牙控制器**
    //   （硬件层挂着、几乎不占 CPU/电量），车机一广播就自动连上 —— 这正是手表/耳机那套。
    //   配套：BleScanService 未连接时走「低频发现扫」（扫 0.5s / 停 3s，见其 DISCOVER_SCAN_WINDOW_MS）——
    //   不再"完全不扫描"：低频扫让系统"见过"车机地址，autoConnect 更容易连上。
    //
    //   ⚠ autoConnect 模式下**绝不能手动反复 `gatt.connect()`** —— 那是系统/控制器的活，
    //     手动调会把它降级成 direct connect、并打乱控制器状态。所以 [reconnectLoop] 改走
    //     "挂久了没连上就重建客户端重新挂一次"（见 [AUTO_REBUILD_MS]）。
    //
    //   为什么正式版是 false：判定链要求"稳定连接 + 连接态 RSSI 每 200ms"，
    //   而 autoConnect 的首连时机由控制器决定（可能几秒~几十秒），这点必须实机验。
    private const val AUTO_CONNECT = true

    /** autoConnect 挂载超过这么久还没连上 ⇒ 重建客户端重新挂一次（不手动 connect）。 */
    private val AUTO_REBUILD_MS: Long get() = AdvancedConfig.long("gatt.autoRebuildMs")

    /** 「无效 RSSI」日志限频（避免一秒一条刷屏）。 */
    private const val INVALID_LOG_MS = 5_000L

    /**
     * ★ 3.14.168：**「有效 RSSI」那条日志的限频**。
     *
     *   它原来**每次读回有效 RSSI 就打一条**（≈每秒一条），而内容与 BleScanService 的
     *   「靠近诊断」高度重复（都是 RSSI + 屏态）。实测上传日志里噪声占 **42%**，
     *   500 行的窗口被这种行顶满 ⇒ 连 `Application 就绪`（版本号）都被挤出去，排障时读不到用户版本。
     *   现在 10 秒一条；RSSI 跳变 ≥ [RSSI_LOG_JUMP]（信号突变，最有诊断价值的时刻）立刻照打。
     *   ⚠ **只降日志频率**：[lastConnRssi] / [lastAliveAt] 仍每次刷新，判定链一个字没动。
     */
    private const val RSSI_LOG_MIN_MS = 10_000L
    private const val RSSI_LOG_JUMP = 8
    private var lastRssiLogAt = 0L
    private var lastRssiLogValue = Int.MIN_VALUE

    /**
     * 心跳间隔：读一次设备名，让 ATT 链路上始终有包（车机的 24 秒空闲墙进不来）。
     *
     * ★ 3.14.146（用户 2026-10-06「这 5 秒的空档时间太长了，改吧」）：10s → **6s**。
     *   24 秒墙算的是「链路上多久没包」。心跳只要漏一次，实际间隔就从 10 秒变 20 秒，
     *   离 24 秒只剩 4 秒余量 —— 实测 17:38:04 就是这么断的（心跳累计 41 次里失败 4 次）。
     *   改成 6 秒，漏一次也只有 12 秒，安全余量翻倍。
     */
    private val ALIVE_POLL_MS: Long get() = AdvancedConfig.long("gatt.alivePollMs")

    /** ★ 3.14.146：心跳失败后的**立即补发**延迟（不等下一个 6 秒周期，越早补越安全）。 */
    private const val ALIVE_RETRY_MS = 1_500L

    /** ★ 3.14.146：连续补发上限（连补两次仍不通，就交给断开通知走重连）。 */
    private val ALIVE_RETRY_MAX: Int get() = AdvancedConfig.int("gatt.aliveRetryMax")

    /** ★ 3.14.146：断链后的**立即重连**延迟（原来要等 reconnectLoop 的一整个周期，实测白等 5 秒）。 */
    private val RECONNECT_FAST_MS: Long get() = AdvancedConfig.long("gatt.reconnectFastMs")

    /**
     * ★★★ 3.15.25（用户 2026-10-10：「蓝牙断开了，它还是显示蓝牙优先」）：**活性新鲜度阈值**。
     *
     * ── 问题（实机日志 post-3.15.24 铁证）──
     *   车机侧 BLE 有 **24s 空闲超时** ⇒ 每 24s 主动断一次（日志 `✗ 断开（status=8｜保持了 24s）`），
     *   App 每次 0~1s 内重连（`✓ 已连接（耗时 0s）`）。**但息屏/后台时进程会被系统冻结**
     *   （日志 `本轮间隔 10s，正常 500ms`）——冻结期间 [onConnectionStateChange] 的
     *   STATE_DISCONNECTED **可能被丢弃**。恢复后 [connected] 仍是 true（**假活**），
     *   [lastConnRssi] 还是冻结前的旧值 ⇒ [isConnected] 恒真 ⇒
     *   `BleScanService.lastFound/handshakeVerified` 恒真 ⇒ WebBridge 的
     *   `connected` / `channel` 恒真 ⇒ **界面一直显示「已连接 / 蓝牙优先」**。
     *   而 `connected` 同时驱动圆环、图标、按钮文字、控制卡角标、通道标签 ——
     *   **一处假活，五处 UI 全错**（用户说的「所有 UI 界面的刷新都有问题」）。
     *
     * ── 判据 ──
     *   **只认「有活性时间戳」**：最近一次有效 RSSI（[lastAliveAt]）或首次连上（[lastConnectedAt]）
     *   起算，超过本阈值没再刷新 ⇒ 判为「连着但已死」。
     *
     *   ⚠ **只在亮屏时启用**（[screenOn]）——熄屏时整进程可能被 Doze 冻结，200ms 的 RSSI 轮询
     *     本来就会停十几秒（日志 `失联=5~49s` 全是这个），用时间差判假活会大面积误伤；
     *     而熄屏时用户根本看不到界面，不修也无害。**亮屏时轮询一定在跑**，5s 没刷新即真异常。
     *
     *   ⚠ 不破坏判定链：这只让「亮屏 + 假活」这一种情形翻假。真断开有回调（[connected]=false，
     *     原本就返回 false）、真连着 lastAliveAt 每 ≤200ms 刷新（恒新鲜，不受影响）。
     */
    private val LINK_STALE_SCREEN_ON_MS: Long get() = AdvancedConfig.long("gatt.linkStaleMs")

    /** Generic Access 服务（蓝牙规范强制，每个设备都有）。 */
    private val UUID_GENERIC_ACCESS: UUID = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")

    /** Device Name 特征 —— 拿它当"心跳"，只读不写。 */
    private val UUID_DEVICE_NAME: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")

    @Volatile private var enabled = false
    @Volatile private var connected = false
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var mac: String = ""

    /**
     * ★★★ 3.15.78（用户 2026-10-11）：**CDM 让路窗口**。
     *
     *   系统「配套设备」关联框要自己去扫广播，而 **BLE 设备被连上之后就不再发广播** ⇒
     *   只要我们这边连着车机，系统框里就永远一个设备都没有（用户 20:30 截图实证）。
     *   所以手动关联前先 [pauseFor] 断连并压住自动重连，让车机恢复广播；
     *   关联结束后由调用方 [resumeNow] 解除。窗口过期后即使没人解除，也会自动恢复重连。
     */
    @Volatile private var pauseUntilMs = 0L

    /** 车机的"设备名"特征句柄，服务发现后填上；为空时心跳退化成重发服务发现。 */
    @Volatile private var nameChar: BluetoothGattCharacteristic? = null

    private val handler = Handler(Looper.getMainLooper())
    private var pollTask: Runnable? = null
    private var aliveTask: Runnable? = null

    private var lastInvalidLogAt = 0L
    private var lastNoMacLogAt = 0L
    private var rssiTotal = 0
    private var rssiOk = 0

    /** ★ 3.14.142 心跳计数。 */
    private var nameReadOk = 0
    private var nameReadTotal = 0

    /** ★ 3.14.146：本轮心跳已连续补发几次（心跳一成功或一断连就清零）。 */
    private var aliveRetry = 0

    private var retryCount = 0
    private var connectStartAt = 0L

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.143（用户 2026-10-06：「去掉广播 专注连接」）
    //   判定链的数据源从「广播 RSSI」换成「连接态 RSSI」。下面四个是对外读数 ——
    //   [BleScanService.evaluateProximity] 直接读它们，不再读广播。
    // ══════════════════════════════════════════════════════════════════════

    /** 最近一次成功连上的时刻（0 = 从未连上）。 */
    @Volatile
    var lastConnectedAt = 0L
        private set

    /** 最近一次断开的时刻（0 = 从未断过）。 */
    @Volatile
    var lastDisconnectAt = 0L
        private set

    /**
     * ★「连接确认活着」的时刻 —— 每次**成功读回有效 RSSI** 时刷新（0 = 从未）。
     *
     * 判定链用它算「失联了多久」，比 [lastDisconnectAt] 更准：
     * 断开事件可能因为栈层异常而没投递（那就成了"假活"），
     * 而"读不回有效 RSSI"这条**一定会**让这个时间停止刷新。
     */
    @Volatile
    var lastAliveAt = 0L
        private set

    /**
     * ★★ **连接态 RSSI** —— 判定链的真正数据源。无效时 = [INVALID_RSSI]。
     *
     * 实测（3.14.142）：每秒一个值、`有效 175/175`、3 分钟零断开、熄屏照样读。
     * 这正是它取代广播的理由 —— 广播那条路在连接建立后就彻底收不到了。
     */
    @Volatile
    var lastConnRssi: Int = INVALID_RSSI
        private set

    // ── 对外 ────────────────────────────────────────────────────

    fun isRunning(): Boolean = enabled

    /** ★ 3.14.143：连接是否活着（判定链用它判断"现在有没有实时数据"）。 */
    // ★★★ 3.15.25：再叠一道**活性新鲜度**（[linkStale]）—— 治「断开回调丢失 ⇒ 假活」，
    //   即"蓝牙实际断了、界面却一直显示已连接/蓝牙优先"（见 [LINK_STALE_SCREEN_ON_MS] 全注释）。
    fun isConnected(): Boolean = enabled && connected && !linkStale()

    /**
     * ★★★ 3.15.25：**亮屏时**，「连着」但已超过 [LINK_STALE_SCREEN_ON_MS] 没有任何活性时间戳
     *   刷新 ⇒ 判为「假活」（[connected] 是冻结期前的残留）。熄屏时不判（见常量注释）。
     *
     *   活性时间戳取 [lastAliveAt]（最近一次读到有效 RSSI，正常每 ≤200ms 刷一次）；
     *   从未读到过（刚连上、[lastAliveAt]==0）时退回 [lastConnectedAt]，两者都为 0 则不判。
     */
    private fun linkStale(): Boolean {
        if (!screenOn()) return false
        val t = if (lastAliveAt > 0L) lastAliveAt else lastConnectedAt
        if (t <= 0L) return false
        return System.currentTimeMillis() - t > LINK_STALE_SCREEN_ON_MS
    }

    /**
     * 幂等启动入口 —— 可以被高频调用（扫描回调每次命中车机都会调一次）。
     * 已在运行时就只是一次布尔判断，开销可忽略。
     */
    fun ensureStarted(ctx: Context) {
        if (enabled) return
        // ★ 3.15.78：CDM 让路窗口内不自动拉起（否则扫描回调会立刻把连接续回来，车机又不广播了）。
        if (System.currentTimeMillis() < pauseUntilMs) return
        start(ctx)
    }

    /**
     * ★ 3.15.78：断开连接并压住自动重连 [ms] 毫秒 —— 专为「系统 CDM 关联框扫不到车机」让路。
     *   （车机一旦被连上就不发广播；让路期间它才会重新广播，系统框里才列得出来。）
     */
    fun pauseFor(ctx: Context, ms: Long) {
        pauseUntilMs = System.currentTimeMillis() + ms
        stop()
        AppLog.add("[GATT探针] ⏸ 让路 ${ms / 1000}s：已断开车机、暂停自动重连（供系统 CDM 关联框扫到）")
        try { appCtx = ctx.applicationContext } catch (_: Throwable) {}
    }

    /** 当前是否处于让路窗口内。 */
    fun isPaused(): Boolean = System.currentTimeMillis() < pauseUntilMs

    /** 提前结束让路窗口（关联结束后调用；之后 [ensureStarted] 会按需把连接续回来）。 */
    fun resumeNow() {
        if (pauseUntilMs == 0L) return
        pauseUntilMs = 0L
        AppLog.add("[GATT探针] ▶ 让路结束：恢复连接（下轮扫描回调会重新拉起）")
    }

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (enabled) return
        // ★ 3.15.79：CDM 让路窗口内**任何路径**都不许把连接拉回来 —— ensureStarted 已挡一道，
        //   这里对直接调 start() 的路径再兜一层（防让路期间扫描回调绕开 ensureStarted 直接启动）。
        if (System.currentTimeMillis() < pauseUntilMs) return
        val c = ctx.applicationContext
        appCtx = c

        val m = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        } catch (_: Throwable) {
            ""
        }
        if (m.isEmpty()) {
            // 这条会被扫描回调高频调用 → 限频 60 秒，别刷屏。
            val now = System.currentTimeMillis()
            if (now - lastNoMacLogAt >= 60_000L) {
                lastNoMacLogAt = now
                AppLog.add("[GATT探针] 等待认车机（MAC 未知）— 车机被扫到后会自动开始")
            }
            return
        }
        val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) {
            AppLog.add("[GATT探针] 取不到蓝牙适配器 → 不启动")
            return
        }
        if (!adapter.isEnabled) {
            AppLog.add("[GATT探针] 蓝牙未开 → 不启动")
            return
        }

        mac = m
        enabled = true
        retryCount = 0
        rssiTotal = 0
        rssiOk = 0
        nameReadOk = 0
        nameReadTotal = 0
        lastConnectedAt = 0L
        lastDisconnectAt = 0L
        lastAliveAt = 0L
        lastConnRssi = INVALID_RSSI

        AppLog.add("[GATT探针] ▶ 启动｜车机=$m｜模式=主动连接＋心跳喂连＋断开自动重连｜屏=${screenWord()}")
        AppLog.add("[GATT探针] 心跳=每 ${ALIVE_POLL_MS / 1000}s 读一次设备名(2a00)｜只读不写、不碰比亚迪私有服务")
        AppLog.add("[GATT探针] ★ 本版起：广播扫描降级为「重连发现器」，靠近判定改用本连接的 RSSI")
        openClient()
        handler.postDelayed(reconnectLoop, RECONNECT_MS)
    }

    fun stop() {
        if (!enabled) return
        enabled = false
        stopPoll()
        stopAlive()
        handler.removeCallbacks(reconnectLoop)
        closeClient()
        AppLog.add("[GATT探针] ■ 已停止（连接已释放）｜本次有效 RSSI $rssiOk/$rssiTotal｜心跳 $nameReadOk/$nameReadTotal")
    }

    fun statusText(): String = when {
        !enabled -> "未运行"
        connected -> "运行中 · 已连接（RSSI $rssiOk/$rssiTotal｜心跳 $nameReadOk/$nameReadTotal）"
        else -> "运行中 · 未连接（重试 $retryCount 次）"
    }

    // ── 连接管理 ────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun openClient() {
        val c = appCtx ?: return
        val m = mac
        if (m.isEmpty()) return
        val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            AppLog.add("[GATT探针] 蓝牙不可用，等下一轮重试")
            return
        }
        val dev: BluetoothDevice = try {
            adapter.getRemoteDevice(m)
        } catch (t: Throwable) {
            AppLog.add("[GATT探针] MAC 非法：$m → " + (t.message ?: t.javaClass.simpleName))
            return
        }
        AppLog.add("[GATT探针] 发起连接（autoConnect=$AUTO_CONNECT" +
            (if (AUTO_CONNECT) "，等车机出现即自动连上，不依赖扫描" else "，主动连") + "）｜屏=${screenWord()}")
        connectStartAt = System.currentTimeMillis()
        gatt = try {
            dev.connectGatt(c, /* autoConnect = */ AUTO_CONNECT, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            AppLog.add("[GATT探针] connectGatt 异常：" + (t.message ?: t.javaClass.simpleName))
            null
        }
    }

    private fun closeClient() {
        val g = gatt
        gatt = null
        connected = false
        nameChar = null
        lastConnRssi = INVALID_RSSI
        try { g?.disconnect() } catch (_: Throwable) {}
        try { g?.close() } catch (_: Throwable) {}
    }

    /** 重连循环：没连上就每 2 秒看一次（这条日志本身就是"熄屏下能不能连上"的证据）。 */
    private val reconnectLoop = object : Runnable {
        override fun run() {
            if (!enabled) return
            if (!connected) {
                val g = gatt
                if (AUTO_CONNECT) {
                    // ★★★ 3.15.2-dc1：autoConnect 模式下**不手动 connect()**（理由见 [AUTO_CONNECT]）。
                    //   只做一件事：挂太久还没连上 ⇒ 重建客户端、重新挂一次等待。
                    //   （不加节流会每 2 秒重建一次 = 反而更费电，所以用 [AUTO_REBUILD_MS]。）
                    if (g == null) {
                        openClient()
                    } else if (System.currentTimeMillis() - connectStartAt >= AUTO_REBUILD_MS) {
                        retryCount++
                        AppLog.add("[GATT探针] autoConnect 已挂 ${AUTO_REBUILD_MS / 1000}s 仍未连上" +
                            " → 重建客户端重新挂载（第 $retryCount 次）｜屏=${screenWord()}")
                        closeClient()
                        openClient()
                    }
                } else if (g == null) {
                    openClient()
                } else {
                    retryCount++
                    // ★ 3.14.142 修 bug：重连也要重置计时起点，否则日志里会出现假的「耗时 869s」。
                    connectStartAt = System.currentTimeMillis()
                    val ok = try {
                        g.connect()
                    } catch (t: Throwable) {
                        AppLog.add("[GATT探针] 重连异常：" + (t.message ?: t.javaClass.simpleName))
                        false
                    }
                    if (ok) {
                        AppLog.add("[GATT探针] 第 $retryCount 次重连已发起｜屏=${screenWord()}")
                    } else {
                        AppLog.add("[GATT探针] 第 $retryCount 次重连发起失败 → 重建客户端")
                        closeClient()
                        openClient()
                    }
                }
            }
            handler.postDelayed(this, RECONNECT_MS)
        }
    }

    // ── GATT 回调 ───────────────────────────────────────────────

    private val cb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connected = true
                    aliveRetry = 0
                    lastConnectedAt = System.currentTimeMillis()
                    val cost = if (connectStartAt > 0) (lastConnectedAt - connectStartAt) / 1000 else -1L
                    AppLog.add("[GATT探针] ✓ 已连接（耗时 ${cost}s｜status=$status）｜屏=${screenWord()}")
                    startPoll(g)
                    startAlive(g)
                    // 稍等再发现服务：刚建链就发 ATT 请求，部分设备会直接失败。
                    handler.postDelayed({
                        if (!enabled || !connected || gatt !== g) return@postDelayed
                        val ok = try { g.discoverServices() } catch (t: Throwable) {
                            AppLog.add("[GATT探针] discoverServices 异常：" + (t.message ?: t.javaClass.simpleName))
                            false
                        }
                        AppLog.add("[GATT探针] 服务发现发起：" + if (ok) "已请求（只读服务表，不发认证帧）" else "返回 false")
                    }, 300L)
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val held = if (lastConnectedAt > 0) (System.currentTimeMillis() - lastConnectedAt) / 1000 else -1L
                    connected = false
                    stopPoll()
                    stopAlive()
                    nameChar = null
                    aliveRetry = 0
                    // ★ 3.14.143：断连即把数据源置无效 —— 判定链转去看「失联多久」（[lastAliveAt]）。
                    lastDisconnectAt = System.currentTimeMillis()
                    lastConnRssi = INVALID_RSSI
                    AppLog.add("[GATT探针] ✗ 断开（status=$status｜保持了 ${held}s｜心跳 $nameReadOk/$nameReadTotal）｜屏=${screenWord()}")
                    // ★★★ 3.14.146（用户「这 5 秒的空档时间太长了，改吧」）：
                    //   **断开的这一刻就是最需要重连的时刻**，可原来只能等 [reconnectLoop]
                    //   走完一整个周期（RECONNECT_MS=10s）才动手 —— 实测 17:38:04 断开、
                    //   17:38:09 才连上，中间 5 秒一个读数都没有，而人正好在这 5 秒里走到车跟前。
                    //   现在断开即把周期回调顶掉、改成 ${RECONNECT_FAST_MS}ms 快触发。
                    //   后续若仍连不上，reconnectLoop 会以 RECONNECT_MS 的节奏继续重试。
                    // ★★★ 3.15.2-dc1（autoConnect 试验）：断开后**先让控制器自己重连** ——
                    //   重置计时起点。不重置的话 `connectStartAt` 还是上次连接的旧时刻（可能几小时前）
                    //   ⇒ [reconnectLoop] 的 AUTO_REBUILD_MS 判定立刻成立 ⇒ 马上 closeClient+openClient，
                    //   把 autoConnect 自己正在做的重连打断，来回抖。
                    connectStartAt = System.currentTimeMillis()
                    if (enabled) {
                        handler.removeCallbacks(reconnectLoop)
                        handler.postDelayed(reconnectLoop, RECONNECT_FAST_MS)
                        AppLog.add("[GATT探针] ⚡ 断开即安排重连（${RECONNECT_FAST_MS}ms 后，不等 ${RECONNECT_MS / 1000}s 周期）")
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLog.add("[GATT探针] 服务发现失败（status=$status）→ 心跳将退化为重发服务发现")
                return
            }
            val svcs = try { g.services } catch (_: Throwable) { null }
            if (svcs == null || svcs.isEmpty()) {
                AppLog.add("[GATT探针] 服务表为空 → 心跳退化为重发服务发现")
                return
            }
            val sb = StringBuilder()
            for (s in svcs) {
                sb.append(shortUuid(s.uuid.toString())).append("(").append(s.characteristics.size).append(") ")
            }
            AppLog.add("[GATT探针] 服务表：${svcs.size} 个 → $sb")

            val ch = try {
                g.getService(UUID_GENERIC_ACCESS)?.getCharacteristic(UUID_DEVICE_NAME)
            } catch (_: Throwable) {
                null
            }
            nameChar = ch
            if (ch != null) {
                AppLog.add("[GATT探针] 心跳特征(设备名 2a00)：已找到 ✓ → 立刻读一次，此后每 ${ALIVE_POLL_MS / 1000}s 一次")
                readName(g)   // 不等 10 秒，马上喂第一口，别让 24 秒计时器先跑起来
            } else {
                AppLog.add("[GATT探针] 心跳特征(设备名 2a00)：未找到 ✗ → 心跳退化为重发服务发现")
            }
        }

        // Android 13(API 33)+ 走这个签名
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            onNameRead(value, status)
        }

        // API < 33 的老机走这个签名（保留只为兼容，minSdk 25）
        @Deprecated("Android 13 起框架走上面那个带 value 的新签名")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            status: Int
        ) {
            val v = try { ch.value } catch (_: Throwable) { null }
            onNameRead(v, status)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            rssiTotal++
            val valid = status == BluetoothGatt.GATT_SUCCESS && rssi in -127..-1
            if (valid) {
                rssiOk++
                // ★★ 3.14.143：这两行就是整个改版的核心 ——
                //   把「连接态 RSSI」与「确认活着的时刻」暴露给判定链。
                lastConnRssi = rssi
                lastAliveAt = System.currentTimeMillis()
                // ★ 3.14.168：见 [RSSI_LOG_MIN_MS] —— 10 秒一条；跳变 ≥ 8dB 立刻照打。
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastRssiLogAt >= RSSI_LOG_MIN_MS ||
                    lastRssiLogValue == Int.MIN_VALUE ||
                    kotlin.math.abs(rssi - lastRssiLogValue) >= RSSI_LOG_JUMP
                ) {
                    lastRssiLogAt = nowMs
                    lastRssiLogValue = rssi
                    AppLog.add("[GATT探针] RSSI=${rssi}dBm status=$status｜有效 $rssiOk/$rssiTotal｜屏=${screenWord()}")
                }
            } else {
                lastConnRssi = INVALID_RSSI
                val now = System.currentTimeMillis()
                if (now - lastInvalidLogAt >= INVALID_LOG_MS) {
                    lastInvalidLogAt = now
                    AppLog.add("[GATT探针] RSSI 无效（值=$rssi status=$status）→ 车机连着但没发包可测｜屏=${screenWord()}")
                }
            }
        }
    }

    private fun onNameRead(value: ByteArray?, status: Int) {
        nameReadTotal++
        if (status == BluetoothGatt.GATT_SUCCESS) {
            nameReadOk++
            aliveRetry = 0
            val txt = try {
                val s = value?.toString(Charsets.UTF_8)?.trim().orEmpty()
                if (s.isEmpty()) "(空)" else s.take(32)
            } catch (_: Throwable) {
                "(解码失败)"
            }
            AppLog.add("[GATT探针] ♥ 心跳 OK #$nameReadOk｜车机回「$txt」｜ATT 链路有包｜屏=${screenWord()}")
        } else {
            // ★★★ 3.14.146（用户「这 5 秒的空档时间太长了，改吧」）：
            //   心跳失败**不能就这么干等下一个周期** —— 车机的 24 秒空闲计时不等人。
            //   实测 17:38:04：心跳失败后连接随即断开（status=8），再白等 5 秒才重连上，
            //   而这 5 秒正好卡在人走向车的路上 ⇒「怎么还不解锁」。
            //   现在失败**立刻补一次**；连补 ALIVE_RETRY_MAX 次仍不通就停手，
            //   把剩下的交给断开通知（那里有立即重连）。
            aliveRetry++
            if (aliveRetry <= ALIVE_RETRY_MAX) {
                AppLog.add("[GATT探针] ♥ 心跳失败（status=$status｜累计 OK $nameReadOk/$nameReadTotal）" +
                    "→ ${ALIVE_RETRY_MS}ms 后补发第 $aliveRetry 次｜屏=${screenWord()}")
                handler.postDelayed({
                    if (enabled && connected) gatt?.let { readName(it) }
                }, ALIVE_RETRY_MS)
            } else {
                AppLog.add("[GATT探针] ♥ 心跳失败（status=$status｜累计 OK $nameReadOk/$nameReadTotal）" +
                    "→ 已连补 $ALIVE_RETRY_MAX 次仍不通，等断开通知走重连｜屏=${screenWord()}")
            }
        }
    }

    // ── RSSI 轮询 ───────────────────────────────────────────────

    private fun startPoll(g: BluetoothGatt) {
        stopPoll()
        val r = object : Runnable {
            override fun run() {
                if (!enabled || !connected) return
                try {
                    if (!g.readRemoteRssi()) {
                        val now = System.currentTimeMillis()
                        if (now - lastInvalidLogAt >= INVALID_LOG_MS) {
                            lastInvalidLogAt = now
                            AppLog.add("[GATT探针] readRemoteRssi 发起失败（返回 false）｜屏=${screenWord()}")
                        }
                    }
                } catch (t: Throwable) {
                    AppLog.add("[GATT探针] readRemoteRssi 异常：" + (t.message ?: t.javaClass.simpleName))
                }
                handler.postDelayed(this, pollMs)
            }
        }
        pollTask = r
        handler.postDelayed(r, pollMs)
    }

    private fun stopPoll() {
        pollTask?.let { handler.removeCallbacks(it) }
        pollTask = null
    }

    // ── ★ 心跳轮询（3.14.142 新增，专治 24 秒墙）────────────────

    private fun startAlive(g: BluetoothGatt) {
        stopAlive()
        val r = object : Runnable {
            override fun run() {
                if (!enabled || !connected) return
                if (nameChar != null) {
                    readName(g)
                } else {
                    // 没拿到设备名特征 → 退化成重发服务发现（服务发现同样是 ATT 流量，也能喂）
                    try {
                        g.discoverServices()
                    } catch (_: Throwable) {
                    }
                }
                handler.postDelayed(this, ALIVE_POLL_MS)
            }
        }
        aliveTask = r
        handler.postDelayed(r, ALIVE_POLL_MS)
    }

    private fun stopAlive() {
        aliveTask?.let { handler.removeCallbacks(it) }
        aliveTask = null
    }

    @SuppressLint("MissingPermission")
    private fun readName(g: BluetoothGatt) {
        val ch = nameChar ?: return
        try {
            if (!g.readCharacteristic(ch)) {
                AppLog.add("[GATT探针] ♥ 心跳 readCharacteristic 返回 false｜屏=${screenWord()}")
            }
        } catch (t: Throwable) {
            AppLog.add("[GATT探针] ♥ 心跳异常：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    // ── 小工具 ──────────────────────────────────────────────────

    /** 服务 UUID 太长，日志里只留前 8 位（`00001800-…` → `00001800`）。 */
    private fun shortUuid(u: String): String = if (u.length >= 8) u.substring(0, 8) else u

    private fun screenWord(): String = try {
        val pm = appCtx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == true) "亮" else "灭"
    } catch (_: Throwable) {
        "?"
    }

    /** ★★★ 3.15.25：屏幕是否亮着（[linkStale] 只在亮屏时启用新鲜度门控）。取不到 ⇒ 视为亮（保守，宁可多查一次）。 */
    private fun screenOn(): Boolean = try {
        val pm = appCtx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isInteractive ?: true
    } catch (_: Throwable) {
        true
    }
}
