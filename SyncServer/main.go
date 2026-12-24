package main

import (
	"encoding/json"
	"flag"
	"log"
	"net/http"
)

type app struct {
	mux   *http.ServeMux
	store *Store
	hub   *Hub
}

func NewApp(s *Store) *app {
	a := &app{mux: http.NewServeMux(), store: s, hub: newHub()}
	a.mux.HandleFunc("GET /api/health", func(w http.ResponseWriter, r *http.Request) {
		json.NewEncoder(w).Encode(map[string]bool{"ok": true})
	})
	a.mux.HandleFunc("POST /api/auth/register", a.handleRegister)
	a.mux.HandleFunc("POST /api/auth/login", a.handleLogin)
	a.mux.HandleFunc("GET /api/devices", a.requireAuth(a.handleListDevices))
	a.mux.HandleFunc("DELETE /api/devices/{id}", a.requireAuth(a.handleDeleteDevice))
	a.mux.HandleFunc("POST /api/media", a.requireAuth(a.handleMediaUpload))
	a.mux.HandleFunc("GET /api/media/{id}", a.requireAuth(a.handleMediaDownload))
	a.mux.HandleFunc("GET /api/history", a.requireAuth(a.handleHistory))
	a.mux.HandleFunc("POST /api/message", a.requireAuth(a.handlePostMessage))
	a.mux.HandleFunc("GET /ws", a.handleWS)
	return a
}

func main() {
	addr := flag.String("addr", "127.0.0.1:8082", "listen address")
	dbPath := flag.String("db", "sync.db", "sqlite database path")
	flag.Parse()
	store, err := OpenStore(*dbPath)
	if err != nil {
		log.Fatal(err)
	}
	defer store.Close()
	stop := make(chan struct{})
	defer close(stop)
	startCleanup(store, stop)
	log.Printf("sync server listening on %s (db=%s)", *addr, *dbPath)
	if err := http.ListenAndServe(*addr, NewApp(store).mux); err != nil {
		log.Fatal(err)
	}
}
