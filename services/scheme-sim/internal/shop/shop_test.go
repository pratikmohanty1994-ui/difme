package shop

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

// A UCP purchase by a signed agent: completing twice with one Idempotency-Key charges once; a paused agent is refused
// with its code; the OpenAPI document carries x-payment-info.
func TestShop(t *testing.T) {
	var charges atomic.Int32
	hs := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api_keys/m1":
			_ = json.NewEncoder(w).Encode(map[string]any{"api_key": "k"})
		case "/payments":
			charges.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{"status": "succeeded", "payment_id": "pay_1"})
		default:
			http.NotFound(w, r)
		}
	}))
	defer hs.Close()
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	status := "ACTIVE"
	v := &webbotauth.Verifier{Keys: func(kid string) (webbotauth.Key, bool) {
		return webbotauth.Key{AgentID: "shopbot", Status: status, Pub: pub}, kid == webbotauth.Thumbprint(pub)
	}}
	s := New(Config{PublicURL: "http://shop.test", PSP: &Hyperswitch{URL: hs.URL, AdminKey: "a", Merchant: "m1", HTTP: hs.Client()}, Verifier: v, RequireAgentSignature: true})
	srv := httptest.NewServer(s.Handler())
	defer srv.Close()
	call := func(method, path string, body any, idem string, sign bool) (int, map[string]any, http.Header) {
		var b []byte
		if body != nil {
			b, _ = json.Marshal(body)
		}
		req, _ := http.NewRequest(method, srv.URL+path, bytes.NewReader(b))
		if body == nil {
			req, _ = http.NewRequest(method, srv.URL+path, nil)
		}
		req.Header.Set("Content-Type", "application/json")
		if idem != "" {
			req.Header.Set("Idempotency-Key", idem)
		}
		if sign {
			webbotauth.Sign(req, priv, "agent-payer-auth", time.Now())
		}
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		var m map[string]any
		_ = json.NewDecoder(r.Body).Decode(&m)
		return r.StatusCode, m, r.Header
	}
	code, se, _ := call("POST", "/ucp/checkout-sessions", map[string]any{"line_items": []any{map[string]any{"item": map[string]any{"id": "socks-03"}, "quantity": 1}}}, "c1", true)
	if code != 201 {
		t.Fatalf("session %d %v", code, se)
	}
	id := se["id"].(string)
	if se["status"] != "incomplete" {
		t.Fatalf("a session without a shipping address: %v", se["status"])
	}
	pay := map[string]any{"payment_data": map[string]any{"handler_id": "difme.network_token", "credential": map[string]any{"type": "network_token",
		"token": "4895370000000001", "exp_month": "12", "exp_year": "2030", "cryptogram": "TAVV:x", "eci": "07"}}}
	if c0, d0, _ := call("POST", "/ucp/checkout-sessions/"+id+"/complete", pay, "pay-0", true); c0 != 409 || charges.Load() != 0 {
		t.Fatalf("complete without a shipping address: %d %v", c0, d0)
	}
	// the shopper's address, given by the agent at this purchase (not part of the buyer's mandate)
	pay["shipping_address"] = map[string]any{"recipient": "A Shopper", "address_line": []string{"12 MG Road"}, "city": "Bengaluru", "postal_code": "560001", "country": "IN"}
	c1, d1, _ := call("POST", "/ucp/checkout-sessions/"+id+"/complete", pay, "pay-1", true)
	c2, d2, h2 := call("POST", "/ucp/checkout-sessions/"+id+"/complete", pay, "pay-1", true)
	if sa, _ := d1["shipping_address"].(map[string]any); sa == nil || sa["postal_code"] != "560001" {
		t.Fatalf("order without the shipping address: %v", d1)
	}
	if c1 != 200 || c2 != 200 || d1["status"] != "completed" || h2.Get("Idempotent-Replayed") != "true" || charges.Load() != 1 {
		t.Fatalf("idempotent complete: %d %v / %d %v replayed %q charges %d", c1, d1, c2, d2, h2.Get("Idempotent-Replayed"), charges.Load())
	}
	if c3, _, _ := call("POST", "/ucp/checkout-sessions/"+id+"/complete", pay, "pay-2", true); c3 != 409 || charges.Load() != 1 {
		t.Fatalf("a second completion with a new key: %d", c3)
	}
	if code, out, _ := call("POST", "/ucp/checkout-sessions", map[string]any{"line_items": []any{}}, "", false); code != 401 || out["error"].(map[string]any)["code"] != webbotauth.CodeRequired {
		t.Fatalf("unsigned: %d %v", code, out)
	}
	status = "PAUSED"
	if code, out, _ := call("GET", "/ucp/checkout-sessions/"+id, nil, "", true); code != 403 || out["error"].(map[string]any)["code"] != webbotauth.CodePaused {
		t.Fatalf("paused agent: %d %v", code, out)
	}
	code, api, _ := call("GET", "/openapi.json", nil, "", false)
	paths, _ := api["paths"].(map[string]any)
	ins, _ := paths["/api/insights"].(map[string]any)
	get, _ := ins["get"].(map[string]any)
	pi, _ := get["x-payment-info"].(map[string]any)
	if code != 200 || pi["price"].(map[string]any)["amount"] != "25.00" {
		t.Fatalf("openapi: %d %v", code, ins)
	}
}
