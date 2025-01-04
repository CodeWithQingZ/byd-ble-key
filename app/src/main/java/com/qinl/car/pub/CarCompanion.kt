package com.qinl.car.pub

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import java.util.concurrent.Executor
import java.util.regex.Pattern

/**
 * ★★★ 3.14.44：接入 CompanionDeviceManager（配套设备管理）——
 * Google 官方给「外部设备自动重连 / 划掉后台也要活着」场景的**唯一正道**。
 *
 * ── 为什么必须走这条路（都是官方文档 / AOSP 源码原文，不是我猜的）──
 *
 * ① Android 12+ 起，App 在后台**不许**启动前台服务（抛 ForegroundServiceStartNotAllowedException）。
 *    官方《Restrictions on starting a foreground service from the background》的豁免清单里，
 *    有且仅有一条是为「外部设备」场景准备的：
 *      "Your app uses the Companion Device Manager and declares the
 *       REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND permission or the
 *       REQUEST_COMPANION_RUN_IN_BACKGROUND permission.
 *       **Whenever possible, use REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND.**"
 *    ⇒ 不走这条路，所有「被杀了再拉起来」的土办法（双进程互拉 / 心跳闹钟 / 开机广播）
 *      在 Android 12+ 上**都会被系统拒绝** —— 这就是「划掉后台就不动作」的架构级根因。
 *
 * ② AOSP `CompanionDeviceService` 类注释：
 *      "The app will be kept alive for as long as the device is nearby.
 *       If the app is not running at the time device gets connected, the app will be woken up."
 *      "The system binding CompanionDeviceService elevates the priority of the process ...
 *       may prevent the Low-memory killer from killing the process."
 *    ⇒ 扫描由**系统**替我们做（不依赖我们的进程活着），车机一进范围就把 App 唤醒 + 提权。
 *
 * ③ 官方《在后台通信》「保持连接」一节给出的方案：
 *      "使用 CompanionDeviceService 和 REQUEST_COMPANION_RUN_IN_BACKGROUND 或
 *       REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND 权限，从后台启动服务。"
 *
 * ── 为什么门槛定在 API 33(Android 13) 而不是 31 ──
 *   CompanionDeviceService 本身自 Android 12(31) 就有，但**发起关联**这一步的 API 变了：
 *   · API 26~32：`associate(request, Callback, Handler)` + 回调 `onDeviceFound(IntentSender)`
 *   · API 33+  ：`associate(request, Executor, Callback)` + 回调
 *                `onAssociationPending(IntentSender)` / `onAssociationCreated(AssociationInfo)`
 *   compileSdk 34 的 android.jar 里 **`onDeviceFound` 已被移除**（无法 override），
 *   硬写旧路径编译不过；而旧路径又要靠反射 + 拿不到 AssociationInfo（MAC）——
 *   收益极低、风险极高。所以 <33 直接走「不支持」提示，保留原有扫描链路兜底。
 *   （用户在用的机器是 Android 15，远高于此门槛。）
 *
 * ── 与旧方案的分工（互补，不是替代）──
 *   · CDM（本文件）：系统主动盯车机 MAC → 唤醒 App → 凭豁免权合法拉起前台服务。**正路**。
 *   · PendingIntent 托管扫描（BleScanService.ensureHostedScan）：进程死透时的最后一道兜底。
 *   · 双进程互拉 / 心跳闹钟 / 开机广播：进程还在但扫描协程死了时的自愈。
 *
 * ── ★★★ 3.14.45：修「每次开 App 都弹关联框」───
 *   现象：用户反馈每次打开 App 都弹系统的「要允许 BYD 控车访问 BYD BLE3 吗」框，每次都要点。
 *   根因：小米 HyperOS / MIUI 上 `CompanionDeviceManager.myAssociations` 会**漏报**已经关联过的
 *        BLE 设备（系统设置里关联是存在的，但 API 查不到）→ `isAssociated()` 每次都判 false
 *        → MainActivity 每次 onCreate 都以为「还没关联」→ 每次都自动弹框。
 *   修法（两层，双保险）：
 *     ① **已询问门控** `everAsked()`：自动弹框**最多一次**。MainActivity 里先查这个标记，
 *        问过一次之后，无论系统查询结果如何，都**不再自动弹**。用户仍可在界面手动点重新关联。
 *     ② **本地关联标记兜底** `localAssocOk()`：关联成功那一刻把标记落盘；只要标记在，
 *        `isAssociated()` 就认为「已关联」，不再依赖会漏报的 `myAssociations`。
 *   两者合一 = 关联框最多弹一次、之后永不骚扰，且后台常驻链路照常工作。
 */
