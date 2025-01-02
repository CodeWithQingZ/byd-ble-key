package com.qinl.car.pub.bluetooth

import android.bluetooth.*
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.cloud.WatchChan
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * BYD 原生蓝牙车钥匙管理引擎
 * 职责：
 * 1. 向比亚迪云端请求车钥匙下发与证书同步 (changeCertificate)
 * 2. 本地持久化储存钥匙主密钥 (KA) 与凭据
 * 3. 驱动 JniBtLib 底层 SO 完成 BLE 双向加签握手与控车
 */
class BydBleKeyManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "BydBleKeyManager"
        private const val SP_NAME = "byd_ble_key_prefs"
        private const val KEY_KA = "ka_key_bytes"
        private const val KEY_USER_ID = "key_user_id"
        private const val KEY_USER_INFO = "key_user_info"
        // ★★★ 破案39（2026-09-23）：真实 userId = 官方账号 identifier（18 位数字串），不是 int 10。
        //   来源：官方 App 的 DiLink_SP.xml → accountData.identifier
        //   ★ 公开发布版：**空串 —— APK 不内置任何账号标识**（见 [getUserInfo]）。
        //     每个人的 identifier 由扫码授权时官方返回，或用户自己覆盖。
        const val DEFAULT_USER_INFO = ""
        private const val KEY_VIN = "key_vin"
        private const val KEY_CERT = "key_certificate"

        // ══════════════════════════════════════════════════════════════════════
        // ★★★ 3.14.2（用户 2026-09-26 明确要求）：**APK 里不再内置任何蓝牙底数据**。
        //
        //   原话：「apk 里面不要内置底数据。就是蓝牙的。密钥什么的不要内置了，
        //          你这很容易影响到我判断。」
        //
        //   为什么必须删 —— 今天这轮故障的完整因果链：
        //     · 旧版内置了 3 份物料：KA(16B，XOR 混淆)、pwd(14B)、spVehiclieBtDKs(428 字符)；
        //     · seedDefaults() 装机即把内置 KA 写进 BLE_KA_KEY —— **不用扫码就"有钥匙"**；
        //     · watchBundle() 又拿 KA 兜底上传 ⇒ 一把**过期假 dk** 被托管到服务器；
        //     · pullIfMissing() 之后把它当"钥匙"拉回本机 ⇒ 永久顶掉真实钥匙；
        //     · 现象：日志里 `选用 dk=（实机值，不落仓库）（内置）`、`认证帧采用「服务器下发dk」`，
        //       看着像"用了真钥匙"，实际全程在用**过期的混淆常量**，车机恒回 2bd8 60 ——
        //       把"其实根本没拿到真钥匙"这个事实彻底掩盖了。
        //
        //   ⇒ 现在：**没有就是没有**。所有取值只认扫码授权写进 CredentialManager 的实时值；
        //     缺钥匙就明确提示「请先扫码授权」，绝不拿占位常量冒充真钥匙。
        // ══════════════════════════════════════════════════════════════════════

        private const val PURGE_FLAG = "ble_purge_builtin_v3"

        /**
         * ★ 3.14.2：一次性清除历史内置/污染钥匙数据（幂等，装完首次启动跑一次）。
         *
         *   要清的几样，以及为什么：
         *     · BLE_KA_KEY / BLE_KD_KEY —— 旧版 seedDefaults() 写入的内置假值；
         *     · BLE_SP_VEHICLE_BT_DKS  —— 3.14.0 组装出的坏件（多了 'F' 档位前缀，so 解不开）；
         *     · BLE_DK_KEY             —— 可能被服务器回灌成假值，来源不可信。
         *   清完必须**重新扫码**才能解锁 —— 这正是想要的效果：状态可判定，
         *   而不是"看着有钥匙、实际是常量"。
         *
         * ★★★ 3.14.3 补漏（真机日志 untitled(3) 实证）：
         *   只清加密存储还不够 —— 旧版 seedDefaults() 还把同一把内置假 KA 写进了
         *   **本类自己的 SharedPreferences**（byd_ble_key_prefs / ka_key_bytes）。
         *   3.14.2 只清了 CredentialManager 那一份，结果：
         *     isKeyReady 仍返回 true（走了 sp 兜底）→ 自检循环照跑 → 日志里
         *     一堆「已连接 GATT / 2ad6 受理 / 收到 VehicleRnd」却**一条认证帧都没有**，
         *     看着像"连上了、握手过了"，实际是残留在 sp 里的过期常量在撑场面。
         *   所以这里连 sp 一起清，并且（见 isKeyReady / getKaBytes）彻底去掉 sp 兜底，
         *   以后**只认扫码授权写进 CredentialManager 的那一份**。
         *
         *   ⚠ 只在升级到对应版本的那一次执行（标记位控制），不会反复清用户新扫到的钥匙。
         */
        fun purgeLegacyBuiltinData(context: Context) {
            try {
                if (CredentialManager.get(PURGE_FLAG, "") == "1") return
                val nKa = CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim().length
                val nDk = CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim().length
                val nSp = CredentialManager.get(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "").trim().length
                CredentialManager.put(CredentialManager.BLE_KA_KEY, "")
                CredentialManager.put(CredentialManager.BLE_KD_KEY, "")
                CredentialManager.put(CredentialManager.BLE_DK_KEY, "")
                CredentialManager.put(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "")
                // ★ 3.14.3：清本类 SharedPreferences 里的历史内置残留
                val sp = context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                val legacyKa = sp.getString(KEY_KA, null).orEmpty().trim()
                val legacyCert = sp.getString(KEY_CERT, null).orEmpty().trim()
                val legacyVin = sp.getString(KEY_VIN, null).orEmpty().trim()
                sp.edit()
                    .remove(KEY_KA)
                    .remove(KEY_CERT)
                    .apply()
                CredentialManager.put(PURGE_FLAG, "1")
                AppLog.add(
                    "已清除历史内置/污染钥匙数据（KA ${nKa} 字符 / DK ${nDk} 字符 / spDks ${nSp} 字符" +
                        "；旧 sp 残留 ka ${legacyKa.length} 字符 / cert ${legacyCert.length} 字符 / vin ${legacyVin.length} 字符）" +
                        " → 现在没有蓝牙钥匙，请到「设置」页填好比亚迪账号密码并保存，App 会自动获取钥匙（无需扫码）"
                )
            } catch (t: Throwable) {
                Log.e(TAG, "purgeLegacyBuiltinData 失败: ${t.message}")
            }
        }

        // ★★★ 3.14.1：官方 spVehiclieBtDKs 明文里的「自报设备字段」就是这一组。
        //   实证：用白盒通道解开一份**官方样本**（2026-09-26），明文为
        //     {"btDKeyInfoList":[{"dk":"…","keyNumber":0,"vin":"…"}],
        //      "userId":"…","ostype":"and","imei":"unknown","mac":"unknown",
        //      "model":"unknown","sdk":"unknown","serviceTime":"…","mod":"unknown","checkcode":"…"}
        //   ⇒ 组装新件时逐字段对齐，避免 so 因字段/checkcode 形态不符而拒收。
        //   （这里只有**字段形态**，没有任何密钥物料。）
        private val DEVICE_OFFICIAL: Map<String, String> = linkedMapOf(
            "ostype" to "and",
            "imei" to "unknown",
            "mac" to "unknown",
            "model" to "unknown",
            "sdk" to "unknown",
            "mod" to "unknown"
        )

        // ★★★ 3.14.0：用**真实 dk** 组装 spVehiclieBtDKs ★★★
        //
        //  对照 ka.p0(userId, vin, dk, keyNumber)（ka 实现）：
        //     ① 读现有 spVehiclieBtDKs → ct.c() 解密 → 取 btDKeyInfoList（解不出就给空数组）
        //     ② 遍历：vin 相同的条目就地更新 dk / keyNumber
        //     ③ 没有该 vin 就追加 {"dk","keyNumber","vin"}
        //     ④ 整体 = {"btDKeyInfoList":[…],"userId":…}（**Android JSONObject 紧凑格式**）
        //     ⑤ spVehiclieBtDKs = ct.b(上面这串)
        //
        //  这就是「拿到真钥匙后车机才认」的那一步：以前 qinl-app 把内置（过期的）那份
        //  硬塞给 createAuthenticationFrame，so 由此派生的控制帧密钥是旧的 → 车机回 2bd8 60。
        //
        //  ⚠ ct.b() 是纯本地白盒加密（wb_enc0 表 + libwbsk_crypto_tool.so），**不联网**。
        fun rebuildSpVehicleBtDks(
            userId: String,
            vin: String,
            dk: String,
            keyNumber: Long,
            oldRaw: String = ""
        ): String {
            val list = JSONArray()
            val src = oldRaw.trim().ifEmpty {
                CredentialManager.get(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "").trim()
            }
            if (src.isNotEmpty()) {
                val plain = try {
                    WatchChan.c(src)
                } catch (_: Throwable) {
                    ""
                }
                if (plain.isNotEmpty()) {
                    try {
                        val arr = JSONObject(plain).optJSONArray("btDKeyInfoList")
                        if (arr != null) {
                            for (i in 0 until arr.length()) list.put(arr.getJSONObject(i))
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            var hit = false
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (o.optString("vin") == vin) {
                    o.put("dk", dk)
                    o.put("keyNumber", keyNumber)
                    hit = true
                }
            }
            if (!hit) {
                list.put(JSONObject().put("dk", dk).put("keyNumber", keyNumber).put("vin", vin))
            }
            val json = JSONObject().put("btDKeyInfoList", list).put("userId", userId).toString()
            // ★★★ 3.14.1 修复（决定性，3.14.0 的 429 字符根因）：
            //   **绝不能带 ct.b 的"档位前缀"**。
            //   3.14.0 写的是 WatchChan.b(json, "F")，返回 "F"+base64 = 429 字符；
            //   而 createAuthenticationFrame(spVehiclieBtDKs) 内部的**原生 base64 解码**
            //   会把多出来的 'F' 当第一个 base64 字符 → 整串字节错位 1 → 白盒 AES 解出垃圾
            //   → 填充非法 → **返回 0 字节**。
            //   实证：内置那份官方值是 428 字符纯 base64（428 % 4 == 0）；"F"+428 = 429（% 4 == 1，非法）。
            //   档位前缀只在**服务器 HTTP 请求体**（{"request": ct.b(body)}）里才需要。
            val enc = WatchChan.b(json, "", DEVICE_OFFICIAL)
            CredentialManager.put(CredentialManager.BLE_SP_VEHICLE_BT_DKS, enc)
            // ★ 3.14.1 自检：加密→解密往返必须能还原出同一个 dk，否则这份件 so 一定也解不开。
            val back = try {
                WatchChan.c(enc)
            } catch (t: Throwable) {
                "异常:" + (t.message ?: t.javaClass.simpleName)
            }
            val ok = back.contains(dk)
            AppLog.add(
                "[扫码] spVehiclieBtDKs 重建：${enc.length} 字符（4 的倍数=${enc.length % 4 == 0}）" +
                    " 往返自检=${if (ok) "通过" else "失败 → " + back.take(120)}"
            )
            // ★ 3.14.73（安全审计）：系统 logcat 也不能留 VIN（adb logcat 可读）
            Log.i(TAG, "spVehiclieBtDKs 已用真实钥匙重建：vin=${AppLog.maskId(vin)} keyNo=$keyNumber 条目数=${list.length()} 密文长度=${enc.length}（无前缀=${!enc.startsWith("F") && !enc.startsWith("S")}）")
            return enc
        }

        /**
         * ★★★ 3.14.1：spVehiclieBtDKs 的格式体检。
         *
         *   so 内部对入参做**原生 base64 解码**，唯一的合法形态是「纯 base64、长度 4 的倍数」。
         *   3.14.0 误加了 ct.b 的档位前缀 'F'/'S' → 长度变成 4n+1 → so 解不开（返回 0 字节）。
         *   这里把该形态固化下来，坏件一律作废，避免继续拿它去激活。
         */
        fun isSpDksWellFormed(v: String): Boolean {
            val s = v.trim()
            if (s.isEmpty()) return false
            if (s.startsWith("F") || s.startsWith("S")) return false   // 档位前缀 = 坏件
            return s.length % 4 == 0
        }

        /** 本机是否已有「真实钥匙组装出来的」且**格式合法**的 spVehiclieBtDKs。 */
        fun hasRealSpVehicleBtDks(): Boolean =
            isSpDksWellFormed(CredentialManager.get(CredentialManager.BLE_SP_VEHICLE_BT_DKS, ""))

        // ★ 3.14.2：seedDefaults() **已删除**。
        //   它原本在装机时把内置假 KA 写进加密存储，制造出"不用扫码也有钥匙"的假象，
        //   是这一轮假钥匙污染链的起点。现在改成 purgeLegacyBuiltinData()（清理而非填充）。

        @Volatile
        private var instance: BydBleKeyManager? = null

        fun getInstance(context: Context): BydBleKeyManager {
            return instance ?: synchronized(this) {
                instance ?: BydBleKeyManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val sp: SharedPreferences = context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

    // --- 状态流转 ---
    // ★ 3.14.2：**只认真实钥匙**（扫码写入的）。内置兜底已删 —— 别再"看着就绪、实际是常量"。
    val isKeyReady: Boolean
        get() {
            // ★★★ 3.14.3：去掉 SharedPreferences 兜底。
            //   那一份是旧版 seedDefaults() 写进去的内置假 KA（已无任何写入方），
            //   留着它就会让"没扫码"看起来像"有钥匙"，直接误导故障判断。
            return CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim().isNotEmpty()
        }

    fun getKaBytes(): ByteArray? {
        val userKa = CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim()
        // ★ 3.14.2：没钥匙就是 null（不再回落内置常量）。
        // ★ 3.14.3：连 SharedPreferences 兜底也去掉（那份是旧内置假 KA 的残留，
        //   全项目已无任何写入方）。只认扫码授权写进 CredentialManager 的那一份。
        val hex = when {
            userKa.isNotEmpty() -> userKa
            else -> return null
        }
        // ★ 3.5.9：KA 字串非法（奇数长度/含非 hex）会让 hexStringToByteArray 抛异常；
        //   更要命的是长度不对时会把非法数组喂给 native。这里统一兜住。
        return try {
            val b = hexStringToByteArray(hex)
            if (b.isEmpty()) null else b
        } catch (t: Throwable) {
            Log.e(TAG, "KA 解析失败(hex 非法?): ${t.message}")
            null
        }
    }

    /** KD（与 KA 同值）。★ 3.14.2：无内置兜底，没扫过码就是 null。 */
    fun getKdBytes(): ByteArray? {
        val kd = CredentialManager.get(CredentialManager.BLE_KD_KEY, "").trim()
        if (kd.isEmpty()) return null
        return try {
            val b = hexStringToByteArray(kd)
            if (b.isEmpty()) null else b
        } catch (t: Throwable) {
            Log.e(TAG, "KD 解析失败(hex 非法?): ${t.message}")
            null
        }
    }

    // ★★★ 破案7 已推翻。早期误判 userId=10（authNumberKey）。
    //   ★★★ 破案39（2026-09-23）实测铁证：在车机 App 内直调 native createCtrlCmdFrameWithUserInfo，
    //       同一 AppRnd 下三组 userId —— "10" / 一个 18 位 identifier / "1234567890" ——
    //       生成的控制帧密文【三组完全不同】：
    //         uid=10                  → 5bb5 2eedbb3fb444ab54f452750b8b7e8e60 f5fa
    //         uid=<18位identifier>    → 5bb5 5735996b77f382dc636830b2ea992e4b f5fa
    //         uid=1234567890          → 5bb5 19831d33f5440001e1a75ef9c4e7700c f5fa
    //       ⇒ userId 真实参与密钥/盐派生，是 2bd8 60 拒绝的根因方向。
    //   正确值 = **本账号自己的**官方 identifier（18 位数字串）。
    //
    //   ★ 公开发布版：**不内置任何账号标识**。取值顺序：
    //     ① 本机 SP（设置页手动覆盖）；
    //     ② 扫码授权时官方返回、随 saveWatchAuth 写下的 identifier；
    //     ③ 都没有 → 返回空串（没有就是没有，绝不拿别人的账号凑数）。
    fun getUserInfo(): String {
        // ★★★ 3.9.42 加固：官方 identifier 是 18 位纯数字。
        //   旧版本（<3.9.38）曾把 userId 误当 int 用（"10" / "1234567890"），
        //   若这些脏值被写进 SP，则后续取值不会生效 → 依旧拿旧值算密钥 → 车机 2bd8 拒。
        //   这里做自愈：非「15 位以上纯数字」一律视为脏值，清掉。
        val v = sp.getString(KEY_USER_INFO, null)?.trim().orEmpty()
        if (v.length >= 15 && v.all { it.isDigit() }) return v
        if (v.isNotEmpty()) {
            Log.w(TAG, "userId 脏值 \"$v\"（非 18 位 identifier）→ 清除")
            sp.edit().remove(KEY_USER_INFO).apply()
        }
        // ★ 公开发布版：回落**扫码授权写下的**本人 identifier
        val w = try {
            CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID, "").trim()
        } catch (_: Throwable) { "" }
        if (w.length >= 15 && w.all { it.isDigit() }) return w
        // ③ 没有就是没有 —— 调用方须判空并提示「请先扫码授权钥匙」
        return DEFAULT_USER_INFO
    }

    /** 用户覆盖 userId（设置页用） */
    fun setUserInfo(v: String) {
        sp.edit().putString(KEY_USER_INFO, v.trim()).apply()
    }

    @Deprecated("破案39 起改用 getUserInfo()（String，18 位 identifier）")
    fun getUserId(): Int = sp.getInt(KEY_USER_ID, 10)

    /**
     * 控制帧 kaKey = 云端 blueToothPassword（扫码授权时随钥匙下发，14 字节 hex）。
     * ★ 3.14.2：**无内置兜底** —— 没扫码就是空串，调用方须自行判空并明确报错。
     */
    fun getPwdHex(): String =
        CredentialManager.get(CredentialManager.BLE_WATCH_PWD, "").trim()

    /**
     * createAuthenticationFrame 的激活入参（spVehiclieBtDKs 密文）。
     * ★ 3.14.2：**只返回扫码授权后按真实 dk 组装出来的那一份**，没有就返回空串。
     *   （内置兜底已删 —— 拿过期常量冒充真钥匙，只会让现象无法判断。）
     * ★ 3.14.1：带格式体检 —— 3.14.0 组装出的 429 字符（多了 ct.b 档位前缀 'F'）
     *   是坏件，so 解不开（返回 0 字节）。发现坏件即作废并留日志。
     */
    fun getSpVehiclieBtDKs(): String {
        val real = CredentialManager.get(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "").trim()
        if (real.isEmpty()) return ""
        if (isSpDksWellFormed(real)) return real
        AppLog.add(
            "⚠ spVehiclieBtDKs 是坏件（长度 ${real.length}，非 4 的倍数或带档位前缀）→ 已作废，" +
                "请到设置页重新保存账号密码以按真实 dk 重建。"
        )
        CredentialManager.put(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "")
        return ""
    }

    /**
     * ★★★ 破案21：钥匙激活流程（方向1 的核心）★★★
     * 官方手表 App 在握手前会跑激活：白盒解密 spVehiclieBtDKs → 填 GOT[0xd68] 密钥材料。
     * 之前 qinl-app 从未调用，GOT[0xd68] 全 0 → 控制帧恒定 5bb53950 → 车机 2bd8(60) 拒。
     * 顺序：setBluetoothVersion(2) → createAuthenticationFrame(spVehiclieBtDKs)
     * ★ 3.14.2：去掉 checkIkeyValid（它依赖写死的内置 crc，内置物料已删）；
     *   任何一环缺料（dk / pwd / spDks）都**明确失败并给出下一步**，不做内置兜底。
     */
    fun activateBleKey(onLog: (String) -> Unit = {}): Boolean {
        return try {
            // dk = 扫码授权写入的 BLE_KA_KEY（32 位大写 hex 会话密钥根）
            val dk = getKaBytes()?.joinToString("") { "%02X".format(it) }.orEmpty()
            if (dk.isEmpty()) {
                onLog("   ✗ 本机没有蓝牙钥匙（未扫码授权）→ 跳过激活。请到设置页填好比亚迪账号密码并保存。")
                return false
            }
            onLog("   · 选用 dk=$dk（扫码授权获得）")

            val pwd = getPwdHex()
            if (pwd.isEmpty()) {
                onLog("   ✗ 缺少 blueToothPassword（未随钥匙下发）→ 跳过激活。请到设置页重新保存账号密码。")
                return false
            }
            onLog("   · 选用 pwd=$pwd（云端下发）")

            // 破案6：协议版本 2（ikeyBluetoothVersion="2"）
            BtJniUtils.setBluetoothVersion(2)
            onLog("   ✓ setBluetoothVersion(2)")

            // 激活：入参必须是 spVehiclieBtDKs 密文（createAuthenticationFrame 的唯一签名）
            val sp = getSpVehiclieBtDKs()
            if (sp.isEmpty()) {
                onLog("   ✗ 没有可用的 spVehiclieBtDKs（未按真实 dk 组装）→ 跳过激活。请到设置页重新保存账号密码。")
                return false
            }
            val r = BtJniUtils.createAuthenticationFrame(sp)
            onLog(
                "   · createAuthenticationFrame(真实钥匙组装, ${sp.length}字符)" +
                    " -> ${r?.size ?: 0} 字节" +
                    (if (r != null && r.isNotEmpty()) "：" + r.joinToString("") { "%02x".format(it) }.take(64) else "")
            )
            if (r == null || r.isEmpty()) {
                onLog("   ✗ so 对这份 spVehiclieBtDKs 返回 0 字节 —— 材料不被接受，认证不会通过。")
                return false
            }
            true
        } catch (t: Throwable) {
            onLog("   ✗ 激活异常: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * 基于本地钥匙签名生成控制帧 (纯本地 SO 离线计算)
     */
    fun buildSignedControlFrame(cmdCode: Int): ByteArray? {
        val ka = getKaBytes() ?: return null
        if (ka.isEmpty()) return null
        // ★ 公开发布版：identifier 不再内置 —— 本机没有时明确拒绝签名，
        //   否则会拿空/错误盐生成一帧必然被车机 2bd8 拒绝的密文，把真相掩盖成"钥匙不对"。
        val uid = getUserInfo()
        if (uid.isEmpty()) {
            AppLog.add("控制帧签名中止：本机没有账号 identifier —— 请先到设置页填好比亚迪账号密码并保存")
            return null
        }
        // ★★★ 破案5/21：官方签名 (byte cmdCode, String userId, String kaKey)。
        //   userId 传真实 identifier，kaKey 传 pwd hex（不是 dk）。
        return try {
            BtJniUtils.createCtrlCmdFrameWithUserInfo(cmdCode.toByte(), uid, getPwdHex())
        } catch (t: Throwable) {
            Log.e(TAG, "createCtrlCmdFrameWithUserInfo 失败: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /**
     * 辅助工具：Hex 转 ByteArray
     */
    private fun hexStringToByteArray(s: String): ByteArray {
        val len = s.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((Character.digit(s[i], 16) shl 4) + Character.digit(s[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }
}
