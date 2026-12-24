using System.Collections.Concurrent;
using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace ClipboardTool;

/// <summary>
/// 多端同步编排：本地捕获→上传；远端消息→入库（source=phone）。
/// 仅入历史、不写系统剪贴板（无回环）；文本直发，图片/文件先上传媒体再发引用。
/// </summary>
public sealed class SyncService : IDisposable
{
    /// <summary>默认自动同步媒体/文件大小上限：25 MiB。超过此大小仅存本地，需在列表页快捷菜单手动点击同步。</summary>
    public const long AutoSyncMaxBytes = 25L * 1024 * 1024;
    public const string SyncStateOversize = "local_only_oversize";
    public const string SyncStateSyncing = "syncing";
    public const string SyncStateManualSynced = "manual_synced";

    /// <summary>同步服务器双镜像（域名 HTTPS 优先 + IP 直连兜底，与更新服务同域名）。</summary>
    public static readonly string[] DefaultMirrors = ["https://code.starry0214.one/sync", "https://107.175.228.83:8081"];

    private readonly ClipboardStore _store;
    private readonly ClipboardMonitor _monitor;
    private readonly Settings _settings;
    private readonly string _filesDir;
    // 与 ClipboardMonitor 捕获入库一致：中文文件名保留原字符，列表关键词搜索的 content LIKE 才能命中同步下来的多文件组。
    private static readonly JsonSerializerOptions FilePathJsonOptions = new()
    {
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };
    private SyncClient? _client;
    private CancellationTokenSource? _cts;
    private volatile bool _running;
    /// <summary>WS 断开期间 HTTP 增量轮询兜底（境外中继对长连接不稳，轮询保证消息不丢）。</summary>
    private System.Threading.Timer? _pollTimer;
    private const int PollIntervalMs = 30_000;
    /// <summary>待补发标记消息队列（clear/delete/pin 均幂等可重发）：WS 断线时先入队，连接恢复后自动补发；持久化防重启丢失。</summary>
    private readonly PendingQueue _pendingOut = new();

    /// <summary>内容条目补传队列（text/image/file 上传失败后入队），与标记队列分开防大文件阻塞标记（见 EnqueueClip）。</summary>
    private readonly PendingQueue _pendingClips = new();
    /// <summary>补发串行锁：防并发 flush 双发。</summary>
    private readonly SemaphoreSlim _flushLock = new(1, 1);
    /// <summary>持久化队列写锁：Enqueue（调用线程）与 Flush（后台）并发写 settings 时串行化。</summary>
    private readonly object _saveLock = new();
    private bool _pendingLoaded;
    /// <summary>回放/轮询串行锁：启动回放、重连补拉、断线轮询三路并发时，防两条路径同时下载同一媒体、
    /// 或一条路径 seq 停顿把另一条已推进的 lastSeq 拽回导致重复回放。</summary>
    private readonly SemaphoreSlim _replayLock = new(1, 1);
    /// <summary>媒体下载失败的消息（图片/文件字节没拿到）。不推进 lastSeq——下次重连/轮询按 seq>lastSeq
    /// 自然重试；超过上限则放弃并推进游标，防永久卡死后续增量同步。</summary>
    private readonly ConcurrentDictionary<long, int> _mediaFailSeqs = new();
    private const int MediaFailMax = 5;

    /// <summary>线程安全的 FIFO 待发队列；支持在原位更新队首（保留失败项在队首的原有顺序）。</summary>
    private sealed class PendingQueue
    {
        private readonly LinkedList<string> _items = new();
        public void Enqueue(string value) { lock (_items) _items.AddLast(value); }
        public void Clear() { lock (_items) _items.Clear(); }
        public string[] Snapshot() { lock (_items) return _items.ToArray(); }
        public bool TryPeek(out string? value)
        {
            lock (_items)
            {
                if (_items.First is null) { value = null; return false; }
                value = _items.First.Value; return true;
            }
        }
        public bool TryDequeue()
        {
            lock (_items)
            {
                if (_items.First is null) return false;
                _items.RemoveFirst(); return true;
            }
        }
        /// <summary>仅当队首仍是 expected 时原位替换为 replacement，不改变 FIFO 位置。</summary>
        public bool TryReplaceHead(string expected, string replacement)
        {
            lock (_items)
            {
                var first = _items.First;
                if (first is null || !string.Equals(first.Value, expected, StringComparison.Ordinal)) return false;
                first.Value = replacement;
                return true;
            }
        }
    }

    public SyncService(ClipboardStore store, ClipboardMonitor monitor, Settings settings, string dataDir)
    {
        _store = store;
        _monitor = monitor;
        _settings = settings;
        _filesDir = Path.Combine(dataDir, "files");
        Directory.CreateDirectory(_filesDir);
    }

    public event Action<string>? StatusChanged;
    public event Action? HistoryChanged;
    public bool LoggedIn => !string.IsNullOrEmpty(_settings.SyncToken);

    private void NotifyHistoryChanged() => HistoryChanged?.Invoke();

    /// <summary>获取图片/文件条目字节大小（优先查 FileInfo.Length，不读取文件内容）。</summary>
    public static long GetEntryByteSize(Entry entry)
    {
        if (entry.Image is not null)
            return entry.Image.Length;
        if (entry.Type == "files")
        {
            // 多文件组：累加所有存在文件的大小；都不存在时回退入库记录（或调用方传入）的 FileSize
            var paths = ClipboardStore.ParseFilePaths(entry);
            long total = 0;
            var found = false;
            foreach (var path in paths)
            {
                if (string.IsNullOrEmpty(path) || !File.Exists(path))
                    continue;
                try
                {
                    total += new FileInfo(path).Length;
                    found = true;
                }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
            return found ? total : entry.FileSize;
        }
        if (!string.IsNullOrEmpty(entry.Content) && File.Exists(entry.Content))
        {
            try { return new FileInfo(entry.Content).Length; }
            catch (IOException) { }
        }
        return entry.FileSize;
    }

    /// <summary>日志用条目名称：多文件组用「首文件名 等 N 个文件」，其余用文件名。</summary>
    private static string EntryDisplayName(Entry entry) =>
        entry.Type == "files"
            ? ClipboardStore.FormatFilesDisplay(ClipboardStore.ParseFilePaths(entry))
            : Path.GetFileName(entry.Content);

    /// <summary>最近一次操作的状态文本（登录/注册失败原因等）。</summary>
    public string StatusText { get; private set; } = "";
    public string AccountName => _settings.SyncUsername;
    public string DeviceName => _settings.SyncDeviceName;

    /// <summary>以 FileShare.ReadWrite 读取文件全部字节：WPS 等以 ReadWrite 访问 + FileShare.Read
    /// 独占写打开文件时，File.ReadAllBytes 的 FileShare.Read 共享声明会冲突导致读失败（2026-08-20 实测）。</summary>
    private static byte[] ReadAllBytes(string path)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
        using var ms = new MemoryStream();
        fs.CopyTo(ms);
        return ms.ToArray();
    }

