package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * ★★★ 2026-10-02（用户：「巴法云 ID 配置之后下面应该有个设置界面，他想点配置几个卡片，
 *   选上就行，选完之后显示正在建立或者是已开启状态。如果关闭一次再重新点开，就重新建立一次；
 *   重新建立的时候要保证卡片名称不能变，不然还得去小爱自定义训练里面重新配置」）。
 *
 * 把原先只在**服务器** bridge.py 里干的事搬进 App：
 *   · 建卡  POST https://pro.bemfa.com/v1/createTopic   {"uid","topic","type":1,"name"}
 *   · 删卡  POST https://pro.bemfa.com/v1/deleteTopic   {"uid","topic","type":1}
 *   · 列表  GET  https://apis.bemfa.com/vb/api/v2/allTopic?openID=<UID>&type=1
 * （参考实现见仓库 cloud/rebuild_cards.py，接口 2026-10-02 实测仍然有效。）
 *
 * ══ 三条硬约束 ══
 * 1. **卡名固定不变**：[ALL] 里的中文名与 动作表 的 CARD_NAMES 逐字一致。
 *    小爱自定义训练的「指令 → 设备」绑定认的就是这个名字，改名 = 训练全部失效。
 *    所以**已存在的卡一律跳过**，绝不 createTopic 覆盖 —— 连用户手改过的名字也不动
 *    （动作表 原话：「已存在的卡不覆盖，用户手改过的名字保持不动」）。
 * 2. **只碰表内的 topic**：删卡时若 topic 不在 [ALL] 里，直接跳过。
 *    用户在巴法云账号里可能还有别的设备，误删一次就是灾难。
 * 3. **建卡前先探针**：照 cloud/rebuild_cards.py 的安全顺序 ——
 *    先建一张探针卡并复查它真的出现在云端，不通过就**中止且不建任何卡**，
 *    避免「以为建好了、其实链路不通」。
 *
 * ⚠ 单张卡 = 单一功能，「关」方向一律无动作（动作表 定案）：
 *   这是防米家批量复位误触发的硬规则，建卡时不用管方向，语义由 App 侧 TOPIC_ACTIONS 决定。
 */
object BemfaCards {

    data class Card(val topic: String, val name: String, val desc: String)

    /**
     * ★ 固定卡片表（12 张）—— topic 与中文名必须与 动作表 的 T / CARD_NAMES 一致。
     *   改这里任何一个字，等于让用户的小爱训练失效。
     *
     * ★★★ 3.14.102（用户：「把所有卡片都建立成开关形式，不要做窗帘的那种开关，那种没用」）：
     *   巴法云/米家**按 topic 名字后三位判设备类型**（官方文档 speaker_mi.html）：
     *     001=插座 002=灯泡 003=风扇 004=传感器 005=空调 **006=开关** **009=窗帘**
     *   原先「解锁」用的是 `cardoor009` ⇒ 被当成**窗帘设备**，米家推送的是 `on#0`（带百分比位置），
     *   没有"点一下就动作"的按钮语义（实测日志 `cardoor009 收到「on#0」`）。
     *   现在改成 `cardoor006` = **开关**，其余 11 张本来就是 006。
     *   ⚠ **中文名「解锁」一个字没动** —— 小爱训练绑的是设备名，不是 topic。
     */
    val ALL: List<Card> = listOf(
        Card("carstart006", "启动车辆", "上电启动"),
        Card("carpower006", "熄火", "纯熄火，不捆绑其他动作"),
        Card("cartunk006", "开后备箱", "内部先解锁再开箱"),
        Card("carac18006", "空调18度", "18℃ / 10 分钟 / 3 档"),
        Card("carac006", "空调25度", "25℃ / 10 分钟 / 3 档"),
        Card("carac30006", "空调30度", "30℃ / 10 分钟 / 3 档"),
        Card("caracoff006", "关空调", "关闭空调"),
        Card("carflash006", "闪灯", "只闪灯，不鸣笛"),
        Card("carfind006", "寻车", "闪灯 + 鸣笛"),
        Card("cardoor006", "解锁", "开车门锁（★ 3.14.102 由 009 改为 006：开关设备）"),
        Card("carlock006", "锁车", "熄火 → 关空调 → 关窗 → 落锁"),
        Card("carwin006", "关车窗", "关闭四窗"),
    )

