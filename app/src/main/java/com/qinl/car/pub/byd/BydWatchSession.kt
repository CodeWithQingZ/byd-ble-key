package com.qinl.car.pub.byd

import com.qinl.car.pub.AppLog

/**
 * 手表域（`dilinkwatchapp-cn.byd.auto`）DK 材料下发 —— **用登录会话直接驱动，不扫码**。
 *
 * ★ 这是"登录后蓝牙钥匙自动下发"的真实路径。权威依据：autokey（参考实现）BydDk.java
 *   · WATCH_BASE = "https://dilinkwatchapp-cn.byd.auto"                 （BydDk 实现）
 *   · WATCH_PATH = "/watch/discern/bluetooth/getWatchBlueInfo"          （BydDk 实现）
 *   · fetchWatchWithOwnSession()  用 bydSession.getSignToken()/getEncryToken()（BydDk 实现）
 *   · callWatchSession()          请求体/sign/encryData 构造            （BydDk 实现）
 *   · watchKeyCandidates()        encryToken → AES 密钥候选             （BydDk 实现）
 *   · harvest()                   响应解密：wbsk 白盒 → AES 候选         （BydDk 实现）
 *
 * ★ 合规铁律（用户）：本文件**不含任何车辆密钥**。签名/密钥全部来自运行时 `session`
 *   （用户登录换来的 signToken/encryToken）。取到的材料只写本机私有存储，绝不进 APK。
 *
 * 请求体形态（照 callWatchSession，字段顺序无关但键名逐字一致）：
 * ```
 * { appVersion, softType, watchImei, reqTimestamp, identifierType, identifier,
 *   appChannel, vehicleBrand, objective, [terminalType], [uuid], encryData, sign }
 * ```
 *   · encryData = AES/CBC(零IV, key=候选) of `{"appVersion":"..","softType":".."}` → 大写 hex
 *   · sign      = HMAC-SHA256(signToken, "键=值&…(键按字典序)" + "&password=" + signToken) → 大写 hex
 */
internal object BydWatchSession {

    const val BASE = "https://dilinkwatchapp-cn.byd.auto"
    val PATHS = listOf(
        "/watch/discern/bluetooth/getWatchBlueInfo",
        "/watch/discern/bluetooth/synBluetoothKeyInfo",
    )
    const val APP_VERSION = "561"
    const val APP_CHANNEL = "99"

    /** 单次探测的结果（明文 JSON）。 */
    data class Hit(
        val path: String,
        val identifier: String,
        val idt: String,
        val vehicleBrand: String,
        val keyTag: String,
        val decTag: String,
        val plain: String,
    )

    // ── AES 密钥候选（照 watchKeyCandidates + aesKeyVariants）──────────────

