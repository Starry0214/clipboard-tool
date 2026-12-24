#!/usr/bin/env python3
"""Offline contract & SQLite simulation tests for PR #1 (25 MiB sync limit + P0/P1 perf fixes)."""
import hashlib
import io
import os
import re
import sqlite3
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
AUTO_SYNC_MAX_BYTES = 25 * 1024 * 1024


def test_source_contracts():
    # 1. Server removals & additions
    media_go = (ROOT / "SyncServer/media.go").read_text(encoding="utf-8")
    assert "fmt.Fprint(w, string(data))" not in media_go, "media.go still copies bytes to string"
    assert "Content-Length" in media_go and "w.Write(data)" in media_go

    ws_go = (ROOT / "SyncServer/ws.go").read_text(encoding="utf-8")
    assert "MessagesSince(c.userID, 0)" not in ws_go, "ws.go still calls MessagesSince(0)"
    assert ws_go.count("MessageByID(") >= 2

    store_go = (ROOT / "SyncServer/store.go").read_text(encoding="utf-8")
    assert "journal_mode=WAL" in store_go
    assert "busy_timeout=5000" in store_go
    assert "SetMaxOpenConns(1)" in store_go
    assert "idx_messages_ts" in store_go
    assert "idx_media_created_at" in store_go

    # 2. Desktop contracts
    sync_cs = (ROOT / "ClipboardTool/Services/SyncService.cs").read_text(encoding="utf-8")
    assert "AutoSyncMaxBytes = 25L * 1024 * 1024" in sync_cs
    assert "ForceSyncEntryAsync" in sync_cs
    assert "ignoreSizeLimit: true" in sync_cs
    assert "SHA256.HashData(fs)" in sync_cs

    store_cs = (ROOT / "ClipboardTool/Services/ClipboardStore.cs").read_text(encoding="utf-8")
    assert "_dbLock" in store_cs
    assert "idx_entries_hash" in store_cs
    assert "UpdateSyncState" in store_cs

    # 3. Android contracts
    sync_kt = (ROOT / "Android/app/src/main/java/com/starry/clipboardtool/sync/SyncService.kt").read_text(encoding="utf-8")
    assert "AUTO_SYNC_MAX_BYTES = 25L * 1024 * 1024L" in sync_kt
    assert "fun forceSyncEntry(" in sync_kt
    assert "downloadMediaToFile" in sync_kt

    hs_kt = (ROOT / "Android/app/src/main/java/com/starry/clipboardtool/ui/HistoryScreen.kt").read_text(encoding="utf-8")
    assert 'fully = entry.type != "file"' not in hs_kt, "batchDelete bug still present!"
    assert "fully = false" in hs_kt
    assert "Dispatchers.IO" in hs_kt

    # 4. XAML well-formedness & Binding syntax guard
    for xaml in ("ClipboardTool/MainWindow.xaml", "ClipboardTool/OverlayWindow.xaml"):
        ET.parse(ROOT / xaml)
    for xaml_file in sorted((ROOT / "ClipboardTool").rglob("*.xaml")):
        xaml_src = xaml_file.read_text(encoding="utf-8")
        assert "{Binding," not in xaml_src, f"Invalid '{{Binding,' syntax in {xaml_file.relative_to(ROOT)}"
    # 5. Audit fix regression assertions
    del_fn_idx = store_go.index("func (s *Store) DeleteMessagesByHash")
    del_fn = store_go[del_fn_idx:store_go.index("func (s *Store) countMediaRefs")]
    assert del_fn.index("rows.Close()") < del_fn.index("s.GetMedia("), "rows.Close() must happen before s.GetMedia()"

    main_xaml = (ROOT / "ClipboardTool/MainWindow.xaml").read_text(encoding="utf-8")
    overlay_xaml = (ROOT / "ClipboardTool/OverlayWindow.xaml").read_text(encoding="utf-8")
    assert 'Tag="sync"' in main_xaml and 'Tag="sync"' in overlay_xaml

    main_cs = (ROOT / "ClipboardTool/MainWindow.xaml.cs").read_text(encoding="utf-8")
    overlay_cs = (ROOT / "ClipboardTool/OverlayWindow.xaml.cs").read_text(encoding="utf-8")
    assert 'mi.Tag as string == "sync"' in main_cs and 'mi.Tag as string == "sync"' in overlay_cs
    assert 'StartsWith("同步")' not in main_cs and 'StartsWith("同步")' not in overlay_cs
    assert "HistoryChanged +=" in main_cs and "HistoryChanged +=" in overlay_cs
    assert "Dispatcher.BeginInvoke" in main_cs and "Dispatcher.BeginInvoke" in overlay_cs
    assert "仅在 UI（STA）线程访问，非线程安全" in overlay_cs

    for method in ["public void Delete(", "public void TouchById(", "public void CleanupOrphanFiles("]:
        m_start = store_cs.index(method)
        m_snippet = store_cs[m_start:m_start + 300]
        assert "lock (_dbLock)" in m_snippet, f"{method} missing lock (_dbLock)"

    assert "try" in sync_cs[sync_cs.index("private string? ComputeSyncHash("):sync_cs.index("private async Task<bool> ApplyRemote(")]

    ls_kt = (ROOT / "Android/app/src/main/java/com/starry/clipboardtool/data/LocalStore.kt").read_text(encoding="utf-8")
    assert "fun add(e: Entry): Long" in ls_kt
    assert ls_kt.count("if (longest <= 0) return null") >= 2
    assert "entry.copy(id = rowId)" in sync_kt

    sc_kt = (ROOT / "Android/app/src/main/java/com/starry/clipboardtool/net/SyncClient.kt").read_text(encoding="utf-8")
    assert "mediaTimeoutSeconds" in sc_kt
    dl_fn = sc_kt[sc_kt.index("fun downloadMediaToFile"):sc_kt.index("suspend fun downloadMedia(")]
    assert dl_fn.count("dest.delete()") >= 3

    print("[PASS] test_source_contracts")


