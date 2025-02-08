package com.qinl.car.pub.bluetooth

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * ★★★ 3.14.5：官方手表端 BLE3 认证/车控帧 —— 纯软件实现（用户拍板：照官方搬）。
 *
 * 依据：《watchkit 实现说明（PROTOCOL_EXPORT_登录与钥匙绑定.md）§2.6》，该算法
 * 已在 watchkit 工程与官方 native oracle 做过 7/7 向量比对（auth/ctrl 全过）。
 *
 * 完整链路（与我们旧的白盒 so 路径**彻底分道**）：
 *
 *   握手（车机已实证受理，沿用现有 wake+AppRnd 帧格式）：
 *     wake   : 5a a5 d5 00 00 f5 fa                       （7B，无载荷无 CRC）
 *     appRnd : 5a a5 d6 ‖ appRandom8 ‖ keyNo ‖ ff×5 ‖ crc8 ‖ f5 fa  （20B）
 *     车机回 : a5 5a 2a d6 ‖ p0(=keyState,须01) ‖ carRandom8 ‖ p10(=crc ok,须01) ‖ … ‖ crc ‖ f5 fa
 *
 *   认证帧 / 车控帧（本文件核心，20B、无 CRC）：
 *     SK ‖ CK   = SHA256( hex解析(dk) ‖ carRandom8 ‖ appRandom8 )   SK=[0:16]  CK=[16:32]
 *     DATA      = auth: d8 ‖ ff×11        |   ctrl: e5 ‖ cmd ‖ counter(BE16) ‖ ff×8   （12B）
 *     明文(16B) = DATA ‖ CMAC(CK, DATA)[0:4]
 *     密文(16B) = AES-128 加密（CBC 语义，单块等价：AES-ECB(明文 XOR IV)，IV = carRandom8 ‖ appRandom8）
 *     帧(20B)   = 5b b5 ‖ 密文 ‖ f5 fa
 *
 *   结果帧判据（同为 watchkit 口径）：
 *     0x2b(d8) 认证结果：payload[1] == 1 ⇒ 认证成功（payload[0] 是失败原因码，60=拒）
 *     0x24 xx  车控结果：payload[2] == 1 ⇒ 执行成功（payload[1] 回显指令）
 *       —— ⚠ 0x3d 只是车端主动推车况，**不是执行确认**；旧代码等 3d00 等到超时是判据错误。
 *
 * 车控指令码（watchkit §2.7，前两条真机标定 result=1）：
 *     0x05 车门解锁 / 0x07 车门锁车 / 0x1a 开后备箱 / 0x18 关后备箱
 */
object WatchBleCrypto {

    // ───────────────────────── 基础工具 ─────────────────────────

    private fun hexToBytes(s: String): ByteArray {
        val t = s.trim()
        val n = t.length / 2
        val out = ByteArray(n)
        for (i in 0 until n) {
            out[i] = ((Character.digit(t[2 * i], 16) shl 4) + Character.digit(t[2 * i + 1], 16)).toByte()
        }
        return out
    }

    fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    /** CRC-8，多项式 0x07（watchkit §3：KeyAuthCodec.ets）。仅握手帧需要。 */
    fun crc8(data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        var crc = 0x00
        for (i in off until off + len) {
            crc = crc xor ((data[i].toInt() and 0xff))
            repeat(8) {
                crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xff else (crc shl 1) and 0xff
            }
        }
        return crc and 0xff
    }

    // ───────────────────────── 会话密钥派生 ─────────────────────────

    /** SK ‖ CK = SHA256(dk_bytes ‖ carRandom8 ‖ appRandom8)；SK=[0:16] CBC 密钥，CK=[16:32] CMAC 密钥。 */
    fun deriveKeys(dkHex: String, carRandom8: ByteArray, appRandom8: ByteArray): Pair<ByteArray, ByteArray> {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(hexToBytes(dkHex))
        md.update(carRandom8)
        md.update(appRandom8)
        val h = md.digest()
        return h.copyOfRange(0, 16) to h.copyOfRange(16, 32)
    }

    private fun aesEcbEncryptBlock(key: ByteArray, block: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(block)
    }

    private fun xor16(a: ByteArray, b: ByteArray): ByteArray {
        val o = ByteArray(16)
        for (i in 0 until 16) o[i] = (a[i].toInt() xor b[i].toInt()).toByte()
        return o
    }

