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
 *   ★★★ 3.20.49（用户：「让它对 APP 所有的音效生效」）：这个开关现在是**全局静音**
 *   —— 关掉后：本类的官方提示音、自动控车自定义音、前端合成音、
 *   手动按钮自定义音（WebBridge.playBtnSound，它也同步判本开关）、音效试听——全部不响。
 *   ⚠ 通知本身不受影响（只是音效开关，不是通知开关；通知开关是 notif_enabled）。
 *
 * 通知走独立渠道 qinl_actions_v3（IMPORTANCE_DEFAULT）：
 *   与前台服务的通知（qinl_ble_service_v4，IMPORTANCE_LOW）互不干扰；
 *   ⚠ 不能用 MIN —— MIN 在部分 ROM 上直接不显示，违背「必须看得见」的要求。
 *
 * ★★★ 2026-10-02（用户：「锁屏界面显示的也要加上」）：
 *   锁屏上要看得见解锁/锁车结果，要同时满足三件事，缺一条就看不见：
 *     ① 通知本身 visibility=PUBLIC（下面 notify() 里设了）；
 *     ② 系统「设置 → 通知 → 锁屏通知」允许显示内容（用户侧开关，App 改不了，只能读）。
 *     ③ 通知渠道没被系统/用户关掉（importance != NONE）。
 *
 * ★★★ 3.24.80（2026-11-21，**推翻了 3.24.76 的前提**）：
 *   一直以为「渠道的 lockscreenVisibility=PUBLIC 是锁屏可见的关键，只能靠换渠道 id 写进去」。
 *   这是错的。AOSP `NotificationChannel.java`（API 26~35 一致）对该方法的注释是：
 *     > Sets whether notifications posted to this channel appear on the lockscreen...
 *     > **Only modifiable by the system and notification ranker.**
 *   即：App 调 `setLockscreenVisibility()` 只是改本进程里的字段，服务端建渠道时会把它
 *   归一成 `VISIBILITY_NO_OVERRIDE`。实测（Android 14 模拟器，本文件同款代码）：
 *   写 PUBLIC、读回来恒为 **-1000**，换多少个渠道 id 都一样。
 *   ⇒ 渠道这一层**从 API 26 起就不是 App 能控制的东西**；换 id 只解决"渠道被用户关掉"，
 *     解决不了锁屏可见性。真正决定锁屏显示的是系统两个开关（见 [diagChannelOnce] 读数）。
 *   ⚠ 代码里仍然保留 lockscreenVisibility=PUBLIC（对未来 ROM / 旧 API 无害），
 *     但**绝不能拿它的读数判断"锁屏能不能看"** —— 那是误报。
 *
 * ★★★ 3.24.76（用户 2026-11-21：「所有通知，为什么我给了锁屏通知权限 为什么还是锁屏界面
 *   显示不了？」）：
 *   渠道 id 从 _v2 升到 _v3 —— 换 id 真实解决的问题是：渠道被用户/ROM 关成 IMPORTANCE_NONE
 *   后，App 无法把它改回来（immutable），只能重建一个干净的渠道。
 *
 *   同时去掉通知上的 `setSilent(true)`（改成 `setOnlyAlertOnce(true)`）：
 *   声音本来由渠道 `setSound(null,null)` 掐掉，`setSilent` 是多余的；而 MIUI/HyperOS
 *   会把「sound=null 且 vibrate=null」的通知归进「静默通知」分组，锁屏默认折叠 ——
 *   这条是有效的，保留。
 */
object ActionFeedback {

    const val CHANNEL_ID = "qinl_actions_v3"

    /** 旧渠道 id：创建新渠道时顺手删掉，免得设置里留脏项（含 3.24.76 前的 _v2）。 */
    private val CHANNEL_ID_OLD = arrayOf("qinl_actions", "qinl_actions_v2")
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

    /** 操作中文名（与 WebBridge.ACT_CN / 服务端语义一致） */
    fun cn(action: String): String = when (action) {
        "unlock", "near" -> "解锁"
        "lock", "far" -> "锁车"
        // ★ 3.26.141+：智能一键锁车的锁车侧（完整联动链），与单发「锁车」区分
        "lock_chain" -> "一键锁车"
        "trunk_open" -> "开后备箱"
        "trunk_close" -> "关后备箱"
        // ★ 3.26.146：前备箱
        "frunk_open" -> "开前备箱"
        "frunk_close" -> "关前备箱"
        // ★ 3.24.36：预约充电（账户域设置型动作，不走 CloudCmdQueue）
        "charge_booking" -> "预约充电"
        "find", "findcar" -> "寻车"
        "flash" -> "闪灯"
        "windows" -> "关车窗"
        "air_vent" -> "车窗透气"
        "start" -> "启动"
        "off" -> "熄火"
        "ac_on" -> "开空调"
        "ac_off" -> "关空调"
        "temp_park_toggle" -> "抑制锁车"
        // ★ 2026-10-29：开关类动作原来没在这里登记，通知标题会回落成英文 id
        //   （"near_unlock_toggle" 这种）。顺手补齐，纯文案，不改任何行为。
        "auto_toggle" -> "自动化"
        "near_unlock_toggle" -> "走近解锁"
        "far_lock_toggle" -> "离开锁车"
        "door_start_toggle" -> "拉门自动上电"
        "bg_toggle" -> "后台采集"
        // ★ 3.24.02：卡片「临时下车」开关（10 分钟窗口）。老的空壳 temp_park_toggle 仍映射成
        //   "抑制锁车" 不动 —— 那是历史文案，只在老配置点下去时才会出现。
        "temp_away_toggle" -> "临时下车"
        else -> action
    }

    /**
     * ★ 3.16.44（用户 2026-10-18「解了又锁」截图）：最近一次**解锁成功**的时刻（任何通道：
     *   蓝牙直控 / 云端 / 手动）。0 = 本进程内还没成功解锁过。
     *   用途：BleScanService 的锁车判据在解锁后 8 秒内不启动锁车计时（[BleScanService] 的
     *   `UNLOCK_LOCK_SUPPRESS_MS`）—— 解锁动作会打断判定链，judged 短暂沿用旧低值，
     *   「≤离开阈值 持续 5s」会假成立，把刚解的车又锁上（现场：解锁后 6 秒即锁车，
     *   而信号还在 -48 往上冲）。放在这里是因为**所有成功路径都经过 [report]**。
     */
    @Volatile
    var lastUnlockOkAt: Long = 0L
        private set

