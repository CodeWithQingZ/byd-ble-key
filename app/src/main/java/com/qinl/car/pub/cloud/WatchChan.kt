package com.qinl.car.pub.cloud

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * 手表通道body 加解密 —— 逐字移植自服务器 ct_channel.py（**已实测可用**）。
 *
 * 结构 = PreDataTool 外部置换（6 张 256 表） +  libwbsk_crypto_tool.so 白盒 AES
 *
 * ★★ ct.b() 不是「纯加密器」：加密前会往明文 JSON 尾部追加 8 个设备字段
 *    （ostype / imei / mac / model / sdk / serviceTime / mod / checkcode），
 *    checkcode = obfMd5(已含前 7 字段的 body)。漏掉这步服务端必挂。
 *    追加规则（ct.a）：**仅当 body 以 '}' 或 ']' 结尾时**才插入。
 *
 * 加密 ct.b(msg): prefix('F'/'S') 定档位 → 追加设备字段 → preDataIn0 → 白盒AES → preDataOut0 → base64
 * 解密 ct.c(C):   首字符定档位 → preDataIn1 → 白盒AES → preDataOut1(剥填充)
 *
 * 依赖：assets/byd/predata_tables.json（6 张置换表）、assets/byd/wb_keys.json（4 份白盒密钥物料）
 */
object WatchChan {

    private const val TAG = "WatchChan"

    private val ZERO16 = ByteArray(16)

    @Volatile private var ready = false
    @Volatile private var initErr = ""
    private var PRE: Map<String, IntArray> = emptyMap()
    private var KEYS: Map<String, String> = emptyMap()

    val isReady: Boolean get() = ready
    val lastError: String get() = initErr

