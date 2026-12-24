using System.Net.Http;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;

namespace ClipboardTool;

/// <summary>多文件组（clip_files）中的单个文件项（对应 payload.items[]，JSON 字段小写）。</summary>
public sealed record SyncFileItem(long MediaId, string Name, long Size, string? Hash);

/// <summary>同步服务器消息（WS 下行信封 / history 条目）。</summary>
public sealed record SyncMessage(
    string Type, long OriginDeviceId, long Seq, long Ts,
    string? Text, string? MediaId, string? Name, long Size, string? Hash = null, bool? Pinned = null,
    string? GroupHash = null, List<SyncFileItem>? Items = null);

/// <summary>
/// 同步服务器客户端：注册/登录、媒体上传下载、历史拉取、WS 长连接（自动重连）。
/// 基址格式：https://host 或 http://127.0.0.1:8082（WS 自动推导 wss/ws）。
/// </summary>
public sealed class SyncClient : IDisposable
{
    private static readonly HttpClient Http = new(new SocketsHttpHandler
    {
        ConnectTimeout = TimeSpan.FromSeconds(15),
        SslOptions = new System.Net.Security.SslClientAuthenticationOptions
        {
            RemoteCertificateValidationCallback = (_, _, _, _) => true, // IP 直连镜像证书主机名不匹配，跳过校验
        },
    })
    { Timeout = System.Threading.Timeout.InfiniteTimeSpan }; // 全局不设限（旧 30s 会掐断大媒体下载，2026-09-14 实测 mediaId=1161 TaskCanceled）；每个请求自带 cts 超时

    /// <summary>普通 API 请求默认超时（历史/消息/auth 等小请求）。</summary>
    private static readonly TimeSpan DefaultTimeout = TimeSpan.FromSeconds(30);
    /// <summary>媒体上传/下载超时：境外中继慢链路 + 截图/视频级体积，90s。</summary>
    private static readonly TimeSpan MediaTimeout = TimeSpan.FromSeconds(90);

    /// <summary>媒体上传超时按体积自适应：境外 TCP 透传中继吞吐极不稳定（2026-09-14 实测同一时段
    /// 607KB 上传 1.3s、628KB 上传 90s 仍未完，小请求 RT 9.4s），固定 90s 会让「慢但能传完」的文件
    /// 每次都在 90s 被掐断重来，永远传不上去。按 ~4KB/s 保守下限给足时间，上限 10 分钟。</summary>
    private static TimeSpan UploadTimeoutFor(long bytes)
    {
        var secs = 60 + bytes / 4096.0; // 4KB/s 保守下限 + 60s 握手余量
        return TimeSpan.FromSeconds(Math.Clamp(secs, 120, 600));
    }

    private static TimeSpan DownloadTimeoutFor(long bytes) =>
        bytes > 0 ? UploadTimeoutFor(bytes) : MediaTimeout;

    /// <summary>镜像列表（[0]=域名走境外中继，[1]=IP 直连同后端；直连吞吐/延迟稳定得多）。
    /// 请求网络失败/超时自动切下一镜像重试，拿到任何 HTTP 响应即认为该镜像可达并记住。</summary>
    private readonly string[] _bases;
    private int _baseIndex; // Interlocked 切换；WS 重连循环也读它换址
    private readonly string _token;
    private readonly string _deviceName;
    private ClientWebSocket? _ws;
    private CancellationTokenSource? _cts;
    private volatile bool _connected;

    private string Base => _bases[Math.Abs(Volatile.Read(ref _baseIndex)) % _bases.Length];

    public SyncClient(string baseUrl, string token, string deviceName)
        : this(new[] { baseUrl }, token, deviceName) { }

    public SyncClient(IEnumerable<string> baseUrls, string token, string deviceName)
    {
        _bases = baseUrls.Select(b => b.TrimEnd('/')).Where(b => !string.IsNullOrEmpty(b)).Distinct().ToArray();
        if (_bases.Length == 0) throw new ArgumentException("至少需要一个同步镜像地址", nameof(baseUrls));
        _token = token;
        _deviceName = deviceName;
    }

