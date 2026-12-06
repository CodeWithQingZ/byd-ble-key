package com.byd.aeri.projectCore.bluetooth.btkey.codec;

import com.byd.aeri.projectCore.bluetooth.bean.RandomExchangeCmdResultResp;
import com.byd.ble.channel.CarConditionStatus;

public class BtJniUtils {
    static {
        System.loadLibrary("wbsk_crypto_tool");
        System.loadLibrary("JniBtLib");
    }

    // --- 蓝牙 GATT UUID ---
    public static native String getServiceUUID();
    public static native String getSendCharacteristicUUID();
    public static native String getReceiveCharacteristicUUID();
    public static native String getObdReadServiceUUID();
    public static native String getObdWriteServiceUUID();
    public static native String getObdSendCharacteristicUUID();
    public static native String getObdReceiveCharacteristicUUID();

    // --- 车辆控制指令编码 ---
    public static native int getCtrlTurnOnAC();
    public static native int getCtrlTurnOffAC();
    public static native int getCtrlCodeLock();
    public static native int getCtrlCodeUnlockFourDoors();
    public static native int getCtrlCodeOpenEleRearDoor();
    public static native int getCtrlCodeCloseEleRearDoor();
    public static native int getCtrlCodeRiseAutoWindow();
    public static native int getCtrlCodeSearchAuto();
    public static native int getCtrlCodeFlashLight();
    public static native int getCtrlCodeStartEngineNotToDrive();
    public static native int getCtrlVehicleStalling();

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.24.90：遥控行驶 —— 只补桥接微动解锁要用的两个码。
    //
    //   同目录 `libJniBtLib.so` 与测试台那份 **md5 完全一致**
    //   （4557131f60c59ca2ca901f3111279e1e，680160 B），测试台已实机跑通这两个符号，
    //   所以这里只是把 Java 侧声明补齐，不是猜签名。
    //
    //   用途见 com.qinl.car.pub.MicroRemoteGate：
    //     · 左转 0x10 —— 点亮遥控通道（单发一次车不动，遥控行驶要按住才走）
    //     · 退出通道 0x43 —— 微动解锁完成后收尾
    // ══════════════════════════════════════════════════════════════════════
    public static native int getCtrlCodeAutoTurnLeft();
    public static native int getCtrlCodeTcpExit();

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.25.06（用户 2026-11-22 定案）：
    //   「车辆是熄火锁车 车速小于5 **就连接遥控通道**。然后发送一次左转信号」
    //   ⇒ 「连接遥控通道」和「发左转」是**两步**，前者是 0x40（StartTcpEnter），
    //     后者是 0x10（AutoTurnLeft）。以前只发了 0x10，等于只按了一下方向键，
    //     从来没真正进过那条会回传车况的通道。
    //
    //   符号来自测试台那份 so（与正式版 md5 一致 4557131f60c59ca2ca901f3111279e1e），
    //   `BleKeyLabActivity` 的「遥控行驶·通道 / 进通道」按钮就是它，已在测试台点过。
    //
    //   ⚠ 行为：0x40 会拉起 RPA TCP 通道。拿不到码（so 返回 0）时上层要能退回只发 0x10。
    // ══════════════════════════════════════════════════════════════════════
    public static native int getCtrlCodeStartTcpEnter();

    // ★ 3.26.49：遥控启停 getter（getCtrlCodeAutoEngineStartStall，jni_syms:0x5751c）随
    //   「刹车上电改走云端」整段删除 —— 3.26.48 曾用它直写蓝牙上电帧，现零引用。

    // --- 双向握手与数字签名生成核心 (Native JNI) ---
    // 生成 APP 端随机数握手帧 (连接后第一步发出)
    // ★★★ 真机实测确认签名：createAppRndFrame(byte flag)，flag=帧 idx11 受理标志(0=受理/40=拒)
    public static native byte[] createAppRndFrame(byte flag);

    // ★ 3.8.0：so 里存在 createWakeUpFrame（JNI 符号名已确认）。3.7.2 真机实测发现：
    //   发出 AppRnd 后车机回的是一帧**固定不变**、且长度字段=0 的帧（a55a2ad6 00 …01… e6f5fa），
    //   更像"你还没唤醒我"而不是随机数应答。故补上唤醒帧的声明，放进手动探测里验证签名。
    //   签名按无参推断（与 createAppRndFrame 同风格）；错了会崩，所以只放在手动探测的末尾。
    public static native byte[] createWakeUpFrame();

