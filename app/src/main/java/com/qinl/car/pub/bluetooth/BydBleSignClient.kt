package com.qinl.car.pub.bluetooth
import com.qinl.car.pub.AppLog

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.byd.aeri.projectCore.bluetooth.bean.RandomExchangeCmdResultResp
import com.byd.ble.channel.CarConditionStatus
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.SimSignals
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

/**
 * 原厂数字签名蓝牙通信与验证客户端
 *
 * 握手时序（对齐官方车机协议）：
 *   connectGatt(TRANSPORT_LE) -> discoverServices
 *   -> setCharacteristicNotification(recv) + writeDescriptor(2902 使能 notify)
 *   -> 【必须等 onDescriptorWrite 回调成功后再】 writeCharacteristic(AppRnd)
 *   -> 车机经 notify 回传 VehicleRnd -> createAuthKaFrame(ka,userId,vRnd)
 *   -> 车机经 notify 回 authResult -> createCtrlCmdFrameWithUserInfo 下发控制帧
 *
 * ★ 3.5.3 关键修复：之前在 onServicesDiscovered 里 writeDescriptor 之后立刻 writeCharacteristic(AppRnd)，
 *   没有等 2902 描述符真正写入完成，导致车机回的 VehicleRnd 因 notify 未使能而丢失，握手永远卡在第一步。
 */
class BydBleSignClient private constructor(private val context: Context) {

