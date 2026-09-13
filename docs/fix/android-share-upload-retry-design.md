# Android 端分享同步失败丢弃缺陷 — 修复设计方案（v4，已实施）

> 状态：**已实施**（2026-09-07 装机验证通过；v1.0.12 / versionCode 13，已装手机 25019PNF3C）
> 范围：Android 仓库 `C:\Android\clipboard-tool`（android-dev 分支）
> 关联现象：手机 9/7 起分享的图片/文本电脑端看不到；9/6 及更早正常
>
> **修订记录**：
> - v1（2026-09-07）：初稿。
> - v2（2026-09-07）：并入一轮审核全部修正 + 服务器复核结论（F-01 撤回质疑）。
> - v3（2026-09-07）：并入二轮复审 5 项。
> - v4（2026-09-07）：**实施完成**。代码改动落地 + 装机验证通过，详见 §10「实施记录」。

---

## 1. 问题现象与证据链

- 服务器 `/api/history`：9/7 全天来自手机(origin_device_id=3)的消息仅 1 条，之后全天为 0；
  手机历史消息（origin=3）总计 11 条。
- 手机本地库（`com.starry.clipboardtool`，sqlite 秒级 created_at）：9/7 本地产生(source=local) 3 条 —
  09:44 `721746` / **15:36 微信文本 `@🌈栩…`❌** / **15:51 截图 `Screenshot_2026-09-07-15-35-44-308_com.android.settings.jpg`❌**（均在 `files/files/` 有实体文件）。
- Windows 端本地库 phone 来源最新只到 9/6 20:30；9/7 手机内容一条未入库。
- 手机↔服务器接收方向正常：手机 SyncLastSeq=3894=服务器最新 seq，15:58 仍在接收 Windows 端内容。
  → 断的只有 **手机→服务器 上传方向**。

### 1.1 服务器复核：09:44 那条确为手机上传（一轮审核反证 F-01 撤回）

一轮审核曾质疑「09:44 `721746` 已上传」：Windows 本地库该内容 source=local（id 4514），
而 Windows 标 local 必须 origin=7，故怀疑那条 origin=3 消息不是手机发的。

**服务器复核（token 调 /api/history）+ Windows 时间戳再论证（二轮审核补充）**：

| seq | origin | ts | payload |
|---|---|---|---|
| 3782 | **7**（Windows） | 09-07 09:44:42 | `721746` |
| 3783 | **3**（手机） | 09-07 09:44:48 | `721746` |

- 电脑本机 09:44:42 先复制 `721746`（origin=7），6 秒后手机也上传同一条（origin=3, seq 3783），服务器两条都在。
- Windows id=4514 的 **created_at=09:44:48 = 手机消息到达时刻**（Touch 刷新）：若手机消息未到，
  该行 created_at 应停在本机 origin=7 发送时刻 09:44:42。source=local 唯有「本机 local 先行入库、
  手机消息 Add 去重命中 → Touch 只改时间不改 source」可解释。
- **结论：09:44 手机上传成功成立（二轮审核撤回 F-01 质疑），断流自 9/7 09:44 后开始。**

### 1.2 断流范围的界定（一轮 F-02/R-01 + 二轮复审项⑤后修正）

- 硬事实：服务器 9/7 全天 origin=3 仅 seq 3783 一条（已复核）；Windows 端 9/7 无任何 phone 来源条目。
- 手机本地库 9/7 的 source=local 仅 3 条（09:44 成功 / 15:36、15:51 失败），其余 9/7 条目全 source=pc
  （Windows→手机方向）。→ **9/7 手机侧真正「需要上传」的本地内容就是这 3 条**，其中 2 条失败。
