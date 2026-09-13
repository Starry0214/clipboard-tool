package com.tools.commuterec

/**
 * 地点数据模型。
 * @param id 稳定标识
 * @param name 地点名称（用户命名，如"公司"）
 * @param lat 纬度
 * @param lng 经度
 * @param radiusMeters 判定半径（米），默认 500
 * @param coordType 坐标系："bd09"=百度坐标（地图抄的，默认）；"wgs84"=设备 GPS 采集。
 *   OA 打卡页用 bd09，同步围栏时 wgs84 会自动换算（否则偏 600m~1km、可能不进围栏）。
 * @param address 地址文案（可选）。OA 定位模块会把它当作定位地址返回，
 *   并据此解析省/市/区一并回填。留空则按名称自动生成（仅适合湖南长沙本地围栏）。
 *   切到外阜围栏时必须填，例如"中国广东省广州市海珠区广州塔"——
 *   否则会出现「坐标在广州、地址写长沙」的矛盾（页面与上报字段都会露馅）。
 */
data class Place(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val radiusMeters: Int = 500,
    val coordType: String = "bd09",
    val address: String = ""
)

/**
 * 时间窗口（打卡允许时段）。
 * 用"分钟自当日 0 点"表示，避免时区/字符串解析问题。
 * @param id 稳定标识
 * @param label 显示名（如"上午上班"）
 * @param startMin 开始（当日分钟，如 8:30 -> 510）
 * @param endMin 结束（当日分钟，如 9:30 -> 570）
 */
data class TimeSlot(
    val id: String,
    val label: String,
    val startMin: Int,
    val endMin: Int
)

/** 三重判断的最终结果 */
data class CheckResult(
    val isWorkingDay: Boolean = true,
    val inTimeSlot: Boolean = true,
    val inPlace: Boolean = true,
    val reason: String = ""
) {
    val allPassed: Boolean get() = isWorkingDay && inTimeSlot && inPlace
}
