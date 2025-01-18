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
 * 车机**经典蓝牙（媒体音频 / 通话音频）**状态探测 —— 两个功能的共用底座。
 *
 * ═══════════════ 3.21.75（用户 2026-11-09）当前定案 ═══════════════
 *   原话：「把临时下车和媒体抑制放到 WiFi 定时那个里面去…既然都放在一起了，
 *          这个通话肯定这两个都同时生效的呀」。
 *
 *   三个开关全在「蓝牙 → 后台停采（WiFi / 定时 / 充电）」页的「车机蓝牙」卡里，
 *   共用一个车机蓝牙绑定：
 *
 *   | 开关                 | 作用                                                      | 默认 |
 *   |----------------------|-----------------------------------------------------------|------|
 *   | 临时下车             | 车没熄火 + 蓝牙连着 ⇒ 暂停采集（AutoPause）                | 关   |
 *   | 通话音频也算连着     | **同时**给「临时下车」和「蓝牙音频抑制」放宽到认 HFP         | **关** |
 *   | 蓝牙音频抑制         | 音频连着 ⇒ 不执行自动解锁（只拦解锁，锁车照旧）              | 关   |
 *
 *   ⇒ 判据矩阵（3.21.75 后唯一权威表）：
 *
 *   | 用途                        | A2DP              | HFP                                   |
 *   |-----------------------------|-------------------|---------------------------------------|
 *   | 解锁抑制 inCar()             | 精确匹配即生效      | **开关打开后**才参与（默认关）           |
 *   | 临时下车停采 tempParkLinked() | 精确/全局任一      | **开关打开后**才参与（默认关）           |
 *   | 判熄火 mediaLinked()         | 精确匹配即生效      | **永不参与**（这条不受开关影响）          |
 *
 *   ★ 为什么 mediaLinked() 死活不认 HFP：它判的是「车有没有下电」。
 *     现场 diag-20261107-122233 证明熄火后 A2DP 瞬间断、HFP 却常挂很久，
 *     拿 HFP 当"车还通着电"会把停采拖成 816 秒解不开。
 *     而 inCar() 判的是「人车还在一起」，代价方向相反（多抑制一次 = 少解锁一次，方向安全），
 *     所以这里交给用户自己决定（默认关）。
 *
 * ═══════════════ 更早的定案（保留备查）═══════════════
 *   3.16.12（用户 2026-10-16）：「只保留媒体蓝牙抑制开关。如果媒体蓝牙已连接，
 *     就不执行自动解锁」⇒ **彻底删除信号检测**：
 *      · 不再读任何 RSSI（删 `feedMainScan` / `rssiFilt` / `rssiRaw` / EMA / 门卫 / 陈旧窗）；
 *      · 不再需要抑制阈值（删 `suppressThreshold` / `RSSI_MEDIA_SUPPRESS` 的读取）；
 *      · 不再需要 BLUETOOTH_SCAN（只查 A2DP/HFP 连接态，走 BLUETOOTH_CONNECT）。
 *     判据只剩一个布尔量：手机是否**已连着绑定的那台车机**。
 *
 * ═══════════════ 历史（为什么砍到只剩连接态）═══════════════
 *   · 3.16.7  拿**经典 MAC** 去匹配车机 BLE 广播 ⇒ 命不中（dual-mode 两套地址）。
 *   · 3.16.9  加了「主扫描兜底」**且没有门卫** ⇒ 媒体蓝牙没连也有信号值（用户识破）。
 *   · 3.16.10 改经典 GATT 读 RSSI ⇒ 实机验证：本车机（BYD DiLink）**不提供 GATT over
 *             BR/EDR**，连不上 ⇒ 全程无值。
 *   · 3.16.11 回到车机 BLE 广播 + A2DP 门卫（能显示，且零新增扫描）——
 *             但用户判定「这条线不值得留」⇒ 3.16.12 连同示波器显示一并删除。
 *   · 3.21.54 删 HFP（熄火后不断，把停采拖了 816 秒）。
 *   · 3.21.58 加回 HFP，只给停采用，并配 30 分钟安全阀。
 *   · 3.21.70 把 HFP 收进用户开关（默认关），但只管停采；当天 12:59 回退 3.21.64 时被删。
 *   · 3.21.75 按用户新指令恢复该开关，作用域扩到**解锁抑制 + 停采两处同时生效**。
 *   ★ 结论沉淀：本车要拿到「手机 ↔ 车机的距离量」，唯一可行是车机 BLE 广播；
 *     而「蓝牙连着没连着」这个布尔量本身，就足以支撑抑制判断 —— 不再折腾 RSSI。
 *
 * ★ 与服务判定链完全解耦：本对象只**查**连接态，不调任何控车接口、不起任何扫描。
 */