    /**
     * ★ 3.14.102：**已废弃的旧 topic → 新 topic**（改名对照表）。
     *
     *   `cardoor009` 是「解锁」的老名字（窗帘型）。改名的同时必须把旧卡删掉，
     *   否则巴法云账号里会同时存在"窗帘型的解锁"和"开关型的解锁"两张同名设备，
     *   米家里出现两个「解锁」，小爱训练会选错。
     *
     *   ⚠ 只删这一张老的；账号里其它设备一律不碰。
     */
    private val RETIRED_MAP: Map<String, String> = mapOf("cardoor009" to "cardoor006")

    /** 要清理的旧 topic 集合（见 [RETIRED_MAP]）。 */
    val RETIRED: Set<String> = RETIRED_MAP.keys

    private const val PREFS = "qinl_runtime"
    private const val KEY_SEL = "cards_selected"

    /**
     * 探针主题（与 12 张车控卡不冲突）。
     * ★ 3.14.102：`carprobe009` → **`carprobe006`** —— 009 是**窗帘**类型，
     *   建卡探针虽然几秒后就删，但那几秒里会被同步进米家、多出一个"重建探针"设备。
     *   改成 006（开关）后探针也干净。
     */
    private const val PROBE_TOPIC = "carprobe006"
    private const val PROBE_NAME = "重建探针"

    fun byTopic(t: String): Card? = ALL.firstOrNull { it.topic == t }

    // ═══════════ 自定义卡片（3.16.30）═══════════════════════════════════
    //
    //  ★★★ 用户 2026-10-17：「开启巴法云自定义卡片。可以自定义名称和执行命令。
    //      名称做成输入框，执行命令做成选择框。」
    //
    //  与固定 12 张卡的关系：
    //    · **固定卡不动**（小爱训练绑的就是那 12 个名字，改了等于全废）；
    //    · 自定义卡是**追加**的：用户自己起名 + 选一条动作，topic 自动生成；
    //    · 两类卡走完全相同的建卡 / 订阅 / 执行链路，没有任何特殊分支。
    //
    //  topic 规则（巴法云的硬规则，改不得）：
    //    · 8~12 位字母数字；
    //    · **末三位 = 设备类型**，006 = 开关（与固定卡一致，米家才有"点一下就动作"的按钮语义）；
    //    ⇒ 用 `carx` + 3 位序号 + `006`，共 10 位，例：`carx001006`。
    //
    //  ⚠ 名称**不保证唯一**是坑：小爱训练按"设备名"绑定，两张同名卡会绑错。
    //    addCustom 里强制去重。

    /** 一张自定义卡。 */
    data class Custom(
        val topic: String,
        val name: String,
        val action: String,
        val args: Map<String, String> = emptyMap(),
    )

    /** 「执行命令」下拉里的一项。 */
    data class CmdOption(
        val id: String,
        val label: String,
        val action: String,
        val args: Map<String, String> = emptyMap(),
    )