def test_sqlite_migration_wal_and_indexes():
    with tempfile.TemporaryDirectory() as td:
        db_path = os.path.join(td, "sim.db")
        conn = sqlite3.connect(db_path)
        # Simulate SyncServer WAL + busy_timeout + indexes
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA busy_timeout=5000;")
        jm = conn.execute("PRAGMA journal_mode;").fetchone()[0].lower()
        assert jm == "wal", f"expected wal, got {jm}"
        conn.executescript(
            """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                origin_device_id INTEGER NOT NULL,
                type TEXT NOT NULL,
                seq INTEGER NOT NULL,
                ts INTEGER NOT NULL,
                payload BLOB NOT NULL
            );
            CREATE TABLE media (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                data BLOB NOT NULL,
                created_at INTEGER NOT NULL
            );
            CREATE INDEX idx_messages_ts ON messages(ts);
            CREATE INDEX idx_media_created_at ON media(created_at);
            """
        )
        plan_msg = " ".join(r[3] for r in conn.execute("EXPLAIN QUERY PLAN DELETE FROM messages WHERE ts < 1000"))
        plan_med = " ".join(r[3] for r in conn.execute("EXPLAIN QUERY PLAN DELETE FROM media WHERE created_at < 1000"))
        assert "idx_messages_ts" in plan_msg, plan_msg
        assert "idx_media_created_at" in plan_med, plan_med

        # Simulate legacy Desktop entries migration
        conn.execute(
            """
            CREATE TABLE entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                type TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                hash TEXT NOT NULL DEFAULT '',
                thumb BLOB NULL,
                image BLOB NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            );
            """
        )
        conn.execute("INSERT INTO entries(type, content, created_at) VALUES ('file', '/tmp/old.zip', 1700000000)")
        cols = {r[1] for r in conn.execute("PRAGMA table_info(entries)")}
        for col, ddl in [
            ("source", "TEXT NOT NULL DEFAULT 'local'"),
            ("file_size", "INTEGER NOT NULL DEFAULT 0"),
            ("sync_state", "TEXT NOT NULL DEFAULT ''"),
        ]:
            if col not in cols:
                conn.execute(f"ALTER TABLE entries ADD COLUMN {col} {ddl}")
        conn.execute("CREATE INDEX idx_entries_hash ON entries(hash)")
        row = conn.execute("SELECT content, source, file_size, sync_state FROM entries").fetchone()
        assert row == ("/tmp/old.zip", "local", 0, ""), row
        conn.close()
    print("[PASS] test_sqlite_migration_wal_and_indexes")


