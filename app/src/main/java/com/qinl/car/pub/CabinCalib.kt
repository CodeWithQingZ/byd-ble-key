package com.qinl.car.pub

import android.content.Context
import android.content.SharedPreferences

/**
 * ★★★ 3.26.69：**车况标定 / 微动标定**（本地学习，只存本机，不上传）。
 *
 * ## 为什么要有它
 * 0x23 / 0x28 / 0x32 / 0x36 的位定义来自协议文档 + 三台车实测，但每台车的固件分支
 * （域控 / 非域控 / 老钥匙）可能不同。判据把 bit 号写死，一旦某台车不是这个位，
 * 现象就是「车内外永远判错」「微动永远抓不到」，而日志里看不出来是映射错了。
 * 标定把这台车自己的位量出来存下来，判据优先用标定值；没标定就保持原硬编码口径。
 *
 * ## 边界（必须说清，避免把标定当万能）
 * · 标定只能修正**映射**：哪个 bit 是刹车、哪个 bit 是主驾门、微动按下值是多少；
 * · 标定不能创造**不存在的数据**：老钥匙链路没有锁态和车窗，标定一百遍也没有。
 */
object CabinCalib {

    private const val PREFS = "qinl_calib"
    private const val K_BRAKE_MASK = "cabin.brakeMask"
    private const val K_BRAKE_DOWN = "cabin.brakeDownValue"
    private const val K_DOOR_MASK = "cabin.doorMask"
    private const val K_DOOR_ALL = "door.allMask"
    private const val K_CABIN_AT = "cabin.at"
    private const val K_MICRO_VALUE = "micro.value"
    private const val K_MICRO_SRC = "micro.src"
    private const val K_MICRO_AT = "micro.at"
    private const val K_LOCK_LOCKED = "lock.lockedValue"
    private const val K_LOCK_UNLOCKED = "lock.unlockedValue"
    private const val K_LOCK_AT = "lock.at"
    private const val K_TRUNK_TYPE = "trunk.frameType"
    private const val K_TRUNK_IDX = "trunk.byteIdx"
    private const val K_TRUNK_BIT = "trunk.bit"
    private const val K_TRUNK_OPEN = "trunk.openValue"
    private const val K_TRUNK_AT = "trunk.at"
    private const val K_GEAR_P = "gear.pValue"
    private const val K_GEAR_R = "gear.rValue"
    private const val K_GEAR_N = "gear.nValue"
    private const val K_GEAR_D = "gear.dValue"
    private const val K_GEAR_AT = "gear.at"
    private const val K_CABIN_ORDER = "cabin.order"
    private const val K_POWER_OFF = "power.offValue"
    private const val K_POWER_ON = "power.onValue"
    private const val K_POWER_AT = "power.at"
    private const val K_OUT_MODES = "cabin.outModes"
    private const val K_OUT_WAIT = "cabin.outWaitMs"

    @Volatile
    private var sp: SharedPreferences? = null

    fun init(ctx: Context) {
        if (sp != null) return
        sp = try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
    }

    private fun getI(k: String, def: Int): Int = try { sp?.getInt(k, def) ?: def } catch (_: Throwable) { def }
    private fun getL(k: String, def: Long): Long = try { sp?.getLong(k, def) ?: def } catch (_: Throwable) { def }
    private fun getS(k: String): String = try { sp?.getString(k, "") ?: "" } catch (_: Throwable) { "" }

    // ══════════════════════════════════════════════════════════════════
    // 车内外标定
    // ══════════════════════════════════════════════════════════════════

