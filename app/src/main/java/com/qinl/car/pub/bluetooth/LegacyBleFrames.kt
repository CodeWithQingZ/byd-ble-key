package com.qinl.car.pub.bluetooth

import android.content.Context
import com.qinl.car.pub.CredentialManager
import java.security.MessageDigest

/**
 * ★★★ 3.14.79：**老钥匙（legacy / CRC）协议帧 —— 纯软件，零密钥、零扫码**。
 *
 * 为什么开这条路（把前面的结论钉死，别再绕回去）：
 *   · 官方 BydAutoKey 3.45.7 的 BLE 控车帧有 4 条优先路，其中第 3 条是
 *     `ctrlProtocol==1 && crcReady()` → `BydKeyFrame.ctrlFrameCrc(cmd, seq, uid11, pwd14)`；
 *   · `crcReady()` = `uid11.length>=11 && pwd14.length>=14` —— **只要手机号 + 密码**，
 *     `uid11 = 手机号前 11 位`、`pwd14 = md5(密码)[0:14]`（见 BydBle.applyCloudAccount）；
 *   · 官方那次「账号登录就能蓝牙控车」的抓包（BleGoldenTranscript SES_A，btsnoop 实证）
 *     走的就是**老钥匙握手**：版本帧 → KA 帧 → UserId 帧 → Pwd 帧 → 认证 0x21E2=01。
 *   · 本文件的帧算法与官方 so **字节级一致**，用自检向量逐一校验（见 [selfTest]；
 *     下面三组入参均为**虚构示例值**，与任何真实账号、任何真实车辆的钥匙数据无关）：
 *       userIdFrame("00000000000")                       = 5BB5E13030303030303030303030FFFFFF14F5FA
 *       pwdFrame(488A24B5704FD15C77E734B13B90)           = 5BB5E2488A24B5704FD15C77E734B13B902DF5FA
 *       ctrlFrameCrc(5,1,"00000000000", 同 pwd14)        = 5BB5E5050001FFFFFFFFFFFFFF39E91B118AF5FA
 *
 * 全程不依赖 dk、不依赖白盒 so 的密钥 —— 只要 (uid11, pwd14) 两个静态值在手就能跑。
 *   · uid11 = **车机认的车主手机号**前 11 位（官方 pickUid11 口径；授权账户靠登录直连挖
 *     `empowerMobile` 得到），退化才是 identifier(superId) 前 11 位
 *     —— 本车实测此路 code=40，**只在手机号全缺时**才用；
 *   · pwd14 = 云端 `blueToothPassword`（BLE_WATCH_PWD，**设备级、同车同一把**），兜底才是 md5(登录密码)。
 * ⇒ **登录一条道就跑通**（3.15.13 起：账号登录 → 挖车主手机号 + 取蓝牙密码 → legacy 直控）。
 *   实机铁证（2026-10-09 交接文档）：飞行模式（纯蓝牙、无网络）解锁 **571ms** 成功
 *   ⇒ 控车与云端彻底解耦；车主账号与授权账号都能连。
 */
object LegacyBleFrames {

    /** 版本协商帧。抓包 SES_A/B/C 三场**完全一致**，且车端都回过 0x22 受理 → 直接当协议常量用。 */
    val VERSION_FRAME: ByteArray = hex("5AA5D1017351FF4AEC29CDBAABF2FBE346E0F5FA")

    /** KA 帧（`createKaFrame(0,0,0)` 的产物）。同样三场一致、车端回过 0x20。 */
    val KA_FRAME: ByteArray = hex("5AA5D03BFB077332AFFE273C54EC4AFFFFDBF5FA")

    // ── 车机下行帧的命令码（去掉 A5 5A 头 + F5 FA 尾之后的 payload）──
    const val RSP_VERSION = 0x22          // A5 5A 22 xx …
    const val RSP_KA = 0x20               // A5 5A 20 xx …
    const val RSP_AUTH1 = 0x21            // A5 5A 21 E2 <code> …  code==1 认证通过
    const val RSP_AUTH2 = 0x2B            // A5 5A 2B D8 <flag> …  flag==1 通过 / 0x60 拒绝
    const val RSP_CTRL = 0x24             // A5 5A 24 E5 xx xx <code> …  code==1 执行成功

