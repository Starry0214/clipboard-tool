package main

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestStartCleanupRemovesOld(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	_, _ = s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"old"}`))

	now := time.Now().UnixMilli()
	if _, err := s.db.Exec(`UPDATE messages SET ts = ? WHERE user_id = ?`, now-retentionMs-1000, uid); err != nil {
		t.Fatal(err)
	}
	stop := make(chan struct{})
	startCleanup(s, stop)
	defer close(stop)

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if msgs, _ := s.MessagesSince(uid, 0); len(msgs) == 0 {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatal("old message not cleaned within 2s")
}

// insertClipFilesMsg 写入一条 clip_files 消息，items 引用给定 mediaId 列表。
func insertClipFilesMsg(t *testing.T, s *Store, uid, did int64, groupHash string, mediaIDs ...int64) int64 {
	t.Helper()
	type item struct {
		MediaID int64  `json:"mediaId"`
		Name    string `json:"name"`
		Size    int64  `json:"size"`
		Hash    string `json:"hash"`
	}
	items := make([]item, 0, len(mediaIDs))
	for i, mid := range mediaIDs {
		items = append(items, item{MediaID: mid, Name: fmt.Sprintf("f%d.bin", i), Size: 1, Hash: fmt.Sprintf("ih%d", i)})
	}
	payload, err := json.Marshal(map[string]any{"groupHash": groupHash, "totalSize": len(mediaIDs), "items": items})
	if err != nil {
		t.Fatal(err)
	}
	id, err := s.InsertMessage(uid, did, "clip_files", payload)
	if err != nil {
		t.Fatalf("InsertMessage(clip_files): %v", err)
	}
	return id
}

// 实测当前 modernc.org/sqlite 驱动内置 JSON1，json_each 可展开 payload.items[]。
func TestJSONEachAvailable(t *testing.T) {
	s := openTestStore(t)
	var ver string
	if err := s.db.QueryRow(`SELECT sqlite_version()`).Scan(&ver); err != nil {
		t.Fatal(err)
	}
	t.Logf("sqlite_version=%s", ver)
	rows, err := s.db.Query(`SELECT CAST(json_extract(j.value, '$.mediaId') AS INTEGER) FROM json_each('{"items":[{"mediaId":11},{"mediaId":22,"name":"x"}]}', '$.items') j ORDER BY 1`)
	if err != nil {
		t.Fatalf("json_each unavailable: %v", err)
	}
	defer rows.Close()
	var got []int64
	for rows.Next() {
		var id int64
		if err := rows.Scan(&id); err != nil {
			t.Fatal(err)
		}
		got = append(got, id)
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	if len(got) != 2 || got[0] != 11 || got[1] != 22 {
		t.Fatalf("json_each mediaIds = %v, want [11 22]", got)
	}
}

// 超期但被未超期 clip_files 引用的 media 保留；无引用超期 media 删除。
func TestCleanupClipFilesKeepsReferencedMedia(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()
	m1, _ := s.InsertMedia(uid, []byte("m1"))
	m2, _ := s.InsertMedia(uid, []byte("m2"))
	orphan, _ := s.InsertMedia(uid, []byte("orphan"))
	insertClipFilesMsg(t, s, uid, did, strings.Repeat("a", 64), m1, m2)
	if _, err := s.db.Exec(`UPDATE media SET created_at = ?`, now-8*24*3600*1000); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup: %v", err)
	}
	for _, id := range []int64{m1, m2} {
		if _, err := s.GetMedia(uid, id); err != nil {
			t.Fatalf("media %d referenced by clip_files was deleted: %v", id, err)
		}
	}
	if _, err := s.GetMedia(uid, orphan); err == nil {
		t.Fatalf("unreferenced expired media %d should be deleted", orphan)
	}
}

// 置顶的 clip_files 超期后消息与 media 均保留；未置顶的超期组消息与 media 均清理。
func TestCleanupClipFilesPinnedProtection(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()
	old := now - 8*24*3600*1000
	mPin, _ := s.InsertMedia(uid, []byte("pinned-bytes"))
	mOld, _ := s.InsertMedia(uid, []byte("unpinned-bytes"))
	hashPin := strings.Repeat("b", 64)
	hashOld := strings.Repeat("c", 64)
	idPin := insertClipFilesMsg(t, s, uid, did, hashPin, mPin)
	idOld := insertClipFilesMsg(t, s, uid, did, hashOld, mOld)
	if err := s.UpsertPin(uid, hashPin, true); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE messages SET ts = ? WHERE id IN (?, ?)`, old, idPin, idOld); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE media SET created_at = ?`, old); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup: %v", err)
	}
	var pinCount, oldCount int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ?`, idPin).Scan(&pinCount); err != nil {
		t.Fatal(err)
	}
	if pinCount != 1 {
		t.Fatalf("pinned clip_files should survive expiry, count=%d", pinCount)
	}
	if _, err := s.GetMedia(uid, mPin); err != nil {
		t.Fatalf("pinned clip_files media deleted: %v", err)
	}
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ?`, idOld).Scan(&oldCount); err != nil {
		t.Fatal(err)
	}
	if oldCount != 0 {
		t.Fatalf("unpinned expired clip_files should be deleted, count=%d", oldCount)
	}
	if _, err := s.GetMedia(uid, mOld); err == nil {
		t.Fatalf("media of deleted clip_files %d should be deleted", mOld)
	}
}

// delete 标记的 clip_files 被清理，其引用及无引用的超期 media 一并回收。
func TestCleanupClipFilesDeleteMarked(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()
	m1, _ := s.InsertMedia(uid, []byte("del-1"))
	m2, _ := s.InsertMedia(uid, []byte("del-2"))
	orphan, _ := s.InsertMedia(uid, []byte("orphan"))
	hash := strings.Repeat("d", 64)
	id := insertClipFilesMsg(t, s, uid, did, hash, m1, m2)
	if _, err := s.InsertMessage(uid, did, "delete", []byte(`{"hash":"`+hash+`"}`)); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE media SET created_at = ?`, now-8*24*3600*1000); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup: %v", err)
	}
	var cnt int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ?`, id).Scan(&cnt); err != nil {
		t.Fatal(err)
	}
	if cnt != 0 {
		t.Fatalf("delete-marked clip_files should be deleted, count=%d", cnt)
	}
	for _, mid := range []int64{m1, m2, orphan} {
		if _, err := s.GetMedia(uid, mid); err == nil {
			t.Fatalf("media %d should be deleted after clip_files delete mark", mid)
		}
	}
	var mediaCount int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM media WHERE user_id = ?`, uid).Scan(&mediaCount); err != nil {
		t.Fatal(err)
	}
	if mediaCount != 0 {
		t.Fatalf("expected all media cleaned, got %d", mediaCount)
	}
}

