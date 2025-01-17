package com.qinl.car.pub.widget

import android.content.Context
import com.qinl.car.pub.R
import java.io.File

/**
 * ★★★ 2026-10-16（用户：「再搞一个安卓卡片，卡片背景要能自定义替换」）★★★
 *
 * 桌面小组件配置中枢 —— 设置页（[WidgetSettingsActivity]）写入，渲染（[CarWidgetProvider]）读取。
 *
 * 配置存独立 prefs `qinl_widget_cfg`（与车况缓存 `qinl_runtime` 分开：车况每次刷新整段重写，
 * 配置不属于它）。四个键：
 *   · `bg_alpha` 0-100（默认 100）—— 不透明度，见 [bgResOf] 的 11 档就近映射；
 *   · `slots`    CSV（默认 `smart_lock,trunk,smart_ac,off`）—— **4 个固定键位**各自绑定的功能；
 *   · `bg_type`  0 = 纯色底（默认）/ 1 = 自定义图片；
 *   · 图片本体**不入 prefs**，落在 App 私有目录 `filesDir/widget_bg.png`（见 [BG_FILE]）。
 *
 * ⚠ 为什么图片不按参考实现那样 base64 塞 prefs：一张 512px 宽的图 base64 后可达数百 KB，
 *   SharedPreferences 每次 commit 都要整份序列化 + 常驻内存；而 widget 渲染只需要一个 Bitmap。
 *   落文件 + 进程内缓存（按文件 lastModified 失效）既省内存，也避免 prefs 膨胀拖慢整个 App。
 *
 * [CATALOG] 是**唯一**的功能目录（设置页选择列表 + Provider 渲染共用）：
 * 14 项 = 2 个智能钮（车门锁 / 空调，随车况自动切换图标与命令）+ 车辆页其余固定控车键
 * （解锁、锁车、开/关空调、闪灯鸣笛、闪灯、关车窗、开后备箱、远程启动、一键熄火）
 * + 2 个本机开关（走近解锁 / 临时下车，Kind.TOGGLE，3.20.31 加）。
 * 云端链路支持性已核对 `byd/BydCar.kt` 命令表（unlock/lock/windows/flash/find/start/off/
 * trunk_open/ac_on/ac_off 全在）；官方清单里的「关后备箱 / 遥控驾驶」本车云端不支持，不列。
 */
object WidgetCfg {

    private const val PREFS = "qinl_widget_cfg"
    private const val KEY_ALPHA = "bg_alpha"
    /** 不透明度语义版本：0/缺省 = 旧语义（图片模式下滑条 = 遮罩浓度），1 = 新语义（= 图片 alpha） */
    private const val KEY_ALPHA_SEM = "bg_alpha_sem"
    private const val KEY_SLOTS = "slots"
    private const val KEY_BG_TYPE = "bg_type"

    /** 背景来源："" = 纯色 / "custom" = 相册自定义 / assets 路径 = 选中的内置图（设置页回显勾选用） */
    private const val KEY_BG_SRC = "bg_src"

    /** 自定义背景图落盘文件名（App 私有目录，不申请任何存储权限） */
    const val BG_FILE = "widget_bg.png"

    /** ★ 2026-10-17（用户「卡片自己裁圆角」）：**直角原图** —— 渲染时按卡片真实尺寸动态裁 20dp 圆角，
     *   落盘不再预裁（预裁的弧会被 centerCrop 放大，与遮罩 20dp 弧失配 → 四角露方角）。 */
    const val BG_RAW_FILE = "widget_bg_raw.png"

    /**
     * 落盘时的宽度上限（像素）—— **不是审美问题，是稳定性问题**：
     * 位图经 RemoteViews 用 Binder 传给 launcher，单次事务约 1MB；
     * 448×220 ARGB_8888 ≈ 394KB，安全余量充足（再大就有 TransactionTooLargeException 风险）。
     */
    const val BG_MAX_W = 1080

    /**
     * 卡片圆角半径（dp）—— **单一数据源**。
     *
     * ★★★ 3.21.26（用户 2026-11-04「把桌面卡片设计圆角 去除边框」）：20 → 26。
     *   三处必须一致，否则自定义背景图会露出直角：
     *     ① res/drawable 与 res/drawable-night 下的 widget_bg 系列 XML 的 corners 半径；
     *     ② 渲染时按卡片实际尺寸裁圆角的半径（CarWidgetProvider.carBgBitmap，已改为读本常量）；
     *     ③ 设置页缩略图。
     */
    const val BG_CORNER_DP = 26f

