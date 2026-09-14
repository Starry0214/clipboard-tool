package com.starry.clipboardtool.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class SyncClient(private val baseUrl: String, private val token: String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http: OkHttpClient = buildHttpClient()
    private var ws: WebSocket? = null
    private var running = false
    /** WS 是否完成握手（onOpen 才为 true）；未握手时 send 会假成功丢消息，必须以此为准。 */
    @Volatile
    private var connected = false

    fun isConnected(): Boolean = connected

    private fun buildHttpClient(): OkHttpClient {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS) // 大媒体（截图/视频）经境外中继 30s 不够（2026-09-14 Windows 侧同构踩坑：mediaId 下载两次 TaskCanceled）
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }

    private fun wsUrl(): String =
        (if (baseUrl.startsWith("https", ignoreCase = true)) "wss" else "ws") +
            "://" + baseUrl.substringAfter("://") + "/ws?token=" + token

    private suspend fun auth(endpoint: String, username: String, password: String, deviceName: String): AuthResult? =
        try {
            val body = JSONObject().put("username", username).put("password", password)
                .put("deviceName", deviceName).toString()
            http.newCall(Request.Builder()
                .url(baseUrl.trimEnd('/') + endpoint)
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()).execute().use { resp ->
                if (resp.code != 200 && resp.code != 201) {
                    android.util.Log.e("ClipSync", "auth($endpoint) status=${resp.code} body=${resp.body?.string()}")
                    return@use null
                }
                val o = JSONObject(resp.body?.string() ?: return@use null)
                AuthResult(o.getLong("deviceId"), o.getString("token"))
            }
        } catch (e: Exception) {
            android.util.Log.e("ClipSync", "auth($endpoint) failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }

    suspend fun register(username: String, password: String, deviceName: String): AuthResult? =
        auth("/api/auth/register", username, password, deviceName)

    suspend fun login(username: String, password: String, deviceName: String): AuthResult? =
        auth("/api/auth/login", username, password, deviceName)

    /** 上传媒体字节；onProgress(uploaded, total) 在写请求体时实时回调（64KB 块）。 */
    suspend fun uploadMedia(bytes: ByteArray, onProgress: (Long, Long) -> Unit = { _, _ -> }): Long? = runCatching {
        http.newCall(Request.Builder()
            .url(baseUrl.trimEnd('/') + "/api/media")
            .post(object : RequestBody() {
                override fun contentType(): MediaType? = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = bytes.size.toLong()
                override fun writeTo(sink: BufferedSink) {
                    var uploaded = 0L
                    val buf = ByteArray(64 * 1024)
                    while (uploaded < bytes.size) {
                        val n = minOf(buf.size.toLong(), bytes.size - uploaded).toInt()
                        System.arraycopy(bytes, uploaded.toInt(), buf, 0, n)
                        sink.write(buf, 0, n)
                        uploaded += n
                        onProgress(uploaded, bytes.size.toLong())
                    }
                }
            })
            .header("Authorization", "Bearer $token")
            .build()).execute().use { resp ->
            if (resp.code != 201) null
            else JSONObject(resp.body?.string() ?: "").getLong("mediaId")
        }
    }.getOrNull()

    suspend fun downloadMedia(id: Long): ByteArray? = runCatching {
        http.newCall(Request.Builder()
            .url(baseUrl.trimEnd('/') + "/api/media/$id")
            .header("Authorization", "Bearer $token")
            .build()).execute().use { resp ->
            if (resp.code != 200) {
                android.util.Log.e("ClipSync", "downloadMedia id=$id status=${resp.code}")
                null
            } else resp.body?.bytes()
        }
    }.getOrElse {
        android.util.Log.e("ClipSync", "downloadMedia id=$id failed: ${it.javaClass.simpleName}: ${it.message}")
        null
    }

    suspend fun fetchHistory(since: Long): List<SyncMessage>? = runCatching {
        http.newCall(Request.Builder()
            .url(baseUrl.trimEnd('/') + "/api/history?since=$since")
            .header("Authorization", "Bearer $token")
            .build()).execute().use { resp ->
            if (resp.code != 200) return@use null
            val arr = JSONObject(resp.body?.string() ?: return@use null).getJSONArray("messages")
            (0 until arr.length()).map { parseSyncMessage(arr.getJSONObject(it).toString()) }
        }
    }.getOrNull()

    /** 建立 WS 长连接；断开后指数退避重连（1s→60s）直到 close()。
     * @param onConnected WS 每次握手成功（含重连）后回调——订阅方在此补传待发队列/补拉历史。
     * @param onSignal 「WS 仅信号」定稿（2026-09-14）：服务器推 {type:"signal",seq} → 订阅方走 HTTP 增量拉取。 */
    fun connect(onMessage: (SyncMessage) -> Unit, onStatus: (String) -> Unit, onConnected: () -> Unit = {}, onSignal: (Long) -> Unit = {}) {
        running = true
        scope.launch {
            var delayMs = 1000L
            while (running) {
                val ok = runCatching {
                    val req = Request.Builder().url(wsUrl()).build()
                    val listener = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            connected = true
                            onStatus("已连接")
                            onConnected()
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            // 新服务器只推 signal(seq)；旧版全量消息格式兼容为 onMessage（升级窗口不断流）
                            val o = runCatching { JSONObject(text) }.getOrNull()
                            if (o?.optString("type") == "signal") onSignal(o.optLong("seq", 0))
                            else if (o != null) onMessage(parseSyncMessage(text))
                        }
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            connected = false
                            synchronized(this@SyncClient) { ws = null }
                            onStatus("连接断开，重连中…")
                        }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            connected = false
                            synchronized(this@SyncClient) { ws = null }
                            onStatus("连接断开，重连中…")
                        }
                    }
                    synchronized(this@SyncClient) { ws = http.newWebSocket(req, listener) }
                    true
                }.getOrElse { false }
                if (!ok) {
                    onStatus("连接失败，重连中…")
                    delay(delayMs)
                    delayMs = (delayMs * 2).coerceAtMost(60_000)
                } else {
                    delayMs = 1000L
                    while (running && ws != null) delay(1000)
                }
            }
        }
    }

    /** HTTP 发送通道（POST /api/message）：消息不再依赖 WS 在线；服务器对两种通道执行同一落库+signal 逻辑。 */
    private fun sendHttp(json: String): Boolean = runCatching {
        http.newCall(Request.Builder()
            .url(baseUrl.trimEnd('/') + "/api/message")
            .post(json.toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer $token")
            .build()).execute().use { it.code == 200 }
    }.getOrDefault(false)

    fun sendClipText(text: String): Boolean {
        val payload = JSONObject().put("text", text)
        return send("""{"type":"clip_text","payload":$payload}""")
    }

    fun sendClipMedia(type: String, mediaId: Long, name: String, size: Long): Boolean {
        val payload = JSONObject().put("mediaId", mediaId).put("name", name).put("size", size)
        return send("""{"type":"$type","payload":$payload}""")
    }

    fun sendDelete(hash: String): Boolean {
        val payload = JSONObject().put("hash", hash)
        return send("""{"type":"delete","payload":$payload}""")
    }

    fun sendPin(hash: String, pinned: Boolean): Boolean {
        val payload = JSONObject().put("hash", hash).put("pinned", pinned)
        return send("""{"type":"pin","payload":$payload}""")
    }

    /** 发送彻底清空标记（服务器广播到其他设备，本地清空由调用方执行）。 */
    fun sendClear(): Boolean {
        return send("""{"type":"clear","payload":{}}""")
    }

    private fun send(json: String): Boolean {
        // 优先 HTTP（不受 WS 断连窗口影响）；HTTP 失败回退 WS 上行（旧服务器无 /api/message 时兼容）
        if (sendHttp(json)) return true
        if (!connected) return false
        val ws = synchronized(this) { ws }
        if (ws == null) return false
        return try {
            ws.send(json)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun close() {
        running = false
        connected = false
        synchronized(this) { ws }?.close(1000, null)
    }
}
