// Package idempotency makes POST endpoints safe to retry (IETF draft "The Idempotency-Key HTTP Header Field"): a
// request with an Idempotency-Key is done once; a retry with the same key and the same request gets the first answer
// again (Idempotent-Replayed: true), the same key with a different request is refused (422), and a retry while the
// first is still running is refused (409). Keys are per caller (scope) and kept for TTL. Requests without the header
// pass through.
package idempotency

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"sync"
	"time"
)

type entry struct {
	fp      string
	done    bool
	status  int
	header  http.Header
	body    []byte
	expires time.Time
}

// Store holds answered keys.
type Store struct {
	TTL time.Duration
	mu  sync.Mutex
	m   map[string]*entry
}

func New(ttl time.Duration) *Store { return &Store{TTL: ttl, m: map[string]*entry{}} }

type recorder struct {
	http.ResponseWriter
	status int
	buf    bytes.Buffer
}

func (r *recorder) WriteHeader(c int) { r.status = c; r.ResponseWriter.WriteHeader(c) }
func (r *recorder) Write(b []byte) (int, error) {
	if r.status == 0 {
		r.status = 200
	}
	r.buf.Write(b)
	return r.ResponseWriter.Write(b)
}

func fail(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]any{"error": map[string]string{"code": "idempotency_key", "message": msg}})
}

// Wrap makes h idempotent per Idempotency-Key. scope names the caller (an agent id, an API key's hash); "" for one
// shared space. Answers of 5xx are not kept (the retry runs again).
func (s *Store) Wrap(scope func(*http.Request) string, h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		key := r.Header.Get("Idempotency-Key")
		if key == "" {
			h(w, r)
			return
		}
		if len(key) > 255 {
			fail(w, 400, "Idempotency-Key longer than 255 characters")
			return
		}
		body, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
		r.Body = io.NopCloser(bytes.NewReader(body))
		d := sha256.Sum256(append([]byte(r.Method+" "+r.URL.RequestURI()+"\n"), body...))
		fp := hex.EncodeToString(d[:])
		sc := ""
		if scope != nil {
			sc = scope(r)
		}
		k := sc + "\x00" + key
		now := time.Now()
		s.mu.Lock()
		for kk, e := range s.m {
			if now.After(e.expires) {
				delete(s.m, kk)
			}
		}
		e, ok := s.m[k]
		switch {
		case ok && e.fp != fp:
			s.mu.Unlock()
			fail(w, 422, "Idempotency-Key was used for a different request")
			return
		case ok && !e.done:
			s.mu.Unlock()
			fail(w, 409, "a request with this Idempotency-Key is still being processed")
			return
		case ok:
			s.mu.Unlock()
			for name, v := range e.header {
				w.Header()[name] = v
			}
			w.Header().Set("Idempotent-Replayed", "true")
			w.WriteHeader(e.status)
			_, _ = w.Write(e.body)
			return
		}
		e = &entry{fp: fp, expires: now.Add(s.TTL)}
		s.m[k] = e
		s.mu.Unlock()
		rec := &recorder{ResponseWriter: w}
		h(rec, r)
		s.mu.Lock()
		defer s.mu.Unlock()
		if rec.status >= 500 || rec.status == 0 {
			delete(s.m, k)
			return
		}
		e.done, e.status, e.body, e.header = true, rec.status, rec.buf.Bytes(), w.Header().Clone()
	}
}
