package com.qinl.car.pub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * 车机**媒体蓝牙**抑制 —— 「媒体蓝牙还连着 ⇒ 不执行自动解锁」。
 *
 * ═══════════════ 3.16.12 定案（用户 2026-10-16 原话）═══════════════
 *   「删除关于媒体蓝牙的信号检测。删除关于媒体蓝牙在示波器的显示。
 *     删除媒体蓝牙在示波器界面的所有描述，只保留媒体蓝牙抑制开关。
 *     **如果媒体蓝牙已连接，就不执行自动解锁**，这样不就好了吗？」
 *
 *   ⇒ 本版**彻底删除信号检测**：
 *      · 不再读任何 RSSI（删 `feedMainScan` / `rssiFilt` / `rssiRaw` / EMA / 门卫 / 陈旧窗）；
 *      · 不再需要抑制阈值（删 `suppressThreshold` / `RSSI_MEDIA_SUPPRESS` 的读取）；
 *      · 不再需要 BLUETOOTH_SCAN（只查 A2DP/HFP 连接态，走 BLUETOOTH_CONNECT）。
 *   ⇒ 判据**只剩一个布尔量**：手机是否**已连着绑定的那台车机**的媒体蓝牙（A2DP/HFP）。
 *
 * ═══════════════ 历史（为什么砍到只剩连接态）═══════════════
 *   · 3.16.7  拿**经典 MAC** 去匹配车机 BLE 广播 ⇒ 命不中（dual-mode 两套地址）。
 *   · 3.16.9  加了「主扫描兜底」**且没有门卫** ⇒ 媒体蓝牙没连也有信号值（用户识破）。
 *   · 3.16.10 改经典 GATT 读 RSSI ⇒ 实机验证：本车机（BYD DiLink）**不提供 GATT over
 *             BR/EDR**，连不上 ⇒ 全程无值。
 *   · 3.16.11 回到车机 BLE 广播 + A2DP 门卫（能显示，且零新增扫描）——
 *             但用户判定「这条线不值得留」⇒ 3.16.12 连同示波器显示一并删除。
 *   ★ 结论沉淀：本车要拿到「手机 ↔ 车机的距离量」，唯一可行是车机 BLE 广播；
 *     而「媒体蓝牙连着没连着」这个布尔量本身，就足以支撑抑制判断 —— 不再折腾 RSSI。
 *
 * ★ 与服务判定链完全解耦：本对象只**查**连接态，不调任何控车接口、不起任何扫描。
 */
object MediaBtProbe {

    // ───────────────────────────── 状态 ─────────────────────────────

    @Volatile private var appCtx: Context? = null

    /** 上一次 syncState 的状态说明（去重日志用）。 */
    @Volatile private var lastSyncWhy = ""

    // A2DP / HFP proxy（异步回调里缓存引用；之后 connectedDevices 是同步 binder 调用）
    @Volatile private var a2dp: BluetoothProfile? = null
    @Volatile private var headset: BluetoothProfile? = null
    @Volatile private var proxyRequested = false

    // ───────────────────────────── 配置 ─────────────────────────────

    /** 绑定的车机媒体蓝牙 MAC（**经典** BD_ADDR，大写）；空 = 没绑 ⇒ 一切空转。 */
    fun carMac(): String = try {
        CredentialManager.get(CredentialManager.CAR_BT_MAC, "").trim().uppercase()
    } catch (_: Throwable) { "" }

    /** 绑定的车机媒体蓝牙名称（仅展示用）。 */
    fun boundName(): String = try {
        CredentialManager.get(CredentialManager.CAR_BT_NAME, "").trim()
    } catch (_: Throwable) { "" }

