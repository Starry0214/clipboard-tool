package com.tools.commuterec

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat

/**
 * 设置页（现代化）：地点列表、时段编辑（Material TimePicker）、工作日选择。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var config: ConfigRepository
    private lateinit var placeContainer: LinearLayout
    private lateinit var slotContainer: LinearLayout
    private lateinit var workdayContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        config = ConfigRepository(this)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        placeContainer = findViewById(R.id.placeContainer)
        slotContainer = findViewById(R.id.slotContainer)
        workdayContainer = findViewById(R.id.workdayContainer)

        findViewById<ExtendedFloatingActionButton>(R.id.fabAddPlace).setOnClickListener {
            startActivity(Intent(this, AddPlaceActivity::class.java))
        }

        // 商务模式开关
        val switchBusiness = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchBusinessMode)
        switchBusiness.isChecked = config.isBusinessMode()
        switchBusiness.setOnCheckedChangeListener { _, checked ->
            config.setBusinessMode(checked)
            toast(if (checked) "已开启商务模式：不判地点，时段内定位成功即触发" else "已关闭商务模式：恢复地点判断")
        }

        renderPlaces()
        renderSlots()
        renderWorkdays()
        renderSlotDone()
        renderRealLocation()

        // 清空触发记录：各时段重新武装，当前时段内可再次自动触发
        findViewById<MaterialButton>(R.id.btnClearSlotDone).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("清空触发记录")
                .setMessage("清除今日各时段的\"已满足\"标记，通勤记录将在当前时段重新定位判断并再次触发。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    config.clearSlotDone()
                    renderSlotDone()
                    toast("已清空触发记录，本时段可重新触发")
                }
                .show()
        }
    }

    // ---------- 触发记录摘要 ----------
    private fun renderSlotDone() {
        val tv = findViewById<TextView>(R.id.slotDoneSummary)
        val map = config.getSlotDoneSummary()
        val labelById = config.getTimeSlots().associate { it.id to it.label }
        if (map.isEmpty()) {
            tv.text = "今日暂无触发记录"
        } else {
            tv.text = map.entries.joinToString("；") { "${labelById[it.key] ?: it.key}（${it.value}）" } +
                " · 已触发时段当天不再重复"
        }
    }

    override fun onResume() {
        super.onResume()
        renderPlaces()   // 从新增页返回刷新
        renderSlotDone()
        renderRealLocation()
    }

    // ---------- 定位跟随（真实定位 / 生效地点） ----------
    private fun renderRealLocation() {
        val sw = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchRealLocation)
        val desc = findViewById<TextView>(R.id.realLocationDesc)
        val on = config.isRealLocation()
        // 回填开关状态时先摘掉监听，避免误触发一次写入与 toast
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = on
        sw.setOnCheckedChangeListener { _, checked ->
            config.setRealLocation(checked)
            renderRealLocation()
            toast(if (checked) "已改为「使用手机自身定位」" else "已改为「按生效地点定位」")
        }
        val place = config.getActivePlace()
        desc.text = if (on) {
            "开启中：跟随手机当前位置 · 约 3 秒生效"
        } else {
            "关闭时按「生效地点」定位" + (place?.let { "（${it.name}）" } ?: "（未设置地点）")
        }
    }

    // ---------- 地点 ----------
    private fun renderPlaces() {
        placeContainer.removeAllViews()
        val places = config.getPlaces()
        val activeId = config.getActivePlaceId()
        if (places.isEmpty()) {
            val tv = TextView(this).apply {
                text = "暂无地点，点右下角「新增地点」添加"
                setTextColor(0xFF9CA3AF.toInt())
                textSize = 14f
                setPadding(12, 24, 12, 24)
            }
            placeContainer.addView(tv)
            return
        }
        places.forEachIndexed { idx, p ->
            val row = LayoutInflater.from(this).inflate(R.layout.item_place, placeContainer, false)
            val isActive = p.id == activeId
            row.findViewById<TextView>(R.id.placeName).text =
                p.name + if (isActive) "  ·生效中" else ""
            row.findViewById<TextView>(R.id.placeCoord).text =
                "${"%.5f".format(p.lat)}, ${"%.5f".format(p.lng)} · ${p.radiusMeters}m"
            row.findViewById<ImageView>(R.id.placeIcon).setColorFilter(
                getColor(if (isActive) R.color.primary else R.color.text_sub)
            )
            // 点击设为生效
            row.setOnClickListener {
                config.setActivePlaceId(p.id)
                renderPlaces()
            }
            // 删除
            row.findViewById<ImageButton>(R.id.btnDelete).setOnClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle("删除地点")
                    .setMessage("确定删除「${p.name}」？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        config.removePlace(p.id)
                        renderPlaces()
                    }
                    .show()
            }
            placeContainer.addView(row)
            if (idx < places.size - 1) {
                val div = android.view.View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
                    setBackgroundColor(0xFFF3F4F6.toInt())
                }
                placeContainer.addView(div)
            }
        }
    }

    // ---------- 时段 ----------
    private fun renderSlots() {
        slotContainer.removeAllViews()
        config.getTimeSlots().forEach { slot ->
            val card = LayoutInflater.from(this).inflate(R.layout.item_slot, slotContainer, false)
            card.findViewById<TextView>(R.id.slotLabel).text = slot.label
            val btnStart = card.findViewById<MaterialButton>(R.id.btnStart)
            val btnEnd = card.findViewById<MaterialButton>(R.id.btnEnd)
            btnStart.text = CheckRuleEvaluator.fmt(slot.startMin)
            btnEnd.text = CheckRuleEvaluator.fmt(slot.endMin)
            btnStart.setOnClickListener { pickTime(slot, true) }
            btnEnd.setOnClickListener { pickTime(slot, false) }
            slotContainer.addView(card)
        }
    }

    private fun pickTime(slot: TimeSlot, isStart: Boolean) {
        val cur = if (isStart) slot.startMin else slot.endMin
        val picker = MaterialTimePicker.Builder()
            .setTimeFormat(TimeFormat.CLOCK_24H)
            .setHour(cur / 60)
            .setMinute(cur % 60)
            .setTitleText("${slot.label} ${if (isStart) "开始" else "结束"}时间")
            .build()
        picker.addOnPositiveButtonClickListener {
            val newMin = picker.hour * 60 + picker.minute
            val updated = config.getTimeSlots().map {
                if (it.id == slot.id) {
                    if (isStart) it.copy(startMin = newMin) else it.copy(endMin = newMin)
                } else it
            }
            config.saveTimeSlots(updated)
            renderSlots()
        }
        picker.show(supportFragmentManager, "time_picker")
    }

    // ---------- 工作日 ----------
    private fun renderWorkdays() {
        workdayContainer.removeAllViews()
        val bits = config.getWorkdays()
        val names = listOf("一", "二", "三", "四", "五", "六", "日")
        names.forEachIndexed { i, name ->
            val tv = TextView(this).apply {
                text = "周$name"
                textSize = 14f
                gravity = android.view.Gravity.CENTER
                isClickable = true
                isFocusable = true
                setBackgroundResource(
                    if (bits[i]) R.drawable.bg_workday_selected else R.drawable.bg_workday_unselected
                )
                setTextColor(
                    getColor(if (bits[i]) R.color.on_primary_container else R.color.text_sub)
                )
                val lp = LinearLayout.LayoutParams(0, dp(40), 1f)
                lp.setMargins(dp(3), 0, dp(3), 0)
                layoutParams = lp
            }
            tv.setOnClickListener {
                val cur = config.getWorkdays()
                cur[i] = !cur[i]
                config.saveWorkdays(cur)
                renderWorkdays()
            }
            workdayContainer.addView(tv)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
