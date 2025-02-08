package com.qinl.car.pub.byd

/**
 * 比亚迪云客户端配置 / 会话 —— 与协议参考实现 `config.py` + `session.py` 一字不差对齐。
 *
 * 只保留**国内区**真正用到的字段（海外区那条分支整条不搬）。
 * 字段默认值必须与 Python `BydConfig` / `DeviceProfile` 的默认值一字不差 ——
 * 这些值直接参与签名与密文，改一个字符云端就拒。
 *
 * ★ 为什么默认值是「POCO F1」这种假机型：这是原版库自带的兜底值，
 *   服务器上一直就是用它跑的（App 上传的凭据里不含设备字段）。
 *   真机上会由 `DeviceFingerprint` 覆盖成真实/稳定派生的值。
 */
data class DeviceProfile(
    val ostype: String = "and",
    val imei: String = "BANGCLE01234",
    val mac: String = "00:00:00:00:00:00",
    val model: String = "POCO F1",
    val sdk: String = "35",
    val mod: String = "Xiaomi",
    val imeiMd5: String = "00000000000000000000000000000000",
    val mobileBrand: String = "XIAOMI",
    val mobileModel: String = "POCO F1",
    val deviceType: String = "0",
    val networkType: String = "wifi",
    /** 登录 inner 里的 `osVersion` 取的是**这个**字段（原版如此，别"改正"） */
    val osType: String = "15",
    /** 登录后各端点的 inner 里 `osVersion` 取的才是这个 */
    val osVersion: String = "35",
)

/**
 * 真机设备指纹 → [DeviceProfile]。
 *
 * 服务器时代这一步是「App 把 `DeviceFingerprint.get()` 的 JSON 上传，服务器写进 DeviceProfile」；
 * 现在 App 自己跑，直接在本机把它解析成 [DeviceProfile] 即可，语义完全一致。
 */
object BydDevice {
    /**
     * @param fpJson `DeviceFingerprint.get()` 的 JSON；解析失败或缺字段时回退到默认值。
     *
     * ⚠ 指纹里**没有** `os_version`（`DeviceFingerprint` 不产这个字段），
     *   所以沿用 Python 的默认值 35 —— 与服务器上的实际行为一致。
     */
    fun fromFingerprintJson(fpJson: String): DeviceProfile {
        if (fpJson.isBlank()) return DeviceProfile()
        val m = runCatching { BydJson.parse(fpJson) as? Map<*, *> }.getOrNull() ?: return DeviceProfile()
        val d = DeviceProfile()
        return DeviceProfile(
            ostype = BydJson.str(m, "ostype", d.ostype),
            imei = BydJson.str(m, "imei", d.imei),
            imeiMd5 = BydJson.str(m, "imei_md5", d.imeiMd5),
            mac = BydJson.str(m, "mac", d.mac),
            model = BydJson.str(m, "model", d.model),
            sdk = BydJson.str(m, "sdk", d.sdk),
            mod = BydJson.str(m, "mod", d.mod),
            mobileBrand = BydJson.str(m, "mobile_brand", d.mobileBrand),
            mobileModel = BydJson.str(m, "mobile_model", d.mobileModel),
            deviceType = BydJson.str(m, "device_type", d.deviceType),
            networkType = BydJson.str(m, "network_type", d.networkType),
            osType = BydJson.str(m, "os_type", d.osType),
            osVersion = BydJson.str(m, "os_version", d.osVersion),
        )
    }
}

data class BydConfig(
    val username: String,
    val password: String,
    val baseUrl: String = DEFAULT_BASE_URL,
    val appChannel: String = "99",
    val cnAppVersion: String = "9.10.2",
    val cnAppInnerVersion: String = "502",
    val targetBrand: String = "1",
    val vehicleBrand: String = "1",
    /** 网络运营商，原版默认 Unicode「无」 */
    val networkOperator: String = "\u65e0",
    val brandFlag: String = "dynasty",
    val softType: String = "0",
    val tboxVersion: String = "3",
    val isAuto: String = "1",
    /**
     * 控车 PIN（`MD5(PIN).upper()` 后下发）。
     *
     * ★ 3.14.182：为 null / 空串时**不再视为"控车不可用"** —— 照官方口径，
     * 此时跳过 `verifyControlPassword` 且下发 `commandPwd: ""`，由云端按账号设置判定
     * （见 `BydCar.commandPwd` / `buildControlInner` / `sendCommand`）。
     */
    val controlPin: String? = null,
    val device: DeviceProfile = DeviceProfile(),
    /**
     * ★★ 2026-09-30：12 小时 → 60 分钟。
     *
     * 原值 12h 抄自 Python 的 `session_ttl`，但**云端真实的会话寿命短得多**：
     * 实测同一会话 20:22 还能用、21:04 已失效（< 42 分钟）。
     * 顶着一个"本地认为有效、云端早已作废"的会话去请求，只会换回笼统的 `224`
     * （成因见 [com.qinl.car.pub.byd.BydLocal.withSession] 的说明）。
     * 缩短到 60 分钟：冷启动时若会话已老，[com.qinl.car.pub.byd.BydLocal.session] 会
     * **自动重登**，不必再让用户手动登一次。
     */
    val sessionTtlSeconds: Long = 60 * 60,
) {
    /** 与 Python `is_china_region` 同规则：base_url 含 `cn.byd.auto`。 */
    val isChinaRegion: Boolean
        get() = baseUrl.lowercase().contains("cn.byd.auto")

    companion object {
        const val DEFAULT_BASE_URL = "https://dilinksuperappserver-cn.byd.auto"
    }
}

/**
 * 登录后的会话状态 —— 与协议参考实现 `session.py` 一字不差对齐。
 *
 * ⚠ 两个派生键是**整套请求的地基**：
 *   contentKey = MD5(encryToken)  → inner 报文的 AES 加解密密钥
 *   signKey    = MD5(signToken)   → 签名串末尾的 password 项
 * 必须大写 hex。
 */
data class BydSession(
    val userId: String,
    val signToken: String,
    val encryToken: String,
    val superId: String? = null,
    /**
     * 会话建立时刻。Python 用的是 `time.monotonic()`；这里用 wall clock
     * （`SystemClock.elapsedRealtime()` 在 JVM 单测里是未实现的 stub，会让对拍跑不起来）。
     * TTL 是 12 小时的粗粒度判断，wall clock 被改时间的误差不影响正确性。
     */
    val createdAtMs: Long = System.currentTimeMillis(),
    /**
     * ★★ 2026-09-30：12 小时 → 60 分钟（与 [BydConfig.sessionTtlSeconds] 同因，见其注释）。
     * 云端会话活得比 12 小时短得多，本地 TTL 撑太久只会让我们拿着死令牌去打云。
     */
    val ttlSeconds: Long = 60 * 60,
) {
    /** 外层报文的 identifier / MQTT 用户名：优先 superId。 */
    val effectiveApiIdentifier: String
        get() = if (!superId.isNullOrEmpty()) superId else userId

    fun contentKey(): String = BydCrypto.md5Hex(encryToken)

    fun signKey(): String = BydCrypto.md5Hex(signToken)

    val isExpired: Boolean
        get() = (System.currentTimeMillis() - createdAtMs) >= ttlSeconds * 1000
}