    const val ALPHA_DEF = 100

    /**
     * 选图后若用户还没单独调过不透明度（仍是默认 100）时自动落到的值。
     *
     * ★ 3.16.32：旧版这里是 35 —— 那时图片模式的滑条是「黑遮罩浓度」，35% 才看得见图。
     *   现在滑条改成**图片自身的不透明度**（100 = 图全实心），选完图就该让图完整显示，
     *   所以落 100（等于不改）。可读性由用户自己往下调。
     */
    const val ALPHA_AFTER_PICK = 100

    /** 固定键位数（布局 car_widget.xml 里 w_btn_1..4 共 4 槽） */
    const val SLOT_N = 4

    /** 默认四键 = 智能车门锁 / 开后备箱 / 智能空调 / 一键熄火 */
    val SLOTS_DEF = listOf("smart_lock", "trunk", "smart_ac", "off")

    // ── 功能目录 ─────────────────────────────────────────────────────────

    /**
     * FIXED = 固定命令；SMART_LOCK 按车况 locked 切 unlock⇄lock；SMART_AC 按 air_on 切 ac_on⇄ac_off；
     *
     * ★★★ 3.20.31（用户 2026-10-26「把靠近解锁开关和临时下车加入桌面卡片自定义功能选项里面」）：
     * [TOGGLE] = **本机开关**类 —— 不发任何控车命令，点一下只翻转 BleRuntime 里的一个开关
     * （走近解锁 / 临时下车）。`cmd` 存的是 [com.qinl.car.pub.CarActionRunner] 的动作名，
     * 点击走 `CarActionRunner.run`（它内部对这几个动作是同步翻状态 + 记台账 + 弹反馈，不进云队列）。
     */
    enum class Kind { FIXED, SMART_LOCK, SMART_AC, TOGGLE }

    /**
     * [icon] 为渲染默认图标：FIXED 直接用它；SMART_LOCK / SMART_AC 渲染时按车况切换
     * （见 [CarWidgetProvider] ④ 段）—— 这里填默认档（解锁 / 空调）供兜底。
     */
    data class BtnDef(
        val id: String, val label: String, val icon: Int, val kind: Kind, val cmd: String? = null,
    )

    val CATALOG: List<BtnDef> = listOf(
        // ★ 3.20.56 图标去重（用户 2026-10-29：「检查其他图标是否也有这个问题」）——
        //   原来 smart_lock / unlock 共用 ic_w_unlock、ac_on / ac_off / smart_ac 共用 ic_w_ac、
        //   start / door_start_toggle 共用 ic_w_start、near_unlock / bg_toggle 共用 ic_w_near。
        //   同一个图标在"选功能"列表里出现两次，用户分不清哪个是哪个（卡片上更分不清）。
        //   规则：**语义不同的功能，形状必须不同**；仅"同一个动作的开/关"才允许共用形状 + 换色/加斜杠。
        BtnDef("smart_lock", "车门锁（智能）", R.drawable.ic_w_smart_lock, Kind.SMART_LOCK),
        BtnDef("unlock", "车门解锁", R.drawable.ic_w_unlock, Kind.FIXED, "unlock"),
        BtnDef("lock", "车门锁车", R.drawable.ic_w_lock, Kind.FIXED, "lock"),
        BtnDef("smart_ac", "空调（智能）", R.drawable.ic_w_ac, Kind.SMART_AC),
        BtnDef("ac_on", "开启空调", R.drawable.ic_w_ac, Kind.FIXED, "ac_on"),
        BtnDef("ac_off", "关闭空调", R.drawable.ic_w_ac_off, Kind.FIXED, "ac_off"),
        BtnDef("find", "闪灯鸣笛", R.drawable.ic_w_find, Kind.FIXED, "find"),
        BtnDef("flash", "闪灯", R.drawable.ic_w_flash, Kind.FIXED, "flash"),
        BtnDef("windows", "关闭车窗", R.drawable.ic_w_windows, Kind.FIXED, "windows"),
        BtnDef("trunk", "开后备箱", R.drawable.ic_w_trunk, Kind.FIXED, "trunk_open"),
        // ★ 3.20.99（用户 2026-11-04「关后备箱也加入到桌面卡片自定义控制项里面」）：
        //   执行器早就支持 trunk_close（0x18 真机标定），只是目录里一直没这一项。
        BtnDef("trunk_close", "关后备箱", R.drawable.ic_w_trunk_close, Kind.FIXED, "trunk_close"),
        BtnDef("start", "远程启动", R.drawable.ic_w_start, Kind.FIXED, "start"),
        BtnDef("off", "一键熄火", R.drawable.ic_w_off, Kind.FIXED, "off"),
        // ★ 3.20.31：两项**本机开关**（不是控车命令）—— 与车辆页「走近解锁」「临时下车」两个开关同源
        //   （同一份 BleRuntime prefs），在卡片上也能直接翻，不用进 App。
        BtnDef("near_unlock_toggle", "走近解锁（开关）", R.drawable.ic_w_near, Kind.TOGGLE, "near_unlock_toggle"),
        BtnDef("temp_park_toggle", "临时下车（开关）", R.drawable.ic_w_temp, Kind.TOGGLE, "temp_park_toggle"),
        // ★ 客户需求（2026-10-29）：「智能上电加卡片里」—— 翻「拉门自动上电」开关（不是发 0x02）。
        //   与设置页同一份 prefs（BleRuntime.DOOR_START），卡片上直接开关，不用进 App。
        // ★ 3.20.56：图标由 ic_w_start → ic_w_door_start（门+闪电），不再和「远程启动」撞脸。
        BtnDef("door_start_toggle", "拉门自动上电（开关）", R.drawable.ic_w_door_start, Kind.TOGGLE, "door_start_toggle"),
        // ★ 客户需求（2026-10-29）：「走近开关 → 开采集 / 关采集更省电」。
        //   关 = 停后台全部动作（断连+停服务+不排闹钟），开 = 重新拉起。语义见 CarActionRunner.ACTION_BG_TOGGLE。
        // ★ 3.20.56：图标由 ic_w_near → ic_w_collect（数据柱），不再和「走近解锁」撞脸。
        BtnDef("bg_toggle", "后台采集（开关）", R.drawable.ic_w_collect, Kind.TOGGLE, "bg_toggle"),
    )

