package com.qinl.car.pub.cloud

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 手表云端协议的原生加解密原语 —— 逐字移植自服务器 watch_crypto.py
 * （该文件本身是与 libwatch_crypto.so 的 Unicorn 实测对拍产物）。
 *
 * 已实测固定向量（见 [selftest]）：
 *   obfMd5("abc")                                    = 28e17f723cd24fb0d6963f7d90015098
 *   hmacSha256Hex("hello","key")                     = 9307B3B9…8B7B（大写）
 *   aes256CbcEncryptBase64Key("HELLO-WORLD-1234",…)  = EE4CA93A…3380（大写 hex）
 */
object WatchCipher {

    private val ZERO16 = ByteArray(16)

    // ─────────────────────── obfMd5 ───────────────────────

    /**
     * obfMd5：标准 MD5 摘要按 **4 字节块重排 [3,1,2,0]**，输出小写 hex。
     * 用于 ct.b() 里 checkcode = obfMd5(已追加 7 个设备字段的 body)。
     */
    fun obfMd5(s: String): String = obfMd5(s.toByteArray(Charsets.UTF_8))

    fun obfMd5(s: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(s)
        val out = ByteArray(16)
        System.arraycopy(d, 12, out, 0, 4)
        System.arraycopy(d, 4, out, 4, 4)
        System.arraycopy(d, 8, out, 8, 4)
        System.arraycopy(d, 0, out, 12, 4)
        return WatchPy.bytesToHex(out)
    }

    // ─────────────────────── HMAC-SHA256 ───────────────────────

    /** hmacSha256Hex：HMAC-SHA256 → **大写** hex（native @0x1c4d8 实测）。 */
    fun hmacSha256Hex(text: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return WatchPy.bytesToHexUpper(mac.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    // ─────────────── AES-256-CBC（key 为 base64）───────────────

    private fun key32(keyB64: String): ByteArray {
        val raw = WatchPy.b64d(keyB64)
        return if (raw.size >= 32) raw.copyOf(32) else raw + ByteArray(32 - raw.size)
    }

    private fun aes(): Cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")

    /**
     * aes256CbcEncryptBase64Key：AES-256-CBC，key = **base64 解码后取前 32 字节**，
     * IV = 全零 16 字节，PKCS7 填充，输出**大写 hex**（不是 base64）。
     */
    fun aes256CbcEncryptBase64Key(plain: String, keyB64: String): String {
        val c = aes()
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32(keyB64), "AES"), IvParameterSpec(ZERO16))
        return WatchPy.bytesToHexUpper(c.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    /** aes256CbcDecryptBase64Key：与加密对称，输入大写/小写 hex 均可。 */
    fun aes256CbcDecryptBase64Key(cipherHex: String, keyB64: String): String {
        val c = aes()
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32(keyB64), "AES"), IvParameterSpec(ZERO16))
        return String(c.doFinal(WatchPy.hexToBytes(cipherHex)), Charsets.UTF_8)
    }

    // ─────────────────────── 签名 ───────────────────────

    /**
     * buildWatchSign（s3.java i()）：key 字典序排序 → 跳过 key=="sign" →
     * 每项拼 `k=v&` → 末尾追加 `password=<signKey>` → hmacSha256Hex(该串, signKey)。
     */
    fun buildWatchSign(params: Map<String, String>, signKey: String): String {
        val sb = StringBuilder()
        for (k in params.keys.sorted()) {
            if (k == "sign") continue
            sb.append(k).append('=').append(params[k]).append('&')
        }
        sb.append("password=").append(signKey)
        return hmacSha256Hex(sb.toString(), signKey)
    }

    // ─────────────────────── 自检 ───────────────────────

    /** 用服务器实测值做对拍，返回 "" 表示全部通过。 */
    fun selftest(): String {
        val sb = StringBuilder()
        fun chk(name: String, got: String, exp: String) {
            if (got != exp) sb.append(name).append(" 期望=").append(exp)
                .append(" 实得=").append(got).append("；")
        }
        chk("obfMd5(abc)", obfMd5("abc"), "28e17f723cd24fb0d6963f7d90015098")
        chk("obfMd5(hello)", obfMd5("hello"), "1017c592bc4b2a76b9719d915d41402a")
        chk(
            "hmacSha256Hex(hello,key)", hmacSha256Hex("hello", "key"),
            "9307B3B915EFB5171FF14D8CB55FBCC798C6C0EF1456D66DED1A6AA723A58B7B"
        )
        val kb = WatchPy.b64e(ByteArray(32) { it.toByte() })
        chk(
            "aes256CbcEncryptBase64Key", aes256CbcEncryptBase64Key("HELLO-WORLD-1234", kb),
            "EE4CA93AFD4C8B1E460DFB559D69889A27053AAF1B5C487D3611E5FC45843380"
        )
        chk(
            "buildWatchSign", buildWatchSign(
                linkedMapOf("watchImei" to "AAA", "reqTimestamp" to "123", "watchModel" to "WATCH"), "AAA"
            ),
            "AFAFD978485984C510133463F9C8B3470DB017A0FF273BCB22CCBC9B116DEC91"
        )
        return sb.toString()
    }
}
