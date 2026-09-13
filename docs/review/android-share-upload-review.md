# Android 分享上传失败丢弃缺陷 — 独立审核报告

> 审核对象：`docs/fix/android-share-upload-retry-design.md`（待实施设计方案，基线 v1.0.11 / versionCode 12）
> 审核日期：2026-09-07
> 审核方式：独立阅读 Android 源码 + 独立查询两端本地 SQLite + 服务器接口验证（未完成，见 §4）
> 审核者：独立代码审核子代理（无主代理会话上下文，以下结论均经本报告证据核实）

---

## 1. 总体结论

**诊断：基本成立（核心现象与根因①属实），但有 1 处证据链事实错误 + 1 处推理缺口。**

**设计：有条件通过** — 队列 + 自动补传的技术方向正确、改动面合理，但存在 3 处必须修正的缺陷，否则实施后会产生「补传幽灵」/「补传回潮」/「跨账号串内容」等新问题：

1. **队列的「出队即删本地文件」语义缺失**：补传成功就删除图片实体文件会破坏本地库引用（LocalStore 条目 content 指向该文件），且被 `delete` 消息（`deleteByHash` 会连带删文件）击中后补传必然失败（缺 §4.5 风险 3 的处理，见发现 F-06）。
2. **未处理「补传消息从服务器回环」**：手机补传成功后自己会从服务器把自己发的消息拉回来（`applyRemote` 判定 `originDeviceId==deviceId` 标 `local`），Windows 端也会把它当成 `phone` 内容重复入库并移顶——去重只防同内容双份，**不防「移顶/重复 Touch」，也不防服务器消息重复**（见发现 F-07、F-09）。
3. **设计文档引用的「09:44 `721746` 已上传」被本报告证伪**：Windows 库中确有 `721746`（id 4514，source=local 09:44:48），但它不是「手机分享上传成功」的产物——它被 Windows 标成 **local**（本机复制来源），且与 Windows 端 09:44:4x 本机操作时间吻合。结合「手机 15:36/15:51 的两条失败条目在手机本地库中 source=local」，**上传方向是否真的只在「分享唤醒」后失效、还是全天手机→服务器方向本来就没通（只有偶然一次成功），无法仅凭现有本地证据区分**（见发现 F-01、F-02）。

其他逐条核实结果：

- 【正确】缺陷①属实：`uploadEntries` 失败即返回、无任何持久化补传路径（§2 发现 F-03）。
- 【正确】缺陷②的时序机制成立：冷启动分享时 `handleShareIntent` 在 `onCreate` 里先于 `SyncService.start()` 的 WS 建立运行，`waitWsReady` 轮询期间 WS 是否能在 10s 内握手取决于网络（§2 发现 F-04）。
- 【错误/有偏差】§1「9/6 能成功是 WS 恰好在线的偶发」：9/6 的本地条目大多上传成功（Windows 有对应 phone 条目），9/7 全天方向性失效更像「9/7 当天起手机侧网络/连接系统性异常」，设计文档未解释 9/6→9/7 为何突然翻转（§3.3 风险 R-01）。
- 【遗漏】改动清单漏了 `AndroidManifest.xml`（dataSync 前台服务类型限制、SEND/SEND_MULTIPLE mime 声明），漏了 `LocalStore`（补传引用与文件生命周期），漏了「删除防回潮」「clear 防回潮」「logout 队列清理」「失败通知文本同步」等状态（§3 发现 F-05…F-10）。

---

## 2. 证据链核实

### 2.1 Android 代码基线核实

| 项目 | 核实结果 |
|---|---|
| 分支 / 版本 | `android-dev`，HEAD=`ff0537d`；`build.gradle.kts` versionCode=12 / versionName=1.0.11，compileSdk=34，**targetSdk=34**，minSdk=26 |
| 发布提交 | `b12fe58`（2026-08-30，1.0.11），其后 HEAD 只有 gitignore 提交，代码与基线一致 |
| Manifest | `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC` 权限齐全，`ShareUploadService` 声明 `foregroundServiceType="dataSync"`，activity `launchMode="singleTask"`（意味着冷启动分享可能走 `onNewIntent` 而非 `onCreate`，见 F-04 时序细节） |

### 2.2 手机本地库（`.tools/phone_clipboard.db`，550 条）

- entries 表结构与 LocalStore.kt 完全一致（id/type/content/hash/thumb/source/created_at/pinned），`created_at` 为秒级 unix 时间（`datetime(created_at,'unixepoch','localtime')` 解析正常）。
- 9/7 起 source='local' 共 3 条，与设计文档 §1 逐字一致：
  - id=3487 `text` 09:44:44 `721746`
  - id=3508 `text` 15:36:14 `@🌈栩: 小猫有了家。\n客户有了猫\n你有了钱`（微信分享文本）
  - id=3507 `image` 15:51:26 `…/files/files/Screenshot_2026-09-07-15-35-44-308_com.android.settings.jpg`