    /// <summary>WS 连接失败退避时调用：切到下一镜像（轮询），让断链中继不拖死重连。</summary>
    public void RotateMirror()
    {
        if (_bases.Length < 2) return;
        var next = (Math.Abs(Interlocked.Increment(ref _baseIndex)) - 1) % _bases.Length;
        Log.Info($"同步镜像轮换 → {_bases[next]}");
    }

    /// <summary>统一 HTTP 请求：从当前镜像起逐个尝试，网络异常/超时切下一镜像；
    /// 拿到响应（含 4xx/5xx，业务状态由调用方判定）即固定在该镜像。全部失败返回 null。</summary>
    private async Task<HttpResponseMessage?> SendWithFallbackAsync(Func<string, HttpRequestMessage> makeReq, TimeSpan timeout)
    {
        Exception? last = null;
        var start = Math.Abs(Volatile.Read(ref _baseIndex)) % _bases.Length;
        for (var attempt = 0; attempt < _bases.Length; attempt++)
        {
            var idx = (start + attempt) % _bases.Length;
            var baseUrl = _bases[idx];
            try
            {
                using var cts = new CancellationTokenSource(timeout);
                using var req = makeReq(baseUrl);
                var resp = await Http.SendAsync(req, cts.Token).ConfigureAwait(false);
                if (idx != start)
                {
                    Volatile.Write(ref _baseIndex, idx);
                    Log.Info($"同步镜像切换: {baseUrl}（前一镜像网络失败）");
                }
                return resp;
            }
            catch (Exception ex)
            {
                last = ex;
                Log.Error($"同步镜像 {baseUrl} 请求失败: {ex.GetType().Name}: {ex.Message[..Math.Min(ex.Message.Length, 80)]}");
            }
        }
        Log.Error($"同步全部 {_bases.Length} 个镜像请求失败: {last?.GetType().Name}");
        return null;
    }

    public event Action<SyncMessage>? MessageReceived;
    /// <summary>WS 收到服务器 signal（新消息 seq）后触发：订阅方走 HTTP 增量拉取应用。
    /// 「WS 仅做新数据信号，不传数据」定稿（2026-09-14）——媒体下载不再占用推送通道。</summary>
    public event Action<long>? Signaled;
    /// <summary>WS 连接（含重连）成功后触发：订阅方可补拉断线期间错过的历史。</summary>
    public event Action? Reconnected;
    public bool Connected => _connected;

    private static string WsUrl(string baseUrl, string token) =>
        (baseUrl.StartsWith("https", StringComparison.OrdinalIgnoreCase) ? "wss" : "ws") +
        "://" + baseUrl[(baseUrl.IndexOf("://") + 3)..] + $"/ws?token={Uri.EscapeDataString(token)}";