    fun hex(s: String): ByteArray {
        val t = s.replace(" ", "").replace("\n", "").trim()
        require(t.length % 2 == 0) { "hex 长度必须是偶数" }
        return ByteArray(t.length / 2) { ((Character.digit(t[it * 2], 16) shl 4) or Character.digit(t[it * 2 + 1], 16)).toByte() }
    }

    fun hexOf(b: ByteArray): String = b.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    /** CRC-8/ATM：poly=0x07，init=0x00（与官方 so 一致；`crc8({5A,A1,D6},2)==0xD6` 自检过）。 */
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

    fun md5(b: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(b)

    /**
     * ★ 老钥匙 UserId 帧（官方 `BydKeyFrame.userIdFrame`）：`5B B5 E1 ‖ uid11(11B) ‖ FF FF FF ‖ crc8 ‖ F5 FA`
     *   与官方 so 的 `createUserIdFrame(String)` 字节级一致（官方自检向量已比对）。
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

    /** 取车机下行帧的 payload（去 A5 5A 头、去 F5 FA 尾）；不是合法帧返回 null。 */
    fun payload(frame: ByteArray?): ByteArray? {
        if (frame == null || frame.size < 6) return null
        if (frame[0] != 0xA5.toByte() || frame[1] != 0x5A.toByte()) return null
        val end = if (frame[frame.size - 2] == 0xF5.toByte() && frame[frame.size - 1] == 0xFA.toByte()) frame.size - 2 else frame.size
        if (end <= 2) return null
        return frame.copyOfRange(2, end)
    }

    /**
     * ★★★ 3.14.110：uid11 = 官方 `pickUid11(phone, superId)` 的口径 —— **手机号优先，其次 superId**。
     *
     *   `BydBle.pickUid11`（参考实现 BydBle）：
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

    /** 兼容旧调用：只给手机号时的 uid11（等价 [pickUid11] 的 phone 分支）。 */
    fun uid11Of(phone: String): String = pickUid11(phone, "")

    /**
     * ★★★ 3.14.162：老钥匙手机号（uid11 首选来源）的**多源取值链**。
     *
     *   背景（2026-10-07 真机复盘）：uid11 原先只认 [CredentialManager.BLE_WATCH_PHONE] 一个键，
     *   该键一旦为空（云端某次没给 `shared_bt_phone`、或换机/清数据后没再扫到），
     *   就会**静默退化**成 superId 前 11 位 ⇒ 车机 code=40（离线解官方 golden 抓包实证）。
     *   而扫码时**正则抓到的号码候选**（[CredentialManager.BLE_WATCH_PHONE_CANDS]）里明明有正确号
     *   （实机：13800138000，:probe 命中过、主链路 code=1 过）。
     *   ⇒ 这里把「号码候选首选」接进主链路兜底，不让单键为空就废掉整条链路。
     */
    /**
     * ★★★ 3.14.167：**规范 11 位手机号形态**（1 开头、全数字、恰 11 位）—— uid 候选的第一道闸门。
     *   为什么要闸：候选/直取值只要不是"规规矩矩的手机号"，拿去当 uid11 必然被车机 code=40
     *   （实测：18 位 superId `100000000000000001` 前 11 位 = `13800138000` ⇒ 必拒）。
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

    /** 当前 uid11 的实际来源标记（诊断落盘用，让日志一眼看出「用手机号」还是「用扫码 superId」）。 */
    fun uid11Source(): String {
        val phone = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE).trim()
        val cands = watchPhoneCands()
        val user = CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
        val superId = CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID).trim()
        // ★ 3.14.167：与 [uidCandidates] 同口径（okPhone11），保证日志写的"实际来源"就是真用的那一个。
        return when {
            // ★★★ 3.15.13（交接文档 §6.1）：原来这里写「来源：扫码 shared_bt_phone」是**误导** ——
            //   该键的值现在主要由**登录直连挖号**（`empowerMobile`）写入，根本不经扫码。
            //   标签如实改成"车机认的车主手机号"，并列出三种可能来源（挖号 / 已存值 / 历史扫码头）。
            okPhone11(phone) -> "车机认的车主手机号（BLE_WATCH_PHONE：登录直连挖号 / 已存值 / 历史扫码头）✅ 官方 pickUid11 首选"
            cands.isNotEmpty() -> "⚠ BLE_WATCH_PHONE 为空/形态不符 → 用「号码候选」首个（BLE_WATCH_PHONE_CANDS，共 ${cands.size} 个）"
            okPhone11(user) -> "账号手机号（BYD_USERNAME）"
            superId.length >= 11 -> "⚠ 退化：identifier/superId 前 11 位（BLE_WATCH_USER_ID，${superId.length} 位）—— 手机号缺失，本车实测此路 code=40"
            else -> "无（既没手机号，也没 identifier）"
        }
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
        // ★★★ 3.14.91：与 CredentialManager.wantsDk() **共用同一判据** ——
        //   车端 authBluetoothProtocol 非 0（DK 车）时，老钥匙一律判为"不可用"，
        //   避免界面角标/门控与实际握手走的协议族再次对不上（3.14.79 起的老毛病）。
        // ★★★ 3.14.129：判据收紧为 `explicitlyLegacy()` —— 与真正的 legacy **入口**对齐：
        //   协议未知时 legacy 入口已关闭（改走 DK），故此处也必须判"不可用"；
        //   否则界面角标显示"老钥匙就绪"，用户以为可用、实际却走了 DK 路径。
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
        //   车机认的 uid=13800138000（手机号），而 identifier(superId)=100000000000000001
        //   前 11 位=13800138000 ≠ 该手机号 ⇒ 认证 code=40。shared_bt_phone 才是官方
        //   pickUid11 里那个「phone」。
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

