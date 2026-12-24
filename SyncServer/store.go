package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

var ErrUsernameTaken = errors.New("username taken")

type Store struct{ db *sql.DB }

type User struct {
	ID           int64
	Username     string
	PasswordHash string
}

type Device struct {
	ID        int64
	UserID    int64
	Name      string
	TokenHash string
	LastSeen  int64
}

type Message struct {
	Type           string  `json:"type"`
	OriginDeviceID int64   `json:"originDeviceId"`
	Seq            int64   `json:"seq"`
	Ts             int64   `json:"ts"`
	Payload        Payload `json:"payload"`
}

// Payload 兼容 TEXT/BLOB 存储的 payload 字节：modernc 驱动对 TEXT 列返回 string、
// BLOB 返回 []byte，直接 Scan 到 json.RawMessage 会因 TEXT 报 unsupported Scan（整个 history 500）。
// 自定义 Scanner + 原样 Marshal/Unmarshal（非法 JSON 由 json.RawMessage 语义兜底）。
type Payload []byte

func (p *Payload) Scan(v any) error {
	switch x := v.(type) {
	case []byte:
		*p = append((*p)[:0], x...)
	case string:
		*p = []byte(x)
	case nil:
		*p = nil
	default:
		return fmt.Errorf("payload: unsupported Scan type %T", v)
	}
	return nil
}

func (p Payload) MarshalJSON() ([]byte, error) {
	if len(p) == 0 {
		return []byte("{}"), nil
	}
	// 非法 JSON payload 输出 null（而不是让整个 history 编码失败）：单条坏数据不拖垮全量同步
	if json.Valid(p) {
		return p, nil
	}
	return []byte("null"), nil
}

func (p *Payload) UnmarshalJSON(b []byte) error {
	*p = append((*p)[:0], b...)
	return nil
}

func OpenStore(path string) (*Store, error) {
	db, err := sql.Open("sqlite", path)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if _, err := db.Exec(`PRAGMA journal_mode=WAL; PRAGMA busy_timeout=5000;`); err != nil {
		db.Close()
		return nil, err
	}
	s := &Store{db: db}
	if err := s.migrate(); err != nil {
		db.Close()
		return nil, err
	}
	return s, nil
}

func (s *Store) Close() error { return s.db.Close() }

func (s *Store) migrate() error {
	_, err := s.db.Exec(`
CREATE TABLE IF NOT EXISTS users (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	username TEXT NOT NULL UNIQUE,
	password_hash TEXT NOT NULL,
	created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS devices (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	user_id INTEGER NOT NULL REFERENCES users(id),
	name TEXT NOT NULL,
	token_hash TEXT NOT NULL UNIQUE,
	last_seen INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS messages (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	user_id INTEGER NOT NULL REFERENCES users(id),
	origin_device_id INTEGER NOT NULL,
	type TEXT NOT NULL,
	seq INTEGER NOT NULL,
	ts INTEGER NOT NULL,
	payload BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS media (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	user_id INTEGER NOT NULL REFERENCES users(id),
	data BLOB NOT NULL,
	created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_messages_user_ts ON messages(user_id, ts);
CREATE INDEX IF NOT EXISTS idx_messages_user_seq ON messages(user_id, seq);
CREATE INDEX IF NOT EXISTS idx_messages_ts ON messages(ts);
CREATE INDEX IF NOT EXISTS idx_media_user ON media(user_id, created_at);
CREATE INDEX IF NOT EXISTS idx_media_created_at ON media(created_at);`)
	if err != nil {
		return err
	}
	if err := addColumn(s.db, "messages", "hash", "TEXT"); err != nil {
		return err
	}
	if err := addColumn(s.db, "media", "hash", "TEXT"); err != nil {
		return err
	}
	_, err = s.db.Exec(`
CREATE TABLE IF NOT EXISTS pins (
	user_id INTEGER NOT NULL,
	hash TEXT NOT NULL,
	pinned INTEGER NOT NULL DEFAULT 0,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY (user_id, hash)
);`)
	return err
}

