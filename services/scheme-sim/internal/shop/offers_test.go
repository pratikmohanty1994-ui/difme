package shop

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

const catalogueDoc = `{"stores":[{"id":"difme-shop","name":"DIFME shop","hosts":["shop.difme.local"]}],
 "products":[{"id":"p9","name":"Wireless earbuds","category":"Audio","store":"difme-shop","listMinor":499900,"deliveryMinor":9900,"kind":"audio"},
             {"id":"p1","name":"Smartphone","category":"Mobiles","store":"elsewhere","listMinor":6999900,"kind":"phone"}],
 "offers":[{"id":"o9","store":"difme-shop","bank":"HDFC Bank","pct":10,"capMinor":40000,"minOrderMinor":300000},
           {"id":"o8","store":"difme-shop","bank":"ICICI Bank","pct":5,"capMinor":100000,"minOrderMinor":0},
           {"id":"o1","store":"elsewhere","bank":"HDFC Bank","pct":50,"capMinor":900000,"minOrderMinor":0}],
 "coupons":[{"id":"c1","store":"difme-shop","code":"AUDIO10","pct":10,"capMinor":20000,"minOrderMinor":100000,"category":"Audio","withBankOffer":true},
            {"id":"c2","store":"difme-shop","code":"ALONE","capMinor":60000,"minOrderMinor":0,"withBankOffer":false},
            {"id":"c3","store":"elsewhere","code":"AUDIO10","capMinor":90000,"minOrderMinor":0,"withBankOffer":true}],
 "issuers":[{"bin":"437551","bank":"HDFC Bank"},{"bin":"437552","bank":"ICICI Bank"}],"sample":true}`

func TestLoadCatalog(t *testing.T) {
	items, offers, coupons, err := LoadCatalog(strings.NewReader(catalogueDoc), "difme-shop")
	if err != nil || len(items) != 1 || items[0] != (Item{ID: "p9", Title: "Wireless earbuds", Price: 499900, Category: "Audio", Delivery: 9900}) || len(offers) != 2 ||
		offers[0].ID != "o9" || len(offers[0].BINs) != 1 || len(coupons) != 2 || coupons[0] != (Coupon{Code: "AUDIO10", Category: "Audio", Pct: 10, CapMinor: 20000, MinOrderMinor: 100000, WithBankOffer: true}) || offers[0].BINs[0] != "437551" {
		t.Fatalf("%v %v %v", items, offers, err)
	}
	if _, _, _, err := LoadCatalog(strings.NewReader(catalogueDoc), "nobody"); err == nil {
		t.Fatal("a store with no products")
	}
	bad := strings.Replace(catalogueDoc, `"pct":10`, `"pct":0`, 1)
	if _, _, _, err := LoadCatalog(strings.NewReader(bad), "difme-shop"); err == nil {
		t.Fatal("an offer of 0%")
	}
	// the best offer for the card: HDFC 10% capped at ₹400 beats nothing; below its minimum only ICICI's would apply
	if o := best(offers, "437551", 499900); o == nil || o.ID != "o9" || o.discount(499900) != 40000 {
		t.Fatalf("best %v", o)
	}
	if o := best(offers, "437551", 299900); o != nil {
		t.Fatalf("below the minimum %v", o)
	}
	if o := best(offers, "411111", 499900); o != nil {
		t.Fatalf("another bank's card %v", o)
	}
}