    // ★ 3.8.1：握手候选帧枚举 —— 下面三个声明只用于「候选帧」实验。
    //   so 的导出表里真实存在这些函数（已与运行时行为交叉验证），但第三方 SDK 没给
    //   Java 桩，参数形态只能按最可能的方式推断。因此**不进正常流程**，只在调试页
    //   「① 生成候选帧」里逐个尝试；某个签名猜错导致 native 崩溃时进程会死，
    //   但「已尝试」清单已先落盘，下次点会自动跳到下一个候选。
    //   依据：so 内部 `_Z18createVersionFramePhm` = createVersionFrame(uchar*, ulong) 属纯输出形态，
    //   与 createAppRndFrame 同风格（后者 JNI 侧就是无参），故按无参推断。
    public static native byte[] createVersionFrame();                 // 版本协商帧
    public static native byte[] createVehicleStatusInquiryFrame(byte operationType); // 车辆状态查询帧
    // ★★★ 破案21（so 行为分析）：createAuthenticationFrame(String spVehiclieBtDKs) —— 激活入口。
    //   内部白盒解密 spVehiclieBtDKs → 32 字节 → 前 16 字节写 GOT[0xd68]（控制帧密钥材料）。
    //   真实签名 (String) -> byte[]，不是无参！
    public static native byte[] createAuthenticationFrame(String spVehiclieBtDKs);

    // ★★★ 破案10：checkIkeyValid(dk, pwd, crc) —— 钥匙合法性校验（crc32(counter+dk+pwd)）。
    //   正确第3参 = crc32(计数器 + dk_ascii + hex解码(pwd)) = 0xCDC24848（有符号 int = -842905528）。
    public static native int checkIkeyValid(String dk, String pwd, int crc);
    public static native int checkIkeyValidAuth(String dk, int crc);

    // ★★★ 破案6：setBluetoothVersion(int) —— 协议版本（ikeyBluetoothVersion="2"）。
    //   so 返回 int（w0=0 成功 / 0xff 失败），不是 void！
    public static native int setBluetoothVersion(int version);

    // ★★★ 3.15.116（用户追问「为什么可以蓝牙控车，我们 2bd8 60 拒」）：
    //   补上漏声明的两个协议版本 getter —— so 里早已导出
    //   （Java_com_..._BtJniUtils_getBleProtocol / getBleTransitionProtocol，
    //   同一个 libJniBtLib.so，md5 一致），只是我们 Java 侧从没声明。
    //   DK 车握手前置（参考实现）：
    //     DK 车   → setBluetoothVersion(getBleTransitionProtocol())  ← 过渡协议
    //     legacy  → setBluetoothVersion(getBleProtocol())            ← 标准协议
    //   我们之前硬编码 setBluetoothVersion(1)（legacy）→ 污染车机会话 → DK 认证帧 2bd8 全被拒。
    public static native int getBleProtocol();
    public static native int getBleTransitionProtocol();

    // ★★★ 3.16.x（2026-10-15「调用 so 与原生实现对齐」）：
    //   真实 JNI 签名是
    //     public static native boolean parseVehicleRndFrame(RandomExchangeCmdResultResp, byte[]);
    //   即：第 1 参 = com.byd.aeri.projectCore.bluetooth.bean.RandomExchangeCmdResultResp，
    //       返回 boolean（JNI 签名 (L...RandomExchangeCmdResultResp;[B)Z）。
    //   之前我们声明 int(BtcBlueToothKeyStatInfo, byte[]) —— 类全名与 so 注册的不一致，
    //   JNI 签名对不上 → UnsatisfiedLinkError 被 try-catch 吞掉 → so 实际从未执行。
    //   第 2 参 = 16 字节 payload（完整 20B 帧去掉 a55a 头 2B + f5fa 尾 2B，即 [2..17]）。
    //   判据：parseOk && crc8CheckResult==1 && keyState==1 才算随机数交换成功。
    public static native boolean parseVehicleRndFrame(RandomExchangeCmdResultResp resp, byte[] frame);

