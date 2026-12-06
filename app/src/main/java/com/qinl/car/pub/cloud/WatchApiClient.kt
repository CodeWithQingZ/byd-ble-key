package com.qinl.car.pub.cloud

import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

class WatchApiError(message: String) : Exception(message)

/**
 * 手表通道 HTTP 客户端 —— 逐字移植自服务器 watch_api.py（**已实测可用**）。
 *
 * 域名 https://dilinkwatchapp-cn.byd.auto/
 *   createQrCode         watch/watchApp/login/watchLogin/createQrCode
 *   getServerCurrentTime watch/watchApp/login/watchLogin/getServerCurrentTime
 *   getQRCodeStatus      watch/watchApp/login/watchLogin/getQRCodeStatus
 *   getToken             watch/watchApp/login/watchLogin/getToken
 *   getVehicleInfo       watch/watchApp/login/watchLogin/getVehicleInfo
 *   getWatchBlueInfo     watch/discern/bluetooth/getWatchBlueInfo     ← 拿 dk
 *
 * 传输层：
 *   请求体 {"request": ct.b(body_json)}；请求头 Content-Type / X-Request-id / User-Agent，无 cookie
 *   响应 jc.b()：code 为空则 ct.c(respondData) 解外层，取内层 respondData，再 AES 解一次
 *   解密 key：登录前三步 → watchImei；登录后 → encryToken
 *
 * ★ 这些请求全部直连**比亚迪官方服务器**，与用户自己的服务器无关 —— 蓝牙链路完全不经云端。
 */
