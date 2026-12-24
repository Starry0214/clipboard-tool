package com.starry.clipboardtool

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.starry.clipboardtool.data.Entry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 分享同步前台服务：分享时上传未完成则驻留后台继续，通知栏显示实时进度。 */
class ShareUploadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    companion object {
        // v2 渠道：旧 share_upload 是 IMPORTANCE_LOW（静默无横幅），且已创建渠道代码无法可靠升级
        // （MIUI delete+create 同名不生效）——换新 id 首次创建即 HIGH，分享瞬间状态栏横幅+提示音可感知
        private const val CHANNEL_ID = "share_upload_v2"
        /** 前台服务进行中通知（stopSelf 时随服务移除）。 */
        private const val NOTIF_ID = 1001
        /** 完成/结果通知（独立 id，stopSelf 后仍保留在通知栏，供用户查看/滑除）。 */
        private const val RESULT_NOTIF_ID = 1002
        private const val EXTRA_TYPES = "types"
        private const val EXTRA_CONTENTS = "contents"

        /** 启动后台同步服务（条目已入库，content 为本地文件路径）。 */
        fun start(context: Context, entries: List<Entry>) {
            val intent = Intent(context, ShareUploadService::class.java).apply {
                putExtra(EXTRA_TYPES, entries.map { it.type }.toTypedArray())
                putExtra(EXTRA_CONTENTS, entries.map { it.content }.toTypedArray())
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 分享补传完成：把「已保存，连接后将自动同步」结果通知升级为「已同步」。
         * 由 SyncService.trackShareSync 在补传真正到达服务器后调用（此时前台服务可能已停止，
         * 故用静态方法 + 传入 context，确保通道存在后更新 RESULT_NOTIF_ID 1002）。 */
        fun markSynced(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(NotificationChannel(
                        CHANNEL_ID, "分享同步", NotificationManager.IMPORTANCE_HIGH))
                }
            }
            val openApp = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("剪贴板助手")
                .setContentText("已同步到电脑端")
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
            nm.notify(RESULT_NOTIF_ID, n)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // 新渠道首次创建即 HIGH（无需删建旧渠道；旧 share_upload 渠道弃用）
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID, "分享同步", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(channel)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val types = intent?.getStringArrayExtra(EXTRA_TYPES) ?: emptyArray()
        val contents = intent?.getStringArrayExtra(EXTRA_CONTENTS) ?: emptyArray()
        if (types.isEmpty() || types.size != contents.size) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 重建 Entry 补 createdAt（MainActivity 经 Intent 只传了 type/content，重建时丢失时间戳会落成 1970）
        val now = System.currentTimeMillis() / 1000
        val entries = types.indices.map { Entry(type = types[it], content = contents[it], source = "local", createdAt = now) }
        // 分享触发瞬间立即弹前台通知（持续显示同步中），用户可感知
        startForeground(NOTIF_ID, buildNotification(null, "正在同步", 0, entries.size, 0f, 0L, 0L))
        scope.launch {
            // 注册真实上传进度回调 → 前台通知实时显示「内容名 + 条数 + 字节进度条」
            AppState.syncService?.onShareProgress = { name, index, count, doneBytes, totalBytes ->
                main.post {
                    when {
                        // 结束信号：index=-1 未发出（断线/空），index=0 已发出
                        name.isEmpty() && index <= 0 -> {
                            val sent = index == 0
                            AppState.syncService?.onShareProgress = null
                            // 未发出（断线/空）→ 置「待同步」标记：补传真正到达服务器后由
                            // SyncService.trackShareSync 调用 markSynced 升级为「已同步」
                            if (!sent) AppState.shareNotifAwaiting = true
                            // 移除进行中前台通知（DETACH 不会自动清），再发结果通知
                            notifyManager().cancel(NOTIF_ID)
                            stopForegroundCompat()
                            showResultNotification(if (sent) "已同步到电脑端" else "已保存，连接后将自动同步")
                            stopSelf()
                        }
                        else -> {
                            // 单条/多条实时进度：标题=内容名，正文=「正在同步 (i/N) x/y」+ 真实进度条
                            updateProgressNotification(name, "正在同步", index, count,
                                if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f,
                                doneBytes, totalBytes)
                        }
                    }
                }
            }
            // 先 uploadEntries 再 addShareEntries：
            // ①入队时用 readShare 落盘文件算 hash + 存 content（新增/重复场景文件此刻都在，hash 必可算）；
            // ②flush 用队列冗余 content 直传，不依赖 DB；
            // ③随后 addShareEntries 入库（重复项哈希去重；文件不删，遗留孤儿由下次启动清理）。
            val ok = AppState.syncService?.uploadEntries(entries) { _ -> } ?: false
            AppState.syncService?.addShareEntries(entries)
            // flush 结束信号会触发结果通知+stopSelf；这里仅兜底异常（flush 完全没抛信号时防服务悬挂）
            if (!ok) {
                main.post {
                    AppState.syncService?.onShareProgress = null
                    notifyManager().cancel(NOTIF_ID)
                    stopForegroundCompat()
                    showResultNotification("同步失败：内容无法识别")
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    /** 停前台服务但保留通知栏 1002 结果通知（STOP_FOREGROUND_DETACH：仅移除前台通知不自动清全部）。 */
    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_DETACH)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        AppState.syncService?.onShareProgress = null
        // 兜底清理：销毁时确保进行中前台通知被移除（进度回调与结束信号的 main.post 乱序时由这里收尾）
        try { notifyManager().cancel(NOTIF_ID) } catch (_: Exception) {}
        scope.coroutineContext.cancel()
        super.onDestroy()
    }

    private fun notifyManager() = getSystemService(NotificationManager::class.java)

    /** 构建通知。name=内容名（null=无单条进度，显示总进度）；进行中=常驻前台通知+进度条；
     * 完成态（name=null, progress=1f）=普通可滑除通知无进度条。 */
    private fun buildNotification(name: String?, subLabel: String, index: Int, count: Int,
                                  progress: Float, doneBytes: Long, totalBytes: Long): Notification {
        val openApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val done = name == null && progress >= 1f
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (done) "剪贴板助手" else "正在同步到电脑端")
            .setContentIntent(openApp)
            .setOngoing(!done)
            .setAutoCancel(done)
            .setOnlyAlertOnce(true)
        if (done) {
            b.setContentText("已完成同步")
        } else if (name != null) {
            // 单条进度：标题=内容名，正文=「正在同步 (i/N) x/y」
            b.setContentTitle(name)
            val multi = if (count > 1) " ($index/$count)" else ""
            val bytesTxt = if (totalBytes > 0)
                " ${fmtBytes(doneBytes)}/${fmtBytes(totalBytes)}" else ""
            b.setContentText("$subLabel$multi$bytesTxt")
            b.setProgress(1000, (progress * 1000).toInt(), false)
        } else {
            // 总进度/等待中：无具体内容名
            b.setContentText("$subLabel (0/$count)")
            b.setProgress(1000, (progress * 1000).toInt(), false)
        }
        return b.build()
    }

    /** 更新进行中前台通知（真实字节进度）。 */
    private fun updateProgressNotification(name: String?, subLabel: String, index: Int, count: Int,
                                           progress: Float, doneBytes: Long, totalBytes: Long) {
        notifyManager().notify(NOTIF_ID, buildNotification(name, subLabel, index, count, progress, doneBytes, totalBytes))
    }

    /** 发结果通知（独立 id 1002，前台服务 stop 后仍保留；点击打开 App，可滑除）。 */
    private fun showResultNotification(text: String) {
        val openApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("剪贴板助手")
            .setContentText(text)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        notifyManager().notify(RESULT_NOTIF_ID, n)
    }

    private fun fmtBytes(n: Long): String = when {
        n >= 1024 * 1024 -> String.format(java.util.Locale.CHINA, "%.1fMB", n / 1024f / 1024f)
        n >= 1024 -> String.format(java.util.Locale.CHINA, "%.0fKB", n / 1024f)
        else -> "${n}B"
    }
}
