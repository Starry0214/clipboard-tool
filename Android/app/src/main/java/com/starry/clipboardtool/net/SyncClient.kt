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
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class SyncClient(baseUrls: List<String>, private val token: String) {
    /** 镜像列表（[0]=域名境外中继，[1]=IP 直连同后端；直连吞吐/延迟稳定得多）。
     * HTTP 请求失败自动切下一镜像重试；WS 连续失败 3 次轮换。全部请求经 currentBase 取址。 */
    private val bases: List<String> = baseUrls.map { it.trimEnd('/') }.filter { it.isNotEmpty() }.ifEmpty { listOf("") }
    @Volatile
    private var baseIndex = 0
    private val currentBase: String get() = bases[baseIndex % bases.size]

    /** HTTP 统一入口：从当前镜像起逐个尝试，网络异常切下一镜像；拿到响应（含 4xx，业务码由调用方判）即固定。 */
    private suspend fun <T> withFallback(block: (String) -> T?): T? {
        val start = baseIndex % bases.size
        for (attempt in 0 until bases.size) {
            val idx = (start + attempt) % bases.size
            val baseUrl = bases[idx]
            val r = try { block(baseUrl) } catch (e: Exception) {
                android.util.Log.e("ClipSync", "mirror $baseUrl failed: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (r != null) {
                if (idx != start) {
                    baseIndex = idx
                    android.util.Log.i("ClipSync", "mirror switched → $baseUrl")
                }
                return r
            }
        }
        return null
    }

    companion object {
        /** 默认镜像序列（与 SyncService.mirrors 一致；自建服务器 override 由 SyncService 传单元素列表）。 */
        val DEFAULT_MIRRORS = listOf("https://code.starry0214.one/sync", "https://107.175.228.83:8081")
    }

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
        (if (currentBase.startsWith("https", ignoreCase = true)) "wss" else "ws") +
            "://" + currentBase.substringAfter("://") + "/ws?token=" + token

    private suspend fun auth(endpoint: String, username: String, password: String, deviceName: String): AuthResult? =
        withFallback { baseUrl ->
            try {
                val body = JSONObject().put("username", username).put("password", password)
                    .put("deviceName", deviceName).toString()
                http.newCall(Request.Builder()
                    .url(baseUrl.trimEnd('/') + endpoint)
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()).execute().use { resp ->
                    if (resp.code != 200 && resp.code != 201) {
                        android.util.Log.e("ClipSync", "auth($endpoint) status=${resp.code} body=${resp.body?.string()}")
                        return@withFallback null
                    }
                    val o = JSONObject(resp.body?.string() ?: return@withFallback null)
                    AuthResult(o.getLong("deviceId"), o.getString("token"))
                }
            } catch (e: Exception) {
                android.util.Log.e("ClipSync", "auth($endpoint) failed: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
        }

    suspend fun register(username: String, password: String, deviceName: String): AuthResult? =
        auth("/api/auth/register", username, password, deviceName)

    suspend fun login(username: String, password: String, deviceName: String): AuthResult? =
        auth("/api/auth/login", username, password, deviceName)

    /** 上传媒体字节；onProgress(uploaded, total) 在写请求体时实时回调（64KB 块）。
     * 上传超时按体积自适应（60s+bytes/4KBps，clamp 120~600s）——中继吞吐波动极大（Windows 侧 2026-09-14 实测
     * 607KB/1.3s 与 628KB/90s 超时并存），固定超时让慢而能传完的文件每次被掐断重来。 */
    private fun uploadTimeoutFor(bytes: Long): Long =
        (60_000L + bytes / 4).coerceIn(120_000L, 600_000L)

    suspend fun uploadMedia(bytes: ByteArray, onProgress: (Long, Long) -> Unit = { _, _ -> }): Long? =
        withFallback { baseUrl ->
            runCatching {
                val client = http.newBuilder()
                    .writeTimeout(uploadTimeoutFor(bytes.size.toLong()), TimeUnit.MILLISECONDS)
                    .build()
                client.newCall(Request.Builder()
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
            }.getOrElse {
                android.util.Log.e("ClipSync", "uploadMedia failed: ${it.javaClass.simpleName}: ${it.message}")
                null
            }
        }

    /** 流式上传文件到 /api/media（避免 25MB+ 文件整份读入 ByteArray；走双镜像回退）。 */
    suspend fun uploadMediaFile(file: java.io.File): Long? = withFallback { baseUrl ->
        runCatching {
            val len = file.length()
            val timeoutMs = uploadTimeoutFor(len).coerceAtLeast(120_000L)
            val client = http.newBuilder()
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
            client.newCall(Request.Builder()
                .url(baseUrl.trimEnd('/') + "/api/media")
                .post(object : RequestBody() {
                    override fun contentType(): MediaType? = "application/octet-stream".toMediaType()
                    override fun contentLength(): Long = len
                    override fun writeTo(sink: BufferedSink) {
                        file.inputStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var n: Int
                            while (input.read(buf).also { n = it } != -1) {
                                sink.write(buf, 0, n)
                            }
                        }
                    }
                })
                .header("Authorization", "Bearer $token")
                .build()).execute().use { resp ->
                if (resp.code != 201) null
                else JSONObject(resp.body?.string() ?: "").getLong("mediaId")
            }
        }.getOrElse {
            android.util.Log.e("ClipSync", "uploadMediaFile failed: ${it.javaClass.simpleName}: ${it.message}")
            null
        }
    }

    suspend fun downloadMedia(id: Long): ByteArray? = withFallback { baseUrl ->
        runCatching {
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
    }

    suspend fun fetchHistory(since: Long): List<SyncMessage>? = withFallback { baseUrl ->
        runCatching {
            http.newCall(Request.Builder()
                .url(baseUrl.trimEnd('/') + "/api/history?since=$since")
                .header("Authorization", "Bearer $token")
                .build()).execute().use { resp ->
                if (resp.code != 200) return@withFallback null
                val arr = JSONObject(resp.body?.string() ?: return@withFallback null).getJSONArray("messages")
                (0 until arr.length()).map { parseSyncMessage(arr.getJSONObject(it).toString()) }
            }
        }.getOrNull()
    }

    /** 建立 WS 长连接；断开后指数退避重连（1s→60s）直到 close()。
     * @param onConnected WS 每次握手成功（含重连）后回调——订阅方在此补传待发队列/补拉历史。
     * @param onSignal 「WS 仅信号」定稿（2026-09-14）：服务器推 {type:"signal",seq} → 订阅方走 HTTP 增量拉取。 */
    fun connect(onMessage: (SyncMessage) -> Unit, onStatus: (String) -> Unit, onConnected: () -> Unit = {}, onSignal: (Long) -> Unit = {}) {
        running = true
        scope.launch {
            var delayMs = 1000L
            var failCount = 0
            while (running) {
                val ok = runCatching {
                    val req = Request.Builder().url(wsUrl()).build()
                    val listener = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            connected = true
                            failCount = 0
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
                // 本轮未连上（或刚断开）：连续 3 轮失败轮换镜像（域名中继断链切 IP 直连）
                if (ws == null && ++failCount % 3 == 0 && bases.size > 1) {
                    baseIndex = (baseIndex + 1) % bases.size
                    android.util.Log.i("ClipSync", "ws mirror rotate → ${currentBase}")
                }
            }
        }
    }

    /** HTTP 发送通道（POST /api/message）：消息不再依赖 WS 在线；服务器对两种通道执行同一落库+signal 逻辑。
     * 返回 null=全部镜像网络失败（区分于服务器明确拒绝的 false）。 */
    private suspend fun sendHttp(json: String): Boolean? = withFallback { baseUrl ->
        runCatching {
            http.newCall(Request.Builder()
                .url(baseUrl.trimEnd('/') + "/api/message")
                .post(json.toRequestBody("application/json".toMediaType()))
                .header("Authorization", "Bearer $token")
                .build()).execute().use { it.code == 200 }
        }.getOrNull()
    }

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
        // 优先 HTTP（不受 WS 断连窗口影响，多镜像回退）；HTTP 失败回退 WS 上行（旧服务器无 /api/message 时兼容）。
        // runBlocking：调用方（flush 循环/分享服务）均为同步语义；OkHttp execute 在 Dispatchers.IO 上下文之外短暂阻塞可接受。
        val sent = runBlocking { sendHttp(json) }
        if (sent == true) return true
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
