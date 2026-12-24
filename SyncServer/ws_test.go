package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func wsURL(t *testing.T, ts *httptest.Server, token string) string {
	t.Helper()
	return "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws?token=" + token
}

func dialWS(t *testing.T, url string) *websocket.Conn {
	t.Helper()
	c, _, err := websocket.DefaultDialer.Dial(url, nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

func readMessage(t *testing.T, c *websocket.Conn) map[string]any {
	t.Helper()
	_, data, err := c.ReadMessage()
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	var m map[string]any
	if err := json.Unmarshal(data, &m); err != nil {
		t.Fatalf("unmarshal %s: %v", data, err)
	}
	return m
}

func TestWSForwardWithinAccount(t *testing.T) {
	a, _ := newTestApp(t)
	ts := httptest.NewServer(a.mux)
	t.Cleanup(ts.Close)

	didA, tokA := registerToken(t, a, "alice", "phone")
	rec := doJSON(t, a, "POST", "/api/auth/login", `{"username":"alice","password":"secret123","deviceName":"pc"}`, "")
	if rec.Code != http.StatusOK {
		t.Fatalf("login = %d %s", rec.Code, rec.Body.String())
	}
	var reg struct {
		Token string `json:"token"`
	}
	json.Unmarshal(rec.Body.Bytes(), &reg)
	tokB := reg.Token

	connA := dialWS(t, wsURL(t, ts, tokA))
	connB := dialWS(t, wsURL(t, ts, tokB))

	if err := connA.WriteMessage(websocket.TextMessage, []byte(`{"type":"clip_text","payload":{"text":"hello 世界"}}`)); err != nil {
		t.Fatalf("write A: %v", err)
	}
	// 「WS 仅信号」定稿（2026-09-14）：推送只带 type=signal+seq，真实内容经 HTTP /api/history 拉取
	m := readMessage(t, connB)
	if m["type"] != "signal" {
		t.Fatalf("B received = %v, want signal", m)
	}
	seq, _ := m["seq"].(float64)
	if seq <= 0 {
		t.Fatalf("signal seq = %v", m["seq"])
	}
	hr := doJSON(t, a, "GET", "/api/history?since=0", "", tokB)
	if hr.Code != http.StatusOK {
		t.Fatalf("history = %d %s", hr.Code, hr.Body.String())
	}
	var hist struct {
		Messages []struct {
			Type           string         `json:"type"`
			OriginDeviceID int64          `json:"originDeviceId"`
			Seq            int64          `json:"seq"`
			Payload        map[string]any `json:"payload"`
		} `json:"messages"`
	}
	if err := json.Unmarshal(hr.Body.Bytes(), &hist); err != nil {
		t.Fatalf("history json: %v", err)
	}
	if len(hist.Messages) != 1 || hist.Messages[0].Type != "clip_text" ||
		hist.Messages[0].OriginDeviceID != didA || hist.Messages[0].Seq != int64(seq) ||
		hist.Messages[0].Payload["text"] != "hello 世界" {
		t.Fatalf("history pull = %+v", hist.Messages)
	}
	// signal 广播给该用户全部连接（含发送方，2026-09-14 E2E 定稿）：本机多实例并存时按设备排除会全员漏收；
	// 发送方自己的 seq 已被自身拉取路径消费过，游标天然幂等。
	connA.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	if _, data, err := connA.ReadMessage(); err != nil || len(data) == 0 {
		t.Fatalf("source device should also receive signal: %v", err)
	}
}

func TestPostMessageChannel(t *testing.T) {
	// HTTP 发送通道：落库 + WS signal 与 WS 上行完全等价；老客户端不受影响
	a, _ := newTestApp(t)
	ts := httptest.NewServer(a.mux)
	t.Cleanup(ts.Close)

	_, tokA := registerToken(t, a, "alice", "phone")
	rec := doJSON(t, a, "POST", "/api/auth/login", `{"username":"alice","password":"secret123","deviceName":"pc"}`, "")
	var reg struct {
		Token string `json:"token"`
	}
	json.Unmarshal(rec.Body.Bytes(), &reg)
	tokB := reg.Token

	connB := dialWS(t, wsURL(t, ts, tokB))
	pr := doJSON(t, a, "POST", "/api/message", `{"type":"clip_text","payload":{"text":"via http"}}`, tokA)
	if pr.Code != http.StatusOK {
		t.Fatalf("post message = %d %s", pr.Code, pr.Body.String())
	}
	var pres struct {
		Seq int64 `json:"seq"`
	}
	json.Unmarshal(pr.Body.Bytes(), &pres)
	if pres.Seq <= 0 {
		t.Fatalf("post seq = %v", pr.Body.String())
	}
	m := readMessage(t, connB)
	if m["type"] != "signal" || m["seq"].(float64) != float64(pres.Seq) {
		t.Fatalf("B signal = %v", m)
	}
	hr := doJSON(t, a, "GET", "/api/history?since=0", "", tokB)
	if !strings.Contains(hr.Body.String(), "via http") {
		t.Fatalf("history missing posted content: %s", hr.Body.String())
	}
	// pin 前置处理同样生效（HTTP 通道）：直接查 pins 表验证
	pinr := doJSON(t, a, "POST", "/api/message", `{"type":"pin","payload":{"hash":"abcd0123","pinned":true}}`, tokA)
	if pinr.Code != http.StatusOK {
		t.Fatalf("post pin = %d %s", pinr.Code, pinr.Body.String())
	}
	var pinned int
	if err := a.store.db.QueryRow(`SELECT COUNT(*) FROM pins WHERE hash = 'abcd0123' AND pinned = 1`).Scan(&pinned); err != nil || pinned != 1 {
		t.Fatalf("pin via http channel not upserted: %v pinned=%d", err, pinned)
	}
}

func TestWSIsolationAcrossAccounts(t *testing.T) {
	a, _ := newTestApp(t)
	ts := httptest.NewServer(a.mux)
	t.Cleanup(ts.Close)

	_, tokA := registerToken(t, a, "alice", "phone")
	_, tokB := registerToken(t, a, "bobby", "phone")

	connA := dialWS(t, wsURL(t, ts, tokA))
	connB := dialWS(t, wsURL(t, ts, tokB))

	_ = connA.WriteMessage(websocket.TextMessage, []byte(`{"type":"clip_text","payload":{"text":"secret"}}`))
	connB.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	if _, _, err := connB.ReadMessage(); err == nil {
		t.Fatal("cross-account message leaked")
	}
}

func TestWSRequiresToken(t *testing.T) {
	a, _ := newTestApp(t)
	ts := httptest.NewServer(a.mux)
	t.Cleanup(ts.Close)
	if _, _, err := websocket.DefaultDialer.Dial(wsURL(t, ts, "bad-token"), nil); err == nil {
		t.Fatal("dial with bad token should fail")
	}
}
