package main

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const autoSyncMaxBytes = 25 * 1024 * 1024

func TestMediaBinaryRoundTripAndContentLength(t *testing.T) {
	a, _ := newTestApp(t)
	_, tok := registerToken(t, a, "alice", "pc")

	// 含 NUL 字节与任意高位字节，验证 w.Write 无损输出且 Content-Length 精确匹配
	raw := []byte{0x00, 0x01, 0x7f, 0x80, 0xfe, 0xff, 'A', 'B', 0x00, 'Z'}
	req := httptest.NewRequest("POST", "/api/media", bytes.NewReader(raw))
	req.ContentLength = int64(len(raw))
	req.Header.Set("Authorization", "Bearer "+tok)
	rec := httptest.NewRecorder()
	a.mux.ServeHTTP(rec, req)
	if rec.Code != http.StatusCreated {
		t.Fatalf("upload = %d %s", rec.Code, rec.Body.String())
	}
	var up struct {
		MediaID int64 `json:"mediaId"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &up); err != nil || up.MediaID == 0 {
		t.Fatalf("decode upload response: err=%v body=%s", err, rec.Body.String())
	}

	req = httptest.NewRequest("GET", "/api/media/"+fmt.Sprint(up.MediaID), nil)
	req.Header.Set("Authorization", "Bearer "+tok)
	rec = httptest.NewRecorder()
	a.mux.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("download status = %d", rec.Code)
	}
	if gotCL := rec.Header().Get("Content-Length"); gotCL != strconv.Itoa(len(raw)) {
		t.Fatalf("Content-Length = %q, want %d", gotCL, len(raw))
	}
	if !bytes.Equal(rec.Body.Bytes(), raw) {
		t.Fatalf("downloaded bytes mismatch: got %x want %x", rec.Body.Bytes(), raw)
	}
}

func TestMediaManual25MiBPlusOneAllowed(t *testing.T) {
	a, _ := newTestApp(t)
	_, tok := registerToken(t, a, "alice", "pc")

	size := autoSyncMaxBytes + 1
	payload := bytes.Repeat([]byte{0x5A}, size)
	req := httptest.NewRequest("POST", "/api/media", bytes.NewReader(payload))
	req.ContentLength = int64(size)
	req.Header.Set("Authorization", "Bearer "+tok)
	rec := httptest.NewRecorder()
	a.mux.ServeHTTP(rec, req)
	if rec.Code != http.StatusCreated {
		t.Fatalf("manual 25MiB+1 upload = %d, want 201", rec.Code)
	}
	var up struct {
		MediaID int64 `json:"mediaId"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &up); err != nil || up.MediaID == 0 {
		t.Fatalf("decode upload response: err=%v body=%s", err, rec.Body.String())
	}

	req = httptest.NewRequest("GET", "/api/media/"+fmt.Sprint(up.MediaID), nil)
	req.Header.Set("Authorization", "Bearer "+tok)
	rec = httptest.NewRecorder()
	a.mux.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("download 25MiB+1 = %d, want 200", rec.Code)
	}
	if gotCL := rec.Header().Get("Content-Length"); gotCL != strconv.Itoa(size) {
		t.Fatalf("Content-Length = %q, want %d", gotCL, size)
	}
	if rec.Body.Len() != size {
		t.Fatalf("body len = %d, want %d", rec.Body.Len(), size)
	}
}