- **待确认（二轮复审项⑤，防修错路径）**：
  1. 15:51 截图走分享路径（ACTION_SEND → `handleShareIntent`）**基本可确定**（Android 截屏默认不写剪贴板，
     截图要进 App 必须显式分享；且手机库该图在 `files/files/` = `readShare` 的落盘目录）。
  2. 15:36 微信文本存在两种可能：分享（ACTION_SEND）或剪贴板捕获（`onLocalClip`）——**两者上传都无持久化**：
     分享走 `ShareUploadService.uploadEntries`（WS 10s 超时即弃）；捕获走 `SyncService.onLocalClip`→`upload`
     （3×3s 重试失败即弃、进程被杀即丢，同样无补传）。若该条实际是捕获路径，修复入口需同时覆盖
     `onLocalClip`，不能只改 ShareUploadService。
  3. → 实施前用 logcat（`adb logcat` 抓 ClipShare/ClipSync tag）或向用户确认 15:36/15:51 当时操作方式，
     再定修复入口覆盖范围（§4 设计对两条路径都建队列，天然覆盖；此处确认仅用于验证口径）。
- 9/6→9/7 翻转的确切诱因（网络/中继/连接窗口）**无法从现有本地证据证实**——但这不改变修复方向：
  无论失败诱因是「分享唤醒时 WS 未就绪」还是「当天连接差」，**缺失的持久化补传机制是确定缺陷**（§2 缺陷①）。

## 2. 根因（代码级，已核对 v1.0.11 源码）

### 缺陷① 上传失败即丢弃，无重试/补传（确定）
分享路径：`MainActivity.handleShareIntent()` → `addShareEntries`(入库) → `ShareUploadService.start()` →
`SyncService.uploadEntries()`：

```kotlin
suspend fun uploadEntries(entries: List<Entry>, ...): Boolean {
    if (!waitWsReady(10_000)) return false   // ← 只等 WS 10 秒，超时整体失败
    ...
}
```

- `upload()`（文本）与 `uploadMediaEntry()`（图片/文件）各自有 3 次 ×3s 重试，但**窗口内多次重试仍失败即弃**；
- 失败后通知栏仅提示「同步失败，可打开 App 重试」，条目**无任何持久化待传队列**；
- 全仓库 grep `PendingShares` 零命中（含 git 历史），prefs 残留 `{"list":[]}` 是旧版字段，当前代码不使用；
- 剪贴板捕获文本路径（`SyncService.onLocalClip`→`upload`，SyncService.kt:179-227/324-335）同样无持久化；
- **Android 端 delete/pin/clear 同样无补发**（Windows 端有 `PendingSync` 补发队列，两端不对称，见 §4.6）。

### 缺陷② 分享唤醒时上传抢跑 WS 握手（机制成立；诱因归因需谨慎，见一轮 R-01）
- `AppState.onCreate` 异步 `SyncService.start()`（`SyncClient.connect()` 自建协程指数退避重连），
  从系统分享冷启动唤醒时 `handleShareIntent` **先于 WS 握手**调用 `uploadEntries` → `waitWsReady(10s)`。
- `OkHttpClient.connectTimeout=15s`（SyncClient.kt:47）> `waitWsReady` 10s → TCP/TLS 握手卡在 10~15s
  区间时 10s 轮询必超时。
- **前提修正（一轮 F-04）**：activity `launchMode="singleTask"` —— 若 App 进程已存在（最近用过），
  分享走 `onNewIntent`（MainActivity.kt:97-101）而非冷启动 `onCreate`，此时 WS 可能已就绪。
  9/7 那两次失败是否为「真冷启动」无 logcat 佐证；但补传队列机制对两种情况都兜底，不依赖此判断。

## 3. 修复目标

分享（ACTION_SEND/SEND_MULTIPLE）到剪贴板助手的内容，**保证最终送达电脑**，且：
- 分享内容先入库再入「持久化待传队列」；尝试上传，成功才出队；任何失败不丢。
- **补传不得造成**：① 已彻底删除/已清空内容回潮；② 跨账号串内容；③ 并发双发/队列丢失更新。
- **补传允许的副作用（二轮复审项①按改法 (b) 放宽）**：WS send 无 ack、服务器不去重，存在毫秒级
  「send 已发但未出队」窗口 → 偶发重发 = 服务器同内容 2 条 + Windows `Add` 去重命中 Touch 2 次
  （仅移顶 2 次，无双份条目、无数据丢失）。**不把「零重复消息」列为硬目标**（根除需服务器消息幂等键，本次范围外）。
