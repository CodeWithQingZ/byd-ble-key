package com.qinl.car.pub.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.byd.ble.channel.CarConditionStatus
import com.qinl.car.pub.AdvancedConfig
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CarStateGate
import com.qinl.car.pub.CredentialManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ★★★ 3.16.69（2026-10-21，用户指令）—— **纯直连常连会话（一条连接干完所有事）**
 *
 * ## 用户原话
 *   「那现在唯一的问题就是直连的时候。能不能检测信号。官方缺的就是没有检测信号这一点。
 *     因为我们靠的是信号值去靠近。如果说可以的话，就直接做一个纯直连版本的。
 *     蓝牙部分和官方 APP 一模一样。并且我们现在蓝牙控制返回数据。用的是云端去验证，
 *     我们现在采用蓝牙去验证去掉云端验证，因为云端验证太慢了。
 *     如果蓝牙在线的话，获取车况的话也采用蓝牙。」
 *
 * ## 这个类解决什么
 * 以前的模型是「**一次性会话**」：每次控车 → 新建 GATT → MTU → 发现服务 → 开 notify →
 * 认证 → 发一帧 → `CTRL_HOLD_MS` 等 800ms → disconnect+close。一条指令 4 秒起步，
 * 而且认证是每次重来一遍。官方 [android.bluetooth.BluetoothGatt] 用法完全不是这样。
 *
 * 官方模型（`BydBle` 原话）：
 *   「已有活动连接…**复用不再重建 —— 重建会把正在进行的认证握手整个冲掉（车机 BLE 单连接）**」
 * ⇒ 官方的真实链路是：**连一次 → 认证一次 → 长连 → 后续控车直接往这条连接写帧**。
 *   官方全文件唯一的 `gatt.disconnect()` 是建连 8s 超时放弃（`BydBle`），
 *   **认证成功后从不主动断开**，也没有 `CTRL_HOLD_MS` 这种东西。
 *
 * 本类就是把这个模型搬过来，同时补上官方**没有**的那块：连接态信号检测。
 *
 * ## 连接参数：为什么必须是 autoConnect = true（与官方的唯一差异，且不可改）
 *   官方 `connectGatt(ctx, false, cb, 2)`（`BydBle`）用的是 autoConnect=false ——
 *   因为官方**根本不需要感知车在不在附近**，它是用户点开 App 才连。
 *
 *   而我们靠信号值判「人靠近车」。autoConnect=false 在车不在范围时的行为是：
 *   连接请求挂 30 秒 → 超时失败 → 我们自己再发一次 → 再挂 30 秒……
 *   ⇒ **车不在范围 = 一直拿不到 RSSI = 永远不知道车什么时候靠近**，走近解锁直接失效，
 *     而且反复重试白烧电。
 *
 *   autoConnect=true 把"等车出现"这件事交给蓝牙控制器硬件做：车一进范围系统自动连上，
 *   连上我们立刻有 RSSI 可读 —— **这是"靠信号判靠近"唯一成立的实现方式**。
 *   GattProbe 从 3.15.83 起用的就是它，实测（diag2224）连续 45 秒不掉、4 次断开全 status=0。
 *
 *   ⚠ 连上之后的 UUID / MTU / 服务发现 / CCCD / 帧时序 / 判据 **与官方逐字一致**，
 *     autoConnect 只影响"怎么建立连接"，不影响协议本身。
 *
 * ## 信号检测怎么做
 *   `BluetoothGatt.readRemoteRssi()` → `onReadRemoteRssi(gatt, rssi, status)`，
 *   走 HCI 层、不占 ATT 通道、不需要应用层扫描。连上后每 [RSSI_POLL_MS] 读一次。
 *   官方全部 RSSI 都来自 `ScanResult.getRssi()`（广播），**一处 readRemoteRssi 都没有** ——
 *   这就是用户说的"官方缺的就是没有检测信号这一点"。
 *
 * ## 认证
 *   完全复用 [BleAuthSession]（官方时序：唤醒 → AppRnd → 车随机数 → 认证帧 → 判 result=1），
 *   本类只负责把它挂到这条常驻连接上（实现 [BleAuthIo]）。
 *
 * ## 控车验证
 *   只用蓝牙回执：`parseCmdType(pl) == 本动作码` 且 `parseCtrlCmdResult(pl) == 1`。
 *   **不再等云端车况**（车把状态推上云有 3~6 秒滞后，正是用户说的"云端验证太慢"）。
 *
 * ## 车况
 *   认证通过后主动发 `createVehicleStatusInquiryFrame(getOperationTypeCarConditionInquiry())`
 *   查询，同时被动接收车机推送的 0x3D 帧；解出 [CarConditionStatus] 后交给
 *   [CarStateGate.recordBle] 落库 —— 让门控一套判定同时吃云端与蓝牙。
 */
object BleDirectSession {

    private const val TAG = "BleDirectSession"

    /** 无效 RSSI 哨兵（与 GattProbe.INVALID_RSSI / BleScanService 同口径）。 */
    const val INVALID_RSSI = 100

    enum class Phase {
        IDLE,           // 未启动
        CONNECTING,     // 正在建连
        DISCOVERING,    // 服务发现 / MTU
        AUTHING,        // 认证中
        LIVE,           // ★ 已认证、可直发控车帧
        WAIT_RETRY      // 断线等待重连
    }

    /**
     * 连接态 RSSI 轮询间隔 —— **3.20.9 起可调**（`scan.rssiPollMs`，默认 500，范围 100~1000）。
     *
     * ★★★ 3.16.72（用户 2026-10-21「直连专属里面那几个自定义设置好像也没用了吧」）：
     *   当时改回**硬编码常量**，理由是「用户调大到 2000ms 会让快速走近只抓到 2~3 个点、
     *   趋势判定样本不足（等于把功能调坏）」—— 这个担心是对的，但解法应该是**卡上限**，
     *   不是把旋钮焊死。
     * ★★★ 3.20.9（用户 2026-10-25「把这个自定义输入框放出来。最小值100。最大值1000。默认500」）：
     *   放开为可调项，上限 1000ms（5s 曲率窗仍剩 5 点，`leastSlope` 可用、`pathBend` 不降级），
     *   下限 100ms（再密只是白唤醒，蓝牙栈侧 connInterval 通常 30~50ms，100ms 已安全）。
     *   每轮现读 ⇒ 设置页改完**下一次轮询**就生效，不用重启。
     *
     * ⚠ 为什么不叫「扫描频率」：已绑定车机后广播扫描早已整条停掉（见 BleScanService 主循环），
     *   本值调的是 `readRemoteRssi`（HCI 层，不占系统 5 次/30s 的 startScan 配额）。
     */
    private val RSSI_POLL_MS: Long
        get() = try {
            com.qinl.car.pub.AdvancedConfig.int("scan.rssiPollMs").toLong().coerceIn(100L, 1000L)
        } catch (_: Throwable) {
            500L
        }

    /**
     * 链路保活间隔：读 2a00（设备名）。
     * `readRemoteRssi` 走 HCI、不进 ATT 链路 ⇒ 链路可能被车机判为"空闲"。
     * GattProbe 实测未认证连接有 ~24s 空闲墙，认证后是否还有待实测 —— 6s 一次成本极低，先留着。
     */
    private const val ALIVE_POLL_MS = 6_000L

    /**
     * 断线后快速重连（车机刚断，链路还在，通常 1~2s 就回来）。
     * ★★★ 3.16.72：同 [RSSI_POLL_MS]，改回硬编码 300ms（原值），参数 `gatt.reconnectFastMs` 已删。
     */
    private const val RECONNECT_FAST_MS = 300L

    /** 连续失败后的慢速重连（车真的不在范围，别疯刷）。 */
    private const val RECONNECT_SLOW_MS = 3_000L

    /** 连续失败多少次后转慢速。 */
    private const val RECONNECT_SLOW_AFTER = 3
    /**
     * ★ 3.16.89：**连接活动期**（已发出 connectGatt / 发现服务 / 认证中）的复查间隔。
     *   这段时间内只轮询状态，**不发任何连接请求** —— 让 autoConnect 托管的连接有机会走完。
     *   比 [RECONNECT_FAST_MS]=300ms 长，避免空转耗电；比 [CONNECT_HANG_MS]=12s 短，挂死能及时重建。
     */
    private const val RECONNECT_WAIT_MS = 1_500L

    /** 单条控车指令等回执的超时（活连接上发帧，正常 300~800ms 就回）。 */
    private const val CMD_TIMEOUT_MS = 8_000L

    /** 认证整体超时。 */
    private const val AUTH_TIMEOUT_MS = 15_000L

    /** 建连挂死判定：发出 connectGatt 后这么久没有任何状态回调 ⇒ 客户端已废，重建。 */
    private const val CONNECT_HANG_MS = 12_000L

    /**
     * 车况主动查询间隔（仅在 LIVE 态；认证通过后立刻查一次）。
     *
     * ⚠★★ 3.16.75：**本常量已不参与逻辑**（原 10 秒一轮）。默认改为「纯被动收」，
     * 周期由配置项 `ble.ccrPollMs` 决定（默认 0 = 关）。留作历史记录 ——
     * 别再把它硬编码回 startCcrPoll()，那是 6 分钟发 30+ 次无用查询的源头。
     */
    @Suppress("unused")
    private const val CAR_CONDITION_POLL_MS = 10_000L

    /**
     * ★★★ 3.16.77：让路（[yieldToExternal]）期间暂停重连的时长。
     *
     * 必须 ≥ 一次手动签名控车的完整耗时（建连+认证+写帧+等回执，实测 1.5~2.5s，
     * 车机慢时到 5s），否则长连接会too早抢回来，又把签名链路踢掉 —— 变成来回互踢。
     * 12 秒是"留足余量、又不至于长时间没有车况推送"的折中。
     */
    private const val YIELD_PAUSE_MS = 12_000L

    /** 控车写帧到写队列的推进间隔（NO_RESPONSE 无回调，固定 40ms，与主控同源）。 */
    private const val WRITE_STEP_MS = 40L

    /**
     * ★★★ 3.16.85（用户 A 方案）：不等回执的帧，两帧之间给车机留的处理间隔。
     *   写帧是 WRITE_TYPE_NO_RESPONSE（没有链路层确认），所以间隔必须给足，
     *   否则背靠背写三帧时后两帧很容易被车机丢掉。
     */
    private const val SEND_GAP_MS = 260L

