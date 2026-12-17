package com.qinl.car.pub.cloud

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.bluetooth.BydBleKeyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * ★★★ 扫码授权（App 内闭环）★★★
 *
 * 用户 2026-09-26 指示：
 *   「如果你云端做不到自动扫码的话那就没必要把扫码搭载到服务器了。搭载到 apk 里面。
 *     用户点开始连接的时候会出一个授权的窗口让用户自己授权。就可以了呀。
 *     整个蓝牙数据不走云端。」
 *
 * 本对象就是这条链路的执行者 —— **全在手机本地跑**，只跟比亚迪官方服务器通信
 * （createQrCode / getQRCodeStatus / getToken / getWatchBlueInfo），
 * 不经过用户自己的服务器，控车蓝牙链路更是纯本地。
 *
 * 时序（与官方协议一致）：
 *   ① 校时 getServerCurrentTime
 *   ② 出码 createQrCode → uuid
 *   ③ 展示二维码 = "watchQRCode://yangwang=SEC_PRE" + uuid
 *   ④ 轮询 getQRCodeStatus，直到 appChannel 非空（= 官方 App 已点确认）
 *   ⑤ getToken(uuid) → signToken / encryToken（会话）
 *   ⑥ getWatchBlueInfo → **真实 dk**
 *   ⑦ 落盘（dk 写 BLE_KA_KEY → 本地 BLE3 链路立刻用上真钥匙）+ 会话托管（以后免再扫）
 *
 * 会话落盘后，之后每次「开始连接」只需静默跑 ⑤⑥（[refreshSilently]），
 * 只有在会话失效时才需要再弹一次授权窗口。
 */
object WatchQrService {

    private const val TAG = "WatchQrService"

    /** 二维码内容前缀（协议实测标定）。 */
    const val QR_PREFIX = "watchQRCode://yangwang=SEC_PRE"

    /** 扫码会话落盘键（存 EncryptedSharedPreferences，加密）。 */
    const val SESSION_KEY = "ble_watch_session"

    private const val POLL_MS = 2500L
    private const val ROUND_SECS = 110L
    private const val MAX_ROUNDS = 6

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    @Volatile private var running = false

    /** 事件回调（JSON 字符串，由 WebBridge 转发给界面）。 */
    @Volatile var onEvent: ((String) -> Unit)? = null

    /** ★ 3.15.111：本次扫码解析出的 vehicleBasic 三件套（sessionJson 落盘用）。 */
    @Volatile private var lastBasic = JSONObject()

    fun isRunning(): Boolean = running

    /**
     * 本次启动的代次。旧流程退出时**只有代次还相等**才允许把 [running] 翻假 ——
     * 否则「取消 → 立刻重启」这种连招里，旧 job 的 finally 会把**新**流程的 running 抹掉，
     * 于是下一次点按钮又变成"重新启动"，多趟流程互相踩。
     */
    @Volatile private var gen = 0

    fun cancel() {
        running = false
        gen++                     // ★ 3.16.3：作废当前代次，旧 job 的 finally 不再动 running
        job?.cancel()
        job = null
        AppLog.add("[扫码] 用户取消了授权")
    }

    /**
     * 启动一次扫码授权。
     *
     * ★★★ 3.16.3 修（用户 2026-10-16「安卓11为什么弹不出扫码」）：
     *   旧实现第一行是 `if (running) return` —— **静默丢弃**。只要上一次流程卡在某个
     *   网络 await 上没退出（弱网 / 出码请求挂住时很常见），[running] 就一直是 true，
     *   此后无论点多少次「扫码授权钥匙」都走这条 return：授权弹层能打开、但一张码都不出，
     *   用户看到的现象正是「弹不出扫码」，而且**只能靠杀进程恢复**。
     *   现在改成**强制重启**：作废旧代次 → 停掉旧 job → 开一趟新的。
     *   扫码是幂等操作（重新出码没有任何副作用），抢跑远好于静默卡死。
     */
    @Synchronized
    fun start(context: Context) {
        if (running) {
            AppLog.add("[扫码] 上一次流程仍在跑（出码请求疑似卡住）→ 强制重启一趟")
            gen++
            try { job?.cancel() } catch (_: Throwable) {}
            job = null
        }
        running = true
        val myGen = ++gen
        job = scope.launch {
            try {
                flow(context.applicationContext)
            } catch (t: Throwable) {
                if (myGen == gen) fail("扫码流程异常：" + (t.message ?: t.javaClass.simpleName))
            } finally {
                if (myGen == gen) running = false   // ★ 只认自己那一代，别把新流程的状态抹掉
            }
        }
    }

    // ───────────────────────── 事件 ─────────────────────────

    private fun emit(
        phase: String, qr: String? = null, msg: String? = null,
        ver: Int = 0, dkFp: String? = null, family: String? = null,
        /** ★ 3.24.22：老钥匙 uid11 用的车主手机号（空 = 没挖到，界面据此弹补填）。 */
        phone: String? = null,
    ) {
        val o = JSONObject()
        try {
            o.put("phase", phase)
            if (!qr.isNullOrEmpty()) o.put("qr", qr)
            if (!msg.isNullOrEmpty()) o.put("msg", msg)
            if (ver > 0) o.put("ver", ver)
            if (!dkFp.isNullOrEmpty()) o.put("dkFp", dkFp)
            // ★★★ 3.14.107：协议族（"dk" / "legacy"）——界面据此告诉用户走哪种方案
            if (!family.isNullOrEmpty()) o.put("family", family)
            // ★ 3.24.22：只有"拿到了"才带字段；空串也照实带，前端才能区分"没这个字段"和"没挖到"
            if (phone != null) o.put("phone", phone)
            onEvent?.invoke(o.toString())
        } catch (_: Throwable) {
        }
    }

    private fun log(s: String) {
        AppLog.add("[扫码] " + s)
        emit("log", msg = s)
    }

    private fun fail(s: String) {
        AppLog.add("[扫码] ✗ " + s)
        emit("fail", msg = s)
    }

    private fun fp(s: String): String =
        if (s.length <= 10) "len=${s.length}" else "${s.take(6)}…${s.takeLast(4)}(${s.length}字符)"

    // ───────────────────────── 主流程 ─────────────────────────

