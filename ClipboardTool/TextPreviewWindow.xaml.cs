using System.Windows;
using System.Windows.Input;

namespace ClipboardTool;

/// <summary>文本全文预览窗口：双击文本条目时打开，可滚动查看与选中复制。</summary>
public partial class TextPreviewWindow : Window
{
    public TextPreviewWindow()
    {
        InitializeComponent();
        PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape)
                Hide();
        };
        Closing += (_, e) => { e.Cancel = true; Hide(); };
    }

    public void ShowText(Entry entry)
    {
        ContentBox.Text = entry.Content;
        TitleText.Text = $"文本预览  ·  {entry.Content.Length} 字符";
        Show();
        Activate();
    }

    private void OnCopyAll(object sender, RoutedEventArgs e)
    {
        // 统一走 Win32 原生剪贴板（Paster.CopyText）：后台 STA + 占用重试。
        // 不能走 System.Windows.Clipboard：剪贴板被占用时 OpenClipboard 失败会直接抛 COMException 到 UI 线程。
        Paster.CopyText(ContentBox.Text, ex => Dispatcher.BeginInvoke(new Action(() =>
        {
            if (IsVisible)
                MessageBox.Show(this, "复制失败：剪贴板正被其他程序占用，请稍后重试。", "剪贴板助手",
                    MessageBoxButton.OK, MessageBoxImage.Warning);
        })));
    }
}
