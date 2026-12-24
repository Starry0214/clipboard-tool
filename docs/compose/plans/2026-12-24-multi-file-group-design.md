# 多文件组条目（`files`）方案评估与施工文档

> 日期：2026-12-24  
> 范围：桌面端（`ClipboardTool`）为主，同步服务端（`SyncServer`）与 Android 端配套设计  
> 目的：完整支持一次性复制多个文件（如资源管理器框选多个文件 `Ctrl+C`），保留组语义并支持一次性 `CF_HDROP` 回贴、哈希去重、展示预览与跨端同步。

---

## 1. 背景与现状问题

桌面端当前仅支持单文件模型（`Type = "file"`），一次性复制多个文件时整条链路只保留第 1 个文件（`dropFiles[0]`），其余静默丢弃：

| 环节 | 文件与位置 | 现状问题 |
| --- | --- | --- |
| 捕获 | `ClipboardTool/Services/ClipboardMonitor.cs` L96-L169 | `dropFiles` 可拿到完整 `string[]`，但仅 `Length == 1` 时判图片；纯 `FileDrop` 分支硬编码只取 `files[0]`，其余无处理、无日志。含 `Bitmap` 时仅用 `dropFiles[0]` 文件名存单条 PNG。 |
| 占用重试 | `ClipboardTool/Services/ClipboardMonitor.cs` L28, L161 | `_retryPath` 仅支持单个路径。 |
| 存储与哈希 | `ClipboardTool/Services/ClipboardStore.cs` L28-L41, L171-L189, L319 | `entries.content` 存单路径，`hash` 为单文件字节 SHA-256，`DisplayContent` 直接 `Path.GetFileName(content)`。 |
| 回贴 | `ClipboardTool/Services/Paster.cs` L57-L58, L102-L132 | `SetClipboardFiles(string path)` 只写入 `path + "\0\0"`。 |
| UI 与筛选 | `MainWindow.xaml.cs`、`OverlayWindow.xaml.cs`、`DeleteDialog.xaml.cs` | 筛选器只查 `type = 'file'`；双击/预览/另存为/删除预览均假定 `entry.Content` 是单个文件路径。 |
| 同步客户端 | `ClipboardTool/Services/SyncService.cs`、`SyncClient.cs` | 监听 `EntryCaptured` 后只上传 `entry.Content` 发单条 `clip_file`（单 `mediaId/name/size`）。 |
| 同步服务端 | `C:\Android\clipboard-tool\SyncServer\store.go` L234-L261, L354-L382 | `InsertMessage` 与 `Cleanup` 硬编码了 `clip_text` / `clip_image` / `clip_file`，**不认识新类型**（详见 §2.2）。 |

---

## 2. 方案评估与关键决策

### 2.1 方案对比

| 维度 | 方案 A：拆成多条 `file`/`image` | **方案 B：新增 `files` 组条目（推荐）** |
| --- | --- | --- |
| 一次性回贴多文件 (`CF_HDROP`) | 不支持（只能逐个贴） | **完整支持** |
| 历史列表整洁度 | 一次复制 10 个文件刷屏 10 条 | 仅 1 条（如 `报告.pdf 等 10 个文件`） |
| 跨端删除/置顶 | 单文件维度，易拆散 | 整组统一哈希，原子删除/置顶 |
| 改动范围 | 仅 `ClipboardMonitor.cs` | 桌面端 + `SyncServer`（必改）+ Android（配套） |

> 决策：按方案 B「多文件组条目」施工，**不破坏存量单文件 `file` / `image` 数据与协议**（单文件复制仍走现有 `file` / `image` 分支，`dropFiles.Length >= 2` 才走 `files`）。

### 2.2 必须注意的 3 个后端硬约束（`SyncServer/store.go`）

