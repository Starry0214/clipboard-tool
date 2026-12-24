package main

import (
	"encoding/json"
	"log"
	"net/http"
	"strconv"
)

func (a *app) handleHistory(w http.ResponseWriter, r *http.Request) {
	dev := deviceFrom(r)
	since, _ := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
	msgs, err := a.store.MessagesSince(dev.UserID, since)
	if err != nil {
		log.Printf("history: user=%d since=%d: %v", dev.UserID, since, err)
		writeError(w, http.StatusInternalServerError, "internal")
		return
	}
	if err := json.NewEncoder(w).Encode(map[string][]Message{"messages": msgs}); err != nil {
		log.Printf("history: encode user=%d since=%d: %v", dev.UserID, since, err)
	}
}
