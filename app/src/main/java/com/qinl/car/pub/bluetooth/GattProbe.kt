package com.qinl.car.pub.bluetooth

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
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 常连探测（3.16.28 从 3.15.83 回迁）—— **不依赖广播的第二种连接模型**。
 *
 * ── 为什么要它 ──────────────────────────────────────────────
 * 3.15.92 起公版改成「纯广播模式」：判定源 = 车机 BLE 广播的 RSSI，连接只在控车时按需建立。
 * 但部分机型（实测一加 PLR110 / Android 16）会把**应用层 BLE 扫描**整段限制掉：
 *   · `开扫 16s 仍未收到任何蓝牙广播`（扫不到 ≠ 车不在）；
 *   · 连接请求因为「没扫到过这个地址」也起不来，或起来后 20 秒认证没走完被车机踢。
 * 3.15.83 用的是另一套：**一条常驻的 `autoConnect` GATT 连接**，由系统底层在车机出现时自动连上，
 * 完全不看应用层扫描结果；连上后用 `readRemoteRssi()` 当距离。这套在受限机型上照常工作。
 *
 * ── 只做「连接 + 读强度」，不做任何控制 ─────────────────────
 *   ✅ connectGatt + readRemoteRssi + 服务发现 + 每 6s 读设备名(2a00)喂心跳
 *   ❌ 不写特征、不配对、不发任何比亚迪认证/控制帧
 *
 * ── 心跳为什么必要 ───────────────────────────────────────────
 * 车机有 ~24 秒「链路上没包就断」的空闲墙（3.14.141 实测每 24s 精确被踢）。
 * `readRemoteRssi` 走 HCI、不进 ATT 链路 ⇒ 必须再读一次设备名，让链路一直有包。
 * 2a00 属于 Generic Access（蓝牙规范强制），只读，不碰私有服务。
 */
object GattProbe {

    /** 无效 RSSI 哨兵（与 BleScanService.RSSI_INVALID 一致）。 */
    const val INVALID_RSSI = 100

    /** 连接态 RSSI 读取间隔。 */
    private const val RSSI_POLL_MS = 500L

    /** 心跳：读设备名。6s ⇒ 漏一次也只有 12s，离 24s 墙还有余量。 */
    private const val ALIVE_POLL_MS = 6_000L

    /** 断开后重连节奏。 */
    private const val RECONNECT_MS = 3_000L

    /** 断开当刻的快速重连（不等整个周期）。 */
    private const val RECONNECT_FAST_MS = 300L

    /** connectGatt 发出后多久无任何回调 = 挂死 → 重建客户端。 */
    private const val CONNECT_HANG_MS = 10_000L

    /**
     * ★★★ 3.16.53（用户 2026-10-18 拍板）：**连满 ~20s 主动断 + 立马重连**。
     * 车机对未认证连接有 24~35s 强拆墙（status=8；不同车机 24s/35s 都有实测）。
     * 被动等踢的害处：被踢那一瞬车机正在忙拆链路，探针 300ms 后秒重连容易撞
     * GATT 133（全库日志两天 6372 次，弱信号下直控第一步失败的大头）。
     * 主动断 = 我们赶在墙之前走**标准断开流程**，车机侧清理干净，重连成功率更高；
     * 断+连的空窗（≈1~2s）与被踢后重连相当，判定链无新增空档。
     * 取 20s：离实测最短的 24s 墙留 4s 余量（握不住时就当被动被踢，无额外代价）。
     */
    private const val MAX_HOLD_MS = 20_000L

    private val UUID_DEVICE_NAME: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")

    @Volatile private var enabled = false
    @Volatile private var connected = false
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var mac: String = ""
    @Volatile private var nameChar: BluetoothGattCharacteristic? = null

    /** 最近一次连接态 RSSI（无效时 = [INVALID_RSSI]，判定链只认 -127..-1）。 */
    @Volatile var rssi: Int = INVALID_RSSI
        private set

    /** 最近一次「读到有效 RSSI」的时刻（0 = 从未）。判定链用它算失联时长。 */
    @Volatile var lastAliveAt: Long = 0L
        private set

    @Volatile var lastConnectedAt: Long = 0L
        private set

