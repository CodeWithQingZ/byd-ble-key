package com.byd.aeri.projectCore.bluetooth.bean;

/**
 * 0x28「辅助状态A」的解析容器 —— 14 字段，全部默认 -1 = 未上报。
 * 字段名按协议字段定义命名（与 native 解析入口的字段绑定要求一致）。
 *
 * <p>它是本版「车况实时反馈」的主力帧：`method2` 模式下 0x28 独占状态流，
 * 注释写的是「200ms 帧率」，订阅周期 1~3 秒。
 *
 * <p>裸字节偏移（协议标定，与本类字段对应）：
 * <pre>
 *   p[1]  电源档位        p[2]  新能源启动态      p[3]  燃油启动态
 *   p[4]  车门位          p[5]  tcpMode          p[6]  tcpState
 *   p[11] 档位            p[14] 小开关状态（smallSwitchState）
 * </pre>
 *
 * <p>⚠ 0x28 里**没有锁位**。锁位仍归 0x3D / 0x32 / {@code CarStateGate.lockedMemo}，
 * 别在这里找。
 */
public class NTAutoTcpStates {
    public byte mPowerGear = -1;
    public byte mNewEnergyAutoStartState = -1;
    public byte mOilAutoStartState = -1;
    public byte mCarDoorState = -1;
    public byte mTcpMode = -1;
    public byte mTcpState = -1;
    public byte mTcpType = -1;
    public byte mTcpInfoNotice = -1;
    public byte mTcpPauseReason = -1;
    public byte mTcpTerminatedReason = -1;
    public byte mGearState = -1;
    public byte mKeyLocation = -1;
    public byte mTcpOutDirectionState = -1;
    public byte mSmallSwitchState = -1;

    private static String h(byte b) {
        return String.format("%02X", b & 0xFF);
    }

    public String toChineseSummary() {
        return "档位=" + (mPowerGear & 0xFF)
            + " 新能源启动=" + (mNewEnergyAutoStartState & 0xFF)
            + " 燃油启动=" + (mOilAutoStartState & 0xFF)
            + " 门=" + h(mCarDoorState)
            + " smallSwitch=" + h(mSmallSwitchState)
            + " tcp[mode=" + h(mTcpMode) + " state=" + h(mTcpState)
            + " type=" + h(mTcpType) + " pause=" + h(mTcpPauseReason)
            + " term=" + h(mTcpTerminatedReason) + "]"
            + " 档位态=" + h(mGearState)
            + " 钥匙位=" + h(mKeyLocation);
    }
}
