package com.starry.clipboardtool.sync

import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.starry.clipboardtool.AppState
import com.starry.clipboardtool.PendingItem
import com.starry.clipboardtool.ShareUploadService
import com.starry.clipboardtool.data.Entry
import com.starry.clipboardtool.net.SyncClient
import com.starry.clipboardtool.net.SyncMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class SyncService(private val context: Context) {
    companion object {
        private const val MEDIA_FAIL_MAX = 5
        /** 默认自动同步媒体上限（25 MiB）；超过默认仅本地，需手动触发同步。 */
        const val AUTO_SYNC_MAX_BYTES = 25L * 1024L * 1024L
        const val SYNC_STATE_OVERSIZE = "local_only_oversize"
        const val SYNC_STATE_SYNCING = "syncing"
        const val SYNC_STATE_MANUAL_SYNCED = "manual_synced"
    }

    val mirrors = listOf("https://code.starry0214.one/sync", "https://107.175.228.83:8081")
    var onStatus: (String) -> Unit = {}
    var onHistoryChanged: () -> Unit = {}
    private var client: SyncClient? = null
    /** WS 断开期间 HTTP 增量轮询兜底任务。 */
    private var pollingJob: Job? = null
    /** WS 实时消息队列：单一消费者串行应用，保证 clear/media 不因并发下载产生竞态（清空后被慢消息加回）。 */
    private val wsChannel = Channel<SyncMessage>(Channel.UNLIMITED)
    /** 「WS 仅信号」定稿：signal(seq) 队列，单一消费者合并拉取（密集 signal 只跑一轮 HTTP 增量）。 */
    private val signalChannel = Channel<Long>(Channel.UNLIMITED)
    /** 消息应用串行锁：WS 队列消费者与回放/手动同步共用，杜绝并发改库/乱序。 */
    private val applyLock = Mutex()
    /** WS 消息消费者 Job：start 时重启，防止多次 start 出现双消费者。 */
    private var consumerJob: Job? = null
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ---- 待发队列（持久化 PendingShares）：enqueue/remove/clear/flush 共用一把锁，flush 单飞 ----
    /** 待发队列内存态（持久化镜像；启动时从 prefs 载入）。 */
    private val pending = ArrayList<PendingItem>()
    /** 待发队列读写锁：enqueue/removeByHash/clearPending/flush 快照/出队共用（kotlinx Mutex 不可重入，flush 持锁期间不得调其他加锁方法）。 */
    private val pendingLock = Mutex()
    /** flush 单飞标志：已有一个 flush 在跑则新触发直接返回（防并发双发）。 */
    private val flushing = AtomicBoolean(false)
    /** flush 被单飞跳过时置位：当前轮结束后补跑一轮，保证每次触发（含 ShareUploadService 等待结束信号的那次）都被服务。 */
    private val flushQueued = AtomicBoolean(false)

    /** 分享上传进度回调（ShareUploadService 前台通知用）：
     * (itemName 条目显示名, index 第几条, count 共几条, doneBytes 本条已传字节, totalBytes 本条总字节)
     * 文本瞬发：进入即抛 total=内容字节；图片/文件：uploadMedia 真实字节进度。
     * 仅有人监听时抛（通知只在分享前台服务活跃期间显示），无人监听传 null。 */
    var onShareProgress: ((name: String, index: Int, count: Int, doneBytes: Long, totalBytes: Long) -> Unit)? = null

    val isActive: Boolean
        get() = AppState.token.isNotEmpty() && running

    /** 当前待发队列大小（ShareUploadService 轮询收尾用：入队条目全部发出=队列清空）。
     * 仅供 UI 轮询做"是否处理完"的宽松判断，读到瞬时近似值可接受（真正删除由锁内 savePending 保证持久化一致）。 */
    fun pendingSize(): Int = pending.size

    private var running = false

    private fun baseUrl(): String =
        AppState.serverOverride.ifEmpty { mirrors.first() }

    /** 登录/注册镜像序列：自建 override 单镜像，否则全部默认镜像（域名断链时直连 IP 仍可登录）。 */
    private fun loginMirrors(): List<String> =
        if (AppState.serverOverride.isEmpty()) mirrors else listOf(AppState.serverOverride)

    suspend fun login(username: String, password: String, deviceName: String): String? =
        withContext(Dispatchers.IO) {
            val auth = SyncClient(loginMirrors(), "").login(username, password, deviceName)
            if (auth == null) "登录失败：账号不存在或密码错误"
            else {
                AppState.token = auth.token
                AppState.username = username
                AppState.deviceName = deviceName
                AppState.deviceId = auth.deviceId
                null
            }
        }

    suspend fun register(username: String, password: String, deviceName: String): String? =
        withContext(Dispatchers.IO) {
            val auth = SyncClient(loginMirrors(), "").register(username, password, deviceName)
            if (auth == null) "注册失败：无法连接服务器"
            else {
                AppState.token = auth.token
                AppState.username = username
                AppState.deviceName = deviceName
                AppState.deviceId = auth.deviceId
                null
            }
        }

    fun logout() {
        stop()
        // 清空待发队列：残留队列用新账号 token flush 会把旧内容串到新账号（跨账号数据安全）
        scope.launch {
            pendingLock.withLock {
                pending.clear()
                savePending()
            }
        }
        AppState.token = ""
        AppState.lastSeq = 0
        onStatus("未登录")
    }

    /** 增量拉取并应用 seq>lastSeq 的消息（signal/重连/轮询共用）；返回是否有新消息被处理。 */
    private suspend fun pullIncremental(writeClipboard: Boolean) {
        val c = client ?: return
        val hist = fetchHistoryRetry(c, AppState.lastSeq) ?: return
        hist.forEach { m ->
            applySerialized(m, writeClipboard)
            // 媒体下载失败：游标停在本条，停止本轮（防乱序应用后续 clear/delete），下轮 signal/轮询自然重试
            if (m.seq > 0 && m.seq > AppState.lastSeq) return@forEach
        }
    }

    fun start() {
        if (running || AppState.token.isEmpty()) return
        running = true
        onStatus("连接中…")
        // 载入上次退出/被杀遗留的待发队列（kill -9 等不会走 logout，队列仍在 prefs）
        loadPending()
        val c = SyncClient(if (AppState.serverOverride.isEmpty()) mirrors else listOf(AppState.serverOverride), AppState.token)
        client = c
        scope.launch {
            // 先建 WS 连接再回放历史：connect() 内部自行协程，立即返回；
            // 若先 fetchHistory（HTTP 在慢网络可能 10s+）会阻塞 connect 调用，导致冷启动分享的 waitWsReady 等不到握手
            c.connect(
                onMessage = { m ->
                    if (!running) return@connect
                    if (m.seq > 0 && m.seq <= AppState.lastSeq) return@connect
                    wsChannel.trySend(m) // 仅入队，由下方单一消费者串行应用
                },
                onStatus = { s -> main.post { onStatus(s) } },
                // WS 每次握手成功（含重连）后补传待发队列——覆盖冷启动分享/飞行模式恢复/断线重连
                onConnected = { flushPendingShares() },
                // 「WS 仅信号」定稿（2026-09-14）：signal(seq) → HTTP 增量拉取（媒体下载不占推送通道）
                onSignal = { seq ->
                    if (!running) return@connect
                    if (seq > 0 && seq <= AppState.lastSeq) return@connect
                    signalChannel.trySend(seq) // 单一消费者合并处理，密集 signal 只拉一轮
                })
            // 回放（增量拉取 seq>lastSeq，服务器已按 seq 过滤）：只入库不写剪贴板；
            // 失败快速重试（2s/4s），不再静默等到 30s 轮询——clear 等标记消息需尽早应用
            pullIncremental(writeClipboard = false)
            main.post { onHistoryChanged() }
            // 回放完成后补传一次（WS 连接成功但 onOpen 竞态先于队列载入时兜底）
            flushPendingShares()
        }
        // 实时消费者：回放完成后启动，串行应用 WS 消息（回放先行 + 队列 FIFO + seq 去重，
        // 杜绝 clear/慢媒体下载竞态与重放/丢失）；start 时先 cancel 旧消费者防双消费
        consumerJob?.cancel()
        consumerJob = scope.launch {
            while (isActive) {
                // signal 优先：收到信号做一轮增量拉取并清空积压信号（合并触发）
                val sig = signalChannel.tryReceive().getOrNull()
                if (sig != null) {
                    if (!running) break
                    while (signalChannel.tryReceive().getOrNull() != null) { /* 合并丢弃积压 */ }
                    pullIncremental(writeClipboard = false)
                    main.post { onHistoryChanged() }
                    continue
                }
                val m = withTimeoutOrNull(300) { wsChannel.receive() }
                if (m != null) {
                    if (!running) break
                    applySerialized(m, writeClipboard = true) // 旧服务器全量消息兼容路径
                    main.post { onHistoryChanged() }
                } else {
                    delay(200)
                }
            }
        }
        // HTTP 增量轮询兜底：境外中继对长连接不稳，signal 也可能丢；轮询保证消息不丢。
        // 「WS 仅信号」定稿后不再因 WS 已连接跳过（媒体下载移出锁后重复拉取仅幂等去重）。
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (isActive) {
                delay(30_000)
                if (!running) continue
                pullIncremental(writeClipboard = false)
                main.post { onHistoryChanged() }
            }
        }
    }

    fun stop() {
        running = false
        pollingJob?.cancel()
        pollingJob = null
        client?.close()
        client = null
    }

    /** 手动同步服务器到本地：全量拉取最近 7 天入库（不按 seq 过滤——本地删除后可从服务器找回；store 哈希去重兜底）。
     * onProgress(doneBytes, totalBytes) 按内容字节累计推进（main 线程回调），文本按内容字节、图片/文件按 media 大小。 */
    fun syncFromServer(onDone: (String) -> Unit, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val c = client
        if (c == null) {
            onDone("未连接，无法同步")
            return
        }
        scope.launch {
            var n = 0
            var maxSeq = AppState.lastSeq
            val history = c.fetchHistory(0)
            if (history == null) {
                main.post { onDone("同步失败：无法连接服务器") }
                return@launch
            }
            val totalBytes = history.sumOf { msgBytes(it) }.coerceAtLeast(1)
            var doneBytes = 0L
            var mediaFailed = 0
            history.forEach { m ->
                // 手动同步 = 全量重放找回通道：失败不中断（不 break），仅计数并保留游标供自动重试
                if (!applySerialized(m, writeClipboard = false)) mediaFailed++
                if (m.seq > maxSeq) maxSeq = m.seq
                n++
                doneBytes += msgBytes(m)
                main.post { onProgress(doneBytes, totalBytes) }
            }
            AppState.lastSeq = maxSeq
            main.post {
                onHistoryChanged()
                onProgress(totalBytes, totalBytes)
                onDone(if (mediaFailed > 0) "同步完成（处理 $n 条，$mediaFailed 条媒体下载失败，稍后自动重试）" else "同步完成（处理 $n 条）")
            }
        }
    }

    /** 条目同步字节量：文本按内容字节，图片/文件按服务器 media 大小（下载量），delete 等为 0。 */
    private fun msgBytes(m: SyncMessage): Long = when (m.type) {
        "clip_text" -> m.text?.toByteArray()?.size?.toLong() ?: 0L
        "clip_image", "clip_file" -> m.size
        else -> 0L
    }

    /** 剪贴板监听回调：读剪贴板 → 入库 → 上传（去重与上传解耦，已入库未上传的内容可补传）。 */
    fun onLocalClip() {
        android.util.Log.d("ClipSync", "onLocalClip running=$running token=${AppState.token.isNotEmpty()}")
        if (!running) return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val entry = ClipboardEvents.readClip(context, clipboard, AppState.store)
        android.util.Log.d("ClipSync", "readClip -> ${entry?.type} ${entry?.content?.take(30)}")
        if (entry == null) return
        // 同内容只同步一次（持久化）：删除条目后剪贴板内容仍在时，获焦补同步不会把它加回
        val h = when (entry.type) {
            "text" -> ClipboardEvents.contentHash(entry.content)
            "image", "file" -> AppState.store.hashForSync(entry) // 按文件内容字节，与路径无关
            else -> null
        }
        if (h != null && h == lastSyncedHash) {
            android.util.Log.d("ClipSync", "skip: same as last synced")
            return
        }
        // 剪贴板内容与上次获焦时相同则跳过：弹窗开合/切后台再回来会触发获焦，
        // 若每次都对残留内容 add→去重 touch，条目时间被反复刷新并顶到列表最前（"列表重排"现象）
        if (h != null && h == lastClipHash) {
            // 图片/文件每次 readClip 都会落盘新文件，跳过时清理避免残留
            if (entry.type == "image" || entry.type == "file") File(entry.content).delete()
            android.util.Log.d("ClipSync", "skip: clipboard unchanged")
            return
        }
        lastClipHash = h
        // 防回环：App 自己写入剪贴板的内容不上传
        if (entry.type == "text" && ClipboardEvents.suppressHash != null &&
            ClipboardEvents.contentHash(entry.content) == ClipboardEvents.suppressHash
        ) {
            ClipboardEvents.suppressHash = null
            return
        }
        AppState.store.add(entry)
        if (entry.type == "text") {
            scope.launch {
                if (upload(entry)) {
                    // 上传成功才记录，失败不标记——WS 未就绪/断线时获焦重试不会因 hash 去重被永久跳过
                    lastSyncedHash = h
                } else {
                    android.util.Log.w("ClipSync", "upload failed, enqueue for retry")
                    // 文本上传失败（WS 未就绪/断线/网络抖）→ 入持久化待发队列，WS 重连后自动补传（不丢）
                    if (h != null) enqueuePending(PendingItem(kind = "clip", type = "text", hash = h, content = entry.content))
                }
            }
        } else if (h != null) {
            // 图片/文件不上传服务器，入库即视为已处理（防删除后剪贴板内容仍在时获焦加回）
            lastSyncedHash = h
        }
        main.post { onHistoryChanged() }
    }

    /** 分享接收：入库去重，返回实际新增的条目。
     * 重复项**不清理**新落盘文件：该文件可能正被待发队列引用（先 uploadEntries 后 addShareEntries 的分享流程），
     * 清掉会让 WS 断线期的补传丢内容；遗留孤儿由下次启动 CleanupOrphanFiles 清理。 */
    fun addShareEntries(entries: List<Entry>): List<Entry> {
        val added = entries.filter { entry ->
            AppState.store.add(entry)
        }
        if (added.isNotEmpty()) main.post { onHistoryChanged() }
        return added
    }

    /** 分享内容上传受理：把每条（content=readShare 落盘路径/文本原文）入持久化待发队列，并立即 flush 一次。
     * **不再依赖 waitWsReady 一次性成败**（原缺陷）：WS 在线即达；不在线则入队保留，onConnected/回前台补传。
     * @return 是否全部条目已受理（入队成功）。 */
    suspend fun uploadEntries(entries: List<Entry>, onProgress: (Float) -> Unit = {}): Boolean {
        if (entries.isEmpty()) return false
        var okAll = true
        val shareHashes = LinkedHashSet<String>()
        for (e in entries) {
            val h = AppState.store.syncHashFor(e)
            if (h == null) {
                // syncHashFor 依赖文件存在；分享条目 readShare 已落盘，正常不会 null
                android.util.Log.w("ClipSync", "share entry hash null, skip type=${e.type}")
                okAll = false
                continue
            }
            if ((e.type == "image" || e.type == "file") && File(e.content).let { it.exists() && it.length() > AUTO_SYNC_MAX_BYTES }) {
                android.util.Log.i("ClipSync", "skip auto sync oversize type=${e.type} size=${File(e.content).length()}")
                AppState.store.findByHash(h)?.let { AppState.store.updateSyncState(it.id, SYNC_STATE_OVERSIZE) }
                main.post { onHistoryChanged() }
                continue
            }
            enqueuePending(PendingItem(kind = "clip", type = e.type, hash = h, content = e.content))
            shareHashes.add(h)
            onProgress(0f)
        }
        // 记录本次分享待追踪的条目 hash（入队即视为「待同步」，补传真正到达后由 trackShareSync 收窄刷新通知）
        if (shareHashes.isNotEmpty()) AppState.sharePendingHashes = shareHashes
        // 立即 flush 一次；失败条目保留在队列，等 onConnected/回前台补传
        flushPendingShares()
        onProgress(1f)
        return okAll
    }

    /** 上传待发队列中的单条内容/标记消息（WS 已就绪前提）。返回是否发送成功。
     * clip 文本=内容直发；clip 图片/文件=uploadMedia → sendClipMedia；delete/pin/clear=WS 广播标记。
     * 文本/文件 content 冗余存在 PendingItem（入队时已确定），DB 行删除不影响补传；
     * DB 行已无且无冗余 content、或文件缺失不可恢复 → 返回 true（视为已处理，由调用方出队），并打日志。
     * @param progressCb (本条已传字节, 本条总字节) 真实上传进度回调（图片/文件 media 上传期间逐块触发）。
     * @param displayName 通知展示用条目名（文本截断 / 文件名）。 */
    private suspend fun sendPendingItem(it: PendingItem,
                                       progressCb: ((Long, Long) -> Unit)? = null,
                                       displayName: String = it.hash): Boolean {
        val c = client ?: return false
        return when (it.kind) {
            "clip" -> {
                when (it.type) {
                    "text" -> {
                        // 文本原文优先用队列冗余 content，缺失时 DB 反查兜底
                        var text = it.content
                        if (text.isEmpty()) text = AppState.store.findByHash(it.hash)?.content ?: ""
                        if (text.isEmpty()) { android.util.Log.w("ClipSync", "pending text content gone, drop"); return true }
                        // 文本无分块进度：进入即视为传输中（全量瞬发）
                        progressCb?.invoke(0, text.toByteArray().size.toLong().coerceAtLeast(1))
                        c.sendClipText(text)
                    }
                    "image", "file" -> {
                        // 文件路径优先用队列冗余 content，缺失时 DB 反查兜底
                        var path = it.content
                        if (path.isEmpty()) path = AppState.store.findByHash(it.hash)?.content ?: ""
                        if (path.isEmpty() || !File(path).exists()) {
                            android.util.Log.w("ClipSync", "pending ${it.type} file missing, drop")
                            return true
                        }
                        uploadMediaEntry(Entry(type = it.type, content = path, source = "local", createdAt = it.addedAt), progressCb ?: { _, _ -> })
                    }
                    else -> true // 未知类型：出队避免卡死
                }
            }
            "delete" -> it.hash.isNotEmpty() && c.sendDelete(it.hash)
            "pin" -> it.hash.isNotEmpty() && c.sendPin(it.hash, it.pinned)
            "clear" -> c.sendClear()
            else -> true
        }
    }

    /** 待发队列补传（单飞）：WS 就绪时逐条发送，成功才出队；失败保留等下次触发。
     * 注意：pendingLock 不可重入——本方法只在锁外发送，发送成功后才回锁出队（见注释）。
     * 仅当有 onShareProgress 监听者（分享前台服务活跃）时逐条上报「内容名 + 条数进度 + 字节进度」，
     * 且任何结束路径（成功发完/断线未发/空队列）都抛一次结束信号 (空名,0,0)，供监听方收尾。 */
    fun flushPendingShares() {
        if (!running || AppState.token.isEmpty()) return
        // 单飞：已有 flush 在跑则置补跑标志后返回（当前轮结束会再跑，保证本轮触发被服务、结束信号不丢）
        if (!flushing.compareAndSet(false, true)) {
            flushQueued.set(true)
            return
        }
        scope.launch {
            try {
                do {
                    flushQueued.set(false)
                    flushOnce()
                } while (flushQueued.get() && running && AppState.token.isNotEmpty())
            } finally {
                flushing.set(false)
            }
        }
    }

    /** 单轮 flush 实际执行体（flushPendingShares 持单飞锁调用）。 */
    private suspend fun flushOnce() {
        val listener = onShareProgress
        val c = client
        if (c == null || !c.isConnected()) {
            // 断线未发：结束信号 index=-1 表示"未发送成功，条目留队等重连补传"
            listener?.invoke("", -1, 0, 0, 0)
            return
        }
        // 快照当前待发列表（锁内取）
        val items: List<PendingItem>
        pendingLock.withLock { items = ArrayList(pending) }
        if (items.isEmpty()) {
            listener?.invoke("", -1, 0, 0, 0) // 空队列（可能被并发 flush 发完）：无本次发送
            return
        }
        // 仅统计分享类内容（clip）用于进度展示；标记消息不占进度条
        val clipItems = items.filter { it.kind == "clip" }
        val totalClip = clipItems.size.coerceAtLeast(1)
        var sentIdx = 0 // 已开始发送的 clip 条数（含失败保留的）
        var anyOk = false
        for (it in items) {
            if (!running || AppState.token.isEmpty()) break
            val cl = client ?: break
            if (!cl.isConnected()) break
            val progressCb = if (it.kind == "clip") { done: Long, total: Long ->
                onShareProgress?.invoke(displayName(it), sentIdx + 1, totalClip, done, total)
                Unit
            } else null
            val ok = sendPendingItem(it, progressCb, displayName(it))
            if (it.kind == "clip") sentIdx++
            if (ok) {
                anyOk = true
                // 发送成功 → 出队（锁内删对应项并持久化）
                pendingLock.withLock {
                    if (pending.remove(it)) savePending()
                }
            } else {
                // 发送失败保留；仅当属「可重试网络类」时不计数，文件缺失类已在 sendPendingItem 内 drop
                android.util.Log.w("ClipSync", "flush item failed, keep: kind=${it.kind} hash=${it.hash}")
            }
        }
        // 分享补传状态追踪：本轮发出的分享条目（或已删除移出队列的）从「待追踪集合」收窄，
        // 集合空 = 分享内容真正到达服务器（或已删除）→ 把「待同步」通知升级为「已同步」
        trackShareSync()
        // 结束信号：index=0 表示本轮有成功发送；index=-1 表示全未发出（条目留队）
        listener?.invoke("", if (anyOk) 0 else -1, 0, 0, 0)
    }

    /** 分享补传状态追踪（见 AppState.sharePendingHashes）：把已经不在待发队列（已发送成功或已删除移出）
     * 的分享条目 hash 从待追踪集合收窄；集合清空且存在「待同步」通知时，刷新为「已同步」。
     * 仅在 flushOnce 队列非空轮次调用（队列空时早退，避免误清空未入队的待追踪集合）。 */
    private suspend fun trackShareSync() {
        val tracked = AppState.sharePendingHashes
        if (tracked.isEmpty()) return
        val pendingClip: Set<String>
        pendingLock.withLock {
            pendingClip = pending.filter { it.kind == "clip" }.map { it.hash }.toSet()
        }
        val stillAwaiting = tracked.intersect(pendingClip)
        AppState.sharePendingHashes = stillAwaiting
        if (stillAwaiting.isEmpty() && AppState.shareNotifAwaiting) {
            AppState.shareNotifAwaiting = false
            ShareUploadService.markSynced(context)
        }
    }

    /** 通知展示用的条目名：图片/文件=文件名，文本=去换行截断前 30 字，标记消息=空。 */
    private fun displayName(it: PendingItem): String = when {
        it.type == "image" || it.type == "file" -> it.content.substringAfterLast('/')
        it.type == "text" -> it.content.replace('\n', ' ').take(30)
        else -> ""
    }

    /** 入队一条待发内容/标记（持久化）。重复内容 hash 已存在则不重复入队。 */
    private fun enqueuePending(item: PendingItem) {
        scope.launch {
            pendingLock.withLock {
                // 同 hash + 同 kind 已存在则跳过（防重复入队）；delete 覆盖同 hash clip/pin（先入队 delete 语义）
                val dup = pending.any { it.kind == item.kind && it.hash == item.hash && it.pinned == item.pinned }
                if (!dup) {
                    pending.add(item)
                    if (pending.size > 50) pending.removeAt(0) // 上限 50，超出丢最旧
                    savePending()
                }
            }
            // 入队后立即尝试一次（WS 在线即达）；失败保留等 onConnected/回前台补传
            flushPendingShares()
        }
    }

    /** 从待发队列移除指定 hash 的所有条目（clip/delete；removePins=true 时含 pin）。
     * 本机/远端彻底删除、清空防回潮时调用。 */
    private fun removePendingByHash(hash: String, removePins: Boolean) {
        if (hash.isEmpty()) return
        scope.launch {
            pendingLock.withLock {
                val before = pending.size
                pending.removeAll { it.hash == hash && (removePins || it.kind != "pin") }
                if (pending.size != before) savePending()
            }
        }
    }

    /** 清空待发队列（logout/远端 clear 用）。 */
    private fun clearPending() {
        scope.launch {
            pendingLock.withLock {
                pending.clear()
                savePending()
            }
        }
    }

    /** 从 prefs 载入待发队列（启动时同步调用，先于任何 flush，避免队列未载入就空跑）。 */
    private fun loadPending() {
        if (pending.isNotEmpty()) return // 已载入
        pending.addAll(AppState.decodePending(AppState.prefs.getString(AppState.PENDING_KEY, null)))
        if (pending.isNotEmpty()) android.util.Log.i("ClipSync", "loaded pending ${pending.size}")
    }

    /** 待发队列持久化到 prefs（须持 pendingLock 调用）。 */
    private fun savePending() {
        AppState.prefs.edit().putString(AppState.PENDING_KEY, AppState.encodePending(pending)).apply()
    }

    /** 上传图片/文件条目：字节存服务器媒体库 → WS 广播 clip_image/clip_file（Windows 端下载媒体入库粘贴）。
     * onProgress(uploaded,total) 转发自 OkHttp 写请求体回调（用于分享进度条实时显示）。 */
    private suspend fun uploadMediaEntry(entry: Entry,
                                         onProgress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
        val c = client ?: return false
        if (entry.type != "image" && entry.type != "file") return false
        val f = File(entry.content)
        if (!f.exists()) return false
        val bytes = f.readBytes()
        repeat(3) { attempt ->
            val mediaId = c.uploadMedia(bytes, onProgress)
            if (mediaId == null) {
                android.util.Log.w("ClipSync", "uploadMedia attempt ${attempt + 1} failed")
                delay(3000)
                return@repeat
            }
            // 图片/文件都用文件名（可读，避免另一端显示 UUID/哈希名）
            val name = f.name
            if (c.sendClipMedia(if (entry.type == "image") "clip_image" else "clip_file",
                    mediaId, name, bytes.size.toLong())) return true
            delay(3000)
        }
        return false
    }

    /** App 获焦（打开/回前台）：上传手机当前剪贴板 + 增量拉取服务器新消息（补 WS 离线期间错过的电脑端内容）。
     * delete 只来自彻底删除，任何同步（自动/手动）都应用。 */
    fun onAppForeground() {
        onLocalClip()
        val c = client ?: return
        scope.launch {
            // 失败快速重试 1 次：获焦仅一次机会，境外中继瞬时失败会让 clear 延迟到二次进入才生效
            val history = fetchHistoryRetry(c, AppState.lastSeq, attempts = 2)
            history?.forEach { m -> applySerialized(m, writeClipboard = true) }
            main.post { onHistoryChanged() }
            // 回前台一并补传待发队列（WS 断线期间入队的分享内容在此补发）
            flushPendingShares()
        }
    }

    /** 最近一次同步的内容哈希（持久化，删除后防获焦补同步加回）。 */
    private var lastSyncedHash: String?
        get() = AppState.prefs.getString("LastSyncedHash", null)
        set(v) = AppState.prefs.edit().putString("LastSyncedHash", v).apply()

    /** 上次获焦时剪贴板内容的哈希（内存去重：剪贴板未变则跳过，防弹窗/回前台反复 touch 移顶）。 */
    private var lastClipHash: String? = null

    /** 上传手机剪贴板文本到服务器；WS 未连上时延迟重试 3 次，全部失败返回 false（调用方不标记已同步）。 */
    private suspend fun upload(entry: Entry): Boolean {
        val c = client ?: return false
        // 手机端只同步文字；图片/文件仅存本地历史（用户场景：电脑端复制图片/文件同步过来）
        if (entry.type != "text") return false
        // 启动窗口期 WS 未连上时延迟重试，避免入库但丢上传
        repeat(3) { attempt ->
            if (c.sendClipText(entry.content)) return true
            android.util.Log.w("ClipSync", "upload attempt ${attempt + 1} failed (ws not ready?)")
            delay(3000)
        }
        return false
    }

    /** 删除条目：本地删除或彻底删除（本地按 id 删保证删掉；服务器按内容哈希删并广播到其他设备）。
     * 同步 hash 必须在删除前确定（删除会删文件，之后读不到）；用入库原始 hash 而非重读当前文件（文件被改写后仍正确）。
     * 彻底删除：先移出待发队列中该内容的 clip 条目，再尝试发 delete（失败入队补发）——防内容补传先于删除发出导致回潮。 */
    fun deleteEntry(entry: Entry, fully: Boolean) {
        val store = AppState.store
        val syncHash = store.syncHashFor(entry)
        // 本机删除：同步移出待发队列中同 hash 的 clip 条目（防补传把已删内容重发）
        if (syncHash != null) removePendingByHash(syncHash, removePins = true)
        store.delete(entry.id)
        if (fully) {
            val hash = syncHash
            if (hash != null) {
                scope.launch {
                    val c = client
                    var sent = false
                    if (c != null) {
                        repeat(3) { attempt ->
                            if (c.sendDelete(hash)) { sent = true; return@repeat }
                            delay(3000)
                        }
                    }
                    if (!sent) {
                        android.util.Log.w("ClipSync", "delete send failed, enqueue for retry")
                        // 彻底删除标记入队补发：WS 未连/断线时删除也会最终到达（对齐 Windows PendingSync）
                        enqueuePending(PendingItem(kind = "delete", hash = hash))
                    }
                }
            }
        }
        main.post { onHistoryChanged() }
    }

    /** 置顶/取消置顶：本地设置 + 发 pin 消息（跨端同步）。用入库原始 hash，文件被改写后仍正确。失败入队补发。 */
    fun setPinned(entry: Entry, pinned: Boolean) {
        val store = AppState.store
        store.setPinned(entry.id, pinned)
        val hash = store.syncHashFor(entry)
        scope.launch {
            val c = client
            var sent = false
            if (c != null && hash != null) {
                repeat(3) { attempt ->
                    if (c.sendPin(hash, pinned)) { sent = true; return@repeat }
                    delay(3000)
                }
            }
            if (!sent && hash != null) {
                android.util.Log.w("ClipSync", "pin send failed, enqueue for retry")
                enqueuePending(PendingItem(kind = "pin", hash = hash, pinned = pinned))
            }
        }
        main.post { onHistoryChanged() }
    }

    /** fetchHistory 失败快速重试（指数间隔），避免单次瞬时失败把 clear/delete 标记拖到 30s 轮询才应用。 */
    private suspend fun fetchHistoryRetry(c: SyncClient, since: Long, attempts: Int = 3): List<SyncMessage>? {
        var hist = c.fetchHistory(since)
        var wait = 2000L
        for (i in 1 until attempts) {
            if (hist != null) return hist
            delay(wait)
            wait *= 2
            hist = c.fetchHistory(since)
        }
        return hist
    }

    /** 媒体下载失败的消息 seq → 累计失败次数：不推进 lastSeq，重连补拉/轮询自然重试；
     * 超限放弃并推进游标，防一条坏消息永久卡死增量同步（对齐 Windows 端）。 */
    private val mediaFailSeqs = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /** 串行应用远程消息：锁内做 seq 去重 + 入库（+剪贴板写入），WS 队列/回放/手动同步共用，杜绝并发竞态。
     * @return false = 媒体下载失败且未达放弃上限（lastSeq 未推进，调用方应停止本轮回放留待重试）。 */
    private suspend fun applySerialized(m: SyncMessage, writeClipboard: Boolean): Boolean {
        return applyLock.withLock {
            if (m.seq > 0 && m.seq <= AppState.lastSeq) return@withLock true
            val ok = applyRemote(m, writeClipboard)
            if (!ok && m.seq > 0) {
                val fails = mediaFailSeqs.merge(m.seq, 1) { a, b -> a + b } ?: 1
                if (fails < MEDIA_FAIL_MAX) {
                    android.util.Log.w("ClipSync", "media apply failed ($fails): seq=${m.seq}, keep lastSeq=${AppState.lastSeq} for retry")
                    return@withLock false
                }
                android.util.Log.e("ClipSync", "media apply final failure: seq=${m.seq} (server media kept, manual sync can recover)")
                mediaFailSeqs.remove(m.seq)
            }
            if (m.seq > AppState.lastSeq) AppState.lastSeq = m.seq
            ok
        }
    }

    /** @return false = 图片/文件媒体字节下载失败（未入库），调用方据此决定是否推进 lastSeq。 */
    private suspend fun applyRemote(m: SyncMessage, writeClipboard: Boolean): Boolean {
        android.util.Log.d("ClipSync", "applyRemote ${m.type} seq=${m.seq} writeClip=$writeClipboard")
        val store = AppState.store
        val c = client ?: return true
        when (m.type) {
            "delete" -> {
                val hash = m.hash ?: return true
                // 远端彻底删除到达：清掉待发队列中同 hash 的 clip/delete/pin 条目，
                // 防补传把已彻底删除内容重发 = 回潮（pin 也清，防被删内容受 pin 保护）
                removePendingByHash(hash, removePins = true)
                store.deleteByHash(hash)
                main.post { onHistoryChanged() }
            }
            "pin" -> {
                val hash = m.hash ?: return true
                store.setPinnedByHash(hash, m.pinned == true)
                main.post { onHistoryChanged() }
            }
            "clear" -> {
                // 远端清空到达：清空整个待发队列（防清空后补传回潮）
                scope.launch {
                    pendingLock.withLock {
                        pending.clear()
                        savePending()
                    }
                }
                store.clear()
                main.post { onHistoryChanged() }
            }
            "clip_text" -> {
                val text = m.text ?: return true
                // 自己发的消息（HTTP 轮询/重连补拉会把本设备历史拉回来）标 source=local，
                // 否则本机历史会以 pc 身份重复入库（与 Windows 端对齐的修复）
                val src = if (m.originDeviceId == AppState.deviceId) "local" else "pc"
                val entry = Entry(type = "text", content = text, source = src,
                    createdAt = if (m.ts > 0) m.ts / 1000 else System.currentTimeMillis() / 1000)
                store.addIfAbsent(entry)
                if (writeClipboard) ClipboardEvents.writeClip(context, entry, store)
            }
            "clip_image" -> {
                val id = m.mediaId?.toLongOrNull() ?: return true
                val bytes = downloadMediaRetry(c, id) ?: return false
                // 用服务器传来的名称（Windows 端 image_{id}.png），不显示 UUID 哈希名
                val path = store.saveRemoteFile(m.name ?: "image.png", bytes)
                val src = if (m.originDeviceId == AppState.deviceId) "local" else "pc"
                val entry = Entry(type = "image", content = path, source = src,
                    thumb = store.makeThumb(bytes),
                    createdAt = if (m.ts > 0) m.ts / 1000 else System.currentTimeMillis() / 1000)
                if (!store.addIfAbsent(entry)) File(path).delete()
                if (writeClipboard) ClipboardEvents.writeClip(context, entry, store)
            }
            "clip_file" -> {
                val id = m.mediaId?.toLongOrNull() ?: return true
                val bytes = downloadMediaRetry(c, id) ?: return false
                val path = store.saveRemoteFile(m.name ?: "file.bin", bytes)
                val src = if (m.originDeviceId == AppState.deviceId) "local" else "pc"
                val entry = Entry(type = "file", content = path, source = src,
                    createdAt = if (m.ts > 0) m.ts / 1000 else System.currentTimeMillis() / 1000)
                if (!store.addIfAbsent(entry)) File(path).delete()
                if (writeClipboard) ClipboardEvents.writeClip(context, entry, store)
            }
        }
        return true
    }

    /** 手动强制同步指定条目（含 >25MB 超限媒体），流式上传不整份读入内存。 */
    fun forceSyncEntry(entry: Entry, onDone: (String) -> Unit) {
        val c = client
        if (c == null) {
            onDone("未连接，无法同步")
            return
        }
        AppState.store.updateSyncState(entry.id, SYNC_STATE_SYNCING)
        main.post { onHistoryChanged() }
        scope.launch {
            val ok = when (entry.type) {
                "text" -> c.sendClipText(entry.content)
                "image", "file" -> {
                    val f = File(entry.content)
                    if (!f.exists()) {
                        false
                    } else {
                        val id = c.uploadMediaFile(f)
                        if (id == null) false
                        else c.sendClipMedia(if (entry.type == "image") "clip_image" else "clip_file", id, f.name, f.length())
                    }
                }
                else -> false
            }
            AppState.store.updateSyncState(entry.id, if (ok) SYNC_STATE_MANUAL_SYNCED else SYNC_STATE_OVERSIZE)
            main.post {
                onHistoryChanged()
                onDone(if (ok) "已同步到服务器" else "同步失败，请稍后重试")
            }
        }
    }

    /** 媒体下载指数退避重试（1s/2s/4s）：境外中继抖动下单次 GET /api/media 易失败，
     * 旧版静默 null 直接丢消息且零日志（2026-09-13 手机图片同步丢失根因，与 Windows 端对齐）。 */
    private suspend fun downloadMediaRetry(c: SyncClient, id: Long, attempts: Int = 3): ByteArray? {
        var wait = 1000L
        for (i in 1..attempts) {
            val bytes = c.downloadMedia(id)
            if (bytes != null && bytes.isNotEmpty()) return bytes
            android.util.Log.w("ClipSync", "downloadMedia id=$id attempt $i/$attempts failed")
            if (i < attempts) { delay(wait); wait *= 2 }
        }
        return null
    }
}