    fun keyCandidates(encryToken: String): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        if (encryToken.isBlank()) return out
        runCatching { BydCrypto.b64Decode(encryToken) }.getOrNull()
            ?.let { out += aesKeyVariants(it, "b64") }
        val md5 = BydCrypto.md5Bytes(encryToken)
        out += aesKeyVariants(md5, "md5")
        out += ("md5-hex32" to BydCrypto.toHex(md5, upper = true).toByteArray(Charsets.UTF_8))
        if (Regex("^[0-9a-fA-F]{64}$").matches(encryToken)) {
            runCatching { BydCrypto.fromHex(encryToken) }.getOrNull()
                ?.let { out += aesKeyVariants(it, "hex") }
        }
        out += aesKeyVariants(encryToken.toByteArray(Charsets.UTF_8), "raw")
        val seen = HashSet<String>()
        return out.filter { seen.add(BydCrypto.toHex(it.second)) }
    }

    /** 照 autokey aesKeyVariants（BydDk 实现）。 */
    private fun aesKeyVariants(b: ByteArray, tag: String): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        val n = b.size
        when {
            n == 16 || n == 24 || n == 32 -> out += ("$tag-$n" to b)
            n > 32 -> {
                out += ("$tag-trunc32" to b.copyOfRange(0, 32))
                out += ("$tag-trunc16" to b.copyOfRange(0, 16))
            }
            n == 0 -> {}
            n <= 16 -> out += ("$tag-pad16" to b.copyOf(16))
            else -> {
                out += ("$tag-trunc16" to b.copyOfRange(0, 16))
                out += ("$tag-pad32" to b.copyOf(32))
            }
        }
        return out
    }

    // ── 请求构造（照 callWatchSession BydDk）──────────────────

    private fun buildBody(
        session: BydSession,
        identifier: String,
        identifierType: String,
        objective: String,
        vehicleBrand: String,
        watchImei: String,
        key: ByteArray,
        nowMs: Long,
    ): String {
        val m = LinkedHashMap<String, String>()
        m["appVersion"] = APP_VERSION
        m["softType"] = "0"
        m["watchImei"] = watchImei
        m["reqTimestamp"] = nowMs.toString()
        m["identifierType"] = identifierType
        m["identifier"] = identifier
        m["appChannel"] = APP_CHANNEL
        m["vehicleBrand"] = vehicleBrand
        m["objective"] = objective
        // sign 树 = 上面这些键（按字典序）+ 结尾 "&password=" + signToken（照 line 946-948）
        val signStr = m.keys.sorted().joinToString("&") { "$it=${m[it]}" } +
            "&password=" + session.signToken
        val sign = BydCrypto.hmacSha256HexUpper(session.signToken, signStr)
        val encryData = BydCrypto.aesCbcEncryptHexBytes(
            """{"appVersion":"$APP_VERSION","softType":"0"}""", key
        )
        val body = LinkedHashMap<String, Any?>()
        body.putAll(m)
        body["encryData"] = encryData
        body["sign"] = sign
        return BydJson.compact(body)
    }

    private fun headers(): Map<String, String> = linkedMapOf(
        "content-type" to "application/json; charset=UTF-8",
        "accept-encoding" to "identity",
        "user-agent" to BydCloud.USER_AGENT,
        "version" to APP_VERSION,
        "platform" to "ANDROID",
        "BrandFlag" to "dynasty",
    )

    // ── 响应解密（照 harvest BydDk）──────────────────────────────

    /** 从原始响应里取可解密的密文字段（照 cipherFields BydDk）。 */
    private fun cipherFields(raw: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val root = runCatching { BydJson.parse(raw) as? Map<*, *> }.getOrNull() ?: return out
        for (k in listOf("respondData", "response", "responseData", "data")) {
            val v = BydJson.str(root, k).trim()
            if (v.length >= 16 && v != "{}") out += (k to v)
        }
        return out
    }

    /** 密文可尝试的形态：原文 + （若是 hex）转 base64（照 wbskInputs BydDk）。 */
    private fun wbskInputs(v: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        out += ("raw" to v)
        if (BydCrypto.isHex(v)) {
            runCatching { BydCrypto.b64Encode(BydCrypto.fromHex(v)) }.getOrNull()
                ?.let { out += ("hex→b64" to it) }
        }
        return out
    }

    /** 对原始响应做"wbsk 白盒 + AES 候选"两层解密，返回所有可解出的明文串。 */
    fun decrypt(raw: String, candidates: List<Pair<String, ByteArray>>): List<Triple<String, String, String>> {
        // (decTag, keyTag, plain)
        val out = ArrayList<Triple<String, String, String>>()
        for ((field, v) in cipherFields(raw)) {
            for ((wtag, wval) in wbskInputs(v)) {
                val dec = runCatching { Wbsk.decode(wval) }.getOrNull() ?: continue
                val decTrim = dec.trim()
                if (decTrim.isEmpty()) continue
                out += Triple("wbsk/$field/$wtag", "", decTrim)
                // 解出的明文里若还有一层 AES 密文字段，再解一遍
                val inner = Regex("\"(?:respondData|response|data|encryData)\"\\s*:\\s*\"([^\"]{16,})\"")
                    .find(decTrim)?.groupValues?.get(1) ?: continue
                for ((ktag, kb) in candidates) {
                    val plain = runCatching {
                        BydCrypto.aesCbcDecryptBytes(BydCrypto.b64Decode(inner), kb)
                    }.getOrNull() ?: runCatching {
                        BydCrypto.aesCbcDecryptBytes(BydCrypto.fromHex(inner), kb)
                    }.getOrNull() ?: continue
                    if (plain.isNotBlank()) out += Triple("wbsk+AES/$field/$wtag", ktag, plain.trim())
                }
            }
        }
        return out
    }

    /** 明文里是否含 DK 材料标记（用于判定"这条通了"）。 */
    fun hasKeyMaterial(plain: String): Boolean {
        val keys = listOf("kaKey", "blueToothPassword", "blueToothPwd", "shared_bt_password", "certificate", "\"dk\"")
        return keys.any { plain.contains(it) }
    }

    // ── 主入口（照 fetchWatchWithOwnSession BydDk）────────────────

    /**
     * 用登录会话打手表域，逐组合尝试，命中可解密且含 DK 材料的返回即停。
     * 返回 null 表示全组合都没拿到材料（会打详细日志）。
     */
    fun fetch(
        http: BydHttp,
        cfg: BydConfig,
        session: BydSession,
        vin: String,
    ): Hit? {
        val watchImei = "IMEI" + cfg.device.imeiMd5.take(24).uppercase()
        val candidates = keyCandidates(session.encryToken)
        val identifiers = listOfNotNull(session.superId, session.userId)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        AppLog.add(
            "[手表域] 会话驱动下发开始：identifiers=$identifiers idt=0 watchImei=$watchImei " +
                "key候选=${candidates.size} 个=${candidates.joinToString(",") { it.first }}"
        )
        if (identifiers.isEmpty()) {
            AppLog.add("[手表域] ✗ 会话里没有 identifier（superId/userId 都空）→ 放弃")
            return null
        }
        if (candidates.isEmpty()) {
            AppLog.add("[手表域] ✗ encryToken 为空 → 无候选密钥 → 放弃")
            return null
        }

        var tries = 0
        val MAX = 64
        for (path in PATHS) {
            for (identifier in identifiers) {
                // ★ 3.14.90：官方顺序是 ["2","1"]（BydDk 实现），照抄。
                for (vehicleBrand in listOf("2", "1")) {
                    for ((ktag, kb) in candidates) {
                        if (tries >= MAX) {
                            AppLog.add("[手表域] 已达尝试上限 $MAX，停止")
                            return null
                        }
                        tries++
                        val url = BASE + path
                        val body = try {
                            buildBody(session, identifier, "0", vin, vehicleBrand, watchImei, kb, System.currentTimeMillis())
                        } catch (t: Throwable) {
                            AppLog.add("[手表域] buildBody 异常：${t.javaClass.simpleName}: ${t.message}")
                            continue
                        }
                        val text = try {
                            http.post(url, body, headers())
                        } catch (t: Throwable) {
                            AppLog.add("[手表域] ✗ $path id=${identifier.take(4)}… vb=$vehicleBrand key=$ktag 请求异常：${t.message}")
                            continue
                        }
                        val code = runCatching {
                            BydJson.str(BydJson.parse(text) as? Map<*, *>, "code")
                        }.getOrNull() ?: ""
                        val bodyLen = text.length
                        val decs = decrypt(text, candidates)
                        if (decs.isEmpty()) {
                            AppLog.add(
                                "[手表域] ✗ $path id=${identifier.take(4)}… vb=$vehicleBrand key=$ktag " +
                                    "→ code=$code 体长=$bodyLen（无可解密）"
                            )
                            continue
                        }
                        for ((decTag, keyTag, plain) in decs) {
                            val mark = if (hasKeyMaterial(plain)) " ★含DK材料" else ""
                            AppLog.add(
                                "[手表域] ✓ $path id=${identifier.take(4)}… vb=$vehicleBrand key=$ktag " +
                                    "→ $decTag/$keyTag$mark：${plain.take(300)}"
                            )
                            if (hasKeyMaterial(plain)) {
                                return Hit(path, identifier, "0", vehicleBrand, ktag, decTag, plain)
                            }
                        }
                    }
                }
            }
        }
        AppLog.add("[手表域] ✗ 全部组合尝试完毕（$tries 次）—— 主域/手表域都没下发 DK 材料")
        return null
    }
}
