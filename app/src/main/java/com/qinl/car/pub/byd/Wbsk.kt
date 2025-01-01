package com.qinl.car.pub.byd

/**
 * WBSK 白盒 AES-256 信封 —— 从服务器 `pybyd_china/_crypto/wbsk.py` **1:1 移植**。
 *
 * 这是中国区链路**唯一**用到的信封（`client.py:136` 明确：`WbskCodec if is_china_region else BangcleCodec`）。
 * 也就是说 Bangcle 那 445 行 + 827KB 表**完全不用搬**。
 *
 * 算法本身没有标准实现，全是查表 + XOR，所以**必须逐字节照抄**，不能"看着差不多"。
 * 正确性由 `BydCryptoSelftest` 对着 PC 上原版 Python 生成的 `vectors.json` 验证。
 *
 * 信封结构（两层）：
 *   明文 → 内层 wbc 加密 → base64 → 拼上内层 IV → 外层 wbc 加密 → base64
 */
internal object WbskTables {
    private fun u32(b64: String): IntArray {
        val raw = BydCrypto.b64Decode(b64)
        require(raw.size == 1024) { "u32 table must be 1024 bytes, got ${raw.size}" }
        val out = IntArray(256)
        for (i in 0 until 256) {
            out[i] = (raw[i * 4].toInt() and 0xFF) or
                    ((raw[i * 4 + 1].toInt() and 0xFF) shl 8) or
                    ((raw[i * 4 + 2].toInt() and 0xFF) shl 16) or
                    ((raw[i * 4 + 3].toInt() and 0xFF) shl 24)
        }
        return out
    }

    private fun bytes(b64: String): ByteArray {
        val raw = BydCrypto.b64Decode(b64)
        require(raw.size == 256) { "byte table must be 256 bytes, got ${raw.size}" }
        return raw
    }

    val encInitXor: ByteArray by lazy { bytes(WbskTablesData.ENC_INIT_XOR) }
    val encRoundXor: ByteArray by lazy { bytes(WbskTablesData.ENC_ROUND_XOR) }
    val encSbox: ByteArray by lazy { bytes(WbskTablesData.ENC_SBOX) }
    val encFinalXor: ByteArray by lazy { bytes(WbskTablesData.ENC_FINAL_XOR) }
    val encTe0: IntArray by lazy { u32(WbskTablesData.ENC_TE0) }
    val encTe1: IntArray by lazy { u32(WbskTablesData.ENC_TE1) }
    val encTe2: IntArray by lazy { u32(WbskTablesData.ENC_TE2) }
    val encTe3: IntArray by lazy { u32(WbskTablesData.ENC_TE3) }

    val decInitXor: ByteArray by lazy { bytes(WbskTablesData.DEC_INIT_XOR) }
    val decRoundXor: ByteArray by lazy { bytes(WbskTablesData.DEC_ROUND_XOR) }
    val decInvSbox: ByteArray by lazy { bytes(WbskTablesData.DEC_INV_SBOX) }
    val decFinalXor: ByteArray by lazy { bytes(WbskTablesData.DEC_FINAL_XOR) }
    val decTd0: IntArray by lazy { u32(WbskTablesData.DEC_TD0) }
    val decTd1: IntArray by lazy { u32(WbskTablesData.DEC_TD1) }
    val decTd2: IntArray by lazy { u32(WbskTablesData.DEC_TD2) }
    val decTd3: IntArray by lazy { u32(WbskTablesData.DEC_TD3) }
}

internal class ParsedWbcKey(
    val keyData: ByteArray,
    val keySizeBits: Int,
    val numRounds: Int,
    val isDecrypt: Int,
    val blockSize: Int,
    val mode: Int,
)

internal object Wbsk {

    private val ZERO256 = ByteArray(256)