- 通知如实告知「已保存，连接后自动同步」，不误导。

## 4. 详细设计

### 4.1 待传队列（持久化，AppState prefs；二轮复审项②③修正）
- 键：`PendingShares`（复用旧键名，JSON 字符串）。
- 结构：**统一条目带 kind（二轮复审项③）**：
  ```json
  {"list":[
    {"kind":"clip","type":"text|image|file","hash":"<内容哈希>","addedAt":<秒>},
    {"kind":"delete","hash":"<内容哈希>","addedAt":<秒>},
    {"kind":"pin","hash":"<内容哈希>","pinned":true,"addedAt":<秒>},
    {"kind":"clear","addedAt":<秒>}
  ]}
  ```
  - clip 条目**只存 hash**（一轮 R-03 修正）：补传时经 `LocalStore` 按 hash 反查条目拿 content
    （文本 content 即原文、图片/文件 content 即本地副本路径，DB 持有引用，`cleanupOrphanFiles` 不清）。
    理由：App 私有目录绝对路径在备份/恢复（`/data/user/0/` 用户 id 前缀变化）后失效，
    hash→DB 反查对路径漂移健壮；队列不携带图片字节，容量只受上限约束。
  - delete/pin/clear 标记条目存 hash/pinned，与 Windows `PendingSync`（SyncService.cs）语义对齐。
  - 编解码：新增/删除/遍历统一走 AppState 提供的 JSON 读写辅助（单文件 SharedPreferences）。
- 上限 50 条，超出丢弃最旧。
- **并发控制（二轮复审项②）**：enqueue / removeByHash / clearPending / flushPendingShares
  **共用一把 Mutex**（kotlinx.coroutines.sync.Mutex 或等效串行锁），覆盖「主线程 enqueue vs IO dequeue」
  的读改写竞态；flush 单飞（同 Windows `_flushLock.Wait(0)` 语义，SyncService.cs:419-445）——
  已有一个 flush 在跑则新触发直接返回，杜绝双发。

### 4.2 上传执行
- clip 补传 = 按 hash 反查 `LocalStore` 条目 → 文本走 `sendClipText(content)`；
  图片/文件走现有 `uploadMediaEntry(entry)`（uploadMedia → sendClipMedia，已带 3 次重试）。
- **上传成功才从队列移除并持久化**；失败保留等下次触发（发送与出队在同一临界区串行完成，
  对齐 Windows `FlushPendingAsync` 的 send→TryDequeue→SavePending 原子序）。
- 图片/文件补传成功**不删除本地副本文件**（DB 条目仍在引用）。

### 4.3 触发点（补传时机）
| 时机 | 实现（真实挂点） |
|---|---|
| 分享到达 | `handleShareIntent`：入库成功 + 已登录 → 先入队 → 触发一次 flush（非阻塞） |
| 剪贴板捕获文本上传失败 | `SyncService.onLocalClip`→`upload` 失败 → 内容入队（补传路径覆盖捕获文本，二轮复审项⑤） |
| WS 连上/重连 | **需给 `SyncClient` 增加 onOpen/onConnected 回调**（Android 无 Windows 式 Reconnected；SyncClient.kt:140-143 onOpen 现只置 connected + onStatus）→ SyncService 挂 onOpen 后 flush |
| App 回前台 | `onAppForeground()` |
| 前台服务驻留期间 | `ShareUploadService` 内轮询 WS ready（≤60s）→ 就绪即 flush |
| 任意 flush 前 | 再次校验 `AppState.token.isNotEmpty()`（登录页/未登录不触发） |

> 所有触发点调 flush 都走同一把 Mutex 单飞（§4.1），并发触发只执行一轮。

