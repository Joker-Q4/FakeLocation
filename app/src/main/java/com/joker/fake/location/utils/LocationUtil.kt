package com.joker.fake.location.utils

import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 坐标工具：GCJ-02 / WGS-84 / BD-09 互转，以及「定位点半径 N 米圆内」随机取点
 *
 * @author Joker
 * @since 2025-07-12
 */
object LocationUtil {

    /** 地球平均半径（米），与系统定位换算保持一致 */
    private const val EARTH_RADIUS_M = 6371000.0

    /**
     * 1 度对应的米数：`π/180 × R` ≈ 111194.93。
     *
     * 不用常见的 111000 近似 —— 那会让「半径 10 米」的取样实际偏出约 0.18%（实测最大 10.0175 米），
     * 与「圆内取点、距离不超过 10 米」的承诺不符。
     */
    private val METERS_PER_DEGREE = Math.toRadians(1.0) * EARTH_RADIUS_M

    /** GCJ-02 变换公式里的圆周率常量；保留长精度是为了与公开的标准实现逐位对齐 */
    @JvmField
    var pi = 3.141592653589793

    /** π × 3000 / 180：BD-09 换算里的角度修正系数 */
    @JvmField
    var x_pi = 3.141592653589793 * 3000.0 / 180.0

    /** 克拉索夫斯基椭球长半轴（米），GCJ-02 偏移量换算用 */
    @JvmField
    var a = 6378245.0

    /** 克拉索夫斯基椭球第一偏心率的平方，GCJ-02 偏移量换算用 */
    @JvmField
    var ee = 0.006693421622965943

    private val RANDOM = Random()

    /**
     * 在 base 点**半径 radiusMeters 的圆内**取一个随机点（GCJ-02），按面积均匀分布。
     *
     * 旧实现是纬度、经度各自独立抖 ±10 米 —— 落点其实是一个**正方形**，四角离定位点
     * ≈14.1 米，与「半径 10 米内」不符，而且会在角上堆积。这里改成极坐标取点：
     * 半径取 `R * sqrt(random())` 才能保证圆内**按面积**均匀（直接取 R*random 会往圆心堆），
     * 方位角取 `2π * random()`。
     *
     * @param baseLat       定位点纬度（GCJ-02）
     * @param baseLng       定位点经度（GCJ-02）
     * @param radiusMeters  最大偏移半径（米）
     * @return `[latitude, longitude]`，与定位点的地面距离不超过 radiusMeters
     */
    @JvmStatic
    fun randomPointWithin(baseLat: Double, baseLng: Double, radiusMeters: Double): DoubleArray {
        val radius = radiusMeters * sqrt(RANDOM.nextDouble())
        val theta = RANDOM.nextDouble() * 2 * Math.PI

        val dLat = radius * cos(theta) / METERS_PER_DEGREE
        val cosLat = cos(Math.toRadians(baseLat))
        // 高纬地区 cos→0，1 度经度的米数趋近 0：直接不横向偏移，避免算出 Infinity/NaN
        val dLng = if (abs(cosLat) < 0.01) {
            0.0
        } else {
            radius * sin(theta) / (METERS_PER_DEGREE * cosLat)
        }

        return doubleArrayOf(baseLat + dLat, baseLng + dLng)
    }

