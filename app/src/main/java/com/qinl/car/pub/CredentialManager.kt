package com.qinl.car.pub

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * 凭据管理器 —— 比亚迪账号/巴法云/硅基流动 API Key 全部用 Android Keystore 加密存储
 * 死命令三：服务器上不许留明文账密 → 本机 Keystore 硬件加密，天然满足
 */
object CredentialManager {
    private const val PREFS_NAME = "qinl_secure_prefs"

    // ★★★ 2026-09-29 本地化：服务器四项（server_host / server_port / server_key / server_master）
    //   **连同它们的 getter 一起删除** —— App 现在直连比亚迪云，这些东西既不再读也不再写。
    //   （老版本存在本机加密存储里的那几个键留着不动，只是没人再读了；卸载 App 自然清空。）

    // 比亚迪账号：**本机加密存储是唯一数据源**，从不上传任何地方（用户死命令三）
    const val BYD_USERNAME = "byd_username"
    const val BYD_PASSWORD = "byd_password"
    const val BYD_PIN = "byd_pin"
    const val BYD_VIN = "byd_vin"
    // ★★★ 3.14.69（用户：「每次 App 划掉后台重新打开都必须重新登录比亚迪账号，不然获取不到
    //   车况」的根因）：本账号是否必须走 `identifierType=2`（非车主/被授权账号的降级档）。
    //
    //   这个事实以前**只记在 BydCloud 的内存变量里**（preferIdentifierType2），
    //   进程被划掉 → 归零 → 重开后第一次请求退回默认档（identifierType=0）→
    //   云端拒绝（实测回 code=224，**不是** 240）→ 而 240 降级逻辑不触发 →
    //   于是永久卡在"取不到车况"，**只能手动重新登录一次才恢复**（登录过程会重新探明这一档）。
    //
    //   落盘后：命中一次就永久记住，重启第一件事就是读回来，再不用重新登录。
    const val BYD_IDT2 = "byd_identifier_type2"

    // ★★★ 3.15.62：车辆能力（电动尾门）—— getLatestConfig 判定结果，**按 VIN 落盘**
    //   （每车只拉一次配置表；换车/换账号 VIN 变了才重新判）。值 = "1"(支持) / "0"(不支持)。
    const val BYD_CAP_TRUNK_VIN = "byd_cap_trunk_vin"
    const val BYD_CAP_TRUNK = "byd_cap_trunk"
    // ★★★ 3.15.84：能力判定的**判据版本号**。判据（端点/参数/口径）一变就抬版本，
    //   旧版落盘的结果自动作废、重拉一次 —— 否则老用户会被旧判定永久钉死
    //   （这正是「代码改了、用户那儿还是老样子」的经典陷阱）。
    const val BYD_CAP_TRUNK_RULE = "byd_cap_trunk_rule" 

    // ★★★ 2026-10-11（用户规格）：「登录」= **四步全部走完**才算数：
    //   ① 登录（账号/密码/控制密码）② 判定账户身份（主/授权）③ 取 VIN ④ 取蓝牙钥匙。
    //   "1" = 四步全绿 → 界面按钮切成「退出登录」；空 = 未完成 → 按钮仍是「保存账户并测试」。
    //   由 [WebBridge.loginFlow] 四步跑完时置位；退出账户 / 换账号时清除。
    const val LOGIN_READY = "login_ready"
    // ★★★ 2026-10-12（用户要求）：**登录时是否自动获取蓝牙钥匙**（账户页新增的勾选项，默认勾选）。
    //   "0" = 用户取消了勾选 ⇒ 只登录账户（前三步），**不自动取钥匙**，
    //         蓝牙钥匙改由「蓝牙」页的「扫码授权钥匙」获取；
    //   空 / 其它 = 勾选（默认）⇒ 登录后自动取钥匙（与旧版一致）。
    //   由 [WebBridge.saveConfig] 落盘；[com.qinl.car.pub.byd.BydLoginKeyFetch.runLoginFlow]
    //   第④步、[com.qinl.car.pub.byd.BydLoginKeyFetch.needsAutoPrepare] 据此决定是否取钥匙。
    const val LOGIN_GET_BLE_KEY = "login_get_ble_key"
    // 巴法云：**只认私钥 UID（32 位，MQTT clientId），不认登录账号密码**
    //   ⚠ UID 等同密钥：不许回显到任何日志 / Toast / 崩溃报告里。
    const val BEMFA_UID = "bemfa_uid"

    // ★ 日志接收地址（公开版**默认留空** ⇒ 不上传，只写本机文件；由用户在设置页填）。
    //   ⚠ 公开发布版不内置任何开发者的私有地址 —— 留空时 [LogUploader] 绝不联网。
    const val LOG_HOST = "log_host"
    const val LOG_PORT = "log_port"

    // ★ 2026-09-26：设备指纹（JSON 字符串，见 [DeviceFingerprint]）。
    //   比亚迪按「设备」识别账号，指纹必须跨重启稳定 —— 服务器 /dev/shm 一清空就丢，
    //   而 pybyd_china 会回退到 imei_md5 全 0 的假值，导致登录被拒（code=2）。
    //   本机首建后写这里（加密存储），由 syncUp 随凭据一起上传 → 服务器写回 /dev/shm。
    const val DEVICE_FP = "device_fp"

