package com.qinl.car.pub.byd

/**
 * 紧凑 JSON 序列化 —— 等价于 Python 的
 * `json.dumps(obj, separators=(",",":"), ensure_ascii=False)`。
 *
 * ★ 为什么必须自己写，而不能用 org.json / JSONObject：
 *   1. **键顺序**：Python dict 保插入序，而 `JSONObject` 底层是 `HashMap`，键序随机 ——
 *      而 `checkcode = SHA256(紧凑JSON)` 和 `encryData = AES(紧凑JSON)` 都**依赖字节级顺序**，
 *      顺序一变，签名和密文全错，云端直接拒。⇒ 必须用 `LinkedHashMap` + 手写序列化。
 *   2. **单元测试**：JVM 上 `org.json` 是未实现的 stub，会抛 "not mocked"。
 *
 * ★ `ensure_ascii=False` 的含义：中文**原样输出**（不转成 `\uXXXX`）。
 *   所以这里对非 ASCII 字符不转义，只转义 JSON 规定的必须转义字符。
 */
internal object BydJson {

    /** 序列化为紧凑 JSON（无空格，中文原样）—— 等价 `ensure_ascii=False`。 */
    fun compact(value: Any?): String = write0(value, escapeNonAscii = false)

    /**
     * 序列化为紧凑 JSON，**非 ASCII 一律转成 `\uXXXX`** —— 等价 `ensure_ascii=True`。
     *
     * ★ 为什么要有两个：原版里这两个是**混着用的**，而且不能互换。
     *   · `login_cn.py:55` / `cn_envelope.py:78` 加密 inner 时写的是
     *     `json.dumps(inner, separators=(",",":"))` —— **没带** `ensure_ascii=False`，
     *     于是走 Python 默认的 `ensure_ascii=True`，中文被转义成 `\u65e0`；
     *   · 而 outer 的 checkcode（`hashing.py:55`）明确写了 `ensure_ascii=False`，中文原样。
     *   同一条请求里 inner 被转义、outer 不转义，拼错就是签名/密文全错。
     */
    fun compactAscii(value: Any?): String = write0(value, escapeNonAscii = true)

    private fun write0(value: Any?, escapeNonAscii: Boolean): String {
        val sb = StringBuilder(256)
        write(sb, value, escapeNonAscii)
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    private fun write(sb: StringBuilder, v: Any?, escapeNonAscii: Boolean) {
        when (v) {
            null -> sb.append("null")
            is String -> writeString(sb, v, escapeNonAscii)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(v.toString())
            is Double -> sb.append(numLiteral(v))
            is Float -> sb.append(numLiteral(v.toDouble()))
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, vv) in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k?.toString() ?: "null", escapeNonAscii)
                    sb.append(':')
                    write(sb, vv, escapeNonAscii)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (e in v) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, e, escapeNonAscii)
                }
                sb.append(']')
            }
            is Array<*> -> write(sb, v.toList(), escapeNonAscii)
            else -> writeString(sb, v.toString(), escapeNonAscii)
        }
    }

    /** 照 Python 的浮点字面量风格（整数值带 `.0`）。本项目的报文里几乎全是字符串/整数。 */
    private fun numLiteral(d: Double): String {
        if (d.isNaN()) return "NaN"
        if (d.isInfinite()) return if (d > 0) "Infinity" else "-Infinity"
        return if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) {
            d.toLong().toString() + ".0"
        } else {
            d.toString()
        }
    }

    private fun writeString(sb: StringBuilder, s: String, escapeNonAscii: Boolean) {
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
                else ->
                    // Python 的 ESCAPE_ASCII 规则：只放行 0x20~0x7E，其余一律 \uXXXX
                    if (c.code < 0x20 || (escapeNonAscii && c.code > 0x7E)) {
                        sb.append(String.format("\\u%04x", c.code))
                    } else {
                        sb.append(c)
                    }
            }
        }
        sb.append('"')
    }

    // ── 便捷构造（保持插入顺序，语义与 Python dict 一致）────────────────

    fun obj(vararg pairs: Pair<String, Any?>): LinkedHashMap<String, Any?> {
        val m = LinkedHashMap<String, Any?>(pairs.size * 2)
        for ((k, v) in pairs) m[k] = v
        return m
    }

    // ── 解析 ─────────────────────────────────────────────────────────────
    // 还是那两条理由：org.json 在 JVM 单测里是 stub，且必须保序。
    // 返回值与 Python `json.loads` 的结构一一对应：
    //   object → LinkedHashMap<String, Any?>（保序）
    //   array  → List<Any?>
    //   整数   → Long       小数 → Double
    //   string → String     true/false → Boolean     null → null

    fun parse(text: String): Any? = JsonParser(text).run()

    /** 取 map 里的字符串（数字/布尔也按字面量转串），缺失返回 defaultValue。 */
    fun str(m: Map<*, *>?, key: String, defaultValue: String = ""): String =
        when (val v = m?.get(key)) {
            null -> defaultValue
            is String -> v
            else -> v.toString()
        }

    private class JsonParser(private val s: String) {
        private var i = 0

        fun run(): Any? {
            val v = value()
            skipWs()
            return v
        }

        private fun fail(msg: String): Nothing =
            throw IllegalArgumentException("JSON 解析失败 @$i：$msg")

        private fun skipWs() {
            while (i < s.length) {
                val c = s[i]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++ else break
            }
        }

        private fun value(): Any? {
            skipWs()
            if (i >= s.length) fail("意外结束")
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { lit("true"); true }
                'f' -> { lit("false"); false }
                'n' -> { lit("null"); null }
                else -> num()
            }
        }

        private fun lit(w: String) {
            if (!s.startsWith(w, i)) fail("期望 $w")
            i += w.length
        }

        private fun obj(): LinkedHashMap<String, Any?> {
            i++ // 吃掉 '{'
            val m = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                skipWs()
                val k = value()
                if (k !is String) fail("对象键必须是字符串")
                skipWs()
                if (i >= s.length || s[i] != ':') fail("期望 ':'")
                i++
                m[k] = value()
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == '}') { i++; return m }
                fail("期望 ',' 或 '}'")
            }
        }

        private fun arr(): List<Any?> {
            i++ // 吃掉 '['
            val out = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                out.add(value())
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == ']') { i++; return out }
                fail("期望 ',' 或 ']'")
            }
        }

        private fun str(): String {
            i++ // 吃掉开头 '"'
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("字符串未闭合")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c != '\\' -> sb.append(c)
                    else -> {
                        if (i >= s.length) fail("转义未闭合")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("\\u 缺 4 位十六进制")
                                val hex = s.substring(i, i + 4)
                                val code = hex.toIntOrNull(16) ?: fail("\\u 非法：$hex")
                                i += 4
                                sb.append(code.toChar())
                            }
                            else -> fail("非法转义 \\$e")
                        }
                    }
                }
            }
        }

        private fun num(): Any {
            val start = i
            var isFloat = false
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            while (i < s.length) {
                val c = s[i]
                when {
                    c in '0'..'9' -> i++
                    c == '.' || c == 'e' || c == 'E' -> { isFloat = true; i++ }
                    c == '-' || c == '+' -> i++
                    else -> break
                }
            }
            val raw = s.substring(start, i)
            if (raw.isEmpty()) fail("非法数字")
            return if (!isFloat) {
                raw.toLongOrNull() ?: (raw.toDoubleOrNull() ?: fail("非法数字：$raw"))
            } else {
                raw.toDoubleOrNull() ?: fail("非法数字：$raw")
            }
        }
    }
}
