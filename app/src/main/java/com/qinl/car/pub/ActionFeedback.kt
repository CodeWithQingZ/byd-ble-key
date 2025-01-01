package com.qinl.car.pub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.qinl.car.pub.R
import org.json.JSONObject

/**
 * ★ 3.14.14 操作反馈（用户 2026-09-26 指令）：
 *   「每一次静默操作后都要发一条通知到通知栏 + 播放对应音效，让我知道它干了什么」。
 *
 * 覆盖范围：蓝牙直控（手动 + 走近/远离自动触发）与云端控车，成功/失败都报。
 *
 * ★★★ 2026-09-29（用户：「所有控制的音效用比亚迪官方app的」）：
 *   音效**整换成比亚迪官方 App 的原声音频**，不再是 ToneGenerator 合成的电子音。
 *   音源：官方 APK（com.byd.aeri.caranywhere）里 res/raw 下的 mp3，逐个抠出来
 *   放进本工程的 `app/src/main/res/raw/`，文件名统一加 `byd_` 前缀：
 *     byd_unlock.mp3 / byd_lock.mp3 / byd_closewin.mp3 / byd_findcar.mp3
 *     byd_flame.mp3（启动熄火） / byd_air.mp3（空调） / byd_succeed.mp3（成功兜底）
 *     byd_error.mp3（失败）
 *   官方没有「后备箱」专属音 → 尾箱开/关用 byd_succeed.mp3。
 *   ⚠ 官方音是**真人/拟物提示音**，长度 0.3~1.5 秒，比合成音更"像车机的回应"，
 *     所以这里**不再**叠加多段 beep —— 一个动作就播一个音，播完即释放。
 *   ⚠ MediaPlayer 必须在**主线程**创建/播放（它需要 Looper 收回调），
 *     而 report() 常从 BLE 回调线程进来 → 统一 post 到主线程。
 *   ⚠ 万一播放失败（ROM 裁剪、资源丢失）→ 退回原来的 ToneGenerator 合成音，
 *     保证"一定有声音反馈"这条底线不破。
 *
 * 音效开关存 SharedPreferences("qinl_runtime").sound_enabled（默认开），
 * 主页右上角 🔊/🔇 一键切换（WebBridge.setSoundEnabled）。
 *
 * 通知走独立渠道 qinl_actions_v2（IMPORTANCE_DEFAULT）：
 *   与前台服务的静默通知（qinl_ble_service_v2，IMPORTANCE_LOW）互不干扰；
 *   ⚠ 不能用 MIN —— MIN 在部分 ROM 上直接不显示，违背「必须看得见」的要求。
 *
 * ★★★ 2026-10-02（用户：「锁屏界面显示的也要加上」）：
 *   锁屏上要看得见解锁/锁车结果，要同时满足三件事，缺一条就看不见：
 *     ① 通知本身 visibility=PUBLIC（下面 notify() 里设了）；
 *     ② **渠道** lockscreenVisibility=PUBLIC —— 这是关键，渠道属性一经创建
 *        便不可修改（importance / lockscreenVisibility 均为 immutable），
 *        所以只能换渠道 id：qinl_actions → qinl_actions_v2，并把旧渠道删掉。
 *     ⚠ 沿用 BleScanService 3.14.30 的同一手法（qinl_ble_service → _v2）。
 *     ③ 系统「设置 → 通知 → 锁屏通知」允许显示内容（用户侧开关，无法代劳）。
 *   ⇒ 只在「新建渠道」这一条路能改，原地更新旧渠道在 MIUI 上不可靠。
 */
object ActionFeedback {

    const val CHANNEL_ID = "qinl_actions_v2"

    /** 旧渠道 id（3.14.98 及以前）：创建新渠道时顺手删掉，免得设置里留脏项。 */
    private const val CHANNEL_ID_OLD = "qinl_actions"
    private const val PREFS = "qinl_runtime"
    private const val KEY_SOUND = "sound_enabled"
    private const val KEY_NOTIF = "notif_enabled"

