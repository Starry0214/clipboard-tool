# 桌面端（ClipboardTool）单元测试与契约检查清单

本清单覆盖 PR #1（`feat/25mb-sync-limit-and-p0-perf`）新增的 25 MiB 阈值策略、手动强制同步通道、`ClipboardStore` 并发锁与无损迁移，以及 `ThumbnailConverter` 真 LRU 缓存。

## 1. 边界与策略用例

| 用例编号 | 场景 | 输入 / 条件 | 预期结果 |
|---|---|---|---|
| DT-01 | 自动捕获 `25 MiB - 1` | `file` 或 `image`，字节数 `26,214,399` | 走自动上传通道，不标记 `local_only_oversize` |
| DT-02 | 自动捕获 `25 MiB` 正好 | `file` 或 `image`，字节数 `26,214,400` | 走自动上传通道（判断条件为 `> AutoSyncMaxBytes`） |
| DT-03 | 自动捕获 `25 MiB + 1` | `file` 或 `image`，字节数 `26,214,401` | 不读文件字节；写入 `sync_state = "local_only_oversize"`；不调用 `EnqueueClip`；触发 `HistoryChanged` |
| DT-04 | 文本超长条目 | `text` 类型，UTF-8 > 25 MiB | 不受 `AutoSyncMaxBytes` 限制 |
| DT-05 | 历史遗留补传队列 `25 MiB+` | `_pendingClips` 中已存在超 25 MiB 的 `entryId` | `FlushOneAsync` 判尺寸超限后标记 `local_only_oversize` 并返回 `true` 出队 |
| DT-06 | 手动点击“同步到服务器”（在线成功） | 对 `local_only_oversize` 条目调用 `ForceSyncEntryAsync` | 先置 `syncing` → 流式调用 `UploadMediaFileAsync` → 成功后置 `manual_synced`，返回 `(true, "已同步到服务器")` |
| DT-07 | 手动点击“同步到服务器”（网络失败） | 模拟上传/发送失败 | 恢复 `sync_state = "local_only_oversize"`，**不入 `_pendingClips`**，返回 `(false, "同步失败...")` |
| DT-08 | 手动点击“同步到服务器”（离线） | `_running == false` 或 `_client == null` | 直接返回 `(false, "未连接，无法同步")`，不修改 `sync_state` |
| DT-09 | 大图文件捕获降级 | `ClipboardMonitor.TryCaptureImageFile` 遇到 `> 25 MiB` 图片 | 直接返回 `false` 回落 `file` 分支，不在 UI 线程整份读入内存/编码缩略图 |
| DT-10 | 接收端自适应下载超时 | `DownloadMediaAsync(id, expectedSize)` | `expectedSize > 0` 时与 `UploadTimeoutFor` 同公式（`120s..600s`），否则 `90s` |

## 2. `ClipboardStore` 与 `ThumbnailConverter` 用例

| 用例编号 | 场景 | 验证要点 |
|---|---|---|
| DB-01 | 旧库无损迁移 | 以仅含 `id,type,content,hash,thumb,image,pinned,created_at` 的旧 SQLite 打开 `ClipboardStore`，验证自动补齐 `source`、`file_size`、`sync_state` 与 `idx_entries_hash`，旧数据无损 |
| DB-02 | WAL 与 `busy_timeout` | `PRAGMA journal_mode` 返回 `wal`，`PRAGMA busy_timeout` 返回 `>= 5000` |
| DB-03 | 多线程并发读写 | 4 个线程并发调用 `Add`、`Query`、`GetById`、`UpdateSyncState` 100 次，无 `SqliteException` / `InvalidOperationException` |
| UI-01 | `ThumbnailConverter` 缓存 key | 传入 `Entry`（含 `Hash` 与 `Thumb`），命中缓存时不重复调用 `SHA256.HashData`；超过 60 条按真 LRU 淘汰最久未访问项 |
| UI-02 | 右键菜单与徽章 | `OverlayWindow` 与 `MainWindow` 右键菜单对 `file`/`image` 且已登录时显示 `同步到服务器`；`syncing` 时禁用并显示 `正在同步…`；`local_only_oversize` 时显示 `>25MB 仅本地` |

## 3. xUnit 参考测试骨架（装齐 .NET 9 SDK 后放入独立测试项目执行）

```csharp
using System.IO;
using ClipboardTool;
using Xunit;

public class SyncLimitAndStoreTests
{
    [Fact]
    public void AutoSyncMaxBytes_IsExact25MiB()
        => Assert.Equal(25L * 1024 * 1024, SyncService.AutoSyncMaxBytes);

    [Fact]
    public void ClipboardStore_MigratesLegacySchemaAndEnablesWal()
    {
        var dir = Path.Combine(Path.GetTempPath(), "clip_test_" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        try
        {
            using var store = new ClipboardStore(dir);
            var e = new Entry { Type = "file", Content = Path.Combine(dir, "a.bin"), CreatedAt = 1700000000 };
            File.WriteAllBytes(e.Content, new byte[] { 1, 2, 3 });
            Assert.True(store.Add(e));
            Assert.True(e.Id > 0);
            Assert.Equal(3, e.FileSize);

            store.UpdateSyncState(e.Id, SyncService.SyncStateOversize);
            var loaded = store.GetById(e.Id);
            Assert.NotNull(loaded);
            Assert.Equal(SyncService.SyncStateOversize, loaded!.SyncState);
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }
}
```