    fun byId(id: String): BtnDef? = CATALOG.firstOrNull { it.id == id }

    /**
     * ★ 3.20.1（用户：「媒体卡片的开后备箱是英文，把它修改一下」）：
     *   媒体卡片存的是**可执行命令**（`trunk_open`），CATALOG 存的却是功能 id（`trunk`），
     *   于是 `byId("trunk_open")` = null → [labelOf] 回落到 `SLOTS_DEF.first()`，
     *   卡片上就打出 `smart_lock` 这串英文。这里补一条按 cmd 反查的通道。
     */
    fun byCmd(cmd: String): BtnDef? = CATALOG.firstOrNull { it.cmd == cmd }

    /** 功能的显示名（设置页行右侧 / 弹窗条目）；未知 id → 原样回显，绝不冒出别的按钮的名字 */
    fun labelOf(id: String): String = (byId(id) ?: byCmd(id))?.label ?: id

    /** 图标（未知 → null，由调用方兜底） */
    fun iconFor(id: String): Int? = (byId(id) ?: byCmd(id))?.icon

    // ── prefs 读写 ───────────────────────────────────────────────────────

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 不透明度 0-100（坏值 / 未设置 → 100 全不透明；图片模式下 = 图片自身 alpha） */
    fun alpha(ctx: Context): Int = try {
        migrateAlphaSemantics(ctx)
        prefs(ctx).getInt(KEY_ALPHA, ALPHA_DEF).coerceIn(0, 100)
    } catch (_: Throwable) { ALPHA_DEF }

    /**
     * ★ 3.16.32 一次性语义迁移。
     *
     * 3.16.32 之前：图片模式下滑条 = 压在图片上的**遮罩浓度**（0 = 图全显、100 = 图被全盖），
     * 与现在的「图片自身不透明度」**正好相反**。老用户升级后若不反转，卡片会突然变淡/变实。
     * 做法：仅当确实有自定义图时把值反转一次（100-x），然后打语义版本号防重复。
     * 纯色模式（无图）语义本来就是底色 alpha，不变。
     */
    private fun migrateAlphaSemantics(ctx: Context) {
        val p = prefs(ctx)
        if (p.getInt(KEY_ALPHA_SEM, 0) == 1) return
        if (hasCustomBg(ctx)) {
            val old = p.getInt(KEY_ALPHA, ALPHA_DEF).coerceIn(0, 100)
            p.edit().putInt(KEY_ALPHA, 100 - old).putInt(KEY_ALPHA_SEM, 1).apply()
        } else {
            p.edit().putInt(KEY_ALPHA_SEM, 1).apply()
        }
    }

