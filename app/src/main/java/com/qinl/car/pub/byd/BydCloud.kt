package com.qinl.car.pub.byd

import com.qinl.car.pub.AppLog

/**
 * 比亚迪云 **传输层 + 登录** —— 与协议参考实现 `_transport.py` / `_api/login_cn.py` /
 * `_api/cn_envelope.py` / `_api/_common.py` 一字不差对齐。
 *
 * ## 与 Python 版的对应关系
 * | Python | Kotlin |
 * |---|---|
 * | `SecureTransport.post_secure` | [postSecure] |
 * | `build_cn_login_request` | [buildCnLoginRequest] |
 * | `parse_cn_login_response` | [parseCnLoginResponse] |
 * | `build_cn_inner_base` | [buildCnInnerBase] |
 * | `build_cn_token_outer_envelope` | [buildCnTokenOuterEnvelope] |
 * | `post_token_json` | [postTokenJson] |
 *
 * ## ★ 为什么 HTTP 要抽成 [BydHttp] 接口
 * 每个请求体都要跟 PC 上原版 Python 逐字节对拍，而单测跑在 JVM 上不能真发网络请求。
 * 抽出来之后，测试注入一个"记录请求 + 回放响应"的假实现即可，
 * 生产注入 [BydHttpUrlConnection]。
 */
class BydException(
    val code: String,
    val endpoint: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /**
     * 会话过期 → 调用方应重新登录。
     *
     * ★ 3.14.81：把 `22` 也算了进来。
     *   22 是比亚迪云的「安全通知」码（"您的账号在 XX 上通过密码登录"）。
     *   它有两种完全相反的语义，**必须按有无载荷区分**：
     *     · 带 respondData → 只是提醒，会话还活着（老服务器协议就是按"通知"处理的）；
     *     · **不带 respondData** → 会话已经被那次新登录顶掉了，此后所有请求都是空响应。
     *   只有后者才会抛本异常（见 postTokenJson），所以这里加 22 是安全的。
     */
    val isSessionExpired: Boolean get() = code in SESSION_EXPIRED_CODES

    companion object {
        private val SESSION_EXPIRED_CODES = setOf("1002", "1005", "1010", "22")
    }
}

/** HTTP POST 的最小抽象：只做一件事 —— 发字符串、拿字符串。 */
interface BydHttp {
    @Throws(Exception::class)
    fun post(url: String, body: String, headers: Map<String, String>): String
}