def test_size_gate_and_queue_simulation():
    pending_clips = []
    states = {}

    def on_local_captured(entry_id, entry_type, size):
        if entry_type in ("file", "image") and size > AUTO_SYNC_MAX_BYTES:
            states[entry_id] = "local_only_oversize"
            return "skipped_oversize"
        return "auto_upload"

    def flush_one(entry_id, size):
        if size > AUTO_SYNC_MAX_BYTES:
            states[entry_id] = "local_only_oversize"
            return True  # dequeue legacy item
        return False

    def force_sync(entry_id, online=True, upload_ok=True, size=AUTO_SYNC_MAX_BYTES + 1):
        if not online:
            return False, "未连接，无法同步"
        was_oversize = size > AUTO_SYNC_MAX_BYTES or states.get(entry_id) == "local_only_oversize"
        states[entry_id] = "syncing"
        if upload_ok:
            states[entry_id] = "manual_synced"
            return True, "已同步到服务器"
        states[entry_id] = "local_only_oversize" if was_oversize else ""
        return False, "同步失败"

    assert on_local_captured(1, "file", AUTO_SYNC_MAX_BYTES - 1) == "auto_upload"
    assert on_local_captured(2, "file", AUTO_SYNC_MAX_BYTES) == "auto_upload"
    assert on_local_captured(3, "file", AUTO_SYNC_MAX_BYTES + 1) == "skipped_oversize"
    assert states[3] == "local_only_oversize"
    assert on_local_captured(4, "text", AUTO_SYNC_MAX_BYTES + 100) == "auto_upload"

    # Legacy oversize item dequeued
    pending_clips.append((99, AUTO_SYNC_MAX_BYTES + 50))
    assert flush_one(*pending_clips[0]) is True
    assert states[99] == "local_only_oversize"

    # Manual sync paths
    assert force_sync(3, online=False)[0] is False
    assert states[3] == "local_only_oversize"
    assert force_sync(3, online=True, upload_ok=False)[0] is False
    assert states[3] == "local_only_oversize"
    assert force_sync(3, online=True, upload_ok=True)[0] is True
    assert states[3] == "manual_synced"
    print("[PASS] test_size_gate_and_queue_simulation")


def test_streaming_hash_and_downsample():
    for data in (b"", b"hello", bytes(i % 251 for i in range(8192 * 3 + 17))):
        expected = hashlib.sha256(data).hexdigest()
        h = hashlib.sha256()
        s = io.BytesIO(data)
        while chunk := s.read(8192):
            h.update(chunk)
        assert h.hexdigest() == expected

    def calc_sample(longest, max_px=200):
        sample = 1
        while longest // sample > max_px * 2:
            sample *= 2
        return sample

    assert calc_sample(0) == 1
    assert calc_sample(400) == 1
    assert calc_sample(401) == 2
    assert calc_sample(1000) == 4
    assert calc_sample(4000) == 16
    print("[PASS] test_streaming_hash_and_downsample")


if __name__ == "__main__":
    test_source_contracts()
    test_sqlite_migration_wal_and_indexes()
    test_size_gate_and_queue_simulation()
    test_streaming_hash_and_downsample()
    print("ALL SIMULATION CONTRACT CHECKS PASSED.")
