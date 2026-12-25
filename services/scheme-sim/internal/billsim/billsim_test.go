package billsim

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestABillIsPaidOnceAMonth(t *testing.T) {
	n, now := New(), time.Date(2027, 1, 31, 19, 0, 0, 0, time.UTC) // already February in India
	n.Now = func() time.Time { return now }
	srv := httptest.NewServer(n.Handler())
	defer srv.Close()
	call := func(method, path string, body any, want int) (o map[string]any) {
		t.Helper()
		b, _ := json.Marshal(body)
		q, _ := http.NewRequest(method, srv.URL+"/bills/v1/"+path, strings.NewReader(string(b)))
		r, err := http.DefaultClient.Do(q)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		if err := json.NewDecoder(r.Body).Decode(&o); err != nil || r.StatusCode != want || o["simulated"] != true {
			t.Fatalf("%s %v: HTTP %d %v %v, want %d and simulated", path, body, r.StatusCode, o, err, want)
		}
		return o
	}
	fetch := func(account string, want int) map[string]any {
		t.Helper()
		return call("POST", "fetch", map[string]string{"biller_id": "sim-water", "account": account}, want)
	}
	pay := func(id string, b map[string]any, amount any, want int) map[string]any {
		t.Helper()
		return call("POST", "payments", map[string]any{"payment_id": id, "account_ref": b["account_ref"], "period": b["period"], "amount_minor": amount}, want)
	}
	if l := call("GET", "billers", nil, 200)["billers"].([]any); len(l) != 3 {
		t.Errorf("billers: %v", l)
	}
	b := fetch("W1234567", 200)
	if b["period"] != "2027-02" || b["paid"] != false || strings.Contains(b["account_ref"].(string), "1234567") {
		t.Errorf("bill: %v", b)
	}
	if x := pay("payment-0", b, 1, 422); x["reason"] != "amount_changed" {
		t.Errorf("another amount: %v", x)
	}
	first := pay("payment-1", b, b["amount_minor"], 200)
	if again := pay("payment-1", b, b["amount_minor"], 200); again["receipt"] != first["receipt"] {
		t.Errorf("the same payment again: %v, was %v", again, first)
	}
	pay("payment-1", b, 1, 409)
	if x := pay("payment-2", b, b["amount_minor"], 422); x["reason"] != "already_paid" {
		t.Errorf("a second payment: %v", x)
	}
	if fetch("W1234567", 200)["paid"] != true {
		t.Error("the bill is still due")
	}
	now = now.AddDate(0, 0, 28)
	if m := fetch("W1234567", 200); m["paid"] != false || m["period"] != "2027-03" || m["account_ref"] != b["account_ref"] {
		t.Errorf("the next month: %v", m)
	}
	if fetch("W1234500", 200)["paid"] != true {
		t.Error("an account that ends in 00 owes nothing")
	}
	r := fetch("W1234599", 200)
	if x := pay("payment-3", r, r["amount_minor"], 422); x["reason"] != "biller_refused" {
		t.Errorf("an account that ends in 99: %v", x)
	}
	if fetch("w1", 422)["reason"] != "invalid_account" || call("POST", "fetch", map[string]string{"biller_id": "x", "account": "W1234567"}, 422)["reason"] != "unknown_biller" {
		t.Error("refusals name their reason")
	}
}
