package shop

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

// The card form charges only what the card's bank authenticated.
func TestCardFormAsksTheBankFirst(t *testing.T) {
	answer, charges := "Y", 0
	var asked map[string]any
	bank := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		asked = nil
		_ = json.NewDecoder(r.Body).Decode(&asked)
		if answer == "" {
			w.WriteHeader(502)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]string{"transStatus": answer})
	}))
	defer bank.Close()
	hs := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/payments" {
			charges++
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"api_key": "k", "status": "succeeded", "payment_id": "pay_1"})
	}))
	defer hs.Close()
	s := New(Config{PublicURL: "http://shop.test", Name: "DIFME shop", PSP: &Hyperswitch{URL: hs.URL, AdminKey: "a", Merchant: "m1", HTTP: hs.Client()},
		ThreeDS: &ThreeDS{URL: bank.URL, AcquirerMerchantID: "HYPERSWITCH", HTTP: bank.Client()}})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	pay := func(year string) string {
		t.Helper()
		r, err := http.PostForm(srv.URL+"/checkout/pay", url.Values{"item": {"bottle-750"}, "number": {"4895 3700 0000 0001"}, "exp_month": {"12"}, "exp_year": {year}, "cvc": {"123"}, "name": {"Agent"}})
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		b, _ := io.ReadAll(r.Body)
		_, rest, _ := strings.Cut(string(b), `data-status="`)
		status, _, _ := strings.Cut(rest, `"`)
		return status
	}
	if got := pay("2030"); got != "succeeded" || charges != 1 {
		t.Fatalf("authenticated: %s, %d charges", got, charges)
	}
	if asked["acctNumber"] != "4895370000000001" || asked["cardExpiryDate"] != "3012" || asked["amountMinor"] != float64(2500) || asked["merchantName"] != "DIFME shop" {
		t.Fatalf("the bank was asked about %v", asked)
	}
	for a, want := range map[string]string{"C": "challenge", "N": "failed", "R": "failed", "A": "failed", "U": "failed", "": "failed"} {
		answer = a
		if got := pay("2030"); got != want {
			t.Errorf("%q: %s, want %s", a, got, want)
		}
	}
	answer = "Y"
	if got := pay("30"); got != "failed" || charges != 1 {
		t.Fatalf("a bad expiry date, or a purchase the bank didn't authenticate, was charged: %s, %d", got, charges)
	}
}