    /** 音效开关（主页右上角切换） */
    fun soundEnabled(ctx: Context): Boolean =
        try { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SOUND, true) } catch (_: Throwable) { true }

    fun setSoundEnabled(ctx: Context, on: Boolean) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SOUND, on).apply()
        } catch (_: Throwable) {}
    }

    /** 通知开关（默认开；有些用户嫌通知栏吵，可单独关掉，音效不受影响） */
    fun notifEnabled(ctx: Context): Boolean =
        try { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NOTIF, true) } catch (_: Throwable) { true }

    fun setNotifEnabled(ctx: Context, on: Boolean) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_NOTIF, on).apply()
        } catch (_: Throwable) {}
    }

    /** 操作中文名（与 WebBridge.ACT_CN / 服务端语义一致） */
    fun cn(action: String): String = when (action) {
        "unlock", "near" -> "解锁"
        "lock", "far" -> "锁车"
        "trunk_open" -> "开后备箱"
        "trunk_close" -> "关后备箱"
        "find", "findcar" -> "寻车"
        "flash" -> "闪灯"
        "windows" -> "关车窗"
        "start" -> "启动"
        "off" -> "熄火"
        "ac_on" -> "开空调"
        "ac_off" -> "关空调"
        "booking_air" -> "预约空调"
        else -> action
    }

    /**
     * 统一入口：发通知 + 播音效。
     * @param action  动作标识（unlock/lock/trunk_open/ac_on/near/far…）
     * @param via     通道描述：「蓝牙直控」/「云端」/「蓝牙直控(失败转云端)」…
     * @param ok      是否成功
     * @param detail  补充信息（失败原因/服务器备注）
     */
    fun report(ctx: Context, action: String, ok: Boolean, via: String, detail: String) {
        val name = cn(action)
        // 通知（后台线程无要求，NotificationManager 随便哪个线程都能发）
        if (notifEnabled(ctx)) notify(ctx, name, ok, via, detail)
        // 音效：官方音频优先，失败回退合成音
        if (soundEnabled(ctx)) playOfficial(ctx, action, ok)
    }

    /** 动作 → 比亚迪官方音效资源；返回 0 表示没有专属音（走 succeed 兜底） */
    private fun officialRes(action: String, ok: Boolean): Int {
        if (!ok) return R.raw.byd_error
        return when (action) {
            "unlock", "near" -> R.raw.byd_unlock
            "lock", "far" -> R.raw.byd_lock
            "windows" -> R.raw.byd_closewin
            "find", "findcar", "flash" -> R.raw.byd_findcar
            "start", "off" -> R.raw.byd_flame                 // 点火 / 熄火同音（官方就这么一个）
            "ac_on", "ac_off", "booking_air" -> R.raw.byd_air
            else -> R.raw.byd_succeed                          // 后备箱等：官方无专属音 → 通用成功音
        }
    }

    /**
     * 播比亚迪官方提示音。
     * ⚠ 必须主线程：MediaPlayer 的回调（onCompletion / onError）投到当前线程 Looper，
     *   BLE 回调线程没有 Looper → 回调永远不来 → 实例泄漏。这里统一 post。
     */
    private fun playOfficial(ctx: Context, action: String, ok: Boolean) {
        val resId = officialRes(action, ok)
        Handler(Looper.getMainLooper()).post {
            var mp: MediaPlayer? = null
            try {
                mp = MediaPlayer.create(ctx.applicationContext, resId)
                if (mp == null) { playTone(ctx, action, ok); return@post }
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
                mp.setOnCompletionListener { p ->
                    try { p.release() } catch (_: Throwable) {}
                }
                mp.setOnErrorListener { p, _, _ ->
                    try { p.release() } catch (_: Throwable) {}
                    playTone(ctx, action, ok)          // 官方音播不出来 → 合成音兜底
                    true
                }
                mp.start()
            } catch (_: Throwable) {
                try { mp?.release() } catch (_: Throwable) {}
                playTone(ctx, action, ok)
            }
        }
    }

    private fun notify(ctx: Context, name: String, ok: Boolean, via: String, detail: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // ★ 3.14.99：渠道属性 immutable（importance / lockscreenVisibility 创建后改不了），
                //   要「锁屏也显示」只能换新渠道；旧渠道删掉避免设置里出现两个同名项。
                try { nm.deleteNotificationChannel(CHANNEL_ID_OLD) } catch (_: Throwable) {}
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "控车动作反馈", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "每次解锁/锁车/空调等操作完成后提示结果（锁屏可见）"
                        setSound(null, null)   // 声音自己播（官方音频），不走渠道铃声
                        enableVibration(true)
                        // ★★★ 2026-10-02：锁屏可见的关键开关（缺这条，锁屏上只有"隐藏内容"）。
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        setShowBadge(true)
                    }
                )
            }
            // Android 13+ 通知权限没给就不发（MainActivity 启动时会请求；不给也不崩）
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return

            val text = StringBuilder()
                .append(if (ok) "✓ " else "✗ ").append(name)
                .append("（").append(via).append("）")
                .append(if (detail.isBlank()) "" else " · $detail")
                .toString()
            val n: Notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setContentTitle(if (ok) "BYD 控车 · $name" else "BYD 控车 · $name 失败")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setAutoCancel(true)
                .setSilent(true)          // 提示音自己播，别让通知铃声跟音效叠一起
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                // ★★★ 2026-10-02（用户：「锁屏界面显示的也要加上」）：
                //   ① setVisibility(PUBLIC) —— 通知本体允许在锁屏展示（内容不做遮蔽）；
                //   ② 渠道侧 lockscreenVisibility=PUBLIC —— 见上面 createNotificationChannel；
                //   ③ setShowWhen(true) —— 锁屏上带「刚刚」时间戳，一眼看得出是这次操作的结果。
                //   ⇒ 两条都被系统「锁屏隐藏敏感通知」的设置覆盖时，只能由用户在系统设置里放开。
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)   // 锁屏也可见
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .build()

            // ★★★ 2026-10-02（用户：「解锁成功或者解锁失败，灵动岛可以显示」）：
            //   本机实测 = Xiaomi HyperOS OS3.0（超级岛）：
            //     ro.mi.os.version.name=OS3.0 · notification_focus_protocol=3 ·
            //     persist.sys.feature.island=1 · 机型 24129PN74C
            //   按官方《小米超级岛开发指南》把岛参数塞进通知 extras（key=miui.focus.param），
            //   系统按 param_v2 渲染成岛/焦点通知。
            //   ⚠ 非小米 ROM、或用户没给「焦点通知」权限时，系统**直接忽略**这个 extra，
            //     退化成上面那条普通通知 —— 不会报错、不会有副作用。
            val island = if (islandSupported(ctx)) buildIslandParam(name, ok, via) else null
            if (island != null) {
                try { n.extras.putString("miui.focus.param", island) } catch (_: Throwable) {}
            }
            // ★ 岛是「一条动态」：固定 id 更新同一条 —— 连续解锁不会在岛上堆一排，
            //   通知栏也同步只留最新一条（这正是灵动岛该有的样子）。
            nm.notify(ISLAND_NOTIFY_ID, n)
            if (island != null) diagIslandOnce(ctx)
        } catch (_: Throwable) {}
    }

    // ═══════════ 小米超级岛 / 焦点通知（HyperOS OS3）═══════════
    //
    // 官方文档：《小米澎湃OS开发者平台 · 开发指南 / 摘要态设计规范 / 模板库》
    //   · 接入方式 = 普通通知 + extras["miui.focus.param"] = {"param_v2": {...}}
    //   · 版本探测 = Settings.System["notification_focus_protocol"]（1=OS1 2=OS2 3=OS3 超级岛）
    //   · 支持探测 = SystemProperties.getBoolean("persist.sys.feature.island")
    //   · 权限探测 = content://miui.statusbar.notification.public → canShowFocus
    //   ⚠ 焦点通知权限是**用户开关**（设置 → 超级岛管理 → 本应用）。
    //     没开时系统忽略岛参数（岛不出现），但通知照常显示 —— 所以这里要能查询 + 引导。

    /** 岛通知固定 id：连续动作**更新同一条**，不在岛上堆一排。 */
    private const val ISLAND_NOTIFY_ID = 3101

    /** 诊断日志限频（只打一次，避免每次控车都刷屏）。 */
    @Volatile
    private var islandDiagLogged = false

    /** 本机是否支持小米超级岛（persist.sys.feature.island）。反射取，非小米 ROM 直接 false。 */
    fun islandSupported(ctx: Context): Boolean = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val m = clazz.getDeclaredMethod(
            "getBoolean", String::class.java, java.lang.Boolean.TYPE
        )
        (m.invoke(null, "persist.sys.feature.island", false) as? Boolean) ?: false
    } catch (_: Throwable) {
        false
    }

    /** 焦点通知协议版本：1=OS1 / 2=OS2 / 3=OS3（超级岛）/ 0=不支持。 */
    fun focusProtocolVersion(ctx: Context): Int = try {
        Settings.System.getInt(ctx.contentResolver, "notification_focus_protocol", 0)
    } catch (_: Throwable) {
        0
    }

    /**
     * 应用是否已被用户授予「焦点通知」权限（官方 hasFocusPermission）。
     * ⚠ 官方注明这是**耗时操作** —— 只在诊断/设置页调用，别放进 notify 热路径。
     */
    fun hasFocusPermission(ctx: Context): Boolean = try {
        val uri = Uri.parse("content://miui.statusbar.notification.public")
        val extras = Bundle().apply { putString("package", ctx.packageName) }
        val bundle = ctx.contentResolver.call(uri, "canShowFocus", null, extras)
        bundle?.getBoolean("canShowFocus", false) ?: false
    } catch (_: Throwable) {
        false
    }

    /**
     * 构造官方岛参数 JSON（OS3 超级岛模板）。
     *
     * 结构：
     * ```json
     * {"param_v2":{
     *    "business":"qinl_car_control",     // 必填：运营场景
     *    "ticker":"解锁成功",                // OS2 状态栏文案
     *    "updatable":true,"reopen":"reopen", // 同 id 持续更新
     *    "timeout":2,                       // 普通通知 2 分钟后自动消失
     *    "enableFloat":true,
     *    "aodTitle":"解锁成功",              // 息屏显示文案
     *    "param_island":{
     *      "islandProperty":1,              // 1=信息展示为主
     *      "islandTimeout":15,              // 岛摘要态 15 秒后收起
     *      "highlightColor":"#00E676",
     *      "bigIslandArea":{                // 大岛：A 区(左) + B 区(右)
     *        "imageTextInfoLeft":{...},     //   图标 + 动作名 + 结果
     *        "imageTextInfoRight":{...}     //   大字结果
     *      },
     *      "smallIslandArea":{"picInfo":{"type":1}}   // 小岛 = 应用图标
     *    }}}
     * ```
     * 任何字段不对 → 系统退化成普通通知，不会崩。
     */
    private fun buildIslandParam(name: String, ok: Boolean, via: String): String? = try {
        val result = if (ok) "成功" else "失败"
        val headline = "$name$result"                       // 解锁成功 / 解锁失败

        val paramIsland = JSONObject().apply {
            put("islandProperty", 1)                        // 1 = 信息展示为主
            put("islandTimeout", 15)                        // 岛摘要态 15 秒后收起
            put("dismissIsland", false)
            put("highlightColor", if (ok) "#00E676" else "#FF6B6B")
            put("bigIslandArea", JSONObject().apply {
                // A 区（左）：图文组件1 = 图标 + 前置小字 + 大字 + 后置小字
                put("imageTextInfoLeft", JSONObject().apply {
                    put("type", 1)
                    put("picInfo", JSONObject().apply { put("type", 1) })   // 1 = 应用图标
                    put("textInfo", JSONObject().apply {
                        put("frontTitle", "BYD 控车")
                        put("title", name)
                        put("content", result)
                    })
                })
                // B 区（右）：图文组件2 = 前置小字 + 大字 + 后置小字
                put("imageTextInfoRight", JSONObject().apply {
                    put("type", 2)
                    put("textInfo", JSONObject().apply {
                        put("frontTitle", result)
                        put("title", via)
                    })
                })
            })
            // 小岛：空间极小，只放应用图标（系统兜底也是桌面图标）
            put("smallIslandArea", JSONObject().apply {
                put("picInfo", JSONObject().apply { put("type", 1) })
            })
        }

        JSONObject().apply {
            put("param_v2", JSONObject().apply {
                put("business", "qinl_car_control")
                put("ticker", headline)
                put("updatable", true)
                put("reopen", "reopen")
                put("timeout", 2)
                put("filterWhenNoPermission", false)     // 没权限 → 正常显示普通通知，别过滤掉
                put("enableFloat", true)
                put("aodTitle", headline)
                put("param_island", paramIsland)
            })
        }.toString()
    } catch (_: Throwable) {
        null
    }

    /**
     * 打一次岛诊断（限频）。实机上岛失败时，看这一行就能分辨是
     * 「ROM 不支持」「协议版本对不上」还是「用户没开焦点通知权限」。
     */
    private fun diagIslandOnce(ctx: Context) {
        if (islandDiagLogged) return
        val app = ctx.applicationContext
        Thread {
            try {
                val perm = hasFocusPermission(app)      // 官方注明耗时 → 必须离开调用线程
                islandDiagLogged = true
                AppLog.add(
                    "小米超级岛：支持=${islandSupported(app)} 协议v=${focusProtocolVersion(app)} " +
                        "焦点通知权限=${if (perm) "已开" else "未开（设置 → 超级岛管理 → BYD 控车 打开）"}"
                )
            } catch (_: Throwable) {}
        }.start()
    }

    /** 各动作专属音效（后台线程；ToneGenerator 实例用完必须 release） */
    private fun playTone(ctx: Context, action: String, ok: Boolean) {
        Thread {
            var tg: ToneGenerator? = null
            try {
                tg = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
                fun beep(tone: Int, ms: Int, gap: Long = 160) {
                    tg?.startTone(tone, ms)
                    Thread.sleep(ms + gap)
                }
                if (!ok) {
                    // 失败：否定音（低-降）
                    beep(ToneGenerator.TONE_PROP_NACK, 250)
                    return@Thread
                }
                when (action) {
                    "unlock", "near" -> {          // 解锁：双升调
                        beep(ToneGenerator.TONE_PROP_BEEP, 120)
                        beep(ToneGenerator.TONE_PROP_BEEP2, 200, 80)
                    }
                    "lock", "far" -> {             // 锁车：单降调
                        beep(ToneGenerator.TONE_PROP_BEEP2, 120)
                        beep(ToneGenerator.TONE_PROP_BEEP, 220, 80)
                    }
                    "trunk_open", "trunk_close" -> {  // 后备箱：三连短音
                        repeat(3) { beep(ToneGenerator.TONE_CDMA_PIP, 90, 110) }
                    }
                    "ac_on", "ac_off", "booking_air" -> { // 空调：长确认音
                        beep(ToneGenerator.TONE_PROP_ACK, 400, 80)
                    }
                    "find", "findcar", "flash" -> {       // 寻车/闪灯：三连双音
                        repeat(3) {
                            beep(ToneGenerator.TONE_PROP_BEEP, 80, 60)
                            beep(ToneGenerator.TONE_PROP_BEEP2, 80, 120)
                        }
                    }
                    else -> beep(ToneGenerator.TONE_PROP_ACK, 200)  // 其余动作：普通确认
                }
            } catch (_: Throwable) {
            } finally {
                try { tg?.release() } catch (_: Throwable) {}
            }
        }.start()
    }
}