1. **`InsertMessage` 的 `hash` 提取**：当前只处理 `clip_text`/`clip_image`/`clip_file`/`delete`/`pin`。若新增 `clip_files` 而不改 `store.go`，`messages.hash` 将为 `NULL`，导致 `delete` 标记无法清除、`pins` 置顶保护失效。
2. **`Cleanup` 第 1、2 步消息清理**：硬编码 `WHERE type IN ('clip_text','clip_image','clip_file')`，必须补上 `'clip_files'`。
3. **`Cleanup` 第 4 步 `media` 引用回收**：硬编码 `CAST(json_extract(payload, '$.mediaId') AS INTEGER)`。`clip_files` 的 `mediaId` 位于 `payload.items[].mediaId`，若不纳入引用集合，**超期后多文件组的 `media` 会被误删**。

> **结论**：只要桌面端会发 `clip_files`，就**必须同步更新并重新部署 `SyncServer`**；否则在服务端就绪前，桌面端可以先落地本地功能并暂缓上报 `clip_files`（或与服务端同期发版）。

---

## 3. 数据模型与哈希规则

### 3.1 SQLite 表结构（无需 `ALTER TABLE`）

复用 `entries` 表，不新增列、不建子表：

| 字段 | 单文件（不变） | 多文件组（新增） |
| --- | --- | --- |
| `type` | `"file"` | `"files"` |
| `content` | `"D:\\a.pdf"` | JSON 字符串数组：`["D:\\a.pdf","D:\\b.docx"]`（保留原顺序；同步落地文件为 `%LocalAppData%\ClipboardTool\files\...`） |
| `hash` | `SHA256(file_bytes)` 大写 hex | 组内容哈希（见 §3.2），大写 hex |
| `file_size` | 单文件字节数 | 组内所有文件字节数之和 |
| `thumb` | `NULL` | `NULL`（一期不拼宫格图；UI 显示多文件图标） |
| `sync_state` | `""` / `local_only_oversize` / `syncing` / `manual_synced` | 同左 |

> 兼容说明：不迁移存量 `type='file'`；新增工具方法统一解析路径列表：
> - 新增 `ClipboardStore.ParseFilePaths(Entry e)`：
>   - `type == "files"`：`JsonSerializer.Deserialize<string[]>(e.Content)`（异常兜底返回空数组）
>   - `type == "file"`：返回 `[e.Content]`（非空时）

### 3.2 组内容哈希算法（三端必须完全一致）

为了保证：
1. 选区顺序不同但文件集合相同时能去重；
2. 某文件被外部程序改写后，依然优先信任入库时记录的 `entry.Hash`；
3. 桌面端 / 服务端 / Android 端算法一致；

定义组哈希：

```text
itemHash_i = SHA256(file_bytes_i)           // 小写 64 位 hex
sorted     = sort_ascending(itemHash_1..n)  // 按字典序升序；是否去重？保留重复项或按集合去重需三端统一，建议不去重（同一文件通常不会出现在同一次 Explorer 多选中）
groupHash  = SHA256("files\0" + join("\n", sorted))
```

- 桌面端 `ClipboardStore.ComputeHash` 入库时仍沿用 `Convert.ToHexString(...)`（大写 hex），`DeleteByHash` / `SetPinnedByHash` 已有 `COLLATE NOCASE`；
- 跨端发送 `pin` / `delete` / `clip_files.payload.groupHash` 时统一 `.ToLowerInvariant()`。
- **任意一个文件不可读时**：不能降级为路径哈希！处理方式见 §5.1（重试整组或跳过入库）。

### 3.3 目录条目说明

`DataFormats.FileDrop` 中可能混入**文件夹路径**（Explorer 复制多个文件夹或文件+文件夹）：
- **一期策略**：
  - `File.Exists(p)` 的常规文件正常计算字节哈希与 `FileSize`；
  - 若包含文件夹（`Directory.Exists(p)`）：本地可选择「跳过文件夹并打日志」或「仅支持本地回贴、标记不同步」（不建议对整目录递归哈希，容易卡死 UI 线程）。
  - **推荐一期明确口径**：过滤出常规文件；若过滤后 ≥2 个按 `files` 入库，==1 个按现有 `file`/`image` 入库，==0 个（全是文件夹）忽略并打 `Log.Info`。若用户明确需要文件夹复制，另起 Phase 3。

---

## 4. 跨端同步协议

### 4.1 `clip_files` 消息格式

