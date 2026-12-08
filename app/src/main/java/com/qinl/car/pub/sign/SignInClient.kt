package com.qinl.car.pub.sign

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.byd.BrandOverride
import com.qinl.car.pub.byd.BydDevice
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.byd.BydSession
import com.qinl.car.pub.cloud.WatchQrService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 比亚迪 App 域「每日签到」。
 *
 * ★★★ 3.26.133（用户 2026-12-06）：「把自动签到我们之前做没做完的自动签到的也放进去」。
 *
 * 协议（`/club/sea/commonUc/activity/sign/signIn`、积分 `/club/sea/cRights/integral/user/user`）
 * 早在 qinl-sign 那套 CLI 里跑通过（vectors 48/48），这里把同一份报文构造原样搬进 App
 * （[SignIn] + [Sealer] + [Vault] + [Codec] + [Nib] + [B64]，`assets/sign/seal.dat`）。
 *
 * **凭据不扫码**：账户登录拿到的 `encryToken / signToken / superId` 就是这套信封要的三件套，
 * VIN 用账户登录后云端下发的那个。只有账户不可用时，才回落到本机已有的手表扫码会话。
 *
 * 自动签到挂在服务心跳上（每 60s 一拍，只比一个日期字符串，不额外起闹钟、不额外耗电）：
 * 每天第一拍且今天还没签 → 真正发一次；失败不写日期，10 分钟后重试。
 */
object SignInClient {

    private const val SP = "sign_state"
    private const val K_AUTO = "auto"
    private const val K_DATE = "last_date"      // 最近一次**成功**签到的本地日期
    private const val K_OK = "last_ok"
    private const val K_MSG = "last_msg"
    private const val K_POINTS = "points"
    private const val K_GAIN = "gain"
    private const val K_AT = "last_at"
    // ★ 3.26.134：下次允许自动签到的时间（落盘 —— 以前只有内存变量，
    //   服务重建/进程回收就归零 → 日志里 12:13:12/22/28 每 10 秒重试一次，白打云端）。
    private const val K_NEXT = "next_at"
    // ★★★ 3.26.154：本地账目 —— 最近 60 天每天一条（同一天只留最后一次），
    //   解决「用户不知道哪天签了、为什么没签」：服务没跑的日子在账目里就是空的。
    private const val K_LEDGER = "ledger"
    private const val LEDGER_KEEP = 60

