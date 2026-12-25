// Package meter counts what a program answers on listeners that no waypoint sees (ADR-017): ISO 8583 is not HTTP, and the
// ports whose callers ztunnel checks by identity can't pass a waypoint, which would put its own identity in their place.
// Prometheus text format, for the collector's difme-pods scrape.
package meter

import (
	"cmp"
	"fmt"
	"maps"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	requests = "difme_requests_total"
	duration = "difme_request_duration_seconds"
)

// buckets in seconds: a card authorisation takes milliseconds, one that waits for risk or a cardholder seconds.
var buckets = [...]float64{0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30}

type answer struct {
	listener, code string
	failed         bool
}

type times struct {
	in    [len(buckets)]uint64
	count uint64
	sum   float64
}

// Meter is ready to use; a nil Meter counts nothing.
type Meter struct {
	mu      sync.Mutex
	answers map[answer]uint64
	times   map[string]*times
}

// Observe counts one answer. failed: the program or what it depends on could not decide; a refusal is an answer.
func (m *Meter) Observe(listener, code string, failed bool, took time.Duration) {
	if m == nil {
		return
	}
	s := took.Seconds()
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.answers == nil {
		m.answers, m.times = map[answer]uint64{}, map[string]*times{}
	}
	m.answers[answer{listener, code, failed}]++
	t := m.times[listener]
	if t == nil {
		t = &times{}
		m.times[listener] = t
	}
	t.count++
	t.sum += s
	for i, le := range buckets {
		if s <= le {
			t.in[i]++
		}
	}
}

type status struct {
	http.ResponseWriter
	code int
}

func (s *status) WriteHeader(code int) {
	if s.code == 0 && code >= 200 {
		s.code = code
	}
	s.ResponseWriter.WriteHeader(code)
}

func (s *status) Write(b []byte) (int, error) {
	if s.code == 0 {
		s.code = http.StatusOK
	}
	return s.ResponseWriter.Write(b)
}

// Unwrap lets http.ResponseController reach the connection.
func (s *status) Unwrap() http.ResponseWriter { return s.ResponseWriter }

// HTTP counts the answers of h under the listener's name; the kubelet's health checks aren't requests.
func (m *Meter) HTTP(listener string, h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/healthz" {
			h.ServeHTTP(w, r)
			return
		}
		s, start, done := &status{ResponseWriter: w}, time.Now(), false
		defer func() {
			switch {
			case !done: // it panicked: the caller got no answer
				s.code = http.StatusInternalServerError
			case s.code == 0:
				s.code = http.StatusOK
			}
			m.Observe(listener, strconv.Itoa(s.code), s.code >= 500, time.Since(start))
		}()
		h.ServeHTTP(s, r)
		done = true
	})
}

// ServeHTTP is GET /metrics.
func (m *Meter) ServeHTTP(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; version=0.0.4")
	_, _ = w.Write([]byte(m.text()))
}

func (m *Meter) text() string {
	m.mu.Lock()
	defer m.mu.Unlock()
	var b strings.Builder
	fmt.Fprintf(&b, "# TYPE %s counter\n", requests)
	for _, a := range slices.SortedFunc(maps.Keys(m.answers), func(x, y answer) int {
		return cmp.Or(cmp.Compare(x.listener, y.listener), cmp.Compare(x.code, y.code))
	}) {
		fmt.Fprintf(&b, "%s{listener=%q,code=%q,failed=\"%t\"} %d\n", requests, a.listener, a.code, a.failed, m.answers[a])
	}
	fmt.Fprintf(&b, "# TYPE %s histogram\n", duration)
	for _, l := range slices.Sorted(maps.Keys(m.times)) {
		t := m.times[l]
		for i, le := range buckets {
			fmt.Fprintf(&b, "%s_bucket{listener=%q,le=\"%g\"} %d\n", duration, l, le, t.in[i])
		}
		fmt.Fprintf(&b, "%s_bucket{listener=%q,le=\"+Inf\"} %d\n%s_sum{listener=%q} %g\n%s_count{listener=%q} %d\n",
			duration, l, t.count, duration, l, t.sum, duration, l, t.count)
	}
	return b.String()
}
