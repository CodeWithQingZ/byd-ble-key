package com.qinl.car.pub.cloud

import android.content.Context
import android.util.Log
import com.qinl.car.pub.CredentialManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * 比亚迪手表端登录 + 车辆信息客户端（对齐 HarmonyOS watchkit cloud/BydCloudClient.ets）。
 *
 * 完整时序（协议文档 §1.2）：
 *   ① timeSync      → 对时（失败不阻塞，偏移置 0）
 *   ② createQrCode   → 取 uuid（二维码身份）
 *   ③ 展示二维码      = QR_SCHEME_PREFIX + uuid
 *   ④ getQRCodeStatus→ 每 3s 轮询，直到 codeStatus 变化
 *   ⑤ getToken       → 换长期凭证（前置 appChannel 非空）
 *   ⑥ 车辆信息接口    → 拉 dk / bluetoothMacAddress / empowerBluetoothKeyNo
 *
 * ⚠ 请求字段名 / 响应字段名 / 公参 7 键 在文档里未逐字给出（只在鸿蒙工程 BydCloudClient.ets 里）。
 *   本文件把**所有字段名都抽成常量放在 F 对象里**，把**公参、未知附加键**放在 PARAMS 配置区，
 *   改一处即可校准，不用动逻辑。每步都会把「完整请求 URL + JSON 体 + 原始响应」打到日志，
 *   真机测试时直接看日志就能对照官方修正字段名。
 */
object WatchCloudClient {

    private const val TAG = "WatchCloudClient"

    /** 官方手表端域名（文档 §1.1，已实证）。 */
    const val BASE_URL = "https://dilinkwatchapp-cn.byd.auto/"

    /** 二维码内容前缀（文档 §1.3，已实证）。 */
    const val QR_SCHEME_PREFIX = "watchQRCode://yangwang=SEC_PRE"

    /** 轮询间隔（文档 §1.5）。 */
    const val POLL_INTERVAL_MS = 3000L

    // ════════════════════════════════════════════════════════════════════════════
    // ★★★ 所有请求字段名（对照 BydCloudClient.ets 校准）★★★
    //   文档已确认的：watchImei / reqTimestamp / appChannel / uuid / objective /
    //   appVersion / terminalType / softType。其余 公参 是推断，按 .ets 改。
    // ════════════════════════════════════════════════════════════════════════════
    object F {
        const val WATCH_IMEI = "watchImei"
        const val REQ_TIMESTAMP = "reqTimestamp"
        const val APP_CHANNEL = "appChannel"
        const val UUID = "uuid"
        const val OBJECTIVE = "objective"
        const val APP_VERSION = "appVersion"
        const val TERMINAL_TYPE = "terminalType"
        const val SOFT_TYPE = "softType"
        const val LANGUAGE = "language"
        const val TIME_ZONE = "timeZone"
        const val SIGN = "sign"
        const val ENCRY_DATA = "encryData"
        // —— 以下为 timeSync / createQrCode 平铺树里「文档未列名、推断」的附加键 ——
        const val DEVICE_TYPE = "deviceType"
        const val QR_TYPE = "qrType"
    }

    // ════════════════════════════════════════════════════════════════════════════
    // ★★★ 公参 / 设备标识（对照 BydCloudClient.ets 校准）★★★
    //   文档只说「公参 7 键」，具体 7 个未列。下面给了一套合理推断 + 设备默认，
    //   按 .ets 里真实 7 键替换即可。
    // ════════════════════════════════════════════════════════════════════════════
    /** 软件类型（推断）。官方若是别的串，改这里。 */
    const val SOFT_TYPE_VALUE = "android"
    /** 终端类型（推断）。 */
    const val TERMINAL_TYPE_VALUE = "phone"
    /** 语言（推断）。 */
    const val LANGUAGE_VALUE = "zh_CN"
    /** 时区（推断）。 */
    const val TIME_ZONE_VALUE = "Asia/Shanghai"
    /** App 版本（参与车辆信息业务体，文档已列）。 */
    const val APP_VERSION_VALUE = "1.0.0"
    /** timeSync 平铺树比 7 公参多的 2 个键（文档说 9 键）。★ 对照 .ets 改。 */
    val TIME_SYNC_EXTRA_KEYS = listOf(F.DEVICE_TYPE, F.QR_TYPE)
    /** createQrCode 平铺树比 7 公参多的 1 个键（文档说 8 键）。★ 对照 .ets 改。 */
    val CREATE_QR_EXTRA_KEYS = listOf(F.QR_TYPE)

