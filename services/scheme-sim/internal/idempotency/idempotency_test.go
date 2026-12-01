package idempotency

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestWrap(t *testing.T) {
	var calls atomic.Int32
	block := make(chan struct{})
	s := New(time.Minute)
	h := s.Wrap(func(r *http.Request) string { return r.Header.Get("X-Agent") }, func(w http.ResponseWriter, r *http.Request) {
		n := calls.Add(1)
		if r.URL.Query().Get("slow") != "" {
			<-block
		}
		if r.URL.Query().Get("fail") != "" {
			w.WriteHeader(503)
			return
		}
		w.Header().Set("X-Charge", "ch_"+string(rune('0'+n)))
		w.WriteHeader(201)
		_, _ = w.Write([]byte(`{"n":` + string(rune('0'+n)) + `}`))
	})
	do := func(key, agent, url, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest("POST", url, strings.NewReader(body))
		if key != "" {
			r.Header.Set("Idempotency-Key", key)
		}
		r.Header.Set("X-Agent", agent)
		w := httptest.NewRecorder()
		h(w, r)
		return w
	}
	a := do("k1", "a", "/pay", `{"amount":1}`)
	b := do("k1", "a", "/pay", `{"amount":1}`)
	if a.Code != 201 || b.Code != 201 || a.Body.String() != b.Body.String() || b.Header().Get("Idempotent-Replayed") != "true" ||
		b.Header().Get("X-Charge") != a.Header().Get("X-Charge") || calls.Load() != 1 {
		t.Fatalf("replay: %d %s / %d %s calls %d", a.Code, a.Body, b.Code, b.Body, calls.Load())
	}
	if w := do("k1", "a", "/pay", `{"amount":999}`); w.Code != 422 {
		t.Fatalf("reuse for another request: %d", w.Code)
	}
	if w := do("k1", "b", "/pay", `{"amount":1}`); w.Code != 201 || calls.Load() != 2 {
		t.Fatalf("another caller's key space: %d", w.Code)
	}
	if do("", "a", "/pay", `{}`); calls.Load() != 3 {
		t.Fatal("no key: not passed through")
	}
	do("k2", "a", "/pay?fail=1", `{}`)
	do("k2", "a", "/pay?fail=1", `{}`)
	if calls.Load() != 5 {
		t.Fatalf("a 5xx answer was kept: calls %d", calls.Load())
	}
	done := make(chan *httptest.ResponseRecorder)
	go func() { done <- do("k3", "a", "/pay?slow=1", `{}`) }()
	for calls.Load() != 6 {
		time.Sleep(time.Millisecond)
	}
	if w := do("k3", "a", "/pay?slow=1", `{}`); w.Code != 409 {
		t.Fatalf("concurrent retry: %d", w.Code)
	}
	close(block)
	if w := <-done; w.Code != 201 {
		t.Fatalf("slow first: %d", w.Code)
	}
}