    private suspend fun flow(ctx: Context) {
        emit("init", msg = "正在准备加密通道…")
        WatchChan.init(ctx)
        if (!WatchChan.isReady) {
            fail("加密通道不可用：" + WatchChan.lastError)
            return
        }
        val self = WatchChan.selftest(ctx)
        if (self.isNotEmpty()) {
            fail("通道自检未通过（实现与实测向量不一致，请把日志反馈给作者（your@email.com））：\n" + self)
            return
        }
        log("加密通道自检通过 ✓")

        for (ver in 1..MAX_ROUNDS) {
            if (!running) return
            val c = WatchApiClient()
            try {
                c.serverTime()
            } catch (t: Throwable) {
                log("校时失败（继续）：" + t.message)
            }

            val info = try {
                c.createQrCode()
            } catch (t: Throwable) {
                log("第 $ver 轮出码失败：" + t.message)
                delay(3000)
                continue
            }
            val uuid = info.optString("uuid", "")
            if (uuid.isEmpty()) {
                log("第 $ver 轮没有 uuid：" + info.toString().take(160))
                delay(3000)
                continue
            }

            val qrText = QR_PREFIX + uuid
            val png = try {
                qrPngB64(qrText)
            } catch (t: Throwable) {
                log("二维码渲染失败：" + t.message)
                null
            }
            emit(
                "qr", qr = png, ver = ver,
                msg = "请用「比亚迪官方 App」扫这张码完成授权"
            )
            log("第 $ver 轮出码成功 uuid=${uuid.take(16)}…")

            // ── 轮询等确认：判据 = appChannel 非空（与服务器脚本一致）
            val t0 = System.currentTimeMillis()
            var lastCs = ""
            var confirmed = false
            while (System.currentTimeMillis() - t0 < ROUND_SECS * 1000L) {
                if (!running) return
                val s = try {
                    c.qrCodeStatus(uuid)
                } catch (t: Throwable) {
                    log("轮询异常：" + t.message)
                    delay(POLL_MS)
                    continue
                }
                val cs = s.optString("codeStatus", "")
                if (cs.isNotEmpty() && cs != lastCs) {
                    lastCs = cs
                    log("状态 codeStatus=$cs")
                }
                if (!c.appChannel.isNullOrEmpty()) {
                    confirmed = true
                    break
                }
                delay(POLL_MS)
            }
            if (!confirmed) {
                log("第 $ver 轮二维码超时/过期，自动换新码…")
                continue
            }

            emit("confirm", msg = "已确认，正在换取蓝牙钥匙…")
            log("★ 官方 App 已确认 appChannel=${c.appChannel}")

            // ── 换 token（重试 3 次）
            var tokenOk = false
            for (attempt in 1..3) {
                try {
                    c.getToken(uuid)
                    tokenOk = true
                    break
                } catch (t: Throwable) {
                    log("换 token 第 $attempt 次失败：" + t.message)
                    delay(2000)
                }
            }
            if (!tokenOk) {
                log("换 token 连续失败，重新出码")
                continue
            }
            log("token 就绪 signToken=${fp(c.signToken ?: "")} encryToken=${fp(c.encryToken ?: "")}")

            // ── 取钥匙材料（重试 3 次）
            //   ★ 3.14.107：成功判据从「拿到 dk」放宽为「拿到**任一**协议族的材料」——
            //   老钥匙车没有 dk 是**正常的**，不能再当成失败（见 fetchKeyMaterial 注释）。
            var bi: JSONObject? = null
            for (attempt in 1..3) {
                try {
                    bi = fetchKeyMaterial(c)
                    if (bi != null && bi.optString("family", "").isNotEmpty()) break
                } catch (t: Throwable) {
                    log("取钥匙第 $attempt 次失败：" + t.message)
                }
                delay(2000)
            }
            if (bi == null) {
                fail(
                    "已确认授权，但云端没给任何钥匙材料：既没有 dk（DK 新钥匙），" +
                        "也没有蓝牙密码（老钥匙）。\n" +
                        "① 若这台车已经绑过蓝牙钥匙 → 请把日志反馈给作者（your@email.com）（两个端点的原始返回已记录在日志里）；\n" +
                        "② 若还没绑过 → 先到「比亚迪官方 App」里把蓝牙钥匙开通 / 绑定一次，再回来扫码。"
                )
                return
            }
            val dk = bi.optString("dk", "")
            val fam = bi.optString("family", "dk")
            val famCn = if (fam == "dk") "DK 新钥匙" else "老钥匙（legacy）"

            saveKey(c, bi, dk)
            val fpDk = if (dk.isNotEmpty()) fp(dk) else ""
            log(
                "★★ 授权完成：本车协议族 = $famCn" +
                    if (dk.isEmpty()) "（没有 dk，属正常 —— 老钥匙车走蓝牙密码认证）" else " dk 指纹=$fpDk"
            )
            emit(
                "ok", dkFp = fpDk, family = fam,
                // ★ 3.24.22：把最终可用的车主手机号一起给前端 —— 空了就在授权弹层里
                //   让用户手填（老钥匙 uid11 只认手机号，superId 切片必 code=40）。
                phone = runCatching {
                    com.qinl.car.pub.bluetooth.LegacyBleFrames.watchPhone()
                }.getOrDefault(""),
                msg = "授权成功：你的车是「$famCn」，蓝牙解锁会走对应方案"
            )
            return
        }

        fail("连续 $MAX_ROUNDS 轮二维码都没有被确认。请确认：用**比亚迪官方 App** 扫码，并在手机上点了「确认」。")
    }

    // ───────────────────────── 落盘 ─────────────────────────