- 与本地库形成对照：9/4~9/6 的 local 条目共 6 条（11:36 / 15:56 / 21:14 / 11:52 / 18:20 / 20:30），**9/6 及以前每一条手机本地条目都在 Windows 端有对应 phone 条目**（见 §2.3），说明「分享→入库→上传→Windows 入库」链路在 9/6 及以前是通的。
- 手机库中 9/7 大量 `source=pc` 条目（电脑→手机方向正常），最新到 15:58:12，与设计文档「接收方向正常」一致。

### 2.3 Windows 本地库（`%LocalAppData%\ClipboardTool\clipboard.db`）

- **总数恰为 500**（id 43~4632），与 settings.json `MaxEntries:500` 吻合 → 设计文档 §"Windows 端 500 条已满"属实（见发现 F-11）。
- source 分布：local text=398 / local image=85 / local file=10 / **phone text=6 / phone image=1**。
- phone 最新条目：id=4501 `text phone` 09-06 20:30:58 `250448`（对应手机 id=3474 20:30:54）；id=4489 `image phone` 09-06 18:25:52，content=`…\images\Screenshot_2026-09-06-18-20-18-052_…`（9/6 截图在库）。
- **关键反证**：`SELECT * FROM entries WHERE content LIKE '%721746%'` → **id=4514 `text local` 09-07 09:44:48**。即 Windows 端收到过 `721746`，但被标成 **source=local**（本机复制）而非 phone。
- 9/7 Windows 端条目共 124 条，全部 source=local（其中 16:19 前后集中出现一批 09:44~15:48 的手机侧 pc 内容——这是手机端 16:19 打开 App 触发 `onAppForeground` 补拉，把 9/7 白天的电脑端消息回放进来，且按时间戳 09:44~15:48 记录了电脑端本机复制历史；这些内容的 source 也都是 local 或按 originDeviceId 判定）。

### 2.4 服务器 /api/history（未验证）

政务网到 `code.starry0214.one` 与 `107.175.228.83:8081` 的 TLS 均握手失败（`The SSL connection could not be established`），无法独立复现「origin=3 全天仅 1 条」的服务器断言。**该条结论保持「未独立验证，依据主代理历史接口查询」状态**。但服务器断言与两端本地库不冲突（Windows 端 9/7 无任何 phone 来源内容，手机端 15:36/15:51 两条 source=local 未在服务器看到下游落库）——方向上自洽，只是 09:44 那条的「已上传」定性存疑（见 F-01）。

---

## 3. 逐条发现表

### 【正确】F-03 — 缺陷①「失败即丢弃、无补传」属实
- **证据**：`SyncService.uploadEntries()`（SyncService.kt:244-259）开头 `if (!waitWsReady(10_000)) return false`，随后逐个 `upload`/`uploadMediaEntry`；`ShareUploadService.onStartCommand`（ShareUploadService.kt:62-71）唯一出口是 `ok` → 通知「已同步」或「同步失败，可打开 App 重试」后 `stopSelf()`。全仓库 grep `PendingShares|PendingShare` 零命中（工作区 + git `--all` 历史均无）；Android 端**不存在**任何持久化待传队列。Windows 端却有 `PendingSync`（见 F-08）——设计文档「无任何持久化待传/补传机制」就 Android 端而言成立。
- 但注意 `upload()`（文本，SyncService.kt:324-335）本身有 **3 次 × 3s 重试**，`uploadMediaEntry`（279-300）有 **3 次重试**——所以失败并非「一次尝试即弃」，而是「窗口内多次重试仍失败才弃」。设计文档对 retry 现状描述基本准确（没漏路径），只是表述上可更精确。