    /** 默认设备指纹（ct.b 的自报字段，服务端只校验自洽性）。与服务器脚本保持一致。 */
    val DEVICE_DEFAULT: Map<String, String> = linkedMapOf(
        "ostype" to "and",
        "imei" to "BANGCLE01234",
        "mac" to "00:00:00:00:00:00",
        "model" to "WATCH",
        "sdk" to "35",
        "mod" to "Xiaomi"
    )

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        try {
            val preTxt = context.assets.open("byd/predata_tables.json")
                .use { it.readBytes().toString(Charsets.UTF_8) }
            val preObj = JSONObject(preTxt)
            val preMap = HashMap<String, IntArray>()
            val it1 = preObj.keys()
            while (it1.hasNext()) {
                val k = it1.next()
                val arr = preObj.getJSONArray(k)
                val v = IntArray(arr.length()) { i -> arr.getInt(i) }
                require(v.size == 256) { "$k 长度异常 ${v.size}" }
                preMap[k] = v
            }
            PRE = preMap

            val keyTxt = context.assets.open("byd/wb_keys.json")
                .use { it.readBytes().toString(Charsets.UTF_8) }
            val keyObj = JSONObject(keyTxt)
            val keyMap = HashMap<String, String>()
            val it2 = keyObj.keys()
            while (it2.hasNext()) {
                val k = it2.next()
                keyMap[k] = keyObj.getString(k)
            }
            KEYS = keyMap

            com.wbsk.CryptoTool.ensureLoaded()
            if (!com.wbsk.CryptoTool.isLoaded()) {
                throw IllegalStateException("白盒库加载失败：" + com.wbsk.CryptoTool.lastError())
            }
            ready = true
            initErr = ""
            Log.i(TAG, "通道就绪：pre=${PRE.size} 表 / keys=${KEYS.size} 份 / so=OK")
        } catch (t: Throwable) {
            ready = false
            initErr = t.javaClass.simpleName + ": " + t.message
            Log.e(TAG, "通道初始化失败", t)
        }
    }

    private fun requireReady() {
        check(ready) { "通道未就绪：" + initErr }
    }

    // ───────────────────────── 置换表 ─────────────────────────

    private fun in0(b: ByteArray): ByteArray {
        val t = PRE.getValue("T_PRE_DATA_IN0")
        return ByteArray(b.size) { t[b[it].toInt() and 0xFF].toByte() }
    }

    private fun in1(b: ByteArray): ByteArray {
        val t = PRE.getValue("T_PRE_DATA_IN1")
        val out = ByteArray(b.size + 256)
        for (i in b.indices) out[i] = t[b[i].toInt() and 0xFF].toByte()
        return out
    }

    private fun out0(b: ByteArray): ByteArray {
        val t = PRE.getValue("T_PRE_DATA_OUT0")
        return ByteArray(b.size) { t[b[it].toInt() and 0xFF].toByte() }
    }

    /** 对应 Java preDataOut1(byte[], int)：映射前 n 字节后剥离填充。 */
    private fun out1(b: ByteArray, n0: Int): ByteArray {
        val t = PRE.getValue("T_PRE_DATA_OUT1")
        var n = n0
        val out = ByteArray(n)
        for (k in 0 until n) out[k] = t[b[k].toInt() and 0xFF].toByte()
        var p = out[n - 1].toInt() and 0xFF
        if (p == 0) p = 256
        if (n > p) n -= p
        return out.copyOf(n)
    }

    private fun iv0(b: ByteArray): ByteArray {
        val t = PRE.getValue("T_PRE_IV0")
        return ByteArray(b.size) { t[b[it].toInt() and 0xFF].toByte() }
    }

    private fun iv1(b: ByteArray): ByteArray {
        val t = PRE.getValue("T_PRE_IV1")
        return ByteArray(b.size) { t[b[it].toInt() and 0xFF].toByte() }
    }

    // ───────────────────────── ct.a() 追加字段 ─────────────────────────

    /** 对齐 ct.a(String,String,String)：只在 '}' / ']' 结尾时插入。 */
    fun appendField(body: String, key: String, value: String): String = when {
        body.endsWith("]") -> body.substring(0, body.length - 2) + ",\"$key\":\"$value\"}]"
        body.endsWith("}") -> body.substring(0, body.length - 1) + ",\"$key\":\"$value\"}"
        else -> body
    }

    /**
     * 对齐 ct.b() 前置步骤：依次追加
     * ostype / imei / mac / model / sdk / serviceTime / mod / checkcode。
     * checkcode 最后算，且算的是**已含前 7 个字段**的串。
     */
    fun wrapDevice(body: String, device: Map<String, String>? = null, serviceTime: String? = null): String {
        val d = LinkedHashMap(DEVICE_DEFAULT)
        device?.let { d.putAll(it) }
        val st = serviceTime ?: System.currentTimeMillis().toString()
        var b = body
        for (k in listOf("ostype", "imei", "mac", "model", "sdk")) {
            b = appendField(b, k, d[k].orEmpty())
        }
        b = appendField(b, "serviceTime", st)
        b = appendField(b, "mod", d["mod"].orEmpty())
        b = appendField(b, "checkcode", WatchCipher.obfMd5(b))
        return b
    }

    // ───────────────────────── 通道 API ─────────────────────────

    /**
     * 完整对齐 ct.b(String)（手表通道加密入口）。
     * @param prefix "F"=档位0（默认）；"S"=档位1；其它=档位0无前缀
     * @return prefix + base64 密文
     */
    fun b(msg: String, prefix: String = "F", device: Map<String, String>? = null, serviceTime: String? = null): String {
        requireReady()
        val variant = if (prefix == "S") 1 else 0
        val body = wrapDevice(msg, device, serviceTime)
        val x = in0(body.toByteArray(Charsets.UTF_8))
        val keyHex = KEYS.getValue("wb_enc$variant")
        val y = com.wbsk.CryptoTool.aesEncryptByteArr(x, keyHex, iv0(ZERO16))
        return prefix + WatchPy.b64e(out0(y))
    }

    /** 完整对齐 ct.c(String)：按首字符 'F'/'S' 选档位后解密，返回明文。 */
    fun c(cipher: String): String {
        requireReady()
        if (cipher.isEmpty()) return ""
        val head = cipher[0]
        val variant = if (head == 'S') 1 else 0
        val b64 = if (head == 'F' || head == 'S') cipher.substring(1) else cipher
        val cBytes = WatchPy.b64d(b64)
        val x = in1(cBytes)
        val y = com.wbsk.CryptoTool.aesDecryptByteArr(x, KEYS.getValue("wb_dec$variant"), iv1(ZERO16))
        return String(out1(y, cBytes.size), Charsets.UTF_8)
    }

    // ───────────────────────── 自检（对拍服务器实测值）─────────────────────────

    /** 返回 "" 表示全部一致；否则给出差异明细。 */
    fun selftest(context: Context): String {
        init(context)
        if (!ready) return "通道未就绪：" + initErr
        val errs = StringBuilder()
        fun chk(name: String, got: String, exp: String) {
            if (got != exp) errs.append(name).append("\n  期望 ").append(exp)
                .append("\n  实得 ").append(got).append('\n')
        }
        // ① 最短向量：hello 不以 '}' 结尾 ⇒ 不追加设备字段
        val e1 = b("hello", "F", null, "1758800000000")
        chk("ct.b(hello)", e1, "FsFbBBn9/qw4cYEF9S1Jk6w==")
        chk("ct.c(往返)", c(e1), "hello")

        // ② 设备字段追加（含 checkcode）
        val wrapped = wrapDevice("{\"a\":1}", null, "1758800000000")
        chk(
            "wrapDevice({a:1})", wrapped,
            "{\"a\":1,\"ostype\":\"and\",\"imei\":\"BANGCLE01234\",\"mac\":\"00:00:00:00:00:00\"," +
                "\"model\":\"WATCH\",\"sdk\":\"35\",\"serviceTime\":\"1758800000000\",\"mod\":\"Xiaomi\"," +
                "\"checkcode\":\"9991925181762596d46bc8da347d2fff\"}"
        )

        // ③ 长向量
        val e2 = b("{\"appVersion\":\"470\",\"softType\":\"0\"}", "F", null, "1758800000000")
        chk(
            "ct.b(appVersion)", e2,
            "FcP2mCMhuTTclKaBGJg2MyZx7Q4RxJlCF3oCp9UIvXPuGeLOFQ93P3Bu3wi0Ev+ODGvQBZ4HBclNJyg+TYablWIHzl4" +
                "If8W5t6+rKcVkdz+IlNblRvIUfDfpN0TkdmZVK/ASxT3zWQcj0IFjsE64pkd0JnaOBlqb5M+PrAYZW0lsIPvtGd" +
                "2yPgEz49/FN4QOm5sGhkURJJ/3HvWHEXYy0hDqNbc+eUeJMWANHzEUs036cdkZOetMBQGYLyvJzKn806gvh1Vozi" +
                "7foo+0hn1yT16g9HdSjVLMGbrCMJ5pSK7M="
        )
        return errs.toString()
    }
}