    // AI：不绑定任何厂商，Base URL / Key / 模型名 全部可配（OpenAI 兼容格式）
    const val AI_BASE_URL = "ai_base_url"
    const val AI_API_KEY = "ai_api_key"
    const val AI_MODEL = "ai_model"
    const val BLE_TARGET_NAME = "ble_target_name"
    const val BLE_TARGET_MAC = "ble_target_mac"
    /** ★★★ 3.15.67：车机**真身** MAC（不变的身份）。
     *  云端 `bluetoothMacAddress` 给的就是它；车机把它写进广播的厂商数据里
     *  （实测 raw=…07FF D3 54 DA 57 FA AD）。而车机的**广播地址**是随机的、会变的
     *  ⇒ 认车必须靠真身，连接才用当前活地址（[BLE_TARGET_MAC]）。 */
    const val BLE_CAR_IDENTITY = "ble_car_identity"
    const val BLE_KA_KEY = "ble_ka_key"
    // ★ 3.8.4：车钥匙密钥的第二别名（用户口语里称 "KD"）。与 KA 同值，
    //   存一份便于后续协议若要用到独立 KD 时直接取，不影响现有链路。
    const val BLE_KD_KEY = "ble_kd_key"

    // ★★★ 扫码授权（watch 端登录 + 车辆信息）相关字段 ★★★
    //   扫码授权拿到的「真实 dk」直接写 BLE_KA_KEY（与内置 KA 同语义：32 位大写 hex 会话密钥根），
    //   让现有 BLE 数字钥匙链路（checkIkeyValid(dk,pwd,crc)）自动用上真实密钥，不再依赖内置过期值。
    const val BLE_DK_KEY = "ble_dk_key"                 // 扫码拿到的真实 dk（冗余备份，便于对照）
    const val BLE_WATCH_IMEI = "ble_watch_imei"         // 稳定的手表设备标识（扫码登录签名/加密密钥）
    const val BLE_ENCRY_TOKEN = "ble_encry_token"       // 登录后业务体加密密钥
    const val BLE_SIGN_TOKEN = "ble_sign_token"         // 登录后签名密钥
    const val BLE_KEY_NO = "ble_key_no"                 // empowerBluetoothKeyNo（进 appRnd 帧）
    const val BLE_WATCH_MAC = "ble_watch_mac"           // 服务器登记 MAC（伪地址，仅供参考）
    const val BLE_WATCH_VIN = "ble_watch_vin"           // 车辆 VIN（远控 objective）
    const val BLE_WATCH_USER_ID = "ble_watch_user_id"   // 扫码登录后账号 identifier（18 位）
    const val BLE_WATCH_PWD = "ble_watch_pwd"           // 云端 blueToothPassword（控制帧 kaKey，14 字节 hex）
    const val BLE_WATCH_PHONE = "ble_watch_phone"       // 云端 shared_bt_phone（老钥匙 uid11 首选；官方 pickUid11 的 phone 分支）
    const val BLE_WATCH_PHONE_CANDS = "ble_watch_phone_cands" // ★ 3.14.162：云端响应里正则抓到的全部 11 位号码（逗号分隔），uid11 兜底来源
    // ★★★ 3.14.0：扫码授权后用**真实 dk** 组装的 spVehiclieBtDKs
    //   = ct.b({"btDKeyInfoList":[{"dk","keyNumber","vin"}],"userId":...})  ← 对照 ka
    //   它是 createAuthenticationFrame 的**唯一有效入参**；以前写死内置那份是过期的（第 300 字符起 127 字符不同）。
    const val BLE_SP_VEHICLE_BT_DKS = "ble_sp_vehicle_bt_dks"
    // ★★★ 3.14.2：dk 的**来源标记** —— 根治"假钥匙循环污染"的关键。
    //   "scan" = 本机扫码授权直接拿到的（唯一可信来源）；空/其它 = 服务器下发或来源不明。
    //   规则：**只有 "scan" 来源的 dk 才允许上传到服务器托管**。
    //   这样即使服务器上残着历史假值，也不可能再被本机"回传确认"，污染循环被切断。
    const val BLE_DK_SRC = "ble_dk_src"

    // ★ 3.14.79：蓝牙协议选择。空/"legacy" = 老钥匙（账号+密码，零扫码）；"dk" = 旧的手表 DK 路径。
    const val BLE_PROTO_MODE = "ble_proto_mode"

    // ★★★ 3.14.87：官方手机端「登录后下发」的 DK 材料（主域 getWatchBlueInfo/register/state/syn 返回）。
    //   全部是**新增键**，绝不覆盖 dk 相关旧键（守 3.14.78 铁律）。
    const val BLE_DK_KA_KEY = "ble_dk_ka_key"           // kaKey（DK 认证 KA 密钥）
    const val BLE_DK_CERT = "ble_dk_cert"               // certificate / cert
    const val BLE_AUTH_PROTO = "ble_auth_proto"         // authBluetoothProtocol（0=老钥匙，非0=DK）
    const val RSSI_ENTER = "rssi_enter"
    const val RSSI_EXIT = "rssi_exit"
    const val DEBOUNCE_COUNT = "debounce_count"

    /**
     * ★★★ 3.15.1：**真正生效**的去抖次数（取样次数）。
     *
     * 为什么不复用 [DEBOUNCE_COUNT]：那个 key 从 3.14.143 起就是「存了但没人读」的摆设 ——
     * 自动锁车判定一直写死 6 轮。若直接把旧值接上，老用户存的默认 `3` 会立刻生效，
     * 变成「3 × 200ms = 0.6 秒就锁车」⇒ **误锁暴增**。
     * 所以另起一个 key：老 key 一律不读（等同于"未设置"），统一走新默认 5。
     */
    const val DEBOUNCE_COUNT_V2 = "debounce_count_v2"