object MediaBtProbe {

    // ───────────────────────────── 状态 ─────────────────────────────

    @Volatile private var appCtx: Context? = null

    /** 上一次 syncState 的状态说明（去重日志用）。 */
    @Volatile private var lastSyncWhy = ""

    // ★★★ 3.21.54（用户 2026-11-07「HFP 没必要检测了」）：**只留 A2DP**。
    //   原来同时取 A2DP + HFP 两个 proxy、判据取并集。
    //   现场证明 HFP 是个骗人的量：车机熄火后媒体音频（A2DP）瞬间断，
    //   通话音频（HFP）却常挂着很久，于是「已熄火」被 HFP 拖成「还连着」。
    //   现在整条链路只有 A2DP —— 判据单一、可解释、不会自相矛盾。
    @Volatile private var a2dp: BluetoothProfile? = null

    /**
     * ★★★ 3.21.58（用户 2026-11-07 第三份诊断 diag-20261107-194733）：
     *
     *   现场铁证（小米 24129PN74C）：
     *     `媒体蓝牙诊断｜当前 A2DP 连接=[空]，绑定=80:**:**:**:**:A6`
     *     `媒体蓝牙诊断｜A2DP 代理已就绪 → 真值=false`
     *   ⇒ 代理回调正常、权限正常，是**系统里真的没有 A2DP 链路**。
     *     车机屏幕显示"已连接"，连的只是通话音频（HFP），媒体音频没建立。
     *
     *   3.21.54 删 HFP 的理由是「熄火后 HFP 不断，会把停采拖住」—— 那是**退出**判据的问题。
     *   现在改成非对称：**进入**放宽到「A2DP 或 HFP 任一」，**退出**仍然是「断开即走」
     *   （任一 profile 断都算断），并加 30 分钟安全阀（见 AutoPause）。
     *   这样既能让只连通话音频的车机也能停采，又不会重演 816 秒那种永久停采。
     */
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

    /** ★ 3.21.78：**抑制 = 三选的合并开关**（解锁∨上锁任一选中 = 抑制在跑）。默认关。 */
    fun enabled(): Boolean = suppressUnlock() || suppressLock()

