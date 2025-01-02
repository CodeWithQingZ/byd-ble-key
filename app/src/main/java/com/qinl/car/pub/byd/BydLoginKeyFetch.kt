package com.qinl.car.pub.byd

import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 「登录直连蓝牙控车」—— **不扫码**，用登录会话走官方**只读**接口取物料，再纯本地落盘。
 *
 * ═══ 来源（2026-10-09 研究副本 `qinl-car-official-ble` 的实机结论，交接文档 §1~§5）═══
 *   · 目标成立：「不扫码 → 账号登录 → 走 legacy 链路 → 蓝牙控车」已完全跑通；
 *   · 唯一钥匙 = **uid11（车机认的手机号）** + **pwd14（云端设备级蓝牙密码）**；
 *   · 车主账户：账号手机号 == 车机认的号 ⇒ 兜底链就够；
 *   · 授权账户：账号手机号 ≠ 车主号 ⇒ **必须从账号体系挖 `empowerMobile`**（本文件 [fetchOwnerPhone]）；
 *   · 铁证：同机同 GATT 会话，唯一变量 = uid11 —— 挖号前 `21E2 28`（code 40 拒）、
 *     挖号后 `21E2 01`（**448ms 通过**）+ 锁车联动 1377ms；飞行模式（纯蓝牙无网）照样成功。
 *
 * ═══ 取凭据口径 v2（2026-10-10《BYD 云端取凭据规格》）════════════════════════════
 *  **一律走老钥匙（legacy）** —— 不看车端协议族、不取 dk、不判协议。
 *  · 铁证（规格 §2）：本车 proto=1（DK 车），legacy 连续多轮成功（解锁 405ms、飞行模式 571ms）；
 *    此前用户 `code=40` 的**真因是 uid11 没挖对**，不是 legacy 不行。
 *  · 统一 legacy 后，「取 dk / 判协议 / 校正协议」三处全部不需要（规格 §3）。
 *
 * ═══ 三条硬边界（本文件的全部安全性所在）════════════════════════════════════
 *  1. **只调 `get*`**：`getWatchBlueInfo`（取 pwd / MAC）+ `getAllListByUserId`（挖号）。
 *     绝不碰 `synBluetoothKeyInfo`(下发) / `active*`(登记) / `updateMacAddressBind`(改绑)。
 *  2. **不取 dk**：legacy 链路不需要；DK 车同样走 legacy。
 *  3. **协议开关恒为 legacy**：不再按车端协议族分流、不再校正。
 */
internal object BydLoginKeyFetch {

    private val http: BydHttp = BydHttpUrlConnection()

    private class Resp(val code: String, val msg: String, val json: JSONObject?)

    /**
     * 自动准备（登录成功 / 账号变更后跑一次）：**失败静默、不阻塞、可重试**。
     *
     * 与 [prepareLegacyLogin] 是同一个动作 —— 分开一个名字只是让调用点的意图显式化
     * （自动路径要吞掉异常，手动路径可以直接把返回文本贴给用户看）。
     * 交接文档 §5 的「必须做的第一件事」就是它：**挖号必须自动化**，
     * 否则用户装完 App 走近车机，自动流程照样 `code=40`。
     */
    suspend fun autoPrepare(): String =
        runCatching { prepareLegacyLogin() }
            .getOrElse { "✗ 自动准备异常：" + (it.message ?: it.javaClass.simpleName) }

    /** 进程内节流：距上次自动尝试不足 10 分钟就不重跑（服务重启 ⇒ 归零 ⇒ 再试一次，合理）。 */
    @Volatile
    private var lastAutoTryMs = 0L
    private const val AUTO_RETRY_GAP_MS = 10 * 60 * 1000L