    @Volatile var lastDisconnectAt: Long = 0L
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var pollTask: Runnable? = null
    private var aliveTask: Runnable? = null
    private var hangTask: Runnable? = null
    private var renewTask: Runnable? = null

    // ── 3.16.53 控车让路 ─────────────────────────────────────────
    /** 控车让路中（主动断开等待回调期间），STATE_DISCONNECTED 不触发重连。 */
    @Volatile private var deliberateDrop = false
    /** 控车让路的"断开确认"闩：onConnectionStateChange(DISCONNECTED) 到来时 countDown。 */
    @Volatile private var discLatch: CountDownLatch? = null

    private var retryCount = 0
    private var connectStartAt = 0L
    private var okCount = 0
    private var totalCount = 0
    private var beatOk = 0
    private var beatTotal = 0
    private var lastNoMacLogAt = 0L

    fun isRunning(): Boolean = enabled
    fun isConnected(): Boolean = enabled && connected

    /** 幂等启动；MAC 未知时静默等待（限频日志）；已绑定车机被换成别的 MAC ⇒ 立即重启到新地址。 */
    fun ensureStarted(ctx: Context) {
        val cur = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        } catch (_: Throwable) {
            ""
        }
        if (enabled) {
            // ★ 3.16.28：用户重绑/换车后，探针必须跟着换 MAC，否则会一直连旧车机（连不上也不报错）
            if (cur.isNotEmpty() && !cur.equals(mac, ignoreCase = true)) {
                AppLog.add("[GATT探针] 车机 MAC 变更 $mac → $cur ⇒ 重启探针")
                stop()
            } else {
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
        val m = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        } catch (_: Throwable) {
            ""
        }
        if (m.isEmpty()) {
            val now = System.currentTimeMillis()
            if (now - lastNoMacLogAt >= 60_000L) {
                lastNoMacLogAt = now
                AppLog.add("[GATT探针] 等待认车机（MAC 未知）— 车机被扫到后会自动开始")
            }
            return
        }
        val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            AppLog.add("[GATT探针] 蓝牙不可用 → 不启动")
            return
        }
        mac = m
        enabled = true
        retryCount = 0
        okCount = 0
        totalCount = 0
        beatOk = 0
        beatTotal = 0
        lastConnectedAt = 0L
        lastDisconnectAt = 0L
        lastAliveAt = 0L
        rssi = INVALID_RSSI
        AppLog.add("[GATT探针] ▶ 启动（常连模式）｜车机=$m｜不依赖广播扫描")
        openClient()
        handler.postDelayed(reconnectLoop, RECONNECT_MS)
    }

    fun stop() {
        if (!enabled) return
        enabled = false
        stopPoll()
        stopAlive()
        handler.removeCallbacks(reconnectLoop)
        renewTask?.let { handler.removeCallbacks(it) }
        renewTask = null
        closeClient()
        AppLog.add("[GATT探针] ■ 已停止｜RSSI $okCount/$totalCount｜心跳 $beatOk/$beatTotal")
    }

    /**
     * ★★★ 3.16.53 控车让路：**主动断开探针连接，并等到「断开确认」再放手**。
     *
     *   以前 beginAction 只调 stop()：stop 里 close() 是本地销毁客户端，ACL 断链在蓝牙栈里
     *   异步进行 ⇒ 主控通道立刻 connectGatt 会撞上还没释放干净的旧连接 —— 车机侧对"未认证
     *   旧连接 + 新建连请求"的处理就是沉默，主控干等 45s 报「蓝牙通信超时，车机未响应」
     *   （PLATE_0006 diag-20261018-200333 20:01:49 实锤）。
     *
     *   现在：先 `g.disconnect()`（走标准断链，车机开始清理）→ 等 STATE_DISCONNECTED 回调
     *   （≤2s 兜底，等不到也放行，主控自行建连，最坏退回现状不会更糟）→ 再 stop() 收尾。
     *   探针未运行 / 本就没连上 ⇒ 立即返回，零开销（广播模式路径不受影响）。
     *
     * @return true = 等到了断开确认（或本就没连接）；false = 超时放行
     */
    suspend fun releaseForAction(timeoutMs: Long = 2_000L): Boolean {
        if (!enabled) return true
        val g = gatt
        if (g == null || !connected) { stop(); return true }
        deliberateDrop = true
        val latch = CountDownLatch(1)
        discLatch = latch
        try { g.disconnect() } catch (_: Throwable) {}
        val t0 = System.currentTimeMillis()
        val got = withContext(Dispatchers.Default) { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        stop()                 // 断链已确认（或超时兜底）→ 收尾销毁客户端
        deliberateDrop = false
        discLatch = null
        AppLog.add(
            if (got) "[GATT探针] ⤵ 控车让路：断开已确认（等 ${(System.currentTimeMillis() - t0)}ms）→ 主控可建连"
            else "[GATT探针] ⤵ 控车让路：等断开回调超时 ${timeoutMs}ms → 放行主控（退回旧行为）"
        )
        return got
    }

    fun statusText(): String = when {
        !enabled -> "未运行"
        connected -> "已连接（RSSI $okCount/$totalCount｜心跳 $beatOk/$beatTotal）"
        else -> "未连接（重试 $retryCount 次）"
    }

    // ── 连接管理 ───────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun openClient() {
        val c = appCtx ?: return
        val m = mac
        if (m.isEmpty()) return
        val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) return
        val dev: BluetoothDevice = try {
            adapter.getRemoteDevice(m)
        } catch (t: Throwable) {
            AppLog.add("[GATT探针] MAC 非法：$m")
            return
        }
        connectStartAt = System.currentTimeMillis()
        // ★ autoConnect=true：由系统底层等车机出现即连，**不需要应用层扫描** ——
        //   这正是受限机型能用的关键（3.15.83 用的就是这条）。
        gatt = try {
            dev.connectGatt(c, true, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            AppLog.add("[GATT探针] connectGatt 异常：" + (t.message ?: t.javaClass.simpleName))
            null
        }
        // ★ 挂死看护：10s 内既没连上也没断开回调 ⇒ 客户端已废，重建
        hangTask?.let { handler.removeCallbacks(it) }
        val h = Runnable {
            if (enabled && !connected) {
                AppLog.add("[GATT探针] ⏱ 连接 10s 无回调 → 判定挂死，重建客户端")
                closeClient()
                openClient()
            }
        }
        hangTask = h
        handler.postDelayed(h, CONNECT_HANG_MS)
    }

    private fun closeClient() {
        val g = gatt
        gatt = null
        connected = false
        nameChar = null
        rssi = INVALID_RSSI
        try { g?.disconnect() } catch (_: Throwable) {}
        try { g?.close() } catch (_: Throwable) {}
    }

    private val reconnectLoop = object : Runnable {
        override fun run() {
            if (!enabled) return
            if (!connected) {
                val g = gatt
                if (g == null) openClient() else {
                    retryCount++
                    connectStartAt = System.currentTimeMillis()
                    val ok = try { g.connect() } catch (_: Throwable) { false }
                    if (!ok) {
                        closeClient()
                        openClient()
                    }
                }
            }
            handler.postDelayed(this, RECONNECT_MS)
        }
    }

    // ── GATT 回调 ──────────────────────────────────────────────

    private val cb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connected = true
                    lastConnectedAt = System.currentTimeMillis()
                    hangTask?.let { handler.removeCallbacks(it) }
                    val cost = if (connectStartAt > 0) (lastConnectedAt - connectStartAt) / 1000 else -1L
                    AppLog.add("[GATT探针] ✓ 已连接（耗时 ${cost}s｜status=$status）")
                    startPoll(g)
                    startAlive(g)
                    // ★ 3.16.53：连满 20s 主动断重连（赶在车机 24s 踢之前；见 MAX_HOLD_MS 注释）
                    renewTask?.let { handler.removeCallbacks(it) }
                    val renew = Runnable {
                        renewTask = null
                        if (!enabled || !connected || gatt !== g) return@Runnable
                        AppLog.add("[GATT探针] ⏳ 保持 ${MAX_HOLD_MS / 1000}s → 主动断开重连（赶在车机踢之前）")
                        // 只发 disconnect()、不 close()：断开回调到来后走与「被踢」完全相同的
                        // 300ms 重连路径（复用同一客户端 g.connect()）—— 时序与车机强拆对齐，
                        // 且避免 close() 注销回调后 ACL 异步断链没确认就重连的撞车风险。
                        try { g.disconnect() } catch (_: Throwable) {
                            try { closeClient(); handler.postDelayed(reconnectLoop, RECONNECT_FAST_MS) } catch (_: Throwable) {}
                        }
                    }
                    renewTask = renew
                    handler.postDelayed(renew, MAX_HOLD_MS)
                    handler.postDelayed({
                        if (!enabled || !connected || gatt !== g) return@postDelayed
                        try { g.discoverServices() } catch (_: Throwable) {}
                    }, 300L)
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val held = if (lastConnectedAt > 0) (System.currentTimeMillis() - lastConnectedAt) / 1000 else -1L
                    connected = false
                    stopPoll()
                    stopAlive()
                    nameChar = null
                    lastDisconnectAt = System.currentTimeMillis()
                    rssi = INVALID_RSSI
                    renewTask?.let { handler.removeCallbacks(it) }
                    renewTask = null
                    // ★ 3.16.53：控车让路等的就是这个回调 —— 通知 releaseForAction 放行主控
                    discLatch?.let { it.countDown(); discLatch = null }
                    AppLog.add("[GATT探针] ✗ 断开（status=$status｜保持 ${held}s｜心跳 $beatOk/$beatTotal）")
                    // deliberateDrop 期间不重连（stop() 已把 enabled 置 false，双保险）
                    if (enabled && !deliberateDrop) {
                        handler.removeCallbacks(reconnectLoop)
                        handler.postDelayed(reconnectLoop, RECONNECT_FAST_MS)
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLog.add("[GATT探针] 服务发现失败（status=$status）→ 心跳退化为重发服务发现")
                return
            }
            val ch = try {
                g.getService(UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"))
                    ?.getCharacteristic(UUID_DEVICE_NAME)
            } catch (_: Throwable) {
                null
            }
            nameChar = ch
            if (ch == null) AppLog.add("[GATT探针] 未找到 2a00 → 心跳改用重发服务发现")
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            beatTotal++
            if (status == BluetoothGatt.GATT_SUCCESS) beatOk++
        }

        @Deprecated("Android <13 回调")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            status: Int
        ) {
            beatTotal++
            if (status == BluetoothGatt.GATT_SUCCESS) beatOk++
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, r: Int, status: Int) {
            totalCount++
            if (status == BluetoothGatt.GATT_SUCCESS && r in -127..-1) {
                /* ★★★ 3.16.49（用户 19:42 截图「采样怎么能成直线，还有扎到 -100 的针」）：
                   探针**断开重连瞬间**的首个 readRemoteRssi 是垃圾读数（链路功率未稳，
                   常见 -99~-100 的极端值），旧代码 `r in -127..-1` 全收 ⇒
                     ① 示波器波形竖直扎针到 -100（用户以为采样坏了）；
                     ② 垃圾值喂进 EMA/判定链，把净化值猛拉一针。
                   防护：连接后 3s 内、且与上一有效读数差 >25dB ⇒ 判为重连垃圾，丢弃
                   （不更新 rssi / lastAliveAt；探针 500ms 后下一个读数自然接管）。
                   连接态 RSSI 本就稳定（人在车里不动 ≈ 平线，这是连接态的物理事实，
                   广播态才有多径抖动），平线不是采样坏了 —— 扎针才是。 */
                val justReconnected = lastConnectedAt > 0L &&
                    System.currentTimeMillis() - lastConnectedAt < 3_000L
                val prevValid = rssi in -127..-1
                val junk = justReconnected && prevValid && Math.abs(r - rssi) > 25
                if (!junk) {
                    okCount++
                    rssi = r
                    lastAliveAt = System.currentTimeMillis()
                }
            } else {
                rssi = INVALID_RSSI
            }
        }
    }

    // ── 轮询 / 心跳 ─────────────────────────────────────────────

    private fun startPoll(g: BluetoothGatt) {
        stopPoll()
        val job = object : Runnable {
            override fun run() {
                if (!enabled || !connected) return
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
                if (!enabled || !connected) return
                val ch = nameChar
                try {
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
}