    /* ★ 3.16.90 修订（用户）：桌面卡片的「启用开关 + 显示项自定义」整体撤销 ——
       「桌面卡片是用户自己添加的，选开启和不开启对用户来说没有意义」；
       显示项布局也不允许自定义（固定三行布局）。卡片可自定义的只有：
       4 个按钮功能（在卡片自己的设置页 [WidgetSettingsActivity]，不在 App 设置里）。 */

    fun setAlpha(ctx: Context, p: Int) {
        try { prefs(ctx).edit().putInt(KEY_ALPHA, p.coerceIn(0, 100)).apply() } catch (_: Throwable) {}
    }

    /** 是否已调过不透明度（≠ 默认值）—— 选图时据此决定要不要自动降档，别覆盖用户调过的值 */
    fun alphaTouched(ctx: Context): Boolean = alpha(ctx) != ALPHA_DEF

    /** 4 个键位绑定（恒返回 [SLOT_N] 个；缺失 / 非法项回填默认，下标即「车控功能N」） */
    fun slotIds(ctx: Context): List<String> {
        val raw = try { prefs(ctx).getString(KEY_SLOTS, null) } catch (_: Throwable) { null }
            ?: return SLOTS_DEF
        val parts = raw.split(",").map { it.trim() }
        return (0 until SLOT_N).map { i ->
            parts.getOrNull(i)?.takeIf { byId(it) != null } ?: SLOTS_DEF[i]
        }
    }

    /** 改单个键位（越界 / 非法 id 忽略；其余键位保持） */
    fun setSlot(ctx: Context, index: Int, id: String) {
        if (index !in 0 until SLOT_N || byId(id) == null) return
        val cur = slotIds(ctx).toMutableList()
        cur[index] = id
        try { prefs(ctx).edit().putString(KEY_SLOTS, cur.joinToString(",")).apply() } catch (_: Throwable) {}
    }

    // ── ★ 3.16.90（用户）：车况数据 1..4 自定义（设置入口 = 卡片自己的设置页）──
    //
    // 卡片固定 4 个数据格（布局不变），每格显示什么**车况数据**由用户在这里选：
    // 电量 / 纯电续航 / 燃油续航 / 总里程 / 能耗 / 车内温度 / 胎压 / 能耗（智能）。
    // 存储走本文件同一份 prefs（qinl_widget_cfg 的 `datas` CSV）。

    /** 数据格位数（布局 car_widget.xml 里 w_battery/w_range/w_mileage/w_energy 共 4 格） */
    const val DATA_N = 4

    /** 默认四格 = 电量 / 纯电续航 / 总里程 / 能耗（智能：充电态自动切换）—— 与旧版显示一致 */
    val DATAS_DEF = listOf("battery", "ev_range", "mileage", "energy_smart")

    data class DataDef(val id: String, val label: String)

    /** 车况数据目录（设置页单选列表 + 渲染共用单一数据源；字段来自 last_brief） */
    val DATA_CATALOG: List<DataDef> = listOf(
        DataDef("battery", "电量"),
        DataDef("ev_range", "纯电续航"),
        DataDef("fuel_range", "燃油续航"),
        DataDef("mileage", "总里程"),
        DataDef("consumption", "能耗"),
        DataDef("in_car_temp", "车内温度"),
        DataDef("energy_smart", "能耗（智能·充电态切换）"),
    )

    /**
     * ★ 3.20.56 用户 2026-10-29：「取消卡片显示自定义选项里面胎压」。
     *
     * 胎压已固定占**最右一整块**（第一行 正常/异常，下面 4 个值，见 car_widget.xml 的
     * `w_tire_*`）—— 它不再是 4 个数据格里可以挑的一项。
     * 从这里删掉后，[dataIds] 的 `in valid` 判断会把存量配置里的 `tires` 当非法项，
     * 自动回填成 [DATAS_DEF] 对应位的默认值 —— 老用户升级不会留空格。
     */
    private const val KEY_DATAS = "datas"

