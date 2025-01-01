package com.qinl.car.pub.byd

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 比亚迪云通信的加密原语 —— 从服务器 `pybyd_china/_crypto` **1:1 移植**。
 *
 * ★ 这层不是我们发明的，是比亚迪云**强制的准入格式**（全本地化后 App 必须自己实现）：
 *   · 请求 body 永远是 `{"request":"<WBSK 密文>"}`，响应也是密文 —— 不套这层，云端直接拒；
 *   · 云端还会验 `sign`（sha1_mixed）与 `checkcode`（SHA256），signKey 来自登录返回的 token。
 *
 * ★ 正确性靠对拍保证，不是靠肉眼：`BydCryptoSelftest` 读 PC 上原版 Python 生成的
 *   `byd_kotlin/vectors.json`，逐字段比对。改这里必须先让对拍全绿。
 *
 * ★ 刻意**只用纯 JVM API**（不用 android.util.Base64 / org.json）：
 *   unit test 跑在 JVM 上，Android 那两个类会抛 "not mocked"；
 *   而 minSdk=25 又用不了 `java.util.Base64`（API 26+）。所以 Base64 自己实现。
 */
internal object BydCrypto {

    private val ZERO_IV = ByteArray(16)

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    // ── hex ───────────────────────────────────────────────────────────────