    private static async Task<byte[]> ReadAllBytesAsync(string path)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
        using var ms = new MemoryStream();
        await fs.CopyToAsync(ms);
        return ms.ToArray();
    }

    private string BaseUrl
    {
        get
        {
            if (!string.IsNullOrEmpty(_settings.SyncServerOverride))
                return _settings.SyncServerOverride;
            return DefaultMirrors[0];
        }
    }

    /// <summary>登录/注册镜像序列：自建服务器 override 优先（单镜像），否则全部默认镜像
    /// （域名中继断链时直连 IP 仍可登录，2026-09-14）。</summary>
    private IReadOnlyList<string> LoginMirrors() =>
        string.IsNullOrEmpty(_settings.SyncServerOverride)
            ? DefaultMirrors
            : new[] { _settings.SyncServerOverride };

    private void SetStatus(string s)
    {
        StatusText = s;
        StatusChanged?.Invoke(s);
    }

    public async Task<bool> LoginAsync(string username, string password, string deviceName)
    {
        var cred = await SyncClient.LoginAsync(LoginMirrors(), username, password, deviceName);
        if (cred is null)
        {
            SetStatus("登录失败：账号不存在或密码错误");
            return false;
        }
        _settings.SyncUsername = username;
        _settings.SyncToken = cred.Value.Token;
        _settings.SyncDeviceId = cred.Value.DeviceId;
        _settings.SyncDeviceName = deviceName;
        _settings.Save();
        SetStatus("已登录");
        return true;
    }

    public async Task<bool> RegisterAsync(string username, string password, string deviceName)
    {
        var cred = await SyncClient.RegisterAsync(LoginMirrors(), username, password, deviceName);
        if (cred is null)
        {
            SetStatus("注册失败：无法连接服务器");
            return false;
        }
        _settings.SyncUsername = username;
        _settings.SyncToken = cred.Value.Token;
        _settings.SyncDeviceId = cred.Value.DeviceId;
        _settings.SyncDeviceName = deviceName;
        _settings.Save();
        SetStatus("已注册并登录");
        return true;
    }

    public void Logout()
    {
        _cts?.Cancel();
        if (_client is not null)
        {
            _client.MessageReceived -= OnRemoteMessage;
            _client.Signaled -= OnSignal;
            _client.Reconnected -= OnReconnected;
            _client.Dispose();
        }
        _client = null;
        _settings.SyncToken = "";
        // 清空待补发队列：消息属于旧账号，不能串发到新账号
        ClearPending();
        _settings.Save();
        SetStatus("未登录");
    }

    public async Task StartAsync()
    {
        if (_running || !LoggedIn)
        {
            Log.Info($"同步未启动: running={_running}, loggedIn={LoggedIn}");
            return;
        }
        _running = true;
        _cts = new CancellationTokenSource();
        _client = new SyncClient(DefaultMirrors, _settings.SyncToken, _settings.SyncDeviceName);
        _client.MessageReceived += OnRemoteMessage;
        _client.Signaled += OnSignal; // 「WS 仅信号」定稿：signal(seq) → HTTP 增量拉取应用
        _client.Reconnected += OnReconnected;
        _monitor.EntryCaptured += OnLocalCaptured;
        LoadPending(); // 载入上次断线/退出遗留的待补发消息
        // WS 断开期间 HTTP 增量轮询兜底：境外 TCP 中继对长连接不稳定，WS 可能长时间连不上，
        // 轮询保证消息不因 WS 断线而丢失（WS 恢复后实时推送接管，轮询自动跳过）
        _pollTimer?.Dispose();
        _pollTimer = new System.Threading.Timer(_ => PollWhenDisconnected(),
            null, PollIntervalMs, PollIntervalMs);
        SetStatus("连接中…");
        try
        {
            var history = await _client.FetchHistoryAsync();
            if (history is not null)
            {
                await _replayLock.WaitAsync();
                try
                {
                    long maxSeq = _settings.SyncLastSeq;
                    foreach (var m in history)
                    {
                        if (m.Seq > 0 && m.Seq <= _settings.SyncLastSeq)
                            continue; // 已处理过（跨重启去重）
                        var ok = await ApplyRemote(m, isReplay: true); // delete 只来自彻底删除，任何同步都应用
                        if (!ok && m.Seq > 0)
                        {
                            var fails = _mediaFailSeqs.AddOrUpdate(m.Seq, 1, (_, n) => n + 1);
                            if (fails < MediaFailMax)
                            {
                                Log.Error($"同步媒体入库失败(第 {fails} 次): seq={m.Seq}，保持 lastSeq={_settings.SyncLastSeq} 等待重试");
                                break; // seq 有停顿：后面的消息留待补拉重试
                            }
                            Log.Error($"同步媒体入库最终失败: seq={m.Seq}（服务器 media 仍在，手动同步可找回）");
                            _mediaFailSeqs.TryRemove(m.Seq, out _);
                        }
                        if (m.Seq > maxSeq)
                            maxSeq = m.Seq;
                    }
                    if (maxSeq > _settings.SyncLastSeq)
                    {
                        _settings.SyncLastSeq = maxSeq;
                        _settings.Save();
                    }
                }
                finally
                {
                    _replayLock.Release();
                }
            }
            _ = _client.ConnectAsync(_cts.Token);
            SetStatus("已连接");
            Log.Info($"同步已连接: base={BaseUrl}, history={history?.Count ?? -1}, lastSeq={_settings.SyncLastSeq}");
        }
        catch (Exception ex)
        {
            Log.Error("同步启动失败", ex);
            SetStatus("连接失败");
            _running = false;
        }
    }

    public async Task StopAsync()
    {
        _running = false;
        _monitor.EntryCaptured -= OnLocalCaptured;
        _pollTimer?.Dispose();
        _pollTimer = null;
        _cts?.Cancel();
        if (_client is not null)
        {
            _client.MessageReceived -= OnRemoteMessage;
            _client.Signaled -= OnSignal;
            _client.Reconnected -= OnReconnected;
            _client.Dispose();
        }
        _client = null;
        SetStatus("已停用");
        await Task.CompletedTask;
    }

    /// <summary>WS 断开期间与 signal 推送不可靠时，定期 HTTP 增量拉取兜底，保证消息不丢。</summary>
    private void PollWhenDisconnected()
    {
        if (!_running || _client is null)
            return;
        // 「WS 仅信号」定稿后不再因 WS 已连接而跳过：媒体下载移出串行锁后重复拉取代价仅为幂等去重，
        // 30s 兜底顺带覆盖「signal 丢失/媒体重试挂起」两类漏网（seq 游标天然防重复应用）。
        OnReconnected();
    }

    /// <summary>收到服务器 signal(seq)：走 HTTP 增量拉取应用真实内容（媒体下载不再占用 WS 通道）。
    /// 合并触发：signal 密集到达时只跑一轮拉取（_pullPending），且与重连补拉共用互斥。</summary>
    private int _pullPending;
    private void OnSignal(long seq)
    {
        if (!_running || _client is null)
            return;
        Log.Info($"同步收到信号: seq={seq}");
        System.Threading.Interlocked.Exchange(ref _pullPending, 1);
        _ = Task.Run(async () =>
        {
            // 已有回放在跑则让路（其完成后会检查 _pullPending 自行续跑）
            if (!await _replayLock.WaitAsync(0))
                return;
            try
            {
                while (System.Threading.Interlocked.Exchange(ref _pullPending, 0) == 1)
                    await PullIncrementalAsync("signal");
            }
            finally
            {
                _replayLock.Release();
            }
        });
    }

    private void OnLocalCaptured(Entry entry)
    {
        if (!_running || _client is null)
            return;
        _ = Task.Run(async () =>
        {
            try
            {
                switch (entry.Type)
                {
                    case "text":
                        var sent = await _client.SendClipAsync(entry.Content);
                        if (!sent)
                        {
                            Log.Error($"同步文本发送失败，已入补发队列: {entry.Content[..Math.Min(entry.Content.Length, 50)]}");
                            EnqueueClip(JsonSerializer.Serialize(new { type = "clip_text", payload = new { text = entry.Content }, entryId = entry.Id }));
                        }
                        else
                            Log.Info($"同步文本已发送: {entry.Content.Length} 字符");
                        break;
                    case "image":
                    case "file":
                    case "files":
                        var size = GetEntryByteSize(entry);
                        if (size > AutoSyncMaxBytes)
                        {
                            _store.UpdateSyncState(entry.Id, SyncStateOversize);
                            entry.SyncState = SyncStateOversize;
                            entry.FileSize = size;
                            Log.Info($"默认跳过 >25MiB 媒体自动同步: {entry.Type} {EntryDisplayName(entry)} {size} 字节");
                            NotifyHistoryChanged();
                            break;
                        }
                        await UploadAndSendAsync(entry, ignoreSizeLimit: false);
                        break;
                }
            }
            catch (Exception ex)
            {
                Log.Error("同步上传失败", ex);
            }
        });
    }

    /// <summary>用户从列表快捷菜单手动点击“同步到服务器”：绕过 25 MiB 默认拦截，仅本次有效，失败不入自动补传队列。</summary>
    public async Task<(bool Ok, string Message)> ForceSyncEntryAsync(Entry entry)
    {
        if (!_running || _client is null)
            return (false, "未连接，无法同步");
        if (entry.Type == "text")
        {
            var sent = await _client.SendClipAsync(entry.Content);
            return sent ? (true, "已同步到服务器") : (false, "同步失败，请稍后重试");
        }
        var size = GetEntryByteSize(entry);
        var wasOversize = size > AutoSyncMaxBytes || entry.SyncState == SyncStateOversize;
        _store.UpdateSyncState(entry.Id, SyncStateSyncing);
        NotifyHistoryChanged();
        try
        {
            var ok = await UploadAndSendAsync(entry, ignoreSizeLimit: true);
            if (ok)
            {
                _store.UpdateSyncState(entry.Id, SyncStateManualSynced);
                NotifyHistoryChanged();
                return (true, "已同步到服务器");
            }
            _store.UpdateSyncState(entry.Id, wasOversize ? SyncStateOversize : "");
            NotifyHistoryChanged();
            return (false, "同步失败，请检查网络后重试");
        }
        catch (Exception ex)
        {
            Log.Error("手动强制同步异常", ex);
            _store.UpdateSyncState(entry.Id, wasOversize ? SyncStateOversize : "");
            NotifyHistoryChanged();
            return (false, $"同步失败：{ex.Message}");
        }
    }

    private async Task<bool> UploadAndSendAsync(Entry entry, long? knownMediaId = null, bool ignoreSizeLimit = false,
        IReadOnlyDictionary<string, SyncFileItem>? uploadedFiles = null)
    {
        var size = GetEntryByteSize(entry);
        if (!ignoreSizeLimit && size > AutoSyncMaxBytes)
        {
            _store.UpdateSyncState(entry.Id, SyncStateOversize);
            NotifyHistoryChanged();
            Log.Info($"跳过 >25MiB 媒体自动同步/补传: {entry.Type} {EntryDisplayName(entry)} {size} 字节");
            return true; // 自动补传队列遇到历史遗留 25MB+ 条目时出队，避免后台偷跑
        }
        if (entry.Type == "files")
        {
            var filesResult = await UploadAndSendFilesAsync(entry, ignoreSizeLimit, uploadedFiles);
            if (!filesResult.Ok && filesResult.PendingJson is not null)
                EnqueueClip(filesResult.PendingJson);
            return filesResult.Ok;
        }

        string? filePath = !string.IsNullOrEmpty(entry.Content) && File.Exists(entry.Content) ? entry.Content : null;
        byte[]? memBytes = null;
        if (filePath is null)
        {
            if (entry.Type == "image")
            {
                var full = _store.GetById(entry.Id);
                memBytes = full?.Image;
                if (memBytes is null && full is not null && !string.IsNullOrEmpty(full.Content) && File.Exists(full.Content))
                    filePath = full.Content;
            }
            if (filePath is null && memBytes is null)
            {
                // 源文件被删/移动后无内容可传，返回 true 出队防永久堵住补传队列
                Log.Error($"同步读取文件失败，放弃补传: {entry.Type} {entry.Content}");
                return true;
            }
        }
        if (filePath is not null)
        {
            try { size = new FileInfo(filePath).Length; }
            catch (Exception ex)
            {
                Log.Error($"同步读取文件信息失败，放弃补传: {entry.Type} {filePath} {ex.GetType().Name}");
                return true;
            }
        }
        else
        {
            size = memBytes!.Length;
        }
        if (size == 0)
        {
            Log.Error($"同步文件为空，放弃补传: {entry.Type} {entry.Content}");
            return true;
        }
        if (!ignoreSizeLimit && size > AutoSyncMaxBytes)
        {
            _store.UpdateSyncState(entry.Id, SyncStateOversize);
            NotifyHistoryChanged();
            return true;
        }

        var name = Path.GetFileName(entry.Content);
        var type = entry.Type == "image" ? "clip_image" : "clip_file";
        // 指数退避重试：1s/2s/4s/8s/16s；手动强制同步（ignoreSizeLimit=true）失败不回流自动补传队列。
        long? mediaId = knownMediaId;
        if (mediaId is null)
        {
            for (var attempt = 0; attempt < 5 && mediaId is null; attempt++)
            {
                if (attempt > 0)
                    await Task.Delay(TimeSpan.FromSeconds(1 << attempt));
                mediaId = filePath is not null
                    ? await _client!.UploadMediaFileAsync(filePath, size)
                    : await _client!.UploadMediaAsync(memBytes!);
                if (mediaId is null)
                    Log.Error($"同步上传媒体失败(第 {attempt + 1} 次): {type} {name} {size} 字节");
            }
        }
        if (mediaId is null)
        {
            if (!ignoreSizeLimit)
                EnqueueClip(ClipJson(entry));
            Log.Error($"同步上传媒体最终失败{(ignoreSizeLimit ? "（手动模式不入自动队列）" : "，已入补发队列")}: {type} {name} {size} 字节");
            return false;
        }
        for (var attempt = 0; attempt < 5; attempt++)
        {
            if (await _client!.SendClipAsync(type, mediaId.Value, name, size))
            {
                Log.Info($"同步上传成功: {type} {name} {size} 字节, mediaId={mediaId}");
                return true;
            }
            Log.Error($"同步 clip_file 消息发送失败(第 {attempt + 1} 次): {type} {name}（媒体已上传）");
            await Task.Delay(TimeSpan.FromSeconds(1 << attempt));
        }
        if (!ignoreSizeLimit)
            EnqueueClip(ClipJson(entry, mediaId));
        Log.Error($"同步 clip_file 消息最终失败{(ignoreSizeLimit ? "（手动模式不入自动队列）" : "，已入补发队列")}: {type} {name}（mediaId={mediaId} 已上传，勿重传）");
        return false;
    }

    private sealed record FilesUploadResult(bool Ok, string? PendingJson);

    /// <summary>多文件组上传：逐文件流式算 SHA-256 并流式上传媒体（带指数退避重试），任一文件缺失/不可读/上传失败则整组失败。
    /// 已拿到 mediaId 的项随待传 JSON 的 retryItems 持久化，重试时按路径复用、避免重复上传大文件。
    /// PendingJson 非空表示失败且应入待传队列（手动强制同步时为 null，不自动入队）。</summary>
    private async Task<FilesUploadResult> UploadAndSendFilesAsync(Entry entry, bool ignoreSizeLimit,
        IReadOnlyDictionary<string, SyncFileItem>? uploadedFiles)
    {
        var paths = ClipboardStore.ParseFilePaths(entry);
        if (paths.Length == 0)
        {
            Log.Error($"同步多文件组为空，放弃补传: entryId={entry.Id}");
            return new FilesUploadResult(true, null); // 无文件可传：出队防堵队列
        }
        var items = new List<SyncFileItem>(paths.Length); // 按组内路径顺序
        var progress = new Dictionary<string, SyncFileItem>(StringComparer.OrdinalIgnoreCase);
        long totalSize = 0;
        string? failedPath = null;
        for (var i = 0; i < paths.Length; i++)
        {
            var path = paths[i];
            var name = Path.GetFileName(path);
            // 续传：上次已上传成功并拿到 mediaId，先用当前本地文件大小/哈希核对；
            // 仍是同一内容才复用，已变更则重新上传，避免复用旧媒体造成组哈希/内容失配。
            if (uploadedFiles is not null && uploadedFiles.TryGetValue(path, out var done)
                && done.MediaId > 0 && !string.IsNullOrEmpty(done.Hash))
            {
                var canReuse = false;
                if (!File.Exists(path))
                {
                    // 本地源文件已清理，但上次上传的媒体仍持有原始字节：保留已上传项以完成整组
                    canReuse = true;
                }
                else
                {
                    try
                    {
                        var currentSize = new FileInfo(path).Length;
                        var currentHash = ComputeFileHashLower(path);
                        canReuse = currentSize == done.Size && currentHash is not null
                            && currentHash.Equals(done.Hash, StringComparison.OrdinalIgnoreCase);
                        if (!canReuse)
                            Log.Info($"同步多文件组续传检测到本地文件已变更，重新上传: {path}");
                    }
                    catch (Exception ex)
                    {
                        Log.Info($"同步多文件组续传无法核对本地文件，重新上传: {path} {ex.GetType().Name}");
                    }
                }
                if (canReuse)
                {
                    items.Add(done);
                    progress[path] = done;
                    totalSize += done.Size;
                    continue;
                }
            }
            long fileSize;
            string? itemHash;
            try
            {
                if (string.IsNullOrEmpty(path) || !File.Exists(path))
                    throw new FileNotFoundException("文件不存在", path);
                fileSize = new FileInfo(path).Length;
                itemHash = ComputeFileHashLower(path);
            }
            catch (Exception ex)
            {
                Log.Error($"同步多文件组读取失败(第 {i + 1}/{paths.Length} 个): {path} {ex.GetType().Name}: {ex.Message}");
                failedPath = path;
                break;
            }
            if (itemHash is null)
            {
                Log.Error($"同步多文件组哈希计算失败(第 {i + 1}/{paths.Length} 个): {path}（文件被占用或不可读）");
                failedPath = path;
                break;
            }
            long? mediaId = null;
            for (var attempt = 0; attempt < 5 && mediaId is null; attempt++)
            {
                if (attempt > 0)
                    await Task.Delay(TimeSpan.FromSeconds(1 << attempt));
                mediaId = await _client!.UploadMediaFileAsync(path, fileSize);
                if (mediaId is null)
                    Log.Error($"同步多文件组上传媒体失败(第 {attempt + 1} 次): {name} {fileSize} 字节 ({i + 1}/{paths.Length})");
            }
            if (mediaId is null)
            {
                failedPath = path;
                break;
            }
            var item = new SyncFileItem(mediaId.Value, name, fileSize, itemHash);
            items.Add(item);
            progress[path] = item;
            totalSize += fileSize;
        }
        if (failedPath is not null)
        {
            var pending = ignoreSizeLimit ? null : ClipFilesJson(entry, progress);
            Log.Error($"同步多文件组最终失败（已上传 {progress.Count}/{paths.Length} 个，失败项: {failedPath}）{(ignoreSizeLimit ? "（手动模式不入自动队列）" : "，已入补发队列")}");
            return new FilesUploadResult(false, pending);
        }
        // 组哈希：按本次实际上传项重算，确保 wire groupHash / 各 item.hash / 远端下载复算一致。
        // 正常无外部改写时与入库 entry.Hash 相同；文件在入库后被改写则发送成功后同步刷新本地 Hash。
        var groupHash = ComputeGroupHash(items.Select(x => x.Hash));
        if (string.IsNullOrEmpty(groupHash))
        {
            var pending = ignoreSizeLimit ? null : ClipFilesJson(entry, progress);
            Log.Error($"同步多文件组哈希为空，无法发送: entryId={entry.Id}");
            return new FilesUploadResult(false, pending);
        }
        for (var attempt = 0; attempt < 5; attempt++)
        {
            if (await _client!.SendClipFilesAsync(groupHash, totalSize, items))
            {
                var storedHash = groupHash.ToUpperInvariant();
                if (!string.Equals(entry.Hash, storedHash, StringComparison.OrdinalIgnoreCase))
                {
                    _store.UpdateHash(entry.Id, storedHash);
                    entry.Hash = storedHash;
                }
                Log.Info($"同步多文件组成功: {EntryDisplayName(entry)} {paths.Length} 个文件 {totalSize} 字节, groupHash={groupHash}");
                return new FilesUploadResult(true, null);
            }
            Log.Error($"同步 clip_files 消息发送失败(第 {attempt + 1} 次): {EntryDisplayName(entry)}（媒体已全部上传，勿重传）");
            if (attempt < 4)
                await Task.Delay(TimeSpan.FromSeconds(1 << attempt));
        }
        var retryJson = ignoreSizeLimit ? null : ClipFilesJson(entry, progress);
        Log.Error($"同步 clip_files 消息最终失败{(ignoreSizeLimit ? "（手动模式不入自动队列）" : "，已入补发队列")}: {EntryDisplayName(entry)}（{progress.Count} 个媒体已上传，重试将复用 mediaId）");
        return new FilesUploadResult(false, retryJson);
    }

    /// <summary>单文件流式 SHA-256，返回小写 64 位 hex；不可读返回 null。</summary>
    private static string? ComputeFileHashLower(string path)
    {
        try
        {
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
            return Convert.ToHexString(SHA256.HashData(fs)).ToLowerInvariant();
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>§3.2 组哈希：各文件哈希（小写 hex）按字典序升序不去重 → \n 拼接 → SHA256("files\0" + joined) 小写 hex。</summary>
    private static string? ComputeGroupHash(IEnumerable<string?> itemHashes)
    {
        var sorted = itemHashes.Where(h => !string.IsNullOrEmpty(h)).Select(h => h!.ToLowerInvariant()).ToArray();
        if (sorted.Length == 0)
            return null;
        Array.Sort(sorted, StringComparer.Ordinal);
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes("files\0" + string.Join("\n", sorted)))).ToLowerInvariant();
    }

    /// <summary>多文件组待补传 JSON：type=clip_files（供 IsClipJson 归入内容队列）、entryId 供重读条目；
    /// retryItems 是唯一的已上传进度（含低层 path/mediaId/name/size/hash，字段严格小写），不再重复序列化 payload。
    /// 重试时按 entryId 重读条目与当前文件，校验后复用或重新上传。</summary>
    private static string ClipFilesJson(Entry entry, IReadOnlyDictionary<string, SyncFileItem> uploaded)
    {
        var uploadedItems = uploaded.Select(kv => new
        {
            path = kv.Key,
            mediaId = kv.Value.MediaId,
            name = kv.Value.Name,
            size = kv.Value.Size,
            hash = kv.Value.Hash,
        }).ToArray();
        return JsonSerializer.Serialize(new
        {
            type = "clip_files",
            entryId = entry.Id,
            retryItems = uploadedItems,
        });
    }

    private async void OnRemoteMessage(SyncMessage m)
    {
        if (!_running)
            return;
        try
        {
            if (m.Seq > 0 && m.Seq <= _settings.SyncLastSeq)
                return; // 已处理过
            Log.Info($"同步收到消息: {m.Type} origin={m.OriginDeviceId} seq={m.Seq}");
            var ok = await ApplyRemote(m, isReplay: false); // delete 只来自彻底删除，任何同步都应用
            if (!ok && m.Seq > 0)
            {
                // 媒体下载失败：不推进 lastSeq，留待重连补拉/轮询重试；超限放弃并跳过，防卡死增量游标
                var fails = _mediaFailSeqs.AddOrUpdate(m.Seq, 1, (_, n) => n + 1);
                if (fails < MediaFailMax)
                {
                    Log.Error($"同步媒体入库失败(第 {fails} 次): seq={m.Seq}，保持 lastSeq={_settings.SyncLastSeq} 等待重试");
                    return;
                }
                Log.Error($"同步媒体入库最终失败: seq={m.Seq}（服务器 media 仍在，手动同步可找回）");
                _mediaFailSeqs.TryRemove(m.Seq, out _);
            }
            if (m.Seq > _settings.SyncLastSeq)
            {
                _settings.SyncLastSeq = m.Seq;
                _settings.Save();
            }
        }
        catch (Exception ex)
        {
            Log.Error("同步消息入库失败", ex);
        }
    }

    /// <summary>WS 连接/重连成功后增量补拉（补上断线窗口错过的内容）+ 补发待发消息。
    /// 与 signal 拉取/轮询共用 _replayLock；拿不到锁说明已有回放在跑，置 _pullPending 让其续跑。</summary>
    private void OnReconnected()
    {
        if (!_running || _client is null)
            return;
        _ = Task.Run(async () =>
        {
            if (!await _replayLock.WaitAsync(0))
            {
                System.Threading.Interlocked.Exchange(ref _pullPending, 1);
                return;
            }
            try
            {
                do
                {
                    await PullIncrementalAsync("reconnect");
                    // 连接已恢复：补发入队的 clear/delete/pin 标记消息（HTTP 通道，幂等可重发）
                    await FlushPendingAsync();
                }
                while (System.Threading.Interlocked.Exchange(ref _pullPending, 0) == 1);
            }
            finally
            {
                _replayLock.Release();
            }
        });
    }

    /// <summary>一次 HTTP 增量拉取并应用 seq>lastSeq 的消息。调用方必须持 _replayLock。
    /// 媒体下载失败：不推进游标、break 留待下次 signal/轮询重试；超上限放弃并跳过防卡死。</summary>
    private async Task PullIncrementalAsync(string reason)
    {
        var history = await _client!.FetchHistoryAsync(_settings.SyncLastSeq);
        if (history is null)
            return;
        long maxSeq = _settings.SyncLastSeq;
        foreach (var m in history)
        {
            if (m.Seq > 0 && m.Seq <= _settings.SyncLastSeq)
                continue; // 已处理过
            var ok = await ApplyRemote(m, isReplay: true); // delete 只来自彻底删除，任何同步都应用
            if (!ok && m.Seq > 0)
            {
                var fails = _mediaFailSeqs.AddOrUpdate(m.Seq, 1, (_, n) => n + 1);
                if (fails < MediaFailMax)
                {
                    Log.Error($"同步媒体入库失败(第 {fails} 次): seq={m.Seq}，保持 lastSeq={_settings.SyncLastSeq} 等待重试");
                    break; // seq 有停顿：后面的消息留待下轮（防乱序应用 clear/delete 标记）
                }
                Log.Error($"同步媒体入库最终失败: seq={m.Seq}（服务器 media 仍在，手动同步可找回）");
                _mediaFailSeqs.TryRemove(m.Seq, out _);
            }
            if (m.Seq > maxSeq)
                maxSeq = m.Seq;
        }
        if (maxSeq > _settings.SyncLastSeq)
        {
            _settings.SyncLastSeq = maxSeq;
            _settings.Save();
        }
        if (history.Count > 0)
            Log.Info($"同步增量拉取({reason}): 处理 {history.Count} 条, lastSeq={maxSeq}");
    }

    /// <summary>手动同步服务器到本地：全量拉取（含 delete 记录）并应用——删除仅在此路径传播；本地已删条目可从服务器找回。
    /// 媒体下载失败不推进游标、计入重试次数，但手动同步本身总会完整重放一遍，即失败的图片/文件的最终找回通道。</summary>
    public async Task<string?> SyncNowAsync()
    {
        if (_client is null || !_running)
            return "未连接，无法同步";
        var history = await _client.FetchHistoryAsync(0);
        if (history is null)
            return "同步失败：无法连接服务器";
        await _replayLock.WaitAsync();
        try
        {
            var n = 0;
            var mediaFailed = 0;
            long maxSeq = _settings.SyncLastSeq;
            foreach (var m in history)
            {
                if (!await ApplyRemote(m, isReplay: true))
                    mediaFailed++;
                if (m.Seq > maxSeq)
                    maxSeq = m.Seq;
                n++;
            }
            _settings.SyncLastSeq = maxSeq;
            _settings.Save();
            return mediaFailed > 0 ? $"同步完成（处理 {n} 条，{mediaFailed} 条媒体下载失败，稍后自动重试）" : $"同步完成（处理 {n} 条）";
        }
        finally
        {
            _replayLock.Release();
        }
    }

    /// <summary>
    /// 删除条目。fully=false 本地删除：仅删本机、服务器保留（其他设备不知情，手动同步可找回）；
    /// fully=true 彻底删除：本地删 + 发服务器（删原消息落 delete 记录，任何端任何同步都应用删除）。
    /// </summary>
    public void DeleteEntry(Entry entry, bool fully)
    {
        if (fully && _running)
        {
            // hash 必须在本地删除前计算：_store.Delete 会同步清理图片/文件，之后读不到
            var hash = ComputeSyncHash(entry);
            if (hash is not null)
            {
                EnqueuePending(JsonSerializer.Serialize(new { type = "delete", payload = new { hash } }));
                Log.Info($"彻底删除已入补发队列: hash={hash}");
            }
        }
        _store.Delete(entry.Id);
    }

    /// <summary>置顶/取消置顶：本地设置 + 发 pin 消息（跨端同步）。</summary>
    public void SetPinned(Entry entry, bool pinned)
    {
        if (_running)
        {
            var hash = ComputeSyncHash(entry);
            if (hash is not null)
                EnqueuePending(JsonSerializer.Serialize(new { type = "pin", payload = new { hash, pinned } }));
        }
        _store.SetPinned(entry.Id, pinned);
    }

    /// <summary>清空历史。fully=false 仅本机；fully=true 发 clear 标记（其他设备/服务器随后清除）。置顶条目均保留。</summary>
    public void ClearAll(bool fully)
    {
        if (fully && _running)
        {
            // WS 断线时也入队补发（不再等 3 次快速重试后丢弃）：连接恢复后自动重发，手机端必然收到
            EnqueuePending(JsonSerializer.Serialize(new { type = "clear", payload = new { } }));
            Log.Info("彻底清空已入补发队列");
        }
        _store.Clear();
    }

    /// <summary>待补发标记消息入队（clear/delete/pin 均幂等可安全重发），持久化并立即尝试发送（HTTP 通道，在线即达）。</summary>
    private void EnqueuePending(string json)
    {
        _pendingOut.Enqueue(json);
        SavePending();
        _ = FlushPendingAsync();
    }

    /// <summary>内容条目（text/image/file）上传失败的持久化补传队列。与标记队列分开：
    /// 大文件补传一轮可能耗时数分钟（5 次尝试 × 90s 媒体超时），若与 delete/pin/clear 混在一条 FIFO 里，
    /// 「彻底删除」这类小标记会被卡在队尾迟迟发不出（2026-09-14 拆分）。
    /// 元素带 retryMediaId 时 = 媒体已传只差 clip 消息；不带 = 连媒体都没传成、按 entryId 从库里读文件重试。</summary>
    private void EnqueueClip(string json)
    {
        _pendingClips.Enqueue(json);
        SavePending();
        _ = FlushPendingAsync();
    }

    /// <summary>内容条目（image/file）上传失败的持久化补传队列（clip_<seqless>）。与标记消息共用 PendingSync：
    /// 元素带 payload.mediaId 时 = 媒体已传只差 clip 消息；不带 = 连媒体都没传成、按 entryId 从库里读文件重试。
    /// （2026-09-14 实测：26MB zip 5 连败被永久放弃 → 手机永远收不到，用户报「电脑复制的文件没同步到手机」）。</summary>
    private string ClipJson(Entry entry, long? mediaId = null)
    {
        var type = entry.Type == "image" ? "clip_image" : "clip_file";
        var name = Path.GetFileName(entry.Content);
        if (mediaId is not null)
            return JsonSerializer.Serialize(new { type, retryMediaId = mediaId.Value, payload = new { mediaId = mediaId.Value, name, size = 0L }, entryId = entry.Id });
        return JsonSerializer.Serialize(new { type, payload = new { mediaId = (long?)null, name, size = 0L }, entryId = entry.Id });
    }

    /// <summary>连接恢复后补发队列（HTTP 通道逐条发送并出队；失败保留，下次触发再继续；串行防双发）。
    /// 先清空标记队列（小、快、时效强），再处理内容补传队列（大、慢）。</summary>
    private async Task FlushPendingAsync()
    {
        if (!_flushLock.Wait(0))
            return; // 已有 flush 在跑，避免双发
        try
        {
            foreach (var queue in new[] { _pendingOut, _pendingClips })
            {
                while (queue.TryPeek(out var json) && json is not null)
                {
                    if (!_running || _client is null)
                        return; // 未启动，保留队列等下次连接
                    var result = await FlushOneAsync(json);
                    if (result.ReplaceWith is not null)
                    {
                        // 多文件组部分上传失败：原地替换队首为带最新 retryItems 的 JSON，保持 FIFO 位置不变；
                        // 本轮停止等待下次触发，既保留已上传进度又不紧循环重试。
                        if (queue.TryReplaceHead(json, result.ReplaceWith))
                        {
                            SavePending();
                            Log.Info("补发队列已原位更新多文件组上传进度，等待下次重试");
                        }
                        return;
                    }
                    if (!result.Remove)
                        return; // 本次失败：等待下次触发再试（不反复空转）
                    if (queue.TryDequeue())
                    {
                        SavePending();
                        Log.Info("补发队列消息已发送: " + (json.Length > 80 ? json[..80] + "…" : json));
                        continue;
                    }
                    return;
                }
            }
        }
        finally
        {
            _flushLock.Release();
        }
    }

    /// <summary>单条待发项的处理结果：Remove=可出队；ReplaceWith 非空=原位替换队首（带最新上传进度）。</summary>
    private sealed record FlushResult(bool Remove, string? ReplaceWith = null);

    /// <summary>判定一条待发 JSON 是否为内容条目（clip_text/clip_image/clip_file/clip_files）。</summary>
    private static bool IsClipJson(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var t = doc.RootElement.TryGetProperty("type", out var te) ? te.GetString() : null;
            return t is "clip_text" or "clip_image" or "clip_file" or "clip_files";
        }
        catch (JsonException) { return false; }
    }

    /// <summary>读取整数（兼容 JSON number 与字符串形式）。</summary>
    private static long ParseInt64(JsonElement v)
    {
        if (v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out var n))
            return n;
        if (v.ValueKind == JsonValueKind.String && long.TryParse(v.GetString(), out var s))
            return s;
        return 0;
    }

    /// <summary>发送一条待发项：clip 内容条目按 entryId 从库里读最新内容重发（文本直发；图片/文件/多文件组按需补传媒体），
    /// 标记消息原样直发。条目已被删则视为无需补发（Remove=true 出队）。多文件组失败时用 ReplaceWith
    /// 返回带最新 retryItems 的待传 JSON，下次重试复用已上传 mediaId。</summary>
    private async Task<FlushResult> FlushOneAsync(string json)
    {
        long? entryId = null; long? mediaId = null; bool isClip = false; string? clipType = null;
        Dictionary<string, SyncFileItem>? retryFiles = null;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.TryGetProperty("entryId", out var eid)) entryId = eid.GetInt64();
            if (root.TryGetProperty("retryMediaId", out var rid)) mediaId = rid.GetInt64();
            clipType = root.GetProperty("type").GetString();
            isClip = clipType is "clip_text" or "clip_image" or "clip_file" or "clip_files";
            // 多文件组已上传项（字段小写 path/mediaId/name/size/hash），按路径索引供续传复用
            if (root.TryGetProperty("retryItems", out var ri) && ri.ValueKind == JsonValueKind.Array)
            {
                retryFiles = new Dictionary<string, SyncFileItem>(StringComparer.OrdinalIgnoreCase);
                foreach (var it in ri.EnumerateArray())
                {
                    if (it.ValueKind != JsonValueKind.Object) continue;
                    var path = it.TryGetProperty("path", out var pv) ? pv.GetString() : null;
                    if (string.IsNullOrEmpty(path)) continue;
                    var mid = it.TryGetProperty("mediaId", out var mv) ? ParseInt64(mv) : 0;
                    if (mid <= 0) continue;
                    var nm = it.TryGetProperty("name", out var nv) ? nv.GetString() : null;
                    var sz = it.TryGetProperty("size", out var sv) ? ParseInt64(sv) : 0;
                    var ih = it.TryGetProperty("hash", out var hv) ? hv.GetString() : null;
                    retryFiles[path] = new SyncFileItem(mid, string.IsNullOrEmpty(nm) ? Path.GetFileName(path) : nm, sz, ih);
                }
            }
        }
        catch (JsonException) { }
        if (isClip && entryId is not null)
        {
            var entry = _store.GetById(entryId.Value);
            if (entry is null)
                return new FlushResult(true); // 条目已被删：出队
            if (entry.Type == "text")
                return new FlushResult(await _client!.SendClipAsync(entry.Content));
            if (entry.Type == "files")
            {
                if (GetEntryByteSize(entry) > AutoSyncMaxBytes)
                {
                    _store.UpdateSyncState(entry.Id, SyncStateOversize);
                    NotifyHistoryChanged();
                    Log.Info($"历史待补传多文件组 >25MiB，标记仅本地并出队: entryId={entry.Id}");
                    return new FlushResult(true);
                }
                var res = await UploadAndSendFilesAsync(entry, ignoreSizeLimit: false, uploadedFiles: retryFiles);
                if (res.Ok)
                    return new FlushResult(true);
                return string.IsNullOrEmpty(res.PendingJson)
                    ? new FlushResult(false) // 无更新进度：保留队首等下次触发
                    : new FlushResult(true, res.PendingJson); // 替换队首为带最新 retryItems 的 JSON
            }
            if (entry.Type is "image" or "file")
            {
                if (GetEntryByteSize(entry) > AutoSyncMaxBytes)
                {
                    _store.UpdateSyncState(entry.Id, SyncStateOversize);
                    NotifyHistoryChanged();
                    Log.Info($"历史待补传条目 >25MiB，标记仅本地并出队: entryId={entry.Id}");
                    return new FlushResult(true);
                }
                return new FlushResult(await UploadAndSendAsync(entry, knownMediaId: mediaId, ignoreSizeLimit: false));
            }
            return new FlushResult(true); // 类型已变（如 file→image 自愈改判不影响，仍走上面分支；兜底出队）
        }
        return new FlushResult(await _client!.SendRawAsync(json));
    }

    /// <summary>载入持久化的待补发队列（启动时调用一次；Enqueue 前队列为空则跳过）。</summary>
    private void LoadPending()
    {
        if (_pendingLoaded)
            return;
        _pendingLoaded = true;
        foreach (var json in _settings.PendingSync)
        {
            if (IsClipJson(json)) _pendingClips.Enqueue(json);
            else _pendingOut.Enqueue(json);
        }
        if (_settings.PendingSync.Count > 0)
            Log.Info($"载入待补发消息 {_settings.PendingSync.Count} 条: " + string.Join(", ", _settings.PendingSync.Select(j => j.Length > 60 ? j[..60] + "…" : j)));
    }

    /// <summary>同步队列快照到设置（并发写用 _saveLock 串行化；Settings.Save 自带 IOException 兜底）。</summary>
    private void SavePending()
    {
        lock (_saveLock)
        {
            var list = _settings.PendingSync ??= new List<string>();
            list.Clear();
            foreach (var json in _pendingOut.Snapshot())
                list.Add(json);
            foreach (var json in _pendingClips.Snapshot())
                list.Add(json);
            _settings.Save();
        }
    }

    /// <summary>清空待补发队列（退出登录时调用，防消息串发到新账号）。</summary>
    private void ClearPending()
    {
        _pendingOut.Clear();
        _pendingClips.Clear();
        lock (_saveLock)
        {
            (_settings.PendingSync ??= new List<string>()).Clear();
        }
    }

    /// <summary>跨端同步身份 = 内容哈希。优先用入库时记录的内容哈希（entry.Hash）——
    /// 条目文件被外部程序（如 WPS 预览重存）改写后仍与服务器/手机端一致；
    /// 旧数据若存的是路径降级哈希（sha256(type\0content)，历史版本文件不可读时产生）则识别丢弃，回退按当前内容计算。</summary>
    private string? ComputeSyncHash(Entry entry)
    {
        if (!string.IsNullOrEmpty(entry.Hash))
        {
            if (entry.Type == "text" || entry.Type == "files")
                return entry.Hash.ToLowerInvariant();
            if (entry.Type is "file" or "image")
            {
                var pathFallback = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(entry.Type + "\0" + entry.Content))).ToLowerInvariant();
                if (!entry.Hash.Equals(pathFallback, StringComparison.OrdinalIgnoreCase))
                    return entry.Hash.ToLowerInvariant();
            }
        }
        // 回退：按当前内容计算（text 用内容；file/image 读文件字节）
        if (entry.Type == "text")
            return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes("text\0" + entry.Content))).ToLowerInvariant();
        if (entry.Type == "files")
        {
            // §3.2 组哈希回退：逐文件流式 SHA-256 取小写 hex → 字典序升序 → \n 拼接 → SHA256("files\0" + joined)
            var paths = ClipboardStore.ParseFilePaths(entry);
            if (paths.Length == 0)
                return null;
            var itemHashes = new List<string>(paths.Length);
            foreach (var path in paths)
            {
                var h = ComputeFileHashLower(path);
                if (h is null)
                    return null; // 任意文件不可读：不降级路径哈希
                itemHashes.Add(h);
            }
            return ComputeGroupHash(itemHashes);
        }
        if (entry.Type == "image")
        {
            var full = _store.GetById(entry.Id); // 列表条目不含原图，需取完整条目（旧数据 BLOB/文件兜底）
            if (full?.Image is not null)
                return Convert.ToHexString(SHA256.HashData(full.Image)).ToLowerInvariant();
            if (full is not null && !string.IsNullOrEmpty(full.Content) && File.Exists(full.Content))
            {
                try
                {
                    using var fs = new FileStream(full.Content, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
                    return Convert.ToHexString(SHA256.HashData(fs)).ToLowerInvariant();
                }
                catch (Exception)
                {
                    return null;
                }
            }
            return null;
        }
        if (entry.Type == "file")
        {
            // 文件按内容字节哈希（与手机端一致）：流式计算避免大文件整份读入内存
            if (!File.Exists(entry.Content))
                return null;
            try
            {
                using var fs = new FileStream(entry.Content, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
                return Convert.ToHexString(SHA256.HashData(fs)).ToLowerInvariant();
            }
            catch (Exception)
            {
                return null;
            }
        }
        return null;
    }

    /// <summary>应用一条远端消息。返回 false = 图片/文件媒体字节下载失败（未入库），调用方据此决定是否推进 lastSeq。</summary>
    private async Task<bool> ApplyRemote(SyncMessage m, bool isReplay)
    {
        switch (m.Type)
        {
            case "delete" when !string.IsNullOrEmpty(m.Hash):
                _store.DeleteByHash(m.Hash!);
                break;
            case "pin" when !string.IsNullOrEmpty(m.Hash) && m.Pinned is not null:
                _store.SetPinnedByHash(m.Hash!, m.Pinned.Value);
                break;
            case "clear":
                _store.Clear();
                break;
            case "clip_text" when !string.IsNullOrEmpty(m.Text):
            {
                // 自己发的消息（HTTP 轮询/重连补拉会把本设备历史拉回来）标 source=local，
                // 否则本机历史会以 phone 身份重复入库（重大 bug：电脑端列表全是"手机"来源）
                var entry = new Entry
                {
                    Type = "text",
                    Content = m.Text,
                    Source = m.OriginDeviceId == _settings.SyncDeviceId ? "local" : "phone",
                    CreatedAt = m.Ts > 0 ? m.Ts / 1000 : DateTimeOffset.UtcNow.ToUnixTimeSeconds(), // 服务器 ts 为毫秒，本地库用秒
                };
                _store.AddRemote(entry);
                break;
            }
            case "clip_image" when m.MediaId is not null:
                return await ApplyRemoteMedia(m, "image");
            case "clip_file" when m.MediaId is not null:
                // 手机端常把图片按文件发送（分享/保存到相册后复制的是文件而非剪贴板位图），
                // 收到的是 clip_file 但扩展名是图片：按图片入库并生成缩略图，否则显示在"文件"分类、无预览。
                // 2026-08-21 实测：手机发 Image_xxx.jpg 作为 clip_file，Windows 误存 file 条目。
                return await ApplyRemoteMedia(m, IsImageName(m.Name) ? "image" : "file");
            case "clip_files" when m.Items is { Count: > 0 }:
                return await ApplyRemoteFiles(m);
        }
        return true;
    }

    /// <summary>应用多文件组消息（clip_files）：逐项流式下载到 data/files 的临时文件，校验每项大小/SHA-256 与整组总大小/组哈希后才入库。
    /// 任一失败（MediaId 非法、下载/校验/DB 异常或入库失败）清理本次已落盘副本并返回 false（不推进 lastSeq）；
    /// 仅确认命中同组哈希去重时清理本次副本并返回 true。</summary>
    private async Task<bool> ApplyRemoteFiles(SyncMessage m)
    {
        if (_client is null || m.Items is not { Count: > 0 })
            return false;
        if (string.IsNullOrWhiteSpace(m.GroupHash) || m.Size < 0)
        {
            Log.Error($"同步多文件组消息头无效: seq={m.Seq} groupHash={(string.IsNullOrEmpty(m.GroupHash) ? "(空)" : m.GroupHash)} totalSize={m.Size}");
            return false;
        }
        var writtenPaths = new List<string>(m.Items.Count);
        var actualHashes = new List<string>(m.Items.Count);
        long totalSize = 0;
        foreach (var item in m.Items)
        {
            if (item.MediaId <= 0 || item.Size < 0 || string.IsNullOrWhiteSpace(item.Hash))
            {
                Log.Error($"同步多文件组项无效: mediaId={item.MediaId} name={item.Name} size={item.Size} hash={(string.IsNullOrEmpty(item.Hash) ? "(空)" : item.Hash)}，清理本次已落盘 {writtenPaths.Count} 个文件");
                CleanupFiles(writtenPaths);
                return false;
            }
            var safeName = SanitizeName(string.IsNullOrWhiteSpace(item.Name) ? "file.bin" : item.Name);
            var localPath = UniqueFileName(_filesDir, safeName);
            // 边收边写盘（临时文件 -> 不覆盖改名），不再把整个大文件读入内存
            if (!await _client.DownloadMediaToFileAsync(item.MediaId, localPath, item.Size))
            {
                Log.Error($"同步多文件组流式下载失败: mediaId={item.MediaId} name={item.Name} size={item.Size}，清理本次已落盘 {writtenPaths.Count} 个文件");
                CleanupFiles(writtenPaths);
                return false;
            }
            writtenPaths.Add(localPath); // 一旦落盘即纳入失败清理范围
            long actualSize;
            try { actualSize = new FileInfo(localPath).Length; } catch (Exception) { actualSize = -1; }
            var actualHash = ComputeFileHashLower(localPath);
            if (actualHash is null || actualSize != item.Size || !actualHash.Equals(item.Hash, StringComparison.OrdinalIgnoreCase))
            {
                Log.Error($"同步多文件组校验失败(项): mediaId={item.MediaId} name={item.Name} actualSize={actualSize} expectSize={item.Size} actualHash={actualHash ?? "(读取失败)"} expectHash={item.Hash}，清理本次已落盘 {writtenPaths.Count} 个文件");
                CleanupFiles(writtenPaths);
                return false;
            }
            actualHashes.Add(actualHash);
            totalSize += actualSize;
        }
        var actualGroupHash = ComputeGroupHash(actualHashes);
        if (actualGroupHash is null || totalSize != m.Size || !actualGroupHash.Equals(m.GroupHash, StringComparison.OrdinalIgnoreCase))
        {
            Log.Error($"同步多文件组校验失败(整组): seq={m.Seq} actualSize={totalSize} expectSize={m.Size} actualGroupHash={actualGroupHash ?? "(空)"} expectGroupHash={m.GroupHash}，清理本次已落盘 {writtenPaths.Count} 个文件");
            CleanupFiles(writtenPaths);
            return false;
        }
        var entry = new Entry
        {
            Type = "files",
            Content = JsonSerializer.Serialize(writtenPaths.ToArray(), FilePathJsonOptions),
            Source = m.OriginDeviceId == _settings.SyncDeviceId ? "local" : "phone",
            FileSize = totalSize,
            CreatedAt = m.Ts > 0 ? m.Ts / 1000 : DateTimeOffset.UtcNow.ToUnixTimeSeconds(), // 服务器 ts 为毫秒，本地库用秒
        };
        ClipboardAddResult addResult;
        try
        {
            addResult = _store.AddRemoteDetailed(entry);
        }
        catch (Exception ex)
        {
            Log.Error($"同步多文件组入库异常: seq={m.Seq} groupHash={m.GroupHash}，清理本次已落盘 {writtenPaths.Count} 个文件", ex);
            CleanupFiles(writtenPaths);
            return false;
        }
        if (addResult == ClipboardAddResult.Failed)
        {
            Log.Error($"同步多文件组入库失败(哈希计算或存储失败): seq={m.Seq} groupHash={m.GroupHash}，清理本次已落盘 {writtenPaths.Count} 个文件");
            CleanupFiles(writtenPaths);
            return false;
        }
        if (addResult == ClipboardAddResult.Duplicate)
        {
            CleanupFiles(writtenPaths);
            Log.Info($"同步多文件组去重，已清理本次副本: {writtenPaths.Count} 个文件, groupHash={m.GroupHash}");
        }
        _mediaFailSeqs.TryRemove(m.Seq, out _); // 成功入库：清除失败计数
        return true;
    }

    /// <summary>清理本次同步落盘的文件副本（仅用于刚写入 data/files 的新建副本，失败忽略）。</summary>
    private static void CleanupFiles(IEnumerable<string> paths)
    {
        foreach (var p in paths)
        {
            try { if (File.Exists(p)) File.Delete(p); }
            catch (Exception) { }
        }
    }

    private async Task<bool> ApplyRemoteMedia(SyncMessage m, string type)
    {
        // 单次下载尝试（15s 独立超时）：失败不推进 lastSeq，由 signal/轮询补拉按 seq 自然重试——
        // 「WS 仅信号」定稿（2026-09-14）后不再在持锁期间退避重试多轮，慢媒体不堵后续消息。
        var bytes = _client is null ? null : await _client.DownloadMediaAsync(long.Parse(m.MediaId!), m.Size);
        if (bytes is null || bytes.Length == 0)
            return false;
        var safeName = SanitizeName(m.Name ?? (type == "image" ? "image.png" : "file.bin"));
        // 图片/文件都用服务器传来的原始文件名（分享图片有 DISPLAY_NAME 原名）；仅本地剪贴板位图无名字时走时间戳命名
        var localPath = type == "image" && string.IsNullOrEmpty(m.Name)
            ? _store.SaveImageFile(bytes)
            : type == "image"
                ? _store.SaveImageFileAs(safeName, bytes)
                : Path.Combine(_filesDir, UniqueFileName(_filesDir, safeName));
        if (type == "file")
            File.WriteAllBytes(localPath, bytes);
        var entry = new Entry
        {
            Type = type,
            Content = localPath,
            Source = m.OriginDeviceId == _settings.SyncDeviceId ? "local" : "phone",
            Image = type == "image" ? bytes : null, // 仅用于内容哈希去重（跨回放同一图片不重复入库）
            Thumb = type == "image" ? MakeThumbBytes(bytes) : null,
            CreatedAt = m.Ts > 0 ? m.Ts / 1000 : DateTimeOffset.UtcNow.ToUnixTimeSeconds(), // 服务器 ts 为毫秒，本地库用秒
        };
        if (!_store.AddRemote(entry))
        {
            try { File.Delete(localPath); } catch (IOException) { } // 去重未新增时清理残留文件
        }
        _mediaFailSeqs.TryRemove(m.Seq, out _); // 成功入库：清除失败计数
        return true;
    }

    /// <summary>按扩展名判断是否为图片（手机端分享/复制图片常以 clip_file 携带 .jpg/.png 等）。
    /// 与本机捕获共用 ClipboardMonitor.IsImageExt 单一判断源。</summary>
    private static bool IsImageName(string? name) => ClipboardMonitor.IsImageExt(name);

    private static readonly HashSet<string> ReservedWindowsNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    };

    private const int MaxSanitizedFileNameLength = 200;

    /// <summary>只保留纯文件名（先剥离目录部分）并替换非法字符；规避 Windows 保留设备名（CON/COM1 等，含带扩展名形式）、
    /// 超长文件名截断（保留扩展名）及末尾点/空格；清洗后为空白、点或双点则回退 file.bin。</summary>
    private static string SanitizeName(string name)
    {
        var leaf = Path.GetFileName(name.Replace('/', Path.DirectorySeparatorChar).Replace('\\', Path.DirectorySeparatorChar));
        if (string.IsNullOrEmpty(leaf))
            return "file.bin";
        var invalid = Path.GetInvalidFileNameChars();
        var sanitized = new string(leaf.Select(c => invalid.Contains(c) ? '_' : c).ToArray()).TrimEnd('.', ' ');
        if (sanitized.Length == 0 || sanitized is "." or "..")
            return "file.bin";
        if (sanitized.Length > MaxSanitizedFileNameLength)
        {
            var ext = Path.GetExtension(sanitized);
            if (ext.Length > 0 && ext.Length < MaxSanitizedFileNameLength)
            {
                var maxStemLen = MaxSanitizedFileNameLength - ext.Length;
                sanitized = sanitized[..maxStemLen].TrimEnd('.', ' ') + ext;
            }
            else
            {
                sanitized = sanitized[..MaxSanitizedFileNameLength].TrimEnd('.', ' ');
            }
            if (sanitized.Length == 0 || sanitized is "." or "..")
                return "file.bin";
        }
        var stem = Path.GetFileNameWithoutExtension(sanitized).TrimEnd('.', ' ');
        if (ReservedWindowsNames.Contains(stem))
            sanitized = "_" + sanitized;
        return sanitized;
    }

    /// 优先使用原始文件名；仅当目录中已存在同名文件时才追加 (1)/(2) 后缀，避免默认带哈希前缀。
    private static string UniqueFileName(string dir, string name)
    {
        var path = Path.Combine(dir, name);
        if (!File.Exists(path)) return path;
        var stem = Path.GetFileNameWithoutExtension(name);
        var ext = Path.GetExtension(name);
        for (var i = 1; ; i++)
        {
            var candidate = Path.Combine(dir, $"{stem} ({i}){ext}");
            if (!File.Exists(candidate)) return candidate;
        }
    }

    private static byte[]? MakeThumbBytes(byte[] png)
    {
        try
        {
            var src = ClipboardMonitor.DecodePng(png);
            // alpha 全 0（剪贴板 DIB 不可信 alpha / 历史坏数据）→ 转不透明，缩略图才不会全透明
            return ClipboardMonitor.EncodePng(ClipboardMonitor.MakeThumb(ClipboardMonitor.FixUntrustedAlpha(src), 200));
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// 启动时修复图片条目：旧版本按 PNG 硬解码，手机端分享的 JPEG（存 .png 扩展名）解码失败
    /// 导致 thumb 为空、列表无预览；DecodePng 改为自动识别格式后，启动时对历史数据补生成缩略图。
    /// 另修复剪贴板 DIB alpha 不可信的历史数据：缩略图全透明（alpha 全 0）时重生成并重写原图为不透明。
    public void RepairMissingThumbs()
    {
        foreach (var (id, content, thumb) in _store.GetAllImages())
        {
            try
            {
                if (string.IsNullOrEmpty(content) || !File.Exists(content)) continue;
                // 已有正常缩略图（存在非全透明 alpha）则跳过；全透明/缺失才重生成
                if (thumb is not null && ClipboardMonitor.HasAlphaChannel(ClipboardMonitor.DecodePng(thumb)))
                    continue;
                var bytes = ReadAllBytes(content);
                var src = ClipboardMonitor.DecodePng(bytes);
                // 原图 alpha 全 0 → 重写为不透明 PNG，粘贴到其他应用也恢复正常
                var fixedSrc = ClipboardMonitor.FixUntrustedAlpha(src);
                if (!ReferenceEquals(fixedSrc, src))
                    File.WriteAllBytes(content, ClipboardMonitor.EncodePng(fixedSrc));
                var newThumb = ClipboardMonitor.EncodePng(ClipboardMonitor.MakeThumb(fixedSrc, 200));
                _store.UpdateThumb(id, newThumb);
            }
            catch (Exception)
            {
                // 单个条目修复失败不影响其他
            }
        }
    }

    /// <summary>启动自愈：历史被误归"文件"的图片条目（本机复制图片文件时剪贴板只有 FileDrop
    /// 没有位图——资源管理器/微信/新点E消息场景，1.4.12 前落文件分支且无缩略图）。
    /// 源文件仍存在→读原始字节按图片重入库（副本存 images/原名 + 生成缩略图）；
    /// 文件已删或解码失败（假图/加密媒体）→保留文件分类不动。绝不修改/删除数据目录外的源文件。</summary>
    public void RepairFileImages()
    {
        var fixedCount = 0;
        foreach (var (id, content) in _store.GetFileImageEntries())
        {
            try
            {
                if (!File.Exists(content)) continue;
                var bytes = ReadAllBytes(content);
                var src = ClipboardMonitor.DecodePng(bytes);
                var opaque = ClipboardMonitor.FixUntrustedAlpha(src);
                var thumb = ClipboardMonitor.EncodePng(ClipboardMonitor.MakeThumb(opaque, 200));
                var saved = _store.SaveImageFileAs(Path.GetFileName(content), bytes);
                _store.ReclassifyAsImage(id, saved, thumb);
                fixedCount++;
                Log.Info($"历史文件条目改判图片: {Path.GetFileName(content)}");
            }
            catch (Exception)
            {
                // 单个失败（非真实图片/读取异常）保持文件条目，不影响其他
            }
        }
        if (fixedCount > 0)
            Log.Info($"启动自愈完成：{fixedCount} 条图片文件已归入图片并补缩略图");
    }

    public void Dispose()
    {
        _cts?.Cancel();
        if (_client is not null)
        {
            _client.MessageReceived -= OnRemoteMessage;
            _client.Signaled -= OnSignal;
            _client.Reconnected -= OnReconnected;
            _client.Dispose();
        }
        _monitor.EntryCaptured -= OnLocalCaptured;
    }
}