    /**
     * ★ 3.14.21 拿钥匙主通道修复：
     *   官方表 App 流程 = getToken → **getVehicleInfo**，dk 随响应里 watchBlueToothKeyStatInfo 下发
     *   （【实证】dk/keyNo 只随 VehicleInfo 下发，没有独立激活流程）。
     *   旧实现只调 getWatchBlueInfo —— 对从未绑定过手表钥匙的新账号，云端只回空授权状态体
     *   （empowerControlDriving:false、dk 空）→「云端返回的钥匙为空」。
     *   现改为：先走 getVehicleInfo 主通道；拿不到再兜底老的 getWatchBlueInfo
     *   （对有历史绑定记录的账号仍有效，兼容用户这类老会话）。
     */
    /**
     * ★★★ 3.14.107：**双协议族识别** —— 老钥匙用户「扫码永远失败」的根因修复。
     *
     * 现象（用户实拍截图）：官方 App 已经点了「确认授权」，本机却报
     *   `✗ 云端返回的钥匙为空（原始：{"teleoperateDrivingConfig":2,"empowerControlDriving":1…）`
     *
     * 根因：老钥匙（legacy）车的云端**根本不下发 dk** —— dk 是 DK 新钥匙协议的产物，
     *   老钥匙靠的是 `blueToothPassword`（官方口径 shared_bt_password）+ 手机号前 11 位。
     *   而本方法原来只认 `watchBlueToothKeyStatInfo.dk`：老钥匙车这一段必然是空，
     *   兜底 watchBlueInfo 也拿不到 dk ⇒ 主流程 `if (dk.isEmpty()) fail(...)` 把
     *   「老钥匙车本来就没有 dk」硬判成了失败 ⇒ **所有老钥匙用户 100% 卡死在这一步**。
     *
     * 现在：**两个端点都取、字段按任意层级深搜、按有无材料判协议族** ——
     *   · 有 dk                              ⇒ family=dk     （DK 新钥匙：走 createAuth*Frame）
     *   · 无 dk 但有 blueToothPassword        ⇒ family=legacy （老钥匙：走 uid11 + CRC 那条）
     *   · 无 dk 但 authBluetoothProtocol == 0 ⇒ family=legacy
     *   · 三样都没有                          ⇒ null（真失败，交给主流程报明确原因 + 留原始返回）
     */
    private fun fetchKeyMaterial(c: WatchApiClient): JSONObject? {
        // 云端各端点 / 各车型的包装层不一致（有的包在 watchBlueToothKeyStatInfo 里、
        // 有的直接摊平在顶层），所以统一按「任意层级找键」取值。
        fun deepStr(o: Any?, keys: Array<String>): String {
            val hit = LinkedHashSet<String>()
            fun walk(x: Any?, depth: Int) {
                if (x == null || depth > 6) return
                when (x) {
                    is JSONObject -> {
                        for (k in keys) {
                            val s = x.optString(k, "")
                            if (s.isNotEmpty() && s != "null" && s != "0") hit.add(s)
                            else if (k.startsWith("auth") || k.contains("Protocol")) {
                                // 协议族允许是 0（老钥匙）—— 上面那条会把 0 滤掉，这里补回
                                if (x.has(k) && s.isNotEmpty()) hit.add(s)
                            }
                        }
                        for (k in x.keys()) walk(x.opt(k), depth + 1)
                    }
                    is org.json.JSONArray -> for (i in 0 until x.length()) walk(x.opt(i), depth + 1)
                }
            }
            walk(o, 0)
            return hit.firstOrNull().orEmpty()
        }

        // ★ 3.16（用户「车辆型号没有获取到」）：车型挖不到时，把 vehicleInfo/watchBlueInfo
        //   响应的**完整键名树**（只键路径、不含值，避免 vin/dk 明文外泄）打进日志，
        //   下次扫码即可按真名补 MODEL_KEYS。注意：watch 域 getVehicleInfo 很可能根本不
        //   下发车型字段（VehicleInfo 模型铁证：只有 vin/phoneNumber/蓝牙钥匙统计/
        //   vehicleBasic{autoType,energyType,tboxVersion}/vehicleConfig，无车型）—— 若键名
        //   树里确实没有车型键，说明车型只能走账户线 getAllListByUserId，扫码线天生没有。
        fun keyTree(o: Any?, depth: Int, sb: StringBuilder, prefix: String) {
            if (o == null || depth > 5) return
            when (o) {
                is JSONObject -> for (k in o.keys()) {
                    val path = if (prefix.isEmpty()) k else "$prefix.$k"
                    sb.append(path).append(' ')
                    keyTree(o.opt(k), depth + 1, sb, path)
                }
                is org.json.JSONArray -> if (o.length() > 0) keyTree(o.opt(0), depth + 1, sb, "$prefix[]")
            }
        }

        // ★★★ 3.16.19（原样恢复 3.14.162 的实现）：把响应**全文**里所有 11 位号码抓出来
        //   （不猜键名）—— 云端给手机号时键名/层级不固定（实测 deepStr 直取可能未命中），
        //   正则抓到的号码进 [CredentialManager.BLE_WATCH_PHONE_CANDS]，作为主链路 uid11 的兜底来源。
        //   这条就是 3.14.163「纯扫码即可拿到 uid11、不需要用户输入任何信息」的关键实现。
        fun phoneCandsOf(o: Any?): List<String> {
            if (o == null) return emptyList()
            val rx = Regex("(?<!\\d)1\\d{10}(?!\\d)")
            val out = LinkedHashSet<String>()
            rx.findAll(o.toString()).forEach { out.add(it.value) }
            return out.toList()
        }

        val DK_KEYS = arrayOf("dk", "bluetoothDk", "watchBlueToothKey", "empowerBluetoothKey")
        val PWD_KEYS = arrayOf("blueToothPassword", "bluetoothPassword", "btPassword", "shared_bt_password")
        val PROTO_KEYS = arrayOf("authBluetoothProtocol", "bluetoothAuthProtocol", "bluetooth_protocol")
        // ★★★ 3.16.x（「按新老钥匙区分」）：authBluetoothProtocolState 是判新钥匙的关键第三条件
        //   （判新钥匙的参考口径 isNewBtKeyAuthMode：protocol==1 && state==1 && dk非空）。
        //   此前从没挖过这个字段 ⇒ PLATE_0010 这类「proto=1 但 state≠1」的老钥匙车被误判成 DK 车。
        val STATE_KEYS = arrayOf("authBluetoothProtocolState", "bluetoothAuthProtocolState")
        val MAC_KEYS = arrayOf("bluetoothMacAddress", "btMacAddress")
        val NO_KEYS = arrayOf("empowerBluetoothKeyNo", "keyNumber")
        // ★ 3.15.113（用户：「把车牌号也获取一下」）：车牌/车型键候选（与账户线
        //   refreshVehicleInfo 同名单字不差 —— vehicleInfo 响应里深挖，逐层递归）
        val PLATE_KEYS = arrayOf(
            "autoPlate", "plateNo", "plateNumber", "plate", "licensePlate", "auto_plate", "carPlate",
            // ★ 3.15.114：与 WatchCloud.digPlateModel 同源扩充
            "vehiclePlate", "carNumber"
        )
        val MODEL_KEYS = arrayOf(
            "modelName", "displayModelName", "vehicleName", "model", "model_name",
            // ★ 3.15.114（用户：「数据是能出来的 但是没有车型」）：扩充候选。
            //   watch 域车型字段真名未实证（账户线是 modelName）—— 挖不到时
            //   WatchCloud.digPlateModel 会把原始响应打进日志，下次按真名补。
            "vehicleModel", "seriesName", "autoTypeName", "brandName", "vehicleTypeName",
            // ★ 3.16.x（2026-10-16 扫码日志键名树实证）：watch 域 vehicleBasic 里唯一的
            //   车型字段就是 autoType（与云控入参同键）—— 旧候选名单全不命中，补上。
            "autoType"
        )
        // ★ 3.15.111：车况/云控入参三件套（云端 vehicleBasic 下发，客户端零判断）
        val AUTO_KEYS = arrayOf("autoType")
        // ★ 3.16.x：品牌号候选（vehicleBasic 实证键 = vehicleBrand）
        val BRAND_KEYS = arrayOf("vehicleBrand", "vehicle_brand", "brandFlag")
        val ENERGY_KEYS = arrayOf("energyType")
        val TBOX_KEYS = arrayOf("tboxVersion")
        // ★★★ 3.16.19（用户 2026-10-16 铁证追问：「这个版本（3.14.163）是可以扫码的呀。
        //   是可以扫码获取的，不需要用户输入任何信息。账户和扫码完完全全是分开的。」）：
        //   **扫码线自己就能拿 uid11，不许碰账号体系**。
        //   §根因§：3.14.162 的「全文正则抓号候选」（见下 phoneCandsOf）在后续版本被删掉了，
        //   PHONE_KEYS 也被压缩成 phoneNumber 优先 —— 于是扫码响应里哪怕带着手机号，
        //   deepStr 直取也未必命中 ⇒ 号源全断 ⇒ uid11 退化 superId 切片 ⇒ 车机 code=40。
        //   现在把 3.14.163 那套**整段捞回**：键直取 + 全文正则双保险。
        //   ★ 键名顺序即优先级（deepStr 取 keys 里第一个命中 —— shared_bt_phone 是实测真名）。
        val PHONE_KEYS = arrayOf(
            "shared_bt_phone", "phone", "mobile", "phoneNo", "userPhone", "mobilePhone",
            "bluetoothPhone", "btPhone", "account", "username", "phoneNumber"
        )

        var v: JSONObject? = null
        try {
            v = c.vehicleInfo()
        } catch (t: Throwable) {
            log("vehicleInfo 通道失败：" + (t.message ?: t.javaClass.simpleName))
        }
        var w: JSONObject? = null
        try {
            w = c.watchBlueInfo()
        } catch (t: Throwable) {
            log("watchBlueInfo 通道失败：" + (t.message ?: t.javaClass.simpleName))
        }

        val dk = deepStr(v, DK_KEYS).ifEmpty { deepStr(w, DK_KEYS) }
        val pwd = deepStr(v, PWD_KEYS).ifEmpty { deepStr(w, PWD_KEYS) }
        val proto = deepStr(v, PROTO_KEYS).ifEmpty { deepStr(w, PROTO_KEYS) }
        val protoState = deepStr(v, STATE_KEYS).ifEmpty { deepStr(w, STATE_KEYS) }
        val mac = deepStr(v, MAC_KEYS).ifEmpty { deepStr(w, MAC_KEYS) }
        val keyNoS = deepStr(v, NO_KEYS).ifEmpty { deepStr(w, NO_KEYS) }
        val vin = (v?.optString("vin", "").orEmpty())
            .ifEmpty { deepStr(v, arrayOf("vin")) }
            .ifEmpty { w?.optString("vin", "").orEmpty() }
        // ★ 3.15.111：vehicleBasic 三件套（车况/云控端点必带入参；云端没给就留空，
        //   WatchCloud.basicOf 有官方默认值兜底：energyType="0"、tboxVersion="1"、autoType=""）
        val autoType = deepStr(v, AUTO_KEYS).ifEmpty { deepStr(w, AUTO_KEYS) }
        val energyType = deepStr(v, ENERGY_KEYS).ifEmpty { deepStr(w, ENERGY_KEYS) }
        val tboxVersion = deepStr(v, TBOX_KEYS).ifEmpty { deepStr(w, TBOX_KEYS) }
        val plate = deepStr(v, PLATE_KEYS).ifEmpty { deepStr(w, PLATE_KEYS) }
        val model = deepStr(v, MODEL_KEYS).ifEmpty { deepStr(w, MODEL_KEYS) }
        // ★★★ 3.16.19：车主手机号 = 键直取（PHONE_KEYS）∪ 两端点全文正则（phoneCandsOf）。
        //   §自给自足性§：两个来源都取自本次扫码响应本身，**全程不涉及账号体系**。
        val phoneRaw = deepStr(v, PHONE_KEYS).ifEmpty { deepStr(w, PHONE_KEYS) }
        val candSet = LinkedHashSet<String>()
        candSet.addAll(phoneCandsOf(v))
        candSet.addAll(phoneCandsOf(w))
        if (phoneRaw.isNotEmpty()) candSet.add(phoneRaw)
        val phoneCands = candSet.filter { it.length == 11 }
        log(
            "★ uid 号码候选（键直取 + 两端点全文正则 1\\d{10}，共 ${phoneCands.size} 个）=" +
                if (phoneCands.isEmpty()) "(无！云端未给任何 11 位号码)"
                else phoneCands.joinToString(" | ") { fp(it) }
        )
        // ★ 3.16.x（用户「扫码线也要品牌车型年份」）：vehicleBrand 品牌号同场下发，
        //   一并挖出喂 BrandOverride（只认 "1"~"5"；不合法键被保守忽略）；
        //   键拿不到时回落按车型名判（认不出不动，绝不编）。
        val brandField = deepStr(v, BRAND_KEYS).ifEmpty { deepStr(w, BRAND_KEYS) }
        if (brandField.isNotEmpty()) {
            com.qinl.car.pub.byd.BrandOverride.setBrandOverrideByVehicle(brandField)
        }
        if (com.qinl.car.pub.byd.BrandOverride.brandKey.isEmpty() && model.isNotEmpty()) {
            com.qinl.car.pub.byd.BrandOverride.setBrandOverrideByModel(model)
        }
        // ★ 3.16（「车辆型号没有获取到」）：车型挖不到时无条件打键名树（只键路径、脱敏），
        //   下次扫码日志里就能看到 vehicleInfo 到底有没有车型字段、真名是什么。
        if (model.isEmpty()) {
            val sb = StringBuilder()
            keyTree(v, 0, sb, "vehicleInfo")
            keyTree(w, 0, sb, "watchBlueInfo")
            log("★ 车型未挖到，响应键名树：" + sb.toString().take(600))
        }

        val family = when {
            dk.isNotEmpty() -> "dk"
            pwd.isNotEmpty() -> "legacy"
            proto == "0" -> "legacy"
            else -> ""
        }
        if (family.isEmpty()) {
            log("两个端点都没有钥匙材料：dk=空 blueToothPassword=空 authProto=${proto.ifEmpty { "(云端未给该字段)" }}")
            log("  vehicleInfo 原始：" + (v?.toString()?.take(260) ?: "(请求失败)"))
            log("  watchBlueInfo 原始：" + (w?.toString()?.take(260) ?: "(请求失败)"))
            return null
        }
        log(
            "★ 钥匙材料识别：协议族=" + (if (family == "dk") "DK 新钥匙" else "老钥匙") +
                " dk=" + (if (dk.isEmpty()) "无" else fp(dk)) +
                " 蓝牙密码=" + (if (pwd.isEmpty()) "无" else "${pwd.length}字符") +
                " authProto=" + proto.ifEmpty { "(未给)" } +
                " authProtoState=" + protoState.ifEmpty { "(未给)" }
        )
        return JSONObject().apply {
            put("dk", dk)
            put("blueToothPassword", pwd)
            put("authBluetoothProtocol", proto)
            if (protoState.isNotEmpty()) put("authBluetoothProtocolState", protoState)
            put("family", family)
            put("bluetoothMacAddress", mac)
            keyNoS.toLongOrNull()?.takeIf { it >= 0 }?.let { put("empowerBluetoothKeyNo", it) }
            if (vin.isNotEmpty()) put("vin", vin)
            // ★ 3.15.111：云控/车况入参（vehicleBasic 三件套）
            if (autoType.isNotEmpty()) put("autoType", autoType)
            if (energyType.isNotEmpty()) put("energyType", energyType)
            if (tboxVersion.isNotEmpty()) put("tboxVersion", tboxVersion)
            // ★ 3.15.113：车牌/车型（vehicleInfo 深挖；扫码线车况卡要显示车牌）
            if (plate.isNotEmpty()) put("plate", plate)
            if (model.isNotEmpty()) put("model", model)
            // ★ 3.16.x：品牌号入会话 —— WatchCloud.persistPlateModel 每次据此回灌内存态
            if (brandField.isNotEmpty()) put("brand", brandField)
            // ★★★ 3.16.19：车主手机号（老钥匙 uid11 首选）+ 号码候选全集 —— 交给 saveKey 落盘。
            //   候选是 3.14.163 的兜底来源，必须一起带出去（键直取未命中时靠它自愈）。
            if (phoneRaw.isNotEmpty()) put("ownerPhone", phoneRaw)
            if (phoneCands.isNotEmpty()) put("phoneCands", phoneCands.joinToString(","))
        }.also { lastBasic = it }
    }