    /**
     * 是否**需要**自动准备（幂等判据，只在缺材料时才跑，不骚扰云端）。
     *
     *  · 有账号 + 有密码 —— 否则登录都做不了；
     *  · 本机**没有扫码得来的 DK 钥匙** —— 有 dk 的用户走 DK 链路，legacy 材料与它无关，
     *    一个字节都不该动（守 [CredentialManager.explicitlyLegacy] 那条铁律）；
     *  · 缺 `BLE_WATCH_PWD`（pwd14）或 `BLE_WATCH_PHONE`（uid11 首选）—— 齐了就不用再跑。
     *
     * ⚠ 「授权账户挖不到车主号」时 uid11 会一直空 ⇒ 每次进程启动都会重试一次
     *   —— 这正是我们要的「可重试」；10 分钟节流在 [autoPrepareThrottled] 里。
     */
    fun needsAutoPrepare(): Boolean {
        val hasScanDk = CredentialManager.get(CredentialManager.BLE_DK_SRC).trim() == "scan" &&
            CredentialManager.get(CredentialManager.BLE_KA_KEY).trim().isNotEmpty()
        if (hasScanDk) return false
        if (CredentialManager.get(CredentialManager.BYD_USERNAME).trim().isEmpty()) return false
        if (CredentialManager.get(CredentialManager.BYD_PASSWORD).trim().isEmpty()) return false
        // ★★★ 3.15.16（用户 2026-10-09「我现在都下发不了钥匙了」）——
        //   **「本机没有任何 dk」必须触发准备**。这是「升级后自动取回 dk」的关键：
        //   老用户升级时 pwd14/uid11 往往**已经落过盘**（用户本机 23:58 就是），
        //   旧判据 `!(pwdOk && phoneOk)` 会直接返回 false ⇒ **永远不去取 dk** ⇒ DK 车修不好。
        //   （scan 来源的 dk 已在上面早退 ⇒ 有扫码好钥匙的用户仍然一个字节都不动。）
        val hasAnyDk = CredentialManager.get(CredentialManager.BLE_KA_KEY).trim().isNotEmpty() ||
            CredentialManager.get(CredentialManager.BLE_DK_KEY).trim().isNotEmpty()
        if (!hasAnyDk) return true
        val pwdOk = CredentialManager.get(CredentialManager.BLE_WATCH_PWD).trim().length >= 14
        val phoneOk = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE).trim().length == 11
        return !(pwdOk && phoneOk)
    }

    /**
     * 自动准备（带节流）—— **App 冷启动 / 服务重建时补一次**，覆盖"老用户升级后本机
     * 从没挖过号"这一类（他们不会重新去点保存账号）。
     *
     * @param force true = 用户刚在设置页保存了账号/密码，必须立刻试（跳过一切节流与判据）。
     * @return 实际执行的文本；未执行返回 ""（不写日志，避免刷屏）。
     */
    suspend fun autoPrepareThrottled(force: Boolean = false): String {
        if (!force) {
            if (!needsAutoPrepare()) return ""
            val now = System.currentTimeMillis()
            if (now - lastAutoTryMs < AUTO_RETRY_GAP_MS) return ""
            lastAutoTryMs = now
        } else {
            lastAutoTryMs = System.currentTimeMillis()
        }
        return autoPrepare()
    }

    // ★ 3.15.24（规格 v2 §3#3）：原 `reconcileProtoMode()`（服务启动时把误写的 "legacy" 清掉）
    //   已删除 —— 统一走老钥匙后，"legacy" 正是目标态，不存在"误写需要校正"的问题。

    /**
     * 准备「老钥匙直连（用登录手机号）」—— **不扫码、不需要 dk**。
     *
     * 落盘：`BLE_WATCH_PWD`(pwd14) + `BLE_WATCH_PHONE`(uid11 首选) + `BLE_TARGET_MAC`(未绑时) +
     * 协议开关（**仅在本机没有 DK 钥匙时**才切 "legacy"）。
     *
     * @return 可显示给用户的文本（同时也写进 AppLog，随日志上传）。
     */
    suspend fun prepareLegacyLogin(): String {
        val cfg = BydLocal.config() ?: return "✗ 还没填比亚迪账号 / 密码 —— 先到设置页填好并保存"
        val session = try {
            BydLocal.session()
        } catch (t: Throwable) {
            return "✗ 登录失败：${t.javaClass.simpleName}：${t.message ?: ""}"
        }
        val vin = try { BydLocal.vin().trim() } catch (_: Throwable) { "" }
        if (vin.isEmpty()) return "✗ 本机还没有 VIN —— 先保存账号并同步一次车况"

        // ★ ① 先从**账号体系**挖「车机认的手机号」（车主号）。
        //   车机认的 uid11 是"车级车主手机号"，不是"当前登录账号的手机号"（授权账户 code=40 的真因）。
        val (ownerPhone, phoneDiag) = runCatching { fetchOwnerPhone(cfg, session, vin) }
            .getOrElse { "" to ("(挖号异常：" + (it.message ?: it.javaClass.simpleName) + ")") }
        AppLog.add("[蓝牙直连] 车主号挖掘：" + phoneDiag.replace("\n", " | "))

        // ★ ② watchInfo：pwd14（设备级，与账号无关，同车同一把）+ 协议族 + 云端车机 MAC。
        val info = call(cfg, session, BydCloud.EP_BTKEY_WATCH_INFO, vin)
        val pwd = info?.json?.optString("blueToothPassword")?.trim().orEmpty()
        val macRaw = info?.json?.optString("bluetoothMacAddress")?.trim().orEmpty()
        val proto = info?.json?.optString("authBluetoothProtocol")?.trim().orEmpty()

        // ★ 3.15.24（规格 v2 §3#1）：**整段删除「向云端取 dk」**。
        //   理由：统一走老钥匙后不需要 dk；且 legacy 对 DK 车（proto=1）同样可用（规格 §2 铁证）；
        //   授权账户取 dk 必回 `240 该功能需要车主认证`，纯属无谓试探。

        // 老钥匙路必须有 pwd14。
        if (pwd.isEmpty()) {
            val t = "✗ watchInfo 没给 blueToothPassword（code=${info?.code ?: "?"} ${info?.msg ?: ""}）→ 缺 pwd14，无法准备钥匙"
            AppLog.add("[蓝牙直连] " + t)
            return t
        }

        if (pwd.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_WATCH_PWD, pwd)
        if (proto.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_AUTH_PROTO, proto)

        // ★ ③ 挖到车主号 ⇒ 接进 uid11 首选（BLE_WATCH_PHONE）+ 并进号码候选。
        //   挖不到（账号体系不给）⇒ **不动任何键**，沿用原有兜底链（账号手机号 / 已存号码）。
        val beforePhone = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE).trim()
        if (ownerPhone.isNotEmpty()) {
            val existing = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE_CANDS, "").trim()
            val merged = (listOf(ownerPhone) + existing.split(',').map { it.trim() })
                .filter { it.isNotEmpty() }.distinct().joinToString(",")
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE_CANDS, merged)
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE, ownerPhone)
        }

        // ★ ④ 车机 MAC —— 云端 `bluetoothMacAddress` 是**官方权威值**（老钥匙车同样返回，实测）。
        //   只在**本机还没绑**时才写：不覆盖用户手选 / 已核验过的绑定（守 3.14.164/169 铁律）。
        //   删掉扫码后，这里是新装用户**第一次拿到车机地址**的唯一自动来源。
        val boundMac = CredentialManager.normMac(macRaw)
        val macNote = if (boundMac.isNotEmpty() &&
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim().isEmpty()
        ) {
            CredentialManager.put(CredentialManager.BLE_TARGET_MAC, boundMac)
            "，并绑定车机 $boundMac"
        } else ""

        // ★★★ 3.15.24（规格 v2 §3#2 / §0）：**统一走老钥匙，不再强制/判断协议**。
        //   历史：3.15.13 强制 legacy，3.15.15 又改成"按车端协议族走"（当时把用户失败
        //   误判成"legacy 拖累 DK 车"）。规格 §2 已核：那次失败的真因是 **uid11 没挖对**
        //   （用了授权账号自己的手机号、没挖 `empowerMobile`），**不是 legacy 不行**。
        //   本车 proto=1（DK 车）legacy 连续多轮成功（解锁 405ms、飞行模式 571ms）⇒ 统一 legacy。
        // ★ 3.15.24（规格 v2 §3#2）：**统一走老钥匙** —— 不再按车端协议族分流。
        CredentialManager.put(CredentialManager.BLE_PROTO_MODE, "legacy")
        val modeNote = "协议=老钥匙 legacy（统一；车端协议族=${proto.ifEmpty { "(未知)" }} 仅记录、不参与分流）"

        val masked = maskPhone(CredentialManager.get(CredentialManager.BYD_USERNAME).trim())
        val t = buildString {
            append("✓ 蓝牙直连已就绪（登录直取 · 未扫码）\n")
            append("  uid11 来源：")
            if (ownerPhone.isNotEmpty()) {
                append("账号体系车主号 ${maskPhone(ownerPhone)}")
                if (beforePhone.isNotEmpty() && beforePhone != ownerPhone) {
                    append("（原 ${maskPhone(beforePhone)} 已替换）")
                }
            } else {
                append("账号手机号 $masked（⚠ 账号体系没挖到车主号，沿用兜底链）")
            }
            append("\n  pwd14 = 云端 blueToothPassword（${pwd.length} hex）")
            append("\n  ").append(modeNote).append(macNote)
            append("\n  ⇒ 去主界面点「解锁」试一次。")
        }
        AppLog.add("[蓝牙直连] " + t.replace("\n", " | "))
        return t
    }

    // ── 内部：一次只读调用 + 解密 ────────────────────────────────────────────

    private fun call(
        cfg: BydConfig, session: BydSession, ep: String, vin: String,
    ): Resp? {
        return try {
            val inner = BydCloud.buildCnInnerBase(cfg, System.currentTimeMillis(), vin = vin)
            // raw=true：拿原始信封，且绕过 240/224 自动降级（不写全局身份档记忆）。
            val resp = BydCloud.postTokenJson(http, cfg, session, ep, inner, forceIdType = 0, raw = true)
            val m = resp as? Map<*, *> ?: return Resp("(空响应)", "", null)
            val code = m["code"]?.toString()?.trim().orEmpty()
            val msg = m["message"]?.toString()?.trim().orEmpty()
            val rd = m["respondData"]?.toString()?.trim().orEmpty()
            val plain = if (rd.isEmpty()) "" else runCatching {
                BydCrypto.aesDecryptUtf8(rd, session.contentKey())
            }.getOrElse { "" }
            val jo = if (plain.isEmpty()) null else runCatching { JSONObject(plain) }.getOrNull()
            Resp(code, msg, jo)
        } catch (t: Throwable) {
            AppLog.add("[蓝牙直连] 请求异常 $ep：" + (t.message ?: t.javaClass.simpleName))
            null
        }
    }

    // ── 从账号体系挖「车机认的手机号」（老钥匙 uid11 首选）──────────────────────

    /**
     * 从**账号体系**挖「车机认的手机号」（老钥匙 uid11 首选）。
     *
     * ── 为什么 ────────────────────────────────────────────────────────────
     *   同一台车、同一把 pwd14：主账户认证 `code=1`、授权账户 `code=40`
     *   ⇒ 车机认的 uid11 是**车级车主手机号**，不是"当前登录账号的手机号"。
     *   实测两台真车的该号正挂在**车辆信息**上（`empowerMobile` / `vehicleInfo.phoneNumber`），
     *   与"谁在登录"无关 ⇒ 授权账户也能拿到同一台车的它。
     *
     * ── 只读 + 隐私 ────────────────────────────────────────────────────────
     *   只打 `/app/auth/getAllListByUserId`（与取车牌/车型同一接口），**零写**。
     *   返回里所有含 phone/mobile/tel 的键值都会落日志，**手机号一律打码**（日志会上传）。
     *
     * @return Pair(挖到的 11 位手机号 或 "", 诊断文本)
     */
    private fun fetchOwnerPhone(cfg: BydConfig, session: BydSession, vin: String): Pair<String, String> {
        val res = runCatching {
            BydCloud.postTokenJson(
                http, cfg, session, BydCloud.EP_VEHICLE_LIST,
                BydCloud.buildCnInnerBase(cfg, System.currentTimeMillis())
            )
        }.getOrNull() ?: return "" to "(车辆列表请求失败/为空)"

        // 摊平所有 map（与 BydLocal.refreshVehicleInfo 同款 collect；额外覆盖 JSON 对象）
        val maps = ArrayList<Map<*, *>>()
        fun collect(any: Any?, depth: Int = 0) {
            if (depth > 6 || any == null) return
            when (any) {
                is Map<*, *> -> { maps.add(any); any.values.forEach { collect(it, depth + 1) } }
                is JSONObject -> {
                    val m = LinkedHashMap<String, Any?>()
                    any.keys().forEach { k -> m[k] = any.opt(k) }
                    maps.add(m); m.values.forEach { collect(it, depth + 1) }
                }
                is Iterable<*> -> any.forEach { collect(it, depth + 1) }
                is Array<*> -> any.forEach { collect(it, depth + 1) }
                is JSONArray -> for (i in 0 until any.length()) collect(any.opt(i), depth + 1)
            }
        }
        collect(res)

        fun vinOf(m: Map<*, *>): String {
            for ((k, v) in m) {
                val key = k?.toString() ?: continue
                val s = v?.toString()?.trim().orEmpty()
                if (key.contains("vin", true) && s.length >= 17) return s
            }
            return ""
        }
        val pick = maps.firstOrNull { vinOf(it).equals(vin, true) }
            ?: maps.firstOrNull { vinOf(it).isNotEmpty() }
            ?: return "" to "(车辆列表里没找到含 VIN 的记录)"

        // 收集「含 phone/mobile/tel 的键 → 值」（对 pick 做有限深度深搜）
        val hits = LinkedHashMap<String, String>()
        val stack = ArrayDeque<Any?>()
        stack.add(pick)
        var guard = 0
        while (stack.isNotEmpty() && guard++ < 3000) {
            when (val cur = stack.removeFirst()) {
                is Map<*, *> -> for ((k, v) in cur) {
                    val key = k?.toString() ?: continue
                    val lk = key.lowercase()
                    if (lk.contains("phone") || lk.contains("mobile") || lk.contains("tel")) {
                        val sv = v?.toString()?.trim().orEmpty()
                        if (sv.isNotEmpty() && sv != "null") hits[key] = sv
                    }
                    stack.add(v)
                }
                is JSONObject -> {
                    val m = LinkedHashMap<String, Any?>()
                    cur.keys().forEach { k -> m[k] = cur.opt(k) }
                    stack.add(m)
                }
                is Iterable<*> -> cur.forEach { stack.add(it) }
                is Array<*> -> cur.forEach { stack.add(it) }
                is JSONArray -> for (i in 0 until cur.length()) stack.add(cur.opt(i))
            }
        }

        if (hits.isEmpty()) return "" to "(车辆记录里没有 phone/mobile/tel 类字段 —— 账号体系不给手机号)"

        fun digits(sv: String) = sv.filter { it.isDigit() }
        fun ok11(sv: String): Boolean { val d = digits(sv); return d.length == 11 && d[0] == '1' }
        // ★ 实测（交接文档 §3.6）：授权账户的 `empowerMobile` 就是车主号 ⇒ 优先取它。
        val ordered = hits.entries.sortedByDescending { (k, _) ->
            val lk = k.lowercase()
            when {
                lk.contains("empower") -> 4
                lk.contains("owner") -> 3
                lk.contains("master") || lk.contains("main") || lk.contains("car") -> 2
                else -> 1
            }
        }
        val chosenKey = ordered.firstOrNull { ok11(it.value) }?.key
        val chosen = if (chosenKey != null) digits(hits[chosenKey]!!) else ""

        val diag = buildString {
            append("账号体系车辆字段（手机号打码）：")
            for ((k, v) in hits) append("\n    · ").append(k).append(" = ").append(maskPhone(v))
            if (chosen.isNotEmpty()) {
                append("\n  ⇒ 取用车机认的号 = ").append(maskPhone(chosen)).append("（字段 ").append(chosenKey).append("）")
            } else {
                append("\n  ⇒ 字段里没有 11 位合法手机号")
            }
        }
        return chosen to diag
    }

    /** 手机号/号码打码（日志会上传，绝不带原文）。 */
    private fun maskPhone(s: String): String {
        val d = s.filter { it.isDigit() }
        return when {
            d.length >= 11 -> d.take(3) + "****" + d.takeLast(4)
            d.length >= 5 -> d.take(2) + "****" + d.takeLast(1)
            d.isNotEmpty() -> "***"
            else -> s.take(8)
        }
    }
}