    // ★ 3.6.0 修正：native proto 注册表里 **不存在** ([BI[B)[B，
    //   实际签名是 ([B[B)[B —— 即 (kaKey, vehicleRnd)，**不含 userId**
    //   （userId 由 native 内部/上下文管理，不走这个参数）。
    //   旧声明 (byte[],int,byte[]) 会让 so 把 int 当成 jbyteArray 指针 →
    //   GetByteArrayElements 非法地址 → native 段错误闪退（3.5.8 实测崩溃的根因）。
    public static native byte[] createAuthKaFrame(byte[] kaKey, byte[] vehicleRnd);

    // 解析车机对认证帧的校验结果
    public static native int parseAuthResultFrame(byte[] recvData);

    // ★★★ 3.9.29 破案（so 行为实证）：真实签名是 (I [B [B)[B —— (cmdCode, userId, kaKey)
    //   userId 是 byte[]，**不是 int**！
    //   so 对第 2 参做 GetArrayLength + GetByteArrayElements（数组语义），
    //   对第 3 参同样处理；第 1 参用 w 寄存器（int）。
    //   之前 (I I [B) 把 int userId 当 jbyteArray 指针解引用 →
    //   GetByteArrayElements(非法地址) → 点解锁/闭锁崩溃、控制帧恒定 5bb53950 的根因。
    // ★★★ 真机实测官方签名：(byte cmdCode, String userId, String kaKey) ★★★
    //   之前 (int, byte[], byte[]) 是错的 —— so 内部对第2/3参做 GetStringUTFChars（String 语义），
    //   把 byte[] 当 String 解引用 → 崩溃/控制帧恒定。userId 传 "10"，kaKey 传 pwd hex（不是 dk）。
    public static native byte[] createCtrlCmdFrameWithUserInfo(byte cmdCode, String userId, String kaKey);

    // 校验算法
    // ★ 3.6.0：so 内部实现是 KaUtils::crc8(unsigned char*, int, int) —— **两个 int**，
    //   对应 proto ([BII)I（native 注册表中存在）；旧的 (byte[],int) 声明少一个参数，未验证。
    public static native int crc8(byte[] data, int offset, int length);
    public static native int crc32(byte[] data, int length);

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.8.6：JNI 签名探测器 ★★★
    //
    // 背景：同一批方法存在**两个互相矛盾的说法**
    //   ① 外部渠道得到的"SDK"文档版：createAuthKaFrame([B I [B)、
    //      createCtrlCmdFrameWithUserInfo(I I [B)、parseVehicleRndFrame([B) 单参
    //   ② 我们项目现用的版本（当年靠"多传参数就段错误"反推出来的）
    // 猜来猜去没有意义 —— so 到底注册了哪个签名，**只有调一次才知道**。
    //
    // 原理：JNI 方法只有「名字+签名」与 so 注册的完全一致时才能链接成功；
    //       不一致时调用抛 **UnsatisfiedLinkError**（可捕获，不会崩进程）。
    //       同名不同参的**重载**在 Java 里是合法的，于是把每种可能都声明一遍，
    //       逐个调用、记录结果，即可一次确定真身。
    // ⚠ 若某项实际"签名的第 2 个参数是数组而我们传了 int"，so 可能把 int 当指针
    //   解引用 → 段错误闪退。所以探测函数**每次调用前先落盘日志**，闪退也能定位。
    // ══════════════════════════════════════════════════════════════════════

    /** ① 文档版：单参数 */
    public static native byte[] parseVehicleRndFrame(byte[] recvData);

    /** ① 文档版：(ka, userId, vehicleRnd) */
    public static native byte[] createAuthKaFrame(byte[] kaKey, int userId, byte[] vehicleRnd);

    /** 变体：(ka, vehicleRnd, userId) */
    public static native byte[] createAuthKaFrame(byte[] kaKey, byte[] vehicleRnd, int userId);

    /** 新发现：默认用户信息的控制帧（so 里真实存在 createCtrlCmdFrameWithDefaultUserInfo） */
    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(int cmdCode, byte[] kaKey);