### 【正确】F-04 — 缺陷②「分享唤醒时 WS 大概率未就绪」机制成立，但有前提修正
- **时序证据**：`AppState.onCreate` → `SyncService.start()`（AppState.kt:19）内部 `c.connect()` 是**异步发起**（SyncClient.connect()，SyncClient.kt:132-171 自建协程 + 指数退避重连），随后才 `fetchHistoryRetry`。`handleShareIntent`（MainActivity.kt:115-134）在 `onCreate` 里**同步**执行：入库 → `ShareUploadService.start()` → 服务里 `uploadEntries` → `waitWsReady(10_000)`。
- **同一进程冷启动路径**：`onCreate` 中 `start()` 先被调（Application.onCreate 早于 Activity.onCreate），`connect()` 已发出，WS 握手 10s 内是否完成取决于到境外中继的连通性——设计文档的「抢跑」机制成立。
- **修正/补充 1（进程可能没被杀）**：activity `launchMode="singleTask"`——若 App 进程已存在（最近用过），分享会走 **`onNewIntent`**（MainActivity.kt:97-101）而不是冷启动 `onCreate`，此时 `SyncService` 可能已运行且 WS 已就绪，则 15:36/15:51 这两次「杀进程后冷启动」的假设不一定成立。要确认 9/7 那两次是否为真冷启动，需 logcat/进程存活记录，现无证据。
- **修正/补充 2（10s 不够是推测）**：`OkHttpClient.connectTimeout=15s`（SyncClient.kt:47）。`waitWsReady` 10s < connectTimeout 15s，若 TCP/TLS 握手恰好卡在 10~15s 区间，10s 轮询必然超时——设计文档的核心机制（窗口内等不到）技术上说得通，但「冷启动 10 秒不够、9/6 是偶发」是**合理推测而非已证实**，缺乏 9/7 当天 logcat 佐证（见 R-01）。

### 【错误】F-01 — 「09:44 `721746` 已上传（origin=3）」与 Windows 库冲突
- **证据**：Windows 库 id=4514 = `721746` source=**local** 09:44:48（§2.3）。
- 如果该消息是手机 origin=3 上传的，Windows 按 `OriginDeviceId==7`（Windows SyncDeviceId=7）判断应标 **phone**（SyncService.cs:542/578 的判定是「==本机 deviceId 才是 local」），不可能标 local。
- 由于 Windows 的 source 标记是确定性逻辑（`originDeviceId==7` 才标 local，SyncService.cs:542/578），**任何 origin=3 到达 Windows 的消息都不可能标 local**——故 id=4514 必然 origin=7（Windows 本机产生，本地 source=local 于 09:44:48，手机端同秒本地条目 09:44:44 与之相差 4s）。手机端 3487 source=local 则要求其 origin=3（手机自己发的消息回放/或手机本机捕获）。两端「同一条 6 位码 4 秒内各自本地产生」在现实中几乎不可能——更可能的解释是其中一端是**自己消息的回放**（8/18 起自己发的消息标 local），或两端先后独立复制过同一验证码类文本。无论哪种，**「服务器上那条 origin=3 的 09:44 消息是手机分享且上传成功」这一叙事都无法由两端本地库证实**：本地 source=local 只说明「本机产生」，不能证明上传成功（分享/剪贴板捕获产生的内容在本地都是 local）。
- **影响**：设计文档 §1「9/7 全天 origin=3 只有 1 条 09:44 且已上传、之后全天为 0」的叙事可能错位——如果那条 origin=3 消息并非手机分享内容，则「9/7 上传方向只在分享唤醒时失败、全天其余正常」就不成立；相反更可能是「9/7 手机→服务器方向整体长期中断」。**该点直接决定修复后如何验证、以及是否需要补 9/7 已丢存量**。需用服务器 SQL 复核 09:44 前后 origin=3 消息的 text/payload 到底是不是 `721746`、以及 Windows 端当天是否多次尝试过分享。

### 【错误】F-02 — 「9/6 及以前正常」的对照只到 9/6 20:30，9/7 全天断流边界解释缺失
- Windows phone 来源最新为 9/6 20:30（id=4501）；手机本地 9/6 还有 20:30:54 一条 local（id=3474）。9/7 的手机 local 条目（09:44 文本、15:36、15:51）在 Windows 端**全部缺席**（含 09:44 那条在内，Windows 端 9/7 没有 phone 来源条目）。
- 也就是说 9/7 **全天**手机产生的任何内容都没能作为 phone 来源到达 Windows，而不只是「分享唤醒那两次」。设计文档把范围框定为「分享唤醒路径」，与「全天无 phone 消息」的证据之间存在缺口（9/7 白天手机端可能还有过其他分享/剪贴板操作，需要手机库 full source=local + 服务器消息双向核对才能确定当天手机侧到底产生过多少条、全部失败还是仅 2 条失败）。

