package com.qinl.car.pub

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.qinl.car.pub.bluetooth.BleDirectSession
import java.util.concurrent.Executors

/**
 * ★★★ 3.26.76：**车况标定（结果页 + 单项重做）**。
 *
 * ## 这一版解决的三件事（用户 2026-11-26 第二次反馈）
 * 1. **档位不能只判 D** —— 3.26.74 只量了 P / D 两个端点，R / N 靠比例插值；
 *    本车编码一不均匀就错位。现在 P / R / N / D 各量一次，查表精确匹配。
 * 2. **标定过就别再走一遍向导** —— 进页面直接给结果页，每项一行：
 *    已标定 / 没标定 + 「重做 / 标定」按钮，点哪项只做那一项。
 * 3. **修截图里的错** —— 挂到 P 挡那一屏按钮写着「后备箱关好了」（hold 分支写死），
 *    标题也没跟着阶段切换（成功但 hold 时不重绘）。
 *
 * ## 蓝牙车况里还能标的字段（也一并加了）
 * · 档位：0x32 p[10] / 0x36 p[2]（1P / 2R / 3N / 4D 是协议默认，不是每台车都一样）
 * · 上电：0x23 i1 的熄火值 / 上电值（默认 0=OFF 1=ACC 2=ON 3=START，判据 `>=2`）
 * · 车门、后备箱、刹车（车内外）、锁态 —— 前一版已有
 * · 微动：明确不标（用户要求）
 * · 钥匙位 / 方向位域：语义未验证，标了也没有消费方，不做
 *
 * ## 用法
 * ```
 * adb shell am start -n com.qinl.car.pub/.SubTestActivity
 * ```
 */
class SubTestActivity : Activity() {

    /** 一屏一步。group = 它属于哪个可单独重做的标定组。 */
    private class Step(
        val id: String,
        val group: String,
        val title: String,
        val hint: String,
        val action: String
    )

    /** 结果页的一行。 */
    private class Item(val group: String, val name: String, val ok: Boolean, val detail: String)

    /** 实时原始值（只在本类内部用，界面不直接显示）。 */
    private class Live {
        var door = -1
        /** ★ 3.26.109：0x28 的 mCarDoorState（车门开合位图，0x36 的「车门」是锁态，不是开合）。 */
        var door28 = -1
        var reason = -1
        var power = -1
        /** ★ 3.26.109：0x32 第 7 字节原值（排障面板直接显示，不做语义映射）。 */
        var p7 = -1
        var micro = -1
        var lock = -1
        var gear = -1
        var gear36 = -1
        var at23 = 0L
        var at28 = 0L
        var at32 = 0L
        var at36 = 0L
        var n23 = 0
        var n28 = 0
        var n32 = 0
        var n36 = 0
    }

    /**
     * 一次采样的结论。
     * @param hold true = 成功了但**先别自动进下一步**（后备箱：要人接着关箱）
     */
    private class Res(val ok: Boolean, val msg: String, val hold: Boolean = false)

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val live = Live()

    private var steps: List<Step> = emptyList()
    private var idx = 0
    private var ready = false
    private var subTries = 0
    private var subChain = false
    private var destroyed = false

    /** true = 只做某一组，做完回结果页（不是完整向导）。 */
    private var solo = false

    /* ── 标定中间值（只在 UI 线程读写） ───────────────────────────── */
    private var baseDoor = -1
    private var baseReason = -1
    private var usedDoorBits = 0
    private var brakeDownSample = -1
    private var lockedSample = -1

    /** 档位四点缓存。 */
    private var gearP = -1
    private var gearR = -1
    private var gearN = -1
    private var gearD = -1

    /** 电源两态缓存（0x23 i1）。 */
    private var powerOff = -1

    /** 当前各通道的原始 payload（后备箱要用整帧差分）。 */
    private val payloads = HashMap<Int, ByteArray>()

    /** ★ 3.26.92：页面打开期间各类型的帧数（统计行用，类型不写死）。 */
    private val frameCounts = HashMap<Int, Long>()

    /** 基准快照：四门全关、后备箱关着的那一刻。 */
    private val basePayloads = HashMap<Int, ByteArray>()

    /** 后备箱：0 = 等打开，1 = 等关好。 */
    private var trunkPhase = 0
    private var trunkType = 0
    private var trunkIdx = -1
    private var trunkBit = 0

    /* ── 视图 ─────────────────────────────────────────────────────── */
    private lateinit var cardConnect: LinearLayout
    private lateinit var connectMsg: TextView
    private lateinit var cardStep: LinearLayout
    private lateinit var cardDone: LinearLayout
    private lateinit var stepNo: TextView
    private lateinit var bar: ProgressBar
    private lateinit var stepTitle: TextView
    private lateinit var stepHint: TextView
    private lateinit var stepLive: TextView
    private lateinit var stepResult: TextView
    private lateinit var actionBtn: TextView
    private lateinit var skipLink: TextView
    private lateinit var backLink: TextView
    private lateinit var resultBox: LinearLayout
    private lateinit var doneSummary: TextView
    private val orderRows = ArrayList<TextView>()
    /** ★ 3.26.87：车外判据的三个勾选行 + 等待时间行。 */
    private val outRows = ArrayList<TextView>()
    private var outWaitRow: TextView? = null
    private lateinit var advToggle: TextView
    private lateinit var advBody: TextView

    /** 车外判据三项（与 [CabinCalib.OUT_*] 位一一对应）。 */
    private val OUT_MODES = intArrayOf(
        CabinCalib.OUT_OFF_POWER,
        CabinCalib.OUT_PARK_GEAR,
        CabinCalib.OUT_DOOR_EDGE
    )
    private val OUT_TEXTS = arrayOf(
        "熄火后开主驾门 —— 不需要档位数据，老车也能用",
        "挂 P / N 挡后开主驾门 —— 需要车上有档位数据",
        "关好主驾门后等一会儿没踩刹车 —— 通着电下车也能认出来"
    )
    /** 等待时间可选项（秒）。 */
    private val OUT_WAITS = longArrayOf(3000L, 5000L, 8000L, 10000L, 15000L, 20000L, 30000L)

    /** 与 [CabinCalib.cabinOrder] 的下标一一对应。 */
    private val ORDER_TEXTS = arrayOf(
        "先看信标，信标没信号再看蓝牙车况（推荐）",
        "先看蓝牙车况，车况没有再说信标",
        "只看信标",
        "只看蓝牙车况"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#10141C"))
            setPadding(dp(16), dp(24), dp(16), dp(32))
        }

