package com.qinl.car.pub

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★★ 3.15.82（用户 2026-10-11）：「整一个高级设置。把所有能调的参数放出来，并且附上说明。
 *   连点关于 5 次才能调出。」
 *
 * ## 它是什么
 *   全 App 里那些**原本写死在代码里的可调参数**（扫描窗口 / 超时 / 重试 / 周期 / 阈值 …）的
 *   **统一存储 + 元数据表**。做这件事是为了：现场调参不用再改代码 → 重新打包 → 重装，
 *   在车里点几下就生效（绝大部分参数是**每轮现读**，改完下一轮即用，不用重启 App）。
 *
 * ## 怎么生效（这是关键，别以为只有界面）
 *   各模块的常量已从 `const val X = 200` 改成 `val X: Long get() = AdvancedConfig.long("scan.roundMs")`
 *   —— 即**读常量 = 读这里的 prefs**。所以：
 *     · 界面上改一个值 → 写进 prefs → 下一次代码读该常量时就是新值；
 *     · 恢复默认 = 从 prefs 删掉该键 → getter 自动回落到表里的 `def`（= 代码原本的硬编码值）。
 *   ⇒ 表里的 `def` **必须**与该参数在代码里原先的硬编码值逐字一致，否则"恢复默认"会漂。
 *
 * ## 为什么不放在 CredentialManager
 *   这些不是凭据，走 Keystore 加密是浪费；而且 [BleScanService] 的 200ms 判定循环要频繁读它，
 *   必须是**最便宜**的一层（普通 SharedPreferences，值全在内存 map 里）。
 *
 * ## 边界（什么**不**放进来）
 *   协议地基类常量——车控码标定表、厂商 ID、服务/特征 UUID、云端端点 EP_*、上报的 App 版本号——
 *   **一律不放开**：它们不是"可调参数"，改错 = 控车直接失效。本表只收「改了有意义、且改错能自查」的量。
 */
object AdvancedConfig {

    const val PREFS = "qinl_advanced"

    /** 参数值类型（前端据此选控件）。 */
    enum class Kind { INT, LONG, BOOL, DOUBLE, TEXT }

    /**
     * 一条可调参数。
     *
     * @param key   存储键（也是前端与桥方法的唯一标识，稳定不变）
     * @param group 分组 id（见 [GROUPS]）
     * @param label 界面显示名
     * @param desc  一句话说明：它管什么、调大调小各有什么后果（**必填，这就是"附上说明"**）
     * @param kind  值类型
     * @param def   默认值（**= 代码里原本硬编码的值**，字符串形式；"恢复默认"即回落它）
     * @param unit  单位（展示用，如 ms / 次 / dBm）
     * @param min   最小值（数值型；空 = 不限，前端不夹但后端仍夹防手改）
     * @param max   最大值（同上）
     * @param step  步进（数值型；空 = 1）
     */
    data class Param(
        val key: String,
        val group: String,
        val label: String,
        val desc: String,
        val kind: Kind,
        val def: String,
        val unit: String = "",
        val min: String = "",
        val max: String = "",
        val step: String = ""
    )

    /** 分组（前端按这个顺序折叠展示）。 */
    data class Group(val id: String, val label: String)

    val GROUPS: List<Group> = listOf(
        Group("scan",  "蓝牙扫描"),
        Group("link",  "连接与让路"),
        Group("cdm",   "CDM 关联"),
        Group("trend", "靠近/远离判定"),
        Group("gate",  "运动与门控"),
        Group("cloud", "云端命令"),
        Group("log",   "日志与上报")
    )

