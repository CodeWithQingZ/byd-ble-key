package com.qinl.car.pub.byd

import com.qinl.car.pub.AppLog

/**
 * 「品牌通道自适应」—— 让包体的品牌身份跟随**服务端登录响应下发的品牌键**，
 * 从而使任意品牌的车辆都能被本包正常控制。
 *
 * ═══ 为什么需要它 ═══
 * `com.qinl.car.pub` 这个包被 BYD 各品牌共用（王朝网 / 海洋网 / 腾势 / 方程豹 / 仰望）。
 * **云端按「品牌 + 车架号」判受理与否** —— 只要包体品牌与车辆品牌不一致，控车链第一步就被拒：
 * ```
 * POST /vehicle/vehicleswitch/verifyControlPassword  →  code=246  云服务未开通
 * ```
 * 而**读接口只认「账号 + VIN」**，不受品牌影响。于是症状极具辨识度：
 * **能看不能控** —— 车况 / 定位 / 行程全正常，一解锁 / 启动 / 开空调就报「云服务未开通」。
 *
 * ═══ 品牌在请求里只有 3 个落点（全在 [BydConfig]）═══
 * | 落点 | 去向 |
 * |---|---|
 * | `targetBrand`  | 请求体字段 |
 * | `vehicleBrand` | [BydCloud.buildCnTokenOuterEnvelope] 的**签名串内部** |
 * | `brandFlag`    | HTTP 头 `BrandFlag` |
 *
 * ⚠ `vehicleBrand` 在**签名串**里 —— 只改 HTTP 头是没用的，签名会对不上。
 *   三个落点必须一起改，所以这里做成"一次覆盖三个"，而不是散在各处各改各的。
 *
 * ═══ 做法 ═══
 * 登录响应里 `token.superBindRelationDtoMap` 的 **key 就是品牌数字键**（`"1"`~`"5"`）。
 * [pickBrandValue] 在登录时挑出该账号实际所属的品牌键（优先 `"1"`，否则第一个非空键），
 * 写进 [brandKey] / [brandName]；三个落点助手有覆盖就用覆盖值。
 * ⇒ **换一辆车、换一个品牌，都不需要改任何代码**，服务端说什么就是什么。
 *
 * ═══ 来源 ═══
 * 移植自外部补丁《BYD_品牌通道自适应补丁》（2026-10-09 用户转来）。
 * 原版是**打 APK 的 实现代码 补丁**（改 `BydConfig` 的三个 getter），这里是**行为等价的 Kotlin 落地**：
 * 我们不改 data class 的 getter（Kotlin 的 `val` 生成字段直读、改不了），
 * 而是让 `BydCloud` 的引用点走本 object —— 语义相同（「有覆盖值就用覆盖值，否则回落原字段」）。
 *
 * ═══ 边界（与原补丁一致）═══
 * 1. **自适应是服务端驱动的**：服务端不下发品牌键 ⇒ 覆盖保持空 ⇒ 回落本地配置
 *    ⇒ 行为退化为「未打补丁」（**该退化是安全的**，但会重新出现 246）。
 * 2. [setBrandOverride] 收的是**数字键字符串**（`"1"`~`"5"`），**不是** `"denza"` 这种品牌名。
 * 3. **登出 / 换账号必须 [reset]** —— 不同账号可能不同品牌。
 * 4. **登录请求本身**仍用本地配置品牌（读接口不认品牌），覆盖只作用于**登录之后**的请求。
 */
object BrandOverride {

    /** 服务端下发的品牌数字键（`"1"`~`"5"`）；空 = 未自适应，三个落点助手回落本地配置。 */
    @Volatile
    var brandKey: String = ""
        private set

    /** 品牌键映射出的英文名（`dynasty`/`ocean`/…），用于 `BrandFlag` 头；空 = 回落本地配置。 */
    @Volatile
    var brandName: String = ""
        private set

    // ── 三个落点（有覆盖用覆盖，否则回落 config 原字段）──────────────────