    // —— 端点相对路径（文档 §1.2 已实证，勿改）——
    private const val PATH_TIME_SYNC = "watch/watchApp/login/watchLogin/getServerCurrentTime"
    private const val PATH_CREATE_QR = "watch/watchApp/login/watchLogin/createQrCode"
    private const val PATH_POLL = "watch/watchApp/login/watchLogin/getQRCodeStatus"
    private const val PATH_GET_TOKEN = "watch/watchApp/login/watchLogin/getToken"
    private const val PATH_VEHICLE = "watch/watchApp/login/watchLogin/getVehicleInfo" // ★ 车辆信息接口路径对照 .ets 校准

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 日志回调：真机测试时实时推到 UI。 */
    var onLog: ((String) -> Unit)? = null

    private fun log(s: String) {
        Log.i(TAG, s)
        onLog?.invoke(s)
    }

    /** 稳定的手表设备标识（文档 §1.8：watchImei 必须稳定，首次生成后持久化）。 */
    fun ensureWatchImei(context: Context): String {
        val saved = CredentialManager.get(CredentialManager.BLE_WATCH_IMEI, "").trim()
        if (saved.isNotEmpty()) return saved
        // random32B64() 等价：32 个 base64 字符（刚好 32 字节，可直接当 AES-256 密钥）。
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val rnd = SecureRandom()
        val sb = StringBuilder()
        repeat(32) { sb.append(chars[rnd.nextInt(chars.length)]) }
        val imei = sb.toString()
        CredentialManager.put(CredentialManager.BLE_WATCH_IMEI, imei)
        log("生成并持久化 watchImei=$imei")
        return imei
    }

    // ───────────────────────── 信封构造 ─────────────────────────

    /** 构造 7 公参（文档说车辆信息接口带「公参 7 键」）。★ 对照 .ets 的 7 个真实公参替换。 */
    private fun commonParams(watchImei: String, timestamp: Long, extras: Map<String, String>): MutableMap<String, String> {
        val m = mutableMapOf<String, String>()
        m[F.WATCH_IMEI] = watchImei
        m[F.REQ_TIMESTAMP] = timestamp.toString()
        m[F.SOFT_TYPE] = SOFT_TYPE_VALUE
        m[F.TERMINAL_TYPE] = TERMINAL_TYPE_VALUE
        m[F.LANGUAGE] = LANGUAGE_VALUE
        m[F.TIME_ZONE] = TIME_ZONE_VALUE
        m[F.APP_VERSION] = APP_VERSION_VALUE
        m.putAll(extras)
        return m
    }

    /**
     * 用信封打包一次请求：
     *   - flatParams：所有明文参数（公参 + 业务键）
     *   - bodyJson：业务体明文（无则 null），加密进 encryData
     *   - signKeys：进入签名树的键（签名树 = 这些键 + 结尾 password=<key>）
     *   - key：AES 密钥（pre-login=watchImei 字符串；车辆信息=encryToken）
     *   - passwordKey：签名串结尾 password= 的值（pre-login=watchImei；车辆信息=signToken）
     *   - encryKey：encryData 的 AES 密钥（车辆信息=encryToken；pre-login 阶段通常也用 watchImei）
     */
    private fun buildEnvelope(
        flatParams: Map<String, String>,
        bodyJson: String?,
        signKeys: List<String>,
        encryKey: String,
        passwordKey: String
    ): String {
        val key32 = CloudCrypto.prepareAesKey(encryKey)
        val encryData = if (bodyJson.isNullOrEmpty()) "" else CloudCrypto.aes256CbcEncryptHexUpper(bodyJson, key32)
        val signParams = flatParams.filterKeys { it in signKeys }
        val signStr = CloudCrypto.buildSignString(signParams, passwordKey)
        val sign = CloudCrypto.hmacSha256(signStr, CloudCrypto.prepareAesKey(passwordKey))

        val root = JSONObject()
        for ((k, v) in flatParams) root.put(k, v)
        root.put(F.ENCRY_DATA, encryData)
        root.put(F.SIGN, sign)
        return root.toString()
    }

    // ───────────────────────── 六个端点 ─────────────────────────

    /** ① 对时：返回 {offsetMs}（serverTime - localTime），失败返回 0（不阻塞）。 */
    suspend fun timeSync(watchImei: String): Long = withContext(Dispatchers.IO) {
        val ts = System.currentTimeMillis()
        val flat = commonParams(watchImei, ts, TIME_SYNC_EXTRA_KEYS.associateWith { "" })
        val json = buildEnvelope(flat, null, flat.keys.toList(), watchImei, watchImei)
        log("▶ timeSync 请求体：$json")
        val resp = post(PATH_TIME_SYNC, json)
        log("◀ timeSync 响应：$resp")
        // 服务器时间字段名未知（serverTime/timestamp/sysTime…），取常见名；取不到则偏移 0。
        val obj = safeJson(resp)
        val serverTime = listOf("serverTime", "timestamp", "sysTime", "time", "serverTimestamp")
            .firstNotNullOfOrNull { k -> obj?.optLong(k, -1L)?.takeIf { it > 0 } }
        val offset = if (serverTime != null && serverTime > 0) serverTime - ts else 0L
        log("   timeSync 偏移=${offset}ms")
        offset
    }