class WatchApiClient(
    var watchImei: String = newWatchImei(),
    private val watchModel: String = "WATCH",
    private val watchBrand: String = "byd",
    private val watchName: String = "WATCH",
    private val device: Map<String, String>? = null,
    timeoutSec: Long = 25L
) {

    companion object {
        private const val TAG = "WatchApiClient"

        const val BASE = "https://dilinkwatchapp-cn.byd.auto/"
        const val P_CREATE_QR = "watch/watchApp/login/watchLogin/createQrCode"
        const val P_TIME = "watch/watchApp/login/watchLogin/getServerCurrentTime"
        const val P_QR_STATUS = "watch/watchApp/login/watchLogin/getQRCodeStatus"
        const val P_TOKEN = "watch/watchApp/login/watchLogin/getToken"
        const val P_VEHICLE = "watch/watchApp/login/watchLogin/getVehicleInfo"
        const val P_BLUE = "watch/discern/bluetooth/getWatchBlueInfo"

        /* ★★★ 3.26.119（2026-12-02 用户实证）：车辆位置端点。
           之前误判"watch 域无位置接口"是只扫了手表 App dex 的结论；主 App
           `com.byd.aeri.caranywhere` dex 里确有一整组 vehicleInfo/gps 系列端点，
           按 watch 网关前缀直发 `watch/vehicleInfo/gps/locationRequestService`
           **实测返回 code=0 + latitude/longitude/gpsTimeStamp**（合肥坐标实证）。
           inner 只需 vin，纯只读查询（不像 vehicleRealTimeRequest 会触发上报）。 */
        const val P_GPS_LOCATION = "watch/vehicleInfo/gps/locationRequestService"

        /* ★ 3.15.111：watch 域车况 / 云控端点（共 12 端点）。 */
        const val P_RT_REQ = "watch/vehicleInfo/vehicle/vehicleRealTimeRequest"
        const val P_RT_RES = "watch/vehicleInfo/vehicle/vehicleRealTimeResult"
        const val P_STATUS_NOW = "watch/control/rc/getStatusNow"
        const val P_AWAKE = "watch/control/rc/remoteAwakeRequest"
        const val P_CONTROL = "watch/control/rc/remoteControl"
        const val P_CONTROL_RESULT = "watch/control/rc/remoteControlResult"

        /* ★★★ 3.24.37：预约充电端点（用户「预约充电。账户登录的能用，扫码的肯定也能用。」）。
           依据：BYD 海外 App（dilinkappoversea-eu）DEX 静态字符串实证 —— smartCharge 端点族
           （saveOrUpdate / homePage / changeResult / changeChargeStatue）路径与国内账户域
           **完全一致**（BYD-re 仓库 URLs.md）。watch 域其它 control 类端点也全走
           watch/control/... 前缀 ⇒ 按同族规律补 watch/ 前缀直发。
           watch 域是否真收这些请求未经实机验证 —— 云端不认时 business() 抛 WatchApiError，
           上层如实报错当探测（与 CMD_TYPE 候选指令同一口径）。 */
        const val P_SMART_SAVE = "watch/control/smartCharge/saveOrUpdate"
        const val P_SMART_RESULT = "watch/control/smartCharge/changeResult"
        const val P_SMART_HOME = "watch/control/smartCharge/homePage"

        /* ★★★ 3.24.53（用户「我是扫码版本，要用扫码打通预约充电」）：
           **上面三个 P_SMART_* 很可能云端根本没有。** 铁证 = 原厂手表端
           `com.byd.revolution.watchkitapp 2.6.0 (470)`（正好就是本客户端模拟的版本，
           WATCH_APP_VERSION=470）的全量注册表扫描：
             · watch 域端点**只有 4 个**：getStatusNow / remoteAwakeRequest /
               remoteControl / remoteControlResult（就是上面 P_STATUS_NOW 那一组）；
             · `smartCharge` 0 次、`saveOrUpdate` 0 次、`homePage` 0 次；
             · 中文串「预约」0 次、「预约充电」0 次（「充电」7 次、「空调」19 次）。
           ⇒ 手表端**没有预约功能**，3.24.37 按"加个 watch/ 前缀"补的三个端点是推测，不是实证。
           所以再补一个**只读**探针：rc 族已实证存在，按同族规律试列表接口。
           它成不成都只影响日志，不影响页面主流程。 */
        const val P_BOOKING_LIST = "watch/control/rc/getBookingList"

        const val WATCH_APP_VERSION = "470"
        const val WATCH_OS = "ANDROID"

        /** 对齐 zd.b()：32 个随机字节 → Base64（Java NO_WRAP）。不是真机 IMEI。 */
        fun newWatchImei(): String {
            val b = ByteArray(32)
            SecureRandom().nextBytes(b)
            return Base64.encodeToString(b, Base64.NO_WRAP)
        }

        /** 对齐 s3.m()：null → 空串。 */
        fun s3AppVersion(v: Any?): String = if (v == null) "" else v.toString()
    }

    /* ★★★ 3.20.10（用户 2026-10-25「云端操作什么都是未回执？」，附 diag-20261025-020447）：
       **把 HTTP 原始响应接进诊断日志** —— 这是纯探针，不改任何行为。

       为什么必须补：`verboseLog` 从 3.15.x 引入起**全仓没有一处赋值**（grep 只有定义 + 调用），
       于是 `post()`（本文件 :152）那句 `[<- xxx] HTTP 200 {...}` 一条都没落到诊断包里。
       诊断包里能看到的只有 `WatchCloud` 的归约结果 `{}`，而 `{}` 有两种成因分不开：
         · 云端只回 `{code:0}`（受理语义，本来就没有执行状态）→ 那就只能改文案；
         · 云端回了数据但字段名不是 `respondData`（例如 `data`）→ 那是我们的解析 bug，能修。
       diag-20261025-020447 里 14 条云控全部是 `响应无流水号：{}`、0 次轮询、0 次车端确认，
       **正是因为缺这一条 raw，才无法定性**。
       ⚠ 单条已被 `post()` 截到 200 字符，车况 10s 一次 → 日志量可控（AppLog 有环形上限）。 */
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(timeoutSec, TimeUnit.SECONDS)
        .readTimeout(timeoutSec, TimeUnit.SECONDS)
        .writeTimeout(timeoutSec, TimeUnit.SECONDS)
        .build()

    // ── 会话态 ──
    var timeBase: Long = 0L
    var signToken: String? = null
    var encryToken: String? = null
    var appChannel: String? = null
    var identifier: String? = null
    var identifierType: String? = null
    var objective: String? = null
    var vehicleBrand: String? = null
    var appVersion: String? = WATCH_APP_VERSION
    /** ★ 实测：登录后 softType 必须是 "0"（空串会返回 code=273 参数格式错误）。 */
    var softType: String? = "0"
    var terminalType: String? = null

    /** ★ 3.15.111：云控口令 —— getToken 响应 passWord 字段（云端下发，不是用户输入）。 */
    var passWord: String? = null

    /** getToken 响应 support 字段（vehicleRealTimeResult 要原样回带）。 */
    var support: String? = null

    var verboseLog: ((String) -> Unit)? = null

    /* ★★★ 3.20.10：把 HTTP 原始响应接进诊断日志（纯探针，不改行为）。
       为什么必须补：`verboseLog` 从 3.15.x 引入起**全仓没有一处赋值**（grep 只有定义 + 调用），
       于是 `post()` 那句 `[<- xxx] HTTP 200 {...}` 一条都没落到诊断包里 ——
       诊断包里能看到的只有 `WatchCloud` 的归约结果 `{}`，而 `{}` 有两种成因分不开：
         · 云端只回 `{code:0}`（受理语义，本来就没有执行状态）→ 只能改文案；
         · 云端回了数据但字段名不是 `respondData`（例如 `data`）→ 那是解析 bug，能修。
       diag-20261025-020447：14 条云控全是 `响应无流水号：{}`、0 次轮询、0 次车端确认，
       正是缺这一条 raw 才无法定性。
       ⚠ 必须在 `verboseLog` 声明之后（Kotlin 不允许 init 里给后面的属性赋值）。
       ⚠ 单条已被 `post()` 截到 200 字符，日志量可控（AppLog 有环形上限）。 */
    init {
        verboseLog = { s ->
            try { com.qinl.car.pub.AppLog.add("[WatchApi] $s") } catch (_: Throwable) {}
        }
    }

    private fun log(s: String) {
        Log.i(TAG, s)
        try { verboseLog?.invoke(s) } catch (_: Throwable) {}
    }

    /** 注入扫码一次得到的凭据 → 之后免扫码。 */
    fun setSession(
        signToken: String? = null, encryToken: String? = null, watchImei: String? = null,
        appChannel: String? = null, identifier: String? = null, identifierType: String? = null,
        objective: String? = null, vehicleBrand: String? = null, timeBase: Long? = null,
        appVersion: String? = null, softType: String? = null, terminalType: String? = null,
        passWord: String? = null, support: String? = null
    ): WatchApiClient {
        if (!signToken.isNullOrBlank()) this.signToken = signToken
        if (!encryToken.isNullOrBlank()) this.encryToken = encryToken
        if (!watchImei.isNullOrBlank()) this.watchImei = watchImei
        if (!appChannel.isNullOrBlank()) this.appChannel = appChannel
        if (!identifier.isNullOrBlank()) this.identifier = identifier
        if (!identifierType.isNullOrBlank()) this.identifierType = identifierType
        if (!objective.isNullOrBlank()) this.objective = objective
        if (!vehicleBrand.isNullOrBlank()) this.vehicleBrand = vehicleBrand
        if (timeBase != null) this.timeBase = timeBase
        // ★ 0 是合法值，必须用 != null 判断，不能用 isNullOrBlank
        if (appVersion != null) this.appVersion = appVersion.toString()
        if (softType != null) this.softType = softType.toString()
        if (terminalType != null) this.terminalType = terminalType.toString()
        if (!passWord.isNullOrBlank()) this.passWord = passWord
        if (!support.isNullOrBlank()) this.support = support
        return this
    }

    // ───────────────────────── 底层 HTTP ─────────────────────────

    private fun reqTs(): String = (timeBase + System.currentTimeMillis()).toString()

    private fun post(path: String, bodyJson: String, serviceTime: String? = null): String {
        val inner = WatchChan.b(bodyJson, "F", device, serviceTime)
        val outer = WatchPy.obj("request" to inner)
        val url = BASE + path
        val req = Request.Builder().url(url)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .addHeader("X-Request-id", "android-" + UUID.randomUUID())
            .addHeader("User-Agent", "okhttp/4.9.1")
            .post(outer.toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            log("[<- ${path.substringAfterLast('/')}] HTTP ${r.code} ${text.take(200)}")
            return text
        }
    }

    private fun safeJson(s: String): JSONObject? =
        try { JSONObject(s.ifBlank { "{}" }) } catch (_: Throwable) { null }

    /** 对齐 jc.b()：code 为空时 ct.c(respondData) 解外层，取内层 respondData/response。 */
    private fun unwrap(raw: String): JSONObject {
        val res = safeJson(raw) ?: return JSONObject().apply {
            put("code", "bad_json"); put("message", raw.take(300))
        }
        val code = res.opt("code")
        val hasCode = code != null && code.toString().isNotEmpty()
        val rdOuter = firstStr(res, listOf("respondData", "response"))
        if (hasCode || rdOuter.isNullOrEmpty()) return res
        val innerTxt = try { WatchChan.c(rdOuter) } catch (t: Throwable) {
            log("解外层失败：${t.message}"); return res
        }
        if (innerTxt.isEmpty()) return res
        val inner = safeJson(innerTxt) ?: return res
        val out = JSONObject(inner.toString())
        val rdIn = firstStr(inner, listOf("respondData", "response"))
        if (!rdIn.isNullOrEmpty()) out.put("respondData", rdIn)
        return out
    }

    /** 解出业务 JSON。失败抛 WatchApiError。 */
    private fun business(raw: String, aesKey: String): JSONObject {
        val res = unwrap(raw)
        val code = res.opt("code")
        if (code != null && code.toString().isNotEmpty() && code.toString() != "0") {
            /* ★ 3.24.16：9002/9003 = 扫码线登录失效。光写日志不够 —— 用户看不到，
               会以为云端还能用，而实际上锁车复核、自动解锁兜底全靠它。
               这里登记给界面，由 WatchCloud.loginLostJson() 交给前端显示红条。 */
            val cs = code.toString()
            if (cs == "9002" || cs == "9003") {
                try {
                    com.qinl.car.pub.cloud.WatchCloud.markLoginLost(cs, res.optString("message"))
                } catch (_: Throwable) {}
            }
            throw WatchApiError("code=${code} message=${res.optString("message")}")
        }
        /* ★ 3.24.16：任何一次成功响应都说明会话是好的 ⇒ 撤销登录失效提示（内部只在有过提示时动）。 */
        try { com.qinl.car.pub.cloud.WatchCloud.clearLoginLost() } catch (_: Throwable) {}
        val rd = firstStr(res, listOf("respondData"))
        if (rd.isNullOrEmpty()) {
            // ★★★ 3.20.10：**无 respondData 时把原始响应记下来** —— 否则上层只拿到一个 `{}`，
            //   「云端只回 code=0（受理）」和「字段名不是 respondData」两种成因永远分不开。
            //   顶层字段全在里面（code / message / data …），一眼能定性。
            com.qinl.car.pub.AppLog.add(
                "[WatchApi] ⚠ 响应无 respondData 字段 → 原始=" + res.toString().take(300)
            )
            return JSONObject()
        }
        val plain = WatchCipher.aes256CbcDecryptBase64Key(rd, aesKey)
        val json = safeJson(plain) ?: JSONObject().put("_raw", plain)
        // ★ 3.26.117 车型图：任何一次成功解密的车况 JSON 都顺手探测车型图 URL，
        //   命中后交给 CarImageStore 去重持久化，桌面小组件下次渲染即可显示白色 SUV。
        probeCarImage(json)
        return json
    }

    /** 车型图 URL 去重（同一 URL 不重复写盘）。 */
    private var lastHitUrl: String = ""

    /** ★ 诊断增强：标记当前 business() 调用的来源接口，vehicleInfo/watchBlueInfo 落盘独立文件。
     *  纯诊断用，不参与任何业务/显示逻辑。 */
    @Volatile
    private var probeSource: String = ""

    /** 从车况 JSON 抽取并持久化车型图 URL（复刻官方 3.26.117 probeCarImage）。 */
    private fun probeCarImage(json: JSONObject) {
        try {
            // ★ 3.26.116-diag：把每次成功解密的车况 JSON 原文落盘，供诊断导出带走。
            //   以前只在内存里走一圈就丢，用户想看「车型图 URL 到底在不在 JSON 里」时无据可查。
            dumpProbeJson(json)

            val url = com.qinl.car.pub.CarImageStore.extract(json, 8)
            if (url.isEmpty()) {
                // 未命中也要留证据：列出 JSON 里所有疑似图片字段，便于人工判断字段名。
                com.qinl.car.pub.AppLog.add("[车型图] 抽取未命中；疑似图片字段=" + probeImgKeys(json))
                // ★ 老配对补图：本地无图时补拉一次 vehicleInfo（一次性 guard，绝不每次车况都拉）
                backfillCarImageOnce()
                return
            }
            com.qinl.car.pub.AppLog.add("[车型图] 命中 URL=" + url.take(180))
            if (url == lastHitUrl) return
            lastHitUrl = url
            val modelFp = try { com.qinl.car.pub.CredentialManager.get("car_model", "").trim() } catch (_: Throwable) { "" }
            com.qinl.car.pub.CarImageStore.persist(url, modelFp, false)
        } catch (_: Throwable) {}
    }

    /** ★★★ 老配对补图（用户 2026-12-06「本地没有这个的时候才调用一次就好，不要每次车况都拿」）：
     *  117 原生在扫码/静默刷新的 fetchKeyMaterial 里调 getVehicleInfo 拿车型图 URL；
     *  老配对用户 plate/model 都已存在 → WatchCloud.persistPlateModel 的 digPlateModel 不触发
     *  → getVehicleInfo 从不调用 → 车型图永远进不来。这里在「车况 JSON 抽取未命中」时补一次。
     *
     *  三条 guard 严守「只一次、不是每次车况都拿」：
     *   ① 本地已有图（CarImageStore.get() 非空）→ 直接返回；
     *   ② 进程级 backfillTried 已置位 → 直接返回（无论上次成没成，本次开机不再试）；
     *   ③ 先置位再发请求 → 防止 vehicleInfo() 自身响应又走 business→probeCarImage 递归补拉。
     *  触发点落在 probeCarImage 的「未命中」分支：车况里没图才补，命中了什么都不做。 */
    private fun backfillCarImageOnce() {
        val store = com.qinl.car.pub.CarImageStore
        try {
            if (store.get().isNotEmpty()) return          // ① 本地已有图
            if (store.backfillTried) return                // ② 本次进程已试过
            // ③ 扫码阶段还没 encryToken，vehicleInfo() 必失败 —— 此时不置位，
            //    等登录后有 token 的车况响应再补（否则白费那唯一一次机会）。
            if (encryToken.isNullOrEmpty()) return
            store.backfillTried = true                     // ④ 先置位，防递归
            log("车型图本地无图 → 一次性补拉 vehicleInfo（老配对补图）")
            // 响应经 business() → probeCarImage() 自动抽取持久化；此处只需触发一次。
            val v = vehicleInfo()
            com.qinl.car.pub.AppLog.add(
                "[车型图] 补拉 vehicleInfo 完成；命中=" +
                    (store.get().ifEmpty { "（仍未命中；候选=" + probeImgKeys(v) + "）" })
            )
        } catch (t: Throwable) {
            com.qinl.car.pub.AppLog.add("[车型图] 补拉 vehicleInfo 失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** 落盘 JSON 原文到 filesDir（供诊断导出）。
     *  ★ 诊断增强：vehicleInfo/watchBlueInfo 各写独立文件，不再被后续车况/空调响应覆盖；
     *  其余仍写 vehicle_probe.json（保持既有行为）。纯诊断用，不参与业务/显示逻辑。 */
    private fun dumpProbeJson(json: JSONObject) {
        try {
            val ctx = com.qinl.car.pub.QinlApp.Companion.appContext ?: return
            val txt = json.toString(2)
            val name = when (probeSource) {
                "vehicleInfo" -> "probe_vehicleInfo.json"
                "watchBlueInfo" -> "probe_watchBlueInfo.json"
                else -> "vehicle_probe.json"
            }
            java.io.File(ctx.filesDir, name).writeText(txt, Charsets.UTF_8)
        } catch (_: Throwable) {}
    }

    /** 列出 JSON 里所有 key/value 像图片 URL 的字段（前 20 个），作为抽取未命中时的证据。 */
    private fun probeImgKeys(node: Any?, depth: Int = 0): String {
        if (node == null || depth > 8) return ""
        val out = ArrayList<String>()
        fun looksImg(s: String): Boolean =
            s.contains("http", true) && (s.contains(".jpg", true) || s.contains(".png", true)
                || s.contains(".jpeg", true) || s.contains(".webp", true) || s.contains("image", true)
                || s.contains("pic", true) || s.contains("car", true))
        fun walk(n: Any?, d: Int) {
            if (n == null || d > 8 || out.size >= 20) return
            when (n) {
                is JSONObject -> {
                    val it = n.keys()
                    while (it.hasNext()) {
                        val k = it.next() ?: continue
                        val v = n.opt(k)
                        if (v is String && looksImg(v)) {
                            out.add("$k=${v.take(140)}")
                        } else walk(v, d + 1)
                    }
                }
                is org.json.JSONArray -> {
                    for (i in 0 until n.length()) walk(n.opt(i), d + 1)
                }
            }
        }
        walk(node, depth)
        return if (out.isEmpty()) "（无 http 图片字段）" else out.joinToString(" | ")
    }

    private fun firstStr(o: JSONObject, keys: List<String>): String? {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.opt(k) ?: continue
            if (v is String && v.isNotEmpty()) return v
        }
        return null
    }

    // ───────────────────────── body 组装 ─────────────────────────

    /** 对齐 s30.a.f(treeMap)：h6.a()/h6.d() 用的**裸 JSON**（无 encryData 包装）。 */
    private fun bodyWatchInfo(extra: Map<String, String>? = null): String {
        val tm = LinkedHashMap<String, String>()
        tm["watchImei"] = watchImei
        tm["watchModel"] = watchModel
        tm["watchBrand"] = watchBrand
        tm["watchName"] = watchName
        tm["reqTimestamp"] = reqTs()
        tm["watchAppVersion"] = WATCH_APP_VERSION
        tm["watchOs"] = WATCH_OS
        extra?.let { tm.putAll(it) }
        tm["sign"] = WatchCipher.buildWatchSign(tm, watchImei)
        return WatchPy.value(tm)
    }

    /** 对齐 s3.b()（withIdentity=true）与 s3.c()（false）。 */
    private fun bodyParams(
        innerMap: Map<String, String>,
        encKey: String,
        signKey: String,
        withIdentity: Boolean = true,
        withAppChannel: Boolean = true
    ): String {
        val encryData = WatchCipher.aes256CbcEncryptBase64Key(WatchPy.value(innerMap), encKey)
        val ts = reqTs()
        val body = LinkedHashMap<String, String>()
        body["encryData"] = encryData
        body["reqTimestamp"] = ts
        body["watchImei"] = watchImei

        val signMap = LinkedHashMap<String, String>(innerMap)
        signMap["watchImei"] = watchImei
        signMap["reqTimestamp"] = ts
        if (withIdentity) {
            signMap["identifierType"] = WatchPy.s(identifierType)
            signMap["objective"] = WatchPy.s(objective)
            signMap["identifier"] = WatchPy.s(identifier)
            signMap["appChannel"] = WatchPy.s(appChannel)
            signMap["vehicleBrand"] = WatchPy.s(vehicleBrand)
        } else if (withAppChannel) {
            signMap["appChannel"] = WatchPy.s(appChannel)
        }
        body["sign"] = WatchCipher.buildWatchSign(signMap, signKey)

        // 对齐 ParamsBean.toJsonString()：Gson 省略 null，非 null 一律输出（含 "0"）
        if (withIdentity) {
            val pairs = listOf(
                "identifier" to identifier, "identifierType" to identifierType,
                "objective" to objective, "vehicleBrand" to vehicleBrand,
                "appChannel" to appChannel
            )
            for ((k, v) in pairs) if (v != null) body[k] = WatchPy.s(v)
        } else if (withAppChannel && appChannel != null) {
            body["appChannel"] = WatchPy.s(appChannel)
        }
        return WatchPy.value(body)
    }

    private fun bodyLoginParams(): String {
        val inner = LinkedHashMap<String, String>()
        inner["appVersion"] = s3AppVersion(appVersion)
        inner["softType"] = s3AppVersion(softType)
        val tt = terminalType
        if (tt != null && tt.trim().isNotEmpty()) inner["terminalType"] = tt
        val key = signToken ?: watchImei
        return bodyParams(inner, encryToken ?: "", key, withIdentity = true)
    }

    /**
     * ★ 3.15.111：登录态 body（watch 域车况/云控 6 端点共用）。
     * 对齐官方 ParamsBuilder.buildLoginParams(rawParams, token)：encryData 内层 = 调用方
     * 原始入参**原样**（vehicleRealTime 就是 vin/energyType/version/tboxVersion 四个，
     * 不带 appVersion/softType —— 那两个只在 getVehicleInfo 的 inner 里，已实测确认）。
     */
    private fun loginBody(inner: Map<String, String>): String {
        val key = signToken ?: watchImei
        return bodyParams(inner, encryToken ?: "", key, withIdentity = true)
    }

    // ───────────────────────── ① 校时 ─────────────────────────

    fun serverTime(): JSONObject? {
        val body = bodyWatchInfo(linkedMapOf("objective" to "", "identifier" to ""))
        val raw = post(P_TIME, body)
        val res = unwrap(raw)
        val rd = firstStr(res, listOf("respondData")) ?: return null
        val obj = safeJson(WatchCipher.aes256CbcDecryptBase64Key(rd, watchImei)) ?: return null
        val serverTime = obj.optString("serverTime", "0").toLongOrNull() ?: 0L
        val timeSpan = obj.optString("timeSpan", "0").toLongOrNull() ?: 0L
        if (serverTime != 0L) {
            var diff = serverTime - System.currentTimeMillis()
            if (kotlin.math.abs(diff) <= timeSpan) diff = 0L
            timeBase = diff
        }
        log("校时 serverTime=$serverTime timeSpan=$timeSpan offset=${timeBase}ms")
        return obj
    }

    // ───────────────────────── ② 扫码三步 ─────────────────────────

    /** 生成二维码，返回 dict（含 uuid / qrCode 等）。 */
    fun createQrCode(): JSONObject {
        val body = bodyWatchInfo()
        return business(post(P_CREATE_QR, body), watchImei)
    }

    /** 轮询扫码状态（登录成功后含 appChannel / codeStatus）。 */
    fun qrCodeStatus(qrUuid: String): JSONObject {
        val body = bodyParams(linkedMapOf("uuid" to qrUuid), watchImei, watchImei,
            withIdentity = false, withAppChannel = false)
        val st = business(post(P_QR_STATUS, body), watchImei)
        val ch = st.optString("appChannel", "")
        if (ch.isNotEmpty()) appChannel = ch
        return st
    }

    /** 用 uuid 换 TokenInfoBean（内部自动填充 signToken/encryToken）。 */
    fun getToken(qrUuid: String): JSONObject {
        val body = bodyParams(linkedMapOf("uuid" to qrUuid), watchImei, watchImei,
            withIdentity = false, withAppChannel = true)
        val info = business(post(P_TOKEN, body), watchImei)
        // ★ 必须用 opt 判 null：identifierType/terminalType 的合法值是 0（不是假值）
        info.optString("signToken", "").takeIf { it.isNotEmpty() }?.let { signToken = it }
        info.optString("encryToken", "").takeIf { it.isNotEmpty() }?.let { encryToken = it }
        info.optString("appChannel", "").takeIf { it.isNotEmpty() }?.let { appChannel = it }
        info.optString("identifier", "").takeIf { it.isNotEmpty() }?.let { identifier = it }
        info.optString("identifierType", "").takeIf { it.isNotEmpty() }?.let { identifierType = it }
        info.optString("objective", "").takeIf { it.isNotEmpty() }?.let { objective = it }
        info.optString("vehicleBrand", "").takeIf { it.isNotEmpty() }?.let { vehicleBrand = it }
        info.optString("appVersion", "").takeIf { it.isNotEmpty() }?.let { appVersion = it }
        info.optString("softType", "").takeIf { it.isNotEmpty() }?.let { softType = it }
        info.optString("terminalType", "").takeIf { it.isNotEmpty() }?.let { terminalType = it }
        // ★ 3.15.111：passWord = 云控口令（remoteControl 的 commandPwd 来源，云端下发）；
        //   support 原样存，vehicleRealTimeResult 要回带。
        info.optString("passWord", "").takeIf { it.isNotEmpty() }?.let { passWord = it }
        info.optString("support", "").takeIf { it.isNotEmpty() }?.let { support = it }
        return info
    }

    // ───────────────────────── ③ 登录后两步 ─────────────────────────

    private fun requireToken() {
        if (encryToken.isNullOrEmpty()) throw WatchApiError("缺 encryToken：请先 getToken() 或 setSession()")
    }

    fun vehicleInfo(): JSONObject {
        requireToken()
        probeSource = "vehicleInfo"
        try {
            return business(post(P_VEHICLE, bodyLoginParams()), encryToken!!)
        } finally {
            probeSource = ""
        }
    }

    /** ★★ 拿蓝牙数字钥匙 dk。返回 dk / empowerBluetoothKeyNo / blueToothPassword / vin … */
    fun watchBlueInfo(): JSONObject {
        requireToken()
        probeSource = "watchBlueInfo"
        try {
            return business(post(P_BLUE, bodyLoginParams()), encryToken!!)
        } finally {
            probeSource = ""
        }
    }

    // ───────────────────────── ④ 车况 / 云控（3.15.111 新增） ─────────────────────────
    //
    //  时序（watch 域）：
    //   ① vehicleRealTimeRequest  → 拿 requestSerial（车况轮询与云控共用同一串号）
    //   ② vehicleRealTimeResult   → 同 serial 轮询，time==0 = 车机还没推上来（1.2s 后重试）
    //   ③ remoteAwakeRequest      → 云控前唤醒车机（内层仅 vin）
    //   ④ remoteControl           → 下发（commandPwd = getToken 响应 passWord，云下发）
    //   ⑤ remoteControlResult     → 同 uuid 轮询，明文含 "res":2 = 成功 / "res":3 = 车端拒绝
    //   ⑥ getStatusNow            → 空调/座舱快照（内层仅 vin）

    /** ① 触发车况。响应即 AutoStatusChargeData（含 requestSerial）。 */
    fun vehicleRealTimeRequest(
        vin: String, energyType: String, version: String, tboxVersion: String
    ): JSONObject {
        requireToken()
        val inner = linkedMapOf(
            "vin" to vin, "energyType" to energyType,
            "version" to version, "tboxVersion" to tboxVersion
        )
        return business(post(P_RT_REQ, loginBody(inner)), encryToken!!)
    }

    /** ② 轮询车况结果（requestSerial 用 ① 的返回值）。time==0/null ⇒ 还没推上来。 */
    fun vehicleRealTimeResult(
        vin: String, energyType: String, tboxVersion: String,
        requestSerial: String, version: String, support: String
    ): JSONObject {
        requireToken()
        val inner = linkedMapOf(
            "vin" to vin, "energyType" to energyType, "tboxVersion" to tboxVersion,
            "requestSerial" to requestSerial, "version" to version, "support" to support
        )
        val raw = post(P_RT_RES, loginBody(inner))
        /* ★★★ 3.26.121（2026-12-05）：29 的**响应体**必须读，不能直接当空。
           用户假设（很可能成立）：云端保存的是「车况最后一次变化」的快照 ——
           车机每变一次就推一次，没有新变化时回 code=29 + 那一份快照。
           如果 29 的 respondData 真带着数据且 time 晚于锁车时刻，那它就是当前真值，
           直接能判锁，不用干等车机下次上报（本次实测要 12 秒）。

           旧实现（3.26.119）在 business() 里 code!=0 就抛异常，respondData
           连解密都没做 —— 「29 有没有数据」这个问题从来没被看过一眼。

           现在的分层：
             · 29 + 能解出 time>0 的数据  → 原样返回，交给上层 [WatchCloud.brief]
               的新鲜度闸（time 早于 minTimeMs 一律丢弃）判，绝不误用旧快照；
             · 29 + 没有 respondData / 解不出 → 回 time=0，维持「继续轮询」。 */
        val res29 = unwrap(raw)
        if ((res29.opt("code")?.toString() ?: "") == "29") {
            val rd = firstStr(res29, listOf("respondData"))
            val snap = if (rd.isNullOrEmpty()) null else try {
                safeJson(WatchCipher.aes256CbcDecryptBase64Key(rd, encryToken!!))
            } catch (t: Throwable) {
                com.qinl.car.pub.AppLog.add("[WatchApi] code=29 带 respondData 但解密失败：${t.message}")
                null
            }
            val t = snap?.optLong("time", 0L) ?: 0L
            return if (snap != null && t > 0L) {
                com.qinl.car.pub.AppLog.add(
                    "[WatchApi] code=29 **带快照**：time=$t 字段=${snap.length()} " +
                        "（新鲜度交上层闸门判，不会被当新数据误用）"
                )
                snap
            } else {
                com.qinl.car.pub.AppLog.add(
                    if (rd.isNullOrEmpty())
                        "[WatchApi] code=29 且**无 respondData** → 服务端确实没给数据，继续轮询"
                    else
                        "[WatchApi] code=29 带 respondData 但内容无 time（${snap?.length() ?: 0} 字段）→ 继续轮询"
                )
                JSONObject().put("time", 0)
            }
        }
        return business(raw, encryToken!!)
    }

    /** ⑥ 空调/座舱快照（getStatusNow）。 */
    fun statusNow(vin: String): JSONObject {
        requireToken()
        return business(post(P_STATUS_NOW, loginBody(linkedMapOf("vin" to vin))), encryToken!!)
    }

    /** 车辆位置（只读）：内层仅 vin，返回 latitude/longitude/gpsTimeStamp/onlineStatus。 */
    fun vehicleLocation(vin: String): JSONObject {
        requireToken()
        return business(post(P_GPS_LOCATION, loginBody(linkedMapOf("vin" to vin))), encryToken!!)
    }

    /** ③ 唤醒车机（remoteAwakeRequest，内层仅 vin）。 */
    fun remoteAwake(vin: String): JSONObject {
        requireToken()
        return business(post(P_AWAKE, loginBody(linkedMapOf("vin" to vin))), encryToken!!)
    }

    /* ★★★ 3.24.37：预约充电三端点（watch 域直发，字段与账户域 BydCar.saveChargingSchedule
       同源：startChargeTime / endChargeTime / chargeWay / status / timeZone）。
       响应形态未实机验证 —— saveOrUpdate 受理后若回了 requestSerial/uuid，上层拿它去
       轮询 [smartChargeResult]（res=2 成功，同账户域判定）；没回串号则按受理上报。 */
    fun smartChargeSave(vin: String, fields: Map<String, String>): JSONObject {
        requireToken()
        val inner = LinkedHashMap<String, String>()
        inner["vin"] = vin
        inner.putAll(fields)
        return business(post(P_SMART_SAVE, loginBody(inner)), encryToken!!)
    }

    /** changeResult 轮询一条（requestSerial = saveOrUpdate 响应里的串号）。 */
    fun smartChargeResult(vin: String, requestSerial: String): JSONObject {
        requireToken()
        return business(post(P_SMART_RESULT,
            loginBody(linkedMapOf("vin" to vin, "requestSerial" to requestSerial))), encryToken!!)
    }

    /** 读预约充电计划 + 实时充电状态（homePage，smartChargeDto / smartJourneyDto）。 */
    fun smartChargeHome(vin: String): JSONObject {
        requireToken()
        return business(post(P_SMART_HOME, loginBody(linkedMapOf("vin" to vin))), encryToken!!)
    }

    /**
     * ★ 3.24.53：**只读探针** —— watch 域有没有预约列表端点。
     * 失败会把云端的 code/message 原样抛成 WatchApiError，上层记日志当探测结果。
     */
    fun bookingList(vin: String): JSONObject {
        requireToken()
        return business(post(P_BOOKING_LIST, loginBody(linkedMapOf("vin" to vin))), encryToken!!)
    }

    /**
     * ④ 下发云控。
     * @param commandType OPENDOOR(解锁) / LOCKDOOR(锁门) / CLOSEAIR(熄火)
     * @param requestSerial 最近一次 vehicleRealTimeRequest 的串号
     * @param commandPwd getToken 响应 passWord（云下发；缺失时云端会拒）
     * @param controlParamsMap 控制参数 JSON（门锁/熄火 = 全 0 map，见 WatchCloud.ZERO_PARAMS）
     * @return 响应里的 uuid（= ⑤ 轮询用的 requestSerial）
     */
    fun remoteControl(
        vin: String, tboxVersion: String, requestSerial: String, autoType: String,
        commandPwd: String, commandType: String, controlParamsMap: String,
        version: String, deviceType: String = "0"
    ): JSONObject {
        requireToken()
        val inner = linkedMapOf(
            "vin" to vin,
            "tboxVersion" to tboxVersion,
            "requestSerial" to requestSerial,
            "autoType" to autoType,
            "commandPwd" to commandPwd,
            "commandType" to commandType,
            "controlParamsMap" to controlParamsMap,
            "source" to "watch",
            "version" to version,
            "deviceType" to deviceType
        )
        return business(post(P_CONTROL, loginBody(inner)), encryToken!!)
    }

    /**
     * ⑤ 轮询云控结果。返回**解密后的明文**（调用方判定）：
     *   含 `"res":2` = 成功；`"res":3` = 车端执行失败；其余 = 还没出结果（等 1.5s 重试）。
     *   刻意不走 [business] 的 JSON 强制解析 —— 判定是明文 contains，不是结构解析。
     */
    fun remoteControlResultPlain(
        vin: String, tboxVersion: String, requestSerial: String,
        commandType: String, version: String
    ): String {
        requireToken()
        val inner = linkedMapOf(
            "vin" to vin,
            "tboxVersion" to tboxVersion,
            "requestSerial" to requestSerial,
            "commandType" to commandType,
            "version" to version,
            "source" to "watch",
            "deviceType" to "0"
        )
        val res = unwrap(post(P_CONTROL_RESULT, loginBody(inner)))
        val code = res.opt("code")
        if (code != null && code.toString().isNotEmpty() && code.toString() != "0") {
            // ★ 3.24.16：同一套登录失效登记（见 business()）
            val cs = code.toString()
            if (cs == "9002" || cs == "9003") {
                try {
                    com.qinl.car.pub.cloud.WatchCloud.markLoginLost(cs, res.optString("message"))
                } catch (_: Throwable) {}
            }
            throw WatchApiError("code=$code message=${res.optString("message")}")
        }
        try { com.qinl.car.pub.cloud.WatchCloud.clearLoginLost() } catch (_: Throwable) {}
        val rd = firstStr(res, listOf("respondData")) ?: return ""
        return WatchCipher.aes256CbcDecryptBase64Key(rd, encryToken!!)
    }
}
