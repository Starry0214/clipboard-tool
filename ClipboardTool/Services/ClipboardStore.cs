using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;

namespace ClipboardTool;

/// <summary>入库结果：Added=新增；Duplicate=同内容已存在（已移顶/来源升级）；Failed=哈希计算失败（文件不可读等）。</summary>
public enum ClipboardAddResult { Added, Duplicate, Failed }

/// <summary>SQLite 持久化：写入、查询、裁剪、置顶保护。内部以 _dbLock 串行化访问，可安全跨线程调用。</summary>
public sealed class ClipboardStore : IDisposable
{
    private readonly SqliteConnection _conn;
    private readonly object _dbLock = new();
    private readonly string _imagesDir;
    private readonly string _dataDir;

    public ClipboardStore(string dataDir)
    {
        _dataDir = Path.GetFullPath(dataDir);
        Directory.CreateDirectory(dataDir);
        _imagesDir = Path.Combine(dataDir, "images");
        Directory.CreateDirectory(_imagesDir);
        _conn = new SqliteConnection($"Data Source={Path.Combine(dataDir, "clipboard.db")}");
        _conn.Open();
        using (var pragma = _conn.CreateCommand())
        {
            pragma.CommandText = "PRAGMA journal_mode=WAL; PRAGMA busy_timeout=5000;";
            pragma.ExecuteNonQuery();
        }
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = """
            CREATE TABLE IF NOT EXISTS entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                type TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                hash TEXT NOT NULL DEFAULT '',
                thumb BLOB NULL,
                image BLOB NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                source TEXT NOT NULL DEFAULT 'local',
                file_size INTEGER NOT NULL DEFAULT 0,
                sync_state TEXT NOT NULL DEFAULT ''
            );
            CREATE INDEX IF NOT EXISTS idx_entries_order ON entries (pinned DESC, created_at DESC);
            CREATE INDEX IF NOT EXISTS idx_entries_hash ON entries (hash);
            """;
        cmd.ExecuteNonQuery();
        EnsureColumn("hash", "TEXT NOT NULL DEFAULT ''");
        EnsureColumn("source", "TEXT NOT NULL DEFAULT 'local'");
        EnsureColumn("file_size", "INTEGER NOT NULL DEFAULT 0");
        EnsureColumn("sync_state", "TEXT NOT NULL DEFAULT ''");
    }

    private void EnsureColumn(string name, string definition)
    {
        var exists = false;
        using (var probe = _conn.CreateCommand())
        {
            probe.CommandText = "PRAGMA table_info(entries)";
            using var r = probe.ExecuteReader();
            while (r.Read())
                if (r.GetString(1) == name)
                    exists = true;
        }
        if (!exists)
        {
            using var alter = _conn.CreateCommand();
            alter.CommandText = $"ALTER TABLE entries ADD COLUMN {name} {definition}";
            alter.ExecuteNonQuery();
        }
    }

    public int MaxEntries { get; set; } = 500;

    /// <summary>解析条目的文件路径列表：files=反序列化 JSON 数组（异常/空兜底空数组）；file=单元素 [Content]（非空时）；其余类型空数组。</summary>
    public static string[] ParseFilePaths(Entry e) => ParseFilePaths(e.Type, e.Content);

    public static string[] ParseFilePaths(string type, string content)
    {
        if (type == "files")
        {
            if (string.IsNullOrWhiteSpace(content))
                return Array.Empty<string>();
            try
            {
                var paths = JsonSerializer.Deserialize<string[]>(content);
                return paths is null ? Array.Empty<string>() : paths.Where(p => !string.IsNullOrEmpty(p)).ToArray();
            }
            catch (JsonException)
            {
                return Array.Empty<string>();
            }
        }
        if (type == "file")
            return string.IsNullOrEmpty(content) ? Array.Empty<string>() : new[] { content };
        return Array.Empty<string>();
    }

    /// <summary>多文件组的列表显示文案：首个文件名 + 等 N 个文件（单个只显示文件名，空组占位）。</summary>
    public static string FormatFilesDisplay(string[] paths)
    {
        if (paths is not { Length: > 0 })
            return "[空文件组]";
        var first = Path.GetFileName(paths[0]);
        return paths.Length == 1 ? first : $"{first} 等 {paths.Length} 个文件";
    }

