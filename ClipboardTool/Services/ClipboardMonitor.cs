using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace ClipboardTool;

/// <summary>
/// 事件驱动的剪贴板监听：向隐藏窗口注册 AddClipboardFormatListener，
/// 收到 WM_CLIPBOARDUPDATE 后按 图片 → 文件 → 文本 优先级捕获。
/// 文件优先于文本：WPS 等复制文件时会把文件名/路径作为 UnicodeText 一起放入剪贴板，
/// 若文本优先会把文件误存成文本条目（2026-08-20 实测 WPS 复制 docx 只存了文件名文本）。
/// </summary>
public sealed class ClipboardMonitor
{
    private readonly ClipboardStore _store;
    private HwndSource? _source;
    private bool _paused;

    /// <summary>粘贴器写入剪贴板时置位，抑制随后的监听通知，避免自记自写。</summary>
    public bool SuppressNext { get; set; }

    /// <summary>本地捕获入库成功后触发（同步模块据此上传）。</summary>
    public event Action<Entry>? EntryCaptured;

    private readonly System.Windows.Threading.DispatcherTimer _retryTimer;
    private string[]? _retryPaths;
    private int _retryCount;
    private const int MaxFileRetries = 5; // 文件被占用/OneDrive 云占位时最多重试次数

    // 路径数组 JSON 保留中文等非 ASCII 原字符（只转义引号/反斜杠等必需字符），
    // 列表关键词搜索的 content LIKE 才能直接命中组内中文文件名。
    private static readonly JsonSerializerOptions FilePathJsonOptions = new()
    {
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    public ClipboardMonitor(ClipboardStore store)
    {
        _store = store;
        _retryTimer = new System.Windows.Threading.DispatcherTimer { Interval = TimeSpan.FromMilliseconds(1500) };
        _retryTimer.Tick += (_, _) => RetryFileCapture();
    }

    public bool Paused
    {
        get => _paused;
        set
        {
            _paused = value;
            if (value) SuppressNext = false;
        }
    }

    /// <summary>挂到 WPF 窗口的消息钩子上并注册监听。</summary>
    public void Start(Window owner)
    {
        var source = HwndSource.FromHwnd(new WindowInteropHelper(owner).EnsureHandle())!;
        source.AddHook(Hook);
        _source = source;
        NativeMethods.AddClipboardFormatListener(source.Handle);
    }

    public void Stop()
    {
        if (_source is null)
            return;
        NativeMethods.RemoveClipboardFormatListener(_source.Handle);
        _source.RemoveHook(Hook);
        _source = null;
    }

    private IntPtr Hook(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == NativeMethods.WM_CLIPBOARDUPDATE)
            OnClipboardUpdate();
        return IntPtr.Zero;
    }

    private void OnClipboardUpdate()
    {
        if (_paused || SuppressNext)
        {
            SuppressNext = false;
            return;
        }

        try
        {
            Capture();
        }
        catch (Exception ex)
        {
            // 剪贴板被其他进程锁定或格式无法读取时跳过本次
            Log.Error("剪贴板捕获失败", ex);
        }
    }

