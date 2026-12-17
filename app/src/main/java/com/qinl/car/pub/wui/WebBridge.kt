package com.qinl.car.pub.wui

import kotlin.coroutines.resume
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.qinl.car.pub.AdvancedConfig
import com.qinl.car.pub.ActionFeedback
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CloudCmdQueue
import com.qinl.car.pub.CmdLogStore
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.SimSignals
import com.qinl.car.pub.FriendlyError
import com.qinl.car.pub.KeepAliveHelper
import com.qinl.car.pub.LogUploader
import com.qinl.car.pub.OccupancyCache
import com.qinl.car.pub.bluetooth.BleDirectSession
import com.qinl.car.pub.bluetooth.BydBleSignClient
import com.qinl.car.pub.bluetooth.BydBleKeyManager
import com.qinl.car.pub.bluetooth.BydNativeBtBridge
import com.qinl.car.pub.bluetooth.LinkTruth
import com.qinl.car.pub.byd.BydException
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.cloud.WatchChan
import com.qinl.car.pub.cloud.WatchCloud
import com.qinl.car.pub.cloud.WatchQrService
import com.qinl.car.pub.byd.BydLoginKeyFetch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 界面桥 —— WebView(assets/ui) ↔ 原生能力。
 *
 * ★ 设计原则（用户 2026-09-25 要求）：
 *   界面照目标 App 的观感重做，但**只连自己的服务器**（8788 云桥 + 8787 比亚迪云），
 *   不保留任何第三方 App 的接口、回调、SDK 或数据上报通道。
 *   凡是加密/密钥/凭据相关的能力都留在原生侧，JS 只拿结果、拿不到密钥原文。
 *
 * ⚠ 线程模型：@JavascriptInterface 方法运行在 WebView 的 JavaBridge 线程，
 *   因此所有回调统一 post 回主线程用 evaluateJavascript 推给 JS。
 */
class WebBridge(private val act: Activity, private val web: WebView) {

    /** 主线程定时器（状态栏刷新等；只做调度，不做网络）。 */
    private val archHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** ★ 3.20.66：本地文件备份（Download/qinl-car-conf.json）的最小间隔。 */
    private val LOCAL_MIN_GAP_MS = 10_000L
    /** 上一次写本地文件的时刻。 */
    @Volatile private var localLastAt = 0L

    /** ★ 3.20.94：口袋补偿不可用时的重探节流（用户去系统里打开传感器后不用重启 App）。 */
    @Volatile private var pocketReprobeAt = 0L

    /**
     * ★★★ 3.20.82：界面链路三态（已直连 / 待命 / 未连接）的状态机。
     *
     * 放在桥实例上而不是 object 上：Activity 重建 = 新桥 = DOWN 起步，下一拍立刻按真证据
     * 重新落态，不会把上一轮 Activity 的 lastEvidenceAt 带过来把「下落去抖」拖长。
     */
    private val linkTruth = LinkTruth()

    // ★ 3.15.111：watch 域加密通道 / 扫码云控要 applicationContext —— 构造时就位，
    //   早于任何 status / 控车 / 扫码调用（WatchCloud.prep 里 WatchChan.init 要用）。
    init {
        WatchCloud.attach(act.applicationContext)
        // ★ 3.20.12：登记"当前活着的主界面桥"，供后台的云控结果确认把车况推上来
        //   （见 [pushBriefFromConfirm]）。MainActivity 重建时会自然覆盖成新的那一个。
        live = this
        // ★★★ 3.20.66（用户 2026-10-30）：「媒体卡片或者桌面卡片。点击按钮 控制日志必须同步显示」。
        //   台账一变就把最新全量推给前端；前端在设置页就就地重渲染，不再等用户手动点刷新。
        //   桌面卡 / 锁屏媒体卡 / 通知栏这些入口都不经过界面，这层推送是它们唯一能被"看见"的通道。
        com.qinl.car.pub.CmdLogStore.setOnChange {
            push("onCmdLog", com.qinl.car.pub.CmdLogStore.toJsonArray(act))
        }
    }

    companion object {
        /**
         * ★★★ 3.20.12（用户 2026-10-25：「既然都拉车况了，把主界面一起更新了呗」）：
         * **当前活着的主界面桥**。null = 主界面不在（锁屏卡 / 通知栏 / 后台路径）。
         *
         * 为什么要这个静态引用：云控的「结果确认」跑在
         * [com.qinl.car.pub.CloudAckConfirm] 的后台协程里，它是个 object、拿不到 WebBridge 实例；
         * 而确认时拉到的那份车况如果只用来判定、不推给界面，就等于白拉 ——
         * 用户点了解锁，车况明明已经变了，主界面还停在旧状态。
         */
        @Volatile
        private var live: WebBridge? = null

        /**
         * ★★★ 3.26.202（工单「定位文字地址偏东北500米左右」）：系统 Geocoder 后端口径判据。
         *
         * 根因链：3.26.185 把「Geocoder=GCJ02 口径」写死 —— 只对**国产无 GMS ROM** 成立
         * （逆地理后端是高德系）。带 Google GMS 的设备 Geocoder 后端=Google 服务，
         * **WGS84 口径**：GCJ02 坐标直查 = 地址落在「真实位置+Δ」处（Δ 因地区 300~700m，
         * 该用户地区 ≈ 东北 500m）。用户手机无 GMS 测不出，一上线工单就来了。
         *
         * 判法：PackageManager 查 com.google.android.gms（manifest <queries> 已声明）。
         * 有 GMS ⇒ Geocoder 按 WGS84 口径（查地址前先 gcj2wgs）；无 GMS ⇒ GCJ02 直查。
         * 进程级缓存一次（装没装 GMS 运行期不会变）。
         */
        @Volatile
        private var gmsGeocoderCache: Boolean? = null

        /** true = 设备带 Google GMS，Geocoder 后端按 WGS84 口径处理。 */
        fun geocoderIsWgs84(act: Activity): Boolean {
            gmsGeocoderCache?.let { return it }
            val has = try {
                act.packageManager.getPackageInfo("com.google.android.gms", 0) != null
            } catch (_: Throwable) {
                false
            }
            gmsGeocoderCache = has
            AppLog.add("[定位] Geocoder 口径判据：GMS=${if (has) "有→按WGS84(查前gcj2wgs)" else "无→按GCJ02(直查)"}")
            return has
        }

        /**
         * ★★★ 客户需求（2026-10-29）：把报警状态推给主界面。
         *
         * 主界面不在（锁屏卡 / 后台路径 / 进程刚起）时返回 false —— 这**不影响报警本身**，
         * 因为 [com.qinl.car.pub.AlarmCenter.currentJson] 是可查询状态，
         * 页面加载 / 回前台时用 `alarmState()` 主动拉一次就补上了。
         */
        fun pushAlarm(json: String): Boolean {
            val b = live ?: return false
            return try { b.push("onAlarm", json); true } catch (_: Throwable) { false }
        }

        /** ★ 2026-12-02：位置调度器从后台（广播/闹钟）推车辆位置给界面。界面不在返回 false，不影响缓存。 */
        fun pushVehicleLocation(json: String): Boolean {
            val b = live ?: return false
            return try { b.push("onVehicleLocation", json); true } catch (_: Throwable) { false }
        }

        /** ★ 2026-12-02：推围栏快照给界面（刷新「上报·周期」行）。 */
        fun pushGeoFence(json: String): Boolean {
            val b = live ?: return false
            return try { b.push("onGeoFence", json); true } catch (_: Throwable) { false }
        }

        /**
         * ★★★ 2026-12-05：5min 位置心跳算完新距离后，通知界面重算「与车的距离」卡片。
         *   心跳每次都读手机缓存位置（位移判定内部已算过 toCarM），但旧逻辑只用它判位移、
         *   命中才拉车位 —— 卡片距离停在进页面那一刻，人走远了也不动。这里推一个信号，
         *   前端收到后调 carDistance(gLoc) 用最新手机缓存位置重算，口径与手动点击完全一致，
         *   不触发任何额外云端拉取（零耗电）。界面不在则静默落空，下次进页面照常重算。
         */
        fun pushDistTick(): Boolean {
            val b = live ?: return false
            return try { b.push("onDistTick", "{}"); true } catch (_: Throwable) { false }
        }

        /**
         * ★★★ 3.24.75（用户 2026-11-21 追问）：「**授权账户没有拉到主账户的手机号码的
         *   让你弹出一个主账户手机号码输入框，你为什么没做？**」
         *
         * 3.24.22 只做了「扫码 ok 且 phone 为空」这一条触发 —— 实测永远弹不出来：
         * 授权账户扫码时云端给的是**它自己的**手机号（11 位、形态合法），车机不认而已。
         * 真正的判据是**车机明确拒号**（isUserInfoAuthPass=40），由 [BleDirectSession] 调到这里。
         * ★ 3.26.198：code=41（凭据不被认可）也走本桥推送，但 msg 带「重新扫码」——
         *   前端命中后自动弹扫码窗（3.16.13 同款），**不置** [CredentialManager.BLE_OWNER_PHONE_NEED]。
         *
         * 主界面不在（后台自动重连时最常见）也**不算丢**：同一时刻
         * [CredentialManager.BLE_OWNER_PHONE_NEED] 已置 "1"（仅 40），下次进 App 时前端
         * `ownerPhonePending()` 会把它补弹出来。
         */
        fun pushLegacyPhoneNeed(msg: String): Boolean {
            val b = live ?: return false
            return try {
                b.push("onLegacyPhoneNeed", JSONObject().put("msg", msg).toString())
                true
            } catch (_: Throwable) { false }
        }

        /**
         * 把后台确认拉到的车况推给主界面。**主界面不在时返回 false**（调用方自己登记门控）。
         */
        fun pushBriefFromConfirm(brief: Map<String, Any?>): Boolean {
            val b = live ?: return false
            return try { b.applyBriefFromConfirm(brief) } catch (_: Throwable) { false }
        }

        /**
         * ★★★ 3.21.50（用户 2026-11-06）：「3d 实时接收了，为什么不更新 APP 数据？」
         *
         * 0x3D 到达时由 [com.qinl.car.pub.BleBriefSink] 调用，把**刚落库的蓝牙快照**推给主界面。
         *
         * 以前没有这条路：0x3D 只写内存，界面要等 WebView 里 `setInterval` 触发 `doStatus`
         * 才更新 —— 而息屏/后台时那个定时器被系统挂起，靠近解锁时界面永远慢一拍。
         *
         * 主界面不在（锁屏卡 / 后台 / 进程刚起）时返回 false，**这不是失败**：
         * 回前台时页面加载会自己拉一次 `status`，`last_brief` 里已有蓝牙最新值。
         *
         * ⚠ 这里传的是**已经合并落盘**的完整快照（`BleBriefSink.mergeAndPersist` 的返回值），
         *   不是裸的蓝牙 brief —— 裸 brief 没有电量/续航/里程，直接推会让界面变 "--"。
         */
        fun pushBriefFromBle(mergedJson: String): Boolean {
            val b = live ?: return false
            return try {
                b.push(
                    "onStatus",
                    JSONObject().apply {
                        put("ok", true)
                        put("brief", JSONObject(mergedJson))
                    }.toString()
                )
                true
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * ★ 3.14.6 修正：这里就是 watchkit §2.7 的**车控码本体**（控制帧 DATA=e5‖cmd‖…），
         *   直接透传给 BydBleSignClient。旧值 0x01/0x03 是"车机回执的 action 码"，
         *   被底层 `if (cmdCode == 5) 0x05 else 0x07` 一 mapped，解锁实际发的是 0x07（锁车）。
         *   真机已标定：0x05 解锁 / 0x07 锁车 / 0x1a 开尾箱 / 0x18 关尾箱（watchkit 导出）；
         *   0x0a 闪灯鸣笛（协议导出推断，未实车验证，失败自动走远程兜底）。
         */
        private const val BLE_CMD_UNLOCK = 0x05
        private const val BLE_CMD_LOCK = 0x07
        private const val BLE_CMD_TRUNK_OPEN = 0x1a
        private const val BLE_CMD_TRUNK_CLOSE = 0x18
        private const val BLE_CMD_LOCATE = 0x0a

        /**
         * ★★★ 3.14.38：从 **native 码表**取车控码（闪灯 / 关窗 / 启动 / 熄火 / 空调）。
         *
         * 为什么不写死常量：协议导出文档里 0x03(开空调) / 0x08(熄火) 都标着
         * 「【推断】未实车验证」，而 so 是比亚迪自己的实现 —— 返回值就是车端认的码。
         * 取不到（so 未加载 / 返回 ≤0）就返回 null，调用方自动回落云端，
         * **绝不盲发未知码**（错码可能触发完全相反的动作，最坏情况会把车解锁）。
         */
        private fun nativeCode(name: String): Int? =
            try {
                BydNativeBtBridge.getCommandCodes()[name]?.takeIf { it in 1..0xFE }
            } catch (_: Throwable) {
                null
            }

        /**
         * ★★★ 3.16.90 三修（用户 2026-10-23「蓝牙图标一闪一闪的」）：
         *   `connected` 的**保持窗口**。判据本身要求「这一轮真的读到 RSSI」，
         *   而 readRemoteRssi 每 500ms 一次、偶发一次失败（或正被重连/让路打断）就会翻假，
         *   下一次又真 —— 界面角标跟着 500ms 抖成闪烁。
         *   现在：读到过就记时刻，**1 秒内**即使本轮采样失败也保持「已连接」；
         *   适配器关 / 服务停依旧立刻 false（不掩盖真断开）。
         */
        @Volatile private var connSeenAt: Long = 0L
        private const val CONN_HOLD_MS = 1_000L
    }

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())


    // ───────────────────────── 基础设施 ─────────────────────────

    private fun push(fn: String, payload: String) {
        /* ★★★ 3.21.34：**JSON 转义挪到调用线程，不再占主线程。**
         *   `onBleState` 是每秒一次的高频路径，`bleState()` 出来的 JSON 有 1~2KB。
         *   原来整个 `JSONObject.quote()` 都在 `ui.post` 里 —— 等于每秒都在主线程
         *   把它逐字符转义一遍，与 WebView 的布局/绘制抢同一个消息队列。
         *   转义是无状态纯函数，放哪个线程都一样；只有 `evaluateJavascript` 必须主线程。
         *   ⚠ 调用方有 BLE 线程也有主线程，两边都安全。 */
        val lit = try { JSONObject.quote(payload) } catch (_: Throwable) { return }
        ui.post {
            try {
                web.evaluateJavascript("window.Q&&window.Q.$fn&&window.Q.$fn($lit);", null)
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:234", swE) }
        }
    }

    fun destroy() {
        try { scope.cancel() } catch (swE: Throwable) { AppLog.swallow("web.bridge:239", swE) }
        // ★ 3.20.12：主界面销毁 → 摘掉静态引用，别让后台确认往一个死 WebView 推。
        if (live === this) live = null
        // ★ 3.20.66：台账监听也一起摘掉，否则 CmdLogStore（object，活到进程结束）
        //   会一直攥着这个已销毁的 WebBridge 和它的 Activity。
        if (live == null) com.qinl.car.pub.CmdLogStore.setOnChange(null)
    }

    private fun jbool(b: Boolean) = if (b) "1" else "0"

    /** 蓝牙服务日志 → 界面日志区 */
    private val bleLogListener: (String) -> Unit = { msg -> push("onLog", msg) }

    /** ★ 3.14.14 蓝牙状态即时推送：RSSI/靠近远离每变化一次就推 UI（不再等轮询） */
    private val bleStateListener: (Int, String, Boolean) -> Unit = { _, _, _ ->
        /* ★★★ 3.23.75：**200ms 节流。**
         *   这条回调挂在 BLE 扫到帧 / 判定变化上 —— 真机扫到本车时一秒能来十几下，
         *   每一下都完整构造一遍 bleState。而前端示波器本来就是 200ms 拉一次，
         *   推得比它快没有任何可见收益，只是把主线程烧在重复的 JSON 构造上。 */
        pushBleState(200L)
    }

    /** 界面可见时才挂监听（避免不可见时白推 JS） */
    fun attachBleLog() {
        /* ★★★ 3.21.03（用户 2026-11-04「界面没有刷新也点不了」）：
           界面的日志面板 `#bleLog` 在 3.14.6 就从 index.html 删掉了，JS 侧
           `appendBleLog` 拿到消息第一句就是 `if (!el) return;` —— 也就是**每条 BLE 日志
           都白发一次跨桥调用**（诊断模式下每秒十几条，每条都要主线程 JSON 转义 +
           evaluateJavascript）。界面没有日志面板就不挂这条监听。
           ⚠ 将来恢复日志面板：把下面这行 addLogListener 放开即可，其余不用动。 */
        // try { com.qinl.car.pub.BleScanService.addLogListener(bleLogListener) } catch (_: Throwable) {}
        try { com.qinl.car.pub.BleScanService.addStateListener(bleStateListener) } catch (swE: Throwable) { AppLog.swallow("web.bridge:270", swE) }
    }

    fun detachBleLog() {
        try { com.qinl.car.pub.BleScanService.removeLogListener(bleLogListener) } catch (swE: Throwable) { AppLog.swallow("web.bridge:274", swE) }
        try { com.qinl.car.pub.BleScanService.removeStateListener(bleStateListener) } catch (swE: Throwable) { AppLog.swallow("web.bridge:275", swE) }
    }

    /** 界面回到前台时推一次最新状态 */
    fun pushBleState(minGapMs: Long = 1200L) {
        /* ★★★ 3.23.75（用户 2026-11-15「APP 特别卡」）：
         *   `onResume` 会因息屏/亮屏、权限框关闭、切页返回、点通知等**反复触发**，
         *   每次都完整构造一遍 bleState（120 个字段 + 十几个跨模块 getter）。
         *   BLE 状态回调更密（一秒十几下）。两条路都汇到这里，按各自的最小间隔合并：
         *     · onResume  → 1200ms（这个信号本来就不需要更实时）
         *     · BLE 回调  → 200ms（对齐前端示波器的刷新率，推更快肉眼看不出）
         *   诊断包里 14 次「连续阻塞 3000ms」全部挂在这条链上，起因就是这个重复投递。
         *   ⚠ 只合并「重复请求」，不丢真实变化：200ms 的窗口内 BLE 状态本来就只有一帧。 */
        val _nowMs = android.os.SystemClock.uptimeMillis()
        if (_nowMs - lastPushBleAt < minGapMs) return
        lastPushBleAt = _nowMs
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:291", swE) }
    }

    /** ★ 3.23.75：pushBleState 的去重时间戳（uptimeMillis），两条触发路径共用。 */
    @Volatile private var lastPushBleAt = 0L

    /** 原生侧统一日志（同时进 AppLog，供「导出日志」用） */
    private fun nativeLog(msg: String) {
        try { AppLog.add("[界面] " + msg) } catch (swE: Throwable) { AppLog.swallow("web.bridge:299", swE) }
    }

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：「好多人反馈说你添加那个抖音ID他找不到。点击一下复制」
     *
     * 抖音号是 `YOUR_DOUYIN` 这种带下划线的 ID —— 用户照着屏幕看很容易把 `_` 当成空格、或者
     * 大小写拼错，搜半天搜不到人。这里给一个「点一下就抄进剪贴板」的接口。
     *
     * ⚠ **不走 WebView 里的 `navigator.clipboard`**：assets 页面是 `file://` 来源，
     *   不是 secure context，Android WebView 上大概率直接 reject 且**没有任何提示**
     *   → 用户只会觉得「点了没反应」，比没有这个功能还糟。
     *   原生 ClipboardManager 不看来源、不弹权限（Android 13+ 系统自己会给「已复制」气泡）。
     */
    @JavascriptInterface
    fun copyText(text: String): String {
        return try {
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                ?: return "{\"ok\":false,\"msg\":\"这个系统没有剪贴板服务\"}"
            cm.setPrimaryClip(android.content.ClipData.newPlainText("BYD 控车", text))
            JSONObject().put("ok", true).put("msg", "已复制：$text").toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false)
                .put("msg", "复制失败（" + (t.message ?: t.javaClass.simpleName) + "）").toString()
        }
    }

    /**
     * ★★★ 2026-12-01（用户要求）：双击「钥匙类型」→ 把本机存储的授权 token 复制到剪贴板。
     * ★★★ 2026-12-02 扩展：把 watch 域完整会话（ble_watch_session）也一并复制——
     *   沙箱复刻合法 watch 域请求需要 watchImei/sign_token/encry_token/app_channel/
     *   identifier/identifier_type/objective/vehicle_brand/app_version/soft_type/
     *   terminal_type/pass_word/support/time_base 全套字段，缺一即服务端判会话失效。
     *
     * 复制内容（明文只进系统剪贴板，**不写日志、不回传给前端**）：
     *   · watch 域会话：ble_watch_session 原始 JSON + 逐字段展开；
     *   · 云端会话：userId / signToken / encryToken / superId（BydSessionStore）；
     *   · 蓝牙钥匙：token + 全套 BLE_WATCH_* 凭证（imei/vin/userId/pwd/mac/phone）。
     * 前端拿到的 msg 是**脱敏**的「已复制 N 项 token」，toast 里绝不带 token 明文。
     * 走原生 ClipboardManager，理由同 [copyText]（assets 页面是 file://，navigator.clipboard 不可用）。
     */
    @JavascriptInterface
    fun copyLocalToken(): String = try {
        val lines = mutableListOf<String>()
        var n = 0
        // ★ 2026-12-02：watch 域完整会话（沙箱复刻请求的全部字段来源）
        try {
            val sess = CredentialManager.get("ble_watch_session", "").trim()
            if (sess.isNotEmpty()) {
                lines += "[watch会话-原始JSON]"
                lines += sess
                lines += "[watch会话-字段]"
                val o = org.json.JSONObject(sess)
                val keys = arrayOf(
                    "watch_imei", "sign_token", "encry_token", "app_channel",
                    "identifier", "identifier_type", "objective", "vehicle_brand",
                    "app_version", "soft_type", "terminal_type", "pass_word",
                    "support", "time_base", "auto_type", "energy_type",
                    "tbox_version", "air_type", "plate", "model"
                )
                for (k in keys) {
                    val v = o.optString(k, "")
                    if (v.isNotEmpty()) { lines += k + "=" + v; n += 1 }
                }
            }
        } catch (_: Throwable) {}
        try {
            com.qinl.car.pub.byd.BydSessionStore.load()?.let { s ->
                lines += "[账号域云端会话]（postTokenJson 复刻用）"
                lines += "userId=" + s.userId
                lines += "signToken=" + s.signToken
                lines += "encryToken=" + s.encryToken
                if (!s.superId.isNullOrEmpty()) lines += "superId=" + s.superId
                // ★ 2026-12-07（用户要求）：脚本复刻账号域请求所需的**派生密钥与身份**。
                //   contentKey / signKey / identifier 都是签名串与密文的直接入参，
                //   脚本里不必再自己 md5，直接抄这几行即可对齐 App 的请求。
                lines += "contentKey=" + s.contentKey()   // md5(encryToken) 大写
                lines += "signKey=" + s.signKey()         // md5(signToken) 大写
                lines += "identifier=" + s.effectiveApiIdentifier  // 外层 identifier（superId 优先）
                n += 4
            }
        } catch (_: Throwable) {}
        // ★ 2026-12-07（用户要求）：账号域云端请求配置 —— 脚本直接发请求时，
        //   baseUrl / appChannel / imeiMD5 / 品牌键都要与 App 一致，否则签名对不上或判异常设备。
        try {
            com.qinl.car.pub.byd.BydLocal.config()?.let { cfg ->
                lines += "[账号域请求配置]"
                lines += "baseUrl=" + cfg.baseUrl
                lines += "appChannel=" + cfg.appChannel
                lines += "cnAppVersion=" + cfg.cnAppVersion
                lines += "imeiMD5=" + cfg.device.imeiMd5       // = md5Hex(账号手机号)，签名必需
                lines += "imei=" + cfg.device.imei
                lines += "mac=" + cfg.device.mac
                lines += "ostype=" + cfg.device.ostype
                lines += "osVersion=" + cfg.device.osVersion
                lines += "targetBrand=" + com.qinl.car.pub.byd.BrandOverride.targetBrand(cfg)
                lines += "vehicleBrand=" + com.qinl.car.pub.byd.BrandOverride.vehicleBrand(cfg)
                lines += "identifierType=0"   // 有 vin → 0；无 vin → 2（见 buildCnTokenOuterEnvelope）
                lines += "[鉴权说明]"
                lines += "签名串=sha1(buildCnSignString(inner+appChannel+identifier+identifierType+imeiMD5+reqTimestamp+targetBrand+vehicleBrand[+objective]),signKey)"
                lines += "inner密文=aesEncryptHex(compactAscii(inner),contentKey) → encryData"
                lines += "位置端点=/vehicleInfo/gps/locationRequestService（POST，inner 需含 vin）"
                n += 12
            }
        } catch (_: Throwable) {}
        try {
            val be = CredentialManager.get(CredentialManager.BLE_ENCRY_TOKEN).trim()
            val bs = CredentialManager.get(CredentialManager.BLE_SIGN_TOKEN).trim()
            if (be.isNotEmpty() || bs.isNotEmpty()) {
                lines += "[蓝牙钥匙]"
                if (be.isNotEmpty()) { lines += "bleEncryToken=" + be; n += 1 }
                if (bs.isNotEmpty()) { lines += "bleSignToken=" + bs; n += 1 }
                // ★ 2026-12-02：蓝牙钥匙全套凭证
                val extra = arrayOf(
                    "bleWatchImei" to CredentialManager.BLE_WATCH_IMEI,
                    "bleWatchVin" to CredentialManager.BLE_WATCH_VIN,
                    "bleWatchUserId" to CredentialManager.BLE_WATCH_USER_ID,
                    "bleWatchPwd" to CredentialManager.BLE_WATCH_PWD,
                    "bleWatchMac" to CredentialManager.BLE_WATCH_MAC,
                    "bleWatchPhone" to CredentialManager.BLE_WATCH_PHONE
                )
                for ((label, key) in extra) {
                    val v = CredentialManager.get(key).trim()
                    if (v.isNotEmpty()) { lines += label + "=" + v; n += 1 }
                }
            }
        } catch (_: Throwable) {}
        if (n == 0) {
            JSONObject().put("ok", false).put("msg", "本机暂无 token，请先扫码授权 / 云端登录").toString()
        } else {
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            if (cm == null) {
                JSONObject().put("ok", false).put("msg", "这个系统没有剪贴板服务").toString()
            } else {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("BYD 本机 token", lines.joinToString("\n")))
                JSONObject().put("ok", true).put("count", n)
                    .put("msg", "已复制本机 token（$n 项）到剪贴板").toString()
            }
        }
    } catch (t: Throwable) {
        JSONObject().put("ok", false)
            .put("msg", "复制失败（" + (t.message ?: t.javaClass.simpleName) + "）").toString()
    }

    // ───────── 2026-12-01 车距计算（参考 BYD 主 App calculateTwoPointDistance）─────────
    // WebView 用空 WebChromeClient，前端 navigator.geolocation 拿不到定位 ⇒ 手机坐标走原生 LocationManager。

    /** 取手机最后一个已知位置（GPS + Network 里时间戳较新者）。无定位权限 / 未开定位返回 null。 */
    private fun lastPhoneLocation(): android.location.Location? {
        if (act.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            act.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        val lm = act.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            ?: return null
        var best: android.location.Location? = null
        for (p in arrayOf(android.location.LocationManager.GPS_PROVIDER,
                          android.location.LocationManager.NETWORK_PROVIDER)) {
            val loc = try { lm.getLastKnownLocation(p) } catch (_: Throwable) { null } ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        // ★ v1090：系统定位是 WGS-84，车机/高德/腾讯是 GCJ-02。取数即转，内部一律 GCJ-02。
        return best?.let { com.qinl.car.pub.GeoCoord.asGcj(it) }
    }

    /** 手机当前坐标（前端"用手机当前位置设中心"用；替代失效的 navigator.geolocation）。 */
    @JavascriptInterface
    fun phoneLocation(): String = try {
        val loc = lastPhoneLocation()
        if (loc == null) {
            JSONObject().put("ok", false).put("msg", "拿不到手机定位：请打开定位开关并授予定位权限").toString()
        } else {
            JSONObject().put("ok", true)
                .put("lat", loc.latitude).put("lng", loc.longitude)
                .put("time", loc.time).put("provider", loc.provider).toString()
        }
    } catch (t: Throwable) {
        JSONObject().put("ok", false).put("msg", "定位失败（" + (t.message ?: t.javaClass.simpleName) + "）").toString()
    }

    /**
     * BYD 同款距离格式化——项目里所有「距离」展示统一走这里，避免各页面规则不一致。
     * 实证（BYD 主 App resources.arsc 字符串模板）：%dcm / %d米 / %dkm / %,d公里，
     * 另有「人车距离超出15m」佐证近距离用整数米。依据见 /workspace/BYD主App-车距计算分析.md。
     *   < 1m      → "XXcm"
     *   < 1000m   → "XX米"（整数，寻车主场景）
     *   ≥ 1000m   → "X公里"（整数，BYD 不带小数）
     */
    private fun bydDistanceFmt(m: Float): String {
        val rounded = Math.round(m)
        return when {
            m < 1f -> "${Math.round(m * 100)}cm"
            // 1km 以内显示米；≥1km 显示公里并保留 2 位小数（如 1.37 公里，与腾讯地图口径一致）。
            rounded < 1000 -> "${rounded}米"
            else -> String.format(java.util.Locale.CHINA, "%.2f公里", m / 1000f)
        }
    }

    /** 车机坐标 → 手机当前位置的球面直线距离（统一走 GeoCoord.distanceM，两端均 GCJ-02）。 */
    @JavascriptInterface
    fun carDistance(carLatS: String, carLngS: String): String = try {
        val carLat = carLatS.toDouble()
        val carLng = carLngS.toDouble()
        if (carLat !in -90.0..90.0 || carLng !in -180.0..180.0) {
            JSONObject().put("ok", false).put("msg", "车机坐标无效").toString()
        } else {
            val loc = lastPhoneLocation()
            if (loc == null) {
                JSONObject().put("ok", false).put("msg", "拿不到手机定位，无法计算距离").toString()
            } else {
                val m = com.qinl.car.pub.GeoCoord.distanceM(carLat, carLng, loc.latitude, loc.longitude)
                val fmt = bydDistanceFmt(m)
                AppLog.add("[距离] 车GCJ($carLat,$carLng) → 手机GCJ(${loc.latitude},${loc.longitude})" +
                    " src=${loc.provider} 定位时刻=${loc.time} 距今=${(System.currentTimeMillis()-loc.time)/1000}s" +
                    " = ${m}m → $fmt（两端均GCJ-02，与官方/腾讯同口径）")
                JSONObject().put("ok", true).put("meters", m.toDouble()).put("fmt", fmt)
                    .put("myLat", loc.latitude).put("myLng", loc.longitude).toString()
            }
        }
    } catch (t: Throwable) {
        JSONObject().put("ok", false).put("msg", "距离计算失败（" + (t.message ?: t.javaClass.simpleName) + "）").toString()
    }

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：「点击作者的抖音ID之后，复制的同时弹出这个图片」——
     *   弹层里那颗「保存图片」把 assets 里的图写进系统相册。
     *
     * ## 为什么不用 `<a download>`
     *   WebView 在 `file://` 下对 `download` 属性基本无动作（不落相册、也没有任何提示）。
     *   直接走 `MediaStore.Images` 写一条记录，Android 10+ 不需要 WRITE_EXTERNAL_STORAGE。
     *
     * ## 参数
     *   @param asset 只接受 **assets/ui/ 下的文件名**（带 `/` 或 `..` 一律拒绝）——
     *                这是给前端用的窄口子，不给它任意路径读文件的能力。
     */
    @JavascriptInterface
    fun saveAssetImage(asset: String): String {
        val name = asset.trim()
        if (name.isEmpty() || name.contains('/') || name.contains("..")) {
            return "{\"ok\":false,\"msg\":\"文件名不合法\"}"
        }
        return try {
            val bytes = act.assets.open("ui/$name").use { it.readBytes() }
            val bmp = android.graphics.BitmapFactory
                .decodeByteArray(bytes, 0, bytes.size)
                ?: return "{\"ok\":false,\"msg\":\"这张图读不出来\"}"
            val outName = "byd_douyin_" + System.currentTimeMillis() + ".png"
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, outName)
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BYD控车")
                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val cr = act.contentResolver
            val uri = cr.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return "{\"ok\":false,\"msg\":\"相册写入被系统拒绝\"}"
            cr.openOutputStream(uri)?.use { s ->
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, s)
            } ?: return "{\"ok\":false,\"msg\":\"相册写入失败\"}"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                values.clear()
                values.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                cr.update(uri, values, null, null)
            }
            nativeLog("相册：已保存抖音名片（$outName）")
            JSONObject().put("ok", true).put("msg", "已保存到相册（Pictures/BYD控车）").toString()
        } catch (t: Throwable) {
            nativeLog("相册：保存抖音名片失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            JSONObject().put("ok", false)
                .put("msg", "保存失败（" + (t.message ?: t.javaClass.simpleName) + "）").toString()
        }
    }

    /**
     * ★★★ 3.20.32（用户 2026-10-27）：「自学习 首页启动获取到三次连续 0x02 失败后以后强制走云端。
     *   熄火也一样」—— 只记**首页按钮走蓝牙那条腿**的真实结果，云端成败不参与学习。
     *   启动（0x02）与熄火（0x09）各自独立计数，判定与落盘都在 [BleRuntime]。
     */
    private fun noteBlePowerLearn(action: String, ok: Boolean) {
        try {
            when (action) {
                "start" -> BleRuntime.noteBleStartResult(act, ok)
                "off" -> BleRuntime.noteBleOffResult(act, ok)
            }
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:389", swE) }
    }

    /** Unix 秒 → HH:mm（预约台账的时间显示） */
    private fun fmtClock(sec: Long): String = try {
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(sec * 1000))
    } catch (_: Throwable) { "--" }

    // ─────────────────────── 车辆图片（长按换图）───────────────────────

    /** 图片选择请求码 */
    private val REQ_PICK_IMAGE = 0x9E21
    private var imgLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var imgResult: String? = null

    /** ★ 3.20.67：图标图选择请求码（与车图选择互斥） */
    private val REQ_PICK_ICON = 0x9E23
    private var iconLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var iconPicked: Boolean = false

    /** ★ 3.20.82：是否正有系统选择器（选图/选音效/选图标）在前台。
     *   选这些时系统会拉起一个**独立的** chooser activity → 触发 MainActivity.onUserLeaveHint；
     *   若「隐藏最近任务卡片」开着，onUserLeaveHint 会触发 setRecentsHidden(true)，
     *   选择器打开期间本标志挡住该动作，避免把选文件途中打断。
     *   ⇒ 选择器打开期间用本标志挡住 hide-recents 的移除动作（见 MainActivity.onUserLeaveHint / onBackPressed）。 */
    @Volatile var pickerActive: Boolean = false
    fun isPicking(): Boolean = pickerActive

    /** ★ 3.20.82：选择器结果落地（拷文件）的线程池，避免在主线程做 I/O 造成 ANR。 */
    private val pickBg: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "picker-bg").apply { isDaemon = true }
        }

    /**
     * 启动系统图片选择器 → 按「显示所需」重编码 → 返回 data URL。
     *
     * ★ 3.14.19 新增（修「长按车图没弹出选图窗口」）：
     *   此前原生**没有**这个方法，WebView 也没实现 onShowFileChooser，
     *   而 JS 又用 typeof call('pickImage')==='function' 误判 ⇒ 两条路全哑。
     * ⚠ 本方法跑在 JavaBridge 线程，用 latch 阻塞等结果，不会卡 UI 线程。
     *   返回：data URL；用户取消 / 失败 → 空串。
     *
     * ★★★ 3.14.198（用户 2026-10-09：「自定义背景图后你会把他的图片压缩的很虚。
     *   咱能不能就说不压缩？人家上传的什么清晰度，我们就用什么清晰度」）：
     *   **本方法的尺寸口径整体重定 —— 旧值 400×280 / JPEG 78% 就是"糊"的元凶。**
     *   400×280 是 3.14.19 给「右上角 150×110 小图」定的；3.14.21 已把用途改成
     *   「**铺满整张 hero 卡片**」，**原生这一步却没跟着改** —— 4000×3000 的照片被砍到
     *   400×267（面积缩 112 倍），前端再放大到 1280 也是糊的。
     */
    @JavascriptInterface
    fun pickImage(tag: String): String {
        nativeLog("打开图片选择器（$tag）")   // tag 保留：区分未来不同用途的出图入口
        pickerActive = true
        val latch = java.util.concurrent.CountDownLatch(1)
        imgResult = null
        imgLatch = latch
        ui.post {
            try {
                val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                act.startActivityForResult(Intent.createChooser(pick, "选择车辆图片"), REQ_PICK_IMAGE)
            } catch (_: Throwable) {
                // ★ 3.20.82：拉起失败必须复位，否则 pickerActive 永久卡 true，
                //   「隐藏最近任务卡片」从此不生效（直到进程重启）。
                pickerActive = false
                imgResult = ""
                latch.countDown()
            }
        }
        val ok = try {
            latch.await(120, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Throwable) { false }
        imgLatch = null
        val r = if (ok) (imgResult ?: "") else ""
        imgResult = null
        return r
    }

    /** MainActivity.onActivityResult 转发到这里；true = 已消费 */
    fun onActivityResult(req: Int, res: Int, data: Intent?): Boolean {
        when (req) {
            REQ_PICK_IMAGE -> {
                imgResult = try {
                    val uri = data?.data
                    if (res == Activity.RESULT_OK && uri != null) readImageDataUrl(uri) else ""
                } catch (_: Throwable) { "" }
                imgLatch?.countDown()
                pickerActive = false
                return true
            }
            REQ_PICK_SOUND -> {
                val uri = data?.data
                if (res == Activity.RESULT_OK && uri != null) {
                    val actKey = sndPendAct
                    // ★ 3.20.82：拷贝可能较大，移到后台线程，避免阻塞主线程 ANR；
                    //   拷完再放开 latch，pickSound 的同步等待才能拿到文件名。
                    pickBg.execute {
                        val name = try { copySound(uri, actKey) } catch (_: Throwable) { "" }
                        sndResult = name
                        sndLatch?.countDown()
                    }
                } else {
                    sndResult = ""
                    sndLatch?.countDown()
                }
                pickerActive = false
                return true
            }
            REQ_PICK_ICON -> {
                iconPicked = try {
                    val uri = data?.data
                    if (res == Activity.RESULT_OK && uri != null)
                        com.qinl.car.pub.IconSwitcher.saveCustom(act, uri) else false
                } catch (_: Throwable) { false }
                iconLatch?.countDown()
                pickerActive = false
                return true
            }
            else -> return false
        }
    }

    /** 把选中的音频拷到私有目录（新覆盖旧），返回原文件名（展示用）；失败 → 空串
     *  ★ 3.20.1：按按钮维度分别落盘（[act] 见 [customSoundWriteFile]）。 */
    private fun copySound(uri: android.net.Uri, actKey: String): String = try {
        val name = try {
            act.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
            }
        } catch (_: Throwable) { null } ?: "custom_sound"
        val dst = customSoundWriteFile(actKey)
        act.contentResolver.openInputStream(uri)?.use { ins ->
            dst.outputStream().use { outs -> ins.copyTo(outs) }
        }
        if (dst.length() > 0L) name else ""
    } catch (_: Throwable) { "" }

    /**
     * ★★★ 3.14.198：背景图的最长边目标（**只在超过它时才缩**）。
     *
     *   2560 是怎么定的：卡片在 2x DPR 屏上最多用到 ~1500px 宽，
     *   2560 已**远超显示所需** ⇒ 再高的分辨率在屏幕上看不出差别，
     *   只是白白占满 localStorage 配额。
     */
    private val IMG_MAX_EDGE = 2560

    /**
     * ★★★ 3.14.198：单张图的**字节预算**。
     *
     *   前端把它存进 WebView 的 localStorage（配额约 5MB，且**两张主题图共享**），
     *   超了会直接抛 QuotaExceededError ⇒ 用户看到"存储空间不足"，那比糊更糟。
     *   ⇒ 编出来超预算就**逐档降**（见 [readImageDataUrl] 的三档 plan）。
     */
    private val IMG_BUDGET_BYTES = 1_600_000

    /**
     * Uri → 按「能保多清楚就保多清楚」重编码 → data URL。
     *
     * 与前一代（400×280 / 78%）的差别，逐条都是为"不再发虚"：
     *   · 长边目标 **2560**（不是 400），JPEG **quality 95**（不是 78）；
     *   · **原图比目标小 ⇒ 绝不放大**（尺寸上限 1x）；
     *   · 用 `inSampleSize` **先降采样再解码** —— 旧写法直接 `decodeStream` 一张
     *     4000×3000 要一次性吃 **48MB**（12M 像素 × 4B），低端机上真会 OOM；
     *   · **自适应预算**：2560/95 → 2048/88 → 1600/85，第一档落进预算就用它。
     */
    private fun readImageDataUrl(uri: Uri): String {
        return try {
            // ① 只读尺寸，不分配像素内存
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            act.contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, bounds)
            }
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return ""

            var out = ""
            for ((maxEdge, q) in listOf(IMG_MAX_EDGE to 95, 2048 to 88, 1600 to 85)) {
                val bmp = decodeScaled(uri, srcW, srcH, maxEdge) ?: continue
                val bo = java.io.ByteArrayOutputStream()
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, bo)
                bmp.recycle()
                val bytes = bo.toByteArray()
                out = "data:image/jpeg;base64," +
                    android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                nativeLog("背景图：${srcW}×${srcH} → ${maxEdge}档/q$q → ${bytes.size / 1024}KB")
                if (bytes.size <= IMG_BUDGET_BYTES) break   // 落进预算，就用这一档
            }
            out
        } catch (t: Throwable) {
            nativeLog("读图失败：" + (t.message ?: t.javaClass.simpleName))
            ""
        }
    }

    /**
     * ★★★ 3.14.198：按最长边 [maxEdge] 解码 —— **先用 `inSampleSize` 降到最近的一档，再精确缩放**。
     *
     *   为什么不直接 `decodeStream` 出全图再 `createScaledBitmap`：
     *   4000×3000 全解码 = 48MB，那是"低端机打开选图就闪退"级别的开销。
     *   `inSampleSize` 在**解码阶段**就按 2 的幂降采样，内存直接降到 1/4、1/16…
     *
     *   ⚠ 循环条件用**严格大于**（`longest / sample > maxEdge`）而不是 `>=`：
     *     图正好等于 maxEdge（如 2560）时不该再降一半。
     *     效果：4000×3000 的照片落到 sample=2（**解出 2000×1500，12MB**），
     *     而不是因为"4000/2=2000 已小于 2560"就停在 sample=1 去解满血的 48MB。
     */
    private fun decodeScaled(uri: Uri, srcW: Int, srcH: Int, maxEdge: Int): android.graphics.Bitmap? {
        val longest = maxOf(srcW, srcH)
        var sample = 1
        while (longest / sample > maxEdge) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = act.contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        val l = maxOf(bmp.width, bmp.height)
        // 小图不放大；大图精确缩到目标（这一步时内存已经很小了）
        if (l <= maxEdge) return bmp
        val s = maxEdge.toFloat() / l
        val w = maxOf(1, (bmp.width * s).toInt())
        val h = maxOf(1, (bmp.height * s).toInt())
        val out = android.graphics.Bitmap.createScaledBitmap(bmp, w, h, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    // ───────────────────────── 应用信息 ─────────────────────────


    @JavascriptInterface
    fun version(): String {
        // ★ 2026-09-26：@JavascriptInterface 方法跑在 WebView 的 JavaBridge 线程，
        //   抛出的异常**没人接、直接崩掉整个进程** —— 而 version() 是 JS 启动必调的。
        //   所有桥方法一律「自己兜住 + 返回安全值」。
        return try {
            val pi = act.packageManager.getPackageInfo(act.packageName, 0)
            JSONObject().apply {
                put("name", pi.versionName ?: "未知")
                put("code", if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong())
            }.toString()
        } catch (_: Throwable) {
            JSONObject().apply {
                put("name", "未知")
                put("code", 0L)
            }.toString()
        }
    }

    /**
     * ★★★ 3.15.14（用户 2026-10-09）：「账户登录按钮旁边添加一个退出账户 ——
     *   退出账户只清除账户凭据，不清楚蓝牙钥匙数据。」
     *
     * 「账户凭据」= 比亚迪账号 / 密码 / 账号级记忆（identifierType2 档 + 品牌覆盖）/ 云会话。
     *
     * 「蓝牙钥匙数据」= **一个字节都不动**：
     *   · DK 钥匙：`BLE_DK_*` / `BLE_KA_KEY`
     *   · 车机 MAC：`BLE_TARGET_MAC`
     *   · 老钥匙：`BLE_WATCH_USER_ID` / `BLE_WATCH_PHONE(_CANDS)` / `BLE_WATCH_PWD` / `BLE_AUTH_PROTO`
     * ⇒ 退出后**蓝牙控车照常可用** —— 这正是本按钮与「清蓝牙钥匙」的区别所在。
     *   下次登录新账号时，`saveConfig` 的自动准备会重新挖号并覆盖这些值，不会串号。
     */
    @JavascriptInterface
    fun logoutAccount(): String {
        return try {
            CredentialManager.put(CredentialManager.BYD_USERNAME, "")
            CredentialManager.put(CredentialManager.BYD_PASSWORD, "")
            // ★★★ 2026-10-11（用户规格）：退出登录 ⇒ 清「四步全绿」标记
            //   （按钮回到「保存账户并测试」，下次登录必须重新走完四步）
            CredentialManager.put(CredentialManager.LOGIN_READY, "")
            // 账号级记忆：identifierType2 档 + 品牌覆盖（BrandOverride.reset 在里边）
            com.qinl.car.pub.byd.BydCloud.resetAccountScopedState()
            // 云会话 + 车牌 / 车型缓存（clearSession 自带，见其注释）
            BydLocal.clearSession()
            // ★★★ 2026-12-07：退出登录同样要清车型图（全局 KV，clearSession 不碰它），
            //   否则下次以别的账号登录、在抽到新图之前 widget 仍显示上一账号的车。
            try { com.qinl.car.pub.CarImageStore.clear() } catch (swE: Throwable) { AppLog.swallow("web.bridge:667", swE) }
            try { com.qinl.car.pub.widget.CarWidgetProvider.clearCarImageCache(act.applicationContext) } catch (swE: Throwable) { AppLog.swallow("web.bridge:668", swE) }
            AppLog.add("退出账户：已清除账号凭据 + 断开网络（蓝牙钥匙/车型图数据保持不动）")
            try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:669", swE) }
            JSONObject().put("ok", true).put("msg", "已退出账户（蓝牙钥匙已保留）").toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false)
                .put("msg", "退出失败：" + (t.message ?: t.javaClass.simpleName)).toString()
        }
    }

    /** 系统是否深色（跟随系统时用） */
    @JavascriptInterface
    fun sysDark(): String {
        val night = (act.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        return jbool(night)
    }

    /**
     * ★★★ 客户需求（2026-10-29）：首页警示条的数据源。
     *
     * 为什么要有这个"主动拉"的接口而不是只靠 push：[push] 只对**活着的** WebView 有效，
     * 报警多发生在后台（人走了、锁车失败），那时主界面不在、推送直接丢。
     * 页面加载 / 回前台时调一次本方法，就能把"当前还没解除的报警"补显示出来。
     */
    @JavascriptInterface
    fun alarmState(): String = try {
        com.qinl.car.pub.AlarmCenter.currentJson()
    } catch (_: Throwable) {
        "{\"on\":false}"
    }

    /** 用户在首页警示条上点「知道了」→ 解除报警（同时撤掉通知栏那条）。 */
    @JavascriptInterface
    fun alarmAck(): String {
        try {
            com.qinl.car.pub.AlarmCenter.clear(act)
        } catch (_: Throwable) {
        }
        return alarmState()
    }


    /**
     * ★★★ 3.20.62（用户「加入口袋遮挡自动调节信号值功能」）：口袋遮挡实时态。
     *
     * 设置页那一行要**实时**反映「现在在不在兜里、阈值被下移了几 dB」——
     * btState 只在轮询/切页时下发，状态翻转（塞进兜/掏出）需要单独取一次。
     * 拿不到传感器就如实返回 avail=0（前端显示"本机无传感器"），绝不假装在工作。
     */
    @JavascriptInterface
    fun pocketState(): String = try {
        /* ★ 3.20.94：不可用时每 15 秒重探一次 —— 用户去系统里把「传感器已关闭」打开、
           或插上耳机/换机之后，不用重启 App 就能自己恢复。可用时不重探（不白注册）。 */
        if (!com.qinl.car.pub.PocketSense.isAvailable()) {
            val now = System.currentTimeMillis()
            if (now - pocketReprobeAt > 15_000L) {
                pocketReprobeAt = now
                try { com.qinl.car.pub.PocketSense.refresh(act) } catch (swE: Throwable) { AppLog.swallow("web.bridge:724", swE) }
            }
        }
        JSONObject()
            .put("ok", true)
            .put("avail", if (com.qinl.car.pub.PocketSense.isAvailable()) 1 else 0)
            .put("on", if (com.qinl.car.pub.PocketSense.inPocket) 1 else 0)
            .put("offset", com.qinl.car.pub.PocketSense.offsetDb())
            .put("learn", com.qinl.car.pub.PocketSense.learnDb())
            .put("state", com.qinl.car.pub.PocketSense.stateLabel())
            // ★ 3.20.94：把传感器探测的原始事实一起给前端，界面不再只会说"没有传感器"
            .put("probe", com.qinl.car.pub.PocketSense.probeJson())
            .put(
                "flipAgo",
                if (com.qinl.car.pub.PocketSense.lastFlipAt <= 0L) -1L
                else System.currentTimeMillis() - com.qinl.car.pub.PocketSense.lastFlipAt
            )
            .toString()
    } catch (t: Throwable) {
        JSONObject().put("ok", false).put("why", t.message ?: t.javaClass.simpleName).toString()
    }

    /**
     * ★★★ 3.20.94（用户 2026-11-04「我查询不到之前的里程数据」）：
     *
     * 行程 / 每日里程原来只存在 WebView 的 localStorage 里。清了 WebView 数据、
     * 换了 WebView 内核、或者系统回收存储配额，历史就**整批消失且无法追回**。
     * 这里给一份原生 SharedPreferences 备份：前端每次写盘后推一份过来，启动时读回。
     *
     * 为什么不用 CredentialManager（加密存储）：行程不是凭据，用不着 Keystore；
     * 加密存储每次读写都要过 KeyStore，频繁写会有明显延迟。
     */
    private fun tripPrefs() =
        act.applicationContext.getSharedPreferences("qinl_trip_store", android.content.Context.MODE_PRIVATE)

    @JavascriptInterface
    fun tripStore(): String = try {
        tripPrefs().getString("blob", "{}") ?: "{}"
    } catch (_: Throwable) {
        "{}"
    }

    @JavascriptInterface
    fun tripStorePut(blob: String?) {
        try {
            if (blob != null && blob.length in 2..512_000) {
                tripPrefs().edit().putString("blob", blob).apply()
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.20.61（用户 2026-10-29 23:1x）：「**WiFi 用选择连接过的 WiFi**」。
     *
     * 给「到家自动停后台」提供一份可点的名单，取代手打 SSID。
     * 三个来源，按可信度从高到低：
     *   ① **当前正连着的**那条（ConnectivityManager.transportInfo）—— 一定准，界面打「当前」；
     *   ② 系统里**保存过的**（WifiManager.configuredNetworks）—— API 29+ 对普通 App 基本返回空
     *      （要 NETWORK_SETTINGS 特权），但部分 ROM / 车机仍会给，能给就用 —— 这才是"连接过的"；
     *   ③ **周边扫描**（WifiManager.scanResults）—— 需要「精确定位」+ 系统定位开着。
     *
     * ⇒ 三条都拿不到就**不编名单**：ok=false + why，前端只给手动输入兜底。
     *    宁可让他手打一次，也不列一堆他没连过的名字让他误选。
     */
    @JavascriptInterface
    fun wifiCandidates(): String {
        val out = JSONObject()
        val arr = JSONArray()
        val seen = LinkedHashSet<String>()
        fun add(ssid: String?, src: String) {
            val s = (ssid ?: "").removeSurrounding("\"").trim()
            if (s.isEmpty() || s == "<unknown ssid>" || !seen.add(s)) return
            arr.put(JSONObject().put("s", s).put("src", src))
        }
        var cur = ""
        // ① 当前连接 —— ★★★ 3.20.72：和判定走**同一个** wifiLink()，不再各写一套。
        //   原来这里也用 activeNetwork，WiFi 没外网时同样读不到，"当前连接"这条直接消失，
        //   用户只能去"已保存/周边"里找，而 Android 10+ 第三方 App 拿不到 configuredNetworks
        //   ⇒ 列表经常是空的 ⇒ 看起来就是"WiFi 限制功能没法用"。
        var curUnknown = false
        try {
            val link = BleRuntime.wifiLink(act)
            if (link != null) {
                if (link.ssid.isNotEmpty()) {
                    cur = link.ssid
                    add(link.ssid, "当前连接")
                } else {
                    curUnknown = true
                }
            }
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:815", swE) }
        val wm = try {
            act.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE)
                as? android.net.wifi.WifiManager
        } catch (_: Throwable) { null }
        // ② 保存过的
        var savedN = 0
        try {
            @Suppress("DEPRECATION")
            val conf = wm?.configuredNetworks ?: emptyList()
            for (c in conf) {
                val s = (c.SSID ?: "").removeSurrounding("\"")
                if (s.isNotEmpty()) { add(s, "已保存"); savedN++ }
            }
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:829", swE) }
        // ③ 周边扫描
        var scanN = 0
        try {
            @Suppress("DEPRECATION")
            val rs = wm?.scanResults ?: emptyList()
            for (r in rs) {
                val s = (r.SSID ?: "").removeSurrounding("\"")
                if (s.isNotEmpty()) { add(s, "周边"); scanN++ }
            }
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:839", swE) }
        val n = arr.length()
        out.put("ok", n > 0)
        out.put("cur", cur)
        // ★ 3.20.63：把当前 WiFi 的信号值一起带出去 —— 弹层里能直接看到「这个 SSID 才 -78，
        //   选它也不会停扫」，省得用户选完回设置页发现灰字写着"信号弱"。
        try {
            val link = BleRuntime.wifiLink(act)
            out.put("rssi", link?.rssi ?: -127)
            out.put("thr", BleRuntime.bgWifiRssi(act))
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:849", swE) }
        out.put("list", arr)
        if (n == 0) {
            out.put("why", if (curUnknown)
                "已连 WiFi，但系统不给 WiFi 名 —— " + BleRuntime.wifiNameHint()
            else "系统没给出 WiFi 名单（" + BleRuntime.wifiNameHint() + "；或当前没连 WiFi）")
        }
        if (curUnknown) out.put("curUnknown", 1)
        AppLog.add("WiFi 名单：当前=${cur.ifEmpty { "-" }} 保存=$savedN 扫描=$scanN → 共 $n 条")
        return out.toString()
    }

    /**
     * ★★★ 3.21.37（用户 2026-11-06）：「更新日志做成服务器实时更新的，不内置固定死，
     * 每次打开 APP 拉一下。如果服务器不可用，就显示服务器故障，暂时不可用。」
     *
     * 返回两份文档的**缓存状态 + 正文**（同步读本地文件，不联网、不阻塞）：
     *   { changelog:{state,at,err,bytes,body}, qa:{...} }
     *   state = ok     拉到过，且最近一次也成功
     *         = stale  有内容，但最近一次没拉到（前端显示内容 + 一行「服务器暂时连不上」）
     *         = fail   什么都没有（首次安装 / 清过数据）→ 前端整块显示「服务器故障，暂时不可用」
     *         = empty  还没开始拉
     * 真正的网络请求在 [com.qinl.car.pub.DocsStore.refreshAll]（App 启动 / 6 点 / 19 点 / 用户重试）。
     */
    @JavascriptInterface
    fun docs(): String = try {
        com.qinl.car.pub.DocsStore.json(act)
    } catch (t: Throwable) {
        JSONObject().put("error", t.message ?: "docs failed").toString()
    }

    /** 前端那颗「重试」：触发一次后台拉取，立刻返回；结果要等下一次 docs() 才看得到。 */
    @JavascriptInterface
    fun refreshDocs(): String {
        try { com.qinl.car.pub.DocsStore.refreshAll(act, "界面重试") } catch (swE: Throwable) { AppLog.swallow("web.bridge:883", swE) }
        return "ok"
    }

    /**
     * ★★★ 3.20.63（用户 2026-10-29 23:42「Wifi启停加入信号值判定」）：
     * 后台停扫的**实时状态**，给设置页那行灰字用（3 秒一刷，只在页面可见时调）。
     *
     * 返回：
     *  · `wifi`  1 = 已连 WiFi 且读得到 SSID
     *  · `ssid` / `rssi`（-127 = 系统没给信号值）/ `known`（信号值是否可读）
     *  · `thr` 进入门槛 / `exit` 退出门槛（thr − 5，迟滞）
     *  · `on`   WiFi 这一条现在是否在停扫（= 判定的最终结论）
     *  · `geofence` 围栏这一条是否在抑制（短路链第 2 级，2026-12-07 补回）
     *  · `sched` 定时停扫是否生效 / `paused` 后台是否总暂停（含用户总开关）
     *  · `verdict` 判定理由（原生算好的那句话，前端别自己再拼一套，免得两处口径打架）
     *  · `cfg` 名单原始串
     */
    @JavascriptInterface
    fun bgStopStat(): String = try {
        val link = try { BleRuntime.wifiLink(act) } catch (_: Throwable) { null }
        val wifiOn = BleRuntime.wifiPauseActive(act)
        // ★★★ 3.24.65（用户 2026-11-20）：不限名字模式判的是**全局门槛**，跟命中哪条场景无关。
        //   原来这里先算 hitThr（只要当前 SSID 撞上某条场景就取那条场景的门槛），
        //   于是 any 模式下界面显示「门槛 -50（场景的）」、判定却用 -80（全局）—— 两个数打架。
        val anyMode = BleRuntime.bgWifiAny(act)
        // ★★★ 3.20.68：门槛改成**当前命中的那条场景**自己的门槛（多场景之后它才代表真相）。
        //   没有命中任何场景时退回全局 `bgstop.wifiRssi`，界面上的数字不会突然变空。
        val hitThr = try {
            val ss = link?.ssid ?: ""
            /* ★ 3.26.108：与判定层同一个匹配入口。原来这里自己写裸 endsWith，
               和 ssidMatch（精确 + 频段后缀）口径不一致时，界面显示的门槛
               并不是真正在判的那个数。 */
            if (anyMode || ss.isEmpty()) null
            else com.qinl.car.pub.wui.BleRuntime.wifiSceneHit(act, ss)?.rssi
        } catch (_: Throwable) {
            null
        }
        val thr = if (anyMode) BleRuntime.bgWifiRssi(act) else (hitThr ?: BleRuntime.bgWifiRssi(act))
        // 顺序要紧：wifiPauseActive 内部会刷新 wifiVerdict，取 verdict 必须在它之后
        val out = JSONObject()
        out.put("wifi", if (link != null) 1 else 0)
        out.put("ssid", link?.ssid ?: "")
        // ★ 3.20.72：连着 WiFi 但系统不给名字（没给精确定位 / 定位服务关着）—— 前端要能分开显示，
        //   不能再写"未连 WiFi"糊过去（用户会以为 WiFi 限制功能坏了）。
        out.put("ssidKnown", if (!link?.ssid.isNullOrEmpty()) 1 else 0)
        out.put("rssi", link?.rssi ?: -127)
        out.put("known", if (link?.rssiKnown == true) 1 else 0)
        out.put("thr", thr)
        out.put("exit", thr - BleRuntime.BG_WIFI_RSSI_HYST)
        out.put("on", if (wifiOn) 1 else 0)
        out.put("sched", if (BleRuntime.schedPauseActive(act)) 1 else 0)
        /* ★★★ 2026-12-07 补回 141 升级遗漏：停采原因评估里缺围栏这一路。
           WiFi/定时/充电各有独立标志给前端，围栏只有总 paused（含围栏）却无单独位，
           前端无法区分"是围栏停的还是 WiFi 停的"。补 geofence 标志，口径与
           AutoPause.stopReasonCode 的 geofence 码一致（短路链第 2 级）。 */
        out.put("geofence", if (com.qinl.car.pub.GeoFence.suppresses(act)) 1 else 0)
        // ★ 3.21.15：第三条停采条件（充电）—— 前端「现在」那行据此显示"手机充电中"
        out.put("charge", if (BleRuntime.chargePauseActive(act)) 1 else 0)
        out.put("chargeOn", if (BleRuntime.chargePauseOn(act)) 1 else 0)
        out.put("charging", if (BleRuntime.isCharging(act)) 1 else 0)
        out.put("paused", if (BleRuntime.bgPaused(act)) 1 else 0)
        /* ★★★ 3.21.52（用户 2026-11-07）：「手动优先级永远最高」—— 把「用户手动关」
           单独给前端。`paused` 是"采集现在有没有在跑"（含自动休眠），`userOff` 是
           "用户亲手按了停止"。两者必须分开：定时时段内 paused=1 但 userOff=0，
           界面要能说清"是被定时停的，不是您关的"，否则用户会以为自己的开关被改了。 */
        out.put("userOff", if (BleRuntime.userPauseOn(act)) 1 else 0)
        out.put("verdict", BleRuntime.wifiVerdict)
        out.put("cfg", BleRuntime.bgWifiSsids(act))
        // ★ 3.23.97：当前是不是「不限 WiFi 名」模式 —— 前端要据此把「未连 WiFi / 读不到名字」的文案换掉
        out.put("any", if (anyMode) 1 else 0)
        // ★ 3.20.68：贴边（复核不退避）也给前端，诊断页/设置页能看到"为什么这次没退避"
        out.put("near", if (BleRuntime.wifiNearEdge) 1 else 0)
        out.toString()
    } catch (t: Throwable) {
        JSONObject().put("error", t.message ?: "stat failed").toString()
    }

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：「WiFi 和定时 功能 做成一个按钮…这个里面可以设置多场景」。
     *
     * 一次把 WiFi 场景表 + 定时场景表 + 当前实时判定一起给前端：
     *   `{ wifi:[{ssid,rssi,on,usable}], times:[{start,end,on,usable}], max, defRssi, stat:{…} }`
     *
     * ⚠ 每次打开设置子页都现读（不缓存）：场景是真值，前端不该留一份可能过期的副本。
     */
    @JavascriptInterface
    fun bgScenes(): String = try {
        val out = JSONObject()
        out.put("wifi", com.qinl.car.pub.BgScene.wifiJson(act))
        out.put("times", com.qinl.car.pub.BgScene.timesJson(act))
        out.put("max", com.qinl.car.pub.BgScene.MAX_SCENES)
        out.put("defRssi", com.qinl.car.pub.BgScene.DEF_RSSI)
        try {
            out.put("stat", JSONObject(bgStopStat()))
        } catch (_: Throwable) {
        }
        out.toString()
    } catch (t: Throwable) {
        JSONObject().put("error", t.message ?: "scenes failed").toString()
    }

    /**
     * 保存多场景（整表覆盖，不做增量 —— 前端就是整表提交，增量只会引入"删了哪条"的对账问题）。
     *
     * 存完**立刻重判**，两件事都要做：
     *   ① `AutoPause.sync` —— 状态翻转时该停就停、该恢复就恢复；
     *   ② `scheduleWifiRecheck` —— 仍是"该停"的时候 sync 是空操作（状态没变），
     *      但门槛可能刚被改过（-70→-60），复核节奏要按新配置重排一颗，否则还按旧间隔跑。
     */
    @JavascriptInterface
    fun bgScenesSet(jsonStr: String): String = try {
        val o = JSONObject(jsonStr.ifBlank { "{}" })
        if (o.has("wifi")) {
            val arr = o.optJSONArray("wifi")
            val list = ArrayList<com.qinl.car.pub.BgScene.WifiScene>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    list.add(
                        com.qinl.car.pub.BgScene.WifiScene(
                            e.optString("ssid", "").trim(),
                            e.optInt("rssi", com.qinl.car.pub.BgScene.DEF_RSSI),
                            e.optBoolean("on", true),
                        )
                    )
                }
            }
            com.qinl.car.pub.BgScene.saveWifi(act, list)
        }
        if (o.has("times")) {
            val arr = o.optJSONArray("times")
            val list = ArrayList<com.qinl.car.pub.BgScene.TimeScene>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    /* ★ 3.24.41：days 由前端整表回传。**没这个字段**（老前端 / 外部脚本）
                       ⇒ 用「每天」，与升级前行为一致；显式空数组 = 这条不参与判定。 */
                    val days = if (e.has("days")) {
                        val d = e.optJSONArray("days")
                        if (d == null) emptyList() else (0 until d.length())
                            .map { d.optInt(it, 0) }.filter { it in 1..7 }.distinct().sorted()
                    } else com.qinl.car.pub.BgScene.DEFAULT_DAYS
                    list.add(
                        com.qinl.car.pub.BgScene.TimeScene(
                            e.optString("start", "").trim(),
                            e.optString("end", "").trim(),
                            e.optBoolean("on", true),
                            days,
                        )
                    )
                }
            }
            com.qinl.car.pub.BgScene.saveTimes(act, list)
        }
        /* ★ 3.26.108：场景门槛是判定的直接输入 —— 改完不能还拿 3 秒缓存里的旧信号判一次，
           否则「改完门槛 → 界面结论没变」又要被当成"设置不起作用"。 */
        try { com.qinl.car.pub.wui.BleRuntime.invalidateWifiCache() } catch (swE: Throwable) { AppLog.swallow("web.bridge:1034", swE) }
        try { com.qinl.car.pub.AutoPause.sync(act, "改停扫场景") } catch (swE: Throwable) { AppLog.swallow("web.bridge:1035", swE) }
        try { com.qinl.car.pub.AutoPause.scheduleWifiRecheck(act) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1036", swE) }
        // 配置变了要进存档（清数据后能拿回来）
        try { confArchive() } catch (swE: Throwable) { AppLog.swallow("web.bridge:1038", swE) }
        bgScenes()
    } catch (t: Throwable) {
        JSONObject().put("ok", false).put("msg", "保存失败：" + (t.message ?: t.javaClass.simpleName)).toString()
    }

    /**
     * 调整状态栏/导航栏明暗，让系统栏和网页主题一致。
     *
     * ★★★ 3.26.79（群友方案1/3）：边到边之后**不再给系统栏刷底色**。
     *   原来这里把状态栏/导航栏刷成 #0E141C / #E8EDF4 —— 边到边下会变成两条硬色带，
     *   把网页的渐变和卡片切断。现在只做两件事：
     *     ① 图标明暗（深色主题浅图标 / 浅色主题深图标，含导航栏，原来漏了导航栏）；
     *     ② WebView 底色跟随网页明暗（深 #080C14 / 浅 #F0F3F8），
     *        这样页面切换/下拉回弹时露出来的不是一块死黑或死白。
     */
    @JavascriptInterface
    fun setBars(dark: String) {
        /* ★★★ 3.26.83（用户 2026-11-27「冷启动先黑后白」）：
           把**最终生效**的界面明暗落到 SharedPreferences —— 下次冷启动时 MainActivity
           在窗口显示之前就能拿到它，把窗口底色 / WebView 底色一次性设对；
           原来 onCreate 里只能看原生那套 5 色主题（ThemeManager），而界面主题是另一套
           （🌙 按钮的 浅色/深色/跟随系统），两者经常不一致 ⇒ 原生先铺深色，网页再刷白。 */
        try {
            act.getSharedPreferences("qinl_runtime", android.content.Context.MODE_PRIVATE)
                .edit().putString("web_theme", if (dark == "1") "dark" else "light").apply()
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:1064", swE) }
        ui.post {
            try {
                val win = act.window
                val isDark = dark == "1"
                @Suppress("DEPRECATION")
                win.statusBarColor = android.graphics.Color.TRANSPARENT
                @Suppress("DEPRECATION")
                win.navigationBarColor = android.graphics.Color.TRANSPARENT
                val c = androidx.core.view.WindowInsetsControllerCompat(win, win.decorView)
                c.isAppearanceLightStatusBars = !isDark
                c.isAppearanceLightNavigationBars = !isDark
                web.setBackgroundColor(if (isDark) 0xFF080C14.toInt() else 0xFFF0F3F8.toInt())
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:1077", swE) }
        }
    }

    // ───────────────────────── 配置 ─────────────────────────

    // ───────────────────── 每日签到（★ 3.26.133）─────────────────────

    /** 签到状态：自动开关 / 今天是否已签 / 最近结果 / 积分 / 是否有凭据。 */
    @JavascriptInterface
    fun signState(): String = try {
        com.qinl.car.pub.sign.SignInClient.snapshot(act).toString()
    } catch (_: Throwable) {
        "{}"
    }

    /** 每日自动签到开关（默认开）。 */
    @JavascriptInterface
    fun signSetAuto(v: String?): String {
        val on = (v ?: "").trim() == "1"
        try { com.qinl.car.pub.sign.SignInClient.setAuto(act, on) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1097", swE) }
        AppLog.add("[签到] 每日自动签到 → ${if (on) "开" else "关"}")
        return if (on) "1" else "0"
    }

    /** 立即签到；结果异步推 onSign。 */
    @JavascriptInterface
    fun signNow() {
        com.qinl.car.pub.sign.SignInClient.signNow(act) { r ->
            try { push("onSign", r.toString()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1106", swE) }
        }
    }

    @JavascriptInterface
    fun config(): String = try {
        JSONObject().apply {
            // ★★★ 2026-09-29 本地化：服务器四项（host/port/key/master）**整体移除** ——
            //   App 现在直连比亚迪云，不需要、也不存在中间那台机器。
            // 比亚迪账号 / 密码 / 控制 PIN / VIN：全部只存本机加密存储，不上传任何地方
            put("byd_user", CredentialManager.get(CredentialManager.BYD_USERNAME))
            put("byd_pass", CredentialManager.get(CredentialManager.BYD_PASSWORD))
            put("byd_pin", CredentialManager.get(CredentialManager.BYD_PIN))
            put("byd_vin", CredentialManager.get(CredentialManager.BYD_VIN))
            // ★ 3.20.51：后台自动停扫的两项配置（WiFi 名单 / 定时段），设置页回显用
            put("bg_wifi", BleRuntime.bgWifiSsids(act))
            put("bg_sched", BleRuntime.bgSchedOff(act))
            // ★ 3.23.97：不限 WiFi 名（只看是否连着 WiFi）—— 开了就不需要定位权限
            put("bg_wifi_any", if (BleRuntime.bgWifiAny(act)) "1" else "0")
            // ★ 3.20.63：停扫的信号门槛（读给设置页回显；**写入统一走 advSet("bgstop.wifiRssi")**，
            //   不在这里再开一个写入口，免得两处夹取口径不一样）。
            put("bg_wifi_rssi", BleRuntime.bgWifiRssi(act))
            // ★★★ 2026-10-11（用户规格）：**四步全绿才算"已登录"** —— 判据改用 loginFlow 写的
            //   LOGIN_READY（①登录 ②账户身份 ③VIN ④蓝牙钥匙），不再只看"有云会话"。
            put("cloud_on", if (CredentialManager.get(CredentialManager.LOGIN_READY) == "1") "1" else "0")
            // ★★★ 3.15.111：扫码会话状态（无账户登录时的备援主线）。
            //   前端据此：① 轮询定时器照起（扫码用户车况也要自动刷新）；
            //   ② 账户页「钥匙授权」卡显示「已授权」而不是干巴巴的「扫码即用」。
            // ★ 3.22.21：宽松版 → 严格版。宽松版（key 非空即 true）在会话已作废时
            //   仍显示「已授权」，而所有云端动作都失败 —— 这就是"界面说能用、实际不能用"的来源。
            put("watch_on", if (com.qinl.car.pub.cloud.CloudRoute.hasWatch()) "1" else "0")
            // ★ 3.22.21：把实际路由摆到状态里 —— account / watch / none。
            //   以后排查"为什么报未授权"，看一眼这个字段就知道两条通道各自的判定结果。
            put("cloud_route", com.qinl.car.pub.cloud.CloudRoute.label())
            // ★ 3.14.101：把**控车队列**的真实状态摆到界面上。
            //   以前队列排成什么样界面完全看不见 —— 用户只知道"慢"，不知道在等前面 5 条。
            put("queue_wait", CloudCmdQueue.waitingCount().toString())
            put("queue_busy", if (CloudCmdQueue.busy()) "1" else "0")
            // ★ 公版：日志接收地址（默认空 = 不上传）+ 最近一次上传结果
            // ★★★ 3.14.167：老钥匙手机号（uid11 首选来源）—— 云端不给 `shared_bt_phone` 时，用户可手填兜底。
            put("ble_phone", CredentialManager.get(CredentialManager.BLE_WATCH_PHONE))
            // ★★★ 2026-10-12（用户要求）：账户页「登录时获取蓝牙钥匙」勾选态（空 / 其它 = 勾选）。
            put("login_get_key", CredentialManager.get(CredentialManager.LOGIN_GET_BLE_KEY))
            put("log_host", LogUploader.logHost())
            put("log_port", LogUploader.logPort())
            put("log_note", LogUploader.lastNote())
        }.toString()
    } catch (_: Throwable) {
        // ★ JavaBridge 线程抛异常 = 进程崩溃。读配置失败时给空对象（界面显示为空，但不闪退）
        JSONObject().toString()
    }

    @JavascriptInterface
    fun saveConfig(jsonStr: String): String {
        return try {
            val o = JSONObject(jsonStr.ifBlank { "{}" })
            // ★★★ 3.26.157（工单 QL-20261207-006，用户拍板 2026-12-07）：显式清除入口。
            //   诉求：「保存的账户密码和控制码保存后无法去掉」。空提交保留原值是防误清定案
            //   （3.14.189 静默清 PIN 制造过 code=780），不能动；已登录的「清除凭据」又是
            //   连账号带会话一起退。所以真正的删除走这里的 clear 标记 —— 界面 ✕ 只删库里
            //   那一项（byd_pass / byd_pin），不动账号、不动会话，删完立即返回不走登录链。
            //   ⚠ 删 PIN 的后果要写在回话里：远程控车会提示未配置控制密码（云端 code=780）。
            if (o.has("clear")) {
                val what = o.optString("clear").trim()
                val msg = when (what) {
                    "byd_pass" -> {
                        CredentialManager.put(CredentialManager.BYD_PASSWORD, "")
                        AppLog.add("账户密码：用户主动删除已保存的登录密码（账号与会话保留）")
                        "账户密码已删除（下次登录需重新填写）"
                    }
                    "byd_pin" -> {
                        CredentialManager.put(CredentialManager.BYD_PIN, "")
                        AppLog.add("控制 PIN：用户主动删除已保存的控制密码（账号与会话保留）")
                        "控制 PIN 已删除（远程控车会提示未设置控制密码，需要时重新填写）"
                    }
                    else -> null
                }
                if (msg != null) {
                    return JSONObject().put("ok", true).put("msg", msg).toString()
                }
            }
            // ★★★ 3.14.189：本轮是否真的「换账号」（用户名变成了另一个）。
            //   下面 PIN 的写入据此判断"提交上来的是不是上一账号的旧值" —— 见那里的说明。
            var accountChanged = false
            // ★★★ 客户需求（2026-10-29「自定义输入的默认值」）：
            //   本次提交里**被留空而没写盘**的字段（详见下方 byd_user / byd_pass / byd_pin）。
            //   留空 ≠ 清空 —— 用户的意图几乎总是"这格我不想动"，而不可能想把自己
            //   正在用的账号密码抹成空串。收尾时把这份清单回给界面，让它明确说一句
            //   「留空的项保留原值」，而不是让用户以为"我清空了，应该已经没了"。
            val keptEmpty = ArrayList<String>()
            // ★★★ 2026-09-29 本地化：host / port / key / master 四项不再保存（服务器已移除）
            // ★ 3.20.51：后台自动停扫两项 —— 存完立刻校准一次（填了家里的 WiFi 且此刻连着
            //   就马上停；清空了就恢复），不用等下一次心跳/网络事件。
            if (o.has("bg_wifi")) {
                BleRuntime.setBgWifiSsids(act, o.optString("bg_wifi").trim())
                try { com.qinl.car.pub.AutoPause.sync(act, "改 WiFi 停扫名单") } catch (swE: Throwable) { AppLog.swallow("web.bridge:1201", swE) }
            }
            // ★ 3.23.97：「不限 WiFi 名」开关。切完立刻校准一次 ——
            //   打开时不管有没有场景都要停（只要连着 WiFi），关掉时按场景重新判。
            if (o.has("bg_wifi_any")) {
                BleRuntime.setBgWifiAny(act, o.optString("bg_wifi_any").trim() == "1")
                try { com.qinl.car.pub.AutoPause.sync(act, "改 WiFi 停扫判据") } catch (swE: Throwable) { AppLog.swallow("web.bridge:1207", swE) }
            }
            if (o.has("bg_sched")) {
                BleRuntime.setBgSchedOff(act, o.optString("bg_sched").trim())
                try { com.qinl.car.pub.AutoPause.sync(act, "改定时停扫时段") } catch (swE: Throwable) { AppLog.swallow("web.bridge:1211", swE) }
            }
            // ★★★ 2026-10-12（用户要求）：账户页「登录时获取蓝牙钥匙」勾选态 ——
            //   '1' = 勾选（默认，登录后自动取钥匙）；'0' = 取消（只登录账户，钥匙改走「扫码授权」）。
            if (o.has("get_key")) {
                CredentialManager.put(
                    CredentialManager.LOGIN_GET_BLE_KEY,
                    if (o.optString("get_key").trim() == "1") "1" else "0"
                )
            }
            // ★★★ 3.14.69：**只有真正换账号**才清「本账号走 identifierType=2」的记忆。
            //   不同账号的车主认证权限不同 —— 车主账号若被硬锁成 2 会直接卡死，
            //   所以换账号必须清；但改日志地址 / 改 PIN / 重填同一个账号都**不该**清
            //   （以前是在 BydLocal.clearSession() 里无条件清，导致每次保存配置都白撞一次 224）。
            //   判定只用用户名：它变了才叫换账号。
            if (o.has("byd_user")) {
                val newUser = o.optString("byd_user").trim()
                val oldUser = CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
                if (newUser.isNotEmpty() && newUser != oldUser) {
                    accountChanged = true
                    com.qinl.car.pub.byd.BydCloud.resetAccountScopedState()
                    // ★★★ 2026-10-11（用户规格）：换账号 ⇒ 旧的「四步全绿」标记作废
                    CredentialManager.put(CredentialManager.LOGIN_READY, "")
                    // ★★★ 2026-10-01（F2 修复）：换账号必须**连车况缓存一起清**。
                    //   原来只清了身份档记忆（identifierType）和会话，没动车况缓存 ——
                    //   而 status() 是"先回缓存、缓存新鲜就一次云都不打"，
                    //   于是界面在换号后继续显示**上一个账号的车**（车牌/电量/门锁），
                    //   新账号若取数失败还会无限期显示下去，且没有任何提示。
                    resetVehicleCache()
                    // ★★★ 2026-12-07：换账号同时作废车况新鲜度（vehAt/vehPlate/vehModel）。
                    //   原来只清 WebBridge 侧缓存、没清 BydLocal.vehAt ⇒ refreshVehicleInfo
                    //   因 TTL 未到直接 return，新账号短时间内连车型图都不重新抽，残留窗口被拉长。
                    com.qinl.car.pub.byd.BydLocal.clearSession()
                    // ★★★ 2026-10-01（用户：「登录后自动下发蓝牙钥匙」）：换账号 ⇒ 旧钥匙作废。
                    //   蓝牙 dk 是**账号+车辆**绑定的，留着旧账号的钥匙只会让新账号的蓝牙
                    //   一直连不上（而且看不出原因）。清掉之后由登录流程自动重新下发。
                    //
                    // ★★★ 3.14.78 收紧：只有「旧账号真的存在、且确实换成了另一个」才清。
                    //   原条件 `newUser.isNotEmpty() && newUser != oldUser` 在**第一次填账号**
                    //   （oldUser 为空）时也成立 —— 而那种情况下本机可能已经有一把**扫码来的、
                    //   属于这个账号的**好钥匙，会被白白删掉，删完还未必能立刻下回来。
                    //   首次填账号 = 新增，不是"换"，不该动钥匙。
                    if (oldUser.isNotEmpty()) {
                        clearBleKeyMaterial(clearMac = false)
                        // ★ 3.20.32：换账号 ⇒ 大概率换车 / 换人，「本车不支持蓝牙启动/熄火」的自学结论
                        //   必须作废重学（否则新车一上来就被上一辆车的判定钉在云端）。
                        BleRuntime.resetPowerLearn(act)
                        // ★ 3.14.159：账号是**手机号**，进日志前必须脱敏 —— 此前这里写的是明文
                        //   `$oldUser → $newUser`，换过账号的用户手机会随「上传日志」明文发到作者端。
                        //   AppLog.maskId() 就是干这个的（保留首尾、中间打星），别再直接拼。
                        AppLog.add("比亚迪账号变更（${AppLog.maskId(oldUser)} → ${AppLog.maskId(newUser)}）→ 已重置身份档记忆 + 清空车况缓存 + 作废本机蓝牙钥匙（下次取钥匙时自动重建）")
                    } else {
                        AppLog.add("首次填写比亚迪账号 → 已重置身份档记忆 + 清空车况缓存（本机现有蓝牙钥匙保留）")
                    }
                }
                if (newUser.isNotEmpty()) CredentialManager.put(CredentialManager.BYD_USERNAME, newUser)
                else keptEmpty.add("byd_user")   // 空提交保留原账号（清账号走「退出登录」那条路）
            }
            if (o.has("byd_pass")) {
                // ★★★ 客户需求（2026-10-29「自定义输入的默认值」）：
                //   **空提交 = 保留原值，绝不拿空串覆盖已存凭据。**
                //   原来这里无条件 put，用户手滑清空密码框点保存 ⇒ 库里就变成空串，
                //   而回读校验 check() 对空值直接跳过 ⇒ 界面照样提示"已保存"，
                //   之后所有云端控车才陆续失败（code=3 / code=780），用户完全看不出原因。
                //   判定与隔壁 ble_phone（见下方）保持一致：只有非空才写。
                val p = o.optString("byd_pass").trim()
                if (p.isNotEmpty()) CredentialManager.put(CredentialManager.BYD_PASSWORD, p)
                else keptEmpty.add("byPass")
            }
            // ★ 3.14.159：改过账号 / 密码 ⇒ 立刻解除登录熔断 —— 他很可能刚去官方 App 解锁或换了密码，
            //   应该马上给一次机会，不该让他再干等 30 分钟（见 noteLoginFailure 的说明）。
            // ★ 6-2（审查报告）：改「值真的变了」才触发 —— 原来 o.has() 只看键存在，
            //   账户页重复保存（只改勾选 / 重输同值）也会解熔断 + 清会话，
            //   3.14.159 防锁号闸被自家调用方绕开（下面的 clearSession 同口径，复用本标志）。
            val credReallyChanged = run {
                val su = if (o.has("byd_user")) o.optString("byd_user").trim() else ""
                val sp = if (o.has("byd_pass")) o.optString("byd_pass").trim() else ""
                (su.isNotEmpty() && su != CredentialManager.get(CredentialManager.BYD_USERNAME).trim()) ||
                    (sp.isNotEmpty() && sp != CredentialManager.get(CredentialManager.BYD_PASSWORD).trim())
            }
            if (credReallyChanged) clearLoginBlock()
            // ★★★ 3.15.13（交接文档 §5「必须做的第一件事」）：**保存账号/密码后自动准备蓝牙直连**。
            //   为什么必须自动：不自动挖号 ⇒ **授权账户**的自动走近解锁照样 code=40
            //   （实机 19:38:37 那次就是；19:38:43 手动挖到 empowerMobile 后立刻 21E2 code=1）。
            //   「手动能通」≠「真能用」—— 用户装完 App 走近车机，必须自己就能连上。
            //   性质：成功只落日志、失败不打扰用户、每次保存都会重试（force=true 跳过节流）。
            // ★★★ 2026-10-12（用户要求）：**只有勾选了「登录时获取蓝牙钥匙」才自动备料**；
            //   取消勾选的用户走扫码授权，这条自动链一个字节都不该动钥匙。
            val autoGetKey = CredentialManager.get(CredentialManager.LOGIN_GET_BLE_KEY, "").trim() != "0"
            if ((o.has("byd_user") || o.has("byd_pass")) && autoGetKey) {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { BydLoginKeyFetch.autoPrepareThrottled(force = true) }
                    } catch (swE: Throwable) { AppLog.swallow("web.bridge:1291", swE) }
                    try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1292", swE) }
                }
            }
            // ★★★ 3.14.189：**换账号这一轮，不认"跟库里存着的那条一模一样"的 PIN。**
            //
            //   防的是这么一个真实缺陷（跟"清数据"是两条不同的路）：
            //     用户在设置页**直接把账号从 A 改成 B**（没清数据）——
            //     前端加载时已把 A 的 PIN 回填进 `#cfPin`（app.js:1736），
            //     用户不动那一格就点保存 ⇒ 提交上去的是 **A 的密码**，会被存成 B 的密码，
            //     云端拿它验 B ⇒ `code=3 密码错误，您今天还有N次机会`。
            //     （前端 3.14.189 已加"账号一改就清空 PIN 框"；这里再兜一道，防旧前端 / 异常路径。）
            //
            //   ⚠ 判据用"与库里那条**全等**"：既拦得住预填旧值，又不会误杀
            //     "用户在新账号上恰好也用了同一个 PIN、并且真的重填了一遍"。
            //     万一误杀也只是一次 —— 清空后库里就没了，用户再保存一次即写入。
            if (o.has("byd_pin")) {
                val submittedPin = o.optString("byd_pin").trim()
                val storedPin = CredentialManager.get(CredentialManager.BYD_PIN).trim()
                if (accountChanged && submittedPin.isNotEmpty() && submittedPin == storedPin) {
                    CredentialManager.put(CredentialManager.BYD_PIN, "")
                    AppLog.add(
                        "比亚迪账号变更：提交的控制 PIN 与上一账号存着的一致（判定为界面预填的旧值）" +
                            " → 已清空，请重新填写当前账号的远程控制密码"
                    )
                } else {
                    // ★ 客户需求（2026-10-29）：空提交 = 保留库里那条 PIN，不写空串。
                    //   （空 PIN 的真实后果是云端 code=780「未配置控制密码」，见 app.js:3235 的事故记录。）
                    if (submittedPin.isNotEmpty()) CredentialManager.put(CredentialManager.BYD_PIN, submittedPin)
                    else keptEmpty.add("byd_pin")
                }
            }
            if (o.has("byd_vin")) {
                // ★★★ 2026-10-01（F2 修复）：换 VIN = 换成另一辆车，缓存更必须清。
                val newVin = o.optString("byd_vin").trim().uppercase()
                val oldVin = CredentialManager.get(CredentialManager.BYD_VIN).trim().uppercase()
                // ★★★ 3.14.78 收紧：只有「原来就有 VIN、且换成了另一辆」才算换车。
                //   首次填 VIN（oldVin 为空）不该动钥匙 —— 手机里那把钥匙本来就是这辆车的。
                if (oldVin.isNotEmpty() && newVin.isNotEmpty() && newVin != oldVin) {
                    resetVehicleCache()
                    // 换车 ⇒ 钥匙和车机 MAC 都属于上一辆车，一起作废，等登录后按新 VIN 重新下发
                    clearBleKeyMaterial(clearMac = true)
                    // ★ 3.20.32：换车 ⇒ 自学结论（本车认不认 0x02/0x09）一并作废，新车重新学
                    BleRuntime.resetPowerLearn(act)
                    AppLog.add("车辆 VIN 变更（${AppLog.maskId(oldVin)} → ${AppLog.maskId(newVin)}）→ 已清空上一辆车的车况缓存 + 作废旧蓝牙钥匙/车机 MAC（取钥匙后自动下发）")
                } else if (oldVin.isEmpty() && newVin.isNotEmpty()) {
                    resetVehicleCache()
                    AppLog.add("首次填写车辆 VIN → 已清空车况缓存（本机现有蓝牙钥匙保留）")
                }
                CredentialManager.put(CredentialManager.BYD_VIN, newVin)
            }
            // ★ 公版：日志接收地址（留空 = 不上传，只存本机）
            // ★★★ 3.14.167：**老钥匙手机号（手填兜底）** —— 写进 uid11 首选，立刻生效、不用重扫码。
            //   ⚠⚠ **绝不用空值/非法值清掉已存值**：用户手滑点一下「保存」就把好号抹掉 = 直接把能用的变不能用。
            //   只有"填了内容、且是规范 11 位手机号（1 开头全数字）"才写。
            if (o.has("ble_phone")) {
                val bp = o.optString("ble_phone").trim()
                if (bp.length == 11 && bp[0] == '1' && bp.all { it.isDigit() }) {
                    CredentialManager.put(CredentialManager.BLE_WATCH_PHONE, bp)
                    AppLog.add("蓝牙手机号已手填保存 = ${AppLog.maskId(bp)}（uid11 首选，立即生效）")
                } else if (bp.isEmpty()) {
                    AppLog.add("蓝牙手机号：留空保存 → 未改动本机已存号码")
                }
            }
            if (o.has("log_host")) CredentialManager.put(CredentialManager.LOG_HOST, o.optString("log_host").trim())
            if (o.has("log_port")) CredentialManager.put(CredentialManager.LOG_PORT, o.optString("log_port").trim())

            // ★★ 2026-09-26 加固①：**回读校验**。
            //   加密存储若不可用（Keystore 失效 → CredentialManager 进降级只读），
            //   put() 会静默丢弃，用户现象就是「我明明填了、还提示保存成功」，
            //   但服务器永远收不到。这里逐项回读，对不上就明说，不让用户猜。
            val bad = ArrayList<String>()
            fun check(jsKey: String, ck: String) {
                if (!o.has(jsKey)) return
                val want = o.optString(jsKey).trim()
                // VIN 存的是大写（界面可能小写输入），比较时忽略大小写
                if (want.isNotEmpty() && !CredentialManager.get(ck).trim().equals(want, true)) bad.add(jsKey)
            }
            check("byd_user", CredentialManager.BYD_USERNAME)
            check("byd_pass", CredentialManager.BYD_PASSWORD)
            check("byd_pin", CredentialManager.BYD_PIN)
            check("byd_vin", CredentialManager.BYD_VIN)
            if (bad.isNotEmpty()) {
                AppLog.add("⚠ 加密存储回读不一致：" + bad.joinToString(","))
                return JSONObject().put("ok", false)
                    .put("msg", "资料没能写进本机加密存储（" +
                        (if (CredentialManager.initError != null) "系统密钥库异常" else "未知原因") +
                        "），已拒绝保存以免明文落盘。请重启手机后重试；仍不行就备份好配置后重装 App。").toString()
            }
            // ★ 凭据改了 → 旧会话必须作废（否则会用改之前的令牌，界面显示"能用"其实是假象）
            // ★★★ 3.14.178：**只在比亚迪凭据真的变了时才清会话** —— 其它键（停扫名单等）
            //   与云会话无关，不该互相牵连，否则改一格设置就要重新登录一次。
            // ★ 6-2（审查报告）：has() 只看键存在违背本注释原意 → 改值比较
            //   （账号/密码见上面 credReallyChanged；PIN/VIN 此处同口径补齐）。
            val bydCredChanged = credReallyChanged || run {
                val sPin = if (o.has("byd_pin")) o.optString("byd_pin").trim() else ""
                val sVin = if (o.has("byd_vin")) o.optString("byd_vin").trim() else ""
                (sPin.isNotEmpty() && sPin != CredentialManager.get(CredentialManager.BYD_PIN).trim()) ||
                    (sVin.isNotEmpty() && sVin != CredentialManager.get(CredentialManager.BYD_VIN).trim())
            }
            if (bydCredChanged) { try { BydLocal.clearSession() } catch (swE: Throwable) { AppLog.swallow("web.bridge:1385", swE) } }
            val okJson = JSONObject().put("ok", true)
            // ★ 客户需求（2026-10-29）：留空的项明确回话，别让用户以为"清空=已删除"。
            if (keptEmpty.isNotEmpty()) {
                val cn = keptEmpty.joinToString("、") {
                    when (it) {
                        "byd_user" -> "比亚迪账号"
                        "byd_pass" -> "账户密码"
                        "byd_pin" -> "控制 PIN"
                        else -> it
                    }
                }
                AppLog.add("保存配置：$cn 留空 → 已保留本机原值（不用空串覆盖）")
                okJson.put("msg", "$cn 留空，已保留原值（要清空请用「清除凭据」）")
            }
            okJson.toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("msg", "保存失败：" + (t.message ?: "未知")).toString()
        }
    }

    // ───────────────────────── 凭据上传 / 自检 ─────────────────────────


    /**
     * ★★★ 2026-10-11（用户规格）：「登录」= **四步全过才算数** ——
     *   ① 登录（账号/密码/控制密码）→ ② 账户身份（主/授权）→ ③ 车辆 VIN → ④ 蓝牙钥匙。
     *
     *   逐步 `push("onLoginStep", {index,name,ok,msg})`，界面据此把四步一条条点亮；
     *   全部跑完 `push("onLoginDone", {ok,msg})`。
     *   ★ 3.26.131：云端登录判据 = ①②③（登录 / 账户身份 / VIN）全绿 —— 第④步蓝牙钥匙
     *   是可选能力，失败不影响云端（见下方 cloudOk 的说明）。界面据此把按钮
     *   从「保存账户并测试」切成「清除凭据」（见 config() 的 cloud_on）。
     */
    @JavascriptInterface
    fun loginFlow() {
        scope.launch {
            val steps = try {
                withContext(Dispatchers.IO) {
                    com.qinl.car.pub.byd.BydLoginKeyFetch.runLoginFlow { s ->
                        push("onLoginStep", JSONObject()
                            .put("index", s.index).put("name", s.name)
                            .put("ok", s.ok).put("msg", s.msg).toString())
                    }
                }
            } catch (t: Throwable) {
                AppLog.add("账户校验异常：" + (t.message ?: t.javaClass.simpleName))
                listOf<com.qinl.car.pub.byd.BydLoginKeyFetch.LoginStep>()
            }
            val allOk = steps.size == 4 && steps.all { it.ok }
            // ★★★ 3.26.131（用户 2026-12-06）：「云端改为账户登录版」——
            //   云端可用性只认 ①②③（登录 / 账户身份 / VIN）。第④步「蓝牙钥匙」是**可选能力**：
            //   账户对这台车没有蓝牙权限（code=240 / 云端不给密码）时，车况与云端控车照样能用，
            //   只是钥匙要改用主账户扫码授权。旧口径「四步全绿才算登录」会把这种账户判成未登录，
            //   连带停掉云端轮询 —— 与本次需求相反。
            val cloudOk = steps.size >= 3 && steps.take(3).all { it.ok }
            CredentialManager.put(CredentialManager.LOGIN_READY, if (cloudOk) "1" else "")
            // ★★★ 3.15.65（用户 2026-10-11）：「登录账户失败 → 自动上传日志」。
            //   ① 先把失败步骤落进 AppLog —— 登录流程只在界面逐步渲染，失败原因**不进日志**的话，
            //      上传上去也只有一条"上传"记录、看不到卡在哪一步（这是关键，不是顺手）。
            //   ② 再触发**失败分类**即时上传（group=login；3 分钟内同类只传一次，见 LogUploader）。
            if (!allOk) {
                val failed = steps.firstOrNull { !it.ok }
                AppLog.add(
                    "账户校验失败：" + (
                        if (failed != null) "第${failed.index}步「${failed.name}」→ ${failed.msg}"
                        else "未产生步骤（异常中断）"
                    )
                )
                try {
                    com.qinl.car.pub.LogUploader.autoUploadOnFailure("登录失败", "login")
                } catch (swE: Throwable) { AppLog.swallow("web.bridge:1456", swE) }
            }
            val msg = when {
                allOk -> "校验完成，四步全部就绪"
                cloudOk -> "账户已登录，云端可用；蓝牙钥匙未就绪 —— 云端 watchInfo / 下发都没有返回 dk 材料时，请用主账户扫码授权"
                else -> "校验未完成：请按提示处理失败项"
            }
            push("onLoginDone", JSONObject().put("ok", cloudOk).put("msg", msg).toString())
            // 兼容旧前端事件（沿用原「保存并测试」的回执名）
            push("onSync", JSONObject().put("ok", cloudOk).put("msg", msg).toString())
            try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1466", swE) }
        }
    }

    // ───────────────────────── 车况 / 控车 ─────────────────────────

    @JavascriptInterface
    fun status() { doStatus(fresh = false) }

    /**
     * ★ 3.14.23 新增 —— **主动刷新专线**（用户：「界面点击刷新 服务器必须同步刷新，
     *   并且快速下发 app及时响应」）。
     *
     * 与 status() 的唯一区别：多带一个 `fresh=1`，服务器 car_hub 的 /status 路由会分流到
     * car_status_live() —— 不吃 120 秒缓存、失败也不回退，现去比亚迪云取一趟，
     * 并在 brief 里带上 `fetch_ts`（本次取数完成时间），界面顶栏用它显示「刷新于 …」。
     *
     * 为什么单独一个方法而不是给 status() 加参数：@JavascriptInterface 是按名字暴露给
     * WebView 的，带参方法在 JS 侧少传/多传一个参数都会直接抛异常；两个零参方法最稳，
     * 老界面调 status()、新界面调 statusFresh()，两代 APK 都能跑。
     */
    @JavascriptInterface
    fun statusFresh() { doStatus(fresh = true) }

    /**
     * ★★★ 2026-12-12（诊断包「后台为什么被杀」暴露的 bug）：**首屏秒显**专线。
     *   现象：进程活着（实测存活 11h46m）但 WebView 重建（回前台/切账号等）时，
     *   `lastBriefJson` 内存有值、`coldCache=false`，12-06 那段秒显逻辑不触发，
     *   全新前端一片空白，只能干等云端往返（实测首屏先回 114 字段全 0 空壳，
     *   3 秒后才回 118 字段真数据）——用户看到的就是「打开 app 不用缓存、拉取后才显示」。
     *
     *   做法：与 statusFresh() 唯一区别是多带 `firstScreen=true`，让 doStatus 在打云之前
     *   无条件先 pushCached 一次（复用现有缓存+stale 标记，云端回来自动覆盖）。只推一次、
     *   不碰任何节流闸/空壳判定/蓝牙优先——那些保护逻辑原样保留。进程真被杀的冷启动场景
     *   仍由 12-06 的 coldCache 分支覆盖；这里补的是「进程活着、界面重建」那半边。
     */
    @JavascriptInterface
    fun statusFirst() { doStatus(fresh = true, firstScreen = true) }

    /**
     * ★★★ 3.14.71 —— **回前台强制刷**（用户 2026-10-01：「APP 后台待了一段时间，
     *   切回前台获取不到车况了，一直是处于 20 分钟前的」）。
     *
     * 日志实证（phone-logs/phone-20261001.log）：
     *   · 07:17:17–07:21:12 每 ~20 秒一次 vehicleRealTimeRequest，全部 code=0；
     *   · 07:21:32 云端开始回 224 → 退避 30s；07:22:07 又 224 → 退避 60s；
     *   · 07:22:08 → 07:42:17 **整整 20 分钟一条云请求都没有**（App 在后台，
     *     app.js 里那个 5 秒 JS 定时器被系统整体冻结）；
     *   · 07:42:17 切回前台**只补打了一发**，又 224 → 退避 120s → 界面继续停在 07:21:14 的缓存。
     *   ⇒ 所谓「20 分钟前的数据」= 后台不刷 + 回前台只打一发 + 那一发正撞在熔断窗口上。
     *
     * 所以：**把 App 切回前台，就是"我现在要新数据"的明确信号**，这一发必须打出去：
     *   · 旁路 224 熔断窗口一次，并把退避梯子归零（让恢复更快，不至于越等越久）；
     *   · 仍守 MIN_REFRESH_MS 那道 8 秒地板闸 —— 反复切前后台不会变成打爆云端；
     *   · 仍受 statusRunning 去重（同一时刻只有一发在飞）。
     */
    @JavascriptInterface
    fun statusResume() { doStatus(fresh = true, force = true) }

    private fun doStatus(fresh: Boolean, force: Boolean = false, firstScreen: Boolean = false) {
        // ★★★ 3.16.70（用户：「车况获取，如果蓝牙是连接的，优先蓝牙」）：
        //   **第一步就问蓝牙**。蓝牙在线（已认证）就立刻把蓝牙车况推给界面 ——
        //   不受网络、云端风控、登录状态影响，车库/地下停车场照样有数。
        //   注意这里**不 return**：云端若拿得到会随后再推一次覆盖（那时才有 speed 等
        //   蓝牙帧里没有的项）。云端拿不到的各条出口才用 blePushed 兜住，绝不回退成旧缓存。
        val blePushed = pushBleStatus()

        /* ★★★ 2026-12-06（用户「桌面组件都加载到了车况，为什么打开 app 还要继续加载、
           不能直接显示」）：冷启动秒显 —— 补回本地化时丢掉的那层缓存。
           · 桌面卡片读的是磁盘 qinl_runtime/last_brief，开机立刻有数；app 首屏原只读内存
             lastBriefJson（冷启动为空），且 loadBrief() 原来只在账户线分支、扫码线根本走不到，
             加上 lastFetchAt=0 让缓存窗不成立 ⇒ 首屏必然干等云端往返（最多 20 秒）。
           · 现在：内存为空时先从磁盘读回，并在打云之前 pushCached(true) 把上次车况推给界面
             秒显（标 stale，顶栏写"（缓存）"，云端回来会自动覆盖成实时值）。
           · 只在内存为空时推一次（后续轮询内存有值，不再重复推）；蓝牙已推实时数据时让位。
           · 不 return、不碰任何节流闸 —— 打云流程照走，这一帧只是先垫上，绝不挡新数据。 */
        val coldCache = lastBriefJson.isBlank()
        if (coldCache) lastBriefJson = loadBrief()
        // ★★★ 2026-12-12：首屏（界面重建但进程还活着）也先推一次缓存秒显。
        //   原判据只看 coldCache=内存空，进程活着时恒 false ⇒ 全新 WebView 空白干等云端。
        //   firstScreen 由 statusFirst() 置位；与 coldCache 共用同一 pushCached(true) 通道，
        //   仍守 !blePushed（蓝牙已推实时数据时让位）、不落盘、不碰节流，云端回来自动覆盖。
        if ((coldCache || firstScreen) && lastBriefJson.isNotBlank() && !blePushed) pushCached(true)

        // ★★★ 3.15.36（用户 2026-10-10）：「云端功能默认全部禁止…禁止 = 不参加任何耗电活动」。
        //   未配置比亚迪账号（默认态）时，云端车况这条线**整条不走**：不读盘、不切线程、不打网络、不写日志。
        //   直接回一条"未登录"给界面（界面显示占位即可）。
        //   ⚠ 这也是堵日志风暴：旧逻辑下未登录时每轮 brief→NotConfigured→catch 会写 3 条日志
        //     （含完整堆栈），纯耗电、还把日志窗口灌满（历史实测一天 355 次）。
        if (!BydLocal.isConfigured()) {
            // ★★★ 3.15.111（用户 2026-10-14：「扫码登录账户之后，获取不到车辆信息…
            //   为什么还要登录账户？」）：没有账户但有**扫码会话**时，车况走 watch 域
            //   （WatchCloud → vehicleRealTimeRequest/Result），与账户线互为备援。
            //   两边都没有 → 如实说明两条可行路径（不再甩「未登录账户」一句了事）。
            if (WatchCloud.hasSession()) {
                doStatusWatch(fresh, force, blePushed)
                return
            }
            // ★★★ 3.16.70：蓝牙车况已经推上去了（数据是真的、是现在）——
            //   再补一条"尚未授权"的红字只是噪音，还可能被前端当成取数失败去清空卡片。
            if (bleAlreadyServed(blePushed, "无账户凭据 / 无扫码会话")) return
            push("onStatus", JSONObject().apply {
                put("ok", false)
                put("err", "尚未授权：请先在账户页登录比亚迪账户；账户没有这台车权限时，用主账户扫码授权")
            }.toString())
            return
        }
        // ★★★ 2026-09-29 本地化：车况**不再经过服务器**，App 直连比亚迪云。
        //
        //   ⚠⚠ 这里最大的风险是**请求放大**：界面有 1 秒一次的静默轮询，
        //   而本地直连一趟最多要 20 秒（触发 + 10×2 秒轮询）+ 登录/重试。
        //   原架构里"每秒读的是服务器缓存"这个缓冲层没了，
        //   不做节流就是每秒往比亚迪云打一次 → 分分钟风控（code=2 网络繁忙）。
        //
        //   所以缓存语义在 App 侧重建：
        //     · 静默轮询（fresh=false）：缓存 20 秒内新鲜 → **直接回缓存**，一次云都不打；
        //     · 主动刷新（fresh=true）：才真的去取；
        //     · 同一时刻只允许一个请求在飞（statusRunning），并发的直接吃缓存；
        //     · 取失败 → 有缓存就回缓存 + stale=true（界面显示"仍显示上次数据"，不清空）。
        // ★ 冷启动兜底：内存里没有就从磁盘取回上一次成功的车况。
        //   服务器时代这活是服务器的 120 秒缓存干的 —— App 一打开就有数，
        //   本地化后那层没了，不自己存一份的话，杀进程/重启后界面就是一片 "--"。
        if (lastBriefJson.isBlank()) lastBriefJson = loadBrief()

        // ★★★ 3.14.63 刷新频率治理（用户：「界面刷新什么时间变得这么频繁了？…这么多次
        //   明明就是你写出来的 bug」「用户手动下拉一次算刷新一次」）：
        //     ① 静默轮询（fresh=false）：STATUS_CACHE_MS 秒内**一次云都不打**，直接回缓存；
        //     ② 手动刷新（fresh=true）：也要守一道 MIN_REFRESH_MS —— 连点 / 控车后自动刷 /
        //        保存配置后自动刷 / 切回主页 会全部叠在同一个瞬时窗口上，只有这道闸能把它们
        //        合并成"最多每 8 秒一次真抓"。
        //   ⚠ 闸用的是 lastFetchAt（上次**发起**抓取的时间），不是 lastBriefAt（成功时间）——
        //     失败也必须占用配额，否则"失败 → 立刻重试"会无限穿透这道闸，又回到打爆云端的死循环。
        val nowGate = System.currentTimeMillis()
        val minGap = if (fresh) MIN_REFRESH_MS else STATUS_CACHE_MS
        if (lastBriefJson.isNotBlank() && lastFetchAt > 0 && nowGate - lastFetchAt < minGap) {
            if (bleAlreadyServed(blePushed, "落在缓存窗内（${minGap / 1000}s）")) return
            pushCached(true)
            return
        }
        if (statusRunning) {
            if (bleAlreadyServed(blePushed, "已有云请求在飞")) return
            pushCached(false); return
        }

        // ★★ 3.14.62 熔断检查：云端繁忙期间**一个云请求都不发**。
        //   有缓存就回缓存（标 stale），没缓存就如实说明还剩几秒 —— 不再闷头重试把限流拖长。
        //
        // ★★★ 3.14.71：唯一的例外是 **回前台（force）** —— 见 statusResume() 的注释。
        //   熔断的初衷是拦住"自动重试的自嗨"，不是拦住**用户本人**要数据。
        val nowPre = System.currentTimeMillis()
        // ★ 3.14.80：两道闸合一 —— 224 熔断（statusBackoffUntil）与「拿不到数据」退避（emptyBackoffUntil）。
        val gateUntil = maxOf(statusBackoffUntil, emptyBackoffUntil)
        // ★★★ 3.14.159：**登录失败熔断**（治「改了好几次密码都登不上」）。
        //   自动轮询期间一旦落在登录熔断窗口内 → 一个云请求都不发，只回缓存并说清原因。
        //   为什么必须有它：本地直连每 5 秒（后台 60 秒）就有一次自动车况请求，而每次失败
        //   还会自动重试一次 ⇒ 用户只点 2 次「保存」，22 秒内就被打了 5 次登录，
        //   直接把账号锁 3 小时（实证见 noteLoginFailure 的注释）。
        //   ⚠ force（用户主动刷新 / 回前台）**不受此闸限制** —— 那是用户明确要数据，
        //     挡住他反而像"App 坏了"；界面会同时告诉他账号被锁、还剩多久。
        val loginRemain = loginBlockRemainSec()
        if (!force && loginRemain > 0) {
            // ★★★ 3.16.70：蓝牙车况已经推上去了 → 别用「登录已暂停」+ 旧缓存把它顶掉。
            if (bleAlreadyServed(blePushed, "账户校验熔断中（还剩 ${(loginRemain + 59) / 60} 分钟）")) return
            if (pushCached(true)) return
            push("onStatus", JSONObject().apply {
                put("ok", false)
                put("err", "🔒 登录已暂停 ${(loginRemain + 59) / 60} 分钟：$loginBlockReason。" +
                    "请去【比亚迪官方 App】用「忘记密码」解锁（或用官方 App 正常登录一次）—— " +
                    "解锁前别反复尝试，每试一次锁定期会重新计时。")
            }.toString())
            return
        }
        if (force) {
            if (gateUntil > nowPre) {
                val skip = ((gateUntil - nowPre) / 1000).toInt() + 1
                AppLog.add("回到前台/手动刷新 → 忽略熔断（本还剩 ${skip} 秒），强制打一次云")
            }
            statusBackoffUntil = 0L   // 用户明确要新数据：熔断窗口作废
            statusBackoffMs = 0L      // 退避梯子归零（失败也从 30 秒重新起算），别越等越久
            emptyBackoffUntil = 0L
            emptyBackoffMs = 0L
        } else if (nowPre < gateUntil) {
            val remain = ((gateUntil - nowPre) / 1000).toInt() + 1
            if (bleAlreadyServed(blePushed, "熔断/退避中（还剩 ${remain}s）")) return
            if (pushCached(true)) return
            push("onStatus", JSONObject().apply {
                put("ok", false)
                put("err", "云端暂时取不到数据：已暂停请求，${remain} 秒后自动重试（可能请求太频繁；具体原因见日志「[云] ❌」/「[云] ⚠」那几行）")
            }.toString())
            return
        }

        // ★ 审查报告6-1（3.26.207）：检查与置位必须同拍 —— 原来置位在协程体里，
        //   主线程检查完到协程跑起来之间有调度空窗，连发两发都能过闸 → 双请求在飞。
        statusRunning = true
        scope.launch {
            lastFetchAt = System.currentTimeMillis()   // ★ 3.14.63：真抓取配额，供最小间隔闸判定
            val out = JSONObject()
            // ★★★ 3.16.70：本轮界面已由**蓝牙车况**顶上 ⇒ 这一发云端结果**不许**再推出去
            //   （空壳会刷成 0、失败会盖成旧缓存）。置 true 即抑制最后的 push。
            var bleHandled = false
            try {
                // ★★★ 2026-09-30 真凶修复（用户：「车况刷新失败，原因不明」）：
                //   这里原来**直接在 Dispatchers.Main 上跑网络** ——
                //   scope = CoroutineScope(Dispatchers.Main + SupervisorJob())，
                //   而 BydHttpUrlConnection 走的是 `java.net.URL(url).openConnection()`，
                //   **同步阻塞、且整个 byd 包没有任何 withContext(Dispatchers.IO)**
                //   ⇒ 必然抛 NetworkOnMainThreadException。
                //   它的 message 不含中文 ⇒ FriendlyError 兜底成「操作没成功，原因不明」，
                //   而这里又把异常只转成中文文案、不写日志 ⇒ 日志里也是空的，完全查不动。
                //   对照：diag() / syncNow() / cmd() 三处都老实用 withContext(Dispatchers.IO)，
                //   **只有车况刷新这条漏了**。所有比亚迪云调用一律必须切 IO。
                // ★★ 2026-09-30：失败**自动重试一次**再报错。
                //   车况失败绝大多数是瞬时的（云端风控抖一下 / 网络瞬断 / 车机刚好在切醒），
                //   一次失败就直接弹红字对用户是噪音。间隔 3 秒重试一次，两次都挂才认输，
                //   但**两次都记日志**（不许因为重试成功就把原因抹掉）。
                // ★★★ 3.14.78：把"这次是不是用户主动要数据"透传下去 ——
                //   主动刷新(fresh/force)才允许绕过 5 分钟唤醒节流（走 30 秒短地板），
                //   否则界面会永远停在登录那一次取到的车况上（用户：「后面获取到的都是假数据」）。
                val wantFresh = fresh || force
                val b = withContext(Dispatchers.IO) {
                    try {
                        BydLocal.brief(force = wantFresh)
                    } catch (first: Throwable) {
                        // ★ 3.14.62：云端繁忙（224 / 2）**不在这里重试** ——
                        //   3 秒后重发正好撞在同一个限流窗口上，越试越被拒（这就是
                        //   "从来没成功过一次"的成因）。交给外层 catch 做指数退避。
                        val c0 = (first as? BydException)?.code
                        // ★ 3.14.159：登录类失败（1 = 密码错 / 14 = 账号已被官方锁定）**绝不重试**
                        //   —— 本地直连每 5 秒就有一次自动车况请求，而"失败再重试一次"会让
                        //   一次点击变成 2 次登录，正是"22 秒锁号"的放大器（比亚迪只给 3~4 次机会，
                        //   重试等于替用户多错一次）。224/2（云端繁忙）本来也不在这里重试。
                        // ★ 3.14.175：`NotConfigured`（还没填账号/密码、或账号名下没车）同样**不重试** ——
                        //   它不是"瞬时失败"，重试 100 次也还是没配置。实测一天 355 次 / 27 个用户
                        //   （最多的一个 258 次），把日志窗口灌满、把真问题（蓝牙/扫码）挤出去，还白烧电。
                        if (c0 == "224" || c0 == "2" || c0 == "1" || c0 == "14" ||
                            first is com.qinl.car.pub.byd.BydLocal.NotConfigured) throw first
                        AppLog.add("车况首次失败，3 秒后自动重试一次" +
                            "（" + first.javaClass.simpleName + "：" + (first.message ?: "无 message") + "）")
                        delay(3_000)
                        BydLocal.brief(force = wantFresh)   // 这次再失败就抛出去，交给外层 catch
                    }
                }
                val brief = JSONObject()
                for ((k, v) in b) putAny(brief, k, v)
                // ★ 3.14.159：能拿到车况 ⇒ 登录是通的 ⇒ 解除登录熔断
                if (loginBlockUntil > 0L) { loginBlockUntil = 0L; loginBlockReason = "" }
                // ★★ 2026-09-30：全 0 空壳**不能当数据用**。
                //   云端没上报时回的就是一份 114 字段全 0 的壳（onlineStatus=-1）。
                //   落盘它 = 下次冷启动界面显示"电量 0、里程 0"，把"没取到"伪装成"车就是这样"。
                val shell = isEmptyShell(brief)
                brief.put("stale", shell)
                if (shell) brief.put("empty", true)      // 前端据此显示"云端暂未上报"
                // ★ 座椅占用缓存：判定链第一优先级的数据源（读不到也不报错）
                OccupancyCache.updateFromBrief(brief)
                out.put("ok", true)
                out.put("brief", brief)
                lastStatusError = ""          // 成功即清零
                statusBackoffMs = 0L          // ★ 3.14.62：成功即解除熔断，下次失败从 30 秒重新起算
                statusBackoffUntil = 0L
                if (!shell) {
                    // ★★★ 3.20.68：云端是"车机上一次上报"的缓存，30 秒内的蓝牙直连动作态以蓝牙为准
                    //   （否则刚锁好的车门会在云端回包那一刻跳回"未锁"）。见 [overlayFreshBle]。
                    overlayFreshBle(brief)
                    emptyBackoffMs = 0L       // ★ 3.14.80：真拿到数据 → 「拿不到数据」退避归零
                    emptyBackoffUntil = 0L
                    lastBriefJson = brief.toString()
                    lastBriefAt = System.currentTimeMillis()
                    // ★★★ 3.16.70：记下"云端刚成功" —— 此后 2 分钟内以云端为准，
                    //   不让蓝牙快照把它顶掉（否则车速会在数字与 "--" 之间跳）。
                    cloudBriefOkAt = lastBriefAt
                    saveBrief(lastBriefJson)  // ★ 落盘：下次冷启动先顶上，界面不会一片 "--"
                    // ★★★ 3.15.29（用户 2026-10-10）：登记给控车前门控用 —— 只有**真刷新成功**
                    //   的车况才登记（冷启动 loadBrief() 读回的旧数据不登记，免得拿几小时前的
                    //   状态去判"要不要控车"）。判据见 CarStateGate。
                    try { com.qinl.car.pub.CarStateGate.record(lastBriefJson, lastBriefAt) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1707", swE) }
                    // ★★★ 3.26.169：充电中 → 通知栏常驻（充电结束自动撤）。云端车况真到达时喂。
                    try { com.qinl.car.pub.ChargeNotif.check(act, brief) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1709", swE) }
                } else {
                    // ★★★ 3.16.70：云端回的是**空壳**（全 0、onlineStatus=-1，没载荷），
                    //   而本轮蓝牙车况已经推上去了 ⇒ **不要把界面刷成空壳**。
                    //   否则界面会从"蓝牙刚给的 78% 电量"跳成"电量 0 / 里程 0"，
                    //   看起来像车没了 —— 这正是"蓝牙连着但数字还是不对"的一种形态。
                    if (blePushed) {
                        bleHandled = true   // 抑制最后那次 push
                        AppLog.add("车况：云端回空壳 → 界面保留本轮蓝牙车况（不刷空壳）")
                    } else if (bleTakeOverNow()) {
                        // ★★★ 3.16.70：上一轮云端成功过 ⇒ 本轮开头 pushBleStatus() 落在
                        //   「云端优先」窗里直接 return false（没推）；现在云端回的是空壳，
                        //   说明它拿不到数据 ⇒ **让出窗口、立刻用蓝牙顶上**。
                        //   否则界面会被刷成"电量 0 / 里程 0"（看起来像车没了）。
                        bleHandled = true
                        AppLog.add("车况：云端回空壳 → 让出优先窗，改用蓝牙车况顶上（不刷空壳）")
                    }
                    // ★★★ 3.14.80：**空壳/无载荷也要退避**（这是 3.14.62 漏掉的另一半）。
                    //
                    //   3.14.62 的退避只认「抛出 224/2 异常」；而实测 2026-10-01 18:10:28–18:24:13
                    //   是另一种形态：请求照发、**云端一条响应都没有**（不抛异常）⇒ 退避压根不触发
                    //   ⇒ 20 秒一发地猛打 20 分钟（全天 136 次触发 / 117 次 statusNow）。
                    //   请求量越大越难从限流里出来（当天 12:43 连登录都被 code=2 拒过）。
                    //   现在：拿不到数据就 60s → 120s → … 最多 5 分钟退避；
                    //   手动刷新/回前台（force）不受限，随时可插队。
                    emptyBackoffMs =
                        if (emptyBackoffMs <= 0L) EMPTY_BACKOFF_STEP_MS
                        else (emptyBackoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)
                    emptyBackoffUntil = System.currentTimeMillis() + emptyBackoffMs
                    AppLog.add("车况：本轮没拿到数据（空壳/云端未给载荷）→ 退避 ${emptyBackoffMs / 1000} 秒，" +
                        "自动轮询期间不再打云（手动刷新/回前台不受限）")
                }
            } catch (e: Throwable) {
                // ★★★ 2026-09-30（用户发火）：失败**必须留痕**。
                //   以前这里只把中文文案推给界面，**日志里一个字都没有** ——
                //   于是屏幕上只有"操作没成功，原因不明"，点「读取日志」也是空的，排查无门。
                val human = bydFriendly(e)
                // ★★ 3.14.62：云端繁忙 → **指数退避**（30s → 60s → … 最多 5 分钟）。
                //   这是跳出「失败 → 3 秒重试 → 又被限流 → 再失败」死循环的关键一步。
                val ecode = (e as? BydException)?.code
                // ★ 3.14.159：登录类失败（1 = 密码错 / 14 = 账号被官方锁定）→ 开登录熔断，
                //   之后自动轮询不再打云（否则会把 3 小时锁定期一次次续上，用户永远登不上）。
                noteLoginFailure(ecode, human)
                if (ecode == "224" || ecode == "2") {
                    statusBackoffMs =
                        if (statusBackoffMs <= 0L) BACKOFF_STEP_MS
                        else (statusBackoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)
                    statusBackoffUntil = System.currentTimeMillis() + statusBackoffMs
                    AppLog.add("车况：云端繁忙（code=$ecode）→ 退避 ${statusBackoffMs / 1000} 秒" +
                        "（期间不再打云，只回缓存）")
                } else {
                    statusBackoffMs = 0L
                }
                // 三层记录，缺一不可：
                //   ① 单行摘要（人话）+ ② 单行「异常类名：message」(最要紧的一行，绝不能被裁掉)
                //   ③ 完整堆栈
                AppLog.add("❌ 车况刷新失败：" + human)
                AppLog.add("⛔ 异常类型：" + e.javaClass.name + "：" + (e.message ?: "(无 message)"))
                AppLog.add("↳ 堆栈：" + FriendlyError.detail(e))
                lastStatusError = "刷新失败 · " + e.javaClass.simpleName + "：" +
                    (e.message ?: human)
                // 有缓存先顶上，界面不清空；⚠ 标 stale=true —— 这份数据有多旧用户必须看得见
                // ★★★ 3.16.70：云端刚失败 ⇒ **让出「云端优先」窗口**，下一轮立刻改用蓝牙车况。
                //   断网/车库没信号就是靠这一行在 1~2 秒内切过去，不用干等窗口自然过期。
                cloudBriefOkAt = 0L
                // ★★★ 3.16.70：本轮蓝牙车况已推上去 → **不许**用旧云端缓存（还带 stale=true）盖它。
                //   本轮没推（上一轮云端成功、落在优先窗里）而云端现在**失败**了 ⇒
                //   让出窗口、立刻补推蓝牙（断网/车库没信号时界面 1 秒内就有真数据，不等下一轮）。
                val cached = if (blePushed || bleTakeOverNow()) { bleHandled = true; true } else pushCached(true)
                if (!cached) {
                    out.put("ok", false)
                    out.put("err", human)
                }
            } finally {
                statusRunning = false
            }
            if (!bleHandled && out.length() > 0) push("onStatus", out.toString())
        }
    }

    /**
     * ★★★ 3.15.111 —— **扫码会话版车况**（无账户登录时的备援主线）。
     *
     * 走 watch 域 vehicleRealTimeRequest/Result（[WatchCloud]），产出与账户线
     * **完全同构**的 brief（同一只 [BydLocal.toAppBrief] 映射，字段名/口径一致），
     * 所以界面零改动；节流也复用账户线那三道闸（缓存窗 / 最小间隔 / 单飞），
     * 不会把 watch 链路打成请求放大。
     *
     * ⚠ 与账户线的已知差异（3.15.113 起如实记录）：watch realtime 不上报 onlineStatus
     *   —— 界面对应项显示「未上报」。空调/车牌已对齐账户线（hvac=statusNow、plate=vehicleInfo 深挖）。
     */
    private fun doStatusWatch(fresh: Boolean, force: Boolean, blePushed: Boolean = false) {
        val nowGate = System.currentTimeMillis()
        val minGap = if (fresh) MIN_REFRESH_MS else STATUS_CACHE_MS
        if (lastBriefJson.isNotBlank() && lastFetchAt > 0 && nowGate - lastFetchAt < minGap) {
            if (bleAlreadyServed(blePushed, "落在缓存窗内（${minGap / 1000}s）")) return
            pushCached(true)
            return
        }
        if (statusRunning) {
            if (bleAlreadyServed(blePushed, "已有云请求在飞")) return
            pushCached(false); return
        }
        // ★ 审查报告6-1（3.26.207）：同上 —— 置位挪到 launch 外，与上面的检查同拍。
        statusRunning = true
        scope.launch {
            lastFetchAt = System.currentTimeMillis()
            val out = JSONObject()
            // ★★★ 3.16.70：同上 —— 蓝牙车况已顶上时抑制这一发的推送
            var bleHandled = false
            try {
                WatchCloud.attach(act.applicationContext)
                /* ★ 3.26.172：车况一律走 CloudRoute（账户优先、扫码兜底）。
                   原来这里写死扫码线 —— 账户登录用户（现在的主线）恒失败，
                   界面刷新只能靠蓝牙帧，云端那条路白摆着。 */
                val b = withContext(Dispatchers.IO) {
                    com.qinl.car.pub.cloud.CloudRoute.brief()
                }
                val brief = JSONObject()
                for ((k, v) in b) putAny(brief, k, v)
                val shell = isEmptyShell(brief)
                brief.put("stale", shell)
                if (shell) brief.put("empty", true)      // 前端据此显示"云端暂未上报"
                OccupancyCache.updateFromBrief(brief)
                out.put("ok", true)
                out.put("brief", brief)
                lastStatusError = ""
                if (!shell) {
                    // ★ 3.20.68：同账户线 —— 蓝牙 30 秒内的动作态字段优先于云端"上次上报"
                    overlayFreshBle(brief)
                    lastBriefJson = brief.toString()
                    lastBriefAt = System.currentTimeMillis()
                    // ★★★ 3.16.70：记下"云端刚成功" —— 此后 2 分钟内以云端为准，
                    //   不让蓝牙快照把它顶掉（否则车速会在数字与 "--" 之间跳）。
                    cloudBriefOkAt = lastBriefAt
                    saveBrief(lastBriefJson)  // 落盘：下次冷启动先顶上
                    try { com.qinl.car.pub.CarStateGate.record(lastBriefJson, lastBriefAt) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1839", swE) }
                    // ★★★ 3.26.169：充电中 → 通知栏常驻（充电结束自动撤）。云端车况真到达时喂。
                    try { com.qinl.car.pub.ChargeNotif.check(act, brief) } catch (swE: Throwable) { AppLog.swallow("web.bridge:1841", swE) }
                } else if (blePushed) {
                    // ★★★ 3.16.70：扫码线也回空壳 → 保留本轮蓝牙车况，不刷空壳
                    bleHandled = true
                    AppLog.add("车况（扫码线）：云端回空壳 → 界面保留本轮蓝牙车况")
                } else if (bleTakeOverNow()) {
                    // 上一轮云端成功过 ⇒ 本轮开头被「云端优先」窗挡住没推；现在回空壳 ⇒ 让蓝牙顶上
                    bleHandled = true
                    AppLog.add("车况（扫码线）：云端回空壳 → 让出优先窗，改用蓝牙车况顶上")
                }
            } catch (e: Throwable) {
                val raw = e.message ?: e.javaClass.simpleName
                AppLog.add("❌ 车况（扫码线）失败：$raw")
                AppLog.add("↳ 堆栈：" + FriendlyError.detail(e))
                lastStatusError = "刷新失败 · $raw"
                // ★★★ 3.16.70：云端刚失败 ⇒ **让出「云端优先」窗口**，下一轮立刻改用蓝牙车况。
                //   断网/车库没信号就是靠这一行在 1~2 秒内切过去，不用干等窗口自然过期。
                cloudBriefOkAt = 0L
                // ★★★ 3.16.70：本轮蓝牙车况已推上去 → **不许**用旧云端缓存（还带 stale=true）盖它。
                //   本轮没推（上一轮云端成功、落在优先窗里）而云端现在**失败**了 ⇒
                //   让出窗口、立刻补推蓝牙（断网/车库没信号时界面 1 秒内就有真数据，不等下一轮）。
                val cached = if (blePushed || bleTakeOverNow()) { bleHandled = true; true } else pushCached(true)
                if (!cached) {
                    out.put("ok", false)
                    out.put("err", raw)
                    // ★★★ 3.15.113（用户截图：车况刷新失败 code=9001「已在其他手表设备登录」）：
                    //   扫码会话被其他手表顶掉 → 盘上凭据已是死值。清掉会话（否则 hasSession
                    //   恒真、反复报 9001），并给界面打 need_rescan 让前端直接调出扫码窗
                    //   （用户原话：「应该让用户重新扫码的，但是我们无法调出二维码」）。
                    if (raw.contains("code=9001")) {
                        WatchQrService.clearSession()
                        out.put("need_rescan", true)
                    }
                }
            } finally {
                statusRunning = false
            }
            if (!bleHandled && out.length() > 0) push("onStatus", out.toString())
        }
    }

    /**
     * 车况缓存的有效期（静默轮询在这段时间内一律回缓存，不打云）。
     *
     * ★★★ 3.15.51（用户 2026-10-11「界面的车况自动刷新，变成 5 秒一次」）：
     *   20 秒 → **5 秒**。前端静默轮询本来就是 5 秒一发，但原 20 秒缓存窗口把它压成
     *   "最多 20 秒才真拉一次"，界面看着就是刷新很慢。现在缓存窗口与轮询同频（5 秒），
     *   用户 5 秒就能拿到新数。
     *   ⚠ 请求放大由 [statusRunning] 去重兜底：真抓一趟最长 ~20 秒，期间并发请求一律吃缓存
     *     （同一时刻只有一发在飞），所以 5 秒窗口**不会**把云请求打成一秒一发。
     */
    private val STATUS_CACHE_MS = 5_000L

    /**
     * ★ 3.14.63：**真抓取最小间隔**（手动刷新也守）。
     * 用户原话：「刷新什么时间变得这么频繁了？…用户手动下拉一次算刷新一次」。
     * 手动下拉 / 连点 / 控车后自动刷 / 保存后自动刷 会叠在同一个瞬时窗口，只有这道闸能把
     * 它们合并成"最多每 8 秒一次真抓"。取 8 秒（约等于单次抓取的最坏耗时量级）：
     * 上一次取完之前，不再放行下一次。
     */
    private val MIN_REFRESH_MS = 8_000L

    @Volatile
    private var statusRunning = false

    @Volatile
    private var lastBriefAt = 0L

    /**
     * ★ 3.14.63：上次**发起**真抓取的时间（注意不是"成功"时间）—— 最小间隔闸 [MIN_REFRESH_MS] 用它。
     * 为什么不用 lastBriefAt：失败时 lastBriefAt 不更新，闸就没作用，失败重试会穿透。
     */
    @Volatile
    private var lastFetchAt = 0L

    /**
     * ★★ 3.14.62：224 / 2 的熔断退避窗口。
     *   3.14.64 起语义修正：224 只按"**可能**是请求太频繁"处理，**不再断言**是
     *   "云端风控 / 限流" —— 用户 2026-09-26 已明确纠正「比亚迪不会挡指令，你别误判了」，
     *   而实测 224 还可能是参数/指令不被接受、车辆状态不允许。退避本身无害（窗口内不发请求）。
     *
     * 为什么必须要有：原实现失败后只等 3 秒就重发，而 224 是**限流**，
     * 3 秒后重发正好撞在同一个限流窗口上 → 又被拒 → 再重试 → 一直打。
     * 结果是界面「从一开始到现在一次都没成功过」。现在退避 30 秒起、指数翻倍、
     * 最多 5 分钟，窗口内**一个云请求都不发**，只回缓存并如实告诉用户还剩几秒。
     */
    @Volatile
    private var statusBackoffUntil = 0L

    @Volatile
    private var statusBackoffMs = 0L

    /**
     * ★★★ 3.14.80：**「拿不到数据」的退避窗口**（与上面的 224 熔断分开记）。
     *
     * 为什么要有它：3.14.62 的退避**只认异常**（code=224/2 抛出 BydException 才退避）。
     * 而实测 2026-10-01 18:10:28–18:24:13 是另一种失败形态 ——
     *   请求照发、云端**一条响应都没有**（code=0 空响应 / 非 Map 载荷），
     *   不抛异常 ⇒ 退避逻辑完全不触发 ⇒ 20 秒一发地猛打 20 分钟，
     *   全天累计 136 次触发 / 117 次 getStatusNow。请求量越大越难从限流里出来。
     * 现在：拿不到数据（空壳 / 云端没给载荷）就按 60s → 120s → … 最多 5 分钟退避。
     * 用户手动刷新 / 回前台（force）随时插队 —— force 分支会把这两个窗口一起清零。
     */
    @Volatile
    private var emptyBackoffUntil = 0L

    @Volatile
    private var emptyBackoffMs = 0L

    /**
     * ★★★ 3.14.159（2026-10-07）：**登录失败熔断** —— 治「改了好几次密码，官方 App 能登、我们登不上」。
     *
     * 实证（公版用户 unbound-anon0002，2026-10-07 11:24，日志原文）：
     *   11:24:08 用户点 1 次「保存并测试」          → code=1
     *   11:24:23 / 26 / 28 车况自动轮询 + 失败重试   → code=1（「剩余尝试次数 2 次」→「1 次」）
     *   11:24:30 用户又点一次保存                   → **code=14 账号被锁 3 小时**
     *   ⇒ 用户只点了 2 次，App 打了 **5 次**登录。比亚迪只给 3~4 次机会，于是必锁。
     *   之后 11:26 / 11:27 / 11:28 锁定期间**仍在打云** ⇒ 锁定期被一次次续上；
     *   而界面那句 code=14 又长又技术，用户只当"密码又错了" ⇒ 继续改继续试 ⇒ 永远出不来。
     *
     * 规则（窗口内**一个登录请求都不发**，且只对**自动轮询**生效）：
     *   · code=14（账号被官方锁定）→ [LOGIN_BLOCK_LOCKED_MS]（30 分钟）
     *   · code=1（账号或密码错）  → [LOGIN_BLOCK_PWD_MS]（5 分钟）
     * 立即解除的两种情况：
     *   ① **登录成功**（锁已解 / 密码已对）；
     *   ② **用户改了账号或密码**（他很可能刚去官方 App 解锁，不该让他再干等 30 分钟）。
     * ⚠ force（用户主动刷新 / 回前台）不受限 —— 那是用户明确要数据，挡住他反而像"App 坏了"；
     *   界面会同时告诉他账号被锁、还剩多久、别再反复试。
     */
    @Volatile
    private var loginBlockUntil = 0L

    @Volatile
    private var loginBlockReason = ""

    /** code=14：账号已被官方锁定（官方锁 3 小时）*/
    private val LOGIN_BLOCK_LOCKED_MS = 30 * 60_000L

    /** code=1：账号或密码错 —— 不用锁那么久，但也别让自动轮询马上又打 */
    private val LOGIN_BLOCK_PWD_MS = 5 * 60_000L

    /** 记一次登录类失败并按码开闸；非登录类码（如 224/2/网络错）直接返回，交给原有退避 */
    private fun noteLoginFailure(code: String?, msg: String) {
        val ms = when (code) {
            "14" -> LOGIN_BLOCK_LOCKED_MS
            "1" -> LOGIN_BLOCK_PWD_MS
            else -> return
        }
        loginBlockUntil = System.currentTimeMillis() + ms
        loginBlockReason = if (code == "14")
            "你的比亚迪账号已被官方锁定（密码连续输错 3 次就会锁 3 小时）"
        else "账号或密码不正确"
        AppLog.add("🔒 账户校验熔断：code=$code → ${ms / 60_000} 分钟内不再自动重试（$loginBlockReason）。" +
            "云端原话：「${msg.take(80)}」" +
            " 期间只有你主动点刷新才会再试 —— 请先去【比亚迪官方 App】用「忘记密码」解锁，别反复试。")
    }

    /** 登录熔断剩余秒数（0 = 未熔断） */
    private fun loginBlockRemainSec(): Int {
        val d = loginBlockUntil - System.currentTimeMillis()
        return if (d <= 0) 0 else ((d + 999) / 1000).toInt()
    }

    /** 解闸（登录成功 / 用户改了账号密码时调） */
    private fun clearLoginBlock() {
        if (loginBlockUntil > 0L) {
            loginBlockUntil = 0L
            loginBlockReason = ""
            AppLog.add("已重置账户校验熔断：下一次请求立即生效（已重新建立会话）")
        }
    }

    private val BACKOFF_STEP_MS = 30_000L
    private val BACKOFF_MAX_MS = 300_000L

    /** ★ 3.14.80：「拿不到数据」（空壳/无载荷）的退避起点。比 224 的 30s 温和一档 —— 见 [emptyBackoffUntil]。 */
    private val EMPTY_BACKOFF_STEP_MS = 60_000L

    /**
     * ★★★ 3.20.12：把**云控结果确认**（[com.qinl.car.pub.CloudAckConfirm]）拉到的那份车况
     * 直接推给主界面 —— 既然为了确认已经拉了一次车况，就不能只拿它做判定、把界面晾着。
     *
     * ## 为什么不直接调 [status] / [doStatus]
     * doStatus 外面套着一整套闸：`STATUS_CACHE_MS`(20s) / `MIN_REFRESH_MS`(8s) / 熔断 / 在飞。
     * 刚控完车的界面几乎必然落在缓存窗内 ⇒ 走 `pushCached()` **把旧缓存再推一遍**，
     * 正好把我们刚拿到的新读数盖掉。所以这里**绕过所有闸**，直接推。
     *
     * ## 口径与 doStatus 成功分支逐字对齐
     * 空壳（全 0 / onlineStatus=-1）**不落盘、不推**；真数据则
     * 更新 `lastBriefJson` / `lastBriefAt` / `cloudBriefOkAt`、落盘、登记 [CarStateGate]、
     * 写 [OccupancyCache] —— 保证"确认拉到的车况"和"正常刷新拿到的车况"在
     * 界面 / 门控 / 缓存里是**同一份东西**，不会互相打脸。
     *
     * @return true = 真推了（false = 空壳 / 异常，确认那边照常用它做判定）
     */
    fun applyBriefFromConfirm(brief: Map<String, Any?>): Boolean {
        try {
            if (brief.isEmpty()) return false
            // ★ 3.24.64：mapToJson 保数组类型（裸 put 会把 tires/doors/windows 压成字符串）
            val jo = com.qinl.car.pub.BleBriefSink.mapToJson(brief)
            // 空壳：云端"没上报"，不是"车就这样" —— 不推、不落盘（同 doStatus 的口径）
            if (isEmptyShell(jo)) {
                AppLog.add("云控确认：拉到的车况是空壳（云端未上报）→ 不推界面")
                return false
            }
            jo.put("stale", false)
            jo.put("src", "cloud")
            // ★ 3.20.68：控车刚完 → 云端确认拉到的往往还是"控车之前"的上报（云端有延迟），
            //   而蓝牙 0x3D 可能已经读到新状态 ⇒ 30 秒内的动作态以蓝牙为准。
            overlayFreshBle(jo)
            val now = System.currentTimeMillis()
            OccupancyCache.updateFromBrief(jo)
            lastBriefJson = jo.toString()
            lastBriefAt = now
            cloudBriefOkAt = now          // 云端刚成功 → 2 分钟内以云端为准（同 doStatus）
            saveBrief(lastBriefJson)
            try { com.qinl.car.pub.CarStateGate.record(lastBriefJson, now) } catch (swE: Throwable) { AppLog.swallow("web.bridge:2057", swE) }
            push("onStatus", JSONObject().apply { put("ok", true); put("brief", jo) }.toString())
            AppLog.add(
                "云控确认：车况已推给主界面（锁车=${jo.opt("locked")} 空调=${jo.opt("air_on")} " +
                    "电量=${jo.opt("elecPercent")}）"
            )
            return true
        } catch (t: Throwable) {
            AppLog.add("云控确认：推车况给界面失败（不影响确认结论）：" + (t.message ?: t.javaClass.simpleName))
            return false
        }
    }

    /** 把缓存的那份车况推给界面；没有缓存返回 false */
    private fun pushCached(markStale: Boolean): Boolean {
        if (lastBriefJson.isBlank()) return false
        return try {
            val b = JSONObject(lastBriefJson)
            if (markStale) b.put("stale", true)
            push("onStatus", JSONObject().apply { put("ok", true); put("brief", b) }.toString())
            true
        } catch (_: Throwable) { false }
    }

    /**
     * ★★★ 3.16.70（用户 2026-10-21：「**车况获取，如果蓝牙是连接的，优先蓝牙**」）
     * —— 把直连会话解出的**蓝牙车况**推给界面。
     *
     * ## 为什么必须有这条
     *   改之前车况只有**云端**一条源（`BydLocal.brief`）：手机没网 / 车库没信号 / 云端风控
     *   ⇒ 拉不到 ⇒ 界面停在几小时前的缓存、门控判"过期"放行。
     *   而车明明就在旁边、蓝牙连着、24 个字段全都拿得到 —— 断网时等于白瞎。
     *
     * ## 语义
     *   · 只在 `BleDirectSession.isLive()`（已认证）时推 —— 未认证的连接拿不到车况帧；
     *   · 读数超过 [BLE_BRIEF_FRESH_MS] 就不推（不拿陈旧读数冒充"现在"）；
     *   · 推出去时带 `src="ble"`，前端可据此标注数据来源；
     *   · **不 return 调用方的云端流程** —— 蓝牙先给一份让界面立刻有数，
     *     云端拿到后再推一次覆盖（那时才有 `speed` 等蓝牙给不了的项）。
     *
     * @return true = 确实推了一份蓝牙车况
     */
    private fun pushBleStatus(): Boolean {
        return try {
            var j = BleDirectSession.latestBriefJson ?: ""
            var at = BleDirectSession.lastCarConditionAt
            val now = System.currentTimeMillis()
            /* ★★★ 3.26.51（用户「DK 现在拿不到 0x3D 了，全部改成蓝牙实时车况判据」）：
               0x3D 不新鲜（订阅时代车机基本不推）时，用**订阅帧实时值**构造动作态
               brief（锁位 0x32 / 熄火三源）顶上 —— 「蓝牙优先」这条路径不再整条失效，
               界面动作态（门锁/熄火）跟着 1~2Hz 实时帧走；电量等云端专属键仍由
               mergeBleBrief 以云端快照为底补齐，键缺省不覆盖。 */
            if (at <= 0L || now - at > BLE_BRIEF_FRESH_MS) {
                val live = com.qinl.car.pub.CarStateGate.liveActionBrief() ?: return false
                at = live.first
                j = live.second
            }
            if (j.isEmpty()) return false
            if (at <= 0L || now - at > BLE_BRIEF_FRESH_MS * 2) return false
            // ★★★ 3.16.88（A 方案）：**不再要求 `isLive()`**。
            //   手动控车走的是「新建连接」那条路（车机只服务一条连接 ⇒ 长连接必被踢掉），
            //   控车后车机推的 0x3D 是真值，也才刚落库；这时 `isLive()` 还是 false，
            //   旧判据会让界面整整一轮拿不到这份读数、退回云端旧缓存。
            //   判据只留「读数在新鲜窗内」—— 而 0x3D 只可能在**认证通过之后**才收得到
            //   （两条路都在认证期间把帧喂给认证会话并 return），所以任一条路写进
            //   latestBriefJson 的都是已验证链路上的真读数，不是猜的。
            if (!BleDirectSession.isLive()) {
                AppLog.add("[车况] 蓝牙读数来自刚结束的新建连接会话（长连接未 LIVE）→ 照推界面")
            }
            // ★★★ 3.20.68（用户 2026-10-30「**这些车况不能白白浪费。应该同步到首页。还有各卡片中**」）：
            //   以前这里只要云端 60 秒内成功过就 `return false` —— 蓝牙这份**当刻直连读数**
            //   被整份扔掉：刚锁完车，界面门锁还停在云端那份"未锁"，桌面卡片/通知更是一个字不更新。
            //   现在改成**字段级合并**（见 [mergeBleBrief]）：云端独有的电量/续航/里程/胎压全部保留，
            //   蓝牙只覆盖它真正读到的动作态字段 —— 也就不存在"用蓝牙盖掉 speed 造成数字跳"的老问题。
            // 同一份读数在去重窗内不重复推（前端虽按指纹跳过重绘，但每秒一次 JSON 过桥没必要）；
            // ⚠ 仍返回 **true** —— 语义是"界面此刻展示的就是这份蓝牙车况"，
            //   调用方据此不许再拿云端旧缓存盖它。
            if (j == lastBlePushJson && now - lastBlePushAt < BLE_PUSH_DEDUP_MS) return true
            lastBlePushJson = j
            lastBlePushAt = now
            val merged = mergeBleBrief(j, at) ?: return false
            push("onStatus", JSONObject().apply { put("ok", true); put("brief", JSONObject(merged)) }.toString())
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：把**蓝牙直连读数**并进当前车况快照，并让它一路流到
     * 首页 / 桌面小组件 / 通知 —— 三个出口以前只有"首页"吃到了这一份。
     *
     * ## 为什么是"合并"而不是"替换"
     *   蓝牙 0x3D 只有 7 类字段（门锁 / 上电 / 车窗 / 尾门 / 空调 / 功率档位 / 时间），
     *   电量、续航、里程、胎压、温度**它一个都没有**。整份替换 = 界面立刻变 "--"；
     *   所以必须以现有的云端快照为底，只覆盖蓝牙**真的读到**的键。
     *   （`null` 不算读到 —— 蓝牙判不出的项不写键，这里也不许拿 null 去盖云端。）
     *
     * ## 为什么**不动** `last_brief_at`
     *   那个时间戳的含义是"这份数据什么时候拿到的"。电量/续航/里程全是云端字段，
     *   时间戳一刷成 now，就等于拿几小时前的电量冒充刚读到的（显示层掩盖底层失败）。
     *   蓝牙自己的时刻单独记在 `ble_at`，需要区分的调用方读它。
     *
     * ## 冲突处理（用户问的"是不是有些同步是冲突的"）
     *   · 云端整份覆盖时 → 见 [overlayFreshBle]：30 秒内的蓝牙动作态字段**保留**，
     *     因为云端是"车机上一次上报"的缓存，物理上一定比直连读数旧；
     *   · 蓝牙合并时 → 云端字段一律不动，所以不会出现"电量在 78% 与 -- 之间跳"。
     *
     * @param bleJson 蓝牙 brief 原文（[com.qinl.car.pub.bluetooth.BleDirectSession.latestBriefJson]）
     * @param bleAt   这份读数的时刻
     * @return 合并后的完整快照 JSON；失败返回 null
     */
    private fun mergeBleBrief(bleJson: String, bleAt: Long): String? {
        return try {
            val ble = JSONObject(bleJson)
            val base = if (lastBriefJson.isBlank()) JSONObject()
            else try {
                JSONObject(lastBriefJson)
            } catch (_: Throwable) {
                JSONObject()
            }
            // 云端那份的年龄：第一次合并前记下来，之后一直带着 —— 谁都能看出
            // 「门锁是刚读的，电量是 cloud_at 那个时刻的」。
            if (base.optLong("cloud_at", 0L) <= 0L && lastBriefAt > 0L) base.put("cloud_at", lastBriefAt)
            val keys = ble.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = ble.opt(k)
                if (v == null || v == JSONObject.NULL) continue
                base.put(k, v)
            }
            base.put("src", "ble")
            base.put("ble_at", bleAt)
            base.put("merged", true)
            val s = base.toString()
            lastBriefJson = s
            try {
                briefPrefs().edit().putString("last_brief", s).apply()
            } catch (_: Throwable) {
            }
            // 桌面小组件 + 通知：读的就是 last_brief ⇒ 重渲染一次就能把蓝牙刚读到的那几项画上去。
            // ★★★ 3.20.68 省电（用户「不影响自动解锁上锁的前提下，优化省电」）：
            //   0x3D 是"变化主动推"——开关车窗 / 连续开关门的几秒里会一秒多条，且每条的
            //   windows 序列化都不同（pushBleStatus 的去重只挡"同一份 JSON"）⇒ 旧写法
            //   每条都 startService 重建通知 + 四个小组件全部重绘，都是纯显示层的白耗电。
            //   合并成 1.5s 一拍：首条照常即时排，后面的合并进来；显示最多晚 1.5s，
            //   门控 / 行程 / 落盘 / 控车路径全部保持同步不动（不影响自动解锁上锁）。
            pokeStatusUi()
            // 控车前门控要的是"刚刚真的读到过车况" —— 这份合并体里动作态字段正是蓝牙刚读的
            try { com.qinl.car.pub.CarStateGate.record(s, bleAt) } catch (swE: Throwable) { AppLog.swallow("web.bridge:2206", swE) }
            s
        } catch (t: Throwable) {
            AppLog.add("[车况] 蓝牙读数并入快照失败：" + (t.message ?: t.javaClass.simpleName))
            null
        }
    }

    /**
     * ★ 3.20.68 省电：蓝牙车况触发的「小组件 + 通知」刷新，合并成 1.5 秒一拍。
     * 只合并**显示层**刷新；门控 / 落盘 / 行程 / 控车全都不经过这里，零影响。
     */
    private val statusUiPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val statusUiFlush = Runnable {
        statusUiPending.set(false)
        // ★ 3.22.13：Application Context 优先（act 在后台/重建时可能已 detach，抛了就被吞）
        try {
            val c = com.qinl.car.pub.QinlApp.appContext ?: act.applicationContext
            com.qinl.car.pub.widget.CarWidgetProvider.updateAll(c)
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:2225", swE) }
        try { com.qinl.car.pub.BleScanService.requestNotifyRefresh() } catch (swE: Throwable) { AppLog.swallow("web.bridge:2226", swE) }
    }

    private fun pokeStatusUi() {
        if (!statusUiPending.compareAndSet(false, true)) return
        archHandler.postDelayed(statusUiFlush, 1500L)
    }

    /**
     * ★★★ 3.20.68：云端整份覆盖前，把**30 秒内的蓝牙动作态字段**补回去。
     *
     * 现场冲突（用户问的"是不是有些同步是冲突的"，这就是答案）：
     *   ① 蓝牙直连刚读到「已锁车」（0x3D 锁位=2，真值）；
     *   ② 云端 3~20 秒后返回它自己的缓存 —— 车机上一条上报还是「未锁」；
     *   ③ 界面被云端整份覆盖 ⇒ 门锁图标从"已锁"跳回"未锁"，用户以为没锁上。
     * 蓝牙直连读的是车机**此刻**状态，云端读的是"车机上次上报"，前者必然不旧于后者。
     *
     * ⚠ 只补蓝牙动作态白名单；电量/续航/里程一个都不碰（云端才是这几项的唯一来源）。
     *
     * ★ 3.22.13：实现搬到 [com.qinl.car.pub.BleBriefSink.overlayFreshBle] ——
     *   后台扫码线 / 锁屏卡云端校正也走同一套覆盖口径，三份重复实现只留一份。
     */
    private fun overlayFreshBle(brief: JSONObject) =
        com.qinl.car.pub.BleBriefSink.overlayFreshBle(brief)

    /** 蓝牙车况的可用新鲜窗（超过就不往界面推）。 */
    private val BLE_BRIEF_FRESH_MS = 30_000L

    /** 云端最近一次**成功**推送车况的时刻（0 = 本进程还没成功过）。 */
    @Volatile private var cloudBriefOkAt = 0L

    /** 云端成功后的「云端优先」窗：这段时间内不再用蓝牙覆盖界面（云端更全，含 speed）。 */
    private val BLE_CLOUD_PRIORITY_MS = 60_000L

    /** 同一份蓝牙车况的最小重复推送间隔。 */
    private val BLE_PUSH_DEDUP_MS = 5_000L

    private var lastBlePushJson: String = ""
    private var lastBlePushAt: Long = 0L

    /**
     * ★★★ 3.16.70 —— 「优先蓝牙」的收口闸：本轮界面已经拿到**蓝牙车况**了，
     * 就**不要**再拿云端缓存（可能是几小时前的）去覆盖它。
     *
     * 为什么必须收这个口：
     *   [doStatus] 有五六条"拿不到云端数据"的出口（缓存窗内 / 请求在飞 / 熔断 /
     *   登录熔断 / 无网失败），**每条都会 `pushCached(true)` 推一份旧云端缓存**。
     *   蓝牙车况刚推上去、界面刚变成"现在"，下一秒这些出口又把三小时前的缓存盖回去
     *   ⇒ 用户看到的就是"蓝牙明明连着，数字还是老的"，等于白做。
     *
     *   ⚠ 反过来也不能省：云端**真拿到**数据时仍要覆盖蓝牙那份 —— 蓝牙帧里没有
     *     `speed`，运行中判定只能靠云端。
     *
     * @return true = 已经由蓝牙顶上，调用方**直接 return** 即可（别再推缓存）
     */
    private fun bleAlreadyServed(blePushed: Boolean, why: String): Boolean {
        if (!blePushed) return false
        AppLog.add("车况：$why —— 本轮已推蓝牙车况，保持蓝牙（不回退云端旧缓存）")
        return true
    }

    /**
     * ★★★ 3.16.70 —— 云端**本轮没给数据**（空壳 / 抛出异常）时的补救：
     * 先把「云端优先」窗清零，再补推一次蓝牙车况。
     *
     * 为什么需要它：pushBleStatus() 在 doStatus 开头就调了，那时还不知道云端这一轮行不行 ——
     * 若上一轮云端成功过（60s 内），它会被优先窗挡住直接 return false。等到真发现云端
     * 回空壳/失败时，本轮就没有蓝牙车况可用了：
     *   · 空壳分支 → 界面被刷成"电量 0 / 里程 0"（看起来像车没了）；
     *   · 异常分支 → 只能推几小时前的旧缓存（stale=true），断网时数字一直不动。
     * 在这里补推一次，界面 1 秒内就切到"蓝牙现在"。
     *
     * @return true = 蓝牙已顶上（调用方别再推空壳 / 旧缓存）
     */
    private fun bleTakeOverNow(): Boolean {
        cloudBriefOkAt = 0L
        return try { pushBleStatus() } catch (_: Throwable) { false }
    }

    /** Map → JSONObject（null 要写成 JSON null，不能丢键，否则界面显示不出来"未上报"） */
    private fun putAny(o: JSONObject, k: String, v: Any?) {
        when (v) {
            null -> o.put(k, JSONObject.NULL)
            is Number, is Boolean, is String -> o.put(k, v)
            is Map<*, *> -> {
                val c = JSONObject()
                for ((kk, vv) in v) if (kk is String) putAny(c, kk, vv)
                o.put(k, c)
            }
            is Iterable<*> -> {
                val a = org.json.JSONArray()
                for (x in v) a.put(x)
                o.put(k, a)
            }
            else -> o.put(k, v.toString())
        }
    }

    /**
     * ★★★ 3.14.64：从 BydException.message 里抽出**云端原话**（唯一权威）。
     * BydCloud 抛错时 message 形如 `"<endpoint> 失败：code=224 message=<云端原话>"`。
     * 为什么必须抽出来：以前界面文案是我自己贴的标签，把用户 2026-09-26 明确否决过的
     * 「云端风控 / 限流」说法又搬了回来（用户：「比亚迪不会挡指令，你别误判了」）。
     * 云端说了什么就显示什么，不做解释。
     */
    /** ★★★ 3.20.75（用户 2026-10-31）：账号登录态失效的统一提示语。
     *   云端凭据已失效（会话被新登录顶掉 / 登录态过期）这一类，用户唯一能做的只有「重新登录」，
     *   和「密码错 / 风控 / 车端拒绝」完全不是一回事；之前散落各码、文案各异，用户看不出该去重登。 */
    private val ACCOUNT_INVALID_HINT = "本机钥匙凭据已失效，请重新扫码授权"

    private fun cloudMsgOf(e: BydException): String {
        val m = e.message ?: return ""
        val i = m.indexOf("message=")
        return if (i < 0) "" else m.substring(i + "message=".length).trim()
    }

    /** 比亚迪云的错误 → 中文人话（用户：给用户看的不要明文技术天书） */
    private fun bydFriendly(e: Throwable): String = when (e) {
        is BydLocal.NotConfigured -> e.message ?: "还没填比亚迪账号 / 车辆 VIN"
        is BydException -> when (e.code) {
            // ★★★ 3.20.75（用户 2026-10-31）：账号登录态失效 → 统一提示「账号已失效，请重新登录」。
            //   属于这一类的码：code=22（会话被新登录顶掉，BydCloud 抛）、1002/1005/1010（登录态过期、
            //   自动重登也不行）。这跟「密码错 / 风控 / 车端拒绝」是两码事——唯一出路是让用户重登账号
            //   （或重新扫码授权，扫码用户走扫码线）。之前这些码文案各异，用户不知道该去重新登录。
            in setOf("22", "1002", "1005", "1010") ->
                ACCOUNT_INVALID_HINT + "（自动恢复失败：到「蓝牙」页点「扫码授权钥匙」重新取一次）"
            // ★★★ 3.14.159（2026-10-07）：登录类失败必须给**人话** —— 别只甩 "code=14 message=…"。
            //   实证（用户 unbound-anon0002）：界面只显示那串技术字，用户当成"账号或密码错误"，
            //   于是反复改密码反复试，把 3 小时锁定期一次次续上 ⇒ 永远登不上。
            "14" -> "🔒 你的比亚迪账号已被官方锁定 3 小时（连续输错密码 3 次就会锁）。" +
                "请打开【比亚迪官方 App】点「忘记密码」重置，或用它正常登录一次来解锁。" +
                "⚠ 解锁之前请不要再反复尝试 —— 每试一次，锁定期会重新计时。"
            "1" -> {
                val cloud1 = cloudMsgOf(e)
                "账号或密码不对" + (if (cloud1.isNotEmpty()) "（比亚迪原话：「$cloud1」）" else "") +
                    " —— 请核对你平时登录【比亚迪官方 App】用的手机号和登录密码" +
                    "（注意：要的是登录密码，不是 6 位车控 PIN）。" +
                    "⚠ 连续输错会锁定账号 3 小时，确认无误再试。"
            }
            "3008" -> "比亚迪拒绝了登录：账号或密码不对 —— 到设置页核对你平时登录比亚迪 App 用的手机号 / 密码"
            // ★★★ 3.14.64（用户三连问）：224 / 2 / 226 是比亚迪云的**笼统业务码**，
            //   多来源实测至少覆盖三类原因，云端**不细分**：
            //     ① 参数/指令不被接受（OPENLID「指令不存在」、windLevel 字段名不对）；
            //     ② 车辆状态不允许（行驶中禁止远程空调 / 远程启动）；
            //     ③ 请求频次过高（连测 20+ 次后连 getStatusNow 也回 224）。
            //   ⇒ 单看 code 分不清是哪一类，所以**只摆云端原话，不做归因**。
            //   ⚠ 用户 2026-09-26 已明确纠正：「比亚迪不会挡指令，你别误判了」——
            //     不许再自己贴「云端风控 / 限流」的标签。
            "2", "224", "226" -> {
                val cloud = cloudMsgOf(e)
                "比亚迪云返回 code=${e.code}" +
                    (if (cloud.isNotEmpty()) "，云端原话：「$cloud」" else "（云端未给说明）") +
                    " —— 可能是参数/指令不被接受、车辆状态不允许，或请求太频繁；先停一会儿再试"
            }
            "283" -> "云端要求车辆熄火后才能远程关窗（code=283）—— 先熄火再关窗"
            // ★★★ 3.24.52（用户 2026-11-19 转来《腾势 App 通道接入教程》的实测错误码表）：
            //   同一套 dilinksuperappserver 网关，腾势端逐个撞出来的语义，比我们靠猜准得多。
            //   ⚠ 腾势（targetBrand=3）撞出来的结论，比亚迪（品牌 ID 不同）**大概率同义但未逐一复验**，
            //     所以文案只给「下一步该查什么」，不断言"就是 XX 错"。
            "230" -> "比亚迪云 code=230：这条请求缺参数（数据请求失败）" +
                " —— 对照诊断日志里这次请求的报文体，看少传了哪个字段；不是密码/权限问题"
            "240" -> "该功能需要车主认证（code=240）：云端不认当前身份档" +
                " —— 被授权账号最容易撞到这个。我们已自动用 identifierType=2 重发过一次，" +
                "还失败就说明这个账号在云端确实没有这项权限（去官方 App 看「授权功能」里有没有勾）"
            "242" -> "车辆授权已变更 / 本次请求云端不认（code=242）：两种常见成因 ——" +
                "① 没先过「远程控制密码」校验（对应日志里的 verifyControlPassword）；" +
                "② 身份类型用错（车主 0 / 被授权 1~2）。先确认 PIN 已填、再看重试日志"
            "246" -> "这辆车没开通这项云服务（code=246）—— 不是密码、也不是身份问题，" +
                "是车/账号侧的服务订阅没开"
            // ★★★ 2026-10-02：控车轮询到**终态失败**（controlState=2 / res∉{1,2}）——
            //   车端明确拒绝执行，云端 message 里通常带原因；重试没有意义。
            //   （原来的 "0" 分支已废弃：`/control/` 触发端点回空载荷是**受理**的正常语义，
            //     不是失败 —— 3.14.92 把它当失败属于误判，会把能用的云端解锁报成"未确认"。）
            "ctrl_failed" -> "车端拒绝执行：" +
                (e.message?.substringAfter("：", "")?.trim()?.takeIf { it.isNotEmpty() } ?: "未说明原因")
            // ★★★ 3.14.190：`code=3` 是**云端对「远程控制密码」的真实判定**（原文「密码错误，您今天还有N次机会」）。
            //   ⚠ 每个比亚迪账号的远程控制密码是**各自独立**的。实测同一台机同一天：
            //     账号 HASH_A 的 PIN 送验 ⇒ code=0 全链路通；账号 HASH_B 用 PIN_B ⇒ code=3。
            //     所以换了账号必须换成**那个账号**的密码，参照上一个账号的必然撞 3。
            //   ⚠ 输错次数用完当天会被锁 ⇒ 文案必须把「别乱试」说清楚。
            "3" -> {
                val cloud3 = cloudMsgOf(e)
                "🔑 这个账号的「远程控制密码」不对" +
                    (if (cloud3.isNotEmpty()) "（比亚迪原话：「$cloud3」）" else "") +
                    " —— 每个账号的远程控制密码是**各自独立**的，换账号后要填「这个账号」的密码" +
                    "（在官方 App 的车辆远程控制里能看到 / 修改）。" +
                    "⚠ 输错次数用完当天会被锁，确认好再试。"
            }
            // ★★★ 3.14.190：`code=780`（云端原文「控制失败，请退出App重新登录后再试」）
            //   真因 = **库里没有 PIN**，我们跳过了 `verifyControlPassword` 直接发 remoteControl，云端直接拒。
            //   实测铁证（同一台机、同一套代码、同为 idt=2）：
            //     · PIN 有值且 verify 通过 ⇒ remoteControl `code=0`（成功）
            //     · PIN 为空（日志「未配置 PIN → 跳过 PIN 校验」）⇒ remoteControl `code=780`
            //   ⇒ 云端那句「退出App重新登录」是**给官方 App 的泛化文案**，对我们没用（重登不解决问题）；
            //     正确的下一步是**到设置页把「这个账号」的远程控制密码填上**。
            "780" -> {
                "🔑 这次是**没填「远程控制密码」**就发的控车指令 —— 云端要求先通过密码校验才能控车。" +
                    "到「设置」页把**这个账号**的远程控制密码填上、保存，然后重试。" +
                    "（云端那句「退出App重新登录」不用理，它不是会话问题；" +
                    "如果这个账号本来就没设过远程控制密码，去官方 App 的远程控制里先设一个。）"
            }
            "1002", "1005", "1010" -> "登录状态过期了，已自动重登还是不行 —— 重开一次 App 试试"
            else -> {
                // ★★★ 3.20.75：任何云端错误，只要文案指向「账号/会话失效」，统一成同一句提示，
                //   不让用户去猜到底是哪一个码（BydCloud 抛的会话失效、带「请重新登录」的云端原话等都归这里）。
                val msg = e.message ?: ""
                if (msg.contains("会话已被新会话顶掉") || msg.contains("会话已失效")
                    || msg.contains("账号已失效") || msg.contains("登录态失效") || msg.contains("请重新登录")
                    || (msg.contains("token") && msg.contains("失效"))
                ) {
                    ACCOUNT_INVALID_HINT + "（到「蓝牙」页点「扫码授权钥匙」重新取一次）"
                } else {
                    "比亚迪云返回 code=${e.code}：${e.message ?: "未说明原因"}"
                }
            }
        }
        else -> FriendlyError.fromException(e)
    }

    /** 最近一次车况（brief 的 JSON 原文）；没有就是空串 */
    @Volatile
    private var lastBriefJson: String = ""

    // ★ 3.16.x：顶栏「品牌 · 车型（年份）」的 model/year 缓存（bleState 心跳每秒都推，
    //   不缓存就会每秒重 parse 一遍 lastBriefJson）。carTitleAt 初始 -1 保证冷启动
    //   loadBrief() 读回的旧 brief 也能立即解析一次。
    private var carTitleAt = -1L
    private var carTitleModel = ""
    private var carTitleYear = ""

    /** ★ 3.16.x：VIN 第 10 位 = 年款码（ISO 3779，2010 起 A–Y 跳过 I/O/Q/U/Z）。
     *  扫码线 VIN 落在 BLE_WATCH_VIN、账户线落在 BYD_VIN，两键都试；解不出返回 ""。 */
    private fun vinYearOf(): String {
        val vin = CredentialManager.get(CredentialManager.BLE_WATCH_VIN).trim()
            .ifEmpty { CredentialManager.get(CredentialManager.BYD_VIN).trim() }
            .uppercase()
        if (vin.length < 10) return ""
        val y = mapOf(
            'A' to 2010, 'B' to 2011, 'C' to 2012, 'D' to 2013, 'E' to 2014,
            'F' to 2015, 'G' to 2016, 'H' to 2017, 'J' to 2018, 'K' to 2019,
            'L' to 2020, 'M' to 2021, 'N' to 2022, 'P' to 2023, 'R' to 2024,
            'S' to 2025, 'T' to 2026, 'V' to 2027, 'W' to 2028, 'X' to 2029, 'Y' to 2030
        )[vin[9]] ?: return ""
        return y.toString()
    }

    /**
     * ★ 2026-09-30：最近一次车况刷新**失败的原因**（单行）。
     * 为什么要单独存：界面上只闪一下就没了，用户复制不到；诊断里带上它，
     * 一眼就能看到"刷新到底为什么挂"，不用再去界面截图。
     */
    @Volatile
    private var lastStatusError: String = ""

    /** 车况落盘的 prefs 与键（冷启动兜底用，只存本机，不上网） */
    private fun briefPrefs() =
        act.getSharedPreferences("qinl_runtime", android.content.Context.MODE_PRIVATE)

    private fun saveBrief(json: String) {
        try { briefPrefs().edit().putString("last_brief", json).putLong("last_brief_at", System.currentTimeMillis()).apply() }
        catch (swE: Throwable) { AppLog.swallow("web.bridge:2486", swE) }
        // ★★★ 2026-10-16（用户「再搞一个安卓卡片」）：桌面小组件与本界面**车况同源** ——
        //   App 每刷到一次车况，顺手推一次小组件重渲染（只读缓存 + RemoteViews，不联网；
        //   没有 widget 实例时内部直接返回，零开销）。
        //   ★ 3.22.13：优先用 Application Context —— 后台刷新时 act 可能已 detach，
        //   原来 `act.applicationContext` 会抛，被 catch 吞掉就只剩 SP 监听器那条脆弱通道。
        try {
            val c = com.qinl.car.pub.QinlApp.appContext ?: act.applicationContext
            com.qinl.car.pub.widget.CarWidgetProvider.updateAll(c)
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:2495", swE) }
    }

    private fun loadBrief(): String {
        val s = try { briefPrefs().getString("last_brief", "") ?: "" } catch (_: Throwable) { "" }
        if (s.isBlank()) return s
        // ★ 3.24.64：冷启动第一屏就要对 —— 盘上若存着被裸 put 压成字符串的
        //   tires / doors / windows，这里先还原成数组再交给界面/卡片。
        return try {
            val o = JSONObject(s)
            com.qinl.car.pub.BleBriefSink.heal(o)
            o.toString()
        } catch (_: Throwable) { s }
    }

    /**
     * ★★★ 2026-10-01（F2 修复）：清掉**与"哪辆车"绑定的全部缓存**。
     *
     * 为什么必须存在这个方法：
     *   [status] 的设计是"先回缓存、缓存新鲜就一次云都不打"（`:444` 冷启动 `loadBrief()`、
     *   `:456` 命中缓存直接 `pushCached()` 返回）。这个设计本身是对的（省流量、秒出数据），
     *   但它**默认了"缓存永远属于当前账号当前这辆车"**。
     *   换账号 / 换 VIN 会打破这个前提：旧缓存被当成新账号的数据推给界面 ——
     *   至少 8~20 秒显示上一个账号的车；若新账号取数失败，则**无限期**显示旧车
     *   （车牌 / 电量 / 门锁状态），且界面没有任何提示。
     *
     * 清的东西（少一样都会漏）：
     *   · `lastBriefJson`  —— 内存里的车况原文（pushCached / briefBool 都读它）
     *   · `last_brief`     —— 磁盘兜底（不清的话下次冷启动 `loadBrief()` 又把它读回来）
     *   · `lastBriefAt` / `lastFetchAt` —— 刷新节流闸的时间基准，不清会连带把新账号的首次刷新挡掉
     *   · `statusBackoff*` —— 上一辆车触发的 224 熔断窗口，不该由新账号继承
     *   · `lastStatusError` —— 上一辆车的失败原因，留着会误导诊断
     *   · `OccupancyCache` —— 上一辆车的座椅占用；不清会拿"旧车有人"去拦新车的自动锁车
     */
    private fun resetVehicleCache() {
        lastBriefJson = ""
        lastBriefAt = 0L
        // ★ 3.15.29：控车前门控的缓存与车况缓存同寿 —— 换账号/换车必须一起清，
        //   否则会拿"上一辆车"的状态去判"这一辆车要不要控"。
        try { com.qinl.car.pub.CarStateGate.clear() } catch (swE: Throwable) { AppLog.swallow("web.bridge:2534", swE) }
        lastFetchAt = 0L
        lastStatusError = ""
        statusBackoffMs = 0L
        statusBackoffUntil = 0L
        // ★ 审查报告6-3（3.26.207）：换账号/换车只清了 224 熔断，漏了「拿不到数据」退避
        //   —— 旧车压出的 emptyBackoffUntil（最长几分钟）会把**新账号/新车**的车况请求
        //   一并挡住，界面干等没有报错。
        emptyBackoffMs = 0L
        emptyBackoffUntil = 0L
        try {
            briefPrefs().edit().remove("last_brief").remove("last_brief_at").apply()
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:2541", swE) }
        try { OccupancyCache.clear() } catch (swE: Throwable) { AppLog.swallow("web.bridge:2542", swE) }
        // ★★★ 2026-12-07（换账号/换车串图修复）：车型图缓存是全局 KV，不按账号隔离，
        //   原 resetVehicleCache 清了车牌/电量/门控却漏了车型图 ⇒ 换号后 widget 仍显示
        //   上一个账号的车模图。这里连 URL 源（CarImageStore）和 widget 位图副本一起清；
        //   同时让新账号重新获得一次车型图补拉机会（clear 内重置 backfillTried）。
        try { com.qinl.car.pub.CarImageStore.clear() } catch (swE: Throwable) { AppLog.swallow("web.bridge:2543", swE) }
        try { com.qinl.car.pub.widget.CarWidgetProvider.clearCarImageCache(act.applicationContext) } catch (swE: Throwable) { AppLog.swallow("web.bridge:2544", swE) }
    }

    /**
     * 作废本机的蓝牙钥匙材料（换账号 / 换 VIN 时清掉旧的钥匙材料）。
     *
     * 什么时候用：**换账号**或**换 VIN** 时。蓝牙 dk（密钥）是账号+车辆绑定的 ——
     * 留着上一把只会让新账号的蓝牙默默连不上，而界面看不出原因（"有钥匙"其实连不动车）。
     * 清掉之后由「登录后自动准备」按新账号重新备料（见 [BydLoginKeyFetch]）——
     * 用户什么都不用做；只有在没网等情况下才需要手动点一次「蓝牙直连 · 一键准备」。
     *
     * ⚠ 反复清空是安全的：清完的那一刻蓝牙通道只是"未就绪"，云端控车不受任何影响。
     *
     * @param clearMac 换车时传 true —— 车机 MAC 属于上一辆车，必须一起清，否则会去扫前一辆车。
     */
    private fun clearBleKeyMaterial(clearMac: Boolean) {
        try {
            CredentialManager.put(CredentialManager.BLE_KA_KEY, "")
            CredentialManager.put(CredentialManager.BLE_KD_KEY, "")
            CredentialManager.put(CredentialManager.BLE_DK_KEY, "")
            CredentialManager.put(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "")
            CredentialManager.put(BleRuntime.KEY_SRC, "")
            // ★★★ 3.15.13（交接文档 §6.2）：**uid11 首选键也要清** —— 它是「挖号」挖来的，
            //   属于**上一账号 + 上一辆车**。不清的话换到号不同的车会拿旧号去握手（跨账号脏值）。
            //   清掉后由「登录后自动准备」按新账号重新挖（见 saveConfig 的自动准备调用）。
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE, "")
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE_CANDS, "")
            if (clearMac) CredentialManager.put(CredentialManager.BLE_TARGET_MAC, "")
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:2570", swE) }
    }

    /**
     * 空壳判定：电量 0 + 里程 0 + 不在线 ⇒ 这不是"车没电没跑过"，
     * 是**云端压根没给数**（触发后车机没上报，回的是 114 字段全 0 的壳）。
     * 判据故意取得很粗：真车不可能同时满足这三条。
     */
    private fun isEmptyShell(b: JSONObject): Boolean = com.qinl.car.pub.BriefJudge.isEmptyShell(b)

    /** 从缓存的车况里取一个布尔字段；取不到返回 null（不猜） */
    private fun briefBool(key: String): Boolean? {
        if (lastBriefJson.isBlank()) return null
        return try {
            val o = JSONObject(lastBriefJson)
            if (o.isNull(key)) null else o.optBoolean(key)
        } catch (_: Throwable) { null }
    }



    /**
     * 车辆能耗（电耗 / 油耗）→ 前端 `window.Q.onEnergy`。
     *
     * ★ 3.15.17（#226「充电记录 / 加油记录」）：数据源见 [BydLocal.energy]
     *   （`/vehicleInfo/vehicle/getEnergyConsumption`）。
     *
     * ★★★ 3.15.19（#226，用户 2026-10-10：「…这个近7天趋势。报错的。」）：
     *   **该端点实测回 HTTP 404（路径不存在）** —— 车云域 `/vehicleInfo/vehicle/` 下也没有能耗路径。
     *   ⇒ 策略改为：探到一次 404 就置 [CredentialManager.ENERGY_UNSUPPORTED]，
     *     **此后一个请求都不再发**，回 `unsupported:true` 让前端把整块卡片隐藏（不留报错）。
     *   与「不猜端点」一致：不去试别的路径，直接承认拿不到。
     *
     * 三件必须守住的：
     *   ① **异步 + push** —— `@JavascriptInterface` 里同步 `runBlocking` 会卡死 WebView 的 JS 线程；
     *   ② **失败要说清** —— 接口层把"该车型不支持 / 没登录 / 网络失败"分开报，别让用户面对空白；
     *   ③ **不进轮询** —— 这是新增的云端请求，只在用户主动进「行程」页时按需拉一次。
     *
     * @param powerType "0"=纯电视图 / "1"=燃油视图 / "2"=混动合并；空则按 "2"（最通用）
     */
    @JavascriptInterface
    fun energy(powerType: String?) {
        scope.launch {
            val pt = powerType?.trim().orEmpty().ifEmpty { "2" }
            val out = JSONObject()
            // ★★★ 3.15.19（#226）：本机已确认该端点不存在（404）⇒ 连请求都不发。
            if (CredentialManager.get(CredentialManager.ENERGY_UNSUPPORTED) == "1") {
                out.put("ok", false).put("unsupported", true).put("powerType", pt)
                push("onEnergy", out.toString())
                return@launch
            }
            try {
                val m = withContext(Dispatchers.IO) { BydLocal.energy(pt) }
                if (m.isNullOrEmpty()) {
                    out.put("ok", false).put("msg", "云端没有返回能耗数据（该车型可能不支持）")
                    AppLog.add("[能耗] 空响应（powerType=$pt）")
                } else {
                    // 原始字段名进运行日志：云端键名若与预期不同，靠这一行就能核对出来（量小）
                    AppLog.add("[能耗] powerType=$pt 字段=" + m.keys.sorted().joinToString(","))
                    out.put("ok", true).put("data", JSONObject(m))
                }
            } catch (e: Throwable) {
                val msg = bydFriendly(e)
                out.put("ok", false).put("msg", msg)
                // ★★★ 3.15.19（#226）：404 = 路径不存在（不是"暂时失败"）⇒ 记住并停用，
                //   否则每次刷新都会把那条 404 报错糊到用户脸上。
                val gone = (e is BydException && e.code == "404") || msg.contains("HTTP 404")
                if (gone) {
                    CredentialManager.put(CredentialManager.ENERGY_UNSUPPORTED, "1")
                    out.put("unsupported", true)
                    AppLog.add("[能耗] 端点不存在（HTTP 404）⇒ 已停用本功能、此后不再请求（清数据可重试）")
                } else {
                    AppLog.add("[能耗] 取失败（powerType=$pt）：" + msg.take(80))
                }
            }
            out.put("powerType", pt)
            push("onEnergy", out.toString())
        }
    }

    // ──────────── 地理围栏（车辆位置 + 围栏抑制，分级短路链第 2 级） ────────────

    /**
     * ★★★ 车辆位置：账号域 `/vehicleInfo/gps/locationRequestService`（图上"车机上报坐标"）。
     *   异步 + push，绝不阻塞 WebView 的 JS 线程。
     *   ⚠ DEX 只暴露了端点路径、未暴露响应字段名 ⇒ 这里把**原始字段名**打进日志并
     *     原样透传给前端（前端做多字段名兼容解析）。实机一测即可据日志核对真实键名。
     */
    @JavascriptInterface
    fun vehicleLocation() {
        // ★★★ 2026-12-02：手动同步统一走 LocationScheduler（门禁/判挪位/退避/fail-open 一套逻辑）。
        //   force=true 忽略冷却与"在车边"门禁 —— 用户主动点按钮要看；手动模式保证推回结果，
        //   不会停在"正在同步…"。调度器内部异步执行并 push onVehicleLocation / onGeoFence。
        com.qinl.car.pub.LocationScheduler.pull(com.qinl.car.pub.LocationScheduler.R_MANUAL, force = true)
    }

    /**
     * 读围栏配置 + 当前状态（同步，零耗时：只读 SharedPreferences）。
     * ★ 2026-12-02 v1082：进页面读围栏时，先用手机缓存位置按真实距离校正 outside
     *   （GMS 广播可能没来 / 被吞，导致离车几公里还显示「围栏内」）。校正本身是读缓存
     *   + 一次球面距离计算，零额外定位；若状态翻转，异步补一次 sync 让采集停/恢复跟上，
     *   并推一帧围栏快照刷新胶囊。
     */
    @JavascriptInterface
    fun geoFence(): String = try {
        val flipped = com.qinl.car.pub.GeoFence.reconcileOutsideByDistance(act)
        if (flipped) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    try { com.qinl.car.pub.AutoPause.sync(act, "围栏距离校正") } catch (_: Throwable) {}
                }
                push("onGeoFence", com.qinl.car.pub.GeoFence.snapshot(act).toString())
            }
        }
        com.qinl.car.pub.GeoFence.snapshot(act).toString()
    } catch (t: Throwable) {
        JSONObject().put("error", t.message ?: "geoFence failed").toString()
    }

    /**
     * 写围栏配置（开关 / 半径 / 中心坐标）。前端整表提交。
     *   改完立即重注册围栏并重新走一次 AutoPause.sync（开关/半径变了判定要跟着变）。
     */
    @JavascriptInterface
    fun geoFenceSet(jsonStr: String): String = try {
        val o = JSONObject(jsonStr.ifBlank { "{}" })
        val gf = com.qinl.car.pub.GeoFence
        if (o.has("on")) gf.setOn(act, o.optBoolean("on", false))
        if (o.has("radius")) gf.setRadius(act, o.optInt("radius", gf.DEF_RADIUS))
        if (o.has("lat") && o.has("lng")) {
            val lat = o.optDouble("lat", Double.NaN)
            val lng = o.optDouble("lng", Double.NaN)
            if (!lat.isNaN() && !lng.isNaN()) {
                val src = o.optString("centerSrc", "car")
                gf.setCenter(act, lat, lng, o.optLong("locTime", 0L), src)
                AppLog.add("[围栏] 中心已设 lat=$lat lng=$lng src=$src")
            }
        }
        if (o.has("clear") && o.optBoolean("clear")) gf.clear(act)
        // 改配置后：重注册围栏 + 重判停采（IO 线程，避免阻塞 JS）
        scope.launch {
            withContext(Dispatchers.IO) {
                if (gf.on(act)) gf.register(act) else gf.unregister(act)
                // ★ v1085：开关/改配置后先用手机缓存位置按真实距离校正 outside 状态位
                //   （GMS 注册可能失败、广播不来），让胶囊显示与停采判定都立刻反映真实远近。
                try { gf.reconcileOutsideByDistance(act) } catch (_: Throwable) {}
                try { com.qinl.car.pub.AutoPause.sync(act, "改地理围栏配置") } catch (_: Throwable) {}
            }
            push("onGeoFence", gf.snapshot(act).toString())
        }
        gf.snapshot(act).toString()
    } catch (t: Throwable) {
        JSONObject().put("ok", false).put("msg", "保存失败：" + (t.message ?: t.javaClass.simpleName)).toString()
    }

    /** 手动重注册围栏（拿到车机坐标后 / GMS 状态变化时）。 */
    @JavascriptInterface
    fun geoFenceRegister() {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                if (com.qinl.car.pub.GeoFence.on(act)) com.qinl.car.pub.GeoFence.register(act)
                else { com.qinl.car.pub.GeoFence.unregister(act); false }
            }
            push("onGeoFence", com.qinl.car.pub.GeoFence.snapshot(act).put("registered", ok).toString())
        }
    }

    /**
     * 云端车辆定位 → 前端 `window.Q.onGps`。
     *
     * ★ 3.26.158（用户 2026-12-07「先把云端位置正常显示」）：数据源见 [BydLocal.gps]
     *   （`/vehicleInfo/gps/locationRequestService`，中国区单请求）。
     *   ① 异步 + push（同 [energy]：同步 runBlocking 会卡死 WebView JS 线程）；
     *   ② **不进轮询** —— 只在用户主动点「查询位置」时按需拉一次，定位是车上报，云端可能要等几秒；
     *   ③ 失败如实报 —— 车库无卫星（6051）是暂态，不落盘停用（与能耗 404 永久停用不同性质）。
     */
    @JavascriptInterface
    fun gps() {
        scope.launch {
            val out = JSONObject()
            /* ★★★ 3.26.200（用户 2026-12-11「扫码域不能获取定位，点获取位置就提醒登录账户」）：
               定位接口 `/vehicleInfo/gps/locationRequestService` 是**账户域专属**（BydLocal.gps），
               扫码（watch）域根本没有车辆定位接口 —— WatchCloud.CMDS 全表只有控车指令，
               连 vehicleInfo 一族都没有。扫码用户点「获取位置」原先只会撞出
               「还没填比亚迪账号 / 密码」，没头没脑。这里前置拦下，直接告知登录账户。 */
            if (!com.qinl.car.pub.cloud.CloudRoute.hasAccount()) {
                out.put("ok", false)
                    .put("msg", "扫码授权通道没有车辆定位能力。请先登录比亚迪账户，再获取位置。")
                AppLog.add("[定位] 扫码用户点获取位置 → 前置提示登录账户（watch 域无 GPS 接口，账户域专属 locationRequestService）")
                push("onGps", out.toString())
                return@launch
            }
            try {
                // ★ 收敛（见 VehicleLocation）：账号/watch 通道选择与去重缓存上移唯一内核。
                //   force=true —— 用户主动点「查询位置」要最新坐标，跳过去重窗。
                //   返回原始 Map，下面的拍平 + 逆地理逻辑保持官方 170 原样不动。
                val m = withContext(Dispatchers.IO) { com.qinl.car.pub.VehicleLocation.fetch(force = true) }
                // pybyd_china GpsInfo 同款语义：云端把字段嵌在 data 里，拍平给前端
                val flat = linkedMapOf<String, Any?>()
                for ((k, v) in m) if (v != null && k != "data") flat[k.toString()] = v
                (m["data"] as? Map<*, *>)?.forEach { (k, v) -> if (v != null) flat[k.toString()] = v }
                if (flat.isEmpty()) {
                    out.put("ok", false).put("msg", "云端没有返回定位数据（车辆可能停在无卫星处，稍后再试）")
                    AppLog.add("[定位] 空响应（顶层键=" + m.keys.sorted().joinToString(",") + "）")
                } else {
                    // 原始字段名进运行日志：键名若与预期不同，靠这一行核对
                    AppLog.add("[定位] 字段=" + flat.keys.sorted().joinToString(","))
                    out.put("ok", true).put("data", JSONObject(flat))
                    /* ★★★ 3.26.185 口径翻转（QL-20261210-021「定位偏差严重」，2026-12-10 定案）：
                       云端坐标 = **GCJ02**（12-08「WGS84 定案」判错——当时只看「转换点落在
                       恒大御景天下楼群内」，小区极大偏 286m 依然落楼群内，分辨率不足；
                       今天用户坐在车里实测：云端原始直画正落珠江大道车上（手机定位=真值），
                       wgs2gcj 后的点落东南 286m 空地=高德红 pin=用户报的偏差）。
                       系统 Geocoder 后端就是 GCJ-02 口径 ⇒ **原始坐标直接查**，不再任何转换；
                       仅当结果为空时才回退 wgs2gcj 重查一次（防极少数 WGS 口径后端）。 */
                    // ★ 3.26.194：定位时刻+云端地址进留痕 ——「地址文本 ≠ 地图落点」类工单靠这行定案：
                    //   云端addr与坐标不同步=云端缓存旧地址（治根=弃云端addr走本地逆地理）；
                    //   两者一致但地图偏=车端定位漂/旧。fixAt 新鲜度一眼判坐标新旧。
                    val fixTs = flat["gpsTimeStamp"] ?: flat["gps_timestamp"]
                    val fixAgeS = (fixTs as? Number)?.let {
                        ((System.currentTimeMillis() - (if (it.toLong() < 1e12) it.toLong() * 1000 else it.toLong())) / 1000)
                    }
                    AppLog.add("[定位] 值 GCJ=${flat["latitude"]},${flat["longitude"]} fixAt=$fixTs" +
                        (fixAgeS?.let { "（${if (it < 90) "刚刚" else "${it / 60}分钟前"}）" } ?: "") +
                        " cloudAddr=" + (flat["address"] ?: flat["addr"] ?: flat["addrName"] ?: flat["positionName"] ?: "无"))
                    val gLat = flat["latitude"]?.let { (it as? Number)?.toDouble() ?: (it as? String)?.toDoubleOrNull() }
                    val gLng = flat["longitude"]?.let { (it as? Number)?.toDouble() ?: (it as? String)?.toDoubleOrNull() }
                    if (gLat != null && gLng != null && gLat != 0.0 && gLng != 0.0) {
                        /* ★★★ 3.26.202 口径自适应（工单「定位文字地址偏东北500米左右」）：
                           3.26.185 写死「Geocoder=GCJ02 直查」只对国产无 GMS ROM 成立；
                           GMS 设备后端=Google（WGS84 口径），GCJ02 直查=地址偏 Δ（该用户≈东北500m）。
                           ① 主口径按设备判（GMS→先 gcj2wgs 转 WGS84 再查；无 GMS→GCJ02 直查）；
                           ② 主口径查空才换另一口径重查 —— 旧回退 wgs2gcj 方向写反（WGS84 口径
                              需要的是 g−Δ，回退却给 g+Δ，偏 2Δ≈1km），删。
                           ③ 口径判据 + 命中情况全进日志，诊断包可实锤（若仍有设备偏 500m，
                              说明该机「有 GMS 但 Geocoder 走厂商高德后端」，判据翻车，日志两行定位）。 */
                        val gms = geocoderIsWgs84(act)
                        var addr = withContext(Dispatchers.IO) {
                            if (gms) { val (wLat, wLng) = gcj2wgs(gLat, gLng); geoResolve(wLat, wLng) }
                            else geoResolve(gLat, gLng)
                        }
                        if (addr.isEmpty()) {
                            addr = withContext(Dispatchers.IO) {
                                if (gms) geoResolve(gLat, gLng)
                                else { val (wLat, wLng) = wgs2gcj(gLat, gLng); geoResolve(wLat, wLng) }
                            }
                            AppLog.add("[定位] 主口径${if (gms) "WGS84" else "GCJ02"}查空 → 换${if (gms) "GCJ02直查" else "wgs2gcj"}重查" +
                                (if (addr.isNotEmpty()) " 命中" else " 仍空"))
                        }
                        AppLog.add(
                            "[定位] 逆地理 口径=${if (gms) "WGS84(GMS→gcj2wgs)" else "GCJ02(直查)"} " +
                                "原始=$gLat,$gLng → " +
                                if (addr.isEmpty()) "空（前端显短坐标）" else addr
                        )
                        if (addr.isNotEmpty()) out.put("geoAddr", addr)
                    }
                }
            } catch (e: Throwable) {
                val msg = bydFriendly(e)
                out.put("ok", false).put("msg", msg)
                AppLog.add("[定位] 取失败：" + msg.take(80))
            }
            push("onGps", out.toString())
        }
    }

    /** ★ 3.26.178：WGS84 → GCJ-02（eviltransform 正向，含椭球归一化；与 app.js 的 wgs2gcj 同式）。
     *  境内才转，境外原样返回。★ 3.26.185 起云端已是 GCJ02，本函数只作 Geocoder 空结果的
     *  WGS 口径后端回退，不再是主链路。 */
    private fun wgs2gcj(lat: Double, lng: Double): Pair<Double, Double> {
        if (lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271) return lat to lng
        fun tLat(x: Double, y: Double): Double {
            var r = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x))
            r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0
            r += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
            r += (160.0 * Math.sin(x / 12.0 * Math.PI) + 320.0 * Math.sin(x * Math.PI / 30.0)) * 2.0 / 3.0
            return r
        }
        fun tLng(x: Double, y: Double): Double {
            var r = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x))
            r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0
            r += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
            r += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x * Math.PI / 30.0)) * 2.0 / 3.0
            return r
        }
        val a = 6378245.0
        val ee = 0.00669342162296594323
        val radLat = lat / 180.0 * Math.PI
        val magic = 1 - ee * Math.sin(radLat) * Math.sin(radLat)
        val sq = Math.sqrt(magic)
        val dLat = tLat(lng - 105.0, lat - 35.0) * 180.0 / ((a * (1 - ee)) / (magic * sq) * Math.PI)
        val dLng = tLng(lng - 105.0, lat - 35.0) * 180.0 / (a / sq * Math.cos(radLat) * Math.PI)
        return (lat + dLat) to (lng + dLng)
    }

    /** ★ 3.26.202：GCJ-02 → WGS84 —— 对 [wgs2gcj] 做牛顿迭代反解（2 轮，残差 <0.1m）。
     *  GMS 设备的 Geocoder 是 WGS84 口径，查地址前用本函数对齐口径。
     *  不用「固定减 Δ」近似：Δ 随地点非线性变化，固定值误差可达上百米。 */
    private fun gcj2wgs(lat: Double, lng: Double): Pair<Double, Double> {
        if (lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271) return lat to lng
        var wLat = lat
        var wLng = lng
        repeat(2) {
            val (cLat, cLng) = wgs2gcj(wLat, wLng)
            wLat += lat - cLat
            wLng += lng - cLng
        }
        return wLat to wLng
    }

    /** ★ 3.26.185：GCJ-02 → BD-09（百度在国测坐标上再叠一层偏移）。云端坐标已是 GCJ02，
     *  本地转好 + 声明 bd09ll，不依赖百度各版本对 coord_type 的处理（实测版本差异可达 1.5km）。 */
    private fun gcj2bd09(lat: Double, lng: Double): Pair<Double, Double> {
        val x = lng
        val y = lat
        val z = Math.sqrt(x * x + y * y) + 0.00002 * Math.sin(y * Math.PI * 3000.0 / 180.0)
        val t = Math.atan2(y, x) + 0.000003 * Math.cos(x * Math.PI * 3000.0 / 180.0)
        return (z * Math.sin(t) + 0.006) to (z * Math.cos(t) + 0.0065)
    }

    /** 坐标拼进 URI 用：固定 6 位小数（避免 Double 默认长尾）。 */
    private fun fmt6(v: Double): String = String.format(java.util.Locale.US, "%.6f", v)

    /** ★ 3.26.165：系统 Geocoder 逆地理。地址裁到「县/区/旗」起（对齐官方 App 显示口径）。 */
    private fun geoResolve(lat: Double, lng: Double): String = try {
        val list = android.location.Geocoder(act, java.util.Locale.CHINA).getFromLocation(lat, lng, 1)
        if (list.isNullOrEmpty()) "" else trimGeoAddr(list[0])
    } catch (_: Throwable) {
        ""
    }

    /** Geocoder 结果裁剪：从「县/区/旗」开始截，保留镇/街道/路/POI；行卡一行放不下，越短越好。 */
    private fun trimGeoAddr(a: android.location.Address): String {
        val lines = try {
            (0..a.maxAddressLineIndex).mapNotNull { a.getAddressLine(it) }.joinToString("").trim()
        } catch (_: Throwable) { "" }
        if (lines.isNotEmpty()) {
            val county = Regex("([\\u4e00-\\u9fa5]{1,10}(?:县|区|旗))").find(lines)?.range?.first
            if (county != null && county > 0) return lines.substring(county).trim()
            val city = (a.locality ?: "").trim()
            val ci = if (city.isNotEmpty()) lines.indexOf(city) else -1
            if (ci > 0) return lines.substring(ci).trim()
            return lines
        }
        val county = (a.subAdminArea ?: "").trim()
        val city = (a.locality ?: "").trim()
        val parts = mutableListOf<String>()
        for (v in listOf(county.ifBlank { city }, a.subLocality, a.thoroughfare, a.featureName)) {
            val t = (v ?: "").trim()
            if (t.isEmpty()) continue
            if (parts.none { it == t || it.contains(t) || t.contains(it) }) parts.add(t)
        }
        return parts.joinToString("")
    }

    /**
     * 用系统浏览器打开外部链接（地图等）—— WebView 内 target=_blank 不响应，走原生。
     * ★ 3.26.158：位置卡「打开地图」用。只放行 http/https。
     */
    @JavascriptInterface
    fun openUrl(url: String?) {
        val u = url?.trim() ?: return
        if (!u.startsWith("http://") && !u.startsWith("https://")) return
        try {
            act.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u)))
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:2744", swE) }
    }

    /**
     * ★ 3.26.162（用户「用现成的地图，别自己画」）：App 内打开地图。
     * 高德官方 regeo/marker 页（uri.amap.com 302 → ditu.amap.com/regeo，免 key，
     * 自带完整地图 UI + 该坐标的官方地址文字）。为什么不用 iframe：
     * 主 WebView 的 shouldOverrideUrlLoading 会把 https 导航全部外跳（安全审计 3.14.73），
     * iframe 加载必被顶到系统浏览器 —— 所以用独立 Dialog + WebView 承载。
     * 返回键 / 点外部关闭，关闭时销毁内嵌 WebView。
     */
    @JavascriptInterface
    fun openMap(url: String?) {
        val u = url?.trim() ?: return
        if (!u.startsWith("https://")) return
        act.runOnUiThread {
            try {
                val wv = android.webkit.WebView(act)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.useWideViewPort = true
                wv.settings.loadWithOverviewMode = true
                wv.webViewClient = object : android.webkit.WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: android.webkit.WebView?, link: String?): Boolean {
                        val l = link ?: return false
                        /* ★ 3.26.167：页内 http(s) 自己加载；非 http(s) scheme（高德页里的
                           「打开App导航」按钮发 amapuri:// / androidamap://）→ 拉本机地图 App。
                           以前恒 false = scheme 也让 WebView 自己加载 = 没人接 = 点了没反应。 */
                        if (l.startsWith("http://") || l.startsWith("https://")) return false
                        return try {
                            act.startActivity(
                                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(l))
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            true
                        } catch (_: Throwable) {
                            true // 没人接收也吞掉，避免 WebView 加载 scheme 白屏
                        }
                    }
                }
                val dlg = android.app.Dialog(act)
                dlg.addContentView(
                    wv,
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                dlg.window?.setLayout(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
                dlg.setCancelable(true)
                dlg.setOnDismissListener { wv.destroy() }
                dlg.show()
                wv.loadUrl(u)
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:2800", swE) }
        }
    }

    /**
     * ★ 3.26.165（参照 BYD·云钥 GpsRuntime.openMap）：优先拉起**本机已装**的高德/百度地图 App
     * —— 导航/卫星/搜索全是真地图能力，不内嵌 SDK、不开网页。都没装返回 ok=false，
     * 前端回退 [openMap]（WebView 弹层高德官方页）。
     * 坐标口径（★ 3.26.185 翻转）：云端 = **GCJ02**（用户坐车里实测 + 卫星瓦片复验定案），
     * 转换全部收回本机，不把口径责任交给地图 App：
     *  · 高德 `dev=0` 官方语义 = 坐标「已经国测加密（GCJ-02），不用再转」⇒ 与云端口径正好吻合，
     *    **直传原始坐标**（3.26.178 的 wgs2gcj 前置是双重转换，偏 ~286m，已删）。
     *  · 百度 `coord_type` 在部分版本被忽略或误判（实测偏 0.9~1.5km）⇒ 本地 gcj2bd09 + bd09ll 最稳。
     */
    @JavascriptInterface
    fun openMapApp(lat: Double, lng: Double, label: String?): String {
        val out = JSONObject()
        if (lat == 0.0 || lng == 0.0) return out.put("ok", false).put("error", "没有可用位置").toString()
        val title = android.net.Uri.encode((label ?: "").ifBlank { "车辆位置" })
        /* ★★★ 3.26.185 口径翻转：云端坐标 = **GCJ02**（用户坐车里实测 + 卫星瓦片复验，
           详见 app.js COORD_WGS=false 注释）。12-08「WGS84 定案」判错——小区极大，
           偏 286m 依然落楼群内，分辨率不足；今天人在车里，云端原始直画正落珠江大道车上，
           wgs2gcj 后的点落东南 286m 空地 = 用户报的偏差。现在高德 dev=0 直传原始坐标。 */
        val gaLat = lat
        val gaLng = lng
        /* ★★★ 3.26.184 根修（用户 2026-12-10「高德上显示的定位也不对，好像是反着来了」）：
           **3.26.167 的 commit message 声称「viewMap→route」，实际 diff 只改了 WebView 外跳——
           amapuri route 从未落地**（git show b064ac0 核实），openMapApp 一直是已弃用的
           androidamap://viewMap。新版高德对 viewMap 的行为不可控：可能只打开地图主页
           **显示用户自己的定位、不落车辆 pin** —— 用户看到「定位不对、反着来了」，
           实际是看到的人的位置不是车的位置。云服务器真值（2026-12-10）核实云端坐标
           没反（36.458,103.698 = 兰州）、wgs2gcj 公式正确（12-08 卫星瓦片定案），
           病灶只在 URI。
           现在：主路 amapuri://route（新版高德注册的 scheme，直接进导航路线规划，
           起点=我的位置，终点=车辆，mode=car）；兜底 androidamap://route（老格式 route，
           老版本高德）；再兜底 androidamap://viewMap（最老的查看 API）；全失败回退
           前端 WebView 弹层。route 的坐标参数 dev=0（我们传的已是 GCJ02）。
           ⚠ 经验教训：commit message 与实际 diff 必须核对（-S 搜索 + show diff），
             「声称改了」不等于「改了」——这次就是被 message 骗了三天。 */
        val gaoRoute = android.net.Uri.parse(
            "amapuri://route?sourceApplication=qinlcar&dlat=${fmt6(gaLat)}&dlon=${fmt6(gaLng)}" +
                "&dname=$title&dev=0&t=0"
        )
        val gaoRouteOld = android.net.Uri.parse(
            "androidamap://route?sourceApplication=qinlcar&dlat=${fmt6(gaLat)}&dlon=${fmt6(gaLng)}" +
                "&dname=$title&dev=0&t=0"
        )
        val gaoView = android.net.Uri.parse(
            "androidamap://viewMap?sourceApplication=qinlcar&poiname=$title&lat=${fmt6(gaLat)}&lon=${fmt6(gaLng)}&dev=0"
        )
        val (bdLat, bdLng) = gcj2bd09(lat, lng)
        val baiUri = android.net.Uri.parse(
            "baidumap://map/direction?destination=${fmt6(bdLat)},${fmt6(bdLng)}" +
                "&destination_name=$title&mode=driving&coord_type=bd09ll&src=com.qinl.car.pub"
        )
        /* ★ 3.26.166：Android 11+ 包可见性（<queries> 已在 manifest 声明）。探测结果只当
           **优先级**不当硬门 —— 个别 ROM 的 queries 仍可能失效，而 startActivity 的 scheme
           解析由系统完成、不受可见性限制 ⇒ 探测不到的高德/百度也兜底各试一次。 */
        val seenG = pkgInstalled("com.autonavi.minimap")
        val seenB = pkgInstalled("com.baidu.BaiduMap")
        /* 高德按「新版 route → 老版 route → viewMap」依次兜底（3.26.184，见上方注释）；
           百度 direction 直接进驾车路线规划。探测结果只定先后，探测不到也全试一遍。 */
        val gaoUris = listOf("gaode" to gaoRoute, "gaode" to gaoRouteOld, "gaode" to gaoView)
        val order = mutableListOf<Pair<String, android.net.Uri>>()
        if (seenG) order.addAll(gaoUris)
        if (seenB) order.add("baidu" to baiUri)
        if (!seenG) order.addAll(gaoUris)
        if (!seenB) order.add("baidu" to baiUri)
        var lastErr = ""
        for ((app, uri) in order) {
            try {
                act.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return out.put("ok", true).put("app", app).toString()
            } catch (t: Throwable) {
                lastErr = t.message ?: t.javaClass.simpleName
            }
        }
        return out.put("ok", false).put("error", "地图打开失败：" + lastErr).toString()
    }

    private fun pkgInstalled(pkg: String): Boolean = try {
        act.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * ★★★ 3.26.169：app.js onStatus 每轮把 brief 喂给原生 —— 充电通知的第二喂数点
     * （第一点在云端轮询落盘处）。原生 ChargeNotif 内部按档位变化去重，重复喂无害。
     */
    @JavascriptInterface
    fun chargeNotif(briefJson: String?) {
        try {
            val b = JSONObject(briefJson ?: return)
            com.qinl.car.pub.ChargeNotif.check(act, b)
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:2863", swE) }
    }

    /**
     * 读出本机运行日志（给设置页「读取 / 复制」用）。
     *
     * ★ 本地化：日志落在 App 私有目录；默认**完全不出手机**，
     *   只有用户在设置页点「上传日志」时才发出去一次（见 [logUploadNow]）。
     * ★ 后端能力预留：界面入口已删（app.js 有说明），勿删。
     */
    /**
     * ★★★ 3.21.03（用户 2026-11-04「界面没有刷新也点不了」）：
     *   给界面脚本一个写运行日志的入口。JS 侧有个 1 秒心跳，发现某次回调被推迟超过 2.5 秒
     *   就调这里落一条「[卡顿·界面] 脚本阻塞约 N ms（页面=…）」——
     *   WebView 的 JS 卡死发生在 Chromium 渲染线程，原生主线程看门狗抓不到，必须由 JS 自己报。
     *   写入的是同一个 AppLog，用户「诊断导出」时一并带出。
     */
    @JavascriptInterface
    fun jsLog(msg: String) {
        try { AppLog.add("[界面] " + msg.take(400)) } catch (swE: Throwable) { AppLog.swallow("web.bridge:2882", swE) }
    }

    // ──────────── 模拟器巡检：虚拟信号注入（sim.* 键，界面无任何入口，见 [SimSignals]） ────────────

    /**
     * 写一个 sim.* 注入键。只接受 sim 前缀；value 空串 = 清除该键（回到真实逻辑）。
     * 键位一览见 [SimSignals] 类头注释。
     */
    @JavascriptInterface
    fun simSet(key: String, v: String): String {
        if (!key.startsWith("sim.")) {
            return JSONObject().put("ok", 0).put("msg", "只允许 sim.* 键").toString()
        }
        return try {
            CredentialManager.put(key, v)
            AppLog.add("(sim) 设置 $key = ${if (v.isEmpty()) "(清除)" else v}")
            JSONObject().put("ok", 1).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", 0).put("msg", t.message ?: t.javaClass.simpleName).toString()
        }
    }

    /** 一次清掉全部注入（巡检结束复位，避免带着假信号真用车）。 */
    @JavascriptInterface
    fun simReset(): String {
        SimSignals.resetAll()
        return "{\"ok\":1}"
    }

    /** 运行日志尾部（巡检脚本断言每道闸的决策用）。 */
    @JavascriptInterface
    fun simLogTail(n: String): String = try {
        AppLog.tail((n.trim().toIntOrNull() ?: 200).coerceIn(10, 4000))
    } catch (t: Throwable) {
        "(sim) 读日志失败：${t.message}"
    }

    /**
     * 伪造一帧 0x3D 车况（模拟器收不到真帧）。喂三个消费方：
     *   · [CabinPresence] 车内/车外状态机；
     *   · [MicroSwitchGate] 微动判定（notify=1 时，相当于车机主动推）/校准（notify=0）；
     *   · [DoorStartWatcher] 拉门上电的主驾门沿判定。
     * json 示例：{"lf":2,"locks":1,"gear":0}
     */
    @JavascriptInterface
    fun simCondition(jsonStr: String): String {
        return try {
            val o = JSONObject(jsonStr.ifBlank { "{}" })
            val st = com.byd.ble.channel.CarConditionStatus()
            st.doorLeftFront = (o.optInt("lf", 1) and 0xFF).toByte()
            st.doorRightFront = (o.optInt("rf", 1) and 0xFF).toByte()
            st.doorLeftRear = (o.optInt("lr", 1) and 0xFF).toByte()
            st.doorRightRear = (o.optInt("rr", 1) and 0xFF).toByte()
            st.doorRearDoor = (o.optInt("tail", 1) and 0xFF).toByte()
            st.doorFrontEngine = (o.optInt("hood", 1) and 0xFF).toByte()
            st.doorLockLeftFront = (o.optInt("lockLF", o.optInt("locks", 1)) and 0xFF).toByte()
            st.doorLockRightFront = (o.optInt("lockRF", o.optInt("locks", 1)) and 0xFF).toByte()
            st.doorLockLeftRear = (o.optInt("lockLR", o.optInt("locks", 1)) and 0xFF).toByte()
            st.doorLockRightRear = (o.optInt("lockRR", o.optInt("locks", 1)) and 0xFF).toByte()
            st.doorLockRearDoor = (o.optInt("lockTail", o.optInt("locks", 1)) and 0xFF).toByte()
            st.powerGear = (o.optInt("gear", 0) and 0xFF).toByte()
            st.readyLight = (o.optInt("ready", 0) and 0xFF).toByte()
            st.carStatus = (o.optInt("veh", 0) and 0xFF).toByte()
            st.airConditionerStatus = (o.optInt("ac", 0) and 0xFF).toByte()
            val now = System.currentTimeMillis()
            val notify = o.optInt("notify", 1) == 1
            /* ★ sim（巡检保真）：真车的 0x3D 帧从 BleDirectSession 收到后会更新
               lastCarCondition/lastCarConditionAt —— 布防基线（DoorStartWatcher.arm 的
               fresh 判据）读的就是这个缓存。simCondition 必须把这条也喂上，
               否则布防永远「无新鲜车况帧」，拉门上电整条链在模拟器上测不了。 */
            try {
                com.qinl.car.pub.bluetooth.BleDirectSession.simInjectCondition(st, now)
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:2955", swE) }
            try { com.qinl.car.pub.CabinPresence.onCarCondition(st) } catch (swE: Throwable) { AppLog.swallow("web.bridge:2956", swE) }
            // ★ 3.24.91：微动判定已删，这里只更新锁位记忆（notify 与否不影响结果）。
            try {
                com.qinl.car.pub.MicroSwitchGate.noteCondition(st, now, st.carStatus.toInt() and 0xFF)
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:2960", swE) }
            try { com.qinl.car.pub.DoorStartWatcher.onCondition(act, st, now) } catch (swE: Throwable) { AppLog.swallow("web.bridge:2961", swE) }
            AppLog.add("(sim) 模拟车况帧 0x3D：" + st.toChineseSummary() + "（notify=$notify）")
            JSONObject().put("ok", 1).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", 0).put("msg", t.message ?: t.javaClass.simpleName).toString()
        }
    }

    /**
     * ★★★ 3.16.42（用户 2026-10-18）：「做一个导出日志的按钮。导出日志的时候，
     *   顺便把示波器真实的渲染图也导出一张…日志文件要把用户自定义设置也搭配上。
     *   并且附上这个配置有什么用。」
     *
     * @param scopePng  前端 `canvas.toDataURL(...)` 的原文（`data:image/png;base64,...`）；
     *                  空串 = 示波器还没画过，包里只放文本
     * @param scopeMeta 视窗元数据 JSON（跨度 / 起止 / 纵轴 / 阈值 / 点数 / 断档数 / 画布尺寸）
     * @return JSON `{ok:1, dir, txt, png, zip, kb}` 或 `{ok:0, err}`
     *
     * ⚠ 生成完会弹一个选择框让用户挑「发图片 / 发日志 / 发 zip」——
     *   车机上没有好用的文件管理器，直接分享是最短路径。
     */
    @JavascriptInterface
    fun exportDiag(
        scopePng: String?, scopeMeta: String?,
        /* 不设 Kotlin 默认值：@JavascriptInterface 靠反射按参数个数匹配重载，
           带默认值会额外生成 $default 合成方法，容易让 WebView 挑错入口。 */
        issueTitle: String?, issueDesc: String?,
    ): String = try {
        /* ★★★ 3.24.15（用户 2026-11-17）：导出前必须填「问题标题 + 问题内容」。
           前端已经拦了一道（没填按钮点不动），这里再兜一道 ——
           万一调用方跳过前端直接打桥方法，也不能吐出一个没有现象描述的空包。 */
        val ti = issueTitle?.trim().orEmpty()
        val de = issueDesc?.trim().orEmpty()
        if (ti.isEmpty() || de.isEmpty()) {
            JSONObject().apply {
                put("ok", 0)
                put("err", "请先填写「问题标题」和「问题内容」再导出")
            }.toString()
        } else {
            com.qinl.car.pub.DiagExport.export(act, scopePng, scopeMeta, ti, de)
        }
    } catch (t: Throwable) {
        JSONObject().apply {
            put("ok", 0)
            put("err", t.message ?: t.javaClass.simpleName)
        }.toString()
    }

    /**
     * ★★★ 3.24.16（用户 2026-11-17）：**扫码线登录失效的界面提示**。
     *
     * 为什么必须露到界面：老钥匙车 `hasDk=false`、没有 0x3D 回执 ⇒
     *   · 「锁没锁上」只能靠云端复核；
     *   · 自动解锁蓝牙失败时的兜底也走云端。
     * 云端登录一失效，这两条**同时**变哑，而界面上原本看不出来 ——
     * 用户只会觉得"蓝牙不好使、老罚站"，永远想不到是云端掉线。
     *
     * @return `{lost:1, code:"9002", msg:"登录失效，请重新扫码登录", at:毫秒时间戳}`
     *         没有失效时 `{lost:0}`
     */
    @JavascriptInterface
    fun cloudLoginState(): String = try {
        com.qinl.car.pub.cloud.WatchCloud.loginLostJson()
    } catch (t: Throwable) {
        JSONObject().apply { put("lost", 0) }.toString()
    }

    /**
     * ★★★ 3.24.19（用户 2026-11-17）：「磁力临时下车加通知栏」。
     * 开关落在 InCarProbe 的 SP（qinl_incar_probe / temp_notify），原生分支直接读它——
     * 不走前端 localStorage，避开“WebView 被清就丢设置”那个老坑。
     */
    @JavascriptInterface
    fun tempAwayNotifyState(): String =
        try { if (com.qinl.car.pub.InCarProbe.tempNotifyOn) "1" else "0" } catch (_: Throwable) { "1" }

    @JavascriptInterface
    fun setTempAwayNotify(on: String?): String = try {
        val v = (on ?: "").trim()
        val b = v == "1" || v.equals("true", ignoreCase = true)
        com.qinl.car.pub.InCarProbe.setTempNotify(b)
        nativeLog("临时下车通知栏提醒 → " + if (b) "开" else "关")
        if (b) "1" else "0"
    } catch (_: Throwable) { "0" }

    // ★ 2026-10-09 废弃清理：原「双闪测试」桥方法 `hazBle()`（3.15.0 临时物）已删除。
    //   结论留档：双闪状态全链路不可得 —— 云端 hazardLightStatus 恒为 0，
    //   蓝牙 3d00 帧开双闪前后逐字节相同（原本就是"开双闪前后各抓一帧 diff"这条测试的结论）。


    @JavascriptInterface
    fun cmd(action: String, argsJson: String) {
        val args = LinkedHashMap<String, String>()
        try {
            val o = JSONObject(argsJson.ifBlank { "{}" })
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                args[k] = o.optString(k)
            }
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:3061", swE) }


        /* ★ 3.26.77：首页「启动/上电」也是本 App 自己发的 —— 记下来，
           CarStateGate 的「上电⇒车内」硬沿要排除它（人可能还在车外）。
           ★ 15/18（审查报告）：入口打点已删 —— 被门控拦下的启动不该占 120s 排除窗，
           打点挪到蓝牙/云端**真发出成功**的分支（见下方两处）。 */

        val tStart = System.currentTimeMillis()
        scope.launch {
            /* ★★★ 3.26.84（用户 2026-11-27「我要的是秒回」）：
               **受理回执**。JS 里那句 toast 只证明「按钮被点到了」，这条才是
               「原生真的收下、开始跑了」—— 放在所有门控 / 蓝牙等待之前，
               点下去 100ms 内必到，按钮不会再出现"点了没反应"的空窗。
               真实结果仍然走 onCmd；前端拿这条起「仍在等待车响应」的计时器。 */
            try {
                push("onCmdAccepted", JSONObject().apply {
                    put("action", action)
                    put("ts", tStart)
                }.toString())
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:3082", swE) }

            // ★★★ 3.15.29（用户 2026-10-10）——**控车前车况门控**（见 CarStateGate）：
            //   ① 锁车时「车门 / 后备箱没关好」→ 拒绝；
            //   ②/③ 解锁/锁车目标状态已达成 → 跳过（3.26.79 前已按指令取消，留作说明）；
            //   ★ 3.26.79：「车辆行驶中（speed>2）→ 一律拒绝」已删除 —— 云端车速带行程残值，
            //     误拦远多于真拦（详见 CarStateGate.gate 注释）。
            //   判不出（缓存过期/没有）→ 默认执行。**放在最前面** ⇒ 蓝牙与云端两条链路**都**受它管。
            val gateRes = try { com.qinl.car.pub.CarStateGate.gate(action) } catch (_: Throwable) { null }
            var gateBlockWhy: String? = null
            when (gateRes) {
                is com.qinl.car.pub.CarStateGate.Decision.Block -> gateBlockWhy = gateRes.why
                is com.qinl.car.pub.CarStateGate.Decision.Done -> {
                    nativeLog("控车 $action → 跳过：${gateRes.why}")
                    push("onCmd", JSONObject().apply {
                        put("action", action); put("ok", true); put("note", gateRes.why)
                    }.toString())
                    return@launch
                }
                else -> {}
            }
            if (gateBlockWhy != null) {
                // ★★★ 3.16.82（用户 2026-10-22「B」）：**后备箱拦截 → 先现拉一次车况再定夺**。
                //
                //   门控里的「后备箱开着」读的是独立长记忆（默认 15 分钟窗，3.16.82 起降到 2 分钟），
                //   只由车况刷新更新 ⇒ 用户在车尾把箱关好、回头锁车，常常仍被判「开着」而拒绝，
                //   体感就是「延时」。这里在**真被后备箱挡住**时现拉一次：新读数说已关 ⇒ 放行。
                //   · 拉不到（无网/无扫码会话）/ 拉回来仍说开着 ⇒ 维持拦截
                //   · 只有在「明确读到 trunk_open == false」时才放行，绝不靠猜
                val bw = gateBlockWhy ?: ""
                if (action == "lock" && (bw.contains("后备箱") || bw.contains("车门未关好"))) {
                    /* ★★★ 3.21.16（用户 2026-11-04）：手动锁车也**不再一看到旧值就拦**，
                       改成 10 秒验证窗（5 次 × 2 秒），期间每次现拉一份车况看门关没关。
                       手动场景没有「信号回上即取消」这条（人就在手机前点按钮，不存在走回来），
                       所以只传 refresh，不传 shouldAbort。
                       ⚠ 10 秒到期仍未确认关好 ⇒ 取消，同样**不发云端兜底锁车**。 */
                    nativeLog("控车 lock → 门控说${if (bw.contains("后备箱")) "后备箱开着" else "有车门没关好"}" +
                        " → 每 2 秒看一次，最多等 30 秒")
                    /* ★ 3.26.84：这 30 秒是**真在等用户关门**，不是链路卡住 ——
                       必须当场说出来，否则界面只有一句"正在执行"，30 秒后突然报取消。 */
                    try {
                        push("onCmdChain", JSONObject().apply {
                            put("text", (if (bw.contains("后备箱")) "后备箱没关好" else "有车门没关好") +
                                " → 正在等你关好，最多等 30 秒")
                        }.toString())
                    } catch (swE: Throwable) { AppLog.swallow("web.bridge:3127", swE) }
                    val res = try {
                        com.qinl.car.pub.CarStateGate.awaitDoorsClosed(
                            stepMs = 2_000L,
                            maxMs = 30_000L,   // 手动场景有界面反馈，不必像自动锁车那样一直等
                            /* ★ 3.24.75：手动路径是**人就站在车边点按钮**，不看信号、不等观察期 ——
                               只要门/箱确认关好就放行（否则"信号没掉下去"会让手动锁车永远被拦）。 */
                            useBle = false,              // 每轮现拉云端（与旧行为一致）
                            afterClosedMs = 0L,
                            requireBelowLockLine = false,
                            refresh = {
                                try {
                                    withTimeoutOrNull(1_600L) {
                                        /* ★ 3.26.132：账户优先 —— 与 CarActionRunner 同口径 */
                                        com.qinl.car.pub.cloud.CloudRoute.brief(
                                            minTimeMs = System.currentTimeMillis() - 120_000L, pollMax = 1)
                                    }
                                } catch (_: Throwable) { null }?.let { f ->
                                    if (f.isNotEmpty() && f["stale"] != true) {
                                        val at = System.currentTimeMillis()
                                        try {
                                            val jo = JSONObject()
                                            for ((k, v) in f) runCatching { jo.put(k, v) }
                                            lastBriefJson = jo.toString()
                                            lastBriefAt = at
                                            com.qinl.car.pub.CarStateGate.record(lastBriefJson, at)
                                        } catch (swE: Throwable) { AppLog.swallow("web.bridge:3153", swE) }
                                    }
                                }
                            }
                        )
                    } catch (_: Throwable) { com.qinl.car.pub.CarStateGate.DoorWait.TIMEOUT }
                    if (res == com.qinl.car.pub.CarStateGate.DoorWait.CLOSED) {
                        nativeLog("控车 lock → 验证窗内确认四门与后备箱已关 → 解除拦截，继续锁车")
                        gateBlockWhy = null
                    } else {
                        gateBlockWhy = "车门/后备箱一直没确认关好 → 锁车已取消（不回落云端）"
                        nativeLog("控车 lock → 验证窗跑满 30 秒仍未确认关好 → 取消")
                    }
                }
            }
            if (gateBlockWhy != null) {
                val why = gateBlockWhy ?: ""
                nativeLog("控车 $action → 已阻止：$why")
                /* ★★★ 3.26.95：**手动点按钮被拦，必须给到用户。**
                   以前这里只有一行日志 + 前端推一条 ok=false —— 通知没有、声音没有。
                   现场（PLATE_0001 13:08~13:10）用户原话：「锁车为什么失败 日志没显示也没警报」。
                   走 ActionFeedback.blocked 统一入口（通知 + 失败音），只在这条手动路上开声音；
                   自动锁车被拦仍由 AlarmCenter.lock_blocked 自己响，不会双响。 */
                try {
                    ActionFeedback.blocked(act, action, "车况门控", why, sound = true)
                } catch (swE: Throwable) { AppLog.swallow("web.bridge:3178", swE) }
                push("onCmd", JSONObject().apply {
                    put("action", action); put("ok", false); put("detail", why)
                }.toString())
                return@launch
            }
            // ★★★ 3.14.38（用户：「主界面的所有功能优先蓝牙控制你也没有做的啊」
            //             「蓝牙不需要云端那么久的延时，不牵扯风控」）：
            //   本段相对 3.14.7 的三处改动 ——
            //
            //   ① **所有车控动作**都先试蓝牙。原来只有 5 个码走蓝牙，闪灯/关窗/启动/熄火/空调
            //      一律 `else -> null` 直接落到云端。现在码值统一从 **native 码表**取
            //      （BydNativeBtBridge.getCommandCodes），取得到就走蓝牙，取不到才回落 ——
            //      不手工推断、不盲发（协议导出里 0x03/0x08 那些「【推断】未实车验证」的值不敢用）。
            //
            //   ② **删掉"信号弱就跳过蓝牙"的前置门控**（原 bleWorthTrying）。
            //      那条判据是为「人在远处、白等 45 秒蓝牙超时」设计的，对**自动感应**成立，
            //      对**手动点按**是错的：云端要排队、有风控、还带 2s 链间隔，
            //      比蓝牙慢一个数量级；而蓝牙是手机↔车机的本地直连，跟风控毫无关系。
            //      现在只要「有 MAC + 钥匙就绪」就直接走蓝牙，失败再回落云端。
            //
            //   ③ **锁车走联动链**：熄火 → 关窗 → 锁车（与服务器 qinl_actions 同序），
            //      不再是单发一个 0x07。用户问「为什么我的只是锁车」就是这里。见 BleLinkage。
            //
            //   ⚠ ★ 3.15.69 更正：关尾箱**云端有 CLOSETRUNK**（见 BydCar.CMDS 注释），
            //     不再"只能蓝牙"——蓝牙失败照常回落云端。
            val bleCode: Int? = when (action) {
                // ★★★ 3.16.74（用户 2026-10-21：「解锁熄火上电都测试了啊，只有锁车不行」）：
                //   闪灯这条**实测能行**的路径用的是 native 码表的 getCtrlCodeFlashLight()，真码 **0x16**；
                //   而本表原来写的是 0x0a（协议导出表里的「闪灯鸣笛」推断值）—— 说明这张手工标定表本身就有错项。
                //   同一张表里的「0x07 锁车」因此同样不可信（实车表现：解锁/熄火/上电/闪灯全过，唯独锁车永远只回 0x2b、不回 0x24）。
                //   ⇒ 锁车与解锁改成 **native 码表优先**（与已经验证成功的闪灯同一套取码方式），
                //     so 取不到（未加载 / 返回 ≤0）才回落老的硬编码值，保证不断功能。
                "unlock" -> nativeCode("UNLOCK_FOUR_DOORS") ?: BLE_CMD_UNLOCK
                "lock" -> nativeCode("LOCK") ?: BLE_CMD_LOCK
                "trunk_open" -> BLE_CMD_TRUNK_OPEN            // 0x1a 已真机标定
                "trunk_close" -> BLE_CMD_TRUNK_CLOSE          // 0x18 已真机标定
                "find" -> BLE_CMD_LOCATE                      // 0x0a 闪灯鸣笛=寻车
                // ↓ 3.14.38 新增：车控码取自 native 码表；取不到则 null，自动回落云端
                "flash" -> nativeCode("FLASH_LIGHT")          // 只闪灯（so 有，协议导出表里没有）
                "windows" -> nativeCode("RISE_AUTO_WINDOW")   // 关车窗
                "start" -> nativeCode("START_ENGINE")         // 启动
                "off" -> nativeCode("STALL_VEHICLE")          // 熄火
                // ★★★ 2026-10-11（用户：「空调控制 开启空调和关闭空调都需要蓝牙能控制。
                //   现在只能是云端，显示的蓝牙标志，但是它蓝牙控不了」）：
                //   **空调改回蓝牙优先** —— 码值取自 native 码表（getCtrlTurnOnAC / getCtrlTurnOffAC，
                //   见 BydNativeBtBridge.getCommandCodes 的 TURN_ON_AC / TURN_OFF_AC）。
                //   so 是比亚迪自己的实现，返回值就是车端认的码，且已并入车控码白名单
                //   （BydBleSignClient.isSupportedCtrlCode = 标定5码 ∪ so 码）。
                //
                //   ⚠ 参数限制（如实告知，不再作阻断理由）：BLE 控制帧 DATA = e5 ‖ cmd ‖
                //     counter(BE16) ‖ ff×8，只有**一个指令字节**，放不下 temp / min / wind。
                //     ⇒ 蓝牙开空调按**车机上次设定**开；精切的温度 / 时长只在云端链路生效。
                //     蓝牙失败仍回落云端（bleFallback = action != "trunk_close"），参数完整。
                //
                // ★★★ 3.21.89（用户 2026-11-10「内外循环照样没用」）—— **带参数就不走蓝牙**：
                //   上面那条限制是"蓝牙塞不进参数"，而调用方**每次都带着 temp / min / cycle**
                //   （首页开空调按钮 `sendCmd('ac_on', {temp, min, windLevel, cycle})`）。
                //   ⇒ 只要蓝牙连着（人在车边、或就在车里测），走的就是蓝牙裸开，
                //     用户选的温度、内外循环、时长**当场全丢**，车按上次的设定跑。
                //     体感就是"我明明选了内循环，车没变" —— 而云端那条带参的路根本没走到。
                //   现在：**带了任一参数 ⇒ 直接走云端**（参数完整、云端才认）；
                //         不带参数（桌面卡 / 自动化只要"开空调"）⇒ 仍走蓝牙，保住本地直控的速度。
                "ac_on" -> if (args.keys.any { it in setOf("temp", "min", "cycle", "windLevel") }) null
                           else nativeCode("TURN_ON_AC")
                "ac_off" -> nativeCode("TURN_OFF_AC")
                else -> null
            }
            // ★ 3.16.74：把 native 车控码表打进日志（每进程一次），并记录本次动作实际用的码 ——
            //   一次实车就能看出「锁车」到底该是几号。
            BydNativeBtBridge.dumpCodesOnce("界面控车 action=$action")
            if (bleCode != null) nativeLog("$action → 蓝牙码 0x%02x".format(bleCode))
            /* ★★★ 3.24.67：**没有蓝牙码也要留痕** —— 原来这里静默跳过，日志里只看到
               "蓝牙不可用（该动作暂无蓝牙码，走远程）"，却看不出是哪一项、为什么没有。
               air_vent（车窗透气）就是长期落在这条路径上的动作：native 码表里根本没有降窗 getter
               （308 个导出逐一查过，窗口相关只有 getCtrlCodeRiseAutoWindow 升窗 0x0C），
               所以它永远走云端；云端又要求熄火（code=283）。把这两句写进日志，
               下次用户贴日志就能一眼定位，不用再猜"是不是我车不支持"。 */
            else nativeLog("$action → 无蓝牙码（native 码表未暴露该项控制码）→ 走云端")
            // ★★★ 3.15.69：云端确有 CLOSETRUNK（RemoteCommand 枚举 + 蓝牙链路互证）
            //   ⇒ 关尾箱不再"只能蓝牙"，**所有动作**蓝牙失败后都允许回落云端
            //   （下面 `if (!bleFallback)` 那段"无远程通道"分支随之不再触发，保留仅作历史注释）。
            val bleFallback = true

            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim()
            val keyOk = try {
                // ★ 3.14.79：登录（账号+密码）即授权 —— 老钥匙链路可用就不再看 dk。
                BydBleKeyManager.getInstance(act).isKeyReady ||
                    com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()
            } catch (_: Throwable) { false }

            // ★ 3.14.38：门控 = 「有 MAC + 钥匙就绪」。锁车额外允许（它有联动链，
            //   即使 so 码表不可用也至少能发标定过的 0x07）。
            //
            // ★★★ 3.14.66（用户：「蓝牙不连接的情况下，直接走云控呀。为什么蓝牙不连接的时候，
            //   你还要走一次蓝牙？」）：
            //   原来这里**只**看「有 MAC + 钥匙就绪」，不看"这一刻是否真的连上" ——
            //   于是蓝牙根本没连（车不在范围 / 守护没扫到）也会先走一遍蓝牙签名，
            //   白等几秒超时、失败后才转云端。用户看到的就是"没连蓝牙也先试一次蓝牙"。
            //   现在加上**物理连接**门控：只有本机真的扫到广播 / GATT 握手通过，
            //   才允许走蓝牙；否则直接落到下面的云端链路（少一次无谓等待 + 少一次失败日志）。
            //   ⚠ 判据与界面角标 [bleState.connected] / 通道标签同源，别各写各的。
            // ★ 3.15.113：加适配器判据（与 bleState.connected 同源）—— 手机蓝牙关掉时
            //   lastFound 会卡在最后的值，这里必须独立识破，否则「没连蓝牙也先试一次蓝牙」回归。
            // ★★★ 3.16.78（用户 2026-10-21：「第一次蓝牙锁车 100% 可以、特别快，后面就强制走云端了」）
            //
            //   根因就在下面这两行。原来读 `lastFound || handshakeVerified`，而这两个字段
            //   只是**当轮 `bleValid` 的复制**（BleScanService：`lastFound = bleValid`），
            //   而 `bleValid = probeFresh || advFresh`，且**已绑定 MAC 时广播扫描已被停掉**
            //   ⇒ `advFresh` 恒 false ⇒ 只剩 `probeFresh` = 「直连在 3 秒内给过 RSSI」。
            //   ⇒ 这道门实际语义退化成 **"那条长连接此刻在不在线"**，而不是"车机在不在附近"。
            //
            //   后果（实测）：车机只接受一条连接，任何一次新建连接都会把长连接收走
            //   ⇒ 3 秒后 `lastFound=false` ⇒ 之后所有手动控车**直接跳云端、连一次蓝牙都不试**，
            //   而且不会自愈（广播扫描停了，`advFresh` 永远 false）。
            //   第一次之所以又快又成，是因为那一刻长连接恰好 LIVE ⇒ 走了复用。
            //
            //   3.16.78 曾用「90 秒内见过广播/刚断开」当可用判据，但那只说明**车在附近**，
            //   不代表这条链路能发帧 —— 车早就不在、链路停在 CONNECTING 时照样先走蓝牙、
            //   白等到超时才转云端。用户 2026-11-27 直接点破：「有没有认证、有没有数据，
            //   现在不是能明确知道嘛，为什么还要试」。
            //
            // ★★★ 3.26.84：**只看这一刻的真实状态，不猜、不试**：
            //     · isLive()        已认证   ⇒ 走蓝牙（直接写帧，0 等待）
            //     · isHandshaking() 正在握手 ⇒ 走蓝牙（只等这一轮跑完，最多 1.5s）
            //     · 其余                     ⇒ 直接云端，一秒都不耗
            val bleLive = btAdapterOn() && com.qinl.car.pub.BleScanService.isRunning &&
                (com.qinl.car.pub.bluetooth.BleDirectSession.isLive() ||
                    com.qinl.car.pub.bluetooth.BleDirectSession.isHandshaking())
            // ★★★ 3.20.32（用户 2026-10-27）：「自学习 首页启动获取到三次连续 0x02 失败后以后
            //   强制走云端。熄火也一样」—— 学成后这个动作**一次蓝牙都不试**。
            //   老车型车机不认 0x02/0x09：试一次的代价不只是白等 8 秒回执超时，还会触发
            //   「判定长连接被车机回收 → 主动断开重连」，把 LIVE 链路掐掉重认证（实测两次点击掉两次）。
            // ★★★ 3.24.18（用户 2026-11-17：「拿钥匙 star off 直接走云端」）：
            //   老钥匙车（keyFamily = legacy）车机不认 0x02/0x09，不等 3 次自学习，直接归入 pwrUnsup。
            //   只认 "legacy"，避开 isOldKeyCar() 在未授权时的猜测分支。
            val legacyPwr = (action == "start" || action == "off") &&
                (try { com.qinl.car.pub.CredentialManager.keyFamily() } catch (_: Throwable) { "unknown" } == "legacy")
            val pwrUnsup = when (action) {
                "start" -> legacyPwr || BleRuntime.bleStartUnsupported(act)
                "off" -> legacyPwr || BleRuntime.bleOffUnsupported(act)
                else -> false
            }
            if (pwrUnsup) {
                nativeLog("控车 $action → " + (if (legacyPwr)
                    "老钥匙车（keyFamily=legacy）车机不认 0x02/0x09"
                else
                    "本车已判定不支持蓝牙${ActionFeedback.cn(action)}（连续 ${BleRuntime.BLE_POWER_FAIL_N} 次无应答）"
                ) + " → 强制走云端，不试蓝牙")
            }
            // ★★★ 3.24.36（用户）：纯云端指令总开关 —— 开 ⇒ 手动控车也不碰蓝牙，直接云端。
            val pureCloudAll = BleRuntime.pureCloudAll(act)
            if (pureCloudAll) {
                nativeLog("控车 $action → 纯云端指令已开启 → 跳过蓝牙，直接走云端")
            }
            val bleTryable = mac.isNotEmpty() && keyOk && bleLive &&
                (bleCode != null || action == "lock") &&
                // ★★★ 3.16（用户「空调温度滑动条没生效」）：开空调**不走蓝牙优先**。
                //   温度是开空调的核心诉求，而 BLE 控制帧 DATA = e5‖cmd‖counter‖ff×8
                //   只有一个指令字节、放不下温度 ⇒ 蓝牙开空调只能按车机上次设定，温度无效。
                //   云端（扫码 WatchCloud / 账户 BydLocal）都能带 temp（OPENAIR airParams）⇒
                //   ac_on 直接走云端让温度生效；ac_off（关空调）无参数诉求，保持蓝牙优先。
                // ★★★ 3.26.183（用户定案「主页手动熄火也换成关空调」）：off **不走蓝牙优先**。
                //   主页熄火以前在蓝牙 LIVE 时先发 0x09 真熄火码 —— 那是车机本地指令，
                //   不经过 3.26.181 的「空调开着 REMOTEPOWER 被车端静默拒」修复；
                //   而且蓝牙 0x09 与云端关空调两条链行为分裂（一条真下电、一条关空调自动下电）。
                //   现在主页熄火**一律走云端**（CloudCmdQueue → CloudRoute → BydLocal）：
                //   空调开 ⇒ 只发 CLOSEAIR 等车端自动下电；空调没开 ⇒ 照发 REMOTEPOWER
                //   （怠速发电态判据盲兜底不变）。与其他熄火入口（卡片/联动补发）完全同路。
                action != "ac_on" &&
                action != "off" &&
                !pwrUnsup &&
                !pureCloudAll
            // ★★★ 3.15.3（2026-10-09，用户「Ab」）：**蓝牙失败的原因要带到云端兜底的文案里**。
            //   否则真因会被云端的错误盖掉 —— 实测（2026-10-09 15:30，控车日志原文）：
            //     蓝牙那步真因 = "车机不认这把蓝牙钥匙"（认证被拒）
            //     云端那步原因 = "还没填比亚迪账号 / 密码"
            //   界面只显示后者 ⇒ 用户以为"就是没填账号"，完全看不到钥匙被车机拒了。
            var bleFailReason: String? = null
            if (bleTryable) {
                nativeLog("控车 $action → 优先蓝牙直控…")
                // ★★ 3.14.29：GATT 直控期间**挂起靠近判定** —— 手动控车（尤其解锁）
                //   同样会抢占 BLE 扫描，不挂起就会被「长时间无信号」误判成走远，
                //   导致手动解锁完立刻被自动锁回去。（见 BleScanService.beginAction 注释）
                // ★ 3.14.38：联动的每一步都在同一个 beginAction/endAction 区间内 ——
                //   整条链（含中间间隔）期间都不许靠近判定插进来。
                com.qinl.car.pub.BleScanService.beginAction()
                try {
                    if (action == "lock") {
                        // ── 蓝牙锁车 ──
                        // ★★★ 3.16.52（用户 2026-10-18：「手动只锁车 自动保持联动」——
                        //   3.16.44 那轮只改了云端腿（CloudLockChain manual=true），
                        //   **蓝牙优先这条腿漏了**：这里原来照走 runLockChain 默认链，
                        //   把 LOCK_STEPS 勾选的熄火/关车窗一起发 ⇒ 蓝牙通道下手动锁车仍联动。
                        //   现在 manual=true ⇒ 单发 0x07（与原厂 APP、云端手动路径同一口径）。
                        //   联动语义只保留在自动路径（BleScanService 的离开锁车链）。
                        val viaLabel = "蓝牙锁车"
                        val oc = com.qinl.car.pub.bluetooth.BleLinkage.runLockChain(
                            act, mac, onStep = { m -> nativeLog("锁车：" + m) }, manual = true
                        )
                        // ★★★ 3.20.41（用户 2026-10-28 定案「B. 手动锁车也不用复核」）：
                        //   `keyOk` 的含义已从「车机回了 result=1」改成「帧真的写出去了」——
                        //   手动锁车同样**不等回执、不做云端复核**，与自动锁车、手动解锁一个口径。
                        //   ⇒ 只有**帧根本没发出去**（write=false / 建连认证失败 / 链路没通）才换云端通道。
                        //     那不是"复核"，是这条通道压根没把指令送到车上。
                        if (oc.keyOk) {
                            push("onCmd", JSONObject().apply {
                                put("action", action)
                                put("ok", true)
                                put("note", "蓝牙锁车指令已发出")
                                put("detail", "蓝牙锁车指令已发出（不等回执）")
                            }.toString())
                            nativeLog("控车 lock → $viaLabel 指令已发出（${oc.okCount}/${oc.total}，不等回执）：${oc.detail}")
                            ActionFeedback.report(act, action, true, viaLabel, oc.detail)
                            // ★ 2026-09-29：控制日志（用户要求）—— 蓝牙通道也要进台账
                            CmdLogStore.add(act, CmdLogStore.Item(
                                ts = System.currentTimeMillis(), action = action,
                                cn = ActionFeedback.cn(action), via = viaLabel, ok = true,
                                detail = "蓝牙锁车指令已发出。", costMs = System.currentTimeMillis() - tStart,
                                trigger = "手动", rssi = logRssi(),
                                phone = CmdLogStore.phoneState(act)))
                            return@launch
                        }
                        bleFailReason = oc.detail
                        nativeLog("控车 lock → $viaLabel 帧没发出去（${oc.detail}），自动转远程")
                    } else {
                        /* ★ 3.24.42（用户 2026-11-19「等认证成功之后再发」）：主界面手动点按与卡片同口径 ——
                           按**认证状态**等：链路 LIVE 立刻发；认证判死（连续失败/车机拒绝）才放弃转云端。
                           不再是 6 秒一到就判"未发送"（亮屏/刚打开 App 时最容易撞上），也不是按秒数拍阶梯。
                           本方法在协程里跑，JS 侧是异步 onCmd 回推，不会卡界面。 */
                        /* ★ 3.26.208（审查 12-2）：手动 start/off 发帧**前**存 engineOff 快照，
                           成功落台账后接 [CarActionRunner.verifyManualPower] 的 3 秒复核
                           （判据不另造，与 CarActionRunner 内部同一条）。
                           原来这条手动路径没有任何复核 —— 车机没执行时台账一直停在「成功」，
                           自学习也拿不到失败证据。 */
                        val beforeOff = if (action == "start" || action == "off") {
                            try { com.qinl.car.pub.CarStateGate.engineOffMemo() } catch (_: Throwable) { null }
                        } else null
                        val ble = BydBleSignClient.getInstance(act).executeSignedCommand(mac, bleCode!!, awaitAuth = true)
                        val bleOk = ble.isSuccess && ble.getOrNull()?.isNotBlank() == true
                        val bleMsg0 = ble.getOrNull() ?: ble.exceptionOrNull()?.message ?: "未知"

                        // ══════════════════════════════════════════════════════════════════
                        // ★★★ 3.20.26（用户 2026-10-26：「手动操作日志没有变化，需要和自动日志对齐」）
                        //
                        //   **解锁单独收口，口径与自动解锁逐字同源**（3.20.19 + 3.20.25 定案）：
                        //     · 自动解锁：「蓝牙指令已发出（只发送，不等不判回执）」→ 台账
                        //       「蓝牙解锁指令已发出。」→ **不转云端、不补发**；
                        //     · 手动解锁原来还按回执判「蓝牙直控成功」/失败，未回执还要转云端**再发一次**
                        //       ⇒ 同一条链路两套口径，日志自然对不上。
                        //   现在手动也只看**帧有没有发出去**：
                        //     · 有回执 / 车机"未回执行结果"（帧已写出，只是车机对幂等动作沉默）
                        //       ⇒ 记「已发出」，到此收工；
                        //     · 认证被拒 / 钥匙不认 / 连不上（帧根本没出去）⇒ 照常转云端，这条不变。
                        //   ⚠ 只动 unlock。lock 有联动链结果（oc.detail）、熄火/启动有 3.16.37 定案
                        //     （未回执即失败），一个字都不许跟着改。
                        // ══════════════════════════════════════════════════════════════════
                        if (action == "unlock") {
                            val sent = bleOk || bleMsg0.contains("未回执行结果")
                            if (sent) {
                                val ackTxt = if (bleOk) "车机已回执行结果" else "车机未回执"
                                val rssiTxt = logRssi().takeIf { it in -99..-1 }?.let { "$it dBm" } ?: "-- dBm"
                                push("onCmd", JSONObject().apply {
                                    put("action", action)
                                    put("ok", true)
                                    put("note", "蓝牙解锁指令已发出")
                                    put("detail", "蓝牙解锁指令已发出（$ackTxt）")
                                }.toString())
                                nativeLog("控车 unlock → 蓝牙解锁指令已发出（只发送，不等不判回执）｜$ackTxt")
                                // ★ 3.16.54：手动解锁 ⇒ 上一次锁车的防重复冷却作废
                                //   （用户解锁拿完东西再离开，是全新的锁车意向，不许被"还剩 XXs"挡）
                                com.qinl.car.pub.BleScanService.clearAutoLockCooldown("手动解锁成功")
                                // ★ 3.20.22：手动解锁也布防「拉门上电」（点完解锁就上车，同理要上电）
                                try { com.qinl.car.pub.DoorStartWatcher.arm(act, "手动解锁") } catch (swE: Throwable) { AppLog.swallow("web.bridge:3435", swE) }
                                // ★ 3.24.14：解锁帧已写出 ⇒ 此刻才是「解锁上电」的发送时机（先解锁后上电）
                                try { com.qinl.car.pub.DoorStartWatcher.onUnlockSent(act, "手动解锁") } catch (swE: Throwable) { AppLog.swallow("web.bridge:3437", swE) }
                                ActionFeedback.report(act, action, true, "蓝牙直控",
                                    "RSSI $rssiTxt ｜ 指令已发出")
                                CmdLogStore.add(act, CmdLogStore.Item(
                                    ts = System.currentTimeMillis(), action = action,
                                    cn = ActionFeedback.cn(action), via = "蓝牙直控", ok = true,
                                    detail = "蓝牙解锁指令已发出。",
                                    costMs = System.currentTimeMillis() - tStart,
                                    trigger = "手动", rssi = logRssi(),
                                    phone = CmdLogStore.phoneState(act)))
                                return@launch
                            }
                            // 帧没发出去（认证被拒 / 钥匙不认 / 连不上）⇒ 真失败，照常转云端
                            bleFailReason = bleMsg0
                            nativeLog("控车 unlock → 蓝牙**没发出去**（$bleMsg0），转远程")
                        }

                        if (bleOk) {
                            // 3.20.32：启动/熄火蓝牙成功一次 ⇒ 清失败计数（并撤销「本车不支持」判定）
                            noteBlePowerLearn(action, true)
                            // ★ 15/18（审查报告）：帧真发出才占「上电⇒车内」硬沿排除窗
                            //   （原在 cmd 入口打点，被 gate 拦下的启动也占 120s 窗）。
                            if (action == "start") {
                                try { com.qinl.car.pub.CarActionRunner.noteSelfStart() } catch (swE: Throwable) { AppLog.swallow("web.bridge:3067", swE) }
                            }
                            // ★ 2026-10-11：空调走蓝牙时如实注明参数限制（帧无参数位，温度/时长不入蓝牙）。
                            val okNote = if (action == "ac_on")
                                "蓝牙直控完成（按车机上次设定开空调；温度/时长仅云端生效）"
                            else "蓝牙直控完成"
                            push("onCmd", JSONObject().apply {
                                put("action", action)
                                put("ok", true)
                                put("note", okNote)
                                put("detail", ble.getOrNull() ?: "")
                            }.toString())
                            nativeLog("控车 $action → 蓝牙直控成功")
                            // ★ 3.14.14（用户指令）：每次操作完都要通知 + 音效；
                            //   蓝牙成功就到此为止，绝不走云端（见 return@launch）。
                            ActionFeedback.report(act, action, true, "蓝牙直控", "")
                            val okTs = System.currentTimeMillis()
                            CmdLogStore.add(act, CmdLogStore.Item(
                                ts = okTs, action = action,
                                cn = ActionFeedback.cn(action), via = "蓝牙直控", ok = true,
                                detail = ble.getOrNull() ?: "", costMs = System.currentTimeMillis() - tStart,
                                trigger = "手动", rssi = logRssi(),
                                phone = CmdLogStore.phoneState(act)))
                            /* ★ 3.26.208（审查 12-2）：落台账后接 3 秒后台复核（仅 start/off）——
                               车机没执行时改判「未生效」并喂自学习，判据在 CarActionRunner。 */
                            if (action == "start" || action == "off") {
                                try {
                                    com.qinl.car.pub.CarActionRunner.verifyManualPower(act, action, okTs, beforeOff)
                                } catch (swE: Throwable) { AppLog.swallow("web.bridge:3135", swE) }
                            }
                            return@launch
                        }
                        // ★★★ 3.14.173（用户：把「未回执行结果」报红改成中性提示）：
                        //   措辞分两档 ——
                        //     · 「未回执行结果」= 指令**已经发出去**、只是没等到车机回执
                        //       （车机对幂等动作——如前 12 秒刚解锁过又点启动——本就不回执），
                        //       这是「未回执」**不是**「失败」，按中性措辞记。
                        //     · 其余（连不上 / 认证不通 / 码被拒）= 真失败，照旧报「失败」。
                        val bleMsg = ble.getOrNull() ?: ble.exceptionOrNull()?.message ?: "未知"
                        val bleNoAck = bleMsg.contains("未回执行结果")
                        // ★ 3.15.3：记下蓝牙真因（如"车机不认这把蓝牙钥匙"），供下面云端失败的文案组合
                        bleFailReason = bleMsg
                        // 3.20.32：只有「帧真发出去了、车机没应答」才算一次「车机不认这个码」。
                        //   认证被拒 / 钥匙不认 / 连不上 = 帧根本没出去，那是链路问题，不参与自学习
                        //   （否则人不在车边点三次就会把「本车不支持蓝牙启动」永久钉死）。
                        if (bleMsg.contains("未回执行结果") || bleMsg.contains("车机未应答") ||
                            bleMsg.contains("指令已发出") || bleMsg.contains("回执超时")) {
                            noteBlePowerLearn(action, false)
                        }
                        // ★★★ 3.14.191（2026-10-08，用户「蓝牙启动和熄火控制失败」）：
                        //   **「未回执」对「熄火 / 启动」这两个动作就地收口，不再转云端。**
                        //   为什么：车机对这两个动作是**状态相关幂等静默** —— 实测（同一天、同为 legacy）：
                        //     · 车**已启动**时发熄火 0x09 ⇒ 回 `A55A24E509 01` ✅（EB873FFEEF82 20:10:42）
                        //     · 车**已熄火**时发熄火 0x09 ⇒ **完全不回**（F6C54D185BC2 09:23:31，连发 4 帧全静默）
                        //     · **刚锁车**（已熄火）后发启动 0x02 ⇒ 回 `A55A24E502 01` ✅（EB873FFEEF82 20:11:15）
                        //     · 非锁车态发启动 0x02 ⇒ **完全不回**（ED73C36A071C 12:59:29 三连发静默）
                        //   ⇒ 「车机沉默」= **这个动作在当前状态下没得可做**，既不是链路故障、也不是码错。
                        //   原来会带着"未回执"继续落到云端兜底，而**没填云端账号**的机器上云端必然回
                        //   「还没填比亚迪账号 / 密码」⇒ 界面报成「启动失败 / 熄火失败」——
                        //   真因（车机幂等静默）被那句无关的云端错误盖掉，用户以为蓝牙坏了。
                        //   ⇒ 分开收口（口径与锁车链 `BleLinkage.tolerantNoAck` 对齐）：
                        //     · 熄火 ⇒ **视为已熄火**（不回执＝没得可做＝本来就是熄火态），记成功并写明；
                        //     · 启动 ⇒ **中性**（不报红、也不谎报成功）—— 沉默既可能是"已经启动着"，
                        //       也可能是"车没锁、车机不接"，一帧分辨不了；如实说"已发出、车机未回执"，
                        //       并把**远程启动的前置条件**讲清楚（可行动，不是空话）。
                        if (bleNoAck && (action == "off" || action == "start")) {
                            // 3.20.32：帧已发出、车机没应答 ⇒ 对启动/熄火这两个码就是「车机不认」，
                            //   计入自学习（连续 3 次 ⇒ 以后强制云端，不再白等）。
                            noteBlePowerLearn(action, false)
                            val cn = ActionFeedback.cn(action)
                            if (action == "off") {
                                // ★★★ 3.16.37（用户 2026-10-18：「失败就是失败，成功就是成功。
                                //   你这个含糊不清的是啥意思？」）：
                                //   **去掉「未确认」这一档**。没拿到车端执行结果帧 ⇒ 就记**失败**，
                                //   并在说明里写清"指令已发出、车机没回执"。不再用"未确认"含糊过去。
                                val note = "蓝牙指令已发出，但车机没回执行结果（3 秒无回执）⇒ 按失败记；请以车况/仪表为准"
                                nativeLog("控车 off → 失败：$note（不转云端兜底）")
                                push("onCmd", JSONObject().apply {
                                    put("action", action); put("ok", false)
                                    put("note", note); put("detail", note)
                                }.toString())
                                ActionFeedback.report(act, action, false, "蓝牙直控", note)
                                CmdLogStore.add(act, CmdLogStore.Item(
                                    ts = System.currentTimeMillis(), action = action, cn = cn,
                                    via = "蓝牙直控", ok = false, detail = note,
                                    costMs = System.currentTimeMillis() - tStart,
                                    trigger = "手动", rssi = logRssi(),
                                    phone = CmdLogStore.phoneState(act)))
                            } else {
                                val detail = "蓝牙指令已发出，但车机没回执行结果（3 秒无回执）⇒ 按失败记。" +
                                    "远程启动要求车辆处于「已锁车、已熄火」状态；请确认车辆状态，必要时先锁车再启动。"
                                nativeLog("控车 start → 失败：车机未回执（不转云端兜底）")
                                push("onCmd", JSONObject().apply {
                                    put("action", action); put("ok", false)
                                    put("detail", detail)
                                }.toString())
                                ActionFeedback.report(act, action, false, "蓝牙直控", "")
                                CmdLogStore.add(act, CmdLogStore.Item(
                                    ts = System.currentTimeMillis(), action = action, cn = cn,
                                    via = "蓝牙直控", ok = false,
                                    detail = detail,
                                    costMs = System.currentTimeMillis() - tStart,
                                    trigger = "手动", rssi = logRssi(),
                                    phone = CmdLogStore.phoneState(act)))
                            }
                            return@launch
                        }
                        nativeLog("控车 $action → " + (if (bleNoAck) "蓝牙指令已发出、车机未回执：$bleMsg"
                                                      else "蓝牙直控失败：$bleMsg") +
                            (if (bleFallback) "，自动转远程" else ""))
                        if (!bleFallback) {
                            push("onCmd", JSONObject().apply {
                                put("action", action)
                                put("ok", false)
                                put("detail", "蓝牙直控失败：" +
                                    (ble.getOrNull() ?: ble.exceptionOrNull()?.message ?: "未知") +
                                    "（关尾箱暂无远程通道，请靠近车辆再试）")
                            }.toString())
                            ActionFeedback.report(act, action, false, "蓝牙直控",
                                "无远程通道，请靠近车辆再试")
                            CmdLogStore.add(act, CmdLogStore.Item(
                                ts = System.currentTimeMillis(), action = action,
                                cn = ActionFeedback.cn(action), via = "蓝牙直控", ok = false,
                                detail = "蓝牙直控失败：无远程通道", costMs = System.currentTimeMillis() - tStart,
                                trigger = "手动", rssi = logRssi(),
                                phone = CmdLogStore.phoneState(act)))
                            return@launch
                        }
                        // 蓝牙失败且可兜底 → 落到下面的远程链路
                    }
                } finally {
                    com.qinl.car.pub.BleScanService.endAction()
                }
            } else {
                nativeLog("控车 $action → 蓝牙不可用（" +
                    when {
                        // 3.20.32：自学结论优先报 —— 这是"本车压根不认这个码"，不是链路问题
                        pwrUnsup -> (if (legacyPwr) "老钥匙车（keyFamily=legacy）车机不认 0x02/0x09"
                            else "本车已判定不支持蓝牙${ActionFeedback.cn(action)}" +
                                "（连续 ${BleRuntime.BLE_POWER_FAIL_N} 次无应答）") + "，强制走远程"
                        mac.isEmpty() -> "未发现车钥匙"
                        !keyOk -> "钥匙未授权"
                        !bleLive -> "蓝牙未连接（车不在范围）"
                        else -> "该动作暂无蓝牙码，走远程"
                    } + "），直接走远程")
            }
            // ★★★ 2026-09-29（用户：「云端指令发送 延时去掉 改成排队 超时30s取消」）：
            //   这里原来是 `ServerApi.sendCommand(action, args)` 一把梭 —— 点一次发一次，
            //   服务器那边还会 wait=8 把 HTTP 挂起等车机取走，连点几次就是 8+8+8 秒地干等，
            //   而且某条迟迟不回时没有任何机制放弃它。
            //   现在全部交给 CloudCmdQueue：串行排队 + 每条 30 秒封顶 + 超时如实报「已取消」。
            val bleTag = if (bleTryable) "蓝牙失败转云端" else "云端"
            val cb = object : CloudCmdQueue.Callback {

                override fun onQueued(id: Int, ahead: Int) {
                    push("onCmdQueued", JSONObject().apply {
                        put("action", action); put("id", id); put("ahead", ahead)
                    }.toString())
                    nativeLog("控车 $action → 已排队（前面 $ahead 条）")
                }

                override fun onRunning(id: Int) {
                    push("onCmdRunning", JSONObject().apply {
                        put("action", action); put("id", id)
                    }.toString())
                    nativeLog("控车 $action → 正在下发（$bleTag）")
                }

                override fun onDone(
                    id: Int, ok: Boolean, note: String, detail: String, cancelled: Boolean, costMs: Long
                ) {
                    val good = ok && !cancelled
                    // ★ 15/18：云端真受理才占「上电⇒车内」硬沿排除窗
                    if (good && action == "start") {
                        try { com.qinl.car.pub.CarActionRunner.noteSelfStart() } catch (swE: Throwable) { AppLog.swallow("web.bridge:3067", swE) }
                    }
                    // ★★★ 3.21.83（用户）：**空调开启成功后 30 分钟内不做媒体抑制**
                    //   （中途「解锁」或「车况车门开」提前取消，见 AcSuppressWindow / DoorStartWatcher 清点）。
                    if (good && action == "ac_on") {
                        // ★★★ 3.21.89：云端说"受理成功"不等于参数真落地（09-17 调试笔记：
                        //   `code=0` 只代表云端收下，判定必须看面板）。开完回读一次，把
                        //   「请求值 vs 车机实际值」摊进日志 —— 内外循环到底有没有进去，一次就有答案。
                        verifyAcLanded(args)
                    }
                    // ★★ 2026-10-02（用户：「先把云端反馈修好」）：`note` 现在带「执行确认」档位。
                    //   unconfirmed = 云端已受理但**没等到车端终态** —— 既不是成功也不是失败，
                    //   单独一档：界面能看、台账不混进"成功"、日志不写"远程成功"
                    //   （3.14.92 之前一律写成功，是假成功；3.14.92 又把受理当失败，两种都不可信）。
                    val settled = good && !note.contains("未收到车端执行确认")
                    // ★★★ 3.15.3（2026-10-09，用户「Ab」）：失败文案 = **蓝牙真因 + 云端原因**（两条都要说）。
                    //   只报云端那句（如"还没填比亚迪账号 / 密码"）会把蓝牙的真因
                    //   （如"车机不认这把蓝牙钥匙"）盖掉 —— 用户从控制日志看不出到底哪一环坏了。
                    //   这正是 2026-10-09 15:30 那次的现象（台账详情只显示"还没填账号"）。
                    val why = when {
                        cancelled -> "已取消：30 秒没等到结果"
                        ok -> note.ifBlank { "成功" }
                        else -> {
                            val cloudWhy = detail.ifBlank { "未返回原因" }
                            if (bleFailReason.isNullOrBlank()) cloudWhy
                            else "蓝牙：$bleFailReason ｜ 云端：$cloudWhy"
                        }
                    }
                    val out = JSONObject().apply {
                        put("action", action)
                        put("ok", good)
                        put("confirmed", settled)
                        put("note", note)
                        put("detail", when {
                            cancelled -> detail
                            ok -> note.ifBlank { "已下发" }
                            else -> why
                        })
                        put("cancelled", cancelled)
                        put("costMs", costMs)
                        put("via", "云端")
                    }
                    push("onCmd", out.toString())
                    // ★ 3.14.14：云端通道的结果同样通知 + 音效（音效已换成比亚迪原厂原声）
                    ActionFeedback.report(act, action, good, bleTag,
                        if (good) note.ifBlank { detail } else why)
                    // ★ 3.16.54：手动云端解锁成功 ⇒ 上一次锁车的防重复冷却作废（同蓝牙直控）
                    if (good && action == "unlock") {
                        try { com.qinl.car.pub.BleScanService.clearAutoLockCooldown("手动控车后校准") } catch (swE: Throwable) { AppLog.swallow("web.bridge:3665", swE) }
                        // ★ 3.20.22：云端解锁成功同样布防「拉门上电」
                        try { com.qinl.car.pub.DoorStartWatcher.arm(act, "手动解锁（云端）") } catch (swE: Throwable) { AppLog.swallow("web.bridge:3667", swE) }
                        // ★ 3.24.14：云端解锁已受理 ⇒ 「解锁上电」此刻发（与蓝牙路径同一时机）
                        try { com.qinl.car.pub.DoorStartWatcher.onUnlockSent(act, "手动解锁（云端）") } catch (swE: Throwable) { AppLog.swallow("web.bridge:3669", swE) }
                    }

                    // ★ 2026-09-29：控制日志（用户要求）—— 每一条都进台账，界面能翻
                    //   ★ 3.15.3：`why` 已在上面算好（含蓝牙真因 + 云端原因），这里不再重算。
                    CmdLogStore.add(act, CmdLogStore.Item(
                        ts = System.currentTimeMillis(),
                        action = action,
                        cn = ActionFeedback.cn(action),
                        via = if (bleTryable) "蓝牙失败→云端" else "云端",
                        // ★★★ 3.15.26（用户 2026-10-10「云端返回的操作值全是未确认」）：
                        //   **云端受理成功即记成功**。实测（pub-logs EEF6…20261010）：
                        //   `/control/remoteControl`（触发）与 `/control/remoteControlResult`（轮询）
                        //   **两条都回 `code=0` 空载荷**（32 字符密文解密后为空）⇒ 车端从不回
                        //   `controlState/res` 终态 ⇒ pollControlResult 必然 unconfirmed ⇒
                        //   之前**每一次**云端操作都被记成黄色「未确认」（当日 46 条实录）。
                        //   比亚迪云端不下发执行终态是**链路的客观现状**（原厂实现同样拿不到），
                        //   再标「未确认」= 所有云端操作都无信息量地变黄。⇒ 受理成功（good）即成功。
                        //   ⚠「车端是否真回执」仍记在 `confirmed` 字段（上面 put），可随时区分。
                        ok = good,
                        uncertain = false,
                        detail = why,
                        costMs = costMs,
                        // ★ 3.14.113：手动通道的触发类型 / 信号值 / 手机状态
                        trigger = "手动", rssi = logRssi(),
                        phone = CmdLogStore.phoneState(act),
                    ))
                    nativeLog(when {
                        settled -> "控车 $action → 远程成功（${costMs}ms）"
                        good -> "控车 $action → 已下发·未收到执行确认：$why"
                        cancelled -> "控车 $action → 远程已取消：$why"
                        else -> "控车 $action → 远程失败：$why"
                    })
                    // ★★★ 3.14.173（用户：「所有用户云端解锁失败都自动上传日志」）：
                    //   云端链路的**解锁**没拿到确定成功（失败 / 未确认 / 取消）→ 当场回传一次日志。
                    //   · 只认 `unlock`（用户点名的那条）；锁车/空调等失败不在此触发（有 6 小时定时兜底）。
                    //   · 判据用 `!settled`：`settled` 已经把「已下发但未收到车端执行确认」排除掉了，
                    //     那种"没确认"正是最需要现场的时候，必须传。
                    //   · 1 小时内已传过 → [LogUploader.autoUpload] 内部直接 return，这里多调无妨。
                    //   ★ 3.15.65：改走**失败分类**即时上传（group=cloud）—— 与"每天一次"的定时上传解耦，
                    //     当天已传过一次也不影响这条失败现场回传（见 LogUploader.autoUploadOnFailure）。
                    if (!settled && action == "unlock") {
                        try {
                            com.qinl.car.pub.LogUploader.autoUploadOnFailure(
                                if (cancelled) "云端解锁取消（30 秒无结果）" else "云端解锁失败",
                                "cloud"
                            )
                        } catch (swE: Throwable) { AppLog.swallow("web.bridge:3716", swE) }
                    }
                }
            }

            // ★★ 2026-09-29（用户：「关窗云端代码反馈有问题」的根因处理）：
            //   比亚迪云端对「远程关窗」有前置校验 —— **车辆必须在熄火状态**，
            //   否则固定回 code=283「请在车辆熄火状态下使用远程关闭功能」。
            //   而这条业务码在现在的链路里**被吞掉了**：8787 的 do_cmd 恒返回 ok=True
            //   （云端 code 只在 result 里，没人看），一路报成功，车窗却纹丝不动 ——
            //   表现就是"App 说关窗成功，车没关"，也就是用户说的"反馈有问题"。
            //
            //   服务器侧的补丁是「链内先熄火再 sleep 8 秒等车真熄火」，那是个**死延时**。
            //   用户要求"延时去掉 改成排队"，所以这里改成：
            //     关窗前先看车况，车还启动着 → **排一条熄火**，等它真的返回成功再排关窗；
            //     熄火那步失败/超时 → 关窗直接中止并把原因说清楚，绝不谎报成功。
            if (action == "lock") {
                // ★★★ 3.14.116（用户 2026-10-04 定案「熄火 → 关窗 → 锁车 联动」；
                //   ★3.14.194 起去掉关空调 ⇒ 三联动）：
                //   云端锁车不再是单条 LOCKDOOR —— 串行跑联动链（见 CloudLockChain）。
                //   每一步都等云端回执（车端执行确认）才发下一步，中间不加任何 sleep。
                // ★ 3.14.150 / 3.14.177：这个分支的文案要跟着**锁车动作配置**走 ——
                //   只勾「锁车」时 CloudLockChain.chain() 只返回一条 lock（单锁车），
                //   再报"联动完成"就是假消息，通知/台账都会误导用户。
                //   ⚠ 3.14.177 起不再叫"四联动"：步骤是**多选**的，可能只有一两步。
                //     文案统一成"联动 / 锁车"两态，与蓝牙侧 BleScanService 的
                //     "蓝牙联动 / 蓝牙锁车" 保持同一个口径。
                // ★★★ 3.16.44（用户 2026-10-18：「手动只锁车 自动保持联动」）：
                //   手动点「锁车」= 单条 LOCKDOOR（与原厂一致），不再带熄火/关车窗联动；
                //   联动语义只保留在自动路径（BleScanService）。viaLabel 相应固定为「云端锁车」。
                val viaLabel = "云端锁车"
                // ★★★ 3.16.34（用户：「手动控制为什么要报错，不是取消拦截了吗」）：
                //   手动路径传 guarded=false —— 手动点按钮绝不被自动路径的风控/频控拦截。
                val oc = com.qinl.car.pub.CloudLockChain.run(
                    onStep = { m -> nativeLog("锁车联动：" + m) },
                    guarded = false,
                    manual = true
                )
                val good = oc.keyOk
                push("onCmd", JSONObject().apply {
                    put("action", "lock")
                    put("ok", good)
                    put("confirmed", good)
                    put("note", when {
                        good -> "已锁车"
                        else -> "未锁上"
                    })
                    put("detail", oc.detail)
                    put("via", viaLabel)
                }.toString())
                ActionFeedback.report(act, "lock", good, viaLabel, oc.detail)
                CmdLogStore.add(act, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = "lock",
                    cn = ActionFeedback.cn("lock"), via = viaLabel, ok = good,
                    detail = oc.detail, costMs = System.currentTimeMillis() - tStart,
                    trigger = "手动", rssi = logRssi(),
                    phone = CmdLogStore.phoneState(act)))
                nativeLog("控车 lock → $viaLabel（${oc.okCount}/${oc.total}）：${oc.detail}")            } else if (action == "windows" && briefBool("engine_on") == true) {
                nativeLog("关窗：车况显示车辆已启动 → 先排一条「熄火」，完成后再关窗")
                push("onCmdChain", JSONObject().apply {
                    put("action", "off"); put("next", "windows")
                    put("text", "车辆未熄火，先熄火再关窗")
                }.toString())
                CloudCmdQueue.submit("off", emptyMap(), object : CloudCmdQueue.Callback {
                    override fun onQueued(id: Int, ahead: Int) { cb.onQueued(id, ahead) }
                    override fun onRunning(id: Int) {
                        push("onCmdRunning", JSONObject().apply {
                            put("action", "off"); put("id", id); put("next", "windows")
                        }.toString())
                    }
                    override fun onDone(
                        id: Int, ok: Boolean, note: String, detail: String, cancelled: Boolean, costMs: Long
                    ) {
                        if (ok && !cancelled) {
                            nativeLog("熄火已成功 → 继续关窗")
                            CloudCmdQueue.submit(action, args, cb)
                        } else {
                            val why = if (cancelled) "30 秒没等到熄火结果" else detail.ifBlank { "未返回原因" }
                            nativeLog("关窗已中止：先熄火这步没成功（$why）")
                            cb.onDone(id, false, "", "关窗已中止 —— 云端关窗要求车辆熄火，先发的「熄火」没成功（$why）",
                                cancelled, costMs)
                        }
                    }
                })
            } else {
                CloudCmdQueue.submit(action, args, cb)
            }
        }
    }

    // ───── 控制日志 / 空调预约台账（★ 2026-09-29 用户要求）─────

    /**
     * ★ 3.14.113：控制记录用的有效信号值 —— 真实 RSSI 恒为负，
     *   -100 / 正数（无效哨兵）一律记 0（界面显示「--」），不误导。
     */
    private fun logRssi(): Int =
        com.qinl.car.pub.BleScanService.lastRssi.let { if (it in -99..-1) it else 0 }

    @JavascriptInterface
    fun cmdLog(): String = CmdLogStore.toJsonArray(act)

    @JavascriptInterface
    fun cmdLogClear() {
        CmdLogStore.clear(act)
        nativeLog("控制日志已清空")
    }




    /**
     * ★ 3.15.113：手机蓝牙适配器是否开着。
     *
     * 为什么需要它（用户 2026-10-14：「蓝牙断开的时候，示波器还是有曲线…
     * 并且界面它不会切换到云端，还是蓝牙」）：断开蓝牙（用户在系统设置里关蓝牙 /
     * 车走远超过广播新鲜期）时，[com.qinl.car.pub.BleScanService.lastFound] 在
     * 「适配器被整个关掉」这条路径上会**卡在最后的值不变**（扫描协程不再产样本，
     * 没有任何东西去翻它）⇒ connected / channel / cmd() 的 bleLive 全部停在「蓝牙」。
     * 适配器关 = 物理上不可能连着车机，通道结论必须立刻翻「云端」。
     *
     * ⚠ 读数异常时保守返回 true —— 不改变原有口径，宁可慢半拍也不误判。
     */
    private fun btAdapterOn(): Boolean = try {
        val am = act.getSystemService(android.content.Context.BLUETOOTH_SERVICE)
            as? android.bluetooth.BluetoothManager
        am?.adapter?.isEnabled == true
    } catch (_: Throwable) { true }

    // ───────────────────────── 蓝牙 ─────────────────────────

    // ★★★ 2026-10-12（用户要求「不让用户手动选择蓝牙地址，跟老版本一样自动选」）：
    //   原 3.14.164 的「扫描附近车机 → 用户点选 → bleBind 核验」三个桥方法
    //   （bleDiscover / bleCars / bleBind）**整体删除** —— 车机地址改由蓝牙钥匙自动带下来：
    //     · 登录直取 ⇒ 云端返回的 bluetoothMacAddress（见 BydLoginKeyFetch.prepareLegacyLogin）；
    //     · 扫码授权 ⇒ 扫码返回的车机地址（见 WatchQrService）；
    //     · 都无 ⇒ BleScanService.autoLearn 扫到 + 握手验证通过即自动绑定。
    //   用户不再需要、也无法手动选车机。

    // ★★★ 2026-10-12（用户要求）：原 bleUnbind()（界面「解绑车机」）一并删除 —— 前端无入口，
    //   车机绑定由蓝牙钥匙全自动管理，不提供手动解绑。

    // ★★★ 2026-10-03 建 / 3.15.13 改：原「登录直下发」整条链路已删除 ——
    //   doSyncBleKey / syncBleKey / keySync / BleKeyServerSync / BydLocal.bleKey 全部移除。
    //   理由：那条路给的 dk 车机一律回 2bd8 0x60 拒（10-01 全天实测），还会覆盖掉好钥匙。
    //
    //   ★ 3.15.13（用户 2026-10-09：「去掉扫码授权这个按钮，包括出二维码的这个功能」）：
    //   **蓝牙钥匙的唯一来源现在 = 登录直连**（[BydLoginKeyFetch.prepareLegacyLogin]）——
    //   账号登录 → 挖车主手机号（`empowerMobile`）+ 云端取 `blueToothPassword` → legacy 直控。
    //   不扫码、不出码、不碰 dk。（依据：2026-10-09 交接文档 §1~§5，已实机跑通 + 飞行模式验证。）

    @JavascriptInterface
    fun bleState(): String = try {
        /* ★★★ 3.23.75（用户 2026-11-15「APP 特别卡」）—— **耗时埋点**。
         *
         * 现场（diag-20261115-183530）：14 次「主线程已连续阻塞 3000ms」的栈**全部**落在
         * 本函数内（3587 的 JSONArray 解析 6 次 / 3595 的 toString 6 次 / push 的 quote 2 次），
         * 且**全部由 `MainActivity.onResume` 触发**，一次都不是示波器的 200ms 循环。
         *
         * 光看栈只能知道「卡在 JSON」，不知道「是数据太大、还是某个 getter 慢」。
         * 所以这里直接量：总耗时 + 构造/序列化分段 + triggers 条数 + 结果长度。
         * 超 150ms 才记一条（正常情况下是 0 日志，不污染诊断包）。
         */
        val _t0 = android.os.SystemClock.uptimeMillis()
        val rt = act.getSharedPreferences(BleRuntime.PREFS, android.content.Context.MODE_PRIVATE)
        val _o = JSONObject().apply {
            /* ★ 3.23.75：下面这两个值原来在一次 bleState 里被**重复求值**：
             *   `isKeyReady` 走一次 Android Keystore 解密（华为机型上是 TEE 往返，
             *   单次数十毫秒），`BLE_TARGET_MAC` 走一次加密库读 —— 各算 2~3 遍纯属白烧。
             *   先取一次，后面全部复用。 */
            val _keyReadyNow = try {
                BydBleKeyManager.getInstance(act).isKeyReady ||
                    com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()
            } catch (_: Throwable) { false }
            val _macNow = CredentialManager.get(CredentialManager.BLE_TARGET_MAC)
            put("running", com.qinl.car.pub.BleScanService.isRunning)
            put("state", com.qinl.car.pub.BleScanService.proximityState)
            // ★ 3.15.9x：示波器「息屏取样本」诊断开关状态（回显给开关）。
            put("diagMode", com.qinl.car.pub.BleScanService.diagMode)
            // ★★★ 3.20.82：**-100 是哨兵，不是读数**，不能下发给界面。
            //   `lastRssi = if (bleValid) rawSample else -100` —— 读失败时它就是 -100，
            //   而前端任何「有值就当实测」的支路都会把它画成贴着底部的死线 / 显示「-100 dBm」。
            //   这里直接不下发该字段（JSON null），前端 `st.rssi == null` 即「本轮无读数」。
            val _rssiNow = com.qinl.car.pub.BleScanService.lastRssi
            put("rssi", if (_rssiNow in -120..-1) _rssiNow else JSONObject.NULL)
            // ★ 3.14.26（用户：「信号值要极为稳定」）：把**去极值平均**后的 RSSI 也给出去。
            //   瞬时 rssi 抖动大，界面动画直接吃它就会一闪一灭；平均值稳得多。
            //   rssiAvg = null（JSON null）表示当前窗内没有有效样本 → 界面显示「--」。
            val _avg = com.qinl.car.pub.BleScanService.lastRssiAvg
            put("rssiAvg", if (_avg.isNaN()) JSONObject.NULL else _avg)
            // ★★★ 3.15.104（用户：「自动控车判断为什么用的不是处理后的曲线值？」）：
            //   把**判定实际用的净化值（judged）**一并下发 —— 示波器「判定曲线」实时那段
            //   原来取的是 rssiAvg（功率域平均窗 med，不参与判定）⇒ 曲线和判决依据对不上
            //   （只有从原生历史读回的那段才是 judged）。现在曲线 = 判定值，同源。
            //   null = 本轮没有有效样本，曲线断开。
            val _jd = com.qinl.car.pub.BleScanService.lastJudged
            put("rssiFilt", if (_jd == Int.MIN_VALUE) JSONObject.NULL else _jd)
            put("found", com.qinl.car.pub.BleScanService.lastFound)
            // ★★ 3.14.27（用户：「我连了蓝牙，那个『立即连接』是不是该显示『已连接』」）：
            //   界面按钮此前拿 proximityState=='near' 当"已连接"，可「靠近判定」是另一回事 ——
            //   手机与车钥匙的 BLE 已经扫到/握手通过，就该显示「已连接」，与远近无关。
            // ★★★ 3.14.170（用户 2026-10-07：「后台链接了 前端没显示」）：
            //   原来这里只看 `lastFound || handshakeVerified`，而这两个现在是
            //   `evaluateProximity()` 里的同一个 `sampleValid`
            //   （= GATT 连着 **且** RSSI 落在 -95..-1、即 3.14.143 的"连接态有效样本"）
            //   ⇒ **只要这一秒 RSSI 没读到 / 弱于 -95，它就翻假**，哪怕 BLE 链路明明连着：
            //   界面圆环会从「已连接」闪回「守护中 / 重新连接」——
            //   用户看到的就是「后台连上了、前端没显示」。
            //   ★ 3.15.92 纯广播模式：以「扫到过本车（判定样本有效）」为准 ——
            //   最近扫到 = 车在收得到的范围内；「信号弱」交给 RSSI 数字去表达。
            // ★ 3.15.113（用户 2026-10-14「蓝牙断开的时候，界面还是蓝牙」）：
            //   加**适配器级**判据 —— 手机蓝牙被整个关掉时扫描协程不再产样本，
            //   lastFound/handshakeVerified 会卡在最后的值不变 ⇒ 标签永远停在「蓝牙优先」。
            //   适配器关 = 物理上不可能连着车机，通道结论必须立刻翻「云端」。
            //   ⚠ 读数异常时保守返回 true（不改变原有口径，宁可慢不可错）。
            // ★ 3.16.90 三修：采样抖动不许把角标打成闪烁 —— 读到过就保持 [CONN_HOLD_MS]。
            // ★ 3.20.16 回滚 3.20.14：isLive() 判据比 RSSI 新鲜度**更苛刻**（控车让路 pausedUntil、
            //   重连瞬间的 WAIT_RETRY 都会让它瞬间 false），3+1 秒容错全被去掉 ⇒ 角标/波形断口
            //   反而更多。恢复原判据：lastFound/handshakeVerified + 1 秒保持。
            val _adapterOn = btAdapterOn()
            val _svcOn = com.qinl.car.pub.BleScanService.isRunning
            val _rawConn = _adapterOn && _svcOn &&
                (com.qinl.car.pub.BleScanService.lastFound ||
                    com.qinl.car.pub.BleScanService.handshakeVerified)
            if (_rawConn) connSeenAt = System.currentTimeMillis()
            val _connHold = _rawConn ||
                (connSeenAt > 0L && System.currentTimeMillis() - connSeenAt <= CONN_HOLD_MS)
            // ★★★ 3.20.82（用户：「环不绿、曲线死，其实连着」）—— **三态，不再二态**。
            //
            //   旧判据只吃 lastFound / handshakeVerified，而它俩 = 当轮 `bleValid`
            //   = 「3 秒内 readRemoteRssi 回过一个有效值」。外设被 autoConnect 常连后不再发
            //   可连接广播，连接态 RSSI 又会被车机偶发拒绝 ⇒ RSSI 一断，「已连接」就翻假，
            //   环灰、曲线断，用户以为蓝牙坏了。
            //
            //   现在：ATT 层三条硬证据优先 ——
            //     · isLive()           已认证（可直发控车帧）        → live（绿）
            //     · isConnected()      GATT 已连、认证中              → standby（琥珀）
            //     · hasClient()        autoConnect 客户端已登记白名单  → standby（琥珀）
            //   只有**会话压根没起来**（未绑定车机 / 只用广播）时，才退回上面的 RSSI 口径。
            //   ⚠ 3.20.16 曾把 isLive() 直接当 connected，让路/重连瞬间整段为假 ⇒ 整版回滚；
            //     所以这一次让路期（isYielding）与「连上未认证」都落在 standby，不落 down。
            val _nowLink = System.currentTimeMillis()
            val _ds = BleDirectSession
            val _dsLive = _ds.isLive()
            val _dsConnected = _ds.isConnected()
            val _dsClient = _ds.hasClient()
            val _dsYield = _ds.isYielding()
            // ★★★ 3.21.06：给「待命」加寿命 —— 距最后一次活证据多久。
            //   原来 hasClient()（gatt != null）一旦为真就永远为真，人走出几公里界面还写「待命」。
            val _dsQuiet = try { _ds.quietForMs() } catch (_: Throwable) { Long.MAX_VALUE }
            val _link = linkTruth.evaluate(
                _nowLink,
                _adapterOn,
                _ds.isEnabled(),
                _dsLive,
                _dsConnected,
                _dsClient,
                _dsYield,
                _svcOn && _connHold,
                _dsQuiet
            )
            put("connected", LinkTruth.isConnected(_link))
            put("link", LinkTruth.key(_link))
            put("linkText", LinkTruth.text(_link))
            put("linkDetail", LinkTruth.detail(_link, _dsYield, _dsConnected, _dsClient))
            // ★ 2026-09-26：GATT 加签握手是否通过。界面靠它区分「真扫到的 RSSI」
            //   和「没扫到广播、只是握手通了」的兜底估值，不把估值冒充实测值。
            put("handshake", com.qinl.car.pub.BleScanService.handshakeVerified)
            put("mac", _macNow)
            /* ★★★ 3.25.08（用户「把 BLE5 还是 BLE3 显示到示波器右上角 MAC 前面」）：
               车机世代三态给前端 —— `ble5` / `ble3` / `""`（还没认出车）。
               和 `isBle5Car()` 同一份落盘值（`CredentialManager.BLE_CAR_GEN`），
               前端只负责拼在 MAC 前面显示，不自己猜。 */
            put("bleGen", try { CredentialManager.carGenLabel() } catch (_: Throwable) { "" })
            put("name", CredentialManager.get(CredentialManager.BLE_TARGET_NAME).ifBlank { "BYD 车钥匙" })
            // ★ 3.14.79：老钥匙可用也算就绪（登录了就算）。
            put("keyReady", _keyReadyNow)
            // ★★ 2026-09-29（用户：「空调开关 链接蓝牙时候 没有蓝牙标签」）：
            //   界面必须能一眼看出"现在点下去走的是蓝牙还是云端"，
            //   所以通道结论在原生侧算好直接给 —— JS 不自己瞎猜。
            //   判据与 WebBridge.cmd() 里 `bleTryable` 的门控同源：有 MAC + 钥匙就绪 + 真的连上了。
            val _hasMac = _macNow.isNotBlank()
            // ★ 3.14.79：与 cmd() 的 keyOk 逐字同源（含老钥匙），别各写各的。
            // ★ 3.23.75：复用上面已经求过一次的 _keyReadyNow —— 判据完全相同，只是不再重复解密。
            val _keyOk = _keyReadyNow
            // ★ 3.14.66：加 isRunning —— 与 cmd() 的 bleLive 门控**逐字同源**，
            //   否则会出现"标签说走蓝牙、实际却走云端"的错位。
            // ★ 3.15.113：与 connected 同源加适配器判据（手机蓝牙关掉 → 通道立刻翻云端）。
            // ★ 3.20.82 的「isLive() || lastFound」判据已在 3.26.84 收口为下方状态判据。
            // ★ 3.23.75：`_adapterOn` / `_dsLive` 上面已经求过（判 connected 时用的同一份事实），
            //   这里直接复用 —— 原来又各调一次 btAdapterOn() 与 BleDirectSession.isLive()。
            // ★★★ 3.26.84：与 cmd() 的 bleLive **逐字同源**（isLive || isHandshaking）。
            //   原来这里还认 lastFound / handshakeVerified（=「最近扫到过」），
            //   会出现「标签写蓝牙、点下去因为没认证直接走云端」的错位 —— 也正是用户说的"试"。
            val _bleUsable = _adapterOn && _hasMac && _keyOk && com.qinl.car.pub.BleScanService.isRunning &&
                (_dsLive || com.qinl.car.pub.bluetooth.BleDirectSession.isHandshaking())
            put("channel", if (_bleUsable) "ble" else "cloud")
            put("channelText", if (_bleUsable) "蓝牙" else "云端")
            // ★ `bleArmed` = **蓝牙这条通道到底能不能用**（有车钥匙 MAC + 钥匙已授权）。
            //   它比上面的 `channel` 宽：不要求这一刻真的扫到广播 ——
            //   WebBridge.cmd() 的 bleTryable 用的就是这一档判据，
            //   所以"控制卡片上那枚蓝牙角标"必须跟它同源，
            //   否则会出现「点了确实走蓝牙，角标却不亮」的错位（用户报的"没有蓝牙标签"）。
            put("bleArmed", _hasMac && _keyOk)
            // ★ 3.14.110 建 / ★ 3.15.13 改：没有 dk 但老钥匙可用时，来源如实写，而不是「未授权」。
            //   ⚠ 3.15.13：原「老钥匙·扫码授权」分支已删 —— 扫码链路整个移除（2026-10-09 用户），
            //     现在 legacy 就绪**只可能**来自「登录直连」（账号 + 挖到的车主号 + 蓝牙密码）。
            put("keySrc", CredentialManager.get(BleRuntime.KEY_SRC).ifBlank {
                if (com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()) "本机凭据"
                else "未授权"
            })
            // ★★★ 3.14.107 建 / 3.15.13 改：**本车协议族**（车端 authBluetoothProtocol）——
            //   登录直连取 watchInfo 时自动识别并落盘。
            //   界面据此显示「老钥匙 / DK 新钥匙」并告诉用户走哪种方案；
            //   空串 = 还没判别过 → 界面引导用户去填账号保存（保存即自动识别）。
            put("btFamily", CredentialManager.get(CredentialManager.BLE_AUTH_PROTO).trim())
            // ★★★ 3.16.x（用户「品牌获取之后还要获取车型和年份」）：顶栏「品牌 · 车型（年份）」三件套。
            //   · brand = BrandOverride 品牌键→中文名（1=王朝网…5=方程豹，协议口径）；
            //     未识别（键空）→ 英文名兜底 → 也空 → 空串，前端按「无品牌」处理，绝不编。
            //   · model = 车况 brief 缓存里的 model（= 车辆列表 modelName 的净化值，账户线）；
            //     brief 还没跑过就回落 CredentialManager("car_model")（扫码线落盘值）；再没有 → 空串。
            //   · year = 车型名里「XXXX款」提取的年份数字。云端**没有**独立年款字段（全库 grep 零命中），
            //     这是唯一实证来源（实机样本「2023款秦PLUS DM-i」，BydLocal.kt）；没有 → 空串。
            //   ⚠ bleState 心跳每秒都推 —— model/year 按 lastBriefAt 缓存，别每秒重 parse 一遍 114 字段。
            put("brand", com.qinl.car.pub.byd.BrandOverride.brandCn(
                com.qinl.car.pub.byd.BrandOverride.brandKey)
                ?: com.qinl.car.pub.byd.BrandOverride.brandName)
            if (carTitleAt != lastBriefAt) {
                carTitleAt = lastBriefAt
                carTitleModel = runCatching {
                    JSONObject(lastBriefJson).optString("model", "").trim()
                }.getOrDefault("").ifEmpty { CredentialManager.get("car_model").trim() }
                // ★ 2026-12-07（用户「有小灰灰的时候不显示24款」）：车名来自自定义别名
                //   (autoAlias)时，别名已是私人叫法，不再挂 VIN 推算的官方年款(24款)。
                //   brief.model_is_alias 由 BydLocal 组包写入，与车名显示同源。
                val modelIsAlias = runCatching {
                    JSONObject(lastBriefJson).optBoolean("model_is_alias", false)
                }.getOrDefault(false)
                if (modelIsAlias) {
                    carTitleYear = ""
                } else {
                    carTitleYear = Regex("(\\d{4})款").find(carTitleModel)?.groupValues?.get(1).orEmpty()
                    // ★ 3.16.x：车型名不带「XXXX款」时从 VIN 第 10 位年款码解；
                    //   解不出保持空串，前端不显示年份（绝不编造）。
                    if (carTitleYear.isEmpty()) carTitleYear = vinYearOf()
                }
            }
            put("model", carTitleModel)
            put("year", carTitleYear)
            put("rssiEnter", CredentialManager.getInt(CredentialManager.RSSI_ENTER, -70))
            put("rssiExit", CredentialManager.getInt(CredentialManager.RSSI_EXIT, -80))
            // ★★★ 3.20.62（用户「加入口袋遮挡自动调节信号值功能」）：把补偿态下发，
            //   设置页那一行才能显示「现在是否在兜里 / 阈值实际被下移了多少」——
            //   否则用户改完阈值看到波形线不动，会以为功能没生效。
            put("pocketOn", if (com.qinl.car.pub.PocketSense.inPocket) 1 else 0)
            put("pocketAvail", if (com.qinl.car.pub.PocketSense.isAvailable()) 1 else 0)
            put("pocketOffset", com.qinl.car.pub.PocketSense.offsetDb())
            put("pocketLearn", com.qinl.car.pub.PocketSense.learnDb())
            put("pocketState", com.qinl.car.pub.PocketSense.stateLabel())
            /* ★ 3.26.70：媒体蓝牙链路整体删除 —— mediaSuppress / mediaSupUnlock / mediaSupLock /
               mediaSupActive / mediaLinked / mediaBound / mediaBoundName / mediaBoundHeadset 全部下线。
               车内外与在车边判定改由信标 + 蓝牙车况帧（0x23/0x28/0x36）承担。 */
            put("incarState", com.qinl.car.pub.InCarProbe.inCarStateCode())
            // ★★★ 3.23.57（用户 2026-11-15）：示波器标题栏那颗「车内拦截」按钮 ——
            //   cabinGuard = 拦截开关当前状态；cabinHasTel = 这台车到底会不会上报车况
            //   （会 ⇒ 角标说 DK 那套；不会 ⇒ 说老钥匙那套）。
            put("cabinGuard", try { com.qinl.car.pub.CabinPresence.isInterceptOn() } catch (_: Throwable) { true })
            put("cabinHasTel", try { com.qinl.car.pub.CabinPresence.hasTelemetry() } catch (_: Throwable) { false })
            /* ★★★ 3.24.88（用户 2026-11-21）：车辆启动状态拦截自动锁车。
               engineGuard = 开关值；engineRunning = 此刻车是不是着着（null = 没读到新鲜车况）。 */
            put("engineGuard", try {
                com.qinl.car.pub.wui.BleRuntime.engineGuardLock(act)
            } catch (_: Throwable) { false })
            put("engineRunning", try {
                com.qinl.car.pub.wui.BleRuntime.engineRunningNow()
            } catch (_: Throwable) { null })
            // ★★★ 3.23.63（用户 2026-11-15「覆盖安装的用户已经反映识别到错误的问题」）：
            //   cabinHasTel 只能说明「有没有收到过 0x3D」，不是钥匙类型。
            //   keyFamily 才是原生造控车帧时实际分叉用的那套（"dk" / "legacy" / "unknown"），
            //   存在 SP 里、覆盖安装不丢 —— 界面文案以它为准，cabinHasTel 只当兜底。
            put("keyFamily", try { com.qinl.car.pub.CabinPresence.keyFamily() } catch (_: Throwable) { "unknown" })
            // ★★★ 3.26.134：DK 车但本机 dk 材料缺失 —— 界面必须说真话：
            //   类型仍是「新钥匙」，但不能显示成「老钥匙/已就绪」，并给「主账户扫码恢复」的入口。
            put("dkMissing", try {
                com.qinl.car.pub.CredentialManager.keyFamily() == "dk" &&
                    CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim().isEmpty()
            } catch (_: Throwable) { false })
            put("oldKeyCar", try { com.qinl.car.pub.CabinPresence.isOldKeyCar() } catch (_: Throwable) { false })
            // ★ 3.15.103：`debounceCount` 字段已删除（去抖次数/确认轮数整体移除，前端 #inDeb 输入框同删）。
            // ★ 3.14.14：音效开关（主页右上角 🔊/🔇）
            put("sound", com.qinl.car.pub.ActionFeedback.soundEnabled(act))
            put("autoNear", rt.getBoolean(BleRuntime.AUTO_NEAR, true))
            put("autoFar", rt.getBoolean(BleRuntime.AUTO_FAR, true))
            // ★★★ 3.24.82：WiFi 补锁（离开锁车卡片里的开关）
            put("wifiRelock", BleRuntime.wifiRelockOn(act))
            // ★★★ 3.24.05：nearTrend / nearTrendWinMs 两个字段删除（趋势解锁自 3.22.22 已删，
            //   前端入口 3.22.22 就没了，这两个键已无读取方）。
            // ★★★ 3.16.70（用户「改成纯直连模式，不给用户选择权利」）：
            //   `alwaysConn` 恒 true；`gattProbeStatus` 原本回显的是**已废弃的探针**（恒"未运行"），
            //   排查时会让人以为「连接没工作」—— 现在改为直连会话的真实状态。
            //   `gattProbeStatus` 这个键名保留（老前端/诊断脚本可能仍在读），值同直连状态。
            put("alwaysConn", true)
            put("bleDirectStatus", try { BleDirectSession.statusText() } catch (_: Throwable) { "未启动" })
            put("gattProbeStatus", try { BleDirectSession.statusText() } catch (_: Throwable) { "未启动" })
            // ★ 3.15.114「临时下车」：勾选后暂停走近解锁/离开锁车（不熄火）
            put("tempPark", rt.getBoolean(BleRuntime.TEMP_PARK, false))
            // ★★★ 3.24.36：纯云端指令三开关回显（总开关在扫码授权页，单独两个在自动解锁/锁车页）
            put("pureCloud", BleRuntime.pureCloudAll(act))
            put("pureCloudNear", BleRuntime.pureCloudNear(act))
            put("pureCloudFar", BleRuntime.pureCloudFar(act))
            // ★★★ 3.20.22：拉门自动上电 —— 开关 + 用户选的指令（start / ac_on）
            put("doorStart", BleRuntime.doorStart(act))
            /* ★ 3.24.13：解锁即上电（与拉门上电二选一，指令/判据来源复用下面两项）。 */
            put("unlockStart", BleRuntime.unlockStart(act))
            /* ★★★ 3.26.48：「自动上电」区块第三颗 —— 刹车上电（老钥匙熄火踩刹车 → 0xFA）。
               存储复用 [MicroRemoteGate.onBrakePressed] 读的 `micro.brakePower` 键。 */
            put("brakeStart", AdvancedConfig.bool("micro.brakePower"))
            put("doorStartCmd", BleRuntime.doorStartCmd(act))
            // ★★★ 3.20.26：判据来源二选一（ble / cloud）。
            // ★★★ 3.20.31（用户 2026-10-27）：云端延迟不再可填、窗口固定 60 秒，
            //   界面不再有延时输入框 ⇒ `doorStartCloudDelayMs` 字段保留只为兼容，
            //   前端不再渲染它，桥方法 setDoorStartCloudDelay 已删除。
            // ★ 3.20.36（用户 2026-10-27 14:26）：「把开门上电延时 3 秒取消」⇒ 该值现为 **0**（解锁即开始查）。
            put("doorStartSource", BleRuntime.doorStartSource(act))
            put("doorStartCloudDelayMs", BleRuntime.doorStartCloudDelayMs())
            put("doorStartCloudWindowMs", BleRuntime.doorStartCloudWindowMs())
            // ★ 3.14.150 / 3.14.177：锁车联动配置（界面「自动化」卡片回显用）。
            //   `lockChain`（布尔）保留 —— 老版本前端还在读它，语义 = 有没有联动步骤；
            //   `lockSteps`（逗号分隔字符串）是 3.14.177 起的新字段，多选界面按它回显。
            //   两者**同源**（都由 CredentialManager.lockSteps() 推导），不会互相打架。
            put("lockChain", CredentialManager.lockChainEnabled())
            put("lockSteps", CredentialManager.lockSteps().joinToString(","))
            // ★★★ 3.20.39（用户 2026-10-27）：锁车 / 熄火**先后顺序**回显（"lock" / "off"）。
            //   前端「锁车动作」卡用它在两个按钮之间高亮；改值走 setLockOrder 桥。
            //   三条通道（蓝牙 / 云端 / 小爱）都经 CredentialManager.lockChainOrder 读它。
            put("lockOrder", CredentialManager.lockOrder())
            // ★★★ 3.20.26（用户 2026-10-26）：联动**步骤间隔**回显（ms，0~3000，**默认 0 = 不等待**）。
            //   前端「锁车动作」卡的输入框按它回显；改值走 setLockGap 桥。
            put("lockGapMs", com.qinl.car.pub.bluetooth.BleLinkage.lockStepGapMs())
            // ★ 用户 2026-10-26：「锁车复核时间 放在联动选择的那个下面」
            //   ⇒ `auto.recheckLockMs` 从「波形采样调整」挪到「锁车动作」卡，这里补一个回显字段。
            //   值本身仍从 AdvancedConfig 读（key / 范围 / 读取点都没动），只是让它有个可回显的口子。
            put("lockRecheckMs", AdvancedConfig.long("auto.recheckLockMs"))
            // ★ 3.23.8：媒体形态开关已删，不再回显 media_style。
            // ★★★ 3.16.86（用户）：保活卡「低频扫描保活」开关回显（字段 low_scan，'1'=开，默认关）。
            // ★★★ 3.24.21（用户 2026-11-17）：这个开关的语义已改成「3.15 常驻扫描档」——
            //   开 = 进程内 LOW_LATENCY 广播扫描一直挂着，扫到本车即催建直连（见 BleScanService.legacyScanOn）。
            //   ⇒ 回显必须只反映**用户自己设的值**：BLE5 车机的自动稀疏采样是另一套（keepaliveLowScan），
            //     跟这个开关无关，不能再把它冒充成"已开"（否则置灰的开关亮着，用户会以为自己开了 3.15 档）。
            //   `low_scan_forced` 仍然传：BLE5 时前端置灰并说明「本车已自动稀疏采样，这一项不用开」。
            val ble5 = try { CredentialManager.isBle5Car() } catch (_: Throwable) { false }
            put("low_scan", if (AdvancedConfig.bool("keepalive.lowScan")) "1" else "0")
            put("low_scan_forced", if (ble5) "1" else "0")
            // ★★★ 3.26.100（用户「老钥匙蓝牙连接慢毛病 … 能不能开放一个选项？比如说连接频率什么的」）：
            //   连接加速档回显（字段 fast_connect，'1'=开，默认关）。
            //   开 = 常驻快扫（等价 lowScan）+ 重连更密 + 版本帧多给一轮同连接机会。
            put("fast_connect", if (AdvancedConfig.bool("ble.fastConnect")) "1" else "0")
            // ★★★ 3.21.83（用户 2026-11-09）：**停采原因码** —— 示波器「重新连接」按钮的角标靠它。
            //   固定五档（wifi / sched / charge / media / manual），见 AutoPause.stopReasonCode；
            //   空串 = 当前没在停采。前端不再解析 free-form 的 idleReason。
            put("stopReason", try { com.qinl.car.pub.AutoPause.stopReasonCode(act) } catch (_: Throwable) { "" })
            // ★★★ 3.15.91（用户）：示波器触发标注（判定达成的解锁/锁车时刻）—— 前端画竖线用。
            // ★★★ 3.23.75：**不再走 `JSONArray(scopeTriggersJson())` 的三轮往返**
            //   （构造→toString→parse 回来→再序列化）。这里直接拿 JSONArray，省掉两轮。
            put("triggers", com.qinl.car.pub.BleScanService.scopeTriggersArray())
            // ★★★ 2026-11-02：锁车「没锁好」报警自定义铃声回显。
            //   注意：这两个 key 挂在 "notify" 组，而 AdvancedConfig.dump() 只遍历 GROUPS
            //   （notify 不在 GROUPS 里，故意不进高级设置页）⇒ 前端 advOf() 读不到它们的值。
            //   所以回显必须走这里，和 media_style / low_scan 同一个口子。
            put("lockAlarmSound", if (AdvancedConfig.bool("notify.lockAlarmSoundEnable")) "1" else "0")
            put("lockAlarmSoundName", AdvancedConfig.text("notify.lockAlarmSoundName"))
            put("lockAlarmVibrate", if (AdvancedConfig.bool("notify.lockAlarmVibrate")) "1" else "0")
        }
        val _tBuilt = android.os.SystemClock.uptimeMillis()
        val _s = _o.toString()
        val _tEnd = android.os.SystemClock.uptimeMillis()
        // ★ 3.23.75：>150ms 才记（正常 <30ms，安静时不占日志）。
        if (_tEnd - _t0 >= 150L) {
            val _line = "[慢·bleState] 总 ${_tEnd - _t0}ms｜构造 ${_tBuilt - _t0}ms｜" +
                "序列化 ${_tEnd - _tBuilt}ms｜triggers ${com.qinl.car.pub.BleScanService.scopeTriggerCount()} 条｜" +
                "长度 ${_s.length} 字符"
            try { AppLog.add(_line) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4187", swE) }
        }
        _s
    } catch (_: Throwable) {
        // ★ JavaBridge 线程抛异常 = 进程崩溃（JS 启动必调本方法），失败给安全空状态
        // ★★★ 3.20.82：这里原来塞 `rssi = -100`，等于"读不到状态"时编一个实测读数发给前端。
        //   改成 null + link=down，界面按「未连接 / 无读数」渲染，不拿哨兵冒充实测。
        JSONObject().apply {
            put("running", false)
            put("state", "unknown")
            put("rssi", JSONObject.NULL)
            put("link", "down")
            put("linkText", "未连接")
            put("linkDetail", "状态读取失败")
        }.toString()
    }

    /**
     * 启动采集（示波器 / 桌卡同一语义）。
     *
     * ★★★ 3.21.51（用户 2026-11-07）：「**启动必须用户手动**」。
     *
     * 旧实现只调 `BleScanService.start()` —— 而 start() 第一道闸就是
     * `userPauseOn` ⇒ 手动停过之后再点「启动」，会被自己的拦截挡掉，**点了等于没点**。
     * 所以这里必须先落盘 `setBgPaused(false)`，再 start。顺序不能反：
     * start() 是同步读 prefs 的，先 start 后落盘会读到旧值。
     */
    @JavascriptInterface
    fun keeperStart() {
        try {
            BleRuntime.setBgPaused(act, false)
            com.qinl.car.pub.BleScanService.start(act)
            ui.postDelayed({ push("onBleState", bleState()) }, 900)
        } catch (t: Throwable) {
            push("onBle", JSONObject().put("ok", false).put("msg", "启动失败：" + (t.message ?: "")).toString())
        }
    }

    /**
     * 停止采集 = 全停（长连接 + 前台服务 + 通知 + 所有自愈闹钟）。
     *
     * ★★★ 3.21.51：顺序必须是**先断长连接再停服务** —— 反过来的话 onDestroy 里
     *   还会去碰 GATT，而车机只接受一条 BLE 连接，残留连接会让下次启动连不上。
     *   落盘（bg_pause）与撤通知分别在 [BleScanService.stop] / [BleScanService.onDestroy]。
     */
    @JavascriptInterface
    fun keeperStop() {
        try {
            try { com.qinl.car.pub.bluetooth.BleDirectSession.stop() } catch (swE: Throwable) { AppLog.swallow("web.bridge:4235", swE) }
            com.qinl.car.pub.BleScanService.stop(act)
            ui.postDelayed({ push("onBleState", bleState()) }, 500)
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:4238", swE) }
    }

    // ── ★★★ 3.20.64：桌面图标（三套内置，设置页可换）────────────────────
    //
    //   用户 2026-10-30：「更换图标为白色这个，然后把其他两个内置，在设置里面可以更换」。
    //   Android 的桌面图标运行时改不了，实现是 3 个 activity-alias + 组件开关，
    //   细节与"为什么图标会消失再出现"都写在 [com.qinl.car.pub.IconSwitcher] 里。

    /** 三套图标 + 当前生效的那套 + 缩略图（base64 PNG）。 */
    @JavascriptInterface
    fun iconList(): String = try {
        com.qinl.car.pub.IconSwitcher.listJson(act)
    } catch (_: Throwable) {
        "{\"cur\":\"\",\"list\":[]}"
    }

    /**
     * ★ 3.20.66：把图标钉回桌面（用户 2026-10-30 附图：桌面上一个图标都没有）。
     * 返回 {ok, msg}；msg 直接给人看。
     */
    @JavascriptInterface
    fun iconPin(): String = try {
        val msg = com.qinl.car.pub.IconSwitcher.requestPin(act)
        nativeLog("外观：$msg")
        JSONObject().put("ok", msg.startsWith("已请求")).put("msg", msg).toString()
    } catch (t: Throwable) {
        "{\"ok\":false,\"msg\":\"请求失败：${t.javaClass.simpleName}\"}"
    }

    /** 切换桌面图标。返回 {ok, msg, data}（data 是最新的列表，前端直接重渲染）。 */
    @JavascriptInterface
    fun iconSet(id: String): String {
        // ★ 3.20.67（用户「让用户能自定义图片」）：custom 这条不是换 alias，
        //   而是"记下 custom + 钉一张带用户图的桌面快捷方式"。没选过图就直接拒绝。
        if (id == com.qinl.car.pub.IconSwitcher.CUSTOM &&
            !com.qinl.car.pub.IconSwitcher.customReady(act)
        ) {
            return "{\"ok\":false,\"msg\":\"先从相册选一张图\",\"data\":" + iconList() + "}"
        }
        val ok = try { com.qinl.car.pub.IconSwitcher.apply(act, id) } catch (_: Throwable) { false }
        // 图标选择也是"用户配置"⇒ 让存档/本地备份跟着更新（改完立刻清数据也不丢）
        if (ok) try { confArchive() } catch (swE: Throwable) { AppLog.swallow("web.bridge:4280", swE) }
        // ★ 3.20.68：换完立刻重刷常驻通知 —— 通知里的 small/large 图标都要当场跟上，
        //   不能等下一轮 2 秒心跳（隐藏/静音渠道下那一轮可能根本不重建）。
        if (ok) try { com.qinl.car.pub.BleScanService.requestNotifyRefresh() } catch (swE: Throwable) { AppLog.swallow("web.bridge:4283", swE) }
        val name = com.qinl.car.pub.IconSwitcher.ALL.firstOrNull { it.id == id }?.name
            ?: if (id == com.qinl.car.pub.IconSwitcher.CUSTOM) "自定义图片" else id
        return try {
            val msg = when {
                !ok -> "切换失败（这个桌面可能不允许改图标入口，换回原图标即可）"
                // ★ 3.20.67：自定义图不能改 alias 的 icon，得靠钉一张快捷方式才在桌面上可见
                id == com.qinl.car.pub.IconSwitcher.CUSTOM ->
                    "已用自定义图片 —— 点下面「把图标放回桌面」，把带这张图的图标钉到桌面"
                else -> "已换成「$name」—— 看下桌面：旧图标消失、新图标出现，是系统行为"
            }
            JSONObject()
                .put("ok", ok)
                .put("msg", msg)
                .put("data", iconList())
                .toString()
        } catch (_: Throwable) {
            "{\"ok\":false,\"msg\":\"切换失败\"}"
        }
    }

    /**
     * ★★★ 3.20.67（用户 2026-10-30）：「**让用户能自定义图片**」。
     *
     * 打开系统相册 → 选中图 → 居中裁方 + 缩到 512 → 存成当前图标。
     * 与 [pickImage] 同一个套路（JavaBridge 线程用 latch 等结果，不卡 UI）。
     * 选完**不自动钉桌面**（系统弹窗会打断用户操作）；前端提示他点一下「把图标放回桌面」。
     */
    @JavascriptInterface
    fun iconPick(): String {
        pickerActive = true
        val latch = java.util.concurrent.CountDownLatch(1)
        iconPicked = false
        iconLatch = latch
        ui.post {
            try {
                val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                act.startActivityForResult(Intent.createChooser(pick, "选择图标图片"), REQ_PICK_ICON)
            } catch (_: Throwable) {
                pickerActive = false   // ★ 3.20.82：拉起失败复位，同 pickImage
                iconPicked = false
                latch.countDown()
            }
        }
        try {
            latch.await(120, java.util.concurrent.TimeUnit.SECONDS)
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:4332", swE) }
        iconLatch = null
        val ok = iconPicked
        // ★ 3.20.68：用户刚选完图 —— 通知里的图标当场换成新图（不等心跳）
        if (ok) {
            try { confArchive() } catch (swE: Throwable) { AppLog.swallow("web.bridge:4337", swE) }
            try { com.qinl.car.pub.BleScanService.requestNotifyRefresh() } catch (swE: Throwable) { AppLog.swallow("web.bridge:4338", swE) }
        }
        return try {
            JSONObject()
                .put("ok", ok)
                .put(
                    "msg",
                    if (ok) "已换成你选的图 —— 点「把图标放回桌面」把新图钉到桌面"
                    else "没有选图（取消或读取失败）"
                )
                .put("data", iconList())
                .toString()
        } catch (_: Throwable) {
            "{\"ok\":false,\"msg\":\"选图失败\"}"
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // ★★★ 3.15.82（用户 2026-10-11：「整一个高级设置。把所有能调的参数放出来，
    //   并且附上说明。连点关于 5 次才能调出。」）
    //
    //   全 App 里那些原本写死在代码里的可调参数（扫描窗口 / 超时 / 重试 / 周期 / 阈值 …）
    //   的集中读写口。参数表与读写逻辑都在 [com.qinl.car.pub.AdvancedConfig]；
    //   这里只做「导给前端 / 收前端的改」两件事。
    //   前端入口 = 设置页「关于」卡片标题**连点 5 次**（见 app.js initAdvEntry）。
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * 把所有参数（分组 + 每项的当前值/默认值/范围/说明）导给前端。
     * 前端每次打开面板、每次改动后都会重新拉一次（保证回显与原生一致）。
     */
    @JavascriptInterface
    fun advParams() {
        try {
            push("onAdvParams", com.qinl.car.pub.AdvancedConfig.dump())
        } catch (t: Throwable) {
            push("onAdvParams", "{\"error\":\"" + (t.message ?: "dump failed") + "\"}")
        }
    }

    /** 改一个参数并回推最新全量（越界的数值由原生按表里的 min/max 夹取）。 */
    @JavascriptInterface
    fun advSet(key: String, value: String) {
        val ok = com.qinl.car.pub.AdvancedConfig.set(key, value)
        nativeLog(if (ok) "高级设置：$key = $value" else "高级设置：拒绝写入 $key = $value（未知键或非法值）")
        // ★ 3.20.63：`bgstop.*` 是「后台停扫」的判定参数 —— 改完必须当场重判一次，
        //   否则用户把门槛从 -70 调到 -60，界面灰字立刻显示"信号弱不停扫"，
        //   但服务其实还停着，要等到下一次网络事件才对齐（看着像没生效）。
        if (ok && key.startsWith("bgstop.")) {
            // ★ 3.26.108：同上 —— 门槛改完必须用**最新**信号重判，不吃 3 秒缓存。
            try { com.qinl.car.pub.wui.BleRuntime.invalidateWifiCache() } catch (swE: Throwable) { AppLog.swallow("web.bridge:4388", swE) }
            try { com.qinl.car.pub.AutoPause.sync(act, "改停扫门槛") } catch (swE: Throwable) { AppLog.swallow("web.bridge:4389", swE) }
        }
        // ★ 3.20.64：高级参数（含媒体卡片四键、阈值、锁车次序…）也是"自定义配置"，
        //   改完必须进存档 —— 原来这里一片空白，清数据后这些自然回不来。
        if (ok) confArchive()
        advParams()
    }



    /** ★ 3.15.21（#231）：阈值方案 —— **进入阈值**（RSSI，dBm，范围 -90~-30，默认 -70）。 */
    @JavascriptInterface
    fun setRssiEnter(v: String) {
        v.trim().toIntOrNull()?.let {
            CredentialManager.putInt(CredentialManager.RSSI_ENTER, it.coerceIn(-90, -30))
        }
        nativeLog("进入阈值已更新")
    }

    /** ★ 3.15.21（#231）：阈值方案 —— **离开阈值**（RSSI，dBm，范围 -100~-40，默认 -80）。 */
    @JavascriptInterface
    fun setRssiExit(v: String) {
        v.trim().toIntOrNull()?.let {
            CredentialManager.putInt(CredentialManager.RSSI_EXIT, it.coerceIn(-100, -40))
        }
        nativeLog("离开阈值已更新")
    }

    /* ★ 3.26.70：setCarBtSuppress / setCarBtSupLock 两个桥随媒体抑制一起删除。
       磁力子选项（setCarBtSupMagUnlock / setCarBtSupMagLock）保留，见下。 */

    /**
     * ★★★ 3.24.36：**首页空调预设 → 后端镜像**（AirPreset）。
     *
     *   前端空调面板的 温度滑条 / 内外循环 / 时长 每次变动时调一次：
     *   `AndroidBridge.setAirPreset(temp, cycle, min)`。卡片「智能空调」、
     *   拉门上电/解锁上电走云端开空调时按这份发，不再回落云端默认 22℃。
     *   三个值都合法才落库（防半套预设）；返回 "1"=已同步 / "0"=被拒。
     */
    @JavascriptInterface
    fun setAirPreset(temp: String, cycle: String, min: String): String {
        val ok = com.qinl.car.pub.AirPreset.save(
            act,
            temp.trim().toIntOrNull() ?: -1,
            cycle.trim().toIntOrNull() ?: -1,
            min.trim().toIntOrNull() ?: -1,
        )
        return if (ok) "1" else "0"
    }

    // ════════════════ ★★★ 3.24.36（用户「预约充电必须搞定」）══════════════════
    //   端点/参数/轮询协议见 BydCar.saveChargingSchedule 注释（海外域实车验证）。
    //   ⚠ 仅账户域（比亚迪账号密码）可用 —— 扫码会话域没有 smartCharge 端点；
    //     没填账号时保存会抛 NotConfigured，文案如实透给前端，不编成功。

    /** 预约充电参数记忆（qinl_runtime，前端回显用；非敏感）。 */
    private fun cbPrefs() = act.getSharedPreferences("qinl_runtime", android.content.Context.MODE_PRIVATE)

    /**
     * 保存预约充电计划（异步执行；返回 "1"=已受理 / "0"=参数非法）。
     * argsJson: {"start":"22:30","end":"full"|"07:00","way":"s"|"e"|"0,1,2,3,4","on":"1"|"0"}
     * 结果走台账 + 通知（ActionFeedback.report）；前端 2 秒后 chargeBookingGet 拉真实状态。
     */
    @JavascriptInterface
    fun chargeBookingSet(argsJson: String): String {
        val args = try { org.json.JSONObject(argsJson) } catch (_: Throwable) { return "0" }
        val startRaw = args.optString("start").trim()
        val endRaw = args.optString("end").trim()
        val way = args.optString("way").trim()
        val on = args.optString("on", "1") == "1"
        /* ★★★ 3.26.158（用户 2026-12-07「充电预约时间有问题·对照官方细查」）：
         *   旧正则 `[01]?\d` 允许 "9:15" 这种**单位数小时**原样穿透上云 —— 官方若严格按
         *   "HH:MM" 两位解析就会错位（这正是「时间不对」的典型形态）。现在把
         *   "9:15" → "09:15" 规范化后再校验、再落记忆、再下发，**不再拒绝也不放行怪格式**。
         *   timeZone 空串维持不变（海外域实车验证过的形态，国内无实测反证，不动）。 */
        val hm = Regex("^(\\d{1,2}):(\\d{2})$")
        fun normHm(s: String): String? {
            val m = hm.find(s) ?: return null
            val h = m.groupValues[1].toIntOrNull() ?: return null
            val mm = m.groupValues[2].toIntOrNull() ?: return null
            if (h !in 0..23 || mm !in 0..59) return null
            return "%02d:%02d".format(h, mm)
        }
        val start = normHm(startRaw) ?: return "0"
        val end = if (endRaw == "full" || endRaw.isEmpty()) "full" else (normHm(endRaw) ?: return "0")
        if (way != "s" && way != "e" && way != "0,1,2,3,4") return "0"
        // 参数记忆（回显用，先落再发 —— 发送失败记忆也保留，用户改完再存即可）
        cbPrefs().edit()
            .putString("charge_booking_pref", org.json.JSONObject()
                .put("start", start).put("end", end).put("way", way)
                .put("on", if (on) "1" else "0").toString())
            /* ★ 3.26.148 审计补：给 chargeBookingGet 留一个「刚保存过」的时间戳，
               保存后的第一次读取要能穿透 10 秒节流（否则返回的是保存前旧快照）。 */
            .putLong("charge_booking_save_at", System.currentTimeMillis())
            .apply()
        scope.launch {
            val t0 = System.currentTimeMillis()
            /* ★★★ 3.24.37（用户「账户登录的能用，扫码的肯定也能用」）：
               账户域已配置 → 走账户域（实测稳）；否则 → 扫码域 watch 直发（探测口径，
               云端不认如实报错）。两条线字段同源，前端零改动。 */
            val acct = try { com.qinl.car.pub.byd.BydLocal.isConfigured() } catch (_: Throwable) { false }
            val via = if (acct) "预约充电(账户)" else "预约充电(扫码)"
            try {
                val r = withContext(Dispatchers.IO) {
                    if (acct) com.qinl.car.pub.byd.BydLocal.saveChargingSchedule(start, end, way, on)
                    else com.qinl.car.pub.cloud.WatchCloud.smartChargeSave(start, end, way, on)
                }
                val ok = r["ok"] == true
                val unconfirmed = r["unconfirmed"] == true
                /* ★★★ 3.24.37：saveOrUpdate 受理响应本身就是一份计划快照（watch 域顶层平铺
                   chargeStartTimeHour/soc/fullChargeState…）→ 落 charge_booking_json，
                   前端 cbRefreshSnap 立刻回显，不用等下一次 homePage。 */
                try {
                    val resp = r["resp"]
                    if (resp is Map<*, *>) {
                        cbPrefs().edit().putString("charge_booking_json",
                            org.json.JSONObject(resp as Map<*, *>).toString()).apply()
                    }
                } catch (swE: Throwable) { AppLog.swallow("web.bridge:4507", swE) }
                val txt = when {
                    ok -> "预约充电已保存（$start ~ ${if (end == "full") "充到满" else end}）"
                    unconfirmed -> "预约充电已下发，云端未回终态 —— 请稍后在比亚迪 App 确认"
                    else -> "预约充电保存结果未知"
                }
                nativeLog("预约充电 ▶ $txt")
                ActionFeedback.report(act, "charge_booking", ok || unconfirmed, via, txt)
            } catch (e: Throwable) {
                val why = e.message ?: e.javaClass.simpleName
                nativeLog("预约充电 ▶ 失败：$why")
                ActionFeedback.report(act, "charge_booking", false, via, "保存失败：$why")
            }
        }
        return "1"
    }

    /**
     * 读预约充电计划：**同步返回上次快照**（立即），同时后台拉一次 homePage 刷新快照。
     * 前端模式：调本方法 → 拿到的是最近快照 → 1.5 秒后再调一次拿刚刷到的。
     */
    @JavascriptInterface
    fun chargeBookingGet(): String {
        scope.launch {
            try {
                /* ★★★ 3.24.37（diag-20261119-064721）：homePage 8 分钟被拉 233 次
                   （前端 cbRefreshSnap 死循环已修）—— 这里再加 10s 节流双保险：
                   高频调用时后台拉取直接跳过，同步返回的快照照旧。 */
                val now = System.currentTimeMillis()
                val last = cbPrefs().getLong("charge_booking_pull_at", 0L)
                /* ★ 3.26.148 审计补：保存后的第一次读取必须穿透 10s 节流。
                   「进账户页 → 填时间 → 保存」通常 <10s，此时 4s 后的刷新会被下面
                   直接 return 掉，前端拿到的还是**保存前的旧计划**，用户以为没保存。
                   条件写成「上次拉取早于本次保存」⇒ 每次保存只多放行一次，
                   不会退化成 3.24.37 那种狂拉（那次是自调 setTimeout 死循环）。 */
                val savedAt = cbPrefs().getLong("charge_booking_save_at", 0L)
                val afterSave = savedAt > last && now - savedAt < 60_000L
                if (!afterSave && now - last < 10_000L) return@launch
                cbPrefs().edit().putLong("charge_booking_pull_at", now).apply()
                /* ★★★ 3.24.37：账户域已配置走账户域，否则扫码域直发（同 save 分派口径）。 */
                val acct = try { com.qinl.car.pub.byd.BydLocal.isConfigured() } catch (_: Throwable) { false }
                val r = withContext(Dispatchers.IO) {
                    if (acct) com.qinl.car.pub.byd.BydLocal.chargingHome()
                    else com.qinl.car.pub.cloud.WatchCloud.smartChargeHome()
                }
                /* ★★★ 3.24.51（用户实测）：账户域顺带读一次 rc/getBookingList ——
                   原厂的「预约列表 + 是否允许设置」走这条，homePage 只是当前计划的快照。
                   返回 {"allowSetting":1,"configData":0,"listInfo":[]}。
                   读失败不影响主快照；原文落诊断日志，方便下一次看 listInfo 的字段结构。 */
                if (acct) {
                    try {
                        val bl = withContext(Dispatchers.IO) { com.qinl.car.pub.byd.BydLocal.bookingList() }
                        val n = (bl["listInfo"] as? List<*>)?.size ?: -1
                        nativeLog("预约列表 ▶ allowSetting=${bl["allowSetting"]} configData=${bl["configData"]} " +
                            "listInfo=${if (n >= 0) "${n}条" else bl["listInfo"]}｜" +
                            org.json.JSONObject(bl).toString().take(500))
                    } catch (t: Throwable) {
                        nativeLog("预约列表 ✗ ${t.message ?: t.javaClass.simpleName}")
                    }
                }
                /* ★★★ 3.24.53（用户：我是扫码版本，要用扫码打通预约充电）：
                   **扫码域也探一下** `watch/control/rc/getBookingList` ——
                   依据只有一条：watch 域确实存在 rc 族（getStatusNow/remoteAwakeRequest/
                   remoteControl/remoteControlResult 四个已实证），列表接口按同族规律补一个前缀。
                   纯只读，失败不影响主快照，成败都落日志当探测结果。 */
                if (!acct) {
                    try {
                        val bl = withContext(Dispatchers.IO) {
                            com.qinl.car.pub.cloud.WatchCloud.bookingListProbe()
                        }
                        if (bl == null) {
                            nativeLog("预约列表(扫码) ✗ watch/control/rc/getBookingList 不可用")
                        } else {
                            val n = (bl["listInfo"] as? List<*>)?.size ?: -1
                            nativeLog("预约列表(扫码) ▶ allowSetting=${bl["allowSetting"]} " +
                                "configData=${bl["configData"]} listInfo=${if (n >= 0) "${n}条" else bl["listInfo"]}｜" +
                                org.json.JSONObject(bl).toString().take(500))
                        }
                    } catch (t: Throwable) {
                        nativeLog("预约列表(扫码) ✗ ${t.message ?: t.javaClass.simpleName}")
                    }
                }
                cbPrefs().edit().putString("charge_booking_json",
                    org.json.JSONObject(r).toString()).apply()
                /* ★ 快照摘要进诊断日志（用户「云端的数据应该怎么获取」）：密文在 HTTP 日志里
                   看不到，把解析后的关键字段落一条明文。 */
                try {
                    val dto = r["smartChargeDto"]
                    val brief = if (dto is Map<*, *>) {
                        val keys = listOf("startChargeTime", "endChargeTime", "status",
                            "chargeStartTimeHour", "chargeStartTimeMinute", "fullChargeState",
                            "fullHour", "fullMinute", "soc", "planType", "chargeLimitPercent")
                        keys.joinToString(" ") { k -> "$k=${dto[k]}" }
                    } else "raw=" + (r["raw"]?.toString()?.take(180) ?: r.toString().take(180))
                    nativeLog("预约充电快照 ▶ $brief")
                } catch (swE: Throwable) { AppLog.swallow("web.bridge:4602", swE) }
            } catch (e: Throwable) {
                /* ★ 3.24.53：失败必须留一条诊断行 —— 以前只写进 charge_booking_json，
                   扫码用户点开预约页没数据时，日志里**一个字都没有**，无从查因。 */
                nativeLog("预约快照 ✗ ${e.message ?: e.javaClass.simpleName}")
                cbPrefs().edit().putString("charge_booking_json",
                    org.json.JSONObject().put("err", e.message ?: e.javaClass.simpleName).toString()).apply()
            }
        }
        return cbPrefs().getString("charge_booking_json", "") ?: ""
    }

    /** 预约充电参数记忆（前端回显 chargeBookingSet 落的那份）。 */
    @JavascriptInterface
    fun chargeBookingPref(): String = cbPrefs().getString("charge_booking_pref", "") ?: ""


    /**
     * ★★★ 3.23.57（用户 2026-11-15）：「这个开关是用来做 抑制的  它不影响车内和车外的判决
     *   但是他影响的是 判决之后是否拦截  打开就拦截  关闭就不能拦截」
     *
     *   示波器标题栏那颗按钮。**只切拦截**：判定照跑、判定格照显示，关掉后
     *   自动解锁/锁车与磁力手势都不再吃这条判据（= 回到 3.23.52 的手感）。
     */
    @JavascriptInterface
    fun setCabinGuard(v: String): String {
        val on = v.trim() == "1"
        try { com.qinl.car.pub.CabinPresence.setInterceptOn(on) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4629", swE) }
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4630", swE) }
        AppLog.add("车内判定拦截 → 请求 " + (if (on) "开" else "关"))
        return try {
            if (com.qinl.car.pub.CabinPresence.isInterceptOn()) "1" else "0"
        } catch (_: Throwable) { if (on) "1" else "0" }
    }

    /**
     * ★★★ 3.24.88（用户 2026-11-21）：
     * 「媒体抑制上面增加一个 车辆启动状态拦截自动锁车的选项 车辆熄火取消拦截」
     *
     * 开 ⇒ 车还在运转（`engine_on == true`，且车况是 90 秒内的）时**不自动锁车**；
     * 熄火后自动恢复，不需要用户回来关。**只拦自动锁车**，手动控车不受影响。
     */
    @JavascriptInterface
    fun setEngineGuard(v: String): String {
        val on = v.trim() == "1"
        try { com.qinl.car.pub.wui.BleRuntime.setEngineGuardLock(act, on) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4647", swE) }
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4648", swE) }
        AppLog.add(
            "车辆启动拦截 → 已" + (if (on)
                "打开（车未熄火时不自动锁车；熄火后自动恢复）"
            else "关闭（车未熄火也照常自动锁车）")
        )
        return try {
            if (com.qinl.car.pub.wui.BleRuntime.engineGuardLock(act)) "1" else "0"
        } catch (_: Throwable) { if (on) "1" else "0" }
    }


    // ★★★ 3.22.16（用户 2026-11-11「取消所有相关的区分 包括界面 用户以前的配置」）：
    //   `setCarBtHfp()` 桥方法**删除** —— 存量用户存过的 CAR_BT_HFP 不再被读取（静默失效，
    //   不需要迁移）。前端 `call('setCarBtHfp')` 已同步移除。

    // ★★★ 3.16.72（用户 2026-10-21「看一下还有什么功能是没有用的？也去掉」）：
    //   `carBtState()` 桥方法**删除** —— 它是 3.16.12 之前媒体蓝牙行的回显接口，
    //   后来前端改成直接读 `bleState()` 里的 mediaSuppress / mediaBound / mediaLinked
    //   （见 WebBridge 组装 bleState 的那段），全仓 grep `call('carBtState')` 为 0 处。
    //   留着只是一条永远没人调的 JSON 组装（每次还白查一遍 A2DP 连接态）。

    // ═══════════════ ★★★ 3.22.18（用户 2026-11-12）：车内判定测试探针 ═══════════════
    //   「做个测试界面 蓝牙信标测试 单纯扫描 判断 磁力检测 都加车内外判据 判据数据自己填
    //     车内抑制自动功能 临时下车 3次磁力变化开启 时长自定义分钟」
    //
    //   实现全在 [com.qinl.car.pub.InCarProbe]，这里只是薄壳。三件事：
    //     · 信标：只扫不连（不占 GATT 槽，绝不碰主链路的连接）
    //     · 磁力：磁力计实时值 + 手填 μT 门槛
    //     · 两个出口：判车内 ⇒ 抑制自动解锁/锁车；磁力突变 3 次 ⇒ 临时下车（只拦锁车）
    //
    //   ⚠ 全部参数独立落盘（SharedPreferences `qinl_incar_probe`），不碰 CredentialManager，
    //     不碰任何既有开关键；总开关默认关 ⇒ 不打开就是零影响。

    private fun incarInit() = com.qinl.car.pub.InCarProbe.init(act)

    @JavascriptInterface
    fun incarStatus(): String = try {
        incarInit()
        /* ★★★ 3.23.16（用户 2026-11-13）：「磁力标签页界面的所有按钮都是失效的
           点了只有个提示」——
           根因：前端 ipPaint() 每秒拿这一份做回显，但磁力页那四个开关存在
           MediaBtProbe（不在 InCarProbe 的 statusJson 里）⇒ 字段永远 undefined
           ⇒ 点完 150ms 就被刷回原样，看起来就是"点不动、只弹个 toast"。
           这里把四项并进同一份返回，前端不用再发第二次请求。 */
        val o = org.json.JSONObject(com.qinl.car.pub.InCarProbe.statusJson())
        o.toString()
    } catch (t: Throwable) {
        org.json.JSONObject().put("ok", 0)
            .put("err", t.message ?: t.javaClass.simpleName).toString()
    }

    /** "1"=开始扫描 / "0"=停止。信标扫描与磁力采样互相独立。 */
    @JavascriptInterface
    fun incarScan(on: String): String {
        incarInit()
        return try {
            if (on.trim() == "1") com.qinl.car.pub.InCarProbe.startScan()
            else com.qinl.car.pub.InCarProbe.stopScan()
        } catch (t: Throwable) {
            "异常：" + (t.message ?: t.javaClass.simpleName)
        }
    }


    /** 选信标（MAC；空串=清除）。只认扫描列表里见过的设备，名字一并记住。 */
    @JavascriptInterface
    fun incarPick(mac: String?): String {
        incarInit()
        return try {
            val r = com.qinl.car.pub.InCarProbe.pickBeacon(mac.orEmpty())
            r
        } catch (t: Throwable) {
            "异常：" + (t.message ?: t.javaClass.simpleName)
        }
    }

    /**
     * ★★★ 3.24.83（用户 2026-11-21）：「读名字」—— 连上去读芯片里的 GATT 0x2A00。
     *
     * 为什么需要它：iBeacon 模式下广播包 31 字节被厂商数据占满，**名字根本不在空中**，
     * 只存在芯片的 GAP 服务里。配置 App 能显示「名字 = sunjing-U8」正是因为它连上去了；
     * 手机蓝牙设置里能看到名字，也是系统替它连了一次。我们不连，就永远只能显示（无名称）。
     *
     * 异步：立刻返回，读到后写日志 + 落盘，列表下一轮刷新（1 秒内）自己就变了。
     */
    @JavascriptInterface
    fun bcnReadName(mac: String?): String {
        incarInit()
        return try {
            val m = mac.orEmpty().trim()
            if (m.isEmpty()) return "MAC 为空"
            com.qinl.car.pub.InCarProbe.readName(m, "界面按钮")
            "已开始读取（最多 8 秒，结果看这一行的名字和日志）"
        } catch (t: Throwable) {
            "异常：" + (t.message ?: t.javaClass.simpleName)
        }
    }



    /**
     * 批量改参数。JSON 里出现哪个键改哪个，缺的键不动：
     * `enabled` `beaconOn` `beaconRssi` `tempMinutes` `tempAwayMin`（>0 进入 / 0 清除）
     */
    @JavascriptInterface
    fun incarCfg(json: String?): String {
        incarInit()
        val P = com.qinl.car.pub.InCarProbe
        return try {
            val o = org.json.JSONObject(json.orEmpty().ifBlank { "{}" })
            if (o.has("enabled")) P.setEnabled(o.optBoolean("enabled", false))
            if (o.has("beaconOn")) P.setBeaconOn(o.optBoolean("beaconOn", true))
            if (o.has("bcnAdd")) {
                val b = o.optJSONObject("bcnAdd")
                if (b != null) P.addBeacon(
                    b.optString("mac", ""),
                    b.optString("role", "in"),
                    b.optString("mode", "sup"),
                    b.optInt("rssi", -70))
            }
            if (o.has("bcnUpdate")) {
                val b = o.optJSONObject("bcnUpdate")
                if (b != null) P.updateBeacon(
                    b.optString("mac", ""),
                    if (b.has("role")) b.optString("role") else null,
                    if (b.has("mode")) b.optString("mode") else null,
                    if (b.has("rssi")) b.optInt("rssi", -70) else null)
            }
            if (o.has("bcnRemove")) P.removeBeacon(o.optString("bcnRemove", ""))
            if (o.has("beaconRssi")) P.setBeaconRssi(o.optInt("beaconRssi", -70))
            if (o.has("tempMinutes")) P.setTempMinutes(o.optInt("tempMinutes", 10))
            if (o.has("tempAwayMin")) P.setTempAway(o.optInt("tempAwayMin", 0), "manual")
            org.json.JSONObject().put("ok", 1).toString()
        } catch (t: Throwable) {
            org.json.JSONObject().put("ok", 0)
                .put("err", t.message ?: t.javaClass.simpleName).toString()
        }
    }

    /* ★ 3.26.70：carBtPaired / carBtBind / carBtClear 三个桥随媒体蓝牙绑定功能删除。 */

    // ★ 3.15.103：原 setDebounceCount（去抖次数，写 CredentialManager.DEBOUNCE_COUNT_V2）已删除 ——
    //   用户指令「去掉解锁和锁车防抖和轮数」，判定改为单帧命中即触发（见 BleScanService 判定链）。

    @JavascriptInterface
    fun setAutoNear(v: String) {
        act.getSharedPreferences(BleRuntime.PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(BleRuntime.AUTO_NEAR, v == "1").apply()
        // ★ 3.20.31：桌面卡片可能把这枚开关摆在「车控功能 1~4」上（图标亮=开/淡=关），
        //   在 App 里改了开关，卡片得当场跟上，而不是等下一次刷车况。
        try { com.qinl.car.pub.widget.CarWidgetProvider.updateAll(act.applicationContext) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4799", swE) }
    }

    @JavascriptInterface
    fun setAutoFar(v: String) {
        act.getSharedPreferences(BleRuntime.PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(BleRuntime.AUTO_FAR, v == "1").apply()
        try { com.qinl.car.pub.widget.CarWidgetProvider.updateAll(act.applicationContext) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4806", swE) }
    }

    /**
     * ★★★ 3.24.82（用户 2026-11-21）：WiFi 补锁开关。
     *
     * 打开时如果「WiFi 停扫」那边一条都没配，当场提示一句 —— 否则用户开了这个开关、
     * 却因为没配 WiFi 而永远等不到触发，只会来问"为什么没用"。
     * （任意 WiFi 模式也算配了：那边勾了「不限 WiFi 名」时 bgWifiAny=true。）
     */
    @JavascriptInterface
    fun setWifiRelock(v: String) {
        val on = v == "1"
        com.qinl.car.pub.WifiRelock.setOn(act, on)
        if (on) {
            val any = try { BleRuntime.bgWifiAny(act) } catch (_: Throwable) { false }
            val hasScene = try {
                com.qinl.car.pub.BgScene.wifi(act).any { it.usable }
            } catch (_: Throwable) { false }
            if (!any && !hasScene) {
                try {
                    android.widget.Toast.makeText(
                        act,
                        "还没配 WiFi：请先到「WiFi 停扫」里设一个 WiFi（或勾选「不限 WiFi 名」），补锁才知道该在哪个 WiFi 下触发",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } catch (swE: Throwable) { AppLog.swallow("web.bridge:4832", swE) }
            }
        }
    }

    // ★★★ 3.24.36（用户）：纯云端指令三开关 —— 总开关在扫码授权页，单独两个在自动解锁/锁车页。
    //   开关本身只落盘；路由侧在读取点生效（WebBridge.cmd / CarActionRunner.execute /
    //   BleScanService.autoAction / DoorStartWatcher），见 BleRuntime.PURE_CLOUD_* 注释。
    @JavascriptInterface
    fun setPureCloud(v: String) {
        BleRuntime.setPureCloudAll(act, v == "1")
        nativeLog("纯云端指令总开关 → ${if (v == "1") "开（所有指令走云端，含自动功能）" else "关"}")
    }

    @JavascriptInterface
    fun setPureCloudNear(v: String) {
        BleRuntime.setPureCloudNear(act, v == "1")
        nativeLog("走近解锁纯云端 → ${if (v == "1") "开（自动解锁不碰蓝牙）" else "关"}")
    }

    @JavascriptInterface
    fun setPureCloudFar(v: String) {
        BleRuntime.setPureCloudFar(act, v == "1")
        nativeLog("离开锁车纯云端 → ${if (v == "1") "开（自动锁车不碰蓝牙）" else "关"}")
    }

    /**
     * ★★★ 3.20.22（用户 2026-10-25）：**拉门自动上电** 总开关。
     *   开 ⇒ 解锁后进入 30s 布防窗（3.24.14 由 60s 收紧），窗内从 0x3D 车况帧拿到「左前门 关→开」就发一次。
     *   关 ⇒ 立刻撤防（窗内残留的布防也不留）。
     */
    @JavascriptInterface
    fun setDoorStart(v: String) {
        val on = v == "1"
        BleRuntime.setDoorStart(act, on)
        if (!on) {
            try { com.qinl.car.pub.DoorStartWatcher.disarm("用户关开关") } catch (swE: Throwable) { AppLog.swallow("web.bridge:4868", swE) }
        }
        nativeLog(
            if (on) "拉门自动上电：已开启（解锁后 ${BleRuntime.DOOR_START_WINDOW_MS / 1000}s 内拉门 → " +
                "${BleRuntime.doorStartCmdCn(BleRuntime.doorStartCmd(act))}；已自动关闭「解锁上电」）"
            else "拉门自动上电：已关闭"
        )
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4875", swE) }
    }

    /**
     * ★★★ 3.24.13（用户 2026-11-17）：**解锁即上电** 总开关。
     *
     * 与「拉门自动上电」**二选一**（打开这个会把那个关掉，反过来也一样）——
     * 两个都开 = 一次上车发两遍 0x02。
     * 发什么、走哪条通道完全复用拉门那两项配置（`setDoorStartCmd` / `setDoorStartSource`）。
     */
    @JavascriptInterface
    fun setUnlockStart(v: String) {
        val on = v == "1"
        BleRuntime.setUnlockStart(act, on)
        if (!on) {
            try { com.qinl.car.pub.DoorStartWatcher.disarm("用户关解锁上电") } catch (swE: Throwable) { AppLog.swallow("web.bridge:4890", swE) }
        } else {
            // 打开「解锁上电」⇒「拉门上电」被自动关掉，可能残留的布防窗一起撤掉
            try { com.qinl.car.pub.DoorStartWatcher.disarm("切到解锁上电") } catch (swE: Throwable) { AppLog.swallow("web.bridge:4893", swE) }
        }
        nativeLog(
            if (on) "解锁即上电：已开启（解锁 → " +
                "${BleRuntime.doorStartCmdCn(BleRuntime.doorStartCmd(act))}；已自动关闭「拉门自动上电」）"
            else "解锁即上电：已关闭"
        )
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4900", swE) }
    }

    /**
     * ★★★ 3.26.48（用户 2026-11-24）：**刹车自动上电** 总开关。
     * 与拉门/解锁上电不互斥（触发点不同）：老钥匙熄火态踩刹车 → 蓝牙直发 0xFA。
     * 闸门（老钥匙 / 熄火 / 冷却）全在 [com.qinl.car.pub.MicroRemoteGate.onBrakePressed]。
     * 存储走 AdvancedConfig `micro.brakePower`（与 onBrakePressed 同键）。
     */
    @JavascriptInterface
    fun setBrakeStart(v: String) {
        val on = v == "1"
        try { AdvancedConfig.set("micro.brakePower", if (on) "1" else "0") } catch (swE: Throwable) { AppLog.swallow("web.bridge:4912", swE) }
        nativeLog("刹车上电：已${if (on) "开启（老钥匙熄火踩刹车 → 发遥控启停上电）" else "关闭"}")
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4914", swE) }
    }

    /**
     * ★★★ 3.20.22：拉门后发哪条指令 —— ★ 3.20.29 起**二选一**（用户：「取消启动 保留上电 开空调」）：
     *   `power`（上电，只走蓝牙，默认）/ `ac_on`（开空调）。
     *   只认这两个值，其它（含存量 `start`）一律按 `power` 存 —— 前端传错也存不出第三种状态，
     *   且与界面显示的后端归一结果一致（不会出现「界面显示上电、实际发启动」）。
     */
    @JavascriptInterface
    fun setDoorStartCmd(v: String) {
        BleRuntime.setDoorStartCmd(act, v)
        nativeLog("拉门后发送：" + BleRuntime.doorStartCmdCn(BleRuntime.doorStartCmd(act)))
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4927", swE) }
    }

    /**
     * ★★★ 3.20.26（用户 2026-10-26）：**拉门判据来源二选一** —— `ble`（0x3D 车况帧，默认）
     *   / `cloud`（云端 leftFrontDoor 轮询）。
     *
     * 用户原话：「出个选项 云端蓝牙二选一……选蓝牙就默认现在的状态。」
     *   · 存 `ble`：3.20.22 原逻辑，一个字没动；
     *   · 存 `cloud`：解锁后延迟 **固定 3 秒** 开始拉云端车况，每秒一次、
     *     **拉满 60 秒窗（57 次）**，读到主驾驶门开就发。
     *     （★★★ 3.20.31 用户 2026-10-27：「云端开门上电窗口期 60 秒，延迟 3 秒固定」）
     * 切换时**立刻撤防**（旧判据的布防窗不能跨判据留着 —— 云端布防还在跑就去读 0x3D，
     * 就是两套判据同时开火）。
     */
    @JavascriptInterface
    fun setDoorStartSource(v: String) {
        BleRuntime.setDoorStartSource(act, v)
        try { com.qinl.car.pub.DoorStartWatcher.disarm("切换判据来源") } catch (swE: Throwable) { AppLog.swallow("web.bridge:4945", swE) }
        nativeLog(
            "拉门判据：" + BleRuntime.doorStartSourceCn(act) +
                if (BleRuntime.doorStartSource(act) == BleRuntime.DOOR_START_SOURCE_CLOUD)
                    "（解锁后 " +
                        (if (BleRuntime.doorStartCloudDelayMs() > 0L)
                            "${BleRuntime.doorStartCloudDelayMs()}ms 开始拉云端车况，"
                        else "立即开始拉云端车况，") +
                        "每 ${BleRuntime.DOOR_START_CLOUD_INTERVAL_MS}ms 查一次（每次换新串号，" +
                        "约 2s 一次真采样）、" +
                        "窗 ${BleRuntime.doorStartCloudWindowMs() / 1000}s 共 " +
                        "${BleRuntime.doorStartCloudMaxPolls()} 次）"
                else "（0x3D 车况帧：左前门 关→开）"
        )
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:4959", swE) }
    }

    /* ★★★ 3.20.31（用户 2026-10-27）：「云端开门上电窗口期 60 秒，延迟 3 秒固定，
          **不再显示延时自定义输入**」⇒ 桥方法 `setDoorStartCloudDelay` 整条删除
         （延迟已是常量，没有可写的东西；前端输入框与回显一并移除）。
         老前端若还调它，只是抛 JS 异常被 WebView 吞掉，不会写坏任何状态。 */



    // ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：
    //   `setAlwaysConn(v)` 桥方法**删除** —— 它是 3.16.28「广播模式 / 常连模式」二选一的入口，
    //   3.16.70 起已固定纯直连（接口保留只为兼容旧前端），现在前端也没人调它了（全仓 grep 0 处），
    //   留着就是一条"传什么都无所谓"的死接口。旧缓存页面若调它只会得到 undefined，
    //   调用点本来就包在 try 里，不会崩。


    /**
     * ★★★ 3.20.81（用户）：保活设置「隐藏最近任务卡片」开关。
     * 3.20.80 旧实现把桌面入口切到 excludeFromRecents=true 的隐藏 alias —— 会导致「点开关 App 直接关闭」
     * 且部分 ROM 回退把开关重置成关（切后台卡片还在）。
     * 现改为运行时生效：本函数只落盘开关；真正的「切后台移除卡片」由 MainActivity 在用户离开前台时
     * 调用 setRecentsHidden(true)（AppTask.setExcludeFromRecents）完成（进程 / 保活服务不受影响）。
     */
    @JavascriptInterface
    fun setHideRecents(v: String) {
        val hide = v == "1" || v.equals("true", true)
        com.qinl.car.pub.IconSwitcher.setHideRecents(act, hide)
        nativeLog("隐藏最近任务卡片：" + (if (hide) "开" else "关"))
    }

    /** ★★★ 3.20.80：读「隐藏最近任务卡片」当前状态（前端回显开关用）。 */
    @JavascriptInterface
    fun hideRecents(): String {
        return if (com.qinl.car.pub.IconSwitcher.isHideRecents(act)) "1" else "0"
    }

    /* ═══════════ ★★★ 3.23.8（用户 2026-11-13）：媒体卡片整条删除 ═══════════
       原 [setMediaStyle]（通知改媒体形态）、[cardCfg]（锁屏四钮目录）、
       [setCardCfg]（四钮写入）三个 JS 接口随媒体形态通知一起移除。
       前端 index.html 的「通知改媒体形态」开关与「卡片中心」区块、app.js 的
       swMediaStyle / cardCfg / onCardCfg 调用已同步删干净。 */

    // ─────────────────── 控制按钮自定义音效（3.16.90 修订版）───────────────────
    //   用户：「音效只分为默认和自定义。自定义点了之后用户可以自定义他想要的。
    //   我们不内置任何自定义音效，我们只有默认音效。」
    //   · 默认 = 内置 WebAudio 合成「叮」（app.js）；自定义 = 用户从手机里挑一段音频，
    //     原生拷到私有目录持久保存，播放走原生 MediaPlayer（WebView 播不了本地文件）。

    /** 音频选择请求码（与 [REQ_PICK_IMAGE] 互斥，均由 MainActivity.onActivityResult 转发） */
    private val REQ_PICK_SOUND = 0x9E22
    private var sndLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var sndResult: String? = null
    /** ★ 3.20.1：本次选择器是为哪个按钮打开的（onActivityResult 落盘时用） */
    @Volatile private var sndPendAct: String = ""

    /* ★★★ 3.20.1（用户：「自定义音效每个按钮用户自定义的时候是要区分开的。为什么你现在设置
       一个自定义，后面的都是一样的」）：
       根因 = 落盘文件名固定为 `filesDir/btn_custom_sound`，后选的直接覆盖先选的，
       所有按钮只能共用一份。现改为 **一个按钮一个文件**：`btn_custom_sound__<act>`
       （act = 按钮的 data-act，如 unlock / lock / trunk_open）。
       ⚠ act 来自 WebView（不可信）⇒ 只允许 `[a-z0-9_]{1,32}`，否则退回全局旧文件，
         防 `../` 路径穿越把文件写到别处。 */
    private val SND_ACT_RE = Regex("^[a-z0-9_]{1,32}$")
    private fun sndSafeAct(actKey: String?): String {
        val a = (actKey ?: "").trim()
        return if (SND_ACT_RE.matches(a)) a else ""
    }

    /** 该按钮的**专属**音效文件（写入用；不做回落，保证各按钮互不覆盖） */
    private fun customSoundWriteFile(actKey: String?): java.io.File {
        val a = sndSafeAct(actKey)
        val n = if (a.isEmpty()) "btn_custom_sound" else "btn_custom_sound__$a"
        return java.io.File(act.filesDir, n)
    }

    /** 读该按钮的专属文件；act 为空时读 3.20.0 及以前那份全局文件（仅兼容旧调用） */
    private fun customSoundFile(actKey: String? = ""): java.io.File =
        customSoundWriteFile(actKey)

    /**
     * 打开系统音频选择器 → 拷贝到私有目录 → 返回原文件名（展示用）。
     * 跑在 JavaBridge 线程，latch 阻塞等结果（同 [pickImage]）；取消 / 失败 → 空串。
     * ★ 3.20.1：[actKey] = 哪个按钮的音效，落盘分文件保存。
     *   ⚠ 形参不能叫 `act` —— 会遮蔽本类的 Activity 字段 [act]，`act.startActivityForResult` 直接编不过。
     */
    @JavascriptInterface
    fun pickSound(actKey: String): String {
        nativeLog("打开音效选择器 act=" + sndSafeAct(actKey))
        pickerActive = true
        sndPendAct = sndSafeAct(actKey)
        val latch = java.util.concurrent.CountDownLatch(1)
        sndResult = null
        sndLatch = latch
        ui.post {
            try {
                val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "audio/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                act.startActivityForResult(Intent.createChooser(pick, "选择自定义音效"), REQ_PICK_SOUND)
            } catch (_: Throwable) {
                pickerActive = false   // ★ 3.20.82：拉起失败复位，同 pickImage
                sndResult = ""
                latch.countDown()
            }
        }
        val ok = try { latch.await(120, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) { false }
        sndLatch = null
        val r = if (ok) (sndResult ?: "") else ""
        sndResult = null
        sndPendAct = ""
        return r
    }

    /**
     * 播放自定义音效（音量 0-100 由 JS 传）。
     * 返回："ok" = 已播放；"miss" = 该按钮没有自定义音效文件（前端回落默认音）。
     */
    /** 音效播放线程池（cached：并行播、线程复用 —— 3.20.15 自查项：既不每次点击 new 线程，也不让第二声排队）。 */
    private val sndPlayExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "btn-sound").apply { isDaemon = true }
        }

    @JavascriptInterface
    fun playBtnSound(actKey: String, vol: String): String {
        /* ★★★ 3.20.49（用户：「静音按钮要对 APP 所有的音效生效」）：
           这里是「手动按钮自定义音」的唯一播放点。前端 sndPlay 已经先判了一道，
           原生这里再判一道 —— 两边同步才能保证「关了就真的一声都没有」；
           返回 "muted" 而不是 "miss" —— miss 会让前端回落合成音，那就又响了。 */
        if (!com.qinl.car.pub.ActionFeedback.soundEnabled(act)) return "muted"
        /* ★★★ 3.20.83（用户：「自定义音效点了『默认』不恢复」）：该按钮在原生偏好里明确选了
           「默认」（qinl_btnsnd id.<act> 存在且 ≠ custom）⇒ 即使自定义文件还在
           （旧版本残留 / 删除失败），也不播自定义 —— 点「默认」必须真回落。 */
        val aNow = sndSafeAct(actKey)
        if (aNow.isNotEmpty()) {
            val pid = try { btnSndPrefs()?.getString("id.$aNow", "") ?: "" } catch (_: Throwable) { "" }
            /* ★★★ 3.24.41：内置音效（`builtin:qinl_f01`）—— 试听同样走原生铃声流，
               与自动控车同一条 [com.qinl.car.pub.ActionFeedback.playBuiltinRes]。
               播放成功也打 BtnSoundMark，动作结束时 report 不再叠一声原厂音。 */
            if (pid.startsWith(com.qinl.car.pub.ActionFeedback.BUILTIN_PREFIX)) {
                val rn = pid.substring(com.qinl.car.pub.ActionFeedback.BUILTIN_PREFIX.length)
                val v01 = (vol.toFloatOrNull() ?: 70f).coerceIn(0f, 100f) / 100f
                if (com.qinl.car.pub.ActionFeedback.builtinResId(act, rn) == 0) return "miss"
                com.qinl.car.pub.BtnSoundMark.mark(aNow)
                if (com.qinl.car.pub.ActionFeedback.playBuiltinRes(act, rn, v01, "试听")) return "ok"
                com.qinl.car.pub.BtnSoundMark.clear(aNow)
                return "miss"
            }
            if (pid.isNotEmpty() && pid != "custom") return "miss"
        }
        val f = customSoundFile(actKey)
        if (!f.isFile || f.length() <= 0L) return "miss"
        val v = (vol.toFloatOrNull() ?: 70f).coerceIn(0f, 100f) / 100f
        try {
            /* ★★★ 3.20.8（用户：「自定义后还是默认音效+自定义音效，应该只播自定义」）：
               这里播了自定义音，就**打个标记** —— 动作结束后的 ActionFeedback 看到标记
               就把自己的原厂音让出来，不再叠一声（细节见 [com.qinl.car.pub.BtnSoundMark]）。 */
            com.qinl.car.pub.BtnSoundMark.mark(sndSafeAct(actKey))
            sndPlayExecutor.execute {
                var mp: android.media.MediaPlayer? = null
                var holdMs = 3_000L
                var started = false
                try {
                    mp = android.media.MediaPlayer()
                    mp.setDataSource(f.absolutePath)
                    mp.setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    mp.setVolume(v, v)
                    mp.prepare()
                    mp.start()
                    /* ★★★ 3.23.7：这是第三条独立播放路径（另两条在 ActionFeedback 里）。
                       登记进同一条「自定义音槽位」，连点试听 / 试听撞上自动控车时不再叠音。 */
                    com.qinl.car.pub.ActionFeedback.beginCustomSound(mp)
                    started = true
                    // ★ 3.21.48：按用户文件的实际时长播（最长 10 秒）。与自动控车那条共用
                    //   [com.qinl.car.pub.ActionFeedback.holdMsFor]，两处口径不许漂移。
                    holdMs = com.qinl.car.pub.ActionFeedback.holdMsFor(mp)
                } catch (t: Throwable) {
                    com.qinl.car.pub.AppLog.add(
                        "[音效] 试听自定义音失败 act=" + sndSafeAct(actKey) +
                            "（${t.javaClass.simpleName}: ${t.message}）")
                    /* ★★★ 3.23.46：**失败必须补一声 + 撤销让位标记**。
                       这条路径是"先 mark、再异步播、对前端恒返回 ok"——
                       异步这一段失败时，前端以为原生响了（不再放 WebAudio），
                       3~8 秒后 report 又因为标记而让位 ⇒ 整个动作一声都没有。
                       现场表现就是「点了解锁、车开了、没声音」，最容易被说成"音效失效"。
                       现在：撤标记（让 report 正常出声）+ 当场补原厂音（用户点下去就有反馈）。 */
                    com.qinl.car.pub.BtnSoundMark.clear(aNow)
                    try {
                        com.qinl.car.pub.ActionFeedback.playOfficial(
                            act, aNow.ifEmpty { "unlock" }, true)
                    } catch (swE: Throwable) { AppLog.swallow("web.bridge:5156", swE) }
                }
                if (started) {
                    /* ★ 3.26.189：sleep 到点后可能还在响（duration 估短），改等播完再 release。
                       与自动控车两条路径共用 ActionFeedback.holdTillDone，口径不漂移。 */
                    com.qinl.car.pub.ActionFeedback.holdTillDone(mp, holdMs)
                }
                com.qinl.car.pub.ActionFeedback.endCustomSound(mp)
                try { mp?.release() } catch (swE: Throwable) { AppLog.swallow("web.bridge:5162", swE) }
            }
            return "ok"
        } catch (_: Throwable) {
            return "miss"
        }
    }


    /**
     * ★★★ 3.24.41（用户「内置音效库」）：**未选中也能试听** —— 面板里点内置音效列表
     * 先响一声再决定要不要用（与「自定义音」必须先选文件不同）。
     * 返回 "muted" = 全局静音 / "ok" = 已播 / "miss" = 资源不存在。
     */
    @JavascriptInterface
    fun playBuiltinSound(resName: String, vol: String): String {
        if (!com.qinl.car.pub.ActionFeedback.soundEnabled(act)) return "muted"
        val n = (resName ?: "").trim()
        if (n.isEmpty()) return "miss"
        val v01 = (vol.toFloatOrNull() ?: 70f).coerceIn(0f, 100f) / 100f
        return if (com.qinl.car.pub.ActionFeedback.playBuiltinRes(act, n, v01, "试听")) "ok" else "miss"
    }

    /**
     * ★★★ 3.20.15（用户「统一音效」）：前端把该按钮的音量偏好同步给原生 ——
     *   音量原存 localStorage，自动控车/桌面卡片播自定义音时前端不在场，原生只能自己读。
     *   音效面板改音量时同步一次 + 每次进界面批量同步一次（存量用户升级后也能对上）。
     */
    @JavascriptInterface
    fun setBtnSoundVol(actKey: String, vol: String) {
        val a = sndSafeAct(actKey)
        if (a.isEmpty()) return
        val v = (vol.toFloatOrNull() ?: 70f).coerceIn(0f, 100f).toInt()
        com.qinl.car.pub.AdvancedConfig.set("btnsnd.vol.$a", v.toString())
    }

    // ── ★ 3.20.82：自定义音效配置（哪个按钮用自定义音 / 音量 / 文件名）原生持久化 ──
    //   原来只存 WebView localStorage，Android 在存储压力下会静默清空 localStorage，
    //   表现为「设过的自定义音效 / 按钮配置读不回来」。这里用独立 SharedPreferences 做系统记录，
    //   每次启动都读得到。⚠ clear app data 仍会清空（那是系统行为，无法保留）。
    private val BTNSND_PREFS = "qinl_btnsnd"
    private fun btnSndPrefs() = try {
        act.getSharedPreferences(BTNSND_PREFS, android.content.Context.MODE_PRIVATE)
    } catch (_: Throwable) { null }

    @JavascriptInterface
    fun sndLoad(actKey: String): String {
        return try {
            val a = sndSafeAct(actKey)
            val p = btnSndPrefs() ?: return "{}"
            JSONObject().apply {
                put("id", p.getString("id.$a", ""))
                put("vol", p.getInt("vol.$a", 70))
                put("name", p.getString("name.$a", ""))
            }.toString()
        } catch (_: Throwable) { "{}" }
    }

    @JavascriptInterface
    fun sndStore(actKey: String, json: String): String {
        return try {
            val a = sndSafeAct(actKey)
            if (a.isEmpty()) return "0"
            val o = JSONObject(json.ifBlank { "{}" })
            val p = btnSndPrefs() ?: return "0"
            p.edit().apply {
                if (o.has("id")) putString("id.$a", o.optString("id", "")) else remove("id.$a")
                if (o.has("vol")) putInt("vol.$a", o.optInt("vol", 70)) else remove("vol.$a")
                if (o.has("name")) putString("name.$a", o.optString("name", "")) else remove("name.$a")
            }.apply()
            "1"
        } catch (_: Throwable) { "0" }
    }

    /**
     * ★ 3.20.83：删除该按钮的自定义音效 —— JS「恢复默认音」入口。
     *   · 删掉专属音文件（[customSoundFile] ⇒ filesDir/btn_custom_sound__&lt;act&gt;，
     *     act 非法时 sndSafeAct 返回空串 ⇒ 直接拒绝，不会误删 3.20.0 那份全局旧文件）；
     *   · 清掉 BTNSND 持久化的 `id.&lt;act&gt;` / `name.&lt;act&gt;`（文件都没了，记录留着会「复活」）；
     *   · **`vol.&lt;act&gt;` 保留** —— 音量是用户的面板偏好，与用哪个音无关，重设自定义音时沿用。
     *   返回："1" = 删除成功（文件本来就不存在也算成功，幂等）；"0" = 失败（文件删不掉 / 存储异常）。
     */
    @JavascriptInterface
    fun delBtnSound(actKey: String): String {
        val a = sndSafeAct(actKey)
        if (a.isEmpty()) return "0"
        var ok = true
        try {
            val f = customSoundFile(a)
            if (f.isFile && !f.delete()) ok = false
        } catch (_: Throwable) { ok = false }
        try {
            btnSndPrefs()?.edit()?.apply {
                remove("id.$a")
                remove("name.$a")
                // vol.$a 有意保留（见方法注释）
            }?.apply() ?: run { ok = false }
        } catch (_: Throwable) { ok = false }
        nativeLog("删除自定义音效 act=$a ok=$ok")
        return if (ok) "1" else "0"
    }

    /**
     * ★ 3.20.83（用户「默认/自定义音效统一走铃声」）：手动点「默认音效」试听 —— 走**原生铃声流**
     *   播原厂默认音（不再用 WebView WebAudio 媒体流），与自定义音、自动控车/锁屏卡/通知栏原厂音统一。
     *   返回："muted" = 全局静音（不响）；"ok" = 已播；"miss" = 原生无音（前端回落 WebAudio 兜底）。
     */
    @JavascriptInterface
    fun playDefaultSound(actKey: String, vol: String): String {
        if (!com.qinl.car.pub.ActionFeedback.soundEnabled(act)) return "muted"
        val v = (vol.toFloatOrNull() ?: 70f).coerceIn(0f, 100f)
        if (v <= 0f) return "ok"
        val a = sndSafeAct(actKey)
        val action = if (a.isEmpty()) "unlock" else a
        return try {
            com.qinl.car.pub.ActionFeedback.playOfficial(act, action, true)
            "ok"
        } catch (_: Throwable) { "miss" }
    }


    // ═══════════ ★★★ 3.21.89 空调参数落地回读 ═══════════

    /**
     * 开空调**成功后**回读车况，把「请求值 → 车机实际值」摊进控制日志。
     *
     * 为什么必须做：这条链已经改了三版，每版都在猜"云端到底认不认参数"——
     *   · 09-17 调试笔记写着「`code=0` 只代表云端收下，判定必须看面板」；
     *   · 同一份笔记还写着「温度字段始终不落地」；
     *   · 而 `OPENAIR` 带参数在早期实验里**恒 code=2**（网络繁忙）。
     * 现在把事实打出来，不再猜：
     *   请求 温度24℃/循环2(内)/时长20分 → 车机 空调开 设定24℃ 循环1
     * 用户把这一行贴过来，`cycleMode` 到底 1=内还是 2=内、温度是 ℃ 还是 scale，
     * 一次就能定死（当前代码按"℃ 用 scale 编码、循环 1=外 2=内"发的）。
     *
     * ⚠ 只记日志，不改台账、不弹通知：这是诊断信息，不是一次用户动作的结果。
     * ⚠ 延迟 7 秒：云端两阶段（trigger → poll）之后车机才把新状态推上来，
     *   立刻读必然读到旧值，那反而会误导。
     */
    private fun verifyAcLanded(args: Map<String, String>) {
        val wantT = args["temp"]?.trim()?.toDoubleOrNull()
        val wantC = args["cycle"]?.trim()?.toIntOrNull()
        val wantMin = args["min"]?.trim()?.toIntOrNull() ?: args["minutes"]?.trim()?.toIntOrNull()
        scope.launch {
            delay(7_000L)
            try {
                // ★ 3.22.21：原来是直连 BydLocal.brief —— 扫码用户在这里恒抛 NotConfigured，
                //   于是这条"空调落地回读"诊断日志对当前唯一在用的通道**从来没生效过**。
                val f = com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
                val gotT = (f["ac_set_temp"] as? Number)?.toDouble()
                val gotC = (f["ac_cycle"] as? Number)?.toInt()
                val on = f["air_on"]
                val reqC = when (wantC) { 1 -> "1(界面上是外)"; 2 -> "2(界面上是内)"; else -> "-" }
                val gotCTxt = when (gotC) {
                    null -> "未上报"
                    1 -> "1"
                    2 -> "2"
                    else -> gotC.toString()
                }
                com.qinl.car.pub.AppLog.add(
                    "空调落地回读：请求 温度${wantT?.let { "${it}℃" } ?: "-"}/循环$reqC/时长${wantMin ?: "-"}分" +
                        " → 车机 空调" + when (on) { true -> "开"; false -> "关"; else -> "未知" } +
                        " 设定温度" + (gotT?.let { "${it}℃" } ?: "未上报") +
                        " 循环" + gotCTxt
                )
                if (wantC != null && gotC != null && wantC != gotC) {
                    /* ★ 3.23.37：车机上报的 `cycleChoice` 与下发的 1/2 口径可能**相反**
                       （1=内/2=外 vs 1=外/2=内）。相反也是“落地了”，不能当成“没落地”——
                       否则每次都会报错，用户反而看不出真假。 */
                    val flipped = when (wantC) { 1 -> 2; 2 -> 1; else -> -1 }
                    if (gotC == flipped) {
                        com.qinl.car.pub.AppLog.add(
                            "空调落地回读：循环**已落地，但车机上报口径相反**" +
                                "（请求 $wantC，车机 $gotC）→ 以车机面板为准；界面回显需翻转"
                        )
                    } else {
                        com.qinl.car.pub.AppLog.add(
                            "空调落地回读：**循环没落地**（请求 $wantC，车机 $gotC）" +
                                " —— 本次同时发了 circleMode 与 cycleMode，两个键都没生效则需查云端是否整包拒绝"
                        )
                    }
                }
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:5344", swE) }
        }
    }

    // ═══════════ ★★★ 3.21.83 一键备车（桥）═══════════
    //
    // 前端只管收藏参数与星期，调度全在原生 [com.qinl.car.pub.CarPrep]：
    //   保存 → 排下一次闹钟（预约时刻 - 10 分钟）→ 到点交给云端 BOOKINGAIR。

    /**
     * ★★★ 3.24.41（用户 2026-11-19「桌面卡片的备车 在 APP 的备车页面单独开一个界面，
     *   让设定这个值吧，**和定时备车区分开**」「**桌面卡片备车不需要定时**」）：
     *   **卡片 / 一键备车自己那份参数**（季节 + 夏冬两套），与 [prepList] 的计划完全无关。
     *   没有星期、没有时刻、没有启用开关 —— 它就不是定时任务。
     */
    @JavascriptInterface
    fun prepManualGet(): String = try {
        val c = com.qinl.car.pub.CarPrep.manualCfg()
        org.json.JSONObject().apply {
            put("ok", true)
            put("season", c.season)
            put("summer", c.summer.toJson())
            put("winter", c.winter.toJson())
            put("summerNow", com.qinl.car.pub.CarPrep.isSummerNow())
        }.toString()
    } catch (t: Throwable) {
        org.json.JSONObject().put("ok", false).put("err", t.message ?: "读取失败").toString()
    }

    /** 保存卡片 / 一键备车参数（`json` = {season, summer, winter}）。 */
    @JavascriptInterface
    fun prepManualSave(json: String): String = try {
        val o = org.json.JSONObject(json)
        com.qinl.car.pub.CarPrep.saveManual(
            com.qinl.car.pub.CarPrep.ManualCfg.from(o)
        )
        org.json.JSONObject().put("ok", true).toString()
    } catch (t: Throwable) {
        org.json.JSONObject().put("ok", false).put("err", t.message ?: "保存失败").toString()
    }

    /** 列出全部备车计划 + 下一次触发时刻（前端回显与倒计时用）。 */
    @JavascriptInterface
    fun prepList(): String = try {
        val arr = org.json.JSONArray()
        com.qinl.car.pub.CarPrep.plans().forEach { p ->
            arr.put(org.json.JSONObject().apply {
                put("id", p.id); put("on", p.on)
                put("days", org.json.JSONArray(p.days)); put("time", p.time)
                /* ★★★ 3.22.04：**season 必须回传**。
                   3.21.92 起 `Plan.season` 就存进了加密库、`Card` 也按它执行，
                   但这个接口一直没把它带给前端 —— 于是：
                     · 列表行上的「夏 / 冬」徽标永远是空的（app.js:7975 读到 undefined）；
                     · 点某一条计划编辑时切不到它自己的季节（app.js:8367），
                       面板仍停在"上次记忆的那一季"，用户以为在改夏季、其实改的是冬季参数，
                       保存后整条计划的季节也跟着被改掉 —— 这正是「测座椅通风，车上却加热」的来路之一。
                   季节存了却不回显，等于没存。 */
                put("season", p.season)
                put("summer", p.summer.toJson()); put("winter", p.winter.toJson())
                put("nextAt", com.qinl.car.pub.CarPrep.nextFireAt(p))
            })
        }
        org.json.JSONObject().apply {
            put("plans", arr)
            put("summerNow", com.qinl.car.pub.CarPrep.isSummerNow())
            put("nextAt", com.qinl.car.pub.CarPrep.nextFireAny())
        }.toString()
    } catch (t: Throwable) {
        org.json.JSONObject().put("plans", org.json.JSONArray()).put("err", t.message).toString()
    }

    /**
     * 保存一条计划（`json` = 单条计划对象）。
     * 返回保存后的计划（带 id），并在原生侧重新排闹钟。
     */
    @JavascriptInterface
    fun prepSave(json: String): String = try {
        val o = org.json.JSONObject(json)
        val p = com.qinl.car.pub.CarPrep.Plan.from(o)
        val saved = com.qinl.car.pub.CarPrep.put(p)
        com.qinl.car.pub.CarPrep.schedule(act)
        org.json.JSONObject().apply {
            put("ok", true); put("id", saved.id)
            put("nextAt", com.qinl.car.pub.CarPrep.nextFireAt(saved))
        }.toString()
    } catch (t: Throwable) {
        org.json.JSONObject().put("ok", false).put("err", t.message ?: "保存失败").toString()
    }

    /** 删除计划：本地删 + **云端同步取消**（若那张计划已经交给过云端）。 */
    @JavascriptInterface
    fun prepDelete(id: String): String = try {
        val pid = id.trim().toLongOrNull() ?: 0L
        com.qinl.car.pub.CarPrep.delete(act, pid)
        com.qinl.car.pub.CarPrep.schedule(act)
        org.json.JSONObject().put("ok", true).toString()
    } catch (t: Throwable) {
        org.json.JSONObject().put("ok", false).put("err", t.message ?: "删除失败").toString()
    }

    /**
     * 「现在备一次」—— 用**当前面板上的参数**立刻开一次空调（不保存、不预约）。
     *
     * ★★★ 3.21.89（用户 2026-11-10「**现在备一次的作用是什么？我都没有实现过**」）：
     *   旧实现有两个问题，等于没实现：
     *     ① 只接受 `planId`，**必须先把计划保存下来**才能点 —— 用户没保存过就只看到
     *        「先保存一条计划」，自然觉得这按钮是摆设；
     *     ② 里面对 `BydLocal.command("ac_on", …)` 只是"丢出去就不管了"（连结果都没看），
     *        而当时 ac_on **蓝牙优先**，参数全被丢掉 —— 就算点了也只有"开空调"生效，
     *        温度 / 循环 / 时长一个都不作数。
     *   ⇒ 现在：直接收前端当前面板的参数（不要求已保存），走云端带参开空调；
     *     座椅 / 方向盘一并补发；结果写进控制日志与 App 日志，成功失败都看得见。
     *
     * @param json `{"temp":24,"min":20,"cycle":2,"seatHeat":0,"seatVent":1,"swHeat":0}`
     *             兼容旧调用：传纯数字 id 时仍按已保存的那条计划执行。
     */
    /**
     * ★★★ 3.22.03：把一条云端指令交给 [com.qinl.car.pub.CloudCmdQueue] 并等到结果。
     *
     * 与 `CarPrep.viaQueue` 同一套语义（串行、30s 超时、车况复核、业务码翻译），
     * 只是这里需要一个能在 WebBridge 里复用的公共入口。
     */
    private suspend fun awaitCloud(
        action: String,
        args: Map<String, String>,
    ): Pair<Boolean, String> = kotlin.coroutines.suspendCoroutine { cont ->
        try {
            com.qinl.car.pub.CloudCmdQueue.submit(action, args, object : com.qinl.car.pub.CloudCmdQueue.Callback {
                override fun onQueued(id: Int, ahead: Int) {}
                override fun onRunning(id: Int) {}
                override fun onDone(
                    id: Int, ok: Boolean, note: String, detail: String,
                    cancelled: Boolean, costMs: Long
                ) {
                    cont.resume(ok to (if (ok) note else detail.ifBlank { note }))
                }
            })
        } catch (t: Throwable) {
            cont.resume(false to (t.message ?: t.javaClass.simpleName))
        }
    }

    /* ★★★ 3.22.07（用户 2026-11-10「你看一下是不是你获取到的加热数据不对？人家用户说是分三个档的」）：
       座椅档位**实测校准**入口 —— 只发一条、不改任何配置。
       背景：海外域与另一独立实现两份参考都写「1=高 2=低 3=关 0=不参与」（两档+关），
       但车机面板可能是三档（低/中/高）。两套尺子只要错位一档，就会出现「选高选低都只热一档」
       甚至「想关反而最热」。猜是没用的，必须实测：
         ① 在备车面板点「试发」依次发 heat=1 / 2 / 3 / 0（各看一眼车机座椅面板显示第几档、有没有关掉）；
         ② 把结果告诉我（或看日志里那四条「档位试发 ← 云端已受理」的顺序）；
         ③ 定案后我再改 UI 与编码映射，不提前动默认值。 */

    /* ★★★ 3.22.09（用户 2026-11-10「空调数据 座椅加热和通风数据 方向盘加热数据 能不能云端核实一次？」）：
       **云端核实**：不靠肉眼盯车机面板，直接「发一档 → 等 12 秒 → 从比亚迪云把状态读回来」，
       三档跑完自动出结论。原理：命令侧（1=高 2=低 3=关，协议参数表）
       与状态侧（1=关 2=低 3=高，车况 `main_seat_heat_state`）是**两把方向相反的尺子**，
       只要把「发了什么」和「车机回读什么」并排一放，映射对不对一秒钟就能看出来 ——
       比让人盯着面板数档位可靠得多，也不受"座椅本身就热了"这种体感干扰。

       ① 依次发 heat/vent/swHeat = 1、2、3（三通道同值，一次跑完三条曲线）；
       ② 每档等 12 秒再取车况（车机要把新状态推上云，急着读只会读到旧值）；
       ③ 回读值连同「数据龄」一起记（数据龄 > 60s 说明大概率还是旧快照，不能当结论）；
       ④ 三档结果自动判定：反向 / 同向 / 三档相同 / 无规律 / 不上报。

       ⚠ 这是**真会动座椅和方向盘的**，不是只读探测。跑的时候人最好在车边。
       ⚠ 车机休眠时 brief(force=true) 会尝试唤醒，一轮可能要 20~30 秒，三档总计 1~2 分钟。 */
    @Volatile private var seatVerifyAt = 0L

    @JavascriptInterface
    fun seatVerify(): String {
        val now = System.currentTimeMillis()
        if (now - seatVerifyAt < 5_000L) {
            return org.json.JSONObject().put("ok", false)
                .put("err", "上一轮核实刚开始跑，等它出结果（约 1~2 分钟）").toString()
        }
        seatVerifyAt = now
        scope.launch(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            // 档位 → (加热回读, 通风回读, 方向盘回读)
            val got = LinkedHashMap<Int, Triple<Int?, Int?, Int?>>()
            try {
                AppLog.add("══ 云端核实 ▸ 开始：主驾座椅（加热/通风）依次发 1→2→3；" +
                    "方向盘另发 1(开)/3(关)；每档等 12 秒从云端读回状态 ══")
                for (v in intArrayOf(1, 2, 3)) {
                    val args = linkedMapOf(
                        "chairType" to "1",
                        "heat" to v.toString(),
                        "vent" to v.toString(),
                        /* ★ 3.26.147：主驾这条**显式不碰方向盘**（0=不参与）。
                           旧写法把 swHeat=v 塞进 chairType=1 的命令 ——
                           方向盘要么根本没被改到（chairType 只认一个座位），
                           要么被整包处理顺手改掉，两种都不是我们要测的。 */
                        "swHeat" to "0",
                    )
                    AppLog.add("云端核实 ▸ 发 heat=$v vent=$v（chairType=1，方向盘不动）")
                    val r = awaitCloud("seat_climate", args)
                    if (!r.first) {
                        AppLog.add("云端核实 ✗ 第 $v 档发送失败：" + r.second)
                        continue
                    }
                    /* ★ 3.26.147：方向盘单独发一条 chairType=5 —— 它只有 1=开 / 3=关，
                       2（低）这一档对方向盘没有意义，跳过。以前探针从没真正发过方向盘，
                       结论里却让人"对照车机面板"，那个方向永远测不出来。 */
                    val swCmd = when (v) { 1 -> "1"; 3 -> "3"; else -> null }
                    if (swCmd != null) {
                        val swArgs = linkedMapOf(
                            "chairType" to "5",
                            "heat" to "0", "vent" to "0", "swHeat" to swCmd,
                            "copilotHeat" to "0", "copilotVent" to "0",
                        )
                        val rs = awaitCloud("seat_climate", swArgs)
                        AppLog.add("云端核实 ▸ 发 方向盘 swHeat=$swCmd（chairType=5）→ " +
                            if (rs.first) "已下发" else "失败：" + rs.second)
                    }
                    delay(12_000L)
                    val f = try {
                        // ★ 3.22.21：统一走 CloudRoute（原来写死"账号走 BydLocal 否则 WatchCloud"）
                        com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
                    } catch (t: Throwable) {
                        AppLog.add("云端核实 ✗ 第 $v 档取车况失败（" +
                            t.javaClass.simpleName + "：" + (t.message ?: "") + "）")
                        null
                    }
                    if (f == null || f.isEmpty()) {
                        AppLog.add("云端核实 ✗ 第 $v 档：车况为空")
                        continue
                    }
                    val gh = (f["seat_heat"] as? Number)?.toInt()
                    val gv = (f["seat_vent"] as? Number)?.toInt()
                    val gs = (f["sw_heat"] as? Number)?.toInt()
                    got[v] = Triple(gh, gv, gs)
                    val ts = (f["fetch_ts"] as? Number)?.toLong() ?: 0L
                    val age = if (ts > 0L) (System.currentTimeMillis() - ts) / 1000 else -1L
                    AppLog.add("云端核实 ◂ 第 $v 档回读：加热=" + seatShow(gh) +
                        " 通风=" + seatShow(gv) + " 方向盘=" + swShow(gs) +
                        "（数据龄 " + (if (age in 0..600) age.toString() + "s" else "未知") + "）")
                    // 空调现状顺带记一次（纯读，不额外发指令）—— 用户同一句里也问了空调数据
                    if (v == 1) {
                        AppLog.add("云端核实 · 空调现状：开关=" + seatShow2(f["air_on"]) +
                            " 设定温度=" + seatShow2(f["ac_set_temp"]) +
                            " 风量=" + seatShow2(f["ac_wind"]) +
                            " 车内=" + seatShow2(f["in_car_temp"]) +
                            " 车外=" + seatShow2(f["out_car_temp"]))
                    }
                }
                val cost = (System.currentTimeMillis() - t0) / 1000
                AppLog.add("══ 云端核实 ◂ 结束（" + cost + "s）══")
                AppLog.add("══ 云端核实结论 ══\n" + seatVerdict(got))
            } catch (t: Throwable) {
                AppLog.add("云端核实异常（" + t.javaClass.simpleName + "：" + (t.message ?: "") + "）")
            }
        }
        return org.json.JSONObject().put("ok", true).toString()
    }

    /** 座椅档位的人话（回读尺：1=关 2=低 3=高；0/-1=这一帧没数据）。 */
    private fun seatShow(v: Int?): String = when (v) {
        null -> "未上报"
        0, -1 -> "$v(未上报)"
        1 -> "1(关)"
        2 -> "2(低)"
        3 -> "3(高)"
        else -> v.toString()
    }

    /** ★ 3.26.145：方向盘是另一套尺子（协议 StearingWheelHeat）：-1/2=开，1=关，0/3=无数据。 */
    private fun swShow(v: Int?): String = when (v) {
        null -> "未上报"
        -1, 2 -> "$v(开)"
        1 -> "1(关)"
        0, 3 -> "$v(未上报)"
        else -> v.toString()
    }

    private fun seatShow2(v: Any?): String = when (v) {
        null -> "—"
        is Boolean -> if (v) "开" else "关"
        is Number -> {
            val d = v.toDouble()
            if (d == Math.floor(d) && !d.isInfinite()) d.toInt().toString() else d.toString()
        }
        else -> v.toString()
    }

    /**
     * 三档回读 → 结论。**不猜编码，只陈述事实并给出可能性**：
     *   发1→回3 / 发2→回2 / 发3→回1 ⇒ 两把尺子反向，现有映射（1=高 2=低 3=关）成立；
     *   发1→回1 / 发2→回2 / 发3→回3 ⇒ 同向，状态侧不是 1关/2低/3高，映射要整体翻；
     *   三项相同                    ⇒ 这一路没生效，或车机不按档上报；
     *   其它                        ⇒ 无规律，再核实一轮（可能赶上旧快照）。
     */
    private fun seatVerdict(got: Map<Int, Triple<Int?, Int?, Int?>>): String {
        fun judge(
            axis: String, show: (Int?) -> String, steering: Boolean = false,
            pick: (Triple<Int?, Int?, Int?>) -> Int?,
        ): String {
            if (got.isEmpty()) return "· $axis：一档都没读回来（发送全失败或车况取不到）"
            val a = got[1]?.let(pick)
            val b = got[2]?.let(pick)
            val c = got[3]?.let(pick)
            if (a == null && b == null && c == null) {
                return "· $axis：车机完全不上报这一路（云端车况里没有该字段）⇒ 只能靠体感/看面板"
            }
            /* ★ 3.26.145：方向盘只有开/关（1=开 3=关），没有高低档，不能套座椅的反向/同向判定。
               这里只把三档读数并排打出来，由人对照车机面板确认。 */
            if (steering) {
                return "· $axis（开/关，无高低档）：发 1(开)→" + show(a) +
                    " ｜发 3(关)→" + show(c) +
                    "（2 档对方向盘无意义、不发，回读是上一步旧值 " + show(b) + "）"
            }
            if (a == null || b == null || c == null) {
                return "· $axis：部分档位没读到（1→" + show(a) + " 2→" + show(b) +
                    " 3→" + show(c) + "）⇒ 数据不足，再核实一轮"
            }
            return when {
                a == 3 && b == 2 && c == 1 ->
                    "· $axis：**反向**（发1→回3、发3→回1）⇒ 命令尺 1=高/2=低/3=关 正确，现有映射不用改"
                a == 1 && b == 2 && c == 3 ->
                    "· $axis：**同向**（发1→回1、发3→回3）⇒ 状态侧不是 1关/2低/3高，" +
                        "命令侧映射要整体翻转（1 其实是关）"
                a == c && b == c ->
                    "· $axis：三档回读完全相同（都是 " + show(c) +
                        "）⇒ 这一路没生效，或车机不按档上报"
                else ->
                    "· $axis：1→" + show(a) + " 2→" + show(b) + " 3→" + show(c) +
                        " ⇒ 不符合任何已知尺子，再跑一轮确认（可能刚好读到旧快照）"
            }
        }
        return judge("座椅加热", ::seatShow) { it.first } + "\n" +
            judge("座椅通风", ::seatShow) { it.second } + "\n" +
            judge("方向盘加热", ::swShow, steering = true) { it.third }
    }


    /**
     * ★★★ 3.16.86（用户 2026-10-22「低频扫描 做成保活设置里可选项」）：
     *   保活卡里的「息屏常驻扫描」开关。
     *
     * 落点 [AdvancedConfig] 的 `keepalive.lowScan`（默认关），由 [BleScanService] 的主循环
     * **每轮现读** ⇒ 写入后 0.5 秒内即生效，无需重启。
     *
     * ★★★ 3.24.21（用户 2026-11-17）：「能不能把这个选项改成 3.15 版本的扫描版本 /
     *   用户开启了就让他用 3.15 的扫描逻辑，扫描到之后就用现在版本的直连模式」
     *   ⇒ 语义已从「稀疏采样加强档」换成 **3.15 常驻扫描档**：
     *     · 开 = 进程内 LOW_LATENCY 广播扫描一直挂着（3.15.92 那套），扫到本车 ⇒
     *           onScanResult → `BleDirectSession.onCarDiscovered()` ⇒ 建连，之后控车/车况走直连；
     *     · 关 = 回到 3.23.98/3.24.20 的按需稀疏采样（直连不 LIVE 或假 LIVE 才挂 LOW_POWER）。
     * ⚠ 这里**不直接 startScan / stopScan** —— 注册的起停永远只有主循环一处入口，
     *   否则会与主循环的状态标记（continuous / continuousIdle / continuousSparse）打架。
     */
    @JavascriptInterface
    fun setLowScan(v: String) {
        val on = v == "1"
        // ★ 3.24.21：BLE5 车机的「不让关」拦截已撤 —— 那个强制项现在走的是稀疏采样档
        //   （BleScanService.keepAliveLowScan 只看 isBle5Car()），与本开关无关；
        //   留着拦截会让 BLE5 用户永远打不开 3.15 档。
        AdvancedConfig.set("keepalive.lowScan", if (on) "1" else "0")
        nativeLog(
            if (on) "常驻扫描档：开 —— 3.15 方式，进程内 LOW_LATENCY 广播扫描常驻；扫到本车即建直连，之后走直连，0.5 秒内生效"
            else "常驻扫描档：关 —— 恢复按需稀疏采样（直连不可用时才挂 LOW_POWER 一路），0.5 秒内生效"
        )
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:5704", swE) }
    }

    /**
     * ★★★ 3.26.100（用户 2026-11-27）：「老钥匙蓝牙连接慢毛病 这个是需要怎么调节？
     *   能不能开放一个选项？比如说连接频率什么的」。
     *
     * **连接加速档**开关。落点 [AdvancedConfig] 的 `ble.fastConnect`（默认关）。
     *   · 开 ⇒ ① 常驻 LOW_LATENCY 快扫（BleScanService.legacyScanOn 直接为真）；
     *           ② 重连节拍 1.2s→0.8s / 3s→2s，盲连阶梯前几档压到 2~5s；
     *           ③ 老钥匙版本帧没回时同连接多试一轮（原来一次就断链重建，重建 3~8s）。
     *   · 关 ⇒ 与原来逐字一致。
     * ⚠ 两个读取点都是**现读**（BleScanService 主循环 0.5s 一轮 / BleDirectSession 每次重连），
     *   所以这里写完 1 秒内即生效，不用重启、不用重连。
     */
    @JavascriptInterface
    fun setFastConnect(v: String) {
        val on = v == "1"
        AdvancedConfig.set("ble.fastConnect", if (on) "1" else "0")
        nativeLog(
            if (on) "连接加速：开 —— 常驻快扫 + 重连 0.8s + 版本帧多试 1 轮（耗电会上升），0.5 秒内生效"
            else "连接加速：关 —— 恢复正常节拍（按需稀疏采样 / 重连 1.2s / 版本帧 1 轮）"
        )
        try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:5727", swE) }
    }

    /**
     * ★★★ 3.24.22（用户 2026-11-17）：「老钥匙 授权账户没有蓝牙权限的，这个是因为获取不到
     *   车主的手机号码。如果获取不到，扫码后弹出窗口，让用户主动填写车主账户、手机号码」。
     *
     * 背景（见 LegacyBleFrames.uidCandidates）：老钥匙车机认的 uid11 = **车级车主手机号**。
     * 授权账户扫码时云端有时不下发 `shared_bt_phone` / `empowerMobile`，候选链只剩
     * 「当前登录账号手机号」—— 授权账户的账号号 ≠ 车主号 ⇒ 车机必回 code=40，
     * 表现就是「蓝牙没权限」。
     *
     * 这里就是那条兜底：用户手填车主手机号 → 写进 uid11 首选键 → 立即催一次重连。
     * ⚠ 只接受规范 11 位（1 开头全数字）；空值/非法值一律拒绝，绝不清掉已有好号。
     * @return "1" 成功 / "0" 号码不合法
     */
    @JavascriptInterface
    fun setLegacyPhone(v: String?): String = try {
        val p = (v ?: "").trim()
        val ok = p.length == 11 && p[0] == '1' && p.all { it.isDigit() }
        if (!ok) {
            "0"
        } else {
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE, p)
            /* ★ 3.24.75：手填成功 = 用户已经给了车主号 ⇒ 清掉「车机拒号」标记，别再弹。 */
            CredentialManager.put(CredentialManager.BLE_OWNER_PHONE_NEED, "")
            AppLog.add("蓝牙手机号已手填（车主号）= ${AppLog.maskId(p)} —— 老钥匙 uid11 首选，立即重连")
            try {
                com.qinl.car.pub.bluetooth.BleDirectSession.nudgeReconnect("手填车主手机号")
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:5756", swE) }
            "1"
        }
    } catch (_: Throwable) { "0" }

    /** ★ 3.24.22：当前是否已拿到车主手机号（前端判断要不要弹补填窗）。 */
    @JavascriptInterface
    fun legacyPhoneState(): String = try {
        if (com.qinl.car.pub.bluetooth.LegacyBleFrames.watchPhone().length == 11) "1" else "0"
    } catch (_: Throwable) { "0" }

    /**
     * ★ 3.24.75：**车机拒过号、还没补填** → "1"。
     *
     * 前端在 `loadBle()` 里查一次：后台自动重连时弹层打不开（主界面不在），
     * 标记留在本机，用户下次进 App 就一定看得到 —— 这就是"后台没弹成"的兜底。
     */
    @JavascriptInterface
    fun ownerPhonePending(): String = try {
        if (CredentialManager.get(CredentialManager.BLE_OWNER_PHONE_NEED).trim() == "1") "1" else "0"
    } catch (_: Throwable) { "0" }


    /**
     * ★★★ 3.14.177（用户 2026-10-08：「这个按钮不要做成简单的开启和关闭。要做成多选项 ——
     *   锁车是必选项，剩下的三个按钮是多选项」）：**锁车动作多选**。
     *
     * @param v 逗号分隔的已选步骤（只能来自 [CredentialManager.LOCK_STEP_ALL]，3.14.194 起
     *          为 `off` / `windows`），例如 `"windows"`；**空串 = 只锁车**。"lock" 不接受（它恒执行）。
     *
     * 落点 [CredentialManager.LOCK_STEPS]，两条锁车通道**共同读取**：
     *   · 蓝牙 —— [com.qinl.car.pub.bluetooth.BleLinkage.lockChain]
     *   · 云端 —— [com.qinl.car.pub.CloudLockChain.chain]
     * ⇒ 界面上这一份设置，两边行为必然一致。
     *
     * ⚠ 白名单过滤：只认 LOCK_STEP_ALL 里的值（顺带把勾选次序 normalize 成固定执行序），
     *   防止前端脏值/手改把不认识的动作塞进锁车链。
     */
    @JavascriptInterface
    fun setLockSteps(v: String) {
        val picked = v.split(',').map { it.trim() }.toHashSet()
        // ★★★ 3.16.15：「熄火」与「熄火候选」互斥 —— 前端若同时递来，只留「熄火」，
        //   与 [CredentialManager.lockSteps] 的清洗保持一致（双保险）。
        if (picked.contains("off") && picked.contains("ac_off")) picked.remove("ac_off")
        val clean = CredentialManager.LOCK_STEP_ALL.filter { picked.contains(it) }
        CredentialManager.put(CredentialManager.LOCK_STEPS, clean.joinToString(","))
        // 同步旧键：老前端 / 老判据（若有残留调用）读到的语义不能与多选相矛盾。
        CredentialManager.put(CredentialManager.LOCK_CHAIN, if (clean.isEmpty()) "0" else "1")
        val cn = mapOf("lock" to "锁车", "off" to "熄火", "ac_off" to "熄火候选", "windows" to "关车窗")
        // ★★★ 3.20.39：日志按**实际执行顺序**打（顺序可调后，写死"→ 锁车"会误导）。
        val seqName = CredentialManager.lockChainOrder().map { cn[it] ?: it }
        nativeLog(
            if (clean.isEmpty()) "锁车动作已更新：只锁车"
            else "锁车动作已更新：" + seqName.joinToString(" → ")
        )
    }

    /**
     * ★★★ 3.20.39（用户 2026-10-27）：「把锁车和熄火的顺序做成可调的，让用户可以选择先做哪个。
     *   但最后一步一定是关车窗。这个顺序用户改完之后，云端和蓝牙都要做出相对应的变化。」
     *
     * 入参只有两个有效值：
     *   · `"lock"` —— 锁车 → 熄火 → 关车窗（**默认**，= 3.16.87 起的既有行为）
     *   · `"off"`  —— 熄火 → 锁车 → 关车窗
     * 其余一律当 `"lock"` 落盘（前端脏值 / 手改 prefs 都不会把链搞乱）。
     *
     * 落点 [CredentialManager.LOCK_ORDER]，两通道**同一份**：
     *   · 蓝牙 [com.qinl.car.pub.bluetooth.BleLinkage.lockChain]
     *   · 云端 [com.qinl.car.pub.CloudLockChain.chain]
     * 全部经 [CredentialManager.lockChainOrder] 取顺序 ⇒ 不可能一边新序一边旧序。
     *
     * ⚠ 关车窗**永远在最后**：云端关车窗前置校验要求整车已熄火，排在中间会固定回 code=283。
     */
    @JavascriptInterface
    fun setLockOrder(v: String) {
        val want = if (v.trim().lowercase() == "off") "off" else "lock"
        CredentialManager.putLockOrder(want)
        val cn = mapOf("lock" to "锁车", "off" to "熄火", "ac_off" to "熄火候选", "windows" to "关车窗")
        nativeLog("锁车顺序已更新：" +
            CredentialManager.lockChainOrder().map { cn[it] ?: it }.joinToString(" → "))
        push("onBleState", bleState())
    }

    /**
     * ★★★ 3.20.26（用户 2026-10-26）：「联动 500 毫秒间隔」+「加个自定义输入框，
     *   让用户根据他自己的车辆去自定义。默认就是二五版本的」。
     *
     * 联动链**步骤之间的等待**（ms，0~3000，**默认 0 = 不等待** = 3.20.25 的行为）。为什么放开：
     *   车机执行完一条指令有个处理窗口，紧跟的第二条会被拒 —— 实测本车
     *   `0x07 锁车 → 40ms 后发 0x09` 回 **65（0x41 车端操作失败）**，
     *   同一状态隔 2 秒再发就回 **1 并真熄火**。窗口长短逐车型不同，所以交给用户填。
     *
     * 落盘 = AdvancedConfig `linkage.stepGapMs`；BleLinkage.lockStepGapMs() **每轮现读**
     * ⇒ 保存后下一次锁车即生效，不用重启。回显走 st 的 `lockGapMs`（见 bleState）。
     * ⚠ 参数挂在 "linkage" 组（已登记进 GROUPS，只为让诊断包导出时有它），但前端高级设置页
     *   是白名单渲染 ⇒ 那一页不会重复出现；唯一编辑入口是设置页「锁车动作」卡。
     */
    @JavascriptInterface
    fun setLockGap(v: String) {
        val n = v.trim().toLongOrNull() ?: return
        val c = n.coerceIn(0L, 3_000L)
        val ok = com.qinl.car.pub.AdvancedConfig.set("linkage.stepGapMs", c.toString())
        nativeLog(
            if (!ok) "联动步骤间隔写入失败：$v"
            else if (c == 0L) "联动步骤间隔：0ms（步骤之间不等待）"
            else "联动步骤间隔：${c}ms"
        )
        push("onBleState", bleState())
    }

    /** 音效**总开关**（主页右上角 🔊/🔇）—— 3.20.49 起管 App 内所有提示音 */
    @JavascriptInterface
    fun setSoundEnabled(v: String) {
        com.qinl.car.pub.ActionFeedback.setSoundEnabled(act, v == "1")
        nativeLog("音效总开关 " + (if (v == "1") "开（所有提示音恢复）" else "关（App 内所有提示音静音）"))
    }

    /* ★ 3.15.17（#228）：原 setLockAlarmSoundEnabled() 桥方法已删除 ——
       「锁车失败告警音」开关连同整条锁车告警链路（60 秒云端复核 + 循环铃 + 告警通知）一起移除。 */

    /**
     * ★★★ 3.14.155（用户 2026-10-07：「加入自动检测更新 每次版本更新需要我通过
     * 你才能下发更新通知 并且要带更新内容 不强制」）。
     *
     * 四个入口，全部围绕 [com.qinl.car.pub.UpdateChecker]：
     *   · [checkUpdateNow] —— 设置页「检查更新」按钮：**手动**，不受 24 小时节流、
     *     也不因"已忽略"而隐瞒（用户主动问就必须给确定结果）；
     *   · [autoCheckUpdate] —— 由 MainActivity 在启动后 / 回到前台调用：**自动**，24 小时节流；
     *   · [openUpdateUrl]  ——「立即更新」：交给系统浏览器打开下载页（**不加任何新权限**）；
     *   · [ignoreUpdate]   ——「稍后再说」：记下版本号，之后不再自动打扰（非强制）。
     *
     * ★ 发布闸门在**作者端**（有没有 update.json），App 侧只负责"查 + 提示"，见 UpdateChecker 注释。
     */
    @JavascriptInterface
    fun checkUpdateNow() {
        com.qinl.car.pub.UpdateChecker.check(act, true) { res -> push("onUpdate", res.toString()) }
    }

    /** 自动检查（启动后 / 回到前台）—— 内部 24 小时节流；不满足条件时**不会有任何回调** */
    fun autoCheckUpdate() {
        // ★★★ 3.15.35（用户 2026-10-10）：没有云端凭据 → 不自动联网 —— 该规则的真实边界是
        //   **不联网拉比亚迪车况**（数据面，没凭据拉了也是空跑）。
        // ★★★ 3.26.173（用户 2026-12-09 追问「和APP更新有什么关系」）：撤掉 CloudRoute.ready() 门控。
        //   更新检查打的是作者自己的 update.json（一次小 JSON 请求，自带 24h 节流），
        //   跟比亚迪账号零关系；3.22.21 只把"凭据"放宽到扫码会话是补丁不是修根 ——
        //   会话过期用户照样永远收不到自动更新提示。数据面"没凭据不拉车况"由 CloudRoute 自身保证，与本处无关。
        com.qinl.car.pub.UpdateChecker.check(act, false) { res -> push("onUpdate", res.toString()) }
    }

    @JavascriptInterface
    fun openUpdateUrl(u: String) {
        if (!com.qinl.car.pub.UpdateChecker.openDownload(act, u)) {
            push(
                "onUpdate",
                JSONObject().put("has", true).put("cur", com.qinl.car.pub.UpdateChecker.currentVersionName(act))
                    .put("err", "打开下载页失败 —— 请到群里找作者要安装包").toString()
            )
        }
    }

    @JavascriptInterface
    fun ignoreUpdate(vc: String) {
        val n = vc.trim().toIntOrNull() ?: 0
        if (n > 0) com.qinl.car.pub.UpdateChecker.ignore(act, n)
        nativeLog("更新提醒：已选「稍后再说」（v$n 之后不再自动提示，设置页仍可手动检查）")
    }

    /**
     * ★★★ 2026-10-01（F3 修复）：触觉反馈。
     *
     * 这个方法是**补上一个从来没有过的实现**：
     *   前端 `assets/ui/app.js:535` 的 `haptic()` 一直在调 `call('haptic', type)`，
     *   调用点遍布导航切换（`:124`/`:220`）、按钮按下（`:542`/`:546`）、
     *   解锁/锁车（`:1312`/`:1319`）—— 但原生侧**根本没有 `haptic` 这个方法**。
     *   而 `app.js:14` 的 `call()` 在方法名不存在时是**静默 `return null`**，
     *   于是从引入至今所有震动反馈都是空操作，日志里也一个字都没有。
     *   （这就是"点了没反应"类问题的典型：前端调用名和原生方法名对不上时无人报错。
     *    新增任何 `@JavascriptInterface` 方法后，务必回头 grep 一遍前端是否真在用。）
     *
     * ⚠ 依赖 `AndroidManifest.xml` 里的 `android.permission.VIBRATE`（本次一并补上，
     *   之前清单里没有，所以就算写了方法也震不动）。
     *
     * @param type light=轻震（默认，切页/轻触）/ medium=中震（按下、开关切换）/ heavy=重震
     */
    @JavascriptInterface
    fun haptic(type: String) {
        try {
            val vib = act.getSystemService(android.content.Context.VIBRATOR_SERVICE)
                as? android.os.Vibrator ?: return
            if (!vib.hasVibrator()) return
            val ms = when (type.trim().lowercase()) {
                "heavy" -> 30L
                "medium" -> 18L
                else -> 8L
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(android.os.VibrationEffect.createOneShot(
                    ms, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(ms)
            }
        } catch (_: Throwable) {
            // 马达不可用 / 用户关了系统触感 / 厂商限制 —— 反馈是锦上添花，
            // 绝不能因为它把整条控车链路带崩。静默降级是这里的正确行为。
        }
    }

    private fun bleCommand(code: Int, label: String, kind: String? = null) {
        scope.launch {
            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim()
            val out = JSONObject()
            if (mac.isEmpty()) {
                out.put("ok", false)
                out.put("msg", "还没发现车钥匙。请确认手机蓝牙已开、车在附近，然后点「立即连接」")
            } else {
                // ★★★ 3.16.69（用户 2026-10-21）：优先复用直连活连接 —— 不建连、不重跑认证。
                // ★★★ 3.20.41（用户 2026-10-28「蓝牙不等回执 只发送」）：复用活连接时**只写帧**，
                //   不再等 8 秒回执。原来的 8 秒除了白占 `cmdBusy`（期间任何联动/拉门写帧都会
                //   `write=false`），还拖住 UI 与 `actionBusy`，等到的结果本来也只用于显示。
                //   判据 = 帧有没有交给蓝牙栈；车机受不受理由车况证明。
                // ★★★ 3.20.42（用户 2026-10-28「车机只能有一条连接呀」）：非 LIVE 的那条路
                //   也**不再新建连接**了 —— `executeSignedCommand` 现在只催长连接重连、等它 LIVE、
                //   然后写帧；等不到就如实失败转云端。全 App 只剩这一条 BLE 连接。
                val r = if (runCatching { BleDirectSession.isLive() }.getOrDefault(false)) {
                    BleDirectSession.sendCommandNoWait(code).map { "已发出（不等回执）" }
                } else {
                    /* ★ 3.24.42（用户 2026-11-19）：手动点按 ⇒ 按**认证状态**等 —— LIVE 立刻发，
                       认证判死才放弃；不是拍秒数阶梯，也不是 6 秒一刀切。 */
                    BydBleSignClient.getInstance(act).executeSignedCommand(mac, code, awaitAuth = true)
                }
                out.put("ok", r.isSuccess && r.getOrNull()?.isNotBlank() == true)
                out.put("msg", r.getOrNull() ?: (FriendlyError.fromException(r.exceptionOrNull())))
            }
            push("onBle", out.toString())
            // ★ 3.14.14：手动蓝牙解锁/锁车也要通知 + 音效
            ActionFeedback.report(
                act, kind ?: if (code == BLE_CMD_UNLOCK) "unlock" else "lock",
                out.optBoolean("ok"), "蓝牙直控", out.optString("msg")
            )
            /* ★★★ 3.22.28（用户「从车外进到车内 就取消临时下车」）：
               手动解锁是最硬的「我在车边」证据 —— 人正拿着手机按解锁。
               自动链路在 [BleScanService.autoAction] 开头已经撤，这里补手动这条。 */
            if (out.optBoolean("ok") && (kind ?: if (code == BLE_CMD_UNLOCK) "unlock" else "lock") == "unlock") {
                try {
                    if (com.qinl.car.pub.InCarProbe.cancelTempAway("已上车（手动解锁）")) {
                        nativeLog("临时下车 → 已取消：手动解锁，人已在车边")
                    }
                } catch (swE: Throwable) { AppLog.swallow("web.bridge:6005", swE) }
            }
            // ★ 2026-09-26：失败必须带原因。原来只打「失败」两个字，
            //   用户发回来的日志里 9 条「蓝牙解锁 → 失败」全无信息量，只能靠猜。
            if (out.optBoolean("ok")) {
                // ★ 3.20.41：不再是"成功"——只保证帧发出去了（不等回执，见上面注释）
                nativeLog("蓝牙$label → 指令已发出（不等回执）")
            } else {
                nativeLog("蓝牙$label → 没发出去：" + out.optString("msg").ifBlank { "未返回原因" })
            }
        }
    }

    @JavascriptInterface
    fun bleUnlock() = bleCommand(nativeCode("UNLOCK_FOUR_DOORS") ?: BLE_CMD_UNLOCK, "解锁", "unlock")

    @JavascriptInterface
    fun bleLock() = bleCommand(nativeCode("LOCK") ?: BLE_CMD_LOCK, "锁车", "lock")

    // ★ 3.14.82：原「蓝牙车控码表自检」（bleCodeTable()）已删除 —— 用户 2026-10-01：
    //   「蓝牙码表相关的代码删了吧，没用。」（前端按钮 btnBleCodes / 面板 bleCodes 同步移除）

    // ═══════════════════════════════════════════════════════════════════════
    // ★★★ 扫码授权（App 内闭环，全本地跑，只跟比亚迪官方云端通信）★★★
    //   用户 2026-09-26：「搭载到 apk 里面。用户点开始连接的时候会出一个授权的窗口
    //   让用户自己授权。整个蓝牙数据不走云端。」—— 这里就是那个窗口的后端。
    //   ★ 2026-10-11（用户要求「恢复扫码入口」）：3.15.13 删掉的扫码链路已整体恢复
    //     （后端 `WatchQrService` / `WatchApiClient` + 前端 `openWatchQr` 弹层 + 本类下面
    //     6 个桥方法）。它是「登录直取」之外的**第二条拿钥匙路径** ——
    //     DK 车 / 登录直取挖不到车主号时的兜底。
    // ═══════════════════════════════════════════════════════════════════════

    /** 点「开始连接」→ 拉起授权窗口 + 开始出码轮询。 */
    @JavascriptInterface
    fun watchQrStart() {
        WatchQrService.onEvent = { json -> push("onWatchQr", json) }
        push("onWatchQr", JSONObject().put("phase", "init").put("msg", "正在准备…").toString())
        try {
            WatchQrService.start(act.applicationContext)
        } catch (t: Throwable) {
            push(
                "onWatchQr",
                JSONObject().put("phase", "fail").put("msg", "启动失败：" + (t.message ?: "")).toString()
            )
        }
    }

    /** 用户关掉授权窗口 → 停止出码轮询。 */
    @JavascriptInterface
    fun watchQrCancel() {
        try { WatchQrService.cancel() } catch (swE: Throwable) { AppLog.swallow("web.bridge:6055", swE) }
    }

    /**
     * ★★★ 3.21.79（用户 2026-11-09「扫码授权界面添加移除授权按钮 红色 并添加确认弹窗」）：
     * 移除本机的扫码授权（蓝牙钥匙材料 + 扫码会话），车机 MAC / 车辆 VIN（账号来源）/ 账号密码不动。
     * 移除后：蓝牙钥匙需重新扫码（isKeyReady=false）；老钥匙（账号+密码）链路不受影响。
     */
    @JavascriptInterface
    fun removeBtAuth(): String {
        val cleared = mutableListOf<String>()
        val keys = arrayOf(
            // 钥匙本体（saveWatchAuth 写入的）
            CredentialManager.BLE_DK_KEY, CredentialManager.BLE_KA_KEY, CredentialManager.BLE_KD_KEY,
            CredentialManager.BLE_DK_SRC, CredentialManager.BLE_KEY_NO, CredentialManager.BLE_KEY_NO_FP,
            // 会话 / 票据
            CredentialManager.BLE_ENCRY_TOKEN, CredentialManager.BLE_SIGN_TOKEN,
            CredentialManager.BLE_WATCH_USER_ID, CredentialManager.BLE_WATCH_IMEI,
            WatchQrService.SESSION_KEY,
            // 控制帧材料与 uid 来源
            CredentialManager.BLE_WATCH_PWD, CredentialManager.BLE_WATCH_PHONE, CredentialManager.BLE_WATCH_PHONE_CANDS,
            // DK 协议材料与协议态
            CredentialManager.BLE_DK_KA_KEY, CredentialManager.BLE_DK_CERT,
            CredentialManager.BLE_AUTH_PROTO, CredentialManager.BLE_AUTH_PROTO_STATE,
            // ★ 3.26.132：账户线可能写过「强制 legacy」——不移除的话，移除授权后重新拿到 dk
            //   仍会被 explicitlyLegacy() 第一优先级压回老钥匙，DK 认证永久不回。
            CredentialManager.BLE_PROTO_MODE,
        )
        for (k in keys) {
            if (CredentialManager.get(k).trim().isNotEmpty()) {
                CredentialManager.put(k, "")
                cleared.add(k)
            }
        }
        // 来源标记归位（无钥匙）
        try { CredentialManager.put(com.qinl.car.pub.wui.BleRuntime.KEY_SRC, "未授权（已移除）") } catch (swE: Throwable) { AppLog.swallow("web.bridge:6090", swE) }
        AppLog.add("移除授权：本机蓝牙钥匙材料已清（${cleared.size} 项）—— 需重新扫码授权才能恢复蓝牙控车")
        return try {
            JSONObject().put("ok", true).put("cleared", cleared.size).toString()
        } catch (_: Throwable) { "{\"ok\":true}" }
    }


    /** 本机是否已有扫码会话（有 → 可以静默刷新，不必再弹窗）。
     *  ★ 3.22.21：宽松版 → 严格版。会话已作废时若仍回 "1"，前端会去走"静默刷新"
     *  然后静默失败，用户只看到"没反应"；回 "0" 才会正常弹扫码窗。 */
    @JavascriptInterface
    fun watchHasSession(): String =
        jbool(com.qinl.car.pub.cloud.CloudRoute.hasWatch())

    /** 静默刷新钥匙（用已托管会话直接拉 dk，不弹窗、不扫码）。 */
    @JavascriptInterface
    fun watchKeyRefresh() {
        WatchCloud.attach(act.applicationContext)
        scope.launch {
            val out = JSONObject()
            try {
                val r = WatchQrService.refreshSilently(act.applicationContext)
                out.put("ok", r.first)
                out.put("msg", r.second)
                out.put("silent", true)
                if (r.first) out.put("dkFp", "-")
            } catch (t: Throwable) {
                out.put("ok", false)
                out.put("msg", FriendlyError.fromException(t))
                out.put("silent", true)
            }
            push("onWatchQr", out.toString())
        }
    }


    /* ★★★ 3.15.114（用户：「去掉『开始探测』这个按钮以及相对应的功能 这个是测试功能」）：
       watchProbe 桥方法 + WatchCloud.probe() + 界面探测框/回显整体移除。
       实测结论（watch 云端指令与账户域同全集、熄火统一走 CLOSEAIR）已固化进
       WatchCloud.CMD_TYPE 注释，探测工具不再需要留在 App 内。 */

    // ═══════════════════════════════════════════════════════════════════════
    // ★★★ 登录直连蓝牙控车（**不扫码**）★★★
    //   （原 2026-10-09 删除说明；2026-10-11 上文扫码入口已恢复，两条路径并存。）
    //   本路径 = `BydLoginKeyFetch.prepareLegacyLogin()`（见下）：
    //     账号登录 → 挖车主手机号（车辆列表 empowerMobile）+ 云端取 blueToothPassword
    //     → 走 legacy 直控。**不扫码、不碰 dk**。
    //   （依据：2026-10-09 交接文档 §1~§5；实机飞行模式纯蓝牙解锁 571ms 成功，
    //     即控车与云端彻底解耦。）
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * 「蓝牙直连 · 一键准备」（不扫码）：登录后挖号 + 取蓝牙密码 + 落盘；失败不抛。
     * ⚠ 必须 `withContext(Dispatchers.IO)` —— `BydHttpUrlConnection` 同步阻塞，
     *   而本类 `scope` 是 `Dispatchers.Main`（见 BydLocal.assertNotMainThread 的说明）。
     */
    @JavascriptInterface
    fun legacyPrepare() {
        // ★★★ 2026-10-12（用户要求）：账户页「登录时获取蓝牙钥匙」**未勾选** ⇒ 本自动兜底准备
        //   **静默跳过**（否则用户每次点「立即连接」都会被弹一条取钥匙提示）。钥匙改由用户在
        //   「蓝牙」页点「扫码授权钥匙」获取。
        if (CredentialManager.get(CredentialManager.LOGIN_GET_BLE_KEY, "").trim() == "0") {
            AppLog.add("[蓝牙直连] 已关闭「保存时获取蓝牙钥匙」→ 跳过自动准备（钥匙请用「扫码授权钥匙」获取）")
            return
        }
        scope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { BydLoginKeyFetch.prepareLegacyLogin() }
            } catch (t: Throwable) {
                "✗ 准备失败：" + (t.message ?: t.javaClass.simpleName)
            }
            try {
                push(
                    "onLegacyPrepare",
                    JSONObject().put("ok", !msg.startsWith("✗")).put("msg", msg).toString()
                )
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6167", swE) }
            try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:6168", swE) }
        }
    }


    /**
     * ★★★ 3.26.131（用户 2026-12-06）：**「获取蓝牙钥匙」= 账户优先，不扫码**。
     *
     * 与 [legacyPrepare] 的区别（三点，缺一不可）：
     *  1. 不受「登录时获取蓝牙钥匙」勾选影响 —— 用户是**明确点了按钮**要钥匙，那开关只管自动流程；
     *  2. 回执带 `via="account"`，前端据此把结果认成账户线（同一个 onLegacyPrepare 回调，
     *     不标来源会和后台自动准备混在一起，导致"没权限"被当成普通失败悄悄吞掉）；
     *  3. 带 `noPerm`：账户对这台车**没有蓝牙钥匙权限**（code=240 车主认证 / 云端不给
     *     blueToothPassword / 设备占用）时为 true —— 前端据此继续弹二维码，
     *     并要求用**主账户（车主）**扫码授权。没网、挖号失败这类不算没权限。
     *
     * 账户凭据本身没有时回 `noAccount=true` —— 前端直接走扫码（老扫码用户路径）。
     */
    @JavascriptInterface
    fun accountKeyPrepare() {
        // ★★★ 3.26.132（用户 2026-12-06 定案）：「账户登录后有蓝牙钥匙授权的就直接复用」。
        //   判据与 bleState.keyReady 完全同源（isKeyReady || isLegacyReady）——
        //   一处是 DK 钥匙，一处是老钥匙（uid11 + pwd14/登录密码）。任一成立即视为已授权：
        //   **不打云、不出码、不覆盖盘上材料**，只在界面回一条「已就绪」。
        val dkReady = try { BydBleKeyManager.getInstance(act).isKeyReady } catch (_: Throwable) { false }
        val legacyReady = try { com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady() } catch (_: Throwable) { false }
        // ★★★ 3.26.134：**DK 车只认 dk**。缺 dk 时 legacy 虽然能握手（降级可用），
        //   但那不是用户要的钥匙，直接「复用」会让他永远看不到扫码恢复入口。
        val dkCar = try { com.qinl.car.pub.CredentialManager.keyFamily() == "dk" } catch (_: Throwable) { false }
        val readyNow = if (dkCar) dkReady else (dkReady || legacyReady)
        if (readyNow) {
            AppLog.add("[蓝牙直连] 「获取蓝牙钥匙」：本机已有蓝牙钥匙授权 → 直接复用（不打云、不弹扫码）")
            try {
                push(
                    "onLegacyPrepare", JSONObject()
                        .put("ok", true).put("via", "account").put("reused", true)
                        .put("msg", "✓ 本机已有蓝牙钥匙授权，直接复用（无需再扫码，也无需重新取）")
                        .toString()
                )
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6207", swE) }
            try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:6208", swE) }
            return
        }
        if (!BydLocal.isConfigured()) {
            AppLog.add("[蓝牙直连] 「获取蓝牙钥匙」：本机没有账户凭据（用户名/密码）→ 走扫码授权")
            try {
                push(
                    "onLegacyPrepare", JSONObject()
                        .put("ok", false).put("via", "account").put("noAccount", true)
                        .put("msg", "✗ 本机还没登录比亚迪账户：请先在账户页填账号 / 密码并保存，或用主账户扫码授权")
                        .toString()
                )
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6220", swE) }
            return
        }
        scope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { BydLoginKeyFetch.prepareLegacyLogin() }
            } catch (t: Throwable) {
                "✗ 账户取钥匙异常：" + (t.message ?: t.javaClass.simpleName)
            }
            // ★★★ 3.26.135：账户线现在能拿到 **DK**（watchInfo/syn 直取），成功判据必须两条都认，
            //   否则 DK 就绪时 isLegacyReady()=false → ok=false → 前端弹扫码（新 DK 用户又被赶去扫码）。
            val dkOk = try { com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(act).isKeyReady } catch (_: Throwable) { false }
            val lgOk = try { com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady() } catch (_: Throwable) { false }
            val ok = msg.trimStart().startsWith("✓") && (dkOk || lgOk)
            val noPerm = !ok && looksNoKeyPermission(msg)
            // ★★★ 3.26.134：DK 车缺 dk —— 原生用 "[SCAN]" 显式标记（不是"没权限"，也不是"网络错"）。
            val needScan = !ok && msg.contains("[SCAN]")
            if (needScan) AppLog.add("[蓝牙直连] 本车是 DK 钥匙且本机 dk 缺失 → 界面将直接出码（主账户扫码恢复）")
            if (noPerm) AppLog.add("[蓝牙直连] 账户对这台车没有蓝牙钥匙权限 → 界面将转为扫码授权（需主账户）")
            try {
                push(
                    "onLegacyPrepare", JSONObject()
                        .put("ok", ok).put("via", "account").put("noPerm", noPerm)
                        .put("needScan", needScan)
                        .put("msg", msg.replace("[SCAN]", ""))
                        .toString()
                )
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6247", swE) }
            try { push("onBleState", bleState()) } catch (swE: Throwable) { AppLog.swallow("web.bridge:6248", swE) }
        }
    }

    /**
     * 账户取钥匙失败里，哪些属于「这台车不给这个账户蓝牙权限」——
     * 只有这一类才应该继续弹扫码（用主账户授权）；没网 / 挖号失败 / 凭据错都不弹。
     *
     * 关键词来源（BydLoginKeyFetch 的失败文案）：
     *  · code=240「该功能需要车主认证」 —— 授权账户 / 未绑定的账号；
     *  · watchInfo 没给 blueToothPassword —— 云端拒绝下发密码；
     *  · 设备占用（账号在别的手机取过钥匙）—— 官方提示里就带「扫码」；
     *  · 车机 code=40 已被判为「重新扫码」的同类。
     */
    private fun looksNoKeyPermission(msg: String): Boolean {
        // ★★★ 3.26.132：先排掉「请求没打通」这一类 —— 断网 / 登录态失效会被旧文案带出
        //   blueToothPassword 字样，前端据此弹扫码；而扫码域名现在正是不可用的那条线。
        //   这类只提示重试，绝不弹码。
        if (msg.contains("请求异常") || msg.contains("云端请求")) return false
        if (msg.contains("blueToothPassword")) return true
        if (msg.contains("车主认证")) return true
        if (msg.contains("code=240")) return true
        if (msg.contains("设备占用")) return true
        if (msg.contains("没有蓝牙权限") || msg.contains("未被授权")) return true
        return false
    }


    // ───────────────────── 车型名自定义（★ 3.14.180）─────────────────────
    //   用户 2026-10-08：「车型 长按3秒后就能自定义」。长按顶栏车型名 → 输入框 →
    //   存这里（CredentialManager）。空串 = 恢复云端车型名。
    //   ⚠ 纯显示层：不参与蓝牙/云端任何判定，也不影响车况数据。

    /** ★ 3.26.117：读车型图 URL（扫码登录时原生落盘，设置页冷启动/扫码成功桥读兜底）。 */
    @JavascriptInterface
    fun getCarImageUrl(): String = try {
        com.qinl.car.pub.CarImageStore.get()
    } catch (_: Throwable) {
        ""
    }

    /** 读自定义车型名（空串 = 未自定义，界面回落云端车型名）。 */
    @JavascriptInterface
    fun getCarName(): String = try {
        CredentialManager.get(CredentialManager.CAR_NAME_OVERRIDE, "")
    } catch (_: Throwable) {
        ""
    }

    /** 写自定义车型名；传空串 = 恢复默认。
     *  ★ 3.20.53（用户：「APP里修改了车型名称，桌面小卡片不能同步吗？一直显示默认的」）：
     *  写完立即重渲染桌面卡 —— 卡片标题在 [com.qinl.car.pub.widget.CarWidgetProvider.snap]
     *  里每次都会重读 CAR_NAME_OVERRIDE，但此前**没有任何东西通知它重画**，
     *  只能等下一轮车况刷新（息屏/停扫时遥遥无期），用户看到的就是"一直不同步"。
     *  只 updateAll（用现有 brief 重画），不拉车况、不抢 realtimeGate。 */
    @JavascriptInterface
    fun setCarName(s: String) {
        try {
            // 限长 24：车型名是顶栏一行字，太长会把标题挤到换行（真超了也让它存不下）。
            CredentialManager.put(
                CredentialManager.CAR_NAME_OVERRIDE,
                (s ?: "").trim().take(24)
            )
            com.qinl.car.pub.widget.CarWidgetProvider.updateAll(act)
        } catch (_: Throwable) {
        }
    }

    // ───────────────────────── 保活 / 权限 ─────────────────────────

    /** ★ 3.14.46：带本地兜底 —— 国产 ROM 上系统查询恒为 false，只信它会永远显示「未加白」。 */
    @JavascriptInterface
    fun batteryIgnored(): String = jbool(KeepAliveHelper.isBatteryOk(act))

    // ★★★ 3.14.174（用户 2026-10-08：「部分用户反馈后台保活不住，华为用户居多」）：
    //   自启动这一组。华为 / 荣耀「应用启动管理」的三个开关（允许自启动 / 关联启动 /
    //   后台活动）**没有公开 API 可查**，所以这里给不出"开没开"的直接读数，只能：
    //     ① 给出**分厂商的开启步骤**让人照着做（autoStartSteps）；
    //     ② 用「本次开机后有没有收到 BOOT_COMPLETED」**反推**（autoStartState，间接判定）。


    /** 该厂商「怎么开自启动」的步骤（`\n` 分隔、含 `<b>` 标记；前端负责转义 + 换行）。 */
    @JavascriptInterface
    fun autoStartSteps(): String = try { KeepAliveHelper.autoStartSteps() } catch (_: Throwable) { "" }


    /** 是否华为 / 荣耀系 —— 界面据此把那套三开关引导提到最显眼处。 */
    @JavascriptInterface
    fun isHuaweiLike(): String = jbool(try { KeepAliveHelper.isHuaweiLike() } catch (_: Throwable) { false })

    /**
     * 打开本机「自启动 / 应用启动管理」设置页。
     * @return `1` = 已打开；`0` = 该机型没有已知入口（界面应提示用户手动去找）。
     */
    @JavascriptInterface
    fun openAutoStart(): String = try {
        jbool(KeepAliveHelper.openAutoStartSettings(act))
    } catch (_: Throwable) {
        "0"
    }

    /* ★★★ 3.21.24（用户 2026-11-04「删除 0x3D 的测试界面和按钮」）：
       `openMicro3d()` 桥方法已随 Micro3dActivity 一起删除（前端按钮也没了，无调用点）。
       0x3D 判定链路（MicroSwitchGate / Micro3dMonitor）原样保留。 */

    // ── ★★★ 3.21.15：「充电时停止采集」开关（默认关）────────────────────────
    /** 返回 `"1"` = 已开启（充电就停采）；`"0"` = 关闭（充电照常采集）。 */
    @JavascriptInterface
    fun chargePause(): String = jbool(try {
        BleRuntime.chargePauseOn(act)
    } catch (_: Throwable) { false })

    /** @param on `"1"` 开 / `"0"` 关。落盘后**立刻**按新配置校准一次（插着电开开关 ⇒ 当场停）。 */
    @JavascriptInterface
    fun setChargePause(on: String): String = try {
        val v = on == "1" || on == "true"
        BleRuntime.setChargePauseOn(act, v)
        try { com.qinl.car.pub.AutoPause.sync(act.applicationContext, "界面切换充电停采：${if (v) "开" else "关"}") } catch (swE: Throwable) { AppLog.swallow("web.bridge:6357", swE) }
        "1"
    } catch (_: Throwable) {
        "0"
    }

    /**
     * ★★★ 3.14.174：**保活体检**（一次拿全，界面直接摊开）。
     *
     *   为什么做成一个聚合读数：用户报"保活不住"时，我们需要的是**同时**看到
     *   机型 / 电池白名单 / 自启动状态 / 服务最近一次被拉起的时间与原因 ——
     *   分开一项项问，用户答不全，我们也判不出是哪一环断的。
     *
     *   返回 JSON（值都是中文可读文本）：
     *     vendor / model / android / battery / powerSave / autoStart /
     *     bootCount / lastStartAt / lastStartReason
     */
    @JavascriptInterface
    fun keepAliveReport(): String = try {
        val b = org.json.JSONObject()
        b.put("vendor", KeepAliveHelper.vendorName())
        b.put("model", AppLog.deviceModel())
        b.put("android", android.os.Build.VERSION.RELEASE +
            " (API " + android.os.Build.VERSION.SDK_INT + ")")
        b.put("battery", if (KeepAliveHelper.isBatteryOk(act)) "是" else "否")
        b.put("powerSave", if (KeepAliveHelper.isPowerSaveMode(act)) "开" else "关")
        b.put("autoStart", KeepAliveHelper.autoStartState(act))
        b.put("bootCount", com.qinl.car.pub.BleScanService.bootCount)
        b.put("lastStartAt", com.qinl.car.pub.BleScanService.lastStartAt)
        b.put("lastStartReason", com.qinl.car.pub.BleScanService.lastStartReason)
        /* ★★★ 3.21.24（用户 2026-11-04）：「耗电分析里面的文字描述有问题，改一下」。
           光有"启动过几次"说不清现在到底在不在耗电。这里补三个真实状态位：
             · alive  = 守护服务在不在
             · idle   = 在不在"休眠态"（服务活着、但采集全停）
             · idleReason = 为什么停（WiFi / 定时 / 充电 / 用户关……）
           前端据此显示出「正在采集 / 已暂停采集（原因） / 服务未运行」三态，
           而不是让用户对着一句静态文案猜。 */
        b.put("alive", if (com.qinl.car.pub.BleScanService.isAliveNow()) 1 else 0)
        b.put("idle", if (com.qinl.car.pub.BleScanService.isIdleNow()) 1 else 0)
        b.put("idleReason", com.qinl.car.pub.BleScanService.idleReason())
        b.toString()
    } catch (_: Throwable) {
        "{}"
    }

    // ★★★ 3.14.125（方案二瘦身）：删除 guardAlive() 与 accAlive()/openAccessibility() ——
    //   双进程守护（GuardService）与无障碍保活锚点（KeepAliveAccessibilityService）已整体移除。

    /* ★★★ 3.21.24（用户 2026-11-04「卸载重装没恢复配置」）：配置备份的「所有文件访问」通道。
       ------------------------------------------------
       为什么需要它：走 MediaStore 写的备份，`owner_package_name` 是本包，
       **卸载时系统会连文件一起清掉** —— 这就是"重装后配置没了、又生成一个新文件"的真根因，
       代码层面绕不过去。只有用 File API 直写公共目录（需要这个权限），文件才不属于本包，
       卸载后仍然留在 /sdcard/Download 里，重装开机即可读到。
       ⚠ 只在设置页给一个入口，不主动弹窗骚扰。 */

    /** `1` = 已授予；`0` = 未授予（未授予时自动回落 MediaStore，清数据能恢复、卸载不能）。 */
    @JavascriptInterface
    fun confAllFiles(): String = try {
        if (com.qinl.car.pub.cloud.ConfFile.hasAllFiles()) "1" else "0"
    } catch (_: Throwable) {
        "0"
    }

    /**
     * 立刻按**当前通道**重写一次备份（开通「所有文件访问」后调用）。
     *
     * 为什么需要：权限刚开的那一瞬间，磁盘上那份还是旧的 MediaStore 条目（owner = 本包），
     * 用户如果这时候直接卸载去重装，仍然会丢。这里补写一次，把它变成普通文件，
     * 用户不用"先去改个设置"才能让备份生效。
     */
    @JavascriptInterface
    fun confBackupNow(): String = try {
        val app = act.applicationContext
        Thread({
            try {
                com.qinl.car.pub.cloud.ConfFile.save(app, com.qinl.car.pub.cloud.ConfSnapshot.snapshotJson(app))
                AppLog.add("配置备份：已按新通道重写一份（所有文件访问）")
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6435", swE) }
        }, "conf-resave").start()
        "1"
    } catch (_: Throwable) {
        "0"
    }

    /**
     * ★★★ 3.21.38：让用户自己点一次「从手机备份恢复」。
     *
     * 为什么必须给这个口子：卸载重装后「所有文件访问」会被系统撤销，首次开机那一刻读不到
     * Download 里的备份，旧代码会当场判死（写 done），用户**之后再去授权也永远不重试**。
     * 现在改成：判定失败时保留窗口，用户授权回来点这个按钮就能当场恢复。
     *
     * 同步执行（读一个小 JSON + 写 prefs，几十毫秒），前端拿到结果直接弹 toast。
     * @return `{"ok":0/1,"already":0/1,"report":"…"}`
     */
    @JavascriptInterface
    fun confRestoreNow(): String = try {
        com.qinl.car.pub.cloud.ConfFile.restoreNow(act)
    } catch (t: Throwable) {
        AppLog.add("配置备份：手动恢复异常 ${t.javaClass.simpleName}")
        "{\"ok\":0,\"already\":0,\"report\":\"恢复过程出错\"}"
    }

    /** `{"done","ok","report","tries","allFiles","media"}` —— 设置页用它显示真实状态。 */
    @JavascriptInterface
    fun confBakState(): String = try {
        com.qinl.car.pub.cloud.ConfFile.stateJson(act)
    } catch (_: Throwable) {
        "{\"done\":0,\"ok\":0,\"report\":\"\",\"tries\":0,\"allFiles\":0,\"media\":\"\"}"
    }

    /** 跳到系统的「所有文件访问」授权页（本 App 的详情页）。 */    @JavascriptInterface
    fun openConfAllFiles(): String = try {
        val i = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            android.content.Intent(
                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                android.net.Uri.parse("package:" + act.packageName)
            )
        } else {
            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + act.packageName))
        }
        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        act.startActivity(i)
        "1"
    } catch (_: Throwable) {
        // 部分 ROM 没有这个 action → 退回应用详情页
        try {
            act.startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + act.packageName)
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "1"
        } catch (_: Throwable) {
            "0"
        }
    }

    @JavascriptInterface
    fun requestBattery() {
        ui.post {
            try {
                // ★3.14.46：手动点过也记一笔（用户又主动设了一次），保证之后不再自动弹
                KeepAliveHelper.markBatteryPrompted(act)
                KeepAliveHelper.requestIgnoreBatteryOptimizations(act)
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6504", swE) }
        }
    }

    @JavascriptInterface
    fun hasBlePerm(): String = try {
        jbool(com.qinl.car.pub.BleScanService.hasPermissions(act))
    } catch (_: Throwable) {
        "0"
    }

    @JavascriptInterface
    fun requestBlePerm() {
        ui.post {
            val missing = com.qinl.car.pub.BleScanService.missingPermissions(act)
            if (missing.isEmpty()) return@post
            if (act is com.qinl.car.pub.MainActivity) act.requestBlePermissions()
        }
    }

    /**
     * ★★★ 3.14.196（用户 2026-10-09：「**可以在 APP 里面让用户授予权限**」）：
     *   权限状态一览 —— 设置页「保活」区用它显示读数、并决定按钮文案。
     *
     *   · `postNotif` 缺 ⇒ Android 13+ 会把解锁/锁车通知**静默丢弃** ⇒ 息屏/锁屏看不到结果；
     *   · `bgLocation` / `ble` 与原有保活项口径一致，一起给出来省得界面多次过桥。
     */
    @JavascriptInterface
    fun permState(): String = try {
        val b = JSONObject()
        fun granted(p: String): Boolean =
            act.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val notifOk = if (Build.VERSION.SDK_INT < 33) true
                      else granted(android.Manifest.permission.POST_NOTIFICATIONS)
        b.put("postNotif", notifOk)
        b.put("bgLocation", com.qinl.car.pub.BleScanService.hasBackgroundLocation(act))
        b.put("ble", com.qinl.car.pub.BleScanService.hasPermissions(act))
        b.toString()
    } catch (_: Throwable) {
        "{}"
    }

    /**
     * ★★★ 3.24.76（用户 2026-11-21：「所有通知，为什么我给了锁屏通知权限 为什么还是锁屏界面
     *   显示不了？」）：**锁屏通知自检**。
     *
     * 「给了权限还是看不到」有三层，缺任何一层都不显示：
     *   ① 通知权限（POST_NOTIFICATIONS）—— `postNotif`；
     *   ② 系统「锁屏通知」总开关 —— `globalLock`（`lock_screen_show_notifications`），
     *      以及「锁屏显示内容」`privateLock`（`lock_screen_allow_private_notifications`）；
     *   ③ 渠道是否被关掉（`importance == NONE`）。
     *
     * ★★★ 3.24.80（2026-11-21）：**推翻了 3.24.76 的判断依据**。
     *   渠道的 `lockscreenVisibility` 是**系统保留字段** —— AOSP `NotificationChannel.java`
     *   （API 26~35 一致）原文：`Only modifiable by the system and notification ranker.`
     *   App 调 setLockscreenVisibility 只改本进程字段，服务端建渠道时归一成
     *   `VISIBILITY_NO_OVERRIDE`。实测（Android 14 模拟器）：写 PUBLIC，读回恒为 **-1000**，
     *   换渠道 id 也一样。⇒ `lock` 字段仍然返回（诊断要用），但**不能作为判据**，
     *   前端不能再把 `lock != 1` 显示成「锁屏隐藏」（那是误报）。
     *
     * 返回 JSON：
     * ```json
     * {"enabled":true,                       // 应用级通知总开关
     *  "actions":{"exists":true,"imp":3,"lock":-1000,"blocked":false},
     *  "service":{...},"alarm":{...},
     *  "globalLock":1,                       // 锁屏通知总开关，-1 = 读不到（ROM 无此键）
     *  "privateLock":1,                      // 锁屏显示内容，-1 = 读不到
     *  "postNotif":true,                     // Android 13+ 通知运行时权限
     *  "appNotif":true, "hidden":false}
     * ```
     * `imp` 3=DEFAULT 4=HIGH 2=LOW 1=MIN 0=NONE；`lock` 为系统保留字段（正常恒 -1000）。
     */
    @JavascriptInterface
    fun notifDiag(): String = try {
        val b = JSONObject()
        val nm = act.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        b.put("enabled", nm.areNotificationsEnabled())
        fun ch(id: String): JSONObject {
            val c = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try { nm.getNotificationChannel(id) } catch (_: Throwable) { null }
            } else null
            return JSONObject().apply {
                put("exists", c != null)
                put("imp", c?.importance ?: -1)
                put("lock", c?.lockscreenVisibility ?: -1)
                put("blocked", c == null || c.importance == android.app.NotificationManager.IMPORTANCE_NONE)
            }
        }
        b.put("actions", ch(ActionFeedback.CHANNEL_ID))
        b.put("service", ch(com.qinl.car.pub.BleScanService.CHANNEL_ID))
        b.put("alarm", ch(com.qinl.car.pub.AlarmCenter.CHANNEL_ID))
        fun sec(k: String): Int = try {
            android.provider.Settings.Secure.getInt(act.contentResolver, k, -1)
        } catch (_: Throwable) { -1 }
        b.put("globalLock", sec("lock_screen_show_notifications"))
        /* ★ 3.24.80：这一项才是「锁屏上能不能看到字」的开关。
           0 = 只显示"内容已隐藏"（PUBLIC 也没用），1 = 正常显示。 */
        b.put("privateLock", sec("lock_screen_allow_private_notifications"))
        b.put("postNotif", if (Build.VERSION.SDK_INT >= 33) {
            act.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else true)
        /* ★ 3.24.76：App 内还有两个开关能让通知压根不发（不是系统权限问题）：
             · `notif_enabled` —— 首页「通知」总开关，关掉后控车结果一条都不发；
             · `notify_hidden` —— 前台服务通知上的「隐藏」按钮，点了锁屏变 SECRET。
           用户报"所有通知都不显示"时，这两项必须一起排查，否则会一直以为是系统权限。 */
        b.put("appNotif", try { ActionFeedback.notifEnabled(act) } catch (_: Throwable) { true })
        b.put("hidden", try {
            act.getSharedPreferences("qinl_runtime", Context.MODE_PRIVATE)
                .getBoolean("notify_hidden", false)
        } catch (_: Throwable) { false })
        b.toString()
    } catch (_: Throwable) {
        "{}"
    }

    /**
     * ★ 3.24.76：直达**渠道**通知设置页（`kind` = `actions` / `service` / `alarm`）。
     *
     * 为什么不是跳应用通知页：小米/红米上「锁屏通知」这个开关在**渠道详情页**里
     * （应用通知页只有总开关和渠道列表，进去才看得到「锁屏：显示/不显示」）。
     * 用户点了「通知权限」按钮跳到应用通知页后仍找不到该开关，就是这一层差。
     */
    @JavascriptInterface
    fun openNotifChannel(kind: String) {
        ui.post {
            try {
                val id = when (kind) {
                    "service" -> com.qinl.car.pub.BleScanService.CHANNEL_ID
                    "alarm" -> com.qinl.car.pub.AlarmCenter.CHANNEL_ID
                    else -> ActionFeedback.CHANNEL_ID
                }
                act.startActivity(
                    Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, act.packageName)
                        .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) {
                try {
                    act.startActivity(
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, act.packageName)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (swE: Throwable) { AppLog.swallow("web.bridge:6649", swE) }
            }
        }
    }


    /**
     * ★★★ 3.15.91（用户）：示波器波形历史 + 触发标注拉取。
     *   返回 {"buf":[{t,raw,filt}...], "triggers":[{t,action}...]} —— 原生侧持久化，
     *   划掉后台也不丢；前端打开示波器时一次性拉回，再叠加实时采样。
     */
    @JavascriptInterface
    fun scopeHistory(): String = com.qinl.car.pub.BleScanService.scopeHistoryJson()

    /**
     * ★★★ 3.20.17：示波器实时段同源化 —— 增量拉取 t > sinceMs 的原生波形点。
     *   前端每 500ms 拉一次（延迟几百 ms，感知不到），替代原来 200ms 从 bleState
     *   自补点的做法：原生只记真帧值，读失败的 -100 哨兵从此进不了波形。
     */
    @JavascriptInterface
    fun scopeHistorySince(sinceMs: Long): String =
        com.qinl.car.pub.BleScanService.scopeHistorySinceJson(sinceMs)

    /**
     * ★★★ 3.14.196：统一的手动授权入口（`kind` = `"notif"`）。
     *   转发到 [com.qinl.car.pub.MainActivity.requestNotifPermissions]。
     *
     *   ⚠ 必须 post 到主线程：权限申请要在 Activity 上下文、且不能在 JS 桥线程弹框。
     */
    @JavascriptInterface
    fun requestPerm(kind: String) {
        ui.post {
            try {
                val a = act
                if (a !is com.qinl.car.pub.MainActivity) return@post
                when (kind) {
                    "notif" -> a.requestNotifPermissions()
                }
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6687", swE) }
        }
    }

    /**
     * ★★★ 3.14.197（用户 2026-10-09 二次澄清：「**我们不是去检测权限有没有给到，
     *   还是检测我们 APP 是否在后台运行**，如果不能就让用户自己去做后台保活」）：
     *   **后台运行体检**（设置页读数用；通知栏那边读的是同一份 [KeepAliveHelper.runtime]，
     *   保证两处说的话永远是同一句）。
     *
     *   · `stable`     后台是否保住了（★3.16.71 主判据 = **24h 内被系统清掉后自愈的次数**）
     *   · `kills`      24h 内「被系统清掉、又靠自愈通道爬回来」的次数（判据与文案都用它）
     *   · `launches`   24h 内服务被重建总次数（含开机 / 覆盖安装 / 用户自己划掉；只作读数）
     *   · `uptimeText` 当前连续运行时长（人类可读）
     *   · `muted`      提醒是否已静音（用户点过「不再提醒」）
     *   · `fixes`      判定没保住时建议去做的项（"未加入电池白名单、未允许自启动"），可能为空
     *   · `threshold`  判定阈值（暴露出去，免得前端又写死一个数）
     */
    @JavascriptInterface
    fun runtimeState(): String = try {
        val b = JSONObject()
        val r = KeepAliveHelper.runtime(act, com.qinl.car.pub.BleScanService.serviceUptimeMs())
        b.put("stable", r.stable)
        b.put("kills", r.kills)
        b.put("launches", r.launches)
        b.put("uptime", r.uptimeMs)
        b.put("uptimeText", KeepAliveHelper.humanDuration(r.uptimeMs))
        b.put("muted", KeepAliveHelper.keepAliveMuted(act))
        b.put("fixes", r.fixes.joinToString("、") { it.label })
        b.put("threshold", KeepAliveHelper.unstableThreshold())
        b.toString()
    } catch (_: Throwable) {
        "{}"
    }


    /**
     * ★★★ 3.14.197：App 内的「去修保活」——
     * 跳到**最该先修的那一项**的系统设置页（顺序见 [KeepAliveHelper.openFixSettings]）。
     * 与通知栏那颗「去设置保活」走的是**同一个函数**，所以两边跳到的地方必然一致。
     */
    @JavascriptInterface
    fun openKeepAliveFix() {
        ui.post {
            try { KeepAliveHelper.openFixSettings(act) } catch (swE: Throwable) { AppLog.swallow("web.bridge:6731", swE) }
        }
    }

    /**
     * ★★★ 3.26.21：打开**订阅测试页**（[com.qinl.car.pub.SubTestActivity]）。
     *
     * 那个页面只走 BLE：八条 `c2` 可订阅类型 + 0x23 主状态 + 蓝牙车况查询，
     * **一行云端代码都没有**，也不检测 0x3D（点「查询车况」后 3 秒的应答除外）。
     * 放这里是为了让设置页能直接点开 —— 车机上不方便敲 adb。
     */
    @JavascriptInterface
    fun openSubTest(): String = try {
        val i = android.content.Intent(act, com.qinl.car.pub.SubTestActivity::class.java)
        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        act.startActivity(i)
        "1"
    } catch (t: Throwable) {
        AppLog.add("订阅测试页启动失败：${t.javaClass.simpleName}: ${t.message}")
        "0"
    }




    // ★ 3.14.2：`keyHexOnce()` 已删除。
    //   它原本返回的是**内置假密钥**（builtinKeyHex），无任何调用者，
    //   且与「APK 里不内置蓝牙底数据」的要求直接冲突。


    /**
     * ★★★ 3.20.66（用户 2026-10-30）：「你把备份后的配置记录文件放到 sdcard/download 目录下呀」。
     *
     * 开机时 [com.qinl.car.pub.cloud.ConfFile.autoRestore] 可能已经从 Download 里恢复过一次配置，
     * 但那会儿 WebView 还没起来、localStorage 根本写不进去。
     * 前端启动后调这个把「恢复报告 + 界面设置快照」取走：
     *   · report 非空 ⇒ 弹一次 toast 告诉用户"从手机备份恢复了什么"；
     *   · ls 非空 ⇒ 前端自己写回 localStorage 并重载（原生不碰 WebView）。
     * 取一次就清掉，不重复弹。
     */
    @JavascriptInterface
    fun takeLocalRestore(): String = try {
        com.qinl.car.pub.cloud.ConfFile.takePending(act)
    } catch (_: Throwable) {
        "{\"report\":\"\",\"ls\":\"\",\"ok\":0,\"pending\":0}"
    }

    // ── 本地配置备份（Download/qinl-car-conf.json）────────────────────────

    /**
     * 配置变了就把当前配置写一份到本地文件（10 秒节流；force = 立刻写）。
     *
     * 与云无关：不联网、不需要任何账号，只在 /sdcard/Download 落一份 JSON，
     * 卸载重装后由 [com.qinl.car.pub.cloud.ConfFile.autoRestore] 自动读回。
     */
    private fun confArchive(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val gap = now - localLastAt
        if (!force && gap in 0 until LOCAL_MIN_GAP_MS) {
            // ★ 审查报告6-4（3.26.207）：10s 节流窗内被跳过时，原来的实现就把这次变更
            //   静默丢了 —— 若之后再无调用，最后一次配置改动永远不落备份。
            //   改成拖尾补写：把剩余窗口排一个延迟写，窗口到点补一份快照（幂等，写多份无害）。
            val remain = LOCAL_MIN_GAP_MS - gap
            try {
                ui.postDelayed({
                    try {
                        confArchiveLocked()
                    } catch (swE: Throwable) { AppLog.swallow("web.bridge:6801", swE) }
                }, remain)
            } catch (swE: Throwable) { AppLog.swallow("web.bridge:6802", swE) }
            return
        }
        confArchiveLocked()
    }

    /** 真正落备份的部分（localLastAt 已过闸才进来；写入失败则把闸门回拨，下一发自动重试）。 */
    private fun confArchiveLocked() {
        localLastAt = System.currentTimeMillis()
        try {
            Thread({
                try {
                    com.qinl.car.pub.cloud.ConfFile.save(
                        act,
                        com.qinl.car.pub.cloud.ConfSnapshot.snapshotJson(act)
                    )
                } catch (swE: Throwable) {
                    AppLog.swallow("web.bridge:6798", swE)
                    // 写挂了别把闸门占住：回拨 10s，让下一次 confArchive 能立刻进来重试
                    localLastAt = System.currentTimeMillis() - LOCAL_MIN_GAP_MS
                }
            }, "conf-file").start()
        } catch (swE: Throwable) { AppLog.swallow("web.bridge:6800", swE) }
    }

    /* ★★★ 3.20.67（用户 2026-10-30）：「**手动备份的这个按钮删除。修改完自动保存备份**」。
       ⇒ 原来的 `confBackupNow()` 桥方法已随按钮一起删除（前端已无任何调用点）。
       自动保存走 [confArchive]：任何配置写入后 10 秒节流内必落一份
       `/sdcard/Download/qinl-car-conf.json`，不依赖用户点按钮、不需要任何账号。 */

    /**
     * 前端把「界面设置快照」交给原生缓存（原生只在 push 时原样塞进存档，不解析）。
     *
     * 为什么要走这条：主题 / 防误触 / 每个按钮的音效 id 与音量 / 车牌隐藏 / 车图…
     * 全在前端 localStorage 里，原生看不见也备份不到 —— 而用户要的是「所有自定义值
     * 重装自动读取」。所以前端每 30 秒（以及页面隐藏时）把筛过的快照丢上来。
     *
     * ⚠ 筛选在前端做（[lsCollect]）：示波器缓冲、车图 base64 这些大对象/临时数据不进。
     * ⚠ 这里只缓存（prefs 一个 key），导出时由 [com.qinl.car.pub.cloud.ConfSnapshot] 原样带进本地备份。
     */
    @JavascriptInterface
    fun putLsSnapshot(json: String) {
        try { com.qinl.car.pub.cloud.ConfSnapshot.putLsSnapshot(act, json) } catch (swE: Throwable) { AppLog.swallow("web.bridge:6820", swE) }
    }

    // ───────────────────────── 保活：无障碍 ─────────────────────────

    /**
     * 无障碍保活状态。
     *
     * `enabled` = 用户有没有在系统设置里勾上（开关状态）；
     * `running` = 服务此刻是不是真的在跑（[KeepAliveA11yService.connectedAt] > 0）。
     * **两者不是一回事**：开关开着但服务没连上，通常是系统正在重启它，或用户刚关掉。
     */
    @JavascriptInterface
    fun a11yState(): String = try {
        val running = com.qinl.car.pub.keepalive.KeepAliveA11yService.connectedAt > 0L
        JSONObject()
            .put("enabled", com.qinl.car.pub.keepalive.KeepAliveA11yService.isEnabled(act))
            .put("running", running)
            .toString()
    } catch (_: Throwable) {
        JSONObject().put("enabled", false).put("running", false).toString()
    }


    /** 跳系统无障碍设置页。 */
    @JavascriptInterface
    fun openA11y() {
        try {
            nativeLog("打开系统无障碍设置（保活）")
            com.qinl.car.pub.keepalive.KeepAliveA11yService.openSettings(act)
        } catch (t: Throwable) {
            AppLog.add("打开无障碍设置失败 ${t.message ?: ""}")
        }
    }
}