    /// <summary>原图保存为 PNG 文件（图片不再以 BLOB 入库），返回文件路径。
    /// 文件名用时间戳（可读，列表显示名称时避免 UUID 哈希值）；同一秒多张图追加 (1)/(2) 后缀。</summary>
    public string SaveImageFile(byte[] png)
    {
        var stem = $"剪贴板_{DateTimeOffset.Now.ToUnixTimeSeconds()}";
        var path = Path.Combine(_imagesDir, $"{stem}.png");
        for (var i = 1; File.Exists(path); i++)
            path = Path.Combine(_imagesDir, $"{stem} ({i}).png");
        File.WriteAllBytes(path, png);
        return path;
    }

    /// <summary>按原始文件名保存图片到 images 目录（资源管理器复制图片/同步接收时保留原名），重名追加 (1)/(2) 后缀。</summary>
    public string SaveImageFileAs(string name, byte[] png)
    {
        var safe = Path.GetFileName(name);
        var path = Path.Combine(_imagesDir, safe);
        if (!File.Exists(path))
        {
            File.WriteAllBytes(path, png);
            return path;
        }
        var stem = Path.GetFileNameWithoutExtension(safe);
        var ext = Path.GetExtension(safe);
        for (var i = 1; ; i++)
        {
            path = Path.Combine(_imagesDir, $"{stem} ({i}){ext}");
            if (!File.Exists(path))
            {
                File.WriteAllBytes(path, png);
                return path;
            }
        }
    }

    /// <summary>本机捕获入库。按内容哈希去重（文本/文件按内容、图片按像素字节），重复则刷新时间并移顶。返回是否新增（去重时返回 false）。</summary>
    public bool Add(Entry e) => AddCore(e, upgradeSourceOnDedup: false) == ClipboardAddResult.Added;

    /// <summary>同步远端条目入库。与 Add 相同，但命中已有同内容条目（去重）时把来源升级为 phone——
    /// 2026-09-20 修复：本机先复制、手机端再回传同内容时，旧逻辑只 Touch 并丢弃远端来源，
    /// 列表上完全看不出这条是手机同步过来的（实测手机端 47 条内容里 12 条命中此路径、全部没有「手机」标记）。
    /// 单向 local→phone，不会把已标 phone 的条目降回 local。</summary>
    public bool AddRemote(Entry e) => AddCore(e, upgradeSourceOnDedup: true) == ClipboardAddResult.Added;

    /// <summary>本机入库并区分“重复去重”与“失败”，避免调用方在失败后重复计算整组哈希或把失败误判为去重。</summary>
    public ClipboardAddResult AddDetailed(Entry e) => AddCore(e, upgradeSourceOnDedup: false);

    /// <summary>远端入库并区分新增、重复（已升级来源）与失败，供同步接收判断是否推进 lastSeq。</summary>
    public ClipboardAddResult AddRemoteDetailed(Entry e) => AddCore(e, upgradeSourceOnDedup: true);

