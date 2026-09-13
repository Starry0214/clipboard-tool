package com.tools.commuterec

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 定位封装。
 * 定位策略（为打卡场景优化——判断是否在某地点 500m 内，不需秒级新鲜）：
 * 1. 先取系统缓存（Fused → Network → GPS），毫秒返回、几乎零耗电、足够准；
 * 2. 缓存都没有/全空才尝试 getCurrentLocation 主动定位一次（5 秒超时，绝不挂起）；
 * 3. 实在拿不到返回 null，由调用方提示。
 */
class LocationHelper(private val context: Context) {

    private val fusedClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context)
    private val locationManager: LocationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun isLocationAvailable(): Boolean {
        if (!hasLocationPermission()) return false
        return locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    /**
     * 主动获取当前实时位置（点击"检查"用）：
     * 请求 Fused 一次新定位（GPS/网络），最多等 [timeoutMs] 秒。
     * 拿不到返回 null（由调用方提示，不静默用旧缓存）。
     */
    suspend fun getFreshLocation(timeoutMs: Long = 10_000L): Location? {
        if (!hasLocationPermission()) return null
        return try {
            withTimeoutOrNull(timeoutMs) {
                fusedClient.getCurrentLocation(
                    Priority.PRIORITY_HIGH_ACCURACY, null
                ).await()
            }
        } catch (_: Exception) { null }
    }

    /**
     * 获取最近已知位置（缓存优先，快/省电）。
     * 都无缓存才主动定位一次。
     */
    suspend fun getLastLocation(): Location? {
        if (!hasLocationPermission()) return null

        // 1. Fused 缓存位置（毫秒级返回）
        val fused = try { fusedClient.getLastLocation().await() } catch (_: Exception) { null }
        if (fused != null) return fused

        // 2. 系统 LocationManager 缓存（GPS/Network 双源）
        val sys = fallbackLastKnown()
        if (sys != null) return sys

        // 3. 都无缓存 → 主动定位一次（5 秒超时，不挂死）
        return try {
            withTimeoutOrNull(5000L) {
                fusedClient.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null).await()
            }
        } catch (_: Exception) { null }
    }

    /** 系统缓存：Network 优先（室内快且准），其次 GPS */
    private fun fallbackLastKnown(): Location? {
        // 网络定位通常 hAcc 50-100m 对 500m 判定足够，且室内可用
        val order = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        for (p in order) {
            if (!locationManager.isProviderEnabled(p)) continue
            try {
                val loc = locationManager.getLastKnownLocation(p) ?: continue
                return loc
            } catch (_: Exception) { }
        }
        return null
    }
}