// addColumn 检查列是否存在，不存在才 ALTER TABLE（迁移幂等）。
func addColumn(db *sql.DB, table, col, decl string) error {
	rows, err := db.Query(`PRAGMA table_info(` + table + `)`)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var cid int
		var name, ctype string
		var notnull int
		var dflt sql.NullString
		var pk int
		if err := rows.Scan(&cid, &name, &ctype, &notnull, &dflt, &pk); err != nil {
			return err
		}
		if name == col {
			return nil
		}
	}
	_, err = db.Exec(`ALTER TABLE ` + table + ` ADD COLUMN ` + col + ` ` + decl)
	return err
}

func (s *Store) CreateUser(username, passwordHash string) (int64, error) {
	res, err := s.db.Exec(`INSERT INTO users(username, password_hash, created_at) VALUES(?, ?, ?)`,
		username, passwordHash, time.Now().UnixMilli())
	if err != nil {
		if strings.Contains(err.Error(), "UNIQUE") {
			return 0, ErrUsernameTaken
		}
		return 0, err
	}
	return res.LastInsertId()
}

func (s *Store) GetUserByUsername(username string) (User, error) {
	var u User
	err := s.db.QueryRow(`SELECT id, username, password_hash FROM users WHERE username = ?`, username).
		Scan(&u.ID, &u.Username, &u.PasswordHash)
	return u, err
}

func (s *Store) CreateDevice(userID int64, name, tokenHash string) (int64, error) {
	res, err := s.db.Exec(`INSERT INTO devices(user_id, name, token_hash, last_seen) VALUES(?, ?, ?, ?)`,
		userID, name, tokenHash, time.Now().UnixMilli())
	if err != nil {
		return 0, err
	}
	return res.LastInsertId()
}

func (s *Store) GetDeviceByToken(tokenHash string) (Device, error) {
	var d Device
	err := s.db.QueryRow(`SELECT id, user_id, name, token_hash, last_seen FROM devices WHERE token_hash = ?`, tokenHash).
		Scan(&d.ID, &d.UserID, &d.Name, &d.TokenHash, &d.LastSeen)
	return d, err
}