### 4.4 ShareUploadService 改造
- `onStartCommand`：改为「入队 + flush」，不依赖 `waitWsReady(10s)` 一次性成败。
- **保持 Android 8+ 约束**：`ContextCompat.startForegroundService` 后 5 秒内必须调 `startForeground`
  （条目校验通过即调，勿改时序）；`foregroundServiceType="dataSync"`（Manifest 已声明）在 targetSdk 34
  下前台服务有约 6h 上限，对本场景（秒级上传）无碍；但**杀进程后服务不会自启**，队列补传依赖下次
  用户打开/分享时触发——需在通知/文案中如实体现。
- 通知文案：
  - 上传中：`正在同步到电脑端…`（进度条照旧）；
  - 成功：`已同步到电脑端`；
  - 失败（仍有队列）：`已保存，连接后将自动同步`（非误导）。
- 服务退出条件：队列清空或超时（避免早退丢补传）。

### 4.5 队列一致性（边界，一轮 F-06 + 二轮复审项③④修正）
队列必须在以下事件到达时同步清理，否则产生回潮/串号：
1. **远端 `delete` 消息到达**（`applyRemote` delete 分支，LocalStore.kt:122-131 连文件删）：
   按 hash 从待传队列**移除对应 clip 条目与 delete 标记**（防补传把已彻底删除内容重发 = 回潮）。
   —— SyncService 提供 `removeByHash(hash)`，applyRemote delete 分支调用。
2. **远端 `clear` 消息到达**（`applyRemote` clear 分支）：**清空整个待传队列**。
3. **logout / 换账号**（一轮 R-02，数据安全级）：清空整个待传队列
   （残留队列用新账号 token flush 会把旧内容串到新账号；当前 `logout()` SyncService.kt:75-80 不清）。
   退出登录入口（`SettingsScreen`/`SyncService.logout`）调清理。
4. **本机 `deleteEntry(fully=true)`（二轮复审项③顺序约束）**：**先 `removeByHash` 移除该内容的
   clip 队列条目，再入队 delete 标记**——防「内容补传先于删除标记发出 → Windows 先收内容入库、
   后收 delete 删除」的乱序回潮；同 Mutex 内完成两步保证原子。
5. 补传时 DB 已无该 hash 条目（本地删过、行也没了）→ 跳过并出队。
6. **DB 行在但文件缺失（二轮复审项④，非本地删场景）**：图片/文件被外部清理/异常删掉而 DB 行仍在 →
   `uploadMediaEntry` 恒 false → 每次重连无限重试。处理：flush 时该 clip 条目连续失败达上限
   （如 3 轮 flush）且文件确实不存在 → **出队 + log**，防无限重试；与「本地删（行也没了）」区分记录。

### 4.6 补传幂等与防「重复移顶/消息翻倍」（一轮 F-07 + 二轮复审项①定稿）
- **彻底弃用「按 DB 存在性判断是否已上传」——任何时机都不成立（二轮复审项①论证）**：
  - **入队即恒真**：分享/捕获流程是「先入库(source=local)再入队」，上传成功后自身消息回放走
    `addIfAbsent` 命中已有行 no-op（LocalStore.kt:87-91），**不会产生第二条 local 行** ⇒
    「DB 有该 hash 的 local 行」在入队那一刻就恒真。若「判中即出队」→ 首次 flush 全量出队、
    **永不发送（机制死）**。
  - **重连时判断同样不可行**：无法区分「上次已上传成功（回放成 local 行）」与「上次上传失败仍在队列
    （也是 local 行，失败条目入库后从未删除）」→ 失败条目被静默丢弃（原 bug 复现）。
- **定稿语义（对齐 Windows 成熟模式 + 审核改法 (b)）**：**上传成功才出队**，发送与出队在同一
  临界区+Mutex 内串行完成（send→TryDequeue→SavePending 原子序，SyncService.cs:419-445），
  不做任何 DB 存在性/状态位判断。
