using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;

namespace ClipboardTool;

public partial class MainWindow : Window
{
    private readonly ClipboardStore _store;
    private readonly Settings _settings;
    private ImagePreviewWindow? _preview;
    private TextPreviewWindow? _textPreview;

    /// <summary>来源筛选状态：""=全部、"local"=本机、"phone"=手机。</summary>
    private string _sourceFilter = "";
    private SyncService? _subscribedSync;
    private int _refreshPending;

    public MainWindow(ClipboardStore store, Settings settings)
    {
        InitializeComponent();
        _store = store;
        _settings = settings;
        VersionText.Text = $"v{Updater.CurrentVersion}";
        // 未开启多端同步时来源筛选无意义，隐藏
        SourceFilterPanel.Visibility = _settings.SyncEnabled ? Visibility.Visible : Visibility.Collapsed;
        SearchBox.TextChanged += (_, _) => Refresh();
        UpdateSourceIcon();
        // 双击：图片→大图预览；文本→全文预览；文件→用默认程序打开
        HistoryList.MouseDoubleClick += (_, _) =>
        {
            if (HistoryList.SelectedItem is not Entry entry)
                return;
            // 预览后把该条目移到列表顶部（非置顶），便于知道刚才预览的是哪一条
            _store.TouchById(entry.Id);
            switch (entry.Type)
            {
                case "image":
                    (_preview ??= new ImagePreviewWindow()).ShowImage(_store, entry);
                    break;
                case "text":
                    (_textPreview ??= new TextPreviewWindow()).ShowText(entry);
                    break;
                case "files":
                    OpenFileGroup(entry);
                    break;
                default:
                    OpenFile(entry.Content, entry.Id);
                    break;
            }
            Refresh();
        };
        Closing += (_, e) =>
        {
            // 主窗口关闭即隐藏到托盘，真正的退出走托盘菜单
            e.Cancel = true;
            Hide();
        };
        Closed += (_, _) => UnsubscribeSync();
        // 从任务栏/托盘重新打开时自动刷新列表（最小化恢复、遮挡后激活都覆盖）
        Activated += (_, _) =>
        {
            EnsureSyncSubscribed();
            // 同步开关变化后重新打开主窗口时同步来源筛选显隐
            SourceFilterPanel.Visibility = _settings.SyncEnabled ? Visibility.Visible : Visibility.Collapsed;
            Refresh();
        };
        EnsureSyncSubscribed();
        Refresh();
    }

    public void Refresh()
    {
        if (HistoryList is null)
            return;
        var type = FilterText.IsChecked == true ? "text"
            : FilterImage.IsChecked == true ? "image"
            : FilterFile.IsChecked == true ? "file"
            : null;
        var source = _sourceFilter.Length > 0 ? _sourceFilter : null;
        HistoryList.ItemsSource = _store.Query(SearchBox.Text, type, source);
        HistoryList.SelectedIndex = -1;
    }

    private void OnFilterChanged(object sender, System.Windows.RoutedEventArgs e) => Refresh();

    /// <summary>单击循环切换来源：全部 → 手机 → 本机 → 全部。</summary>
    private void OnSourceFilterCycle(object sender, System.Windows.RoutedEventArgs e)
    {
        _sourceFilter = _sourceFilter switch
        {
            "" => "phone",
            "phone" => "local",
            _ => "",
        };
        UpdateSourceIcon();
        Refresh();
    }

    private void OnSourceMenuOpened(object sender, RoutedEventArgs e)
    {
        // 菜单打开（控件已加载）后预选当前状态对应的菜单项（视觉反馈）
        if (SourceMenuAll is not null)
            SourceMenuAll.IsChecked = _sourceFilter == "";
        if (SourceMenuLocal is not null)
            SourceMenuLocal.IsChecked = _sourceFilter == "local";
        if (SourceMenuPhone is not null)
            SourceMenuPhone.IsChecked = _sourceFilter == "phone";
    }

    private void OnSourceMenuSelect(object sender, RoutedEventArgs e)
    {
        _sourceFilter = sender switch
        {
            MenuItem { Tag: "local" } => "local",
            MenuItem { Tag: "phone" } => "phone",
            _ => "",
        };
        UpdateSourceIcon();
        Refresh();
    }

    /// <summary>切换图标三态显示并更新悬浮提示（当前状态 + 操作说明）。</summary>
    private void UpdateSourceIcon()
    {
        SourceIconAll.Visibility = _sourceFilter == "" ? Visibility.Visible : Visibility.Collapsed;
        SourceIconPhone.Visibility = _sourceFilter == "phone" ? Visibility.Visible : Visibility.Collapsed;
        SourceIconLocal.Visibility = _sourceFilter == "local" ? Visibility.Visible : Visibility.Collapsed;
        var state = _sourceFilter switch
        {
            "" => "全部来源",
            "local" => "只看本机复制",
            _ => "只看手机同步",
        };
        SourceFilterBtn.ToolTip = $"{state} — 单击切换（全部→手机→本机），右键直接选择";
    }

    /// <summary>用系统默认程序打开文件（数据目录内副本先复制到临时目录，防 WPS 等默认程序重存改写）。</summary>
    private static void OpenFile(string path, long entryId = 0) => FileOpener.Open(path, entryId);

