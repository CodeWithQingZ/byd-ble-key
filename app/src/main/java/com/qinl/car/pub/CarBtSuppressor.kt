package com.qinl.car.pub

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 车机媒体蓝牙检测器（A2DP / HFP）。
 *
 * ★ 溯源：本文件 2026-09-18 首次落地（用户反馈「人坐进车里 App 还发远离锁车，把刚上电的车又熄火锁门」），
 *   3.14.14 按用户指令整体移除（「没用，去掉」）。**2026-10-04 按用户要求重新加回并改造**。
 *
 * ═══════════════ 现在它干什么（用户 2026-10-04 定案的语义）═══════════════
 *
 * 用「车机媒体蓝牙（A2DP/HFP）的连接态」给自动控车做**闭环验证**：
 *   ① 走近解锁成功 → 3 秒内没连上车机媒体蓝牙 ⇒ 重发解锁（车机通电后会回连媒体蓝牙），
 *      直到连上为止（有重试上限）；
 *   ② 已经连上车机媒体蓝牙 ⇒ 判定人在车内 ⇒ **不允许重复解锁**；
 *   ③ 远离上锁四联动跑完 → 3 秒内媒体蓝牙没断开 ⇒ 重发整条上锁链，直到断开为止（有上限）。
 *
 * 这三个行为由 [BleScanService] 调用，本文件只负责「查连接态 + 读配置」。
 *
 * ═══════════════ 为什么用 A2DP / HFP，不用 BLE GATT ═══════════════
 *   车机的音箱 / 免提走的是**经典蓝牙 A2DP / HFP**；钥匙那条是 **BLE（GATT）**，
 *   两者是不同的物理/协议链路，BLE 侧查不到媒体连接态，反之亦然。
 *   所以这里必须走 [BluetoothProfile.A2DP] / [BluetoothProfile.HEADSET]。
 *
 * ★ proxy 是异步回调拿到的：getProfileProxy → onServiceConnected 里缓存引用。
 *   之后的 connectedDevices 是**同步** binder 调用，放在扫描/校验协程里查一次开销可忽略。
 */
object CarBtSuppressor {

    private var appContext: Context? = null
    private var a2dp: BluetoothProfile? = null
    private var headset: BluetoothProfile? = null
    private var proxyRequested = false

    /** 服务 onCreate 时调用一次；重复调用无害 */
    @Suppress("MissingPermission") // 调用方（BleScanService / WebBridge）已确保 BLUETOOTH_CONNECT 已授权
    fun init(context: Context) {
        appContext = context.applicationContext
        if (proxyRequested) return
        proxyRequested = true
        val adapter: BluetoothAdapter =
            (appContext!!.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: return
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
            adapter.getProfileProxy(appContext, listener, BluetoothProfile.A2DP)
            adapter.getProfileProxy(appContext, listener, BluetoothProfile.HEADSET)
        } catch (_: SecurityException) {
            // 没授权时拿不到 proxy：isConnectedToCar() 会返回 false，等价于「不抑制 / 不校验」
        }
    }

    // ───────────────────────── 配置读取 ─────────────────────────

    /** 抑制开关（设置页那一行）。★ 默认**关** —— 功能是加回的新链路，不让新用户被动开启。 */
    fun enabled(): Boolean = CredentialManager.getInt(CredentialManager.CAR_BT_SUPPRESS, 0) == 1

    /** 绑定的车机媒体蓝牙 MAC（大写）；空 = 没绑，功能空转 */
    fun carMac(): String =
        CredentialManager.get(CredentialManager.CAR_BT_MAC, "").trim().uppercase()

    /** 绑定的车机媒体蓝牙名称（仅展示用） */
    fun boundName(): String = CredentialManager.get(CredentialManager.CAR_BT_NAME, "").trim()

    /** 闭环校验重试上限（默认 5；0 = 不重试，只做一次校验） */
    fun retryMax(): Int = CredentialManager.getInt(CredentialManager.CAR_BT_RETRY_MAX, 5).coerceIn(0, 30)

    /** 闭环校验重试间隔（毫秒；默认 3000） */
    fun retryIntervalMs(): Long =
        CredentialManager.getInt(CredentialManager.CAR_BT_RETRY_MS, 3000).coerceIn(1000, 30000).toLong()

    /** 重试使用的通道：`ble`（仅蓝牙，默认）/ `cloud`（蓝牙失败回落云端） */
    fun channel(): String =
        CredentialManager.get(CredentialManager.CAR_BT_CHANNEL, "ble").trim().lowercase().let {
            if (it == "cloud") "cloud" else "ble"
        }

    // ───────────────────────── 连接态查询 ─────────────────────────

    /** 手机蓝牙当前是否连着**绑定的那台车机**的媒体（A2DP/HFP） */
    fun isConnectedToCar(): Boolean {
        // ★ 必须只认独立绑定的「车机蓝牙 MAC」（CAR_BT_MAC）。
        // 绝不能回落到 BLE_TARGET_MAC（钥匙 MAC）—— 钥匙是 BLE 设备，不会连 A2DP/HFP；
        // 回落会导致配置错乱时把「媒体蓝牙仍在连接」当成「人在车内」，从而误判抑制。
        val carMac = carMac()
        if (carMac.isEmpty()) return false
        val ctx = appContext ?: return false
        if (ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) return false
        for (p in listOfNotNull(a2dp, headset)) {
            try {
                for (d in p.connectedDevices) {
                    if (d.address?.uppercase() == carMac) return true
                }
            } catch (_: SecurityException) {
                return false
            } catch (_: Throwable) {
                // 单个 profile 查询失败不影响另一个
            }
        }
        return false
    }

    /**
     * 设置页「绑定界面」用：列出手机**已配对**的经典蓝牙设备。
     * 返回 JSON 数组：[{name, mac, bound, connected}]。
     * 没授权 / 拿不到适配器时返回 `[]`（界面显示为空并给提示）。
     */
    @Suppress("MissingPermission")
    fun pairedDevicesJson(): String {
        return try {
            val ctx = appContext ?: return "[]"
            if (ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) return "[]"
            val adapter =
                (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                    ?: return "[]"
            val arr = JSONArray()
            val bound = carMac()
            val connectedNow = try { connectedAddrs() } catch (_: Throwable) { emptySet<String>() }
            for (d in adapter.bondedDevices ?: emptySet()) {
                val mac = d.address?.uppercase() ?: continue
                arr.put(
                    JSONObject()
                        .put("name", d.name ?: "(未命名)")
                        .put("mac", mac)
                        .put("bound", mac == bound)
                        .put("connected", connectedNow.contains(mac))
                )
            }
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    /** 通过 A2DP/HFP proxy 取当前**已连接**设备的 MAC 集合（大写） */
    private fun connectedAddrs(): Set<String> {
        val out = HashSet<String>()
        for (p in listOfNotNull(a2dp, headset)) {
            try {
                for (d in p.connectedDevices) d.address?.uppercase()?.let { out.add(it) }
            } catch (_: Throwable) {
                // 忽略单个 profile 的失败
            }
        }
        return out
    }

    /**
     * 自动控车此刻是否应当暂停（保留旧语义，当前的闭环校验主要用 [isConnectedToCar]；
     * 这个方法供未来需要「人在车内就别再发自动控车」时调用）。
     */
    fun suppressActive(): Boolean = enabled() && isConnectedToCar()
}