### 【遗漏】F-05 — 改动清单漏了 `AndroidManifest.xml`
- 新方案里 `ShareUploadService` 要「前台服务驻留轮询 WS（≤60s）」「队列清空或超时才退出」——Android 8+ 前台服务受 `foregroundServiceType="dataSync"` 约束：Android 14 (targetSdk 34) 下 dataSync 前台服务有**约 6 小时限制**（对常驻不是问题），但**关键风险**是：分享冷启动场景里 `ContextCompat.startForegroundService` 之后，如果在 **5 秒内**没调 `startForeground` 会抛 `ForegroundServiceDidNotStartInTimeException`（ShareUploadService.onStartCommand 里 `startForeground` 在条目校验后调用，校验通过无碍，但若改为「入队即返回」的架构需保持该时序）。
- 另外设计要新增「补传触发点：WS 首次连上 / 重连」——`SyncService.start()` 里 `connect()` 的 onOpen 回调目前只是 `onStatus("已连接")`，重连逻辑在 SyncClient 内部 `connect()` 协程循环里，**没有暴露「onOpen 事件」给 SyncService**（SyncClient.kt:140-143 只置 `connected=true` + onStatus）。要在「WS 连上」时机 flush，需要给 SyncClient 增加 onOpen/onConnected 回调或在 SyncService 轮询 `isConnected` 边沿——**改动清单没提 SyncClient.kt**（见 F-10）。

### 【遗漏/风险】F-06 — 补传成功出队与文件生命周期的关系（图片/文件）
- 设计 §4.2「上传成功才从队列移除并持久化」，但队列条目对 image/file 只存**本地副本路径**（§4.1）。
- 场景 A：图片分享入库（DB 条目 content=副本路径）→ 入队 → 补传成功 → **条目已由 DB 持有，出队后文件仍在 DB 引用**，只要 DB 条目不被删，文件安全；`cleanupOrphanFiles`（LocalStore.kt:212-227）只清 DB 无引用的文件 → 队列里的文件只要 DB 有引用就不会被清（设计文档 §4.1 第 61 行表述正确）。
- 场景 B（设计文档 §4.5 自述风险）：补传时文件已被清 → 设计说「跳过并出队」。但**文件被清只有两条路**：`deleteByHash`（同步 delete 消息，LocalStore.kt:122-131 连文件删）或 `delete(id)`（本地删，189-193 连文件删）。**如果是远端 delete 消息删的**（即电脑端对同 hash 发过彻底删除），此刻队列里还留着该 hash 准备补传——即使先做了 F-09 的「彻底删除移出队列」，delete 消息是**异步**到达的（`deleteEntry` 本地删只在用户于手机上删时同步发生；远端 delete 到达时手机本地没有触发过 deleteEntry），**远端 delete 不会通知队列**，补传还是会发 → 服务器收到已在 delete 标记后的补传 → Windows 端按 hash 再次入库（delete 标记不阻止重新入库，Windows `Add` 只看 hash 在不在本地表）→ **被彻底删除的内容回潮**。设计 §4.5 只覆盖了「本机 deleteEntry 时移出队列」，漏了「远端 delete 到达时也要移出队列」。
- 场景 C（顺序问题）：分享入库后、补传前，用户**在手机上**对同内容本地删除 → `delete(id)` 删 DB+文件 → 队列还留着 hash → 补传时文件没了 → 按 §4.5「跳过并出队」→ 正确（无回潮）。但若 `deleteEntry(fully=true)` 已把 hash 从队列移除，而远端 Windows 已先收到补传消息（时序竞态），Windows 仍可能短暂入库后再收到 delete——最终态正确（delete 幂等）。低风险。

### 【遗漏/风险】F-07 — 补传幂等性论证不完整：只防「同 hash 双份」，不防「移顶/来源错标/服务器重复消息」
- 设计 §4.6 说「补传同一内容最多让 Windows 端条目时间刷新/置顶，不会双份」——**这句基本正确但不完整**：
  1. Windows `ClipboardStore.Add`（ClipboardStore.cs:109-128）hash 命中 → `Touch(hash)` **刷新 created_at 并顶到最前**。频繁补传（每次 WS 重连 flush 全部 50 条）会让 Windows 历史被反复重排（用户 AGENTS.md 明确记载过「列表重排」是要防的毛病：Android onLocalClip 的 lastClipHash 机制就是为它而设）。
  2. **补传消息回环**：补传成功后，服务器会把该消息广播给手机自己 + Windows。手机端 `applyRemote` 对 `originDeviceId==deviceId` 标 source=local 再 `addIfAbsent`（不 touch，安全）；但 **Windows 端 `originDeviceId==3 ≠ 7` → 标 phone 再 `Add` → hash 命中 → Touch 移顶**。若一条分享内容因网络反复补传（队列未及时出队 + 重连触发），Windows 端会被同一条内容反复「phone 移顶」。
  3. 更关键：**服务器 messages 不去重**（AGENTS.md 记载），若补传与首次上传都成功（首次 upload 其实已发出去，但 send 返回 true 后 WS 断开、服务没收到任何确认，队列未出队 → 重连后再次补传），服务器会有 2 条同内容消息、seq 递增 → Windows 按 seq 两条都会 apply → `Add` 幂等去重（不双份）但 **2 次 Touch**。设计文档把「幂等」定义为「不产生重复条目」是对的，但没意识到「重复 Touch 移顶 + 服务器消息翻倍」本身是可见副作用，且 delete/pin 的 seq 会因此错位（次要）。