    private void Capture()
    {
        var data = System.Windows.Clipboard.GetDataObject();

        string[]? dropFiles = data.GetDataPresent(DataFormats.FileDrop)
            ? data.GetData(DataFormats.FileDrop) as string[]
            : null;

        // 图片优先：资源管理器复制图片时剪贴板同时含 Bitmap 与 FileDrop，按图片保存并保留原名。
        // FileDrop 指向真实图片文件时优先读原始文件字节入库（保原画质、哈希与文件一致，
        // 且微信等来源应用连发多次剪贴板更新时都命中同一哈希，不再产生 file+image 重复条目）
        // 多文件（>=2）即使剪贴板同时带 Bitmap（如框选含图片）也跳过位图分支，交给 FileDrop 按组入库
        if (data.GetDataPresent(DataFormats.Bitmap) && dropFiles is not { Length: > 1 })
        {
            if (dropFiles is { Length: 1 } && IsImageExt(dropFiles[0]) && File.Exists(dropFiles[0])
                && TryCaptureImageFile(dropFiles[0]))
                return;
            if (data.GetData(DataFormats.Bitmap) is BitmapSource bmp && bmp.PixelWidth > 0)
            {
                // 剪贴板 32bpp DIB 位图的 alpha 通道常不可信（来源复制时 alpha 全 0 但 RGB 有效），
                // 原样保存会导致 PNG 与缩略图全透明、WPF 渲染空白（查看器忽略 alpha 显示正常）
                bmp = FixUntrustedAlpha(bmp);
                // 原图保存为 PNG 文件（Content 记录文件路径，粘贴纯文本时可给出路径）
                var png = EncodePng(bmp);
                var thumb = EncodePng(MakeThumb(bmp, 200));
                Log.Info($"捕获图片 {bmp.PixelWidth}x{bmp.PixelHeight}，PNG {png.Length / 1024}KB");
                // 资源管理器复制图片时剪贴板同时含 FileDrop（真实文件名）与 Bitmap，优先用原名
                var path = dropFiles is { Length: > 0 }
                    ? SaveImageWithName(dropFiles[0], png)
                    : _store.SaveImageFile(png);
                var entry = new Entry
                {
                    Type = "image",
                    Content = path,
                    Image = png, // 仅用于内容哈希去重，不入库
                    Thumb = thumb,
                    FileSize = png.Length,
                    CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
                };
                var added = _store.Add(entry);
                if (added)
                    EntryCaptured?.Invoke(entry);
                else
                {
                    try { File.Delete(path); } catch (IOException) { }
                }
                return;
            }
            // 位图声明了但渲染失败（云占位等）→ 继续尝试 FileDrop/文本
        }

        // 文件优先于文本：WPS 等复制文件时剪贴板同时含文件名文本与 FileDrop，
        // 文本优先会把文件误存成文本条目（2026-08-20 实测 WPS 复制 docx 只存了文件名）
        if (dropFiles is { Length: > 0 })
        {
            if (dropFiles.Length == 1)
            {
                CaptureSingleFile(dropFiles[0]);
                return;
            }

            // 多选（>=2）：只保留常规文件（目录/不存在项/重复路径忽略并记日志），保持原顺序
            var rawCount = dropFiles.Length;
            var ignoredDirs = dropFiles.Where(Directory.Exists).ToArray();
            var paths = dropFiles.Where(File.Exists).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            if (ignoredDirs.Length > 0)
                Log.Info($"捕获多文件忽略目录 {ignoredDirs.Length} 个: {string.Join("; ", ignoredDirs)}");
            var nonFileIgnored = rawCount - paths.Length - ignoredDirs.Length;
            if (nonFileIgnored > 0)
                Log.Info($"捕获多文件忽略不存在项/重复项 {nonFileIgnored} 个（原始 {rawCount} 项）");

            if (paths.Length == 0)
            {
                Log.Info($"捕获多文件跳过：无常规文件（原始 {rawCount} 项，其中目录 {ignoredDirs.Length} 个）");
                return;
            }
            if (paths.Length == 1)
            {
                // 过滤后只剩 1 个常规文件：复用单文件/图片原路径
                CaptureSingleFile(paths[0]);
                return;
            }

            var entry = new Entry
            {
                Type = "files",
                Content = JsonSerializer.Serialize(paths, FilePathJsonOptions),
                FileSize = SumFileSizes(paths),
                CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
            };
            if (_store.Add(entry))
            {
                EntryCaptured?.Invoke(entry);
                Log.Info($"捕获多文件({paths.Length}个): {Path.GetFileName(paths[0])} 等");
            }
            else if (paths.Any(p => File.Exists(p) && !IsFileReadable(p)))
            {
                // 存在暂不可读文件（被占用/OneDrive 云占位）：Add 不建坏条目，安排整组重试
                Log.Info($"捕获多文件暂不可读，安排整组重试({paths.Length}个): {Path.GetFileName(paths[0])} 等");
                ScheduleFileRetry(paths);
            }
            else
            {
                Log.Info($"捕获多文件已存在（去重移顶）: {Path.GetFileName(paths[0])} 等 {paths.Length} 个文件");
            }
            return;
        }

        if (data.GetDataPresent(DataFormats.UnicodeText))
        {
            var text = data.GetData(DataFormats.UnicodeText) as string;
            if (!string.IsNullOrEmpty(text))
            {
                var entry = new Entry { Type = "text", Content = text, CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds() };
                if (_store.Add(entry))
                    EntryCaptured?.Invoke(entry);
                Log.Info($"捕获文本 {text.Length} 字符");
            }
        }
    }

