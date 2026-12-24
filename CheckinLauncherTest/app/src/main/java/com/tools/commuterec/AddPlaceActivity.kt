package com.tools.commuterec

import android.Manifest
import android.content.Intent
import android.location.Location
import android.os.Bundle
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 新增地点独立页：支持「获取当前位置」自动填入，或手动填写坐标。
 */
class AddPlaceActivity : AppCompatActivity() {

    private lateinit var config: ConfigRepository
    private lateinit var locationHelper: LocationHelper

    private lateinit var currentLocText: TextView
    private lateinit var editName: TextInputEditText
    private lateinit var editLat: TextInputEditText
    private lateinit var editLng: TextInputEditText
    private lateinit var editRadius: TextInputEditText
    private lateinit var editAddr: TextInputEditText

    private var pendingLocation: Location? = null

    /** 坐标来源：'wgs84'=来自设备 GPS 采集；'bd09'=手动填写/脚本传入（默认）。 */
    private var pendingCoordType = "bd09"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_add_place)
        config = ConfigRepository(this)
        locationHelper = LocationHelper(this)

        currentLocText = findViewById(R.id.currentLocText)
        editName = findViewById(R.id.editName)
        editLat = findViewById(R.id.editLat)
        editLng = findViewById(R.id.editLng)
        editRadius = findViewById(R.id.editRadius)
        editAddr = findViewById(R.id.editAddr)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<MaterialButton>(R.id.btnUseCurrent).setOnClickListener { useCurrentLocation() }
        findViewById<MaterialButton>(R.id.btnSave).setOnClickListener { savePlace() }

        // 支持外部通过 Intent extras 预填（便于脚本化录入精确坐标）：
        //   --es name 名称 --es lat 纬度 --es lng 经度 --ei radius 半径
        //   --es address 地址文案（外阜围栏必填） --ez auto_save true(直接保存)
        val ex = intent.extras
        if (ex != null && ex.containsKey("lat") && ex.containsKey("lng")) {
            editName.setText(ex.getString("name", ""))
            editLat.setText(ex.getString("lat"))
            editLng.setText(ex.getString("lng"))
            editAddr.setText(ex.getString("address", ""))
            val r = ex.getInt("radius", 500)
            editRadius.setText(r.toString())
            if (ex.getBoolean("auto_save", false)) {
                savePlace()
            }
        }

        if (!locationHelper.hasLocationPermission()) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOC
            )
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 授权后用户可再点「获取当前位置」
    }

    private fun useCurrentLocation() {
        if (!locationHelper.hasLocationPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOC)
            return
        }
        if (!locationHelper.isLocationAvailable()) {
            toast("请开启系统定位后重试")
            return
        }
        // 后台协程取位置：先查缓存（室内/无 GPS 也能秒回），没有再主动定位
        lifecycleScope.launch {
            val loc = withContext(Dispatchers.IO) {
                // 缓存优先：Fused → 系统 Network/GPS → 都没有才主动定位一次（5s 超时）
                locationHelper.getLastLocation() ?: locationHelper.getFreshLocation(10_000L)
            }
            if (loc == null) {
                toast("暂未获取到定位，请稍后重试")
                return@launch
            }
            pendingLocation = loc
            pendingCoordType = "wgs84"   // 设备采集 → 同步给 OA 时换算成 bd09
            editLat.setText("%.6f".format(loc.latitude))
            editLng.setText("%.6f".format(loc.longitude))
            currentLocText.text = "已获取：${"%.5f".format(loc.latitude)}, ${"%.5f".format(loc.longitude)}（精度${loc.accuracy.toInt()}m）"
            // 名称默认
            if (editName.text.isNullOrEmpty()) {
                editName.setText("地点${config.getPlaces().size + 1}")
            }
        }
    }

    private fun savePlace() {
        val name = editName.text.toString().trim().ifEmpty { "地点${config.getPlaces().size + 1}" }
        val lat = editLat.text.toString().toDoubleOrNull()
        val lng = editLng.text.toString().toDoubleOrNull()
        val radius = editRadius.text.toString().toIntOrNull() ?: 500
        // 自动补「中国」前缀（与 Provider 读时规范化、迁移脚本口径一致）
        val address = AddressUtil.normalize(editAddr.text.toString())
        if (lat == null || lng == null) {
            toast("请填写合法的经纬度")
            return
        }
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) {
            toast("经纬度超出范围")
            return
        }
        // 地址校验：缺省/市/区 → 上报的行政区会为空，提醒并要求确认
        val miss = AddressUtil.missing(address)
        if (address.isEmpty() || miss.isNotEmpty()) {
            val detail = if (address.isEmpty()) "地址文案为空" else "缺少「${miss.joinToString("、")}」"
            MaterialAlertDialogBuilder(this)
                .setTitle("地址不完整")
                .setMessage("$detail，OA 上报的省/市/区会为空。\n\n${AddressUtil.HINT}\n\n仍要保存吗？")
                .setNegativeButton("返回修改") { _, _ -> }
                .setPositiveButton("仍要保存") { _, _ -> doSave(name, lat, lng, radius, address) }
                .show()
            return
        }
        doSave(name, lat, lng, radius, address)
    }

    private fun doSave(name: String, lat: Double, lng: Double, radius: Int, address: String) {
        val id = "p" + System.currentTimeMillis()
        // coordType：由「获取当前位置」采集的为 wgs84（同步给 OA 时自动换算成 bd09）；
        // 手动填写/脚本传入的视为 bd09（通常从地图抄来）。
        config.addPlace(Place(id, name, lat, lng, radius, pendingCoordType, address))
        config.setActivePlaceId(id)
        toast("已保存地点「$name」")
        setResult(RESULT_OK)
        finish()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object { private const val REQ_LOC = 200 }
}