    /**
     * ★★★ 3.24.44（用户 2026-11-19 21:11 现场）：最近一次**锁车成功**的时刻
     *   （任何通道：自动离开锁车 / 卡片 / 小爱 / 主界面手动）。0 = 本进程内还没锁过车。
     *
     *   用途：给 [MediaBtProbe.mediaLostMuteActive] 当**因果**判据 ——
     *   熄火下车时「断开」一定发生在锁车之前；锁车之后才记到的断开，
     *   只能是广播迟到或缓存抖动，不是「人正在下车」。用因果，不用时间窗口。
     */
    @Volatile
    var lastLockOkAt: Long = 0L
        private set

    /**
     * ★★★ 3.20.58：把 [lastUnlockOkAt] 退回「没解锁过」。
     *
     * 为什么需要：自动解锁的主链是「先记账、立即反馈」，`report(ok = true)` 会在**帧写出去之前**
     * 就把这一刻记成"刚解锁成功"。如果协程随后发现帧根本没写出去（断线重连中/未 LIVE），
     * 台账能改判、通知能改成失败，但这个时刻已经污染了锁车判据 ——
     * 接下来 8 秒的 [BleScanService.UNLOCK_LOCK_SUPPRESS_MS] 抑制窗凭空生效，车本来锁着也没人判。
     * ⇒ 判失败时必须一起退回，否则「改判」只改了表面。
     *
     * 只清时刻，不动锁车冷却（那是另一条链的状态）。
     */
    fun clearLastUnlockOk() {
        lastUnlockOkAt = 0L
    }

    /**
     * 统一入口：发通知 + 播音效。
     * @param action  动作标识（unlock/lock/trunk_open/ac_on/near/far…）
     * @param via     通道描述：「蓝牙直控」/「云端」/「蓝牙直控(失败转云端)」…
     * @param ok      是否成功
     * @param detail  补充信息（失败原因/服务器备注）
     * @param notif   ★ 3.20.20：false = 只播音效不发通知 —— 自动控车「发出」阶段用，
     *                通知等云端复核结果出来再发（文案与台账同一句结论），过程通知不再刷屏。
     * @param sound   ★★★ 3.21.88（用户 2026-11-10「**拦截的指令不发送提示音啊** 指令都拦截了，
     *                为什么要给用户发送提示音呢？」）：
     *                **"被主动拦下"不是"执行失败"**，不该用失败音提醒。
     *                拦截 = 判定链自己决定这一步不做（车不在附近 / 车况门控 / 车门验证窗取消 /
     *                媒体抑制），车和云端都没收到任何指令 —— 播失败音等于告诉用户"你让我干的事失败了"，
     *                而事实是"我根本没让它发生"。更糟的是自动控车被拦时**人往往已经离开车**，
     *                这一声毫无信息量，只会在半夜把用户吵醒。
     *                ⇒ 所有拦截分支传 `sound = false`（通知照发、台账照落，用户能看见"为什么没动"）。
     *                失败（真发了、车没执行）仍然播失败音，那才是需要用户知道的。
     */
    fun report(
        ctx: Context, action: String, ok: Boolean, via: String, detail: String,
        notif: Boolean = true, sound: Boolean = true,
    ) {
        // ★ 3.16.44：解锁成功（任何通道）→ 记时刻，供锁车方向的抑制窗用
        if (ok && (action == "unlock" || action == "near")) {
            lastUnlockOkAt = System.currentTimeMillis()
        }
        /* ★★★ 3.26.115：**解锁成功 = 人回到车上 ⇒ 结束「临时下车」**。
           收敛到这一个出口：首页按钮 / 桌面卡片 / 通知栏 / 云端兜底，任何通道都算
           （原来只有自动解锁和蓝牙页那条手动路径会取消，主页最常用的解锁反而不取消）。
           ⚠ 只认 "unlock"：卡片的「走近解锁」开关上报的是 "near_unlock_toggle"，不会误触。 */
        if (ok && action == "unlock") {
            try { com.qinl.car.pub.InCarProbe.cancelTempAway("已上车（解锁成功）") } catch (_: Throwable) {}
        }
        // ★ 3.24.44：锁车成功（任何通道）→ 记时刻，供「媒体断开闸」的场景判据用
        if (ok && (action == "lock" || action == "far")) {
            lastLockOkAt = System.currentTimeMillis()
        }
        val name = cn(action)
        // 通知（后台线程无要求，NotificationManager 随便哪个线程都能发）
        if (notif && notifEnabled(ctx)) notify(ctx, name, ok, via, detail)
        /* 音效：官方音频优先，失败回退合成音。
           ★★★ 3.20.8（用户 2026-10-25「自定义后还是默认音效+自定义音效」）：
             手动按键时前端已经用 MediaPlayer 播过**这个按钮的自定义音**了（WebBridge.playBtnSound），
             这里再播一声比亚迪官方音，用户听到的就是两声叠在一起。
             ⇒ 同一动作刚播过自定义音 ⇒ 这一声让给自定义音，官方音闭嘴。
           ★★★ 3.20.15（用户「统一一下音效 让自定义音效完整连接控制」）：
             自动锁车/自动解锁/桌面卡片/锁屏卡/通知栏这些**没有按钮的场景**，原来永远官方音，
             自定义音形同虚设。现在：动作先映射到对应按钮（unlock→解锁按钮、lock/far→锁车按钮…），
             **该按钮配了自定义音就播它**；没配回落官方原声。让位规则不变（手动已播 → 这里闭嘴）。 */
        /* ★★★ 3.23.7（用户 2026-11-13「音效有时候有问题」）：
           三处改动，都是"有时候"的来源：
             ① 失败音**不再被让位规则吞掉**。原来 `!BtnSoundMark.justPlayed(action)` 对成功/失败
                一视同仁 —— 只要 10 秒内该动作播过自定义音（音效面板试听、或旧版点击音残留），
                **连失败音也一起被消掉**，用户点了半天"没声也没成"。失败必须能听见。
             ② 每一次判定落一行日志（见下），下个诊断包能直接分清
                「没响是因为静音 / 让位 / 文件坏 / 通道静音」。
             ③ 播放实例统一由 [stopLive] 管，连点不再叠音（见 [playOfficial] / [playCustomForAction]）。 */
        if (!sound) {
            // 拦截类（ActionFeedback.blocked）本来就该静默，不刷日志
        } else if (!soundEnabled(ctx)) {
            AppLog.add("[音效] $action ok=$ok → **不响：全局静音已开**")
        } else if (ok && BtnSoundMark.justPlayed(markKey(action))) {
            AppLog.add("[音效] $action ok=$ok → 不响：10 秒内刚播过该动作的自定义音（让位）")
        } else {
            diagSoundRouteOnce(ctx)
            /* ★★★ 3.21.16（用户 2026-11-04「点击后发送成功是成功音效，失败是失败音效」）：
               点击时那一声已删（见 app.js 首页按钮），report 成为**唯一**发声点。
               · 成功 → 该按钮自定义音优先，没配走官方成功音；
               · 失败 → **一律官方失败音**。自定义音只有一段，成功失败都播它就等于
                 用户听不出"到底成没成"，违背本次要求。 */
            if (ok && playCustomForAction(ctx, action)) {
                // 成功且配了自定义音：只播这一段（播不出来时内部会自己回落官方音）
            } else {
                playOfficial(ctx, action, ok)
            }
        }
    }

