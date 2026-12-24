package com.tools.commuterec

/**
 * 地址文案规范化与校验。
 *
 * 为什么需要：
 * OA 打卡页会把定位 JSON 里的 address 作为「考勤地点」上报，并把
 * province/city/district 填进 area1/area2/area3；而这两级的来源是 OA 侧模块
 * 从**地址文案**正则解析出来的（`HookEntry.parseAddrParts`）。地址缺省/市/区时，
 * 上报的行政区就会为空——这是唯一会被看成"不像真机"的形状（真机样本见
 * OA 日志页的考勤地点：都带完整省市区）。
 *
 * 本类的规则与模块侧保持一致：
 *   - 前缀「中国」不参与解析（先剥离）；
 *   - 省/市/区逐级向后推进匹配，避免「湖南省长沙市」被当成市、「长沙市」被当成区。
 */
object AddressUtil {

    private val P_PROV = Regex("([\\u4e00-\\u9fa5]{2,6}?(?:省|自治区|特别行政区))")
    private val P_CITY = Regex("([\\u4e00-\\u9fa5]{2,6}?(?:市|自治州|地区|盟))")
    private val P_DIST = Regex("([\\u4e00-\\u9fa5]{2,6}?(?:区|县|旗))")

    /** 与模块 `stripCountryPrefix` 一致。 */
    private fun stripCountry(s: String): String =
        if (s.startsWith("中国")) s.substring(2) else s

    /** 解析省/市/区；解析不出的层级返回 null。 */
    fun parse(raw: String?): Triple<String?, String?, String?> {
        val s = stripCountry((raw ?: "").trim())
        if (s.isEmpty()) return Triple(null, null, null)
        var from = 0
        var prov: String? = null
        var city: String? = null
        var dist: String? = null
        P_PROV.find(s)?.let { prov = it.groupValues[1]; from = it.range.last + 1 }
        P_CITY.find(s, from)?.let { city = it.groupValues[1]; from = it.range.last + 1 }
        P_DIST.find(s, from)?.let { dist = it.groupValues[1] }
        return Triple(prov, city, dist)
    }

    /**
     * 规范化：去首尾空白；非空且缺「中国」前缀时补上。
     * 用正则/映射修数据时也会走这里，保证现存与新增口径一致。
     */
    fun normalize(raw: String?): String {
        val s = (raw ?: "").trim()
        if (s.isEmpty()) return ""
        return if (s.startsWith("中国")) s else "中国$s"
    }

    /** 缺失的行政层级（"省"/"市"/"区"）；空列表 = 齐全。 */
    fun missing(raw: String?): List<String> {
        val t = parse(normalize(raw))
        val miss = ArrayList<String>(3)
        if (t.first.isNullOrEmpty()) miss.add("省")
        if (t.second.isNullOrEmpty()) miss.add("市")
        if (t.third.isNullOrEmpty()) miss.add("区")
        return miss
    }

    /** 输入提示用的示例（百度真实逆地理的形态）。 */
    const val HINT = "例：中国湖南省长沙市岳麓区银盆岭街道岳华路"
}