    private const val RETRY_GAP_MS = 10 * 60_000L
    /** 账户令牌被拒（E_SESSION）→ 半小时内不再自动试，避免刷屏与无谓请求。 */
    private const val SESSION_BACKOFF_MS = 30 * 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)

    @Volatile private var lastTryAt = 0L
    @Volatile private var vaultCache: Vault? = null

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(SP, Context.MODE_PRIVATE)

    fun autoOn(ctx: Context): Boolean = try {
        sp(ctx).getBoolean(K_AUTO, true)
    } catch (_: Throwable) {
        true
    }

    fun setAuto(ctx: Context, on: Boolean) {
        try { sp(ctx).edit().putBoolean(K_AUTO, on).apply() } catch (_: Throwable) {}
    }

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** 界面用：一次给全（原生 -> JS）。 */
    fun snapshot(ctx: Context): JSONObject = JSONObject().apply {
        val p = sp(ctx)
        put("auto", if (autoOn(ctx)) "1" else "0")
        put("today", if (p.getString(K_DATE, "") == today()) "1" else "0")
        put("ok", if (p.getBoolean(K_OK, false)) "1" else "0")
        put("msg", p.getString(K_MSG, "") ?: "")
        put("points", p.getInt(K_POINTS, -1).takeIf { it >= 0 }?.toString() ?: "")
        put("gain", p.getInt(K_GAIN, -1).takeIf { it >= 0 }?.toString() ?: "")
        put("at", p.getLong(K_AT, 0L).takeIf { it > 0L }?.toString() ?: "")
        put("loggedIn", if (hasAnyCred(ctx)) "1" else "0")
        val nx = p.getLong(K_NEXT, 0L)
        put("next", if (nx > System.currentTimeMillis())
            SimpleDateFormat("HH:mm", Locale.US).format(Date(nx)) else "")
        put("ledger", ledgerOf(ctx, 7))
    }

    private fun hasAnyCred(ctx: Context): Boolean = try {
        BydLocal.isConfigured() || com.qinl.car.pub.cloud.CloudRoute.hasWatch()
    } catch (_: Throwable) {
        false
    }

    /** 手动签到：立刻发一次（不受「今天已签」限制，重复签到由云端回 duplicate）。 */
    fun signNow(ctx: Context, onDone: ((JSONObject) -> Unit)? = null) {
        if (!busy.compareAndSet(false, true)) {
            onDone?.invoke(JSONObject().put("ok", false).put("msg", "正在签到，请稍候"))
            return
        }
        lastTryAt = System.currentTimeMillis()
        val app = ctx.applicationContext
        scope.launch {
            val r = try {
                doSign(app, manual = true)
            } catch (t: Throwable) {
                JSONObject().put("ok", false).put("msg", "签到失败：" + (t.message ?: t.javaClass.simpleName))
            } finally {
                busy.set(false)
            }
            try { onDone?.invoke(r) } catch (_: Throwable) {}
        }
    }

    /**
     * ★★★ 3.26.154：App 回到前台时补签一次。
     *
     * 之前「每日自动签到」只挂在服务心跳上（BleScanService.onStartCommand）——
     * 用户没做后台保活、或者把「后台采集总开关」关了，服务根本起不来，心跳一拍都没有，
     * 自动签到就永远不发生；打开 App 也只是把服务拉起来（还可能被总开关拒掉），
     * 补不上那一天。这里给一条**不依赖服务**的前台入口：只要 App 被打开就查一次。
     *
     * 与心跳共用同一套闸门（今天已签 / 凭据不可用 / 重试退避 / 并发），所以重复调用是安全的。
     */
    fun onForeground(ctx: Context) {
        tick(ctx, "前台打开")
    }

    /**
     * 心跳调用：每天一次。只做本地判断，不联网就不耗电。
     */
    fun tick(ctx: Context, trigger: String = "心跳") {
        try {
            if (!autoOn(ctx)) return
            if (sp(ctx).getString(K_DATE, "") == today()) return
            if (!hasAnyCred(ctx)) return
            val now = System.currentTimeMillis()
            val p0 = sp(ctx)
            if (now - lastTryAt < RETRY_GAP_MS) return
            if (now < p0.getLong(K_NEXT, 0L)) return
            if (!busy.compareAndSet(false, true)) return
            lastTryAt = now
            p0.edit().putLong(K_NEXT, now + RETRY_GAP_MS).apply()
            val app = ctx.applicationContext
            scope.launch {
                try {
                    doSign(app, manual = false, trigger = trigger)
                } catch (t: Throwable) {
                    AppLog.add("[签到] 自动签到异常：" + (t.message ?: t.javaClass.simpleName))
                } finally {
                    busy.set(false)
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ───────────────────────── 本地账目 ─────────────────────────

    /** 按天记一条（同一天只留最后一次），最多 60 天。成功与失败都记。 */
    private fun ledgerPut(
        ctx: Context, ok: Boolean, dup: Boolean, gain: Int, pts: Long,
        trigger: String, msg: String,
    ) {
        try {
            val p = sp(ctx)
            val old = runCatching { JSONArray(p.getString(K_LEDGER, "[]") ?: "[]") }
                .getOrElse { JSONArray() }
            val day = today()
            val out = JSONArray()
            out.put(JSONObject().apply {
                put("d", day)
                put("at", System.currentTimeMillis())
                put("ok", if (ok) 1 else 0)
                put("dup", if (dup) 1 else 0)
                put("gain", gain)
                put("pts", pts)
                put("src", trigger)
                put("msg", msg.take(80))
            })
            for (i in 0 until old.length()) {
                val o = old.optJSONObject(i) ?: continue
                if (o.optString("d") != day) out.put(o)
            }
            val keep = JSONArray()
            for (i in 0 until minOf(out.length(), LEDGER_KEEP)) keep.put(out.get(i))
            p.edit().putString(K_LEDGER, keep.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    /** 界面 / 诊断用：最近 [days] 天账目（新的在前）。 */
    fun ledgerOf(ctx: Context, days: Int = 7): JSONArray {
        val out = JSONArray()
        try {
            val old = JSONArray(sp(ctx).getString(K_LEDGER, "[]") ?: "[]")
            for (i in 0 until minOf(old.length(), days)) {
                old.optJSONObject(i)?.let { out.put(it) }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    // ───────────────────────── 实际请求 ─────────────────────────
    private suspend fun doSign(
        ctx: Context, manual: Boolean,
        trigger: String = if (manual) "手动" else "心跳",
    ): JSONObject {
        var pair = credOf(ctx)
            ?: return JSONObject().put("ok", false).put("msg", "还没有可用的登录凭据：请先登录比亚迪账户")
        var (cred, src) = pair
        vault(ctx) ?: return JSONObject().put("ok", false).put("msg", "签到资源缺失（seal.dat）")

        AppLog.add("[签到] 发起${if (manual) "手动" else "自动"}签到（触发=$trigger，凭据=$src，vin=${maskVin(cred.vin)}）")
        dumpCred(cred, src)
        var r = send(ctx, cred)
        var retried = false

        // ★★★ 3.26.136（用户 2026-12-06 12:57：账户令牌被签到接口拒绝 code=22）：
        //   code=22/224 在这条链路里的官方语义就是「会话已过期 / 被顶掉」（见 dikong o1() 的注释与分支：
        //   22/224 一律 `会话已过期，请重新登录`，与业务无关）。
        //   我们的会话是落盘的，TTL 60 分钟，但云端真实寿命短得多；只要这段时间里
        //   官方 App / 另一台设备用同一账号登录过，我们这份就被顶掉了 ——
        //   而控车请求会走 BydLocal.withSession 的「22 → 自动重登」，签到这条支路却没有，
        //   于是同一个会话「能控车、签到却报 22」。
        //   ⇒ 手动签到遇 22 就**强制重登一次再签**（自动签到不重登：会把用户官方 App 顶下线，
        //     代价太大，改为退避等下一次）。
        if (!r.ok && "E_SESSION" == r.code && manual && src == "账户") {
            AppLog.add("[签到] 会话被云端判失效 → 强制重登一次再签（会顶掉官方 App 的同号登录）")
            val ok = try {
                withContext(Dispatchers.IO) { BydLocal.session(forceRelogin = true) }
                true
            } catch (t: Throwable) {
                AppLog.add("[签到] 重登失败：" + (t.message ?: t.javaClass.simpleName))
                false
            }
            if (ok) {
                retried = true
                pair = credOf(ctx) ?: pair
                cred = pair.first
                src = pair.second
                dumpCred(cred, src + "·重登")
                r = send(ctx, cred)
            }
        }
        // 账户线仍被拒 → ①身份矩阵（签到认哪一档 identifier）②扫码会话兜底
        if (!r.ok && "E_SESSION" == r.code) {
            for (cand in identityCandidates(ctx, cred)) {
                val (c, tag) = cand
                val p = withContext(Dispatchers.IO) {
                    runCatching { SignIn.points(c, java.io.ByteArrayInputStream(vaultBytes(ctx))) }.getOrNull()
                }
                AppLog.add(
                    "[签到] 身份探针 $tag → ${p?.code ?: "异常"}" +
                        (p?.message?.takeIf { it.isNotEmpty() }?.let { "，$it" } ?: "")
                )
                if (p?.ok == true) {
                    AppLog.add("[签到] ✓ 这一档能用：$tag → 直接用它重签")
                    retried = true
                    cred = c
                    dumpCred(c, tag)
                    r = send(ctx, c)
                    break
                }
            }
        }
        if (!r.ok && "E_SESSION" == r.code) {
            val scan = scanCredOf(ctx)
            if (scan != null) {
                retried = true
                AppLog.add("[签到] 账户令牌仍被拒 → 改用扫码会话再签一次")
                dumpCred(scan, "扫码会话")
                r = send(ctx, scan)
            }
        }

        if (!r.ok) {
            var msg = r.message ?: ("code=" + r.code)
            // 已经重登/换扫码会话都试过 → 不再让用户「重新登录账户」白折腾一遍
            if ("E_SESSION" == r.code && retried) {
                msg = "签到接口不认账户登录的会话（code=22）：已自动重登，并试过手机号/superId/userId " +
                    "几种身份与扫码会话，全部被拒。日志 [签到] 行有每一档的返回码。"
            }
            AppLog.add("[签到] 未成功：$msg")
            val p = sp(ctx)
            p.edit().putBoolean(K_OK, false).putString(K_MSG, msg).putLong(K_AT, System.currentTimeMillis()).apply()
            ledgerPut(ctx, ok = false, dup = false, gain = 0, pts = -1L, trigger = trigger, msg = msg)
            if ("E_SESSION" == r.code) {
                p.edit().putLong(K_NEXT, System.currentTimeMillis() + SESSION_BACKOFF_MS).apply()
            }
            return JSONObject().put("ok", false).put("msg", msg).put("code", r.code ?: "")
        }

        /* 成功：先落「今天已签」，再顺手刷一次积分余额（失败不影响签到结论）。 */
        val p = sp(ctx)
        p.edit()
            .putString(K_DATE, today())
            .putBoolean(K_OK, true)
            .putString(K_MSG, if (r.duplicate) "今天已签过（重复签到）" else "签到成功")
            .putInt(K_GAIN, r.integral)
            .putLong(K_AT, System.currentTimeMillis())
            .apply()

        val pts = withContext(Dispatchers.IO) {
            runCatching { SignIn.points(cred, java.io.ByteArrayInputStream(vaultBytes(ctx))) }.getOrNull()
        }
        val avail = if (pts?.ok == true) pts.available else -1L
        if (avail >= 0L) p.edit().putInt(K_POINTS, avail.toInt()).apply()
        ledgerPut(ctx, ok = true, dup = r.duplicate, gain = r.integral, pts = avail,
            trigger = trigger, msg = if (r.duplicate) "今天已签过" else "签到成功")

        AppLog.add("[签到] 成功：${if (r.duplicate) "重复签到" else "+" + r.integral + " 积分"}" +
            (if (avail >= 0L) "，可用 $avail" else ""))
        return JSONObject()
            .put("ok", true)
            .put("duplicate", r.duplicate)
            .put("msg", if (r.duplicate) "今天已签过（重复签到）" else "签到成功")
            .put("gain", r.integral)
            .put("points", if (avail >= 0L) avail else "")
    }

    /**
     * 凭据：账户登录优先（这就是「云端全部走账户」），账户不可用才回落到本机扫码会话。
     */
    private suspend fun credOf(ctx: Context): Pair<SignIn.Cred, String>? {
        accountCredOf(ctx)?.let { return it }
        scanCredOf(ctx)?.let { return Pair(it, "扫码会话") }
        return null
    }

    private suspend fun accountCredOf(ctx: Context): Pair<SignIn.Cred, String>? {
        if (!BydLocal.isConfigured()) return null
        val vin = try { BydLocal.vin().ifEmpty { BydLocal.ensureVin() } } catch (_: Throwable) { "" }
        if (vin.isEmpty()) return null
        val s: BydSession? = try { BydLocal.session() } catch (t: Throwable) {
            AppLog.add("[签到] 账户会话不可用：" + (t.message ?: t.javaClass.simpleName))
            null
        }
        return if (s != null) Pair(accountCred(s, vin), "账户") else null
    }

    private fun scanCredOf(ctx: Context): SignIn.Cred? {
        val js = try { CredentialManager.get(WatchQrService.SESSION_KEY, "") } catch (_: Throwable) { "" }
        if (js.isBlank()) return null
        val o = try { JSONObject(js) } catch (_: Throwable) { null } ?: return null
        val enc = o.optString("encry_token", "")
        val sig = o.optString("sign_token", "")
        val vin = o.optString("objective", "")
        if (enc.isEmpty() || sig.isEmpty() || vin.isEmpty()) return null
        return SignIn.Cred().apply {
            encryToken = enc
            signToken = sig
            identifier = o.optString("identifier", "").ifEmpty { o.optString("watch_imei", "") }
            identifierType = o.optString("identifier_type", "0").ifEmpty { "0" }
            this.vin = vin
            vehicleBrand = o.optString("vehicle_brand", "").ifEmpty { "dynasty" }
            o.optString("app_channel", "").ifEmpty { null }?.let { appChannel = it }
            o.optString("app_version", "").ifEmpty { null }?.let { appVersion = it }
        }
    }

    /** 发一次签到（网络部分已切到 IO；异常转为 Result 交给下游判断）。 */
    private suspend fun send(ctx: Context, cred: SignIn.Cred): SignIn.Result {
        val res = withContext(Dispatchers.IO) {
            runCatching { SignIn.run(cred, java.io.ByteArrayInputStream(vaultBytes(ctx))) }
        }
        return res.getOrElse { t ->
            val msg = t.message ?: t.javaClass.simpleName
            AppLog.add("[签到] 请求失败：$msg")
            SignIn.Result().apply { code = "E_NET"; message = "签到请求失败：" + msg }
        }
    }

    /** 把这次报文的关键口径打进日志 —— 以后再遇 22 不必再猜是哪一项不一致。 */
    private fun dumpCred(c: SignIn.Cred, src: String) {
        val id = c.identifier
        val idShow = if (id.length <= 6) id else id.take(3) + "***" + id.takeLast(3)
        val tok = try { Codec.md5(c.encryToken).take(8) } catch (_: Throwable) { "?" }
        val dev = if (c.imeiMd5.isNullOrEmpty()) "(未设→md5 identifier)" else c.imeiMd5.take(8) + "…"
        AppLog.add(
            "[签到] 报文（$src）：identifier=$idShow(${id.length}) type=${c.identifierType}" +
                " channel=${c.appChannel} ver=${c.appVersion} brand=${c.vehicleBrand}" +
                " vin=${maskVin(c.vin)} token=$tok"
        )
        AppLog.add(
            "[签到] 设备身份（$src）：imeiMD5=$dev deviceName=${c.deviceName}" +
                " model=${c.mobileModel} brand=${c.mobileBrand} os=${c.osVersion} sdk=${c.sdk}" +
                " op=${c.networkOperator}"
        )
    }

    /**
     * ★★★ 3.26.137：身份矩阵。
     *
     * 为什么需要：同一个会话，控车/车况用 `superId + identifierType=0` 一切正常，
     * 而 club 签到接口回 22 —— 22 在官方语义里是「会话无效」，但我们 3 秒前刚
     * 强制重登、token 摘要都变了还是 22，说明不是会话过期，而是**这个会话在 club
     * 眼里不认识 identifier**。
     *
     * club（迪粉汇/积分）按**手机号会员**记账，主 App 的 superId 是超账号 ID，
     * 两者未必是同一把 Key。这里把可能的组合列出来，先用**只读的积分接口**探
     * 哪一档能过会话校验（探针不产生签到副作用），探到之后再用它签一次。
     *
     * 顺序就是可能性高低：手机号/1 → 手机号/0 → userId/0 → superId/1。
     * 已在用的那档（cur）跳过。
     */
    private suspend fun identityCandidates(
        ctx: Context, cur: SignIn.Cred,
    ): List<Pair<SignIn.Cred, String>> {
        val out = ArrayList<Pair<SignIn.Cred, String>>()
        val s = try {
            withContext(Dispatchers.IO) { BydLocal.session() }
        } catch (_: Throwable) {
            null
        } ?: return out
        val phone = try { BydLocal.config()?.username.orEmpty() } catch (_: Throwable) { "" }
        val seen = HashSet<String>()
        fun add(id: String, type: String, tag: String) {
            val v = id.trim()
            if (v.isEmpty()) return
            if (v == cur.identifier && type == cur.identifierType) return
            if (!seen.add("$v|$type")) return
            out.add(Pair(like(cur, v, type), tag))
        }
        if (phone.length >= 11) {
            add(phone, "1", "手机号·type=1")
            add(phone, "0", "手机号·type=0")
        }
        add(s.userId, "0", "userId·type=0")
        add(s.effectiveApiIdentifier, "1", "superId·type=1")
        return out
    }

    /** 复制凭据，只换 identifier / identifierType（token、设备、VIN 全部沿用）。 */
    private fun like(c: SignIn.Cred, id: String, type: String): SignIn.Cred =
        SignIn.Cred().apply {
            encryToken = c.encryToken
            signToken = c.signToken
            identifier = id
            identifierType = type
            vin = c.vin
            vehicleBrand = c.vehicleBrand
            appChannel = c.appChannel
            appVersion = c.appVersion
            deviceName = c.deviceName
            imeiMd5 = c.imeiMd5
            imei = c.imei
            ostype = c.ostype
            mac = c.mac
            networkType = c.networkType
            mobileBrand = c.mobileBrand
            mobileModel = c.mobileModel
            networkOperator = c.networkOperator
            osVersion = c.osVersion
            sdk = c.sdk
            model = c.model
            manufacturer = c.manufacturer
        }

    private fun accountCred(s: BydSession, vin: String): SignIn.Cred {
        // ★★★ 3.26.138（用户 2026-12-06：「第三方能做，你为什么不行」）：
        //   22 的真因**不是会话、不是 identifier**，是**设备身份与登录请求不一致**。
        //     登录：BydLocal.config().device，imeiMD5 = md5Hex(账号)，机型来自派生指纹；
        //     签到（旧）：自己再算一份 —— imeiMD5 = md5(superId)，机型写死 23127PN0CC，
        //                 deviceName 写死 "ANDROID"，osVersion 写死 34。
        //   云端看到的是一台从没登录过的新设备 ⇒ club 域回 code=22，
        //   并在 message 里附上刚刚那次密码登录的提醒（「您的账号在 XIAOMI24129PN74C 上
        //   通过密码登录」）—— 那不是错误文案，是**设备变更通知**。
        //   ⇒ 这里不再自行拼设备，**整份复用登录用的 DeviceProfile**，一个字段都不许偏。
        val cfg = try { BydLocal.config() } catch (_: Throwable) { null }
        val d = cfg?.device ?: com.qinl.car.pub.byd.DeviceProfile()
        val brand = try {
            cfg?.let { BrandOverride.brandFlag(it) } ?: "dynasty"
        } catch (_: Throwable) {
            "dynasty"
        }
        return SignIn.Cred().apply {
            encryToken = s.encryToken
            signToken = s.signToken
            identifier = s.effectiveApiIdentifier
            identifierType = "0"
            this.vin = vin
            vehicleBrand = brand
            // 登录 inner 的 devicename 就是 mobileBrand + mobileModel 直接拼接
            deviceName = d.mobileBrand + d.mobileModel
            imeiMd5 = d.imeiMd5
            imei = d.imei
            ostype = d.ostype
            mac = d.mac
            networkType = d.networkType
            mobileBrand = d.mobileBrand
            mobileModel = d.mobileModel
            networkOperator = cfg?.networkOperator ?: "无"
            osVersion = d.osVersion
            sdk = d.sdk
            model = d.model
            manufacturer = d.mod
            appChannel = cfg?.appChannel ?: "99"
        }
    }

    // ───────────────────────── 资源 ─────────────────────────

    private var vaultRaw: ByteArray? = null

    private fun vaultBytes(ctx: Context): ByteArray {
        vaultRaw?.let { return it }
        val b = ctx.assets.open("sign/seal.dat").use { it.readBytes() }
        vaultRaw = b
        return b
    }

    private fun vault(ctx: Context): Vault? {
        vaultCache?.let { return it }
        return try {
            Vault.load(java.io.ByteArrayInputStream(vaultBytes(ctx))).also { vaultCache = it }
        } catch (t: Throwable) {
            AppLog.add("[签到] seal.dat 读取失败：" + (t.message ?: t.javaClass.simpleName))
            null
        }
    }

    private fun maskVin(v: String): String =
        if (v.length <= 6) v else v.substring(0, 3) + "****" + v.takeLast(3)
}
