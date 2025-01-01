package com.qinl.car.pub.cloud

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 比亚迪手表端云信封 / 签名实现（对齐 HarmonyOS watchkit 的 cloud/CloudCrypto.ets）。
 *
 * 协议文档（PROTOCOL_EXPORT_登录与钥匙绑定.md）已【实证】的算法骨架：
 *   encryData = AES-256-CBC(零 IV, key) → 大写 HEX
 *   sign      = HMAC-SHA256("k1=v1&k2=v2&…&password=<key>", key)，键字典序排序，结尾固定拼 password=<key>
 *
 * ⚠ 以下 3 处必须与 CloudCrypto.ets 逐字对齐（文档未给，需从鸿蒙工程 cloud/CloudCrypto.ets 校准）：
 *   1) AES_TRANSFORM 的填充方式（默认 PKCS5Padding，官方若是 NoPadding/ZeroPadding 改这里）
 *   2) prepareAesKey 的密钥准备（默认 UTF-8 字节、不足/超出按 32 字节规整；官方若是 hex 解码或 SHA256 改这里）
 *   3) HMAC 输出大小写（默认小写 hex；官方若是大写改 HEX_LOWER 标记）
 * 这 3 处若不对，服务器会回 224 / 签名错，日志里能直接看到请求体与响应，便于对照修正。
 */
object CloudCrypto {

    /** AES 工作模式 + 填充。官方若是 "AES/CBC/NoPadding" 直接改这里。 */
    private const val AES_TRANSFORM = "AES/CBC/PKCS5Padding"

    /** HMAC 输出是否小写（true=小写，false=大写）。文档未标注，HarmonyOS 多为小写。 */
    private const val HMAC_LOWER = true

    private val ZERO_IV = ByteArray(16)

    /**
     * 把原始 key 字符串（watchImei / encryToken / signToken）规整为 32 字节 AES 密钥。
     * ★ 对照 CloudCrypto.ets 的密钥准备逻辑；官方若是 hex 解码或做 SHA256，改这里。
     */
    fun prepareAesKey(raw: String): ByteArray {
        // 情况 A：原始串本身就是 32 位 hex（16 字节）→ 解码成 16 字节不够 32，
        //   这种情况需要调用方决定（多数 BYD 接口 key 是 32 ASCII 字符，刚好 32 字节）。
        val b = raw.toByteArray(Charsets.UTF_8)
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOf(32)
            else -> b + ByteArray(32 - b.size) // 末尾补零（★ 若官方是 SHA256(raw) 则改 sha256(raw)）
        }
    }

    /** 备选：SHA256(raw) 取前 32 字节作为密钥（官方若用这种派生时启用）。 */
    fun prepareAesKeySha256(raw: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))

    /** 业务体明文 → AES-256-CBC(零 IV) → 大写 HEX，写入 encryData 字段。 */
    fun aes256CbcEncryptHexUpper(plainJson: String, key32: ByteArray): String {
        val cipher = Cipher.getInstance(AES_TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), IvParameterSpec(ZERO_IV))
        val enc = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        return enc.joinToString("") { "%02X".format(it) }
    }

    /** 业务体明文 → AES-256-CBC(零 IV) → 小写 HEX（部分接口 key 也走小写，统一可调）。 */
    fun aes256CbcEncryptHexLower(plainJson: String, key32: ByteArray): String =
        aes256CbcEncryptHexUpper(plainJson, key32).lowercase()

    /** 大写/小写 HEX 密文 → 解密 → 明文（车辆信息 respondData 解密用，key=encryToken）。 */
    fun aes256CbcDecryptHex(hexCipher: String, key32: ByteArray): String {
        val bytes = hexToBytes(hexCipher)
        val cipher = Cipher.getInstance(AES_TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), IvParameterSpec(ZERO_IV))
        val dec = cipher.doFinal(bytes)
        // 去 PKCS5 填充（若官方用 NoPadding，去掉 PKCS5 也没影响；末尾 0x00 也清掉保险）
        val trimmed = dec.dropLastWhile { it == 0.toByte() }
        return String(trimmed.toByteArray(), Charsets.UTF_8)
    }

    /** 计算 HMAC-SHA256 签名串的 hex。sign 自身不入串；结尾由 buildSignString 拼 password=<key>。 */
    fun hmacSha256(signStr: String, key32: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key32, "HMACSHA256"))
        val raw = mac.doFinal(signStr.toByteArray(Charsets.UTF_8))
        val hex = raw.joinToString("") { "%02x".format(it) }
        return if (HMAC_LOWER) hex else hex.uppercase()
    }

    /**
     * 构造签名串：k1=v1&k2=v2&…&password=<key>。
     * 键按字典序排序，sign 自身不入串；结尾固定拼 password=<key>（<key> 即当前签名密钥字符串）。
     */
    fun buildSignString(params: Map<String, String>, passwordKey: String): String {
        val keys = params.keys.sorted()
        val sb = StringBuilder()
        for (k in keys) {
            if (sb.isNotEmpty()) sb.append("&")
            sb.append(k).append("=").append(params[k].orEmpty())
        }
        sb.append("&password=").append(passwordKey)
        return sb.toString()
    }

    /** hex → byte[]。 */
    fun hexToBytes(s: String): ByteArray {
        val t = s.replace(" ", "")
        val out = ByteArray(t.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(t[i * 2], 16) shl 4) +
                Character.digit(t[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    /** 标准 base64 解码（部分字段可能用 b64 而非 hex）。 */
    fun b64Decode(s: String): ByteArray = Base64.decode(s, Base64.DEFAULT)

    /** 标准 base64 编码。 */
    fun b64Encode(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
}
