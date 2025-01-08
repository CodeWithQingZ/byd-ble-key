package com.byd.ble.channel;

public class CarConditionStatus {
    public byte airConditionerStatus;
    public byte carStatus;
    public byte doorFrontEngine;
    public byte doorLeftFront;
    public byte doorLeftRear;
    public byte doorLockLeftFront;
    public byte doorLockLeftRear;
    public byte doorLockRearDoor;
    public byte doorLockRightFront;
    public byte doorLockRightRear;
    public byte doorRearDoor;
    public byte doorRightFront;
    public byte doorRightRear;
    public byte doorWindowLocationLeftFront;
    public byte doorWindowLocationLeftRear;
    public byte doorWindowLocationRightFront;
    public byte doorWindowLocationRightRear;
    public byte doorWindowPercentLeftFront;
    public byte doorWindowPercentLeftRear;
    public byte doorWindowPercentRightFront;
    public byte doorWindowPercentRightRear;
    public byte powerGear;
    public byte readyLight;
    public byte sunroofLocation;
    public byte sunroofPercent;

    private static String b2s(byte by) {
        return String.valueOf(by & 0xFF);
    }

    public String toChineseSummary() {
        StringBuilder stringBuilder = new StringBuilder("\u6863\u4f4d=");
        stringBuilder.append(CarConditionStatus.b2s(this.powerGear));
        stringBuilder.append(" READY=").append(CarConditionStatus.b2s(this.readyLight));
        stringBuilder.append(" \u8f66\u8f86=").append(CarConditionStatus.b2s(this.carStatus));
        stringBuilder.append(" \u7a7a\u8c03=").append(CarConditionStatus.b2s(this.airConditionerStatus));
        stringBuilder.append(" | \u95e8[LF=");
        stringBuilder.append(CarConditionStatus.b2s(this.doorLeftFront));
        stringBuilder.append(" RF=").append(CarConditionStatus.b2s(this.doorRightFront));
        stringBuilder.append(" LR=").append(CarConditionStatus.b2s(this.doorLeftRear));
        stringBuilder.append(" RR=").append(CarConditionStatus.b2s(this.doorRightRear));
        stringBuilder.append(" \u5c3e=").append(CarConditionStatus.b2s(this.doorRearDoor));
        stringBuilder.append(" \u76d6=").append(CarConditionStatus.b2s(this.doorFrontEngine));
        stringBuilder.append("] \u9501[LF=");
        stringBuilder.append(CarConditionStatus.b2s(this.doorLockLeftFront));
        stringBuilder.append(" RF=").append(CarConditionStatus.b2s(this.doorLockRightFront));
        stringBuilder.append(" LR=").append(CarConditionStatus.b2s(this.doorLockLeftRear));
        stringBuilder.append(" RR=").append(CarConditionStatus.b2s(this.doorLockRightRear));
        stringBuilder.append(" \u5c3e=").append(CarConditionStatus.b2s(this.doorLockRearDoor));
        stringBuilder.append("] \u7a97\u4f4d[LF=");
        stringBuilder.append(CarConditionStatus.b2s(this.doorWindowLocationLeftFront));
        stringBuilder.append(" LR=").append(CarConditionStatus.b2s(this.doorWindowLocationLeftRear));
        stringBuilder.append(" RF=").append(CarConditionStatus.b2s(this.doorWindowLocationRightFront));
        stringBuilder.append(" RR=").append(CarConditionStatus.b2s(this.doorWindowLocationRightRear));
        stringBuilder.append("] \u7a97%[LF=");
        stringBuilder.append(CarConditionStatus.b2s(this.doorWindowPercentLeftFront));
        stringBuilder.append(" LR=").append(CarConditionStatus.b2s(this.doorWindowPercentLeftRear));
        stringBuilder.append(" RF=").append(CarConditionStatus.b2s(this.doorWindowPercentRightFront));
        stringBuilder.append(" RR=").append(CarConditionStatus.b2s(this.doorWindowPercentRightRear));
        stringBuilder.append("] \u5929\u7a97[\u4f4d=").append(CarConditionStatus.b2s(this.sunroofLocation));
        stringBuilder.append(" %=").append(CarConditionStatus.b2s(this.sunroofPercent)).append("]");
        return stringBuilder.toString();
    }
}

