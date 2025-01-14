package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * ★★★ 3.15.111 —— **扫码会话的云端车况 / 云控执行体**。
 *
 * 背景（用户 2026-10-14：「扫码登录账户之后，获取不到车辆信息，也没有办法云控，
 * 并且所有错误描述怎么都是关于账号没有登录？我们不是扫码方式吗？」）：
 *
 *   扫码授权（[WatchQrService]）换到的 signToken/encryToken 此前**只用于蓝牙钥匙**；
 *   而车况（WebBridge.doStatus）与云控（CloudCmdQueue.submit）两条线都硬性要求
 *   `BydLocal.isConfigured()`（= 填了比亚迪账号+密码）⇒ 扫码用户永远被「未登录账户」挡住。
 *
 *   事实上 watch 域本身就有完整的车况/云控端点（共 12 端点）：
 *     · 车况：vehicleRealTimeRequest（拿串号）→ vehicleRealTimeResult（轮询）
 *     · 云控：remoteAwakeRequest（唤醒）→ remoteControl（下发）→ remoteControlResult（轮询回执）
 *     · commandPwd 取自 getToken 响应 passWord 字段（**云端下发，不是用户输入**）
 *
 *   本对象把这两条线接上：会话托管期内（免再扫）直接读车况、直接云控，
 *   与账户登录线**互为备援** —— 哪条有凭据走哪条。
 */
object WatchCloud {

    private const val TAG = "WatchCloud"

    /** 动作名（与 CloudCmdQueue / BydCar.CMDS 一致）→ watch 域 commandType。
     *
     *  ★★★ 3.15.114（用户 2026-10-14 指令）：「熄火统一成关空调指令」——
     *   `off` 不再映射 VPDREMOTEPOWER，改为 **CLOSEAIR**（与 `ac_off` 同指令）。
     *   依据：用户实测截图 —— VPDREMOTEPOWER 在 watch 云端要么 code=2 网络繁忙、
     *   要么车况条件不满足；而 CLOSEAIR 云端认、车真执行（3.15.112 探测 + 用户车内实证）。
     *   界面「熄火」按钮/锁车链「熄火」步骤底层都发 CLOSEAIR，执行时如实注明。
     *
     *  ★★★ 3.15.113（用户 2026-10-14 实测翻案：「其实都是支持的，车辆动作了」）：
     *  之前根据界面只暴露 4 个按钮，判定 watch 域只有 4 指令 —— **判定错了**。
     *  探测实测结论（该功能已按用户要求下线，结论保留在此）：
     *     · FINDCAR / FLASHLIGHTNOWHISTLE / OPENTRUNK / CLOSETRUNK / RUNENGINENODRIVE
     *       → 云端受理（响应无 uuid 字段但**车真的执行了**）；
     *     · DOWNWINDOW / CLOSEWINDOW → code=283「请在车辆熄火状态下使用远程开启功能」
     *       ⇒ 指令被云端识别，只是车况条件不满足（车没熄火）——不是不支持；
     *     · VPDREMOTEPOWER / BOOKINGAIR → code=2「网络繁忙」⇒ 临时错误，重试即可。
     *  结论：watch 云端指令集与账户域**同源同全集**。全部接上。 */
    private val CMD_TYPE = mapOf(
        "lock" to "LOCKDOOR",
        "unlock" to "OPENDOOR",
        "ac_on" to "OPENAIR",
        "ac_off" to "CLOSEAIR",
        // ★ 3.15.114：熄火统一为关空调指令（用户指令，见上方注释）
        "off" to "CLOSEAIR",
        "flash" to "FLASHLIGHTNOWHISTLE",
        "find" to "FINDCAR",
        "windows" to "CLOSEWINDOW",
        // ★ 3.15.114：车窗透气（用户要求加按钮；watch 域 DOWNWINDOW）
        "air_vent" to "DOWNWINDOW",
        "start" to "RUNENGINENODRIVE",
        "trunk_open" to "OPENTRUNK",
        "trunk_close" to "CLOSETRUNK",
        "booking_air" to "BOOKINGAIR",
        "BOOKINGAIR" to "BOOKINGAIR"
    )

    /** 门锁/关空调用的全 0 控制参数（对齐官方 executeWatchCloudControl 的 WatchControlParamsMap 默认构造）。 */
    val ZERO_PARAMS: String = JSONObject().apply {
        put("acSwitch", 0); put("airControl", 0); put("airDefrost", 0)
        put("airFastTempDown", 0); put("airFastTempUp", 0); put("airVentilate", 0)
        put("circleMode", 0); put("copilotSettingTemp", 0); put("copilotVentilation", 0)
        put("defrost", 0); put("mainSettingTemp", 0); put("mainVentilation", 0)
        put("remoteMode", 0); put("timeSpan", 0); put("ventilate", 0)
        put("windLevel", 0); put("windMode", 0)
    }.toString()

    /** 空调温度上下限（官方 AirCloudRepository.AIR_TEMP_MIN/MAX，openRemoteAir 同款强校验）。 */
    private const val AIR_TEMP_MIN = 17
    private const val AIR_TEMP_MAX = 33

