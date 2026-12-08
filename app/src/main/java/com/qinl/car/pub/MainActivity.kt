package com.qinl.car.pub

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.qinl.car.pub.wui.WebBridge

/**
 * 主界面 —— WebView 宿主。
 *
 * ╔══════════════════════════════════════════════════════════════════════════╗
 * ║ ★ 2026-09-25 架构调整（用户要求）                                        ║
 * ║   界面从「原生 XML 布局」改为「WebView + assets/ui」：                     ║
 * ║     ① 界面观感照目标 App 重做（深色卡片 / 底部导航 / 车况面板 / 分组控制）， ║
 * ║        网页层做版式比 XML 快一个数量级，也更容易保持风格一致；              ║
 * ║     ② 所有加密、密钥、蓝牙能力仍留在原生侧，JS 只拿结果、拿不到密钥原文；    ║
 * ║     ③ 只连自有服务器（8788 云桥 + 8787 比亚迪云），                         ║
 * ║        不保留任何第三方 App 的接口 / 回调 / SDK / 上报通道。                ║
 * ╚══════════════════════════════════════════════════════════════════════════╝
 *
 * ★ 为什么不再需要「蓝牙扫描页」「BLE 测试页」「MAC 输入框」：
 *   车机广播里带比亚迪私有 Service UUID（42 59 44 20 … = ASCII "BYD AUTO"）
 *   和厂商 ID 0x3494，BleScanService 据此**自动认车**，
 *   并用真实数字加签握手确认是哪一台，MAC 由程序自己记住 —— 用户全程不参与。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var bridge: WebBridge? = null

    /* ★★★ 3.26.82（用户 2026-11-27「App 进入界面太慢，像卡死」）：
       原来 `启动③：界面 index.html 已加载` 是**假打点** —— 它紧跟在 loadUrl() 后面，
       只证明"我发起加载了"，跟页面真正画出来没有任何关系，所以日志里看着"同一秒就打开"，
       用户体感却是慢。这里改成量真实耗时：
         · onPageFinished        = DOM 解析完（JS 可以跑了）
         · onPageCommitVisible   = 第一帧真的上屏（用户看得见界面了）
       两个数都写进 AppLog → 诊断包里能直接看到"冷启动到首帧用了多少毫秒"。
       这只是量测，不改任何行为。 */
    private var pageLoadStartAt = 0L
    // ★★★ 3.14.157（用户 2026-10-07：「有的用户他的手机一直卡在这个位置。导致特别卡。
    //   有些机型他可能不会反馈数据。咱们能不能设置成这个权限最多获取5次 不要一直获取了」）：
    //   「后台定位（始终允许）」**自动申请的硬上限 = 5 次**，用完彻底不再自动问。
    //   治的正是两类机型：① 根本不弹这个框、也没有回调的机型（旧代码会无休止申请 + 刷日志 + 卡界面）；
    //   ② 用户在「仅使用期间允许」上反复拒绝的机型。计数**落盘**，跨重启累计，不会"重启一下又来 5 次"。
    private val BG_LOCATION_MAX_ASK = 5
    private val PREFS_RUNTIME = "qinl_runtime"          // 与 ActionFeedback / UpdateChecker 同一份
    private val K_BG_ASK = "bg_loc_ask_count"

    private var launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // ★ 2026-09-26 修正调用位置：setTheme 必须在 super.onCreate() **之前**，
        //   否则 Activity 的 window 已经按旧主题初始化，主题不生效
        //   （ThemeManager.applyBeforeCreate 自己的注释也是这么写的）。
        ThemeManager.applyBeforeCreate(this)
        super.onCreate(savedInstanceState)

        /* ★★★ 3.26.83（用户 2026-11-27「冷启动会先加载黑色主题然后切换到白色」）：
           窗口底色必须在**建 WebView 之前**就跟界面主题对齐。
           界面主题（🌙 按钮的 浅色/深色/跟随系统）存在 qinl_runtime/web_theme，
           由 WebBridge.setBars() 每次应用主题时写入；这里读的是**上一次生效值**。
           没有记录（首装 / 清数据）时跟随系统深浅 —— 与前端 applyTheme('system') 同口径。
           以前这里只看 ThemeManager 的原生 5 色主题，两套主题经常不一致 ⇒ 深色底上刷白。 */
        val webDark = webThemeIsDark()
        try {
            window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(
                    if (webDark) 0xFF080C14.toInt() else 0xFFF0F3F8.toInt()
                )
            )
        } catch (_: Throwable) {}

        /* ★★★ 3.26.79（群友 2026-11-26 方案1/3）：**边到边 + 透明系统栏**。
           目的：状态栏/导航栏不再被原生刷成一块纯色，网页的渐变和卡片可以铺到刘海下面，
           观感与「悬浮顶栏」一致。三件事必须一起做，少一件都会出问题：
             ① setDecorFitsSystemWindows(false) —— 内容延伸到系统栏下方；
             ② 系统栏颜色设透明 + 关掉 API29 的强制对比度 scrim —— 否则系统会自己刷半透明底；
             ③ 网页底部/顶部的安全区由 CSS 负责（MainActivity 把真实 inset 传成 --sat/--sab）。
           图标明暗跟界面主题走（3.26.83 起；setBars 每次换主题会再同步一次）。 */
        setupEdgeToEdge()

        // ★ 3.14.43：授权批次结束后，若前台定位已给、后台定位还没给，
        //   **单独**再发起 ACCESS_BACKGROUND_LOCATION（Android 10+ 规定它不能与其他权限同批，
        //   同批会被系统静默忽略 —— 见 maybeRequestBgLocation 注释）。
        launcher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            // ★★★ 3.14.153（152 的修正）：**权限结果回来后才拉蓝牙服务**。
            //   152 写成"缺权限直接不拉"，而全新装第一次打开**必然**缺权限
            //   ⇒ 服务一直起不来 ⇒ 用户看到的就是"打开什么都不能用 / 打不开"。
            //   正确顺序：先申请 → 用户允许 → 再拉服务；这里就是那个"再拉"的落点。
            //
            // ★★★ 3.14.157（用户：「手机一直卡在这个位置。导致特别卡…这个权限最多获取5次」）：
            //   **只有本轮权限"全部被允许"时才继续追问「后台定位（始终允许）」。**
            //   旧写法在这里**无条件**再调 `maybeRequestBgLocation()` —— 而用户一旦拒绝后台定位，
            //   这个回调会立刻再弹一次框 ⇒「拒绝 → 弹 → 拒绝 → 弹」**无限循环**：
            //   系统权限框被反复顶到前台（观感 = 卡在这个界面动不了），
            //   运行日志也被同一条「后台定位权限：申请「始终允许」」刷爆
            //   （用户截图为证：同一屏里连刷 6 行同一句，后面的普通日志全被挤掉了）。
            //   现在：本轮只要有任意一项没被允许 → **不再追问**（想开有手动入口，见设置页）。
            val allGranted = results.isNotEmpty() && results.values.all { it }
            if (allGranted) maybeRequestBgLocation()
            else AppLog.add("权限回调：本轮有权限未允许 → 不再追问「后台定位」（避免反复弹框把界面卡死）")
            try {
                if (com.qinl.car.pub.BleScanService.hasPermissions(this)) {
                    com.qinl.car.pub.BleScanService.start(this)
                    AppLog.add("权限回调：蓝牙权限已齐 → 拉起蓝牙守护服务")
                } else {
                    AppLog.add(
                        "权限回调：蓝牙权限仍未授齐 → 服务暂不启动" +
                            "（请到 系统设置 → 应用 → BYD 控车 → 权限 允许「附近的设备」）"
                    )
                    // ★ 3.15.39（用户 2026-10-10）：「取消 App 自弹的权限提示，只留系统权限框」——
                    //   原这里是一条 LENGTH_LONG 的「还未允许『附近的设备』权限…」Toast，长时间遮挡且无必要。
                    //   授权进度改由上面的 AppLog 记录。
                }
            } catch (t: Throwable) {
                AppLog.add("权限回调：拉起蓝牙服务异常 " + (t.message ?: t.javaClass.simpleName))
            }
        }

        // ★ 3.14.21（用户指令「把自动解锁权限放开」）：通知 / 附近的设备 / 定位 / 电池优化白名单
        //   四类权限改为**启动后自动一次要齐** —— 见文件末尾 autoGrantAutoUnlockPermissions()。
        //   旧代码只在这一处单独申请通知权限，现在统一收归那一个入口，顺序弹完。

        web = WebView(this).apply {
            /* ★ 3.26.79：初始底色跟主题走 —— 深色 #080C14 / 晨曦白 #F0F3F8。
               原来写死 0xFF0A0E14，浅色主题下打开瞬间会先闪一下深蓝，然后才被网页刷白。
               ★ 3.26.83：改用**界面主题**（web_theme）判定，与网页第一帧同色；
               原生 5 色主题只管原生设置页，不再拿来决定这里的底色。 */
            setBackgroundColor(if (webDark) 0xFF080C14.toInt() else 0xFFF0F3F8.toInt())
            layoutParams = android.widget.FrameLayout.LayoutParams(-1, -1)
        }
        setContentView(web)
        /* ★ 3.26.79：把真实系统栏高度喂给网页（CSS 变量 --sat / --sab）。
           为什么不只靠 CSS env()：Android WebView 对 env(safe-area-inset-*) 基本只报 0，
           硬编码 36px 在刘海机上又不够 —— 所以由原生量、网页用，env() 只当第一优先。 */
        bindSafeAreaInsets()
        // ★ 启动打点（2026-09-26）：崩溃时 CrashHandler 会把 AppLog 尾部一起写进崩溃记录，
        //   于是「走到哪一步崩的」一目了然 —— 启动即闪退这种问题靠这个定位。
        // ★ 3.26.83：补「进程起 +Xms」与生效的界面主题，冷启动慢时能直接定位到原生/网页哪一段。
        AppLog.add(
            "启动①：MainActivity 已创建，WebView 已装载" +
                "（进程起 +${AppLog.bootElapsedMs()}ms｜界面主题=" + (if (webDark) "深色" else "浅色") +
                "｜来源=" + (if (webThemePref().isEmpty()) "跟随系统" else "上次记录") + "）"
        )

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // 界面用 localStorage 存主题与行程采样
            // ★ 3.14.73（安全审计 run-1 加固项）：关掉 WebView 的 content:// 访问。
            //   界面只加载打包在 APK 里的 file:///android_asset 页面，从不导航到
            //   content:// —— 取图片是**原生侧** contentResolver 读的，与此开关无关。
            allowContentAccess = false
            // ⚠ allowFileAccess **故意保持 true**：审计把它判为「加固项、非漏洞」
            //   （没有任何低信任文档能进到这个 WebView，唯一可达文档就是包内 asset）。
            //   而实测与文档存在冲突：官方文档说 android_asset 不受此开关影响，
            //   但多份实践反馈表明关掉后 file:///android_asset 页面会加载不出来，
            //   且本 App minSdk=25（跨 API 30 前后行为不一致）。
            //   → 拿「界面可能白屏」去换一个零安全收益的开关，不划算。
            //   真要收这个口子，正解是改用 WebViewAssetLoader（https://appassets...），
            //   但那样 localStorage 的 origin 会从 file:// 变成 https://，
            //   主题与行程采样会丢一次 —— 留作后续单独一版做。
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_NO_CACHE   // 界面随包更新，别吃旧缓存
            textZoom = 100
        }
        // ⚠ file:// 页面之间跳转必须自己拦，否则点任何链接都会拉起系统浏览器
        web.webViewClient = object : WebViewClient() {
            /**
             * ★★★ 3.21.02（用户 2026-11-04，用户反馈「有问题，会死机」「软件卡死」「点不动」）：
             *   WebView 的**渲染进程**被系统回收 / 崩溃时，页面还留在屏幕上、JS 却全停了 ——
             *   表现就是「界面在、点什么都没反应」。原来没接这个回调：
             *     · 不处理 ⇒ 系统可能直接杀掉整个 App（闪退）；
             *     · 或 WebView 变成一具尸体，用户只能强杀重开。
             *   现在：移除并销毁这具 WebView，然后重建 Activity（localStorage 里的主题/采样都还在）。
             *   1 分钟内连续崩 3 次就不再重建（防止无限重开），改为明确提示用户。
             *   返回 true = 已自行处理，告诉系统别再插手。
             */
            override fun onRenderProcessGone(
                view: WebView?,
                detail: android.webkit.RenderProcessGoneDetail?,
            ): Boolean {
                val crashed = try { detail?.didCrash() ?: false } catch (_: Throwable) { false }
                AppLog.add("WebView 渲染进程${if (crashed) "崩溃" else "被系统回收"} → 准备重建界面")
                try { (view?.parent as? android.view.ViewGroup)?.removeView(view) } catch (_: Throwable) {}
                try { view?.destroy() } catch (_: Throwable) {}

                var rebuild = true
                try {
                    val sp = getSharedPreferences("qinl_runtime", android.content.Context.MODE_PRIVATE)
                    val now = System.currentTimeMillis()
                    val last = sp.getLong("webview_crash_at", 0L)
                    val within = last > 0 && now - last < 60_000L
                    val n = if (within) sp.getInt("webview_crash_n", 0) + 1 else 1
                    sp.edit().putInt("webview_crash_n", n).putLong("webview_crash_at", now).apply()
                    if (within && n >= 3) {
                        rebuild = false
                        AppLog.add("WebView 一分钟内第 $n 次崩溃 → 停止自动重建，提示用户手动重开")
                    }
                } catch (_: Throwable) {}

                if (rebuild) {
                    try { recreate() } catch (_: Throwable) {}
                } else {
                    try {
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "界面渲染连续出错，请退出后台重新打开本 App",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    } catch (_: Throwable) {}
                }
                return true
            }

            /* ★ 3.26.82：DOM 解析完（JS 开始跑）—— 量真实加载耗时，不是"我发起加载了"。 */
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (pageLoadStartAt > 0L) {
                    AppLog.add(
                        "启动③：页面 DOM 就绪，耗时 ${System.currentTimeMillis() - pageLoadStartAt}ms" +
                            "（进程起 +${AppLog.bootElapsedMs()}ms）"
                    )
                }
            }

            /* ★ 3.26.82：第一帧真的上屏了（用户看得见界面）—— 这才是"进入界面"的真实终点。 */
            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (pageLoadStartAt > 0L) {
                    AppLog.add(
                        "启动③：首帧已上屏，耗时 ${System.currentTimeMillis() - pageLoadStartAt}ms" +
                            "（进程起 +${AppLog.bootElapsedMs()}ms）"
                    )
                }
            }

            override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean {
                val u = url ?: return false
                if (u.startsWith("file://")) return false   // 包内页面之间跳转，交给 WebView 自己走
                // ★ 3.14.73（安全审计）：加 scheme 白名单 —— 原来任意字符串都会拉起外部
                //   Activity（file://、content://、intent:// 都能被顶出去）。
                //   当前界面**没有任何外链**，这里只是把口子收窄，不影响现有功能。
                val low = u.lowercase()
                if (!(low.startsWith("http://") || low.startsWith("https://") || low.startsWith("mailto:"))) {
                    AppLog.add("已拦截非 http(s)/mailto 跳转：" + u.take(40))
                    return true
                }
                try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u))) } catch (_: Throwable) {}
                return true
            }
        }
        web.webChromeClient = WebChromeClient()

        val b = WebBridge(this, web)
        bridge = b
        web.addJavascriptInterface(b, "AndroidBridge")
        AppLog.add("启动②：原生桥已就绪")

        pageLoadStartAt = System.currentTimeMillis()
        web.loadUrl("file:///android_asset/ui/index.html")
        AppLog.add("启动③：已发起页面加载（真实耗时见随后的「DOM 就绪 / 首帧已上屏」）")

        // 启动即拉起蓝牙守护（走近解锁依赖它）。
        // ★★★ 3.14.152（修「打开几秒就闪退」）：**先看权限，再决定拉不拉**。
        //   以前是无条件 startForegroundService → 服务进去必抛（缺 BLUETOOTH_*）→ stopSelf
        //   → onDestroy 排 2 秒自愈 → 再抛 …… 变成每 2 秒一轮的自杀循环；
        //   且每一轮都在走 startForegroundService，一旦某轮没能在 5 秒内进前台，
        //   系统就抛 "did not start in time" 把进程杀掉 —— 用户看到的就是「打开几秒自己闪退」。
        //   现在缺权限**不拉服务**（只提示去授权），从源头上没有这条循环。
        if (com.qinl.car.pub.BleScanService.hasPermissions(this)) {
            com.qinl.car.pub.BleScanService.start(this)
            AppLog.add("启动④：蓝牙守护服务已拉起 → onCreate 全部完成")
        } else {
            // ★★★ 3.14.153（152 的修正）：缺权限时**不在这里拉**（拉了也必被 stopSelf），
            //   改成等下面 700ms 的 autoGrantAutoUnlockPermissions() 弹系统权限框；
            //   用户在框里点「允许」→ MainActivity.launcher 的权限回调里立刻把服务拉起来。
            //   ⇒ "全新装第一次打开"这条正常路径就通了，不会再出现"服务永远起不来"。
            AppLog.add(
                "启动④：缺少蓝牙权限 → 先申请权限，用户允许后在权限回调里自动拉起服务（本次暂不拉，避免 2 秒自杀循环）"
            )
            // ★ 3.15.39（用户 2026-10-10）：移除启动时的权限提示 Toast（LENGTH_LONG 长时间遮挡）——
            //   只保留系统原生权限框（见下面 700ms 后的 autoGrantAutoUnlockPermissions()）；
            //   授权进度看上面的 AppLog。
        }

        // ★ 3.14.21（用户指令「把自动解锁权限放开」）：启动后自动把「走近自动解锁」依赖的
        //   全部权限一次要齐（通知 / 附近的设备 / 定位 / 电池优化白名单），
        //   不再需要用户跑到设置页去点「申请蓝牙权限」「申请电池白名单」。
        //   延后 700ms 等界面先渲染出来，免得授权框糊在启动那一帧上。
        web.postDelayed({
            if (!isFinishing && !isDestroyed) autoGrantAutoUnlockPermissions()
        }, 700)

        // ★★★ 3.16.71（用户 2026-10-21「CDM 不需要就去掉」）：CDM 关联框启动块已删除 ——
        //   实测 onDeviceAppeared 从未触发（车机长期在范围内、无状态跳变），收益为空，整条链路移除。

        // ★★★ 3.15.92（纯广播模式）：GATT 探针启动块已删除 —— 不再建探针连接。

        // ★★★ 2026-10-03：启动自动同步蓝牙钥匙已删除（登录直下发整条链路移除）。
        //   蓝牙钥匙唯一来源 = 扫码授权，不再在启动时用账号态去直查主域。

        // ★ 3.20.83：启动即按「隐藏最近任务卡片」开关落一遍（云备份恢复的开关系开机就生效，
        //   不必等首次切后台；避免「开关开着却还能在最近任务看到卡片」的窗口）。
        if (com.qinl.car.pub.IconSwitcher.isHideRecents(this)) setRecentsHidden(true)
    }

    private fun toastShort(s: String) {
        try {
            android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    /* ══════════════════════════════════════════════════════════════════════
       ★★★ 3.26.79（群友方案1/3）：边到边与安全区
       ══════════════════════════════════════════════════════════════════════ */

    /** 当前是不是浅色主题（晨曦白）。状态栏图标 / WebView 底色都按它分叉。 */
    /**
     * ★★★ 3.26.83：界面上次**实际生效**的明暗（"dark" / "light" / ""=还没记录）。
     * 由 WebBridge.setBars() 在每次 applyTheme 时写入，跟 🌙 按钮的选择完全一致。
     */
    private fun webThemePref(): String = try {
        getSharedPreferences(PREFS_RUNTIME, MODE_PRIVATE).getString("web_theme", "") ?: ""
    } catch (_: Throwable) {
        ""
    }

    /**
     * ★★★ 3.26.83：窗口 / WebView 的启动底色该用深还是浅。
     *
     * 判据顺序与前端 applyTheme() 完全一致：
     *   ① 上次记录（用户手动选过 / 上次按系统解析过）→ 直接用；
     *   ② 没有记录（首装、清数据）→ 跟随系统 uiMode。
     *
     * ⚠ 原生还有一套 5 色主题（ThemeManager，只管原生设置页），与界面的 浅色/深色/跟随系统
     *   是**两套独立设置**。拿原生主题定这里的底色就会"原生深、网页浅"，所以不掺和它。
     */
    private fun webThemeIsDark(): Boolean {
        when (webThemePref()) {
            "dark" -> return true
            "light" -> return false
        }
        return try {
            (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 窗口层：内容铺到系统栏下面 + 系统栏透明。
     *
     * ⚠ 三步缺一不可：
     *   · `setDecorFitsSystemWindows(false)`：不加这句，窗口仍然会把内容顶到状态栏下面，
     *     透明状态栏后面是一块空的黑底；
     *   · 系统栏颜色 = 透明：不设的话仍是主题默认的纯色，网页渐变被一条横带切断；
     *   · API 29+ 关掉 `isNavigationBarContrastEnforced`：系统默认会给透明导航栏叠一层
     *     半透明 scrim（三键导航尤其明显），看起来像一条灰带。
     */
    private fun setupEdgeToEdge() {
        try {
            val w = window
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w, false)
            @Suppress("DEPRECATION")
            w.statusBarColor = android.graphics.Color.TRANSPARENT
            @Suppress("DEPRECATION")
            w.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= 29) {
                w.isNavigationBarContrastEnforced = false
            }
            /* 刘海/挖孔：SHORT_EDGES ⇒ 允许内容铺进短边挖孔区（竖屏就是顶部）。
               API 28 才有这个常量，27 及以下没有挖孔概念，不用管。 */
            if (Build.VERSION.SDK_INT >= 28) {
                val lp = w.attributes
                lp.layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                w.attributes = lp
            }
            /* ★ 3.26.83：图标明暗跟**界面主题**走（不是原生 5 色主题）——
               窗口一出现就该是最终观感，网页 setBars 之后只是同值重刷一次。 */
            val light = !webThemeIsDark()
            val c = androidx.core.view.WindowInsetsControllerCompat(w, w.decorView)
            c.isAppearanceLightStatusBars = light
            c.isAppearanceLightNavigationBars = light
        } catch (_: Throwable) {
        }
    }

    /**
     * 把真实系统栏高度写成网页的 CSS 变量 `--sat` / `--sab`（单位 px = dp）。
     *
     * 为什么需要：Android WebView 对 `env(safe-area-inset-*)` 基本恒报 0，
     * 群里那份补丁用硬编码 36px 兜底 —— 刘海机（状态栏 40px+）会压到标题。
     * 这里量真实值，网页用 `max(env(...), var(--sat, 36px))`，env 有效时优先 env，
     * 无效时拿真实值，两个都拿不到才退回 36px。
     */
    private fun bindSafeAreaInsets() {
        val density = try { resources.displayMetrics.density } catch (_: Throwable) { 1f }
        var lastSat = -1
        var lastSab = -1
        fun push(topPx: Int, bottomPx: Int) {
            val sat = (topPx / density).toInt()
            val sab = (bottomPx / density).toInt()
            if (sat == lastSat && sab == lastSab) return
            lastSat = sat
            lastSab = sab
            try {
                web.evaluateJavascript(
                    "(function(){var s=document.documentElement.style;" +
                        "s.setProperty('--sat','" + sat + "px');" +
                        "s.setProperty('--sab','" + sab + "px');})()",
                    null
                )
            } catch (_: Throwable) {
            }
        }
        try {
            web.setOnApplyWindowInsetsListener { v, insets ->
                try {
                    val i = androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(insets, v)
                    push(
                        i.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars()).top,
                        i.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
                    )
                } catch (_: Throwable) {
                }
                insets
            }
        } catch (_: Throwable) {
        }
        /* 首帧：部分机型（尤其车机/模拟器）不会主动派发一次 inset，这里补一次。 */
        web.post {
            try {
                val i = androidx.core.view.ViewCompat.getRootWindowInsets(web)
                if (i != null) {
                    push(
                        i.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars()).top,
                        i.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
                    )
                } else {
                    web.requestApplyInsets()
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** ★ 3.14.19：把图片选择器的结果转给桥（长按车图换图用），其余交给系统默认处理 */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (bridge?.onActivityResult(requestCode, resultCode, data) == true) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    /** 供界面调用（WebBridge.requestBlePerm 里转发过来） */
    fun requestBlePermissions() {
        // ★★★ 3.16.71：**要哪些权限由 BleScanService 按场景给**（见 requiredPerms）：
        //   已绑定车机 ⇒ 只要「附近的设备」两条，**不再要定位**（纯直连不扫描）；
        //   未绑定（首次 / 换车 / 解绑后）⇒ 才要定位（扫广播认车必须它）。
        //   旧写法在这里把三条件死，导致绑好车的用户点了按钮还会被追问位置信息。
        val need = try {
            com.qinl.car.pub.BleScanService.missingPermissions(this)
        } catch (_: Throwable) { emptyList() }
        // ★ 3.14.157：用户**主动**点「申请蓝牙权限」→ 后台定位重置计数、重新给 5 次机会
        if (need.isEmpty()) maybeRequestBgLocation(manual = true) else launcher?.launch(need.toTypedArray())
    }

    /**
     * ★★★ 3.14.196（用户 2026-10-09：「**可以在 APP 里面让用户授予权限**」）：
     *   通知权限的**手动补授**入口 —— 设置 → 保活 →「通知权限」那枚按钮走这里。
     *
     *   为什么需要它：[autoGrantAutoUnlockPermissions] 只在**启动时**要一次，
     *   用户当时点了「拒绝」之后，全 App 再也没有地方能给；
     *   而 Android 13+ 缺这条权限时，解锁/锁车的通知会被**静默丢弃** ——
     *   息屏 / 锁屏上什么都看不到，用户只会觉得"解锁了却没反应"。
     *   这个入口就是那条补救路径。
     *
     *   已经给过的情形：直接跳本应用的**通知设置页**（顺手可以检查渠道有没有被手动关掉）。
     */
    fun requestNotifPermissions() {
        try {
            if (Build.VERSION.SDK_INT < 33) { openAppNotificationSettings(); return }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED
            ) {
                AppLog.add("通知权限：已授权 → 打开应用通知设置页（可检查渠道是否被关）")
                openAppNotificationSettings()
            } else {
                AppLog.add("通知权限：发起申请")
                launcher?.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
        } catch (t: Throwable) {
            AppLog.add("通知权限：申请异常 " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** 跳到本应用的通知设置页（用户在这里能放开「允许通知 / 锁屏通知」）。 */
    private fun openAppNotificationSettings() {
        try {
            startActivity(
                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Throwable) {
            // 个别老 ROM 没有这个 action ⇒ 退回应用详情页。
            try {
                startActivity(
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) {}
        }
    }

    /**
     * ★★★ 3.14.43（用户报「切后台/熄屏扫描压根不动作」根因②的运行时申请）：
     * 后台定位 = ACCESS_BACKGROUND_LOCATION（设置里显示为「始终允许」）。
     * 2026-09-22 去掉 neverForLocation 后，BLE 扫描结果受定位权限管辖：
     * Android 10+ 只有「始终允许」时，**App 在后台/熄屏下**的扫描结果才会投递；
     * 只有「仅使用期间允许」时，一进后台系统就把结果整个丢掉 —— 前台正常、后台装死。
     * ⚠ Android 10+ 规定这个权限**必须单独一批**请求（与其他权限同批会被系统静默忽略），
     *   所以它不能进上面的批量列表，只能等批量授权回调之后（或全部就绪时）单独再弹。
     */
    private fun maybeRequestBgLocation(manual: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        /* ★★★ 3.24.97（用户 2026-11-22「新版本还是扫不到我的信标」）：
           **12+ 不再按「有没有配 WiFi 场景」跳过。**
           3.21.61 起这里写的是「12+ 只服务 WiFi 停扫，没配场景就跳过」—— 成立的前提是
           Manifest 带 neverForLocation（BLE 扫描不算定位）。为了扫信标把那个 flag 拆了，
           12+ 的后台扫描重新归定位管辖：只有「始终允许」才收得到熄屏/后台的扫描结果。
           不申请 = 手机一锁屏就再也扫不到车，走近解锁变砖。
           ⚠ 仍然受 [BG_LOCATION_MAX_ASK] 次数限制，不会无限追问。 */
        // ★★★ 3.16.71：11 及以下，车机已绑定（纯直连不扫描）时这条权限没有作用，不必问。
        //   ★ 3.24.97：12+ 也不再跳过 —— 它现在同时服务 WiFi 名和 BLE 扫描（信标）。
        val bound = try {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim().isNotEmpty()
        } catch (_: Throwable) { false }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && bound) {
            if (manual) AppLog.add("后台定位权限：车机已绑定 + 纯直连不扫描 → 不需要定位权限，跳过申请")
            return
        }
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val bg = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine || bg) return

        // ★★★ 3.14.157（用户 2026-10-07）：「**这个权限最多获取5次 不要一直获取了**」。
        //   自动申请最多 BG_LOCATION_MAX_ASK 次，用完彻底不再问。治两类机型：
        //     · 有的机型**根本不弹**这个框、也没有回调 ⇒ 旧代码会无休止地申请 + 刷日志 + 卡界面；
        //     · 用户在「仅使用期间允许」上反复拒绝 ⇒ 也不该被无限追问。
        //   计数**落盘**（跨重启累计），不会"重启一次又来 5 次"。
        //   ⚠ 用户**主动**去设置页点「申请蓝牙权限」时（manual = true）→ **重置计数**、重新给 5 次机会
        //     —— 缺前置条件时必须留一条找回的路，别把人堵死。
        if (manual) setBgAskCount(0)
        val count = bgAskCount()
        if (count >= BG_LOCATION_MAX_ASK) {
            // 只在"刚好用满"那一次记一条，之后**完全静默**（否则这条说明自己也会变成刷屏源）
            if (count == BG_LOCATION_MAX_ASK) {
                setBgAskCount(count + 1)
                AppLog.add(
                    "后台定位权限：已自动申请 $BG_LOCATION_MAX_ASK 次仍未获得「始终允许」→ 停止自动申请。" +
                        "（不影响前台使用；要后台/熄屏自动解锁或 WiFi 停扫，请到 系统设置 → 应用 → BYD 控车 → " +
                        "权限 → 位置，选「始终允许」）"
                )
            }
            return
        }
        setBgAskCount(count + 1)
        /* ★★★ 3.21.64：Android 11+ 对 ACCESS_BACKGROUND_LOCATION **不再弹窗** ——
           requestPermissions 会立刻回 denied（系统只允许用户自己去设置页选）。
           所以 12+ 不调 launcher，只留一条带路径的日志；11 及以下照旧走弹窗。 */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AppLog.add(
                "后台定位权限：Android 12+ 需要手动改成「始终允许」才读得到 WiFi 名 —" +
                    "→ 系统设置 → 应用 → BYD 控车 → 权限 → 位置 → 始终允许" +
                    "（第 ${count + 1}/$BG_LOCATION_MAX_ASK 次提示，不跳系统页）"
            )
            return
        }
        AppLog.add(
            "后台定位权限：申请「始终允许」第 ${count + 1}/$BG_LOCATION_MAX_ASK 次" +
                "（后台/熄屏扫描的硬前提，Android 10+ 必须单独弹）"
        )
        try {
            launcher?.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        } catch (t: Throwable) {
            AppLog.add("后台定位权限：发起申请失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** ★ 3.14.157：「后台定位」已自动申请次数（落盘，跨重启累计；上限 = BG_LOCATION_MAX_ASK） */
    private fun bgAskCount(): Int = try {
        getSharedPreferences(PREFS_RUNTIME, MODE_PRIVATE).getInt(K_BG_ASK, 0)
    } catch (_: Throwable) {
        0
    }

    private fun setBgAskCount(n: Int) {
        try {
            getSharedPreferences(PREFS_RUNTIME, MODE_PRIVATE).edit().putInt(K_BG_ASK, n).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * ★ 3.14.21（用户指令「把自动解锁权限放开」）★★★
     *
     * 「走近自动解锁」要真正跑通，得同时具备四类权限，缺一样就白搭：
     *   ① 通知（Android 13+）           —— 解锁/锁车的结果通知与音效靠它，缺了通知被静默丢弃；
     *   ② 附近的设备 BLUETOOTH_SCAN     —— 扫车广播必需（Android 12+）；
     *   ③ 附近的设备 BLUETOOTH_CONNECT  —— 连车加签握手必需（Android 12+）；
     *   ④ 定位 ACCESS_FINE_LOCATION     —— Android 11 及以下扫 BLE 必需；车机正是 Android 10；
     *   ⑤ 电池优化白名单                 —— 不加的话锁屏几分钟后台就被系统清掉，靠近解锁直接失效。
     *
     * 以前 ①②③④ 要用户在设置页点「申请蓝牙权限」、⑤ 要再点「申请电池白名单」——
     * 车机上没人愿意点这些按钮。现在改成**启动就自动全要一遍**：
     *   · 已有权限的项不重复申请（收集到 need 里为空就直接返回），不会反复打扰；
     *   · 一次 RequestMultiplePermissions 把缺的几项连续弹完，用户只管一路「允许」；
     *   · 全程写 AppLog，装完在设置页日志里能核对到底哪一项没给。
     */
    private fun autoGrantAutoUnlockPermissions() {
        try {
            val need = ArrayList<String>()
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED
                ) need.add(Manifest.permission.BLUETOOTH_SCAN)
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED
                ) need.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            /* ★★★ 3.24.97（用户 2026-11-22「新版本还是扫不到我的信标」）：
               **Android 12+ 也必须无条件要定位。**
               3.21.61~3.24.96 这里写的是「12+ 只在配了 WiFi 场景时才要」，前提是
               Manifest 上带着 neverForLocation（BLE 扫描与定位脱钩）。
               现在为了能扫到信标，neverForLocation 已拆 ⇒ 12+ 的扫描重新归定位管辖，
               不授权不是"只丢信标"，是**连车机广播一个都收不到**，走近解锁整个失效。
               所以恢复成所有版本无条件要。 */
            val wifiSceneNeeded = try {
                com.qinl.car.pub.BgScene.wifi(this).any { it.usable }
            } catch (_: Throwable) {
                false
            }
            val wifiAnyMode = try {
                com.qinl.car.pub.wui.BleRuntime.bgWifiAny(this)
            } catch (_: Throwable) {
                false
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.ACCESS_FINE_LOCATION)
            /* ★★★ 3.21.63（更正 3.20.94 的错误认知）：
               `NEARBY_WIFI_DEVICES` **不能替代定位去读 SSID** —— 官方文档里它的适用清单只有
               「连接已知 SSID / 热点 / Wi-Fi Aware / P2P / RTT」，读取当前连接的名字不在其中；
               `WifiInfo#getSSID` 明确要求与 `getScanResults()` 同级的权限，而后者在 13+ 仍要
               ACCESS_FINE_LOCATION。所以这里**不再把它当成"读名字的门票"**，
               只在用户确实配了 WiFi 场景时随批量一起要（同属「附近的设备」组，无额外打扰），
               它的作用降级为诊断对照。 */
            if (wifiSceneNeeded && !wifiAnyMode && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, "android.permission.NEARBY_WIFI_DEVICES")
                != PackageManager.PERMISSION_GRANTED
            ) need.add("android.permission.NEARBY_WIFI_DEVICES")
            // ★★★ 3.16.86（用户 2026-10-22「计步唤醒进程」）：运动识别权限。
            //   只有它能让「计步器」在后台被系统投递（Android 10 / API 29 起是运行时权限）。
            //   不给也没关系 —— MotionGate 会自动退回「显著运动」传感器，功能不缺失、只是灵敏度低一档；
            //   所以这里**不单独弹窗、不打断流程**，混在这一次批量申请里一起要。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION)
                != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.ACTIVITY_RECOGNITION)
            if (need.isEmpty()) {
                AppLog.add("自动解锁权限：通知/蓝牙/定位 已全部就绪")
                // ★ 3.14.43：批量权限都齐了也不代表完事 —— 后台定位（始终允许）必须单独查、单独弹。
                maybeRequestBgLocation()
            } else {
                AppLog.add(
                    "自动解锁权限：自动申请 " + need.size + " 项 → " +
                        need.joinToString(",") { it.substringAfterLast('.') }
                )
                launcher?.launch(need.toTypedArray())
            }
        } catch (t: Throwable) {
            AppLog.add("自动解锁权限：申请异常 " + (t.message ?: t.javaClass.simpleName))
        }
        ensureBatteryWhitelist()
    }

    /**
     * ★ 3.14.21：电池优化白名单也改成**直接要**，去掉中间那层自绘确认框。
     *
     * 旧逻辑先弹一个「去设置 / 以后再说」的 AlertDialog，并把 prompted 标记写盘 ——
     * 用户点过一次「以后再说」就**再也不会问了**（车机上等于永久放弃后台保活）。
     * 现在：
     *   · 已在白名单 → 什么都不做；
     *   · 未加入     → 直接拉起系统授权页，没有中间确认；
     *   · 同一次启动最多弹一次（只存在内存里，不写盘）—— 这次没加成功，下次启动还会提醒，
     *     直到真正加进白名单为止。
     */
    private var batteryAsked = false

    /** ★ 3.14.152：界面是否在前台 —— 电池授权页只在前台时才自动跳（避免在后台把设置页顶到用户脸上）。 */
    private var uiResumed = false

    /**
     * ★★★ 3.14.155：上一次「回到前台」时看到的**权限缺失清单**（用于日志节流）。
     *
     * 每次 onResume 都查一遍 `missingPermissions()`，缺的一样就不重复写日志 ——
     * 否则用户来回切页会把「权限缺失」刷满整个运行日志。
     */
    private var lastMissingPermsKey = ""

    private fun ensureBatteryWhitelist() {
        if (batteryAsked) return
        try {
            if (KeepAliveHelper.isIgnoringBatteryOptimizations(this)) {
                AppLog.add("自动解锁权限：已在电池优化白名单")
                KeepAliveHelper.markBatteryPrompted(this)   // ★3.14.46：系统能查到 → 落标记
                return
            }
            // ★★★ 3.14.46（用户：「已经设置了无限制，每次打开还是会弹」）：
            //   小米 MIUI/HyperOS、华为、魅族等 ROM 上 `isIgnoringBatteryOptimizations()`
            //   **恒返回 false** —— 厂商自己的省电策略与 AOSP 的 Doze 白名单是两套东西，
            //   系统不做同步（社区一致结论：无代码解）。所以判据不能只信系统查询。
            //   ⇒ 只要**引导过一次就落盘**，之后不再自动弹，避免每次开 App 都被拽去设置页。
            //     设置页的「申请电池白名单」按钮保留，用户想重开随时能点。
            if (KeepAliveHelper.batteryPrompted(this)) {
                batteryAsked = true
                AppLog.add(
                    "自动解锁权限：电池白名单已引导过（国产 ROM 查询不可信，不再自动弹；" +
                        "设置页可手动重开）"
                )
                return
            }
            batteryAsked = true
            // ★★★ 3.14.152（修「打开几秒自己就跳走 / 像闪退」）：
            //   原来这里是**同步 startActivity**，而它由启动后 700ms 的
            //   autoGrantAutoUnlockPermissions() 末尾直接调用 —— 于是启动 0.7 秒内
            //   「系统权限框 + 系统设置页」挤在一起连轴弹，
            //   用户观感就是「App 刚打开自己就没了」（设备日志 08:57:49 实证：
            //   权限申请与「直接拉起系统授权页」发生在同一秒）。
            //   现在：① 延后 12 秒，等权限框先处理完；
            //        ② 只在本界面**仍在前台**时才跳；
            //        ③ 没跳成**不落 prompted 标记** → 下次启动还会提醒，功能不退化。
            web.postDelayed({
                if (uiResumed && !isFinishing && !isDestroyed) {
                    KeepAliveHelper.markBatteryPrompted(this)   // ★3.14.46：真正跳了才落盘
                    AppLog.add("自动解锁权限：不在电池优化白名单 → 延后拉起系统授权页（仅此一次）")
                    KeepAliveHelper.requestIgnoreBatteryOptimizations(this)
                } else {
                    AppLog.add("自动解锁权限：界面不在前台 → 跳过自动弹电池授权页（设置页「申请电池白名单」可手动补）")
                }
            }, 12_000)
        } catch (t: Throwable) {
            AppLog.add("电池白名单授权异常 " + (t.message ?: t.javaClass.simpleName))
        }
    }

    override fun onResume() {
        super.onResume()
        uiResumed = true   // ★ 3.14.152：电池授权页的自动跳转只在前台时执行（见 ensureBatteryWhitelist）

        // ★ 2026-12-02 P2：回到前台，若处于"中间地带"且冷却已过，拉一次车位刷新距离。
        //   调度器内部 60s 冷却 + WiFi抑制/采到车门禁，不会频繁拉；界面不在不推。
        try {
            com.qinl.car.pub.LocationScheduler.pull(com.qinl.car.pub.LocationScheduler.R_FOREGROUND)
        } catch (_: Throwable) {}

        /* ★★★ 3.24.48（用户 2026-11-19「只有 APP 在前台的时候小爱才唤不醒」）：
           界面在前台时，把无障碍那个 1×1 覆盖层摘掉 —— 前台本身就有最高优先级，
           覆盖层在这里没有收益，却可能是干扰系统级语音助手的那一个窗口。 */
        try { com.qinl.car.pub.keepalive.KeepAliveA11yService.setUiForeground(true) } catch (_: Throwable) {}

        // ★★★ 3.14.155（用户 2026-10-07：「改了之后现在 APP 为什么连接不到蓝牙呀」）：
        //   **把「权限齐了就补拉蓝牙服务」补成每次回到前台都兜底一次**。
        //
        //   根因（这是 152 自己引入的回归，别怪权限）：
        //     151 时代缺权限时靠 BleScanService.onDestroy 的「2 秒后复活」循环兜底 ——
        //     用户在权限框里一点「允许」，**下一轮循环（≤2 秒）就把服务正常拉起来了**，
        //     所以体感是「授权后马上就能连车」。
        //     152 为修闪退把这个循环砍掉（缺权限不排自愈），**却没有补上等价的自愈路径**：
        //     153 只在 launcher（系统权限框的回调）里补拉一次，覆盖不到这两条现实路径 ——
        //       · 用户是去「系统设置 → 应用 → 权限」里手动开的权限（不走权限框回调）；
        //       · 权限框被系统置为「不再询问」，或用户先拒绝、过后才去设置里改。
        //     ⇒ 结果就是「权限明明给过了，蓝牙还是连不上」。
        //
        //   修法：改成**事件驱动**的兜底（不是定时循环，不耗电）——
        //     权限齐 + 服务没在跑 → 拉一次；start() 本身幂等，重复调无害。
        //     权限缺 → 只记一条（按缺失清单节流），方便用户上传日志后一眼定位。
        try {
            // ★★★ 3.21.21（用户 2026-11-04「拔掉充电后很久都没连上」）：
            //   **回到前台先重判一次停采条件**，再去补拉服务。
            //
            //   现场（diag-20261104-203510）：20:13:03 手机插着电 → 「充电时停采」把服务真停了。
            //   用户拔线后 `ACTION_POWER_DISCONNECTED` **没送到**（小米 Android 16，日志里
            //   一条 ChargeReceiver 记录都没有），于是只剩 15 分钟一次的兜底复核；
            //   20:28:03 那次复核时还在充电 ⇒ 又推后 10 分钟。
            //   20:34:22 用户手动打开 App 回到前台 —— 这里补拉服务时被 bg_paused 直接挡回去，
            //   **前台这个最可靠的"用户就在手机边"信号完全没被用来重判停采**。
            //
            //   AutoPause.sync 是实时重算（chargePauseActive = 开关 && 当前在充电），
            //   条件真解除了它会把服务拉起来；仍该停就什么都不做。幂等、无副作用。
            try { com.qinl.car.pub.AutoPause.sync(this, "回到前台") } catch (_: Throwable) {}
            val missing = com.qinl.car.pub.BleScanService.missingPermissions(this)
            if (missing.isEmpty()) {
                lastMissingPermsKey = ""
                if (!com.qinl.car.pub.BleScanService.isRunning) {
                    com.qinl.car.pub.BleScanService.start(this)
                    AppLog.add("回到前台：蓝牙权限已就绪、但服务没在跑 → 已补拉蓝牙守护服务")
                }
            } else {
                val key = missing.joinToString(",") { it.substringAfterLast('.') }
                if (key != lastMissingPermsKey) {
                    lastMissingPermsKey = key
                    AppLog.add(
                        "回到前台：蓝牙仍缺权限 [$key] → 蓝牙与自动解锁不可用。" +
                            "请到「系统设置 → 应用 → BYD 控车 → 权限」允许「附近的设备」与「位置」"
                    )
                }
            }
        } catch (t: Throwable) {
            AppLog.add("回到前台补拉蓝牙服务异常 " + (t.message ?: t.javaClass.simpleName))
        }

        // ★★★ 3.16.71：回到前台再试一次 CDM 关联的整块已删除（CDM 链路整体移除）。

        // ★★★ 3.26.65（用户 2026-11-26「信标未扫出，一按开始扫描就有信号」）：
        //   系统把 BLE 扫描静默掐掉时没有回调，界面还显示「扫描中」，只有“多久没收到帧”是真的。
        //   回前台 = 用户就在手机边 ⇒ 8 秒无帧就立刻重建，不等 90 秒看门狗 / 5 分钟低频档。
        try { com.qinl.car.pub.InCarProbe.onAppForeground("回到前台") } catch (_: Throwable) {}

        /* ★★★ 3.26.154（用户 2026-12-07「自动签到功能没有自己签到」）：
           自动签到以前只挂在蓝牙服务心跳上（服务 onStartCommand，每 60s 一拍）——
           用户没做后台保活、或把「后台采集总开关」关了，服务根本起不来，
           心跳一拍都没有，那一天就永远不会签到；打开 App 也补不上。
           这里加一条**不依赖服务**的前台入口：回到前台就查一次（今天已签/退避中都会自己跳过）。 */
        try { com.qinl.car.pub.sign.SignInClient.onForeground(this) } catch (_: Throwable) {}

        bridge?.attachBleLog()
        web.postDelayed({
            // ★★★ 3.14.155：回到前台顺手查一次更新（内部 24 小时节流 —— 开关 App 再勤也不会
            //   反复去打作者服务器）。若这次是**点更新通知进来的**，改成强制检查（绕过节流），
            //   保证用户点了通知就一定能看到更新弹层，而不是"点了没反应"。
            try {
                if (intent?.getBooleanExtra("openUpdate", false) == true) {
                    intent.removeExtra("openUpdate")   // 只处理一次，别在后续 onResume 里重复弹
                    AppLog.add("从更新通知进入 → 立即检查更新（跳过 24 小时节流）")
                    bridge?.checkUpdateNow()
                } else {
                    bridge?.autoCheckUpdate()
                }
            } catch (t: Throwable) {
                AppLog.add("检查更新异常 " + (t.message ?: t.javaClass.simpleName))
            }
            bridge?.pushBleState()
            // ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP 保活状态。
            //   如果说他的保活没做到位，就提醒他自己去做保活」）：
            //   点**保活通知**进来 → 直接落到「设置」页（保活区就在那儿）。
            //   旧版点通知**完全没有反应**（通知连 contentIntent 都没有），
            //   用户只能自己翻菜单找、或者干脆来问作者。
            try {
                if (intent?.getBooleanExtra("openKeepAlive", false) == true) {
                    intent.removeExtra("openKeepAlive")   // 只处理一次，别在后续 onResume 里重复切页
                    AppLog.add("从保活通知进入 → 直接打开设置页的保活区")
                    web.evaluateJavascript(
                        "(function(){try{var b=document.querySelector('.nav-item[data-page=\"settings\"]');" +
                            "if(b)b.click();}catch(e){}})();", null
                    )
                }
            } catch (_: Throwable) {
            }
            // ★★★ 3.14.71（用户 2026-10-01：「APP 后台待了一段时间，切回前台获取不到
            //   车况，一直停在 20 分钟前」）：
            //   以前 onResume 只推蓝牙状态和主题，**车况一发都不补** —— 而界面那边的
            //   5 秒定时器在后台被系统冻结（日志实证：07:22:08→07:42:17 零云请求），
            //   回前台时它只会让下一发去撞 224 熔断窗口，于是界面永远停在上一次成功的数据上。
            //   现在回前台显式**强制补一发**（旁路熔断窗口，见 WebBridge.statusResume）。
            bridge?.statusResume()
            web.evaluateJavascript("window.Q&&window.Q.onTheme&&window.Q.onTheme();", null)
        }, 400)
    }

    override fun onPause() {
        uiResumed = false   // ★ 3.14.152：离开前台后，电池授权页的延迟跳转不再执行
        // ★ 3.24.48：退到后台（含锁屏）⇒ 无障碍覆盖层挂回去，保活强度不降
        try { com.qinl.car.pub.keepalive.KeepAliveA11yService.setUiForeground(false) } catch (_: Throwable) {}
        // ★ 3.16.x 耗电修复：无条件 detach —— WebView 已 pause，diagMode 期间继续推
        //   onBleState 也是白推（采样由原生 scopeAddPoint 落盘不丢，回前台 onResume
        //   重新 attach + 补推，示波器波形照常完整）。
        bridge?.detachBleLog()
        super.onPause()
    }

    /**
     * ★★★ 3.20.81（用户）：「隐藏最近任务卡片」改为运行时处理。
     *
     * 开启后，用户**一切到后台**（按 Home / 多任务 / 通知跳去别的 App / 锁屏）就把自己从多任务
     * 列表移除 —— 卡片不再出现、也无法从最近任务划掉（正好堵住「划掉后保活拉不起来」）。
     *
     * 为什么不用 3.20.80 的 excludeFromRecents 隐藏 alias：
     *   ① 切换 alias 会禁用当前运行的组件 → 点开开关 App 直接关闭；
     *   ② 部分 ROM 切到隐藏入口后报告 launcherCount=0 → [IconSwitcher.sync] 回退把开关重置成关
     *      → 于是「切后台依旧有卡片」。
     *
     * ★ 3.20.83（用户「隐藏最近任务卡片开启后划到主界面黑屏」）：用 AppTask.setExcludeFromRecents 隐藏，
     *   不再 finishAndRemoveTask（那个会在上滑回桌面的过场里抽走任务快照 → MIUI/HyperOS/ColorOS 黑屏）。
     *   本方法只改任务在「最近任务」里的可见性，**不结束 Activity、不杀进程、不动前台保活服务**，
     *   因此既隐藏了卡片、又不会黑屏；hide=false 时恢复可见（支持开关双向即时生效）。
     */
    private fun setRecentsHidden(hide: Boolean) {
        try {
            val am = getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            for (t in am.appTasks) t.setExcludeFromRecents(hide)
        } catch (_: Throwable) {
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isChangingConfigurations) return
        try {
            // ★ 3.20.82：系统选择器（选音效/选图/选图标）是独立 activity，拉起时会触发本回调；
            //   选择器打开期间 bridge?.isPicking()==true，跳过（避免把选文件途中打断）。
            // ★ 3.20.83：隐藏=写入 excludeFromRecents=true（不结束任务）；未隐藏=写入 false（恢复可见，开关可双向即时生效）。
            val hide = com.qinl.car.pub.IconSwitcher.isHideRecents(this) && bridge?.isPicking() != true
            setRecentsHidden(hide)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        bridge?.detachBleLog()
        bridge?.destroy()
        try {
            web.removeJavascriptInterface("AndroidBridge")
            web.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    /** 返回键：界面在非首页时先回首页，首页时退到后台（不退出，保住后台服务） */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        /* ★★★ 3.23.84（模拟器实测：设置页按返回键 → 直接退到桌面，像被杀了）
           返回键的"关哪一层"逻辑整体搬进 app.js 的 `Q.backLayer()`：
             · 二次确认框（id=cfmSheet，不以 sheet 开头，原来通配匹配不到）
             · 普通弹层（[id^=sheet]）
             · 设置页（不在底栏四格里，nav-item.active 留着上一个标签）
             · 其它非首页标签 → 回首页
           原生这边只做一件事：返回 '0' 才真的退后台（保活服务继续跑）。
           集中在一处的好处：以后新增弹层只要进 backLayer 的名单，不用再改 Kotlin。 */
        web.evaluateJavascript(
            "(function(){try{if(window.Q&&window.Q.backLayer){return window.Q.backLayer();}}catch(e){}" +
                "return '0';})();"
        ) { r ->
                if (r == null || !r.contains("1")) {
                // ★ 3.20.81：开启「隐藏最近任务卡片」时，退回后台同样要把任务从多任务列表移除，
                //   否则按返回键退到后台仍会留在最近任务里、与「隐藏」开关矛盾。
                //   onUserLeaveHint 只在用户手势离开时触发，按返回键走的是这里，所以要单独处理。
                // ★ 3.20.82：选择器打开时（bridge?.isPicking()）不在此移除任务，避免把选文件途中打断。
                // ★ 3.20.83：隐藏=写入 excludeFromRecents=true（不结束任务，避免黑屏）；未隐藏=写入 false（恢复可见）。
                //   无论哪种都 moveTaskToBack 退到后台、保留进程与保活服务。
                if (com.qinl.car.pub.IconSwitcher.isHideRecents(this) && bridge?.isPicking() != true) {
                    setRecentsHidden(true)
                } else {
                    setRecentsHidden(false)
                }
                moveTaskToBack(true)
            }
        }
    }
}
