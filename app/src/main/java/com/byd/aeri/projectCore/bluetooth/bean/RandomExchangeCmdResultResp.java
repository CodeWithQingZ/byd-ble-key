package com.byd.aeri.projectCore.bluetooth.bean;

/**
 * 随机数交换应答结果对象（原厂 libJniBtLib.so parseVehicleRndFrame 的第 1 参状态对象）。
 *
 * ★★★ 3.16.x（2026-10-15「调用 so 与官方实现对齐」）：
 *   此前我们用 com.byd.ble.channel.param.BtcBlueToothKeyStatInfo 当第 1 参 —— 那是我们
 *   当年分析 so 时按 GetFieldID 的**字段名**猜的类名，但 JNI 方法签名里写死的是
 *   **类全名**（含包名），字段名对、类名不对 ⇒ JNI 签名不匹配 ⇒ UnsatisfiedLinkError
 *   ⇒ 我们 try-catch 把异常吞了，so 实际上**从没执行过**，车机随机数从未喂进 so。
 *
 *   官方实现同款调用：
 *     BtJniUtils.parseVehicleRndFrame((RandomExchangeCmdResultResp)obj, payload)
 *   其 BtJniUtils 声明为：
 *     public static native boolean parseVehicleRndFrame(RandomExchangeCmdResultResp, byte[]);
 *
 *   so 内部 GetFieldID 访问以下字段（按**字段名 + 类型签名**查找，与访问修饰符无关）：
 *     - isValid          : Z  (boolean)
 *     - mCarRandomData   : [B (byte[])
 *     - mCrc8CheckResult : B  (byte)
 *     - mKeyState        : B  (byte)
 *
 *   类全名必须与 so 注册的 JNI 签名完全一致：
 *     Lcom/byd/aeri/projectCore/bluetooth/bean/RandomExchangeCmdResultResp;
 */
public class RandomExchangeCmdResultResp {
    boolean isValid;
    private byte[] mCarRandomData;
    private byte mCrc8CheckResult;
    private byte mKeyState = (byte) -1;

    public RandomExchangeCmdResultResp() {
        this.mCrc8CheckResult = (byte) -1;
    }

    public byte[] getCarRandomData() {
        return this.mCarRandomData;
    }

    public byte getCrc8CheckResult() {
        return this.mCrc8CheckResult;
    }

    public byte getKeyState() {
        return this.mKeyState;
    }

    public boolean isValid() {
        return this.isValid;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("RandomExchangeCmdResultResp{isValid=").append(this.isValid)
            .append(", keyState=0x").append(Integer.toHexString(this.mKeyState & 0xFF))
            .append(", carRandomData=");
        if (this.mCarRandomData != null && this.mCarRandomData.length > 0) {
            for (byte b : this.mCarRandomData) {
                sb.append(String.format("%02x", b));
            }
        } else {
            sb.append("null");
        }
        return sb.append(", crc8CheckResult=0x")
            .append(Integer.toHexString(this.mCrc8CheckResult & 0xFF))
            .append('}').toString();
    }
}
