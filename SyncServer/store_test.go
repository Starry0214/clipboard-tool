package main

import (
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"
)

func openTestStore(t *testing.T) *Store {
	t.Helper()
	s, err := OpenStore("file::memory:?cache=shared")
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

func TestUserCreateAndGet(t *testing.T) {
	s := openTestStore(t)
	id, err := s.CreateUser("alice", "hash1")
	if err != nil {
		t.Fatalf("CreateUser: %v", err)
	}
	u, err := s.GetUserByUsername("alice")
	if err != nil || u.ID != id || u.PasswordHash != "hash1" {
		t.Fatalf("GetUserByUsername = %+v, %v", u, err)
	}
	if _, err := s.CreateUser("alice", "hash2"); !errors.Is(err, ErrUsernameTaken) {
		t.Fatalf("duplicate username err = %v, want ErrUsernameTaken", err)
	}
	if _, err := s.GetUserByUsername("bob"); err == nil {
		t.Fatal("GetUserByUsername(bob) should fail")
	}
}

func TestDeviceCRUD(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, err := s.CreateDevice(uid, "小米14 Pro", "tokhash1")
	if err != nil {
		t.Fatalf("CreateDevice: %v", err)
	}
	d, err := s.GetDeviceByToken("tokhash1")
	if err != nil || d.ID != did || d.UserID != uid || d.Name != "小米14 Pro" {
		t.Fatalf("GetDeviceByToken = %+v, %v", d, err)
	}
	if _, err := s.GetDeviceByToken("nope"); err == nil {
		t.Fatal("GetDeviceByToken(nope) should fail")
	}
	if err := s.TouchDevice(did); err != nil {
		t.Fatalf("TouchDevice: %v", err)
	}
	if err := s.DeleteDevice(uid, did); err != nil {
		t.Fatalf("DeleteDevice: %v", err)
	}
	if _, err := s.GetDeviceByToken("tokhash1"); err == nil {
		t.Fatal("device should be gone after delete")
	}
	if err := s.DeleteDevice(uid, 99999); err != nil {
		t.Fatalf("DeleteDevice(missing) = %v, want nil", err)
	}
}

func TestMessagesAndMedia(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")

	payload := []byte(`{"text":"hello"}`)
	mid, err := s.InsertMessage(uid, did, "clip_text", payload)
	if err != nil || mid == 0 {
		t.Fatalf("InsertMessage = %d, %v", mid, err)
	}
	msgs, err := s.MessagesSince(uid, 0)
	if err != nil || len(msgs) != 1 || msgs[0].Type != "clip_text" || string(msgs[0].Payload) != string(payload) || msgs[0].Seq != 1 {
		t.Fatalf("MessagesSince = %+v, %v", msgs, err)
	}
	// 增量过滤按 seq（客户端 SyncLastSeq 语义）：since=首条 seq 后应无更旧消息
	if got, err := s.MessagesSince(uid, msgs[0].Seq); err != nil || len(got) != 0 {
		t.Fatalf("MessagesSince(since=%d) = %+v, %v", msgs[0].Seq, got, err)
	}

	mediaID, err := s.InsertMedia(uid, []byte("PNGDATA"))
	if err != nil || mediaID == 0 {
		t.Fatalf("InsertMedia = %d, %v", mediaID, err)
	}
	data, err := s.GetMedia(uid, mediaID)
	if err != nil || string(data) != "PNGDATA" {
		t.Fatalf("GetMedia = %q, %v", data, err)
	}
	if _, err := s.GetMedia(uid, 99999); err == nil {
		t.Fatal("GetMedia(missing) should fail")
	}
	if _, err := s.GetMedia(uid+1, mediaID); err == nil {
		t.Fatal("GetMedia(other user) should fail")
	}
}

func TestCleanup(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	_, _ = s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"old"}`))
	_, _ = s.InsertMedia(uid, []byte("OLD"))

	now := time.Now().UnixMilli()
	if _, err := s.db.Exec(`UPDATE messages SET ts = ? WHERE user_id = ?`, now-8*24*3600*1000, uid); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE media SET created_at = ? WHERE user_id = ?`, now-8*24*3600*1000, uid); err != nil {
		t.Fatal(err)
	}
	n, err := s.Cleanup(uid, now-7*24*3600*1000)
	if err != nil || n != 2 {
		t.Fatalf("Cleanup = %d, %v; want 2", n, err)
	}
	if msgs, _ := s.MessagesSince(uid, 0); len(msgs) != 0 {
		t.Fatalf("messages remain: %+v", msgs)
	}
}