    /**
     * ★★★ 3.24.19（用户 2026-11-17）：「磁力临时下车加通知栏和自定义音效」。
     * 进 / 出临时下车各响一次 —— 只播用户自定义的那段（act = temp_away，进出共用）。
     * 没配就**一声不响**：这不是控车动作，硬塞官方「叮」只会让人以为车锁了 / 开了。
     */
    fun playTempAway(ctx: Context) {
        if (!soundEnabled(ctx)) {
            AppLog.add("[音效] temp_away → 不响：全局静音已开")
            return
        }
        if (!playCustomForAction(ctx, "temp_away")) {
            AppLog.add("[音效] temp_away → 未配自定义音（静默）")
        }
    }

    /**
     * ★★★ 3.21.88（用户 2026-11-10）：「拦截的指令不发送提示音」。
     *   **被主动拦下** 的专用入口 —— 通知照发（用户要知道"为什么没动"）、台账照落、
     *   但**一声都不响**。与 [report] 的区别只有音效，语义上把"拦截"和"失败"彻底分开：
     *     · 失败 = 指令发出去了，车/云端没做成 → 该响，用户需要知道；
     *     · 拦截 = 判定链自己决定不做，车压根没收到 → 不该响，响只会误导成"执行失败"。
     *   拦截点请一律走这里，不要直接 `report(ok = false)` —— 后者会播失败音。
     */
    /**
     * ★★★ 3.26.95（工单「锁车为什么失败 日志没显示也没警报」）：拦截提示，默认**静默**
     * （保持 3.21.88「拦下 = 没发指令，不播提示音」的定案）。
     *
     * 但**手动点按钮**被拦是另一回事：用户就在手机前等着反馈，静默 = 什么都没发生。
     * 现场 13:08:55 / 13:09:52 两次手动锁车被门控拒绝，WebBridge 那条路**连这个方法都没调**，
     * 只有一行日志 + 前端推一条失败 → 用户的原话就是「日志没显示也没警报」。
     * 所以给手动路径开一个显式的 [sound] 开关，默认不变、只在那条路上打开。
     */
    fun blocked(ctx: Context, action: String, via: String, detail: String, sound: Boolean = false) {
        report(ctx, action, false, via, detail, notif = true, sound = sound)
    }

    /**
     * ★★★ 3.20.20（用户 2026-10-25 定案）：**自动控车复核结果通知**。
     *   · 自动控车「发出」阶段不发通知（report(notif=false) 只播音效）；
     *   · 云端复核结果出来时调这里发**唯一一条**通知，文案与台账 detail 同一句话
     *     （如「✓ 自动解锁 · 车辆蓝牙解锁成功」）—— 通知栏最后留下的永远是最终结论；
     *   · 同 id 覆盖（notify 内部固定 ISLAND_NOTIFY_ID），连续动作不堆一排。
     *   · sound=true（云端直发路径用）：结果出来才播这一声 —— 蓝牙路径发出时已播过，
     *     保持 false 别叠两声。
     */
    fun autoResult(ctx: Context, action: String, ok: Boolean, text: String, sound: Boolean = false) {
        /* ★ 3.24.44：自动锁车**确认成功**的另一条出口。
           「走远自动锁车 · 蓝牙不可用 ⇒ 整链云端」这条路不发 [report]，
           只调这里（BleScanService.reportGate 的 far 分支）——
           少了这一笔，锁车成功时刻就只剩蓝牙直控那条路有记录。 */
        if (ok && (action == "lock" || action == "far")) {
            lastLockOkAt = System.currentTimeMillis()
        }
        if (notifEnabled(ctx)) notify(ctx, "自动" + cn(action), ok, "", text)
        if (sound && soundEnabled(ctx) && !(ok && BtnSoundMark.justPlayed(markKey(action)))) {
            /* ★ 3.23.7：原来这里不判 ok —— **失败时也会先播该按钮的自定义音**，
               用户听到的是"和成功一模一样的声音"，根本分不出成没成（与 3.21.16 的口径冲突）。
               现在与 [report] 同源：只有成功才让自定义音上，失败一律官方失败音。 */
            if (ok && playCustomForAction(ctx, action)) {
                // 已播自定义音
            } else {
                playOfficial(ctx, action, ok)
            }
        }
    }

    /**
     * ★★★ 3.20.15：动作 → 按钮自定义音。配了就播（返回 true），没配返回 false 走官方音。
     *   动作到按钮的映射与 [officialRes] 的语义保持同族：near/unlock 一族、far/lock 一族。
     *   ac_on / ac_off / auto_toggle / temp_park_toggle 没有对应按钮 → 官方音（不硬凑）。
     */
    /**
     * ★★★ 3.23.46：让位规则的**归一化键**。
     *
     * 现场为什么会漏：`WebBridge.playBtnSound` 打的标记是**按钮 act**（`unlock` / `lock` / `find`），
     * 而 `report()` 收到的是**动作名**（`near` / `far` / `findcar`）。两套名字直接字符串比对，
     * 只要不一致，让位就失效 ⇒ 自定义音 + 官方音两声叠在一起（再由单槽位互掐成"半截"）。
     * 统一走 [customActFor] 的同一张映射表，两边永远对得上。
     */
    private fun markKey(action: String): String = customActFor(action) ?: action

