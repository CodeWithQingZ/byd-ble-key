package com.qinl.car.pub.wui

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.qinl.car.pub.AcBookingStore
import com.qinl.car.pub.ActionFeedback
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CloudCmdQueue
import com.qinl.car.pub.CmdLogStore
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.FriendlyError
import com.qinl.car.pub.KeepAliveHelper
import com.qinl.car.pub.LogUploader
import com.qinl.car.pub.OccupancyCache
import com.qinl.car.pub.bluetooth.BydBleSignClient
import com.qinl.car.pub.bluetooth.BydBleKeyManager
import com.qinl.car.pub.bluetooth.BydNativeBtBridge
import com.qinl.car.pub.byd.BydException
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.cloud.BemfaCards
import com.qinl.car.pub.cloud.BemfaMqtt
import com.qinl.car.pub.cloud.WatchChan
import com.qinl.car.pub.cloud.WatchQrService
import com.qinl.car.pub.byd.BydLoginKeyFetch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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

    companion object {
        /**
         * ★ 3.14.6 修正：这里就是 watchkit §2.7 的**车控码本体**（控制帧 DATA=e5‖cmd‖…），
         *   直接透传给 BydBleSignClient。旧值 0x01/0x03 是"车机回执的 action 码"，
         *   被底层 `if (cmdCode == 5) 0x05 else 0x07` 一 mapped，解锁实际发的是 0x07（上锁）。
         *   真机已标定：0x05 解锁 / 0x07 上锁 / 0x1a 开尾箱 / 0x18 关尾箱（watchkit 导出）；
         *   0x0a 闪灯鸣笛（协议导出推断，未实车验证，失败自动走远程兜底）。
         */
        private const val BLE_CMD_UNLOCK = 0x05
        private const val BLE_CMD_LOCK = 0x07
        private const val BLE_CMD_TRUNK_OPEN = 0x1a
        private const val BLE_CMD_TRUNK_CLOSE = 0x18
        private const val BLE_CMD_LOCATE = 0x0a

        /**
         * ★★★ 3.14.38：从**官方 so** 取车控码（闪灯 / 关窗 / 启动 / 熄火 / 空调）。
         *
         * 为什么不写死常量：协议导出文档里 0x03(开空调) / 0x08(熄火) 都标着
         * 「【推断】未实车验证」，而 so 是比亚迪自己的实现 —— 返回值就是车端认的码。
         * 取不到（so 未加载 / 返回 ≤0）就返回 null，调用方自动回落云端，
         * **绝不盲发未知码**（错码可能触发完全相反的动作，最坏情况会把车解锁）。
         */
        private fun nativeCode(name: String): Int? =
            try {
                BydNativeBtBridge.getCommandCodes()[name]?.takeIf { it in 1..0xFF }
            } catch (_: Throwable) {
                null
            }
    }

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // ───────────────────────── 基础设施 ─────────────────────────

    private fun push(fn: String, payload: String) {
        ui.post {
            val lit = JSONObject.quote(payload)
            web.evaluateJavascript(
                "window.Q&&window.Q.$fn&&window.Q.$fn($lit);", null
            )
        }
    }

    fun destroy() {
        try { scope.cancel() } catch (_: Throwable) {}
    }

    private fun jbool(b: Boolean) = if (b) "1" else "0"

    /** 蓝牙服务日志 → 界面日志区 */
    private val bleLogListener: (String) -> Unit = { msg -> push("onLog", msg) }

    /** ★ 3.14.14 蓝牙状态即时推送：RSSI/靠近远离每变化一次就推 UI（不再等轮询） */
    private val bleStateListener: (Int, String, Boolean) -> Unit = { _, _, _ ->
        push("onBleState", bleState())
    }

    /** 界面可见时才挂监听（避免不可见时白推 JS） */
    fun attachBleLog() {
        try { com.qinl.car.pub.BleScanService.addLogListener(bleLogListener) } catch (_: Throwable) {}
        try { com.qinl.car.pub.BleScanService.addStateListener(bleStateListener) } catch (_: Throwable) {}
    }

    fun detachBleLog() {
        try { com.qinl.car.pub.BleScanService.removeLogListener(bleLogListener) } catch (_: Throwable) {}
        try { com.qinl.car.pub.BleScanService.removeStateListener(bleStateListener) } catch (_: Throwable) {}
    }

    /** 界面回到前台时推一次最新状态 */
    fun pushBleState() {
        try { push("onBleState", bleState()) } catch (_: Throwable) {}
    }

    /** 原生侧统一日志（同时进 AppLog，供「导出日志」用） */
    private fun nativeLog(msg: String) {
        try { AppLog.add("[界面] " + msg) } catch (_: Throwable) {}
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
        // ★ 3.15.17（#229）：自定义音效的音频文件选择器
        if (req == REQ_PICK_SOUND) {
            sndResult = try {
                val uri = data?.data
                if (res == Activity.RESULT_OK && uri != null) {
                    val key = sndPendingKey
                    val ok = if (key.isEmpty()) false else {
                        val ins = act.contentResolver.openInputStream(uri)
                        if (ins == null) false else ActionFeedback.saveCustomSound(act, key, ins)
                    }
                    JSONObject().apply {
                        put("ok", ok)
                        put("key", key)
                        put("msg", if (ok) "已设为自定义音效" else "音频读取失败（换一段试试）")
                    }.toString()
                } else {
                    JSONObject().apply {
                        put("ok", false); put("cancelled", true); put("msg", "已取消")
                    }.toString()
                }
            } catch (t: Throwable) {
                JSONObject().apply {
                    put("ok", false); put("msg", "读取失败：" + (t.message ?: t.javaClass.simpleName))
                }.toString()
            }
            sndLatch?.countDown()
            return true
        }
        if (req != REQ_PICK_IMAGE) return false
        imgResult = try {
            val uri = data?.data
            if (res == Activity.RESULT_OK && uri != null) readImageDataUrl(uri) else ""
        } catch (_: Throwable) { "" }
        imgLatch?.countDown()
        return true
    }

    // ────────────────── ★ 3.15.17（#229）自定义控车音效 ──────────────────
    //   存储与优先级见 [ActionFeedback]（拷进私有目录，播放时自定义优先、坏了回落官方音）。
    //   这里的职责只有三件：**起选择器 / 还原 / 回显**。

    private val REQ_PICK_SOUND = 0x9E22
    private var sndLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var sndResult: String? = null
    @Volatile private var sndPendingKey: String = ""

    /**
     * 给音效槽位选一段本地音频。
     *
     * ★ 与 [pickImage] 同一套同步等待模型（JavaBridge 线程阻塞等 onActivityResult），
     *   不卡 UI 线程。返回 JSON：{ok, key, msg, cancelled?}
     * ⚠ 用 ACTION_GET_CONTENT 且 MIME 取 audio 类型 ⇒ **不需要任何存储权限**；
     *   选中的内容当刻就拷进 App 私有目录，之后不再依赖那个 URI 的读取授权。
     *   （注意：这行注释里不能出现 `斜杠加星号` 的连写 —— Kotlin 块注释是**可嵌套**的，
     *     那样写会把外层注释吃掉，编译直接报 Unclosed comment。）
     */
    @JavascriptInterface
    fun pickSound(key: String): String {
        val k = key.trim()
        if (k.isEmpty() || !ActionFeedback.SOUND_KEYS.contains(k)) {
            return JSONObject().apply {
                put("ok", false); put("msg", "不支持的音效槽位：$k")
            }.toString()
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        sndResult = null
        sndPendingKey = k
        sndLatch = latch
        ui.post {
            try {
                val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "audio/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                act.startActivityForResult(Intent.createChooser(pick, "选择音效文件"), REQ_PICK_SOUND)
            } catch (_: Throwable) {
                sndResult = JSONObject().apply {
                    put("ok", false); put("msg", "打不开文件选择器")
                }.toString()
                latch.countDown()
            }
        }
        val got = try {
            latch.await(120, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Throwable) { false }
        sndLatch = null
        val r = if (got) (sndResult ?: "") else ""
        sndResult = null
        sndPendingKey = ""
        return if (r.isEmpty()) {
            JSONObject().apply { put("ok", false); put("msg", "没拿到结果（超时）") }.toString()
        } else r
    }

    /** 把某槽位还原成官方音。 */
    @JavascriptInterface
    fun clearSound(key: String): String {
        val k = key.trim()
        val ok = k.isNotEmpty() && ActionFeedback.SOUND_KEYS.contains(k) &&
            ActionFeedback.clearCustomSound(act, k)
        nativeLog("自定义音效：还原 $k → ${if (ok) "官方音" else "失败"}")
        return JSONObject().apply { put("ok", ok); put("key", k) }.toString()
    }

    /** 全部槽位状态（前端回显）。★ 3.15.32：每槽位 {mode,custom,builtin,builtinName}。 */
    @JavascriptInterface
    fun soundList(): String = ActionFeedback.soundStateJson(act)

    /**
     * ★ 3.15.32：内置音效库清单 → JSON：[{"id":"ding","name":"叮"},...]
     * 前端面板一次拉取，之后本地渲染；点「试听」调 [previewSound]。
     */
    @JavascriptInterface
    fun soundLib(): String = ActionFeedback.builtinLibJson()

    /** ★ 3.15.32：给槽位选一个内置音（[id] 为空 = 取消内置，回落官方/自定义）。 */
    @JavascriptInterface
    fun pickBuiltin(key: String, id: String): String {
        val k = key.trim()
        if (k.isEmpty() || !ActionFeedback.SOUND_KEYS.contains(k)) {
            return JSONObject().apply {
                put("ok", false); put("msg", "不支持的音效槽位：$k")
            }.toString()
        }
        val i = id.trim()
        val ok = ActionFeedback.setBuiltin(act, k, i)
        nativeLog("内置音效：$k = ${if (i.isEmpty()) "（清除）" else i}")
        return JSONObject().apply {
            put("ok", ok); put("key", k); put("id", i)
            if (!ok) put("msg", "内置音效不存在：$i")
        }.toString()
    }

    /** ★ 3.15.32：试听某个内置音效（**无视音效总开关**，用户主动点的试听就该响）。 */
    @JavascriptInterface
    fun previewSound(id: String): String {
        val i = id.trim()
        if (i.isEmpty() || ActionFeedback.builtinById(i) == null) {
            return JSONObject().apply { put("ok", false); put("msg", "内置音效不存在") }.toString()
        }
        ActionFeedback.previewBuiltin(act, i)
        return JSONObject().apply { put("ok", true); put("id", i) }.toString()
    }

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
    fun ready(): String = "1"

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
            // ★★★ 3.15.35（用户 2026-10-10）：退出账户 = 不自动联网 → 主动断开小爱语音 MQTT 长连接。
            //   （BemfaMqtt.start 亦带登录门控；这里是"立即断"，不必等下一次 start 才生效。）
            try { com.qinl.car.pub.cloud.BemfaMqtt.stop() } catch (_: Throwable) {}
            AppLog.add("退出账户：已清除账号凭据 + 断开网络（蓝牙钥匙数据保持不动）")
            try { push("onBleState", bleState()) } catch (_: Throwable) {}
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

    /** 调整状态栏/导航栏明暗，让系统栏和网页主题一致 */
    @JavascriptInterface
    fun setBars(dark: String) {
        ui.post {
            try {
                val win = act.window
                val isDark = dark == "1"
                @Suppress("DEPRECATION")
                win.decorView.systemUiVisibility = if (isDark) 0 else
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                win.statusBarColor = if (isDark) 0xFF0E141C.toInt() else 0xFFE8EDF4.toInt()
                win.navigationBarColor = if (isDark) 0xFF0E141C.toInt() else 0xFFE8EDF4.toInt()
            } catch (_: Throwable) {}
        }
    }

    // ───────────────────────── 配置 ─────────────────────────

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
            // 巴法云私钥 UID（小爱语音链路，App 自己连 MQTT）：等同密钥，本机加密存
            put("bemfa", CredentialManager.get(CredentialManager.BEMFA_UID))
            put("mqtt_on", if (com.qinl.car.pub.cloud.BemfaMqtt.isConnected()) "1" else "0")
            // ★★★ 2026-10-11（用户规格）：**四步全绿才算"已登录"** —— 判据改用 loginFlow 写的
            //   LOGIN_READY（①登录 ②账户身份 ③VIN ④蓝牙钥匙），不再只看"有云会话"。
            put("cloud_on", if (CredentialManager.get(CredentialManager.LOGIN_READY) == "1") "1" else "0")
            // ★ 3.14.101（用户：「巴法云控制延迟好高」）：把**控车队列**的真实状态摆到界面上。
            //   以前队列排成什么样界面完全看不见 —— 用户只知道"慢"，不知道在等前面 5 条。
            put("queue_wait", CloudCmdQueue.waitingCount().toString())
            put("queue_busy", if (CloudCmdQueue.busy()) "1" else "0")
            // ★ 公版：日志接收地址（默认空 = 不上传）+ 最近一次上传结果
            // ★★★ 3.14.167：老钥匙手机号（uid11 首选来源）—— 云端不给 `shared_bt_phone` 时，用户可手填兜底。
            put("ble_phone", CredentialManager.get(CredentialManager.BLE_WATCH_PHONE))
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
            // ★★★ 3.14.189：本轮是否真的「换账号」（用户名变成了另一个）。
            //   下面 PIN 的写入据此判断"提交上来的是不是上一账号的旧值" —— 见那里的说明。
            var accountChanged = false
            // ★★★ 2026-09-29 本地化：host / port / key / master 四项不再保存（服务器已移除）
            if (o.has("bemfa")) CredentialManager.put(CredentialManager.BEMFA_UID, o.optString("bemfa").trim())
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
                        // ★ 3.14.159：账号是**手机号**，进日志前必须脱敏 —— 此前这里写的是明文
                        //   `$oldUser → $newUser`，换过账号的用户手机会随「上传日志」明文发到作者端。
                        //   AppLog.maskId() 就是干这个的（保留首尾、中间打星），别再直接拼。
                        AppLog.add("比亚迪账号变更（${AppLog.maskId(oldUser)} → ${AppLog.maskId(newUser)}）→ 已重置身份档记忆 + 清空车况缓存 + 作废本机蓝牙钥匙（登录后自动重建）")
                    } else {
                        AppLog.add("首次填写比亚迪账号 → 已重置身份档记忆 + 清空车况缓存（本机现有蓝牙钥匙保留）")
                    }
                }
                CredentialManager.put(CredentialManager.BYD_USERNAME, newUser)
            }
            if (o.has("byd_pass")) CredentialManager.put(CredentialManager.BYD_PASSWORD, o.optString("byd_pass").trim())
            // ★ 3.14.159：改过账号 / 密码 ⇒ 立刻解除登录熔断 —— 他很可能刚去官方 App 解锁或换了密码，
            //   应该马上给一次机会，不该让他再干等 30 分钟（见 noteLoginFailure 的说明）。
            if (o.has("byd_user") || o.has("byd_pass")) clearLoginBlock()
            // ★★★ 3.15.13（交接文档 §5「必须做的第一件事」）：**保存账号/密码后自动准备蓝牙直连**。
            //   为什么必须自动：不自动挖号 ⇒ **授权账户**的自动走近解锁照样 code=40
            //   （实机 19:38:37 那次就是；19:38:43 手动挖到 empowerMobile 后立刻 21E2 code=1）。
            //   「手动能通」≠「真能用」—— 用户装完 App 走近车机，必须自己就能连上。
            //   性质：成功只落日志、失败不打扰用户、每次保存都会重试（force=true 跳过节流）。
            if (o.has("byd_user") || o.has("byd_pass")) {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { BydLoginKeyFetch.autoPrepareThrottled(force = true) }
                    } catch (_: Throwable) {}
                    try { push("onBleState", bleState()) } catch (_: Throwable) {}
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
                    CredentialManager.put(CredentialManager.BYD_PIN, submittedPin)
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
                    AppLog.add("车辆 VIN 变更（${AppLog.maskId(oldVin)} → ${AppLog.maskId(newVin)}）→ 已清空上一辆车的车况缓存 + 作废旧蓝牙钥匙/车机 MAC（登录后自动下发）")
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
            check("bemfa", CredentialManager.BEMFA_UID)
            if (bad.isNotEmpty()) {
                AppLog.add("⚠ 加密存储回读不一致：" + bad.joinToString(","))
                return JSONObject().put("ok", false)
                    .put("msg", "资料没能写进本机加密存储（" +
                        (if (CredentialManager.initError != null) "系统密钥库异常" else "未知原因") +
                        "），已拒绝保存以免明文落盘。请重启手机后重试；仍不行就备份好配置后重装 App。").toString()
            }
            // ★ 凭据改了 → 旧会话必须作废（否则会用改之前的令牌，界面显示"能用"其实是假象）
            // ★★★ 3.14.178（用户：「改版之后巴法云 UID 填写后无法自动登录」）：
            //   **只在比亚迪凭据真的变了时才清会话**。以前这里是无条件执行 ——
            //   而 3.14.177 起「巴法云 UID」搬进了小爱卡片、由前端 cfBemfa 的 change
            //   单独带 `bemfa` 一个键调本函数，那次调用会把比亚迪云会话一并清掉 ⇒
            //   车况又要重新登录，用户看到的是"填完 UID 卡一下才恢复"。
            //   UID 与云会话毫无关系，不该互相牵连。
            val bydCredChanged = o.has("byd_user") || o.has("byd_pass") ||
                o.has("byd_pin") || o.has("byd_vin")
            if (bydCredChanged) { try { BydLocal.clearSession() } catch (_: Throwable) {} }
            // ★ 巴法云 UID 可能刚改 → 重连一次 MQTT（没填就自动停，零耗电）
            try { com.qinl.car.pub.cloud.BemfaMqtt.restart(act) } catch (_: Throwable) {}
            JSONObject().put("ok", true).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("msg", "保存失败：" + (t.message ?: "未知")).toString()
        }
    }

    // ───────────────────────── 凭据上传 / 自检 ─────────────────────────

    /**
     * ★★★ 2026-09-29 本地化重写：「保存并测试连接」。
     *
     *   旧版语义：把凭据上传到**服务器**，再让服务器登录比亚迪云自检。
     *   现在服务器整条砍掉了 —— 凭据只存在本机加密存储里，App 自己直连比亚迪云。
     *   所以这里要验的是：**本机这份账号/密码/VIN 能不能真的登录并读到车况**。
     *
     * 强制重登（[BydLocal.session]`forceRelogin=true`）是故意的：用户刚改完密码，
     * 不重登的话会命中旧会话，界面显示"能用"，但那其实是改密码之前的旧令牌。
     */
    @JavascriptInterface
    fun syncNow() {
        scope.launch {
            if (!BydLocal.isConfigured()) {
                push("onSync", JSONObject().put("ok", false)
                    .put("msg", "还没填比亚迪账号 / 密码").toString()); return@launch
            }
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    BydLocal.clearSession()
                    BydLocal.session(forceRelogin = true)
                    // ★ 3.14.78：登录是**用户主动**要数据，允许绕开唤醒节流（否则登录后
                    //   界面就停在这一次结果上，直到 5 分钟节流过期 —— 用户的「假数据」）。
                    //   同时把节流计时归零：刚登录完就该能立刻再刷。
                    BydLocal.resetAwakeThrottle()
                    BydLocal.brief(force = true)
                }
            }
            val out = JSONObject().put("uploaded", true)
            val brief = r.getOrNull()
            if (brief != null) {
                val plate = (brief["plate"] as? String)?.trim().orEmpty()
                val bat = brief["battery"]?.toString()?.trim().orEmpty()
                out.put("ok", true).put("msg", "本机凭据可用，已直连比亚迪云" +
                    (if (plate.isNotEmpty()) "（$plate）" else "") +
                    (if (bat.isNotEmpty()) "，当前电量 $bat" else "") + "，车况已读到")
                AppLog.add("凭据自检通过（本机直连比亚迪云）")
                // ★ 3.14.159：登录成功 ⇒ 解除登录熔断（说明锁已解 / 密码已对）
                if (loginBlockUntil > 0L) { loginBlockUntil = 0L; loginBlockReason = "" }
            } else {
                val m = bydFriendly(r.exceptionOrNull() ?: IllegalStateException("未知原因"))
                // ★ 3.14.159：自检失败若是登录类（code=1/14）→ 立刻开熔断，
                //   拦住后面「保存后自动刷车况 → 失败重试」那一串自动登录。
                noteLoginFailure((r.exceptionOrNull() as? BydException)?.code, m)
                out.put("ok", false).put("msg", "登录比亚迪云失败：" + m)
                AppLog.add("凭据自检失败：" + m)
            }
            push("onSync", out.toString())
            // ★★★ 2026-10-03 建 / 3.15.13 改：登录成功后**不再自动下发**蓝牙钥匙
            //   —— 那条「登录直下发 dk」链路已删（它给的 dk 车机一律回 2bd8 0x60 拒）。
            //   现在登录成功后自动作的是**只读备料**：见 [BydLoginKeyFetch] ——
            //   挖车主手机号 + 取云端蓝牙密码，走 legacy 直控（不碰 dk、不写云端）。
        }
    }

    /**
     * ★★★ 2026-10-11（用户规格）：「登录」= **四步全过才算数** ——
     *   ① 登录（账号/密码/控制密码）→ ② 账户身份（主/授权）→ ③ 车辆 VIN → ④ 蓝牙钥匙。
     *
     *   逐步 `push("onLoginStep", {index,name,ok,msg})`，界面据此把四步一条条点亮；
     *   全部跑完 `push("onLoginDone", {ok,msg})`。
     *   只有四步全绿才把 [CredentialManager.LOGIN_READY] 置 "1" —— 界面据此把按钮
     *   从「保存账户并测试」切成「退出登录」（见 config() 的 cloud_on）。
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
                AppLog.add("登录流程异常：" + (t.message ?: t.javaClass.simpleName))
                listOf<com.qinl.car.pub.byd.BydLoginKeyFetch.LoginStep>()
            }
            val allOk = steps.size == 4 && steps.all { it.ok }
            CredentialManager.put(CredentialManager.LOGIN_READY, if (allOk) "1" else "")
            // ★★★ 3.15.65（用户 2026-10-11）：「登录账户失败 → 自动上传日志」。
            //   ① 先把失败步骤落进 AppLog —— 登录流程只在界面逐步渲染，失败原因**不进日志**的话，
            //      上传上去也只有一条"上传"记录、看不到卡在哪一步（这是关键，不是顺手）。
            //   ② 再触发**失败分类**即时上传（group=login；3 分钟内同类只传一次，见 LogUploader）。
            if (!allOk) {
                val failed = steps.firstOrNull { !it.ok }
                AppLog.add(
                    "登录失败：" + (
                        if (failed != null) "第${failed.index}步「${failed.name}」→ ${failed.msg}"
                        else "未产生步骤（异常中断）"
                    )
                )
                try {
                    com.qinl.car.pub.LogUploader.autoUploadOnFailure("登录失败", "login")
                } catch (_: Throwable) {}
            }
            val msg = if (allOk) "登录完成，四步全部就绪" else "登录未完成：请按提示处理失败项"
            push("onLoginDone", JSONObject().put("ok", allOk).put("msg", msg).toString())
            // 兼容旧前端事件（沿用原「保存并测试」的回执名）
            push("onSync", JSONObject().put("ok", allOk).put("msg", msg).toString())
            try { push("onBleState", bleState()) } catch (_: Throwable) {}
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

    private fun doStatus(fresh: Boolean, force: Boolean = false) {
        // ★★★ 3.15.36（用户 2026-10-10）：「云端功能默认全部禁止…禁止 = 不参加任何耗电活动」。
        //   未配置比亚迪账号（默认态）时，云端车况这条线**整条不走**：不读盘、不切线程、不打网络、不写日志。
        //   直接回一条"未登录"给界面（界面显示占位即可）。
        //   ⚠ 这也是堵日志风暴：旧逻辑下未登录时每轮 brief→NotConfigured→catch 会写 3 条日志
        //     （含完整堆栈），纯耗电、还把日志窗口灌满（历史实测一天 355 次）。
        if (!BydLocal.isConfigured()) {
            push("onStatus", JSONObject().apply {
                put("ok", false)
                put("err", "未登录账户")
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
            pushCached(true)
            return
        }
        if (statusRunning) { pushCached(false); return }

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
            if (pushCached(true)) return
            push("onStatus", JSONObject().apply {
                put("ok", false)
                put("err", "云端暂时取不到数据：已暂停请求，${remain} 秒后自动重试（可能请求太频繁；具体原因见日志「[云] ❌」/「[云] ⚠」那几行）")
            }.toString())
            return
        }

        scope.launch {
            statusRunning = true
            lastFetchAt = System.currentTimeMillis()   // ★ 3.14.63：真抓取配额，供最小间隔闸判定
            val out = JSONObject()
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
                    emptyBackoffMs = 0L       // ★ 3.14.80：真拿到数据 → 「拿不到数据」退避归零
                    emptyBackoffUntil = 0L
                    lastBriefJson = brief.toString()
                    lastBriefAt = System.currentTimeMillis()
                    saveBrief(lastBriefJson)  // ★ 落盘：下次冷启动先顶上，界面不会一片 "--"
                    // ★★★ 3.15.29（用户 2026-10-10）：登记给控车前门控用 —— 只有**真刷新成功**
                    //   的车况才登记（冷启动 loadBrief() 读回的旧数据不登记，免得拿几小时前的
                    //   状态去判"要不要控车"）。判据见 CarStateGate。
                    try { com.qinl.car.pub.CarStateGate.record(lastBriefJson, lastBriefAt) } catch (_: Throwable) {}
                } else {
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
                val cached = pushCached(true)
                if (!cached) {
                    out.put("ok", false)
                    out.put("err", human)
                }
            } finally {
                statusRunning = false
            }
            if (out.length() > 0) push("onStatus", out.toString())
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
        AppLog.add("🔒 登录失败熔断：code=$code → ${ms / 60_000} 分钟内不再自动登录（$loginBlockReason）。" +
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
            AppLog.add("已重置登录熔断：下一次请求立即生效（你改了账号 / 密码，或已登录成功）")
        }
    }

    private val BACKOFF_STEP_MS = 30_000L
    private val BACKOFF_MAX_MS = 300_000L

    /** ★ 3.14.80：「拿不到数据」（空壳/无载荷）的退避起点。比 224 的 30s 温和一档 —— 见 [emptyBackoffUntil]。 */
    private val EMPTY_BACKOFF_STEP_MS = 60_000L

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
    private fun cloudMsgOf(e: BydException): String {
        val m = e.message ?: return ""
        val i = m.indexOf("message=")
        return if (i < 0) "" else m.substring(i + "message=".length).trim()
    }

    /** 比亚迪云的错误 → 中文人话（用户：给用户看的不要明文技术天书） */
    private fun bydFriendly(e: Throwable): String = when (e) {
        is BydLocal.NotConfigured -> e.message ?: "还没填比亚迪账号 / 车辆 VIN"
        is BydException -> when (e.code) {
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
            // ★★★ 2026-10-02：控车轮询到**终态失败**（controlState=2 / res∉{1,2}）——
            //   车端明确拒绝执行，云端 message 里通常带原因；重试没有意义。
            //   （原来的 "0" 分支已废弃：`/control/` 触发端点回空载荷是**受理**的正常语义，
            //     不是失败 —— 3.14.92 把它当失败属于误判，会把能用的云端解锁报成"未确认"。）
            "ctrl_failed" -> "车端拒绝执行：" +
                (e.message?.substringAfter("：", "")?.trim()?.takeIf { it.isNotEmpty() } ?: "未说明原因")
            // ★★★ 3.14.190：`code=3` 是**云端对「远程控制密码」的真实判定**（原文「密码错误，您今天还有N次机会」）。
            //   ⚠ 每个比亚迪账号的远程控制密码是**各自独立**的。实测同一台机同一天：
            //     账号 HASH_A 的 PIN 送验 ⇒ code=0 全链路通；账号 HASH_B 用 PIN_B ⇒ code=3。
            //     所以换了账号必须换成**那个账号**的密码，照抄上一个账号的必然撞 3。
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
            else -> "比亚迪云返回 code=${e.code}：${e.message ?: "未说明原因"}"
        }
        else -> FriendlyError.fromException(e)
    }

    /** 最近一次车况（brief 的 JSON 原文）；没有就是空串 */
    @Volatile
    private var lastBriefJson: String = ""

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
        catch (_: Throwable) {}
    }

    private fun loadBrief(): String {
        return try { briefPrefs().getString("last_brief", "") ?: "" } catch (_: Throwable) { "" }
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
        try { com.qinl.car.pub.CarStateGate.clear() } catch (_: Throwable) {}
        lastFetchAt = 0L
        lastStatusError = ""
        statusBackoffMs = 0L
        statusBackoffUntil = 0L
        try {
            briefPrefs().edit().remove("last_brief").remove("last_brief_at").apply()
        } catch (_: Throwable) {}
        try { OccupancyCache.clear() } catch (_: Throwable) {}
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
        } catch (_: Throwable) {}
    }

    /**
     * 空壳判定：电量 0 + 里程 0 + 不在线 ⇒ 这不是"车没电没跑过"，
     * 是**云端压根没给数**（触发后车机没上报，回的是 114 字段全 0 的壳）。
     * 判据故意取得很粗：真车不可能同时满足这三条。
     */
    private fun isEmptyShell(b: JSONObject): Boolean {
        val mileage = b.optDouble("mileage", 0.0)
        val battery = b.optDouble("battery", 0.0)
        val online = b.optBoolean("online", false)
        return mileage <= 0.0 && battery <= 0.0 && !online
    }

    /** 从缓存的车况里取一个布尔字段；取不到返回 null（不猜） */
    private fun briefBool(key: String): Boolean? {
        if (lastBriefJson.isBlank()) return null
        return try {
            val o = JSONObject(lastBriefJson)
            if (o.isNull(key)) null else o.optBoolean(key)
        } catch (_: Throwable) { null }
    }

    /**
     * ★★★ 3.14.37 问题1 修复：把空调面板的真实值合并进车况 brief。
     *
     * 用户报的三项里，有两项的根因是「**数据源选错了**」：
     *   · 座舱温度 —— brief.in_car_temp 取自 realtime，而车端对 realtime 不推空调字段
     *                 → 恒 null → 界面永远「未上报」；真实值在 /ac/panel 的 temp_in_car。
     *   · 空调风量 —— brief 里压根没有风量字段 → 界面只能拿"本机最近一次下发值"冒充；
     *                 真实值在 firstWind。
     * 这里一次性补齐。拿不到就保持原样，**绝不写假数据**。
     *
     * 字段名做多候选容错：8789 调试台可能回比亚迪原始名（firstWind / temp_in_car），
     * 也可能回归一化名（first_wind / tempInCar），两种都试。
     */
    private fun mergeAcPanel(brief: JSONObject, panel: JSONObject?) {
        if (panel == null || panel.length() == 0) return

        // ① 座舱温度：只在 brief 没有有效值时才覆盖（≤ -100 视作哨兵 null）
        val cur = brief.opt("in_car_temp")
        val curOk = cur is Number && cur.toDouble() > -100
        if (!curOk) {
            pickNum(panel, "temp_in_car", "tempInCar", "in_car_temp", "inCarTemp")?.let {
                brief.put("in_car_temp", it)
                brief.put("in_car_temp_src", "hvac")   // 界面据此标注来源，不冒充车机回读
            }
        }

        // ② 空调风量（1~7 档）—— brief 原本没有这个字段，直接补真实值
        pickNum(panel, "firstWind", "first_wind", "windPosition", "wind_position")?.let {
            brief.put("ac_wind", it)
        }

        // ③ 空调开关：brief.air_on 为 null 时才用面板的 ac_switch 补
        val airOn = brief.opt("air_on")
        if (airOn == null || airOn == JSONObject.NULL) {
            pickNum(panel, "ac_switch", "acSwitch")?.let { brief.put("air_on", it != 0.0) }
        }

        // ④ 设定温度：brief 没值时用面板的精确摄氏度（main_setting_temp_new 优先）
        val setT = brief.opt("ac_set_temp")
        if (setT == null || setT == JSONObject.NULL) {
            pickNum(panel, "main_setting_temp_new", "mainSettingTempNew",
                "main_setting_temp", "mainSettingTemp")?.let { brief.put("ac_set_temp", it) }
        }

        // ⑤ 车外温度（界面 acLive 已有槽位，此前同样因 realtime 不推而恒空）
        val outT = brief.opt("out_car_temp")
        if (outT == null || outT == JSONObject.NULL) {
            pickNum(panel, "temp_out_car", "tempOutCar", "out_car_temp", "outCarTemp")?.let {
                brief.put("out_car_temp", it)
            }
        }
    }

    /** 按候选键名取第一个有效数字；都没取到返回 null（不做任何兜底猜测） */
    private fun pickNum(o: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (!o.has(k)) continue
            val d = when (val v = o.opt(k)) {
                is Number -> v.toDouble()
                is String -> v.toDoubleOrNull()
                else -> null
            }
            if (d != null && !d.isNaN()) return d
        }
        return null
    }

    // ═══════════ 3.14.39：空调/座舱字段的 8787 异步兜底 ═══════════

    /** 8787 brief 缓存（只用它，绝不在车况链路里等网络） */
    @Volatile private var acFallback: JSONObject? = null
    @Volatile private var acFallbackAt = 0L
    @Volatile private var acFetching = false

    /** 缓存 TTL：5 分钟。比车况缓存(120s)长，避免每轮刷新都去打 8787 的重接口。 */
    private val AC_FALLBACK_TTL = 5 * 60 * 1000L

    /**
     * ★★★ 3.14.39：把 8787（byd_service）非 full `/status` 的真实空调/座舱值补进车况 brief。
     *
     * ── 为什么要这一路 ──
     *   · 8788 的 brief 里 `air_on`/`in_car_temp`/`ac_set_temp` **恒 null、`ac_wind` 无此键** ——
     *     因为 `car_hub.car_status()` 取的是 realtime，而**车端对 realtime 不推空调字段**；
     *   · `/ac/panel` 走 8789（car_test.py 网页调试台）—— **不在部署包里**，多数机器上不存在；
     *   · 8787 的非 full `/status` 内部调了 `do_hvac()`，是**不需要改服务器**就能拿到的稳定源。
     *
     * ── 为什么必须异步 ──
     *   8787 非 full `/status` 会跑一遍 `do_status()`（最长 20 秒 realtime 轮询）+ `do_hvac()`。
     *   串在 `doStatus` 里等它 = 每次刷新车况都可能多卡 20 秒。
     *   ⇒ 本轮只用**已有缓存**；缓存过期就在后台拉一次，**下一轮刷新自动生效**。
     *   第一轮界面可能还是空，第二轮（约 20 秒后）就有值了 —— 比一直空着好，也不拖慢刷新。
     */
    private fun applyAcFallback(brief: JSONObject) {
        val needWind = pickNum(brief, "ac_wind") == null
        val needTemp = pickNum(brief, "in_car_temp") == null
        val needOut = pickNum(brief, "out_car_temp") == null
        val needSet = pickNum(brief, "ac_set_temp") == null
        val needAir = brief.opt("air_on") == null || brief.opt("air_on") == JSONObject.NULL
        if (!needWind && !needTemp && !needOut && !needSet && !needAir) return

        val cache = acFallback
        if (cache != null && cache.length() > 0 &&
            System.currentTimeMillis() - acFallbackAt < AC_FALLBACK_TTL
        ) {
            mergeFrom8787(brief, cache)
            brief.put("ac_src", "8787")
            return
        }
        // 缓存没有/已过期 → 后台拉一次；本次不补（绝不阻塞）
        // ★ 本地化：原来是 8787 的 hvacLegacy()，现在同源 —— 直接问 BydLocal 再取一次空调。
        if (!acFetching) {
            acFetching = true
            scope.launch {
                try {
                    val m = withContext(Dispatchers.IO) { runCatching { BydLocal.hvacBrief() }.getOrNull() }
                    val b = JSONObject()
                    m?.forEach { (k, v) -> if (v != null) b.put(k, v) }
                    if (b.length() > 0) {
                        acFallback = b
                        acFallbackAt = System.currentTimeMillis()
                        nativeLog("空调兜底：已取到 " + b.length() + " 个字段（下轮车况生效）")
                    } else {
                        // 失败也更新时间戳，避免每轮都重试（退避效果 = TTL）
                        acFallbackAt = System.currentTimeMillis()
                    }
                } catch (_: Throwable) {
                } finally {
                    acFetching = false
                }
            }
        }
    }

    /**
     * 把 8787 brief 并进车况 brief。
     *
     * ⚠ **字段名与 `/ac/panel`(8789) 不同，别混用**：
     *   /ac/panel(8789) → temp_in_car / firstWind / ac_switch / main_setting_temp_new
     *   8787 brief      → temp_in_car+in_car_temp / **ac_wind** / air_on(布尔) / ac_set_temp
     * 之前只按 8789 的键名去取，即便拿到 8787 的表也匹配不上 —— 这是"接了却还是没值"的隐藏原因。
     */
    private fun mergeFrom8787(brief: JSONObject, b: JSONObject) {
        if (b.length() == 0) return

        fun hasNum(o: JSONObject, k: String): Boolean {
            val v = o.opt(k)
            return v is Number && !v.toDouble().isNaN() && v.toDouble() > -100
        }

        if (!hasNum(brief, "in_car_temp")) {
            pickNum(b, "in_car_temp", "temp_in_car")?.let {
                if (it > -100) {
                    brief.put("in_car_temp", it)
                    brief.put("in_car_temp_src", "8787")
                }
            }
        }
        if (!hasNum(brief, "out_car_temp")) {
            pickNum(b, "out_car_temp", "temp_out_car")?.let { if (it > -100) brief.put("out_car_temp", it) }
        }
        if (pickNum(brief, "ac_wind") == null) {
            pickNum(b, "ac_wind", "firstWind", "wind_position")?.let { brief.put("ac_wind", it) }
        }
        if (brief.opt("air_on") == null || brief.opt("air_on") == JSONObject.NULL) {
            when (val a = b.opt("air_on")) {
                is Boolean -> brief.put("air_on", a)
                is Number -> brief.put("air_on", a.toDouble() != 0.0)
                else -> {}
            }
        }
        if (!hasNum(brief, "ac_set_temp")) {
            pickNum(b, "ac_set_temp", "main_setting_temp_new")?.let { if (it > -100) brief.put("ac_set_temp", it) }
        }
    }

    /**
     * 探活 —— 本地化后探的是**比亚迪云直连**，不再是自家服务器端口。
     *
     * 分两级给结论，界面上就能分清「没填配置」和「填了但连不上」：
     *   · 没配齐 → 直接说缺什么（不联网）
     *   · 配齐了 → 真登录一次（有会话就复用）并读车况，成功才算通
     */
    @JavascriptInterface
    fun health() {
        scope.launch {
            val out = JSONObject()
            if (!BydLocal.isConfigured()) {
                val miss = ArrayList<String>()
                if (CredentialManager.get(CredentialManager.BYD_USERNAME).isBlank()) miss.add("账号")
                if (CredentialManager.get(CredentialManager.BYD_PASSWORD).isBlank()) miss.add("密码")
                // ★ 3.14.72：VIN 不再手填（登录后云端自动下发），失败清单里不再列它
                out.put("ok", false)
                    .put("msg", "还差：" + miss.joinToString("、") + " —— 填好后 App 直连比亚迪云，不需要服务器")
            } else {
                val r = withContext(Dispatchers.IO) {
                    runCatching { BydLocal.session(); BydLocal.brief(force = true) }
                }
                if (r.isSuccess) {
                    val b = r.getOrNull()
                    val bat = b?.get("battery")?.toString()?.trim().orEmpty()
                    out.put("ok", true).put("msg", "比亚迪云直连正常" +
                        (if (bat.isNotEmpty()) "（电量 $bat）" else ""))
                } else {
                    out.put("ok", false).put("msg", bydFriendly(r.exceptionOrNull() ?: IllegalStateException("未知原因")))
                }
            }
            push("onHealth", out.toString())
            nativeLog("探活 " + (if (out.optBoolean("ok")) "成功" else "失败") + "：" + out.optString("msg"))
        }
    }

    /**
     * 车辆能耗（电耗 / 油耗）→ 前端 `window.Q.onEnergy`。
     *
     * ★ 3.15.17（#226「充电记录 / 加油记录」）：数据源见 [BydLocal.energy]
     *   （`/vehicleInfo/vehicle/getEnergyConsumption`）。
     *
     * ★★★ 3.15.19（#226，用户 2026-10-10：「…这个近7天趋势。报错的。」）：
     *   **该端点实测回 HTTP 404（路径不存在）** —— 官方 dex 里 `/vehicleInfo/vehicle/` 下也没有能耗路径。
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

    /**
     * 读出本机运行日志（给设置页「读取 / 复制」用）。
     *
     * ★ 本地化：日志落在 App 私有目录；默认**完全不出手机**，
     *   只有用户在设置页点「上传日志」时才发出去一次（见 [logUploadNow]）。
     */
    @JavascriptInterface
    fun logs(maxLines: String): String = try {
        com.qinl.car.pub.LogUploader.flushAsync()      // 先把内存缓冲里的写下去，保证读到最新
        com.qinl.car.pub.LogUploader.readRecent(maxLines.trim().toIntOrNull() ?: 400)
    } catch (_: Throwable) {
        ""
    }

    /**
     * ★ 3.14.158（用户：「运行日志加清空按钮」）：清空本机运行日志。
     *   内存 + 落盘文件 + 待上传队列一起清 —— 见 [com.qinl.car.pub.LogUploader.clearLocal]。
     *   ⚠ 只清**本机**；已经上传到作者端的历史日志不受影响。
     */
    @JavascriptInterface
    fun clearLogs() {
        try { com.qinl.car.pub.LogUploader.clearLocal() } catch (_: Throwable) {}
        // 清完再记一条：用户再点「读取」能看到"确实清过"的痕迹，
        // 否则一片空白时分不清是"清成功了"还是"根本没产生过日志"。
        nativeLog("运行日志：已清空本机日志（内存 + 落盘文件 + 待上传队列）")
    }

    /**
     * ★ 公版：设置页「上传日志」按钮 —— **用户手动**触发一次上传（全 App 唯一的网络出口）。
     *   上传结果会在设置页那行小字里显示（成功 / 失败原因 / 未填地址）。
     */
    @JavascriptInterface
    fun logUploadNow() {
        try { com.qinl.car.pub.LogUploader.uploadNow() } catch (_: Throwable) {}
    }

    // ★ 2026-10-09 废弃清理：原「双闪测试」桥方法 `hazBle()`（3.15.0 临时物）已删除。
    //   结论留档：双闪状态全链路不可得 —— 云端 hazardLightStatus 恒为 0，
    //   蓝牙 3d00 帧开双闪前后逐字节相同（原本就是"开双闪前后各抓一帧 diff"这条测试的结论）。

    /**
     * ★★ 一键诊断：把「为什么车况取不到」的**真实链路数据**摊开给用户看。
     *
     * 本地化之后服务器没了，再也没有地方能翻日志 —— 界面上只显示"获取失败"四个字时，
     * 根本分不清是没填 VIN、登录被拒、车机没上报，还是字段归一化对不上。
     * 这个方法把五步（配置 / 登录 / 实时车况 / 空调 / 归一化）的真实返回拼成文本，
     * 推给界面显示，用户点「复制」发出来，一眼就能定位。
     *
     * ⚠ 死命令三：账号/密码/PIN **不打明文**，只报"填了没 + 几位"。
     */
    @JavascriptInterface
    fun diag() {
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { BydLocal.diag(pollTimes = 3) }
                    .getOrElse { "诊断本身跑挂了：" + (it.message ?: it.javaClass.simpleName) }
            }
            // ★ 2026-09-30：把「界面刷新为什么失败」顶在最前面 ——
            //   诊断自己走的是另一条调用路径，可能一路顺利，而界面那条挂了。
            //   不把界面侧的失败原因放进来，就会出现"诊断全绿、界面报错"的罗生门。
            val head = if (lastStatusError.isNotBlank())
                "⚠ 界面上最近一次车况刷新：$lastStatusError\n" +
                "（下面的诊断是另一条调用路径，它成功不代表界面那条也成功）\n\n"
            else "✅ 界面上最近一次车况刷新：没有失败记录\n\n"
            val full = head + text
            AppLog.add("诊断：\n" + full)
            push("onDiag", JSONObject().put("text", full).toString())
        }
    }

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
        } catch (_: Throwable) {}

        // ★ 2026-09-29（用户：「添加空调预约记录」）：
        //   每次下发「预约开启」都记一条台账，界面可翻、可撤销、可删除。
        //   ⚠ 只记**真的有预约时刻**的那次（bookingTime>0）；"立即开启"不进台账。
        if (action == "booking_air") {
            val at = args["bookingTime"]?.trim()?.toLongOrNull() ?: 0L
            if (at > 0L) {
                AcBookingStore.add(act, AcBookingStore.Item(
                    id = AcBookingStore.nextId(act),
                    createdAt = System.currentTimeMillis(),
                    runAtSec = at,
                    temp = args["temp"] ?: "",
                    wind = args["wind"] ?: "",
                    minutes = args["min"] ?: "",
                    status = AcBookingStore.PENDING,
                    via = "云端",
                ))
                push("onAcBook", AcBookingStore.toJsonArray(act))
                nativeLog("空调预约已记录：${fmtClock(at)} · ${args["temp"] ?: "-"}℃ · ${args["min"] ?: "-"} 分")
            }
        }

        val tStart = System.currentTimeMillis()
        // ★ 3.14.193：省电休眠中 → 用户手动控车，先把扫描/探针叫回来。
        //   休眠前提是"人已远离 + 已锁车 + 已静止"，但用户既然在操作，就说明他要用车；
        //   不唤醒的话，本次之后的后台靠近/离开判定会一直停着。只是唤醒，不改变本次控车链路。
        try { com.qinl.car.pub.BleScanService.requestWake("手动控车：" + action) } catch (_: Throwable) {}
        scope.launch {
            // ★★★ 3.15.29（用户 2026-10-10）——**控车前车况门控**（三条判据，见 CarStateGate）：
            //   ① 车辆**行驶中**（speed>0；3.15.42 起上电不算）→ 一律拒绝任何远程控制；
            //      ②/③ 解锁/上锁目标状态已达成 → 跳过；
            //   判不出（缓存过期/没有）→ 默认执行。**放在最前面** ⇒ 蓝牙与云端两条链路**都**受它管。
            when (val g = try { com.qinl.car.pub.CarStateGate.gate(action) } catch (_: Throwable) { null }) {
                is com.qinl.car.pub.CarStateGate.Decision.Block -> {
                    nativeLog("控车 $action → 已阻止：${g.why}")
                    push("onCmd", JSONObject().apply {
                        put("action", action); put("ok", false); put("detail", g.why)
                    }.toString())
                    return@launch
                }
                is com.qinl.car.pub.CarStateGate.Decision.Done -> {
                    nativeLog("控车 $action → 跳过：${g.why}")
                    push("onCmd", JSONObject().apply {
                        put("action", action); put("ok", true); put("note", g.why)
                    }.toString())
                    return@launch
                }
                else -> {}
            }
            // ★★★ 3.14.38（用户：「主界面的所有功能优先蓝牙控制你也没有做的啊」
            //             「蓝牙不需要云端那么久的延时，不牵扯风控」）：
            //   本段相对 3.14.7 的三处改动 ——
            //
            //   ① **所有车控动作**都先试蓝牙。原来只有 5 个码走蓝牙，闪灯/关窗/启动/熄火/空调
            //      一律 `else -> null` 直接落到云端。现在码值统一从**官方 so** 取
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
            //      不再是单发一个 0x07。用户问「为什么我的只是上锁」就是这里。见 BleLinkage。
            //
            //   ⚠ ★ 3.15.69 更正：关尾箱**云端有 CLOSETRUNK**（见 BydCar.CMDS 注释），
            //     不再"只能蓝牙"——蓝牙失败照常回落云端。
            val bleCode: Int? = when (action) {
                "unlock" -> BLE_CMD_UNLOCK                    // 0x05 已真机标定
                "lock" -> BLE_CMD_LOCK                        // 0x07 已真机标定
                "trunk_open" -> BLE_CMD_TRUNK_OPEN            // 0x1a 已真机标定
                "trunk_close" -> BLE_CMD_TRUNK_CLOSE          // 0x18 已真机标定
                "find" -> BLE_CMD_LOCATE                      // 0x0a 闪灯鸣笛=寻车
                // ↓ 3.14.38 新增：车控码取自官方 so；取不到则 null，自动回落云端
                "flash" -> nativeCode("FLASH_LIGHT")          // 只闪灯（so 有，协议导出表里没有）
                "windows" -> nativeCode("RISE_AUTO_WINDOW")   // 关车窗
                "start" -> nativeCode("START_ENGINE")         // 启动
                "off" -> nativeCode("STALL_VEHICLE")          // 熄火
                // ★★★ 2026-10-11（用户：「空调控制 开启空调和关闭空调都需要蓝牙能控制。
                //   现在只能是云端，显示的蓝牙标志，但是它蓝牙控不了」）：
                //   **空调改回蓝牙优先** —— 码值取自官方 so（getCtrlTurnOnAC / getCtrlTurnOffAC，
                //   见 BydNativeBtBridge.getCommandCodes 的 TURN_ON_AC / TURN_OFF_AC）。
                //   so 是比亚迪自己的实现，返回值就是车端认的码，且已并入车控码白名单
                //   （BydBleSignClient.isSupportedCtrlCode = 标定5码 ∪ so 码）。
                //
                //   ⚠ 参数限制（如实告知，不再作阻断理由）：BLE 控制帧 DATA = e5 ‖ cmd ‖
                //     counter(BE16) ‖ ff×8，只有**一个指令字节**，放不下 temp / min / wind。
                //     ⇒ 蓝牙开空调按**车机上次设定**开；精切的温度 / 时长只在云端链路生效。
                //     蓝牙失败仍回落云端（bleFallback = action != "trunk_close"），参数完整。
                "ac_on" -> nativeCode("TURN_ON_AC")
                "ac_off" -> nativeCode("TURN_OFF_AC")
                else -> null
            }
            // ★★★ 3.15.69：官方云端确有 CLOSETRUNK（官方 RemoteCommand 枚举 + autokey 互证）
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
            val bleLive = com.qinl.car.pub.BleScanService.isRunning &&
                (com.qinl.car.pub.BleScanService.lastFound ||
                    com.qinl.car.pub.BleScanService.handshakeVerified)
            val bleTryable = mac.isNotEmpty() && keyOk && bleLive &&
                (bleCode != null || action == "lock")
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
                        // ── 蓝牙锁车 = 上锁链：开关开 = 关空调 → 熄火 → 关车窗 → 锁车；关 = 只锁车 ──
                        // ★ 3.14.150：文案 / 台账标签随「锁车联动」开关走（关掉时不能再叫"联动"）。
                        val chainOn = CredentialManager.lockChainEnabled()
                        val viaLabel = if (chainOn) "蓝牙联动" else "蓝牙锁车"
                        val oc = com.qinl.car.pub.bluetooth.BleLinkage.runLockChain(act, mac) { m ->
                            nativeLog("锁车：" + m)
                        }
                        if (oc.keyOk) {
                            push("onCmd", JSONObject().apply {
                                put("action", action)
                                put("ok", true)
                                put("note", if (chainOn) "蓝牙联动完成" else "蓝牙已锁车")
                                put("detail", oc.detail)
                            }.toString())
                            nativeLog("控车 lock → $viaLabel 成功（${oc.okCount}/${oc.total}）：${oc.detail}")
                            ActionFeedback.report(act, action, true, viaLabel, oc.detail)
                            // ★ 2026-09-29：控制日志（用户要求）—— 蓝牙通道也要进台账
                            CmdLogStore.add(act, CmdLogStore.Item(
                                ts = System.currentTimeMillis(), action = action,
                                cn = ActionFeedback.cn(action), via = viaLabel, ok = true,
                                detail = oc.detail, costMs = System.currentTimeMillis() - tStart,
                                trigger = "手动", rssi = logRssi(),
                                phone = CmdLogStore.phoneState(act)))
                            return@launch
                        }
                        bleFailReason = oc.detail
                        nativeLog("控车 lock → $viaLabel 未锁上（${oc.detail}），自动转远程")
                    } else {
                        val ble = BydBleSignClient.getInstance(act).executeSignedCommand(mac, bleCode!!)
                        val bleOk = ble.isSuccess && ble.getOrNull()?.isNotBlank() == true
                        if (bleOk) {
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
                            CmdLogStore.add(act, CmdLogStore.Item(
                                ts = System.currentTimeMillis(), action = action,
                                cn = ActionFeedback.cn(action), via = "蓝牙直控", ok = true,
                                detail = ble.getOrNull() ?: "", costMs = System.currentTimeMillis() - tStart,
                                trigger = "手动", rssi = logRssi(),
                                phone = CmdLogStore.phoneState(act)))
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
                            val cn = ActionFeedback.cn(action)
                            if (action == "off") {
                                val note = "车机未回执（车已熄火时不回执，视为已熄火）"
                                nativeLog("控车 off → $note（不再转云端兜底）")
                                push("onCmd", JSONObject().apply {
                                    put("action", action); put("ok", true); put("note", note)
                                    put("detail", note)
                                }.toString())
                                ActionFeedback.report(act, action, true, "蓝牙直控", note)
                                CmdLogStore.add(act, CmdLogStore.Item(
                                    ts = System.currentTimeMillis(), action = action, cn = cn,
                                    via = "蓝牙直控·未回执", ok = true, detail = note,
                                    costMs = System.currentTimeMillis() - tStart,
                                    trigger = "手动", rssi = logRssi(),
                                    phone = CmdLogStore.phoneState(act)))
                            } else {
                                val detail = "蓝牙指令已发出、车机未回执 —— 远程启动要求车辆处于「已锁车、已熄火」状态；" +
                                    "车机在其它状态下不回执（不是蓝牙坏了）。请确认车辆状态，必要时先锁车再启动。"
                                nativeLog("控车 start → 车机未回执（幂等静默，不再转云端兜底）")
                                push("onCmd", JSONObject().apply {
                                    put("action", action); put("ok", false); put("uncertain", true)
                                    put("detail", detail)
                                }.toString())
                                ActionFeedback.report(act, action, false, "蓝牙直控·未回执", "")
                                CmdLogStore.add(act, CmdLogStore.Item(
                                    ts = System.currentTimeMillis(), action = action, cn = cn,
                                    via = "蓝牙直控·未回执", ok = false,
                                    // ★ 3.15.19（#230）：同「启动未回执」—— 界面已是中性黄字
                                    //   （put("uncertain", true)），台账以前却记「失败」，两处打架。
                                    //   现在台账同步记「未确认」，口径一致。
                                    uncertain = true,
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
                    // ★ 3.14.14：云端通道的结果同样通知 + 音效（音效已换成比亚迪官方原声）
                    ActionFeedback.report(act, action, good, bleTag,
                        if (good) note.ifBlank { detail } else why)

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
                        //   比亚迪云端不下发执行终态是**链路的客观现状**（官方 pybyd 同样拿不到），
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
                        } catch (_: Throwable) {}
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
                //   只勾「锁车」时 CloudLockChain.chain() 只返回一条 lock（单上锁），
                //   再报"联动完成"就是假消息，通知/台账都会误导用户。
                //   ⚠ 3.14.177 起不再叫"四联动"：步骤是**多选**的，可能只有一两步。
                //     文案统一成"联动 / 锁车"两态，与蓝牙侧 BleScanService 的
                //     "蓝牙联动 / 蓝牙锁车" 保持同一个口径。
                val chainOn = CredentialManager.lockChainEnabled()
                val viaLabel = if (chainOn) "云端联动" else "云端锁车"
                val oc = com.qinl.car.pub.CloudLockChain.run { m -> nativeLog("锁车联动：" + m) }
                val good = oc.keyOk
                push("onCmd", JSONObject().apply {
                    put("action", "lock")
                    put("ok", good)
                    put("confirmed", good)
                    put("note", when {
                        good && chainOn -> "云端联动完成"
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
                nativeLog("控车 lock → $viaLabel（${oc.okCount}/${oc.total}）：${oc.detail}")
            } else if (action == "windows" && briefBool("engine_on") == true) {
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

    /** 空调预约台账（含"到点自动标已执行"的清扫） */
    @JavascriptInterface
    fun acBookList(): String = AcBookingStore.toJsonArray(act)

    /**
     * 撤销一条空调预约。
     *
     * ⚠ 说清楚能力边界：云端**真撤销**要 `getBookingList` 拿 bookingId 再
     *   remoteMode=3 下发，那条链路得等本 App 直连比亚迪云（BydCar）接上才有。
     *   在那之前，撤销 = 标记已撤销 + **立刻下发一次关空调**（预约若已到点启动就能关掉），
     *   界面文案如实写，不假装"已从云端删除"。
     */
    @JavascriptInterface
    fun acBookCancel(id: Long) {
        AcBookingStore.setStatus(act, id, AcBookingStore.CANCELLED)
        nativeLog("空调预约 #$id 已撤销（并下发关空调）")
        CloudCmdQueue.submit("ac_off", emptyMap(), object : CloudCmdQueue.Callback {
            override fun onQueued(i: Int, ahead: Int) {}
            override fun onRunning(i: Int) {}
            override fun onDone(i: Int, ok: Boolean, note: String, detail: String, cancelled: Boolean, costMs: Long) {
                val good = ok && !cancelled
                ActionFeedback.report(act, "ac_off", good, "云端", if (good) "预约已撤销" else detail)
                CmdLogStore.add(act, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = "ac_off",
                    cn = "撤销空调预约", via = "云端", ok = good,
                    detail = if (good) "撤销预约 #$id 后关空调" else detail, costMs = costMs,
                    trigger = "手动", rssi = logRssi(),
                    phone = CmdLogStore.phoneState(act)))
                push("onAcBook", AcBookingStore.toJsonArray(act))
            }
        })
        push("onAcBook", AcBookingStore.toJsonArray(act))
    }

    /** 只删本地记录，不下发任何指令 */
    @JavascriptInterface
    fun acBookDelete(id: Long) {
        AcBookingStore.remove(act, id)
        nativeLog("空调预约记录 #$id 已删除（未下发指令）")
        push("onAcBook", AcBookingStore.toJsonArray(act))
    }

    // ───────────────────────── 蓝牙 ─────────────────────────

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.14.164 手动选择车机
    //   （用户 2026-10-07：「能不能出一个手动选择蓝牙？新老用户都不自动绑定。手动选择。
    //     好多用户反馈。选错车了。」）
    //
    //   旧行为：autoLearn 扫到「信号最强的疑似 BYD 车机」→ 握手通过就**自动写死** MAC。
    //           附近常有别的 BYD 车（广播 UUID 通用、名字也叫 BYD BLE3）⇒ 先扫到谁就绑谁
    //           ⇒ 用户报「选错车了」「连不到蓝牙」。
    //   新行为：扫描列出附近**所有** BYD 车机（界面按信号排序），**由用户点选**要绑哪台。
    //           已绑定的老用户**保留原 MAC 不动** —— 这次改动只做加法，不制造"永不可用"。
    // ══════════════════════════════════════════════════════════════════

    /** 点「扫描附近车机」：清空发现表并确保扫描在跑（界面随后轮询 [bleCars]）。 */
    @JavascriptInterface
    fun bleDiscover() {
        com.qinl.car.pub.BleScanService.startCarDiscovery(act)
        nativeLog("开始扫描附近车机…")
    }

    /** 取「附近车机」列表 JSON（界面每 1.5 秒轮询一次，直到用户选定或超时）。 */
    @JavascriptInterface
    fun bleCars(): String = com.qinl.car.pub.BleScanService.carDiscoveryJson()

    /**
     * 用户点选了某台车机 → **绑定它，并在后台核验"是不是本车"**（★ 3.14.169）。
     *
     * 用户 2026-10-07：「点重新连接的时候，让用户再选一次呀。**并且 mac 地址要和用户的车辆一样**。」
     * ⇒ 手动选择保留（点圆环即扫描），但**选了不等于绑上** —— 必须过"钥匙 ↔ 车机握手"这道核验。
     *
     * ⚠ 核验为什么必须异步：`verifyVehicleHandshake` 要建 GATT 连接 + 走完整握手（几秒）。
     *   在 `@JavascriptInterface` 里同步 `runBlocking` 会**卡死 WebView 的 JS 线程**
     *   ⇒ 整个界面转不动。所以采用「**先绑（用户立刻可用）+ 后台线程核验 + 不是本车就自动撤销**」：
     *   结果通过 `onCarBindResult` 推回界面。
     */
    @JavascriptInterface
    fun bleBind(mac: String, name: String) {
        val m = CredentialManager.normMac(mac)
        if (m.isEmpty()) {
            nativeLog("⚠ 车机地址不合法，已忽略：$mac")
            return
        }
        // ★★★ 3.15.70（测试版）：不再需要 prevMac/prevName —— 手动选的车核验没过**不再撤销**（见下）。
        com.qinl.car.pub.BleScanService.bindCar(m, name)
        try { push("onBleState", bleState()) } catch (_: Throwable) {}

        // ★★★ 3.14.169：**没有钥匙材料就别做核验** —— 核验要靠"钥匙 ↔ 车机握手"，
        //   没扫码授权时必然失败 ⇒ 会把这个选择**撤销掉**，还会弹出"不是你的车"
        //   （正好是用户最反感的误报）⇒ 用户"选不了车"。
        //   规则（同 [feedback-missing-precondition]）：**缺前置条件不要"不干活"** ——
        //   绑定照常生效，只是如实告诉用户"暂时无法核验"，并给出恢复路径（扫码）。
        val keyMgr = com.qinl.car.pub.bluetooth.BydBleKeyManager.getInstance(act)
        val canVerify = try {
            keyMgr.isKeyReady || com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()
        } catch (_: Throwable) {
            false
        }
        if (!canVerify) {
            nativeLog("已选定车机：${name.ifBlank { "BYD 车机" }}（$m）—— 尚未准备好蓝牙钥匙，暂时无法核验")
            AppLog.add("车机绑定：尚无钥匙材料 → **跳过核验**（绑定已生效，但无法确认是不是你的车；到设置页填好账号保存、或点「蓝牙直连 · 一键准备」后即可自动核验）")
            try {
                push("onCarBindResult", "{\"ok\":true,\"verified\":false,\"mac\":\"$m\"}")
            } catch (_: Throwable) {}
            return
        }

        nativeLog("已选定车机：${name.ifBlank { "BYD 车机" }}（$m）→ 正在核验是不是你的车…")
        Thread({
            val ok = try {
                kotlinx.coroutines.runBlocking {
                    com.qinl.car.pub.bluetooth.BydBleSignClient.getInstance(act)
                        .verifyVehicleHandshake(m)
                }.getOrDefault(false)
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                AppLog.add("✔ 车机核验通过：$m 就是本车钥匙能开的车机")
                try { push("onCarBindResult", "{\"ok\":true,\"mac\":\"$m\"}") } catch (_: Throwable) {}
            } else {
                // ★★★ 3.15.70（测试版，用户 2026-10-11）：**手动选的车，核验没过不再撤销**。
                //   用户点「选它」= 明确指认了这台车。旧逻辑核验失败就撤销 ⇒ 对"核验必然失败"的
                //   车（如 U8 新车机：协议族=DK、legacy 握手恒回 code=40）表现为**用户根本选不上车**。
                //   现在保留用户选择，核验结论只作提示（前端 onCarBindResult 的 unverified 分支）。
                //   同时清掉「真身」—— 云端下发的真身可能**不唯一**（实测一堆邻居设备带同一 6 字节），
                //   留着会让扫描回调按真身把目标带到别的设备上（表现为"MAC 一直变"）；手动选=锁定这个地址。
                CredentialManager.put(CredentialManager.BLE_CAR_IDENTITY, "")
                AppLog.add("✗ 车机核验未通过：$m（钥匙握手失败）→ **保留你的选择**（这台可能用新协议；连不上就重选身边信号最强的那台）")
                try { push("onCarBindResult", "{\"ok\":true,\"verified\":false,\"unverified\":true,\"mac\":\"$m\"}") } catch (_: Throwable) {}
            }
        }, "car-bind-verify").start()
    }

    /** 解绑当前车机（只清目标 MAC，不动钥匙材料 —— 钥匙只由登录直连/换账号管）。 */
    @JavascriptInterface
    fun bleUnbind() {
        com.qinl.car.pub.BleScanService.unbindCar()
        nativeLog("已解绑车机 —— 请重新点选你的车")
        try { push("onBleState", bleState()) } catch (_: Throwable) {}
    }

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
        val rt = act.getSharedPreferences(BleRuntime.PREFS, android.content.Context.MODE_PRIVATE)
        JSONObject().apply {
            put("running", com.qinl.car.pub.BleScanService.isRunning)
            put("state", com.qinl.car.pub.BleScanService.proximityState)
            // ★ 3.14.193 建 / 3.14.196 改口径：**已停扫描**（运动停止满 30 秒 ⇒ 关扫描省电）。
            //   给界面一个明确开关：这一档下"没信号"是正常的，不是坏了。
            put("sleeping", com.qinl.car.pub.BleScanService.sleepMode)
            // ★★★ 3.14.194 建 / 3.14.196 扩（用户在 196 特别点名：
            //   「**通知栏和前端显示都要同步跟上。不然用户以为这个检测不灵敏。**」）：
            //   把「运动 + 扫描」这一组量**全部**给到界面，让"检测真的在动"看得见：
            //     · moving          = 最近 30s 内动过（=「扫描正在跑」的那个量）；
            //     · motionOk        = 本机有没有可用运动源（没有 ⇒ 不按运动停扫描，界面要说清）；
            //     · motionSensitive = 是否用上了**计步器**（灵敏档；未授「运动识别」时为 false）；
            //     · motionMode      = 运动源名字（计步（灵敏）/ 显著运动（基础）/ 无）；
            //     · motionLeftMs    = 距离「判为静止、停扫描」还剩多少毫秒（运动中才有意义）；
            //     · motionAgoMs     = 距上次运动多久（-1 = 从未动过，只有开机后没动过才是）；
            //     · motionStopSec   = 「运动停止多少秒后停扫描」的阈值（30）。
            put("moving", com.qinl.car.pub.MotionGate.isMoving())
            put("motionOk", com.qinl.car.pub.MotionGate.isAvailable())
            put("motionSensitive", com.qinl.car.pub.MotionGate.isSensitive())
            put("motionMode", com.qinl.car.pub.MotionGate.modeLabel())
            put("motionLeftMs", com.qinl.car.pub.MotionGate.movingLeftMs())
            put("motionAgoMs", com.qinl.car.pub.MotionGate.lastMotionAgoMs())
            put("motionStopSec", com.qinl.car.pub.MotionGate.FRESH_MS / 1000)
            put("rssi", com.qinl.car.pub.BleScanService.lastRssi)
            // ★ 3.14.26（用户：「信号值要极为稳定」）：把**去极值平均**后的 RSSI 也给出去。
            //   瞬时 rssi 抖动大，界面动画直接吃它就会一闪一灭；平均值稳得多。
            //   rssiAvg = null（JSON null）表示当前窗内没有有效样本 → 界面显示「--」。
            val _avg = com.qinl.car.pub.BleScanService.lastRssiAvg
            put("rssiAvg", if (_avg.isNaN()) JSONObject.NULL else _avg)
            put("found", com.qinl.car.pub.BleScanService.lastFound)
            // ★ 3.14.28：是否处在「中间段」（exit < 强度 < enter）—— 该段判定上不做任何动作，
            //   界面标出来，方便对照用户定的迟滞语义。
            put("hysteresis", com.qinl.car.pub.BleScanService.inHysteresis)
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
            //   现在**以 GATT 连接态为准**（与 3.14.143 起的判定源同源）：
            //   BLE 链路连着 = 就是「已连接」；「信号弱」交给 RSSI 数字去表达，不该否定连接事实。
            put("connected",
                com.qinl.car.pub.BleScanService.isRunning &&
                    (com.qinl.car.pub.GattProbe.isConnected() ||
                        com.qinl.car.pub.BleScanService.lastFound ||
                        com.qinl.car.pub.BleScanService.handshakeVerified))
            // ★ 2026-09-26：GATT 加签握手是否通过。界面靠它区分「真扫到的 RSSI」
            //   和「没扫到广播、只是握手通了」的兜底估值，不把估值冒充实测值。
            put("handshake", com.qinl.car.pub.BleScanService.handshakeVerified)
            put("mac", CredentialManager.get(CredentialManager.BLE_TARGET_MAC))
            put("name", CredentialManager.get(CredentialManager.BLE_TARGET_NAME).ifBlank { "BYD 车钥匙" })
            // ★ 3.14.79：老钥匙可用也算就绪（登录了就算）。
            put("keyReady", BydBleKeyManager.getInstance(act).isKeyReady ||
                com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady())
            // ★★ 2026-09-29（用户：「空调开关 链接蓝牙时候 没有蓝牙标签」）：
            //   界面必须能一眼看出"现在点下去走的是蓝牙还是云端"，
            //   所以通道结论在原生侧算好直接给 —— JS 不自己瞎猜。
            //   判据与 WebBridge.cmd() 里 `bleTryable` 的门控同源：有 MAC + 钥匙就绪 + 真的连上了。
            val _hasMac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC).isNotBlank()
            // ★ 3.14.79：与 cmd() 的 keyOk 逐字同源（含老钥匙），别各写各的。
            val _keyOk = BydBleKeyManager.getInstance(act).isKeyReady ||
                com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()
            // ★ 3.14.66：加 isRunning —— 与 cmd() 的 bleLive 门控**逐字同源**，
            //   否则会出现"标签说走蓝牙、实际却走云端"的错位。
            val _bleUsable = _hasMac && _keyOk && com.qinl.car.pub.BleScanService.isRunning &&
                (com.qinl.car.pub.BleScanService.lastFound || com.qinl.car.pub.BleScanService.handshakeVerified)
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
                if (com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()) "账号直连"
                else "未授权"
            })
            // ★★★ 3.14.107 建 / 3.15.13 改：**本车协议族**（车端 authBluetoothProtocol）——
            //   登录直连取 watchInfo 时自动识别并落盘。
            //   界面据此显示「老钥匙 / DK 新钥匙」并告诉用户走哪种方案；
            //   空串 = 还没判别过 → 界面引导用户去填账号保存（保存即自动识别）。
            put("btFamily", CredentialManager.get(CredentialManager.BLE_AUTH_PROTO).trim())
            put("rssiEnter", CredentialManager.getInt(CredentialManager.RSSI_ENTER, -70))
            put("rssiExit", CredentialManager.getInt(CredentialManager.RSSI_EXIT, -80))
            // ★★★ 3.15.49（用户 2026-10-11）：判定方案二选一**已取消** —— 阈值方案永远生效、
            //   不可取消；趋势判定改为**两个可选开关**叠加在阈值之上：
            //     · trendUnlock=1 ⇒ 解锁走串联（阈值达标 ∧ 趋势递增），堵"远处一回头就解锁"；
            //     · trendLeave =1 ⇒ 锁车走并联（阈值达标 ∨ 趋势递减），治"走出范围还不锁"。
            //   见 [CredentialManager.PROX_TREND_UNLOCK/LEAVE]。界面回显这两个开关 + 阈值三参数。
            put("trendUnlock", CredentialManager.trendUnlock())
            put("trendLeave", CredentialManager.trendLeave())
            put("debounceCount", CredentialManager.getInt(
                CredentialManager.DEBOUNCE_COUNT_V2,
                com.qinl.car.pub.BleScanService.DEFAULT_DEBOUNCE_COUNT)
                .coerceIn(com.qinl.car.pub.BleScanService.MIN_DEBOUNCE_COUNT,
                          com.qinl.car.pub.BleScanService.MAX_DEBOUNCE_COUNT))
            // ★ 3.14.14：音效开关（主页右上角 🔊/🔇）
            put("sound", com.qinl.car.pub.ActionFeedback.soundEnabled(act))
            put("autoNear", rt.getBoolean(BleRuntime.AUTO_NEAR, true))
            put("autoFar", rt.getBoolean(BleRuntime.AUTO_FAR, true))
            // ★ 3.15.73（用户：「非运动状态下禁止锁车」）：「自动化」卡片「非运动不锁车」开关回显。
            put("lockNeedMotion", BleRuntime.lockNeedMotion(act))
            // ★ 3.14.150 / 3.14.177：锁车联动配置（界面「自动化」卡片回显用）。
            //   `lockChain`（布尔）保留 —— 老版本前端还在读它，语义 = 有没有联动步骤；
            //   `lockSteps`（逗号分隔字符串）是 3.14.177 起的新字段，多选界面按它回显。
            //   两者**同源**（都由 CredentialManager.lockSteps() 推导），不会互相打架。
            put("lockChain", CredentialManager.lockChainEnabled())
            put("lockSteps", CredentialManager.lockSteps().joinToString(","))
            // ★ 3.15.17（#228）：原界面回显字段 lockAlarmSound 已删除（锁车告警整条链路移除）。
        }.toString()
    } catch (_: Throwable) {
        // ★ JavaBridge 线程抛异常 = 进程崩溃（JS 启动必调本方法），失败给安全空状态
        JSONObject().apply {
            put("running", false)
            put("state", "unknown")
            put("rssi", -100)
        }.toString()
    }

    /** 后台守护开/关（走近解锁依赖它） */
    @JavascriptInterface
    fun keeperStart() {
        try {
            com.qinl.car.pub.BleScanService.start(act)
            ui.postDelayed({ push("onBleState", bleState()) }, 900)
        } catch (t: Throwable) {
            push("onBle", JSONObject().put("ok", false).put("msg", "启动失败：" + (t.message ?: "")).toString())
        }
    }

    @JavascriptInterface
    fun keeperStop() {
        try {
            com.qinl.car.pub.BleScanService.stop(act)
            ui.postDelayed({ push("onBleState", bleState()) }, 500)
        } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.15.78（用户 2026-10-11）：「CDM 能不能检查，做个（状态）检查的按钮也可以。」
     *   设置页「系统级唤醒（CDM）」→「检查」：把 CDM 真实状态回推给面板。
     *   （只读，不改任何状态。）
     */
    @JavascriptInterface
    fun companionDiag() {
        val txt = try {
            (act as? com.qinl.car.pub.MainActivity)?.companionDiagnose() ?: "（当前界面读不到 MainActivity）"
        } catch (t: Throwable) {
            "读取失败：" + (t.message ?: t.javaClass.simpleName)
        }
        push("onCompanionDiag", JSONObject().put("text", txt).toString())
    }

    /**
     * ★ 3.15.78：CDM 手动（重新）关联 —— 解「失败满 3 次」死锁 + 断开车机让路 + 弹系统选择框。
     *   走 MainActivity 是因为必须由 Activity 发起（系统规定必须弹用户确认框）。
     */
    @JavascriptInterface
    fun companionAssoc() {
        ui.post { (act as? com.qinl.car.pub.MainActivity)?.companionAssociateManual() }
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
        advParams()
    }

    /** 单个参数恢复默认（删键 → 常量 getter 自动回落到代码里的原值）。 */
    @JavascriptInterface
    fun advReset(key: String) {
        com.qinl.car.pub.AdvancedConfig.reset(key)
        nativeLog("高级设置：已恢复默认 $key")
        advParams()
    }

    /** 全部恢复默认。 */
    @JavascriptInterface
    fun advResetAll() {
        com.qinl.car.pub.AdvancedConfig.resetAll()
        nativeLog("高级设置：已全部恢复默认")
        advParams()
    }

    /**
     * ★★★ 3.15.8：设置页「防抖时长（秒）」—— 判定窗口的**组数**（1 组 = 1 秒）。
     *
     *  语义：连续「在动」累计够这么久，且方向一致（组值趋势过阈值）才判靠近 / 远离。
     *  用户 2026-10-09 定案：「最小值 2 最大值 10，用户可以自定义」，默认 5 秒。
     *
     *  ⚠ 按 2~10 夹紧 —— 前端滑条已限制，这里再夹一道防手改配置写入越界值
     *    （越小越灵但越容易误判，越大越稳但反应越慢；0 或负数会让窗口空转）。
     */
    @JavascriptInterface
    fun setDebounceSecs(v: String) {
        v.trim().toIntOrNull()?.let {
            CredentialManager.putInt(
                CredentialManager.DEBOUNCE_SECS,
                it.coerceIn(
                    com.qinl.car.pub.BleScanService.DEBOUNCE_SECS_MIN,
                    com.qinl.car.pub.BleScanService.DEBOUNCE_SECS_MAX))
        }
        nativeLog("防抖时长已更新")
    }

    /**
     * ★★★ 3.15.21（#231，用户 2026-10-10「把原来的阈值方案还原，两套方案做成按钮切换
     * 默认阈值方案」）：**切换靠近/远离的判定方案**（"threshold" 默认 / "trend"）。
     *
     *  只写一个 key，**不动任何参数** —— 两套参数（阈值 + 去抖次数、防抖秒数）各自独立保留，
     *  切回来还是原来那一档。判定状态由 [BleScanService.evaluateProximity] 自行清零。
     */
    @JavascriptInterface
    fun setProxMode(v: String) {
        val m = if (v.trim() == CredentialManager.PROX_MODE_TREND)
            CredentialManager.PROX_MODE_TREND else CredentialManager.PROX_MODE_THRESHOLD
        CredentialManager.put(CredentialManager.PROX_MODE, m)
        nativeLog("判定方案已切换为：" + (if (m == CredentialManager.PROX_MODE_TREND) "趋势方案" else "阈值方案"))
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

    /** ★ 3.15.21（#231）：阈值方案 —— **去抖次数**（取样次数，范围 3~15，默认 5）。 */
    @JavascriptInterface
    fun setDebounceCount(v: String) {
        v.trim().toIntOrNull()?.let {
            CredentialManager.putInt(
                CredentialManager.DEBOUNCE_COUNT_V2,
                it.coerceIn(
                    com.qinl.car.pub.BleScanService.MIN_DEBOUNCE_COUNT,
                    com.qinl.car.pub.BleScanService.MAX_DEBOUNCE_COUNT))
        }
        nativeLog("去抖次数已更新")
    }

    /**
     * ★★★ 3.15.49（用户 2026-10-11）：**解锁趋势判定**开关（串联）。
     *  开 ⇒ 解锁要求「阈值达标 **且** 趋势递增」；关 ⇒ 只看阈值（= 3.15.6 行为）。
     *  判定侧每轮现读设置 ⇒ 不需要重启。
     */
    @JavascriptInterface
    fun setTrendUnlock(v: String) {
        CredentialManager.put(CredentialManager.PROX_TREND_UNLOCK, if (v == "1") "1" else "0")
        nativeLog("解锁趋势判定：" + (if (v == "1") "开" else "关"))
    }

    /**
     * ★★★ 3.15.49（用户 2026-10-11）：**离开趋势判定**开关（并联）。
     *  开 ⇒ 锁车「阈值达标 **或** 趋势递减」任一成立；关 ⇒ 只看阈值（= 3.15.6 行为）。
     */
    @JavascriptInterface
    fun setTrendLeave(v: String) {
        CredentialManager.put(CredentialManager.PROX_TREND_LEAVE, if (v == "1") "1" else "0")
        nativeLog("离开趋势判定：" + (if (v == "1") "开" else "关"))
    }

    @JavascriptInterface
    fun setAutoNear(v: String) {
        act.getSharedPreferences(BleRuntime.PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(BleRuntime.AUTO_NEAR, v == "1").apply()
    }

    @JavascriptInterface
    fun setAutoFar(v: String) {
        act.getSharedPreferences(BleRuntime.PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(BleRuntime.AUTO_FAR, v == "1").apply()
    }

    /**
     * ★ 3.15.73（用户 2026-10-11：「非运动状态下禁止锁车…锁车之前必须判断一次运动状态。
     *   如果 1 秒内有运动就执行。如果没有运动就挡掉」）：「非运动不锁车」开关。
     *
     * 落点 [BleRuntime.LOCK_NEED_MOTION]，由 [com.qinl.car.pub.BleScanService] 的
     * **自动锁车**分支读取（见那里的运动闸门）—— 只拦「离开自动锁车」，手动锁车不拦。
     */
    @JavascriptInterface
    fun setLockNeedMotion(v: String) {
        act.getSharedPreferences(BleRuntime.PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(BleRuntime.LOCK_NEED_MOTION, v == "1").apply()
    }

    /**
     * ★ 3.14.150：锁车联动开关（**老接口**，新前端走 [setLockSteps] 多选）。
     *
     * 用户 2026-10-06 原话：「把上锁4联动做个开关 用户可以自由选择。如果打开 那么上锁指令，
     *   蓝牙和云端都是四联动。如果是关闭的 上锁就是单上锁。」
     *
     * 落点：写 [CredentialManager.LOCK_CHAIN]，由
     *   · [com.qinl.car.pub.bluetooth.BleLinkage.lockChain]（蓝牙通道）
     *   · [com.qinl.car.pub.CloudLockChain.chain]（云端通道）
     * 共同读取 —— 所以一个开关同时管两条通道，不会一边联动一边单锁。
     * ★ 3.14.194：开的含义已变为「熄火 → 关车窗 → 锁车」三联动。
     */
    @JavascriptInterface
    fun setLockChainEnabled(v: String) {
        // ★ 3.14.177：新界面改用 [setLockSteps]（多选）。本接口**保留** —— 老前端还在调它，
        //   语义映射：开 = 三个全勾，关 = 只锁车。写入老键，且**清掉新键**，
        //   否则新键一旦存在会覆盖掉这次设置（见 CredentialManager.lockSteps 的优先级）。
        CredentialManager.put(CredentialManager.LOCK_CHAIN, if (v == "1") "1" else "0")
        CredentialManager.put(CredentialManager.LOCK_STEPS,
            if (v == "1") CredentialManager.LOCK_STEP_ALL.joinToString(",") else "")
        nativeLog(
            if (v == "1") "锁车联动已开启（熄火 → 关车窗 → 锁车）"
            else "锁车联动已关闭（上锁只发一条锁车指令）"
        )
    }

    /**
     * ★★★ 3.14.177（用户 2026-10-08：「这个按钮不要做成简单的开启和关闭。要做成多选项 ——
     *   锁车是必选项，剩下的三个按钮是多选项」）：**锁车动作多选**。
     *
     * @param v 逗号分隔的已选步骤（只能来自 [CredentialManager.LOCK_STEP_ALL]，3.14.194 起
     *          为 `off` / `windows`），例如 `"windows"`；**空串 = 只锁车**。"lock" 不接受（它恒执行）。
     *
     * 落点 [CredentialManager.LOCK_STEPS]，三条上锁通道**共同读取**：
     *   · 蓝牙 —— [com.qinl.car.pub.bluetooth.BleLinkage.lockChain]
     *   · 云端 —— [com.qinl.car.pub.CloudLockChain.chain]
     *   · 小爱语音 —— [com.qinl.car.pub.cloud.BemfaMqtt] 的 carlock006
     * ⇒ 界面上这一份设置，三边行为必然一致。
     *
     * ⚠ 白名单过滤：只认 LOCK_STEP_ALL 里的值（顺带把勾选次序 normalize 成固定执行序），
     *   防止前端脏值/手改把不认识的动作塞进上锁链。
     */
    @JavascriptInterface
    fun setLockSteps(v: String) {
        val picked = v.split(',').map { it.trim() }.toHashSet()
        val clean = CredentialManager.LOCK_STEP_ALL.filter { picked.contains(it) }
        CredentialManager.put(CredentialManager.LOCK_STEPS, clean.joinToString(","))
        // 同步旧键：老前端 / 老判据（若有残留调用）读到的语义不能与多选相矛盾。
        CredentialManager.put(CredentialManager.LOCK_CHAIN, if (clean.isEmpty()) "0" else "1")
        val cn = mapOf("ac_off" to "关空调", "off" to "熄火", "windows" to "关车窗")
        nativeLog(
            if (clean.isEmpty()) "锁车动作已更新：只锁车"
            else "锁车动作已更新：" + clean.map { cn[it] ?: it }.joinToString(" → ") + " → 锁车"
        )
    }

    /** 音效开关（主页右上角 🔊/🔇） */
    @JavascriptInterface
    fun setSoundEnabled(v: String) {
        com.qinl.car.pub.ActionFeedback.setSoundEnabled(act, v == "1")
        nativeLog("操作音效 " + (if (v == "1") "开" else "关"))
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
        // ★★★ 3.15.35（用户 2026-10-10）：未登录账户 → 不自动联网。自动更新检查 = 一次出网请求，跳过。
        //   （设置页「检查更新」走 checkUpdateNow，是用户主动动作，不受此门控。）
        if (!BydLocal.isConfigured()) return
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

    private fun bleCommand(code: Int, label: String) {
        scope.launch {
            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim()
            val out = JSONObject()
            if (mac.isEmpty()) {
                out.put("ok", false)
                out.put("msg", "还没发现车钥匙。请确认手机蓝牙已开、车在附近，然后点「立即连接」")
            } else {
                val r = BydBleSignClient.getInstance(act).executeSignedCommand(mac, code)
                out.put("ok", r.isSuccess && r.getOrNull()?.isNotBlank() == true)
                out.put("msg", r.getOrNull() ?: (FriendlyError.fromException(r.exceptionOrNull())))
            }
            push("onBle", out.toString())
            // ★ 3.14.14：手动蓝牙解锁/上锁也要通知 + 音效
            ActionFeedback.report(
                act, if (code == BLE_CMD_UNLOCK) "unlock" else "lock",
                out.optBoolean("ok"), "蓝牙直控", out.optString("msg")
            )
            // ★ 2026-09-26：失败必须带原因。原来只打「失败」两个字，
            //   用户发回来的日志里 9 条「蓝牙解锁 → 失败」全无信息量，只能靠猜。
            if (out.optBoolean("ok")) {
                nativeLog("蓝牙$label → 成功")
            } else {
                nativeLog("蓝牙$label → 失败：" + out.optString("msg").ifBlank { "未返回原因" })
            }
        }
    }

    @JavascriptInterface
    fun bleUnlock() = bleCommand(BLE_CMD_UNLOCK, "解锁")

    @JavascriptInterface
    fun bleLock() = bleCommand(BLE_CMD_LOCK, "上锁")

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
        try { WatchQrService.cancel() } catch (_: Throwable) {}
    }

    /** 授权流程是否在跑（界面重进时恢复状态用）。 */
    @JavascriptInterface
    fun watchQrBusy(): String = jbool(WatchQrService.isRunning())

    /** 本机是否已有扫码会话（有 → 可以静默刷新，不必再弹窗）。 */
    @JavascriptInterface
    fun watchHasSession(): String = jbool(WatchQrService.hasSession())

    /** 静默刷新钥匙（用已托管会话直接拉 dk，不弹窗、不扫码）。 */
    @JavascriptInterface
    fun watchKeyRefresh() {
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

    /** 加密通道自检（诊断用；返回 "OK" 表示与服务器实测向量逐字一致）。 */
    @JavascriptInterface
    fun chanSelftest(): String = try {
        WatchChan.init(act.applicationContext)
        val e = WatchChan.selftest(act.applicationContext)
        if (e.isEmpty()) "OK" else e
    } catch (t: Throwable) {
        "异常：" + (t.message ?: t.javaClass.simpleName)
    }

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
            } catch (_: Throwable) {}
            try { push("onBleState", bleState()) } catch (_: Throwable) {}
        }
    }

    /** 本机是否已有「真实钥匙组装」的 spVehiclieBtDKs（决定激活用真实件还是内置过期件）。 */
    @JavascriptInterface
    fun realBleKeyReady(): String = jbool(BydBleKeyManager.hasRealSpVehicleBtDks())

    // ───────────────────── 车型名自定义（★ 3.14.180）─────────────────────
    //   用户 2026-10-08：「车型 长按3秒后就能自定义」。长按顶栏车型名 → 输入框 →
    //   存这里（CredentialManager）。空串 = 恢复云端车型名。
    //   ⚠ 纯显示层：不参与蓝牙/云端任何判定，也不影响车况数据。

    /** 读自定义车型名（空串 = 未自定义，界面回落云端车型名）。 */
    @JavascriptInterface
    fun getCarName(): String = try {
        CredentialManager.get(CredentialManager.CAR_NAME_OVERRIDE, "")
    } catch (_: Throwable) {
        ""
    }

    /** 写自定义车型名；传空串 = 恢复默认。 */
    @JavascriptInterface
    fun setCarName(s: String) {
        try {
            // 限长 24：车型名是顶栏一行字，太长会把标题挤到换行（真超了也让它存不下）。
            CredentialManager.put(
                CredentialManager.CAR_NAME_OVERRIDE,
                (s ?: "").trim().take(24)
            )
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

    /** 厂商中文名（"华为" / "小米"…）—— 界面用来写人话。 */
    @JavascriptInterface
    fun vendorName(): String = try { KeepAliveHelper.vendorName() } catch (_: Throwable) { "本机" }

    /** 该厂商「怎么开自启动」的步骤（`\n` 分隔、含 `<b>` 标记；前端负责转义 + 换行）。 */
    @JavascriptInterface
    fun autoStartSteps(): String = try { KeepAliveHelper.autoStartSteps() } catch (_: Throwable) { "" }

    /** 自启动真实状态三态：`on` / `unknown` / `off`（间接判定，判据见 KeepAliveHelper）。 */
    @JavascriptInterface
    fun autoStartState(): String = try { KeepAliveHelper.autoStartState(act) } catch (_: Throwable) { "unknown" }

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
        b.toString()
    } catch (_: Throwable) {
        "{}"
    }

    // ★★★ 3.14.125（方案二瘦身）：删除 guardAlive() 与 accAlive()/openAccessibility() ——
    //   双进程守护（GuardService）与无障碍保活锚点（KeepAliveAccessibilityService）已整体移除。

    @JavascriptInterface
    fun requestBattery() {
        ui.post {
            try {
                // ★3.14.46：手动点过也记一笔（用户又主动设了一次），保证之后不再自动弹
                KeepAliveHelper.markBatteryPrompted(act)
                KeepAliveHelper.requestIgnoreBatteryOptimizations(act)
            } catch (_: Throwable) {}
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
     *   · `activityRecog` 缺 ⇒ 运动检测退到「显著运动」基础档（灵敏度下降，但功能仍在）；
     *   · `bgLocation` / `ble` 与原有保活项口径一致，一起给出来省得界面多次过桥。
     */
    @JavascriptInterface
    fun permState(): String = try {
        val b = JSONObject()
        fun granted(p: String): Boolean =
            act.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val notifOk = if (Build.VERSION.SDK_INT < 33) true
                      else granted(android.Manifest.permission.POST_NOTIFICATIONS)
        val motionPermOk =
            if (Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) true
            else granted(android.Manifest.permission.ACTIVITY_RECOGNITION)
        b.put("postNotif", notifOk)
        b.put("activityRecog", motionPermOk)
        b.put("motionMode", com.qinl.car.pub.MotionGate.modeLabel())
        b.put("motionSensitive", com.qinl.car.pub.MotionGate.isSensitive())
        b.put("motionOk", com.qinl.car.pub.MotionGate.isAvailable())
        b.put("bgLocation", com.qinl.car.pub.BleScanService.hasBackgroundLocation(act))
        b.put("ble", com.qinl.car.pub.BleScanService.hasPermissions(act))
        b.put("stopSec", com.qinl.car.pub.MotionGate.FRESH_MS / 1000)
        b.toString()
    } catch (_: Throwable) {
        "{}"
    }

    /**
     * ★★★ 3.14.196：统一的手动授权入口（`kind` = `"notif"` | `"motion"`）。
     *   转发到 [com.qinl.car.pub.MainActivity.requestNotifPermissions] /
     *   [com.qinl.car.pub.MainActivity.requestMotionPermissions]。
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
                    "motion" -> a.requestMotionPermissions()
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * ★★★ 3.14.197（用户 2026-10-09 二次澄清：「**我们不是去检测权限有没有给到，
     *   还是检测我们 APP 是否在后台运行**，如果不能就让用户自己去做后台保活」）：
     *   **后台运行体检**（设置页读数用；通知栏那边读的是同一份 [KeepAliveHelper.runtime]，
     *   保证两处说的话永远是同一句）。
     *
     *   · `stable`     后台是否保住了（**主判据 = 24h 内服务被重建的次数**）
     *   · `launches`   24h 内服务被重建次数（"被系统清理了多少次"）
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

    /** ★★★ 3.14.197：取消「不再提醒」的静音（设置页「重新体检」按钮用）。 */
    @JavascriptInterface
    fun keepAliveUnmute() {
        try { KeepAliveHelper.unmuteKeepAlive(act) } catch (_: Throwable) {}
    }

    /**
     * ★★★ 3.14.197：App 内的「去修保活」——
     * 跳到**最该先修的那一项**的系统设置页（顺序见 [KeepAliveHelper.openFixSettings]）。
     * 与通知栏那颗「去设置保活」走的是**同一个函数**，所以两边跳到的地方必然一致。
     */
    @JavascriptInterface
    fun openKeepAliveFix() {
        ui.post {
            try { KeepAliveHelper.openFixSettings(act) } catch (_: Throwable) {}
        }
    }

    @JavascriptInterface
    fun log(msg: String) = nativeLog(msg)

    @JavascriptInterface
    fun toast(msg: String) {
        ui.post { Toast.makeText(act, msg, Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface
    fun openUrl(url: String) {
        // ★ 3.14.73（安全审计 run-1 加固项）：加 scheme 白名单。
        //   原来对任意字符串直接 ACTION_VIEW —— 当前界面里没有任何地方调它，
        //   但一旦以后有别的字符串流进来，file:// / content:// / intent:// 都可能被拉起。
        val u = url.trim()
        val low = u.lowercase()
        if (!(low.startsWith("http://") || low.startsWith("https://") || low.startsWith("mailto:"))) {
            AppLog.add("openUrl 已拦截非 http(s)/mailto 链接：" + u.take(40))
            return
        }
        ui.post {
            try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (_: Throwable) {}
        }
    }

    // ★ 3.14.2：`keyHexOnce()` 已删除。
    //   它原本返回的是**内置假密钥**（builtinKeyHex），无任何调用者，
    //   且与「APK 里不内置蓝牙底数据」的要求直接冲突。

    // ═══════════ 小爱卡片（巴法云建卡 / 删卡 · 2026-10-02 用户指令）═══════════
    //
    //  用户要求：「巴法云 ID 配置之后下面应该有个设置界面，想点配置几个卡片，选上就行，
    //  选完后显示正在建立 / 已开启。关闭一次再重新点开就重新建立一次；重建时卡片名称不能变，
    //  不然还得去小爱自定义训练里重新配置。」
    //
    //  实现全部落在 BemfaCards；这里只做「桥 + 工作线程 + 进度回推」。
    //  ⚠ 卡名固定不变是硬约束 —— 只建 BemfaCards.ALL 里那张固定中文名表，已存在的卡跳过不覆盖。
    //  ⚠ 网络必须在工作线程（JavaBridge 线程能阻塞，但别拖住 JS）；桥方法一律自己兜异常。
    //  ⚠ 这条链路走的是巴法云自家的 HTTPS 接口，与 MQTT 订阅（BemfaMqtt）互不影响。

    /** 12 张卡的本地表 + 本机勾选态（不联网，同步返回，界面先渲染）。 */
    @JavascriptInterface
    fun cardsTable(): String = try {
        BemfaCards.tableJson(act)
    } catch (_: Throwable) {
        "{\"cards\":[]}"
    }

    /** 保存勾选（逗号分隔的 topic）。 */
    @JavascriptInterface
    fun cardsSaveSel(csv: String) {
        try {
            BemfaCards.setSelected(
                act,
                csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            )
        } catch (_: Throwable) {}
    }

    /** 拉云端已有卡 → push onCards{phase:"state"}，界面据此标「已开启 / 未建立」。 */
    @JavascriptInterface
    fun cardsRefresh() {
        val uid = BemfaCards.uid()
        if (uid.isEmpty()) {
            push("onCards", JSONObject().put("phase", "noid").toString())
            return
        }
        Thread({
            try {
                val list = BemfaCards.cloudTopics(uid)
                val o = JSONObject().put("phase", "state")
                if (list == null) {
                    o.put("ok", false).put("msg", "读不到云端卡片（UID 或网络有问题）")
                } else {
                    val arr = JSONArray()
                    list.forEach { arr.put(it) }
                    o.put("ok", true).put("cloud", arr).put("count", list.size)
                }
                push("onCards", o.toString())
            } catch (_: Throwable) {}
        }, "cards-refresh").start()
    }

    /** 开启：按勾选建卡（只建缺的，卡名固定，已存在的不动）。 */
    @JavascriptInterface
    fun cardsEnable(csv: String) = cardsRun(csv, true)

    /** 关闭：按勾选删卡（再开启会按固定名字重建）。 */
    @JavascriptInterface
    fun cardsDisable(csv: String) = cardsRun(csv, false)

    private fun cardsRun(csv: String, on: Boolean) {
        val uid = BemfaCards.uid()
        if (uid.isEmpty()) {
            push("onCards", JSONObject().put("phase", "noid").toString())
            return
        }
        val want = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        Thread({
            val step: (String, String, Boolean, Int, Int) -> Unit = { topic, msg, ok, done, total ->
                push(
                    "onCards",
                    JSONObject()
                        .put("phase", "step")
                        .put("topic", topic).put("msg", msg).put("ok", ok)
                        .put("done", done).put("total", total)
                        .toString()
                )
            }
            val allOk = try {
                if (on) BemfaCards.enable(uid, want, step) else BemfaCards.disable(uid, want, step)
            } catch (t: Throwable) {
                AppLog.add("小爱卡片：执行异常 ${t.message ?: ""}")
                false
            }
            // ★★★ 3.14.105（用户：「为什么解锁按钮巴法云这个是离线的？」）：
            //   **卡一旦变动就必须重新订阅全部主题**。
            //
            //   巴法云判定「设备（主题）在线」靠的是**有没有客户端订阅它**：
            //   我们建卡前那次连接早就把 SUBSCRIBE 发完了，此刻云端还没有这些卡；
            //   新建的卡（以及删掉后重建的同名卡）在这条连接里**从未被订阅过**
            //   ⇒ 巴法云一直标它「离线」，米家里也是离线。
            //   实测时间线（phone-20261002）：16:05:18 订阅 12 主题 →
            //   16:06:55 删 8 张 → 16:07:47 重建 8 张 → 全程再无重连 ⇒ 新卡全是离线。
            //
            //   重连一次，主循环会把表里 12 个主题重新 SUBSCRIBE 一遍（几秒内完成）。
            //   代价只是这几秒不接指令 —— 建卡/删卡本来就是低频操作，可接受。
            try {
                BemfaMqtt.restart(act)
                AppLog.add("小爱卡片：已重连 MQTT 重新订阅全部主题（新卡才会显示「在线」）")
            } catch (t: Throwable) {
                AppLog.add("小爱卡片：重连 MQTT 失败 ${t.javaClass.simpleName} ${t.message ?: ""}（下次连接会自动订阅）")
            }
            push(
                "onCards",
                JSONObject()
                    .put("phase", if (on) "doneOn" else "doneOff")
                    .put("ok", allOk).put("n", want.size)
                    .toString()
            )
        }, "cards-apply").start()
    }
}