    /** 4 个数据格绑定（恒返回 [DATA_N] 个；缺失 / 非法项补位，下标即「车况数据N」） */
    fun dataIds(ctx: Context): List<String> {
        val raw = try { prefs(ctx).getString(KEY_DATAS, null) } catch (_: Throwable) { null }
            ?: return DATAS_DEF
        val parts = raw.split(",").map { it.trim() }
        val valid = DATA_CATALOG.map { it.id }.toSet()
        // ★ 3.20.56：`tires` 从目录里撤掉后，存量配置的那一格会变成非法项。
        //   直接回填 DATAS_DEF[i] 有可能和别的格子撞成两项相同（比如原本就是 battery），
        //   所以补位分两步：先按默认值填，默认值已被占用就取目录里第一个没用过的。
        //   ⇒ 老用户升级后 4 格依旧各不相同，不会出现"两个电量"。
        val out = ArrayList<String>(DATA_N)
        for (i in 0 until DATA_N) {
            val id = parts.getOrNull(i)?.takeIf { it in valid && it !in out }
            out.add(id ?: "")
        }
        for (i in 0 until DATA_N) {
            if (out[i].isNotEmpty()) continue
            val prefer = DATAS_DEF.getOrNull(i)
            out[i] = when {
                prefer != null && prefer !in out -> prefer
                else -> DATA_CATALOG.map { it.id }.firstOrNull { it !in out }
                    ?: DATA_CATALOG.first().id
            }
        }
        return out
    }

    /** 改单个数据格（越界 / 非法 id 忽略；其余格保持） */
    fun setData(ctx: Context, index: Int, id: String) {
        if (index !in 0 until DATA_N || DATA_CATALOG.none { it.id == id }) return
        val cur = dataIds(ctx).toMutableList()
        cur[index] = id
        try { prefs(ctx).edit().putString(KEY_DATAS, cur.joinToString(",")).apply() } catch (_: Throwable) {}
    }

    /** 数据项显示名（设置页行右侧 / 弹窗条目） */
    fun labelOfData(id: String): String = DATA_CATALOG.firstOrNull { it.id == id }?.label ?: id

    // ── 卡片版式（★★★ 3.21.08 用户 2026-11-04）─────────────────────────
    //
    // 原话：「再做一版简约版，就是左侧的这个信息和右侧的那个信息没有，中间的四个车况放大，
    //        上下保持不变；在桌面卡片设置里面做一个选择按钮 简约版/详情版；其他配置需要同步，
    //        不另外单独设置。」
    //
    // ⇒ 版式是一个**独立的开关**，其余配置（4 个数据格 / 4 个按钮 / 背景 / 主题 / 不透明度）
    //   两版**共用同一份** —— 切版式不会把用户已经配好的东西重置掉，也不新增一套设置项。
    //   渲染侧只在 buildViews / previewView 里按 mode 选 layout、跳过左右两栏那几段控件操作
    //   （简约版布局里根本没这两个 id，不跳过就会抛）。

    /** 详情版（默认）：左 5 枚状态 + 中 2×2 数据格 + 右胎压 —— 与 3.20.67 起的观感一致 */
    const val MODE_DETAIL = 0

    /** 简约版：去掉左右两栏，4 个数据格改成 1×4 横排并放大（见 res/layout/car_widget_simple.xml） */
    const val MODE_SIMPLE = 1

    private const val KEY_MODE = "layout_mode"

    fun mode(ctx: Context): Int = try {
        if (prefs(ctx).getInt(KEY_MODE, MODE_DETAIL) == MODE_SIMPLE) MODE_SIMPLE else MODE_DETAIL
    } catch (_: Throwable) { MODE_DETAIL }

    fun setMode(ctx: Context, m: Int) {
        try {
            prefs(ctx).edit()
                .putInt(KEY_MODE, if (m == MODE_SIMPLE) MODE_SIMPLE else MODE_DETAIL)
                .apply()
        } catch (_: Throwable) {}
    }

    fun isSimple(ctx: Context): Boolean = mode(ctx) == MODE_SIMPLE

    // ── ★ 3.21.45 桌面卡片防误触（用户 2026-11-06：「桌面卡片 能不能也设置一个防误触功能…
    //    这个不能和APP首页的那个防误触按钮通用 要分开」+「第四颗按钮…所以也得加」）──
    //
    // 语义：**二次点击确认**。开着时，卡片下排 4 颗按钮（含第 4 颗自定义的）点一下只进
    // 「待确认」态（按钮底变强调色 + 出现「再点一次」小字），3 秒内再点**同一颗**才真执行；
    // 超时或点了别颗 ⇒ 取消，不执行任何命令。
    //
    // ⚠ 与 App 首页的 `qinl_confirm_cmd`（app.js 的 CFM_KEY，弹 JS 确认框）**完全独立**：
    //   两处各存各的 prefs、各走各的交互，开一边不会影响另一边。
    //
    // 默认 **关**：老用户升级后按钮突然要点两次会以为"点了没反应"，得他自己在卡片设置里打开。
    private const val KEY_CONFIRM = "confirm_cmd"