    /**
     * ★ 下拉框的数据源。
     *
     *  ⚠ `action` 必须与 [com.qinl.car.pub.byd.BydCar.CMDS]（账户直连）和
     *    [WatchCloud]（扫码通道）里的动作名**逐字一致** —— 3.16.29 那个
     *    `unknown_cmd 未知指令：air_vent` 就是动作名两边对不上造成的。
     *
     *  空调三档拆成三条，理由与固定卡相同：载荷里的温度会污染指令。
     */
    val CMD_OPTIONS: List<CmdOption> = listOf(
        CmdOption("lock", "锁车（含联动）", "lock"),
        CmdOption("unlock", "解锁", "unlock"),
        CmdOption("start", "启动车辆", "start"),
        CmdOption("off", "熄火", "off"),
        CmdOption("trunk_open", "开后备箱", "trunk_open"),
        CmdOption("trunk_close", "关后备箱", "trunk_close"),
        CmdOption("ac18", "开空调 18℃", "ac_on", mapOf("temp" to "18", "min" to "10", "wind" to "3")),
        CmdOption("ac25", "开空调 25℃", "ac_on", mapOf("temp" to "25", "min" to "10", "wind" to "3")),
        CmdOption("ac30", "开空调 30℃", "ac_on", mapOf("temp" to "30", "min" to "10", "wind" to "3")),
        /* ★★★ 3.24.22（用户 2026-11-17）：「小爱卡片里面的空调，用户新建卡片的时候，
           让空调温度可以自定义 + 内循环」。
           ⇒ 这一项的温度 / 循环由前端弹层里的滑条和「内/外循环」选择覆盖，
             见 [addCustom] 的 extra 参数与 WebBridge.cardsCustomAddEx。
           args 里仍给一套默认值，避免前端没传时发出裸 ac_on（车机会按 22℃ 默认开）。 */
        CmdOption("ac_custom", "开空调（自定义）", "ac_on",
            mapOf("temp" to "24", "min" to "10", "wind" to "3", "cycle" to "2")),
        CmdOption("ac_off", "关空调", "ac_off"),
        CmdOption("windows", "关车窗", "windows"),
        CmdOption("air_vent", "车窗透气", "air_vent"),
        CmdOption("flash", "闪灯（不鸣笛）", "flash"),
        CmdOption("find", "寻车（闪灯+鸣笛）", "find"),
    )

    private const val KEY_CUSTOM = "cards_custom"

    /** 自定义卡上限 —— 巴法云免费账号设备数有限，留 10 张足够且不会撑爆。 */
    const val MAX_CUSTOM = 10

