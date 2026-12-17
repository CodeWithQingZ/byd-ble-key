package com.qinl.car.pub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * ★★★ 客户需求（2026-10-29）：「报警要通知栏 + 首页警示」。
 *
 * 这是**报警**，不是「动作结果」——两者必须分开，混在一起就会毁掉任意一边：
 *   · [ActionFeedback]（渠道 `qinl_actions_v3`，IMPORTANCE_DEFAULT + `setOnlyAlertOnce(true)` + 固定 id 3101）
 *     是"你刚点的那个按钮成没成"，一条盖一条、不响不震、3 秒后没人在意；
 *   · 报警是"出事了，你得看一眼"，需要响、需要留在通知栏、需要点得进去（这里用独立渠道 + 独立 id
 *     + contentIntent 跳首页）。
 * ⇒ 不复用 ActionFeedback 的 id/渠道（渠道的 importance 创建后不可改，混用只会两头不讨好）。
 *
 * 为什么报警判定**不能只吃迟到的云端车况**（3.15.17 的教训）：
 *   3.14.x 那版"锁车后 60 秒云端复核，没锁上就循环响铃"是被用户投诉删掉的 ——
 *   车机上报有滞后，复核拿到的是上一帧的 locked=false，把"其实锁上了"报成"没锁上"。
 *   ⇒ 本类只做"呈现层"，**判据由调用方给**，调用方必须拿新鲜事实（门控用的门/箱状态、
 *     锁车复核的确认结论），不许拿"未确认"当"确认失败"。
 *
 * 状态模型（首页警示条据此显示，**不是一次性事件**）：
 *   [current] = 当前仍未处理的那条报警。之所以要存状态而不是只发通知：
 *   主界面不在时（锁屏卡 / 后台路径）[com.qinl.car.pub.wui.WebBridge] 的 push 直接丢，
 *   用户回到 App 时如果只能靠"推送有没有收到"，警示条就会永远是空的。
 *   ⇒ 双轨：push 只负责"立刻刷一下"，[currentJson] 负责"回前台补一次"。
 */
object AlarmCenter {

    /** 独立渠道：HIGH + 默认铃声提示音 + 长震动。**不要**跟动作反馈渠道混用。
     *  ★ 3.20.83：报警通知声音改走「铃声」通道（RingtoneManager.TYPE_RINGTONE / USAGE_NOTIFICATION_RINGTONE）。
     *    渠道声音创建时定死、不可改，故升版渠道 ID 强制重建；旧渠道在 ensureChannel 里顺手删掉。
     *  ★★★ 3.24.76：v2 → v3。原因同 ActionFeedback —— 渠道 immutable，且 MIUI 把
     *    「删了立刻重建同名渠道」当更新处理，lockscreenVisibility 一直没写进去。
     *    另外把「是否振动」**编进渠道 id**（v3 / v3_nv）：原来靠 shouldVibrate() 不等就删建
     *    同名渠道，每切一次振动就把锁屏可见性又弄丢一次。 */
    const val CHANNEL_ID = "qinl_alarm_v3"

    /** 同上，但**无振动**（用户把「锁车警告震动」关了就走这个渠道）。 */
    const val CHANNEL_ID_NOVIB = "qinl_alarm_v3_nv"

    /**
     * ★ 3.20.51（用户：「报警提示跟全局静音走」）：静音渠道。
     * 渠道的声音是**创建时定死、不可改**的（Android 渠道 immutable），
     * 所以"跟着全局静音开关走"只能双渠道切换：
     * 音效总开关开 → 原渠道（响）；关 → 这个静音渠道（同样 HIGH 弹横幅+振动，只是不响）。
     */
    // ★ 审查报告13-1（3.26.207）：mute2 建渠道时漏 setSound(null,null) → 默认吃系统通知音，
    //   「静音」照样响。声音是渠道 immutable 属性，只能升 id 重建（mute3）。
    const val CHANNEL_MUTE_ID = "qinl_alarm_mute3"

