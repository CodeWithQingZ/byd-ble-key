package com.qinl.car.pub

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 坐标系转换：WGS-84 ↔ GCJ-02（火星坐标）。
 *
 * ★★★ 2026-12-02 v1090 实证背景（见 docs/分析设计/BYD主App-车距计算分析.md 第六节）：
 * - Android 系统定位 getLastKnownLocation() 返回 WGS-84（AOSP Location.java 契约）；
 * - 车机云端上报坐标 / 高德 / 腾讯地图 / 官方 BYD App 全部用 GCJ-02；
 * - 项目内曾把车(GCJ) 与 手机(WGS) 直接混算球面距离 → 939m，而官方/腾讯直线距离 1.37km，
 *   偏差约 430m（GCJ 在合肥偏移：纬度约 -219m、经度约 +521m）。
 *
 * 统一策略（用户 2026-12-02 定）：GMS/系统取到定位后**立即转 GCJ-02**，项目内部存储与
 * 计算一律用 GCJ-02；仅 GMS Geofencing 注册那一刻转回 WGS-84（GMS 契约要求 WGS-84）。
 *
 * 算法：标准国测局 GCJ-02 偏移公式（开源通用实现，往返误差 < 0.1m）。
 */
object GeoCoord {
    private const val PI = Math.PI
    private const val A = 6378245.0                 // 克拉索夫斯基椭球长半轴
    private const val EE = 0.00669342162296594323   // 第一偏心率平方

    /** 中国境外不偏移，原样返回（含港澳台按国测局口径同样适用偏移公式）。 */
    private fun outOfChina(lat: Double, lng: Double): Boolean =
        !(lng in 73.66..135.05 && lat in 3.86..53.55)

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }

    // ★ 性能：getLastKnownLocation 返回的是系统缓存点，短时间内不变；carDistance /
    //   distanceOutside / displacement / markPulled 会重复转同一个坐标。用 4 槽位小缓存
    //   避免重复跑三角函数（转换本身很快，但心跳 5min + UI 多处调用，省一点是一点）。
    private data class CacheSlot(val lat: Double, val lng: Double, val gLat: Double, val gLng: Double)
    private val wgsCache = arrayOfNulls<CacheSlot>(4)
    private var cacheCursor = 0

    /** WGS-84 → GCJ-02。中国境外原样返回。带 4 槽位缓存。 */
    @Synchronized
    fun wgs84ToGcj02(lat: Double, lng: Double): Pair<Double, Double> {
        if (outOfChina(lat, lng)) return lat to lng
        // 命中缓存（坐标完全一致，容差 1e-7 度 ≈ 1cm）
        for (s in wgsCache) {
            if (s != null && kotlin.math.abs(s.lat - lat) < 1e-7 && kotlin.math.abs(s.lng - lng) < 1e-7) {
                return s.gLat to s.gLng
            }
        }
        var dLat = transformLat(lng - 105.0, lat - 35.0)
        var dLng = transformLng(lng - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1.0 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = dLat * 180.0 / ((A * (1.0 - EE)) / (magic * sqrtMagic) * PI)
        dLng = dLng * 180.0 / (A / sqrtMagic * cos(radLat) * PI)
        val gLat = lat + dLat
        val gLng = lng + dLng
        // 写入缓存（环形覆盖）
        wgsCache[cacheCursor] = CacheSlot(lat, lng, gLat, gLng)
        cacheCursor = (cacheCursor + 1) % wgsCache.size
        return gLat to gLng
    }

    /**
     * 系统定位（WGS-84）→ GCJ-02 坐标副本，保留 time/provider/精度等元数据。
     * 所有取手机定位的入口在返回前统一调用本函数，确保项目内部一律是 GCJ-02。
     */
    fun asGcj(loc: android.location.Location): android.location.Location {
        val (lat, lng) = wgs84ToGcj02(loc.latitude, loc.longitude)
        val out = android.location.Location(loc)   // 拷贝，保留 time/provider/accuracy
        out.latitude = lat
        out.longitude = lng
        return out
    }

    /**
     * ★ 项目内所有「两点球面直线距离」计算的唯一入口（2026-12-02 收敛）。
     *   原先 WebBridge/GeoFence 共 6 处直接调 Location.distanceBetween，坐标系统一后
     *   全部收敛到此处——以后改距离算法（如换 Vincenty）只动这一处。
     *   前置：传入两端必须同为 GCJ-02（项目内部统一坐标系）；
     *   distanceBetween 数学对坐标系无感，只要两端同系即与官方/腾讯同口径。
     *   @return 距离，单位米。
     */
    fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val res = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lng1, lat2, lng2, res)
        return res[0]
    }

    /**
     * GCJ-02 → WGS-84。GCJ 偏移无解析逆，用迭代逼近（5 次即亚米级，够围栏半径用）。
     * 中国境外原样返回。仅用于 GMS 围栏注册等要求 WGS-84 的接口——极低频。
     */
    fun gcj02ToWgs84(lat: Double, lng: Double): Pair<Double, Double> {
        if (outOfChina(lat, lng)) return lat to lng
        var wLat = lat
        var wLng = lng
        repeat(5) {
            val (gLat, gLng) = wgs84ToGcj02(wLat, wLng)
            wLat += lat - gLat
            wLng += lng - gLng
        }
        return wLat to wLng
    }
}