    companion object {
        private const val TAG = "BydBleSignClient"

        /**
         * ★★★ 3.20.42：等主长连接进入 LIVE 的上限（**不再有"等不到就新建连接"这条路**）。
         *   老钥匙从 connectGatt 到认证通过实测 3.4~6.5s，取 6s 覆盖典型值；
         *   超时就如实报"未发送"，由调用方转云端，而不是另开第二条连接把车机踢死。
         */
        private const val DIRECT_READY_WAIT_MS = 6_000L

        /* ★★★ 3.24.42（用户 2026-11-19「认证成没成功，我们自己不知道吗？等认证成功之后再发」）：
           手动指令不再用"6 秒 / 阶梯秒数"这种拍脑袋的窗口 —— 认证成功与否链路自己会说：
             · `Phase.LIVE` = 认证通过；
             · `authFailStreak` = 连续失败；
             · 静默保持 6 轮耗尽 = 链路判废。
           判定全部收在 [BleDirectSession.awaitLiveForSend] —— 状态在那边才是真的。
           ⚠ 自动解锁 / 联动链 / 门把手**不许**走这条等待：它们等不到就该立刻转云端。 */

        /**
         * ★★★ 3.20.42：写帧失败（链路刚断）后，等长连接**自己重连**的窗口。
         *   只用于补发一次，仍然是同一条连接；等不到就如实失败。
         */
        private const val RETRY_AFTER_DROP_WAIT_MS = 4_000L

        // ★★★ 3.20.42：控车回执解析（CODE_CTRL_CMD / respTypeOf / soByte /
        //   ctrlOkText / ctrlFailText）随「一次性会话控车」整段一并删除。
        //   现在只有一条连接，回执在 BleDirectSession.onCtrlReply 里处理。

        // ★ 2026-10-09 废弃清理：原「双闪测试」用的 `lastHazFrame` / `lastHazFrameAt`
        //   （3.15.0 临时物，过测即撤）已删除。
        //   ── 结论留档：**双闪状态全链路不可得** —— 云端 hazardLightStatus 实测恒为 0，
        //   蓝牙 3d00 车况帧开双闪前后逐字节相同，公开资料亦无线索。

        // ★ 2026-10-09 废弃清理：原 `LEGACY_INPROC_DIAG` 开关（3.14.151 起恒为 false、
        //   从未执行）与 `LegacyBleDiag` 诊断类已整块删除。
        //   ── 原设计留档：libJniBtLib.so 是进程级全局有状态的黑盒（createKaFrame 覆写
        //   会话 G_dh，setSocG2/checkIkeyValid 改会话态），这些态**跨握手持久** ⇒ 诊断一旦
        //   跑过，后续握手会连环失败（10-04 实测：跑过诊断 134 次挂 130 次，没跑过 34 次过 33 次）。
        //   官方 BydAutoKey 用 `:probe` 独立进程（NativeProbeService）隔离正是这个原因。
        //   完整实现见 本地备份 qinl-car-pub-bak-20261009-174243。

        // ★ 3.8.5：20s → 45s。前置序列本身就是 3 帧×2 遍 = 6 次写，
        //   其中 WakeUp 两遍都不应答、各要等满 3s，最坏 18s；
        //   之后还有 AppRnd(最多两遍) → AuthKa → authResult → 控制帧。
        private const val TIMEOUT_MS = 45000L

        // ★★★ 3.20.42：以下常量随「一次性会话控车」一并删除（现在无人引用）：
        //   · CTRL_HOLD_MS（拿到 result=1 后保活 800ms）—— 长连接不断，不存在“收尾”这一步；
        //   · DISC_TIMEOUT_MS / DISC_RETRY_MAX / DISC_RETRY_DELAY_MS（MTU 完成后才发现服务、
        //     空表原地重拉）—— 长连接自己管服务发现与重试；
        //   · WAKE_LOCK_MS + 字段 gattWakeLock（建连期间持 PARTIAL WakeLock）—— 建连归 Long连接它们自己持。
        //   ⚠ 历史教训保留在 2026-10-2x 日志里：两个操作背靠背会丢掉后一个（GATT 同一时刻只允许一个 pending）。

        // ★★★ 3.14.125（方案二瘦身）：删除连接态 RSSI 探测常量（PROBE_TIMEOUT_MS / PROBE_SAMPLES /
        //   PROBE_SAMPLE_GAP_MS）—— 随 probeConnectionRssi 一并移除（判定期零连接后无调用者）。

        /**
         * ★★★ 3.14.38：**车控码白名单（动态）**。
         *
         * 原实现写死 `0x05/0x07/0x1a/0x18/0x0a` —— 那 5 个只是当时真机标定过的。
         * 用户要求「**主界面的所有功能优先蓝牙控制**」之后，闪灯 / 关窗 / 启动 / 熄火 / 空调
         * 也都要走蓝牙，而这些码的值只能由 **native 码表**给出：
         * 协议导出文档里 0x03(开空调) / 0x08(熄火) 全是"【推断】未实车验证"，
         * 而 so 是比亚迪自己的实现，返回值就是车端认的码。
         *
         * ⇒ 白名单改为「固定的 5 个标定码 **∪** native 返回的全部车控码」。
         *
         * ⚠ **fail-safe**：so 未加载、或所有函数都返回 -1 时，集合自动退化成那 5 个标定码；
         *   其余动作在 WebBridge 层就取不到码 → 直接回落云端。**绝不会盲发未知码**
         *   （错码有可能触发完全相反的动作，最坏情况是把车解锁）。
         */
        private val CALIBRATED_CODES = intArrayOf(0x05, 0x07, 0x1a, 0x18, 0x0a)

        @Volatile
        private var nativeCodesCache: IntArray? = null

        private fun nativeCtrlCodes(): IntArray {
            nativeCodesCache?.let { return it }
            val a = try {
                BydNativeBtBridge.getCommandCodes()
                    .values.filter { it in 1..0xFE }.toSet().toIntArray()
            } catch (_: Throwable) {
                IntArray(0)
            }
            nativeCodesCache = a
            Log.i(TAG, "车控码白名单 = 标定5码 + 内置码(" + a.size + " 个)" +
                (if (a.isEmpty()) "" else "：" + a.joinToString(" ") { "0x%02x".format(it) }))
            return a
        }


        private val CLIENT_CONFIG_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /**
         * ★ 比亚迪第三代 BLE 数字钥匙（"BYD BLE3"）车机广播特征（公开实测，非敏感信息）：
         *   - 设备名          : "BYD BLE3"
         *   - 广播 Service UUID: 42594420-4155-544F-E0A9-E50E24DCCA9E
         *                        （前 8 字节 = ASCII "BYD AUTO" 42 59 44 20 41 55 54 4F）
         *   - 厂商数据 ID     : 0x3494（比亚迪私有 Company ID）
         *
         * ★ 这就是"官方手表 App 扫描为什么合理"的核心：它按此**精确过滤**发现车机，
         *   而不是 startScan(null) 扫全部设备再逐个 connectGatt 试握手。
         */
        val BYD_CAR_SERVICE_UUID: UUID = UUID.fromString("42594420-4155-544F-E0A9-E50E24DCCA9E")
        /**
         * ★ 3.6.1：写/通知特征 UUID —— 由 3.6.0 真机自检实测得到（native 返回的正是这组值），
         * 这里固化为**兜底常量**：万一某次 native 调用返回空，通道匹配还能靠它命中。
         */
        val BYD_SEND_CHAR_UUID: UUID = UUID.fromString("42590002-4155-544F-E0A9-E50E24DCCA9E")
        val BYD_RECV_CHAR_UUID: UUID = UUID.fromString("42590003-4155-544F-E0A9-E50E24DCCA9E")
        const val BYD_MANUFACTURER_ID = 0x3494

        /**
         * ★★★ 3.15.67（2026-10-11，仰望 U8「扫不到车」）：
         *   **新车机（U8 等）的第二套服务 UUID** —— 原厂参考实现里写死：
         *     `SERVICE_UUID    = "00003008-427D-EE7D-6974-7DC1FA381C07"`
         *     `SERVICE_UUID_16 = "00003008-0000-1000-8000-00805F9B34FB"`
         *   而它的广播/老协议 UUID（`ADV_SERVICE_UUID`）才是我们原先唯一认识的 `42594420-…`。
         *
         *   ⇒ U8 这类车若广播的是 `00003008` 系，**官方认得（classify 命中 "uuid128"/"uuid16"）、我们不认**
         *     → 进不了「扫描附近车机」列表、也匹配不到 GATT 服务 → 表现就是「蓝牙钥匙有、但找不到车」。
         *   本版补齐：扫描识别 + 服务通道匹配都认这两套。
         */
        val BYD_SERVICE_UUID_NEW: UUID = UUID.fromString("00003008-427D-EE7D-6974-7DC1FA381C07")
        val BYD_SERVICE_UUID_NEW16: UUID = UUID.fromString("00003008-0000-1000-8000-00805F9B34FB")

        // ═══════════════════════════════════════════════════════════════
        // ★★★ 3.9.17 方向纠正 ★★★
        //   3.9.0 写的"上行 a5 5a / 下行 5a a5"是**完全反的**，这是几十版全部失败的根因。
        //   由 链路日志 的 ATT opcode 方向标志实证（链路日志_hci_260918_213812 /
        //   链路日志_hci_260919_131348，零反例）：
        //     手机→车机 (ATT Write,  handle 0x000d)：帧头 5a a5 或 5b b5
        //     车机→手机 (ATT Notify, handle 0x000f)：帧头 a5 5a
        //   so 各 createXxxFrame 的返回值就是「要整帧写出去的帧」，不需要任何重拼：
        //     createWakeUpFrame()             -> 5aa5d50000f5fa  (7B)
        //     createAppRndFrame()             -> 5aa5d6xx…       (20B)
        //     createCtrlCmdFrameWithUserInfo() -> 5bb5xx…        (20B)
        //   车机收到后回 a5 5a 帧：2201 身份 / 2ad6 挑战 / 2bd8 状态 / 24e5 认证 / 3d00 执行确认。
        //   （历史：曾有私有 buildUpFrame() 拼 a5 5a 车机格式，已删除，禁止再发此类帧。）
        // ═══════════════════════════════════════════════════════════════

        /** 依据广播内容判断一台设备是否像比亚迪车机钥匙（服务 UUID / 厂商 ID / 名字 三选一） */
        fun looksLikeBydCar(name: String?, serviceUuids: Collection<UUID>?, mfrIds: Collection<Int>?): Boolean {
            if (serviceUuids?.any { it == BYD_CAR_SERVICE_UUID } == true) return true
            // ★ 3.15.67：新车机（U8 等）的第二套服务 UUID。
            if (serviceUuids?.any { it == BYD_SERVICE_UUID_NEW || it == BYD_SERVICE_UUID_NEW16 } == true) return true
            if (mfrIds?.contains(BYD_MANUFACTURER_ID) == true) return true
            val n = (name ?: "").uppercase()
            return n.contains("BYD") || n.contains("BLE3")
        }

        /**
         * ★★★ 3.15.67（仰望 U8「下发的钥匙 MAC 压根不存在」）：
         *   **从广播里取车机的「真身」MAC**。
         *
         *   实测（U8，2026-10-11 13:32 云端日志 `车机广播采样`）：
         *     raw = 020106 1106 9ECADC240EE5A9E04F54554120445942 07 FF D3 54 DA 57 FA AD 00…
         *     即：BYD 广播服务 `42594420-…` + 厂商数据 6 字节 = `D3 54 DA 57 FA AD`。
         *   Android 会把厂商数据解析成「companyId = 前 2 字节小端（0x54D3）」+「payload = 后 4 字节」，
         *   所以这里把 keyAt(i) 还原成前 2 字节、再拼上 4 字节 payload，合成 6 字节 MAC。
         *
         *   ⇒ 车机的**广播地址**是随机的、每次会变（实测同一真身出现过
         *     `02:00:00:00:00:26` / `02:00:00:00:00:27` 两个地址），但这段「真身」不变；
         *     云端下发的 `bluetoothMacAddress` 正是这个真身。
         *     **以前把它当「连接地址」用 ⇒ 永远找不到车**（用户原话：「压根就不存在」）。
         *
         *   只认携带 BYD 广播服务 UUID 的广播，避免误读别家厂商数据。取不到返回 ""。
         */
        fun mfrIdentityMac(rec: android.bluetooth.le.ScanRecord?): String {
            if (rec == null) return ""
            val hasBydSvc = rec.serviceUuids?.any { it.uuid == BYD_CAR_SERVICE_UUID } == true
            if (!hasBydSvc) return ""
            val m = rec.manufacturerSpecificData ?: return ""
            for (i in 0 until m.size()) {
                val v = m.valueAt(i) ?: continue
                if (v.size != 4) continue      // 2(companyId) + 4(payload) = 6 字节 = 一个 MAC
                val key = m.keyAt(i)
                val b = byteArrayOf(
                    (key and 0xFF).toByte(), ((key shr 8) and 0xFF).toByte(),
                    v[0], v[1], v[2], v[3]
                )
                if (b.all { it == 0.toByte() }) continue
                return b.joinToString(":") { "%02X".format(it) }
            }
            return ""
        }

        /**
         * ★★★ 3.20.77（对齐官方 L3「广播车Id/VIN 维度」）：返回 BYD 厂商数据（已按 BYD 服务 UUID 把关）
         *   的厂商 payload **完整十六进制**（小写、无分隔；即 companyId 之后的 4 字节车辆身份）。
         *
         *   ── 精确字节布局（来自本工程源码里真实抓到的车载广播 raw，已逐字节校验）──
         *   一帧 AD type 0xFF 记录形如：
         *       `07 FF D3 54 DA 57 FA AD`
         *        ├─ 07      AD 长度(=7)
         *        ├─ FF      AD type = Manufacturer Specific Data
         *        ├─ D3 54   Company ID（小端 ⇒ 0x54D3；常量 [BYD_MANUFACTURER_ID]=0x3494，见下方※注）
         *        └─ DA 57 FA AD   4 字节 **车辆身份 / 真身**（官方 L3 比对的就是这段）
         *   即：厂商数据 = `companyId(2字节) + 身份(4字节)`，总共 6 字节、**没有版本/counter/时隙等旋转字段**。
         *   （会旋转的是蓝牙**随机广播地址**，不是这段 payload —— 真身恒定，见 [mfrIdentityMac] 注释。）
         *
         *   ⇒ Android 的 `manufacturerSpecificData` 已经把 companyId 剥掉，其 `valueAt(i)` 直接就是
         *   **这 4 字节身份**（偏移 0、长度 4）。本函数原样吐出它的十六进制（例：`da57faad`）。
         *   官方 L3 的「车Id」即此 4 字节；[mfrIdentityMac] 把 companyId 拼回前 2 字节后，
         *   正好还原成 6 字节真身 MAC（02:00:00:00:00:28）—— 二者是**同一身份**，只是表示形式不同。
         *
         *   取不到（非 BYD 服务 / 无厂商数据）返回 ""。
         *
         *   ※ 注（待真机复核）：本工程常量 `BYD_MANUFACTURER_ID = 0x3494` 与上面抓到的
         *   `0x54D3` 不一致。两种可能——(a) 抓样是旧固件/旧车型，现网车用 0x3494；
         *   (b) 常量写错。无论哪种，本函数只取「companyId 之后的 4 字节身份」，
         *   与具体 companyId 取值无关，故不受该歧义影响。
         */
        fun mfrPayloadHex(rec: android.bluetooth.le.ScanRecord?): String {
            if (rec == null) return ""
            val hasBydSvc = rec.serviceUuids?.any { it.uuid == BYD_CAR_SERVICE_UUID } == true
            if (!hasBydSvc) return ""
            val m = rec.manufacturerSpecificData ?: return ""
            // ★ 不按 companyId 过滤：本工程常量 BYD_MANUFACTURER_ID=0x3494 与现网抓到的
            //   0x54D3 不一致（见下方 ※ 注），且 Android 机型的厂商数据 entry 不只一条时，
            //   先按 BYD 服务 UUID 把关（上面已完成），再取第一条非空 payload 即可，避免漏掉真车。
            for (i in 0 until m.size()) {
                val v = m.valueAt(i) ?: continue
                if (v.isEmpty()) continue
                return v.joinToString("") { "%02X".format(it) }
            }
            return ""
        }

        /**
         * 认车握手的互斥（**只管认车** —— 控车已不再建连接，见 3.20.42）。
         *
         * 规则：认车 [verifyVehicleHandshake] 用 `tryLock`，拿不到就直接跳过本轮，
         * 绝不排队；跳过零损失（下一轮 autoLearn 会再试）。
         * ⚠ 3.20.42 起本锁**不再保护控车** —— 控车全部走主长连接 [BleDirectSession]。
         */
        private val gattMutex = Mutex()

        @Volatile
        private var instance: BydBleSignClient? = null

        fun getInstance(context: Context): BydBleSignClient {
            return instance ?: synchronized(this) {
                instance ?: BydBleSignClient(context.applicationContext).also { instance = it }
            }
        }
    }

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    /** 调试页实时步骤回调：设置后，所有 writeDiag 日志会同步推到 UI（如 BleDebugActivity 的实时日志框） */
    var onStep: ((String) -> Unit)? = null

