using System.Net.Http;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;

namespace ClipboardTool;

/// <summary>同步服务器消息（WS 下行信封 / history 条目）。</summary>
public sealed record SyncMessage(
    string Type, long OriginDeviceId, long Seq, long Ts,
    string? Text, string? MediaId, string? Name, long Size, string? Hash = null, bool? Pinned = null);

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

    private readonly string _baseUrl;
    private readonly string _token;
    private readonly string _deviceName;
    private ClientWebSocket? _ws;
    private CancellationTokenSource? _cts;
    private volatile bool _connected;

    public SyncClient(string baseUrl, string token, string deviceName)
    {
        _baseUrl = baseUrl.TrimEnd('/');
        _token = token;
        _deviceName = deviceName;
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

    private static async Task<(long DeviceId, string Token)?> AuthAsync(string endpoint, string baseUrl,
        string username, string password, string deviceName)
    {
        try
        {
            using var cts = new CancellationTokenSource(DefaultTimeout);
            using var req = new HttpRequestMessage(HttpMethod.Post, baseUrl.TrimEnd('/') + endpoint)
            {
                Content = new StringContent(JsonSerializer.Serialize(new
                {
                    username, password, deviceName,
                }), Encoding.UTF8, "application/json"),
            };
            using var resp = await Http.SendAsync(req, cts.Token).ConfigureAwait(false);
            if (resp.StatusCode != System.Net.HttpStatusCode.Created && resp.StatusCode != System.Net.HttpStatusCode.OK)
                return null;
            using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync());
            var root = doc.RootElement;
            return (root.GetProperty("deviceId").GetInt64(), root.GetProperty("token").GetString()!);
        }
        catch (Exception)
        {
            return null;
        }
    }

    public static Task<(long DeviceId, string Token)?> RegisterAsync(string baseUrl, string username, string password, string deviceName)
        => AuthAsync("/api/auth/register", baseUrl, username, password, deviceName);

    public static Task<(long DeviceId, string Token)?> LoginAsync(string baseUrl, string username, string password, string deviceName)
        => AuthAsync("/api/auth/login", baseUrl, username, password, deviceName);

    public async Task<long?> UploadMediaAsync(byte[] data)
    {
        try
        {
            using var cts = new CancellationTokenSource(UploadTimeoutFor(data.Length)); // 见 UploadTimeoutFor：中继吞吐波动极大，按体积给时间
            using var req = new HttpRequestMessage(HttpMethod.Post, _baseUrl + "/api/media")
            {
                Content = new ByteArrayContent(data),
            };
            req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
            using var resp = await Http.SendAsync(req, cts.Token).ConfigureAwait(false);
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

    public async Task<byte[]?> DownloadMediaAsync(long mediaId)
    {
        try
        {
            // 媒体下载独立超时：失败快速返回交给 seq 级重试，不拖住拉取应用循环。
            // 大文件（桌面截图/视频）30s 全局默认在境外中继上不够（12:52 实测 mediaId=1161
            // 两次 TaskCanceled），按请求放宽到 90s。
            using var cts = new CancellationTokenSource(MediaTimeout);
            using var req = new HttpRequestMessage(HttpMethod.Get, $"{_baseUrl}/api/media/{mediaId}");
            req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
            using var resp = await Http.SendAsync(req, cts.Token).ConfigureAwait(false);
            if (resp.StatusCode != System.Net.HttpStatusCode.OK)
            {
                Log.Error($"媒体下载 HTTP 失败: mediaId={mediaId} status={(int)resp.StatusCode}");
                return null;
            }
            return await resp.Content.ReadAsByteArrayAsync(cts.Token).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            Log.Error($"媒体下载异常: mediaId={mediaId} {ex.GetType().Name}: {ex.Message}");
            return null;
        }
    }

    public async Task<List<SyncMessage>?> FetchHistoryAsync(long since = 0)
    {
        try
        {
            using var cts = new CancellationTokenSource(DefaultTimeout);
            using var req = new HttpRequestMessage(HttpMethod.Get, $"{_baseUrl}/api/history?since={since}");
            req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
            using var resp = await Http.SendAsync(req, cts.Token).ConfigureAwait(false);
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

    private static SyncMessage ParseMessage(JsonElement m)
    {
        string? mediaId = null, name = null, text = null, hash = null;
        long size = 0;
        bool? pinned = null;
        if (m.TryGetProperty("payload", out var payload))
        {
            if (payload.ValueKind == JsonValueKind.Object)
            {
                if (payload.TryGetProperty("text", out var t)) text = t.GetString();
                if (payload.TryGetProperty("mediaId", out var id)) mediaId = id.GetRawText().Trim('"');
                if (payload.TryGetProperty("name", out var n)) name = n.GetString();
                if (payload.TryGetProperty("size", out var sz)) size = sz.GetInt64();
                if (payload.TryGetProperty("hash", out var h)) hash = h.GetString();
                if (payload.TryGetProperty("pinned", out var pn)) pinned = pn.GetBoolean();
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
            m.TryGetProperty("ts", out var ts) ? ts.GetInt64() : 0,
            text, mediaId, name, size, hash, pinned);
    }

    /// <summary>建立 WS 长连接并进入读循环；断线自动退避重连直到取消。</summary>
    public async Task ConnectAsync(CancellationToken ct)
    {
        _cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var delay = TimeSpan.FromSeconds(1);
        while (!_cts.IsCancellationRequested)
        {
            try
            {
                using var ws = new ClientWebSocket();
                ws.Options.RemoteCertificateValidationCallback = (_, _, _, _) => true;
                _ws = ws;
                await ws.ConnectAsync(new Uri(WsUrl(_baseUrl, _token)), _cts.Token).ConfigureAwait(false);
                _connected = true;
                delay = TimeSpan.FromSeconds(1);
                Log.Info($"同步 WS 已连接: {_baseUrl}");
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
            using var cts = new CancellationTokenSource(DefaultTimeout);
            using var req = new HttpRequestMessage(HttpMethod.Post, _baseUrl + "/api/message")
            {
                Content = new StringContent(json, Encoding.UTF8, "application/json"),
            };
            req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _token);
            using var resp = await Http.SendAsync(req, cts.Token).ConfigureAwait(false);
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