func (s *Store) ListDevices(userID int64) ([]Device, error) {
	rows, err := s.db.Query(`SELECT id, user_id, name, token_hash, last_seen FROM devices WHERE user_id = ?`, userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]Device, 0)
	for rows.Next() {
		var d Device
		if err := rows.Scan(&d.ID, &d.UserID, &d.Name, &d.TokenHash, &d.LastSeen); err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

func (s *Store) DeleteDevice(userID, deviceID int64) error {
	_, err := s.db.Exec(`DELETE FROM devices WHERE id = ? AND user_id = ?`, deviceID, userID)
	return err
}

func (s *Store) TouchDevice(deviceID int64) error {
	_, err := s.db.Exec(`UPDATE devices SET last_seen = ? WHERE id = ?`, time.Now().UnixMilli(), deviceID)
	return err
}

func (s *Store) InsertMessage(userID, originDeviceID int64, msgType string, payload []byte) (int64, error) {
	seq, err := s.nextSeq(userID)
	if err != nil {
		return 0, err
	}
	// hash 列：内容消息存内容哈希，delete/pin 存 payload 中的内容哈希（供 cleanup 标记匹配），其余为 NULL
	var hash any
	switch msgType {
	case "clip_text":
		var p struct {
			Text string `json:"text"`
		}
		if json.Unmarshal(payload, &p) == nil && p.Text != "" {
			hash = sha256Hex("text\x00" + p.Text)
		}
	case "clip_image", "clip_file":
		var p struct {
			MediaID int64 `json:"mediaId"`
		}
		if json.Unmarshal(payload, &p) == nil && p.MediaID > 0 {
			if h, ok := s.MediaHash(userID, p.MediaID); ok {
				hash = h
			}
		}
	case "clip_files":
		// 多文件组：整组哈希由 payload.groupHash 携带；统一小写 hex 写入 messages.hash，
		// 与 delete/pin 的小写 hash 在 SQLite 默认 BINARY 排序规则下才能匹配。
		var p struct {
			GroupHash string `json:"groupHash"`
		}
		if json.Unmarshal(payload, &p) == nil && p.GroupHash != "" {
			hash = strings.ToLower(p.GroupHash)
		}
	case "delete", "pin":
		var p struct {
			Hash string `json:"hash"`
		}
		if json.Unmarshal(payload, &p) == nil && p.Hash != "" {
			hash = strings.ToLower(p.Hash)
		}
	}
	res, err := s.db.Exec(`INSERT INTO messages(user_id, origin_device_id, type, seq, ts, payload, hash) VALUES(?, ?, ?, ?, ?, ?, ?)`,
		userID, originDeviceID, msgType, seq, time.Now().UnixMilli(), payload, hash)
	if err != nil {
		return 0, err
	}
	return res.LastInsertId()
}

// MessageByID 按主键 O(1) 读取单条消息，避免写入后全量拉取历史。
func (s *Store) MessageByID(id int64) (Message, error) {
	var m Message
	err := s.db.QueryRow(`SELECT type, origin_device_id, seq, ts, payload FROM messages WHERE id = ?`, id).
		Scan(&m.Type, &m.OriginDeviceID, &m.Seq, &m.Ts, &m.Payload)
	return m, err
}

func (s *Store) nextSeq(userID int64) (int64, error) {
	var seq int64
	err := s.db.QueryRow(`SELECT COALESCE(MAX(seq), 0) + 1 FROM messages WHERE user_id = ?`, userID).Scan(&seq)
	return seq, err
}

// MessagesSince 返回该用户 seq > since 的消息（since 即客户端持久化的 SyncLastSeq，按 seq 增量，
// 与控制消息/内容消息统一排序；旧实现按 ts 过滤导致客户端传 seq 恒真、每次都拉全量历史——慢网下超时丢同步）。
func (s *Store) MessagesSince(userID int64, since int64) ([]Message, error) {
	rows, err := s.db.Query(`SELECT type, origin_device_id, seq, ts, payload FROM messages WHERE user_id = ? AND seq > ? ORDER BY seq`, userID, since)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]Message, 0)
	for rows.Next() {
		var m Message
		if err := rows.Scan(&m.Type, &m.OriginDeviceID, &m.Seq, &m.Ts, &m.Payload); err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

func (s *Store) InsertMedia(userID int64, data []byte) (int64, error) {
	res, err := s.db.Exec(`INSERT INTO media(user_id, data, hash, created_at) VALUES(?, ?, ?, ?)`,
		userID, data, sha256Hex(string(data)), time.Now().UnixMilli())
	if err != nil {
		return 0, err
	}
	return res.LastInsertId()
}

// MediaHash 返回指定 media 的内容哈希（clip_image/clip_file 入库时复用）。
func (s *Store) MediaHash(userID, mediaID int64) (string, bool) {
	var h sql.NullString
	if err := s.db.QueryRow(`SELECT hash FROM media WHERE id = ? AND user_id = ?`, mediaID, userID).Scan(&h); err != nil || !h.Valid {
		return "", false
	}
	return h.String, true
}

// UpsertPin 置顶/取消置顶（幂等，按 user_id+hash 维度）。
func (s *Store) UpsertPin(userID int64, hash string, pinned bool) error {
	hash = strings.ToLower(hash)
	_, err := s.db.Exec(`INSERT INTO pins(user_id, hash, pinned, updated_at) VALUES(?, ?, ?, ?)
		ON CONFLICT(user_id, hash) DO UPDATE SET pinned = excluded.pinned, updated_at = excluded.updated_at`,
		userID, hash, pinned, time.Now().UnixMilli())
	return err
}

// DeletePin 彻底删除置顶条目时移除其置顶标记（软删除，内容由 cleanup 清除）。
func (s *Store) DeletePin(userID int64, hash string) error {
	_, err := s.db.Exec(`DELETE FROM pins WHERE user_id = ? AND hash = ?`, userID, strings.ToLower(hash))
	return err
}

func (s *Store) GetMedia(userID, mediaID int64) ([]byte, error) {
	var data []byte
	err := s.db.QueryRow(`SELECT data FROM media WHERE id = ? AND user_id = ?`, mediaID, userID).Scan(&data)
	return data, err
}

// AllUserIDs 返回有数据的用户列表（cleanup 按用户遍历，严格用户隔离）。
func (s *Store) AllUserIDs() ([]int64, error) {
	rows, err := s.db.Query(`SELECT DISTINCT user_id FROM messages UNION SELECT DISTINCT user_id FROM media`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []int64
	for rows.Next() {
		var id int64
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}

// Cleanup 软删除：删除该用户被 delete/clear 标记的内容消息（置顶除外）、超期消息、无引用超期 media。
// 所有 SQL 均带 user_id，严格用户隔离；置顶内容（pins.pinned=1）永不清理。
func (s *Store) Cleanup(userID, olderThan int64) (int, error) {
	// 1) 被 delete 记录标记的内容消息（delete 记录的 hash 存于 messages.hash 列）
	res, err := s.db.Exec(`DELETE FROM messages WHERE user_id = ? AND type IN ('clip_text','clip_image','clip_file','clip_files')
		AND hash IN (SELECT hash FROM messages WHERE user_id = ? AND type = 'delete')`, userID, userID)
	if err != nil {
		return 0, err
	}
	n, _ := res.RowsAffected()

	// 2) 最近一次 clear 时间点之前的非置顶内容消息
	res, err = s.db.Exec(`DELETE FROM messages WHERE user_id = ? AND type IN ('clip_text','clip_image','clip_file','clip_files')
		AND ts <= (SELECT COALESCE(MAX(ts), 0) FROM messages WHERE user_id = ? AND type = 'clear')
		AND (hash IS NULL OR hash NOT IN (SELECT hash FROM pins WHERE user_id = ? AND pinned = 1))`, userID, userID, userID)
	if err != nil {
		return 0, err
	}
	m, _ := res.RowsAffected()
	n += m

	// 3) 超期消息兜底（delete/pin/clear 控制消息与超期内容；置顶内容保留）
	res, err = s.db.Exec(`DELETE FROM messages WHERE user_id = ? AND ts < ?
		AND (hash IS NULL OR hash NOT IN (SELECT hash FROM pins WHERE user_id = ? AND pinned = 1))`, userID, olderThan, userID)
	if err != nil {
		return 0, err
	}
	k, _ := res.RowsAffected()
	n += k

	// 4) 无引用且超期的 media（被现存 clip_image/clip_file/clip_files 消息引用的保留；内容消息已删则引用消失）
	// clip_files 的 mediaId 位于 payload.items[].mediaId；json_each 只展开对象数组元素：
	// items 为非数组或含非对象标量时跳过该条，避免异常 payload 让整轮 media 回收报 malformed JSON。
	// CTE 一次性汇总仍存活的引用 ID（排除 NULL），避免每个超期 media 行重复扫描全部 messages。
	res, err = s.db.Exec(`WITH referenced_media(id) AS (
		SELECT DISTINCT CAST(json_extract(m.payload, '$.mediaId') AS INTEGER)
		FROM messages m
		WHERE m.user_id = ? AND m.type IN ('clip_image', 'clip_file')
			AND json_valid(m.payload) AND json_type(m.payload) = 'object'
		UNION
		SELECT DISTINCT CAST(json_extract(j.value, '$.mediaId') AS INTEGER)
		FROM messages m, json_each(
			CASE WHEN m.type = 'clip_files' THEN
				CASE WHEN json_valid(m.payload) THEN
					CASE WHEN json_type(m.payload) = 'object' THEN
						CASE WHEN json_type(m.payload, '$.items') = 'array' THEN m.payload ELSE '{}' END
					ELSE '{}' END
				ELSE '{}' END
			ELSE '{}' END, '$.items') j
		WHERE m.user_id = ? AND m.type = 'clip_files' AND j.type = 'object')
		DELETE FROM media WHERE user_id = ? AND created_at < ?
			AND id NOT IN (SELECT id FROM referenced_media WHERE id IS NOT NULL)`, userID, userID, userID, olderThan)
	if err != nil {
		return 0, err
	}
	l, _ := res.RowsAffected()
	return int(n + l), nil
}
