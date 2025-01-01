package com.byd.aeri.projectCore.bluetooth.btkey.codec;

import com.byd.ble.channel.param.BtcBlueToothKeyStatInfo;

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

    // --- 双向握手与数字签名生成核心 (Native JNI) ---
    // 生成 APP 端随机数握手帧 (连接后第一步发出)
    // ★★★ 破案5 动态调试 实测官方签名：createAppRndFrame(byte flag)，flag=帧 idx11 受理标志(0=受理/40=拒)
    public static native byte[] createAppRndFrame(byte flag);

    // ★ 3.8.0：so 里存在 createWakeUpFrame（JNI 符号名已确认）。3.7.2 真机实测发现：
    //   发出 AppRnd 后车机回的是一帧**固定不变**、且长度字段=0 的帧（a55a2ad6 00 …01… e6f5fa），
    //   更像"你还没唤醒我"而不是随机数应答。故补上唤醒帧的声明，放进手动探测里验证签名。
    //   签名按无参推断（与 createAppRndFrame 同风格）；错了会崩，所以只放在手动探测的末尾。
    public static native byte[] createWakeUpFrame();

    // ★ 3.8.1：握手候选帧枚举 —— 下面三个声明只用于「候选帧」实验。
    //   so 的导出表里真实存在这些函数（已与官方 App 字符串区交叉验证），但第三方 SDK 没给
    //   Java 桩，参数形态只能按最可能的方式推断。因此**不进正常流程**，只在调试页
    //   「① 生成候选帧」里逐个尝试；某个签名猜错导致 native 崩溃时进程会死，
    //   但「已尝试」清单已先落盘，下次点会自动跳到下一个候选。
    //   依据：so 内部 `_Z18createVersionFramePhm` = createVersionFrame(uchar*, ulong) 属纯输出形态，
    //   与 createAppRndFrame 同风格（后者 JNI 侧就是无参），故按无参推断。
    public static native byte[] createVersionFrame();                 // 版本协商帧
    public static native byte[] createVehicleStatusInquiryFrame(int type); // 车辆状态查询帧
    // ★★★ 破案21 静态分析：createAuthenticationFrame(String spVehiclieBtDKs) —— 激活入口。
    //   内部白盒解密 spVehiclieBtDKs → 32 字节 → 前 16 字节写 GOT[0xd68]（控制帧密钥材料）。
    //   官方签名 (String) -> byte[]，不是无参！
    public static native byte[] createAuthenticationFrame(String spVehiclieBtDKs);

    // ★★★ 破案10：checkIkeyValid(dk, pwd, crc) —— 钥匙合法性校验（crc32(counter+dk+pwd)）。
    //   正确第3参 = crc32(计数器 + dk_ascii + hex解码(pwd)) = 0xCDC24848（有符号 int = -842905528）。
    public static native int checkIkeyValid(String dk, String pwd, int crc);
    public static native int checkIkeyValidAuth(String dk, int crc);

    // ★★★ 破案6：setBluetoothVersion(int) —— 协议版本（ikeyBluetoothVersion="2"）。
    //   静态分析：返回 int（w0=0 成功 / 0xff 失败），不是 void！
    public static native int setBluetoothVersion(int version);

    // ★ 3.9.27 破案：so 静态分析确认 parseVehicleRndFrame 第 1 参不是 byte[]，
    //   而是「状态对象 BtcBlueToothKeyStatInfo」（so 内部 GetObjectClass(第1参) +
    //   GetFieldID mKeyState(B)/mCarRandomData([B) → SetByteField/写 vRnd）。
    //   之前 (byte[],byte[]) 第 1 参传 byte[] → GetFieldID([B,"mKeyState")=null → fid null 崩溃。
    //   正确：第 1 参传 BtcBlueToothKeyStatInfo，第 2 参传帧（2ad6 去 a55a 头）。
    // ★★★ 3.9.30 破案：so 返回 int（w0=1 成功 / 0 失败），不是 byte[]！
    //   静态分析尾部 mov w0,#1 / mov w0,wzr。之前声明 byte[] → 动态调试/ART 把 int 当
    //   jbyteArray 解引用 → 调用卡死（timeout）。改 int。
    public static native int parseVehicleRndFrame(BtcBlueToothKeyStatInfo statInfo, byte[] frame);

    // ★ 3.6.0 修正：官方 dex 的 proto 池里 **不存在** ([BI[B)[B（出现 0 次），
    //   实际签名是 ([B[B)[B —— 即 (kaKey, vehicleRnd)，**不含 userId**
    //   （userId 由 native 内部/上下文管理，不走这个参数）。
    //   旧声明 (byte[],int,byte[]) 会让 so 把 int 当成 jbyteArray 指针 →
    //   GetByteArrayElements 非法地址 → native 段错误闪退（3.5.8 实测崩溃的根因）。
    public static native byte[] createAuthKaFrame(byte[] kaKey, byte[] vehicleRnd);

    // 解析车机对认证帧的校验结果
    public static native int parseAuthResultFrame(byte[] recvData);

    // ★★★ 3.9.29 破案（静态分析铁证）：真实签名是 (I [B [B)[B —— (cmdCode, userId, kaKey)
    //   userId 是 byte[]，**不是 int**！
    //   静态分析：so 对第 2 参做 GetArrayLength + GetByteArrayElements（数组语义），
    //   对第 3 参同样处理；第 1 参用 w 寄存器（int）。
    //   之前 (I I [B) 把 int userId 当 jbyteArray 指针解引用 →
    //   GetByteArrayElements(非法地址) → 点解锁/闭锁崩溃、控制帧恒定 5bb53950 的根因。
    // ★★★ 破案5 动态调试 实测官方签名：(byte cmdCode, String userId, String kaKey) ★★★
    //   之前 (int, byte[], byte[]) 是错的 —— so 内部对第2/3参做 GetStringUTFChars（String 语义），
    //   把 byte[] 当 String 解引用 → 崩溃/控制帧恒定。userId 传 "10"，kaKey 传 pwd hex（不是 dk）。
    public static native byte[] createCtrlCmdFrameWithUserInfo(byte cmdCode, String userId, String kaKey);

    // 校验算法
    // ★ 3.6.0：so 内部实现是 KaUtils::crc8(unsigned char*, int, int) —— **两个 int**，
    //   对应 proto ([BII)I（官方 dex 中存在）；旧的 (byte[],int) 声明少一个参数，未验证。
    public static native int crc8(byte[] data, int offset, int length);
    public static native int crc32(byte[] data, int length);

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.8.6：JNI 签名探测器 ★★★
    //
    // 背景：同一批方法存在**两个互相矛盾的说法**
    //   ① 手表 App 里抠出来的"官方 SDK"文档版：createAuthKaFrame([B I [B)、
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

    /** ① 官方文档版：单参数 */
    public static native byte[] parseVehicleRndFrame(byte[] recvData);

    /** ① 官方文档版：(ka, userId, vehicleRnd) */
    public static native byte[] createAuthKaFrame(byte[] kaKey, int userId, byte[] vehicleRnd);

    /** 变体：(ka, vehicleRnd, userId) */
    public static native byte[] createAuthKaFrame(byte[] kaKey, byte[] vehicleRnd, int userId);

    /** 新发现：默认用户信息的控制帧（so 里真实存在 createCtrlCmdFrameWithDefaultUserInfo） */
    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(int cmdCode, byte[] kaKey);

    /** 变体 */
    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(byte[] kaKey, int cmdCode);

    /** ① 官方文档版：crc8(byte[], int) */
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
    //   签名**逐字照抄**官方 BydAutoKey 3.45.7 的 BtJniUtils.java（参考实现），
    //   不做任何揣测 —— 参数个数/类型猜错会让 native 取到非法 jobject 直接 abort
    //   （官方那份诊断里就有「多传 2 参 → SIGSEGV」的血案）。
    //
    //   官方链路（BydNativeKey.prepareLegacyHandshake / buildLegacy* / feedLegacyKaChallenge）：
    //     setBluetoothVersion(1) + clearVerifyCode()
    //     → createVersionFrame()            版本帧
    //     → createKaFrame(0,0,0)            KA 帧
    //     → parseG2 / parseVerifyCode / setSocG2   把车机 KA 应答喂进 so
    //     → createAuthUserIdFrame(uid11) + createAuthPwdFrame(pwdHex14)
    //     → createCtrlCmdFrameWithUserInfo(cmd, uid, pwd)  控制帧（备用；主用纯软件 ctrlFrameCrc）
    // ══════════════════════════════════════════════════════════════════════════

    /** 清空上一轮的 verifyCode（官方 `prepareLegacyHandshake` 的第一步）。 */
    public static native void clearVerifyCode();

    /** KA 帧：`createKaFrame(0,0,0)` 即官方链路那份。 */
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
}
