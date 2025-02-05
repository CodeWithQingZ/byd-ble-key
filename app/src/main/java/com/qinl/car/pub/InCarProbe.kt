package com.qinl.car.pub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * ★★★ 3.22.18（用户 2026-11-12）「做个测试界面 蓝牙信标测试 单纯扫描 判断 磁力检测
 *   都加车内外判据 判据数据自己填 车内抑制自动功能 临时下车 3次磁力变化开启 时长自定义分钟」
 *
 * 这是一个**纯测试探针**：只做探测与判定，不参与车控、不改任何既有链路。
 * 目的是先量出「信标 RSSI」和「磁场强度」到底能不能把车内/车外分开，
 * 数据够了再决定要不要把它接进正式判据。
 *
 * 三条独立能力：
 *   ① 蓝牙信标：`BluetoothLeScanner` **只扫不连**（不占 GATT 槽、不握手、不发帧），
 *      维护一张 MAC→最近 RSSI 的活表；用户点一个当信标，手填 RSSI 门槛。
 *   ② 磁力：`TYPE_MAGNETIC_FIELD`（模长）+ `TYPE_MAGNETIC_FIELD_UNCALIBRATED`（bias），
 *      用户点「以当前为基准」定基线，手填 μT 门槛。
 *   ③ 融合：两条判据各自可开关，都开时按 与/或 合成最终「车内 / 车外」。
 *
 * 两个出口：
 *   · 判在车内 ⇒ 抑制自动解锁 / 自动锁车（[suppressUnlockNow] / [suppressLockNow]）
 *   · 磁力突变累计 N 次 ⇒ 进「临时下车」X 分钟，期间**只拦锁车**（[tempAwayActive]）
 *
 * ⚠ 总开关 [enabled] 默认 **false** —— 不打开时所有出口恒 false，对存量用户零影响。
 * ⚠ 阈值一律手填，不做自适应、不做自学习（用户原话「判据数据自己填」）。
 */
object InCarProbe {

    private const val PREFS = "qinl_incar_probe"

    private const val K_ENABLED = "enabled"
    private const val K_BEACON_ON = "beacon_on"
    private const val K_BEACON_MAC = "beacon_mac"
    private const val K_BEACON_NAME = "beacon_name"
    private const val K_BEACON_RSSI = "beacon_rssi"
    private const val K_MAG_ON = "mag_on"
    private const val K_MAG_BASE = "mag_base"
    private const val K_MOUNT_UT = "mount_ut"
    private const val K_MAG_DELTA = "mag_delta"
    private const val K_MAG_DIR = "mag_dir"
    private const val K_MAG_JUMP = "mag_jump"
    /** ★ 3.23.39：手动采集的车内/车外两个点（未校准 μT）+ 各自标准差。 */
    private const val K_MAG_IN_VAL = "mag_in_val"
    private const val K_MAG_IN_SD = "mag_in_sd"
    private const val K_MAG_OUT_VAL = "mag_out_val"
    private const val K_MAG_OUT_SD = "mag_out_sd"
    /** ★ 3.23.9：「碰磁铁 → 进入临时下车」这条链路的独立开关。 */
    private const val K_MAG_TEMP_ON = "mag_temp_on"
    /** ★ 3.23.10：多信标列表（JSON 数组，见 [Bcn]）。 */
    private const val K_BEACONS = "beacons"
    private const val K_FUSION_AND = "fusion_and"
    private const val K_JUMPS_NEED = "jumps_need"
    private const val K_TEMP_MIN = "temp_min"
    /** 参数口径版本：判据源一变就抬，旧口径的落盘值自动作废（见 [SCHEMA_NOW]）。 */
    private const val K_SCHEMA = "schema"
    /**
     * 当前参数口径版本。
     * 3 = 磁力改绝对门槛 + 吸附/离开事件计数（3.22.20）。
     * 4 = 3.22.22 门槛加方向（≥/≤）+ 临时下车次数固定 1。
     * 5 = 3.22.25 临时下车改由「碰磁铁」（瞬时 ≥1000 μT）触发，吸附只管状态。
     * 6 = 3.23.10 磁力判据整体换成**自学习**（固定 30 μT、不再手填门槛），开关一律重置为关。
     * 7 = 3.23.39 自学习整套作废，改成**手动采集车内/车外两点**，开关一律重置为关。
     * 8 = 3.23.92 磁力门槛口径从「绝对 μT 电平」改成「200ms 内跳变幅度」，峰值重置为 200。
     */
    private const val SCHEMA_NOW = 8
    /** 判定"真的吸附住了"需要连续超过门槛这么久 —— 滤掉擦碰、靠近一下就走的尖峰。 */
    private const val MOUNT_HOLD_MS = 2_000L
    /**
     * ★ 3.22.29：碰完磁铁后多久内**不判吸附**。
     *
     * 「碰磁铁」和「吸附」在 `ge` 方向下是同一个物理量的两端：碰一下的尖峰 > 门槛，
     * 不设静默期就会「开临停 → 2 秒后判吸附 → 立刻关临停」。15 秒足够人把手机
     * 从磁铁上拿开；真放回支架的话，15 秒后照样判吸附（那才是人回车里了）。
     */
    private const val MOUNT_MUTE_AFTER_HIT_MS = 15_000L

    /**
     * 信标数据新鲜期：超过这个时间没再扫到就不算「在车上」。
     *
     * ★★★ 3.23.78（用户 2026-11-16「目前信标刷新不及时 1秒的缓存期 扫描及时反馈」）：
     *   6 秒改 3 秒。信标（ESP32）广播间隔一般 100~500ms，BALANCED 扫描 2s 窗口足够
     *   保底收到一帧；6 秒的"陈数据窗口"会让界面把已经走远的信标还当成在跟前。
     *   3 秒 = 两个扫描窗口，既够容忍偶发丢帧，又不会长时间骗人。
     */
    private const val BEACON_FRESH_MS = 3_000L
    /**
     * ★★★ 3.23.81 起**已废弃，不再参与任何判定**。
     *
     *   3.23.78 曾拿它当车外增强信标的"判定起点"，是错的 ——
     *   用户明确：「信标增强不设置门槛，不做车内外判定，只用来添加采样数据做波形优化」。
     *   现在增强信标唯一的出口是 [bcnOutRssi]，并进融合采样喂滤波器和示波器。
     *   常量留着只是为了别让历史配置里的字段突然失去解释，禁止再被任何判定读到。
     */
    @Deprecated("3.23.81：增强信标不设门槛、不参判，只进采样曲线")
    private const val BCN_OUT_BASE_RSSI = -75
    /**
     * ★★★ 3.23.77：信标扫描「跟着车钥匙信号走」的宽限期。
     *   车钥匙信号（[com.qinl.car.pub.bluetooth.BleDirectSession.lastAliveAt]）超过这么久没刷新
     *   ⇒ 判定已断联 ⇒ 停掉信标扫描。用户定案：1 分钟。
     *   为什么不是 0：车机在弱信号下 RSSI 回调会间歇几秒，立刻停会来回启停（还吃扫描配额）。
     */
    private const val CAR_SIGNAL_KEEP_MS = 60_000L
    /**
     * ★★★ 3.23.77：手动扫描的存活判据 —— 这么久一帧都没有，就当它已经被系统掐了。
     *   背景：`scanning` 只是个布尔标志，页面切走/熄屏后系统停了扫描它不会变 false，
     *   于是常驻扫描被 `if (scanning) return` 永久堵死（2026-11-15 22:27 现场実证）。
     */
    private const val MANUAL_DEAD_MS = 30_000L
    /** 临时下车硬上限：再多字段限制也不许超过 60 分钟。 */
    private const val TEMP_AWAY_MAX_MS = 60 * 60_000L
    /**
     * ★★★ 3.23.92（用户 2026-11-16「按道理说，磁力的所有自定义的值应该做成跳变值才对」）
     *
     * ## 为什么必须改跳变
     *   原来所有磁力门槛都是**绝对 μT 电平**（碰磁铁 1000、手势 1000、吸附 800）。
     *   电平 = 地磁 + 手机自己的硬铁偏移 + 车体干扰，后两项每台手机/每台车都不同：
     *     · 用户这台车实测：车外手持 194~221，吸上支架反而 102~118（车体屏蔽了地磁）——
     *       连"变大还是变小"都不统一，一个写死的 800 在这里永远判不出来；
     *     · 换一台硬铁偏移大的手机，常态读数可能就有 400+，1000 的门槛离"日常"太近。
     *   ⇒ 用户填的数字换个手机就不成立，这正是"自定义值不该是绝对值"的实锤。
     *
     *   跳变 = 最近 [JP_WIN_MS] 内读数的**峰峰值**（max - min）。硬铁偏移、车体干扰、
     *   地磁本身在窗口里都是常量，一减就没了 —— 剩下的只有"这 200ms 里磁场变了多少"，
     *   这个量跨手机、跨车型是同一个物理含义（铁磁体靠近产生的梯度）。
     *
     * ## 为什么是 200ms 峰峰值，而不是别的
     *   · 相邻帧差分：受单帧噪声影响大，门槛必须定得很保守 → 会漏掉真正的磕碰；
     *   · 相对"开机基线"的偏离：就是 3.22.20 被证伪的那套 —— 系统 bias 会自己漂
     *     （十分钟内 132→228→183→161），基线一错全错；
     *   · 峰峰值：同样消掉直流，但用窗口里所有点做 max/min，单帧毛刺最多抬高一点点，
     *     而"磕一下"是 1~2 帧内冲上去再回落，峰峰值会完整保留这个幅度。
     *
     * ## 分离度（决定默认门槛 200）
     *   · 快碰磁铁：实测电平峰值 1711 / 3189 / 3625 μT，跳变量同量级（800~2000）；
     *   · 手里的手机自然转动：未校准模长随姿态变化，200ms 内典型 < 50，极限 < 100；
     *   · 走路晃动：< 30。
     *   ⇒ 200 落在"转动 ≤100"和"磕碰 ≥800"之间，两侧都有 4 倍以上余量。
     */
    private const val JP_WIN_MS = 200L
    /** 跳变窗口环形容量：50Hz 下 200ms = 10 帧，给到 16 留余量。 */
    private const val JP_CAP = 16
    /**
     * 重新武装（施密特）门槛：跳变量回落到门槛的这个比例以下，才允许下一次触发。
     * 和原来的 `magPulseArmed` 同一套思路，但不看电平 —— 跳变量天然会回落到 0。
     */
    private const val JUMP_REARM_RATIO = 0.55f
    /** 两次突变之间的最小间隔：防抖，避免在阈值边缘反复抖动刷次数。 */
    private const val JUMP_GAP_MS = 1_500L
    /**
     * 退出吸附的余量（**绝对值**，不是比例）。
     *
     * ★★★ 3.22.22 现场（用户截图 20:08）：门槛 177、方向「＜ 弱于门槛 = 车内」、
     *   当前 215 μT，界面却一直挂「已吸附」。
     *
     * 原因：旧写法用 `门槛 × 0.7` 当退出线 —— 对「≥ 强于门槛」是"跌到 124 以下才离开"，
     *   对「≤ 弱于门槛」则变成"**涨到 253 以上才离开**"。他的车外是 212~215，
     *   一旦某次手挡/贴身让读数掉到 177 以下并维持 2 秒，状态就置成"已吸附"，
     *   之后读数回到 215 也永远出不来（215 < 253）—— 状态卡死，不是判错。
     *
     * ⇒ 改成**固定余量**：离开只需真正越过门槛 [RELEASE_MARGIN_UT] 或 5%（取大）即可。
     *   门槛 177 ⇒ 离开线 186（而不是 253），215 立刻判「未吸附」。
     */
    private const val RELEASE_MARGIN_UT = 5f
    private const val RELEASE_MARGIN_RATIO = 0.05f
    /**
     * ★★★ 3.22.22（用户 2026-11-12）「磁力临时下车 默认跳变800 次数1 不显示这两个自定义
     *   只显示时间自定义」—— 次数固定 1：磁力第一次真正翻转（吸附/离开）就进临时下车。
     */
    private const val JUMPS_NEED_NOW = 1
    /** 磁力快照日志间隔（标定阈值用的一手数据，别打太密）。 */
    private const val MAG_LOG_MS = 30_000L
    /** 磁力平滑系数（EMA）：0.25 ≈ 4 帧时间常数，压抖动但不拖后腿。 */
    private const val MAG_EMA = 0.25f



    /** 多信标一条：role = in / out（装车内还是车外）；mode = sup / boost（抑制还是增强）。 */
    data class Bcn(
        val mac: String,
        val name: String = "",
        val rssi: Int = -70,
        val role: String = "in",
        val mode: String = "sup",
    )

    // ───────────────────── 磁力示波器（3.23.1）常量 ─────────────────────
    /**
     * 环形缓冲容量：3600 点 @50Hz ≈ 72 秒。
     *
     * 为什么必须放在原生侧：BLE 信号示波器（[BleScanService] 的 scopeCanvas）是
     * 1~2 Hz 的稀疏点，前端每 500ms 拉一次增量就够了；磁力是 50 Hz 的连续流，
     * 前端每帧全量序列化会直接把 WebView 卡死。所以原生记、前端按游标取增量。
     */
    private const val SCOPE_CAP = 3600
    /** 示波器最小采样间隔：部分机型 GAME 档会给到 100 Hz，节流到 50 Hz 省一半内存。 */
    private const val SCOPE_MIN_DT_MS = 15L
    /** 事件标记最多保留多少条（碰磁铁 / 吸附 / 把手 / 临停开关）。 */
    private const val SCOPE_EV_CAP = 256
    /** 列表最多回多少台设备。 */
    private const val MAX_LIST = 40
    /** 表里超过这个时间没更新的设备直接不出现在列表里。 */
    private const val LIST_TTL_MS = 60_000L

    // ───────────────────────────── 参数（内存 + 落盘） ─────────────────────────────

