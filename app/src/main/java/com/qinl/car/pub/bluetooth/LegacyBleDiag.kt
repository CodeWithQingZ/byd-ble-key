package com.qinl.car.pub.bluetooth

import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils

/**
 * ★★★ 3.14.83：**老钥匙（legacy）握手逐步诊断** —— 把「到底哪一步不对」打印出来。
 *
 * 起因（用户 2026-10-01）：
 *   「蓝牙还是不行。我怀疑都不是你的控制指令或者是握手协议问题，而是你获取签证，
 *     蓝牙签证根本就是一个假的签证或者是比亚迪拒绝……这个需要你详细给我查一下。
 *     具体出错在哪一步打印日期肯定能打印的出来的。」
 *
 * 现场实况（phone-20261001.log，3.14.82，19:23–19:27 共 68 次握手尝试）：
 *   版本帧 → 车机回 `A5 5A 22 01 00 C6 8C 53 19 DF A6 6C 32 F8 BF 85 4B BD F5 FA` ✓
 *   KA 帧  → 车机回 `A5 5A 20 00 00 00 01 46 1D 43 3D 00 00 C6 8C 53 19 EA F5 FA` ✓
 *   UserId 帧 + Pwd 帧 → **车机零应答**（重发 3 次全静默）✗
 *   ⇒ 车机在"链路 + 帧格式 + 会话"这三层都是通的（否则不会回 0x22/0x20），
 *     唯独**不认我们的 uid/pwd 密文帧** —— 与"凭据/加密输入不对"高度吻合。
 *
 * 但"到底哪里不对"光看现有日志分辨不了，所以本文件把官方 BydAutoKey 自带的那几组
 * **判定探针**照搬过来，逐步落盘：
 *
 *   · `probeChallengeEffect` 判据 —— `setSocG2()` 前后帧是否变化？
 *       变   ⇒ 全局 g2 参与加密 ⇒ 握手只要在 0x20 后喂 G2 就行（我们的喂法对）
 *       不变 ⇒ 这两个函数**不吃**全局 g2 ⇒ 必须改用 `createAuthPwdFrame` 或另找喂法
 *   · `probeG2Full` ④c 判据 —— 换一个全 0 的 pwd，帧变不变？
 *       相同 ⇒ **pwd 输入被忽略**（帧只由 g2+密钥决定）
 *       不同 ⇒ pwd 输入参与加密 ✅
 *   · `checkIkeyValid(uid, pwd, verifyCode)` —— 原厂库自带的**凭据校验**
 *       （官方注释口径：返回非 0 = 通过）
 *
 * 另外本文件还会把**我们自己算的明文帧**与**原厂密文帧**并排打印，
 * 一眼就能看出「原厂库到底有没有吃我们喂进去的 uid/pwd」。
 *
 * ⚠ 崩溃防护：每次 native 调用**前**先返回一行「调用中…」，由调用方立刻落盘。
 *   某个签名猜错导致 native abort 时，日志里最后一条「调用中…」就是凶手
 *   （与官方 NativeProbeService 的隔离进程探针同一思路，只是这里省掉了隔离进程）。
 */
object LegacyBleDiag {

    private fun hx(b: ByteArray?): String =
        if (b == null) "(null)" else "${b.size}B ${LegacyBleFrames.hexOf(b)}"

    private fun same(a: ByteArray?, b: ByteArray?): Boolean =
        a != null && b != null && a.contentEquals(b)

    private inline fun step(out: ICollector, tag: String, block: () -> String) {
        out.add("$tag 调用中…")
        out.add("$tag → " + try {
            block()
        } catch (t: Throwable) {
            "异常 ${t.javaClass.simpleName}: ${t.message}"
        })
    }

    /** 收集器：调用方负责把每一行立刻写进 AppLog（崩溃也留痕）。 */
    interface ICollector { fun add(line: String) }