    /// <summary>多文件组双击：打开组内第一个文件；空组或首文件缺失时给出简洁提示。</summary>
    private static void OpenFileGroup(Entry entry)
    {
        var paths = ClipboardStore.ParseFilePaths(entry);
        if (paths.Length == 0)
        {
            MessageBox.Show("文件组为空，无法打开。", "剪贴板助手", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        var first = paths[0];
        if (string.IsNullOrWhiteSpace(first) || !File.Exists(first))
        {
            MessageBox.Show("组内首个文件已不存在或不是常规文件，无法打开。", "剪贴板助手",
                MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        OpenFile(first, entry.Id);
    }

    private void OnPin(object sender, RoutedEventArgs e)
    {
        if (HistoryList.SelectedItem is not Entry entry)
            return;
        (Application.Current as App)?.SyncService?.SetPinned(entry, !entry.Pinned);
        Refresh();
    }

    private void OnDelete(object sender, RoutedEventArgs e)
    {
        if (HistoryList.SelectedItem is not Entry entry)
            return;
        var dlg = new DeleteDialog(entry) { Owner = this };
        if (dlg.ShowDialog() != true)
            return;
        (Application.Current as App)?.SyncService?.DeleteEntry(entry, dlg.Fully);
        Refresh();
    }

    private void OnClear(object sender, RoutedEventArgs e)
    {
        // 单层交互：直接弹出清空选择对话框（本机清空 / 彻底清空（多端）），不再套二级菜单与二次确认
        var loggedIn = (Application.Current as App)?.SyncService?.LoggedIn == true;
        var dlg = new ClearDialog(loggedIn) { Owner = this };
        if (dlg.ShowDialog() != true)
            return;
        (Application.Current as App)?.SyncService?.ClearAll(dlg.Fully);
        Refresh();
    }

    private void OnSettings(object sender, RoutedEventArgs e)
    {
        var win = new SettingsWindow(_settings);
        win.Owner = this;
        win.ShowDialog();
        if (win.Applied && Application.Current is App app)
            app.ApplySettings();
    }

    private static Entry? ContextEntry(object sender)
        => sender is MenuItem { Parent: ContextMenu cm } && cm.PlacementTarget is FrameworkElement fe
            ? fe.DataContext as Entry
            : null;

    private void OnContextMenuOpened(object sender, RoutedEventArgs e)
    {
        if (sender is ContextMenu cm && cm.PlacementTarget is FrameworkElement fe
            && fe.DataContext is Entry entry)
        {
            if (cm.Items.Count > 0 && cm.Items[0] is MenuItem pin)
                pin.Header = entry.Pinned ? "取消置顶" : "置顶";
            var sync = (Application.Current as App)?.SyncService;
            var canShowSync = sync?.LoggedIn == true && entry.Type is "file" or "image" or "files";
            foreach (var item in cm.Items)
            {
                if (item is MenuItem mi && mi.Tag as string == "sync")
                {
                    mi.Visibility = canShowSync ? Visibility.Visible : Visibility.Collapsed;
                    var isSyncing = entry.SyncState == SyncService.SyncStateSyncing;
                    mi.IsEnabled = !isSyncing;
                    mi.Header = isSyncing ? "正在同步…" : "同步到服务器";
                }
                else if (item is Separator sep && sep.Name == "SyncMenuSep")
                {
                    sep.Visibility = canShowSync ? Visibility.Visible : Visibility.Collapsed;
                }
            }
        }
    }

    private void OnCtxPin(object sender, RoutedEventArgs e)
    {
        if (ContextEntry(sender) is not Entry entry)
            return;
        (Application.Current as App)?.SyncService?.SetPinned(entry, !entry.Pinned);
        Refresh();
    }

    private void OnCtxDelete(object sender, RoutedEventArgs e)
    {
        if (ContextEntry(sender) is not Entry entry)
            return;
        var dlg = new DeleteDialog(entry) { Owner = this };
        if (dlg.ShowDialog() != true)
            return;
        (Application.Current as App)?.SyncService?.DeleteEntry(entry, dlg.Fully);
        Refresh();
    }

    private async void OnSyncToServer(object sender, RoutedEventArgs e)
    {
        if (ContextEntry(sender) is not Entry entry)
            return;
        var sync = (Application.Current as App)?.SyncService;
        if (sync is null)
        {
            MessageBox.Show(this, "未连接同步服务。", "剪贴板助手", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        var (ok, msg) = await sync.ForceSyncEntryAsync(entry);
        Refresh();
        MessageBox.Show(this, msg, "剪贴板助手", MessageBoxButton.OK,
            ok ? MessageBoxImage.Information : MessageBoxImage.Warning);
    }

    private void EnsureSyncSubscribed()
    {
        var current = (Application.Current as App)?.SyncService;
        if (ReferenceEquals(current, _subscribedSync))
            return;
        UnsubscribeSync();
        _subscribedSync = current;
        if (_subscribedSync is not null)
            _subscribedSync.HistoryChanged += OnSyncHistoryChanged;
    }

    private void UnsubscribeSync()
    {
        if (_subscribedSync is not null)
        {
            _subscribedSync.HistoryChanged -= OnSyncHistoryChanged;
            _subscribedSync = null;
        }
    }

    private void OnSyncHistoryChanged()
    {
        if (System.Threading.Interlocked.Exchange(ref _refreshPending, 1) == 1)
            return;
        Dispatcher.BeginInvoke(() =>
        {
            System.Threading.Interlocked.Exchange(ref _refreshPending, 0);
            if (IsVisible)
                Refresh();
        });
    }

    private void OnRefresh(object sender, RoutedEventArgs e) => Refresh();
}