    /** wbsk.py:116 —— 白盒里的"半字节 XOR"，注意高半字节取 `& 0xF0`、低半字节取 `>> 4`。 */
    fun protXor(table: ByteArray, a: Int, b: Int): Int {
        val hi = table[((a shr 4) shl 4) xor (b shr 4)].toInt() and 0xF0
        val lo = (table[((a and 0xF) shl 4) xor (b and 0xF)].toInt() and 0xFF) shr 4
        return hi or lo
    }

    /** wbsk.py:122。 */
    fun parseWbcKey(hexStr: String): ParsedWbcKey {
        val raw = BydCrypto.fromHex(hexStr)
        require(raw.size >= 5) { "WBC key blob too short: ${raw.size} bytes" }
        val mode = (raw[0].toInt() and 0xFF) xor (raw[3].toInt() and 0xFF)
        val keyData = ByteArray(raw.size - 4)
        for (i in 4 until raw.size) {
            keyData[i - 4] = ((raw[i].toInt() and 0xFF) xor (raw[i % 3].toInt() and 0xFF)).toByte()
        }
        val bits = when (mode) {
            0x00, 0x01 -> 0x80
            0x02, 0x03 -> 0xC0
            0x04, 0x05 -> 0x80
            0x06, 0x07 -> 0x40
            0x08, 0x09 -> 0xC0
            0x0A, 0x0B -> 0x80
            0x0C, 0x0D -> 0x80
            0x0E, 0x0F -> 0xC0
            0x10, 0x11 -> 0x100
            0x12, 0x13 -> 0x40
            0x14, 0x15 -> 0xC0
            0x16, 0x17 -> 0x80
            else -> throw IllegalArgumentException("Unknown WBC mode: 0x${mode.toString(16)}")
        }
        val rounds = (bits shr 5) + 6
        val blockSize = if (mode == 6 || mode == 7 || mode == 0x12 || mode == 0x13) 8 else 16
        return ParsedWbcKey(keyData, bits, rounds, mode and 1, blockSize, mode)
    }

