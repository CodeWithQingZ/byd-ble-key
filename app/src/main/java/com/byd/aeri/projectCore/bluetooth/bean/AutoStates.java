package com.byd.aeri.projectCore.bluetooth.bean;

/**
 * 0x23「主状态帧」的解析容器 —— 7 字段，全部默认 -1 = 未上报。
 * 字段名按协议字段定义命名（与 native 解析入口的字段绑定要求一致）。
 *
 * <p>为什么要有这个类：`parseAutoStateUploadResult(AutoStates, byte[])` 是 so 的 JNI 入口，
 * 第 1 参必须是**同名同字段**的类，否则 so 里 `GetFieldID` 找不到字段会直接失败。
 * 字段少一个/名字差一个字母都不行 —— 这是 3.24.90 那次 `parseVehicleRndFrame` 类名对不上、
 * so 静默不执行的同类坑。
 *
 * <p>字段语义（协议标定口径）：
 * <ul>
 *   <li>{@link #mPowerGear} 档位（1=P / 2=R / 3=N / 4=D，协议标定枚举）</li>
 *   <li>{@link #mNewEnergyAutoStartState} 新能源启动态（熄火/上电）</li>
 *   <li>{@link #mOilAutoStartState} 燃油启动态</li>
 *   <li>{@link #mCarDoorState} 车门位图</li>
 *   <li>{@link #isAllowTCDrive} 是否允许遥控行驶</li>
 *   <li>{@link #NotAllowTCDriveReason} 不允许的原因码</li>
 *   <li>{@link #mSmallSwitchState} 微动开关按下态（语义同 `getSmallSwitchPressed()`）</li>
 * </ul>
 */
public class AutoStates {
    public byte mPowerGear = -1;
    public byte mNewEnergyAutoStartState = -1;
    public byte mOilAutoStartState = -1;
    public byte mCarDoorState = -1;
    public byte NotAllowTCDriveReason = -1;
    public byte isAllowTCDrive = -1;
    public byte mSmallSwitchState = -1;

    private static String h(byte b) {
        return String.format("%02X", b & 0xFF);
    }

    /** 诊断日志用：一行打完 7 个字段（不用 toString 覆写，避免和 so 期望的方法签名打架）。 */
    public String toChineseSummary() {
        return "档位=" + (mPowerGear & 0xFF)
            + " 新能源启动=" + (mNewEnergyAutoStartState & 0xFF)
            + " 燃油启动=" + (mOilAutoStartState & 0xFF)
            + " 门=" + h(mCarDoorState)
            + " 允许遥控行驶=" + (isAllowTCDrive & 0xFF)
            + " 不允许原因=" + (NotAllowTCDriveReason & 0xFF)
            + " 微动=" + h(mSmallSwitchState);
    }
}
