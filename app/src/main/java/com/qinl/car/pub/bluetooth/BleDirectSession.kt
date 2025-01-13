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
 *   **只被动收车机主动推的 0x3D 帧**（★ 3.20.33 起：认证后首查 / 控车后三连查 / 失败后核对
 *   三处主动查询全部删除 —— 查询帧是原厂 so 密钥造的，塞进手表域会话里会让车机判会话异常）。
 *   解出 [CarConditionStatus] 后交给 [CarStateGate.recordBle] 落库
 *   —— 让门控一套判定同时吃云端与蓝牙。需要主动轮询时才由 `ble.ccrPollMs > 0` 打开。
 */
object BleDirectSession {

    private const val TAG = "BleDirectSession"

    /** 无效 RSSI 哨兵（与 GattProbe.INVALID_RSSI / BleScanService 同口径）。 */
    const val INVALID_RSSI = 100

    /**
     * ★★★ 3.20.33：车机**明确**作废会话 / 拒绝本条指令时抛的异常。
     *
     * 存在的意义只有一个：让上层分得清「车机明确说不干了」和「等到超时也没回」——
     * 前者必须补发（云端），后者按 3.20.25 定案不补发（解锁不复核）。
     * 3.20.33 之前两种情况都揉成 `Exception("控车回执超时…")`，只能靠字符串包含"超时"来猜，
     * 而"被拒"恰恰不在里面 ⇒ 解锁被拒后一声不响，用户只看到"发出了但车没开"。
     */
    class SessionRevokedException(msg: String) : Exception(msg)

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
     * ★★★ 3.20.23：**保活读的"回复超时"—— 判链路真断的唯一依据**。
     *
     * 语义：一次 ATT 读发出去（[attPendingAt] 记时刻），到这么多毫秒还**一个回调都没来**
     * ⇒ 这条链路在 ATT 层已经没有对端了，判死、重连。
     *
     * 取值 = 一个保活周期 + 2s 余量。按周期算而不是写死秒数：
     * [ALIVE_POLL_MS] 若将来调整，这个阈值跟着走，不会出现"周期比超时还长"的荒谬配置。
     *
     * ⚠ 为什么用"读没回"而不是"RSSI 没回"：`readRemoteRssi` 走 HCI，连接句柄还在就可能回
     *   SUCCESS，**不反映 ATT 断**（见本文件 :126 的注释自证）。ATT 读回调才是真探针。
     */
    private const val ALIVE_REPLY_TIMEOUT_MS = ALIVE_POLL_MS + 2_000L

    /** 存活检查节拍。比 [ALIVE_REPLY_TIMEOUT_MS] 短得多 ⇒ 判死延迟由超时决定，不由节拍决定。 */
    private const val LIVENESS_TICK_MS = 2_000L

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

    /**
     * ★★★ 3.20.33：会话被作废后**同连接重新认证**的最小间隔。
     *
     * 车机在会话异常时会把 `2A` 挑战连发几帧（diag-20261027-121629 里就有一次），
     * 不节流就会变成"收到 N 帧 → 打 N 轮认证帧"，把本来能救回来的会话彻底打散。
     * 3 秒 = 一轮完整手表域握手（唤醒→AppRnd→车随机数→认证帧，实测 0.9~1.5s）+ 余量。
     */
    private const val REAUTH_MIN_GAP_MS = 3_000L

    /**
     * ★★★ 3.20.33：连续重认证上限。超了说明**问题不在密钥域**（例如车机把这条连接判成
     * 未授权设备、或 keyNo 槽位被云端回收），继续在同一条 GATT 上打认证只会刷日志，
     * 该断开重连让车机把清理墙走完。
     */
    private const val REAUTH_MAX_STREAK = 5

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

    // ── ★★★ 3.20.23：链路存活判据（ATT 层，唯一）────────────────────────────
    //
    // 历史问题（用户 2026-10-26「解决断联根本问题」）：断没断**没有任何东西能发现** ——
    //   GATT 断开回调车机回收连接时常常不来；6s 一次读 2a00 的保活读**回调根本没实现**（哑包）；
    //   lastAliveAt 只有 RSSI（HCI 层）在刷，ATT 断了它也照样新鲜。
    // ⇒ 唯一真实的探针 = ATT 读的回调。下面三个字段就围绕它。

    /** 一次保活读已发出、等回调的时刻（0 = 没有在途读）。 */
    @Volatile private var attPendingAt: Long = 0L

    /** 最近一次 ATT 层"有回应"的时刻（读回调 / 通知帧）。仅供诊断读取，不参与业务判定。 */
    @Volatile var lastAttAt: Long = 0L
        private set

    /**
     * 本连接是否**已经收到过** ATT 读回调（`nameChar` 读得回来）。
     *
     * ★ 语义必须这么定，不能是"有可读特征就算探针 OK"：
     *   判死用的是"发出去了、超时没回"，一旦拿来判死就要求**探针本身被证明过会回**。
     *   如果这台车机从来不回 2a00 读（有些设备会拒答），拿它判死就是每 8 秒一次真·重连 ——
     *   那是把"自掐"换了个名字。所以：**没回过 = 不判死，只如实说明**。
     */
    @Volatile private var attProbeOk = false
    @Volatile private var attProbeWarned = false
    /** 保活任务是否至少跑过一轮 —— 没跑过就还不知道有没有探针，此时不下任何结论。 */
    @Volatile private var attProbeChecked = false

