package com.tools.commuterec

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置存储：多地点、生效地点、时间窗口、工作日。
 * 用 SharedPreferences + JSON 序列化（避免引入额外序列化库）。
 */
class ConfigRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("commute_config", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_PLACES = "places"
        private const val KEY_ACTIVE_PLACE_ID = "active_place_id"
        private const val KEY_TIME_SLOTS = "time_slots"
        private const val KEY_WORKDAYS = "workdays"   // 如 "1,2,3,4,5"（1=周一..7=周日）
        private const val KEY_SLOT_DONE = "slot_done"                   // JSON: {slotId: "YYYY-MM-DD"} 每时段成功判定日
        private const val KEY_BUSINESS_MODE = "business_mode"           // 商务模式：不判地点，时段内定位成功即触发
        private const val KEY_REAL_LOCATION = "real_location"           // 定位跟随：true=用手机自身定位，false=按生效地点
        private const val KEY_ADDR_FIX_V1 = "addr_fix_v1"               // 一次性数据修复标记（地址文案补齐，2026-09-20）
        private const val DEFAULT_WORKDAYS = "1,2,3,4,5"

        fun minutesOf(hour: Int, minute: Int): Int = hour * 60 + minute

        fun defaultTimeSlots(): List<TimeSlot> = listOf(
            TimeSlot("morning", "早上上班", minutesOf(7, 0), minutesOf(9, 0)),
            TimeSlot("evening", "晚上下班", minutesOf(18, 0), minutesOf(20, 0))
        )
    }

    // ---------- 地点 ----------

    fun getPlaces(): List<Place> {
        val raw = prefs.getString(KEY_PLACES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                Place(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    lat = o.getDouble("lat"),
                    lng = o.getDouble("lng"),
                    radiusMeters = o.optInt("radiusMeters", 500),
                    coordType = o.optString("coordType", "bd09"),
                    address = o.optString("address", "")
                )
            }
        } catch (e: Exception) { emptyList() }
    }

    fun savePlaces(places: List<Place>) {
        val arr = JSONArray()
        places.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("lat", p.lat)
                    put("lng", p.lng)
                    put("radiusMeters", p.radiusMeters)
                    put("coordType", p.coordType)
                    put("address", p.address)
                }
            )
        }
        prefs.edit().putString(KEY_PLACES, arr.toString()).apply()
    }

    fun addPlace(p: Place) {
        val list = getPlaces().toMutableList()
        if (list.none { it.id == p.id }) {
            list.add(p)
            savePlaces(list)
            // 第一个地点自动设为生效
            if (getActivePlaceId().isNullOrEmpty()) setActivePlaceId(p.id)
        }
    }

    fun removePlace(id: String) {
        savePlaces(getPlaces().filter { it.id != id })
        if (getActivePlaceId() == id) setActivePlaceId(getPlaces().firstOrNull()?.id)
    }

    fun getActivePlaceId(): String? = prefs.getString(KEY_ACTIVE_PLACE_ID, null)

    fun setActivePlaceId(id: String?) {
        prefs.edit().putString(KEY_ACTIVE_PLACE_ID, id).apply()
    }

    fun getActivePlace(): Place? =
        getPlaces().firstOrNull { it.id == getActivePlaceId() } ?: getPlaces().firstOrNull()

    // ---------- 时间窗口 ----------

    fun getTimeSlots(): List<TimeSlot> {
        val raw = prefs.getString(KEY_TIME_SLOTS, null) ?: return defaultTimeSlots()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                TimeSlot(
                    id = o.getString("id"),
                    label = o.getString("label"),
                    startMin = o.getInt("startMin"),
                    endMin = o.getInt("endMin")
                )
            }
        } catch (e: Exception) { defaultTimeSlots() }
    }

    fun saveTimeSlots(slots: List<TimeSlot>) {
        val arr = JSONArray()
        slots.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("label", s.label)
                    put("startMin", s.startMin)
                    put("endMin", s.endMin)
                }
            )
        }
        prefs.edit().putString(KEY_TIME_SLOTS, arr.toString()).apply()
    }

    // ---------- 工作日 ----------

    /** 商务模式：开启后不判断地点，工作日+时段内定位成功即触发打卡流程。 */
    fun isBusinessMode(): Boolean = prefs.getBoolean(KEY_BUSINESS_MODE, false)

    fun setBusinessMode(on: Boolean) {
        prefs.edit().putBoolean(KEY_BUSINESS_MODE, on).apply()
    }

    // ---------- 定位跟随（真实定位 / 生效地点） ----------

    /**
     * true = 使用手机自身定位（不改写），false = 按生效地点定位。
     * 由 FenceProvider 的 real 列暴露给 OA 定位模块，模块每 3 秒读一次。
     */
    fun isRealLocation(): Boolean = prefs.getBoolean(KEY_REAL_LOCATION, false)

    fun setRealLocation(on: Boolean) {
        prefs.edit().putBoolean(KEY_REAL_LOCATION, on).apply()
    }

    // ---------- 一次性数据修复：地址文案补齐（2026-09-20） ----------

    /**
     * 老地点地址文案有 4 条解析不出完整省/市/区（地址为空或只写了区/地点名），
     * 会让上报的 area1/area2/area3 为空——这是唯一"不像真机"的形状。
     *
     * 值来源（不是我编的）：
     *   - 长沙交易中心一带：今天实机抓到的百度原文 `中国湖南省长沙市岳麓区银盆岭街道岳华路`；
     *   - 省交易中心一带：OA 日志页 2026-05-06 真实考勤地点原文 `中国湖南省长沙市雨花区同升街道万家丽南路辅路`；
     *   - 其余按各地址自身已有的区/街道，补「中国+省+市」。
     * 只跑一次（KEY_ADDR_FIX_V1），其余地点按 [AddressUtil.normalize] 统一补前缀。
     */
    fun applyAddressFixOnce() {
        if (prefs.getBoolean(KEY_ADDR_FIX_V1, false)) return
        val fix = mapOf(
            // 湖南省公共资源交易中心（雨花区万家丽南路）：取 OA 日志页真实考勤地点原文
            "p1789055791973" to "中国湖南省长沙市雨花区同升街道万家丽南路辅路",
            // 湖南省长沙市公共资源交易中心：取今日实机抓到的百度逆地理原文（同片区）
            "p1789056102674" to "中国湖南省长沙市岳麓区银盆岭街道岳华路",
            // 长沙市公共资源交易中心（生效中）：仅补「中国」前缀，保留用户写的门牌
            "p1789091618813" to "中国湖南省长沙市岳麓区岳华路279",
            // 湖南省公共资源交易中心（用户已写全 省市区）：仅补前缀
            "p1789279355140" to "中国湖南省长沙市雨花区万家丽南路29号",
            // 长沙市公共资源交易中心：补「湖南省长沙市」
            "p1789312979083" to "中国湖南省长沙市岳麓区观沙岭街道杜鹃路139号",
            // 长沙市公共资源交易中心：原地址写成了地点名 → 同场馆规范地址
            "p1789433774317" to "中国湖南省长沙市岳麓区岳华路279"
        )
        val places = getPlaces().map { p ->
            val handled = fix[p.id]
            p.copy(address = handled ?: AddressUtil.normalize(p.address))
        }
        savePlaces(places)
        prefs.edit().putBoolean(KEY_ADDR_FIX_V1, true).apply()
    }

    // ---------- 工作日（下） ----------

    /** 返回周一..周日 bool 数组（index 0=周一） */
    fun getWorkdays(): BooleanArray {
        val raw = prefs.getString(KEY_WORKDAYS, DEFAULT_WORKDAYS) ?: DEFAULT_WORKDAYS
        val set = raw.split(",").mapNotNull { it.toIntOrNull() }.toSet()
        return BooleanArray(7) { (it + 1) in set }  // it+1: 1=周一
    }

    fun saveWorkdays(bits: BooleanArray) {
        val list = mutableListOf<String>()
        for (i in bits.indices) if (bits[i]) list.add((i + 1).toString())
        prefs.edit().putString(KEY_WORKDAYS, if (list.isEmpty()) "" else list.joinToString(",")).apply()
    }

    // ---------- 每时段"今日已满足"标记（整天多时段各自一次） ----------

    /** 记录某时段今天已成功判定入圈。用日期字符串逐字存储，跨天自动失效。 */
    fun setSlotDone(slotId: String, dateStr: String) {
        val map = getSlotDoneMap().toMutableMap()
        map[slotId] = dateStr
        prefs.edit().putString(KEY_SLOT_DONE, JSONObject(map as Map<*, *>).toString()).apply()
    }

    /** 该时段今天是否已满足（比较存储的日期是否等于今天）。 */
    fun isSlotDoneToday(slotId: String, dateStr: String): Boolean =
        getSlotDoneMap()[slotId] == dateStr

    /** 清空全部触发记录：各时段重新武装，本时段内可再次触发。 */
    fun clearSlotDone() {
        prefs.edit().remove(KEY_SLOT_DONE).apply()
    }

    /** 读取全部时段标记：slotId -> "YYYY-MM-DD"（供 UI 展示摘要） */
    fun getSlotDoneSummary(): Map<String, String> = getSlotDoneMap()

    private fun getSlotDoneMap(): Map<String, String> {
        val raw = prefs.getString(KEY_SLOT_DONE, null) ?: return emptyMap()
        return try {
            val o = JSONObject(raw)
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (e: Exception) { emptyMap() }
    }
}