复用现有 `POST /api/message` 与 `POST /api/media`（每个文件单独上传拿 `mediaId`，避免服务器引入 zip 打包/解包与大单包超时）：

```json
{
  "type": "clip_files",
  "payload": {
    "groupHash": "64位小写hex",
    "totalSize": 123456,
    "items": [
      { "mediaId": 101, "name": "报告.pdf", "size": 100000, "hash": "64位小写hex" },
      { "mediaId": 102, "name": "数据.xlsx", "size": 23456, "hash": "64位小写hex" }
    ]
  }
}
```

- 复用现有 `delete { hash }`、`pin { hash, pinned }`、`clear {}` 控制消息，**零新增控制类型**。
- `SyncClient.cs` 的 `SyncMessage` 新增可选字段（或保留原始 `JsonElement`）：
  ```csharp
  public sealed record SyncFileItem(long MediaId, string Name, long Size, string? Hash);
  // SyncMessage 追加: List<SyncFileItem>? Items = null
  ```
- `groupHash` 同时用于：
  1. 服务器写入 `messages.hash`（供 `delete`/`pin`/`clear` 软删除匹配）；
  2. 接收端本地去重前预校验。

### 4.2 25 MiB 阈值策略

- 默认按**整组总大小** `totalSize > SyncService.AutoSyncMaxBytes`（25 MiB）判定：
  - 超过则标记 `SyncState = "local_only_oversize"`，仅存本地；
  - 用户在列表右键点「同步到服务器」可绕过阈值手动整组上传（走 `ForceSyncEntryAsync`）。
- 若上传中途部分文件已上传成功拿到了 `mediaId`，补传队列应在 JSON 中记录已上传的 `{ path, mediaId, hash, size }` 映射（或仅重传失败项），避免大文件重复上传。

---

## 5. 桌面端施工清单（`ClipboardTool/`）

### 5.1 `Services/ClipboardMonitor.cs`

1. **`Capture()`**：
   - 在 `DataFormats.Bitmap` 分支中：若 `dropFiles is { Length: > 1 }`，**不要**进 `Bitmap` 分支把多个文件误存成单张 PNG（跳过 `Bitmap` 分支，让它落到下面的 `FileDrop` 分支）。
   - 在 `dropFiles is { Length: > 0 }` 分支中：
     - `dropFiles.Length == 1`：保持现有逻辑完全不变。
     - `dropFiles.Length >= 2`：
       1. 过滤常规文件 `var paths = dropFiles.Where(File.Exists).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();`（有被忽略的目录时 `Log.Info`）。
       2. 若 `paths.Length == 1`：复用单文件/图片捕获分支；若 `== 0`：记录日志并返回。
       3. 计算 `totalSize`（单个 `IOException` 忽略）；构建 `Entry { Type = "files", Content = JsonSerializer.Serialize(paths), FileSize = totalSize, CreatedAt = ... }`。
       4. 调用 `_store.Add(entry)`；成功则触发 `EntryCaptured?.Invoke(entry)` 并打日志 `捕获多文件({paths.Length}个): {firstName} 等`。
       5. 失败且存在 `File.Exists(p) && !IsFileReadable(p)` 的项时：调用重试逻辑。
2. **占用重试**：
   - 将 `_retryPath`（`string?`）扩展为 `_retryPaths`（`string[]?`）；单文件传 `[path]`，多文件传 `paths`。
   - `RetryFileCapture()` 中：单元素走原逻辑（含 `IsImageExt` 补判）；多元素构造 `Type = "files"` 重试入库。

### 5.2 `Services/ClipboardStore.cs`

1. **新增辅助方法**：
   ```csharp
   public static string[] ParseFilePaths(Entry e) { ... }
   public static string[] ParseFilePaths(string type, string content) { ... }
   public static string FormatFilesDisplay(string[] paths)
   {
       if (paths.Length == 0) return "[空文件组]";
       var first = Path.GetFileName(paths[0]);
       return paths.Length == 1 ? first : $"{first} 等 {paths.Length} 个文件";
   }
   ```