    private ClipboardAddResult AddCore(Entry e, bool upgradeSourceOnDedup)
    {
        var hash = ComputeHash(e);
        if (hash is null)
            return ClipboardAddResult.Failed; // 文件不可读：不建坏条目（不降级路径哈希）
        var fileSize = e.FileSize;
        if (fileSize <= 0 && e.Type is "file" or "image" or "files")
        {
            if (e.Type == "image" && e.Image is not null)
                fileSize = e.Image.Length;
            else if (e.Type == "files")
            {
                // 多文件组：累加所有存在文件的长度（单个 IOException 忽略）
                foreach (var path in ParseFilePaths(e))
                {
                    try { if (File.Exists(path)) fileSize += new FileInfo(path).Length; }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
            }
            else if (!string.IsNullOrEmpty(e.Content) && File.Exists(e.Content))
                try { fileSize = new FileInfo(e.Content).Length; } catch (IOException) { }
        }
        e.FileSize = fileSize;
        e.Hash = hash;
        lock (_dbLock)
        {
            if (ExistsByHash(hash))
            {
                Touch(hash);
                if (upgradeSourceOnDedup && e.Source == "phone")
                    SetSourceByHashCore(hash, "phone");
                return ClipboardAddResult.Duplicate;
            }

            using var cmd = _conn.CreateCommand();
            // 图片原图以文件存储（Content=文件路径），image 列不再写入
            cmd.CommandText = """
                INSERT INTO entries (type, content, hash, thumb, pinned, created_at, source, file_size, sync_state)
                VALUES ($type, $content, $hash, $thumb, $pinned, $created, $source, $fileSize, $syncState);
                SELECT last_insert_rowid();
                """;
            cmd.Parameters.AddWithValue("$type", e.Type);
            cmd.Parameters.AddWithValue("$content", e.Content);
            cmd.Parameters.AddWithValue("$hash", hash);
            cmd.Parameters.AddWithValue("$thumb", (object?)e.Thumb ?? DBNull.Value);
            cmd.Parameters.AddWithValue("$pinned", e.Pinned ? 1 : 0);
            cmd.Parameters.AddWithValue("$created", e.CreatedAt);
            cmd.Parameters.AddWithValue("$source", string.IsNullOrEmpty(e.Source) ? "local" : e.Source);
            cmd.Parameters.AddWithValue("$fileSize", fileSize);
            cmd.Parameters.AddWithValue("$syncState", e.SyncState ?? "");
            e.Id = Convert.ToInt64(cmd.ExecuteScalar());

            TrimCore();
            return ClipboardAddResult.Added;
        }
    }

    /// <summary>内容哈希（跨端去重/删除/置顶的身份依据）。文本=SHA256(type\0content)；
    /// 图片/文件=SHA256(文件字节)。文件不可读时返回 null，调用方跳过入库——
    /// 绝不降级为路径哈希（路径哈希会让去重/删除/同步全部失配，本会话曾因此踩坑）。</summary>
    private static string? ComputeHash(Entry e)
    {
        if (e.Type is "file" or "image")
        {
            // 图片优先用内存字节（捕获/同步时已持有），否则读文件字节（图片原图已是文件存储）
            if (e.Type == "image" && e.Image is not null)
                return Convert.ToHexString(SHA256.HashData(e.Image));
            if (string.IsNullOrEmpty(e.Content))
                return null;
            try
            {
                // FileShare.ReadWrite：WPS 等以 ReadWrite 访问 + FileShare.Read 独占写打开文件时，
                // File.ReadAllBytes 的 FileShare.Read 共享声明会冲突导致读失败（2026-08-20 实测）
                using var fs = new FileStream(e.Content, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
                return Convert.ToHexString(SHA256.HashData(fs));
            }
            catch (Exception)
            {
                return null; // 文件不可读（被占用/已删除）：跳过，不建坏条目
            }
        }
        if (e.Type == "files")
        {
            // 多文件组哈希：逐文件 SHA256(字节) 取小写 hex → 按字典序升序（不去重）→
            // 以 \n 拼接后取 SHA256("files\0" + joined)，大写 hex 入库（跨端发送时小写化）
            var paths = ParseFilePaths(e);
            if (paths.Length == 0)
                return null;
            var itemHashes = new string[paths.Length];
            for (var i = 0; i < paths.Length; i++)
            {
                try
                {
                    // FileShare.ReadWrite：与单文件一致，兼容 WPS 等以 ReadWrite + FileShare.Read 打开的文件
                    using var fs = new FileStream(paths[i], FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
                    itemHashes[i] = Convert.ToHexString(SHA256.HashData(fs)).ToLowerInvariant();
                }
                catch (Exception)
                {
                    return null; // 任意文件不可读：整组不入库，不降级路径哈希
                }
            }
            Array.Sort(itemHashes, StringComparer.Ordinal);
            var joined = string.Join("\n", itemHashes);
            return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes("files\0" + joined)));
        }
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(e.Type + "\u0000" + e.Content)));
    }

    private bool ExistsByHash(string hash)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "SELECT COUNT(*) FROM entries WHERE hash = $hash";
        cmd.Parameters.AddWithValue("$hash", hash);
        return Convert.ToInt64(cmd.ExecuteScalar()) > 0;
    }

    private void Touch(string hash)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "UPDATE entries SET created_at = $created WHERE hash = $hash";
        cmd.Parameters.AddWithValue("$hash", hash);
        cmd.Parameters.AddWithValue("$created", DateTimeOffset.UtcNow.ToUnixTimeSeconds());
        cmd.ExecuteNonQuery();
    }

    /// <summary>按内容哈希更新来源标记（同步去重时的 local→phone 单向升级用；同值不写）。</summary>
    public void SetSourceByHash(string hash, string source)
    {
        lock (_dbLock)
            SetSourceByHashCore(hash, source);
    }

    private void SetSourceByHashCore(string hash, string source)
    {
        using var cmd = _conn.CreateCommand();
        cmd.CommandText = "UPDATE entries SET source = $source WHERE hash = $hash AND source <> $source";
        cmd.Parameters.AddWithValue("$hash", hash);
        cmd.Parameters.AddWithValue("$source", source);
        cmd.ExecuteNonQuery();
    }

    /// <summary>更新条目同步状态（"" | local_only_oversize | syncing | manual_synced）。</summary>
    public void UpdateSyncState(long id, string state)
    {
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "UPDATE entries SET sync_state = $state WHERE id = $id";
            cmd.Parameters.AddWithValue("$state", state ?? "");
            cmd.Parameters.AddWithValue("$id", id);
            cmd.ExecuteNonQuery();
        }
    }

    /// <summary>更新入库内容哈希（多文件组上传成功后，按实际已上传字节刷新组哈希，保证后续删除/置顶与远端一致）。</summary>
    public void UpdateHash(long id, string hash)
    {
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "UPDATE entries SET hash = $hash WHERE id = $id";
            cmd.Parameters.AddWithValue("$hash", hash);
            cmd.Parameters.AddWithValue("$id", id);
            cmd.ExecuteNonQuery();
        }
    }

    /// <summary>裁剪超出上限的最旧非置顶条目，并清理被删条目的图片/同步文件。降低上限后由调用方显式触发。</summary>
    public void Trim()
    {
        lock (_dbLock)
            TrimCore();
    }

    private void TrimCore()
    {
        var files = new List<string>();
        using (var sel = _conn.CreateCommand())
        {
            sel.CommandText = """
                SELECT type, content FROM entries
                WHERE pinned = 0 AND type IN ('image', 'file', 'files') AND id NOT IN (
                    SELECT id FROM entries ORDER BY pinned DESC, created_at DESC LIMIT $max
                )
                """;
            sel.Parameters.AddWithValue("$max", Math.Max(MaxEntries, 1));
            using var reader = sel.ExecuteReader();
            while (reader.Read())
                files.AddRange(ParseFilePaths(reader.GetString(0), reader.GetString(1)));
        }

        using var cmd = _conn.CreateCommand();
        cmd.CommandText = """
            DELETE FROM entries WHERE pinned = 0 AND id NOT IN (
                SELECT id FROM entries ORDER BY pinned DESC, created_at DESC LIMIT $max
            )
            """;
        cmd.Parameters.AddWithValue("$max", Math.Max(MaxEntries, 1));
        cmd.ExecuteNonQuery();

        foreach (var f in files)
            TryDeleteFile(f);
    }

    /// <summary>查询历史：置顶优先、时间倒序。列表查询不含原图 BLOB（仅缩略图）。type/source 为空表示全部。</summary>
    public List<Entry> Query(string? search = null, string? type = null, string? source = null)
    {
        var list = new List<Entry>();
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            var where = new List<string>();
            if (!string.IsNullOrWhiteSpace(search))
            {
                // 图片条目不参与关键词搜索（规格 S2）；转义 LIKE 通配符
                var kw = search!.Replace("\\", "\\\\").Replace("%", "\\%").Replace("_", "\\_");
                where.Add("type != 'image' AND content LIKE $kw ESCAPE '\\'");
                cmd.Parameters.AddWithValue("$kw", $"%{kw}%");
            }
            if (!string.IsNullOrEmpty(type))
            {
                if (type == "file")
                {
                    // 「文件」筛选同时包含单文件 file 与多文件组 files（不新增第 4 个分类 Tab）
                    where.Add("type IN ('file', 'files')");
                }
                else
                {
                    where.Add("type = $type");
                    cmd.Parameters.AddWithValue("$type", type);
                }
            }
            if (!string.IsNullOrEmpty(source))
            {
                where.Add("source = $source");
                cmd.Parameters.AddWithValue("$source", source);
            }
            cmd.CommandText = where.Count == 0
                ? "SELECT id, type, content, hash, thumb, pinned, created_at, source, file_size, sync_state FROM entries ORDER BY pinned DESC, created_at DESC"
                : $"SELECT id, type, content, hash, thumb, pinned, created_at, source, file_size, sync_state FROM entries WHERE {string.Join(" AND ", where)} ORDER BY pinned DESC, created_at DESC";
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                var content = reader.GetString(2);
                var entryType = reader.GetString(1);
                list.Add(new Entry
                {
                    Id = reader.GetInt64(0),
                    Type = entryType,
                    Content = content,
                    Hash = reader.IsDBNull(3) ? "" : reader.GetString(3),
                    // 列表显示截断：超长文本（如整篇文档）会让 WPF 换行测量全文，布局卡死；
                    // 图片/文件条目只显示文件名（完整路径在 Content，预览/打开时用）
                    DisplayContent = entryType switch
                    {
                        "files" => FormatFilesDisplay(ParseFilePaths("files", content)),
                        "image" or "file" => Path.GetFileName(content),
                        _ => content.Length > 200 ? content[..200] : content,
                    },
                    Thumb = reader.IsDBNull(4) ? null : (byte[])reader[4],
                    Pinned = reader.GetInt64(5) != 0,
                    CreatedAt = reader.GetInt64(6),
                    Source = reader.IsDBNull(7) ? "local" : reader.GetString(7),
                    FileSize = reader.IsDBNull(8) ? 0 : reader.GetInt64(8),
                    SyncState = reader.IsDBNull(9) ? "" : reader.GetString(9),
                });
            }
        }
        return list;
    }

    /// <summary>查询缩略图缺失的图片条目（启动自愈用）：返回 (id, content 文件路径)。</summary>
    public List<(long Id, string Content)> GetThumblessImages()
    {
        var list = new List<(long, string)>();
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "SELECT id, content FROM entries WHERE type = 'image' AND thumb IS NULL";
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
                list.Add((reader.GetInt64(0), reader.GetString(1)));
        }
        return list;
    }

    /// <summary>查询全部图片条目：返回 (id, content 文件路径, thumb)。启动自愈用——thumb 存在但全透明的旧数据也要重生成。</summary>
    public List<(long Id, string Content, byte[]? Thumb)> GetAllImages()
    {
        var list = new List<(long, string, byte[]?)>();
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "SELECT id, content, thumb FROM entries WHERE type = 'image'";
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
                list.Add((reader.GetInt64(0), reader.GetString(1), reader.IsDBNull(2) ? null : (byte[])reader[2]));
        }
        return list;
    }

    /// <summary>查询图片扩展名的文件条目（历史误分类自愈用）：返回 (id, content 源路径)。
    /// 1.4.12 前本机复制图片文件（资源管理器/微信/EpointMsg 只带 FileDrop 无位图）会误归 file。
    /// 仅返回单一路径的 file 条目；files 多文件组 content 是 JSON 数组，不参与该单图改判。</summary>
    public List<(long Id, string Content)> GetFileImageEntries()
    {
        var list = new List<(long, string)>();
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "SELECT id, content FROM entries WHERE type = 'file'";
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                var content = reader.GetString(1);
                if (ClipboardMonitor.IsImageExt(content))
                    list.Add((reader.GetInt64(0), content));
            }
        }
        return list;
    }

    /// <summary>文件条目改判图片（历史自愈）：类型与 Content（images 副本路径）、缩略图一起更新；
    /// hash 不动——两者同为文件字节哈希，跨端删除/置顶不受影响。</summary>
    public void ReclassifyAsImage(long id, string content, byte[] thumb)
    {
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "UPDATE entries SET type = 'image', content = $content, thumb = $thumb WHERE id = $id";
            cmd.Parameters.AddWithValue("$content", content);
            cmd.Parameters.AddWithValue("$thumb", thumb);
            cmd.Parameters.AddWithValue("$id", id);
            cmd.ExecuteNonQuery();
        }
    }

    /// <summary>更新条目缩略图（启动自愈补生成）。</summary>
    public void UpdateThumb(long id, byte[] thumb)
    {
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "UPDATE entries SET thumb = $thumb WHERE id = $id";
            cmd.Parameters.AddWithValue("$thumb", thumb);
            cmd.Parameters.AddWithValue("$id", id);
            cmd.ExecuteNonQuery();
        }
    }

    /// <summary>取含原图的完整条目（回贴用）。图片原图优先从 DB BLOB（旧数据）读取，否则从文件读取。</summary>
    public Entry? GetById(long id)
    {
        Entry? entry;
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "SELECT id, type, content, hash, thumb, image, pinned, created_at, source, file_size, sync_state FROM entries WHERE id = $id";
            cmd.Parameters.AddWithValue("$id", id);
            using var reader = cmd.ExecuteReader();
            if (!reader.Read())
                return null;
            entry = new Entry
            {
                Id = reader.GetInt64(0),
                Type = reader.GetString(1),
                Content = reader.GetString(2),
                Hash = reader.IsDBNull(3) ? "" : reader.GetString(3),
                Thumb = reader.IsDBNull(4) ? null : (byte[])reader[4],
                Image = reader.IsDBNull(5) ? null : (byte[])reader[5],
                Pinned = reader.GetInt64(6) != 0,
                CreatedAt = reader.GetInt64(7),
                Source = reader.IsDBNull(8) ? "local" : reader.GetString(8),
                FileSize = reader.IsDBNull(9) ? 0 : reader.GetInt64(9),
                SyncState = reader.IsDBNull(10) ? "" : reader.GetString(10),
            };
        }
        if (entry.Type == "image" && entry.Image is null && !string.IsNullOrEmpty(entry.Content))
        {
            try
            {
                if (File.Exists(entry.Content))
                {
                    using var fs = new FileStream(entry.Content, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
                    using var ms = new MemoryStream();
                    fs.CopyTo(ms);
                    entry.Image = ms.ToArray();
                }
            }
            catch (IOException)
            {
            }
        }
        return entry;
    }

    public void SetPinned(long id, bool pinned)
    {
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "UPDATE entries SET pinned = $pinned WHERE id = $id";
            cmd.Parameters.AddWithValue("$pinned", pinned ? 1 : 0);
            cmd.Parameters.AddWithValue("$id", id);
            cmd.ExecuteNonQuery();
        }
    }

    /// <summary>按内容哈希设置置顶（同步 pin 消息应用）。</summary>
    public void SetPinnedByHash(string hash, bool pinned)
    {
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "UPDATE entries SET pinned = $pinned WHERE hash = $hash COLLATE NOCASE";
            cmd.Parameters.AddWithValue("$pinned", pinned ? 1 : 0);
            cmd.Parameters.AddWithValue("$hash", hash);
            cmd.ExecuteNonQuery();
        }
    }

    /// <summary>刷新条目时间戳使其移到非置顶区顶部（预览后使用，不改变置顶状态）。</summary>
    public void TouchById(long id)
    {
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "UPDATE entries SET created_at = $created WHERE id = $id";
            cmd.Parameters.AddWithValue("$created", DateTimeOffset.UtcNow.ToUnixTimeSeconds());
            cmd.Parameters.AddWithValue("$id", id);
            cmd.ExecuteNonQuery();
        }
    }

    public void Delete(long id)
    {
        var files = new List<string>();
        lock (_dbLock)
        {
            using (var sel = _conn.CreateCommand())
            {
                sel.CommandText = "SELECT type, content FROM entries WHERE id = $id AND type IN ('image', 'file', 'files')";
                sel.Parameters.AddWithValue("$id", id);
                using var reader = sel.ExecuteReader();
                while (reader.Read())
                    files.AddRange(ParseFilePaths(reader.GetString(0), reader.GetString(1)));
            }

            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "DELETE FROM entries WHERE id = $id";
            cmd.Parameters.AddWithValue("$id", id);
            cmd.ExecuteNonQuery();
        }

        foreach (var f in files)
            TryDeleteFile(f);
    }

    /// <summary>按内容哈希删除条目（跨端同步删除用），并清理图片/同步文件。
    /// 用 NOCASE 匹配：本库 hash 为大写 hex（Convert.ToHexString），服务器/手机端为小写。</summary>
    public void DeleteByHash(string hash)
    {
        var files = new List<string>();
        lock (_dbLock)
        {
            using (var sel = _conn.CreateCommand())
            {
                sel.CommandText = "SELECT type, content FROM entries WHERE hash = $hash COLLATE NOCASE AND type IN ('image', 'file', 'files')";
                sel.Parameters.AddWithValue("$hash", hash);
                using var reader = sel.ExecuteReader();
                while (reader.Read())
                    files.AddRange(ParseFilePaths(reader.GetString(0), reader.GetString(1)));
            }
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "DELETE FROM entries WHERE hash = $hash COLLATE NOCASE";
            cmd.Parameters.AddWithValue("$hash", hash);
            cmd.ExecuteNonQuery();
        }
        foreach (var f in files)
            TryDeleteFile(f);
    }

    public void Clear()
    {
        // 清空历史但保留置顶条目（与 Trim 的置顶保护一致）
        var files = new List<string>();
        lock (_dbLock)
        {
            using (var sel = _conn.CreateCommand())
            {
                sel.CommandText = "SELECT type, content FROM entries WHERE pinned = 0 AND type IN ('image', 'file', 'files')";
                using var reader = sel.ExecuteReader();
                while (reader.Read())
                    files.AddRange(ParseFilePaths(reader.GetString(0), reader.GetString(1)));
            }

            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "DELETE FROM entries WHERE pinned = 0";
            cmd.ExecuteNonQuery();
        }

        foreach (var f in files)
            TryDeleteFile(f);
    }

    private void TryDeleteFile(string? path)
    {
        try
        {
            if (string.IsNullOrEmpty(path) || !File.Exists(path))
                return;
            var full = Path.GetFullPath(path);
            // 只删数据目录内的副本（图片/同步文件）；本机复制文件的源路径只删记录、绝不触碰
            if (!full.StartsWith(_dataDir + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
                return;
            File.Delete(full);
            // 顺带清理该文件对应的预览临时副本（preview_tmp），避免残留
            CleanupPreviewCopies(Path.GetFileName(full));
        }
        catch (IOException)
        {
        }
    }

    /// <summary>清理 preview_tmp 目录中与指定文件同名的预览副本（文件名以 _原文件名 结尾，
    /// 覆盖带条目 ID 与纯时间戳两种命名）。预览副本是一次性文件，删了下次预览重新生成。</summary>
    private void CleanupPreviewCopies(string fileName)
    {
        try
        {
            if (string.IsNullOrEmpty(fileName))
                return;
            var tmpDir = Path.Combine(_dataDir, "preview_tmp");
            if (!Directory.Exists(tmpDir))
                return;
            foreach (var f in Directory.EnumerateFiles(tmpDir))
            {
                if (f.EndsWith("_" + fileName, StringComparison.OrdinalIgnoreCase))
                {
                    try { File.Delete(f); }
                    catch (IOException) { }
                }
            }
        }
        catch (Exception)
        {
            // 清理失败不影响主流程
        }
    }

    /// <summary>清理 images/files 目录中数据库已无对应条目的孤儿文件
    /// （旧版本删除同步文件条目时不清理文件、以及历史版本遗留的孤儿）。启动时调用一次。</summary>
    public void CleanupOrphanFiles()
    {
        var referenced = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        lock (_dbLock)
        {
            using var cmd = _conn.CreateCommand();
            cmd.CommandText = "SELECT type, content FROM entries WHERE type IN ('image', 'file', 'files')";
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
                foreach (var path in ParseFilePaths(reader.GetString(0), reader.GetString(1)))
                {
                    try { referenced.Add(Path.GetFullPath(path)); }
                    catch (Exception) { }
                }
        }
        foreach (var dir in new[] { _imagesDir, Path.Combine(Path.GetDirectoryName(_imagesDir)!, "files") })
        {
            if (!Directory.Exists(dir))
                continue;
            foreach (var f in Directory.EnumerateFiles(dir))
            {
                string full;
                try { full = Path.GetFullPath(f); }
                catch (Exception) { continue; }
                if (!referenced.Contains(full))
                {
                    try { File.Delete(full); }
                    catch (IOException) { }
                }
            }
        }
    }

    public void Dispose() => _conn.Dispose();
}