        root.addView(TextView(this).apply {
            text = "车况标定"
            setTextColor(Color.parseColor("#E8EEF9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "跟着提示做，每步只做一个动作。做完自动记住，不用你填任何数字。"
            setTextColor(Color.parseColor("#8A94A6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(6), 0, dp(10))
        })

        cardConnect = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded("#171D29", 18)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            visibility = View.VISIBLE
        }
        cardConnect.addView(TextView(this).apply {
            text = "正在连接车辆"
            setTextColor(Color.parseColor("#E8EEF9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(typeface, Typeface.BOLD)
        })
        connectMsg = TextView(this).apply {
            text = "第一次进入要等 5~15 秒。手机靠近车、别锁屏。"
            setTextColor(Color.parseColor("#9FB0C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.3f)
            setPadding(0, dp(8), 0, 0)
        }
        cardConnect.addView(connectMsg)
        val retry = bigButton("重新连接", "#1565C0", 64)
        retry.setOnClickListener {
            subTries = 0
            // ★ 审查报告11-4（3.26.207）：重试链跑满 12 拍死掉后，subChain 仍为 true，
            //   这里不清掉的话 requestSubscriptions 只发一轮、不排 4s 重试链 —— 手动重连只有一发机会。
            subChain = false
            connectMsg.text = "正在重新连接…"
            requestSubscriptions()
        }
        cardConnect.addView(retry)
        root.addView(cardConnect)

        cardStep = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded("#171D29", 18)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            visibility = View.GONE
        }
        stepNo = TextView(this).apply {
            setTextColor(Color.parseColor("#8A94A6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        cardStep.addView(stepNo)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.parseColor("#2E7D32"))
            backgroundTintList = ColorStateList.valueOf(Color.parseColor("#26303F"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
            ).apply { topMargin = dp(8); bottomMargin = dp(16) }
        }
        cardStep.addView(bar)
        stepTitle = TextView(this).apply {
            setTextColor(Color.parseColor("#E8EEF9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
        }
        cardStep.addView(stepTitle)
        stepHint = TextView(this).apply {
            setTextColor(Color.parseColor("#9FB0C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.4f)
            setPadding(0, dp(10), 0, 0)
        }
        cardStep.addView(stepHint)
        stepLive = TextView(this).apply {
            setTextColor(Color.parseColor("#7FD1FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.3f)
            setPadding(0, dp(12), 0, 0)
        }
        cardStep.addView(stepLive)
        actionBtn = bigButton("我做完了", "#2E7D32", 92)
        actionBtn.setOnClickListener { onAction() }
        cardStep.addView(actionBtn)
        stepResult = TextView(this).apply {
            setTextColor(Color.parseColor("#9FB0C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.35f)
            setPadding(0, dp(12), 0, 0)
            visibility = View.GONE
        }
        cardStep.addView(stepResult)
        val links = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        backLink = link("← 上一步")
        backLink.setOnClickListener { goBack() }
        links.addView(backLink)
        skipLink = link("跳过这一步 →")
        skipLink.setOnClickListener { skipStep() }
        links.addView(skipLink)
        cardStep.addView(links)
        root.addView(cardStep)

        cardDone = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded("#171D29", 18)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            visibility = View.GONE
        }
        cardDone.addView(TextView(this).apply {
            text = "✓ 标定结果"
            setTextColor(Color.parseColor("#7CE38B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            setTypeface(typeface, Typeface.BOLD)
        })
        doneSummary = TextView(this).apply {
            setTextColor(Color.parseColor("#8A94A6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.3f)
            setPadding(0, dp(8), 0, dp(4))
        }
        cardDone.addView(doneSummary)

        /* 每项一行：名称 / 状态 / 「标定 · 重做」按钮。点哪项只做那一项。 */
        resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cardDone.addView(resultBox)

        cardDone.addView(TextView(this).apply {
            text = "车内外怎么判断？"
            setTextColor(Color.parseColor("#E8EEF9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(22), 0, dp(2))
        })
        cardDone.addView(TextView(this).apply {
            text = "两个都能用，选哪个先看由你定。点一下就保存。"
            setTextColor(Color.parseColor("#8A94A6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(4))
        })
        val orderBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (i in ORDER_TEXTS.indices) {
            val row = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(0f, 1.3f)
                setPadding(dp(14), dp(13), dp(14), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    try { CabinCalib.saveCabinOrder(i) } catch (_: Throwable) {}
                    renderOrder(i)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            orderRows.add(row)
            orderBox.addView(row)
        }
        cardDone.addView(orderBox)

        /* ★★★ 3.26.87（用户「车内判定踩刹车就是车内，档位只是判定不了车外；
           不是所有老用户都没有档位数据」）：
           **车外判据在这里由用户自己勾** —— 不再按 keyFamily 一刀切。
           有档位数据的车勾第 2 项；没有的车留第 1、3 项就够，互不影响。 */
        cardDone.addView(TextView(this).apply {
            text = "车外怎么算？（可多选，任一成立就算车外）"
            setTextColor(Color.parseColor("#E8EEF9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(22), 0, dp(2))
        })
        cardDone.addView(TextView(this).apply {
            text = "车内只有一条：踩刹车就是车内。这里只管「什么情况算人已经下车」。"
            setTextColor(Color.parseColor("#8A94A6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.3f)
            setPadding(0, dp(4), 0, dp(4))
        })
        val outBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (i in OUT_MODES.indices) {
            val row = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(0f, 1.3f)
                setPadding(dp(14), dp(13), dp(14), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val cur = try { CabinCalib.outModes() } catch (_: Throwable) { 7 }
                    val next = cur xor OUT_MODES[i]
                    if (next == 0) {
                        android.widget.Toast.makeText(
                            this@SubTestActivity,
                            "至少留一条，否则永远判不出车外",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                    try { CabinCalib.saveOutModes(next) } catch (_: Throwable) {}
                    renderOutModes()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            outRows.add(row)
            outBox.addView(row)
        }
        cardDone.addView(outBox)
        outWaitRow = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val cur = try { CabinCalib.outWaitMs() } catch (_: Throwable) { 8000L }
                /* 点一下切到下一档，到 30 秒回到 3 秒。 */
                var i = OUT_WAITS.indexOfFirst { it > cur }
                if (i < 0) i = 0
                try { CabinCalib.saveOutWaitMs(OUT_WAITS[i]) } catch (_: Throwable) {}
                renderOutModes()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        cardDone.addView(outWaitRow)

        cardDone.addView(TextView(this).apply {
            text = "点某一项的「重做」只重做那一项，不用整套再来。"
            setTextColor(Color.parseColor("#6B7A90"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.35f)
            setPadding(0, dp(14), 0, 0)
        })
        val again = bigButton("全部重新标定", "#37474F", 64)
        again.setOnClickListener { restart() }
        cardDone.addView(again)
        val close = bigButton("完成", "#2E7D32", 64)
        close.setOnClickListener { finish() }
        cardDone.addView(close)
        root.addView(cardDone)

        advToggle = TextView(this).apply {
            text = "排障信息"
            setTextColor(Color.parseColor("#4A5568"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(18), 0, dp(4))
            isClickable = true
            setOnClickListener {
                if (advBody.visibility == View.VISIBLE) {
                    advBody.visibility = View.GONE
                    advToggle.text = "排障信息"
                } else {
                    advBody.visibility = View.VISIBLE
                    advToggle.text = "收起排障信息"
                    renderAdv()
                }
            }
        }
        root.addView(advToggle)
        advBody = TextView(this).apply {
            setTextColor(Color.parseColor("#5C6B80"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.3f)
            visibility = View.GONE
        }
        root.addView(advBody)

        setContentView(ScrollView(this).apply { addView(root) })

        SubTestBus.sink = object : SubTestBus.Sink {
            override fun onFrame(type: Int, pl: ByteArray, ts: Long) = handleFrame(type, pl, ts)
            override fun onNote(line: String) {
                synchronized(lock) { lastNote = line }
            }
        }
        SubTestBus.active = true
        SubTestBus.awaitInquiry3D = false

        /* ★ 3.26.76：**标定过就直接给结果页**，不再让人从头点十几步。 */
        if (try { CabinCalib.hasAnyCalib() } catch (_: Throwable) { false }) {
            cardConnect.visibility = View.GONE
            showDone()
        } else {
            renderConnect()
        }
        requestSubscriptions()
        /* 只给 adb 截图/排障用：`--ez demo true` 灌一条假帧，让向导界面脱离真车也能渲染。 */
        if (intent?.getBooleanExtra("demo", false) == true) {
            ui.postDelayed({
                if (destroyed) return@postDelayed
                val now = System.currentTimeMillis()
                handleFrame(0x23, byteArrayOf(0x23, 0x01, 0, 0, 0, 0, 0xFF.toByte(), 0), now)
                handleFrame(0x32, ByteArray(12).also { it[0] = 0x32; it[2] = 0x00; it[3] = 0x0F }, now)
                handleFrame(0x36, ByteArray(4).also { it[0] = 0x36 }, now)
            }, 300)
        }
        ui.postDelayed(tick, 400)
    }

    override fun onDestroy() {
        destroyed = true
        SubTestBus.sink = null
        SubTestBus.active = false
        SubTestBus.awaitInquiry3D = false
        ui.removeCallbacksAndMessages(null)
        try { io.shutdownNow() } catch (_: Throwable) {}
        super.onDestroy()
    }

    // ══════════════════════════════════════════════════════════════════
    // 帧
    // ══════════════════════════════════════════════════════════════════

    @Volatile
    private var lastNote = ""

    private fun handleFrame(type: Int, pl: ByteArray, ts: Long) {
        var becameReady = false
        /* ★ 3.26.109：0x28 的车门位要过 so 解析（`mCarDoorState` 不在固定字节偏移上），
           放在锁外做，避免持锁读 so。 */
        val d28 = if (type == 0x28) parse28Door(pl) else -1
        synchronized(lock) {
            when (type) {
                0x23 -> {
                    if (pl.size >= 8) {
                        live.power = pl[1].toInt() and 0xFF
                        live.door = pl[4].toInt() and 0xFF
                        live.reason = pl[6].toInt() and 0xFF
                        live.micro = pl[7].toInt() and 0xFF
                        live.at23 = ts
                        live.n23++
                        if (!ready) {
                            ready = true
                            becameReady = true
                        }
                    }
                }
                0x32 -> {
                    if (pl.size > 2) live.lock = pl[2].toInt() and 0xFF
                    if (pl.size > 7) live.p7 = pl[7].toInt() and 0xFF
                    if (pl.size > 10) live.gear = pl[10].toInt() and 0xFF
                    live.at32 = ts
                    live.n32++
                }
                0x28 -> {
                    /* ★ 3.26.109：以前只订 0x23/0x32/0x36，0x28 从来没进过标定页 ——
                       而车门开合位图（0x36 的「车门」是锁态不是开合）就在这一帧里。
                       解析失败也照样记时间戳：能收到帧本身就是「这台车推 0x28」的证据。 */
                    if (d28 >= 0) live.door28 = d28
                    live.at28 = ts
                    live.n28++
                }
                0x36 -> {
                    if (pl.size > 2) live.gear36 = pl[2].toInt() and 0x0F
                    live.at36 = ts
                    live.n36++
                }
                else -> {}
            }
            /* ★ 3.26.92：**不再只留三条**。
               车机主动推的类型远不止 0x23/0x32/0x36（实测有 0x25 微动、0x27 车身状态、
               0x37 等），旧写法把它们全丢了，于是「后备箱在哪条帧哪一位」只能靠猜。
               现在只要收到就留最后一帧 —— 后备箱差分（diffAll）自动遍历全部类型 × 全部字节。
               上限 32 类 / 64 字节，约 2KB；不订阅任何东西，只是把已经在收的帧存下来。 */
            if (type > 0) {
                frameCounts[type] = (frameCounts[type] ?: 0L) + 1L
                if (payloads.size < 32 || payloads.containsKey(type)) {
                    payloads[type] = if (pl.size > 64) pl.copyOf(64) else pl.copyOf()
                }
            }
            Unit
        }
        if (becameReady) ui.post {
            if (destroyed) return@post
            /* 已经在结果页就别再跳向导。 */
            if (cardDone.visibility != View.VISIBLE) onReady()
        }
    }

    private fun onReady() {
        cardConnect.visibility = View.GONE
        cardStep.visibility = View.VISIBLE
        ensureSteps()
        renderStep()
    }

    // ══════════════════════════════════════════════════════════════════
    // 步骤表
    // ══════════════════════════════════════════════════════════════════

    private fun ensureSteps() {
        if (steps.isNotEmpty()) return
        steps = allSteps()
        idx = 0
    }

    /**
     * 全量步骤。顺序按**人的动线**排：
     * 车外关门 → 四门 → 后备箱 → 进车踩刹车 → 熄火/上电 → 挂 P/R/N/D → 下车锁车/解锁。
     * 门序按用户要求：**先左后右**。
     */
    private fun allSteps(): List<Step> {
        val legacy = try { BleDirectSession.isLegacyKeyNow() } catch (_: Throwable) { true }
        val l = ArrayList<Step>()
        l.add(
            Step(
                "base", "base", "先站到车外",
                "把四个车门和后备箱全部关好，人站在车外，手机拿在身上。\n这一步是基准，后面都和它比。",
                "都关好了"
            )
        )
        l.add(Step("door_lf", "door", "打开左前门（主驾）", "只开左前这一扇，其它三扇保持关着，然后点下面按钮。", "左前门打开了"))
        l.add(Step("door_lr", "door", "打开左后门", "先关好左前门，再打开左后门。", "左后门打开了"))
        l.add(Step("door_rf", "door", "打开右前门（副驾）", "先关好左后门，再打开右前门。", "右前门打开了"))
        l.add(Step("door_rr", "door", "打开右后门", "先关好右前门，再打开右后门。", "右后门打开了"))
        l.add(
            Step(
                "trunk", "trunk", "打开后备箱",
                "四个车门保持关着，用钥匙或按车尾按钮把后备箱打开，然后点下面按钮。",
                "后备箱打开了"
            )
        )
        l.add(Step("brake_on", "cabin", "坐进车里 · 踩住刹车", "坐进驾驶位，把刹车踩到底并保持住（不用启动车）。", "刹车踩住了"))
        l.add(Step("brake_off", "cabin", "松开刹车", "脚离开刹车踏板，等两秒，再点按钮。", "已经松开"))
        l.add(
            Step(
                "power_off", "power", "熄火 · 关掉电源",
                "把车熄火、电源全关（仪表全灭），等三秒再点按钮。",
                "已经熄火"
            )
        )
        l.add(
            Step(
                "power_on", "power", "踩刹车 · 按启动",
                "踩住刹车按一下启动键，让仪表全亮（READY），等三秒再点按钮。",
                "已经上电"
            )
        )
        l.add(
            Step(
                "gear_p", "gear", "挂到 P 挡",
                "把档把挂到 P 挡，等两秒再点按钮。\n" +
                    "如果车上没有档位数据（点了没反应），直接点「跳过这一步」—— 不影响使用，" +
                    "车外判定会自动改用熄火 / 关门计时。",
                "已经在 P 挡"
            )
        )
        l.add(
            Step(
                "gear_r", "gear", "踩住刹车 · 挂到 R 挡",
                "踩住刹车别松，把档把推到 R 挡（倒挡），然后点按钮。\n车不会动，放心。",
                "已经在 R 挡"
            )
        )
        l.add(Step("gear_n", "gear", "挂到 N 挡", "保持踩刹车，推到 N 挡（空挡），然后点按钮。", "已经在 N 挡"))
        l.add(
            Step(
                "gear_d", "gear", "踩住刹车 · 挂到 D 挡",
                "保持踩刹车，推到 D 挡（前进挡），然后点按钮。\n标定完记得挂回 P。",
                "已经在 D 挡"
            )
        )
        if (!legacy) {
            l.add(Step("lock", "lock", "下车 · 把车锁上", "下车关好门，用钥匙或门把手把车锁上，等两秒。", "已经锁上了"))
            l.add(Step("unlock", "lock", "把车解锁", "把车解锁，等两秒。", "已经解锁"))
        }
        return l
    }

    /** 某一组要单独重做时的步骤（门 / 后备箱 / 刹车 都要先重采基准）。 */
    private fun soloSteps(group: String): List<Step> {
        val all = allSteps()
        val ids = when (group) {
            "cabin" -> listOf("base", "brake_on", "brake_off")
            "door" -> listOf("base", "door_lf", "door_lr", "door_rf", "door_rr")
            "trunk" -> listOf("base", "trunk")
            "power" -> listOf("power_off", "power_on")
            "gear" -> listOf("gear_p", "gear_r", "gear_n", "gear_d")
            "lock" -> listOf("lock", "unlock")
            else -> all.map { it.id }
        }
        return ids.mapNotNull { id -> all.firstOrNull { it.id == id } }
    }

    // ══════════════════════════════════════════════════════════════════
    // 自动订阅（用户不需要知道「订阅」这回事）
    // ══════════════════════════════════════════════════════════════════

    private fun requestSubscriptions() {
        if (destroyed || ready || subTries >= 12) return
        subTries++
        io.execute {
            /* ★★★ 3.26.87（用户「不是所有老用户都没有档位数据」）：
               标定页**不再按 keyFamily 猜**，订阅帧一律都订（3.26.109 起四条）。
               旧版 legacy 只订 0x23 —— 车机明明会推 0x32/0x36 的老用户，
               在标定页永远量不到档位 / 锁态，还被判成「你的车没有」。
               多订几条没有副作用：车不回就是没有。 */
            /* ★ 3.26.109：**补 0x28** —— 车门开合位图 `mCarDoorState` 只在它里面
               （0x36 的「车门」是锁态，不是开合）。以前标定页三条订阅里没有 0x28，
               于是「车况标定无数据」里有一批其实是「帧有、我们没要」。
               老钥匙走 so 密封的 createAutoTCPStateUploadFrame；DK 走本会话密封。 */
            val types = intArrayOf(0x23, 0x28, 0x32, 0x36)
            for ((i, t) in types.withIndex()) {
                if (i > 0) try { Thread.sleep(320) } catch (_: InterruptedException) { return@execute }
                try { BleDirectSession.subTestSend(t, 4, true) } catch (_: Throwable) {}
            }
        }
        if (subChain) return
        subChain = true
        ui.postDelayed({ if (!destroyed && !ready) requestSubscriptions() }, 4000)
    }

    // ══════════════════════════════════════════════════════════════════
    // 一步一屏
    // ══════════════════════════════════════════════════════════════════

    private var lastConnectMsg = ""

    private fun renderConnect() {
        cardConnect.visibility = View.VISIBLE
        cardStep.visibility = View.GONE
        cardDone.visibility = View.GONE
        val msg = if (subTries <= 1) {
            "第一次进入要等 5~15 秒。手机靠近车、别锁屏。"
        } else {
            "已经试了 $subTries 次，还没连上。\n确认手机蓝牙开着、车在附近，然后点下面的按钮。"
        }
        if (msg != lastConnectMsg) {
            lastConnectMsg = msg
            connectMsg.text = msg
        }
    }

    private fun renderStep() {
        val s = steps.getOrNull(idx)
        if (s == null) {
            /* 索引出界必须进结果页 —— 旧版这里直接 return，跳过最后一步会卡住。 */
            showDone()
            return
        }
        cardConnect.visibility = View.GONE
        cardDone.visibility = View.GONE
        cardStep.visibility = View.VISIBLE
        stepNo.text = if (solo) "单独重做 · ${groupName(s.group)}" else "第 ${idx + 1} 步 / 共 ${steps.size} 步"
        bar.max = steps.size
        bar.progress = idx
        stepTitle.text = s.title
        stepHint.text = s.hint
        stepLive.text = liveHint()
        stepResult.visibility = View.GONE
        /* ★ 3.26.76：按钮文案只按**当前步骤**决定。
           旧版 hold 分支写死「后备箱关好了」，档位那屏也显示这句（截图实锤）。 */
        actionBtn.text = if (s.id == "trunk" && trunkPhase == 1) "后备箱关好了" else s.action
        if (s.id == "trunk" && trunkPhase == 1) {
            stepTitle.text = "把后备箱关到底"
            stepHint.text = "现在把后备箱关到底，等两秒，再点下面按钮确认。"
        }
        setBtnEnabled(true)
        skipLink.visibility = View.VISIBLE
        backLink.visibility = if (idx > 0) View.VISIBLE else View.GONE
    }

    private fun groupName(g: String): String = when (g) {
        "cabin" -> "车内外"
        "door" -> "车门"
        "trunk" -> "后备箱"
        "power" -> "上电"
        "gear" -> "档位"
        "lock" -> "锁态"
        else -> "标定"
    }

    private fun goBack() {
        if (idx <= 0) return
        if (steps.getOrNull(idx)?.id == "trunk") trunkPhase = 0
        idx--
        renderStep()
    }

    private fun skipStep() {
        if (steps.getOrNull(idx)?.id == "trunk") trunkPhase = 0
        advance()
    }

    private fun advance() {
        idx++
        if (idx >= steps.size) showDone() else renderStep()
    }

    /** 结果页：每一项一行，带「标定 / 重做」。 */
    private fun showDone() {
        solo = false
        steps = emptyList()
        idx = 0
        trunkPhase = 0
        cardConnect.visibility = View.GONE
        cardStep.visibility = View.GONE
        cardDone.visibility = View.VISIBLE

        val items = items()
        val okN = items.count { it.ok }
        doneSummary.text = if (okN == 0) {
            "还没有标定过任何一项。下面点哪项就标哪项。"
        } else {
            "已标定 $okN / ${items.size} 项。点某一项的按钮可以单独重做。"
        }
        renderResultRows(items)
        renderOrder(try { CabinCalib.cabinOrder() } catch (_: Throwable) { 0 })
        renderOutModes()
        renderAdv()
    }

    private fun items(): List<Item> {
        val legacy = try { BleDirectSession.isLegacyKeyNow() } catch (_: Throwable) { true }
        val out = ArrayList<Item>()
        out.add(
            Item(
                "cabin", "车内外（踩刹车）",
                CabinCalib.brakeMask() != 0,
                if (CabinCalib.brakeMask() != 0) "已标定" else "没标定"
            )
        )
        out.add(
            Item(
                "door", "四个车门",
                CabinCalib.doorAllMask() != 0,
                if (CabinCalib.doorAllMask() != 0) "已标定" else "没标定"
            )
        )
        out.add(
            Item(
                "trunk", "后备箱",
                CabinCalib.trunkReady(),
                if (CabinCalib.trunkReady()) "已标定" else "没标定"
            )
        )
        out.add(
            Item(
                "power", "上电 / 熄火",
                CabinCalib.powerReady(),
                if (CabinCalib.powerReady()) "已标定" else "没标定"
            )
        )
        out.add(
            Item(
                "gear", "档位 P / R / N / D",
                CabinCalib.gearReady(),
                when {
                    !CabinCalib.gearReady() -> "没标定（可跳过）"
                    CabinCalib.gearRValue() >= 0 && CabinCalib.gearNValue() >= 0 -> "四个都认"
                    else -> "只认 P / D"
                }
            )
        )
        if (!legacy) {
            out.add(
                Item(
                    "lock", "锁态",
                    CabinCalib.lockReady(),
                    if (CabinCalib.lockReady()) "已标定" else "没标定"
                )
            )
        }
        return out
    }

    private fun renderResultRows(items: List<Item>) {
        resultBox.removeAllViews()
        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
            }
            /* ★★★ 3.26.98（用户截图 2026-11-27 14:37）：**「档位 P / R / N / D」被挤成一字一行。**
               根因：行是水平 LinearLayout，name 用 weight=1、status 是 WRAP_CONTENT。
               LinearLayout 先把非权重子项按「想要多宽给多宽」量掉，第五项的
               「没标定（可跳过，车外会自动改用熄火 / 关门计时）」一长，就把整行宽度吃光，
               name 只剩 1 个字符宽 ⇒ 中文被裁成一条竖线、逐字换行。
               修法：status 限宽 162dp / 最多 3 行，name 至少能拿到约 1/3 屏宽，
               同时允许 name 折 2 行（360dp 窄屏下「档位 P / R / N / D」仍完整可读）。 */
            val name = TextView(this).apply {
                text = item.name
                setTextColor(Color.parseColor("#D7E1EE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                maxLines = 2
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val status = TextView(this).apply {
                text = (if (item.ok) "✓ " else "") + item.detail
                setTextColor(Color.parseColor(if (item.ok) "#7CE38B" else "#8A94A6"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(8), 0, dp(10), 0)
                maxLines = 3
                maxWidth = dp(148)
            }
            val btn = TextView(this).apply {
                text = if (item.ok) "重做" else "标定"
                setTextColor(Color.parseColor(if (item.ok) "#9FB0C8" else "#E8EEF9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = rounded(if (item.ok) "#26303F" else "#1E3A2B", 10)
                isClickable = true
                isFocusable = true
                setOnClickListener { startSolo(item.group) }
            }
            row.addView(name)
            row.addView(status)
            row.addView(btn)
            resultBox.addView(row)
            /* ★ 3.26.98：档位没标定时的解释**单独占一行** —— 原来塞在状态列里，
               28 个字把整行宽度吃光，左边的「档位 P / R / N / D」被挤成一字一行。 */
            if (item.group == "gear" && !item.ok) {
                resultBox.addView(TextView(this).apply {
                    text = "不标也能用：车外判据会自动改用「熄火 + 关门计时」。"
                    setTextColor(Color.parseColor("#6B7A90"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(dp(2), 0, 0, dp(4))
                })
            }
        }
    }

    /** 单选行：选中的那行实心圆点 + 深绿底。 */
    private fun renderOrder(cur: Int) {
        for ((i, row) in orderRows.withIndex()) {
            val on = i == cur
            row.text = (if (on) "● " else "○  ") + ORDER_TEXTS[i]
            row.setTextColor(Color.parseColor(if (on) "#E8EEF9" else "#8A94A6"))
            row.background = rounded(if (on) "#1E3A2B" else "#1A2130", 12)
        }
    }

    /** ★ 3.26.87：车外判据勾选态 + 等待时间回显。 */
    private fun renderOutModes() {
        val m = try { CabinCalib.outModes() } catch (_: Throwable) { 7 }
        for (i in OUT_MODES.indices) {
            val on = (m and OUT_MODES[i]) != 0
            val row = outRows.getOrNull(i) ?: continue
            row.text = (if (on) "✓ " else "○  ") + OUT_TEXTS[i]
            row.setTextColor(Color.parseColor(if (on) "#E8EEF9" else "#8A94A6"))
            row.background = rounded(if (on) "#1E3A2B" else "#1A2130", 12)
        }
        val w = try { CabinCalib.outWaitMs() } catch (_: Throwable) { 8000L }
        outWaitRow?.apply {
            val on = (m and CabinCalib.OUT_DOOR_EDGE) != 0
            text = "等待时间：${w / 1000} 秒（点一下切换 3/5/8/10/15/20/30）" +
                if (on) "" else "\n第 3 项没勾，这个时间暂时用不到"
            setTextColor(Color.parseColor(if (on) "#9FB0C8" else "#6B7A90"))
            background = rounded("#161C27", 12)
        }
    }

    /** 只重做一组。 */
    private fun startSolo(group: String) {
        solo = true
        steps = soloSteps(group)
        idx = 0
        trunkPhase = 0
        trunkType = 0
        trunkIdx = -1
        trunkBit = 0
        baseDoor = -1
        baseReason = -1
        usedDoorBits = 0
        brakeDownSample = -1
        lockedSample = -1
        gearP = -1
        gearR = -1
        gearN = -1
        gearD = -1
        powerOff = -1
        basePayloads.clear()
        renderStep()
    }

    private fun restart() {
        baseDoor = -1
        baseReason = -1
        usedDoorBits = 0
        brakeDownSample = -1
        lockedSample = -1
        gearP = -1
        gearR = -1
        gearN = -1
        gearD = -1
        powerOff = -1
        trunkPhase = 0
        trunkType = 0
        trunkIdx = -1
        trunkBit = 0
        basePayloads.clear()
        solo = false
        steps = emptyList()
        idx = 0
        ensureSteps()
        renderStep()
    }

    private fun onAction() {
        val s = steps.getOrNull(idx) ?: return
        val r = collect(s.id)
        if (r.ok) {
            if (r.hold) {
                /* 成功了但还不能走（后备箱要接着关）—— 必须重绘，标题/按钮才跟着阶段变。
                   旧版只改 onAction 里写死的 actionBtn.text。 */
                setBtnEnabled(true)
                renderStep()
                showResult(true, r.msg)
                return
            }
            showResult(true, r.msg)
            setBtnEnabled(false)
            ui.postDelayed({
                if (!destroyed && steps.getOrNull(idx)?.id == s.id) advance()
            }, 650)
        } else {
            showResult(false, r.msg)
        }
    }

    private fun showResult(ok: Boolean, msg: String) {
        stepResult.visibility = View.VISIBLE
        stepResult.text = (if (ok) "✓ " else "还差一点：") + msg
        stepResult.setTextColor(Color.parseColor(if (ok) "#7CE38B" else "#FFB74D"))
    }

    private fun setBtnEnabled(on: Boolean) {
        actionBtn.isEnabled = on
        actionBtn.isClickable = on
        actionBtn.background = rounded(if (on) "#2E7D32" else "#2A3140", 18)
        actionBtn.setTextColor(Color.parseColor(if (on) "#FFFFFF" else "#6B7A90"))
    }

    // ══════════════════════════════════════════════════════════════════
    // 采样与比对 —— 全部由 APP 自己算，用户只负责做动作
    // ══════════════════════════════════════════════════════════════════

    private fun fresh23(): Boolean {
        val at = synchronized(lock) { live.at23 }
        return at > 0L && System.currentTimeMillis() - at <= 3000L
    }

    /** ★ 3.26.109：0x28 是否在 3 秒内来过（标定页从这一版起也订 0x28）。 */
    private fun fresh28(): Boolean {
        val at = synchronized(lock) { live.at28 }
        return at > 0L && System.currentTimeMillis() - at <= 3000L
    }

    /**
     * ★ 3.26.109：0x28 的车门开合位图 —— `mCarDoorState` 不在固定字节偏移上，
     * 必须过 so 解析（与正式链路 [BleDirectSession] 同一条路）。
     * @return 位图；解析失败 -1
     */
    private fun parse28Door(pl: ByteArray): Int = try {
        val st = com.byd.aeri.projectCore.bluetooth.bean.NTAutoTcpStates()
        if (com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
                .parseNTAutoTCPStateUploadResult(st, pl)
        ) st.mCarDoorState.toInt() and 0xFF else -1
    } catch (_: Throwable) {
        -1
    }

    private fun fresh32(): Boolean {
        val at = synchronized(lock) { live.at32 }
        return at > 0L && System.currentTimeMillis() - at <= 3000L
    }

    private fun fresh36(): Boolean {
        val at = synchronized(lock) { live.at36 }
        return at > 0L && System.currentTimeMillis() - at <= 3000L
    }

    /**
     * 档位原始值。
     * 0x36 p[2] 低 4 位是权威位域（4 秒内新鲜就优先用它），否则退回 0x32 p[10]。
     * -1 = 两条都没读到。
     */
    private fun gearRaw(): Int {
        val now = System.currentTimeMillis()
        val g36: Int
        val at36: Long
        val g32: Int
        val at32: Long
        synchronized(lock) {
            g36 = live.gear36
            at36 = live.at36
            g32 = live.gear
            at32 = live.at32
        }
        if (g36 >= 0 && at36 > 0L && now - at36 <= 4000L) return g36
        if (g32 >= 0 && at32 > 0L && now - at32 <= 4000L) return g32
        return -1
    }

    /**
     * ★ 3.26.109：门位图按**字段级并集**取源 —— 0x23 的 i4 新鲜就用它；
     * 否则用 0x28 的 `mCarDoorState`（0x36 的「车门」是锁态，不是开合）。
     * 两条都不新鲜时返回最后一次的 0x23 值（保持旧行为，由调用方的 doorReady 判未就绪）。
     */
    private fun doorByte(): Int {
        val d23 = synchronized(lock) { live.door }
        if (d23 >= 0 && fresh23()) return d23
        val d28 = synchronized(lock) { live.door28 }
        if (d28 >= 0 && fresh28()) return d28
        return d23
    }
    private fun reasonByte(): Int = synchronized(lock) { live.reason }
    private fun powerByte(): Int = synchronized(lock) { live.power }
    private fun lockByte(): Int = synchronized(lock) { live.lock }

    /** 未就绪门位：车机刚醒会推 3F / 7F / FF，不能当"四门全开"。 */
    private fun doorReady(v: Int): Boolean = v >= 0 && v != 0x3F && v != 0x7F && v != 0xFF

    private fun collect(id: String): Res {
        return when (id) {
            "base" -> {
                if (!fresh23()) return Res(false, "车辆还没回数据。等两秒再点，或者先回首页让蓝牙连上车。")
                val d = doorByte()
                if (!doorReady(d)) return Res(false, "车辆刚醒，车门状态还没上报，等几秒再点。")
                val dm = try { CabinCalib.doorAllMask().let { if (it != 0) it else 0x0F } } catch (_: Throwable) { 0x0F }
                if ((d and dm) != 0) return Res(false, "还有车门开着，把四个门全关好再点。")
                /* ★ 3.26.92：本车常推的帧到齐了没有 —— 基准缺一条，开后备箱后那条就永远比不了。
                   只看最近 30 秒活跃的类型：只在按微动那一瞬间才推的偶发帧不算，
                   否则永远等不齐。少一条就提示再点一次（车全关着，重复采基准是安全的）。 */
                val missing = try {
                    val active = PassiveFrameBook.typesWithin(30_000L)
                    val have = synchronized(lock) { payloads.keys.toSet() }
                    active.filter { it !in have }
                } catch (_: Throwable) { emptyList() }
                if (missing.isNotEmpty()) {
                    return Res(
                        false,
                        "还有 ${missing.size} 条车况帧没到齐（" +
                            missing.joinToString(" ") { "0x%02X".format(it) } +
                            "）—— 等两秒再点一次，基准缺一条就比不出后备箱。"
                    )
                }
                baseDoor = d
                baseReason = reasonByte()
                synchronized(lock) {
                    basePayloads.clear()
                    for ((t, p) in payloads) basePayloads[t] = p.copyOf()
                }
                trunkPhase = 0
                Res(true, "基准记住了：四门全关、人在车外。")
            }
            "door_lf", "door_lr", "door_rf", "door_rr" -> collectDoor(id)
            "trunk" -> collectTrunk()
            "brake_on" -> {
                if (!fresh23()) return Res(false, "车辆还没回数据，等两秒再点。")
                val r = reasonByte()
                if (r == 0x00) return Res(false, "车辆刚醒，刹车状态还没上报，等几秒再点。")
                if (baseReason >= 0 && r == baseReason)
                    return Res(false, "刹车状态没变化 —— 踩到底、保持两秒再点。")
                brakeDownSample = r
                Res(true, "已记住刹车踩下时的状态。")
            }
            "brake_off" -> {
                if (!fresh23()) return Res(false, "车辆还没回数据，等两秒再点。")
                if (brakeDownSample < 0) return Res(false, "上一步没采到，先回去踩一次刹车。")
                val r = reasonByte()
                if (r == brakeDownSample) return Res(false, "还是踩着的状态 —— 脚先离开刹车，等两秒再点。")
                val mask = (brakeDownSample xor r) and 0xFF
                if (mask == 0) return Res(false, "两次读到的完全一样，重做这一步。")
                if (Integer.bitCount(mask) > 3)
                    return Res(false, "松开刹车时有好几个状态一起变了（是不是同时开了灯或门？）松手、只松刹车，再点一次。")
                CabinCalib.saveBrake(mask, brakeDownSample and mask)
                Res(true, "学会了：以后踩刹车就判「车内」。")
            }
            "power_off" -> {
                if (!fresh23()) return Res(false, "车辆还没回数据，等两秒再点。")
                val v = powerByte()
                if (v < 0 || v == 0xFF) return Res(false, "还没读到电源状态，等两秒再点。")
                powerOff = v
                Res(true, "熄火状态已记住。现在踩刹车按启动。")
            }
            "power_on" -> {
                if (!fresh23()) return Res(false, "车辆还没回数据，等两秒再点。")
                if (powerOff < 0) return Res(false, "上一步没采到，先回去熄火采一次。")
                val v = powerByte()
                if (v == powerOff) return Res(false, "电源状态没变化 —— 确认踩刹车按了启动、仪表全亮了。")
                CabinCalib.savePower(powerOff, v)
                Res(true, "学会了：以后熄火 / 上电都能认。")
            }
            "gear_p" -> collectGear(1)
            "gear_r" -> collectGear(2)
            "gear_n" -> collectGear(3)
            "gear_d" -> collectGear(4)
            "lock" -> {
                if (!fresh32()) return Res(false, "车辆还没回锁车数据，等两秒再点。")
                val v = lockByte()
                if (v < 0 || v == 0xFF) return Res(false, "车辆没上报锁态，再锁一次、等两秒。")
                lockedSample = v
                Res(true, "已记住上锁时的状态。")
            }
            "unlock" -> {
                if (!fresh32()) return Res(false, "车辆还没回锁车数据，等两秒再点。")
                if (lockedSample < 0) return Res(false, "上一步没采到，先回去锁一次车。")
                val v = lockByte()
                if (v == lockedSample) return Res(false, "还是上锁时的状态 —— 先解锁，等两秒再点。")
                CabinCalib.saveLock(lockedSample, v)
                Res(true, "学会了：以后上锁 / 解锁都能认。")
            }
            else -> Res(false, "这一步不需要操作。")
        }
    }

    /** 四扇门用同一套差分：和「四门全关」基线比，变的那一位就是这扇门。 */
    private fun collectDoor(id: String): Res {
        if (!fresh23()) return Res(false, "车辆还没回数据，等两秒再点。")
        if (baseDoor < 0) return Res(false, "第 1 步的基准没采到，先回第 1 步做一次。")
        val d = doorByte()
        if (!doorReady(d)) return Res(false, "车辆刚醒，车门状态还没上报，等几秒再点。")
        val diff = (d xor baseDoor) and 0xFF
        if (diff == 0) return Res(false, "没检测到开门 —— 这一扇打开了吗？如果开的是别的门，先关好再开这一扇。")
        if (Integer.bitCount(diff) > 1) return Res(false, "检测到不止一扇门在动，请只打开这一扇。")
        if ((usedDoorBits and diff) != 0) return Res(false, "这一扇和刚才那扇读到同一个位置，可能开错门了，关好重开。")
        usedDoorBits = usedDoorBits or diff
        if (id == "door_lf") {
            CabinCalib.saveDoorMask(diff)
        }
        if (Integer.bitCount(usedDoorBits) == 4) CabinCalib.saveDoorAll(usedDoorBits)
        val name = when (id) {
            "door_lf" -> "左前门"
            "door_lr" -> "左后门"
            "door_rf" -> "右前门"
            else -> "右后门"
        }
        return Res(true, "已识别$name。")
    }

    /**
     * 档位逐挡采样。
     * ★ 3.26.76：**P / R / N / D 各量一次**，不再靠 P→D 插值推 R / N。
     * @param which 1=P 2=R 3=N 4=D
     */
    private fun collectGear(which: Int): Res {
        val name = when (which) { 1 -> "P"; 2 -> "R"; 3 -> "N"; else -> "D" }
        if (!fresh32() && !fresh36()) {
            return Res(false, "没读到档位数据。你的车可能不上报档位 —— 点下面「跳过这一步」就行，车外判定会自动改用熄火 / 关门计时。")
        }
        val raw = gearRaw()
        if (raw < 0) return Res(false, "还没读到档位，等两秒再点；一直读不到就跳过这一步。")
        if (raw == 0x0F || raw == 0xFF) {
            return Res(false, "车辆还没上报挡位 —— 确认车已经通电、档把真的在 $name 挡；一直读不到就跳过。")
        }
        /* 和已经量过的点撞值 —— 说明挡没挂过去（或这挡和那挡编码相同，得报出来）。 */
        val seen = ArrayList<Pair<String, Int>>()
        if (gearP >= 0) seen.add("P" to gearP)
        if (gearR >= 0) seen.add("R" to gearR)
        if (gearN >= 0) seen.add("N" to gearN)
        if (gearD >= 0) seen.add("D" to gearD)
        val hit = seen.firstOrNull { it.second == raw && it.first != name }
        if (hit != null) {
            return Res(false, "读到的值和 ${hit.first} 挡一样 —— 确认档把真的挂到 $name 挡了。")
        }
        when (which) {
            1 -> gearP = raw
            2 -> gearR = raw
            3 -> gearN = raw
            else -> gearD = raw
        }
        if (which != 4) return Res(true, "已记住 $name 挡。")
        if (gearP < 0 || gearD < 0) {
            return Res(false, "P 或 D 没采到，先回去把 P 挡和 D 挡各标一次。")
        }
        CabinCalib.saveGear(gearP, gearR, gearN, gearD)
        return Res(
            true,
            "记住了：P=$gearP R=${if (gearR >= 0) gearR else "—"} N=${if (gearN >= 0) gearN else "—"} D=$gearD"
        )
    }

    /**
     * 后备箱：开箱 → 逐位差分 → 记住位置；再关好 → 确认回到基准。
     *
     * 差分只认「恰好一位发生变化」：后备箱开合只会动一个位；同时变好几个位置说明
     * 车门/锁态也在动（或这台车的帧本身在抖），那一位就不可信，宁可重做也不写错。
     */
    private fun collectTrunk(): Res {
        if (trunkPhase == 0) {
            if (!fresh23()) return Res(false, "车辆还没回数据，等两秒再点。")
            if (!doorReady(doorByte())) return Res(false, "车辆刚醒，车门状态还没上报，等几秒再点。")
            if (basePayloads.isEmpty()) return Res(false, "第 1 步的基准没采到，先回第 1 步做一次。")
            val dm = try { CabinCalib.doorAllMask().let { if (it != 0) it else 0x0F } } catch (_: Throwable) { 0x0F }
            if ((doorByte() and dm) != 0) {
                return Res(false, "还有车门开着。先把四个车门全部关好，再打开后备箱。")
            }
            /* 第一优先：0x23 的 i4 门位图 —— 只看「车门位没动、门位之外恰好变了一位」。 */
            val b23 = synchronized(lock) { basePayloads[0x23] }
            val c23 = synchronized(lock) { payloads[0x23] }
            if (b23 != null && c23 != null && b23.size > 4 && c23.size > 4) {
                val x = (b23[4].toInt() xor c23[4].toInt()) and 0xFF
                val outside = x and dm.inv() and 0xFF
                if ((x and dm) == 0 && Integer.bitCount(outside) == 1) {
                    val bit = outside
                    val valNow = if ((c23[4].toInt() and bit) != 0) 1 else 0
                    trunkType = 0x23
                    trunkIdx = 4
                    trunkBit = bit
                    CabinCalib.saveTrunk(0x23, 4, bit, valNow)
                    trunkPhase = 1
                    return Res(true, "记住了。现在把后备箱关到底，再点下面按钮。", hold = true)
                }
            }
            val diffs = diffAll()
            if (diffs.isEmpty()) {
                /* ★ 3.26.92：把「这次到底比了哪些帧」直接写出来 —— 数据源不再只有三条，
                   用户能一眼看出本车是不是压根没推别的类型。 */
                val used = synchronized(lock) {
                    frameCounts.entries.sortedBy { it.key }
                        .joinToString(" ") { "0x%02X×%d".format(it.key, it.value) }
                }
                return Res(
                    false,
                    "没检测到变化（本次比了：${if (used.isEmpty()) "还没收到帧" else used}）。" +
                        "确认后备箱真的打开了；如果打开了这里还是没反应，" +
                        "说明这台车的蓝牙车况不报后备箱，可以点「跳过这一步」。"
                )
            }
            if (diffs.size > 1) {
                return Res(
                    false,
                    "检测到好几处一起变了（${diffBrief(diffs)}）。" +
                        "把四个车门关好、只开后备箱，等两秒再点一次。"
                )
            }
            val c = diffs[0]
            if (c.type == 0x23 && c.idx == 4 && (c.bit and dm) != 0) {
                return Res(false, "变的是车门位，不是后备箱。先把四个车门关好再试。")
            }
            trunkType = c.type
            trunkIdx = c.idx
            trunkBit = c.bit
            CabinCalib.saveTrunk(c.type, c.idx, c.bit, c.value)
            trunkPhase = 1
            return Res(true, "记住了。现在把后备箱关到底，再点下面按钮。", hold = true)
        }

        /* 第二步：确认关好。直接看刚学会的那一位。 */
        val cur = synchronized(lock) { payloads[trunkType]?.copyOf() }
        if (cur == null || trunkIdx < 0 || trunkIdx >= cur.size) {
            return Res(false, "还没收到后备箱那条数据，等两秒再点。")
        }
        when (CabinCalib.mapTrunkOpen(trunkType, cur)) {
            true -> return Res(false, "后备箱还开着，关到底再点。")
            null -> return Res(false, "读不到后备箱状态，等两秒再点。")
            false -> {}
        }
        trunkPhase = 0
        return Res(true, "后备箱关好了，开 / 关都能认。")
    }

    /** 一个变化位。 */
    private class BitDiff(val type: Int, val idx: Int, val bit: Int, val value: Int)

    /** 当前帧与基准帧逐位比，返回所有变化位（只在两边都有的通道上比）。 */
    private fun diffAll(): List<BitDiff> {
        val out = ArrayList<BitDiff>()
        synchronized(lock) {
            for ((type, base) in basePayloads) {
                val cur = payloads[type] ?: continue
                val n = minOf(base.size, cur.size)
                val mine = ArrayList<BitDiff>()
                for (i in 1 until n) {
                    val x = (base[i].toInt() xor cur[i].toInt()) and 0xFF
                    if (x == 0) continue
                    for (b in 0..7) {
                        val m = 1 shl b
                        if ((x and m) != 0) {
                            mine.add(BitDiff(type, i, m, if ((cur[i].toInt() and m) != 0) 1 else 0))
                        }
                    }
                }
                /* ★ 3.26.92：**抖动帧剔除** —— 一条帧同时变 >4 位，说明它带计数器 / 连续量
                   （电量、电压、里程之类每帧都在动），不是「某一位代表后备箱」。
                   旧版只比写死的三条不会遇到，现在数据源放开到全部类型，必须挡掉这类噪音，
                   否则一个 0x28 就能造出几十个 diff，让「恰好一位」永远不成立。
                   1~4 位才留下来参与判定。 */
                if (mine.size in 1..4) out.addAll(mine)
            }
        }
        return out
    }

    /** ★ 3.26.92：变化位的「类型分组」说明 —— 多类型各变一位时列出来，不替用户猜。 */
    private fun diffBrief(diffs: List<BitDiff>): String =
        diffs.groupBy { it.type }.entries.sortedBy { it.key }.joinToString("，") { e ->
            "0x%02X %s".format(
                e.key,
                e.value.joinToString(" ") { "p%d.b%d=%d".format(it.idx, Integer.numberOfTrailingZeros(it.bit), it.value) }
            )
        }

    // ══════════════════════════════════════════════════════════════════
    // 实时反馈（人话）
    // ══════════════════════════════════════════════════════════════════

    private fun liveHint(): String {
        val s = steps.getOrNull(idx) ?: return ""
        /* 锁态 / 档位走 0x32、0x36，不依赖 0x23。 */
        val need23 = s.id != "lock" && s.id != "unlock" && !s.id.startsWith("gear_")
        if (need23 && !fresh23()) {
            /* ★ 3.26.114（工单 QL-20261130-003）：**分清「等一下就好」和「这台车根本不推」。**
               该车 0x23 全程只来 1 帧（348 秒前），0x32/0x36 却每秒都在推 ——
               旧文案让人一直「等它一下」，等了 3 分钟还是同一句。
               ⇒ 超过 60 秒没帧就把话说明白：这一项靠 0x23，车不推就标不了，别的项不受影响。 */
            val at23 = synchronized(lock) { live.at23 }
            val age = if (at23 <= 0L) -1L else (System.currentTimeMillis() - at23) / 1000L
            return when {
                age < 0L ->
                    "还没收到过 0x23 车况帧 —— 这一项要靠它，标不了。\n" +
                        "先回首页确认蓝牙已连上、「状态帧订阅」是开的，再回来试。"
                age > 60L ->
                    "0x23 车况帧已经 $age 秒没来了 —— 这台车不主动推这一帧时，这一项标不了。\n" +
                        "（档位 / 锁态 / 电源那几项走 0x32、0x36，不受影响，可以先标它们）"
                else -> "车辆暂时没回数据…（等它一下，或回首页确认连上了）"
            }
        }
        return when (s.id) {
            "base" -> {
                val d = doorByte()
                when {
                    !doorReady(d) -> "车辆刚醒，车门状态还没上报"
                    ((d and 0x0F) == 0) -> "现在四门都是关着的 ✓"
                    else -> "还有车门开着，先全部关好"
                }
            }
            "door_lf", "door_lr", "door_rf", "door_rr" -> {
                val d = doorByte()
                if (!doorReady(d) || baseDoor < 0) "等车辆数据…"
                else {
                    val diff = (d xor baseDoor) and 0xFF
                    when {
                        diff == 0 -> "还没检测到开门"
                        Integer.bitCount(diff) > 1 -> "检测到不止一扇门开着"
                        else -> "已检测到开门 ✓（点下面按钮记住）"
                    }
                }
            }
            "trunk" -> {
                val dm = try { CabinCalib.doorAllMask().let { if (it != 0) it else 0x0F } } catch (_: Throwable) { 0x0F }
                when {
                    trunkPhase == 1 -> "后备箱已记住，现在把它关好"
                    basePayloads.isEmpty() -> "先回第 1 步做基准"
                    (doorByte() and dm) != 0 -> "还有车门开着，先全部关好"
                    else -> "打开后备箱后点下面按钮"
                }
            }
            "brake_on" -> {
                val r = reasonByte()
                if (r <= 0) "等车辆数据…"
                else if (baseReason >= 0 && r == baseReason) "还没检测到刹车，踩到底保持两秒"
                else "已检测到刹车 ✓（点下面按钮记住）"
            }
            "brake_off" -> {
                val r = reasonByte()
                if (brakeDownSample < 0) "上一步没采到，先回去踩一次刹车"
                else if (r == brakeDownSample) "刹车还踩着，先松开"
                else "已检测到松开 ✓"
            }
            "power_off" -> {
                val v = powerByte()
                if (v < 0) "等车辆数据…" else "当前电源值 $v（熄火状态下点按钮）"
            }
            "power_on" -> {
                val v = powerByte()
                if (powerOff < 0) "上一步没采到，先回去熄火"
                else if (v == powerOff) "还没检测到上电，踩刹车按启动"
                else "已检测到上电 ✓（点下面按钮记住）"
            }
            "gear_p", "gear_r", "gear_n", "gear_d" -> {
                val want = when (s.id) {
                    "gear_p" -> 1; "gear_r" -> 2; "gear_n" -> 3; else -> 4
                }
                val raw = gearRaw()
                val name = when (raw) { 1 -> "P"; 2 -> "R"; 3 -> "N"; 4 -> "D"; else -> "" }
                when {
                    raw < 0 -> "还没读到档位 —— 一直读不到就点下面「跳过这一步」"
                    raw == 0x0F || raw == 0xFF -> "车辆不上报挡位 —— 可以跳过这一步，不影响车外判定"
                    else -> {
                        val done = when (want) {
                            1 -> gearP; 2 -> gearR; 3 -> gearN; else -> gearD
                        }
                        val wantName = when (want) { 1 -> "P"; 2 -> "R"; 3 -> "N"; else -> "D" }
                        when {
                            done >= 0 && done == raw -> "这个挡已经记住了 ✓"
                            name.isNotEmpty() -> "现在读到：$name（确认挂到 $wantName 挡再点）"
                            else -> "现在读到的挡位值 $raw"
                        }
                    }
                }
            }
            "lock" -> if (fresh32()) "已收到锁车后的状态（点按钮记住）" else "还没收到锁车数据…"
            "unlock" -> {
                if (!fresh32()) "还没收到锁车数据…"
                else if (lockedSample >= 0 && lockByte() == lockedSample) "还是上锁时的状态，先解锁"
                else "已收到解锁后的状态 ✓"
            }
            else -> ""
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 刷新
    // ══════════════════════════════════════════════════════════════════

    private var lastLive = ""

    private val tick = object : Runnable {
        override fun run() {
            if (destroyed) return
            if (!ready && cardDone.visibility != View.VISIBLE) {
                renderConnect()
            } else {
                if (steps.isNotEmpty() && cardStep.visibility == View.VISIBLE) {
                    val t = liveHint()
                    if (t != lastLive) {
                        lastLive = t
                        stepLive.text = t
                    }
                }
                if (advBody.visibility == View.VISIBLE) renderAdv()
            }
            ui.postDelayed(this, 500)
        }
    }

    /** 排障面板（默认收起）—— 只给工程师看，正常流程用不到。 */
    private fun renderAdv() {
        val snap = synchronized(lock) {
            intArrayOf(
                live.n23, live.n32, live.n36, live.door, live.reason,
                live.p7, live.lock, live.gear, live.gear36,
                live.n28, live.door28
            )
        }
        val link = try { BleDirectSession.subTestStatus() } catch (_: Throwable) { "链路：读取失败" }
        val note = synchronized(lock) { lastNote }
        /* ★ 3.26.92：帧数不再只报写死的那三条 —— 本车推什么就列什么。 */
        val counts = synchronized(lock) {
            if (frameCounts.isEmpty()) "（还没收到任何帧）"
            else frameCounts.entries.sortedBy { it.key }
                .joinToString("  ") { "0x%02X×%d".format(it.key, it.value) }
        }
        val book = try { PassiveFrameBook.summaryText() } catch (_: Throwable) { "" }
        advBody.text = buildString {
            append(link).append('\n')
            append("帧数（页面打开期间）：").append(counts).append('\n')
            /* 台账含页面打开之前收到的 —— 刚进页面就知道本车推过哪些类型，不用干等。 */
            if (book.isNotEmpty()) append("本车推过（含进页面前）：").append(book).append('\n')
            append("车门=0x%02X 刹车=0x%02X p7=0x%02X 锁=0x%02X 电源=0x%02X\n"
                .format(
                    snap[3] and 0xFF, snap[4] and 0xFF, snap[5] and 0xFF,
                    snap[6] and 0xFF, powerByte() and 0xFF
                ))
            append("档位：0x32p10=%d 0x36p2=%d（映射后=%d）\n"
                .format(snap[7], snap[8], try { CabinCalib.mapGear(if (snap[8] >= 0) snap[8] else snap[7]) } catch (_: Throwable) { 0 }))
            /* ★ 3.26.109：0x28 单列一行 —— 门位取源现在是 0x23/0x28 字段级并集，
               这里能直接看出这台车到底推没推 0x28、门位是多少。 */
            append("0x28：n=%d 门位=0x%02X（mCarDoorState %s）\n"
                .format(snap[9], snap[10] and 0xFF, if (fresh28()) "新鲜" else "过期"))
            if (note.isNotEmpty()) append(note)
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 小部件
    // ══════════════════════════════════════════════════════════════════

    private fun bigButton(label: String, color: String, heightDp: Int): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(typeface, Typeface.BOLD)
            background = rounded(color, 18)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)
            ).apply { topMargin = dp(14) }
            isClickable = true
            isFocusable = true
        }

    private fun link(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor("#8A94A6"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(0, dp(10), dp(24), dp(6))
        isClickable = true
    }

    private fun rounded(color: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