    /**
     * ★★★ 3.16.89（C 项）：远离确认窗预热的两次尝试之间至少隔这么久。
     *   确认窗默认 5000ms（`prox.farConfirmMs`）⇒ 2500ms 间隔刚好能在窗内跑满两轮
     *   「建连 → 失败 → 再来」。再密就是连接风暴（车机对未认证连接有 24s 清理墙）。
     */
    private const val WARM_GAP_MS = 2_500L

    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val UUID_DEVICE_NAME = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")
    private val UUID_SVC_BYD = UUID.fromString("42594420-4155-544F-E0A9-E50E24DCCA9E")
    private val UUID_SEND = UUID.fromString("42590002-4155-544F-E0A9-E50E24DCCA9E")
    private val UUID_RECV = UUID.fromString("42590003-4155-544F-E0A9-E50E24DCCA9E")

    // ── 线程：自己的 HandlerThread（绝不用主线程 —— 3.16.57 主线程冻结把探针冻死过）──
    private val thread = HandlerThread("ble-direct").apply { start() }
    private val handler = Handler(thread.looper)

    // ── 状态 ──
    @Volatile private var appCtx: Context? = null
    @Volatile private var enabled = false
    @Volatile private var mac: String = ""

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var sendChar: BluetoothGattCharacteristic? = null
    @Volatile private var recvChar: BluetoothGattCharacteristic? = null
    @Volatile private var nameChar: BluetoothGattCharacteristic? = null

    @Volatile var phase: Phase = Phase.IDLE
        private set

    /**
     * ★★★ 3.16.77：**让路截止时刻** —— 这段时间内不重连、也不承认自己 LIVE。
     *
     * 场景：外部签名链路（`BydBleSignClient`）要新建连接 + 认证，而车机只接受一条连接。
     * 主动让路后这段时间留够它把活干完（建连 ≈0.4s + 认证 ≈1.1s + 控车 0.5~2s），
     * 之后 [reconnectFire] 自动把长连接拉回来并重新认证。
     */
    @Volatile private var pausedUntil: Long = 0L

    /** 最近一次连接态 RSSI（[INVALID_RSSI] = 无效）。 */
    @Volatile var rssi: Int = INVALID_RSSI
        private set

    /** 最近一次读到有效 RSSI 的时刻（判定链用它算失联时长）。 */
    @Volatile var lastAliveAt: Long = 0L
        private set

    /** 最近一次认证通过时刻（0 = 本进程从未通过）。 */
    @Volatile var lastAuthOkAt: Long = 0L
        private set

    @Volatile var lastConnectedAt: Long = 0L
        private set

    @Volatile var lastDropAt: Long = 0L
        private set

    /** 断开前最后一次有效 RSSI 留底（区分"我们主动断"与"真走远"）。 */
    @Volatile var lastRssiBeforeDrop: Int = INVALID_RSSI
        private set

    /** 当前这轮断线的连续重连失败数（连上即清零）。 */
    @Volatile var reconnectFail: Int = 0
        private set

    /**
     * ★★★ 3.16.83：**连续认证失败次数**（认证成功才清零，连上不清零）。
     *
     *   为什么不能用 [reconnectFail]：认证失败 → 断开 → 300ms 重连 → 连上（`reconnectFail=0`）
     *   → 又认证失败 …… 每一轮都"连上了"，计数器永远归零 ⇒ 死循环永远按最快节奏跑。
     *   现场（老钥匙缺 phone/pwd）就是每 1~3 秒一轮、单台车 21 次，纯空转烧电刷日志。
     *   退避阶梯：第 2 次起 3s、第 4 次起 10s、第 6 次起 30s（凭据补上后立刻恢复正常）。
     */
    @Volatile var authFailStreak: Int = 0
        private set

    /**
     * ★★★ 3.16.89：**本次连接内是否已完成过认证**（连上时清、认证成功时置）。
     *
     * 用途只有一个：给「收到 notify」这条**活链路证据**做门控 ——
     * 只有本连接内确实认证过，才能把 phase 从 WAIT_RETRY 纠正回 LIVE。
     * 车机只在认证通过后才推 0x3D / 控车回执，所以这个门控在物理上一定成立；
     * 留着它是为了万一帧解析口径变了，不至于把"未认证连接"误判成可发控车帧。
     */
    @Volatile private var authOkInConn = false

    @Volatile var authOkCount: Int = 0
        private set

    @Volatile var cmdOkCount: Int = 0
        private set

    @Volatile var cmdFailCount: Int = 0
        private set

    /** 最近一次车况（蓝牙解出来的），null = 还没收到过。 */
    @Volatile var lastCarCondition: CarConditionStatus? = null
        private set

    /**
     * ★★★ 3.16.70（用户：「车况获取，如果蓝牙是连接的，优先蓝牙」）
     * —— 最近一次车况映射成的 **brief JSON**（键名与云端 `BydLocal.toAppBrief` 完全一致，
     *    这样界面 / 门控 / 前端两张嘴吃同一份格式，不用写第二套解析）。
     *    null = 还没收到过车况。
     */
    @Volatile var latestBriefJson: String? = null
        private set

    /** 最近一次车况时刻。 */
    @Volatile var lastCarConditionAt: Long = 0L
        private set

    // ── 认证 / 收帧 ──
    private var authSession: BleAuthSession? = null
    private var frameAssembler = BleFrameAssembler()
    @Volatile private var authRxSink: ((ByteArray) -> Unit)? = null
    @Volatile private var authDeferred: CompletableDeferred<Boolean>? = null
    private val authStarted = AtomicBoolean(false)

    // ── 控车 ──
    @Volatile private var cmdDeferred: CompletableDeferred<Result<String>>? = null
    @Volatile private var expectEcho: Int = -1
    private val cmdBusy = AtomicBoolean(false)

    /**
     * 车控帧计数器（DATA 里的 counter，BE16，从 1 起，**会话内单调递增**；认证通过时归 1）。
     * 车端会拿它防重放 —— 同一条会话里重复用同一个 counter，车机会当成重放丢掉。
     */
    @Volatile private var ctrlCounter: Int = 1

    // ── 定时任务 ──
    private var pollTask: Runnable? = null
    private var aliveTask: Runnable? = null
    private var hangTask: Runnable? = null
    private var ccrPollTask: Runnable? = null
    private var reconnectTask: Runnable? = null

    // ══════════════════════════════════════════════════════════════════════
    // 对外接口
    // ══════════════════════════════════════════════════════════════════════

    /**
     * ★★★ 3.16.89（用户 2026-10-23「Ac」· A 项）：**"正在连接/认证中"，不是"会话已启用"**。
     *
     * ## 原实现 `= enabled` 的致命后果（diag-20261023-082953 铁证）
     * `BydBleSignClient.executeSignedCommand` 与 `BleScanService.beginAction` 都写成：
     * ```
     * if (!isLive() && isRunning()) { 干等 4000ms 等它就绪 }
     * ```
     * `enabled` 恒真 ⇒ **WAIT_RETRY（断线退避中，可能已经退到 10~30 秒后）也算"正在连接"**
     * ⇒ 每次自动锁车先白等 4 秒，等完才去新建连接。
     * 而 `BleLinkage` 给锁车步的预算是 3000ms ⇒ **4 次自动锁车 4 次全灭**，
     * 台账只有一句「3 秒预算内未完成」，连 `[签名] cmd=0x07` 都没打出来
     * （说明压根没进到新建连接，是被自己的等待耗死的）。
     *
     * 同一份日志的对照：08:22:15 解锁（无预算限制）走同一条等待，`cmd=0x05 等 4000ms
     * 长连接仍未就绪 → 改新建连接` → 08:22:16 回执 0x05 结果=1 **成功**。
     * ⇒ 链路是通的，是锁车被这 4 秒饿死的。
     *
     * ## 语义
     * 只有 CONNECTING / DISCOVERING / AUTHING 才值得等（认证到一半的连接是最贵的资产，
     * 打断它等于从零再来一遍）。IDLE / WAIT_RETRY / LIVE 一律不等：
     * · LIVE  → 调用方会走 `isLive()` 分支，根本不查这里；
     * · IDLE / WAIT_RETRY → 等也等不到（要等的是退避闹钟），直接交给新建连接。
     */
    fun isRunning(): Boolean = enabled && (
        phase == Phase.CONNECTING || phase == Phase.DISCOVERING || phase == Phase.AUTHING
        )

    /**
     * 已认证、可以直发控车帧（= 官方 `channelNote()` 里的「蓝牙控车就绪（已认证）」）。
     *
     * ★★★ 3.16.77：**让路期内一律返回 false**。
     *   车机只接受一条 BLE 连接；外部签名链路（`BydBleSignClient` 新建连接 + 认证）一旦连上，
     *   这条长连接就被车机侧回收，而调用方若还按"LIVE"往里写帧，等于把帧丢进黑洞
     *   （2026-10-21 21:17:40 铁证：cmd=0x07 写出去后，连 0x2b 通用应答都没有）。
     */
    fun isLive(): Boolean = enabled && phase == Phase.LIVE && System.currentTimeMillis() >= pausedUntil

    /** 链路活着（连上即可，不要求已认证）—— 用于「人车是否在同一范围」判定。 */
    fun isConnected(): Boolean = enabled && phase != Phase.IDLE && phase != Phase.WAIT_RETRY && phase != Phase.CONNECTING && System.currentTimeMillis() >= pausedUntil

