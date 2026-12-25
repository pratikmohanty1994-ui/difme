package pasim

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func ask(t *testing.T, s *Sim, method, path, body string) (int, map[string]any) {
	t.Helper()
	w := httptest.NewRecorder()
	s.Handler().ServeHTTP(w, httptest.NewRequest(method, path, strings.NewReader(body)))
	v := map[string]any{}
	if err := json.Unmarshal(w.Body.Bytes(), &v); err != nil {
		t.Fatal(err)
	}
	if v["simulated"] != true {
		t.Fatalf("%s does not say it is simulated: %v", path, v)
	}
	return w.Code, v
}

func expect(t *testing.T, s *Sim, path, body string, code int) {
	t.Helper()
	if c, v := ask(t, s, "POST", path, body); c != code {
		t.Fatalf("%s %s: %d %v, want %d", path, body, c, v, code)
	}
}

func TestNothingLeavesTheEscrowBeyondItsCollection(t *testing.T) {
	s, _ := Open("")
	deposit := `{"id":"hold-deposit-1","party":"partner-7","amount_minor":1000}`
	expect(t, s, "/v1/collections", deposit, 201)
	expect(t, s, "/v1/collections", deposit, 200)
	expect(t, s, "/v1/collections", `{"id":"hold-deposit-1","party":"partner-7","amount_minor":1001}`, 409)
	expect(t, s, "/v1/collections", `{"id":"hold-deposit-2","party":"partner-8","amount_minor":5000}`, 201)
	expect(t, s, "/v1/payouts", `{"id":"p1","collection":"hold-deposit-1","party":"buyer-3","amount_minor":300}`, 201)
	expect(t, s, "/v1/refunds", `{"id":"r1","collection":"hold-deposit-1","party":"partner-7","amount_minor":701}`, 422)
	expect(t, s, "/v1/refunds", `{"id":"r1","collection":"hold-deposit-1","party":"partner-7","amount_minor":700}`, 201)
	expect(t, s, "/v1/payouts", `{"id":"p2","collection":"never","party":"buyer-3","amount_minor":1}`, 422)
	expect(t, s, "/v1/collections", `{"id":"c3","party":"partner-9-no-funds","amount_minor":1}`, 422)
	expect(t, s, "/v1/collections", `{"id":"c4","party":"partner-9","amount_minor":-1}`, 400)
}

func TestTheReportAndTheBooksOutliveARestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "books.jsonl")
	s, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	s.now = func() time.Time { return time.Date(2026, 12, 24, 23, 59, 0, 0, time.UTC) }
	expect(t, s, "/v1/collections", `{"id":"a","party":"buyer-1","amount_minor":900}`, 201)
	s.now = func() time.Time { return time.Date(2026, 12, 25, 0, 1, 0, 0, time.UTC) }
	expect(t, s, "/v1/payouts", `{"id":"b","collection":"a","party":"partner-1","amount_minor":400}`, 201)
	f, _ := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0)
	_, _ = f.WriteString(`{"id":"half`) // the crash
	_ = f.Close()

	if s, err = Open(path); err != nil {
		t.Fatal(err)
	}
	expect(t, s, "/v1/refunds", `{"id":"c","collection":"a","party":"buyer-1","amount_minor":501}`, 422)
	_, v := ask(t, s, "GET", "/v1/settlement-reports/2026-12-25", "")
	if v["opening_minor"] != 900.0 || v["closing_minor"] != 500.0 || len(v["entries"].([]any)) != 1 {
		t.Fatal(v)
	}
	ask(t, s, "PUT", "/test/v1/reported/b", `{"amount_minor":0}`)
	if _, v = ask(t, s, "GET", "/v1/settlement-reports/2026-12-25", ""); len(v["entries"].([]any)) != 0 || v["closing_minor"] != 900.0 {
		t.Fatal(v)
	}
	ask(t, s, "PUT", "/test/v1/reported/b", `{}`)
	if _, v = ask(t, s, "GET", "/v1/settlement-reports/2026-12-25", ""); v["closing_minor"] != 500.0 {
		t.Fatal(v)
	}
	if c, _ := ask(t, s, "GET", "/v1/settlement-reports/today", ""); c != 400 {
		t.Fatal(c)
	}
}