    private static bool IsFileReadable(string path)
    {
        try
        {
            // FileShare.ReadWrite：WPS 等以 ReadWrite 访问 + FileShare.Read 独占写打开文件时，
            // File.OpenRead 的 FileShare.Read 共享声明会与之冲突（实测 WPS 打开的 docx 读不了）
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
            return true;
        }
        catch (Exception)
        {
            return false;
        }
    }

    /// <summary>单文件捕获（dropFiles 仅 1 项，或多选过滤后仅剩 1 个常规文件）：图片按图片入库，其余按 file。</summary>
    private void CaptureSingleFile(string path)
    {
        // 图片文件化复制（资源管理器/微信/新点E消息复制图片文件时剪贴板常只有 FileDrop 没有位图）：
        // 单文件且是图片扩展名 → 读原文件按图片入库并生成缩略图，避免误归"文件"分类、列表无预览
        if (IsImageExt(path) && File.Exists(path) && TryCaptureImageFile(path))
            return;
        long fsize = 0;
        try { if (File.Exists(path)) fsize = new FileInfo(path).Length; } catch (IOException) { }
        var entry = new Entry { Type = "file", Content = path, FileSize = fsize, CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds() };
        if (_store.Add(entry))
        {
            EntryCaptured?.Invoke(entry);
            Log.Info($"捕获文件 {path}");
        }
        else if (File.Exists(path) && !IsFileReadable(path))
        {
            // 文件存在但暂不可读（被占用/OneDrive 云占位）：静默跳过会让用户以为没捕获到，安排重试
            Log.Info($"捕获文件暂不可读，安排重试: {path}");
            ScheduleFileRetry(path);
        }
        else
        {
            Log.Info($"捕获文件已存在（去重移顶）: {path}");
        }
    }

    /// <summary>累加组内存在文件的字节数（单个 IOException 忽略）。</summary>
    private static long SumFileSizes(string[] paths)
    {
        long total = 0;
        foreach (var p in paths)
        {
            try { if (File.Exists(p)) total += new FileInfo(p).Length; }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }
        return total;
    }

    /// <summary>文件被占用/云占位时延迟重试捕获（最多 MaxFileRetries 次，每次间隔 1.5s）。单文件传 [path]，多文件整组传 paths。</summary>
    private void ScheduleFileRetry(params string[] paths)
    {
        _retryPaths = paths;
        _retryCount = 0;
        _retryTimer.Stop();
        _retryTimer.Start();
    }

