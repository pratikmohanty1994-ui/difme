// Package pasim simulates a licensed payment aggregator that keeps the exchange's escrow (ADR-042): it collects partners'
// deposits and buyers' money, pays out and refunds from what it collected, and reports each day's settlement. It is a
// simulator: every answer carries "simulated": true, no money moves, and the messages are DIFME's own, no aggregator's.
//
// Every movement carries the caller's id: a repeat answers as the first time, and another movement under a used id is
// refused. Nothing leaves the escrow beyond what its own collection brought in. The books are a file, one movement a
// line, so a restart forgets none. A payer whose name ends in "-no-funds" can't be collected from.
package pasim

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"
)

// Movement is one line of the aggregator's books. Kind: COLLECTION (into the escrow), PAYOUT or REFUND (out of it).
type Movement struct {
	ID         string `json:"id"`
	Kind       string `json:"kind"`
	Collection string `json:"collection"` // the collection whose money it is; a collection names itself
	Party      string `json:"party"`      // who paid, or was paid
	Amount     int64  `json:"amount_minor"`
	Day        string `json:"settled_on"` // the settlement day, UTC
}

type Sim struct {
	mu       sync.Mutex
	now      func() time.Time
	file     *os.File
	moves    []Movement
	byID     map[string]Movement
	left     map[string]int64 // by collection
	reported map[string]int64 // test switch: what the report says instead; 0 leaves the movement out
}

// Open reads the books at path and goes on writing them; an empty path keeps them in memory only.
func Open(path string) (*Sim, error) {
	s := &Sim{now: time.Now, byID: map[string]Movement{}, left: map[string]int64{}, reported: map[string]int64{}}
	if path == "" {
		return s, nil
	}
	b, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return nil, err
	}
	whole := strings.LastIndexByte(string(b), '\n') + 1 // a line cut short by a crash was never answered
	for in := bufio.NewScanner(strings.NewReader(string(b[:whole]))); in.Scan(); {
		var m Movement
		if err := json.Unmarshal(in.Bytes(), &m); err != nil {
			return nil, fmt.Errorf("%s: %w", path, err)
		}
		s.apply(m)
	}
	if s.file, err = os.OpenFile(path, os.O_CREATE|os.O_WRONLY, 0o600); err != nil {
		return nil, err
	}
	if err = s.file.Truncate(int64(whole)); err == nil {
		_, err = s.file.Seek(int64(whole), io.SeekStart)
	}
	return s, err
}

func (s *Sim) apply(m Movement) {
	s.moves, s.byID[m.ID] = append(s.moves, m), m
	if m.Kind == "COLLECTION" {
		s.left[m.ID] = m.Amount
	} else {
		s.left[m.Collection] -= m.Amount
	}
}

// book decides one movement; the status is 201 for a new one and 200 for a repeat.
func (s *Sim) book(m Movement) (int, Movement, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if m.Kind == "COLLECTION" {
		m.Collection = m.ID
	}
	if m.ID == "" || m.Collection == "" || m.Party == "" || m.Amount <= 0 {
		return 400, m, "id, collection, party and a positive amount_minor are needed"
	}
	if had, ok := s.byID[m.ID]; ok {
		if m.Day = had.Day; m != had {
			return 409, m, "another movement has this id"
		}
		return 200, had, ""
	}
	if m.Kind == "COLLECTION" {
		if strings.HasSuffix(m.Party, "-no-funds") {
			return 422, m, "the payer's bank refused the collection"
		}
	} else if m.Amount > s.left[m.Collection] {
		return 422, m, "more than is left of what was collected"
	}
	m.Day = s.now().UTC().Format(time.DateOnly)
	if s.file != nil {
		line, _ := json.Marshal(m)
		_, err := s.file.Write(append(line, '\n'))
		if err = errors.Join(err, s.file.Sync()); err != nil {
			return 503, m, "the books can't be written: " + err.Error()
		}
	}
	s.apply(m)
	return 201, m, ""
}

// report is one day's settlement: what the escrow opened with, each movement, and what it closed with.
func (s *Sim) report(day string) map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	var opening, closing int64
	entries := []Movement{}
	for _, m := range s.moves {
		if n, ok := s.reported[m.ID]; ok {
			m.Amount = n
		}
		signed := m.Amount
		if m.Kind != "COLLECTION" {
			signed = -signed
		}
		if m.Day < day {
			opening += signed
		}
		if m.Day <= day {
			closing += signed
		}
		if m.Day == day && m.Amount != 0 {
			entries = append(entries, m)
		}
	}
	return map[string]any{"day": day, "currency": "INR", "opening_minor": opening, "closing_minor": closing, "entries": entries}
}

// misreport makes the report say another amount for a movement (0 leaves it out, nil tells the truth again).
func (s *Sim) misreport(id string, amount *int64) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.byID[id]; !ok {
		return false
	}
	if amount == nil {
		delete(s.reported, id)
	} else {
		s.reported[id] = *amount
	}
	return true
}

func answer(w http.ResponseWriter, code int, v map[string]any) {
	v["simulated"] = true
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func (s *Sim) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { answer(w, 200, map[string]any{"ok": true}) })
	for path, kind := range map[string]string{"collections": "COLLECTION", "payouts": "PAYOUT", "refunds": "REFUND"} {
		mux.HandleFunc("POST /v1/"+path, func(w http.ResponseWriter, r *http.Request) {
			var m Movement
			if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&m); err != nil {
				answer(w, 400, map[string]any{"error": "not a movement"})
				return
			}
			m.Kind = kind
			code, m, why := s.book(m)
			if why != "" {
				answer(w, code, map[string]any{"id": m.ID, "error": why})
				return
			}
			answer(w, code, map[string]any{"id": m.ID, "settled_on": m.Day})
		})
	}
	mux.HandleFunc("GET /v1/settlement-reports/{day}", func(w http.ResponseWriter, r *http.Request) {
		day := r.PathValue("day")
		if _, err := time.Parse(time.DateOnly, day); err != nil {
			answer(w, 400, map[string]any{"error": "a day is YYYY-MM-DD"})
			return
		}
		answer(w, 200, s.report(day))
	})
	mux.HandleFunc("PUT /test/v1/reported/{id}", func(w http.ResponseWriter, r *http.Request) {
		var b struct {
			Amount *int64 `json:"amount_minor"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&b); err != nil || !s.misreport(r.PathValue("id"), b.Amount) {
			answer(w, 404, map[string]any{"error": "no such movement"})
			return
		}
		answer(w, 200, map[string]any{"id": r.PathValue("id")})
	})
	return mux
}
