using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace ClipboardTool;

/// <summary>
/// 把条目写入剪贴板并向目标窗口模拟 Ctrl+V 完成粘贴。
/// 全部在后台线程执行（UI 零阻塞），统一走 Win32 原生剪贴板（OpenClipboard/SetClipboardData，
/// 同步复制、失败即释放，无 OLE 滞留问题）：文本=CF_UNICODETEXT、文件=CF_HDROP、图片=CF_DIB。
/// </summary>
public static class Paster
{
    /// <summary>粘贴前由调用方保存的目标窗口（Overlay 弹出前的前台窗口）。</summary>
    public static IntPtr TargetWindow { get; set; }

    public static void Paste(ClipboardMonitor monitor, Entry entry, bool plainTextOnly)
    {
        monitor.SuppressNext = true;
        var target = TargetWindow;

        var worker = new Thread(() =>
        {
            try
            {
                NativeMethods.SetForegroundWindow(target);
                Thread.Sleep(20);
                if (plainTextOnly)
                    Retry(() => SetClipboardText(entry.Type == "files"
                        ? string.Join(Environment.NewLine, ClipboardStore.ParseFilePaths(entry)) // 多文件组=每行一个路径（非原始 JSON）
                        : entry.Content)); // 强制纯文本：文本=内容、文件=路径、图片=尺寸
                else
                    WriteClipboardWin32(entry);
                Thread.Sleep(25);
                SendCtrlV();
            }
            catch (Exception ex)
            {
                // 剪贴板持续被占用：复位抑制标志避免吞掉下一次捕获
                monitor.SuppressNext = false;
                Log.Error($"粘贴失败（类型 {entry.Type}）", ex);
            }
        });
        worker.SetApartmentState(ApartmentState.STA);
        worker.IsBackground = true;
        worker.Start();
    }

    /// <summary>复制纯文本到剪贴板（文本预览窗“复制全部”用）：与粘贴同走 Win32 原生写入 + 占用重试，
    /// 后台 STA 线程执行（UI 零阻塞）；失败时记录日志并回调通知调用方。</summary>
    public static void CopyText(string text, Action<Exception>? onFailed = null)
    {
        var worker = new Thread(() =>
        {
            try
            {
                Retry(() => SetClipboardText(text));
            }
            catch (Exception ex)
            {
                Log.Error("复制文本到剪贴板失败", ex);
                onFailed?.Invoke(ex);
            }
        });
        worker.SetApartmentState(ApartmentState.STA);
        worker.IsBackground = true;
        worker.Start();
    }

    // ---- Win32 剪贴板写入（带重试） ----

    private static void WriteClipboardWin32(Entry entry) => Retry(() =>
    {
        if (entry.Type == "image" && entry.Image is not null)
            SetClipboardImage(entry.Image);
        else if (entry.Type == "file")
            SetClipboardFiles(new[] { entry.Content });
        else if (entry.Type == "files")
            SetClipboardFiles(ClipboardStore.ParseFilePaths(entry));
        else
            SetClipboardText(entry.Content);
    });

    private static void Retry(Action write)
    {
        Exception? last = null;
        for (var i = 0; i < 5; i++)
        {
            try
            {
                write();
                return;
            }
            catch (Exception ex)
            {
                last = ex;
                Thread.Sleep(100);
            }
        }
        throw last ?? new InvalidOperationException("剪贴板写入失败");
    }

    private static void SetClipboardText(string text)
    {
        if (!NativeMethods.OpenClipboard(IntPtr.Zero))
            throw new InvalidOperationException("OpenClipboard 失败");
        try
        {
            NativeMethods.EmptyClipboard();
            var h = Marshal.StringToHGlobalUni(text);
            if (NativeMethods.SetClipboardData(NativeMethods.CF_UNICODETEXT, h) == IntPtr.Zero)
            {
                Marshal.FreeHGlobal(h);
                throw new InvalidOperationException("SetClipboardData 失败");
            }
        }
        finally
        {
            NativeMethods.CloseClipboard();
        }
    }