    /**
     * GCJ-02 纬度偏移量的多项式部分（标准算法，未做椭球换算）
     *
     * @param x 经度减去 105.0 之后的差值（度）
     * @param y 纬度减去 35.0 之后的差值（度）
     * @return 原始偏移量（分/度量级），还要除以 `(a * (1 - ee)) / (magic * sqrtMagic)` 再乘 180 才换算成度
     */
    @JvmStatic
    fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y +
                0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * pi) + 20.0 * sin(2.0 * x * pi)) * 2.0 / 3.0
        ret += (20.0 * sin(y * pi) + 40.0 * sin(y / 3.0 * pi)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * pi) + 320 * sin(y * pi / 30.0)) * 2.0 / 3.0
        return ret
    }

    /**
     * GCJ-02 经度偏移量的多项式部分（标准算法，未做椭球换算）
     *
     * @param x 经度减去 105.0 之后的差值（度）
     * @param y 纬度减去 35.0 之后的差值（度）
     * @return 原始偏移量（分/度量级），还要除以 `a / sqrtMagic * cos(radLat)` 再乘 180 才换算成度
     */
    @JvmStatic
    fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * pi) + 20.0 * sin(2.0 * x * pi)) * 2.0 / 3.0
        ret += (20.0 * sin(x * pi) + 40.0 * sin(x / 3.0 * pi)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * pi) + 300.0 * sin(x / 30.0 * pi)) * 2.0 / 3.0
        return ret
    }

    /**
     * 把 WGS-84 坐标叠加 GCJ-02 偏移，返回 GCJ-02
     *
     * @param lat WGS-84 纬度
     * @param lon WGS-84 经度
     * @return `[lat, lon]` 为 GCJ-02 坐标；境外坐标原样返回
     */
    @JvmStatic
    fun transform(lat: Double, lon: Double): DoubleArray {
        if (outOfChina(lat, lon)) {
            return doubleArrayOf(lat, lon)
        }
        var dLat = transformLat(lon - 105.0, lat - 35.0)
        var dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * pi
        var magic = sin(radLat)
        magic = 1 - ee * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((a * (1 - ee)) / (magic * sqrtMagic) * pi)
        dLon = (dLon * 180.0) / (a / sqrtMagic * cos(radLat) * pi)
        val mgLat = lat + dLat
        val mgLon = lon + dLon
        return doubleArrayOf(mgLat, mgLon)
    }

    /**
     * 判断坐标是否在中国境外（境外不做 GCJ-02 偏移）
     *
     * @param lat 纬度
     * @param lon 经度
     * @return true 表示落在偏移范围之外，调用方应原样返回输入坐标
     */
    @JvmStatic
    fun outOfChina(lat: Double, lon: Double): Boolean {
        return lon !in 72.004..137.8347 || lat !in 0.8293..55.8271
    }

    /**
     * WGS-84 → GCJ-02（“火星坐标系”）
     *
     * 即 World Geodetic System 1984 ==> Mars Geodetic System。
     * 国内地图 SDK（高德 / 腾讯）展示的都是这一套坐标。
     *
     * @param lat WGS-84 纬度
     * @param lon WGS-84 经度
     * @return `[gcjLat, gcjLng]`；境外坐标原样返回
     */
    @JvmStatic
    fun gps84_To_Gcj02(lat: Double, lon: Double): DoubleArray {
        if (outOfChina(lat, lon)) {
            return doubleArrayOf(lat, lon)
        }
        var dLat = transformLat(lon - 105.0, lat - 35.0)
        var dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * pi
        var magic = sin(radLat)
        magic = 1 - ee * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((a * (1 - ee)) / (magic * sqrtMagic) * pi)
        dLon = (dLon * 180.0) / (a / sqrtMagic * cos(radLat) * pi)
        val mgLat = lat + dLat
        val mgLon = lon + dLon
        return doubleArrayOf(mgLat, mgLon)
    }

    /**
     * GCJ-02 → WGS-84（一阶近似反算）
     *
     * 正向变换没有解析逆，这里用「把输入当 WGS-84 再叠加一次偏移，然后按 2 倍原值反推」：
     * `wgs ≈ 2 * gcj - transform(gcj)`。误差在亚米级，模拟定位足够用。
     *
     * @param lat GCJ-02 纬度
     * @param lon GCJ-02 经度
     * @return `[wgsLat, wgsLng]`；境外坐标原样返回
     */
    @JvmStatic
    fun gcj02_To_Gps84(lat: Double, lon: Double): DoubleArray {
        val gps = transform(lat, lon)
        val longitude = lon * 2 - gps[1]
        val latitude = lat * 2 - gps[0]
        return doubleArrayOf(latitude, longitude)
    }

    /**
     * GCJ-02 → BD-09（百度坐标系）
     *
     * @param lat GCJ-02 纬度
     * @param lon GCJ-02 经度
     * @return `[bdLat, bdLng]`
     */
    @JvmStatic
    fun gcj02_To_Bd09(lat: Double, lon: Double): DoubleArray {
        val z = sqrt(lon * lon + lat * lat) + 0.00002 * sin(lat * x_pi)
        val theta = atan2(lat, lon) + 0.000003 * cos(lon * x_pi)
        val tempLon = z * cos(theta) + 0.0065
        val tempLat = z * sin(theta) + 0.006
        return doubleArrayOf(tempLat, tempLon)
    }

    /**
     * BD-09（百度坐标系）→ GCJ-02
     *
     * @param lat BD-09 纬度
     * @param lon BD-09 经度
     * @return `[gcjLat, gcjLng]`
     */
    @JvmStatic
    fun bd09_To_Gcj02(lat: Double, lon: Double): DoubleArray {
        val x = lon - 0.0065
        val y = lat - 0.006
        val z = sqrt(x * x + y * y) - 0.00002 * sin(y * x_pi)
        val theta = atan2(y, x) - 0.000003 * cos(x * x_pi)
        val tempLon = z * cos(theta)
        val tempLat = z * sin(theta)
        return doubleArrayOf(tempLat, tempLon)
    }

    /**
     * WGS-84 → BD-09（先转 GCJ-02，再转百度坐标系）
     *
     * @param lat WGS-84 纬度
     * @param lon WGS-84 经度
     * @return `[bdLat, bdLng]`
     */
    @JvmStatic
    fun gps84_To_bd09(lat: Double, lon: Double): DoubleArray {
        val gcj02 = gps84_To_Gcj02(lat, lon)
        return gcj02_To_Bd09(gcj02[0], gcj02[1])
    }

    /**
     * BD-09 → WGS-84（结果保留 6 位小数，约 0.11 米精度）
     *
     * @param lat BD-09 纬度
     * @param lon BD-09 经度
     * @return `[wgsLat, wgsLng]`
     */
    @JvmStatic
    fun bd09_To_gps84(lat: Double, lon: Double): DoubleArray {
        val gcj02 = bd09_To_Gcj02(lat, lon)
        val gps84 = gcj02_To_Gps84(gcj02[0], gcj02[1])
        // 保留小数点后六位
        gps84[0] = retain6(gps84[0])
        gps84[1] = retain6(gps84[1])
        return gps84
    }

    /**
     * 保留小数点后六位（约 0.11 米精度）
     *
     * @param num 原始数值
     * @return 四舍五入到 6 位小数后的值
     */
    private fun retain6(num: Double): Double {
        // 必须指定 Locale.US：某些语言的十进制分隔符是逗号，
        // String.format("%.6f") 会产出 "39,915000"，随后 toDouble() 直接抛 NumberFormatException
        return String.format(Locale.US, "%.6f", num).toDouble()
    }
}