    fun targetBrand(config: BydConfig): String =
        brandKey.takeIf { it.isNotEmpty() } ?: config.targetBrand

    fun vehicleBrand(config: BydConfig): String =
        brandKey.takeIf { it.isNotEmpty() } ?: config.vehicleBrand

    fun brandFlag(config: BydConfig): String =
        brandName.takeIf { it.isNotEmpty() } ?: config.brandFlag

    // ── 自适应核心 ──────────────────────────────────────────────────────

    /**
     * 从登录响应的「绑定表」里挑品牌键并**立即生效**：
     *   ① 优先取 key `"1"` 对应的那个 key（各家 token 里约定的品牌位）；
     *   ② 取不到就退回**第一个非空键**；
     *   ③ 一个键都没有 → 不覆盖（回落本地配置，行为退化为「未打补丁」）。
     *
     * ★ 3.15.90（拆职责，修复「非王朝车控车 246」）：rel 表是**账号**维度的绑定表，
     *   品牌键的权威是**车辆**维度（[setBrandOverrideByVehicle] / [setBrandOverrideByModel]）。
     *   实机 rel 表 **5 个键 userId 全非空**（1:8位 2:8位 3:19位 4:19位 5:19位）⇒
     *   「第一个 userId 非空键」恒 = `1`（王朝）⇒ 原逻辑**每次登录**都把按车型名
     *   校正好的品牌覆盖回王朝 ⇒ 钛3/U8/腾势车控车第一步 `246 云服务未开通`。
     *   实锤（钛3，2026-10-12）：21:18 车辆列表判成 5/fangchengbao →
     *   21:20 重新登录覆盖回 1/dynasty → 21:22 控车 verifyControlPassword 回 246。
     *   ⇒ 现在**只在 brandKey 为空**（首次登录 / 刚 [reset]）时用 rel 表设初始值；
     *     非空 = 车辆维度已校正过，一律保留。
     *
     * @return 被选中品牌键对应的 **value**（`parseCnLoginResponse` 要的是那张子表）；
     *         没挑到 → null。
     */
    fun pickBrandValue(map: Map<*, *>?): Any? {
        if (map == null) return null
        logDiagKeys(map)
        var firstKey: Any? = null
        var firstVal: Any? = null
        var key1: Any? = null
        var uidKey: Any? = null
        var uidVal: Any? = null
        val diag = StringBuilder()
        for (k in map.keys) {
            if (k == null) continue
            val v = map[k]
            if (firstKey == null) {
                firstKey = k
                firstVal = v
            }
            if (key1 == null && "1" == k.toString()) key1 = k
            // 官方口径：用 `rel[targetBrand].userId` 取账号自己那行，取不到才回落 superId
            // ⇒「userId 非空」才是"这个品牌属于本账号"的信号，仅凭 key 有值判不出来。
            val uid = (v as? Map<*, *>)?.get("userId")?.toString()?.trim().orEmpty()
            if (diag.isNotEmpty()) diag.append(' ')
            diag.append(k).append(":uid=").append(if (uid.isEmpty()) "空" else uid.length.toString() + "位")
            if (uidKey == null && uid.isNotEmpty()) {
                uidKey = k
                uidVal = v
            }
        }
        AppLog.add("[品牌诊断] 各品牌键 userId 非空情况 → $diag")
        // ★ 3.15.90（拆职责）：品牌键权威在车辆维度，rel 表只给「空 brandKey」当初始值。
        if (brandKey.isEmpty()) {
            // ① 账号真正归属的品牌（初始猜法）：rel 里第一个 userId 非空的键。
            if (uidKey != null) {
                setBrandOverride(uidKey)
                return uidVal
            }
            // ② 全空 → 保底取 key "1"（王朝网，最常见）。
            if (key1 != null) {
                setBrandOverride(key1)
                return map[key1]
            }
            // ③ 再保底：第一个键。
            if (firstKey != null) {
                setBrandOverride(firstKey)
                return firstVal
            }
        } else {
            AppLog.add("[品牌诊断] 保留车辆维度品牌键=$brandKey/$brandName（登录 rel 表不再覆盖）")
        }
        // 返回值仍按原优先级挑行（登录解析 userId 用），只是**不再**顺手设品牌键。
        if (uidKey != null) return uidVal
        if (key1 != null) return map[key1]
        if (firstKey != null) return firstVal
        return null
    }