    /**
     * 刹车位掩码；0 = 未标定（走原来的硬编码 bit3）。
     *
     * ★★★ 3.26.106（工单 QL-20261127-022「走近不解锁」）：**坏标定自愈。**
     *   文档实测的「未踩」值是 `0xFF` / `0x3E` / `0x3A` / `0x3C`（bit3 全为 1）；
     *   `0xFE` 是「不允许原因」只置 bit0 的另一种取值（熄火空闲常态，bit3=1，也不是刹车）。
     *   ⇒ 一份刹车标定只要把其中任何一个判成「踩下」，抓的就不是刹车位：现场
     *     mask=0x01 / down=0 的 legacy 标定（FE 与 FF 只差 bit0）把每一帧 0xFE 都判成
     *     「刹车踩下」，车内外锁死在「车内」，走近自动解锁整段被抑制。
     *     这种标定清掉，回落硬编码 bit3；正确标定（bit3 为 0 才算踩，如 0xF7）全不受影响。
     */
    fun brakeMask(): Int {
        val m = getI(K_BRAKE_MASK, 0)
        if (m == 0) return 0
        val d = getI(K_BRAKE_DOWN, 0)
        val bad = (0xFF and m) == d || (0x3E and m) == d ||
            (0x3A and m) == d || (0x3C and m) == d || (0xFE and m) == d
        if (bad) {
            clearBrake()
            try {
                AppLog.add(
                    "[车内外] ⚠ 刹车标定把实测「未踩」值判成踩下（mask=0x%02X/down=0x%02X）→ 坏标定，已清除、回落 bit3"
                        .format(m and 0xFF, d and 0xFF)
                )
            } catch (_: Throwable) {
            }
            return 0
        }
        return m
    }