object CarCompanion {

    /**
     * 车机 BLE 广播名的匹配正则（CDM 的 `setNamePattern`）。
     *
     * ★★★ 3.15.79（用户 2026-10-11「刚加的按钮扫描不到任何东西」）：**必须放宽**。
     *   `BluetoothLeDeviceFilter.setNamePattern` 用的是 `Matcher.matches()` = **全匹配**，
     *   写死 `"BYD BLE3"` 只能匹配名字**正好等于**它的设备 —— 只要广播名带一点点后缀 /
     *   下划线 / 车型不同（U8 是 `BYD_BLE5`、部分车机是 `BYD BLE3-xxxx`），就**一个都列不出来**
     *   （现象正是"框弹出来但空"）。
     *   改用「含 BYD + 含 BLE、忽略大小写」的宽松式：覆盖 `BYD BLE3` / `BYD_BLE5` / 各种后缀。
     *   代价：框里可能同时列出附近**别的**比亚迪设备 —— 用户在**自己车边**选，靠名字+信号强度
     *   能分辨（系统框本来就会标出每个设备的名称与 RSSI）。
     */
    val CAR_NAME_PATTERN: String get() = AdvancedConfig.text("cdm.namePattern")

    private const val PREFS = "qinl_companion"
    private const val KEY_MAC = "assoc_mac"

    /** ★3.14.45：是否已经自动询问过用户（防每次开 App 都弹关联框） */
    private const val KEY_ASKED = "asked_once"

    /** ★3.14.45：本地「关联成功」兜底标记（部分 ROM 的 myAssociations 会漏报 BLE 设备） */
    private const val KEY_ASSOC_OK = "assoc_ok"

    /** 关联选择框的 requestCode（走 Activity.onActivityResult 兜底路径时用） */
    const val REQ_ASSOCIATE = 8801

    /**
     * 由 MainActivity 注入：把系统选择框的 IntentSender 交给 ActivityResultLauncher 弹框。
     * 用 launcher 而不是 startIntentSenderForResult，是为了不占用 MainActivity.onActivityResult
     * （那条链路已经被 WebBridge 的图片选择器占了）。
     */
    @Volatile
    var senderLauncher: ((IntentSender) -> Unit)? = null

    @Volatile
    private var createdCb: ((String) -> Unit)? = null

    @Volatile
    private var failedCb: ((String) -> Unit)? = null

    // ── 能力探测 ─────────────────────────────────────────────────

