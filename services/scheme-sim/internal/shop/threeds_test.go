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

// The guest checkout: its page asks what the UCP checkout of the same purchase would, and is paid once.
func TestTheCardFormHasTheCouponTheOfferAndOneOrder(t *testing.T) {
	var charged []float64
	hs := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/payments" {
			var q map[string]any
			_ = json.NewDecoder(r.Body).Decode(&q)
			charged = append(charged, q["amount"].(float64))
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"api_key": "k", "status": "succeeded", "payment_id": "pay_1"})
	}))
	defer hs.Close()
	s := New(Config{PublicURL: "http://shop.test", Name: "DIFME shop", PSP: &Hyperswitch{URL: hs.URL, AdminKey: "a", Merchant: "m1", HTTP: hs.Client()},
		Items: []Item{{ID: "p12", Title: "Watch", Price: 1299900, Delivery: 9900}}, Coupons: []Coupon{{Code: "WEAR500", CapMinor: 50000, WithBankOffer: true}},
		Offers: []Offer{{ID: "o9", BINs: []string{"437551"}, Pct: 10, CapMinor: 100000}}})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	read := func(r *http.Response, err error) string {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		b, _ := io.ReadAll(r.Body)
		return string(b)
	}
	page := read(http.Get(srv.URL + "/checkout?item=p12&coupon=WEAR500&bin=437551"))
	if !strings.Contains(page, `<span id="total">INR 11598.00</span>`) {
		t.Fatalf("total: %s", page)
	}
	_, rest, _ := strings.Cut(page, `name="checkout" value="`)
	id, _, _ := strings.Cut(rest, `"`)
	pay := url.Values{"checkout": {id}, "number": {"4895370000000001"}, "exp_month": {"12"}, "exp_year": {"2030"}, "cvc": {"123"}, "name": {"A"}, "ship_city": {"Pune"}}
	if done := read(http.PostForm(srv.URL+"/checkout/pay", pay)); !strings.Contains(done, `data-status="succeeded"`) || !strings.Contains(done, `<b id="order">ord_`) {
		t.Fatalf("paid: %s", done)
	}
	if again := read(http.PostForm(srv.URL+"/checkout/pay", pay)); !strings.Contains(again, `data-status="failed"`) || strings.Contains(again, `id="order"`) {
		t.Fatalf("paid twice: %s", again)
	}
	if len(charged) != 1 || charged[0] != 1159800 {
		t.Fatalf("charged %v", charged)
	}
}