    private fun customActFor(action: String): String? = when (action) {
        "unlock", "near", "near_unlock_toggle" -> "unlock"
        "lock", "far", "far_lock_toggle" -> "lock"
        "windows" -> "windows"
        "find", "findcar" -> "find"
        "flash" -> "flash"
        "start" -> "start"
        "off" -> "off"
        "trunk_open" -> "trunk_open"
        "trunk_close" -> "trunk_close"
        // ★ 3.26.146：前备箱用后备箱同一段提示音（三连短音），不新增音色
        "frunk_open", "frunk_close" -> "trunk_open"
        // ★ 3.24.19：临时下车提示音（进/出共用同一个 act，用户只选一段声）
        "temp_away" -> "temp_away"
        else -> null
    }

    /** 该按钮自定义音的音量（前端音效面板保存时同步过来，`btnsnd.vol.<act>`，缺省 70）。 */
    private fun customVol(ctx: Context, act: String): Int {
        val raw = try { com.qinl.car.pub.AdvancedConfig.int("btnsnd.vol.$act") } catch (_: Throwable) { 0 }
        return if (raw in 1..100) raw else 70
    }

    private fun customSoundFile(ctx: Context, act: String): java.io.File =
        java.io.File(ctx.filesDir, "btn_custom_sound__$act")

    /**
     * ★★★ 3.21.48（用户 2026-11-06「自定义音效 按照用户自定义的文件时长来播放，最长不要超过 10 秒」）：
     *   自定义音最长可播时长。超过就在这个点强制停（[MediaPlayer.release] 立即静音）。
     */
    const val CUSTOM_SOUND_MAX_MS = 10_000L

    /** ★ 3.24.41：`qinl_btnsnd/id.<act>` = 内置音效时，值的前缀（后接 res/raw 资源名）。 */
    const val BUILTIN_PREFIX = "builtin:"

    /** 播完留一点尾巴再 release，避免卡在最后一帧被截出「咔」声。 */
    private const val CUSTOM_SOUND_TAIL_MS = 120L

    /**
     * 从**已 prepare** 的 MediaPlayer 取"该等多久再 release"。
     *
     * ★★★ 3.21.48：历史实现是固定 `Thread.sleep(3000)` —— 用户选 5 秒的音，播到 3 秒就被
     * release 掐断（听感＝"自定义了却只响一下"）；选 1 秒的又白占线程 3 秒。
     * 现在按文件真实时长走：1~10s 播满，>10s 截到 10s，读不出时长（-1 / 抛异常）回落 3 秒
     * 与旧行为一致。
     *
     * 两个播放点共用本函数（[playCustomForAction] 与 `WebBridge.playBtnSound`），避免漂移。
     */
    fun holdMsFor(mp: MediaPlayer): Long {
        val dur = try { mp.duration.toLong() } catch (_: Throwable) { -1L }
        return when {
            dur in 1L..CUSTOM_SOUND_MAX_MS -> dur + CUSTOM_SOUND_TAIL_MS
            dur > CUSTOM_SOUND_MAX_MS -> CUSTOM_SOUND_MAX_MS
            else -> 3_000L
        }
    }

    /**
     * ★ 3.26.189（工单反馈「设定操作音效之后，经常还有半秒左右就停止播放」）：
     *   以前三个播放点都是 `Thread.sleep(holdMs)` 到点无条件 release —— 而 holdMs 来自
     *   [holdMsFor] 读的 `mp.duration`。**VBR / 无 Xing 头的 mp3 在 Android 上 duration
     *   是按默认码率估的，普遍比真实播放短几百毫秒** ⇒ 到点 release 时声音还在播，
     *   听感＝「还剩半秒左右被掐」，且每个动作都发生（用户原话「经常」）。
     *   现在改成：先睡满 holdMs 下限（防 duration 读出 0 提前判完），到点后轮询
     *   [MediaPlayer.isPlaying] —— 还在响就继续等，播完或到 [CUSTOM_SOUND_MAX_MS]
     *   硬上限（10 秒截断口径不变）才回。
     *   叠音掐断（[stopLive] 已 stop）isPlaying=false ⇒ 立即返回，不受影响；
     *   release 后 isPlaying 抛 IllegalStateException，已 catch 当「播完」处理。
     *   三个播放点（[playCustomForAction] / [playBuiltinRes] / WebBridge.playBtnSound）
     *   共用本函数，口径不许漂移。
     */
    internal fun holdTillDone(mp: MediaPlayer?, holdMs: Long) {
        if (mp == null) return
        var waited = 0L
        while (waited < CUSTOM_SOUND_MAX_MS) {
            try { Thread.sleep(100L) } catch (_: Throwable) { return }
            waited += 100L
            if (waited >= holdMs) {
                val playing = try { mp.isPlaying } catch (_: Throwable) { false }
                if (!playing) return
            }
        }
    }

