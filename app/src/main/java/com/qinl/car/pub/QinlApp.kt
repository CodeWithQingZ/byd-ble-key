package com.qinl.car.pub

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * 应用入口。
 *
 * ⚠ CredentialManager.init() 必须放在这里，不能只放在 MainActivity 里。
 *   原因（"点设置闪退"的真凶）：Android 在内存不足杀掉进程后，用户从最近任务切回来时，
 *   系统会**直接重建任务栈顶的 Activity**——如果栈顶是某个 Activity，
 *   MainActivity.onCreate() 根本不会执行，于是 CredentialManager 的 lateinit prefs
 *   从未初始化，设置页第一行 get() 就抛 UninitializedPropertyAccessException 直接闪退。
 *   放在 Application 里才能保证任何入口进来时都已就绪。
 */
class QinlApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        // 版本号供日志使用（AppLog 里不能直接用 BuildConfig：AGP 8 默认关闭 buildConfig）
        try {
            @Suppress("DEPRECATION")
            AppLog.appVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "未知"
        } catch (_: Throwable) {
        }
        // ★★★ 3.14.156（用户 2026-10-07：「他自动拉起 会判定为APP闪退。然后一直弹窗
        //   去掉闪退检测。去掉闪退弹窗。」）：**删掉所有面向用户的"上次崩溃过"提示**
        //   —— 原先这里有一条 `AppLog.add("⚠ 上次运行崩溃过…")` + 一个 Toast。
        //
        //   ★ 为什么之前会"一直弹"：`crash.log` 是**累积写、从不清**的（只要历史上崩过一次就永远非空），
        //     而每次**冷启动**都会走到这里；服务被看门狗闹钟 / CDM 自动拉起时进程会重建，
        //     `QinlApp.onCreate` 于是又跑一遍 ⇒ 观感就是"自动拉起一次、弹一次窗"，
        //     并且被误读成"App 又闪退了"。
        //
        //   现在的做法：**读还是读**（把栈注入 `AppLog.lastCrash`，让「导出日志」与「上传日志」
        //   仍然带得上崩溃栈 —— 那是真出问题时唯一查得动的东西），但**一个字都不提示**。
        try {
            val c = CrashHandler.lastCrash(this)
            if (c.isNotBlank()) AppLog.lastCrash = c
        } catch (_: Throwable) {
        }
        try {
            CredentialManager.init(this)
        } catch (e: Throwable) {
            // Keystore 初始化失败也要让 App 起来，否则连看崩溃日志的机会都没有
            e.printStackTrace()
        }
        // ★★★ 3.15.82：高级设置的参数门面。越早 init 越好 —— 各模块的常量 getter
        //   任何时刻都可能被读，ctx 未就绪时 getter 会静默回落默认值（不会崩）。
        try {
            AdvancedConfig.init(this)
        } catch (_: Throwable) {
        }
        // ★ 2026-09-29 本地化：日志**不再上云**（服务器 /applog 端点没了），
        //   改成按天写进 App 私有目录 filesDir/logs/，界面上可以翻、可以整段复制。
        //   用户要日志是为了排障，能力保留、落点换成本机。
        try {
            LogUploader.start(this)
        } catch (_: Throwable) {
        }
        // ★★★ 3.14.66（用户：「我巴法云关空调关不掉，不知道是后台设置没启动还是怎么的」）：
        //   小爱语音的 MQTT 原来**只在 BleScanService.onCreate 里起** —— 蓝牙守护没跑起来
        //   （用户关了蓝牙 / 保活没拉到服务）时，MQTT 压根没连，小爱喊了也没人听。
        //   这里在 Application 里也起一次（start() 幂等，已在跑就直接返回），
        //   让"小爱控车"不依赖蓝牙守护是否在岗。
        try {
            com.qinl.car.pub.cloud.BemfaMqtt.start(this)
        } catch (_: Throwable) {
        }
        // ★ 2026-09-26：把 Context 交给设备指纹模块。
        // ★★★ 3.14.74：**并在这里立刻生成一次**（get() 幂等：有缓存就直接返回）。
        //   为什么必须在这里主动调：全库以前**只有这一句 attach()、从没人调过 get()**，
        //   于是指纹永远是空 → 每条登录请求都带 imeiMD5=000…0 → 云端判异常设备 → code=2。
        //   放在启动时生成，一是让「设置 → 导出日志」的诊断能显示「设备指纹 ✅」，
        //   二是保证任何入口（含从最近任务切回、后台服务先起）都有指纹可用。
        try {
            DeviceFingerprint.attach(this)
            DeviceFingerprint.get()
        } catch (_: Throwable) {
        }
        // ★ 3.14.2（用户要求：APK 里不要内置蓝牙底数据）：**不再写入任何内置钥匙**。
        //   这里改成一次性清理历史内置/污染数据 —— 旧版 seedDefaults 写进去的假 KA、
        //   3.14.0 组装出的坏 spVehiclieBtDKs 等。清完由「登录直连」自动重新备料。
        //   必须放在 CredentialManager.init 之后（依赖它的 prefs）。
        try {
            com.qinl.car.pub.bluetooth.BydBleKeyManager.purgeLegacyBuiltinData(this)
        } catch (e: Throwable) {
            e.printStackTrace()
        }
        // ★★★ 3.14.78（用户：「蓝牙也彻底废了」的**真凶**）：启动即把白盒加密通道拉起来。
        //
        //   为什么会废（日志铁证 phone-logs/phone-20261001.log 16:07:23）：
        //     `钥匙同步：✗ 通道未就绪：`   ← initErr 是空的 ⇒ **WatchChan.init() 从来没被调过**
        //
        //   ★ 2026-10-03 建 / 3.15.13 改：白盒通道仍是 **DK 钥匙链路**的唯一前置 ——
        //     `BydBleKeyManager` 组装 spVehiclieBtDKs 时必走
        //       `WatchChan.b(json, "", DEVICE_OFFICIAL)`  ← 通道未就绪就抛「通道未就绪：」
        //       ⇒ 组装件建不出来 ⇒ realBleKeyReady() 恒 false ⇒ 认证帧车机回 2bd8（拒绝）。
        //     ⚠ 3.15.13（用户「去掉扫码授权」）：**扫码链路已删除**，主链路改为 legacy 直连
        //       （它不用这条通道）；但老用户本机已存的 DK 钥匙仍走它 ⇒ init 照旧保留
        //       （纯本地、幂等、零成本，去掉反而会让那批用户的 DK 链路失效）。
        //     （原「登录直下发 / BleKeyServerSync」已删，不再是这条链的一部分。）
        //
        //   init() 是**纯本地**的：读 assets/byd/predata_tables.json + wb_keys.json，
        //   再加载 libwbsk_crypto_tool.so —— 不联网、不涉及任何服务器，幂等（已就绪直接返回）。
        //   必须放在 CredentialManager.init 之后（rebuild 路径依赖它的 prefs），也必须在
        //   BydBleKeyManager 相关逻辑之前。
        try {
            com.qinl.car.pub.cloud.WatchChan.init(this)
            AppLog.add(
                "启动⓪：白盒加密通道 " +
                    (if (com.qinl.car.pub.cloud.WatchChan.isReady) "已就绪（蓝牙钥匙可正常重建）"
                    else "初始化失败 → " + com.qinl.car.pub.cloud.WatchChan.lastError)
            )
        } catch (e: Throwable) {
            AppLog.add("启动⓪：白盒加密通道初始化异常 " + (e.message ?: e.javaClass.simpleName))
        }
        // ★ 启动打点（2026-09-26）：见 MainActivity 里的 ①②③④ 与 CrashHandler。
        AppLog.add("启动⓪：Application 就绪 v" + AppLog.appVersion)

        // ★★★ 3.14.174（用户：「部分用户反馈后台保活不住，华为用户居多」）：
        //   **机型 + 保活体检**。单独一行、**不与上面那行合并** —— 上面「Application 就绪 v…」
        //   是既有的版本号判据（分析脚本按它抓版本），一个字符都不动。
        //
        //   这一行回答三个定位时必须先知道的问题：什么手机 / 有没有加电池白名单 /
        //   蓝牙权限给没给。没有它，「保活不住」就只能靠猜。
        //
        //   ⚠ 华为 / 荣耀「应用启动管理」的三个开关（允许自启动 / 关联启动 / 后台活动）
        //     **没有公开 API 可以查询** —— 用户那三下点没点，代码层面判定不了，
        //     所以这里只记「我们查得到的」，界面上的引导必须另做（见 KeepAliveHelper）。
        try {
            val av = "Android " + android.os.Build.VERSION.RELEASE +
                " (API " + android.os.Build.VERSION.SDK_INT + ")"
            AppLog.add(
                "启动⓪：保活体检｜机型=" + AppLog.deviceModel() + "｜" + av +
                    "｜电池白名单=" + if (KeepAliveHelper.isBatteryOk(this)) "是" else "否" +
                    "｜省电模式=" + if (KeepAliveHelper.isPowerSaveMode(this)) "开" else "关" +
                    "｜蓝牙权限=" + if (BleScanService.hasPermissions(this)) "有" else "缺"
            )
        } catch (_: Throwable) {
        }

        // ★★★ 2026-09-29 本地化：启动时的「凭据上传服务器 + 从服务器拉钥匙」两步
        //   （BleKeySync.syncUp / pullIfMissing）**整体删除** —— 服务器没了，
        //   凭据只存在本机加密存储里，钥匙用「登录直连」备料（详见 BydLoginKeyFetch），
        //   都不经过第三方机器。
        //   所以这里不再起那个后台线程：启动更快，也不会因为连不上服务器而卡住。
        //
        //   （原位置保留这行打点，方便对照日志看出这条链路真的被拿掉了）
        AppLog.add("启动⓪：本地化模式，无服务器依赖")

        // ★★★ 3.14.149（实机铁证：公版「划掉后台就没反应」）：
        //   **进程被任何原因拉起时，必须把蓝牙守护服务一起拉回来。**
        //
        //   证据（用户车机 02:00:00:00:00:20，3.14.148）：
        //     20:12:11 本方法跑了（连打 4 行「启动⓪」），但**服务没起** ——
        //     之后 64 秒零日志（连每秒一条的「靠近诊断」都停），直到 20:13:15
        //     用户手动打开 App（走 MainActivity 的「启动④」）才恢复。
        //     更早一次：20:11:04 → 20:11:56 静默 52 秒，同样是手动打开才恢复。
        //
        //   根因：BleScanService 的**唯一**拉起点是 MainActivity.onCreate 的「启动④」，
        //     进程被后台拉起（START_STICKY 重试 / CDM bind / 系统组件）时不走 Activity，
        //     ⇒ 服务永远不恢复 ⇒ 划掉后台后蓝牙认证、靠近解锁全部停摆。
        //
        //   放在 Application 里还能顺手兜住另一种情况：服务实例在、扫描协程死了
        //   （0.5s 判定循环就跑在扫描协程里）—— start() 幂等，已在跑时不会叠。
        //
        //   ⚠ Android 12+ 在后台调 startForegroundService 可能被拒；start() 已捕获并落日志，
        //     最坏情况退回现状，不会更糟。
        try {
            // ★★★ 3.14.153（152 的修正）：**有权限才拉**。
            //   缺权限时 startForegroundService 必然失败 → 服务立刻 stopSelf，没有任何收益，
            //   反而会被自愈闹钟反复叫起来（用户日志实证：48 秒里第 1~4 次连轴转）。
            //   权限是"等人授权"的状态 ⇒ 这里不拉，等 MainActivity 的权限回调补拉一次。
            if (BleScanService.hasPermissions(this)) {
                BleScanService.start(this)
            } else {
                AppLog.add("QinlApp：缺少蓝牙权限 → 暂不拉起蓝牙守护服务（授权后由 MainActivity 权限回调补拉）")
            }
        } catch (_: Throwable) {
        }

        // ★★★ 3.15.1（用户 2026-10-09）：「3 APP 在前台。不用判断运动状态。长扫描。」
        //   运动门控（[BleScanService.maybeEnterSleep]）需要一个「App 在不在前台」的读数：
        //   用户正开着界面看的时候绝不能把扫描停掉（否则界面显示"已停扫描"、点啥都没反应）。
        //
        //   为什么放 Application 而不是 MainActivity：
        //     · 其它 Activity（如 KeepAliveFixActivity）也会进前台，只盯 MainActivity 会漏；
        //     · 进程被后台拉起、Activity 根本没起来时，这里**不会**被设成 true（这正是我们要的）。
        //   用 onActivityStarted/Stopped 计数而不是 Resumed/Paused —— 后者会被权限框、
        //   对话框、下拉通知栏误触发成"已退到后台"。
        try {
            registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
                private var started = 0
                override fun onActivityStarted(activity: Activity) {
                    started++
                    appInForeground = true
                }
                override fun onActivityStopped(activity: Activity) {
                    started--
                    if (started <= 0) { started = 0; appInForeground = false }
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        } catch (_: Throwable) {
        }
    }

    companion object {
        /**
         * ★★★ 3.15.1：App 是否在前台（有任意 Activity 处于 started）。
         *
         * 只有 [BleScanService.maybeEnterSleep] 读它 —— 前台时**一律不按运动停扫描**。
         */
        @Volatile
        var appInForeground = false
    }
}
