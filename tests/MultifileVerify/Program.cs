using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using ClipboardTool;

internal static class Program
{
    private static int _passed;
    private static readonly JsonSerializerOptions RawJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private static void Check(bool cond, string name)
    {
        if (!cond) throw new Exception("FAIL: " + name);
        _passed++;
        Console.WriteLine("PASS " + name);
    }

    private static string HexLower(byte[] b) => Convert.ToHexString(SHA256.HashData(b)).ToLowerInvariant();

    private static string ExpectedGroup(IEnumerable<byte[]> contents)
    {
        var hs = contents.Select(HexLower).OrderBy(x => x, StringComparer.Ordinal).ToArray();
        return HexLower(Encoding.UTF8.GetBytes("files\0" + string.Join("\n", hs)));
    }

    private static async Task<T> InvokeTask<T>(object target, string name, params object?[] args)
    {
        var m = target.GetType().GetMethod(name, BindingFlags.Instance | BindingFlags.NonPublic | BindingFlags.Public)
            ?? throw new Exception("method not found: " + name);
        return await (Task<T>)m.Invoke(target, args)!;
    }

    private static async Task<object> InvokePrivateTaskResult(object target, string name, params object?[] args)
    {
        var m = target.GetType().GetMethod(name, BindingFlags.Instance | BindingFlags.NonPublic)
            ?? throw new Exception("method not found: " + name);
        var task = (Task)m.Invoke(target, args)!;
        await task;
        return task.GetType().GetProperty("Result")!.GetValue(task)!;
    }

    private static void SetField(object target, string name, object? value)
    {
        var f = target.GetType().GetField(name, BindingFlags.Instance | BindingFlags.NonPublic)
            ?? throw new Exception("field not found: " + name);
        f.SetValue(target, value);
    }