// clear 清理清空时间点前未置顶的 clip_files；置顶组与时间点后的组保留，media 按存活引用回收。
func TestCleanupClipFilesClearAndPin(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()
	old := now - 8*24*3600*1000
	clearTs := now - 60*1000
	mClear, _ := s.InsertMedia(uid, []byte("before-clear"))
	mPin, _ := s.InsertMedia(uid, []byte("before-clear-pinned"))
	mAfter, _ := s.InsertMedia(uid, []byte("after-clear"))
	mOrphan, _ := s.InsertMedia(uid, []byte("orphan"))
	hashClear := strings.Repeat("e", 64)
	hashPin := strings.Repeat("f", 64)
	hashAfter := strings.Repeat("1", 64)
	idClear := insertClipFilesMsg(t, s, uid, did, hashClear, mClear)
	idPin := insertClipFilesMsg(t, s, uid, did, hashPin, mPin)
	idAfter := insertClipFilesMsg(t, s, uid, did, hashAfter, mAfter)
	if err := s.UpsertPin(uid, hashPin, true); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE messages SET ts = ? WHERE id IN (?, ?)`, clearTs-1000, idClear, idPin); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE messages SET ts = ? WHERE id = ?`, clearTs+1000, idAfter); err != nil {
		t.Fatal(err)
	}
	clearID, err := s.InsertMessage(uid, did, "clear", []byte(`{}`))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE messages SET ts = ? WHERE id = ?`, clearTs, clearID); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE media SET created_at = ?`, old); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup: %v", err)
	}
	countMsg := func(id int64) int {
		t.Helper()
		var n int
		if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ?`, id).Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}
	if countMsg(idClear) != 0 {
		t.Fatal("unpinned clip_files before clear should be deleted")
	}
	if countMsg(idPin) != 1 {
		t.Fatal("pinned clip_files before clear should survive")
	}
	if countMsg(idAfter) != 1 {
		t.Fatal("clip_files after clear should survive")
	}
	if _, err := s.GetMedia(uid, mClear); err == nil {
		t.Fatalf("media %d of cleared clip_files should be deleted", mClear)
	}
	if _, err := s.GetMedia(uid, mOrphan); err == nil {
		t.Fatalf("unreferenced expired media %d should be deleted", mOrphan)
	}
	for _, mid := range []int64{mPin, mAfter} {
		if _, err := s.GetMedia(uid, mid); err != nil {
			t.Fatalf("referenced media %d should be preserved: %v", mid, err)
		}
	}
}

// 用户隔离：其他用户的 clip_files 引用不能保住本用户无引用的超期 media。
func TestCleanupClipFilesUserIsolation(t *testing.T) {
	s := openTestStore(t)
	uidA, _ := s.CreateUser("alice", "hash1")
	didA, _ := s.CreateDevice(uidA, "phone-a", "th-a")
	uidB, _ := s.CreateUser("bob", "hash2")
	didB, _ := s.CreateDevice(uidB, "phone-b", "th-b")
	now := time.Now().UnixMilli()
	mA, _ := s.InsertMedia(uidA, []byte("only-a"))
	// B 的 clip_files 恰好引用相同数字的 mediaId，不应影响 A 的回收判定
	idB := insertClipFilesMsg(t, s, uidB, didB, strings.Repeat("9", 64), mA)
	if _, err := s.db.Exec(`UPDATE media SET created_at = ? WHERE user_id = ?`, now-8*24*3600*1000, uidA); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uidA, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup(A): %v", err)
	}
	if _, err := s.GetMedia(uidA, mA); err == nil {
		t.Fatalf("A's unreferenced media %d protected by B's clip_files", mA)
	}
	var cnt int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ? AND user_id = ?`, idB, uidB).Scan(&cnt); err != nil {
		t.Fatal(err)
	}
	if cnt != 1 {
		t.Fatalf("B's clip_files should be untouched by A cleanup, count=%d", cnt)
	}
	_ = didA
}