    /** 规范化 UUID：去连字符、转小写，便于模糊/精确比较 */
    private fun normUuid(u: String?): String = (u ?: "").lowercase().replace("-", "").trim()

    /**
     * 把车机真实服务/特征 UUID 推给 AppLog（导出诊断包时能看到）。
     *
     * ★★★ 3.21.76（用户 2026-11-09）：「取消日志自动保存」。这里原来还有一句
     *   `File(context.filesDir, "ble_diag.txt").appendText(...)` —— 那是一个**只写不读**的文件：
     *   全仓 grep `ble_diag` 只有这一处引用，从来没有任何代码读它、也没有任何界面展示它，
     *   但每次握手/认证都会往里追加一行，装得越久越大。
     *   现在直接删掉落盘，改由 AppLog 记（内存，导出诊断时带出）。
     */
    private fun writeDiag(text: String) {
        Log.i(TAG, text)
        // ★★★ 2026-09-26（用户报「日志里看不到蓝牙内部任何一步」）：同步进 AppLog，
        //   导出的日志就能看到握手 → 认证 → 控车的每一步。
        try {
            com.qinl.car.pub.AppLog.add("[蓝牙] " + text.trim())
        } catch (_: Throwable) {
        }
        onStep?.invoke(text)
    }

    /** ★★★ 3.16.x（2026-10-15「授权账户扫码后握手没过」根因）：
     *   createAppRndFrame(byte) 的入参不是「受理标志」，而是 empowerBluetoothKeyNo（授权蓝牙钥匙号）。
     *   参考实现 keyNoByte()：
     *     `coerceIn(empowerBluetoothKeyNo, 0, 255).toByte()` 再传给 createAppRndFrame。
     *   我们此前硬传 0 —— 车端登记的授权钥匙 keyNo≠0 时，AppRnd 帧 keyNo=0 会让车机按
     *   0 号钥匙上下文派生 carRnd，与后续用授权钥匙 dk 构造的认证帧对不上 ⇒ 2bd8 60 拒。
     *   现在改为读本机已存的 empowerBluetoothKeyNo（扫码/登录备料时写入 BLE_KEY_NO）。
     */
    private fun keyNoByte(): Byte {
        val cur = CredentialManager.get(CredentialManager.BLE_KEY_NO, "0").trim().toLongOrNull() ?: 0L
        // ★★★ 3.16.31：keyNo 只能对它被写下的那把钥匙有效。
        //   指纹对不上（换过车 / 换过钥匙 / 旧版没记指纹的脏值）→ 按 0 起手，
        //   后面的 keyState=0 自愈重试会再兜一次（BleAuthSession.keyNoCandidates）。
        val dkNow = CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim()
            .ifEmpty { CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim() }
        val fpAt = CredentialManager.get(CredentialManager.BLE_KEY_NO_FP, "").trim()
        if (fpAt.isNotEmpty() && dkNow.isNotEmpty() && !dkNow.uppercase().startsWith(fpAt.uppercase())) {
            val fpNow = dkNow.uppercase().take(8)
            writeDiag("   · keyNo 指纹不匹配（存=$fpAt 当前=$fpNow）→ 该 keyNo 不属于当前钥匙，本次按 0 起手")
            return 0
        }
        return cur.coerceIn(0L, 255L).toByte()
    }