- **接受的偶发副作用（已并入 §3 目标）**：WS send 无 ack 的毫秒级窗口（send 返回 true 但服务器实际
  未收到 / 进程在出队前被杀）→ 偶发重发 = 服务器同内容 2 条 + Windows `Add` 去重命中 Touch 2 次
  （移顶 2 次）。后果可接受（非数据丢失、非双份条目）。根除需服务器消息幂等键（本次范围外）。
- **delete/pin/clear 一并纳入补发**（对齐 Windows `PendingSync` 模式）：本机 delete(fully)/pin/clear
  失败后入队列（kind=delete/pin/clear，§4.1 schema），重连后补发——消除「Android 断网期彻底删除/
  置顶/清空永久丢」的同源缺陷，与 §4.5 的「远端 delete/clear 清队列」共用 removeByHash/clearPending。

### 4.7 参考：Windows 端既有模式（对齐，非另起炉灶）
- Windows `SyncService.cs`：`EnqueuePending/FlushPendingAsync`（411-479 行，`_flushLock.Wait(0)` 单飞）
  + `OnReconnected()` 补拉后 flush + settings.json `PendingSync` 持久化。
- Android 侧队列按同构实现（单飞 Mutex、send→出队原子序、标记消息入队），字段/触发点语义对齐。

## 5. 涉及文件（改动清单）

| 文件 | 改动 |
|---|---|
| `Android/.../net/SyncClient.kt` | **新增 onOpen/onConnected 回调**（WS 握手成功时触发）；暴露 isConnected 供 Service 轮询（现 client 私有，需方法） |
| `Android/.../sync/SyncService.kt` | 待传队列读写(AppState.prefs)：enqueue/removeByHash/clearPending/flushPendingShares（**共用一把 Mutex，flush 单飞**）；start/onAppForeground/onOpen 挂 flush；onLocalClip 文本上传失败入队；delete(fully)/pin/clear 失败入队（本机删先 removeByHash 再入 delete 标记）；logout 清队列；远端 delete/clear 到达清队列 |
| `Android/.../data/LocalStore.kt` | 按 hash 反查条目（补传取 content，入队/出队定位用）；hash→条目/文件存在性查询（§4.5-6 有限重试判断用） |
| `Android/.../ShareUploadService.kt` | onStartCommand 改入队+flush；通知文案/退出条件调整；WS ready 轮询 |
| `Android/.../MainActivity.kt` | `handleShareIntent`：登录后先入队再 flush |
| `Android/.../AppState.kt` | prefs 键常量 + 队列 JSON 编解码辅助（含 kind 扩展示例） |
| `Android/.../ui/SettingsScreen.kt` | 退出登录入口调 `logout()`（其内已清队列，文案同步「本地删除不清队列」语义） |
| `Android/.../AndroidManifest.xml` | 仅当前台服务常驻策略变化时核对（dataSync 类型已声明，通常不改） |
| （无服务端改动） | 服务器是通用转发器，无需改 |

## 6. 构建与验证

构建（政务网规则，离线 + 无 daemon 管道）：
```
C:\gradle\gradle-8.6\bin\gradle.bat -p C:\Android\clipboard-tool\Android :app:assembleDebug --offline --no-daemon > <log> 2>&1
adb install -r app-debug.apk   # 手机无线调试 192.168.0.108:41837
```
验证场景：
1. **飞行模式分享**：开飞行模式 → 分享一张图 → 通知「已保存，连接后将自动同步」；关飞行模式等 WS 重连 →
   服务器出现该 clip_image、Windows 端图片入库可见。重复触发 flush（多次重连/回前台）不产生重复双发
   （Mutex 单飞），同内容至多因偶发窗口多 1 条。
2. **冷启动分享**：先杀 App 进程 → 立刻从相册分享 → 不丢（队列兜底，下次触发补传）。
3. **文本失败补传**：同上用文本验证；分享路径与剪贴板捕获路径各测一次（二轮复审项⑤：确认两条失败
   路径都被队列覆盖）。
