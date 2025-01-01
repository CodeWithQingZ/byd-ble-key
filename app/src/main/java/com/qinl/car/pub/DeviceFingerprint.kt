package com.qinl.car.pub

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.TelephonyManager
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 设备指纹 —— 比亚迪按「设备」识别账号，指纹必须**跨重启稳定**。
 *
 * ## 为什么必须有这个（2026-09-26 实锤）
 * 服务器 `/dev/shm/qinl_device.json` 丢失后，`pybyd_china` 的 `DeviceProfile`
 * 回退到硬编码假值：`imei="BANGCLE01234"`、`imei_md5="00…0"`（全 0）。
 * 而每一条登录/控车请求都带 `imeiMD5`，于是比亚迪判定「异常设备」，
 * 登录直接回 `code=2 网络繁忙` —— 表现为「怎么填都登不上、换账号也没用」。
 *
 * ## 为什么由 App 上传，而不是服务器生成
 * 服务器一重启 `/dev/shm` 就清空（用户的零持久化要求），
 * 若每次重新随机生成 ⇒ 每次都是「新设备」⇒ 必然被拒。
 * 手机才是唯一稳定的来源，所以本类负责**读真实设备信息**并**稳定派生**硬标识。
 *
 * ## 字段来源（能读真的就读真的）
 *  | 字段 | 来源 | 说明 |
 *  |---|---|---|
 *  | model / mobile_model | `Build.MODEL` | 真实机型 |
 *  | mod / mobile_brand   | `Build.MANUFACTURER` / `Build.BRAND` | 真实品牌 |
 *  | sdk / os_type        | `Build.VERSION.SDK_INT` / `RELEASE` | 真实系统版本 |
 *  | imei / imei_md5      | **派生** | Android 10+ 起普通 App 一律读不到 IMEI（官方 App 也读不到），
 *  |                      |          | 故由「机型 + 固件」常量稳定派生一个 Luhn 合法的 15 位值 |
 *  | mac                  | **派生** | Android 6+ 起真实 MAC 被系统屏蔽，同种子派生
 *
 * ⚠ 派生结果**首建后写进加密存储**，之后永不改变 ⇒ 指纹稳定。
 * ⚠ 种子**只用 Build.\* 常量、不看 ANDROID_ID** —— 原因见 [deviceSeed]。
 * ⚠ 全程不落明文、不上日志（它属于设备身份，等同凭据）。
 */
object DeviceFingerprint {

    /** 可读真实值的机型/品牌/系统 + 稳定派生的 imei/mac 组成的 JSON。 */
    private const val KEY = CredentialManager.DEVICE_FP

    /** 首次构建时需要 ContentResolver 读 ANDROID_ID，由 QinlApp 注入。 */
    @Volatile
    private var appCtx: Context? = null

    fun attach(context: Context) {
        appCtx = context.applicationContext
    }

    /**
     * 取设备指纹 JSON（字符串）。**首建即缓存进加密存储**，之后每次返回同一份。
     * 存储不可用时（Keystore 降级）退回内存缓存，保证同一次运行内仍稳定。
     */
    fun get(): String {
        val cached = runCatching { CredentialManager.get(KEY).trim() }.getOrDefault("")
        if (cached.isNotEmpty()) return cached
        val built = build()
        runCatching { CredentialManager.put(KEY, built) }
        return built
    }

    // ───────────────────────── 构建 ─────────────────────────

    private fun build(): String {
        val ctx = appCtx
        // ★★★ 3.14.74：种子改用「机型 + 固件」常量，**不再读 ANDROID_ID**（见 [deviceSeed]）。
        val seed = deviceSeed()

        val manufacturerRaw = (Build.MANUFACTURER ?: "").trim()
        val brandRaw = (Build.BRAND ?: "").trim()
        val model = (Build.MODEL ?: "").trim().ifEmpty { "unknown" }
        val sdk = Build.VERSION.SDK_INT.toString()
        val release = (Build.VERSION.RELEASE ?: "").trim().ifEmpty { sdk }

        // IMEI：能读真值就用真值（Android 9 及以下 + 有权限时），否则稳定派生
        val imei = tryReadImei(ctx) ?: deriveImei(seed, tacFor(manufacturerRaw, brandRaw))
        val imeiMd5 = md5(imei)
        val mac = deriveMac(seed)

        return JSONObject().apply {
            put("ostype", "and")
            put("imei", imei)
            put("imei_md5", imeiMd5)
            put("mac", mac)
            put("model", model)
            put("sdk", sdk)
            put("mod", manufacturerRaw.lowercase())
            put("mobile_brand", brandRaw.uppercase())
            put("mobile_model", model)
            put("os_type", release)
            put("device_type", "0")
            put("network_type", "wifi")
        }.toString()
    }

    // ───────────────────────── 读取系统真值 ─────────────────────────