    /**
     * ★★★ 3.16.86（用户 2026-10-22「计步唤醒进程」）：**被叫醒后立刻恢复连接，不等退避**。
     *
     * ## 为什么需要它
     *   [scheduleReconnect] 在连续失败后会退避到 10~30 秒（3.16.83 为防止凭据缺失空转加的策略），
     *   这对手动操作是对的，对「人已经走到车边」是灾难 —— 手机在兜里息屏、进程被冻结，
     *   等人走到车前，重连闹钟可能还在退避里睡着。运动唤醒的意义就是把这条等待**掐掉**。
     *
     * ## 边界（很重要）
     *   · 只在**没有活链路**时动手：LIVE / CONNECTING / DISCOVERING / AUTHING 一律不打扰
     *     （正在握手时插一脚 = 自己踢自己的连接，车机只接受一条 BLE 连接）；
     *   · 让路期（`pausedUntil`）交给 [reconnectFire] 自己处理，它会按剩余时间排队；
     *   · **不碰扫描**：扫描归 BleScanService，本函数只负责 GATT 重连。
     *
     * @param reason 触发原因（写进日志，便于对照「运动唤醒到底救回了多少次」）
     */
    fun nudgeReconnect(reason: String) {
        if (!enabled) return
        try {
            handler.post {
                if (!enabled) return@post
                val p = phase
                if (p == Phase.LIVE || p == Phase.CONNECTING || p == Phase.DISCOVERING || p == Phase.AUTHING) {
                    return@post
                }
                AppLog.add("[直连] 🏃 运动唤醒（$reason）→ 掐掉退避，立即重连（原状态 $p）")
                reconnectFail = 0
                handler.removeCallbacks(reconnectFire)
                handler.post(reconnectFire)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.16.89（用户 2026-10-23「Ac」· C 项）：**远离确认窗预热链路**。
     *
     * ## 为什么需要（不是"再催一次重连"那么简单）
     * 自动锁车触发那一刻，人已经走远 ⇒ 直连几乎必然是 WAIT_RETRY。此时锁车步只有两条路：
     *   · 复用长连接 —— 不成立（没 LIVE）；
     *   · 新建连接 + 老钥匙认证 —— 实测 3.4~6.5s，装不进任何 3 秒预算。
     * ⇒ 唯一可行的方向是**让链路在锁车触发之前就已经 LIVE**。判定"远离"本身有
     *   `prox.farConfirmMs`（默认 5000ms）的确认窗：信号掉到离开阈值以下要**持续 5 秒**
     *   才真锁车。这 5 秒就是免费的重连窗口 —— 原来一直空着，现在用来把链路拉回来。
     *
     * ## 与 `MotionGate`（运动唤醒）的区别
     * 运动唤醒是"人动了"这一个离散事件，只掐一次退避；本方法是**确认窗内的持续预热**，
     * 由调用方在窗口内最多调用 2 次（自己按 [WARM_GAP_MS] 节流），把"重连失败 → 退避 3s
     * → 再重连"这个循环在 5 秒里跑满两轮。
     *
     * ## 边界（与 nudgeReconnect 一致）
     * · LIVE / CONNECTING / DISCOVERING / AUTHING **一律不打扰**（插一脚 = 自己踢自己）；
     * · 只掐退避，不碰扫描（扫描只归 BleScanService 主循环一处）。
     *
     * @return true = 本次真的催了（调用方可据此计数）
     */
    fun warmUpForLockChain(): Boolean {
        if (!enabled) return false
        val now = System.currentTimeMillis()
        if (now - lastWarmAt < WARM_GAP_MS) return false
        lastWarmAt = now
        try {
            handler.post {
                if (!enabled) return@post
                val p = phase
                if (p != Phase.IDLE && p != Phase.WAIT_RETRY) return@post
                AppLog.add("[直连] 🔥 远离确认窗预热 → 掐掉退避，立即重连（原状态 $p）")
                reconnectFail = 0
                handler.removeCallbacks(reconnectFire)
                handler.post(reconnectFire)
            }
        } catch (_: Throwable) {
        }
        return true
    }

    /** ★ 3.16.89 C 项：预热节流（见 [warmUpForLockChain]）。 */
    private var lastWarmAt = 0L

    /**
     * ★★★ 3.16.77（用户 2026-10-21 诊断包铁证）—— **把车机这条唯一的 BLE 连接让给外部签名链路**。
     *
     * ## 现场（diag-20261021-211754）
     * ```
     * 21:17:39  解锁 unlock：新建连接 + 认证 → 回显=0x05 结果=1  ✅
     * 21:17:40  锁车 lock  ：复用常连会话 → [直连] >> 控车帧 20B …（之后**零下行帧**）✗
     * 21:17:48  锁车 失败：控车回执超时 8000ms（车机未应答）→ 转云端（没网）→ 整体失败
     * ```
     * 同一时段"闪灯 0x16 / 关窗 0x0c / 寻车 0x0a / 解锁 0x05"**全部成功** —— 它们都走
     * `executeSignedCommand`（每次新建连接 + 重新认证）；**只有锁车**走 `BleLinkage`，
     * 而 `BleLinkage` 里有 `if (BleDirectSession.isLive()) sendCommand(...)` ⇒ 锁车唯一复用长连接。
     *
     * ## 根因
     * 车机只接受**一条** BLE 连接。解锁那次新建连接一旦连上，这条常连接就被车机侧回收；
     * 而本类**没收到（或没处理）断开回调**，`phase` 仍停在 LIVE ⇒ 锁车把帧写进已经死掉的链路
     * ⇒ 车机连 `0x2b` 通用应答都不回 ⇒ 8 秒超时 ⇒ 转云端 ⇒ 手机没网 ⇒ 全盘失败。
     *
     * ## 为什么是"让路"而不是"以后都不用长连"
     * 长连对**自动**判定（走近解锁、车况推送、RSSI 采样）仍然最优，不能废。
     * 唯一需要的是一条规则：**谁要新建连接，先让长连主动断开并暂停重连**，
     * 让 App 的状态与车机的实际连接状态保持一致 —— 宁可短暂断开，也不要"以为连着"。
     */
    fun yieldToExternal(reason: String, pauseMs: Long = YIELD_PAUSE_MS) {
        if (!enabled) return
        val wasLive = phase == Phase.LIVE
        pausedUntil = System.currentTimeMillis() + pauseMs
        stopPoll(); stopAlive(); stopCcrPoll()
        handler.removeCallbacks(reconnectFire)
        phase = Phase.IDLE
        closeGatt()
        AppLog.add(
            "[直连] ⇄ 让路给外部签名链路（$reason）→ 主动断开并暂停重连 ${pauseMs}ms" +
                if (wasLive) "（原本 LIVE：不断开就会和新建连接互抢，写帧会进黑洞）" else "（原本非 LIVE）"
        )
    }

    /** 幂等启动；MAC 未知时静默等待；已绑定车机换 MAC ⇒ 自动重启到新地址。 */
    fun ensureStarted(ctx: Context) {
        val cur = runCatching {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        }.getOrDefault("")
        if (enabled) {
            if (cur.isNotEmpty() && !cur.equals(mac, ignoreCase = true)) {
                AppLog.add("[直连] 车机 MAC 变更 $mac → $cur ⇒ 重启会话")
                stop()
            } else return
        }
        start(ctx)
    }

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (enabled) return
        val c = ctx.applicationContext
        appCtx = c
        val m = runCatching {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        }.getOrDefault("")
        if (m.isEmpty()) return
        val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            AppLog.add("[直连] 蓝牙不可用 → 不启动")
            return
        }
        mac = m
        enabled = true
        pausedUntil = 0L          // ★ 3.16.77：重启会话时清掉上一轮的让路标记
        reconnectFail = 0
        authFailStreak = 0
        authOkCount = 0
        cmdOkCount = 0
        cmdFailCount = 0
        rssi = INVALID_RSSI
        lastAliveAt = 0L
        lastConnectedAt = 0L
        lastDropAt = 0L
        phase = Phase.CONNECTING
        AppLog.add("[直连] ▶ 启动（纯直连）｜车机=$m｜autoConnect=true｜信号走 readRemoteRssi")
        openGatt()
    }

    fun stop() {
        if (!enabled) return
        enabled = false
        phase = Phase.IDLE
        stopPoll(); stopAlive(); stopCcrPoll()
        handler.removeCallbacksAndMessages(null)
        try { authSession?.cancel() } catch (_: Throwable) {}
        authSession = null
        authRxSink = null
        closeGatt()
        AppLog.add("[直连] ■ 已停止｜认证成功 $authOkCount 次｜控车 $cmdOkCount 成 / $cmdFailCount 败")
    }

    fun statusText(): String = when {
        !enabled -> "未运行"
        phase == Phase.LIVE -> "已认证·在线（RSSI ${if (rssi == INVALID_RSSI) "--" else rssi.toString()}）"
        phase == Phase.AUTHING -> "认证中…"
        phase == Phase.DISCOVERING -> "服务发现…"
        phase == Phase.CONNECTING -> "连接中…"
        phase == Phase.WAIT_RETRY -> "断线重连中（失败 $reconnectFail 次）"
        else -> "空闲"
    }

    /**
     * ★★★ 3.16.85（用户 2026-10-22 方案 A）：造一帧控制帧 ——
     * **「等回执」和「不等回执」两条路共用的唯一实现**。
     *
     * 为什么要抽出来：3.16.73 的惨案（把 raw 码当 functionId 传 → 帧根本没造出来 →
     * 界面上只看到"控车失败"，查了半天）根因就是造帧逻辑藏在长流程里、没有单一出口。
     * 造帧代码一旦复制成两份，早晚漂移 ⇒ 现在只留这一份。
     *
     * @param cmdCode raw 车控码（0x05 解锁 / 0x07 锁车 / 0x09 熄火…）
     * @param n       控制计数 counter（调用方负责先取自增前的值，成功后自增）
     * @return success((帧, 是否老钥匙帧族)) / failure(造不出的准确原因)
     */
    private fun buildCtrlFrame(cmdCode: Int, n: Int): Result<Pair<ByteArray, Boolean>> {
        // ★★★ 3.16.73（实机日志铁证 2026-10-21 20:16:05「锁车 失败：不支持的车控码 0x07」）：
        //   上一版把 **raw 控制码**（0x05 解锁 / 0x07 锁车 / 0x1a 开尾箱…）直接塞给
        //   `BtJniUtils.getCmdCtrlCode(int functionId)` —— 它的入参是 **functionId（9001/9002…）**，
        //   传 raw 码必然返回 -1 ⇒ 帧根本没造出来、更没写出去（车况查询能发、控车帧发不出，就是这个）。
        //   正确链路与 3.15.103 **唯一被实机验证成功过**的那条完全一致（见 BydBleSignClient.sendCtrlFrame）：
        //     控制帧 = WatchBleCrypto.buildCtrlFrame(dk, 本会话 carRnd8, appRnd8, rawCmd, counter)
        //   扫码授权拿到的是**手表域钥匙**，车端只认手表端算法造的帧；原厂 so 造的帧会被 2bd8=60 拒（3.16.1 铁证）。
        val dkHex = runCatching {
            CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim()
                .ifEmpty { CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim() }
        }.getOrDefault("")
        val car8 = authSession?.carRnd8
        val app8 = authSession?.appRnd8
        // ★★★ 3.16.83（用户 2026-10-22）：**老钥匙在这条连接上自己造帧**，不再另开连接。
        //   改造前这里只有 `WatchBleCrypto.buildCtrlFrame(dk, ...)` 一条路 ——
        //   老钥匙没有 dk ⇒ 直接判「本地缺数字钥匙 dk」⇒ 回落 BydBleSignClient 新建第二条连接
        //   ⇒ 跟常连互踢（车机只认一条 GATT）⇒ 超时 ⇒ 用户看到「控制全部失败」。
        //   现在两条帧族严格互斥，与官方 App 一致：
        //     · DK 新钥匙   → `WatchBleCrypto.buildCtrlFrame(dk, carRnd8, appRnd8, cmd, counter)`；
        //     · 老钥匙      → `BtJniUtils.createCtrlCmdFrameWithUserInfo(cmd, uid11, pwdHex)`
        //                     （原厂加密帧，**车机唯一认的**；3.16.20 实机验证过，
        //                      软件版 `ctrlFrameCrc` 明文帧车机实测零响应，只作保底不发崩）。
        val isLegacy = try { !CredentialManager.isNewBtKeyAuthMode() } catch (_: Throwable) { false }
        val fr = try {
            if (isLegacy) {
                val login = LegacyBleFrames.resolveLoginCandidates()
                val uid11 = login?.first?.firstOrNull().orEmpty()
                val pwd14 = login?.second
                if (uid11.isEmpty() || pwd14 == null) {
                    null
                } else {
                    val pwdHex = LegacyBleFrames.hexOf(pwd14)
                    val native = runCatching {
                        BtJniUtils.createCtrlCmdFrameWithUserInfo(cmdCode.toByte(), uid11, pwdHex)
                    }.getOrNull()
                    val shaped = native != null && native.size == 20 &&
                        native[0] == 0x5B.toByte() && native[1] == 0xB5.toByte() &&
                        native[18] == 0xF5.toByte() && native[19] == 0xFA.toByte()
                    if (shaped) native
                    else {
                        AppLog.add("[直连] ⚠ 老钥匙原厂控制帧造不出（uid=$uid11 pwd=${pwdHex.length}字符 → " +
                            "${native?.size ?: -1}B）→ 回落软件 CRC32 帧（车机实测不认，仅保底）")
                        LegacyBleFrames.ctrlFrameCrc(cmdCode, n, uid11, pwd14)
                    }
                }
            } else {
                if (dkHex.isEmpty() || car8 == null || app8 == null) null
                else WatchBleCrypto.buildCtrlFrame(dkHex, car8, app8, cmdCode, n)
            }
        } catch (t: Throwable) {
            return Result.failure(Exception("造控制帧异常：${t.message}"))
        }
        if (fr == null || fr.isEmpty()) {
            val why = when {
                isLegacy -> "老钥匙凭据不全（uid11/蓝牙密码），造不出控制帧"
                dkHex.isEmpty() -> "本地缺数字钥匙 dk"
                car8 == null || app8 == null -> "本会话没有会话随机数（认证未落定）"
                else -> "软件手表算法返回空帧"
            }
            return Result.failure(Exception("造控制帧失败：$why"))
        }
        return Result.success(fr to isLegacy)
    }

    /**
     * 发一条控车指令 —— **直接复用当前活连接**，不新建 GATT、不重跑认证。
     *
     * 判据只用蓝牙回执：回显 == 本动作码 && `parseCtrlCmdResult == 1`。
     * 不再等云端车况（用户：「云端验证太慢了」）。
     *
     * @return success(可读文案) / failure(原因)
     */
    suspend fun sendCommand(cmdCode: Int, timeoutMs: Long = CMD_TIMEOUT_MS): Result<String> = withContext(Dispatchers.IO) {
        if (!isLive()) {
            return@withContext Result.failure(IllegalStateException("直连未就绪（${phase}）"))
        }
        if (!cmdBusy.compareAndSet(false, true)) {
            // ★ 3.16.76：文案说清"是链路在等回执"，别让人以为被某种冷却/时间限制挡了。
            return@withContext Result.failure(
                IllegalStateException("上一条控车指令还在等车机回执（最长 ${CMD_TIMEOUT_MS / 1000} 秒），稍等一下再点"))
        }
        val d = CompletableDeferred<Result<String>>()
        try {
            // ★ 3.16.85：造帧细节（raw 码 / 帧族 / counter）全部收进 buildCtrlFrame，
            //   本方法只做三件事：写帧 → 等回执 → 按回执回填状态。
            val n = ctrlCounter
            // ★ 3.16.85：造帧走唯一实现（buildCtrlFrame），本方法只负责"写帧 + 等回执"。
            val built = buildCtrlFrame(cmdCode, n).getOrElse { return@withContext Result.failure(it) }
            val fr = built.first
            val isLegacy = built.second
            ctrlCounter = n + 1
            expectEcho = cmdCode and 0xFF
            cmdDeferred = d
            AppLog.add(
                "[直连] → 控车 cmd=0x%02x counter=%d 回显期望=0x%02x %dB 帧=%s（%s·复用活连接，不重建）"
                    .format(
                        cmdCode, n, expectEcho, fr.size,
                        fr.joinToString("") { "%02x".format(it) },
                        if (isLegacy) "老钥匙 CRC32 帧" else "软件手表算法"
                    )
            )
            writeFrame(fr, "控车帧")
            // ★★★ 3.16.84（用户：「只要把蓝牙锁车控制到3秒内就行」）：
            //   回执等待上限改为调用方传入（联动链按 3 秒总预算分配），默认仍是 8 秒。
            val waitMs = timeoutMs.coerceIn(300L, CMD_TIMEOUT_MS)
            val r = withTimeoutOrNull(waitMs) { d.await() }
                ?: Result.failure(Exception("控车回执超时 ${waitMs}ms（车机未应答）"))
            if (r.isSuccess) {
                cmdOkCount++
                // ★ 车机刚执行完，状态变了 —— 立刻用蓝牙查一次，把新状态落库（不等云端 3~6s）
                // ★★★ 3.16.76（用户 2026-10-21「手动操作不能有时间限制」）：
                //   3.16.75 停掉 10s 周期轮询后，这里只剩**一次 300ms** —— 车机把新状态
                //   落定通常要 1~3 秒，300ms 那次大概率还是旧值；而车机「状态变化主动推 0x3d」
                //   又不保证每次都给 ⇒ 手动点完，界面状态可能一直停在旧值，看着像"没执行"。
                //   ⇒ 改成**阶梯三连查**（一次性，不是周期轮询）：300ms / 1.5s / 3.5s，
                //     覆盖车机落定的时间窗，查完就停，不产生任何持续流量。
                listOf(300L, 1_500L, 3_500L).forEach { delayMs ->
                    handler.postDelayed({ queryCarConditionNow("控车完成刷新+${delayMs}ms") }, delayMs)
                }
            } else {
                cmdFailCount++
                // ★★★ 3.16.77（2026-10-21 21:17:40 铁证：cmd=0x07 写出去后零下行帧）：
                //   **回执超时 ≠ 车机不认这个码，而是这条连接多半已经被车机回收了** ——
                //   车机只接受一条 BLE 连接，任何走"新建连接"的动作（手动解锁/闪灯/寻车/关窗）
                //   都会把长连接踢掉，而本类收不到断开回调时 phase 仍停在 LIVE。
                //   ⇒ 超时后必须主动断开+重连，否则下一次还会往同一条死连接写帧（永远超时）。
                val timedOut = r.exceptionOrNull()?.message?.contains("超时") == true
                // ★★★ 3.16.84：**预算内短超时 ≠ 长连接被车机回收**。
                //   联动链为了 3 秒内跑完，每步只等 700ms / 锁车 1.2s；这种"到点没等到回执"只说明
                //   预算用完了，链路本身可能好着。若也走下面的「断开重连」，第一步熄火超时就会把
                //   后面的关窗/锁车全部废掉（isLive=false 发不出帧）⇒ 3 秒链必然失败。
                val isBudgetWait = timeoutMs < CMD_TIMEOUT_MS
                if (timedOut && !isBudgetWait) {
                    AppLog.add("[直连] ⚠ 控车回执超时 ⇒ 判定长连接已被车机回收，主动断开重连（不继续往死链路写帧）")
                    phase = Phase.IDLE
                    closeGatt()
                    scheduleReconnect()
                }
                // ★ 3.16.76：**失败也要对一次状态** —— 回执丢了不代表车没动（车机执行了但不回帧
                //   的情况实测存在）。超时后查一次，让界面用真实状态说话，而不是停在"失败"上让人重按。
                //   ⚠ 但连接已判定要重建时不再补查（写进死链路同样是白发，等重连后再说）。
                // ★ 3.16.84：预算内短超时**要补查** —— 车机很可能已经执行了，只是没在预算内回帧；
                //   这次查回来的车况正好给 5 秒复核兜底用。
                if (!timedOut || isBudgetWait) {
                    handler.postDelayed({ queryCarConditionNow("控车失败后核对") }, 3_500L)
                }
            }
            r
        } finally {
            cmdDeferred = null
            expectEcho = -1
            cmdBusy.set(false)
        }
    }

    /**
     * ★★★ 3.16.85（用户 2026-10-22 方案 A）：「**写帧成功就算发出、不等回执**」。
     *
     * 为什么需要这条路：
     *   联动链是「熄火 → 关车窗 → 锁车」。3.16.84 给每步 700ms 回执预算，弱信号（-91dBm）
     *   下中间两步**必然**等不到回执 ⇒ 每步白烧 700ms ⇒ 轮到锁车时预算只剩几百毫秒
     *   ⇒ 锁车超时 ⇒ 整条蓝牙链判失败（用户 2026-10-22 截图：84 版自动锁车全失败）。
     *
     * 但中间这两步真的需要回执吗？**不需要**：
     *   · 它们是"发出去就该做的事"，车机受不受理不影响后面能不能锁车；
     *   · 真正的判据是**车况**（熄火没熄火、窗关没关）—— 上层 5 秒复核本来就会查；
     *   · 而锁车是必选步、**必须**等到回执，它才是配得上那 3 秒的角色。
     *
     * 所以这里：造帧 → 写出去 → 记"已发出" → 留一个帧间隔，然后立刻返回。
     * 单步成本 ≈ 40ms（写）+ [SEND_GAP_MS]（帧间隔）≈ 300ms，
     * 两步 ≈ 600ms，剩余 ~2.4s 全给锁车（够它等一次回执 + 一次重发）。
     *
     * 两条安全保证（迟到的回执不会污染后面的锁车）：
     *   ① 本方法**不挂 cmdDeferred** ⇒ `onCtrlReply` 第一行 `cmdDeferred ?: return` 直接丢弃；
     *   ② 即使锁车已经在等回执，`onCtrlReply` 里 `echo != expectEcho` 的防串帧也会拦住
     *      （迟到的 0x09 熄火回执 ≠ 锁车的 0x07）。
     *
     * @param gapMs 帧间隔。NO_RESPONSE 没有链路层确认，背靠背连写实测会丢帧，
     *              所以这里必须留出车机处理时间（默认 [SEND_GAP_MS]）。
     */
    suspend fun sendCommandNoWait(cmdCode: Int, gapMs: Long = SEND_GAP_MS): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isLive()) {
            return@withContext Result.failure(IllegalStateException("直连未就绪（${phase}）"))
        }
        if (!cmdBusy.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("上一条控车指令还在等车机回执，稍后再发"))
        }
        try {
            val n = ctrlCounter
            val built = buildCtrlFrame(cmdCode, n).getOrElse { return@withContext Result.failure(it) }
            val fr = built.first
            val isLegacy = built.second
            ctrlCounter = n + 1
            // ★ 不挂 deferred、不设回显期望 —— 这一步就是"发完不管"。
            cmdDeferred = null
            expectEcho = -1
            AppLog.add(
                "[直连] → 控车(不等回执) cmd=0x%02x counter=%d %dB 帧=%s（%s·复用活连接）"
                    .format(
                        cmdCode, n, fr.size,
                        fr.joinToString("") { "%02x".format(it) },
                        if (isLegacy) "老钥匙 CRC32 帧" else "软件手表算法"
                    )
            )
            val wrote = writeFrame(fr, "控车帧(不等回执)")
            if (!wrote) {
                return@withContext Result.failure(Exception("控制帧没写出去（链路/通道已失效）"))
            }
            if (gapMs > 0) delay(gapMs)
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            cmdBusy.set(false)
        }
    }

    /** 立刻发一次车况查询（仅 LIVE 态有效）。 */
    fun queryCarConditionNow(why: String = "定时") {
        if (!isLive()) return
        try {
            val op = BtJniUtils.getOperationTypeCarConditionInquiry()
            val fr = BtJniUtils.createVehicleStatusInquiryFrame(op)
            if (fr == null || fr.isEmpty()) {
                AppLog.add("[直连] ⚠ 车况查询帧为空（$why）")
                return
            }
            AppLog.add("[直连] → 车况查询（$why）op=0x%02x %dB".format(op.toInt() and 0xFF, fr.size))
            writeFrame(fr, "车况查询帧")
        } catch (t: Throwable) {
            AppLog.add("[直连] ⚠ 车况查询异常（$why）：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 连接管理
    // ══════════════════════════════════════════════════════════════════════

    @SuppressLint("MissingPermission")
    private fun openGatt() {
        val c = appCtx ?: return
        val m = mac
        if (m.isEmpty()) return
        val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) return
        val dev: BluetoothDevice = try {
            adapter.getRemoteDevice(m)
        } catch (t: Throwable) {
            AppLog.add("[直连] MAC 非法：$m")
            return
        }
        closeGatt()
        phase = Phase.CONNECTING
        // ★★ autoConnect=true 是"靠信号判靠近"的唯一可行实现（理由见类注释）
        gatt = try {
            dev.connectGatt(c, true, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            AppLog.add("[直连] connectGatt 异常：${t.message ?: t.javaClass.simpleName}")
            null
        }
        hangTask?.let { handler.removeCallbacks(it) }
        val h = Runnable {
            if (enabled && phase == Phase.CONNECTING) {
                AppLog.add("[直连] ⏱ 建连 ${CONNECT_HANG_MS}ms 无回调 → 判挂死，重建客户端")
                closeGatt()
                openGatt()
            }
        }
        hangTask = h
        handler.postDelayed(h, CONNECT_HANG_MS)
    }

    private fun closeGatt() {
        val g = gatt
        gatt = null
        sendChar = null; recvChar = null; nameChar = null
        if (rssi != INVALID_RSSI) lastRssiBeforeDrop = rssi
        rssi = INVALID_RSSI
        try { g?.disconnect() } catch (_: Throwable) {}
        try { g?.close() } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.16.89（用户 2026-10-23「70 几它连接是稳定的，为什么也是失败」）——
     * **连接正在跑（CONNECTING/DISCOVERING/AUTHING）时，任何人都不得把 phase 踩回 WAIT_RETRY。**
     *
     * 改造前 [scheduleReconnect] 结尾无条件 `phase = Phase.WAIT_RETRY`，而 [reconnectFire] 每
     * [RECONNECT_FAST_MS] 调一次它 ⇒ `openGatt()` 刚把 phase 置成 CONNECTING，300ms 后就被踩回
     * WAIT_RETRY ⇒ 下一次 tick 看到"不在连接中"又去 openGatt() ……
     * 结果 autoConnect=true 由控制器托管的那条连接**每 300ms 被自己的状态机推倒重来一次**，
     * 永远走不完 认证 → 永远到不了 LIVE。日志里「连续重连失败 3 次」（900ms）就是这个死循环的计数。
     */
    private fun inFlight(): Boolean =
        phase == Phase.CONNECTING || phase == Phase.DISCOVERING || phase == Phase.AUTHING

    private fun scheduleReconnect() {
        if (!enabled) return
        handler.removeCallbacks(reconnectFire)
        // ★ 3.16.77：让路期还没过 ⇒ 按剩余时间排队，别抢外部签名链路的连接
        val wait = pausedUntil - System.currentTimeMillis()
        if (wait > 0L) {
            if (!inFlight()) phase = Phase.WAIT_RETRY
            handler.postDelayed(reconnectFire, wait)
            return
        }
        // ★★★ 3.16.83：认证连续失败要**退避**（详见 [authFailStreak] 的说明）。
        //   改造前这里是死板的 300ms —— 凭据缺失时就是 1~3 秒一轮的无限空转，
        //   既是用户看到的「示波器一直在连/断之间跳」，也是耗电和日志被刷爆的来源。
        val delay = when {
            authFailStreak >= 6 -> 30_000L
            authFailStreak >= 4 -> 10_000L
            authFailStreak >= 2 -> RECONNECT_SLOW_MS
            reconnectFail >= RECONNECT_SLOW_AFTER -> RECONNECT_SLOW_MS
            else -> RECONNECT_FAST_MS
        }
        if (authFailStreak == 2 || authFailStreak == 4 || authFailStreak == 6) {
            AppLog.add("[直连] 认证连续失败 ${authFailStreak} 次 → 重连退避到 ${delay / 1000}s（不再空转）")
        }
        if (!inFlight()) phase = Phase.WAIT_RETRY
        handler.postDelayed(reconnectFire, delay)
    }

    private val reconnectFire: Runnable = object : Runnable {
        override fun run() {
            if (!enabled) return
            // ★ 3.16.77：到点先看让路期过没过（可能被别人又续了一次）——
            //   ⚠ 这里**不能**用 `Runnable { reconnectFire }` 的 lambda 形式（val 初始化器自引用会让
            //   Kotlin 类型推断递归炸掉，实测报 "Type checking has run into a recursive problem"），
            //   所以写成 object : Runnable，`this` 才有明确的 Runnable 类型可直接排下一次。
            if (pausedUntil - System.currentTimeMillis() > 0L) {
                scheduleReconnect()
                return
            }
            // ★★★ 3.16.89（用户 2026-10-23「70 几它连接是稳定的，为什么也是失败」）——
            //   **连接正在跑（CONNECTING/DISCOVERING/AUTHING）就只复查，绝不调 g.connect()。**
            //
            //   改造前的写法是"只要 gatt != null 就 reconnectFail++ 然后 g.connect()"，配合
            //   RECONNECT_FAST_MS=300ms ⇒ 每 300ms 对同一个对象发一次连接请求。Android 在连接
            //   进行中对同一 BluetoothGatt 重复 connect() 会**取消并重置**这次尝试 ——
            //   autoConnect=true 本来就是交给控制器托管的，应用层这么插手等于每 300ms 把刚
            //   起来的连接掐断一次，认证永远走不完，phase 永远回不到 LIVE。
            //   日志里「连续重连失败 3 次 → 转慢速」正好出现在 900ms（300×3）内，是**定时器跳了
            //   3 次的计数**，不是 3 次真实连接失败 —— 真连接尝试最少也要 3~12s。
            if (gatt != null && inFlight()) {
                handler.postDelayed(this, RECONNECT_WAIT_MS)
                return
            }
            val g = gatt
            if (g == null) {
                // 没有对象：干净地建一次（openGatt 内部自带 CONNECT_HANG_MS 挂死兜底）
                openGatt()
            } else {
                // 有对象但已停在 WAIT_RETRY（底层早就断了，只是没清理）⇒ 清掉重建。
                //   旧对象不 close 会一直占着 GATT 客户端，和新建连接抢同一台车机（status=133）。
                AppLog.add("[直连] 旧连接对象已失效 → 清理后重建（不再对旧对象调 connect）")
                closeGatt()
                openGatt()
            }
            handler.postDelayed(this, RECONNECT_WAIT_MS)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // GATT 回调
    // ══════════════════════════════════════════════════════════════════════

    private val cb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    reconnectFail = 0
                    authOkInConn = false
                    lastConnectedAt = System.currentTimeMillis()
                    hangTask?.let { handler.removeCallbacks(it) }
                    phase = Phase.DISCOVERING
                    authStarted.set(false)
                    frameAssembler = BleFrameAssembler()
                    AppLog.add("[直连] ✓ 已连接（status=$status）→ 先协商 MTU")
                    // ★ 串行化：MTU 与 discoverServices 不许并发（3.16.68 实测 133/空服务表）
                    try {
                        val ok = g.requestMtu(247)
                        if (!ok) {
                            AppLog.add("[直连] requestMtu 返回 false → 直接拉服务表")
                            try { g.discoverServices() } catch (_: Throwable) {}
                        }
                    } catch (t: Throwable) {
                        AppLog.add("[直连] requestMtu 异常：${t.message} → 直接拉服务表")
                        try { g.discoverServices() } catch (_: Throwable) {}
                    }
                    startPoll(g)
                    startAlive(g)
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val held = if (lastConnectedAt > 0) (System.currentTimeMillis() - lastConnectedAt) / 1000 else -1L
                    stopPoll(); stopAlive(); stopCcrPoll()
                    nameChar = null
                    lastDropAt = System.currentTimeMillis()
                    if (rssi != INVALID_RSSI) lastRssiBeforeDrop = rssi
                    rssi = INVALID_RSSI
                    val wasLive = phase == Phase.LIVE
                    authOkInConn = false
                    phase = Phase.WAIT_RETRY
                    // ★★★ 3.16.89（用户 2026-10-23「70 几它连接是稳定的，为什么也是失败」）——
                    //   断开后**必须清掉旧对象**。原来这里只置 WAIT_RETRY 不 close：
                    //     ① reconnectFire 每 tick 对这条已断的对象调 connect()，反复重置连接尝试；
                    //     ② 旧 GATT 客户端不释放，会和 BydBleSignClient 的新建连接抢同一台车机（status=133）。
                    //   清掉之后 reconnectFire 走"gatt == null → openGatt()"，是一次干净的 connectGatt，
                    //   autoConnect=true 才能真正交给控制器托管。
                    if (gatt === g) closeGatt()
                    // 真正的"连接失败次数"只在这里 +1（原来错记在 reconnectFire 的每次 tick 里，
                    //   300ms×3 就误报"连续重连失败 3 次"，把退避抬到 3s/10s/30s，等于自己封死重连）。
                    if (!wasLive) reconnectFail++
                    AppLog.add("[直连] ✗ 断开（status=$status｜保持 ${held}s｜断开前RSSI=$lastRssiBeforeDrop｜" +
                        "${if (wasLive) "已认证掉线 → 重连后需重新认证" else "未认证掉线"}）")
                    // 在途控车立刻失败，别让调用方干等超时
                    cmdDeferred?.let { d ->
                        if (!d.isCompleted) d.complete(Result.failure(Exception("链路断开（status=$status）")))
                    }
                    scheduleReconnect()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            AppLog.add("[直连] MTU=$mtu（status=$status）→ 拉服务表")
            try { g.discoverServices() } catch (t: Throwable) {
                AppLog.add("[直连] discoverServices 异常：${t.message}")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLog.add("[直连] 服务发现失败 status=$status")
                return
            }
            val svc = pickService(g)
            if (svc == null) {
                AppLog.add("[直连] ✗ 未找到车控服务 → 重连重试")
                closeGatt(); scheduleReconnect()
                return
            }
            sendChar = pickChar(g, UUID_SEND, BluetoothGattCharacteristic.PROPERTY_WRITE)
            recvChar = pickChar(g, UUID_RECV, BluetoothGattCharacteristic.PROPERTY_NOTIFY)
            nameChar = runCatching {
                g.getService(UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"))
                    ?.getCharacteristic(UUID_DEVICE_NAME)
            }.getOrNull()

            AppLog.add("[直连] 服务=${svc.uuid} 写=${sendChar?.uuid ?: "<无>"} 收=${recvChar?.uuid ?: "<无>"}")

            // ★ 3.20.13 微动开关排查：把 BYD 服务下的**全部** characteristic 打出来。
            //   目的：确认车机是不是只有 42590002(写)/42590003(收) 两条，还是另有一条带
            //   PROPERTY_NOTIFY 的通道我们从没订阅过（微动开关事件若走那条，就永远收不到）。
            if (RAW_DUMP) {
                runCatching {
                    for (sv in g.services) for (ch in sv.characteristics) {
                        AppLog.add(
                            "[GATT] %s / %s props=0x%02x".format(sv.uuid, ch.uuid, ch.properties)
                        )
                    }
                }.onFailure { AppLog.add("[GATT] 枚举失败：${it.message}") }
            }

            val s = sendChar
            if (s == null) {
                AppLog.add("[直连] ✗ 无可写特征 → 重连重试")
                closeGatt(); scheduleReconnect()
                return
            }
            val r = recvChar
            if (r == null) {
                AppLog.add("[直连] 无 notify 特征 → 直接认证（大概率收不到回执）")
                startAuth()
                return
            }
            // ★ 官方 V22 §四：必须先开通知，再认证
            val okSet = try {
                g.setCharacteristicNotification(r, true)
            } catch (_: Throwable) { false }
            val desc = r.getDescriptor(CCCD)
            if (!okSet || desc == null) {
                AppLog.add("[直连] ⚠ CCCD 使能失败（set=$okSet desc=${desc != null}）→ 仍尝试认证")
                startAuth()
                return
            }
            try {
                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(desc)
                AppLog.add("[直连] → 写 CCCD 2902（等 onDescriptorWrite 后认证）")
            } catch (t: Throwable) {
                AppLog.add("[直连] ⚠ writeDescriptor 异常：${t.message} → 直接认证")
                startAuth()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != CCCD) return
            AppLog.add("[直连] ← CCCD 写入结果 status=$status → 开始认证")
            startAuth()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLog.add("[直连] ⚠ onCharacteristicWrite status=$status（${ch.uuid}）")
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            val data = runCatching { ch.value }.getOrNull() ?: return
            onNotify(data)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, r: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && r in -127..-1) {
                // 重连瞬间首帧是垃圾读数（链路功率未稳），与 GattProbe 同款防护
                val justReconnected = lastConnectedAt > 0L &&
                    System.currentTimeMillis() - lastConnectedAt < 3_000L
                val prevValid = rssi in -127..-1
                val junk = justReconnected && prevValid && Math.abs(r - rssi) > 25
                if (!junk) {
                    rssi = r
                    lastAliveAt = System.currentTimeMillis()
                }
            } else {
                rssi = INVALID_RSSI
            }
        }
    }

    // ── 通道选择（与 BydBleSignClient.pickChannels 同口径，精简版）──

    private fun norm(u: UUID?): String = (u?.toString() ?: "").lowercase().replace("-", "")

    private fun pickService(g: BluetoothGatt): BluetoothGattService? {
        val want = norm(UUID_SVC_BYD)
        g.services.firstOrNull { norm(it.uuid) == want }?.let { return it }
        // 新车机第二套：00003008-427D-EE7D-6974-7DC1FA381C07 / 00003008-0000-1000-8000-00805F9B34FB
        g.services.firstOrNull { norm(it.uuid).startsWith("00003008") }?.let { return it }
        // 兜底：同时具备 WRITE 与 NOTIFY 特征的服务
        return g.services.firstOrNull { svc ->
            val hasW = svc.characteristics.any {
                (it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            }
            val hasN = svc.characteristics.any {
                (it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            }
            hasW && hasN
        }
    }

    /** 在全车机服务范围内按 UUID 精确找特征（42590002/3 未必挂在首选服务节点下）。 */
    private fun pickChar(g: BluetoothGatt, want: UUID, needProps: Int): BluetoothGattCharacteristic? {
        val w = norm(want)
        for (s in g.services) {
            s.characteristics.firstOrNull { norm(it.uuid) == w }?.let { return it }
        }
        for (s in g.services) {
            s.characteristics.firstOrNull { (it.properties and needProps) != 0 }?.let { return it }
        }
        return null
    }

    // ══════════════════════════════════════════════════════════════════════
    // 认证
    // ══════════════════════════════════════════════════════════════════════

    private fun startAuth() {
        if (!enabled) return
        if (!authStarted.compareAndSet(false, true)) return
        val g = gatt ?: return
        val sc = sendChar ?: return
        phase = Phase.AUTHING
        val d = CompletableDeferred<Boolean>()
        authDeferred = d

        val io = object : BleAuthIo {
            override fun write(frame: ByteArray) {
                // 认证帧原样写出，一个字节都不改（铁律）
                try {
                    sc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    sc.value = frame
                    g.writeCharacteristic(sc)
                } catch (t: Throwable) {
                    AppLog.add("[直连] ⚠ 认证帧写入异常：${t.message}")
                }
            }
            override fun attachRx(listener: (ByteArray) -> Unit) { authRxSink = listener }
            override fun detachRx() { authRxSink = null }
        }

        val sess = BleAuthSession(
            io, handler,
            { AppLog.add("[直连]    · $it") },
            { ok, detail ->
                if (authRxSink != null) {
                    AppLog.add("[直连] 认证会话结束：ok=$ok $detail")
                }
                if (!d.isCompleted) d.complete(ok)
                if (ok) {
                    authOkCount++
                    authOkInConn = true
                    authFailStreak = 0
                    lastAuthOkAt = System.currentTimeMillis()
                    ctrlCounter = 1   // 新会话 = 计数器归 1（车端按会话防重放，跨会话不能沿用旧值）
                    phase = Phase.LIVE
                    AppLog.add("[直连] ✓✓ 认证通过（$detail）→ 进入 LIVE：保持连接、复用连接控车、蓝牙取车况")
                    // ★ 官方在认证前一律关掉「已存在连接就重建」的分支；我们这里连接已建立，
                    //   认证通过后不再动链路 —— 后续控车直接写（这就是"连接后直接认证"）。
                    handler.postDelayed({ queryCarConditionNow("认证通过首查") }, 500L)
                    startCcrPoll()
                } else {
                    if (authFailStreak < 12) authFailStreak++
                    phase = Phase.WAIT_RETRY
                    AppLog.add("[直连] ✗ 认证失败（$detail）→ 断开重连重试（连续第 $authFailStreak 次，失败会逐步退避）")
                    closeGatt()
                    scheduleReconnect()
                }
            }
        )
        authSession = sess

        val dk = runCatching {
            CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim()
                .ifEmpty { CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim() }
        }.getOrDefault("")
        val proto = runCatching {
            CredentialManager.get(CredentialManager.BLE_AUTH_PROTO, "").trim().toIntOrNull()
        }.getOrNull()
        val protoState = runCatching {
            CredentialManager.get(CredentialManager.BLE_AUTH_PROTO_STATE, "").trim().toIntOrNull()
        }.getOrNull()
        val keyNo = keyNoByte().toLong() and 0xFFL

        // ★★★ 3.16.83（用户 2026-10-22「老钥匙也是用直连通道直接发送指令是吧，和官方 app 一样的是吧」）：
        //   **老钥匙凭据必须一起交出去** —— 这是 3.16.82 及之前最要命的漏洞：
        //   本类对老钥匙车照样 connectGatt，但 `sess.start(..., null, null)` 把 phone/pwd 传成 null，
        //   BleAuthSession 走老钥匙分支（唤醒①② → 版本帧 → KA 帧全部正常）后，死在
        //   `KA 后需用户鉴权：缺 phone/pwd` → closeGatt + 300ms 重连 → **1~3 秒一轮死循环**。
        //   现场表现正是用户报的「示波器 1 秒已连接、下一秒又未连接」；
        //   而老钥匙永远到不了 LIVE ⇒ 控车只能回落 BydBleSignClient 另开第二条连接
        //   ⇒ 与常连抢车机唯一的一条 GATT ⇒ 互踢 ⇒ 「蓝牙链路超时（15s）」⇒ 控制全部失败。
        //
        //   官方 App 就是**一条连接走到底**：
        //     唤醒①② → 版本帧 → KA（G_dh）→ 用户ID帧(uid11) → 口令帧(pwd14) → CRC32 控制帧。
        //   这里照抄：uid11 + pwd14 在认证入口一并传入，认证通过后直接用同一条连接发控制帧。
        val isNewKey = proto == 1 && protoState == 1 && dk.isNotEmpty()
        var legacyUid = ""
        var legacyPwdHex = ""
        if (!isNewKey) {
            val login = try { LegacyBleFrames.resolveLoginCandidates() } catch (_: Throwable) { null }
            legacyUid = login?.first?.firstOrNull().orEmpty()
            legacyPwdHex = login?.second?.let { LegacyBleFrames.hexOf(it) }.orEmpty()
        }
        AppLog.add(
            "[直连] 开始认证：authProto=$proto state=$protoState keyNo=$keyNo hasDk=${dk.isNotEmpty()}" +
                if (isNewKey) " 钥匙=新（DK）"
                else " 钥匙=老（legacy）uid11=${legacyUid.ifEmpty { "缺" }}" +
                    " pwd=${if (legacyPwdHex.isEmpty()) "缺" else "${legacyPwdHex.length}字符"}"
        )
        if (!isNewKey && (legacyUid.isEmpty() || legacyPwdHex.isEmpty())) {
            AppLog.add("[直连] ⚠ 老钥匙凭据不全（uid11/pwd 有缺）→ 认证必然停在 KA 之后；请先在设置里保存账号密码")
        }
        sess.start(
            dk.ifEmpty { null }, proto, protoState, keyNo,
            legacyUid.ifEmpty { null }, legacyPwdHex.ifEmpty { null },
        )

        // 认证卡住兜底：超时判失败，重连重试（重建链路往往就好了）
        handler.postDelayed({
            val dd = authDeferred
            if (dd != null && !dd.isCompleted && enabled) {
                AppLog.add("[直连] ✗ 认证超时 ${AUTH_TIMEOUT_MS}ms → 断开重连")
                try { sess.cancel() } catch (_: Throwable) {}
                if (!dd.isCompleted) dd.complete(false)
                if (authFailStreak < 12) authFailStreak++
                phase = Phase.WAIT_RETRY
                closeGatt()
                scheduleReconnect()
            }
        }, AUTH_TIMEOUT_MS)
    }

    private fun keyNoByte(): Byte {
        val cur = runCatching {
            CredentialManager.get(CredentialManager.BLE_KEY_NO, "0").trim().toLongOrNull() ?: 0L
        }.getOrDefault(0L)
        val dkNow = runCatching {
            CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim()
                .ifEmpty { CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim() }
        }.getOrDefault("")
        val fpAt = runCatching {
            CredentialManager.get(CredentialManager.BLE_KEY_NO_FP, "").trim()
        }.getOrDefault("")
        if (fpAt.isNotEmpty() && dkNow.isNotEmpty() && !dkNow.uppercase().startsWith(fpAt.uppercase())) {
            return 0
        }
        return cur.coerceIn(0L, 255L).toByte()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 收帧分发
    // ══════════════════════════════════════════════════════════════════════

    private fun onNotify(data: ByteArray) {
        // ★ 3.20.13（2026-10-25 微动开关排查）：**原始字节全量打出来**。
        //   目的：验证「人按门把手微动开关」时车机在 BLE 上到底有没有动作。
        //   必须打在这里 —— 下面 `frameAssembler.feed` 只认 A5 5A / B5 5B 头 + F5 FA 尾 + crc8，
        //   不符合的帧会被**静默丢弃**，连 `else ->` 那行都到不了。
        //   开这个开关只多几行日志，不改任何行为；排查完可以关掉（见 RAW_DUMP）。
        if (RAW_DUMP) {
            AppLog.add("[抓包] ← RAW ${data.size}B " + hex(data))
        }
        val payloads = try {
            frameAssembler.feed(data)
        } catch (_: Throwable) {
            return
        }
        if (payloads.isEmpty()) {
            if (RAW_DUMP) AppLog.add("[抓包] ⚠ 上面这包没通过拆包校验（头/尾/crc 不符），已丢弃")
            return
        }

        // ① 认证期间：整块喂认证会话
        val sink = authRxSink
        if (sink != null) {
            for (p in payloads) {
                try { sink(p) } catch (_: Throwable) {}
            }
            return
        }

        // ② LIVE 阶段：按官方 so 判响应类型
        for (pl in payloads) {
            val type = try { BtJniUtils.parseRespTypeCodeResult(pl).toInt() and 0xFF } catch (_: Throwable) { -1 }
            when (type) {
                CODE_CTRL -> onCtrlReply(pl)
                CODE_CAR_CONDITION -> onCarCondition(pl)
                // ★ 3.20.13 微动开关排查：只观测、不动作。看到了就是"车机会上报"，再谈怎么用。
                CODE_MICRO_SWITCH ->
                    AppLog.add("[抓包] ★★ 微动开关帧 type=0x25 (${pl.size}B) ${hex(pl)}")
                else -> AppLog.add(
                    "[直连] ← 下行帧 type=0x%02x（忽略）%s".format(type, hex(pl))
                )
            }
        }
    }

    private fun onCtrlReply(pl: ByteArray) {
        val echo = try { BtJniUtils.parseCmdType(pl).toInt() and 0xFF } catch (_: Throwable) { -1 }
        val result = try { BtJniUtils.parseCtrlCmdResult(pl).toInt() and 0xFF } catch (_: Throwable) { -1 }
        val doors = try { BtJniUtils.parseDoorStates(pl).toInt() and 0x3F } catch (_: Throwable) { 0 }
        AppLog.add("[直连] ← 控车回执：回显=0x%02x 结果=%d 门位=0x%02x".format(echo, result, doors))

        // ★ 3.16.89：控车回执同样是「链路活着且已认证」的证据 —— 与车况帧同一条纠正规则。
        if (authOkInConn && phase != Phase.LIVE) {
            val was = phase
            phase = Phase.LIVE
            AppLog.add("[直连] ⟳ 收到控车回执 → 状态纠正 $was → LIVE")
        }

        val d = cmdDeferred ?: return
        if (d.isCompleted) return
        val want = expectEcho
        if (want >= 0 && echo != want) {
            AppLog.add("[直连]   回显 0x%02x ≠ 本次动作 0x%02x → 忽略（防串帧）".format(echo, want))
            return
        }
        if (result == 1) {
            d.complete(Result.success(ctrlOkText(echo, doors)))
        } else {
            d.complete(Result.failure(Exception("车机拒绝执行（结果码=$result 回显=0x%02x）".format(echo))))
        }
    }

    /**
     * ★★★ 3.16.88（用户 2026-10-22「手动操作能不能返回车况？蓝牙模式」→ A 方案）：
     *   把**新建连接会话**（[BydBleSignClient]，即手动控车 / 长连接不 LIVE 时走的那条路）
     *   收到的 0x3D 车况帧，喂进**与长连接完全同一条**落库路径。
     *
     * ## 为什么要这么做
     *   车机同一时刻只服务一条 BLE 连接（见 [BydBleSignClient] 的 CTRL_HOLD_MS 注释）。
     *   手动操作走的是「新建连接」——那条路以前只在 `writeDiag` 里打一行日志就把 0x3D 丢掉，
     *   ⇒ 车明明把真值推过来了，界面/门控却一条都拿不到，只能等云端。
     *
     * ## 为什么是零风险
     *   不动任何时序、锁、保活：只是把「已经收到的帧」多做一次落库
     *   （`lastCarCondition` / `lastCarConditionAt` / `latestBriefJson` / [CarStateGate.recordBle]），
     *   与长连接路径一字不差；推界面仍由 `WebBridge.pushBleStatus()` 照旧节奏做。
     *
     * ⚠ 调用方必须自己保证「这是本次控车**之后**的帧」——旧状态帧进来会把自动复核带偏
     *   （判据见 `BleScanService.bleRecheckBrief` 的 `at <= cmdAt`）。
     *   `BydBleSignClient` 用 `ctrlSentAt` 卡这一道。
     */
    fun ingestCarCondition(pl: ByteArray) = onCarCondition(pl)

    private fun onCarCondition(pl: ByteArray) {
        val st = CarConditionStatus()
        val ok = try { BtJniUtils.parseCarConditionStatus(st, pl) } catch (_: Throwable) { false }
        if (!ok) {
            AppLog.add("[直连] ← 车况帧解析失败（so 返回 false）")
            return
        }
        val now = System.currentTimeMillis()
        // ★★★ 3.16.89（用户 2026-10-23「70 几它连接是稳定的，为什么也是失败」）——
        //   **收到车况帧 = 链路此刻确实活着**，phase 必须据此纠正，不能让状态机停在 WAIT_RETRY。
        //
        //   现场铁证（diag-20261023）：08:21:32 还能收到「车况（蓝牙）：档位=3 READY=2」，
        //   而 08:21:33 锁车步判 isLive()=false ⇒ 绕去新建连接 ⇒ 白等 4 秒被 3 秒预算砍断。
        //   能收到 notify 说明 GATT 通着、服务发现完成、notify 已使能，**这条连接完全可用**，
        //   只是 phase 被 scheduleReconnect() 踩成了 WAIT_RETRY，程序就自己不用它了。
        //
        //   门控：只有本连接内认证过才纠正（车机只在认证通过后才推 0x3D，
        //   这个条件在物理上恒成立；留着是防止把"未认证连接"误判成可发控车帧）。
        //   ⚠ 不动 pausedUntil：让路期 isLive() 仍返回 false，不会去抢 BydBleSignClient 的连接。
        if (authOkInConn && phase != Phase.LIVE) {
            val was = phase
            phase = Phase.LIVE
            AppLog.add("[直连] ⟳ 收到车况帧 → 状态纠正 $was → LIVE（链路一直是通的，只是状态机没跟上）")
        }
        lastCarCondition = st
        lastCarConditionAt = now
        // ★ 映射成与云端同键名的 brief（界面直接能显示，不需要第二套解析）
        latestBriefJson = buildBrief(st)
        // ★★★ 落库：让 CarStateGate 一套判定同时吃云端与蓝牙（不再另起 store）
        try {
            CarStateGate.recordBle(st, now)
        } catch (t: Throwable) {
            AppLog.add("[直连] ⚠ recordBle 异常：${t.message}")
        }
        AppLog.add("[直连] ← 车况（蓝牙）：${st.toChineseSummary()}")
    }

    /**
     * 把 [CarConditionStatus] 映射成与云端 brief 同键名的 JSON。
     *
     * ## 只写「确实知道」的键 —— 一个都不猜
     *   · `locked`     ← 官方 so 语义函数 `isDoorLockLocked()`
     *   · `engine_on`  ← `!isCarStalled()`
     *   · `power_gear` ← 原值（3 = ON，云端口径一致）
     *   · `windows[]` / `windows_open_n` / `windows_known` ← 四窗百分比（>0 视为开）
     *   · `air_con_on` ← `isACStateOn()`
     *   · `trunk_open` ← `doorRearDoor`（**3.16.82 起**，见下）
     *
     *     ★★★ 3.16.82（用户 2026-10-22「A：蓝牙也要能取后备箱」）：
     *       `doorRearDoor` 就是尾门。三条证据链：
     *         ① 官方 `CarConditionStatus.toChineseSummary()` 把本字段打成 `尾=`（同组还有 `盖=` = 前机盖）；
     *         ② 同帧四门 LF/RF/LR/RR 在整车关门态实测**全为 1**，尾门同时为 1
     *            （diag-20261018-154042：「门[LF=1 RF=1 LR=1 RR=1 尾=1 盖=1]」）；
     *         ③ 车窗同族字段官方口径 `1=关 / 2=开`，门与窗同编码。
     *       ⇒ **1 = 关，2 = 开**。
     *       ⚠ 保守策略：**只有 1 和 2 才给这个键**，其它值（未上报 / 车型不同）一律不写 ——
     *         宁可退回云端记忆窗，也绝不把「判不出」硬判成「关着」，那会让后备箱开着照样锁车。
     *
     *     ## 明确**不给**的键（给了就是编）
     *   · `speed`      —— 24 字段里没有车速。编一个会让「运行中拒绝」误判，宁可不给。
     *   · `elecPercent` / `totalMileage` —— 蓝牙帧里没有。
     *   ⇒ 所以界面在纯蓝牙态下这几项显示 "--" 是**正确行为**，不是没取到。
     */
    private fun buildBrief(s: CarConditionStatus): String? {
        return try {
            val o = org.json.JSONObject()
            val locked = runCatching { BtJniUtils.isDoorLockLocked(s) }.getOrNull()
            val stalled = runCatching { BtJniUtils.isCarStalled(s) }.getOrNull()
            val acOn = runCatching { BtJniUtils.isACStateOn(s) }.getOrNull()

            if (locked != null) o.put("locked", locked)
            if (stalled != null) o.put("engine_on", !stalled)
            val gear = s.powerGear.toInt() and 0xFF
            if (gear in 1..9) o.put("power_gear", gear)
            if (acOn != null) o.put("air_con_on", acOn)

            // ★★★ 3.16.82（A）：尾门（后备箱）—— 官方 so 的 `doorRearDoor`，1=关 / 2=开。
            //   只认 1/2，其它值不写这个键（判不出就交给云端记忆窗，绝不硬猜）。
            val rearDoor = s.doorRearDoor.toInt() and 0xFF
            if (rearDoor == 1 || rearDoor == 2) o.put("trunk_open", rearDoor == 2)

            val pct = intArrayOf(
                s.doorWindowPercentLeftFront.toInt() and 0xFF,
                s.doorWindowPercentLeftRear.toInt() and 0xFF,
                s.doorWindowPercentRightFront.toInt() and 0xFF,
                s.doorWindowPercentRightRear.toInt() and 0xFF
            )
            if (pct.all { it in 0..100 }) {
                o.put("windows_known", 4)
                o.put("windows_open_n", pct.count { it > 0 })
                val arr = org.json.JSONArray()
                for (p in pct) arr.put(p == 0)
                o.put("windows", arr)
            }

            o.put("src", "ble")
            o.put("ble_at", lastCarConditionAt)
            o.toString()
        } catch (t: Throwable) {
            AppLog.add("[直连] ⚠ buildBrief 失败：${t.message}")
            null
        }
    }

    private fun ctrlOkText(echo: Int, doors: Int): String = when (echo) {
        0x05 -> "已解锁（门位=0x%02x）".format(doors)
        0x07 -> "已锁车（门位=0x%02x）".format(doors)
        else -> "车机已执行（回显=0x%02x 门位=0x%02x）".format(echo, doors)
    }

    /**
     * 响应类型码（0x24 控车回执 / 0x3D 车况）。用 `by lazy` 延迟到首次使用时才调 native ——
     * object 初始化时机早于 so 加载，直接 val 初始化会撞 UnsatisfiedLinkError。
     */
    private val CODE_CTRL: Int by lazy {
        try { BtJniUtils.getBtResponseCodeCtrlCmd().toInt() and 0xFF } catch (_: Throwable) { 0x24 }
    }

    private val CODE_CAR_CONDITION: Int by lazy {
        try { BtJniUtils.getBtResponseCodeCarConditionStatus().toInt() and 0xFF } catch (_: Throwable) { 0x3D }
    }

    /**
     * ★ 3.20.13 微动开关排查开关。
     * true  → 所有 notify 原始字节 + 未识别帧 + GATT 全表都进日志（排查期开着）
     * false → 只保留原有日志（正式使用关掉，省日志体积）
     */
    private val RAW_DUMP = true

    /**
     * 微动开关帧的响应类型。
     * ★ 静态分析 so 实证：`getBtResponseTypeMicroSwitch` @0x5c22c 直接 `mov w8,#0x25` 后返回，
     *   连接未就绪才返 0xFF。但 `BtJniUtils.java` **没声明**这个 native 方法（官方 App 也没调），
     *   所以这里写死 0x25，不去碰 native —— 免得为了一行排查日志引入 UnsatisfiedLinkError。
     */
    private val CODE_MICRO_SWITCH: Int = 0x25

    private fun hex(b: ByteArray): String =
        if (b.isEmpty()) "" else b.joinToString(" ") { "%02X".format(it) }

    // ══════════════════════════════════════════════════════════════════════
    // 写帧 / 轮询
    // ══════════════════════════════════════════════════════════════════════

    /** 写一帧（NO_RESPONSE，官方同款：ATT 0x52）。控车帧与查询帧共用。 */
    /**
     * @return ★ 3.16.85：**帧是否真的交给蓝牙栈写出去了**。
     *   原来返回 Unit，调用方无从判断"写失败"与"写成功但车机没回执"——
     *   而「不等回执」那条路（见 [sendCommandNoWait]）的判据恰恰只能是"帧发出去了没有"，
     *   所以这里必须如实回报。既有调用点忽略返回值，行为不变。
     */
    private fun writeFrame(fr: ByteArray, what: String): Boolean {
        val g = gatt
        val sc = sendChar
        if (g == null || sc == null) {
            AppLog.add("[直连] ⚠ $what 无法写出（链路/通道已失效）")
            return false
        }
        var ok = false
        try {
            sc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            sc.value = fr
            ok = g.writeCharacteristic(sc)
            AppLog.add("[直连] >> $what ${fr.size}B ${fr.joinToString("") { "%02x".format(it) }}${if (!ok) " ⚠write=false" else ""}")
        } catch (t: Throwable) {
            AppLog.add("[直连] ⚠ $what 写入异常：${t.message}")
            return false
        }
        // NO_RESPONSE 无回调驱动，固定 40ms 让蓝牙栈把包发出去（与主控同源）
        Thread.sleep(WRITE_STEP_MS)
        return ok
    }

    private fun startPoll(g: BluetoothGatt) {
        stopPoll()
        val job = object : Runnable {
            override fun run() {
                if (!enabled || gatt !== g) return
                try { g.readRemoteRssi() } catch (_: Throwable) {}
                handler.postDelayed(this, RSSI_POLL_MS)
            }
        }
        pollTask = job
        handler.postDelayed(job, 200L)
    }

    private fun stopPoll() {
        pollTask?.let { handler.removeCallbacks(it) }
        pollTask = null
    }

    private fun startAlive(g: BluetoothGatt) {
        stopAlive()
        val job = object : Runnable {
            override fun run() {
                if (!enabled || gatt !== g) return
                try {
                    val ch = nameChar
                    if (ch != null) g.readCharacteristic(ch) else g.discoverServices()
                } catch (_: Throwable) {}
                handler.postDelayed(this, ALIVE_POLL_MS)
            }
        }
        aliveTask = job
        handler.postDelayed(job, ALIVE_POLL_MS)
    }

    private fun stopAlive() {
        aliveTask?.let { handler.removeCallbacks(it) }
        aliveTask = null
    }

    private fun startCcrPoll() {
        stopCcrPoll()
        // ★★★ 3.16.75（用户 2026-10-21：「停掉每 10 秒的空查车况」）：
        //   证据（diag-20261021-204008）：常连 LIVE 态 6 分钟发 30+ 次 op=0x01，
        //   车机**全部只回 0x2b（通用应答）、0 次 0x3d（车况帧）**；而老路径
        //   从来不发查询帧、照样能拿到车况 ⇒ 秦L 车机**不答查询帧，只在状态变化时主动推 0x3d**。
        //   ⇒ 默认改为「纯被动收」，不再定期空发。保留 `ble.ccrPollMs` 一项可回退开关
        //   （填 >0 = 按该周期查；万一将来车机固件改口径能一键开回来）。
        //   保留仍有效的两处**单次**查询：认证通过后首查、控车完成刷新。
        val period = runCatching { AdvancedConfig.long("ble.ccrPollMs") }.getOrDefault(0L)
        if (period <= 0L) {
            AppLog.add("[直连] 车况改为「纯被动收」：不发 op=0x01 查询（车机不答，实测 30+ 次全回 0x2b、0 次 0x3d）")
            return
        }
        val job = object : Runnable {
            override fun run() {
                if (!enabled || phase != Phase.LIVE) return
                queryCarConditionNow("定时")
                handler.postDelayed(this, period)
            }
        }
        ccrPollTask = job
        handler.postDelayed(job, period)
        AppLog.add("[直连] 车况主动查询已开启：每 ${period}ms 一次（配置项 ble.ccrPollMs）")
    }

    private fun stopCcrPoll() {
        ccrPollTask?.let { handler.removeCallbacks(it) }
        ccrPollTask = null
    }
}
