package com.tools.commuterec

import java.util.Calendar

/**
 * 三重判断纯逻辑：工作日 + 时间段 + 地点半径。
 * 不依赖 Android 环境，便于单元测试。
 */
object CheckRuleEvaluator {

    /** 判定当前时刻是否在工作日（周一~周五按配置）。未接节假日接口，先按配置星期。 */
    fun isWorkingDay(now: Calendar, workdays: BooleanArray): Boolean {
        // Calendar.DAY_OF_WEEK: 1=周日, 2=周一 ... 7=周六 -> 映射 index 0=周一
        val dow = now.get(Calendar.DAY_OF_WEEK)
        val idx = when (dow) {
            Calendar.MONDAY -> 0
            Calendar.TUESDAY -> 1
            Calendar.WEDNESDAY -> 2
            Calendar.THURSDAY -> 3
            Calendar.FRIDAY -> 4
            Calendar.SATURDAY -> 5
            else -> 6 // SUNDAY
        }
        return workdays[idx]
    }

    /** 当前时刻是否落在任一启用时间窗口内（含边界）。 */
    fun inTimeSlot(now: Calendar, slots: List<TimeSlot>): Boolean {
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return slots.any { nowMin in it.startMin..it.endMin }
    }

    /**
     * 计算两点间距离（米），Haversine 公式。
     */
    fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val earthR = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLng / 2) * Math.sin(dLng / 2)
        val c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
        return earthR * c
    }

    /** 当前位置是否在目标地点 radiusMeters 内。 */
    fun inPlace(lat: Double, lng: Double, place: Place): Boolean =
        distanceMeters(lat, lng, place.lat, place.lng) <= place.radiusMeters

    /**
     * 完整三重判断。任一条不满足即返回失败 + 原因。
     * businessMode=true（商务模式）：跳过地点判断，无需设置地点。
     */
    fun evaluate(
        now: Calendar,
        curLat: Double,
        curLng: Double,
        config: ConfigRepository,
        gpsAvailable: Boolean,
        businessMode: Boolean = config.isBusinessMode()
    ): CheckResult {
        // 1. 地点存在且 GPS 可用（商务模式不要求地点）
        val place = if (businessMode) null else config.getActivePlace()
        if (!businessMode && place == null) {
            return CheckResult(reason = "未配置地点：请先在设置中添加地点并设为生效")
        }
        if (!gpsAvailable) {
            return CheckResult(reason = "定位不可用：请开启 GPS/定位权限后重试")
        }

        // 2. 工作日
        val workday = isWorkingDay(now, config.getWorkdays())
        if (!workday) {
            return CheckResult(isWorkingDay = false, reason = "今天不是工作日，无需提醒")
        }

        // 3. 时间段（仅在确定是工作日后判断）
        val slots = config.getTimeSlots()
        val inSlot = inTimeSlot(now, slots)
        if (!inSlot) {
            val slotDesc = slots.joinToString("、") { it.label + " " + fmt(it.startMin) + "-" + fmt(it.endMin) }
            return CheckResult(
                isWorkingDay = true, inTimeSlot = false,
                reason = "当前不在提醒时段（配置：$slotDesc）"
            )
        }

        // 4. 地点半径（商务模式跳过：时段内定位成功即视为满足）
        if (!businessMode) {
            val inP = inPlace(curLat, curLng, place!!)
            if (!inP) {
                val d = distanceMeters(curLat, curLng, place.lat, place.lng)
                return CheckResult(
                    isWorkingDay = true, inTimeSlot = true, inPlace = false,
                    reason = "不在生效地点「${place.name}」${place.radiusMeters}m 范围内（当前距 ${d.toInt()}m）"
                )
            }
        }

        return CheckResult(reason = if (businessMode) "条件满足（商务模式）" else "条件满足")
    }

    fun fmt(min: Int): String {
        val h = min / 60
        val m = min % 60
        return "%02d:%02d".format(h, m)
    }
}