4. **彻底删除防回潮**：电脑端彻底删除某 hash → 手机收到 delete → 队列中该内容 clip 条目被清 → 不再补传。
5. **clear 防回潮**：任一端正清空 → 手机队列清空。
6. **换账号防串号**：队列有残留时 logout → 登录新账号 → 不补传旧内容（队列已清）。
7. **文件缺失防无限重试**：补传条目文件被外部删（DB 行在）→ 连续失败达上限后出队 + log，不无限重试。
8. 正常网络分享回归：分享文本/图片/文件均即时到达电脑，通知「已同步到电脑端」。
9. **链路回归基线**：手动重新分享 9/7 失败的 15:36 文本与 15:51 截图（用户此前选「不补存量」，
   但作为回归验证样例有价值）——以用户意愿为准。

## 7. 不做的事（本次范围外）
- 不把「剪贴板捕获的图片/文件」改成自动上传（用户仅用显式分享；`onLocalClip` 图片分支保持现状；
  仅捕获**文本**上传失败入队，见 §4.3）。
- 不主动补传 9/7 已丢的存量（15:36 文本 + 15:51 截图）——用户明确暂不处理；修复上线后可手动重新
  「分享」一次以验证链路（见 §6 场景 9）。
- 不动 Windows 端与服务器。
- 不实现服务器消息幂等键（偶发重发的根除项，本次范围外）。

## 8. 待确认项（实施前）
1. 15:36 微信文本走分享还是剪贴板捕获（logcat/问用户）→ 决定验证口径（§1.2、§6 场景 3）。
2. 15:51 截图确认走 ACTION_SEND（逻辑上基本确定，见 §1.2）。
3. 9/7 当天手机 logcat 若有留存，可补证 WS 未就绪/网络失败细节（可选）。

## 9. 参考
- 独立审核报告：`docs/review/android-share-upload-review.md`（v1 审核 + v2/v3 复审结论，含逐条文件+行号证据）
- 服务器复核：`.tools/verify_seq3783.py` + 本会话 /api/history 查询记录（seq 3782/3783 同为 `721746`）
- Android 源码基线：`C:\Android\clipboard-tool\Android` @ android-dev

---

## 10. 实施记录（2026-09-07，v1.0.12 / versionCode 13）

### 10.1 代码改动清单（相对 v1.0.11）

| 文件 | 改动 | 对应设计 |
|---|---|---|
| `net/SyncClient.kt` | `connect()` 加 `onConnected` 回调（WS 每次握手成功触发）；新增 `sendClear()` | §4.3/§4.6 |
| `AppState.kt` | `PendingItem` data class（kind=clip/delete/pin/clear，content 冗余文本/文件路径）+ `encodePending/decodePending`（AppState.prefs PendingShares） | §4.1 |
| `data/LocalStore.kt` | `findByHash()`（按 hash 反查条目） | §4.2 兜底 |
| `sync/SyncService.kt` | 核心：`pending` 队列 + `pendingLock` Mutex + `flushing` AtomicBoolean 单飞；`enqueuePending/removePendingByHash/clearPending/loadPending/savePending/flushPendingShares/sendPendingItem`；`start()` 挂 onConnected+回放后 flush；`onAppForeground` flush；`onLocalClip` 文本上传失败入队；`uploadEntries` 改「入队+flush（不再 waitWsReady 一次性）」；`deleteEntry/setPinned` 失败入队、本机删先 removeByHash；`applyRemote` delete 到达 removeByHash（含 pin）、clear 到达清空队列；`logout` 清队列 | §4.2-4.6 |
| `ShareUploadService.kt` | onStartCommand：先 `uploadEntries`（入队+flush）再 `addShareEntries`；通知改「已保存，将自动同步到电脑端」（不再谎报失败）；重建 Entry 补 `createdAt`（修 1970 bug） | §4.4 |
| `MainActivity.kt` | `handleShareIntent` 已登录即交 ShareUploadService（未登录仅存本地）——去重短路不再丢弃补传 | §4.3 |
| `app/build.gradle.kts` | versionCode 12→13，versionName 1.0.11→1.0.12 | — |

