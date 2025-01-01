package com.qinl.car.pub.cloud

import android.util.Base64

/**
 * Python 兼容小工具 —— 因为比亚迪手表通道的 **请求体是 Python 风格 JSON**：
 *
 *   json.dumps(d, ensure_ascii=False)  ->  {"k": "v", "k2": "v2"}    （冒号/逗号后**有空格**）
 *
 * 服务端签名与加密都作用在这个字符串上，所以 **Android 的 JSONObject.toString()
 * 产出的紧凑格式（无空格）是错的**，必须逐字复刻 Python 的序列化。
 *
 * 已实测对照的固定向量见 [WatchChan.selftest]。
 */
object WatchPy {

    /** Python json.dumps 的字符串字面量（ensure_ascii=False）。 */
    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** 值 → Python json.dumps 字面量。 */
    fun value(o: Any?): String = when (o) {
        null -> "null"
        is String -> quote(o)
        is Boolean -> if (o) "true" else "false"
        is Number -> o.toString()
        is Map<*, *> -> o.entries.joinToString(", ", "{", "}") { (k, v) ->
            quote(k.toString()) + ": " + value(v)
        }
        is Iterable<*> -> o.joinToString(", ", "[", "]") { value(it) }
        else -> quote(o.toString())
    }

    /** 便捷构造（LinkedHashMap 保序，与 Python dict 一致）。 */
    fun obj(vararg pairs: Pair<String, Any?>): String =
        pairs.joinToString(", ", "{", "}") { (k, v) -> quote(k) + ": " + value(v) }

    // ───────────────────────── 字节/编码 ─────────────────────────

    private const val HEX = "0123456789abcdef"

    fun bytesToHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 15])
        }
        return sb.toString()
    }

    fun bytesToHexUpper(b: ByteArray): String = bytesToHex(b).uppercase()

    fun hexToBytes(s: String): ByteArray {
        val t = s.trim()
        val out = ByteArray(t.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(t[i * 2], 16) shl 4) or
                Character.digit(t[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    /** 容错 base64 解码（Java Base64.decode 对缺省 padding 已宽容，这里再兜一层）。 */
    fun b64d(s: String): ByteArray {
        val t = s.trim()
        val pad = (4 - t.length % 4) % 4
        val fixed = if (pad > 0) t + "=".repeat(pad) else t
        return try {
            Base64.decode(fixed, Base64.DEFAULT)
        } catch (_: Throwable) {
            Base64.decode(t, Base64.DEFAULT)
        }
    }

    fun b64e(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)

    /** Kotlin 侧实现 Python 的 str()：0 必须保留成 "0"，null → ""。 */
    fun s(v: Any?): String = if (v == null) "" else v.toString()
}