    /** 桌面按钮是否要二次确认 */
    fun confirmCmd(ctx: Context): Boolean = try {
        prefs(ctx).getBoolean(KEY_CONFIRM, false)
    } catch (_: Throwable) { false }

    fun setConfirmCmd(ctx: Context, on: Boolean) {
        try { prefs(ctx).edit().putBoolean(KEY_CONFIRM, on).apply() } catch (_: Throwable) {}
    }

    /**
     * 待确认窗口（毫秒）—— 卡片（[CarWidgetProvider]）与设置页说明文案共用这一个数，
     * 改时长只改这里，别让「设置页写 3 秒、实际 5 秒」这种漂移发生。
     */
    const val CONFIRM_WINDOW_MS = 3_000L

    // ── 自定义背景图 ─────────────────────────────────────────────────────

    /** 背景图文件（App 私有目录；不存在 = 未设置） */
    fun bgFile(ctx: Context): File = File(ctx.filesDir, BG_FILE)

    /** 直角原图（新链路）；无则回落旧 [bgFile]（旧用户已预裁圆角的图） */
    fun bgRawFile(ctx: Context): File = File(ctx.filesDir, BG_RAW_FILE)

    /** 背景模式：0 = 纯色底 / 1 = 自定义图片（仅当图确实存在时才算 1） */
    fun bgType(ctx: Context): Int = try {
        if (prefs(ctx).getInt(KEY_BG_TYPE, 0) == 1 &&
            (bgRawFile(ctx).length() > 0L || bgFile(ctx).length() > 0L)
        ) 1 else 0
    } catch (_: Throwable) { 0 }

    private fun setBgTypeRaw(ctx: Context, t: Int) {
        try { prefs(ctx).edit().putInt(KEY_BG_TYPE, t).apply() } catch (_: Throwable) {}
    }

    fun hasCustomBg(ctx: Context): Boolean = bgType(ctx) == 1

    /** 记下「已选图」这件事（图本体由设置页写盘，见 [WidgetSettingsActivity.persistBg]） */
    fun markCustomBg(ctx: Context) = setBgTypeRaw(ctx, 1)

    /** 背景来源（"" / "custom" / assets 路径）—— 只给设置页回显勾选态用，渲染不读它 */
    fun bgSrc(ctx: Context): String =
        try { prefs(ctx).getString(KEY_BG_SRC, "") ?: "" } catch (_: Throwable) { "" }

    fun setBgSrc(ctx: Context, src: String) {
        try { prefs(ctx).edit().putString(KEY_BG_SRC, src).apply() } catch (_: Throwable) {}
    }

    /** 恢复默认底：删图 + 标记回纯色（不透明度保留，用户在纯色下也能用） */
    fun clearCustomBg(ctx: Context) {
        try { bgFile(ctx).delete() } catch (_: Throwable) {}
        try { bgRawFile(ctx).delete() } catch (_: Throwable) {}
        setBgTypeRaw(ctx, 0)
        setBgSrc(ctx, "")
        CarWidgetProvider.invalidateBgCache()
    }

    // ── 内置背景图（★ 用户 2026-10-17：「内置几张 SUV 的、几张轿跑的」+「图片用真车图」）──
    //
    // 实现口径：内置图**不在渲染时直接读 assets**，而是"选中时"走与自定义图**完全相同**的落盘链路
    // （解码 → 缩到 [BG_MAX_W] → 裁 [BG_CORNER_DP] 圆角 → 写 [BG_FILE]）。
    // 好处：渲染侧零分支（只看 bgType）、不透明度遮罩语义一致、launcher 拿到的永远是一张小图。
    //
    // ★ 图源：**真实车辆照片**（比亚迪 元PLUS/宋Pro/海豹/汉 实车照，裁成 672×330）。
    //   早先是程序化画的多边形剪影 —— 用户反馈"图片用真车图"，已整体替换。

    /** 内置背景图（assets 路径 + 设置页显示名） */
    data class BuiltinBg(val asset: String, val label: String)

