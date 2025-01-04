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
    // ★★★ 3.14.157（用户 2026-10-07：「有的用户他的手机一直卡在这个位置。导致特别卡。
    //   有些机型他可能不会反馈数据。咱们能不能设置成这个权限最多获取5次 不要一直获取了」）：
    //   「后台定位（始终允许）」**自动申请的硬上限 = 5 次**，用完彻底不再自动问。
    //   治的正是两类机型：① 根本不弹这个框、也没有回调的机型（旧代码会无休止申请 + 刷日志 + 卡界面）；
    //   ② 用户在「仅使用期间允许」上反复拒绝的机型。计数**落盘**，跨重启累计，不会"重启一下又来 5 次"。
    private val BG_LOCATION_MAX_ASK = 5
    private val PREFS_RUNTIME = "qinl_runtime"          // 与 ActionFeedback / UpdateChecker 同一份
    private val K_BG_ASK = "bg_loc_ask_count"

    private var launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>? = null

    /**
     * ★★★ 3.14.141（用户：「做一版 CDM 和 GATT 的版本」）：CDM 关联的系统选择框。
     *   用 ActivityResultLauncher 而不是 startIntentSenderForResult，是为了不占用
     *   onActivityResult（那条链路已被 WebBridge 的图片选择器占了）。
     */
    private var cdmPickLauncher: androidx.activity.result.ActivityResultLauncher<
        androidx.activity.result.IntentSenderRequest>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // ★ 2026-09-26 修正调用位置：setTheme 必须在 super.onCreate() **之前**，
        //   否则 Activity 的 window 已经按旧主题初始化，主题不生效
        //   （ThemeManager.applyBeforeCreate 自己的注释也是这么写的）。
        ThemeManager.applyBeforeCreate(this)
        super.onCreate(savedInstanceState)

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
            // ★★★ 3.14.196：权限回调回来 ⇒ 让运动门控**重挂一次传感器**。
            //   刚拿到的 ACTIVITY_RECOGNITION 能立刻把"计步器（灵敏档）"接上，
            //   否则要等下次服务重建才生效 —— 用户点了「允许」却感觉毫无变化。
            try { com.qinl.car.pub.MotionGate.refresh(this) } catch (_: Throwable) {}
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

        // ★★★ 3.14.141：CDM 关联选择框的 launcher（见字段注释）。
        cdmPickLauncher = registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { r ->
            CarCompanion.onPickerResult(this, r.resultCode, r.data)
        }
        CarCompanion.senderLauncher = { sender ->
            try {
                cdmPickLauncher?.launch(
                    androidx.activity.result.IntentSenderRequest.Builder(sender).build()
                )
            } catch (t: Throwable) {
                AppLog.add("CDM：弹关联框失败 " + (t.message ?: t.javaClass.simpleName))
            }
        }

        // ★ 3.14.21（用户指令「把自动解锁权限放开」）：通知 / 附近的设备 / 定位 / 电池优化白名单
        //   四类权限改为**启动后自动一次要齐** —— 见文件末尾 autoGrantAutoUnlockPermissions()。
        //   旧代码只在这一处单独申请通知权限，现在统一收归那一个入口，顺序弹完。

        web = WebView(this).apply {
            setBackgroundColor(0xFF0A0E14.toInt())
            layoutParams = android.widget.FrameLayout.LayoutParams(-1, -1)
        }
        setContentView(web)
        // ★ 启动打点（2026-09-26）：崩溃时 CrashHandler 会把 AppLog 尾部一起写进崩溃记录，
        //   于是「走到哪一步崩的」一目了然 —— 启动即闪退这种问题靠这个定位。
        AppLog.add("启动①：MainActivity 已创建，WebView 已装载")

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
        AppLog.add("启动②：原生桥已注入")

        web.loadUrl("file:///android_asset/ui/index.html")
        AppLog.add("启动③：界面 index.html 已加载")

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

        // ★★★ 3.14.141（CDM 探针）：权限框弹完后，再弹「关联车机」——系统对话框不能叠着弹。
        //   关联成功一次即永久生效：之后由**系统**替我们盯着车机 MAC，
        //   车机一进范围就把 App 唤醒（划掉后台、息屏都算）。
        web.postDelayed({
            if (!isFinishing && !isDestroyed) ensureCompanion()
        }, 3500)

        // ★★★ 3.14.141（GATT 探针）：App 起来后也主动尝试启动一次。
        //   另一处启动点在 BleScanService 扫到车机时（那里才拿得到 MAC），两处都是幂等的。
        web.postDelayed({
            if (!isFinishing && !isDestroyed) {
                // ★ 3.14.193：用户打开 App = 要用车 ⇒ 先退出省电休眠（只在休眠中才动作）。
                //   不加这句的话，休眠期间打开 App 会看到一个"永远没有信号"的界面。
                try { com.qinl.car.pub.BleScanService.requestWake("打开 App") } catch (_: Throwable) {}
                GattProbe.ensureStarted(this)
            }
        }, 6000)

        // ★★★ 2026-10-03：启动自动同步蓝牙钥匙已删除（登录直下发整条链路移除）。
        //   蓝牙钥匙唯一来源 = 扫码授权，不再在启动时用账号态去直查主域。
    }

    /**
     * ★★★ 3.14.141（用户：「做一版 CDM 和 GATT 的版本」）★★★
     *
     * 确保 CDM（配套设备）通道就绪。这是 Google 官方给「车机 / 手表」这类外部设备场景的
     * **唯一**后台存活正道（3.14.44 引入 → 3.14.132 瘦身删掉 → 本版恢复）。
     *
     *   · 官方《Restrictions on starting a foreground service from the background》豁免清单：
     *       "Your app uses the Companion Device Manager and declares the
     *        REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND permission ...
     *        Whenever possible, use REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND."
     *   · AOSP CompanionDeviceService 注释：
     *       "The app will be kept alive for as long as the device is nearby.
     *        If the app is not running at the time device gets connected, the app will be woken up."
     *
     * 三步走：已关联 → 只补一次观察注册；未关联 → 弹一次系统对话框让用户选中车机。幂等，重复调用无副作用。
     *
     * ⚠ 本版 CDM 只做「观测 + 唤醒」，**不参与任何判定**（按用户「先不加判断」的要求）。
     */
    fun ensureCompanion(force: Boolean = false) {
        try {
            if (!CarCompanion.isSupported(this)) {
                AppLog.add("CDM：本机系统不支持配套设备管理（Android 8+ 才有）")
                return
            }
            if (!CarCompanion.canObserve()) {
                AppLog.add("CDM：系统低于 Android 13，没有配套设备观察能力")
                return
            }
            val mac = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
            if (mac.isNotEmpty() && CarCompanion.isAssociated(this, mac)) {
                // 已关联：只需要确保观察注册还在（系统重启 / 用户撤销后可能丢）
                CarCompanion.startObserving(this, mac)
                return
            }
            // ★★★ 3.14.169：门控从「弹过就算」改成「**关联成功了才算**」+ 失败 3 次停手。
            //   原来 `associate()` 一进来就落 asked_once ⇒ 用户第一次在**家/办公室**打开 App
            //   （车不在旁边、系统选择框里一个设备都没有，只能取消）⇒ 那次机会**一次性用光**
            //   ⇒ "系统后台常驻（划掉后台也能被唤醒）"**永久开不成**。这是用户 2026-10-07
            //   亲自指出来的真缺陷。
            //   `canAutoAsk` = 没成功过 && 失败次数 < 3。`force=true` 可无视闸门 —— 但当前**界面
            //   没有 CDM 手动入口**，force 只保留给将来；真正的"重试"靠 onResume 回到前台自动再试。
            if (!force && !CarCompanion.canAutoAsk(this)) {
                AppLog.add(
                    "CDM：跳过自动弹框（" +
                        (if (CarCompanion.everAsked(this)) "已关联成功过"
                        else "已失败 ${CarCompanion.failCount(this)} 次，不再自动弹") + "）"
                )
                return
            }
            // ★★★ 3.14.169：**附近没有车就不弹** —— 否则选择框里一个设备都没有，白用一次机会。
            //   （车机连着、或扫描发现表里有新鲜样本 ⇒ 认为车在附近。）
            if (!force && !com.qinl.car.pub.BleScanService.hasNearbyCar()) {
                AppLog.add("CDM：附近暂无车机（选择框里会没得选）→ 本次不弹框，等车在附近时再弹")
                return
            }
            AppLog.add(
                "CDM：尚未关联车机" +
                    (if (mac.isEmpty()) "（车机 MAC 还没拿到，先连一次车）" else "（$mac）") +
                    "，弹系统对话框请求关联"
            )
            CarCompanion.associate(
                this,
                { m ->
                    AppLog.add("CDM：关联完成 → 系统开始替我们盯车机进出（$m）")
                    try {
                        android.widget.Toast.makeText(
                            this, "已关联车机：系统开始替我们盯它进出", android.widget.Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Throwable) {}
                },
                { err -> AppLog.add("CDM：关联未完成 → $err") }
            )
        } catch (t: Throwable) {
            AppLog.add("CDM：ensureCompanion 异常 " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * ★★★ 3.15.78（用户 2026-10-11）：「CDM 能不能检查，做个（状态）检查的按钮也可以。」
     *
     *   设置页「系统级唤醒（CDM）」→「检查 / 关联」按钮的后端：
     *     · [companionDiagnose]：只读，把 CDM 的真实状态铺出来（见 [CarCompanion.diagnose]）；
     *     · [companionAssociateManual]：**手动重来**入口 —— 自动弹框失败满 3 次就永久停手
     *       （[CarCompanion.canAutoAsk]），用户再也等不到框；这里清零失败计数后强制弹一次，
     *       并**先让路断连**：车机被我们连着时是不发广播的，系统关联框必然为空
     *       （2026-10-11 20:30 用户截图的空框就是这么来的）。
     */
    fun companionDiagnose(): String = try {
        CarCompanion.diagnose(this)
    } catch (t: Throwable) {
        "诊断异常：" + (t.message ?: t.javaClass.simpleName)
    }

    fun companionAssociateManual() {
        try {
            if (!CarCompanion.isSupported(this)) {
                toastShort("本机系统不支持配套设备管理（需 Android 8+）"); return
            }
            if (!CarCompanion.canObserve()) {
                toastShort("系统低于 Android 13，不能后台唤醒"); return
            }
            // ① 解死锁：把「失败满 3 次」的闸门清零 —— 否则本次会被 canAutoAsk 挡掉。
            CarCompanion.resetFails(this)
            // ② 让路：车机被连着 = 不广播 = 系统框空 ⇒ 先断连并压住重连，给它足够时间去广播。
            //   ★ 3.15.79（用户：「扫描不到任何东西」）：55s → 150s。系统框的扫描列表**填充本身就要
            //     几秒到几十秒**，再叠加用户找设备/点选的时间；原来 55s 太短，往往**还没列出来就让路
            //     结束、连接被续回来**（车机一被连上又停播，框里刚出现的东西也会消失）。
            val _pauseMs = AdvancedConfig.long("cdm.pauseMs")
            GattProbe.pauseFor(this, _pauseMs)
            AppLog.add("CDM：手动关联 → 已断开车机让路 ${_pauseMs / 1000}s，弹出系统选择框")
            toastShort("已断开车机让路，请在系统框里选车机（列表要等几秒才刷出来）")
            // ③ 兜底：无论用户选了 / 取消 / 划掉，最多 180 秒后一定恢复连接（别让车一直断着）。
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            val resume = Runnable {
                GattProbe.resumeNow()
                try { GattProbe.ensureStarted(this) } catch (_: Throwable) {}
            }
            h.postDelayed(resume, _pauseMs + 30_000L)
            CarCompanion.associate(
                this,
                { m ->
                    h.removeCallbacks(resume)
                    AppLog.add("CDM：手动关联成功 → 系统开始替我们盯车机进出（$m）")
                    toastShort("已关联：系统开始替我们盯车机进出")
                    resume.run()
                },
                { err ->
                    h.removeCallbacks(resume)
                    AppLog.add("CDM：手动关联未完成 → $err")
                    resume.run()
                }
            )
        } catch (t: Throwable) {
            AppLog.add("CDM：companionAssociateManual 异常 " + (t.message ?: t.javaClass.simpleName))
            toastShort("发起关联失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun toastShort(s: String) {
        try {
            android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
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
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.BLUETOOTH_SCAN)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.ACCESS_FINE_LOCATION)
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
     * ★★★ 3.14.196（用户 2026-10-09：「**运动检测要灵敏**」）：
     *   「运动识别」权限的手动补授入口。
     *
     *   Android 10+ 的**计步器**（运动检测的灵敏档）要 ACTIVITY_RECOGNITION；
     *   授予之后**当场**重挂传感器（见 [launcher] 回调里的 `MotionGate.refresh`）
     *   ⇒ 用户不用重开 App 就能看到灵敏度上去。
     */
    fun requestMotionPermissions() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION)
                == PackageManager.PERMISSION_GRANTED
            ) {
                AppLog.add("运动识别权限：已授权（当前运动源=" + com.qinl.car.pub.MotionGate.modeLabel() + "）")
                return
            }
            AppLog.add("运动识别权限：发起申请（计步器 = 运动检测灵敏档）")
            launcher?.launch(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION))
        } catch (t: Throwable) {
            AppLog.add("运动识别权限：申请异常 " + (t.message ?: t.javaClass.simpleName))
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
                        "（不影响前台使用；要后台/熄屏自动解锁，请到 系统设置 → 应用 → BYD 控车 → " +
                        "权限 → 位置，选「始终允许」）"
                )
            }
            return
        }
        setBgAskCount(count + 1)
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
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.ACCESS_FINE_LOCATION)
            // ★★★ 3.14.196（用户 2026-10-09：「运动检测要灵敏」）：
            //   计步器（运动灵敏档）在 Android 10+ 要 ACTIVITY_RECOGNITION，一并要上。
            //   ⚠ 它**不是功能前提** —— 没给就退回显著运动兜底（见 MotionGate），
            //     只是灵敏度降一档，所以失败也不影响其它权限。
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
            //   「系统权限框 + 3.5 秒的 CDM 关联框 + 系统设置页」挤在一起连轴弹，
            //   用户观感就是「App 刚打开自己就没了」（设备日志 08:57:49 实证：
            //   权限申请与「直接拉起系统授权页」发生在同一秒）。
            //   现在：① 延后 12 秒，等权限框 / CDM 框先处理完；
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

        // ★★★ 3.14.169：**回到前台也试一次 CDM 关联**。
        //   原来只在 onCreate 试一次 ⇒ 用户装完 App 在家打开（车不在旁边、系统选择框里
        //   一个设备都没有、只能取消）就把机会用光了。而现在**用户"走到车边"那一刻的
        //   典型动作就是重新打开/切回 App** —— 那正是选择框里能列出车机的时机。
        //   幂等：ensureCompanion 内部会把"已关联 / 已成功过 / 失败满 3 次 / 附近没车"
        //   全部直接 return，所以这里多调不会有副作用，也不会骚扰。
        try {
            web.postDelayed({
                if (!isFinishing && !isDestroyed) ensureCompanion()
            }, 1200)
        } catch (_: Throwable) {
        }

        bridge?.attachBleLog()
        web.postDelayed({
            // ★★★ 3.14.155：回到前台顺手查一次更新（内部 24 小时节流 —— 开关 App 再勤也不会
            //   反复去打作者服务器）。若这次是**点更新通知进来的**，改成强制检查（绕过节流），
            //   保证用户点了通知就一定能看到更新弹层，而不是"点了没反应"。
            try {
                if (intent?.getBooleanExtra("openUpdate", false) == true) {
                    intent.removeExtra("openUpdate")   // 只处理一次，别在后续 onResume 里重复弹
                    AppLog.add("从更新通知进入 → 立即检查更新（绕过 24 小时节流）")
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
        bridge?.detachBleLog()
        super.onPause()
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
        web.evaluateJavascript(
            "(function(){var a=document.querySelector('.nav-item.active');" +
                "if(a&&a.dataset.page!=='home'){document.querySelector('.nav-item[data-page=\"home\"]').click();return '1';}" +
                "var s=document.getElementById('sheetQr');if(s&&!s.hidden){s.hidden=true;return '1';}return '0';})();"
        ) { r ->
            if (r == null || !r.contains("1")) {
                moveTaskToBack(true)
            }
        }
    }
}