### 【遗漏】F-08 — Windows 端已有同类机制（PendingSync 补发队列），Android 方案应与它对齐而非另起炉灶
- **证据**：Windows settings.json 有 `"PendingSync":[]`；Windows `SyncService.cs` 有 `EnqueuePending/FlushPendingAsync`（411-479 行），delete/pin/clear 都入队，`OnReconnected()`（309-343）里补拉后 `FlushPendingAsync`。
- 设计文档把「无补传」限定为 Android 缺陷没错，但**没参考 Windows 的既有补发设计**（同样用 settings JSON 持久化队列 + 重连 flush）——Android 侧照抄 Windows 的成熟模式比重新发明（还漏边界）更稳妥，且**两端队列语义不一致会带来跨端行为差异**（如 Windows 端 delete 入队会补发，Android 端 delete 若不入队则断线期间的彻底删除永不补发——当前 deleteEntry 失败 3 次即弃，Android 也没有 delete 补发！）。

### 【遗漏】F-09 — 设计漏了「Android 端 delete/pin/clear 本身也没有补发机制」这一同源缺陷
- `deleteEntry(fully=true)`（SyncService.kt:339-355）：本地删 → 发 delete，失败 `repeat(3)` 后**直接放弃**，无队列。`setPinned`（358-371）同样。Windows 端有 PendingSync 补发，Android 端没有——**彻底删除在断网时会永久丢失跨端删除**（不是本次现象的直接原因，但新队列机制设计时若只覆盖「分享内容」而不把 delete/pin/clear 也纳入，Android 的跨端删除可靠性仍落后 Windows 一个身位；且 F-06 场景 B 的「远端 delete 到达时清队列」若要做，最好与 delete 消息补发一起设计）。

### 【遗漏】F-10 — 改动清单少了触发点真正需要改的文件：`SyncClient.kt`
- 设计 §4.3 表格声称在「`SyncService.start()` 的 connect 成功回调后（现有 Reconnected 逻辑处）」挂补传，但 **SyncService 里根本没有 Reconnected 逻辑**（`connect` 是 SyncClient 的内部协程，重连由它自己做；SyncService 只有 `start()` 里的一次性 `connect(onMessage,onStatus)` 调用，见 SyncService.kt:88-103）。「现有 Reconnected 逻辑处」是**把 Windows 端的代码结构误当成 Android 端**——Android 端要拿到「WS 连上」事件，必须在 SyncClient 暴露 onOpen 回调或由 SyncService 轮询 `isConnected` 边沿。
- 同样 §4.4「ShareUploadService 内轮询 WS ready（≤60s）」需要能读 `client.isConnected()`——AppState.syncService 的 client 是 private，需加方法。

### 【正确/部分】F-11 — Windows 端「500 条满 + 9/6 截图排位靠后不易翻到」属实
- Windows 库 500 条封顶、phone 图片只有 1 条（9/6 截图 id=4489），在 500 条按 created_at DESC 排序里，id=4489 排在第 144 位（`created_at > 4489's` 的行有 143 条），加上置顶优先排序，确实「不易翻到」。9/6 截图在库、没被 Trim 挤掉（500 条上限内）。**筛选模式无问题**的结论成立（phone 筛选下最新就是 9/6 20:30，没有 9/7 内容可看）。

### 【风险】R-01 — 9/6→9/7 断流的「突然翻转」未解释
- 代码 8/30 已发布 v1.0.11，9/6 正常、9/7 失效，**期间 Android 代码无改动**（8/30 后只有 gitignore 提交）。网络侧（境外中继到政务网时通时断）是 AGENTS.md 记载的已知不稳定源。若 9/7 是「一整天手机→服务器 TCP/WS 都不通」，那 09:44 那条（无论谁发的）能到 Windows 说明服务器本身在线——更可能是「手机侧当天连接差 + 偶发成功一次」。但设计文档把 9/6 成功归因「WS 恰好在线的偶发」无法解释为何 9/6 全天每条都成功（6 条全有 Windows 副本）。这削弱「根因只在上传侧」的把握：**9/7 当天手机是否真的每次分享都尝试过上传、失败几次**，需要服务器 access log 或手机 logcat 佐证，否则修复后「验证场景 1（飞行模式分享补传）」只能证明新机制有效，不能证明当初缺失的就是这个机制。