    /** 变体 */
    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(byte[] kaKey, int cmdCode);

    /** ① 文档版：crc8(byte[], int) */
    public static native int crc8(byte[] data, int length);

    /** 用户信息帧（so 里存在 createUserIdFrame / createAuthUserIdFrame） */
    public static native byte[] createUserIdFrame(byte[] kaKey, int userId);
    public static native byte[] createUserIdFrame(byte[] kaKey);
    public static native byte[] createAuthUserIdFrame(byte[] kaKey, int userId);
    public static native byte[] createAuthUserIdFrame(byte[] kaKey);

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.9.0：String 参数变体 —— GetStringUTFChars 崩溃说明某参数是 String ★★★
    //
    // 崩溃日志：art::JNI<false>::GetStringUTFChars(_JNIEnv*, _jstring*, unsigned char*)
    //   含义：so 底层把某个参数当 jstring 读，但我们传了 byte[]/int → 段错误。
    //   解决：为每个关键方法补 String 参数变体，逐个试，试出真签名。
    // ══════════════════════════════════════════════════════════════════════

    /** createCtrlCmdFrameWithUserInfo — String 变体：kaKey 用 String 传 */
    public static native byte[] createCtrlCmdFrameWithUserInfo(String kaKey, int cmdCode, int userId);
    /** String 变体：全 String */
    public static native byte[] createCtrlCmdFrameWithUserInfo(String kaKey, String cmdCode, String userId);
    /** String 变体：cmdCode 是 String */
    public static native byte[] createCtrlCmdFrameWithUserInfo(byte[] kaKey, String cmdCode, int userId);
    /** String 变体：userId 是 String */
    public static native byte[] createCtrlCmdFrameWithUserInfo(byte[] kaKey, int cmdCode, String userId);
    /** String 变体：kaKey + cmdCode 是 String */
    public static native byte[] createCtrlCmdFrameWithUserInfo(String kaKey, String cmdCode, int userId);
    /** String 变体：kaKey + userId 是 String */
    public static native byte[] createCtrlCmdFrameWithUserInfo(String kaKey, int cmdCode, String userId);

    /** createAuthKaFrame — String 变体 */
    public static native byte[] createAuthKaFrame(String kaKey, byte[] vehicleRnd);
    public static native byte[] createAuthKaFrame(byte[] kaKey, String vehicleRnd);
    public static native byte[] createAuthKaFrame(String kaKey, String vehicleRnd);
    public static native byte[] createAuthKaFrame(String kaKey, int userId, byte[] vehicleRnd);
    public static native byte[] createAuthKaFrame(byte[] kaKey, int userId, String vehicleRnd);
    public static native byte[] createAuthKaFrame(String kaKey, int userId, String vehicleRnd);

    /** createCtrlCmdFrameWithDefaultUserInfo — String 变体 */
    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(String kaKey, int cmdCode);
    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(int cmdCode, String kaKey);
    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(String kaKey, String cmdCode);

    /** createUserIdFrame / createAuthUserIdFrame — String 变体 */
    public static native byte[] createUserIdFrame(String kaKey, int userId);
    public static native byte[] createUserIdFrame(String kaKey);
    public static native byte[] createAuthUserIdFrame(String kaKey, int userId);
    public static native byte[] createAuthUserIdFrame(String kaKey);

    /** parseVehicleRndFrame — String 变体（可能性低，但穷举） */
    public static native byte[] parseVehicleRndFrame(String recvData);

    /** crc8 — String 变体 */
    public static native int crc8(String data, int offset, int length);
    public static native int crc8(String data, int length);

    // ══════════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.79：**老钥匙（legacy）握手**所需的原生方法
    //
    //   签名按 native 注册的真实签名逐字确认，
    //   不做任何揣测 —— 参数个数/类型猜错会让 native 取到非法 jobject 直接 abort
    //   （此前诊断里就有「多传 2 参 → SIGSEGV」的血案）。
    //
    //   老钥匙握手链路（prepareLegacyHandshake / buildLegacy* / feedLegacyKaChallenge）：
    //     setBluetoothVersion(1) + clearVerifyCode()
    //     → createVersionFrame()            版本帧
    //     → createKaFrame(0,0,0)            KA 帧
    //     → parseG2 / parseVerifyCode / setSocG2   把车机 KA 应答喂进 so
    //     → createAuthUserIdFrame(uid11) + createAuthPwdFrame(pwdHex14)
    //     → createCtrlCmdFrameWithUserInfo(cmd, uid, pwd)  控制帧（备用；主用纯软件 ctrlFrameCrc）
    // ══════════════════════════════════════════════════════════════════════════