func TestCleanupSoftDelete(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()

	// 内容消息：old（超期非置顶，8 天前）
	_, _ = s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"old"}`))
	// 内容消息：被 delete 标记的 clip_image（含 media）
	mid, _ := s.InsertMedia(uid, []byte("img"))
	_, _ = s.InsertMessage(uid, did, "clip_image", []byte(fmt.Sprintf(`{"mediaId":%d,"name":"a.png","size":3}`, mid)))
	_, _ = s.InsertMessage(uid, did, "delete", []byte(`{"hash":"`+sha256Hex("img")+`"}`))
	// 置顶内容：新消息，置顶
	_, _ = s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"pinned"}`))
	_ = s.UpsertPin(uid, sha256Hex("text\x00pinned"), true)
	// clear 标记：清空时间点之前的内容
	_, _ = s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"before-clear"}`))
	_, _ = s.InsertMessage(uid, did, "clear", []byte(`{}`))

	// 把 old 的 ts 改到 8 天前（超期）；media 一并改超期（media 独立 7 天保留期，超期且无引用才删）
	_, _ = s.db.Exec(`UPDATE messages SET ts = ? WHERE payload = ?`, now-8*24*3600*1000, `{"text":"old"}`)
	_, _ = s.db.Exec(`UPDATE media SET created_at = ? WHERE user_id = ?`, now-8*24*3600*1000, uid)

	n, err := s.Cleanup(uid, now-7*24*3600*1000)
	if err != nil {
		t.Fatal(err)
	}
	if n == 0 {
		t.Fatal("expected cleanup to delete something")
	}
	// old（超期）已删、delete 标记的 clip_image 已删、before-clear 被 clear 标记删 → 只剩置顶的 clip_text
	var clipTextCount int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE type='clip_text'`).Scan(&clipTextCount); err != nil {
		t.Fatal(err)
	}
	if clipTextCount != 1 {
		t.Fatalf("expected exactly 1 clip_text (pinned), got %d", clipTextCount)
	}
	// delete 标记的 clip_image 已删
	var imgCount int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE type='clip_image'`).Scan(&imgCount); err != nil {
		t.Fatal(err)
	}
	if imgCount != 0 {
		t.Fatalf("delete-marked clip_image should be gone, got %d", imgCount)
	}
	// 其 media 无引用应被删
	var mediaCount int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM media`).Scan(&mediaCount); err != nil {
		t.Fatal(err)
	}
	if mediaCount != 0 {
		t.Fatalf("expected media cleaned, got %d", mediaCount)
	}
	// 用户隔离：用户 B 的数据不受用户 A 清理影响
	uid2, _ := s.CreateUser("bob", "hash2")
	did2, _ := s.CreateDevice(uid2, "phone2", "th2")
	_, _ = s.InsertMessage(uid2, did2, "clip_text", []byte(`{"text":"other"}`))
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatal(err)
	}
	var otherCount int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE user_id=?`, uid2).Scan(&otherCount); err != nil {
		t.Fatal(err)
	}
	if otherCount != 1 {
		t.Fatalf("user B data affected by user A cleanup: %d", otherCount)
	}
}

func TestMigrateAddsPinAndHashColumns(t *testing.T) {
	s := openTestStore(t)
	var n int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='pins'`).Scan(&n); err != nil {
		t.Fatal(err)
	}
	if n != 1 {
		t.Fatal("pins table missing after migrate")
	}
	for _, table := range []string{"messages", "media"} {
		rows, err := s.db.Query(`PRAGMA table_info(` + table + `)`)
		if err != nil {
			t.Fatal(err)
		}
		var cols []string
		for rows.Next() {
			var cid int
			var name, ctype string
			var notnull int
			var dflt sql.NullString
			var pk int
			if err := rows.Scan(&cid, &name, &ctype, &notnull, &dflt, &pk); err != nil {
				t.Fatal(err)
			}
			cols = append(cols, name)
		}
		rows.Close()
		hasHash := false
		for _, c := range cols {
			if c == "hash" {
				hasHash = true
			}
		}
		if !hasHash {
			t.Fatalf("%s missing hash column", table)
		}
	}
	// addColumn 幂等：再次调用不报错
	if err := addColumn(s.db, "messages", "hash", "TEXT"); err != nil {
		t.Fatal(err)
	}
}