    /**
     * ★ 3.15.112：OPENAIR 的控制参数，逐字段对齐官方
     * `AirCloudRepository.openRemoteAir`：
     * ```
     * new WatchControlParamsMap(0,0,0,0,0,0,0, temp-16, 0,0, temp-16, 0, remoteMode, 1, 0,0,0)
     * ```
     * 即 copilotSettingTemp = mainSettingTemp = temp-16，remoteMode 由 airType 决定
     * （官方 resolveOpenAirRemoteMode：3→4 / 4→5 / 其他→0），timeSpan=1，其余全 0。
     *
     * @param tempC 目标温度 17~33（官方强校验范围，超范围抛 IllegalArgumentException）
     * @param airType vehicleBasic.airType（空 → remoteMode=0）
     */
    fun airParams(tempC: Int, airType: String): String {
        val t = tempC.coerceIn(AIR_TEMP_MIN, AIR_TEMP_MAX)
        val delta = t - 16
        val remoteMode = when (airType.trim()) {
            "3" -> 4
            "4" -> 5
            else -> 0
        }
        return JSONObject().apply {
            put("acSwitch", 0); put("airControl", 0); put("airDefrost", 0)
            put("airFastTempDown", 0); put("airFastTempUp", 0); put("airVentilate", 0)
            put("circleMode", 0); put("copilotSettingTemp", delta); put("copilotVentilation", 0)
            put("defrost", 0); put("mainSettingTemp", delta); put("mainVentilation", 0)
            put("remoteMode", remoteMode); put("timeSpan", 1); put("ventilate", 0)
            put("windLevel", 0); put("windMode", 0)
        }.toString()
    }

    /** 车况结果轮询：最多 6 轮 × 1.2s（官方同参；车把数推上云要 3~6 秒）。 */
    private const val RT_POLL = 6
    private const val RT_GAP_MS = 1200L

    /** 云控结果轮询：最多 10 轮 × 1.5s（官方同参）。 */
    private const val CTRL_POLL = 10
    private const val CTRL_GAP_MS = 1500L

    /**
     * ★★★ 3.20.38（用户 2026-10-27 三个诊断包定案）：**车况点多「多旧」就不算数**。
     *
     * `time == 0` 只代表「车机从来没把数推上云」，**拦不住陈旧快照**。
     * 实证 diag-20261027-191114：19:10:18 拿到的 `time=1793098742` = **18:59:02**，滞后 11 分 16 秒，
     * 里面 `leftFrontDoor=0` 是十几分钟前的门 —— 拿它判"门没开"纯属瞎判。
     *
     * 正常情况 `vehicleRealTimeRequest` 触发后 1~3 秒车机就推上来了（实测 time 与实际时间
     * 相差 0~1 秒），30 秒足够宽松；超了就是云端把旧缓存当结果返回。
     */
    private const val DOOR_STALE_SEC = 30L

    /** 串号有效期（内存持有；过期后下次云控自动重新触发车况取新串号）。 */
    private const val SERIAL_TTL_MS = 10 * 60 * 1000L

    @Volatile private var lastSerial: String = ""
    @Volatile private var lastSerialAt: Long = 0L

    /** applicationContext（WatchChan.init 要用）。扫码成功 / watchKeyRefresh / doStatusWatch 时 attach。 */
    @Volatile private var appCtx: Context? = null

    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    // ───────────────────────── 会话恢复 ─────────────────────────

    /** 本机有没有可用的扫码会话（账户未登录时的放行判据）。 */
    fun hasSession(): Boolean {
        val js = CredentialManager.get(WatchQrService.SESSION_KEY, "")
        if (js.isEmpty()) return false
        return try {
            val o = JSONObject(js)
            o.optString("sign_token", "").isNotEmpty() && o.optString("encry_token", "").isNotEmpty()
        } catch (_: Throwable) { false }
    }

