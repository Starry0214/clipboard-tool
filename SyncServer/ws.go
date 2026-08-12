package main

import (
	"encoding/json"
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

type wsIncoming struct {
	Type    string          `json:"type"`
	Payload json.RawMessage `json:"payload"`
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
		// 特殊消息处理（软删除策略：不立即物理删除内容，只落标记；真正清除由 cleanup 执行）
		switch in.Type {
		case "pin":
			var p struct {
				Hash   string `json:"hash"`
				Pinned bool   `json:"pinned"`
			}
			if json.Unmarshal(in.Payload, &p) == nil && p.Hash != "" {
				if err := a.store.UpsertPin(c.userID, p.Hash, p.Pinned); err != nil {
					log.Printf("upsert pin: %v", err)
				}
			}
		case "delete":
			// 彻底删除：清除该 hash 的置顶标记（内容消息与 media 由 cleanup 按标记清除）
			var p struct {
				Hash string `json:"hash"`
			}
			if json.Unmarshal(in.Payload, &p) == nil && p.Hash != "" {
				if err := a.store.DeletePin(c.userID, p.Hash); err != nil {
					log.Printf("delete pin: %v", err)
				}
			}
		}
		if _, err := a.store.InsertMessage(c.userID, c.deviceID, in.Type, in.Payload); err != nil {
			log.Printf("insert message: %v", err)
			continue
		}
		msgs, err := a.store.MessagesSince(c.userID, 0)
		if err != nil || len(msgs) == 0 {
			continue
		}
		last := msgs[len(msgs)-1]
		out, _ := json.Marshal(map[string]any{
			"type":           last.Type,
			"originDeviceId": last.OriginDeviceID,
			"seq":            last.Seq,
			"ts":             last.Ts,
			"payload":        json.RawMessage(last.Payload),
		})
		a.hub.broadcast(c.userID, c.deviceID, out)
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
