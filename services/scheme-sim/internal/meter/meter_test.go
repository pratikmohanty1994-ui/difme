package meter

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestAnswersAreCounted(t *testing.T) {
	m := &Meter{}
	h := m.HTTP("http", http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/refused":
			w.WriteHeader(422)
		case "/fails":
			w.WriteHeader(503)
		case "/panics":
			panic(http.ErrAbortHandler)
		case "/silent":
		default:
			_, _ = w.Write([]byte("ok"))
		}
	}))
	for _, p := range []string{"/", "/", "/silent", "/refused", "/fails", "/panics", "/healthz"} {
		func() {
			defer func() {
				if v := recover(); (v != nil) != (p == "/panics") {
					t.Fatalf("%s: %v", p, v)
				}
			}()
			h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", p, nil))
		}()
	}
	m.Observe("iso8583", "00", false, 7*time.Millisecond)
	m.Observe("iso8583", "91", true, time.Minute)
	(*Meter)(nil).Observe("x", "00", false, 0)
	w := httptest.NewRecorder()
	m.ServeHTTP(w, httptest.NewRequest("GET", "/metrics", nil))
	for _, line := range []string{
		`difme_requests_total{listener="http",code="200",failed="false"} 3`,
		`difme_requests_total{listener="http",code="422",failed="false"} 1`,
		`difme_requests_total{listener="http",code="500",failed="true"} 1`,
		`difme_requests_total{listener="http",code="503",failed="true"} 1`,
		`difme_requests_total{listener="iso8583",code="91",failed="true"} 1`,
		`difme_request_duration_seconds_bucket{listener="iso8583",le="0.005"} 0`,
		`difme_request_duration_seconds_bucket{listener="iso8583",le="0.01"} 1`,
		`difme_request_duration_seconds_bucket{listener="iso8583",le="30"} 1`,
		`difme_request_duration_seconds_bucket{listener="iso8583",le="+Inf"} 2`,
		`difme_request_duration_seconds_count{listener="http"} 6`,
	} {
		if !strings.Contains(w.Body.String(), line+"\n") {
			t.Errorf("missing %s in\n%s", line, w.Body)
		}
	}
}