    /**
     * 生效品牌覆盖。传**数字键字符串**（`"1"`~`"5"`），内部经 [mapBrandFlag] 转品牌名。
     * 传 null 不做任何事（保守：宁可不覆盖，也不要写一个假品牌进去）。
     */
    fun setBrandOverride(key: Any?) {
        if (key == null) return
        val s = key.toString()
        brandKey = s
        brandName = mapBrandFlag(s)
        AppLog.add("[品牌诊断] 生效品牌键=$brandKey 品牌名=$brandName")
    }

    /**
     * ★ 3.15.41：用**当前车**的品牌号校正覆盖（比"从账号 rel 表猜"更准）。
     *
     * 为什么需要：`superBindRelationDtoMap` 是**账号**维度的绑定表，多品牌账号 5 个键
     * 可能都在，仅凭它无法判断"当前这辆车"属于哪个品牌 ⇒ 实机出现过「腾势车判成仰望」。
     * 车辆列表里每辆车自带品牌号（`vehicleBrand`，实机唐 DM-i=1 佐证），故以车为准。
     *
     * @param vehicleBrand 只接受 `"1"`~`"5"` 单个数字键；其它值（中文车系名 / 空）
     *                     一律忽略，保守不动，绝不写一个假品牌进去。
     */
    fun setBrandOverrideByVehicle(vehicleBrand: String?) {
        val s = vehicleBrand?.trim().orEmpty()
        if (s.length != 1 || s[0] !in '1'..'5') return
        if (s == brandKey) return
        AppLog.add("[品牌诊断] 按当前车品牌校正：$brandKey/$brandName → $s/${mapBrandFlag(s)}")
        brandKey = s
        brandName = mapBrandFlag(s)
    }

    /**
     * ★ 3.15.43：按**车型名**推断品牌键。
     *
     * 为什么必须换判据：3.15.41 用「rel 表里第一个 userId 非空的键」，但实机
     * `superBindRelationDtoMap` 是 **5 个键 userId 全非空**（1:8位 2:8位 3:19位 4:18位 5:19位）
     * ⇒ 永远取到 `1`（王朝）⇒ **方程豹/仰望/腾势车全被判成王朝 → 控车第一步 246 云服务未开通**。
     * 车辆列表 `getAllListByUserId` 又**没有** vehicleBrand 字段（实机确认）⇒ 改看车型名。
     *
     * 实机样本（2026-10-10 群测）：王朝/海洋车正常，钛3/钛7/仰望U8/腾势N8L 全 246
     * ⇒ 恰好都是「非王朝/海洋」品牌，与「品牌被判错」完全吻合。
     *
     * 只认**高置信关键词**；认不出就**不动**（保持现有覆盖），绝不瞎猜。
     */
    fun setBrandOverrideByModel(modelName: String?) {
        val k = guessBrandKeyByModel(modelName) ?: return
        if (k == brandKey) return
        AppLog.add("[品牌诊断] 按车型名判品牌：$brandKey/$brandName → $k/${mapBrandFlag(k)}（车型=${modelName?.trim()}）")
        brandKey = k
        brandName = mapBrandFlag(k)
    }