    /** 清空上一轮的 verifyCode（老钥匙握手的第一步）。 */
    public static native void clearVerifyCode();

    /** KA 帧：`createKaFrame(0,0,0)` 即老钥匙握手链路那份。 */
    public static native byte[] createKaFrame(int a, int b, int c);

    /** Pwd 帧（老钥匙）：入参是 pwd14 的 28 位 hex 串。 */
    public static native byte[] createPwdFrame(String pwdHex);

    /** 认证版 Pwd 帧：入参同上，需先 setSocG2 喂过 KA 应答。 */
    public static native byte[] createAuthPwdFrame(String pwdHex);

    /** 从车机 KA 应答里解析 g2。 */
    public static native int parseG2(byte[] payload);

    /** 从车机 KA 应答里解析 verifyCode。 */
    public static native int parseVerifyCode(byte[] payload);

    /** 把 g2 写回 so 的会话状态（之后 createAuth*Frame 才会出正确密文）。 */
    public static native void setSocG2(int g2);

    // ══════════════════════════════════════════════════════════════════════════
    // ★★★ 3.16.x（2026-10-15）：补齐「完整握手序列」所需的 native 声明。
    //
    //   背景：so（libJniBtLib.so）里这些 JNI 方法**本来全部注册了**（已核验符号表），
    //   只是我方 Java 声明缺失 → 只能绕路自己拼帧，链路与真实序列对不上。
    //   本节签名逐条核验对齐，把完整握手序列落地：
    //
    //   新钥匙（DK）：唤醒①→200ms→AppRnd(keyNo)→等 2ad6
    //     → parseRespTypeCodeResult==getBtResponseCodeExchangeRandom
    //     → parseVehicleRndFrame(ok && crc8==1 && keyState==1)
    //     → 180ms → createAuthenticationFrame(dk)
    //     → parseRespTypeCodeResult==getBtResponseCodeNewBtKeyAuth
    //     → parseAuthResultFrame==1 ⇒ 认证通过
    //
    //   老钥匙：唤醒①→唤醒②→400ms→版本帧→(getBtResponseCodeVersion, parseVersion==1)
    //     → KA帧→(getBtResponseCodeKA, parseG2/parseVerifyCode, checkIkeyValid, setSocG2)
    //     → 180ms→UserId帧→180ms→Pwd帧
    //     → (getBtResponseCodeBtKeyUserInfo, parseRespCtrlCodeResult==getBtReqCodePwdCheck,
    //        isUserInfoAuthPass==1) ⇒ 认证通过
    // ══════════════════════════════════════════════════════════════════════════

    /** 期望的「随机数交换应答」帧类型码（运行时从 so 动态取，不猜常量）。 */
    public static native byte getBtResponseCodeExchangeRandom();

    /** 期望的「新钥匙认证结果」帧类型码。 */
    public static native byte getBtResponseCodeNewBtKeyAuth();

    /** 期望的「版本协商应答」帧类型码。 */
    public static native byte getBtResponseCodeVersion();

    /** 期望的「KA 协商应答」帧类型码。 */
    public static native byte getBtResponseCodeKA();

    /** 期望的「用户授权应答」帧类型码。 */
    public static native byte getBtResponseCodeBtKeyUserInfo();

    /** 口令校验的请求类型码（老钥匙 Pwd 应答里 parseRespCtrlCodeResult 应与它相等）。 */
    public static native byte getBtReqCodePwdCheck();

    /** 从下行帧解析「响应类型码」——收帧第一步，用它和期望码比对，防止串帧误处理。 */
    public static native byte parseRespTypeCodeResult(byte[] payload);

    /** 从下行帧解析「响应控制码」。 */
    public static native byte parseRespCtrlCodeResult(byte[] payload);