    // ═══════════════════════════════════════════════════════════════════════
    // 参数总表。⚠ 每条 def 必须与代码里原本的硬编码值一致（见类注释"怎么生效"）。
    // ═══════════════════════════════════════════════════════════════════════
    private val PARAMS: List<Param> = listOf(

        // ── 蓝牙扫描（BleScanService）──────────────────────────────────────
        Param("scan.roundMs", "scan", "判定轮询间隔", "靠近判定的主循环步长（有运动传感器的机器）。调小＝解锁更快但更耗电、野值更多；调大＝省电但解锁迟钝。", Kind.LONG, "200", "ms", "50", "1000", "10"),
        Param("scan.roundMsNoSensor", "scan", "轮询间隔(无传感器)", "拿不到运动传感器时用的降级轮询步长（这类机器无法靠运动停扫描，只能降频省电）。", Kind.LONG, "500", "ms", "100", "2000", "50"),
        Param("scan.discoverWindowMs", "scan", "发现扫描窗口", "未连接时「扫一下看看车在不在」的单次扫描时长。调小＝更省电、发现变慢。", Kind.LONG, "500", "ms", "100", "5000", "100"),
        Param("scan.discoverGapMs", "scan", "发现扫描间隔", "两次发现扫描之间的停顿。调小＝发现更快但启动扫描更频繁（可能触发系统扫描配额）。", Kind.LONG, "3000", "ms", "500", "30000", "500"),
        Param("scan.stallMs", "scan", "扫描卡死重建阈值", "距上次收到任何扫描回调超过这么久，就判定「扫描被系统静默掐掉」并重建。调小＝恢复快但更耗电/更频繁 startScan。", Kind.LONG, "50000", "ms", "10000", "600000", "5000"),
        Param("scan.rebuildMinGapMs", "scan", "重建扫描最小间隔", "两次重建扫描之间的最小间隔（防抖）。太小会变成「重建→失败→再重建」的耗电死循环。", Kind.LONG, "20000", "ms", "2000", "300000", "1000"),
        Param("scan.warmupMs", "scan", "开扫零回调判定", "刚开扫后这么久内一条广播都没有，就认为「注册没真正投递」并重建。调小＝启动阶段恢复快。", Kind.LONG, "15000", "ms", "3000", "120000", "1000"),
        Param("scan.warmupRebuildMax", "scan", "预热最大重建次数", "同一次进程内「开扫零回调」最多重建几次（防止附近真没设备时无限重建）。", Kind.INT, "5", "次", "1", "50", "1"),
        Param("scan.watchdogMs", "scan", "扫描看门狗周期", "主线程上无条件跑、检查「扫描协程还在不在」的周期。", Kind.LONG, "30000", "ms", "5000", "300000", "1000"),
        Param("scan.notifRefreshMs", "scan", "通知刷新间隔", "前台通知栏/锁屏上「信号在跳」的刷新频率。调小更实时、更费电。", Kind.LONG, "2000", "ms", "500", "60000", "500"),
        Param("scan.rssiValidMin", "scan", "有效 RSSI 下限", "弱于这个值的帧按「没扫到」处理（不参与判定）。调高＝更抗噪但可能漏掉真实弱信号。", Kind.INT, "-95", "dBm", "-120", "-40", "1"),
        Param("scan.discoveryTtlMs", "scan", "发现列表有效期", "「附近车机」列表里一项多久算过期（只展示这个窗口内的）。", Kind.LONG, "60000", "ms", "5000", "600000", "5000"),
        Param("scan.autoActionCooldownMs", "scan", "云端自动动作冷却", "靠近/离开**自动**触发的云端动作之间的最小间隔（蓝牙不受它影响）。", Kind.LONG, "15000", "ms", "1000", "300000", "1000"),
        Param("scan.connLostLockMs", "scan", "断连判锁宽限", "曾经连上过、但失联超过这么久 → 判「人走远」→ 锁车。用来区分「真走远」和「偶尔一次重连」。", Kind.LONG, "30000", "ms", "3000", "600000", "1000"),
        Param("scan.connWindow", "scan", "中位窗样本数", "连接态 RSSI 的中位数窗口长度（抗单点野值：穿墙/口袋导致的偶发低值）。", Kind.INT, "6", "个", "1", "20", "1"),
        Param("scan.connNearConfirm", "scan", "解锁确认轮数", "连续这么多轮中位数达标才判「靠近」→ 解锁。调大＝更稳但解锁更慢。", Kind.INT, "2", "轮", "1", "10", "1"),
        Param("scan.macFilter", "scan", "已认车用MAC过滤", "开启后：当车机用**静态广播地址**（实测广播地址==绑定地址）时，进程内扫描改用「按设备地址(MAC)」单条过滤（入口就干净、不会收进附近别的比亚迪车）；随机地址车型自动回退到服务UUID过滤。", Kind.BOOL, "1"),
        Param("scan.mfrFilter", "scan", "随机地址用真身过滤", "开启后：当车机用**随机广播地址**（BLE3/U8 等）且已认到「真身 MAC」时，进程内扫描改用「按厂商数据真身」单条过滤——车多场景也只回调本车，不再收附近别的比亚迪车（解决「车多扫描慢」）。ROM 不支持时自动回退服务UUID过滤。", Kind.BOOL, "1"),

        // ── 连接与让路（GattProbe / MainActivity）──────────────────────────
        Param("gatt.reconnectMs", "link", "GATT 重连间隔", "断开后隔多久尝试重连。调大＝更省电、恢复慢。", Kind.LONG, "2000", "ms", "200", "60000", "100"),
        Param("gatt.reconnectFastMs", "link", "断链立即重连", "检测到断链后的**立即**重连延迟（不等一个完整周期）。", Kind.LONG, "300", "ms", "50", "10000", "50"),
        Param("gatt.autoRebuildMs", "link", "autoConnect 重建", "autoConnect 挂载超过这么久还没连上 → 重建客户端重挂一次（不手动 connect）。", Kind.LONG, "90000", "ms", "10000", "600000", "10000"),
        Param("gatt.alivePollMs", "link", "保活心跳间隔", "读一次设备名喂「24 秒空闲墙」。调大＝漏一次就可能超过 24 秒被判空闲断连。", Kind.LONG, "6000", "ms", "1000", "30000", "500"),
        Param("gatt.aliveRetryMax", "link", "心跳补发上限", "心跳失败后连续补发几次；连补这么多次仍不通，交给断开通知走重连。", Kind.INT, "2", "次", "0", "10", "1"),
        Param("gatt.linkStaleMs", "link", "亮屏假活判定", "亮屏时，超过这么久没刷新到活性时间戳 ⇒ 判「连着但已死」（修界面假显示「已连接」）。", Kind.LONG, "5000", "ms", "1000", "120000", "1000"),
        Param("cdm.pauseMs", "link", "CDM 让路时长", "手动「重新关联」前，断开车机让它恢复广播的时长（车机连着时不广播＝系统框里空）。", Kind.LONG, "150000", "ms", "10000", "900000", "5000"),

        // ── CDM 关联（CarCompanion）────────────────────────────────────────
        Param("cdm.namePattern", "cdm", "车机名匹配正则", "系统「配套设备」关联框按它筛车机（全匹配）。写太严会一个都列不出来。", Kind.TEXT, "(?i).*BYD.*BLE.*"),
        Param("cdm.maxAutoFails", "cdm", "自动弹框失败上限", "自动弹关联框连续失败这么多次后停手（防止每次开 App 都弹）。界面手动入口不受影响。", Kind.INT, "3", "次", "1", "99", "1"),

        // ── 靠近/远离判定（BleScanService 趋势方案）────────────────────────
        Param("trend.groupSamples", "trend", "每组采样数", "趋势方案里，多少个 200ms 采样打成「1 组」（默认 5 个 = 1 秒）。", Kind.INT, "5", "个", "1", "20", "1"),
        Param("trend.stillStep", "trend", "静止判定步长", "相邻组值差 ≤ 这个值（dB）就记一次「静止」。", Kind.INT, "2", "dB", "0", "30", "1"),
        Param("trend.stillGroups", "trend", "静止判组数", "连续这么多组都静止 ⇒ 判「人车无相对运动」⇒ 不控车。", Kind.INT, "5", "组", "1", "30", "1"),
        Param("trend.staleMs", "trend", "组链中断作废", "采样中断超过这么久 ⇒ 整条组链作废重来（防用很久以前的旧值判方向）。", Kind.LONG, "5000", "ms", "500", "120000", "500"),
        Param("trend.rateMin", "trend", "趋势速率阈值", "判定「正在明显靠近/远离」所需的信号变化速率下限。调高＝更难触发、更稳；调低＝更灵。", Kind.DOUBLE, "2.0", "dB/s", "0.1", "50", "0.1"),
        Param("trend.hystLock", "trend", "锁车迟滞速率", "已在近处时，再判「远离→锁车」所需的反向速率。挡的是走远途中的野生负向尖峰。", Kind.DOUBLE, "5.0", "dB/s", "0.1", "50", "0.1"),
        Param("trend.hystUnlock", "trend", "解锁迟滞速率", "已在远处时，再判「靠近→解锁」所需的正向速率。比锁车侧低（走回来时信号梯度本就平缓）。", Kind.DOUBLE, "2.5", "dB/s", "0.1", "50", "0.1"),

        // ── RSSI 净化与自适应迟滞（ProximityRssiFilter，参考咚咚钥匙判定引擎）──
        Param("prox.emaAlpha", "trend", "EMA 平滑系数", "RSSI 指数平滑系数（咚咚 0.2）。调小＝更平滑更稳但更滞后；调大＝更跟手但更抖。", Kind.DOUBLE, "0.2", "", "0.02", "1", "0.02"),
        Param("prox.regWindow", "trend", "回归窗口点数", "线性回归外推用的最近样本数（咚咚 12）。外推预测「当前时刻」的 RSSI，补偿采集延迟。", Kind.INT, "12", "点", "3", "30", "1"),
        Param("prox.outlierDb", "trend", "野值剔除门限", "实测值与回归预测值相差超过这么多 dB 就判为野值（咚咚 8dB），用降 alpha 阻尼。", Kind.INT, "8", "dB", "2", "30", "1"),
        Param("prox.maxReject", "trend", "连续野值上限", "连续这么多次被判野值后，强制接受并清空回归窗口（咚咚 3 次，防真实突变被一直当噪声压住）。", Kind.INT, "3", "次", "1", "20", "1"),
        Param("prox.hystOffsetMax", "trend", "动态偏移上限", "自适应迟滞偏移的绝对值上限（咚咚 15dB）。弱边界成功动作后按阈值边界调整、再缓慢衰减回零。", Kind.INT, "15", "dB", "0", "40", "1"),
        Param("prox.hystDecaySec", "trend", "偏移衰减周期", "动态偏移每隔这么久衰减 1dB 直至归零（咚咚 ≈60s）。", Kind.INT, "60", "s", "5", "600", "5"),

        // ── 运动与门控（MotionGate / CarStateGate / OccupancyCache）────────
        Param("motion.lockWindowMs", "gate", "自动锁车运动窗", "开「非运动不锁车」后，自动锁车前要求「最近这么久内有运动」，否则挡掉不锁。", Kind.LONG, "1000", "ms", "200", "30000", "100"),
        Param("motion.freshMs", "gate", "运动停止判定", "停止运动满这么久 ⇒ 判「已静止」（用于停扫描省电/锁车闸门）。", Kind.LONG, "30000", "ms", "3000", "600000", "1000"),
        Param("carstate.freshMs", "gate", "车况新鲜窗", "控车前置校验里，车况数据超过这么久就算「陈旧」不可信。", Kind.LONG, "20000", "ms", "3000", "600000", "1000"),
        Param("carstate.trunkMemoMs", "gate", "后备箱记忆窗", "记住「后备箱刚开过」的时长，用于幂等跳过重复命令。", Kind.LONG, "900000", "ms", "60000", "7200000", "60000"),
        Param("occupancy.freshMs", "gate", "座椅占用缓存期", "座椅有人/无人的缓存新鲜期。", Kind.LONG, "600000", "ms", "10000", "7200000", "10000"),

        // ── 云端命令（CloudCmdQueue / BydCar）────────────────────────────
        Param("cloud.timeoutMs", "cloud", "单条命令超时", "一条云端指令从入队到放弃等待的总时限。调大＝白等；调小＝可能误判「失败」。", Kind.LONG, "30000", "ms", "5000", "180000", "1000"),
        Param("cloud.maxWaiting", "cloud", "队列上限", "云端命令最多排队这么多条，超过直接如实拒绝（不再假装已受理）。", Kind.INT, "8", "条", "1", "99", "1"),
        Param("cloud.guardMs", "cloud", "自动动作最小间隔", "**仅自动路径**：同动作短时间内重复会被拦在入队之前（不打云端，避免撞风控）。", Kind.LONG, "10000", "ms", "500", "120000", "500"),
        Param("cloud.riskCooldownMs", "cloud", "风控冷却", "**仅自动路径**：撞上云台风控后，这么久内不再重复打（越打越黑）。到点自动放行。", Kind.LONG, "20000", "ms", "1000", "600000", "1000"),
        Param("cloud.pollTimes", "cloud", "控车确认轮数", "下发控车后轮询「执行结果」的总轮数。实测车端终态回得慢，调大＝白等。（见 BydCar 注释）", Kind.INT, "2", "轮", "1", "20", "1"),
        Param("cloud.pollMs", "cloud", "控车轮询间隔", "控车确认的轮询间隔（对齐官方 poll_interval 1.5s）。", Kind.LONG, "1500", "ms", "200", "20000", "100"),
        Param("cloud.pinTtlMs", "cloud", "PIN 免密缓存", "控车 PIN 的本地免密缓存时长。调小＝更安全但更频繁走 PIN 校验、消耗配额。", Kind.LONG, "600000", "ms", "60000", "3600000", "60000"),
        Param("cloud.realtimePollTimes", "cloud", "车况轮询次数", "刷新车况时的轮询次数。", Kind.INT, "10", "次", "1", "60", "1"),

        // ── 日志与上报（LogUploader / AppLog）────────────────────────────
        Param("log.keepDays", "log", "日志保留天数", "本机日志文件保留多少天（超期自动清理）。", Kind.INT, "7", "天", "1", "90", "1"),
        Param("log.maxLines", "log", "内存日志行数", "内存里保留的最近日志行数（导出/上传的内容窗口）。", Kind.INT, "500", "行", "100", "20000", "100"),
        Param("log.autoPeriodMs", "log", "自动上传周期", "后台自动上传运行日志的周期（默认 24 小时）。", Kind.LONG, "86400000", "ms", "600000", "604800000", "60000"),
        Param("log.autoFirstDelayMs", "log", "首次上传延迟", "启动后多久做第一次自动上传。", Kind.LONG, "90000", "ms", "5000", "900000", "5000"),
        Param("notify.mediaStyle", "notify", "通知改媒体形态", "开启后：常驻通知变成「媒体控制卡片」形态，锁屏直接露出 解锁/上锁/后备箱/自动化 四颗大按钮（部分国产 ROM 后台保活不住时，媒体会话能多拿一层 Doze 豁免）。默认关。⚠ 会顶掉原通知的多行状态仪表盘，且系统媒体面板会把它当「在播放」，介意别开。", Kind.BOOL, "0")
    )

