package com.tools.commuterec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * 系统级 Mock GPS 前台服务（开发调试用，经 adb 授权后生效）。
 *
 * 原理：本应用被注册为系统「模拟位置信息应用」（Settings.Secure mock_locations）后，
 * 即可通过 LocationManager.addTestProvider(GPS) 向全系统注入固定坐标——OA/百度SDK
 * 拿到的就是这里的假位置，与真实 GPS 无关。
 *
 * 启动（adb）：
 *   am start -n com.tools.commuterec/.MainActivity --es test mockgps --es lat 28.087199 --es lng 113.042948 [--ef radius 5] [--ez off true]
 * 状态查看：常驻通知显示当前注入坐标；关闭 = --ez off true。
 */
class MockGpsService : Service() {

    private lateinit var lm: LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private var curLat = 0.0
    private var curLng = 0.0
    private var curRadius = 5f
    private var injectedCount = 0L

    private val injectRunnable = object : Runnable {
        override fun run() {
            injectOnce()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("off", false) == true) {
            stopMocking()
            stopSelf()
            return START_NOT_STICKY
        }
        curLat = intent?.getStringExtra("lat")?.toDoubleOrNull() ?: DEFAULT_LAT
        curLng = intent?.getStringExtra("lng")?.toDoubleOrNull() ?: DEFAULT_LNG
        curRadius = intent?.getFloatExtra("radius", 5f) ?: 5f

        startForeground(NOTI_ID, buildStateNotification(null))
        ensureProviderRegistered()
        handler.removeCallbacks(injectRunnable)
        handler.post(injectRunnable)
        return START_STICKY
    }

    /**
     * 幂等注册 test provider。**必须无条件 addTestProvider**——同名会覆盖系统真实
     * gps/network provider 实现（Fake GPS 标准原理；此前 if(getProvider==null) 导致
     * 真实 provider 存在时跳过注册，后续 setTestProvider* 报 "not a test provider"）。
     * 先 removeTestProvider 清理上次残留的 mock（非 test provider 时抛异常，忽略）。
     */
    private fun ensureProviderRegistered() {
        for (p in MOCK_PROVIDERS) {
            try {
                try { lm.removeTestProvider(p) } catch (_: Exception) { }
                @Suppress("DEPRECATION")
                lm.addTestProvider(
                    p,
                    false,  // requiresNetwork
                    false,  // requiresSatellite
                    false,  // requiresCell
                    false,  // hasMonetaryCost
                    true,   // supportsAltitude
                    true,   // supportsSpeed
                    true,   // supportsBearing
                    1,      // powerUse: POWER_USE_LOW
                    2       // accuracy: COARSE
                )
                lm.setTestProviderEnabled(p, true)
                Log.i(TAG, "mock override($p) ok")
            } catch (e: Exception) {
                Log.e(TAG, "ensureProviderRegistered failed ($p)", e)
                notifyState("注册失败($p)：${e.message}")
            }
        }
    }

    /** 向所有 mock provider 注入一次当前坐标（模拟真实 GPS 漂移 + 卫星数，防前端"静止/无卫星"校验）。 */
    private fun injectOnce() {
        for (p in MOCK_PROVIDERS) {
            try {
                // 确定性伪随机漂移 ±2m（防"请移动后重试"）；保持在目标附近
                val drift = ((injectedCount % 7) - 3) * 0.000012  // ≈ ±1.3m
                val loc = android.location.Location(p).apply {
                    latitude = curLat + drift
                    longitude = curLng + drift * 0.7
                    accuracy = if (p == "gps") 8f else curRadius
                    altitude = 60.0
                    speed = 0f
                    bearing = 0f
                    time = System.currentTimeMillis()
                    elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                    if (p == "gps") {
                        extras = android.os.Bundle().apply { putInt("satellites", 9) }
                    }
                }
                lm.setTestProviderLocation(p, loc)
            } catch (e: Exception) {
                if (injectedCount % 20 == 0L) Log.e(TAG, "injectOnce failed ($p)", e)
                notifyState("注入失败($p)：${e.message}")
            }
        }
        injectedCount++
        if (injectedCount % 5 == 0L) notifyState(null)
    }
    private fun stopMocking() {
        handler.removeCallbacks(injectRunnable)
        for (p in MOCK_PROVIDERS) {
            try {
                lm.setTestProviderEnabled(p, false)
                lm.removeTestProvider(p)
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        stopMocking()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun mockAppSelected(): Boolean = try {
        val v = Settings.Secure.getString(contentResolver, "mock_locations") ?: ""
        v.contains(packageName)
    } catch (_: Exception) {
        false
    }

    private fun buildStateNotification(extra: String?): Notification {
        val selected = if (mockAppSelected()) "已注册" else "⚠未选中(mock_locations缺本包)"
        val text = "$selected · 注入 ${"%.6f".format(curLat)}, ${"%.6f".format(curLng)} ±${curRadius}m" +
            (if (extra != null) "\n$extra" else "")
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_location)
            .setContentTitle(if (extra != null) "Mock GPS 异常" else "Mock GPS 运行中")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .build()
    }

    /** 原地刷新常驻通知（含最新状态文本，便于 adb dumpsys 读取）。 */
    private fun notifyState(extra: String?) {
        getSystemService(NotificationManager::class.java).notify(NOTI_ID, buildStateNotification(extra))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Mock GPS", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    companion object {
        const val DEFAULT_LAT = 28.087199   // 湖南省公共资源交易中心
        const val DEFAULT_LNG = 113.042948
        private const val CHANNEL_ID = "mock_gps"
        private const val NOTI_ID = 4200
        private const val TAG = "MockGps"
        /** mock provider 集（含历史残留名，一次性清理用；正式只 gps）。 */
        private val MOCK_PROVIDERS = listOf("gps", "network", "fused_mock", "net_mock")
    }
}