    /**
     * ★★★ 3.15.8：**防抖时长（秒）** —— 判定窗口的组数（1 组 = 1 秒）。范围 2~10，默认 5。
     *
     * 为什么不复用 [DEBOUNCE_COUNT_V2]：那个 key 的语义是「取样**次数**」（3.15.1 起范围 3~15），
     * 而这里要的是「**秒**」（2~10）—— 同一个数值在两套语义下差 5 倍（「5 次」= 1 秒 vs「5 秒」）。
     * 若复用，老用户存的 15 会被当成 15 秒（窗口 15 组）⇒ 要等 15 秒才判，看起来像"更新完就不灵了"。
     * 另起 key ⇒ 所有用户一律回到新默认 5（用户 2026-10-09 定案：「默认值就设成 5 秒」）。
     */
    const val DEBOUNCE_SECS = "debounce_secs"

    /**
     * ★★★ 3.15.21（#231，用户 2026-10-10：「把原来的阈值方案还原，两套方案做成按钮切换
     * **默认阈值方案**」）：**靠近 / 远离的判定方案**。
     *
     *   · [PROX_MODE_THRESHOLD]（**默认**；空值 / 非法值一律回落它）= **阈值方案**
     *     = 3.15.6 及以前的口径：「三段迟滞 + 连续确认」——
     *       进入阈值 [RSSI_ENTER]（默认 -70）、离开阈值 [RSSI_EXIT]（默认 -80）、
     *       去抖**次数** [DEBOUNCE_COUNT_V2]（3~15，默认 5）。
     *   · [PROX_MODE_TREND] = **趋势方案** = 3.15.8+ 的口径：
     *       「组 + 滑动窗口 + 变化速率」，参数只有防抖**时长** [DEBOUNCE_SECS]（5~10 秒）。
     *
     * 两套参数**各自独立、互不影响**（切方案只是换判定分支，不覆盖对方的参数）；
     * 切换时两套判定状态都会清零（见 `BleScanService.evaluateProximity`）。
     */
    const val PROX_MODE = "prox_mode"
    const val PROX_MODE_THRESHOLD = "threshold"
    const val PROX_MODE_TREND = "trend"

    /**
     * ★★★ 3.15.49（用户 2026-10-11）：**趋势判定改成两个可选开关**（取代 3.15.21 的"方案二选一"）。
     *
     *   阈值方案**永远生效、不可取消**；趋势判定作为**叠加选项**挂在阈值之上：
     *   · [PROX_TREND_UNLOCK] = 1 ⇒ 解锁走**串联(AND)**：阈值达标 **且** 趋势递增，才判定"靠近"→解锁。
     *     用途：堵住趋势方案"人还在远处、一回头就被判靠近"的误解锁。
     *   · [PROX_TREND_LEAVE]  = 1 ⇒ 锁车走**并联(OR)**：阈值达标 **或** 趋势强递减，任一成立即判"远离"→锁车。
     *     用途：远场 RSSI 梯度平缓、慢速走远时阈值上不去 —— 趋势递减可提前放行，治"快走出范围还不锁"。
     *
     * 默认 0（关）⇒ 老用户升级后**行为与 3.15.6 阈值方案完全一致**（零回归）。
     * 两键各自独立、互不影响；[PROX_MODE] 保留仅为兼容旧配置（判定链已不再读它分流）。
     */
    const val PROX_TREND_UNLOCK = "prox_trend_unlock"
    const val PROX_TREND_LEAVE = "prox_trend_leave"
    // 媒体蓝牙闭环校验总开关（2026-10-04 定案）。1=开，0=关（默认关 —— 设置页那一行手动开）
    const val CAR_BT_SUPPRESS = "car_bt_suppress"
    // ★★★ 2026-10-04（「做成可调的。但是直接不显示界面…连点5次就出现微调界面」）：
    //   闭环校验的三个微调项，藏在设置页的隐藏微调面板里，普通用户看不到。
    const val CAR_BT_RETRY_MAX = "car_bt_retry_max"      // 重试上限（默认 5 次）
    const val CAR_BT_RETRY_MS = "car_bt_retry_ms"        // 重试间隔（默认 3000 ms）
    const val CAR_BT_CHANNEL = "car_bt_channel"          // 重试通道：ble（默认）/ cloud
    // ★ 2026-09-26 媒体抑制独立阈值（dBm，默认 -75）：媒体蓝牙（A2DP）连接距离比钥匙 BLE 远，
    //   人已走远媒体仍连着 → 只认"媒体已连接"会把离开锁车永久吞掉。
    //   规则：媒体已连接 **且** 钥匙 RSSI ≥ 本阈值（确实还在车边）才抑制；
    //   钥匙信号弱于阈值 = 人真的走了，照常上锁。与钥匙的进/离阈值分开调互不影响。
    const val RSSI_MEDIA_SUPPRESS = "rssi_media_suppress"
    // 车机蓝牙 MAC（用户 2026-09-18：抑制判定别拿车锁 MAC 凑数——车锁是 BLE 信标，
    //   车机是经典蓝牙 A2DP/HFP 设备，两者完全不是一个 MAC；独立存一份让用户单独绑）
    const val CAR_BT_MAC = "car_bt_mac"
    const val CAR_BT_NAME = "car_bt_name"

