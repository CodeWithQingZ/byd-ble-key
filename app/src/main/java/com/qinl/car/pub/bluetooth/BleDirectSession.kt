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
import com.qinl.car.pub.SimHooks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * 以前的模型是「**一次性会话**」：每次控车 → 新建 GATT → 发现服务 → 开 notify →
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
 * ## 连接参数：autoConnect = false（3.21.20 起与官方一致）
 *
 *   官方 `connectGatt(ctx, false, cb, 2)`（`BydBle`）用的是 autoConnect=false。
 *
 *   ★★★ 3.21.20（用户 2026-11-04「官方能连我们连不上」）—— **这里曾经是 true，是全局性错误**。
 *   旧论据是「autoConnect=false 时车不在范围会挂 30 秒超时，拿不到 RSSI，走近解锁失效」，
 *   但那条论据在本工程里根本不成立：靠近判定吃的是**广播扫描的 RSSI**（`源=广播`），
 *   不是 `readRemoteRssi`。为了一个用不到的能力，付出了致命的代价 ——
 *
 *   现场三份诊断（2026-11-04 19:25 / 19:33 / 19:37）：
 *   · 车机用 **RPA 隐私地址**，10~20 秒换一次脸，`diag-192541` 63 分钟里换了 **164 次**；
 *   · autoConnect=true 把地址交进控制器白名单，靠"这个地址再次出现"触发连接
 *     ⇒ 白名单里那条**永远过期**，164 次变更、**0 次连接**；
 *   · 广播扫描不需要地址匹配 ⇒ 日志永远是「采样一直有、连接永远建不起来」。
 *
 *   autoConnect=false = 用**此刻的地址**发 LE_Create_Connection，1~2 秒必有结果
 *   （status=0 或 133）⇒ 速度快、可观测、可重试。踩过的三个坑与现在的对策：
 *     ① 车不在范围时反复连 → 由「扫描命中才连」+ [CAR_SEEN_FRESH_MS] 判定控住；
 *     ② RPA 换脸 → 每次都按最新地址重建，不再依赖白名单；
 *     ③ 死对象永不清理（3.20.80 铁律的代价）→ [closeGatt] 连 hangTask 一起撤，
 *        [rebuildClient] 是唯一重建出口，每次重建都干净。
 *
 *   ⚠ 连上之后的 UUID / 服务发现 / CCCD / 帧时序 / 判据 **与官方逐字一致**（官方也不请求 MTU）。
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
        DISCOVERING,    // 服务发现（3.20.43 起不再协商 MTU）
        AUTHING,        // 认证中
        LIVE,           // ★ 已认证、可直发控车帧
        WAIT_RETRY      // 断线等待重连
    }

    /**
     * 连接态 RSSI 轮询间隔 —— **3.22.12 起默认 1200ms，范围 500~3000**。
     *
     * ★★★ 3.22.12（用户 2026-11-11「把采样时间默认强制改到 1200ms，开放 500~3000。采样不是越低越好」）：
     *   500ms 太密。`readRemoteRssi` 走 HCI，每次都要占一次射频时隙；而车机在弱信号下
     *   一个连接事件本来就要几百毫秒才回得来 —— 500ms 一读等于是「上一次还没回、下一次又发」，
     *   拿到的多半是同一个连接事件里的重复值（或干脆被栈丢弃），**点变多但信息量没变**，
     *   反而挤占 ATT 时隙、拖慢认证（A 包 -87 那次 32 秒认证不成功，一半时间是这么挤掉的）。
     *   1200ms 让每个点都是「新的一次连接事件」，点少了但每个点都是真的。
     *
     *   上限 3000ms：5s 曲率窗仍有 1~2 点，快速走近也留得住；再大会让曲率/坡度判据降级。
     *   下限 500ms：比蓝牙栈 connInterval（30~50ms）大一个量级，再密就是白唤醒。
     *
     *   每轮现读 ⇒ 设置页改完**下一次轮询**就生效，不用重启。
     *
     * ⚠ 为什么不叫「扫描频率」：已绑定车机后广播扫描早已整条停掉（见 BleScanService 主循环），
     *   本值调的是 `readRemoteRssi`（HCI 层，不占系统 5 次/30s 的 startScan 配额）。
     */
    private val RSSI_POLL_MS: Long
        get() = try {
            com.qinl.car.pub.AdvancedConfig.int("scan.rssiPollMs").toLong().coerceIn(500L, 3000L)
        } catch (_: Throwable) {
            1200L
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

    /**
     * ★★★ 3.24.69：**空闲兜底保活**（用户 2026-11-21「为什么他认证了还能被踢掉？」）。
     *
     * ## 病根（蓝牙断联-20261120-230041 硬证据）
     *   这台车机认证通过后有 **~10 秒空闲墙**：10 秒内没收到手机任何一帧 ATT 事务，
     *   它自己**停发空包** ⇒ 手机侧控制器报 supervision timeout ⇒ `✗ 断开（status=8）`。
     *   而 3.16.75「纯被动收」把 `ble.ccrPollMs` 默认设 0，认证后我方一帧业务帧都不发，
     *   只剩 6 秒一次的 2a00 读；这台车机的 2a00 时灵时不灵（自定义认证不走 BLE 配对，
     *   ATT 层是未加密的，多数车机对未加密的 2a00 读直接丢弃、连 error 都不回）。
     *   ⇒ 读不回 = 车机 10 秒真空 = 必断。
     *
     *   包里 5 次断链是同一个节拍（全是认证通过后 11s、全都没有保活读回调）：
     *     21:04:43→21:04:51｜21:04:57→21:05:05｜21:05:32→21:05:40｜
     *     21:05:46→21:05:54｜21:06:00→21:06:08
     *   对照组（活下来的）：
     *     21:06:14 认证、21:06:17 探针 status=0 → 活 150s；
     *     21:11:37 认证、21:11:40 探针 status=0 → 活 108s。
     *
     * ## 口径
     *   距「上一次链路证据」≥ [IDLE_KEEPALIVE_MS] 时补一帧 op=0x01 车况查询
     *   （车机必回 0x2b 通用应答，**有回执就等于链路活**，比读 2a00 可靠）。
     *   · 证据 = [lastAttAt]（收到下行帧 / ATT 读回调）与 [lastIdleKaAt]（本兜底上次发帧）取大者；
     *   · 探针正常时 6s 一读会不断刷新 [lastAttAt] ⇒ 永远到不了 7.5s ⇒ **一帧都不多发**，
     *     不破坏 3.16.75 的省电定案；
     *   · 车机主动推帧 / 有控车回执 ⇒ 同样刷新 ⇒ 不发；
     *   · 真死链（查询也没回执）⇒ 每 7.5s 一帧，由 [ALIVE_REPLY_TIMEOUT_MS] 在途超时判死，
     *     下条连接重新计。
     */
    private const val IDLE_KEEPALIVE_MS = 7_500L

    /** 空闲兜底保活的检查节拍。2s 粒度 ⇒ 最晚 9.5s 前必有一帧，压在 10s 墙之内。 */
    private const val IDLE_KEEPALIVE_TICK_MS = 2_000L

    /** 存活检查节拍。比 [ALIVE_REPLY_TIMEOUT_MS] 短得多 ⇒ 判死延迟由超时决定，不由节拍决定。 */
    private const val LIVENESS_TICK_MS = 2_000L

    /**
     * 断线后快速重连。
     * ★★★ 3.21.20：**300ms → 1200ms**。autoConnect=false 是主动连接，一次往返
     * （发请求 → 车机在下一个 advertising event 应答）实测 1~2 秒；300ms 一轮等于
     * 上一次还没出结果就又拆一次，正是 3.16.89 那个"自己把自己踢死"的节拍。
     */
    private const val RECONNECT_FAST_MS = 1_200L

    /** 连续失败后的慢速重连（车真的不在范围，别疯刷）。 */
    private const val RECONNECT_SLOW_MS = 3_000L

    /** 连续失败多少次后转慢速。 */
    private const val RECONNECT_SLOW_AFTER = 3

    /**
     * ★★★ 3.20.84：**服务发现连续失败多少轮（跨连接计数）后判客户端失效 → 销毁重建**。
     *
     * 3.20.80 的铁律是「连不上不销毁」，但那条铁律防的是"车不在范围时重建 ⇒ 白名单被删"。
     * 服务发现失败不是"车不在"——车明明连上了（STATE_CONNECTED 都进了），是**这个客户端
     * 对象本身的 ATT 通道废了**（服务缓存过期 / clientIf 状态脏，133 同族）。这种对象
     * 交给托管自愈只会无限循环：连上 → 发现失败 ×3 → 断开 → 300ms → 又连上 → 又失败…
     * reconnectFail 每轮被 STATE_CONNECTED 清零、断开又是 selfClosed 不计数 ⇒
     * 退避永远起不来，LIVE 永远进不去，isLive() 恒 false —— 偶发一次失败被锁死成永久。
     *
     * 阈值 2：第 1 轮按偶发处理（[detachKeepAlive] 交给托管，成本低）；连续第 2 轮还失败
     * 就说明不是偶发，是对象废了 —— 走 [detachKeepAlive] 的 KDoc 里早就承诺、却一直没人
     * 实现的那条路：[closeGatt] + [openGatt] 重建干净客户端。重建只删"这个已废的客户端"，
     * 不碰"车不在范围要保登记"的场景（那种场景根本进不了 STATE_CONNECTED）。
     */
    private const val DISCO_FAIL_REBUILD_AFTER = 2

    /**
     * ★★★ 3.20.85（③）：**已连上后多久还没进 LIVE 就强制重建**（看门狗）。
     *
     * 3.20.84 治的是「服务发现**有回调**且报失败」这一族 —— 那条路有 [onDiscoveryDeadEnd] 出口。
     * 但现场（2026-11-01 夜，21:59 前后 5 秒连上 14 次）还有另一半死法：**连上之后回调根本不来**
     * —— discoverServices 发出去石沉大海、或服务表拉到了认证帧写不动 —— phase 冻在
     * DISCOVERING/AUTHING，没有任何失败回调，3.20.84 的出口一个都触发不了；
     * 12s 的 [CONNECT_HANG_MS] 又只管 CONNECTING（连上后它自己就退位了）⇒
     * 「已连接却永远进不了 LIVE → isLive() 恒 false → 发送门拒发」的锁死原样存在。
     *
     * 取值 5s（用户定的 4~6s 中值）：正常链路 = 服务发现（HIGH 优先级下 ~0.3s）+ 认证握手
     * （实测 0.9~1.5s）≈ 1.5~3s 收口，5s 有近一倍余量；到点还不在 LIVE，说明这条链路已经卡死，
     * 等下去也不会变好 —— [closeGatt] + [scheduleReconnect] 重建干净客户端
     * （与 [onDiscoveryDeadEnd] 第 2 轮起同一条出口）。误杀代价有限：重建最坏多花一轮建连；
     * 不建狗的代价是整夜锁死。退避由 [preLiveStreak] 并入 [scheduleReconnect] 同一条阶梯。
     *
     * ⚠ 只在「**车机连上了**」的前提下动手（phase ∈ DISCOVERING/AUTHING 且 gatt != null）——
     *   3.20.80「连不上不销毁」的铁律原样保留：CONNECTING 挂死仍归 [CONNECT_HANG_MS] 管
     *   （那条管的是 autoConnect 白名单等车，销毁反而丢登记）。
     */
    private const val LIVE_WATCHDOG_MS = 5_000L

    /* ★★★ 3.21.30：**认证期专用看门狗**。
       5 秒是给「发现服务 + 认证」整段用的。但认证本身在 BleAuthSession 里已经按帧计时
       （STEP_FAST 900ms / STEP_SLOW 1600ms），这里只需要兜「连会话都没跑起来」的极端情况。
       留 2.5 秒：正常一轮认证 0.9~2.0 秒，够用；卡住时比原来早 2.5 秒放手。 */
    private const val AUTH_WATCHDOG_MS = 2_500L

    /* ★★★ 3.21.30：**认证失败后在同一 GATT 上重跑的次数**（对应原厂 `proceeding with connection anyway`）。
       以前认证一失败就 `detachKeepAlive()` + `scheduleReconnect()` —— 重建客户端要 3~8 秒，
       弱信号下连续 4 轮就是 40 秒。认证失败 ≈ 车机这次没听见或没认，链路对象本身是好的，
       同一条连接上重跑整套（1~2 秒）比换客户端划算得多。
       给 2 次：第 1 次针对「偶发丢帧」，第 2 次针对「车机刚好在清理旧会话」；
       两次都不行说明链路真废了，再走销毁重建。 */
    private const val AUTH_SAME_LINK_MAX = 2

    /* ★★★ 3.22.12（用户 2026-11-11「第一次靠近第一个信号就在解锁线上方」）：
       **同连接重跑额度用完后，不要销毁——改为「静默保持 + 定时重试」。**

       病因（diag-20261111-085123 / PLATE_0011 实证）：
         08:37:41 已连上、-87 下正常出 RSSI（-87/-89/-88/-89/-86）；
         08:37:46 认证失败 2 次 → 销毁 → 08:37:47~51 采样断 5 秒；
         08:38:04 认证连续失败 6 次 → 退避 30 秒 → 采样断到 08:38:10；
         人在这 26 秒里从 -87 走到 -61 ⇒ 恢复后第一个点直接落在解锁线上方。

       关键事实：`readRemoteRssi` 走 HCI、**不需要认证**。链路一旦 connected，
       采样就成立（日志那 5 个点就是证明）。认证失败只说明车机 MCU 没处理这一轮，
       不说明链路死。销毁重建 = 把正在工作的采样器一起扔掉。

       所以：额度用完后先进「静默保持」——不销毁、不停采样、不发认证帧，
       每 5 秒重试一次认证，最多 6 轮（30 秒，够人从 20 米外走到车门）。
       期间车机若真踢（status=8/19），由断开回调正常接管，不会无限挂着。 */
    private const val AUTH_HOLD_RETRY_MS = 5_000L
    private const val AUTH_HOLD_MAX_ROUNDS = 6

    /**
     * ★ 3.16.89：**连接活动期**（已发出 connectGatt / 发现服务 / 认证中）的复查间隔。
     *   这段时间内只轮询状态，**不发任何连接请求** —— 让 autoConnect 托管的连接有机会走完。
     *   比 [RECONNECT_FAST_MS]=300ms 长，避免空转耗电；比 [CONNECT_HANG_MS]=12s 短，挂死能及时重建。
     */
    private const val RECONNECT_WAIT_MS = 1_500L

    /**
     * ★★★ 3.20.81：`connectGatt()` 返回 null 之后的**空窗重试间隔**。
     *
     * 这时我们**连对象都没有**，1.5s 一轮的 [RECONNECT_WAIT_MS] 没有意义 —— 槽位没腾出来之前
     * 发多少次都是 null，只会把适配器戳得更忙（GATT_MAX_CLIENTS 就是这么堆出来的）。
     * 5s 是"等别人释放槽位"的量级：系统侧清理僵尸客户端通常是秒级到十几秒。
     */
    private const val NULL_RETRY_MS = 5_000L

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

    /**
     * 建连挂死判定：发出 connectGatt 后这么久没有任何状态回调 ⇒ 客户端已废，重建。
     *
     * ★★★ 3.21.20：**12s → 5s**。autoConnect=false 的主动连接必有结果：车在范围
     * 1~2 秒就 status=0，不在范围/被拒 1~3 秒就 133。5 秒已经给了近两倍余量；
     * 再长就等于让"到车边按了门把手"多等 7 秒。
     *
     * ★★★ 3.24.39（用户 2026-11-19「**假如车辆 15 秒或者 30 秒广播一次，在没有广播的这个
     *   时间直连是连接不上的吗？…… 那不是 18 秒就够了吗**」，diag-20261119-074305）：
     *   **5 秒是错的，而且会自己把自己锁死。**
     *
     *   机理：`connectGatt(autoConnect=false)` 发出去后，控制器进入 initiating 态，
     *   **必须等车机下一次可连接广播事件**才能发 CONNECT_IND 完成握手。车机待机广播
     *   15 秒一帧 ⇒ 我们需要在 initiating 态里等最多 ~15 秒。而这里 5 秒就判"挂死"，
     *   走 [rebuildClient] → `closeGatt()` + 新建 connectGatt —— 等于**每 5 秒把
     *   一次正在进行的握手掐掉重来**，永远撞不到那个广播事件上（现场：1460 次重建 /
     *   0 次成功，最后那次连上是车机切进 2.4Hz 活跃广播之后）。
     *
     *   取 32 秒 = 车机最慢待机广播 15s × 2 + 余量。依据：
     *     · 待机广播实测 15s/帧（`mfr={}` 模式，vivo 887 现场），30s/帧的车机也存在；
     *     · Android 蓝牙栈自己的 BTA_GATTC_CONN_TIMEOUT 是 30s，32s 让我们**永远晚于**
     *       系统先给出 133 —— 挂死判据只在系统真的不吭声时才生效，不与正常超时抢跑；
     *     · 代价只有一个：车真的不在范围时，一次白等从 5s 变成 ~30s。而主动连接
     *       **在范围内随时会成功**（请求一直挂着），所以这不是"晚连上"，是"更早连上"。
     *   ⚠ 别再往回调小：小于车机广播间隔的任何值都会重新变成"自己掐自己"。
     */
    private const val CONNECT_HANG_MS = 32_000L

    /**
     * ★★★ 3.24.39（用户 2026-11-19「**运动判定停止 1 分钟后，不建立直连和扫描**」）：
     * **静止闸** —— 运动判据报「已静止 ≥ 60 秒」时，主动建连整个停手。
     *
     * 目的：夜里手机搁在床头/桌上不动、车在楼下几十米外，每一次盲连都是
     * [CONNECT_HANG_MS]=32 秒的控制器 initiating；整夜约 1000 次 ≈ 8 小时射频，
     * 是这份代码里最大的一笔「静止耗电」。人不动、车不在手边 ⇒ 没有任何理由建连。
     *
     * 豁免（任何一条成立都照常连）：
     *  · 运动判据不可用（[com.qinl.car.pub.MotionGate.stillMs] = -1：没有传感器，
     *    或本次进程还没收到过任何运动事件）⇒ 完全退回原行为（用户原话「没有运动
     *    判定的手机按正常来」）；
     *  · 亮屏 —— 人在看手机，可能马上点控车；
     *  · [STILL_CAR_FRESH_MS] 内扫到过本车帧 —— 车就在旁边，人坐着不动也照样连；
     *  · [nudgeReconnect] / [warmUpForLockChain] 开的放行窗（发指令、锁车链预热）。
     */
    private const val STILL_BLOCK_MS = 60_000L

    /** 静止闸的「车在旁边」保护窗：这段时间内扫到过本车 ⇒ 不拦（见 [STILL_BLOCK_MS]）。 */
    private const val STILL_CAR_FRESH_MS = 30_000L

    /** 用户/外部显式催连后的放行窗（发指令、锁车链预热、运动唤醒、亮屏）。 */
    private const val STILL_BYPASS_MS = 120_000L

    /**
     * ★★★ 3.21.20：**「车还在射频范围」的有效期**。
     *
     * 主动连接（autoConnect=false）失败后要不要立刻重建，取决于车到底在不在：
     *   · 最近 [CAR_SEEN_FRESH_MS] 内扫到过本车 ⇒ 车就在手边，重建（大概率是死对象/133）；
     *   · 没扫到 ⇒ 车不在范围，安静等下一帧广播，不烧电。
     *
     * 取 60s：现场实测车机 RPA 换脸间隔 10~20 秒，广播帧率 1~2Hz，
     * 一分钟内没有任何一帧 = 人车确实不在一处（或扫描被系统限制）。
     */
    private const val CAR_SEEN_FRESH_MS = 60_000L

    /* ★★★ 3.21.31：**纯直连模式下的盲连间隔阶梯**。
     *
     * 现场（diag-20261105-193840 / PLATE_0016 / 3.21.29）：
     *   19:23:15 走远断开 → 19:23:45 起「车不在射频范围（60s 内无广播）→ 不重建」，
     *   一直挂到 19:37:27「外部信号前台/服务唤起」才动 —— **270 秒里一次主动连接都没发**。
     *   而 19:37:28 一发就连上、19:37:29 认证通过，RSSI -58：车一直在旁边。
     *
     * 根因：纯直连 + 已绑定 ⇒ 广播扫描是停的（用户明确要求别开扫描省电），
     *   `lastCarSeenAt` 永远停在断开前那一刻 ⇒ `seenAgo` 恒 > 60s ⇒ 判"车不在"⇒ 永不重连。
     *   而运动唤醒虽然"掐掉退避"，落到 reconnectFire 又被同一条判据挡回去（19:33:40、19:36:26 两次都是）。
     *
     * 解法：没有广播时按「上次真正尝试的时刻」起算，走一条前密后疏的阶梯。
     *
     * ★★★ 3.21.32：**阶梯压到 3 秒起跳，前 60 秒给 9 次机会**。
     *
     *   断开只可能有两种成因：人刚下车、或人刚走到车边。两者都意味着链路随时会恢复，
     *   前几十秒才是命中窗口。人从车边走到车门大约 5~20 秒，这段时间里必须已经有
     *   两三次尝试落地，否则「走近解锁」的判定成立时链路还是没起来。
     *
     *   累计时刻（从断开算）：3 / 6 / 11 / 16 / 21 / 29 / 37 / 47 / 62 / 92 / 152 / 272 秒。
     *   60 秒内有 9 次尝试 —— 足够覆盖「人正在走过来」这一整段；
     *   之后再退到 30/60/120 秒，人不在车上时不白烧电。
     *
     *   主动连接（autoConnect=false）失败会在 1~2 秒内给出回调（status=133 / 超时），
     *   所以密集重试的代价只是「多几轮 1~2 秒的射频唤醒」，不是干等。
     */
    private val BLIND_RETRY_STEPS_MS = longArrayOf(
        3_000L, 3_000L, 5_000L, 5_000L, 5_000L, 8_000L, 8_000L, 10_000L,
        15_000L, 30_000L, 60_000L, 120_000L
    )

    /**
     * ★★★ 3.22.14（用户 2026-11-11「在车附近就能连接，不要判断距离」）：
     * **息屏阶梯压平** —— 原来 8/15/30/60/60/60/120/120… 秒，
     * 连续 6 次零回调后干脆"停手等亮屏"，实际等于**息屏期间车边也连不上**。
     *
     * 3.22.14 的版本起步 4 秒、封顶 10 秒 —— 代价是整夜约 1700~1800 次连接尝试，
     * 醒来发现"电量掉得不对劲"。
     *
     * ★★★ 3.22.23 **折中**：前 5 档仍是 4~10 秒（人刚下车 / 刚走到车边这一段必须密），
     *   之后按 15/20/30/45/60/90/120 拉开。**它不是"停手"**：
     *     · 计步 / 显著运动（[MotionGate]）与亮屏都会走 `nudgeReconnect`，
     *       那里有 `blindRetryStreak = 0` —— 人一动，阶梯立刻回到 4 秒档；
     *     · 所以"整夜坐在家里"会稀疏（约 250 次/8h，是原来的 1/7），
     *       "拿起手机走向车"依然最坏 4 秒内发一次连接请求。
     *   ⚠ 前提是运动传感器可用。本机拿不到计步/显著运动时（无权限 / 无传感器），
     *     这条只剩亮屏能重置 —— 那种机器上最坏要等 2 分钟，属已知代价。
     */
    private val BLIND_RETRY_STEPS_DARK_MS = longArrayOf(
        4_000L, 4_000L, 6_000L, 8_000L, 10_000L, 15_000L, 20_000L, 30_000L,
        45_000L, 60_000L, 90_000L, 120_000L
    )

    /**
     * ★★★ **托管自愈窗口**：断开后保留 GATT 对象，最多等这么久让 autoConnect 自己连回来。
     *
     * 取值依据（服务器实测日志 `20261017.log`，3.16.29 时代）：
     *   · 车机空闲墙 = 24s（`✗ 断开 status=8｜保持 24s`），踢完到重新连上只用 **0~1s**；
     *   · 所以正常自愈根本用不到 20s，这个窗口只是「多久没回来就认定客户端真废了」的上限；
     *   · 比 [CONNECT_HANG_MS]=12s 略长 —— 那 12s 是"我们自己发了 connectGatt 等回调"的预算，
     *     这里是"系统托管自己连"的预算，两者不重叠。
     *
     * ⚠ 超窗必须走 [closeGatt] + [openGatt] 重建。无限留着对象会变成"挂着个死客户端还占着
     *   车机的连接槽"，那比现在更糟（车机只接受一条 BLE 连接）。
     */
    private const val REUSE_WINDOW_MS = 20_000L

    /**
     * ★★★ 3.20.80：**重挂登记的兜底间隔 —— 只 connect()，绝不 close()。**
     *
     * `autoConnect=true` 的客户端是**交给控制器固件**的：车不在范围时它本来就不回调，
     * 那不是故障，是它在白名单里安静地等。只要登记（clientIf + accept list 条目）还在，
     * 车一出现控制器就自己连（3.16.29 实测 0s 秒回）。`close()` = 亲手把登记删掉，
     * 而 Doze 下新建客户端的登记又常常落不了地（diag 实证 218 次 connectGatt / 0 回调）。
     *
     * 所以本类对"一直连不上"只做一种动作：**在同一个 BluetoothGatt 上再 `connect()` 一次**
     * （AOSP 里 `BluetoothGatt.connect()` 复用 `mAutoConnect` ⇒ isDirect=false，等于重新挂进
     * 白名单，clientIf 不变、对象不变）。满 [REARM_BACKSTOP_MS] 才补一次，纯兜底。
     */
    private const val REARM_BACKSTOP_MS = 20 * 60_000L

    /**
     * ★★★ 3.21.04（用户 2026-11-04「大量人在车边却显示待命」）：
     *   **扫描命中本车 → 主动把连接推起来**。
     *
     * 为什么需要这条入口：已绑定车机后广播扫描是停的（3.16.70），连接只剩 autoConnect
     * 托管一条路；而扫到本车时，改造前**只更新 RSSI，不触发任何连接动作**。
     * 于是「车就在射频范围里」这个最硬的在场证据，完全没被用来推动连接。
     *
     * [DISCOVER_NUDGE_GAP_MS]：两次「扫描命中驱动建连」的最小间隔（广播 1~2Hz，必须节流）。
     *
     * ★★★ 3.21.20：15s → **2s**。旧值是按"只掐退避、不建连"定的；现在每次命中都是一次
     *   真实的主动连接尝试（1~2 秒出结果），2 秒节流刚好让上一轮 CONNECTING 结束即可再来。
     *   inFlight() 仍然是一道硬闸：正在连接时命中多少次都不会插一脚。
     */
    private const val DISCOVER_NUDGE_GAP_MS = 2_000L

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：**系统蓝牙关闭期间的慢轮询间隔**。
     *
     * 主路径是系统广播 `ACTION_STATE_CHANGED(STATE_ON)` 把我们从"关"叫醒（见
     * [onSystemBluetoothOn]）；这个轮询只是万一广播被吞掉时的兜底。10 秒一次、
     * 只读一个静态布尔、一个 HCI 请求都不发，Doze 下也会被系统挂起，耗电可忽略。
     */
    private const val BT_OFF_POLL_MS = 10_000L

    /**
     * ★★★ 3.20.68：**自称 LIVE 却多久没有任何活证据就判它是假 LIVE**。
     *
     * 活证据 = `readRemoteRssi` 成功回调（[lastAliveAt]，500ms 一次，由本地控制器直接回）、
     * 收到合法下行帧（[lastAttAt]）。这两个都不依赖车机应用层 —— 老钥匙车上认证后车机静默，
     * 但 RSSI 照样能读，所以"90 秒一个都没有"在物理上只能是连接已经死了。
     *
     * 为什么要它：蓝牙被关掉时系统销毁 GATT **通常不回调 onConnectionStateChange**，
     * phase 会一直停在 LIVE。此时 reconnectFire 已按 LIVE 收工、nudgeReconnect 也会早退
     * ⇒ 三条自愈路一起断。90 秒门槛保证不会对一条真活着的连接动手。
     */
    private const val LIVE_STALE_MS = 90_000L

    /**
     * 外部信号（运动唤醒 / 锁车链预热）要求重建的最低等待时长。
     * 低于这个值多半只是"车还没被控制器扫到"，重建反而把好的登记丢掉。
     */
    private const val STUCK_REBUILD_MS = 30_000L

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
     * ★★★ 3.24.75：**认证帧被栈拒收时的补发节奏**（见 [startAuth] 里的写队列）。
     *
     * 为什么认证这条链必须补：控车帧有 [writeFrame] 的重试保险丝，认证帧以前什么都没有 ——
     * `g.writeCharacteristic()` 返回 false 就按"已发出"往下走。而唤醒① 是在
     * `writeDescriptor(CCCD)` 之后同一个调用栈里发的，那一笔操作没回来之前
     * Android 框架的 `mDeviceBusy` 恒为 true ⇒ **唤醒① 每一轮都被丢掉**。
     * 车机少叫一嗓子就不进「等版本帧」那一格，于是一个字节都不回（PLATE_0011 连六次超时）。
     *
     * 40ms 一拍：一次连接事件量级，足够等到 `onDescriptorWrite` / `onCharacteristicWrite` 回来；
     * 25 拍 = 1 秒上限，比 [STEP_LEGACY_SLOW_MS] 短，不会把整轮认证拖长。
     */
    private const val AUTH_WRITE_RETRY_MS = 40L
    private const val AUTH_WRITE_MAX_TRIES = 25
    private const val AUTH_WRITE_GAP_MS = 20L

    /**
     * ★★★ 3.20.75 补丁（用户 2026-11-01「锁车不熄火」）——**写帧被栈拒收时重试**。
     *
     * ## 现场（diag-20261101-111418，11:12:15）
     * ```
     * cmd=0x07 锁车 >> 控车帧 20B ...            ← 写出
     * ← 控车回执 回显=0x07 结果=1                ← +109ms 车机已执行
     * cmd=0x09 熄火 >> 控车帧(不等回执) ⚠write=false   ← 被栈拒收，没发出去
     * cmd=0x0c 关窗 >> 控车帧(不等回执) ⚠write=false   ← 同样没发出去
     * ```
     * BLE 的 GATT **同一时刻只允许挂一笔操作**：车机回执（业务层）比手机侧那笔写真正
     * 从 controller 队列释放（链路层）早，-89dBm 弱信号下 20B 帧占用远超 40ms。
     * 原来 `writeFrame` 一次失败就 return，`SEND_GAP_MS` 又在写**之后**，于是保险丝等于没接。
     *
     * ⇒ 失败就等 [WRITE_RETRY_GAP_MS] 再试，最多 [WRITE_RETRY_MAX] 次。实测通道约 300ms 恢复。
     * ★★★ 3.24.34（用户「你都知道他失败了，为什么不退避等待发送？」）：
     *   3 次（累计 ~630ms）在现场不够 —— 弱信号下通道占用能到 600ms+，重试耗尽就把帧扔了，
     *   联动链只剩云端复核兜底（要再等 21s）。改成 **5 次、退避 90/180/360/720/720**
     *   （累计 ~2.07s）：write=false 是栈拒收（队列忙），多等是有用的 —— 通道放开就写进去了。
     *   ⚠ 真死链路（车机收不到包、回调永不来）不靠加次数救 —— 那种场景由
     *     [BleLinkage] 的「整链 0 回执 → 快速云端补发」（3.24.34 新增）接手。
     */
    private const val WRITE_RETRY_MAX = 5
    private const val WRITE_RETRY_GAP_MS = 90L

    /** 两笔写之间至少隔这么久（写通道空闲门）。覆盖上一帧还在空口重传的窗口。 */
    private const val WRITE_IDLE_MS = 200L

    /**
     * ★ 3.23.93：等上一笔 `onCharacteristicWrite` 回调的上限。
     *
     * 现场（diag-20261115-143346）证明弱信号下这个回调 480ms 都没来 ——
     * 所以上限给到 [WRITE_CB_WAIT_MS]，一旦回调到了立刻返回（强信号几毫秒）。
     * 真等到满才说明通道确实还堵着，或者这台 ROM 压根不回调（见 `writeCbDead` 降级）。
     */
    private const val WRITE_CB_WAIT_MS = 800L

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

    /**
     * ★★★ 3.20.44：**本连接是否成功把优先级提到 HIGH 过**（只在认证期成立，LIVE 后降回）。
     *
     * 用途有两个：① 日志如实记录 `requestConnectionPriority` 的返回值（false = 系统/车机拒绝，
     * 行为退回 3.20.43，不是 bug）；② 让 [dropPriorityToBalanced] 幂等 —— 没提过就不降。
     * 每次 [openGatt] 新建 GATT 时重置（新连接默认就是 BALANCED）。
     */
    @Volatile private var connPriorityHigh = false

    /**
     * ★★★ 3.20.44：本次连接内 `discoverServices()` 已重发次数（0 = 只发过首次）。
     *
     * 为什么需要：车机只给 10 秒，而重建一条连接（disconnect + 新建 GATT + 重新建连）
     * 又要 1~3 秒 —— 服务发现失败时立刻重建，等于把仅剩的窗口全花在建连上。
     * 同一条连接上重发 discoverServices 只多一个 ATT 请求，成本低得多。
     * 上限 2 次：再失败说明 ATT 层已废（与 CCCD 133 同一条路），那时重连才是对的。
     */
    @Volatile private var discoverRetry = 0

    /**
     * ★★★ 3.20.84：**跨连接的「服务发现连续失败轮数」**（本连接内的重发次数是 [discoverRetry]）。
     *
     * 清零点只有三类：成功拉到服务表（[onServicesDiscovered] 里 pickService 非空之后）、
     * 会话级重启（[start] / [onSystemBluetoothOn] 重建客户端）。
     * **刻意不在 STATE_CONNECTED 里清零** —— 恰恰要跨连接累计：每轮都"连上→发现失败→断开"
     * 时若每轮清零，[scheduleReconnect] 的退避永远起不来，300ms 热循环就永远停不下来。
     */
    @Volatile private var discoFailStreak = 0

    /**
     * ★★★ 3.20.85（③）：**连上后未进 LIVE 被看门狗强制重建的连续轮数**（跨连接计数）。
     *
     * 与 [discoFailStreak] 同一条哲学：**刻意不在 STATE_CONNECTED 里清零** ——
     * 每轮都「连上→5s 卡死→重建→又连上→又卡死」时若每轮清零，退避永远起不来。
     * 清零点只有两类：进 LIVE（[setPhase]，本连接走通了）、会话级重启
     * （[start] / [onSystemBluetoothOn]）。并入 [scheduleReconnect] 的 failLevel 阶梯
     * ⇒ 重建循环最密 300ms 一轮（第 1 轮，按偶发）、其后 3s/10s/30s 抬升，不会热刷。
     */
    @Volatile private var preLiveStreak = 0

    /** ★★★ 3.20.85（③）：连上后未进 LIVE 的强制重建看门狗任务（同一时刻至多一个）。 */
    private var liveWatchdogTask: Runnable? = null

    /**
     * ★★★ 3.20.85：**开关 —— ③ 看门狗是否启用**（AdvancedConfig `ble.liveWatchdog`，默认开）。
     * 先落开关再谈行为：现场要回退旧行为时把它置 0 即可，不用换包。
     */
    private val liveWatchdogOn: Boolean
        get() = try { com.qinl.car.pub.AdvancedConfig.bool("ble.liveWatchdog") } catch (_: Throwable) { true }

    /**
     * ★★★ 3.20.85：**日志开关**（AdvancedConfig `ble.recoveryVerbose`，默认开）——
     * 本轮新增恢复路径的诊断日志（看门狗布防/触发、退避抬升提示）全部挂在它下面；
     * 排查期开着，确认稳定后可关，不影响任何行为。
     */
    private val recoveryVerbose: Boolean
        get() = try { com.qinl.car.pub.AdvancedConfig.bool("ble.recoveryVerbose") } catch (_: Throwable) { true }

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

    // ── ★★★ 3.24.69：空闲兜底保活（见 [IDLE_KEEPALIVE_MS]）──────────────────

    /** 本兜底上一次"补发查询"的时刻（0 = 这条连接还没补过）。 */
    @Volatile private var lastIdleKaAt: Long = 0L

    /** 本兜底上一次打日志的时刻 —— 帧照发，日志每 60s 最多一行，防诊断包被刷爆。 */
    @Volatile private var lastIdleKaLogAt: Long = 0L

    /** 本兜底累计补发帧数（每连接清零，只用于日志）。 */
    @Volatile private var idleKaCount: Int = 0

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

    // ══════════════════════════════════════════════════════════════════════
    // 控车「事后确认」+ 失败自学习（★ 3.21.48）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * ★★★ 3.21.48（用户 2026-11-06「能不能在解锁后再判定需不需要加自学习，这样就不会影响正常用」）
     *
     * ## 为什么是"事后"
     *   3.20.41 把所有控车统一改成 [sendCommandNoWait]（写帧即返回），体感最快，但代价是
     *   **永远不知道车机收没收到** —— 界面一律报"已发出"。diag-20261106-120111 里
     *   11:38:10 / 11:47:10 等 6 次回执 `结果=1`，可 5 次零回执的失败对用户完全静默：
     *   点了解锁、车没开、界面还说成功，只能反复手点。
     *
     * ## 为什么不能"事前检查"
     *   事前判会话年龄 ⇒ 过期就先重认证 ⇒ **每一次**控车都多等 1.2~1.8s，
     *   而同一份日志里老钥匙认证成功率只有 20%（90 次开始 / 18 次通过 / 304 次版本帧超时）。
     *   让 100% 的用户为 16% 的失败买单，方向反了。
     *
     * ## 本机制的三条硬约束（不满足就别改）
     *   ① **绝不阻塞调用方**：[armPostConfirm] 只起后台协程，[sendCommandNoWait] 的返回值
     *      与耗时一字不变（正常路径体感零影响）。
     *   ② **绝不动首发写帧**：只在"写成功之后"挂观察窗，不碰 `writeFrame` 的时序、重试、间隙
     *      （用户硬要求：修 BLE 不能拖慢解锁灵敏度）。
     *   ③ **失败才补救**：1.2s 内收到 `0x24` 且回显匹配 ⇒ 只记一行日志；
     *      收不到才进 [onPostConfirmMiss] → 自学习（同连接重认证）→ 补发一次（幂等动作）。
     *
     * 观察窗 1.2s 的依据：本机 19 份日志 129 次「控车→回执」配对，**全部落在同一秒内**
     * （日志秒级精度，0 次跨秒），回执在百毫秒量级到达。
     */
    private const val POST_CONFIRM_MS = 1_200L

    /**
     * 回执没来之后的**追加**窗口：等车机主动推 0x3D 车况帧。
     *
     * 为什么需要它：DK 车主在连接建立后车况一变就推 0x3D，锁位一翻就是「真的执行了」，
     * 比 0x24 回执（只代表受理）更硬。而 0x3D 往往比回执慢半拍，1.2s 窗口兜不住。
     * 老钥匙恒不推（本机 5/5 日志 0 帧），这一段对它是纯空转 —— 后台协程在 delay 上等着，
     * 不占 CPU、不影响任何链路动作。
     */
    private const val CONFIRM_3D_EXTRA_MS = 1_800L

    /**
     * 事后确认窗总时长（回执 1.2s + 0x3D 1.8s）。
     *
     * ★ 3.21.99：**手动**启动/熄火要在写帧后等这么久，才能说"车真的动了"。
     *   自动路径（走近解锁等）继续 fire-and-forget，一秒都不等 —— 那是用户 3.20.18/
     *   3.20.41 的定案，这里不动它。手动点一次按钮，用户可以接受等 3 秒换一个真结果。
     */
    const val CONFIRM_WINDOW_MS = POST_CONFIRM_MS + CONFIRM_3D_EXTRA_MS

    /** 重认证落定的等待上限（补发前）。老钥匙在弱信号下握手要 1.2~1.8s，留到 3s。 */
    private const val REAUTH_RESEND_WAIT_MS = 3_000L

    /** 0x3D 能当判据的动作：解锁 / 锁车（锁位会翻）。别的动作锁位不变，看不出差异。 */
    private val CONFIRM_BY_CONDITION = setOf(0x05, 0x07)

    /** 事后确认用的后台作用域（只跑"等 1.2s → 判失败 → 补救"，不参与任何 BLE 回调）。 */
    private val postScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 本次待确认的控车（`echo` 码 / 结果投递口 / 发出时刻）。null = 当前没有在等确认。 */
    @Volatile private var confirmDeferred: CompletableDeferred<Int>? = null
    @Volatile private var confirmCmd: Int = -1
    @Volatile private var confirmAt: Long = 0L

    /**
     * ★ 3.21.81：挂确认窗那一刻的「是否熄火」快照 —— 只给启动/熄火自学习判幂等用。
     *   true=已熄火 / false=未熄火（通电中）/ null=判不出（15 分钟内没有车况）。
     *   为什么要「动作前」而不是「动作后」：不支持 0x3D 的老钥匙不推车况，
     *   动作后根本读不到；而「动作前是否已处于目标态」恰好能区分幂等静默与真没受理。
     */
    @Volatile private var confirmEngineOffBefore: Boolean? = null

    /** 最近一次"已发出但车机未确认"的动作 —— 给上层（靠近解锁复核）决定要不要转云端。 */
    @Volatile var lastUnconfirmedCmd: Int = -1
        private set
    @Volatile var lastUnconfirmedAt: Long = 0L
        private set

    /**
     * 最近一次"本类自己主动断开链路"的时刻（[closeGatt] 真销毁 / [detachKeepAlive] 只断不销毁）。
     * 用来把 DISCONNECTED 回调分成**主动关闭**与**车机侧真断** —— 历史日志把两者混成一个
     * `✗ 断开` 计数（diag-20261026-065241：「9 次断开」里 7 次其实是我们自己关的）。
     */
    @Volatile private var localCloseAt: Long = 0L

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.21.52（用户 2026-11-07）：「采集启动延时」的根治开关
    //
    // ## 现场（diag-20261107-062550 · 3.21.48 · 小米 24129PN74C / Android 16）
    //   06:06:19 屏=亮 → 保活读判死断开
    //   06:06:20~06:24:38  35 次 connectGatt / 35 次零回调 / **0 次成功**（全程屏灭）
    //   06:24:21 屏=亮 5 秒 → 06:24:29 立刻出现 status=133（回调恢复投递）
    //   06:25:04 屏=亮 → 06:25:06 status=0 → 06:25:11 认证通过（**6 秒连上**）
    //
    // 同一份日志里，06:00:16~06:03:04 的 12 次尝试**全部有回调（status=133）**，
    // 那段时间手机是亮的。两段唯一的差别就是屏幕状态。
    //
    // ⇒ 息屏（尤其深睡）时系统把 BLE 回调投递整个挂起，connectGatt 返回对象但永不回调。
    //   这不是"建链慢"，是"结果送不到"；超时设 5 秒还是 12 秒都一样，只会白耗电。
    //   托管扫描（PendingIntent 那条）在同机同样零投递，说明应用层绕不过去。
    //
    // 所以策略是：**息屏不发密集请求，亮屏立刻打一枪。**
    // ══════════════════════════════════════════════════════════════════════

    /** 屏幕当前是否亮着。由 BleScanService 的 SCREEN_ON/OFF 广播维护；默认 true（乐观）。 */
    @Volatile private var screenOn: Boolean = true

    /** ★ 3.24.39：静止闸放行窗截止时刻（见 [STILL_BLOCK_MS]）。 */
    @Volatile private var stillBypassUntil: Long = 0L

    /** ★ 3.24.39：「静止中不建连」的日志限频（5 分钟一条，别在夜里刷爆日志和 relay）。 */
    @Volatile private var lastStillBlockLogAt: Long = 0L

    /** 连续"建连零回调"次数（收到任何回调 / 进 LIVE 即清零）。用来判"控制器已经不理我们了"。 */
    @Volatile private var zeroStreak: Int = 0

    /** 「息屏停手」这条解释只写一次，否则每 2 分钟一行，日志会被刷爆。 */
    //   ★ 3.22.14：「停手」逻辑已删除，本标记只保留给"新的失败序列"复位用。
    @Volatile private var zeroSleepLogged: Boolean = false

    // ★★★ 3.22.14（用户 2026-11-11「在车附近就能连接，不要判断距离」）：
    //   `ZERO_STREAK_LIMIT = 6`（连续 6 次零回调就息屏停手）**已删除**。
    //   现场证伪见 [BLIND_RETRY_STEPS_DARK_MS] 的注释 —— 停手既没救到真正冻结的机型，
    //   又挡住了"车刚好空出来、人在车边"的窗口。现在零回调只计数，不改变连接节奏。

    /** [closeGatt] 与下一次 [openGatt] 之间的最小间隔：给 HCI 层撤销上一个连接请求的时间。 */
    private const val CLOSE_GAP_MS = 1_500L

    /** 上一次真正 close() 的时刻 —— 用来实现 [CLOSE_GAP_MS]。 */
    @Volatile private var lastCloseDoneAt: Long = 0L

    /** 已排队的"延迟建连"，防止 CLOSE_GAP_MS 窗口内被多次调用排出一堆 openGatt。 */
    @Volatile private var pendingOpen: Runnable? = null

    /**
     * 屏幕亮灭状态变化。由 BleScanService 在收到 SCREEN_ON/OFF 时调用。
     *
     * 亮屏 = BLE 回调通道恢复 ⇒ 清零零回调计数、清零盲连阶梯、**立刻催一次**。
     * 这是整个修复里唯一"能让用户感觉到快"的动作：06:25 那种罚站 3 分钟的场景，
     * 改成"亮屏 3 秒内连上"。
     *
     * @param silent 注册时补状态用，不写日志也不催（避免服务刚起来就多打一枪）
     */
    fun onScreenState(on: Boolean, silent: Boolean = false) {
        val was = screenOn
        screenOn = on
        if (silent) return
        if (on && !was) {
            zeroStreak = 0
            zeroSleepLogged = false
            blindRetryStreak = 0
            lastNudgeAt = 0L   // 亮屏是最高优先级信号，绕过节流
            AppLog.add("[直连] 📱 屏幕点亮 → 回调通道恢复：清零阶梯并立即催一次主动连接")
            nudgeReconnect("亮屏")
        } else if (!on && was) {
            AppLog.add("[直连] 🌙 屏幕熄灭 → 主动连接降频（息屏下回调不投递，密集重试只会白耗电）")
        }
    }

    // ★ 3.20.16 纯核对：RSSI 读成功/失败计数（只打日志，不改任何行为）
    private val rssiHist = LinkedHashMap<String, Int>()
    private var rssiHistOk = 0
    private var rssiHistFail = 0
    private var rssiHistAt = 0L

    /* ★★★ 3.22.16 诊断（用户 2026-11-11「诊断版本我同意」）：
       `readRemoteRssi` 的三态核对 —— 之前只有"回调里带了什么"，没有"请求派出去了没"。
       三态分别是：
         ① 返回 false  —— 本地 controller 直接拒收（栈忙 / 句柄失效），连 HCI 都没发出去；
         ② 回调了      —— 拿到 rssi + status + 本次往返耗时；
         ③ 三周期无回调 —— 请求发出去了、对端/控制器一个字都没回，是最像"链路将死"的形态。
       只记账打日志，**不改任何判定行为**。 */
    private var rssiReqOk = 0
    private var rssiReqFail = 0
    @Volatile private var rssiLastReqAt = 0L
    @Volatile private var rssiLastRespAt = 0L
    @Volatile private var rssiLastRespDt = -1L
    @Volatile private var rssiLastRespVal = Int.MIN_VALUE
    @Volatile private var rssiLastRespStatus = Int.MIN_VALUE
    private var rssiTimeoutStreak = 0

    /* ★★★ 3.22.17（用户 2026-11-12「12 做」）：
       上一版只在**失败**时打日志 —— 结果跑完三小时，正常流程一个字都没有，
       想证明「RSSI 一直正常、ATT 却已经死了」时手里没有正向证据。
       ⇒ 加 60 秒健康摘要：成功/回调/被拒/无回调四个数 + 末次读数 + 距上次回调多久。
       判据：**距上次回调 > 5 秒 = RSSI 也停了**（比 status=8 早，是链路将死的先行指标）。 */
    private val rssiWinReq = java.util.concurrent.atomic.AtomicInteger(0)
    private val rssiWinResp = java.util.concurrent.atomic.AtomicInteger(0)
    private val rssiWinReject = java.util.concurrent.atomic.AtomicInteger(0)
    private val rssiWinMiss = java.util.concurrent.atomic.AtomicInteger(0)
    private var rssiHealthAt = 0L

    /** 当前这轮断线的连续重连失败数（连上即清零）。 */
    @Volatile var reconnectFail: Int = 0
        private set

    /**
     * ★★★ **本轮"托管自愈"的起点**（0 = 当前不在复用窗口内）。
     *
     * 语义：断开后我们保留 GATT 对象、不动它，交给 autoConnect 自己连回来。
     * 这个时间戳就是那个等待窗口的起点；过了 [REUSE_WINDOW_MS] 还没回到 CONNECTED，
     * 说明客户端确实废了，才销毁重建。
     * 连上（[onConnectionStateChange] STATE_CONNECTED）时清零。
     */
    @Volatile private var reuseSinceAt: Long = 0L

    /** 「正在等托管自愈」这条日志只写一次，避免每 1.5s 刷一行（断开期间本来就在反复 tick）。 */
    @Volatile private var reuseWaitLogged: Boolean = false

    /**
     * ★★★ **本轮"连不上"是从什么时候开始的**（0 = 当前已连着，不在等）。
     *
     * 语义与 [reuseSinceAt] 不同：那个是"断开后这 20 秒交给托管自愈"，只覆盖
     * "连过又断开"这一种；这里是"我已经多久没有连上过"，覆盖**从未连上**（车不在范围）
     * 那条更常见、也更要命的路径 —— 到车旁边后台连不上，卡的就是这条。
     *
     * 起点：`openGatt()`（新建客户端、开始等）与 `STATE_DISCONNECTED`（断开、重新开始等）；
     * 终点：`STATE_CONNECTED` 清零。
     */
    @Volatile private var waitSinceAt: Long = 0L

    /** ★ 3.20.81：connectGatt 返回 null 的日志节流时间戳（避免适配器繁忙时每 300ms 刷一行）。 */
    @Volatile private var lastNullAt: Long = 0L

    /**
     * ★★★ 3.21.20：**最近一次在广播里看到本车是什么时候 / 多强**。
     *
     * autoConnect=false 之后，连接必须由「车确实在射频范围」来驱动：
     * 车不在范围时反复重建只会白烧电、白刷日志。这两个值由 [onCarDiscovered] 写入，
     * [openGatt] 的挂死分支用它决定「重建」还是「安静等下一帧广播」。
     */
    @Volatile private var lastCarSeenAt: Long = 0L
    @Volatile private var lastCarSeenRssi: Int = INVALID_RSSI

    /** ★ 3.21.31：连续盲连次数（决定 [blindRetryGapMs] 走到阶梯第几档；连接成功即清零）。 */
    @Volatile private var blindRetryStreak: Int = 0

    /**
     * ★★★ 3.21.32：**上一次真正发起连接尝试的时刻**。
     *
     * 为什么不能用 [lastDropAt] 当参照：那是固定值。阶梯封顶（120s）后不再增长，
     * 「距断开已 200s ≥ 120s」会恒成立 ⇒ 每一跳 reconnectFire 都放行 ⇒ 退回 3.16.89 那个
     * 「每 1.5 秒补一次 connect() 把自己取消掉」的死循环。必须跟着**尝试动作**走。
     */
    @Volatile private var lastBlindTryAt: Long = 0L

    /**
     * ★★★ 3.21.32：**该不该再发起一次主动连接** —— 只看时间，绝不看广播。
     *
     * ## 为什么把旧判据整个删掉
     *   3.21.31 的 `carLikelyAround()` 第一道条件是「60 秒内扫到过本车广播」。
     *   但 **MAC 一绑定，广播扫描整条停掉**（BleScanService 3.16.70 定案，
     *   「已绑定 + 纯直连 ⇒ 广播扫描整条停掉」），所以 `lastCarSeenAt` 永远停在
     *   断开前那一刻 ⇒ 这个条件恒为假 ⇒ 永不重建。
     *
     *   现场 diag-20261105-193840（PLATE_0016）：19:23:15 断开 → 19:37:27 亮屏，
     *   **270 秒零主动连接**；而这期间车一直在射频范围（19:37:28 一发就连上，RSSI -58）。
     *   19:33:40 / 19:36:26 两次运动唤醒也被同一条判据顶回去。
     *
     *   更根本的问题是逻辑错位：**把「没在听」当成了「车不在」**。
     *   扫描停着的时候，「没收到广播」不携带任何关于车在不在的信息。
     *
     * ## 现在只按「距上次真正尝试多久」放行
     *   · 前几档密（8s/8s/10s）—— 人刚下车或刚走到车边，链路随时会恢复；
     *   · 后几档疏（15s/30s/60s/120s）—— 车确实不在，别白烧电。
     *   主动连接（autoConnect=false）失败会在 1~2 秒内给出回调（status=133 / 超时），
     *   不会像托管连接那样干等 —— 所以「多试几次」的代价是可控的。
     */
    /**
     * ★★★ 3.24.39：**这次主动建连该不该被静止闸拦下**（判据见 [STILL_BLOCK_MS]）。
     * 返回 true = 拦（不建连）。
     */
    private fun stillGateBlocked(nowMs: Long): Boolean {
        if (nowMs < stillBypassUntil) return false          // 用户/外部动作刚催过 ⇒ 放行
        val stillMs = try { com.qinl.car.pub.MotionGate.stillMs() } catch (_: Throwable) { -1L }
        if (stillMs < STILL_BLOCK_MS) return false          // -1 = 没有运动判定 ⇒ 不拦
        if (screenOn) return false                          // 亮屏 = 人可能马上要控车
        if (lastCarSeenAt > 0L && nowMs - lastCarSeenAt <= STILL_CAR_FRESH_MS) return false
        return true
    }

    private fun shouldTryConnect(nowMs: Long): Boolean {
        if (lastBlindTryAt <= 0L) return true   // 冷启动 / 从来没试过 ⇒ 直接给机会
        return nowMs - lastBlindTryAt >= blindRetryGapMs()
    }

    /** 盲连间隔阶梯：亮屏 3/3/5/5/5/8/8/10/15/30/60/120；息屏走 [BLIND_RETRY_STEPS_DARK_MS]。 */
    private fun blindRetryGapMs(): Long {
        val steps = if (screenOn) BLIND_RETRY_STEPS_MS else BLIND_RETRY_STEPS_DARK_MS
        val i = blindRetryStreak.coerceIn(0, steps.size - 1)
        return steps[i]
    }

    /**
     * ★ 3.20.81：**空窗重试时刻**（0 = 不在空窗）。由 [openGatt] 的 null 分支写入，
     * [reconnectFire] 尾部看到它还没到点就**不再叠一个 1.5s tick 上去** —— 否则那 5s 节奏
     * 会被自己的尾巴按 1.5s 覆盖掉（Handler 对同一 Runnable 不去重，remove 只清已排的）。
     */
    @Volatile private var nullRetryAt: Long = 0L

    /** 「建连超时但**不重建**」这条解释只写一次，否则每 12s 一行，日志会被刷爆。 */
    @Volatile private var hangLogged: Boolean = false

    /**
     * ★★★ 3.20.80：**重挂次数与时刻** —— 外部信号（运动唤醒 / 前台唤起 / 锁车链预热）可能很密，
     * 没有退避的话"每次唤醒都重挂"就等于跟着走路节奏反复戳同一个客户端。
     * 注意：这里数的是 [rearmRegistration]（只 connect()），**不是** close+新建。
     * 连上即归零。
     */
    @Volatile private var nudgeCount: Int = 0

    @Volatile private var lastNudgeAt: Long = 0L

    /**
     * ★★★ 3.21.04：上一次「扫描命中本车 → 催连」的时刻（节流用）。
     * 广播一秒可以来好几帧，不节流等于每帧都去 openGatt/rebuild，把适配器戳烂。
     */
    @Volatile private var lastDiscoverNudgeAt: Long = 0L

    /**
     * ★★★ 3.20.80：**真正销毁客户端（close + 新建）的次数** —— 只该由系统级事件驱动
     * （蓝牙重开 / 换 MAC / 会话停止 / 让路给外部签名链路），任何定时器都不许把它加上去。
     * 用于事后核对「autoConnect 到底有没有被人为掐死」。
     */
    @Volatile private var clientDestroyCount: Int = 0

    @Volatile private var rearmCount: Int = 0

    /**
     * ★★★ 3.20.68（用户 2026-10-30「现在用户手动开起来牙和关闭蓝牙。能不能自动唤醒？」）：
     * **系统蓝牙当前是不是被关着**。
     *
     * 由 `BleScanService` 的蓝牙开关广播接收器维护（见 [onSystemBluetoothOff] /
     * [onSystemBluetoothOn]），[start] / [openGatt] 在发现 `adapter.isEnabled == false`
     * 时也会自己置真（广播可能因进程刚起来而漏收）。
     *
     * 唯一用途：蓝牙关着的时候**一个连接请求都不发** —— 发了必失败，只会刷日志、白烧电，
     * 还会让 [reconnectFail] 的退避阶梯一路涨到 30s，等蓝牙真打开反而要多等。
     */
    @Volatile private var btOff: Boolean = false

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
     * ★★★ 3.24.42（用户 2026-11-19「能不能判断认证成功还是认证失败？」）：
     *   **认证判决本身就是一个明确事实** —— [BleAuthSession] 回调 `ok=true/false` + detail，
     *   本类据此要么 `setPhase(LIVE)`（成功），要么走失败分支（失败）。不是靠超时猜。
     *
     *   这里把判决**发布**出来，供 [awaitLiveForSend] 当场消费：
     *     · seq 每次判决 +1（等待方只看"有没有新判决"，不怕读旧值）；
     *     · hard=true = 凭据/钥匙本身不对，重试必然还是错（见 [isHardAuthFail]）；
     *     · hard=false = 丢帧/时序类，链路自己会重跑，值得继续等。
     */
    @Volatile private var authVerdictSeq: Int = 0
    @Volatile private var authVerdictHard: Boolean = false
    @Volatile private var authVerdictDetail: String = ""

    /**
     * 这条失败是不是**重试也没用**的硬失败。
     *
     * 判据只认 [BleAuthSession] 里实际会产出的 detail 文案（不猜、不兜底成"硬"）：
     *   · `全部被车机拒签` / `钥匙未激活` / `缺 phone/pwd` / 造帧失败 —— 凭据或本机环境问题；
     *   · `isUserInfoAuthPass=40` **且只有唯一 uid 候选** —— 凭据里压根没有车主号，换号也换不出来；
     *     还有别的候选时算软失败（本类会自动换下一个号再试）。
     * 其余（`超时…无车机应答`、`随机数交换失败`、`KA 应答解析失败`、`版本号 ver=`）
     * 一律算软失败 —— 这些现场都是丢帧，同连接重跑就能救回来。
     */
    private fun isHardAuthFail(detail: String): Boolean {
        if (detail.isBlank()) return false
        if (detail.contains("无车机应答") || detail.contains("超时")) return false
        if (detail.contains("全部被车机拒签")) return true
        if (detail.contains("全部被车机拒绝")) return true
        if (detail.contains("钥匙未激活")) return true
        if (detail.contains("缺 phone/pwd")) return true
        if (detail.contains("没造出认证帧")) return true
        if (detail.contains("Frame null")) return true
        if (detail.startsWith("create")) return true
        if (detail.contains("isUserInfoAuthPass=")) {
            // 还有候选就交给轮换逻辑（软）；只剩一个候选 ⇒ 号本身不对，等也没用
            val n = runCatching { LegacyBleFrames.uidCandidates().size }.getOrDefault(1)
            return n <= 1
        }
        return false
    }

    /**
     * ★★★ 3.16.89：**本次连接内是否已完成过认证**（连上时清、认证成功时置）。
     *
     * 用途只有一个：给「收到 notify」这条**活链路证据**做门控 ——
     * 只有本连接内确实认证过，才能把 phase 从 WAIT_RETRY 纠正回 LIVE。
     * 车机只在认证通过后才推 0x3D / 控车回执，所以这个门控在物理上一定成立；
     * 留着它是为了万一帧解析口径变了，不至于把"未认证连接"误判成可发控车帧。
     */
    @Volatile private var authOkInConn = false

    /**
     * ★★★ 3.20.88：**老钥匙 uid11 候选轮换下标**。
     *
     *   现场（diag-20261103-214836 / PLATE_0023）：车机 92 次认证**全部** `isUserInfoAuthPass=40`，
     *   uid11 从头到尾都是同一个 `YOUR_UID11`（= 候选表第一个），链路永远停在 STANDBY ⇒
     *   示波器「连接」一栏恒显示「待命」。
     *
     *   根因：`LegacyBleFrames.uidCandidates()` 本来就给出**一串**候选（号码 / 号码候选 / 登录账号），
     *   但本类当初只写 `login.first.firstOrNull()` 取第一个 —— 第一个不对就永远用错号重连，
     *   车机当然每次都回 40。另一条链路 `BydBleSignClient` 早就有换候选重试，这里漏了。
     *
     *   ⇒ 认证失败且 detail 含 `40` 时切到下一个候选；认证成功**记住这一档**（不再归零）。
     *     车机只认**车主手机号**，superId 切片那一类注定 40，靠轮换才能绕过。
     *
     *   ★★★ 3.21.06：记住的那一档**落盘**（[CredentialManager.BLE_UID_GOOD_IDX]）。
     *   原写法「认证成功就归零」隐含一个错误假设：候选 0 恒为正确。
     *   实测不是 —— 授权账号 / 冷启动瞬间云端还没同步回 shared_bt_phone 时，候选 0 会 40，
     *   轮换到第 k 个才通过；成功后归零 ⇒ **下一次又从错的开始**，每轮重认证都白撞一次 40。
     *   现在的口径：成功后停在这一档，并持久化，冷启动直接用它。
     */
    @Volatile private var legacyUidIdx: Int = 0

    /** 是否已从磁盘读过 [legacyUidIdx]（只读一次，之后以内存值 + 成功落盘为准）。 */
    @Volatile private var legacyUidIdxLoaded: Boolean = false

    /**
     * ★ 3.24.75：上一次弹「补填车主手机号」的时刻。
     *
     * 车机拒号（code=40）之后，重连循环会**每隔几秒**再撞一次同样的 40；
     * 不节流就会把弹层反复糊到用户脸上、把日志刷满。10 分钟一次足够。
     */
    @Volatile private var lastOwnerPhonePromptAt: Long = 0L

    /** 本次认证是否走 DK 新钥匙（老钥匙才需要 uid11，落盘同位只在老钥匙路径做）。 */
    @Volatile private var authUsesNewKey: Boolean = false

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

    /**
     * ★ sim（模拟器巡检专用，见 [com.qinl.car.pub.SimHooks]）：伪造一份「直连会话刚收到 0x3D」。
     *   只允许 WebBridge.simCondition 调用 —— 真实链路里这个缓存由收帧处（4224 行）自己更新。
     */
    @JvmStatic
    fun simInjectCondition(st: CarConditionStatus, now: Long) {
        lastCarCondition = st
        lastCarConditionAt = now
    }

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
     * ★★★ 3.24.28（用户 2026-11-18 截图：解锁就上电报「上一条控车指令还在写帧」）：
     * 控车链路是否正忙（占着 [cmdBusy]）。
     *
     * 为什么要对外暴露：[sendCommandNoWait] 写帧成功后还要
     * `delay(gapMs)`（260ms）才在 finally 里释放。而「解锁即上电」的调用点
     * 恰好在解锁帧刚写出就执行 ⇒ 上电帧必撞 busy 必失败。
     * 调用方拿到 true 就延后重试，而不是硬撞。
     */
    fun isCtrlBusy(): Boolean = cmdBusy.get()

    /**
     * ★ 3.20.75 补丁：上一笔**成功**写出的时刻（`System.currentTimeMillis`）。
     *   用于写通道空闲门（见 [WRITE_IDLE_MS]）—— 控车帧只有在距上一笔满 [WRITE_IDLE_MS] 才写，
     *   根治「上一帧还占着 GATT 就写下一帧」。
     */
    @Volatile private var lastWriteAt = 0L

    /**
     * ★★★ 3.24.34（用户 2026-11-18 diag-20261118-212109「不能自动锁车」）：
     * 最近一次收到**车机控车回执（0x24）**的时刻。联动链用它判「整链期间车机有没有吭过声」：
     * 链跑完全程 0 回执 = 链路半死（连接还挂着、RSSI 是本地读数、但空口早就送不出包），
     * 复核不再走 3/6/10/15/21s 全程退避，3s 首采没确认就立即云端补发。
     * 现场：21:18:50 三帧写出全无回执，2 秒后 status=8 断开；云端复核等满 21s 才补发。
     */
    @Volatile var lastCtrlAckAt: Long = 0L
        private set

    /** t0 之后有没有收到过任何控车回执（见 [lastCtrlAckAt]）。 */
    fun ctrlAckSince(t0: Long): Boolean = lastCtrlAckAt > t0

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.23.93（用户 2026-11-16 诊断包 diag-20261115-143346）

       ## 现场：联动链里锁车帧 3 次重试全被栈拒收
       ```
       14:32:22 [直连] >> 控车帧(不等回执) 20B 5bb51f…   ← 熄火 cmd=0x08 写成功
       14:32:23 [直连] → 控车(不等回执) cmd=0x07 …        ← 锁车，隔了 260ms(SEND_GAP)+40ms
       14:32:23 ⚠ 控车帧(不等回执) write=false（第 1/3 次）通道被上一帧占着
       14:32:23 ⚠ …（第 2/3 次）
       14:32:23 ⚠ …（第 3/3 次）
       14:32:23 自动锁车：锁车 失败：控制帧没写出去
       ```
       关窗帧补等 154ms 后同样 3 次全失败。累计 480ms 通道都没放开。

       ## 根因：`lastWriteAt` 记的是**调用时刻**，不是**空口发完时刻**
       `writeCharacteristic()` 返回 true 只代表"交给栈队列了"。NO_RESPONSE 也是异步写，
       真正发完会回调 `onCharacteristicWrite`。弱信号（-88 dBm）下 20B 帧要多次空口重传，
       这个回调可能 300~600ms 才来 —— 而原来唯一的间隔保护是 `SEND_GAP_MS(260) + WRITE_STEP_MS(40)`
       和"距上一笔满 200ms"两道**猜出来的时间门**，一样挡不住。

       ⇒ 现在按**回调**串行化：写之前先等上一笔的 `onCharacteristicWrite` 到（上限
         [WRITE_CB_WAIT_MS]），到了就立刻走 —— 强信号下只等几毫秒，体感零变化。
       ⚠ 有 ROM 对 NO_RESPONSE 不回这个回调（Android 文档说会，实际有例外）。
         所以加了自适应降级：连续两次等满超时，就判定"本机不回调"，之后不再等（回到时间门）。
       ══════════════════════════════════════════════════════════════════════ */

    /** 已调用 `writeCharacteristic`、还没收到 `onCharacteristicWrite` 的笔数。 */
    private val writeCbLock = Object()
    private var writeCbPending = 0
    /** 本机是否压根不回 `onCharacteristicWrite`（连续两次等满超时后置 true）。 */
    @Volatile private var writeCbDead = false
    private var writeCbTimeouts = 0

    /**
     * 等"上一笔写真正离开栈队列"。
     *
     * @return true = 等到了（通道确认空闲）；false = 超时（或本机不回调，靠时间门兜底）
     */
    private fun waitWriteCbIdle(maxMs: Long): Boolean {
        if (writeCbDead) return false
        val t0 = System.currentTimeMillis()
        var timedOut = false
        var stillPending = false
        synchronized(writeCbLock) {
            while (writeCbPending > 0) {
                val left = maxMs - (System.currentTimeMillis() - t0)
                if (left <= 0L) {
                    timedOut = true
                    stillPending = writeCbPending > 0
                    break
                }
                try { writeCbLock.wait(minOf(left, 40L)) } catch (_: InterruptedException) { return false }
            }
        }
        if (timedOut && stillPending) {
            /* 等满了还没回调 —— 再给一次机会，连续两次就认定本机不支持，永久降级。 */
            writeCbTimeouts += 1
            if (writeCbTimeouts >= 2) {
                writeCbDead = true
                AppLog.add("[直连] ⚠ onCharacteristicWrite 连续 ${writeCbTimeouts} 次等满 ${maxMs}ms 未回调 → 本机不回调，退回时间门")
            }
            return false
        }
        if (!timedOut) writeCbTimeouts = 0
        return !timedOut
    }

    /**
     * 车控帧计数器（DATA 里的 counter，BE16）。
     *
     * ★★★ 3.20.64（用户 2026-10-30「counter 改成进程级单调递增，不在认证时归 1」）：
     *
     * **进程级单调递增** —— 本类是个 `object`，这一份就是全进程唯一的计数器：
     *   · 进程启动 = 1，之后每发一帧 +1，**永不回退**；
     *   · 认证成功不重置、断线重连不重置、重新 `connectGatt` 也不重置；
     *   · 只在 BE16 到顶（65535）后回到 1 —— 一天几十帧，跑满要两年多，
     *     且回到 1 只可能撞上"上一轮的第 1 帧"，那时会话早已换了 carRnd，车端不会误判重放。
     *
     * 为什么不按会话归 1（旧行为）：车端用它防重放，而**会话边界并不总在车端的预期里** ——
     *   我们这边一次"重认证"可能还没让车端真的换会话（车机自己保留 carRnd 时），
     *   此时 counter 归 1 就等于把刚用过的号重发一遍 ⇒ 车机判重放、直接吞掉这一帧，
     *   现象是"日志写着写帧成功，车一点反应都没有"。进程内一直往上走没有这个风险。
     */
    private val ctrlCounter = java.util.concurrent.atomic.AtomicInteger(1)

    /**
     * 取一个 counter（返回本次要用的号，同时把下一个准备好）。
     * 单调递增；BE16 满 65535 后回绕到 1（见 [ctrlCounter] 说明）。
     */
    private fun nextCtrlCounter(): Int {
        while (true) {
            val n = ctrlCounter.get()
            val nv = if (n >= 0xFFFF) 1 else n + 1
            if (ctrlCounter.compareAndSet(n, nv)) return n
        }
    }

    /**
     * ★★★ 3.20.33：**车机会话被作废的最近时刻**（0 或很久以前 = 会话健康）。
     *
     * diag-20261027-121629（PLATE_0004，DK 新钥匙）实证：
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

    /* ★★★ 3.21.30：本次连接内「认证失败 → 同连接重跑」的次数。
       和 [reauthStreak] 分开计：那个是「车机作废了会话」，这个是「认证根本没跑完」。
       两者互不干扰，各自有上限，避免任何一条路径无限自旋。 */
    @Volatile private var authSameLinkStreak: Int = 0

    /* ★★★ 3.22.12：「静默保持」已经跑了几轮（认证额度用完后的定时重试）。
       每轮 = 不发认证帧、只保持链路采样 5 秒，然后重试一次认证。
       认证成功 / 断开 / 会话重启 一律清零。 */
    @Volatile private var authHoldRounds: Int = 0

    /* ★★★ 3.23.6（用户 2026-11-13「1改 2改 2轮」）：
       **老钥匙版本帧连续几轮「发出去、车机一个字节都不回」。**

       为什么要单独计：版本帧是老钥匙流程的第一步（唤醒①② → 版本帧 → KA → 用户ID → 口令）。
       车机的唤醒状态机在收到重复的 `5aa5d50000f5fa` 时不保证复位 ——
       在同一条连接上重跑，往往就是 36 轮空转（diag-20261111-085123：
       版本帧超时 36 次只成功 1 次；diag-20261106-120111：304 次只成功 7 次）。
       而换一条新连接（车机重新走一遍唤醒）成功率明显更高。

       所以【3.24.15 起：1 轮】版本帧首次没应答就不再同连接重跑，直接断开重建。
       ★ 依据（PLATE_0032 / 3.24.02 六百行）：304 次版本帧超时只换来 90 次开始 / 18 次通过，
         同连接重跑那一轮几乎全废，纯粹白占 1.6s × N，解锁被拖成「罚站」。
         原厂 so 的节奏是「醒够了再发」（唤醒①→② 200ms），不是「发不动就在原地多喊几遍」。
       认证成功 / 换客户端 一律清零（见 [onAuthSucceeded] 与 [openGatt] 的复位处）。 */
    @Volatile private var legacyVerTimeoutStreak: Int = 0
    private val legacyVerTimeoutMax: Int = 1

    // ── 定时任务 ──
    private var pollTask: Runnable? = null
    private var aliveTask: Runnable? = null
    /** ★ 3.24.69：空闲兜底保活任务（见 [IDLE_KEEPALIVE_MS]）。 */
    private var idleKaTask: Runnable? = null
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
     * ★★★ 3.24.42（用户 2026-11-19「认证成没成功，我们自己不知道吗？等认证成功之后再发」）：
     *   **按认证状态等，不是拍时间阶梯。**
     *
     *   链路自己会告诉我们结果 —— **认证成功/失败都是明确事实**（[BleAuthSession] 回调
     *   `ok` + detail），这里直接消费 [authVerdictSeq] 发布的判决：
     *     · [Phase.LIVE]（= 认证回调 ok=true 后 setPhase）→ 立刻可发；
     *     · 判决 hard（[isHardAuthFail]：凭据/钥匙本身不对）→ 当场放弃，让调用方转云端；
     *     · 判决 soft（`…超时…无车机应答` 这类丢帧）→ 链路自己会同连接重跑，继续等；
     *     · [Phase.AUTHING]/[CONNECTING]/[DISCOVERING] = 还在推 → 继续等；
     *     · 车机把会话拉黑（`lastSessionRevokedAt` 更新）→ 不等了；
     *     · `authFailStreak >= 6` 且已退回 WAIT_RETRY = 软失败也耗尽了 → 不等了；
     *     · 未运行 / 蓝牙关 / IDLE 超 3s 宽限 → 不等了。
     *
     *   [maxMs] 只是安全绳（正常靠上面的状态退出），防止极端情况无限挂住调用方。
     *
     *   ⚠ 只在**手动**路径调用。自动解锁/联动链/门把手仍用固定 6s：
     *     它们等不到就该立刻转云端，多等等于把自动解锁拖死。
     */
    suspend fun awaitLiveForSend(maxMs: Long = MANUAL_AUTH_WAIT_MAX_MS): Boolean {
        if (isLive()) return true
        if (!enabled || btOff) return false
        val t0 = System.currentTimeMillis()
        val rev0 = lastSessionRevokedAt
        var seenVerdict = authVerdictSeq
        nudgeReconnect("手动指令：等认证完成")
        var lastNudgeAt = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < maxMs) {
            if (isLive()) return true
            if (!enabled || btOff) return false
            if (lastSessionRevokedAt > rev0) {
                AppLog.add("[直连] 等认证期间车机明确拒绝（SessionRevoked）→ 不再等，让调用方转云端")
                return false
            }
            // ★ 3.24.42：**直接消费认证判决** —— 成功/失败都由 BleAuthSession 明确给出，
            //   不靠秒表也不靠猜。硬失败当场走人；软失败（丢帧）继续等它同连接重跑。
            if (authVerdictSeq != seenVerdict) {
                seenVerdict = authVerdictSeq
                if (phase == Phase.LIVE) return true
                if (authVerdictHard) {
                    AppLog.add("[直连] 等认证中止：车机明确判失败（${authVerdictDetail}）→ 重试也没用，让调用方转云端")
                    return false
                }
                AppLog.add("[直连] 认证这一轮失败（${authVerdictDetail}）→ 属丢帧类，链路正在重跑，继续等")
            }
            when (phase) {
                // ★ 3.24.42：IDLE = 让路中/已停用。给 3 秒宽限 —— nudgeReconnect 走 handler.post，
                //   首轮检查时 connect 可能还没落地；真·停滞（让路期）3 秒内必然仍是 IDLE。
                Phase.IDLE -> if (System.currentTimeMillis() - t0 > 3_000L) {
                    AppLog.add("[直连] 等认证中止：链路处于 IDLE（让路/未启用），催连 3s 无反应 → 转云端")
                    return false
                }
                Phase.WAIT_RETRY -> {
                    // 静默保持 6 轮也救不回来 ⇒ 链路已判废，再等只是空耗
                    if (authFailStreak >= 6) {
                        AppLog.add("[直连] 等认证中止：连续失败 ${authFailStreak} 次、静默保持已耗尽 → 转云端")
                        return false
                    }
                    // 普通断线重连：把退避掐掉，让它立刻重来（人就在车边，没必要等退避闹钟）
                    val now = System.currentTimeMillis()
                    if (now - lastNudgeAt >= 5_000L) {
                        lastNudgeAt = now
                        nudgeReconnect("手动指令：断线重连中，催一把")
                    }
                }
                else -> {}
            }
            kotlinx.coroutines.delay(120L)
        }
        AppLog.add("[直连] 等认证超过 ${maxMs / 1000}s 安全上限 → 放弃（${statusText()}）")
        return isLive()
    }

    /**
     * ★★★ 3.24.42（用户 2026-11-19「蓝牙长连接未就绪（连接中…）· 6.1s」）：
     *   手动指令等认证的**安全绳**：正常靠 [awaitLiveForSend] 里的状态退出，
     *   这个上限只防"状态一直不落地"的极端情况（静默保持本身 6 轮 ≈ 30s）。
     */
    private const val MANUAL_AUTH_WAIT_MAX_MS = 45_000L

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
     * ★★★ 3.20.82：**会话是否被 start() 拉起** —— 界面三态判定的前提。
     *
     * 没起来（未绑定车机 / 只用广播认车）时，[LinkTruth] 退回旧的 RSSI 口径；
     * 起来了就只认 ATT 层的三条硬证据，不再拿「有没有广播 RSSI」判生死。
     */
    fun isEnabled(): Boolean = enabled

    /**
     * ★★★ 3.20.82：**autoConnect 客户端是否已向控制器登记**（= 白名单里有没有这台车）。
     *
     * 语义只看 `gatt != null`：`closeGatt()` 是唯一置空点，而它只在「让路给签名链路 /
     * 服务停止 / 客户端失效重建」时调用。所以「有对象但没连上」= 登记着、安静等车，
     * 正是界面要显示的「已登记白名单待命」。
     */
    fun hasClient(): Boolean = gatt != null

    /**
     * ★★★ 3.21.04：**距离最后一次「活证据」已经过去多久**（ms）。
     *
     * 活证据 = RSSI 读数 / notify 收帧 / ATT 应答 / 连接建立，取最新那个。
     * 从没有过任何证据（刚启动、车一直不在）返回 [Long.MAX_VALUE]。
     *
     * 给 BleScanService 的主循环判「要不要为这台车保留一路低频扫描」：
     * 连着的时候车机不广播、扫了也白扫；断开久了恰恰需要靠广播把「人车是否在场」
     * 这件事找回来 —— 否则 App 对车完全失明（现场 96% 的判定帧都是 `源=无`）。
     */
    fun quietForMs(): Long {
        val last = maxOf(lastAliveAt, lastAttAt, lastConnectedAt)
        if (last <= 0L) return Long.MAX_VALUE
        return (System.currentTimeMillis() - last).coerceAtLeast(0L)
    }

    /**
     * ★★★ 3.21.04（用户 2026-11-04「大量人在车边却显示待命」）：**扫描命中本车 ⇒ 立刻推连接**。
     *
     * ## 为什么必须有这个入口
     *   已绑定车机后广播扫描被整条停掉（3.16.70），连接这件事只剩 autoConnect 托管一条路。
     *   托管在息屏/Doze/国产 ROM 后台限权下**不落地**（3.20.46 注释里的实测：亮屏立刻 status=0，
     *   息屏 12s 零回调），于是：人在车边 → 没有人发现车 → 没有任何连接动作 →
     *   phase 永远 WAIT_RETRY → 界面因为 `hasClient()` 为真而永远显示「待命」。
     *
     *   本方法把「广播里出现了这台车」当成**最硬的在场证据**（真身 MAC 已在上游校验过），
     *   用它去驱动连接。语义上等价于运动唤醒，但精确得多：运动只说明人在动，
     *   广播命中说明**车就在射频范围内**。
     *
     * ## 动作（都不打扰正在进行的连接，也不重建客户端）
     *   · `gatt == null` → [openGatt] 干净建连；
     *   · 已有客户端     → 掐掉退避，立刻 [reconnectFire]。
     *
     * ⚠ **不做 close+open 重建**：微动解锁要求 `isLive()`，重建窗口会把正在按把手的
     *   用户挡在门外（用户 2026-11-04 明确要求「不能影响微动」）。
     *
     * @param rssi 命中那一帧的 RSSI（只用于日志，判定不在这里做）
     */
    fun onCarDiscovered(rssi: Int) {
        if (!enabled || btOff) return
        // ★★★ 3.21.20：**先记"车在射频范围"这条硬证据**（不受 inFlight 影响）。
        //   reconnectFire / openGatt 的挂死分支都靠它决定"重建还是安静等"。
        lastCarSeenAt = System.currentTimeMillis()
        lastCarSeenRssi = rssi
        try {
            handler.post {
                if (!enabled || btOff) return@post
                lastCarSeenAt = System.currentTimeMillis()
                lastCarSeenRssi = rssi
                val p = phase
                // 正在连接/认证 ⇒ 绝不插一脚（车机只接受一条 BLE 连接，踢自己等于从头再来）
                if (p == Phase.LIVE || inFlight()) return@post
                val now = System.currentTimeMillis()
                if (now - lastDiscoverNudgeAt < DISCOVER_NUDGE_GAP_MS) return@post
                lastDiscoverNudgeAt = now
                reconnectFail = 0
                val g = gatt
                if (g == null) {
                    AppLog.add("[直连] 📡 扫描命中本车（${rssi}dBm）→ 当前无客户端，直接建连")
                    openGatt()
                    return@post
                }
                // ★★★ 3.21.20（用户 2026-11-04「广播采样都有，为什么连不上」）——
                //   **扫描命中 = 车此刻就在射频范围，这是最硬的在场证据，必须立刻用它建连。**
                //
                //   3.21.04~3.21.19 这里只做「掐掉退避 → post reconnectFire」，而 reconnectFire
                //   在 WAIT_RETRY + 有对象时走的是"保留客户端纯等托管自愈" ⇒ 实际一个连接请求
                //   都没发出去。现场 59 次「扫描命中本车」、0 次连接，就是这么来的。
                //
                //   主动连接模式下，命中即重建（旧对象无论如何都已失败）。节流 2 秒防风暴；
                //   rebuildClient 立刻把 phase 置 CONNECTING，下一次命中会被 inFlight() 挡掉。
                val stuck = if (waitSinceAt > 0L) now - waitSinceAt else 0L
                AppLog.add(
                    "[直连] 📡 扫描命中本车（${rssi}dBm）→ 车就在附近，销毁重建并发起主动连接" +
                        "（原状态 $p｜已 ${stuck / 1000}s 连不上）"
                )
                rebuildClient("扫描命中本车 ${rssi}dBm")
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.20.82：是否正处在**给外部签名链路让路**的窗口内（[pausedUntil]）。
     *
     * 让路期 `closeGatt()` 真把客户端销毁了，[isLive] / [isConnected] 都会是 false；
     * 但那不是「断了」，是「暂时借出去」—— 界面必须显示「待命」而不是「未连接」，
     * 否则每次控车让路环就灰一下（3.20.16 的整版回滚就是栽在这里）。
     */
    fun isYielding(): Boolean = System.currentTimeMillis() < pausedUntil

    // ══════════════════════════════════════════════════════════════════════
    // 系统蓝牙开关（3.20.68）
    //
    // 用户 2026-10-30：「现在用户手动开起来牙和关闭蓝牙。能不能自动唤醒？」
    // 改之前：全工程 grep ACTION_STATE_CHANGED 零匹配 ⇒ 用户关一次蓝牙，如果系统没回调
    // 断开（autoConnect=true 的托管连接经常不回调），phase 会永远停在 LIVE，
    // reconnectFire 按 LIVE 收工、nudgeReconnect 也早退、20 分钟兜底也写在 reconnectFire 里
    // ⇒ 三条自愈路一起断，只能杀进程。以下三个方法就是补这个洞。
    // ══════════════════════════════════════════════════════════════════════

    /** 系统蓝牙当前是否被关着（给状态文案 / 诊断用）。 */
    fun isSystemBluetoothOff(): Boolean = btOff

    /**
     * ★★★ **系统蓝牙被关掉了**（`STATE_TURNING_OFF` / `STATE_OFF`）。
     *
     * 这里只做一件事：**把 phase 从 LIVE 里拽出来**，并打上 [btOff] 标记、停掉连接请求。
     * 不重建、不 close —— 蓝牙关着的时候建什么都连不上，等 [onSystemBluetoothOn] 来处理。
     *
     * 为什么必须显式改 phase：蓝牙关闭时系统直接销毁 GATT client，托管连接（autoConnect=true）
     * **通常不会回调 `onConnectionStateChange`**，我方 phase 就冻结在 LIVE 上。而
     * `setPhase(LIVE)` 那一刻已经把 reconnectFire 从 handler 里摘掉了 ⇒ 定时器再也不会跑，
     * 连 20 分钟兜底都没机会触发。
     */
    fun onSystemBluetoothOff() {
        btOff = true
        val old = phase
        reconnectFail = 0
        // ★★★ 3.21.14（用户 2026-11-04「关闭蓝牙再打开后会一直待命，信号稀稀拉拉，需要断联一次才好」）：
        //   蓝牙一关，这条链路的**一切证据全部作废** —— RSSI、ATT、连接建立时间统统清 0。
        //   不清的后果：重开后 quietForMs() 还是按"几分钟前"算（< 120s），
        //   界面据此判定 STANDBY ⇒ 显示「待命」；可链路其实早就没了。
        //   这与"待命 = 已登记白名单、安静等车"的语义也矛盾：蓝牙都关了，控制器白名单也没了。
        resetLinkEvidence()
        if (!enabled) {
            AppLog.add("[直连] ⌁ 系统蓝牙被用户关闭（会话未启动，无需处理）")
            return
        }
        setPhase(Phase.WAIT_RETRY)
        handler.removeCallbacks(reconnectFire)
        handler.removeCallbacks(btOnSelfCheck)
        // 慢轮询保活：广播万一被系统吞了，这里还能自己发现"蓝牙已经回来了"
        handler.postDelayed(reconnectFire, BT_OFF_POLL_MS)
        AppLog.add(
            "[直连] ⌁ 系统蓝牙被用户关闭（原状态 $old → WAIT_RETRY）" +
                "→ 停止一切连接请求，等蓝牙重新打开后自动重建"
        )
    }

    /**
     * ★★★ 3.21.14：**把「这条链路还活着」的所有证据清零**。
     *
     * 只在"外部确定性事件"上调用（系统蓝牙关/开、会话停止）。
     * 清掉之后 [quietForMs] 返回 `Long.MAX_VALUE` ⇒ 界面如实显示「未连接」，
     * 而不是拿几分钟前的旧时间戳硬撑一个「待命」。
     *
     * ⚠ 顺带重置微动判定的跨会话状态：蓝牙断过一轮，两帧之间的"成对"关系不再成立。
     */
    private fun resetLinkEvidence() {
        rssi = INVALID_RSSI
        lastAliveAt = 0L
        lastAttAt = 0L
        attPendingAt = 0L
        lastConnectedAt = 0L
        lastDropAt = 0L
        waitSinceAt = 0L
        hangLogged = false
        try { com.qinl.car.pub.MicroSwitchGate.reset() } catch (_: Throwable) {}
    }

    /**
     * ★★★ **系统蓝牙重新打开了**（`STATE_ON`）—— 立刻重建客户端，不等退避、不等别人来催。
     *
     * ## 为什么必须重建，而不是"让它自己连"
     * 蓝牙关闭那一刻，系统把这条 GATT client 连同**控制器白名单里的登记**一起清掉了。
     * 手里那个 [gatt] 是死对象：`connect()` 只会得到 133 或者毫无反应。
     *
     * ## 这跟"永不按定时器销毁客户端"不冲突
     * 那条铁律针对的是「车不在范围时重建 ⇒ 白名单登记被删 ⇒ 车出现也不会自动连」。
     * 而"系统蓝牙被关了"是**确定性的、有确凿外部依据的**失效 —— 旧 client 已经没了，
     * 新建是唯一出路，也正是官方 App 在蓝牙重开后做的事。
     *
     * ## 退避全清
     * 蓝牙刚被打开，用户就在手机边上（多半正要上车）。退避阶梯（30s→2min→5min→15min）
     * 在这里只会让"用户开了蓝牙还得等两分钟才能解锁"，所以从零开始。
     */
    @SuppressLint("MissingPermission")
    fun onSystemBluetoothOn(ctx: Context) {
        val wasOff = btOff
        btOff = false
        if (!enabled) {
            // 蓝牙关着的时候 start() 在 adapter 检查处直接 return（enabled=false）⇒ 从这里真正启动
            AppLog.add("[直连] ⌁ 系统蓝牙已打开 → 会话此前未启动，现在启动")
            start(ctx)
            return
        }
        AppLog.add(
            "[直连] ⌁ 系统蓝牙已打开" + (if (wasOff) "" else "（未收到关闭广播，按失效处理）") +
                "→ 重建客户端（旧 client 随蓝牙关闭被系统销毁，白名单登记已失效）"
        )
        // ★ 3.21.14：重开 = 从零开始。旧证据一律作废，否则界面拿旧时间戳显示「待命」。
        resetLinkEvidence()
        reconnectFail = 0
        authFailStreak = 0
        discoFailStreak = 0   // ★ 3.20.84：蓝牙重开 = 客户端重建，跨连接失败计数一并归零
        nudgeCount = 0
        lastNudgeAt = 0L
        handler.removeCallbacks(reconnectFire)
        rebuildClient("系统蓝牙重新打开")
        // ★★★ 3.21.14（用户「需要断联一次才好」）：**把"手动断联一次"自动化。**
        //   现场：重开蓝牙后界面一直「待命」、信号稀稀拉拉，用户手动断开再连一次就正常。
        //   根因是蓝牙刚就绪时那次 `connectGatt` 常常不落地（Android 在广播 STATE_ON 之后
        //   仍可能返回一个永远不回调的 client；本轮日志里 218 次 connectGatt / 0 回调就是这个）。
        //   ⇒ 8 秒后自检：还没 LIVE 就再 close+open 一次 —— 与用户手动断联做的动作完全一致，
        //     最多两次（8s / 18s 后），之后交回常规重连，不再插手。
        btOnCheckCount = 0
        scheduleBtOnSelfCheck(BT_ON_CHECK_MS)
    }

    /** 蓝牙重开后自检计数（0 = 没在自检）。 */
    private var btOnCheckCount = 0
    private const val BT_ON_CHECK_MS = 8_000L

    private fun scheduleBtOnSelfCheck(delayMs: Long) {
        handler.removeCallbacks(btOnSelfCheck)
        handler.postDelayed(btOnSelfCheck, delayMs)
    }

    /**
     * ★ 3.21.14：蓝牙重开后的自检 —— 「断开再连一次」的自动化。
     * 只有在**既不是 LIVE、也没有任何活证据**时才重建；一旦连上就收手。
     */
    private val btOnSelfCheck = object : Runnable {
        override fun run() {
            if (!enabled) return
            // 广播顺序在个别 ROM 上会抢跑（STATE_ON 到了、adapter.isEnabled 还是 false）⇒ 自己再确认一次
            val ad = try {
                (appCtx?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            } catch (_: Throwable) { null }
            if (ad == null || !ad.isEnabled) {
                if (btOnCheckCount < 2) scheduleBtOnSelfCheck(4_000L)
                return
            }
            btOff = false
            if (phase == Phase.LIVE && !liveEvidenceStale()) {
                AppLog.add("[直连] ⌁ 蓝牙重开后自检：已恢复 LIVE" +
                    if (btOnCheckCount > 0) "（第 ${btOnCheckCount} 次重建后成功）" else "")
                btOnCheckCount = 0
                return
            }
            if (btOnCheckCount >= 2) {
                AppLog.add("[直连] ⌁ 蓝牙重开后自检：重建 2 次仍未恢复（phase=$phase）→ 交回常规重连")
                btOnCheckCount = 0
                return
            }
            btOnCheckCount++
            AppLog.add(
                "[直连] ⌁ 蓝牙重开后 ${BT_ON_CHECK_MS / 1000}s 仍未恢复（phase=$phase，quiet=" +
                    "${quietForMs().let { if (it == Long.MAX_VALUE) "从未" else "${it / 1000}s" }}）" +
                    " → 再重建一次客户端（等价于用户手动断联一次，第 $btOnCheckCount/2 次）"
            )
            reconnectFail = 0
            handler.removeCallbacks(reconnectFire)
            rebuildClient("蓝牙重开后自检未恢复 #$btOnCheckCount")
            scheduleBtOnSelfCheck(if (btOnCheckCount == 1) 10_000L else 20_000L)
        }
    }

    /**
     * ★★★ **自称 LIVE，却已经 [LIVE_STALE_MS] 没有任何活证据** —— 判它是假 LIVE。
     *
     * 活证据只看两个不依赖车机应用层的东西：`readRemoteRssi` 成功回调（本地控制器直接回，
     * 500ms 一次）、收到合法下行帧。老钥匙车认证后车机静默但 RSSI 照样能读，
     * 所以 90 秒一个都没有在物理上只能是链路已经死了（典型成因：系统断了不回调）。
     *
     * 保守边界：三个时间戳全为 0（从没有过证据）时**返回 false**，不动手 —— 宁可少救一次，
     * 也不对一条可能刚好在 90 秒窗口里安静的活连接开刀。
     */
    private fun liveEvidenceStale(): Boolean {
        val now = System.currentTimeMillis()
        val last = maxOf(lastAliveAt, lastAttAt, lastConnectedAt)
        return last > 0L && now - last > LIVE_STALE_MS
    }

    /**
     * ★★★ 3.20.80：**外部信号（人车在场）驱动的重挂** —— 只 `connect()`，不 close、不新建。
     *
     * 改造前这里叫 `requestRebuildIfStuck`：外部信号 + 卡了 30s ⇒ closeGatt()+openGatt()。
     * 但它解决的是"登记八成废了"，代价是**确定性地把登记删一次**——而这台机器上
     * 重新登记在息屏/Doze 下并不一定落地（diag 218 次 connectGatt / 0 回调）。
     * 既然目标是「让 autoConnect 一直活着」，那就只做无破坏的那一半：
     * 在同一个对象上再 `connect()` 一次（等价于重新挂进 accept list，clientIf 不变）。
     *
     * 唯一还会销毁客户端的场合在 [rebuildClient] 的调用点，全部是系统级事件。
     */
    private fun rearmIfStuck(why: String) {
        if (gatt == null) return
        val since = waitSinceAt
        if (since <= 0L) return
        val now = System.currentTimeMillis()
        val stuckMs = now - since
        if (stuckMs < STUCK_REBUILD_MS) return
        // 退避：走路时运动唤醒会连着来，没有这道闸就等于"跟着步频反复戳客户端"。
        // ★ 3.21.20：阶梯 30s/2min/5min/15min → **5s/20s/60s/5min**。
        //   主动连接一次只要 1~2 秒，失败也立刻有 133；旧阶梯是给"托管等车"定的，
        //   现在它会让"人已经站在车边"白等 2 分钟。
        val cooldown = when {
            nudgeCount <= 0 -> 5_000L
            nudgeCount == 1 -> 20_000L
            nudgeCount == 2 -> 60_000L
            else -> 300_000L
        }
        if (now - lastNudgeAt < cooldown) return
        nudgeCount++
        rebuildClient("外部信号「$why」｜已 ${stuckMs / 1000}s 连不上")
    }

    /**
     * ★★★ 3.21.20：**"重挂登记"在主动连接模式下已无意义** —— 保留入口只为兼容调用点。
     *
     * 旧语义（autoConnect=true）：在同一个 BluetoothGatt 上再 `connect()` 一次 = 重新挂进
     * 控制器 accept list，对象/clientIf 不变，所以"不销毁"是优点。
     *
     * 新语义（autoConnect=false）：`connect()` 就是一次主动连接请求，而走到这里的对象
     * 已经被判过失败（WAIT_RETRY）。对一个可能已死的 clientIf 反复 connect() 正是
     * 3.16.89 那个"自己踢自己"的死循环。所以这里直接交给 [rebuildClient]：销毁 → 新建 → 连。
     */
    private fun rearmRegistration(why: String) {
        if (gatt == null) return
        if (phase == Phase.LIVE || inFlight()) return
        lastNudgeAt = System.currentTimeMillis()
        nudgeCount++
        rebuildClient("重挂登记（$why）")
    }

    /**
     * 销毁并新建 GATT 客户端。
     *
     * ⚠ 3.20.80 起**只有系统级事件能走这里**：蓝牙被重开（旧 client 已被系统销毁）、
     * 换 MAC、会话停止、[yieldToExternal] 交出车机唯一连接槽。任何"连不上/等太久"的判据
     * 一律只走 [rearmRegistration]。
     */
    private fun rebuildClient(why: String) {
        lastNudgeAt = System.currentTimeMillis()
        reuseSinceAt = 0L
        reuseWaitLogged = false
        hangLogged = false
        closeGatt()
        openGatt()
        AppLog.add(
            "[直连] ↻ 销毁并新建客户端（$why）→ 累计第 $clientDestroyCount 次" +
                "｜autoConnect=false：每次都按当前地址主动连，不依赖控制器白名单"
        )
    }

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
        // ★ 3.24.39：显式催连 = 用户/系统级动作（发指令、亮屏、运动唤醒）⇒ 静止闸放行 2 分钟
        stillBypassUntil = System.currentTimeMillis() + STILL_BYPASS_MS
        try {
            handler.post {
                if (!enabled) return@post
                // ★ 3.20.68：蓝牙关着，催也没用（只会白刷一行日志 + 白建一次死 client）
                if (btOff) return@post
                val p = phase
                // ★★★ 3.20.68：**LIVE 不再无条件早退**。
                //   蓝牙被关掉时系统通常不回调断开，phase 会冻结在 LIVE；老写法在这里直接 return，
                //   于是"人走到车边"这条最可信的自愈路也断了。现在用活证据判真假 LIVE。
                if (p == Phase.LIVE) {
                    if (!liveEvidenceStale()) return@post
                    val now = System.currentTimeMillis()
                    val cd = when {
                        nudgeCount <= 0 -> STUCK_REBUILD_MS
                        nudgeCount == 1 -> 120_000L
                        nudgeCount == 2 -> 300_000L
                        else -> 900_000L
                    }
                    if (now - lastNudgeAt < cd) return@post
                    // ★★★ 3.20.80：假 LIVE ⇒ **只断开、不销毁**。close() 会把登记删掉，
                    //   而这正是「车在旁边却连不上」的根因；disconnect 之后托管登记还在，
                    //   reconnectFire 在复用窗口里补一次 connect() 就能把车重新挂上。
                    AppLog.add(
                        "[直连] 🏃 运动唤醒（$reason）｜phase 自称 LIVE 但 ${LIVE_STALE_MS / 1000}s " +
                            "无 RSSI/notify/ATT → 判链路已死，断开交还托管（**不销毁客户端**）"
                    )
                    lastNudgeAt = now
                    nudgeCount++
                    setPhase(Phase.WAIT_RETRY)
                    detachKeepAlive()
                    scheduleReconnect()
                    return@post
                }
                if (p == Phase.CONNECTING || p == Phase.DISCOVERING || p == Phase.AUTHING) {
                    return@post
                }
                AppLog.add("[直连] 🏃 外部信号（$reason）→ 掐掉退避，立即重连（原状态 $p）")
                reconnectFail = 0
                // ★★★ 3.21.20：**外部信号 = 人可能就在车边 ⇒ 立刻发一次主动连接**。
                //   旧写法只是 rearmIfStuck（30s 门槛 + 2 分钟冷却）+ post(reconnectFire)，
                //   而 reconnectFire 在 WAIT_RETRY 走"纯等托管"⇒ 一个请求都不发。
                //   现在主动连接失败立刻有 133，所以这里直接重建，3 秒节流防走路抖动。
                val nowN = System.currentTimeMillis()
                val seenAgo = if (lastCarSeenAt > 0L) nowN - lastCarSeenAt else Long.MAX_VALUE
                // ★★★ 3.21.32：**外部信号不再有任何前置判据，只保留 3 秒节流。**
                //
                //   3.21.31 这里还挂着一道 `carLikelyAround()` —— 要求「60 秒内扫到过广播」。
                //   而绑定后扫描是停的，这道闸恒假，于是运动唤醒（人明明在走）被顶回去：
                //   现场 19:33:40、19:36:26 两次都是这样白醒的。
                //
                //   外部信号（计步 / 亮屏 / 回到前台 / 走到车边要发控车帧）本身就是**最可信的
                //   「人车可能在一起」的证据**，比"有没有收到广播"强得多 —— 它直接来自人。
                //   所以这一路直接连，不再问扫描。
                //
                //   `blindRetryStreak = 0`：人刚动过 ⇒ 阶梯回到第一档（8s），
                //   否则一次失败就把下一次尝试推到 2 分钟后，人已经从车边走过去了。
                if (nowN - lastNudgeAt >= (if (screenOn) 3_000L else 30_000L)) {
                    lastNudgeAt = nowN
                    nudgeCount++
                    blindRetryStreak = 0
                    rebuildClient(
                        "外部信号「$reason」｜" +
                            (if (seenAgo <= CAR_SEEN_FRESH_MS) "${seenAgo / 1000}s 前扫到 ${lastCarSeenRssi}dBm"
                             else "人刚动过，直接连一次")
                    )
                    return@post
                }
                rearmIfStuck("运动唤醒:$reason")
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
        // ★ 3.24.39：锁车链要跑 = 人车就在一处 ⇒ 静止闸放行（否则屏灭+静止时这条链白预热）
        stillBypassUntil = now + STILL_BYPASS_MS
        try {
            handler.post {
                if (!enabled) return@post
                val p = phase
                if (p != Phase.IDLE && p != Phase.WAIT_RETRY) return@post
                AppLog.add("[直连] 🔥 远离确认窗预热 → 掐掉退避，立即重连（原状态 $p）")
                reconnectFail = 0
                // 锁车链要跑说明人车就在一处 ⇒ 长时间连不上就重挂一次（判据同 nudgeReconnect）
                rearmIfStuck("锁车链预热")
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
                // ★★★ 3.21.20：**LIVE 时地址变了不重启会话**。
                //   车机用 RPA，10~20 秒换一次脸（diag-20261104-192541 实测 164 次/63 分钟）。
                //   老写法每次都 stop()+start()：把刚建好的连接连根拔掉，再从头连一次 ——
                //   164 次变更 = 164 次自毁，一次也连不上就是这个原因。
                //   活着的那条链路不关心广播地址；只把字段更新好，等它自然断开时按新地址重连。
                if (phase == Phase.LIVE) {
                    if (!cur.equals(mac, ignoreCase = true)) {
                        AppLog.add("[直连] 车机 MAC 变更 $mac → $cur（当前 LIVE → 只更新地址，不打断活链路）")
                        mac = cur
                    }
                    return
                }
                AppLog.add("[直连] 车机 MAC 变更 $mac → $cur ⇒ 重启会话")
                stop()
            } else {
                // ★ 3.20.46：App 回到前台 / 服务被拉起（亮屏、点开界面、进程被系统唤醒）也是
                //   "人可能就在车边"的外部信号。长时间连不上的话在这里重挂一次登记，
                //   不必等 [REARM_BACKSTOP_MS] 那个 20 分钟兜底。
                rearmIfStuck("前台/服务唤起")
                return
            }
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
            // ★ 3.20.68：蓝牙关着 ≠ 不启动。打上标记，等系统广播 STATE_ON 再由
            //   [onSystemBluetoothOn] 真正 start —— 否则用户关了蓝牙再打开，会话永远不会起来。
            btOff = true
            AppLog.add("[直连] 蓝牙不可用 → 暂不启动（等系统蓝牙打开后自动启动）")
            return
        }
        btOff = false
        mac = m
        enabled = true
        pausedUntil = 0L          // ★ 3.16.77：重启会话时清掉上一轮的让路标记
        reconnectFail = 0
        authFailStreak = 0
        discoFailStreak = 0   // ★ 3.20.84：重启会话 = 从零开始，跨连接失败计数一并归零
        preLiveStreak = 0     // ★ 3.20.85（③）：同上，看门狗强建计数一并归零
        // ★★★ 3.21.32：盲连阶梯只在这里归零（会话级重启 = 全新一轮）。
        //   ⚠ 绝不能在 [resetLinkState] / STATE_DISCONNECTED 里清：
        //     那样每次断开都回到 3 秒档，车不在时就是每 3 秒一次主动连接，白烧电。
        blindRetryStreak = 0
        lastBlindTryAt = 0L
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
        // 重启会话 = 从零开始等（openGatt 里还会再盖一次，这里是为了 stop→start 不继承旧窗口）
        reuseSinceAt = 0L
        reuseWaitLogged = false
        waitSinceAt = 0L
        hangLogged = false
        nudgeCount = 0
        lastNudgeAt = 0L
        setPhase(Phase.CONNECTING)
        AppLog.add("[直连] ▶ 启动（纯直连）｜车机=$m｜autoConnect=false（主动连接）｜信号走 readRemoteRssi")
        openGatt()
    }

    fun stop() {
        if (!enabled) return
        enabled = false
        setPhase(Phase.IDLE)
        stopPoll(); stopAlive(); stopCcrPoll()
        handler.removeCallbacksAndMessages(null)
        pendingOpen = null          // ★ 3.21.52：延迟建连队列一并作废（removeCallbacksAndMessages 已撤，这里清标记）
        zeroStreak = 0
        zeroSleepLogged = false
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
        // ★ 3.21.20：主动连接模式下这个状态的含义变了 —— 不再是"在白名单里等车"，
        //   而是"上一次主动连接失败了，等下一次扫描命中/外部信号再连"。如实说，别再骗人。
        phase == Phase.WAIT_RETRY && gatt != null ->
            "未连上（上次尝试失败 $reconnectFail 次，车靠近会自动重连）"
        phase == Phase.WAIT_RETRY -> "断线重连中（失败 $reconnectFail 次）"
        else -> "空闲"
    }

    /** 当前这条（唯一的）连接指向的车机 MAC；未启动/未绑定返回 ""。 */
    fun currentMac(): String = mac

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
    private fun buildCtrlFrame(cmdCode: Int, n: Int, payload8: ByteArray? = null): Result<Pair<ByteArray, Boolean>> {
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
                // ★★★ 3.21.48（用户 2026-11-06「自学习」）：控车帧必须用**认证实际用过的那一档 uid**。
                //   原来这里固定取候选 0（`firstOrNull()`），而认证侧走 `legacyUidIdx` 轮换：
                //   diag-20261106-120111 里候选 0 的 uid11 报 `isUserInfoAuthPass=40`（车机不认），
                //   换到候选 1 才通过 —— 于是"认证用候选 1、控车却拿候选 0 造帧"，自学习等于白记
                //   （3.21.06 已经把成功档位落盘到 `BLE_UID_GOOD_IDX`，只差这里接上）。
                val cands = login?.first ?: emptyList()
                val pick = if (cands.isEmpty()) 0 else legacyUidIdx % cands.size
                val uid11 = cands.getOrNull(pick).orEmpty()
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
                else WatchBleCrypto.buildCtrlFrame(dkHex, car8, app8, cmdCode, n, payload8)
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
     * ★★★ 3.20.41（用户 2026-10-28「蓝牙不等回执 只发送」）：
     *   **本方法现在没有任何调用方** —— 联动链、自动解锁、手动锁车、前端按钮、卡片/通知/语音、
     *   云端/小爱汇合点全部改走 [sendCommandNoWait]。保留它只为两件事：
     *     · 需要一个"确认版"时还有现成的实现（将来若某动作必须确认执行，别重写一遍）；
     *     · [onCtrlReply] / `ackOkAt` / `expectEcho` 这套回执管道仍在给 [sendCommandNoWait] 用
     *       （迟到回执照样登记，[lastAckOkAt] 给复核缩短等待）。
     *   ⚠ 顺带说明：3.16.77 那条「回执超时 ⇒ 判长连接被回收 ⇒ 主动断开重连」（见下面 838 行）
     *     原本只在本方法里触发，改完之后这条自愈线索不再有输入 —— 链路存活性只剩
     *     2 秒 ATT 巡检 + 车况帧/回执被动纠正（`onCtrlReply` 里 phase 纠正仍然有效）。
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
            val n = nextCtrlCounter()
            // ★ 3.16.85：造帧走唯一实现（buildCtrlFrame），本方法只负责"写帧 + 等回执"。
            val built = buildCtrlFrame(cmdCode, n).getOrElse { return@withContext Result.failure(it) }
            val fr = built.first
            val isLegacy = built.second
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
            // ★ 3.20.75 补丁：控车帧走可重试路径（写通道空闲门 + write=false 重试）
            writeFrame(fr, "控车帧", retryable = true)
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
                    // ★★★ 3.20.46：断开 ≠ 销毁客户端。这条链路大多是**车机把我们踢了**、
                    //   控制器侧托管登记还在，留着对象它 1~2s 就自己连回来（3.16.29 实测 0s 秒回）；
                    //   一 close() 反倒把托管登记注销，只剩自己新建的客户端去跟 Doze 硬碰。
                    setPhase(Phase.WAIT_RETRY)
                    detachKeepAlive()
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
    suspend fun sendCommandNoWait(
        cmdCode: Int,
        gapMs: Long = SEND_GAP_MS,
        confirm: Boolean = true,
        payload8: ByteArray? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        /* ★★★ sim 虚拟写帧（模拟器巡检专用，见 [SimHooks]）：0=真实；1=假成功；2=假失败。
           放在 isLive 之前 —— 模拟器上长连接永远起不来，不 here 直接拦死的话
           解锁/锁车/上电整条执行链（含 onUnlockSent 的 isCtrlBusy 等待）都到不了。
           cmdBusy 照常 compareAndSet → finally 释放 ⇒ busy 碰撞/等待照常发生。 */
        val simFo = SimHooks.frameOk()
        if (simFo != 0) {
            if (!cmdBusy.compareAndSet(false, true)) {
                return@withContext Result.failure(IllegalStateException("上一条控车指令还在写帧，稍后再发"))
            }
            try {
                val d = SimHooks.frameDelayMs()
                if (d > 0) delay(d)
                AppLog.add("[直连] (sim) 模拟控车帧 cmd=0x%02x → %s".format(
                    cmdCode and 0xFF, if (simFo == 1) "成功" else "失败"))
                if (simFo == 1) return@withContext Result.success(Unit)
                return@withContext Result.failure(Exception("(sim) 模拟写帧失败"))
            } finally {
                cmdBusy.set(false)
            }
        }
        if (!isLive()) {
            return@withContext Result.failure(IllegalStateException("直连未就绪（${phase}）"))
        }
        if (!cmdBusy.compareAndSet(false, true)) {
            // ★ 3.20.41：全链路已改「只发送」，这里不再可能是在等回执 —— 文案别再提回执。
            return@withContext Result.failure(IllegalStateException("上一条控车指令还在写帧，稍后再发"))
        }
        try {
            val n = nextCtrlCounter()
            val built = buildCtrlFrame(cmdCode, n, payload8).getOrElse { return@withContext Result.failure(it) }
            val fr = built.first
            val isLegacy = built.second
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
            // ★ 3.20.75 补丁：联动链中间步（熄火/关窗）全部走可重试路径 —— 这正是 11:12:15 丢帧的那条
            val writeAt = System.currentTimeMillis()   // ★ 3.24.43：回填用「写帧起点」
            val wrote = writeFrame(fr, "控车帧(不等回执)", retryable = true)
            if (!wrote) {
                return@withContext Result.failure(
                    Exception("控制帧没写出去（重试 ${WRITE_RETRY_MAX} 次仍失败·链路/通道已失效）")
                )
            }
            // ★★★ 3.21.48：写成功之后挂一个**后台**观察窗（不阻塞、不改返回、不动首发时序）。
            //   正常路径：这里只是起一个协程，`delay(gapMs)` 照旧 ⇒ 调用方耗时零变化。
            //   失败路径：1.2s 无回执 → onPostConfirmMiss → 自学习 + 补发。
            if (confirm) armPostConfirm(cmdCode, writeAt)
            if (gapMs > 0) delay(gapMs)
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            cmdBusy.set(false)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 事后确认 ⇒ 自学习 ⇒ 补发（★ 3.21.48）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 挂一个观察窗。**只起后台协程，立即返回** —— 调用方感知不到任何延迟。
     *
     * 1.2s 内 [onCtrlReply] 把结果投进 [confirmDeferred]；到点没投就判"车机没受理"。
     */
    private fun armPostConfirm(cmd: Int, since: Long) {
        val d = CompletableDeferred<Int>()
        val t0 = System.currentTimeMillis()
        confirmCmd = cmd
        confirmAt = t0
        confirmDeferred = d
        /* ★★★ 3.24.43（用户 2026-11-19 diag-20261119-173500「熄火后直接解锁了」）：
           **回执可能比布防先到。** 本窗在 [writeFrame] 之后才挂，而写帧是异步的、
           车机回包可能比 IO 协程恢复更快 —— 那一刻 [deliverConfirm] 找不到 deferred，
           回执被丢掉，3 秒后反而判「车机无回执 → 判定未执行」→ 同连接重认证 → **补发同一条指令**。
           现场：17:32:26 解锁已回收执（回显=0x05 结果=1），17:32:29 判未执行，17:32:31 又解了一次。
           ⇒ 布防时回填：写帧开始之后登记过的成功回执，直接当命中，不再等。 */
        val okAt = ackOkAt[cmd] ?: 0L
        if (okAt > 0L && okAt >= since) {
            d.complete(1)
            AppLog.add("[直连] ⟲ cmd=0x%02x 的回执比观察窗更早到（%dms 前）→ 直接判受理，不补发"
                .format(cmd, System.currentTimeMillis() - okAt))
        }
        // ★ 3.21.81：给启动/熄火自学习留「动作前」车况快照（只读内存长记忆，不做云请求）
        val beforeSnap = try { CarStateGate.engineOffMemo() } catch (_: Throwable) { null }
        confirmEngineOffBefore = beforeSnap
        postScope.launch {
            // 第一级：等 0x24 控车回执（老钥匙 + DK 都有，百毫秒级到达）
            var r = withTimeoutOrNull(POST_CONFIRM_MS) { d.await() }
            var via = "回执"
            // 第二级：回执没来 ⇒ 等车机主动推的 0x3D（DK 有效；老钥匙必然空转）
            if (r == null && confirmDeferred === d) {
                r = withTimeoutOrNull(CONFIRM_3D_EXTRA_MS) { d.await() }
                via = "车况帧"
            }
            // 期间又发了新控车 ⇒ 本次观察作废（新控车会自己重新挂窗，不能两个都去补救）
            if (confirmDeferred !== d) {
                /* ★★★ 3.23.5（连点场景）：以前这里**默默丢弃** —— 4 秒点 4 次启动，
                   前 3 次的观察窗全部作废，只有最后一次能判，学习永远凑不满 3 次。
                   现场「启动熄火自学又失效」的直接原因之一。
                   现在：本窗尚未收到任何结果（r == null）时，把这次"写出去了、车机一个字节没回"
                   补记给自学习。判据复用 notePowerLearnIfUnachieved（含 0x3D 闸门 +
                   动作前车况未达成 + 幂等静默判断），不会因为连点就误学。 */
                if (r == null) {
                    AppLog.add("[直连] ⟲ cmd=0x%02x 的观察窗被新控车顶掉 → 按「无回执」补记一次自学习原料".format(cmd))
                    notePowerLearnIfUnachieved(cmd, beforeSnap)
                }
                return@launch
            }
            confirmDeferred = null
            confirmCmd = -1
            when {
                r == null -> onPostConfirmMiss(cmd, t0)
                r == 1 -> AppLog.add(
                    "[直连] ✓ 事后确认 cmd=0x%02x 车机已受理（%s，%dms）"
                        .format(cmd, via, System.currentTimeMillis() - t0)
                )
                else -> {
                    AppLog.add(
                        "[直连] ✗ 事后确认 cmd=0x%02x 车机拒绝执行（结果=%d）".format(cmd, r)
                    )
                    // ★★★ 3.23.5：**车机明确回执拒绝**是启动/熄火自学习最硬的证据 ——
                    //   比"无回执"更确定（那可能只是丢帧）。以前这里只打日志，
                    //   导致"车机不认 0x02"永远学不到，用户只能一遍遍手点。
                    //   不受「见过 0x3D 就永不学」的闸门限制：会推 0x3D 的车机也可能不认 0x02。
                    notePowerLearnRejected(cmd, r)
                }
            }
        }
    }

    /** [onCtrlReply] 投递用：本帧是否正是当前在等的那个动作。 */
    private fun deliverConfirm(echo: Int, result: Int) {
        val d = confirmDeferred ?: return
        if (d.isCompleted) return
        if (echo != confirmCmd) return
        d.complete(result)
    }

    /**
     * 控车已写出、但 [POST_CONFIRM_MS] 内车机没有回执 —— 判定**本条未执行**。
     *
     * 处置顺序（每一步都做得起才做，做不起就如实留痕）：
     *   ① 链路已不在 LIVE ⇒ 不折腾，交给重连后的下一次动作；
     *   ② 打 [lastUnconfirmedCmd] / [lastUnconfirmedAt]，上层（靠近解锁复核）据此转云端补一刀；
     *   ③ 自学习：同连接重认证 —— 复用 [tryReauth] 现成的节流（[REAUTH_MIN_GAP_MS]）与
     *      连续上限（[REAUTH_MAX_STREAK]），不另写一套；
     *   ④ 重认证落定（[lastAuthOkAt] 前进）⇒ 补发一次。解锁/锁车都是幂等动作，重发无副作用。
     */
    private suspend fun onPostConfirmMiss(cmd: Int, t0: Long) {
        lastUnconfirmedCmd = cmd
        lastUnconfirmedAt = System.currentTimeMillis()
        AppLog.add(
            "[直连] ⚠ 事后确认超时 %dms：cmd=0x%02x 已写出但车机无回执 → 判定**未执行**"
                .format(System.currentTimeMillis() - t0, cmd)
        )
        if (!enabled || phase != Phase.LIVE) {
            AppLog.add("[直连]   链路不在 LIVE（$phase）→ 不补发，等重连后的下一次动作")
            return
        }
        /* ★ 3.22.01：主动拉车况这件事收敛到 CarActionRunner.scheduleVerify 一处做，
           这里不再重复查（同一个动作查两遍只会让链路日志更乱）。 */
        // ★ 3.21.81：把「写出去了但车机不受理」补给启动/熄火自学习（只对不支持 0x3D 的车生效）
        notePowerLearnIfUnachieved(cmd)

        /* ★★★ 3.24.69：**ATT 队列已经堵住时，不在同一条连接上烧认证。**
         *
         * 判据：有在途读发了没回 ⇒ ATT 事务做不完 ⇒ 后面排的重认证帧（老钥匙要
         * 唤醒×2 / 版本 / 用户ID / 口令 共 5 帧）只会跟着一起堵，等车机 10 秒空闲墙
         * 到点把链路整个踢掉，连"认证到哪一步"都留不下来。
         *
         * 铁证（蓝牙断联-20261120-230041）：
         *   · 21:05:15 探针 status=0 → 21:05:21 下一轮读发出无回调（attPendingAt 挂着）
         *     → 21:05:22 同连接重认证 → 21:05:23 `✗ 断开 status=8｜未认证掉线`，
         *     认证一帧都没跑完；
         *   · 21:08:16 没有在途读 → 同连接重认证 1 秒就跑完（21:08:17 认证通过）。
         *
         * 断开重建多花 2~3 秒，但能真的跑完认证并把补发做掉；烧死在半死链上等于
         * 「等 8 秒 → 什么都没发生 → 链路还断了」。 */
        if (attPendingAt != 0L) {
            AppLog.add(
                "[直连]   在途 ATT 读 ${System.currentTimeMillis() - attPendingAt}ms 未回（队列已堵）" +
                    "→ 不在同连接上烧认证，断开重建后再补发"
            )
            setPhase(Phase.WAIT_RETRY)
            detachKeepAlive()
            scheduleReconnect()
            return
        }

        val authBefore = lastAuthOkAt
        tryReauth("控车无回执 · cmd=0x%02x".format(cmd))
        // 等的是「认证真的落定」（lastAuthOkAt 前进），不是 phase 变 LIVE ——
        // 会话被作废时 phase 一直是 LIVE，等 phase 等于不等。
        val authed = withTimeoutOrNull(REAUTH_RESEND_WAIT_MS) {
            while (lastAuthOkAt <= authBefore) delay(100L)
            true
        } ?: false
        if (!authed) {
            AppLog.add(
                "[直连]   重认证 ${REAUTH_RESEND_WAIT_MS}ms 内未落定 → 放弃补发（已记 lastUnconfirmed，交给云端复核）"
            )
            return
        }
        delay(120L)   // 让车机把新会话装好
        if (!isLive()) return
        AppLog.add("[直连] ↻ 补发一次 cmd=0x%02x（重认证后·幂等动作·不再挂观察窗）".format(cmd))
        val r = sendCommandNoWait(cmd, 0L, confirm = false)
        if (r.isFailure) {
            AppLog.add("[直连]   补发失败：${r.exceptionOrNull()?.message}")
        } else {
            AppLog.add("[直连]   补发已写出（成败由上层复核判定）")
        }
    }

    /**
     * ★★★ 3.21.81（用户 2026-11-09）：启动/熄火自学习的失败信号补给。
     *
     * ## 为什么需要
     *   3.20.41 把成功判据改成「帧写进蓝牙栈」之后，CarActionRunner / WebBridge 两条
     *   学习入口再也拿不到「发了但没回执」这个信号（`noteBlePowerLearn(false)` 成了死代码），
     *   学成条件永远不成立 —— `ble_pwr_start_unsup` / `ble_pwr_off_unsup` 永远是 false。
     *   这里用 3.21.48 已有的事后确认窗口补上原料：回执 1.2s + 0x3D 1.8s 都没来 ⇒ 本条未执行。
     *
     * ## 两道门（用户定）
     *   ① **支持 0x3D 的车机完全不参与** —— 会推 0x3D = 新车机、认码，不会出现
     *      「车机不认 0x02/0x09」，学它只会带来误判风险（`ble_cond3d_seen` 持久标记）。
     *   ② 不支持 0x3D 的老钥匙，动作后车况不可知 ⇒ 用**动作前**快照判幂等：
     *      · 动作前已是目标态（已熄火→熄火 / 已上电→启动）⇒ 车机沉默是幂等静默，不计数；
     *      · 动作前未达成 + 无回执 ⇒ 车机真的没受理，计一次；
     *      · 动作前判不出（15 分钟没车况）⇒ 不学。宁可学不到，不可误学。
     *
     * ⚠ 补发那次是 `confirm=false`（不挂窗），所以一次点击最多记一次。
     */
    private fun notePowerLearnIfUnachieved(cmd: Int, beforeOverride: Boolean? = null) {
        val c = appCtx ?: return
        // ① 新车机（见过 0x3D）→ 永不参与
        //   ★ 3.23.5 复核（用户 2026-11-13）：这道闸门**是对的，不动**。
        //   会推 0x3D 的车机本来就支持蓝牙 0x02/0x09，不存在「不认码」；
        //   自学习只服务于**部分老钥匙车**（不推 0x3D、车机不认启动/熄火码）。
        //   拿会推 0x3D 的车去学，只会把偶发丢帧误判成「本车不支持」。
        if (com.qinl.car.pub.wui.BleRuntime.cond3dSeen(c)) return

        val action = try {
            val m = BydNativeBtBridge.getCommandCodes()
            when (cmd) {
                m["START_ENGINE"] -> "start"
                m["STALL_VEHICLE"] -> "off"
                else -> return
            }
        } catch (_: Throwable) { return }

        // ② 动作前车况快照：判不出就不学
        val before = beforeOverride ?: confirmEngineOffBefore ?: return
        val achievedBefore = if (action == "start") (before == false) else (before == true)
        val cn = if (action == "start") "启动" else "熄火"
        if (achievedBefore) {
            AppLog.add("[直连] 0x%02x 无回执，但动作前车况已是目标态（$cn 幂等静默）→ 不记失败".format(cmd))
            return
        }
        try {
            if (action == "start") com.qinl.car.pub.wui.BleRuntime.noteBleStartResult(c, false)
            else com.qinl.car.pub.wui.BleRuntime.noteBleOffResult(c, false)
            AppLog.add(
                "[直连] 蓝牙${cn}自学习：0x%02x 写出后无回执，且动作前车况未达成 → 记一次「车机未受理」"
                    .format(cmd)
            )
        } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.23.5：车机**明确回执拒绝**（0x24 收到了，但结果 ≠ 1）⇒ 记一次自学习失败。
     *
     * 与 [notePowerLearnIfUnachieved] 的分工：
     *   · 那个处理「写出去了但一个字节都没回来」—— 可能是丢帧，所以要求动作前车况未达成、
     *     且「见过 0x3D 的车机」完全不参与（怕把丢帧误判成不认码）；
     *   · 这个处理「车机收到了、并且明确说不」—— 这是铁证，丢帧解释不了，
     *     所以**不受 0x3D 闸门限制**：会推 0x3D 的车机照样可能不认 0x02/0x09。
     *
     * 为什么必须有这一条：`CarActionRunner` 的成功判据是「帧交给蓝牙栈」（3.20.41），
     * 所以每次点击都先记了一次成功（清零计数）。如果车机随后拒绝却没人记失败，
     * 学习计数永远在 0 和 1 之间打转，学成条件永远不成立 —— 现场就是「点了四次启动、
     * 每次台账都显示成功、车没动、也永远学不会改走云端」。
     */
    private fun notePowerLearnRejected(cmd: Int, resultCode: Int) {
        val c = appCtx ?: return
        // 抑制门同 [notePowerLearnIfUnachieved]：会推 0x3D 的车机本来就支持 0x02/0x09，
        // 它这里的「拒绝」多半是档位/状态不满足（比如没在 P 档），不能拿去学「本车不支持」。
        if (com.qinl.car.pub.wui.BleRuntime.cond3dSeen(c)) return
        val action = try {
            val m = BydNativeBtBridge.getCommandCodes()
            when (cmd) {
                m["START_ENGINE"] -> "start"
                m["STALL_VEHICLE"] -> "off"
                else -> return
            }
        } catch (_: Throwable) { return }
        val cn = if (action == "start") "启动" else "熄火"
        try {
            if (action == "start") com.qinl.car.pub.wui.BleRuntime.noteBleStartResult(c, false)
            else com.qinl.car.pub.wui.BleRuntime.noteBleOffResult(c, false)
            AppLog.add(
                "[直连] 蓝牙${cn}自学习：车机回执拒绝（结果=$resultCode）→ 记一次「车机不受理 0x%02x」"
                    .format(cmd)
            )
        } catch (_: Throwable) {}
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
        if (adapter == null || !adapter.isEnabled) {
            // ★ 3.20.68：蓝牙关着就**不 closeGatt、不建新 client** —— 旧对象虽然已随蓝牙关闭
            //   失效，但留着引用无害；真正重建由 [onSystemBluetoothOn] 发起（那时蓝牙一定已开）。
            //   ⚠ 这一行必须在 closeGatt() 之前：否则每轮 reconnectFire 都会把 gatt 置空、丢状态。
            btOff = true
            return
        }
        btOff = false
        /* ★★★ 3.24.39：静止闸（见 [STILL_BLOCK_MS]）—— 人 60 秒没动、屏灭、车也不在旁边，
           就不发这条 connectGatt。必须拦在这里：所有建连路径（重连定时器 / 扫描命中 /
           外部催连 / 兜底重建）最终都汇到本函数。 */
        if (stillGateBlocked(System.currentTimeMillis())) {
            val nowB = System.currentTimeMillis()
            if (nowB - lastStillBlockLogAt >= 300_000L) {
                lastStillBlockLogAt = nowB
                AppLog.add(
                    "[直连] 😴 静止 ≥${STILL_BLOCK_MS / 1000}s（无运动·屏灭·${STILL_CAR_FRESH_MS / 1000}s 内无本车帧）" +
                        " → 不建连（3.24.39 省电；一动/亮屏/扫到车/发指令即恢复）"
                )
            }
            return
        }
        /* ★★★ 3.22.14（用户 2026-11-11「在车附近就能连接，不要判断距离」）：
         * **「息屏 + 连续零回调 ⇒ 别再发请求」这道闸已删除。**
         *
         * 原逻辑（3.21.52）：息屏 + 连续 6 次零回调 ⇒ 直接 WAIT_RETRY 返回，
         * 只保留 10 分钟一次的"最低存在感"。它的假设是"息屏时回调通道已被系统挂起，
         * 发了也是白费电"。但实测（diag-20261111-154746 / diag-20261111-15xx）：
         *   · PLATE_0001：息屏期间 **229 次重建成功**，回调是通的；
         *   · PLATE_0015：真正冻结的那段是**整个进程停摆**（连 5 秒看门狗都不跑），
         *     跟"发不发请求"无关 —— 那道闸既没救到冻结，又实实在在挡了能连上的场景。
         * ⇒ 现在息屏照连，节奏由 [BLIND_RETRY_STEPS_DARK_MS]（4~10s）兜住。
         */
        /* ★★★ 3.21.52：**close 与 connect 之间强制留 [CLOSE_GAP_MS]**。
         *
         * `rebuildClient` 是 close 紧跟 open，两者零间隔。`close()` 只是释放本地对象，
         * HCI 层撤销上一条 `LE_Create_Connection` 需要时间；这条撤销还没完成就发新的，
         * 控制器会"返回对象但永不回调"—— 这正是 diag-20261107 里 35 连发零回调的形态。
         *
         * 只在**确实刚 close 过**时才等，正常首连（lastCloseDoneAt=0）零延迟，
         * 所以对正常用户没有任何影响。
         */
        val sinceClose = System.currentTimeMillis() - lastCloseDoneAt
        if (lastCloseDoneAt > 0L && sinceClose in 0 until CLOSE_GAP_MS) {
            if (pendingOpen != null) return
            val waitMs = CLOSE_GAP_MS - sinceClose
            val r = Runnable {
                pendingOpen = null
                openGatt()
            }
            pendingOpen = r
            handler.postDelayed(r, waitMs)
            return
        }
        // ★★★ 3.21.32：**记下「真正发起尝试」的时刻** —— 盲连阶梯的起算点。
        //
        // 为什么不能拿 lastDropAt / lastConnectedAt 当参照：那是固定值。阶梯封顶（120s）后
        // 不再增长，「距断开已 200s ≥ 120s」会恒成立 ⇒ 每一跳 reconnectFire 都放行 ⇒
        // 退回 3.16.89 那个「每 1.5 秒补一次 connect() 把自己取消掉」的死循环。
        // 参照点必须跟着**尝试动作**走。
        //
        // 写在这里（btOff 判断之后、MAC 空判断之前不可能走到）的理由：
        //   · 蓝牙关着时上面的分支已经 return，不算一次尝试（记了会白推高一档）；
        //   · connectGatt 返回 null 也算尝试过 —— 确实发了请求，只是槽位不够。
        lastBlindTryAt = System.currentTimeMillis()
        val dev: BluetoothDevice = try {
            adapter.getRemoteDevice(m)
        } catch (t: Throwable) {
            AppLog.add("[直连] MAC 非法：$m")
            return
        }
        closeGatt()
        // ★★★ 3.20.44：新 GATT 默认就是 BALANCED ⇒ 优先级标志必须跟着新连接归零，
        //   否则上一轮的 true 会让 dropPriorityToBalanced 在一条从没提过级的连接上乱发命令。
        connPriorityHigh = false
        setPhase(Phase.CONNECTING)
        // ★★★ 3.21.20（用户 2026-11-04「官方能连我们连不上」）——**改回官方的主动连接**。
        //
        //   autoConnect=true 把地址交给控制器白名单，靠"这个地址再次出现"触发连接。
        //   现场（diag-20261104-192541）：车机用 RPA 隐私地址，10~20 秒换一次脸，
        //   63 分钟里换了 164 次 —— 白名单里那条永远过期，**一次都连不上**。
        //   而广播扫描不需要地址匹配，所以"采样一直有、连接永远建不起来"。
        //
        //   autoConnect=false = 用**此刻的地址**发 LE_Create_Connection，1~2 秒必有结果
        //   （成功 status=0，或失败 133/超时）—— 与官方 BydBle 完全一致。
        //   代价是车不在范围时会白等一次超时；由"扫描命中才连 + 阶梯退避"控住。
        gatt = try {
            dev.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            AppLog.add("[直连] connectGatt 异常：${t.message ?: t.javaClass.simpleName}")
            null
        }
        hangTask?.let { handler.removeCallbacks(it) }
        if (gatt == null) {
            // ★★★ 3.20.81：connectGatt 返回 null（**不抛异常**）≠ 成功登记。
            //   adapter 繁忙 / 客户端槽位耗尽（GATT_MAX_CLIENTS）时 Android 直接返回 null，
            //   此时 closeGatt() 已经把旧对象销毁了，我们手里**一个对象都没有**。
            //
            //   三条必须做的事：
            //   ① 绝不把 waitSinceAt 刷成 now —— 那是"多久没连上"的事实记录，抹掉它日志就在说谎；
            //   ② 不进 CONNECTING 挂着（没有对象可等，12s 挂死计时和 hangTask 都无意义）；
            //   ③ 按 [NULL_RETRY_MS] 固定节奏重试，而不是跟着 [RECONNECT_WAIT_MS] 1.5s 空转。
            //   自愈出口：下一次 openGatt 拿到对象即恢复正常路径；蓝牙被关则由 reconnectFire 的
            //   btOff 分支慢轮询，等 onSystemBluetoothOn 拉起。
            val nowN = System.currentTimeMillis()
            if (nowN - lastNullAt > 10_000L) {
                lastNullAt = nowN
                AppLog.add(
                    "[直连] ✗ connectGatt 返回 null（适配器忙/客户端槽位满）→ 无对象空窗，" +
                        "${NULL_RETRY_MS / 1000}s 后重试"
                )
            }
            if (waitSinceAt == 0L) waitSinceAt = nowN
            nullRetryAt = nowN + NULL_RETRY_MS
            setPhase(Phase.WAIT_RETRY)
            handler.removeCallbacks(reconnectFire)
            handler.postDelayed(reconnectFire, NULL_RETRY_MS)
            return
        }
        nullRetryAt = 0L
        waitSinceAt = System.currentTimeMillis()
        hangLogged = false
        val h = Runnable {
            if (enabled && phase == Phase.CONNECTING) {
                // ★★★ 3.21.20：语义彻底反转 —— **挂死就必须重建**。
                //
                //   3.20.46~3.21.19 这里是"不重建/不销毁"，前提是 autoConnect=true 把连接
                //   托管给了控制器（车不在范围本来就不回调）。那条前提现在不成立了：
                //   autoConnect=false 是**主动连接**，发出去 12 秒零回调只有一个含义 ——
                //   这个客户端/这条请求已经是死对象，继续留着只会让 WAIT_RETRY 永远挂着
                //   （diag-20261104-175055：17:31:42 挂死 → 之后 1154 秒 0 回调、0 连接）。
                //
                //   唯一的克制：车不在范围时不要每 12 秒白重建一次。
                //   [lastCarSeenAt] 是扫描写进来的硬证据；没证据就安静等下一帧广播。
                val seenAgo = if (lastCarSeenAt > 0L) {
                    System.currentTimeMillis() - lastCarSeenAt
                } else {
                    Long.MAX_VALUE
                }
                // ★★★ 3.21.32：判据从「有没有扫到广播」换成 [shouldTryConnect]（只看时间）。
                //   理由见 [shouldTryConnect] 的注释：绑定后扫描是停的，广播证据恒为无，
                //   「没扫到」不携带任何关于车在不在的信息。
                if (shouldTryConnect(System.currentTimeMillis())) {
                    hangLogged = true
                    blindRetryStreak++
                    AppLog.add(
                        "[直连] ⏳ 建连 ${CONNECT_HANG_MS}ms 零回调 → " +
                            (if (seenAgo <= CAR_SEEN_FRESH_MS) "车就在附近（${seenAgo / 1000}s 前扫到 ${lastCarSeenRssi}dBm）"
                             else "无广播·盲连第 $blindRetryStreak 档") +
                            "⇒ 判客户端已废，销毁重建"
                    )
                    rebuildClient("建连 ${CONNECT_HANG_MS}ms 零回调")
                } else {
                    setPhase(Phase.WAIT_RETRY)
                    if (!hangLogged) {
                        hangLogged = true
                        AppLog.add(
                            "[直连] ⏳ 建连 ${CONNECT_HANG_MS}ms 零回调 → 距上次尝试未满 ${blindRetryGapMs() / 1000}s，" +
                                "先不重建（盲连第 $blindRetryStreak 档）⇒ 到点自动再试"
                        )
                    }
                    scheduleReconnect()
                }
                // ★★★ 3.21.52：**连续零回调到阈值就停手等亮屏**。
                //
                //   放在两条出口之后统一计数 —— 无论这次走的是"立刻重建"还是"再等等"，
                //   都是一次"发出去了但没人理"。diag-20261107 里这段是 35 连发，
                //   每一次都在 5 秒后白醒一次射频。
                // ★★★ 3.22.14（用户 2026-11-11「在车附近就能连接」）：**「停手等亮屏」已整段删除**。
                //
                // 原行为：息屏 + 连续 6 次零回调 ⇒ 把阶梯推到最大档（120s）+ 停手等亮屏。
                // 现场证伪（diag-20261111-154746 / PLATE_0001）：
                //   20 分钟里 **229 次重建成功、229 次认证通过** —— 回调一直是通的，
                //   所谓"零回调"只是车被别的链路占着、或撞上"车机 24s 清理墙"。
                //   ⇒ 停手既没解决任何真实问题，又让"人在车边、车刚好空出来"这段窗口被白白错过。
                // 现在：只计数，节奏完全交给 [BLIND_RETRY_STEPS_DARK_MS]（4~10s）。
                zeroStreak++
                if (zeroStreak == 1) {
                    zeroSleepLogged = false   // 有了新的失败序列，允许下次再报一次
                }
            }
        }
        hangTask = h
        handler.postDelayed(h, CONNECT_HANG_MS)
    }

    /**
     * ★★★ 只重置「这条连接上的会话状态」，**绝不碰 GATT 对象本身**。
     *
     * 为什么要把这一步从 [closeGatt] 里拆出来：断开之后有两种截然不同的意图 ——
     *   · **交还给系统托管**（autoConnect=true 的连接由蓝牙控制器自己重连）⇒ 只需要清会话状态，
     *     对象必须留着，否则系统侧那条"待重连"的托管登记也跟着没了；
     *   · **销毁客户端**（让路给外部签名链路 / 服务停止 / 判客户端失效后重建）⇒ 才需要 disconnect+close。
     *
     * 改造前这两件事捆在一个 [closeGatt] 里，等于**每次断开都顺手把系统的自愈能力关掉**。
     */
    private fun resetLinkState() {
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
        // ★ 3.21.30：同连接重跑认证的额度也属于"这条连接" —— 换了客户端就该重新给满。
        authSameLinkStreak = 0
        authHoldRounds = 0   // ★ 3.22.12：静默保持轮数同属"这条连接"，换客户端重新计
        legacyVerTimeoutStreak = 0   // ★ 3.23.6：换客户端 = 车机重走唤醒，版本帧计数重新计
    }

    /**
     * ★★★ 断开链路但**保留 GATT 对象** —— 让 autoConnect=true 的托管连接自己回来。
     *
     * 3.16.29 实测（服务器日志 `pub-logs/EEF69C61EF12-PLATE_0001/20261017.log`）：
     *   车机每 23~24s 主动踢一次（`✗ 断开 status=8｜保持 24s`），紧接着 `✓ 已连接（耗时 0s）`，
     *   屏灭状态下连续 60 分钟在线（心跳累计 605 次）。
     *   **那次 0 秒秒回，靠的就是断开后没有销毁客户端 —— 系统侧托管登记还在，控制器自己连回来。**
     * 而 3.20.x 一断开就 [closeGatt]（close 会把客户端从系统注销），再自己新建一个客户端，
     * 新客户端在息屏/Doze 下系统蓝牙栈根本不回调（583 次 0 回调、0 次 status=133）⇒ 永远连不上。
     *
     * ⚠ 只在"这条链路还能救"时用。判客户端已失效（[reuseSinceAt] 超过 [REUSE_WINDOW_MS]
     *   仍未回过 CONNECTED）必须走 [closeGatt] + [openGatt] 重建，不能无限等着。
     */
    private fun detachKeepAlive() {
        val g = gatt ?: return
        val now = System.currentTimeMillis()
        localCloseAt = now
        resetLinkState()
        // ★ 复用窗口必须在这里起算，**不能只等断开回调去起算**：
        //   本函数会盖 localCloseAt ⇒ 回调里 selfClosed=true ⇒ 那边不再写 reuseSinceAt，
        //   于是 reconnectFire 看到「有对象但窗口未起算」会立刻 closeGatt+openGatt 重建，
        //   等于这条路径白改。断开是我们自己发起的，自愈窗口就从这一刻算。
        reuseSinceAt = now
        reuseWaitLogged = false
        try { g.disconnect() } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.20.84：**服务发现一族的死路出口**（status 失败重发耗尽 / 表里没车控服务 /
     * 无可写特征 / discoverServices 抛异常）。
     *
     * 旧写法一律 `detachKeepAlive(); scheduleReconnect()` —— 只断不断。锁死链有三环：
     *   · 断开是我们自己发的（selfClosed）⇒ STATE_DISCONNECTED 不计 reconnectFail；
     *   · 下一轮 STATE_CONNECTED 又把 reconnectFail 清零；
     *   · 于是 [scheduleReconnect] 永远拿到 RECONNECT_FAST_MS=300ms，退避永远起不来；
     *   · 且客户端对象永远不换 —— 如果废的是对象本身（服务缓存过期 / 133 族），就
     *     「连上→发现失败→断开→300ms→又连上」无限循环，LIVE 永远进不去，isLive() 恒 false。
     *
     * 现在：第 1 轮按偶发处理（原路径不变）；连续第 [DISCO_FAIL_REBUILD_AFTER] 轮起判
     * **客户端失效**，[closeGatt] + [openGatt] 重建干净客户端 —— [detachKeepAlive] 的
     * KDoc 里承诺的"判客户端已失效必须重建"从此有真实实现。退避由 [scheduleReconnect]
     * 按 [discoFailStreak] 阶梯抬升（重建循环最密 3s 一轮、最疏 30s 一轮），不会热刷；
     * 任何一轮成功拉到服务表，计数立刻归零、回到正常节奏。
     */
    private fun onDiscoveryDeadEnd(why: String) {
        discoFailStreak++
        if (discoFailStreak < DISCO_FAIL_REBUILD_AFTER) {
            AppLog.add("[直连] ⚠ $why｜连续失败第 $discoFailStreak 轮（阈值 $DISCO_FAIL_REBUILD_AFTER）→ 按偶发处理：只断不断，交给托管自愈")
            detachKeepAlive()
            scheduleReconnect()
            return
        }
        AppLog.add("[直连] ✗ $why｜服务发现已连续 $discoFailStreak 轮失败 → 判客户端失效（车明明连得上，是对象废了）→ 销毁重建干净客户端")
        closeGatt()          // gatt=null；断开回调 selfClosed=true，不计失败、不抢记账
        scheduleReconnect()  // reconnectFire 看到 g==null → openGatt() 建新客户端，退避按 streak 阶梯
    }

    /**
     * ★★★ 3.20.85（③）：**连上后未进 LIVE 的强制重建看门狗**。
     *
     * 布防点 = [onConnectionStateChange] STATE_CONNECTED（那时 phase 刚进 DISCOVERING）；
     * 拆除点 = 进 LIVE（[setPhase]）、断开（STATE_DISCONNECTED）、会话级重启、[stop]。
     * 到点检查：还连着（gatt != null）且 phase 仍卡在 DISCOVERING/AUTHING ⇒
     * 这条链路 5 秒干不出结果，按已废处理：[closeGatt] + [scheduleReconnect] 重建。
     * 计数进 [preLiveStreak] 并入退避阶梯 —— 连续卡死时第 1 轮 300ms 快试、其后 3s/10s/30s 抬升。
     */
    private fun armLiveWatchdog() {
        cancelLiveWatchdog()
        if (!liveWatchdogOn) return
        // ★ 3.21.30：认证期有更短的预算（认证本身已经按帧计时，这里只是兜底）。
        val budget = if (phase == Phase.AUTHING) AUTH_WATCHDOG_MS else LIVE_WATCHDOG_MS
        val job = Runnable {
            liveWatchdogTask = null
            if (!enabled) return@Runnable
            if (gatt == null) return@Runnable                       // 对象已没了：重连调度自己会管，不越权
            if (phase == Phase.LIVE) return@Runnable                 // 走通了，收工
            if (phase != Phase.DISCOVERING && phase != Phase.AUTHING) return@Runnable
            // ↑ CONNECTING 挂死归 [CONNECT_HANG_MS] 管（autoConnect 白名单等车，不能销毁）。

            // ★★★ 3.21.30：**认证阶段先同连接重跑，不要一上来就销毁客户端**。
            //   销毁重建 = 3~8 秒，重跑整套 = 1~2 秒。弱信号下连续几轮就是 40 秒 vs 8 秒的差别。
            if (phase == Phase.AUTHING && retryAuthSameLink("看门狗 ${budget}ms 未进 LIVE")) {
                return@Runnable
            }

            preLiveStreak++
            if (recoveryVerbose) {
                AppLog.add(
                    "[直连] ⏱ 已连接 ${budget}ms 仍未进 LIVE（phase=$phase）→ " +
                        "判这条链路卡死（回调不来 ≠ 没事）→ 强制销毁重建干净客户端" +
                        "（连续第 $preLiveStreak 轮，退避按阶梯抬升）"
                )
            }
            closeGatt()          // gatt=null；断开回调 selfClosed=true，不计失败
            scheduleReconnect()  // 退避按 max(reconnectFail, discoFailStreak, preLiveStreak) 阶梯
        }
        liveWatchdogTask = job
        handler.postDelayed(job, budget)
        if (recoveryVerbose) {
            AppLog.add("[直连] ⏱ 看门狗布防：${budget}ms 内未进 LIVE → 强制重建（ble.liveWatchdog=1）")
        }
    }

    private fun cancelLiveWatchdog() {
        liveWatchdogTask?.let { handler.removeCallbacks(it) }
        liveWatchdogTask = null
    }

    private fun closeGatt() {
        val g = gatt
        gatt = null
        // ★★★ 3.20.23：**先记"这是我们自己关的"**，再去 disconnect/close。
        //   `close()` 之后系统照样会回调一次 `onConnectionStateChange(status=0/62)`，
        //   以前这一下被当成"车机断开"记账（9 条里有 7 条是这么来的）。
        //   只在真的有对象时才盖时间戳 —— 回调里再调一次本函数不该把时刻往后推。
        if (g != null) {
            localCloseAt = System.currentTimeMillis()
            // ★ 3.20.80：**销毁计数只在这里加** —— 这是全类唯一真正 close() 的地方，
            //   任何"连不上/等太久"的路径都不该出现在这个数字里。
            clientDestroyCount++
        }
        resetLinkState()
        // ★★★ 3.21.20：**销毁客户端必须同时撤掉它的挂死计时器**。
        //   rebuildClient = close + open，open 会挂一个新的 hangTask。旧的那个若不撤，
        //   它到点时会看到 phase 又是 CONNECTING（新连接），把刚发出去 3 秒的请求判成挂死
        //   → 再重建 → 无限自掐。这是主动连接模式下最容易踩的一颗雷。
        hangTask?.let { handler.removeCallbacks(it) }
        hangTask = null
        try { g?.disconnect() } catch (_: Throwable) {}
        try { g?.close() } catch (_: Throwable) {}
        /* ★★★ 3.21.52：记下真正 close 的时刻。
         * `close()` 是**同步返回**的，但 HCI 层撤销 LE_Create_Connection 不是 ——
         * 紧接着发 connectGatt 会撞上"槽位还没释放/控制器仍忙"，表现正是
         * 「返回对象、永不回调」。间隔 [CLOSE_GAP_MS] 是唯一不花钱的规避手段。 */
        if (g != null) lastCloseDoneAt = System.currentTimeMillis()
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
            // ★ 3.20.85（③）：走通了 ⇒ 看门狗拆除、跨连接「连上未认证」计数归零
            //（这条连接用事实证明链路是好的，重建循环到此为止，退避回正常节奏）。
            cancelLiveWatchdog()
            preLiveStreak = 0
            // ★★★ 3.20.44：认证已过 ⇒ 立刻把连接优先级降回 BALANCED。
            //   认证期提 HIGH 只是为了抢那 10 秒窗口（服务发现 + 认证往返）；
            //   进 LIVE 之后连接要长期挂着，HIGH 会让 ATT 流量变密、readRemoteRssi 更容易被拒
            //   —— 这正是 3.20.14→3.20.16 整版回滚的病因，不能在新版本里重演。
            dropPriorityToBalanced()
            // 认证通过本身就是 ATT 通着的最强证据 ⇒ 存活计时从现在起算，不继承上一轮的旧值
            lastAttAt = System.currentTimeMillis()
            attPendingAt = 0L
            startLiveness()
            // ★★★ 3.21.32：**恢复耗时埋点** —— 用来量化"改完到底有没有变快"。
            //
            //   打的是「从这次断开（或本次首连）到重新 LIVE」的完整耗时，单位秒、保留一位小数。
            //   现场以后只用看这一行的分布：
            //     · P50 应该落在 3~8 秒（断开后前几档 3/3/5/5/5 秒就是给它留的）
            //     · 如果大量 > 30 秒，说明尝试被别的东西挡住了（退避 / 让路 / 认证反复失败）
            //   同时带上「盲连第几档」—— 一眼能看出是"第一次就成"还是"退到第 9 档才成"。
            try {
                val base = when {
                    lastDropAt > 0L && lastDropAt > lastConnectedAt -> lastDropAt
                    lastConnectedAt > 0L -> lastConnectedAt
                    else -> 0L
                }
                if (base > 0L) {
                    val cost = (System.currentTimeMillis() - base) / 1000.0
                    AppLog.add(
                        "[直连] ⏱ 恢复耗时 %.1fs（盲连第 %d 档｜上次断开/连上 %s）".format(
                            cost, blindRetryStreak,
                            if (base == lastDropAt) "在断开" else "在上次连上"
                        )
                    )
                } else {
                    AppLog.add("[直连] ⏱ 首次连接完成（会话开始以来第 1 次 LIVE）")
                }
            } catch (_: Throwable) {
            }
        } else {
            stopLiveness()
        }
        /* ★★★ 3.23.59：磁力采样的闸门一半靠「蓝牙已认证」
         *   ⇒ LIVE 进 / 出都要立刻重算，否则要等下一个无关事件才能反应。
         *   （只读真空跑一次判断，异常全吞：采不采磁力绝不能影响链路本身。） */
        if (p == Phase.LIVE || old == Phase.LIVE) {
            try { com.qinl.car.pub.InCarProbe.refreshPulseConfig() } catch (_: Throwable) {}
        }
    }

    /**
     * ★★★ 3.20.44：把连接优先级降回 BALANCED（认证通过后必调，幂等）。
     *
     * 只在 [connPriorityHigh] 为 true 时才动作 —— 认证期没提成功过就没必要多发一条 HCI 命令。
     * 异常一律吞掉：降级失败最多是耗电略高，绝不能因此把链路带崩。
     * ⚠ 断开时不需要单独调：新 [openGatt] 建的 GATT 默认就是 BALANCED，标志在 openGatt 里重置。
     */
    private fun dropPriorityToBalanced() {
        if (!connPriorityHigh) return
        connPriorityHigh = false
        val g = gatt ?: return
        try {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
            AppLog.add("[直连] ↓ 已认证 → 连接优先级降回 BALANCED")
        } catch (_: Throwable) {}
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
                            "⇒ ATT 层已无对端，判定链路真断 → 断开交给托管自愈"
                    )
                    // ★★★ 3.20.46：这里只是"ATT 没回执"，未必是客户端失效（Doze 下探针本身就会丢）。
                    //   保留对象、只 disconnect，让 autoConnect 拉回来；20s 还不回才由
                    //   [reconnectFire] 判客户端失效并 closeGatt+openGatt 重建。
                    setPhase(Phase.WAIT_RETRY)
                    detachKeepAlive()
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
        //   ★ 3.20.84：服务发现连续失败轮数（[discoFailStreak]）并入同一条阶梯 ——
        //     重建循环最密 3s 一轮，不再 300ms 热刷；成功拉到服务表即归零回正常节奏。
        //   ★ 3.20.85（③）：看门狗强建轮数（[preLiveStreak]）并入同一条阶梯 ——
        //     「连上→5s 卡死→重建」的连续循环同样按 3s/10s/30s 抬升，不热刷。
        val failLevel = maxOf(reconnectFail, discoFailStreak, preLiveStreak)
        // ★★★ 3.22.14（用户 2026-11-11「到车跟前到认证开始，这段要压到秒级」）：
        //
        //   **认证失败的退避，就是"到车跟前连采样都没有"的直接成因。**
        //
        //   原阶梯：认证失败 2 次等 3s、4 次等 10s、6 次等 30s。
        //   弱信号（-100dBm）下一次认证要几十个 ATT 往返，失败两三次是常态 ——
        //   几分钟就能累积到 6 次，之后**每一次重连都要干等 30 秒**。
        //   人走到车边时，链路正停在这 30 秒的退避窗口里：不采样、不 connectGatt、
        //   日志一片空白。等窗口过了才开始连 —— 用户体感就是"站到车边了它才醒"。
        //
        //   判据很干净：**这台车认证成功过 ⇒ 失败一定是"这一轮帧丢了/信号弱"**，
        //   凭据不可能突然变错。而重连本身正是唯一的恢复手段 —— 惩罚它等于放弃恢复。
        //   · 成功过（本进程 authOkCount>0 或落盘过 ble.everAuthOk）⇒ 一律 1.2 秒起跳，
        //     真正的省电交给 [blindRetryGapMs] 的阶梯（车真不在时才后退）；
        //   · 从未成功过（凭据可能真错，比如 40）⇒ 保留长退避，避免对着错误凭据空转耗电。
        val everAuthed = authOkCount > 0 || try {
            CredentialManager.get("ble.everAuthOk", "").isNotEmpty()
        } catch (_: Throwable) { false }
        val delay = when {
            everAuthed -> RECONNECT_FAST_MS
            authFailStreak >= 6 -> 30_000L
            authFailStreak >= 4 -> 10_000L
            authFailStreak >= 2 -> RECONNECT_SLOW_MS
            failLevel >= 6 -> 30_000L
            failLevel >= 4 -> 10_000L
            failLevel >= DISCO_FAIL_REBUILD_AFTER -> RECONNECT_SLOW_MS
            reconnectFail >= RECONNECT_SLOW_AFTER -> RECONNECT_SLOW_MS
            else -> RECONNECT_FAST_MS
        }
        if (!everAuthed && (authFailStreak == 2 || authFailStreak == 4 || authFailStreak == 6)) {
            AppLog.add("[直连] 认证连续失败 ${authFailStreak} 次 → 重连退避到 ${delay / 1000}s（不再空转）")
        }
        if (!inFlight()) setPhase(Phase.WAIT_RETRY)
        handler.postDelayed(reconnectFire, delay)
    }

    private val reconnectFire: Runnable = object : Runnable {
        override fun run() {
            if (!enabled) return
            // ★★★ 3.20.68：**系统蓝牙关着 ⇒ 一个连接请求都不发**。
            //   发出去必然失败（adapter 不可用），只会把 reconnectFail 的退避阶梯一路推到 30s，
            //   等用户把蓝牙打开反而要多等 —— 而且每 1.5s 刷一行日志，把真问题淹掉。
            //   慢轮询只是兜底（广播万一被系统吞了也能自己发现蓝牙回来了）；主路径是
            //   [onSystemBluetoothOn] 的广播，它会把定时器直接换掉。
            if (btOff) {
                handler.postDelayed(this, BT_OFF_POLL_MS)
                return
            }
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
            // ★ 3.24.39：静止期不建连，也别每 1.5s 醒一次 —— 60 秒一跳，等运动/亮屏来叫醒。
            if (stillGateBlocked(System.currentTimeMillis())) {
                handler.postDelayed(this, STILL_BLOCK_MS)
                return
            }
            val g = gatt
            if (g == null) {
                // 没有对象：干净地建一次（openGatt 内部自带 CONNECT_HANG_MS 挂死兜底）
                openGatt()
            } else {
                // ★★★ 3.21.20：**有对象还停在 WAIT_RETRY = 上一次尝试已经失败**。
                //
                //   3.20.46~3.21.19 这里走的是"保留客户端、纯等托管自愈"：等 20 秒、每 20 分钟
                //   补一次 connect()。那套的前提是 autoConnect=true 把车挂进了控制器白名单，
                //   等的是"车开进范围"。现场证伪（diag-20261104-192541）：车机用 RPA，
                //   10~20 秒换一次地址，白名单永远不命中 ⇒ 等的是一辆"永远不会以旧地址出现"的车。
                //
                //   现在主动连接，失败（133/超时）就该重来一次。节奏由 [shouldTryConnect]
                //   按「距上次真正尝试多久」控制 —— **不再看有没有收到广播**。
                //   3.21.31 用的是「60 秒内没扫到就不重建」，而绑定后扫描是停的，
                //   那条判据恒假 ⇒ 一次都不重建（现场 270 秒零连接）。
                val nowMs = System.currentTimeMillis()
                val seenAgo = if (lastCarSeenAt > 0L) nowMs - lastCarSeenAt else Long.MAX_VALUE
                if (shouldTryConnect(nowMs)) {
                    blindRetryStreak++
                    AppLog.add(
                        "[直连] ↻ 该连一次了（" +
                            (if (seenAgo <= CAR_SEEN_FRESH_MS) "${seenAgo / 1000}s 前扫到 ${lastCarSeenRssi}dBm"
                             else "无广播·盲连第 $blindRetryStreak 档，间隔 ${blindRetryGapMs() / 1000}s") +
                            "）→ 销毁重建，立刻重发主动连接（第 $reconnectFail 次失败后）"
                    )
                    rebuildClient("到点了，重建主动连接")
                } else {
                    setPhase(Phase.WAIT_RETRY)
                    if (!reuseWaitLogged) {
                        reuseWaitLogged = true
                        AppLog.add(
                            "[直连] ⏳ 距上次尝试未满 ${blindRetryGapMs() / 1000}s（盲连第 $blindRetryStreak 档）→ 到点自动再试" +
                                "｜已等 ${if (waitSinceAt > 0L) (nowMs - waitSinceAt) / 1000 else 0}s"
                        )
                    }
                    // ★ 3.21.31：以前这里什么都不排，靠下一帧广播来救 —— 纯直连没有广播就永久卡死。
                    //   现在挂一颗「到点必醒」的定时器，保证盲连阶梯一定能往下走。
                    handler.postDelayed(this, minOf(blindRetryGapMs(), RECONNECT_WAIT_MS * 20))
                    return
                }
            }
            // ★ 3.20.81：openGatt 的 null 分支已经按 [NULL_RETRY_MS] 排好了下一跳，
            //   这里再叠一个 1.5s 的 tick 就等于把空窗节奏改回 1.5s（Handler 不去重）。
            if (nullRetryAt > System.currentTimeMillis()) return
            handler.postDelayed(this, RECONNECT_WAIT_MS)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // GATT 回调
    // ══════════════════════════════════════════════════════════════════════

    private val cb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            // ★★★ 3.21.52：**只要收到回调，就说明通道是通的** —— 不管 status 是 0/133/8/147。
            //   零回调计数归零，并解除"息屏停手"（下一轮如果又全是零回调，会重新累计）。
            if (zeroStreak != 0) { zeroStreak = 0; zeroSleepLogged = false }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    reconnectFail = 0
                    // ★ 3.21.31：连上了 ⇒ 盲连阶梯回到第一档（下次断开还是 30 秒先试一次）
                    blindRetryStreak = 0
                    // 托管自愈成功 ⇒ 关闭复用窗口（下一条命再来一次）
                    reuseSinceAt = 0L
                    reuseWaitLogged = false
                    // 连上了 ⇒ "连不上多久了"这条计时作废，下次断开重新起算
                    waitSinceAt = 0L
                    hangLogged = false
                    // 连上了说明这个客户端是好的 ⇒ 重建退避归零
                    nudgeCount = 0
                    lastNudgeAt = 0L
                    authOkInConn = false
                    lastConnectedAt = System.currentTimeMillis()
                    hangTask?.let { handler.removeCallbacks(it) }
                    setPhase(Phase.DISCOVERING)
                    // ★ 3.20.85（③）：连上了 ⇒ 开始计时「多久进 LIVE」。到点没进就强制重建，
                    //   治「已连接但服务发现/认证回调永远不来 → 整夜发不出帧」的死锁。
                    armLiveWatchdog()
                    authStarted.set(false)
                    discoverRetry = 0
                    frameAssembler = BleFrameAssembler()
                    AppLog.add("[直连] ✓ 已连接（status=$status）→ 直接拉服务表（不协商 MTU）")
                    // ★★★ 3.20.44：**认证期把连接优先级提到 HIGH**。
                    //   为什么：车机只给「连上后 10 秒」不认证就踢（status=8，8/8 次实测，见 3.20.43 diag）。
                    //   而 autoConnect=true 是低功耗托管连接，ATT 往返约 500ms（正常 30~50ms）⇒
                    //   服务发现（十几个往返）就吃掉 5 秒，认证帧一帧都发不出去。
                    //   HIGH 把 connection interval 压到 7.5~15ms，服务发现与认证往返一起受益。
                    //   ⚠ LIVE 后立刻降回 BALANCED（见 setPhase）—— 3.20.14 曾「LIVE 即 HIGH 且不降」，
                    //     结果 ATT 流更密 ⇒ readRemoteRssi 更易被拒，3.20.16 整版回滚。本版只在认证期开。
                    //   ⚠ 官方 App 并不调这个（grep CONNECTION_PRIORITY 零匹配，靠 autoConnect=false 就够快），
                    //     所以 request=false 是可能的（系统/车机拒绝），此时如实记录、行为退回 3.20.43。
                    try {
                        connPriorityHigh = g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    } catch (t: Throwable) {
                        connPriorityHigh = false
                    }
                    AppLog.add("[直连] ⚡ 认证期提连接优先级 HIGH｜request=$connPriorityHigh")
                    // ★★★ 3.20.43：**不再 requestMtu(247)**。
                    //   官方比亚迪 App 全程不请求 MTU（参考实现实证：btkey-src 全量 grep -i mtu 零匹配，
                    //   连接回调 wp 在 STATE_CONNECTED 之后直接 discoverServices）。
                    //   我们的帧最长 20B（认证各帧 len=7/20，控车帧 20B），MTU 23 的 ATT payload 上限
                    //   正好 20 ⇒ 不协商也一帧都不用分片。
                    //   历史死因：车机 15 次里才回 1 次 onMtuChanged（diag d1028_0712：284 连 / 18 回；
                    //   d1028_1050：28 连 / 1 回），不回就一直卡在这一步，服务发现/认证永远不开始。
                    //   ⚠ 别改成"请求了但不等回调直接 discover"—— 3.16.68 实测两者并发会 133/空服务表。
                    try {
                        g.discoverServices()
                    } catch (t: Throwable) {
                        AppLog.add("[直连] discoverServices 异常：${t.message}")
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
                    cancelLiveWatchdog()   // ★ 3.20.85（③）：连接已经断了，看门狗使命结束，交给重连调度
                    // ★ 3.22.12：链路真断了（车机踢/物理断），静默保持的轮数作废 —— 下次重连重新计
                    authHoldRounds = 0
                    authSameLinkStreak = 0
                    attPendingAt = 0L
                    nameChar = null
                    lastDropAt = now0
                    if (rssi != INVALID_RSSI) lastRssiBeforeDrop = rssi
                    rssi = INVALID_RSSI
                    val wasLive = phase == Phase.LIVE
                    authOkInConn = false
                    setPhase(Phase.WAIT_RETRY)
                    // ★★★ 3.20.46（用户 2026-10-29「按你的思路改，不能影响主连接通道」）——
                    //   **断开后不再销毁 GATT 对象，改为保留给 autoConnect 托管自愈。**
                    //
                    //   3.16.89 当年要求"断开后必须清掉旧对象"，理由是：
                    //     ① reconnectFire 每 tick 对这条已断的对象调 connect()，反复重置尝试；
                    //     ② 旧客户端不释放会和 BydBleSignClient 的新建连接抢同一台车机（status=133）。
                    //   这两条在 3.20.x 语境下都已不成立或已由别处兜住：
                    //     ① reconnectFire 现在有 `phase == LIVE` 收工条件 + 退避阶梯，不再每 300ms tick；
                    //        而且复用窗口内**根本不调 connect()**（见 [reconnectFire]），不存在重置；
                    //     ② 外部签名链路走 [pauseForExternal] → 那里仍然 [closeGatt] 真销毁，照样让路。
                    //
                    //   反过来，一断开就 close() 的代价是实打实的（服务器日志 3.20.x 现网实测）：
                    //     close() 把客户端从系统注销 ⇒ autoConnect 的托管登记一并消失 ⇒
                    //     我们自己新建的客户端在息屏/Doze 下系统蓝牙栈不回调（583 次 0 回调）。
                    //   而 3.16.29 时代同一台车机每 24s 踢一次、每次 0~1 秒秒回，靠的就是"对象还在"。
                    //
                    //   ⚠ 主连接通道不变：本函数只清理会话状态，**不新建、不并发任何连接**。
                    if (gatt === g) {
                        resetLinkState()
                        // 复用窗口从这里开始计时（只有真断开才起算，主动关闭不计）
                        if (!selfClosed) {
                            reuseSinceAt = now0
                            // ★ 窗口起点换了，上一轮那条「♻ 已交给托管」的标记必须作废，
                            //   否则新的一轮既不会补 connect()、也不会打日志（静默退化）。
                            reuseWaitLogged = false
                        }
                        // ★ 断开即"重新开始等"：兜底重建的计时从这里起算（连过又断的情况）。
                        waitSinceAt = now0
                        hangLogged = false
                    }
                    // 真正的"连接失败次数"只在这里 +1（原来错记在 reconnectFire 的每次 tick 里，
                    //   300ms×3 就误报"连续重连失败 3 次"，把退避抬到 3s/10s/30s，等于自己封死重连）。
                    //   ★ 3.20.23：主动关闭不算失败 —— 否则"我们自己掐一次"会被记成一次连接失败，
                    //   退避阶梯被自己的重连动作顶到 3s/10s/30s（历史上就是这么把自己封死的）。
                    if (!wasLive && !selfClosed) reconnectFail++
                    if (selfClosed) {
                        AppLog.add(
                            "[直连] ⇢ 主动关闭（status=$status｜保持 ${held}s）" +
                                "—— 由本类主动断开触发（closeGatt=销毁 / detachKeepAlive=只断不销毁，看上一行日志），不计断开、不计重连失败"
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

        // ★★★ 3.20.43：`onMtuChanged` 整个删除。
        //   我们不再 requestMtu，所以这个回调正常永远不会来；万一系统自行上报，
        //   服务发现早已在 STATE_CONNECTED 里发起过，这里再 discover 一次只会重复检索。
        //   （历史上它是"MTU 回调 → 才拉服务表"的唯一入口 ⇒ 车机不回即永久卡死。）

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // ★★★ 3.20.44：**同连接重发，不干等、也不立刻重建。**
                //   3.20.43 的写法是打一行日志然后 return —— 什么都不做，等车机 10 秒到点踢人。
                //   那 10 秒里 ATT 明明还活着（能收帧），只是这次检索失败了，重发一次的成本
                //   远低于重建连接（重建 = disconnect + 新建 GATT + 重新建连 + 重新发服务发现）。
                if (discoverRetry < 2) {
                    discoverRetry++
                    AppLog.add("[直连] ⚠ 服务发现失败 status=$status → 同连接重发 discoverServices（第 ${discoverRetry} 次）")
                    try {
                        g.discoverServices()
                    } catch (t: Throwable) {
                        AppLog.add("[直连] ✗ 重发 discoverServices 异常：${t.message}")
                        onDiscoveryDeadEnd("重发 discoverServices 抛异常")
                    }
                } else {
                    AppLog.add("[直连] ✗ 服务发现连续失败（已重发 ${discoverRetry} 次，status=$status）")
                    onDiscoveryDeadEnd("服务发现 status=$status 重发耗尽")
                }
                return
            }
            val svc = pickService(g)
            if (svc == null) {
                onDiscoveryDeadEnd("服务表里没有车控服务（status=$status）")
                return
            }
            // ★ 3.20.84：成功拉到服务表 ⇒ 跨连接失败计数清零（业务侧唯一清零点）
            discoFailStreak = 0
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
                onDiscoveryDeadEnd("车控服务下无可写特征")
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
                val queued = g.writeDescriptor(desc)
                // ★★★ 3.20.44：**不再等 onDescriptorWrite 就开认证。**
                //
                //   铁证（diag-20261028-131310，3.20.43）：唯一一次服务发现成功（耗时 5s）之后
                //   打出本行日志，然后 **6 秒没有 onDescriptorWrite**，10 秒窗口到点被车机踢掉
                //   （`✗ 断开 status=8｜保持 11s｜未认证掉线`）—— 认证帧一帧都没发出去。
                //
                //   为什么不必要：BLE 的 ATT 是**串行**处理的。writeDescriptor 返回 true 表示请求
                //   已交给 ATT 层，之后发的 writeCharacteristic 一定排在它之后处理，顺序有协议保证。
                //
                //   官方同款（参考实现实证）：`wp` 写完只判返回值并打日志，
                //   `onDescriptorWrite`（`wp`）全文只打一行日志，**不触发任何后续动作**。
                //
                //   ⚠ 失败仍要管，只是判定点后移：onDescriptorWrite 里 status≠0 时照样打断重连
                //     （见下方，3.20.23 的 133 铁证保留）。所以这不是"放弃校验"，是"不等成功回执"。
                if (!queued) {
                    // 连入队都没成功 ⇒ ATT 层已经不可用，硬上认证只会白烧一次握手（3.20.23 同款判据）
                    AppLog.add("[直连] ✗ writeDescriptor 返回 false（未入队）→ 断开重连，不硬上认证")
                    setPhase(Phase.WAIT_RETRY)
                    detachKeepAlive()
                    scheduleReconnect()
                    return
                }
                AppLog.add("[直连] → 写 CCCD 2902（已入队，不等回调，直接认证）")
                startAuth()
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
                // ★ 3.20.80：只断开、不销毁（登记保留）
                detachKeepAlive()
                scheduleReconnect()
                return
            }
            AppLog.add("[直连] ← CCCD 写入确认 status=$status（认证已于写入时启动）")
            // ★ 3.20.44：认证在 writeDescriptor 之后就已启动（不等本回调），这里再调一次是
            //   **幂等保险** —— startAuth 内部 authStarted.compareAndSet 会挡掉重复启动。
            //   留它的意义：万一 writeDescriptor 抛异常走了 catch 分支之外的路，这边仍能兜住。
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
            /* ★★★ 3.23.93：这一回调 = 上一笔写**真的离开栈队列**了，通道可以接下一笔。
               这是唯一可靠的"通道空闲"判据 —— `lastWriteAt` 只是调用时刻，差得远。
               注意：写失败（栈拒收）的那一笔不会有回调，已经在 writeFrame 里自己减掉了。 */
            synchronized(writeCbLock) {
                if (writeCbPending > 0) writeCbPending -= 1
                writeCbLock.notifyAll()
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            val data = runCatching { ch.value }.getOrNull() ?: return
            onNotify(data)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, r: Int, status: Int) {
            // ★ 3.22.16 诊断：回一次就记一次往返耗时 —— 本地 controller 代答通常是几十毫秒，
            //   真的走了一次 HCI 往返会明显更长。三态核对的另一半。
            // ★ 3.22.17：同时喂 60 秒健康摘要（回调数 / 末次读数 / 距上次回调）。
            val nowResp = System.currentTimeMillis()
            rssiLastRespDt = if (rssiLastReqAt > 0L) nowResp - rssiLastReqAt else -1L
            rssiLastRespAt = nowResp
            rssiLastRespVal = r
            rssiLastRespStatus = status
            rssiWinResp.incrementAndGet()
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
                        AppLog.add(
                            "[直连] RSSI读失败统计(10s)：成功${rssiHistOk}｜失败${rssiHistFail}｜$top" +
                                "｜累计派发=${rssiReqOk}｜累计被拒=${rssiReqFail}｜末次往返=${rssiLastRespDt}ms"
                        )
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

        /* ★★★ 3.24.75（PLATE_0011 2026-11-21 08:46 硬证据）：
           **认证帧不能再"写了就算"** —— `g.writeCharacteristic()` 返回 false 时那一帧根本
           没进 ATT 层（Android 框架的 `mDeviceBusy` 在上一笔操作的 `onCharacteristicWrite` /
           `onDescriptorWrite` 回来之前一直是 true，此时所有写请求直接 false 丢弃）。

           而「唤醒①」是在 `writeDescriptor(CCCD)` 之后**同一个调用栈**里发出去的
           （见上方 3.20.44：不等回执就开认证）⇒ 那一刻 `mDeviceBusy` 必然为 true
           ⇒ **唤醒① 每一轮都被静默丢掉**，车机一条连接只收到一条唤醒帧。

           现场（蓝牙认证失败-20261121-085048，PLATE_0011）：
             08:46:06 / 12 / 18 / 24 / 30 / 35 连续 6 次「版本帧应答 超时 1600ms 无车机应答」，
             这 6 次**一条 `[抓包] ← RAW` 都没有** —— 车机一个字节都没回，不是"回慢了"，
             是它压根没被叫醒。08:46:39 人走到 -62dBm 后第一次就连上了
             （贴近后连接事件变密，被丢掉的那一帧才有机会"蒙对"）。

           ⇒ 改成**串行队列 + 返回值校验 + 补发**：
             · 顺序不变（先入先出），认证帧内容一个字节都不改；
             · 返回 false 就 40ms 后再试，最多 1 秒 —— 不再静默丢帧；
             · 补发成功 / 放弃各留一行日志，下次看包就能分清"车机没醒"和"车机拒收"。 */
        val authWriteQ = java.util.ArrayDeque<ByteArray>()
        var authWriteBusy = false
        fun pumpAuthWrite(attempt: Int) {
            if (!authWriteBusy) return
            if (!enabled || gatt !== g) {
                authWriteQ.clear()
                authWriteBusy = false
                return
            }
            val f = authWriteQ.peekFirst() ?: run { authWriteBusy = false; return }
            val ok = try {
                sc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                sc.value = f
                g.writeCharacteristic(sc)
            } catch (t: Throwable) {
                AppLog.add("[直连] ⚠ 认证帧写入异常：${t.message}")
                false
            }
            if (ok) {
                authWriteQ.pollFirst()
                if (attempt > 0) {
                    AppLog.add("[直连]    · 认证帧已补发（等 ${attempt * AUTH_WRITE_RETRY_MS}ms 链路才空）")
                }
                if (authWriteQ.isEmpty()) {
                    authWriteBusy = false
                } else {
                    handler.postDelayed({ pumpAuthWrite(0) }, AUTH_WRITE_GAP_MS)
                }
                return
            }
            if (attempt == 0) {
                AppLog.add("[直连] ⚠ 认证帧写入被上一笔操作占着 → 排队补发（旧版在这里直接丢帧）")
            }
            if (attempt >= AUTH_WRITE_MAX_TRIES) {
                AppLog.add(
                    "[直连] ✗ 认证帧等 ${AUTH_WRITE_MAX_TRIES * AUTH_WRITE_RETRY_MS}ms 仍写不进去 → " +
                        "放弃这一帧（${f.size}B），本轮到点判失败"
                )
                authWriteQ.pollFirst()
                if (authWriteQ.isEmpty()) authWriteBusy = false
                else handler.postDelayed({ pumpAuthWrite(0) }, AUTH_WRITE_GAP_MS)
                return
            }
            handler.postDelayed({ pumpAuthWrite(attempt + 1) }, AUTH_WRITE_RETRY_MS)
        }

        val io = object : BleAuthIo {
            override fun write(frame: ByteArray) {
                // 认证帧原样写出，一个字节都不改（铁律）
                authWriteQ.addLast(frame.copyOf())
                if (authWriteBusy) return
                authWriteBusy = true
                pumpAuthWrite(0)
            }
            override fun attachRx(listener: (ByteArray) -> Unit) { authRxSink = listener }
            override fun detachRx() { authRxSink = null }
        }

        val dk = runCatching {
            CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim()
                .ifEmpty { CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim() }
        }.getOrDefault("")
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
                    // ★ 3.24.42：判决发布 —— 成功也是明确事实，等待方据此立刻发帧
                    authVerdictDetail = detail
                    authVerdictHard = false
                    authVerdictSeq++
                    // ★★★ 3.22.14：**落盘"这台车认证成功过"** —— 供 [scheduleReconnect] 判断
                    //   "认证失败该不该退避"。进程重启后 authOkCount 会归零，但凭据好坏不会变，
                    //   所以必须持久化，否则每次冷启动头几次失败又要退到 10s/30s。
                    try {
                        if (CredentialManager.get("ble.everAuthOk", "").isEmpty()) {
                            CredentialManager.put("ble.everAuthOk", "1")
                        }
                    } catch (_: Throwable) {}
                    reauthStreak = 0   // ★ 3.20.33：重认证成功了，连败计数清零
                    authSameLinkStreak = 0   // ★ 3.21.30：同连接重跑额度随这次成功一起复原
                    authHoldRounds = 0       // ★ 3.22.12：静默保持轮数一并清零
                    legacyVerTimeoutStreak = 0   // ★ 3.23.6：认证成功 ⇒ 版本帧超时计数清零
                    lastAuthOkAt = System.currentTimeMillis()
                    // ★★★ 3.21.06：**停在这一档并落盘**（原来是 `legacyUidIdx = 0`）。
                    //   归零的前提是"候选 0 恒正确"，实测不成立：授权账号 / 冷启动时云端还没同步回
                    //   shared_bt_phone，候选 0 会 40，轮换到第 k 个才通过；归零 ⇒ 下次又从错的开始，
                    //   每轮重认证都白撞一次 40（断连重连 1.5~3s + 车机 24s 清理墙配额）。
                    if (!authUsesNewKey) {
                        try {
                            CredentialManager.put(CredentialManager.BLE_UID_GOOD_IDX, legacyUidIdx.toString())
                        } catch (_: Throwable) {}
                        AppLog.add("[直连] ✓ 记住这个 uid 档位 → 下次直接用它（第 ${legacyUidIdx + 1} 个候选）")
                    }
                    // ★★★ 3.20.64（用户 2026-10-30）：**这里不再归 1**。
                    //   counter 走进程级单调递增（见 ctrlCounter 的说明）—— 重认证后沿用旧值继续往上，
                    //   避免"车端还没换会话、我方已把号退回 1"导致被判重放吞帧。
                    // ★★★ 3.20.23：走唯一入口 —— 它内部会 `removeCallbacks(reconnectFire)`。
                    //   这就是「225 次自掐」的根治点：认证一通过，那个 1.5 秒后醒来"检查连接"的
                    //   闹钟必须当场消失。原来这里是裸赋值，闹钟留着，1.5s 后醒来把活连接拆了重建，
                    //   拆完再认证成功、再留着闹钟 …… 8.5 分钟 225 轮。
                    setPhase(Phase.LIVE)
                    /* ★ 3.24.75：号是对的（车机认了）⇒ 清掉「需要补填车主号」标记，
                       否则那个弹层会在下次进 App 时又冒出来。 */
                    try {
                        if (CredentialManager.get(CredentialManager.BLE_OWNER_PHONE_NEED).trim() == "1") {
                            CredentialManager.put(CredentialManager.BLE_OWNER_PHONE_NEED, "")
                            AppLog.add("[直连] ✓ 认证已通过 → 清除「补填车主手机号」待办")
                        }
                    } catch (_: Throwable) {}
                    AppLog.add("[直连] ✓✓ 认证通过（$detail）→ 进入 LIVE：保持连接、复用连接控车、蓝牙取车况")

                    // ★ 官方在认证前一律关掉「已存在连接就重建」的分支；我们这里连接已建立，
                    //   认证通过后不再动链路 —— 后续控车直接写（这就是"连接后直接认证"）。
                    // ★★★ 3.20.33（用户 2026-10-27「为什么有车况查询？」）：**认证通过后首查删了**。
                    //   技证（diag-20261027-121629 / PLATE_0004，DK 新钥匙）：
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
                    AppLog.add("[直连] ✗ 认证失败（$detail）")
                    // ★ 3.24.42：失败也发布 —— hard=真·判死（凭据不对），soft=丢帧还会重跑
                    authVerdictDetail = detail
                    authVerdictHard = isHardAuthFail(detail)
                    authVerdictSeq++
                    // ★★★ 3.20.88：code=40 = 车机不认这个 uid11（车主号不对），换个候选再试。
                    //   只在还有别的候选时才轮换；换到最后一个仍 40，说明凭据里压根没有车主号，
                    //   那是「扫码授权拿到的号不对」，得重新扫码，不是靠重连能好的。
                    if (detail.contains("isUserInfoAuthPass=40")) {
                        val n = runCatching { LegacyBleFrames.uidCandidates().size }.getOrDefault(1)
                        if (n > 1) {
                            legacyUidIdx = (legacyUidIdx + 1) % n
                            AppLog.add("[直连] ↻ 车机 code=40（不认这个 uid11）→ 换第 ${legacyUidIdx + 1}/$n 个候选重试")
                        } else {
                            /* ★ 3.24.75：把「为什么 40」写准。
                               PLATE_0042（授权账号，nubia NX741J，12:27:30~12:29:46）：
                                 扫码响应里**只有一个** 11 位号（192****6159），重跑 20+ 轮全是 code=40；
                                 KA 应答里 checkIkeyValid=0 —— 车机明确说「这把钥匙无效」。
                               而本机既没账号也没密码（"还没填比亚迪账号 / 密码"），
                               账号线那条唯一能挖到车主号（empowerMobile）的路也走不了。
                               ⇒ 这时再喊「重新扫码」是错的：扫码还是同一个号。 */
                            val hasAcct = CredentialManager.get(CredentialManager.BYD_USERNAME).trim().isNotEmpty() &&
                                CredentialManager.get(CredentialManager.BYD_PASSWORD).trim().isNotEmpty()
                            AppLog.add(
                                "[直连] ⚠ 车机 code=40 且只有 1 个 uid 候选 —— 车机不认这把钥匙的号。" +
                                    if (hasAcct) {
                                        "本机有账号密码 → 可走「账号线」重挖车主号后再试（授权账号挖 empowerMobile）"
                                    } else {
                                        "本机没有账号密码，扫码线只拿到确认扫码那个账号的号；" +
                                            "授权账号请到「设置」填这个账号的手机号+密码（账号线才挖得到车主号），" +
                                            "或让车主本人手机扫码（扫码线那时拿到的才是车主号）"
                                    }
                            )
                            /* ★★★ 3.24.75（用户 2026-11-21 追问「为什么没弹输入框」）：
                               **这才是补填弹层该出手的时刻。**
                               3.24.22 只在「扫码 ok 且 phone 为空」时弹 —— 实测永远不成立：
                               授权账户扫码拿到的是它**自己的** 11 位号，形态合法、车机不认。
                               现在以「车机明确拒号（40）+ 候选只剩一个」为判据：
                                 · 置持久标记 → 后台没弹成，下次进 App 也补弹（ownerPhonePending）；
                                 · 主界面活着 → 立刻弹（pushLegacyPhoneNeed）；
                                 · 10 分钟节流 —— 重连循环会反复撞同一个 40。 */
                            val nowNp = System.currentTimeMillis()
                            if (nowNp - lastOwnerPhonePromptAt > 10 * 60_000L) {
                                lastOwnerPhonePromptAt = nowNp
                                try { CredentialManager.put(CredentialManager.BLE_OWNER_PHONE_NEED, "1") } catch (_: Throwable) {}
                                val msg = "车机拒绝了当前手机号（code=40）：这个账号多半是**授权账号**，" +
                                    "车机只认车主本人的手机号。请填一次车主（主账户）手机号。"
                                val shown = try {
                                    com.qinl.car.pub.wui.WebBridge.pushLegacyPhoneNeed(msg)
                                } catch (_: Throwable) { false }
                                AppLog.add(
                                    "[直连] → 已请求界面弹出「补填车主手机号」窗口" +
                                        if (shown) "（主界面在线，立即弹出）"
                                        else "（主界面不在，已记在本机：下次打开 App 自动弹出）"
                                )
                            }
                        }
                    }
                    // ★★★ 3.21.30：**先同连接重跑，不要立刻销毁客户端**。
                    //   认证帧发出去没应答，绝大多数是这一轮丢了帧，GATT 对象本身是好的。
                    //   重跑整套 1~2 秒 vs 重建客户端 3~8 秒 —— 弱信号下这是能救回一整个体感的差别。
                    //   次数用完（[AUTH_SAME_LINK_MAX]）才落到原来的「断开重连」。
                    //   ⚠ 注意不要先 setPhase(WAIT_RETRY)：那会让重连/拉活路径看到一个中间态，
                    //     在重跑真正开始前插一脚。phase 留到真要走重建时再改。
                    if (retryAuthSameLink(detail)) {
                        // 已安排同连接重跑：不动链路、不走退避、不切 phase
                    } else {
                        setPhase(Phase.WAIT_RETRY)
                        // ★ 3.20.80：认证失败 ≠ 客户端失效 —— 只断开，登记留着
                        detachKeepAlive()
                        scheduleReconnect()
                    }
                }
            }
        )
        authSession = sess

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
        //   这里参照：uid11 + pwd14 在认证入口一并传入，认证通过后直接用同一条连接发控制帧。
        val isNewKey = proto == 1 && protoState == 1 && dk.isNotEmpty()
        authUsesNewKey = isNewKey
        var legacyUid = ""
        var legacyPwdHex = ""
        if (!isNewKey) {
            // ★★★ 3.21.06：本进程第一次走老钥匙时，先把上次**认证成功**的那一档读回来 ——
            //   冷启动直接命中对的号，不再先撞一轮 code=40。
            if (!legacyUidIdxLoaded) {
                legacyUidIdxLoaded = true
                val saved = try {
                    CredentialManager.get(CredentialManager.BLE_UID_GOOD_IDX).trim().toIntOrNull()
                } catch (_: Throwable) { null }
                if (saved != null && saved >= 0) {
                    legacyUidIdx = saved
                    AppLog.add("[直连] · 沿用上次认证成功的 uid 档位：第 ${saved + 1} 个候选")
                }
            }
            val login = try { LegacyBleFrames.resolveLoginCandidates() } catch (_: Throwable) { null }
            val cands = login?.first ?: emptyList()
            if (cands.isNotEmpty()) {
                val pick = legacyUidIdx % cands.size
                legacyUid = cands[pick]
                // 轮换留痕：看得出这一轮用的是第几个候选（号本身脱敏，只留后 4 位）
                if (cands.size > 1) {
                    AppLog.add("[直连] · uid 候选 ${pick + 1}/${cands.size}：…${legacyUid.takeLast(4)}")
                }
            }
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
                // ★ 3.20.80：超时只断链，不销毁客户端（登记保留，下一轮 connect() 重挂）
                detachKeepAlive()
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
                CODE_CAR_CONDITION -> onCarCondition(pl, fromNotify = true)
                // ★ 3.20.13 微动开关排查：只观测、不动作。看到了就是"车机会上报"，再谈怎么用。
                CODE_MICRO_SWITCH -> {
                    AppLog.add("[抓包] ★★ 微动开关帧 type=0x25 (${pl.size}B) ${hex(pl)}")
                }
                // ★★★ 3.20.33：这两个以前落进 `else -> 忽略`，正是"解锁发了车没开"的病根。
                CODE_CAR_RANDOM -> onCarRandomChallenge(pl)
                CODE_AUTH_RESULT -> onAuthResultLive(pl)
                else -> {
                    AppLog.add(
                        "[直连] ← 下行帧 type=0x%02x（忽略）%s".format(type, hex(pl))
                    )
                }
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
        if (echo in 0x01..0x3F) {
            // ★ 3.24.34：全局「最近回执」时刻 —— 联动链判链路半死用（见 [lastCtrlAckAt]）
            lastCtrlAckAt = System.currentTimeMillis()
            if (result == 1) ackOkAt[echo] = System.currentTimeMillis()
            // ★★★ 3.21.48：把结果投给「事后确认」观察窗。
            //   必须放在 `cmdDeferred ?: return` 之前 —— sendCommandNoWait 压根不挂 cmdDeferred，
            //   放后面就永远投不到，而自动控车/靠近解锁走的正是那条路。
            //   这里只 complete 一个 Deferred，不 await、不加锁 ⇒ 对体感零影响。
            deliverConfirm(echo, result)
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
     *   diag-20261027-121629（PLATE_0004，12:08:16）里我方**根本没发 AppRnd**，车机自己发了一条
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
    /**
     * ★★★ 3.21.30：认证没跑完（帧级超时 / 车机全程不应答）→ **在同一条 GATT 上整套重跑**。
     *
     * 和 [tryReauth] 的分工：
     *   · [tryReauth] 处理「车机主动作废会话」—— 车机还在谈，只是旧密钥不认；
     *   · 本方法处理「认证帧发出去没有任何应答」—— 多数是这一轮丢了帧，链路对象本身完好。
     *
     * 为什么值得做：老钥匙要 3 次往返、任一次丢帧就整轮失败，而重建客户端要 3~8 秒。
     * 同一条连接上重跑整套只要 1~2 秒，弱信号下这笔账差 5 倍以上（元Pro 40 秒就是这么来的）。
     *
     * @return true = 已经安排重跑（调用方不要再断开）；false = 次数用尽或链路对象已失效，交给原逻辑重建。
     */
    private fun retryAuthSameLink(reason: String): Boolean {
        if (!enabled) return false
        /* ★★★ 3.23.6：**老钥匙版本帧连续 2 轮无应答 ⇒ 断开重建，不再同连接重跑。**
           为什么单列这一条：版本帧是老钥匙第一步，车机对重复的唤醒帧不保证复位状态机，
           同连接重跑常常就是几十轮空转（diag-20261111-085123：36 次超时只成功 1 次）。
           而重连后车机重新走一遍唤醒，成功率明显更高。
           其它失败原因（口令帧超时、code=40 等）仍走原来的同连接重跑 —— 那些确实是丢帧。 */
        if (reason.contains("版本帧应答 超时")) {
            legacyVerTimeoutStreak++
            if (legacyVerTimeoutStreak >= legacyVerTimeoutMax) {
                AppLog.add(
                    "[直连] 版本帧第 ${legacyVerTimeoutStreak} 轮无应答 → **不再同连接重跑，断开重建**" +
                        "（老钥匙唤醒状态机不保证复位，原地重跑只会空转）"
                )
                return false
            }
        } else {
            legacyVerTimeoutStreak = 0
        }
        if (gatt == null || sendChar == null) {
            AppLog.add("[直连] ⚠ 认证未成（$reason）但链路对象已失效 → 交给重连")
            return false
        }
        if (authSameLinkStreak >= AUTH_SAME_LINK_MAX) {
            /* ★★★ 3.22.12：**额度用完后不再销毁**，先进入「静默保持」。
               —— 采样靠 `readRemoteRssi`（HCI 层），跟认证成败无关。销毁 = 把正在出数的
                  采样器一起扔掉（A 包 26 秒真空就是这么来的）。这里只做两件事：
                    ① 撤掉 LIVE 看门狗（它就是靠"2.5s 未进 LIVE"判死的，不撤会在静默第一秒
                       就把这条正在采样、可能马上就要连上的链路掐掉）；
                    ② 5 秒后重试一次认证，最多 6 轮（30 秒）。
                  期间 phase 保持 AUTHING：inFlight() 为真 ⇒ reconnectFire 只复查、不发连接请求。 */
            if (authHoldRounds < AUTH_HOLD_MAX_ROUNDS) {
                authHoldRounds++
                authSameLinkStreak = 0
                AppLog.add(
                    "[直连] ⏸ 认证未成（$reason）→ **保持连接静默采样** " +
                        "${AUTH_HOLD_RETRY_MS / 1000}s 后重试（第 $authHoldRounds/$AUTH_HOLD_MAX_ROUNDS 轮｜" +
                        "不销毁 GATT、RSSI 采样不断、不走重连退避）"
                )
                cancelLiveWatchdog()
                handler.postDelayed({
                    if (enabled && gatt != null && phase == Phase.AUTHING) {
                        authStarted.set(false)
                        try { authSession?.cancel() } catch (_: Throwable) {}
                        startAuth()
                        armLiveWatchdog()
                    }
                }, AUTH_HOLD_RETRY_MS)
                return true
            }
            AppLog.add(
                "[直连] ✗ 同连接重跑 $AUTH_SAME_LINK_MAX 次 + 静默保持 $authHoldRounds 轮仍未成（$reason）→ " +
                    "判这条链路真废了，销毁重建"
            )
            return false
        }
        authSameLinkStreak++
        AppLog.add(
            "[直连] ⟳ 认证未成（$reason）→ 同一连接上重跑整套认证（第 ${authSameLinkStreak}/$AUTH_SAME_LINK_MAX 次，" +
                "不销毁 GATT、不走重连退避）"
        )
        authStarted.set(false)
        try { authSession?.cancel() } catch (_: Throwable) {}
        handler.post {
            if (enabled && gatt != null) {
                startAuth()
                // ★ 3.21.30：看门狗是一次性的（到点自己把 task 置空），重跑必须**重新布防**，
                //   否则这一轮再卡住就没人兜底了，只能干等到下一次断连。此时 phase=AUTHING ⇒ 用短预算。
                armLiveWatchdog()
            }
        }
        return true
    }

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
            detachKeepAlive()
            scheduleReconnect()
            return
        }
        if (gatt == null || sendChar == null) {
            AppLog.add("[直连] ⚠ 会话作废但链路对象已失效 → 断开重连")
            setPhase(Phase.WAIT_RETRY)
            // ★ 3.20.80：只断开、不销毁（gatt 已空时本调用是空操作）
            detachKeepAlive()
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
    fun ingestCarCondition(pl: ByteArray) = onCarCondition(pl, fromNotify = false)

    /** 3.20.91 核对用：上一帧 0x3D 的原始 payload（做帧间差异，判「微动按下」有没有专属位）。 */
    @Volatile private var lastPlHex: String? = null
    @Volatile private var lastPlBytes: ByteArray? = null
    @Volatile private var lastPlAt: Long = 0L

    /**
     * @param fromNotify true = GATT Notify 回调被动收到（**事件**，可参与微动判定）；
     *                   false = 我方主动查询后车机回的应答（**应答**，绝不能当微动事件，见文档坑 5.3）。
     */
    private fun onCarCondition(pl: ByteArray, fromNotify: Boolean) {
        val st = CarConditionStatus()
        val ok = try { BtJniUtils.parseCarConditionStatus(st, pl) } catch (_: Throwable) { false }
        if (!ok) {
            AppLog.add("[直连] ← 车况帧解析失败（so 返回 false）")
            return
        }
        val now = System.currentTimeMillis()
        /* ★★★ 3.23.53：车内/车外状态机。**两种来源都喂** ——
           查询应答报的也是真实门位，对「主驾门关→开→关」的翻转判定和「静止 6 小时」的
           计时同样有效；只喂 Notify 会让"车静置时一帧事件都不推"的会话永远没有事件计时。 */
        try { com.qinl.car.pub.CabinPresence.onCarCondition(st) } catch (_: Throwable) {}
        // ★★★ 3.20.92：只有 **Notify 事件包** 才参与微动判定；查询应答直接跳过（文档坑 5.3）。
        if (fromNotify) {
            /* ★ 3.23.40：把原始 payload 第 13 字节（车辆状态）一并交给微动判定。
               上电/启动时车机也会连推两帧 0x3D，锁/门/窗全没动，只有这个字节在变。 */
            val vehRaw = if (pl.size > 13) pl[13].toInt() and 0xFF else -1
            try { com.qinl.car.pub.MicroSwitchGate.onNotify3d(st, now, vehRaw) } catch (_: Throwable) {}
        } else {
            // ★ 3.21.09：查询应答是车机对"现在什么状态"的直接回答 ⇒ 拿去校准「按压前是否已锁」。
            //   没有它，冷启动后还没推过任何事件帧时的第一次按压会因判不出"已上锁"而失败。
            try { com.qinl.car.pub.MicroSwitchGate.seed(st, now) } catch (_: Throwable) {}
        }
        // ★★★ 3.20.91（用户 2026-11-03「在车边按一下微动，车机就发一帧 0x3D，车本身不动」）：
        //   弄清「微动/后备箱按钮」到底有没有专属位，只能看**原始 payload 的帧间差异**：
        //     · 与上帧**逐字节完全一致** ⇒ 车机只是被触发重发，帧里没有按钮身份 ⇒ 只能靠
        //       「重复帧 + RSSI 贴近」当弱信号，且分不清是微动还是后备箱按钮；
        //     · 有某位变化       ⇒ 那就是专属位，能 100% 识别按下的是哪个按钮。
        //   ⚠ 纯核对：只写日志，不参与任何判定。
        run {
            val hex = pl.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
            val prevHex = lastPlHex
            val prevBytes = lastPlBytes
            val gap = if (lastPlAt == 0L) -1L else now - lastPlAt
            when {
                prevHex == null -> AppLog.add("[直连] 0x3D 首帧 len=${pl.size} hex=$hex")
                prevHex == hex -> AppLog.add("[直连] 0x3D ·重复帧（与上帧逐字节一致，间隔 ${gap}ms）len=${pl.size}")
                else -> {
                    val sb = StringBuilder()
                    if (prevBytes != null && prevBytes.size == pl.size) {
                        for (i in pl.indices) {
                            val a = prevBytes[i].toInt() and 0xFF
                            val b = pl[i].toInt() and 0xFF
                            if (a != b) sb.append(" [").append(i).append("]").append("%02X".format(a)).append("→").append("%02X".format(b))
                        }
                    }
                    AppLog.add(
                        "[直连] 0x3D ·变化帧（间隔 ${gap}ms）" +
                            (if (sb.isEmpty()) "（长度/内容差异，逐字节未能对齐）" else sb.toString())
                    )
                }
            }
            lastPlHex = hex
            lastPlBytes = pl.copyOf()
            lastPlAt = now
            // ★★★ 3.21.11：喂给「0x3D 实时」面板（内存环形表，不写盘）。
            //   每一帧都记（Notify 事件与查询应答都记，用 fromNotify 区分）——
            //   用户按门把手时能当场看到车有没有推帧、推了什么锁位。
            try {
                com.qinl.car.pub.Micro3dMonitor.push(
                    at = now,
                    fromNotify = fromNotify,
                    hex = hex,
                    locks = intArrayOf(
                        st.doorLockLeftFront.toInt() and 0xFF,
                        st.doorLockLeftRear.toInt() and 0xFF,
                        st.doorLockRightFront.toInt() and 0xFF,
                        st.doorLockRightRear.toInt() and 0xFF,
                    ),
                    doors = intArrayOf(
                        st.doorLeftFront.toInt() and 0xFF,
                        st.doorLeftRear.toInt() and 0xFF,
                        st.doorRightFront.toInt() and 0xFF,
                        st.doorRightRear.toInt() and 0xFF,
                    ),
                    windows = intArrayOf(
                        st.doorWindowPercentLeftFront.toInt() and 0xFF,
                        st.doorWindowPercentLeftRear.toInt() and 0xFF,
                        st.doorWindowPercentRightFront.toInt() and 0xFF,
                        st.doorWindowPercentRightRear.toInt() and 0xFF,
                    ),
                )
            } catch (_: Throwable) {}
        }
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
        // ★ 3.21.81：收到过 0x3D ⇒ 本车是「新车机 / 认码」⇒ 启动熄火自学习永久不参与（用户 2026-11-09 定）
        try { appCtx?.let { com.qinl.car.pub.wui.BleRuntime.markCond3dSeen(it) } } catch (_: Throwable) {}
        // ★ 映射成与云端同键名的 brief（界面直接能显示，不需要第二套解析）
        latestBriefJson = buildBrief(st)
        // ★★★ 落库：让 CarStateGate 一套判定同时吃云端与蓝牙（不再另起 store）
        try {
            CarStateGate.recordBle(st, now)
        } catch (t: Throwable) {
            AppLog.add("[直连] ⚠ recordBle 异常：${t.message}")
        }
        // ★★★ 3.21.50（用户 2026-11-06「3d 实时接收了，为什么不更新 APP 数据和卡片」）：
        //   0x3D 一到就刷**显示层**，不再等 WebView 的 setInterval —— 那个定时器在息屏/后台会被
        //   系统挂起，而靠近解锁恰恰都发生在那个时候，于是「数据实时到了、界面和卡片不动」。
        //   落盘 + 桌面卡片 + 媒体卡片由 BleBriefSink 统一做（1.5 秒合并一拍，不多耗电）；
        //   主界面在就顺手推一份，不在就跳过（回前台会自己拉一次）。
        //   ⚠ 必须放在 latestBriefJson / recordBle 之后：它读的就是这两份刚写好的值。
        try { com.qinl.car.pub.BleBriefSink.onBleCondition(latestBriefJson, now) } catch (_: Throwable) {}
        AppLog.add("[直连] ← 车况（蓝牙）：${st.toChineseSummary()}")
        // ★★★ 3.21.48（用户 2026-11-06「0x3d 也能加入解锁和锁车判据」）：
        //   车况帧是**执行结果**最硬的证据 —— 比 0x24 回执强（回执只代表"受理"，且老钥匙常不回）。
        //   解锁成功后锁位由「已锁」翻成「未锁」，锁车反之；锁位一对上就判本条**确实执行了**，
        //   让「事后确认」提前收工，不必再走重认证 + 补发。
        //
        //   ⚠ 四道门，缺一不可（否则旧帧/无关帧会把失败误判成成功）：
        //     ① 有正在等的控车；② 动作是解锁/锁车；③ 在观察窗内；④ 锁位真的吻合预期。
        run {
            val d = confirmDeferred ?: return@run
            if (d.isCompleted) return@run
            val cmd = confirmCmd
            if (cmd !in CONFIRM_BY_CONDITION) return@run
            if (now - confirmAt > POST_CONFIRM_MS + CONFIRM_3D_EXTRA_MS) return@run
            val lockedNow = runCatching { BtJniUtils.isDoorLockLocked(st) }.getOrNull() ?: return@run
            if (lockedNow == (cmd == 0x07)) {
                AppLog.add(
                    "[直连] ✓ 0x3D 佐证 cmd=0x%02x 已执行（锁位=%s，距发帧 %dms）"
                        .format(cmd, lockedNow, now - confirmAt)
                )
                d.complete(1)
            }
        }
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
     *   · `ac_on` ← `airConditionerStatus` 原值直判（1=开/2=关；0=残缺帧不写键）
     *     这是 **A/C 压缩机（AC 档）**，不是空调总开关 —— 3.20.87 起不再写 `air_on`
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

            // ★★★ 3.20.85 空调三态 + 键名补齐（diag-122412「空调问题」）：
            //   ① 编码：0x3D `airConditionerStatus` **1=开 / 2=关**。三条独立证据同向：
            //      静态分析 payload[13]=0x20 ⇒ 空调关（byd-qinl-protocol/SKILL.md）、
            //      同帧交叉标定（PLATE_0024 蓝牙空调=1 与云端 air_on=true 同拍）、
            //      云端面板 `status` 2=关/1=开（SKILL.md）。原 native `isACStateOn` 不区分
            //      残缺值，改为按原值直判。
            //   ② 上电后头几分钟 0x3D 是**残缺帧**，实测空调字段=0（PLATE_0003 18:36 三拍）
            //      —— 0/其它值不是「已关闭」，不写键（= 读不出），交回云端口径，绝不硬猜。
            //   ③ UI 空调卡片只读 `air_on`（app.js syncAcUI），以前只写 `air_con_on` ⇒
            //      蓝牙读到的空调真值永远到不了界面（BLE overlay 键名没对上），补写 `air_on` 双键。
            val acRaw = runCatching { s.airConditionerStatus.toInt() and 0xFF }.getOrNull()
            if (acRaw == 1 || acRaw == 2) {
                // ★★★ 3.20.87：`airConditionerStatus` 是 **A/C 压缩机（AC 档）**，不是空调总开关。
                //   只写 ac_on（AC 档）+ 兼容旧键 air_con_on，**不再写 air_on** ——
                //   air_on 交给云端按「风量是否在吹」判，避免蓝牙用 AC 档覆盖云端正确值
                //   （关 AC 档 ≠ 空调关，吹风还在）。
                o.put("ac_on", acRaw == 1)
                o.put("air_con_on", acRaw == 1)
            }

            if (locked != null) o.put("locked", locked)
            if (stalled != null) o.put("engine_on", !stalled)
            val gear = s.powerGear.toInt() and 0xFF
            if (gear in 1..9) o.put("power_gear", gear)

            // ★★★ 3.16.82（A）：尾门（后备箱）—— 官方 so 的 `doorRearDoor`，1=关 / 2=开。
            //   只认 1/2，其它值不写这个键（判不出就交给云端记忆窗，绝不硬猜）。
            val rearDoor = s.doorRearDoor.toInt() and 0xFF
            if (rearDoor == 1 || rearDoor == 2) o.put("trunk_open", rearDoor == 2)

            /* ═══════════════════════════════════════════════════════════════════
               ★★★ 3.24.24：把 0x3D 里**一直没用**的 6 个字段补上。
               依据：静态分析官方 `parseCarConditionStatus @0x56b04`（1736B）逐字段位提取，
               与 `CarConditionStatus.toChineseSummary()` 的字段顺序/中文名完全对齐；
               `payload[13] 高 4 位 = 空调档` 那条老结论（0x20⇒关）在新位图里同样成立，
               说明这张表是对的（详见 3.24.24 分析报告）。
               ═══════════════════════════════════════════════════════════════════ */

            // ① 前机盖 —— `doorFrontEngine`，与门同编码（1=关 / 2=开）。
            //    ⚠ 编码未实车确认，所以沿用尾门那套保守策略：只有 1/2 才写键。
            //    为什么值得加：机盖没关死也能锁车，属于安全项。
            val hood = s.doorFrontEngine.toInt() and 0xFF
            if (hood == 1 || hood == 2) o.put("hood_open", hood == 2)

            // ② 尾门锁 —— `doorLockRearDoor`，与四门锁同编码（1=已锁 / 2=未锁）。
            //    注意这与 `trunk_open`（尾门开闭）是两个独立位：尾门关着但没锁是常见状态。
            val rearLock = s.doorLockRearDoor.toInt() and 0xFF
            if (rearLock == 1 || rearLock == 2) o.put("trunk_locked", rearLock == 1)

            // ③ 天窗开度 —— `sunroofPercent`，整字节 0~100（与四窗百分比同一个解析器）。
            //    秦L 中高配带天窗；没天窗的车这字节实测恒 0，0 与"关着"语义一致，不误报。
            val sunPct = s.sunroofPercent.toInt() and 0xFF
            if (sunPct in 0..100) {
                o.put("sunroof_pct", sunPct)
                o.put("sunroof_open", sunPct > 0)
            }

            // ④ 天窗位置 —— `sunroofLocation`，枚举（1=关 / 2=开 / 其它=运动中或无效）。
            val sunLoc = s.sunroofLocation.toInt() and 0xFF
            if (sunLoc == 1 || sunLoc == 2) o.put("sunroof_loc", sunLoc)

            // ⑤ READY 灯 —— `readyLight`（1=灭 / 2=亮）。上电不启动时 READY 灭、档位已 ON，
            //    是「临时下车判熄火」之外另一条独立旁证。
            val ready = s.readyLight.toInt() and 0xFF
            if (ready == 1 || ready == 2) o.put("ready", ready == 2)

            // ⑦ ★★★ 3.24.35：**逐门开合**（卡片自绘车模四门描边用）——
            //    `doorLeftFront / doorRightFront / doorLeftRear / doorRightRear`，
            //    与门同族编码 1=关 / 2=开；只有 1/2 才写（其它值=null 未上报，绝不硬猜）。
            //    顺序与云端 doors_open 一致 = 左前 / 右前 / 左后 / 右后。
            fun doorOpen(b: Byte): Boolean? = when (b.toInt() and 0xFF) {
                1 -> false; 2 -> true; else -> null
            }
            o.put("doors_open", org.json.JSONArray(listOf(
                doorOpen(s.doorLeftFront), doorOpen(s.doorRightFront),
                doorOpen(s.doorLeftRear), doorOpen(s.doorRightRear),
            )))

            // ⑥ 车辆状态字节 —— `carStatus`（低 4 位，0~15）。语义未知，**只给原始值不解释**：
            //    它是微动核对里那个 `vehRaw = pl[13] & 0x0F` 的同一个量，
            //    记录下来供日后对齐，任何判定都不读它。
            val carSt = s.carStatus.toInt() and 0x0F
            o.put("car_status", carSt)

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

    /**
     * ★★★ 3.20.57（铁律「不许显示层掩盖底层失败」）：控车回执 `result == 1` **只代表车机受理了
     *   这条帧**，不代表动作真的执行了 —— 原来这里写「已解锁 / 已锁车」，是把受理当结果。
     *
     *   实证（2026-10-29 20:09 自动 / 20:11 手动，同一天同一台车）：
     *   · 两次回执都是 `结果=1`（24E5 帧），**一次车开了、一次车一动没动**；
     *   · 没开的那次，0x3D 四门锁位自始至终 `2/2/2/2`，连一个中间态都没有
     *     ⇒ 不是"开了又锁回"，是**根本没执行**；
     *   · 结论：`result` 字段**不区分执行结果**，拿它报「已解锁（门位=0x00）」就是假成功。
     *
     *   ⇒ 文案只陈述"已受理"。真值判据：新钥匙看 0x3D（门位/锁位），老钥匙看云端 106 字段。
     */
    private fun ctrlOkText(echo: Int, doors: Int): String = when (echo) {
        0x05 -> "车机已受理解锁（门位=0x%02x）".format(doors)
        0x07 -> "车机已受理锁车（门位=0x%02x）".format(doors)
        else -> "车机已受理（回显=0x%02x 门位=0x%02x）".format(echo, doors)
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

    /** getCtrlCodeUnlockFourDoors —— 解锁四门 */
    const val CTRL_UNLOCK_FOUR_DOORS = 0x05

    /** 锁四门（官方 so：LOCK=0x07）。 */
    const val CTRL_LOCK_DOORS = 0x07

    private fun hex(b: ByteArray): String =
        if (b.isEmpty()) "" else b.joinToString(" ") { "%02X".format(it) }

    // ══════════════════════════════════════════════════════════════════════
    // 写帧 / 轮询
    // ══════════════════════════════════════════════════════════════════════

    /** 写一帧（NO_RESPONSE，官方同款：ATT 0x52）。控车帧与查询帧共用。 */
    /**
     * @param retryable ★ 3.20.75 补丁：**控车帧传 true**（写帧在 IO 线程，可以安全重试/补等）；
     *   车况查询帧在**主线程**调用（`handler.post` → [queryCarConditionNow]），传 false 走老路径，
     *   绝不在主线程上 sleep 出几百毫秒。
     * @return ★ 3.16.85：**帧是否真的交给蓝牙栈写出去了**。
     *   原来返回 Unit，调用方无从判断"写失败"与"写成功但车机没回执"——
     *   而「不等回执」那条路（见 [sendCommandNoWait]）的判据恰恰只能是"帧发出去了没有"，
     *   所以这里必须如实回报。既有调用点忽略返回值，行为不变。
     */
    private fun writeFrame(fr: ByteArray, what: String, retryable: Boolean = false): Boolean {
        val g = gatt
        val sc = sendChar
        if (g == null || sc == null) {
            AppLog.add("[直连] ⚠ $what 无法写出（链路/通道已失效）")
            return false
        }

        /* ★★★ 3.23.93：先等上一笔写的 onCharacteristicWrite 回调 —— 这才是"通道真的空闲"。
           现场（diag-20261115-143346）里 SEND_GAP(260)+WRITE_STEP(40)=300ms 之后写锁车帧，
           栈照样连拒 3 次，累计 480ms 都没放开；说明时间门根本挡不住弱信号下的空口重传。 */
        if (retryable) {
            val t0 = System.currentTimeMillis()
            val idle = waitWriteCbIdle(WRITE_CB_WAIT_MS)
            val waited = System.currentTimeMillis() - t0
            if (waited >= 150L) {
                AppLog.add(
                    "[直连] ⏳ $what 等上一笔写回调 ${waited}ms（" +
                        (if (idle) "已空闲" else "等满 ${WRITE_CB_WAIT_MS}ms 仍在忙，照写") + "）"
                )
            }
        }

        // ① 写通道空闲门：上一帧还在空口重传时写下一帧必被栈拒收（3.20.75 补丁 根治点）
        /* 保留为**兜底**：回调机制在这台 ROM 上不可用时（writeCbDead），只剩它挡。 */
        if (retryable && lastWriteAt > 0L) {
            val gap = WRITE_IDLE_MS - (System.currentTimeMillis() - lastWriteAt)
            if (gap in 1L until WRITE_IDLE_MS) {
                AppLog.add("[直连] ⏳ $what 写通道未空闲，补等 ${gap}ms（距上一帧 ${WRITE_IDLE_MS - gap}ms）")
                Thread.sleep(gap)
            }
        }

        // ② 写 + 失败重试
        val maxTry = if (retryable) WRITE_RETRY_MAX else 1
        var attempt = 0
        var ok = false
        /* ★ 3.23.93：退避递增 90 → 180 → 360。固定 90ms 在现场实测不够（3 次累计才 180ms）。 */
        var backoff = WRITE_RETRY_GAP_MS
        while (attempt < maxTry) {
            attempt++
            /* 登记"这一笔在飞"：成功入队后由 onCharacteristicWrite 减掉；
               失败（栈直接拒收）不会有回调，下面自己撤回。 */
            synchronized(writeCbLock) { writeCbPending += 1 }
            try {
                sc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                sc.value = fr
                ok = g.writeCharacteristic(sc)
            } catch (t: Throwable) {
                AppLog.add("[直连] ⚠ $what 写入异常：${t.message}")
                ok = false
            }
            if (!ok) {
                synchronized(writeCbLock) {
                    if (writeCbPending > 0) writeCbPending -= 1
                    writeCbLock.notifyAll()
                }
            }
            val hex = fr.joinToString("") { "%02x".format(it) }
            if (ok) {
                AppLog.add(
                    "[直连] >> $what ${fr.size}B $hex" +
                        if (attempt > 1) "（第 $attempt 次尝试写出）" else ""
                )
                lastWriteAt = System.currentTimeMillis()
                break
            }
            AppLog.add("[直连] ⚠ $what write=false（第 $attempt/$maxTry 次）通道被上一帧占着 $hex")
            if (attempt < maxTry) {
                Thread.sleep(backoff)
                backoff = minOf(backoff * 2, 720L)
            } else {
                // 全失败也要记账：别让下一步贴着这几次尝试立刻再写
                lastWriteAt = System.currentTimeMillis()
            }
        }
        // NO_RESPONSE 无回调驱动，固定 40ms 让蓝牙栈把包发出去（与主控同源）
        Thread.sleep(WRITE_STEP_MS)
        return ok
    }

    private fun startPoll(g: BluetoothGatt) {
        stopPoll()
        rssiLastRespAt = System.currentTimeMillis()
        rssiTimeoutStreak = 0
        rssiHealthAt = System.currentTimeMillis()
        rssiWinReq.set(0)
        rssiWinResp.set(0)
        rssiWinMiss.set(0)
        val job = object : Runnable {
            override fun run() {
                if (!enabled || gatt !== g) return
                val t0 = System.currentTimeMillis()
                // ★ 3.22.16 诊断：接住返回值 —— 旧写法 try{}catch 吞掉了一切，
                //   "请求都没派出去"和"派出去没回"在日志里长得一模一样。
                val ok = try { g.readRemoteRssi() } catch (_: Throwable) { false }
                rssiLastReqAt = t0
                rssiWinReq.incrementAndGet()
                if (ok) {
                    rssiReqOk++
                } else {
                    rssiReqFail++
                    rssiWinReject.incrementAndGet()
                    if (rssiReqFail == 1 || rssiReqFail % 20 == 0) {
                        AppLog.add("[直连] readRemoteRssi 返回 false ×$rssiReqFail（本地控制器拒派发，HCI 未发出）")
                    }
                }
                // ★ 3.22.16 诊断：3 个轮询周期一个回调都没有 ⇒ 记一次「无回调」
                val lr = rssiLastRespAt
                if (lr > 0L && t0 - lr > RSSI_POLL_MS * 3) {
                    rssiTimeoutStreak++
                    rssiWinMiss.incrementAndGet()
                    if (rssiTimeoutStreak == 1 || rssiTimeoutStreak % 10 == 0) {
                        AppLog.add(
                            "[直连] readRemoteRssi 已 " + ((t0 - lr) / 1000) + "s 无回调" +
                                "（累计第 $rssiTimeoutStreak 次；请求成功派发=${rssiReqOk}｜被拒=${rssiReqFail}）"
                        )
                    }
                } else if (rssiTimeoutStreak > 0) {
                    rssiTimeoutStreak = 0
                }
                dumpRssiHealth(t0)
                handler.postDelayed(this, RSSI_POLL_MS)
            }
        }
        pollTask = job
        handler.postDelayed(job, 200L)
    }

    /**
     * ★★★ 3.22.17：60 秒 RSSI 健康摘要（成功路径也要留痕）。
     *
     * 为什么需要它：3.22.16 的三态诊断只在失败时打日志，跑完三小时全是"没有失败记录"，
     * 而 `status=133 → status=8` 那一刻 RSSI 读数看起来完全健康 ——
     * 想证明「RSSI 一直在回、ATT 已经死了」时，手里一个字都没有，只能靠"没有失败日志"倒推。
     *
     * 四个数固定：窗口内**请求 / 回调 / 派发被拒 / 无回调**，外加末次读数与**距上次回调**。
     * 「距上次回调 > 5 秒」比 status=8 更早，是链路将死的先行指标：
     *   它 > 5 秒而没断 ⇒ 说明本地 controller 把 HCI 的旧值反复回给我们，空中链路已空。
     */
    private fun dumpRssiHealth(now: Long) {
        if (rssiHealthAt == 0L) { rssiHealthAt = now; return }
        if (now - rssiHealthAt < 60_000L) return
        val req = rssiWinReq.getAndSet(0)
        val resp = rssiWinResp.getAndSet(0)
        val reject = rssiWinReject.getAndSet(0)
        val miss = rssiWinMiss.getAndSet(0)
        val gapMs = if (rssiLastRespAt > 0L) now - rssiLastRespAt else -1L
        val gap = if (gapMs < 0L) "无" else String.format(java.util.Locale.US, "%.1fs", gapMs / 1000.0)
        val last = if (rssiLastRespVal == Int.MIN_VALUE) "无"
        else "${rssiLastRespVal}/status=${rssiLastRespStatus}/往返${rssiLastRespDt}ms"
        rssiHealthAt = now
        try {
            AppLog.add(
                "[直连] RSSI 健康(60s)：请求 $req｜回调 $resp｜派发被拒 $reject｜无回调 $miss 次" +
                    "｜末次 $last｜距上次回调 $gap" +
                    (if (gapMs > 5_000L) "（⚠ RSSI 也停了，空中链路大概率已死）" else "")
            )
        } catch (_: Throwable) {}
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
        startIdleKeepAlive()
    }

    private fun stopAlive() {
        aliveTask?.let { handler.removeCallbacks(it) }
        aliveTask = null
        stopIdleKeepAlive()
    }

    /**
     * ★★★ 3.24.69：空闲兜底保活（口径与证据见 [IDLE_KEEPALIVE_MS]）。
     *
     * 每 [IDLE_KEEPALIVE_TICK_MS] 检查一次：LIVE 态 + 距上次链路证据 ≥ [IDLE_KEEPALIVE_MS]
     * ⇒ 补一帧 op=0x01 车况查询。**只在完全没有其它 ATT 交互时才会触发**，
     * 探针正常时一次都不会发。
     */
    private fun startIdleKeepAlive() {
        stopIdleKeepAlive()
        // 以"现在"起算，不用 [lastAttAt] —— 那个可能是上一条连接留下的旧时刻，
        // 会让新连接刚建好就立刻补一帧，插进服务发现/认证的 ATT 队列里。
        lastIdleKaAt = System.currentTimeMillis()
        lastIdleKaLogAt = 0L
        idleKaCount = 0
        val job = object : Runnable {
            override fun run() {
                try {
                    if (enabled && phase == Phase.LIVE) {
                        val now = System.currentTimeMillis()
                        val lastEvidence = maxOf(lastAttAt, lastIdleKaAt)
                        val idle = if (lastEvidence > 0L) now - lastEvidence else -1L
                        /* ⚠ **不要拿 `attPendingAt` 当闸。**
                           2a00 读挂住恰恰是"这台车机不回读"的证据，而 ATT 队列堵着时
                           写也大概率发不出去（[queryCarConditionNow] → writeFrame 会自己失败）。
                           真堵死时多发一帧没有任何副作用；反过来，真因为读挂住而把这条
                           唯一的救命帧拦掉，链路就必死（8s 判死窗 > 车机 10s 空闲墙的余量
                           只剩 2s，来不及重连认证）。 */
                        if (idle >= 0L && idle >= IDLE_KEEPALIVE_MS) {
                            lastIdleKaAt = now
                            idleKaCount++
                            // 帧照发，日志每 60s 最多一行 —— 真死链时 7.5s 一帧，逐条打会刷爆诊断包。
                            if (now - lastIdleKaLogAt >= 60_000L) {
                                lastIdleKaLogAt = now
                                AppLog.add(
                                    "[直连] 💓 空闲保活：${idle}ms 无链路证据（探针=${if (attProbeOk) "曾可用" else "未证明"}）" +
                                        "→ 补车况查询，本连接累计 $idleKaCount 帧"
                                )
                            }
                            queryCarConditionNow("空闲保活")
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    // 只在"本任务仍是当前任务"时续挂 —— 否则 run() 内部触发的断开
                    // （stopAlive → stopIdleKeepAlive）会被 finally 又拉起来，变成断链后空转。
                    if (idleKaTask === this) handler.postDelayed(this, IDLE_KEEPALIVE_TICK_MS)
                }
            }
        }
        idleKaTask = job
        handler.postDelayed(job, IDLE_KEEPALIVE_TICK_MS)
    }

    private fun stopIdleKeepAlive() {
        idleKaTask?.let { handler.removeCallbacks(it) }
        idleKaTask = null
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
