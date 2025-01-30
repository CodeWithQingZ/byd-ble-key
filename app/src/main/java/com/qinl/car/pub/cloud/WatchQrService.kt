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
import com.qinl.car.pub.GattProbe
import com.qinl.car.pub.bluetooth.BydBleKeyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * 时序（与官方手表 App 一致）：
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

    /** 二维码内容前缀（对照 no，已实证）。 */
    const val QR_PREFIX = "watchQRCode://yangwang=SEC_PRE"

    /** 扫码会话落盘键（存 EncryptedSharedPreferences，加密）。 */
    const val SESSION_KEY = "ble_watch_session"

    private const val POLL_MS = 2500L
    private const val ROUND_SECS = 110L
    private const val MAX_ROUNDS = 6

    /**
     * ★★★ 3.14.175：**扫码会话被云端判为「登录失效」**的专用信号。
     *
     * 现象（用户实拍 + 服务端日志双重实证，`pub-logs/unbound-anon0006/20261008.log:103-131`）：
     *   出码成功 → 官方 App 确认（appChannel=99）→ token 就绪（signToken/encryToken 各 44 字符）→
     *   **紧接着** `getVehicleInfo` 回 `code=20 message=登录失效，请重新登录`、
     *   `getWatchBlueInfo` 回 `code=9002 message=登录失效，请重新扫码登录`。
     *
     * 云端原话有实证（同一天另一位用户的两条日志：
     *   `unbound-anon0007/20261008.log:171-173`、`unbound-anon0006/20261008.log:118-119`），
     * 不是我推断的。
     *
     * 为什么要单独一种异常（旧代码的两处毛病）：
     *   ① 旧代码把「两个端点**都请求失败**」和「两个端点都成功但**没材料**」混成一句话
     *      （"云端没给任何钥匙材料"）⇒ 明明是会话失效，却让用户跑去官方 App 里
     *      开通/绑定蓝牙钥匙，南辕北辙；
     *   ② 旧代码会**在同一个已失效的会话上重试 3 次** —— 实测那个用户 3 轮全 9002，
     *      白等 12 秒、多发 6 个请求，结果一个字都没变。
     */
    private class SessionInvalid(message: String) : Exception(message)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    @Volatile private var running = false

    /** ★ 3.14.160：applicationContext —— 落盘时用来主动拉起 GATT 探针（见 saveKey 的 MAC 绑定）。 */
    @Volatile private var appCtx: Context? = null

    /** 事件回调（JSON 字符串，由 WebBridge 转发给界面）。 */
    @Volatile var onEvent: ((String) -> Unit)? = null

    fun isRunning(): Boolean = running

    fun cancel() {
        running = false
        job?.cancel()
        job = null
        AppLog.add("[扫码] 用户取消了授权")
    }

    /** 启动一次扫码授权。重复调用会被忽略。 */
    fun start(context: Context) {
        if (running) return
        appCtx = context.applicationContext
        running = true
        job = scope.launch {
            try {
                flow(context.applicationContext)
            } catch (t: Throwable) {
                fail("扫码流程异常：" + (t.message ?: t.javaClass.simpleName))
            } finally {
                running = false
            }
        }
    }

    // ───────────────────────── 事件 ─────────────────────────

    private fun emit(
        phase: String, qr: String? = null, msg: String? = null,
        ver: Int = 0, dkFp: String? = null, family: String? = null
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

        // ★ 3.14.175：连续「云端判会话失效」的轮数（见 SessionInvalid）。到 2 就停手、报**准确**原因。
        var sessionFail = 0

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
            var sessInvalid = false
            for (attempt in 1..3) {
                try {
                    bi = fetchKeyMaterial(c)
                    if (bi != null && bi.optString("family", "").isNotEmpty()) break
                    // ★ 3.14.175：bi == null 是「云端明确回了内容、但里面没有钥匙材料」——
                    //   同一个会话再问一次结果一模一样，不必再白等 2 秒。
                    if (bi == null) break
                } catch (t: SessionInvalid) {
                    // ★★★ 3.14.175：会话失效 —— **绝不原会话重试**
                    //   （实测那位用户在同一会话上重试 3 次，3 轮全 code=9002，白等 12 秒 + 6 个请求）。
                    sessInvalid = true
                    log("云端判定扫码会话已失效：" + t.message)
                    break
                } catch (t: Throwable) {
                    log("取钥匙第 $attempt 次失败：" + t.message)
                }
                delay(2000)
            }
            // ★★★ 3.14.175：会话失效 ⇒ **换一张新码重来**（循环回到顶部会 new 一个 WatchApiClient
            //   = 新 watchImei = 全新会话）。偶发失效这样能自愈；连续 2 轮都失效才认输，
            //   并给出**准确**的原因 —— 旧代码在同样场景下告诉用户"云端没给钥匙材料 → 去官方 App
            //   里开通/绑定蓝牙钥匙"，跟真实原因（会话失效）南辕北辙，用户白折腾。
            if (sessInvalid) {
                sessionFail++
                if (sessionFail >= 2) {
                    fail(
                        "云端连续把这次扫码判为「登录失效」（云端原话：登录失效，请重新扫码登录）。\n" +
                            "① 请先确认手机能正常上网，然后回上一页**重新点「扫码授权钥匙」再扫一次**；\n" +
                            "② 若反复出现，请把日志发给作者（your@email.com）。"
                    )
                    return
                }
                log("第 $ver 轮会话失效 → 换一张新二维码重试（第 $sessionFail/2 次）")
                continue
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

        // ★★★ 3.14.162：把响应**全文**里所有 11 位号码抓出来（不猜键名）——
        //   云端给手机号时键名/层级不固定（实测 deepStr 直取可能未命中），
        //   正则抓到的号码进 [CredentialManager.BLE_WATCH_PHONE_CANDS]，作为主链路 uid11 的兜底来源。
        fun phoneCandsOf(o: Any?): List<String> {
            if (o == null) return emptyList()
            // ★★★ 3.14.167（合并自测试版线 3.15.11）：**逐 JSON 叶子取值**，只认「值本身 == 11 位、1 开头、全数字」。
            //
            //   旧实现是 `Regex("(?<!\\d)1\\d{10}(?!\\d)").findAll(o.toString())` —— 对 JSON 全文**滑窗**：
            //   · 会把 superId（18 位 identifier）**切成前 11 位**当成"号码候选"（实证：13800138000
            //     = identifier 170435425876512768 的前 11 位）；
            //   · 会把云端 JSON 里任何"恰好 11 位、1 开头"的数字（时间戳/其他标识符）当成号码。
            //   而 `saveKey` 在「直取未命中」时**用候选首个兜底写进 BLE_WATCH_PHONE** ⇒ 成为 uid11 首选
            //   ⇒ 车机 code=40（本车实测：uid 走 superId 切片必被拒）。
            //   ⇒ 改成只从**叶子值**判定，杜绝子串切碎。
            val set = LinkedHashSet<String>()
            fun walkLeaf(x: Any?, depth: Int) {
                if (x == null || depth > 6) return
                when (x) {
                    is JSONObject -> for (k in x.keys()) walkLeaf(x.opt(k), depth + 1)
                    is org.json.JSONArray -> for (i in 0 until x.length()) walkLeaf(x.opt(i), depth + 1)
                    else -> {
                        val s = x.toString().trim()
                        if (s.length == 11 && s[0] == '1' && s.all { it.isDigit() }) set.add(s)
                    }
                }
            }
            walkLeaf(o, 0)
            return set.toList()
        }

        val DK_KEYS = arrayOf("dk", "bluetoothDk", "watchBlueToothKey", "empowerBluetoothKey")
        val PWD_KEYS = arrayOf("blueToothPassword", "bluetoothPassword", "btPassword", "shared_bt_password")
        // ★ 2026-10-07：老钥匙 uid11 的**首选**来源 —— 官方 `pickUid11(superId, phone)` 的 phone 分支。
        //   离线实证（官方 golden btsnoop + vc 闭环）：车机认 uid=手机号 13800138000，
        //   而 identifier(superId)=166973539751190528 前 11 位 ≠ 它 ⇒ 取 superId 会 code=40。
        val PHONE_KEYS = arrayOf(
            "shared_bt_phone", "phone", "mobile", "phoneNo", "userPhone", "mobilePhone",
            "bluetoothPhone", "btPhone", "account", "username"
        )
        val PROTO_KEYS = arrayOf("authBluetoothProtocol", "bluetoothAuthProtocol", "bluetooth_protocol")
        val MAC_KEYS = arrayOf("bluetoothMacAddress", "btMacAddress")
        val NO_KEYS = arrayOf("empowerBluetoothKeyNo", "keyNumber")

        var v: JSONObject? = null
        var vErr = ""
        try {
            v = c.vehicleInfo()
        } catch (t: Throwable) {
            vErr = (t.message ?: t.javaClass.simpleName)
            log("vehicleInfo 通道失败：" + vErr)
        }
        var w: JSONObject? = null
        var wErr = ""
        try {
            w = c.watchBlueInfo()
        } catch (t: Throwable) {
            wErr = (t.message ?: t.javaClass.simpleName)
            log("watchBlueInfo 通道失败：" + wErr)
        }
        // ★★★ 3.14.175：两个端点**都请求失败** ⇒ 这不是"这台车没有钥匙材料"，
        //   而是「这个会话云端不认了」（实测原话见 SessionInvalid 的注释：
        //   vehicleInfo=code=20 / watchBlueInfo=code=9002，都是"登录失效"）。
        //   ⚠ 网络完全不通也会走到这里 —— 所以只报事实（两端点都失败 + 各自原因），
        //     结论（"会话失效"）交给上层文案与重试策略，不在这里武断。
        if (v == null && w == null) {
            log("★ 两个云端端点均请求失败：vehicleInfo=$vErr ｜ watchBlueInfo=$wErr")
            throw SessionInvalid("vehicleInfo=$vErr ｜ watchBlueInfo=$wErr")
        }

        val dk = deepStr(v, DK_KEYS).ifEmpty { deepStr(w, DK_KEYS) }
        val pwd = deepStr(v, PWD_KEYS).ifEmpty { deepStr(w, PWD_KEYS) }
        val phone = deepStr(v, PHONE_KEYS).ifEmpty { deepStr(w, PHONE_KEYS) }
        // ★★★ 3.14.162：号码候选（两端点全文正则）+ 核对日志（一次上机看清云端给了什么）。
        val candSet = LinkedHashSet<String>()
        candSet.addAll(phoneCandsOf(v))
        candSet.addAll(phoneCandsOf(w))
        if (phone.isNotEmpty()) candSet.add(phone)
        val phoneCands = candSet.filter { it.length == 11 }
        log(
            "★ uid 号码候选（两端点全文正则 1\\d{10}，共 ${phoneCands.size} 个）=" +
                if (phoneCands.isEmpty()) "(无！云端未给任何 11 位号码)"
                else phoneCands.joinToString(" | ") { fp(it) }
        )
        val proto = deepStr(v, PROTO_KEYS).ifEmpty { deepStr(w, PROTO_KEYS) }
        val mac = deepStr(v, MAC_KEYS).ifEmpty { deepStr(w, MAC_KEYS) }
        val keyNoS = deepStr(v, NO_KEYS).ifEmpty { deepStr(w, NO_KEYS) }
        val vin = (v?.optString("vin", "").orEmpty())
            .ifEmpty { deepStr(v, arrayOf("vin")) }
            .ifEmpty { w?.optString("vin", "").orEmpty() }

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
                " authProto=" + proto.ifEmpty { "(未给)" }
        )
        return JSONObject().apply {
            put("dk", dk)
            put("blueToothPassword", pwd)
            put("phone", phone)
            put("phoneCands", phoneCands.joinToString(","))
            put("authBluetoothProtocol", proto)
            put("family", family)
            put("bluetoothMacAddress", mac)
            keyNoS.toLongOrNull()?.takeIf { it >= 0 }?.let { put("empowerBluetoothKeyNo", it) }
            if (vin.isNotEmpty()) put("vin", vin)
        }
    }

    private fun saveKey(c: WatchApiClient, bi: JSONObject, dk: String) {
        val keyNo = bi.optLong("empowerBluetoothKeyNo", -1L).takeIf { it >= 0 }
        val mac = bi.optString("bluetoothMacAddress", "")
        val vin = bi.optString("vin", "")
        val pwd = bi.optString("blueToothPassword", "")
        val phone = bi.optString("phone", "")
        val proto = bi.optString("authBluetoothProtocol", "")
        val fam = bi.optString("family", "")

        CredentialManager.saveWatchAuth(
            dk, c.encryToken, c.signToken, keyNo,
            mac.ifEmpty { null }, vin.ifEmpty { null }, c.identifier, c.watchImei
        )

        // ══════════════════════════════════════════════════════════════════════
        // ★★★ 3.14.169（用户 2026-10-07：「**扫码不是能返回 Mac 地址吗？直接绑定这个 mac 地址。
        //   不让用户手动选择。用户手动选择。全是问题。**」）
        //
        //   真因：3.14.164 把「下发即绑定」整块删了，改成"让用户自己点选车机"——
        //   于是扫码明明**拿到了车机 MAC**，却不写进 BLE_TARGET_MAC ⇒ 用户必须手点一次
        //   ⇒ 手点就是各种错（列表里几台都叫 `BYD BLE3`，看信号强弱根本分不清）。
        //
        //   **实证这个字段一定在**（同一台老钥匙车的键路径 dump）：
        //     `[扫码] watchBlueInfo 全键：… bluetoothMacAddress=02:00:00:00:00:21
        //                              authBluetoothProtocol=0 …`
        //   ⇒ ① 云端确实返回车机蓝牙 MAC；② **`authBluetoothProtocol=0`（老钥匙 legacy）
        //      同样有这个字段** ⇒ 老钥匙用户也走通"扫码即绑定"，不依赖手动选择。
        //
        //   为什么这次敢直接绑（164 的顾虑并不成立）：这个值来自**用户自己账号下、自己扫的那把钥匙**
        //   （`watchBlueToothKeyStatInfo` 里），是**云端权威值**，不是"附近扫到谁的算谁"
        //   —— 164 说的"选错车"根源在 [BleScanService.autoLearn] 那条**按广播猜**的路，
        //   那条我们保持关闭（现在只在**握手密码学验证通过**后才兜底写入，见 autoLearn）。
        // ══════════════════════════════════════════════════════════════════════
        val boundMac = CredentialManager.normMac(mac)
        if (boundMac.isNotEmpty()) {
            val old = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            CredentialManager.put(CredentialManager.BLE_TARGET_MAC, boundMac)
            CredentialManager.put(CredentialManager.BLE_TARGET_NAME, "BYD 车机")
            com.qinl.car.pub.BleScanService.bumpScanFilterEpoch()
            log("✔ 已按扫码返回的车机地址自动绑定 = $boundMac（云端下发，无需手动选择）" +
                if (old.isNotEmpty() && !old.equals(boundMac, ignoreCase = true)) "（原绑定 $old 已更正）" else "")
        } else {
            log("⚠ 扫码未返回可用的车机地址（云端值=" +
                (if (mac.isBlank()) "空" else AppLog.maskId(mac)) +
                "）→ 稍后由「握手验证通过」自动补齐绑定（仍然不需要手动选择）")
        }

        // ★ 3.14.2：标记钥匙来源 = 本机扫码授权（界面「来源」一栏据此显示）。
        CredentialManager.put(com.qinl.car.pub.wui.BleRuntime.KEY_SRC, "扫码授权")
        if (pwd.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_WATCH_PWD, pwd.trim())
        // ★★★ 3.14.162：号码候选落盘（uid11 兜底 + 一次上机核对）。
        // ★ 3.14.167：候选本身也收紧形态（11 位、1 开头、全数字），与 [phoneCandsOf] 同口径。
        val cands = bi.optString("phoneCands", "").trim()
        val candsList = cands.split(',').map { it.trim() }
            .filter { it.length == 11 && it[0] == '1' && it.all { ch -> ch.isDigit() } }
        if (cands.isNotEmpty()) CredentialManager.put(CredentialManager.BLE_WATCH_PHONE_CANDS, cands)
        // ★ 2026-10-07：老钥匙 uid11 首选 = 云端手机号。**绝不用空值清掉已存值**（否则用户手填会被抹掉）。
        // ★ 3.14.162：phone 直取未命中时，用「号码候选首个」兜底落盘（自愈，避免单键为空就废链路）。
        // ★★★ 3.14.167（合并自测试版线 3.15.11）：**直取到的值也必须是规规矩矩的 11 位手机号**才用它落盘 ——
        //   PHONE_KEYS 里有 `username` / `account` 这类键，云端万一把它填成 18 位 superId，
        //   形态不符就**不落盘**，退回干净候选（否则 uid11 会直接拿它去握手，车机必 code=40）。
        val phoneDirect = phone.trim().takeIf { it.length == 11 && it[0] == '1' && it.all { ch -> ch.isDigit() } }
        val phoneEff = phoneDirect ?: candsList.firstOrNull().orEmpty()
        if (phoneEff.isNotEmpty()) {
            CredentialManager.put(CredentialManager.BLE_WATCH_PHONE, phoneEff)
            val src = if (phoneDirect != null) "云端字段直取" else "云端号码候选首个（正则兜底）"
            AppLog.add("[扫码] ✓ uid11 手机号已落盘 = ${AppLog.maskId(phoneEff)}（来源：$src，老钥匙 uid11 首选）")
        } else {
            val manual = CredentialManager.get(CredentialManager.BLE_WATCH_PHONE, "").trim()
            if (manual.isNotEmpty()) {
                AppLog.add("[扫码] · 云端未给手机号 —— 沿用本机已填的老钥匙手机号 = ${AppLog.maskId(manual)}")
            } else {
                AppLog.add(
                    "[扫码] ⚠ 云端未给手机号、本机也没填 —— uid11 将退化为 identifier(superId) 前 11 位" +
                        "（本车实测 = code 40）。请到「设置 → 蓝牙钥匙 → 老钥匙手机号」填一次（填完永久生效）。"
                )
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
    }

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
        try { o.put("time_base", c.timeBase) } catch (_: Throwable) {}
        return o.toString()
    }

    // ───────────────────────── 静默刷新（免再扫）─────────────────────────

    /**
     * 用已托管会话直接拉最新 dk（不弹窗、不扫码）。
     * @return (成功?, 说明)
     */
    suspend fun refreshSilently(ctx: Context): Pair<Boolean, String> {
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
            terminalType = o.optString("terminal_type", "").ifEmpty { null }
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