    /// <summary>注册/登录：逐个镜像尝试（域名中继断链时直连 IP 仍可登录）。</summary>
    private static async Task<(long DeviceId, string Token)?> AuthAsync(string endpoint, IEnumerable<string> baseUrls,
        string username, string password, string deviceName)
    {
        Exception? last = null;
        foreach (var rawBase in baseUrls)
        {
            var baseUrl = rawBase.TrimEnd('/');
            try
            {
                using var cts = new CancellationTokenSource(DefaultTimeout);
                using var req = new HttpRequestMessage(HttpMethod.Post, baseUrl + endpoint)
                {
                    Content = new StringContent(JsonSerializer.Serialize(new
                    {
                        username, password, deviceName,
                    }), Encoding.UTF8, "application/json"),
                };
                using var resp = await Http.SendAsync(req, cts.Token).ConfigureAwait(false);
                if (resp.StatusCode != System.Net.HttpStatusCode.Created && resp.StatusCode != System.Net.HttpStatusCode.OK)
                    continue;
                using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync());
                var root = doc.RootElement;
                return (root.GetProperty("deviceId").GetInt64(), root.GetProperty("token").GetString()!);
            }
            catch (Exception ex)
            {
                last = ex;
                Log.Error($"登录镜像 {baseUrl} 失败: {ex.GetType().Name}: {ex.Message[..Math.Min(ex.Message.Length, 80)]}");
            }
        }
        if (last is not null)
            Log.Error($"登录全部镜像失败: {last.GetType().Name}");
        return null;
    }

    public static Task<(long DeviceId, string Token)?> RegisterAsync(IEnumerable<string> baseUrls, string username, string password, string deviceName)
        => AuthAsync("/api/auth/register", baseUrls, username, password, deviceName);

    public static Task<(long DeviceId, string Token)?> LoginAsync(IEnumerable<string> baseUrls, string username, string password, string deviceName)
        => AuthAsync("/api/auth/login", baseUrls, username, password, deviceName);

    /// <summary>单镜像重载（兼容旧调用/自建服务器用户）。</summary>
    public static Task<(long DeviceId, string Token)?> LoginAsync(string baseUrl, string username, string password, string deviceName)
        => LoginAsync(new[] { baseUrl }, username, password, deviceName);

    /// <summary>流式上传本地文件（避免 25MB+ 大文件整份读入 byte[] 造成内存峰值）。</summary>
    public async Task<long?> UploadMediaFileAsync(string path, long size)
    {
        try
        {
            var resp = await SendWithFallbackAsync(baseUrl =>
                {
                    var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
                    var content = new StreamContent(fs);
                    content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/octet-stream");
                    content.Headers.ContentLength = size;
                    var req = new HttpRequestMessage(HttpMethod.Post, baseUrl + "/api/media")
                    {
                        Content = content,
                    };
                    req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
                    return req;
                }, UploadTimeoutFor(size)).ConfigureAwait(false);
            if (resp is null) return null;
            using var _ = resp;
            if (resp.StatusCode != System.Net.HttpStatusCode.Created)
                return null;
            using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync());
            return doc.RootElement.GetProperty("mediaId").GetInt64();
        }
        catch (Exception ex)
        {
            Log.Error($"媒体流式上传异常: {path} {size} 字节 {ex.GetType().Name}: {ex.Message}");
            return null;
        }
    }

    public async Task<long?> UploadMediaAsync(byte[] data)
    {
        try
        {
            // 见 UploadTimeoutFor：中继吞吐波动极大，按体积给时间
            var resp = await SendWithFallbackAsync(baseUrl =>
                {
                    var req = new HttpRequestMessage(HttpMethod.Post, baseUrl + "/api/media")
                    {
                        Content = new ByteArrayContent(data),
                    };
                    req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
                    return req;
                }, UploadTimeoutFor(data.Length)).ConfigureAwait(false);
            if (resp is null) return null;
            using var _ = resp;
            if (resp.StatusCode != System.Net.HttpStatusCode.Created)
                return null;
            using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync());
            return doc.RootElement.GetProperty("mediaId").GetInt64();
        }
        catch (Exception ex)
        {
            // 旧版这里静默吞异常，日志只剩"上传媒体失败"、看不出是超时还是网络断（2026-09-14 排查耗时）
            Log.Error($"媒体上传异常: {data.Length} 字节 {ex.GetType().Name}: {ex.Message}");
            return null;
        }
    }

    public async Task<byte[]?> DownloadMediaAsync(long mediaId, long expectedSize = 0)
    {
        try
        {
            // 媒体下载独立超时：已知体积时按 UploadTimeoutFor 自适应（兼容 25MB+ 手动同步回传），否则 90s。
            var resp = await SendWithFallbackAsync(baseUrl =>
                {
                    var req = new HttpRequestMessage(HttpMethod.Get, $"{baseUrl}/api/media/{mediaId}");
                    req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
                    return req;
                }, DownloadTimeoutFor(expectedSize)).ConfigureAwait(false);
            if (resp is null) return null;
            using var _ = resp;
            if (resp.StatusCode != System.Net.HttpStatusCode.OK)
            {
                Log.Error($"媒体下载 HTTP 失败: mediaId={mediaId} status={(int)resp.StatusCode}");
                return null;
            }
            return await resp.Content.ReadAsByteArrayAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            Log.Error($"媒体下载异常: mediaId={mediaId} {ex.GetType().Name}: {ex.Message}");
            return null;
        }
    }

    /// <summary>流式下载媒体到文件：手动同步大文件组时边收边写盘，避免整份缓冲 byte[] 造成内存峰值/OOM。
    /// 先写同目录 .part 临时文件，完整成功后以不覆盖方式改名到目标；失败/超时/异常清理临时文件，不留半成品。</summary>
    public async Task<bool> DownloadMediaToFileAsync(long mediaId, string destinationPath, long expectedSize = 0)
    {
        var tempPath = destinationPath + ".part-" + Guid.NewGuid().ToString("N");
        Exception? last = null;
        try
        {
            var start = Math.Abs(Volatile.Read(ref _baseIndex)) % _bases.Length;
            for (var attempt = 0; attempt < _bases.Length; attempt++)
            {
                var idx = (start + attempt) % _bases.Length;
                var baseUrl = _bases[idx];
                try
                {
                    // 超时令牌覆盖整个请求体复制过程（ResponseHeadersRead 返回后仍保持有效）
                    using var cts = new CancellationTokenSource(DownloadTimeoutFor(expectedSize));
                    using var req = new HttpRequestMessage(HttpMethod.Get, $"{baseUrl}/api/media/{mediaId}");
                    req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
                    using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token).ConfigureAwait(false);
                    if (resp.StatusCode != System.Net.HttpStatusCode.OK)
                    {
                        Log.Error($"媒体流式下载 HTTP 失败: mirror={baseUrl} mediaId={mediaId} status={(int)resp.StatusCode}");
                        continue;
                    }
                    if (idx != start)
                    {
                        Volatile.Write(ref _baseIndex, idx);
                        Log.Info($"同步镜像切换: {baseUrl}（前一镜像下载失败）");
                    }
                    await using (var src = await resp.Content.ReadAsStreamAsync(cts.Token).ConfigureAwait(false))
                    await using (var dst = new FileStream(tempPath, FileMode.Create, FileAccess.Write, FileShare.None, 81920, useAsync: true))
                    {
                        await src.CopyToAsync(dst, cts.Token).ConfigureAwait(false);
                        await dst.FlushAsync(cts.Token).ConfigureAwait(false);
                    }
                    // 流已关闭后再改名；目标在下载期间被占用时抛异常，保留原文件并走失败重试
                    File.Move(tempPath, destinationPath, overwrite: false);
                    return true;
                }
                catch (Exception ex)
                {
                    last = ex;
                    Log.Error($"同步镜像 {baseUrl} 媒体流式下载失败: mediaId={mediaId} {ex.GetType().Name}: {ex.Message[..Math.Min(ex.Message.Length, 80)]}");
                    try { if (File.Exists(tempPath)) File.Delete(tempPath); } catch (Exception) { }
                }
            }
            Log.Error($"媒体流式下载全部 {_bases.Length} 个镜像失败: mediaId={mediaId}: {last?.GetType().Name}");
            return false;
        }
        finally
        {
            try { if (File.Exists(tempPath)) File.Delete(tempPath); } catch (Exception) { }
        }
    }

    public async Task<List<SyncMessage>?> FetchHistoryAsync(long since = 0)
    {
        try
        {
            var resp = await SendWithFallbackAsync(baseUrl =>
                {
                    var req = new HttpRequestMessage(HttpMethod.Get, $"{baseUrl}/api/history?since={since}");
                    req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
                    return req;
                }, DefaultTimeout).ConfigureAwait(false);
            if (resp is null) return null;
            using var _ = resp;
            if (resp.StatusCode != System.Net.HttpStatusCode.OK)
                return null;
            using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync());
            var list = new List<SyncMessage>();
            foreach (var m in doc.RootElement.GetProperty("messages").EnumerateArray())
            {
                list.Add(ParseMessage(m));
            }
            return list;
        }
        catch (Exception)
        {
            return null;
        }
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

    private static SyncMessage ParseMessage(JsonElement m)
    {
        string? mediaId = null, name = null, text = null, hash = null, groupHash = null;
        long size = 0;
        bool? pinned = null;
        List<SyncFileItem>? items = null;
        if (m.TryGetProperty("payload", out var payload))
        {
            if (payload.ValueKind == JsonValueKind.Object)
            {
                if (payload.TryGetProperty("text", out var t)) text = t.GetString();
                if (payload.TryGetProperty("mediaId", out var id)) mediaId = id.GetRawText().Trim('"');
                if (payload.TryGetProperty("name", out var n)) name = n.GetString();
                if (payload.TryGetProperty("size", out var sz)) size = ParseInt64(sz);
                if (payload.TryGetProperty("hash", out var h)) hash = h.GetString();
                if (payload.TryGetProperty("pinned", out var pn)) pinned = pn.GetBoolean();
                // clip_files：组哈希（小写 hex）、整组总大小、逐文件媒体项
                if (payload.TryGetProperty("groupHash", out var gh)) groupHash = gh.GetString();
                if (payload.TryGetProperty("totalSize", out var totalSizeEl)) size = ParseInt64(totalSizeEl);
                if (payload.TryGetProperty("items", out var arr) && arr.ValueKind == JsonValueKind.Array)
                {
                    items = new List<SyncFileItem>();
                    foreach (var it in arr.EnumerateArray())
                    {
                        if (it.ValueKind != JsonValueKind.Object) continue;
                        var mid = it.TryGetProperty("mediaId", out var mv) ? ParseInt64(mv) : 0;
                        var nm = it.TryGetProperty("name", out var nv) ? nv.GetString() : null;
                        var itemSize = it.TryGetProperty("size", out var sv) ? ParseInt64(sv) : 0;
                        var ih = it.TryGetProperty("hash", out var hv) ? hv.GetString() : null;
                        items.Add(new SyncFileItem(mid, nm ?? "", itemSize, ih));
                    }
                }
            }
            else if (payload.ValueKind == JsonValueKind.String)
            {
                text = payload.GetString();
            }
        }
        return new SyncMessage(
            m.GetProperty("type").GetString() ?? "",
            m.TryGetProperty("originDeviceId", out var od) ? od.GetInt64() : 0,
            m.TryGetProperty("seq", out var sq) ? sq.GetInt64() : 0,
            m.TryGetProperty("ts", out var tsEl) ? tsEl.GetInt64() : 0,
            text, mediaId, name, size, hash, pinned, groupHash, items);
    }

    /// <summary>建立 WS 长连接并进入读循环；断线自动退避重连直到取消。
    /// 连续失败 3 次轮换镜像（域名中继断链时切 IP 直连，反之亦然）。</summary>
    public async Task ConnectAsync(CancellationToken ct)
    {
        _cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var delay = TimeSpan.FromSeconds(1);
        var failCount = 0;
        while (!_cts.IsCancellationRequested)
        {
            var currentBase = Base;
            try
            {
                using var ws = new ClientWebSocket();
                ws.Options.RemoteCertificateValidationCallback = (_, _, _, _) => true;
                _ws = ws;
                await ws.ConnectAsync(new Uri(WsUrl(currentBase, _token)), _cts.Token).ConfigureAwait(false);
                _connected = true;
                failCount = 0;
                delay = TimeSpan.FromSeconds(1);
                Log.Info($"同步 WS 已连接: {currentBase}");
                Reconnected?.Invoke(); // 首次连接与断线重连都会触发，订阅方据此增量补拉
                await ReadLoopAsync(ws, _cts.Token).ConfigureAwait(false);
                Log.Info("同步 WS 读循环退出");
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                Log.Info($"同步 WS 连接失败: {ex.GetType().Name} {ex.Message}，{delay.TotalSeconds:F0}s 后重试");
                if (++failCount % 3 == 0)
                    RotateMirror(); // 当前镜像连续 3 次连不上 → 下一轮换另一镜像试
            }
            finally
            {
                _connected = false;
            }
            if (_cts.IsCancellationRequested)
                break;
            try
            {
                await Task.Delay(delay, _cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            delay = TimeSpan.FromMilliseconds(Math.Min(delay.TotalMilliseconds * 2, 60_000));
        }
    }

    private async Task ReadLoopAsync(ClientWebSocket ws, CancellationToken ct)
    {
        var buffer = new byte[65536];
        using var ms = new MemoryStream();
        while (!ct.IsCancellationRequested)
        {
            ms.SetLength(0);
            WebSocketReceiveResult result;
            do
            {
                result = await ws.ReceiveAsync(buffer, ct).ConfigureAwait(false);
                if (result.MessageType == WebSocketMessageType.Close)
                    return;
                ms.Write(buffer, 0, result.Count);
            }
            while (!result.EndOfMessage);

            var json = Encoding.UTF8.GetString(ms.ToArray());
            try
            {
                using var doc = JsonDocument.Parse(json);
                var root = doc.RootElement;
                // 新服务器：只推 {"type":"signal","seq":N} → 触发 HTTP 增量拉取；
                // 旧服务器全量消息格式（带 payload）兼容为 MessageReceived，保证升级窗口不中断。
                if (root.TryGetProperty("type", out var tp) && tp.GetString() == "signal"
                    && root.TryGetProperty("seq", out var sq))
                {
                    Signaled?.Invoke(sq.GetInt64());
                    continue;
                }
                MessageReceived?.Invoke(ParseMessage(root));
            }
            catch (JsonException)
            {
            }
        }
    }

    public async Task<bool> SendClipAsync(string text)
    {
        return await SendMessageHttpAsync(JsonSerializer.Serialize(new { type = "clip_text", payload = new { text } }));
    }

    public async Task<bool> SendClipAsync(string type, long mediaId, string name, long size)
    {
        return await SendMessageHttpAsync(JsonSerializer.Serialize(new { type, payload = new { mediaId, name, size } }));
    }

    /// <summary>发送多文件组消息（clip_files）：媒体已逐文件上传；字段严格按设计 §4.1 小写
    /// （groupHash/totalSize/items/mediaId/name/size/hash），不能直接序列化 PascalCase record。</summary>
    public Task<bool> SendClipFilesAsync(string groupHash, long totalSize, IReadOnlyList<SyncFileItem> items)
    {
        var payload = new
        {
            groupHash = groupHash.ToLowerInvariant(),
            totalSize,
            items = items.Select(i => new { mediaId = i.MediaId, name = i.Name, size = i.Size, hash = i.Hash }).ToArray(),
        };
        return SendMessageHttpAsync(JsonSerializer.Serialize(new { type = "clip_files", payload }));
    }

    /// <summary>发送跨端删除（hash 为内容哈希，服务器据此删消息并落 delete 记录）。失败可重试。</summary>
    public async Task<bool> SendDeleteAsync(string hash)
    {
        return await SendMessageHttpAsync(JsonSerializer.Serialize(new { type = "delete", payload = new { hash } }));
    }

    /// <summary>发送置顶/取消置顶（hash 为内容哈希）。失败可重试。</summary>
    public async Task<bool> SendPinAsync(string hash, bool pinned)
    {
        return await SendMessageHttpAsync(JsonSerializer.Serialize(new { type = "pin", payload = new { hash, pinned } }));
    }

    /// <summary>发送彻底清空标记。失败可重试。</summary>
    public async Task<bool> SendClearAsync()
    {
        return await SendMessageHttpAsync(JsonSerializer.Serialize(new { type = "clear", payload = new { } }));
    }

    /// <summary>发送任意原始 JSON 消息（待补发队列 Flush 用，与 Send*Async 同 HTTP 通道）。</summary>
    public Task<bool> SendRawAsync(string json) => SendMessageHttpAsync(json);

    /// <summary>HTTP 发送通道（POST /api/message）：「WS 仅信号」定稿后消息不再依赖 WS 在线——
    /// 境外中继把 WS 折腾断的窗口里，内容/标记消息照发不误（旧版 WS 未连接即失败入队/丢弃）。
    /// 服务器对两种通道执行同一落库+signal 广播逻辑。</summary>
    private async Task<bool> SendMessageHttpAsync(string json)
    {
        try
        {
            var resp = await SendWithFallbackAsync(baseUrl =>
                {
                    var req = new HttpRequestMessage(HttpMethod.Post, baseUrl + "/api/message")
                    {
                        Content = new StringContent(json, Encoding.UTF8, "application/json"),
                    };
                    req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
                    return req;
                }, DefaultTimeout).ConfigureAwait(false);
            if (resp is null) return false;
            using var _ = resp;
            return resp.StatusCode == System.Net.HttpStatusCode.OK;
        }
        catch (Exception ex)
        {
            Log.Error($"消息发送异常: {ex.GetType().Name}: {ex.Message}");
            return false;
        }
    }

    public void Dispose()
    {
        _cts?.Cancel();
        _ws?.Dispose();
        _cts?.Dispose();
    }
}