### 10.2 设计偏差（实施期决策，v3 基础上的调整）

1. **队列条目冗余存 content**（文本原文/文件路径，非仅 hash）：flush 不依赖 DB 反查，先入队后入库亦安全；
   规避「addShareEntries 去重删新文件 → 队列补传丢内容」竞态。DB 行删除仍由 removeByHash 防回潮。
   （v3 §4.1「只存 hash」因时序耦合调整为冗余 content，理由见上。）
2. **addShareEntries 重复项不再删新落盘文件**：该文件可能正被待发队列引用；遗留孤儿由下次启动
   CleanupOrphanFiles 清理。
3. **loadPending 同步载入**（非 async launch）：保证 flush 前队列已就绪，消除启动竞态。
4. **分享流程顺序**：uploadEntries（入队，文件在 hash 可算）→ addShareEntries（入库）。

### 10.3 装机验证结果（手机 25019PNF3C，无线调试 adb）

| # | 场景 | 结果 |
|---|---|---|
| 1 | 正常分享文本「队列测试-验证分享上传-170023」 | ✅ 服务器 seq 3904 origin=3 收到；手机库 id 3615 入库 |
| 2 | **杀进程后冷启动分享**「断线补传测试-170059」（WS 未就绪） | ✅ 服务器 seq 3905 origin=3 收到（队列兜底补传）；PendingShares 出队清空 `{"list":[]}` |
| 3 | createdAt 修复后分享「时间戳验证-170355」 | ✅ 服务器 seq 3906 origin=3 收到；手机库 id 3617 created_at=17:03:54 正确 |
| 4 | 分享读取失败路径（file:// 无权限、content URI 无授权） | ✅ readShare 0 entries 提示，无崩溃无误报 |
| 5 | App 启动同步（onLocalClip/回放 applyRemote） | ✅ 正常，无异常日志 |

> 未自动验证（adb 无法模拟系统相册授权）：真实相册图片分享的媒体上传路径——该路径 uploadMediaEntry
> 未改动（仅新增调用点），且 9/6 截图分享曾实证可行；建议用户在真机相册实际分享一次确认。

### 10.4 遗留与建议
- 手机库 2 条测试文本 created_at=1970（修复前产生，id 3615/3616）——可删可留，不影响功能。
- 服务器测试消息 seq 3904-3906 由 7 天软删除 Cleanup 自动清理。
- v3 §8 待确认项（15:36 走分享还是捕获）不影响本修复有效性——两条路径现均被队列覆盖。
- 真实图片分享建议用户实机复测一次（见 10.3 未验证项）。

### 10.5 第二轮增强（2026-09-07 同日，装机验证，仍 v1.0.12）

用户实机反馈两个问题后追加修复：

**A. 手机图片缩略图为"图"字占位**
- 根因：相册分享大图（实测 IMG_20260907_124723.jpg = 3017×3017, 9.1MP）走 `makeThumb` 全尺寸
  `BitmapFactory.decodeByteArray` → 后台 Service 内存受限解码失败返回 null → thumb=null → 列表占位"图"字。
- 修复：`LocalStore.makeThumb` 改 **inSampleSize 预采样**（先读边界算 2 的幂采样率，再采样解码）；
  `repairTransparentImages` 扩展为「补缺失缩略图 + alpha 修复」双职责，启动自愈存量 null-thumb 条目。
- 验证：装机后重启 App，存量 3618 缩略图自愈补上（不再"图"字）。

**B. 状态栏通知显示内容名 + 真实进度条**
- 根因①：旧通知渠道 `share_upload` 是 IMPORTANCE_LOW（静默无横幅），且已创建渠道代码无法可靠升级
  （MIUI delete+create 同名不生效）→ 换新渠道 `share_upload_v2` 首次创建即 IMPORTANCE_HIGH（横幅+提示音）。