    /** 车型名 → 品牌键（"1"~"5"）；认不出返回 null。顺序敏感：先专属品牌，后王朝/海洋。 */
    private fun guessBrandKeyByModel(raw: String?): String? {
        val m = raw?.trim().orEmpty()
        if (m.isEmpty()) return null
        fun has(vararg ks: String) = ks.any { m.contains(it, true) }
        // 方程豹：钛3 / 钛7 / 豹5 / 豹8
        if (has("方程豹", "钛3", "钛7", "豹5", "豹8")) return "5"
        // 仰望：U7 / U8 / U9
        if (has("仰望", "U7", "U8", "U9")) return "4"
        // 腾势：D9 / N7 / N8 / N9 / Z9
        if (has("腾势", "D9", "N7", "N8", "N9", "Z9")) return "3"
        // 海洋网：宋PLUS 属海洋网（实机 vehicleBasic.vehicleBrand=2 佐证）
        if (has("海洋", "海豹", "海豚", "海狮", "海鸥", "驱逐舰", "护卫舰", "宋PLUS")) return "2"
        // 王朝网
        if (has("王朝", "汉", "唐", "宋", "秦", "元", "夏")) return "1"
        return null
    }

    /** 数字键 → 品牌英文名；未知键 → 空串（调用方据此回落本地配置）。 */
    fun mapBrandFlag(key: String?): String = when (key) {
        "1" -> "dynasty"       // 王朝网
        "2" -> "ocean"         // 海洋网
        "3" -> "denza"         // 腾势
        "4" -> "yangwang"      // 仰望（官方 _mqtt.py: 4=yangwangEmqBroker）
        "5" -> "fangchengbao"  // 方程豹（官方 _mqtt.py: 5=fangchengbaoEmqBroker）
        else -> ""
    }

    /**
     * ★ 3.16.x（用户「品牌获取之后还要获取车型和年份」）：品牌键 → **中文名**（界面显示用）。
     *
     * 与 [mapBrandFlag]（英文名，供 BrandFlag 头）同源成对：
     * 1=王朝网 / 2=海洋网 / 3=腾势 / 4=仰望 / 5=方程豹
     * （官方 _mqtt.py 的 4=yangwangEmqBroker、5=fangchengbaoEmqBroker 亦佐证）。
     * 未知键 / null → 返回 null（**不猜**，调用方按「无品牌」处理，绝不编造）。
     */
    fun brandCn(key: String?): String? = when (key) {
        "1" -> "王朝网"
        "2" -> "海洋网"
        "3" -> "腾势"
        "4" -> "仰望"
        "5" -> "方程豹"
        else -> null
    }

    /**
     * 诊断：把服务端下发的品牌键原样记一行。
     *
     * 为什么必要：品牌键「长什么样」以前从没被记录过 —— 万一某天服务端改了下发结构，
     * 没有这一行就只能看到"控车又 246 了"，完全查不到根因。
     */
    fun logDiagKeys(map: Map<*, *>?) {
        if (map == null) return
        AppLog.add("[品牌诊断] 绑定表品牌键=" + map.keys.toString())
    }

    /** 登出 / 换账号时清掉（不同账号可能不同品牌）。 */
    fun reset() {
        brandKey = ""
        brandName = ""
        ownerKey = ""
    }

    /** 当前品牌覆盖归属的账号（打码键），供 [resetIfAccountChanged] 判断换号。 */
    @Volatile
    private var ownerKey: String = ""

    /**
     * ★ 3.15.90：登录时按账号清品牌 —— **同账号重登不清**。
     *
     * 为什么：原 `login()` 无条件 [reset] ⇒ 每次会话重建品牌都归零 ⇒ rel 表初始值
     * （第一个 userId 非空键 = 王朝）再次生效 ⇒ 把车辆维度校正好的品牌覆盖回王朝
     * （钛3 实锤：21:18 判成 5 → 21:20 重登清空+设回 1 → 21:22 控车 246）。
     * 同账号重登时车辆没变，品牌键保留才是对的；**换账号**仍必须清（防跨号污染）。
     */
    fun resetIfAccountChanged(accountKey: String?) {
        val k = accountKey?.trim().orEmpty()
        if (ownerKey.isEmpty()) {
            ownerKey = k
            return
        }
        if (k.isNotEmpty() && k != ownerKey) {
            brandKey = ""
            brandName = ""
            ownerKey = k
            AppLog.add("[品牌诊断] 账号已切换 → 品牌覆盖已清空")
        }
    }
}