    private fun shiftLeftOne(src: ByteArray): ByteArray {
        val o = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val v = src[i].toInt() and 0xff
            o[i] = ((v shl 1) or carry).toByte()
            carry = (v ushr 7) and 0x01
        }
        return o
    }

    /** 标准 AES-CMAC（SP 800-38B），取前 4 字节。msg 长度 ≤ 16。 */
    fun aesCmac4(ck: ByteArray, msg: ByteArray): ByteArray {
        require(ck.size == 16) { "CK 必须 16 字节" }
        require(msg.size <= 16) { "本实现只处理单块（msg≤16B），实际=${msg.size}" }
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ck, "AES"))
        val l = c.doFinal(ByteArray(16))
        var k1 = shiftLeftOne(l)
        if ((l[0].toInt() and 0x80) != 0) k1[15] = (k1[15].toInt() xor 0x87).toByte()
        val k2 = run {
            val x = shiftLeftOne(k1)
            if ((k1[0].toInt() and 0x80) != 0) x[15] = (x[15].toInt() xor 0x87).toByte()
            x
        }
        val mLast = if (msg.size == 16) {
            xor16(msg, k1)
        } else {
            val pad = ByteArray(16)
            System.arraycopy(msg, 0, pad, 0, msg.size)
            pad[msg.size] = 0x80.toByte()
            xor16(pad, k2)
        }
        val full = aesEcbEncryptBlock(ck, mLast)
        return full.copyOfRange(0, 4)
    }

    // ───────────────────────── 帧构造 ─────────────────────────

    private fun build5bb5(dkHex: String, carRandom8: ByteArray, appRandom8: ByteArray, data12: ByteArray): ByteArray {
        require(carRandom8.size == 8 && appRandom8.size == 8) { "随机数必须各 8 字节" }
        require(data12.size == 12) { "DATA 必须 12 字节" }
        val (sk, ck) = deriveKeys(dkHex, carRandom8, appRandom8)
        val plain = ByteArray(16)
        System.arraycopy(data12, 0, plain, 0, 12)
        System.arraycopy(aesCmac4(ck, data12), 0, plain, 12, 4)
        // CBC 单块等价：ECB(明文 XOR IV)，IV = carRandom8 ‖ appRandom8
        val iv = ByteArray(16)
        System.arraycopy(carRandom8, 0, iv, 0, 8)
        System.arraycopy(appRandom8, 0, iv, 8, 8)
        val cipherBlock = aesEcbEncryptBlock(sk, xor16(plain, iv))
        val frame = ByteArray(20)
        frame[0] = 0x5b.toByte(); frame[1] = 0xb5.toByte()
        System.arraycopy(cipherBlock, 0, frame, 2, 16)
        frame[18] = 0xf5.toByte(); frame[19] = 0xfa.toByte()
        return frame
    }

    /** 认证帧：DATA = d8 ‖ ff×11。 */
    fun buildAuthFrame(dkHex: String, carRandom8: ByteArray, appRandom8: ByteArray): ByteArray {
        val data = ByteArray(12)
        data[0] = 0xd8.toByte()
        for (i in 1 until 12) data[i] = 0xff.toByte()
        return build5bb5(dkHex, carRandom8, appRandom8, data)
    }

    /**
     * ★★★ 3.26.08：**通用密封帧** —— 任意 12 字节 DATA 用本会话密钥封成 20B `5b b5 … f5 fa`。
     *
     * 官方 `tj1.i0(dk, carRnd8, appRnd8, data12)` 与本对象 [build5bb5] **逐字节同算法**：
     *   SK‖CK = SHA256(dk ‖ carRnd8 ‖ appRnd8)；明文 = DATA12 ‖ CMAC(CK,DATA12)[0:4]；
     *   密文 = AES-128-CBC(单块, IV = carRnd8‖appRnd8)；帧 = 5b b5 ‖ 密文 ‖ f5 fa。
     * 服务端（车机）用同一组密钥解 — 所以只要会话随机数是**本连接**换来的，车机就解得开。
     *
     * 用途：官方 `mp.d(byte[])` 就是拿它封**状态帧订阅/退订** ——
     *   DATA = `d2 <on:1|off:0> <interval> <frameType> 00` + ff×7（见 `mp.O()` / `mp.P()` / `yo`）。
     *
     * @param data12 必须正好 12 字节（不足请自行以 ff 补齐，与官方 `d()` 的补法一致）
     */
    fun buildDataFrame(dkHex: String, carRandom8: ByteArray, appRandom8: ByteArray, data12: ByteArray): ByteArray {
        require(data12.size == 12) { "DATA 必须 12 字节，实际=${data12.size}" }
        return build5bb5(dkHex, carRandom8, appRandom8, data12)
    }

    /** 车控帧：DATA = e5 ‖ cmd ‖ counter(BE16) ‖ payload8（默认 ff×8）。 */
    fun buildCtrlFrame(
        dkHex: String, carRandom8: ByteArray, appRandom8: ByteArray,
        cmd: Int, counter: Int, payload8: ByteArray? = null
    ): ByteArray {
        val data = ByteArray(12)
        data[0] = 0xe5.toByte()
        data[1] = (cmd and 0xff).toByte()
        data[2] = ((counter ushr 8) and 0xff).toByte()
        data[3] = (counter and 0xff).toByte()
        if (payload8 != null && payload8.size >= 8) {
            System.arraycopy(payload8, 0, data, 4, 8)
        } else {
            for (i in 4 until 12) data[i] = 0xff.toByte()
        }
        return build5bb5(dkHex, carRandom8, appRandom8, data)
    }

    /** 自检向量（装好第一件事就是验证本文件算法自身）：返回 null = 通过。 */
    fun selfTest(): String? {
        return try {
            val dk = "0123456789ABCDEF0123456789ABCDEF"
            val car = ByteArray(8) { it.toByte() }
            val app = ByteArray(8) { (0x10 + it).toByte() }
            val a = buildAuthFrame(dk, car, app)
            if (a.size != 20 || a[0] != 0x5b.toByte() || a[1] != 0xb5.toByte() ||
                a[18] != 0xf5.toByte() || a[19] != 0xfa.toByte()
            ) return "认证帧格式异常"
            val b = buildCtrlFrame(dk, car, app, 0x05, 1)
            if (b.size != 20) return "车控帧长度异常"
            // ★ 3.26.08：密封通道自检（DATA 12B 任意内容）
            val d = buildDataFrame(dk, car, app, ByteArray(12) { 0xFF.toByte() })
            if (d.size != 20 || d[0] != 0x5B.toByte() || d[19] != 0xFA.toByte()) return "密封帧格式异常"
            // 同会话重算必须逐字节一致（确定性）
            val a2 = buildAuthFrame(dk, car, app)
            if (!a.contentEquals(a2)) return "认证帧不确定"
            null
        } catch (t: Throwable) {
            "自检异常: ${t.javaClass.simpleName}: ${t.message}"
        }
    }
}
