package com.qinl.car.pub.bluetooth

import android.content.Context
import com.qinl.car.pub.CredentialManager
import java.security.MessageDigest

/**
 * 老钥匙（legacy）**凭据解析**工具。
 *
 * 背景：官方 BydAutoKey 3.45.7 的 BLE 控车帧有 4 条优先路，其中第 3 条是
 *   `ctrlProtocol==1 && crcReady()` —— `crcReady()` 只要「手机号(11位) + 密码材料」。
 * 帧本身现在一律由原厂 so 生成（见 BleAuthSession），本文件**不再造任何帧**，
 * 只负责把凭据从本机各来源里取出来：
 *   · uid11 = **车机认的车主手机号**前 11 位（官方 pickUid11 口径；授权账户靠登录直连挖
 *     `empowerMobile` 得到），退化才是 identifier(superId) 前 11 位
 *     —— 本车实测此路 code=40，**只在手机号全缺时**才用；
 *   · pwd14 = 云端 `blueToothPassword`（BLE_WATCH_PWD，**设备级、同车同一把**），兜底才是 md5(登录密码)。
 * ⇒ **登录一条道就跑通**（3.15.13 起：账号登录 → 挖车主手机号 + 取蓝牙密码 → legacy 直控）。
 *   实机铁证（2026-10-09 交接文档）：飞行模式（纯蓝牙、无网络）解锁 **571ms** 成功
 *   ⇒ 控车与云端彻底解耦；车主账号与授权账号都能连。
 */
object LegacyBleFrames {

    fun hex(s: String): ByteArray {
        val t = s.replace(" ", "").replace("\n", "").trim()
        require(t.length % 2 == 0) { "hex 长度必须是偶数" }
        return ByteArray(t.length / 2) { ((Character.digit(t[it * 2], 16) shl 4) or Character.digit(t[it * 2 + 1], 16)).toByte() }
    }