    /**
     * ★★★ 3.21.78（用户 2026-11-09「媒体抑制 统一选蓝牙 通话 解锁 上锁 三个选择按钮」）：
     * 「蓝牙音频抑制」从单一开关改成**三个选择按钮**，本函数是其中「解锁」那颗。
     * 选中 = 连着车机音频时**拦自动解锁**（3.16.12 用户原话「媒体蓝牙已连接，就不执行自动解锁」）。
     * 沿用旧 key [CredentialManager.CAR_BT_SUPPRESS] ⇒ 存量开着抑制的用户升级后自动落在「解锁」上。
     */
    fun suppressUnlock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUPPRESS, 0) == 1
    } catch (_: Throwable) { false }

    /**
     * ★★★ 3.21.78：三选按钮里的「上锁」那颗。选中 = 连着车机音频时**拦自动锁车**。
     * 默认关。⚠ 语义提醒：媒体蓝牙连着 = 人跟车在一起，此时判「走远」多半是误判（兜里信号衰减），
     * 拦锁车正好挡住这类误锁；但人真的下车走远且蓝牙还连着（HFP 熄火后常挂）时，
     * 锁车会一直被拦 —— 想真锁请关掉这颗或用手动按钮。
     */
    fun suppressLock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_LOCK, 0) == 1
    } catch (_: Throwable) { false }

    /** 三选「上锁」的写入口（WebBridge.setCarBtSupLock）。 */
    fun setSuppressLock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_LOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        try { AppLog.add("媒体抑制·上锁 → " + (if (on) "选中（连着车机音频时不自动锁车）" else "取消")) } catch (_: Throwable) {}
        onSuppressSelectionChanged()
    }

    /**
     * ★ 3.21.80：抑制选项（解锁/上锁）变更后必须让停采重判一次 ——
     * 两颗变全选的那一下要**立即**进入停采（用户原话「全选 就停止采集」），
     * 不能等下一次心跳。幂等，重复调无害。
     */
    fun onSuppressSelectionChanged() {
        syncState()
        try {
            val c = appCtx ?: return
            AutoPause.sync(c, "媒体抑制选项变更")
        } catch (_: Throwable) {}
    }

    /** 是否具备生效条件：抑制选中 **且**已绑定车机经典 MAC（没绑就无从判断「连着的是不是这台车机」）。 */
    fun shouldRun(): Boolean = enabled() && carMac().isNotEmpty()

    /**
     * ★★★ 3.21.75（用户 2026-11-09）：「通话音频也算连着」开关。**默认关。**
     *
     * 打开后**两处同时生效**（用户原话：「既然都放在一起了，这个通话肯定这两个都同时生效的呀」）：
     *   · [inCar]         —— 解锁抑制也认 HFP
     *   · [tempParkLinked] —— 临时下车停采也认 HFP
     *
     * 默认关的理由写在 [CredentialManager.CAR_BT_HFP] 的注释里（熄火后 HFP 长时间挂着）。
     */
    fun hfpEnabled(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_HFP, 0) == 1
    } catch (_: Throwable) { false }

    /** 设置页「通话音频也算连着」开关的写入口。 */
    fun setHfpEnabled(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_HFP, if (on) 1 else 0) } catch (_: Throwable) {}
        try { AppLog.add("通话音频也算连着 → " + (if (on) "开" else "关") + "（临时下车 + 蓝牙音频抑制 两处同时生效）") } catch (_: Throwable) {}
        try {
            val c = appCtx ?: return
            // 停采判据变了 ⇒ 立刻让 AutoPause 重判一次（否则要等下一次心跳才发现能醒/该停）。
            AutoPause.sync(c, "通话音频开关变更")
        } catch (_: Throwable) {}
    }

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

    /** 服务 onCreate 调一次；重复调用无害。只做 A2DP proxy 预取。 */
    @SuppressLint("MissingPermission")
    fun init(context: Context) {
        appCtx = context.applicationContext
        if (proxyRequested) return
        proxyRequested = true
        val adapter = try {
            (appCtx!!.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (_: Throwable) { null } ?: run {
            try { AppLog.add("媒体蓝牙诊断｜取不到蓝牙适配器（蓝牙服务不可用）") } catch (_: Throwable) {}
            return
        }
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    headset = proxy
                    try {
                        AppLog.add("媒体蓝牙诊断｜HFP 代理已就绪 → 精确匹配=" + hfpConnected() +
                            "｜全局=" + hfpAnyConnected())
                    } catch (_: Throwable) {}
                    try {
                        val c = appCtx ?: return
                        AutoPause.sync(c, "HFP 代理就绪")
                    } catch (_: Throwable) {}
                    return
                }
                if (profile != BluetoothProfile.A2DP) return
                a2dp = proxy
                /* ★★★ 3.21.55（用户 2026-11-07 现场：「临时下车勾着、媒体蓝牙也是连着，
                   却整整 10 分钟没停采集」）：

                   `getProfileProxy` 是**异步**的，回调（本方法）之前 `a2dp` 恒为 null。
                   而 init() 末尾那句 refreshLink() 就跑在这个空窗里 —— 读到 null ⇒ false，
                   还顺手把 linkKnown/linkAt 一起写死 ⇒ 之后 60 秒 TTL 内**没人再质疑这个 false**。
                   17:47:38 用户勾临时下车时正好落在窗口内 ⇒ want=false ⇒ 不停采；
                   而 A2DP 一直连着不发连接广播 ⇒ 也没有任何事件把它纠正回来。

                   ⇒ proxy 就绪这一刻**必须**：① 重取真值；② 立刻让 AutoPause 重判一次。
                   这两步做完，勾选到停采的延迟从"碰运气（等心跳/等重启）"变成 ≤1 秒。 */
                refreshLink()
                try { AppLog.add("媒体蓝牙诊断｜A2DP 代理已就绪 → 真值=" + linkCache) } catch (_: Throwable) {}
                try {
                    val c = appCtx ?: return
                    AutoPause.sync(c, "A2DP 代理就绪")
                } catch (_: Throwable) {
                }
            }
            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.HEADSET) {
                    headset = null
                    return
                }
                if (profile != BluetoothProfile.A2DP) return
                a2dp = null
                // 代理没了（蓝牙被关 / 栈重启）⇒ 缓存必须立刻作废，否则会残留一个 true
                // 把「临时下车停采」多锁最多 60 秒。
                refreshLink()
            }
        }
        try {
            adapter.getProfileProxy(appCtx, listener, BluetoothProfile.A2DP)
        } catch (_: Throwable) {
            // 没授权 / 不支持 ⇒ 连接态恒为 false ⇒ 抑制自动回落到「不抑制」，安全方向
        }
        // ★★★ 3.21.58：HFP 也取一份 —— **只给「临时下车停采」当进入条件**，
        //   不参与解锁抑制（inCar），也不参与「是否熄火」的判定。见 tempParkLinked()。
        try {
            adapter.getProfileProxy(appCtx, listener, BluetoothProfile.HEADSET)
        } catch (_: Throwable) {
        }
        // ★★★ 3.21.35：连接态缓存 + 断开广播。这是「临时下车停采」能醒得过来的唯一通道。
        registerLinkReceiver(context.applicationContext)
        refreshLink()
        /* ★★★ 3.21.56：把判据的三个前提一次性写进日志 ——
           「临时下车不停采」反复出现，每次都要靠猜是权限、代理还是绑定地址。
           有了这一行，下一份诊断包直接能定死。 */
        try {
            AppLog.add(
                "媒体蓝牙诊断｜绑定=" + (if (carMac().isEmpty()) "未绑定" else AppLog.maskId(carMac())) +
                    "｜BLUETOOTH_CONNECT=" + (if (connectPermOk(context)) "有" else "无") +
                    "｜抑制开关=" + (if (enabled()) "开" else "关") +
                    "｜A2DP全局=" + (if (a2dpAnyConnected()) "已连" else "未连") +
                    "｜HFP全局=" + (if (hfpAnyConnected()) "已连" else "未连")
            )
        } catch (_: Throwable) {
        }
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
                    "蓝牙音频抑制 ▶ 生效中（判据 = 媒体音频(A2DP) 或 通话音频(HFP) 的连接态，" +
                        "本版**不看信号、不新增扫描**）" +
                        "｜绑定=" + AppLog.maskId(carMac())
                )
            }
        } else {
            val why = if (!enabled()) "未选任何项（通话/解锁/上锁）" else "未绑定车机蓝牙(经典 MAC)"
            if (lastSyncWhy != why) {
                lastSyncWhy = why
                AppLog.add("蓝牙音频抑制 ⏸ 未生效：$why")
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
     * 手机蓝牙当前是否连着**绑定的那台车机**的媒体音频（A2DP）。
     *
     * ★ 只认独立绑定的 CAR_BT_MAC，绝不回落到钥匙 MAC（钥匙是 BLE 设备，不连 A2DP）。
     *
     * ★★★ 3.21.54（用户 2026-11-07「HFP 没必要检测了」）：**只看 A2DP，HFP 整条删掉。**
     *   原来这里遍历 `listOfNotNull(a2dp, headset)` 取并集，结果是：车机熄火后
     *   媒体音频瞬间断、通话音频还挂着 ⇒ 「已熄火」被 HFP 拖成「还连着」，
     *   临时下车停采 816 秒解不开（diag-20261107-122233）。
     *   HFP 的存亡与「车辆是否通电」没有稳定关系，拿它当证据只会骗自己。
     */
    @SuppressLint("MissingPermission")
    fun a2dpConnected(): Boolean {
        val mac = carMac()
        if (mac.isEmpty()) return false
        val ctx = appCtx ?: return false
        if (!connectPermOk(ctx)) {
            diagOnce("noperm", "缺少 BLUETOOTH_CONNECT ⇒ 连接态恒判 false")
            return false
        }
        val p = a2dp
        if (p == null) {
            diagOnce("noproxy", "A2DP 代理未就绪（getProfileProxy 未回调/被 ROM 拒绝）⇒ 连接态恒判 false")
            return false
        }
        return try {
            val devs = p.connectedDevices
            val addrs = devs.mapNotNull { it.address?.uppercase() }
            if (!addrs.contains(mac)) {
                // ★★★ 3.21.56：把"读到了什么"记下来 —— 之前这里只有一句 false，
                //   完全看不出是"没连"还是"连了别的设备/绑定地址不对"。
                diagOnce(
                    "mismatch:" + addrs.joinToString("/"),
                    "当前 A2DP 连接=[" + (if (addrs.isEmpty()) "空" else addrs.joinToString("/")) +
                        "]，绑定=" + AppLog.maskId(mac)
                )
                false
            } else true
        } catch (_: Throwable) {
            diagOnce("exc", "读 connectedDevices 抛异常")
            false
        }
    }

    /**
     * ★★★ 3.21.56：**全局 A2DP 连接态**（不区分设备，无需 profile 代理）。
     *
     * 为什么需要它：`getProfileProxy` 在部分 ROM（小米/红米实测）上回调不来，
     * 或回调了也拿不到 `connectedDevices`；也有的车机只连了 HFP、A2DP 压根没连。
     * 这条兜底只回答一个问题：**这台手机此刻有没有 A2DP 链路在**（可能是车机，也可能是耳机）。
     *
     * ⚠ 只给「临时下车停采」当第二判据用，**绝不能**用于解锁抑制（`inCar()`）——
     *   戴着耳机时它会误判成"人在车里"，把自动解锁整个掐掉。
     */
    @SuppressLint("MissingPermission")
    fun a2dpAnyConnected(): Boolean {
        val ctx = appCtx ?: return false
        if (!connectPermOk(ctx)) return false
        return try {
            val ad = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: return false
            ad.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * ★★★ 3.21.58：HFP（通话音频）连接态 —— **只服务「临时下车停采」的进入条件**。
     *
     * 为什么要把 3.21.54 删掉的东西加回来：
     *   `diag-20261107-194733`（小米 24129PN74C）证明 A2DP 代理正常、权限正常，
     *   但 `connectedDevices` 是**空列表** —— 车机屏幕显示"已连接"，
     *   连的只是通话音频，媒体音频根本没建立。这时候只认 A2DP ⇒ 永远"没连"⇒ 永远不停采。
     *
     * ⚠ 3.21.54 删除它的理由是「熄火后 HFP 不断，把停采拖住」—— 那属于**退出**判据。
     *   现在的用法是非对称的：
     *     · 进入：A2DP 或 HFP 任一在 ⇒ 认为连着（本方法）
     *     · 退出：不用它做否决 —— 由 AutoPause 的 30 分钟安全阀兜底，且重新勾选即重置
     *   所以不会重演 diag-20261107-122233 那种 816 秒解不开。
     */
    @SuppressLint("MissingPermission")
    fun hfpConnected(): Boolean {
        val mac = carMac()
        if (mac.isEmpty()) return false
        val ctx = appCtx ?: return false
        if (!connectPermOk(ctx)) return false
        val p = headset ?: return false
        return try {
            p.connectedDevices.any { it.address?.uppercase() == mac }
        } catch (_: Throwable) {
            false
        }
    }

    /** HFP 的全局连接态（不区分设备），同上 —— 仅用于临时下车停采。 */
    @SuppressLint("MissingPermission")
    fun hfpAnyConnected(): Boolean {
        val ctx = appCtx ?: return false
        if (!connectPermOk(ctx)) return false
        return try {
            val ad = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: return false
            ad.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 「临时下车」专用：**媒体音频或通话音频任一还连着**，就算人车没散。
     *
     * 与 [inCar]（解锁抑制）严格区分：inCar 只认 A2DP 精确匹配 —— 戴耳机时绝不能误判成
     * "人在车里"，否则自动解锁会被整个掐掉。停采判错只是少判一会儿，解锁判错是真不能用。
     */
    fun tempParkLinked(): Boolean {
        if (carMac().isEmpty()) return false
        if (a2dpConnected() || a2dpAnyConnected()) return true
        // ★ 3.21.75：HFP 不再无条件参与 —— 改由「通话音频也算连着」开关决定（默认关）。
        //   回退版（3.21.58 的写法）是硬编码的，用户连关都关不掉；现在能关了。
        return hfpEnabled() && (hfpConnected() || hfpAnyConnected())
    }

    /**
     * ★★★ 3.21.80（用户 2026-11-09「媒体蓝牙抑制 上锁解锁全选 就停止采集 断开要能立马恢复」）：
     * 「媒体抑制」**解锁+上锁两颗全选**时的停采判据 —— 人还在车边听歌/打电话，
     * 判定链没有决定要做，直接停采最省电；**断开广播当场叫醒**（见接收器 3.21.80 修复）。
     *
     * 与 [tempParkLinked] 同口径（A2DP 或适配器级全局态，HFP 看开关），
     * 但**不要求勾临时下车** —— 只看抑制两颗是否全选。单选时本判据恒 false（不参与停采）。
     * 安全阀由 AutoPause.mediaSupAllActive 的 30 分钟阀兜底（防 HFP 熄火长挂永久停采）。
     */
    fun supAllLinked(): Boolean {
        if (!(suppressUnlock() && suppressLock())) return false
        if (carMac().isEmpty()) return false
        if (a2dpConnected() || a2dpAnyConnected()) return true
        return hfpEnabled() && (hfpConnected() || hfpAnyConnected())
    }

    /** 同一条诊断只记一次（连接态每秒被问很多遍，不能刷屏）。 */
    @Volatile private var lastDiag = ""
    private fun diagOnce(tag: String, msg: String) {
        if (lastDiag == tag) return
        lastDiag = tag
        try { AppLog.add("媒体蓝牙诊断｜$msg") } catch (_: Throwable) {}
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

    /**
     * ★★★ 3.21.82（用户 2026-11-09）：「如果是媒体蓝牙断开拉起的采集，
     * **10 秒内的解锁和启动不生效**就好了呀」。
     *
     * 语义：车机一熄火、A2DP 立刻断 ⇒ 这个广播就是「人正在下车」最准的物理信号。
     * 此刻紧接着判出来的「走近」几乎全是手机出车厢 / 车机功率变化造成的读数跳变
     * （现场：锁车联动跑完 5 秒后，净化从 -75 跳到 -63，跨步 12dB，被判「平滑上穿」）。
     *
     * 只记**真断开**（EXTRA_STATE = STATE_DISCONNECTED），不看 linkCache ——
     * 后者在"connectedDevices 恒空"的 ROM 上可能是假值，用它判翻转会把事件吃掉。
     */
    @Volatile private var lastLinkLostAt = 0L

    /** [ms] 毫秒内媒体蓝牙是否刚断开过。0/负数 ⇒ 恒 false。 */
    fun linkLostWithin(ms: Long): Boolean {
        if (ms <= 0L) return false
        val t = lastLinkLostAt
        return t > 0L && System.currentTimeMillis() - t <= ms
    }

    /** 距上一次媒体蓝牙断开过去了多少毫秒；从没断开过返回 -1。 */
    fun linkLostAgoMs(): Long {
        val t = lastLinkLostAt
        return if (t <= 0L) -1L else System.currentTimeMillis() - t
    }

    /** 带缓存的连接态 —— 不查 binder；未初始化时先同步查一次。 */
    fun mediaLinkedCached(): Boolean {
        if (carMac().isEmpty()) return false
        val now = SystemClock.elapsedRealtime()
        if (!linkKnown || now - linkAt > LINK_TTL_MS) refreshLink()
        return linkCache
    }

    /** 用一次同步查询刷新缓存（广播到达 / 绑定变更 / A2DP 代理就绪时调）。 */
    fun refreshLink() {
        /* ★★★ 3.21.55：**代理还没就绪时不许把 false 写进缓存。**
           旧写法无条件 `linkCache = a2dpConnected(); linkAt = now` —— 而 a2dp 为 null 时
           a2dpConnected() 恒 false，等于把"还没读到"记成"确实没连"，还打上 60 秒 TTL。
           现在：未就绪只把值置 false，**不盖时间戳**，让下次调用重新试
           （proxy 为 null 时本函数直接返回，无 binder 开销，可以放心被高频调用）。
           代理就绪后第一次读就能拿到真值，不再需要等 TTL 到期。 */
        if (a2dp == null) {
            linkCache = false
            return
        }
        /* ★★★ 3.21.80（用户 2026-11-09「断掉多媒体重连没用，临时下车关掉再开才会停采」）：
           旧写法只信 `a2dpConnected()`（代理的 connectedDevices）。小米 24129PN74C
           （diag-20261107-194733 实证）这个列表**恒为空** ⇒ linkCache 永远 false ⇒
           连接广播来了 before=false / after=false，翻转检测永远不触发，
           onLinkLost（→ AutoPause.sync）一次都叫不到；而手动开关走的是直接 sync，
           那条路 tempParkLinked() 里有 a2dpAnyConnected()（适配器级查询，真值）⇒ 能停采。
           这就是「重连没用、开关一关一开才好」的完整解释。
           ⇒ 缓存改并入适配器级全局态：宁可把"别的设备连着 A2DP"也算进"链路在"
             （停采判错只是少采一会儿，30 分钟安全阀兜底），也不能让重连事件哑掉。 */
        linkCache = a2dpConnected() || a2dpAnyConnected()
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
                // ★★★ 3.21.77：通话音频现在也参与「临时下车」判据（开关打开时）
                //   ⇒ 它的连接变化也必须能唤醒重判。否则「车机只连了 HFP」的用户，
                //   断开后要等 10 分钟兜底复核才会恢复采集。
                //   这里不校验 MAC：判据用的是 hfpAnyConnected()（任意设备），耳机连/断也会重算；
                //   重算本身是幂等的、只读配置，多算一次无副作用。
                if (a == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) {
                    if (!hfpEnabled()) return
                    try { onLinkLost?.invoke() } catch (_: Throwable) {}
                    return
                }
                // ★ 3.21.54：A2DP 走下面这条完整逻辑（HFP 交给上面那条）。
                if (a != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) return
                val mac = carMac()
                if (mac.isEmpty()) return
                // 不是绑定的那台车机（比如耳机 / 其他车）⇒ 不影响判据。
                val dev = try {
                    @Suppress("DEPRECATION")
                    i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                } catch (_: Throwable) { null }
                val addr = try { dev?.address?.uppercase() } catch (_: Throwable) { null }
                if (addr != null && addr != mac) return
                /* ★★★ 3.21.82：**用广播自带的 EXTRA_STATE 记「真断开」时刻**。
                   不能用 before/linkCache 的翻转 —— 在 connectedDevices 恒空的 ROM 上
                   before 与 after 永远相等（3.21.80 已实测），翻转永远不成立，
                   事件会被整个吃掉。EXTRA_STATE 是系统给的原始值，不受代理假死影响。 */
                val st = try {
                    i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                } catch (_: Throwable) { -1 }
                if (st == BluetoothProfile.STATE_DISCONNECTED) {
                    val prev = lastLinkLostAt
                    lastLinkLostAt = System.currentTimeMillis()
                    // 5 秒内重复的断开广播（A2DP + HFP 各发一次等）只留一条日志
                    if (prev <= 0L || System.currentTimeMillis() - prev > 5_000L) {
                        AppLog.add("媒体蓝牙：已断开（" + AppLog.maskId(mac) +
                            "）→ 记为「人正在下车」，10 秒内不自动解锁、不布防拉门启动")
                    }
                }
                val before = linkCache
                // ⚠ 不能直接用这条广播的 EXTRA_STATE：A2DP 断了但 HFP 还连着是常态，
                //   只有 `connectedDevices` 才是两个 profile 合起来的真相。
                refreshLink()
                /* ★ 3.21.80：**sync 不再依赖翻转**。旧写法只在 before≠after 时才调 onLinkLost，
                   而 before/after 都取自 linkCache —— 判据假死的 ROM 上（connectedDevices 恒空）
                   两个值永远相等 ⇒ 重连/断开广播来了什么都叫不醒。
                   AutoPause.sync 本身幂等、无变化时零副作用，多调一次没有代价；
                   翻转日志照旧只在真翻转时打，不刷屏。 */
                try { onLinkLost?.invoke() } catch (_: Throwable) {}
                if (before && !linkCache) {
                    AppLog.add("媒体蓝牙：断开（" + AppLog.maskId(mac) + "）→ 已叫停采重判（车辆应已下电）")
                } else if (!before && linkCache) {
                    AppLog.add("媒体蓝牙：已连接（" + AppLog.maskId(mac) + "）→ 已叫停采重判")
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            // ★ 3.21.77：HFP 参与「临时下车」判据后，它的变化也要能唤醒重判。
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(ctx, receiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
            // ★ 3.21.54：注册成功也要留痕 —— 之前两层 catch 都是空的，注册失败时
            //   整条「断开即恢复」通道等于不存在，而日志里一个字都看不到。
            AppLog.add("媒体蓝牙监听 ▶ 已注册（A2DP + HFP 连接态广播）")
        } catch (_: Throwable) {
            // Android 12 及以下的兼容写法；两条都失败也不影响主链路 ——
            // 只是「临时下车停采」会退回定时复核那条保底路径。
            try {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, f)
                AppLog.add("媒体蓝牙监听 ▶ 已注册（兼容写法，A2DP）")
            } catch (t: Throwable) {
                AppLog.add("⚠ 媒体蓝牙监听注册失败（" + (t.message ?: t.javaClass.simpleName) +
                    "）→ 「断开即恢复」不可用，只能等休眠期轮询")
            }
        }
    }

    /**
     * **抑制判定**：此刻是否抑制「自动解锁」。
     *
     *   ★ 3.16.12 语义（用户原话「**如果媒体蓝牙已连接，就不执行自动解锁**」）：
     *     开关开 + 已绑车机媒体蓝牙 + A2DP/HFP **正连着** ⇒ true。
     *     没有任何信号值参与 —— 判据就是一个布尔量。
     *
     *   ★★★ 3.21.75（用户 2026-11-09）：**HFP 由「通话音频也算连着」开关控制（默认关）。**
     *
     *     背景：3.21.54 曾把 HFP 整条删掉，理由是「熄火后 HFP 挂着很久，把停采拖住」——
     *     但那是 **AutoPause 退出判据**的毛病，跟「抑制自动解锁」不是一件事：
     *       · 停采判错 = 少采集一会儿（可恢复，有 30 分钟安全阀）；
     *       · 解锁抑制判错 = 少解锁一次（用户手动再点一下就行，方向安全）。
     *     而漏判的代价更难看：车机只连了通话音频（A2DP 没建链）时，
     *     只认 A2DP 的判据恒 false ⇒ 抑制形同不存在 ⇒ 人在车里车边照样弹解锁。
     *     3.21.58 的现场（diag-20261107-194733：A2DP 连接=[空]、车机屏幕显示"已连接"）
     *     已经证明这种"只连 HFP"的车机真实存在。
     *
     *     ⇒ 开关打开时：媒体音频（A2DP）或通话音频（HFP）任一精确匹配绑定车机
     *       ⇒ 判为「人车还在一起」⇒ 抑制解锁。
     *     ⇒ 开关关闭时（默认）：只认 A2DP，与 3.16.12 的原始语义一致。
     *
     *     ⚠ 与 [mediaLinked]（判熄火，死活只认 A2DP）**刻意不一致** ——
     *       熄火判定不能碰 HFP（会重演 816 秒停采），抑制判定可以。
     *     ⚠ 只用于「抑制解锁」，不参与任何停采/采集调度（停采那边是 [tempParkLinked]）。
     *
     *   未开抑制开关 / 未绑定 ⇒ 恒为 false ⇒ 对存量用户零影响（两个开关默认都关）。
     */
    fun inCar(): Boolean {
        if (!enabled()) return false
        if (carMac().isEmpty()) return false
        // 短路：A2DP 命中就不再查 HFP（省一次 binder）。
        if (a2dpConnected()) return true
        // ★ 3.21.75：HFP 是否参与，改由用户开关决定（默认关）。
        return hfpEnabled() && hfpConnected()
    }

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

    /**
     * ★★★ 3.21.74：**供界面显示**的连接态 —— 两路都查、都如实报，不受任何开关影响。
     *
     * 界面自己决定怎么显示（媒体音频连没连 / 通话音频连没连分开列），
     * 因为「链路上到底连了什么」是事实，跟用户开没开某个开关无关。
     * 判断"该不该抑制"请用 [inCar] 或 [tempParkLinked]，不要用这个方法。
     */
    fun audioLinked(): Boolean {
        if (carMac().isEmpty()) return false
        return a2dpConnected() || hfpConnected()
    }

    /** 供日志/界面读的「抑制原因」一句话（不抑制时返回空串）。 */
    fun inCarWhy(): String {
        if (!enabled()) return ""
        if (carMac().isEmpty()) return ""
        // ★ 3.21.75：分辨是哪个 profile 挡的 —— 现场排障时这一步能省掉一整轮猜测
        //   （「为什么不解锁」→ 一看就知道是媒体音频还是通话音频挂着）。
        val a = a2dpConnected()
        val h = hfpEnabled() && hfpConnected()
        if (!a && !h) return ""
        val which = when {
            a && h -> "媒体+通话音频"
            a -> "媒体音频"
            else -> "通话音频"
        }
        return "$which 已连接（" + AppLog.maskId(carMac()) + "）"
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
        val p = a2dp ?: return out
        try {
            for (d in p.connectedDevices) d.address?.uppercase()?.let { out.add(it) }
        } catch (_: Throwable) {}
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