// An agent names the card it pays with: the bank offer comes off the session's total, and complete takes only a
// credential from that card, charging the discounted total.
func TestCardOffer(t *testing.T) {
	var charged atomic.Int64
	hs := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api_keys/m1":
			_ = json.NewEncoder(w).Encode(map[string]any{"api_key": "k"})
		case "/payments":
			var b struct{ Amount int64 }
			_ = json.NewDecoder(r.Body).Decode(&b)
			charged.Store(b.Amount)
			_ = json.NewEncoder(w).Encode(map[string]any{"status": "succeeded", "payment_id": "pay_1"})
		default:
			http.NotFound(w, r)
		}
	}))
	defer hs.Close()
	items, offers, coupons, err := LoadCatalog(strings.NewReader(catalogueDoc), "difme-shop")
	if err != nil {
		t.Fatal(err)
	}
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	v := &webbotauth.Verifier{Keys: func(kid string) (webbotauth.Key, bool) {
		return webbotauth.Key{AgentID: "offermate", Status: "ACTIVE", Pub: pub}, kid == webbotauth.Thumbprint(pub)
	}}
	srv := httptest.NewServer(New(Config{PublicURL: "http://shop.test", PSP: &Hyperswitch{URL: hs.URL, AdminKey: "a", Merchant: "m1", HTTP: hs.Client()},
		Verifier: v, RequireAgentSignature: true, Items: items, Offers: offers, Coupons: coupons}).Handler())
	defer srv.Close()
	call := func(path string, body any, idem string) (int, map[string]any) {
		b, _ := json.Marshal(body)
		req, _ := http.NewRequest("POST", srv.URL+path, bytes.NewReader(b))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Idempotency-Key", idem)
		webbotauth.Sign(req, priv, "agent-payer-auth", time.Now())
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		var m map[string]any
		_ = json.NewDecoder(r.Body).Decode(&m)
		return r.StatusCode, m
	}
	ship := map[string]any{"recipient": "A Shopper", "address_line": []string{"12 MG Road"}, "city": "Bengaluru", "postal_code": "560001", "country": "IN"}
	line := []any{map[string]any{"item": map[string]any{"id": "p9"}, "quantity": 1}}
	if code, _ := call("/ucp/checkout-sessions", map[string]any{"line_items": line, "card_offer": map[string]any{"issuer_bin": "4375"}}, "s-0"); code != 400 {
		t.Fatalf("a BIN that is not six digits: %d", code)
	}
	if code, se := call("/ucp/checkout-sessions", map[string]any{"line_items": []any{map[string]any{"item": map[string]any{"id": "socks-03"}, "quantity": 1}}}, "s-x"); code != 400 {
		t.Fatalf("an item the configured shop does not sell: %d %v", code, se)
	}
	code, se := call("/ucp/checkout-sessions", map[string]any{"line_items": line, "shipping_address": ship, "card_offer": map[string]any{"issuer_bin": "437551"}}, "s-1")
	if code != 201 || se["status"] != "ready_for_complete" {
		t.Fatalf("session %d %v", code, se)
	}
	tooLong := map[string]any{"click_id": strings.Repeat("x", 257)}
	if code, _ := call("/ucp/checkout-sessions", map[string]any{"line_items": line, "attribution": tooLong}, "s-a"); code != 400 {
		t.Fatalf("an oversized attribution: %d", code)
	}
	sum := func(se map[string]any) map[string]float64 {
		totals := map[string]float64{}
		for _, x := range se["totals"].([]any) {
			m := x.(map[string]any)
			totals[m["type"].(string)] = m["amount"].(float64)
		}
		return totals
	}
	totals := sum(se)
	co, _ := se["card_offer"].(map[string]any)
	applied, _ := co["applied"].(map[string]any)
	if totals["subtotal"] != 499900 || totals["discount"] != 40000 || totals["fulfillment"] != 9900 || totals["total"] != 469800 || applied["id"] != "o9" || co["simulated"] != true {
		t.Fatalf("offer on the totals: %v %v", totals, co)
	}
	// discount codes: AUDIO10 comes off first and the card's offer after it; ALONE rules the offer out; an unknown one is named
	for i, c := range []struct {
		code            string
		discount, total float64
		applied         int
	}{{"audio10", 60000, 449800, 1}, {"ALONE", 60000, 449800, 1}, {"NOPE", 40000, 469800, 0}} {
		_, co := call("/ucp/checkout-sessions", map[string]any{"line_items": line, "shipping_address": ship, "card_offer": map[string]any{"issuer_bin": "437551"},
			"discounts": map[string]any{"codes": []string{c.code}}}, "s-c"+string(rune('0'+i)))
		got, d := sum(co), co["discounts"].(map[string]any)
		offer, _ := co["card_offer"].(map[string]any)
		if got["discount"] != c.discount || got["total"] != c.total || len(d["applied"].([]any)) != c.applied || (co["messages"] == nil) != (c.applied == 1) ||
			(offer["applied"] == nil) != (c.code == "ALONE") {
			t.Fatalf("%s: %v", c.code, co)
		}
	}
	if code, _ := call("/ucp/checkout-sessions", map[string]any{"line_items": line, "discounts": map[string]any{"codes": []string{""}}}, "s-ce"); code != 400 {
		t.Fatalf("an empty code: %d", code)
	}
	id := se["id"].(string)
	cred := map[string]any{"type": "network_token", "token": "4895370000000001", "exp_month": "12", "exp_year": "2030", "cryptogram": "TAVV:x", "eci": "07",
		"reference": "cr_1", "issuer_bin": "437552"}
	pay := map[string]any{"payment_data": map[string]any{"handler_id": "dev.difme.agentpay", "credential": cred}}
	code, out := call("/ucp/checkout-sessions/"+id+"/complete", pay, "p-1")
	if e, _ := out["error"].(map[string]any); code != 409 || e["code"] != "card_offer_mismatch" || charged.Load() != 0 {
		t.Fatalf("another bank's card: %d %v", code, out)
	}
	cred["issuer_bin"] = "437551"
	code, out = call("/ucp/checkout-sessions/"+id+"/complete", pay, "p-2")
	if code != 200 || out["status"] != "completed" || charged.Load() != 469800 {
		t.Fatalf("the offer's card: %d %v charged %d", code, out, charged.Load())
	}
}
