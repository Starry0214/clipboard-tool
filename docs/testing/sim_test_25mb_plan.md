# PR #1 仿真测试方案（25 MiB 默认不同步 + 三端 P0/P1 性能修复）

## 1. 当前环境（无 Go / .NET / Gradle）离线仿真与契约校验
在当前 VM 直接运行：
```bash
python3 docs/testing/sim_verify_contracts.py
```
该脚本验证：
1. 三端阈值常量一致（`25 * 1024 * 1024` = `26,214,400` 字节）与状态机枚举一致。
2. SQLite 仿真：建表、旧库无损 `ALTER TABLE` 迁移、WAL / `busy_timeout=5000`、`idx_messages_ts` / `idx_media_created_at` / `idx_entries_hash` 索引命中（`EXPLAIN QUERY PLAN`）与 `MessageByID` O(1) 查询。
3. 流式分块 SHA-256 与全量哈希一致性（空文件 / 小文本 / 跨多 8KB 块二进制）。
4. `inSampleSize` 降采样计算边界与 Android `batchDelete` 本地删除 `fully = false` 契约校验。
5. 静态源码回归扫描（确认 `fmt.Fprint(w, string(data))`、`MessagesSince(c.userID, 0)`、`fully = entry.type != "file"` 已清除）。

## 2. 装齐工具链后的端到端仿真矩阵

| 编号 | 端 | 仿真步骤 | 验收标准 |
|---|---|---|---|
| SIM-01 | SyncServer | `cd SyncServer && go test -v -race ./...` | `TestMediaBinaryRoundTripAndContentLength`、`TestMediaManual25MiBPlusOneAllowed`、`TestStorePragmasAndIndexes`、`TestMessageByID`、`TestWSBroadcastUsesMessageByID` 全部 PASS，无 race |
| SIM-02 | SyncServer | `phone-sim` 连本地 `127.0.0.1:8082`，并发上传/下载 2×30 MiB | 进程 RSS 明显低于旧版 `fmt.Fprint(w, string(data))`（无额外整份 string 拷贝），无 `SQLITE_BUSY` |
| SIM-03 | Desktop | `cd ClipboardTool && dotnet build -c Release`，复制 `24.9 MiB` / `25.0 MiB` / `25.1 MiB` 文件 | `≤25 MiB` 自动上传；`>25 MiB` 显示 `>25MB 仅本地` 且 `settings.PendingSync` 无该条目 |
| SIM-04 | Desktop | 右键 `>25MB 仅本地` 条目点 `同步到服务器`（在线 / 断网） | 在线流式上传成功并切换 `manual_synced`；断网提示失败并保持 `local_only_oversize`，不入自动补传队列 |
| SIM-05 | Desktop | 在 `settings.PendingSync` 预埋一条指向 `26 MiB` 文件的旧队列项后重启 | 日志打印出队，后台不触发自动上传，条目变为 `local_only_oversize` |
| SIM-06 | Android | `cd Android && gradle testDebugUnitTest assembleDebug` | `SyncLimitAndPerfTest` 全绿；长按弹操作菜单（`同步到服务器` / `删除`）；多选点“本地删除”不发 WS `delete` |
| SIM-07 | 跨端 | Desktop 手动上传 26 MiB 文件 → Android 接收 | Android 走 `downloadMediaToFile` 流式落盘无 OOM，列表显示正常 |

## 3. 已知前置依赖提示
- 线上部署前需单独核对 `SyncServer/main.go` 是否需要补充 `POST /api/message` 路由（当前 `main` 基线未包含，本 PR 未擅自新增协议路由）。