/** 生产实现：标准 `HttpURLConnection`（minSdk 25 可用，不引第三方）。 */
class BydHttpUrlConnection(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 20_000,
) : BydHttp {
    override fun post(url: String, body: String, headers: Map<String, String>): String {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            val bytes = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (status != 200) {
                throw BydException(status.toString(), url, "HTTP $status：$text".take(300))
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}

internal object BydCloud {

    const val USER_AGENT = "okhttp/4.12.0"

    // ── 端点 ─────────────────────────────────────────────────────────────
    const val EP_LOGIN = "/app/auth/login"
    const val EP_VERIFY_PIN = "/vehicle/vehicleswitch/verifyControlPassword"
    const val EP_REMOTE_CONTROL = "/control/rc/remoteControl"
    // ★★★ 3.26.194(1144)：补 `rc` 段 —— 与 EP_REMOTE_CONTROL 同族对称。
    //   真值实证（2026-12-11 服务器 pybyd 探针 v9）：不带 rc 的 `/control/remoteControlResult`
    //   是**死路径**（HTTP 404），带 rc 的才是真端点（假 serial 稳定回 code=2 查询类响应）。
    //   历史包袱：BYD 网关对 404 路径也回加密响应体，App 解出来 code=0 空壳，163 次轮询
    //   全把它当「云端受理暂无结果」——这就是「终态永远拿不到」的根因。
    const val EP_REMOTE_RESULT = "/control/rc/remoteControlResult"
    const val EP_AWAKE = "/control/rc/remoteAwakeRequest"
    const val EP_POWER_OFF = "/control/vehicleCommon/remotePowerOff"
    const val EP_REALTIME_REQUEST = "/vehicleInfo/vehicle/vehicleRealTimeRequest"
    const val EP_REALTIME_RESULT = "/vehicleInfo/vehicle/vehicleRealTimeResult"

    // ★★★ 3.15.62 建 / 3.15.84 修正：车辆「最新功能配置表」—— 拿 functionNo 列表判车型能力
    //   （如 **10020003 = trunk**，用于判「是否支持电动尾门」）。
    //
    //   ⚠ 3.15.84 修正（2026-10-12 官方 APK 实证）：旧值 `/vehicle/vehicleswitch/getLatestConfig`
    //     来自服务端参考实现，**原厂 App 里没有这个路径** —— 原厂全量注册表中，
    //     `getLatestConfig` 只出现在 **`app/config/getLatestConfig`**（注解声明的路径）
    //     与取车流程里的调用点。
    //     旧路径实测（00603768508A / v3.15.72）**15 次调用 0 次成功**，
    //     异常被静默吞掉 ⇒ 能力永远判不出 ⇒ 「闪灯」永远不变「关后备箱」。
    const val EP_LATEST_CONFIG = "/app/config/getLatestConfig"
    const val EP_STATUS_NOW = "/control/rc/getStatusNow"
    /** ★ 3.15.17（#226）：车辆能耗（电耗/油耗 + 7 天曲线）—— 见 [BydCar.fetchEnergy]。 */
    const val EP_ENERGY_CONSUMPTION = "/vehicleInfo/vehicle/getEnergyConsumption"

    /** ★★★ 3.26.158（用户 2026-12-07「先把云端位置正常显示」）：云端车辆定位。
     *   中国区是**单请求**（触发+结果一体）—— pybyd_china 客户端实证（client.py get_gps_info
     *   中国分支只打这一个端点），官方 APK dex 字符串交叉验证（/gps/locationRequestService）。
     *   海外区才是 getGpsInfo / getGpsInfoResult 触发+轮询两步，国内不用。
     *   返回 data 嵌套：latitude / longitude / speed / direction / gpsTimeStamp。
     *   code 6051 = 车辆无卫星定位（停地库），属正常暂态，不落盘停用。 */
    const val EP_GPS_LOCATION = "/vehicleInfo/gps/locationRequestService"

    // ★★★ 3.24.36：智能充电 / 预约充电（账户域）。端点与参数结构照海外域参考实现（实车验证，
    //   国内官方 App 同有「预约充电」设置、车况 bookingChargeState 字段可证）—— 国内路径按同族
    //   端点命名直发，云端不认会回明确错误码 = 探测反馈，失败如实报。
    //   注意：端点原文拼写就是 changeChargeStatue（Statue 非 Status，原厂笔误，勿"修正"）。
    const val EP_SMART_CHARGE_SAVE = "/control/smartCharge/saveOrUpdate"
    const val EP_SMART_CHARGE_RESULT = "/control/smartCharge/changeResult"
    const val EP_SMART_CHARGE_HOME = "/control/smartCharge/homePage"
    const val EP_SMART_CHARGE_TOGGLE = "/control/smartCharge/changeChargeStatue"

    // ★★★ 3.24.51（用户 2026-11-19 实测 + 协议端点表核对）：预约充电**现行**接口。
    //   原厂全量端点扫描证明同时保留 v1/v2/v3 三代：
    //     /control/smartCharge/saveOrUpdate        （v1，我们原来在用的）
    //     /control/smartCharge/saveOrUpdate2       （v2）
    //     /control/smartCharge/saveOrUpdate3       （v3 ← 用户实测的写接口）
    //     /control/smartCharge/changeResult / 2 / 3
    //     /control/smartCharge/homePage / homePage2 / EVHomePage / EVHomePage3ByVin
    //     /control/smartChargeVer3/getSmartChargePlanListByVin 等 10 个 Ver3 端点
    //     /control/rc/getBookingList / getBookingResultList / getTaskCharge / addTaskCharge
    //   用户在模拟器实测：rc/getBookingList 返回 {"allowSetting":1,"configData":0,"listInfo":[]}，
    //   rc/getBookingResultList 返回 []，rc/getTaskCharge 回 230（参数不对）。
    //   ⇒ 写走 v3、读优先走 rc/getBookingList；v1 保留作回退（官方仍在用，不是死端点）。
    const val EP_SMART_CHARGE_SAVE3 = "/control/smartCharge/saveOrUpdate3"
    const val EP_SMART_CHARGE_RESULT3 = "/control/smartCharge/changeResult3"
    const val EP_BOOKING_LIST = "/control/rc/getBookingList"
    const val EP_BOOKING_RESULT_LIST = "/control/rc/getBookingResultList"

    // ★ 2026-09-30：国内车辆列表（含 empower* 权限字段）。用来核对「填的 VIN 到底在不在
    //   这个账号名下」—— VIN 填错时云端既不报错也不给数，只回一份全 0 空壳，最难排查。
    const val EP_VEHICLE_LIST = "/app/auth/getAllListByUserId"

    // ★ 2026-09-29：主域蓝牙钥匙端点（零扫码拿钥匙，原来这一步是服务器 8787 /btkey/status 代劳）
    const val EP_BTKEY_REGISTER = "/discern/bluetooth/getBluetoothKeyRegisterInfo"
    const val EP_BTKEY_STATE = "/discern/bluetooth/getBluetoothKeyStateInfo"
    // ★★★ 3.14.86：原厂登录后**自动**打的另两个端点的顺序：
    //   synBluetoothKeyInfo   = 「同步钥匙信息（下发）」→ 密钥材料/蓝牙凭证在这里下发
    //   activeAuthBluetoothKey= 「认证蓝牙钥匙」      → 把本设备登记进授权关系
    //   用户要求「登录后蓝牙签证自动下发」，就是这两步。官方对这两个端点还额外带
    //   appVersion=9.13.1(AV_AUTOPILOT) / softType=0。
    const val EP_BTKEY_SYN = "/discern/bluetooth/synBluetoothKeyInfo"
    const val EP_BTKEY_ACTIVE_AUTH = "/discern/bluetooth/activeAuthBluetoothKey"
    const val EP_BTKEY_STATE_SIMPLE = "/discern/bluetooth/getBluetoothKeyState"
    const val EP_BTKEY_CALIBRATION = "/discern/bluetooth/getBluetoothCalibrationInfo"
    // ★★★ 3.14.87：官方手机端在主域也调 `/discern/bluetooth/getWatchBlueInfo`
    //   （用**普通登录会话 baseUrl**，非手表域名）。名字带 Watch 只是历史命名，
    //   它是主域端点。官方 harvestKeyMaterial 从这个返回里提取的正是 DK 密钥材料：
    //     kaKey / certificate / blueToothPassword / dk / bluetoothMacAddress / keyNo
    const val EP_BTKEY_WATCH_INFO = "/discern/bluetooth/getWatchBlueInfo"

    // ★★★ 3.14.88：官方 DK_PATHS —— getWatchBlueInfo 的**真实路径是逐条试出来的**
    //   （协议 DK_PATHS 路径表，「确定 getWatchBlueInfo 的真实路径（共 6 个候选）」）。
    //   我们 3.14.87 只试了 1 条 `/discern/...`，云端回 `code=2 网络繁忙`（=该前缀下无此服务）。
    //   官方会按顺序把下面这些全试一遍，哪条回 code=0/可解密就用哪条。
    //   ⚠ 首条 `/watch/discern/...` 属**手表域名**（dilinkwatchapp-cn.byd.auto），不是 baseUrl，
    //     放到 [BydWatchDomain] 里单独处理，这里只放主域 baseUrl 下的候选。
    val EP_BTKEY_WATCH_INFO_PATHS = listOf(
        "/discern/bluetooth/getWatchBlueInfo",
        "/vehicle/discern/bluetooth/getWatchBlueInfo",
        "/applications/discern/bluetooth/getWatchBlueInfo",
        "/control/discern/bluetooth/getWatchBlueInfo",
        "/app/discern/bluetooth/getWatchBlueInfo",
    )

    // ★★★ 3.14.90：原厂 fetchViaPostSecure 的 11 端点族**补齐**。
    //   我们 3.14.89 只打了 4 条（register/state/syn/auth），漏掉 5 条。
    //   官方对**这 11 条全部用纯 inner**（buildInner+vin+appVersion+softType）按序打一遍，
    //   命中即停 —— syn 带身份体是**独立的后续步骤**（官方步骤 1.6），不是替代品。
    const val EP_BTKEY_ACTIVE_ACTIVATION = "/discern/bluetooth/activeActivationBluetooth"
    const val EP_BTKEY_ACTIVE_TWO = "/discern/bluetooth/activeTwoBluetooth"
    const val EP_BTKEY_BIND_MAC_INFO = "/discern/bluetooth/getBindMacAddressInfo"
    const val EP_BTKEY_UPDATE_MAC_BIND = "/discern/bluetooth/updateMacAddressBind"
    const val EP_BTKEY_FAULT = "/discern/bluetooth/blueToothFault"

    /**
     * ★★★ 车辆位置（地理围栏数据源）—— 从官方主 App
     *   ★★★ 2026-12-07 实机定案（此前一直是错的）：
     *   旧端点 `mobile/park/v1/vehicle/location/get` 在账号域 **HTTP 404**（那是 mPaaS
     *   网关 mina.byd.com 下的 RPC 路由，账号域根本没挂）——困扰很久的「围栏位置拿不到」
     *   根因就是这个路径错误，不是 token 过期、不是权限、不是 host。
     *
     *   正确端点：`/vehicleInfo/gps/locationRequestService`，账号域 WBSK 加密（与本项目
     *   postTokenJson 完全同款）。来源：GitHub 开源逆向项目 github-gsjb/BYD-re 的
     *   client.js pollGpsInfo()（CN 模式），并与 dex 字符串池交叉验证。
     *
     *   ★ 2026-12-07 真实 token 实测（探针 LocationPathProbe，idt=0/2 均成功）：
     *     response → Wbsk.decode → {"code":"0","respondData":"<hex>"}
     *     respondData → aesDecryptUtf8(contentKey) →
     *       {"gpsTimeStamp":"1796563549","latitude":31.81393,
     *        "onlineStatus":-1,"longitude":117.19854}
     *     ⇒ 字段 latitude/longitude/gpsTimeStamp 与 LocationScheduler 解析完全对齐，
     *       gpsTs 秒级会自动 ×1000。解密链在 postSecure（Wbsk.decode）+ decodeRespondData
     *       （contentKey）里已全现成，改这一个路径即可通。
     */
    // ★★★ 收敛：与 EP_GPS_LOCATION 是同一端点，改为别名保持单一真相源。
    //   端点若变更只需改 EP_GPS_LOCATION 一处；本别名仅为兼容历史诊断文档字符串保留。
    const val EP_VEHICLE_LOCATION = EP_GPS_LOCATION

    /**
     * ★ 3.14.90：原厂 fetchViaPostSecure 的**完整端点顺序**（逐字对齐）。
     *   入参一律**纯 inner**（无设备身份体）。
     */
    val DK_MAIN_ENDPOINTS = listOf(
        EP_BTKEY_REGISTER,
        EP_BTKEY_STATE,
        EP_BTKEY_SYN,
        EP_BTKEY_ACTIVE_AUTH,
        EP_BTKEY_ACTIVE_ACTIVATION,
        EP_BTKEY_ACTIVE_TWO,
        EP_BTKEY_BIND_MAC_INFO,
        EP_BTKEY_UPDATE_MAC_BIND,
        EP_BTKEY_CALIBRATION,
        EP_BTKEY_STATE_SIMPLE,
        EP_BTKEY_FAULT,
    )

    /** 官方蓝牙端点族专用的 appVersion（BydDk.AV_AUTOPILOT）。 */
    const val BT_KEY_APP_VERSION = "9.13.1"

    /**
     * code 22 不是错误，是「安全通知」（例如"账号在新设备登录"），
     * 响应体里照样有有效数据 —— 吞掉，别当失败抛。
     */
    private val SECURITY_NOTIFY_CODES = setOf("22")

    private val secureRandom = java.security.SecureRandom()

    /** 等价 Python `secrets.token_hex(16).upper()`：16 字节 → 32 位**大写** hex。 */
    @Synchronized
    fun randomHex(): String {
        val b = ByteArray(16)
        secureRandom.nextBytes(b)
        return BydCrypto.toHex(b).uppercase()
    }

    // ── 传输（_transport.py:60）──────────────────────────────────────────

    /**
     * 把外层报文 WBSK 加密后 POST，拿回信封再解密成 JSON。
     *
     * 顺序（原版一字不改）：
     *   1. `compact_json(outer)`（**保序**、中文不转义）
     *   2. `WBSK.encode`
     *   3. body = `{"request": "<b64>"}`
     *   4. 响应 `{"response": "<b64>"}` → `WBSK.decode` → 若以 `F{`/`F[` 开头则去掉首字符 F
     */
    fun postSecure(
        http: BydHttp,
        config: BydConfig,
        endpoint: String,
        outer: LinkedHashMap<String, Any?>,
    ): Map<String, Any?> {
        val encoded = Wbsk.encode(BydJson.compact(outer))
        val body = BydJson.compact(BydJson.obj("request" to encoded))

        val headers = LinkedHashMap<String, String>()
        headers["accept-encoding"] = "identity"
        headers["content-type"] = "application/json; charset=UTF-8"
        headers["user-agent"] = USER_AGENT
        if (config.isChinaRegion) {
            headers["version"] = config.cnAppInnerVersion
            headers["platform"] = "ANDROID"
            // ★ 3.15.14（品牌通道自适应）：BrandFlag 头是品牌的 3 个落点之一，
            //   登录后要跟随服务端下发的品牌键 —— 见 [BrandOverride]。
            //   ⚠ 登录请求不会走到"有覆盖"的状态：[login] 开头已 reset()。
            headers["BrandFlag"] = BrandOverride.brandFlag(config)
        }

        // ★★★ 3.15.84（2026-10-12 实机定案）：**请求层失败以前完全不留痕**。
        //   这里是 HTTP 非 200 / 网络异常的抛出点；上层（如 `BydLocal.ensureCapabilities`）
        //   用 `runCatching{}.getOrNull() ?: return` 一吞，日志里就只剩一条
        //   `[云] → getLatestConfig`，之后什么都没有 —— 实机 15 次调用 0 条响应、
        //   0 条错误，排查彻底无门。现在先记一条（含 HTTP 状态与云端响应片段）再抛。
        val text = try {
            http.post(config.baseUrl + endpoint, body, headers)
        } catch (e: Throwable) {
            AppLog.add("[云] ⛔ ${endpoint.substringAfterLast('/')} 请求层失败：" +
                e.javaClass.simpleName + "：" + (e.message ?: "(无 message)"))
            throw e
        }

        val root = BydJson.parse(text) as? Map<*, *>
            ?: throw BydException("bad_json", endpoint, "响应不是 JSON 对象：${text.take(120)}")
        val response = root["response"] as? String
        if (response.isNullOrBlank()) {
            throw BydException("no_response", endpoint, "响应缺少 response 字段：${text.take(120)}")
        }
        var decoded = Wbsk.decode(response).trim()
        if (decoded.startsWith("F{") || decoded.startsWith("F[")) decoded = decoded.substring(1)
        val result = BydJson.parse(decoded) as? Map<*, *>
            ?: throw BydException("bad_envelope", endpoint, "信封解出的不是 JSON：${decoded.take(120)}")
        @Suppress("UNCHECKED_CAST")
        return result as Map<String, Any?>
    }

    // ── 登录（_api/login_cn.py）──────────────────────────────────────────

    /**
     * 构造登录外层报文（**在加 checkcode 之前的全部字段**）。
     *
     * @param randomHex  32 位大写 hex；测试里固定值才能对拍
     * @param serviceTimeMs 原版是另取一次 `time.time()`，这里允许注入以便对拍
     */
    fun buildCnLoginRequest(
        config: BydConfig,
        nowMs: Long,
        randomHex: String,
        serviceTimeMs: Long = nowMs,
    ): LinkedHashMap<String, Any?> {
        val d = config.device
        val reqTimestamp = nowMs.toString()

        val inner = BydJson.obj(
            "appInnerVersion" to config.cnAppInnerVersion,
            "appVersion" to config.cnAppVersion,
            "bluetoothMac" to "",
            "city" to "",
            "configVersion" to "10000",
            "deviceType" to d.deviceType,
            "devicename" to (d.mobileBrand + d.mobileModel),
            "imeiMD5" to d.imeiMd5,
            "isAuto" to "0",
            "latitude" to "",
            "longitude" to "",
            "mobileBrand" to d.mobileBrand,
            "mobileModel" to d.mobileModel,
            "networkOperator" to config.networkOperator,
            "networkType" to d.networkType,
            "osType" to "Android",
            // ★ 原版登录用的是 device.os_type（不是 os_version）—— 别"改正"
            "osVersion" to d.osType,
            "random" to randomHex,
            "softType" to config.softType,
            "timeStamp" to reqTimestamp,
        )

        // ★ ensure_ascii=True（中文转 \uXXXX）—— 原版 `json.dumps` 没带 ensure_ascii=False
        val encryData = BydCrypto.aesEncryptHex(
            BydJson.compactAscii(inner),
            BydCrypto.pwdLoginKey(config.password)
        )

        val signFields = LinkedHashMap<String, Any?>(inner)
        signFields["appChannel"] = config.appChannel
        signFields["identifier"] = config.username
        signFields["loginType"] = 0
        signFields["reqTimestamp"] = reqTimestamp
        // ★ 3.15.14（品牌通道自适应）：**登录请求故意用本地配置品牌**（"1"/王朝网）——
        //   读接口不受品牌影响，用任何品牌都能登进来；品牌覆盖只作用于**登录之后**的请求。
        //   （本函数里两处 targetBrand 都是这个口径，别顺手改成 BrandOverride。）
        signFields["targetBrand"] = config.targetBrand
        val sign = BydCrypto.sha1Mixed(
            BydCrypto.buildCnSignString(signFields, BydCrypto.md5Hex(config.password))
        )

        val outer = BydJson.obj(
            "appChannel" to config.appChannel,
            "encryData" to encryData,
            "identifier" to config.username,
            "imeiMD5" to d.imeiMd5,
            "isAuto" to "0",
            "loginType" to 0,
            "reqTimestamp" to reqTimestamp,
            "sign" to sign,
            "targetBrand" to config.targetBrand,
        )
        outer["ostype"] = d.ostype
        outer["imei"] = d.imei
        outer["mac"] = d.mac
        outer["model"] = d.model
        outer["sdk"] = d.sdk
        outer["mod"] = d.mod
        outer["serviceTime"] = serviceTimeMs.toString()
        outer["checkcode"] = BydCrypto.cnCheckcode(BydJson.compact(outer))
        return outer
    }

    fun parseCnLoginResponse(
        response: Map<String, Any?>,
        password: String,
        targetBrand: String,
    ): BydSession {
        val code = BydJson.str(response, "code")
        if (code != "0") {
            throw BydException(
                code, EP_LOGIN,
                "登录失败：code=$code message=${BydJson.str(response, "message")}"
            )
        }
        val respondData = BydJson.str(response, "respondData")
        if (respondData.isEmpty()) {
            throw BydException("no_data", EP_LOGIN, "登录响应缺少 respondData")
        }
        val plaintext = BydCrypto.aesDecryptUtf8(respondData, BydCrypto.pwdLoginKey(password))
        val inner = BydJson.parse(plaintext) as? Map<*, *>
            ?: throw BydException("bad_inner", EP_LOGIN, "respondData 解出的不是 JSON")
        val token = inner["token"] as? Map<*, *>
            ?: throw BydException("no_token", EP_LOGIN, "登录响应缺少 token")

        val signToken = BydJson.str(token, "signToken")
        val encryToken = BydJson.str(token, "encryToken").ifEmpty { BydJson.str(token, "encryptToken") }
        val superId = BydJson.str(token, "superId")

        // ★★★ 3.15.14（品牌通道自适应，来源：外部《BYD_品牌通道自适应补丁》）：
        //   `superBindRelationDtoMap` 的 **key 就是品牌数字键**。原来硬用本地配置的
        //   `targetBrand`（默认 "1" = 王朝网）去取 ⇒ **非王朝网的账号取不到自己那行**
        //   ⇒ userId 回落 superId ⇒ 控车被云端以 `246 云服务未开通` 拒（症状=能看不能控）。
        //   现在交给 [BrandOverride.pickBrandValue]：挑出该账号实际所属的品牌键
        //   （优先 "1"，否则第一个非空键），并**顺带把品牌覆盖生效**，
        //   使随后的 targetBrand / vehicleBrand / BrandFlag 三处保持一致。
        var brandUserId = ""
        val rel = token["superBindRelationDtoMap"] as? Map<*, *>
        val entry = BrandOverride.pickBrandValue(rel) as? Map<*, *>
        if (entry == null) {
            AppLog.add("[品牌诊断] 绑定表无可用品牌键 ⇒ 回落本地品牌 targetBrand=$targetBrand")
        }
        val relUserId = entry?.get("userId")
        if (relUserId != null) brandUserId = relUserId.toString()

        val userId = brandUserId.ifEmpty { superId }
        if (userId.isEmpty() || signToken.isEmpty() || encryToken.isEmpty()) {
            throw BydException("no_token_fields", EP_LOGIN, "登录响应 token 字段不全")
        }
        return BydSession(
            userId = userId,
            signToken = signToken,
            encryToken = encryToken,
            superId = superId.ifEmpty { null },
        )
    }

    fun login(
        http: BydHttp,
        config: BydConfig,
        nowMs: Long = System.currentTimeMillis(),
        randomHex: String = randomHex(),
        serviceTimeMs: Long = nowMs,
    ): BydSession {
        // ★ 3.15.14（品牌通道自适应）：**登录请求一律用本地配置品牌**。
        //   为什么必须先 reset：品牌覆盖是进程级静态值，上一轮登录（可能是另一个账号 /
        //   另一辆车）设下的覆盖会残留 ⇒ 登录请求会拿着别人的品牌去签名、打 BrandFlag 头。
        //   而**读接口只认「账号 + VIN」，不受品牌影响** ⇒ 用本地默认品牌登录总是可行的；
        //   真正的品牌自适应在**登录响应解析出来之后**才生效（见 [parseCnLoginResponse]）。
        //   ★ 3.15.90：改为「**账号变了才清**」。原来无条件 reset ⇒ 每次会话重建
        //     品牌都归零 ⇒ pickBrandValue 的 rel 表初始值（王朝）再次生效 ⇒ 把
        //     车辆维度校正好的品牌覆盖回王朝 ⇒ 钛3/U8/腾势控车 246（见 BrandOverride）。
        BrandOverride.resetIfAccountChanged(config.username)
        val outer = buildCnLoginRequest(config, nowMs, randomHex, serviceTimeMs)
        val response = postSecure(http, config, EP_LOGIN, outer)
        return parseCnLoginResponse(response, config.password, config.targetBrand)
    }

    // ── 登录后通用请求（_api/cn_envelope.py + _common.py）────────────────

    fun buildCnInnerBase(
        config: BydConfig,
        nowMs: Long,
        vin: String? = null,
        requestSerial: String? = null,
        randomHex: String = randomHex(),
    ): LinkedHashMap<String, Any?> {
        val d = config.device
        val inner = BydJson.obj(
            "deviceName" to (d.mobileBrand + d.mobileModel),
            "deviceType" to d.deviceType,
            "imeiMD5" to d.imeiMd5,
            "mobileBrand" to d.mobileBrand,
            "mobileModel" to d.mobileModel,
            "networkOperator" to config.networkOperator,
            "networkType" to d.networkType,
            "osType" to "Android",
            "osVersion" to d.osVersion,
            "random" to randomHex,
            "softType" to config.softType,
            "timeStamp" to nowMs.toString(),
            "version" to config.cnAppInnerVersion,
        )
        if (!vin.isNullOrEmpty()) inner["vin"] = vin
        if (!requestSerial.isNullOrEmpty()) inner["requestSerial"] = requestSerial
        return inner
    }

    /** @return (外层报文, contentKey) */
    fun buildCnTokenOuterEnvelope(
        config: BydConfig,
        session: BydSession,
        inner: LinkedHashMap<String, Any?>,
        nowMs: Long,
        identifierType: Int? = null,
        serviceTimeMs: Long = nowMs,
    ): Pair<LinkedHashMap<String, Any?>, String> {
        val reqTimestamp = nowMs.toString()
        val contentKey = session.contentKey()
        val signKey = session.signKey()
        val apiId = session.effectiveApiIdentifier
        val d = config.device

        // ★ 同上：inner 走 ensure_ascii=True
        val encryData = BydCrypto.aesEncryptHex(BydJson.compactAscii(inner), contentKey)

        val vin = inner["vin"] as? String
        val hasVin = !vin.isNullOrEmpty()
        val idType = identifierType ?: (if (hasVin) 0 else 2)

        val signFields = LinkedHashMap<String, Any?>(inner)
        signFields["appChannel"] = config.appChannel
        signFields["identifier"] = apiId
        signFields["identifierType"] = idType
        signFields["imeiMD5"] = d.imeiMd5
        signFields["reqTimestamp"] = reqTimestamp
        // ★ 3.15.14（品牌通道自适应）：**登录后**的请求，三个品牌落点跟随服务端下发的品牌键
        //   （见 [BrandOverride]）。`vehicleBrand` 在**签名串**里，必须与请求体同源，否则签名对不上。
        signFields["targetBrand"] = BrandOverride.targetBrand(config)
        signFields["vehicleBrand"] = BrandOverride.vehicleBrand(config)
        if (hasVin) signFields["objective"] = vin

        val sign = BydCrypto.sha1Mixed(BydCrypto.buildCnSignString(signFields, signKey))

        // ⚠ objective / outModelTypes / softType / version 四个键**即使为 null 也必须存在**，
        //   它们参与 checkcode 的计算（键序与键集合都影响 SHA256）。
        val outer = BydJson.obj(
            "appChannel" to config.appChannel,
            "encryData" to encryData,
            "identifier" to apiId,
            "identifierType" to idType,
            "imeiMD5" to d.imeiMd5,
            "objective" to vin,
            "outModelTypes" to null,
            "reqTimestamp" to reqTimestamp,
            "sign" to sign,
            "softType" to null,
            "targetBrand" to BrandOverride.targetBrand(config),
            "vehicleBrand" to BrandOverride.vehicleBrand(config),
            "version" to null,
        )
        outer["ostype"] = d.ostype
        outer["imei"] = d.imei
        outer["mac"] = d.mac
        outer["model"] = d.model
        outer["sdk"] = d.sdk
        outer["mod"] = d.mod
        outer["serviceTime"] = serviceTimeMs.toString()
        outer["checkcode"] = BydCrypto.cnCheckcode(BydJson.compact(outer))
        return Pair(outer, contentKey)
    }

    /**
     * 登录后通用请求：加信封 → POST → 解 respondData。
     *
     * ★ `code=240`（该功能需要车主认证）时，被授权的非车主账号必须降级成
     *   `identifierType=2` 重试一次 —— 原版行为，车主账号不受影响。
     *
     * @return 解密后的 respondData（对象/数组），没有则返回 null
     */
    fun postTokenJson(
        http: BydHttp,
        config: BydConfig,
        session: BydSession,
        endpoint: String,
        inner: LinkedHashMap<String, Any?>,
        nowMs: Long = System.currentTimeMillis(),
        serviceTimeMs: Long = nowMs,
        // ★★★ 3.14.65 诊断探针专用（正常调用一律不传）：
        //   forceIdType —— 强制指定 identifierType，且**跳过 240 自动降级、不记忆**。
        //     没有它就没法做对照实验：`preferIdentifierType2` 一旦置位会把整个会话锁成 2，
        //     于是"Result 换个身份会不会成功"这件事**永远测不出来**（这就是当前诊断的盲区）。
        //   raw —— 原样返回响应 map（不抛错、不解码），让探针自己读 code/message/respondData。
        forceIdType: Int? = null,
        raw: Boolean = false,
        // ★★★ 3.14.185：**控车链路专用**标记。
        //
        //   为什么必须区分（2026-10-08 定案，日志铁证）：
        //     官方 `BydCore.buildTokenOuterEnvelope` 的 `identifierType` **只由"inner 里有没有 vin"
        //     决定**（`int i3 = str != null ? 0 : 2;`）—— 它**没有任何"学习 / 降级 / 记忆"**。
        //     而 `verifyControlPassword` 的 inner 里一定有 vin ⇒ 官方控车**恒为 identifierType=0**。
        //
        //     我们这边却是一个**全局**的 `preferIdentifierType2`（下面 240/224 降级一旦重试成功
        //     就永久落盘）。它本意是修"非车主账号取不到车况"，但**副作用**是把控车链路也一起
        //     锁成了 2 —— 于是非车主账号验 PIN 走了一条和官方**完全不同**的路径，云端拿另一个
        //     身份去比对，回 `code=16 操作密码错误` / `code=3 密码错误`。
        //
        //     同一台手机的对照（`unbound-anon0004`）：
        //       15:28:50  idt=- → `code=0 msg=success`（验 PIN 过，接着 remoteControl 也过）
        //       20:43:00  idt=2 → `code=16 操作密码错误`
        //     全库唯一一次云端四联动全 ✓ 的设备（006037688E26）全程 `idt=-`。
        //
        //   ⇒ controlPath = true 时：
        //     · identifierType **按官方口径**（有 vin → 0），**不读 preferIdentifierType2**；
        //     · **不参与** 240/224 降级重试（也就**不会**置位全局记忆）；
        //     · 车况链路（车况 / 状态 / 车辆列表）行为**完全不变**。
        controlPath: Boolean = false,
    ): Any? {
        // ★★★ 2026-09-30：每一趟请求都留痕。以前只抛异常时才知道 code，
        //   正常返回时什么都不记 —— 于是"返回一堆 0"这种**成功但没数据**的情况
        //   完全看不见，只能靠猜。现在请求侧（serial/时间戳/随机数）和
        //   响应侧（code/字段数/关键字段）都打出来，一眼就能分辨是"云端没给"
        //   还是"我们问错了"。
        val ser = inner["requestSerial"]?.toString() ?: "-"
        // ★ 3.14.65：日志必须带**本次实际用的身份（identifierType）**。
        //   以前不打它，于是"Result 全是 224"时根本判断不出用的哪个身份（2 还是 0），
        //   这就是诊断能力的缺失 —— 补上它，224 才有得分析。
        // ★★★ 3.14.69：读盘恢复「本账号必须用 identifierType=2」这条记忆（一次性、零开销）。
        //   必须在下面读 preferIdentifierType2 之前 ——
        //   否则重启后第一轮又退回默认档 → 云端回 224 → 卡死（就是"每次都要重新登录"的那个 bug）。
        ensureAccountStateLoaded()
        // ★ 3.14.185：控车链路跳过"身份档记忆"，按官方口径（有 vin → 0）。理由见 [controlPath]。
        val idtUsed = when {
            forceIdType != null -> forceIdType
            controlPath -> null
            preferIdentifierType1 -> 1
            preferIdentifierType2 -> 2
            else -> null
        }
        tr("→ $endpoint")
        tr("   请求：serial=$ser ts=$nowMs random=${inner["random"]} identifierType=${idtUsed ?: "默认(有VIN→0)"}")
        AppLog.add("[云] → ${endpoint.substringAfterLast('/')} serial=${ser.take(8)} idt=${idtUsed ?: "-"}" +
            if (controlPath) "（控车）" else "")

        // ★★ 3.14.62 请求量减半（用户「界面从来没能取到过车况」的治理之一）：
        //   原实现每次都是「先发默认 identifierType → 被 240 拒 → 再发一次 2」，
        //   等于**每个请求恒定打 2 次 HTTP**。用户的账号 100% 命中 240，
        //   请求量直接翻倍 —— 请求量越大越容易撞上 code=224（224 是笼统业务码，
        //   不是"云端限流"的同义词，见 WebBridge.bydFriendly 的说明）。
        //   现在：本账号出现过一次 240 就记住，后续请求**直接用 2**，不再空跑一次。
        var pair = buildCnTokenOuterEnvelope(config, session, inner, nowMs, idtUsed, serviceTimeMs)
        var response = postSecure(http, config, endpoint, pair.first)
        var code = BydJson.str(response, "code")
        tr("   响应：code=$code msg=${BydJson.str(response, "message")}")

        // ★ 3.14.65：探针模式**原样返回** —— 不降级、不抛错、不记忆。
        //   否则 240 自动降级会把对照实验污染掉（明明指定 idt=0，却被自动改成 2 重发，
        //   测出来的还是 2 的结果）。
        if (raw) return response

        // ★★★ 3.14.69：身份档降级重试 —— 把触发条件从「只认 240」扩到「240 或 224」。
        //
        //   为什么必须扩（用户现象的最后一环，日志铁证）：
        //     · 本账号是非车主（被授权）账号，**必须**用 identifierType=2；
        //     · 手动登录后：`idt=2` → `code=0`，一切正常（日志 20:21:06 起全部 idt=2）；
        //     · 重启 App 后：内存记忆丢了 → 第一轮退回默认档 `idt=-` →
        //       云端回的是 **224**（不是 240！见 21:04:46 / 21:11:21 两行）→
        //       旧逻辑只认 240 ⇒ 永不降级 ⇒ 永久卡死 ⇒ 用户只能手动重新登录一次。
        //
        //   现在的规则：
        //     · 240 = 云端明确语义（需车主认证）→ 无条件采纳重试结果（保留原行为）；
        //     · 224 = 笼统业务码 → **只有重试真的成功**才采纳，否则原样保留原错误
        //       （不把"真限流"掩盖成别的码，也不误改判定）；
        //     · 任一情况只要重试成功，就**永久落盘**「本账号需要 identifierType=2」——
        //       这一步才是"再也不用手动重新登录"的根治点。
        // ★ 3.14.185：控车链路**不读**身份档记忆（按官方口径发 idt=0）。
        // ★★★ 3.14.188（2026-10-08 深夜）：但**必须让控车链路也能回落到 2** —— 185 只做了前一半。
        //
        //   铁证（`unbound-anon0004`，同一台手机、同一套代码，一天里换过 4 个账号）：
        //     · 15:28  账号 → 车 秦L DM-i（imeiMd5 前6 **HASH_C**）
        //              `idt=-` → verify **`code=0 msg=success`** → remoteControl `code=0`   ✅ **一次就通**
        //     · 20:42  换成 秦PLUS EV（imeiMd5 前6 **HASH_B**）
        //              `idt=2` → `code=16 操作密码错误` → `code=3 还有3次`
        //              185 把控车改成 `idt=0` 后 → **`code=240 该功能需要车主认证`**（verify + remoteControl 两端都 240）
        //   ⇒ **这台设备用前一个账号是能控的** ⇒ 不是我们的代码不行；
        //     后一个账号（**被授权 / 非车主**）在云端要的是 **identifierType=2** 那条身份 ——
        //     185 按"官方口径"发 0，云端反而判成"你在冒充车主" ⇒ 240。
        //   ⇒ 所以控车链路在 240/224 时**必须回落到 2 再试一次**。这也正是官方 `BydControl.send()`
        //     里 `for (EndpointFamily …) { try … } catch { 收集错误、继续 }` 的结构意图：
        //     **逐个试、别一枪打死**，最后才把各次错误一起抛出来。
        //
        //   ⚠ **控车链路降级后不落盘**（`setIdt2Preference(true)` 只对非控车链路执行）：
        //     否则又会像 185 之前那样把整个会话锁成 2。车况链路本来就靠那条记忆才通，
        //     但不能让它反过来决定控车。
        //   ⚠ 控车链路不能用 `!preferIdentifierType2` 当门槛：本账号的车况早就把记忆置位成 true 了
        //     （车况确实要 2），若照搬旧条件，控车的降级**永远不会触发**。
        val canRetryIdt2 = if (controlPath) true else !preferIdentifierType2
        if ((code == "240" || code == "224") && config.isChinaRegion && canRetryIdt2) {
            val from240 = (code == "240")
            tr("   ⚠ code=$code → 试 identifierType=2 重发（本账号可能是非车主/授权档）")
            com.qinl.car.pub.AppLog.add(
                "[云] ⚠ code=$code → 用 identifierType=2 重发一次" +
                    if (controlPath) "（控车链路：授权账号在云端走的是这条身份）" else ""
            )
            val retryPair = buildCnTokenOuterEnvelope(config, session, inner, nowMs, 2, serviceTimeMs)
            val retryResponse = postSecure(http, config, endpoint, retryPair.first)
            val retryCode = BydJson.str(retryResponse, "code")
            tr("   重试响应：code=$retryCode msg=${BydJson.str(retryResponse, "message")}")
            com.qinl.car.pub.AppLog.add(
                "[云] ↻ idt=2 重发结果：code=$retryCode msg=" +
                    BydJson.str(retryResponse, "message").ifEmpty { "(无)" }
            )
            val retryOk = (retryCode == "0" || retryCode in SECURITY_NOTIFY_CODES)
            if (retryOk && !controlPath) {
                // ★ 只有重试成功，才能断定"本账号确实需要 identifierType=2" → 永久记住。
                //   ⚠ 控车链路**不写**这条记忆（理由见上）。
                setIdt2Preference(true)
            }
            /* ★★★ 3.26.142（工单 QL-20261206-007 实证）：
               原来 `from240 || retryOk` ⇒ **240 时无条件采纳重发结果**，于是
               `240(该功能需要车主认证) → idt=2 → code=3/16(密码错)` 就把原 240 顶掉了。
               后果有两层：
                 ① `BydCar.sendCommand` 看不到 240，走不到既有的 `bypassed_240` 放行
                    ⇒ 直接抛 code=3，UI 报「这个账号的远程控制密码不对」（误判）；
                 ② 云端把这次 idt=2 计入当日配额（diag-20261206-181420：还有3次→2次）。
               现改为：**只有重发真的成功（code=0 / 安全通知码）才采纳**；
               重发失败一律保留原 240 与原响应，让上层按「端点要求车主认证」放行，
               真正的 PIN 判定交给 remoteControl（官方 `BydControl.send()` 也是这个次序）。
               ⚠ 只影响 240 这一档；224 仍按原逻辑（重发成功才采纳）。 */
            if (retryOk) {
                pair = retryPair
                response = retryResponse
                code = retryCode
            } else if (from240) {
                /* ★★★ 3.26.193（工单 12-11 PLATE_0001「开窗透气报错有问题」实证）：
                   3.26.142 的「重发失败一律保留原 240」治的是
                   「240 → idt=2 → code=3/16 密码错把原 240 顶掉 → UI 误报密码不对」那一型；
                   但它把另一型也一刀切了：**240 只是端点认证层的前置拒绝，idt=2 重发
                   已经穿过认证层、被业务层明确拒绝** —— 本案：240 → idt=2 →
                   code=283「车窗透气失败，请在车辆熄火状态下使用远程开启功能」。
                   保留 240 的后果 = UI 弹「该功能需要车主认证」，用户理解成「要登录主账号」，
                   而真正的解法只是把车熄火（用户熄火后重试 07:01:04 直接成功）。
                   现在分开两类：
                     · 重发回认证/权限族 {3,16,247,224,240} → 维持保留 240（3.26.142 口径不变）；
                     · 重发回 **283**（业务前置拒绝，BydCar:1219 有现成「请先熄火」翻译，
                       只是从未生效过——因为 283 从没被向上抛过）→ 采纳重发结果。
                   附带收益：云端已明确说「请熄火」，不再对注定被拒的请求白下发（省当日配额）。 */
                if (retryCode == "283") {
                    AppLog.add(
                        "[云] ↻ idt=2 被拒（code=283）→ 这是业务前置拒绝（原 240 只是端点认证前置），" +
                            "采纳重发结果向上抛：msg=${BydJson.str(retryResponse, "message")}"
                    )
                    pair = retryPair
                    response = retryResponse
                    code = retryCode
                } else {
                    AppLog.add(
                        "[云] ↻ idt=2 也被拒（code=$retryCode）→ **保留原 240**：" +
                            "控车链路按「该端点要求车主认证」继续下发，PIN 真假由 remoteControl 判定" +
                            "（不再把 240 误报成「控制密码不正确」）"
                    )
                }
            }

            // ★★★ 3.26.134（用户 2026-12-06 diag-20261206-121405 定案）：
            //   授权账号车况 **240 → idt=2 → 247「非法用户请求」**，而同一次会话的控车
            //   `idt=2` 回 code=0 —— 说明 2 这个身份本身是通的，是**这个端点不接受 idt=2**。
            //   历史实测（2026-09-14 perm_probe，同一被授权账号）idt=1 与 idt=2 都回过 code=0，
            //   所以 240 的第二档改试 **idt=1**（只试一次；控车链路不动，它已经通）。
            if (!retryOk && !controlPath && idtUsed != 1 && retryCode in setOf("247", "240", "224")) {
                AppLog.add("[云] ↻ idt=2 被拒（code=$retryCode）→ 再试 identifierType=1")
                val p1 = buildCnTokenOuterEnvelope(config, session, inner, nowMs, 1, serviceTimeMs)
                val r1 = postSecure(http, config, endpoint, p1.first)
                val c1 = BydJson.str(r1, "code")
                tr("   idt=1 重试响应：code=$c1 msg=${BydJson.str(r1, "message")}")
                AppLog.add("[云] ↻ idt=1 重发结果：code=$c1 msg=" +
                    BydJson.str(r1, "message").ifEmpty { "(无)" })
                if (c1 == "0" || c1 in SECURITY_NOTIFY_CODES) {
                    setIdt1Preference(true)
                    pair = p1; response = r1; code = c1
                }
            }
        }

        // ★★★ 3.26.168（工单 QL-20261208-002 实锤，用户「账户登录有问题」）：
        //   上面 idt=1 的兜底只嵌在「240/224 → idt=2 被拒」这条链里 —— 但授权账号
        //   记忆档 idt=2 在会话老化/隔夜后首发会**直接回 247**（没有 240 入口），
        //   外层条件不成立 ⇒ 整个降级块跳过 ⇒ idt=1 一次都没试过。
        //   用户 3.26.156：403 次 code=247、idt=1 零次，车况整天冻结在缓存，
        //   「重登账户正常了、第二天又拒」＝重登清了 idt 记忆重新探到 2，隔夜又 247。
        //   现在：非控车链路首发 247 且没发过 idt=1 → 直接试 idt=1（perm_probe 实测
        //   该端点 idt=1 → code=0），成功落盘记忆，下次首发就走 1，不再死循环。
        if (code == "247" && !controlPath && idtUsed != 1 && config.isChinaRegion) {
            AppLog.add("[云] ⚠ code=247（非法用户请求）→ 直接试 identifierType=1（授权账号车况第二档）")
            val p1 = buildCnTokenOuterEnvelope(config, session, inner, nowMs, 1, serviceTimeMs)
            val r1 = postSecure(http, config, endpoint, p1.first)
            val c1 = BydJson.str(r1, "code")
            tr("   idt=1 直试响应：code=$c1 msg=${BydJson.str(r1, "message")}")
            AppLog.add("[云] ↻ idt=1 重发结果：code=$c1 msg=" +
                BydJson.str(r1, "message").ifEmpty { "(无)" })
            if (c1 == "0" || c1 in SECURITY_NOTIFY_CODES) {
                setIdt1Preference(true)
                pair = p1; response = r1; code = c1
            }
        }

        if (code != "0" && code !in SECURITY_NOTIFY_CODES) {
            val msg = BydJson.str(response, "message")
            val rd = BydJson.str(response, "respondData")
            // ★★★ 3.14.64（用户三连问：「界面获取车辆信息失败，返回的具体是什么，你诊断了吗？」
            //   「224 到底是参数错误还是请求不符合？」「224 的日志反馈是你臆想的吗？」）：
            //   以前 tr() 只在 diag() 里挂 trace，**界面这条路径从不打印云端 message** ——
            //   于是我只能猜，还猜错了（把用户 2026-09-26 明确否决的"云端风控/限流"又搬了回来）。
            //   现在无论哪条路径，失败一律**原样留痕**：code + 云端 message + 是否有可解密载荷。
            //   ⚠ `respondData` 有无是**关键核对点**：官方 App 的 isDecryptableCode() 把
            //     224 与 "0"/"216"/"271" 并列成「可解密」的码 —— 若 224 真的带了载荷，
            //     我们现在的写法是**在解密之前就抛错、把数据扔了**（可能就是界面取不到车况的真因）。
            //     先把证据记下来，用真实数据定案，绝不盲改判定。
            // ★★★ 3.14.189（2026-10-08 深夜）补上最后一块：**失败路径也要把密文解出来。**
            //   上面那条注释自己写着"在解密之前就抛错、把数据扔了"—— 说了两版却一直没做。
            //   现实代价：控车被拒时日志只有 `respondData=32字符`，**云端到底说了什么永远看不到**，
            //   只能在"PIN 错 / 身份错 / 通道不对"之间反复猜（用户这几轮就是这么被耗掉的）。
            //   现在：抛错前解一次，成功就把明文（截断 300 字）写进日志；失败只记异常类型。
            //   ⚠ 纯核对 —— 解出来的东西**不会**让这次请求变成成功，判定逻辑一个字没动。
            val decrypted: String? = if (rd.isNotEmpty()) {
                try {
                    BydCrypto.aesDecryptUtf8(rd, session.contentKey())
                } catch (e: Exception) {
                    "<解密失败：${e.javaClass.simpleName}（说明这段密文不是用本次会话密钥加的）>"
                }
            } else null
            AppLog.add("[云] ❌ code=$code msg=${msg.ifEmpty { "(云端未给 message)" }} " +
                "respondData=${if (rd.isEmpty()) "无" else "${rd.length}字符"}" +
                (decrypted?.let { " 明文=${it.replace("\n", " ").take(300)}" } ?: ""))
            tr("   ❌ 抛错 code=$code")
            /* ★★★ 3.26.169（QL-20261208-002 收口）：账号线 9002/9003 = 登录失效端点级
               不可自愈 → 登记 CloudRoute.accountLost，ready() 随即翻 false，
               全工程不再对死会话空跑（自愈 = 重新登录后任一请求 code=0）。 */
            if (code == "9002" || code == "9003") {
                try { com.qinl.car.pub.cloud.CloudRoute.markAccountLost() } catch (swE: Throwable) { AppLog.swallow("cloud.http:783", swE) }
            }
            throw BydException(
                code, endpoint,
                "$endpoint 失败：code=$code message=${msg.ifEmpty { "云端未给 message" }}"
            )
        }

        /* ★★★ 3.26.140（QL-20261206-005，用户报「显示账户登录失效，实际云账户在线，云控可用」）：
         *
         *   「云端登录已失效」红条（WebBridge.cloudLoginState → WatchCloud.loginLostJson）
         *   只在两处被登记（WatchApiClient 收到 9002/9003），也**只在扫码线**的两次成功响应里被清。
         *   3.26.131 起云端主线换成账户线（CloudRoute 有账户就走 BydLocal）⇒ 扫码线只要
         *   在任一残留调用里登记过一次，账户线此后成功一百次也清不掉，红条常驻到进程被杀。
         *
         *   账号线拿到 code=0 = 云端此刻确实是通的，这是最硬的证据 ⇒ 清一次。
         *   clearLoginLost 内部只在"有过提示"时才动，不会每次成功都刷日志。 */
        try { com.qinl.car.pub.cloud.WatchCloud.clearLoginLost() } catch (swE: Throwable) { AppLog.swallow("cloud.http:800", swE) }
        /* ★ 3.26.169：走到这里 = code=0 / 安全通知码（含带载荷的 22）—— 账号线此刻是通的。
           失效登记即解除（9002/9003 判死后的唯一自愈通道）。 */
        try { com.qinl.car.pub.cloud.CloudRoute.markAccountOk() } catch (swE: Throwable) { AppLog.swallow("cloud.http:803", swE) }

        // ★★★ 3.14.81（用户 2026-10-01：「后台强行结束一次之后它显示的是已登录，
        //   但是他们没有下发成功」）—— 根因就在这里。
        //
        //   日志铁证（phone-logs/phone-20261001.log，18:51 那一场）：
        //     18:51:06  控车 lock  → code=0                      ✅ 成功
        //     18:51:08  控车 unlock → code=22 msg=「您的账号在 XIAOMI24129PN74C 上通过密码登录…」
        //     18:51:09  之后**每一条**（realtime / awake / verifyPin / remoteControl）
        //               都是 code=22 且 respondData **全空**，直到永远。
        //
        //   22 的双面性：带载荷 = 单纯安全提醒（老服务器协议就这么处理，会话还活着）；
        //   **不带载荷 = 会话已被那次新登录顶掉**，此后所有请求都是空响应。
        //   我们的旧逻辑把 22 一律当成"不是错误"，于是照常解密 → 解出空 → 界面报
        //   "没数据/未下发"，而 token 早就死了，永远不会自愈 —— 这就是"显示已登录、
        //   实则下发不了"的全部原因（本地会话 TTL 还有一小时，所以看起来仍有效）。
        //
        //   现在：22 且无载荷 → 按会话失效抛出，交给 BydLocal.withSession 自动重登一次再试。
        //   带载荷的 22 仍然照常走下面的解密分支，不受影响。
        if (code == "22" && BydJson.str(response, "respondData").isEmpty()) {
            AppLog.add("[云] ⚠ code=22 且**无载荷** → 会话已被新会话顶掉，自动重建一次再试")
            throw BydException(
                "22", endpoint,
                "会话已失效，请重新扫码授权（code=22 无载荷：会话已被新会话顶掉，云端要求重建会话后请求才生效）"
            )
        }

        // ★ 3.15.84：载荷解密/解析异常也必须留痕 —— 以前直接冒泡，上层 runCatching 一吞就没了。
        val data = try {
            decodeRespondData(response, pair.second)
        } catch (e: Throwable) {
            AppLog.add("[云] ❌ ${endpoint.substringAfterLast('/')} 载荷解密/解析失败：" +
                e.javaClass.simpleName + "：" + (e.message ?: "(无 message)"))
            throw e
        }
        when (data) {
            is Map<*, *> -> {
                val n = data.size
                // ★★★ 3.14.173（用户：「云端 / 小爱解锁特别慢，看能不能优化」）：
                //   加 `controlState` / `res` / `message` —— 这三个是**云端控车执行确认**的状态字段
                //   （见 [com.qinl.car.pub.byd.BydCar.pollControlResult] 的判定表）。
                //   以前它们**不在**这个白名单里，于是日志只写「← code=0 4字段」，
                //   **完全看不出**轮询到底有没有拿到终态 —— 也就没法判断"解锁慢"是
                //   "车端执行慢"还是"轮询一直空转白等"。加上这三个，下一版就能一眼量出真因。
                val interesting = listOf("requestSerial", "onlineStatus", "onlineState",
                    "elecPercent", "powerGear", "time", "enduranceMileage",
                    "controlState", "res", "message")
                    .filter { data.containsKey(it) }
                    .joinToString(" ") { "$it=${data[it]}" }
                tr("   数据：$n 个字段" + if (interesting.isEmpty()) "" else "  [$interesting]")
                AppLog.add("[云] ← code=$code ${n}字段" +
                    (if (interesting.isEmpty()) "" else " $interesting"))
            }
            is Iterable<*> -> {
                val n = data.count()
                tr("   数据：数组 $n 项")
                // ★★★ 3.14.80：**非 Map 的响应以前只写 tr()（诊断态才落盘）→ AppLog 里一片空白。**
                AppLog.add("[云] ← code=$code 数组 ${n}项（非 Map，界面按无数据处理）")
            }
            else -> {
                // ★★★ 3.14.80：**这是 2026-10-01 全天最大的一块核对盲区。**
                //
                //   事实（phone-logs/phone-20261001.log）：当天 `vehicleRealTimeRequest` 打了 136 次，
                //   但只有 38 次走到"取结果"那一步 —— **98 次触发换不回一份数据**。
                //   而 18:10:28 之后连续 20 分钟，云端一条响应都没记：
                //     没有 `[云] ←`（那是 Map 分支才打的）、
                //     没有 `[云] ❌`（code 不是非 0）、
                //     没有 `车况刷新失败`（没抛异常）。
                //   原因就在这个 else —— 以前它**只 tr()**，AppLog 一个字都不写，
                //   于是"请求发出去了、然后什么都没有"，事后完全查不动。
                //
                //   `decodeRespondData` 对两种情况都返回 null，以前分不开；现在分开写死：
                //     · respondData 为空   → 云端**确实没给载荷**（code=0 空响应）；
                //     · respondData 非空   → 解出来是空。
                //
                // ★★★ 3.14.183（日志实锤：28 用户 / 191 次）：**上一版这里把第二种写成了
                //   「会话密钥 / identifierType 可能已漂」，那是误判 —— 现已纠正。**
                //
                //   为什么能确定不是会话坏：`BydCrypto.aesDecryptUtf8` 走的是
                //   `Cipher.doFinal`（官方同名方法也 `throws BadPaddingException`）——
                //   **密钥错 / 数据坏会抛异常**，根本走不到 `plaintext.isBlank()` 这一行。
                //   能到这里 ⇒ **解密是成功的** ⇒ 云端确实加密了一个**空载荷**回来。
                //
                //   而这在控车链上正是**正常语义**：`/control/` 触发端点本来就回空载荷
                //   （见 `BydCar` 顶部「受理即成功」那段契约），`remoteControlResult`
                //   在没有终态时也回空。⇒ 它不是"会话漂了"，不需要用户做任何事。
                //   （顺带：`AppLog` 里那条 `idt=-` 也不是"身份档为空" —— 它只表示
                //    本次调用没**显式**传 identifierType，代码里有默认值：有 VIN→0。）
                //
                //   现场症状只有两个：① 文案吓人且误导；② **每轮轮询都记一条**刷屏。
                //   现在：文案改中性 + 同一端点 10 秒内只记第一条（纯日志层，不改行为）。
                val respondRaw = BydJson.str(response, "respondData")
                val nowLogMs = System.currentTimeMillis()
                val quiet = respondRaw.isNotEmpty() && endpoint == lastEmptyPayloadEp &&
                    nowLogMs - lastEmptyPayloadLogAt < EMPTY_PAYLOAD_LOG_GAP_MS
                if (!quiet) {
                    lastEmptyPayloadEp = endpoint
                    lastEmptyPayloadLogAt = nowLogMs
                    val why = if (respondRaw.isEmpty()) {
                        "云端未给 respondData（code=$code 的空响应）"
                    } else {
                        "云端回了 ${respondRaw.length} 字符密文，解密后是空载荷" +
                            "（已受理 / 暂无结果的正常语义，不是会话出错）"
                    }
                    AppLog.add("[云] ⚠ code=$code 无数据：$why" +
                        " msg=${BydJson.str(response, "message").ifEmpty { "(无)" }}")
                }
            }
        }
        return data
    }

    /**
     * ★★ 2026-09-30：请求流水钩子。**默认 null（零开销）**，只有一键诊断期间才挂上，
     *   用来把整条链路的每一步收集成文本给用户看（服务器没了，没有别的地方能翻日志）。
     */
    @Volatile
    var trace: ((String) -> Unit)? = null

    /**
     * ★★ 3.14.62：本账号是否已确认要走 `identifierType=2`（非车主账号的降级档）。
     *   命中过一次 240 就记住，后续请求直接用 2 —— 省掉那次"注定被拒"的空跑，
     *   请求量直接减半（用户账号 100% 命中 240，这一项收益最大）。
     *   换账号 / 登出必须清掉（不同账号权限不同）：见 [resetAccountScopedState]。
     *
     * ★★★ 3.14.69：**改为落盘持久化** —— 以前它是纯内存变量，划掉后台就丢，
     *   而重启后又未必能再次探明（实测退回默认档时云端回的是 224 而不是 240，
     *   降级逻辑压根不触发）⇒ 用户现象「每次重开 App 都要重新登录一次才看得到车况」。
     *   现在：只在 [ensureAccountStateLoaded] 里从磁盘恢复、只经 [setIdt2Preference] 修改。
     */
    /**
     * ★ 3.14.183：「云端回空载荷」这条日志的降噪间隔（按端点）。
     *   完整推导见 [postTokenJson] 里 `else` 分支那段注释 —— 结论是
     *   **那不是会话坏了，是控车端点"已受理/暂无结果"的正常语义**，
     *   但轮询会每轮记一条 ⇒ 只保留同端点的第一条。
     */
    private const val EMPTY_PAYLOAD_LOG_GAP_MS = 10_000L

    @Volatile private var lastEmptyPayloadEp = ""
    @Volatile private var lastEmptyPayloadLogAt = 0L

    @Volatile
    var preferIdentifierType2: Boolean = false
        private set

    /** ★★★ 3.26.134：本账号车况要用 identifierType=1（240 的第二档）。见 [CredentialManager.BYD_IDT1]。 */
    @Volatile
    var preferIdentifierType1: Boolean = false
        private set

    /** 账号级记忆是否已从磁盘读过（一次性，读回后置位）。 */
    @Volatile
    private var accountStateLoaded = false

    /**
     * ★ 3.14.69：从加密存储恢复"本账号必须走 identifierType=2"这条记忆。
     *   幂等、只在首次调用时真读一次盘 —— 放到 [postTokenJson] 最前面，零感知。
     *   ⚠ 换账号后 [resetAccountScopedState] 已清盘，所以这里读到的必定是本账号的。
     */
    fun ensureAccountStateLoaded() {
        if (accountStateLoaded) return
        accountStateLoaded = true
        try {
            preferIdentifierType1 =
                com.qinl.car.pub.CredentialManager.get(com.qinl.car.pub.CredentialManager.BYD_IDT1)
                    .trim() == "1"
            preferIdentifierType2 =
                com.qinl.car.pub.CredentialManager.get(com.qinl.car.pub.CredentialManager.BYD_IDT2)
                    .trim() == "1"
        } catch (_: Throwable) {
            preferIdentifierType1 = false
            preferIdentifierType2 = false
        }
    }

    /** ★ 3.26.134：记住/忘记「本账号车况走 idt=1」。与 idt2 互斥。 */
    private fun setIdt1Preference(v: Boolean) {
        preferIdentifierType1 = v
        if (v) setIdt2Preference(false)
        accountStateLoaded = true
        try {
            com.qinl.car.pub.CredentialManager.put(
                com.qinl.car.pub.CredentialManager.BYD_IDT1, if (v) "1" else ""
            )
        } catch (t: Throwable) {
            AppLog.add("⚠ idt1 记忆落盘异常：" + t.javaClass.simpleName)
        }
    }

    /** 置位并落盘（唯一修改入口，防止"改了内存忘了盘"再次分叉）。 */
    private fun setIdt2Preference(v: Boolean) {
        preferIdentifierType2 = v
        accountStateLoaded = true
        val want = if (v) "1" else ""
        try {
            com.qinl.car.pub.CredentialManager.put(
                com.qinl.car.pub.CredentialManager.BYD_IDT2, want
            )
            // ★★★ 2026-10-01（F5 修复）：**写后回读**。
            //   原来这里 put 完就返回，写没写进去没有任何人看 ——
            //   而 CredentialManager 有一条"Keystore 失效 → 降级只读"的路径，那时 put() 是
            //   **静默丢弃**的（saveConfig 就是为这个专门做了回读校验，这里却漏了）。
            //   后果：内存里 idt=1 生效、磁盘没写 → 重启回到 0 → 云端回 224 →
            //   「每次重开 App 都要重新登录才看得到车况」这个已宣称修好的问题**静默复发**，
            //   而且日志里一个字都没有，排查时完全无迹可寻。
            //   现在写不进就明说：本次运行不受影响（内存里已生效），只是下次冷启动会重探一次。
            val back = com.qinl.car.pub.CredentialManager.get(
                com.qinl.car.pub.CredentialManager.BYD_IDT2
            ).trim()
            if (back != want) {
                AppLog.add("⚠ idt2 记忆落盘失败（加密存储降级只读？）—— 本次运行有效，" +
                    "重启后会重新探测 identifierType（若反复出现，见设置页「保存」时的回读提示）")
            }
        } catch (t: Throwable) {
            AppLog.add("⚠ idt2 记忆落盘异常：" + t.javaClass.simpleName + "：" + (t.message ?: "无 message"))
        }
    }

    /** 登出 / 换账号时清掉账号级记忆（内存 + 磁盘一起清）。 */
    fun resetAccountScopedState() {
        setIdt2Preference(false)
        setIdt1Preference(false)
        // ★ 3.15.14（品牌通道自适应）：品牌覆盖也要清 —— 它是**上一账号 / 上一辆车**带来的，
        //   留着会让新账号第一次登录就带着别人的品牌（见 [BrandOverride]）。
        BrandOverride.reset()
    }

    /** 写一行流水（只有诊断期间挂了 [trace] 才有输出，平时零开销） */
    fun tr(s: String) {
        try { trace?.invoke(s) } catch (swE: Throwable) { AppLog.swallow("cloud.http:1032", swE) }
    }

    /** 解 respondData（AES-CBC + contentKey → JSON）。缺失/空 → null。 */
    fun decodeRespondData(response: Map<String, Any?>, contentKey: String): Any? {
        val respondData = BydJson.str(response, "respondData")
        if (respondData.isEmpty()) return null
        val plaintext = BydCrypto.aesDecryptUtf8(respondData, contentKey)
        if (plaintext.isBlank()) return null
        return BydJson.parse(plaintext.trim())
    }
}
