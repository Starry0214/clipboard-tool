package main

import (
	"log"
	"time"
)

const retentionMs = 7 * 24 * 60 * 60 * 1000

func startCleanup(s *Store, stop <-chan struct{}) {
	runCleanup := func() {
		ids, err := s.AllUserIDs()
		if err != nil {
			log.Printf("cleanup users: %v", err)
			return
		}
		olderThan := time.Now().UnixMilli() - retentionMs
		for _, id := range ids {
			if _, err := s.Cleanup(id, olderThan); err != nil {
				log.Printf("cleanup user %d: %v", id, err)
			}
		}
	}
	go func() {
		runCleanup()
		ticker := time.NewTicker(24 * time.Hour)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				runCleanup()
			case <-stop:
				return
			}
		}
	}()
}