    val BUILTIN_BG: List<BuiltinBg> = listOf(
        BuiltinBg("ui/wbg/qinl.jpg", "秦L"),
        BuiltinBg("ui/wbg/hanl.jpg", "汉L"),
        BuiltinBg("ui/wbg/song.jpg", "宋"),
        BuiltinBg("ui/wbg/bao5.jpg", "方程豹"),
        BuiltinBg("ui/wbg/toon_cat.jpg", "卡通 · 小猫"),
        BuiltinBg("ui/wbg/toon_panda.jpg", "卡通 · 熊猫"),
    )

    // ── 卡片主题（★ 用户 2026-10-17：「做两套主题 白色和黑色」）──────────
    //
    // 根因：旧版**背景**（滑条档位 drawable）与**文字颜色**（values/-night 限定符）各走各的 ——
    // 系统浅色模式 + 深色背景（如自定义图黑遮罩）时，文字是深蓝黑 #1B2A41 压黑底 ⇒ 看不清。
    // 现在主题把「背景档 + 文字色」**绑成一套**：
    //   0 = 自动（跟系统深色模式，旧观感） / 1 = 白底深字 / 2 = 黑底白字。
    // 资源侧靠 [themeCtx] 伪造 uiMode 再取 day/night 限定符资源；文字色由渲染侧按主题直设。

    const val THEME_AUTO = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2
    private const val KEY_THEME = "theme"

    /** 卡片主题：0 自动 / 1 白 / 2 黑 */
    fun theme(ctx: Context): Int =
        try { prefs(ctx).getInt(KEY_THEME, THEME_AUTO) } catch (_: Throwable) { THEME_AUTO }

    fun setTheme(ctx: Context, t: Int) {
        try { prefs(ctx).edit().putInt(KEY_THEME, t.coerceIn(0, 2)).apply() } catch (_: Throwable) {}
    }