    /**
     * 跑完整诊断。[uid11] = 手机号前 11 位，[pwd14] = md5(密码)[0:14]，[pwdHex] = pwd14 的 28 位 hex。
     * [kaPayload] = 车机 KA 应答的 payload（已去 A5 5A 头 / F5 FA 尾）；没收到时传 null。
     */
    fun run(
        out: ICollector,
        uid11: String,
        pwd14: ByteArray,
        pwdHex: String,
        kaPayload: ByteArray?
    ) {
        out.add("═══ [诊断] 老钥匙握手逐步定位（3.14.108）═══")

        // ── 第 0 步：凭据来源（用户怀疑的"假签证"，先把来源摊开）──
        out.add("[0] 凭据来源")
        out.add("    uid11 = $uid11（来源 = ${LegacyBleFrames.uid11Source()}）")
        out.add("    pwd14 = ${pwdHex.take(6)}…（${pwd14.size}B，来源 = ${LegacyBleFrames.pwdSource()}）")
        out.add("    官方老钥匙口径（BydDk authProtocol=0）：「Pwd 帧用 shared_bt_password，无需网络」；")
        out.add("      本机若没有 shared_bt_password 只能 md5 兜底 ⇒ 车机基本必拒（真机日志：UserId/Pwd 帧零应答）。")
        out.add("    明文帧（本机 Kotlin 算的，仅作对照）：")
        out.add("      userIdFrame = ${LegacyBleFrames.hexOf(LegacyBleFrames.userIdFrame(uid11))}")
        out.add("      pwdFrame    = ${LegacyBleFrames.hexOf(LegacyBleFrames.pwdFrame(pwd14))}")

        // ── 第 1 步：native 库就绪 ──
        step(out, "[1] getServiceUUID") { BtJniUtils.getServiceUUID() ?: "(null)" }
        step(out, "[1] getSendCharacteristicUUID") { BtJniUtils.getSendCharacteristicUUID() ?: "(null)" }

        // ── 第 2 步：官方 prepareLegacyHandshake() ──
        step(out, "[2] setBluetoothVersion(1)") { "返回 " + BtJniUtils.setBluetoothVersion(1) }
        step(out, "[2] clearVerifyCode") { BtJniUtils.clearVerifyCode(); "OK" }

        // ── 第 3/4 步：版本帧 / KA 帧 —— 实际发送口径（3.14.108 定案）──
        step(out, "[3] createVersionFrame()（仅对照；实际发的是**抓包常量**）") {
            val f = BtJniUtils.createVersionFrame()
            hx(f) + "  ｜ 实际发常量 ${LegacyBleFrames.hexOf(LegacyBleFrames.VERSION_FRAME)}" +
                if (same(f, LegacyBleFrames.VERSION_FRAME)) "（与本对照一致 ✅）"
                else "（本对照是 so 随机帧，官方 buildLegacyVersionFrame 优先常量，故不一致属正常）"
        }
        step(out, "[4] createKaFrame(0,0,0)（**实际发送的就是它**）") {
            val f = BtJniUtils.createKaFrame(0, 0, 0)
            hx(f) + "  ｜ ★3.14.108：KA 帧**动态生成**（官方 buildLegacyKaFrame 口径）" +
                if (same(f, LegacyBleFrames.KA_FRAME)) "（恰好等于旧常量，罕见）"
                else "（≠ 旧常量 ${LegacyBleFrames.hexOf(LegacyBleFrames.KA_FRAME)} —— 正常，KA 帧含 SecureRandom 随机数）"
        }

        // ── 第 5 步：喂挑战之前的基线帧 ──
        val uidBefore = try { BtJniUtils.createUserIdFrame(uid11) } catch (t: Throwable) { out.add("    uid基线异常 ${t.message}"); null }
        val pwdBefore = try { BtJniUtils.createPwdFrame(pwdHex) } catch (t: Throwable) { out.add("    pwd基线异常 ${t.message}"); null }
        out.add("[5] 喂挑战「之前」的基线帧：")
        out.add("    uid = ${hx(uidBefore)}")
        out.add("    pwd = ${hx(pwdBefore)}")

        // ── 第 6 步：喂挑战（与官方 feedLegacyKaChallenge 完全同序）──
        var g2 = 0
        var vc = Int.MIN_VALUE
        val kaPl: ByteArray? = kaPayload?.takeIf { it.isNotEmpty() }
        if (kaPl == null) {
            out.add("[6] 未收到车机 KA 应答 → 跳过喂挑战（这一步没走到，说明卡在更前面）")
        } else {
            out.add("[6] 喂挑战（clearVerifyCode → parseG2 → parseVerifyCode → setSocG2）")
            out.add("    入参 payload = ${LegacyBleFrames.hexOf(kaPl)}")
            step(out, "[6] parseG2") { "0x%08X".format(BtJniUtils.parseG2(kaPl).also { g2 = it }) }
            step(out, "[6] parseVerifyCode") { "0x%08X".format(BtJniUtils.parseVerifyCode(kaPl).also { vc = it }) }
            step(out, "[6] setSocG2(0x%08X)".format(g2)) { BtJniUtils.setSocG2(g2); "OK" }
        }

        // ── 第 7 步：喂挑战之后的帧 + 挑战敏感度判定（官方 probeChallengeEffect 判据）──
        val uidAfter = try { BtJniUtils.createUserIdFrame(uid11) } catch (t: Throwable) { null }
        val pwdAfter = try { BtJniUtils.createPwdFrame(pwdHex) } catch (t: Throwable) { null }
        out.add("[7] 喂挑战「之后」的帧（= 真正要发给车机的）：")
        out.add("    uid = ${hx(uidAfter)}")
        out.add("    pwd = ${hx(pwdAfter)}")

        if (kaPl != null) {
            // 把 g2 换成一个明显不同的值，看帧是否随之变化
            val altG2 = g2 xor 0x01010101
            val uidAlt = try { BtJniUtils.setSocG2(altG2); BtJniUtils.createUserIdFrame(uid11) } catch (t: Throwable) { null }
            val pwdAlt = try { BtJniUtils.createPwdFrame(pwdHex) } catch (t: Throwable) { null }
            // 还原正确会话态
            try { BtJniUtils.clearVerifyCode(); BtJniUtils.parseG2(kaPl); BtJniUtils.parseVerifyCode(kaPl); BtJniUtils.setSocG2(g2) } catch (_: Throwable) {}
            val uidMoves = !same(uidAfter, uidAlt)
            val pwdMoves = !same(pwdAfter, pwdAlt)
            out.add("[7b] ★ 挑战敏感度（官方 probeChallengeEffect 判据；换 g2=0x%08X 再出帧）".format(altG2))
            out.add("       createUserIdFrame 前后：${if (uidMoves) "**变了** ✅ g2 参与加密" else "没变 ⚠"}")
            out.add("       createPwdFrame    前后：${if (pwdMoves) "**变了** ✅ g2 参与加密" else "没变 ⚠"}")
            if (!uidMoves && !pwdMoves) {
                out.add("       ⇒ 这两个函数**不吃全局 g2**（官方结论原文）⇒ 应改用 createAuthPwdFrame / 或另找喂法")
                out.add("          —— 若是这样，我们发的密文帧 = 常量，车机当然拒。")
            }
        }

        // ── 第 8 步：pwd 输入敏感度（官方 probeG2Full ④c 判据）──
        val pwdZero = try { BtJniUtils.createPwdFrame("0000000000000000000000000000") } catch (t: Throwable) { null }
        out.add("[8] ★ pwd 输入敏感度（全 0 pwd 对照）：")
        out.add("    createPwdFrame(全0) = ${hx(pwdZero)}")
        out.add("    " + if (same(pwdAfter, pwdZero))
            "相同 ⇒ **pwd 输入被忽略**（帧只由 g2+密钥决定）—— 那我们填的密码根本没参与"
        else "不同 ⇒ pwd 输入参与加密 ✅")

        // ── 第 9 步：uid 输入敏感度 ──
        val uidZero = try { BtJniUtils.createUserIdFrame("00000000000") } catch (t: Throwable) { null }
        out.add("[9] ★ uid 输入敏感度（全 0 uid 对照）：")
        out.add("    createUserIdFrame(全0) = ${hx(uidZero)}")
        out.add("    " + if (same(uidAfter, uidZero))
            "相同 ⇒ **uid 输入被忽略**"
        else "不同 ⇒ uid 输入参与加密 ✅")

        // ── 第 10 步：原厂凭据校验 checkIkeyValid ──
        if (vc == Int.MIN_VALUE) {
            out.add("[10] checkIkeyValid —— 未拿到 verifyCode（没走到喂挑战）→ 跳过")
        } else {
            step(out, "[10] checkIkeyValid(uid11, pwdHex, verifyCode=0x%08X)".format(vc)) {
                val r = BtJniUtils.checkIkeyValid(uid11, pwdHex, vc)
                "返回 $r  ⇒ 按官方口径「非 0 = 通过」→ " + if (r != 0) "凭据✅" else "凭据❌（车机侧大概率也是拒）"
            }
        }

        // ── 第 11 步：createAuthPwdFrame 对照 ──
        step(out, "[11] createAuthPwdFrame(pwdHex)") {
            val f = BtJniUtils.createAuthPwdFrame(pwdHex)
            hx(f) + "  ｜ 与 createPwdFrame " + if (same(f, pwdAfter)) "**相同**（两者同源）" else "不同"
        }
        step(out, "[11] createAuthUserIdFrame(uid11)") { hx(BtJniUtils.createAuthUserIdFrame(uid11)) }

        // ── 第 14 步：★ 2026-10-04 凭据枚举自检（核心排障手段）──
        //
        //   动机：实车证据（phone-20261004.log 14:27–14:29，老钥匙车 02:00:00:00:00:21）显示
        //     版本帧→回 0x22、KA 帧→回 0x20、喂挑战有效（g2 确实参与加密），
        //     但 UserId/Pwd 密文帧**车机零应答**，且本机 so 的 checkIkeyValid 返回 0（不通过）。
        //   ⇒ 凭据（uid11 或 pwd14）至少有一个不对，但**缺完整原值**离线推不出来。
        //
        //   关键：checkIkeyValid(uid, pwdHex, vc) 是**纯本机计算**（不需要车机，只要一个 vc）。
        //     于是可以在一台设备上、连一次车机拿到 vc 之后，**本地枚举**所有候选组合，
        //     哪个返回非 0（官方口径「非 0 = 通过」）就是正确凭据 —— 不必实车反复试。
        //
        //   本步同时把 identifier / shared_bt_password 的**长度与脱敏原值**打出来，
        //     便于判断「superId 前 11 位到底是不是手机号」。
        if (vc != Int.MIN_VALUE) {
            out.add("[14] ★ 凭据枚举自检（checkIkeyValid，非 0 = 通过）")
            val cm = com.qinl.car.pub.CredentialManager
            val phone = cm.get(cm.BYD_USERNAME).trim()
            val superId = cm.get(cm.BLE_WATCH_USER_ID).trim()
            val pass = cm.get(cm.BYD_PASSWORD).trim()
            val bt = cm.get(cm.BLE_WATCH_PWD).trim()
            fun mask(s: String) = if (s.length <= 8) "*".repeat(s.length) else s.take(4) + "****" + s.takeLast(4)
            out.add("    原值(脱敏)：identifier=${mask(superId)}（${superId.length} 位）  shared_bt_pwd=${if (bt.isEmpty()) "(空)" else bt.take(6) + "…（" + bt.length + " 位）"}")
            out.add("    手机号(手填)=${if (phone.isEmpty()) "(空)" else mask(phone) + "（" + phone.length + " 位）"}")

            val uids = LinkedHashMap<String, String>()
            if (phone.length >= 11) uids["uid=手机号前11"] = phone.substring(0, 11)
            if (superId.length >= 11) uids["uid=superId前11"] = superId.substring(0, 11)
            if (superId.length > 11) uids["uid=superId全长"] = superId
            if (phone.isNotEmpty()) uids["uid=手机号原样"] = phone

            val pwds = LinkedHashMap<String, String>()
            // ① shared_bt_password：hex → 前 14 字节 → 大写 hex（官方 setLegacyBtPwd 口径）
            LegacyBleFrames.hexToBytesSafe(bt)?.let { b ->
                if (b.size >= 14) pwds["pwd=shared[0:14]大写"] = LegacyBleFrames.hexOf(b.copyOfRange(0, 14))
                if (b.size >= 14) pwds["pwd=shared[0:14]小写"] = LegacyBleFrames.hexOf(b.copyOfRange(0, 14)).lowercase()
            }
            // ② shared_bt_password 原样字符串（若本身就是 28 hex）
            if (bt.length >= 14) {
                pwds["pwd=shared原样(截28)"] = bt.take(28)
                pwds["pwd=shared原样小写"] = bt.take(28).lowercase()
            }
            // ③ md5(登录密码)[0:14]（官方 applyCloudAccount 兜底）
            if (pass.isNotEmpty()) {
                pwds["pwd=md5(密码)[0:14]"] = LegacyBleFrames.hexOf(LegacyBleFrames.pwd14Of(pass))
            }
            // ④ ★ 3.14.120：若云端下发的那串其实是"原始密码"（官方字段 shared_bt_password 的语义就是 password），
            //   官方 applyCloudAccount 口径要 **md5(password)[0:14]** —— 这一组 3.14.119 漏测了，是本版重点。
            if (bt.isNotEmpty()) {
                pwds["pwd=md5(shared原文)[0:14]"] = LegacyBleFrames.hexOf(LegacyBleFrames.pwd14Of(bt))
            }
            // ⑤ ★ 3.14.120：若那串既不是 hex 也不是原文密码，而是 base64
            try {
                val b64 = android.util.Base64.decode(bt, android.util.Base64.DEFAULT)
                if (b64.size >= 14) pwds["pwd=base64(shared)[0:14]"] = LegacyBleFrames.hexOf(b64.copyOfRange(0, 14))
            } catch (_: Throwable) {}

            var hit = 0
            for ((un, u) in uids) {
                for ((pn, p) in pwds) {
                    val r = try { BtJniUtils.checkIkeyValid(u, p, vc) } catch (t: Throwable) { -9999 }
                    val mark = if (r != 0) { hit++; "   ★★★ 通过！" } else ""
                    out.add("    $un | $pn → $r$mark")
                }
            }
            if (hit == 0) {
                out.add("    ⇒ 全部组合返回 0：本机 so 对以上凭据**均不认可**。")
                out.add("       （可能原因：① pwd 不是这些来源；② checkIkeyValid 的第三参不是 verifyCode；")
                out.add("         ③ 该车机/账号的蓝牙密码需另经官方激活流程写入 —— 需进一步核对）")
            }
        } else {
            out.add("[14] 凭据枚举自检 —— 未拿到 verifyCode，跳过")
        }

        out.add("[12] 发送顺序（与官方 golden 一致）：版本帧 → 期望 A5 5A 22")
        out.add("     → KA 帧 → 期望 A5 5A 20 → UserId 帧 → Pwd 帧 → 期望 A5 5A 21 E2 01")
        out.add("     ★ 3.14.108：版本帧发**抓包常量**（官方 buildLegacyVersionFrame 优先常量）；")
        out.add("       KA 帧发**原厂动态帧**（createKaFrame(0,0,0)，官方 buildLegacyKaFrame 口径，含随机数）。")
        out.add("       [4] 的输出 = 实际发出的 KA 帧。")
        out.add("     ⚠ 若前两步都收到、第三步零应答 ⇒ 问题在**凭据/密文输入**，不在协议流程。")

        // ★ 诊断会把 so 内部态搅动（尤其 checkIkeyValid 之后出帧会变）→ 还原成「刚喂完挑战」，
        //   否则紧接着真正要发的 uid/pwd 帧会被诊断带跑偏。
        if (kaPl != null) {
            try {
                BtJniUtils.clearVerifyCode()
                BtJniUtils.parseG2(kaPl)
                BtJniUtils.parseVerifyCode(kaPl)
                BtJniUtils.setSocG2(g2)
                out.add("[13] 已还原会话态（诊断会搅动 so 内部态，必须还原后再发真帧）✅")
            } catch (t: Throwable) {
                out.add("[13] ⚠ 还原会话态失败：${t.javaClass.simpleName}: ${t.message}")
            }
        }
        out.add("═══ [诊断] 结束 ═══")
    }
}