    /** ② 创建二维码：返回 uuid（二维码身份）。失败抛异常。 */
    suspend fun createQrCode(watchImei: String, offsetMs: Long): String = withContext(Dispatchers.IO) {
        val ts = System.currentTimeMillis() + offsetMs
        val flat = commonParams(watchImei, ts, CREATE_QR_EXTRA_KEYS.associateWith { "" })
        val json = buildEnvelope(flat, null, flat.keys.toList(), watchImei, watchImei)
        log("▶ createQrCode 请求体：$json")
        val resp = post(PATH_CREATE_QR, json)
        log("◀ createQrCode 响应：$resp")
        val obj = safeJson(resp) ?: throw IllegalStateException("createQrCode 响应非 JSON：$resp")
        // uuid 字段名未知（uuid/code/qrCode/result…），取常见名。
        val uuid = listOf("uuid", "qrCode", "code", "result", "data.uuid", "qrcodeUuid")
            .firstNotNullOfOrNull { pickStr(obj, it) }
            ?: throw IllegalStateException("createQrCode 取不到 uuid，响应=$resp")
        log("   createQrCode → uuid=$uuid")
        uuid
    }

    /** ③ 二维码内容 = 前缀 + uuid。 */
    fun qrContent(uuid: String): String = QR_SCHEME_PREFIX + uuid

    /**
     * ④ 轮询状态：返回状态机对象。
     *   codeStatus：10000 等待 / 20000 已扫 / 30000 已确认 / 40000 过期 / 50000-60000 失败
     *   appChannel：确认后回填，换 token 前置条件
     */
    suspend fun pollStatus(watchImei: String, uuid: String, offsetMs: Long): QrStatus = withContext(Dispatchers.IO) {
        val ts = System.currentTimeMillis() + offsetMs
        val flat = commonParams(watchImei, ts, mapOf(F.UUID to uuid))
        // 签名树 = uuid, watchImei, reqTimestamp（文档 §1.4）。
        val signKeys = listOf(F.UUID, F.WATCH_IMEI, F.REQ_TIMESTAMP)
        val json = buildEnvelope(flat, JSONObject().put(F.UUID, uuid).toString(), signKeys, watchImei, watchImei)
        log("▶ pollStatus 请求体：$json")
        val resp = post(PATH_POLL, json)
        log("◀ pollStatus 响应：$resp")
        val obj = safeJson(resp) ?: return@withContext QrStatus(-1, null, resp)
        val codeStatus = firstLong(obj, listOf("codeStatus", "status", "state", "qrStatus"))?.toInt() ?: -1
        val appChannel = firstStr(obj, listOf("appChannel", "channel", "appChannelId"))
        QrStatus(codeStatus, appChannel, resp)
    }

