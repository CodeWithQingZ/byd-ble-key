package com.qinl.car.pub

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 凭据管理器 —— 比亚迪账号 / 硅基流动 API Key 全部用 Android Keystore 加密存储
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

    // ★★★ 3.26.134（用户 2026-12-06 diag：授权账号车况 `240 → idt=2 → 247 非法用户请求`）：
    //   240 的第二条降级档 —— **identifierType=1**。
    //   历史实测（2026-09-14 perm_probe，同一个被授权账号）：0 ⇒ 240；**1 ⇒ code=0；2 ⇒ code=0**。
    //   说明 1 和 2 都是云端认的「非车主身份」，只是不同端点的接受面不一样
    //   （本机 12:12:03 控车 idt=2 成功、车况 idt=2 却 247 —— 同账号同会话，说明是端点口径差异）。
    //   ⇒ 值 "1" = 本账号车况走 idt=1；空 = 没探明。
    const val BYD_IDT1 = "byd_identifier_type1"

    // ★★★ 3.15.62：车辆能力（电动尾门）—— getLatestConfig 判定结果，**按 VIN 落盘**
    //   （每车只拉一次配置表；换车/换账号 VIN 变了才重新判）。值 = "1"(支持) / "0"(不支持)。
    const val BYD_CAP_TRUNK_VIN = "byd_cap_trunk_vin"
    const val BYD_CAP_TRUNK = "byd_cap_trunk"
    // ★★★ 3.15.84：能力判定的**判据版本号**。判据（端点/参数/口径）一变就抬版本，
    //   旧版落盘的结果自动作废、重拉一次 —— 否则老用户会被旧判定永久钉死
    //   （这正是「代码改了、用户那儿还是老样子」的经典陷阱）。
    const val BYD_CAP_TRUNK_RULE = "byd_cap_trunk_rule" 

    // ★★★ 3.21.83（用户 2026-11-09）：「低频扫描 这个是 BLE5 强制开启，和普通用户有什么关系？」
    //   **车机的广播世代**（不是用户选项）：
    //     "5" = 扫到的是 BLE5 扩展广播（`ScanRecord.isLegacy == false`）
    //           或服务 UUID 里带 `00003008-427D-…`（BYD_SERVICE_UUID_NEW）
    //     ""  = 传统广播（BLE4）/ 还没判定过
    //   由 [com.qinl.car.pub.BleScanService] 在**认出本车那一刻**落盘（扫码绑定时就会触发）。
    //   用途：BLE5 车机必须常挂一路低频扫描喂活进程，否则息屏后进程被冻、靠近解锁第一帧丢失
    //   ⇒ 这类车**强制开启**「keepalive.lowScan」，界面上不给关闭入口。
    const val BLE_CAR_GEN = "ble_car_gen"

    /** ★ 3.21.83：本车是否 BLE5（扩展广播）。未知/传统一律 false —— 普通用户完全不受影响。 */
    fun isBle5Car(): Boolean = get(BLE_CAR_GEN, "").trim() == "5"

    /**
     * ★★★ 3.25.08（用户「把 BLE5 还是 BLE3 显示到示波器右上角 MAC 前面，
     * 这样用户给我截图的时候我就能明白」）：
     *
     * 世代判定给界面的三态口径（和 [isBle5Car] 同一份落盘值，不另猜）：
     *   · `"ble5"` —— 落盘 `5`：扫到扩展广播 / 新服务 UUID `00003008-427D-…`
     *   · `"ble3"` —— 落盘 `3`：传统广播（BYD BLE3 那一代）
     *   · `""`     —— 还没认出过车（从没扫到 / 老包升级上来还没落盘）
     *
     * ⚠ 空串**不能**当 BLE3 显示：那样新装用户在没扫到车之前会被标成"BLE3"，
     *   截图给出去就是错的信息。宁可空着。
     */
    fun carGenLabel(): String = when (get(BLE_CAR_GEN, "").trim()) {
        "5" -> "ble5"
        "3" -> "ble3"
        else -> ""
    }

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
    // ★ 日志接收地址（公开版**默认留空** ⇒ 不上传，只写本机文件；由用户在设置页填）。
    //   ⚠ 公开发布版不内置任何开发者的私有地址 —— 留空时 [LogUploader] 绝不联网。
    const val LOG_HOST = "log_host"
    const val LOG_PORT = "log_port"

    // ★ 2026-09-26：设备指纹（JSON 字符串，见 [DeviceFingerprint]）。
    //   比亚迪按「设备」识别账号，指纹必须跨重启稳定 —— 服务器 /dev/shm 一清空就丢，
    //   而服务端参考实现会回退到 imei_md5 全 0 的假值，导致登录被拒（code=2）。
    //   本机首建后写这里（加密存储），由 syncUp 随凭据一起上传 → 服务器写回 /dev/shm。
    const val DEVICE_FP = "device_fp"

    // ★★★ 2026-10-29（用户：「Ai api？？？」—— 他翻配置存档说明时看到这三个字，问哪儿来的 AI）：
    //   ⚠ 下面三个常量是**死代码**。App 里**没有任何 AI 功能** ——
    //     全工程 grep 零读取者（只有本文件的声明），
    //     界面上也没有任何输入框，所以它们永远是空值。
    //   留着不删只是因为「删常量」属于额外改动，没经用户批准不动；
    //   但**不许**再往任何备份/白名单里引用它们（2026-10-29 已经误引过一次，已删）。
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
    // ★★★ 3.16.31：keyNo 的**归属指纹**（写入时那把 dk 的前 8 位）。
    //   keyNo 是「这台车上这把钥匙的槽位号」，换车/换钥匙后旧值必须作废 ——
    //   否则会拿着 A 车的槽位号去问 B 车，车机回 keyState=0x00（PLATE_0013 实证）。
    const val BLE_KEY_NO_FP = "ble_key_no_fp"
    const val BLE_WATCH_MAC = "ble_watch_mac"           // 服务器登记 MAC（伪地址，仅供参考）
    const val BLE_WATCH_VIN = "ble_watch_vin"           // 车辆 VIN（远控 objective）
    const val BLE_WATCH_USER_ID = "ble_watch_user_id"   // 扫码登录后账号 identifier（18 位）
    const val BLE_WATCH_PWD = "ble_watch_pwd"           // 云端 blueToothPassword（控制帧 kaKey，14 字节 hex）
    const val BLE_WATCH_PHONE = "ble_watch_phone"       // 云端 shared_bt_phone（老钥匙 uid11 首选；uid11 取 phone 的分支）
    const val BLE_WATCH_PHONE_CANDS = "ble_watch_phone_cands" // ★ 3.14.162：云端响应里正则抓到的全部 11 位号码（逗号分隔），uid11 兜底来源
    /* ★★★ 3.24.75（用户 2026-11-21 追问「授权账户没有拉到主账户的手机号码…为什么没做」）：
       `"1"` = **车机已经明确拒绝过当前手机号**（isUserInfoAuthPass=40），需要用户手填车主号。
       只靠「扫码 ok 且 phone 为空」那一条永远弹不出来 —— 授权账户扫码拿到的是它自己的号，
       11 位、看着合法、车机就是不认。所以真正的触发点是**车机拒号**，不是"没号"。
       置位：BleDirectSession code=40 且候选只剩一个；清除：手填保存成功 / 认证通过。
       ★ 3.26.198：code=41（凭据不被认可）**不置此标记** —— 41 的出路是重新扫码授权
       （对标认车线 3.16.13），手填号换不出来，补弹手填表单对它不对路。 */
    const val BLE_OWNER_PHONE_NEED = "ble_owner_phone_need"
    // ★★★ 3.14.0：扫码授权后用**真实 dk** 组装的 spVehiclieBtDKs
    //   = ct.b({"btDKeyInfoList":[{"dk","keyNumber","vin"}],"userId":...})  ← 按协议报文格式组装
    //   它是 createAuthenticationFrame 的**唯一有效入参**；以前写死内置那份是过期的（第 300 字符起 127 字符不同）。
    const val BLE_SP_VEHICLE_BT_DKS = "ble_sp_vehicle_bt_dks"
    // ★★★ 3.14.2：dk 的**来源标记** —— 根治"假钥匙循环污染"的关键。
    //   "scan" = 本机扫码授权直接拿到的（唯一可信来源）；空/其它 = 服务器下发或来源不明。
    //   规则：**只有 "scan" 来源的 dk 才允许上传到服务器托管**。
    //   这样即使服务器上残着历史假值，也不可能再被本机"回传确认"，污染循环被切断。
    const val BLE_DK_SRC = "ble_dk_src"

    // ★ 3.14.79：蓝牙协议选择。空/"legacy" = 老钥匙（账号+密码，零扫码）；"dk" = 旧的手表 DK 路径。
    const val BLE_PROTO_MODE = "ble_proto_mode"

    // ★★★ 3.26.134（用户 2026-12-06：「我是DK钥匙 但是你现在做出来是我账户登录之后是老钥匙 这不对」）：
    //   **这台车本身是哪一类钥匙车**（与「本机有没有 dk 材料」是两件事）。
    //   "dk"     = 这台车按 DK（新钥匙）协议走（scanned dk 落过盘，或云端 authBluetoothProtocol+State 都是 1）；
    //   "legacy" = 明确的老钥匙车（云端 proto=0 / 只有 pwd14）；
    //   空       = 还没学到。
    //   铁律：**只升不降**（legacy→dk 允许，dk→legacy 一律忽略）——
    //   一次账户登录把 DK 车写成 legacy，用户就再也回不到 DK（车机被带进 legacy 态），
    //   这就是 3.26.133 事故的根因。车本身不会变，所以这个记忆可以永久保留。
    const val BLE_CAR_FAMILY = "ble_car_family"

    // ★★★ 3.21.06（用户 2026-11-04「未认证都是停扫/定时过后启动第一次」）：
    //   上次**认证成功**的那个 uid 候选序号（`LegacyBleFrames.uidCandidates()` 的下标）。
    //   以前这个序号只在内存里、且认证成功就被归零 ⇒ 进程每次重建（停扫恢复 / 系统回收 /
    //   定时重启）都从"候选 0"重新开打。候选 0 只是**云端下发顺序的第一条**，对授权账号、
    //   或云端还没同步回 shared_bt_phone 的冷启动瞬间，它并不是车机认的那个号 ⇒ 40。
    //   日志实证（2026-11-01~04 全量）：冷启动后首次认证 40 率 14~15%，常规只有 8~9%。
    //   落盘后冷启动直接命中上次成功的号，不再先撞一轮 40（每轮 = 断连重连 1.5~3s +
    //   吃车机「未认证连接 24s 清理墙」的配额）。
    const val BLE_UID_GOOD_IDX = "ble_uid_good_idx"

    // ★★★ 3.14.87：官方手机端「登录后下发」的 DK 材料（主域 getWatchBlueInfo/register/state/syn 返回）。
    //   全部是**新增键**，绝不覆盖 dk 相关旧键（守 3.14.78 铁律）。
    const val BLE_DK_KA_KEY = "ble_dk_ka_key"           // kaKey（DK 认证 KA 密钥）
    const val BLE_DK_CERT = "ble_dk_cert"               // certificate / cert
    const val BLE_AUTH_PROTO = "ble_auth_proto"         // authBluetoothProtocol（0=老钥匙，非0=DK）
    const val BLE_AUTH_PROTO_STATE = "ble_auth_proto_state" // authBluetoothProtocolState（1=车端已切到新钥匙协议；null/0=老钥匙）
    const val RSSI_ENTER = "rssi_enter"
    const val RSSI_EXIT = "rssi_exit"
    // ★ 3.15.103：`DEBOUNCE_COUNT`（老 key）与 `DEBOUNCE_COUNT_V2` 两个常量已删除 ——
    //   用户指令「去掉解锁和锁车防抖和轮数」，去抖次数不再参与判定（判定 = 单帧命中即触发，
    //   防误触发交给 ProximityRssiFilter 的净化 + 曲率 + 单步跳变拦截）。
    //   老用户 prefs 里残留的这两个键**不再被任何代码读取**，无需清理。

    /**
     * 媒体抑制三选按钮里的「解锁」（1=选中）。**沿用 2026-10-04 的旧 key** —— 3.21.78 把
     * 「蓝牙音频抑制」单一开关改成 通话/解锁/上锁 三颗选择按钮，存量开着抑制的用户
     * 升级后自动落在「解锁」这颗上，行为零变化。
     */
    const val CAR_BT_SUPPRESS = "car_bt_suppress"
    /**
     * ★★★ 3.21.78（用户 2026-11-09）：媒体抑制三选按钮里的「上锁」，**默认 0 = 不选**。
     * 选中 = 连着车机音频时**拦自动锁车**（与「解锁」那颗对称，见 [MediaBtProbe.suppressLock]）。
     */
    const val CAR_BT_SUP_LOCK = "car_bt_sup_lock"
    /**
     * ★★★ 3.23.10（用户 2026-11-13）：「重新在解锁和上锁中加入磁力选择 如果开启 就显示自定义磁力阈值输入框
     *   默认关闭 只允许蓝牙 不允许云端指令」。
     *
     *   「解锁」方向上的**磁力**子选项（1=开，默认 0）。开启后额外多一条判据：
     *   磁力判定"在车内" ⇒ 不自动解锁。阈值见 [CAR_BT_SUP_MAG_UNLOCK_UT]。
     *
     *   ⚠ 作用域硬约束：**只拦自动链路，不拦云端/手动指令** —— 磁力是本地传感器读数，
     *     用来判断"该不该自动动手"，不能反过来妨碍用户明确下发的控车命令。
     */
    const val CAR_BT_SUP_MAG_UNLOCK = "car_bt_sup_mag_unlock"
    /** 「上锁」方向上的磁力子选项（1=开，默认 0）。语义同上，作用在自动锁车。 */
    const val CAR_BT_SUP_MAG_LOCK = "car_bt_sup_mag_lock"
    /** 磁力解锁阈值（μT，默认 30）：与"车外基线"的偏差 ≥ 本值 ⇒ 判在车内。 */
    const val CAR_BT_SUP_MAG_UNLOCK_UT = "car_bt_sup_mag_unlock_ut"
    /** 磁力上锁阈值（μT，默认 30）。 */
    const val CAR_BT_SUP_MAG_LOCK_UT = "car_bt_sup_mag_lock_ut"

    /* ★★★ 3.23.14（用户 2026-11-13）：真正的「磁力解锁 / 磁力上锁」—— 磁力翻转**触发**控车，
       与上面四个 CAR_BT_SUP_MAG_*（抑制语义）完全独立。默认关。 */
    const val CAR_BT_MAG_TRIG_UNLOCK = "car_bt_mag_trig_unlock"
    const val CAR_BT_MAG_TRIG_LOCK = "car_bt_mag_trig_lock"
    /* ★★★ 3.23.23（用户 2026-11-13）：「用户如果选择磁力解锁和上锁，它下面就会出现一个
       自定义输入框，解锁和上锁通用一个数值。如果磁力值瞬间超过了预设值，
       就说明用户想要解锁和上锁」⇒ 一个阈值管两个方向，默认 1000 μT。 */
    const val CAR_BT_MAG_TRIG_UT = "car_bt_mag_trig_ut"
    /**
     * ★★★ 3.23.92（用户 2026-11-16「磁力的所有自定义的值应该做成跳变值才对」）：
     *   阈值口径从「绝对 μT 电平」改成「200ms 内的跳变幅度」。
     *
     *   为什么换 key 而不是原地改默认值：老盘上存的是**电平语义**的 1000，
     *   在新口径下"200ms 里变化 1000 μT"几乎只有用力磕碰才够 —— 直接沿用等于
     *   把老用户的手势功能废掉。换一个新 key，读不到就走默认 200，老值自然失效。
     *   默认 200 的推导见 `InCarProbe.JP_WIN_MS` 那段注释。
     */
    const val CAR_BT_MAG_TRIG_UT_DELTA = "car_bt_mag_trig_ut_delta"
    /**
     * ★★★ 3.24.72（用户 2026-11-21，群友「小白」现场）：
     *   **磁力手势的蓝牙信号门槛**（dBm）。默认 -75，范围 -100 ~ -40。
     *
     * ## 现场
     *   车外较远距离（操作日志 RSSI -91 / -95），手机裤兜/挂扣上带磁铁，
     *   走路时磁铁靠近手机 ⇒ 磁力跳变 ⇒ 磁力手势成立 ⇒ **误解锁**。
     *   链路在几十米外仍 LIVE（车机发射功率够），所以「蓝牙连着」完全不能
     *   证明人贴着车。
     *
     * ## 语义
     *   磁力跳变成立之后，**再看一眼当前 RSSI**：
     *     · RSSI 有效且 **弱于**本门槛 ⇒ 判「人不在车边」→ 不做手势动作，打日志；
     *     · RSSI 有效且强于门槛 ⇒ 照旧执行；
     *     · RSSI **无读数**（刚连上 / 融合窗空）⇒ **放行**（没数据时不能凭空否决用户动作）。
     *   只作用于磁力手势，不影响走近判定 / 自动锁车 / 云端下发。
     */
    const val CAR_BT_MAG_TRIG_RSSI = "car_bt_mag_trig_rssi"
    /**
     * ★★★ 3.21.75（用户 2026-11-09）：「通话音频（HFP）也算连着」，**默认 0 = 不算**。
     *
     *   作用域 = **两处同时生效**（用户原话：「既然都放在一起了，这个通话肯定这两个都同时生效的呀」）：
     *     ① 「临时下车」的停采进入判据（tempParkLinked）
     *     ② 「蓝牙音频抑制」的解锁判据（inCar）
     *
     *   为什么需要它：部分手机/车机只建立通话音频、媒体音频压根不连
     *   （diag-20261107-194733：A2DP 连接=[空]，车机屏幕显示"已连接"），
     *   只认 A2DP 时这两个功能都永远认不出车。
     *
     *   ⚠ 默认关的原因（3.21.54 的现场教训 diag-20261107-122233）：车机熄火后
     *     A2DP 瞬间断、HFP 却常挂很久。打开这条 ⇒ 熄火后只要 HFP 还挂着就**不会自动解锁**。
     *     这是用户明确要的行为，代价写在设置页文案里。
     *
     *   ★ 3.21.70 曾引入同名键，但当时只作用于停采；当天回退 3.21.64 时一并删除。本次恢复并扩大作用域。
     */
    const val CAR_BT_HFP = "car_bt_hfp"
    // ★★★ 2026-10-04（「做成可调的。但是直接不显示界面…连点5次就出现微调界面」）：
    //   闭环校验的三个微调项，藏在设置页的隐藏微调面板里，普通用户看不到。
    const val CAR_BT_RETRY_MAX = "car_bt_retry_max"      // 重试上限（默认 5 次）
    const val CAR_BT_RETRY_MS = "car_bt_retry_ms"        // 重试间隔（默认 3000 ms）
    const val CAR_BT_CHANNEL = "car_bt_channel"          // 重试通道：ble（默认）/ cloud
    // ★ 2026-09-26 媒体抑制独立阈值（dBm，默认 -75）：媒体蓝牙（A2DP）连接距离比钥匙 BLE 远，
    //   人已走远媒体仍连着 → 只认"媒体已连接"会把离开锁车永久吞掉。
    //   规则：媒体已连接 **且** 钥匙 RSSI ≥ 本阈值（确实还在车边）才抑制；
    //   钥匙信号弱于阈值 = 人真的走了，照常锁车。与钥匙的进/离阈值分开调互不影响。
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
    //     3.15.17 引入的「车辆能耗」抄的是 `/vehicleInfo/vehicle/getEnergyConsumption`（海外域同源协议）。
    //     2026-10-10 实测该端点**直接回 HTTP 404**（pub-logs 里所有机型、所有账号一致）——
    //     即这个路径在比亚迪车云域里根本不存在，`/vehicleInfo/vehicle/` 路径族下也**没有**能耗路径。
    //   ⇒ 继续发只会每次刷新都刷一行 404 报错（用户看到的就是那句红色 toast）。
    //
    //   策略（与「不猜端点」一致）：**探到一次就记住，此后一个请求都不再发**；
    //   前端见 `unsupported:true` 就把整块「车辆能耗」隐藏，不留报错、不占位置。
    //   不写死成"永久不支持" —— 万一以后比亚迪把这个端点开出来，用户清一次数据即可恢复探测。
    const val ENERGY_UNSUPPORTED = "energy_unsupported"

    // ★★★ 3.14.150（用户 2026-10-06：「把锁车4联动做个开关 用户可以自由选择。
    //   如果打开 那么锁车指令，蓝牙和云端都是四联动。如果是关闭的 锁车就是单锁车。」）
    //
    //   锁车**联动**总开关，同时作用于两条锁车通道：
    //     · 蓝牙 —— [com.qinl.car.pub.bluetooth.BleLinkage.runLockChain]
    //     · 云端 —— [CloudLockChain.run]
    //   开（默认）：熄火 → 关车窗 → 锁车   ★ 3.14.194 起去掉了「关空调」（三联动）
    //   关：只发一条锁车指令，不熄火 / 不关窗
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
    //   "off" = 熄火（发熄火帧） · "ac_off" = 熄火候选（发关空调熄火，与 off **互斥**） · "windows" = 关车窗
    //   · **"lock"（锁车）恒执行、不入库** —— 它是必选项，不存在"不锁车"这种配置；
    //   · **空串 = 只锁车**（等价于旧开关的"关"）。
    //
    //   ★ 两条控制通道**共用这一份配置**：
    //     · 蓝牙 —— [com.qinl.car.pub.bluetooth.BleLinkage.lockChain]
    //     · 云端 —— [CloudLockChain.chain]
    const val LOCK_STEPS = "lock_steps"

    // ★★★ 3.20.39（用户 2026-10-27）：「把锁车和熄火的顺序做成可调的，让用户可以选择先做哪个。
    //   但最后一步一定是关车窗。这个顺序用户改完之后，云端和蓝牙都要做出相对应的变化。」
    //
    //   值：`"lock"`（默认）= 锁车 → 熄火 → 关车窗；`"off"` = 熄火 → 锁车 → 关车窗。
    //   · **关车窗永远是最后一步** —— 云端关车窗有前置校验（车必须已熄火，否则固定回 code=283），
    //     而且它是"收尾"动作，排在中间会让后续步骤重新把车唤醒。
    //   · 两个值之外的一律回落 `"lock"`（默认 = 3.16.87 起的老行为，老用户升级体感不变）。
    //   · 两条通道共用：蓝牙 [com.qinl.car.pub.bluetooth.BleLinkage.lockChain] /
    //     云端 [CloudLockChain.chain]
    //     全部经 [lockChainOrder] 取顺序，不存在"界面改了、某条通道还按老顺序跑"。
    const val LOCK_ORDER = "lock_order"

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
    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized && initError == null) return   // 幂等
        val firstErr: Throwable = try {
            prefs = create(context)
            initError = null
            return
        } catch (t: Throwable) {
            t
        }
        AppLog.add("⚠ 加密存储初始化失败，尝试重建：" + (firstErr.message ?: firstErr.javaClass.simpleName))
        /* ★★★ 3.21.62（用户 2026-11-07「为什么重启会掉授权？」）：
           以前这里只打一行 `t.message`（就是 "BadPaddingException" 五个字），
           **分不清是密钥被换掉、还是 xml 被外部还原过** —— 现场没有栈，等于没证据。
           现在把完整栈也落进日志（截 1200 字符，避免把日志冲爆）。
           BadPaddingException 在此处的唯一含义：xml 里的 keyset 密文，不是当前
           Keystore 里那把 master key 加密的（`MasterKey.build()` 在 alias 不存在时
           会**静默新建一把**，所以"key 丢了"的表现就是 BadPadding，而不是"key 不存在"）。 */
        AppLog.add("⚠ 失败栈：" + Log.getStackTraceString(firstErr).take(1200))
        /* ★★★ 3.21.62：**先原样重试一次再判死罪**。
           Keystore 在设备刚开机/刚解锁的瞬间会偶发 "KeyStoreException: 未知错误"，
           一次抖动就删库的代价是「账号 + 密码 + 控制密码 + VIN + dk/ka + 车机 MAC + 全部开关」
           一次性归零 —— 这个代价必须用一次重试来换。 */
        try {
            prefs = create(context)
            initError = null
            AppLog.add(
                "加密存储二次打开成功（首次失败：" +
                    (firstErr.message ?: firstErr.javaClass.simpleName) +
                    "）→ 未删库，数据完好"
            )
            return
        } catch (_: Throwable) {
        }
        /* ★★★ 3.21.62：**删库之前必须先留证**。
           原代码直接 `deleteSharedPreferences(PREFS_NAME)` —— 一次解密失败就把整库物理删除，
           我们连现场都拿不到（diag-20261107-215715 就是这么丢掉授权的）。
           现在把损坏的 xml 复制到 filesDir/secure_broken/（只留最近 3 份），
           并把损坏次数/时间写进**普通** prefs（不受加密库牵连），供下次核对与界面提示。 */
        val kept = stashBrokenStore(context)
        try {
            context.deleteSharedPreferences(PREFS_NAME)
            prefs = create(context)
            initError = null
            AppLog.add(
                "加密存储已重建成功（原文件损坏，已清除）" +
                    (if (kept != null) "；原库已留证 → $kept" else "；原库为空或读不到，无可留证")
            )
            markBroken(context, firstErr, kept)
        } catch (t2: Throwable) {
            initError = t2.message ?: t2.javaClass.simpleName
            AppLog.add("✗ 加密存储不可用：填写的资料无法保存（绝不落明文）。原因：" + initError)
            markBroken(context, t2, kept)
        }
    }

    /** 损坏库的留证目录（App 私有目录，随卸载一起消失；不进任何备份）。 */
    private const val BROKEN_DIR = "secure_broken"
    /** 最多留几份 —— 只为核对，不做无限堆积。 */
    private const val BROKEN_KEEP = 3

    /**
     * ★★★ 3.21.62：把损坏的加密库文件复制一份出来。返回描述串（进日志），失败返回 null。
     *
     * 复制的是**密文原文**（xml 里全是 keyset 与密文值），不涉及任何明文泄露 ——
     * 它的用途只有一个：下次出问题时能直接看出「文件多大、什么时候被改过、是不是半截」。
     */
    private fun stashBrokenStore(ctx: Context): String? = try {
        val src = File(ctx.applicationInfo.dataDir, "shared_prefs/$PREFS_NAME.xml")
        if (!src.exists() || src.length() <= 0L) {
            null
        } else {
            val dir = File(ctx.filesDir, BROKEN_DIR)
            if (!dir.exists()) dir.mkdirs()
            val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dst = File(dir, "$PREFS_NAME-$ts.xml")
            src.copyTo(dst, overwrite = true)
            // 只留最近 BROKEN_KEEP 份（按修改时间倒序，多出来的删掉）
            dir.listFiles()?.sortedByDescending { it.lastModified() }
                ?.drop(BROKEN_KEEP)?.forEach { it.delete() }
            "$BROKEN_DIR/${dst.name}（${src.length()} 字节，" +
                "原文件改于 " +
                SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(src.lastModified())) + "）"
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * ★★★ 3.21.62：把「加密库损坏重建」这件事记到**普通** prefs（`qinl_runtime`）里。
     *
     * 为什么不记在自己库里：出事的正是这个库 —— 记进去等于没记（重建后是空库）。
     * 记到普通 prefs 后，界面/诊断可以读出 `secure_broken_count` 与 `secure_broken_at`，
     * 至少能回答用户那句「我怎么又要重新登录了」。
     */
    private fun markBroken(ctx: Context, err: Throwable?, kept: String?) {
        try {
            val sp = ctx.getSharedPreferences("qinl_runtime", Context.MODE_PRIVATE)
            sp.edit()
                .putLong("secure_broken_at", System.currentTimeMillis())
                .putInt("secure_broken_count", sp.getInt("secure_broken_count", 0) + 1)
                .putString("secure_broken_err", err?.javaClass?.simpleName ?: "")
                .putString("secure_broken_kept", kept ?: "")
                .apply()
        } catch (_: Throwable) {
        }
    }

    /** 取可用的 prefs；不可用返回 null → 调用方安全降级，绝不落明文、绝不崩 */
    private fun p(): SharedPreferences? = if (::prefs.isInitialized) prefs else null

    fun put(key: String, value: String) { p()?.edit()?.putString(key, value)?.apply() }
    fun get(key: String, default: String = ""): String = p()?.getString(key, default) ?: default
    /** 真正删除一个键（与 put(key,"") 不同：后者会留一个空字符串值，会让「存在性」判据误判）。 */
    fun remove(key: String) { p()?.edit()?.remove(key)?.apply() }
    fun putInt(key: String, value: Int) { p()?.edit()?.putInt(key, value)?.apply() }
    fun getInt(key: String, default: Int = 0): Int = p()?.getInt(key, default) ?: default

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
     *     · 手动按钮 `ac_off`、小爱卡片 `caracoff006` 照旧，随时能单独关空调。
     *
     *   ★★★ 3.15.114（用户 2026-10-14 拍板）：
     *     ① **「熄火候选」选项整体移除**（3.15.62 曾以 ac_off 名义加回）——
     *        熄火指令已统一为关空调指令（WatchCloud.CMD_TYPE：off → CLOSEAIR），
     *        「熄火」与「熄火候选」不再是两种手段，候选没有存在意义；
     *     ② **熄火默认不勾选** —— 老用户没写过 LOCK_STEPS 时的回落默认值由
     *        "off,windows" 改为 "windows"（只关车窗）；
     *     ③ 老配置里遗留的 `ac_off` 由 [lockSteps] 的 `LOCK_STEP_ALL.filter`
     *        自动丢弃（读时就自愈），不需要任何迁移代码。
     *
     *   ★★★ 3.16.15（用户 2026-10-16：「把熄火和熄火候选也加进去，但熄火和熄火候选只能选一个，
     *     保持这几个按钮在同一排」）：
     *     **「熄火候选」(ac_off) 加回可选步骤**，顺序 熄火 → 熄火候选 → 关车窗
     *     （关车窗有"车必须先熄火"的前置校验，必须排在两种熄火之后）。
     *     · 「熄火」      = 发车机**熄火帧**（蓝牙 STALL_VEHICLE / 云端 CLOSEAIR）；
     *     · 「熄火候选」  = 发**关空调**指令来熄火（蓝牙 TURN_OFF_AC / 云端 CLOSEAIR）——
     *       部分车型只认关空调，这时勾它而不是「熄火」。
     *     · **两者互斥**：清洗见 [lockSteps]。
     */
    val LOCK_STEP_ALL = listOf("off", "ac_off", "windows")

    /**
     * ★★★ 3.14.177：当前生效的锁车联动步骤（**不含** lock，lock 恒执行）。
     *
     * ── 兼容老用户（关键）──
     * 从没写过新键 [LOCK_STEPS] 时，**回落到 3.14.150 那个旧布尔开关** [LOCK_CHAIN]：
     *   · 旧开关没关过（空串 / "1"）→ 只关车窗（3.15.114 起熄火默认不勾选）
     *   · 旧开关显式关过（"0"）    → 空集（= 原来「只锁车」）
     * 这样老用户升级后**体感完全不变**，第一次进新界面看到的就是自己原来那一档。
     *
     * ⚠ 一旦用户在新界面勾过一次（写了 LOCK_STEPS），旧键就彻底让位 —— 不会再被读。
     */
    fun lockSteps(): List<String> {
        val pr = p()
        val raw: String = if (pr != null && pr.contains(LOCK_STEPS)) {
            pr.getString(LOCK_STEPS, "").orEmpty()
        } else {
            if (get(LOCK_CHAIN, "1") != "0") "windows" else ""
        }
        val picked = raw.split(',').map { it.trim() }.toHashSet()
        // ★★★ 3.16.15：**「熄火」与「熄火候选」互斥** —— 老配置 / 脏数据两个都写时只留「熄火」，
        //   避免一次锁车既发熄火帧又发关空调（重复动作，还多占一次蓝牙握手）。
        if (picked.contains("off") && picked.contains("ac_off")) picked.remove("ac_off")
        // ★ 按 LOCK_STEP_ALL 的固定顺序输出：勾选次序 / 脏值（多写、写错）都不会污染执行序。
        return LOCK_STEP_ALL.filter { picked.contains(it) }
    }

    /**
     * ★★★ 3.20.39（用户 2026-10-27）：锁车联动里「锁车」与「熄火」谁先。
     *
     *   返回 `"lock"`（默认，锁车在前）或 `"off"`（熄火在前）。
     *   脏值 / 空值一律回落 `"lock"` —— 那是 3.16.87 定案的既有行为，
     *   老用户升级后不看这个设置也不会变。
     */
    fun lockOrder(): String {
        val v = get(LOCK_ORDER, "lock").trim().lowercase()
        return if (v == "off") "off" else "lock"
    }

    fun putLockOrder(v: String) {
        put(LOCK_ORDER, if (v.trim().lowercase() == "off") "off" else "lock")
    }

    /**
     * ★★★ 3.20.39：**含必选 lock 的完整执行序列**（三条锁车通道唯一取顺序的入口）。
     *
     *   两种顺序，**关车窗永远在最后**：
     *     · `lock`（默认）：锁车 → 熄火 → 关车窗
     *     · `off`         ：熄火 → 锁车 → 关车窗
     *
     *   「熄火」与「熄火候选」互斥（见 [lockSteps]），所以中间最多只有一步。
     *   都没勾 ⇒ 只有 `["lock"]`。
     *
     *   ⚠ 为什么关车窗必须最后：云端关车窗前置校验要求整车已熄火，排在熄火之前会固定回
     *     code=283；而且关窗是"收拾完"的收尾动作，夹在中间等于把刚睡下的车又叫起来。
     */
    fun lockChainOrder(): List<String> {
        val picked = lockSteps()                       // 已按 off → ac_off → windows 固定序清洗
        val offPart = picked.filter { it == "off" || it == "ac_off" }
        val winPart = picked.filter { it == "windows" }
        return if (lockOrder() == "off") {
            offPart + "lock" + winPart
        } else {
            listOf("lock") + offPart + winPart
        }
    }

    /**
     * ★ 3.14.150（3.14.177 起改由 [lockSteps] 推导）：锁车**联动**是否开启。
     *
     * 语义 = 「锁车时除了锁车还干别的事」：有联动步骤 → true；只锁车 → false。
     * 两条锁车通道（[com.qinl.car.pub.bluetooth.BleLinkage] / [CloudLockChain]）共用本判据，
     * 保证界面那一份设置同时决定两边的行为，不会一边联动一边单锁。
     */
    fun lockChainEnabled(): Boolean = lockSteps().isNotEmpty()

    /* ★ 3.15.17（#228）：原 lockAlarmSoundEnabled()（锁车失败持续告警铃声开关）已删除。 */

    /**
     * ★★★ 3.16.x（2026-10-15 定案）：**是否是「新钥匙（DK）认证模式」** ——
     *   认车 / 控车 / 门控三处握手的路由判据，与手表端参考实现逐字对齐
     *   （同款逻辑在参考实现的两处入口各有一份，行为一致）：
     *
     *     ① authBluetoothProtocol     == 1   （车端「支持」新协议）
     *     ② authBluetoothProtocolState == 1   （车端「已切到」新协议；null/0 = 还没切/老钥匙）
     *     ③ dk 非空                           （本机有真实 dk，发得出认证帧）
     *
     *   三条件**全中**才走新钥匙（2ad6/2bd8 + dk 认证帧）；**任一不中一律老钥匙**
     *   （版本帧→KA→UserId→Pwd）。三个字段全部来自云端同一次扫码/登录下发
     *   （WatchBlueToThKeyStatInfo 同源 22 字段），不猜、不降级。
     *
     * ── 2026-10-15 实机定性（用户亲口 + 日志铁证）──
     *   PLATE_0001（DK 车）：proto=1 + state=1 + dk ⇒ 新钥匙 ✅（10-14 23:16 DK+软件手表算法
     *     2bd8 payload=[1,255] 认证通过，实证）
     *   PLATE_0010（老钥匙车）：proto=1 + state 云端未下发 + dk ⇒ 老钥匙 ✅
     *
     * ── 作废的中间方向（勿回退）──
     *   3.16.x 曾试过「按物料分流」（有蓝牙密码+手机号就走老钥匙，出自手机端参考实现
     *   BydBle.watchKeyMaterialReady）。该判据把手表端场景套到我们链路上，把 DK 车
     *   （PLATE_0001 有 28 字符蓝牙密码）误推去老钥匙 ⇒ 12:04 老钥匙 code=40 拒。
     *   用户定性 + 两台日志反证：手表端三条件才是本链路的正确路由。
     */
    fun isNewBtKeyAuthMode(): Boolean {
        val proto = get(BLE_AUTH_PROTO).trim()
        val state = get(BLE_AUTH_PROTO_STATE).trim()
        val dk = get(BLE_KA_KEY).trim()
        return proto == "1" && state == "1" && dk.isNotEmpty()
    }

    /**
     * ★★★ 3.23.63（用户 2026-11-15：「覆盖安装的用户已经反映识别到错误的问题」）
     *   **钥匙类型三态**，给界面文案 / 磁力手势 / 老钥匙分支用。
     *
     *   为什么不能直接用 [explicitlyLegacy]：它的兜底是 `!isNewBtKeyAuthMode()`，
     *   于是「压根没授权过的新装机用户」也会被判成老钥匙 —— 那恰恰是这次用户报的错。
     *
     *   · "dk"      ：显式 mode=dk，或三条件全中（proto=1 && state=1 && dk 非空）
     *   · "legacy"  ：显式 mode=legacy，或三条件不全中但**确实授权过**（proto/state/dk 任一有值）
     *   · "unknown" ：三样全空 —— 没扫过码 / 没登录过，此时没有资格谈新老钥匙
     *
     *   值都在 SharedPreferences 里，**覆盖安装不丢**，所以升级用户能立刻拿到正确类型。
     */
    fun keyFamily(): String {
        // ★★★ 3.26.134：**车本身是 DK ⇒ 永远显示 DK**，哪怕本机 dk 材料丢了。
        //   旧实现从「三条件全中」倒推类型 ⇒ 缺 dk 就报「老钥匙」，用户在 DK 车上
        //   看到「老钥匙」直接就是事故（用户 2026-12-06 报的就是这个）。
        if (carFamily() == "dk") return "dk"
        val mode = get(BLE_PROTO_MODE).trim()
        if (mode.equals("dk", ignoreCase = true)) return "dk"
        if (mode.equals("legacy", ignoreCase = true)) return "legacy"
        if (isNewBtKeyAuthMode()) return "dk"
        val proto = get(BLE_AUTH_PROTO).trim()
        val state = get(BLE_AUTH_PROTO_STATE).trim()
        val dk = get(BLE_KA_KEY).trim()
        return if (proto.isNotEmpty() || state.isNotEmpty() || dk.isNotEmpty()) "legacy" else "unknown"
    }

    /** 车本身的钥匙类别（"dk" / "legacy" / ""）。见 [BLE_CAR_FAMILY]。 */
    fun carFamily(): String = get(BLE_CAR_FAMILY, "").trim().lowercase()

    /**
     * 学到「这台车是哪一类钥匙车」。**只升不降**：
     * 空→dk / 空→legacy / legacy→dk 允许；dk→legacy、dk→空 一律忽略。
     */
    fun learnCarFamily(fam: String) {
        val v = fam.trim().lowercase()
        if (v != "dk" && v != "legacy") return
        val cur = carFamily()
        if (cur == v) return
        if (cur == "dk") return          // 已经是 DK 车，任何回调都不许把它降级
        put(BLE_CAR_FAMILY, v)
    }

    /**
     * ★★★ 3.14.129（2026-10-04 实机定案）→ 3.16.x（2026-10-15 重定为三条件）：
     *   **是否走老钥匙（legacy）握手** —— 认车 / 控车两条路都用它
     *   （LegacyBleFrames.isLegacyReady 门控也走它，三处永远同源）。
     *
     * ── 判据 ──
     *   显式开关 "legacy" ⇒ true；显式开关 "dk" ⇒ false；
     *   否则 `!isNewBtKeyAuthMode()` —— 手表端三条件全中走 DK，其余（含 state≠1 /
     *   state 未下发的车）一律老钥匙。
     *
     * ── 为什么协议未知时也不能乱走 legacy（3.14.129 教训）──
     *   legacy 握手会调 prepareLegacyHandshake() = setBluetoothVersion(1)，把车机会话带进
     *   legacy 态；此后车机对 DK 认证帧(2bd8) 一律不回 —— 误握手一次后认证全失败，
     *   **重启 App 无效**，只能重新扫码。所以默认分支只跟三条件走，不自己加戏。
     */
    fun explicitlyLegacy(): Boolean {
        val mode = get(BLE_PROTO_MODE).trim()
        if (mode.equals("legacy", ignoreCase = true)) return true
        if (mode.equals("dk", ignoreCase = true)) return false
        return !isNewBtKeyAuthMode()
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
        // ★★★ 3.16.31（PLATE_0013 keyState=0x00 根因）：
        //   旧代码 `keyNo?.let { put(...) }` —— 云端**不给** keyNo 时不动旧值，
        //   历史残留（如登录直取写的 2）就永远压着，而重建 spVehiclieBtDKs 用的是
        //   `keyNo ?: 0` ⇒ AppRnd 发 2、spDks 记 0，两处打架，车机直接 keyState=0。
        //   现在：云端给就用云端的，不给就**明确归零**（与 spDks 的 `?: 0` 同源）。
        //   同时把 keyNo 绑到这把 dk 的指纹上，换钥匙/换车自动作废。
        val keyNoEff = keyNo ?: 0L
        put(BLE_KEY_NO, keyNoEff.toString())
        if (!dk.isNullOrBlank()) put(BLE_KEY_NO_FP, dk.trim().take(8).uppercase())
        mac?.let { put(BLE_WATCH_MAC, it.trim()) }
        // ★ 12-3（审查报告）：dk 指纹变化 = 真换钥匙（大概率换车），此时云端没给 VIN
        //   绝不能沿用旧 VIN —— 新钥匙配旧车 VIN，认证/车况/远控全串到旧车。
        //   同指纹重扫（同钥匙补扫）响应缺 vin 时沿用旧值，行为不变。
        val newFp = dk?.trim()?.take(8)?.uppercase()
        val oldFp = get(BLE_KEY_NO_FP, "").trim()
        val dkChanged = !newFp.isNullOrEmpty() && oldFp.isNotEmpty() && newFp != oldFp
        if (dkChanged && vin.isNullOrBlank()) {
            remove(BLE_WATCH_VIN)
        } else {
            vin?.let { put(BLE_WATCH_VIN, it.trim()) }
        }
        userId?.let { put(BLE_WATCH_USER_ID, it.trim()) }
        put(BLE_WATCH_IMEI, watchImei.trim())
    }

    /**
     * ★★★ 3.26.135：**账户登录直取 DK 材料落盘**。
     *
     * 与 [saveWatchAuth] 的区别：这里来的 dk 是**主域 watchInfo / syn 下发**（官方手机端
     * 登录后自动走的那条路），不需要手表域的 encryToken/signToken —— 那两个键在 DK 认证
     * 链路里根本没有读取点（只有写入与清理），所以账户线可以直接把 dk 用起来。
     *
     * 落盘即满足 [isNewBtKeyAuthMode] 三条件（proto=1 && state=1 && dk 非空），
     * 并清掉账户线旧版写下的 "legacy" 强制开关 —— 否则 DK 车会被 explicitlyLegacy 压回老钥匙。
     */
    fun saveAccountDk(dk: String?, keyNo: Long?, mac: String?, vin: String?, userId: String?) {
        if (dk.isNullOrBlank()) return
        put(BLE_DK_KEY, dk.trim())
        put(BLE_KA_KEY, dk.trim())
        put(BLE_KD_KEY, dk.trim())
        put(BLE_DK_SRC, "account")   // 来源=账户登录直取（区别于 "scan"）
        put(BLE_KEY_NO, (keyNo ?: 0L).toString())
        put(BLE_KEY_NO_FP, dk.trim().take(8).uppercase())
        put(BLE_AUTH_PROTO, "1")
        put(BLE_AUTH_PROTO_STATE, "1")
        put(BLE_PROTO_MODE, "")
        learnCarFamily("dk")
        put(com.qinl.car.pub.wui.BleRuntime.KEY_SRC, "账户登录")
        if (!mac.isNullOrBlank()) put(BLE_WATCH_MAC, mac.trim())
        if (!vin.isNullOrBlank()) put(BLE_WATCH_VIN, vin.trim())
        if (!userId.isNullOrBlank()) put(BLE_WATCH_USER_ID, userId.trim())
    }
}
