package issuer

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

// Fineract refuses a withdrawal without a payment type: the issuer finds it by name, once, and never guesses another.
func TestWithdrawNamesThePaymentType(t *testing.T) {
	types, lookups, withdrawals := `[{"id":1,"name":"Money Transfer"}]`, 0, 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("content-type", "application/json")
		if r.Method == http.MethodGet && r.URL.Path == "/api/v1/paymenttypes" {
			lookups++
			_, _ = w.Write([]byte(types))
			return
		}
		var b map[string]any
		if err := json.NewDecoder(r.Body).Decode(&b); err != nil || b["paymentTypeId"] != float64(7) {
			t.Errorf("withdrawal with payment type %v (%v), want 7", b["paymentTypeId"], err)
		}
		withdrawals++
		_, _ = w.Write([]byte(`{"resourceId":1}`))
	}))
	defer srv.Close()
	f := &Fineract{BaseURL: srv.URL, Tenant: "default", User: "u", Password: "p", HTTP: srv.Client()}
	if err := f.Withdraw(context.Background(), 5, 1050, "clearing"); err == nil || withdrawals != 0 {
		t.Fatalf("without the payment type: err %v, %d withdrawals; want an error and none", err, withdrawals)
	}
	types = `[{"id":1,"name":"Money Transfer"},{"id":7,"name":"Card network"}]`
	for range 2 {
		if err := f.Withdraw(context.Background(), 5, 1050, "clearing"); err != nil {
			t.Fatal(err)
		}
	}
	if withdrawals != 2 || lookups != 2 {
		t.Errorf("%d withdrawals, %d lookups; want 2 and 2 (one failed, one kept)", withdrawals, lookups)
	}
}