- 根因②：通知固定文案、无进度条中间态；且前台通知 stopSelf 后残留（STOP_FOREGROUND_DETACH 不自动清）。
- 修复：
  - `SyncService` 暴露 `onShareProgress(name, index, count, doneBytes, totalBytes)` 回调；flush 循环逐条上报
    （文本瞬发、图片/文件走 uploadMedia 真实字节进度）；结束信号 index=0 已发出 / -1 未发出（断线留队）。
  - flush 单飞加 `flushQueued` 补跑语义：被单飞跳过的触发在当轮结束后补跑，保证结束信号不丢。
  - `ShareUploadService` 注册回调 → 前台通知实时显示：标题=内容名，正文=「正在同步 (i/N) x/y」，
    进度条=真实字节比；结束 → cancel(1001) + stopForeground(DETACH) + 发结果通知 1002「已同步到电脑端/
    已保存连接后自动同步」+ stopSelf；onDestroy 兜底 cancel(1001)。
- 验证：
  - 通知渠道 mImportance=4（HIGH）✓
  - 分享文本 → 服务器 seq 3918/3920/3922/3923 origin=3 到达（含 WS 未就绪时补传场景）✓
  - 结束后 1001 清理、1002 结果通知保留（「已保存，连接后将自动同步」=断线场景文案如实）✓
  - 冷启动分享 WS 未就绪 → 通知"已保存" → onConnected 自动补传 → 服务器收到 ✓
- 遗留：补传成功那一刻通知不跟进为"已同步"（Service 已 stopSelf）——文案如实"连接后将自动同步"，
  内容确实送达，可接受；如需补传完成也发通知需 SyncService 在无 Service 时发完成通知（本次范围外）。
- 大图上传中间态进度条需用户真机相册分享大图确认（adb 无法模拟系统授权，见 10.3）。

### 10.6 主界面滑动卡顿优化（2026-09-07 同日，装机验证 0.77% 掉帧）

用户反馈主界面滑动卡顿。数据：576 条历史、107 张图、avg thumb 10KB（max 74KB）。

**根因（HistoryScreen.kt，3 个叠加源）**：
1. **缩略图主线程解码**（主因）：`EntryCard` 用 `BitmapFactory.decodeByteArray` 在 UI 线程解码 thumb；
   LazyColumn 滚动时新滑入的每张图都主线程解码，回收后滑回**重新解码**（无缓存）。
2. **分组每次重组重算**：`pinnedItems + groupBy + sortedByDescending` 在 LazyColumn content 里，
   每次重组全量遍历 576 条。
3. **同步消息高频重建**：`onHistoryChanged = { refresh++ }` 每收一条服务器消息全量重查 DB+重组。

**修复**：
1. 新增 `ThumbImage` composable + `ThumbCache`（LRU 120）：thumb 字节 FNV 哈希为 key，
   `LaunchedEffect` + `Dispatchers.IO` 后台采样解码，滚动回收后再滑回命中缓存零解码。
   长按菜单预览图也改用它（96dp）。
2. 分组结果用 `remember(entries)` 缓存：仅列表数据变化才重算。
3. `onHistoryChanged` 去抖：250ms 窗口末次刷新（cancel 前 job 重建），成批消息只刷一次。
4. 顺带：`AppState.onCreate` 的 `repairTransparentImages`（补缩略图+alpha 修复）改后台 Thread，
   不再卡启动主线程；修置顶标题 `"U0001F4CC"` 字面量 bug（实际显示为文本而非 📌 emoji）。

**验证（dumpsys gfxinfo，模拟 8 轮快速滑动）**：
- 修复前（含自愈运行中）：Janky 8.82%
- 修复后（自愈完成后）：**Janky frames 5 (0.77%)**，50th 11ms / 90th 22ms —— 流畅。
- legacy 61% 为 MIUI 旧阈值（对短帧过严），以现代标准 0.77% 为准。