    fun hexOf(b: ByteArray): String = b.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    fun md5(b: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(b)

    // ─────────────────── 纯软件帧生成（★ 3.16.20 从 3.14.163 原样抄回） ───────────────────
    //
    //  背景：3.16.x 把帧生成整体改走 so（原厂库），顺手把这套纯软件实现删了。
    //  但老钥匙控制帧的**降级分支**要用它 —— 而且它是排障时唯一的「可比对基线」
    //  （官方密文帧解密后 = 这套明文帧，逐字节一致）。
    //  ⇒ 用户 2026-10-16「你复制一条完整的老用户扫码路有这么难吗？」后原样补回。

    /** CRC-8/ATM：poly=0x07，init=0x00（与 native 一致；`crc8({5A,A1,D6},2)==0xD6` 自检过）。 */
    fun crc8(data: ByteArray, n: Int = data.size): Int {
        val len = if (n > data.size) data.size else n
        var c = 0
        for (i in 0 until len) {
            c = c xor (data[i].toInt() and 0xFF)
            repeat(8) {
                c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF
            }
        }
        return c and 0xFF
    }

    /** 标准 CRC-32（IEEE，与 java.util.zip.CRC32 同值）。 */
    fun crc32(data: ByteArray, n: Int = data.size): Long {
        val len = if (n > data.size) data.size else n
        var crc = 0xFFFFFFFFL
        for (i in 0 until len) {
            crc = crc xor (data[i].toLong() and 0xFF)
            repeat(8) {
                crc = if (crc and 1L != 0L) (crc shr 1) xor 0xEDB88320L else crc shr 1
            }
        }
        return (crc xor 0xFFFFFFFFL) and 0xFFFFFFFFL
    }

    /**
     * ★ 老钥匙 UserId 帧（官方 `BydKeyFrame.userIdFrame`）：`5B B5 E1 ‖ uid11(11B) ‖ FF FF FF ‖ crc8 ‖ F5 FA`
     *   与 native 的 `createUserIdFrame(String)` 字节级一致（自检向量已比对）。
     */
    fun userIdFrame(uid11: String): ByteArray {
        val u = uid11.toByteArray(Charsets.UTF_8)
        val b = ByteArray(20)
        b[0] = 0x5B; b[1] = 0xB5.toByte(); b[2] = 0xE1.toByte()
        System.arraycopy(u, 0, b, 3, minOf(11, u.size))
        for (i in 14..16) b[i] = 0xFF.toByte()
        b[17] = crc8(b, 16).toByte()
        b[18] = 0xF5.toByte(); b[19] = 0xFA.toByte()
        return b
    }

    /** ★ 老钥匙 Pwd 帧（官方 `BydKeyFrame.pwdFrame`）：`5B B5 E2 ‖ pwd14(14B) ‖ crc8 ‖ F5 FA` */
    fun pwdFrame(pwd14: ByteArray): ByteArray {
        val b = ByteArray(20)
        b[0] = 0x5B; b[1] = 0xB5.toByte(); b[2] = 0xE2.toByte()
        System.arraycopy(pwd14, 0, b, 3, minOf(14, pwd14.size))
        b[17] = crc8(b, 16).toByte()
        b[18] = 0xF5.toByte(); b[19] = 0xFA.toByte()
        return b
    }

    /**
     * ★ 老钥匙控制帧（官方 `BydKeyFrame.ctrlFrameCrc`）：
     *   `5B B5 E5 cmd seqHi seqLo (cmd==3?00:FF) FF×6 ‖ CRC32BE(uid11‖pwd14) ‖ crc8(frame[0:16]) ‖ F5 FA`
     *   纯软件，车端靠 `CRC32(uid11‖pwd14)` 认身份 —— 不需要 dk、不需要会话密钥。
     *
     *   ⚠ 官方扫码路径**优先**用原厂库加密帧（`createCtrlCmdFrameWithUserInfo`），
     *     本函数只作降级：实测明文帧车机**零响应**，它的作用是「不发崩 + 留可比对证据」。
     */
    fun ctrlFrameCrc(cmd: Int, seq: Int, uid11: String, pwd14: ByteArray): ByteArray {
        val b = ByteArray(20)
        b[0] = 0x5B; b[1] = 0xB5.toByte(); b[2] = 0xE5.toByte()
        b[3] = (cmd and 0xFF).toByte()
        b[4] = ((seq ushr 8) and 0xFF).toByte()
        b[5] = (seq and 0xFF).toByte()
        b[6] = if (cmd == 3) 0x00 else 0xFF.toByte()
        for (i in 7..12) b[i] = 0xFF.toByte()
        val u = uid11.toByteArray(Charsets.UTF_8)
        val uidB = ByteArray(11).also { System.arraycopy(u, 0, it, 0, minOf(11, u.size)) }
        val pwdB = ByteArray(14).also { System.arraycopy(pwd14, 0, it, 0, minOf(14, pwd14.size)) }
        val crc = crc32(uidB + pwdB)
        b[13] = ((crc ushr 24) and 0xFF).toByte()
        b[14] = ((crc ushr 16) and 0xFF).toByte()
        b[15] = ((crc ushr 8) and 0xFF).toByte()
        b[16] = (crc and 0xFF).toByte()
        b[17] = crc8(b, 16).toByte()
        b[18] = 0xF5.toByte(); b[19] = 0xFA.toByte()
        return b
    }

    /**
     * ★★★ 3.14.110：uid11 = 官方 `pickUid11(phone, superId)` 的口径 —— **手机号优先，其次 superId**。
     *
     *   `BydBle.pickUid11`（BydBle 实现）：
     *     ```
     *     String p = phone.trim();
     *     if (p.length() >= 11) return p.substring(0, 11);        // ① 手机号够 11 位 → 用它
     *     String s = superId.trim();
     *     return s.length() >= 11 ? s.substring(0, 11) : "";      // ② 否则用 superId（扫码下发的 identifier）
     *     ```
     *   扫码流程 `saveKey()` 会把云端 identifier(=superId) 落进 [CredentialManager.BLE_WATCH_USER_ID]，
     *   所以**只扫码、从没手填账号**的老钥匙用户，也能拿到 uid11 —— 蓝牙解锁不依赖登录账号。
     */
    fun pickUid11(phone: String, superId: String): String {
        val p = phone.trim()
        if (p.length >= 11) return p.substring(0, 11)
        val s = superId.trim()
        return if (s.length >= 11) s.substring(0, 11) else ""
    }

    /**
     * ★★★ 3.14.162：老钥匙手机号（uid11 首选来源）的**多源取值链**。
     *
     *   背景（2026-10-07 真机复盘）：uid11 原先只认 [CredentialManager.BLE_WATCH_PHONE] 一个键，
     *   该键一旦为空（云端某次没给 `shared_bt_phone`、或换机/清数据后没再扫到），
     *   就会**静默退化**成 superId 前 11 位 ⇒ 车机 code=40（离线解官方 golden 抓包实证）。
     *   而扫码时**正则抓到的号码候选**（[CredentialManager.BLE_WATCH_PHONE_CANDS]）里明明有正确号
     *   （实机：某用户手机号，:probe 命中过、主链路 code=1 过）。
     *   ⇒ 这里把「号码候选首选」接进主链路兜底，不让单键为空就废掉整条链路。
     */
    /**
     * ★★★ 3.14.167：**规范 11 位手机号形态**（1 开头、全数字、恰 11 位）—— uid 候选的第一道闸门。
     *   为什么要闸：候选/直取值只要不是"规规矩矩的手机号"，拿去当 uid11 必然被车机 code=40
     *   （实测：18 位 superId 前 11 位 ≠ 手机号 ⇒ 必拒）。
     *   ⇒ 宁可不进候选（退回 superId 兜底并**落日志说明**），也不拿一个注定失败的值去握手。
     */
    private fun okPhone11(s: String) = s.length == 11 && s[0] == '1' && s.all { it.isDigit() }

    fun watchPhoneCands(): List<String> {
        val csv = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE_CANDS, "").trim()
        if (csv.isEmpty()) return emptyList()
        return csv.split(',').map { it.trim() }.filter { okPhone11(it) }
    }