    /** 自定义音播放池（daemon 单线程：**串行**播；3.26.207 审查报告11-5 ——
     *  cached 并发时「进场掐上一声」的槽位互掐非原子：两个任务同时 stopLive(旧槽) 再各自
     *  MediaPlayer，前一声没被停到，铃声通道两声叠加/爆音。单线程池天然串行，槽位语义成立。
     *  3.20.15 自查项，与 WebBridge.sndPlayExecutor 同 daemon 策略。） */
    private val customSndExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "auto-sound").apply { isDaemon = true }
        }

    /* ═══════════ ★★★ 3.23.7（用户 2026-11-13「音效有时候有问题」）═══════════
       症状里最"有时候"的一条是**声音叠在一起 / 爆音 / 只听见半截**。
       根因不是资源坏，是**没有任何并发约束**：这套音效有三条独立播放路径
       （[playOfficial] 主线程 handler、[playCustomForAction] 缓存线程池、
       WebBridge.playBtnSound 另一个线程池），各自 new 各自的 MediaPlayer，
       谁都不管谁。用户连点三下解锁、或者「蓝牙成功 → 云端复核 → 第二次 report」
       在 1 秒内连着来，就有 2~4 个 MediaPlayer 同时播同一段 mp3
       ⇒ 相位叠加 = 明显失真，音量翻倍 = 爆音，先结束的那条先 release = 半截。
       现在统一收口：**同一时刻只允许一条官方音 + 一条自定义音**，
       新的一声进场就把上一声停掉（掐断而不是排队 —— 排队会让"点了没反应、两秒后才响"）。
       用 `===` 身份比对后再置空，避免"已经被别人掐掉的实例把新实例的引用清掉"。 */
    @Volatile private var liveOfficial: MediaPlayer? = null
    @Volatile private var liveCustom: MediaPlayer? = null
    @Volatile private var liveTone: ToneGenerator? = null

    /** 安静地停掉 + 释放一个播放实例（任何状态都不许抛）。 */
    private fun stopLive(mp: MediaPlayer?) {
        if (mp == null) return
        try { if (mp.isPlaying) mp.stop() } catch (_: Throwable) {}
        try { mp.release() } catch (_: Throwable) {}
    }

    private fun stopLive(tg: ToneGenerator?) {
        if (tg == null) return
        try { tg.stopTone() } catch (_: Throwable) {}
        try { tg.release() } catch (_: Throwable) {}
    }

    /**
     * ★ 3.23.7：给 `WebBridge.playBtnSound`（第三条播放路径）用 ——
     *   把它的实例也登记进同一个「自定义音槽位」，否则手动试听与自动控车同时响时照样叠音。
     */
    internal fun beginCustomSound(mp: MediaPlayer) {
        stopLive(liveCustom)
        liveCustom = mp
    }

    internal fun endCustomSound(mp: MediaPlayer?) {
        if (mp != null && liveCustom === mp) liveCustom = null
    }

    /* ═══════════ ★★★ 3.23.7：为什么"明明没静音却没声音" ═══════════
       全工程音效统一用 `USAGE_NOTIFICATION_RINGTONE`（3.20.90 定案，为的是跟官方 App
       一样从"铃声"出声，而不是媒体流）。代价是：**它受手机铃声音量和静音/勿扰开关管辖**。
       现场最常见的一条误解 ——
         · 用户把铃声音量拖到 0（但媒体音量正常）⇒ App 一声不响，用户判定"音效坏了"；
         · 开着「勿扰 / 静音模式」⇒ 同样一声不响；
         · 连着蓝牙耳机/车机时，铃声流会被路由走（车机在放歌时尤其难分辨）。
       这不是代码能绕的（改走媒体流就会跟用户正在放的歌混在一起，且违背"和官方一致"）。
       ⇒ 第一次真要发声时打一行自检，把当时的铃声通道状态记进日志。
         下个诊断包里一眼能分辨「代码没响」还是「系统把铃声关了」。 */
    @Volatile private var routeDiagLogged = false

    private fun diagSoundRouteOnce(ctx: Context) {
        if (routeDiagLogged) return
        routeDiagLogged = true
        Thread {
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val vol = am.getStreamVolume(AudioManager.STREAM_RING)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_RING)
                val mute = try { am.isStreamMute(AudioManager.STREAM_RING) } catch (_: Throwable) { false }
                val dnd = try {
                    (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                        .currentInterruptionFilter
                } catch (_: Throwable) { -1 }
                AppLog.add(
                    "[音效] 通道自检：铃声音量=$vol/$max 静音=$mute 勿扰过滤=$dnd" +
                        "（音效走铃声道 ⇒ 铃声为 0 或勿扰时不会响，属系统行为）"
                )
            } catch (_: Throwable) {}
        }.start()
    }

    /**
     * 播该动作对应按钮的**自定义音**。线程无关（MediaPlayer 不设 listener，播完定时释放，
     * 与 [com.qinl.car.pub.wui.WebBridge.playBtnSound] 同款手法）—— report 的调用方
     * 有主线程（桌面卡片）也有 BLE 协程，这里都不能挑线程。
     */
    private fun playCustomForAction(ctx: Context, action: String): Boolean {
        val act = customActFor(action) ?: return false
        /* ★★★ 3.20.83（用户：「自定义音效点了『默认』不恢复」）：
           以前只看「文件在不在」—— 用户在音效面板点了「默认」后，文件若残留
           （旧版本升级 / delBtnSound 删除失败），自动控车 / 锁屏卡片 / 通知栏就一直播自定义音。
           现在先问原生偏好：该按钮明确选了「默认」（qinl_btnsnd id.<act> 存在且 ≠ custom）
           ⇒ 直接回落官方音。偏好为空（老用户 / 旧版本）保持原判：文件在就播。 */
        val pid = try {
            ctx.getSharedPreferences("qinl_btnsnd", android.content.Context.MODE_PRIVATE)
                .getString("id.$act", "")
        } catch (_: Throwable) { null } ?: ""
        /* ★★★ 3.24.41（用户「内置音效库」）：id 形如 `builtin:qinl_f01` ⇒ 播 res/raw 里的内置音。
           与自定义文件走同一个槽位（[liveCustom]），叠音约束/音量口径完全一致。 */
        if (pid.startsWith(BUILTIN_PREFIX)) {
            val rn = pid.substring(BUILTIN_PREFIX.length)
            val ok = playBuiltinRes(ctx, rn, customVol(ctx, act) / 100f, action)
            if (!ok) {
                AppLog.add("[音效] $action 内置音不存在（$rn）→ 回落官方音")
            }
            return ok
        }
        if (pid.isNotEmpty() && pid != "custom") return false
        val f = customSoundFile(ctx, act)
        if (!f.isFile || f.length() <= 0L) return false
        val v = customVol(ctx, act) / 100f
        customSndExecutor.execute {
            var mp: MediaPlayer? = null
            var holdMs = 3_000L
            var started = false
            try {
                /* ★ 3.23.7：进场先掐掉上一声自定义音（连点/多路径叠加的爆音源）。 */
                stopLive(liveCustom)
                liveCustom = null
                mp = MediaPlayer()
                mp.setDataSource(f.absolutePath)
                mp.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                mp.setVolume(v, v)
                mp.prepare()
                mp.start()
                liveCustom = mp
                started = true
                // ★ 3.21.48：按用户文件的实际时长播（最长 10 秒），不再固定 3 秒。
                holdMs = holdMsFor(mp)
                AppLog.add("[音效] $action → 自定义音($act) 音量=${(v * 100).toInt()} 时长=${holdMs}ms")
            } catch (t: Throwable) {
                /* ★★★ 3.23.7：**自定义音播不出来时必须回落官方音**。
                   原来这里 `catch (_: Throwable) {}` 全吞 —— 用户传了一个解码器不认的格式
                   （ape/flac/采样率异常）、文件被系统清了一半、或音频通道被占，
                  结果就是「这个按钮从此永远没声音」，而且一条日志都没有，
                   报告上来只能描述成"音效有时候有问题"。 */
                AppLog.add("[音效] $action 自定义音**播不出来**（${t.javaClass.simpleName}: ${t.message}）→ 回落官方音")
            }
            if (started) {
                /* ★ 3.26.189：sleep 到点后可能还在响（duration 估短），改等播完再 release。 */
                holdTillDone(mp, holdMs)
            }
            if (liveCustom === mp) liveCustom = null
            try { mp?.release() } catch (_: Throwable) {}
            if (!started) playOfficial(ctx, action, true)
        }
        return true
    }

    /**
     * ★★★ 3.24.41（用户「所有的自定义音效，能不能加入我们内置音效」）：
     *   **内置音效的唯一播放入口** —— 自动控车（[playCustomForAction]）与面板试听
     *   （WebBridge.playBuiltinSound）都走这里，音量/叠音/时长口径与自定义音完全一致。
     *
     * @param resName res/raw 资源名（`qinl_f01` 这种）
     * @return true = 已交给播放线程；false = 资源不存在（调用方回落官方音）
     */
    fun playBuiltinRes(ctx: Context, resName: String, vol01: Float, action: String = "preview"): Boolean {
        val rid = builtinResId(ctx, resName)
        if (rid == 0) return false
        val v = vol01.coerceIn(0f, 1f)
        customSndExecutor.execute {
            var mp: MediaPlayer? = null
            var holdMs = 3_000L
            var started = false
            try {
                /* ★ 3.23.7：进场先掐掉上一声自定义音（与文件播放同一条约束）。 */
                stopLive(liveCustom)
                liveCustom = null
                mp = MediaPlayer()
                val p: MediaPlayer = mp
                p.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                /* 走 openRawResourceFd 才能保住铃声通道（MediaPlayer.create 会退回媒体通道）；
                   wav 在 APK 里默认不压缩，fd 可用；个别机型/压缩包回落 create。 */
                var fdOk = false
                try {
                    ctx.resources.openRawResourceFd(rid)?.use { afd ->
                        p.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                        fdOk = true
                    }
                } catch (_: Throwable) {}
                if (!fdOk) {
                    try { p.release() } catch (_: Throwable) {}
                    val p2 = MediaPlayer.create(ctx.applicationContext, rid)
                        ?: throw IllegalStateException("create 返回 null")
                    mp = p2
                    try { p2.setVolume(v, v) } catch (_: Throwable) {}
                    p2.start()
                    liveCustom = p2
                    started = true
                    holdMs = holdMsFor(p2)
                    AppLog.add("[音效] $action → 内置音($resName, create) 音量=${(v * 100).toInt()}")
                } else {
                    p.setVolume(v, v)
                    p.prepare()
                    p.start()
                    liveCustom = p
                    started = true
                    holdMs = holdMsFor(p)
                    AppLog.add("[音效] $action → 内置音($resName) 音量=${(v * 100).toInt()} 时长=${holdMs}ms")
                }
            } catch (t: Throwable) {
                AppLog.add("[音效] $action 内置音**播不出来**（$resName / ${t.javaClass.simpleName}: ${t.message}）")
            }
            if (started) {
                /* ★ 3.26.189：同 [holdTillDone]，内置音不再被估短的 duration 掐半截。 */
                holdTillDone(mp, holdMs)
            }
            if (liveCustom === mp) liveCustom = null
            try { mp?.release() } catch (_: Throwable) {}
        }
        return true
    }

    /** 内置音效资源名 → raw 资源 id（0 = 不存在）。 */
    fun builtinResId(ctx: Context, resName: String): Int =
        try { ctx.resources.getIdentifier(resName, "raw", ctx.packageName) } catch (_: Throwable) { 0 }

    /** 动作 → 比亚迪官方音效资源；返回 0 表示没有专属音（走 succeed 兜底） */
    private fun officialRes(action: String, ok: Boolean): Int {
        if (!ok) return R.raw.byd_error
        return when (action) {
            "unlock", "near" -> R.raw.byd_unlock
            "lock", "far" -> R.raw.byd_lock
            "windows" -> R.raw.byd_closewin
            "find", "findcar", "flash" -> R.raw.byd_findcar
            "start", "off" -> R.raw.byd_flame                 // 点火 / 熄火同音（官方就这么一个）
            "ac_on", "ac_off" -> R.raw.byd_air
            else -> R.raw.byd_succeed                          // 后备箱等：官方无专属音 → 通用成功音
        }
    }

    /**
     * 播比亚迪官方提示音。
     * ⚠ 必须主线程：MediaPlayer 的回调（onCompletion / onError）投到当前线程 Looper，
     *   BLE 回调线程没有 Looper → 回调永远不来 → 实例泄漏。这里统一 post。
     */
    internal fun playOfficial(ctx: Context, action: String, ok: Boolean) {
        // ★★★ 3.20.90（用户「默认的控制提示音还是走媒体通道，自定义没问题」）：
        //   根因 = **顺序错了**。原来写的是
        //       mp = MediaPlayer.create(ctx, resId)   // create() 内部已经把实例 prepare 完了
        //       mp.setAudioAttributes(...RINGTONE)    // 对已 prepare 的实例**不生效**
        //   Android 要求 setAudioAttributes 必须在 prepare 之前 ⇒ 它一直保持 create 时的默认
        //   属性 USAGE_MEDIA，所以官方音全部走媒体通道；而自定义音那条是用
        //   `new MediaPlayer() → setDataSource → setAudioAttributes → prepare`，顺序对，所以正常。
        //   现在照自定义音的手工顺序重写，两条路都落在铃声道。
        val resId = officialRes(action, ok)
        Handler(Looper.getMainLooper()).post {
            var mp: MediaPlayer? = null
            try {
                /* ★★★ 3.23.46：**失败音必须听得见**。
                   手动点的自定义音最长可播 10 秒（`CUSTOM_SOUND_MAX_MS`）。如果动作在它播完之前
                   就失败（蓝牙 1~3 秒就有结论），官方失败音会和它叠在同一个铃声通道上 ——
                   「低-降」的否定音被盖住，用户听到的是一团糊，判定为"音效又坏了"。
                   成功音不掐：成功音和自定义音本来就是同一个意思，交给槽位互掐即可。 */
                if (!ok) {
                    stopLive(liveCustom)
                    liveCustom = null
                }
                /* ★ 3.23.7：进场先掐掉上一声官方音（连点/联动/两条 report 相邻时的叠音源）。 */
                stopLive(liveOfficial)
                liveOfficial = null
                mp = MediaPlayer()
                // ① 先定属性（必须在 setDataSource / prepare 之前）
                mp.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                // ② 再挂数据源。用 openRawResourceFd 而不是 android.resource:// URI ——
                //    后者要走 ContentResolver，个别 ROM 上对 raw 的映射不稳。
                val afd = ctx.applicationContext.resources.openRawResourceFd(resId)
                if (afd == null) { mp.release(); playTone(ctx, action, ok); return@post }
                val mine = mp
                afd.use { mine.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                mine.setOnCompletionListener { p ->
                    if (liveOfficial === p) liveOfficial = null
                    try { p.release() } catch (_: Throwable) {}
                }
                mine.setOnErrorListener { p, _, _ ->
                    if (liveOfficial === p) liveOfficial = null
                    try { p.release() } catch (_: Throwable) {}
                    playTone(ctx, action, ok)          // 官方音播不出来 → 合成音兜底
                    true
                }
                mine.prepare()
                mine.start()
                liveOfficial = mine
                AppLog.add("[音效] $action ok=$ok → 官方音 res=0x${Integer.toHexString(resId)}")
            } catch (t: Throwable) {
                try { mp?.release() } catch (_: Throwable) {}
                AppLog.add("[音效] $action 官方音**播不出来**（${t.javaClass.simpleName}: ${t.message}）→ 合成音兜底")
                playTone(ctx, action, ok)
            }
        }
    }

    private fun notify(ctx: Context, name: String, ok: Boolean, via: String, detail: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // ★ 3.14.99：渠道属性 immutable，要「锁屏也显示」只能换新渠道；旧渠道删掉
                //   避免设置里出现两个同名项。
                // ★ 3.24.76：旧渠道有两个（qinl_actions / qinl_actions_v2），一起清。
                // ★ 3.24.80：**纠正** —— lockscreenVisibility 是系统保留字段（AOSP 注释：
                //   Only modifiable by the system and notification ranker），App 写不进
                //   服务端，读回恒 -1000。换 id 真正解决的是"渠道被关掉后无法恢复"，
                //   不是锁屏可见性；锁屏可见靠 [setVisibility(PUBLIC)] + 系统两个开关。
                try { CHANNEL_ID_OLD.forEach { nm.deleteNotificationChannel(it) } } catch (_: Throwable) {}
                // ★★★ 3.24.76：**只在渠道不存在时创建**（原来每次 notify 都 delete+create）。
                //   为什么改：MIUI 对「删了立刻重建同名渠道」是按「更新已有渠道」处理的，
                //   immutable 属性（importance）会被静默忽略。渠道 id 已升到 _v3，第一次创建
                //   才能真写进去；之后用户若自己去系统里关掉，那是他的明确选择，不该每次
                //   控车又被覆盖回来。
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "控车动作反馈", NotificationManager.IMPORTANCE_DEFAULT).apply {
                            description = "每次解锁/锁车/空调等操作完成后提示结果（锁屏可见）"
                            setSound(null, null)   // 声音自己播（官方音频），不走渠道铃声
                            enableVibration(true)
                            // ★★★ 2026-10-02 / 3.24.80 注：这一行是**系统保留字段**，
                            //   写进去也不会被采纳（读回 -1000）。保留仅为兼容旧 ROM，
                            //   不要再用它判断锁屏可见性 —— 见类头注释。
                            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                            setShowBadge(true)
                        }
                    )
                }
            }
            // Android 13+ 通知权限没给 ⇒ 这条通知发不出去。
            // ★★★ 3.14.196（用户 2026-10-09：「**息屏状态下的解锁和锁车都要在通知栏里面显示。
            //   可以在 APP 里面让用户授予权限。**」）：
            //   这里**绝不能静默 return** —— 权限被拒时锁屏上什么都不会出现，
            //   而用户侧看到的只是"解锁成功了却毫无反馈"，会直接判定 App 坏了。
            //   ⇒ ① 留一行日志（作者端能查到是权限问题、不是没执行）；
            //     ② 设置页「保活 → 通知权限」那一项给出补授入口（见 WebBridge.permState / requestPerm）。
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                AppLog.add("动作通知未发出（缺「通知权限」）：$name（$via）" +
                    " —— 到 设置 → 保活 →「通知权限」补授后，息屏/锁屏上才能看到结果")
                return
            }

            // ★ 3.20.20：via 为空 = 不加「（通道）」括号 —— 复核结果通知直接就是结论句
            //   （「✓ 自动解锁 · 车辆蓝牙解锁成功」），与台账同一句话（用户定案）。
            val text = StringBuilder()
                .append(if (ok) "✓ " else "✗ ").append(name)
                .apply { if (via.isNotBlank()) append("（").append(via).append("）") }
                .append(if (detail.isBlank()) "" else " · $detail")
                .toString()
            val n: Notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setContentTitle(if (ok) "BYD 控车 · $name" else "BYD 控车 · $name 失败")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setAutoCancel(true)
                // ★★★ 3.24.76：原来是 `.setSilent(true)` —— 提示音本来就不走通知铃声
                //   （渠道 setSound(null,null) + 自己播官方音），这条是多余的；
                //   而 MIUI/HyperOS 会把 sound=null & vibrate=null 的通知归进「静默通知」分组，
                //   锁屏默认折叠。换成 setOnlyAlertOnce = 同一条 id 只提醒一次，语义等价、不进静默组。
                .setOnlyAlertOnce(true)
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
            // ★★★ 3.15.27（用户 2026-10-10）：默认**不注入**超级岛参数（SUPER_ISLAND_ENABLED=false）。
            //   带了 miui.focus.param 就会被 HyperOS 当焦点通知处理，参数校验不过即**整条丢弃**
            //   ⇒ 通知栏什么都不会出现（详见 SUPER_ISLAND_ENABLED 常量注释）。这里恢复普通通知。
            val island = if (SUPER_ISLAND_ENABLED && islandSupported(ctx)) buildIslandParam(name, ok, via) else null
            if (island != null) {
                try { n.extras.putString("miui.focus.param", island) } catch (_: Throwable) {}
            }
            // ★ 岛是「一条动态」：固定 id 更新同一条 —— 连续解锁不会在岛上堆一排，
            //   通知栏也同步只留最新一条（这正是灵动岛该有的样子）。
            nm.notify(ISLAND_NOTIFY_ID, n)
            if (island != null) diagIslandOnce(ctx)
            // ★ 3.15.27：首次发通知时打一条渠道自检 —— 下次出问题时一眼分清是「渠道被禁」还是别的。
            diagChannelOnce(ctx)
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

    /**
     * ★★★ 3.15.27（用户 2026-10-10：「控制成功、控制失败都不会通知」）：
     *   **默认关闭超级岛注入** —— 这是「控车通知在通知栏里什么都不出现」的真因。
     *
     * 为什么必须默认关（不是权限问题，是代码问题）：
     *   一旦通知的 extras 里带了 `miui.focus.param`，小米 HyperOS 就**把这条通知按「焦点通知 /
     *   超级岛」通道处理**，而不再走普通通知通道。而超级岛要能用，前提是**应用已在小米开发者
     *   平台「开通超级岛服务」并报备 business / 通过《模板库》校验**（官方《超级岛开发指南》
     *   + 常见 Q&A 明文要求）。本 App 是第三方自签名应用，**没有开通该服务**，`param_island`
     *   的字段（islandProperty/bigIslandArea/imageTextInfoLeft…）也是在**没有官方模板库的情况下自拟的**
     *   ⇒ 系统对这条通知的「岛参数」校验不通过 ⇒ **整条通知被丢弃**（既不上岛、也不进通知栏）。
     *   对照：前台服务通知（`qinl_ble_service_v4`）**不带** focus.param，一直显示正常 —— 这正好
     *   坐实了「带 focus.param 就没了」。
     *
     * ⇒ 结论：**先保证「控车结果一定出现在通知栏」这条底线**，恢复为标准普通通知。
     *   超级岛作为**可选增强**保留在代码里（[buildIslandParam]/[islandSupported]/[diagIslandOnce]
     *   全部原样保留）。将来若在小米平台开通了超级岛服务、并按《模板库》把 param_island 改成
     *   合规模板，把这里改回 true 即可启用。
     *   ⚠ 不要只改回 true 就发版 —— 未开通服务时它会重新把通知吞掉（本次就是教训）。
     */
    private const val SUPER_ISLAND_ENABLED = false

    /** 诊断日志限频（只打一次，避免每次控车都刷屏）。 */
    @Volatile
    private var islandDiagLogged = false

    /** 渠道自检日志限频（只打一次）。 */
    @Volatile
    private var channelDiagLogged = false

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

    /**
     * 渠道自检（限频一次）：确认「控车动作反馈」渠道确实创建成功、且未被系统/用户封禁。
     * 下次若又出现「控车通知看不到」，这条日志能一眼分辨是「渠道被禁」还是「岛参数吞了通知」。
     *
     * ★★★ 3.24.80：补上**真正决定锁屏看不看得到**的三个读数（原来只读了渠道的
     *   lockscreenVisibility，而那是系统保留字段，恒 -1000，看了只会误导）：
     *     · `lock_screen_show_notifications`      —— 锁屏通知总开关（1 开 / 0 关）
     *     · `lock_screen_allow_private_notifications` —— 锁屏是否显示内容（1 显示 / 0 隐藏）
     *     · POST_NOTIFICATIONS 运行时权限（Android 13+ 没给就一条都发不出去）
     */
    private fun diagChannelOnce(ctx: Context) {
        if (channelDiagLogged) return
        channelDiagLogged = true
        Thread {
            try {
                // minSdk 25：Android 7.1 没有通知渠道，getNotificationChannel 是 API 26 方法。
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    AppLog.add("控车通知自检：Android 7.x 无渠道概念，跳过渠道读数")
                    return@Thread
                }
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val ch = nm.getNotificationChannel(CHANNEL_ID)
                fun sec(k: String): Int = try {
                    android.provider.Settings.Secure.getInt(ctx.contentResolver, k, -1)
                } catch (_: Throwable) { -1 }
                val lsShow = sec("lock_screen_show_notifications")
                val lsPriv = sec("lock_screen_allow_private_notifications")
                val postPerm = if (Build.VERSION.SDK_INT >= 33) {
                    ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                } else true
                AppLog.add(
                    "控车通知自检：渠道=$CHANNEL_ID 存在=${ch != null} " +
                        "重要级=${ch?.importance ?: -1} " +
                        "封禁=${ch?.importance == NotificationManager.IMPORTANCE_NONE} " +
                        "通知权限=${if (postPerm) "已授" else "未授（Android 13+ 必须，去 设置→保活 补授）"} " +
                        "锁屏通知开关=$lsShow（1=显示 0=不显示 -1=ROM 查不到）" +
                        "锁屏显示内容=$lsPriv（1=显示 0=隐藏敏感内容 -1=ROM 查不到）" +
                        "通知总开关=${nm.areNotificationsEnabled()} " +
                        "渠道锁屏值=${ch?.lockscreenVisibility ?: -1}" +
                        "（系统保留字段，App 写不进，-1000 是正常值，别拿它当判据）" +
                        "超级岛开关=$SUPER_ISLAND_ENABLED"
                )
            } catch (_: Throwable) {}
        }.start()
    }

    /** 各动作专属音效（后台线程；ToneGenerator 实例用完必须 release） */
    private fun playTone(ctx: Context, action: String, ok: Boolean) {
        Thread {
            var tg: ToneGenerator? = null
            try {
                /* ★ 3.23.7：ToneGenerator 同样会叠 —— 两个实例同时播会破音，
                   而且进程内 ToneGenerator 句柄有限，连点几十次后新实例会直接抛异常（"没声了"）。
                   进场先掐掉上一声。 */
                stopLive(liveTone)
                liveTone = null
                tg = ToneGenerator(AudioManager.STREAM_RING, 80)
                liveTone = tg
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
                    "trunk_open", "trunk_close", "frunk_open", "frunk_close" -> {  // 后备箱/前备箱：三连短音
                        repeat(3) { beep(ToneGenerator.TONE_CDMA_PIP, 90, 110) }
                    }
                    "ac_on", "ac_off" -> { // 空调：长确认音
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
            } catch (t: Throwable) {
                AppLog.add("[音效] $action 合成音兜底也失败（${t.javaClass.simpleName}: ${t.message}）")
            } finally {
                if (liveTone === tg) liveTone = null
                try { tg?.release() } catch (_: Throwable) {}
            }
        }.start()
    }
}