    /** 当前实际使用的 pwd14 来源标记（诊断落盘用）。 */
    fun pwdSource(): String {
        val bt = CredentialManager.get(CredentialManager.BLE_WATCH_PWD).trim()
        return if ((hexToBytesSafe(bt)?.size ?: 0) >= 14)
            "shared_bt_password（BLE_WATCH_PWD，扫码/云端下发，${bt.length} hex）✅ 官方首选"
        else
            "md5(登录密码)[0:14] ⚠ 官方兜底（本机没扫过码、拿不到 shared_bt_password，也没别的路径 ⇒ 车机大概率不认）"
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

    /**
     * 自检：拿官方 so 自带的那组向量逐一比对。返回 null = 通过，否则返回失败项。
     * 每次控车前打一行日志 —— 算法一旦被改坏，日志第一行就能看出来。
     */
    fun selfTest(): String? {
        val bad = ArrayList<String>()
        if (crc8(byteArrayOf(0x5A, 0xA5.toByte(), 0xD6.toByte())) != 0xD6) bad.add("crc8")
        if (crc32("123456789".toByteArray(Charsets.UTF_8)) != 0xCBF43926L) bad.add("crc32")
        val pwd14 = hex("488A24B5704FD15C77E734B13B90")
        if (hexOf(userIdFrame("00000000000")) != "5BB5E13030303030303030303030FFFFFF14F5FA") bad.add("userIdFrame")
        if (hexOf(pwdFrame(pwd14)) != "5BB5E2488A24B5704FD15C77E734B13B902DF5FA") bad.add("pwdFrame")
        if (hexOf(ctrlFrameCrc(5, 1, "00000000000", pwd14)) != "5BB5E5050001FFFFFFFFFFFFFF39E91B118AF5FA") bad.add("ctrlFrameCrc")
        if (crc8(VERSION_FRAME, 17) != 0xE0) bad.add("versionFrame.crc8")
        if (crc8(KA_FRAME, 17) != 0xDB) bad.add("kaFrame.crc8")
        return if (bad.isEmpty()) null else "失败：" + bad.joinToString(",")
    }
}
