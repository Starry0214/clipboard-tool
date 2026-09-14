package main

import (
	"encoding/json"
	"io"
	"log"
	"net/http"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const (
	wsWriteWait  = 10 * time.Second
	wsPongWait   = 60 * time.Second
	wsPingPeriod = 30 * time.Second
)

var upgrader = websocket.Upgrader{
	ReadBufferSize:  4096,
	WriteBufferSize: 4096,
}

type Hub struct {
	mu    sync.Mutex
	conns map[int64]map[*conn]bool
}

type conn struct {
	userID   int64
	deviceID int64
	ws       *websocket.Conn
	send     chan []byte
}

func newHub() *Hub { return &Hub{conns: make(map[int64]map[*conn]bool)} }

func (h *Hub) register(c *conn) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.conns[c.userID] == nil {
		h.conns[c.userID] = make(map[*conn]bool)
	}
	h.conns[c.userID][c] = true
}

func (h *Hub) unregister(c *conn) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if set := h.conns[c.userID]; set != nil {
		delete(set, c)
		if len(set) == 0 {
			delete(h.conns, c.userID)
		}
	}
}

func (h *Hub) broadcast(userID int64, originDeviceID int64, msg []byte) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for c := range h.conns[userID] {
		if c.deviceID == originDeviceID {
			continue
		}
		select {
		case c.send <- msg:
		default:
			close(c.send)
			delete(h.conns[userID], c)
		}
	}
}

// broadcastAll 广播给该用户所有 WS 连接（含发送方自己）：signal 只是"有新数据"通知不含内容，
// 多发给自己无害且必要——同一台机器可能跑多个实例（开发期 dev exe + 安装版并存），按 deviceID
// 排除会把 signal 从所有实例全部漏掉；seq 游标与哈希去重天然幂等。（2026-09-14 E2E 实测踩中）
func (h *Hub) broadcastAll(userID int64, msg []byte) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for c := range h.conns[userID] {
		select {
		case c.send <- msg:
		default:
			close(c.send)
			delete(h.conns[userID], c)
		}
	}
}

type wsIncoming struct {
	Type    string          `json:"type"`
	Payload json.RawMessage `json:"payload"`
}

// saveAndSignal 消息落库 + 特殊类型（pin/delete）前置处理 + WS 只广播 {type:"signal",seq} 通知。
// 「WS 仅做新数据信号，不传数据」定稿（2026-09-14）：接收端收到 signal 后走 HTTP /api/history
// 增量拉取真实内容——慢媒体下载不再占用推送通道，也不把后续消息堵在串行应用里；
// 发送端改走 HTTP POST /api/message（见 message.go），彻底摆脱「WS 未连接发不出」。
// 返回落库后的 seq；任何一步失败返回 error（调用方决定回 HTTP 错误还是断开 WS）。
func (a *app) saveAndSignal(userID, originDeviceID int64, in wsIncoming) (int64, error) {
	switch in.Type {
	case "pin":
		var p struct {
			Hash   string `json:"hash"`
			Pinned bool   `json:"pinned"`
		}
		if json.Unmarshal(in.Payload, &p) == nil && p.Hash != "" {
			if err := a.store.UpsertPin(userID, p.Hash, p.Pinned); err != nil {
				log.Printf("upsert pin: %v", err)
			}
		}
	case "delete":
		// 彻底删除：清除该 hash 的置顶标记（内容消息与 media 由 cleanup 按标记清除）
		var p struct {
			Hash string `json:"hash"`
		}
		if json.Unmarshal(in.Payload, &p) == nil && p.Hash != "" {
			if err := a.store.DeletePin(userID, p.Hash); err != nil {
				log.Printf("delete pin: %v", err)
			}
		}
	}
	seq, err := a.store.InsertMessage(userID, originDeviceID, in.Type, in.Payload)
	if err != nil {
		return 0, err
	}
	out, _ := json.Marshal(map[string]any{"type": "signal", "seq": seq})
	a.hub.broadcastAll(userID, out)
	return seq, nil
}

// handlePostMessage：内容/标记消息的 HTTP 发送通道（POST /api/message，body 同 WS 信封
// {type,payload}）。与 WS 上行完全同一落库+广播逻辑；老客户端继续走 WS 上行不受影响。
func (a *app) handlePostMessage(w http.ResponseWriter, r *http.Request) {
	dev := deviceFrom(r)
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil {
		writeError(w, http.StatusBadRequest, "read body")
		return
	}
	var in wsIncoming
	if err := json.Unmarshal(body, &in); err != nil || in.Type == "" {
		writeError(w, http.StatusBadRequest, "invalid envelope")
		return
	}
	seq, err := a.saveAndSignal(dev.UserID, dev.ID, in)
	if err != nil {
		log.Printf("post message: user=%d type=%s: %v", dev.UserID, in.Type, err)
		writeError(w, http.StatusInternalServerError, "internal")
		return
	}
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(map[string]int64{"seq": seq})
}

func (a *app) handleWS(w http.ResponseWriter, r *http.Request) {
	raw := r.URL.Query().Get("token")
	if raw == "" {
		writeError(w, http.StatusUnauthorized, "missing token")
		return
	}
	dev, err := a.store.GetDeviceByToken(sha256Hex(raw))
	if err != nil {
		writeError(w, http.StatusUnauthorized, "invalid token")
		return
	}
	ws, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	c := &conn{userID: dev.UserID, deviceID: dev.ID, ws: ws, send: make(chan []byte, 64)}
	a.hub.register(c)
	a.store.TouchDevice(dev.ID)
	go c.writeLoop()
	c.readLoop(a)
}

func (c *conn) readLoop(a *app) {
	defer func() {
		a.hub.unregister(c)
		c.ws.Close()
	}()
	c.ws.SetReadLimit(1 << 20)
	c.ws.SetReadDeadline(time.Now().Add(wsPongWait))
	c.ws.SetPongHandler(func(string) error {
		return c.ws.SetReadDeadline(time.Now().Add(wsPongWait))
	})
	for {
		_, data, err := c.ws.ReadMessage()
		if err != nil {
			return
		}
		var in wsIncoming
		if err := json.Unmarshal(data, &in); err != nil || in.Type == "" {
			continue
		}
		// 落库+signal 广播与 HTTP POST /api/message 共用同一逻辑（见 saveAndSignal）
		if _, err := a.saveAndSignal(c.userID, c.deviceID, in); err != nil {
			log.Printf("insert message: %v", err)
			continue
		}
	}
}

func (c *conn) writeLoop() {
	ticker := time.NewTicker(wsPingPeriod)
	defer func() {
		ticker.Stop()
		c.ws.Close()
	}()
	for {
		select {
		case msg, ok := <-c.send:
			c.ws.SetWriteDeadline(time.Now().Add(wsWriteWait))
			if !ok {
				c.ws.WriteMessage(websocket.CloseMessage, []byte{})
				return
			}
			if err := c.ws.WriteMessage(websocket.TextMessage, msg); err != nil {
				return
			}
		case <-ticker.C:
			c.ws.SetWriteDeadline(time.Now().Add(wsWriteWait))
			if err := c.ws.WriteMessage(websocket.PingMessage, nil); err != nil {
				return
			}
		}
	}
}
