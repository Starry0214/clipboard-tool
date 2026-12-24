namespace ClipboardTool;

/// <summary>剪贴板历史条目。</summary>
public sealed record Entry
{
    public long Id { get; set; }
    public string Type { get; set; } = "text"; // text | image | file | files（多文件组：Content 为 JSON 路径数组）
    public string Content { get; set; } = "";
    /// <summary>列表显示用文本（text 条目截断，防超长文本拖垮 WPF 布局）；完整内容始终在 Content。</summary>
    public string DisplayContent { get; set; } = "";
    public byte[]? Thumb { get; set; }
    public byte[]? Image { get; set; }
    /// <summary>内容哈希（入库时计算，跨端删除/置顶的身份依据）。</summary>
    public string Hash { get; set; } = "";
    public bool Pinned { get; set; }
    public long CreatedAt { get; set; }
    public string Source { get; set; } = "local"; // local | phone（同步来源）
    /// <summary>文件/图片字节大小（用于 25 MiB 默认同步阈值判断，避免全量读盘）。</summary>
    public long FileSize { get; set; }
    /// <summary>同步状态："" | local_only_oversize | syncing | manual_synced。</summary>
    public string SyncState { get; set; } = "";
}