    private val INDEX: Map<String, Param> = PARAMS.associateBy { it.key }

    @Volatile
    private var prefs: SharedPreferences? = null

    /** 幂等；在 [QinlApp.onCreate] 调一次即可。任何入口进来前都已就绪。 */
    fun init(ctx: Context) {
        if (prefs != null) return
        prefs = try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
    }

    // ── 读（热路径入口：ctx 未就绪时一律回落默认值，绝不抛）────────────────

    /** 原始字符串；null = 从未设置过（用默认）。 */
    private fun raw(key: String): String? = try {
        prefs?.getString(key, null)
    } catch (_: Throwable) {
        null
    }

    private fun defOf(key: String): String = INDEX[key]?.def ?: ""

    fun long(key: String): Long = raw(key)?.toLongOrNull() ?: defOf(key).toLongOrNull() ?: 0L

    fun int(key: String): Int = raw(key)?.toIntOrNull() ?: defOf(key).toIntOrNull() ?: 0

    fun double(key: String): Double = raw(key)?.toDoubleOrNull() ?: defOf(key).toDoubleOrNull() ?: 0.0

    /** 布尔用 "1"/"0" 存。 */
    fun bool(key: String): Boolean {
        val v = raw(key) ?: return defOf(key) == "1" || defOf(key).equals("true", true)
        return v == "1" || v.equals("true", true)
    }

