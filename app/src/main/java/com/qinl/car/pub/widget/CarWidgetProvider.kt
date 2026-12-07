package com.qinl.car.pub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
    /** ★ 3.24.01：智能启动两态用（false = 已熄火，true = 已上电） */
    @Volatile var engineOn: Boolean? = null
    /** ★ 3.24.13：智能后备箱两态用（false = 关着，true = 开着） */
    @Volatile var trunkOpen: Boolean? = null
    /** ★ 3.24.13：智能车窗两态用 —— 车机真的上报了车窗状态时，有没有窗开着 */
    @Volatile var winOpen: Boolean? = null
    @Volatile var toggleOn: Boolean? = null
}

open class CarWidgetProvider : AppWidgetProvider() {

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

        /** ★★★ 3.26.85（用户 2026-11-27「桌面组件也是同样的问题」）：
            「按下反馈」的最小可见时长 —— 只保证按钮亮一下（让人看到点到了），之后立刻恢复。
            原来这里是 BLE_SETTLE_MS=6s / CLOUD_SETTLE_MS=4s 的**固定空等**：
            `CarActionRunner.run` 内部是 `scope.launch{...}` 发完立刻返回、`CloudCmdQueue.submit`
            也是入队即返回，指令 100~300ms 就交出去了，按钮却还要转 6 秒 / 4 秒，
            看起来就是「按下去卡十几秒」。 */
        private const val PRESS_FLASH_MS = 450L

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
        private const val ACT_CHARGE_PAUSE = "charge_pause_toggle"

        /**
         * ★★★ 3.24.02：临时下车（卡片开关）。
         *
         * 与老的 [CarActionRunner.ACTION_TEMP_PARK]（`temp_park_toggle`）**不是一个动作** ——
         * 那个是 3.23.10 移除「磁力上锁」留下的空壳，点下去只回一句「已移除」。
         * 这里用新名字，老卡片配置与新卡片各走各的，互不干扰。
         */
        private const val ACT_TEMP_AWAY = "temp_away_toggle"

        /** ★ 3.24.30：原硬编码「卡片点击 = 10 分钟」已删 —— 改读设置页「临时下车·时长」
         *  （[com.qinl.car.pub.InCarProbe.tempMinutes]，磁力触发同一个值），两入口一个来源。 */