func TestInsertMessageHash(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")

	// clip_text：内容哈希
	if _, err := s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"hello"}`)); err != nil {
		t.Fatal(err)
	}
	exp := sha256Hex("text\x00hello")
	var got string
	if err := s.db.QueryRow(`SELECT hash FROM messages WHERE type='clip_text'`).Scan(&got); err != nil {
		t.Fatal(err)
	}
	if got != exp {
		t.Fatalf("clip_text hash = %q, want %q", got, exp)
	}

	// clip_image：从 media 表取 hash
	mid, err := s.InsertMedia(uid, []byte("img-bytes"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.InsertMessage(uid, did, "clip_image", []byte(fmt.Sprintf(`{"mediaId":%d,"name":"a.png","size":9}`, mid))); err != nil {
		t.Fatal(err)
	}
	var imgHash string
	if err := s.db.QueryRow(`SELECT hash FROM messages WHERE type='clip_image'`).Scan(&imgHash); err != nil {
		t.Fatal(err)
	}
	if imgHash != sha256Hex("img-bytes") {
		t.Fatalf("clip_image hash = %q, want %q", imgHash, sha256Hex("img-bytes"))
	}

	// delete：payload.hash 存 messages.hash
	if _, err := s.InsertMessage(uid, did, "delete", []byte(`{"hash":"abc123"}`)); err != nil {
		t.Fatal(err)
	}
	var delHash string
	if err := s.db.QueryRow(`SELECT hash FROM messages WHERE type='delete'`).Scan(&delHash); err != nil {
		t.Fatal(err)
	}
	if delHash != "abc123" {
		t.Fatalf("delete hash = %q, want abc123", delHash)
	}
}

func TestInsertMessageClipFilesHash(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")

	// clip_files：payload.groupHash 写入 messages.hash
	groupHash := strings.Repeat("a", 64)
	payload := []byte(`{"groupHash":"` + groupHash + `","totalSize":123,"items":[{"mediaId":1,"name":"a.pdf","size":100,"hash":"h1"},{"mediaId":2,"name":"b.pdf","size":23,"hash":"h2"}]}`)
	id, err := s.InsertMessage(uid, did, "clip_files", payload)
	if err != nil || id == 0 {
		t.Fatalf("InsertMessage(clip_files) = %d, %v", id, err)
	}
	var got sql.NullString
	if err := s.db.QueryRow(`SELECT hash FROM messages WHERE id = ?`, id).Scan(&got); err != nil {
		t.Fatal(err)
	}
	if !got.Valid || got.String != groupHash {
		t.Fatalf("clip_files hash = %+v, want %q", got, groupHash)
	}

	// 大写 hex 归一化为小写，保证与 delete/pin 的小写 hash 在 SQLite BINARY 规则下可匹配
	upperHash := "AABBCCDD" + strings.Repeat("E", 56)
	upperID, err := s.InsertMessage(uid, did, "clip_files", []byte(`{"groupHash":"`+upperHash+`","items":[]}`))
	if err != nil {
		t.Fatal(err)
	}
	var normalized sql.NullString
	if err := s.db.QueryRow(`SELECT hash FROM messages WHERE id = ?`, upperID).Scan(&normalized); err != nil {
		t.Fatal(err)
	}
	if !normalized.Valid || normalized.String != strings.ToLower(upperHash) {
		t.Fatalf("uppercase groupHash normalized = %+v, want %q", normalized, strings.ToLower(upperHash))
	}

	// groupHash 为空 / 缺字段 / 非法 JSON：hash 保持 NULL（不伪造哈希）
	for _, tc := range []struct{ name, payload string }{
		{"empty", `{"groupHash":"","items":[{"mediaId":1}]}`},
		{"missing", `{"items":[{"mediaId":1}]}`},
		{"malformed", `{bad`},
	} {
		mid, err := s.InsertMessage(uid, did, "clip_files", []byte(tc.payload))
		if err != nil || mid == 0 {
			t.Fatalf("%s: InsertMessage = %d, %v", tc.name, mid, err)
		}
		var h sql.NullString
		if err := s.db.QueryRow(`SELECT hash FROM messages WHERE id = ?`, mid).Scan(&h); err != nil {
			t.Fatal(err)
		}
		if h.Valid {
			t.Fatalf("%s: hash = %q, want NULL", tc.name, h.String)
		}
	}
}

func TestPinUpsert(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	if err := s.UpsertPin(uid, "h1", true); err != nil {
		t.Fatal(err)
	}
	var pinned int
	if err := s.db.QueryRow(`SELECT pinned FROM pins WHERE user_id=? AND hash='h1'`, uid).Scan(&pinned); err != nil {
		t.Fatal(err)
	}
	if pinned != 1 {
		t.Fatal("pinned should be 1")
	}
	// 更新为取消置顶
	if err := s.UpsertPin(uid, "h1", false); err != nil {
		t.Fatal(err)
	}
	if err := s.db.QueryRow(`SELECT pinned FROM pins WHERE user_id=? AND hash='h1'`, uid).Scan(&pinned); err != nil {
		t.Fatal(err)
	}
	if pinned != 0 {
		t.Fatal("pinned should be 0 after unpin")
	}
	// DeletePin 移除记录
	if err := s.DeletePin(uid, "h1"); err != nil {
		t.Fatal(err)
	}
	var n int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM pins WHERE user_id=? AND hash='h1'`, uid).Scan(&n); err != nil {
		t.Fatal(err)
	}
	if n != 0 {
		t.Fatal("pin record should be gone")
	}
	// 用户隔离：用户 A 的 pin 不受用户 B 的 delete 影响
	if err := s.UpsertPin(uid, "h2", true); err != nil {
		t.Fatal(err)
	}
	uid2, _ := s.CreateUser("bob", "hash2")
	if err := s.DeletePin(uid2, "h2"); err != nil {
		t.Fatal(err)
	}
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM pins WHERE user_id=? AND hash='h2'`, uid).Scan(&n); err != nil {
		t.Fatal(err)
	}
	if n != 1 {
		t.Fatal("user A's pin must survive user B's delete")
	}
}
