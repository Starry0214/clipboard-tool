package com.tools.commuterec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 打卡监控前台服务（App 存续期间唯一定时源）。
 *
 * 行为（用户 2026-09-07 定案，简化所有逻辑）：
 * - App 打开即启动，退后台/锁屏也持续运行（前台服务保活）；
 * - 每 1 分钟检查一次：是工作日（周几）且当前在打卡时段内 → 主动定位并做三重判断；
 *   非工作日/非时段 → 本分钟跳过（不定位，省电）；
 * - 某时段内已成功判定入圈一次（拉起 OA + 通知）→ 该时段当天剩余时间停止定位；
 *   下个时段（如 18:00-20:00）重新开始；
 * - 前台服务需常驻一条低优先级通知（Android 硬性要求），另在满足时发一条提示通知。
 */
class CommuteService : Service() {

    private lateinit var config: ConfigRepository
    private lateinit var locationHelper: LocationHelper
    private var scope: CoroutineScope? = null

    /** 常驻通知内容文本（定位后刷新距离，商务模式不显示距离） */
    private var serviceText: String = "工作日提醒时段内每分钟自动判断，满足即提示"

    companion object {
        private const val CH_SERVICE = "commute_service"        // 常驻前台通知通道
        private const val CH_DONE = "commute_done"              // 满足时提示通知通道
        private const val NOTIF_SERVICE = 1001
        private const val NOTIF_DONE = 1002

        /** 主界面倒计时数据源：下次定位时刻（epoch ms，0=无计划）+ 状态说明。 */
        @Volatile var nextFixAt: Long = 0L
            private set
        @Volatile var statusText: String = "监控未启动"
            private set

        const val ACTION_STATUS_CHANGED = "com.tools.commuterec.STATUS_CHANGED"

        fun start(context: Context) {
            val intent = Intent(context, CommuteService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    /** 更新倒计时状态并广播给主界面。 */
    private fun publishStatus(at: Long, text: String) {
        nextFixAt = at
        statusText = text
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).setPackage(packageName))
    }

    override fun onCreate() {
        super.onCreate()
        config = ConfigRepository(this)
        locationHelper = LocationHelper(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 常驻前台通知（低优先级，不响不震）
        val notif = buildServiceNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_SERVICE, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_SERVICE, notif)
        }
        startLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        scope?.cancel()
        nextFixAt = 0L
        statusText = "监控未启动"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------- 定时循环（阶梯频率：默认60s，距生效地点≤3km加密到15s） ----------

    /** 本轮检查结束后的建议间隔（ms），由 runOneMinute 更新。 */
    private var lastIntervalMs = 60_000L

    private fun startLoop() {
        scope?.cancel()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s
        s.launch {
            while (isActive) {
                runOneMinute()
                delay(lastIntervalMs)
            }
        }
    }

    /** 计算下一分钟开始（+3s 缓冲）的 epoch ms，作为"下次定位刷新"时刻。 */
    private fun nextMinuteBoundaryMs(): Long {
        val c = Calendar.getInstance()
        c.add(Calendar.MINUTE, 1)
        c.set(Calendar.SECOND, 3)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    /** 下次定位时刻 = now + interval + 2s 缓冲（interval 含本轮最长10s定位）。 */
    private fun nextFixAfter(intervalMs: Long): Long = System.currentTimeMillis() + intervalMs + 2_000L

    /** 单分钟检查。非工作日/非时段直接返回；时段内未满足则定位一次并判断。 */
    private suspend fun runOneMinute() {
        if (!locationHelper.hasLocationPermission()) {
            lastIntervalMs = 60_000L
            publishStatus(0, "缺少定位权限，监控暂停")
            return
        }

        val now = Calendar.getInstance()
        // 1. 工作日？
        if (!CheckRuleEvaluator.isWorkingDay(now, config.getWorkdays())) {
            lastIntervalMs = 60_000L
            publishStatus(0, "今天不是工作日，不定位")
            return
        }

        // 2. 当前落在哪个时段？不在任何时段 → 本分钟不定位，倒计时指向下个时段开始
        val slots = config.getTimeSlots()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val currentSlot = slots.firstOrNull { nowMin in it.startMin..it.endMin }
        if (currentSlot == null) {
            lastIntervalMs = 60_000L
            val next = slots.filter { it.startMin > nowMin }.minByOrNull { it.startMin }
            val c = Calendar.getInstance()
            if (next != null) {
                c.set(Calendar.HOUR_OF_DAY, next.startMin / 60)
                c.set(Calendar.MINUTE, next.startMin % 60)
            } else {
                c.add(Calendar.DAY_OF_YEAR, 1)
                val first = slots.minByOrNull { it.startMin }
                if (first != null) {
                    c.set(Calendar.HOUR_OF_DAY, first.startMin / 60)
                    c.set(Calendar.MINUTE, first.startMin % 60)
                }
            }
            c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            publishStatus(c.timeInMillis, "不在提醒时段，等待下个时段")
            return
        }

        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(now.time)
        // 3. 该时段今天已满足过？ → 时段内停止（仍刷新一次常驻通知为已完成状态）
        if (config.isSlotDoneToday(currentSlot.id, dateStr)) {
            updateServiceText("「${currentSlot.label}」今日已触发，本时段不再定位")
            lastIntervalMs = 60_000L
            publishStatus(0, "「${currentSlot.label}」今日已触发（可在设置清空记录）")
            return
        }

        if (!locationHelper.isLocationAvailable()) {
            lastIntervalMs = 60_000L
            publishStatus(nextMinuteBoundaryMs(), "系统定位不可用，下分钟重试")
            return
        }

        // 4. 主动定位一次（锁屏/后台也执行）；间隔先按60s，测得距离后可能加密到15s
        publishStatus(nextFixAfter(60_000L), "「${currentSlot.label}」时段监控中，定位成功即触发")
        val loc = withContext(Dispatchers.IO) { locationHelper.getFreshLocation(10_000L) }
        if (loc == null) {
            lastIntervalMs = 60_000L
            publishStatus(nextMinuteBoundaryMs(), "本轮定位失败，下分钟重试")
            return
        }

        // 定位成功 → 刷新常驻通知：标准模式显示距生效地点距离，商务模式只显示定位成功
        val place = config.getActivePlace()
        var distMeters = -1.0
        serviceText = if (config.isBusinessMode() || place == null) {
            "已定位 ${fmtCoord(loc.latitude, loc.longitude)} · 商务模式不判地点"
        } else {
            distMeters = CheckRuleEvaluator.distanceMeters(loc.latitude, loc.longitude, place.lat, place.lng)
            "距「${place.name}」${fmtDist(distMeters)} / ${place.radiusMeters}m内达标"
        }
        refreshServiceNotification()

        // 阶梯频率：距生效地点 ≤3km → 15秒一次（商务模式无参照点，恒60s）
        val near = !config.isBusinessMode() && place != null && distMeters in 0.0..3000.0
        lastIntervalMs = if (near) 15_000L else 60_000L

        val result = CheckRuleEvaluator.evaluate(now, loc.latitude, loc.longitude, config, true)
        if (result.allPassed) {
            config.setSlotDone(currentSlot.id, dateStr)   // 本时段当天停止
            OaLauncher.launchOa(this)
            notifyDestinationReached(loc.latitude, loc.longitude)
            lastIntervalMs = 60_000L
            publishStatus(0, "「${currentSlot.label}」已触发提醒，本时段不再定位")
        } else {
            val freq = if (near) "15s" else "60s"
            publishStatus(nextFixAfter(lastIntervalMs), "本轮未达标（${result.reason}），$freq 后重试")
        }
    }

    private fun fmtCoord(lat: Double, lng: Double): String =
        "${"%.4f".format(lat)}, ${"%.4f".format(lng)}"

    private fun fmtDist(d: Double): String =
        if (d >= 1000) "%.1fkm".format(d / 1000) else "${d.toInt()}m"

    /** 更新常驻通知文本并重发（同 id 原地刷新）。 */
    private fun updateServiceText(text: String) {
        if (serviceText != text) {
            serviceText = text
            refreshServiceNotification()
        }
    }

    private fun refreshServiceNotification() {
        try {
            NotificationManagerCompat.from(this).notify(NOTIF_SERVICE, buildServiceNotification())
        } catch (_: SecurityException) { }
    }

    // ---------- 通知 ----------

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, "后台服务", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, "到点提醒", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun buildServiceNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_location)
            .setContentTitle(if (config.isBusinessMode()) "通勤记录运行中·商务模式" else "通勤记录运行中")
            .setContentText(serviceText)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    /** 满足打卡条件时的提示通知（锁屏/后台也能看到），带触发时距离。 */
    private fun notifyDestinationReached(lat: Double, lng: Double) {
        val pi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val place = config.getActivePlace()
        val distLine = if (!config.isBusinessMode() && place != null) {
            val d = CheckRuleEvaluator.distanceMeters(lat, lng, place.lat, place.lng)
            "距「${place.name}」${fmtDist(d)}\n"
        } else ""
        val notif = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_check_circle)
            .setContentTitle("已到达常用地点")
            .setContentText("${distLine}请解锁手机，在办公应用中处理")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "${distLine}位置：${fmtCoord(lat, lng)}\n请解锁手机，在办公应用中处理"))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(NOTIF_DONE, notif)
        } catch (_: SecurityException) { }
    }
}