// 客户端 clip_files 发大写 groupHash、delete 发小写 hash 时仍能匹配并清理（InsertMessage 统一小写归一化）。
func TestCleanupClipFilesUppercaseGroupHashMatchesLowercaseDelete(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()
	upperHash := strings.Repeat("AB", 32)
	lowerHash := strings.ToLower(upperHash)
	m, _ := s.InsertMedia(uid, []byte("uppercase-group-hash-media"))
	id := insertClipFilesMsg(t, s, uid, did, upperHash, m)
	if _, err := s.InsertMessage(uid, did, "delete", []byte(`{"hash":"`+lowerHash+`"}`)); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE media SET created_at = ? WHERE user_id = ?`, now-8*24*3600*1000, uid); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup: %v", err)
	}
	var cnt int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ?`, id).Scan(&cnt); err != nil {
		t.Fatal(err)
	}
	if cnt != 0 {
		t.Fatalf("uppercase clip_files hash not matched by lowercase delete: remaining messages=%d", cnt)
	}
	if _, err := s.GetMedia(uid, m); err == nil {
		t.Fatalf("media %d should be cleaned after lowercase delete matched normalized group hash", m)
	}
}

// 异常 items 形态（字符串、标量数组、顶层非对象、非法 JSON）不能让 Cleanup 报错，也不能影响其他消息的引用保护。
func TestCleanupClipFilesMalformedItemsDoesNotBreakCleanup(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()
	kept, _ := s.InsertMedia(uid, []byte("kept-by-valid-group"))
	orphan, _ := s.InsertMedia(uid, []byte("orphan"))
	// 合法对象项引用 kept；同一 items 数组混入数字、字符串、null、数组，均应被跳过。
	validGroup := fmt.Sprintf(`{"groupHash":"%s","totalSize":1,"items":[123,"bad",null,[1,2],{"mediaId":%d,"name":"ok.txt","size":1,"hash":"h"}]}`, strings.Repeat("a", 64), kept)
	if _, err := s.InsertMessage(uid, did, "clip_files", []byte(validGroup)); err != nil {
		t.Fatal(err)
	}
	malformed := []string{
		`{"groupHash":"` + strings.Repeat("b", 64) + `","items":"str"}`,
		`{"groupHash":"` + strings.Repeat("c", 64) + `","items":{"mediaId":` + fmt.Sprint(kept) + `}}`,
		`{"groupHash":"` + strings.Repeat("d", 64) + `","items":null}`,
		`{"groupHash":"` + strings.Repeat("e", 64) + `","items":[{"mediaId":"not-a-number"}]}`,
		`"top-level-scalar"`,
		`[1,2,3]`,
		`{bad json`,
	}
	for _, payload := range malformed {
		if _, err := s.InsertMessage(uid, did, "clip_files", []byte(payload)); err != nil {
			t.Fatalf("InsertMessage(%s): %v", payload, err)
		}
	}
	if _, err := s.db.Exec(`UPDATE media SET created_at = ? WHERE user_id = ?`, now-8*24*3600*1000, uid); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup with malformed clip_files items failed: %v", err)
	}
	if _, err := s.GetMedia(uid, kept); err != nil {
		t.Fatalf("media referenced by valid object item was deleted: %v", err)
	}
	if _, err := s.GetMedia(uid, orphan); err == nil {
		t.Fatalf("unreferenced expired media %d should still be deleted", orphan)
	}
}