---

## 4. 网络验证（未完成）

- `https://code.starry0214.one/sync/api/history?since=0` 与 `https://107.175.228.83:8081/api/history?since=0` 均 TLS 握手失败（政务网出口对境外/直连 IP 的 SSL 不可达），**服务器 origin=3 消息计数未独立验证**（标注「未验证」，依据主代理历史接口查询）。

---

## 5. 对设计文档的具体修改建议

| 章节 | 改什么 |
|---|---|
| §1 问题现象与证据链 | 修正「09:44 `721746` 已上传」：Windows 端该内容 source=local，不能作为「上传成功样例」；改为「待服务器 SQL 复核 origin=3 的 09:44 消息 text」。补一条说明：9/7 全天 phone 来源为零，不仅限两次分享——需界定「当天手机共产生哪些待同步内容、全失败还是仅 2 条失败」。 |
| §2 根因 缺陷② | 拆分「机制成立（WS 握手 10s 窗口）」与「9/6/9/7 差异归因（未证实）」；注明 singleTask → 分享可能走 onNewIntent（进程活着时 WS 已就绪，不会失败），真正失败路径需确认是冷启动。 |
| §3 修复目标 | 明确「补传不得导致 Windows 端重复移顶 / 服务器重复消息」为验收条件之一。 |
| §4.2 上传执行 | 补：图片/文件补传成功后**不删除本地副本文件**（DB 条目仍在引用）；文件丢失时的出队策略改为「保留 DB 引用则不入队、直接跳过且**该 hash 同时从本地删除映射中剔除**」并说明与 deleteByHash 的关系。 |
| §4.3 触发点 | 表格第 2/3 行改为真实可实现的挂点：在 SyncClient 暴露 `onOpen` 回调（改动清单补 SyncClient.kt）或 SyncService 轮询 `isConnected()` 上升沿；删掉「现有 Reconnected 逻辑处」的错误引用。 |
| §4.4 ShareUploadService | 增加「5 秒内 startForeground」约束说明（Android 8+ 冷启动）；轮询 WS ready 的 ≤60s 需在 Service 的 scope 里做并受系统后台限制约束（targetSdk 34 dataSync 前台服务无豁免，重启后 App 未被拉起时队列只能等下次用户打开/分享时补传——「杀进程后靠队列兜底」只在下次任意入口触发时才成立）。 |
| §4.5 删除与队列一致性 | 补两条：①远端 `delete` 消息（`applyRemote` delete 分支）到达时，按 hash 移出待传队列；②远端 `clear` 消息到达时，**清空整个待传队列**（否则 F-06 场景 B 的回潮）；③明确「补传跳过并出队」只适用于「本地已无该条目且非远端删除导致」的情形，否则先入后删会静默吞掉远端删除语义。 |
| §4.6 幂等性 | 补：服务器 messages 不去重 + Windows `Add` Touch 移顶 → 补传与首次上传双成功会产生「服务器 2 条同内容消息 + Windows 重复 Touch」。缓解：出队前先本地查 hash 是否已被 `applyRemote` 以 local 身份入库（说明已上传成功过）→ 已存在则直接出队不重发（用 hash 判断即可，无需状态位）。 |
| §5 改动清单 | 补 `SyncClient.kt`（onOpen 回调 / isConnected 访问）、`LocalStore.kt`（补传前 hash 存在性查询、delete 消息联清队列接口）、`AndroidManifest.xml`（如前台服务常驻策略变化）、`HistoryScreen.kt`（确认对话框文案——「本地删除」不清队列语义）、`SettingsScreen.kt`（退出登录时清队列，防换账号后旧 token 补传串内容到新账号——队列里存的 hash 与图片都在本机，token 变了补传会发到新账号！这是**数据安全级问题**，见 R-02）。 |
| §7 不做的事 | 「不补传 9/7 已丢存量」——建议补一条可验证口径：修复上线后手动分享 15:36 文本与 15:51 截图各一次以验证修复，同时保留服务器复核入口。 |

### 【风险】R-02（新增，设计未覆盖）— 退出登录/换账号后队列内容会串号
- 队列持久化在 prefs（AppState），`logout()`（SyncService.kt:75-80）只清 token/lastSeq，**不清队列**。若用户在队列有残留时退出登录再登录另一账号，下次 flush 会用新账号 token 把旧内容（含图片字节）上传到**新账号**——跨账号数据串扰。设计 §4.1 必须加「logout 清队列」。
- 同理，登录页/登录失败时 flush 不应触发（当前 `ShareUploadService.start` 在 token 为空时根本不启动，队列若在未登录时入队则要等登录后才 flush——设计 §4.3 的「分享到达：已登录 → 入队」已处理，但 WS 重连/回前台触发 flush 时要再判一次 `AppState.token.isNotEmpty()`）。