    /** 上一次 ATT 读回调的 status（只在变化时打日志）。 */
    @Volatile private var lastAttStatus = Int.MIN_VALUE

    // ── ★★★ 3.20.24：探针心跳（用户 2026-10-26「探针打印不能影响用户」）──────
    //
    // 3.20.23 的探针只在"首次确认"和"status 变化"时打日志 ⇒ 一整条连接只有 1 行。
    // 后果是无法区分「探针一直在读」「探针早就停了但 phase 仍 LIVE」「读一直被拒」——
    // 三种情况日志长得一模一样，而后者等于悄悄退回哑包状态。
    // 折中：按**次数**打心跳（不是按毫秒轮询），6 秒一次读 ⇒ 60 次 ≈ 6 分钟一行，
    // 一小时 10 行、一天 240 行，对日志体积和 CPU 都无感，也不涉及任何 UI。

    /** 每多少次成功回包打一条心跳。60 次 × 6s ≈ 6 分钟。 */
    private val ATT_HEARTBEAT_EVERY = 60
    @Volatile private var attOkCount = 0
    @Volatile private var attRejectCount = 0
    @Volatile private var attRttSumMs = 0L

    /**
     * ★★★ 3.20.24（用户 2026-10-26「蓝牙不等待返回，但是如果返回值就停掉云端」）：
     * 控车回执登记表 —— **只做旁证，永不阻塞任何调用方**。
     *
     * 键 = 回显码（0x05 解锁 / 0x07 锁车 / 0x09 熄火 / 0x0c 关窗），
     * 值 = 该码最后一次「结果=1」的时刻。
     *
     * 用法：自动控车照旧**不等回执**（等回执会拖慢体感，3.20.18 已定案 fire-and-forget）；
     * 但回执若在复核时刻之前自己回来了，复核就**据此停掉云端补发** ——
     * 车机已经明确回"执行成功"，没必要再让云端补一刀（13:27:12 实证：回执同秒到，
     * 0x3D 同秒显示四门已锁，云端 3 秒后仍说没锁 ⇒ 白补发一次）。
     */
    private val ackOkAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** 该回显码最近一次「结果=1」的毫秒时刻；没收到过返回 0。 */
    fun lastAckOkAt(cmd: Int): Long = ackOkAt[cmd] ?: 0L

    /**
     * 最近一次"本类自己 closeGatt()"的时刻。
     * 用来把 DISCONNECTED 回调分成**主动关闭**与**车机侧真断** —— 历史日志把两者混成一个
     * `✗ 断开` 计数（diag-20261026-065241：「9 次断开」里 7 次其实是我们自己关的）。
     */
    @Volatile private var localCloseAt: Long = 0L

    // ★ 3.20.16 纯核对：RSSI 读成功/失败计数（只打日志，不改任何行为）
    private val rssiHist = LinkedHashMap<String, Int>()
    private var rssiHistOk = 0
    private var rssiHistFail = 0
    private var rssiHistAt = 0L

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

    /** ★ 3.20.33：本轮认证的超时闹钟（重认证前必须摘掉，见 startAuth 尾部）。 */
    private var authTimeoutTask: Runnable? = null

    // ── 控车 ──
    @Volatile private var cmdDeferred: CompletableDeferred<Result<String>>? = null
    @Volatile private var expectEcho: Int = -1
    private val cmdBusy = AtomicBoolean(false)

    /**
     * 车控帧计数器（DATA 里的 counter，BE16，从 1 起，**会话内单调递增**；认证通过时归 1）。
     * 车端会拿它防重放 —— 同一条会话里重复用同一个 counter，车机会当成重放丢掉。
     */
    @Volatile private var ctrlCounter: Int = 1

    /**
     * ★★★ 3.20.33：**车机会话被作废的最近时刻**（0 或很久以前 = 会话健康）。
     *
     * diag-20261027-121629（PLATE_0003，DK 新钥匙）实证：
     *   12:08:08 握手通过 → 12:08:09 我方发原厂 so 的车况查询帧（密钥域不对）
     *   → 车机回 `2B D8 60`（拒绝）→ 12:08:16 **车机主动重发 `2A D6 …` 换 carRnd**
     *   （= 把这条会话作废）→ 12:08:56 用**已作废的密钥**发 0x05 解锁 → 车机解不开
     *   → `2B D8 60` → 车没开。
     *
     * 上层（自动解锁）要能看见这个事实：否则「蓝牙发出即成功」在会话已死时就是谎报。
     */
    @Volatile var lastSessionRevokedAt: Long = 0L
        private set

    /** 上一次同连接重认证的时刻（节流用）。 */
    @Volatile private var reauthAt: Long = 0L

