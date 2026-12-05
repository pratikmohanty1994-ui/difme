package issuer

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// The network/issuer key exchange (ADR-031) at the issuer: the network's ZMK goes into the issuer's module (already
// there is fine), and the CVK and zone PIN key come out only under it.
func TestExchangeZoneKeys(t *testing.T) {
	var calls []string
	taken := false
	hsm := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in map[string]string
		_ = json.NewDecoder(r.Body).Decode(&in)
		calls = append(calls, r.Method+" "+r.URL.Path+" "+in["label"]+in["key"])
		switch r.URL.Path {
		case "/v1/certs/kex-rsa":
			_ = json.NewEncoder(w).Encode(map[string]string{"x5c": "PUB"})
		case "/v1/keys/import":
			if taken {
				w.WriteHeader(400)
				_ = json.NewEncoder(w).Encode(map[string]string{"error": "label missing or taken"})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]string{"kcv": "ZZZZZZ"})
		case "/v1/keys/export-under-zmk":
			if in["zmk"] != "zmk-iss" {
				w.WriteHeader(400)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]string{"wrapped": "W-" + in["key"], "kcv": "K-" + in["type"]})
		}
	}))
	defer hsm.Close()
	h := NewHSMClient(hsm.URL)
	if pub, err := h.KexPublicKey(context.Background()); err != nil || pub != "PUB" {
		t.Fatalf("kex: %q %v", pub, err)
	}
	z, err := h.ExchangeZoneKeys(context.Background(), "ABCD")
	if err != nil || z.ZMKKCV != "ZZZZZZ" || z.CVK != (WrappedKey{"W-cvk", "K-CVK"}) || z.ZPK != (WrappedKey{"W-zpk", "K-ZPK"}) {
		t.Fatalf("exchange: %+v %v", z, err)
	}
	taken = true
	if z, err = h.ExchangeZoneKeys(context.Background(), "ABCD"); err != nil || z.CVK.Wrapped != "W-cvk" {
		t.Fatalf("ZMK already in the module: %+v %v", z, err)
	}
	if !strings.Contains(strings.Join(calls, ","), "POST /v1/keys/import zmk-iss") {
		t.Errorf("calls: %v", calls)
	}
}