    @Volatile var enabled: Boolean = false
        private set
    @Volatile var beaconOn: Boolean = true
        private set
    @Volatile var beaconMac: String = ""
        private set
    @Volatile var beaconName: String = ""
        private set
    @Volatile var beaconRssi: Int = -70
        private set
    /**
     * ★ 3.23.10：磁力判据**默认关闭**（用户原话「默认关闭」）。
     *   它是自学习判据，得先让 App 在车外静置学过基线才准 —— 默认开等于每个新用户
     *   第一次上车就可能被误判「车内」而不自动锁车。
     */
    @Volatile var magOn: Boolean = false
        private set
    /**
     * ★★★ 3.23.9（用户 2026-11-13）：「**临时下车磁力开放自定义开关**」。
     *
     *   控制「碰一下磁铁 ⇒ 进入临时下车」这条链路。**默认开**（保持原有行为），
     *   关掉后碰磁铁仍会在示波器上打标记、仍写日志（方便标定阈值），但**不再进入临时下车**。
     *
     *   为什么单独给一个开关而不是复用 [magOn]：`magOn` 现在只剩"吸附状态显示"这一个用途，
     *   而「碰磁铁开临停」是**真正会改变车控行为**的一条 —— 两者诉求不同（有人想留临停、不想看吸附）。
     */
    @Volatile var magTempOn: Boolean = true
        private set
    /** 车外态实测值（「采车外态」写入）。只作对照与建议门槛，**不再参与判定**。 */
    @Volatile var magBase: Float = 0f
        private set
    /** 吸附态实测值（「采吸附态」写入）。 */
    @Volatile var mountUt: Float = 0f
        private set
    /**
     * **绝对**门槛（未校准 μT）：当前读数 ≥ 它并持续 [MOUNT_HOLD_MS] ⇒ 判在支架上。
     *
     * ★ 3.22.20：从"基线 + 增量"改成绝对值。原因是用户实测（diag-20261112-083112）
     *   证明差分法必然失效：未校准值里 130~230 μT 是**手机自身的硬铁偏移**，
     *   而系统 bias 会自己漂（十分钟内 132→228→183→161），基线取哪个瞬间，
     *   后面就全错 —— 车外手持 194~221，减基线 50 得 144~171，稳定超门槛。
     */
    @Volatile var magDelta: Float = 800f
        private set
    /**
     * ★★★ 3.22.22（用户 2026-11-12）：「磁力检测车内这个设置区间 ＞或者小于 自定义
     *   我发现车外有时候磁力显示比车里还要强」。
     *
     * 为什么必须能选方向：磁力计的读数不是"距离越近越大"——车体本身是块大铁，
     * 站在车外某个方向（引擎盖/后备箱旁）测到的模长完全可能比坐在车里还强。
     * 原来写死 `≥ 门槛 = 车内`，这些位置就永远判不进来。
     * 现在两个方向都支持：
     *   · "ge"（默认）＝ 磁力**强于**门槛算车内（手机贴支架/进车厢）；
     *   · "le"         ＝ 磁力**弱于**门槛算车内（车体把地磁屏蔽掉的那种车/摆位）。
     */
    @Volatile var magDir: String = "ge"
        private set
    /**
     * **碰磁铁门槛**（μT，但语义是**跳变量**，不是电平）。
     *
     * ★★★ 3.23.92：口径从「瞬时值 ≥ 它」改成「[JP_WIN_MS] 内的峰峰值 ≥ 它」。
     *   默认 1000 → **200**。理由见 [JP_WIN_MS] 那一大段：电平不可移植，跳变可移植。
     *   200 的含义是"这 200 毫秒里磁场变化超过 200 μT" ≈ 铁磁体在两三帧内贴近手机。
     *   老值 1000 是电平语义，在新口径下等于"几乎永不触发" ⇒ [SCHEMA_NOW] 8 会重置它。
     */
    @Volatile var magJump: Float = 200f
        private set
    @Volatile var fusionAnd: Boolean = true    // true=两条都中才算车内
        private set
    /** 3.22.22 起固定 [JUMPS_NEED_NOW]（界面不再暴露）。 */
    @Volatile var jumpsNeed: Int = JUMPS_NEED_NOW
        private set
    @Volatile var tempMinutes: Int = 10
        private set

    // ── 3.23.10 多信标 ──
    /** 多信标列表（车内/车外 × 抑制/增强）。 */
    @Volatile private var bcns: List<Bcn> = emptyList()

    /** 是否已配过信标（任意一条）。 */
    fun hasBeacons(): Boolean = bcns.isNotEmpty()

    /** 方向归一：非 "le" 一律按 "ge"（老数据 / 脏数据都落到默认方向）。 */
    private fun normDir(v: String?): String = if (v?.trim()?.lowercase() == "le") "le" else "ge"

    /** true = 磁力**强于**门槛算车内（默认）；false = 弱于门槛算车内。 */
    private val dirGe: Boolean get() = magDir != "le"

    /** 吸附判定：命中门槛以内。 */
    private fun overTh(v: Float, th: Float): Boolean = if (dirGe) v >= th else v <= th

    /**
     * 退出吸附：越过门槛 [RELEASE_MARGIN_UT]（或 5%）才翻状态。
     *
     * ⚠ 绝不能再用「门槛 × 比例」：方向一翻转，比例会把退出线推到读数根本到不了的地方
     *   （见 [RELEASE_MARGIN_UT] 的现场说明），状态就永久卡死。
     */
    private fun outOfCarSide(v: Float, th: Float): Boolean {
        val m = maxOf(RELEASE_MARGIN_UT, th * RELEASE_MARGIN_RATIO)
        return if (dirGe) v <= th - m else v >= th + m
    }

    // ───────────────────────────── 运行时状态 ─────────────────────────────

    private var appCtx: Context? = null
    private var prefs: SharedPreferences? = null
    private var sensorMgr: SensorManager? = null
    private var magSensor: Sensor? = null
    private var magUncal: Sensor? = null
    private var magListening = false
    /** [refreshPulseConfig] 重入保护 —— 它会反过来调 [CabinPresence.isInside]，
     *  而后者的惰性判定可能又转头调 [refreshPulseConfig]。 */
    @Volatile private var refreshing = false
    /** ★ 3.23.59：休眠（服务被用户 / 停扫计划停掉）期间为 true —— 不管判定说什么，
     *  传感器一律不开（否则 `BleDirectSession.stop()` 那一下会把采样又开回来）。 */
    @Volatile private var magSuspended = false

    private class Dev(val mac: String) {
        @Volatile var name: String = ""
        @Volatile var rssi: Int = -127
        @Volatile var at: Long = 0L
        @Volatile var firstAt: Long = 0L
        @Volatile var hits: Int = 0
        @Volatile var tx: Int = 127
    }

    private val devs = ConcurrentHashMap<String, Dev>()

    @Volatile private var scanning = false
    @Volatile private var scanErr = ""
    @Volatile private var scanAt = 0L

    @Volatile private var rawX = 0f
    @Volatile private var rawY = 0f
    @Volatile private var rawZ = 0f
    @Volatile private var rawMag = 0f
    @Volatile private var smoothMag = 0f
    /* ★★★ 3.22.19（用户 2026-11-12 实测反馈）：判据源必须是**未校准**值。
     *   原写法用 `TYPE_MAGNETIC_FIELD`（系统已减去硬铁 bias 的"校准值"），
     *   现场表现是：靠近磁吸支架瞬间冲上几百 μT，**一旦稳定吸附，读数自己回落到
     *   比基线还低 44 μT** —— 因为系统把支架磁场当成固定干扰学进了 bias，减掉了。
     *   用户原话：「幅度超过几百的 是我靠近磁吸支架的时候 稳定的时候是我把手机放到
     *   磁吸支架上面的 所以你这个判断方式不准 反倒是那个未校准值 变化明显」。
     *   ⇒ 判定与突变一律改读 `TYPE_MAGNETIC_FIELD_UNCALIBRATED` 的原始三轴（不减 bias），
     *     校准值和 bias 只作为界面参考。 */
    @Volatile private var uncalX = 0f
    @Volatile private var uncalY = 0f
    @Volatile private var uncalZ = 0f
    @Volatile private var uncalMag = 0f       // 未校准原始模长（瞬时）
    @Volatile private var uncalSmooth = 0f    // 未校准模长（EMA）—— 真正的判据源

    /* ───── ★ 3.23.92：跳变窗口（所有磁力门槛现在都读这个，不读电平）─────
       环形数组而不是 ArrayDeque：50 Hz 的写入路径上不能分配对象（GC 会打断采样节拍）。
       存的是**瞬时**未校准模长，不是 EMA —— EMA 会把尖峰抹平，跳变量就量不出来了。 */
    private val jpV = FloatArray(JP_CAP)
    private val jpT = LongArray(JP_CAP)
    private var jpHead = 0
    private var jpN = 0
    /** 最近 [JP_WIN_MS] 内的峰峰值（μT）。0 = 窗口还没攒够 / 磁场完全静止。 */
    @Volatile private var magJumpUt = 0f
    /**
     * ★★★ 3.23.98（用户 2026-11-16 diag-20261116-173517「磁力解锁上锁、临时下车失效」）：
     *   **慢基线 + 缓进量 —— 救「缓慢靠近磁铁」这种动作。**
     *
     * 现场：17:26:35 未校准 226 → 425（真实增量 **199 μT**），但 `200ms 峰峰值` 只有 **4 μT**，
     *   因为手机是被**缓缓挪到磁铁旁**的，200 毫秒里本来就没变多少。
     *   ⇒ 3.23.92 把判据从「瞬时电平」改成「200ms 峰峰值」之后，**只能抓磕碰，抓不到靠近**，
     *     于是手势与临时下车同时失效（两者共用 [tickJump] 的这一个入口）。
     *
     * 口径：`rise = 当前未校准模长 − 慢基线`。
     *   · 慢基线**只跟下降**（磁场变弱立刻跟随），**回升极慢**（时间常数约 40 秒 @50Hz）；
     *   · 所以「人站在车边不动」时基线会慢慢爬到当前值，`rise` 归零，不会一直满足；
     *   · 而「把手机从远处挪到磁铁旁」这 5~10 秒里，基线几乎来不及涨，`rise` 就是真实增量。
     * 这不是绝对电平判据 —— 基线是自适应的，硬铁偏移（每台手机不同）被消掉，跨机型仍然通用。
     */
    @Volatile private var magBaseSlow = 0f
    /** 触发那一刻的读数，供「缓进」通道的施密特重新武装用。 */
    @Volatile private var lastTriggerMag = 0f
    /** 碰磁铁的施密特武装标志：跳变量回落到门槛 [JUMP_REARM_RATIO] 以下才重新武装。 */
    private var jumpArmed = true
    @Volatile private var hasUncal = false    // 本机是否真的有未校准通道
    @Volatile private var biasX = 0f
    @Volatile private var biasY = 0f
    @Volatile private var biasZ = 0f
    @Volatile private var biasMag = 0f
    @Volatile private var magAt = 0L
    @Volatile private var magPeak = 0f
    @Volatile private var magFloor = 0f

    /** 累计「磁力变化」次数（达到 [jumpsNeed] 自动进临时下车并清零）。 */
    @Volatile private var jumps = 0
    /** 临时下车截止时刻（elapsedRealtime）。 */
    @Volatile private var tempUntil = 0L
    /** 临时下车是谁触发的：mag=磁力自动 / manual=界面手动。 */
    @Volatile private var tempBy = ""

    /** 是否真的"吸附住"了（连续超门槛 ≥ [MOUNT_HOLD_MS]）。 */
    @Volatile private var isMounted = false
    /** 本次进入超门槛区间的起点。 */
    @Volatile private var mountSince = 0L
    /* ★ 3.23.92：`jumpSince` 已删除 —— 碰磁铁不再是"持续 300ms 越门槛"，
       改成跳变量的边沿触发（见 tickJump 和 [jumpArmed]）。 */
    /** ★ 3.22.29：碰磁铁之后的吸附静默截止（elapsedRealtime）。 */
    private var mountMuteUntil = 0L
    private var lastJumpAt = 0L
    private var lastTempLogAt = 0L
    private var magLogAt = 0L
    /** ★ 3.23.10：车门开启后到点采「车内基线」的时刻（elapsedRealtime）；0 = 未排程。 */

    // ───────────────────── 磁力示波器：环形缓冲（3.23.1） ─────────────────────
    /* 并行数组而不是 List<FloatArray>：3600 点 × 50Hz 的写入路径上不能有对象分配，
       否则每 72 秒就是 3600 个短命对象，GC 会在后台把采样节拍打断。 */
    private val scT = LongArray(SCOPE_CAP)
    private val scX = FloatArray(SCOPE_CAP)
    private val scY = FloatArray(SCOPE_CAP)
    private val scZ = FloatArray(SCOPE_CAP)
    private val scM = FloatArray(SCOPE_CAP)   // 未校准模长（判据源）
    private val scS = FloatArray(SCOPE_CAP)   // EMA 平滑值
    @Volatile private var scHead = 0
    /** 累计写入点数（全局游标，只增不减）。环形覆盖后前端会发现 seq 落后太多而整屏重取。 */
    @Volatile private var scSeq = 0L
    private var scLastPushAt = 0L
    /** 事件标记：t + kind（1=碰磁铁 2=吸附 4=把手命中 8=临停开 16=临停关）。 */
    private val scEv = ArrayDeque<LongArray>(SCOPE_EV_CAP)
    /** 示波器是否要求高频采样（卡片可见时 true）。 */
    @Volatile private var scopeFast = false

    // ───────────────────────────── 初始化 ─────────────────────────────

