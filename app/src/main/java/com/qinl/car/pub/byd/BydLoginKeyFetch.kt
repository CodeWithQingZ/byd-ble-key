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

    // ───────────────────────── 四步登录流程（2026-10-11 用户规格）─────────────────────────

    /** 「登录」四步里一步的结果（供界面逐步渲染）。 */
    data class LoginStep(val index: Int, val name: String, val ok: Boolean, val msg: String)

    /**
     * ★★★ 2026-10-11（用户规格）：**点击登录 = 四步串行，全部成功才算登录完成**：
     *   ① 登录（账号 / 密码 / 控制密码）
     *   ② 判定账户身份（主账户 / 授权账户）
     *   ③ 获取车辆 VIN
     *   ④ 获取蓝牙钥匙
     *
     * 每步完成即回调 [onStep]（界面据此把四步一条条点亮）；**任一步失败即中断**
     * （后一步都以前一步为前提），调用方据返回列表决定是否放行「退出登录」。
     *
     * ⚠ 控制密码校验（官方 `verifyControlPassword`）技术上**需要 VIN** ——
     *   第①步内部先静默取一次 VIN（幂等），第③步只是把它显式列出来。
     */
    suspend fun runLoginFlow(onStep: (LoginStep) -> Unit): List<LoginStep> {
        val out = ArrayList<LoginStep>()
        fun emit(i: Int, name: String, ok: Boolean, msg: String) {
            val s = LoginStep(i, name, ok, msg)
            out.add(s)
            onStep(s)
        }

        // ── ① 登录（账号 / 密码 / 控制密码）────────────────────────────────
        val cfg = BydLocal.config()
        if (cfg == null) { emit(1, "账户校验", false, "本机没有存账户凭据（扫码授权不需要它）"); return out }
        val session = try {
            BydLocal.clearSession()
            BydLocal.session(forceRelogin = true)
        } catch (t: Throwable) {
            emit(1, "账户校验", false, "账户凭据无效：" + friendly(t)); return out
        }
        val vin0 = try { BydLocal.ensureVin().trim() } catch (_: Throwable) { "" }
        if (vin0.isEmpty()) {
            emit(1, "登录", false, "账户校验通过，但名下没取到车辆（未绑定 / 未激活车联网？）"); return out
        }
        // 远程控制密码（PIN）——只**探测状态并显示**，不阻断登录。
        //   ★★★ 2026-10-11（用户实测「PIN 对却报密码错误」）：官方口径是
        //     `commandPwd = md5Hex(pin)`（`BydCore.verifyControlPassword` BydCore）。
        //     之前这里把**明文 PIN** 直接塞进 inner 的 commandPwd（buildVerifyPinInner 原样 put），
        //     云端拿明文去比对已存 PIN ⇒ 必回 code=3「密码错误」——PIN 是对的也报错。
        //     现改为 [BydCar.commandPwd]（= md5Hex，与控车链路同源）。
        //   ★「是否开启远程控制验证」：官方**没有**独立查询接口（autokey 全库仅 3 个
        //     vehicleswitch 端点）——只能**送验一次**看云端回码：
        //       · 成功（code=0）      ⇒ 已开启，且 PIN 正确；
        //       · code=3             ⇒ 已开启，但云端认的 PIN 与我们发的 md5 不符（PIN 不对 / 剩余次数见 message）；
        //       · 240 / 246 / 其它   ⇒ 如实回显原文（授权账户无法校验 / 云服务未开通 …）。
        //   ⚠ 无论成败**都不阻断登录**：PIN 只在控车时使用，登录 / 看车况 / 取钥匙都不需要它。
        val pin = CredentialManager.get(CredentialManager.BYD_PIN).trim()
        val maskedUser = maskPhone(CredentialManager.get(CredentialManager.BYD_USERNAME).trim())
        val pinStatus: String = if (pin.isEmpty()) {
            "未设置（或主 App 已关闭远程控制密码）"
        } else {
            try {
                BydCar.verifyPin(http, cfg, session, vin0, BydCar.commandPwd(pin) ?: pin)
                "已开启 · PIN 正确"
            } catch (t: Throwable) {
                "校验未通过 —— " + friendly(t)
            }
        }
        emit(1, "账户校验", true, "账户凭据可用（$maskedUser）· 远程控制密码：$pinStatus")

        // ── ② 判定账户身份（主账户 / 授权账户 / 挖号失败）────────────────────
        // ★ 修复（2026-11-02）：原先 fetchOwnerPhone 抛异常或被吞时一律回 "" 并标「主账户」，
        //   授权账户「挖号请求失败」会被静默当成主账户 → uid11 退回登录账号号 → 车机 code=40。
        //   现区分三种结果：挖到号 / 主账户（请求成功但无车主号）/ 挖号失败（请求失败，不擅自判定）。
        val probe2 = runCatching { fetchOwnerPhone(cfg, session, vin0) }
            .getOrDefault(OwnerPhoneProbe.Failed("(挖号调用异常)"))
        val step2Msg = when (probe2) {
            is OwnerPhoneProbe.Got -> "授权账户（车主号 ${maskPhone(probe2.phone)}）"
            is OwnerPhoneProbe.Primary -> "主账户（车主本人）"
            is OwnerPhoneProbe.Failed -> "挖号失败（${probe2.diag}）—— 无法判定主/授权账户，钥匙可能需重试"
        }
        emit(2, "账户身份", true, step2Msg)

        // ── ③ 获取车辆 VIN ─────────────────────────────────────────────────
        emit(3, "车辆 VIN", vin0.isNotEmpty(), vin0.ifEmpty { "未取到 VIN" })

        // ── ④ 获取蓝牙钥匙 ─────────────────────────────────────────────────
        // ★★★ 2026-10-12（用户要求）：账户页「登录时获取蓝牙钥匙」**未勾选** ⇒ 只登录账户、不取钥匙，
        //   第④步直接标记"已跳过"（ok=true，登录仍算完成）；钥匙改到「蓝牙」页点「扫码授权钥匙」获取。
        // ★★★ 3.16.19 更正（用户 2026-10-16 原话：「我要的是扫码。你他妈给我搞个登录。……
        //   账户和扫码完完全全是分开的。」）：
        //   **账户线不许替扫码线干活**。uid11（车主手机号）由扫码线自己从扫码响应里取
        //   （见 WatchQrService.saveKey 的号码候选 + 键直取），与登录流程彻底解耦。
        //   3.16.18 曾在这里插过「第③.5 步无条件挖号」，并把挖号绑进冷启动 ——
        //   那是把扫码的命门重新拴回账号，方向错误，3.16.19 已整体撤销。
        val getKey = CredentialManager.get(CredentialManager.LOGIN_GET_BLE_KEY, "").trim() != "0"
        if (!getKey) {
            emit(4, "蓝牙钥匙", true, "已跳过取钥匙（未勾选「保存时获取蓝牙钥匙」）；钥匙与车主手机号均走「扫码授权」")
            return out
        }
        val keyMsg = try { prepareLegacyLogin() } catch (t: Throwable) {
            "✗ 取钥匙异常：" + friendly(t)
        }
        val keyOk = keyMsg.trimStart().startsWith("✓") &&
            com.qinl.car.pub.bluetooth.LegacyBleFrames.isLegacyReady()
        emit(4, "蓝牙钥匙", keyOk, keyMsg.lineSequence().firstOrNull()?.trim().orEmpty())

        return out
    }

    /** 异常 → 给用户看的一句话（带 code）。 */
    private fun friendly(t: Throwable): String {
        val e = t as? BydException
        val msg = e?.message ?: t.message ?: t.javaClass.simpleName
        return if (e != null && e.code.isNotBlank()) "（code=${e.code}）$msg" else msg
    }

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
        // ★★★ 2026-10-12（用户要求）：未勾选「登录时获取蓝牙钥匙」⇒ 不走自动取钥匙链路（钥匙走扫码）。
        if (CredentialManager.get(CredentialManager.LOGIN_GET_BLE_KEY, "").trim() == "0") return false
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
        }
        // ★ 3.15.45：**成功才占节流**。原实现无论成败都在跑之前更新 lastAutoTryMs ⇒
        //   保存账号那次失败后，服务重建（force=false）会被 10 分钟节流挡住、干等 ——
        //   这正是"登录后钥匙一直下不来"的一环。现在失败（✗）清零，让重建 / 下次保存立刻可重试。
        val res = autoPrepare()
        lastAutoTryMs = if (res.startsWith("✓")) System.currentTimeMillis() else 0L
        return res
    }

    // ★ 3.15.24（规格 v2 §3#3）：原 `reconcileProtoMode()`（服务启动时把误写的 "legacy" 清掉）
    //   已删除 —— 统一走老钥匙后，"legacy" 正是目标态，不存在"误写需要校正"的问题。

    /**
     * ★★★ 2026-10-12（U8 车主实修）：**旧版遗留「强制 legacy」的条件清理**。
     *
     *   3.15.24~3.15.88 每次登录直取都无条件写 `BLE_PROTO_MODE="legacy"`。已经扫码授权的
     *   DK 用户（真实 dk + BLE_AUTH_PROTO=1 在盘）因此被恒定逼走 legacy 握手 ⇒ 车机
     *   UserId/Pwd 认证 code=40 恒拒 ⇒「验证未通过 → 绑不上车 → 找不到车」。
     *
     *   本函数只处理**残留**：协议开关是旧版写死的 "legacy"、且本机有扫码真实钥匙时，
     *   解除强制（清成空 = auto，交还 [CredentialManager.explicitlyLegacy] 按车端协议族判）。
     *   没有扫码 dk 的机器（含 legacy 老车、登录直取用户）一个字节都不动 —— 回滚原因不复发。
     *
     *   为什么不能只靠 [prepareLegacyLogin] 里的新逻辑清：扫码 dk 齐备的用户
     *   [needsAutoPrepare] 恒 false ⇒ 登录直取不再跑 ⇒ 残留值永远轮不到新逻辑清理。
     *   ⇒ 冷启动 / 服务重建时无条件调一次（零网络开销）。
     */
    fun reconcileProtoModeResidue() {
        if (CredentialManager.get(CredentialManager.BLE_PROTO_MODE, "").trim() != "legacy") return
        val hasScanDk = CredentialManager.get(CredentialManager.BLE_DK_SRC, "").trim() == "scan" &&
                CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim().isNotEmpty()
        if (!hasScanDk) return
        CredentialManager.put(CredentialManager.BLE_PROTO_MODE, "")
        AppLog.add("[蓝牙直连] 检测到旧版遗留的「强制 legacy」协议开关，而本机有扫码真实钥匙 → 已解除" +
            "（按车端协议族走，DK 车恢复 DK 认证）")
    }

    /**
     * 准备「老钥匙直连（用登录手机号）」—— **不扫码、不需要 dk**。
     *
     * 落盘：`BLE_WATCH_PWD`(pwd14) + `BLE_WATCH_PHONE`(uid11 首选) + `BLE_TARGET_MAC`(未绑时) +
     * 协议开关（**仅在本机没有 DK 钥匙时**才切 "legacy"）。
     *
     * @return 可显示给用户的文本（同时也写进 AppLog，随日志上传）。
     */
    suspend fun prepareLegacyLogin(): String {
        val cfg = BydLocal.config() ?: run {
            val t = "✗ 还没填比亚迪账号 / 密码 —— 先到设置页填好并保存"
            AppLog.add("[蓝牙直连] " + t)
            return t
        }
        val session = try {
            BydLocal.session()
        } catch (t: Throwable) {
            val e = "✗ 账户校验失败：${t.javaClass.simpleName}：${t.message ?: ""}"
            AppLog.add("[蓝牙直连] " + e)
            return e
        }
        // ★ 3.15.45：VIN 兜底自拉 —— 不再依赖"车况刷新抢先落盘"。
        //   保存账号后，取钥匙与车况刷新是**两条并发协程**，取钥匙常抢先读到空 VIN 而**静默失败**
        //   （实机：U8 v3.15.41 登录成功、VIN 随后下发，却无任何 [蓝牙直连] 日志 ⇒ 卡在此处）。
        //   现在：VIN 空 → 自己走一次「车辆列表」（与挖车主号同一接口，不多花请求）→ 拿到再继续。
        var vin = try { BydLocal.vin().trim() } catch (_: Throwable) { "" }
        if (vin.isEmpty()) {
            AppLog.add("[蓝牙直连] 本机暂无 VIN → 主动从云端车辆列表拉取一次")
            vin = try { BydLocal.ensureVin().trim() } catch (t: Throwable) {
                AppLog.add("[蓝牙直连] 拉取 VIN 异常：" + (t.message ?: t.javaClass.simpleName))
                ""
            }
        }
        if (vin.isEmpty()) {
            val t = "✗ 本机还没有 VIN，云端车辆列表也没取到 —— 请确认该账号下已绑定车辆并激活车联网"
            AppLog.add("[蓝牙直连] " + t)
            return t
        }

        // ★ ① 先从**账号体系**挖「车机认的手机号」（车主号）。
        //   车机认的 uid11 是"车级车主手机号"，不是"当前登录账号的手机号"（授权账户 code=40 的真因）。
        // ★ 修复（2026-11-02）：fetchOwnerPhone 现返回 OwnerPhoneProbe，区分
        //   「挖到号 / 主账户（请求成功但无车主号）/ 挖号失败（请求失败）」。
        //   挖号失败时**严禁**用登录账号号冒充车主号（授权账户会 code=40），也**不覆盖**已存的车主号。
        val probe = runCatching { fetchOwnerPhone(cfg, session, vin) }
            .getOrElse { OwnerPhoneProbe.Failed("(挖号调用异常：" + (it.message ?: it.javaClass.simpleName) + ")") }
        AppLog.add("[蓝牙直连] 车主号挖掘：" + probe.diag.replace("\n", " | "))

        // ★ ② watchInfo：pwd14（设备级，与账号无关，同车同一把）+ 协议族 + 云端车机 MAC。
        val info = call(cfg, session, BydCloud.EP_BTKEY_WATCH_INFO, vin)
        val pwd = info?.json?.optString("blueToothPassword")?.trim().orEmpty()
        val macRaw = info?.json?.optString("bluetoothMacAddress")?.trim().orEmpty()
        val proto = info?.json?.optString("authBluetoothProtocol")?.trim().orEmpty()
        // ★★★ 3.16.x（「按新老钥匙区分」）：authBluetoothProtocolState 是新钥匙判定的关键第三条件。
        val protoState = info?.json?.optString("authBluetoothProtocolState")?.trim().orEmpty()
        // ★ 2026-10-11（仰望 U8 定位用）：把 watchInfo 的**原始返回**落日志 ——
        //   「车端协议族」到底云端给的是几、密码给了几位，一眼可见。
        //   （此前只有结论没有原始值，导致「U8 是 DK 车」这一关键前提反复被误判。）
        AppLog.add(
            "[蓝牙直连] watchInfo 原值：authBluetoothProtocol=" + (proto.ifEmpty { "(空/缺字段)" }) +
                "，authBluetoothProtocolState=" + (protoState.ifEmpty { "(空/缺字段)" }) +
                "，blueToothPassword=" + (if (pwd.isEmpty()) "空" else "${pwd.length}字符") +
                "，bluetoothMacAddress=" + (macRaw.ifEmpty { "空" }) +
                "，code=" + (info?.code ?: "?")
        )

        // ★ 3.15.24（规格 v2 §3#1）：**整段删除「向云端取 dk」**。
        //   理由：统一走老钥匙后不需要 dk；且 legacy 对 DK 车（proto=1）同样可用（规格 §2 铁证）；
        //   授权账户取 dk 必回 `240 该功能需要车主认证`，纯属无谓试探。

        // 老钥匙路必须有 pwd14（云端这次没给 → 本机已存过就沿用，**继续**往下走；彻底没有才中断）。
        if (pwd.isEmpty()) {
            // ★★★ 3.15.84（用户 2026-10-12）：**账号在别的设备用密码登录过**时，云端 watchInfo
            //   对该账号**不回** blueToothPassword（日志原话「您的账号在 XIAOMINPNNC 上通过密码登录」）。
            //     ① **别误清已有钥匙**：本机之前若已存过 pwd，就沿用（本次取不到不影响使用）；
            //     ② **给可执行引导**：判定为「设备占用」时，明确告诉用户走「扫码授权钥匙」
            //        （或先在原设备退出登录）—— 该入口在当前版本已存在（蓝牙页扫码）。
            // ★★★ 2026-10-14（唐DMi-PLATE_0026 实机定位）：旧实现在①分支**照样 return** ⇒ 紧跟在
            //   后面的「③ 写 uid11=车主号」整段被跳过 —— 授权账户挖到的 `empowerMobile`（车主号）
            //   **白挖**，uid11 退回账号手机号 ⇒ 车机 21E2 **code=40 恒拒**（挖号日志里车主号明明是对的）。
            //   ⇒ 沿用本机已存 pwd 时**必须继续往下走**，把 uid11 / MAC / 协议族照常落盘。
            val oldPwd = CredentialManager.get(CredentialManager.BLE_WATCH_PWD).trim()
            val infoMsg = info?.msg.orEmpty()
            val busyElsewhere = infoMsg.contains("登录") || infoMsg.contains("设备") ||
                infoMsg.contains("认证") || infoMsg.contains("车主") || infoMsg.contains("手机")
            if (oldPwd.isNotEmpty()) {
                AppLog.add(
                    "[蓝牙直连] ✓ 云端这次没回蓝牙钥匙密码（${infoMsg.ifBlank { "code=${info?.code ?: "?"}" }}），" +
                        "已沿用本机保存的钥匙，继续完成准备（uid11/协议族照常落盘）"
                )
            } else {
                val t = if (busyElsewhere)
                    "✗ 云端未下发蓝牙钥匙密码：$infoMsg\n" +
                        "  原因：该账号的钥匙密码被其它设备占用（常见于「同一账户在另一台手机取过钥匙」）。\n" +
                        "  解决：到「蓝牙」页点「扫码授权钥匙」用扫码方式获取；或先在原设备清除凭据后重试。"
                else
                    "✗ watchInfo 没给 blueToothPassword（code=${info?.code ?: "?"} $infoMsg）→ 缺 pwd14，无法准备钥匙"
                AppLog.add("[蓝牙直连] " + t.replace("\n", " | "))
                return t
            }
        }

        if (pwd.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_WATCH_PWD, pwd)
        // 仅在取到值时写入（保留旧值不影响：统一走 legacy 后协议族只作记录，不参与分流）。
        if (proto.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_AUTH_PROTO, proto)
        // ★★★ 3.16.x（「按新老钥匙区分」）：state 与 proto 同口径 —— 有则写、无则保留旧值
        //   （清空职责在扫码线 saveKey，登录直取不清 state，避免误清扫码写下的值）。
        if (protoState.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_AUTH_PROTO_STATE, protoState)

        // ★★★ ③ uid11 **落"车主号"**（用户 2026-10-11 定稿），2026-11-02 修复挖号失败误判：
        //   · **Got（挖到号）**：无论主/授权账户，值即车机认的车主号 → 直接落。
        //   · **Primary（请求成功但无车主号）**：即主账户，登录账号本人就是车主 ⇒ 填登录账号手机号。
        //   · **Failed（挖号请求失败）**：**严禁**用登录账号号冒充车主号（授权账户会 code=40），
        //     也不覆盖已存的车主号；本机已有则沿用，没有则本次不写，等网络恢复后重试。
        val beforePhone = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE).trim()
        val carOwnerPhone: String = when (probe) {
            is OwnerPhoneProbe.Got -> probe.phone
            is OwnerPhoneProbe.Primary -> CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
            is OwnerPhoneProbe.Failed -> {
                AppLog.add("[蓝牙直连] ✗ 车主号挖取失败（${probe.diag}）→ 不擅自用账户手机号代替；" +
                    (if (beforePhone.isNotEmpty()) "沿用已存车主号 ${maskPhone(beforePhone)}"
                     else "本机无已存车主号，请检查网络后重试，钥匙暂不就绪"))
                beforePhone
            }
        }
        if (carOwnerPhone.isNotEmpty()) {
            val existing = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE_CANDS, "").trim()
            val merged = (listOf(carOwnerPhone) + existing.split(',').map { it.trim() })
                .filter { it.isNotEmpty() }.distinct().joinToString(",")
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE_CANDS, merged)
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE, carOwnerPhone)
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
        // ★★★ 3.15.67（仰望 U8「下发的钥匙 MAC 压根不存在」）：把云端这个值同时记成**车机真身**。
        //   实测：它就是车机广播里那段 6 字节厂商数据（raw=…07FF D3 54 DA 57 FA AD），是**身份**；
        //   而车机的**广播地址**是随机的、会变的 ⇒ 拿它当连接地址用，永远「找不到车」。
        //   记成真身后，扫描侧就能靠「广播里的真身」认出本车、并把连接地址跟到当前活地址。
        if (boundMac.isNotEmpty() &&
            CredentialManager.get(CredentialManager.BLE_CAR_IDENTITY, "").trim().isEmpty()
        ) {
            CredentialManager.put(CredentialManager.BLE_CAR_IDENTITY, boundMac)
        }

        // ★★★ 3.15.24（规格 v2 §3#2）：**统一走老钥匙** —— 不再按车端协议族分流。
        //   ★ 2026-10-11 回滚说明：曾试"按车端协议族分流（清掉本键）"，但 DK 车（proto=1）在
        //     **没有扫码 / 没有 dk 凭据**时会被逼走 DK 链路 ⇒ 认证必失败、**登录直取被废**，
        //     且新版无扫码入口兜底。⇒ 恢复写死 "legacy"：DK 车同样走 legacy（旧钥匙），
        //     车端协议族只落日志、不参与分流。
        //   ★★★ 2026-10-12（U8 车主实修，两天 65 次认证 code=40 定位）：写死 "legacy" 有一个
        //     **致命盲区 —— 已经扫码授权的 DK 用户**。车主 09:16 扫码成功（真实 dk + 蓝牙密码 +
        //     BLE_AUTH_PROTO=1 全部落盘），但随后每次登录直取都把本键重写回 "legacy" ⇒
        //     explicitlyLegacy() 恒 true ⇒ DK 车机被逼走 legacy 握手，UserId/Pwd 认证
        //     **code=40 恒拒**（扫描/GATT/版本帧/KA 全通，唯独认证被拒）⇒「验证未通过 →
        //     绑不上车 → 找不到车」。而 3.14.191（未写死 legacy）同机 DK 认证通过实证。
        //   ⇒ 现改为：**本机有「扫码来源的真实 dk」时不再强制 legacy**（并解除已写入的强制值，
        //     协议判据 explicitlyLegacy() 自动按车端 authBluetoothProtocol 走 DK）；
        //     没有扫码 dk 才写 "legacy"（保住「登录直取、无扫码」用户的主链路，回滚原因不复发）。
        val hasScanDk = CredentialManager.get(CredentialManager.BLE_DK_SRC, "").trim() == "scan" &&
                CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim().isNotEmpty()
        val modeNote: String
        if (hasScanDk) {
            if (CredentialManager.get(CredentialManager.BLE_PROTO_MODE, "").trim() == "legacy") {
                CredentialManager.put(CredentialManager.BLE_PROTO_MODE, "")
            }
            modeNote = "协议=按车端协议族（本机有扫码真实钥匙，交还判据；云端 proto=${proto.ifEmpty { "(未知)" }}）"
        } else {
            CredentialManager.put(CredentialManager.BLE_PROTO_MODE, "legacy")
            modeNote = "协议=标准（统一；车端协议族=${proto.ifEmpty { "(未知)" }} 仅记录、不参与分流）"
        }

        val masked = maskPhone(CredentialManager.get(CredentialManager.BYD_USERNAME).trim())
        val t = buildString {
            append("✓ 蓝牙直连已就绪（本机凭据 · 未扫码）\n")
            append("  uid11 来源：")
            when (probe) {
                is OwnerPhoneProbe.Got -> {
                    append("授权账户 → 挖到车主号 ${maskPhone(probe.phone)}")
                    if (beforePhone.isNotEmpty() && beforePhone != probe.phone) {
                        append("（原 ${maskPhone(beforePhone)} 已替换）")
                    }
                }
                is OwnerPhoneProbe.Primary -> append("主账户 → 账户手机号即车主号 $masked")
                is OwnerPhoneProbe.Failed -> append("挖号失败 → " +
                    (if (carOwnerPhone.isNotEmpty()) "沿用已存车主号 ${maskPhone(carOwnerPhone)}（未重新挖取）"
                     else "本机无车主号，钥匙暂不就绪，请检查网络后重试"))
            }
            append("\n  pwd14 = " +
                (if (pwd.isNotEmpty()) "云端 blueToothPassword" else "本机已存（云端本次未回）") +
                "（${CredentialManager.get(CredentialManager.BLE_WATCH_PWD).trim().length} hex）")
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
    /**
     * 挖「车机认的车主号」的结果（2026-11-02 修复：区分三种情形，杜绝「挖号失败」被误判成「主账户」）。
     *  · [Got]      请求成功且挖到合法 11 位车主号（主/授权账户都可能有，值即车机认的号）。
     *  · [Primary]  请求成功，但账号体系未给出车主号 —— 即主账户，登录账号本人就是车主，可安全回落登录账号号。
     *  · [Failed]   请求失败（网络/云端/无记录）—— 无法判定账户类型，**严禁**用登录账号号冒充车主号。
     */
    private sealed class OwnerPhoneProbe {
        abstract val diag: String
        data class Got(val phone: String, override val diag: String) : OwnerPhoneProbe()
        data class Primary(override val diag: String) : OwnerPhoneProbe()
        data class Failed(override val diag: String) : OwnerPhoneProbe()
    }

    private fun fetchOwnerPhone(cfg: BydConfig, session: BydSession, vin: String): OwnerPhoneProbe {
        val res = runCatching {
            BydCloud.postTokenJson(
                http, cfg, session, BydCloud.EP_VEHICLE_LIST,
                BydCloud.buildCnInnerBase(cfg, System.currentTimeMillis())
            )
        }.getOrNull() ?: return OwnerPhoneProbe.Failed("(车辆列表请求失败/为空)")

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
            ?: return OwnerPhoneProbe.Primary("(车辆列表里没找到含 VIN 的记录)")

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

        if (hits.isEmpty()) return OwnerPhoneProbe.Primary("(车辆记录里没有 phone/mobile/tel 类字段 —— 账号体系不给手机号)")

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
        // ★ 2026-11-02 修复：挖到合法号 → Got；否则视为主账户（请求成功但无车主号），不再笼统回 ""。
        return if (chosen.isNotEmpty()) OwnerPhoneProbe.Got(chosen, diag)
        else OwnerPhoneProbe.Primary(diag)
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