    /**
     * ★★★ 3.14.180（用户 2026-10-08：「车型 长按3秒后就能自定义」）：
     * 顶栏车型名的**用户自定义值**（长按顶栏车型名 3 秒设置）。
     *
     * 空串 = 未自定义 ⇒ 显示云端下发的车型名（经 cleanModelName 净化）。
     * 只影响**显示层**，不参与任何协议/判定 —— 改错了随时改回来，零风险。
     */
    const val CAR_NAME_OVERRIDE = "car_name_override"

    // ★★★ 3.15.19（#226，用户 2026-10-10：「…这个近7天趋势。报错的。」）：
    //   车辆能耗接口**本机确认不可用**的标记。值 "1" = 已确认（404 / 路径不存在）。
    //
    //   为什么要有这个位：
    //     3.15.17 引入的「车辆能耗」抄的是 `/vehicleInfo/vehicle/getEnergyConsumption`（源自 pyBYD）。
    //     2026-10-10 实测该端点**直接回 HTTP 404**（pub-logs 里所有机型、所有账号一致）——
    //     即这个路径在比亚迪车云域里根本不存在，官方 dex 里 `/vehicleInfo/vehicle/` 下也**没有**能耗路径。
    //   ⇒ 继续发只会每次刷新都刷一行 404 报错（用户看到的就是那句红色 toast）。
    //
    //   策略（与「不猜端点」一致）：**探到一次就记住，此后一个请求都不再发**；
    //   前端见 `unsupported:true` 就把整块「车辆能耗」隐藏，不留报错、不占位置。
    //   不写死成"永久不支持" —— 万一以后比亚迪把这个端点开出来，用户清一次数据即可恢复探测。
    const val ENERGY_UNSUPPORTED = "energy_unsupported"

    // ★★★ 3.14.150（用户 2026-10-06：「把上锁4联动做个开关 用户可以自由选择。
    //   如果打开 那么上锁指令，蓝牙和云端都是四联动。如果是关闭的 上锁就是单上锁。」）
    //
    //   锁车**联动**总开关，同时作用于两条上锁通道：
    //     · 蓝牙 —— [com.qinl.car.pub.bluetooth.BleLinkage.runLockChain]
    //     · 云端 —— [CloudLockChain.run]
    //   开（默认）：熄火 → 关车窗 → 锁车   ★ 3.14.194 起去掉了「关空调」（三联动）
    //   关：只发一条上锁指令，不熄火 / 不关窗
    //
    //   值语义："1" / 空 = 开；"0" = 关。默认开 = 保持既有行为，老用户升级后体感不变。
    //
    //   ★★★ 3.14.177（用户 2026-10-08：「锁车四联动。必须要保证蓝牙云端小爱这三个控制指令
    //   都是这个按钮控制。并且这个按钮不要做成简单的开启和关闭。要做成多选项 ——
    //   锁车是必选项，剩下的三个按钮是多选项。」）：
    //   **这个键退居"兼容老用户"用**，新的权威是下面的 [LOCK_STEPS]。
    //   没写过 LOCK_STEPS 时，[lockSteps] 会把本键翻译成"全选 / 一个不选"。
    const val LOCK_CHAIN = "lock_chain"

    // ★★★ 3.14.177：**锁车联动步骤**（逗号分隔的 action 名，取值只能从 [LOCK_STEP_ALL] 里挑）。
    //
    //   "off" = 熄火 · "windows" = 关车窗
    //   （★ 3.14.194 起 **"ac_off"=关空调 已从可选步骤里移除** —— 熄火即关空调，冗余。
    //     老用户配置里遗留的 `ac_off` 会被 [lockSteps] 的过滤自动丢弃，无需迁移。）
    //   · **"lock"（锁车）恒执行、不入库** —— 它是必选项，不存在"不锁车"这种配置；
    //   · **空串 = 只锁车**（等价于旧开关的"关"）。
    //
    //   ★ 三条控制通道**共用这一份配置**（3.14.177 前小爱那条是硬编码三步、完全不读配置）：
    //     · 蓝牙 —— [com.qinl.car.pub.bluetooth.BleLinkage.lockChain]
    //     · 云端 —— [CloudLockChain.chain]
    //     · 小爱语音 —— [com.qinl.car.pub.cloud.BemfaMqtt] 的 carlock006
    const val LOCK_STEPS = "lock_steps"

    /* ★ 3.15.17（#228）：原 LOCK_ALARM_SOUND（锁车失败告警音）常量已删除 ——
       整条「锁车告警」链路（60 秒云端复核 + 循环铃 + 告警通知）都不要了，见 BleScanService。 */

    private lateinit var prefs: SharedPreferences

    /** init 失败原因（供日志/界面提示）；null = 正常。 */
    @Volatile
    var initError: String? = null
        private set