    fun init(ctx: Context) {
        if (appCtx != null) return
        val c = ctx.applicationContext
        appCtx = c
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        enabled = p.getBoolean(K_ENABLED, false)
        beaconOn = p.getBoolean(K_BEACON_ON, true)
        beaconMac = p.getString(K_BEACON_MAC, "") ?: ""
        beaconName = p.getString(K_BEACON_NAME, "") ?: ""
        beaconRssi = p.getInt(K_BEACON_RSSI, -70).coerceIn(-110, -20)
        magTempOn = p.getBoolean(K_MAG_TEMP_ON, true)
        bcns = parseBcns(p.getString(K_BEACONS, "") ?: "")
        val schema = p.getInt(K_SCHEMA, 1)
        if (schema < 4) {
            /* 3.22.19：判据口径换了（校准值 → 未校准值），旧落盘的 magBase / magDelta / magJump
             * 全部失去意义（旧基线是"校准值模长"，新口径下完全对不上）⇒ 全量重置。 */
            p.edit().putInt(K_SCHEMA, SCHEMA_NOW)
                .putFloat(K_MAG_BASE, 0f)
                .putFloat(K_MOUNT_UT, 0f)
                .putFloat(K_MAG_DELTA, 800f)
                .putFloat(K_MAG_JUMP, 200f)
                .putString(K_MAG_DIR, "ge")
                .putInt(K_JUMPS_NEED, 1)
                .apply()
            AppLog.add("磁力测试 ▶ 判据升级（门槛可设 ≥/≤，临时下车次数固定 1）")
        } else if (schema < 7) {
            /* ★ 3.23.39：判据从"自学习"换成"手动双点采集"。自学习的值本来就不落盘，
               不用清；但开关要重置 —— 用户得先采两个点再开，否则开着一片"未采集"。 */
            p.edit().putInt(K_SCHEMA, SCHEMA_NOW)
                .putBoolean(K_MAG_ON, false)
                .putFloat(K_MAG_IN_VAL, 0f).putFloat(K_MAG_IN_SD, 0f)
                .putFloat(K_MAG_OUT_VAL, 0f).putFloat(K_MAG_OUT_SD, 0f)
                .putFloat(K_MAG_JUMP, 200f)
                .apply()
            AppLog.add("磁力测试 ▶ 判据升级为「手动采集车内/车外两点」，磁力开关已重置为关（请先各采一次）")
        } else if (schema < SCHEMA_NOW) {
            /* ★★★ 3.23.92：磁力门槛从「绝对 μT 电平」改成「200ms 内跳变幅度」。
               老值 1000 是电平语义，在新口径下等于"几乎永不触发"（200ms 里变化 1000 只在
               用力磕碰时才够）⇒ 一律重置成 200。开关不动（用户的选择跟口径无关）。 */
            p.edit().putInt(K_SCHEMA, SCHEMA_NOW).putFloat(K_MAG_JUMP, 200f).apply()
            AppLog.add("磁力测试 ▶ 门槛口径升级为「跳变值」（200ms 内的变化幅度），碰磁铁门槛已重置为 200 μT —— " +
                "这个数跨手机通用，不用再按机型调")
        }
        // ⚠ 必须在 schema 迁移**之后**读 —— 迁移会把 K_MAG_ON 重置为 false。
        magOn = p.getBoolean(K_MAG_ON, false)
        magBase = p.getFloat(K_MAG_BASE, 0f)
        mountUt = p.getFloat(K_MOUNT_UT, 0f)
        magDelta = p.getFloat(K_MAG_DELTA, 800f).coerceIn(1f, 5000f)
        magDir = normDir(p.getString(K_MAG_DIR, "ge"))
        magJump = p.getFloat(K_MAG_JUMP, 200f).coerceIn(100f, 3000f)

        fusionAnd = p.getBoolean(K_FUSION_AND, true)
        jumpsNeed = JUMPS_NEED_NOW
        tempMinutes = p.getInt(K_TEMP_MIN, 10).coerceIn(1, 60)
        sensorMgr = c.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        magSensor = sensorMgr?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        magUncal = sensorMgr?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED)
        /* ★★★ 3.23.59（用户 2026-11-15）：开机**不再**直接 startMag() ——
         *   起停统一走下面的 [refreshPulseConfig]：它同时看「用户开没开磁力功能」
         *   （magOn / 磁力解锁 / 磁力上锁 / 磁力临停）和「现在该不该采」
         *   （蓝牙已认证 / 人在车内）。两件事都成立才开传感器。 */
        runCatching { refreshPulseConfig() }
        /* ★ 3.23.28：配过信标且开关开着 ⇒ 拉起常驻信标扫描。 */
        runCatching { syncBeaconScan() }
        /* ★ 3.23.28：`enabled` 只是派生量（magOn / 信标配置推导），
           必须在读完落盘值后对齐一次 —— 否则历史数据里那条 enabled=false
           会把已经配好的信标判据整条锁死。 */
        runCatching { reconcileEnabled() }
    }

    // ───────────────────────────── ① 蓝牙信标（只扫不连） ─────────────────────────────

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            ingest(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { ingest(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            scanErr = scanErrText(errorCode)
            AppLog.add("信标测试 ▶ 扫描失败：$scanErr（code=$errorCode）")
        }
    }

    private fun ingest(r: ScanResult) {
        val d = r.device ?: return
        val mac = try { d.address ?: return } catch (_: Throwable) { return }
        if (mac.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        lastIngestAt = now
        val e = devs.getOrPut(mac.uppercase()) { Dev(mac.uppercase()).apply { firstAt = now } }
        e.rssi = r.rssi
        e.at = now
        e.hits += 1
        try {
            val n = r.scanRecord?.deviceName ?: d.name
            if (!n.isNullOrBlank()) e.name = n
        } catch (_: Throwable) { }
        if (Build.VERSION.SDK_INT >= 26) {
            try { e.tx = r.txPower } catch (_: Throwable) { }
        }
        // 表太大就清掉过期项，避免长期开着无限增长
        if (devs.size > 200) {
            val it = devs.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value.at > LIST_TTL_MS * 3) it.remove()
            }
        }
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.23.28（用户 2026-11-13：「磁力和信标 都是失效的 请排查 仔细排查
          这个问题已经修了好几次了」）

       **信标失效的结构性原因，一共有两条，缺一条都白搭：**

       ① `BleScanService` 那条常驻扫描认车之后走的是 `uuidOnlyFilters()`
          —— 只收「比亚迪服务 UUID」的广播（为了让过滤条件能被蓝牙芯片 offload，
          否则熄屏零投递）。**普通信标根本进不了它的回调**，
          所以在它那里顺手喂一把是没用的。
       ② 本类唯一的扫描 `startScan()` 是**手动**的：只有用户点「开始扫描」才注册，
          且 `ipPoll` 停轮询 / 页面切走就可能被停掉。信标从 3.23.10 起是
          **真正的判据**（抑制自动解锁/锁车），却挂在一个"测试用、会在页面离开后
          消失"的扫描上 ⇒ 用户配好信标、离开信标页，判据当场就废了。

       ⇒ 现在给信标配一条**常驻后台扫描**：只要「信标判据开着 且 至少配了一台信标」
         就一直挂着（BALANCED 占空比，不是 LOW_LATENCY，省电且够用）。
         手动「开始扫描」与它互斥：手动扫时先让位，手动停掉后自动接回来。
       ══════════════════════════════════════════════════════════════════════ */

    @Volatile private var bgScanning = false
    /**
     * ★★★ 3.23.79：连续「90 秒零回调」重建的次数（只用来写日志、判断要不要报警）。
     * 3.23.78 那个 `bgFilterFail`（硬件过滤降级计数）已删除 —— 现在压根不用硬件过滤了。
     */
    @Volatile private var bgZeroRounds = 0

    /**
     * ★★★ 3.23.80：扫描心跳计数 —— 这是"到底有没有在收包"唯一能自证的东西。
     *
     * 前两版排查都卡在同一处：日志只写"已启动"，没有任何"收到了多少"的记录，
     * 于是"扫描没在跑"和"扫描在跑但没设备"两种情况在日志里长得一模一样，
     * 每次都要用户再导一次诊断包。现在每 60 秒写一行：收到多少帧、其中多少是配置的信标。
     *   bgFrames    = 任意 BLE 广播帧（证明扫描活着）
     *   bgBcnFrames = 命中配置 MAC 的帧（证明信标本身在发）
     * 两个数一对比就知道该修哪边：bgFrames=0 → 扫描/权限/系统压制；
     * bgFrames>0 而 bgBcnFrames=0 → 信标没在发（固件 / 没电 / MAC 不对）。
     */
    @Volatile private var bgFrames = 0
    @Volatile private var bgBcnFrames = 0
    @Volatile private var bgBeatAt = 0L

    /** 这个 MAC 是不是用户配置过的信标（软件过滤用，大小写无关）。 */
    private fun isConfiguredBcn(mac: String): Boolean {
        for (b in bcns) if (b.mac.equals(mac, ignoreCase = true)) return true
        return false
    }
    /** 最后一帧后台扫描时刻（看门狗用：某些 ROM 会静默掐掉扫描，不回 onScanFailed）。 */
    @Volatile private var bgLastAt = 0L
    @Volatile private var bgStartedAt = 0L
    /** 最后一帧（任意一路扫描，含手动）时刻 —— 手动扫描是否还活着的唯一判据。 */
    @Volatile private var lastIngestAt = 0L

    /** 后台信标扫描的回调（与手动扫描分开：同一个 callback 对象两次 startScan 会被系统判重）。 */
    private val bgScanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            /* 任意一包都算"扫描活着"（用于 90 秒零回调看门狗 + 心跳计数）。 */
            bgLastAt = SystemClock.elapsedRealtime()
            bgFrames += 1
            /* ★ 3.23.79：软件过滤 —— 只把用户配置的信标喂进判据表。
               别的设备（耳机、手环、别人的车）在这里就 return，不进 devs、不进判据。 */
            val a = try { result.device?.address?.uppercase() } catch (_: Throwable) { null }
            if (a == null || !isConfiguredBcn(a)) return
            bgBcnFrames += 1
            ingest(result)
        }
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            bgLastAt = SystemClock.elapsedRealtime()
            bgFrames += results.size
            for (r in results) {
                val a = try { r.device?.address?.uppercase() } catch (_: Throwable) { null }
                if (a == null || !isConfiguredBcn(a)) continue
                bgBcnFrames += 1
                ingest(r)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            bgScanning = false
            AppLog.add("信标后台扫描 ▶ 注册失败（code=$errorCode，${scanErrText(errorCode)}）")
        }
    }

    /** 按「信标判据是否需要」自动开/关常驻扫描。任何影响这个判断的地方都要调一次。 */
    fun syncBeaconScan() {
        /* ★★★ 3.23.77（用户 2026-11-15「只要扫到车钥匙信号就启动扫描 + mac 过滤，断联 1 分钟停」）：
           信标扫描不再"无条件常驻"，改成**跟着车钥匙信号走** ——
             · 有车钥匙信号（直连 RSSI 在刷 / 刚连上）：开扫，供车内判据用；
             · 断联满 60 秒：停扫。人车已经分开，再扫纯属空转。
           判据用 [BleDirectSession.lastAliveAt]（readRemoteRssi 成功回调才刷），
           它熄屏也照刷（走 HCI，不吃应用层扫描配额）—— 正好是"车还在这附近"的活证据。 */
        /* ★★★ 3.23.82：扫描要不要开，不能只看 `beaconOn` ——
           3.23.81 定案"增强信标不参判、只做采样"，可它还是得靠这条扫描收数。
           用户关了「信标判据」开关却在用增强信标调波形时，旧写法直接不扫 ⇒ 永远没读数。
           现在：判据开着，或存在任何一台增强信标，都算"需要扫"。 */
        val needSampling = beaconOn || bcns.any { it.mode == "boost" }
        val need = needSampling && bcns.isNotEmpty() && carSignalFresh()
        if (need) {
            /* ★ 3.23.28：看门狗 —— 部分 ROM 会静默掐掉扫描（既不回调、也不回 onScanFailed），
               `bgScanning` 会永远停在 true。90 秒一帧都没有就重建一次（含刚启动那 90 秒）。 */
            if (bgScanning) {
                val now = SystemClock.elapsedRealtime()
                /* ★ 3.23.80：60 秒心跳 —— 前两版排查都卡在"日志只写已启动、不写收到多少"，
                   导致"扫描没跑"和"扫描在跑但没设备"两种情况长得一模一样。 */
                if (bgBeatAt == 0L) bgBeatAt = now
                if (now - bgBeatAt >= 60_000L) {
                    bgBeatAt = now
                    /* ★ 3.23.82：把「增强信标此刻读到多少」也打进心跳 ——
                       3.23.81 之前这值因为一个负数比较 bug 恒为 0，
                       而界面上又没有任何地方显示它，用户只能看到"波形没变化"。
                       现在诊断包里这一行就能直接判断：读到值 / 读到 0。 */
                    val out = bcnOutRssi()
                    AppLog.add(
                        "信标扫描 ▶ 60s 心跳：任意广播 ${bgFrames} 帧 / 命中配置信标 ${bgBcnFrames} 帧 · " +
                            "增强信标读数 ${if (out == 0) "无" else "$out dBm"}" +
                            if (bgFrames == 0) "（一帧都没收到：扫描被系统压制或权限异常）" else ""
                    )
                    bgFrames = 0
                    bgBcnFrames = 0
                }
                val last = maxOf(bgLastAt, bgStartedAt)
                if (last > 0L && now - last > 90_000L) {
                    /* ★ 3.23.79：注意这里只可能因为"扫描被系统掐了"触发 ——
                       全量扫之后，附近任何设备的广播都会刷 bgLastAt，
                       90 秒一帧都没有基本等于扫描真的死了。 */
                    bgZeroRounds += 1
                    /* ★ 3.23.80：重建 3 次还收不到就别再死循环了（那只会更费电）。 */
                    if (bgZeroRounds > 3) {
                        AppLog.add("信标后台扫描 ▶ 连续 ${bgZeroRounds} 次零回调，暂停重建（等下次车钥匙信号刷新再试）")
                        stopBgScan("连续零回调，暂停")
                        return
                    }
                    AppLog.add("信标后台扫描 ▶ 90 秒零回调（第 ${bgZeroRounds} 次），重建一次")
                    stopBgScan("看门狗重建")
                    startBgScan()
                }
                return
            }
            /* ★★★ 3.23.77：手动扫描"卡死"接管。
               旧写法 `if (scanning) return` 把手动扫描当永久真理 —— 页面切走 / 熄屏后
               系统把 LOW_LATENCY 扫描掐了，`scanning` 却还是 true ⇒ 后台扫描永远起不来，
               两条通道一起哑掉（2026-11-15 22:27 现场：22:16:35 开了手动扫，之后 11 分钟
               零信标日志，锁车/解锁全程没有信标判据）。
               现在：30 秒一帧都没有 ⇒ 判定手动扫描已废，摘掉标志并接管。 */
            if (scanning) {
                val now = SystemClock.elapsedRealtime()
                val last = maxOf(lastIngestAt, scanAt)
                if (last > 0L && now - last > MANUAL_DEAD_MS) {
                    scanning = false
                    try { adapter()?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Throwable) { }
                    AppLog.add("信标测试 ▶ 手动扫描 ${MANUAL_DEAD_MS / 1000}s 零帧，判定已失效 → 交回常驻扫描")
                } else {
                    return
                }
            }
            startBgScan()
        } else if (bgScanning) {
            stopBgScan("车钥匙信号断联 / 判据已关 / 未配信标")
        }
    }

    /** 车钥匙信号是否新鲜（[CAR_SIGNAL_KEEP_MS] 内有过连接态 RSSI 回调）。 */
    private fun carSignalFresh(): Boolean = try {
        val last = com.qinl.car.pub.bluetooth.BleDirectSession.lastAliveAt
        last > 0L && System.currentTimeMillis() - last < CAR_SIGNAL_KEEP_MS
    } catch (_: Throwable) { false }

    @SuppressLint("MissingPermission")
    private fun startBgScan() {
        val c = appCtx ?: return
        if (!scanPermOk(c)) {
            AppLog.add("信标后台扫描 ▶ 没有扫描权限（蓝牙扫描/定位），信标判据将没有输入")
            return
        }
        val ad = adapter() ?: return
        if (!ad.isEnabled) {
            AppLog.add("信标后台扫描 ▶ 蓝牙未开启，暂时不扫（打开蓝牙后重进 App 生效）")
            return
        }
        val scanner = ad.bluetoothLeScanner ?: return
        /* ★★★ 3.23.79（用户 2026-11-16「手机每次扫描都扫不到 增强好像没用」）：
           **硬件 MAC 过滤整块删除**，改成"全量扫 + 回调里按 MAC 拦"。
           3.23.77 用 `ScanFilter.setDeviceAddress()` 省电，diag-20261116-003649 实锤：
           00:33:43 / 00:35:23 两次启动扫描，3 分多钟 **一帧回调都没有**，也没有任何
           命中日志 —— 扫描注册成功（bgScanning=true，界面显示"常驻运行中"），
           但包全被控制器丢掉了。ESP32 若用 random static 地址，部分 ROM 的 offload
           过滤器按 public 地址匹配，永远不中。
           ⇒ 不再赌硬件过滤：`startScan(null, ...)` 全量收，第一行按 MAC 拦掉无关设备。
             射频开销跟原来一样（本来就要扫），多出来的只是几帧别人的广播回调，
             判断在回调入口就 return，CPU 代价可以忽略。
           ⚠ 手动扫描（scanCb）仍然全收 —— 用户要靠它发现新信标。 */
        try {
            val st = ScanSettings.Builder()
                /* ★★★ 3.23.80（用户 2026-11-16「没有扫到信标？？？」第二次诊断）：
                   从 BALANCED 改成 **LOW_LATENCY**。
                   3.23.79 已经是全量扫（没有硬件过滤），diag-20261116-004350 里
                   00:42:49 和 00:43:09 两次启动，仍然 **0 帧回调、0 条命中**。
                   ⇒ 问题不在过滤，在**扫描本身没被投递**。
                   同一个坑 [BleScanService] 在车钥匙广播上早就踩过并且解决了
                   （见 `BleScanService` 那段注释）：BALANCED 占空比太低
                   （扫 2 秒停 3 秒），小米 HyperOS 上再叠一层省电压制，
                   稀疏广播经常一个窗口都撞不上，表现就是"注册成功、零回调"。
                   车钥匙那边最后也是靠 LOW_LATENCY 解决的，信标照抄同一结论。
                   代价：只在"车钥匙信号新鲜"时才扫（断联 60 秒就停），
                   不会像以前那样整夜常驻，所以 LOW_LATENCY 的耗电是可接受的。 */
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build()
            /* ★ 3.23.80：空过滤列表用 `emptyList()` 而不是 `null` —— AOSP 两者等价，
               但个别 ROM 对 null 的处理是"匹配不到任何设备"，直接导致零投递。 */
            scanner.startScan(emptyList<ScanFilter>(), st, bgScanCb)
            bgScanning = true
            bgStartedAt = SystemClock.elapsedRealtime()
            bgLastAt = bgStartedAt
            bgZeroRounds = 0
            bgFrames = 0
            AppLog.add(
                "信标后台扫描 ▶ 已启动（LOW_LATENCY · 全量扫+软件过滤 ${bcns.size} 台 · " +
                    "断联 ${CAR_SIGNAL_KEEP_MS / 1000}s 停）"
            )
        } catch (e: Throwable) {
            bgScanning = false
            AppLog.add("信标后台扫描 ▶ startScan 抛异常：${e.javaClass.simpleName} ${e.message ?: ""}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBgScan(reason: String = "") {
        if (!bgScanning) return
        bgScanning = false
        bgBeatAt = 0L
        try { adapter()?.bluetoothLeScanner?.stopScan(bgScanCb) } catch (_: Throwable) { }
        /* ★ 3.23.80：停扫必须留痕。以前这里是静默的，diag 里 00:42:49 启动、
           00:43:09 又启动，中间 20 秒为什么停过一次完全看不出来。 */
        if (reason.isNotEmpty()) AppLog.add("信标后台扫描 ▶ 已停止（$reason）")
    }

    private fun scanErrText(code: Int): String = when (code) {
        ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "扫描已在跑（另一路扫描占着）"
        ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "系统拒绝注册扫描（多半是扫描配额/蓝牙栈状态异常）"
        ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "蓝牙栈内部错误"
        ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "本机不支持该扫描模式"
        ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> "扫描太频繁，被系统限流（等 30 秒）"
        else -> "未知错误"
    }

    private fun scanPermOk(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 31) {
            return c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        }
        @Suppress("DEPRECATION")
        return c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun adapter(): BluetoothAdapter? {
        val c = appCtx ?: return null
        return try {
            (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (_: Throwable) { null }
    }

    @SuppressLint("MissingPermission")
    fun startScan(): String {
        val c = appCtx ?: return "未初始化"
        if (scanning) return "已在扫描"
        if (!scanPermOk(c)) return "缺扫描权限（蓝牙扫描/定位）"
        val ad = adapter() ?: return "本机没有蓝牙适配器"
        if (!ad.isEnabled) return "蓝牙没开"
        val scanner = ad.bluetoothLeScanner ?: return "取不到 BLE 扫描器"
        return try {
            /* ★ 3.23.28：手动扫描和后台信标扫描共用同一份 null-filter 注册会互相判重，
               所以手动开始时先让后台那份退场（停掉手动后 [syncBeaconScan] 会自动接回来）。 */
            stopBgScan("手动扫描让位")
            val st = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build()
            devs.clear()
            scanErr = ""
            scanner.startScan(null, st, scanCb)
            scanning = true
            scanAt = SystemClock.elapsedRealtime()
            AppLog.add("信标测试 ▶ 开始扫描（只扫不连，不占 GATT 槽）")
            "已开始"
        } catch (t: Throwable) {
            scanning = false
            scanErr = t.message ?: t.javaClass.simpleName
            AppLog.add("信标测试 ▶ 启动扫描异常：$scanErr")
            "启动失败：$scanErr"
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan(): String {
        if (!scanning) return "本来就没扫"
        scanning = false
        try { adapter()?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Throwable) { }
        AppLog.add("信标测试 ▶ 停止扫描（本轮共见到 ${devs.size} 台）")
        /* ★ 3.23.28：手动扫完立刻把常驻信标扫描接回来，判据不留空窗。 */
        syncBeaconScan()
        return "已停止"
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.23.10（用户 2026-11-13）：「信标开启多信标功能 可单独选车内和车外
         每一个信标信号值自定义 每个都可选抑制或增强」。

       数据结构：[Bcn] 集合，落盘成 JSON 数组（老的单信标键只做迁移来源，不再写入）。

       语义（两个独立维度）：
         · **role = in / out** —— 这颗信标装在哪。命中（RSSI ≥ 自己的门槛）
           就说明"手机在这个信标旁边" ⇒ in 命中 = 在车内，out 命中 = 在车外。
         · **mode = sup / boost** —— 命中后干什么。
             sup   = 抑制（判在车内 ⇒ 不自动解锁/锁车）
             boost = 增强（判在车外 ⇒ **反向解除**该方向的抑制）

       综合裁决顺序（[beaconVerdict]）：
           boost 任一命中  → 强制放行（覆盖所有抑制判据）
           out(sup) 命中   → 车外
           in(sup) 命中    → 车内
           都不命中        → 判不出（交给磁力/不判）
       ══════════════════════════════════════════════════════════════════════ */

    private fun parseBcns(raw: String): List<Bcn> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<Bcn>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val m = o.optString("mac", "").trim().uppercase()
                if (m.isEmpty()) continue
                out.add(
                    Bcn(
                        mac = m,
                        name = o.optString("name", ""),
                        rssi = o.optInt("rssi", -70).coerceIn(-110, -20),
                        role = if (o.optString("role", "in") == "out") "out" else "in",
                        mode = if (o.optString("mode", "sup") == "boost") "boost" else "sup",
                    )
                )
            }
            out
        } catch (_: Throwable) { emptyList() }
    }

    /**
     * 信标表 → JSON。
     *
     * ★★★ 3.23.76（用户 2026-11-15「蓝牙信标为什么不显示当前信号？」）：
     *   这里原来只吐**配置项**（mac/name/rssi/role/mode），其中 `rssi` 是**门槛**，
     *   不是当前信号 —— 于是界面上每台信标只能看到「信号门槛 -70 dBm」，
     *   当前实际收没收到、收到多强，一个字都没有。用户配好信标后完全无法判断
     *   它到底在不在工作（到底是没扫到、还是扫到了但没到门槛）。
     *
     *   现在加 `nowRssi`：**实时读数**，取自 [rssiOf]（与判据同源、同一个 6 秒新鲜期）。
     *   0 = 最近 6 秒没收到这台信标的广播 —— 界面显示「未扫到」，与「-100 dBm」区分开。
     *
     *   ⚠ 落盘走的是 `bcnsJson(list)`（withLive 默认 false）—— **实时值绝不能写进配置**，
     *     否则下次启动会把上次的瞬时读数当成门槛读回来。
     */
    private fun bcnsJson(list: List<Bcn>, withLive: Boolean = false): String {
        val arr = org.json.JSONArray()
        for (b in list) {
            val o = org.json.JSONObject()
            o.put("mac", b.mac)
            o.put("name", b.name)
            o.put("rssi", b.rssi)
            o.put("role", b.role)
            o.put("mode", b.mode)
            if (withLive) o.put("nowRssi", rssiOf(b.mac) ?: 0)
            arr.put(o)
        }
        return arr.toString()
    }

    private fun saveBcns(list: List<Bcn>) {
        bcns = list
        prefs?.edit()?.putString(K_BEACONS, bcnsJson(list))?.apply()
        reconcileEnabled()
        /* ★ 3.23.28：配了第一台信标就得把常驻扫描拉起来；清空则收掉。 */
        syncBeaconScan()
    }

    /** 兼容旧调用：给一台设备时按「车内 · 抑制 · -70」加进列表；空串 = 清空全部。 */
    fun pickBeacon(mac: String): String {
        val m = mac.trim().uppercase()
        if (m.isEmpty()) {
            saveBcns(emptyList())
            return "已清空信标"
        }
        return addBeacon(m, "in", "sup", -70)
    }

    /** 加一台信标（已存在则更新）。 */
    fun addBeacon(mac: String, role: String, mode: String, rssi: Int): String {
        val m = mac.trim().uppercase()
        if (m.isEmpty()) return "MAC 为空"
        val r = if (role == "out") "out" else "in"
        val md = if (mode == "boost") "boost" else "sup"
        val th = rssi.coerceIn(-110, -20)
        val nm = devs[m]?.name ?: ""
        val one = Bcn(m, nm, th, r, md)
        val next = bcns.filter { it.mac != m } + one
        saveBcns(next)
        AppLog.add(
            "信标测试 ▶ 已加入 ${AppLog.maskId(m)}（" +
                (if (r == "in") "车内" else "车外") + " · " +
                (if (md == "sup") "抑制" else "增强") + " · 门槛 $th dBm）"
        )
        return "已加入"
    }

    fun updateBeacon(mac: String, role: String?, mode: String?, rssi: Int?): String {
        val m = mac.trim().uppercase()
        val cur = bcns.firstOrNull { it.mac == m } ?: return "没有这台信标"
        val one = cur.copy(
            role = when (role) { "in" -> "in"; "out" -> "out"; else -> cur.role },
            mode = when (mode) { "sup" -> "sup"; "boost" -> "boost"; else -> cur.mode },
            rssi = (rssi ?: cur.rssi).coerceIn(-110, -20),
        )
        saveBcns(bcns.map { if (it.mac == m) one else it })
        return "已更新"
    }

    fun removeBeacon(mac: String): String {
        val m = mac.trim().uppercase()
        val next = bcns.filter { it.mac != m }
        if (next.size == bcns.size) return "没有这台信标"
        saveBcns(next)
        AppLog.add("信标测试 ▶ 已移除 ${AppLog.maskId(m)}")
        return "已移除"
    }

    /** 某台信标此刻的 RSSI；超过新鲜期返回 null。 */
    private fun rssiOf(mac: String): Int? {
        val d = devs[mac] ?: return null
        if (SystemClock.elapsedRealtime() - d.at > BEACON_FRESH_MS) return null
        return d.rssi
    }

    /**
     * 某台信标这次要拿什么门槛去比。
     *
     * ★★★ 3.23.81（用户 2026-11-16「信标增强不设置门槛，不做车内外判定，
     *   只用来添加采样数据做波形优化」）：
     *   车外「增强」信标**根本没有门槛这个概念** —— 它不参判，返回 0 只是让
     *   [statusJson] 那一栏别显示一个假的 -75 误导人。
     *   只有车内「抑制自动」这一路才用用户自己配的门槛。
     */
    private fun thresholdOf(b: Bcn): Int = if (b.mode == "boost") 0 else b.rssi

    /**
     * 命中的信标（RSSI ≥ 门槛），带实际读数。按信号从强到弱。
     *
     * ★★★ 3.23.81：**车外增强信标不进这张表**。
     *   它没有门槛，也就谈不上"命中"；它唯一的出口是 [bcnOutRssi]，
     *   并进融合采样去做波形/解锁灵敏度优化，不投票决定车内外。
     */
    fun bcnHits(): List<Pair<Bcn, Int>> {
        if (!beaconOn) return emptyList()
        val out = ArrayList<Pair<Bcn, Int>>()
        for (b in bcns) {
            if (b.mode == "boost") continue
            val r = rssiOf(b.mac) ?: continue
            if (r >= b.rssi) out.add(b to r)
        }
        out.sortByDescending { it.second }
        return out
    }

    /**
     * ★★★ 3.23.78：车外「增强解锁」信标的实时读数 —— 给示波器画第二条曲线。
     *
     * 取所有 `mode=boost` 信标里**最新鲜且最强**的那一台；都收不到返回 0
     * （0 是"没有读数"的哨兵，和 raw/filt 的 0 语义一致，前端遇 0 断线）。
     * 只读、无副作用，被 [BleScanService.scopeAddPoint] 每个采样点调一次。
     *
     * ★★★ 3.23.82 修一个把整条通路堵死的低级错误（用户 2026-11-16
     *   「示波器波形为什么选了信标增强没有变化？」）：
     *   原来写的是 `var best = 0` 然后 `if (r > best) best = r` ——
     *   **RSSI 全是负数，`-60 > 0` 永远不成立** ⇒ 这函数恒返回 0
     *   ⇒ bcnSample 恒 0 ⇒ 融合采样永远走 `bcnSample == 0 -> rawSample` 分支
     *   ⇒ 波形一个像素都不变、橙线永远不显示。配了等于没配。
     *   现在用 null 当"还没取到"，第一次直接赋值，之后才比大小。
     *
     * ★★★ 3.23.82 第二处：**不再受 `beaconOn` 管**。
     *   3.23.81 已定案「增强信标不参判、只做采样」，那它就不该被"信标判据总开关"掐掉 ——
     *   否则用户关了判据 ⇒ 采样也没了 ⇒ 波形不动，且界面上没有任何提示。 */
    fun bcnOutRssi(): Int {
        var best: Int? = null
        for (b in bcns) {
            if (b.mode != "boost") continue
            val r = rssiOf(b.mac) ?: continue
            if (best == null || r > best) best = r
        }
        return best ?: 0
    }

    /** 已配置的车外「增强解锁」信标台数（界面/说明用）。 */
    fun bcnOutCount(): Int = bcns.count { it.mode == "boost" }

    /**
     * 信标综合裁决 —— **只看「车内 · 抑制」那一路**。
     * @return "in" = 判在车内 / "out" = 判在车外 / "" = 判不出
     *
     * ★★★ 3.23.81 删掉 "boost" 这一档：车外增强信标不参判
     *   （用户：「不做车内外判定，只用来添加采样数据做波形优化」）。
     */
    fun beaconVerdict(): String {
        val hits = bcnHits()
        if (hits.isEmpty()) return ""
        // 车外优先级高于车内：能确认在车外时，别因为另一颗车内信标偶尔漏进来就误判
        if (hits.any { it.first.role == "out" }) return "out"
        if (hits.any { it.first.role == "in" }) return "in"
        return ""
    }

    /** 兼容旧接口：信标是否判在车内。 */
    fun beaconInCar(): Boolean = beaconVerdict() == "in"

    /** 多信标列表快照（给界面）。★ 3.23.76：带 `nowRssi` 实时读数（0 = 最近 6 秒没扫到）。 */
    fun beaconsJson(): String = bcnsJson(bcns, withLive = true)

    /* ★ 3.23.10：示波器「信号值」框要显示磁力值与车内外 —— 给 bleState 用的轻量只读口。
       不调 statusJson（那个要序列化整张信标表，1Hz 调用太重）。 */
    /** 当前磁力（未校准 EMA）四舍五入到整数 μT；0 = 还没采到。 */
    fun magNowUt(): Int {
        // ★ 3.23.59：没在采就不报数值 —— 否则传感器停了还拿停之前的旧值冒充"当前磁力"，
        //   波形图上会看成"磁力卡住不动"。返回 0 时界面显示 "--"。
        if (!magListening) return 0
        val v = if (hasUncal) uncalSmooth else smoothMag
        return if (v <= 0f) 0 else v.toInt()
    }

    /**
     * ★★★ 3.23.76（用户 2026-11-15「磁力为什么没有采样？」）：
     *   **没在采的时候要说清为什么** —— 原来界面只显示「--」，
     *   用户分不清是"磁力计坏了""开关没开"还是"被别的省电策略停了"。
     *
     *   diag-20261115-210243 的现场就是最后一种：手机反复插拔充电，
     *   每次插上都触发「充电时停止采集」，整条采集栈（判定/直连/媒体/磁力/信标）
     *   一起进休眠，磁力采样跟着停 —— 而界面上只有一句「--」，看不出来。
     *
     * @return 空串 = 正在采样；否则是停采原因码：
     *   charge / wifi / sched / temp / media / manual（同 [com.qinl.car.pub.AutoPause.stopReasonCode]）
     *   · "gate" = 蓝牙未认证且判定不在车内（3.23.59 的闸门，省电设计，正常）
     *   · "off"  = 三个磁力功能都没开
     */
    fun magStopCode(): String {
        if (magListening) return ""
        if (magSuspended) {
            return try {
                com.qinl.car.pub.AutoPause.stopReasonCode(appCtx ?: return "sched")
            } catch (_: Throwable) { "sched" }
        }
        val want = magOn || magPulseUt > 0 || magTempOn
        if (!want) return "off"
        return "gate"
    }

    /**
     * 判定结果的短码："in" = 车内 / "out" = 车外 / "" = 判不出。
     *
     * ★★★ 3.23.91：**只看信标** —— [CabinPresence] 的推导已整体退场。
     *   示波器判定格显示的就是这个值。
     */
    fun inCarStateCode(): String = try {
        beaconVerdict()
    } catch (_: Throwable) { "" }

    // ───────────────────────────── ② 磁力 ─────────────────────────────

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.23.23（用户 2026-11-13）：「磁力解锁和上锁为什么只能生效一次？
         为什么不能让用户输入自定义值呢？我当时要求是用户如果选择磁力解锁和上锁的话，
         它下面就会出现一个自定义输入框，解锁和上锁通用一个数值。如果磁力值阈值
         瞬间超过了预设值，就说明用户想要解锁和上锁」

       ⇒ 上一版的触发源是**车内外判定翻转**（out↔in）：判据不翻转就永远不再触发，
         而且刚翻进车内那一下还会被「车内时禁止自动解锁」拦掉 —— 看起来就是"只生效一次"。
         现在换成**磁场脉冲**：
           · 瞬时磁力 ≥ 阈值（默认 1000 μT）⇒ 认为用户拿磁铁做了个动作；
           · 必须**回落**到阈值的 55% 以下才重新武装（施密特）⇒ 吸一次只算一次，不连发；
           · 两次之间至少 2.5 秒，防止抖动。
         动作是什么由 BleScanService 按**当前车锁状态**决定（锁着就解、开着就锁），
         所以同一块磁铁、同一个阈值，既能解也能锁 —— 一个数值管两个方向。
       ══════════════════════════════════════════════════════════════════════ */

    /** 触发阈值（μT）。0 = 未启用（两个触发开关都关时由服务置 0）。 */
    @Volatile var magPulseUt: Int = 0

    /** 脉冲回调：参数 = 触发时的瞬时 μT。 */
    @Volatile var magPulseSink: ((Int) -> Unit)? = null

    private var magPulseArmed = true
    @Volatile private var magPulseLastAt = 0L

    private fun noteMagPulse(now: Long) {
        val th = magPulseUt
        if (th <= 0) { magPulseArmed = true; return }
        /* ★★★ 3.23.92：判据从「瞬时电平」改成「200ms 内跳变量」。
           理由和 [magJump] 完全一样 —— 电平里那份手机硬铁偏移换个机型就变，
           同一个阈值在这台手机上"磕一下"，在另一台上可能"拿在手里"就一直成立。
           跳变量把它减掉了，阈值才真正可移植。
           ★★★ 3.23.99 补（diag-20261116-175058，用户「示波器显示的值比之前都大过 100 了呀，
             为什么还是不行？」）：**这里漏了缓进通道。**
             现场 17:49:42~53 一共 5 次「碰磁铁（缓进 120/207/200 μT ≥ 门槛 100）→ 由磁力手势
             接管」，但真正发动作的本函数只看 `magJumpUt`，而那一整段它的值只有 0~4
             ⇒ 只有 17:49:53 那次碰巧快速靠近、跳变冲到 114 才真的上了锁。
             这就是「非要拿强磁贴上去才行」的全部原因。
           ⇒ 与 [tickJump] 用同一套双通道：`max(200ms 跳变, 缓进)` ≥ 阈值。 */
        val inst = if (hasUncal) uncalMag else uncalSmooth
        val rise = if (magBaseSlow > 0f) inst - magBaseSlow else 0f
        val byJump = magJumpUt >= th
        val hit = maxOf(magJumpUt, rise)
        if (!magPulseArmed) {
            // 两条都要回落才算重新武装 —— 否则缓进通道会在贴着磁铁时每帧重触发。
            if (magJumpUt < th * 0.55f && rise < th * 0.55f) magPulseArmed = true
            return
        }
        if (hit < th) return
        if (now - magPulseLastAt < 2500L) return
        magPulseArmed = false
        magPulseLastAt = now
        AppLog.add("磁力手势 ▶ ${if (byJump) "跳变" else "缓进"} ${hit.toInt()} μT ≥ 阈值 $th μT")
        try { magPulseSink?.invoke(hit.toInt()) } catch (_: Throwable) {}
    }

    /**
     * 磁力采样的**总开关** —— 用户开了哪些磁力功能与「现在该不该采」两件事合并判。
     *
     * ★ 3.23.56：把 [magTempOn]（碰磁铁开临停，**默认开**）也算进来 ——「磁力判据」卡删除后
     *   它成了磁力采样最后一个可能的拉起方，不加这条的话"只开临停"的用户采样根本不跑。
     *
     * ★★★ 3.23.59（用户原话：「磁力只在蓝牙认证或者车内的时候获取，其他时间一律停止」）：
     *   在原来的「开关全关 ⇒ 停」之外，**再加一道闸门** [magGateOpen]。
     *   磁力手势只有两个用途：碰磁铁开临停（人在车内）、碰磁铁解/上锁（需要能发控车帧）。
     *   这两件事以外的时刻采到的数值没人用，白耗电 ⇒ 一律不采。
     */
    fun refreshPulseConfig() {
        if (refreshing) return
        refreshing = true
        try {
            val u = try { MediaBtProbe.magTriggerUnlock() } catch (_: Throwable) { false }
            val l = try { MediaBtProbe.magTriggerLock() } catch (_: Throwable) { false }
            magPulseUt = if (u || l) (try { MediaBtProbe.magTrigUt() } catch (_: Throwable) { 1000 }) else 0
            val want = magOn || u || l || magTempOn
            val need = want && magGateOpen()
            if (need == magListening) return
            if (need) {
                val r = startMag()
                AppLog.add("磁力采样 ▶ 已开启（" + magGateText() + "）→ " + r)
            } else {
                stopMag()
                AppLog.add(
                    "磁力采样 ▶ 已停止（" +
                        (if (!want) "所有磁力功能都没开" else magGateText() + "，用不到磁力手势") +
                        "）—— 省电"
                )
            }
        } finally {
            refreshing = false
        }
    }

    /**
     * ★★★ 3.23.59：磁力采样闸门 —— **只有这两种时候才采**：
     *
     *   ① 蓝牙已认证（[BleDirectSession.isLive]，能直发控车帧）—— 碰磁铁解/上锁走得通；
     *   ② 判定人在车内（[CabinPresence.isInside] == true）—— 碰磁铁开临停走得通。
     *
     * 其余时间（车外且链路未认证）采了也没人用 ⇒ 传感器彻底不开。
     */
    private fun magGateOpen(): Boolean {
        if (magSuspended) return false
        val live = try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() } catch (_: Throwable) { false }
        if (live) return true
        /* ★★★ 3.23.91：闸门的第二条件是「人在车内」—— 现在只有信标能给这个结论
           （[CabinPresence.isInside] 已恒 null）。信标判在车内 ⇒ 手机就在车里 ⇒ 值得采。
           ⚠ 这里**不看**「车内外拦截」开关：那个管的是"拦不拦动作"，
             采不采磁力是省电问题，两件事不能混。 */
        return try { beaconVerdict() == "in" } catch (_: Throwable) { false }
    }

    /**
     * ★ 3.23.59：休眠开关。进休眠前置 true（磁力立刻停），退休眠后置 false
     * （自动按闸门重算）。和「开关全关」不一样：它不改用户设置，只是临时不采。
     */
    fun setMagSuspended(on: Boolean) {
        if (magSuspended == on) return
        magSuspended = on
        refreshPulseConfig()
    }

    /** 闸门当前是「怎么开着」的 —— 只给日志 / 诊断看。 */
    fun magGateText(): String {
        if (magSuspended) return "休眠中"
        val live = try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() } catch (_: Throwable) { false }
        if (live) return "蓝牙已认证"
        /* ★ 3.23.91：第二条件只剩信标（CabinPresence 已退场）。 */
        return if (try { beaconVerdict() == "in" } catch (_: Throwable) { false })
            "信标判在车内" else "蓝牙未认证且信标未判车内"
    }

    private val magListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent?) {
            val ev = e ?: return
            val now = SystemClock.elapsedRealtime()
            when (ev.sensor.type) {
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    /* 校准值：只做显示（用户实测它会因为系统校准而"回落"，不能当判据）。 */
                    rawX = ev.values[0]; rawY = ev.values[1]; rawZ = ev.values[2]
                    val m = sqrt(rawX * rawX + rawY * rawY + rawZ * rawZ)
                    rawMag = m
                    smoothMag = if (smoothMag <= 0f) m else smoothMag + MAG_EMA * (m - smoothMag)
                    if (magPeak <= 0f || smoothMag > magPeak) magPeak = smoothMag
                    if (magFloor <= 0f || (smoothMag > 1f && smoothMag < magFloor)) magFloor = smoothMag
                    /* 兜底：本机没有未校准通道时，只能拿校准值顶上（并标记，界面会提示）。 */
                    if (!hasUncal) {
                        uncalMag = m
                        uncalSmooth = smoothMag
                        magAt = now
                        noteBaseSlow(m)
                        scopePush(now, rawX, rawY, rawZ, m, smoothMag)
                        tickJump(now)
                    }
                }
                Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> {
                    /* ★ 判据源：values[0..2] 是**未减硬铁 bias** 的原始三轴，
                     *   磁铁/支架的贡献原样保留；values[3..5] 才是系统估计并扣除的 bias。 */
                    hasUncal = true
                    uncalX = ev.values[0]; uncalY = ev.values[1]; uncalZ = ev.values[2]
                    biasX = ev.values[3]; biasY = ev.values[4]; biasZ = ev.values[5]
                    val um = sqrt(uncalX * uncalX + uncalY * uncalY + uncalZ * uncalZ)
                    uncalMag = um
                    uncalSmooth = if (uncalSmooth <= 0f) um else uncalSmooth + MAG_EMA * (um - uncalSmooth)
                    biasMag = sqrt(biasX * biasX + biasY * biasY + biasZ * biasZ)
                    magAt = now
                    noteBaseSlow(um)
                    scopePush(now, uncalX, uncalY, uncalZ, um, uncalSmooth)
                    tickJump(now)
                }
            }
            /* ★ 3.23.31：判定边沿**整条停用**（见 BleScanService.onStartCommand 的说明）——
               它会把"未执行"也算进 15 秒冷却，还把"判在车内"和"禁止车内解锁"困成死循环。
               函数体保留（诊断/回归用），这里只不再调用，连日志也不再产生。 */
            /* try { noteMagEdge(now) } catch (_: Throwable) {} */
            /* ★ 3.23.23：磁力手势（瞬时冲过阈值）—— 唯一触发源。 */
            try { noteMagPulse(now) } catch (_: Throwable) {}
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) { }
    }

    /**
     * ★★★ 3.23.98：维护「慢基线」（[magBaseSlow]）。只在 [magListener] 里调。
     *
     * 规则：**下降立刻跟随、上升极慢**。
     *   · 下降立刻跟随 ⇒ 人把手机拿远时基线马上落到低位，下一次靠近立刻有增量；
     *   · 上升 0.001/帧（15Hz 采样下时间常数≈67s）⇒ 缓慢靠近的 5~10 秒里基线几乎不动，
     *     `rise` 拿到的是真实增量；而长时间贴着磁铁时基线会慢慢爬上去，`rise` 自然归零，
     *     不会出现「一直贴着就一直触发」。
     */
    private fun noteBaseSlow(v: Float) {
        if (v <= 0f) return
        val b = magBaseSlow
        magBaseSlow = if (b <= 0f || v < b) v else b + 0.001f * (v - b)
    }

    /**
     * ★★★ 3.23.92：把这一帧的瞬时模长喂进跳变窗口，并重算峰峰值。
     *
     * 只在 [magListener] 里调（传感器线程），不在别处调 —— 窗口必须按**原始采样帧**填，
     * 中间插一帧别的来源就会把峰峰值算歪。
     *
     * 窗口取最近 [JP_WIN_MS]：超时的点直接 break（环形是按时间递增写入的，从新往旧走）。
     */
    private fun noteJumpWin(now: Long, v: Float) {
        if (v <= 0f) return
        jpV[jpHead] = v
        jpT[jpHead] = now
        jpHead = if (jpHead + 1 >= JP_CAP) 0 else jpHead + 1
        if (jpN < JP_CAP) jpN++
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        var k = 0
        while (k < jpN) {
            val i = ((jpHead - 1 - k) % JP_CAP + JP_CAP) % JP_CAP
            if (now - jpT[i] > JP_WIN_MS) break
            val x = jpV[i]
            if (x < lo) lo = x
            if (x > hi) hi = x
            k++
        }
        magJumpUt = if (hi > lo) hi - lo else 0f
    }

    // ───────────────────── 磁力示波器：写入 / 读取（3.23.1） ─────────────────────
    /**
     * 写一个采样点。只在 [magListener] 里调，天然在传感器线程。
     *
     * `SCOPE_MIN_DT_MS` 节流：某些机型 `SENSOR_DELAY_GAME` 实际给 100 Hz，
     * 不节流的话 72 秒窗口只有 36 秒历史，而且前端增量也翻倍。
     */
    private fun scopePush(now: Long, x: Float, y: Float, z: Float, m: Float, s: Float) {
        if (now - scLastPushAt < SCOPE_MIN_DT_MS) return
        scLastPushAt = now
        val i = scHead
        scT[i] = now
        scX[i] = x; scY[i] = y; scZ[i] = z
        scM[i] = m; scS[i] = s
        scHead = if (i + 1 >= SCOPE_CAP) 0 else i + 1
        scSeq += 1
    }

    /**
     * 打一个事件标记（画在示波器上的一条竖线）。
     *
     * kind：1=碰磁铁 2=吸附 4=把手命中 8=临停开 16=临停关
     * 外部（[com.qinl.car.pub.BleScanService] 的把手回调）也会调这个。
     */
    fun markScopeEvent(kind: Int) {
        synchronized(scEv) {
            if (scEv.size >= SCOPE_EV_CAP) scEv.removeFirst()
            scEv.addLast(longArrayOf(SystemClock.elapsedRealtime(), kind.toLong()))
        }
    }

    /** 切采样率。示波器卡片可见时 "1"（50Hz），离开时 "0"（16Hz）。 */
    fun setScopeRate(on: Boolean): String {
        if (scopeFast == on) return if (on) "已是 50Hz" else "已是 16Hz"
        scopeFast = on
        if (magListening) reregisterMag(on)
        return if (on) "已切 50Hz（费电，仅调试用）" else "已切 16Hz"
    }

    /**
     * 只重挂监听，**不重置任何判据状态**。
     *
     * `startMag()` 会把 `uncalSmooth` 清零，切档时走那条路会让 EMA 重建、
     * 吸附态瞬间掉成 false —— 示波器开关不该影响判据。这里只 unregister/register。
     */
    private fun reregisterMag(fast: Boolean) {
        val c = appCtx ?: return
        val sm = c.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val s = magSensor ?: return
        try {
            sm.unregisterListener(magListener)
            val delay = if (fast) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_UI
            sm.registerListener(magListener, s, delay)
            if (hasUncal) magUncal?.let { sm.registerListener(magListener, it, delay) }
        } catch (_: Throwable) { }
    }

    /** 清空示波器缓冲（不动判据、不动阈值）。 */
    fun clearScope(): String {
        scHead = 0
        scSeq = 0L
        scLastPushAt = 0L
        synchronized(scEv) { scEv.clear() }
        return "已清空磁力波形"
    }

    /**
     * 取增量点。`sinceSeq < 0` 表示首次：只回最近 [wantMs] 毫秒，不一次性吐 72 秒。
     *
     * 返回：
     * ```json
     * {"seq":123,"rate":50,"reset":0,"pts":[[t,x,y,z,m,s],...],"evs":[[t,kind],...]}
     * ```
     * `reset=1` 表示前端游标已被环形覆盖（或首次），应整屏重画。
     */
    fun scopeJson(sinceSeq: Long, wantMs: Long): String {
        val o = org.json.JSONObject()
        val head = scHead
        val seq = scSeq
        val total = minOf(seq, SCOPE_CAP.toLong()).toInt()
        val oldestSeq = seq - total          // 最老那个点对应的「写入前」的 seq
        val from: Int
        val reset: Boolean
        if (sinceSeq < 0 || sinceSeq > seq || sinceSeq < oldestSeq) {
            // 首次 / 游标被覆盖：回一个时间窗
            val winFrom = SystemClock.elapsedRealtime() - wantMs.coerceIn(2_000L, 70_000L)
            var idx = 0
            while (idx < total && scT[(head - total + idx + SCOPE_CAP) % SCOPE_CAP] < winFrom) idx++
            from = idx
            reset = true
        } else {
            from = (sinceSeq - oldestSeq).toInt()
            reset = false
        }
        val cnt = total - from
        val pts = org.json.JSONArray()
        for (k in from until total) {
            val i = (head - total + k + SCOPE_CAP) % SCOPE_CAP
            val a = org.json.JSONArray()
            a.put(scT[i])
            a.put((scX[i] * 10).toInt() / 10.0)
            a.put((scY[i] * 10).toInt() / 10.0)
            a.put((scZ[i] * 10).toInt() / 10.0)
            a.put((scM[i] * 10).toInt() / 10.0)
            a.put((scS[i] * 10).toInt() / 10.0)
            pts.put(a)
        }
        val evs = org.json.JSONArray()
        synchronized(scEv) {
            for (e in scEv) {
                val a = org.json.JSONArray()
                a.put(e[0]); a.put(e[1])
                evs.put(a)
            }
        }
        o.put("seq", seq)
        o.put("rate", if (scopeFast) 50 else 16)
        o.put("reset", if (reset) 1 else 0)
        o.put("cnt", cnt)
        o.put("pts", pts)
        o.put("evs", evs)
        /* 参考线用的实时量：基线 / 增量 / 阈值 / 吸附门槛 / 碰磁铁门槛。 */
        o.put("jumpUt", magJump.toInt())
        /* ★ 3.23.92：当前 200ms 跳变量（参考线要能看出离门槛还有多远）。 */
        o.put("jumpDelta", magJumpUt.toInt())
        o.put("mountUt", (uncalSmooth * 10).toInt() / 10.0)
        o.put("mounted", if (isMounted) 1 else 0)
        return o.toString()
    }

    /** 每次磁力采样调一次（约 16 Hz）。
     *
     * ★★★ 3.22.25 职责彻底分开：
     *   ① **碰磁铁** → 临时下车。200ms 内跳变量 ≥ [magJump]（默认 200 μT）
     *      ⇒ 记一次，累计到 [jumpsNeed] 就进临时下车。这是唯一触发源。
     *   ② **吸附** → 只表示"手机现在在不在支架上"，仅供参考，不触发任何动作。
     *
     * 3.22.20~3.22.24 的错误：把①挂在②的翻转上。手机放在支架上（吸附态一两百 μT）
     * 就等于是"碰过磁铁"，日常放着天天误触发；而阈值方向设成"≤"且门槛高于实测值时，
     * 更是恒真 ⇒ 一启动就必进一次临时下车（用户 diag-20261112-210903 实测）。
     */
    private fun tickJump(now: Long) {
        /* ★ 3.23.92：先把这一帧喂进跳变窗口，后面两个判据都读 [magJumpUt]。
           必须在任何判据**之前** —— 否则用的是上一帧的峰峰值。 */
        noteJumpWin(now, if (hasUncal) uncalMag else uncalSmooth)
        magSnapshot(now)
        /* ───── ① 碰磁铁 = 临时下车的**唯一**触发源 ─────
           ★★★ 3.22.25（用户 2026-11-12 21:2x）：「临时下车开启 是需要超过1000的
             这个是需要手机去触碰一下磁铁才开启，临时下车，并不是吸附就开启啊」
           ⇒ 旧实现把「吸附状态翻转」当成了临时下车触发器，完全错了：
             吸附是**稳态**（手机放在支架上，一两百 μT），碰磁铁才是**尖峰**。
           ★★★ 3.23.92（用户 2026-11-16「磁力的所有自定义的值应该做成跳变值才对」）：
             判据从「瞬时电平 ≥ 门槛」改成「[JP_WIN_MS] 内峰峰值 ≥ 门槛」。
             电平里含手机硬铁偏移（每台不同）+ 车体干扰，换个手机同一个门槛就不成立；
             跳变把这些常量全部消掉，门槛跨机型通用。
             触发是**边沿**：跳变量一旦越过门槛就记一次，然后等它回落到 55% 以下才重新武装
             （施密特），所以"贴着磁铁不掉"不会连发，"磕一下就松手"也只需一次。 */
        /* ★★★ 3.23.98（用户 2026-11-16「磁力解锁上锁、临时下车失效」diag-20261116-173517）：
           **门槛改成界面那个值 + 增加「缓进」通道。** 两个独立 bug：
             · 3.23.92 起界面「磁力触发阈值」写的是 `MediaBtProbe.magTrigUt`（手势阈值），
               而这里读的是另一个键 `magJump` —— 现场：设 100，日志照打 200，完全脱钩；
             · 判据只有「200ms 峰峰值」，只能抓磕碰。用户把手机**缓缓挪到磁铁旁**时
               真实增量 199 μT、200ms 峰峰值只有 4 μT ⇒ 永远不触发。
           ⇒ 现在就两条通道取大者：
             · byJump = 200ms 峰峰值 ≥ 门槛（快碰，原逻辑）；
             · byRise = 当前读数 − 慢基线 ≥ 门槛（缓进，见 [magBaseSlow]）。
           两条各自有自己的重新武装条件，互不干扰。 */
        val thr = try {
            val u = com.qinl.car.pub.MediaBtProbe.magTrigUt().toFloat()
            if (u > 0f) u else magJump
        } catch (_: Throwable) { magJump }
        val inst = if (hasUncal) uncalMag else uncalSmooth
        val rise = if (magBaseSlow > 0f) inst - magBaseSlow else 0f
        val byJump = magJumpUt >= thr
        val byRise = rise >= thr && inst > 0f
        val hit = maxOf(magJumpUt, rise)
        if (thr > 0f) {
            // 重新武装：跳变回落到 55% 以下（快碰通道）或读数从触发点掉够 55% 门槛（缓进通道）。
            if (magJumpUt < thr * JUMP_REARM_RATIO ||
                (lastTriggerMag > 0f && inst <= lastTriggerMag - thr * JUMP_REARM_RATIO)
            ) jumpArmed = true
            if (jumpArmed && (byJump || byRise)) {
                jumpArmed = false
                lastTriggerMag = inst
                countChange(hit, now, thr, if (byJump) "跳变" else "缓进")
            }
        }

        /* ───── ② 吸附状态 = 纯显示，不做任何动作 ─────
           ★★★ 3.23.95（用户 2026-11-16 选「B. 干脆废掉吸附只留显示」）：
             判据存在但**从不产生行为**。原因：门槛 800 是绝对电平，而实车两个方向都碰不到 ——
             车外手持 194~221、吸上支架后车体屏蔽地磁掉到 102~118，两头都不沾 800，
             于是 `isMounted` 恒为 false，「吸回支架取消临停」这条边沿从来没触发过一次。
             既然它既判不准、又救不了场，就彻底断掉它的动作能力：
             取消临时下车改由**解锁命中**（自动/微动/手动）与**车速 ≥ 5 km/h** 两条承担，
             人回车里必然解锁，这条路本来就比磁力可靠。
             这里剩余的逻辑只喂 [isMounted] 日志与 `statusJson.mounted`，纯参考。 */
        val th = magDelta
        if (th <= 0f) return
        val v = uncalSmooth
        /* ★ 3.22.29：碰完磁铁有一小段「别急着判吸附」的静默期。
           原因：`ge` 方向（磁力强=车内）下，碰磁铁那个 1000+ 的尖峰本身就落在门槛内侧，
           0.3 秒记完「碰磁铁」、2 秒后就会被判「吸附」⇒ 刚开的临停当场被自己撤掉。
           15 秒之后如果还在门槛内侧，那才是真的吸回支架了。 */
        if (now < mountMuteUntil) {
            mountSince = 0L
            return
        }
        if (isMounted) {
            if (outOfCarSide(v, th)) {
                isMounted = false
                mountSince = 0L
            }
        } else {
            if (overTh(v, th)) {
                if (mountSince == 0L) mountSince = now
                if (now - mountSince >= MOUNT_HOLD_MS) {
                    isMounted = true
                    mountSince = 0L
                    markScopeEvent(2)
                    /* ★ 3.23.95：这里**故意不再调 cancelTempAway**。
                       （3.22.29~3.23.94 曾在这里按边沿撤临停，但门槛 800 在本车上永不成立，
                        那条分支是死代码；留着只会让下一个人以为磁力还能救场。） */
                    AppLog.add("磁力测试 ▶ 吸附状态翻转 → 已吸附（仅状态显示，不触发任何动作）")
                }
            } else {
                mountSince = 0L
            }
        }
    }

    /** 记一次「碰磁铁」。只有这里会进临时下车。 */
    private fun countChange(v: Float, now: Long, th: Float, via: String) {
        if (lastJumpAt != 0L && now - lastJumpAt < JUMP_GAP_MS) {
            AppLog.add("磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT）距上次不足 ${JUMP_GAP_MS}ms，不计入次数")
            return
        }
        lastJumpAt = now
        mountMuteUntil = now + MOUNT_MUTE_AFTER_HIT_MS
        /* ★★★ 3.23.31（用户 2026-11-13，diag-20261113-214116）：
           「我应该靠近磁铁，他应该解锁的 为什么会被临时下车拦截？」
           —— 同一个"吸一下"被**两个功能同时消费**：磁力手势想解锁，碰磁铁又想进临停，
           结果手势被抑制后临停照进 10 分钟，之后所有自动锁车全被拦。用户的意图很明确：
           开了「磁力解锁/上锁」就是拿磁铁当开关，那就**手势优先**，不再兼领临停。
           （想只用临停、不用手势的用户，不打开那两颗触发开关即可。） */
        if (magPulseUt > 0) {
            /* ★★★ 3.23.91（用户 2026-11-16「只用信标做车内外的判定 … 如果用户没有选择信标，
               触碰临时下车 和 上锁解锁只能选一个」）：
               分流只看信标：
                 · 信标判在车内 ⇒ 手势让开，这一下按「临时下车」处理；
                 · 信标判在车外 / 没配信标 / 拦截开关关掉 ⇒ 手势接管（按车锁状态解/锁）。
               没配信标时「临时下车」与「磁力解锁/上锁」是**二选一**（设置页互斥，
               写入时也会互相关掉，见 [setMagTempOn] 与 MediaBtProbe 的两个 setter），
               所以这里不会出现"两个都要干"的歧义 —— 走到这里就说明用户选的是手势。 */
            val bcnIn = try {
                CabinPresence.isInterceptOn() && beaconVerdict() == "in"
            } catch (_: Throwable) { false }
            if (!bcnIn) {
                markScopeEvent(1)
                val why = try {
                    when {
                        !CabinPresence.isInterceptOn() -> "车内外拦截已关"
                        !hasBeacons() -> "没配信标"
                        beaconVerdict() == "out" -> "信标判在车外"
                        else -> "信标无结论"
                    }
                } catch (_: Throwable) { "判不出" }
                AppLog.add(
                    "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}）" +
                        "→ 由「磁力手势」接管（$why），不进入临时下车"
                )
                return
            }
            AppLog.add(
                "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}）" +
                    "→ 信标判在车内，手势让开 → 按「临时下车」处理"
            )
        }
        /* ★ 3.23.9：开关关掉后**只记录不触发** —— 仍然打示波器标记 + 写日志，
           因为这条日志是用户标定「碰磁铁峰值」时唯一的一手数据。 */
        if (!magTempOn) {
            markScopeEvent(1)
            AppLog.add(
                "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}），" +
                    "但「碰磁铁开临时下车」已关闭 → 只记录，不进入临时下车"
            )
            return
        }
        jumps += 1
        markScopeEvent(1)
        AppLog.add(
            "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}，累计 $jumps/$jumpsNeed）"
        )
        if (jumps >= jumpsNeed) {
            jumps = 0
            enterTempAway(tempMinutes, "mag")
        }
    }

    /** 每 [MAG_LOG_MS] 落一行磁力快照 —— 标定阈值时唯一的一手数据。 */
    private fun magSnapshot(now: Long) {
        if (magLogAt != 0L && now - magLogAt < MAG_LOG_MS) return
        magLogAt = now
        val tail = if (hasUncal) "" else "｜⚠本机无未校准通道，判据已退回校准值"
        val hit = if (hasUncal) uncalMag else uncalSmooth
        AppLog.add(
            "磁力采样 ▶ 未校准 " + uncalSmooth.toInt() + " μT（瞬时 " + hit.toInt() + "）" +
                "｜200ms 跳变 " + magJumpUt.toInt() + " μT" +
                "｜缓进 " + (if (magBaseSlow > 0f) hit - magBaseSlow else 0f).toInt() + " μT" +
                "（基线 " + magBaseSlow.toInt() + "）" +
                "｜校准 " + smoothMag.toInt() + " μT｜bias " + biasMag.toInt() + " μT" +
                "｜车外态 " + magBase.toInt() + "｜吸附态 " + mountUt.toInt() +
                "｜吸附门槛 " + (if (dirGe) "≥" else "≤") + magDelta.toInt() + "（仅显示）" +
                "｜碰磁铁门槛" + magJump.toInt() + "（界面值优先）" +
                "｜" + (if (isMounted) "已吸附" else "未吸附") + tail
        )
    }

    fun startMag(): String {
        val c = appCtx ?: return "未初始化"
        val sm = c.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return "没有传感器服务"
        if (magListening) return "已在采样"
        val s = magSensor ?: return "本机没有磁力计"
        try {
            /* ⚠ 必须在注册前定好：没有未校准通道时才允许校准值兜底，
             *   否则两路都注册的情况下校准分支会重复记一次突变。 */
            hasUncal = magUncal != null
            uncalSmooth = 0f
            magLogAt = 0L
            isMounted = false
            mountSince = 0L
            /* ★ 3.23.92：跳变窗口必须从零开始 —— 停采期间的旧点混进来会把峰峰值算歪。 */
            jpHead = 0; jpN = 0; magJumpUt = 0f; jumpArmed = true
            magBaseSlow = 0f; lastTriggerMag = 0f
            sm.registerListener(magListener, s, SensorManager.SENSOR_DELAY_UI)
            if (hasUncal) magUncal?.let { sm.registerListener(magListener, it, SensorManager.SENSOR_DELAY_UI) }
            magListening = true
            magPeak = 0f; magFloor = 0f
            return if (hasUncal) "已开始（判据=未校准值）" else "已开始（本机无未校准通道，退回校准值）"
        } catch (t: Throwable) {
            return "启动失败：" + (t.message ?: t.javaClass.simpleName)
        }
    }

    fun stopMag(): String {
        if (!magListening) return "本来就没采"
        try {
            (appCtx?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                ?.unregisterListener(magListener)
        } catch (_: Throwable) { }
        magListening = false
        /* ★ 3.23.59：停了就别再报「已吸附」——那是停之前的旧状态，
           停了还显示会让人以为传感器还在跑。 */
        isMounted = false
        return "已停止"
    }

    /**
     * 采一次「车外态」：手机拿在手里 / 不在支架上时的未校准读数。
     *
     * ⚠ 3.22.20：这个值**不再参与判定**，只用来和「吸附态」对比，算出建议门槛。
     *   上一版拿它当基线做差分，被现场数据证伪（bias 自己会漂，基线一错全错）。
     */
    fun setBaseNow(): String {
        if (uncalSmooth <= 1f) return "还没读到磁力数据"
        magBase = uncalSmooth
        prefs?.edit()?.putFloat(K_MAG_BASE, magBase)?.apply()
        AppLog.add("磁力测试 ▶ 车外态 = ${magBase.toInt()} μT" + suggestTail())
        return "车外态 = ${magBase.toInt()} μT" + suggestTail()
    }

    /** 采一次「吸附态」：手机已经吸在支架上时的未校准读数。 */
    fun captureMount(): String {
        if (uncalSmooth <= 1f) return "还没读到磁力数据"
        mountUt = uncalSmooth
        prefs?.edit()?.putFloat(K_MOUNT_UT, mountUt)?.apply()
        AppLog.add("磁力测试 ▶ 吸附态 = ${mountUt.toInt()} μT" + suggestTail())
        return "吸附态 = ${mountUt.toInt()} μT" + suggestTail()
    }

    /** 两种状态都采到时，给一个落在中间的建议门槛，并写明分离度够不够。 */
    private fun suggestTail(): String {
        if (magBase <= 0f || mountUt <= 0f) return ""
        val lo = minOf(magBase, mountUt)
        val hi = maxOf(magBase, mountUt)
        val mid = ((lo + hi) / 2f).toInt()
        val gap = (hi - lo).toInt()
        val verdict = when {
            gap >= 300 -> "｜分离度 ${gap} μT，够用，建议门槛 $mid"
            gap >= 120 -> "｜分离度 ${gap} μT，偏小，建议门槛 $mid，实测多验几次"
            else -> "｜分离度只有 ${gap} μT —— 太小，磁力判据不可靠，别单独用"
        }
        return verdict
    }

    // ───────────────────────────── ③ 融合 + 出口 ─────────────────────────────

    /**
     * 人在车内吗。
     *
     * ★★★ 3.23.55（用户 2026-11-14「删除磁力判据」）：磁力基线判据早就删了
     *   （车内/车外实测完全重叠，分不开）。
     * ★★★ 3.23.91（用户 2026-11-16）：**只剩信标一个来源**。
     *   [CabinPresence] 的推导已整体退场（[CabinPresence.isInside] 恒 null），
     *   车内/车外只由用户自己贴的信标回答。
     */
    fun inCarNow(): Boolean {
        /* ★★★ 3.23.91（用户 2026-11-16「**新老钥匙的车内外全部取消判定  只用信标做车内外的判定**」）：
           判据只剩信标一条。[CabinPresence] 的推导（READY / 门序 / 步数 / 静置 / 车速）
           已整体退场，[CabinPresence.isInside] 恒 null —— 所以这里不再问它。
           「车内外拦截」开关（[CabinPresence.isInterceptOn]）仍然有效，但现在管的是信标：
             关掉 ⇒ 信标照判照显示，只是不拿它拦动作（磁力手势改按车锁状态解/锁）。
           ⚠ "out" 与"无结论"都返回 false：前者是明确在车外，后者是判不出，都不该拦。 */
        return try {
            CabinPresence.isInterceptOn() && beaconVerdict() == "in"
        } catch (_: Throwable) { false }
    }

    /** 「为什么判在车内」的人话 —— 只给日志 / 诊断用。★ 3.23.91：只剩信标。 */
    fun inCarWhy(): String {
        if (beaconVerdict() != "in") return ""
        if (!CabinPresence.isInterceptOn()) {
            return "信标判在车内，但「车内外拦截」已关闭 → 不拦任何动作"
        }
        val h = bcnHits().firstOrNull { it.first.role == "in" }
        val nm = h?.let { x -> x.first.name.ifBlank { AppLog.maskId(x.first.mac) } } ?: "信标"
        return "信标判在车内（$nm ${h?.second ?: 0} dBm）"
    }

    fun suppressUnlockNow(): Boolean = inCarNow()

    /**
     * ★ 3.23.9：锁车方向 = 车内判定 **或**「临时下车」窗口内（磁力碰一下 / 手动开启）。
     * ★ 3.23.10：车内判定已包含信标 + 磁力自学（见 [inCarNow]）。
     */
    fun suppressLockNow(): Boolean = inCarNow() || tempAwayActive()

    // ───────────────────────────── 临时下车 ─────────────────────────────

    fun tempAwayActive(): Boolean {
        val u = tempUntil
        if (u <= 0L) return false
        if (SystemClock.elapsedRealtime() >= u) {
            tempUntil = 0L
            tempBy = ""
            return false
        }
        return true
    }

    private fun enterTempAway(minutes: Int, by: String) {
        val ms = (minutes.coerceIn(1, 60) * 60_000L).coerceAtMost(TEMP_AWAY_MAX_MS)
        tempUntil = SystemClock.elapsedRealtime() + ms
        tempBy = by
        val now = SystemClock.elapsedRealtime()
        markScopeEvent(8)
        if (now - lastTempLogAt > 3_000L) {
            lastTempLogAt = now
            AppLog.add(
                "临时下车 ▶ 已进入（$minutes 分钟，触发=" +
                    (if (by.startsWith("mag")) "碰磁铁（跳变/缓进 ≥ 门槛）" else "手动") +
                    "）—— 期间只拦自动锁车；每 30 秒核查行驶数据，上车/开走即取消"
            )
        }
    }

    fun setTempAway(minutes: Int, by: String = "manual"): String {
        if (minutes <= 0) {
            tempUntil = 0L
            tempBy = ""
            jumps = 0
            markScopeEvent(16)
            AppLog.add("临时下车 ▶ 已清除（手动）")
            return "已清除"
        }
        enterTempAway(minutes, by)
        return "已进入 $minutes 分钟"
    }

    /**
     * ★★★ 3.22.25（用户 2026-11-12）：「如果用户 从车外进到车内 就取消临时下车 或者是行驶中」。
     *
     * 两个外部原因都走这里：
     *   · 自动解锁真的执行了 —— 人回到车边、门开了，临停的语义已经结束；
     *   · 云端行驶数据说 `speed ≥ 5 km/h` —— 车已经开走，人当然在车上。
     *
     * @return true = 原来确实在临停窗口内、这次真的取消了；false = 本来就没开。
     */
    fun cancelTempAway(by: String): Boolean {
        if (tempUntil <= 0L) return false
        val leftSec = ((tempUntil - SystemClock.elapsedRealtime()) / 1000L).coerceAtLeast(0L)
        tempUntil = 0L
        tempBy = ""
        jumps = 0
        markScopeEvent(16)
        AppLog.add("临时下车 ▶ 已取消（$by，原剩 ${leftSec}s）")
        return true
    }

    // ───────────────────────────── 参数写入 ─────────────────────────────

    private fun sp(): SharedPreferences? = prefs

    fun setEnabled(on: Boolean) {
        enabled = on
        sp()?.edit()?.putBoolean(K_ENABLED, on)?.apply()
        AppLog.add("车内判定 ▶ 总开关 " + (if (on) "已打开" else "已关闭"))
        if (!on) stopScan()
    }

    fun setBeaconOn(on: Boolean) {
        beaconOn = on
        sp()?.edit()?.putBoolean(K_BEACON_ON, on)?.apply()
        reconcileEnabled()
        syncBeaconScan()
    }

    fun setMagOn(on: Boolean) {
        magOn = on
        sp()?.edit()?.putBoolean(K_MAG_ON, on)?.apply()
        /* ★ 3.23.10：开关直接管监听起停 —— 磁力是自动控车的判据，不能靠页面可见性驱动。
           ★ 3.23.23：判据关掉时，如果「磁力解锁/上锁」还开着，采样要留着（它们靠瞬时值）。 */
        runCatching { refreshPulseConfig() }
        reconcileEnabled()
    }

    /**
     * ★ 3.23.10：`enabled` 是所有判据的总闸。3.23.10 删掉了「车内判定」独立页签，
     *   总开关没有单独入口了 ⇒ 改成**由子项推导**：磁力或信标任一开启 ⇒ 总闸开。
     *   两个都关 ⇒ 总闸关（信标扫描停、[inCarNow] 只剩 [CabinPresence] 这一路）。
     */
    private fun reconcileEnabled() {
        val any = magOn || (beaconOn && bcns.isNotEmpty())
        if (enabled != any) {
            enabled = any
            sp()?.edit()?.putBoolean(K_ENABLED, any)?.apply()
            if (!any) stopScan()
        }
    }

    /**
     * ⚠ ★ 3.23.10：**已不再参与判定**。多信标各带自己的 RSSI 门槛，
     *   这里只为吃掉可能存在的旧页面缓存调用（写进去也没人读）。
     */
    fun setBeaconRssi(v: Int) {
        beaconRssi = v.coerceIn(-110, -20)
        sp()?.edit()?.putInt(K_BEACON_RSSI, beaconRssi)?.apply()
    }

    /**
     * ⚠ ★ 3.23.10：**不再开放自定义**（用户原话「不再开放自定义 通过瞬间变化 大于或小于30 判断车内外」）。
     *   3.23.39 起判据改为手动采集两点，阈值更不存在了；这里保留只为吃掉旧页面缓存。
     */
    @Suppress("UNUSED_PARAMETER")
    fun setMagDelta(v: Float) {
        AppLog.add("磁力测试 ▶ 门槛已改为固定 30 μT（自学习判据），本次自定义设置被忽略")
    }

    /** ⚠ ★ 3.23.10：方向（≥/≤）随自学习判据一起废弃，保留只为吃掉旧页面缓存。 */
    @Suppress("UNUSED_PARAMETER")
    fun setMagDir(dir: String) {
        AppLog.add("磁力测试 ▶ 方向选项已废弃（改为与自学习基线比对），本次设置被忽略")
    }

    private fun resetMountState() {
        isMounted = false
        mountSince = 0L
        jumpArmed = true
        mountMuteUntil = 0L
    }

    /**
     * ★★★ 3.23.92：**跳变门槛**，不是电平门槛。
     *   范围收到 100~3000 —— 200 是默认；低于 100 会被"转手机"的噪声骗
     *   （人手转 90° 的极限约 90 μT），高于 3000 连用力磕碰都够不到
     *   （实测磕碰跳变 800~2000）。
     */
    fun setMagJump(v: Float) {
        magJump = v.coerceIn(100f, 3000f)
        sp()?.edit()?.putFloat(K_MAG_JUMP, magJump)?.apply()
        AppLog.add("磁力测试 ▶ 碰磁铁门槛（200ms 内跳变）→ ${magJump.toInt()} μT")
    }

    /** ★ 3.23.9：「碰磁铁 ⇒ 进入临时下车」开关。 */
    fun setMagTempOn(on: Boolean) {
        magTempOn = on
        sp()?.edit()?.putBoolean(K_MAG_TEMP_ON, on)?.apply()
        AppLog.add(
            "磁力测试 ▶ 「碰磁铁开临时下车」→ " + (if (on) "已开启" else "已关闭（碰磁铁不再进入临时下车）")
        )
    }

    fun setMagBase(v: Float) {
        magBase = if (v <= 0f) 0f else v
        sp()?.edit()?.putFloat(K_MAG_BASE, magBase)?.apply()
        jumps = 0
        isMounted = false
        mountSince = 0L
    }

    fun setMountUt(v: Float) {
        mountUt = if (v <= 0f) 0f else v
        sp()?.edit()?.putFloat(K_MOUNT_UT, mountUt)?.apply()
    }

    fun setFusionAnd(on: Boolean) {
        fusionAnd = on
        sp()?.edit()?.putBoolean(K_FUSION_AND, on)?.apply()
    }

    /** 3.22.22 起次数固定为 [JUMPS_NEED_NOW]，这里保留只为吃掉老前端的调用。 */
    @Suppress("UNUSED_PARAMETER")
    fun setJumpsNeed(v: Int) {
        jumpsNeed = JUMPS_NEED_NOW
    }

    fun setTempMinutes(v: Int) {
        tempMinutes = v.coerceIn(1, 60)
        sp()?.edit()?.putInt(K_TEMP_MIN, tempMinutes)?.apply()
    }

    // ───────────────────────────── 状态快照 ─────────────────────────────

    /** 界面 1 秒轮询用。字段少、计算全在内存，不做任何 IO。 */
    fun statusJson(): String {
        /* ★ 3.23.64：整份 try —— 任何一行炸都不能让 incarStatus 回 ok:0（那会让整页停摆）。 */
        try {
        val now = SystemClock.elapsedRealtime()
        val o = JSONObject()
        o.put("ok", 1)
        o.put("enabled", enabled)
        o.put("beaconOn", beaconOn)
        o.put("magOn", magOn)
        o.put("magTempOn", magTempOn)
        /* ★★★ 3.23.62（用户 2026-11-15：「磁力信标开关 有时候能用 有时候无反应」）
           **根因找到了**：这三项从来没进过 statusJson。
           界面 ipPaint() 每秒用
               ipSw('swMagTrigU', st.magTrigUnlock === true)
           回显，而 st.magTrigUnlock 一直是 undefined ⇒ `=== true` 恒为 false
           ⇒ 用户把「磁力解锁 / 磁力上锁」点开，1 秒后又被刷回关闭，看起来就是"点了没反应"；
           连带「触发阈值」那行也永远不显示（它的显隐读的也是这个字段）。
           值存在 CredentialManager（SP 内存 map，读不到盘），这里补上即可。 */
        o.put("magTrigUnlock", runCatching { MediaBtProbe.magTriggerUnlock() }.getOrDefault(false))
        o.put("magTrigLock", runCatching { MediaBtProbe.magTriggerLock() }.getOrDefault(false))
        o.put("magTrigUt", runCatching { MediaBtProbe.magTrigUt() }.getOrDefault(1000))
        o.put("fusionAnd", fusionAnd)
        o.put("jumpsNeed", jumpsNeed)
        o.put("tempMinutes", tempMinutes)
        o.put("beaconMac", beaconMac)
        o.put("beaconName", beaconName)
        o.put("beaconRssi", beaconRssi)
        // ★ 3.23.10：多信标快照（界面直接渲染这个数组，不再用上面三个老字段）
        /* ★★★ 3.23.64（用户 2026-11-15：「只要进入信标标签后 磁力和信标的按钮全部点击失效」）
           **这里就是根因所在的坑口**：statusJson 是整份快照，任何一行抛异常，
           incarStatus 的 catch 就返回 {"ok":0} ⇒ 前端 ipPaint() 整段不执行 ⇒
           磁力/信标所有开关和文字全部停摆（点了只弹 toast，状态不变）。
           信标页是唯一会走 beacons/bcnHits 的地方 —— 所以"一进信标页就全失效"。
           ⇒ 逐个兜底：信标数据坏了也只丢信标那几行，其余字段照常下发。 */
        o.put("beacons", runCatching { org.json.JSONArray(beaconsJson()) }.getOrElse { org.json.JSONArray() })
        o.put("bcnVerdict", runCatching { beaconVerdict() }.getOrDefault(""))
        o.put("beaconNow", runCatching { bcnHits().firstOrNull()?.second ?: 0 }.getOrDefault(0))
        // ★ 3.23.76：磁力没在采的原因码（空 = 正在采）—— 见 [magStopCode]。
        o.put("magStop", runCatching { magStopCode() }.getOrDefault(""))
        // ★ 3.23.38：磁力只剩一条「车内基线」，车外基线已废除

        o.put("beaconHit", runCatching { beaconInCar() }.getOrDefault(false))
        o.put("magBase", magBase.toInt())
        o.put("mountUt", mountUt.toInt())
        o.put("magDelta", magDelta.toInt())
        o.put("magDir", magDir)
        o.put("magJump", magJump.toInt())
        /* ★ 3.23.92：实时跳变量 —— 界面要能直接看到"现在这 200ms 里磁场变了多少"，
           否则用户没法判断自己填的门槛是高了还是低了（之前只有一个电平读数，看不出跳变）。 */
        o.put("magJumpDelta", magJumpUt.toInt())
        /* 建议门槛 = 车外态与吸附态的中点；两边都没采到则为 0。 */
        o.put("suggest", if (magBase > 0f && mountUt > 0f)
            ((magBase + mountUt) / 2f).toInt() else 0)
        o.put("gap", if (magBase > 0f && mountUt > 0f)
            kotlin.math.abs(mountUt - magBase).toInt() else 0)
        /* ★ 3.22.19：判据源是未校准值，界面主行必须显示它；校准值 / bias 只作对照。 */
        o.put("uncalNow", uncalSmooth.toInt())
        o.put("uncalRaw", uncalMag.toInt())
        o.put("uncalX", uncalX.toInt())
        o.put("uncalY", uncalY.toInt())
        o.put("uncalZ", uncalZ.toInt())
        o.put("hasUncal", hasUncal)
        o.put("mounted", isMounted)
        o.put("magNow", smoothMag.toInt())
        o.put("magRaw", rawMag.toInt())
        o.put("magX", rawX.toInt())
        o.put("magY", rawY.toInt())
        o.put("magZ", rawZ.toInt())
        o.put("biasMag", biasMag.toInt())
        o.put("magAge", if (magAt <= 0L) -1 else ((now - magAt) / 1000L))
        o.put("magListening", magListening)
        /* ★ 3.23.59：磁力采样闸门。空串 = 没在采；否则说明"凭什么在采"（蓝牙已认证 / 人在车内）。 */
        o.put("magGate", if (magListening) runCatching { magGateText() }.getOrDefault("") else "")
        o.put("jumps", jumps)
        o.put("inCar", runCatching { inCarNow() }.getOrDefault(false))
        o.put("why", runCatching { inCarWhy() }.getOrDefault(""))
        o.put("supUnlock", runCatching { suppressUnlockNow() }.getOrDefault(false))
        o.put("supLock", runCatching { suppressLockNow() }.getOrDefault(false))
        val tLeft = if (tempUntil > now) ((tempUntil - now) / 1000L) else 0L
        o.put("tempAway", tLeft > 0L)
        o.put("tempLeftSec", tLeft)
        o.put("tempBy", tempBy)
        o.put("scanning", scanning)
        o.put("scanErr", scanErr)
        o.put("scanSec", if (scanning && scanAt > 0L) ((now - scanAt) / 1000L) else 0L)
        /* ★ 3.23.28：常驻信标扫描是否在跑 —— 界面上要能一眼看出判据有没有输入。 */
        o.put("bcnScanOn", bgScanning)

        val arr = JSONArray()
        val list = devs.values
            .filter { now - it.at <= LIST_TTL_MS }
            .sortedByDescending { it.rssi }
            .take(MAX_LIST)
        val picked = bcns.map { it.mac }.toHashSet()
        for (d in list) {
            val e = JSONObject()
            e.put("mac", d.mac)
            e.put("name", d.name)
            e.put("rssi", d.rssi)
            e.put("age", (now - d.at) / 1000L)
            e.put("hits", d.hits)
            e.put("sel", picked.contains(d.mac))
            /* ★★★ 3.23.78：带上"这台被配成干什么用的" + 实际生效门槛。
               列表里要一眼看出"车内抑制 / 车外增强"，别只给一个干巴巴的 MAC。 */
            val cfg = bcns.firstOrNull { it.mac == d.mac }
            e.put("role", cfg?.role ?: "")
            e.put("mode", cfg?.mode ?: "")
            e.put("th", cfg?.let { thresholdOf(it) } ?: 0)
            arr.put(e)
        }
        o.put("list", arr)
        /* ★★★ 3.23.78：车外增强信标的实时读数，同一次快照里给前端做"第二通道"。 */
        o.put("bcnOut", bcnOutRssi())
        return o.toString()
    } catch (t: Throwable) {
        /* ★ 3.23.64：整份快照的兜底。以前这里直接抛给 incarStatus，
           上层 catch 会把 ok 写成 0，前端于是**整页停摆**（连开关回显都不跑）。
           现在降级成"只报最要紧的几项"，界面至少还能点、还会跟着状态走。 */
        return try {
            JSONObject()
                .put("ok", 1)
                .put("degraded", t.message ?: t.javaClass.simpleName)
                .put("beaconOn", beaconOn)
                .put("magOn", magOn)
                .put("magTempOn", magTempOn)
                .put("magTrigUnlock", runCatching { MediaBtProbe.magTriggerUnlock() }.getOrDefault(false))
                .put("magTrigLock", runCatching { MediaBtProbe.magTriggerLock() }.getOrDefault(false))
                .put("magTrigUt", runCatching { MediaBtProbe.magTrigUt() }.getOrDefault(1000))
                .put("beacons", org.json.JSONArray())
                .put("list", org.json.JSONArray())
                .toString()
        } catch (_: Throwable) {
            "{\"ok\":1,\"degraded\":\"status\",\"beacons\":[],\"list\":[]}"
        }
    }
    }
}