        private val TOGGLE_ROUTE = setOf(
            CarActionRunner.ACTION_NEAR,      // near_unlock_toggle
            CarActionRunner.ACTION_FAR,       // far_lock_toggle（★ 3.24.80：卡片「离开自动锁车」）
            CarActionRunner.ACTION_TEMP_PARK, // temp_park_toggle
            CarActionRunner.ACTION_DOOR_START, // door_start_toggle（拉门自动上电）
            CarActionRunner.ACTION_BG_TOGGLE,  // bg_toggle（后台采集 开/关）

            /* ★★★ 3.23.72：新补进卡片的 7 个本机开关。
               它们和上面四个是同一性质 —— 点一下只翻一个 prefs 值，
               不发控车命令、不进云端队列、不改车况，所以不需要门控也不需要刷新。
               ⚠ 这七个**不走 CarActionRunner**（执行器里没有它们的分支，
                 硬塞进去会被当成未知动作），由 [localToggle] 直接落到各自模块。 */
            ACT_CHARGE_PAUSE,
            // ★ 3.24.02：临时下车（10 分钟窗口，纯本机状态，同样不发控车命令）
            ACT_TEMP_AWAY,
            /* ★ 3.26.117 合并：磁力锁四颗开关（纯 prefs 翻转，走 MagGesture）。
               cmd 与 WidgetCfg.CATALOG 的 mag_* 按钮一致。 */
            "mag_lock_toggle", "mag_unlock_toggle",
            "supmag_lock_toggle", "supmag_unlock_toggle",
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
            // ★ 3.26.141+：智能一键锁车的锁车侧 —— 完整联动锁车链（在 doCommand 里单独拦截执行）。
            "lock_chain",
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
                    // ★ 3.24.35：尾随合并渲染也算"真渲染"，节拍同样重新计时
                    resetScreenTick()
                }, wait)
                return
            }
            lastUpdateAllAt.set(now)
            updateAllNow(app)
            // ★ 3.24.35：这次渲染是真的（车况到了 / 用户点了）—— 亮屏节拍从现在重新数 5 秒，
            //   别让节拍紧跟在车况渲染后面又跑一遍。
            resetScreenTick()
        }

        private fun updateAllNow(ctx: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(ctx) ?: return
                val ids = allIds(ctx, mgr)
                if (ids.isEmpty()) return
                for (id in ids) render(ctx, mgr, id)
            } catch (_: Throwable) {}
        }

        // ── ★★★ 3.24.35：亮屏 5 秒节拍（用户「手机亮屏 5 秒一次刷新；
        //     车况刷新桌面卡片刷新的时候，自动清除时间重新计时」）────────────
        //
        //   电量预算（≤2mAh/天 的账）：
        //     · 节拍只在**亮屏期**跑（灭屏一条都不跑）—— 大头被掐死；
        //     · 每跳 = 读 last_brief 字符串拼指纹 → **没变化就 return**（零渲染、零 Binder）；
        //       指纹 = brief 原文 + 「更新时间 HH:mm」（时间变了也要把卡片上的钟走起来）；
        //     · 变了才走 updateAll（自带 800ms 合并窗）。亮屏 8 小时、车况 30s 一刷的
        //       假设下 ≈ 5760 次指纹比对（微秒级）+ ≤960 次真实渲染，实测毫瓦级。
        //
        //   「车况刷新时重新计时」：[updateAll] 的两条触发路（saveBrief / prefs 监听器）
        //   都会走到 [resetScreenTick] —— 把已排的那一跳撤掉，从现在重新数 5 秒，
        //   避免「车况刚渲染完、节拍又立刻渲染一遍」的重复。

        private const val SCREEN_TICK_MS = 5_000L

        /** 亮屏节拍开关（灭屏=false，节拍循环自灭） */
        @Volatile private var screenTickOn = false

        /** ApplicationContext（SCREEN_ON 广播进来时缓存，节拍循环用） */
        @Volatile private var screenTickCtx: Context? = null

        /** 上一跳的指纹（brief 原文+分钟）；null = 下一跳必渲染 */
        @Volatile private var screenTickKey: String? = null

        private val screenHandler = android.os.Handler(android.os.Looper.getMainLooper())
        private val screenTickRunnable = Runnable { screenTick() }

        // ── ★★★ 3.24.41（用户「桌面卡片亮屏的时候自动刷新」）──────────────
        //
        //   3.24.35 的亮屏节拍只做「读缓存 → 指纹比对 → 重渲染」，**从不联网**：
        //   息屏期间云端推不动，亮屏第一眼看到的还是几小时前那份数据。
        //   现在补上真正的数据刷新：
        //     · 亮屏时若缓存已超过 [SCREEN_STALE_MS] → 主动 refreshBrief 拉一次；
        //     · 两次自动拉取之间至少隔 [SCREEN_REFRESH_GAP_MS]（失败也计，防脱网时反复重试）；
        //     · 没授权 / 桌面没放卡片 → 静默跳过（不许亮屏一次弹一次红字）；
        //     · 主动刷新仍走 refreshBrief：互斥、转圈、超时自愈全套复用，不另开一条链路。

        /** 缓存超过这个年龄，亮屏才值得联网 */
        private const val SCREEN_STALE_MS = 60_000L

        /** 两次「亮屏自动拉取」的最小间隔（成功/失败都算） */
        private const val SCREEN_REFRESH_GAP_MS = 60_000L

        /** 上次亮屏自动拉取的时刻 */
        @Volatile private var screenRefreshAt: Long = 0L

        private fun screenOn(app: Context) {
            val ctx = app.applicationContext ?: app
            /* ★★★ 3.24.47（用户 2026-11-19）：「桌面卡片亮屏定时刷新，做成一个可选项，默认关闭」。
               关着就**什么都不排** —— 不挂 5 秒节拍、不联网拉车况。
               ⚠ 关掉不等于卡片不刷新：车况真推过来（saveBrief / 手动点刷新 / 控车返回）
                 照样更新，只是不再按节拍重渲染、不再自己联网。 */
            if (!WidgetCfg.screenRefresh(ctx)) {
                screenTickOn = false
                screenHandler.removeCallbacks(screenTickRunnable)
                return
            }
            screenTickCtx = ctx
            screenTickKey = null                 // 刚亮屏：立刻渲染一帧，不等 5s
            if (!screenTickOn) {
                screenTickOn = true
                scheduleScreenTick(0L)
            }
            autoRefreshOnScreen(ctx)
        }

        /**
         * ★ 3.24.47：设置页改完「亮屏自动刷新」后调用，让新值**当场**生效。
         * 关 ⇒ 立刻掐掉已排的节拍（否则最多还会再跳一次）；开 ⇒ 若此刻正亮屏，马上补一帧。
         */
        fun applyScreenRefresh(ctx: Context) {
            val app = ctx.applicationContext ?: ctx
            if (!WidgetCfg.screenRefresh(app)) {
                screenTickOn = false
                screenHandler.removeCallbacks(screenTickRunnable)
                try { AppLog.add("桌面小组件：亮屏自动刷新已关闭 → 5s 节拍与亮屏联网全部停止") } catch (_: Throwable) {}
                return
            }
            try {
                val pm = app.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                if (pm?.isInteractive == true) screenOn(app)
                try { AppLog.add("桌面小组件：亮屏自动刷新已开启") } catch (_: Throwable) {}
            } catch (_: Throwable) {}
        }

        /** 亮屏拉一次真车况（缓存足够新 / 没授权 / 没卡片时静默跳过） */
        private fun autoRefreshOnScreen(app: Context) {
            val now = System.currentTimeMillis()
            if (now - screenRefreshAt < SCREEN_REFRESH_GAP_MS) return
            // 桌面没放卡片就不花这份流量和电
            val placed = try {
                val mgr = AppWidgetManager.getInstance(app) ?: return
                allIds(app, mgr).isNotEmpty()
            } catch (_: Throwable) { false }
            if (!placed) return
            // 缓存还新鲜：一次网络往返都不做
            val lastAt = try { prefs(app).getLong("last_brief_at", 0L) } catch (_: Throwable) { 0L }
            if (lastAt > 0L && now - lastAt < SCREEN_STALE_MS) return
            // 未授权静默退出 —— 交给用户点刷新/进 App，别在桌面上刷红字
            val authed = try {
                BydLocal.isConfigured() || WatchCloud.hasSession()
            } catch (_: Throwable) { false }
            if (!authed) return
            screenRefreshAt = now
            try {
                AppLog.add("桌面小组件：亮屏自动刷新（缓存 " +
                    (if (lastAt > 0L) "${(now - lastAt) / 1000}s 前" else "无") + "）")
            } catch (_: Throwable) {}
            refreshBrief(app)
        }

        private fun screenOff() {
            screenTickOn = false
            screenHandler.removeCallbacks(screenTickRunnable)
        }

        // ── ★★★ 3.24.41：屏幕广播**动态注册** ────────────────────────────
        //
        //   3.24.35 把 SCREEN_ON/OFF 写在 AndroidManifest 的 receiver intent-filter 里 ——
        //   这条在 Android 8.0+ **永远收不到**：SCREEN_ON/OFF 属于隐式广播，
        //   不在系统「隐式广播例外清单」内，清单注册一律被丢弃（targetSdk≥26）。
        //   所以亮屏节拍从来没启动过，用户看到的就是「亮屏不刷新」。
        //
        //   现在由进程内动态注册（RECEIVER_NOT_EXPORTED，只收系统投递）兜住；
        //   清单那两条留着不碍事（旧系统 / 个别 OEM 仍可能投递，重复回调已被幂等吸收）。
        //   进程生命周期：App 有常驻前台服务，[ensureScreenReceiver] 在服务 onCreate 与
        //   卡片任意一次广播里都会补挂，进程重建后自动恢复。

        private val screenDynRegistered = AtomicBoolean(false)

        /** 幂等挂载屏幕广播（服务启动 / 卡片任意广播时调用；失败允许下次重试） */
        fun ensureScreenReceiver(ctx: Context) {
            if (!screenDynRegistered.compareAndSet(false, true)) return
            val app = ctx.applicationContext ?: ctx
            try {
                val f = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                val rc = object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: Context?, i: Intent?) {
                        when (i?.action) {
                            Intent.ACTION_SCREEN_ON -> screenOn(app)
                            Intent.ACTION_SCREEN_OFF -> screenOff()
                        }
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(rc, f, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    app.registerReceiver(rc, f)
                }
                // 注册瞬间可能本来就是亮屏（服务/进程刚起来，SCREEN_ON 事件已经过去了）——
                // 补一次，否则要等用户下次灭屏再亮屏才恢复。
                try { AppLog.add("桌面小组件：屏幕监听已挂载（亮屏自动刷新 + 5s 节拍生效）") } catch (_: Throwable) {}
                try {
                    val pm = app.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    if (pm?.isInteractive == true) screenOn(app)
                } catch (_: Throwable) {}
            } catch (t: Throwable) {
                screenDynRegistered.set(false)
                try { AppLog.add("桌面小组件：屏幕广播注册失败（${t.javaClass.simpleName}）→ 亮屏自动刷新失效") } catch (_: Throwable) {}
            }
        }

        /** **先撤后排** —— 任何时刻最多只有一颗定时器（车况渲染/节拍跳互相重置不会叠罗汉） */
        private fun scheduleScreenTick(delay: Long) {
            screenHandler.removeCallbacks(screenTickRunnable)
            screenHandler.postDelayed(screenTickRunnable, delay)
        }

        /** 亮屏节拍的一跳：指纹比对 → 没变化不渲染 */
        private fun screenTick() {
            if (!screenTickOn) return
            val app = screenTickCtx
            if (app == null) { screenTickOn = false; return }
            /* ★ 3.24.47：选项被关掉（或数据被清）就自灭，不再续排下一跳。 */
            if (!WidgetCfg.screenRefresh(app)) { screenTickOn = false; return }
            try {
                val brief = prefs(app).getString("last_brief", "").orEmpty()
                val mm = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date())
                val key = brief.length.toString() + "@" + (brief.hashCode()) + "#" + mm
                if (key != screenTickKey) {
                    screenTickKey = key
                    updateAll(app)               // 里面 800ms 合并窗 + render
                }
            } catch (_: Throwable) {}
            scheduleScreenTick(SCREEN_TICK_MS)
        }

        /** 车况刷新把卡片渲染过之后：**清除时间重新计时**（撤掉已排的跳，从现在数 5s） */
        private fun resetScreenTick() {
            if (!screenTickOn) return
            val app = screenTickCtx
            /* ★ 3.24.47：选项关着就别再续排 —— 否则「关掉之后又来一次车况推送」
               会把节拍偷偷复活。 */
            if (app != null && !WidgetCfg.screenRefresh(app)) {
                screenTickOn = false
                screenHandler.removeCallbacks(screenTickRunnable)
                return
            }
            scheduleScreenTick(SCREEN_TICK_MS)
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
            val v = buildViews(ctx, preview = false, size = widgetSize(ctx, mgr, id),
                kind = kindOf(ctx, mgr, id), wid = id)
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
        fun previewView(ctx: Context, wDip: Int = 320, hDip: Int = 180,
                        kind: Int = KIND_2X): android.view.View? = try {
            val wideCells = isWideCells(kind, wDip, ctx)
            val s = snap(ctx, wDip, hDip, slotCountOf(ctx, kind), wideCells)
            // ★ 3.21.08：简约版用另一份布局（左右两栏没有，中间 4 格横排放大）——
            //   预览必须与桌面同一份 layout，否则"设置里看着是详情版、桌面上是简约版"。
            // ★ 3.23.64：三套版式（详情 / 简约 / 8 键）—— 预览必须与桌面同一份 layout
            // ★ 2026-12-06：宽屏 6 格预览也用同一份 car_widget_wide.xml
            val lay = layoutOf(ctx, kind, wDip)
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
            // 【117 改版】4 枚胶囊槽位（锁/窗/熄火/空调）—— 与原 5 槽位一一去掉 row2/门
            val stRowIdsP = intArrayOf(
                R.id.w_st_row1, R.id.w_st_row3, R.id.w_st_row4, R.id.w_st_row5,
            )
            val stTxtIdsP = intArrayOf(
                R.id.w_st_lock, R.id.w_st_win, R.id.w_st_engine, R.id.w_st_charge,
            )
            val stIcoIdsP = intArrayOf(
                R.id.w_st_ico1, R.id.w_st_ico3, R.id.w_st_ico4, R.id.w_st_ico5,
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
                        // ★★★ 117 对齐：alert 白 / good 绿 #1F9E5A / 中性 labColor（与桌面 buildViews 同口径）
                        setTextColor(
                            when {
                                item.alert -> 0xFFFFFFFF.toInt()
                                item.good -> 0xFF1F9E5A.toInt()
                                else -> s.labColor
                            },
                        )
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
            // ★ 3.26.117 合并：充电胶囊第二行（与桌面 buildViews 同口径）
            try {
                val row6 = root.findViewById<android.view.View>(R.id.w_st_row6)
                val rowB = root.findViewById<android.view.View>(R.id.w_st_row_b)
                if (s.chargeTxt.isNotEmpty()) {
                    row6?.visibility = android.view.View.VISIBLE
                    root.findViewById<android.widget.TextView>(R.id.w_st_chg)?.run {
                        text = s.chargeTxt
                        setTextColor(-0xe061a6)
                    }
                    rowB?.visibility = android.view.View.VISIBLE
                } else {
                    row6?.visibility = android.view.View.GONE
                    rowB?.visibility = android.view.View.GONE
                }
            } catch (_: Throwable) {}
            // ★ 3.26.117 车型图（预览路径）：有图设位图+VISIBLE，无图 GONE（与桌面一致）
            try {
                root.findViewById<android.widget.ImageView>(R.id.w_car_img)?.let { iv ->
                    val bmp = carModelBmp(ctx, 320)
                    if (bmp != null) {
                        iv.setImageBitmap(bmp)
                        iv.setBackgroundResource(R.drawable.car_model_bg)
                        iv.visibility = android.view.View.VISIBLE
                    } else {
                        iv.visibility = android.view.View.GONE
                    }
                }
            } catch (_: Throwable) {}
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
            val tireShortP = is8Of(ctx, kind)
            for (i in tireIdsP.indices) {
                root.findViewById<android.widget.TextView>(tireIdsP[i])?.run {
                    // ★ 3.24.26：8 键版四角胶囊只放数字（见 buildViews 同名注释）
                    val t = s.tire4.getOrElse(i) { "--" }
                    text = if (tireShortP) t.substringAfter(' ', t) else t
                    setTextColor(s.valColor)
                }
            }
            // 数据格动态标签 + 数值（★ 3.16.90 自定义；★ 2026-12-06 宽屏 6 格追加第 5/6）
            val labIds = intArrayOf(
                R.id.w_lab_battery, R.id.w_lab_range, R.id.w_lab_mileage, R.id.w_lab_energy,
                R.id.w_lab_5, R.id.w_lab_6,
            )
            val valIds = intArrayOf(
                R.id.w_battery, R.id.w_range, R.id.w_mileage, R.id.w_energy,
                R.id.w_val_5, R.id.w_val_6,
            )
            for (i in s.vals.indices) {
                root.findViewById<android.widget.TextView>(labIds[i])?.run {
                    text = s.labs[i]; setTextColor(s.labColor)
                }
                root.findViewById<android.widget.TextView>(valIds[i])?.run {
                    text = s.vals[i]; setTextColor(s.valColor)
                }
            }
            /* ★ 3.24.22：翼框水波 —— 预览和桌面用**同一份** [Snap.waveL]/[Snap.waveR] 与
               同一个 [waveBmp]，所以设置页里看到的水位就是桌面上的水位。 */
            root.findViewById<android.widget.ImageView>(R.id.w_wave_left)?.run {
                val bmp = waveBmp(true, s.waveL)
                if (bmp != null) {
                    setImageBitmap(bmp); visibility = android.view.View.VISIBLE
                } else visibility = android.view.View.INVISIBLE
            }
            root.findViewById<android.widget.ImageView>(R.id.w_wave_right)?.run {
                val bmp = waveBmp(false, s.waveR)
                if (bmp != null) {
                    setImageBitmap(bmp); visibility = android.view.View.VISIBLE
                } else visibility = android.view.View.INVISIBLE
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
            val bgIds = btnBgIds(is8Of(ctx, kind))
            val icoIds = btnIcoIds(is8Of(ctx, kind))
            /* ★ 3.23.72：预览也要打按钮文字 —— 设置页看到的必须和桌面一致，
               否则"设置里明明写着解锁、桌面上却是个锁图标"这类口径漂移会再来一次。 */
            val btnLabIdsP = btnLabIds(is8Of(ctx, kind))
            val askIds = btnAskIds(is8Of(ctx, kind))
            val slotIdsP = try { WidgetCfg.slotIds(ctx, slotCountOf(ctx, kind)) }
                           catch (_: Throwable) { emptyList() }
            for (i in 0 until slotCountOf(ctx, kind)) {
                if (i >= bgIds.size || i >= icoIds.size) break
                val askP = s.ask.getOrElse(i) { false }
                if (i < btnLabIdsP.size) {
                    root.findViewById<android.widget.TextView>(btnLabIdsP[i])?.run {
                        /* ★ 3.24.13：与桌面同一套取名口径 —— 图标翻两态，文字跟着翻。
                           ★ 3.24.22：直接取 [Snap.lab]（snap 里与图标同源算好），
                              保证「设置页预览」和「桌面」永远同一个字，不会一边翻一边不翻。 */
                        val sid = slotIdsP.getOrElse(i) { "" }
                        val act = s.cmd.getOrElse(i) { "" }
                        val fallback = when {
                            sid == "temp_park" && com.qinl.car.pub.InCarProbe.tempAwayActive() -> "关闭"
                            act.isEmpty() -> WidgetCfg.labelOf(sid)
                            else -> WidgetCfg.actLabelOf(act)
                        }
                        text = s.lab.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: fallback
                        /* ★★★ 117 对齐（2026-12-06）：有背景图白字 / ask 红 #D03030 /
                           常态深蓝灰 #33415C（照 117 smali line 3010-3033，与桌面同一套）。 */
                        setTextColor(
                            when {
                                s.bgBmp != null -> 0xFFFFFFFF.toInt()
                                askP -> 0xFFD03030.toInt()
                                else -> 0xFF33415C.toInt()
                            },
                        )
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
            /**
             * ★★★ 3.24.22：每颗按钮要显示的**文字**（与 [ico] 同源、同一次计算）。
             *
             * 之前文字是在渲染时（buildViews / 预览）各自拿 `cmd` 再算一遍，
             * 那条路只能看到"要执行什么"，看不到"这个开关现在是开还是关"——
             * 于是 TOGGLE 类永远写功能名（「后台采集」），图标翻了两态、字不翻。
             * 现在在 [snap] 里算好（那里同时有 swOn），两个渲染入口共用同一份，口径不会分叉。
             */
            val lab: Array<String> = emptyArray(),
            /**
             * ★★★ 3.24.22（用户 2026-11-17「左侧翼…做电量的水波纹显示，
             * 右边…做…车内温度水波纹填充显示」）：
             * 左右翼框的水位百分比 0~100；**-1 = 这一侧不画**（没取到数）。
             *
             * 只有 8 键版布局有翼框，其他版式取到了也不会用。
             * 口径：左翼 = `battery`；右翼 = `in_car_temp` 按 -10~50℃ 映射 0~100%。
             * 温度那侧必须过 sane 判断（`-999` 是车机"没读到"的哨兵值，
             * 直接算会得到 0% —— 画出来就是"车里 -10 度"，纯属编数据）。
             */
            val waveL: Int = -1,
            val waveR: Int = -1,
            /**
             * ★ 3.26.117 合并：充电胶囊第二行文字（w_st_row6 / w_st_chg / w_st_row_b）。
             * 照 117 原版：仅 charging 态有值（「充电中」或「充满 X分」），否则空 ⇒ 整行隐藏。
             * 油车/未充电时不显示，不影响目标图那 4 枚胶囊。放末尾避免顶掉位置参数。
             */
            val chargeTxt: String = "",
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

        private fun snap(ctx: Context, wDip: Int = 320, hDip: Int = 180,
                         slotN: Int = WidgetCfg.slotCount(ctx),
                         wideCells: Boolean = false): Snap {
            val json = try { prefs(ctx).getString("last_brief", "") ?: "" } catch (_: Throwable) { "" }
            val b = try { if (json.isBlank()) null else JSONObject(json) } catch (_: Throwable) { null }
            // ★ 3.24.64：盘上可能存着被裸 put 压成字符串的数组（tires/doors/windows）——
            //   就地还原，否则胎压恒为 "--"（见 BleBriefSink 的 3.24.64 注释）。
            if (b != null) try { com.qinl.car.pub.BleBriefSink.heal(b) } catch (_: Throwable) {}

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
            // ★ 车名口径与 App 顶栏同源：brief.model 已按「autoAlias(官方App改的小灰灰)
            //   > carSeries(宋L DM-i) > 净化modelName」取好，桌面优先用它，确保改名确定性生效；
            //   钥匙App手填的 override 降为兜底——仅当云端brief没有车名时才用，
            //   否则旧的手填值会盖住官方App刚改的别名（用户本次明确要求桌面同样按此逻辑取名）。
            val cloudModel = b?.optString("model", "").orEmpty().trim()
            val rawModel = cloudModel.ifEmpty { modelOverride }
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
            /* ★★★ 3.24.22（用户 2026-11-17）：「**桌面卡片更换背景后 字显示不出来** 修复一下」。
               现场（PLATE_0001，雪地+猫的照片底）：整图平均亮度落在 0.55 以下 ⇒ 走"深色"分支，
               文字用 #8DA0B8（淡蓝灰）——压在照片的浅灰雪地 / 猫毛上几乎看不见；
               按钮文字还是霓虹青绿 #5FE8D2，同样糊在亮处。**平均亮度对"一半亮一半暗"的照片
               天然失准**，靠它二选一永远有一块读不出来。
               ⇒ 有自定义图时不再赌明暗，改用**照片底的标准做法**：字全走白系 + 图片压到 92%
                 不透明（透出一点深色玻璃底，白字就有底了）。纯色模式一个字都不动。 */
            val hasImg = try { WidgetCfg.hasCustomBg(ctx) } catch (_: Throwable) { false }
            val bgLum = bgLuminance(ctx)
            // 117 snap 逐指令：无自定义背景 → dark=false；有背景 → dark=(bgLum<0.55)。
            // 117 全文不调用 WidgetCfg.isDark，不跟系统深色模式。
            val dark = if (bgLum != null) bgLum < 0.55f else false
            val valColor = when {
                hasImg -> 0xFFFFFFFF.toInt()
                dark -> 0xFFF2F6FB.toInt()
                else -> 0xFF1B2A41.toInt()
            }
            val labelColor = when {
                hasImg -> 0xFFDCE6F2.toInt()
                dark -> 0xFF8DA0B8.toInt()
                else -> 0xFF55677E.toInt()
            }
            val timeTxt: String
            val timeColor: Int
            when {
                err.isNotEmpty() && errAt >= at -> { timeTxt = "⚠ $err"; timeColor = errColor }
                at <= 0L -> { timeTxt = "点刷新获取车况"; timeColor = labelColor }
                else -> { timeTxt = "更新时间：$atTxt"; timeColor = labelColor }
            }

            // ② 车况数据格 —— ★ 3.16.90：每格显示什么由卡片设置「车况数据N」决定（WidgetCfg.dataIds）
            //    ★ 2026-12-06 宽屏 6 格：wideCells 时取 6 格（dataIdsWide），否则原样 4 格。
            val cellN = if (wideCells) WidgetCfg.DATA_N_WIDE else WidgetCfg.DATA_N
            val dataIds = try {
                if (wideCells) WidgetCfg.dataIdsWide(ctx) else WidgetCfg.dataIds(ctx)
            } catch (_: Throwable) { if (wideCells) WidgetCfg.DATAS_DEF_WIDE else WidgetCfg.DATAS_DEF }
            val vals = Array(cellN) { "--" }
            val labs = Array(cellN) { "" }
            for (i in 0 until cellN) {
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
            /* ★ 3.24.01：智能启动要读上电状态。原来这行在 837 行（车况胶囊那段），
               拿不到——挪到按钮渲染之前。false = 已熄火，true = 已上电。 */
            val engineOn = WidgetPreviewForce.engineOn
                ?: if (b == null || b.isNull("engine_on")) null else b.optBoolean("engine_on")
            /* ★ 3.24.13：智能后备箱要读尾门状态（蓝牙 0x3D 的 doorRearDoor / 云端 OPENTRUNK）。
               true = 开着（点它=关），false = 关着（点它=开），null = 没取到（按开处理）。 */
            val trunkOpen = WidgetPreviewForce.trunkOpen
                ?: if (b == null || b.isNull("trunk_open")) null else b.optBoolean("trunk_open")
            /* ★★★ 3.24.13：智能车窗要读车窗状态。
               `windows_known` = 车机真的上报了几扇（0~4），`windows_open_n` = 其中明确"开着"的扇数。
               known 必须 >0 才算数 —— 四窗全 0（未上报）时 open 也是 0，直接当"全关"会误判成关窗方向。
               ⇒ known>0 且 open>0 → true（有窗开着，点它=关窗）；其余（全关 / 未知）→ false（点它=透气）。 */
            val winOpen = WidgetPreviewForce.winOpen
                ?: if (b == null || b.isNull("windows_known")) false
                else {
                    val known = (b.opt("windows_known") as? Number)?.toInt() ?: 0
                    val opened = (b.opt("windows_open_n") as? Number)?.toInt() ?: 0
                    known > 0 && opened > 0
                }
            /* ★ 3.23.64：槽位数跟着版式走（4 键两套 = 4，8 键版 = 8）。
               以前这里全写死 SLOT_N，8 键版第 5~8 颗按钮会没有数据。 */
            val slotIds = try { WidgetCfg.slotIds(ctx, slotN) } catch (_: Throwable) {
                if (slotN == WidgetCfg.SLOT_N8) WidgetCfg.SLOTS_DEF8 else WidgetCfg.SLOTS_DEF
            }
            val ico = IntArray(slotN)
            val cmd = Array(slotN) { "" }
            /* ★ 3.24.22：按钮文字与图标同一次算好 —— 见 [Snap.lab] 的说明。 */
            val labArr = Array(slotN) { "" }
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
                    /* ★★★ 3.26.141+（用户：「桌面组件增加快捷键 智能一键锁车，参考智能锁车，
                       一个功能是车辆解锁，一是走离开锁车的锁车动作」）：
                       两态画法与 smart_lock 完全相同（铁律：画点下去会变成什么），
                       唯一差别是**锁车侧发 `lock_chain`**（完整联动链：熄火→关窗→锁车 + 云端兜底），
                       而不是 smart_lock 的单发 `lock`。
                         · 车已锁 → 开锁图标（点它=车辆解锁，单发 unlock，走 BLE_ROUTE）
                         · 车未锁 → 联动波纹锁图标（点它=一键联动锁车）
                         · 车况未知 → 中性 ic_w_smart_far_lock —— 与 smart_lock 一样，
                           未知时发 unlock（安全侧：不假设车已锁而贸然联动熄火关窗）。 */
                    WidgetCfg.Kind.SMART_FAR_LOCK -> Triple(
                        when (locked) {
                            false -> R.drawable.ic_w_smart_far_lock
                            true -> R.drawable.ic_w_unlock
                            else -> R.drawable.ic_w_smart_far_lock
                        },
                        if (locked == false) "lock_chain" else "unlock",
                        busy == "unlock" || busy == "lock_chain",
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
                    /* ★★ 3.24.01 智能启动（远程启动 / 熄火 二合一）—— 同样遵守"画目标状态"：
                          已上电 → 画电源键 ic_w_off（点它=熄火）
                          已熄火 / 未知 → 画闪电 ic_w_start（点它=启动）
                       ★ 3.20.56 起 start 与 door_start_toggle 已分图（闪电 vs 门+闪电），
                         所以这里用 ic_w_start 不会和「拉门上电」那颗开关混。 */
                    WidgetCfg.Kind.SMART_START -> Triple(
                        if (engineOn == true) R.drawable.ic_w_off else R.drawable.ic_w_start,
                        if (engineOn == true) "off" else "start",
                        busy == "start" || busy == "off",
                    )
                    /* ★★★ 3.24.13 智能后备箱（开 / 关 二合一）—— 同样「画目标状态」：
                          后备箱开着 → 画关箱图标（点它=关）
                          关着 / 未知 → 画开箱图标（点它=开）
                       车况来自 `trunk_open`（蓝牙 0x3D 尾门位 / 云端 OPENTRUNK）。 */
                    WidgetCfg.Kind.SMART_TRUNK -> Triple(
                        if (trunkOpen == true) R.drawable.ic_w_trunk_close else R.drawable.ic_w_trunk,
                        if (trunkOpen == true) "trunk_close" else "trunk_open",
                        busy == "trunk_open" || busy == "trunk_close",
                    )
                    /* ★★★ 3.24.13 智能车窗（关窗 / 透气 二合一）—— 同样「画目标状态」：
                          有窗开着 → 画关窗图标（点它=关窗）
                          全关 / 未上报 → 画透气图标（点它=降缝透气）
                       车况来自 `windows_known` + `windows_open_n`（蓝牙四窗百分比 / 云端四窗编码）。 */
                    WidgetCfg.Kind.SMART_WINDOW -> Triple(
                        if (winOpen) R.drawable.ic_w_windows else R.drawable.ic_w_air_vent,
                        if (winOpen) "windows" else "air_vent",
                        busy == "windows" || busy == "air_vent",
                    )
                    WidgetCfg.Kind.FIXED -> Triple(def.icon, def.cmd ?: "off", busy == def.cmd)                    // ★ 3.20.31 本机开关：cmd 就是执行器动作名。
                    //   读的是 BleRuntime 同一份 prefs，与车辆页那几个开关**同源**，不会各说各话。
                    //   图标画"点了会变成的样子"：当前开着 → 灰+斜杠（点了关）；
                    //   当前关着 → 彩色原图（点了开）。iconOff 由 3.23.74 生成。
                    WidgetCfg.Kind.TOGGLE -> Triple(
                        if (swOn && def.iconOff != 0) def.iconOff else def.icon,
                        def.cmd ?: "", false,
                    )
                }
                ico[i] = ic; cmd[i] = cm; busyArr[i] = bs
                /* ★ 3.24.22：文字也按「点下去会做什么」取 —— TOGGLE 看 swOn，其余按 cm。
                   未知槽位（cmd 为空）回落到功能名，绝不打出空字符串。 */
                labArr[i] = if (def.kind == WidgetCfg.Kind.TOGGLE)
                    WidgetCfg.toggleActLabelOf(cm, swOn)
                else if (cm.isEmpty()) WidgetCfg.labelOf(slotIds.getOrElse(i) { "" })
                else WidgetCfg.actLabelOf(cm)
            }

            // ④.5 背景（有图 = 图片底，alpha 由滑条直给；无图 = 纯色档，与旧版一致）
            //      ★ 3.16.32：图片模式不再压"遮罩画布"，滑条 = 图片自身不透明度。
            val bgBmp = try { if (WidgetCfg.hasCustomBg(ctx)) bgBitmap(ctx, wDip, hDip) else null } catch (_: Throwable) { null }
            val bgRes = try { WidgetCfg.bgResOf(ctx) } catch (_: Throwable) { R.drawable.widget_bg }
            /* ★ 3.24.22：图片最多 92% 不透明 —— 留 8% 深色玻璃底透出来，白字才有衬底。
               用户滑条调得更高也按 235 封顶；调低（想更淡）照旧生效。 */
            val imgA = try {
                val a = WidgetCfg.imgAlpha(ctx)
                if (bgBmp != null) a.coerceAtMost(235) else a
            } catch (_: Throwable) { 255 }

            // ④.6 胶囊徽章列（3.20.54）+ 每枚一枚小图标（3.20.56）。
            //      铁律不变：**brief 里没有的字段一枚都不显示** —— 宁可少一枚，也不编一个"已关门"。
            //      图标与文本必须同一个字段决定，否则会出现"文字说已关门、图标画着开门"。
            /* ★★★ 3.26.117 桌面组件 UI 改版（复刻官方白卡）：
               新 4 键布局 w_st_row_a 只有 4 枚胶囊槽位（锁/窗/熄火/空调），
               与官方 117 一致地**去掉「门」状态**（门本就不在 117 组件里），
               good 态图标改用绿色 _g 系列（浅色白卡上更清晰）。
               控车按钮、车况拉取等 release 定制逻辑一律不动，仅状态徽章列按 117 口径。 */
            val st = ArrayList<State>()
            if (b != null && !b.isNull("locked")) {
                if (b.optBoolean("locked")) st.add(State(
                    "已上锁", false, R.drawable.ic_w_lock, good = true, iconGood = R.drawable.ic_w_lock_g,
                )) else st.add(State("未上锁", true, R.drawable.ic_w_unlock, R.drawable.ic_w_unlock_w))
            }
            // 【117 改版】门状态不再进组件胶囊（新布局无 row2 槽位）
            val winClosed = if (b == null || b.isNull("windows_closed")) null else b.optBoolean("windows_closed")
            when (winClosed) {
                true -> st.add(State(
                    "已关窗", false, R.drawable.ic_w_windows, good = true, iconGood = R.drawable.ic_w_windows_g,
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
            // ★ 3.24.01：engineOn 已在按钮渲染前声明，这里直接用
            when (engineOn) {
                false -> st.add(State(
                    "已熄火", false, R.drawable.ic_w_st_engine, good = true, iconGood = R.drawable.ic_w_st_engine_g,
                ))
                true -> st.add(State(
                    "已上电", true, R.drawable.ic_w_st_engine, R.drawable.ic_w_st_engine_w,
                ))
                null -> {}
            }
            when (airOn) {
                true -> st.add(State("空调开", true, R.drawable.ic_w_ac, R.drawable.ic_w_ac_w))
                false -> st.add(State("空调关", false, R.drawable.ic_w_ac_off, good = true, iconGood = R.drawable.ic_w_ac_off_g))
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

            /* ④.9 ★ 3.24.22 翼框水波水位（仅 8 键版有翼框，其他版式算出来也没人用）。
               · 左翼 = 电量：**0% 也是合法值**（真跑空了），所以判据是 `in 0..100`，
                 不能用 `> 0`（以前 dataCell 就是这么写的，0% 会显示 "--"，那是另一个 bug 的口径）；
               · 右翼 = 车内温度：`-10℃ ~ 50℃` 映射 0~100%。车机的 `-999` 哨兵值必须挡掉，
                 否则会画成"零下十度"，看着像真有数据。 */
            val waveBatt = try {
                val v = b?.optDouble("battery", -1.0) ?: -1.0
                if (v >= 0.0 && v <= 100.0) v.toInt().coerceIn(0, 100) else -1
            } catch (_: Throwable) { -1 }
            val waveTemp = try {
                val t = b?.optDouble("in_car_temp", -999.0) ?: -999.0
                if (t > -50.0 && t < 80.0) {
                    (((t + 10.0) / 60.0) * 100.0).toInt().coerceIn(0, 100)
                } else -1
            } catch (_: Throwable) { -1 }

            // ★ 3.26.117 合并：充电胶囊文字。117 原版口径（照 smali 逐字）：
            //   charge_phase == "charging" 才算；取 charge_left_min → fmtDurShort，
            //   空（没给/0）则回落「充电中」；非 charging ⇒ 空串（整行隐藏）。
            val chargePhase = try { b?.optString("charge_phase", "") ?: "" } catch (_: Throwable) { "" }
            val chargeTxt = if (chargePhase == "charging") {
                val leftMin = try { b?.optInt("charge_left_min", 0) ?: 0 } catch (_: Throwable) { 0 }
                fmtDurShort(leftMin).ifEmpty { "充电中" }
            } else ""

            return Snap(
                title, timeTxt, timeColor, valColor, labelColor,
                vals, labs, bgRes, bgBmp,
                ico, cmd, busyArr, refreshing.get(),
                imgA,
                st, dark,
                plate, linkBle,
                tireSt, tireBad, tire4,
                askArr,
                labArr,
                waveBatt,
                waveTemp,
                chargeTxt,
            )
        }

        /**
         * ★ 3.20.56：胎压总判 —— 返回 (状态文本, 是否异常)。
         *
         * 判据只用车本身的数：`tires` 4 个值。
         *   · 全部缺失（"--"）⇒ 「胎压 --」，**不算异常**（没数不等于坏）；
         *   · 任一 < 200 或 > 350 kPa ⇒ 「胎压异常」；
         *   · 其余 ⇒ 「胎压正常」。
         *
         * ★ 3.26.111（群友：「才过 300 就显示胎压异常，SUV 高点很正常」）：
         *   上限 300 → 350 kPa。轮胎侧壁标注的最大冷态充气压力普遍是 350 kPa（51 PSI），
         *   冷态 2.5~3.0、夏天热态 3.0~3.3 都是正常范围（实测 305 / 310 的 SUV 不少）。
         *   下限保持 200（2.0 bar）—— 真亏气要提示。
         *
         * ⚠ 口径必须与前端 `assets/ui/app.js` 的 `tire-val.bad` 判定一致
         *   （3.26.110 只改了前端、漏了这里，桌面卡片还在报红）。
         *   以后再动胎压判定，**两处一起改**：这里 + app.js 的 `v < 180 || v > 350`。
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
                if (v < 200.0 || v > 350.0) bad = true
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
                /* ★ 3.24.80：卡片「离开自动锁车」读的就是主闸本身（与设置页同一份 prefs）。
                   swOn=true = 离开会自动锁 → 按钮画「不自动锁车」。 */
                CarActionRunner.ACTION_FAR -> BleRuntime.autoFar(ctx)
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
                ACT_CHARGE_PAUSE -> BleRuntime.chargePauseOn(ctx)

                /* ★ 3.24.02：临时下车读的是**运行时窗口**（InCarProbe 内存态），不是 prefs ——
                   磁力碰出来的窗口与手动开的窗口同一个判据，所以磁力触发时卡片也显示「关闭」。
                   进程重启后这个值归 0（窗口本身也只在内存里），显示回到「临时下车」是对的。 */
                ACT_TEMP_AWAY -> com.qinl.car.pub.InCarProbe.tempAwayActive()

                /* ★ 3.26.117 合并：磁力锁四颗回显（照 117 localToggle/toggleOn 口径）。 */
                "mag_unlock_toggle" -> com.qinl.car.pub.MagGesture.magTriggerUnlock()
                "mag_lock_toggle" -> com.qinl.car.pub.MagGesture.magTriggerLock()
                "supmag_unlock_toggle" -> com.qinl.car.pub.MagGesture.magSuppressUnlock()
                "supmag_lock_toggle" -> com.qinl.car.pub.MagGesture.magSuppressLock()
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
                /* ★★★ 3.24.92：「桌面卡片自定义显示加入油量」。
                   ★ 判据同冷却液：必须**真有这个键**才取值 —— `optDouble` 缺键给 -1，
                     直接比 `>= 0` 会让没这字段的车显示「-1%」。0% 是合法值（油箱见底），要显示。 */
                "fuel" -> "油量" to run {
                    val v = try {
                        if (b != null && b.has("fuel") && !b.isNull("fuel"))
                            b.optDouble("fuel", Double.NaN) else Double.NaN
                    } catch (_: Throwable) { Double.NaN }
                    if (!v.isNaN() && v >= 0.0 && v <= 100.0) "${v.toInt()}%" else "--"
                }
                "mileage" -> "总里程" to (if (num("mileage") > 0.0) "${num("mileage").toInt()}" else "--")
                "consumption" -> "能耗" to fmtConsumption(
                    try { b?.optString("consumption", "").orEmpty() } catch (_: Throwable) { "" })
                "in_car_temp" -> "车内温度" to
                    (if (num("in_car_temp") > -50.0) "${num("in_car_temp").toInt()}°" else "--")
                /* ★★★ 3.24.76（用户 2026-11-21）：「桌面卡片自定义显示中加入冷却液显示」。
                   ★ 判据比车内温度严一档：**必须真有这个键**（`has` + 非 NULL）才取值 ——
                     `optDouble(k, -1.0)` 在键缺失时给的是 -1，而 -1 > -50 会让缺数据的车
                     （纯电无发动机冷却液）显示成「-1°」，那是在编数。
                   取值范围 -40~150℃ 之外一律当无效（`saneTemp` 上游已剔 -100~200 的脏值，
                   这里再兜一层，防止别的链路塞进哨兵值）。 */
                "coolant" -> "冷却液" to run {
                    val v = try {
                        if (b != null && b.has("coolant_temp") && !b.isNull("coolant_temp"))
                            b.optDouble("coolant_temp", Double.NaN) else Double.NaN
                    } catch (_: Throwable) { Double.NaN }
                    if (!v.isNaN() && v > -40.0 && v < 150.0) "${v.toInt()}°" else "--"
                }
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

        /* ══════════════════ ★★★ 2026-11-20：三个独立入口 ══════════════════

           用户：「拆成 4×2、4×3 还有 4×1。4×1 的话就只显示按钮。」

           · 4×2 = 本类（CarWidgetProvider）—— 简约 / 详情，跟随设置页「版式」；
           · 4×3 = [CarWidgetProvider4x3] —— 恒 8 键；
           · 4×1 = [CarWidgetProvider4x1] —— 只有一排 4 颗按钮。

           版式**不写 prefs**：三个入口各自是独立的 <receiver>，组件名天然互斥，
           同时摆 4×1 和 4×3 也不会互相串版（这是拆入口和单纯改 mode 的本质差别）。
           ⚠ 别把这里改成"读设置页 mode 推断" —— 那样一张卡切版式，另一张跟着变。 */

        /** 4×2 入口（简约 / 详情） */
        const val KIND_2X = 0

        /** 4×3 入口（8 键） */
        const val KIND_3X = 1

        /** 4×1 入口（一排按钮） */
        const val KIND_1X = 2

        /**
         * ★★★ 3.24.71（用户 2026-11-21）：「桌面卡片再加个 1×1 的。用户添加一个就默认第一个按钮，
         *   添加两个就第一个按钮和第二个按钮。以此类推。」
         *
         * 1×1 入口（一颗按钮）。**哪一颗 = 这张卡在本机 1×1 实例里的序号**：
         * 第 0 个 → 槽 0、第 1 个 → 槽 1 … 见 [slotIndexFor1x1]。
         */
        const val KIND_11 = 3

        /** 某个卡片实例属于哪个入口：provider 组件名 → kind；查不到按 4×2 */
        fun kindOf(ctx: Context, mgr: AppWidgetManager, id: Int): Int = try {
            when (mgr.getAppWidgetInfo(id)?.provider?.className) {
                CarWidgetProvider4x3::class.java.name -> KIND_3X
                CarWidgetProvider4x1::class.java.name -> KIND_1X
                CarWidgetProvider1x1::class.java.name -> KIND_11
                else -> KIND_2X
            }
        } catch (_: Throwable) { KIND_2X }

        /**
         * ★★★ 3.24.71：**这张 1×1 卡该显示哪一颗按钮**（槽位下标，0 起）。
         *
         * 口径 = 本机所有 1×1 实例按 widgetId 升序排，取自己的位置。系统分配的 id 单调递增，
         * 所以升序 ≈ 添加顺序：摆第 1 个就是第 1 颗，摆第 2 个就是第 2 颗。
         *
         * ⚠ 已知边界（必须说清，免得当成 bug 报）：
         *   · 删掉中间某个实例，后面的会**前移**（第 3 个变第 2 个）—— 这是"按当前顺序分配"
         *     的必然结果，不是记错了绑定；
         *   · 超过槽位数按取模循环（第 5 个 → 槽 0）。
         */
        private fun slotIndexFor1x1(
            ctx: Context, mgr: AppWidgetManager, id: Int, slotCount: Int,
        ): Int = try {
            val n = slotCount.coerceAtLeast(1)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, CarWidgetProvider1x1::class.java))
            if (ids == null || ids.isEmpty()) 0
            else {
                val sorted = ids.clone(); sorted.sort()
                val i = sorted.indexOf(id)
                (if (i < 0) 0 else i) % n
            }
        } catch (_: Throwable) { 0 }

        /** 三个入口的卡片 id 全收 —— 刷新 / 转圈 / 亮屏节拍必须一次覆盖三套 */
        private fun allIds(ctx: Context, mgr: AppWidgetManager): IntArray {
            val out = ArrayList<Int>()
            for (cls in arrayOf(
                CarWidgetProvider::class.java,
                CarWidgetProvider4x3::class.java,
                CarWidgetProvider4x1::class.java,
                CarWidgetProvider1x1::class.java,
            )) {
                try {
                    mgr.getAppWidgetIds(ComponentName(ctx, cls))?.let { out.addAll(it.toList()) }
                } catch (_: Throwable) {}
            }
            return out.toIntArray()
        }

        /** 当前「风格 × 入口」的 layout id（4×2 仍交给 WidgetCfg.layoutOf 判简约 / 详情） */
        fun layoutOf(ctx: Context, kind: Int = KIND_2X, wDip: Int = 0): Int = when (kind) {
            KIND_11 -> if (WidgetCfg.isNeon(ctx)) R.layout.car_widget_1x1
                       else R.layout.car_widget_1x1_cls
            KIND_1X -> if (WidgetCfg.isNeon(ctx)) R.layout.car_widget_1row
                       else R.layout.car_widget_1row_cls
            KIND_3X -> if (WidgetCfg.isNeon(ctx)) R.layout.car_widget_8key
                       else R.layout.car_widget_8key_cls
            /* ★ 2026-12-06 宽屏 6 格：仅详情版 + 宽度≥阈值用 car_widget_wide.xml。
               简约版/8 键版不受影响；宽度未知(wDip=0)时退回 4 格，行为不变。 */
            else -> if (wDip >= WidgetCfg.WIDE_MIN_W_DIP && !WidgetCfg.isSimple(ctx))
                        R.layout.car_widget_wide
                    else WidgetCfg.layoutOf(ctx)
        }

        /** 是否宽屏 6 格（与 layoutOf 同判据；渲染数据格数量据此决定） */
        private fun isWideCells(kind: Int, wDip: Int, ctx: Context): Boolean =
            kind == KIND_2X && wDip >= WidgetCfg.WIDE_MIN_W_DIP && !WidgetCfg.isSimple(ctx)

        /** 这颗卡片要不要按 8 键排：4×3 入口恒是；4×2 入口看设置页「版式」 */
        private fun is8Of(ctx: Context, kind: Int): Boolean =
            kind == KIND_3X || (kind == KIND_2X && WidgetCfg.is8Key(ctx))

        /** 槽位数（4 或 8）—— 与 [is8Of] 同一口径 */
        private fun slotCountOf(ctx: Context, kind: Int): Int =
            if (is8Of(ctx, kind)) WidgetCfg.SLOT_N8 else WidgetCfg.SLOT_N

        /** 按钮（整颗）id 数组，按当前版式给 4 个或 8 个 */
        private fun btnBgIds(is8: Boolean): IntArray = if (is8) intArrayOf(
            R.id.w_btn_1, R.id.w_btn_2, R.id.w_btn_3, R.id.w_btn_4,
            R.id.w_btn_5, R.id.w_btn_6, R.id.w_btn_7, R.id.w_btn_8,
        ) else intArrayOf(R.id.w_btn_1, R.id.w_btn_2, R.id.w_btn_3, R.id.w_btn_4)

        /** 按钮图标 id 数组 */
        private fun btnIcoIds(is8: Boolean): IntArray = if (is8) intArrayOf(
            R.id.w_btn_1_ico, R.id.w_btn_2_ico, R.id.w_btn_3_ico, R.id.w_btn_4_ico,
            R.id.w_btn_5_ico, R.id.w_btn_6_ico, R.id.w_btn_7_ico, R.id.w_btn_8_ico,
        ) else intArrayOf(
            R.id.w_btn_1_ico, R.id.w_btn_2_ico, R.id.w_btn_3_ico, R.id.w_btn_4_ico,
        )

        /** 「再点一次」小字 id 数组（防误触） */
        private fun btnAskIds(is8: Boolean): IntArray = if (is8) intArrayOf(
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
        /* ★★★ 3.24.17（用户 2026-11-17）：「**图标现在显示是正常的，但是按钮文字信息你没有改**，
           所以用户只能通过一个小图标来区分当前按钮是用来做什么的」。
           ⇒ 3.24.13 只给霓虹版做了「图标 + 文字」，经典版（cls）布局里**压根没有 lab 控件**，
             桌面上就是一颗 20dp 图标孤零零摆着 —— 智能车窗那种两态按钮根本分不出去别。
           现在经典版两套布局（4 键 / 8 键）都补了 `w_btn_N_lab`，这里不再按皮肤拦截。 */
        private fun btnLabIds(is8: Boolean): IntArray =
            if (is8) intArrayOf(
                R.id.w_btn_1_lab, R.id.w_btn_2_lab, R.id.w_btn_3_lab, R.id.w_btn_4_lab,
                R.id.w_btn_5_lab, R.id.w_btn_6_lab, R.id.w_btn_7_lab, R.id.w_btn_8_lab,
            ) else intArrayOf(
                R.id.w_btn_1_lab, R.id.w_btn_2_lab, R.id.w_btn_3_lab, R.id.w_btn_4_lab,
            )

        /** 构建一份完整的 RemoteViews（桌面 [render] 用；数据与设置页预览共用 [snap]） */
        /**
         * ★ 3.24.22：翼框水波位图。`pct < 0` ⇒ null（这一侧没数，不画）。
         *
         * 尺寸 128×224 是**故意压小**的：RemoteViews 走 Binder，单事务上限 1MB，
         * 两翼各 ~115KB 还有富余；按 density 真像素生成会直接摸到限制，
         * 超了的表现是**整张卡静默不更新**（不是画错），排查起来极难。
         * 水波是柔和渐变，放大 1.5~2 倍看不出颗粒。
         */
        private fun waveBmp(left: Boolean, pct: Int): android.graphics.Bitmap? =
            if (pct < 0) null else try {
                WidgetWave.make(
                    left, pct,
                    if (left) WidgetWave.C_BATT_TOP else WidgetWave.C_TEMP_TOP,
                    if (left) WidgetWave.C_BATT_BOT else WidgetWave.C_TEMP_BOT,
                    128, 224,
                )
            } catch (_: Throwable) { null }

        private fun buildViews(
            ctx: Context, preview: Boolean,
            size: Pair<Int, Int> = 320 to 180,
            kind: Int = KIND_2X,
            /** ★ 3.24.71：卡片实例 id —— 只有 1×1 入口用它算"该显示第几颗按钮"。预览传 0。 */
            wid: Int = 0,
        ): RemoteViews {
            // ★★★ 3.21.08：两套版式，**同一份快照、同一份配置** ——
            //   简约版（car_widget_simple.xml）只是没有左右两栏、4 个数据格横排放大；
            //   下面所有 setTextViewText / setInt 都按 id 打，简约版布局里缺的 id
            //   RemoteViews 会自己跳过（ReflectionAction 对 findViewById==null 直接 return），
            //   所以不需要给每一处再套 if。
            val wideCells = isWideCells(kind, size.first, ctx)
            val v = RemoteViews(ctx.packageName, layoutOf(ctx, kind, size.first))
            val is8 = is8Of(ctx, kind)
            val s = snap(ctx, size.first, size.second, slotCountOf(ctx, kind), wideCells)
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

            /* ★ 2026-12-06 宽屏 6 格：普通版 4 格 id；宽屏版追加第 5/6 格（w_val_5/6）。
               RemoteViews 对不存在的 id 静默跳过，故数组恒可含 6 项。 */
            val valIdsAll = intArrayOf(
                R.id.w_battery, R.id.w_range, R.id.w_mileage, R.id.w_energy,
                R.id.w_val_5, R.id.w_val_6,
            )
            val labIdsAll = intArrayOf(
                R.id.w_lab_battery, R.id.w_lab_range, R.id.w_lab_mileage, R.id.w_lab_energy,
                R.id.w_lab_5, R.id.w_lab_6,
            )
            /* ★ 客户需求（2026-10-29）「胎压…上下两排」：
               只有内容里真的带换行的格才放开到 2 行（当前只有胎压这么拼），
               其它格保持 1 行 —— XML 里若统一改成 maxLines=2，
               电量/续航这些单行数字的 autoSize 结果会跟着变（字号/高度都动）。 */
            for (i in s.vals.indices) {
                v.setTextViewText(valIdsAll[i], s.vals[i])
                val lines = if (s.vals[i].indexOf('\n') >= 0) 2 else 1
                try { v.setInt(valIdsAll[i], "setMaxLines", lines) } catch (_: Throwable) {}
                // ★ 3.16.90：标签也动态（数据格内容可自定义）
                v.setTextViewText(labIdsAll[i], s.labs[i])
            }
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
            // 【117 改版】4 枚胶囊槽位（锁/窗/熄火/空调）—— 与原 5 槽位一一去掉 row2/门
            val stRowIds = intArrayOf(
                R.id.w_st_row1, R.id.w_st_row3, R.id.w_st_row4, R.id.w_st_row5,
            )
            val stTxtIds = intArrayOf(
                R.id.w_st_lock, R.id.w_st_win, R.id.w_st_engine, R.id.w_st_charge,
            )
            val stIcoIds = intArrayOf(
                R.id.w_st_ico1, R.id.w_st_ico3, R.id.w_st_ico4, R.id.w_st_ico5,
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
                        /* ★★★ 117 对齐（2026-12-06）：照 117 smali line 2151-2178 ——
                           alert(异常)=白字 / good(良好)=绿字 #1F9E5A(-0xe061a6) / 中性=labColor。
                           之前 good 也涂成白字是错的：117 目标图里"已上锁/已关窗/已熄火"是绿字。 */
                        v.setTextColor(
                            stTxtIds[i],
                            when {
                                item.alert -> 0xFFFFFFFF.toInt()
                                item.good -> 0xFF1F9E5A.toInt()
                                else -> s.labColor
                            },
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
            // ★ 3.26.117 合并：充电胶囊第二行（w_st_row6 / w_st_chg / w_st_row_b）。
            //   照 117 smali：chargeTxt 非空 ⇒ row6 VISIBLE + 文字 + 颜色 -0xe061a6(=0x1F9E5A)，
            //   w_st_row_b 同理 VISIBLE；否则两者 GONE。油车/未充电恒隐藏，不影响目标图。
            try {
                if (s.chargeTxt.isNotEmpty()) {
                    v.setViewVisibility(R.id.w_st_row6, android.view.View.VISIBLE)
                    v.setTextViewText(R.id.w_st_chg, s.chargeTxt)
                    v.setTextColor(R.id.w_st_chg, -0xe061a6)
                    v.setViewVisibility(R.id.w_st_row_b, android.view.View.VISIBLE)
                } else {
                    v.setViewVisibility(R.id.w_st_row6, android.view.View.GONE)
                    v.setViewVisibility(R.id.w_st_row_b, android.view.View.GONE)
                }
            } catch (_: Throwable) {}
            // ★ 3.26.117 车型图（桌面 RemoteViews 路径）：有图设位图+VISIBLE，无图 GONE
            try {
                val carBmp = carModelBmp(ctx, if (s.bgBmp != null) 320 else 512)
                if (carBmp != null) {
                    v.setImageViewBitmap(R.id.w_car_img, carBmp)
                    v.setInt(R.id.w_car_img, "setBackgroundResource", R.drawable.car_model_bg)
                    v.setViewVisibility(R.id.w_car_img, android.view.View.VISIBLE)
                } else {
                    v.setViewVisibility(R.id.w_car_img, android.view.View.GONE)
                }
            } catch (_: Throwable) {}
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
            /* ★★★ 3.24.26（用户 2026-11-18 截图「字体车模等全部堆到一起了」）：
               8 键版把 4 个胎压胶囊摆在车模四角，中栏只有 ~93dp 宽、~40dp 高。
               而 `tire4` 是给「竖排单列」写的格式（3.20.59，「左前 265」一行一个轮子），
               塞进 36dp 的胶囊里必然折行 ⇒ 四个胶囊各自撑成两行、横向互相压住，
               把中间的车模整个盖掉（截图就是这个形态）。
               ⇒ 8 键版**只取数字**：`左前 265` → `265`，配 9sp/36dp 单行正好放下。
                 4 键版 / 简约版仍是竖排单列，格式保持原样。
               ⚠ 两处渲染路径（这里 + `root` 那条）必须同改，否则局部刷新会把文字改回去。 */
            val tireShort = is8
            for (i in tireViewIds.indices) {
                val t = s.tire4.getOrElse(i) { "--" }
                v.setTextViewText(tireViewIds[i], if (tireShort) t.substringAfter(' ', t) else t)
                try { v.setTextColor(tireViewIds[i], s.valColor) } catch (_: Throwable) {}
            }
            /* ★★★ 按用户实际诉求（2026-12-06）：4x2 也要稳定显示车模 + 四枚胎压。
               117 smali L2520-2562 有「高度 1..149 时 GONE 车模与 tire_v1..v4」的逻辑，
               但 4x2 的 appWidgetMaxHeight 常落在阈值内导致胎压被藏，与用户要的效果冲突。
               以用户可见效果为准：不隐藏，w_car_box / tire_v1..v4 保持布局默认 VISIBLE。 */
            // 胎压异常那一行是红底 ⇒ 字必须是白的（与左栏异常胶囊一致）
            try {
                if (s.tireBad) v.setTextColor(R.id.w_tire_state, 0xFFFFFFFF.toInt())
            } catch (_: Throwable) {}
            // ★ 主题联动文字色（数值=白/深一套，标签同套；静态标签三格也一并刷）
            //   ★ 2026-12-06 宽屏 6 格：第 5/6 格（w_val_5/6、w_lab_5/6）一并刷色。
            for (id in intArrayOf(
                R.id.w_battery, R.id.w_range, R.id.w_mileage, R.id.w_energy,
                R.id.w_val_5, R.id.w_val_6,
            )) { try { v.setTextColor(id, s.valColor) } catch (_: Throwable) {} }
            for (id in intArrayOf(
                R.id.w_lab_energy, R.id.w_lab_battery, R.id.w_lab_range, R.id.w_lab_mileage,
                R.id.w_lab_5, R.id.w_lab_6,
            )) { try { v.setTextColor(id, s.labColor) } catch (_: Throwable) {} }

            /* ★★★ 3.24.22 翼框水波（用户「左侧翼…电量水波纹，右边…车内温度水波纹」）。
               只有 8 键版布局有这两块斜角框；4 键 / 简约版没有这两个 id，
               RemoteViews 打不存在的 id 会静默跳过，但**生成位图的开销是实打实的**，
               所以先按版式短路。
               没数据时显式 INVISIBLE —— launcher 会复用 view 树，上一帧的水位不擦掉就会一直挂着。 */
            try {
                /* 条件必须两样都满足：8 键版（`car_widget_8key.xml` 才有翼框）
                   + 霓虹风（经典风 8 键 `car_widget_8key_cls.xml` 是 2×2 平铺、没有翼框）。
                   少判一个就会白生成两张位图往 Binder 里塞。 */
                if (is8 && WidgetCfg.isNeon(ctx)) {
                    val bl = waveBmp(true, s.waveL)
                    if (bl != null) {
                        v.setImageViewBitmap(R.id.w_wave_left, bl)
                        v.setViewVisibility(R.id.w_wave_left, android.view.View.VISIBLE)
                    } else v.setViewVisibility(R.id.w_wave_left, android.view.View.INVISIBLE)
                    val br = waveBmp(false, s.waveR)
                    if (br != null) {
                        v.setImageViewBitmap(R.id.w_wave_right, br)
                        v.setViewVisibility(R.id.w_wave_right, android.view.View.VISIBLE)
                    } else v.setViewVisibility(R.id.w_wave_right, android.view.View.INVISIBLE)
                }
            } catch (_: Throwable) {}

            /* ★ 3.23.64：8 键版是两排 × 4 颗（w_btn_1..8），4 键版仍只有前四个 id。
               三个数组由 helper 按当前版式拼，循环上界改成快照里的实际槽位数。 */
            val slotViewIds = btnBgIds(is8)
            val slotIcoIds = btnIcoIds(is8)
            // ★ 3.21.45 防误触的「再点一次」小字（布局里 visibility=gone，只在待确认时露出）
            val slotAskIds = btnAskIds(is8)
            /* ★★★ 3.23.72：按钮文字（V8.10 的「图标 + 文字」结构）。
               常态青绿 #5FE8D2（与他定稿同色），**待二次确认时变纯白** ——
               以前靠"再点一次"那行小字提示，现在文字本身变色，更醒目。 */
            val slotLabIds = btnLabIds(is8)
            val slotIdsNow = try { WidgetCfg.slotIds(ctx) } catch (_: Throwable) { emptyList() }
            val neonSkin = try { WidgetCfg.isNeon(ctx) } catch (_: Throwable) { true }
            for (i in 0 until s.ico.size) {
                if (i >= slotViewIds.size || i >= slotIcoIds.size) break
                val ask = s.ask.getOrElse(i) { false }
                if (i < slotLabIds.size) {
                    try {
                        /* ★ 3.24.02：临时下车这一格的文字随窗口翻转 —— 窗口内写「关闭」
                           （用户 2026-11-16：「如果已经是手动开启或此磁力开启状态，显示关闭按钮」）。
                           ★ 3.24.13：其余格改成按**实际要发的动作**取名（[actLabelOf]）——
                             图标按车况翻了两态，文字却一直用固定功能名，就是「图标翻了字没翻」。
                           ★ 3.24.22（用户「智能按钮的文字 我让你改了好多次」）：
                             文字改成**在 snap() 里算好的 [Snap.lab]**，与图标同一份状态源 ——
                             TOGGLE 类（采集 / 走近解锁 / 磁力…）现在能跟着开关状态翻成
                             「开始采集 ⇄ 暂停采集」，不再永远是功能名。下面这段只作兜底。 */
                        val sid = slotIdsNow.getOrElse(i) { "" }
                        val act = s.cmd.getOrElse(i) { "" }
                        val fallback = when {
                            sid == "temp_park" && com.qinl.car.pub.InCarProbe.tempAwayActive() -> "关闭"
                            act.isEmpty() -> WidgetCfg.labelOf(sid)
                            else -> WidgetCfg.actLabelOf(act)
                        }
                        v.setTextViewText(
                            slotLabIds[i],
                            s.lab.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: fallback,
                        )
                        /* ★★★ 117 对齐（2026-12-06）：照 117 smali line 3010-3033 ——
                           有自定义背景图→白字；无背景图 + ask(待确认)→红 #D03030(-0x2fcfd0)；
                           常态→深蓝灰 #33415C(-0xccbea4)。之前"常态不设色 + ask 白字"与 117 不符
                           （1111 曾误判 117 不设字色，实际 3033 行有 setTextColor）。 */
                        v.setTextColor(
                            slotLabIds[i],
                            when {
                                s.bgBmp != null -> 0xFFFFFFFF.toInt()
                                ask -> 0xFFD03030.toInt()
                                else -> 0xFF33415C.toInt()
                            },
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
                    /* ★ 3.24.17：经典版按钮是 36dp 竖排（20dp 图标 + 一行文字），
                       再塞一行「再点一次」会把图标裁掉一截 ⇒ 只保留文字变白作提示。 */
                    v.setViewVisibility(
                        slotAskIds[i],
                        if (ask && !s.busy[i] && neonSkin) android.view.View.VISIBLE
                        else android.view.View.GONE,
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

            /* ══════════════════ ★★★ 3.24.71：1×1 入口 ══════════════════

               用户：「桌面卡片再加个 1×1 的。用户添加一个就默认第一个按钮，
               添加两个就第一个按钮和第二个按钮。以此类推。」

               上面那一大段是按「槽位 i → view i」渲染的；1×1 布局里只有第 1 套 id
               （w_btn_1 / _ico / _lab / _ask），所以这里把**第 idx 槽的数据覆盖到第 1 套 id 上**。
               RemoteViews 是"后写覆盖先写"，不需要为此再写一份渲染代码。

               idx 由 [slotIndexFor1x1] 算：本机 1×1 实例按 widgetId 升序 → 自己的位置 → 对槽位数取模。
               PendingIntent 的 reqCode 仍用 `100 + idx`（与槽位一一对应），
               这样点第 2 张卡发的就是第 2 颗按钮的动作，extra 里的 slot 也用于防误触判"同一颗"。 */
            if (kind == KIND_11) {
                val idx = slotIndexFor1x1(
                    ctx, AppWidgetManager.getInstance(ctx), wid, s.ico.size,
                )
                val ask1 = s.ask.getOrElse(idx) { false }
                val ico1 = s.ico.getOrElse(idx) { 0 }
                val cmd1 = s.cmd.getOrElse(idx) { "" }
                val busy1 = s.busy.getOrElse(idx) { false }
                if (ico1 != 0) {
                    renderBtnIco(ctx, v, R.id.w_btn_1, R.id.w_btn_1_ico, ico1, busy1, ask1)
                }
                try {
                    v.setTextViewText(
                        R.id.w_btn_1_lab,
                        s.lab.getOrNull(idx)?.takeIf { it.isNotEmpty() }
                            ?: WidgetCfg.actLabelOf(cmd1),
                    )
                    /* ★★★ 117 对齐：有背景图白字 / ask 红 #D03030 / 常态深蓝灰 #33415C */
                    v.setTextColor(
                        R.id.w_btn_1_lab,
                        when {
                            s.bgBmp != null -> 0xFFFFFFFF.toInt()
                            ask1 -> 0xFFD03030.toInt()
                            else -> 0xFF33415C.toInt()
                        },
                    )
                    v.setViewVisibility(
                        R.id.w_btn_1_ask,
                        if (ask1 && !busy1) android.view.View.VISIBLE else android.view.View.GONE,
                    )
                } catch (_: Throwable) {}
                if (!preview) {
                    v.setOnClickPendingIntent(R.id.w_btn_1, cmdPi(ctx, cmd1, 100 + idx, idx))
                }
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

        /**
         * 系统给小部件 HostView 用的圆角半径（dp）。0 = 读不到（Android 12 以下 / ROM 未导出）。
         * ★ 3.24.27：见 [bgBitmap] —— 这是"愣边"的第二个弧，必须让着自己。
         */
        private fun systemWidgetCornerDp(ctx: Context): Float = try {
            val id = ctx.resources.getIdentifier(
                "system_app_widget_background_radius", "dimen", "android")
            if (id == 0) 0f else ctx.resources.getDimension(id) / ctx.resources.displayMetrics.density
        } catch (_: Throwable) {
            0f
        }

        /** 自定义背景位图缓存：key = (图时间戳, 显示宽 dip, 显示高 dip) —— 尺寸变了要重裁角 */
        @Volatile private var bgBmp: Bitmap? = null
        @Volatile private var bgKey: Triple<Long, Int, Int>? = null

        /* ★★★ 3.26.117 车型图（复刻官方白卡组件）：CarImageStore 抽出 URL 后下载到
           filesDir/widget_car_model.png，位图按 (文件时间戳+长度, 目标尺寸) 缓存。
           下载走后台协程，完成后 updateAll 触发重绘。与背景图缓存相互独立。 */
        @Volatile private var carBmpCache: Bitmap? = null
        @Volatile private var carBmpCacheKey: Pair<Long, Int>? = null
        @Volatile private var carImgFetching = false
        private const val CAR_IMG_FILE = "widget_car_model.png"
        private const val CAR_IMG_URL_KEY = "widget_car_img_url"

        /** 恢复默认底 / 换图后清缓存（否则会一直用旧位图渲染） */
        fun invalidateBgCache() {
            bgBmp = null
            bgKey = null
        }

        /** 车型图缓存失效（换车型 URL 时调用）。 */
        fun invalidateCarImgCache() {
            carBmpCache = null
            carBmpCacheKey = null
        }

        /** ★ 换账号/换车：彻底清掉车型图（URL 记忆 + 落盘位图 + 内存位图）。
         *  与 [CarImageStore.clear] 配套——后者清 URL 源，这里清 widget 自己的缓存副本。
         *  调完后 widget 下一次渲染拿不到 URL → 显示默认底，等新账号抽到图再下载。 */
        fun clearCarImageCache(ctx: android.content.Context) {
            carBmpCache = null
            carBmpCacheKey = null
            carImgFetching = false
            try {
                ctx.getSharedPreferences("qinl_runtime", 0).edit().remove(CAR_IMG_URL_KEY).apply()
            } catch (_: Throwable) {}
            try {
                val f = java.io.File(ctx.filesDir, CAR_IMG_FILE)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {}
        }

        /**
         * 车型图位图：URL 由 [CarImageStore] 从车况抽出；命中本地缓存直接解码，
         * 未命中则后台下载 + 写盘 + 主线程 updateAll 刷新。无 URL 返回 null。
         */
        private fun carModelBmp(ctx: Context, size: Int): Bitmap? {
            val url = try { com.qinl.car.pub.CarImageStore.get() } catch (_: Throwable) { "" }
            if (url.isEmpty()) return null
            val f = java.io.File(ctx.filesDir, CAR_IMG_FILE)
            val memo = try {
                ctx.getSharedPreferences("qinl_runtime", 0).getString(CAR_IMG_URL_KEY, "")
            } catch (_: Throwable) { "" }
            val cached = f.exists() && f.length() > 0 && url == memo
            if (cached) {
                val key = Pair(f.lastModified() + f.length(), size)
                carBmpCache?.let { b ->
                    if (!b.isRecycled && carBmpCacheKey == key) return b
                }
                return try {
                    var bmp = BitmapFactory.decodeFile(f.absolutePath) ?: return null
                    if (bmp.width > size) {
                        val h = (bmp.height.toLong() * size / bmp.width).coerceAtLeast(1).toInt()
                        val scaled = Bitmap.createScaledBitmap(bmp, size, h, true)
                        if (scaled !== bmp) bmp.recycle()
                        bmp = scaled
                    }
                    carBmpCache = bmp
                    carBmpCacheKey = key
                    bmp
                } catch (_: Throwable) { null }
            }
            // 未命中：后台下载一次
            if (!carImgFetching) {
                carImgFetching = true
                scope.launch {
                    try {
                        val req = okhttp3.Request.Builder().url(url).build()
                        val resp = okhttp3.OkHttpClient().newCall(req).execute()
                        resp.use { r ->
                            val bytes = if (r.isSuccessful) r.body?.bytes() else null
                            if (bytes != null && bytes.size >= 1024) {
                                java.io.FileOutputStream(f).use { it.write(bytes) }
                                ctx.getSharedPreferences("qinl_runtime", 0).edit()
                                    .putString(CAR_IMG_URL_KEY, url).apply()
                                invalidateCarImgCache()
                                withTimeoutOrNull(50) { delay(1) } // 让出，避免同帧重复解码
                                updateAll(ctx.applicationContext)
                            }
                        }
                    } catch (_: Throwable) {}
                    finally { carImgFetching = false }
                }
            }
            return null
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
                /* ★★★ 3.24.27（用户 2026-11-18「圆角没有切好，它有愣边」1794964265472.jpeg）：
                   launcher 会给小组件的 HostView 再裁一次圆角，半径是系统的
                   `system_app_widget_background_radius`（本机比 26dp 小）。
                   我们按 26dp 裁图 ⇒ 系统那道更"方"的弧硬切在图片上，两条弧对不齐，
                   中间就夹出一条透出壁纸的浅色带 —— 用户看到的就是这个"愣边"。
                   现在取两者较小值：系统裁剪永远落在已经透明的那圈上，第二道边消失。
                   读不到系统值（Android < 12 / 部分 ROM 不导出该 dimen）时原样用 26dp。 */
                val sysCornerDp = systemWidgetCornerDp(ctx)
                val cornerDp = if (sysCornerDp > 0f)
                    minOf(com.qinl.car.pub.widget.WidgetCfg.BG_CORNER_DP, sysCornerDp) - 0.5f
                else com.qinl.car.pub.widget.WidgetCfg.BG_CORNER_DP
                val radiusPx = cornerDp * den * tw.toFloat() / dispWpx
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
                        val ids = mgr?.let { allIds(ctx, it) }
                        if (frame != null && ids != null) {
                            for (id in ids) {
                                try {
                                    // 4×1 / 1×1 卡片没有刷新钮，别给它们的 layout 打转圈帧
                                    val k = kindOf(ctx, mgr, id)
                                    if (k == KIND_1X || k == KIND_11) continue
                                    // ★ 3.21.08：局部刷新也要用**这张卡自己的** layoutId ——
                                    //   否则简约版 / 4×1 卡片上转圈动画会被 launcher 当成另一套视图丢弃。
                                    // ★ 2026-12-06：宽屏卡也按其真实宽度选 layout，否则 wide 卡转圈被丢。
                                    val pv = RemoteViews(ctx.packageName, layoutOf(ctx, k, widgetSize(ctx, mgr, id).first))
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
        /**
         * ★★★ 3.26.85：一次操作之后的「两轮补刷」（3s / 6s），独立协程跑，
         * 不与按钮的 busy 生命周期绑在一起 —— 按钮秒回，数据自己慢慢更新。
         */
        private fun scheduleBriefRefresh(app: Context) {
            scope.launch {
                repeat(REFRESH_AFTER_CMD_ROUNDS) {
                    try { delay(REFRESH_AFTER_CMD_MS) } catch (_: Throwable) {}
                    refreshBriefAwait(app)
                }
            }
        }

        private suspend fun refreshBriefAwait(ctx: Context) {
            var waited = 0L
            /* ★ 3.26.85：等「上一轮刷新」的窗口 90s → 15s。
               一次云端取数正常 5~10s；等 90 秒只会在极端情况下把两轮刷新串成 3 分钟，
               期间卡片数据一直停在旧值（用户会以为没执行）。 */
            while (refreshing.get() && waited < 15_000L) { delay(500); waited += 500 }
            refreshBrief(ctx)
            waited = 0L
            while (refreshing.get() && waited < 15_000L) { delay(500); waited += 500 }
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

        /**
         * ★★★ 3.26.141+：智能一键锁车的**锁车侧** —— 走「离开锁车」的完整联动锁车链。
         *
         * 与卡片上其他控车键不同：这里不是单发 `lock`，而是与自动离开锁车同源的
         * 「熄火 → 关车窗 → 锁车」（顺序/开关读用户配置）+ 蓝牙失败云端兜底，
         * 由 [CarActionRunner.runLockChainManual] 统一执行（门控 / 台账 / 反馈全落地）。
         * 按下反馈 + 末尾刷车况沿用 [doCommand] 的既定节奏（3.26.85 起不空等）。
         */
        private fun doLockChain(ctx: Context) {
            val action = "lock_chain"
            busyCmd = action
            busyCmdAt = System.currentTimeMillis()
            updateAll(ctx.applicationContext)
            CarActionRunner.runLockChainManual(ctx, TRIGGER)
            val app0 = ctx.applicationContext
            scope.launch {
                try { delay(PRESS_FLASH_MS) } catch (_: Throwable) {}
                if (busyCmd == action) busyCmd = null
                updateAll(app0)
                scheduleBriefRefresh(app0)
            }
        }

        private fun doCommand(ctx: Context, action: String) {
            // ★ 3.26.141+：智能一键锁车的锁车侧 —— 走「离开锁车」那套完整联动链
            //   （熄火→关窗→锁车 + 云端兜底），与单发 lock 分开，故在白名单流程前单独拦截。
            if (action == "lock_chain") { doLockChain(ctx); return }
            // ★ 3.20.31：本机开关（走近解锁 / 临时下车）—— 不是控车命令，单独一条路
            if (action in TOGGLE_ROUTE) { doToggle(ctx, action); return }
            // ★★★ 3.24.35：一键备车 —— CarPrep.sendNowManual 自己有完整链路
            // （车已上电→跳过、CloudCmdQueue、AcSuppressWindow、通知/台账），不在白名单流程里走。
            if (action == "prep_now") {
                busyCmd = action
                busyCmdAt = System.currentTimeMillis()
                updateAll(ctx.applicationContext)
                com.qinl.car.pub.CarPrep.sendNowManual(ctx)
                val app0 = ctx.applicationContext
                scope.launch {
                    /* ★ 3.26.85：原来是 4s+2s=6s 固定空等后才恢复按钮 —— sendNowManual 是入队即返回，
                       那 6 秒纯属让按钮装死。现在只留按下反馈，刷新挪到后台自己跑。 */
                    try { delay(PRESS_FLASH_MS) } catch (_: Throwable) {}
                    if (busyCmd == action) busyCmd = null
                    updateAll(app0)
                    scheduleBriefRefresh(app0)
                }
                return
            }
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
                        // ★ 3.26.85：run 内部是 scope.launch 发完就返回 —— 这里只留「按下反馈」，
                        //   不再空等 6 秒；真正的结果由 ActionFeedback 通知/音效 + 台账落地。
                        try { CarActionRunner.run(app, action, TRIGGER) } catch (_: Throwable) {}
                        delay(PRESS_FLASH_MS)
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
                        // ★ 3.24.36：ac_on 按首页空调预设组参数（AirPreset）—— 卡片智能空调
                        //   不再发空参数回落云端默认 22℃；没同步过时仍是空参数（行为不变）。
                        CloudCmdQueue.submit(action, com.qinl.car.pub.AirPreset.args(action, app), object : CloudCmdQueue.Callback {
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
                        /* ★ 3.26.85：submit 是**入队即返回**，原来又空等 4 秒。
                           只留按下反馈；结果由 onDone 的 ActionFeedback + 台账回。 */
                        delay(PRESS_FLASH_MS)
                    }
                } finally {
                    if (busyCmd == action) busyCmd = null
                    updateAll(app)
                    // ★★★ 2026-10-17（用户）：「用户每操作完一次卡片上面的按钮，3 秒后自动刷新一次，
                    //   一共刷新 2 次。避免云端执行延迟」
                    // ★ 3.26.85：这两轮刷新改成**独立协程**（scheduleBriefRefresh）——
                    //   原来它们写在 finally 里，会把这个 launch 一直挂住；虽然按钮已经恢复，
                    //   但一旦某轮刷新卡住（refreshBriefAwait 等锁），整条链要拖几分钟才结束。
                    scheduleBriefRefresh(app)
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
         * 不等任何收尾延时、也不刷车况：开关不改变车况，刷一次纯属白发一条云端请求。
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
                ACT_CHARGE_PAUSE -> {
                    val on = !BleRuntime.chargePauseOn(ctx)
                    BleRuntime.setChargePauseOn(ctx, on)
                    AppLog.add("充电暂停（卡片）→ " + if (on) "开" else "关")
                    true
                }
                /* ★★★ 3.24.02（用户 2026-11-16）：**临时下车 → 卡片开关**。
                 *
                 *   「点击开启就保持 10 分钟，取消原则和磁力触碰一样；
                 *     如果已经是手动开启或此磁力开启状态，显示关闭按钮，点击后关闭」
                 *
                 * 语义完全复用 App 里那一套（[InCarProbe.setTempAway] / [InCarProbe.cancelTempAway]）：
                 *   · 开 = 进入 10 分钟窗口，期间只拦**自动锁车**（云端/靠近都拦）；
                 *   · 取消 = 与磁力触发同一批出口：自动解锁真的执行 / 车速 ≥ 5km/h；
                 *   · 手动关 = 立刻取消，不用等窗口走完。
                 *
                 * ⚠ **不是**「临时停采」那种 30 分钟媒体窗口（tempParkMediaActive），
                 *   两者判据不同、出口也不同，别串。
                 * ⚠ 窗口只存在内存里：进程被杀就归零 —— 那时自动锁车本来就恢复了，
                 *   卡片显示「临时下车」是如实反映。 */
                ACT_TEMP_AWAY -> {
                    val on = !com.qinl.car.pub.InCarProbe.tempAwayActive()
                    val detail: String
                    if (on) {
                        /* ★ 3.24.30（用户 2026-11-18，抖音群友 ccccttg 反馈）：卡片窗口时长
                           原来硬编码 10 分钟，用户在「临时下车」设置卡里把时长改成 60 分后，
                           卡片点开的通知仍报 10 分钟 —— 两个入口不是一个值，用户以为是 bug。
                           现在改读设置卡里的那个时长（[InCarProbe.tempMinutes]，磁力触发
                           用的同一个值）⇒ 两处一个来源；没改过的用户默认也是 10，行为不变。 */
                        val mins = try { com.qinl.car.pub.InCarProbe.tempMinutes } catch (_: Throwable) { 10 }
                        com.qinl.car.pub.InCarProbe.setTempAway(mins, "manual")
                        detail = "已开启（$mins 分钟内不自动锁车；上车 / 开走 / 再点一下即取消）"
                        AppLog.add("临时下车（卡片）→ 开（$mins 分钟，取自设置页时长）")
                    } else {
                        com.qinl.car.pub.InCarProbe.cancelTempAway("手动关闭（桌面卡片）")
                        detail = "已关闭（恢复正常自动锁车）"
                        AppLog.add("临时下车（卡片）→ 关")
                    }
                    com.qinl.car.pub.ActionFeedback.report(ctx, ACT_TEMP_AWAY, true, "开关", detail)
                    true
                }
                /* ★ 3.26.117 合并：磁力锁四颗开关翻转（照 117 localToggle）。
                   trigger 两颗默认关、suppress 两颗默认开；点一下取反并落 prefs。 */
                "mag_unlock_toggle" -> {
                    val on = !com.qinl.car.pub.MagGesture.magTriggerUnlock()
                    com.qinl.car.pub.MagGesture.setMagTriggerUnlock(on)
                    com.qinl.car.pub.ActionFeedback.report(ctx, action, true, "开关",
                        "已${if (on) "开启" else "关闭"}（磁力解锁）")
                    true
                }
                "mag_lock_toggle" -> {
                    val on = !com.qinl.car.pub.MagGesture.magTriggerLock()
                    com.qinl.car.pub.MagGesture.setMagTriggerLock(on)
                    com.qinl.car.pub.ActionFeedback.report(ctx, action, true, "开关",
                        "已${if (on) "开启" else "关闭"}（磁力上锁）")
                    true
                }
                "supmag_unlock_toggle" -> {
                    val on = !com.qinl.car.pub.MagGesture.magSuppressUnlock()
                    com.qinl.car.pub.MagGesture.setMagSuppressUnlock(on)
                    com.qinl.car.pub.ActionFeedback.report(ctx, action, true, "开关",
                        "已${if (on) "开启" else "关闭"}（磁力不解锁抑制）")
                    true
                }
                "supmag_lock_toggle" -> {
                    val on = !com.qinl.car.pub.MagGesture.magSuppressLock()
                    com.qinl.car.pub.MagGesture.setMagSuppressLock(on)
                    com.qinl.car.pub.ActionFeedback.report(ctx, action, true, "开关",
                        "已${if (on) "开启" else "关闭"}（磁力不上锁抑制）")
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
        try { ensureScreenReceiver(context) } catch (_: Throwable) {}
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
            // ★ 3.24.41：任何一次卡片广播都顺手补挂屏幕接收器（进程重建后的自愈入口）
            try { ensureScreenReceiver(context) } catch (_: Throwable) {}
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
                /* ★★★ 3.24.35（用户「桌面卡片手机亮屏 5 秒一次刷新」）：系统亮/灭屏广播
                   （受保护广播，只有系统能发；exported=false 不受影响）。
                   亮屏 → 缓存 ApplicationContext + 立即渲染一帧 + 启动 5 秒节拍；
                   灭屏 → 停（息屏期间一条渲染都不跑，电量预算由此兜住）。 */
                Intent.ACTION_SCREEN_ON -> screenOn(context.applicationContext)
                Intent.ACTION_SCREEN_OFF -> screenOff()
            }
        } catch (_: Throwable) {}
    }
}

/**
 * ★★★ 2026-11-20：4×3 入口（8 键版）。
 *
 * 独立 <receiver> + 独立 info xml（targetCellHeight=3），添加时就占 3 行，
 * 不用再像 3.23.64 那样为了 8 键版把**所有卡片**的默认高度抬到 4×3。
 * 版式恒为 8 键，不读设置页「版式」（那项只影响 4×2 入口）。
 */
class CarWidgetProvider4x3 : CarWidgetProvider()

/**
 * ★★★ 2026-11-20：4×1 入口（只有一排按钮）。
 *
 * 整张卡 4 颗控车键，没有标题 / 时间 / 车况 / 刷新钮（布局 car_widget_1row[_cls].xml）。
 * 按钮功能取设置页「车控功能 1-4」，与 4×2 卡片共用同一份绑定。
 */
class CarWidgetProvider4x1 : CarWidgetProvider()

/**
 * ★★★ 3.24.71（用户 2026-11-21）：1×1 入口（一颗按钮）。
 *
 * 「用户添加一个就默认第一个按钮，添加两个就第一个按钮和第二个按钮。以此类推。」
 *
 * 一张卡只有一颗控车键，内容是设置页「车控功能」里的**第 N 颗** —— N 由这张卡在本机
 * 1×1 实例中的序号决定（`slotIndexFor1x1`，按 widgetId 升序 ≈ 添加顺序）。
 * 布局 car_widget_1x1[_cls].xml，渲染在 [CarWidgetProvider.buildViews] 末尾的 1×1 分支。
 *
 * ⚠ 删掉中间某个实例，后面的会前移（第 3 个变第 2 个）；超过槽位数按取模循环。
 *    这是"按当前顺序分配"的必然结果 —— 不是记错绑定。
 */
class CarWidgetProvider1x1 : CarWidgetProvider()