    private void RetryFileCapture()
    {
        _retryTimer.Stop();
        if (_retryPaths is not { Length: > 0 })
            return;
        var paths = _retryPaths;
        if (paths.Length == 1)
        {
            var path = paths[0];
            // 重试时补判图片文件（OneDrive 占位落地后可能是图片）：能按图片入库就按图片
            if (IsImageExt(path) && File.Exists(path) && TryCaptureImageFile(path))
            {
                _retryPaths = null;
                return;
            }
            long rsize = 0;
            try { if (File.Exists(path)) rsize = new FileInfo(path).Length; } catch (IOException) { }
            var entry = new Entry { Type = "file", Content = path, FileSize = rsize, CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds() };
            if (_store.Add(entry))
            {
                _retryPaths = null;
                EntryCaptured?.Invoke(entry);
                Log.Info($"捕获文件（重试成功） {path}");
                return;
            }
            if (++_retryCount >= MaxFileRetries)
            {
                Log.Info($"捕获文件重试放弃（文件仍不可读）: {path}");
                _retryPaths = null;
                return;
            }
            _retryTimer.Start();
            return;
        }

        // 多文件组重试：整组重新入库（任一文件仍不可读时 ComputeHash 返回 null，不生成坏条目）
        var groupEntry = new Entry
        {
            Type = "files",
            Content = JsonSerializer.Serialize(paths, FilePathJsonOptions),
            FileSize = SumFileSizes(paths),
            CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
        };
        if (_store.Add(groupEntry))
        {
            _retryPaths = null;
            EntryCaptured?.Invoke(groupEntry);
            Log.Info($"捕获多文件（重试成功，{paths.Length}个）: {Path.GetFileName(paths[0])} 等");
            return;
        }
        if (paths.All(p => File.Exists(p) && IsFileReadable(p)))
        {
            // 全部可读却未新增：可能是刚解锁（再入库一次），否则即为命中去重（Add 已移顶），不再重试
            if (_store.Add(groupEntry))
            {
                _retryPaths = null;
                EntryCaptured?.Invoke(groupEntry);
                Log.Info($"捕获多文件（重试成功，{paths.Length}个）: {Path.GetFileName(paths[0])} 等");
                return;
            }
            _retryPaths = null;
            Log.Info($"捕获多文件已存在（去重移顶）: {Path.GetFileName(paths[0])} 等 {paths.Length} 个文件");
            return;
        }
        if (++_retryCount >= MaxFileRetries)
        {
            Log.Info($"捕获多文件重试放弃（仍有文件不可读，{paths.Length}个）: {Path.GetFileName(paths[0])} 等");
            _retryPaths = null;
            return;
        }
        _retryTimer.Start();
    }

