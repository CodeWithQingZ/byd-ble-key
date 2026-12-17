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
        //     · 旧版的钥匙上传逻辑又拿 KA 兜底上传 ⇒ 一把**过期假 dk** 被托管到服务器；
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
                    "已清除历史内置/污染钥匙数据（KA ${nKa} 字符 / 钥匙 ${nDk} 字符 / spDks ${nSp} 字符" +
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
        //  按协议报文格式组装：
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
                } else {
                    // ★ 条4（审查报告）：旧 spDks 解密失败 → 原来静默按空表重建，只写当前 VIN
                    //   ⇒ 其它 VIN 的 dk 永久丢失且不可自愈。现在不覆盖原串，原样返回，只记日志。
                    Log.w(TAG, "rebuildSpVehicleBtDks：旧串（${src.length}字符）解密失败 → 不覆盖，保留原件")
                    return src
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
                "[扫码] 内置钥匙数据重建：${enc.length} 字符（4 的倍数=${enc.length % 4 == 0}）" +
                    " 往返自检=${if (ok) "通过" else "失败 → " + back.take(120)}"
            )
            // ★ 3.14.73（安全审计）：系统 logcat 也不能留 VIN（adb logcat 可读）
            Log.i(TAG, "内置钥匙数据已用真实钥匙重建：vin=${AppLog.maskId(vin)} keyNo=$keyNumber 条目数=${list.length()} 密文长度=${enc.length}（无前缀=${!enc.startsWith("F") && !enc.startsWith("S")}）")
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
            // ★ 8-4（审查报告）：删掉 startsWith("F"/"S") 判据 —— base64 字母表本身就含
            //   F/S，合法件首字符恰为 F/S 的概率 2/64≈3%，原来每轮认证都会误判坏件
            //   → 触发重建。档位前缀坏件靠长度判据已完全覆盖：前缀加 1 字符，
            //   原 base64 长度 %4==0 ⇒ 加前缀后必为 %4==1，不可能漏。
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
