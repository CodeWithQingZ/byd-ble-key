package com.byd.ble.channel.param;

/**
 * 蓝牙钥匙状态信息对象（原厂 libJniBtLib.so 依赖的状态对象）
 *
 * ★ 3.9.27 破案：so 的 parseVehicleRndFrame 静态分析确认，第 1 参不是 byte[]，
 *   而是一个「状态对象」，so 内部 GetObjectClass(第1参) + GetFieldID 访问以下字段：
 *     - mKeyState        : B  (byte)     —— so 用 SetByteField 写入帧[2]（受理标志）
 *     - mCarRandomData   : [B (byte[])   —— so 写入 vRnd 8 字节（车机随机数）
 *     - mCrc8CheckResult : [B (byte[])   —— 校验结果（createCtrlCmdFrameWithUserInfo 用）
 *
 * 之前 qinl-app 声明 parseVehicleRndFrame(byte[], byte[]) 第 1 参传 byte[]，
 * so 内部 GetObjectClass(byte[])=[B.class 没有这些字段 → GetFieldID 返回 null → SetByteField fid null 崩溃。
 * 正确做法：传本对象作为第 1 参。
 *
 * 类名出处：官方手表 App classes.dex 挖出 com/byd/ble/channel/param/BtcBlueToothKeyStatInfo
 * （toString 串 watchBlueToothKeyStatInfo= / mKeyState=0x 佐证）。
 */
public class BtcBlueToothKeyStatInfo {
    // ★★★ 破案5：官方类 RandomExchangeCmdResultResp 有 isValid 字段（boolean）。
    //   so 内部 GetFieldID 按字段名查找，补上避免 GetFieldID(isValid)=null。
    public boolean isValid;

    /** so 写入的密钥状态字节（帧[2]，受理标志 0x01） */
    public byte mKeyState;

    /** so 写入的车机随机数 vRnd（8 字节） */
    public byte[] mCarRandomData;

    /** so 写入的 CRC8 校验结果（帧[11]，byte 字段，SetByteField 写入） */
    public byte mCrc8CheckResult;
}
