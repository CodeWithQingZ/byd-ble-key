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

    private val LBL_MEM = "启动⓪·内存：系统回收 onTrimMemory="
    private val LBL_PROC = "启动⓪·进程：本机第 "

    /** ★★★ 3.21.34：“进程卡顿”核对之二 —— 系统内存回收等级。
     *
     *   进程被 lowmemorykiller 杀掉之前，系统几乎一定会先来 onTrimMemory。
     *   记下等级与时刻，就能分辨“内存压力被杀”与“厂商/用户清理” ——
     *   3.21.32 现场没有这条信息，只能看到进程反复冷启动。
     *
     *   ⚠ 限频 60 秒，且仅记 TRIM_MEMORY_RUNNING_LOW（15）以上的等级 ——
     *     onTrimMemory 可能连续回调，每条都记会把日志刷没。
     */
    @Volatile private var lastTrimLogAt = 0L

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        try {
            if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
            val now = System.currentTimeMillis()
            if (now - lastTrimLogAt < 60_000L) return
            lastTrimLogAt = now
            val note = when (level) {
                android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
                android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "（临界，随时可能被杀）"
                else -> "（偏低）"
            }
            AppLog.add(LBL_MEM + level + note)
            /* ★★★ 3.23.47：内存压力 = 被 lowmemorykiller 干掉的前奏，趁还能跑把现场落盘。
               （见 [DeathSnapshot]：只留最后一次，覆盖写，下次冷启动并入日志后即删。） */
            try { DeathSnapshot.save(this, "内存回收 onTrimMemory=$level$note") } catch (_: Throwable) {}
        } catch (_: Throwable) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        appContext = this
        CrashHandler.install(this)
        // ★★★ 3.21.03：主线程卡顿看门狗 —— 卡住超过 2.5 秒就把主线程调用栈写进日志，
        //   下次「界面不刷新、点不动」时不用再猜，导出诊断日志直接看卡在哪个方法。
        try { MainThreadWatchdog.start() } catch (_: Throwable) {}

        /* ★★★ 3.22.23：保活记账 —— 区分「被冻」/「深睡」/「被杀」。
           放在 Application 里：任何入口（服务/界面/广播）拉起进程时都会先结算上一次空档，
           漏一拍就等于丢一次证据（被杀的那次尤其只能靠这条补记）。 */
        try { FreezeWatch.init(this) } catch (_: Throwable) {}

        // 版本号供日志使用（AppLog 里不能直接用 BuildConfig：AGP 8 默认关闭 buildConfig）
        /* ★★★ 3.21.37（用户 2026-11-06）：
         *   「更新日志不内置固定死，每次打开 APP 拉一下」「Q&A 也放服务器」
         *   「每天早上 6 点、晚上 7 点，定时检查一次服务器更新」。
         *   · 文档：每次进程起来拉一次（失败不清缓存，前端按状态显示"故障"或"上次的内容"）；
         *   · 闹钟：这里兜一次（装机后第一次打开就把两颗钟排上），重启后由 BootReceiver 再排。 */
        try { DocsStore.refreshAll(this, "启动", 10 * 60_000L) } catch (_: Throwable) {}
        try { DailyCheckReceiver.schedule(this) } catch (_: Throwable) {}
        /* ★★★ 3.22.04：**这一句必须挪到 CredentialManager.init() 之后**，见下方。
           3.21.83 起它写在这里（init 之前），于是每次冷启动 `plans()` 读到的永远是空表 ——
           `CredentialManager.get()` 在 prefs 未初始化时静默返回默认值 ""，
           ⇒ schedule() 每一轮都打「备车：没有待执行的计划 → 不排闹钟」，
           ⇒ **备车定时从 3.21.83 到今天一次都没真正排上过闹钟**。
           诊断包 diag-20261110-133537 / 134141 两包的日志第一行就是这条，且它出现在
           「启动⓪：加密通道 已就绪」「Application 就绪」**之前** —— 顺序即铁证。
           用户原话「后台预约没启动」，根因就在这里，与云端、与权限都无关。 */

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
        // ★★★ 3.26.69：车况/微动标定（本机学习）。越早 init 越好 —— CarStateGate 在
        //   BLE 回调里随时可能读标定值，未 init 时返回"未标定"，自动走原硬编码口径。
        try {
            CabinCalib.init(this)
        } catch (_: Throwable) {
        }
        // ★★★ 3.22.04：一键备车 —— 进程每次起来都按当前计划重排一次闹钟。
        //   AlarmManager 的闹钟在**重启 / 强杀**后会丢，这里与 BootReceiver 两处兜底；
        //   没有计划时 schedule() 自己会记一行「不排闹钟」并返回，代价可以忽略。
        //   ⚠ 位置有讲究：必须在 `CredentialManager.init()` 之后（见文件顶部那段说明），
        //     否则 `plans()` 恒为空，备车永远排不上闹钟。
        try { CarPrep.schedule(this) } catch (_: Throwable) {}
        // ★★★ 3.20.65：桌面入口自愈。图标切换靠 activity-alias 的启用状态，
        //   一旦三个别名全被禁用，这个包在桌面上就**彻底没有入口**（用户连 App 都找不到）。
        //   只在真正异常（0 个 / 多个启用）时才动手，正常状态下是纯读，一次 PackageManager 查询。
        //   ★★★ 3.26.83（用户 2026-11-27「冷启动太慢」）：挪到后台线程 ——
        //   它要查 6 个 alias 的启用态（每次都是 PackageManager 的 Binder 调用）+ 读自定义图标文件，
        //   全是**跟首帧无关**的活；放主线程就是白白拖慢 Activity 创建。
        //   自愈晚 100ms 执行没有任何后果（桌面图标不受影响）。
        try {
            val app = this
            Thread({
                try { com.qinl.car.pub.IconSwitcher.selfHeal(app) } catch (_: Throwable) {}
            }, "icon-selfheal").start()
        } catch (_: Throwable) {
        }
        // ★★★ 3.20.66（用户 2026-10-30）：「每次 APP 清除数据或者卸载重装，都先从这个里面
        //   扫一下配置」。先看 /sdcard/Download/qinl-car-conf.json。
        //   ★ 3.20.67 改判据（用户：「app 首次安装第一次启动自动读取备份」）：
        //     不再是"加密库里没认过车"，而是 **本机第一次启动**（prefs 没有 conf_first_boot_at）——
        //     清数据 / 卸载重装 prefs 清零 ⇒ 下次启动立刻自动读取；正常跑过的机器不会再读。
        //   后台线程：要读文件 + 解密写回，不能卡启动。
        try {
            val app = this
            Thread({
                try { com.qinl.car.pub.cloud.ConfFile.autoRestore(app) } catch (_: Throwable) {}
                /* ★★★ 3.21.38（用户 2026-11-06「授权了文件管理，卸载之后配置还是不可以恢复」）：
                   上次没恢复成功（当时没权限 / 文件还没同步过来 / 读取出错）时再来一次。
                   3.21.24 之前这种情况会被当成"真的没有备份"写死 done，之后再授权也不重试。 */
                try { com.qinl.car.pub.cloud.ConfFile.retryIfPending(app) } catch (_: Throwable) {}
                /* ★ 3.21.38：从 3.21.37 及更早升级上来的机器，Android/media 那份还不存在。
                   这里补建一次，否则"升级后没改任何设置就卸载"仍然会丢。 */
                try { com.qinl.car.pub.cloud.ConfFile.ensureMediaCopy(app) } catch (_: Throwable) {}
            }, "conf-restore").start()
        } catch (_: Throwable) {
        }
        // ★★★ 3.20.11：云控「结果确认」的 Context + WatchCloud 会话上下文。
        //   云控队列（CloudCmdQueue）本身不持有 Context，而确认要写台账、要拉车况，
        //   所以在这里登记一次 —— 锁屏卡 / 通知按钮那条路径（MainActivity 都没起来）
        //   也能正常做确认。
        try {
            CloudAckConfirm.attach(this)
        } catch (_: Throwable) {
        }
        // ★ 3.16.x：蓝牙手表算法自检（回归哨兵，原设计「装好第一件事」缺的挂载点在此补上）。
        //   失败仅 Log.w 一条带返回值；成功不打日志（别刷屏）。
        try {
            val wq = com.qinl.car.pub.bluetooth.WatchBleCrypto.selfTest()
            if (wq != null) android.util.Log.w("QinlApp", "WatchBleCrypto.selfTest FAIL: " + wq)
        } catch (_: Throwable) {
        }
        // ★★★ 3.21.76（用户 2026-11-09）：「取消日志自动上传，取消日志自动保存，
        //   清理用户手机上历史的日志…只保留导出诊断日志」。
        //   ⇒ 这里现在**只做清理**：把历代版本攒在 filesDir/logs/ 下的 app-*.txt 全删掉
        //     （旧版按天写、保留 7 天，重度用户能攒到几十 MB）。
        //     本版起日志只存在 AppLog 的内存数组里，退出即清。
        try {
            LogUploader.start(this)
        } catch (_: Throwable) {
        }
        // ★ 3.20.51（用户）：「连接特定 WiFi 停止后台扫描」+「定时启停后台扫描」。
        //   判定在 BleRuntime（bgPaused 追加 WiFi/时段条件），这里是**状态翻转的执行者**：
        //   ① 进程起来先校准一次（兜底：进程死了期间条件变化的，回来时扳正）；
        //   ② WiFi 网络 available/lost 回调里再校准（连上名单 SSID → 停；断开 → 恢复）。
        //   ⚠ onAvailable 时 transportInfo 里的 SSID 可能还没就绪，延 3 秒再判；
        //     onLost 不需要 SSID，立刻判。
        try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            if (cm != null) {
                val req = android.net.NetworkRequest.Builder()
                    .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                cm.registerNetworkCallback(req, object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) {
                        /* ★★★ 3.26.73（用户「WiFi 抑制停启不灵敏」）：
                           原来只等 3 秒判一次。刚连上 WiFi 时 SSID / RSSI 经常还没就绪，
                           那一次判完是"没连上"就再没有第二次机会（要等能力变化或 2 分钟轮询）。
                           现在 1.2 秒 + 5 秒各判一次，第二次覆盖系统慢半拍的情况。 */
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            try { com.qinl.car.pub.wui.BleRuntime.invalidateWifiCache() } catch (_: Throwable) {}
                            try { AutoPause.sync(applicationContext, "WiFi 连上") } catch (_: Throwable) {}
                            try {
                                WifiRelock.onWifiAvailable(applicationContext)
                            } catch (_: Throwable) {
                            }
                        }, 1200L)
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            try { com.qinl.car.pub.wui.BleRuntime.invalidateWifiCache() } catch (_: Throwable) {}
                            try { AutoPause.sync(applicationContext, "WiFi 连上·复核") } catch (_: Throwable) {}
                        }, 5_000L)
                    }

                    override fun onLost(network: android.net.Network) {
                        try { com.qinl.car.pub.wui.BleRuntime.invalidateWifiCache() } catch (_: Throwable) {}
                        try { AutoPause.sync(applicationContext, "WiFi 断开") } catch (_: Throwable) {}
                        // ★ 2026-12-02 P0：WiFi 抑制解除 → 拉一次车位（恢复采集前校验圆心）
                        AppLog.add("[位置] WiFi 断开→触发车位刷新")
                        try {
                            com.qinl.car.pub.LocationScheduler.pull(com.qinl.car.pub.LocationScheduler.R_WIFI_RESUME)
                        } catch (_: Throwable) {}
                    }

                    /**
                     * ★★★ 3.20.63（用户 2026-10-29 23:42「Wifi启停加入信号值判定」）：
                     * 停扫现在还要看**信号值** —— 而信号是渐变量，没有"连上/断开"这种事件。
                     * 人从客厅走到楼道，WiFi 还连着、SSID 没变，只有 RSSI 从 -55 掉到 -78；
                     * 没有这条回调，就得等下一次网络事件才会重判 ⇒ 走出来这一路后台一直是停的。
                     * 所以这里在能力变化（含 RSSI 更新）时也校准一次。
                     * ⚠ 节流（★ 3.26.73：20 秒 → **5 秒**）。20 秒太长：人已经走出 WiFi 覆盖、
                     *   信号从 -60 掉到 -85，判定最多要等 20 秒才重算，体感就是"抑制不灵敏"。
                     *   5 秒只读一次 prefs + 系统能力，开销可忽略；网络事件本身仍是即时的。
                     */
                    private val lastCapSyncAt = java.util.concurrent.atomic.AtomicLong(0L)

                    override fun onCapabilitiesChanged(
                        network: android.net.Network,
                        caps: android.net.NetworkCapabilities
                    ) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val prev = lastCapSyncAt.get()
                        if (now - prev < 5_000L) return
                        if (!lastCapSyncAt.compareAndSet(prev, now)) return
                        // ★ 3.21.61：RSSI 变了 ⇒ 缓存必须作废，否则 10 秒 TTL 内判的是旧信号
                        try { com.qinl.car.pub.wui.BleRuntime.invalidateWifiCache() } catch (_: Throwable) {}
                        // ★ v1087：这是"人走开→信号掉→抑制解除"最常走的路径（WiFi 还连着，不触发 onLost）。
                        //   原来这里只 sync 恢复采集、没有拉车位，用户就看到"抑制停了却没重新拉位置"。
                        //   用配置意图翻转判断"刚解除"（避免每次信号抖动都拉），只在停→开的那一刻拉一次。
                        val wasPaused = try { AutoPause.wasPaused(applicationContext) } catch (_: Throwable) { false }
                        try { AutoPause.sync(applicationContext, "WiFi 信号变化") } catch (_: Throwable) {}
                        val stillPaused = try { AutoPause.wasPaused(applicationContext) } catch (_: Throwable) { false }
                        if (wasPaused && !stillPaused) {
                            AppLog.add("[位置] WiFi 信号弱化→抑制解除，触发车位刷新")
                            try {
                                com.qinl.car.pub.LocationScheduler.pull(
                                    com.qinl.car.pub.LocationScheduler.R_WIFI_RESUME)
                            } catch (_: Throwable) {}
                        }
                    }
                })
            }
        } catch (_: Throwable) {
        }
        // ★★★ 3.26.141+：网络恢复（WiFi / 蜂窝，从无网到有网）主动取一趟车况落盘，
        //   让桌面卡片在无网→有网后第一时间跟上。逻辑全在独立的 BriefAutoSync.kt，这里只挂一行。
        try { com.qinl.car.pub.BriefAutoSync.installNetworkObserver(this) } catch (_: Throwable) {}
        // ★★★ 3.26.141+：桌面卡片取数的独立精确闹钟（对齐官方 WIDGET_ALARM_NOTIFY）。
        //   每次进程起来都补排一拍（幂等），不依赖 BleScanService 心跳 —— 后者在休眠态 +
        //   MIUI 保活下会整段缺失（诊断包 2121：50 分钟零心跳 → 快照「从未自动刷新过」）。
        try { com.qinl.car.pub.BriefSyncAlarm.schedule(this) } catch (_: Throwable) {}
        try {
            AutoPause.sync(this, "进程启动校准")
        } catch (_: Throwable) {
        }
        // ★ 3.20.72：进程被杀期间若刚好处于 WiFi 停扫，复核闹钟可能随进程一起没了。
        //   每次进程起来都补一道（幂等，仅当 WiFi 仍在停扫才排），保证「走出 WiFi 覆盖区
        //   → 后台扫描恢复」这条恢复路径不中断；否则只能等用户重新打开 App 才有反应。
        try {
            if (com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(this)) {
                com.qinl.car.pub.AutoPause.scheduleWifiRecheck(this)
            }
        } catch (_: Throwable) {
        }
        // ★★★ 3.20.68（用户 2026-10-30「把运动检测给放出来」）：
        //   停扫期间进程被任何原因拉起来（复核广播 / 闹钟 / 用户开 App），都**顺手重新武装**
        //   显著运动监听 —— `TriggerEventListener` 的注册活在进程里，进程一旦被杀就没了，
        //   所以每个进程启动点都得补一次，否则"人走到车旁能醒"只在进程恰好活着时成立。
        //   （内部自带判断：没在停扫就直接返回，正常使用零影响。）
        try {
            MotionWake.armIfPaused(this)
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
                "启动⓪：加密通道 " +
                    (if (com.qinl.car.pub.cloud.WatchChan.isReady) "已就绪（蓝牙钥匙可正常重建）"
                    else "初始化失败 → " + com.qinl.car.pub.cloud.WatchChan.lastError)
            )
        } catch (e: Throwable) {
            AppLog.add("启动⓪：加密通道初始化异常 " + (e.message ?: e.javaClass.simpleName))
        }
        // ★ 启动打点（2026-09-26）：见 MainActivity 里的 ①②③④ 与 CrashHandler。
        /* ★★★ 3.23.47：把**上一个进程的死前现场**并入日志（读完即删）。
           必须放在「Application 就绪」之前 —— 那次死亡的时间线要排在本进程启动之前，
           位置对了，导出诊断时一眼看得出"上一段活到哪、最后在干什么"。
           ⚠ 前置条件：AdvancedConfig 已 init（tail 要用 log.maxLines）、AppLog 可用。 */
        try { DeathSnapshot.consumeInto(this) } catch (_: Throwable) {}
        AppLog.add("启动⓪：Application 就绪 v" + AppLog.appVersion)

        /* ★★★ 3.21.34：“进程卡顿”核对之一 —— 进程级启动计数 + 上个进程活了多久。
         *
         *   现场依据（diag-20261105-220229）：95 分钟里进程冷启动 17 次、服务创建 18 次，
         *   最短间隔只有 9 秒。但日志里**没有任何一条能说明上一个进程活了多久** ——
         *   因为进程被杀时内存里的 AppLog 全部丢失，只剩 flush 到磁盘的残片。
         *   把启动时刻持久化到 prefs，下次冷启动一算差值，就能直接读出存活时长。
         *   ⚠ 单独一行，不与“Application 就绪 v…”合并 —— 那行是现有分析脚本的版本判据，一个字符都不动。 */
        try {
            val sp = getSharedPreferences("qinl_runtime", MODE_PRIVATE)
            val nowMs = System.currentTimeMillis()
            val lastAt = sp.getLong("proc_boot_at", 0L)
            val n = sp.getInt("proc_boot_count", 0) + 1
            sp.edit().putLong("proc_boot_at", nowMs).putInt("proc_boot_count", n).apply()
            if (lastAt > 0L && nowMs > lastAt) {
                val lived = (nowMs - lastAt) / 1000
                AppLog.add(
                    LBL_PROC + n + " 次冷启动｜上一个进程活了 ${lived}s" +
                        if (lived < 120) "（⚠ 存活不足 2 分钟，属反复重建）" else ""
                )
            } else {
                AppLog.add(LBL_PROC + n + " 次冷启动（无历史时刻）")
            }
        } catch (_: Throwable) {
        }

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

        // ★★★ 3.20.73（用户「不论如何，用什么方式获取车况后，把桌面小卡片同步更新一下」）：
        //   桌面小组件只读 qinl_runtime/last_brief，本进程内所有取车况的路径最终都会写它
        //   （WebBridge.saveBrief 云端刷新 / mergeBleBrief 蓝牙直读 / 后台扫码轮询等）。
        //   这里挂一个**常驻**监听器，key 一变就推一次小组件重绘 ——
        //   这样即便某个取数路径忘了显式 updateAll，或后台场景下 WebBridge 的 act 为 null
        //   导致 saveBrief 内的 updateAll 被 catch 吞掉，小组件也能跟着刷新，做到"不论何种方式"。
        try {
            val rt = getSharedPreferences("qinl_runtime", MODE_PRIVATE)
            val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "last_brief") {
                    try { com.qinl.car.pub.widget.CarWidgetProvider.updateAll(this) } catch (_: Throwable) {}
                }
            }
            rt.registerOnSharedPreferenceChangeListener(l)
            widgetBriefListener = l
        } catch (_: Throwable) {
        }
        /* ★ 3.26.83（用户「冷启动太慢」）：Application 初始化实际耗时（从进程诞生算）。
           单独一行，不动「Application 就绪 v…」那行 —— 那是既有分析脚本的版本判据。
           配合「启动① / DOM 就绪 / 首帧」三行里的「进程起 +Xms」，
           下一份诊断包就能拆出：进程→Application 完成 / Application→Activity / Activity→首帧。 */
        AppLog.add("启动⓪：Application 初始化完成，进程起 +" + AppLog.bootElapsedMs() + "ms")

        // ★★★ 2026-12-02 P0：冷启动拉一次车机位置（建立车位基准）。
        //   调度器内部有门禁：WiFi 抑制中/采到车会跳过，后台被广播拉起也不会空拉。
        try {
            com.qinl.car.pub.LocationScheduler.pull(com.qinl.car.pub.LocationScheduler.R_COLD)
        } catch (_: Throwable) {}
        // ★★★ 2026-12-02 v1089：武装位移/兜底独立心跳（5min，幂等）。
        //   进程每次起来补一次（闹钟被强杀/Doze 清空都能续上）；内部每拍自维持。
        try {
            com.qinl.car.pub.LocationPullReceiver.schedule(this)
        } catch (_: Throwable) {}
    }

    companion object {
        /**
         * ★★★ 3.21.50：全局 Application Context。
         *
         * 给**不依赖 Activity/WebView** 的后台路径用（典型：[BleBriefSink] 在 BLE notify 回调里
         * 收到 0x3D 后要落盘 + 刷卡片，那条线程拿不到任何界面对象）。
         * 存 Application 实例不会泄漏 —— 它本来就与进程同生命周期。
         */
        @Volatile
        var appContext: android.content.Context? = null

        /** 常驻引用，避免被 SharedPreferences 的弱引用收掉（见 onCreate 内的注册） */
        @Volatile
        var widgetBriefListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    }
}