### 【风险】R-03（新增）— prefs 队列不适合大图（JSON 只存路径是 OK 的，但注意容量）
- 队列只存路径+hash（§4.1），文件本体已在 App 私有目录——**路径是可靠的**（App 私有目录文件在重启/杀进程后仍在，`filesDir` 不随进程回收；只有卸载/清数据才消失）。所以「重启后队列还在、文件还在」的前提成立。但 SharedPreferences 是**单文件全量读写**，50 条 JSON 无碍；真正要防的是图片文件被系统「存储清理」清掉（极少见）与 `allowBackup=true` 备份/恢复造成路径失配（恢复设备后 filesDir 路径带用户 id 前缀会变——`/data/user/0/` vs 恢复后可能不同，队列里存的绝对路径会失效 → 补传读文件失败 → 按 §4.5 出队丢弃）。**建议队列存相对路径（相对 filesDir）或 hash，补传时经 DB 反查 content**，路径随环境漂移时仍能工作——比存绝对路径健壮。

---

## 6. 严重性排序问题清单

| 级别 | 问题 | 出处 |
|---|---|---|
| 高 | F-01 证据链定性错误：09:44 消息「已上传」与 Windows local 来源冲突（该内容 Windows 标 local 必为 origin=7），影响「9/7 断流范围」与修复验证口径 | §3 F-01 |
| 高 | R-02 退出登录/换账号后队列跨账号串内容（token 更换后 flush 发到新账号） | §5 R-02 |
| 高 | F-06 远端 delete/clear 到达时队列未清除 → 已彻底删除/已清空内容被补传回潮 | §3 F-06 |
| 中 | F-07 补传幂等只防双份，不防 Windows 端重复 Touch 移顶 + 服务器消息翻倍 | §3 F-07 |
| 中 | F-10 改动清单把「Reconnected」当 Android 现有代码（实为 Windows 结构），漏 SyncClient.kt | §3 F-10 |
| 中 | R-01 9/6→9/7 突然翻转未解释，削弱「根因只在分享路径」结论 | §3 R-01 |
| 中 | R-03 队列存绝对路径在备份/恢复后失效；建议相对路径或 DB 反查 | §5 R-03 |
| 低 | F-05 漏 AndroidManifest 前台服务约束与 startForeground 5s 窗口说明 | §3 F-05 |
| 低 | F-09 Android delete/pin/clear 无补发（与 Windows PendingSync 不对称），建议一并纳入 | §3 F-09 |
| 低 | F-11 Windows 500 条上限说明属实（佐证主代理判断） | §3 F-11 |
| — | 服务器 origin=3 断言未独立验证（网络不可达） | §2.4 |

---

## 7. 结论

**诊断成立度**：缺陷①（无持久化补传）与缺陷②（冷启动分享抢跑 WS 握手、10s 窗口不足）在代码层面**均属实**；但「9/7 断流证据链」中「09:44 已上传」一条**与 Windows 本地库冲突（source=local）**，且「仅分享路径失败 vs 全天上传中断」无法用现有本地证据区分——需服务器 SQL + 手机 logcat 复核后再定稿。

**设计可实施性**：**有条件通过**。队列+自动补传方向正确、改动面集中在 3+1 个文件、复用现有 upload 能力合理；但必须修正 3 处高/中级缺陷（远端 delete/clear 清队列、logout 清队列、补传幂等的移顶副作用 + 服务器消息翻倍）并补齐遗漏文件（SyncClient.kt / LocalStore.kt / AndroidManifest.xml），否则会引入「彻底删除回潮」「跨账号串内容」两个比原 bug 更严重的问题。

---

## 8. 复审历程存档（v1→v2→v3）

### 8.1 服务器复核推翻 F-01（主代理执行，审核人确认）

主代理直接调 /api/history 复核：seq 3782 origin=7（Windows）ts 09:44:42 `721746`；seq 3783 origin=3（手机）ts 09:44:48 `721746`，两条都在。审核人独立交叉验证：Windows id=4514 最终 `created_at`=**09:44:48** = 手机消息到达时刻（若手机消息未到，该行应停在本机 origin=7 的 09:44:42）；source=local 唯有「本机 local 先行入库 → 手机消息 `Add` 去重命中 → Touch 只改时间不改 source」可解释（Windows SyncService.cs:542/578 标 phone 才需 origin=7）。**结论：09:44 手机上传成功成立，F-01 质疑撤回，断流自 9/7 09:44 后开始。**