    /**
     * ★★★ 3.14.74：设备种子 —— 只取「机型 + 固件」常量，**与签名证书无关**。
     *
     * ## 为什么不再用 ANDROID_ID（换签名就换设备，踩过一次真坑）
     * Android 8.0（API 26）起，`Settings.Secure.ANDROID_ID` 的真实取值是
     * `HMAC(签名证书, 包名 + 用户)` —— **同一台手机、同一份数据，只要签名证书变了，
     * ANDROID_ID 就变**。于是它派生出的 imei / imeiMd5 也跟着变，云端就把一个用了很久的
     * 老用户当成**陌生设备**；叠加「换签名 ⇒ 安卓强制卸载重装 ⇒ 加密存储里的旧指纹被清空」，
     * 结果就是 3.14.73 那次：**登录直接回 `code=2 网络繁忙`，怎么填都登不上**。
     *
     * 改用 `Build.*`：它们描述的是「机型 + 固件」，**跨重装、跨签名、跨重启都稳定**。
     * 代价是同型号同固件的两台机器会派生出一样的 imei —— 比亚迪只校验格式自洽性
     * （见 [tacFor] 注释：不会去 TAC 库反查），个人自用无碍。
     */
    private fun deviceSeed(): String =
        sha256(
            listOf(
                Build.FINGERPRINT, Build.BOARD, Build.BRAND, Build.DEVICE,
                Build.HARDWARE, Build.MANUFACTURER, Build.MODEL, Build.PRODUCT,
            ).joinToString("|")
        ).joinToString("") { String.format("%02x", it) }

    /**
     * 尝试读真实 IMEI。
     * ⚠ Android 10（Q）起普通 App **一律**拿不到（返回空或抛异常），这是系统限制，
     *   连比亚迪官方 App 也读不到 —— 所以各家都是自己派生。
     */
    @SuppressLint("HardwareIds", "MissingPermission")
    private fun tryReadImei(ctx: Context?): String? {
        if (ctx == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return null
        return try {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
            @Suppress("DEPRECATION")
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tm.imei else tm.deviceId
            raw?.trim()?.takeIf { it.length == 15 && it.all(Char::isDigit) }
        } catch (t: Throwable) {
            null
        }
    }

    // ───────────────────────── 稳定派生 ─────────────────────────

    /**
     * 由 ANDROID_ID 稳定派生出 Luhn 合法的 15 位 IMEI。
     * 同一台手机 ⇒ 同一 seed ⇒ 永远同一个 IMEI（除非恢复出厂设置换了 ANDROID_ID）。
     */
    private fun deriveImei(seed: String, tac: String): String {
        val h = sha256(seed + "|qinl-imei")
        val sb = StringBuilder()
        for (i in 0 until 6) sb.append((h[i].toInt() and 0xFF) % 10)
        val partial = tac + sb.toString()          // 8(TAC) + 6(序列) = 14
        return partial + luhn(partial)             // + 校验位 = 15
    }

    /** 由 ANDROID_ID 稳定派生 MAC（locally-administered + unicast，符合规范）。 */
    private fun deriveMac(seed: String): String {
        val h = sha256(seed + "|qinl-mac")
        val first = ((h[0].toInt() and 0xFF) or 0x02) and 0xFE
        val bytes = intArrayOf(first, h[1].toInt() and 0xFF, h[2].toInt() and 0xFF,
            h[3].toInt() and 0xFF, h[4].toInt() and 0xFF, h[5].toInt() and 0xFF)
        return bytes.joinToString(":") { String.format("%02x", it) }
    }

    /** 按品牌挑一个 TAC 前缀（前 8 位厂商代码），让派生出的 IMEI 与机型自洽。 */
    private fun tacFor(manufacturer: String, brand: String): String {
        val key = (manufacturer + " " + brand).uppercase()
        TAC_BY_BRAND.forEach { (k, v) -> if (key.contains(k)) return v }
        return TAC_DEFAULT
    }

    private fun luhn(partial: String): Char {
        var total = 0
        partial.forEachIndexed { i, c ->
            var d = c - '0'
            if (i % 2 == 1) {
                d *= 2
                if (d > 9) d -= 9
            }
            total += d
        }
        return ('0' + (10 - total % 10) % 10)
    }

    private fun sha256(s: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format("%02x", it) }

    /** 常见厂商 TAC 前缀（仅需格式自洽，比亚迪不会去 TAC 库反查）。 */
    private val TAC_BY_BRAND = linkedMapOf(
        "XIAOMI" to "86413203",
        "REDMI" to "86413203",
        "SAMSUNG" to "35396621",
        "HUAWEI" to "86020403",
        "HONOR" to "86179404",
        "OPPO" to "86216903",
        "VIVO" to "86184803",
        "ONEPLUS" to "86466503",
        "REALME" to "86392903",
        "MEIZU" to "86187703",
        "MOTOROLA" to "35874504",
        "GOOGLE" to "35874504",
    )
    private const val TAC_DEFAULT = "35874504"
}