    private static async Task<int> Main()
    {
        var root = Path.Combine(Path.GetTempPath(), "clipboard-multifile-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var dataDir = Path.Combine(root, "data");
        var srcDir = Path.Combine(root, "src");
        Directory.CreateDirectory(srcDir);
        ClipboardStore? store = null;
        SyncService? svc = null;
        FakeServer? server = null;
        try
        {
            store = new ClipboardStore(dataDir);
            var settings = Settings.Load(dataDir);
            settings.SyncDeviceId = 1;
            var monitor = new ClipboardMonitor(store);
            svc = new SyncService(store, monitor, settings, dataDir);
            server = new FakeServer();
            var client = new SyncClient(new[] { server.BaseUrl }, "token", "verify-device");
            SetField(svc, "_client", client);

            // ---------- 存储/哈希/搜索/回贴映射 ----------
            var pA = Path.Combine(srcDir, "报告 一.txt");
            var pB = Path.Combine(srcDir, "b 数据.bin");
            var pC = Path.Combine(srcDir, "c.txt");
            var bA = Encoding.UTF8.GetBytes("内容A-" + new string('甲', 500));
            var bB = Enumerable.Range(0, 4097).Select(i => (byte)(i * 31 % 256)).ToArray();
            var bC = Encoding.UTF8.GetBytes("plain-c-" + new string('z', 70000));
            File.WriteAllBytes(pA, bA); File.WriteAllBytes(pB, bB); File.WriteAllBytes(pC, bC);
            var paths = new[] { pC, pA, pB }; // 顺序故意与哈希排序不同
            var expected = ExpectedGroup(new[] { bA, bB, bC });
            var local = new Entry
            {
                Type = "files",
                Content = JsonSerializer.Serialize(paths, RawJson),
                FileSize = bA.Length + bB.Length + bC.Length,
                CreatedAt = 100,
            };
            Check(store.Add(local), "Add files group");
            Check(local.Id > 0 && local.Hash == expected.ToUpperInvariant(), "group hash uppercase per spec");
            Check(local.FileSize == bA.Length + bB.Length + bC.Length, "group FileSize sum");
            var parsed = ClipboardStore.ParseFilePaths(local);
            Check(parsed.SequenceEqual(paths), "ParseFilePaths preserves order");
            Check(ClipboardStore.FormatFilesDisplay(parsed) == "c.txt 等 3 个文件", "FormatFilesDisplay");
            var queried = store.Query(type: "file");
            Check(queried.Any(x => x.Id == local.Id), "file filter includes files");
            Check(queried.Single(x => x.Id == local.Id).DisplayContent == "c.txt 等 3 个文件", "Query DisplayContent");
            Check(store.Query(search: "报告 一", type: "file").Any(x => x.Id == local.Id), "Chinese filename search hits group");
            Check(store.Query(search: "b 数据", type: "file").Any(x => x.Id == local.Id), "filename with space search hits group");

            // 顺序不同但集合相同 -> 去重移顶
            var reordered = new Entry { Type = "files", Content = JsonSerializer.Serialize(new[] { pA, pB, pC }, RawJson), CreatedAt = 101 };
            Check(store.AddDetailed(reordered) == ClipboardAddResult.Duplicate, "AddDetailed reports Duplicate for reordered same group");
            Check(store.Query(type: "file").Count(x => x.Type == "files") == 1, "only one files entry after dedup");
            // 不可读 -> 不生成坏条目
            var pBad = Path.Combine(srcDir, "locked.txt");
            File.WriteAllText(pBad, "lock me");
            string[] lockedGroup = { pBad, pC };
            ClipboardAddResult badResult;
            using (var lockStream = new FileStream(pBad, FileMode.Open, FileAccess.Read, FileShare.None))
            {
                badResult = store.AddDetailed(new Entry { Type = "files", Content = JsonSerializer.Serialize(lockedGroup, RawJson), CreatedAt = 102 });
            }
            Check(badResult == ClipboardAddResult.Failed, "AddDetailed reports Failed for unreadable member, not Duplicate");
            Check(store.Query().All(x => x.Content != JsonSerializer.Serialize(lockedGroup, RawJson)), "no bad group entry stored");

            // 单文件回归
            var single = new Entry { Type = "file", Content = pA, CreatedAt = 110 };
            Check(store.Add(single) && single.Hash == HexLower(bA).ToUpperInvariant(), "single file regression hash/add");
            Check(ClipboardStore.ParseFilePaths(single).SequenceEqual(new[] { pA }), "single file ParseFilePaths");
            Check(store.Query(type: "file").Any(x => x.Id == single.Id && x.DisplayContent == "报告 一.txt"), "single file filter/display");

            // ---------- 同步上传 E2E（真实 SyncClient/SyncService + 本机回环 HTTP） ----------
            server.ResetForUpload();
            Check(SyncService.GetEntryByteSize(local) == bA.Length + bB.Length + bC.Length, "GetEntryByteSize files sum");
            var ok = await InvokeTask<bool>(svc, "UploadAndSendAsync", local, null, true, null);
            Check(ok, "UploadAndSendAsync files returns true");
            var reqs = server.Requests.ToArray();
            Check(reqs.Length == 4 && reqs.Take(3).All(r => r.Method == "POST" && r.Path == "/api/media"), "3 media uploads + 1 message");
            for (int i = 0; i < 3; i++)
            {
                var expectedBytes = i == 0 ? bC : i == 1 ? bA : bB;
                Check(reqs[i].Body.AsSpan().SequenceEqual(expectedBytes), "media upload bytes match source #" + (i + 1));
            }
            var msgReq = reqs[3];
            Check(msgReq.Method == "POST" && msgReq.Path == "/api/message", "clip_files posted via /api/message");
            var msgText = Encoding.UTF8.GetString(msgReq.Body);
            Check(!msgText.Contains("\"GroupHash\"") && msgText.Contains("\"groupHash\"") && msgText.Contains("\"totalSize\"") && msgText.Contains("\"mediaId\""), "wire JSON uses camelCase fields");
            using (var doc = JsonDocument.Parse(msgText))
            {
                var rootEl = doc.RootElement;
                Check(rootEl.GetProperty("type").GetString() == "clip_files", "message type=clip_files");
                var payload = rootEl.GetProperty("payload");
                Check(payload.GetProperty("groupHash").GetString() == expected, "wire groupHash equals spec hash");
                Check(payload.GetProperty("totalSize").GetInt64() == bA.Length + bB.Length + bC.Length, "wire totalSize");
                var wireItems = payload.GetProperty("items").EnumerateArray().ToArray();
                Check(wireItems.Length == 3, "wire items count");
                var expItems = new[] { (bC, "c.txt"), (bA, "报告 一.txt"), (bB, "b 数据.bin") };
                for (int i = 0; i < 3; i++)
                {
                    Check(wireItems[i].GetProperty("mediaId").GetInt64() == i + 1, "wire item mediaId " + i);
                    Check(wireItems[i].GetProperty("name").GetString() == expItems[i].Item2, "wire item name " + i);
                    Check(wireItems[i].GetProperty("size").GetInt64() == expItems[i].Item1.Length, "wire item size " + i);
                    Check(wireItems[i].GetProperty("hash").GetString() == HexLower(expItems[i].Item1), "wire item lowercase hash " + i);
                }
            }
            var hashMethod = typeof(SyncService).GetMethod("ComputeSyncHash", BindingFlags.Instance | BindingFlags.NonPublic)!;
            Check((string?)hashMethod.Invoke(svc, new object[] { local }) == expected, "ComputeSyncHash returns entry.Hash lowercase");
            // 外部改写文件后仍应使用入库 Hash
            File.WriteAllBytes(pB, new byte[] { 1, 2, 3 });
            Check((string?)hashMethod.Invoke(svc, new object[] { local }) == expected, "ComputeSyncHash prefers stored hash after file rewrite");
            // ---------- 审核修复：续传核对本地变更、刷新组哈希、待传JSON不重复、FIFO原位替换 ----------
            var pD = Path.Combine(srcDir, "changed.bin");
            var oldD = Encoding.UTF8.GetBytes("old-D-content");
            var newD = Encoding.UTF8.GetBytes("new-D-content-longer");
            File.WriteAllBytes(pD, oldD);
            var oldGroup = ExpectedGroup(new[] { bA, oldD });
            var newGroup = ExpectedGroup(new[] { bA, newD });
            var changedEntry = new Entry { Type = "files", Content = JsonSerializer.Serialize(new[] { pA, pD }, RawJson), CreatedAt = 121 };
            Check(store.Add(changedEntry) && changedEntry.Hash == oldGroup.ToUpperInvariant(), "changed-file fixture captured old group hash");
            File.WriteAllBytes(pD, newD);
            var uploaded = new Dictionary<string, SyncFileItem>(StringComparer.OrdinalIgnoreCase)
            {
                [pA] = new SyncFileItem(900, "报告 一.txt", bA.Length, HexLower(bA)),
                [pD] = new SyncFileItem(901, "changed.bin", oldD.Length, HexLower(oldD)),
            };
            server.ResetForUpload();
            var uploadResult = await InvokePrivateTaskResult(svc, "UploadAndSendFilesAsync", changedEntry, true, uploaded);
            Check((bool)uploadResult.GetType().GetProperty("Ok")!.GetValue(uploadResult)!, "retry upload succeeds after local file changed");
            var retryReqs = server.Requests.ToArray();
            Check(retryReqs.Length == 2 && retryReqs[0].Path == "/api/media" && retryReqs[1].Path == "/api/message", "changed retry reuploads only changed file (1 media + 1 message)");
            using (var doc = JsonDocument.Parse(Encoding.UTF8.GetString(retryReqs[1].Body)))
            {
                var payload = doc.RootElement.GetProperty("payload");
                Check(payload.GetProperty("groupHash").GetString() == newGroup, "changed retry wire groupHash computed from actual uploaded bytes");
                var retryItems = payload.GetProperty("items").EnumerateArray().ToArray();
                Check(retryItems.Length == 2 && retryItems[0].GetProperty("mediaId").GetInt64() == 900 && retryItems[1].GetProperty("mediaId").GetInt64() == 1, "unchanged item reuses mediaId, changed item gets new media");
                Check(retryItems[1].GetProperty("hash").GetString() == HexLower(newD) && retryItems[1].GetProperty("size").GetInt64() == newD.Length, "changed item metadata reflects new bytes");
            }
            Check(store.Query().Single(x => x.Id == changedEntry.Id).Hash == newGroup.ToUpperInvariant(), "stored group hash refreshed after upload for future delete/pin");
            var miniJson = (string)typeof(SyncService).GetMethod("ClipFilesJson", BindingFlags.NonPublic | BindingFlags.Static)!.Invoke(null, new object?[] { changedEntry, uploaded })!;
            using (var doc = JsonDocument.Parse(miniJson))
                Check(doc.RootElement.GetProperty("type").GetString() == "clip_files" && doc.RootElement.TryGetProperty("retryItems", out _) && !doc.RootElement.TryGetProperty("payload", out _), "pending clip_files JSON keeps only retryItems (no duplicate payload)");
            store.Delete(changedEntry.Id);
            Check(store.Query().All(x => x.Id != changedEntry.Id) && File.Exists(pD), "changed-file test cleanup keeps external source");
            var queueType = typeof(SyncService).GetNestedType("PendingQueue", BindingFlags.NonPublic)!;
            var fifo = Activator.CreateInstance(queueType)!;
            var enqueue = queueType.GetMethod("Enqueue")!;
            foreach (var item in new[] { "first", "second" }) enqueue.Invoke(fifo, new object[] { item });
            Check((bool)queueType.GetMethod("TryReplaceHead")!.Invoke(fifo, new object[] { "first", "first-updated" })!, "PendingQueue replaces head in place");
            Check((string[])queueType.GetMethod("Snapshot")!.Invoke(fifo, null)! is var fifoSnap && fifoSnap.SequenceEqual(new[] { "first-updated", "second" }), "PendingQueue keeps original FIFO order after head update");
            var peekArgs = new object?[] { null };
            var peekOk = (bool)queueType.GetMethod("TryPeek")!.Invoke(fifo, peekArgs)!;
            Check(peekOk && (string?)peekArgs[0] == "first-updated", "PendingQueue head is updated item at original position");
            // ---------- >25 MiB 阈值：自动跳过，手动强制整组上传 ----------
            var pBig = Path.Combine(srcDir, "超大文件.bin");
            long bigLen = SyncService.AutoSyncMaxBytes + 1;
            using (var fsBig = new FileStream(pBig, FileMode.Create, FileAccess.Write, FileShare.None)) fsBig.SetLength(bigLen);
            long bigTotal = bigLen + bA.Length;
            var big = new Entry { Type = "files", Content = JsonSerializer.Serialize(new[] { pA, pBig }, RawJson), FileSize = bigTotal, CreatedAt = 120 };
            Check(store.Add(big), "Add oversize files group");
            server.ResetForUpload();
            Check(await InvokeTask<bool>(svc, "UploadAndSendAsync", big, null, false, null), "auto oversize returns without upload");
            Check(server.Requests.Count == 0, "auto oversize performs zero server requests");
            Check(store.Query().Single(x => x.Id == big.Id).SyncState == SyncService.SyncStateOversize, "auto oversize state marked");
            SetField(svc, "_running", true);
            var forced = await svc.ForceSyncEntryAsync(big);
            SetField(svc, "_running", false);
            Check(forced.Ok, "manual ForceSyncEntryAsync bypasses >25MiB: " + forced.Message);
            var forceReqs = server.Requests.ToArray();
            Check(forceReqs.Length == 3 && forceReqs.Count(r => r.Method == "POST" && r.Path == "/api/media") == 2 && forceReqs.Count(r => r.Method == "POST" && r.Path == "/api/message") == 1, "manual oversize uploads both files and sends clip_files");
            Check(forceReqs.Any(r => r.Path == "/api/media" && r.Body.LongLength == bigLen), "manual oversize uploaded full big file bytes");
            Check(forceReqs.Any(r => r.Path == "/api/message" && Encoding.UTF8.GetString(r.Body).Contains("\"totalSize\":" + bigTotal)), "manual oversize message totalSize");
            Check(store.Query().Single(x => x.Id == big.Id).SyncState == SyncService.SyncStateManualSynced, "manual oversize state manual_synced");
            store.Delete(big.Id);
            Check(store.Query().All(x => x.Id != big.Id), "oversize group cleanup");
            // 本机删除：源文件在数据目录外绝不能被删
            store.Delete(local.Id);
            Check(new[] { pA, pB, pC }.All(File.Exists), "Delete group leaves external source files intact");
            Check(store.Query().All(x => x.Id != local.Id), "Delete group removes entry");

            // ---------- 远端 clip_files E2E：下载、中文搜索、去重清理 ----------
            server.ResetForDownload(new Dictionary<long, byte[]>());
            var rA = Encoding.UTF8.GetBytes("远端甲-" + new string('α', 300));
            var rB = Encoding.UTF8.GetBytes("远端乙-" + new string('β', 600));
            var rC = new byte[4096]; new Random(42).NextBytes(rC);
            server.Media[101] = rA; server.Media[102] = rB; server.Media[103] = rC;
            var remoteGroup = ExpectedGroup(new[] { rA, rB, rC });
            var items = new List<SyncFileItem>
            {
                new(101, "远端甲 报告.txt", rA.Length, HexLower(rA)),
                new(102, "同拍.jpeg", rB.Length, HexLower(rB)),
                new(103, "c.bin", rC.Length, HexLower(rC)),
            };
            long total = rA.Length + rB.Length + rC.Length;
            var remoteMsg = new SyncMessage("clip_files", 999, 7, 1700000000000, null, null, null, total, null, null, remoteGroup, items);
            Check(await InvokeTask<bool>(svc, "ApplyRemote", remoteMsg, true), "ApplyRemote clip_files true");
            var filesDir = Path.Combine(dataDir, "files");
            var afterDownload = store.Query(type: "file").Where(x => x.Type == "files").ToArray();
            var remoteEntry = afterDownload.Single();
            Check(remoteEntry.Source == "phone", "remote group source=phone");
            Check(remoteEntry.Hash == remoteGroup.ToUpperInvariant(), "remote group stored hash matches payload");
            Check(remoteEntry.DisplayContent == "远端甲 报告.txt 等 3 个文件", "remote group display");
            var remotePaths = ClipboardStore.ParseFilePaths(remoteEntry);
            Check(remotePaths.Length == 3 && remotePaths.All(p => p.StartsWith(filesDir, StringComparison.OrdinalIgnoreCase) && File.Exists(p)), "remote group paths under data/files");
            Check(File.ReadAllBytes(remotePaths[0]).AsSpan().SequenceEqual(rA) && File.ReadAllBytes(remotePaths[1]).AsSpan().SequenceEqual(rB) && File.ReadAllBytes(remotePaths[2]).AsSpan().SequenceEqual(rC), "remote downloaded bytes intact");
            Check(store.Query(search: "远端甲", type: "file").Any(x => x.Id == remoteEntry.Id), "remote Chinese filename keyword search");
            Check(store.Query(search: "同拍", type: "file").Any(x => x.Id == remoteEntry.Id), "remote second filename keyword search");
            Check(server.Requests.Count(r => r.Method == "GET") == 3, "downloads 3 media sequentially");
            var countBeforeDedup = Directory.GetFiles(filesDir).Length;
            Check(await InvokeTask<bool>(svc, "ApplyRemote", remoteMsg, true), "ApplyRemote duplicate true");
            Check(Directory.GetFiles(filesDir).Length == countBeforeDedup, "duplicate apply cleans newly downloaded copies");
            Check(store.Query(type: "file").Count(x => x.Type == "files") == 1, "duplicate apply does not add entry");

            // CleanupOrphanFiles must keep group copies
            var orphan = Path.Combine(filesDir, "orphan.tmp");
            File.WriteAllText(orphan, "orphan");
            store.CleanupOrphanFiles();
            Check(!File.Exists(orphan), "CleanupOrphanFiles removes unreferenced file");
            Check(remotePaths.All(File.Exists), "CleanupOrphanFiles preserves referenced group files");

            // 部分下载失败：清理已落盘项，不影响既有组
            var stray = Encoding.UTF8.GetBytes("should be rolled back");
            server.Media[201] = stray;
            long h201 = stray.Length;
            var failItems = new List<SyncFileItem>
            {
                new(201, "部分成功.tmp", h201, HexLower(stray)),
                new(202, "不存在.tmp", 10, new string('0', 64)),
            };
            var failMsg = new SyncMessage("clip_files", 999, 8, 1700000001000, null, null, null, h201 + 10, null, null, new string('f', 64), failItems);
            Check(!await InvokeTask<bool>(svc, "ApplyRemote", failMsg, true), "partial download failure returns false");
            Check(!File.Exists(Path.Combine(filesDir, "部分成功.tmp")), "partial downloaded copy cleaned up on failure");
            Check(Directory.GetFiles(filesDir).Length == countBeforeDedup, "failed partial apply leaves no stray file");

            // 置顶保护 Clear；按 hash 彻底删除（大小写不敏感）清理副本
            store.SetPinned(remoteEntry.Id, true);
            store.Clear();
            Check(File.Exists(remotePaths[0]) && store.Query().Any(x => x.Id == remoteEntry.Id), "Clear keeps pinned group and its copies");
            // 解锁置顶后按小写 hash 删除
            store.SetPinned(remoteEntry.Id, false);
            store.DeleteByHash(remoteGroup.ToLowerInvariant());
            Check(!store.Query().Any(x => x.Id == remoteEntry.Id), "DeleteByHash case-insensitive removes group");
            Check(remotePaths.All(p => !File.Exists(p)), "DeleteByHash cleans data/files copies");
            // ---------- 审核修复：远端校验/失败清理/文件名清洗/路径归一化 ----------
            var baseCount = Directory.GetFiles(filesDir).Length;
            SyncMessage MakeMsg(long seq, string groupHash, long total, params SyncFileItem[] its) =>
                new SyncMessage("clip_files", 999, seq, 1700000002000, null, null, null, total, null, null, groupHash, its.ToList());
            async Task ExpectRejected(string name, SyncMessage msg, string? rejectedTarget)
            {
                Check(!await InvokeTask<bool>(svc!, "ApplyRemote", msg, true), name + " returns false");
                Check(Directory.GetFiles(filesDir).Length == baseCount, name + " leaves no file behind");
                Check(Directory.GetFiles(filesDir, "*.part-*").Length == 0, name + " leaves no temporary .part file");
                if (rejectedTarget is not null)
                    Check(!File.Exists(Path.Combine(filesDir, rejectedTarget)), name + " removed rejected target");
            }
            var vBytes = Encoding.UTF8.GetBytes("validate-content");
            server.Media[301] = vBytes;
            var vHash = HexLower(vBytes);
            var goodGroup = ExpectedGroup(new[] { vBytes });
            var validItem = new SyncFileItem(301, "validate.bin", vBytes.Length, vHash);
            await ExpectRejected("reject item hash mismatch", MakeMsg(21, goodGroup, vBytes.Length, new SyncFileItem(301, "bad-hash.bin", vBytes.Length, new string('0', 64))), "bad-hash.bin");
            await ExpectRejected("reject group hash mismatch", MakeMsg(22, new string('1', 64), vBytes.Length, new SyncFileItem(301, "bad-group.bin", vBytes.Length, vHash)), "bad-group.bin");
            await ExpectRejected("reject non-positive mediaId", MakeMsg(23, goodGroup, vBytes.Length, new SyncFileItem(0, "zero-media.bin", vBytes.Length, vHash)), "zero-media.bin");
            await ExpectRejected("reject item size mismatch", MakeMsg(24, goodGroup, vBytes.Length + 1, new SyncFileItem(301, "bad-size.bin", vBytes.Length + 1, vHash)), "bad-size.bin");
            await ExpectRejected("reject totalSize mismatch", MakeMsg(25, goodGroup, vBytes.Length + 1, new SyncFileItem(301, "bad-total.bin", vBytes.Length, vHash)), "bad-total.bin");
            await ExpectRejected("reject missing item hash", MakeMsg(26, goodGroup, vBytes.Length, new SyncFileItem(301, "missing-hash.bin", vBytes.Length, "")), "missing-hash.bin");
            var nBytes = Encoding.UTF8.GetBytes("remote-name-content");
            server.Media[401] = nBytes;
            var nHash = HexLower(nBytes);
            string[] rawNames = { "../../evil.txt", "CON.txt", "nul", "COM1.bin", "ok name. " };
            var nameItems = rawNames.Select(nm => new SyncFileItem(401, nm, nBytes.Length, nHash)).ToList();
            var nameGroup = ExpectedGroup(Enumerable.Repeat(nBytes, rawNames.Length));
            var nameMsg = MakeMsg(31, nameGroup, nBytes.Length * rawNames.Length, nameItems.ToArray());
            Check(await InvokeTask<bool>(svc, "ApplyRemote", nameMsg, true), "sanitized-name group applies");
            var nameEntry = store.Query(type: "file").Single(x => x.Hash == nameGroup.ToUpperInvariant());
            var cleanPaths = ClipboardStore.ParseFilePaths(nameEntry);
            var leaves = cleanPaths.Select(Path.GetFileName).ToArray();
            Check(cleanPaths.All(p => string.Equals(Path.GetDirectoryName(p), filesDir, StringComparison.OrdinalIgnoreCase)), "sanitized remote paths stay inside data/files");
            Check(leaves.SequenceEqual(new[] { "evil.txt", "_CON.txt", "_nul", "_COM1.bin", "ok name" }), "sanitized remote names strip dirs, prefix reserved devices, trim trailing dot/space: " + string.Join("|", leaves));
            Check(cleanPaths.All(p => File.ReadAllBytes(p).AsSpan().SequenceEqual(nBytes)), "sanitized file contents intact");
            store.DeleteByHash(nameGroup);
            Check(cleanPaths.All(p => !File.Exists(p)), "sanitized-name group cleanup removes copies");
            // CleanupOrphanFiles 按 Path.GetFullPath 归一化后比对（含 .. 的等价路径不应误删）
            var normDir = Path.Combine(filesDir, "sub");
            Directory.CreateDirectory(normDir);
            var normActual = Path.Combine(filesDir, "norm-target.txt");
            File.WriteAllText(normActual, "norm-content");
            var normRef = Path.Combine(filesDir, "sub", "..", "norm-target.txt");
            var normEntry = new Entry { Type = "files", Content = JsonSerializer.Serialize(new[] { normRef }, RawJson), CreatedAt = 131 };
            Check(store.Add(normEntry), "path-normalization fixture added");
            store.CleanupOrphanFiles();
            Check(File.Exists(normActual), "CleanupOrphanFiles normalizes '..' path and preserves referenced file");
            store.Delete(normEntry.Id);
            Check(!File.Exists(normActual), "Delete removes normalized target under data dir");
            Check(new[] { pA, pB, pC, pBad }.All(File.Exists), "sync/delete operations never touch external source files");

            Console.WriteLine($"ALL_PASS passed={_passed}");
            return 0;
        }
        catch (Exception ex)
        {
            Console.WriteLine("VERIFY_FAILED " + ex);
            return 1;
        }
        finally
        {
            try { svc?.Dispose(); } catch { }
            try { store?.Dispose(); } catch { }
            server?.Dispose();
            try { Directory.Delete(root, true); } catch { }
        }
    }

    private sealed class CapturedRequest
    {
        public string Method = "";
        public string Path = "";
        public Dictionary<string, string> Headers = new(StringComparer.OrdinalIgnoreCase);
        public byte[] Body = Array.Empty<byte>();
    }

    private sealed class FakeServer : IDisposable
    {
        private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
        private readonly CancellationTokenSource _cts = new();
        public readonly ConcurrentQueue<CapturedRequest> Requests = new();
        public readonly ConcurrentDictionary<long, byte[]> Media = new();
        private int _nextId;
        public string BaseUrl { get; }
        public int NextMediaId { get => _nextId; set => Volatile.Write(ref _nextId, value); }

        public FakeServer()
        {
            _listener.Start();
            BaseUrl = "http://127.0.0.1:" + ((IPEndPoint)_listener.LocalEndpoint).Port;
            _ = AcceptLoop();
        }

        public void ResetForUpload()
        {
            while (Requests.TryDequeue(out _)) { }
            Media.Clear();
            NextMediaId = 0;
        }

        public void ResetForDownload(Dictionary<long, byte[]> initial)
        {
            ResetForUpload();
            foreach (var kv in initial) Media[kv.Key] = kv.Value;
        }

        private async Task AcceptLoop()
        {
            while (!_cts.IsCancellationRequested)
            {
                TcpClient client;
                try { client = await _listener.AcceptTcpClientAsync(_cts.Token); }
                catch { break; }
                _ = HandleAsync(client);
            }
        }

        private async Task HandleAsync(TcpClient client)
        {
            try
            {
                using (client)
                {
                    var stream = client.GetStream();
                    var req = await ReadRequestAsync(stream);
                    if (req is null) return;
                    Requests.Enqueue(req);
                    if (req.Method == "POST" && req.Path == "/api/media")
                    {
                        var id = Interlocked.Increment(ref _nextId);
                        Media[id] = req.Body;
                        await WriteResponseAsync(stream, 201, "Created", Encoding.UTF8.GetBytes("{\"mediaId\":" + id + "}"), "application/json");
                    }
                    else if (req.Method == "POST" && req.Path == "/api/message")
                    {
                        await WriteResponseAsync(stream, 200, "OK", Encoding.UTF8.GetBytes("{\"id\":1}"), "application/json");
                    }
                    else if (req.Method == "GET" && req.Path.StartsWith("/api/media/", StringComparison.Ordinal)
                             && long.TryParse(req.Path["/api/media/".Length..], out var mid) && Media.TryGetValue(mid, out var data))
                    {
                        await WriteResponseAsync(stream, 200, "OK", data, "application/octet-stream");
                    }
                    else
                    {
                        await WriteResponseAsync(stream, 404, "Not Found", Array.Empty<byte>(), "application/json");
                    }
                }
            }
            catch
            {
                // 测试服务器：连接异常仅结束该连接
            }
        }

        private static async Task<CapturedRequest?> ReadRequestAsync(NetworkStream stream)
        {
            using var header = new MemoryStream();
            var one = new byte[1];
            while (true)
            {
                var n = await stream.ReadAsync(one);
                if (n <= 0) return null;
                header.WriteByte(one[0]);
                var len = (int)header.Length;
                if (len >= 4)
                {
                    var buf = header.GetBuffer();
                    if (buf[len - 4] == 13 && buf[len - 3] == 10 && buf[len - 2] == 13 && buf[len - 1] == 10) break;
                }
            }
            var lines = Encoding.ASCII.GetString(header.ToArray()).Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
            if (lines.Length == 0) return null;
            var first = lines[0].Split(' ');
            if (first.Length < 2) return null;
            var req = new CapturedRequest { Method = first[0], Path = first[1] };
            foreach (var line in lines.Skip(1))
            {
                var idx = line.IndexOf(':');
                if (idx > 0) req.Headers[line[..idx].Trim()] = line[(idx + 1)..].Trim();
            }
            if (req.Headers.TryGetValue("Expect", out var expect) && expect.Contains("100-continue", StringComparison.OrdinalIgnoreCase))
                await stream.WriteAsync(Encoding.ASCII.GetBytes("HTTP/1.1 100 Continue\r\n\r\n"));
            var bodyLen = req.Headers.TryGetValue("Content-Length", out var cl) && int.TryParse(cl, out var n2) ? n2 : 0;
            var body = new byte[bodyLen];
            var read = 0;
            while (read < bodyLen)
            {
                var n = await stream.ReadAsync(body.AsMemory(read, bodyLen - read));
                if (n <= 0) break;
                read += n;
            }
            req.Body = read == bodyLen ? body : body[..read];
            return req;
        }

        private static async Task WriteResponseAsync(NetworkStream stream, int status, string reason, byte[] body, string contentType)
        {
            var head = $"HTTP/1.1 {status} {reason}\r\nContent-Length: {body.Length}\r\nContent-Type: {contentType}\r\nConnection: close\r\n\r\n";
            await stream.WriteAsync(Encoding.ASCII.GetBytes(head));
            if (body.Length > 0) await stream.WriteAsync(body);
            await stream.FlushAsync();
        }

        public void Dispose()
        {
            _cts.Cancel();
            _listener.Stop();
            _cts.Dispose();
        }
    }
}