    /** 旧报警渠道（v1/v2 + 旧静音 mute1/mute2）—— 建新渠道时一并清掉。 */
    private val CHANNEL_ID_OLD = arrayOf("qinl_alarm_v1", "qinl_alarm_v2", "qinl_alarm_mute1", "qinl_alarm_mute2")

    /** 固定 id：报警永远只有一条通知（新的覆盖旧的），不在通知栏堆一串历史。 */
    private const val NOTIFY_ID = 3201

    /** 同一类报警在这么短时间内不重复响铃（只更新内容）——门开着会每次判定都命中，不压会刷屏。 */
    private const val MIN_GAP_MS = 60_000L

    @Volatile
    private var current: Alarm? = null

    /** key → 上次响铃时间。 */
    private val lastRingAt = ConcurrentHashMap<String, Long>()

    data class Alarm(val key: String, val title: String, val detail: String, val at: Long)

    const val alarmKeyLockBlocked = "lock_blocked"   // 自动锁车被车况门控拦下（门/箱没关好、在行驶）
    const val alarmKeyLockFailed = "lock_failed"     // 锁车复核确认"没锁上"

    /**
     * 报一条报警。
     *
     * @param key     报警类型（去重键）。同类 60 秒内只响一次铃、但内容照更新。
     * @param title   一句话标题（通知标题 + 警示条主文案）
     * @param detail  细节（为什么、怎么处理）
     */
    fun raise(ctx: Context, key: String, title: String, detail: String) {
        val now = System.currentTimeMillis()
        val a = Alarm(key, title, detail, now)
        current = a
        AppLog.add("[报警] $title${if (detail.isBlank()) "" else " · $detail"}")

        val quiet = (now - (lastRingAt[key] ?: 0L)) < MIN_GAP_MS
        if (!quiet) lastRingAt[key] = now
        notify(ctx, a, silent = quiet)
        /* ★★★ 3.26.03（用户「后备箱没关有提醒，但是手机不报警铃声没有响；车门没锁铃声会响」）：
           **谁该自己出声，改由 [needsOwnSound] 定，不再看"自定义铃声"开关。**

           病历：`lock_blocked`（自动锁车被门/箱没关好拦下）这条路
             · 3.21.88 起 `ActionFeedback.blocked()` 明确**不播提示音**（"拦下=没发指令"）；
             · 于是唯一的出声途径只剩通知渠道；
             · 而旧代码还要 `lockAlarmSoundOn()` = 用户手动开「自定义铃声」+ 选过音效，
               这个开关**默认关**（现场诊断包 `锁车没锁好·自定义铃声 = 0`）；
             ⇒ 后备箱没关：通知弹了、首页警示条也亮了，**一声不响**。
           对照 `lock_failed`（锁车指令发了但复核没锁上）：`ActionFeedback.autoResult(false)`
           会播失败音，所以用户"车门没锁能听到声"。

           ⇒ 现在 `lock_blocked` **无条件自己播**（仍受全局静音约束、仍走 60s 去重）；
             没选自定义音效就播系统默认铃声（见 [playLockAlarmSound] 的兜底）。 */
        if (!quiet && needsOwnSound(ctx, key)) playLockAlarmSound(ctx)
        pushToUi(ctx)
    }

    /**
     * ★ 2026-11-02：锁车「没锁好」报警自定义铃声用的音效 act 标识
     * （与 app.js 调 pickSound("lock_alarm") 的实参、WebBridge 落盘文件名完全一致）。
     */
    private const val LOCK_ALARM_SND_ACT = "lock_alarm"

    /**
     * ★★★ 3.26.03：**这条报警必须由 App 自己出声**（不靠通知渠道、不靠动作音效）。
     *
     * 只有 [alarmKeyLockBlocked] —— 自动锁车被「门/箱没关好」拦下。
     *   · 3.21.88 起 `ActionFeedback.blocked()` 故意不播提示音（拦下 ≠ 执行失败）；
     *   · 通知渠道的声音在部分机型/部分用户手里是哑的（渠道 immutable，一旦被关就改不回来）；
     *   ⇒ 不自己播就真的没有任何声音。
     *
     * ⚠ 为什么**不包括** [alarmKeyLockFailed]：那条路上 `ActionFeedback.autoResult(false)`
     *   已经播过失败音，再加一声就是双响（用户投诉过的老问题）。
     */
    private fun needsOwnSound(ctx: Context, key: String): Boolean =
        key == alarmKeyLockBlocked && lockAlarmSoundEnabled(ctx)