    /** 本次连接内连续重认证次数（认证成功即清零；超限就断开重连）。 */
    @Volatile private var reauthStreak: Int = 0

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
        setPhase(Phase.IDLE)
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
        lastAttAt = 0L
        attPendingAt = 0L
        attProbeOk = false
        attProbeChecked = false
        localCloseAt = 0L
        lastConnectedAt = 0L
        lastDropAt = 0L
        setPhase(Phase.CONNECTING)
        AppLog.add("[直连] ▶ 启动（纯直连）｜车机=$m｜autoConnect=true｜信号走 readRemoteRssi")
        openGatt()
    }

    fun stop() {
        if (!enabled) return
        enabled = false
        setPhase(Phase.IDLE)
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
                // ★★★ 3.20.33：**控车成功后的 300/1500/3500ms 三连查删了**（同上：查询帧是原厂
                //   密钥造的，塞进手表域会话里只会让车机判会话异常，且车机从不答查询）。
                //   车况来源改为纯被动 0x3d + 云端；界面刷新走 markLocal 乐观更新 + WatchCloud.brief()。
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
                    setPhase(Phase.IDLE)
                    closeGatt()
                    scheduleReconnect()
                }
                // ★★★ 3.20.33：**失败后的 3500ms 核对查询也删了**。
                //   diag-20261027-121629 实证：查询帧由原厂 so 会话密钥构造，塞进手表域会话里
                //   车机解不开 ⇒ 判会话异常 ⇒ 重发 0x2a 换 carRnd 把会话作废（12:08:09 首查
                //   立即回 `2B D8 60`，12:08:16 车机换发新 AppRnd）。旧逻辑"失败就补查"等于
                //   **每次失败都亲手把会话打死**，下一次控车必然被拒。
                //   状态核对改走 `CarStateGate`（0x3D 被动推 + 云端 brief），不主动查。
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
        setPhase(Phase.CONNECTING)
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
        // ★★★ 3.20.23：**先记"这是我们自己关的"**，再去 disconnect/close。
        //   `close()` 之后系统照样会回调一次 `onConnectionStateChange(status=0/62)`，
        //   以前这一下被当成"车机断开"记账（9 条里有 7 条是这么来的）。
        //   只在真的有对象时才盖时间戳 —— 回调里再调一次本函数不该把时刻往后推。
        if (g != null) localCloseAt = System.currentTimeMillis()
        sendChar = null; recvChar = null; nameChar = null
        if (rssi != INVALID_RSSI) lastRssiBeforeDrop = rssi
        rssi = INVALID_RSSI
        attPendingAt = 0L
        attProbeOk = false
        attProbeChecked = false
        // ★ 3.20.24：心跳计数属于"这条连接"，换连接重新数。
        attOkCount = 0
        attRejectCount = 0
        attRttSumMs = 0L
        try { g?.disconnect() } catch (_: Throwable) {}
        try { g?.close() } catch (_: Throwable) {}
    }

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.20.23：状态机唯一入口 + 链路存活检查
    // ══════════════════════════════════════════════════════════════════════

    /**
     * **phase 的唯一写入口**（原来 14 处裸赋值，谁都能改，出了事没人说得清）。
     *
     * 它只做一件业务之外的事：**让重连调度的存在性与 phase 严格绑定**。
     *   · 进 LIVE ⇒ 立刻拆掉 reconnectFire。这是「225 次自掐」的根治点：
     *     认证通过之后再没有任何理由存在一个"1.5 秒后醒来检查连接"的闹钟；
     *   · 离开 LIVE ⇒ 保留/交由 [scheduleReconnect] 排队，本函数不越权。
     */
    private fun setPhase(p: Phase) {
        val old = phase
        if (old == p) return
        phase = p
        if (p == Phase.LIVE) {
            handler.removeCallbacks(reconnectFire)
            // 认证通过本身就是 ATT 通着的最强证据 ⇒ 存活计时从现在起算，不继承上一轮的旧值
            lastAttAt = System.currentTimeMillis()
            attPendingAt = 0L
            startLiveness()
        } else {
            stopLiveness()
        }
    }

    private var livenessTask: Runnable? = null

    private fun startLiveness() {
        stopLiveness()
        val job = object : Runnable {
            override fun run() {
                if (!enabled) return
                if (phase != Phase.LIVE) {
                    handler.postDelayed(this, LIVENESS_TICK_MS)
                    return
                }
                // 探针还没跑过一轮 ⇒ 还不知道有没有可读目标（2a00），此时不判死。
                if (!attProbeChecked) {
                    handler.postDelayed(this, LIVENESS_TICK_MS)
                    return
                }
                // 探针还没被证明过会回（或本连接没有可读目标）⇒ 只如实说明一次，**不判死**。
                //   拿一个从没回过的探针判死 = 每 8 秒一次真·重连，等于把"自掐"改名换姓。
                if (!attProbeOk) {
                    if (!attProbeWarned) {
                        attProbeWarned = true
                        AppLog.add("[直连] ⚠ 保活读尚未收到过回调 ⇒ 探针未证明可用，本次不拿它判死（断线仍靠系统回调）")
                    }
                    handler.postDelayed(this, LIVENESS_TICK_MS)
                    return
                }
                val pending = attPendingAt
                val now = System.currentTimeMillis()
                if (attProbeOk && pending > 0L && now - pending > ALIVE_REPLY_TIMEOUT_MS) {
                    AppLog.add(
                        "[直连] ⟲ 保活读 ${now - pending}ms 无任何回调（阈值 ${ALIVE_REPLY_TIMEOUT_MS}ms）" +
                            "⇒ ATT 层已无对端，判定链路真断 → 断开重连"
                    )
                    setPhase(Phase.WAIT_RETRY)
                    closeGatt()
                    scheduleReconnect()
                    return
                }
                handler.postDelayed(this, LIVENESS_TICK_MS)
            }
        }
        livenessTask = job
        handler.postDelayed(job, LIVENESS_TICK_MS)
    }

    private fun stopLiveness() {
        livenessTask?.let { handler.removeCallbacks(it) }
        livenessTask = null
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
        // ★★★ 3.20.23：LIVE 状态**不存在重连**这件事。
        //   原来这里 `if (!inFlight()) phase = Phase.WAIT_RETRY` 会把 LIVE 直接踩成 WAIT_RETRY
        //   （inFlight 不含 LIVE），是"活连接被自己的状态机判死"的第二条入口。
        if (phase == Phase.LIVE) return
        handler.removeCallbacks(reconnectFire)
        // ★ 3.16.77：让路期还没过 ⇒ 按剩余时间排队，别抢外部签名链路的连接
        val wait = pausedUntil - System.currentTimeMillis()
        if (wait > 0L) {
            if (!inFlight()) setPhase(Phase.WAIT_RETRY)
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
        if (!inFlight()) setPhase(Phase.WAIT_RETRY)
        handler.postDelayed(reconnectFire, delay)
    }

    private val reconnectFire: Runnable = object : Runnable {
        override fun run() {
            if (!enabled) return
            // ★★★ 3.20.23（用户 2026-10-26「解决断联根本问题」）—— **收工条件**。
            //
            //   历史（diag-20261026-065241，8.5 分钟）：`✓已连接` 266 次 / `认证通过` 229 次 /
            //   `旧连接对象已失效→清理后重建` **225** 次。也就是说每 2.1 秒就把一条**已经认证好的
            //   活连接**拆掉重建一次 —— 因为下面那个 `gatt != null && inFlight()` 判断里
            //   `inFlight()` 只认 CONNECTING/DISCOVERING/AUTHING，**LIVE 反而落进 else**，
            //   被当成"停在 WAIT_RETRY 的失效对象"。再加末尾无条件自续 ⇒ 定时器永不停止。
            //
            //   LIVE = 连接已建立且已认证，**它是终点，不是中间态**。到这里就必须收工。
            //   真断线由两条路重新排上：① 系统断开回调；② [livenessTask] 判 ATT 无回应。
            if (phase == Phase.LIVE) {
                AppLog.add("[直连] ✔ 重连定时器收工（phase=LIVE，已认证的活连接不再重建）")
                return
            }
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
                    setPhase(Phase.DISCOVERING)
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
                    val now0 = System.currentTimeMillis()
                    val held = if (lastConnectedAt > 0) (now0 - lastConnectedAt) / 1000 else -1L
                    // ★★★ 3.20.23：**这次断开是我们自己关的，还是车机/物理链路断的？**
                    //   `close()` 之后系统一定会回调一次（status=0 或 62），它不是"车机断开"。
                    //   历史上这一下被记成 `✗ 断开`（diag-20261026-065241 的「9 次」里有 7 次是这么来的，
                    //   全部紧跟在「旧连接对象已失效 → 清理后重建」或「建连 12000ms 判挂死」之后）。
                    //   1.5 秒窗口足够覆盖"同一轮 close 的回调"，又不会把之后的真断误吞。
                    val selfClosed = localCloseAt > 0L && now0 - localCloseAt <= 1_500L
                    stopPoll(); stopAlive(); stopCcrPoll(); stopLiveness()
                    attPendingAt = 0L
                    nameChar = null
                    lastDropAt = now0
                    if (rssi != INVALID_RSSI) lastRssiBeforeDrop = rssi
                    rssi = INVALID_RSSI
                    val wasLive = phase == Phase.LIVE
                    authOkInConn = false
                    setPhase(Phase.WAIT_RETRY)
                    // ★★★ 3.16.89（用户 2026-10-23「70 几它连接是稳定的，为什么也是失败」）——
                    //   断开后**必须清掉旧对象**。原来这里只置 WAIT_RETRY 不 close：
                    //     ① reconnectFire 每 tick 对这条已断的对象调 connect()，反复重置连接尝试；
                    //     ② 旧 GATT 客户端不释放，会和 BydBleSignClient 的新建连接抢同一台车机（status=133）。
                    //   清掉之后 reconnectFire 走"gatt == null → openGatt()"，是一次干净的 connectGatt，
                    //   autoConnect=true 才能真正交给控制器托管。
                    if (gatt === g) closeGatt()
                    // 真正的"连接失败次数"只在这里 +1（原来错记在 reconnectFire 的每次 tick 里，
                    //   300ms×3 就误报"连续重连失败 3 次"，把退避抬到 3s/10s/30s，等于自己封死重连）。
                    //   ★ 3.20.23：主动关闭不算失败 —— 否则"我们自己掐一次"会被记成一次连接失败，
                    //   退避阶梯被自己的重连动作顶到 3s/10s/30s（历史上就是这么把自己封死的）。
                    if (!wasLive && !selfClosed) reconnectFail++
                    if (selfClosed) {
                        AppLog.add(
                            "[直连] ⇢ 主动关闭（status=$status｜保持 ${held}s）" +
                                "—— 由本类 closeGatt() 触发，不计断开、不计重连失败"
                        )
                    } else {
                        AppLog.add("[直连] ✗ 断开（status=$status｜保持 ${held}s｜断开前RSSI=$lastRssiBeforeDrop｜" +
                            "${if (wasLive) "已认证掉线 → 重连后需重新认证" else "未认证掉线"}）")
                    }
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
            // ★★★ 3.20.23：**CCCD 写失败 = 这条链路现在就是废的，不许硬上认证。**
            //   铁证（diag-20261026-065241 06:45:52）：`CCCD 写入结果 status=133` 之后日志下一行就是
            //   `开始认证` → 写唤醒帧 → 1 秒后 `✗ 断开（status=8）`。133 = GATT_ERROR，
            //   说明 ATT 层已经不可用；在同一个 GATT 客户端上重试没有任何意义，只会白烧一次握手。
            //   正确动作：清掉对象、按退避重连一次干净的（和「服务被发现不了」同一条路）。
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLog.add("[直连] ✗ CCCD 写入失败 status=$status（ATT 不可用）→ 断开重连，不硬上认证")
                setPhase(Phase.WAIT_RETRY)
                closeGatt()
                scheduleReconnect()
                return
            }
            AppLog.add("[直连] ← CCCD 写入结果 status=$status → 开始认证")
            startAuth()
        }

        /**
         * ★★★ 3.20.23：**保活读的回调以前根本没实现** —— 6 秒一次读 2a00 是**哑包**，
         *   链路断没断全靠猜（`lastAliveAt` 只被 HCI 的 RSSI 刷）。
         *
         * 现在的语义很克制：**只要回调来了，就证明 ATT 层还有对端**（哪怕 status 是失败 ——
         * 车机拒绝"读设备名"是业务问题，不是链路断了）。真的断链时这个回调**根本不会来**，
         * [livenessTask] 就靠"发出去了、超时没回"判死。
         *
         * 两个重载都要接：API 33 起系统走 4 参数版，3 参数版仅作旧机型兜底。
         */
        @Deprecated("Deprecated in API 33 —— 新系统走下面带 value 的重载")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            onAttReply(status, "read3")
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) {
            onAttReply(status, "read4")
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
                // ★ 3.20.16 纯核对（零行为改动）：成功计数，10 秒汇总一行
                synchronized(rssiHist) { rssiHistOk++ }
            } else {
                rssi = INVALID_RSSI
                // ★ 3.20.16 纯核对：status / r 从此留痕（133 / 0x0C / r=127 是不同的病，
                //   全压成 INVALID_RSSI 就永远查不清"为什么读失败"）。只计数，不改任何行为。
                val key = if (status != BluetoothGatt.GATT_SUCCESS) "status=$status" else "r=$r"
                synchronized(rssiHist) {
                    rssiHist[key] = (rssiHist[key] ?: 0) + 1
                    rssiHistFail++
                    val now = System.currentTimeMillis()
                    if (rssiHistAt == 0L) rssiHistAt = now
                    if (now - rssiHistAt >= 10_000L) {
                        val top = rssiHist.entries.joinToString("｜") { "${it.key}×${it.value}" }
                        AppLog.add("[直连] RSSI读失败统计(10s)：成功${rssiHistOk}｜失败${rssiHistFail}｜$top")
                        rssiHist.clear(); rssiHistFail = 0; rssiHistOk = 0; rssiHistAt = now
                    }
                }
            }
        }
    }

    /**
     * ★★★ 3.20.23：ATT 读回调的统一处理 —— **这是本类唯一的"链路还活着"硬证据**。
     *
     * 为什么 status 失败也算活着：status 是"这次读这个特征被怎么答复"，失败（0x05 权限不足 /
     * 0x0C 不支持 / 133）说明**对端还在，ATT 事务完成了**；真正的断链是**连事务都发不出去**，
     * 回调根本不会来。判死交给 [ALIVE_REPLY_TIMEOUT_MS] 的"在途超时"。
     */
    private fun onAttReply(status: Int, kind: String) {
        val now = System.currentTimeMillis()
        val pending = attPendingAt           // 先取，下面要清 0
        attPendingAt = 0L
        lastAttAt = now
        // ★ 收到回调（无论 status）= 这台车机的保活读**被证明可用**，从此允许拿"读没回"判死。
        val firstProof = !attProbeOk
        attProbeOk = true
        if (firstProof) {
            AppLog.add("[直连] · ATT 保活读探针确认可用（status=$status）→ 之后断链由它判死")
        }
        // ★★★ 3.20.24 心跳：按次数打，不按时间轮询，避免拉高唤醒频率（用户要求"不能影响用户"）。
        if (status == BluetoothGatt.GATT_SUCCESS) {
            attOkCount++
            if (pending > 0L) attRttSumMs += (now - pending)
            if (attOkCount % ATT_HEARTBEAT_EVERY == 0) {
                val avg = if (attOkCount > 0) attRttSumMs / attOkCount else 0L
                val rej = if (attRejectCount > 0) "，其中被拒 $attRejectCount 次" else ""
                AppLog.add(
                    "[直连] · ATT 探针心跳：成功 $attOkCount 次$rej｜平均回包 ${avg}ms｜phase=$phase"
                )
            }
        } else {
            attRejectCount++
        }
        // 只在 status **变化**时打一行：保活读 6 秒一次，逐条打会把日志刷爆。
        if (status != lastAttStatus) {
            lastAttStatus = status
            AppLog.add(
                "[直连] · ATT 保活读回复 status=$status（$kind）→ " +
                    if (status == BluetoothGatt.GATT_SUCCESS) "链路正常" else "链路仍在（车机拒答这次读，不是断链）"
            )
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
        // ★ 3.20.33：**先取链路、再关闸门**。原顺序（CAS 之后再判 gatt/sendChar）在
        //   "gatt 恰好失效"时会把 authStarted 留在 true，之后任何重认证都被静默挡掉 ——
        //   现场表现就是"日志说重认证了，但一帧认证帧都没发"。
        val g = gatt ?: return
        val sc = sendChar ?: return
        if (!authStarted.compareAndSet(false, true)) return
        setPhase(Phase.AUTHING)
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
                    reauthStreak = 0   // ★ 3.20.33：重认证成功了，连败计数清零
                    lastAuthOkAt = System.currentTimeMillis()
                    ctrlCounter = 1   // 新会话 = 计数器归 1（车端按会话防重放，跨会话不能沿用旧值）
                    // ★★★ 3.20.23：走唯一入口 —— 它内部会 `removeCallbacks(reconnectFire)`。
                    //   这就是「225 次自掐」的根治点：认证一通过，那个 1.5 秒后醒来"检查连接"的
                    //   闹钟必须当场消失。原来这里是裸赋值，闹钟留着，1.5s 后醒来把活连接拆了重建，
                    //   拆完再认证成功、再留着闹钟 …… 8.5 分钟 225 轮。
                    setPhase(Phase.LIVE)
                    AppLog.add("[直连] ✓✓ 认证通过（$detail）→ 进入 LIVE：保持连接、复用连接控车、蓝牙取车况")
                    // ★ 官方在认证前一律关掉「已存在连接就重建」的分支；我们这里连接已建立，
                    //   认证通过后不再动链路 —— 后续控车直接写（这就是"连接后直接认证"）。
                    // ★★★ 3.20.33（用户 2026-10-27「为什么有车况查询？」）：**认证通过后首查删了**。
                    //   技证（diag-20261027-121629 / PLATE_0003，DK 新钥匙）：
                    //     12:08:08 手表域握手通过 → 12:08:09（500ms 后）发 op=0x01 查询
                    //     → 车机回 `2B D8 60`（拒绝）→ 12:08:16 **车机重发 AppRnd 挑战作废本会话**
                    //     → 12:08:56 用已作废的密钥发 0x05 解锁 → 车机解密失败回 `2B D8 60` → 车没开。
                    //   为什么它有害：查询帧是**原厂 so** 造的（createVehicleStatusInquiryFrame），
                    //   用的是 so 自己那套会话上下文；而这条连接是**手表域**握手的 —— 一条会话里塞两套
                    //   密钥，车机解不开就判会话异常。而它一分钱数据都换不来（车机从不答查询，只主动推 0x3d）。
                    //   ⇒ 纯副作用，删。定时轮询的退路仍在 [startCcrPoll]（`ble.ccrPollMs > 0` 才开）。
                    startCcrPoll()
                } else {
                    if (authFailStreak < 12) authFailStreak++
                    setPhase(Phase.WAIT_RETRY)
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
        // ★ 3.20.33：**必须先摘掉上一轮的定时器** —— 同连接重认证会再进一次 startAuth，
        //   旧的 15s 闹钟若不摘，会在新一轮认证跑到一半时醒来（它判的是 `authDeferred` 这个
        //   字段，而字段已经指向新一轮的 deferred）⇒ 把没超时的认证误判成超时、断链。
        authTimeoutTask?.let { handler.removeCallbacks(it) }
        val tt = Runnable {
            val dd = authDeferred
            if (dd != null && !dd.isCompleted && enabled) {
                AppLog.add("[直连] ✗ 认证超时 ${AUTH_TIMEOUT_MS}ms → 断开重连")
                try { sess.cancel() } catch (_: Throwable) {}
                if (!dd.isCompleted) dd.complete(false)
                if (authFailStreak < 12) authFailStreak++
                setPhase(Phase.WAIT_RETRY)
                closeGatt()
                scheduleReconnect()
            }
        }
        authTimeoutTask = tt
        handler.postDelayed(tt, AUTH_TIMEOUT_MS)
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

        // ★★★ 3.20.23：收到**合法**下行帧 = 车机在 ATT 上主动发了包 ⇒ 链路活着的另一个硬证据。
        //   和保活读回调一起刷，保活读就算被车机拒绝（回调 status 失败但来了）也不会误判。
        attPendingAt = 0L
        lastAttAt = System.currentTimeMillis()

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
                // ★★★ 3.20.33：这两个以前落进 `else -> 忽略`，正是"解锁发了车没开"的病根。
                CODE_CAR_RANDOM -> onCarRandomChallenge(pl)
                CODE_AUTH_RESULT -> onAuthResultLive(pl)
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

        // ★★★ 3.20.24：**先登记，再走原来的等待分支**。
        //   必须放在 `cmdDeferred ?: return` 之前 —— "不等回执"那条路（sendCommandNoWait）
        //   压根不挂 cmdDeferred，放后面就永远登记不到，而自动控车走的正是那条路。
        //   这里只写一个时间戳，不 await、不加锁等待、不进任何主链 ⇒ 对体感零影响。
        if (result == 1 && echo in 0x01..0x3F) {
            ackOkAt[echo] = System.currentTimeMillis()
        }

        // ★ 3.16.89：控车回执同样是「链路活着且已认证」的证据 —— 与车况帧同一条纠正规则。
        if (authOkInConn && phase != Phase.LIVE) {
            val was = phase
            setPhase(Phase.LIVE)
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

    // ══════════════════════════════════════════════════════════════════════
    // 会话被作废的识别与自愈（★ 3.20.33）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * ★★★ 3.20.33：**车机在会话中途主动重发随机数挑战**（`2A D6 <carRnd8> …`）。
     *
     * ## 为什么它就是"会话作废"的信号
     *   `2A` 是同一条明文帧族里「随机数交换应答」的类型码（`getBtResponseCodeExchangeRandom`）。
     *   正常流程里它只出现在**我方刚发过 AppRnd 之后**（认证握手期间）。
     *   diag-20261027-121629（PLATE_0003，12:08:16）里我方**根本没发 AppRnd**，车机自己发了一条
     *   `2A D6 01 85 60 9B 1D 57 68 D6 ED`（carRnd 从 `D063F9F3…` 换成了 `85609B1D…`）——
     *   这是车机判「当前会话不可信」后**单方面重开协商**，等价于把旧会话的派生密钥全部作废。
     *   而旧逻辑把它当成无关帧丢掉（`else -> 忽略`），于是后面每一帧都拿废密钥加密
     *   ⇒ 车机解不开 ⇒ 回 `2B D8 60` ⇒ 用户看到"解锁发出了，车没开"。
     *
     * ## 处置
     *   ① 正在等回执的控车**立刻判失败**（原因写"会话已作废"，绝不许算成"超时"）；
     *   ② 打 [lastSessionRevokedAt] 给上层看（自动解锁据此决定要不要云端补发）；
     *   ③ 同连接重新认证（GATT 是好的，坏的只是密钥域），见 [tryReauth]。
     */
    private fun onCarRandomChallenge(pl: ByteArray) {
        val car = if (pl.size >= 11) pl.copyOfRange(3, 11) else null
        AppLog.add(
            "[直连] ⚠⚠ 车机主动重发随机数挑战 type=0x%02x carRnd=%s（%dB）→ 判定本条会话已作废".format(
                CODE_CAR_RANDOM,
                car?.joinToString("") { "%02x".format(it) } ?: "?",
                pl.size
            )
        )
        onSessionRevoked("车机重发随机数挑战（换 carRnd）")
    }

    /**
     * ★★★ 3.20.33：LIVE 期间收到 **认证结果帧**（`2B D8 xx`）。
     *   xx=1  → 认证通过（正常握手期才会出现，LIVE 期再来一次就当噪音，只记一行）；
     *   xx=60 → **明确拒绝**（3.16.1 铁证：手表域钥匙用原厂 so 造的帧必回 60）。
     *           在 LIVE 期出现，只可能是车机重新评估了本会话 ⇒ 会话废了。
     *
     * ⚠ 这条以前也落进 `else -> 忽略`：diag-20261027-121629 里 12:08:09 / 12:08:56
     *   两次 `2B D8 60` 全被静默丢掉，日志里连一行"被拒"都没有，才有"发出了就是成功"的错觉。
     */
    private fun onAuthResultLive(pl: ByteArray) {
        val r = try { BtJniUtils.parseAuthResultFrame(pl) and 0xFF } catch (_: Throwable) { -1 }
        if (r == 1) {
            AppLog.add("[直连] ← 认证结果帧=1（LIVE 期重复出现，忽略）${hex(pl)}")
            return
        }
        AppLog.add("[直连] ✗✗ 车机拒绝本会话：认证结果帧=%d（0x%02x）%s".format(r, r and 0xFF, hex(pl)))
        onSessionRevoked("车机拒绝会话（认证结果=$r）")
    }

    /**
     * ★★★ 3.20.33：会话作废的统一处置（两条识别路径共用，只有这一份实现）。
     *
     * 顺序很重要：**先让等着的人拿到真相，再去修链路**。
     * 否则 `sendCommand` 会一直傻等到 8 秒超时，把"车机明确拒绝"降级成"车机没应答"，
     * 上层就分不清"该补发"和"该等等看"。
     */
    private fun onSessionRevoked(why: String) {
        lastSessionRevokedAt = System.currentTimeMillis()

        val d = cmdDeferred
        if (d != null && !d.isCompleted) {
            AppLog.add("[直连]   本条控车判定为**未执行**（不是超时）：$why")
            d.complete(Result.failure(SessionRevokedException("车机会话已被作废（$why），本条指令未执行")))
        }

        // 认证中/未运行不收这条 —— 认证期有自己的失败处理，别在这里插一脚
        if (!enabled || phase != Phase.LIVE) return
        tryReauth(why)
    }

    /**
     * ★★★ 3.20.33：**同连接重新认证**（不断链、不重建 GATT）。
     *
     * 为什么不是"断开重连"：车机主动换了 carRnd 说明它还愿意谈，只是旧密钥不认了；
     * 重建 GATT 要多花 1.5~3 秒，还容易撞上车机对未认证连接的清理墙。
     *
     * 三道闸：
     *   · [REAUTH_MIN_GAP_MS] 节流 —— 车机连发几帧 `2A` 时别打成一串认证风暴；
     *   · [REAUTH_MAX_STREAK] 上限 —— 连续 N 次重认证仍被作废 ⇒ 问题不在密钥域，断链重来；
     *   · 认证成功即清零（见 `startAuth` 的 ok 分支）。
     */
    private fun tryReauth(why: String) {
        val now = System.currentTimeMillis()
        val since = now - reauthAt
        if (since in 0 until REAUTH_MIN_GAP_MS) {
            AppLog.add("[直连]   重认证节流中（距上次 ${since}ms < ${REAUTH_MIN_GAP_MS}ms）→ 本次只记不下发")
            return
        }
        if (reauthStreak >= REAUTH_MAX_STREAK) {
            AppLog.add("[直连] ✗ 连续重认证 $reauthStreak 次仍被作废 → 判链路不可用，断开重连")
            reauthStreak = 0
            setPhase(Phase.WAIT_RETRY)
            closeGatt()
            scheduleReconnect()
            return
        }
        if (gatt == null || sendChar == null) {
            AppLog.add("[直连] ⚠ 会话作废但链路对象已失效 → 断开重连")
            setPhase(Phase.WAIT_RETRY)
            closeGatt()
            scheduleReconnect()
            return
        }
        reauthAt = now
        reauthStreak++
        AppLog.add("[直连] ⟳ 同连接重新认证（第 $reauthStreak 次，原因：$why）")
        // 放掉认证闸门 —— 否则 startAuth 的 compareAndSet 直接 return，看着"重认证了"其实什么都没发
        authStarted.set(false)
        try { authSession?.cancel() } catch (_: Throwable) {}
        // ⚠ 本条调用栈来自 notify 回调线程：挂到 handler 上再跑认证，别在 BLE 回调里走长流程
        handler.post {
            // 只判"还该不该跑"：phase 这时仍是 LIVE（作废只废密钥、不废链路），
            // 若中途已断开/停止，startAuth 自己会因为 gatt 为空而安全返回。
            if (enabled) startAuth()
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
            setPhase(Phase.LIVE)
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
        // ★★★ 3.20.22（用户 2026-10-25）：**拉门自动上电**的实时判据 —— 0x3D 帧里
        //   左前门 关(1)→开(2) 这个沿就是「用户拉车门」。未布防时这里一行就 return，零开销；
        //   布防中命中则按用户选的指令（0x02 上电 / 开空调）走 CarActionRunner。
        //   异常绝不能影响车况解析主流程，所以整段吞掉。
        try {
            com.qinl.car.pub.DoorStartWatcher.onCondition(appCtx, st, now)
        } catch (t: Throwable) {
            AppLog.add("[直连] ⚠ 拉门上电判据异常：${t.message}")
        }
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
     * ★★★ 3.20.33：随机数交换应答 / 车机主动重发挑战（`2A D6 <carRnd8> …`）。
     * 兜底值 0x2A 来自 diag-20261027-121629 的车机实帧。
     */
    private val CODE_CAR_RANDOM: Int by lazy {
        try { BtJniUtils.getBtResponseCodeExchangeRandom().toInt() and 0xFF } catch (_: Throwable) { 0x2A }
    }

    /**
     * ★★★ 3.20.33：认证结果帧（`2B D8 xx`，xx=1 通过 / 60 拒绝）。
     * 兜底值 0x2B 同上。LIVE 期出现非 1 ⇒ 车机重新评估后拒了本会话。
     */
    private val CODE_AUTH_RESULT: Int by lazy {
        try { BtJniUtils.getBtResponseCodeNewBtKeyAuth().toInt() and 0xFF } catch (_: Throwable) { 0x2B }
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
                val ch = nameChar
                if (ch == null) {
                    // 还没有可读目标（服务表未就绪）⇒ 本周期**不算探针**，也不去 discovery：
                    // 原来这里退化成 `discoverServices()`，在 LIVE 期间会一轮轮重拉服务表，
                    // 每次都是一串 ATT 事务（3.20.23 去掉，它只制造干扰、不产生存活证据）。
                    attProbeOk = false
                } else {
                    // ⚠ 这里**不能**把 attProbeOk 置 true：探针"能发"不等于"会回"。
                    //   只有 [onAttReply] 真的收到过回调，才算这台车机的保活读可用。
                    attProbeWarned = false
                    // 只在"没有在途读"时才起算 —— 上一次还没回就保持旧时刻，让它自然超时。
                    //   如果每轮都刷新成新时刻，6s 周期 < 8s 超时 ⇒ 永远等不到判死（测了个寂寞）。
                    if (attPendingAt == 0L) attPendingAt = System.currentTimeMillis()
                    try {
                        g.readCharacteristic(ch)
                    } catch (_: Throwable) {
                        // 抛异常也照样保留在途标记：栈里排不进去本身就是"这条链路做不成 ATT 事务"的证据
                    }
                }
                attProbeChecked = true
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