func TestStorePragmasAndIndexes(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "wal_test.db")
	s, err := OpenStore(dbPath)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	defer s.Close()

	var journalMode string
	if err := s.db.QueryRow(`PRAGMA journal_mode;`).Scan(&journalMode); err != nil {
		t.Fatalf("query journal_mode: %v", err)
	}
	if strings.ToLower(journalMode) != "wal" {
		t.Fatalf("journal_mode = %q, want wal", journalMode)
	}

	var busyTimeout int
	if err := s.db.QueryRow(`PRAGMA busy_timeout;`).Scan(&busyTimeout); err != nil {
		t.Fatalf("query busy_timeout: %v", err)
	}
	if busyTimeout < 5000 {
		t.Fatalf("busy_timeout = %d, want >= 5000", busyTimeout)
	}

	for _, idx := range []string{"idx_messages_ts", "idx_media_created_at"} {
		var name string
		err := s.db.QueryRow(`SELECT name FROM sqlite_master WHERE type='index' AND name=?`, idx).Scan(&name)
		if err != nil || name != idx {
			t.Fatalf("missing index %s: err=%v name=%q", idx, err, name)
		}
	}

	// 验证 Cleanup DELETE 命中 idx_messages_ts 与 idx_media_created_at
	for _, tc := range []struct {
		query string
		index string
	}{
		{`EXPLAIN QUERY PLAN DELETE FROM messages WHERE ts < 1000`, "idx_messages_ts"},
		{`EXPLAIN QUERY PLAN DELETE FROM media WHERE created_at < 1000`, "idx_media_created_at"},
	} {
		rows, err := s.db.Query(tc.query)
		if err != nil {
			t.Fatalf("explain %q: %v", tc.query, err)
		}
		var details []string
		for rows.Next() {
			var id, parent, notused int
			var detail string
			if err := rows.Scan(&id, &parent, &notused, &detail); err == nil {
				details = append(details, detail)
			}
		}
		rows.Close()
		joined := strings.Join(details, " | ")
		if !strings.Contains(joined, tc.index) {
			t.Fatalf("query plan %q did not use %s: %s", tc.query, tc.index, joined)
		}
	}
}