    /** 读本机自定义卡（不联网）。坏数据一律丢弃，绝不让它拖垮整张列表。 */
    fun customs(ctx: Context): List<Custom> = try {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CUSTOM, null)
        if (raw.isNullOrBlank()) emptyList() else {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val t = o.optString("topic", "").trim()
                val n = o.optString("name", "").trim()
                val a = o.optString("action", "").trim()
                if (t.isEmpty() || n.isEmpty() || a.isEmpty()) return@mapNotNull null
                val m = LinkedHashMap<String, String>()
                o.optJSONObject("args")?.let { ja ->
                    for (k in ja.keys()) m[k] = ja.optString(k, "")
                }
                Custom(t, n, a, m)
            }
        }
    } catch (_: Throwable) {
        emptyList()
    }

    fun setCustoms(ctx: Context, list: List<Custom>) {
        try {
            val arr = JSONArray()
            for (c in list) {
                val o = JSONObject()
                    .put("topic", c.topic).put("name", c.name).put("action", c.action)
                if (c.args.isNotEmpty()) {
                    val ja = JSONObject()
                    for ((k, v) in c.args) ja.put(k, v)
                    o.put("args", ja)
                }
                arr.put(o)
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_CUSTOM, arr.toString()).apply()
        } catch (_: Throwable) {}
    }

    /** 找一个没被占用的 topic（固定卡 / 已废弃卡 / 已有自定义卡都算占用）。 */
    fun newTopic(ctx: Context): String? {
        val used = (ALL.map { it.topic } + RETIRED + customs(ctx).map { it.topic }).toSet()
        for (i in 1..99) {
            val t = "carx" + i.toString().padStart(3, '0') + "006"
            if (t !in used) return t
        }
        return null
    }

    /**
     * 新增一张自定义卡（只写本机；云端建卡仍走 [enable]）。
     *
     * ★ 3.24.22：新增 [extra] —— 前端弹层里选的温度 / 循环等参数，**覆盖**命令自带的默认 args。
     *   例：选「开空调（自定义）」+ 26℃ + 内循环 ⇒ extra = {temp:26, cycle:1}。
     * @return Pair(是否成功, 给用户看的话)
     */
    fun addCustom(
        ctx: Context, name: String, optId: String,
        extra: Map<String, String> = emptyMap(),
    ): Pair<Boolean, String> {
        val n = name.trim()
        if (n.isEmpty()) return false to "卡片名称不能为空"
        if (n.length > 12) return false to "名称最多 12 个字（巴法云设备名有长度限制）"
        val opt = CMD_OPTIONS.firstOrNull { it.id == optId } ?: return false to "请选择一个执行命令"
        val list = customs(ctx).toMutableList()
        if (list.size >= MAX_CUSTOM) return false to "最多 $MAX_CUSTOM 张自定义卡片"
        if (list.any { it.name == n }) return false to "已经有同名卡片「$n」，小爱会绑错，换个名字"
        val topic = newTopic(ctx) ?: return false to "没有可用的主题编号了"
        // ★ 3.24.22：extra 覆盖默认参数；只收非空值，避免把空串写进指令
        val args = LinkedHashMap(opt.args)
        for ((k, v) in extra) if (v.isNotBlank()) args[k] = v.trim()
        list.add(Custom(topic, n, opt.action, args))
        setCustoms(ctx, list)
        // 新建的卡默认勾上 —— 用户既然建了，就是要用它。
        setSelected(ctx, selected(ctx) + topic)
        AppLog.add("小爱卡片：新增自定义卡「$n」→ $topic（${opt.action} $args）")
        return true to "已添加「$n」，点「开启所选」才会在巴法云建卡"
    }

    /** 删除一张自定义卡（只删本机配置；云端卡由 [disable] 删）。 */
    fun removeCustom(ctx: Context, topic: String): Boolean {
        val list = customs(ctx).toMutableList()
        val hit = list.firstOrNull { it.topic == topic } ?: return false
        list.remove(hit)
        setCustoms(ctx, list)
        setSelected(ctx, selected(ctx) - topic)
        AppLog.add("小爱卡片：已删除自定义卡「${hit.name}」（$topic）")
        return true
    }

    /**
     * 改名。⚠ 云端卡名是**建卡时**写进去的 —— 光改本地不会变，
     * 所以这里只改本地，界面会提示「需重新建卡才对云端生效」。
     */
    fun renameCustom(ctx: Context, topic: String, name: String): Pair<Boolean, String> {
        val n = name.trim()
        if (n.isEmpty()) return false to "卡片名称不能为空"
        if (n.length > 12) return false to "名称最多 12 个字"
        val list = customs(ctx).toMutableList()
        val i = list.indexOfFirst { it.topic == topic }
        if (i < 0) return false to "找不到这张卡"
        if (list.any { it.name == n && it.topic != topic }) return false to "已经有同名卡片「$n」"
        list[i] = list[i].copy(name = n)
        setCustoms(ctx, list)
        AppLog.add("小爱卡片：自定义卡 $topic 改名为「$n」（云端需重新建卡才生效）")
        return true to "已改名；要让它在小爱里生效，需「关闭」再「开启所选」重建这张卡"
    }

    fun customByTopic(ctx: Context, t: String): Custom? =
        try { customs(ctx).firstOrNull { it.topic == t } } catch (_: Throwable) { null }

    /** 巴法云 UID（= MQTT clientId = 账号私钥）。 */
    fun uid(): String = try {
        CredentialManager.get(CredentialManager.BEMFA_UID).trim()
    } catch (_: Throwable) {
        ""
    }

    // ── 勾选（用户意图，只存本机）───────────────────────────────────────

    /**
     * 用户勾了哪几张卡；从未勾选过 → 默认全选（第一次用一键建齐）。
     *
     * ★ 3.14.102：**老配置自动迁移**。用户上次存的勾选里若有已废弃的 topic
     *   （`cardoor009`），在这里换成新 topic（`cardoor006`）——
     *   否则改名后那张卡会被 `byTopic != null` 过滤掉，
     *   用户不重新勾一次就永远建不出新的「解锁」。
     */
    fun selected(ctx: Context): Set<String> = try {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SEL, null)
        // ★ 3.16.30：自定义卡也算「表内」—— 否则用户新建的卡会被下面的过滤条件直接抹掉。
        val customSet = customs(ctx).map { it.topic }.toSet()
        if (raw == null) {
            ALL.map { it.topic }.toSet() + customSet
        } else {
            val set = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
            for ((old, new) in RETIRED_MAP) if (set.remove(old)) set.add(new)
            set.filter { byTopic(it) != null || it in customSet }.toSet()
        }
    } catch (_: Throwable) {
        ALL.map { it.topic }.toSet()
    }

    fun setSelected(ctx: Context, topics: Set<String>) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_SEL, topics.joinToString(",")).apply()
        } catch (_: Throwable) {}
    }

    /** 给界面渲染用：12 张固定卡 + 自定义卡 + 勾选态 + 可选动作表（全部不联网）。 */
    fun tableJson(ctx: Context): String = try {
        val sel = selected(ctx)
        val arr = JSONArray()
        for (c in ALL) {
            arr.put(
                JSONObject()
                    .put("topic", c.topic)
                    .put("name", c.name)
                    .put("desc", c.desc)
                    .put("sel", sel.contains(c.topic))
            )
        }
        // ★ 3.16.30：自定义卡（带 action / 命令中文名，界面要显示"这张卡干嘛"）
        val cArr = JSONArray()
        for (c in customs(ctx)) {
            // ⚠ 反查要**带 args 比**：ac_on 有 18/25/30 三档，只比 action 会把三档都认成第一条。
            val opt = CMD_OPTIONS.firstOrNull { it.action == c.action && it.args == c.args }
                ?: CMD_OPTIONS.firstOrNull { it.action == c.action }
            cArr.put(
                JSONObject()
                    .put("topic", c.topic)
                    .put("name", c.name)
                    .put("action", c.action)
                    .put("optId", opt?.id ?: c.action)      // 编辑时下拉要靠它回显
                    .put("label", opt?.label ?: c.action)
                    .put("sel", sel.contains(c.topic))
            )
        }
        // ★ 下拉框数据源：id + 中文名（action 不必给前端，避免两边各记一套）
        val oArr = JSONArray()
        for (o in CMD_OPTIONS) oArr.put(JSONObject().put("id", o.id).put("label", o.label))
        JSONObject().put("cards", arr).put("customs", cArr).put("options", oArr).toString()
    } catch (_: Throwable) {
        "{\"cards\":[],\"customs\":[],\"options\":[]}"
    }

    // ── 云端读写 ──────────────────────────────────────────────────────

    /** 拉云端已有卡（阻塞，勿在主线程调）。失败（UID 错/网络不通）返回 null。 */
    fun cloudTopics(uid: String): List<String>? {
        if (uid.isEmpty()) return null
        val txt = http(
            "GET",
            "https://apis.bemfa.com/vb/api/v2/allTopic?openID=$uid&type=1",
            null
        ) ?: return null
        return try {
            val root = JSONObject(txt)
            var node: Any? = root.opt("data")
            if (node is JSONObject) node = node.opt("data")   // 有的版本套两层 data
            val arr = node as? JSONArray
            if (arr != null) {
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val t = o.optString("topic", "")
                    if (t.isNotEmpty()) out.add(t)
                }
                out
            } else if (root.optInt("code", -1) == 0) {
                emptyList()          // 成功但账号里一张卡都没有
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * ★ 客户需求（2026-10-29）「巴法云双向」：只确保**状态上报 topic** 存在。
     *
     * 为什么单独一个方法：[enable] 要求 `want` 非空（它是"用户勾了哪几张卡就建哪几张"），
     * 而"打开状态回传"这个动作没有任何勾选 —— 直接调 enable(emptyList()) 会被它挡回来。
     * 这里只建这一张、不探针、不动任何其它卡（幂等：已存在直接返回 true）。
     */
    fun ensureStateTopic(uid: String): Boolean {
        if (uid.isEmpty()) return false
        return try {
            val cloud = cloudTopics(uid) ?: return false
            if (BemfaState.TOPIC in cloud) return true
            val ok = create(uid, BemfaState.TOPIC, "车辆状态")
            AppLog.add("小爱卡片：${if (ok) "已建立" else "建立失败"}「车辆状态」(${BemfaState.TOPIC})")
            ok
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 确保某条 topic 在账号里存在（幂等；不探针、不删任何卡、不动其它设备）。
     *
     * ★ 客户需求（2026-10-29）「巴法云同步」用的：配置存档主题 `qinlcarconf`
     *   既不是车控卡、也不是状态卡，不属于任何一张表，所以单独走这个入口建。
     * @return 建成功或本来就有 = true
     */
    fun ensureTopic(uid: String, topic: String, name: String): Boolean {
        if (uid.isEmpty()) return false
        return try {
            val cloud = cloudTopics(uid) ?: return false
            if (topic in cloud) return true
            val ok = create(uid, topic, name)
            AppLog.add("小爱卡片：${if (ok) "已建立" else "建立失败"}「$name」（$topic）")
            ok
        } catch (_: Throwable) {
            false
        }
    }

    /** 建卡（[create] 的公开包装，给 [BemfaSync] 在已有云端列表时省一次查询用）。 */
    fun createTopic(uid: String, topic: String, name: String): Boolean = create(uid, topic, name)

    private fun create(uid: String, topic: String, name: String): Boolean {
        val body = JSONObject()
            .put("uid", uid).put("topic", topic).put("type", 1).put("name", name)
            .toString()
        val txt = http("POST", "https://pro.bemfa.com/v1/createTopic", body) ?: return false
        return try { JSONObject(txt).optInt("code", -1) == 0 } catch (_: Throwable) { false }
    }

    private fun delete(uid: String, topic: String): Boolean {
        val body = JSONObject().put("uid", uid).put("topic", topic).put("type", 1).toString()
        val txt = http("POST", "https://pro.bemfa.com/v1/deleteTopic", body) ?: return false
        return try { JSONObject(txt).optInt("code", -1) == 0 } catch (_: Throwable) { false }
    }

    // ── 开启 / 关闭 ───────────────────────────────────────────────────

    /**
     * 开启：把 [want] 里**云端缺的**卡建出来（已有的跳过，名字原样不动）。
     * ★ 3.16.30：`want` 现在可以包含**自定义卡**（名字取用户填的那个）。
     * @param onStep (topic, 文案, 是否成功, 已完成数, 总数)
     * @return 全部成功 = true
     */
    fun enable(
        ctx: Context,
        uid: String,
        want: List<String>,
        onStep: (String, String, Boolean, Int, Int) -> Unit
    ): Boolean {
        val total = want.size
        if (total == 0) {
            onStep("", "没有勾选任何卡片", false, 0, 0)
            return false
        }
        // 固定卡 + 自定义卡的**统一取名**入口（建卡时写进巴法云的就是这个字符串）
        val customMap = customs(ctx).associateBy { it.topic }
        // ★ 客户需求（2026-10-29）：状态上报 topic 不在 [ALL] 里（它不是"点了会动作"的开关卡），
        //   但建卡时要给它一个中文名 —— 巴法云控制台里看到的是这个。
        fun nameOf(t: String): String? = byTopic(t)?.name ?: customMap[t]?.name
            ?: if (t == BemfaState.TOPIC) "车辆状态" else null
        val cloud = cloudTopics(uid)
        if (cloud == null) {
            onStep("", "读不到云端卡片列表 —— 巴法云 UID 是否正确？网络通不通？", false, 0, total)
            return false
        }
        val missing = want.filter { it !in cloud }
        /* ★★★ 客户需求（2026-10-29）「巴法云要双向」：
           状态上报用的 topic 必须**在巴法云账号里真实存在**，publish 才不会被丢弃。
           它不放进 [ALL]（那是"点了会控车"的开关卡清单，车辆状态不是可触发设备，
           混进去等于让用户在勾选列表里看到一张点了没反应的卡），
           这里**单独静默建**，也不占用户的勾选进度（否则进度会显示 13/12）。 */
        if (BemfaState.TOPIC !in cloud) {
            val okState = try { create(uid, BemfaState.TOPIC, "车辆状态") } catch (_: Throwable) { false }
            AppLog.add("小爱卡片：状态 topic ${if (okState) "已建立" else "建立失败"}（${BemfaState.TOPIC}，状态回传用）")
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
        }
        onStep("", "云端已有 ${cloud.size} 张，本次需新建 ${missing.size} 张", true, 0, total)

        // ★ 3.14.102：先清掉**已废弃的旧 topic**（改名前的窗帘型「解锁」= cardoor009），
        //   否则米家里会同时冒出两个「解锁」。
        val retired = cloud.filter { it in RETIRED }
        for (t in retired) {
            if (delete(uid, t)) {
                onStep(t, "已清理改名前的老卡「$t」", true, 0, total)
                AppLog.add("小爱卡片：已删除废弃 topic $t")
            } else {
                onStep(t, "老卡「$t」删除失败，请在巴法云控制台手动删除，否则米家会有两个同名设备", false, 0, total)
            }
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
        }

        // ★ 探针：先证明「建卡」这条路真的通，再动真格（照 rebuild_cards.py 的安全顺序）
        if (missing.isNotEmpty()) {
            val created = create(uid, PROBE_TOPIC, PROBE_NAME)
            val seen = if (created) cloudTopics(uid)?.contains(PROBE_TOPIC) == true else false
            try { delete(uid, PROBE_TOPIC) } catch (_: Throwable) {}
            if (!seen) {
                onStep("", "建卡链路自检失败，已中止（一张卡都没动，旧配置安全）", false, 0, total)
                return false
            }
        }

        var done = 0
        var allOk = true
        for (t in want) {
            val nm = nameOf(t) ?: continue          // 只认固定表 / 自定义表里的 topic
            if (t in cloud) {
                done++
                onStep(t, "已存在，保持原名不动", true, done, total)
                continue
            }
            if (create(uid, t, nm)) {
                done++
                onStep(t, "已建立「$nm」", true, done, total)
            } else {
                allOk = false
                onStep(t, "建立失败（云端没接受）", false, done, total)
            }
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
        }

        // 复查：建完再拉一次列表，缺一张都算没成功
        val after = cloudTopics(uid)
        if (after != null) {
            val miss = want.filter { it !in after }
            if (miss.isNotEmpty()) {
                allOk = false
                onStep("", "复查仍有 ${miss.size} 张没建上：${miss.joinToString("、")}", false, done, total)
            }
        }
        AppLog.add("小爱卡片：开启完成 ok=$allOk 目标=${want.size} 张")
        return allOk
    }

    /**
     * 关闭：删除 [want] 里的卡（再开启时会按**固定名字**重建）。
     * ⚠ 只删 [ALL] 与**自定义表**内的 topic —— 账号里其它设备一律不动。
     */
    fun disable(
        ctx: Context,
        uid: String,
        want: List<String>,
        onStep: (String, String, Boolean, Int, Int) -> Unit
    ): Boolean {
        val customMap = customs(ctx).associateBy { it.topic }
        fun nameOf(t: String): String? = byTopic(t)?.name ?: customMap[t]?.name
        val targets = want.filter { nameOf(it) != null }
        val total = targets.size
        if (total == 0) {
            onStep("", "没有勾选任何卡片", false, 0, 0)
            return false
        }
        var done = 0
        var allOk = true
        for (t in targets) {
            val nm = nameOf(t) ?: continue
            if (delete(uid, t)) {
                done++
                onStep(t, "已删除「$nm」", true, done, total)
            } else {
                allOk = false
                onStep(t, "删除失败", false, done, total)
            }
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
        }
        AppLog.add("小爱卡片：关闭完成 ok=$allOk 目标=$total 张")
        return allOk
    }

    // ── HTTP（HttpURLConnection，离线构建不加依赖）──────────────────────

    private fun http(method: String, urlStr: String, body: String?): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection)
            conn.requestMethod = method
            conn.connectTimeout = 12_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "qinl-car")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } catch (t: Throwable) {
            AppLog.add("小爱卡片：请求失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }
}
