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
 *   · uid11 = 手机号前 11 位，**或**扫码下发的 identifier(superId) 前 11 位（官方 pickUid11 口径）；
 *   · pwd14 = 扫码/云端下发的 shared_bt_password（BLE_WATCH_PWD），兜底才是 md5(登录密码)。
 * ⇒ **扫码一条道就跑通**，不需要登录账号。登录只服务云端控车；两条链路完全独立。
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

    /** 当前 uid11 的实际来源标记（诊断落盘用，让日志一眼看出「用手机号」还是「用扫码 superId」）。 */
    fun uid11Source(): String {
        val phone = CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
        val superId = CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID).trim()
        return when {
            phone.length >= 11 -> "账号手机号前 11 位（BYD_USERNAME）"
            superId.length >= 11 -> "扫码 identifier/superId 前 11 位（BLE_WATCH_USER_ID，${superId.length} 位）✅ 扫码即用"
            else -> "无（既没手填账号，也没扫码下发 identifier）"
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
        val pass = CredentialManager.get(CredentialManager.BYD_PASSWORD).trim()
        val bt = CredentialManager.get(CredentialManager.BLE_WATCH_PWD).trim()
        val key = mode + "|" + user + "|" + watchId + "|" + pass + "|" + bt
        if (key == readyKey) return readyVal
        // ★ 3.14.84：有真实蓝钥匙密码（BLE_WATCH_PWD）时，不再强制要求登录密码。
        val hasRealPwd = (hexToBytesSafe(bt)?.size ?: 0) >= 14
        // ★ 3.14.110：uid11 有（手机号 或 扫码 superId）即可；pwd 有真实蓝牙密码 或 登录密码 即可。
        val ok = pickUid11(user, watchId).isNotEmpty() && (hasRealPwd || pass.isNotEmpty())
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
        val uid = pickUid11(
            CredentialManager.get(CredentialManager.BYD_USERNAME).trim(),
            CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID).trim()
        )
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