    internal static byte[] EncodePng(BitmapSource src)
    {
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(src));
        using var ms = new MemoryStream();
        encoder.Save(ms);
        return ms.ToArray();
    }

    /// <summary>按原始文件名保存图片（资源管理器复制图片时剪贴板同时含 FileDrop，用它拿真实文件名）。</summary>
    private string SaveImageWithName(string originalPath, byte[] png)
        => _store.SaveImageFileAs(Path.GetFileName(originalPath), png);

    /// <summary>按扩展名判断是否图片文件（本机捕获与同步接收共用同一判断，2026-08-27 起）。</summary>
    internal static bool IsImageExt(string? path)
    {
        if (string.IsNullOrEmpty(path))
            return false;
        var ext = Path.GetExtension(path).ToLowerInvariant();
        return ext is ".jpg" or ".jpeg" or ".png" or ".gif" or ".bmp" or ".webp" or ".tiff" or ".tif";
    }

    /// <summary>把复制的图片文件按 image 条目入库：读原始文件字节（保留原格式画质）生成缩略图，
    /// 副本按原名存 images 目录（微信/EpointMsg 临时文件之后会被来源应用清理，必须存副本）。
    /// 返回 false = 文件不可读或解码失败（假图/加密媒体），调用方回落"文件"条目。</summary>
    private bool TryCaptureImageFile(string path)
    {
        long fileSize;
        try
        {
            fileSize = new FileInfo(path).Length;
        }
        catch (Exception)
        {
            return false;
        }
        // 大图文件（>25 MiB）直接回落文件分支，避免 UI 线程整份读入内存并编码缩略图
        if (fileSize > SyncService.AutoSyncMaxBytes)
            return false;
        byte[] bytes;
        try
        {
            // FileShare.ReadWrite：文件可能被来源应用（WPS/图片查看器）占用打开
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
            using var ms = new MemoryStream((int)Math.Min(fileSize, int.MaxValue));
            fs.CopyTo(ms);
            bytes = ms.ToArray();
        }
        catch (Exception)
        {
            return false; // 不可读（被独占/OneDrive 未落地）：回落文件分支走占用重试
        }
        try
        {
            var src = DecodePng(bytes); // 按文件头自动识别格式
            var opaque = FixUntrustedAlpha(src);
            var thumb = EncodePng(MakeThumb(opaque, 200));
            var saved = _store.SaveImageFileAs(Path.GetFileName(path), bytes);
            var entry = new Entry
            {
                Type = "image",
                Content = saved,
                Image = bytes, // 仅用于内容哈希去重，不入库
                Thumb = thumb,
                FileSize = bytes.Length,
                CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
            };
            if (_store.Add(entry))
            {
                EntryCaptured?.Invoke(entry);
                Log.Info($"捕获图片(文件) {Path.GetFileName(path)} {src.PixelWidth}x{src.PixelHeight}");
            }
            else
            {
                try { File.Delete(saved); } catch (IOException) { }
                Log.Info($"捕获图片(文件)已存在（去重移顶）: {Path.GetFileName(path)}");
            }
            return true;
        }
        catch (Exception)
        {
            return false; // 扩展名是图片但字节解码失败 → 按文件入库
        }
    }

    /// <summary>等比缩放到最长边不超过 max，超过才缩放。</summary>
    internal static BitmapSource MakeThumb(BitmapSource src, double max)
    {
        var longest = Math.Max(src.PixelWidth, src.PixelHeight);
        if (longest <= max)
            return src;
        var scale = max / longest;
        return new TransformedBitmap(src, new ScaleTransform(scale, scale));
    }

    /// <summary>byte[] 图片（PNG/JPEG 等，按文件头自动识别格式）→ BitmapSource（供回贴与 UI 展示）。</summary>
    internal static BitmapSource DecodePng(byte[] bytes)
    {
        using var ms = new MemoryStream(bytes);
        // BitmapDecoder.Create 按文件头自动选择解码器：手机端分享的图片常是 JPEG 但存成 .png 扩展名，
        // 若固定用 PngBitmapDecoder 会解码失败导致缩略图为空
        var decoder = BitmapDecoder.Create(ms, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
        return decoder.Frames[0];
    }

    /// <summary>剪贴板 32bpp DIB 位图的 alpha 通道常不可信：部分来源复制时 alpha 全 0 但 RGB 内容有效，
    /// 查看器/画图忽略 alpha 显示正常，WPF 渲染则全透明。检测 alpha 全 0 时丢弃 alpha 转不透明 Bgr24；
    /// 存在非 0 alpha（真透明图）则原样保留。</summary>
    internal static BitmapSource FixUntrustedAlpha(BitmapSource src)
    {
        if (HasAlphaChannel(src))
            return src;
        var opaque = new FormatConvertedBitmap(src, PixelFormats.Bgr24, null, 0);
        opaque.Freeze();
        return opaque;
    }

    /// <summary>检测位图 alpha 通道是否存在非 0 像素（全 0 视为 alpha 不可信/全透明，无 alpha 格式视为不透明）。</summary>
    internal static bool HasAlphaChannel(BitmapSource src)
    {
        if (src.Format != PixelFormats.Bgra32 && src.Format != PixelFormats.Pbgra32)
            return true; // 无 alpha 通道（Bgr24 等）视为不透明，无需处理
        var w = src.PixelWidth;
        var h = src.PixelHeight;
        var stride = (w * 4 + 3) / 4 * 4;
        var buf = new byte[stride * h];
        src.CopyPixels(new Int32Rect(0, 0, w, h), buf, stride, 0);
        for (var i = 3; i < buf.Length; i += 4)
        {
            if (buf[i] != 0)
                return true;
        }
        return false;
    }
}