    /** ⑤ 换 token：前置 appChannel 非空。返回 TokenBean（encryToken / signToken 等）。 */
    suspend fun fetchToken(watchImei: String, uuid: String, appChannel: String, offsetMs: Long): TokenBean =
        withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis() + offsetMs
            val flat = commonParams(watchImei, ts, mapOf(F.UUID to uuid, F.APP_CHANNEL to appChannel))
            // 签名树 = appChannel, reqTimestamp, uuid, watchImei（字典序 appChannel 排最前）。
            val signKeys = listOf(F.APP_CHANNEL, F.REQ_TIMESTAMP, F.UUID, F.WATCH_IMEI)
            val body = JSONObject().put(F.UUID, uuid).toString()
            val json = buildEnvelope(flat, body, signKeys, watchImei, watchImei)
            log("▶ fetchToken 请求体：$json")
            val resp = post(PATH_GET_TOKEN, json)
            log("◀ fetchToken 响应：$resp")
            val obj = safeJson(resp) ?: throw IllegalStateException("fetchToken 响应非 JSON：$resp")
            // token 字段名未知（encryToken/signToken/token/accessToken…），抓常见名。
            val encryToken = firstStr(obj, listOf("encryToken", "token", "accessToken", "encryptToken"))
            val signToken = firstStr(obj, listOf("signToken", "sign", "signKey", "signTokenKey"))
            TokenBean(encryToken, signToken, resp)
        }

    /** ⑥ 车辆信息：返回 VehicleInfo（dk / mac / keyNo / vin 等）。encryData 解密后解析。 */
    suspend fun fetchVehicle(encryToken: String, signToken: String, offsetMs: Long): VehicleInfo =
        withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis() + offsetMs
            val watchImei = ensureWatchImeiStatic()
            val flat = commonParams(watchImei, ts, emptyMap())
            // 业务 3 键（文档 §1.4）。
            val body = JSONObject().apply {
                put(F.APP_VERSION, APP_VERSION_VALUE)
                put(F.TERMINAL_TYPE, TERMINAL_TYPE_VALUE)
                put(F.SOFT_TYPE, SOFT_TYPE_VALUE)
            }.toString()
            // 签名树 = 业务 3 键 + 公参 7 键（encryData 不进签名树）。
            val signKeys = listOf(
                F.APP_VERSION, F.TERMINAL_TYPE, F.SOFT_TYPE,
                F.WATCH_IMEI, F.REQ_TIMESTAMP, F.LANGUAGE, F.TIME_ZONE
            )
            val json = buildEnvelope(flat, body, signKeys, encryToken, signToken)
            log("▶ fetchVehicle 请求体：$json")
            val resp = post(PATH_VEHICLE, json)
            log("◀ fetchVehicle 响应：$resp")
            val obj = safeJson(resp) ?: throw IllegalStateException("fetchVehicle 响应非 JSON：$resp")
            // respondData 可能加密（key=encryToken），解密；也可能明文。
            val respondData = firstStr(obj, listOf("respondData", "data", "result", "vehicleInfo"))
            val plain = if (respondData != null) {
                try {
                    CloudCrypto.aes256CbcDecryptHex(respondData, CloudCrypto.prepareAesKey(encryToken))
                } catch (t: Throwable) {
                    log("   respondData 解密失败，按原文处理：${t.message}")
                    respondData
                }
            } else resp
            log("   fetchVehicle 解密后：$plain")
            val pobj = safeJson(plain)
                ?: throw IllegalStateException("fetchVehicle 解密后非 JSON：$plain")
            val dk = firstStr(pobj, listOf(
                "dk", "watchBlueToothKeyStatInfo.dk", "blueToothKey.dk", "key", "dkKey"
            ))
            val mac = firstStr(pobj, listOf(
                "bluetoothMacAddress", "watchBlueToothKeyStatInfo.bluetoothMacAddress",
                "mac", "macAddress", "bluetoothAddress"
            ))
            val keyNo = firstLong(pobj, listOf(
                "empowerBluetoothKeyNo", "watchBlueToothKeyStatInfo.empowerBluetoothKeyNo", "keyNo"
            ))
            val vin = firstStr(pobj, listOf("vin", "vehicleBasic.vin", "vehicleId"))
            VehicleInfo(dk, mac, keyNo, vin, plain)
        }

    /** 静默取 watchImei（防止在 suspend 里传 context 麻烦）。 */
    private fun ensureWatchImeiStatic(): String =
        CredentialManager.get(CredentialManager.BLE_WATCH_IMEI, "").trim().ifEmpty { "watchimei_unset" }

    // ───────────────────────── HTTP ─────────────────────────

    private fun post(relPath: String, jsonBody: String): String {
        val url = BASE_URL + relPath
        log("   → POST $url")
        val req = Request.Builder().url(url)
            .addHeader("Content-Type", "application/json")
            .post(jsonBody.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) log("   ⚠ HTTP ${r.code}")
            return text
        }
    }

    private fun safeJson(s: String): JSONObject? =
        try { JSONObject(s.ifBlank { "{}" }) } catch (_: Throwable) { null }

    /** 在 JSON 里按候选键取字符串（支持 "a.b" 深层路径）。 */
    private fun pickStr(obj: JSONObject, dotted: String): String? = pick(obj, dotted) as? String
    private fun firstStr(obj: JSONObject, keys: List<String>): String? =
        keys.firstNotNullOfOrNull { pickStr(obj, it) }
    private fun firstLong(obj: JSONObject, keys: List<String>): Long? =
        keys.firstNotNullOfOrNull { (pick(obj, it) as? Number)?.toLong() }
    private fun pick(obj: JSONObject, dotted: String): Any? {
        val parts = dotted.split(".")
        var cur: Any? = obj
        for (p in parts) {
            if (cur !is JSONObject) return null
            cur = if (cur.has(p)) cur.get(p) else null
        }
        return cur
    }

    // ───────────────────────── 结果数据类 ─────────────────────────

    data class QrStatus(val codeStatus: Int, val appChannel: String?, val raw: String)
    data class TokenBean(val encryToken: String?, val signToken: String?, val raw: String)
    data class VehicleInfo(
        val dk: String?,
        val bluetoothMac: String?,
        val keyNo: Long?,
        val vin: String?,
        val raw: String
    )
}
