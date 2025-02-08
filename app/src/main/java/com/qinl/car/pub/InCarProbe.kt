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
 *   · 磁力突变累计 N 次 ⇒ 进「临时下车」X 分钟，期间**只拦锁车**（[tempAwayActive]）；
 *     窗口内**再碰一次磁铁 ⇒ 退出**（★ 3.24.80，见 [countChange]）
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
    /** ★ 3.24.19：临时下车是否发通知栏提醒（默认开）。 */
    private const val K_TEMP_NOTIFY = "temp_notify"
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
     * ★★★ 3.24.85（用户 2026-11-21「选了信标之后不点开始扫描，信标不参与」）：
     *   **车外增强信标（boost）单独用 8 秒新鲜期。**
     *
     * diag-20261121-225715 实证：后台扫描 60 秒只命中 3~15 帧（≈ 4~20 秒一帧，
     * 部分信标把广播间隔设得很长，或者被 vivo 的扫描配额稀释）。
     * 用 3 秒新鲜期 ⇒ `bcnOutBest()` 大部分时间是 null ⇒ 心跳打「增强信标读数 无」
     * ⇒ 融合取不到信标那一项 ⇒ 看起来就是「配了等于没配」。
     *
     * 为什么敢放宽到 8 秒：boost 只服务「解锁」方向，判据是趋势不是瞬时值，
     * 8 秒前的 -45 和现在的 -45 在物理上是同一个位置（人不可能 8 秒走 10 米再回来）。
     * ⚠ 车内抑制那条（[bcnHits]）仍然吃 3 秒 —— 那条要快，慢了会误判人在车里。
     */
    private const val BCN_OUT_FRESH_MS = 8_000L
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
     * ★★★ 3.25.01（用户 2026-11-22「把这个定位改回原来的。这种用户接受不了的」）：
     *   「信标算不算在附近」的宽限期 —— 30 分钟内真收到过这台信标，才允许判「帧率衰减」。
     *
     * 为什么必须有这道闸：衰减看门狗一旦在没有信标的时候也跑，就会变成
     * **每分钟一次 startScan**。3.24.97 拆掉 neverForLocation 后，每次 startScan
     * 都会在 MIUI「权限使用记录」里留一条「位置 | 允许」——
     * 用户截图 13:46~13:56 每 1~2 分钟一条，就是这条链路打出来的。
     *
     * 30 分钟是「人车还在一起」的宽松上限：停车办点事、上楼拿东西都还在窗口内，
     * 真掉帧照样自愈；人车分离超过半小时 ⇒ 本来就不该有信标帧，一条都不多打。
     */
    private const val BCN_NEAR_MS = 30 * 60_000L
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
     * ★★★ 3.24.39：磁力**动作**的在场前提窗口（见 [countChange]）。
     * 120 秒 = 蓝牙断开/重建的宽限窗（比磁力采样开闸的 90s 略宽）：
     * 人在车边操作时，链路刚被车机踢掉也算"在场"；超过两分钟毫无信号就是真的不在。
     */
    private const val MAG_PRESENCE_MS = 120_000L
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
        /**
         * ★★★ 3.24.13：车机「真身」。非空 = 这台是**车自己的发射器**（地址会轮换），
         * 查询信号时按真身匹配当前所有活地址，不再绑死那一个会变的 MAC。
         * 空 = 普通信标（ESP32 等，MAC 固定），行为与旧版完全一致。
         */
        val identity: String = "",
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
    /**
     * ★★★ 3.24.58（用户 2026-11-20「磁力要改啊，现在自定义一直不生效」）：
     * **磁力阈值统一成一个数。**
     *
     * 现场：界面「磁力测试·碰磁铁门槛」输 1500、3000 都照样触发，示波器 magJumpUt 才 900 多。
     * 根因是两个键、两条判定路径：
     *   · 界面「磁力触发阈值」`inMagTrigUt` → `MagGesture.magTrigUt()` → `car_bt_mag_trig_ut_delta`
     *   · 界面「碰磁铁门槛」`ipJumpPeakIn`  → 本字段 `mag_jump`
     * 而 [magPulseTrigger] 与临时下车判定都读 `magTrigUt()`，且 `magTrigUt()` 的
     * `coerceIn(100,3000)` 让它**恒 > 0** ⇒ `if (u > 0f) u else magJump` 的 else 分支
     * 永远走不到 ⇒ `mag_jump` 成了「能存、能读、能显示，但不参与任何判定」的死字段。
     *
     * 现在：本属性**直接转发** `MagGesture.magTrigUt()`，不再有自己的存储。
     * 两个输入框读写同一个 key，改哪个都生效，回显也永远一致。
     */
    val magJump: Float
        get() = try { com.qinl.car.pub.MagGesture.magTrigUt().toFloat() } catch (_: Throwable) { 200f }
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
        /** ★★★ 3.24.13：车机「真身」（厂商数据里那 4 字节身份，见 BydBleSignClient.mfrIdentityMac）。
         *  广播地址是 RPA、会轮换；真身不变。同一台车的 5 个发射器**真身相同、地址各异**。 */
        @Volatile var identity: String = ""

        /* ★★★ 3.24.62（用户 2026-11-20「这种信标为什么识别不到」· CC2540 MINI USB beacon）：
           iBeacon 解析结果。标准 iBeacon 广播里**没有 deviceName**，旧版列表只能显示
           「（无名称）+ MAC + RSSI」，一堆设备混在一起（耳机/手环/别人的车），
           用户根本认不出哪台是自己刚插上的那台 —— 看上去就是「扫不到」。 */
        @Volatile var ibUuid: String = ""
        @Volatile var ibMajor: Int = -1
        @Volatile var ibMinor: Int = -1
        /** iBeacon 的 TxPower 字节（1 米处标定值，有符号，一般 -59~-65）。0 = 没读到。 */
        @Volatile var ibTx: Int = 0
        /** 这包广播带的厂商 ID 列表（如 "004C"），诊断用 —— 帮用户判断广播类型。 */
        @Volatile var mfrIds: String = ""
    }

    private val devs = ConcurrentHashMap<String, Dev>()

    /* ══════════════════════════════════════════════════════════════════
     * ★★★ 3.24.83（用户 2026-11-21，原话：「你非要说信标不支持蓝牙名称，你是不是有病？
     *   用户都设置好了，为什么他手机蓝牙都能发现我们扫描不到？」）
     *
     *   **上一版的结论是错的，这里改正并给出三条取名字的路：**
     *
     *   ❌ 旧说法：「标准 iBeacon 广播里没有 deviceName」——这句话只在"广播包塞满"时成立，
     *      被我们写成了"永远拿不到名字"，于是连**本来带了名字的包**也一起放弃了。
     *
     *   ✅ 事实：名字（Local Name）可以出现在三个地方，任何一处有都该显示：
     *      ① 广播包 AD type **0x09**（完整名）/ **0x08**（短名）；
     *      ② 扫描响应 SCAN_RSP 里同上（主动扫描才收得到）——Android 常把它并进 ScanRecord，
     *         但**部分 ROM（ColorOS/EMUI）在包里明明有名却返回 null**；
     *      ③ 设备连上后的 GATT **0x2A00**（Device Name）—— 就是配置 App 里"名字"那栏改的东西。
     *         iBeacon 模式下广播 31 字节被厂商数据占满，名字**只可能**在这里。
     *
     *   ⇒ 三路都走：自己解 ①②（不信任系统 API 的返回值），③ 由用户点「读名字」连上去读，
     *     读到的名字**落盘**，以后就算广播里不带也不会再显示成「（无名称）」。
     * ══════════════════════════════════════════════════════════════════ */

    /** GATT 读到的名字缓存（MAC 大写 → 名字）。落盘，跨进程/重启都保留。 */
    private val gattNames = ConcurrentHashMap<String, String>()

    /* ★★★ 3.24.86（用户 2026-11-21「信标波动太大」，原话：
       「没有做过滤 信标信号获取后 先不要画出来。取2秒的平均值。然后再画出来。」）

       现场（PLATE_0001 diag-20261121-232341）信标逐秒读数：
         -40 -32 -33 -39 -37 -50 -39 -49 -38 -52 -37 -37 -31 -32 -37 -32 -39 -37 -49 -27
       峰峰 **25dB**，而同一时刻车机直连只有 -49~-52（3dB）。
       这些原始值直接进融合就变成「一会儿贴脸、一会儿走远」，橙线也在抖。

       做法：**每台配置信标各自维护一个 2 秒滑动窗，窗口内算术平均**。
       为什么是算术（dBm 域）不是功率域：功率域平均会被最强的单帧主导
       （-27 和 -52 平均出来还是 -28），曲线照样贴着脸，判断「走远」也不灵；
       dBm 域平均才是肉眼看到的"中线"，-27/-52 会老老实实落在 -39。

       ⚠ 窗口跟着真实广播帧走（[noteBcnFrame] 在 ingest 里推），不是 200ms 主循环。
         帧稀疏（4~20 秒一帧）时窗口里就 1 帧，均值退化成原始值 —— 不会凭空编数据。 */
    private const val BCN_AVG_SPAN_MS = 2_000L

    private class BcnAvg {
        private val ts = ArrayList<Long>(16)
        private val vs = ArrayList<Int>(16)

        @Synchronized
        fun push(now: Long, dbm: Int) {
            ts.add(now); vs.add(dbm)
            var i = 0
            while (i < ts.size && now - ts[i] > BCN_AVG_SPAN_MS) i++
            if (i > 0) { ts.subList(0, i).clear(); vs.subList(0, i).clear() }
            /* 硬上限：广播爆发（固件重连后补发）时不无限增长。 */
            if (ts.size > 64) { val d = ts.size - 64; ts.subList(0, d).clear(); vs.subList(0, d).clear() }
        }

        /** 2 秒窗均值；窗口里最后一帧超过 [BCN_OUT_FRESH_MS] 就返回 null（和原始读数同口径）。 */
        @Synchronized
        fun avg(now: Long): Int? {
            if (vs.isEmpty()) return null
            if (now - ts[ts.size - 1] > BCN_OUT_FRESH_MS) return null
            var s = 0L
            for (v in vs) s += v
            return Math.round(s.toDouble() / vs.size).toInt()
        }

        @Synchronized
        fun frames(): Int = vs.size
    }

    private val bcnAvgWins = ConcurrentHashMap<String, BcnAvg>()

    /** 收到一帧配置信标的广播 → 推进它的 2 秒平均窗。 */
    private fun noteBcnFrame(mac: String, now: Long, dbm: Int) {
        try {
            bcnAvgWins.getOrPut(mac.uppercase()) { BcnAvg() }.push(now, dbm)
        } catch (_: Throwable) { }
    }

    /** 某台信标当前的 2 秒均值；没有窗口就返回 null（调用方退回原始读数）。 */
    private fun bcnAvgOf(mac: String, now: Long): Int? =
        try { bcnAvgWins[mac.uppercase()]?.avg(now) } catch (_: Throwable) { null }

    /** 诊断用：这台信标的平均窗里有几帧（0 = 还没推过）。 */
    fun bcnAvgFrames(mac: String): Int =
        try { bcnAvgWins[mac.uppercase()]?.frames() ?: 0 } catch (_: Throwable) { 0 }

    private const val K_GATT_NAMES = "bcn_gatt_names"

    private fun loadGattNames() {
        val p = prefs ?: return
        val raw = p.getString(K_GATT_NAMES, "") ?: ""
        if (raw.isBlank()) return
        try {
            val o = org.json.JSONObject(raw)
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = o.optString(k, "")
                if (k.isNotBlank() && v.isNotBlank()) gattNames[k.uppercase()] = v
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveGattName(mac: String, name: String) {
        gattNames[mac.uppercase()] = name
        try {
            val o = org.json.JSONObject()
            for ((k, v) in gattNames) o.put(k, v)
            prefs?.edit()?.putString(K_GATT_NAMES, o.toString())?.apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 自己从广播原始字节里取名字。
     *
     * 为什么不用 `ScanRecord.getDeviceName()`：它只覆盖 0x09（完整名），
     * 而且 ColorOS / EMUI 上实测会返回 null（包里明明有）—— 这正是"手机蓝牙能看到名字、
     * 我们列表却是（无名称）"的直接原因。这里按 AD 结构逐条扫，0x08/0x09 都认。
     */
    private fun adName(rec: android.bluetooth.le.ScanRecord?): String {
        val b = try { rec?.bytes } catch (_: Throwable) { null } ?: return ""
        var i = 0
        while (i < b.size) {
            val len = b[i].toInt() and 0xFF
            if (len == 0) break
            if (i + 1 >= b.size) break
            val type = b[i + 1].toInt() and 0xFF
            if (type == 0x08 || type == 0x09) {
                val end = minOf(i + 1 + len, b.size)
                if (end > i + 2) {
                    val s = try {
                        String(b, i + 2, end - i - 2, Charsets.UTF_8).trim()
                    } catch (_: Throwable) {
                        ""
                    }
                    /* 去掉不可见控制字符 —— 有些固件名字尾巴带 \u0000。 */
                    val clean = s.filter { it.code in 32..126 || it.code > 127 }
                    if (clean.isNotBlank()) return clean
                }
            }
            i += len + 1
        }
        return ""
    }

    /** 这台设备现在该显示什么名字：广播名 > GATT 读到的 > 系统缓存 > 空。 */
    private fun bestName(mac: String, rec: android.bluetooth.le.ScanRecord?, dev: android.bluetooth.BluetoothDevice?): String {
        val fromAd = adName(rec)
        if (fromAd.isNotEmpty()) return fromAd
        val fromGatt = gattNames[mac.uppercase()] ?: ""
        if (fromGatt.isNotEmpty()) return fromGatt
        val fromSys = try { dev?.name ?: "" } catch (_: Throwable) { "" }
        if (fromSys.isNotBlank()) return fromSys
        val fromRec = try { rec?.deviceName ?: "" } catch (_: Throwable) { "" }
        return if (fromRec.isNotBlank()) fromRec else ""
    }

    /**
     * ★ 3.24.83：连上去读 GATT 0x2A00（Device Name）—— 也就是配置 App 里"名字"那一栏。
     *
     * 为什么要连：iBeacon 模式下广播包 31 字节全给厂商数据，名字**不在空中**，
     *   只存在芯片的 GAP 服务里。配置 App 能改、能显示，正是因为它连上去了。
     *   （这也是为什么"手机蓝牙设置里能看到名字"：系统替它连了一次。）
     *
     * ⚠ 只在用户点「读名字」时执行（[readName]），不自动扫一台连一台 ——
     *   用户可能正用配置 App 连着这台，抢连接会把他踢掉。
     */
    fun readName(mac: String, by: String = "手动") {
        val ctx = appCtx ?: return
        val addr = try { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(mac) } catch (_: Throwable) { false }
        if (!addr) {
            AppLog.add("信标测试 ▶ 读名字失败：MAC 格式不对（$mac）")
            return
        }
        val adapter = adapter() ?: return
        val dev = try { adapter.getRemoteDevice(mac) } catch (_: Throwable) { null } ?: return
        AppLog.add("信标测试 ▶ 开始读名字 $mac（$by）")
        Thread {
            var gatt: android.bluetooth.BluetoothGatt? = null
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            fun finish(ret: String, why: String) {
                if (!done.compareAndSet(false, true)) return
                try { gatt?.disconnect(); gatt?.close() } catch (_: Throwable) {}
                if (ret.isNotEmpty()) {
                    saveGattName(mac, ret)
                    /* 顺手把列表里那台的名字补上 —— 不等下一轮扫描，界面当场变。 */
                    try { devs[mac.uppercase()]?.name = ret } catch (_: Throwable) {}
                    AppLog.add("信标测试 ▶ 读到名字「$ret」（$mac）")
                } else {
                    AppLog.add("信标测试 ▶ 读名字失败（$mac）：$why")
                }
            }
            try {
                gatt = if (android.os.Build.VERSION.SDK_INT >= 23)
                    dev.connectGatt(ctx, false, object : android.bluetooth.BluetoothGattCallback() {
                        override fun onConnectionStateChange(g: android.bluetooth.BluetoothGatt?, status: Int, newState: Int) {
                            if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
                                try { g?.discoverServices() } catch (_: Throwable) { finish("", "服务发现失败") }
                            } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                                finish("", "已断开（status=$status）")
                            }
                        }

                        override fun onServicesDiscovered(g: android.bluetooth.BluetoothGatt?, status: Int) {
                            if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) { finish("", "服务发现 status=$status"); return }
                            val ch = try {
                                g?.getService(java.util.UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"))
                                    ?.getCharacteristic(java.util.UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb"))
                            } catch (_: Throwable) { null }
                            if (ch == null) { finish("", "这台设备没有 0x2A00 名字特征"); return }
                            try {
                                if (g == null || !g.readCharacteristic(ch)) finish("", "读请求被拒")
                            } catch (_: Throwable) { finish("", "读请求异常") }
                        }

                        override fun onCharacteristicRead(
                            g: android.bluetooth.BluetoothGatt?,
                            ch: android.bluetooth.BluetoothGattCharacteristic?,
                            status: Int
                        ) {
                            if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) { finish("", "读回 status=$status"); return }
                            val s = try {
                                ch?.getStringValue(0) ?: ch?.value?.toString(Charsets.UTF_8) ?: ""
                            } catch (_: Throwable) { "" }
                            finish(s.trim(), "名字为空")
                        }
                    }, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
                else
                    dev.connectGatt(ctx, false, object : android.bluetooth.BluetoothGattCallback() {
                        override fun onConnectionStateChange(g: android.bluetooth.BluetoothGatt?, status: Int, newState: Int) {
                            if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
                                try { g?.discoverServices() } catch (_: Throwable) { finish("", "服务发现失败") }
                            } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                                finish("", "已断开（status=$status）")
                            }
                        }

                        override fun onServicesDiscovered(g: android.bluetooth.BluetoothGatt?, status: Int) {
                            val ch = try {
                                g?.getService(java.util.UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"))
                                    ?.getCharacteristic(java.util.UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb"))
                            } catch (_: Throwable) { null }
                            if (ch == null) { finish("", "这台设备没有 0x2A00 名字特征"); return }
                            try { if (g == null || !g.readCharacteristic(ch)) finish("", "读请求被拒") } catch (_: Throwable) { finish("", "读请求异常") }
                        }

                        override fun onCharacteristicRead(
                            g: android.bluetooth.BluetoothGatt?,
                            ch: android.bluetooth.BluetoothGattCharacteristic?,
                            status: Int
                        ) {
                            if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) { finish("", "读回 status=$status"); return }
                            val s = try { ch?.value?.toString(Charsets.UTF_8) ?: "" } catch (_: Throwable) { "" }
                            finish(s.trim(), "名字为空")
                        }
                    })
                /* 硬超时：8 秒还没结果就收摊，别把连接挂在那儿。 */
                Thread {
                    try { Thread.sleep(8000L) } catch (_: InterruptedException) {}
                    finish("", "超时（8 秒）")
                }.apply { isDaemon = true }.start()
            } catch (t: Throwable) {
                finish("", t.message ?: t.javaClass.simpleName)
            }
        }.apply { isDaemon = true }.start()
    }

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
    /* ★ 3.24.32：上一次触发走的是哪条通道（true = 缓进）。
       diag-20261118-171724（vivo 磁吸支架）实锤：手机放支架上，缓进恒 205~229 μT
       ≥ 门槛 200，而 200ms 跳变恒 ≈0（贴着不动没有跳变）——旧的重新武装「或」条件里
       `magJumpUt < 55%` 每帧恒真，**跳变通道的回落替缓进通道完成了重新武装**，
       于是每 1.5 秒连发一次「缓进 ≥ 门槛」→ 临时下车倒计时一直被重置。
       修：触发时记下通道，跳变触发走跳变回落、缓进触发走缓进回落，互不代劳。 */
    @Volatile private var jumpArmedByRise = false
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
    /** ★ 3.24.19：临时下车是否发通知栏提醒（设置页开关，落 SP）。 */
    @Volatile var tempNotifyOn = true
        private set

    /** 是否真的"吸附住"了（连续超门槛 ≥ [MOUNT_HOLD_MS]）。 */
    @Volatile private var isMounted = false
    /** 本次进入超门槛区间的起点。 */
    @Volatile private var mountSince = 0L
    /* ★ 3.23.92：`jumpSince` 已删除 —— 碰磁铁不再是"持续 300ms 越门槛"，
       改成跳变量的边沿触发（见 tickJump 和 [jumpArmed]）。 */
    /** ★ 3.22.29：碰磁铁之后的吸附静默截止（elapsedRealtime）。 */
    private var mountMuteUntil = 0L
    private var lastJumpAt = 0L
    /** ★ 3.24.39：磁力「无在场证据 → 跳过动作」日志的限频（30s 一条）。 */
    private var magNoLinkLogAt = 0L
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
        tempNotifyOn = p.getBoolean(K_TEMP_NOTIFY, true)
        bcns = parseBcns(p.getString(K_BEACONS, "") ?: "")
        /* ★ 3.24.83：把 GATT 读到的名字读回内存（列表里直接显示，不依赖广播带名）。 */
        runCatching { loadGattNames() }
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
        /* ★★★ 3.24.59（用户 2026-11-20「磁力要改啊，现在自定义一直不生效」）：
           **一次性迁移** —— 老版本「碰磁铁门槛」存在 K_MAG_JUMP，但那个键从来没被判定读过
           （见 [magJump] 改转发的注释）。现在统一到 MagGesture.magTrigUt()，
           把用户真正设过的值搬过去，搬完清零，只迁一次。

           只在目标键还是默认 200 时搬 —— 用户若已在新框里设过值，不能被旧键覆盖。 */
        try {
            val legacyJump = p.getFloat(K_MAG_JUMP, 0f)
            if (legacyJump >= 100f) {
                if (com.qinl.car.pub.MagGesture.magTrigUt() == 200) {
                    com.qinl.car.pub.MagGesture.setMagTrigUt(legacyJump.toInt())
                    AppLog.add("磁力测试 ▶ 门槛迁移：${legacyJump.toInt()} μT（旧键 mag_jump → 统一门槛）")
                }
                p.edit().putFloat(K_MAG_JUMP, 0f).apply()
            }
        } catch (_: Throwable) {}

        // ⚠ 必须在 schema 迁移**之后**读 —— 迁移会把 K_MAG_ON 重置为 false。
        magOn = p.getBoolean(K_MAG_ON, false)
        magBase = p.getFloat(K_MAG_BASE, 0f)
        mountUt = p.getFloat(K_MOUNT_UT, 0f)
        magDelta = p.getFloat(K_MAG_DELTA, 800f).coerceIn(1f, 5000f)
        magDir = normDir(p.getString(K_MAG_DIR, "ge"))
        // ★ 3.24.58：magJump 不再有自己的存储（转发 MagGesture.magTrigUt）。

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

    /* ★★★ 3.24.62：手动扫描收到的**总帧数** —— 「扫描没跑起来」和「跑起来了但设备没在发」
       在旧版界面上长得一模一样（都是空列表），唯一能把两者分开的就是这个数。 */
    @Volatile private var scanFrames = 0
    @Volatile private var scanRetried = false

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            scanFrames += 1
            ingest(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            scanFrames += results.size
            results.forEach { ingest(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            scanErr = scanErrText(errorCode)
            /* ★★★ 3.24.62：**ALREADY_STARTED 不是真失败** —— 上一份注册还活着，
               帧照收。旧代码直接 scanning=false，界面按钮弹回「开始扫描」、
               scanErr 又不显示 ⇒ 用户看到的就是「点了没反应 / 扫不到」。
               这里重试一次：先 stop 再 start，把僵尸注册收干净。 */
            if (errorCode == ScanCallback.SCAN_FAILED_ALREADY_STARTED) {
                if (!scanRetried) {
                    scanRetried = true
                    AppLog.add("信标测试 ▶ 重复注册（code=1）→ 收尾后重试一次")
                    /* 走独立方法而不是在这里直接写 lambda —— `scanCb` 本身还在初始化，
                       在自己的初始化表达式里引用自己会被 Kotlin 判成循环初始化。 */
                    try {
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed({ retryManualScan() }, 250L)
                    } catch (_: Throwable) {}
                }
                return
            }
            scanning = false
            AppLog.add("信标测试 ▶ 扫描失败：$scanErr（code=$errorCode）")
        }
    }

    /**
     * ★★★ 3.24.62：手动扫描「重复注册」的收尾重试。
     * 先 stop 掉可能残留的注册，再重新 start —— 只在 [scanCb.onScanFailed] 收到
     * ALREADY_STARTED 时调用一次（[scanRetried] 保证不循环）。
     */
    @SuppressLint("MissingPermission")
    private fun retryManualScan() {
        try {
            val sc = adapter()?.bluetoothLeScanner ?: return
            try { sc.stopScan(scanCb) } catch (_: Throwable) {}
            val st = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build()
            sc.startScan(null, st, scanCb)
            scanning = true
            scanErr = ""
            AppLog.add("信标测试 ▶ 重试成功，扫描继续")
        } catch (t: Throwable) {
            scanErr = t.message ?: t.javaClass.simpleName
            scanning = false
            AppLog.add("信标测试 ▶ 重试失败：$scanErr")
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
            /* ★★★ 3.24.83：三路取名字（自解广播 0x08/0x09 → GATT 读到的 → 系统缓存）。 */
            val n = bestName(mac, r.scanRecord, d)
            if (n.isNotBlank()) e.name = n
        } catch (_: Throwable) { }
        if (Build.VERSION.SDK_INT >= 26) {
            try { e.tx = r.txPower } catch (_: Throwable) { }
        }
        /* ★ 3.24.62：iBeacon 解析（UUID / Major / Minor / TxPower）—— 只读、无副作用。 */
        try { parseIBeacon(r, e) } catch (_: Throwable) { }
        /* ★★★ 3.24.13（用户 2026-11-17「BLE5 信号 -30/-40 但 MAC 会变，信标下次就用不了」）：
           把车机的「真身」一起存下来。车机 5 个发射器真身相同、RPA 地址各异且轮换，
           只有真身能跨轮换认出同一台。普通信标（非 BYD 服务）这里恒为空串，行为不变。 */
        val advIdentity = try {
            com.qinl.car.pub.bluetooth.BydBleSignClient.mfrIdentityMac(r.scanRecord)
        } catch (_: Throwable) { "" }
        /* ★ 3.24.86：配置信标的每一帧广播都推进 2 秒平均窗（用户「取2秒的平均值然后再画出来」）。
           只推配置过的设备 —— devs 里可能有 200 台别人的设备，没必要都开窗。 */
        if (isConfiguredBcn(mac.uppercase(), advIdentity)) noteBcnFrame(mac, now, r.rssi)
        if (advIdentity.isNotEmpty()) {
            e.identity = advIdentity
            /* ★★★ 3.24.13：懒迁移 —— 老版本存下来的信标条目只有 MAC、没有真身。
               第一次再扫到它时把真身补上并落盘，用户不用重新绑一次。
               这里**不走 saveBcns**（那会触发扫描重配，而此时正在扫描回调里）。 */
            val stale = bcns.any { it.identity.isEmpty() && it.mac.equals(mac, ignoreCase = true) }
            if (stale) {
                val fixed = bcns.map {
                    if (it.identity.isEmpty() && it.mac.equals(mac, ignoreCase = true)) it.copy(identity = advIdentity) else it
                }
                bcns = fixed
                prefs?.edit()?.putString(K_BEACONS, bcnsJson(fixed))?.apply()
                AppLog.add("信标测试 ▶ ${AppLog.maskId(mac)} 已补记真身（之后地址轮换也能跟上）")
            }
        }
        // 表太大就清掉过期项，避免长期开着无限增长
        if (devs.size > 200) {
            val it = devs.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value.at > LIST_TTL_MS * 3) it.remove()
            }
        }
    }

    /**
     * ★★★ 3.24.62（用户 2026-11-20「这种信标为什么识别不到」· CC2540 MINI USB beacon）：
     *   **iBeacon 解析** —— 把广播里的 UUID / Major / Minor / TxPower 取出来。
     *
     * 为什么必须做：CC2540 这类信标（瑞迪莱 MINI USB beacon，规格书 7 页）出厂就是标准
     * iBeacon，**广播里根本没有 deviceName**（31 字节全被厂商数据占满）。
     * 旧版列表只显示「（无名称）+ MAC + RSSI」，一堆设备混在一起 —— 用户认不出来。
     *
     * 标准 iBeacon 广播：
     *   02 01 06                 Flags
     *   1A FF 4C 00 02 15        Apple 厂商 ID + iBeacon 类型 + 剩余长度
     *   <UUID 16B> <Major 2B> <Minor 2B> <TxPower 1B>
     * ⇒ 厂商数据 = 02 15 + 16 + 2 + 2 + 1 = 23 字节，整个广播 30 字节。
     *
     * ⚠ 不只看 0x004C：部分 OEM 固件会把同样的 23 字节塞进别的厂商 ID 下，
     *   所以先查 Apple，再兜底遍历所有厂商数据找「02 15 开头且 ≥23 字节」的那块。
     *   ⚠ 只读，不改任何判据 —— 信标判不判得出车内外，跟这个函数无关。
     */
    private fun parseIBeacon(r: ScanResult, e: Dev) {
        val rec = r.scanRecord ?: return
        val all = try { rec.manufacturerSpecificData } catch (_: Throwable) { null } ?: return

        /* 厂商 ID 列表：和 iBeacon 无关也要记，诊断里能看出"这包到底是什么类型"。 */
        try {
            val sb = StringBuilder()
            for (i in 0 until all.size()) {
                if (sb.isNotEmpty()) sb.append(',')
                sb.append("%04X".format(all.keyAt(i)))
                if (sb.length > 40) break
            }
            if (sb.isNotEmpty()) e.mfrIds = sb.toString()
        } catch (_: Throwable) { }

        var hit: ByteArray? = null
        try {
            val apple = all.get(0x004C)
            if (apple != null && isIBeaconPayload(apple)) hit = apple
        } catch (_: Throwable) { }
        if (hit == null) {
            for (i in 0 until all.size()) {
                val d = try { all.valueAt(i) } catch (_: Throwable) { null } ?: continue
                if (isIBeaconPayload(d)) { hit = d; break }
            }
        }
        val d = hit ?: return
        /* d[0..1] = 02 15；d[2..17] = UUID；d[18..19] = Major；d[20..21] = Minor；d[22] = TxPower */
        val uuid = StringBuilder(32)
        for (i in 2..17) uuid.append("%02X".format(d[i].toInt() and 0xFF))
        e.ibUuid = uuid.toString()
        e.ibMajor = ((d[18].toInt() and 0xFF) shl 8) or (d[19].toInt() and 0xFF)
        e.ibMinor = ((d[20].toInt() and 0xFF) shl 8) or (d[21].toInt() and 0xFF)
        e.ibTx = d[22].toInt()      // 有符号，未广播时是 0
    }

    private fun isIBeaconPayload(d: ByteArray): Boolean =
        d.size >= 23 && d[0] == 0x02.toByte() && d[1] == 0x15.toByte()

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

    /* ★★★ 3.24.41（diag 信标断联-20261119-084028）：
       注册失败退避 + 「注册过」标志。
       现场：08:34:32~08:40:27 六分钟里「已启动」720 次 /「注册失败 code=1」721 次
       —— 500ms 一轮、一轮两次。失败码 1 = ALREADY_STARTED，语义是**同一个 callback
       的上一份注册还活着**（帧一直在收，心跳里 691 帧命中就是它），但旧代码把它当
       "没在扫"，下一轮又去注册 ⇒ 死循环：
         · 白烧 startScan 配额与射频，OPPO/ColorOS 上还可能与主扫描互抢；
         · `bgScanning` 在 true/false 之间抖，60s 心跳与 90s 看门狗读到的都是随机态；
         · `stopBgScan()` 里 `if (!bgScanning) return` ⇒ 断联 60s 该停扫时停不掉，
           那份活着的注册会一直扫到进程结束（耗电）。
       现在：ALREADY_STARTED 视为"已在扫"（保持 true），其它错误码指数退避，
       并用 bgEverStarted 让 stopScan 总能收掉僵尸注册。 */
    @Volatile private var bgRetryAt = 0L
    @Volatile private var bgFailStreak = 0
    @Volatile private var bgFailLogAt = 0L
    @Volatile private var bgEverStarted = false

    /* ★★★ 3.24.88（用户 2026-11-21「信标扫描为什么在 5 分钟后自动会停止？这绝对不是系统的原因」）：
       排查结论 —— **5 分钟这个数字只有一处能产生，就是我们自己的退避封顶**：
         `onScanFailed` → `bgFailStreak >= 4` → `bgRetryAt = now + 300_000L`，
       而 `startBgScan()` 第一行 `if (now < bgRetryAt) return` **静默返回、一个字都不写**。
       于是界面「判据扫描」变成"未运行"、日志里只有一条 `code=6`，之后整 5 分钟人间蒸发。
       用户看到的正是"好好的用着，5 分钟后自己停了"。

       三道修正（本版）：
         1. 退避阶梯 15s / 60s / 300s → 5s / 15s / 30s / 60s 封顶。信标扫描是解锁的
            唯一早期证据，5 分钟空窗不可接受；系统 SCAN_FAILED_SCANNING_TOO_FREQUENTLY
            本身也只要求冷却 30 秒。
         2. 退避期间的静默 return 改成**限频写日志**（15 秒一条），"为什么没扫"永远可见。
         3. 配置了增强信标 + 自动解锁（[keepByBoost]）时，**退避不生效** —— 人就在车边，
            扫描必须活着，哪怕系统刚拒过一次。 */
    @Volatile private var bgRetryLogAt = 0L
    @Volatile private var bgFailCode = 0
    /** ★★★ 3.24.88：上一次真去 startScan 的时刻 —— 强制重试时用它做 3 秒防抖。 */
    @Volatile private var bgLastStartAt = 0L

    /**
     * ★★★ 3.24.88：帧率衰减（60s < 10 帧）重建的独立计数。
     *
     * 3.24.87 让它和「90 秒零回调」共用 [bgZeroRounds]，后果是**两套看门狗互相把对方
     * 的额度烧掉**：帧率衰减 3 次之后，零回调那套一进来就判 `> 3` 直接永久停扫。
     * 两个计数分开、各自有独立上限，才不会合谋造出新的自锁。
     */
    @Volatile private var bgDecayRounds = 0
    /** ★★★ 3.24.88：帧率衰减降到「每 4 分钟一次」之后，上一次重建的时刻。 */
    @Volatile private var bgLastDecayRebuildAt = 0L
    /** ★★★ 3.24.88 / 3.26.65：零回调重建的最小间隔（现在固定 20 秒一拍，不再有 5 分钟档）。 */
    @Volatile private var bgLastZeroGiveUpAt = 0L

    /** ★★★ 3.26.65：回前台 / 服务复活时强制重建扫描的时刻（15 秒防抖，别把配额打爆）。 */
    @Volatile private var bgForegroundKickAt = 0L

    /**
     * ★★★ 3.24.64：**最近一次真收到配置信标**的时刻（elapsedRealtime，0 = 从没收到）。
     *
     * 用途只有一个：给 [下面的 need] 开一个“信标就在附近”的豁免。
     * 不能用 `bcnOutBest()` 代替 —— 它只看 3 秒（BEACON_FRESH_MS），
     * 而这里要的是“止扫前它确实在”的长记忆。
     */
    @Volatile private var lastCfgBcnAt = 0L

    /**
     * ★★★ 3.24.41（用户 2026-11-19「他选的信标和他的车钥匙是一个 —— 同源信号为什么没按最强算」）：
     *   **信标可能选的就是本车**（车机 BLE5 有 5 个发射器，共用同一个真身）。
     *   这类信标没有"装在哪"的语义，它就是车本身：命中 = 手机在车边。
     *
     *   问题在绑定：3.24.13 之前加的条目 `identity` 是空串，只能按 MAC 认 ——
     *   车机 RPA 一换（diag 里 02:00:00:00:00:30 → 02:00:00:00:00:31），
     *   这一路就永远匹配不上，`bcnOutRssi()` 归零 ⇒ 融合退回"只看连接态 RSSI"
     *   ⇒ 连接态在衣兜/息屏下报 -84，就直接判远离锁车。
     *
     *   解决：信标没存真身、但它的 MAC 就是本车当前绑定地址 ⇒ 用本车真身（BLE_CAR_IDENTITY）
     *   去跨地址匹配，5 个发射器任一收到都算这台，取最强。
     */
    @Volatile private var carIdCache = ""
    @Volatile private var carIdAt = 0L
    fun carIdentity(): String {
        val now = SystemClock.elapsedRealtime()
        if (carIdAt > 0L && now - carIdAt < 60_000L) return carIdCache
        val id = try {
            com.qinl.car.pub.CredentialManager
                .get(com.qinl.car.pub.CredentialManager.BLE_CAR_IDENTITY, "").trim().uppercase()
        } catch (_: Throwable) { "" }
        carIdCache = id
        carIdAt = now
        return id
    }

    /**
     * ★★★ 3.24.73：**这台广播地址属于哪台设备** —— BLE5 车机 5 个发射器共用同一个真身，
     * 地址（RPA）每隔一段就轮换，只有真身能跨轮换认出「还是同一台车」。
     *
     * 车机那 5 路要用它做聚合键：原来按 MAC 建路，每换一次地址就多一条新路
     * ⇒ 3 点中位数永远填不满、`smooth` 永远等于单个原始采样 ⇒ 波形锯齿。
     * 普通信标（非 BYD 广播）在 [ingest] 里恒为空串，调用方回落到 MAC，行为不变。
     */
    fun identityForMac(mac: String): String {
        if (mac.isEmpty()) return ""
        return try {
            devs[mac.uppercase()]?.identity?.trim()?.uppercase().orEmpty()
        } catch (_: Throwable) { "" }
    }

    /** 本车当前绑定的广播地址（RPA，会轮换）。 */
    private fun carTargetMac(): String = try {
        com.qinl.car.pub.CredentialManager
            .get(com.qinl.car.pub.CredentialManager.BLE_TARGET_MAC, "").trim().uppercase()
    } catch (_: Throwable) { "" }

    /** 这台信标用来匹配的真身：自己有就用；没有但 MAC = 本车当前地址 ⇒ 用本车真身。 */
    private fun identityOf(b: Bcn): String {
        if (b.identity.isNotEmpty()) return b.identity
        val id = carIdentity()
        if (id.isEmpty()) return ""
        val target = carTargetMac()
        return if (target.isNotEmpty() && b.mac.equals(target, ignoreCase = true)) id else ""
    }

    /**
     * ★★★ 3.24.41：把"信标就是本车"的条目补上真身并落盘（一次性，之后地址怎么换都跟得上）。
     * 只补 MAC 恰好等于当前绑定地址的条目 —— 老地址已经轮换掉的，等它再被扫到时走 [ingest] 的懒迁移。
     */
    private fun repairBeaconIdentity() {
        val id = carIdentity()
        if (id.isEmpty()) return
        val target = carTargetMac()
        if (target.isEmpty()) return
        var changed = false
        val next = bcns.map {
            if (it.identity.isEmpty() && it.mac.equals(target, ignoreCase = true)) {
                changed = true
                it.copy(identity = id)
            } else it
        }
        if (!changed) return
        bcns = next
        prefs?.edit()?.putString(K_BEACONS, bcnsJson(next))?.apply()
        AppLog.add("信标测试 ▶ ${AppLog.maskId(target)} 就是本车（真身 ${AppLog.maskId(id)} 匹配）→ 已补记真身，5 个发射器取最强")
    }

    /** 这个 MAC（或这个真身）是不是用户配置过的信标（软件过滤用，大小写无关）。 */
    private fun isConfiguredBcn(mac: String, identity: String = ""): Boolean {
        for (b in bcns) {
            if (b.mac.equals(mac, ignoreCase = true)) return true
            /* ★★★ 3.24.13：车机发射器的广播地址会轮换 —— 只认 MAC 的话，地址一换
               这一路就被这里挡掉（连 devs 都进不去），后面再怎么按真身查也查不到。
               所以真身相同就放行。普通信标 identity 恒空，这段不生效。
               ★★★ 3.24.41：identityOf —— 老条目没存真身、但选的就是本车时，用本车真身。 */
            val bid = identityOf(b)
            if (bid.isNotEmpty() && identity.isNotEmpty() &&
                bid.equals(identity, ignoreCase = true)) return true
        }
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
            /* ★★★ 3.24.88：零回调计数**必须在这一刻清**，不能放在 [startBgScan] 里。
               放在 startBgScan 里的后果：低频重建一成功就归零 ⇒ 下一轮又从 1 开始数，
               「超过 3 次后每 5 分钟重建」这条分支永远进不去，退化成一分钟一重建。
               真正的语义是「连续多少轮没收到帧」，收到帧就该清。 */
            bgZeroRounds = 0
            /* ★ 3.23.79：软件过滤 —— 只把用户配置的信标喂进判据表。
               别的设备（耳机、手环、别人的车）在这里就 return，不进 devs、不进判据。 */
            val a = try { result.device?.address?.uppercase() } catch (_: Throwable) { null }
            if (a == null) return
            /* ★★★ 3.24.13：软件过滤要认「真身」—— 车机发射器每换一次地址，
               只按 MAC 过滤就整条丢掉。普通信标这里恒为空串，行为不变。 */
            val id = try {
                com.qinl.car.pub.bluetooth.BydBleSignClient.mfrIdentityMac(result.scanRecord)
            } catch (_: Throwable) { "" }
            if (!isConfiguredBcn(a, id)) return
            bgBcnFrames += 1
            /* ★★★ 3.25.01（用户 2026-11-22「把这个定位改回原来的。这种用户接受不了的」）：
               **衰减计数唯一的清零点 = 真收到配置信标。**
               旧写法在 [startBgScan] 里清零 ⇒ 每分钟重建一次、每次都归零 ⇒
               3.24.88 设计的「超过 3 次退避」永远进不去，变成**永久每分钟一次 startScan**。
               3.24.97 拆掉 neverForLocation 后，每一次 startScan 都会在 MIUI
               「权限使用记录」里记一条「位置」—— 用户看到的就是每 1~2 分钟一条。 */
            bgDecayRounds = 0
            lastCfgBcnAt = SystemClock.elapsedRealtime()   // ★ 3.24.64：“信标就在附近”的证据
            ingest(result)
        }
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            bgLastAt = SystemClock.elapsedRealtime()
            bgFrames += results.size
            bgZeroRounds = 0     // ★ 3.24.88：同上，收到帧即清零
            for (r in results) {
                val a = try { r.device?.address?.uppercase() } catch (_: Throwable) { null }
                if (a == null) continue
                val id = try {
                    com.qinl.car.pub.bluetooth.BydBleSignClient.mfrIdentityMac(r.scanRecord)
                } catch (_: Throwable) { "" }
                if (!isConfiguredBcn(a, id)) continue
                bgBcnFrames += 1
                bgDecayRounds = 0     // ★ 3.25.01：同 onScanResult，收到配置信标即清零
                lastCfgBcnAt = SystemClock.elapsedRealtime()   // ★ 3.24.64
                ingest(r)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            val now = SystemClock.elapsedRealtime()
            if (errorCode == ScanCallback.SCAN_FAILED_ALREADY_STARTED) {
                /* ★★★ 3.24.41：**这不是失败** —— 同一个 callback 的上一份注册还活着，
                   帧照收。当失败处理会触发每轮重注册的死循环（720/721 次就是这么来的）。 */
                bgScanning = true
                if (bgStartedAt <= 0L) bgStartedAt = now
                bgRetryAt = now + 60_000L
                if (bgFailLogAt == 0L || now - bgFailLogAt >= 120_000L) {
                    bgFailLogAt = now
                    AppLog.add("信标后台扫描 ▶ 重复注册（code=1）→ 已有注册在扫，忽略本条（限频 2 分钟）")
                }
                return
            }
            bgScanning = false
            bgFailStreak += 1
            bgFailCode = errorCode
            /* ★★★ 3.24.88：阶梯从「15s → 60s → 300s 封顶」收紧成「5s → 15s → 30s → 60s 封顶」。
               300 秒那档正是用户说的「5 分钟后自己停了」：一次 code=6 就能让扫描人间蒸发 5 分钟，
               而系统对 SCAN_FAILED_SCANNING_TOO_FREQUENTLY 的官方要求只是冷却 30 秒。
               信标扫描是解锁的唯一早期证据，任何超过 1 分钟的空窗都不可接受。 */
            val backoff = when {
                bgFailStreak <= 1 -> 5_000L
                bgFailStreak <= 3 -> 15_000L
                bgFailStreak <= 6 -> 30_000L
                else -> 60_000L
            }
            bgRetryAt = now + backoff
            if (bgFailLogAt == 0L || now - bgFailLogAt >= 60_000L) {
                bgFailLogAt = now
                AppLog.add(
                    "信标后台扫描 ▶ 注册失败（code=$errorCode，${scanErrText(errorCode)}）→ " +
                        "${backoff / 1000}s 后重试（连续 ${bgFailStreak} 次）"
                )
            }
        }
    }

    /** 按「信标判据是否需要」自动开/关常驻扫描。任何影响这个判断的地方都要调一次。 */
    @Synchronized
    fun syncBeaconScan() {
        /* ★★★ 3.24.41：先把「信标 = 本车」但没存真身的老条目补上（幂等，只改一次）。 */
        runCatching { repairBeaconIdentity() }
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
        /* ★★★ 3.24.32（用户「如果是信标抑制，扫描要正常，不然信标功能也失效了呀」）：
           自动停采（WiFi/定时/充电/临时下车）生效时，采集蓝牙全停、直连也停
           ⇒ `carSignalFresh()` 60 秒后失效 ⇒ 信标扫描被这句**连坐关掉**，
           车内判定 / 碰磁铁分流 / 增强信标采样全线哑火。
           但信标扫描服务的是**另一个功能域**，不是车钥匙采集 ——
           只要信标功能在用，停采期间扫描必须保持正常。
           注意豁免只给**自动停采**：用户手动总开关（真停一切）时不豁免，
           关了总开关信标扫描照旧 60 秒后停（与「关直接停后台所有动作」定案一致）。

           ★★★ 3.24.67（用户 2026-11-20「不影响灵敏度的情况下怎么省电」）：
           **撤销 3.24.32 的 autoPaused 豁免 —— 它不是「保持功能」，是「整夜开一条满速射频」。**
             · 休眠的三个触发条件本身就是最可靠的「人车分离」证据：
                 WiFi 连着家里/公司、定时夜间时段、充电中 —— 人必然不在车边；
             · 休眠期信标扫描服务的两个功能（车内判定 / 碰磁铁临停分流）本来就不该响应，
               不是「功能失效」，是「不该工作的时段不工作」；
             · 恢复是自动的、而且很快：条件解除 → exitIdleMode → ensureScanAlive
               → 本函数立刻重开扫描（BleScanService.exitIdleMode 内 3429 行）。
               人从 WiFi 覆盖区走到车边要几十秒，完全够。
           ⚠ 只摘掉 autoPaused 一条：`justMoved`（刚动过 60s）**保留** ——
             人一动就说明可能正走向车，扫描必须先开起来，不等条件解除。
           ⚠ 磁力采样的停采豁免在 [magGateOpen] 里，与本函数无关，不动
             （磁力计 UI 档功耗极低，3.24.32 定案）。 */
        val autoPaused = try {
            val c = appCtx
            if (c == null) false else com.qinl.car.pub.AutoPause.active(c)
        } catch (_: Throwable) { false }
        /* ★★★ 3.24.64（用户 2026-11-20「静止状态为什么停了信标了？」）：
           3.24.39 的静止闸会把这条扫描**连坐停掉**：
             静止 60s（人不动）→ BleDirectSession.stillGateBlocked 停直连
             → lastAliveAt 冻结 → carSignalFresh() 60s 后失效 → 这里 need=false → stopBgScan。
           与 3.24.32「自动停采连坐」是同一个坑：新闸没回头照顾信标这条依赖链。
           代价不对称：停掉的是「人走近的唯一早期证据」，
           而省电大头是直连的 32s 盲连，不是这条扫描。
           现在补两个豁免（任一成立就保持扫描）：
             · !stillNow  —— 人一动就恢复（也打破“停了就再也扫不到”的死锁：
                             走路必然触发计步 ⇒ stillMs 归零 ⇒ 这里立刻重新 startScan）；
             · bcnRecent  —— 2 分钟内真收到过配置信标 ⇒ 人和信标就在附近，
                             哪怕静止也别停（车在楼下、信标在车里时收不到，照样按原设计停）。 */
        /* ⚠ 判据必须用 stillMs 原值：-1 = 本机没有运动判定（无传感器 / 本次进程还没收到过事件）
           —— 那种情况要**完全退回原行为**（按 carSignalFresh 停），
           不能因为“判不出是不是静止”就永远 LOW_LATENCY 常驻。 */
        val stillMs = try { com.qinl.car.pub.MotionGate.stillMs() } catch (_: Throwable) { -1L }
        val justMoved = stillMs >= 0L && stillMs < 60_000L
        val bcnRecent = lastCfgBcnAt > 0L &&
            SystemClock.elapsedRealtime() - lastCfgBcnAt <= 120_000L
        /* ★★★ 3.24.85（用户 2026-11-21「为什么我选了信标之后不点开始扫描，信标不参与呢？」）：
           **三重条件的死锁，配了增强信标 + 自动解锁就该无条件扫。**

           现场（PLATE_0029 diag-20261121-225715）：22:44:04 后台扫描启动，
           22:46:26 / 22:47:49 各成功解锁一次，之后心跳反复打「增强信标读数 无」；
           用户 22:54:23 手动点「开始扫描」后，22:54:32 / 22:55:50 / 22:56:27 / 22:56:38
           连续解锁 —— 用户的原话就是「开着扫描可以解锁」。

           死锁怎么形成的：人走到车边站定那一刻
             · carSignalFresh = false（车机还没连上，或者已经断超 60 秒）
             · justMoved      = false（站着不动，计步没触发）
             · bcnRecent      = false（超过 2 分钟没收到信标 —— 因为扫描已经停了）
           ⇒ `need = false` ⇒ 停扫 ⇒ 永远收不到信标 ⇒ 三个条件永远 false，只能手动点扫描破局。

           ⇒ 配了「车外·增强」信标 **且**「靠近自动解锁」开着时，无视上面三条，常驻扫。
             这类信标存在的唯一目的就是判解锁，收不到等于没配。
           ⚠ 仍然受 [autoPaused]（WiFi/夜间/充电休眠）约束 —— 那是「人确实不在车边」的强证据，
             3.24.67 的省电定案不为这条改动让路。 */
        val boostCfg = bcns.any { it.mode == "boost" }
        val autoNearOn = try {
            val c = appCtx
            c != null && com.qinl.car.pub.wui.BleRuntime.autoNear(c)
        } catch (_: Throwable) { false }
        val keepByBoost = boostCfg && autoNearOn && !autoPaused
        val need = needSampling && bcns.isNotEmpty() &&
            (carSignalFresh() || justMoved || bcnRecent || keepByBoost)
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
                    val frames60 = bgFrames
                    val bcnFrames60 = bgBcnFrames
                    /* ★★★ 3.24.88：心跳必须能自证「扫描到底在不在跑」。
                       旧版只打帧数 —— 用户看到「0 帧」时分不清是「注册没了」还是
                       「注册在、系统不投递」，也不知道是不是正在退避。现在把状态一起打出来。 */
                    val stTxt = when {
                        bgScanning -> "扫描中"
                        bgRetryAt > now -> "退避中·还剩 ${(bgRetryAt - now) / 1000}s"
                        else -> "未运行"
                    }
                    AppLog.add(
                        "信标扫描 ▶ 60s 心跳：任意广播 $frames60 帧 / 命中配置信标 $bcnFrames60 帧 · " +
                            "增强信标读数 ${if (out == 0) "无" else "$out dBm"} · 状态=$stTxt" +
                            if (frames60 == 0) "（一帧都没收到）" else ""
                    )
                    bgFrames = 0
                    bgBcnFrames = 0
                    /* ★★★ 3.24.87（用户 2026-11-21「为什么信标扫描好好的用着呢？他自己停了。」）：

                       diag-20261121-232624（PLATE_0001）心跳帧数逐分钟衰减：
                         431 → 200 → 130 → 144 → 89 → **0**
                       扫描注册一直活着（bgScanning=true），系统就是不投递了。
                       而原来的看门狗只认「90 秒一帧都没有」—— 帧率是 89、30、5 一路滑下来的，
                       `bgLastAt` 每分钟还在刷，看门狗永远判"还活着"，直到真的掉到 0
                       再等满 90 秒才动手。用户体感就是「用着用着自己停了」。

                       ⇒ 心跳这一拍直接判**帧率衰减**：配了信标却收不到 10 帧/60s 就重建。

                       ★★★ 3.24.88：计数改用独立的 [bgDecayRounds]，并且**超过 3 次也不再放弃** ——
                       3.24.87 与「90 秒零回调」共用 bgZeroRounds，两套看门狗会互相烧掉对方的额度，
                       4 次心跳衰减就直接永久停扫，反而造出新的「用着用着自己停了」。
                       现在的口径：前 3 次每分钟重建；之后降到每 4 分钟一次，
                       永不永久放弃 —— 人可能就站在车边，停了等于功能报废。 */
                    /* ★★★ 3.25.01（用户 2026-11-22「把这个定位改回原来的。这种用户接受不了的」）：
                       **衰减判据必须先排除「信标本来就不在附近」这种正常情况。**

                       旧判据只有 `bcns.isNotEmpty() && bcnFrames60 < 10` ——
                       「配置了信标」不等于「信标在身边」。人坐在家里，车在楼下，
                       60 秒收不到 10 帧是物理必然，却被当成「扫描衰减」每分钟重建一次。
                       3.24.97 拆掉 neverForLocation 后，每次 startScan 都被 MIUI
                       记一条「位置 | 允许」⇒ 用户看到每 1~2 分钟一条，接受不了。

                       现在三条与门，任一不成立就不判衰减：
                         · bcnSeenRecently —— 30 分钟内**真收到过**这台信标（车确实在附近过）；
                         · frames60 > 0    —— 扫描本身在投递（不是附近一片空白）；
                         · bcnFrames60 < 10 —— 收不到信标。
                       ⇒ 人车分离期间一条 startScan 都不会多打；
                         真在车边掉帧时自愈照旧（3.24.88 的退避现在也能生效了）。 */
                    val bcnSeenRecently = lastCfgBcnAt > 0L &&
                        now - lastCfgBcnAt <= BCN_NEAR_MS
                    if (bcns.isNotEmpty() && bcnSeenRecently && frames60 > 0 && bcnFrames60 < 10) {
                        bgDecayRounds += 1
                        val gap = if (bgDecayRounds <= 3) 120_000L else 300_000L
                        if (now - bgLastDecayRebuildAt >= gap) {
                            bgLastDecayRebuildAt = now
                            AppLog.add(
                                "信标后台扫描 ▶ 帧率衰减（60s 仅 ${bcnFrames60} 帧，" +
                                    "累计 ${bgDecayRounds} 次）→ 重建一次"
                            )
                            stopBgScan("帧率衰减重建")
                            startBgScan(force = keepByBoost)
                            return
                        }
                    }
                }
                val last = maxOf(bgLastAt, bgStartedAt)
                if (last > 0L && now - last > 90_000L) {
                    /* ★ 3.23.79：注意这里只可能因为"扫描被系统掐了"触发 ——
                       全量扫之后，附近任何设备的广播都会刷 bgLastAt，
                       90 秒一帧都没有基本等于扫描真的死了。

                       ★★★ 3.26.65（用户 2026-11-26「信标未扫出」/「后台几分钟回来，信标不稳定」）：
                       **18 小时把 bgZeroRounds 数到 6254，然后把重建退化成 5 分钟一次。**
                       这个计数原来每跑一拍 sync（约 1 秒）就 +1，不是每 90 秒 +1；
                       一进 `>3` 分支就只剩每 5 分钟重建 —— 用户回到 App 看到「未扫出」，
                       最长要干等 5 分钟，只能手动点「开始扫描」破局（一按就出信号）。
                       现在：**零回调一律 20 秒重建一次，不再有 5 分钟档**。
                       零回调时系统里根本没有投递，20 秒一次 startScan 的配额/耗电都可忽略；
                       真正贵的是「人站在车边，扫描却是死的」。 */
                    if (now - bgLastZeroGiveUpAt >= 20_000L) {
                        bgLastZeroGiveUpAt = now
                        bgZeroRounds += 1
                        AppLog.add(
                            "信标后台扫描 ▶ 90 秒零回调（第 ${bgZeroRounds} 次）→ 立即重建（20 秒最快一拍）"
                        )
                        stopBgScan("看门狗重建")
                        startBgScan(force = keepByBoost)
                    }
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
            startBgScan(force = keepByBoost)
        } else {
            /* ★★★ 3.24.41：不再用 `else if (bgScanning)` —— 注册失败重试期间 bgScanning=false，
               但系统里那份注册可能还活着（僵尸），那样永远停不掉、一直扫到进程结束耗电。
               stopBgScan 自己按 bgEverStarted 判，没注册过就是空操作。 */
            /* ★ 3.24.64：把“为什么停”写清楚 —— 静止闸连坐时看日志能一眼对上。 */
            stopBgScan(
                "车钥匙信号断联 / 判据已关 / 未配信标" +
                    "（stillMs=" + stillMs + " justMoved=" + justMoved + " bcnRecent=" + bcnRecent +
                    " carSignalFresh=" + carSignalFresh() + " autoPaused=" + autoPaused +
                    " keepByBoost=" + keepByBoost + "）"
            )
        }
    }

    /**
     * ★★★ 3.26.65（用户 2026-11-26「信标未扫出，一按开始扫描就有信号」）：
     * **回到前台 / 服务被闹钟拉起时，按“最后一次收帧年龄”决定要不要立刻重建扫描。**
     *
     * 现场（20261126051035 三份包）：10:19:50 / 10:20:51 / 10:21:51 连续三个 60s 心跳
     * 都是「任意广播 0 帧」，但 `bgScanning=true`（界面显示“扫描中”）；直到 10:22:50
     * 低频看门狗才重建，紧接着 10:23:51 心跳就变成 1637 帧 —— 用户体感就是
     * 「回 App 显示未扫出，点一下开始扫描立马出来」。
     *
     * 系统把扫描掐掉时不会回调、也不回 onScanFailed；唯一可靠的信号是“多久没收到帧”。
     * 人回到 App = 强证据“用户就在手机边”，此时 8 秒没帧就重建，不再等 90 秒看门狗，
     * 更不等已经被 [bgLastZeroGiveUpAt] 拉到 5 分钟的低频档。
     *
     * @param reason 日志来源（"回到前台" / "看门狗拉起服务"…）
     */
    fun onAppForeground(reason: String = "回到前台") {
        try {
            val c = appCtx ?: return
            if (bcns.isEmpty()) return
            val needSampling = beaconOn || bcns.any { it.mode == "boost" }
            if (!needSampling) return
            if (AutoPause.active(c)) return
            val now = SystemClock.elapsedRealtime()
            if (now - bgForegroundKickAt < 15_000L) return
            val last = maxOf(bgLastAt, lastIngestAt)
            val age = if (last > 0L) now - last else Long.MAX_VALUE
            if (age <= 8_000L) return
            bgForegroundKickAt = now
            AppLog.add(
                "信标后台扫描 ▶ $reason：" +
                    (if (last > 0L) "${age / 1000}s 没有收到广播" else "本次进程还没扫到过帧") +
                    " → 立即重建一次（不等 90 秒看门狗）"
            )
            stopBgScan("回前台自愈")
            startBgScan(force = true)
        } catch (_: Throwable) {}
    }

    /** 车钥匙信号是否新鲜（[CAR_SIGNAL_KEEP_MS] 内有过连接态 RSSI 回调）。 */
    private fun carSignalFresh(): Boolean = try {
        val last = com.qinl.car.pub.bluetooth.BleDirectSession.lastAliveAt
        last > 0L && System.currentTimeMillis() - last < CAR_SIGNAL_KEEP_MS
    } catch (_: Throwable) { false }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun startBgScan(force: Boolean = false) {
        val c = appCtx ?: return
        /* ★★★ 3.24.41：退避闸 —— 失败后这段时间内不再尝试（尤其别 2 次/秒重试）。
           ★★★ 3.24.88：**这行以前是静默 return，正是「5 分钟后自己停了」看不见的那一半。**
             现在退避期间限频写日志（15 秒一条），并且 [force] 场景（配了增强信标 + 自动解锁）
             可以提前结束退避 —— 人就在车边，不能干等。
             但 force 也不是无脑重试：连续失败 ≥ 6 次后仍然完整遵守退避，
             否则就成了 3.24.41 之前那个「500ms 一轮注册」的死循环。 */
        val now0 = SystemClock.elapsedRealtime()
        if (now0 < bgRetryAt) {
            val canForce = force && bgFailStreak < 6 && now0 - bgLastStartAt >= 3_000L
            if (!canForce) {
                if (now0 - bgRetryLogAt >= 15_000L) {
                    bgRetryLogAt = now0
                    AppLog.add(
                        "信标后台扫描 ▶ 退避中：还剩 ${(bgRetryAt - now0) / 1000}s 才重试" +
                            "（上次失败 code=${bgFailCode}，连续 ${bgFailStreak} 次，force=$force）"
                    )
                }
                return
            }
            AppLog.add("信标后台扫描 ▶ 增强信标常驻：提前结束退避，立即重注册（第 ${bgFailStreak} 次失败后）")
        }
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
            bgEverStarted = true
            bgFailStreak = 0
            bgFailCode = 0
            bgRetryAt = 0L
            bgRetryLogAt = 0L
            bgLastStartAt = SystemClock.elapsedRealtime()
            bgStartedAt = SystemClock.elapsedRealtime()
            bgLastAt = bgStartedAt
            /* ★★★ 3.24.88：**这里不再清 bgZeroRounds。**
               它现在唯一的清零点是「真收到一帧」（bgScanCb.onScanResult）。
               在启动时清零会让「连续零回调 > 3 次 → 每 5 分钟低频重建」
               这条分支永远进不去：每次低频重建成功就归零，下一轮又从 1 开始数。
               ★★★ 3.25.01：**bgDecayRounds 同理，也从这里删掉。**
               它原来就在下面一行，正是「每分钟一次重建」永不退避的根因 ——
               重建 → 归零 → 下一拍又算第 1 次 → gap=0 → 又立即重建。
               现在的唯一清零点：bgScanCb 里真收到**配置信标**帧。 */
            bgFrames = 0
            /* ★★★ 3.24.41：两个计数必须同一时刻归零 —— 原来只清 bgFrames，而重注册
               每 500ms 一次 ⇒ 心跳打出「任意广播 0 帧 / 命中 691 帧」这种自相矛盾的数据，
               3.23.80 加这两个计数的意义当场作废。 */
            bgBcnFrames = 0
            AppLog.add(
                "信标后台扫描 ▶ 已启动（LOW_LATENCY · 全量扫+软件过滤 ${bcns.size} 台 · " +
                    "断联 ${CAR_SIGNAL_KEEP_MS / 1000}s 停）"
            )
        } catch (e: Throwable) {
            bgScanning = false
            bgRetryAt = SystemClock.elapsedRealtime() + 30_000L
            AppLog.add("信标后台扫描 ▶ startScan 抛异常：${e.javaClass.simpleName} ${e.message ?: ""}")
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun stopBgScan(reason: String = "") {
        /* ★★★ 3.24.41：判据从 `bgScanning` 改成 `bgEverStarted` ——
           注册失败（或 ALREADY_STARTED 处理不当时）bgScanning 已是 false，
           但系统里那份注册还活着；旧写法直接 return ⇒ 永远停不掉。 */
        if (!bgEverStarted && !bgScanning) return
        val was = bgScanning
        val hadReg = bgEverStarted
        bgScanning = false
        bgEverStarted = false
        bgBeatAt = 0L
        bgRetryAt = 0L
        bgFailStreak = 0
        try { adapter()?.bluetoothLeScanner?.stopScan(bgScanCb) } catch (_: Throwable) { }
        /* ★ 3.23.80：停扫必须留痕。以前这里是静默的，diag 里 00:42:49 启动、
           00:43:09 又启动，中间 20 秒为什么停过一次完全看不出来。

           ★★★ 3.24.88：判据从 `was` 改成 `was || hadReg`。
           `onScanFailed`（非 code=1）会把 bgScanning 直接置 false，等 syncBeaconScan
           走到 else 分支时 `was` 已经是 false ⇒ **一行日志都不写**，
           用户和排查的人都只能看到一个"凭空消失"的扫描。
           现在只要系统里可能还有注册（hadReg），停扫就一定有痕迹。 */
        if (reason.isNotEmpty() && (was || hadReg)) AppLog.add("信标后台扫描 ▶ 已停止（$reason）")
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
            scanFrames = 0
            scanRetried = false
            scanner.startScan(null, st, scanCb)
            scanning = true
            scanAt = SystemClock.elapsedRealtime()
            scanAutoRetry = 0
            armScanWatchdog(10_000L)
            AppLog.add("信标测试 ▶ 开始扫描（只扫不连，不占 GATT 槽）")
            "已开始"
        } catch (t: Throwable) {
            scanning = false
            scanErr = t.message ?: t.javaClass.simpleName
            AppLog.add("信标测试 ▶ 启动扫描异常：$scanErr")
            "启动失败：$scanErr"
        }
    }

    /**
     * ★★★ 3.24.83（用户 2026-11-21「为什么人家的信标支持设置蓝牙名称，而我们扫描的时候
     *   有时候扫描不到蓝牙名称」）：
     *
     * **零帧自愈**。`scanning` 只是一个布尔标志：系统把这次注册掐掉（息屏、省电策略、
     * 控制器忙）时它不会变 false，界面就一直停在"正在扫描…（列表为空）"，
     * 用户看到的正是「有时候扫不到」。
     *
     * 这里在开扫后 10 秒检查一次：真的一帧都没收到 ⇒ 收掉重挂，最多 2 次。
     * ⚠ 不清 devs：重挂前后列表保持，用户不会看到"设备忽然全没了又慢慢回来"。
     */
    private var scanAutoRetry = 0

    private fun armScanWatchdog(delayMs: Long) {
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    if (!scanning) return@postDelayed
                    if (scanFrames > 0) return@postDelayed
                    if (scanAutoRetry >= 2) {
                        AppLog.add("信标测试 ▶ 10s 零帧，已重挂 2 次仍无数据 → 不再重试（换位置 / 重开蓝牙再试）")
                        return@postDelayed
                    }
                    scanAutoRetry += 1
                    AppLog.add("信标测试 ▶ 10s 一帧都没收到 → 重挂扫描（第 ${scanAutoRetry} 次）")
                    try {
                        val sc = adapter()?.bluetoothLeScanner ?: return@postDelayed
                        try { sc.stopScan(scanCb) } catch (_: Throwable) {}
                        val st = ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .setReportDelay(0)
                            .build()
                        sc.startScan(null, st, scanCb)
                        scanAt = SystemClock.elapsedRealtime()
                        armScanWatchdog(10_000L)
                    } catch (_: Throwable) {
                    }
                } catch (_: Throwable) {
                }
            }, delayMs)
        } catch (_: Throwable) {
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
                        identity = o.optString("identity", "").trim().uppercase(),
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
            o.put("identity", b.identity)
            if (withLive) {
                o.put("nowRssi", rssiOf(b) ?: 0)
                o.put("liveMac", liveMacOf(identityOf(b)))
            }
            arr.put(o)
        }
        return arr.toString()
    }

    private fun saveBcns(list: List<Bcn>) {
        /* ★ 3.24.36：信标列表「从无到有 / 从有到无」与 beaconOn 开关等价地翻转手势分流，
           同样要快照/恢复互斥配置（删光信标 = 回到无信标时代，磁力解/锁 + 临停恢复互斥）。 */
        val wasAvail = beaconOn && bcns.isNotEmpty()
        val nowAvail = beaconOn && list.isNotEmpty()
        if (wasAvail && !nowAvail) gestureExclusiveRestore("信标已清空")
        else if (!wasAvail && nowAvail) gestureSnapshotSave("信标已配置")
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
        val dev = devs[m]
        val nm = dev?.name ?: ""
        /* ★★★ 3.24.13：有真身就一起存 —— 车机发射器的广播地址会轮换，真身不会。
           存了真身，之后地址怎么变都能续上（见 [rssiOf] 的 Bcn 重载）。 */
        val id = dev?.identity?.trim()?.uppercase().orEmpty()
        val one = Bcn(m, nm, th, r, md, id)
        // 同一真身视为同一台（地址换过了就别留两条一模一样的）
        val next = bcns.filter {
            it.mac != m && (id.isEmpty() || !it.identity.equals(id, ignoreCase = true))
        } + one
        saveBcns(next)
        AppLog.add(
            "信标测试 ▶ 已加入 ${AppLog.maskId(m)}（" +
                (if (r == "in") "车内" else "车外") + " · " +
                (if (md == "sup") "抑制" else "增强") + " · 门槛 $th dBm" +
                (if (id.isNotEmpty()) " · 真身 ${AppLog.maskId(id)}（地址轮换自动跟随）" else "") + "）"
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

    /**
     * 某台信标此刻的 RSSI；超过新鲜期返回 null。
     * ★ 3.24.86：返回的是 **2 秒窗均值**（[BCN_AVG_SPAN_MS]），不是单帧原始值 ——
     *   用户「取2秒的平均值然后再画出来」。没有窗口（还没推过帧）时退回原始读数。
     */
    private fun rssiOf(mac: String, freshMs: Long = BEACON_FRESH_MS): Int? {
        val d = devs[mac] ?: return null
        val now = SystemClock.elapsedRealtime()
        if (now - d.at > freshMs) return null
        return bcnAvgOf(mac, now) ?: d.rssi
    }

    /**
     * ★★★ 3.24.13：带真身的信标查询 —— **MAC 变了也能续上**。
     *
     * 车机 5 个发射器共用同一个「真身」（厂商数据 4 字节），各自用不同的随机广播地址。
     * 绑定时如果存的是某一个瞬时地址，那个地址一换（RPA 轮换）就查不到 ⇒ 信标"下次就用不了"。
     *
     * 现在：`identity` 非空 ⇒ 扫全部设备，找**真身相同且仍在新鲜期内**的，取最强的那个 RSSI。
     *  - 取最强而不是最新：5 路里最近的那一路最适合代表"车外增强信号"（3.23.78 的取最强口径）；
     *  - 新鲜期仍然生效：全部过期就返回 null（宁可报没读数，也不拿残影喂判定）。
     * `identity` 为空 ⇒ 退回按 MAC 查，普通 ESP32 信标行为与旧版完全一致。
     */
    private fun rssiOf(b: Bcn, freshMs: Long = BEACON_FRESH_MS): Int? {
        /* ★★★ 3.24.41：ident = identityOf —— 「信标就是本车」的老条目（没存真身）
           也要按本车真身跨 5 个发射器找，找最强的那一路。 */
        val ident = identityOf(b)
        if (ident.isEmpty()) return rssiOf(b.mac, freshMs)
        val now = SystemClock.elapsedRealtime()
        var best: Int? = null
        for (d in devs.values) {
            if (!d.identity.equals(ident, ignoreCase = true)) continue
            if (now - d.at > freshMs) continue
            /* ★ 3.24.86：逐路各取自己的 2 秒均值，再比强弱。 */
            val v = bcnAvgOf(d.mac, now) ?: d.rssi
            val cur = best
            if (cur == null || v > cur) best = v
        }
        return best
    }

    /** 该真身当前**活着**的广播地址（界面显示「地址已轮换到 …」用；没有返回空串）。 */
    private fun liveMacOf(identity: String): String {
        if (identity.isEmpty()) return ""
        val now = SystemClock.elapsedRealtime()
        var bestMac = ""
        var bestAt = 0L
        for (d in devs.values) {
            if (!d.identity.equals(identity, ignoreCase = true)) continue
            if (now - d.at > BEACON_FRESH_MS) continue
            if (d.at > bestAt) { bestAt = d.at; bestMac = d.mac }
        }
        return bestMac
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
            val r = rssiOf(b) ?: continue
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
            /* ★ 3.24.85：boost 用 8 秒新鲜期 —— 稀疏广播（4~20 秒一帧）在 3 秒窗口里大部分时间是"无"。 */
            val r = rssiOf(b, BCN_OUT_FRESH_MS) ?: continue
            if (best == null || r > best) best = r
        }
        return best ?: 0
    }

    /** 已配置的车外「增强解锁」信标台数（界面/说明用）。 */
    fun bcnOutCount(): Int = bcns.count { it.mode == "boost" }

    /* ★★★ 3.24.63（用户 2026-11-20「信标增强怎么只做补充了？？」）：
       **增强信标要真的参与判定 —— 但必须先把它和车机的电平对齐。**

       为什么不能直接 maxOf：信标比车机高 25dB（diag-20261120-125226），
       差的是**两台设备的固定偏置**，不是距离。直接取 max 等于永远选信标：
       它的 ±11dB 抖动原样变成判定曲线，冷启动时 -30 这种「贴脸」读数
       还会被当成 ≥ -60 —— 就是 3.24.60 修的那 115 次误解锁。

       做法：车机与信标同时有读数（都 ≤3s）时，学 (信标 − 车机) 的慢均值。
       学够 [BIAS_MIN_PAIRS] 对之前，信标**不许参与判定**（只画橙线）；
       学够之后它减掉偏置再进融合 —— 这才叫「增强」，不是「顶替」。
     */
    private class Bias(var v: Float = 0f, var n: Int = 0, var lastCar: Int = 0, var lastBcn: Int = 0)

    private val bcnBias = java.util.concurrent.ConcurrentHashMap<String, Bias>()

    @Volatile
    private var biasLoaded = false

    /** 学够这么多对才敢用它 —— 少于此值时信标只画线。 */
    private const val BIAS_MIN_PAIRS = 20

    private const val BIAS_SP_KEY = "bcn_bias_json"

    private fun ensureBias() {
        if (biasLoaded) return
        biasLoaded = true
        try {
            val raw = sp()?.getString(BIAS_SP_KEY, "") ?: return
            if (raw.isEmpty()) return
            val o = org.json.JSONObject(raw)
            val ks = o.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                val a = o.optJSONArray(k) ?: continue
                val n = a.optInt(1, 0)
                if (n > 0) bcnBias[k] = Bias(a.optDouble(0, 0.0).toFloat(), n)
            }
        } catch (_: Throwable) { }
    }

    private fun saveBias() {
        try {
            val o = org.json.JSONObject()
            for ((k, b) in bcnBias) {
                o.put(k, org.json.JSONArray().put(b.v.toDouble()).put(b.n))
            }
            sp()?.edit()?.putString(BIAS_SP_KEY, o.toString())?.apply()
        } catch (_: Throwable) { }
    }

    /**
     * 车外增强信标里当前最强的一台。
     *
     * @param key 偏置的存储键（有真身用真身 —— RPA 地址会轮换，MAC 靠不住）
     * @param rssi 原始读数（**没有**减偏置）
     * @param ageMs 这帧有多旧（学习偏置要求 ≤3s）
     * @param thr 用户给这台信标设的门槛（★ 3.24.73：增强信标也用它 —— 不再折算成车机量纲，
     *            而是「≥ 这个值就算在车边」，见 BleScanService 的信标独立通道）
     */
    data class BcnOut(val key: String, val mac: String, val rssi: Int, val ageMs: Long, val thr: Int)

    fun bcnOutBest(): BcnOut? {
        if (!beaconOn) return null
        val now = SystemClock.elapsedRealtime()
        var best: BcnOut? = null
        for (b in bcns) {
            if (b.mode != "boost") continue
            val ident = identityOf(b)
            var rssi = Int.MIN_VALUE
            var age = Long.MAX_VALUE
            if (ident.isEmpty()) {
                val d = devs[b.mac.uppercase()] ?: continue
                val a = now - d.at
                /* ★ 3.24.85：boost 用 8 秒新鲜期（见 [BCN_OUT_FRESH_MS]）。 */
                if (a > BCN_OUT_FRESH_MS) continue
                rssi = bcnAvgOf(b.mac, now) ?: d.rssi
                age = a
            } else {
                for (d in devs.values) {
                    if (!d.identity.equals(ident, ignoreCase = true)) continue
                    val a = now - d.at
                    if (a > BCN_OUT_FRESH_MS) continue
                    val v = bcnAvgOf(d.mac, now) ?: d.rssi
                    if (v > rssi) { rssi = v; age = a }
                }
                if (rssi == Int.MIN_VALUE) continue
            }
            if (rssi !in -127..-1) continue
            val cur = best
            if (cur == null || rssi > cur.rssi) {
                best = BcnOut(ident.ifEmpty { b.mac.uppercase() }, b.mac, rssi, age, b.rssi)
            }
        }
        return best
    }

    /**
     * 学一对「同一时刻、同一距离」的读数。调用方保证两边都 ≤3 秒。
     *
     * 为什么用慢均值而不是一次定死：偏置里有天线增益、外壳遮挡、电池电压，
     * 换位置会漂 2~3dB。前 40 对当均值跑，之后退化成 1/40 的慢跟随。
     */
    fun noteBcnPair(key: String, carRssi: Int, bcnRssi: Int) {
        if (carRssi !in -127..-1 || bcnRssi !in -127..-1) return
        val d = (bcnRssi - carRssi).toFloat()
        if (d < -40f || d > 60f) return          // 不是同一时刻/同一距离，丢掉
        ensureBias()
        val b = bcnBias.getOrPut(key) { Bias() }
        /* 同一对读数（2 秒轮询下会重复十几次）不算新样本 —— 否则 n 靠复制堆到 20，
           「学够了」是假象，其实只见过两个点。 */
        if (b.n > 0 && carRssi == b.lastCar && bcnRssi == b.lastBcn) return
        b.lastCar = carRssi
        b.lastBcn = bcnRssi
        val n = b.n
        if (n == 0) b.v = d else b.v += (d - b.v) / minOf(n + 1, 40).toFloat()
        b.n = n + 1
        if (b.n % 10 == 0) saveBias()
    }

    /** 学到 / 没学到。null = 样本还不够（信标不许主导判定）。 */
    fun bcnBiasOf(key: String): Float? {
        ensureBias()
        val b = bcnBias[key] ?: return null
        return if (b.n >= BIAS_MIN_PAIRS) b.v else null
    }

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
     * 车内外综合裁决（**信标 / 蓝牙车况**，不碰云端）。
     *
     * ★★★ 3.26.73（用户 2026-11-26「车内外判据优先用信标 其次用蓝牙车况 不需用云端」）
     * ★★★ 3.26.74（用户「标定完之后应该出标定结果，然后让用户选择车内外判据条件」）：
     *   顺序改由标定完成页的选择决定（[CabinCalib.cabinOrder]）：
     *     0 = 信标优先（默认）/ 1 = 车况优先 / 2 = 只看信标 / 3 = 只看蓝牙车况。
     *   ⚠ 云端从来不参与这条判据（[CarStateGate.cabinVerdict] 只吃 0x23/0x32/0x36）。
     */
    fun cabinVerdictPriority(): String {
        val b0 = try { beaconVerdict() } catch (_: Throwable) { "" }
        val b = if (b0 == "in" || b0 == "out") b0 else ""
        val c = try {
            when (CarStateGate.cabinVerdict()) {
                1 -> "in"
                2 -> "out"
                else -> ""
            }
        } catch (_: Throwable) { "" }
        val order = try { CabinCalib.cabinOrder() } catch (_: Throwable) { 0 }
        return when (order) {
            1 -> if (c.isNotEmpty()) c else b
            2 -> b
            3 -> c
            else -> if (b.isNotEmpty()) b else c
        }
    }

    /**
     * 判定结果的短码："in" = 车内 / "out" = 车外 / "" = 判不出。
     *
     * ★★★ 3.23.91：只看信标；3.26.29 加入车况帧；3.26.73 定死优先级 ——
     *   **信标优先，其次蓝牙车况，不用云端**。
     */
    fun inCarStateCode(): String = try {
        cabinVerdictPriority()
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
            val u = try { MagGesture.magTriggerUnlock() } catch (_: Throwable) { false }
            val l = try { MagGesture.magTriggerLock() } catch (_: Throwable) { false }
            magPulseUt = if (u || l) (try { MagGesture.magTrigUt() } catch (_: Throwable) { 1000 }) else 0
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
        /* ★★★ 3.26.88（用户 2026-11-27「各种停止采集……要么不停止」）：
           **用户总开关关着 ⇒ 磁力一律不采。**

           3.24.32 删掉了 enterIdleMode 里的 `setMagSuspended(true)`，注释里写着
           「用户手动总开关仍走 magSuspended / off 路径」—— 但全项目再无任何一处
           把 magSuspended 置 true，那条路径根本不存在。
           结果：用户关掉「后台采集」后，只要有人调一次 [refreshPulseConfig]
           （服务被拉起、界面刷新、桌面卡点一下），闸门⑤「蓝牙 90s 宽限窗」成立
           ⇒ 磁力计又被打开，日志写「磁力采样 ▶ 已开启」。
           diag-20261127-080206 08:01:47 实证：服务已经 onCreate 收工，
           下一秒磁力采样就开了。 */
        val userOff = try {
            val c = appCtx
            c != null && com.qinl.car.pub.wui.BleRuntime.userPauseOn(c)
        } catch (_: Throwable) {
            false
        }
        if (userOff) return false
        val live = try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() } catch (_: Throwable) { false }
        if (live) return true
        /* ★★★ 3.24.32（用户「磁力本来就不耗电，没必要停吧？」）：自动停采（WiFi/定时/
           充电/临时下车）期间闸门照开 —— 磁力计 UI 档功耗极低，停不停它不是省电问题；
           且停采刚生效时磁力采样无缝衔接，条件一解除手势立刻可用，不用等闸门重算。
           ⚠ 只豁免**自动停采**：用户手动总开关（真停一切）仍走 magSuspended / off 路径。
           ⚠ 这只是「采样保活」；磁力手势的动作出口仍是蓝牙（3.23.10「只允许蓝牙」），
             停采期间蓝牙未直连时手势会放弃并写日志，不惊动云端。 */
        val autoPaused = try {
            val c = appCtx
            if (c == null) false else com.qinl.car.pub.AutoPause.active(c)
        } catch (_: Throwable) { false }
        if (autoPaused) return true
        /* ★★★ 3.23.91：闸门的第二条件是「人在车内」—— 现在只有信标能给这个结论
           （[CabinPresence.isInside] 已恒 null）。信标判在车内 ⇒ 手机就在车里 ⇒ 值得采。
           ⚠ 这里**不看**「车内外拦截」开关：那个管的是"拦不拦动作"，
             采不采磁力是省电问题，两件事不能混。 */
        if (try { beaconVerdict() == "in" } catch (_: Throwable) { false }) return true
        /* ★★★ 3.24.37（用户 2026-11-19「自启后碰磁铁临停不启动，为啥还没修」）：
           **自启初期闸门把磁力掐死了** —— 划掉后台服务重建后：直连未认证（①不过）、
           没停采（②不过）、信标扫描没就绪 verdict=""（③不过）⇒ 磁力采样根本没开，
           碰磁铁传感器连数据都收不到，临停/手势/音效全死。补两条开闸路径：
           ④ **配了信标且信标开关开着 → 恒开**：这类用户磁力就是核心交互（解锁/上锁/
             临停三开关全靠它），磁力计 UI 档功耗极低（3.24.32 已定调"不是省电问题"）；
           ⑤ **四源蓝牙时间窗 90 秒内见过车机 → 开**：没配信标的用户在自启初期
             （断连前见过车机）也有宽限窗，窗口过了蓝牙还没认证就是真走远了，照旧停。 */
        if (try { beaconOn && bcns.isNotEmpty() } catch (_: Throwable) { false }) return true
        val seenAt = try {
            maxOf(
                com.qinl.car.pub.BleScanService.lastSeenAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastAliveAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastConnectedAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastDropAt,
            )
        } catch (_: Throwable) { 0L }
        if (seenAt > 0L && System.currentTimeMillis() - seenAt <= 90_000L) return true
        return false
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
        /* ★ 3.24.32：停采豁免也算一条开闸路径。 */
        val autoPaused = try {
            val c = appCtx
            if (c == null) false else com.qinl.car.pub.AutoPause.active(c)
        } catch (_: Throwable) { false }
        if (autoPaused) return "自动停采中（磁力保活）"
        /* ★ 3.23.91：第二条件只剩信标（CabinPresence 已退场）。 */
        if (try { beaconVerdict() == "in" } catch (_: Throwable) { false }) return "信标判在车内"
        /* ★ 3.24.37：两条新开闸路径的文案。 */
        if (try { beaconOn && bcns.isNotEmpty() } catch (_: Throwable) { false })
            return "已配信标（磁力恒采）"
        val seenAtT = try {
            maxOf(
                com.qinl.car.pub.BleScanService.lastSeenAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastAliveAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastConnectedAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastDropAt,
            )
        } catch (_: Throwable) { 0L }
        if (seenAtT > 0L && System.currentTimeMillis() - seenAtT <= 90_000L)
            return "蓝牙 90s 宽限窗内"
        return "蓝牙未认证且信标未判车内"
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
             · 3.23.92 起界面「磁力触发阈值」写的是 `MagGesture.magTrigUt`（手势阈值），
               而这里读的是另一个键 `magJump` —— 现场：设 100，日志照打 200，完全脱钩；
             · 判据只有「200ms 峰峰值」，只能抓磕碰。用户把手机**缓缓挪到磁铁旁**时
               真实增量 199 μT、200ms 峰峰值只有 4 μT ⇒ 永远不触发。
           ⇒ 现在就两条通道取大者：
             · byJump = 200ms 峰峰值 ≥ 门槛（快碰，原逻辑）；
             · byRise = 当前读数 − 慢基线 ≥ 门槛（缓进，见 [magBaseSlow]）。
           两条各自有自己的重新武装条件，互不干扰。 */
        /* ★ 3.24.58：只认一个源。旧写法 `if (u > 0f) u else magJump` 的 else 是死分支
           （magTrigUt 的 coerceIn 下限 100 ⇒ 恒 > 0），正是「设了值不生效」的直接原因。 */
        val thr = try {
            com.qinl.car.pub.MagGesture.magTrigUt().toFloat()
        } catch (_: Throwable) { 200f }
        val inst = if (hasUncal) uncalMag else uncalSmooth
        val rise = if (magBaseSlow > 0f) inst - magBaseSlow else 0f
        val byJump = magJumpUt >= thr
        val byRise = rise >= thr && inst > 0f
        val hit = maxOf(magJumpUt, rise)
        if (thr > 0f) {
            // 重新武装：**按触发通道各自回落**（3.24.32 修复磁吸支架连发）。
            //   跳变通道触发 → 等 200ms 峰峰值回落到 55% 以下；
            //   缓进通道触发 → 等增量（rise）回落到 55% 以下，或读数从触发点掉够 55%×门槛
            //   （基线「上升极慢」会自己追上来，磁铁一直贴着就不许再触发；
            //     手机拿开时读数立刻掉 ⇒ 立刻重新武装，下一次靠近照常能触发）。
            if (jumpArmedByRise) {
                if (rise < thr * JUMP_REARM_RATIO ||
                    (lastTriggerMag > 0f && inst <= lastTriggerMag - thr * JUMP_REARM_RATIO)
                ) jumpArmed = true
            } else if (magJumpUt < thr * JUMP_REARM_RATIO) {
                jumpArmed = true
            }
            if (jumpArmed && (byJump || byRise)) {
                jumpArmed = false
                /* 两通道同时命中按跳变算：快碰的回落快（几百 ms），不会把缓进的长抑制带过来。 */
                jumpArmedByRise = byRise && !byJump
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
             取消临时下车改由**解锁命中**（自动/微动/手动）、**车速 ≥ 5 km/h**、
             以及 ★ 3.24.80 起的**再碰一次磁铁**（[countChange] 入口）三条承担，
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

    /** ★ 3.24.39：磁力动作「有没有在场证据」的判定 + 原因文案（见 [countChange]）。 */
    private fun magPresenceSources(): Triple<Boolean, Boolean, Long> {
        val live = try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() } catch (_: Throwable) { false }
        val inCar = try { beaconVerdict() == "in" } catch (_: Throwable) { false }
        val seenAt = try {
            maxOf(
                com.qinl.car.pub.BleScanService.lastSeenAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastAliveAt,
                com.qinl.car.pub.bluetooth.BleDirectSession.lastConnectedAt,
            )
        } catch (_: Throwable) { 0L }
        return Triple(live, inCar, seenAt)
    }

    /** ★ 3.24.39：见 [countChange] —— 无在场证据时磁力不产生任何动作。 */
    private fun magPresenceOk(): Boolean {
        val (live, inCar, seenAt) = magPresenceSources()
        if (live || inCar) return true
        return seenAt > 0L && System.currentTimeMillis() - seenAt <= MAG_PRESENCE_MS
    }

    private fun magPresenceWhy(): String {
        val (live, inCar, seenAt) = magPresenceSources()
        if (live) return "蓝牙已直连"
        if (inCar) return "信标判在车内"
        if (seenAt <= 0L) return "本次会话从未见过车机（直连未建立、无广播、无信标）"
        return "车机已失联 ${(System.currentTimeMillis() - seenAt) / 1000}s（> ${MAG_PRESENCE_MS / 1000}s）"
    }

    /** 记一次「碰磁铁」。只有这里会进临时下车。 */
    private fun countChange(v: Float, now: Long, th: Float, via: String) {
        /* ★★★ 3.24.39（用户 2026-11-19「磁力误触发临时下车」，diag-20261119-100828）：
           **没有信号的时候，磁力不许有任何动作。**

           现场（PLATE_0001 / 3.24.37 / 10:07:33）：
             `直连=WAIT_RETRY/陈旧311s｜源=无｜帧率=0.0Hz｜RSSI=无` —— 车机已经 5 分钟没信号；
             同一时刻磁力基线在 70~190 μT（未校准 120~242）大幅漂移，缓进值漂到 207 ≥ 门槛 200
             ⇒ 被判「碰磁铁」⇒ 直接进了 10 分钟临时下车（把自动锁车全停掉）。
           人根本不在车边，这一下是**环境磁场漂移**，不是手势。

           物理前提：碰磁铁必须"人在车边"。判定层拿不出任何一条在场证据时，
           磁力读数再像也不作数 —— 宁可漏一次手势（用户再碰一下即可），
           也不能凭空进临停（它会把后面所有自动锁车拦掉）。
           「在场证据」三条任一即可（与磁力采样的开闸判据 [magGateOpen] 同源）：
             · 蓝牙直连 LIVE（连得上 = 车在射频范围）；
             · 信标判在车内（人在车里，信标是硬证据）；
             · 三源 120 秒内见过车机（lastSeenAt / lastAliveAt / lastConnectedAt）。
           ⚠ 只拦**动作**，不拦采样：磁力快照/示波器仍照常记录，标定阈值不受影响。 */
        if (!magPresenceOk()) {
            val t = System.currentTimeMillis()
            if (t - magNoLinkLogAt >= 30_000L) {
                magNoLinkLogAt = t
                AppLog.add(
                    "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}）" +
                        "→ **跳过**：${magPresenceWhy()}（无信号时不响应磁力，3.24.39）"
                )
            }
            return
        }
        if (lastJumpAt != 0L && now - lastJumpAt < JUMP_GAP_MS) {
            AppLog.add("磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT）距上次不足 ${JUMP_GAP_MS}ms，不计入次数")
            return
        }
        lastJumpAt = now
        mountMuteUntil = now + MOUNT_MUTE_AFTER_HIT_MS
        /* ★★★ 3.24.80（用户 2026-11-21：「临时下车磁铁触碰取消不了，这个你修一下」）：
           **已在临停中 ⇒ 这一下碰磁铁 = 退出临停。**

           通知栏文案从 3.24.19 起一直承诺「点右侧「结束」或**再碰一次磁铁**即可退出」，
           但代码里根本没有取消分支：每一次碰都走到下面 `enterTempAway()`，
           把剩余时间**重新刷成满格**。现场截图（20:17）：「临时下车中 · 还剩 10 分钟」，
           碰了几下还是 10 分钟 —— 不是没识别到手势，是识别到了每次都当"重新进入"。

           为什么放在手势分流之前：临停的语义是「人就在车边、车没熄火」，
           这一下磁铁的语义首先是"我回来了"，不该再顺手解/锁车（真回来了，
           后续 RSSI 上穿照样会解锁，那才是正常路径）。

           ⚠ 两条边界：
             · 只有真正取消成功（`cancelTempAway` 返回 true）才吞掉手势 ——
               模拟钩子强制临停等异常状态不改变手势行为；
             · 只在「碰磁铁开临时下车」开着时生效 —— 关掉它就是纯磁力手势
               （碰磁铁该解锁，解锁成功后 [com.qinl.car.pub.BleScanService] 会自动撤临停）。 */
        if (magTempOn && tempAwayActive()) {
            val left = leftSecNow()
            if (cancelTempAway("再碰一次磁铁（$via）")) {
                markScopeEvent(1)
                AppLog.add(
                    "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}）" +
                        "→ **退出「临时下车」**（原剩 ${left}s，3.24.80）"
                )
                return
            }
        }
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
               所以这里不会出现"两个都要干"的歧义 —— 走到这里就说明用户选的是手势。
               ★★★ 3.26.52（用户 2026-11-25「磁力临时下车和磁力解锁上锁取消信标限制」）：
               **车内外判定加 0x23 实时状态机作为独立源**（与 BleScanService.magPulseTrigger
               同步改，防双触发判定不一致）：
                 · 车内 = 信标判 in **或** CarStateGate.cabinVerdict()==1 ⇒ 按「临时下车」处理；
                 · 0x23 明确判**车外**（==2）⇒ 手势直接接管，不被信标「无结论」卡住；
                 · 0x23 也判不出（==0）→ 保持信标原判定不变。 */
            val cabin23 = try { CarStateGate.cabinVerdict() } catch (_: Throwable) { 0 }
            /* ★ 3.26.73：信标优先，其次蓝牙车况 —— 不再把两源 OR 在一起
               （信标明确说车外时，0x23 的旧「车内」粘滞态不能把它翻回来）。 */
            val vp = try { cabinVerdictPriority() } catch (_: Throwable) { "" }
            val bcnIn = try {
                CabinPresence.isInterceptOn() && vp == "in"
            } catch (_: Throwable) { false }
            if (!bcnIn) {
                val bcnUncertain = try {
                    vp == "" && CabinPresence.isInterceptOn() && hasBeacons()
                } catch (_: Throwable) { false }
                if (bcnUncertain && magTempOn) {
                    AppLog.add(
                        "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}）" +
                            "→ 信标暂无结论（扫描未就绪）→ 按「临时下车」处理（安全动作优先，3.24.37）"
                    )
                } else {
                    markScopeEvent(1)
                    val why = try {
                        when {
                            vp == "out" && cabin23 == 2 -> "0x23 实时帧判在车外（${CarStateGate.cabinWhy}）"
                            beaconVerdict() == "out" -> "信标判在车外"
                            !CabinPresence.isInterceptOn() -> "车内外拦截已关"
                            !hasBeacons() -> "没配信标"
                            else -> "信标无结论（碰磁铁临时下车未开 → 手势接管）"
                        }
                    } catch (_: Throwable) { "判不出" }
                    AppLog.add(
                        "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}）" +
                            "→ 由「磁力手势」接管（$why），不进入临时下车"
                    )
                    return
                }
            } else {
                val srcTxt = try {
                    if (beaconVerdict() == "in") "信标判在车内"
                    else "0x23 实时帧判在车内（${CarStateGate.cabinWhy}）"
                } catch (_: Throwable) { "车内外判定=车内" }
                AppLog.add(
                    "磁力测试 ▶ 碰磁铁（${via} ${v.toInt()} μT ≥ 门槛 ${th.toInt()}）" +
                        "→ $srcTxt，手势让开 → 按「临时下车」处理"
                )
            }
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
                "｜吸附门槛 " + (if (dirGe) "≥" else "≤") + magDelta.toInt() + "（不参与判定）" + "（不参与判定，判定看「碰磁铁门槛」）" +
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
            jpHead = 0; jpN = 0; magJumpUt = 0f; jumpArmed = true; jumpArmedByRise = false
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

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.57（用户「点击示波器判定框 做一个车内车外测试界面
         如果我们默认的识别方式有问题 就让用户自己判定」）：
       车内车外测试页（InCarTestActivity）的证据出口 —— 只读，无副作用。
       ══════════════════════════════════════════════════════════════════════ */

    /**
     * 磁力一行话证据（与 [magSnapshot] 同源，去掉节流）—— 测试页直接显示。
     * 采样没开时返回停止原因（[magStopCode]），页面照样有得看。
     */
    fun magEvidenceLine(): String {
        if (!magListening) return "磁力：未在采样（" + magStopCode() + "）"
        if (!hasUncal && smoothMag <= 1f) return "磁力：无读数"
        val hit = if (hasUncal) uncalMag else uncalSmooth
        return "磁力 ▶ 未校准 " + uncalSmooth.toInt() + " μT（瞬时 " + hit.toInt() + "）" +
            "｜200ms 跳变 " + magJumpUt.toInt() + " μT" +
            "｜缓进 " + (if (magBaseSlow > 0f) hit - magBaseSlow else 0f).toInt() + " μT" +
            "（基线 " + magBaseSlow.toInt() + "）" +
            "｜校准 " + smoothMag.toInt() + " μT｜bias " + biasMag.toInt() + " μT" +
            "｜车外态 " + magBase.toInt() + "｜吸附态 " + mountUt.toInt() +
            "｜吸附门槛 " + (if (dirGe) "≥" else "≤") + magDelta.toInt() + "（不参与判定）" +
            "｜碰磁铁门槛 " + magJump.toInt() +
            "｜" + (if (isMounted) "已吸附" else "未吸附") +
            (if (hasUncal) "" else "｜⚠本机无未校准通道，判据已退回校准值")
    }

    /**
     * 信标逐台证据行 —— **每颗配置的信标都出**（命中与否都显示），
     * 页面上「判到没有、读数多少、门槛多少」一眼可见。
     * 行格式：`[车内·抑制] 名称(MAC尾) 当前=-58 均值=-61 门槛=-70 帧=12`
     */
    fun beaconEvidenceLines(): List<String> {
        if (bcns.isEmpty()) return listOf("信标：未配置（判据只剩 0x23 车况帧一路）")
        val now = System.currentTimeMillis()
        val out = ArrayList<String>(bcns.size)
        for (b in bcns) {
            val r = rssiOf(b)
            val avg = try { bcnAvgOf(b.mac, now) } catch (_: Throwable) { null }
            val roleTag = when {
                b.mode == "boost" -> "车外·增强"
                b.role == "in" -> "车内·抑制"
                else -> "车外·命中"
            }
            out.add(
                "[$roleTag] " +
                    (if (b.name.isNotBlank()) b.name + "(" else "(") +
                    (if (b.mac.length >= 5) b.mac.takeLast(5) else b.mac) + ")" +
                    " 当前=" + (r?.toString() ?: "收不到") +
                    " 均值=" + (avg?.toString() ?: "—") +
                    (if (b.mode == "sup") " 门槛=${b.rssi}" else "") +
                    " 帧=" + bcnAvgFrames(b.mac)
            )
        }
        return out
    }

    /** 采点落盘键（cabin_truth_marks = JSONArray，最新在前，cap 12）。 */
    private const val K_TRUTH_MARKS = "cabin_truth_marks"

    /**
     * 用户手工标定：「我此刻就在车内 / 车外」。把**当下的全部证据**打上真人标签落盘 ——
     * 默认识别不可信时，这些点就是对照真相，将来调门槛/查误判全靠它。
     * 只记证据、不改任何判定参数（改门槛仍是设置页手填那条路）。
     */
    fun markCabinTruth(inCar: Boolean): String {
        val c23 = try { CarStateGate.cabinVerdict() } catch (_: Throwable) { 0 }
        val why = try { CarStateGate.cabinWhy } catch (_: Throwable) { "" }
        val best = bcnHits().firstOrNull()
        val cur = inCarStateCode()
        val o = JSONObject()
        o.put("t", System.currentTimeMillis())
        o.put("side", if (inCar) "in" else "out")
        o.put("mag", magNowUt())
        o.put("bcnVerdict", beaconVerdict())
        o.put(
            "bcnBest",
            if (best != null) best.first.name.ifBlank { best.first.mac.takeLast(5) } + "=" + best.second else ""
        )
        o.put("c23", c23)
        o.put("c23Why", why)
        o.put("auto", cur)
        val arr = try {
            val s = prefs?.getString(K_TRUTH_MARKS, null)
            if (s != null) JSONArray(s) else JSONArray()
        } catch (_: Throwable) {
            JSONArray()
        }
        val newArr = JSONArray()
        newArr.put(o)
        for (i in 0 until minOf(arr.length(), 11)) newArr.put(arr.get(i))
        try { prefs?.edit()?.putString(K_TRUTH_MARKS, newArr.toString())?.apply() } catch (_: Throwable) {}
        val line = "车内车外标定 ▶ 用户判定=" + (if (inCar) "车内" else "车外") +
            "｜App 判定=" + when (cur) {
                "in" -> "车内"; "out" -> "车外"; else -> "判不出"
            } +
            "｜0x23=" + when (c23) { 1 -> "车内"; 2 -> "车外"; else -> "未知" } + (if (why.isNotBlank()) "（$why）" else "") +
            "｜信标=" + (if (beaconVerdict().isNotBlank()) beaconVerdict() else "无") +
            "｜磁力=" + magNowUt() + " μT"
        AppLog.add(line)
        return line
    }

    /** 测试页读标定记录（最新在前，每条一行话）。 */
    fun truthMarks(): List<String> {
        val arr = try {
            val s = prefs?.getString(K_TRUTH_MARKS, null)
            if (s != null) JSONArray(s) else JSONArray()
        } catch (_: Throwable) {
            return emptyList()
        }
        val out = ArrayList<String>(arr.length())
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                fmt.format(java.util.Date(o.optLong("t"))) +
                    "｜用户=" + (if (o.optString("side") == "in") "车内" else "车外") +
                    "｜App=" + when (o.optString("auto")) {
                        "in" -> "车内"; "out" -> "车外"; else -> "判不出"
                    } +
                    "｜0x23=" + when (o.optInt("c23")) { 1 -> "车内"; 2 -> "车外"; else -> "未知" } +
                    "｜信标=" + (if (o.optString("bcnVerdict").isNotBlank()) o.optString("bcnVerdict") else "无") +
                    (if (o.optString("bcnBest").isNotBlank()) "（最强 " + o.optString("bcnBest") + "）" else "") +
                    "｜磁力=" + o.optInt("mag") + " μT"
            )
        }
        return out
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
        /* ★ sim 虚拟信号（模拟器巡检专用，默认 -1 不干预，见 [SimHooks]）。 */
        when (SimHooks.inCarNow()) {
            1 -> return true
            0 -> return false
        }
        /* ★★★ 3.26.29（用户 2026-11-24「车内外拦截那个按钮。现在也可以加入车况判断的
           车内外数据了」）：**「车内外拦截」开关现在同时管两个来源** ——
             · 信标（用户贴的那个，3.23.91 起是唯一来源）；
             · 车况帧（0x23：踩刹车 ⇒ 车内；P/N + 主驾门开 ⇒ 车外）。
           开关关掉 ⇒ 两个来源照判照显示，但不拿它们拦任何动作。 */
        return try {
            CabinPresence.isInterceptOn() && inCarStateCode() == "in"
        } catch (_: Throwable) { false }
    }

    /** 「为什么判在车内」的人话 —— 只给日志 / 诊断用。 */
    fun inCarWhy(): String {
        /* ★ 3.26.73：先看信标（优先），信标有结论时车况帧不参与。 */
        val b = try { beaconVerdict() } catch (_: Throwable) { "" }
        if (b == "in") {
            if (!CabinPresence.isInterceptOn()) {
                return "信标判在车内，但「车内外拦截」已关闭 → 不拦任何动作"
            }
            val h = try { bcnHits().firstOrNull { it.first.role == "in" } } catch (_: Throwable) { null }
            val nm = h?.let { x -> x.first.name.ifBlank { AppLog.maskId(x.first.mac) } } ?: "信标"
            return "信标判在车内（$nm ${h?.second ?: 0} dBm）"
        }
        val c = try { CarStateGate.cabinVerdict() } catch (_: Throwable) { 0 }
        if (c == 1) {
            if (!CabinPresence.isInterceptOn()) {
                return "车况帧判在车内（${CarStateGate.cabinWhy}），但「车内外拦截」已关闭 → 不拦任何动作"
            }
            if (b == "out") return "信标判在车外 → 不采用车况帧的车内结论"
            return "车况帧判在车内（${CarStateGate.cabinWhy}）"
        }
        return ""
    }

    fun suppressUnlockNow(): Boolean = inCarNow()

    /**
     * ★ 3.23.9：锁车方向 = 车内判定 **或**「临时下车」窗口内（磁力碰一下 / 手动开启）。
     * ★ 3.23.10：车内判定已包含信标 + 磁力自学（见 [inCarNow]）。
     */
    fun suppressLockNow(): Boolean = inCarNow() || tempAwayActive()

    // ───────────────────────────── 临时下车 ─────────────────────────────

    fun tempAwayActive(): Boolean {
        /* ★ sim 虚拟信号（磁力临时下车窗口，默认 -1 不干预，见 [SimHooks]）。 */
        when (SimHooks.tempAway()) {
            1 -> return true
            0 -> return false
        }
        val u = tempUntil
        if (u <= 0L) return false
        if (SystemClock.elapsedRealtime() >= u) {
            tempUntil = 0L
            tempBy = ""
            /* ★ 3.24.19：**自然到期**是用户最需要知道的一种结束 ——
               他可能以为"还能再停一会儿"。这里只跑一次（上面已清零）。 */
            try { AppLog.add("临时下车 ▶ 已到期（自动恢复自动上锁与采集）") } catch (_: Throwable) {}
            markScopeEvent(16)
            endTempAwayNotify("已到期")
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
        /* ★ 3.24.19：通知栏 + 自定义提示音（每次进入都响，不看 3 秒日志去重） */
        notifyTempAway(entering = true)
    }

    fun setTempAway(minutes: Int, by: String = "manual"): String {
        if (minutes <= 0) {
            tempUntil = 0L
            tempBy = ""
            jumps = 0
            markScopeEvent(16)
            AppLog.add("临时下车 ▶ 已清除（手动）")
            endTempAwayNotify("手动结束")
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
        endTempAwayNotify(by)
        return true
    }

    /* ═══════════ 3.24.19：通知栏 + 自定义音效 ═══════════
       三个入口共用：进入 / 结束（取消·清除·到期）。
       通知与音效**各自独立**：通知看 [tempNotifyOn]，音效看全局静音 + 是否配了自定义音。 */

    /** 前端「通知栏提醒」开关。关掉立刻撤掉常驻通知；开回来时若还在窗口内就补发。 */
    fun setTempNotify(on: Boolean) {
        tempNotifyOn = on
        try { prefs?.edit()?.putBoolean(K_TEMP_NOTIFY, on)?.apply() } catch (_: Throwable) {}
        val c = appCtx ?: return
        if (!on) {
            TempAwayNotify.dismiss(c)
        } else if (tempAwayActive()) {
            TempAwayNotify.show(c, leftSecNow(), tempBy)
        }
    }

    /** 剩余秒数（0 = 没开）。给 BleScanService 的 30s 核查刷新通知用。 */
    fun leftSecNow(): Long {
        val u = tempUntil
        if (u <= 0L) return 0L
        return ((u - SystemClock.elapsedRealtime()) / 1000L).coerceAtLeast(0L)
    }

    /** BleScanService 每 30 秒核查时顺带把「还剩 N 分钟」刷新一次。 */
    fun refreshTempNotify() {
        val c = appCtx ?: return
        if (!tempNotifyOn) return
        if (!tempAwayActive()) { TempAwayNotify.dismiss(c); return }
        TempAwayNotify.show(c, leftSecNow(), tempBy)
    }

    private fun notifyTempAway(entering: Boolean) {
        val c = appCtx
        if (c != null && tempNotifyOn && entering) {
            try { TempAwayNotify.show(c, leftSecNow(), tempBy) } catch (_: Throwable) {}
        }
        if (c != null) {
            try { ActionFeedback.playTempAway(c) } catch (_: Throwable) {}
        }
    }

    private fun endTempAwayNotify(reason: String) {
        val c = appCtx
        if (c != null && tempNotifyOn) {
            try { TempAwayNotify.ended(c, reason) } catch (_: Throwable) {}
        } else if (c != null) {
            try { TempAwayNotify.dismiss(c) } catch (_: Throwable) {}
        }
        if (c != null) {
            try { ActionFeedback.playTempAway(c) } catch (_: Throwable) {}
        }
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
        val wasOn = beaconOn
        beaconOn = on
        sp()?.edit()?.putBoolean(K_BEACON_ON, on)?.apply()
        /* ★★★ 3.24.36（用户 2026-11-18「我把这三个按钮都打开之后 关闭信标，这三个按钮
           它就是常开的了，需要我手动关。应该自动恢复上一次用户互斥的配置按钮状态」）：
           信标可用性翻转时快照/恢复磁力手势三开关。
             · 信标期（beacon_on=true 且已配信标）：磁力解/锁 + 临时下车可并存（按信标分流）；
             · 关掉信标 → 分流消失 → **自动恢复上次无信标期的配置**（互斥配置）；
             · 重新开启 → 把当前（无信标期）配置存档，供下次关闭时恢复。
           快照不存在（从没在无信标期用过）时按既有互斥规则收敛：
           磁力解/锁开着就自动关掉「碰磁铁进临时下车」（与 magExclusiveToGesture 同语义）。 */
        if (hasBeacons()) {
            if (wasOn && !on) gestureExclusiveRestore("信标已关闭")
            else if (!wasOn && on) gestureSnapshotSave("信标已开启")
        }
        reconcileEnabled()
        syncBeaconScan()
    }

    /** 磁力手势三开关的快照/恢复（3.24.36）。快照落 qinl_incar_probe，开关本体仍在各自模块。 */
    private fun gestureSnapshotSave(tag: String) {
        val e = sp()?.edit() ?: return
        e.putBoolean("gsnap_mag_u", runCatching { MagGesture.magTriggerUnlock() }.getOrDefault(false))
        e.putBoolean("gsnap_mag_l", runCatching { MagGesture.magTriggerLock() }.getOrDefault(false))
        e.putBoolean("gsnap_temp", magTempOn)
        e.putBoolean("gsnap_has", true)
        e.apply()
        AppLog.add(
            tag + " ▶ 已存档磁力手势配置（磁力解锁=" +
                (if (runCatching { MagGesture.magTriggerUnlock() }.getOrDefault(false)) "开" else "关") +
                " 磁力上锁=" + (if (runCatching { MagGesture.magTriggerLock() }.getOrDefault(false)) "开" else "关") +
                " 临时下车=" + (if (magTempOn) "开" else "关") + "）—— 关信标时自动恢复"
        )
    }

    private fun gestureExclusiveRestore(tag: String) {
        val sp = sp() ?: return
        if (!sp.getBoolean("gsnap_has", false)) {
            /* 没有存档：按既有互斥规则收敛 —— 磁力解/锁任一开着就关临停（磁力手势优先，
               与 WebBridge.magExclusiveToGesture 完全同语义），用户手上的开关不会被静默全灭。 */
            val u = runCatching { MagGesture.magTriggerUnlock() }.getOrDefault(false)
            val l = runCatching { MagGesture.magTriggerLock() }.getOrDefault(false)
            if ((u || l) && magTempOn) {
                setMagTempOn(false)
                AppLog.add("$tag ▶ 无上次存档，按互斥规则自动关闭「碰磁铁进临时下车」（磁力解/锁优先）")
            } else {
                AppLog.add("$tag ▶ 无上次存档，三开关当前无互斥冲突，保持不动")
            }
            return
        }
        val u = sp.getBoolean("gsnap_mag_u", false)
        val l = sp.getBoolean("gsnap_mag_l", false)
        val t = sp.getBoolean("gsnap_temp", false)
        runCatching { if (MagGesture.magTriggerUnlock() != u) MagGesture.setMagTriggerUnlock(u) }
        runCatching { if (MagGesture.magTriggerLock() != l) MagGesture.setMagTriggerLock(l) }
        if (magTempOn != t) setMagTempOn(t)
        AppLog.add(
            "$tag ▶ 已恢复上次互斥配置（磁力解锁=" + (if (u) "开" else "关") +
                " 磁力上锁=" + (if (l) "开" else "关") +
                " 临时下车=" + (if (t) "开" else "关") + "）"
        )
        runCatching { refreshPulseConfig() }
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
        jumpArmedByRise = false
        mountMuteUntil = 0L
    }

    /**
     * ★★★ 3.23.92：**跳变门槛**，不是电平门槛。
     *   范围收到 100~3000 —— 200 是默认；低于 100 会被"转手机"的噪声骗
     *   （人手转 90° 的极限约 90 μT），高于 3000 连用力磕碰都够不到
     *   （实测磕碰跳变 800~2000）。
     */
    fun setMagJump(v: Float) {
        /* ★ 3.24.58：写进唯一的那把尺子（`car_bt_mag_trig_ut_delta`），
           和「磁力触发阈值」输入框同一个 key —— 两个框改哪个都生效。 */
        com.qinl.car.pub.MagGesture.setMagTrigUt(v.toInt())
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
        o.put("magTrigUnlock", runCatching { MagGesture.magTriggerUnlock() }.getOrDefault(false))
        o.put("magTrigLock", runCatching { MagGesture.magTriggerLock() }.getOrDefault(false))
        o.put("magTrigUt", runCatching { MagGesture.magTrigUt() }.getOrDefault(1000))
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
        /* ★★★ 3.24.62：手动扫描的「有没有真的在收包」。
           旧版界面上「扫描没跑起来」和「跑起来了但设备没在发」都是空列表，
           用户和我们都只能猜。这三个数一摆，立刻分得清：
             scanFrames=0        → 扫描/权限/系统压制（换位置、重开蓝牙）
             scanFrames>0, scanIb=0 → 扫描正常，是设备没在发（没插电 / 广播间隔太长 / 功率太低） */
        o.put("scanFrames", scanFrames)
        o.put("scanDevs", devs.size)
        o.put("scanIb", runCatching { devs.values.count { it.ibUuid.isNotEmpty() } }.getOrDefault(0))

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
            /* ★ 3.24.62：iBeacon 身份 —— 列表里直接标出来，用户一眼认出自己那台。 */
            e.put("ib", d.ibUuid)
            e.put("ibMajor", d.ibMajor)
            e.put("ibMinor", d.ibMinor)
            e.put("ibTx", d.ibTx)
            e.put("mfr", d.mfrIds)
            /* ★ 3.24.83：这个名字是不是"连上去从芯片里读出来的"（而不是广播带的）。
               界面据此标一句，用户就知道为什么广播里没名字也能显示。 */
            e.put("nameGatt", runCatching { gattNames.containsKey(d.mac.uppercase()) }.getOrDefault(false))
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
                .put("magTrigUnlock", runCatching { MagGesture.magTriggerUnlock() }.getOrDefault(false))
                .put("magTrigLock", runCatching { MagGesture.magTriggerLock() }.getOrDefault(false))
                .put("magTrigUt", runCatching { MagGesture.magTrigUt() }.getOrDefault(1000))
                .put("beacons", org.json.JSONArray())
                .put("list", org.json.JSONArray())
                .toString()
        } catch (_: Throwable) {
            "{\"ok\":1,\"degraded\":\"status\",\"beacons\":[],\"list\":[]}"
        }
    }
    }
}
