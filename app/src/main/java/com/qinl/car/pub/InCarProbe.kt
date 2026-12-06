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
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * ★★★ 3.22.18（用户 2026-11-12）「做个测试界面 蓝牙信标测试 单纯扫描 判断 磁力检测
 *   都加车内外判据 判据数据自己填 车内抑制自动功能 临时下车 3次磁力变化开启 时长自定义分钟」
 *
 * 这是一个**纯测试探针**：只做探测与判定，不参与车控、不改任何既有链路。
 * 目的是先量出「信标 RSSI」和「磁场强度」到底能不能把车内/车外分开，
 * 数据够了再决定要不要把它接进正式判据。
 *
 * ★★★ 3.26.99（用户 2026-11-27「删除磁力所有相关代码」）：磁力采样/判据/手势/
 *   示波器**全部删除**，只剩信标一路。
 *
 * 两条独立能力：
 *   ① 蓝牙信标：`BluetoothLeScanner` **只扫不连**（不占 GATT 槽、不握手、不发帧），
 *      维护一张 MAC→最近 RSSI 的活表；用户点一个当信标，手填 RSSI 门槛。
 *   ② 融合：信标 + 蓝牙车况（0x23/0x32/0x36）各自出结论，按标定页选的顺序合成。
 *
 * 两个出口：
 *   · 判在车内 ⇒ 抑制自动解锁 / 自动锁车（[suppressUnlockNow] / [suppressLockNow]）
 *   · 临时下车 ⇒ 手动开启 X 分钟，期间**只拦锁车**（[tempAwayActive]）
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
    /** ★ 3.23.10：多信标列表（JSON 数组，见 [Bcn]）。 */
    private const val K_BEACONS = "beacons"
    private const val K_FUSION_AND = "fusion_and"
    private const val K_JUMPS_NEED = "jumps_need"
    private const val K_TEMP_MIN = "temp_min"
    /** ★ 3.24.19：临时下车是否发通知栏提醒（默认开）。 */
    private const val K_TEMP_NOTIFY = "temp_notify"
    /**
     * ★ 3.26.115：临时下车的**截止时刻（壁钟 epoch ms）**。
     *
     * 为什么落盘：窗口原来只在内存里，进程被系统收掉就静默消失 ——
     * 用户设了 60 分钟、走开 20 分钟，车突然自己锁了；通知栏却还挂着「临时下车中」。
     * 现在开机/进程重建后按壁钟恢复剩余时间；到点才恢复自动锁车。
     */
    private const val K_TEMP_UNTIL = "temp_until_wall"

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
     * ⚠ 车内抑制那条（[bcnHits]）见 [BCN_JUDGE_FRESH_MS]，3.26.120 起也放宽到 8 秒。
     */
    private const val BCN_OUT_FRESH_MS = 8_000L

    /**
     * ★★★ 3.26.120（QL-20261205-001「坐在车内有信标，但频繁锁车解锁」）：
     *   **车内抑制判据：3 秒内正常判；3~8 秒的陈旧帧必须比门槛更强才认。**
     *
     * 现场实证：信标 sunjing-U8 正常广播，但手机的信标扫描会间歇性零投递
     * （App 自己的日志：「217s 没有收到广播」「90 秒零回调」）。3 秒窗口一旦落进
     * 空档就判不出车内 → 自动锁车。现场 13:10:25~13:14:22 连拦 14 次，
     * 13:14:39 / 13:16:08 / 13:17:37 / 13:19:14 漏拦 4 次。
     *
     * ⚠ 不能简单把窗口拉到 8 秒就完事：人下车走远后，陈旧帧还是 -55，
     *   8 秒内继续判「车内」⇒ 锁车被推迟 8 秒，人已经走到蓝牙断开的位置。
     *
     * ⇒ 分级：新鲜帧（≤3 秒）按用户门槛判；陈旧帧（3~8 秒）**要求再强 5dB**。
     *   物理依据：人在车内时读数通常在 -45 ~ -62，衰减 5dB 仍过线；
     *   人一旦下车走远，读数必然掉到门槛（-70）以下，陈旧与否都判不出 ⇒ 不延迟锁车。
     */
    private const val BCN_JUDGE_FRESH_MS = 8_000L

    /** 陈旧帧（超过 [BEACON_FRESH_MS]）判车内必须在门槛之上再强这么多 dB。 */
    private const val BCN_STALE_MARGIN_DB = 5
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

    // ───────────────────────────── 参数（内存 + 落盘） ─────────────────────────────

    @Volatile var enabled: Boolean = false
        private set
    @Volatile var beaconOn: Boolean = true
        private set
    @Volatile var beaconMac: String = ""
        private set
    /** 信标设备表条目存活时长（超时视为陈旧）。 */
    private const val LIST_TTL_MS = 60_000L
    private const val MAX_LIST = 40

    @Volatile var beaconName: String = ""
        private set
    @Volatile var beaconRssi: Int = -70
        private set
    @Volatile var tempMinutes: Int = 10
        private set

    // ── 3.23.10 多信标 ──
    /** 多信标列表（车内/车外 × 抑制/增强）。 */
    @Volatile private var bcns: List<Bcn> = emptyList()

    /** 是否已配过信标（任意一条）。 */
    fun hasBeacons(): Boolean = bcns.isNotEmpty()

    // ───────────────────────────── 运行时状态 ─────────────────────────────

    private var appCtx: Context? = null
    private var prefs: SharedPreferences? = null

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

        /** 2 秒窗里还剩几帧；传 now 时顺带把过期帧修剪掉（诊断显示用）。 */
        @Synchronized
        fun frames(now: Long = 0L): Int {
            if (now > 0L) {
                var i = 0
                while (i < ts.size && now - ts[i] > BCN_AVG_SPAN_MS) i++
                if (i > 0) { ts.subList(0, i).clear(); vs.subList(0, i).clear() }
            }
            return vs.size
        }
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

    /**
     * 诊断用：这台信标**当前所有活的广播地址**里，平均窗加起来有几帧。
     *
     * ★★★ 3.26.116（现场：`[车外·增强] BYD_BLE5 …… 当前=-61 帧=0`）：
     *   车机 5 个发射器各自用不同的随机地址（RPA 轮换），绑定只存了其中一路；
     *   拿绑定 MAC 去数帧 ⇒ 那一路恰好没收到就是一排 0，看着像「一帧没收到」，读数却正常。
     *   有真身 ⇒ 按真身把活地址的帧数加总；没有真身（ESP32 固定地址）行为与旧版一致。
     */
    fun bcnAvgFrames(b: Bcn): Int = try {
        val ident = identityOf(b)
        if (ident.isEmpty()) {
            bcnAvgFrames(b.mac)
        } else {
            val now = SystemClock.elapsedRealtime()
            var n = 0
            for (d in devs.values) {
                if (!d.identity.equals(ident, ignoreCase = true)) continue
                if (now - d.at > BEACON_FRESH_MS) continue
                n += bcnAvgWins[d.mac.uppercase()]?.frames(now) ?: 0
            }
            n
        }
    } catch (_: Throwable) { 0 }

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

    /** 临时下车截止时刻（elapsedRealtime）。 */
    @Volatile private var tempUntil = 0L
    /** 临时下车是谁触发的：manual=界面手动。 */
    @Volatile private var tempBy = ""
    /** ★ 3.24.19：临时下车是否发通知栏提醒（设置页开关，落 SP）。 */
    @Volatile var tempNotifyOn = true
        private set
    /** 临时下车进入日志的限频（3 秒去重）。 */
    private var lastTempLogAt = 0L

    /**
     * ★ 3.26.115：窗口内的通知刷新节拍（30 秒一次）。
     *
     * 原来只在「进入」那一刻算一次剩余分钟，设 60 分钟就一直显示「还剩 60 分钟」。
     * 这里只刷常驻通知，不碰判定；窗口结束会 removeCallbacks。
     */
    private val tempTickHandler: android.os.Handler by lazy {
        android.os.Handler(android.os.Looper.getMainLooper())
    }
    private val tempTick = object : Runnable {
        override fun run() {
            val c = appCtx ?: return
            if (!tempAwayActive()) return
            if (tempNotifyOn) runCatching { TempAwayNotify.show(c, leftSecNow()) }
            tempTickHandler.postDelayed(this, 30_000L)
        }
    }
    private fun startTempTick() {
        runCatching {
            tempTickHandler.removeCallbacks(tempTick)
            tempTickHandler.postDelayed(tempTick, 30_000L)
        }
    }
    private fun stopTempTick() {
        runCatching { tempTickHandler.removeCallbacks(tempTick) }
    }

    /** 窗口开/关后让桌面卡片立刻跟上（原来只有卡片自己点才重绘）。 */
    private fun refreshWidget() {
        val c = appCtx ?: return
        runCatching { com.qinl.car.pub.widget.CarWidgetProvider.updateAll(c) }
    }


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
        tempNotifyOn = p.getBoolean(K_TEMP_NOTIFY, true)
        tempMinutes = p.getInt(K_TEMP_MIN, 10).coerceIn(1, 60)
        /* ★ 3.26.115：恢复进程重建/重启前的临停窗口（按壁钟算剩余）。
           只剩不到 1 秒的视为已过期，顺手把落盘键清掉。 */
        runCatching {
            val wallUntil = p.getLong(K_TEMP_UNTIL, 0L)
            if (wallUntil > 0L) {
                val left = wallUntil - System.currentTimeMillis()
                if (left > 0L) {
                    tempUntil = SystemClock.elapsedRealtime() + left
                    tempBy = "manual"
                    if (tempNotifyOn) TempAwayNotify.show(c, left / 1000L)
                    startTempTick()
                    AppLog.add("临时下车 ▶ 已恢复（进程重建，剩 ${(left / 1000L) / 60} 分钟）")
                } else {
                    p.edit().remove(K_TEMP_UNTIL).apply()
                    TempAwayNotify.dismiss(c)
                }
            }
        }
        bcns = parseBcns(p.getString(K_BEACONS, "") ?: "")
        /* ★ 3.24.83：把 GATT 读到的名字读回内存（列表里直接显示，不依赖广播带名）。 */
        runCatching { loadGattNames() }
        /* ★ 3.23.28：配过信标且开关开着 ⇒ 拉起常驻信标扫描。 */
        runCatching { syncBeaconScan() }
        /* ★ 3.23.28：`enabled` 只是派生量（信标配置推导），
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
            /* 任意一包都算"扫描活着"（用于零回调看门狗 + 心跳计数）。 */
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
           车内判定 / 增强信标采样全线哑火。
           但信标扫描服务的是**另一个功能域**，不是车钥匙采集 ——
           只要信标功能在用，停采期间扫描必须保持正常。
           注意豁免只给**自动停采**：用户手动总开关（真停一切）时不豁免，
           关了总开关信标扫描照旧 60 秒后停（与「关直接停后台所有动作」定案一致）。

           ★★★ 3.24.67（用户 2026-11-20「不影响灵敏度的情况下怎么省电」）：
           **撤销 3.24.32 的 autoPaused 豁免 —— 它不是「保持功能」，是「整夜开一条满速射频」。**
             · 休眠的三个触发条件本身就是最可靠的「人车分离」证据：
                 WiFi 连着家里/公司、定时夜间时段、充电中 —— 人必然不在车边；
             · 休眠期信标扫描服务（车内判定）本来就不该响应，
               不是「功能失效」，是「不该工作的时段不工作」；
             · 恢复是自动的、而且很快：条件解除 → exitIdleMode → ensureScanAlive
               → 本函数立刻重开扫描（BleScanService.exitIdleMode 内 3429 行）。
               人从 WiFi 覆盖区走到车边要几十秒，完全够。
           ⚠ 只摘掉 autoPaused 一条：`justMoved`（刚动过 60s）**保留** ——
             人一动就说明可能正走向车，扫描必须先开起来，不等条件解除。
           ⚠ 3.26.99：磁力采样整体删除，这里只剩信标扫描。 */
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
               `bgScanning` 会永远停在 true。15 秒一帧都没有就重建一次（3.26.120 起；原 90 秒，见下方 1249 行）。 */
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
                /* ★★★ 3.26.120（QL-20261205-001）：**死线 90 秒 → 15 秒。**
                   现场 diag-20261205-132543：13:14:23 起信标扫描进入「注册在、零投递」，
                   直到 13:15:28 才被事件触发重建 —— 中间 65 秒。
                   13:14:39、13:16:08、13:17:37、13:19:14 四次自动锁车全部落在这种窗口里：
                   判据拿不到帧 ⇒ 判不出车内 ⇒ 锁车。
                   信标广播间隔 100~500ms，全量扫之下附近任何设备都会刷 bgLastAt，
                   15 秒一帧都没有只可能是注册被系统掐了，没必要干等 90 秒。
                   重建节流仍是 20 秒一次（下面 bgLastZeroGiveUpAt），配额可忽略。 */
                if (last > 0L && now - last > 15_000L) {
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
                            "信标后台扫描 ▶ 15 秒零回调（第 ${bgZeroRounds} 次）→ 立即重建（20 秒最快一拍）"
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
                   （见 `BleScanService.kt:3973` 那段注释）：BALANCED 占空比太低
                   （扫 2 秒停 3 秒），小米 HyperOS 上再叠一层省电压制，
                   稀疏广播经常一个窗口都撞不上，表现就是"注册成功、零回调"。
                   车钥匙那边最后也是靠 LOW_LATENCY 解决的，信标参照同一结论。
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
           都不命中        → 判不出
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

    /**
     * ★ 3.26.120：判据用的「读数 + 这一帧有多旧」。
     *
     * [rssiOf] 只回强度，判不出「这帧是刚到的还是 7 秒前的陈货」——
     * 而车内抑制现在要按帧龄分级（陈旧帧要求更强），所以必须把 age 一起带出来。
     * identity 非空时跨地址取**最强那一路**的帧龄（和 [rssiOf] 同口径）。
     */
    private fun rssiAgeOf(b: Bcn, freshMs: Long): Pair<Int, Long>? {
        val now = SystemClock.elapsedRealtime()
        val ident = identityOf(b)
        if (ident.isEmpty()) {
            val d = devs[b.mac.uppercase()] ?: return null
            val age = now - d.at
            if (age > freshMs) return null
            return (bcnAvgOf(d.mac, now) ?: d.rssi) to age
        }
        var best: Int? = null
        var bestAt = 0L
        for (d in devs.values) {
            if (!d.identity.equals(ident, ignoreCase = true)) continue
            val age = now - d.at
            if (age > freshMs) continue
            val v = bcnAvgOf(d.mac, now) ?: d.rssi
            val cur = best
            if (cur == null || v > cur) { best = v; bestAt = d.at }
        }
        val bb = best ?: return null
        return bb to (now - bestAt)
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
            /* ★ 3.26.120：分级口径 —— 新鲜帧按门槛判；陈旧帧（3~8s）要求更强度。
               见 [BCN_JUDGE_FRESH_MS] / [BCN_STALE_MARGIN_DB]。 */
            val hit = rssiAgeOf(b, BCN_JUDGE_FRESH_MS) ?: continue
            val r = hit.first
            val need = if (hit.second > BEACON_FRESH_MS) b.rssi - BCN_STALE_MARGIN_DB else b.rssi
            if (r >= need) out.add(b to r)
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
        /* ★ 3.26.114：用带证据有效期的结论 —— 0x23 断流后不再拿几十秒前的「车内」拦动作
           （工单 QL-20261130-006：那一帧已经 415 秒）。 */
        val c = try {
            when (CarStateGate.cabinVerdictLive()) {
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

    /**
     * 信标逐台证据行 —— **每颗配置的信标都出**（命中与否都显示），
     * 页面上「判到没有、读数多少、门槛多少」一眼可见。
     * 行格式：`[车内·抑制] 名称(MAC尾) 当前=-58 均值=-61 门槛=-70 帧=12`
     */
    fun beaconEvidenceLines(): List<String> {
        if (bcns.isEmpty()) return listOf("信标：未配置（判据只剩 0x23 车况帧一路）")
        /* ★ 3.26.120：这里原来是 System.currentTimeMillis()，而 devs.at / BcnAvg.ts
           全是 SystemClock.elapsedRealtime() —— 两个基准差 50 多年，
           `now - ts > 8000` 恒成立 ⇒ 「均值」永远显示「—」，诊断里看不出真实读数。
           现场排查 QL-20261205-001 时就被这行误导过一次。 */
        val now = SystemClock.elapsedRealtime()
        val out = ArrayList<String>(bcns.size)
        for (b in bcns) {
            /* 显示判据真正用的那个读数（8 秒新鲜期），不是界面展示口径。 */
            val r = rssiOf(b, BCN_JUDGE_FRESH_MS)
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
                    " 帧=" + bcnAvgFrames(b)
            )
        }
        return out
    }

    // ───────────────────────────── ③ 融合 + 出口 ─────────────────────────────

    /**
     * 人在车内吗。
     *
     * 车内/车外只看两路：用户自己贴的信标 + 蓝牙车况帧（见 [cabinVerdictPriority]）。
     * 磁力判据 3.23.55 删除，磁力采样 3.26.99 删除。
     */
    fun inCarNow(): Boolean {
        /* ★ sim 虚拟信号（模拟器巡检专用，默认 -1 不干预，见 [SimSignals]）。 */
        when (SimSignals.inCarNow()) {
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
        val c = try { CarStateGate.cabinVerdictLive() } catch (_: Throwable) { 0 }
        if (c == 1) {
            if (!CabinPresence.isInterceptOn()) {
                return "车况帧判在车内（${CarStateGate.cabinWhy}），但「车内外拦截」已关闭 → 不拦任何动作"
            }
            if (b == "out") return "信标判在车外 → 不采用车况帧的车内结论"
            return "车况帧判在车内（${CarStateGate.cabinWhy}）"
        }
        /* ★ 3.26.114：原始结论还挂着「车内」，但帧早就断了 —— 说明为什么这次没拦。 */
        val stale = try { CarStateGate.cabinStaleNote() } catch (_: Throwable) { "" }
        return stale
    }

    fun suppressUnlockNow(): Boolean = inCarNow()

    /**
     * 锁车方向 = 车内判定 **或**「临时下车」窗口内（手动开启）。
     */
    fun suppressLockNow(): Boolean = inCarNow() || tempAwayActive()

    // ───────────────────────────── 临时下车 ─────────────────────────────

    fun tempAwayActive(): Boolean {
        /* ★ sim 虚拟信号（临时下车窗口，默认 -1 不干预，见 [SimSignals]）。 */
        when (SimSignals.tempAway()) {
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
            try { prefs?.edit()?.remove(K_TEMP_UNTIL)?.apply() } catch (_: Throwable) {}
            stopTempTick()
            try { AppLog.add("临时下车 ▶ 已到期（自动恢复自动锁车）") } catch (_: Throwable) {}
            endTempAwayNotify("已到期")
            refreshWidget()
            return false
        }
        return true
    }

    private fun enterTempAway(minutes: Int, by: String) {
        val ms = (minutes.coerceIn(1, 60) * 60_000L).coerceAtMost(TEMP_AWAY_MAX_MS)
        tempUntil = SystemClock.elapsedRealtime() + ms
        tempBy = by
        /* ★ 3.26.115：落盘壁钟截止时刻 —— 进程被收/重启后还能接着算。 */
        try { prefs?.edit()?.putLong(K_TEMP_UNTIL, System.currentTimeMillis() + ms)?.apply() } catch (_: Throwable) {}
        val now = SystemClock.elapsedRealtime()
        if (now - lastTempLogAt > 3_000L) {
            lastTempLogAt = now
            AppLog.add(
                "临时下车 ▶ 已进入（$minutes 分钟，手动）" +
                    "—— 期间只拦自动锁车；上车（自动/手动解锁）即取消，到点自动恢复"
            )
        }
        /* ★ 3.24.19：通知栏 + 自定义提示音（每次进入都响，不看 3 秒日志去重） */
        notifyTempAway(entering = true)
        startTempTick()
        refreshWidget()
    }

    fun setTempAway(minutes: Int, by: String = "manual"): String {
        if (minutes <= 0) {
            tempUntil = 0L
            tempBy = ""
            try { prefs?.edit()?.remove(K_TEMP_UNTIL)?.apply() } catch (_: Throwable) {}
            stopTempTick()
            AppLog.add("临时下车 ▶ 已清除（手动）")
            endTempAwayNotify("手动结束")
            refreshWidget()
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
        try { prefs?.edit()?.remove(K_TEMP_UNTIL)?.apply() } catch (_: Throwable) {}
        stopTempTick()
        AppLog.add("临时下车 ▶ 已取消（$by，原剩 ${leftSec}s）")
        endTempAwayNotify(by)
        refreshWidget()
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
            stopTempTick()
            TempAwayNotify.dismiss(c)
        } else if (tempAwayActive()) {
            TempAwayNotify.show(c, leftSecNow())
            startTempTick()
        }
    }

    /** 剩余秒数（0 = 没开）。给 BleScanService 的 30s 核查刷新通知用。 */
    fun leftSecNow(): Long {
        val u = tempUntil
        if (u <= 0L) return 0L
        return ((u - SystemClock.elapsedRealtime()) / 1000L).coerceAtLeast(0L)
    }

    private fun notifyTempAway(entering: Boolean) {
        val c = appCtx
        if (c != null && tempNotifyOn && entering) {
            try { TempAwayNotify.show(c, leftSecNow()) } catch (_: Throwable) {}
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
        beaconOn = on
        sp()?.edit()?.putBoolean(K_BEACON_ON, on)?.apply()
        reconcileEnabled()
        syncBeaconScan()
    }

    /**
     * ★ 3.23.10：`enabled` 是所有判据的总闸。3.23.10 删掉了「车内判定」独立页签，
     *   总开关没有单独入口了 ⇒ 改成**由子项推导**：配了信标且开关开着 ⇒ 总闸开。
     *   两个都关 ⇒ 总闸关（信标扫描停、[inCarNow] 只剩 [CabinPresence] 这一路）。
     */
    private fun reconcileEnabled() {
        val any = beaconOn && bcns.isNotEmpty()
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
        o.put("tempMinutes", tempMinutes)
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
        /* ★★★ 3.26.102：3.26.99 重写本文件（删磁力）时漏掉了这一行 ——
           前端 `ipPaint()` 读 `st.beacons` 恒为 undefined ⇒ 点「加入信标」提示已选择，
           上面那张已选信标列表却永远是「还没有信标」；诊断也一律写「信标：未配置」。
           逐个兜底：信标数组坏了只丢这一行，其余字段照常下发（见 3.23.64 的教训）。 */
        o.put("beacons", runCatching { JSONArray(beaconsJson()) }.getOrElse { JSONArray() })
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
                .put("beacons", org.json.JSONArray())
                .put("list", org.json.JSONArray())
                .toString()
        } catch (_: Throwable) {
            "{\"ok\":1,\"degraded\":\"status\",\"beacons\":[],\"list\":[]}"
        }
    }
    }
}