2. **`AddCore`**：
   - `fileSize <= 0 && e.Type is "file" or "image" or "files"`：对 `files` 累加所有存在文件的长度。
3. **`ComputeHash`**：
   - 新增 `e.Type == "files"` 分支：按 `ParseFilePaths` 逐个用 `FileShare.ReadWrite` 流式算 SHA-256（小写 hex）；**任意文件不可读返回 `null`**；排序后 `\n` 拼接，取 `SHA256("files\0" + joined)` 大写 hex。
4. **`Query`**：
   - `type == "file"` 筛选条件改为 `type IN ('file', 'files')`（复用现有“文件”分类 Tab，不强行增加第 4 个 Tab 挤占悬浮窗宽度）。
   - `DisplayContent` 映射：
     - `"files"` => `FormatFilesDisplay(ParseFilePaths("files", content))`
     - `"file" or "image"` => `Path.GetFileName(content)`
   - **关键词搜索**（L284-L289）：`content` 本身就是 JSON 路径数组，现有 `content LIKE $kw` 天然能搜到组内任意文件名/路径（注意路径分隔符在 JSON 中被转义为 `\\`，按文件名搜索不受影响）。
5. **`TrimCore` / `Delete` / `DeleteByHash` / `Clear`**：
   - SQL 查询被删条目文件时从 `type IN ('image', 'file')` 改为 `SELECT type, content FROM entries WHERE ... AND type IN ('image', 'file', 'files')`。
   - 对取出的每一行，用 `ParseFilePaths(type, content)` 展开后逐个调用 `TryDeleteFile(f)`（依然严格校验 `_dataDir` 前缀，**绝不触碰本机源文件**）。
6. **`CleanupOrphanFiles`**：
   - SQL 改为 `SELECT type, content FROM entries WHERE type IN ('image', 'file', 'files')`，用 `ParseFilePaths` 展开所有路径加入 `referenced` 集合。**漏改此处会把同步下来的多文件组副本误删为孤儿文件！**

### 5.3 `Services/Paster.cs`

1. **`WriteClipboardWin32`**：
   - `entry.Type == "file"` => `SetClipboardFiles(new[] { entry.Content })`
   - `entry.Type == "files"` => `SetClipboardFiles(ClipboardStore.ParseFilePaths(entry))`
2. **`SetClipboardFiles(string[] paths)`**：
   - 过滤空字符串；若为空直接抛异常走日志。
   - 拼接：`var payload = string.Join("\0", paths) + "\0\0";`
   - `var pathBytes = Encoding.Unicode.GetBytes(payload);`
   - 其余 `DROPFILES`（20 字节头：`pFiles = 20, fWide = 1`）与 `OpenClipboard / EmptyClipboard / SetClipboardData(CF_HDROP, h)` 保持不变。
3. **纯文本粘贴（`plainTextOnly == true`）**：
   - `entry.Type == "files"` 时写入 `string.Join(Environment.NewLine, ClipboardStore.ParseFilePaths(entry))`（每行一个路径，比直接吐原始 JSON 数组实用）。

### 5.4 `Services/SyncClient.cs` & `Services/SyncService.cs`

1. **`SyncClient.cs`**：
   - 新增 `SyncFileItem(long MediaId, string Name, long Size, string? Hash)`，在 `SyncMessage` 增加 `string? GroupHash = null, List<SyncFileItem>? Items = null`。
   - `ParseMessage` 解析 `clip_files` 的 `payload.groupHash`、`payload.totalSize`、`payload.items`。
   - 新增 `SendClipFilesAsync(string groupHash, long totalSize, IReadOnlyList<SyncFileItem> items)`。