    /** 只清刹车标定（门位 / 四门 / 锁态 / 档位 / 后备箱一律不动）。 */
    fun clearBrake() {
        try {
            sp?.edit()?.remove(K_BRAKE_MASK)?.remove(K_BRAKE_DOWN)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 踩下刹车时 [brakeMask] 对应的字节值（通常 0x00）。 */
    fun brakeDownValue(): Int = getI(K_BRAKE_DOWN, 0)

    /** 主驾门位掩码；0 = 未标定（走原来的硬编码 bit0）。 */
    fun doorMask(): Int = getI(K_DOOR_MASK, 0)

    /**
     * ★ 3.26.72：**四门位图掩码**（哪几位代表车门）；0 = 未标定（走 `0x0F`）。
     * 四扇门都量齐才写，少一扇宁可不启用 —— 否则「开着几扇」会数错。
     */
    fun doorAllMask(): Int = getI(K_DOOR_ALL, 0)

    fun cabinAt(): Long = getL(K_CABIN_AT, 0L)

    fun cabinReady(): Boolean = brakeMask() != 0 || doorMask() != 0

    /** 单独存主驾门位（标定第 2 步就能立即生效，不用等整套做完）。 */
    fun saveDoorMask(mask: Int) {
        if (mask == 0) return
        try {
            sp?.edit()
                ?.putInt(K_DOOR_MASK, mask and 0xFF)
                ?.putLong(K_CABIN_AT, System.currentTimeMillis())
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 四门位图掩码（四扇都量齐才存）。 */
    fun saveDoorAll(mask: Int) {
        if (mask == 0) return
        try {
            sp?.edit()?.putInt(K_DOOR_ALL, mask and 0xFF)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 刹车位掩码 + 踩下时的值。 */
    fun saveBrake(mask: Int, downValue: Int) {
        if (mask == 0) return
        try {
            sp?.edit()
                ?.putInt(K_BRAKE_MASK, mask and 0xFF)
                ?.putInt(K_BRAKE_DOWN, downValue and 0xFF)
                ?.putLong(K_CABIN_AT, System.currentTimeMillis())
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    fun clearCabin() {
        try {
            sp?.edit()
                ?.remove(K_BRAKE_MASK)?.remove(K_BRAKE_DOWN)?.remove(K_DOOR_MASK)
                ?.remove(K_DOOR_ALL)?.remove(K_CABIN_AT)
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 微动标定
    // ══════════════════════════════════════════════════════════════════

    /** 标定出的「按下值」；-1 = 未标定（走官方 getSmallSwitchPressed）。 */
    fun microValue(): Int = getI(K_MICRO_VALUE, -1)

    /** 这个按下值是从哪条通道量出来的（人话，日志/界面用）。 */
    fun microSrc(): String = getS(K_MICRO_SRC)

    fun microAt(): Long = getL(K_MICRO_AT, 0L)

    fun saveMicro(value: Int, src: String) {
        if (value < 0) return
        try {
            sp?.edit()
                ?.putInt(K_MICRO_VALUE, value)
                ?.putString(K_MICRO_SRC, src)
                ?.putLong(K_MICRO_AT, System.currentTimeMillis())
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    fun clearMicro() {
        try {
            sp?.edit()?.remove(K_MICRO_VALUE)?.remove(K_MICRO_SRC)?.remove(K_MICRO_AT)?.apply()
        } catch (_: Throwable) {
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 0x32 锁态标定
    // ══════════════════════════════════════════════════════════════════

    /** 已上锁时 0x32 p[2] 的值；-1 = 未标定（走硬编码 0x00）。 */
    fun lockLockedValue(): Int = getI(K_LOCK_LOCKED, -1)

    /** 已解锁时 0x32 p[2] 的值；-1 = 未标定（走硬编码 0x0F）。 */
    fun lockUnlockedValue(): Int = getI(K_LOCK_UNLOCKED, -1)

    fun lockAt(): Long = getL(K_LOCK_AT, 0L)

    fun lockReady(): Boolean {
        val a = lockLockedValue()
        val b = lockUnlockedValue()
        return a >= 0 && b >= 0 && a != b
    }

    /**
     * 0x32 锁态原始字节 → 是否已锁。
     * 未标定走实测硬编码（00 锁 / 0F 解）；标定后用本车量出来的值。
     * 其它值 = 未知，绝不猜。
     */
    fun mapLock(raw: Int): Boolean? {
        /* ★★★ 3.26.204（群友老钥匙车 0x32 实测文档 vc1186 移植）：0xFF 拦截从入口挪走。
           旧版 `raw == 0xFF` 在最前面直接 return null ⇒ 标定向导把 unlocked 存成 0xFF
           也永远认不出「已解锁」（假成功）。0xFF 必须先过标定分支 —— 标定值里认它；
           没标定才落到默认 when 里当「不猜」。 */
        if (raw < 0) return null
        if (lockReady()) {
            if (raw == lockLockedValue()) return true
            if (raw == lockUnlockedValue()) return false
            return null
        }
        return when (raw) {
            /* ★ 群友老钥匙车实测：锁态=0x10 已锁 / 0xFF 已解锁（vc1186）。
               旧默认只认 0x00/0x0F ⇒ 老钥匙车锁态永远「未知」——
               这就是「老钥匙没有锁车蓝牙反馈」这个错误口径的根源。 */
            0x10 -> true
            0x00 -> true
            0x0F -> false
            else -> null                     // 含 0xFF：未标定不猜（休眠占位/解锁都可能是它）
        }
    }

    fun saveLock(locked: Int, unlocked: Int) {
        if (locked < 0 || unlocked < 0 || locked == unlocked) return
        try {
            sp?.edit()
                ?.putInt(K_LOCK_LOCKED, locked and 0xFF)
                ?.putInt(K_LOCK_UNLOCKED, unlocked and 0xFF)
                ?.putLong(K_LOCK_AT, System.currentTimeMillis())
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    fun clearLock() {
        try {
            sp?.edit()
                ?.remove(K_LOCK_LOCKED)?.remove(K_LOCK_UNLOCKED)?.remove(K_LOCK_AT)
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 后备箱标定（帧类型 + 字节下标 + 位）
    // ══════════════════════════════════════════════════════════════════

    /** 后备箱位在第几条帧（0x23 / 0x32 / 0x36）；0 = 未标定。 */
    private fun trunkFrameType(): Int = getI(K_TRUNK_TYPE, 0)

    /** 后备箱位在 payload 的第几字节；-1 = 未标定。 */
    private fun trunkByteIdx(): Int = getI(K_TRUNK_IDX, -1)

    /** 后备箱位掩码（单 bit）；0 = 未标定。 */
    private fun trunkBit(): Int = getI(K_TRUNK_BIT, 0)

    /** 该位为 1 时 = 后备箱打开（否则为 0）。 */
    private fun trunkOpenValue(): Int = getI(K_TRUNK_OPEN, 0)

    fun trunkAt(): Long = getL(K_TRUNK_AT, 0L)

    fun trunkReady(): Boolean =
        trunkFrameType() != 0 && trunkByteIdx() >= 0 && trunkBit() != 0

    /**
     * ★ 3.26.122：诊断包用的一行标定描述（帧号 / 字节 / 位 / 打开值）。
     * 未标定返回空串，调用方自己写「未标定」。
     */
    fun trunkCalibText(): String {
        if (!trunkReady()) return ""
        return "帧 0x%02X · 第 %d 字节 · bit 0x%02X · 打开值=%d".format(
            trunkFrameType(), trunkByteIdx(), trunkBit(), trunkOpenValue())
    }

    /**
     * 存「后备箱打开」时的帧位置。
     *
     * @param frameType 帧类型（payload[0]，0x23 / 0x32 / 0x36）
     * @param byteIdx   字节下标（含帧头，与原始 payload 对齐）
     * @param bit       单 bit 掩码（0x01/0x02/…）
     * @param openValue 打开时该位的值（0 或 1）
     */
    fun saveTrunk(frameType: Int, byteIdx: Int, bit: Int, openValue: Int) {
        if (frameType == 0 || byteIdx <= 0 || bit == 0) return
        try {
            sp?.edit()
                ?.putInt(K_TRUNK_TYPE, frameType and 0xFF)
                ?.putInt(K_TRUNK_IDX, byteIdx)
                ?.putInt(K_TRUNK_BIT, bit and 0xFF)
                ?.putInt(K_TRUNK_OPEN, openValue and 0x01)
                ?.putLong(K_TRUNK_AT, System.currentTimeMillis())
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 从一条原始帧判断后备箱是否打开。
     * @return true=开 / false=关 / null=这条帧不是标定那条 / 长度不够
     */
    fun mapTrunkOpen(frameType: Int, pl: ByteArray): Boolean? {
        if (!trunkReady()) return null
        if (frameType != trunkFrameType()) return null
        val i = trunkByteIdx()
        if (i < 0 || i >= pl.size) return null
        val on = (pl[i].toInt() and trunkBit()) != 0
        return on == (trunkOpenValue() != 0)
    }

    fun clearTrunk() {
        try {
            sp?.edit()
                ?.remove(K_TRUNK_TYPE)?.remove(K_TRUNK_IDX)?.remove(K_TRUNK_BIT)
                ?.remove(K_TRUNK_OPEN)?.remove(K_TRUNK_AT)
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 档位标定（P / D 两个端点）
    // ══════════════════════════════════════════════════════════════════

    /** 挂 P 挡时 0x32 p[10] / 0x36 p[2] 的原始值；-1 = 未标定。 */
    fun gearPValue(): Int = getI(K_GEAR_P, -1)

    /** 挂 R 挡时的原始值；-1 = 没量。 */
    fun gearRValue(): Int = getI(K_GEAR_R, -1)

    /** 挂 N 挡时的原始值；-1 = 没量。 */
    fun gearNValue(): Int = getI(K_GEAR_N, -1)

    /** 挂 D 挡时的原始值；-1 = 未标定。 */
    fun gearDValue(): Int = getI(K_GEAR_D, -1)

    fun gearAt(): Long = getL(K_GEAR_AT, 0L)

    fun gearReady(): Boolean {
        val p = gearPValue()
        val d = gearDValue()
        return p >= 0 && d >= 0 && p != d
    }

    /**
     * 存档位端点。
     * @param r / @param n 传 -1 表示这次没量（老的两步标定），运行时按 P→D 插值兜底。
     */
    fun saveGear(pValue: Int, rValue: Int, nValue: Int, dValue: Int) {
        if (pValue < 0 || dValue < 0 || pValue == dValue) return
        try {
            val e = sp?.edit() ?: return
            e.putInt(K_GEAR_P, pValue and 0xFF)
            e.putInt(K_GEAR_D, dValue and 0xFF)
            if (rValue >= 0) e.putInt(K_GEAR_R, rValue and 0xFF) else e.remove(K_GEAR_R)
            if (nValue >= 0) e.putInt(K_GEAR_N, nValue and 0xFF) else e.remove(K_GEAR_N)
            e.putLong(K_GEAR_AT, System.currentTimeMillis())
            e.apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 档位原始值 → 1=P / 2=R / 3=N / 4=D；0 = 认不出。
     *
     * ★ 3.26.76：**四点精确匹配**（用户「档位判定为什么只判定 D」）。
     *   3.26.74 只量 P / D 两个端点、R / N 靠比例插值 —— 本车若编码不均匀就会错位。
     *   现在 P/R/N/D 各自量一次，查表即得；只有旧的两点标定才走插值兜底。
     */
    fun mapGear(raw: Int): Int {
        if (raw < 0) return 0
        if (gearReady()) {
            if (raw == gearPValue()) return 1
            val r = gearRValue()
            if (r >= 0 && raw == r) return 2
            val n = gearNValue()
            if (n >= 0 && raw == n) return 3
            if (raw == gearDValue()) return 4
            /* 旧的两点标定：R / N 没量过，才用比例插值。 */
            val p = gearPValue()
            val d = gearDValue()
            if (r < 0 && n < 0 && d > p && raw > p && raw < d) {
                val k = Math.round((raw - p) * 3.0 / (d - p)).toInt()
                return (1 + k).coerceIn(2, 3)
            }
            return 0
        }
        return if (raw in 1..4) raw else 0
    }

    fun clearGear() {
        try {
            sp?.edit()
                ?.remove(K_GEAR_P)?.remove(K_GEAR_R)?.remove(K_GEAR_N)?.remove(K_GEAR_D)
                ?.remove(K_GEAR_AT)?.apply()
        } catch (_: Throwable) {
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 电源挡位标定（熄火 / 上电 两态）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 0x23 i1 在**熄火**时的原始值；-1 = 未标定。
     *
     * ★ 3.26.76（用户「蓝牙车况返回的数据里面还包括什么？也加入标定」）：
     *   电源挡位是三源合并判「上电」的核心（`CarStateGate.poweredFresh`）。协议默认
     *   0=OFF / 1=ACC / 2=ON / 3=START，判据是 `>=2` —— 本车若编码不同，上电判定会反。
     *   标两个端点之后按本车实测值判，不再依赖默认编码。
     */
    fun powerOffValue(): Int = getI(K_POWER_OFF, -1)

    /** 0x23 i1 在**上电 / READY** 时的原始值；-1 = 未标定。 */
    fun powerOnValue(): Int = getI(K_POWER_ON, -1)

    fun powerAt(): Long = getL(K_POWER_AT, 0L)

    fun powerReady(): Boolean {
        val a = powerOffValue()
        val b = powerOnValue()
        return a >= 0 && b >= 0 && a != b
    }

    fun savePower(off: Int, on: Int) {
        if (off < 0 || on < 0 || off == on) return
        try {
            sp?.edit()
                ?.putInt(K_POWER_OFF, off and 0xFF)
                ?.putInt(K_POWER_ON, on and 0xFF)
                ?.putLong(K_POWER_AT, System.currentTimeMillis())
                ?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 0x23 i1 原始值 → 是否已上电。null = 不在这两个标定点上（交给原判据）。 */
    fun mapPower(raw: Int): Boolean? {
        if (!powerReady() || raw < 0) return null
        if (raw == powerOffValue()) return false
        if (raw == powerOnValue()) return true
        return null
    }

    fun clearPower() {
        try {
            sp?.edit()?.remove(K_POWER_OFF)?.remove(K_POWER_ON)?.remove(K_POWER_AT)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 有没有任何一项标定过 —— 决定进标定页是走完整向导还是直接看结果。 */
    fun hasAnyCalib(): Boolean = try {
        doorMask() != 0 || doorAllMask() != 0 || brakeMask() != 0 ||
            trunkReady() || gearReady() || powerReady() ||
            lockReady()
    } catch (_: Throwable) {
        false
    }

    // ══════════════════════════════════════════════════════════════════
    // 车外判据开关（用户在标定页自己选这台车能用哪几条）
    // ══════════════════════════════════════════════════════════════════

    /** 车外判据 ①：熄火 + 主驾门开。**不依赖档位**，没有档位数据的车走这条。 */
    const val OUT_OFF_POWER = 0x01

    /** 车外判据 ②：驻车挡（P/N）+ 主驾门开。**需要车上有档位数据**才参与。 */
    const val OUT_PARK_GEAR = 0x02

    /** 车外判据 ③：主驾门关好后 N 秒内没踩刹车。通电/READY 状态开门下车靠它。 */
    const val OUT_DOOR_EDGE = 0x04

    /** 三条都开（默认）——有档位的车自动吃②，没档位的车②自然不参与。 */
    private const val OUT_MODES_DEFAULT = OUT_OFF_POWER or OUT_PARK_GEAR or OUT_DOOR_EDGE

    /** 车外判据开关位（见 OUT_* 常量）。0 位全关时恢复默认，防止用户把自己锁死。 */
    fun outModes(): Int {
        val v = getI(K_OUT_MODES, OUT_MODES_DEFAULT) and 0x07
        return if (v == 0) OUT_MODES_DEFAULT else v
    }

    fun saveOutModes(v: Int) {
        try {
            val x = v and 0x07
            if (x == 0) return
            sp?.edit()?.putInt(K_OUT_MODES, x)?.apply()
        } catch (_: Throwable) {
        }
    }

    fun isOutModeOn(mode: Int): Boolean = (outModes() and mode) != 0

    /**
     * ★ 3.26.87：**门关后等待多久没踩刹车就判车外**（默认 8 秒，3~30 秒可调）。
     *
     * 为什么需要这个数：上车是「开门→坐下→关门→踩刹车」，下车是「开门→下车→关门→走人」，
     * 两者的门动作一样，只能靠「关门后有没有踩刹车」分。窗口太小会把「慢慢系安全带再踩刹车」
     * 判成下车；窗口太大则人下车后要等很久才解锁/落锁。用户按自己的习惯调。
     */
    fun outWaitMs(): Long = getL(K_OUT_WAIT, 8000L).coerceIn(3000L, 30000L)

    fun saveOutWaitMs(ms: Long) {
        try {
            sp?.edit()?.putLong(K_OUT_WAIT, ms.coerceIn(3000L, 30000L))?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 车外判据的人话（标定页/诊断显示）。 */
    fun outModeText(): String {
        val m = outModes()
        val l = ArrayList<String>(3)
        if ((m and OUT_OFF_POWER) != 0) l.add("熄火后开主驾门")
        if ((m and OUT_PARK_GEAR) != 0) l.add("挂 P/N 后开主驾门")
        if ((m and OUT_DOOR_EDGE) != 0) l.add("关门 ${outWaitMs() / 1000} 秒内没踩刹车")
        return if (l.isEmpty()) "没选（不会判车外）" else l.joinToString(" + ")
    }

    // ══════════════════════════════════════════════════════════════════
    // 车内外判据顺序（用户在标定完成页自己选）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 0 = 信标优先（默认）/ 1 = 蓝牙车况优先 / 2 = 只看信标 / 3 = 只看蓝牙车况。
     * 云端永远不参与这条判据。
     */
    fun cabinOrder(): Int = getI(K_CABIN_ORDER, 0).let { if (it in 0..3) it else 0 }

    fun saveCabinOrder(v: Int) {
        try {
            sp?.edit()?.putInt(K_CABIN_ORDER, v.coerceIn(0, 3))?.apply()
        } catch (_: Throwable) {
        }
    }

    fun cabinOrderText(): String = when (cabinOrder()) {
        1 -> "先看蓝牙车况，车况没有再说信标"
        2 -> "只看信标"
        3 -> "只看蓝牙车况"
        else -> "先看信标，信标没信号再看蓝牙车况"
    }

    /**
     * ★ 3.26.72：给人看的结果（**全人话，不出现字节/掩码**）。
     * 每一项只说「现在能不能认出来」，认不出的直接说没标定。
     */
    fun plainLines(): List<String> {        val out = ArrayList<String>(5)
        out.add(
            if (doorMask() != 0 || brakeMask() != 0)
                "车内：踩刹车就是车内（用你车上量的位置）"
            else
                "车内：踩刹车就是车内（没标定，按默认位置判断）"
        )
        out.add("车外：${outModeText()}")
        out.add(
            if (doorMask() != 0) "主驾门：开合能认出来"
            else "主驾门：没标定，按默认位置判断"
        )
        out.add(
            if (doorAllMask() != 0) "四个车门：哪扇开都能认"
            else "四个车门：只认主驾，其它门没标定"
        )
        out.add(
            if (lockReady()) "锁态：上锁 / 解锁都能认"
            else "锁态：没标定，按默认值判断（你的车可能不上报）"
        )
        out.add(
            if (trunkReady()) "后备箱：开着 / 关着都能认"
            else "后备箱：没标定，仍按云端车况显示"
        )
        out.add(
            if (gearReady()) {
                val rn = if (gearRValue() >= 0 && gearNValue() >= 0) "P / R / N / D 四个都认"
                else "P / D 认，R / N 按默认推算（建议补标一次）"
                "档位：$rn"
            } else "档位：没标定（不影响 —— 车外会自动改用熄火 / 关门计时判）"
        )
        out.add(
            if (powerReady()) "上电：熄火 / 已上电都能认"
            else "上电：没标定，按默认值判断"
        )
        out.add("车内外怎么判：${cabinOrderText()}")
        return out
    }
}