    /** 当前主题是否深色底（auto = 跟系统 night 模式） */
    fun isDark(ctx: Context): Boolean = when (theme(ctx)) {
        THEME_LIGHT -> false
        THEME_DARK -> true
        else -> (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * 按主题伪造 uiMode 的 Context —— 用它取 drawable，day/night 限定符就会选到对应一侧
     * （RemoteViews 不认 `?attr`，只能靠资源限定符；auto 直接回原 ctx，行为与旧版一致）。
     */
    fun themeCtx(ctx: Context): Context = when (theme(ctx)) {
        THEME_LIGHT -> nightCtx(ctx, false)
        THEME_DARK -> nightCtx(ctx, true)
        else -> ctx
    }

    private fun nightCtx(ctx: Context, dark: Boolean): Context = try {
        val c = android.content.res.Configuration(ctx.resources.configuration)
        c.uiMode = (c.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
            (if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES
             else android.content.res.Configuration.UI_MODE_NIGHT_NO)
        ctx.createConfigurationContext(c)
    } catch (_: Throwable) { ctx }

    // ── 不透明度 → 背景档 ───────────────────────────────────────────────

    /** 滑条 0-100 → 就近整数档（步进 10） */
    fun bucket(a: Int): Int = (((a.coerceIn(0, 100)) + 5) / 10 * 10).coerceIn(0, 100)

    /**
     * 卡片底资源：
     *   · 纯色模式 → `widget_bg_a{档}`（day 白基色 / night 深蓝基色，与旧版观感完全一致）；
     *   · 图片模式 → **恒全透明**（`widget_bg_clear_*`，只留一处圆角边框）。
     *
     * ★★★ 3.16.32（用户 2026-10-17「透明度不应该是图片的透明度吗？你为什么要给他遮挡一个
     *   白色的画布呢？」）：旧实现图片模式按档位压一层**白/黑实心"遮罩画布"**，
     *   滑条实际调的是这层布的浓度 ⇒ 图永远糊着一层色、永远不是"图片半透明"。
     *   现在滑条 = **图片自身的 alpha**（[imgAlpha]），直接打到 `w_bg_img.setImageAlpha`，
     *   内容层不再遮挡任何东西。
     */
    fun bgResOf(ctx: Context): Int {
        val img = hasCustomBg(ctx)
        if (img) return when (theme(ctx)) {
            THEME_LIGHT -> R.drawable.widget_bg_clear_w
            THEME_DARK -> R.drawable.widget_bg_clear_d
            // auto：widget_bg_img_a0 本身就是 #00000000 + w_stroke 边框，正好当"透明带框"用
            else -> R.drawable.widget_bg_img_a0
        }
        // ★ 主题联动（静态命名档位 `*_l` 白 / `*_d` 黑，无 night 限定符 ⇒ 不怕资源混淆改名；
        //   auto 沿用旧限定符资源，观感与 3.16.25 前一致）
        val b = bucket(alpha(ctx))
        return when (theme(ctx)) {
            THEME_LIGHT -> bgRes("plain_l", b)
            THEME_DARK -> bgRes("plain_d", b)
            else -> {
                @Suppress("USELESS_ELVIS")
                when (b) {
                    0 -> R.drawable.widget_bg_a0
                    10 -> R.drawable.widget_bg_a10
                    20 -> R.drawable.widget_bg_a20
                    30 -> R.drawable.widget_bg_a30
                    40 -> R.drawable.widget_bg_a40
                    50 -> R.drawable.widget_bg_a50
                    60 -> R.drawable.widget_bg_a60
                    70 -> R.drawable.widget_bg_a70
                    80 -> R.drawable.widget_bg_a80
                    90 -> R.drawable.widget_bg_a90
                    else -> R.drawable.widget_bg_a100
                }
            }
        }
    }

    /**
     * 图片模式的图片不透明度（0-255，连续不切档）：
     * 滑条 0 = 图片完全透明（只剩边框和字）、100 = 图片完全实心。
     * ★ 3.16.32 起这是滑条在图片模式下的**唯一**含义（旧版含义是"遮罩浓度"，已废弃）。
     */
    fun imgAlpha(ctx: Context): Int {
        val p = try { alpha(ctx) } catch (_: Throwable) { ALPHA_DEF }
        return ((p.coerceIn(0, 100) * 255) + 50) / 100
    }

    /** 主题档位资源：显式静态映射（R 常量编译期绑定，资源混淆改名无影响） */
    private fun bgRes(name: String, X: Int): Int = when (name) {
        "plain_l" -> when (X) {
            0 -> R.drawable.widget_bg_a0_l
            10 -> R.drawable.widget_bg_a10_l
            20 -> R.drawable.widget_bg_a20_l
            30 -> R.drawable.widget_bg_a30_l
            40 -> R.drawable.widget_bg_a40_l
            50 -> R.drawable.widget_bg_a50_l
            60 -> R.drawable.widget_bg_a60_l
            70 -> R.drawable.widget_bg_a70_l
            80 -> R.drawable.widget_bg_a80_l
            90 -> R.drawable.widget_bg_a90_l
            else -> R.drawable.widget_bg_a100_l
        }
        "plain_d" -> when (X) {
            0 -> R.drawable.widget_bg_a0_d
            10 -> R.drawable.widget_bg_a10_d
            20 -> R.drawable.widget_bg_a20_d
            30 -> R.drawable.widget_bg_a30_d
            40 -> R.drawable.widget_bg_a40_d
            50 -> R.drawable.widget_bg_a50_d
            60 -> R.drawable.widget_bg_a60_d
            70 -> R.drawable.widget_bg_a70_d
            80 -> R.drawable.widget_bg_a80_d
            90 -> R.drawable.widget_bg_a90_d
            else -> R.drawable.widget_bg_a100_d
        }
        "mask_w" -> when (X) {
            0 -> R.drawable.widget_bg_img_a0_w
            10 -> R.drawable.widget_bg_img_a10_w
            20 -> R.drawable.widget_bg_img_a20_w
            30 -> R.drawable.widget_bg_img_a30_w
            40 -> R.drawable.widget_bg_img_a40_w
            50 -> R.drawable.widget_bg_img_a50_w
            60 -> R.drawable.widget_bg_img_a60_w
            70 -> R.drawable.widget_bg_img_a70_w
            80 -> R.drawable.widget_bg_img_a80_w
            90 -> R.drawable.widget_bg_img_a90_w
            else -> R.drawable.widget_bg_img_a100_w
        }
        else -> when (X) { // mask_d
            0 -> R.drawable.widget_bg_img_a0_d
            10 -> R.drawable.widget_bg_img_a10_d
            20 -> R.drawable.widget_bg_img_a20_d
            30 -> R.drawable.widget_bg_img_a30_d
            40 -> R.drawable.widget_bg_img_a40_d
            50 -> R.drawable.widget_bg_img_a50_d
            60 -> R.drawable.widget_bg_img_a60_d
            70 -> R.drawable.widget_bg_img_a70_d
            80 -> R.drawable.widget_bg_img_a80_d
            90 -> R.drawable.widget_bg_img_a90_d
            else -> R.drawable.widget_bg_img_a100_d
        }
    }
}