// 小写 clip_files.groupHash 遇到大写 delete/pin hash 时仍能正确匹配（统一小写归一化）。
func TestCleanupClipFilesLowercaseGroupHashMatchesUppercaseDeleteAndPin(t *testing.T) {
	s := openTestStore(t)
	uid, _ := s.CreateUser("alice", "hash1")
	did, _ := s.CreateDevice(uid, "phone", "th1")
	now := time.Now().UnixMilli()
	old := now - 8*24*3600*1000
	delLower := strings.Repeat("cd", 32)
	pinLower := strings.Repeat("ef", 32)
	mDel, _ := s.InsertMedia(uid, []byte("uppercase-delete-media"))
	mPin, _ := s.InsertMedia(uid, []byte("uppercase-pin-media"))
	idDel := insertClipFilesMsg(t, s, uid, did, delLower, mDel)
	idPin := insertClipFilesMsg(t, s, uid, did, pinLower, mPin)
	if _, err := s.InsertMessage(uid, did, "delete", []byte(`{"hash":"`+strings.ToUpper(delLower)+`"}`)); err != nil {
		t.Fatal(err)
	}
	if err := s.UpsertPin(uid, strings.ToUpper(pinLower), true); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE messages SET ts = ? WHERE id IN (?, ?)`, old, idDel, idPin); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE media SET created_at = ? WHERE user_id = ?`, old, uid); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Cleanup(uid, now-7*24*3600*1000); err != nil {
		t.Fatalf("Cleanup: %v", err)
	}
	var delCnt, pinCnt int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ?`, idDel).Scan(&delCnt); err != nil {
		t.Fatal(err)
	}
	if delCnt != 0 {
		t.Fatalf("lowercase clip_files not deleted by uppercase delete: count=%d", delCnt)
	}
	if _, err := s.GetMedia(uid, mDel); err == nil {
		t.Fatalf("media %d should be deleted after uppercase delete matched lowercase groupHash", mDel)
	}
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM messages WHERE id = ?`, idPin).Scan(&pinCnt); err != nil {
		t.Fatal(err)
	}
	if pinCnt != 1 {
		t.Fatalf("lowercase clip_files not protected by uppercase pin: count=%d", pinCnt)
	}
	if _, err := s.GetMedia(uid, mPin); err != nil {
		t.Fatalf("pinned media %d should survive expiry cleanup: %v", mPin, err)
	}
}