    private static void SetClipboardFiles(string[] paths)
    {
        var valid = paths.Where(p => !string.IsNullOrEmpty(p)).ToArray();
        if (valid.Length == 0)
            throw new InvalidOperationException("文件路径为空，无法写入剪贴板");
        // DROPFILES 结构（20 字节头）+ UTF-16 路径序列：路径间以 NUL 分隔、整体以双 NUL 结尾（CF_HDROP 多路径）
        var payload = string.Join("\0", valid) + "\0\0";
        var pathBytes = Encoding.Unicode.GetBytes(payload);
        var size = 20 + pathBytes.Length;
        var h = Marshal.AllocHGlobal(size);
        try
        {
            Marshal.WriteInt32(h, 0, 20); // pFiles 偏移
            Marshal.WriteInt32(h, 4, 0);  // pt.x
            Marshal.WriteInt32(h, 8, 0);  // pt.y
            Marshal.WriteInt32(h, 12, 0); // fNC = FALSE
            Marshal.WriteInt32(h, 16, 1); // fWide = TRUE
            Marshal.Copy(pathBytes, 0, h + 20, pathBytes.Length);

            if (!NativeMethods.OpenClipboard(IntPtr.Zero))
                throw new InvalidOperationException("OpenClipboard 失败");
            try
            {
                NativeMethods.EmptyClipboard();
                if (NativeMethods.SetClipboardData(NativeMethods.CF_HDROP, h) == IntPtr.Zero)
                    throw new InvalidOperationException("SetClipboardData 失败");
                h = IntPtr.Zero; // 系统接管内存
            }
            finally
            {
                NativeMethods.CloseClipboard();
            }
        }
        finally
        {
            if (h != IntPtr.Zero)
                Marshal.FreeHGlobal(h);
        }
    }

    /// <summary>写图片到剪贴板：同时提供 CF_DIB（通用位图）与注册格式 "PNG"（真实 PNG 编码字节）。
    /// 关键修复：原实现把 entry 的原始字节（手机端分享常是 JPEG）直接塞进名为 "PNG" 的格式——
    /// 标签是 PNG、内容却是 JPEG。Chrome 粘贴图片时会优先枚举并读取名为 "PNG" 的剪贴板格式按 PNG 解码，
    /// 解码失败导致 getAsFile() 返回空/错误 MIME，被前端 image/{png,jpeg,webp,gif} 白名单拦下。
    /// 现改为按文件头解码后统一重编码为合法 PNG 填入 "PNG" 格式，与 CF_DIB 双保险。</summary>
    private static void SetClipboardImage(byte[] data)
    {
        var src = ClipboardMonitor.DecodePng(data);   // 按文件头自动识别 PNG/JPEG/GIF…
        using var bmp = BitmapFromSource(src);        // → GDI+ Bitmap（CF_DIB 源，内部处理透明合成白底）
        var hDib = ConvertToDib(bmp);
        var realPng = ClipboardMonitor.EncodePng(src);// 真实 PNG 编码（原始是 JPEG 时不再误标为 PNG）
        var hPng = CopyBytesToHGlobal(realPng);
        try
        {
            if (!NativeMethods.OpenClipboard(IntPtr.Zero))
                throw new InvalidOperationException("OpenClipboard 失败");
            try
            {
                NativeMethods.EmptyClipboard();
                // 同时提供 CF_DIB 与 CF_PNG，兼容不同应用对图片格式的识别
                if (NativeMethods.SetClipboardData(NativeMethods.CF_DIB, hDib) == IntPtr.Zero)
                    throw new InvalidOperationException("SetClipboardData(DIB) 失败");
                hDib = IntPtr.Zero; // 系统接管内存
                var pngFormat = NativeMethods.RegisterClipboardFormat("PNG");
                if (NativeMethods.SetClipboardData(pngFormat, hPng) == IntPtr.Zero)
                    throw new InvalidOperationException("SetClipboardData(PNG) 失败");
                hPng = IntPtr.Zero;
            }
            finally
            {
                NativeMethods.CloseClipboard();
            }
        }
        finally
        {
            if (hDib != IntPtr.Zero)
                Marshal.FreeHGlobal(hDib);
            if (hPng != IntPtr.Zero)
                Marshal.FreeHGlobal(hPng);
        }
    }

    private static IntPtr CopyBytesToHGlobal(byte[] bytes)
    {
        var h = Marshal.AllocHGlobal(bytes.Length);
        Marshal.Copy(bytes, 0, h, bytes.Length);
        return h;
    }

    /// <summary>BitmapSource → Bitmap：不透明格式（JPEG 的 Bgr24）24bpp 直通跳过格式转换，透明格式（PNG）合成白底后转 Bgra32
    /// （透明 PNG 粘贴到目标应用显示为黑底/透明，合成白底后为白色）；
    /// 直接拷贝像素，避免 PNG 重编码与多余格式转换（大图这两步是粘贴卡顿主因）。
    /// 兼容所有 WPF 像素格式（Bgr24/Bgra32/Pbgra32/灰度/索引色等），转换异常时按源格式兜底拷贝。</summary>
    private static Bitmap BitmapFromSource(BitmapSource src)
    {
        try
        {
            if (src.Format == PixelFormats.Bgr24)
                return CopyToBitmap(src, System.Drawing.Imaging.PixelFormat.Format24bppRgb);
            var opaque = src.Format == PixelFormats.Bgra32 || src.Format == PixelFormats.Pbgra32
                ? CompositeOnWhite(src)   // 透明 PNG：白底合成
                : src;
            var src32 = new FormatConvertedBitmap(opaque, PixelFormats.Bgra32, null, 0);
            src32.Freeze();
            return CopyToBitmap(src32, System.Drawing.Imaging.PixelFormat.Format32bppArgb);
        }
        catch (Exception)
        {
            // 极端格式/元数据导致转换失败：按源格式直接拷贝，避免粘贴整体失败
            var fmt = src.Format == PixelFormats.Bgr24
                ? System.Drawing.Imaging.PixelFormat.Format24bppRgb
                : System.Drawing.Imaging.PixelFormat.Format32bppArgb;
            return CopyToBitmap(src, fmt);
        }
    }