    /** 文本：空串视为「用默认」（正则/路径这类，空值是无效配置）。 */
    fun text(key: String): String {
        val v = raw(key)
        return if (v.isNullOrEmpty()) defOf(key) else v
    }

    // ── 写 ────────────────────────────────────────────────────────────────

    /** 写入一个参数（会按表里的 min/max 夹取数值；未知 key 忽略）。返回是否成功。 */
    fun set(key: String, value: String): Boolean {
        val p = INDEX[key] ?: return false
        val v = when (p.kind) {
            Kind.INT, Kind.LONG -> {
                val n = value.trim().toLongOrNull() ?: return false
                clampLong(n, p.min, p.max).toString()
            }
            Kind.DOUBLE -> {
                val n = value.trim().toDoubleOrNull() ?: return false
                clampDouble(n, p.min, p.max).toString()
            }
            Kind.BOOL -> if (value == "1" || value.equals("true", true)) "1" else "0"
            Kind.TEXT -> value
        }
        return try {
            prefs?.edit()?.putString(key, v)?.apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 单条恢复默认（= 从 prefs 删掉该键，getter 自动回落 def）。 */
    fun reset(key: String) {
        try {
            prefs?.edit()?.remove(key)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 全部恢复默认。 */
    fun resetAll() {
        try {
            prefs?.edit()?.clear()?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 某参数当前是否被改过（与默认不同）。 */
    fun isDirty(key: String): Boolean = raw(key) != null

    private fun clampLong(n: Long, minS: String, maxS: String): Long {
        var v = n
        minS.toLongOrNull()?.let { if (v < it) v = it }
        maxS.toLongOrNull()?.let { if (v > it) v = it }
        return v
    }

    private fun clampDouble(n: Double, minS: String, maxS: String): Double {
        var v = n
        minS.toDoubleOrNull()?.let { if (v < it) v = it }
        maxS.toDoubleOrNull()?.let { if (v > it) v = it }
        return v
    }

    // ── 给界面用 ──────────────────────────────────────────────────────────

    /** 全部参数（含当前值）导成 JSON，供「高级设置」页渲染。 */
    fun dump(): String = try {
        val groupsArr = JSONArray()
        for (g in GROUPS) {
            val items = JSONArray()
            for (p in PARAMS) {
                if (p.group != g.id) continue
                items.put(JSONObject().apply {
                    put("key", p.key)
                    put("label", p.label)
                    put("desc", p.desc)
                    put("kind", p.kind.name)
                    put("unit", p.unit)
                    put("min", p.min)
                    put("max", p.max)
                    put("step", p.step)
                    put("def", p.def)
                    put("value", curValue(p))
                    put("dirty", isDirty(p.key))
                })
            }
            groupsArr.put(JSONObject().apply {
                put("id", g.id)
                put("label", g.label)
                put("items", items)
            })
        }
        JSONObject().put("groups", groupsArr).toString()
    } catch (t: Throwable) {
        JSONObject().put("error", t.message ?: "dump failed").toString()
    }

    private fun curValue(p: Param): String = when (p.kind) {
        Kind.INT  -> int(p.key).toString()
        Kind.LONG -> long(p.key).toString()
        Kind.DOUBLE -> double(p.key).toString()
        Kind.BOOL -> if (bool(p.key)) "1" else "0"
        Kind.TEXT -> text(p.key)
    }
}
