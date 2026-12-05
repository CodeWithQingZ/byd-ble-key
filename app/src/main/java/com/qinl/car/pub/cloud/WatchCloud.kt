package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        "BOOKINGAIR" to "BOOKINGAIR",
        // ★★★ 3.22.03（用户「检查方向盘加热 座椅功能 是否也对齐了」）：
        //   **扫码域原来根本没有这一条** —— 备车发 seat_climate 时直接抛
        //   「不支持的指令」，冬季座椅加热 / 方向盘加热、夏季座椅通风一直全废。
        "seat_climate" to "VENTILATIONHEATING",
        "seat" to "VENTILATIONHEATING",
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

    /** 车窗透气用的控制参数（协议标定原样：四个窗各降到 5）。
     *
     *  ★★★ 3.24.68 实测定案：`air_vent` 走云端一直"受理成功但车不动"，
     *  五个诊断包里全是 `云端已受理：{}` + `车况未见变化（窗已关）`。
     *  原因是只发了 [ZERO_PARAMS]（17 个全 0 字段），**没带 downWindows\\***。
     *  DOWNWINDOW 要单独补这四个键，值写死 "5"（透气档，不是全降）。
     *  ⚠ 请求体里没有 functionNo —— 3.24.67 猜的 1027 已证伪，不要再加。 */
    val DOWNWINDOW_PARAMS: String = JSONObject().apply {
        put("downWindowsZq", "5")   // 左前
        put("downWindowsYq", "5")   // 右前
        put("downWindowsZh", "5")   // 左后
        put("downWindowsYh", "5")   // 右后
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
    /**
     * ★★★ 3.22.03：座椅 / 方向盘参数（`VENTILATIONHEATING`），逐字段照协议参数表
     * `SeatClimateParams`。
     *
     * 三条硬规矩（不照做就会被云端判非法）：
     *   ① **必须整包下发** —— 所有座位字段一次带全，漏一个就拒；
     *   ② 命令档位与状态回读**方向相反**：`1=高 2=低 3=关`，`0` = 该车无此功能；
     *   ③ `chairType` 指定本次改哪个座位："1"主驾 / "2"副驾 / "5"方向盘，`remoteMode` 恒为 1。
     *
     * 方向盘只有 **开/关**（1=开 3=关），没有高低档 —— 前端传 2（低）也按开处理。
     */
    private fun seatParams(args: Map<String, String>): String {
        /* ★ 3.22.04：**区分「没传」和「传了 0」**。
           没传 ⇒ 用参考实现的默认值（加热 3=关、通风 0=不参与）；
           传了 0 ⇒ 原样发 0，意思是"这一路别动"——方向盘那条命令靠它避免顺手关掉主驾座椅。 */
        fun a(k: String): Int? = args[k]?.trim()?.toIntOrNull()?.coerceIn(0, 3)
        fun v(k: String): Int = a(k) ?: 0
        val chair = args["chairType"]?.trim()?.takeIf { it.isNotEmpty() } ?: "1"
        /* ★★★ 3.22.04（用户 diag-20261110：「**座椅通风测试是加热**」「加热档位不可靠」）：
           这里原来把「没指定的通道」一律填 **3（关）**，而两个公开实现都不是这么写的 ——

             协议参数表 `SeatClimateParams`
               main_heat=3, **main_ventilation=0**, copilot_heat=3, **copilot_ventilation=0**
             另一独立实现 `SeatClimateParams`
               mainHeat=3, **mainVentilation=0**, copilotHeat=3, **copilotVentilation=0**

           两个独立实现**都**给通风通道默认 0、给加热通道默认 3。语义分工很清楚：
             · **3 = 明确关掉这一路**
             · **0 = 这一路不参与本次动作（N/A / no action）**
           服务端的 `to_command_level()` 对无数据项也明确返回 0，注释写的就是 "no action"。

           我们发成 3，等于每次动通风时都顺手对加热发一句"关"，而 0/3 在**这台车**上到底怎么解释
           并没有实车核对过 —— 用户看到的就是"点通风、座椅在加热"，以及"档位忽高忽低"。
           现在按两个参考实现统一：**没选的通道发 0，不替车机做决定**。 */
        return JSONObject().apply {
            put("chairType", chair)
            put("remoteMode", 1)
            put("mainHeat", a("heat") ?: 3)
            put("mainVentilation", a("vent") ?: 0)
            /* ★ 3.24.54：副驾默认值 3 = **关**，等于每动一次主驾就顺手把副驾关掉。
               改成 0（这一路不参与）；真要关副驾时调用方会显式传 3。 */
            put("copilotHeat", a("copilotHeat") ?: 0)
            put("copilotVentilation", a("copilotVent") ?: 0)
            put("lrSeatHeatState", v("lrHeat"))
            put("lrSeatVentilationState", v("lrVent"))
            put("rrSeatHeatState", v("rrHeat"))
            put("rrSeatVentilationState", v("rrVent"))
            /* ★ 3.24.54：区分「没传」和「传了 0」——
               没传 ⇒ 3（参考实现的默认：关）；传 0 ⇒ 0（这一路不参与，别动它）。
               以前一律 `>0 ? 1 : 3`，于是「只开主驾座椅」那条命令会顺手把方向盘关掉。 */
            put("steeringWheelHeatState", a("swHeat")?.let { if (it > 0) 1 else 0 } ?: 3)
        }.toString()
    }

    /** 分钟数 → 官方时长档位码：1=10min 2=15 3=20 4=25 5=30（不足 10 按 10 算）。 */
    fun spanCode(minutes: Int): Int = when {
        minutes <= 10 -> 1
        minutes <= 15 -> 2
        minutes <= 20 -> 3
        minutes <= 25 -> 4
        else -> 5
    }

    /**
     * ★★★ 3.22.02（用户「去查阅资料，网上去找」→ 查到海外域实车验证实现）：
     *
     * 参数集换成海外域同源协议（`ClimateStartParams`）
     * **实车验证过**的那一套，而不是从手表 App 手抄的 17 字段：
     *
     *     mainSettingTemp / copilotSettingTemp / cycleMode / remoteMode /
     *     timeSpan / airAccuracy / airConditioningMode / airSet
     *
     * 三处关键修正：
     *   ① **键名 `cycleMode`，不是 `circleMode`**。手表域抄来的那个键云端**根本不认**，
     *      所以循环从上线到现在一直是"原样不动"（看起来永远内循环）。
     *      取值：**1 = 外循环（fresh），2 = 内循环（recirculate）**。
     *   ② **`airSet` 必须显式给 null**（remoteMode=4 即时开启时）。协议原话：
     *      "Immediate mode requires airSet: null in the payload."
     *   ③ `timeSpan` 1~5 = 10/15/20/25/30 分钟（`_DURATION_TO_CODE`，与 3.21.98 一致）。
     *
     * 温度仍按 ℃-16（本车 17~33 对应档位 1~17），这一段 3.21.96 已实车验证生效，不动。
     *
     * @param tempC     目标温度 17~33
     * @param airType   vehicleBasic.airType（保留入参，当前参数集不再依赖它）
     * @param minutes   时长分钟数（10/15/20/25/30），转成 timeSpan 档位码
     * @param cycleMode 1=外循环 / 2=内循环（前端 Params.cycle 同口径）
     */
    fun airParams(tempC: Int, airType: String, minutes: Int = 1, cycleMode: Int = 2): String {
        val t = tempC.coerceIn(AIR_TEMP_MIN, AIR_TEMP_MAX)
        val delta = t - 16
        val cyc = if (cycleMode == 1) 1 else 2
        return JSONObject().apply {
            put("mainSettingTemp", delta)
            put("copilotSettingTemp", delta)
            /* ★★★ 3.23.37（用户 2026-11-13：「空调内外循环 之前有一版是确定能调了 现在又调不了」）
           ── **循环字段同时发两个键**。
           原因：这个字段在两份参考实现里**名字不同**，而我们在两者之间来回摆过两次：
             · 官方 `WatchControlParamsMap`（扫码/watch 域，就是本文件 [ZERO_PARAMS] 照拄的那份）：**circleMode**，0=内 / 1=外
               —— 3.22.00 用的就是它，当时用户实车反馈「能调」。
             · 协议 `ClimateStartParams`（**账号域**参考实现）：**cycleMode**，1=外 / 2=内
               —— 3.22.02 改成了它，从此内外循环又调不了。
           两次都是「换掉另一个」，于是一定有一次是错的。两个键**表达同一个意图、方向不冲突**
           （外：circleMode=1 / cycleMode=1；内：circleMode=0 / cycleMode=2），
           云端不认识的键会被忽略 ⇒ **两个都发，哪个真管用都能生效**。
           ⚠ 3.21.93 曾说「多塞字段会让整包被判非法」—— 那一次的真因是 `timeSpan=20` 超出 1~5 档位（见
             BydCar.acParams 的注释），不是多了一个键。档位码已修，这里不再担心。 */
        put("circleMode", if (cyc == 1) 1 else 0)
        put("cycleMode", cyc)
            put("remoteMode", 4)
            put("timeSpan", spanCode(minutes))
            put("airAccuracy", 1)
            put("airConditioningMode", 1)
            put("airSet", JSONObject.NULL)
        }.toString()
    }

    /** 车况结果轮询：最多 6 轮 × 1.2s 起（官方同参；车把数推上云要 3~6 秒）。 */
    private const val RT_POLL = 6
    private const val RT_GAP_MS = 1200L

    /* ★★★ 3.26.141+（按手表 App 原生方式改写）：车况没就绪时**指数退避**，不是固定间隔猛打。
       手表 dex 实证 `ExponentialBackoffRetryPolicy` + `DELAY_MILLIS_100/200/300/1000/2000`：
       车机推数要 3~6 秒，第 1 次 1.2s 太早，越往后间隔越大，命中车机真正推上来的那一刻。
       1.2s → 2.4s → 4.8s（封顶 4.8s），6 轮累计约 18s，覆盖诊断里的冷启动首拉窗口。 */
    private fun rtBackoff(i: Int): Long =
        (RT_GAP_MS shl i.coerceAtMost(2)).coerceAtMost(4 * RT_GAP_MS)

    /* ★ 3.26.46（用户定案「每次拉云端数据都需要拉到及时的。不管是任何状态
       拉云端数据都需要唤醒车机」）：**每次 brief() 都先唤醒车机再触发轮询。**
       官方 App 刷新就会唤醒 TBOX——车机醒了才向云端推新快照；不唤醒只能拿到
       车机离线前最后那条缓存（PLATE_0034：落后 9.2 小时的旧锁位）。 */
    /** 唤醒后给车机的起身时间（TBOX 联网 + 上报要几秒）。 */
    private const val AWAKE_SETTLE_MS = 2_500L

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

    /**
     * ★ 3.24.03：「布防后头几轮就看到门开着」可以当成「刚拉开」的宽限轮数。
     *
     * 一窗约 2 秒一次真采样，3 轮 ≈ 6 秒 —— 正常「解锁 → 走到车门 → 拉门」不会这么快，
     * 但轮询启动本来就有延迟；给 3 轮足够覆盖「用户手比程序快」，再晚就是门本来就开着。
     */
    private const val FIRST_GRACE_POLLS = 3

    /** 串号有效期（内存持有；过期后下次云控自动重新触发车况取新串号）。 */
    private const val SERIAL_TTL_MS = 10 * 60 * 1000L

    @Volatile private var lastSerial: String = ""
    @Volatile private var lastSerialAt: Long = 0L

    /* ★★★ 3.26.141+（诊断「车况拉取失败-20261204-075848」code=29 定案）：
       扫码线 brief() 之前**没有串行锁**，桌面小组件刷新 + 界面刷新 + 位置联动
       多路并发触发 vehicleRealTimeRequest —— 云端对一辆车只保留「当前那次触发」，
       后一次把前一次的 requestSerial 顶掉，前一次拿作废的号去取 ⇒ 恒回 code=29。
       诊断实证：07:57~07:58 每 5~10s 一个新 request，失败/成功交错（谁最后触发谁拿到数据）。
       账户线 BydLocal.brief() 早有 realtimeGate 串行锁，一次 29 都没出 —— 照搬同一套。

       ① realtimeGate：整个「唤醒→触发→轮询→空调」流程独占，任何时刻只跑一路。
       ② 短缓存：**仅无参展示型调用**（!force && minTimeMs<=0，界面/小组件定时刷新）
         读写 —— CACHE_MS 内复用、成功才写入，削掉密集重复触发；
         判定型（force=true 或 minTimeMs>0：锁车复核 / awaitState / 微动 / 后备箱闸 /
         操作后校正…）走独立真值通道：**既不读缓存也不写缓存**，不同参数的调用彻底隔离。 */
    private val realtimeGate = Mutex()
    // 10s：覆盖诊断里 5~10s 间隔的展示型密集轮询；判定类不吃不写缓存，不受影响。
    private const val BRIEF_CACHE_MS = 10_000L
    @Volatile private var briefCacheAt: Long = 0L
    @Volatile private var briefCache: Map<String, Any?>? = null

    /** applicationContext（WatchChan.init 要用）。扫码成功 / watchKeyRefresh / doStatusWatch 时 attach。 */
    @Volatile private var appCtx: Context? = null

    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    // ───────────────────────── 会话恢复 ─────────────────────────

    /* ★★★ 3.24.16（用户 2026-11-17）：**扫码线登录失效必须让用户看见**。

       现场（diag-20261117-191049 / PLATE_0031）：19:16~19:25 云端所有请求都回
       `code=9002 / 9003「登录失效，请重新扫码登录」`，而这个状态**只在日志里出现**：
       界面上一切正常，用户以为云端可用。

       危害不是"少个功能"——老钥匙车 `hasDk=false`，没有 0x3D 回执，
       「到底锁没锁上」100% 依赖云端复核；自动解锁的兜底也走云端。
       云端静默失效 ⇒ **蓝牙一次失败就直接罚站**，而且用户完全不知道为什么。

       ⇒ 这里只做一件事：把"最近一次登录失效"记下来（时刻 + 错误码 + 原文），
         由 WebBridge 交给界面显示红条。任何一次成功响应都会清掉它。 */
    @Volatile private var loginLostAt: Long = 0L
    @Volatile private var loginLostCode: String = ""
    @Volatile private var loginLostMsg: String = ""

    fun markLoginLost(code: String, msg: String) {
        if (loginLostAt > 0L && loginLostCode == code) return
        loginLostAt = System.currentTimeMillis()
        loginLostCode = code
        loginLostMsg = msg
        com.qinl.car.pub.AppLog.add("[WatchCloud] ⚠ 云端登录失效（code=$code $msg）→ 界面已提示重新扫码")
    }

    /** 只有"从失效恢复"时才记日志，避免每次成功都刷屏。 */
    fun clearLoginLost() {
        if (loginLostAt <= 0L) return
        loginLostAt = 0L
        loginLostCode = ""
        loginLostMsg = ""
        com.qinl.car.pub.AppLog.add("[WatchCloud] ✓ 云端登录已恢复（不再提示重新扫码）")
    }

    fun isLoginLost(): Boolean = loginLostAt > 0L

    fun loginLostJson(): String = try {
        org.json.JSONObject()
            .put("lost", if (loginLostAt > 0L) 1 else 0)
            .put("code", loginLostCode)
            .put("msg", loginLostMsg)
            .put("at", loginLostAt)
            .toString()
    } catch (_: Throwable) { "{\"lost\":0}" }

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
        force: Boolean = false,
    ): Map<String, Any?> = withContext(Dispatchers.IO) {
      realtimeGate.withLock {
        /* ★ 不同参数的调用彻底分开：缓存通道只给「无参展示型」（界面/小组件定时刷新），
           一串密集请求里首拉写缓存、窗口内复用 —— 中间那些重复拉取本就没意义。
           判定型（force=true 或 minTimeMs>0：锁车复核 / 微动判定 / 操作后校正 /
           awaitState / 云控核实…）走独立真值通道：既不读缓存，拉取成功后也不写缓存。
           两类参数互不污染 —— 展示型永远只读自己那份，判定型永远拿本次触发的真数据。 */
        val displayOnly = !force && minTimeMs <= 0L
        if (displayOnly) {
            val cached = briefCache
            if (cached != null && System.currentTimeMillis() - briefCacheAt < BRIEF_CACHE_MS) {
                AppLog.add("[$TAG] 车况走 ${BRIEF_CACHE_MS / 1000}s 缓存（${(System.currentTimeMillis() - briefCacheAt)}ms 前）→ 跳过触发，避免并发顶号")
                return@withLock cached
            }
        }
        val (c, vin, vb) = prep() ?: throw WatchApiError("本机没有可用的扫码授权记录")
        val version = c.appVersion ?: WatchApiClient.WATCH_APP_VERSION
        val maxPoll = pollMax.coerceAtLeast(1)

        /* ★ 3.26.46：**先唤醒车机，再触发车况**（任何状态都唤醒，官方同款）。
           车机醒着时 remoteAwake 秒回、无感；离线时这一步把 TBOX 叫起来，
           后面的触发/轮询拿到的才是刚推上云的新快照。 */
        try { netWrap("唤醒") { c.remoteAwake(vin) } } catch (e: Throwable) {
            AppLog.add("[$TAG] 唤醒没成（不影响车况拉取）：${e.message}")
        }
        delay(AWAKE_SETTLE_MS)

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
        /* ★★★ 3.26.141+（按手表 App 原生方式改写，替换旧的「换串号猛打」）：
           手表 dex 与账户线 BydCar 的共同经验——**serial 是「同一次触发」的关联键，
           中途换号云端当新请求，依旧查无结果**。车机没推新快照的三种表现：
             · 云端回 code=29（暂无车况数据）
             · time==0（车机从没推过 / 这一串号还没上报）
             · time 早于 minTimeMs（推上来的是旧快照）
           三者本质是同一件事「车机还没把新数推上来」⇒ **保持同 serial、指数退避再等**，
           不再每次换号重触发（那正是密集 29 的放大器，且请求数不降）。
           只吞这三类；9002/9003 登录失效、224 拒绝等其它 WatchApiError 照旧上抛。 */
        var data: JSONObject? = null
        var notReady = 0
        var code29 = 0
        var stale = 0
        for (i in 0 until maxPoll) {
            val r = try {
                netWrap("车况轮询") {
                    c.vehicleRealTimeResult(
                        vin, vb.energyType, vb.tboxVersion, serial, version, c.support ?: ""
                    )
                }
            } catch (e: WatchApiError) {
                if (e.message?.startsWith("code=29") == true) {
                    code29++; notReady++
                    AppLog.add(
                        "[$TAG] 车况第 ${i + 1}/$maxPoll 次：云端回 29（车机还没推新快照）" +
                            "→ 同串号退避 ${rtBackoff(i)}ms 再等（29×$code29）"
                    )
                    if (i < maxPoll - 1) delay(rtBackoff(i))
                    continue
                }
                throw e   // 其它业务错误（登录失效/拒绝等）照旧上抛
            }
            val tRaw = r.opt("time")
            val tv = (tRaw as? Number)?.toLong()
                ?: tRaw?.toString()?.trim()?.toLongOrNull() ?: 0L
            if (tv == 0L) {
                notReady++
                AppLog.add("[$TAG] 车况第 ${i + 1}/$maxPoll 次：time==0（车机还没推）→ 同串号退避 ${rtBackoff(i)}ms")
                if (i < maxPoll - 1) delay(rtBackoff(i))
                continue
            }
            if (minTimeMs > 0L && tv * 1000L < minTimeMs) {
                stale++; notReady++
                AppLog.add(
                    "[$TAG] 车况第 ${i + 1}/$maxPoll 次：快照 time=$tv 早于要求 " +
                        "${minTimeMs / 1000}（滞后 ${(System.currentTimeMillis() - tv * 1000L) / 1000}s）" +
                        "→ 陈旧，同串号退避 ${rtBackoff(i)}ms 等新快照"
                )
                if (i < maxPoll - 1) delay(rtBackoff(i))
                continue
            }
            data = r; break
        }

        /* 兜底（唯一的「重新触发」机会，对齐账户线「唤醒后再取」）：
           整轮 maxPoll 次同串号退避都没拿到新快照 ⇒ 说明这个串号车机确实没推上来，
           此时才唤醒车机 + 换一个新串号再取一轮。一轮里最多 1 次重触发，不再逐次换号。 */
        if (data == null && notReady > 0) {
            AppLog.add(
                "[$TAG] 首轮 $maxPoll 次同串号都没拿到新快照（29×$code29 / 陈旧×$stale）" +
                    "→ 唤醒车机 + 换新串号重取一轮（兜底，仅此一次）"
            )
            try { netWrap("兜底唤醒") { c.remoteAwake(vin) } } catch (e: Throwable) {
                AppLog.add("[$TAG] 兜底唤醒没成（不影响重取）：${e.message}")
            }
            delay(AWAKE_SETTLE_MS)
            val s2 = try {
                netWrap("兜底重触发") {
                    c.vehicleRealTimeRequest(vin, vb.energyType, version, vb.tboxVersion)
                }.optString("requestSerial", "")
            } catch (_: Throwable) { "" }
            if (s2.isNotEmpty()) { serial = s2; rememberSerial(s2) }
            for (j in 0 until maxPoll) {
                val r2 = try {
                    netWrap("兜底轮询") {
                        c.vehicleRealTimeResult(
                            vin, vb.energyType, vb.tboxVersion, serial, version, c.support ?: ""
                        )
                    }
                } catch (e: WatchApiError) {
                    if (e.message?.startsWith("code=29") == true) {
                        if (j < maxPoll - 1) delay(rtBackoff(j))
                        continue
                    }
                    throw e
                }
                val t2 = (r2.opt("time") as? Number)?.toLong()
                    ?: r2.opt("time")?.toString()?.trim()?.toLongOrNull() ?: 0L
                if (t2 == 0L || (minTimeMs > 0L && t2 * 1000L < minTimeMs)) {
                    if (j < maxPoll - 1) delay(rtBackoff(j))
                    continue
                }
                data = r2
                break
            }
        }
        /* ★★★ 3.26.141+（借鉴「看得懂的失败提示」）：这串 message 会一路冒泡到前端
           toast「车况刷新失败：…」，所以必须说人话 + 给可操作建议，不再用
           「云端回 29 / 同串号退避」这类内部黑话。诊断排障靠上面逐条 AppLog，
           不靠这句 toast。等待口径按本实现的退避≈18s + 兜底重取一轮，不是固定 7s。 */
        if (data == null) throw WatchApiError(
            when {
                code29 > 0 || stale > 0 ->
                    "车辆当前离线或处于休眠：云端暂无车况数据（已尝试唤醒，等待约 20 秒仍未上报）。" +
                        "把车开到有信号的地方、或上电一次唤醒后再试；若官方 App 也刷不出来，就是车端没联网。"
                else -> "车况刷新超时（车机未上报，请稍后重试）"
            }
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
        val result = com.qinl.car.pub.byd.BydLocal.toAppBrief(raw, hvacMap)
        // 只有展示型（无参）调用写缓存；判定型（force/minTimeMs>0）拉到的真值
        // 留在自己这次调用里返回，不写进展示缓存池 —— 不同参数的调用彻底隔离。
        if (displayOnly && result.isNotEmpty()) {
            briefCache = result
            briefCacheAt = System.currentTimeMillis()
        }
        result
      }
    }

    /**
     * ★★★ 3.22.21：**等车况到达目标状态**（扫码线版，与 [com.qinl.car.pub.byd.BydLocal.awaitState] 同义）。
     *
     * ## 为什么需要它
     *
     * `CloudLockChain` 有三处「等熄火 / 等锁上」，一直调的是 `BydLocal.awaitState`（账号域
     * `withSession`）。扫码用户一进那里就抛 `NotConfigured`，被 `catch` 成 false ——
     * 表现就是「锁车复核永远说没锁上 → 幂等重发 → 还是没锁上 → 报『车辆未执行』」，
     * 而车其实早就锁好了。
     *
     * ## 实现差异（有意为之，不是偷懒）
     *
     * 账号线有独立的 realtime 端点，能"触发一次 + 每秒问同一串号"，一秒一次很轻。
     * 扫码线没有等价的轻量端点 —— 只能整份 [brief] 重取（触发 + 轮询 + 空调快照）。
     * 所以这里**把 [intervalMs] 当最小间隔**，且**首次立刻取一次**（多数场景首帧就达标，
     * 一秒都不多花），只有没达标才进循环。
     *
     * ★ 新鲜度闸：每轮传 `minTimeMs = 本次调用开始时刻 - 2s`。
     *   减 2 秒是因为车机把数推上云的时刻通常比我们发指令早一点点；
     *   不减的话，锁车那一秒的快照会卡在闸门外，白白多轮一轮。
     *
     * @param what      "off"(熄火) / "ac_off"(关空调) / "windows"(关车窗) / "lock"(锁车)
     * @return true=已达成；false=超时未达成
     * @throws WatchApiError 本机没有扫码会话（与 [brief] 一致，调用方自行 catch）
     */
    suspend fun awaitState(
        what: String,
        timeoutMs: Long = 10_000L,
        intervalMs: Long = 1_000L
    ): Boolean = withContext(Dispatchers.IO) {
        // 会话缺失是永久性失败 —— 在开跑前就抛，而不是空转到超时再返回 false，
        // 让上层能区分「复查失败(null)」和「确认未达成(false)」（CloudLockChain 依赖这个区分）。
        if (!hasSession()) throw WatchApiError("本机没有可用的扫码授权记录")

        val deadline = System.currentTimeMillis() + timeoutMs
        var first = true
        do {
            if (!first) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0L) return@withContext false
                delay(minOf(intervalMs, left))
            }
            first = false

            val b = try {
                // pollMax=2：只取最新一份，不为了"等齐"耗掉整个超时窗
                brief(minTimeMs = System.currentTimeMillis() - 2_000L, pollMax = 2)
            } catch (_: Throwable) {
                null
            }

            if (b != null && com.qinl.car.pub.byd.BydLocal.stateReached(what, b)) {
                return@withContext true
            }
        } while (System.currentTimeMillis() < deadline)

        false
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

    /* ───────────────────── 预约充电（★★★ 3.24.37 扫码域直发） ───────────────────── */

    /**
     * ★★★ 3.24.37（用户「预约充电。账户登录的能用，扫码的肯定也能用。」）：
     * 扫码会话域预约充电下发。海外 App DEX 实证 smartCharge 端点族路径全品牌一致
     * ⇒ watch 域按同族加 watch/ 前缀直发；字段与账户域同源。
     * 受理后响应带串号 → 轮询 changeResult（res=2 终态成功，同账户域 6 轮 × 2s 口径）；
     * 没带串号 → 按受理上报（unconfirmed，如实不谎报成功）。
     *
     * @throws WatchApiError 没扫码会话 / 通道不可用 / 云端拒绝（code!=0）
     */
    suspend fun smartChargeSave(
        startHm: String, endHm: String, chargeWay: String, enabled: Boolean,
        pollMax: Int = 6, sleep: suspend (Long) -> Unit = { delay(it) },
    ): Map<String, Any?> = withContext(Dispatchers.IO) {
        val (c, vin, _) = prep() ?: throw WatchApiError("本机没有可用的扫码授权记录")
        val fields = linkedMapOf(
            "startChargeTime" to startHm,
            "endChargeTime" to endHm,
            "chargeWay" to chargeWay,
            "status" to if (enabled) "1" else "0",
            "timeZone" to ""
        )
        val r = netWrap("预约充电下发") { c.smartChargeSave(vin, fields) }
        AppLog.add("[$TAG] 预约充电（扫码域）受理：" + r.toString().take(200))
        val serial = r.optString("requestSerial", "").ifEmpty { r.optString("uuid", "") }
        if (serial.isEmpty()) {
            // 没回串号，没法轮询终态 —— 如实按「受理未确认」上报
            return@withContext linkedMapOf(
                "sent" to true, "ok" to true, "unconfirmed" to true,
                "serial" to "", "resp" to jsonToMap(r))
        }
        var lastRes: String? = null
        for (i in 0 until pollMax) {
            sleep(2000L)
            val p = try { netWrap("预约充电轮询") { c.smartChargeResult(vin, serial) } }
                catch (e: Throwable) { AppLog.add("[$TAG] 预约充电轮询第${i + 1}轮失败：${e.message}"); continue }
            lastRes = p.opt("res")?.toString()
            when (lastRes) {
                "2" -> return@withContext linkedMapOf(
                    "sent" to true, "ok" to true, "serial" to serial, "resp" to jsonToMap(r))
                "3" -> throw WatchApiError("预约充电下发被拒（res=3）—— 车端未接受该计划")
                else -> continue
            }
        }
        linkedMapOf(
            "sent" to true, "ok" to false, "unconfirmed" to true,
            "serial" to serial, "lastRes" to (lastRes ?: ""), "resp" to jsonToMap(r))
    }

    /**
     * ★★★ 3.24.37：扫码域读预约充电计划（homePage）。
     * 返回结构与账户域 BydCar.chargingHome 同构：顶层平铺 + smartChargeDto/smartJourneyDto
     * 子 Map（前端 cbRefreshSnap 解析零改动）。云端没回这两个 dto 时带 raw 原文。
     */
    suspend fun smartChargeHome(): Map<String, Any?> = withContext(Dispatchers.IO) {
        val (c, vin, _) = prep() ?: throw WatchApiError("本机没有可用的扫码授权记录")
        val r = netWrap("预约充电读取") { c.smartChargeHome(vin) }
        val out = LinkedHashMap<String, Any?>()
        out["vin"] = vin
        for (k in listOf("smartChargeDto", "smartJourneyDto")) {
            val dto = r.optJSONObject(k)
            if (dto != null) out[k] = jsonToMap(dto)
        }
        if (out.size == 1) out["raw"] = r.toString()
        out
    }

    /**
     * ★★★ 3.26.119（2026-12-02 用户实证）：车辆最后上报位置（watch 域，纯只读）。
     *   `watch/vehicleInfo/gps/locationRequestService` 内层仅 vin，实测返回
     *   latitude / longitude / gpsTimeStamp / onlineStatus。不触发车机、不改车状态。
     *   返回 Map 键名对齐账号域 BydCar.fetchVehicleLocation，便于前端统一解析。
     */
    suspend fun gpsLocation(): Map<String, Any?> = withContext(Dispatchers.IO) {
        val (c, vin, _) = prep() ?: throw WatchApiError("本机没有可用的扫码授权记录")
        val r = netWrap("车辆位置") { c.vehicleLocation(vin) }
        val out = LinkedHashMap<String, Any?>()
        out["vin"] = vin
        // 真实字段：latitude / longitude / gpsTimeStamp / onlineStatus
        for (k in listOf("latitude", "longitude", "gpsTimeStamp", "longitude", "onlineStatus")) {
            val v = r.opt(k)
            if (v != null && v != JSONObject.NULL) out[k] = v
        }
        // 兼容账号域命名：lat/lng
        if (!out.containsKey("latitude") && r.has("lat")) out["latitude"] = r.opt("lat")
        if (!out.containsKey("longitude") && r.has("lng")) out["longitude"] = r.opt("lng")
        AppLog.add("[$TAG] 车辆位置 ▶ ${out.toString().take(200)}")
        if (out.size <= 1) out["raw"] = r.toString()
        out
    }

    /**
     * ★★★ 3.24.53（用户「我是扫码版本，要用扫码打通预约充电」）：**只读探针**。
     *
     * 试 `watch/control/rc/getBookingList`（rc 族已实证存在，列表接口按同族规律补前缀）。
     * 成功 → 返回解析后的 Map（`allowSetting` / `configData` / `listInfo`）；
     * 失败 → 返回 null，**不抛**（探针不能把页面主流程带崩）。
     * 成败都落一条 AppLog，用真实返回码判断 watch 域到底有没有预约能力。
     */
    suspend fun bookingListProbe(): Map<String, Any?>? = withContext(Dispatchers.IO) {
        try {
            val (c, vin, _) = prep() ?: return@withContext null
            val r = netWrap("预约列表探测") { c.bookingList(vin) }
            AppLog.add("[$TAG] 预约列表探测 ▶ watch/control/rc/getBookingList 可用：" + r.toString().take(300))
            jsonToMap(r)
        } catch (e: Throwable) {
            AppLog.add("[$TAG] 预约列表探测 ✗ watch/control/rc/getBookingList：" +
                (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    /**
     * ★★★ 用户 2026-10-26（诊断 `diag-20261026-235333` 定位）：**「拉门上电」的云端判据**。
     *
     * ## 为什么必须放在扫码线（这条注释是本功能唯一的成因记录，别再挪回账户线）
     * 3.20.26 第一版把它写成了 `BydLocal.awaitDriverDoorOpen()`（账户域 `withSession`）。
     * 而本 App 的产品前提就是**不要比亚迪账号密码**、只有扫码会话（3.16.32 定案）。
     * 现场日志铁证（PLATE_0001 / 02:00:00:00:00:01）：
     *   · `拉门上电：云端判据异常：还没填比亚迪账号 / 密码` × 6 次，每次都 `云端 0 次都没读到…`；
     *   · 同一分钟里 `[WatchCloud] 车况 OK：106 字段` —— **扫码线本来就是通的**。
     * ⇒ 不是轮询写错，是**通道选错**：一条永远走不通的路，功能等于不存在。
     * 这与 3.16.32 给「临时下车判熄火」修的坑一字不差，结论参照：只走扫码线。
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
     * ## 字段口径（与账户线同源，权威口径：服务端字段模型 realtime）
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
            /* ★ 3.24.03（用户 2026-11-17）：「应该是主驾驶门开才上电」——
               另外三个门也读出来，用来区分「拉主驾门」和「开后门/副驾门」。 */
            val otherOpen = listOf(
                intOf(m, "rightFrontDoor"),
                intOf(m, "leftRearDoor"),
                intOf(m, "rightRearDoor"),
            ).filter { it == 1 }.size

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
                /* ★★★ 3.24.03（用户 2026-11-17）：**必须是这一窗里「关→开」的那个沿**。
                 *
                 * 原来只要任何一次采样读到 `leftFrontDoor == 1` 就命中 —— 门在布防前就开着
                 * （人还在车里 / 刚下车没关 / 车机把多门聚合上报）同样会命中，
                 * 这就是「任意门开都上电」在云端判据下的成因。
                 *
                 * 现在只认两种：
                 *   ① 上一份采信快照是 0、这一份是 1 —— 明确的 关→开 沿；
                 *   ② 本窗第一份采信快照就是 1 —— 只在前 [FIRST_GRACE_POLLS] 轮认
                 *      （用户拉门比布防快，正常也就差一两秒），再往后就是「本来就开着」。
                 */
                val isEdge = lastDoor == 0
                val firstGrace = lastDoor == null && poll <= FIRST_GRACE_POLLS
                if (isEdge || firstGrace) {
                    AppLog.add(
                        "[$TAG] 拉门判据·第 $poll 次：leftFrontDoor 0→1（主驾驶门开）→ 命中" +
                            (if (otherOpen > 0) "｜同帧另有 $otherOpen 扇门开着（多门齐开）" else "") +
                            "｜上电=$pg 锁=$lk 数据龄=${ageSec}s 串号=${serial.take(8)}…"
                    )
                    return@withContext com.qinl.car.pub.byd.BydLocal.DoorProbeResult(true, pw, poll)
                }
                // 门是开着的，但不是本窗刚拉开的 → 不认，记一次证据后继续等
                if (poll == 1 || poll % 10 == 0) {
                    AppLog.add(
                        "[$TAG] 拉门判据·第 $poll 次：leftFrontDoor=1，但${if (lastDoor == null) "布防时门就已经开着" else "上一份是 $lastDoor，没有 0→1 的沿"}→ 不认" +
                            "（只认本窗内「关→开」；上电=$pg 锁=$lk 其它门开=$otherOpen）"
                    )
                }
                lastDoor = d
                lastLock = lk
                needNewSerial = true
                continue
            }
            // 主驾门没开、别的门开了 ⇒ 明确不是「拉主驾门」，留一行证据（排查用户报的误触发）
            if (otherOpen > 0 && poll <= 3) {
                AppLog.add(
                    "[$TAG] 拉门判据·第 $poll 次：其它门有 $otherOpen 扇开着，leftFrontDoor=$d → 不触发"
                )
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
                /* ★★★ 3.21.96：原来只有 `toIntOrNull()` —— 传进来 "28.0"（Double.toString）
                   就解析失败静默回落 22℃，车机怎么都是 22。现在先按整数解，解不动再按小数解，
                   仍然解不动才用默认值，并且**一定留一行日志**，不再默默吞掉。 */
                val rawText = args["temp"]?.trim().orEmpty()
                val rawTemp = rawText.toIntOrNull()
                    ?: rawText.toDoubleOrNull()?.let { Math.round(it).toInt() }
                val temp = rawTemp?.coerceIn(AIR_TEMP_MIN, AIR_TEMP_MAX) ?: 22
                if (rawTemp == null) {
                    if (rawText.isNotEmpty()) {
                        AppLog.add("[$TAG] 空调温度参数无法解析：\"$rawText\" → 回落默认 ${temp}℃")
                    }
                } else if (rawTemp !in AIR_TEMP_MIN..AIR_TEMP_MAX) {
                    AppLog.add("[$TAG] 空调温度 $rawTemp 超出 $AIR_TEMP_MIN~$AIR_TEMP_MAX，已收敛为 $temp")
                }
                val mins = args["min"]?.trim()?.toIntOrNull()?.coerceIn(1, 60) ?: 1
                // cycle：1=外循环 / 2=内循环（前端 Params.cycle 与 cycleMode 同口径，直接透传）
                val cyc = if (args["cycle"]?.trim()?.toIntOrNull() == 1) 1 else 2
                val ap = airParams(temp, vb.airType, mins, cyc)
                AppLog.add(
                    "[$TAG] 空调参数 OPENAIR → 目标 ${temp}℃ · 时长 ${mins} 分（档位 ${spanCode(mins)}）· " +
                        "${if (cyc == 1) "外循环" else "内循环"}(circleMode=${if (cyc == 1) 1 else 0}" +
                        "/cycleMode=$cyc) · $ap"
                )
                ap
            } else if (type == "VENTILATIONHEATING") {
                val sp = seatParams(args)
                AppLog.add("[$TAG] 座椅参数 VENTILATIONHEATING → $sp")
                sp
            } else if (type == "DOWNWINDOW") {
                // ★ 3.24.68：透气必须带四个 downWindows*，否则云端收下但不执行
                AppLog.add("[$TAG] 透气参数 DOWNWINDOW → $DOWNWINDOW_PARAMS")
                DOWNWINDOW_PARAMS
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
