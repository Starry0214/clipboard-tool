package com.starry.clipboardtool

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.starry.clipboardtool.data.LocalStore
import com.starry.clipboardtool.sync.SyncService
import org.json.JSONArray
import org.json.JSONObject

/** 待发队列条目（持久化于 PendingShares）。kind：
 *  clip=分享/捕获内容（type+hash+content），delete/pin/clear=跨端标记消息（与 Windows PendingSync 语义对齐）。
 *  content 冗余存文本原文/图片文件路径（App 私有目录，不随进程/备份漂移），flush 不依赖 DB 反查、
 *  先入队后入库亦安全；DB 行删除由 removeByHash 清队列防回潮。
 *  fails 为内存计数（文件缺失等不可恢复原因的重试次数），不持久化。 */
data class PendingItem(
    val kind: String,
    val type: String = "",
    val hash: String = "",
    val content: String = "",
    val pinned: Boolean = false,
    val addedAt: Long = System.currentTimeMillis() / 1000,
    var fails: Int = 0,
)

class AppState : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        store = LocalStore(this)
        store.cleanupOrphanFiles() // 启动清理历史遗留孤儿图片/同步文件（快，同步）
        prefs = getSharedPreferences("sync_settings", Context.MODE_PRIVATE)
        syncService = SyncService(this)
        // 启动自愈（补缺失缩略图 + alpha 修复）放后台线程：全量遍历图片 readBytes+解码在
        // 主线程会卡启动（107+ 张图），后台慢慢修，列表缩略图由 ThumbImage 按需补/显占位
        Thread {
            try {
                store.repairTransparentImages()
            } catch (_: OutOfMemoryError) {
            } catch (_: Exception) {}
        }.start()
        // 已登录则自动启动同步（重启后无需重新登录）
        if (token.isNotEmpty()) syncService?.start()
    }

    companion object {
        lateinit var instance: AppState
        lateinit var store: LocalStore
        lateinit var prefs: SharedPreferences
        var syncService: SyncService? = null

        /** 待发队列持久化键（与旧版键名一致，避免历史残留；当前版本起由 SyncService 使用）。 */
        const val PENDING_KEY = "PendingShares"

        /** 序列化待发队列为 JSON（kind schema：clip/delete/pin/clear）。 */
        fun encodePending(items: List<PendingItem>): String {
            val arr = JSONArray()
            for (it in items) {
                val o = JSONObject().put("kind", it.kind).put("addedAt", it.addedAt)
                if (it.type.isNotEmpty()) o.put("type", it.type)
                if (it.hash.isNotEmpty()) o.put("hash", it.hash)
                if (it.content.isNotEmpty()) o.put("content", it.content)
                if (it.kind == "pin") o.put("pinned", it.pinned)
                arr.put(o)
            }
            return JSONObject().put("list", arr).toString()
        }

        /** 解析待发队列 JSON；非法/空返回空列表（fails 不持久化，重启归零）。 */
        fun decodePending(json: String?): List<PendingItem> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val list = JSONObject(json).optJSONArray("list") ?: return emptyList()
                (0 until list.length()).mapNotNull { i ->
                    val o = list.optJSONObject(i) ?: return@mapNotNull null
                    PendingItem(
                        kind = o.optString("kind", "clip"),
                        type = o.optString("type", ""),
                        hash = o.optString("hash", ""),
                        content = o.optString("content", ""),
                        pinned = o.optBoolean("pinned", false),
                        addedAt = o.optLong("addedAt", System.currentTimeMillis() / 1000),
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        // settings 读写（与 Windows 端字段对齐）
        var token: String
            get() = prefs.getString("SyncToken", "") ?: ""
            set(v) = prefs.edit().putString("SyncToken", v).apply()
        var username: String
            get() = prefs.getString("SyncUsername", "") ?: ""
            set(v) = prefs.edit().putString("SyncUsername", v).apply()
        var deviceName: String
            get() = prefs.getString("SyncDeviceName", "") ?: ""
            set(v) = prefs.edit().putString("SyncDeviceName", v).apply()
        var serverOverride: String
            get() = prefs.getString("SyncServerOverride", "") ?: ""
            set(v) = prefs.edit().putString("SyncServerOverride", v).apply()
        var lastSeq: Long
            get() = prefs.getLong("SyncLastSeq", 0)
            set(v) = prefs.edit().putLong("SyncLastSeq", v).apply()
        var deviceId: Long
            get() = prefs.getLong("SyncDeviceId", 0)
            set(v) = prefs.edit().putLong("SyncDeviceId", v).apply()

        // ---- 分享补传通知状态追踪：分享瞬间未发出 → 通知「待同步」，补传真正到达服务器后升级为「已同步」 ----
        /** 本次分享入队但尚未真正到达服务器的条目 hash 集合（逗号分隔持久化）。
         * ShareUploadService 显示「待同步」时由 uploadEntries 记录；SyncService 补传成功后按交集收窄，
         * 空集即全部到达 → 刷新通知为「已同步」。 */
        const val SHARE_PENDING_HASHES_KEY = "SharePendingHashes"

        /** 是否存在「待同步」结果通知（ShareUploadService 显示「保存后自动同步」时置位；
         * 补传完成升级「已同步」时清零）。防止在分享瞬间即全发成功时误发「已同步」重复提示。 */
        const val SHARE_NOTIF_AWAITING_KEY = "ShareNotifAwaiting"

        var sharePendingHashes: Set<String>
            get() = prefs.getString(SHARE_PENDING_HASHES_KEY, "")
                ?.split(',')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
            set(v) = prefs.edit().putString(SHARE_PENDING_HASHES_KEY, v.joinToString(",")).apply()

        var shareNotifAwaiting: Boolean
            get() = prefs.getBoolean(SHARE_NOTIF_AWAITING_KEY, false)
            set(v) = prefs.edit().putBoolean(SHARE_NOTIF_AWAITING_KEY, v).apply()
    }
}