2. **`SyncService.cs`**：
   - `GetEntryByteSize`：对 `files` 累加所有存在文件大小，否则回退 `entry.FileSize`。
   - `OnLocalCaptured`：`case "file":` 旁边加上 `case "files":`，复用 25 MiB 总大小判断。
   - `UploadAndSendAsync`：
     - `entry.Type == "files"` 分支：逐文件流式调用 `UploadMediaFileAsync`（带重试），收集 `{ mediaId, name, size, hash }`；若任一文件缺失或失败，整组失败并视情况入 `_pendingClips`。
     - 发 `SendClipFilesAsync(groupHash, totalSize, items)`。
   - `ForceSyncEntryAsync`：`entry.Type == "files"` 复用上述逻辑，绕过 25 MiB 限制。
   - `FlushOneAsync` & `IsClipJson`：识别 `"clip_files"`，按 `entryId` 读库重传。
   - `ComputeSyncHash`：`entry.Type == "files"` 优先返回 `entry.Hash.ToLowerInvariant()`；回退时重新按 §3.2 算组哈希。
   - `ApplyRemote`：新增 `case "clip_files" when m.Items is { Count: > 0 }:`：
     - 逐项调用 `DownloadMediaAsync(item.MediaId, item.Size)`；任意项失败则返回 `false`（清理已落地的临时副本、不推进 `lastSeq`，由后续 signal/轮询重试）。
     - 全部成功后按 `UniqueFileName(_filesDir, SanitizeName(item.Name))` 落盘，序列化路径数组入库 `_store.AddRemote(new Entry { Type = "files", Content = json, ... })`。
     - 去重未新增时逐个删除本次落盘的所有临时副本。

### 5.5 UI 交互

| 文件 | 修改点 |
| --- | --- |
| `DeleteDialog.xaml.cs` | L19 增加 `entry.Type == "files" ? ClipboardStore.FormatFilesDisplay(ClipboardStore.ParseFilePaths(entry))` |
| `MainWindow.xaml.cs` | 双击/预览：`case "files":` 建议打开第一个文件或弹出简短确认「将逐个打开 N 个文件（最多建议打开前 5 个）」/ 打开所在目录（`explorer.exe /select,"path"`）。`canShowSync`（L190）改为 `entry.Type is "file" or "image" or "files"`。 |
| `OverlayWindow.xaml.cs` | `OnPreview`（L525）：同主窗口。`canShowSync`（L460）：加上 `"files"`。`OnSaveAs`（L578）：`full.Type == "files"` 时改用 `System.Windows.Forms.FolderBrowserDialog`（或逐个提示）选择目标目录，将存在的文件逐个复制到该目录（重名追加 `(1)`），任一缺失给出汇总提示。 |

> **XAML 注意**：若新增任何控件或事件，牢记 `AGENTS.md` 中的坑——不要在 XAML 写 `IsChecked="True"` 触发未初始化事件；右键菜单统一复用 `FluentContextMenu` / `FluentMenuItem`。

---

## 6. 服务端施工清单（`C:\Android\clipboard-tool\SyncServer\store.go`）

1. **`InsertMessage`（L234-L261）**：新增 `case "clip_files":`
   ```go
   case "clip_files":
       var p struct {
           GroupHash string `json:"groupHash"`
       }
       if json.Unmarshal(payload, &p) == nil && p.GroupHash != "" {
           hash = p.GroupHash
       }
   ```
2. **`Cleanup`（L354-L382）**：
   - 第 1 步：`type IN ('clip_text','clip_image','clip_file','clip_files')`
   - 第 2 步：`type IN ('clip_text','clip_image','clip_file','clip_files')`
   - 第 4 步（**关键防误删**）：在 `NOT IN (...)` 中补充 `json_each` 解析 `clip_files` 的 `mediaId`：
     ```sql
     DELETE FROM media WHERE user_id = ? AND created_at < ?
       AND id NOT IN (
         SELECT DISTINCT CAST(json_extract(payload, '$.mediaId') AS INTEGER)
         FROM messages WHERE user_id = ? AND type IN ('clip_image', 'clip_file')
       )
       AND id NOT IN (
         SELECT DISTINCT CAST(json_extract(j.value, '$.mediaId') AS INTEGER)
         FROM messages m, json_each(m.payload, '$.items') j
         WHERE m.user_id = ? AND m.type = 'clip_files'
       )
     ```
     > 注意：实施前先写单元测试验证 `modernc.org/sqlite` 支持 `json_each`（当前 modernc sqlite 版本内置 JSON1，但需在 `cleanup_test.go` 实测一条含 `clip_files` 超期与未超期引用用例）。