    private fun logServices(gatt: BluetoothGatt) {
        val sb = StringBuilder()
        sb.append("=== 车机 GATT 服务/特征 (${gatt.device.address}) ===")
        gatt.services.forEach { s ->
            sb.append("\nSVC: ${s.uuid}  (${s.characteristics.size} chr)")
            s.characteristics.forEach { c ->
                val props = mutableListOf<String>()
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) props.add("R")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) props.add("W")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) props.add("WNR")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) props.add("N")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) props.add("I")
                sb.append("\n  CHR[${props.joinToString("")}] ${c.uuid}")
            }
        }
        writeDiag(sb.toString())
    }

    /** 选出的读写通道 */
    private class Channels(
        val service: BluetoothGattService,
        val send: BluetoothGattCharacteristic,
        val recv: BluetoothGattCharacteristic?
    )

    /**
     * ★ 精确挑选车控服务/特征通道，修复旧版三处缺陷：
     *   1. 旧代码用 normUuid(x).contains(sdkUuid)，当 sdkUuid 为空串时 "" 被任何串包含 → 误选第一个服务；
     *   2. 旧代码兜底 `it.characteristics.size >= 2` 属于乱选，车机根本不认；
     *   3. 未利用车机广播 UUID 兜底。
     * 新策略（严格、可诊断，绝不静默乱选）：
     *   A. 先按 native SVC/SEND/RECV 精确匹配（为空则不参与）；
     *   B. 再按公开实测的车机广播 UUID 精确匹配；
     *   C. 最后仅在"某服务同时含可写特征 + notify 特征对"时采用，并打印依据；
     *   D. 全部失败 → 返回 null 交由调用方报错（而非随便选一个）。
     */
    private fun pickChannels(gatt: BluetoothGatt): Channels? {
        // ★ 3.6.1：native 返回空时回落到内置实测常量，避免通道匹配整段失效
        val sdkSvc = normUuid(runCatching { BtJniUtils.getServiceUUID() }.getOrNull())
            .ifBlank { normUuid(BYD_CAR_SERVICE_UUID.toString()) }
        val sdkSend = normUuid(runCatching { BtJniUtils.getSendCharacteristicUUID() }.getOrNull())
            .ifBlank { normUuid(BYD_SEND_CHAR_UUID.toString()) }
        val sdkRecv = normUuid(runCatching { BtJniUtils.getReceiveCharacteristicUUID() }.getOrNull())
            .ifBlank { normUuid(BYD_RECV_CHAR_UUID.toString()) }
        val bydSvc = normUuid(BYD_CAR_SERVICE_UUID.toString())
        // ★ 3.15.67：新车机（U8 等）的第二套服务 UUID（原厂参考 SERVICE_UUID）。
        val bydSvcNew = normUuid(BYD_SERVICE_UUID_NEW.toString())
        val bydSvcNew16 = normUuid(BYD_SERVICE_UUID_NEW16.toString())
        writeDiag("── 通道匹配依据 ──")
        writeDiag("native SVC=${sdkSvc.ifBlank { "<空>" }} SEND=${sdkSend.ifBlank { "<空>" }} RECV=${sdkRecv.ifBlank { "<空>" }}")
        writeDiag("内置 BYD 广播 SVC=$bydSvc / 新车机 SVC=$bydSvcNew(+$bydSvcNew16)")

        fun matchSvc(vararg keys: String): BluetoothGattService? {
            val ks = keys.filter { it.isNotBlank() }
            if (ks.isEmpty()) return null
            return gatt.services.firstOrNull { svc ->
                val u = normUuid(svc.uuid.toString())
                ks.any { u == it || u.endsWith(it) || it.endsWith(u) }
            }
        }

        var service = matchSvc(sdkSvc, bydSvc, bydSvcNew, bydSvcNew16)
        var how = if (service != null) "UUID 精确匹配" else null

        if (service == null) {
            service = gatt.services.firstOrNull { svc ->
                val hasW = svc.characteristics.any {
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                        (it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                }
                val hasN = svc.characteristics.any {
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                        (it.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                }
                hasW && hasN
            }
            if (service != null) how = "按 WRITE+NOTIFY 特征对推断"
        }
        val svc = service
        if (svc == null) {
            writeDiag("✗ 未找到任何可用车控服务（无 SDK/内置 UUID 匹配，也无 WRITE+NOTIFY 特征对）")
            return null
        }
        writeDiag("命中服务: ${svc.uuid}  [$how]")

        fun pickChr(key: String, needProps: Int): BluetoothGattCharacteristic? {
            if (key.isNotBlank()) {
                // ★ 3.6.1：在**全车机服务范围**内精确找特征。实测 native 给出的 send/recv
                //   （42590002/42590003）与首选服务（42594420）前缀就不一样，说明它们未必挂在
                //   同一个服务节点下；只在 svc.characteristics 里找会漏。writeCharacteristic()
                //   和 getDescriptor() 都只依赖特征自身，不依赖我们挑的服务，故全局匹配安全。
                for (s in gatt.services) {
                    s.characteristics.firstOrNull {
                        val u = normUuid(it.uuid.toString())
                        u == key || u.endsWith(key) || key.endsWith(u)
                    }?.let { return it }
                }
            }
            // 回退：无精确 UUID 命中时，才在首选服务内按属性挑
            return svc.characteristics.firstOrNull { (it.properties and needProps) != 0 }
        }

        val send = pickChr(
            sdkSend,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        )
        if (send == null) {
            writeDiag("✗ 选中服务内无可写特征")
            return null
        }
        val recv = pickChr(
            sdkRecv,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
        )
        writeDiag("选中 SEND=${send.uuid}  RECV=${recv?.uuid ?: "<无 notify 特征>"}")
        return Channels(svc, send, recv)
    }

    /**
     * 智能验证并匹配该蓝牙设备是否为真正的BYD车钥匙硬件。
     * 过程：连接GATT -> 发现服务 -> 使能 notify(2902) -> 发送 AppRnd -> 验证车机是否回合法 VehicleRnd。
     * @return Result<Boolean> true 表示匹配验证通过，确认是真车钥匙！
     */
    @SuppressLint("MissingPermission")
    /**
     * 后台握手验证（只喂界面角标，不参与任何判定 —— 3.14.15 定案）。
     *
     * ★★★ 3.14.68（用户：「蓝牙控制也慢的要死」）：
     *   改为 [Mutex.tryLock] **非阻塞** —— 有控车在跑时**直接跳过本轮**，
     *   而不是排队去抢同一台车机的 GATT 连接。
     *   改之前：它和 [executeSignedCommand] 并发 `connectGatt` 同一台车机，
     *   Android BLE 栈对同设备只允许一条连接 ⇒ 控车被迫排在后台握手后面（慢 1~2 秒）。
     *   跳过零损失（角标下一轮就补上），抢连接却直接拖慢用户的操作。
     */
    suspend fun verifyVehicleHandshake(targetMac: String): Result<Boolean> {
        // ★★★ 3.20.42（用户 2026-10-28「车机只能有一条连接呀」）：
        //   主长连接已经在跑 ⇒ **绝不新建第二条**。
        //   · 已 LIVE     → 它本身就是"凭据被车机接受"的活证据，直接复用这个结论；
        //   · 连接/认证中 → 跳过本轮，别插一脚（插一脚 = 自己踢自己，车机只收一条连接）。
        //   normal 场景不会走到这里：调用方 autoLearn 只在 **MAC 未绑定**时跑，那时长连接还没启动。
        if (BleDirectSession.isLive()) {
            writeDiag("· 握手验证跳过：主长连接已 LIVE（直接复用它的状态，不新建连接）")
            return Result.success(true)
        }
        if (BleDirectSession.isRunning()) {
            writeDiag("· 握手验证跳过：主长连接正在连接/认证中（不插一脚，避免互踢）")
            return Result.failure(Exception("主长连接正在建立，跳过本轮验证"))
        }
        if (!gattMutex.tryLock()) {
            writeDiag("· 后台握手验证跳过：GATT 正被控车占用（不排队、不打扰）")
            return Result.failure(Exception("GATT 忙（控车/其他握手进行中），跳过本轮验证"))
        }
        try {
            return verifyVehicleHandshakeLocked(targetMac)
        } finally {
            gattMutex.unlock()
        }
    }

    private suspend fun verifyVehicleHandshakeLocked(targetMac: String): Result<Boolean> = withContext(Dispatchers.IO) {
        // 新老钥匙三条件（authBluetoothProtocol==1 && state==1 && dk 非空 ⇒ 新钥匙）
        val carDkForHandshake = CredentialManager.get(CredentialManager.BLE_KA_KEY).trim()
        val carProtoForHandshake = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO).trim()
        val carProtoStateForHandshake = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO_STATE).trim()
        val goLegacy = CredentialManager.explicitlyLegacy()
        writeDiag("──── 握手验证（纯 so）：authBluetoothProtocol=${carProtoForHandshake.ifEmpty { "(未知)" }} " +
            "state=${carProtoStateForHandshake.ifEmpty { "(未知)" }} dk=${if (carDkForHandshake.isEmpty()) "无" else "有"} " +
            "→ ${if (goLegacy) "老钥匙" else "新钥匙"} ────")
        if (goLegacy && LegacyBleFrames.resolveLogin(context) != null) {
            return@withContext legacyHandshakeLocked(targetMac)
        }

        val adapter = bluetoothAdapter ?: return@withContext Result.failure(Exception("蓝牙不可用"))
        if (!adapter.isEnabled) return@withContext Result.failure(Exception("蓝牙未开启"))

        return@withContext suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var isResumed = false
            var testGatt: BluetoothGatt? = null
            var authStarted = false
            var session: BleAuthSession? = null
            var rxSink: ((ByteArray) -> Unit)? = null
            val assembler = BleFrameAssembler()
            var sChar: BluetoothGattCharacteristic? = null

            fun finish(res: Result<Boolean>) {
                if (isResumed) return
                isResumed = true
                try { session?.cancel() } catch (swE: Throwable) { AppLog.swallow("ble.sign:528", swE) }
                try { handler.removeCallbacksAndMessages(null) } catch (swE: Throwable) { AppLog.swallow("ble.sign:529", swE) }
                try { testGatt?.disconnect() } catch (_: Exception) {}
                try { testGatt?.close() } catch (_: Exception) {}
                continuation.resume(res)
            }

            val timeoutRunnable = Runnable {
                finish(Result.failure(Exception("车机握手无应答(${TIMEOUT_MS / 1000}s超时)——请检查：车机是否已通电/人是否在车旁/2902 notify 是否使能。诊断已保存到日志。")))
            }
            handler.postDelayed(timeoutRunnable, TIMEOUT_MS)

            /** 握手入口：帧全部由 so 生成，原样整条写出（不切帧/不改帧/不重算校验）。 */
            fun startAuth(g: BluetoothGatt) {
                if (authStarted) return
                authStarted = true
                val io = object : BleAuthIo {
                    override fun write(frame: ByteArray) {
                        val sc = sChar ?: return
                        try {
                            sc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                            sc.value = frame
                            g.writeCharacteristic(sc)
                        } catch (swE: Throwable) { AppLog.swallow("ble.sign:551", swE) }
                    }
                    override fun attachRx(listener: (ByteArray) -> Unit) { rxSink = listener }
                    override fun detachRx() { rxSink = null }
                }
                val sess = BleAuthSession(
                    io, handler,
                    { writeDiag("   · $it") },
                    { ok, detail ->
                        if (ok) {
                            writeDiag("   ✓✓ 握手验证通过（$detail）")
                            finish(Result.success(true))
                        } else {
                            finish(Result.failure(Exception("蓝牙握手未通过：$detail")))
                        }
                    }
                )
                session = sess
                sess.start(
                    carDkForHandshake.ifEmpty { null },
                    carProtoForHandshake.toIntOrNull(),
                    carProtoStateForHandshake.toIntOrNull(),
                    (keyNoByte().toLong() and 0xFFL),
                    null, null
                )
            }

            try {
                val dev = adapter.getRemoteDevice(targetMac)
                testGatt = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            writeDiag("已连接车机 GATT: ${gatt.device.address}")
                            try { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (swE: Throwable) { AppLog.swallow("ble.sign:584", swE) }
                            gatt.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            writeDiag("车机 GATT 断开 (status=$status)")
                            finish(Result.failure(Exception("连接断开")))
                        }
                    }

                    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            finish(Result.failure(Exception("服务发现失败: $status")))
                            return
                        }
                        logServices(gatt)
                        val ch = pickChannels(gatt)
                        if (ch == null) {
                            finish(Result.failure(Exception("无匹配车控通道（已打印全部 UUID 到诊断）")))
                            return
                        }
                        sChar = ch.send
                        val r = ch.recv
                        if (r == null) {
                            writeDiag("无 notify 特征，直接开始握手")
                            startAuth(gatt)
                            return
                        }
                        gatt.setCharacteristicNotification(r, true)
                        val desc = r.getDescriptor(CLIENT_CONFIG_UUID)
                        if (desc == null) {
                            writeDiag("recv 特征无 2902 描述符，直接开始握手")
                            startAuth(gatt)
                        } else {
                            desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            writeDiag(">> 写 2902 描述符以使能 notify ...")
                            // ★ 审查报告8-2（3.26.207）：writeDescriptor=false = 没进协议栈队列，
                            //   onDescriptorWrite **永远不会回** —— 原实现忽略返回值，握手要白等
                            //   15s/45s 超时。入队失败就直接开握手（notify 没使能也能收认证应答帧的
                            //   场景不存在，但白等 45s 更糟；真失败在握手超时处会如实报）。
                            val queued = gatt.writeDescriptor(desc)
                            if (!queued) {
                                writeDiag("!! 2902 writeDescriptor 未入队（返回 false）—— 直接开始握手，不等回调")
                                startAuth(gatt)
                            }
                        }
                    }

                    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        // ★ 审查报告8-2（3.26.207）：status≠0 要**记真因**，但别 return ——
                        //   部分 ROM 回 status≠0 而 notify 实际已生效（报告实测），硬失败=白等+文案甩锅。
                        //   真没生效的情况由握手超时兜底报错。
                        if (status != 0) {
                            writeDiag("!! 2902 描述符写入 status=$status（部分 ROM 误报，notify 可能已生效）—— 照常开始握手")
                        } else {
                            writeDiag("<< 2902 描述符写入结果 status=0 —— 开始握手")
                        }
                        startAuth(gatt)
                    }

                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val data = characteristic.value ?: return
                        writeDiag("<< 原始帧 ${data.size}B: " + data.take(64).joinToString("") { "%02x".format(it) } + if (data.size > 64) "…" else "")
                        // 拼帧 → 16B payload → 整块喂 so（认证会话消费）
                        val sink = rxSink ?: return
                        for (p in assembler.feed(data)) sink(p)
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                finish(Result.failure(t))
            }
        }
    }

    // ★★★ 3.14.125（方案二瘦身）：删除已停用的 probeConnectionRssi（连接态 RSSI 探测）——
    //   3.14.124「判定期零连接」后它已无任何调用者，属死代码。判定期一律走广播 RSSI。

    /**
     * 向车机下发控制指令 —— **唯一通道 = 主长连接 [BleDirectSession]**。
     *
     * ## ★★★ 3.20.42（用户 2026-10-28 定案：「车机只能有一条连接呀」）
     *
     * 车机（尤其老钥匙）**只接受一条 BLE 连接**：第二条连上 = 把其中一条踢掉（`status=8`）。
     * 所以本方法**不再新建任何连接**，只做三件事：
     *   ① 长连接没在跑 → 把它起起来（[BleDirectSession.ensureStarted]，幂等）；
     *   ② 没 LIVE → 掐掉退避催它重连（[BleDirectSession.nudgeReconnect]），等它到 LIVE；
     *   ③ LIVE → 往这条连接写帧（`sendCommandNoWait`，只发送不等回执）。
     *
     * ## 删掉的是什么（不是"兜底被砍了"，是 bug 根源被拿掉）
     * 3.16.69 之前的主路径是「每次控车新建一条 GATT + 完整认证」。3.16.69 建了长连接类以后，
     * 3.16.78 只把方向改成"能复用就复用"，**旧的一次性会话路径没拆**，还留着"复用失败就新建"
     * 这道口子（原第③段 `gattMutex.withLock { executeSignedCommandLocked }`）。
     * 而 3.16.78 同时删掉了 `yieldToExternal()` 让路机制 ⇒ 长连接卡住（例如 MTU 不回调）
     * 时自动解锁会从这个口子再开一条连接，两条连接互不知道对方存在，把彼此踢死。
     * 实证 diag-20261028-105051（3.20.41 / 8 分钟）：长连接建连 28 次全卡 MTU，
     * 自动解锁另有 4 次新建连接（10:44:22 / 10:47:03 / 10:48:56 / 10:50:34），
     * 每次 ~7s 被车机踢掉，4 次自动解锁全失败。
     *
     * ⇒ 现在只有一条连接的失败方式：**如实报"长连接未就绪，未发送"**，由调用方转云端通道。
     *   判据仍然是「帧有没有交给蓝牙栈」（[BleDirectSession.sendCommandNoWait] 的返回值）。
     */
    @SuppressLint("MissingPermission")
    suspend fun executeSignedCommand(
        targetMac: String,
        cmdCode: Int,
        /**
         * ★ 3.24.42：**等认证成功再发**（默认 false = 老行为：固定 6 秒窗口）。
         *   桌面小组件 / 锁屏卡 / 主界面手动点按 传 true；
         *   自动解锁、联动链、门把手不传 —— 它们等不到就该立刻转云端。
         */
        awaitAuth: Boolean = false,
    ): Result<String> {
        val tag = "[签名] cmd=0x%02x".format(cmdCode and 0xFF)
        /* ★★★ sim 虚拟写帧（模拟器巡检专用，见 [SimSignals]）：自动解锁主链非 LIVE 时
           走的就是本方法，模拟器上长连接起不来 ⇒ 必须在 ensureStarted 之前拦截伪造。 */
        run {
            val fo = SimSignals.frameOk()
            if (fo != 0) {
                val d = SimSignals.frameDelayMs()
                if (d > 0) kotlinx.coroutines.delay(d)
                com.qinl.car.pub.AppLog.add("$tag (sim) 模拟签名指令 → " + if (fo == 1) "成功" else "失败")
                return if (fo == 1) Result.success("已发出（sim·不等回执）")
                else Result.failure(Exception("(sim) 模拟写帧失败"))
            }
        }
        // ① 主长连接是唯一通道：没在跑就起起来（MAC 未绑定时它自己起不来，下面会如实失败）。
        try {
            BleDirectSession.ensureStarted(context)
        } catch (_: Throwable) {
        }
        // 目标 MAC 只用来核对「这条唯一连接指向的车机」是不是调用方想要的那台。
        // 不一致就以长连接为准（它才是真正握着车机那一条连接的对象），并留痕便于排查。
        val liveMac = BleDirectSession.currentMac()
        if (targetMac.isNotEmpty() && liveMac.isNotEmpty() && !liveMac.equals(targetMac, ignoreCase = true)) {
            com.qinl.car.pub.AppLog.add(
                "$tag ⚠ 传入 MAC=$targetMac 与长连接实际 MAC=$liveMac 不一致 → 以长连接为准（车机只允许一条连接）"
            )
        }

        // ② 等它到 LIVE（覆盖"退避中 / 正在重连"，催一把把退避掐掉）。
        //
        //   ★★★ 3.21.32：这里加**等待耗时埋点**。现场最典型的失败是「判定已经成立、
        //   链路还没起来」（客户截图：信号 -71dBm、走近判定成功、报"长连接未就绪"）。
        //   慢就慢在等这一步 —— 但到底是等了 200ms 还是等满 6000ms 才失败，日志里看不出来。
        //   现在等超过 500ms 就单独记一行，直接用来看「判定到发帧」的真实延迟分布。
        val waitT0 = System.currentTimeMillis()
        val liveOk = if (awaitAuth) {
            /* ★★★ 3.26.84（用户 2026-11-27「蓝牙有没有认证、有没有数据，我们现在不是能明确知道嘛，
               为什么还要试」）—— **按状态分流，不做无脑等待**：
                 · 已认证（LIVE）      ⇒ 0 等待，立刻写帧；
                 · 正在握手            ⇒ 给"这一轮跑完"的短窗口 1.5s（不是 45s，也不是 4s 盲等）；
                 · 其余（IDLE/退避/让路/车不在）⇒ **立刻返回失败，调用方转云端**，一秒都不耗。 */
            when {
                BleDirectSession.isLive() -> true
                BleDirectSession.isHandshaking() -> {
                    com.qinl.car.pub.AppLog.add(
                        "$tag 手动指令：链路正在握手（${BleDirectSession.statusText()}）→ " +
                            "只等这一轮跑完（最多 1.5s）"
                    )
                    BleDirectSession.awaitLiveForSend(1_500L)
                }
                else -> {
                    com.qinl.car.pub.AppLog.add(
                        "$tag 手动指令：链路未认证且不在握手（${BleDirectSession.statusText()}）→ " +
                            "不等待，直接走云端"
                    )
                    false
                }
            }
        } else {
            awaitDirectLive(tag, DIRECT_READY_WAIT_MS)
        }
        val waitedMs = System.currentTimeMillis() - waitT0
        if (waitedMs >= 500L) {
            com.qinl.car.pub.AppLog.add(
                "$tag ⏱ 等链路 %.1fs → %s".format(
                    waitedMs / 1000.0, if (liveOk) "LIVE，继续写帧" else "未就绪，本次放弃"
                )
            )
        }
        if (!liveOk) {
            val why = "蓝牙长连接未就绪（${BleDirectSession.statusText()}）→ 本次未发送，不另开连接"
            com.qinl.car.pub.AppLog.add("$tag $why")
            return Result.failure(Exception(why))
        }

        // ③ 只写帧，不等回执。
        val first = BleDirectSession.sendCommandNoWait(cmdCode)
        if (first.isSuccess) return Result.success("已发出（不等回执）")

        // 写帧失败 = 这条连接刚断（`writeFrame` 拿不到 gatt/通道）。
        // 正确处理是**等它自己重连**再补发一次 —— 不是旁边再开一条连接。
        val err1 = first.exceptionOrNull()?.message ?: "未知"
        com.qinl.car.pub.AppLog.add("$tag 写帧失败（$err1）→ 等长连接重连后补发一次（仍为同一条连接）")
        if (awaitAuth) {
            // 手动链路：重连补发同样按状态等（不是拍 4 秒），认证判死才放弃
            // ★ 3.26.84：补发窗口 15s → 3s —— 帧都写不出去说明这条链刚断，
            //   15 秒的等待只会让按钮继续装死；3 秒内重连不上就交给云端。
            if (BleDirectSession.awaitLiveForSend(3_000L)) {
                val second = BleDirectSession.sendCommandNoWait(cmdCode)
                if (second.isSuccess) return Result.success("已发出（不等回执·重连后补发）")
                val err2 = second.exceptionOrNull()?.message ?: "未知"
                com.qinl.car.pub.AppLog.add("$tag 重连后补发仍失败（$err2）")
            }
            return Result.failure(Exception("蓝牙写帧失败（$err1），重连补发未成功"))
        }
        if (awaitDirectLive("$tag 重连补发", RETRY_AFTER_DROP_WAIT_MS)) {
            val second = BleDirectSession.sendCommandNoWait(cmdCode)
            if (second.isSuccess) return Result.success("已发出（不等回执·重连后补发）")
            val err2 = second.exceptionOrNull()?.message ?: "未知"
            return Result.failure(Exception("蓝牙长连接写帧失败：$err2（不另开连接）"))
        }
        return Result.failure(
            Exception(
                "蓝牙长连接已断开且 ${RETRY_AFTER_DROP_WAIT_MS / 1000}s 内未重连成功" +
                    "（${BleDirectSession.statusText()}）→ 本次未发送"
            )
        )
    }

    /**
     * 等主长连接进入 LIVE；等待前先 [BleDirectSession.nudgeReconnect] 掐掉退避。
     * 只观察、不建连、不打断正在进行的握手（`nudgeReconnect` 自己会跳过 CONNECTING/AUTHING）。
     */
    private suspend fun awaitDirectLive(tag: String, timeoutMs: Long): Boolean {
        if (BleDirectSession.isLive()) {
            com.qinl.car.pub.AppLog.add("$tag 长连接 LIVE → 写帧（唯一连接，不新建）")
            return true
        }
        com.qinl.car.pub.AppLog.add("$tag 长连接非 LIVE（${BleDirectSession.statusText()}）→ 催重连并等 ${timeoutMs}ms")
        BleDirectSession.nudgeReconnect(tag)
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (BleDirectSession.isLive()) {
                com.qinl.car.pub.AppLog.add("$tag 长连接已 LIVE → 写帧（唯一连接，不新建）")
                return true
            }
            delay(120L)
        }
        return BleDirectSession.isLive()
    }

    // ★ 3.24.42：原「阶梯等待 4/6/8 秒」已删除 —— 按秒数猜认证要多久是错的方向。
    //   现在靠链路自己的状态退出（见 BleDirectSession.awaitLiveForSend）。

    // ══════════════════════════════════════════════════════════════════════════
    // 老钥匙（legacy）**认车握手** —— 只做一件事：密码学证明「本机凭据能握上这台车机」。
    //
    //   ★★★ 3.20.42（用户 2026-10-28「车机只能有一条连接呀」）：
    //     本段以前兼「老钥匙控车」（握手完再新建一条 GATT 发控制帧）。控车已全部收敛到
    //     主长连接 BleDirectSession，这里**只剩认车一种用途**，且仅在 MAC 未绑定
    //     （= 主长连接根本还没启动）时由 autoLearn 调一次 ⇒ 不可能与主连接并存。
    //     ⚠ 禁止再从这里发任何控制帧 —— 那正是「两条连接互踢」的来源。
    // ══════════════════════════════════════════════════════════════════════════

    /** 只跑握手、不发控制帧 —— 供「发现疑似车钥匙」的密码学验证用。 */
    private suspend fun legacyHandshakeLocked(targetMac: String): Result<Boolean> =
        if (legacyHandshakeOnce(targetMac).isSuccess) Result.success(true)
        else Result.failure(Exception("蓝牙握手未通过"))

    @SuppressLint("MissingPermission")
    private suspend fun legacyHandshakeOnce(targetMac: String): Result<String> =
        withContext(Dispatchers.IO) {
            val loginC = LegacyBleFrames.resolveLoginCandidates()
                ?: return@withContext Result.failure(Exception("本机没有蓝牙钥匙材料（未扫码授权，也没手填账号密码），蓝牙链路不可用"))
            val uidCands = loginC.first
            val pwdHex = LegacyBleFrames.hexOf(loginC.second)
            val adapter = bluetoothAdapter ?: return@withContext Result.failure(Exception("蓝牙不可用"))
            if (!adapter.isEnabled) return@withContext Result.failure(Exception("手机蓝牙未开启"))
            if (targetMac.isEmpty()) return@withContext Result.failure(Exception("未配置目标车机蓝牙 MAC 地址"))

            writeDiag("═══ 老钥匙认车握手（纯 so，只握手不控车）═══")
            writeDiag("   · uid 候选（${uidCands.size} 个，认证被拒自动换）= ${uidCands.joinToString(" | ")}")
            writeDiag("   · pwd=${pwdHex.take(8)}…（hex ${pwdHex.length}）")

            var lastDetail = "未执行"
            uidCands.forEachIndexed { idx, uid11 ->
                if (idx > 0) writeDiag("   · 换 uid 候选 #${idx + 1}/${uidCands.size} = $uid11 重新握手")
                val r = legacyAttemptHandshakeOnce(adapter, targetMac, uid11, pwdHex)
                if (r.isSuccess) return@withContext r
                lastDetail = r.exceptionOrNull()?.message ?: "未知"
                writeDiag("   ✗ uid=$uid11 本轮失败：$lastDetail")
            }
            // ★★★ 3.16.13（用户 2026-10-16「部分用户扫码无法使用蓝牙」）：
            //   所有 uid 候选都被车机**明确拒掉**（认证帧 code=40/41、isUserInfoAuthPass=0）
            //   —— 这是「凭据不被车机认可」，不是链路故障。典型人群 = **授权账户**
            //   （非车主本人账号：云端挖到的手机号/密码与车机认的车主号对不上）。
            //   这类用户**唯一有效出路 = 扫码授权**（扫码下发的 shared_bt_phone / shared_bt_password
            //   才是车机认的那一份）。所以把失败文案写成**可执行的下一步**，并带「重新扫码」
            //   这个关键词 —— 前端 onBle 命中它会自动弹出扫码窗，用户不用自己去账户页翻入口。
            val authRejected = lastDetail.contains("isUserInfoAuthPass") ||
                lastDetail.contains("认证") ||
                Regex("code=4[01]").containsMatchIn(lastDetail) ||
                lastDetail.contains("凭据")
            return@withContext Result.failure(
                Exception(
                    if (authRejected)
                        "老钥匙蓝牙握手失败：车机拒绝了本机凭据（uid/密码不被认可，常见于「授权账号」）" +
                            " —— 请点「扫码授权钥匙」重新扫码授权（授权账号请让**车主本人**用他的比亚迪账号扫）"
                    else "老钥匙蓝牙握手失败：$lastDetail"
                )
            )
        }

    /**
     * 老钥匙单轮**握手**（一条临时 GATT 会话，握手完立刻断）。
     *
     * ⚠ 只用于「认车」（MAC 未绑定时的一次性绑定动作）；控车一律走主长连接。
     *   认车这一刻主长连接还没启动（BleDirectSession.start 需要已绑定的 MAC），
     *   所以这条临时连接不存在“和主连接抢车机”的问题。
     */
    @SuppressLint("MissingPermission")
    private suspend fun legacyAttemptHandshakeOnce(
        adapter: BluetoothAdapter,
        targetMac: String,
        uid11: String,
        pwdHex: String,
    ): Result<String> = suspendCancellableCoroutine { cont ->
        val h = Handler(Looper.getMainLooper())
        val timeoutMs = 15000L
        var gatt: BluetoothGatt? = null
        var resumed = false
        var session: BleAuthSession? = null
        var rxSink: ((ByteArray) -> Unit)? = null
        val assembler = BleFrameAssembler()
        var writeCh: BluetoothGattCharacteristic? = null
        var writing = false
        val writeQueue = ArrayDeque<Pair<ByteArray, String>>()

        fun fin(r: Result<String>) {
            if (resumed) return
            resumed = true
            try { session?.cancel() } catch (swE: Throwable) { AppLog.swallow("ble.sign:899", swE) }
            try { h.removeCallbacksAndMessages(null) } catch (swE: Throwable) { AppLog.swallow("ble.sign:900", swE) }
            try { gatt?.disconnect() } catch (swE: Throwable) { AppLog.swallow("ble.sign:901", swE) }
            try { gatt?.close() } catch (swE: Throwable) { AppLog.swallow("ble.sign:902", swE) }
            cont.resume(r)
        }

        /** 写一笔等 40ms 再写下一笔（NO_RESPONSE 不保证回调；官方相邻帧间隔 <1ms，40ms 是安全余量）。 */
        fun pumpWrites() {
            if (resumed || writing) return
            val g = gatt ?: return
            val c = writeCh ?: return
            val job = writeQueue.removeFirstOrNull() ?: return
            writing = true
            val (fr, tag) = job
            val ok = try {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                c.value = fr
                g.writeCharacteristic(c)
            } catch (t: Throwable) {
                writeDiag("   ⚠ 写帧异常：${t.javaClass.simpleName}: ${t.message}")
                false
            }
            writeDiag(">> $tag ${fr.size}B ${LegacyBleFrames.hexOf(fr)}" + if (!ok) " ⚠write=false" else "")
            h.postDelayed({ if (!resumed) { writing = false; pumpWrites() } }, 40)
        }

        fun wr(fr: ByteArray, tag: String) {
            writeQueue.addLast(fr to tag)
            pumpWrites()
        }

        fun startAuth(g: BluetoothGatt) {
            val io = object : BleAuthIo {
                override fun write(frame: ByteArray) { wr(frame, "认证帧(so)") }
                override fun attachRx(listener: (ByteArray) -> Unit) { rxSink = listener }
                override fun detachRx() { rxSink = null }
            }
            val sess = BleAuthSession(
                io, h,
                { writeDiag("   · $it") },
                { ok, detail ->
                    if (ok) {
                        writeDiag("   ✓✓ 握手通过（$detail）")
                        fin(Result.success("握手通过"))
                    } else {
                        fin(Result.failure(Exception("蓝牙握手未通过：$detail")))
                    }
                }
            )
            session = sess
            sess.start(null, null, null, null, uid11, pwdHex)
        }

        val timeoutRunnable = Runnable {
            fin(Result.failure(Exception("蓝牙握手超时（${timeoutMs / 1000}s）")))
        }
        h.postDelayed(timeoutRunnable, timeoutMs)

        try {
            val dev = adapter.getRemoteDevice(targetMac)
            gatt = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        writeDiag("已连接车机 GATT：${g.device.address}")
                        g.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        writeDiag("车机 GATT 断开 (status=$status)")
                        fin(Result.failure(Exception("连接断开（蓝牙握手）")))
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        fin(Result.failure(Exception("服务发现失败：$status")))
                        return
                    }
                    logServices(g)
                    val ch = pickChannels(g)
                    if (ch == null) {
                        fin(Result.failure(Exception("无匹配车控通道（蓝牙握手）")))
                        return
                    }
                    writeCh = ch.send
                    val r = ch.recv
                    if (r == null) {
                        writeDiag("   · 无 notify 特征，直接开始握手")
                        startAuth(g)
                        return
                    }
                    g.setCharacteristicNotification(r, true)
                    val desc = r.getDescriptor(CLIENT_CONFIG_UUID)
                    if (desc == null) {
                        writeDiag("   · recv 无 2902，直接开始握手")
                        startAuth(g)
                    } else {
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        writeDiag(">> 写 2902 描述符以使能 notify ...")
                        // ★ 审查报告8-2（3.26.207）：同上 —— 未入队(false)时回调永不回，直接握手不等
                        val queued = g.writeDescriptor(desc)
                        if (!queued) {
                            writeDiag("   · 2902 writeDescriptor 未入队 —— 直接开始握手")
                            startAuth(g)
                        }
                    }
                }

                override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    // ★ 审查报告8-2（3.26.207）：同上 —— status≠0 记真因但照常握手（部分 ROM 误报）。
                    if (status != 0) {
                        writeDiag("   · 2902 写入 status=$status（部分 ROM 误报）—— 照常开始握手")
                    } else {
                        writeDiag("<< 2902 写入结果 status=0 —— 开始握手")
                    }
                    startAuth(g)
                }

                override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    val d = characteristic.value ?: return
                    writeDiag("<< 车机下行 ${d.size}B ${LegacyBleFrames.hexOf(d)}")
                    // 只喂认证会话；认车阶段不解析、不发任何控制帧。
                    val sink = rxSink ?: return
                    for (p in assembler.feed(d)) sink(p)
                }
            }, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            fin(Result.failure(t))
        }
    }

}
