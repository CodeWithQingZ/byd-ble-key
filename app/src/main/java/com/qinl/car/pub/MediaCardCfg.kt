package com.qinl.car.pub

/**
 * ★★★ 3.16.90（用户 2026-10-23「开启媒体卡片按钮功能自定义」）★★★
 *
 * 锁屏媒体卡片（通知 MediaStyle 四钮 + 媒体会话 播放/暂停/上一首/下一首）的
 * 按钮动作映射中枢。存储走 [AdvancedConfig]（键见 PARAMS 表 "card" 组），
 * 设置页 UI 通过 WebBridge.cardCfg / setCardCfg 读写。
 *
 * 动作目录复用 [com.qinl.car.pub.widget.WidgetCfg.CATALOG]（12 项控车，与桌面卡片同一套），
 * 另加两个开关型动作：临时下车 / 自动化（CarActionRunner 直接收）。
 *
 * ⚠ 合法性：setCardCfg 写入时校验，读出时再兜底校验一次 —— 旧版本残留的非法 id
 *   自动回落默认，不会把卡片按钮打成空动作。
 */
object MediaCardCfg {

    /**
     * ★ 3.16.90 修订（用户：「媒体卡片只有 4 个媒体按键可以自定义控制功能，通知四按
     *   没有任何意义，通知显示的和用户选择的对齐就行了」）：
     *   只保留通知四钮（btn1..4）；媒体会话的 播放/暂停/上一首/下一首 回调**直接映射
     *   btn1..4**，不单独配置 —— 通知上显示什么，锁屏播放器键就执行什么。
     */
    val KEYS = listOf("btn1", "btn2", "btn3", "btn4")

    /** 开关型动作（CarActionRunner 专属，不在 WidgetCfg.CATALOG 里） */
    const val TEMP_PARK = "temp_park_toggle"
    const val AUTO_TOGGLE = "auto_toggle"

    /** ★ 3.16.90 二修（用户「包括临时锁车 靠近解锁是否生效的选项」）：走近/离开单独开关 */
    const val NEAR_TOGGLE = "near_unlock_toggle"
    const val FAR_TOGGLE = "far_lock_toggle"

    /**
     * ★ 客户需求（2026-10-29）：「智能上电加卡片里」—— 拉门自动上电开关。
     *   只翻开关，不发 0x02（真正的上电由布防窗内「左前门 关→开」触发）。 */
    const val DOOR_START_TOGGLE = "door_start_toggle"

    /** ★ 客户需求（2026-10-29）：后台采集开关（关 = 停后台全部动作，开 = 重新拉起）。 */
    const val BG_TOGGLE = "bg_toggle"

    /**
     * ★ 3.20.78（用户）：媒体卡片按钮「空值 / 不执行」选项。
     *   用户把某颗键选成这个后，按下去**不发任何指令**——不走蓝牙、不走云端、
     *   不翻开关、不出反馈。用于「这个位置不想绑任何动作」的场景。
     *   落到字符串 "none"，action() 读取时合法、labelOf/iconOf 有独立文案，
     *   但所有派发入口在拿到 NONE 后立即 return，因此绝不会进入 CarActionRunner 的执行体。 */
    const val NONE = "none"

    /**
     * 媒体卡片下拉目录（★ 3.16.90 二修：用户「手动控制所有选项」）。
     * 不含 smart_lock / smart_ac —— 那两个是桌面卡片的「随车况切换命令」概念，
     * 媒体卡走 CarActionRunner 没有智能态，送进去会被当未知动作。
     * 走 CarActionRunner：蓝牙三码动作蓝牙优先、云端兜底；其余动作直走云端。
     */
    val MEDIA_CATALOG: List<String> = listOf(
        "unlock", "lock", "trunk_open",
        /* ★ 3.21.36：桌面卡片 3.20.99 就加了「关后备箱」，这份手写目录一直没同步 ——
           执行器（CarActionRunner）与 WidgetCfg.CATALOG 都支持，只是下拉里选不到。 */
        "trunk_close",
        "ac_on", "ac_off", "find", "flash", "windows", "start", "off",
        TEMP_PARK, AUTO_TOGGLE, NEAR_TOGGLE, FAR_TOGGLE, DOOR_START_TOGGLE, BG_TOGGLE,
        NONE,
    )

    private val DEFAULTS = mapOf(
        "btn1" to "unlock", "btn2" to "lock", "btn3" to "trunk_open", "btn4" to AUTO_TOGGLE,
    )

    /**
     * 媒体会话传输键 → 通知按钮键的对应关系（用户定稿：与通知四钮一一对齐）：
     *   播放/△ → 键1；暂停/⏸ → 键2；⏮ 上一首 → 键3；⏭ 下一首 → 键4。
     */
    fun sesAction(ses: String): String = when (ses) {
        "play" -> action("btn1")
        "pause" -> action("btn2")
        "prev" -> action("btn3")
        "next" -> action("btn4")
        else -> action("btn1")
    }

    /** 合法动作全集 = 媒体目录（含 4 个开关型） */
    fun validIds(): Set<String> = try {
        MEDIA_CATALOG.toSet()
    } catch (_: Throwable) {
        setOf("unlock", "lock", "trunk_open", TEMP_PARK, AUTO_TOGGLE)
    }

    /** 读一个键（非法/未设置回默认；返回动作 id，如 "unlock"） */
    fun action(key: String): String {
        val def = DEFAULTS[key] ?: "unlock"
        val v = try { AdvancedConfig.text("media.$key") } catch (_: Throwable) { "" }
        return if (v.isNotEmpty() && v in validIds()) v else def
    }

    /** 显示名（按钮/设置 UI 用） */
    fun labelOf(id: String): String = when (id) {
        TEMP_PARK -> "临时下车"
        AUTO_TOGGLE -> "自动化开关"
        NEAR_TOGGLE -> "走近解锁开关"
        FAR_TOGGLE -> "离开锁车开关"
        DOOR_START_TOGGLE -> "拉门自动上电开关"
        BG_TOGGLE -> "后台采集开关"
        NONE -> "不执行（空值）"
        else -> try {
            com.qinl.car.pub.widget.WidgetCfg.labelOf(id)
        } catch (_: Throwable) { id }
    }

    /** 按钮图标（通知四钮用）：CATALOG 里的用它的，开关型用系统图标 */
    fun iconOf(id: String): Int = when (id) {
        TEMP_PARK -> android.R.drawable.ic_menu_send
        AUTO_TOGGLE -> android.R.drawable.ic_menu_manage
        NEAR_TOGGLE -> android.R.drawable.ic_menu_mylocation
        FAR_TOGGLE -> android.R.drawable.ic_lock_idle_lock
        DOOR_START_TOGGLE -> android.R.drawable.ic_lock_idle_charging
        BG_TOGGLE -> android.R.drawable.ic_menu_recent_history
        NONE -> android.R.drawable.ic_menu_close_clear_cancel
        else -> try {
            com.qinl.car.pub.widget.WidgetCfg.iconFor(id) ?: android.R.drawable.ic_menu_compass
        } catch (_: Throwable) { android.R.drawable.ic_menu_compass }
    }
}