    fun toHex(bytes: ByteArray, upper: Boolean = false): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return if (upper) sb.toString().uppercase() else sb.toString()
    }

    fun fromHex(value: String): ByteArray {
        var t = value.trim()
        if (t.startsWith("0x") || t.startsWith("0X")) t = t.substring(2)
        require(t.length % 2 == 0) { "hex length must be even (got ${t.length})" }
        val out = ByteArray(t.length / 2)
        for (i in out.indices) {
            out[i] = ((hexVal(t[i * 2]) shl 4) or hexVal(t[i * 2 + 1])).toByte()
        }
        return out
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> throw IllegalArgumentException("bad hex char: $c")
    }

    // ── 哈希 ──────────────────────────────────────────────────────────────

    /** MD5，**大写** hex（照 hashing.py 的 md5_hex）。 */
    fun md5Hex(value: String): String =
        toHex(MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8)), upper = true)

    /** SHA-256，**小写** hex（照 hashlib.sha256().hexdigest()）。 */
    fun sha256Hex(value: String): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

    /** MD5 原始 16 字节（手表域 watchKeyCandidates 用）。 */
    fun md5Bytes(value: String): ByteArray =
        MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))

    /**
     * AES/CBC/PKCS5Padding，**零 IV**，密钥为**原始字节**，返回大写 hex。
     * 照 autokey `aesCbcEncryptHex(str, bArr)`（BydDk 实现）——手表域 encryData 用。
     */
    fun aesCbcEncryptHexBytes(plaintext: String, key: ByteArray): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ZERO_IV))
        return toHex(c.doFinal(plaintext.toByteArray(Charsets.UTF_8)), upper = true)
    }

    /** AES/CBC/PKCS5Padding 解密，密钥为原始字节，返回 UTF-8 串；失败抛异常。 */
    fun aesCbcDecryptBytes(cipherBytes: ByteArray, key: ByteArray): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ZERO_IV))
        return String(c.doFinal(cipherBytes), Charsets.UTF_8)
    }

    /**
     * HMAC-SHA256，**大写** hex。
     * 照 autokey `hmacSha256HexUpper(key, msg)`（BydDk 实现）——手表域 sign 用。
     */
    fun hmacSha256HexUpper(key: String, msg: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return toHex(mac.doFinal(msg.toByteArray(Charsets.UTF_8)), upper = true)
    }

    /** 是否纯 hex 串。 */
    fun isHex(value: String): Boolean =
        value.isNotEmpty() && value.length % 2 == 0 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** 登录 inner 的 AES 密钥 = md5(md5(password))。 */
    fun pwdLoginKey(password: String): String = md5Hex(md5Hex(password))

    /**
     * `sha1_mixed` —— 签名用（hashing.py:20）。
     *
     * 三步，一步都不能少（这是最容易写错、也最容易"看起来对"的地方）：
     *   1. SHA1 → 20 字节；
     *   2. 每字节转 2 位 hex：**偶数下标用大写、奇数下标用小写**；
     *   3. 遍历结果串，**丢掉"偶数位置上出现的字符 '0'"**（不是丢所有 0）。
     *
     * 实测基准（vectors.json）：`sha1_mixed("qinl-sign-string-test")`
     *   = `FF3cF68a9735825E553EA3c489e7F9bD2821Bc9`
     */
    fun sha1Mixed(value: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (i in digest.indices) {
            val h = String.format("%02x", digest[i].toInt() and 0xFF)
            sb.append(if (i % 2 == 0) h.uppercase() else h)
        }
        val mixed = sb.toString()
        val out = StringBuilder(mixed.length)
        for (j in mixed.indices) {
            if (mixed[j] == '0' && j % 2 == 0) continue
            out.append(mixed[j])
        }
        return out.toString()
    }

    /**
     * CN 外层信封的 checkcode = SHA256(紧凑 JSON)。
     *
     * ⚠ 入参必须是**已经序列化好的紧凑 JSON**，且键顺序必须与 Python dict 的插入顺序一致
     *   （Python 用 `json.dumps(..., separators=(",",":"), ensure_ascii=False)`）。
     *   ⇒ 用 [BydJson.compact] + `LinkedHashMap`，**不要**用 `JSONObject`（HashMap 无序）。
     */
    fun cnCheckcode(compactJson: String): String = sha256Hex(compactJson)

    // ── 签名 ──────────────────────────────────────────────────────────────

    /**
     * `build_cn_sign_string`（signing.py:22）：
     * 按 key **字典序**排序，`k=v` 用 `&` 连接，末尾追加 `&password=<signKey>`；
     * 值为 null 时写成字面量 `null`（照 JS 的 `String(null)`）。
     */
    fun buildCnSignString(fields: Map<String, Any?>, password: String): String {
        val sb = StringBuilder()
        for (k in fields.keys.sorted()) {
            sb.append(k).append('=').append(cnSignValue(fields[k])).append('&')
        }
        sb.append("password=").append(password)
        return sb.toString()
    }

    private fun cnSignValue(v: Any?): String = v?.toString() ?: "null"

    // ── AES-128-CBC（零 IV + PKCS7）────────────────────────────────────────

    /** 加密后返回**大写** hex（照 aes_encrypt_hex）。 */
    fun aesEncryptHex(plaintext: String, keyHex: String): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fromHex(keyHex), "AES"), IvParameterSpec(ZERO_IV))
        return toHex(c.doFinal(plaintext.toByteArray(Charsets.UTF_8)), upper = true)
    }

    /** 从 hex 密文解密成 UTF-8 串（照 aes_decrypt_utf8）。 */
    fun aesDecryptUtf8(cipherHex: String, keyHex: String): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(fromHex(keyHex), "AES"), IvParameterSpec(ZERO_IV))
        return String(c.doFinal(fromHex(cipherHex)), Charsets.UTF_8)
    }

    // ── Base64（自实现：见类注释的 API 兼容原因）──────────────────────────

    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun b64Encode(data: ByteArray): String {
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 2 < data.size) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or
                    ((data[i + 1].toInt() and 0xFF) shl 8) or
                    (data[i + 2].toInt() and 0xFF)
            sb.append(B64[(n ushr 18) and 63])
                .append(B64[(n ushr 12) and 63])
                .append(B64[(n ushr 6) and 63])
                .append(B64[n and 63])
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = (data[i].toInt() and 0xFF) shl 16
                sb.append(B64[(n ushr 18) and 63]).append(B64[(n ushr 12) and 63]).append("==")
            }
            2 -> {
                val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8)
                sb.append(B64[(n ushr 18) and 63])
                    .append(B64[(n ushr 12) and 63])
                    .append(B64[(n ushr 6) and 63])
                    .append('=')
            }
        }
        return sb.toString()
    }

    fun b64Decode(value: String): ByteArray {
        val t = value.trim().filter { !it.isWhitespace() }
        val pad = when {
            t.endsWith("==") -> 2
            t.endsWith("=") -> 1
            else -> 0
        }
        val core = if (pad > 0) t.substring(0, t.length - pad) else t
        val out = ByteArray(core.length * 6 / 8)
        var buf = 0
        var bits = 0
        var oi = 0
        for (ch in core) {
            val v = B64.indexOf(ch)
            require(v >= 0) { "bad base64 char: $ch" }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[oi++] = ((buf ushr bits) and 0xFF).toByte()
            }
        }
        return out
    }
}