    /** 3.26.03：系统默认铃声兜底（用户没选自定义音效时用）。 */
    @Volatile private var sysRingtone: android.media.Ringtone? = null

    /* ★★★ 3.24.41（用户「所有的自定义音效，能不能加入我们内置音效」）：
       锁车报警这一路原来只认 filesDir 里的用户文件，内置音效库选了也用不上。
       现在 `qinl_btnsnd/id.lock_alarm` 为 `builtin:<res>` 时同样生效。 */
    private fun lockAlarmBuiltinRes(ctx: Context): String = try {
        val id = ctx.getSharedPreferences("qinl_btnsnd", Context.MODE_PRIVATE)
            .getString("id.$LOCK_ALARM_SND_ACT", "") ?: ""
        if (id.startsWith(com.qinl.car.pub.ActionFeedback.BUILTIN_PREFIX))
            id.substring(com.qinl.car.pub.ActionFeedback.BUILTIN_PREFIX.length) else ""
    } catch (_: Throwable) { "" }

    /**
     * 锁车「没锁好」报警是否出声（AdvancedConfig.notify.lockAlarmSoundEnable）。
     *
     * ★★★ 3.26.150（2026-12-07 用户实报「报警铃声开关失效」）：
     *   3.26.03 为了修「后备箱没关一声不响」，把这个开关降级成**只管音源**——
     *   关着也播系统默认铃声。结果开关形同虚设：用户关掉它，报警照样响。
     *
     *   现在语义改回「**关 = 完全不响**」，默认值同步改成 1：
     *     · 开（默认）⇒ 一定有声音：选过自定义音效播自定义，没选播系统默认铃声；
     *     · 关        ⇒ 完全不出声：通知走静音渠道（照弹、照振动）、首页警示条照亮。
     *   既保住 3.26.03 的「该响的时候一定响」，又让「想静音」真的能静下来。
     */
    private fun lockAlarmSoundEnabled(ctx: Context): Boolean =
        try { com.qinl.car.pub.AdvancedConfig.bool("notify.lockAlarmSoundEnable") } catch (_: Throwable) { true }

    /** 自定义音效文件（与 WebBridge.pickSound("lock_alarm") 落盘路径完全一致：filesDir/btn_custom_sound__lock_alarm）。 */
    private fun lockAlarmSoundFile(ctx: Context): java.io.File =
        java.io.File(ctx.filesDir, "btn_custom_sound__$LOCK_ALARM_SND_ACT")

    /** 顶栏音效总开关是否开着（真 = 有声；3.20.49「静音要对 APP 所有音效生效」）。 */
    private fun globalSoundOn(ctx: Context): Boolean =
        try { com.qinl.car.pub.ActionFeedback.soundEnabled(ctx) } catch (_: Throwable) { true }

    /**
     * ★★★ 3.26.03：**用不用自定义音效**（不再决定"响不响"）。
     *
     * 旧语义是"本开关关 = 报警不响"，现场后果就是后备箱没关一声不响（诊断包 `= 0`）。
     * 现在它只决定**音源**：
     *   · 开 + 选过音效（文件或内置） ⇒ 播用户选的那段；
     *   · 其余（关 / 开了但没选）      ⇒ 播系统默认铃声（[playSystemRingtoneFallback]）；
     *   · 全局音效总开关关              ⇒ 一律不响（由调用处 [globalSoundOn] 拦）。
     */
    private fun useCustomSound(ctx: Context): Boolean =
        lockAlarmSoundEnabled(ctx) &&
            (lockAlarmSoundFile(ctx).isFile || lockAlarmBuiltinRes(ctx).isNotEmpty())

