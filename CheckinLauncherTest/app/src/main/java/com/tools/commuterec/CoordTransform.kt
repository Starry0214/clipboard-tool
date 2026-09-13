package com.tools.commuterec

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.PI

/**
 * 坐标系转换（WGS84 ↔ GCJ02 → BD09）。
 *
 * 用途：「获取当前位置」采到的是 WGS84（系统 GPS），而 OA 打卡页围栏使用
 * 百度坐标（bd09ll）。两者在国内相差 600m~1km，直接把 WGS84 喂给 OA 会判定"距离较远"。
 * 因此同步围栏时按坐标来源自动换算。
 */
object CoordTransform {

    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323
    private const val X_PI = PI * 3000.0 / 180.0

    private fun outOfChina(lat: Double, lng: Double): Boolean =
        !(lng in 72.004..137.8347 && lat in 0.8293..55.8271)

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

    /** WGS84 → GCJ02 */
    fun wgs84ToGcj02(lat: Double, lng: Double): DoubleArray {
        if (outOfChina(lat, lng)) return doubleArrayOf(lat, lng)
        var dLat = transformLat(lng - 105.0, lat - 35.0)
        var dLng = transformLng(lng - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * PI)
        dLng = (dLng * 180.0) / (A / sqrtMagic * cos(radLat) * PI)
        return doubleArrayOf(lat + dLat, lng + dLng)
    }

    /** GCJ02 → BD09 */
    fun gcj02ToBd09(lat: Double, lng: Double): DoubleArray {
        val z = sqrt(lng * lng + lat * lat) + 0.00002 * sin(lat * X_PI)
        val theta = kotlin.math.atan2(lat, lng) + 0.000003 * cos(lng * X_PI)
        return doubleArrayOf(z * sin(theta) + 0.006, z * cos(theta) + 0.0065)
    }

    /** WGS84 → BD09（OA 打卡页所用坐标系） */
    fun wgs84ToBd09(lat: Double, lng: Double): DoubleArray {
        val gcj = wgs84ToGcj02(lat, lng)
        return gcj02ToBd09(gcj[0], gcj[1])
    }

    /** 按标记转换：wgs84 源则换算成 bd09；bd09 源原样返回。 */
    fun toBd09(lat: Double, lng: Double, coordType: String): DoubleArray =
        if (coordType.equals("wgs84", ignoreCase = true)) wgs84ToBd09(lat, lng)
        else doubleArrayOf(lat, lng)
}
