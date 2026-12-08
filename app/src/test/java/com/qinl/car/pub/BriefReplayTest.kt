package com.qinl.car.pub

import com.qinl.car.pub.byd.BydCar
import com.qinl.car.pub.byd.BydLocal
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实数据回放测试。
 *
 * 输入不是手写样例，而是从用户手机导出的诊断包里捞出来的 `[车况] 全量#1` **原文**
 * （`app/src/test/resources/qinl/brief/`，10 份快照 / 3 台车），再按代码注释里
 * 带车牌号的实证案例补几组边界（PLATE_0025 的脏混动里程、QL 的 onlineStatus=-1 空壳、
 * 秦L 的车窗 -1、宋Pro 的油量 -1 哨兵、in_car_temp=-999 哨兵）。
 *
 * 打的是真正喂界面那条链：`BydLocal.toAppBrief(raw, hvac)` → brief → [BriefJudge.isEmptyShell]。
 * 这些断言的价值不在"覆盖率"，而在于把**已经踩过坑的判据**钉住：
 * 门锁 2=已锁、车窗 1/2/-1 的编码、chargeState=15 是常态空闲不是插枪、
 * 空调只认 status、没上报必须给 null 不许编 —— 改错了这里就红。
 *
 * 跑法：`gradle :app:testReleaseUnitTest`（首次需要网络拉 junit + org.json，之后 --offline 可跑）
 */
class BriefReplayTest {

    // ── 工具：把 `k=v  k=v` 的全量行还原成云端原始 map ──────────────────────