3. **部署流程**：按 `AGENTS.md`，`GOOS=linux GOARCH=amd64 go build` → `systemctl stop syncserver` → `scp` → `systemctl start syncserver`。

---

## 7. Android 端兼容策略（`C:\Android\clipboard-tool\Android\`）

- **兼容底线（无需立刻改版也能安全共存）**：Android 端 `SyncService.kt`（L693-L750）的 `when (m.type)` 对未知类型 `clip_files` 会自然跳过、不崩溃、不卡死 `lastSeq`。
- **Phase 2 完整适配**（后续按需单独施工）：
  - `LocalStore.kt`：接受 `type = "files"`，`content` 存 JSON 数组，`hash` 按 §3.2 一致算法计算。
  - `SyncService.kt`：接收 `clip_files` 时逐项下载到私有目录；删除/置顶使用 `entry.hash`（即 `groupHash`）；列表显示 `文件名 等 N 个文件`，点击展开文件清单或逐个分享/打开。

---

## 8. 分期落地与验收清单

### 建议分期
1. **Phase 1（服务端）**：改 `SyncServer/store.go` + 补 `store_test.go` / `cleanup_test.go` 并部署（向后兼容旧客户端）。
2. **Phase 2（桌面端）**：按 §5 完成 `ClipboardTool` 改造、构建与本地实测。
3. **Phase 3（可选）**：Android 端接入 `clip_files` 展示与下载；评估文件夹/缩略图拼宫格需求。

### 构建约束提醒
- 在 `ClipboardTool/` 目录下执行构建；先杀旧进程 `ClipboardTool` 防 MSB3021。
- **不要截断** `dotnet build` 输出，检查完整错误/警告。
- 注意 `pwsh` 沙箱下禁止对原生 exe 使用 `2>&1` / `>` 重定向。

### 必测验收场景
- [ ] **单文件回归**：复制单个 docx/pdf/png，仍按 `file`/`image` 正常入库、缩略图、预览、回贴、同步。
- [ ] **多文件捕获**：资源管理器框选 3 个文件（含中文/空格文件名、含 1 张图片）`Ctrl+C` → 列表仅新增 1 条 `files`，显示 `首文件名 等 3 个文件`，归在「文件」筛选下。
- [ ] **多文件回贴 (`CF_HDROP`)**：在另一文件夹按 `Win+V` 选中该组回车 → **3 个文件全部粘贴过去**且内容完整。
- [ ] **纯文本粘贴**：选中多文件组使用「纯文本粘贴」→ 粘贴出 3 行完整文件路径。
- [ ] **组哈希去重**：打乱选中顺序再复制同样的 3 个文件 → 不新增重复条目，原条目移顶。
- [ ] **混入文件夹**：同时复制 2 个文件 + 1 个文件夹 → 忽略文件夹并打日志，2 个文件按 `files` 入库；纯复制 2 个文件夹 → 不崩溃、打日志跳过。
- [ ] **占用重试**：其中 1 个文件被独占锁定 → 触发重试，解锁后整组入库；始终锁定则放弃、不生成路径哈希坏条目。
- [ ] **删除安全**：本机删除/彻底删除多文件组 → **源磁盘文件完好无损**；同步来的副本（`data/files/`）全部清理；重启后 `CleanupOrphanFiles` 不误删现存多文件组副本。
- [ ] **另存为**：在悬浮窗右键另存为多文件组 → 选定目录后全部文件复制成功。
- [ ] **跨端同步与软删除**：
  - 桌面端复制多文件组 → `SyncServer` `messages.hash` 非空且等于 `groupHash`；
  - 另一桌面实例可拉回整组并回贴；
  - `Cleanup` 单元测试：被引用中的 `clip_files` media 即使超期也**不被删除**；被 `delete` / `clear` 标记且未置顶的 `clip_files` 与其无引用 media 会被清理。
- [ ] **>25 MiB 阈值**：总大小超过 25 MiB 的多文件组默认标 `local_only_oversize`，手动点「同步到服务器」可整组上传成功。