    /** 版本协商应答解析：==1 才继续 KA。 */
    public static native int parseVersion(byte[] payload);

    /** 老钥匙用户授权结果判定：==1 通过。 */
    public static native int isUserInfoAuthPass(byte[] payload);

    /** KA 帧（无参版）。 */
    public static native byte[] createKaFrame();

    // ★★★ 车控帧（原生链路）：functionId(9001 解锁 / 9002 锁车 …) → 车控命令码 → 车控帧。
    //   实现口径：
    //     byte cmd = getCmdCtrlCode(functionId); if (cmd == -1) return null; return createCtrlCmdFrameLocal(cmd);

    // ══════════════════════════════════════════════════════════════════════════
    // ★ 3.16.x：车况 / 控车结果判定 —— 逐条对齐 native 注册签名。
    //
    //   这些 JNI 方法在 so 里**早已全部注册**（已核验 .dynsym 导出表，共 308 个），
    //   此前 Java 侧缺声明 → 只能按字节偏移手写解析，链路与原生不一致、且无法跨车型。
    //   本节补齐后，收帧判定与车况复核全部交回 native 层，软件侧不再手算。
    // ══════════════════════════════════════════════════════════════════════════

    /** 响应类型码：0x3D 车况状态。 */
    public static native byte getBtResponseCodeCarConditionStatus();

    /** 响应类型码：0x24 控车指令响应。 */
    public static native byte getBtResponseCodeCtrlCmd();

    /** 请求码：0xE7 车况查询请求。 */
    public static native byte getBtReqCodeVehicleStatusInquiry();

    /** 车况查询帧的 operationType（createVehicleStatusInquiryFrame 的入参）。 */
    public static native byte getOperationTypeCarConditionInquiry();

    /** 故障码：挡位未在 P 档。 */
    public static native byte getTroubleGearNotOFF();

    /** 从下行帧解析「指令回显码」（本次动作码）。 */
    public static native byte parseCmdType(byte[] payload);

    /** 从下行帧解析「控车结果码」（1=成功）。 */
    public static native byte parseCtrlCmdResult(byte[] payload);

    /** 从下行帧解析「门状态位图」（低 6 位：左前/右前/左后/右后/后备箱/前引擎盖）。 */
    public static native byte parseDoorStates(byte[] payload);

    /** 车况状态帧解析：把 payload 解进 CarConditionStatus（返回 true 表示解析成功）。 */
    public static native boolean parseCarConditionStatus(CarConditionStatus out, byte[] payload);

    /** 车况判定：门锁已锁 / 已解锁。 */
    public static native boolean isDoorLockLocked(CarConditionStatus s);
    public static native boolean isDoorLockUnlocked(CarConditionStatus s);

    /** 车况判定：已熄火 / 空调开 / 空调关。 */
    public static native boolean isCarStalled(CarConditionStatus s);
    public static native boolean isACStateOn(CarConditionStatus s);
    public static native boolean isACStateOff(CarConditionStatus s);

    /** 车控项 functionId(9001 解锁 / 9002 锁车 …) → 车控命令码；返回 -1 表示不支持。 */
    public static native byte getCmdCtrlCode(int functionId);

    /** 车控命令码 → 完整 20 字节控制帧（走默认用户信息）。 */
    public static native byte[] createCtrlCmdFrameLocal(byte cmdCode);

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.26.07：**状态帧订阅 + 微动应答帧** —— 车况实时反馈的根
    //
    //   为什么要这套：0x3D 车况帧是「状态变化触发」的（14:12:40 熄火推一批、
    //   14:25:10 锁车推一批，中间 12.5 分钟一条没有），靠它做判据必然「罚站」。
    //   真正的实时源是这两条**订阅帧**，认证完成后主动下发，车机按 interval 连推：
    //     · 0x23 主状态帧   AutoStates       7 字段（档位/启动态/门/微动/是否允许遥控行驶）
    //     · 0x28 辅助状态A  NTAutoTcpStates 14 字段（档位/启动态/门/微动/tcp 通道态）
    //   订阅节拍按 800ms 起、12s / 45s / 150s 逐轮续订。
    //
    //   签名按 native 注册的真实签名逐字确认，
    //   两个架构的 so 里 14 个符号已全部核验导出（arm64 680160B / v7a 446160B，
    //   md5 4557131f60c59ca2ca901f3111279e1e）。
    //   ⚠ 类别必须严格对应：parseXXX(AutoStates, byte[]) 的第 1 参是 so 用 GetFieldID
    //     按字段名取的，类名/字段名差一个字就静默失败（3.24.90 parseVehicleRndFrame 的坑）。
    // ══════════════════════════════════════════════════════════════════════