### 8.2 v2 复审结论（一轮修订稿）—— 有条件通过，5 项必修

主代理按一轮审核意见修订为 v2 后复审，确认 F-01 撤回、R-02/F-06/F-10/R-03/F-05/R-01 均已正确回应，但发现 v2 §4.6 幂等出队判据存在逻辑缺陷，列 5 项必修（高 1 / 中 2 / 低 2）：

1. **【高】§4.6「本地已有该 hash 且 source=local ⇒ 已上传」判据不成立**（详见 8.3，主代理自查后删除）。
2. 【中】flush 三触发点可并发双发；§4.1「读写串行」只保证单次 apply 原子，读改写跨线程不原子 → enqueue/remove/clear/flush 共用一把 Mutex + flush 单飞。
3. 【中】队列 schema 未扩 delete/pin/clear 标记条目；本机 `deleteEntry(fully)` 须「先 removeByHash 移除 clip 条目 → 再入队 delete 标记」同锁原子，防内容/删除乱序回潮。
4. 【低】「DB 行在、文件失」（非本地删）时 uploadMediaEntry 恒 false → 无限重试；须连续失败达上限后出队+log。
5. 【低】确认 9/7 两条失败确实走 ACTION_SEND：`onLocalClip` 文本上传同样无持久化（进程被杀即丢），15:36 产生机制不明，防修错路径。

### 8.3 关键论证基石（审核人与主代理互相印证）

Android `applyRemote` 的 clip_text/clip_image/clip_file 三分支均用 `store.addIfAbsent`（SyncService.kt:421/433/443），命中已有行 no-op，**不会在上传成功后新增第二条 local 行** ⇒ 分享/捕获流程「先入库(source=local)再入队」时，「DB 有该 hash 的 local 行」**在入队那一刻就恒真**（上传与否都会存在）。由此推出 §4.6 DB 存在性判据两条死路：
- 判中即出队 → 首次 flush 全量出队、永不发送（机制死）；
- 只在重连 flush 判 → 无法区分「已上传（回放成 local 行）」与「未上传（失败条目也是 local 行）」→ 失败条目被静默丢弃（原 bug 复现）。
⇒ DB 存在性判断在**任何时机都不成立**，正确语义只能是「上传成功才出队」，接受偶发重发窗口。

### 8.4 v3 复审结论 —— **通过** ✅（最终）

v3 已落实二轮 5 项：§4.6 弃用 DB 判断并保留完整论证、定稿「上传成功才出队 + Mutex 内 send→TryDequeue→SavePending 原子序」（对齐 Windows `FlushPendingAsync`，SyncService.cs:419-445）；§4.1 统一 kind schema（clip/delete/pin/clear）+ 共用 Mutex + flush 单飞（对齐 `_flushLock.Wait(0)`）；§4.5-4 本机删除先 removeByHash 再入 delete 标记；§4.5-6 文件缺失连续失败达上限出队+log；§1.2/§8 待确认项（15:36 路径）。§3 目标②已放宽为「允许偶发重发 Touch 副作用、零重复不作硬目标」。

**F-07 残留影响确认**：删除 DB 存在性判断后，常规重发路径被「成功才出队 + 单飞 Mutex」封死——同一条目仅在「send 已发但进程出队前被杀/服务器实际未收到」的歧义窗口才重发，每次歧义至多 1 条额外副本（非无界累积），后果收敛为单次 Windows Touch（§3 明示接受范围）。**无残留必修项。**

### 8.5 实施阶段非阻塞注意（v3 通过后建议并入实施评审）

1. **§6 场景 9 与去重短路矛盾**：`handleShareIntent` 对 `added.isEmpty()` 直接 return 不入队（MainActivity.kt:122-126）。15:36/15:51 存量内容已在 DB，手动重分享会被 `store.add` 去重拦截 → 场景 9 不会触发上传。改「先本地删除条目再重分享」，或去重分支补 enqueue-if-absent（hash 不在队列才入）。
2. **单 Mutex 自死锁陷阱**：flush 持锁期间若调同样加锁的 removeByHash/clearPending（§4.5-1/4 事件可能在 flush 中到达），kotlinx Mutex 不可重入 → 自死锁。建议队列读写锁与 flush 单飞锁分层（仿 Windows），或 flush 内部走无锁路径。
3. **远端 delete 顺带清 pin 标记**：§4.5-1 只清 clip+delete 标记；残留 pin 标记补发会重置服务器 pin（极端：被删内容受保护）。建议远端 delete 一并 drop 同 hash 的 pin 标记。