    /** wbsk.py:173。 */
    fun encryptBlock(inp: ByteArray, keyData: ByteArray, numRounds: Int): ByteArray {
        val t = WbskTables
        val state = ByteArray(16)
        val temp1 = ByteArray(16)
        val temp2 = ByteArray(16)
        for (i in 0 until 16) {
            state[i] = protXor(t.encInitXor, inp[i].toInt() and 0xFF, keyData[i].toInt() and 0xFF).toByte()
        }

        val te1i = intArrayOf(5, 9, 13, 1)
        val te2i = intArrayOf(10, 14, 2, 6)
        val te3i = intArrayOf(15, 3, 7, 11)

        for (r in 1 until numRounds) {
            for (c in 0 until 4) {
                val v = t.encTe0[state[c * 4].toInt() and 0xFF]
                temp1[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp1[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp1[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp1[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (c in 0 until 4) {
                val v = t.encTe1[state[te1i[c]].toInt() and 0xFF]
                temp2[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp2[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp2[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp2[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (i in 0 until 16) {
                temp1[i] = protXor(t.encRoundXor, temp1[i].toInt() and 0xFF, temp2[i].toInt() and 0xFF).toByte()
            }
            for (c in 0 until 4) {
                val v = t.encTe2[state[te2i[c]].toInt() and 0xFF]
                temp2[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp2[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp2[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp2[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (i in 0 until 16) {
                temp1[i] = protXor(t.encRoundXor, temp1[i].toInt() and 0xFF, temp2[i].toInt() and 0xFF).toByte()
            }
            for (c in 0 until 4) {
                val v = t.encTe3[state[te3i[c]].toInt() and 0xFF]
                temp2[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp2[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp2[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp2[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (i in 0 until 16) {
                temp1[i] = protXor(t.encRoundXor, temp1[i].toInt() and 0xFF, temp2[i].toInt() and 0xFF).toByte()
            }
            val rkOff = r * 16
            for (i in 0 until 16) {
                state[i] = protXor(
                    t.encRoundXor,
                    temp1[i].toInt() and 0xFF,
                    keyData[rkOff + i].toInt() and 0xFF
                ).toByte()
            }
        }

        val sr = intArrayOf(0, 5, 10, 15, 4, 9, 14, 3, 8, 13, 2, 7, 12, 1, 6, 11)
        for (i in 0 until 16) {
            temp1[i] = t.encSbox[state[sr[i]].toInt() and 0xFF]
        }
        val output = ByteArray(16)
        val frkOff = numRounds * 16
        for (i in 0 until 16) {
            output[i] = protXor(
                t.encFinalXor,
                temp1[i].toInt() and 0xFF,
                keyData[frkOff + i].toInt() and 0xFF
            ).toByte()
        }
        return output
    }

    /** wbsk.py:228。 */
    fun decryptBlock(inp: ByteArray, keyData: ByteArray, numRounds: Int): ByteArray {
        val t = WbskTables
        val state = ByteArray(16)
        val temp1 = ByteArray(16)
        val temp2 = ByteArray(16)
        for (i in 0 until 16) {
            state[i] = protXor(t.decInitXor, inp[i].toInt() and 0xFF, keyData[i].toInt() and 0xFF).toByte()
        }

        val td1i = intArrayOf(13, 1, 5, 9)
        val td2i = intArrayOf(10, 14, 2, 6)
        val td3i = intArrayOf(7, 11, 15, 3)

        for (r in 1 until numRounds) {
            for (c in 0 until 4) {
                val v = t.decTd0[state[c * 4].toInt() and 0xFF]
                temp1[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp1[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp1[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp1[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (c in 0 until 4) {
                val v = t.decTd1[state[td1i[c]].toInt() and 0xFF]
                temp2[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp2[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp2[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp2[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (i in 0 until 16) {
                temp1[i] = protXor(t.decRoundXor, temp1[i].toInt() and 0xFF, temp2[i].toInt() and 0xFF).toByte()
            }
            for (c in 0 until 4) {
                val v = t.decTd2[state[td2i[c]].toInt() and 0xFF]
                temp2[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp2[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp2[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp2[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (i in 0 until 16) {
                temp1[i] = protXor(t.decRoundXor, temp1[i].toInt() and 0xFF, temp2[i].toInt() and 0xFF).toByte()
            }
            for (c in 0 until 4) {
                val v = t.decTd3[state[td3i[c]].toInt() and 0xFF]
                temp2[c * 4] = ((v ushr 24) and 0xFF).toByte()
                temp2[c * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
                temp2[c * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
                temp2[c * 4 + 3] = (v and 0xFF).toByte()
            }
            for (i in 0 until 16) {
                temp1[i] = protXor(t.decRoundXor, temp1[i].toInt() and 0xFF, temp2[i].toInt() and 0xFF).toByte()
            }
            val rkOff = r * 16
            for (i in 0 until 16) {
                state[i] = protXor(
                    t.decRoundXor,
                    temp1[i].toInt() and 0xFF,
                    keyData[rkOff + i].toInt() and 0xFF
                ).toByte()
            }
        }

        val invSr = intArrayOf(0, 13, 10, 7, 4, 1, 14, 11, 8, 5, 2, 15, 12, 9, 6, 3)
        for (i in 0 until 16) {
            temp1[i] = t.decInvSbox[state[invSr[i]].toInt() and 0xFF]
        }
        val output = ByteArray(16)
        val frkOff = numRounds * 16
        for (i in 0 until 16) {
            output[i] = protXor(
                t.decFinalXor,
                temp1[i].toInt() and 0xFF,
                keyData[frkOff + i].toInt() and 0xFF
            ).toByte()
        }
        return output
    }

    fun encryptCbc(plaintext: ByteArray, keyData: ByteArray, numRounds: Int, iv: ByteArray): ByteArray {
        val blockCount = plaintext.size / 16
        val output = ByteArray(plaintext.size)
        var prev = iv
        for (b in 0 until blockCount) {
            val block = ByteArray(16)
            for (i in 0 until 16) {
                block[i] = (plaintext[b * 16 + i].toInt() xor prev[i].toInt()).toByte()
            }
            val enc = encryptBlock(block, keyData, numRounds)
            System.arraycopy(enc, 0, output, b * 16, 16)
            prev = enc
        }
        return output
    }

    fun decryptCbc(ciphertext: ByteArray, keyData: ByteArray, numRounds: Int, iv: ByteArray): ByteArray {
        val blockCount = ciphertext.size / 16
        val output = ByteArray(ciphertext.size)
        var prev = iv
        for (b in 0 until blockCount) {
            val block = ciphertext.copyOfRange(b * 16, b * 16 + 16)
            val dec = decryptBlock(block, keyData, numRounds)
            for (i in 0 until 16) {
                output[b * 16 + i] = (dec[i].toInt() xor prev[i].toInt()).toByte()
            }
            prev = block
        }
        return output
    }

    // ── nibble 编解码 ─────────────────────────────────────────────────────

    fun nibbleEncode(buf: ByteArray): ByteArray {
        val enc = WbskTablesData.NIBBLE_ENCODE
        val out = ByteArray(buf.size)
        for (i in buf.indices) {
            val b = buf[i].toInt() and 0xFF
            out[i] = ((enc[b ushr 4] shl 4) or enc[b and 0xF]).toByte()
        }
        return out
    }

    fun nibbleDecode(buf: ByteArray): ByteArray {
        val dec = WbskTablesData.NIBBLE_DECODE
        val out = ByteArray(buf.size)
        for (i in buf.indices) {
            val b = buf[i].toInt() and 0xFF
            out[i] = ((dec[b ushr 4] shl 4) or dec[b and 0xF]).toByte()
        }
        return out
    }

    /** 注意：加密侧用 mystery 编码，解密侧用 nibble —— 原版就是不对称的，别"顺手改对"。 */
    fun wbcInputEncode(buf: ByteArray): ByteArray {
        val enc = WbskTablesData.MYSTERY_ENCODE
        val out = ByteArray(buf.size)
        for (i in buf.indices) {
            val b = buf[i].toInt() and 0xFF
            out[i] = ((enc[b ushr 4] shl 4) or enc[b and 0xF]).toByte()
        }
        return out
    }

    fun wbcOutputDecode(buf: ByteArray): ByteArray {
        val enc = WbskTablesData.NIBBLE_ENCODE
        val out = ByteArray(buf.size)
        for (i in buf.indices) {
            val b = buf[i].toInt() and 0xFF
            out[i] = ((enc[enc[b ushr 4]] shl 4) or enc[enc[b and 0xF]]).toByte()
        }
        return out
    }

    fun stripPkcs7(buf: ByteArray): ByteArray {
        if (buf.isEmpty()) return buf
        val padVal = buf[buf.size - 1].toInt() and 0xFF
        if (padVal < 1 || padVal > 16) return buf
        for (i in (buf.size - padVal) until buf.size) {
            if ((buf[i].toInt() and 0xFF) != padVal) return buf
        }
        return buf.copyOfRange(0, buf.size - padVal)
    }

    fun addPkcs7(buf: ByteArray, blockSize: Int = 16): ByteArray {
        val remainder = buf.size % blockSize
        val pad = if (remainder == 0) blockSize else blockSize - remainder
        val out = ByteArray(buf.size + pad)
        System.arraycopy(buf, 0, out, 0, buf.size)
        for (i in buf.size until out.size) out[i] = pad.toByte()
        return out
    }

    fun addWbcPkcs7(buf: ByteArray, blockSize: Int = 16): ByteArray {
        val enc = WbskTablesData.MYSTERY_ENCODE
        val remainder = buf.size % blockSize
        val padN = if (remainder == 0) blockSize else blockSize - remainder
        val padByte = ((enc[padN ushr 4] shl 4) or enc[padN and 0xF]).toByte()
        val out = ByteArray(buf.size + padN)
        System.arraycopy(buf, 0, out, 0, buf.size)
        for (i in buf.size until out.size) out[i] = padByte
        return out
    }

    // ── 信封 ──────────────────────────────────────────────────────────────

    /** wbsk.py:390 —— 顺序不能错，任何一步换了位置结果就全变。 */
    fun encryptEnvelope(
        plaintext: String,
        innerEncKeyHex: String,
        innerEncIvHex: String,
        outerEncKeyHex: String,
        outerEncIvHex: String,
    ): String {
        val plainBuf = plaintext.toByteArray(Charsets.UTF_8)
        val innerPadded = addWbcPkcs7(wbcInputEncode(plainBuf))
        val innerKey = parseWbcKey(innerEncKeyHex)
        val innerIv = BydCrypto.fromHex(innerEncIvHex)
        val innerEncrypted = encryptCbc(innerPadded, innerKey.keyData, innerKey.numRounds, innerIv)
        val innerRaw = wbcOutputDecode(innerEncrypted)
        val innerB64 = BydCrypto.b64Encode(innerRaw)

        val outerContentPlain = innerB64.toByteArray(Charsets.ISO_8859_1) + wbcOutputDecode(innerIv)
        val outerMystery = addWbcPkcs7(wbcInputEncode(outerContentPlain))
        val outerKey = parseWbcKey(outerEncKeyHex)
        val outerIv = BydCrypto.fromHex(outerEncIvHex)
        val outerEncrypted = encryptCbc(outerMystery, outerKey.keyData, outerKey.numRounds, outerIv)
        return BydCrypto.b64Encode(wbcOutputDecode(outerEncrypted))
    }

    /** wbsk.py:370。 */
    fun decryptEnvelope(
        base64Str: String,
        outerKeyHex: String,
        innerKeyHex: String,
        outerIvHex: String,
    ): String {
        val raw = BydCrypto.b64Decode(base64Str)
        val outerEncoded = nibbleEncode(raw) + ZERO256
        val outerKey = parseWbcKey(outerKeyHex)
        val outerIv = BydCrypto.fromHex(outerIvHex)
        val outerDecrypted = decryptCbc(outerEncoded, outerKey.keyData, outerKey.numRounds, outerIv)
        val outerContent = stripPkcs7(nibbleDecode(outerDecrypted.copyOfRange(0, raw.size)))
        val contentLen = outerContent.size
        val innerB64 = String(outerContent.copyOfRange(0, contentLen - 16), Charsets.ISO_8859_1)
        val innerIv = outerDecrypted.copyOfRange(contentLen - 16, contentLen)
        val innerRaw = BydCrypto.b64Decode(innerB64)
        val innerEncoded = nibbleEncode(innerRaw) + ZERO256
        val innerKey = parseWbcKey(innerKeyHex)
        val innerDecrypted = decryptCbc(innerEncoded, innerKey.keyData, innerKey.numRounds, innerIv)
        val innerContent = stripPkcs7(nibbleDecode(innerDecrypted.copyOfRange(0, innerRaw.size)))
        return String(innerContent, Charsets.UTF_8)
    }

    /** 用内置常量密钥加密（业务代码只用这个入口，照 wbsk.py 的 encrypt_envelope）。 */
    fun encode(plaintext: String): String = encryptEnvelope(
        plaintext,
        WbskTablesData.KEY_INNER_ENCRYPT,
        WbskTablesData.IV_INNER_ENCRYPT,
        WbskTablesData.KEY_OUTER_ENCRYPT,
        WbskTablesData.IV_OUTER_ENCRYPT,
    )

    /** 用内置常量密钥解密（照 wbsk.py 的 decrypt_envelope）。 */
    fun decode(base64Str: String): String = decryptEnvelope(
        base64Str,
        WbskTablesData.KEY_OUTER_DECRYPT,
        WbskTablesData.KEY_INNER_DECRYPT,
        WbskTablesData.IV_OUTER_DECRYPT,
    )
}