    /// <summary>带 alpha 的 BitmapSource 合成到白色背景：透明区域变白（保留 RGB 内容），用于粘贴/预览避免黑底。</summary>
    private static BitmapSource CompositeOnWhite(BitmapSource src)
    {
        var w = src.PixelWidth;
        var h = src.PixelHeight;
        var visual = new DrawingVisual();
        using (var dc = visual.RenderOpen())
        {
            dc.DrawRectangle(System.Windows.Media.Brushes.White, null, new System.Windows.Rect(0, 0, w, h));
            dc.DrawImage(src, new System.Windows.Rect(0, 0, w, h));
        }
        var bmp = new RenderTargetBitmap(w, h, 96, 96, PixelFormats.Pbgra32);
        bmp.Render(visual);
        bmp.Freeze();
        return bmp;
    }

    private static Bitmap CopyToBitmap(BitmapSource s, System.Drawing.Imaging.PixelFormat fmt)
    {
        var w = s.PixelWidth;
        var h = s.PixelHeight;
        var bmp = new Bitmap(w, h, fmt);
        var data = bmp.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.WriteOnly, fmt);
        try
        {
            s.CopyPixels(new Int32Rect(0, 0, w, h), data.Scan0, data.Stride * h, data.Stride);
        }
        finally
        {
            bmp.UnlockBits(data);
        }
        return bmp;
    }

    /// <summary>Bitmap → DIB（BITMAPINFOHEADER + 自底向上像素数据），biBitCount 跟随位图格式（24/32）。返回的句柄由调用方管理。</summary>
    private static IntPtr ConvertToDib(Bitmap bmp)
    {
        const int headerSize = 40; // BITMAPINFOHEADER
        var rect = new Rectangle(0, 0, bmp.Width, bmp.Height);
        var bpp = bmp.PixelFormat == System.Drawing.Imaging.PixelFormat.Format24bppRgb ? 24 : 32;
        var lockFmt = bpp == 24 ? System.Drawing.Imaging.PixelFormat.Format24bppRgb
            : System.Drawing.Imaging.PixelFormat.Format32bppArgb;
        var bmpData = bmp.LockBits(rect, ImageLockMode.ReadOnly, lockFmt);
        try
        {
            var stride = Math.Abs(bmpData.Stride);
            var pixelBytes = stride * bmp.Height;
            var h = Marshal.AllocHGlobal(headerSize + pixelBytes);

            Marshal.WriteInt32(h, 0, headerSize);      // biSize
            Marshal.WriteInt32(h, 4, bmp.Width);       // biWidth
            Marshal.WriteInt32(h, 8, bmp.Height);      // biHeight（正=自底向上）
            Marshal.WriteInt16(h, 12, 1);              // biPlanes
            Marshal.WriteInt16(h, 14, (short)bpp);       // biBitCount
            Marshal.WriteInt32(h, 16, 0);              // biCompression = BI_RGB
            Marshal.WriteInt32(h, 20, pixelBytes);     // biSizeImage

            // 逐行复制并垂直翻转（DIB 自底向上）
            var rowBuf = new byte[stride];
            for (var y = 0; y < bmp.Height; y++)
            {
                Marshal.Copy(bmpData.Scan0 + y * bmpData.Stride, rowBuf, 0, stride);
                Marshal.Copy(rowBuf, 0, h + headerSize + (bmp.Height - 1 - y) * stride, stride);
            }
            return h;
        }
        finally
        {
            bmp.UnlockBits(bmpData);
        }
    }

    // ---- 模拟 Ctrl+V ----

    private static void SendCtrlV()
    {
        NativeMethods.keybd_event(NativeMethods.VK_CONTROL, 0, 0, UIntPtr.Zero);
        NativeMethods.keybd_event(NativeMethods.VK_V, 0, 0, UIntPtr.Zero);
        NativeMethods.keybd_event(NativeMethods.VK_V, 0, NativeMethods.KEYEVENTF_KEYUP, UIntPtr.Zero);
        NativeMethods.keybd_event(NativeMethods.VK_CONTROL, 0, NativeMethods.KEYEVENTF_KEYUP, UIntPtr.Zero);
    }
}
