package com.tools.commuterec

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import java.util.Calendar
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 通勤记录主界面（现代化 Material 3）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var config: ConfigRepository
    private lateinit var locationHelper: LocationHelper

    private lateinit var resultCard: MaterialCardView
    private lateinit var statusIcon: ImageView
    private lateinit var statusTitle: TextView
    private lateinit var statusDesc: TextView
    private lateinit var configSummary: LinearLayout
    private lateinit var btnCheck: MaterialButton
    private var countdownValue: TextView? = null
    private var countdownSub: TextView? = null

    /** 每秒刷新「下次定位」倒计时行。 */
    private fun renderCountdown() {
        val tv = countdownValue ?: return
        val sub = countdownSub ?: return
        val next = CommuteService.nextFixAt
        if (next <= 0L) {
            tv.text = "—"
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_sub))
        } else {
            val remainSec = ((next - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            tv.text = if (remainSec == 0L) "定位中…" else "${remainSec}s"
            tv.setTextColor(ContextCompat.getColor(this, R.color.primary))
        }
        sub.text = CommuteService.statusText
        sub.visibility = View.VISIBLE
    }

    /** 手动检查进行中标志：期间暂停定时刷新，避免 UI 互相覆盖 */
    @Volatile private var manualChecking = false

    /** 倒计时每秒 tick + 服务状态广播接收器 */
    private val tickHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            renderCountdown()
            tickHandler.postDelayed(this, 1_000L)
        }
    }
    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CommuteService.ACTION_STATUS_CHANGED) renderCountdown()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        config = ConfigRepository(this)
        // 一次性数据修复：老地点地址文案补齐省/市/区（只跑一次，见 ConfigRepository）
        config.applyAddressFixOnce()
        locationHelper = LocationHelper(this)

        resultCard = findViewById(R.id.resultCard)
        statusIcon = findViewById(R.id.statusIcon)
        statusTitle = findViewById(R.id.statusTitle)
        statusDesc = findViewById(R.id.statusDesc)
        configSummary = findViewById(R.id.configSummary)
        btnCheck = findViewById(R.id.btnCheck)

        btnCheck.setOnClickListener { doCheck() }
        findViewById<MaterialButton>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btnAccessibility).setOnClickListener {
            if (TriggerAccessibilityService.isConnected()) {
                toast("无障碍服务已开启，拉起后将自动跳转")
            } else {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        // 打开 App 即启动前台监控服务（退后台/锁屏持续运行）
        CommuteService.start(this)

        handleTestEntry(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTestEntry(intent)
    }

    /**
     * 测试入口：adb shell am start -n .../.MainActivity --es test autoenter
     * 直接走「拉起OA→无障碍自动进打卡页」全链路（绕过时段判断，供调试）。
     *
     * 另支持 --es test mockgps [--es lat ..] [--es lng ..] [--ef radius ..] [--ez off true]
     * 启停系统级 Mock GPS 注入（需先经 adb 将本应用注册为模拟位置应用）。
     */
    private fun handleTestEntry(intent: Intent?) {
        when (intent?.getStringExtra("test")) {
            "autoenter" -> btnCheck.postDelayed({
                val ok = OaLauncher.launchOa(this)
                toast(if (ok) "[测试] 已拉起应用并请求自动跳转" else "[测试] 拉起失败")
            }, 500L)
            "mockgps" -> {
                val si = Intent(this, MockGpsService::class.java)
                if (intent.getBooleanExtra("off", false)) {
                    si.putExtra("off", true)
                    ContextCompat.startForegroundService(this, si)
                    toast("[测试] Mock GPS 已停止")
                } else {
                    intent.getStringExtra("lat")?.let { si.putExtra("lat", it) }
                    intent.getStringExtra("lng")?.let { si.putExtra("lng", it) }
                    if (intent.hasExtra("radius")) si.putExtra("radius", intent.getFloatExtra("radius", 5f))
                    ContextCompat.startForegroundService(this, si)
                    toast("[测试] Mock GPS 已启动（见常驻通知状态）")
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderConfigSummary()
        val filter = IntentFilter(CommuteService.ACTION_STATUS_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
        tickHandler.removeCallbacks(tickRunnable)
        tickHandler.post(tickRunnable)
        if (!locationHelper.hasLocationPermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOCATION
            )
        }
        if (Build.VERSION.SDK_INT >= 33 && !hasNotifyPermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATION
            )
        }
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) { }
        tickHandler.removeCallbacks(tickRunnable)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) renderConfigSummary()
    }

    private fun hasNotifyPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    /** 渲染配置摘要卡片 */
    private fun renderConfigSummary() {
        configSummary.removeAllViews()

        // 倒计时行（每秒由 tickRunnable 刷新，不进 removeAllViews 循环）
        val cdRow = layoutInflater.inflate(R.layout.item_summary_row, configSummary, false)
        cdRow.findViewById<TextView>(R.id.rowLabel).text = "下次定位"
        countdownValue = cdRow.findViewById(R.id.rowValue)
        countdownSub = cdRow.findViewById(R.id.rowSub)
        configSummary.addView(cdRow)

        val place = config.getActivePlace()
        val slots = config.getTimeSlots()
        val workdays = config.getWorkdays()
        val workdayNames = listOf("一", "二", "三", "四", "五", "六", "日")
            .filterIndexed { i, _ -> workdays[i] }

        val business = config.isBusinessMode()
        if (business) {
            addSummaryRow("模式", "商务模式", "不判地点，时段内定位成功即触发")
        }
        addSummaryRow("生效地点", if (business) "—（商务模式不判地点）" else (place?.name ?: "未设置"),
            if (!business && place != null) "${"%.5f".format(place.lat)}, ${"%.5f".format(place.lng)} · 半径${place.radiusMeters}m"
            else if (!business) "请先添加地点" else "")
        val realLoc = config.isRealLocation()
        addSummaryRow("定位", if (realLoc) "手机本机" else "记录点",
            if (realLoc) "跟随手机当前位置" else "跟随生效地点")
        addSummaryRow("提醒时段", slots.joinToString("、") { it.label },
            slots.joinToString("、") { "${CheckRuleEvaluator.fmt(it.startMin)}-${CheckRuleEvaluator.fmt(it.endMin)}" })
        addSummaryRow("工作日", "周${workdayNames.joinToString("/")}", "")
    }

    private fun addSummaryRow(label: String, value: String, sub: String) {
        val row = layoutInflater.inflate(R.layout.item_summary_row, configSummary, false)
        row.findViewById<TextView>(R.id.rowLabel).text = label
        row.findViewById<TextView>(R.id.rowValue).text = value
        val subView = row.findViewById<TextView>(R.id.rowSub)
        if (sub.isNotEmpty()) { subView.text = sub; subView.visibility = View.VISIBLE }
        else subView.visibility = View.GONE
        configSummary.addView(row)
    }

    /** 结果状态卡显示 */
    private fun showResult(passed: Boolean, title: String, desc: String) {
        if (passed) {
            statusIcon.setImageResource(R.drawable.ic_check_circle)
            statusIcon.setColorFilter(ContextCompat.getColor(this, R.color.success))
            statusTitle.setTextColor(ContextCompat.getColor(this, R.color.success))
            statusTitle.text = title
        } else {
            statusIcon.setImageResource(R.drawable.ic_info)
            statusIcon.setColorFilter(ContextCompat.getColor(this, R.color.error))
            statusTitle.setTextColor(ContextCompat.getColor(this, R.color.error))
            statusTitle.text = title
        }
        statusDesc.text = desc
    }

    private fun doCheck() {
        if (!locationHelper.hasLocationPermission()) {
            toast("需要定位权限")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
            return
        }
        if (!locationHelper.isLocationAvailable()) {
            showResult(false, "定位不可用", "请开启系统定位（GPS/网络）后重试")
            return
        }
        btnCheck.isEnabled = false
        btnCheck.text = "定位中…"
        manualChecking = true
        // 立即给反馈：状态卡显示定位中
        statusIcon.setImageResource(R.drawable.ic_location)
        statusIcon.setColorFilter(ContextCompat.getColor(this, R.color.primary))
        statusTitle.setTextColor(ContextCompat.getColor(this, R.color.text_main))
        statusTitle.text = "正在定位…"
        statusDesc.text = "正在获取当前实时位置（约需几秒）…"
        toast("正在定位，请稍候…")
        // 点击检查 = 先拿缓存（室内秒回），没有缓存才主动定位（后台协程，不阻塞 UI）
        lifecycleScope.launch {
            val loc = withContext(Dispatchers.IO) {
                locationHelper.getLastLocation() ?: locationHelper.getFreshLocation(10_000L)
            }
            btnCheck.isEnabled = true
            btnCheck.text = "检查并前往"
            manualChecking = false

            if (loc == null) {
                showResult(false, "暂时无法定位", "当前环境收不到定位信号（室内/无GPS），请到开阔处或开启网络定位后重试。")
                toast("定位失败：未获取到当前位置")
                return@launch
            }
            toast("定位成功：${"%.4f".format(loc.latitude)}, ${"%.4f".format(loc.longitude)}")

            val now = Calendar.getInstance()
            val result = CheckRuleEvaluator.evaluate(now, loc.latitude, loc.longitude, config, true)

            // 定位成功后展示距生效地点距离（商务模式不判地点，只显示坐标）
            val place = config.getActivePlace()
            val distText = if (!config.isBusinessMode() && place != null) {
                val d = CheckRuleEvaluator.distanceMeters(loc.latitude, loc.longitude, place.lat, place.lng)
                "距「${place.name}」" + (if (d >= 1000) "%.1fkm".format(d / 1000) else "${d.toInt()}m") +
                    "（达标半径${place.radiusMeters}m）"
            } else ""

            if (result.allPassed) {
                val oaOk = OaLauncher.launchOa(this@MainActivity)
                showResult(true, "条件满足，已拉起办公应用",
                    "位置：${"%.5f".format(loc.latitude)}, ${"%.5f".format(loc.longitude)}" +
                        (if (distText.isNotEmpty()) "\n$distText" else "") +
                        "\n请在办公应用中处理" +
                        if (!oaOk) "\n⚠ OA拉起失败（是否未安装？）" else "")
                toast(if (oaOk) "已拉起办公应用" else "拉起失败")
            } else {
                showResult(false, result.reason,
                    "当前位置：${"%.5f".format(loc.latitude)}, ${"%.5f".format(loc.longitude)}" +
                        (if (distText.isNotEmpty()) "\n$distText" else ""))
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_LOCATION = 100
        private const val REQ_NOTIFICATION = 102
    }
}