    private fun saveKey(c: WatchApiClient, bi: JSONObject, dk: String) {
        val keyNo = bi.optLong("empowerBluetoothKeyNo", -1L).takeIf { it >= 0 }
        val mac = bi.optString("bluetoothMacAddress", "")
        val vin = bi.optString("vin", "")
        val pwd = bi.optString("blueToothPassword", "")
        val proto = bi.optString("authBluetoothProtocol", "")
        val protoState = bi.optString("authBluetoothProtocolState", "")
        val fam = bi.optString("family", "")

        CredentialManager.saveWatchAuth(
            dk, c.encryToken, c.signToken, keyNo,
            mac.ifEmpty { null }, vin.ifEmpty { null }, c.identifier, c.watchImei
        )
        // ★ 3.26.191（用户口径：能源类型锁定值「除非重新登录或扫码」才重取）：
        //   扫码确认的 VIN 与锁定值记录的 VIN 不一致 = 换车 → 作废旧锁定值，
        //   下一次车辆列表刷新按新车重新锁定。同车重扫/首次扫码不动。
        if (vin.isNotEmpty() && CredentialManager.get("car_energy_vin").trim().let { it.isNotEmpty() && it != vin }) {
            try {
                CredentialManager.remove("car_energy_type")
                CredentialManager.remove("car_energy_vin")
                com.qinl.car.pub.byd.BydLocal.invalidateEnergyType()
                AppLog.add("[扫码] 检测到换车（扫码VIN=$vin ≠ 锁定VIN），能源类型锁定值已作废待重取")
            } catch (swE: Throwable) { AppLog.swallow("watch.qr:saveKey", swE) }
        }
        // ★★★ 3.26.134：学到车本身的钥匙类别（只升不降）——账户线/界面据此不再把 DK 车说成老钥匙。
        if (fam.isNotEmpty()) CredentialManager.learnCarFamily(fam)
        else if (dk.isNotEmpty()) CredentialManager.learnCarFamily("dk")
        // ★ 3.14.2：标记钥匙来源 = 本机扫码授权（界面「来源」一栏据此显示）。
        CredentialManager.put(com.qinl.car.pub.wui.BleRuntime.KEY_SRC, "扫码授权")
        if (pwd.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_WATCH_PWD, pwd.trim())

        // ★★★ 3.26.132：拿到真实 dk ⇒ **解除账户线此前写下的「强制 legacy」**。
        //   账户取钥匙在「本机无扫码 dk」时会写 BLE_PROTO_MODE="legacy"；之后用户再来扫码，
        //   本文件原本一个字都不碰它 ⇒ explicitlyLegacy() 第一优先级仍命中 legacy ⇒
        //   DK 车被拉去走老钥匙握手（车机被 setBluetoothVersion(1) 带进 legacy 态，
        //   2bd8 认证帧永久不回，只能再重扫）。现在扫码一旦落 dk，立刻把强制值清成 auto。
        if (dk.isNotEmpty()) {
            val mode = CredentialManager.get(CredentialManager.BLE_PROTO_MODE, "").trim()
            if (mode.equals("legacy", ignoreCase = true)) {
                CredentialManager.put(CredentialManager.BLE_PROTO_MODE, "")
                AppLog.add("[扫码] ✓ 已解除账户线写下的「强制 legacy」协议开关（本机拿到真实 dk，按车端协议族走 DK 认证）")
            }
        }

        // ★★★ 3.16.18（用户 2026-10-16「老钥匙能不能直接复制 3.15.83 那条路」）：
        //   **扫码线也落 uid11** —— 这是老钥匙认证真正的命门。
        //    uid11 取值链（LegacyBleFrames.pickUid11）= BLE_WATCH_PHONE → 号码候选
        //      → 登录账号(BYD_USERNAME) → superId 切片。
        //   3.15.83 那条能通的路靠「登录直取」落号（本车 10-12/10-13 日志：
        //      uid11=187****2304「主账户 → 登录账号即车主号」→ 车机 code=1）。
        //   纯扫码用户三个来源都缺 ⇒ 退化 superId 切片 ⇒ 车机 code=40
        //      （10-16 PLATE_0002 日志原文：「蓝牙 uid 退化：手机号/号码候选/账号均缺」）。
        //   ⇒ 扫码时把 watch 域挖到的 phoneNumber 落成 uid11 首选。
        //   ⚠ 只做加法：本机已有合法 11 位号时**绝不覆盖**（守「拿来路不明的值清好号」铁律）。
        // ★★★ 3.16.19（对齐 3.14.163「纯扫码即可拿 uid11」的原实现）：
        //   ① 号码候选全集先落盘（uid11 兜底 + 一次上机核对）；
        //   ② 主值 = 键直取，未命中用「候选首个」兜底（自愈，避免单键为空就废整条链）；
        //   ③ **绝不用空值清掉已存值**（否则用户手填会被抹掉）。
        //   §账户无关性§：以上取值全部来自本次扫码响应本身，未读任何账号字段。
        val cands = bi.optString("phoneCands", "").trim()
        val candsList = cands.split(',').map { it.trim() }.filter { it.length == 11 }
        if (cands.isNotEmpty()) {
            val existing = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE_CANDS, "").trim()
            val merged = (candsList + existing.split(',').map { it.trim() })
                .filter { it.isNotEmpty() }.distinct().joinToString(",")
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE_CANDS, merged)
        }
        val phoneDirect = bi.optString("ownerPhone", "").filter { it.isDigit() }
        val phoneEff = phoneDirect.ifEmpty { candsList.firstOrNull().orEmpty() }
        if (phoneEff.isNotEmpty()) {
            val curPhone = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE).trim()
            val curOk11 = curPhone.length == 11 && curPhone[0] == '1' && curPhone.all { it.isDigit() }
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE, phoneEff)
            val src = if (phoneDirect.isNotEmpty()) "扫码响应键直取" else "扫码响应号码候选首个（正则兜底）"
            AppLog.add(
                "[扫码] ✓ uid11 已落盘 = " + phoneEff.take(3) + "****" + phoneEff.takeLast(4) +
                    "（来源：$src —— 纯扫码自给自足、无需账号输入；即官方 pickUid11 首选的「车机认的车主手机号」）" +
                    if (curOk11 && curPhone != phoneEff) "（原存 ${curPhone.take(3)}****${curPhone.takeLast(4)} 已按本次扫码值更正）" else ""
            )
        } else {
            AppLog.add(
                "[扫码] ⚠ 扫码响应里没有任何 11 位手机号（键直取 + 全文正则均为空）⇒ 本机 uid11 沿用已存值；" +
                    "若已存值也为空，老钥匙将退化 superId 切片 → 车机 code=40"
            )
        }

        // ★★★ 3.15.90（用户 2026-10-13 截图反馈）：「不勾选登录时取钥匙 → 扫码授权 → 绑不上车机」。
        //   BLE_TARGET_MAC 的自动写入口①在登录直取 prepareLegacyLogin（只在未绑定时写）；用户不勾
        //   「登录时获取蓝牙钥匙」时它整个被跳过 ⇒ BLE_TARGET_MAC 恒空 ⇒ 界面「MAC 未指定车机」
        //   ⇒ bleArmed=false ⇒ 蓝牙链路永不启用。扫码授权拿到的 mac 同样是用户自己账号、自己那台车
        //   的云端权威值（bluetoothMacAddress，与登录直取 watchInfo 同源），这里在「本机未绑定」时
        //   直绑，堵住这条死锁。只做加法：已绑定（用户手选 / 握手核验过）的 MAC 原样保留。
        val boundMac = CredentialManager.normMac(mac)
        if (boundMac.isNotEmpty()) {
            if (CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim().isEmpty()) {
                CredentialManager.put(CredentialManager.BLE_TARGET_MAC, boundMac)
                AppLog.add("[扫码] ✓ 已按云端权威值绑定车机 $boundMac（未绑定时直绑，与本机凭据同源）")
            }
            if (CredentialManager.get(CredentialManager.BLE_CAR_IDENTITY).trim().isEmpty()) {
                CredentialManager.put(CredentialManager.BLE_CAR_IDENTITY, boundMac)
            }
        }

        // ★★★ 3.14.107：**协议族落盘 —— 「扫码后自动选方案」的总开关**。
        //
        //   它落盘之前，`CredentialManager.wantsDk()` 只能拿到空串 ⇒ 一律判成老钥匙，
        //   DK 车用户会被拖去走 legacy 一条走不通的路（3.14.91 实机 25 次握手全废就是这个）。
        //   现在扫码一完成就把车端协议族钉进本机，两条链路各走各的、不再靠猜。
        //
        //   · 云端给了 authBluetoothProtocol → 直接用它（0=老钥匙，非 0=DK）
        //   · 云端没给（部分车型不返回该字段）→ **按拿到的材料反推**：
        //       有 dk            ⇒ "1"（DK 新钥匙）
        //       无 dk 但有蓝牙密码 ⇒ "0"（老钥匙）
        //     这样判据永远不留空，`wantsDk()` 一定有确定答案。
        val protoValue = when {
            proto.isNotEmpty() -> proto
            dk.isNotEmpty() -> "1"
            pwd.isNotEmpty() -> "0"
            else -> ""
        }
        if (protoValue.isNotEmpty()) {
            val old = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO, "").trim()
            CredentialManager.put(CredentialManager.BLE_AUTH_PROTO, protoValue)
            AppLog.add(
                "[扫码] 协议族已落盘 authBluetoothProtocol=$protoValue" +
                    "（${if (protoValue == "0") "老钥匙 → uid11 + 蓝牙密码" else "DK 新钥匙 → dk 认证"}）" +
                    " 来源=" + (if (proto.isNotEmpty()) "云端字段" else "按材料反推") +
                    if (old.isNotEmpty() && old != protoValue) "（原值 $old 已更正）" else ""
            )
        } else {
            AppLog.add("[扫码] ⚠ 协议族未能确定（云端未给字段且无材料可反推）—— 蓝牙将按老钥匙尝试")
        }
        // ★★★ 3.16.x（「按新老钥匙区分」）：authBluetoothProtocolState 落盘 ——
        //   有则写值、无则清空（绝不残留旧 state，否则老钥匙车会被误判成 DK 车）。
        CredentialManager.put(CredentialManager.BLE_AUTH_PROTO_STATE, protoState.trim())
        AppLog.add(
            "[扫码] 新老钥匙状态 authBluetoothProtocolState=" + protoState.ifEmpty { "(云端未给)" } +
                "（1=新钥匙 DK 认证，0/空=老钥匙 → uid11 + 蓝牙密码）"
        )
        CredentialManager.put(SESSION_KEY, sessionJson(c, vin))

        // ★★★ 关键一步：用**真实 dk** 组装 spVehiclieBtDKs ★★★
        //   对齐 ka.p0(userId, vin, dk, keyNumber)：{"btDKeyInfoList":[…],"userId":…} → ct.b()。
        //   这是 createAuthenticationFrame 的唯一有效入参 —— 不重建的话，激活用的还是内置过期件，
        //   车机依旧回 2bd8 60。全程纯本地白盒加密，不联网。
        try {
            val uid = c.identifier
                ?: CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID, "").trim()
            val v = vin.ifEmpty { CredentialManager.get(CredentialManager.BYD_VIN, "").trim() }
            if (uid.isNotEmpty() && v.isNotEmpty()) {
                BydBleKeyManager.rebuildSpVehicleBtDks(uid, v, dk, keyNo ?: 0L)
                AppLog.add("[扫码] ✓ spVehiclieBtDKs 已按真实钥匙重建（激活将用它）")
            } else {
                // ★ 3.14.73（安全审计）：uid / vin 都是标识符，日志脱敏（该行会被明文上传）
                AppLog.add("[扫码] ⚠ 缺 userId/vin，未能重建 spVehiclieBtDKs（uid=${AppLog.maskId(uid)} vin=${AppLog.maskId(v)}）")
            }
        } catch (t: Throwable) {
            AppLog.add("[扫码] ✗ spVehiclieBtDKs 重建失败：" + (t.message ?: t.javaClass.simpleName))
        }

        AppLog.add(
            "[扫码] 钥匙已写入本机 keyNo=$keyNo mac=${AppLog.maskId(mac)} vin=${AppLog.maskId(vin)} " +
                "协议族=${fam.ifEmpty { "?" }} authProto=${proto.ifEmpty { "(未给)" }}" +
                " dk=${if (dk.isEmpty()) "无" else "有"} 蓝牙密码=${if (pwd.isEmpty()) "无" else "有"}"
        )

        // ★★★ 3.26.116：严格照 117 APK 的 saveKey —— 从蓝牙钥匙接口(watchBlueInfo=bi)响应
        //   直取 carImgUrl / carImgModel 存入 CarImageStore（桌面小组件白色 SUV 车型图的主来源）。
        //   之前 release 只有「从车况 JSON extract」一条路，漏了这条主路径，车型图一直空。
        //   117 原版逻辑：listOf(carImgModel,"").filter{!isBlank}.joinToString("|") → persist(url, fp, force=true)
        try {
            val carImgUrl = bi.optString("carImgUrl", "")
            val carImgModel = bi.optString("carImgModel", "")
            val modelFp = listOf(carImgModel, "").filter { it.isNotBlank() }.joinToString("|")
            com.qinl.car.pub.CarImageStore.persist(carImgUrl, modelFp, true)
            AppLog.add(
                "[车型图] watchBlueInfo 直取 carImgUrl=" +
                    (if (carImgUrl.isEmpty()) "(空 —— 云端本次未给)" else carImgUrl.take(160)) +
                    " carImgModel=$carImgModel"
            )
        } catch (t: Throwable) {
            AppLog.add("[车型图] carImgUrl 落盘失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** 安全读取已落盘会话 JSON。即使 SESSION_KEY 缺失 / 存了空串 / 内容损坏，也返回空对象而非抛异常。 */
    private fun sessionObj(): JSONObject {
        val s = CredentialManager.get(SESSION_KEY, "{}")
        if (s.isBlank()) return JSONObject()
        return try { JSONObject(s) } catch (_: Throwable) { JSONObject() }
    }

    private fun sessionStr(field: String): String = sessionObj().optString(field, "")

    private fun sessionJson(c: WatchApiClient, vin: String): String {
        val o = JSONObject()
        fun p(k: String, v: Any?) {
            if (v == null) return
            val s = v.toString()
            if (s.isEmpty()) return
            try { o.put(k, s) } catch (_: Throwable) {}
        }
        p("watch_imei", c.watchImei)
        p("sign_token", c.signToken)
        p("encry_token", c.encryToken)
        p("app_channel", c.appChannel)
        p("identifier", c.identifier)
        p("identifier_type", c.identifierType)
        p("objective", vin.ifEmpty { c.objective })
        p("vehicle_brand", c.vehicleBrand)
        p("app_version", c.appVersion)
        p("soft_type", c.softType)
        p("terminal_type", c.terminalType)
        // ★ 3.15.111：watch 域车况/云控凭据（remoteControl 的 commandPwd 来源；
        //   vehicleRealTimeResult 要原样回带 support；vehicleBasic 三件套是端点必带入参）
        p("pass_word", c.passWord)
        p("support", c.support)
        p("auto_type", autoTypeOf())
        p("energy_type", energyTypeOf())
        p("tbox_version", tboxVersionOf())
        // ★ 3.15.112：airType 决定 OPENAIR 的 remoteMode（官方 resolveOpenAirRemoteMode：
        //   airType=3→4 / airType=4→5 / 其他→0）
        p("air_type", airTypeOf())
        // ★ 3.15.113：车牌/车型（vehicleInfo 深挖，扫码线车况卡显示 + 日志目录键）
        p("plate", plateOf())
        p("model", modelOf())
        // ★ 3.26.208（审查 10-4）：品牌号入会话 —— lastBasic 里 3.16.x 就带了 brand，
        //   但这里一直没落盘 ⇒ 进程重启后 persistPlateModel 读 brand 恒空，
        //   plate/model 都在又不触发重挖，BrandOverride 内存态就永远回不来。
        p("brand", brandOf())
        try { o.put("time_base", c.timeBase) } catch (_: Throwable) {}
        return o.toString()
    }

    /** 车况/云控三件套的取用顺序：本次扫码解析值 → 已落盘会话值（兼容旧会话重存）。 */
    private fun autoTypeOf(): String = lastBasic.optString("autoType", "")
        .ifEmpty { sessionStr("auto_type") }
    private fun energyTypeOf(): String = lastBasic.optString("energyType", "")
        .ifEmpty { sessionStr("energy_type") }
    private fun tboxVersionOf(): String = lastBasic.optString("tboxVersion", "")
        .ifEmpty { sessionStr("tbox_version") }
    // ★ 3.15.113：车牌/车型（同三件套的取用顺序）
    private fun plateOf(): String = lastBasic.optString("plate", "")
        .ifEmpty { sessionStr("plate") }
    private fun modelOf(): String = lastBasic.optString("model", "")
        .ifEmpty { sessionStr("model") }

    /** ★ 3.26.208（审查 10-4）：品牌号取用（同三件套取用顺序，sessionJson 落盘用）。 */
    private fun brandOf(): String = lastBasic.optString("brand", "")
        .ifEmpty { sessionStr("brand") }

    /** OPENAIR 的 remoteMode 依据：vehicleBasic.airType（取不到返回空串 → 调用方按 0 处理）。 */
    private fun airTypeOf(): String {
        val direct = lastBasic.optString("airType", "")
        if (direct.isNotEmpty()) return direct
        // 兼容嵌套形态 airConditionSet.airType（官方 readVehicleAirType 同款兜底）
        val nested = lastBasic.optJSONObject("airConditionSet")?.optString("airType", "")
        if (!nested.isNullOrEmpty()) return nested
        return sessionStr("air_type")
    }

    // ───────────────────────── 静默刷新（免再扫）─────────────────────────

    /**
     * 用已托管会话直接拉最新 dk（不弹窗、不扫码）。
     * @return (成功?, 说明)
     */
    suspend fun refreshSilently(ctx: Context): Pair<Boolean, String> =
        withContext(Dispatchers.IO) { refreshSilentlyBlocking(ctx) }

    /**
     * ★★★ 3.21.03（用户 2026-11-04「界面没有刷新也点不了」）：
     *   本函数的调用方 [com.qinl.car.pub.wui.WebBridge] 的 scope 是 **Dispatchers.Main**，
     *   而函数体里 fetchKeyMaterial 会真发网络请求 —— 原来**没有切线程**，
     *   等于把 HTTP 直接压在主线程上：快则几百毫秒、慢则几秒，期间整个 WebView
     *   既不刷新也不响应点击。现在入口处 withContext(IO)，原逻辑一行不动。
     */
    private suspend fun refreshSilentlyBlocking(ctx: Context): Pair<Boolean, String> {
        WatchChan.init(ctx)
        if (!WatchChan.isReady) return false to ("加密通道不可用：" + WatchChan.lastError)

        val js = CredentialManager.get(SESSION_KEY, "")
        if (js.isEmpty()) return false to "本机还没有扫码授权记录"
        val o = try {
            JSONObject(js)
        } catch (_: Throwable) {
            return false to "授权记录损坏"
        }
        val imei = o.optString("watch_imei", "")
        val encry = o.optString("encry_token", "")
        if (imei.isEmpty() || encry.isEmpty()) return false to "授权记录缺少关键字段"

        val c = WatchApiClient(watchImei = imei)
        c.setSession(
            signToken = o.optString("sign_token", "").ifEmpty { null },
            encryToken = encry,
            appChannel = o.optString("app_channel", "").ifEmpty { null },
            identifier = o.optString("identifier", "").ifEmpty { null },
            identifierType = o.optString("identifier_type", "").ifEmpty { null },
            objective = o.optString("objective", "").ifEmpty { null },
            vehicleBrand = o.optString("vehicle_brand", "").ifEmpty { null },
            appVersion = o.optString("app_version", "").ifEmpty { null },
            softType = o.optString("soft_type", "").ifEmpty { null },
            terminalType = o.optString("terminal_type", "").ifEmpty { null },
            // ★ 3.15.111：云控口令 / support / vehicleBasic 三件套一并恢复
            passWord = o.optString("pass_word", "").ifEmpty { null },
            support = o.optString("support", "").ifEmpty { null }
        )
        return try {
            val bi = fetchKeyMaterial(c)
            // ★ 3.14.107：与主流程同口径 —— 老钥匙车没有 dk 是正常的，不能判失败
            val fam = bi?.optString("family", "").orEmpty()
            if (bi == null || fam.isEmpty()) return false to "云端没给钥匙材料（dk 与蓝牙密码都没有）"
            val dk = bi.optString("dk", "")
            saveKey(c, bi, dk)
            val famCn = if (fam == "dk") "DK 新钥匙" else "老钥匙"
            val m = if (dk.isEmpty())
                "已用托管授权刷新钥匙（$famCn · 无 dk），无需再扫码"
            else
                "已用托管授权刷新钥匙（$famCn · dk 指纹 ${fp(dk)}），无需再扫码"
            AppLog.add("[扫码] $m")
            true to m
        } catch (t: Throwable) {
            false to ("刷新失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** 本机是否已有扫码会话（用于决定「走静默刷新」还是「弹授权窗口」）。 */
    fun hasSession(): Boolean = CredentialManager.get(SESSION_KEY, "").isNotEmpty()

    /**
     * ★ 3.15.113：清掉已失效的扫码会话（云端 code=9001「已在其他手表设备登录」时调）。
     * 会话被其他手表顶掉后，盘上的 signToken/encryToken 已是死值 —— 不清的话
     * [hasSession] 恒真，车况/云控会反复打同一套死凭据、反复报 9001。
     * ⚠ 不清蓝牙钥匙（dk 单独存放在 CredentialManager 的 BLE 键里，与本会话解耦）。
     */
    fun clearSession() {
        // ★ 3.20.79 修复：之前是 put(SESSION_KEY, "")，会把键**留下一个空字符串值**。
        //   之后 saveKey→sessionJson→autoTypeOf 读 SESSION_KEY 时，get(key,"{}") 因为键「存在」而返回 ""，
        //   随即 new JSONObject("") 抛「End of input at character 0 of 」——整个扫码流程在最后一步崩掉，
        //   表现就是「扫码授权失败」（9001 顶号后任何一次重扫都必崩）。
        //   正确做法是真正删除键，让 get 回落到默认 "{}"。
        CredentialManager.remove(SESSION_KEY)
        AppLog.add("[扫码] 会话已失效被清除（云端 9001：其他设备取过钥匙）")
    }

    // ───────────────────────── 二维码 ─────────────────────────

    /** 生成二维码 PNG（base64，无换行），交给界面 <img src="data:image/png;base64,…"> 显示。 */
    fun qrPngB64(text: String, size: Int = 560): String {
        val hints = HashMap<EncodeHintType, Any>()
        hints[EncodeHintType.MARGIN] = 1
        hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.M
        hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        for (y in 0 until size) {
            for (x in 0 until size) {
                bmp.setPixel(x, y, if (m.get(x, y)) black else white)
            }
        }
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