    /** 正在播的锁车报警自定义音（再响一次前先掐掉上一次，免得两段叠在一起）。 */
    @Volatile private var lockAlarmMp: android.media.MediaPlayer? = null

    /** ★ 3.21.48：超长自定义音的截断任务（播到 10 秒强制停），完成/出错/重播时都要撤掉。 */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lockAlarmStop: Runnable? = null

    private fun cancelLockAlarmStop() {
        lockAlarmStop?.let { try { mainHandler.removeCallbacks(it) } catch (_: Throwable) {} }
        lockAlarmStop = null
        // ★ 3.26.03：系统铃声兜底那一路也要一起停（它同样挂在 lockAlarmStop 上）
        sysRingtone?.let { runCatching { it.stop() } }
        sysRingtone = null
    }

    /**
     * ★★★ 3.26.03：**系统默认铃声兜底**。
     *
     * 用户没开「自定义铃声」/ 开了但没选音效时走这里 —— 出一条报警就一定要有声音，
     * 不能再因为"用户没配过音效"就静默（现场就是这么一声不响的）。
     *
     * 口径：
     *   · 优先 `TYPE_RINGTONE`（来电铃声，穿透力最强，与通知渠道同一套音源）；
     *   · 取不到退 `TYPE_NOTIFICATION`；
     *   · 播 10 秒强制停（与自定义音效同一上限，见 `CUSTOM_SOUND_MAX_MS`）。
     */
    private fun playSystemRingtoneFallback(ctx: Context) {
        try {
            cancelLockAlarmStop()
            val rm = android.media.RingtoneManager::class.java
            val uri = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE)
                ?: android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
            if (uri == null) {
                AppLog.add("[报警] 铃声未播：系统没设默认铃声（自定义音效也没选）")
                return
            }
            val rt = android.media.RingtoneManager.getRingtone(ctx.applicationContext, uri)
            if (rt == null) {
                AppLog.add("[报警] 铃声未播：getRingtone 返回 null")
                return
            }
            runCatching {
                rt.audioAttributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            }
            sysRingtone = rt
            rt.play()
            AppLog.add("[报警] 铃声起播（未选自定义音效 → 系统默认铃声兜底）")
            val r = Runnable {
                if (sysRingtone === rt) {
                    runCatching { rt.stop() }
                    sysRingtone = null
                }
                lockAlarmStop = null
            }
            lockAlarmStop = r
            mainHandler.postDelayed(r, com.qinl.car.pub.ActionFeedback.CUSTOM_SOUND_MAX_MS)
        } catch (t: Throwable) {
            AppLog.add("[报警] 系统铃声兜底异常：" + t.javaClass.simpleName + " " + t.message)
            cancelLockAlarmStop()
        }
    }

    /**
     * 单独播放自定义音效（通知渠道静音，这里补一声自定义报警音）。
     * ⚠ 用 prepareAsync，不用 prepare —— raise() 有从主线程（WebBridge/UI）进来的路径，
     *   同步 prepare 会在主线程做 I/O + 解码器握手，选到大文件时直接卡 UI。
     */
    private fun playLockAlarmSound(ctx: Context) {
        /* ★★★ 3.24.93（用户 2026-11-22「走远不锁车也不报警」）：
           这一路原来**一行日志都不写** —— 诊断包里只看到 `[报警] 车没锁上…`，
           根本分不出「铃声没选/被静音掐掉」和「播了但系统静音」。
           以后每次起播/放弃都留一行，出问题一眼能定位到哪一步。 */
        /* ★★★ 3.26.03：全局静音（顶栏音效总开关关掉）时不出声 —— 这条以前由
           [lockAlarmSoundOn] 顺带保证，现在那条链不再参与，必须在这里显式拦。 */
        if (!globalSoundOn(ctx)) {
            AppLog.add("[报警] 铃声未播：全局音效总开关是关的")
            return
        }
        /* ★★★ 3.26.03：**没选自定义音效不等于不响** —— 退回系统默认铃声。
           旧代码到这里就 `return` 了，这才是"后备箱没关一声不响"的最后一环。 */
        if (!useCustomSound(ctx)) {
            AppLog.add("[报警] 未启用自定义音效（开关关 / 没选过）→ 系统默认铃声兜底")
            playSystemRingtoneFallback(ctx)
            return
        }
        val builtin = lockAlarmBuiltinRes(ctx)
        val f = lockAlarmSoundFile(ctx)
        cancelLockAlarmStop()
        try { lockAlarmMp?.let { runCatching { it.stop() }; runCatching { it.release() } } } catch (_: Throwable) {}
        lockAlarmMp = null
        try {
            val mp = android.media.MediaPlayer()
            lockAlarmMp = mp
            mp.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mp.setOnPreparedListener { p ->
                val okStart = runCatching { p.start() }.isSuccess
                AppLog.add(
                    "[报警] 铃声起播" + (if (okStart) "成功" else "失败") +
                        "（" + (if (builtin.isNotEmpty()) "内置 $builtin" else "自定义 " + f.name) + "）"
                )
                // ★★★ 3.21.48（用户 2026-11-06「自定义音效按用户文件时长播，最长 10 秒」）：
                //   本路径靠 onCompletion 自然释放，用户选一段 30 秒的铃声就会响 30 秒。
                //   超过 10 秒的，到点强制停 —— 与按钮音 [com.qinl.car.pub.ActionFeedback.holdMsFor] 同一口径。
                val dur = runCatching { p.duration.toLong() }.getOrDefault(-1L)
                if (dur > com.qinl.car.pub.ActionFeedback.CUSTOM_SOUND_MAX_MS) {
                    val r = Runnable {
                        if (lockAlarmMp === p) {
                            runCatching { p.stop() }
                            runCatching { p.release() }
                            lockAlarmMp = null
                        }
                        lockAlarmStop = null
                    }
                    lockAlarmStop = r
                    mainHandler.postDelayed(r, com.qinl.car.pub.ActionFeedback.CUSTOM_SOUND_MAX_MS)
                }
            }
            mp.setOnCompletionListener { p ->
                cancelLockAlarmStop()
                runCatching { p.release() }
                if (lockAlarmMp === p) lockAlarmMp = null
            }
            mp.setOnErrorListener { p, what, extra ->
                AppLog.add("[报警] 铃声播放出错：what=$what extra=$extra")
                cancelLockAlarmStop()
                runCatching { p.release() }
                if (lockAlarmMp === p) lockAlarmMp = null
                true
            }
            if (builtin.isNotEmpty()) {
                val rid = com.qinl.car.pub.ActionFeedback.builtinResId(ctx, builtin)
                if (rid == 0) throw IllegalStateException("内置音效不存在：$builtin")
                ctx.resources.openRawResourceFd(rid)?.use { afd ->
                    mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                } ?: throw IllegalStateException("openRawResourceFd 为 null：$builtin")
            } else {
                mp.setDataSource(f.absolutePath)
            }
            mp.prepareAsync()
        } catch (t: Throwable) {
            AppLog.add("[报警] 铃声起播异常：" + t.javaClass.simpleName + " " + t.message)
            cancelLockAlarmStop()
            runCatching { lockAlarmMp?.release() }
            lockAlarmMp = null
        }
    }

    /** 解除报警。key = null 表示"清掉全部"（用户点「知道了」）。 */
    fun clear(ctx: Context, key: String? = null) {
        val c = current ?: return
        if (key != null && c.key != key) return
        current = null
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFY_ID)
        } catch (_: Throwable) {
        }
        AppLog.add("[报警] 已解除：${c.title}")
        pushToUi(ctx)
    }

    /** 是否有未解除的报警。 */
    fun has(): Boolean = current != null

    /** 给首页警示条的状态（页面加载时主动拉一次，不依赖 push）。 */
    fun currentJson(): String = try {
        val c = current
        if (c == null) JSONObject().put("on", false).toString()
        else JSONObject()
            .put("on", true)
            .put("key", c.key)
            .put("title", c.title)
            .put("detail", c.detail)
            .put("at", c.at)
            .toString()
    } catch (_: Throwable) {
        JSONObject().put("on", false).toString()
    }

    /** 报警清单（给页面用；目前单条，保留数组便于以后扩展）。 */
    fun listJson(): String = try {
        val arr = JSONArray()
        current?.let {
            arr.put(JSONObject().put("key", it.key).put("title", it.title).put("detail", it.detail).put("at", it.at))
        }
        JSONObject().put("alarms", arr).toString()
    } catch (_: Throwable) {
        JSONObject().put("alarms", JSONArray()).toString()
    }

    private fun pushToUi(ctx: Context) {
        // 主界面不在时返回 false，不影响报警本身（首页回来时用 currentJson 补）
        try {
            com.qinl.car.pub.wui.WebBridge.pushAlarm(currentJson())
        } catch (_: Throwable) {
        }
    }

    // ───────────────────────── 通知 ─────────────────────────

    private fun notify(ctx: Context, a: Alarm, silent: Boolean) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // ★ 3.20.51：全局静音（顶栏音效总开关关掉）⇒ 报警走静音渠道 ——
            //   通知照样弹、照样振动，只是不响。
            // ⚠ 2026-11-02 修极性：`ActionFeedback.soundEnabled()` 真 = 音效**开**
            //   （`setSoundEnabled` 直接把 on 写进 sound_enabled；前端 renderSound 也按 `st.sound === true` 画"开"）。
            //   3.20.51 起这里写成 `val muted = soundEnabled(...)`，于是**默认（音效开）反而走静音渠道**：
            //   报警一声不响，把总开关关了倒响 —— 两头都反。现取反。
            val muted = try { !com.qinl.car.pub.ActionFeedback.soundEnabled(ctx) } catch (_: Throwable) { false }
            // ★ 2026-11-02：锁车报警自定义铃声开启且已选音效时，本通知走静音渠道（不响系统提示音），
            //   由 playLockAlarmSound 单独播自定义音，避免双响；通知照常弹 + 振动。
            /* ★★★ 3.26.03：判据从「开了自定义铃声且选过音效」改成「这条报警由 App 自己出声」——
               没选音效时 App 播的是系统铃声兜底（见 [playSystemRingtoneFallback]），
               所以通知**必须**静音，否则又是一声系统提示音 + 一声 App 铃声的双响。 */
            val customLock = needsOwnSound(ctx, a.key) && globalSoundOn(ctx)
            /* ★★★ 3.26.150：用户把这条报警关掉了 ⇒ 通知也必须走静音渠道。
               否则 App 不播铃了，通知渠道自己还会响一声系统提示音，开关还是无效。 */
            val alarmOffByUser = a.key == alarmKeyLockBlocked && !lockAlarmSoundEnabled(ctx)
            // ★ 3.24.76：振动选择编进渠道 id（见 CHANNEL_ID_NOVIB 注释）——
            //   不再为了改振动去删建同名渠道，否则每切一次振动就把锁屏可见性弄丢一次。
            val wantVib = try {
                com.qinl.car.pub.AdvancedConfig.bool("notify.lockAlarmVibrate")
            } catch (_: Throwable) { true }
            val chId = when {
                customLock -> CHANNEL_MUTE_ID
                muted -> CHANNEL_MUTE_ID
                alarmOffByUser -> CHANNEL_MUTE_ID
                wantVib -> CHANNEL_ID
                else -> CHANNEL_ID_NOVIB
            }
            ensureChannel(ctx, nm, chId)

            // Android 13+ 没给通知权限 ⇒ 发不出去。这里**不静默吞**（留一行日志），
            // 首页警示条仍然会亮 —— 那是不依赖权限的那条路径。
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                AppLog.add("[报警] 通知未发出（缺通知权限），仅首页警示条：${a.title}")
                return
            }

            val text = if (a.detail.isBlank()) a.title else "${a.title} · ${a.detail}"
            val b = NotificationCompat.Builder(ctx, chId)
                .setContentTitle("⚠ ${a.title}")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setShowWhen(true)
                .setWhen(a.at)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(ctx))
            /* ★ 3.24.76：setOnlyAlertOnce 的语义就是「同一条 id 只提醒一次，后续只更新内容」，
               正好等于原来 setSilent 想要的"60 秒内同类重复不响铃"，但不会被打成静默通知
               （MIUI/HyperOS 会把静默通知在锁屏折叠）。 */
            if (silent) b.setOnlyAlertOnce(true)
            // ★ 2026-11-02：minSdk=25，Android 7.1 没有通知渠道 —— ensureChannel() 直接 return，
            //   CHANNEL_MUTE_ID 那层"静音"根本不存在，通知会自己响一遍系统默认提示音，
            //   再叠上 playLockAlarmSound 的自定义音 = 双响。这里对 7.x 显式掐掉通知自带声音。
            if (customLock && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) b.setSound(null)
            nm.notify(NOTIFY_ID, b.build())
        } catch (_: Throwable) {
        }
    }

    private fun ensureChannel(ctx: Context, nm: NotificationManager, chId: String = CHANNEL_ID) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        // ★ 3.24.76：旧渠道（v1 / v2 / mute1）一次清干净，系统设置里不留同名脏项。
        try { CHANNEL_ID_OLD.forEach { nm.deleteNotificationChannel(it) } } catch (_: Throwable) {}
        /* ★ 3.24.76：**渠道已存在就不动**。
           原来这里会因为 `shouldVibrate() != wantVib` 而删掉同名渠道重建 —— 那样每次切
           「锁车警告震动」，都会让已固化的 lockscreenVisibility 再丢一次（MIUI 把"删了立刻
           重建同名"当更新处理，immutable 属性不生效）。现在振动已经编进渠道 id（v3 / v3_nv），
           两个渠道各自属性固定，谁都不用再删。 */
        if (try { nm.getNotificationChannel(chId) } catch (_: Throwable) { null } != null) return
        // 静音渠道仍然振动（它的语义只是"不响"）；无振动渠道 = 用户关掉了震动。
        val vib = chId != CHANNEL_ID_NOVIB
        val chName = when (chId) {
            CHANNEL_ID -> "车辆报警"
            CHANNEL_ID_NOVIB -> "车辆报警（无振动）"
            else -> "车辆报警（静音）"
        }
        val ch = NotificationChannel(chId, chName, NotificationManager.IMPORTANCE_HIGH).apply {
            description = "车没锁上、车门/后备箱没关好这类需要你看一眼的情况"
            // ★ 3.24.80 注：系统保留字段，App 写不进（AOSP：Only modifiable by the system
            //   and notification ranker），读回恒 -1000；锁屏可见看通知本体 + 系统开关。
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(vib)
            if (vib) vibrationPattern = longArrayOf(0, 300, 160, 300)
            enableLights(true)
            setShowBadge(true)
            // ★ 3.20.83：报警通知声音走「铃声」通道（TYPE_RINGTONE + USAGE_NOTIFICATION_RINGTONE），
            //   与控车动作反馈统一走铃声；静音渠道（3.20.51）不给声音 —— 它存在的意义就是不响。
            //   ★ 审查报告13-1（3.26.207）：不 setSound(null,null) 时渠道默认吃**系统默认通知音**，
            //   「静音」渠道照样响 —— 必须显式置空。
            if (chId != CHANNEL_MUTE_ID) {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                if (uri != null) {
                    setSound(
                        uri,
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                }
            } else {
                setSound(null, null)
            }
        }
        try {
            nm.createNotificationChannel(ch)
        } catch (_: Throwable) {
        }
    }

    /** 点通知 = 打开 App（落到首页，警示条在那儿）。 */
    private fun openAppIntent(ctx: Context): PendingIntent? = try {
        val i = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        PendingIntent.getActivity(
            ctx, 3201, i,
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
    } catch (_: Throwable) {
        null
    }
}