    /** 老钥匙手机号 = 手填/云端直取优先，其次「号码候选」首个 11 位。 */
    fun watchPhone(): String {
        val p = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE).trim()
        if (okPhone11(p)) return p
        return watchPhoneCands().firstOrNull().orEmpty()
    }

    /**
     * ★★★ 3.14.162：uid11 **候选序列**（按优先级），供握手在认证失败时逐个自动尝试。
     *   顺序 = 手机号(手填/云端直取) → 号码候选全集 → 账号手机号 → superId 前 11 位；去重、只留 ≥11 位。
     */
    fun uidCandidates(): List<String> {
        val out = LinkedHashSet<String>()
        val phone = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE).trim()
        // ★★★ 3.14.167：三条来源一律过 [okPhone11] 形态闸 —— 不合格的（如 18 位 superId）**不进候选**，
        //   而不是 `substring(0,11)` 切一段注定被车机拒掉的号去握手（旧写法 `length >= 11` 就会这么干）。
        if (okPhone11(phone)) out.add(phone)
        for (c in watchPhoneCands()) if (okPhone11(c)) out.add(c)
        val user = CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
        if (okPhone11(user)) out.add(user)
        // ★★★ 3.15.11（合并自测试版线）：superId 前 11 位是**退化来源** —— 本车实测此路 **code=40**
        //   （车机只认手机号，superId 切片 ≠ 手机号）。原先**无条件**挂在候选链尾（3.14.162），
        //   会白多试一轮，且日志里看不出"这是退化"。现在**只在前面完全没有手机号来源时才启用**，
        //   并单独标注来源 —— 不让"手机号缺失"这个真因被一条注定失败的候选掩盖。
        if (out.isEmpty()) {
            val sid = CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID).trim()
            if (sid.length >= 11) {
                com.qinl.car.pub.AppLog.add(
                    "蓝牙 uid 退化：手机号/号码候选/账号均缺，暂用 superId 切片 ${sid.substring(0, 11)}（本车实测预期 code=40）")
                out.add(sid.substring(0, 11))
            }
        }
        return out.toList()
    }

    /**
     * ★★★ 3.14.162：返回 **uid 候选列表 + pwd14**（老钥匙）。握手用它做「失败自动换 uid」。
     *   与 [resolveLogin] 的区别：不只给一个 uid，而是给一串（含号码候选兜底）。
     */
    fun resolveLoginCandidates(): Pair<List<String>, ByteArray>? {
        val cands = uidCandidates()
        if (cands.isEmpty()) return null
        val pwd = resolvePwd14() ?: return null
        return cands to pwd
    }


    /** pwd14 = md5(密码)[0:14] 字节（官方 `applyCloudAccount`）。 */
    fun pwd14Of(password: String): ByteArray = md5(password.toByteArray(Charsets.UTF_8)).copyOfRange(0, 14)

    // ── 门控专用：老钥匙是否可用（带缓存 —— 扫描主循环每 200ms 调一次也不心疼）──
    @Volatile private var readyKey = ""
    @Volatile private var readyVal = false

    /**
     * ★ 3.14.79：控车是否已就绪（**老钥匙口径**）= 模式不是 "dk" 且本机有账号+密码。
     *
     * 本方法是把 [isKeyReady] 那套「必须有 dk」的门控改写成「登录了就算就绪」的唯一入口。
     * 只读凭据字符串、不跑 md5、不碰 native，所以可以放心地放在扫描主循环和状态推送里。
     *
     * 与 [resolveLogin] 的区别：这个只看"能不能"，不产出密钥材料 —— 界面角标、门控、日志用它。
     */
    fun isLegacyReady(): Boolean {
        // ★★★ 3.16.x（2026-10-15 定案）：与 CredentialManager 的判据**同源** ——
        //   explicitlyLegacy() 按手表端三条件分流（authBluetoothProtocol==1 &&
        //   authBluetoothProtocolState==1 && dk非空 ⇒ 新钥匙；任一不中 ⇒ 老钥匙）。
        //   界面角标/门控与实际握手走的路由由此永远一致，不会再出现"显示就绪却走了另一条"。
        if (!CredentialManager.explicitlyLegacy()) return false
        val mode = CredentialManager.get(CredentialManager.BLE_PROTO_MODE).trim()
        val user = CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
        // ★ 3.14.110：扫码下发的 identifier(superId) 也算 uid11 的一个来源，纳入判据。
        val watchId = CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID).trim()
        // ★ 2026-10-07：手机号（shared_bt_phone）= uid11 首选来源，纳入缓存键以免改后不刷新。
        // ★ 3.14.162：并入号码候选 —— BLE_WATCH_PHONE 为空时它是唯一可用来源，必须进缓存键。
        // ★★★ 2026-10-11（用户实测铁证）：uid11 判据**必须与 [resolveLogin] 同口径** ——
        //   原来只认 watchPhone()（= BLE_WATCH_PHONE → 号码候选），**不含登录账号**。
        //   而"清除数据后主账户登录"根本挖不到车主号：车主本人看自己的车，车辆列表**不带**
        //   `empowerMobile`（该字段语义是"这车被授权给了谁"）⇒ BLE_WATCH_PHONE 恒空
        //   ⇒ 这里恒判"未就绪" ⇒ 界面恒显示「蓝牙钥匙缺失」；
        //   可 resolveLogin() 有账号兜底、照样能控车 ⇒ "能控车却显示缺失"。
        //   兜底到 BYD_USERNAME 后：主账户 uid11=账号手机号=车主号（正确）；授权账户本来就
        //   挖得到 empowerMobile（走不到兜底），行为不变。两处口径就此统一。
        val phone = watchPhone().ifEmpty { user }
        val cands = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE_CANDS, "").trim()
        val pass = CredentialManager.get(CredentialManager.BYD_PASSWORD).trim()
        val bt = CredentialManager.get(CredentialManager.BLE_WATCH_PWD).trim()
        val key = mode + "|" + user + "|" + phone + "|" + cands + "|" + watchId + "|" + pass + "|" + bt
        if (key == readyKey) return readyVal
        // ★ 3.14.84：有真实蓝钥匙密码（BLE_WATCH_PWD）时，不再强制要求登录密码。
        val hasRealPwd = (hexToBytesSafe(bt)?.size ?: 0) >= 14
        // ★ 3.14.110：uid11 有（手机号 或 扫码 superId）即可；pwd 有真实蓝牙密码 或 登录密码 即可。
        val ok = pickUid11(phone, watchId).isNotEmpty() && (hasRealPwd || pass.isNotEmpty())
        readyKey = key
        readyVal = ok
        return ok
    }

    /** 从本机凭据里取 (uid11, pwd14)；拿不到返回 null。
     *
     *  ★ 3.14.84：pwd 来源**优先级**对齐官方（BydDk 老钥匙口径 authProtocol=0：
     *    「Pwd 帧用 shared_bt_password，无需网络」）：
     *      1) 云端/扫码拿到的 `blueToothPassword`（CredentialManager.BLE_WATCH_PWD，14B hex）
     *         —— 车机真正认的「蓝牙钥匙密码」，官方叫 shared_bt_password；
     *      2) 兜底才用 md5(登录密码)[0:14]（官方 accountPwdMd5 口径）。
     */
    fun resolveLogin(context: Context): Pair<String, ByteArray>? {
        // ★★★ 3.14.110：uid11 取值链对齐官方 pickUid11 —— **手机号优先，其次扫码下发的 superId**。
        //   扫码就把 identifier(superId) 落进 BLE_WATCH_USER_ID ⇒「只扫码、没手填账号」也能跑老钥匙，
        //   蓝牙解锁不再依赖登录账号（云端控车才需要登录，两条完全独立）。
        // ★★★ 2026-10-07：手机号来源优先级 = 扫码下发的 shared_bt_phone > 登录用户名。
        //   本车离线实证（解官方 golden btsnoop + vc 闭环 + :probe checkIkeyValid 命中）：
        //   车机认的 uid=某用户手机号，而 identifier(superId) 前 11 位 ≠ 该手机号
        //   ⇒ 认证 code=40。shared_bt_phone 才是官方 pickUid11 里那个「phone」。
        // ★ 3.14.162：改用 watchPhone() —— 手机号 → 号码候选 → 账号手机号，三级兜底。
        val phone = watchPhone().ifEmpty { CredentialManager.get(CredentialManager.BYD_USERNAME).trim() }
        // ★★★ 3.15.11（合并自测试版线）：superId 兜底**降级** —— 只在「手机号 + 号码候选 + 账号」
        //   全空时才用，且单独标注（本车实测该路 code=40，车机只认手机号）。
        //   有手机号就绝不退化，避免白试一轮、也避免把真因（手机号缺失）埋掉。
        val uid = if (phone.length >= 11) {
            phone.substring(0, 11)
        } else {
            val sid = CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID).trim()
            if (sid.length >= 11) {
                com.qinl.car.pub.AppLog.add(
                    "蓝牙 uid 退化：无手机号来源，暂用 superId 切片 ${sid.substring(0, 11)}（本车实测预期 code=40）")
                sid.substring(0, 11)
            } else ""
        }
        if (uid.isEmpty()) return null
        val pwd = resolvePwd14() ?: return null
        return uid to pwd
    }


    private fun resolvePwd14(): ByteArray? {
        val bt = CredentialManager.get(CredentialManager.BLE_WATCH_PWD).trim()
        // ★ 3.14.86：云端下发的 blueToothPassword 形态未定 —— hex 优先，base64 兜一次。
        //   两种都不是才退 md5(登录密码)。
        hexToBytesSafe(bt)?.takeIf { it.size >= 14 }?.let { return it.copyOfRange(0, 14) }
        runCatching { android.util.Base64.decode(bt, android.util.Base64.DEFAULT) }
            .getOrNull()?.takeIf { it.size >= 14 }?.let { return it.copyOfRange(0, 14) }
        val pass = CredentialManager.get(CredentialManager.BYD_PASSWORD).trim()
        if (pass.isEmpty()) return null
        return pwd14Of(pass)
    }

    /** hex 字符串 → 字节；非 hex / 奇数长度返回 null。 */
    fun hexToBytesSafe(s: String): ByteArray? {
        val t = s.replace(" ", "").replace("\n", "").trim()
        if (t.isEmpty() || t.length % 2 != 0) return null
        val out = ByteArray(t.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(t[i * 2], 16)
            val lo = Character.digit(t[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