    private fun create(ctx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            ctx, PREFS_NAME, masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /**
     * ★★ 2026-09-26 加固：本函数**自己吞异常，绝不外抛**（幂等，可重复调用）。
     *
     *   以前它是裸调：QinlApp 里包了 catch（注释写着"Keystore 初始化失败也要让 App 起来"），
     *   但 **BleScanService.onCreate 里是裸调** —— 一旦 Keystore / EncryptedSharedPreferences
     *   建不起来（master key 失效、旧 prefs 格式不兼容、Android 15 上的已知兼容问题），
     *   真实故障链就是：
     *     Application 兜住 → MainActivity 起来 → 启动④拉起蓝牙服务 →
     *     服务 onCreate 再 init 再抛 → **服务崩溃 = 进程崩溃 = 打开即闪退**。
     *   同一时刻 WebBridge.bleState()/config() 访问 lateinit prefs 也会
     *   UninitializedPropertyAccessException。
     *
     *   现在改成两步自救：
     *     ① 先直接建；② 失败就**删掉可能损坏的旧文件重建一次**。
     *   两步都失败 → 进入**降级只读**：get 返回默认值、put 静默丢弃。
     *   ⚠ 特别注意：降级时**绝不回落到明文 SharedPreferences** ——
     *     用户明确要求「所有资料必须加密保存，不许存明文」，
     *     所以宁可存不下（并写日志告知），也不明文落盘。
     */
    fun init(context: Context) {
        if (::prefs.isInitialized && initError == null) return   // 幂等
        try {
            prefs = create(context)
            initError = null
            return
        } catch (t: Throwable) {
            AppLog.add("⚠ 加密存储初始化失败，尝试重建：" + (t.message ?: t.javaClass.simpleName))
        }
        try {
            context.deleteSharedPreferences(PREFS_NAME)
            prefs = create(context)
            initError = null
            AppLog.add("加密存储已重建成功（原文件损坏，已清除）")
        } catch (t2: Throwable) {
            initError = t2.message ?: t2.javaClass.simpleName
            AppLog.add("✗ 加密存储不可用：填写的资料无法保存（绝不落明文）。原因：" + initError)
        }
    }

    /** 取可用的 prefs；不可用返回 null → 调用方安全降级，绝不落明文、绝不崩 */
    private fun p(): SharedPreferences? = if (::prefs.isInitialized) prefs else null

    fun put(key: String, value: String) { p()?.edit()?.putString(key, value)?.apply() }
    fun get(key: String, default: String = ""): String = p()?.getString(key, default) ?: default
    fun putInt(key: String, value: Int) { p()?.edit()?.putInt(key, value)?.apply() }
    fun getInt(key: String, default: Int = 0): Int = p()?.getInt(key, default) ?: default

    /**
     * ★ 3.15.21（#231）：当前生效的**靠近/远离判定方案**。
     *
     * 返回 [PROX_MODE_TREND] 或 [PROX_MODE_THRESHOLD]（**后者是默认**）。
     * 任何非法/空值都**回落阈值方案** —— 这样老用户升级后（从没写过这个键）
     * 直接就是用户定的默认档「阈值方案」。
     */
    fun proxMode(): String {
        val v = get(PROX_MODE, PROX_MODE_THRESHOLD)
        return if (v == PROX_MODE_TREND) PROX_MODE_TREND else PROX_MODE_THRESHOLD
    }

    /** ★ 3.15.49：解锁趋势判定开关（串联）—— 默认关。见 [PROX_TREND_UNLOCK]。 */
    fun trendUnlock(): Boolean = get(PROX_TREND_UNLOCK, "0") == "1"

    /** ★ 3.15.49：离开趋势判定开关（并联）—— 默认关。见 [PROX_TREND_LEAVE]。 */
    fun trendLeave(): Boolean = get(PROX_TREND_LEAVE, "0") == "1"

    /**
     * ★★★ 3.14.169（用户 2026-10-07：「扫码不是能返回 Mac 地址吗？直接绑定这个 mac 地址。
     *   不让用户手动选择」）：**车机蓝牙 MAC 规范化 + 形态校验**。
     *
     *   云端 `bluetoothMacAddress` 实测形如 `02:00:00:00:00:21`（12 位 hex + 冒号），
     *   但分隔符/大小写/格式可能因车型或接口版本而异。**脏值写进 [BLE_TARGET_MAC] 比不写还糟**
     *   —— 那样会直接连一台根本不存在的设备，用户看到的是"一直连不上"。
     *   ⇒ 统一成 `AA:BB:CC:DD:EE:FF`（大写、冒号）；**不合格返回空串**，调用方据此放弃绑定。
     */
    fun normMac(raw: String?): String {
        val hex = raw.orEmpty().trim().replace(Regex("[^0-9A-Fa-f]"), "")
        if (hex.length != 12) return ""
        // ★ 3.14.170：全 0 是"没填/占位"的典型写法（`00:00:00:00:00:00`）——
        //   它**形态合法但绝不可能是真实车机**，写进 BLE_TARGET_MAC 会让用户
        //   "绑定成功却永远连不上、且看不出哪里错"。宁可判为不合格、退回其它路径。
        if (hex.all { it == '0' }) return ""
        return hex.uppercase().chunked(2).joinToString(":")
    }

    /**
     * ★★★ 3.14.177：锁车联动里**可选**的步骤（**不含**必选的 lock）。
     *
     * 数组顺序 = 执行顺序，是固定的：`熄火 → 关车窗`。
     * ⚠ 顺序**不能改**：云端「关车窗」有前置校验（车必须已熄火，否则固定回 code=283），
     *   所以熄火必须排在关窗之前。
     * 用户勾选的先后顺序**不影响**这里 —— [lockSteps] 一律按本数组的次序输出。
     *
     * ★★★ 3.14.194（用户 2026-10-09：「比亚迪的熄火，和关空调的执行结果是一样。所以锁车联动中
     *   去掉关空调，只留熄火关窗锁车，四联动全部改成三联动」）：
     *   **「关空调」已从链里删除** —— 比亚迪上熄火本身就把空调关掉，这一步是冗余的，
     *   只会多占一次握手 / 一次超时（蓝牙侧每步都是一次完整重连，弱信号下最容易挂的就是它）。
     *   ⚠ 删的是**链里这一步**，不是「关空调」这个功能本身：
     *     · 手动按钮 `ac_off`、小爱卡片 `caracoff006` 照旧，随时能单独关空调；
     *     · 老用户已落盘的 `LOCK_STEPS="ac_off,off,windows"` **无需迁移** ——
     *       [lockSteps] 用本数组做过滤，`ac_off` 不在数组里 ⇒ 自动失效（读时就自愈了）。
     *
     *   ★★★ 3.15.62（用户 2026-10-11：「部分车型熄火命令他执行不了，只有关空调命令才能熄火。
     *     所以恢复了关空调那个选项，名称改成熄火候选。默认不勾，所有车型都显示」）：
     *     **`ac_off` 重新加回本数组**（顺序 熄火 → 熄火候选 → 关车窗）。
     *     界面显示名为「熄火候选」，底层动作仍是关空调（CLOSEAIR / TURN_OFF_AC）。
     *     ⚠ 默认值仍是 `"off,windows"`（不含 ac_off）⇒ **默认不勾**，体感与三联动时一致。
     */
    val LOCK_STEP_ALL = listOf("off", "ac_off", "windows")

    /**
     * ★★★ 3.14.177：当前生效的锁车联动步骤（**不含** lock，lock 恒执行）。
     *
     * ── 兼容老用户（关键）──
     * 从没写过新键 [LOCK_STEPS] 时，**回落到 3.14.150 那个旧布尔开关** [LOCK_CHAIN]：
     *   · 旧开关没关过（空串 / "1"）→ 步骤全选（= 原来「联动：开」）
     *   · 旧开关显式关过（"0"）    → 空集（= 原来「只锁车」）
     * 这样老用户升级后**体感完全不变**，第一次进新界面看到的就是自己原来那一档。
     *
     * ⚠ 一旦用户在新界面勾过一次（写了 LOCK_STEPS），旧键就彻底让位 —— 不会再被读。
     * ★ 3.14.194：默认值里的 `ac_off` 一并去掉；老配置里遗留的 `ac_off` 由下面的
     *   `LOCK_STEP_ALL.filter` 自动丢弃，不需要任何迁移代码。
     */
    fun lockSteps(): List<String> {
        val pr = p()
        val raw: String = if (pr != null && pr.contains(LOCK_STEPS)) {
            pr.getString(LOCK_STEPS, "").orEmpty()
        } else {
            if (get(LOCK_CHAIN, "1") != "0") "off,windows" else ""
        }
        val picked = raw.split(',').map { it.trim() }.toHashSet()
        // ★ 按 LOCK_STEP_ALL 的固定顺序输出：勾选次序 / 脏值（多写、写错）都不会污染执行序
        return LOCK_STEP_ALL.filter { picked.contains(it) }
    }

    /**
     * ★ 3.14.150（3.14.177 起改由 [lockSteps] 推导）：锁车**联动**是否开启。
     *
     * 语义 = 「上锁时除了锁车还干别的事」：有联动步骤 → true；只锁车 → false。
     * 三条上锁通道（[com.qinl.car.pub.bluetooth.BleLinkage] / [CloudLockChain] /
     * [com.qinl.car.pub.cloud.BemfaMqtt] 的 carlock006）共用本判据，
     * 保证界面那一份设置同时决定三边的行为，不会一边联动一边单锁。
     */
    fun lockChainEnabled(): Boolean = lockSteps().isNotEmpty()

    /* ★ 3.15.17（#228）：原 lockAlarmSoundEnabled()（锁车失败持续告警铃声开关）已删除。 */

    /**
     * ★★★ 3.14.91：**唯一的协议族判据** —— 全部调用点必须共用，杜绝再次分叉。
     *
     * ── 为什么必须统一（2026-10-02 实机日志定位）──
     * `BLE_PROTO_MODE` 全项目**只读、零写入** ⇒ 它永远是空串。而 3.14.79 引入的两处判定
     * 对「空值」的处理不一致：
     *   · 控车 `executeSignedCommand`      ：`protoMode.isEmpty() && carIsDk` → 走 **DK** ✅
     *   · 认车 `verifyVehicleHandshake`    ：`.ifEmpty { "legacy" }`，无 carIsDk → 走 **legacy** ❌
     * 后果：实机日志里 03:27 起 **25 次** `握手验证：老钥匙(legacy/CRC) 模式=legacy`，
     * 而车是 DK（`authBluetoothProtocol=1`）⇒ 认车这一关永远失败，自动解锁整条链断。
     *
     * ── 判据（与官方 `BydWatchLogin.isOldKeyProtocol` 语义对齐）──
     * 车端 `authBluetoothProtocol` 非 0 ⇒ **DK 新钥匙**；本机开关只做**显式覆盖**：
     * 填 "dk" / "legacy" 时以它为准；**留空则完全按车端协议族走** ——
     * 即用户说的「登录了之后就应该能判断是走 dk 还是 legacy」。
     */
    fun wantsDk(): Boolean {
        val mode = get(BLE_PROTO_MODE).trim()
        if (mode.equals("dk", ignoreCase = true)) return true
        if (mode.equals("legacy", ignoreCase = true)) return false
        val carProto = get(BLE_AUTH_PROTO).trim()
        return carProto.isNotEmpty() && carProto != "0"
    }

    /**
     * ★★★ 3.14.129（2026-10-04 实机定案）：**是否「明确」是老钥匙车** ——
     *   只有当本函数为 true 时才允许走 legacy 握手（认车 / 控车两条路都要用）。
     *
     * ── 与 [wantsDk] 的区别（关键）──
     *   `wantsDk()` 在车端协议**未知**时返回 false（=「不是 DK」），但**「不是 DK」≠「明确是 legacy」**。
     *   旧代码用 `!wantsDk()` 当 legacy 入口 ⇒ 协议未知时对 **DK 车**误走 legacy 握手。
     *
     * ── 为什么误走 legacy 是灾难（2026-10-04 实测）──
     *   legacy 握手会调 `prepareLegacyHandshake()` = `setBluetoothVersion(1)`，把车机会话带进 legacy 态；
     *   此后车机对 **DK 认证帧(2bd8) 一律不回** —— 误握手一次后认证全失败，**重启 App 无效**，
     *   只能**重新扫码**恢复。
     *
     * ── 判据 ──
     *   显式开关 "legacy" ⇒ true；显式开关 "dk" ⇒ false；
     *   否则**车端协议明确为 "0"** ⇒ true；**其余（含未知 / DK）⇒ false**（未知宁可走 DK 干净失败，也不污染）。
     */
    fun explicitlyLegacy(): Boolean {
        val mode = get(BLE_PROTO_MODE).trim()
        if (mode.equals("legacy", ignoreCase = true)) return true
        if (mode.equals("dk", ignoreCase = true)) return false
        return get(BLE_AUTH_PROTO).trim() == "0"
    }

    // ★ 本地化：getServerHost / getServerPort / getServerKey / isServerConfigured 已删除
    //   （服务器整条链路移除，这几个 getter 没有任何调用点了）

    /**
     * ★ 扫码授权结果落盘。
     *   - dk 直接写 BLE_KA_KEY（与内置 KA 同语义），让现有 BLE 链路用真实密钥；
     *   - 其余凭证各自存一份，便于诊断与后续远控 objective 使用。
     */
    fun saveWatchAuth(
        dk: String?, encryToken: String?, signToken: String?,
        keyNo: Long?, mac: String?, vin: String?, userId: String?, watchImei: String
    ) {
        if (!dk.isNullOrBlank()) {
            put(BLE_DK_KEY, dk.trim())
            put(BLE_KA_KEY, dk.trim())   // ★ 真实 dk 覆盖手填 KA，现有 BLE 链路自动生效
            put(BLE_KD_KEY, dk.trim())
            put(BLE_DK_SRC, "scan")      // ★ 3.14.2：标记「本机扫码得来」= 唯一可信来源
        }
        encryToken?.let { put(BLE_ENCRY_TOKEN, it.trim()) }
        signToken?.let { put(BLE_SIGN_TOKEN, it.trim()) }
        keyNo?.let { put(BLE_KEY_NO, it.toString()) }
        mac?.let { put(BLE_WATCH_MAC, it.trim()) }
        vin?.let { put(BLE_WATCH_VIN, it.trim()) }
        userId?.let { put(BLE_WATCH_USER_ID, it.trim()) }
        put(BLE_WATCH_IMEI, watchImei.trim())
    }

    // ── 蓝牙钥匙云端托管（用户 2026-09-25：云端直接下发，扫码只需一次）──────────
    //   换机 / 重装 / 清数据后，本机 prefs 是空的，而「官方 App 扫码确认」这一步
    //   是比亚迪云侧的设计、绕不过去。所以扫码一次就托管到自己的服务器：
    //   上传时用**用户自己的 master** 在服务器侧加密（服务器磁盘只有密文），
    //   新设备拉回来直接用，永远不必再扫。
    /** 本机现有钥匙材料 → 上传用的字段包（空值不传，避免覆盖线上好数据）。 */
    fun watchBundle(): Map<String, String> {
        // ★★★ 3.14.2：**只有本机「扫码得来」的 dk 才允许上传托管**（来源标记 = "scan"）。
        //
        //   为什么（这是"车机永远 2bd8 60"的污染源，整条链条）：
        //     · 旧版 seedDefaults() 装机即把内置假 KA 写进加密存储；
        //     · 旧 watchBundle() 用 KA 兜底上传 ⇒ 一把**过期假 dk** 被托管到服务器；
        //     · pullIfMissing() 之后把它当"钥匙"拉回本机 ⇒ 永久顶掉真实钥匙；
        //     · 现象：日志 `选用 dk=（实机值，不落仓库）（内置）`，看着用了真钥匙，实际全是过期常量。
        //   加来源标记后：服务器下发的值（src 非 "scan"）**不可能再被回传**，
        //   即使服务器上残着历史假值，循环也就此切断。
        //
        //   实测证据（2026-09-26 真机日志）：`· 选用 dk=（32 位实机值，不落仓库）（内置）`。
        val dk = if (get(BLE_DK_SRC).trim() == "scan") get(BLE_DK_KEY).trim() else ""
        return linkedMapOf(
            "dk" to dk,
            "key_no" to get(BLE_KEY_NO).trim(),
            "vin" to get(BLE_WATCH_VIN).trim().ifEmpty { get(BYD_VIN).trim() },
            // ★ 2026-09-26：上报时**优先用本机真实绑定的车机 MAC**
            //   （BLE_TARGET_MAC 是 autoLearn 握手验证通过后才写下的那个，最可信）；
            //   BLE_WATCH_MAC 可能是扫码链路带下来的"伪地址"，只作兜底。
            //   这样服务器的钥匙包里就带上了真正的车机地址，换机也不用再"发现疑似"。
            "mac" to (get(BLE_TARGET_MAC).trim().ifEmpty { get(BLE_WATCH_MAC).trim() }),
            "watch_imei" to get(BLE_WATCH_IMEI).trim(),
            "user_id" to get(BLE_WATCH_USER_ID).trim(),
            "encry_token" to get(BLE_ENCRY_TOKEN).trim(),
            "sign_token" to get(BLE_SIGN_TOKEN).trim(),
        ).filterValues { it.isNotEmpty() }
    }

    /** 服务器下发的钥匙包 → 落盘。空值不覆盖本机已有值。返回写入字段数。 */
    fun applyWatchBundle(b: Map<String, String>): Int {
        var n = 0
        fun setOnly(key: String, v: String?) {
            val s = (v ?: "").trim()
            if (s.isEmpty()) return
            put(key, s); n++
        }
        val dk = b["dk"]?.trim().orEmpty()
        // ★★★ 3.14.2：服务器下发的 dk **不算可信来源** —— 可以写进本机（换机免扫的初衷），
        //   但**绝不打 "scan" 标记**。于是 watchBundle() 不会再把它回传服务器，
        //   "本机假值 → 服务器 → 本机"的循环污染被切断。
        //   另外：本机已有扫码所得（src=="scan"）且与下发值不同时，**保留本机值**（更可信）。
        val localSrc = get(BLE_DK_SRC).trim()
        if (dk.isEmpty()) {
            // 服务器没下发 dk：不写
        } else if (localSrc == "scan" && get(BLE_DK_KEY).trim() != dk) {
            AppLog.add("⚠ 服务器下发的 dk 与本机扫码所得不一致 → 保留本机扫码值（更可信）")
        } else {
            put(BLE_DK_KEY, dk); put(BLE_KA_KEY, dk); put(BLE_KD_KEY, dk)
            put(BLE_DK_SRC, "")   // 明确标记：非扫码来源
            n += 3
        }
        setOnly(BLE_KEY_NO, b["key_no"])
        setOnly(BLE_WATCH_VIN, b["vin"])
        setOnly(BLE_WATCH_MAC, b["mac"])
        // ★★★ 3.14.164（用户 2026-10-07：「新老用户都不自动绑定。手动选择。好多用户反馈。
        //   选错车了。」）—— 本条只在「服务端下发」这条路径上成立，见下面的 169 修正。
        //
        //   这里原来是**第二个自动绑定点**（第一个在 BleScanService.autoLearn）：
        //   2026-09-26 为了让"扫码后不用再猜车机"而加 —— 本机没绑过 MAC 时，直接把**服务端
        //   下发**的 mac 填进 BLE_TARGET_MAC（"下发即绑定"）。
        //
        //   现在**整块删除**：服务端下发值无法保证就是用户站的那台车；
        //   与 autoLearn（按广播猜）一样会绑错（用户实测反馈"选错车了"）。
        //   ⇒ 服务端下发在这里只落 [BLE_WATCH_MAC]（参考值，供「车机选择」列表预填/诊断用）。
        //
        //   ★★★ 3.14.169（用户 2026-10-07：「扫码不是能返回 Mac 地址吗？直接绑定这个 mac 地址。
        //   不让用户手动选择。用户手动选择。全是问题。」）——
        //   与上面**不是同一件事**：164 删的是「服务端下发即绑定」（来源不可信）；
        //   169 建的是「**云端权威值直绑**」；★ 3.15.13 起来源由"扫码响应"换成"登录直连"
        //   （`BydLoginKeyFetch.prepareLegacyLogin` 读 watchInfo 的 `bluetoothMacAddress`）：
        //   那个值来自用户**自己账号、自己那台车**，是云端权威值，
        //   且老钥匙（authBluetoothProtocol=0）同样返回（日志实证）。
        //   ⇒ 现在 BLE_TARGET_MAC 的写入口共三处，**要么取云端权威值、要么过握手核验**：
        //     ① BydLoginKeyFetch.prepareLegacyLogin —— 登录直连时直绑（主路径，**只在未绑时写**）；
        //     ② BleScanService.bindCar —— 界面点选，WebBridge 后台握手核验，非本车自动撤销；
        //     ③ BleScanService.autoLearn —— 握手验证通过后补空白绑定。
        //   ⚠ 只做加法/更正，**已绑定的老用户 MAC 原样保留**，不会被这段改动清掉。
        setOnly(BLE_WATCH_IMEI, b["watch_imei"])
        setOnly(BLE_WATCH_USER_ID, b["user_id"])
        setOnly(BLE_ENCRY_TOKEN, b["encry_token"])
        setOnly(BLE_SIGN_TOKEN, b["sign_token"])
        return n
    }

    /** 本机是否已有可用钥匙（dk）。用于决定要不要去服务器拉。 */
    val hasBleKey: Boolean
        get() = get(BLE_KA_KEY).trim().isNotEmpty() || get(BLE_DK_KEY).trim().isNotEmpty()
}