    /** 抑制总开关（设置页那一行）。★ 默认**关** —— 不让存量用户被动开启。 */
    fun enabled(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUPPRESS, 0) == 1
    } catch (_: Throwable) { false }

    /** 是否具备生效条件：开关开 **且**已绑定车机经典 MAC（没绑就无从判断「连着的是不是这台车机」）。 */
    fun shouldRun(): Boolean = enabled() && carMac().isNotEmpty()

    // ─────────────────────── 权限（★ 必须按 SDK 分支）───────────────────────
    //  ★★★ 3.16.6（用户 2026-10-16「媒体蓝牙已连接，示波器却不显示」）：
    //    BLUETOOTH_CONNECT 是 **Android 12（API 31）才引入**的运行时权限。
    //    旧代码**无条件** checkSelfPermission ⇒ 在 Android 11 及以下恒 PERMISSION_DENIED
    //    ⇒ a2dpConnected() 恒 false ⇒ 抑制永远不生效且不留一行日志。
    //    ★ 3.16.12：本版**不扫 BLE、不建 GATT、不读 RSSI** ⇒ 只需 BLUETOOTH_CONNECT（查 profile）：
    //      · >= Android 12：需 BLUETOOTH_CONNECT
    //      · <  Android 12：旧 BLUETOOTH 是 normal 权限，装机即授 ⇒ 恒真

    private fun connectPermOk(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        else true

    // ───────────────────────────── 生命周期 ─────────────────────────────

    /** 服务 onCreate 调一次；重复调用无害。只做 A2DP/HFP proxy 预取。 */
    @SuppressLint("MissingPermission")
    fun init(context: Context) {
        appCtx = context.applicationContext
        if (proxyRequested) return
        proxyRequested = true
        val adapter = try {
            (appCtx!!.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (_: Throwable) { null } ?: return
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                when (profile) {
                    BluetoothProfile.A2DP -> a2dp = proxy
                    BluetoothProfile.HEADSET -> headset = proxy
                }
            }
            override fun onServiceDisconnected(profile: Int) {
                when (profile) {
                    BluetoothProfile.A2DP -> a2dp = null
                    BluetoothProfile.HEADSET -> headset = null
                }
            }
        }
        try {
            adapter.getProfileProxy(appCtx, listener, BluetoothProfile.A2DP)
            adapter.getProfileProxy(appCtx, listener, BluetoothProfile.HEADSET)
        } catch (_: Throwable) {
            // 没授权 / 不支持 ⇒ 连接态恒为 false ⇒ 抑制自动回落到「不抑制」，安全方向
        }
        // ★★★ 3.21.35：连接态缓存 + 断开广播。这是「临时下车停采」能醒得过来的唯一通道。
        registerLinkReceiver(context.applicationContext)
        refreshLink()
    }

    /**
     * 按需刷新状态（开关变化 / 绑定变化时调用，幂等）。
     * ★ 3.16.12：本版**没有**可启停的扫描或链接，这里是纯状态记账 + 去重日志。
     */
    fun syncState() {
        if (shouldRun()) {
            if (lastSyncWhy != "on") {
                lastSyncWhy = "on"
                AppLog.add(
                    "媒体蓝牙抑制 ▶ 生效中（判据 = 媒体蓝牙连接态，本版**不看信号、不新增扫描**）" +
                        "｜绑定=" + AppLog.maskId(carMac())
                )
            }
        } else {
            val why = if (!enabled()) "开关未开" else "未绑定车机媒体蓝牙(经典 MAC)"
            if (lastSyncWhy != why) {
                lastSyncWhy = why
                AppLog.add("媒体蓝牙抑制 ⏸ 未生效：$why")
            }
        }
    }

    /**
     * 服务销毁时调用。
     *
     * ★★★ 3.21.35：**这里故意不注销断开广播。**
     * 「临时下车 + 媒体蓝牙连着」会叫 [com.qinl.car.pub.AutoPause] 进睡眠，
     * 而睡眠路径（BleScanService.enterIdleMode）会调本方法 ——
     * 若此时把广播注销掉，没有任何人会再发现媒体蓝牙断开，
     * 采集就永远醒不过来（只能等 10 分钟保底那一次）。
     * 广播本身一天响几次，常驻成本完全可忽略。
     */
    fun stopProbe() { }

    // ───────────────────────────── 连接态查询 ─────────────────────────────

    /**
     * 手机蓝牙当前是否连着**绑定的那台车机**的媒体（A2DP/HFP）。
     * ★ 只认独立绑定的 CAR_BT_MAC，绝不回落到钥匙 MAC（钥匙是 BLE 设备，不连 A2DP）。
     */
    @SuppressLint("MissingPermission")
    fun a2dpConnected(): Boolean {
        val mac = carMac()
        if (mac.isEmpty()) return false
        val ctx = appCtx ?: return false
        if (!connectPermOk(ctx)) return false
        for (p in listOfNotNull(a2dp, headset)) {
            try {
                for (d in p.connectedDevices) {
                    if (d.address?.uppercase() == mac) return true
                }
            } catch (_: Throwable) {
                // 单个 profile 查询失败不影响另一个
            }
        }
        return false
    }

    // ───────────────── 3.21.35：连接态缓存 + 断开事件 ─────────────────

    /**
     * ★★★ 3.21.35：**连接态缓存**（广播维护）。
     *
     * 为什么必须缓存：「临时下车 + 媒体蓝牙连着 ⇒ 停采」要把它当判据，
     * 而 [com.qinl.car.pub.AutoPause.active] 会被判定循环 / 心跳 / 每次 sync 反复调用。
     * [a2dpConnected] 每次都是 `connectedDevices` 同步 binder 跨进程查询 ——
     * 拿它当停采判据等于每秒一次 binder：停采本来是为了省电，判据自己先耗上了。
     *
     * 现在：A2DP/HFP 的 `ACTION_CONNECTION_STATE_CHANGED` 到达时用一次
     * `connectedDevices` 重确（两个 profile 可能不同步，不能单看那一条广播的 state）；
     * 缓存未初始化时同步查一次。
     *
     * ⚠ [onLinkLost] 是「停采期间唤醒采集」的唯一通道 ——
     *   那时没有任何轮询在跑，只有这个广播会把进程叫醒。
     *   所以 [stopProbe] **不能**注销它。
     */
    @Volatile private var linkCache = false
    @Volatile private var linkKnown = false
    @Volatile private var linkAt = 0L
    @Volatile private var rxRegistered = false

    /**
     * 缓存最长存活时间。
     *
     * ⚠ 必须有这个 TTL，否则是**死锁**：若 ROM 把 A2DP 广播吞了（国产 ROM 常见），
     *   缓存会永远停在「断开前」的 true ⇒ 永久停采、永不恢复，
     *   而 10 分钟兜底 [com.qinl.car.pub.AutoPause.TEMPPARK_RECHECK_MS] 读的也是这份缓存，
     *   救不了。加了 TTL 后，最坏情况退化成「最多多停 60 秒」，不会锁死。
     */
    private const val LINK_TTL_MS = 60_000L

    /** 媒体蓝牙从「连着」变「断开」的那一瞬回调。 */
    @Volatile var onLinkLost: (() -> Unit)? = null

    /** 带缓存的连接态 —— 不查 binder；未初始化时先同步查一次。 */
    fun mediaLinkedCached(): Boolean {
        if (carMac().isEmpty()) return false
        val now = SystemClock.elapsedRealtime()
        if (!linkKnown || now - linkAt > LINK_TTL_MS) refreshLink()
        return linkCache
    }

    /** 用一次同步查询刷新缓存（广播到达 / 绑定变更时调）。 */
    fun refreshLink() {
        linkCache = a2dpConnected()
        linkKnown = true
        linkAt = SystemClock.elapsedRealtime()
    }

    /** 广播监听：只关心绑定的那台车机。幂等（重复调用无害）。 */
    private fun registerLinkReceiver(ctx: Context) {
        if (rxRegistered) return
        rxRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                val a = i?.action ?: return
                if (a != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED &&
                    a != BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED
                ) return
                val mac = carMac()
                if (mac.isEmpty()) return
                // 不是绑定的那台车机（比如耳机 / 其他车）⇒ 不影响判据。
                val dev = try {
                    @Suppress("DEPRECATION")
                    i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                } catch (_: Throwable) { null }
                val addr = try { dev?.address?.uppercase() } catch (_: Throwable) { null }
                if (addr != null && addr != mac) return
                val before = linkCache
                // ⚠ 不能直接用这条广播的 EXTRA_STATE：A2DP 断了但 HFP 还连着是常态，
                //   只有 `connectedDevices` 才是两个 profile 合起来的真相。
                refreshLink()
                if (before && !linkCache) {
                    AppLog.add("媒体蓝牙：断开（" + AppLog.maskId(mac) + "）→ 车辆应已下电，解除「临时下车」停采")
                    try { onLinkLost?.invoke() } catch (_: Throwable) {}
                } else if (!before && linkCache) {
                    AppLog.add("媒体蓝牙：已连接（" + AppLog.maskId(mac) + "）")
                    try { onLinkLost?.invoke() } catch (_: Throwable) {}
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(ctx, receiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: Throwable) {
            // Android 12 及以下的兼容写法；两条都失败也不影响主链路 ——
            // 只是「临时下车停采」会退回定时复核那条保底路径。
            try { @Suppress("UnspecifiedRegisterReceiverFlag") ctx.registerReceiver(receiver, f) } catch (_: Throwable) {}
        }
    }

    /**
     * **抑制判定**：此刻是否抑制「自动解锁」。
     *
     *   ★ 3.16.12 语义（用户原话「**如果媒体蓝牙已连接，就不执行自动解锁**」）：
     *     开关开 + 已绑车机媒体蓝牙 + A2DP/HFP **正连着** ⇒ true。
     *     没有任何信号值参与 —— 判据就是一个布尔量。
     *
     *   未开开关 / 未绑定 ⇒ 恒为 false ⇒ 对存量用户零影响。
     */
    fun inCar(): Boolean = enabled() && carMac().isNotEmpty() && a2dpConnected()

    /**
     * ★★★ 3.21.16（用户 2026-11-04）：**媒体蓝牙连着 ⇒ 车辆不可能熄火**。
     *
     *   用途：「临时下车」判熄火时当**第一道判据**（零网络、零等待）。
     *   车机熄火/下电后 A2DP/HFP 会断开 —— 反过来，手机此刻还挂在车机媒体上，
     *   说明车机还通电着车，人临时下车这个场景必然成立。
     *
     *   ⚠ 与 [inCar] 的区别：**不看抑制开关**。抑制开关管的是"别自动解锁"，
     *     判熄火是另一件事，开关关着也必须能判。唯一的硬条件是"绑定过车机媒体 MAC"
     *     （没绑就无从知道连着的是不是这台车，这时返回 false，退回原来的车况判据）。
     */
    fun mediaLinked(): Boolean = carMac().isNotEmpty() && a2dpConnected()

    /** 供日志/界面读的「抑制原因」一句话（不抑制时返回空串）。 */
    fun inCarWhy(): String {
        if (!enabled()) return ""
        if (carMac().isEmpty()) return ""
        if (!a2dpConnected()) return ""
        return "媒体蓝牙已连接（" + AppLog.maskId(carMac()) + "）"
    }

    // ───────────────────────────── 绑定界面支持 ─────────────────────────────

    /**
     * 设置页「绑定」用：列出手机**已配对**的经典蓝牙设备。
     * 返回 JSON 数组：[{name, mac, bound, connected}]。无权限 / 无适配器返回 `[]`。
     */
    @SuppressLint("MissingPermission")
    fun pairedDevicesJson(): String {
        return try {
            val ctx = appCtx ?: return "[]"
            if (!connectPermOk(ctx)) return "[]"
            val adapter =
                (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                    ?: return "[]"
            val arr = JSONArray()
            val bound = carMac()
            val nowConnected = connectedAddrs()
            for (d in adapter.bondedDevices ?: emptySet()) {
                val mac = try { d.address?.uppercase() } catch (_: Throwable) { null } ?: continue
                arr.put(
                    JSONObject()
                        .put("name", try { d.name } catch (_: Throwable) { null } ?: "(未命名)")
                        .put("mac", mac)
                        .put("bound", mac == bound)
                        .put("connected", nowConnected.contains(mac))
                )
            }
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectedAddrs(): Set<String> {
        val out = HashSet<String>()
        for (p in listOfNotNull(a2dp, headset)) {
            try {
                for (d in p.connectedDevices) d.address?.uppercase()?.let { out.add(it) }
            } catch (_: Throwable) {}
        }
        return out
    }

    /** 绑定 / 解绑（mac 为空 = 解绑）。 */
    fun bind(mac: String, name: String) {
        val m = mac.trim().uppercase()
        try {
            if (m.isEmpty()) {
                CredentialManager.put(CredentialManager.CAR_BT_MAC, "")
                CredentialManager.put(CredentialManager.CAR_BT_NAME, "")
            } else {
                CredentialManager.put(CredentialManager.CAR_BT_MAC, m)
                CredentialManager.put(CredentialManager.CAR_BT_NAME, name.trim())
            }
        } catch (_: Throwable) {}
        refreshLink()
        syncState()
    }
}
