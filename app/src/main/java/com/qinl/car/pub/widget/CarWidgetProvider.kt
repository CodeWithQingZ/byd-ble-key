package com.qinl.car.pub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.RemoteViews
import com.qinl.car.pub.ActionFeedback
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CarActionRunner
import com.qinl.car.pub.CarStateGate
import com.qinl.car.pub.CloudCmdQueue
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.MainActivity
import com.qinl.car.pub.MediaBtProbe
import com.qinl.car.pub.R
import com.qinl.car.pub.byd.BydException
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.cloud.WatchCloud
import com.qinl.car.pub.wui.BleRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ★★★ 2026-10-16（用户：「再搞一个安卓卡片，卡片背景要能自定义替换」）★★★
 *
 * 桌面小组件（4×2，小米 HyperOS / 原生启动器通用）。结构移植自 BYD云控 1.1.10 的
 * `byd.yunkong.pub.widget.CarWidgetProvider`，**按本工程（qinl-car 公版线）的接口重写**：
 *   · 剔除参考的 `CarCloudState` / `CarGpsState` / `GpsMapFetcher`（本工程无这三个类）；
 *   · 车名口径改成与 App 顶栏**完全一致**（用户 2026-10-16 定：`车型 空格 年份款`，
 *     不带品牌、年份 2 位、车型里的「XXXX款」压成「XX款」）；
 *   · 第 4 格能耗改写本工程的 `brief.consumption`（参考的 `consumption_num` 本工程不存在）；
 *   · **新增**：卡片背景可自定义替换（相册选图 + 不透明度遮罩，见 [WidgetCfg]）。
 *
 * ## 布局（三行，行间空隙弹性均分）
 *   行1 = 车型年份 + 车牌（左）+ 刷新钮 +「更新时间：HH:mm」+ 设置钮（右上角）；
 *   行2 = 电量 / 续航 / 总里程 / 充电·能耗（智能切换格）+ 右车模；
 *   行3 = 控车按钮区：**4 个固定键位**（设置页「车控功能1..4」各自选定功能；
 *         默认 = 智能车门锁（解锁⇄锁车）/ 开后备箱 / 智能空调（开⇄关）/ 一键熄火）。
 *   智能切换 = 图标 / 命令随 `brief.locked` / `brief.air_on` 翻转，见 [buildViews] ④ 段。
 *
 * ## 数据策略（用户定稿：「只有点击控车按钮或刷新按钮时才从云端拉取，其余时间从 App 内读取」）
 *   · 车况读 SharedPreferences `qinl_runtime/last_brief`（App 每次刷新车况都写同文件同键，
 *     见 `WebBridge.saveBrief`）；
 *   · 刷新钮 → [refreshBrief] 主动拉一次（回写缓存 + 重渲染；30 秒地板节流在 BydLocal 内部）；
 *   · 控车钮 → 命令完成后 delay 收尾时自动 [refreshBrief]（车端新状态要几秒才推上云）；
 *   · updatePeriodMillis=30 分钟 与 App 推送（[updateAll]）→ **仅重渲染，不碰网络**。
 *
 * ## 背景（用户本条需求的核心）
 *   布局根是 FrameLayout：底层 [R.id.w_bg_img] 放用户选的相册图，上层 [R.id.w_card] 放内容。
 *   · 未选图 → `w_bg_img` 隐藏，`w_card` 用**纯色档** `widget_bg_a{档}`（与旧版观感完全一致）；
 *   · 已选图 → `w_bg_img` 显示（代码里已按卡片尺寸缩小 + 裁 20dp 圆角），`w_card` 改用
 *     **黑色遮罩档** `widget_bg_img_a{档}` —— 档位就是遮罩不透明度：0% 图全显、100% 图被全遮。
 *   选图 / 恢复默认 / 调不透明度都在 [WidgetSettingsActivity]（由右上角设置钮拉起）。
 *
 * ## 冷启动安全
 *   进程被广播拉起的场景（App 没开）：QinlApp.onCreate 已做 CredentialManager.init，
 *   BydSessionStore.load 不需要 Activity —— 与 BleScanService 取云端车况同一条路径。
 */

/**
 * ★★★ 3.23.74：**只给 [WidgetPreviewActivity] 用的取值覆盖**（null = 读真实设备）。
 *
 * 为什么需要：卡片按钮现在是「按状态换图」—— 锁/解锁、空调开/关、每个本机开关开/关。
 * 要验证这些图到底换没换，就得在同一个屏幕上把两种状态并排看。可真实车况和真实
 * 开关状态都得有车、有操作才能变，截图验证根本没法做。
 * 这里给预览页开一条口子：渲染前塞值、渲染后立刻清空 —— **生产链路上永远是 null**，
 * 不会影响桌面卡片（桌面走 buildViews，根本不设这几个字段）。
 *
 * ⚠ 写成顶层 object 而不是塞进 companion：Kotlin 不允许用 `CarWidgetProvider.Xxx`
 *   引用 companion 里声明的嵌套 object（只能 `CarWidgetProvider.Companion.Xxx`），
 *   而后者在预览页里读起来很别扭。
 */
internal object WidgetPreviewForce {
    @Volatile var locked: Boolean? = null
    @Volatile var airOn: Boolean? = null
    @Volatile var toggleOn: Boolean? = null
}

class CarWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_REFRESH = "com.qinl.car.pub.widget.REFRESH"
        const val ACTION_CMD = "com.qinl.car.pub.widget.CMD"
        const val ACTION_TOGGLE_TITLE = "com.qinl.car.pub.widget.TOGGLE_TITLE"
        const val EXTRA_CMD = "cmd"

        /**
         * ★ 3.21.45 防误触：槽位下标（0..3）。PendingIntent 发出去以后拿不到 requestCode，
         * 「第二次点的是不是同一颗」只能靠这个 extra 判 —— 同一动作可能配在两个槽上
         * （比如 1 号锁车、4 号也锁车），只比对动作名会串。
         */
        const val EXTRA_SLOT = "slot"

        /** 台账/通知里的来源标记（与锁屏卡「锁屏卡」同性质） */
        private const val TRIGGER = "桌面小组件"

        private const val PI_FLAGS =
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        /** 控车中标记超时兜底：超过它就当收尾丢了，按钮恢复可用 */
        private const val BUSY_STALE_MS = 35_000L

        /** 蓝牙路由（解锁/锁车/开尾箱）的收尾等待：执行器内部串行跑完约 3~16s，取中值 */
        private const val BLE_SETTLE_MS = 6_000L

        /** 云端路由的收尾等待（云端 2~3s 回执，留余量） */
        private const val CLOUD_SETTLE_MS = 4_000L

        /** ★ 2026-10-17（用户）：「每操作完一次卡片按钮，3 秒后自动刷新一次，一共刷新 2 次」 */
        private const val REFRESH_AFTER_CMD_MS = 3_000L
        private const val REFRESH_AFTER_CMD_ROUNDS = 2

        /** updateAll 合并窗口：窗口内的重复请求只渲染一次（尾随补一次） */
        private const val UPDATE_ALL_MIN_GAP_MS = 800L

        /** 一轮主动刷新的硬上限（BydLocal.brief 正常 5~10s、最坏 20s+；到点报超时，不干等） */
        private const val REFRESH_TIMEOUT_MS = 45_000L

        /** 「刷新中」标志的存活上限：超了就当上一轮丢了并强制复位，允许重新点（自愈，别让刷新永久无反应） */
        private const val REFRESH_STALE_MS = 70_000L

        /**
         * 可以走 [CarActionRunner] 的动作 —— **只有这三个**。
         *
         * ⚠ 执行器的蓝牙段是 `when(action){ UNLOCK/LOCK else -> 开后备箱(0x1a) }`：
         *   把「闪灯 / 关窗 / 熄火 / 空调」之类交给它，在蓝牙链路活着时会被当成**开后备箱**发出去，
         *   是实打实的误动作。所以其余动作在本类内直接走云端队列（见 [doCommand]）。
         */
        private val BLE_ROUTE = setOf("unlock", "lock", "trunk_open", "trunk_close")

        /**
         * ★★★ 3.20.31（用户：「把靠近解锁开关 和 临时下车加入桌面卡片自定义功能选项里面」）：
         * **本机开关**动作 —— 点击只翻转 BleRuntime 的一个开关（走近解锁 / 临时下车），
         * **不发任何控车命令**。执行器 `CarActionRunner.run` 对这两条是同步翻状态 + 记台账 +
         * 弹反馈后立刻 return（见 [CarActionRunner.run] 顶部三个 if），所以：
         *   · 不设 busyCmd（瞬间完成，淡态一闪反而像没反应）；
         *   · 不等云端、不刷车况（开关不改车况，刷了纯浪费一次云端请求）。
         */
        // ── ★ 3.23.72：新开关的动作名（与 WidgetCfg.CATALOG 里的 cmd 一一对应）
        //   必须写在 TOGGLE_ROUTE 之前 —— Kotlin 的 val 属性按声明顺序初始化，
        //   后声明的成员在初始化前者时还没就位（const 也一样会被当成未初始化）。
        private const val ACT_MAG_U = "mag_unlock_toggle"
        private const val ACT_MAG_L = "mag_lock_toggle"
        private const val ACT_CHARGE_PAUSE = "charge_pause_toggle"
        private const val ACT_SUP_U = "sup_unlock_toggle"
        private const val ACT_SUP_L = "sup_lock_toggle"
        private const val ACT_SUPMAG_U = "supmag_unlock_toggle"
        private const val ACT_SUPMAG_L = "supmag_lock_toggle"

        private val TOGGLE_ROUTE = setOf(
            CarActionRunner.ACTION_NEAR,      // near_unlock_toggle
            CarActionRunner.ACTION_TEMP_PARK, // temp_park_toggle
            CarActionRunner.ACTION_DOOR_START, // door_start_toggle（拉门自动上电）
            CarActionRunner.ACTION_BG_TOGGLE,  // bg_toggle（后台采集 开/关）

            /* ★★★ 3.23.72：新补进卡片的 7 个本机开关。
               它们和上面四个是同一性质 —— 点一下只翻一个 prefs 值，
               不发控车命令、不进云端队列、不改车况，所以不需要门控也不需要刷新。
               ⚠ 这七个**不走 CarActionRunner**（执行器里没有它们的分支，
                 硬塞进去会被当成未知动作），由 [localToggle] 直接落到各自模块。 */
            ACT_MAG_U, ACT_MAG_L, ACT_CHARGE_PAUSE,
            ACT_SUP_U, ACT_SUP_L, ACT_SUPMAG_U, ACT_SUPMAG_L,
        )

        /**
         * ★ 3.23.74：**已废弃**（保留注释防回退）。
         *   3.20.31~3.23.73：开关「关」态 = 同一张彩色图标 + alpha 105，远看一团灰。
         *   3.23.74 起改成两张不同的图（BtnDef.iconOff），图标本身就能分清，alpha 不再参与区分，
         *   所以这个常量连同 Snap.off 字段一起删掉了。别再把它加回来。
         */

        /** 允许的动作白名单（与车辆页全集一致，云端支持性见 BydCar 命令表） */
        private val CMD_WHITELIST = setOf(
            "unlock", "lock", "trunk_open", "trunk_close", "windows", "flash", "find", "start", "off", "ac_on", "ac_off",
            // ★ 3.23.72：车窗透气（降缝隙）。云端有这条（WatchCloud: air_vent → DOWNWINDOW），
            //   白名单以前漏了它，所以卡片上选不到 —— 不是 App 没这个功能。
            "air_vent",
        )

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** 刷新防重入（连点刷新钮 / App 推送并发时只跑一条） */
        private val refreshing = AtomicBoolean(false)

        /** 本轮刷新的起始时刻（配合 [REFRESH_STALE_MS] 做超时自愈） */
        @Volatile private var refreshingAt: Long = 0L

        /** 当前控车中的动作（用于按钮显示「…」淡态）；null = 无 */
        @Volatile private var busyCmd: String? = null
        @Volatile private var busyCmdAt: Long = 0L

        // ── ★ 3.21.45 防误触：待确认的那一颗 ─────────────────────────────
        //
        // 用户 2026-11-06：「桌面卡片 能不能也设置一个防误触功能…这个不能和APP首页的那个
        // 防误触按钮通用 要分开」+「第四颗按钮不是可以自定义吗？所以也得加」。
        //
        // 交互 = **二次点击**：开着时点第一下只把这一颗变成"待确认"（强调色底 + 「再点一次」），
        // 3 秒内再点同一颗才真执行；超时 / 点了别颗 = 取消，一个命令都不发。
        // 下排 4 颗全纳入，含「走近解锁 / 临时下车 / 拉门上电 / 后台采集」这些本机开关。
        @Volatile private var pendCmd: String? = null
        @Volatile private var pendSlot: Int = -1
        @Volatile private var pendAt: Long = 0L

        /** 只用来做主线程的定时重绘（真正判定靠 [pendAt] 时间戳，Handler 丢了也能自愈） */
        private val pendHandler = android.os.Handler(android.os.Looper.getMainLooper())

        private fun clearPending() {
            pendCmd = null
            pendSlot = -1
            pendAt = 0L
        }

        /**
         * 该动作 / 该槽是否正处于待确认态。**超时即失效** —— 不依赖定时器清状态：
         * 广播拉起进程、Handler 还没跑就又被点一下这类时序，也能得到正确答案。
         */
        private fun pendingSlotOf(action: String): Int {
            val c = pendCmd ?: return -1
            if (c != action) return -1
            if (System.currentTimeMillis() - pendAt > WidgetCfg.CONFIRM_WINDOW_MS) {
                clearPending()
                return -1
            }
            return pendSlot
        }

        /** 车况缓存 prefs —— 与 WebBridge.briefPrefs 同文件同键（qinl_runtime/last_brief） */
        private fun prefs(ctx: Context) =
            ctx.getSharedPreferences("qinl_runtime", Context.MODE_PRIVATE)

        /**
         * 刷新所有 widget 实例。设置页（改配置后）与 widget 自身（刷新 / 控车后）都调它。
         * 只做轻量重渲染（读 prefs + RemoteViews），不碰网络，随时可调。
         */
        /**
         * ★★★ 3.21.03（用户 2026-11-04「界面没有刷新也点不了」）：
         *   `updateAll` 原来**没有任何节流**，而它被两处同时调用：
         *     ① WebBridge.saveBrief（每刷到一次车况）
         *     ② QinlApp 里 last_brief 的 SharedPreferences 监听器（同一次刷新又触发一次）
         *   ⇒ 一次车况刷新 = 全套 RemoteViews 重建两遍。车况 5 秒一刷、蓝牙 0x3D 帧更密，
         *   主线程被这些重建反复占住 ⇒ WebView 画面不刷新、点击也排不上队。
         *
         *   现在：**同一次刷新只渲染一次** —— 800ms 内的重复请求合并，尾随补一次（保证最后一次
         *   的状态一定画上去，不会因为合并丢掉终态）。调用线程不变，仍按原路径渲染。
         */
        private val lastUpdateAllAt = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile private var updateAllPending = false

        fun updateAll(ctx: Context) {
            val app = ctx.applicationContext ?: ctx
            val now = android.os.SystemClock.elapsedRealtime()
            val prev = lastUpdateAllAt.get()
            if (now - prev < UPDATE_ALL_MIN_GAP_MS) {
                if (updateAllPending) return                 // 已经排了一次尾随，不重复排
                updateAllPending = true
                val wait = (UPDATE_ALL_MIN_GAP_MS - (now - prev)).coerceAtLeast(50L)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    updateAllPending = false
                    lastUpdateAllAt.set(android.os.SystemClock.elapsedRealtime())
                    updateAllNow(app)
                }, wait)
                return
            }
            lastUpdateAllAt.set(now)
            updateAllNow(app)
        }

        private fun updateAllNow(ctx: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(ctx) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, CarWidgetProvider::class.java))
                if (ids == null || ids.isEmpty()) return
                for (id in ids) render(ctx, mgr, id)
            } catch (_: Throwable) {}
        }

        // ── 渲染 ─────────────────────────────────────────────────────────

        private fun currentBusy(): String? {
            val b = busyCmd ?: return null
            if (System.currentTimeMillis() - busyCmdAt > BUSY_STALE_MS) {
                busyCmd = null
                return null
            }
            return b
        }

        /**
         * 剩余时长**短格式**（第 4 格「充满」态）——与 app.js `fmtDur` 同口径但去空格更紧凑：
         * <1 小时「45分」；≥1 小时「2时30分」；整点「3时」。<=0（无数据）→ 空串。
         */
        private fun fmtDurShort(min: Int): String {
            if (min <= 0) return ""
            if (min < 60) return "${min}分"
            val h = min / 60
            val r = min % 60
            return if (r > 0) "${h}时${r}分" else "${h}时"
        }

        /**
         * 能耗显示（第 4 格「能耗」态）。
         *
         * ★★★ 3.20.60（用户 2026-10-29 23:0x）：「**能耗 只显示电量和油耗，不显示百公里，
         *   不然字体太小不匹配**」。
         *   原来带单位的原样显示 ⇒ 卡片上出现 `6.7kW·h/100km` 这种 13 个字符的串，
         *   格子只有 ~70dp 宽，autoSize 直接把字号按到 9sp，跟旁边「电量 82%」完全不在一个字号上。
         *
         *   新口径：**只留数，单位一律不要**。
         *     · 单个值（纯电 `6.7kW·h/100km` / 纯数字 `17.0`）  ⇒ `6.7`
         *     · 两个值（混动 `(6.7度+2.6升)/百公里`）          ⇒ `6.7/2.6`  —— 前电后油
         *   先剥掉 `/100km`、`100公里`、`百公里` 这类**带数字的分母**再取数，
         *   否则 "6.7kW·h/100km" 会被抓成 6.7 和 100 两个数，显示成 "6.7/100"（错的）。
         *   取不到任何数字才回落 "--"，绝不编 0。
         */
        private fun fmtConsumption(s: String): String {
            val t = s.trim()
            if (t.isEmpty()) return "--"
            // ① 先干掉"每百公里"这类**含数字的单位尾巴**，避免把 100 当成油耗
            val body = t
                .replace(Regex("(?i)/?\\s*100\\s*(km|公里|千米)"), " ")
                .replace(Regex("百公里|每百公里"), " ")
            val nums = Regex("\\d+(?:\\.\\d+)?").findAll(body).map { it.value }.toList()
            if (nums.isEmpty()) return "--"
            fun norm(x: String): String {
                val d = x.toDoubleOrNull() ?: return x
                val r = Math.round(d * 10.0) / 10.0
                return if (r == Math.floor(r)) r.toInt().toString()
                else String.format(java.util.Locale.getDefault(), "%.1f", r)
            }
            return if (nums.size == 1) norm(nums[0])
            else norm(nums[0]) + "/" + norm(nums[1])
        }

        private fun render(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val v = buildViews(ctx, preview = false, size = widgetSize(ctx, mgr, id))
            try { mgr.updateAppWidget(id, v) } catch (_: Throwable) {}
        }

        /** widget 实际显示尺寸（dips）：背景圆角按它换算，否则预裁的弧被 centerCrop 放大失配露方角 */
        private fun widgetSize(ctx: Context, mgr: AppWidgetManager, id: Int): Pair<Int, Int> {
            val def = 320 to 180
            return try {
                val o = mgr.getAppWidgetOptions(id) ?: return def
                val w = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
                val h = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
                if (w <= 0 || h <= 0) def else w to h
            } catch (_: Throwable) { def }
        }

        /**
         * ★★★ 3.23.87：自定义背景图的平均亮度（0..1）；无自定义图 = null。
         *
         * 模拟器实拍（霓虹 8 键 + 内置「秦L」背景 + 不透明度 100%、系统深色模式）：
         * 字色取的是深色模式那一套（#F2F6FB / #8DA0B8），可这张车照是**白底**，
         * 于是「82%」「413」「12873」「12.6」全部白字压白底 —— 四格数据等于没了，
         * 只剩绿胶囊和红色报错能看。根因和 3.16.x 那次「字色跟 night、背景跟滑条各走各的」
         * 是同一个：现在变成了「字色跟 night、背景跟用户挑的图」。
         * 图是用户自己选的，改不了它，只能让**字跟着图走** —— 亮图配深字、暗图配白字。
         *
         * 采样解码到 ≤32px 再逐点算灰度（步长再抽稀到 16×16 左右），几张手机图几毫秒，
         * 比整图解码便宜得多；解码失败一律返回 null（退回主题判定，不改变旧行为）。
         */
        private fun bgLuminance(ctx: Context): Float? = try {
            if (!WidgetCfg.hasCustomBg(ctx)) null
            else {
                val f = WidgetCfg.bgRawFile(ctx).takeIf { it.length() > 0L } ?: WidgetCfg.bgFile(ctx)
                if (!f.exists() || f.length() == 0L) null
                else {
                    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, probe)
                    if (probe.outWidth <= 0 || probe.outHeight <= 0) null
                    else {
                        var s = 1
                        while (probe.outWidth / s > 32 || probe.outHeight / s > 32) s *= 2
                        val bm = BitmapFactory.decodeFile(
                            f.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
                        if (bm == null) null
                        else {
                            var sum = 0.0
                            var n = 0
                            val step = maxOf(1, minOf(bm.width, bm.height) / 16)
                            var y = 0
                            while (y < bm.height) {
                                var x = 0
                                while (x < bm.width) {
                                    val p = bm.getPixel(x, y)
                                    sum += (0.299 * ((p shr 16) and 0xFF) +
                                        0.587 * ((p shr 8) and 0xFF) +
                                        0.114 * (p and 0xFF)) / 255.0
                                    n++
                                    x += step
                                }
                                y += step
                            }
                            bm.recycle()
                            if (n == 0) null else (sum / n).toFloat()
                        }
                    }
                }
            }
        } catch (_: Throwable) { null }

        /**
         * 设置页预览 View —— **本地 inflate 真布局 + 填同一份数据快照**。
         *
         * ★★★ 2026-10-17（用户：「设置里面小组件预览没有用」）：
         *   原实现是 `buildViews(preview=true).apply(ctx, null)` —— 走的是 RemoteViews 那条
         *   **给跨进程 launcher 用**的通道，在本进程里对白名单 / layout 参数更挑剔，
         *   条件不满足就整块静默失败成空白。预览本来就是本进程的普通界面，没有跨进程语义需求，
         *   直接 inflate + 手动填值最稳；数据取自与桌面**同一个** [snap] ⇒ 两边显示口径不漂移。
         * 预览不挂任何点击（点按钮不该真控车）；w_root 是 match_parent，由调用方放进定高容器。
         */
        fun previewView(ctx: Context, wDip: Int = 320, hDip: Int = 180): android.view.View? = try {
            val s = snap(ctx, wDip, hDip)
            // ★ 3.21.08：简约版用另一份布局（左右两栏没有，中间 4 格横排放大）——
            //   预览必须与桌面同一份 layout，否则"设置里看着是详情版、桌面上是简约版"。
            // ★ 3.23.64：三套版式（详情 / 简约 / 8 键）—— 预览必须与桌面同一份 layout
            val lay = layoutOf(ctx)
            val root = android.view.LayoutInflater.from(ctx).inflate(lay, null)
            root.findViewById<android.widget.TextView>(R.id.w_title)?.run {
                text = s.title; setTextColor(s.valColor)
            }
            root.findViewById<android.widget.TextView>(R.id.w_time)?.run {
                text = s.timeTxt; setTextColor(s.timeColor)
            }
            // ★ 3.20.56：标题行的通道图标（纯图标、无文字，用户「在刷新按钮前面加…不用加文字」）
            root.findViewById<android.widget.ImageView>(R.id.w_link_ico)?.run {
                setImageResource(if (s.linkBle) R.drawable.ic_w_ble else R.drawable.ic_w_cloud)
            }
            // ★ 3.20.56：左列 5 枚徽章（每枚带 10dp 小图标）—— 预览与桌面同一份快照
            val capResP = WidgetCfg.capsuleRes(ctx, s.dark)
            // ★ 3.20.83 三档配色：与桌面 buildViews 同一套（预览不许和桌面各说各话）
            val okResP = WidgetCfg.capsuleOkRes(ctx, s.dark)
            val stRowIdsP = intArrayOf(
                R.id.w_st_row1, R.id.w_st_row2, R.id.w_st_row3, R.id.w_st_row4, R.id.w_st_row5,
            )
            val stTxtIdsP = intArrayOf(
                R.id.w_st_lock, R.id.w_st_door, R.id.w_st_win, R.id.w_st_engine, R.id.w_st_charge,
            )
            val stIcoIdsP = intArrayOf(
                R.id.w_st_ico1, R.id.w_st_ico2, R.id.w_st_ico3, R.id.w_st_ico4, R.id.w_st_ico5,
            )
            for (i in stRowIdsP.indices) {
                val rowV = root.findViewById<android.view.View>(stRowIdsP[i])
                if (i < s.states.size) {
                    val item = s.states[i]
                    rowV?.setBackgroundResource(
                        when {
                            item.alert -> WidgetCfg.capsuleAlertRes(ctx)
                            item.good -> okResP
                            else -> capResP
                        }
                    )
                    rowV?.visibility = android.view.View.VISIBLE
                    root.findViewById<android.widget.TextView>(stTxtIdsP[i])?.run {
                        text = item.text
                        setTextColor(if (item.alert || item.good) 0xFFFFFFFF.toInt() else s.labColor)
                    }
                    root.findViewById<android.widget.ImageView>(stIcoIdsP[i])?.run {
                        setImageResource(
                            when {
                                item.alert && item.iconAlert != 0 -> item.iconAlert
                                item.good && item.iconGood != 0 -> item.iconGood
                                else -> item.icon
                            }
                        )
                    }
                } else rowV?.visibility = android.view.View.INVISIBLE
                // ★ 3.20.67：这里必须是 **INVISIBLE 不是 GONE** —— 5 行是 weight=1 等分的，
                //   少一行会让剩下的 4 行各撑高 1/4，右栏还是 5 行 ⇒ 左右立刻错位。
                //   INVISIBLE 保留占位，只是不画（用户「顶边低边保持对齐」）。
            }
            // ★ 3.20.56 胎压块：第一行状态 + 下面 4 个轮子
            // ★ 3.20.67：4 个值拆成 4 个 TextView（右栏 5 行等高，与左栏 5 枚胶囊对齐）
            root.findViewById<android.widget.TextView>(R.id.w_tire_state)?.run {
                text = s.tireState
                setTextColor(
                    when {
                        // ★ 3.20.67：异常那行是**红底**（widget_capsule_alert），字必须是白的，
                        //   不能再涂红色（红底红字 = 看不清）
                        s.tireBad -> 0xFFFFFFFF.toInt()
                        s.tireState.endsWith("--") -> s.labColor
                        else -> ctx.getColor(R.color.w_ico_tire_ok)
                    }
                )
            }
            val tireIdsP = intArrayOf(R.id.w_tire_v1, R.id.w_tire_v2, R.id.w_tire_v3, R.id.w_tire_v4)
            // ★ 3.20.67：右栏 5 行与左栏 5 枚**同一套胶囊底**（昼/夜各一套；胎压异常那行用红底）
            val tireRowIdsP = intArrayOf(
                R.id.w_tire_state, R.id.w_tire_v1, R.id.w_tire_v2, R.id.w_tire_v3, R.id.w_tire_v4,
            )
            for (i in tireRowIdsP.indices) {
                root.findViewById<android.view.View>(tireRowIdsP[i])?.setBackgroundResource(
                    if (i == 0 && s.tireBad) WidgetCfg.capsuleAlertRes(ctx) else capResP
                )
            }
            for (i in tireIdsP.indices) {
                root.findViewById<android.widget.TextView>(tireIdsP[i])?.run {
                    text = s.tire4.getOrElse(i) { "--" }
                    setTextColor(s.valColor)
                }
            }
            // 四格动态标签 + 数值（★ 3.16.90：数据格内容可在卡片设置里自定义）
            val labIds = intArrayOf(R.id.w_lab_battery, R.id.w_lab_range, R.id.w_lab_mileage, R.id.w_lab_energy)
            val valIds = intArrayOf(R.id.w_battery, R.id.w_range, R.id.w_mileage, R.id.w_energy)
            for (i in 0 until WidgetCfg.DATA_N) {
                root.findViewById<android.widget.TextView>(labIds[i])?.run {
                    text = s.labs[i]; setTextColor(s.labColor)
                }
                root.findViewById<android.widget.TextView>(valIds[i])?.run {
                    text = s.vals[i]; setTextColor(s.valColor)
                }
            }
            root.findViewById<android.widget.ImageView>(R.id.w_refresh)?.run {
                setImageResource(R.drawable.ic_w_refresh)
                imageAlpha = if (s.refreshing) 90 else 255
            }
            root.findViewById<android.widget.ImageView>(R.id.w_bg_img)?.run {
                if (s.bgBmp != null) {
                    setImageBitmap(s.bgBmp); visibility = android.view.View.VISIBLE
                } else visibility = android.view.View.GONE
            }
            root.findViewById<android.view.View>(R.id.w_card)?.setBackgroundResource(s.bgRes)
            val bgIds = btnBgIds(ctx)
            val icoIds = btnIcoIds(ctx)
            /* ★ 3.23.72：预览也要打按钮文字 —— 设置页看到的必须和桌面一致，
               否则"设置里明明写着解锁、桌面上却是个锁图标"这类口径漂移会再来一次。 */
            val btnLabIdsP = btnLabIds(ctx)
            val askIds = btnAskIds(ctx)
            val slotIdsP = try { WidgetCfg.slotIds(ctx) } catch (_: Throwable) { emptyList() }
            for (i in 0 until WidgetCfg.slotCount(ctx)) {
                if (i >= bgIds.size || i >= icoIds.size) break
                val askP = s.ask.getOrElse(i) { false }
                if (i < btnLabIdsP.size) {
                    root.findViewById<android.widget.TextView>(btnLabIdsP[i])?.run {
                        text = WidgetCfg.labelOf(slotIdsP.getOrElse(i) { "" })
                        setTextColor(if (askP) 0xFFFFFFFF.toInt() else 0xFF5FE8D2.toInt())
                    }
                }
                if (i < askIds.size) {
                    root.findViewById<android.view.View>(askIds[i])?.visibility =
                        if (askP && !s.busy[i]) android.view.View.VISIBLE else android.view.View.GONE
                }
                if (s.ico[i] == 0) continue
                root.findViewById<android.widget.ImageView>(icoIds[i])?.run {
                    setImageResource(s.ico[i]); imageAlpha = if (s.busy[i]) 90 else 255
                }
                root.findViewById<android.view.View>(bgIds[i])?.setBackgroundResource(
                    WidgetCfg.btnBgRes(ctx, s.busy[i])
                )
            }
            root
        } catch (_: Throwable) { null }

        /**
         * 渲染数据快照 —— 桌面 RemoteViews 与设置页预览**共用同一份**，
         * 只读一次 prefs、只格式化一次，两边显示不会漂移。
         */
        private class Snap(
            val title: String, val timeTxt: String, val timeColor: Int,
            val valColor: Int, val labColor: Int,
            /** ★ 3.16.90：四个数据格（内容可在卡片设置里自定义），vals=数值 labs=标签 */
            val vals: Array<String>, val labs: Array<String>,
            val bgRes: Int, val bgBmp: Bitmap?,
            val ico: IntArray, val cmd: Array<String>, val busy: BooleanArray,
            val refreshing: Boolean,
            /** 图片模式的不透明度 0-255（★3.16.32：直接打在 w_bg_img 上，不再用画布遮挡） */
            val imgAlpha: Int = 255,
            /**
             * ★ 3.20.54（用户「布局不好看」）：状态行改**胶囊徽章**。
             * ★ 3.20.56（用户「左边显示5个车况带小图标」）：每枚再挂一枚 10dp 小图标。
             * ★ 3.20.83 三档配色：异常枚（未上锁/门未关/窗未关）红底白字；良好枚
             *   （已上锁/已关门/已关窗/已上电/充电中/已插枪）绿底白字（昼夜各一枚）；
             *   过渡枚（已熄火/未充电）维持按昼夜的半透明中性胶囊底。
             */
            val states: List<State> = emptyList(),
            /** 卡片当前是否深色主题（选昼/夜胶囊底用）。 */
            val dark: Boolean = false,
            /**
             * ★ 3.20.55（用户「车型显示就是车型显示，车牌号显示就是车牌号，不要车型里面带车牌号」）：
             * 车牌单独存一份。★ 3.20.56 起标题**点一下就在车型 / 车牌之间互换**
             * （prefs `qinl_runtime.widget_title_plate`），所以这里同时给出 [title] 和 [plate]，
             * 由渲染时决定 w_title 上写哪个 —— 不再像 3.20.55 那样两块并排抢宽度。
             */
            val plate: String = "",
            /**
             * ★ 3.20.55（用户「显示蓝牙或者云端标志」）：当前通道。
             * true = 蓝牙长连接已认证（LIVE，可直控）；false = 走云端。
             * 判据只有 `BleDirectSession.isLive()` —— 与控车实际走哪条路同一个开关，
             * 不另立口径（否则卡片说蓝牙、实际发云端，就是两套话）。
             */
            val linkBle: Boolean = false,
            /** ★ 3.20.56 右侧胎压块：第一行状态（胎压正常/胎压异常），下面 4 个值两排。 */
            val tireState: String = "胎压",
            /** 胎压是否异常（决定 w_tire_state 的字色：正常绿 / 异常红）。 */
            val tireBad: Boolean = false,
            /** 「左前 --」×4 —— ★ 3.20.67 起拆成 4 个独立值（右栏一行一个轮子，与左栏 5 枚胶囊同高）。 */
            val tire4: Array<String> = arrayOf("左前 --", "右前 --", "左后 --", "右后 --"),
            /**
             * ★ 3.21.45 防误触：正处于「待确认」的槽位（点过一下、还没到 3 秒）。
             * 渲染时换成强调色底 + 露出「再点一次」小字；长度恒为 [WidgetCfg.SLOT_N]。
             * 放在**末尾**：工厂用位置参数构造，插中间会顶掉后面所有实参。
             */
            val ask: BooleanArray = BooleanArray(WidgetCfg.SLOT_N),
        )

        /**
         * ★ 3.20.56：一枚状态徽章 —— 文本 + 是否异常 + 10dp 小图标。
         *
         * 图标与文本**必须同源**（同一个 brief 字段决定），绝不允许"文字说已关门、图标画一扇开着的门"。
         * [iconAlert] = 异常枚（红底白字）专用的**白色版**图标：
         * RemoteViews 里改色只能用 setInt("setColorFilter", color)，而 launcher 会复用 view 树，
         * 旧的 filter 会残留到下一帧、又没法传 null 清掉 —— 所以白色版备成独立 drawable（3 个）。
         * 0 = 该状态不会出现异常态，直接用 [icon]。
         */
        data class State(
            val text: String, val alert: Boolean, val icon: Int, val iconAlert: Int = 0,
            /**
             * ★ 3.20.83 三档配色（用户：「状态变了颜色没变化、不明显」）：
             * 良好档（绿底白字）= 已上锁/已关门/已关窗/已上电/充电中/已插枪；
             * 异常档（红底白字）= 未上锁/门未关/窗未关（alert）；
             * 过渡档（原中性胶囊）= 已熄火/未充电 —— alert 与 good 都为 false。
             */
            val good: Boolean = false,
            /** 良好档（绿底）专用的白色版图标，同 [iconAlert] 的道理；0 = 无（退回 [icon]）。 */
            val iconGood: Int = 0,
        )

        private fun snap(ctx: Context, wDip: Int = 320, hDip: Int = 180): Snap {
            val json = try { prefs(ctx).getString("last_brief", "") ?: "" } catch (_: Throwable) { "" }
            val b = try { if (json.isBlank()) null else JSONObject(json) } catch (_: Throwable) { null }

            // ① 车型名（★ 3.20.55 用户：「卡片年份是什么鬼」「车型显示就是车型显示，
            //    车牌号显示就是车牌号，不要车型里面带车牌号」）
            //    · 标题 = **只有车型名**：不拼年份款、不拼车牌；
            //    · 车牌单独存一份（★ 3.20.56 起点标题在车型/车牌之间互换，不再并排显示）；
            //      年份不再出现在卡片上。
            //    仍过一遍 splitYear —— 只为把「2023款秦PLUS DM-i」的「2023款」尾巴削掉，
            //    取 .first（车型名），年份 .second 直接丢弃。
            val modelOverride = try {
                CredentialManager.get(CredentialManager.CAR_NAME_OVERRIDE, "").trim()
            } catch (_: Throwable) { "" }
            val rawModel = modelOverride.ifEmpty { b?.optString("model", "").orEmpty().trim() }
            val modelTitle = splitYear(rawModel).first.ifEmpty { "BYD 控车" }
            val plate = b?.optString("plate", "").orEmpty().trim()
            // ★ 3.20.56（用户「型号就显示型号，车牌显示车牌，点击可以互换」）：
            //   标题行**一次只显示一个**，点一下换另一个 —— 开关就是这个 prefs，
            //   由 [ACTION_TOGGLE_TITLE] 翻（3.20.55 曾把它关掉改成"点标题进 App"，现在恢复）。
            //   · 没车牌时开关不生效（否则点了变成一个空标题）；
            //   · `plate` 仍原样留在 Snap 里，渲染和以后的口径都还要用。
            val showPlate = try {
                ctx.getSharedPreferences("qinl_runtime", Context.MODE_PRIVATE)
                    .getBoolean("widget_title_plate", false)
            } catch (_: Throwable) { false }
            val title = if (showPlate && plate.isNotEmpty()) plate else modelTitle
            // 通道标志：蓝牙长连接已认证 ⇒ 蓝牙；否则 ⇒ 云端。判据与控车选路同源。
            val linkBle = try { com.qinl.car.pub.bluetooth.BleDirectSession.isLive() } catch (_: Throwable) { false }

            // ①.5 刷新时间 / 失败原因（失败原因由 [refreshBrief] 写 widget_err；**失败不许静默**）
            /* ★★★ 3.23.8（用户 2026-11-13「桌面卡片刷新不及时，APP 有多种渠道获取到的车况信息
               没有及时反馈到桌面卡片」）：
               卡片的「更新时间」原来只读 `last_brief_at` —— 而那个键的语义是
               **「云端这份数据什么时候取到的」**，蓝牙 0x3D 实时读数**故意不写它**
               （`BleBriefSink.mergeAndPersist` 第 ③ 条约束）。
               于是出现了最容易被当成"卡片坏了"的形态：
                 数据格子已经跟着 0x3D 变成"已锁车 / 车窗关 / 空调开"，
                 底下那行时间却还停在几小时前的云端时刻 ⇒ 用户判定"卡片没刷新"。
               现在取两者的较大值：内容最新到哪一刻，时间就显示到哪一刻。
               `last_brief_at` 本身**不改**（云端语义保持干净），只是显示口径放宽。 */
            val cloudAt = try { prefs(ctx).getLong("last_brief_at", 0L) } catch (_: Throwable) { 0L }
            val bleAt = try { b?.optLong("ble_at", 0L) ?: 0L } catch (_: Throwable) { 0L }
            val at = maxOf(cloudAt, bleAt)
            val atTxt = if (at > 0L) {
                try {
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                        .format(java.util.Date(at))
                } catch (_: Throwable) { "--:--" }
            } else "--:--"
            val err = try { prefs(ctx).getString("widget_err", "").orEmpty() } catch (_: Throwable) { "" }
            val errAt = try { prefs(ctx).getLong("widget_err_at", 0L) } catch (_: Throwable) { 0L }
            val errColor = try { ctx.getColor(R.color.danger) } catch (_: Throwable) { 0xFFFF5252.toInt() }
            // ★ 2026-10-17 主题联动配色（用户「两套主题 白/黑」）—— 根因：文字色跟系统 night 走、
            //   背景却由滑条/遮罩独立控制，浅色系统 + 深底（如图片黑遮罩）⇒ 深字压黑底看不清。
            //   现在 val/lab 两色与背景**绑成一套**：黑底=白系字、白底=深蓝黑字（与 night/day 原值一致）。
            // ★★★ 3.23.87：有自定义背景图时，字色改跟**图的明暗**走（见 [bgLuminance]）——
            //   系统深色模式 + 白底车照会让白字全部糊掉，图是用户自选的，只能让字适应图。
            val bgLum = bgLuminance(ctx)
            val dark = if (bgLum != null) bgLum < 0.55f
                       else try { WidgetCfg.isDark(ctx) } catch (_: Throwable) { false }
            val valColor = if (dark) 0xFFF2F6FB.toInt() else 0xFF1B2A41.toInt()
            val labelColor = if (dark) 0xFF8DA0B8.toInt() else 0xFF55677E.toInt()
            val timeTxt: String
            val timeColor: Int
            when {
                err.isNotEmpty() && errAt >= at -> { timeTxt = "⚠ $err"; timeColor = errColor }
                at <= 0L -> { timeTxt = "点刷新获取车况"; timeColor = labelColor }
                else -> { timeTxt = "更新时间：$atTxt"; timeColor = labelColor }
            }

            // ② 车况四格 —— ★ 3.16.90：每格显示什么由卡片设置「车况数据N」决定（WidgetCfg.dataIds）
            val dataIds = try { WidgetCfg.dataIds(ctx) } catch (_: Throwable) { WidgetCfg.DATAS_DEF }
            val vals = Array(WidgetCfg.DATA_N) { "--" }
            val labs = Array(WidgetCfg.DATA_N) { "" }
            for (i in 0 until WidgetCfg.DATA_N) {
                val (lab, v) = dataCell(dataIds.getOrElse(i) { "" }, b)
                labs[i] = lab; vals[i] = v
            }

            // ④ 四个键位（智能钮按车况切换；控车中的那枚淡态）
            val busy = currentBusy()
            // ★ 3.23.74：预览页可强制覆盖（生产链路 PreviewForce 恒为 null）
            val locked = WidgetPreviewForce.locked
                ?: if (b == null || b.isNull("locked")) null else b.optBoolean("locked")
            val airOn = WidgetPreviewForce.airOn
                ?: if (b == null || b.isNull("air_on")) null else b.optBoolean("air_on")
            /* ★ 3.23.64：槽位数跟着版式走（4 键两套 = 4，8 键版 = 8）。
               以前这里全写死 SLOT_N，8 键版第 5~8 颗按钮会没有数据。 */
            val slotN = WidgetCfg.slotCount(ctx)
            val slotIds = try { WidgetCfg.slotIds(ctx) } catch (_: Throwable) {
                if (slotN == WidgetCfg.SLOT_N8) WidgetCfg.SLOTS_DEF8 else WidgetCfg.SLOTS_DEF
            }
            val ico = IntArray(slotN)
            val cmd = Array(slotN) { "" }
            val busyArr = BooleanArray(slotN)
            for (i in 0 until slotN) {
                val def = WidgetCfg.byId(slotIds.getOrElse(i) { "" }) ?: continue
                /* ★★★ 3.23.74（用户 2026-11-15）：
                   「卡片里面的按钮功能 做成智能的，类似解锁上锁这种，两个状态的图标要不一样」
                 + 「应该是 显示状态和当前状态是反的呀，这样才符合开关的性质」

                 ⇒ **全卡一条铁律：按钮画的是「点下去会变成什么」，不是「现在是什么」。**
                   车锁着 → 画开锁（点了变成开着）；车开着 → 画锁（点了变成锁着）；
                   空调吹着 → 画"关空调"（灰雪花+斜杠）；空调关着 → 画"开空调"（彩色雪花）；
                   开关开着 → 画灰+斜杠（点了关掉）；开关关着 → 画彩色（点了打开）。

                   当前状态另有出处：左边那排胶囊（已上锁 / 空调开 …）。
                   所以「胶囊=现在」「按钮=点一下变什么」，两者天然互补，不会打架。

                   历史：3.20.31~3.23.73 本机开关是"同一张彩色图 + alpha 105"，
                   远看一团灰，分不出开/关；智能空调两态干脆是同一张图。 */
                val swOn = if (def.kind == WidgetCfg.Kind.TOGGLE)
                    (WidgetPreviewForce.toggleOn ?: toggleOn(ctx, def.cmd ?: "")) else false
                val (ic, cm, bs) = when (def.kind) {
                    /* 三个状态，三张图：
                          车已锁 → 开锁图标（点它=解锁）
                          车未锁 → 锁图标（点它=上锁）
                          车况没取到 → 中性「智能锁车」图 —— 未知不能假装是已解锁，
                          否则用户看着开锁图标以为车开着，其实只是还没刷新过车况。 */
                    WidgetCfg.Kind.SMART_LOCK -> Triple(
                        when (locked) {
                            false -> R.drawable.ic_w_lock
                            true -> R.drawable.ic_w_unlock
                            else -> R.drawable.ic_w_smart_lock
                        },
                        if (locked == false) "lock" else "unlock",
                        busy == "unlock" || busy == "lock",
                    )
                    /* 空调（同样遵守"画目标状态"）：
                          开着 → 色块徽章雪花（点它=关空调）
                          关着 → 彩色雪花（点它=开空调）
                         未知 → 彩色雪花（点它=开空调）
                       ★ 3.23.95（用户 2026-11-16「不要用亮度和灰度区分，用户很容易误判」）：
                         原来开着画 ic_w_ac_off（灰雪花+斜杠），在 20dp 下和彩色雪花几乎一样。
                         现在改成 ic_w_ac_badge = 饱和青绿色块 + 白雪花，形状层面直接区分。
                       ⚠ 不能直接改 ic_w_ac_off —— 它还挂在 FIXED「关闭空调」那颗键上，
                         那颗本来就该是"灰斜杠 = 这是关的动作"。 */
                    WidgetCfg.Kind.SMART_AC -> Triple(
                        if (airOn == true) R.drawable.ic_w_ac_badge else R.drawable.ic_w_ac,
                        if (airOn == true) "ac_off" else "ac_on",
                        busy == "ac_on" || busy == "ac_off",
                    )
                    WidgetCfg.Kind.FIXED -> Triple(def.icon, def.cmd ?: "off", busy == def.cmd)
                    // ★ 3.20.31 本机开关：cmd 就是执行器动作名。
                    //   读的是 BleRuntime 同一份 prefs，与车辆页那几个开关**同源**，不会各说各话。
                    //   图标画"点了会变成的样子"：当前开着 → 灰+斜杠（点了关）；
                    //   当前关着 → 彩色原图（点了开）。iconOff 由 3.23.74 生成。
                    WidgetCfg.Kind.TOGGLE -> Triple(
                        if (swOn && def.iconOff != 0) def.iconOff else def.icon,
                        def.cmd ?: "", false,
                    )
                }
                ico[i] = ic; cmd[i] = cm; busyArr[i] = bs
            }

            // ④.5 背景（有图 = 图片底，alpha 由滑条直给；无图 = 纯色档，与旧版一致）
            //      ★ 3.16.32：图片模式不再压"遮罩画布"，滑条 = 图片自身不透明度。
            val bgBmp = try { if (WidgetCfg.hasCustomBg(ctx)) bgBitmap(ctx, wDip, hDip) else null } catch (_: Throwable) { null }
            val bgRes = try { WidgetCfg.bgResOf(ctx) } catch (_: Throwable) { R.drawable.widget_bg }
            val imgA = try { WidgetCfg.imgAlpha(ctx) } catch (_: Throwable) { 255 }

            // ④.6 胶囊徽章列（3.20.54）+ 每枚一枚小图标（3.20.56）。
            //      铁律不变：**brief 里没有的字段一枚都不显示** —— 宁可少一枚，也不编一个"已关门"。
            //      图标与文本必须同一个字段决定，否则会出现"文字说已关门、图标画着开门"。
            val st = ArrayList<State>()
            if (b != null && !b.isNull("locked")) {
                if (b.optBoolean("locked")) st.add(State(
                    "已上锁", false, R.drawable.ic_w_lock, good = true, iconGood = R.drawable.ic_w_lock_w,
                )) else st.add(State("未上锁", true, R.drawable.ic_w_unlock, R.drawable.ic_w_unlock_w))
            }
            val doorKnown = b?.optInt("door_open_known", 0) ?: 0
            if (doorKnown > 0) {
                val openN = b?.optInt("door_open_n", 0) ?: 0
                if (openN > 0) st.add(
                    State("$openN 门未关", true, R.drawable.ic_w_st_door, R.drawable.ic_w_st_door_w)
                ) else st.add(State(
                    "已关门", false, R.drawable.ic_w_st_door, good = true, iconGood = R.drawable.ic_w_st_door_w,
                ))
            }
            val winClosed = if (b == null || b.isNull("windows_closed")) null else b.optBoolean("windows_closed")
            when (winClosed) {
                true -> st.add(State(
                    "已关窗", false, R.drawable.ic_w_windows, good = true, iconGood = R.drawable.ic_w_windows_w,
                ))
                false -> {
                    val openWin = b?.optInt("windows_open_n", 0) ?: 0
                    st.add(
                        State(
                            (if (openWin > 0) "$openWin 窗未关" else "窗未关"),
                            true, R.drawable.ic_w_windows, R.drawable.ic_w_windows_w,
                        )
                    )
                }
                null -> {}
            }
            val engineOn = if (b == null || b.isNull("engine_on")) null else b.optBoolean("engine_on")
            when (engineOn) {
                // ★ 3.20.86（用户）：正常态浅绿、异常态红 —— 已熄火 = 正常（浅绿）；
                //   已上电 / 启动 = 异常醒目（红），对应「没熄火」「启动状态」要红色。
                false -> st.add(State(
                    "已熄火", false, R.drawable.ic_w_st_engine, good = true, iconGood = R.drawable.ic_w_st_engine_w,
                ))
                true -> st.add(State(
                    "已上电", true, R.drawable.ic_w_st_engine, R.drawable.ic_w_st_engine_w,
                ))
                null -> {}
            }
            // ★ 3.20.87（用户「空调开要显示红色，空调关是绿色」）：
            //   空调开 = 红底（alert），空调关 = 绿底（good）。
            when (airOn) {
                true -> st.add(State("空调开", true, R.drawable.ic_w_ac, R.drawable.ic_w_ac_w))
                false -> st.add(State("空调关", false, R.drawable.ic_w_ac_off, good = true, iconGood = R.drawable.ic_w_ac_off_w))
                null -> {}
            }

            // ④.7 ★ 3.20.56 右侧胎压块：状态 + 四个值（用户「第一行显示胎压正常/异常，下面4个胎压值」）
            val tire4 = tireFour(b)
            val (tireSt, tireBad) = tireStatus(b)

            // ④.8 ★ 3.21.45 防误触：哪一颗在等「第二下」。开关关着 ⇒ 恒 false（老观感一字不改）。
            val askArr = BooleanArray(slotN)
            try {
                if (WidgetCfg.confirmCmd(ctx)) {
                    for (i in 0 until slotN) {
                        if (cmd[i].isEmpty()) continue
                        askArr[i] = pendingSlotOf(cmd[i]) == i
                    }
                }
            } catch (_: Throwable) {}

            return Snap(
                title, timeTxt, timeColor, valColor, labelColor,
                vals, labs, bgRes, bgBmp,
                ico, cmd, busyArr, refreshing.get(),
                imgA,
                st, dark,
                plate, linkBle,
                tireSt, tireBad, tire4,
                askArr,
            )
        }

        /**
         * ★ 3.20.56：胎压总判 —— 返回 (状态文本, 是否异常)。
         *
         * 判据只用车本身的数：`tires` 4 个值。
         *   · 全部缺失（"--"）⇒ 「胎压 --」，**不算异常**（没数不等于坏）；
         *   · 任一 < 200 或 > 300 kPa ⇒ 「胎压异常」（乘用车冷态正常区间 230~250，
         *     200/300 是"明显偏低/偏高"的保守边界，不会因为 245/255 这种正常差报红）；
         *   · 其余 ⇒ 「胎压正常」。
         *
         * ⚠ 云端 `vehicleRealTimeResult` 里没有"胎压报警"这类布尔字段（只有四个压力值），
         *   所以只能本地判 —— 判据写在这一个函数里，卡片和以后别的地方都用它，不重复实现。
         */
        private fun tireStatus(b: JSONObject?): Pair<String, Boolean> {
            val arr = try { b?.optJSONArray("tires") } catch (_: Throwable) { null }
                ?: return "胎压 --" to false
            var any = false
            var bad = false
            for (i in 0 until arr.length()) {
                val v = try { arr.optDouble(i, Double.NaN) } catch (_: Throwable) { Double.NaN }
                if (v.isNaN() || v <= 0.0) continue
                any = true
                if (v < 200.0 || v > 300.0) bad = true
            }
            return when {
                !any -> "胎压 --" to false
                bad -> "胎压异常" to true
                else -> "胎压正常" to false
            }
        }

        /**
         * ★ 3.20.31：本机开关当前是不是「开」—— 只读 BleRuntime（与车辆页同一份 prefs）。
         * 动作名 → 开关一一对应；未认识的动作一律按「关」处理（图标淡显，至少不会误显示为开）。
         */
        private fun toggleOn(ctx: Context, action: String): Boolean = try {
            when (action) {
                CarActionRunner.ACTION_NEAR -> BleRuntime.autoNear(ctx)
                // ★ 3.23.10：「磁力上锁」这格已从卡片目录删除（见 WidgetCfg），
                //   这里不再回显；老配置命中时按「关」处理（待几天自然消失）。
                CarActionRunner.ACTION_DOOR_START -> BleRuntime.doorStart(ctx)
                /* ★★★ 3.21.52（用户 2026-11-07）：「**卡片显示必须和手动完全挂钩，手动优先级永远最高**」。
                 *
                 * 旧写法读 `bgPaused()` —— 那个判据是把「用户总开关」和「WiFi/定时/充电/临时下车
                 * 四种自动停采」**或**在一起。后果：定时停采时段里卡片显示"采集已关"，
                 * 而用户明明没关过；此时点一下卡片，`pause = !userPauseOn` 又算出 true（因为
                 * 总开关是开的），**点"开"反而把总开关真关了**。用户视角就是开关乱跳。
                 *
                 * 现在只读 `userPauseOn`（= 用户手动按下的那个开关，落盘值）：
                 *   · 自动停采是"临时休眠"，卡片照常显示"开"，符合用户心智；
                 *   · 手动停 = 显示"关"，且只有手动才能改回来（自动条件解除不会悄悄把它打开）。 */
                CarActionRunner.ACTION_BG_TOGGLE -> !BleRuntime.userPauseOn(ctx)

                /* ★ 3.23.72：新补的 7 个本机开关回显 —— 桌面图标淡/亮必须和 App 里那颗一致，
                   否则"App 显示开着、卡片显示关着"的投诉会立刻来。 */
                ACT_MAG_U -> com.qinl.car.pub.MediaBtProbe.magTriggerUnlock()
                ACT_MAG_L -> com.qinl.car.pub.MediaBtProbe.magTriggerLock()
                ACT_CHARGE_PAUSE -> BleRuntime.chargePauseOn(ctx)
                ACT_SUP_U -> com.qinl.car.pub.MediaBtProbe.suppressUnlock()
                ACT_SUP_L -> com.qinl.car.pub.MediaBtProbe.suppressLock()
                ACT_SUPMAG_U -> com.qinl.car.pub.MediaBtProbe.magSuppressUnlock()
                ACT_SUPMAG_L -> com.qinl.car.pub.MediaBtProbe.magSuppressLock()
                else -> false
            }
        } catch (_: Throwable) { false }

        /**
         * ★ 3.16.90：单个数据格取值（标签 to 数值字符串）。
         * 字段口径与 App 车辆页一致（last_brief）；无数据一律 "--"，不编数。
         */
        private fun dataCell(id: String, b: JSONObject?): Pair<String, String> {
            fun num(k: String): Double = try { b?.optDouble(k, -1.0) ?: -1.0 } catch (_: Throwable) { -1.0 }
            return when (id) {
                "battery" -> "电量" to
                    (if (num("battery") > 0.0 && num("battery") <= 100.0) "${num("battery").toInt()}%" else "--")
                "ev_range" -> "纯电续航" to (if (num("ev_range") > 0.0) "${num("ev_range").toInt()}" else "--")
                "fuel_range" -> "燃油续航" to (if (num("fuel_range") > 0.0) "${num("fuel_range").toInt()}" else "--")
                "mileage" -> "总里程" to (if (num("mileage") > 0.0) "${num("mileage").toInt()}" else "--")
                "consumption" -> "能耗" to fmtConsumption(
                    try { b?.optString("consumption", "").orEmpty() } catch (_: Throwable) { "" })
                "in_car_temp" -> "车内温度" to
                    (if (num("in_car_temp") > -50.0) "${num("in_car_temp").toInt()}°" else "--")
                // ★ 3.20.56：`tires` 从这里撤掉 —— 胎压已固定占最右一整块（见 [tireFour] /
                //   [tireStatus]），不再是可以挑的数据格。WidgetCfg.DATA_CATALOG 里也删了它。
                "energy_smart" -> {
                    // 智能格：充电中→「充满 X分」/ 已插枪→「充电」/ 其余→能耗（与旧版第 4 格同口径）
                    val phase = try { b?.optString("charge_phase", "").orEmpty() } catch (_: Throwable) { "" }
                    val leftMin = try {
                        if (b == null || b.isNull("charge_left_min")) 0 else b.optInt("charge_left_min", 0)
                    } catch (_: Throwable) { 0 }
                    when (phase) {
                        "charging" -> "充满" to fmtDurShort(leftMin).ifEmpty { "充电中" }
                        "gun" -> "充电" to "已插枪"
                        else -> "能耗" to fmtConsumption(
                            try { b?.optString("consumption", "").orEmpty() } catch (_: Throwable) { "" })
                    }
                }
                else -> "" to "--"
            }
        }

        /**
         * ★★★ 客户需求（2026-10-29）：「卡片选胎压只显示一个 要显示四个」
         *   +「四个显示 257 257 257 257，让显示这样不要带小数点，上下两排」。
         *
         * 口径：
         *   · 顺序 = **左前 右前 / 左后 右后**，**两行**（第一行前轮、第二行后轮）；
         *   · **整数、不带小数点** —— 云端 `leftFrontTirepressure` 这类字段本身就是
         *     kPa 整数（实测 257），以前套 `%.1f` 变成 "257.0"，四个数加小数点根本塞不进
         *     一格，被 ellipsize 截成只剩一个 ⇒ 用户看到的就是"只显示一个"。
         *   · 某条缺数据写 "--"，**不拿平均值顶替**（宁可看得出缺，也不编一个数）。
         *
         * ⚠ 换行用 "\n" 转义，配套在 [buildViews] 里按"这个格有没有换行"动态
         *   `setMaxLines(2/1)` —— 不去改 XML 的全局 maxLines：那一改会连带把
         *   电量/续航这些单行数字的 autoSize 结果一起变掉。
         */
        private fun tireFour(b: JSONObject?): Array<String> {
            /* ★★★ 3.20.59（用户 2026-10-29）：「胎压竖排显示 前面加两个字。左前 这样的」
               ⇒ 由「两行两列 `250 250 / 245 245`」改成**一行一个轮子**：
                  左前 250
                  右前 250
                  左后 245
                  右后 245
               顺序 = `BydLocal` 组数组的顺序（leftFront / rightFront / leftRear / rightRear），
               不是这里另猜的 —— 换顺序就等于给用户指错轮子。
               ⚠ 右栏只有 58dp：字号必须跟着从 11sp 降到 9sp（XML 里同步改了），
                 否则「左前 250」会被 ellipsize 成「左前…」，前缀就白加了。
               ★ 3.20.67（用户「右边胎压 和左边 高度顶边低边和样式保持对齐」）：
                 返回 4 个独立字符串 —— 右栏改成和左栏一样的 5 行等高布局，
                 每行一个 TextView（不再是一块多行文本，多行文本撑不出等高）。 */
            val names = arrayOf("左前", "右前", "左后", "右后")
            return try {
                val arr = b?.optJSONArray("tires")
                Array(4) { i ->
                    val v = try { arr?.optDouble(i, Double.NaN) ?: Double.NaN } catch (_: Throwable) { Double.NaN }
                    // **不把 0 / 缺失渲染成 0**：没上报就是 "--"（如实），绝不编一个数字出来。
                    val num = if (v.isNaN() || v <= 0.0) "--" else v.toInt().toString()
                    names[i] + " " + num
                }
            } catch (_: Throwable) {
                Array(4) { i -> names[i] + " --" }
            }
        }

        /* ══════════════════ ★★★ 3.23.64：8 键版（4×3）支持 ══════════════════
           用户 2026-11-15：「把桌面卡片布局这个融入进去 卡片设置里面选这个布局的时候
           后面想出个角标说明作者 抖音id 1057740224 提供」

           版式从两套变三套：详情版（4 键）/ 简约版（4 键）/ 8 键版（两排 × 4 = 8 键）。
           下面四个 helper 是"版式 → 布局/控件 id"的**唯一出处** —— 桌面渲染、设置页预览、
           局部刷新（转圈）三处都走它们，不再各写一份 if。 */

        /** 当前「风格 × 版式」的 layout id（3.23.73 起交给 WidgetCfg.layoutOf 统一判定） */
        fun layoutOf(ctx: Context): Int = WidgetCfg.layoutOf(ctx)

        /** 按钮（整颗）id 数组，按当前版式给 4 个或 8 个 */
        private fun btnBgIds(ctx: Context): IntArray = if (WidgetCfg.is8Key(ctx)) intArrayOf(
            R.id.w_btn_1, R.id.w_btn_2, R.id.w_btn_3, R.id.w_btn_4,
            R.id.w_btn_5, R.id.w_btn_6, R.id.w_btn_7, R.id.w_btn_8,
        ) else intArrayOf(R.id.w_btn_1, R.id.w_btn_2, R.id.w_btn_3, R.id.w_btn_4)

        /** 按钮图标 id 数组 */
        private fun btnIcoIds(ctx: Context): IntArray = if (WidgetCfg.is8Key(ctx)) intArrayOf(
            R.id.w_btn_1_ico, R.id.w_btn_2_ico, R.id.w_btn_3_ico, R.id.w_btn_4_ico,
            R.id.w_btn_5_ico, R.id.w_btn_6_ico, R.id.w_btn_7_ico, R.id.w_btn_8_ico,
        ) else intArrayOf(
            R.id.w_btn_1_ico, R.id.w_btn_2_ico, R.id.w_btn_3_ico, R.id.w_btn_4_ico,
        )

        /** 「再点一次」小字 id 数组（防误触） */
        private fun btnAskIds(ctx: Context): IntArray = if (WidgetCfg.is8Key(ctx)) intArrayOf(
            R.id.w_btn_1_ask, R.id.w_btn_2_ask, R.id.w_btn_3_ask, R.id.w_btn_4_ask,
            R.id.w_btn_5_ask, R.id.w_btn_6_ask, R.id.w_btn_7_ask, R.id.w_btn_8_ask,
        ) else intArrayOf(
            R.id.w_btn_1_ask, R.id.w_btn_2_ask, R.id.w_btn_3_ask, R.id.w_btn_4_ask,
        )

        /**
         * ★★★ 3.23.72：按钮**文字** id 数组（V8.10 的「图标 + 文字」结构）。
         *
         * 以前按钮只有图标 + 待确认时才冒一行小字，桌面上 4~8 颗全凭记图标。
         * 现在每颗键常显功能名（8.5~9sp 粗体横排），一眼能看懂。
         * 三套版式都有这组 id（car_widget / car_widget_simple 各 4 个，car_widget_8key 8 个），
         * 所以这里不需要按版式分支判断 —— 统一取 8 个，布局里没有的 id
         * RemoteViews 会自己跳过（同 [buildViews] 顶部注释的口径）。
         */
        /* ★ 3.23.73：经典风格布局里**没有** `w_btn_N_lab`（那颗按钮是"大图标居中、无文字"）。
           这里返回空数组，渲染循环里的 `if (i < slotLabIds.size)` 会整段跳过，
           不会往不存在的 id 上 setText —— 那种情况 RemoteViews 是**整张卡静默不更新**。 */
        private fun btnLabIds(ctx: Context): IntArray =
            if (!WidgetCfg.isNeon(ctx)) intArrayOf() else if (WidgetCfg.is8Key(ctx)) intArrayOf(
                R.id.w_btn_1_lab, R.id.w_btn_2_lab, R.id.w_btn_3_lab, R.id.w_btn_4_lab,
                R.id.w_btn_5_lab, R.id.w_btn_6_lab, R.id.w_btn_7_lab, R.id.w_btn_8_lab,
            ) else intArrayOf(
                R.id.w_btn_1_lab, R.id.w_btn_2_lab, R.id.w_btn_3_lab, R.id.w_btn_4_lab,
            )

        /** 构建一份完整的 RemoteViews（桌面 [render] 用；数据与设置页预览共用 [snap]） */
        private fun buildViews(
            ctx: Context, preview: Boolean,
            size: Pair<Int, Int> = 320 to 180,
        ): RemoteViews {
            // ★★★ 3.21.08：两套版式，**同一份快照、同一份配置** ——
            //   简约版（car_widget_simple.xml）只是没有左右两栏、4 个数据格横排放大；
            //   下面所有 setTextViewText / setInt 都按 id 打，简约版布局里缺的 id
            //   RemoteViews 会自己跳过（ReflectionAction 对 findViewById==null 直接 return），
            //   所以不需要给每一处再套 if。
            val v = RemoteViews(ctx.packageName, layoutOf(ctx))
            val s = snap(ctx, size.first, size.second)
            /* ★ 3.16.90 修订（用户）：「启用开关 + 显示项自定义」撤销 —— 卡片是用户自己添加的，
               开关无意义；显示布局固定，不自定义。恒按完整布局渲染。 */
            try { v.setTextColor(R.id.w_time, s.timeColor) } catch (_: Throwable) {}
            try { v.setTextColor(R.id.w_title, s.valColor) } catch (_: Throwable) {}
            // 刷新钮：刷新中淡态；**常态显式重置静态图标** —— 动画帧是 partial update 打上去的，
            // launcher 对相同 layoutId 会复用 view 树、只应用新 actions（见 [startSpin] 注）。
            if (!s.refreshing) {
                try { v.setImageViewResource(R.id.w_refresh, R.drawable.ic_w_refresh) } catch (_: Throwable) {}
            }
            try { v.setInt(R.id.w_refresh, "setImageAlpha", if (s.refreshing) 90 else 255) } catch (_: Throwable) {}

            v.setTextViewText(R.id.w_battery, s.vals[0])
            v.setTextViewText(R.id.w_range, s.vals[1])
            v.setTextViewText(R.id.w_mileage, s.vals[2])
            v.setTextViewText(R.id.w_energy, s.vals[3])
            /* ★ 客户需求（2026-10-29）「胎压…上下两排」：
               只有内容里真的带换行的格才放开到 2 行（当前只有胎压这么拼），
               其它格保持 1 行 —— XML 里若统一改成 maxLines=2，
               电量/续航这些单行数字的 autoSize 结果会跟着变（字号/高度都动）。 */
            val valIds = intArrayOf(R.id.w_battery, R.id.w_range, R.id.w_mileage, R.id.w_energy)
            for (i in valIds.indices) {
                val lines = if (s.vals[i].indexOf('\n') >= 0) 2 else 1
                try { v.setInt(valIds[i], "setMaxLines", lines) } catch (_: Throwable) {}
            }
            // ★ 3.16.90：标签也动态（数据格内容可自定义）
            v.setTextViewText(R.id.w_lab_battery, s.labs[0])
            v.setTextViewText(R.id.w_lab_range, s.labs[1])
            v.setTextViewText(R.id.w_lab_mileage, s.labs[2])
            v.setTextViewText(R.id.w_lab_energy, s.labs[3])
            // ★★★ 3.16.90 二修（用户「桌面卡片为啥不能更新？点刷新更新时间没有反应」）：
            //   上一版删「停用态」时把这两行 setTextViewText 一起删了 —— 标题和更新时间
            //   从此永远停在旧渲染上，刷新拉到新数据也不落文字。必须补回。
            v.setTextViewText(R.id.w_title, s.title)
            v.setTextViewText(R.id.w_time, s.timeTxt)
            // ★ 3.20.56：通道图标（蓝牙/云端）—— 纯图标，挂在刷新钮左边。
            //   恒显示：没连上蓝牙就是走云端，不存在"未知"状态。
            try {
                v.setImageViewResource(
                    R.id.w_link_ico,
                    if (s.linkBle) R.drawable.ic_w_ble else R.drawable.ic_w_cloud,
                )
            } catch (_: Throwable) {}
            // ★ 3.20.56：左列 5 枚徽章 —— 每枚 = 容器(胶囊底) + 10dp 图标 + 文本。
            //   缺数据的枚整行 GONE（竖列自然收紧，不留空位）；异常枚红底白字白图标。
            val stRowIds = intArrayOf(
                R.id.w_st_row1, R.id.w_st_row2, R.id.w_st_row3, R.id.w_st_row4, R.id.w_st_row5,
            )
            val stTxtIds = intArrayOf(
                R.id.w_st_lock, R.id.w_st_door, R.id.w_st_win, R.id.w_st_engine, R.id.w_st_charge,
            )
            val stIcoIds = intArrayOf(
                R.id.w_st_ico1, R.id.w_st_ico2, R.id.w_st_ico3, R.id.w_st_ico4, R.id.w_st_ico5,
            )
            val capRes = WidgetCfg.capsuleRes(ctx, s.dark)
            // ★ 3.20.83 三档配色：红=异常 / 绿=良好（昼夜各一枚实底绿）/ 中性灰=过渡态
            val okRes = WidgetCfg.capsuleOkRes(ctx, s.dark)
            for (i in stRowIds.indices) {
                if (i < s.states.size) {
                    val item = s.states[i]
                    v.setViewVisibility(stRowIds[i], android.view.View.VISIBLE)
                    try {
                        v.setInt(
                            stRowIds[i], "setBackgroundResource",
                            when {
                                item.alert -> WidgetCfg.capsuleAlertRes(ctx)
                                item.good -> okRes
                                else -> capRes
                            },
                        )
                    } catch (_: Throwable) {}
                    v.setTextViewText(stTxtIds[i], item.text)
                    try {
                        // 红底/绿底都用白字（与 alert 同口径），中性胶囊维持主题标签色
                        v.setTextColor(
                            stTxtIds[i],
                            if (item.alert || item.good) 0xFFFFFFFF.toInt() else s.labColor,
                        )
                    } catch (_: Throwable) {}
                    try {
                        v.setImageViewResource(
                            stIcoIds[i],
                            when {
                                item.alert && item.iconAlert != 0 -> item.iconAlert
                                item.good && item.iconGood != 0 -> item.iconGood
                                else -> item.icon
                            },
                        )
                    } catch (_: Throwable) {}
                } else {
                    // ★ 3.20.67：INVISIBLE（占位），理由同预览里那段注释 —— 5 行 weight=1 必须恒满
                    v.setViewVisibility(stRowIds[i], android.view.View.INVISIBLE)
                }
            }
            // ★ 3.20.56 胎压块：第一行状态 + 两排四个值
            v.setTextViewText(R.id.w_tire_state, s.tireState)
            try {
                v.setTextColor(
                    R.id.w_tire_state,
                    when {
                        s.tireBad -> ctx.getColor(R.color.w_ico_tire_bad)
                        s.tireState.endsWith("--") -> s.labColor
                        else -> ctx.getColor(R.color.w_ico_tire_ok)
                    },
                )
            } catch (_: Throwable) {}
            // ★ 3.20.67：右栏 4 个轮子拆成 4 行（与左栏 5 枚胶囊等高对齐）
            // ★ 3.20.67：右栏 5 行背景与左栏同一套（昼/夜）；第一行胎压异常时红底白字
            val tireRowIds = intArrayOf(
                R.id.w_tire_state, R.id.w_tire_v1, R.id.w_tire_v2, R.id.w_tire_v3, R.id.w_tire_v4,
            )
            for (i in tireRowIds.indices) {
                try {
                    v.setInt(
                        tireRowIds[i], "setBackgroundResource",
                        if (i == 0 && s.tireBad) WidgetCfg.capsuleAlertRes(ctx) else capRes,
                    )
                } catch (_: Throwable) {}
            }
            val tireViewIds = intArrayOf(R.id.w_tire_v1, R.id.w_tire_v2, R.id.w_tire_v3, R.id.w_tire_v4)
            for (i in tireViewIds.indices) {
                v.setTextViewText(tireViewIds[i], s.tire4.getOrElse(i) { "--" })
                try { v.setTextColor(tireViewIds[i], s.valColor) } catch (_: Throwable) {}
            }
            // 胎压异常那一行是红底 ⇒ 字必须是白的（与左栏异常胶囊一致）
            try {
                if (s.tireBad) v.setTextColor(R.id.w_tire_state, 0xFFFFFFFF.toInt())
            } catch (_: Throwable) {}
            // ★ 主题联动文字色（数值=白/深一套，标签同套；静态标签三格也一并刷）
            for (id in intArrayOf(
                R.id.w_battery, R.id.w_range, R.id.w_mileage, R.id.w_energy,
            )) { try { v.setTextColor(id, s.valColor) } catch (_: Throwable) {} }
            for (id in intArrayOf(
                R.id.w_lab_energy, R.id.w_lab_battery, R.id.w_lab_range, R.id.w_lab_mileage,
            )) { try { v.setTextColor(id, s.labColor) } catch (_: Throwable) {} }

            /* ★ 3.23.64：8 键版是两排 × 4 颗（w_btn_1..8），4 键版仍只有前四个 id。
               三个数组由 helper 按当前版式拼，循环上界改成快照里的实际槽位数。 */
            val slotViewIds = btnBgIds(ctx)
            val slotIcoIds = btnIcoIds(ctx)
            // ★ 3.21.45 防误触的「再点一次」小字（布局里 visibility=gone，只在待确认时露出）
            val slotAskIds = btnAskIds(ctx)
            /* ★★★ 3.23.72：按钮文字（V8.10 的「图标 + 文字」结构）。
               常态青绿 #5FE8D2（与他定稿同色），**待二次确认时变纯白** ——
               以前靠"再点一次"那行小字提示，现在文字本身变色，更醒目。 */
            val slotLabIds = btnLabIds(ctx)
            val slotIdsNow = try { WidgetCfg.slotIds(ctx) } catch (_: Throwable) { emptyList() }
            for (i in 0 until s.ico.size) {
                if (i >= slotViewIds.size || i >= slotIcoIds.size) break
                val ask = s.ask.getOrElse(i) { false }
                if (i < slotLabIds.size) {
                    try {
                        v.setTextViewText(
                            slotLabIds[i],
                            WidgetCfg.labelOf(slotIdsNow.getOrElse(i) { "" }),
                        )
                        v.setTextColor(
                            slotLabIds[i],
                            if (ask) 0xFFFFFFFF.toInt() else 0xFF5FE8D2.toInt(),
                        )
                    } catch (_: Throwable) {}
                }
                if (s.ico[i] == 0) continue
                renderBtnIco(ctx, v, slotViewIds[i], slotIcoIds[i], s.ico[i], s.busy[i], ask)
                // ★ 3.23.74：开关的「开/关」不再靠 alpha 区分（3.20.31~3.23.73 是压到 105，
                //   远看一团灰），改成**两张不同的图**：按钮画"点了会变成什么"，
                //   见 snap() ④ 段。这里不再叠透明度，免得把灰斜杠图压糊。
                try {
                    // 正在执行那颗不上小字：命令都发出去了还催「再点一次」只会让人以为要点第三下
                    v.setViewVisibility(
                        slotAskIds[i],
                        if (ask && !s.busy[i]) android.view.View.VISIBLE else android.view.View.GONE,
                    )
                } catch (_: Throwable) {}
                // reqCode = 100+i（槽 101..104，固定不随配置变 —— 同槽换功能靠 FLAG_UPDATE_CURRENT
                // 刷新 extra 实现「显示什么发什么」）；预览模式不挂（设置页里点按钮不该真控车）。
                if (!preview) v.setOnClickPendingIntent(slotViewIds[i], cmdPi(ctx, s.cmd[i], 100 + i, i))
            }

            try {
                if (s.bgBmp != null) {
                    v.setImageViewBitmap(R.id.w_bg_img, s.bgBmp)
                    v.setViewVisibility(R.id.w_bg_img, android.view.View.VISIBLE)
                    // ★ 3.16.32：滑条 = **图片自身的不透明度**（0-255），直接打到 ImageView 上。
                    //   setImageAlpha 在 RemoteViews 反射白名单内（同 [w_refresh] 的淡态用法）。
                    v.setInt(R.id.w_bg_img, "setImageAlpha", s.imgAlpha.coerceIn(0, 255))
                } else {
                    v.setViewVisibility(R.id.w_bg_img, android.view.View.GONE)
                }
                v.setInt(R.id.w_card, "setBackgroundResource", s.bgRes)
            } catch (_: Throwable) {}

            // 点击：刷新钮（reqCode 2）= 主动从云端拉一次；设置钮（8）= 设置页；卡片空白 = 打开 App。
            if (!preview) {
                v.setOnClickPendingIntent(R.id.w_refresh, selfPi(ctx, ACTION_REFRESH, null, 2))
                // ★ 2026-10-17（用户）：刷新钮太小 → 点「更新时间」也当刷新
                v.setOnClickPendingIntent(R.id.w_time, selfPi(ctx, ACTION_REFRESH, null, 3))
                // ★ 3.20.56（用户「型号就显示型号，车牌显示车牌，点击可以互换」）：
                //   点标题 = 在车型 / 车牌之间切换（翻 widget_title_plate 后整卡重绘）。
                //   进 App 点卡片空白处（w_root）即可，不占标题这一下。
                v.setOnClickPendingIntent(R.id.w_title, selfPi(ctx, ACTION_TOGGLE_TITLE, null, 4))
                v.setOnClickPendingIntent(R.id.w_settings, settingsPi(ctx))
                v.setOnClickPendingIntent(R.id.w_root, openAppPi(ctx))
            }

            return v
        }

        // ── 车名（口径与 App 顶栏一致）────────────────────────────────────

        /**
         * 拆「车型名 + 年份」：
         *   · 车型名里带「XXXX款」→ 年份取那 4 位、车型名去掉「款」尾巴（`2023款秦PLUS DM-i`
         *     → `秦PLUS DM-i` + `2023`）—— 与 app.js 顶栏同口径，年份在标题里**只出现一次**；
         *   · 不带 → 原样返回，年份交给 VIN 兜底（调用方处理）。
         */
        private fun splitYear(raw: String): Pair<String, String> {
            val m = Regex("(\\d{4})\\s*款").find(raw) ?: return raw to ""
            val name = (raw.substring(0, m.range.first) + raw.substring(m.range.last + 1))
                .trim().trim('·', '-', '—', ' ')
                .trim()
            return name.ifEmpty { raw } to m.groupValues[1]
        }

        // ★ 3.20.55：vinYearOf()（VIN 第 10 位 → 年款码）已删 —— 卡片不再显示年份
        //   （用户：「卡片年份是什么鬼」），该函数从此没有调用方，留着就是死代码。
        //   WebBridge 里那份同表函数仍服务于 App 顶栏，与卡片无关。

        // ── 位图（自定义背景，带进程内缓存）───────────────────────────────

        // ★★★ 2026-10-17（用户：「取消小图片显示，设置里面也移除」）：车模小图的位图缓存 /
        //   invalidateCarCache / carModelBitmap 整块删除（连带 ThemeManager 依赖也不再需要）。

        /** 自定义背景位图缓存：key = (图时间戳, 显示宽 dip, 显示高 dip) —— 尺寸变了要重裁角 */
        @Volatile private var bgBmp: Bitmap? = null
        @Volatile private var bgKey: Triple<Long, Int, Int>? = null

        /** 恢复默认底 / 换图后清缓存（否则会一直用旧位图渲染） */
        fun invalidateBgCache() {
            bgBmp = null
            bgKey = null
        }

        /**
         * 卡片背景位图（★ 动态圆角版，修「四角露方角」）：
         *  · 图源 = [WidgetCfg.bgRawFile]（直角原图，新链路）；无则回落旧 [WidgetCfg.bgFile]
         *    （旧用户已预裁圆角的图，直接用）；
         *  · centerCrop 到卡片真实纵横比，宽压到 ≤[BG_BMP_MAX_W]（Binder 1MB 限制）；
         *  · 圆角半径按显示比例换算：`20dp x (位图宽 / 显示宽px)` —— launcher 放大后弧恒等于 20dp，
         *    与 w_card 遮罩弧严丝合缝。
         */
        private fun bgBitmap(ctx: Context, wDip: Int, hDip: Int): Bitmap? {
            val raw = try { WidgetCfg.bgRawFile(ctx) } catch (_: Throwable) { null }
            val legacy = try { WidgetCfg.bgFile(ctx) } catch (_: Throwable) { null }
            val f = when {
                raw != null && raw.isFile && raw.length() > 0L -> raw
                legacy != null && legacy.isFile && legacy.length() > 0L -> legacy
                else -> return null
            }
            val legacyMode = f == legacy
            val stamp = f.lastModified()
            val key = Triple(stamp, wDip, hDip)
            bgBmp?.let { if (bgKey == key && !it.isRecycled) return it }

            val den = ctx.resources.displayMetrics.density
            val dispWpx = (wDip * den).toInt().coerceAtLeast(1)
            val dispHpx = (hDip * den).toInt().coerceAtLeast(1)
            val bmp = try { BitmapFactory.decodeFile(f.absolutePath) } catch (_: Throwable) { null }
                ?: return null
            try {
                if (legacyMode) return bmp.also { bgBmp = it; bgKey = key }
                val srcR = bmp.width.toFloat() / bmp.height
                val dstR = dispWpx.toFloat() / dispHpx
                var cw = bmp.width; var ch = bmp.height
                var cx = 0; var cy = 0
                if (srcR > dstR) { cw = (bmp.height * dstR).toInt(); cx = (bmp.width - cw) / 2 }
                else { ch = (bmp.width / dstR).toInt(); cy = (bmp.height - ch) / 2 }
                val cropped = Bitmap.createBitmap(bmp, cx, cy, cw.coerceAtLeast(1), ch.coerceAtLeast(1))
                val tw = cw.coerceAtMost(BG_BMP_MAX_W)
                val th = (ch.toLong() * tw / cw).toInt().coerceAtLeast(1)
                val scaled = if (tw != cw) Bitmap.createScaledBitmap(cropped, tw, th, true) else cropped
                if (scaled !== cropped) cropped.recycle()
                /* ★★★ 3.21.26：圆角统一读 WidgetCfg.BG_CORNER_DP（原来是写死的 20f）。
                   这张图盖在底色 shape 之上，圆角必须与 drawable 完全一致，
                   否则自定义背景图模式下四个角会露出直角。
                   ⚠ 常量本身已和各 drawable 目录下 widget_bg 系列的 26dp 对齐，此处不再单独写数字。 */
                val radiusPx = com.qinl.car.pub.widget.WidgetCfg.BG_CORNER_DP * den * tw.toFloat() / dispWpx
                val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(out)
                val pt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or
                    android.graphics.Paint.FILTER_BITMAP_FLAG)
                pt.shader = android.graphics.BitmapShader(
                    scaled, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
                c.drawRoundRect(android.graphics.RectF(0f, 0f, tw.toFloat(), th.toFloat()),
                    radiusPx, radiusPx, pt)
                if (scaled !== out) scaled.recycle()
                bgBmp = out; bgKey = key
                return out
            } catch (_: Throwable) {
                return bmp
            }
        }

        /** 背景位图宽度上限（ARGB_8888：640x300x4 约 0.75MB < Binder 1MB） */
        private const val BG_BMP_MAX_W = 640

        /**
         * 图标按钮渲染（只有图标，无文字）。
         * 控车中 = 淡背景 + 图标降透明度（等结果）；待确认 = 强调色描边底（等第二下）；其余常态。
         */
        private fun renderBtnIco(
            ctx: Context,
            v: RemoteViews, btnId: Int, icoId: Int, icoRes: Int, busy: Boolean, ask: Boolean = false,
        ) {
            v.setImageViewResource(icoId, icoRes)
            v.setInt(btnId, "setBackgroundResource",
                when {
                    // 控车中优先：真在跑的时候绝不能看起来像"还在等你点第二下"
                    busy -> WidgetCfg.btnBgRes(ctx, true)
                    ask -> WidgetCfg.btnConfirmBgRes(ctx)
                    else -> WidgetCfg.btnBgRes(ctx, false)
                })
            // 图标透明度：常态 255 / 控车中 90（≈35%）；setImageAlpha 在 RemoteViews 允许列表内
            try { v.setInt(icoId, "setImageAlpha", if (busy) 90 else 255) } catch (_: Throwable) {}
        }

        // ── PendingIntent 工厂 ───────────────────────────────────────────

        private fun selfPi(ctx: Context, action: String, extra: String?, req: Int): PendingIntent {
            val i = Intent(ctx, CarWidgetProvider::class.java).setAction(action)
            if (extra != null) i.putExtra(EXTRA_CMD, extra)
            return PendingIntent.getBroadcast(ctx, req, i, PI_FLAGS)
        }

        /**
         * 控车钮的 PendingIntent。
         * ★ 3.21.45：多带一个 [EXTRA_SLOT] —— 防误触要判「第二次点的是不是**同一颗**」，
         *   而广播收端拿不到 requestCode（系统不传），只能把槽位随 Intent 一起发。
         *   filterEquals 不看 extras，同 reqCode 会复用同一个 PendingIntent 并由
         *   FLAG_UPDATE_CURRENT 刷新 extras ⇒ 换功能后发的仍是当前动作，不会串。
         */
        private fun cmdPi(ctx: Context, action: String, req: Int, slot: Int = -1): PendingIntent {
            val i = Intent(ctx, CarWidgetProvider::class.java)
                .setAction(ACTION_CMD)
                .putExtra(EXTRA_CMD, action)
            if (slot >= 0) i.putExtra(EXTRA_SLOT, slot)
            return PendingIntent.getBroadcast(ctx, req, i, PI_FLAGS)
        }

        private fun openAppPi(ctx: Context): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return PendingIntent.getActivity(ctx, 9, i, PI_FLAGS)
        }

        /** 设置钮（reqCode 8）：打开小组件设置页（背景图 + 不透明度 + 车控功能 1..4） */
        private fun settingsPi(ctx: Context): PendingIntent {
            val i = Intent(ctx, WidgetSettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return PendingIntent.getActivity(ctx, 8, i, PI_FLAGS)
        }

        // ── 刷新钮转圈动画 ──────────────────────────────────────────────
        //   RemoteViews 里做动画的稳妥路子 = **App 侧驱动逐帧**（partialUpdateAppWidget），
        //   不赌各家 launcher 对 animation-list / animated-vector 的播放支持（HyperOS 实现不一）。
        //   12 帧 × 30° × 80ms ≈ 1 秒一圈；帧位图懒生成 + 进程内缓存（首次刷新后零开销）。
        //   ⚠ 与 render 的「相同 layoutId 复用 view」机制配合：动画帧是 partial update，
        //     全量 render（buildViews）在常态会**显式重置**静态图标，否则残帧留在刷新钮上。

        private val spinning = AtomicBoolean(false)

        private const val SPIN_FRAMES = 12
        private const val SPIN_STEP_MS = 80L
        private const val SPIN_BMP_SIZE = 96

        private val spinBmps = arrayOfNulls<Bitmap>(SPIN_FRAMES)

        /** 第 i 帧：把 ic_w_refresh 绕中心旋转 i*30° 画进 96×96 方图（全幅画入，任意角度不裁角） */
        private fun spinFrame(ctx: Context, i: Int): Bitmap? {
            spinBmps[i]?.let { return it }
            return try {
                val size = SPIN_BMP_SIZE
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(bmp)
                val d = ctx.getDrawable(R.drawable.ic_w_refresh) ?: return null
                d.setBounds(0, 0, size, size)
                c.save()
                c.rotate(i * 360f / SPIN_FRAMES, size / 2f, size / 2f)
                d.draw(c)
                c.restore()
                spinBmps[i] = bmp
                bmp
            } catch (_: Throwable) { null }
        }

        /** 启动转圈（幂等；循环自行在 refreshing=false 后退出，最多再落 1 帧） */
        private fun startSpin(ctx: Context) {
            if (!spinning.compareAndSet(false, true)) return
            scope.launch {
                var i = 0
                try {
                    while (spinning.get() && refreshing.get()) {
                        val frame = spinFrame(ctx, i % SPIN_FRAMES)
                        val mgr = AppWidgetManager.getInstance(ctx)
                        val ids = mgr?.getAppWidgetIds(
                            ComponentName(ctx, CarWidgetProvider::class.java)
                        )
                        if (frame != null && ids != null) {
                            for (id in ids) {
                                try {
                                    // ★ 3.21.08：局部刷新也要用**当前版式**的 layoutId ——
                                    //   否则简约版卡片上转圈动画会被 launcher 当成另一套视图丢弃。
                                    val pv = RemoteViews(ctx.packageName, layoutOf(ctx))
                                    pv.setImageViewBitmap(R.id.w_refresh, frame)
                                    mgr.partiallyUpdateAppWidget(id, pv)
                                } catch (_: Throwable) {}
                            }
                        }
                        i++
                        delay(SPIN_STEP_MS)
                    }
                } finally {
                    spinning.set(false)
                }
            }
        }

        // ── 刷新（主动拉一次车况，回写缓存 + 更新 widget）─────────────────

        /** 记下本次刷新失败的原因 —— 卡片上直接显示（红色小字）+ 写 App 日志，绝不静默
         *
         *  ★★★ 3.23.87：卡片上的 `w_time` 是标题行里的一个 wrap_content TextView，
         *  只认 `maxLines=1` 不认宽度 —— 提示写「尚未授权：请先在账户页「钥匙授权」扫一次码」
         *  （23 字，实测 240dp）时会**先把整行占满**，把 weight=1 的 `w_title`
         *  压成 0 宽，「BYD 控车」直接变成「…」（模拟器实拍确认）。
         *  两道处理：① 6 个布局给 `w_time` 加 `maxWidth=140dp` 硬兜底；
         *  ② 这里把存盘文案收到 20 字，多余的交给省略号，完整原因仍原样进 AppLog。
         *  [logDetail] 用于「卡片上要短、日志里要全」的场景（如带异常类名）。 */
        private fun setErr(ctx: Context, msg: String, logDetail: String? = null) {
            val short = msg.trim().take(20)
            try {
                prefs(ctx).edit()
                    .putString("widget_err", short)
                    .putLong("widget_err_at", System.currentTimeMillis())
                    .apply()
            } catch (_: Throwable) {}
            try { AppLog.add("桌面小组件：刷新失败 —— ${logDetail ?: msg}") } catch (_: Throwable) {}
        }

        /** 刷新成功 → 清掉上一条失败提示 */
        private fun clearErr(ctx: Context) {
            try { prefs(ctx).edit().remove("widget_err").remove("widget_err_at").apply() } catch (_: Throwable) {}
        }

        private fun refreshBrief(ctx: Context) {
            // ★ 互斥要能**自愈**：App 主界面的车况链路带 realtimeGate 串行锁 + 轮询，
            //   widget 这一轮可能被主界面正在跑的请求挡在后面长时间不返回；不设上限的话
            //   `refreshing` 会一直是 true，用户再点刷新全被下面那行 return 掉 ——
            //   表现就是「点了刷新没反应」。超时即强制复位，允许重新点。
            if (refreshing.get() && System.currentTimeMillis() - refreshingAt > REFRESH_STALE_MS) {
                refreshing.set(false)
                try { AppLog.add("桌面小组件：上一轮刷新超过 ${REFRESH_STALE_MS / 1000}s 未返回，强制复位后重试") } catch (_: Throwable) {}
            }
            if (!refreshing.compareAndSet(false, true)) return
            refreshingAt = System.currentTimeMillis()
            // 立即重渲染一次：刷新钮进入「淡态」提示正在拉取（轻量、幂等）
            updateAll(ctx)
            startSpin(ctx)
            scope.launch {
                try {
                    // ★★★ 2026-10-17（用户：「刷新车况为什么要登录账户？」）：
                    //   账户密码与**扫码授权会话**是两条合法凭据，哪条有走哪条 ——
                    //   判定口径与 App 主界面（WebBridge.doStatus）**完全同款**。
                    //   以前这里只认账号密码（BydLocal.isConfigured），扫码用户点刷新就被
                    //   「未配置账号」挡死，而 App 里车况明明是通的 —— 这就是用户看到的矛盾。
                    val hasAccount = try { BydLocal.isConfigured() } catch (_: Throwable) { false }
                    val hasWatch = try { WatchCloud.hasSession() } catch (_: Throwable) { false }
                    if (!hasAccount && !hasWatch) {
                        // 3.23.87：卡片上只放得下 13 个汉字左右，长句留给日志
                        setErr(ctx, "未授权：去 App 账户页扫码",
                            logDetail = "尚未授权：请先在账户页「钥匙授权」扫一次码")
                        return@launch
                    }
                    // ★★★ 2026-10-17：给整轮拉取加**硬超时** —— 超时也报出来，
                    //   而不是让用户看着转圈干等（这正是「点刷新也没」的观感来源之一）。
                    val map = withTimeoutOrNull(REFRESH_TIMEOUT_MS) {
                        // ★ 3.22.21：小组件进程可能还没被任何入口 attach 过 —— 保底挂一次，
                        //   然后统一走 CloudRoute（内部按凭据自选账号/扫码通道）。
                        WatchCloud.attach(ctx.applicationContext)
                        com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
                    }
                    if (map == null) {
                        setErr(ctx, "云端超时，请再点一次",
                            logDetail = "云端超时 ${REFRESH_TIMEOUT_MS / 1000}s，请再点一次刷新")
                        return@launch
                    }
                    val brief = JSONObject()
                    for ((k, v) in map) putAny(brief, k, v)
                    // 与 WebBridge.doStatus 同款：全 0 空壳不当数据用（不覆盖旧缓存）
                    val shell = isEmptyShell(brief)
                    brief.put("stale", shell)
                    if (shell) brief.put("empty", true)
                    if (!shell) {
                        val json = brief.toString()
                        val at = System.currentTimeMillis()
                        try {
                            prefs(ctx).edit()
                                .putString("last_brief", json)
                                .putLong("last_brief_at", at)
                                .apply()
                        } catch (_: Throwable) {}
                        // 与 App 刷新同寿：登记给控车前门控用（CarStateGate）
                        try { CarStateGate.record(json, at) } catch (_: Throwable) {}
                        // ★ 3.20.83：卡片刷新线取到车况 → 显式同步总线直推巴法云
                        //   （250ms 合并 + 1.2s 限流；map 为非空壳真数据，stale 过滤在 push 内还有一道）
                        try { com.qinl.car.pub.cloud.BemfaState.notifyBriefChanged(ctx, map) } catch (_: Throwable) {}
                        clearErr(ctx)
                        try { AppLog.add("桌面小组件：刷新成功（电量 ${brief.optDouble("battery", -1.0).toInt()}% / 里程 ${brief.optDouble("mileage", -1.0).toInt()}km）") } catch (_: Throwable) {}
                    } else {
                        setErr(ctx, "云端暂无车况数据，稍后再试")
                    }
                } catch (e: Throwable) {
                    /* 3.23.87：卡片上原来拼「异常类名：message」，一行塞不下必被截，
                       而且 java.lang.NullPointerException 这种对车主毫无意义。
                       卡片给短句，类名 + 原始 message 原样进 AppLog 备查。 */
                    val msg = when (e) {
                        is BydLocal.NotConfigured -> e.message ?: "账号未配置"
                        is BydException -> "云端拒绝（code=${e.code}）"
                        else -> "刷新失败：${e.message ?: "未知错误"}"
                    }
                    setErr(ctx, msg, logDetail = "${e.javaClass.simpleName}：${e.message ?: "无说明"}")
                } finally {
                    refreshing.set(false)
                    refreshingAt = 0L
                    // 等转圈循环收尾（最多再落 1 帧，80ms ≪ 200ms）再全量重渲染，
                    // 否则那帧旋转位图会压过复位后的静态图标。
                    try { delay(200) } catch (_: Throwable) {}
                    updateAll(ctx)
                }
            }
        }

        /**
         * 同步等一轮刷新**跑完**（含"先等上一轮结束"）——
         * 保证「点一次控车按钮 → 刷 2 次」真的落到 2 次：若上一轮还在跑，
         * 直接调 [refreshBrief] 会被防重入吃掉，那就只刷了 1 次。
         */
        private suspend fun refreshBriefAwait(ctx: Context) {
            var waited = 0L
            while (refreshing.get() && waited < 90_000L) { delay(500); waited += 500 }
            refreshBrief(ctx)
            waited = 0L
            while (refreshing.get() && waited < 90_000L) { delay(500); waited += 500 }
        }

        // ── 控车（门控 → 蓝牙/云端 → 反馈 → 刷车况）──────────────────────

        /**
         * ★★★ 3.20.66（用户 2026-10-30）：「媒体卡片或者桌面卡片。点击按钮 **控制日志必须同步显示**。
         *   然后反映个别按钮点击执行后控制日志没有显示。」
         *
         * 本类（桌面卡片）原来只调 `ActionFeedback.report`（发通知 + 播音效），**一行台账都不落**；
         * 而卡片上「闪灯 / 车窗 / 寻车 / 启动 / 熄火 / 空调」这 7 条**不走** [CarActionRunner]
         * （见 [BLE_ROUTE] 注释），于是点完控制日志里一片空白。
         *
         * 这个 helper 是卡片所有按钮的唯一落笔口：成功 / 失败 / 未确认 / 未执行（被门控挡）四态都记，
         * 口径与自动控车、首页手动完全一致（`via="未执行"` + `skipped=true` = 灰色「未执行」）。
         */
        private fun logCmd(
            app: Context,
            action: String,
            detail: String,
            t0: Long,
            ok: Boolean = false,
            skipped: Boolean = false,
            uncertain: Boolean = false,
        ) {
            try {
                com.qinl.car.pub.CmdLogStore.add(app, com.qinl.car.pub.CmdLogStore.Item(
                    ts = System.currentTimeMillis(),
                    action = action,
                    cn = ActionFeedback.cn(action),
                    via = if (skipped) "未执行" else "云端",
                    ok = ok,
                    detail = detail,
                    costMs = System.currentTimeMillis() - t0,
                    trigger = TRIGGER,
                    rssi = 0,
                    phone = com.qinl.car.pub.CmdLogStore.phoneState(app),
                    uncertain = uncertain,
                    skipped = skipped,
                ))
            } catch (_: Throwable) {}
        }

        /**
         * ★★★ 3.21.45（用户 2026-11-06）：「桌面卡片 能不能也设置一个防误触功能…
         *   这个不能和APP首页的那个防误触按钮通用 要分开」+「第四颗按钮不是可以自定义吗？所以也得加」。
         *
         * 卡片按钮点击的**唯一入口** —— 防误触门设在这里、不在 [doCommand] 里：
         * [doCommand] 还会被别的路径调用（媒体卡片/自动流程共用执行器），拦在那儿会误伤。
         *
         * 判定：开着二次确认且能定位到槽位时，
         *   · 这一颗还没进待确认 ⇒ 只标记 + 重绘（强调色底 +「再点一次」），**一个命令都不发**；
         *   · 3 秒内又点同一颗 ⇒ 清标记，放行 → [doCommand]。
         * 换颗点 / 超时 / 进程被杀 ⇒ 标记自然失效，同样不发任何命令（宁可少动，不可误动）。
         *
         * slot < 0 = 升级前留下的旧 PendingIntent（没带槽位）⇒ 判不了"同一颗"，直接放行。
         */
        private fun handleCmdClick(ctx: Context, action: String, slot: Int) {
            if (action.isEmpty()) return
            val app = ctx.applicationContext ?: ctx
            val confirmOn = try { WidgetCfg.confirmCmd(app) } catch (_: Throwable) { false }
            if (confirmOn && slot >= 0) {
                val hit = pendingSlotOf(action) == slot
                clearPending()                    // 无论命中与否都先清：命中=执行，未命中=换颗重新等
                if (!hit) {
                    pendCmd = action
                    pendSlot = slot
                    pendAt = System.currentTimeMillis()
                    updateAll(app)
                    // 到点自动退回常态。⚠ 真判定靠 [pendingSlotOf] 的时间戳，这里只是"到点补一帧"，
                    //   Handler 丢了（进程被杀）也不会让按钮永久卡在待确认态。
                    pendHandler.postDelayed({
                        if (pendCmd == action && pendSlot == slot) {
                            clearPending()
                            updateAll(app)
                        }
                    }, WidgetCfg.CONFIRM_WINDOW_MS + 60)
                    return
                }
            }
            doCommand(ctx, action)
        }

        private fun doCommand(ctx: Context, action: String) {
            // ★ 3.20.31：本机开关（走近解锁 / 临时下车）—— 不是控车命令，单独一条路
            if (action in TOGGLE_ROUTE) { doToggle(ctx, action); return }
            if (action !in CMD_WHITELIST) return
            val app = ctx.applicationContext
            busyCmd = action
            busyCmdAt = System.currentTimeMillis()
            updateAll(app)
            scope.launch {
                val t0 = System.currentTimeMillis()
                try {
                    if (action in BLE_ROUTE) {
                        // 解锁 / 锁车 / 开后备箱：交给与锁屏卡**完全同源**的执行器
                        // （车况门控 → 蓝牙直控（带链路门控）→ 云端兜底，台账 + 通知/音效一并落地）。
                        try { CarActionRunner.run(app, action, TRIGGER) } catch (_: Throwable) {}
                        delay(BLE_SETTLE_MS)
                    } else {
                        // 其余 7 条**不能**走执行器（它的蓝牙段会把非三白名单动作发成「开后备箱」，
                        // 见 BLE_ROUTE 注释）—— 这里走与参考实现同款的云端队列，门控照旧。
                        val g = try { CarStateGate.gate(action) } catch (_: Throwable) { null }
                        when (g) {
                            is CarStateGate.Decision.Block -> {
                                ActionFeedback.blocked(app, action, "本机", g.why)
                                // ★★★ 3.20.66（用户 2026-10-30）：「**个别按钮点击执行后控制日志没有显示**」。
                                //   真因就在这里 —— 本类原来只调 ActionFeedback.report（只发通知/音效），
                                //   **一行台账都不落**。桌面卡上「闪灯/车窗/寻车/启动/熄火/空调」这 7 条
                                //   全走这个分支 ⇒ 点完控制日志里一片空白，用户只能得出"没执行"的结论。
                                //   被门控挡下记 skipped=true（灰色「未执行」），与自动控车同一口径。
                                logCmd(app, action, skipped = true, detail = g.why, t0 = t0)
                                return@launch
                            }
                            is CarStateGate.Decision.Done -> {
                                // 车况已经是目标状态（如已经锁着再点锁车）—— 也记一条，别静默。
                                logCmd(app, action, skipped = true,
                                    detail = g.why.ifBlank { "车况已经是目标状态，本次无需执行" }, t0 = t0)
                                return@launch
                            }
                            else -> {}
                        }
                        CloudCmdQueue.submit(action, emptyMap(), object : CloudCmdQueue.Callback {
                            override fun onQueued(id: Int, ahead: Int) {}
                            override fun onRunning(id: Int) {}
                            override fun onDone(
                                id: Int, ok: Boolean, note: String, detail: String,
                                cancelled: Boolean, costMs: Long,
                            ) {
                                val text = when {
                                    cancelled -> CloudCmdQueue.CANCEL_TEXT
                                    detail.isNotBlank() -> detail
                                    note.isNotBlank() -> "$note（${costMs}ms）"
                                    ok -> "已下发云端（${costMs}ms）"
                                    else -> "未执行"
                                }
                                ActionFeedback.report(app, action, ok && !cancelled, "云端", text)
                                // ★ 3.20.66：同上 —— 补台账。cancelled 记 skipped（用户主动取消，不是失败）。
                                logCmd(
                                    app, action,
                                    ok = ok && !cancelled,
                                    skipped = cancelled,
                                    uncertain = !ok && !cancelled && detail.isBlank(),
                                    detail = text, t0 = t0,
                                )
                            }
                        }, guarded = false)   // 小组件 = 用户主动点击 ⇒ 不受「靠近自动」那套风控保护
                        delay(CLOUD_SETTLE_MS)
                    }
                } finally {
                    if (busyCmd == action) busyCmd = null
                    updateAll(app)
                    // ★★★ 2026-10-17（用户）：「用户每操作完一次卡片上面的按钮，3 秒后自动刷新一次，
                    //   一共刷新 2 次。避免云端执行延迟」——
                    //   车端状态要几秒才推上云，只刷一次经常还是旧值；两轮之间再隔 3 秒兜第二次。
                    //   用 [refreshBriefAwait] 顺序等待（不是并发连发），确保真刷到 2 次。
                    repeat(REFRESH_AFTER_CMD_ROUNDS) {
                        try { delay(REFRESH_AFTER_CMD_MS) } catch (_: Throwable) {}
                        refreshBriefAwait(app)
                    }
                }
            }
        }

        /**
         * ★ 3.20.31（用户：「把靠近解锁开关 和 临时下车加入桌面卡片自定义功能选项里面」）：
         * 卡片上的**本机开关**点击。
         *
         * 为什么这么短：`CarActionRunner.run` 对 ACTION_NEAR / ACTION_TEMP_PARK 是**同步**处理的
         * （翻 BleRuntime 开关 → 写 App 日志 → 记台账 → 弹反馈 → return，不进协程、不碰蓝牙/云端），
         * 返回时状态已经落盘。所以这里只管调一次 + 立刻重渲染，图标淡/亮态当场就变。
         *
         * 不等 [BLE_SETTLE_MS] 也不刷车况：开关不改变车况，刷一次纯属白发一条云端请求。
         */
        private fun doToggle(ctx: Context, action: String) {
            val app = ctx.applicationContext
            // ★ 3.23.72：新补的 7 个开关不走执行器 —— 先由 [localToggle] 认领，
            //   认领了就不再把 action 交给 CarActionRunner（那边没有它们的分支）。
            if (localToggle(ctx, action)) { updateAll(app); return }
            try { CarActionRunner.run(app, action, TRIGGER) } catch (_: Throwable) {}
            updateAll(app)
        }

        /**
         * ★★★ 3.23.72：新补进卡片的 7 个**本机开关**的写入口。
         *
         * 与 [CarActionRunner] 的分工：
         *   · 走近解锁 / 拉门自动上电 / 后台采集 —— 执行器里有现成分支，走 [doToggle] 的老路；
         *   · 磁力解锁 / 磁力上锁 / 充电暂停 / 两颗蓝牙抑制 / 两颗磁力抑制 ——
         *     这些值分别落在 MediaBtProbe 与 BleRuntime 的 prefs 里，执行器不认，
         *     直接调各自的 setter 最省事，也不用进云端队列。
         *
         * 返回 true = 已认领（调用方只管重渲染，不再走执行器）。
         * ⚠ 每一条都必须成对：读当前值 → 取反 → 写回。写成 `set(true)` 会变成
         *   "点一下就永远开"，第二次点没反应 —— 这正是当初走近解锁踩过的坑。
         */
        private fun localToggle(ctx: Context, action: String): Boolean = try {
            when (action) {
                ACT_MAG_U -> {
                    com.qinl.car.pub.MediaBtProbe.setMagTriggerUnlock(
                        !com.qinl.car.pub.MediaBtProbe.magTriggerUnlock(),
                    )
                    try { com.qinl.car.pub.InCarProbe.refreshPulseConfig() } catch (_: Throwable) {}
                    true
                }
                ACT_MAG_L -> {
                    com.qinl.car.pub.MediaBtProbe.setMagTriggerLock(
                        !com.qinl.car.pub.MediaBtProbe.magTriggerLock(),
                    )
                    try { com.qinl.car.pub.InCarProbe.refreshPulseConfig() } catch (_: Throwable) {}
                    true
                }
                ACT_CHARGE_PAUSE -> {
                    val on = !BleRuntime.chargePauseOn(ctx)
                    BleRuntime.setChargePauseOn(ctx, on)
                    AppLog.add("充电暂停（卡片）→ " + if (on) "开" else "关")
                    true
                }
                ACT_SUP_U -> {
                    // 抑制「解锁」没有独立 setter（WebBridge 里也是直接写 prefs），照抄那两行
                    val on = !com.qinl.car.pub.MediaBtProbe.suppressUnlock()
                    com.qinl.car.pub.CredentialManager.putInt(
                        com.qinl.car.pub.CredentialManager.CAR_BT_SUPPRESS, if (on) 1 else 0,
                    )
                    com.qinl.car.pub.MediaBtProbe.onSuppressSelectionChanged()
                    AppLog.add("媒体抑制·解锁（卡片）→ " + if (on) "选中" else "取消")
                    true
                }
                ACT_SUP_L -> {
                    val on = !com.qinl.car.pub.MediaBtProbe.suppressLock()
                    com.qinl.car.pub.MediaBtProbe.setSuppressLock(on)
                    true
                }
                ACT_SUPMAG_U -> {
                    val on = !com.qinl.car.pub.MediaBtProbe.magSuppressUnlock()
                    com.qinl.car.pub.MediaBtProbe.setMagSuppressUnlock(on)
                    true
                }
                ACT_SUPMAG_L -> {
                    val on = !com.qinl.car.pub.MediaBtProbe.magSuppressLock()
                    com.qinl.car.pub.MediaBtProbe.setMagSuppressLock(on)
                    true
                }
                else -> false
            }
        } catch (_: Throwable) { true }

        // ── 工具（与 WebBridge 同名同逻辑的副本，两处须同步改）───────────

        /** Mirror of WebBridge.putAny */
        private fun putAny(o: JSONObject, k: String, v: Any?) {
            when (v) {
                null -> o.put(k, JSONObject.NULL)
                is Number, is Boolean, is String -> o.put(k, v)
                is Map<*, *> -> {
                    val c = JSONObject()
                    for ((kk, vv) in v) if (kk is String) putAny(c, kk, vv)
                    o.put(k, c)
                }
                is Iterable<*> -> {
                    val a = org.json.JSONArray()
                    for (x in v) a.put(x)
                    o.put(k, a)
                }
                else -> o.put(k, v.toString())
            }
        }

        /** Mirror of WebBridge.isEmptyShell：全 0 空壳（云端没上报）不算数据 */
        private fun isEmptyShell(b: JSONObject): Boolean {
            val mileage = b.optDouble("mileage", 0.0)
            val battery = b.optDouble("battery", 0.0)
            val online = b.optBoolean("online", false)
            return mileage <= 0.0 && battery <= 0.0 && !online
        }
    }

    // ── AppWidgetProvider 生命周期 ───────────────────────────────────────

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            try { render(context, appWidgetManager, id) } catch (_: Throwable) {}
        }
    }

    /**
     * ★★★ 3.23.87：**缩放后必须按新尺寸重绘**。
     *
     * 以前没实现这个回调（AppWidgetProvider 默认空实现）—— 用户拖缩放手柄改变卡片尺寸时，
     * 只有 RemoteViews 自身的 match_parent / weight 会自动撑开，而 [widgetSize] 读到的新宽高
     * **没人用**：背景图的圆角是按尺寸换算的（见 [widgetSize] 注释），尺寸一变圆角就对不上，
     * 预裁的弧被 centerCrop 放大，四角露方角黑边。而且拖完要等 30 分钟的 updatePeriodMillis
     * 或下一次控车刷新才恢复，用户心里就是「卡片被我拖坏了」。
     */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        try { render(context, appWidgetManager, appWidgetId) } catch (_: Throwable) {}
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        try {
            when (intent.action) {
                ACTION_REFRESH -> refreshBrief(context)
                ACTION_TOGGLE_TITLE -> {
                    val p = context.getSharedPreferences("qinl_runtime", Context.MODE_PRIVATE)
                    p.edit().putBoolean("widget_title_plate",
                        !p.getBoolean("widget_title_plate", false)).apply()
                    updateAll(context)
                }
                ACTION_CMD -> intent.getStringExtra(EXTRA_CMD)?.let {
                    handleCmdClick(context, it, intent.getIntExtra(EXTRA_SLOT, -1))
                }
            }
        } catch (_: Throwable) {}
    }
}