func TestMessageByID(t *testing.T) {
	_, s := newTestApp(t)
	uid, _ := s.CreateUser("alice", "hash")
	did, _ := s.CreateDevice(uid, "pc", "tokhash")

	id1, err := s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"first"}`))
	if err != nil {
		t.Fatalf("InsertMessage 1: %v", err)
	}
	id2, err := s.InsertMessage(uid, did, "clip_text", []byte(`{"text":"second"}`))
	if err != nil {
		t.Fatalf("InsertMessage 2: %v", err)
	}

	m1, err := s.MessageByID(id1)
	if err != nil {
		t.Fatalf("MessageByID(%d): %v", id1, err)
	}
	if m1.Seq != id1 || m1.Type != "clip_text" || string(m1.Payload) != `{"text":"first"}` {
		t.Fatalf("unexpected m1: %+v", m1)
	}

	m2, err := s.MessageByID(id2)
	if err != nil || m2.Seq != id2 || string(m2.Payload) != `{"text":"second"}` {
		t.Fatalf("unexpected m2: %+v err=%v", m2, err)
	}

	if _, err := s.MessageByID(999999); err != sql.ErrNoRows {
		t.Fatalf("missing MessageByID err = %v, want sql.ErrNoRows", err)
	}
}

func TestWSBroadcastUsesMessageByID(t *testing.T) {
	a, s := newTestApp(t)
	_, tokPC := registerToken(t, a, "alice", "pc")
	loginRec := doJSON(t, a, "POST", "/api/auth/login",
		`{"username":"alice","password":"secret123","deviceName":"phone"}`, "")
	if loginRec.Code != http.StatusOK {
		t.Fatalf("login phone = %d %s", loginRec.Code, loginRec.Body.String())
	}
	var loginResp struct {
		Token string `json:"token"`
	}
	if err := json.Unmarshal(loginRec.Body.Bytes(), &loginResp); err != nil || loginResp.Token == "" {
		t.Fatalf("unmarshal login phone: err=%v body=%s", err, loginRec.Body.String())
	}
	tokPhone := loginResp.Token

	srv := httptest.NewServer(a.mux)
	defer srv.Close()
	wsBase := "ws" + strings.TrimPrefix(srv.URL, "http") + "/ws?token="

	connPC, _, err := websocket.DefaultDialer.Dial(wsBase+tokPC, nil)
	if err != nil {
		t.Fatalf("dial pc: %v", err)
	}
	defer connPC.Close()
	connPhone, _, err := websocket.DefaultDialer.Dial(wsBase+tokPhone, nil)
	if err != nil {
		t.Fatalf("dial phone: %v", err)
	}
	defer connPhone.Close()

	// 先写入一条历史，确保广播取到的是新消息而不是旧记录
	uid, _ := s.GetUserByUsername("alice")
	if _, err := s.InsertMessage(uid.ID, 1, "clip_text", []byte(`{"text":"older"}`)); err != nil {
		t.Fatalf("seed older message: %v", err)
	}

	msg := `{"type":"clip_text","payload":{"text":"latest-via-ws"}}`
	if err := connPC.WriteMessage(websocket.TextMessage, []byte(msg)); err != nil {
		t.Fatalf("write ws: %v", err)
	}

	connPhone.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, got, err := connPhone.ReadMessage()
	if err != nil {
		t.Fatalf("read ws: %v", err)
	}
	var env struct {
		Type string `json:"type"`
		Seq  int64  `json:"seq"`
	}
	if err := json.Unmarshal(got, &env); err != nil {
		t.Fatalf("unmarshal broadcast: %v raw=%s", err, string(got))
	}
	if env.Type != "signal" || env.Seq <= 0 {
		t.Fatalf("unexpected broadcast signal: %+v", env)
	}
	msgs, err := s.MessagesSince(uid.ID, 0)
	if err != nil || len(msgs) != 2 || !strings.Contains(string(msgs[1].Payload), "latest-via-ws") {
		t.Fatalf("expected latest message in MessagesSince, got %+v err=%v", msgs, err)
	}
}

func TestCleanupSoftDeleteNoDeadlockSingleConn(t *testing.T) {
	_, s := newTestApp(t)
	uid, _ := s.CreateUser("alice", "hash")
	did, _ := s.CreateDevice(uid, "pc", "tokhash")

	imgTarget := []byte{0x89, 0x50, 0x4E, 0x47, 0x01, 0x02, 0x03}
	imgKeep := []byte{0x89, 0x50, 0x4E, 0x47, 0x09, 0x08, 0x07}
	mTarget, err := s.InsertMedia(uid, imgTarget)
	if err != nil {
		t.Fatalf("InsertMedia target: %v", err)
	}
	mKeep, err := s.InsertMedia(uid, imgKeep)
	if err != nil {
		t.Fatalf("InsertMedia keep: %v", err)
	}
	if _, err := s.InsertMessage(uid, did, "clip_image", []byte(fmt.Sprintf(`{"mediaId":%d}`, mTarget))); err != nil {
		t.Fatalf("InsertMessage target: %v", err)
	}
	if _, err := s.InsertMessage(uid, did, "clip_image", []byte(fmt.Sprintf(`{"mediaId":%d}`, mKeep))); err != nil {
		t.Fatalf("InsertMessage keep: %v", err)
	}
	targetHash := sha256Hex(string(imgTarget))
	if _, err := s.InsertMessage(uid, did, "delete", []byte(fmt.Sprintf(`{"hash":"%s"}`, targetHash))); err != nil {
		t.Fatalf("InsertMessage delete marker: %v", err)
	}

	type res struct {
		n   int
		err error
	}
	ch := make(chan res, 1)
	go func() {
		n, err := s.Cleanup(uid, 0)
		ch <- res{n: n, err: err}
	}()

	select {
	case r := <-ch:
		if r.err != nil {
			t.Fatalf("Cleanup err: %v", r.err)
		}
		if r.n != 1 {
			t.Fatalf("Cleanup deleted = %d, want 1", r.n)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Cleanup deadlocked under SetMaxOpenConns(1)")
	}

	msgs, err := s.MessagesSince(uid, 0)
	if err != nil {
		t.Fatalf("MessagesSince: %v", err)
	}
	if len(msgs) != 2 || !strings.Contains(string(msgs[0].Payload), fmt.Sprintf(`%d`, mKeep)) {
		t.Fatalf("expected keep image + delete marker to remain, got %+v", msgs)
	}
}