    /** 0x23 主状态帧：on=true 订阅 / false 退订，interval 为秒。 */
    public static native byte[] createAutoStateUploadFrame(boolean on, int interval);

    /**
     * 0x28 辅助状态A（**老钥匙族**）：on=true 订阅 / false 退订，interval 为秒。
     * ★ 3.26.36：so 里已核验导出（jni_syms:19，arm64/v7a 双架构），与 createNTAutoTCPStateUploadFrame
     * 同签名。老钥匙（PWD）会话下 so 用**自己内部的会话密钥**密封（fallback 同款路径）；
     * DK 会话下它返回 null —— 正好当「只能老钥匙用」的天然闸。
     */
    public static native byte[] createAutoTCPStateUploadFrame(boolean on, int interval);

    /** 解析 0x23 主状态帧 → AutoStates；返回 true 表示解析成功。 */
    public static native boolean parseAutoStateUploadResult(
            com.byd.aeri.projectCore.bluetooth.bean.AutoStates out, byte[] payload);

    /** 0x28 辅助状态A：on=true 订阅 / false 退订，interval 为秒。 */
    public static native byte[] createNTAutoTCPStateUploadFrame(boolean on, int interval);

    /**
     * 0x32 车况帧B（NT 平台）：官方 `mp.l()` 里 type=50 → 此函数（0x28→ntTcp、0x36→ntTcpV3）。
     * ★ 3.26.69：jni_syms 双架构已核验导出（0x61514）。
     * ⚠ 没有 PWD 版；老钥匙会话下调它若返回 null 就跳过，绝不写空帧。
     */
    public static native byte[] createNTAutoStateUploadFrame(boolean on, int interval);

    /** 0x28 的 V3 变体（0x36）。 */
    public static native byte[] createNTAutoTCPStateUploadFrameV3(boolean on, int interval);

    /** 解析 0x28 辅助状态A → NTAutoTcpStates；返回 true 表示解析成功。 */
    public static native boolean parseNTAutoTCPStateUploadResult(
            com.byd.aeri.projectCore.bluetooth.bean.NTAutoTcpStates out, byte[] payload);

    /** 0x23 帧的响应类型码（运行时从 so 取，不猜常量）。 */
    public static native byte getBtResponseCodeAutoStates();

    /** 0x28 帧的响应类型码。 */
    public static native byte getBtResponseCodeNTAutoTcpStates();

    /** 0x36 帧的响应类型码。 */
    public static native byte getBtResponseCodeNTAutoTcpStatesV3();

    /** 0x27 车身状态帧的响应类型码（autoBodyTcp/车身状态）。 */
    public static native byte getBtResponseCodeAutoBodyTcpStates();

    /** 多帧合并请求码（0x28 长帧被拆包时车机先发这个）。 */
    public static native byte getBtResponseMultiFrameReq();

    // ── 微动：「回授权应答帧让车端自己开门」这条路 ─────────────────────
    //   可信来源一按下就回这一帧（判据恒真），
    //   车端收到即开门 —— **不需要点亮遥控通道、不需要任何车况判据**。
    //   ⚠ 这条路只负责「让车端开门」；手机侧要不要跟着发解锁，是另一条独立的链。

    /** 微动授权应答帧（12B）。第 1 参 = 标准按下值，第 2 参 = 1。 */
    public static native byte[] createMicroSwitchResponseFrame(byte pressed, byte type);

    /** 「按下」的标准值，用来区分真实按下与非标准取值（滚动码/雷达）。 */
    public static native byte getSmallSwitchPressed();

    /** 微动事件帧的类型码（0x25；判为误报后丢弃，只用于识别）。 */
    public static native byte getBtResponseTypeMicroSwitch();

}
