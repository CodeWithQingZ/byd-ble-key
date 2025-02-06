package com.qinl.car.pub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
 * 车机**经典蓝牙链路**状态探测 —— 抑制 / 停采 / 判熄火的共用底座。
 *
 * ═══════════════ 3.22.16（用户 2026-11-11）当前定案：只判「这台设备连着没」═══════════════
 *
 *   原话三条：
 *     · 「为什么要区分媒体和通话？我只需要检测他这个特定蓝牙设备有没有连接就行啊」
 *     · 「媒体蓝牙改了 别再区分了 取消所有相关的区分 包括界面 用户以前的配置 统一检测连接」
 *     · 「让用户选的解锁或者上锁抑制生效 同时选停止采样生效」
 *
 *   ⇒ **A2DP / HFP 的区分整条删除**。判据只剩一个布尔量：
 *       「绑定的那台车机（CAR_BT_MAC）此刻有没有 ACL 链路」。
 *
 *   为什么原来的两级判据必须废掉（2026-11-11 两份现场日志 + 一份 diag）：
 *     · realme RMX5010（diag-20261111-220755）：`A2DP 代理未就绪（getProfileProxy 未回调/被 ROM 拒绝）`
 *       ⇒ `a2dpConnected()` 恒 false；`audioOutputHasCar()` 又死在
 *       `AudioDeviceInfo.getAddress()` 恒空（Android 12 起对蓝牙设备返回占位 01:00:00:00:00:00）
 *       ⇒ 三级判据**全部**恒 false。
 *     · 后果 1：7 次自动解锁全部「已发出」（解锁抑制形同不存在）。
 *     · 后果 2：同一日志 4 次上锁全部「已抑制」—— 因为上锁走的是 `mediaLinked()` 失败后
 *       回退云端车况判熄火，是**另一条路**在兜着，把问题盖住了。
 *     · 铁证：`22:01:10 通话音频也算连着 → 关` 的同一秒 `自动停采条件解除`
 *       ⇒ 352 秒停采全靠 HFP 撑着，A2DP 一秒没生效过。
 *
 *   新判据三级，**全部精确到绑定 MAC，与 profile 无关**（任一级命中即算连着）：
 *     ① ACL 广播缓存 —— `BluetoothDevice.ACTION_ACL_CONNECTED/DISCONNECTED` 的
 *        `EXTRA_DEVICE`，设备级、带真实 MAC、与 A2DP/HFP 完全无关。这是主通道。
 *     ② 设备级 `getConnectionState(device)` —— 遍历已配对设备找到绑定那台，
 *        问 A2DP / HFP 两个 proxy「**这台**连着没」。救「App 启动前就连着、
 *        收不到 ACL 广播」的场景，也救 `connectedDevices` 返回空列表的 ROM。
 *     ③ `AudioManager` 路由表 —— 只在前两级都失败时兜底，且只有 `getAddress()`
 *        确实返回真实 MAC 时才可能命中（Android 12+ 基本失效，留着不影响）。
 *
 *   ⛔ 永不使用「适配器级全局态」（`adapter.getProfileConnectionState`）：
 *     那一级不问连着的是谁，戴耳机就成立 —— 3.22.08 的耳机误判真凶。
 *
 * ═══════════════ 3.21.75（用户 2026-11-09）旧定案（已废，保留备查）═══════════════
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

    // ★★★ 3.22.16：两个 profile proxy 只作**设备级 getConnectionState(device)** 的查询手柄，
    //   不再有「媒体音频 vs 通话音频」的语义区分 —— 两个都是同一台设备的链路，
    //   任一个说连着就是连着。取不到代理也不致命（ACL 广播是主通道）。
    @Volatile private var a2dp: BluetoothProfile? = null
    @Volatile private var headset: BluetoothProfile? = null
    @Volatile private var proxyRequested = false

    /**
     * ★★★ 3.22.16 主通道：ACL 已连设备地址集合（大写 MAC）。
     *
     * 由 `BluetoothDevice.ACTION_ACL_CONNECTED / ACTION_ACL_DISCONNECTED` 维护。
     * 为什么这是最可信的一级：ACL 是**设备级**链路，先于任何 profile 建立、晚于任何 profile 释放，
     * 而且广播自带 `EXTRA_DEVICE`（真实 MAC，不像 `AudioDeviceInfo.getAddress()` 给占位符）。
     * 车机连上媒体也好、只连通话也好、什么都没 profile 化也好，ACL 一定在。
     *
     * ⚠ 缓存只做「快速判 true」，但**必须带年龄**（见 [aclAt] / [ACL_CACHE_TRUST_MS]）——
     *   ROM 会吞掉断开广播，缓存里会残留一个过期 true。旧版对此的结论是
     *   "只是多抑制一次，方向安全"，实践下来不是：那一次可能是一次解不开，
     *   而且会一直解不开。3.24.74 起超过保鲜期就交叉验证并如实清掉。
     */
    private val aclAddrs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /* ★★★ 3.24.74（用户 2026-11-21「车辆蓝牙都断开了，它反馈不及时」）：
       **ACL 缓存的保鲜期。**

       旧行为：`aclAddrs` 只由 CONNECTED / DISCONNECTED 广播维护，命中就 `return true`。
       而断开广播在深睡 / 省电策略下会被系统吞掉、或排队几十秒才投递
       （[noteLinkLost] 的注释自己就写着"ACL 广播延迟几十秒是常态"）——
       广播一丢，缓存里就永远留着一个 true ⇒ `carBtLinked()` 恒 true
       ⇒ 「媒体抑制」一直生效 ⇒ 人走到车边也解不开。

       旧注释把这件事写成"方向安全，只是多抑制一次"，可对用户来说
       那一次就是一次解不开 —— 而且会一直解不开，直到下次系统把广播补投。

       现在：缓存条目带年龄。
         · 8 秒内的 ACL 广播可信，不碰 binder（保住"停采判据不耗电"的初衷）；
         · 超过 8 秒就交叉验证一次（设备级 getConnectionState + 音频路由表），
           两路都说没连 ⇒ 认定断开广播丢了，清掉缓存条目并如实判 false。
       代价：连着的时候每 8 秒一次 binder 查询。相比"永久误判连着"，值得。 */
    private const val ACL_CACHE_TRUST_MS = 8_000L

    /** 每个 ACL 缓存条目最后一次被确认的时刻（elapsedRealtime）。 */
    private val aclAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // ───────────────────────────── 配置 ─────────────────────────────

    /** 绑定的车机媒体蓝牙 MAC（**经典** BD_ADDR，大写）；空 = 没绑 ⇒ 一切空转。
     *  ★ sim（SimHooks）：sim.mac 非空时顶替 —— 模拟器巡检无真蓝牙，
     *    inCar/tempParkLinked/supAllLinked 的「绑过没」前置闸靠它放行。 */
    fun carMac(): String = try {
        val simMac = SimHooks.mac()
        if (simMac.isNotBlank()) simMac.uppercase()
        else CredentialManager.get(CredentialManager.CAR_BT_MAC, "").trim().uppercase()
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

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.23.10（用户 2026-11-13）：「重新在解锁和上锁中加入磁力选择
    //   如果开启 就显示自定义磁力阈值输入框 默认关闭 只允许蓝牙 不允许云端指令」。
    //
    //   两颗磁力子开关，各自挂在「解锁」「上锁」下面：
    //     · 默认关 —— 存量用户升级后行为零变化；
    //     · 开启后由调用方（BleScanService 自动链路）额外查一条「磁力判在车内 ⇒ 抑制」；
    //     · **只作用于自动链路**：云端下发 / 界面手动点的那一脚，一律不受磁力影响
    //       （磁力是本地环境推断，不该反过来否决用户明确的指令）。
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 「磁力解锁」是否开启（**默认开**）。
     *
     * ★★★ 3.23.11（用户 2026-11-13）：「磁力判据开启，它就是要抑制上锁和解锁
     *   所以你这个磁力抑制标签压根没有用」—— 判据一开，两个方向默认都生效，
     *   这里不再要求用户额外勾一次；用户想单方向关掉时仍可在磁力判据卡里关。
     *   ⚠ 真正生效还要 `InCarProbe.inCarNow()`，而它内部有 `!magOn || !enabled` 的硬闸 ——
     *     磁力判据关着时这两个开关等于不存在，不会误拦。
     */
    fun magSuppressUnlock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK, 1) == 1
    } catch (_: Throwable) { true }

    /** 「磁力上锁」是否开启（**默认开**）。语义同 [magSuppressUnlock]。 */
    fun magSuppressLock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_LOCK, 1) == 1
    } catch (_: Throwable) { true }

    /** 磁力解锁阈值（μT，默认 30）。 */
    fun magUnlockUt(): Float = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK_UT, 0)
            .takeIf { it in 10..500 }?.toFloat() ?: 30f
    } catch (_: Throwable) { 30f }

    /** 磁力上锁阈值（μT，默认 30）。 */
    fun magLockUt(): Float = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_SUP_MAG_LOCK_UT, 0)
            .takeIf { it in 10..500 }?.toFloat() ?: 30f
    } catch (_: Throwable) { 30f }

    fun setMagSuppressUnlock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力解锁 → " + (if (on) "开启（磁力判在车内时不自动解锁）" else "关闭"))
        onSuppressSelectionChanged()
    }

    fun setMagSuppressLock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_LOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力上锁 → " + (if (on) "开启（磁力判在车内时不自动锁车）" else "关闭"))
        onSuppressSelectionChanged()
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.23.14（用户 2026-11-13）：「我让你做的磁力解锁和上锁功能呢」

       ⚠ 与上面两颗 magSuppress* 完全不同的东西 ——
         magSuppress* = **抑制**：磁力判在车内时，阻拦自动解锁/锁车（本该做的动作不做）；
         magTrigger*  = **触发**：磁力翻转本身作为解锁/锁车的判据（该做的动作由它发起）。

       两者可以同时开：比如「磁力解锁」负责在坐进车里时解一脚，
       「磁力上锁」负责在下车离开时锁一脚，抑制那两颗防的则是 RSSI 误判。
       ══════════════════════════════════════════════════════════════════════ */

    /** 「磁力解锁」：磁力 out→in 翻转时执行一次自动解锁（默认关）。 */
    fun magTriggerUnlock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_UNLOCK, 0) == 1
    } catch (_: Throwable) { false }

    /** 「磁力上锁」：磁力 in→out 翻转时执行一次自动锁车（默认关）。 */
    fun magTriggerLock(): Boolean = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_LOCK, 0) == 1
    } catch (_: Throwable) { false }

    fun setMagTriggerUnlock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_UNLOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力解锁 → " + (if (on) "开启（磁力判进车内时执行一次自动解锁，仅蓝牙）" else "关闭"))
    }

    fun setMagTriggerLock(on: Boolean) {
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_LOCK, if (on) 1 else 0) } catch (_: Throwable) {}
        AppLog.add("磁力上锁 → " + (if (on) "开启（磁力判离车内时执行一次自动锁车，仅蓝牙）" else "关闭"))
    }

    /**
     * ★★★ 3.23.23（用户 2026-11-13）：「如果用户选择磁力解锁和上锁，它下面就会出现一个
     * 自定义输入框，解锁和上锁**通用一个数值**。如果磁力值瞬间超过了预设值，
     * 就说明用户想要解锁和上锁」。
     *
     * 触发阈值。一个数管两个方向（解锁/上锁），动作由同一下手势时的**车锁状态**决定：
     * 车是锁着的 ⇒ 解；车是开着的 ⇒ 锁。见 BleScanService.magPulseTrigger()。
     *
     * ★★★ 3.23.92（用户 2026-11-16「磁力的所有自定义的值应该做成跳变值才对」）：
     *   语义从「瞬时电平 ≥ 阈值」改成「**200ms 内的跳变幅度** ≥ 阈值」。
     *   原因：电平里含手机自己的硬铁偏移（同型号都可能有差别）和车体干扰，
     *   写死一个 1000 换个手机就不成立；跳变把这些常量减掉，阈值才跨机型通用。
     *   默认 1000 → **200**，范围 100~5000 → 100~3000（低于 100 会被转手机骗，
     *   高于 3000 连磕碰都够不到）。老值在新口径下等于"永不触发" ⇒ 换新 key，
     *   见 [CredentialManager.CAR_BT_MAG_TRIG_UT_DELTA]。
     */
    fun magTrigUt(): Int = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_UT_DELTA, 200).coerceIn(100, 3000)
    } catch (_: Throwable) { 200 }

    fun setMagTrigUt(v: Int) {
        val n = v.coerceIn(100, 3000)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_UT_DELTA, n) } catch (_: Throwable) {}
        AppLog.add("磁力触发阈值（200ms 内跳变）→ $n μT")
    }

    /**
     * ★★★ 3.24.72（用户 2026-11-21）：**磁力手势的蓝牙信号门槛**（dBm）。
     *
     * 磁力跳变只证明「附近有块磁铁在动」，不证明「人贴着车」——
     * 群友小白现场：车外较远（-91 / -95 dBm），裤兜挂扣带磁铁，走路就误解锁。
     * 所以手势成立后再查一眼 RSSI：弱于门槛 ⇒ 判人不在车边，不动。
     *
     * 默认 **-75**（正常贴车门 -50~-65，-75 不会误伤）；范围 -100 ~ -40。
     * ⚠ 无读数时**放行**，见 [BleScanService.magPulseTrigger] 的用法。
     */
    fun magTrigRssi(): Int = try {
        CredentialManager.getInt(CredentialManager.CAR_BT_MAG_TRIG_RSSI, -75).coerceIn(-100, -40)
    } catch (_: Throwable) { -75 }

    /** 写入口（WebBridge.setCarBtMagTrigRssi）。返回落库真值，前端据此回填。 */
    fun setMagTrigRssi(v: Int): Int {
        val n = v.coerceIn(-100, -40)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_MAG_TRIG_RSSI, n) } catch (_: Throwable) {}
        AppLog.add("磁力手势信号门槛 → 强于 $n dBm 才执行")
        return n
    }

    fun setMagUnlockUt(v: Int) {
        val n = v.coerceIn(10, 500)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_UNLOCK_UT, n) } catch (_: Throwable) {}
    }

    fun setMagLockUt(v: Int) {
        val n = v.coerceIn(10, 500)
        try { CredentialManager.putInt(CredentialManager.CAR_BT_SUP_MAG_LOCK_UT, n) } catch (_: Throwable) {}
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
     * ★★★ 3.22.16：「通话音频也算连着」开关**已删除**。
     *
     * 用户原话：「别再区分了 取消所有相关的区分 包括界面 用户以前的配置 统一检测连接」。
     * ⇒ `CredentialManager.CAR_BT_HFP` 从此**不再被读取**（存量用户开过也无副作用，
     *   不需要迁移，也不会报错）。判据统一走 [carBtLinked]，A2DP / HFP 一视同仁。
     */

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

    /**
     * 服务 onCreate 调一次；重复调用无害。
     *
     * ★★★ 3.22.16：主通道换成 ACL 广播，代理只作设备级查询的兜底手柄。
     *   所以代理取不到**不再致命** —— 只是丢掉「App 启动前就连着」这一场景的兜底，
     *   ACL 广播照样能把后续的连接/断开事件送到。
     *
     * ★★★ 3.22.17（用户 2026-11-12「2 做」）：**诊断日志改成每次都打。**
     *   旧写法 `if (proxyRequested) return` 把整段日志一起挡掉了 ——
     *   进程活着、服务重建 N 次，只有第一次的注册/诊断留痕，
     *   而那份日志往往早被环形缓冲滚掉（3.22.16 实测：三小时日志里
     *   「监听已注册」「媒体蓝牙诊断」各 0 条，只能靠"没有失败记录"倒推）。
     *   ⇒ 初始化仍然只做一次（proxy / 广播不能重复取），但**诊断每次启动都输出**。
     */
    @SuppressLint("MissingPermission")
    fun init(context: Context) {
        appCtx = context.applicationContext
        bootCount++
        if (!proxyRequested) {
            proxyRequested = true
            val adapter = try {
                (appCtx!!.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            } catch (_: Throwable) { null }
            if (adapter == null) {
                try { AppLog.add("媒体蓝牙诊断｜取不到蓝牙适配器（蓝牙服务不可用）→ 本功能空转") } catch (_: Throwable) {}
            } else {
                // ★★★ 3.22.16：广播先注册 —— 它才是主通道，不能等代理（代理可能永远不回调）。
                registerLinkReceiver(context.applicationContext)
                val listener = object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile == BluetoothProfile.A2DP) a2dp = proxy
                        else if (profile == BluetoothProfile.HEADSET) headset = proxy
                        else return
                        /* `getProfileProxy` 是**异步**的，回调之前 a2dp/headset 恒为 null，
                           而 refreshLink() 就跑在这个空窗里。
                           ⇒ 代理就绪这一刻必须重取真值 + 立刻让 AutoPause 重判一次。 */
                        refreshLink()
                        try {
                            AppLog.add(
                                "媒体蓝牙诊断｜" + (if (profile == BluetoothProfile.A2DP) "A2DP" else "HFP") +
                                    " 代理已就绪 → 设备级判据=" + deviceLevelLinked(carMac()) +
                                    "｜ACL 缓存=" + aclAddrs.joinToString("/").ifEmpty { "空" } +
                                    "｜车机蓝牙=" + (if (linkCache) "已连" else "未连")
                            )
                        } catch (_: Throwable) {}
                        try {
                            val c = appCtx ?: return
                            AutoPause.sync(c, "蓝牙代理就绪")
                        } catch (_: Throwable) {}
                    }
                    override fun onServiceDisconnected(profile: Int) {
                        if (profile == BluetoothProfile.A2DP) a2dp = null
                        else if (profile == BluetoothProfile.HEADSET) headset = null
                        else return
                        // 代理没了（蓝牙被关 / 栈重启）⇒ 缓存必须立刻作废，否则会残留一个 true
                        // 把「临时下车停采」多锁最多 60 秒。
                        refreshLink()
                    }
                }
                requestProxy(adapter, listener, BluetoothProfile.A2DP, 0)
                requestProxy(adapter, listener, BluetoothProfile.HEADSET, 0)
            }
        }
        refreshLink()
        dumpProbeDiagnostics(context)
    }

    /** ★ 3.22.17：本进程内第几次服务 onCreate（诊断用，不参与任何判定）。 */
    @Volatile private var bootCount = 0

    /**
     * ★★★ 3.22.17：判据体检行 —— **每次服务启动都打一次**，不管是不是首次初始化。
     *
     * 一眼看清四件事：① 监听器到底注册了没；② ACL 广播有没有来过（清单是否为空）；
     * ③ 三级判据各自命中没；④ 当前 133/8 这类断链环境下它是靠哪一级撑住的。
     * 这份日志的意义就是「下次不用再猜」。
     */
    private fun dumpProbeDiagnostics(context: Context) {
        try {
            val cm = carMac()
            val bcls = if (cm.isEmpty()) -1 else classOf(cm)
            AppLog.add(
                "媒体蓝牙诊断｜服务启动#${bootCount}" +
                    "｜监听器=" + (if (rxRegistered) "已注册（复用）" else "未注册") +
                    "｜绑定=" + (if (cm.isEmpty()) "未绑定" else AppLog.maskId(cm)) +
                    "｜绑定类别=0x" + Integer.toHexString(bcls) +
                    /* ★ 3.23.17：只作记录，不作判断 —— 部分车机确实报成耳机类。 */
                    (if (isHeadsetClass(bcls)) "（系统标注：耳机类）" else "") +
                    "｜BLUETOOTH_CONNECT=" + (if (connectPermOk(context)) "有" else "无") +
                    "｜抑制开关=" + (if (enabled()) "开" else "关") +
                    "｜代理=" + (if (a2dp == null && headset == null) "无" else
                        (if (a2dp != null) "A2DP " else "") + (if (headset != null) "HFP" else "")) +
                    "｜车机ACL=" + (if (aclAddrs.contains(cm)) "已连" else "未见") +
                    "｜ACL清单=" + aclAddrs.joinToString("/").ifEmpty { "空" } +
                    "｜设备级=" + (if (deviceLevelLinked(cm)) "已连" else "未连") +
                    "｜车机蓝牙=" + (if (carBtLinked()) "已连" else "未连")
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.22.16：接住 `getProfileProxy` 的返回值。
     *
     * 现场（realme RMX5010）证明它**会返回 false 且永不回调** ——
     * 旧代码把返回值丢了，于是「代理未就绪」只能靠一次 diagOnce 猜。
     * 现在：false ⇒ 2 秒后重试，最多 3 次；仍然失败就留一条明确的日志。
     * （ACL 广播不受影响，功能不会因此失效。）
     */
    @SuppressLint("MissingPermission")
    private fun requestProxy(
        adapter: android.bluetooth.BluetoothAdapter,
        listener: BluetoothProfile.ServiceListener,
        profile: Int,
        attempt: Int
    ) {
        val ok = try {
            adapter.getProfileProxy(appCtx, listener, profile)
        } catch (_: Throwable) {
            false
        }
        if (ok) return
        val name = if (profile == BluetoothProfile.A2DP) "A2DP" else "HFP"
        try {
            AppLog.add("媒体蓝牙诊断｜getProfileProxy($name) 返回 false（第 ${attempt + 1} 次）")
        } catch (_: Throwable) {}
        if (attempt >= 2) {
            try {
                AppLog.add("媒体蓝牙诊断｜$name 代理取不到（已重试 3 次）→ 该级兜底失效，仅靠 ACL 广播判定")
            } catch (_: Throwable) {}
            return
        }
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                requestProxy(adapter, listener, profile, attempt + 1)
            }, 2_000L)
        } catch (_: Throwable) {}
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
                    "蓝牙音频抑制 ▶ 生效中（判据 = 绑定的那台车机有没有蓝牙链路，" +
                        "不分媒体音频/通话音频，本版**不看信号、不新增扫描**）" +
                        "｜绑定=" + AppLog.maskId(carMac())
                )
            }
        } else {
            val why = if (!enabled()) "未选任何项（解锁/上锁）" else "未绑定车机蓝牙"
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
     * ★★★ 3.22.16 **唯一判据**：绑定的那台车机此刻有没有蓝牙链路。
     *
     * 用户原话：「我只需要检测他这个特定蓝牙设备有没有连接就行啊」。
     * ⇒ 不问是媒体音频还是通话音频，只问「这台设备连没连」。
     *
     * 三级，任一级命中即 true，**全部精确到绑定 MAC**：
     *   ① [aclAddrs] —— ACL 广播缓存（主通道，事件驱动、设备级、带真实 MAC）
     *   ② [deviceLevelLinked] —— 对绑定设备逐个 profile 问 `getConnectionState(device)`
     *   ③ [amRouteHasCar] —— AudioManager 路由表（Android 12+ 基本失效，留着不影响）
     *
     * ⛔ 绝不使用适配器级全局态：那一级不问连着的是谁，戴耳机就成立（3.22.08 的真凶）。
     */
    @SuppressLint("MissingPermission")
    fun carBtLinked(): Boolean {
        val now = queryCarBtLinked()
        /* ★★★ 3.24.43（用户 2026-11-19「为什么停采还会出现这种问题？」）：
           **「刚断开」不能只靠广播记。** 3.21.82 定的「媒体蓝牙断开拉起的采集，10 秒内
           解锁和启动不生效」只认 ACTION_ACL_DISCONNECTED；而停采休眠期（diag-20261119-173500：
           一睡 95 分钟）断开广播常常送不到 —— 休眠期轮询是直接问 [carBtLinked]，
           那条路不写时间戳 ⇒ 闸门读到 0 ⇒ 等于没装 ⇒ 恢复后 4 秒的「冷启动归位补判」
           直接把车解了。
           ⇒ 收敛到唯一观测点：**任何一次「上次连着、这次没连着」都记一次断开时刻**，
             不管是广播、2000ms 轮询、停采恢复还是界面读到的。

           ★★★ 3.24.44（用户 2026-11-19 21:11 现场「中间隔了这么长时间，为什么才显示 9.8 秒」）：
           上面那条收敛**只解决一半**。真正搞错的是**「这条断开还算不算数」**：
           深睡时 ACL 广播会被系统排队几十秒才投递，醒来一收就是「9835ms 前刚断开」，
           可那时车早就锁好熄火了，人根本不可能还在下车。
           ⇒ 判据挪到 [mediaLostMuteActive]：用**因果**判 —— 断开记到的时刻晚于锁车成功，
             就只能是迟到广播/缓存抖动，不算下车事件。不引入任何时间窗口。 */
        val prev = lastObservedLinked
        if (prev && !now) noteLinkLost("链路查询")
        lastObservedLinked = now
        return now
    }

    /** 上一次观测到的车机链路态（只用于识别 true→false 这个翻转）。 */
    @Volatile private var lastObservedLinked = false

    /**
     * 记一次「断开」—— 广播与轮询共用。
     *
     * 时刻就是「App 知道断开的这一刻」。深睡时 ACL 广播会迟到几十秒，
     * 所以这个时刻**不等于真实断开时刻** —— 但也不需要校正：
     * 是不是「人正在下车」由 [mediaLostMuteActive] 用**因果**判断
     * （这次断开是不是发生在锁车之前），不靠时间窗口。
     */
    private fun noteLinkLost(why: String) {
        val prev = lastLinkLostAt
        val now = System.currentTimeMillis()
        lastLinkLostAt = now
        if (prev <= 0L || now - prev > 5_000L) {
            AppLog.add("车机蓝牙：断开（" + AppLog.maskId(carMac()) +
                "）→ 记为「人正在下车」候选，还要过下面这一关才真拦" +
                "（锁车之后才收到的断开一律不算）｜来源=$why")
        }
    }

    /** 真实查询（无副作用）。[carBtLinked] 是带「断开观测」的外壳。 */
    @SuppressLint("MissingPermission")
    private fun queryCarBtLinked(): Boolean {
        /* ★ sim 虚拟信号（模拟器巡检专用，默认 -1 不干预，见 [SimHooks]）：
           必须放在最前面 —— 连 mac 校验都不做，否则模拟器上未绑定车机 MAC 时会被下面拦掉。 */
        when (SimHooks.carLinked()) {
            1 -> return true
            0 -> return false
        }
        val mac = carMac()
        if (mac.isEmpty()) return false
        val ctx = appCtx ?: return false
        if (!connectPermOk(ctx)) {
            diagOnce("noperm", "缺少 BLUETOOTH_CONNECT ⇒ 连接态恒判 false")
            return false
        }
        /* ① ACL 广播缓存 —— 保鲜期内直接信，超时就交叉验证。
           ★ 3.24.74：见 [ACL_CACHE_TRUST_MS]。断开广播丢了时，这一步是**唯一**能纠正的地方：
              两路设备级查询都说没连 ⇒ 清缓存 + 如实返回 false ⇒ 外层 [carBtLinked]
              的 `prev && !now` 会立刻 [noteLinkLost]，媒体抑制同一轮解除。 */
        if (aclAddrs.contains(mac)) {
            val seenAt = aclAt[mac] ?: 0L
            val age = if (seenAt > 0L) SystemClock.elapsedRealtime() - seenAt else Long.MAX_VALUE
            if (age <= ACL_CACHE_TRUST_MS) return true
            if (deviceLevelLinked(mac) || amRouteHasCar(mac)) {
                aclAt[mac] = SystemClock.elapsedRealtime()
                return true
            }
            aclAddrs.remove(mac)
            aclAt.remove(mac)
            AppLog.add("车机蓝牙：ACL 缓存已超 ${ACL_CACHE_TRUST_MS / 1000}s 且设备级查询为「未连」" +
                " → 判定断开（断开广播很可能被系统丢了）")
            return false
        }
        // ② 设备级 getConnectionState —— 救「启动前就连着 / ACL 广播被吞」。
        if (deviceLevelLinked(mac)) return true
        // ③ AudioManager 路由表 —— 最后兜底。
        if (amRouteHasCar(mac)) return true
        return false
    }

    /**
     * ② 设备级判据：在已配对列表里找到绑定那台，然后问每个 profile 代理
     * 「**这台设备**连着没」。
     *
     * 为什么用 `getConnectionState(device)` 而不是 `connectedDevices`：
     *   现场（realme RMX5010 / 小米 24129PN74C）`connectedDevices` 返回**空列表**，
     *   但 `getConnectionState(device)` 是逐设备的直接查询，不经过那个汇总列表，
     *   在同样的 ROM 上能拿到真值。而且它是公开 API，不需要地址字符串，天然避开
     *   `AudioDeviceInfo.getAddress()` 返回占位符的坑。
     */
    @SuppressLint("MissingPermission")
    private fun deviceLevelLinked(mac: String): Boolean {
        if (mac.isEmpty()) return false
        val ctx = appCtx ?: return false
        val ad = try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (_: Throwable) { null } ?: return false
        val dev = try {
            ad.bondedDevices?.firstOrNull { it.address?.equals(mac, true) == true }
        } catch (_: Throwable) { null } ?: return false
        for (p in listOfNotNull(a2dp, headset)) {
            val st = try { p.getConnectionState(dev) } catch (_: Throwable) { -1 }
            if (st == BluetoothProfile.STATE_CONNECTED) return true
        }
        return false
    }

    /**
     * ③ AudioManager 音频输出路由表兜底。
     *
     * ⚠ `AudioDeviceInfo.getAddress()` 从 Android 12 起对蓝牙设备一律返回占位
     *   `01:00:00:00:00:00`（不是真 MAC）⇒ 这一级在新系统上基本不可能命中。
     *   留着只是因为它在部分老 ROM 上仍返回真地址，且成本极低（一次本地查询）。
     *   ⛔ 不用 `getProductName()` 猜：名字可被用户改，猜错方向比不判更糟。
     */
    @SuppressLint("MissingPermission")
    private fun amRouteHasCar(mac: String): Boolean {
        if (mac.isEmpty()) return false
        val ctx = appCtx ?: return false
        val am = try {
            ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Throwable) { null } ?: return false
        return try {
            for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return false) {
                if (d == null || d.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue
                val addr = try { d.address } catch (_: Throwable) { "" }
                if (addr.isNullOrEmpty()) continue
                if (addr.equals(mac, true)) return true
            }
            false
        } catch (_: Throwable) { false }
    }

    /**
     * 「临时下车」专用：绑定的车机还连着 ⇒ 人车没散。
     * ★ 3.22.16：与 [inCar] **完全同口径**（不再有 A2DP/HFP 的非对称设计）。
     */
    fun tempParkLinked(): Boolean {
        if (carMac().isEmpty()) return false
        return carBtLinked()
    }

    /**
     * ★★★ 3.21.80（用户 2026-11-09「媒体蓝牙抑制 上锁解锁全选 就停止采集 断开要能立马恢复」）：
     * 抑制的**解锁+上锁两颗全选**时的停采判据 —— 人还在车边，判定链没有决定要做，
     * 直接停采最省电；**断开广播当场叫醒**。
     *
     * ★ 3.22.16：与 [tempParkLinked] 完全同口径（都是 [carBtLinked]）。
     * 但**不要求勾临时下车** —— 只看抑制两颗是否全选。单选时恒 false（不参与停采）。
     * 安全阀由 AutoPause.mediaSupAllActive 的 30 分钟阀兜底。
     */
    fun supAllLinked(): Boolean {
        if (!(suppressUnlock() && suppressLock())) return false
        if (carMac().isEmpty()) return false
        return carBtLinked()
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
     * 为什么必须缓存：「临时下车 + 车机蓝牙连着 ⇒ 停采」要把它当判据，
     * 而 [com.qinl.car.pub.AutoPause.active] 会被判定循环 / 心跳 / 每次 sync 反复调用。
     * [carBtLinked] 在 ACL 缓存未命中时要走设备级 `getConnectionState`（同步 binder 跨进程查询）——
     * 拿它当停采判据等于每秒一次 binder：停采本来是为了省电，判据自己先耗上了。
     *
     * 现在：ACL / A2DP / HFP 的连接态广播到达时用一次 [refreshLink] 重确；
     * 缓存超过 [LINK_TTL_MS] 或从未初始化时同步查一次。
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
        /* ★ sim：伪造「X 毫秒前断开」（-1 不干预）。 */
        val simAgo = SimHooks.linkLostAgoMs()
        if (simAgo >= 0L) return simAgo <= ms
        val t = lastLinkLostAt
        return t > 0L && System.currentTimeMillis() - t <= ms
    }

    /** 距上一次媒体蓝牙断开过去了多少毫秒；从没断开过返回 -1。 */
    fun linkLostAgoMs(): Long {
        /* ★ sim：伪造断开时刻（≥0 = 距今 X ms；-1 不干预）。 */
        val simAgo = SimHooks.linkLostAgoMs()
        if (simAgo >= 0L) return simAgo
        val t = lastLinkLostAt
        return if (t <= 0L) -1L else System.currentTimeMillis() - t
    }

    /**
     * ★★★ 3.24.44（用户 2026-11-19 21:11:16 现场）：**这条闸此刻该不该生效。**
     *
     * 语义没变（3.21.82）：媒体蓝牙刚断开 = 人正在下车，10 秒内不自动解锁、不布防拉门。
     *
     * ★★★ 3.24.45（用户同晚追问「APP 都锁车熄火了，你为什么还要临时下车呢？」）：
     *   **判据改成因果关系，不再加任何时间窗口。**
     *
     *   车都已经锁好、熄火了，人当然已经下完车 —— 这时还收到「断开」，只有两种可能：
     *     · 广播迟到（深睡时 ACL_DISCONNECTED 会被系统排队几十秒才投递）；
     *     · 链路缓存抖了一下。
     *   两者都不是「人正在下车」。
     *
     *   ⇒ **这次的「断开」是在锁车成功之后才被记到的 ⇒ 一律不算下车事件。**
     *     熄火下车时，断开一定发生在锁车**之前**（熄火→断蓝牙→人下车→锁车），
     *     所以「断开早于锁车」就是「人确实在往下走」的因果证据；
     *     反过来，锁完车之后才冒出来的断开，只能是迟到或抖动。
     *
     * @return true = 按「人正在下车」处理（拦自动解锁 / 布防）
     */
    fun mediaLostMuteActive(ms: Long): Boolean {
        if (!linkLostWithin(ms)) return false
        /* 「上次锁车」只有在**锁车之后没再解锁过**时才能用来判因果。
           反例（必须拦住）：早上锁车走人 → 晚上回来解锁上车 → 车内熄火断蓝牙，
           这次断开同样「晚于锁车」，但它恰恰是「人在车里／正在下车」。
           ⇒ 锁车之后又解锁过 ⇒ 上一次锁车已经作废，不拿它判因果。 */
        val lockAt = com.qinl.car.pub.ActionFeedback.lastLockOkAt
        val unlockAt = com.qinl.car.pub.ActionFeedback.lastUnlockOkAt
        if (unlockAt > lockAt) return true
        /* 本进程没锁过车（用户自己用钥匙锁 / 没让 App 锁 / 进程刚重启）⇒ 无法判因果，
           保守按闸生效。 */
        if (lockAt <= 0L) return true
        val lostAt = System.currentTimeMillis() - linkLostAgoMs().coerceAtLeast(0L)
        if (lostAt > lockAt) {
            val after = (lostAt - lockAt) / 1000
            AppLog.add("媒体蓝牙断开闸 → 不算下车：这条「断开」是在锁车 ${after}s 之后才记到的 —— " +
                "熄火下车时断开一定在锁车之前，晚于锁车只能是广播迟到或缓存抖动 → 照常判定")
            return false
        }
        return true
    }

    /**
     * ★★★ 3.24.44（用户 2026-11-19 21:11:16 现场）：这条闸**没有「锁车多久」的前提**。
     *
     * 一开始以为是「人走近时车机蓝牙迎宾重连又掉」，被用户一句
     * 「熄火车机蓝牙会掉啊，怎么可能会连接呀？」直接否掉 —— 车主实测铁律是
     * **一熄火媒体蓝牙立刻就断，之后不会自己连回来**。真相是
     * **ACTION_ACL_DISCONNECTED 广播被系统排队到 21:11:06 才投递**（深睡/省电策略下
     * ACL 广播延迟几十秒是常态），而旧代码把「广播送达」当成了「刚刚断开」。
     * ⇒ 治本在 [noteLinkLost] 的时刻口径，不在加场景前提。
     */

    /** 带缓存的连接态 —— 不查 binder；未初始化时先同步查一次。 */
    fun mediaLinkedCached(): Boolean {
        if (carMac().isEmpty()) return false
        val now = SystemClock.elapsedRealtime()
        if (!linkKnown || now - linkAt > LINK_TTL_MS) refreshLink()
        return linkCache
    }

    /** 用一次同步查询刷新缓存（广播到达 / 绑定变更 / 代理就绪时调）。 */
    fun refreshLink() {
        linkCache = carBtLinked()
        // 两级兜底都没就绪（代理空、路由表也没命中）⇒ 属于"还没读到"，不盖时间戳，下次重试。
        // ★ 3.22.16：ACL 广播是主通道，但它只报**变化** —— 启动时已经连着的设备不会补发，
        //   所以这里仍要保留"读不到就不认账"的老规矩，否则会在启动瞬间把 true 记成 false 锁 60 秒。
        if (a2dp != null || headset != null || linkCache) {
            linkKnown = true
            linkAt = SystemClock.elapsedRealtime()
        }
    }

    /** 广播监听：只关心绑定的那台车机。幂等（重复调用无害）。 */
    private fun registerLinkReceiver(ctx: Context) {
        if (rxRegistered) return
        rxRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                val a = i?.action ?: return
                /* ★★★ 3.22.16 三条通道，全是**设备级 + 精确 MAC**：
                   ① ACL 连接/断开 —— 主通道。ACL 先于任何 profile 建立、晚于任何 profile 释放，
                      还带真实 MAC。车机只连了媒体、只连了通话、甚至 profile 全没建立，ACL 都在。
                   ② A2DP profile 广播 —— 兜底。部分 ROM 不派 ACL 广播，只派 profile 广播。
                   ③ HFP profile 广播 —— 同 ②。
                   ⛔ 三条都**只认绑定 MAC**：耳机 / 别的车的连断一律不叫醒重判。
                     （旧版 HFP 那条不分设备，耳机一插就触发重判，是耳机误判的帮凶。） */
                val isAcl = a == BluetoothDevice.ACTION_ACL_CONNECTED ||
                    a == BluetoothDevice.ACTION_ACL_DISCONNECTED
                val isProf = a == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED ||
                    a == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED
                if (!isAcl && !isProf) return
                val dev = try {
                    @Suppress("DEPRECATION")
                    i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                } catch (_: Throwable) { null }
                val addr = try { dev?.address?.uppercase() } catch (_: Throwable) { null } ?: return

                // ① ACL 缓存维护 —— 不看是不是车机，全部记着（判据要用它做快速命中）。
                //    ★ 3.24.74：必须同时记时刻，否则缓存永不过期（见 ACL_CACHE_TRUST_MS）。
                if (isAcl) {
                    if (a == BluetoothDevice.ACTION_ACL_CONNECTED) {
                        aclAddrs.add(addr)
                        aclAt[addr] = SystemClock.elapsedRealtime()
                    } else {
                        aclAddrs.remove(addr)
                        aclAt.remove(addr)
                    }
                }

                val mac = carMac()
                if (mac.isEmpty() || addr != mac) return
                /* ★★★ 3.22.16：**只认 ACL 断开当「人正在下车」**。
                   profile 断开（A2DP 断了但 ACL 还在）不代表人走了 ——
                   车机常把 A2DP 断掉却保持通话链路，拿它压 10 秒不解锁会造成"站着不动解不开"。 */
                if (a == BluetoothDevice.ACTION_ACL_DISCONNECTED) {
                    // ★ 3.24.43：统一走 noteLinkLost（与轮询路径同一枚时间戳、同一条日志节流）
                    // ★ 3.24.44：**广播到达 ≠ 断开发生**。深睡时 DISCONNECTED 会排队几十秒才投递，
                    //   所以这里也不传「现在」，由 noteLinkLost 按「最后一次见到连着」算。
                    noteLinkLost("ACL 广播")
                    lastObservedLinked = false
                }
                val before = linkCache
                refreshLink()
                /* ★ 3.21.80：**sync 不再依赖翻转**。旧写法只在 before≠after 时才调 onLinkLost，
                   而 before/after 都取自 linkCache —— 判据假死的 ROM 上（connectedDevices 恒空）
                   两个值永远相等 ⇒ 重连/断开广播来了什么都叫不醒。
                   AutoPause.sync 本身幂等、无变化时零副作用，多调一次没有代价；
                   翻转日志照旧只在真翻转时打，不刷屏。 */
                try { onLinkLost?.invoke() } catch (_: Throwable) {}
                if (before && !linkCache) {
                    AppLog.add("车机蓝牙：断开（" + AppLog.maskId(mac) + "）→ 已叫停采重判")
                } else if (!before && linkCache) {
                    AppLog.add("车机蓝牙：已连接（" + AppLog.maskId(mac) + "）→ 已叫停采重判")
                }
            }
        }
        val f = IntentFilter().apply {
            // ★ 3.22.16 主通道：ACL 连接/断开（设备级，与 profile 无关）
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            // 兜底：部分 ROM 不派 ACL 广播，只派 profile 广播
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(ctx, receiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
            // ★ 3.21.54：注册成功也要留痕 —— 之前两层 catch 都是空的，注册失败时
            //   整条「断开即恢复」通道等于不存在，而日志里一个字都看不到。
            AppLog.add("车机蓝牙监听 ▶ 已注册（ACL + A2DP + HFP，均按绑定 MAC 过滤）")
        } catch (_: Throwable) {
            // Android 12 及以下的兼容写法；两条都失败也不影响主链路 ——
            // 只是「临时下车停采」会退回定时复核那条保底路径。
            try {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, f)
                AppLog.add("车机蓝牙监听 ▶ 已注册（兼容写法）")
            } catch (t: Throwable) {
                AppLog.add("⚠ 车机蓝牙监听注册失败（" + (t.message ?: t.javaClass.simpleName) +
                    "）→ 「断开即恢复」不可用，只能等休眠期轮询")
            }
        }
    }

    /**
     * **抑制判定**：此刻是否抑制「自动解锁 / 自动锁车」。
     *
     * ★ 3.16.12 语义（用户原话「如果媒体蓝牙已连接，就不执行自动解锁」）。
     * ★★★ 3.22.16：判据统一为「绑定的那台车机有没有蓝牙链路」——[carBtLinked]，
     *   不再区分媒体音频 / 通话音频，也不再有任何用户开关参与。
     *   未开抑制开关 / 未绑定 ⇒ 恒为 false ⇒ 对存量用户零影响（两颗选择默认都关）。
     */
    fun inCar(): Boolean {
        if (!enabled()) return false
        if (carMac().isEmpty()) return false
        return carBtLinked()
    }

    /**
     * ★★★ 3.21.16（用户 2026-11-04）：**车机蓝牙连着 ⇒ 车辆不可能熄火**。
     *
     *   用途：「临时下车」判熄火时当**第一道判据**（零网络、零等待）。
     *   车机熄火/下电后链路会断开 —— 反过来，手机此刻还挂在车机上，
     *   说明车机还通电着车，人临时下车这个场景必然成立。
     *
     *   ⚠ 与 [inCar] 的区别：**不看抑制开关**。抑制开关管的是"别自动解锁"，
     *     判熄火是另一件事，开关关着也必须能判。唯一的硬条件是"绑定过车机 MAC"。
     *   ★ 3.22.16：判据改为 [carBtLinked]，与 [inCar] 同源。
     */
    fun mediaLinked(): Boolean = carMac().isNotEmpty() && carBtLinked()

    /**
     * **供界面显示**的连接态 —— 不受任何开关影响，只报事实。
     * ★ 3.22.16：只有一路（绑定的那台车机连没连），界面上不再分媒体/通话两行。
     */
    fun audioLinked(): Boolean {
        if (carMac().isEmpty()) return false
        return carBtLinked()
    }

    /** 供日志/界面读的「抑制原因」一句话（不抑制时返回空串）。 */
    fun inCarWhy(): String {
        if (!enabled()) return ""
        val mac = carMac()
        if (mac.isEmpty()) return ""
        if (!carBtLinked()) return ""
        // ★ 3.22.16：只报事实来源，不再分媒体/通话 —— 排障要知道的是"哪一级判到的"。
        val src = when {
            aclAddrs.contains(mac) -> "ACL 广播"
            deviceLevelLinked(mac) -> "设备级查询"
            else -> "音频路由表"
        }
        return "车机蓝牙已连接（" + AppLog.maskId(mac) + "，判据=$src）"
    }

    // ─────────────────── 设备类别（★ 3.22.08 耳机误判根治）───────────────────
    /**
     * ★★★ 3.22.08（2026-11-10 用户反馈「带的蓝牙耳机也会抑制，他都没在蓝牙抑制界面
     *   那里面选绑定耳机啊」）：
     *
     *   **判据只该认「车机」，不能认「任何一台 A2DP 设备」。** 之前有两个洞：
     *
     *   洞①（真凶）`a2dpAnyConnected()` / `hfpAnyConnected()` 是**适配器级全局态**，
     *      不区分设备。戴着蓝牙耳机走路时，A2DP 全局就是"已连"⇒
     *      「媒体抑制·上锁」/「临时下车」的**停采**判据成立 ⇒ 整条判定链停摆 ⇒
     *      走到车边不解锁。用户体感就是"耳机把解锁掐了"，而且他确实没绑过耳机。
     *      ——这个洞不需要绑错设备，只要勾了「上锁」就中招。
     *
     *   洞② 绑定列表 `pairedDevicesJson()` 把**所有已配对设备**混在一起列
     *      （耳机 / 手表 / 音箱 / 车机），点第一行就绑。一旦绑到耳机，
     *      `inCar()` 会永远命中那副耳机。
     *
     *   两道闸，缺一不可：
     *     ① **类别闸**：命中 MAC 的设备若 BluetoothClass 是耳机类，一律不算车机。
     *     ② **绑定闸**：`bind()` 拒绝把耳机类设备绑成车机（从源头堵住误绑）。
     *
     *   ⚠ 只做**黑名单**（排除耳机），不做白名单（不要求必须 0x0420 CAR_AUDIO）：
     *     实测车机上报五花八门（0x0400 未细分 / 0x0414 音箱 / 0 无类别都见过），
     *     白名单会把真车机一起排掉 —— 那等于把抑制功能整条废掉。
     *   ⚠ 取不到类别（-1）时按「不是耳机」处理，宁放行真车机（抑制失效是可接受的退化），
     *     也不错误地把车机当耳机（那会让抑制永久不生效且用户无从排查）。
     */
    @SuppressLint("MissingPermission")
    private fun classOf(mac: String): Int {
        val ctx = appCtx ?: return -1
        val ad = try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (_: Throwable) { null } ?: return -1
        return try {
            ad.bondedDevices?.firstOrNull { it.address?.equals(mac, true) == true }
                ?.bluetoothClass?.deviceClass ?: -1
        } catch (_: Throwable) { -1 }
    }

    /** 耳机 / 耳麦 / 便携音频类 —— 这三类**永远**不是车机。车机不会把自己报成它们。 */
    private fun isHeadsetClass(cls: Int): Boolean =
        cls == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ||   // 0x0404 耳麦
            cls == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||      // 0x0418 耳机
            cls == BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO     // 0x041C 便携音频

    /** 当前绑定的设备是不是耳机（3.22.08：给 UI 直接说人话用）。未绑定 ⇒ false。 */
    fun boundIsHeadset(): Boolean {
        val m = carMac()
        if (m.isEmpty()) return false
        return isHeadsetClass(classOf(m))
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
                val cls = try { d.bluetoothClass?.deviceClass ?: -1 } catch (_: Throwable) { -1 }
                arr.put(
                    JSONObject()
                        .put("name", try { d.name } catch (_: Throwable) { null } ?: "(未命名)")
                        .put("mac", mac)
                        .put("bound", mac == bound)
                        .put("connected", nowConnected.contains(mac))
                        // ★★★ 3.22.08：把类别一起给前端 —— 耳机要在列表里被标出来并禁点，
                        //   否则用户还是分不清哪一行才是车机。
                        .put("cls", cls)
                        .put("headset", isHeadsetClass(cls))
                )
            }
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    /**
     * 当前**连着**的设备地址集合（给绑定列表标「已连接」用）。
     * ★ 3.22.16：ACL 缓存 ∪ 设备级 getConnectionState —— 与 [carBtLinked] 同一套判据，
     *   不再通过 `connectedDevices`（那个列表在部分 ROM 上恒空）。
     */
    @SuppressLint("MissingPermission")
    private fun connectedAddrs(): Set<String> {
        val out = HashSet<String>(aclAddrs)
        val ctx = appCtx ?: return out
        val ad = try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (_: Throwable) { null } ?: return out
        val bonded = try {
            ad.bondedDevices ?: emptySet<BluetoothDevice>()
        } catch (_: Throwable) { emptySet<BluetoothDevice>() }
        for (d in bonded) {
            val m = try { d.address?.uppercase() } catch (_: Throwable) { null } ?: continue
            if (out.contains(m)) continue
            for (p in listOfNotNull(a2dp, headset)) {
                val st = try { p.getConnectionState(d) } catch (_: Throwable) { -1 }
                if (st == BluetoothProfile.STATE_CONNECTED) {
                    out.add(m)
                    break
                }
            }
        }
        return out
    }

    /**
     * 绑定 / 解绑（mac 为空 = 解绑）。
     *
     * ★★★ 3.22.08：**拒绝把耳机类设备绑成车机。**
     *   绑定列表里耳机、手表、音箱、车机是混着列的，用户很容易顺手点第一行。
     *   一旦绑错，`inCar()` 会永远命中那副耳机 —— 戴着耳机走到车边就永不解锁，
     *   而且界面上"已连接"看起来一切正常，用户根本不知道该改哪里。
     *   从源头拒掉，并留一条能看懂的日志。
     *
     * @return true = 已绑定/已解绑；false = 被拒（耳机类设备）
     */
    fun bind(mac: String, name: String): Boolean {
        val m = mac.trim().uppercase()
        /* ★★★ 3.23.17（用户 2026-11-13）：「你为什么要区分他是耳机还是什么东西？
           你现在直接把用户给禁止选择了，你感觉这样合适吗？」

           ⇒ **取消耳机类设备的绑定禁令**。设备类别只是系统给的一个标注，
             部分车机（尤其国产车机 / 后装大屏）确实会把自己报成耳机或便携音频类，
             按类别拒绝会让人根本绑不上自己的车 —— 那是我们的判断错，不是用户的问题。
             现在照绑，只在日志里记一条类别，便于以后排查。 */
        if (m.isNotEmpty()) {
            val cls = classOf(m)
            if (isHeadsetClass(cls)) {
                AppLog.add(
                    "绑定：" + (name.ifBlank { "(未命名)" }) + "（" + AppLog.maskId(m) +
                        "）系统标注为耳机类（class=0x" + Integer.toHexString(cls) +
                        "）—— 按用户选择照常绑定"
                )
            }
        }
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
        return true
    }
}