    /** 从托管会话（加密落盘的 ble_watch_session）恢复一个可直接打端点的客户端。 */
    fun client(): WatchApiClient? {
        val js = CredentialManager.get(WatchQrService.SESSION_KEY, "")
        if (js.isEmpty()) return null
        val o = try { JSONObject(js) } catch (_: Throwable) { return null }
        val imei = o.optString("watch_imei", "")
        val encry = o.optString("encry_token", "")
        if (imei.isEmpty() || encry.isEmpty()) return null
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
            passWord = o.optString("pass_word", "").ifEmpty { null },
            support = o.optString("support", "").ifEmpty { null }
        )
        return c
    }

    /** VIN：优先扫码落盘值，再账号登录落盘值（两条线可能都扫过/登过）。 */
    private fun vinOf(o: JSONObject): String {
        val fromSession = o.optString("objective", "").trim()
        if (fromSession.isNotEmpty()) return fromSession
        return CredentialManager.get(CredentialManager.BLE_WATCH_VIN, "").trim()
            .ifEmpty { CredentialManager.get(CredentialManager.BYD_VIN, "").trim() }
    }

    /** vehicleBasic 三件套 + airType（云控/车况必带入参；airType 供 OPENAIR 的 remoteMode）。
     *  取值优先级：会话落盘 → 官方默认值。
     *  官方默认（对齐 currentEnergyType/currentTboxVersion/currentAutoType）：
     *  energyType 缺省 "0"、tboxVersion 缺省 "1"、autoType 缺省 ""。 */
    private class VehBasic(
        val autoType: String, val energyType: String, val tboxVersion: String, val airType: String
    )

    private fun basicOf(o: JSONObject): VehBasic = VehBasic(
        autoType = o.optString("auto_type", "").trim(),
        energyType = o.optString("energy_type", "").trim().ifEmpty { "0" },
        tboxVersion = o.optString("tbox_version", "").trim().ifEmpty { "1" },
        airType = o.optString("air_type", "").trim()
    )

    private fun prep(): Triple<WatchApiClient, String, VehBasic>? {
        val ctx = appCtx ?: throw WatchApiError("App 上下文未就绪，请重试")
        WatchChan.init(ctx)
        if (!WatchChan.isReady) throw WatchApiError("加密通道不可用：" + WatchChan.lastError)
        val o = try { JSONObject(CredentialManager.get(WatchQrService.SESSION_KEY, "")) }
            catch (_: Throwable) { return null }
        val c = client() ?: return null
        val vin = vinOf(o)
        if (vin.isEmpty()) return null
        return Triple(c, vin, basicOf(o))
    }

    // ───────────────────────── 车况 ─────────────────────────

    /**
     * 扫码会话版车况：触发 + 同串号轮询 + 空调快照，产出与
     * [com.qinl.car.pub.byd.BydLocal.toAppBrief] **完全同构**的 brief
     * （字段名/口径一致，界面零改动直接显示）。
     *
     * ★ 3.15.113（用户：「账户直登能获取到信息，用扫码也应该能获取到；空调开关状态必须实时显示」）：
     *   字段规律对齐账户线 —— 账户线 brief = realtime(raw) + hvac(getStatusNow) + plate/model；
     *   watch 线同样三件套：
     *     ① raw      = vehicleRealTimeResult（里程/电量/门锁/车窗/胎压/告警…同源字段）
     *     ② hvac     = statusNow（acSwitch/mainSettingTemp/copilotSettingTemp/windMode，键名与
     *                  toAppBrief 的 hvacNum 候选一一命中：acSwitch/mainSettingTemp/windMode）
     *     ③ plate    = 会话落盘的 vehicleInfo 深挖值 → 写 CredentialManager("car_plate")，
     *                  toAppBrief 的 `vehPlate.ifBlank { get("car_plate") }` 兜底自动读
     *
     * @throws WatchApiError 会话缺失 / 通道不可用 / 云端拒绝 / 轮询超时
     */
    suspend fun brief(
        minTimeMs: Long = 0L,
        pollMax: Int = RT_POLL,
    ): Map<String, Any?> = withContext(Dispatchers.IO) {
        val (c, vin, vb) = prep() ?: throw WatchApiError("本机没有可用的扫码授权记录")
        val version = c.appVersion ?: WatchApiClient.WATCH_APP_VERSION
        val maxPoll = pollMax.coerceAtLeast(1)

        // ① 触发（拿 requestSerial）
        var serial = netWrap("车况触发") {
            c.vehicleRealTimeRequest(vin, vb.energyType, version, vb.tboxVersion)
        }.also {
            if (it.optString("requestSerial", "").isEmpty()) {
                AppLog.add("[$TAG] 车况触发没回 requestSerial：" + it.toString().take(200))
            }
        }.optString("requestSerial", "")
        if (serial.isEmpty()) throw WatchApiError("云端没回车况串号（requestSerial）")
        rememberSerial(serial)

        /* ② 轮询：time==0/null = 车机还没把数推上来（等 1.2s 再问）
         *
         * ★★★ 3.20.45（用户 2026-10-28「不要和上次一样，云端重复拉取，读取的是第一次的缓存。
         *   每次都拉新的」）—— 新增**新鲜度闸** [minTimeMs]：
         *
         *   实测（PLATE_0003 10-28 16:40）：锁车帧 16:40:27 写出，车机当秒 0x3D 已报四门锁=2，
         *   而 16:40:28 拿到的云端车况 `time` 还是锁车**之前**那一条 ⇒ `locked=false`
         *   ⇒ 判"蓝牙锁车失败"，白补发一次云端，直到 16:40:35 云端才追上。
         *
         *   根因与 3.20.38「拉门判据」完全同源：`vehicleRealTimeResult` 返回的是**该
         *   requestSerial 对应的那一份快照**，不是「当前最新」。车机还没推新数据时，
         *   新串号拿回来的仍是旧快照（`time` 非 0，所以旧代码 `!tZero` 直接收下）。
         *
         *   现在：`time` 早于调用方要求时刻 ⇒ **丢弃 + 换新串号重新触发**，不采信、不返回。
         *   这样每次 `brief()` 拿到的都必然是「本次触发之后车机真推上来的」那一份。
         *
         *   ⚠ 默认 `minTimeMs = 0` ⇒ 老调用方行为完全不变（不启用闸门）。
         */
        var data: JSONObject? = null
        var staleDropped = 0
        for (i in 0 until maxPoll) {
            val r = netWrap("车况轮询") {
                c.vehicleRealTimeResult(
                    vin, vb.energyType, vb.tboxVersion, serial, version, c.support ?: ""
                )
            }
            val tRaw = r.opt("time")
            val tv = (tRaw as? Number)?.toLong()
                ?: tRaw?.toString()?.trim()?.toLongOrNull() ?: 0L
            if (tv == 0L) {
                if (i < maxPoll - 1) delay(RT_GAP_MS)
                continue
            }
            if (minTimeMs > 0L && tv * 1000L < minTimeMs) {
                staleDropped++
                AppLog.add(
                    "[$TAG] 车况第 ${i + 1}/$maxPoll 次：快照 time=$tv 早于要求 " +
                        "${minTimeMs / 1000}（滞后 ${(System.currentTimeMillis() - tv * 1000L) / 1000}s）" +
                        "→ 陈旧，丢弃并换新串号重触发"
                )
                val s2 = try {
                    netWrap("车况重触发") {
                        c.vehicleRealTimeRequest(vin, vb.energyType, version, vb.tboxVersion)
                    }.optString("requestSerial", "")
                } catch (_: Throwable) { "" }
                if (s2.isNotEmpty()) { serial = s2; rememberSerial(s2) }
                if (i < maxPoll - 1) delay(RT_GAP_MS)
                continue
            }
            data = r; break
        }
        if (data == null) throw WatchApiError(
            if (staleDropped > 0) "车况全是陈旧快照（丢弃 $staleDropped 次，车机还没推新数据上来）"
            else "车况轮询超时（车机未上报，请稍后重试）"
        )

        // ③ 空调/座舱快照（对齐账户线 fetchHvac：realtime 不推空调，必须单独拉）。
        //    失败不阻断主体车况（hvac=null → 空调组显示「未上报」，不编数据）。
        val hvacMap = runCatching { jsonToMap(netWrap("空调快照") { c.statusNow(vin) }) }
            .onFailure { AppLog.add("[$TAG] 空调快照失败（不影响车况）：${it.message}") }
            .getOrNull()

        // ④ 车牌/车型：会话里深挖到的值写进 CredentialManager（仅当为空，不覆盖账户线已写的），
        //    toAppBrief 的兜底链（vehPlate → car_plate）自动读。
        persistPlateModel()

        // ⑤ 转成 App brief 同构 Map（字段名与账户线一致：elecPercent/doorLockState/…）
        val raw = HashMap<String, Any?>()
        val it = data.keys()
        while (it.hasNext()) {
            val k = it.next()
            raw[k] = data.opt(k)
        }
        AppLog.add("[$TAG] 车况 OK：${raw.size} 字段 serial=${serial.take(8)}… hvac=${hvacMap?.size ?: 0} 字段")
        com.qinl.car.pub.byd.BydLocal.toAppBrief(raw, hvacMap)
    }

    /** JSONObject → 扁平 Map（toAppBrief 的 hvac 形参就是扁平 Map）。 */
    private fun jsonToMap(o: JSONObject): Map<String, Any?> {
        val m = HashMap<String, Any?>()
        val it = o.keys()
        while (it.hasNext()) {
            val k = it.next()
            m[k] = o.opt(k)
        }
        return m
    }

    /**
     * ★★★ 用户 2026-10-26（诊断 `diag-20261026-235333` 定位）：**「拉门上电」的云端判据**。
     *
     * ## 为什么必须放在扫码线（这条注释是本功能唯一的成因记录，别再挪回账户线）
     * 3.20.26 第一版把它写成了 `BydLocal.awaitDriverDoorOpen()`（账户域 `withSession`）。
     * 而本 App 的产品前提就是**不要比亚迪账号密码**、只有扫码会话（3.16.32 定案）。
     * 现场日志铁证（测试车 / 02:00:00:00:00:01）：
     *   · `拉门上电：云端判据异常：还没填比亚迪账号 / 密码` × 6 次，每次都 `云端 0 次都没读到…`；
     *   · 同一分钟里 `[WatchCloud] 车况 OK：106 字段` —— **扫码线本来就是通的**。
     * ⇒ 不是轮询写错，是**通道选错**：一条永远走不通的路，功能等于不存在。
     * 这与 3.16.32 给「临时下车判熄火」修的坑一字不差，结论照抄：只走扫码线。
     *
     * ## 它做什么
     *   ① `vehicleRealTimeRequest` 触发、拿 requestSerial；**每采到一份有效快照就重新触发一次**；
     *   ② 每 [intervalMs] 一次 `vehicleRealTimeResult`，最多 [maxPolls] 次；
     *      ★ 3.20.31（用户 2026-10-27「窗口期 60 秒」）：调用方传的是
     *      `BleRuntime.doorStartCloudMaxPolls()`（按 60s 窗算出来的 **60 次**），
     *      不再是写死的 5 次 —— 5 次只覆盖 8 秒，人还没走到车门窗就关了。
     *   ③ 读到 `leftFrontDoor == 1`（主驾驶门开）立即返回，
     *      同一条报文的 `powerGear == 3` 一并带回 —— 调用方据此保住
     *      「车已上电就不再补发 0x02」的安全闸，云端判据不能成为绕过它的后门。
     *
     * ## ★★★ 3.20.38（用户 2026-10-27，三个诊断包定案）：**60 次轮询其实只采样 1 次**
     *
     * 病灶（3.20.37 及以前）：只在上边触发**一次** request，拿到一个串号后，
     * 后面 60 次 `vehicleRealTimeResult` **全查同一个串号**。
     * 而 fact（diag-20261027-192238 量化）：19:20:05 布防 → 19:20:47 才出现下一个 request，
     * **42 秒里 request 发了 0 次、result 打了 40 次**。
     * 云端对同一个串号返回的是**那一次的快照**，不会因为多问几遍就变新 ⇒
     * 采样点只有布防后那 1 秒（人还在 -60 没到车门，门当然关着），
     * 之后人拉门 / 上车 / 上电的 44 秒**一次也没采到**。
     *
     * 对照（同一个包，同一小时）：`getStatusNow` 走同一条云端接口、但它**每次都重新 request** ——
     * 19:19:08 `powerGear=3` → 19:19:13 `powerGear=1`，**5 秒就抓到**。
     * ⇒ 不是云端抓不到瞬时事件，是我们自己没再去问。
     *
     * 修法：**每采到一份有效快照就把串号作废、下一轮重新触发**（`needNewSerial`）。
     * 节奏变成「触发 → 查到值 → 触发 → 查到值」，60 次窗 ⇒ 约 30 次真采样（每 2 秒一次）。
     * 顺带把 `time` 换算成**数据龄**打进日志，并加 [DOOR_STALE_SEC] 新鲜度闸。
     *
     * ## 字段口径（与账户线同源，权威 pybyd_china `models/realtime.py`）
     *   · `leftFrontDoor`：0=关 / 1=开 / -1=未上报；
     *   · `leftFrontDoorLock`：1=未锁 / 2=已锁（解锁后仍是 2 ⇒ 云端没刷新，door 值不可信）；
     *   · `powerGear`：3 = ON（已上电）；
     *   · `time`：车机把数推上云的时刻（秒级 epoch）。`0` = 还没推上来；
     *     与当前时间差 = **数据龄**，超过 [DOOR_STALE_SEC] 一律不采信（陈旧快照）。
     *
     * ⚠ 读不到只如实返回 `open=false` + 实际读了几次，**不替调用方断言"没人拉门"**
     *   （可能是没扫码会话 / 车机没上报 / 云端给旧缓存 / 真没拉）。整窗结束时另打一行
     *   「采信 N 次 / 陈旧 M 次 / 触发 K 次串号」，让下一次排查一眼看出是哪一种。
     */
    suspend fun awaitDriverDoorOpen(
        maxPolls: Int = 5,
        intervalMs: Long = 1_000L
    ): com.qinl.car.pub.byd.BydLocal.DoorProbeResult = withContext(Dispatchers.IO) {
        val (c, vin, vb) = prep() ?: throw WatchApiError("本机没有可用的扫码授权记录")
        val version = c.appVersion ?: WatchApiClient.WATCH_APP_VERSION

        fun intOf(m: Map<String, Any?>, k: String): Int? {
            val v = m[k] ?: return null
            return (v as? Number)?.toInt() ?: v.toString().trim().toIntOrNull()
        }

        var serial = ""
        var needNewSerial = true
        var poll = 0
        var reqOk = 0
        var freshPolls = 0
        var stalePolls = 0
        var lastPowered: Boolean? = null
        var lastDoor: Int? = null
        var lastLock: Int? = null

        fun msgOf(e: Throwable) = e.message?.take(70) ?: e.javaClass.simpleName

        while (poll < maxPolls) {
            if (poll > 0) delay(intervalMs)
            poll++

            /* ① 换串号（3.20.38 核心）：
               `vehicleRealTimeResult` 返回的是**该 requestSerial 对应的那一份快照**，
               不是「当前最新」。3.20.37 及以前只在开头 request 一次、后面 60 次全查同一个串号
               ⇒ 60 次"轮询"实质只有 1 次采样（实测见下方 3.20.38 注释）。
               现在：拿到一次有效值就立刻换新串号，每次采样都是新触发出来的。 */
            if (needNewSerial) {
                val got = try {
                    netWrap("拉门判据·触发") {
                        c.vehicleRealTimeRequest(vin, vb.energyType, version, vb.tboxVersion)
                    }.optString("requestSerial", "")
                } catch (e: Throwable) {
                    AppLog.add("[$TAG] 拉门判据·第 $poll 次触发失败：${msgOf(e)}")
                    ""
                }
                if (got.isNotEmpty()) {
                    serial = got
                    needNewSerial = false
                    reqOk++
                } else if (serial.isEmpty()) {
                    continue   // 一个串号都没有，这一轮没法查
                }
            }

            /* ② 读这份串号的结果。刚触发的那一次多半还是 time=0（车机还没推上来），
               下一轮再查同一个串号即可 —— 不浪费轮次，也不重复触发。 */
            val r = try {
                netWrap("拉门判据·轮询") {
                    c.vehicleRealTimeResult(
                        vin, vb.energyType, vb.tboxVersion, serial, version, c.support ?: ""
                    )
                }
            } catch (e: Throwable) {
                // 单次失败不打断整条判据：还有下一次机会（最常见是息屏瞬间的 DNS/超时）
                AppLog.add("[$TAG] 拉门判据·第 $poll 次取车况失败：${msgOf(e)}")
                continue
            }
            val m = jsonToMap(r)
            val t = (m["time"] as? Number)?.toLong()
                ?: m["time"]?.toString()?.trim()?.toLongOrNull() ?: 0L
            if (t == 0L) {
                // 不每轮打：一窗 60 次会刷满诊断包
                if (poll <= 3 || poll % 10 == 0) {
                    AppLog.add("[$TAG] 拉门判据·第 $poll 次：车机还没把数推上云（time=0）→ 不采信")
                }
                continue
            }

            val ageSec = System.currentTimeMillis() / 1000 - t
            val d = intOf(m, "leftFrontDoor")
            val lk = intOf(m, "leftFrontDoorLock")
            val pg = intOf(m, "powerGear")
            val pw = pg?.let { it == 3 }
            if (pg != null) lastPowered = pw

            /* ③ 新鲜度闸（3.20.38 新增）：`time != 0` 只能证明「车机曾把数推上云」，
               **拦不住陈旧快照** —— diag-20261027-191114 实证 19:10:18 拿到的
               `time=1793098742` 是 18:59:02 的数据，滞后 11 分 16 秒。
               这种数据里的 door=0 毫无意义，必须丢掉并重新触发。 */
            if (ageSec > DOOR_STALE_SEC) {
                stalePolls++
                if (stalePolls == 1 || poll == maxPolls || poll % 10 == 0) {
                    AppLog.add(
                        "[$TAG] 拉门判据·第 $poll/$maxPolls 次：读到 ${ageSec}s 前的陈旧快照" +
                            "（门=$d 锁=$lk 上电=$pg）→ 不采信，重新触发"
                    )
                }
                needNewSerial = true
                continue
            }
            freshPolls++

            if (d == 1) {
                AppLog.add(
                    "[$TAG] 拉门判据·第 $poll 次：leftFrontDoor=1（主驾驶门开）→ 命中" +
                        "｜上电=$pg 锁=$lk 数据龄=${ageSec}s 串号=${serial.take(8)}…"
                )
                return@withContext com.qinl.car.pub.byd.BydLocal.DoorProbeResult(true, pw, poll)
            }

            /* ★★★ 3.20.31（用户 2026-10-27 窗口 60 秒）：**不能每轮都打一行**
               （一次解锁就刷 57 行日志，诊断包会被灌满）。
               只在三种时机落笔：第 1 次 / 读到值变了 / 每 10 轮一条进度。
               ★ 3.20.38：值变了要把锁位一起带上 —— 解锁后 `leftFrontDoorLock` 该从 2 变 1，
                 不变说明云端压根没刷新（这是判断"真没开门"还是"数据没来"的唯一依据）。 */
            val changed = lastDoor != d || lastLock != lk
            if (poll == 1 || changed || poll % 10 == 0) {
                AppLog.add(
                    "[$TAG] 拉门判据·第 $poll/$maxPolls 次：" +
                        (if (d == null) "leftFrontDoor 字段缺失" else "leftFrontDoor=$d（不是 1）") +
                        " 锁=$lk 上电=$pg 数据龄=${ageSec}s" +
                        (if (poll % 10 == 0 && !changed) "（窗内继续等）" else "")
                )
            }
            lastDoor = d
            lastLock = lk
            needNewSerial = true   // 这份快照已经用过了，下一轮换新的
        }
        AppLog.add(
            "[$TAG] 拉门判据·整窗结束：${poll} 次里采信 $freshPolls 次（陈旧 $stalePolls 次）" +
                "，共触发 $reqOk 次串号"
        )
        com.qinl.car.pub.byd.BydLocal.DoorProbeResult(false, lastPowered, poll)
    }

    /** 把扫码会话里的车牌/车型写进 CredentialManager（账户线同键；为空才写，避免互踩）。
     *
     *  ★ 3.15.114（用户 2026-10-14：「数据是能出来的 但是没有车型」）：
     *    ① 会话里没车牌/车型（旧会话扫码那一刻云端没下发 / 3.15.113 前落的盘）
     *       → **主动重拉** vehicleInfo/watchBlueInfo 深挖补写，不再只认扫码那一刻的快照；
     *    ② 挖到 → 记日志；挖不到 → 把两个端点的原始响应前 400 字符打进日志
     *       （候选键名 + 原始响应同屏，下次扫码即可按真实键名修正候选名单）。 */
    private fun persistPlateModel() {
        try {
            val o = JSONObject(CredentialManager.get(WatchQrService.SESSION_KEY, "{}"))
            var plate = o.optString("plate", "").trim()
            var model = o.optString("model", "").trim()
            var dirty = false
            if (plate.isEmpty() || model.isEmpty()) {
                val dug = digPlateModel()
                if (dug != null) {
                    if (plate.isEmpty() && dug.first.isNotEmpty()) {
                        plate = dug.first; o.put("plate", plate); dirty = true
                    }
                    if (model.isEmpty() && dug.second.isNotEmpty()) {
                        model = dug.second; o.put("model", model); dirty = true
                    }
                    if (dug.third.isNotEmpty()) {
                        o.put("brand", dug.third); dirty = true
                    }
                }
            }
            if (dirty) CredentialManager.put(WatchQrService.SESSION_KEY, o.toString())
            if (plate.isNotEmpty() && CredentialManager.get("car_plate", "").trim().isEmpty()) {
                CredentialManager.put("car_plate", plate)
                AppLog.add("[$TAG] 车牌已记录：$plate")
            }
            if (model.isNotEmpty() && CredentialManager.get("car_model", "").trim().isEmpty()) {
                CredentialManager.put("car_model", model)
                AppLog.add("[$TAG] 车型已记录：$model")
            }
            // ★ 3.16.x（用户「扫码线也要品牌」）：品牌号回灌 —— BrandOverride 是内存态，
            //   进程重启后靠这里从扫码会话恢复；键不是 "1"~"5" 被保守忽略，
            //   再回落按车型名判（认不出不动）。
            val bKey = o.optString("brand", "").trim()
            if (bKey.isNotEmpty()) com.qinl.car.pub.byd.BrandOverride.setBrandOverrideByVehicle(bKey)
            if (com.qinl.car.pub.byd.BrandOverride.brandKey.isEmpty()) {
                val cm = CredentialManager.get("car_model", "").trim()
                if (cm.isNotEmpty()) com.qinl.car.pub.byd.BrandOverride.setBrandOverrideByModel(cm)
            }
        } catch (_: Throwable) {}
    }

    /** 重拉 vehicleInfo/watchBlueInfo 深挖车牌/车型（Pair<plate, model>；两个都挖不到返回 null）。
     *  候选键与 [WatchQrService.fetchKeyMaterial] 的 PLATE_KEYS/MODEL_KEYS 同源并扩充。 */
    private fun digPlateModel(): Triple<String, String, String>? {
        val c = client() ?: return null
        val PLATE_KEYS = arrayOf(
            "autoPlate", "plateNo", "plateNumber", "plate", "licensePlate",
            "auto_plate", "carPlate", "vehiclePlate", "carNumber"
        )
        val MODEL_KEYS = arrayOf(
            "modelName", "displayModelName", "vehicleName", "model", "model_name",
            "vehicleModel", "seriesName", "autoTypeName", "brandName",
            // ★ 3.16.x（2026-10-16 键名树实证）：watch 域车型字段真名
            "autoType"
        )
        // ★ 3.16.x：品牌号候选（vehicleBasic 实证键 = vehicleBrand）
        val BRAND_KEYS = arrayOf("vehicleBrand", "vehicle_brand", "brandFlag")
        fun deepStr(src: Any?, keys: Array<String>): String {
            val hit = LinkedHashSet<String>()
            fun walk(x: Any?, depth: Int) {
                if (x == null || depth > 6) return
                when (x) {
                    is JSONObject -> {
                        for (k in keys) {
                            val s = x.optString(k, "")
                            if (s.isNotEmpty() && s != "null" && s != "0") hit.add(s)
                        }
                        for (k in x.keys()) walk(x.opt(k), depth + 1)
                    }
                    is org.json.JSONArray -> for (i in 0 until x.length()) walk(x.opt(i), depth + 1)
                }
            }
            walk(src, 0)
            return hit.firstOrNull().orEmpty()
        }
        var v: JSONObject? = null
        var w: JSONObject? = null
        try { v = c.vehicleInfo() } catch (t: Throwable) {
            AppLog.add("[$TAG] 补挖：vehicleInfo 失败（${t.message ?: t.javaClass.simpleName}）")
        }
        try { w = c.watchBlueInfo() } catch (t: Throwable) {
            AppLog.add("[$TAG] 补挖：watchBlueInfo 失败（${t.message ?: t.javaClass.simpleName}）")
        }
        val plate = deepStr(v, PLATE_KEYS).ifEmpty { deepStr(w, PLATE_KEYS) }
        val model = deepStr(v, MODEL_KEYS).ifEmpty { deepStr(w, MODEL_KEYS) }
        val brand = deepStr(v, BRAND_KEYS).ifEmpty { deepStr(w, BRAND_KEYS) }
        if (plate.isEmpty() && model.isEmpty()) {
            AppLog.add(
                "[$TAG] 车牌/车型未取到（候选键无命中）。vehicleInfo=" +
                    (v?.toString()?.take(400) ?: "(请求失败)") +
                    " watchBlueInfo=" + (w?.toString()?.take(400) ?: "(请求失败)")
            )
            return null
        }
        AppLog.add("[$TAG] 补挖车牌/车型：plate=${plate.ifEmpty { "(无)" }} model=${model.ifEmpty { "(无)" }} brand=${brand.ifEmpty { "(无)" }}")
        return Triple(plate, model, brand)
    }

    // ───────────────────────── 云控 ─────────────────────────

    /**
     * ★ 3.15.114（用户截图：扫码线全部功能报「连不上服务器，检查…服务器地址对不对」）：
     * 把 watch 域 HTTP 底层异常包成**带真因的中文** [WatchApiError]。
     *
     * 为什么必须包：watch 线直连比亚迪云（dilinkwatchapp-cn.byd.auto），本 App
     * **没有**「服务器地址」这个设置项 —— 底层 UnknownHostException 冒泡到
     * CloudCmdQueue 的 `FriendlyError.fromException` 会被翻成
     * 「连不上服务器，检查…设置页的服务器地址对不对」，把用户引向一个
     * 根本不存在的设置，真因（手机网络/DNS）反而看不见。
     */
    private suspend fun <T> netWrap(what: String, block: suspend () -> T): T {
        try {
            return block()
        } catch (e: Throwable) {
            if (e is WatchApiError) throw e
            val n = e.javaClass.simpleName
            val m = e.message.orEmpty()
            // ★★★ 3.16.44（用户「按用户体验优先级修复」#6）：DNS 解析失败**不再 0 秒判死**。
            //   现场实锤（PLATE_0002 / 3.16.42 / 16:32:26 息屏）：自动解锁蓝牙 0.4s 失败，
            //   云端兜底 UnknownHostException **0.0s** 直接冒泡 —— 等都不等、试都不试，
            //   文案还甩锅「检查手机 WiFi/移动数据」。
            //   两条命：① 探测真实网络状态写进文案（真没网就直说，别冤枉用户）；
            //           ② 网络在 ⇒ 等 1.5s（息屏 Doze 下网络唤醒要几秒）重试一次。
            //   ⚠ UnknownHost = 请求**根本没发出去** ⇒ 重发不会造成重复控车，重试是安全的。
            if (n.contains("UnknownHost") || m.contains("Unable to resolve host", true)) {
                val st = netStateText()
                if (st == NET_NONE_TEXT) {
                    AppLog.add("[$TAG] $what DNS 失败且确认无网络 → 如实报「无可用网络」")
                    throw WatchApiError("手机当前没有可用网络 —— 自动控车的云端兜底发不出去（蓝牙侧失败原因见上一条台账）")
                }
                AppLog.add("[$TAG] $what DNS 解析失败（网络=$st）→ 1.5s 后重试一次")
                delay(1500)
                return try {
                    block()
                } catch (e2: Throwable) {
                    if (e2 is WatchApiError) throw e2
                    AppLog.add("[$TAG] $what DNS 重试仍失败：${e2.javaClass.simpleName}:${e2.message}")
                    throw WatchApiError("手机解析不了比亚迪云域名（dilinkwatchapp-cn.byd.auto）——" +
                        "网络状态：$st，重试仍失败。检查手机 WiFi / 移动数据是不是真的能上网")
                }
            }
            val why = when {
                n.contains("Connect") || m.contains("Connection refused", true) ->
                    "连不上比亚迪云（连接被拒）—— 稍后再试"
                n.contains("SSL") || n.contains("Certificate") ->
                    "与比亚迪云的安全连接失败—— 稍后再试，或检查系统时间是否准确"
                n.contains("SocketTimeout") || m.contains("timeout", true) ->
                    "等比亚迪云回话超时了 —— 稍后再试"
                else -> null
            }
            if (why != null) {
                AppLog.add("[$TAG] $what 网络失败（$n：$m）→ 包装为中文真因")
                throw WatchApiError(why)
            }
            throw e
        }
    }

    private const val NET_NONE_TEXT = "无可用网络"

    /** ★ 3.16.44：一句话网络状态（配合 netWrap 的 DNS 失败重试 / 失败台账）。 */
    private fun netStateText(): String = try {
        val ctx = appCtx
        val cm = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val nw = cm?.activeNetwork
        if (nw == null) NET_NONE_TEXT
        else {
            val cap = cm.getNetworkCapabilities(nw)
            when {
                cap == null -> "网络未就绪"
                cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi已连"
                cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "数据已连"
                else -> "有网络(其他传输)"
            }
        }
    } catch (_: Throwable) { "网络状态未知" }

    /**
     * 扫码会话版云控。返回值与 [com.qinl.car.pub.byd.BydLocal.command] 同构：
     * `ack` = "success"（车端确认）/ "unconfirmed"（云端已受理未回执）/ 抛异常（失败）。
     *
     * 支持动作：watch 域指令全集（3.15.113 实测翻案，见 [CMD_TYPE] 注释）——
     *   lock/unlock/ac_on/ac_off/find/flash/windows/air_vent/start/off/trunk_open/trunk_close/booking_air。
     *
     * ★ 3.15.113：remoteControl 对 FINDCAR/OPENTRUNK 等指令的响应**没有 uuid 字段**
     *   （云端 code=0 即受理，车端照常执行 —— 用户实测「车辆动作了」）。
     *   无 uuid 时不再抛错，直接按「已下发给云端」返回（跳过回执轮询）。
     *
     * @param args 透传 CloudCmdQueue 的参数；ac_on 读 args["temp"]（摄氏度，缺省 22）
     */
    suspend fun command(action: String, args: Map<String, String> = emptyMap()): Map<String, Any?> =
        withContext(Dispatchers.IO) {
            val type = CMD_TYPE[action]
                ?: throw WatchApiError(unsupportedText(action))
            val (c, vin, vb) = prep() ?: throw WatchApiError("本机没有可用的扫码授权记录")
            val version = c.appVersion ?: WatchApiClient.WATCH_APP_VERSION
            val pwd = c.passWord
            if (pwd.isNullOrEmpty()) {
                throw WatchApiError("授权记录里没有云控口令（passWord）—— 请重新扫码授权一次")
            }

            // 串号：10 分钟内的复用；否则先触发一次车况拿新串号（官方同逻辑：
            //   没有新鲜 vehicleRealTime 串号，remoteControl 会被云端拒）。
            val serial = freshSerial()
                ?: netWrap("车况触发") {
                    c.vehicleRealTimeRequest(vin, vb.energyType, version, vb.tboxVersion)
                }.optString("requestSerial", "").also { rememberSerial(it) }
            if (serial.isEmpty()) throw WatchApiError("拿不到车况串号（requestSerial），无法云控")

            // 唤醒车机（失败不阻断 —— 车可能醒着）
            runCatching {
                netWrap("唤醒") { c.remoteAwake(vin) }
            }.onFailure { AppLog.add("[$TAG] 唤醒失败（继续下发）：${it.message}") }

            // 控制参数：空调开=温度参数集，其余=全零
            val params = if (type == "OPENAIR") {
                val rawTemp = args["temp"]?.trim()?.toIntOrNull()
                val temp = rawTemp?.coerceIn(AIR_TEMP_MIN, AIR_TEMP_MAX) ?: 22
                if (rawTemp != null && rawTemp !in AIR_TEMP_MIN..AIR_TEMP_MAX) {
                    AppLog.add("[$TAG] 空调温度 $rawTemp 超出 $AIR_TEMP_MIN~$AIR_TEMP_MAX，已收敛为 $temp")
                }
                airParams(temp, vb.airType)
            } else {
                ZERO_PARAMS
            }

            // 下发
            val resp = netWrap("云控下发") {
                c.remoteControl(vin, vb.tboxVersion, serial, vb.autoType, pwd, type, params, version)
            }
            val uuid = resp.optString("uuid", "")
            if (uuid.isEmpty()) {
                // ★ 3.15.113（用户实测翻案）：云端 code=0 但响应无 uuid —— 车端照常执行
                //   （FINDCAR/OPENTRUNK/CLOSETRUNK/RUNENGINENODRIVE/FLASHLIGHTNOWHISTLE 实测如此）。
                //   没有流水号就无从轮询回执，直接按「已下发给云端」返回，不误报失败。
                //   ★ 3.20.10（diag-20261025-020447）：实测**全指令集**都回空 `{}`
                //   （lock/unlock/windows/air_vent/flash/start/off 共 14 条，0 次轮询、0 次车端确认）
                //   ⇒ 不再是「个别指令如此」，而是 watch 域控制接口的普遍现象。
                //   ★★★ 3.20.11（diag-20261025-021349 定案）：**回执这条路彻底放弃**。
                //   3.20.10 试过用自己的 `requestSerial` 去 `remoteControlResult` 反查，
                //   4/4 全回 `code=2 网络繁忙`；而账户域 `byd/BydCar.kt` 有 163 次核对，
                //   那个端点永远只回 `code=0` + 4 个字段、**从不含 controlState/res**。
                //   ⇒ 比亚迪这个 HTTP 接口本身不下发执行终态（官方 App 靠 MQTT 推送拿结果），
                //     不是字段名错、不是 serial 传法错 —— 再试下去只是白烧请求。
                //   ⇒ 那个探测请求已删除（每次白花 ~600ms 且必然 code=2）。
                //   真正的「车已执行」确认改由 [com.qinl.car.pub.CloudAckConfirm] 在后台
                //   用车况反推（下发后 ~6 秒拉一次车况比对，达成才改判成功）。
                AppLog.add("[$TAG] 云控 $action → 云端已受理（该通道不回执，转车况复核）：" + resp.toString().take(200))
                return@withContext mapOf("ack" to "unconfirmed")
            }

            // 轮询回执：明文含 "res":2 = 成功；"res":3 = 车端执行失败；其余继续等
            for (i in 0 until CTRL_POLL) {
                val plain = netWrap("回执轮询") {
                    c.remoteControlResultPlain(vin, vb.tboxVersion, uuid, type, version)
                }
                if (plain.contains("\"res\":2")) {
                    AppLog.add("[$TAG] 云控 $action → 车端已确认（res=2）")
                    return@withContext mapOf("ack" to "success")
                }
                if (plain.contains("\"res\":3")) {
                    throw WatchApiError("车端执行失败（res=3）：车辆可能离线或拒绝了该指令")
                }
                if (i < CTRL_POLL - 1) delay(CTRL_GAP_MS)
            }
            AppLog.add("[$TAG] 云控 $action → 云端已受理、${CTRL_POLL} 轮轮询未出终态（转车况复核）")
            mapOf("ack" to "unconfirmed")
        }

    /** 动作不在 watch 指令表里（理论不会发生——3.15.113 起指令全集与账户域对齐）。 */
    private fun unsupportedText(action: String): String =
        "「$action」没有对应的云端指令名，请反馈给开发者"

    private fun freshSerial(): String? {
        val s = lastSerial
        if (s.isEmpty()) return null
        if (System.currentTimeMillis() - lastSerialAt > SERIAL_TTL_MS) return null
        return s
    }

    private fun rememberSerial(s: String) {
        if (s.isNotEmpty()) {
            lastSerial = s
            lastSerialAt = System.currentTimeMillis()
        }
    }

}