    /** 值类型按字面量推断：整数→Long，小数→Double，其余原样留字符串（与云端解出的形状一致）。 */
    private fun parseDump(text: String): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        for (piece in text.split(Regex("\\s{2,}"))) {
            val kv = piece.trim()
            if (kv.isEmpty()) continue
            val at = kv.indexOf('=')
            if (at <= 0) continue
            val k = kv.substring(0, at).trim()
            val v = kv.substring(at + 1).trim()
            m[k] = when {
                v == "null" -> null
                Regex("-?\\d+").matches(v) -> v.toLong()
                Regex("-?\\d+\\.\\d+").matches(v) -> v.toDouble()
                else -> v
            }
        }
        return m
    }

    private fun res(path: String): String {
        val cl = javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
        val s = cl.getResourceAsStream(path) ?: error("测试资源缺失：$path")
        return s.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
    }

    private fun dump(name: String): Map<String, Any?> = parseDump(res("qinl/brief/$name"))

    private fun num(b: Map<String, Any?>, k: String): Double = (b[k] as Number).toDouble()

    private fun briefOf(raw: Map<String, Any?>, hvac: Map<String, Any?>? = null): Map<String, Any?> =
        BydLocal.toAppBrief(raw, hvac)

    private fun shell(raw: Map<String, Any?>): Boolean =
        BriefJudge.isEmptyShell(JSONObject(briefOf(raw)))

    /** 空调报文：键名严格取自 toAppBrief 的取值表（fetchHvac 原样透传，这里用扁平层）。 */
    private fun hvac(vararg pairs: Pair<String, Any?>): Map<String, Any?> =
        LinkedHashMap<String, Any?>().apply {
            put("temp_in_car", 26.0)          // 任一 mark key 存在才算"这轮有空调数据"
            putAll(pairs.toMap())
        }

    // ══════════════════ ① 真实快照：核心数值必须原样落地 ══════════════════

    @Test
    fun realCarA_coreNumbersMatchCloudRaw() {
        val b = briefOf(dump("car-A-01-mile28299-soc73.txt"))
        assertEquals(73.0, num(b, "battery"), 0.001)          // elecPercent=73
        assertEquals(28299.0, num(b, "mileage"), 0.001)       // totalMileage=28299
        assertEquals(79.0, num(b, "ev_range"), 0.001)         // evEndurance 优先于 enduranceMileage
        assertEquals(11.0, num(b, "fuel"), 0.001)             // oilPercent=11
        assertEquals(123.0, num(b, "fuel_range"), 0.001)      // oilEndurance=123
        assertEquals(15035.0, num(b, "hev_mileage"), 0.001)   // hev < total ⇒ 保留
        assertEquals(26.0, num(b, "coolant_temp"), 0.001)     // ectValue=26
        assertEquals(1793136574L, b["ts"])
        assertEquals(false, b["stale"])
        assertEquals(true, b["online"])
    }

    @Test
    fun realCarA_doorWindowChargePowerMatchDocumentedEncoding() {
        val b = briefOf(dump("car-A-01-mile28299-soc73.txt"))
        // 门锁编码 2=已锁（写成 ==1 会把锁态整个反过来）
        assertEquals(true, b["locked"])
        assertEquals(4, b["door_lock_locked_n"])
        assertEquals(0, b["door_lock_unlocked_n"])
        // 车窗编码 1=已关 ⇒ 开着 0 扇；doors[] 是【门锁】数组，true=已锁，不是"开着"
        assertEquals(4, b["windows_known"])
        assertEquals(0, b["windows_open_n"])
        assertEquals(true, b["windows_closed"])
        assertEquals(listOf(true, true, true, true), b["doors"])
        // PowerGear{OFF=1, ON=3}：这份快照 powerGear=3 ⇒ 已上电
        assertEquals(3, b["power_gear"])
        assertEquals(true, b["engine_on"])
        // chargeState=15 是"充电系统空闲"，不是"已插枪"（3.16.29 实测分布定案）
        assertEquals(false, b["charging"])
        assertEquals("off", b["charge_phase"])
        assertEquals(15, b["charge_state_raw"])
        // connectState=-1 = TBOX 离线，必须原样透传（3.26.95 补的那一维）
        assertEquals(-1, b["connect_state"])
    }

    @Test
    fun allRealDumps_areUsableAndNeverJudgedShell() {
        val names = listOf(
            "car-A-01-mile28299-soc73.txt", "car-A-02-mile28299-soc73.txt", "car-A-03-mile28299-soc73.txt",
            "car-B-01-mile46803-soc73.txt", "car-B-02-mile46803-soc100.txt", "car-B-03-mile46803-soc100.txt",
            "car-C-01-mile23854-soc52.txt", "car-C-02-mile23854-soc52.txt",
            "car-C-03-mile23857-soc45.txt", "car-C-04-mile23874-soc27.txt",
        )
        for (n in names) {
            val b = briefOf(dump(n))
            assertTrue("$n 电量应为正", num(b, "battery") > 0.0)
            assertTrue("$n 里程应为正", num(b, "mileage") > 0.0)
            assertEquals("$n 不该被判 stale", false, b["stale"])
            assertFalse("$n 不该被判空壳", BriefJudge.isEmptyShell(JSONObject(b)))
        }
    }

    /** 同一台车（C）四个时刻的真实序列：里程只增不减、电量单调下降。 */
    @Test
    fun realCarC_timeSeriesStaysPhysicallySane() {
        val m = listOf(
            "car-C-01-mile23854-soc52.txt", "car-C-02-mile23854-soc52.txt",
            "car-C-03-mile23857-soc45.txt", "car-C-04-mile23874-soc27.txt",
        ).map { briefOf(dump(it)) }
        val miles = m.map { num(it, "mileage") }
        val soc = m.map { num(it, "battery") }
        assertEquals(listOf(23854.0, 23854.0, 23857.0, 23874.0), miles)
        for (i in 1 until miles.size) assertTrue("里程倒退了", miles[i] >= miles[i - 1])
        for (i in 1 until soc.size) assertTrue("电量在升高（该车当时在放电）", soc[i] <= soc[i - 1])
    }

    // ══════════════════ ② 注释里的实证案例：钉住已修过的坑 ══════════════════

    /** PLATE_0025 实锤：云端把混动里程发成 114754 > 总里程 45190 ⇒ 判脏值丢弃，不显示负数。 */
    @Test
    fun dirtyHevMileageLargerThanTotal_isDroppedNotNullGuessed() {
        val raw = LinkedHashMap<String, Any?>(dump("car-A-01-mile28299-soc73.txt"))
        raw["totalMileage"] = 45190L
        raw["hevMileage"] = 114754L
        val b = briefOf(raw)
        assertNull("hev > total 必须判云端脏值", b["hev_mileage"])
        assertEquals(45190.0, num(b, "mileage"), 0.001)
    }

    /** QL 实证的空壳回执：114 字段、onlineStatus=-1、time=0、电量/续航全 0 ⇒ stale + 空壳 同时成立。 */
    @Test
    fun onlineStatusMinus1Shell_isStaleAndShell() {
        val raw = LinkedHashMap<String, Any?>(dump("car-A-01-mile28299-soc73.txt"))
        raw["onlineStatus"] = -1L
        raw["time"] = 0L
        raw["elecPercent"] = 0L
        raw["enduranceMileage"] = 0L
        raw["evEndurance"] = 0L
        raw["totalMileage"] = 0L      // 114 字段全 0 的占位报文，里程也是 0
        raw["powerGear"] = 0L
        val b = briefOf(raw)
        assertEquals(true, b["stale"])
        assertTrue("这份必须被判空壳", BriefJudge.isEmptyShell(JSONObject(b)))
        // 空壳的 powerGear=0 不许判成"已启动"，也不许判成"已熄火"
        assertNull(b["engine_on"])
    }

    /**
     * ★ 本测试暴露出来的判据不一致（保留为回归记录，不是希望的行为）：
     *
     * 同一份"车机没上报"的报文，两套判据结论相反 ——
     *   · `BydLocal.toAppBrief` 的 `stale`：onlineStatus == -1 就算脏；
     *   · [BriefJudge.isEmptyShell]：还要 里程<=0 **且** 电量<=0 才算空壳。
     * 车机离线时云端常把最后一次上报的字段原样回吐（`BydLocal.kt:1246` 的 3.26.95 记录：
     * connectState=-1 的报文里门锁/车窗仍是旧值），于是 mileage / battery 都是正的 ⇒
     * 空壳判定放过它，界面照刷。`stale` 这一路是对的，但 `isEmptyShell` 在
     * WebBridge 里是"要不要刷界面 / 要不要退避"的闸门，两者不一致就意味着
     * "车没上报"会被当成"车况正常"用掉。
     *
     * 这里先**把现状钉住**（改了判据这条会红，提醒重新评估），不在本轮擅自收紧 ——
     * 收紧会改变退避与"让出优先窗"的触发频率，需要实车验证。
     */
    @Test
    fun staleAndShellJudgesDisagreeOnFrozenSnapshot() {
        val raw = LinkedHashMap<String, Any?>(dump("car-A-01-mile28299-soc73.txt"))
        raw["onlineStatus"] = -1L          // 车机没上报
        raw["time"] = 1793136574L          // 但里程/电量是冻结的旧值，不是 0
        val b = briefOf(raw)
        assertEquals(true, b["stale"])
        assertEquals(false, b["online"])
        assertEquals(28299.0, num(b, "mileage"), 0.001)
        assertFalse("现状：空壳判定漏掉这一类，界面仍会把它当好数据用", BriefJudge.isEmptyShell(JSONObject(b)))
    }
    /** 秦L 实测：车机未唤醒时车窗报 -1 ⇒ 按"关"算，且绝不计入"开着"。 */
    @Test
    fun windowMinus1CountsAsClosedNotOpen() {
        val raw = LinkedHashMap<String, Any?>(dump("car-A-01-mile28299-soc73.txt"))
        raw["leftFrontWindow"] = -1L
        raw["rightFrontWindow"] = -1L
        raw["leftRearWindow"] = -1L
        raw["rightRearWindow"] = -1L
        val b = briefOf(raw)
        assertEquals(4, b["windows_known"])
        assertEquals(0, b["windows_open_n"])
        assertEquals(true, b["windows_closed"])
        assertEquals(listOf(true, true, true, true), b["windows"])
    }

    /** 车窗字段全缺时（老车型）：winKnown=0 ⇒ windows_closed 必须是 null，不能报"已关"。 */
    @Test
    fun windowKeysMissing_reportsUnknownInsteadOfInventingClosed() {
        val raw = LinkedHashMap<String, Any?>(dump("car-A-01-mile28299-soc73.txt"))
        raw.remove("leftFrontWindow"); raw.remove("rightFrontWindow")
        raw.remove("leftRearWindow"); raw.remove("rightRearWindow")
        val b = briefOf(raw)
        assertEquals(0, b["windows_known"])
        assertNull(b["windows_closed"])
    }

    /**
     * 宋Pro 燃油 / 3.26.144：油量 -1 是"该车没这项数据"的哨兵，不是 -1% 油。
     * 同时 oil_known 要区分"燃油车这次没上报"和"纯电车根本没这项"。
     */
    @Test
    fun oilSentinelMinus1_becomesNullNotMinusOnePercent() {
        val raw = LinkedHashMap<String, Any?>(dump("car-A-01-mile28299-soc73.txt"))
        raw["oilPercent"] = -1L
        raw["oilEndurance"] = -1L
        val b = briefOf(raw)
        assertNull(b["fuel"])
        assertNull(b["fuel_range"])
        assertEquals(true, b["oil_known"])
    }

    /** 2026-09-30 哨兵值过滤：in_car_temp=-999 曾经一路传到界面（"车内温度 -999℃"）。 */
    @Test
    fun sentinelTemperatures_areFilteredToNull() {
        val raw = LinkedHashMap<String, Any?>(dump("car-A-01-mile28299-soc73.txt"))
        raw["ectValue"] = -999L
        val b1 = briefOf(raw)
        assertNull("冷却液温度哨兵值必须清掉", b1["coolant_temp"])
        val b2 = briefOf(dump("car-A-01-mile28299-soc73.txt"), hvac("temp_in_car" to -999.0, "temp_out_car" to -129.0))
        assertNull(b2["in_car_temp"])
        assertNull(b2["out_car_temp"])
        // -1℃ 是合法温度，不能被同一道过滤误杀
        val b3 = briefOf(dump("car-A-01-mile28299-soc73.txt"), hvac("temp_in_car" to -1.0))
        assertEquals(-1.0, (b3["in_car_temp"] as Number).toDouble(), 0.001)
    }

    /**
     * 3.26.144（diag 20261206-201902「车辆没启动显示运行中」）：
     * **只有 status 能判空调开关**；mode / wind_position / ac_switch 是设定值，关空调后仍留上次档位。
     */
    @Test
    fun acOnJudgesOnlyStatus_neverSubstitutesSetpoints() {
        val raw = dump("car-A-01-mile28299-soc73.txt")
        // 现场复现：车熄火停在楼下，云端仍回 status=0 mode=1 windPos=0 acSwitch=1
        val off = briefOf(raw, hvac("status" to 0.0, "air_conditioning_mode" to 1.0,
            "wind_position" to 0.0, "ac_switch" to 1.0))
        assertNull("设定值不许冒充运行态", off["air_on"])
        // status=1 开 / status=2 关
        assertEquals(true, briefOf(raw, hvac("status" to 1.0))["air_on"])
        assertEquals(false, briefOf(raw, hvac("status" to 2.0))["air_on"])
        // 风量档只在 1..7 显示；0 不当档位
        assertEquals(null, briefOf(raw, hvac("status" to 1.0, "wind_position" to 0.0))["ac_wind"])
        assertEquals(4.0, (briefOf(raw, hvac("status" to 1.0, "wind_position" to 4.0))["ac_wind"] as Number).toDouble(), 0.001)
        // 完全没有空调报文 ⇒ air_on=null（界面显示"状态未上报"）
        assertNull(briefOf(raw, null)["air_on"])
    }

    /** 空调子树包在 statusNow / raw 里（另一种返回层级）时也必须读到。 */
    @Test
    fun acSubtreeStatusNow_isSupported() {
        val raw = dump("car-A-01-mile28299-soc73.txt")
        val wrapped = mapOf<String, Any?>("statusNow" to mapOf(
            "status" to 1.0, "temp_in_car" to 25.0, "main_setting_temp_new" to 24.0,
            "cycle_choice" to 1.0, "front_defrost_status" to 2.0, "wind_position" to 3.0,
        ))
        val b = briefOf(raw, wrapped)
        assertEquals(true, b["air_on"])
        assertEquals(24.0, (b["ac_set_temp"] as Number).toDouble(), 0.001)
        // 前除霜按协议 1=开 / 2=关 原样透传（前端只映射 1/2，其余显示原值）
        assertEquals(2.0, (b["ac_front_defrost"] as Number).toDouble(), 0.001)
        assertEquals(1.0, (b["ac_cycle"] as Number).toDouble(), 0.001)
    }

    /** 云端一个字段都没给 ⇒ 不许凭空造出"已锁/未锁、已关/未关、已启动/已熄火"。 */
    @Test
    fun emptyRaw_neverInventsState() {
        val b = briefOf(emptyMap(), null)
        assertNull(b["locked"])
        assertNull(b["windows_closed"])
        assertNull(b["engine_on"])
        assertNull(b["air_on"])
        assertNull(b["trunk_open"])
        assertNull(b["frunk_open"])
        assertTrue("没数据的报文就是空壳", shell(emptyMap()))
    }

    /**
     * 遗留路径行为钉桩（**不是认可它**）：[BydCar.brief] 目前没有调用方
     * （`BydLocal.kt:877` 写明"为什么不用 BydCar.brief"），它照 8787 服务端抄的
     * `locked` 兜底是 `all(空)==true` ⇒ 门字段缺失时会谎报"已锁车"，而 [BydLocal.toAppBrief]
     * 已经把这一条改成 null（1081 行注释）。谁要是把这条路径接回界面，这个测试会先红。
     */
    @Test
    fun legacyBydCarBrief_lockedQuirkIsRecordedNotSilentlyAdopted() {
        val legacy = BydCar.brief(mapOf("elecPercent" to 0L, "totalMileage" to 0L))
        assertEquals("遗留路径：无门数据时 locked 为 true（原 Python 语义）", true, legacy["locked"])
        assertFalse("遗留路径根本不产出 online 键", legacy.containsKey("online"))
        val live = briefOf(mapOf("elecPercent" to 0L, "totalMileage" to 0L), null)
        assertNull("在用的路径：无门数据时 locked 必须是 null", live["locked"])
    }

    // ══════════════════ ③ 新加的吞异常记账：脱敏与节流 ══════════════════

    @Test
    fun appLogRedact_masksIdentifiersThatMayReachExport() {
        val mac = "02:00:00:00:00:32"            // 诊断日志里真实出现过的车机蓝牙 MAC 形状
        val vin = "LGXCPA6ELNP012345"            // 17 位 VIN 形状（含 I/O/Q 的串不会是 VIN）
        val phone = "13800138000"
        val token = "0123456789abcdef0123456789abcdef"
        val out = AppLog.redact("gatt fail $mac vin=$vin tel=$phone tok=$token")
        assertFalse("MAC 不许原样进日志", out.contains(mac))
        assertFalse("VIN 不许原样进日志", out.contains(vin))
        assertFalse("手机号不许原样进日志", out.contains(phone))
        assertFalse("长 token 不许原样进日志", out.contains(token))
        assertTrue("保留首尾便于对上是哪台车", out.startsWith("gatt fail B4****4D"))
        assertEquals("纯文字不受影响", "boom", AppLog.redact("boom"))
    }

    @Test
    fun appLogSwallow_countsAndThrottlesWithoutChangingControlFlow() {
        // 本测试独占这几个站点名，避免和别的用例串状态
        val site = "replay.throttle"
        val rec = swallowRec()
        val total = swallowTotal()
        val before = total.get()
        repeat(250) { AppLog.swallow(site, IllegalStateException("gatt write rejected")) }
        assertEquals("每次调用都要记上账", before + 250, total.get())
        val stats = AppLog.swallowStats(30)
        assertTrue("统计里要能看到这个点和次数", stats.contains("[$site] IllegalStateException ×250"))
        assertTrue("样本要带 message", stats.contains("gatt write rejected"))
        // 记账封顶：站点数不会随着异常种类无限增长
        repeat(400) { AppLog.swallow("replay.filler.$it", RuntimeException("x")) }
        assertTrue("记录点必须封顶", rec.size <= 128)
        // swallow 绝不抛（这些 catch 存在的理由就是"不能让记账把业务带崩"）
        AppLog.swallow(site, null)
        AppLog.swallow("replay.nested", Throwable())
    }

    @Suppress("UNCHECKED_CAST")
    private fun swallowRec(): MutableMap<String, Any> {
        val f = AppLog::class.java.getDeclaredField("swRec")
        f.isAccessible = true
        return f.get(AppLog) as MutableMap<String, Any>
    }

    private fun swallowTotal(): java.util.concurrent.atomic.AtomicLong {
        val f = AppLog::class.java.getDeclaredField("swTotal")
        f.isAccessible = true
        return f.get(AppLog) as java.util.concurrent.atomic.AtomicLong
    }
}
