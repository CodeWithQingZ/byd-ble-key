package com.qinl.car.pub

/**
 * ★★★ 3.20.8（用户 2026-10-25 01:10）：
 *   「音效自定义后还是会播放默认音效加自定义音效，应该直接播放自定义音效的」。
 *
 *   ── 为什么会有两个声音 ──────────────────────────────────────────
 *   一次手动按键的音效其实有**两条独立的路**：
 *     ① 前端点击 → `WebBridge.playBtnSound()` → MediaPlayer 播**自定义**文件；
 *     ② 动作结束后 → `ActionFeedback.report()` → MediaPlayer 播**比亚迪官方**音
 *        （unlock→byd_unlock / lock→byd_lock / 失败→byd_error …）。
 *   ②本来是为**自动控车**（靠近解锁 / 走远锁车 / 通知栏 / 锁屏卡）做的 ——
 *   那些场景根本没有"按钮"，也就没有①。但手动按键时两条都跑 ⇒ 先来自定义、
 *   紧跟着来官方音，用户听到的就是"自定义 + 默认"叠在一起。
 *
 *   ── 记什么 ───────────────────────────────────────────────────
 *   只记「哪个按钮的自定义音刚刚真的播过」。`ActionFeedback` 播官方音之前问一句：
 *   同一个动作在 [WINDOW_MS] 内刚播过自定义音 ⇒ 这一声**让给自定义音**，官方音不再响。
 *   · 按按钮 → 只响自定义音（不再叠官方音）；
 *   · 自动解锁 / 锁屏卡按钮 / 通知栏按钮 → 没播过自定义音 ⇒ 官方音照常响（行为零变化）；
 *   · 没配自定义音的按钮 → `playBtnSound` 返回 miss、不会 mark ⇒ 官方音照常响。
 *   窗口取 10 秒：手动动作从点击到出结果（蓝牙握手/云端兜底）实测 1~8 秒，
 *   10 秒足够覆盖，又不会把「很久之后再来的另一声」也吞掉。
 */
object BtnSoundMark {

    /** 自定义音播过之后，多久内的同动作官方音让位（ms）。 */
    private const val WINDOW_MS = 10_000L

    /** act → 最近一次自定义音播放时刻。键只用白名单化后的 act（见 WebBridge.sndSafeAct）。 */
    private val lastAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 记录「这个按钮的自定义音刚播过」。act 为空（老调用点，落全局文件）时不记 —— 无法归属到具体动作。 */
    fun mark(act: String) {
        val a = act.trim()
        if (a.isEmpty()) return
        lastAt[a] = System.currentTimeMillis()
    }

    /** 这个动作的自定义音是否刚播过（⇒ 官方音应当让位）。 */
    fun justPlayed(act: String): Boolean {
        val a = act.trim()
        if (a.isEmpty()) return false
        val t = lastAt[a] ?: return false
        return System.currentTimeMillis() - t <= WINDOW_MS
    }

    /**
     * ★★★ 3.23.46：**撤销标记** —— 自定义音其实没播出来（解码失败 / 通道被占 / 文件损坏）。
     *
     * 现场为什么必须补：`WebBridge.playBtnSound` 是「先 mark、再异步播」，
     * 而且它对前端恒返回 "ok"（前端因此不会再放 WebAudio 默认音）。
     * 一旦异步那段失败，结果是**两头都不响**：
     *   · 自定义音没出来；
     *   · 3~8 秒后动作完成调 `ActionFeedback.report`，看到标记 ⇒ 官方音「让位」也不响。
     * 用户看到的就是「点了解锁，车开了，一点声音都没有」——
     * 正是"音效有时候失效"里最像 bug 的一条。失败时把标记撤掉，让 report 正常出声。
     */
    fun clear(act: String) {
        val a = act.trim()
        if (a.isEmpty()) return
        lastAt.remove(a)
    }
}