    /** 系统是否具备配套设备配对能力（Android 8+ 且 OEM 未裁剪） */
    fun isSupported(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

    /**
     * 「关联 + 观察」这条完整链路是否可用。
     * 要求 Android 13(API 33)+ —— 原因见文件头「为什么门槛定在 API 33」。
     */
    fun canObserve(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private fun manager(ctx: Context): CompanionDeviceManager? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return try {
            ctx.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager
        } catch (t: Throwable) {
            null
        }
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 已关联的设备地址列表（大写 MAC） */
    fun associations(ctx: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return emptyList()
        val m = manager(ctx) ?: return emptyList()
        return try {
            m.myAssociations.mapNotNull { it.deviceMacAddress?.toString() }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    /**
     * 该 MAC 是否已建立关联（关联后才允许 startObservingDevicePresence）。
     *
     * ★3.14.45 双层判断：先问系统；系统漏报（小米 HyperOS 常见）时用本地标记兜底。
     * 这样就不会因为 ROM 漏报而误判为「未关联」，进而每次开 App 都弹框。
     */
    fun isAssociated(ctx: Context, mac: String): Boolean {
        if (mac.isBlank()) return false
        if (associations(ctx).any { it.equals(mac, ignoreCase = true) }) return true
        return localAssocOk(ctx)
    }

    // ── 本地记录（只存「上次关联成功的 MAC」，用于开机后自动恢复观察）──

    fun savedMac(ctx: Context): String =
        try {
            prefs(ctx).getString(KEY_MAC, "") ?: ""
        } catch (t: Throwable) {
            ""
        }

    private fun saveMac(ctx: Context, mac: String) {
        try {
            prefs(ctx).edit().putString(KEY_MAC, mac.uppercase()).apply()
        } catch (_: Throwable) {
        }
    }

    // ── ★3.14.45：已询问门控 + 本地关联标记 ──────────────────────

    /**
     * 是否已经**自动**询问过用户一次。
     * MainActivity 的自动弹框逻辑靠它做门控 —— 问过一次就再也不自动弹。
     */
    fun everAsked(ctx: Context): Boolean = try {
        prefs(ctx).getBoolean(KEY_ASKED, false)
    } catch (t: Throwable) {
        false
    }

    /** 标记「已自动询问过」（发起关联时调用；无论用户最终确认还是取消） */
    fun markAsked(ctx: Context) {
        try {
            prefs(ctx).edit().putBoolean(KEY_ASKED, true).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 本地「关联成功」兜底标记。
     * 小米 HyperOS 等 ROM 的 `myAssociations` 会漏报 BLE 设备关联，靠它兜底，
     * 保证「关联成功过一次」之后不再被判为未关联。
     */
    fun localAssocOk(ctx: Context): Boolean = try {
        prefs(ctx).getBoolean(KEY_ASSOC_OK, false)
    } catch (t: Throwable) {
        false
    }

    fun setLocalAssocOk(ctx: Context, ok: Boolean) {
        try {
            prefs(ctx).edit().putBoolean(KEY_ASSOC_OK, ok).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 重置「已询问」标记 —— 仅在用户**主动**要求重新弹出关联框时用。
     * （正常流程永远不需要调；留着是为了给界面「重新关联」入口留余地。）
     */
    fun resetAsked(ctx: Context) {
        try {
            prefs(ctx).edit().putBoolean(KEY_ASKED, false).apply()
        } catch (_: Throwable) {
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.169：**「问了但没成」不再算用掉机会**（用户 2026-10-07 指出的真缺陷）
    //
    //   用户原话：「CDM 界面只有在 App 安装后启动的第一次会弹。之后都不能选择了。
    //             如果用户第一次启动的时候不在车边，那么这个选择是失效的是不是？」
    //   —— **对，而且就是这里写死的**：原来 `associate()` **一进来就落 `asked_once`**
    //      （注释原文"无论用户最终确认/取消"）⇒ 用户在家/办公室第一次打开 App
    //      （车不在旁边，系统选择框里**根本没有设备可选**）⇒ 那次机会**一次性用光**
    //      ⇒「系统后台常驻（划掉后台也能被唤醒）」**永久开不成**，只剩扫描兜底。
    //
    //   新规则：
    //     · **只有"真的关联成功"才置 `asked_once`**（见 [associate] 的 onAssociationCreated
    //       / picker 成功路径）——失败/取消**一律不置位** ⇒ 下次进 App 还能再弹；
    //     · 但也不能无限弹（上次就是因为"每次开 App 都弹"才加的这道闸）⇒
    //       失败累计 [MAX_AUTO_FAILS] 次后停止自动弹，**界面上的手动入口照常可用**；
    //     · 再叠加 [MainActivity] 的「**附近先得有车才弹**」（选择框里没设备 = 白弹）。
    // ══════════════════════════════════════════════════════════════════════

    private const val KEY_FAILS = "assoc_fails"
    private val MAX_AUTO_FAILS: Int get() = AdvancedConfig.int("cdm.maxAutoFails")

    /** 关联失败/取消的累计次数（跨重启，落盘）。 */
    fun failCount(ctx: Context): Int = try {
        prefs(ctx).getInt(KEY_FAILS, 0)
    } catch (_: Throwable) {
        0
    }

    /** 记一次"发起过但没成"（用户取消 / 系统报错 / 框里没设备可选）。 */
    fun bumpFail(ctx: Context) {
        try {
            prefs(ctx).edit().putInt(KEY_FAILS, failCount(ctx) + 1).apply()
        } catch (_: Throwable) {
        }
    }

    /** 关联成功 ⇒ 失败计数清零（将来若要重关联，重新给足机会）。 */
    fun resetFails(ctx: Context) {
        try {
            prefs(ctx).edit().putInt(KEY_FAILS, 0).apply()
        } catch (_: Throwable) {
        }
    }

    /** 自动弹框是否还有机会：没成功过、且失败次数没到上限。 */
    fun canAutoAsk(ctx: Context): Boolean =
        !everAsked(ctx) && failCount(ctx) < MAX_AUTO_FAILS

    // ── 关联（一次性动作：用户点一下系统对话框选中车机）────────────

    /**
     * 发起关联。必须在 Activity 可见时调用（系统规定必须弹用户确认框，不能静默关联）。
     *
     * ★★★ 3.14.169：**不再一进来就落「已询问」标记**（原来那样做等于"点了就算用掉机会"：
     *   用户第一次不在车边、框里没设备可选，一次机会就没了，见上面 [canAutoAsk] 的说明）。
     *   现在：**只有真正关联成功**才置位（成功路径里调 [markAsked] + [resetFails]）；
     *   失败/取消走 [bumpFail]，累计到 [MAX_AUTO_FAILS] 次才停止自动弹。
     *
     * @param onCreated 关联成功回调，参数是车机 MAC
     * @param onFailed  失败回调，参数是原因（给界面提示用）
     */
    fun associate(activity: Activity, onCreated: (String) -> Unit, onFailed: (String) -> Unit) {
        if (!isSupported(activity)) {
            onFailed("本机系统不支持配套设备管理（需 Android 8+）")
            return
        }
        if (!canObserve()) {
            onFailed("系统版本过低：需 Android 13+ 才能开启后台常驻")
            return
        }
        val m = manager(activity)
        if (m == null) {
            onFailed("取不到 CompanionDeviceManager 服务")
            return
        }
        createdCb = onCreated
        failedCb = onFailed

        // ⚠ CDM 的扫描过滤器只支持「设备名正则」和「服务 UUID」，**不支持按 MAC 过滤**
        //   （官方文档明确列出）。车机 BLE 广播名固定是 "BYD BLE3"，用它匹配最稳。
        val filter = BluetoothLeDeviceFilter.Builder()
            .setNamePattern(Pattern.compile(CAR_NAME_PATTERN))
            .build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(true)
            .build()

        val cb = object : CompanionDeviceManager.Callback() {

            /** 系统准备好选择框 → 交给 Activity 弹出来 */
            override fun onAssociationPending(intentSender: IntentSender) {
                deliver(intentSender, activity)
            }

            /** 用户确认后直接拿到 AssociationInfo（含真实 MAC） */
            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                val mac = associationInfo.deviceMacAddress?.toString().orEmpty()
                if (mac.isNotBlank()) saveMac(activity, mac)
                setLocalAssocOk(activity, true)   // ★3.14.45：落兜底标记
                // ★ 3.14.169：**成功才算"问过了"**；失败/取消一律不置位（见 canAutoAsk 的说明）。
                markAsked(activity)
                resetFails(activity)
                AppLog.add("CDM：关联成功 → ${AppLog.maskId(mac)}（系统已接管该设备的进出观测）")
                createdCb?.invoke(mac)
                createdCb = null
                failedCb = null
                if (mac.isNotBlank()) startObserving(activity, mac)
            }

            override fun onFailure(error: CharSequence?) {
                val msg = error?.toString() ?: "未知错误"
                // ★ 3.14.169：**失败不落「已询问」标记**，只累计失败次数 ⇒ 下次进 App 还能再弹
                //   （累计到 MAX_AUTO_FAILS 次才停手）。原来这里什么都不做、而标记已提前落盘，
                //   导致"第一次没选成 ⇒ 以后再也没机会"。
                bumpFail(activity)
                AppLog.add("CDM：关联失败（第 ${failCount(activity)}/$MAX_AUTO_FAILS 次）→ $msg")
                failedCb?.invoke(msg)
                createdCb = null
                failedCb = null
            }
        }

        try {
            m.associate(request, Executor { it.run() }, cb)
            AppLog.add("CDM：已发起关联请求（等用户在系统对话框里选车机）")
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            AppLog.add("CDM：发起关联异常 → $msg")
            onFailed(msg)
        }
    }

    private fun deliver(sender: IntentSender?, activity: Activity) {
        if (sender == null) return
        val launcher = senderLauncher
        if (launcher != null) {
            try {
                launcher.invoke(sender)
                return
            } catch (t: Throwable) {
                AppLog.add("CDM：launcher 弹框失败，回退 startIntentSenderForResult → " + (t.message ?: ""))
            }
        }
        try {
            @Suppress("DEPRECATION")
            activity.startIntentSenderForResult(sender, REQ_ASSOCIATE, null, 0, 0, 0)
        } catch (t: Throwable) {
            AppLog.add("CDM：弹框失败 → " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * 关联选择框的结果兜底。
     * API 33+ 的正常路径已由 onAssociationCreated 拿到 MAC；这里只在它没拿到时
     * （用户取消 / 个别 ROM 走了 old-style 返回）补一个结果，并清掉挂起的回调。
     */
    fun onPickerResult(ctx: Context, resultCode: Int, data: Intent?) {
        if (createdCb == null && failedCb == null) return   // 已由 onAssociationCreated 处理

        if (resultCode != Activity.RESULT_OK) {
            // ★ 3.14.169：取消 = 没关联成 ⇒ 只累计失败，**不落「已询问」标记**（下次还能再弹）。
            bumpFail(ctx)
            AppLog.add("CDM：用户取消了关联选择（第 ${failCount(ctx)}/$MAX_AUTO_FAILS 次）")
            failedCb?.invoke("已取消")
            createdCb = null
            failedCb = null
            return
        }

        val mac = try {
            @Suppress("DEPRECATION")
            (data?.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE) as? BluetoothDevice)?.address
        } catch (t: Throwable) {
            null
        }.orEmpty()

        if (mac.isBlank()) return   // 交给 onAssociationCreated，不在这里报错

        saveMac(ctx, mac)
        setLocalAssocOk(ctx, true)   // ★3.14.45：落兜底标记
        // ★ 3.14.169：picker 成功路径同样"成功才算问过"。
        markAsked(ctx)
        resetFails(ctx)
        AppLog.add("CDM：关联成功（picker 路径）→ ${AppLog.maskId(mac)}")
        createdCb?.invoke(mac)
        createdCb = null
        failedCb = null
        startObserving(ctx, mac)
    }

    // ── 观察设备进出（真正让我们「划掉后台也能被唤醒」的那一步）────

    /**
     * 请系统开始观察该车机的进出。
     *
     * 这一步之后，**系统自己**去扫这个 MAC：车机进入 BLE 范围时，
     * 系统会 bind 我们的 [CarCompanionService] 并回调 onDeviceAppeared()，
     * 即使 App 已被划掉、进程早已不在。
     *
     * @return true = 已交给系统观察
     */
    fun startObserving(ctx: Context, mac: String): Boolean {
        if (mac.isBlank()) return false
        if (!canObserve()) {
            AppLog.add("CDM：系统低于 Android 13，无法注册系统级观察（靠托管扫描兜底）")
            return false
        }
        val m = manager(ctx) ?: return false
        return try {
            m.startObservingDevicePresence(mac.uppercase())
            saveMac(ctx, mac)
            AppLog.add("CDM：已请系统观察 ${AppLog.maskId(mac)}（划掉后台也会被唤醒）")
            true
        } catch (t: Throwable) {
            AppLog.add(
                "CDM：观察注册失败 → " + (t.message ?: t.javaClass.simpleName) +
                    "（该设备可能还没关联过）"
            )
            false
        }
    }

    fun stopObserving(ctx: Context, mac: String) {
        if (mac.isBlank() || !canObserve()) return
        try {
            manager(ctx)?.stopObservingDevicePresence(mac.uppercase())
            AppLog.add("CDM：已停止观察 ${AppLog.maskId(mac)}")
        } catch (_: Throwable) {
        }
    }

    /**
     * 幂等自愈：把「关联 MAC / 观察注册」在任何一次 App 起来时对齐一遍。
     * 每次 MainActivity onCreate、每次服务启动都可以安全调用。
     *
     * ★3.14.45：绝不在这里弹框 —— 只做「已经关联过 → 恢复观察」的动作。
     * 弹框的唯一入口是 MainActivity 的自动询问（受 everAsked 门控）和用户手动点击。
     *
     * @return true = 已关联且已在观察（健康态）
     */
    fun ensureObserving(ctx: Context): Boolean {
        if (!canObserve()) return false
        val mac = savedMac(ctx).ifBlank {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        }
        if (mac.isBlank()) return false
        if (!isAssociated(ctx, mac)) {
            AppLog.add("CDM：${AppLog.maskId(mac)} 还没关联过（需要用户在界面上点一次「开启后台常驻」）")
            return false
        }
        return startObserving(ctx, mac)
    }

    /** 给界面 / 日志用的一行状态（当前无界面调用点，仅诊断用）。 */
    fun statusText(ctx: Context): String {
        if (!isSupported(ctx)) return "系统不支持"
        if (!canObserve()) return "系统版本过低（需 Android 13+ 才能后台唤醒）"
        val mac = savedMac(ctx).ifBlank {
            CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        }
        return when {
            mac.isBlank() -> "待开启（先扫码连一次车机）"
            isAssociated(ctx, mac) -> "已开启 · 系统后台常驻（$mac）"
            // ★ 3.14.169：闸门已改成「失败累计 MAX_AUTO_FAILS 次才停手」（见 canAutoAsk）。
            //   走到车旁、切回 App 时会自动再弹一次 ⇒ 这里不承诺任何"手动重开"入口（界面没有）。
            failCount(ctx) >= MAX_AUTO_FAILS -> "未开启（自动尝试 $MAX_AUTO_FAILS 次未成功，已停手）"
            else -> "待开启（走到车旁会自动弹系统选择框）"
        }
    }

    /**
     * ★★★ 3.15.78（用户 2026-10-11）：「CDM 能不能检查，做个（状态）检查的按钮也可以。」
     *
     *   设置页「系统级唤醒（CDM）」的手动检查入口 —— 把下面这些一次铺开，
     *   省得再靠"弹框成了没有"来猜：
     *     · 系统/ROM 到底支不支持、版本够不够（<13 根本不能后台唤醒）；
     *     · 目标车机 MAC 拿到了没有（没拿到 = 连一次车才会写入 `BLE_TARGET_MAC`）；
     *     · 系统关联表里有没有这台车（部分 ROM 会漏报，故另有本地标记兜底）；
     *     · 自动弹框资格 —— **这是"再也不弹了"的元凶**：失败累计到 [MAX_AUTO_FAILS]
     *       就永久停手（用户不在车边点几次取消就会踩到），需要手动重来；
     *     · **当前是否正连着车机** —— 已连接 ⇒ 车机不发广播 ⇒ 系统关联框必然为空
     *       （CDM 让路的必要性就写在这行上）。
     *
     * @return 多行纯文本（前端直接铺在面板里，不做结构化解析）。
     */
    fun diagnose(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("系统支持 CDM：").append(if (isSupported(ctx)) "是" else "否（需 Android 8+）").append('\n')
        sb.append("系统版本：Android ").append(Build.VERSION.SDK_INT)
            .append(if (canObserve()) "（≥13，可后台唤醒）" else "（<13，不能后台唤醒）").append('\n')

        val target = CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim()
        sb.append("目标车机 MAC：").append(target.ifEmpty { "（还没有 · 先连一次车）" }).append('\n')

        val assoc = associations(ctx)
        sb.append("系统关联表：").append(assoc.size).append(" 条")
        if (assoc.isNotEmpty()) sb.append("　").append(assoc.joinToString(" / ") { AppLog.maskId(it) })
        sb.append('\n')

        val localMac = savedMac(ctx)
        sb.append("本地记录 MAC：").append(localMac.ifEmpty { "（无）" }).append('\n')
        sb.append("本地关联标记：").append(if (localAssocOk(ctx)) "有" else "无").append('\n')

        sb.append("自动弹框：").append(
            when {
                everAsked(ctx) -> "已成功关联过（不再自动弹）"
                failCount(ctx) >= MAX_AUTO_FAILS ->
                    "已失败 ${failCount(ctx)} 次 → 已停手（必须手动重来）"
                else -> "可自动弹（已失败 ${failCount(ctx)}/$MAX_AUTO_FAILS 次）"
            }
        ).append('\n')

        val key = target.ifBlank { localMac }
        sb.append("该车机已关联：").append(
            when {
                key.isBlank() -> "—（MAC 未知，无法判断）"
                isAssociated(ctx, key) -> "是"
                else -> "否"
            }
        ).append('\n')

        sb.append("附近有车：").append(if (BleScanService.hasNearbyCar()) "是" else "否").append('\n')
        sb.append("扫描过滤器：").append(CAR_NAME_PATTERN).append('\n')
        sb.append("车机连接：").append(
            if (GattProbe.isConnected()) "已连接（⚠ 系统框扫不到，需先让路断连）" else "未连接"
        ).append('\n')
        sb.append("CDM 让路：").append(
            if (GattProbe.isPaused()) "进行中（车机已断开、暂停重连；系统框此时才扫得到）" else "未让路"
        ).append('\n')

        // ★ 3.15.80（用户「没登录还是扫不到」）：蓝牙扫描**到底有没有在收信** ——
        //   直接区分「扫描根本没工作」和「车机不在广播」，是这次排障的关键可观测点。
        val ago = BleScanService.lastBroadcastAgoMs()
        sb.append("扫描收信：").append(
            when {
                ago < 0L -> "从未收到过蓝牙广播（⚠ 扫描被系统限制 / 附近无任何 BLE 设备）"
                ago < 15_000L -> "正常（最近 ${ago / 1000}s 前还收到）"
                else -> "已停 ${ago / 1000}s（⚠ 扫描疑似被系统掐掉，会自动重建）"
            }
        ).append('\n')

        val locOn = try {
            val lm = ctx.getSystemService(android.content.Context.LOCATION_SERVICE) as? android.location.LocationManager
            lm?.isLocationEnabled == true
        } catch (_: Throwable) { false }
        sb.append("位置服务开关：").append(
            if (locOn) "开" else "关（⚠ 多数机型要求它开启，否则 BLE 扫描收不到任何广播）"
        ).append('\n')

        // ★★★ 3.15.81（用户 2026-10-11「在车里一直扫不到」）：
        //   查资料锤定 —— 只要 App 声明了 BLUETOOTH_SCAN 而**没有** neverForLocation
        //   （本工程 2026-09-22 为修小米 HyperOS 权限弹窗 bug 正是这么改的），
        //   系统就把 BLE 扫描当「定位能力」管：系统定位总开关一关、或缺权限时，
        //   startScan **静默零回调**（不报错、不抛异常），表现和「车不在附近」一模一样。
        //   ⇒ 这里把「附近的设备权限 / 定位权限 / 位置服务」三态摊开，并直接给结论。
        val scanPerm = ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
        val locPerm = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        sb.append("附近的设备权限：").append(if (scanPerm) "已允许" else "未允许 ⚠").append('\n')
        sb.append("定位权限：").append(if (locPerm) "已允许" else "未允许 ⚠").append('\n')

        val verdict = when {
            !scanPerm -> "❌ 缺「附近的设备」权限 → 应用信息 → 权限 → 附近的设备 打开"
            Build.VERSION.SDK_INT >= 31 && !locPerm ->
                "❌ 缺「位置信息」权限 → 应用信息 → 权限 → 位置 打开"
            !locOn -> "❌ 系统「位置信息」总开关关着 → 下拉通知栏点开「定位」（小米必开）"
            ago < 0L -> "⚠ 一条广播都没收到；上面若都正常 ＝ 系统限流或周围真无 BLE"
            else -> "✅ 扫描在收信；若仍找不到车机 ＝ 车机当时没在广播"
        }
        sb.append("诊断结论：").append(verdict)
        return sb.toString()
    }
}
