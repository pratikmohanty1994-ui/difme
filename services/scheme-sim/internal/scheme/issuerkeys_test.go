package scheme

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

// The network side of the network/issuer key exchange (ADR-031): its ZMK goes to the issuer wrapped to the issuer's
// key exchange key, and the issuer's CVK and ZPK come back under it into the network's module; a ZMK mismatch stops it,
// keys already there are fine.
func TestIssuerKeyExchange(t *testing.T) {
	imported := map[string]map[string]string{}
	net := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in map[string]string
		_ = json.NewDecoder(r.Body).Decode(&in)
		switch r.URL.Path {
		case "/v1/keys/export":
			if in["key"] != "zmk-iss" || in["publicKey"] != "ISSUER-KEX" {
				w.WriteHeader(400)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]string{"wrapped": "ZMK-WRAPPED", "kcv": "ABC123"})
		case "/v1/keys/import-under-zmk":
			if imported[in["label"]] != nil {
				w.WriteHeader(400)
				_ = json.NewEncoder(w).Encode(map[string]string{"error": "label taken"})
				return
			}
			imported[in["label"]] = in
			_ = json.NewEncoder(w).Encode(map[string]string{"kcv": in["kcv"]})
		}
	}))
	defer net.Close()
	zmkKcv := "ABC123"
	issuer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/v1/keys/kex":
			_ = json.NewEncoder(w).Encode(map[string]string{"x5c": "ISSUER-KEX"})
		case "/v1/keys/exchange":
			var in map[string]string
			_ = json.NewDecoder(r.Body).Decode(&in)
			if in["zmk"] != "ZMK-WRAPPED" {
				w.WriteHeader(400)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"zmkKcv": zmkKcv, "cvk": map[string]string{"wrapped": "C", "kcv": "CK"},
				"zpk": map[string]string{"wrapped": "Z", "kcv": "ZK"}})
		}
	}))
	defer issuer.Close()
	x := NewIssuerKeyExchange(NewIssuerClient(issuer.URL), net.URL)
	if kcv, err := x.Run(context.Background()); err != nil || kcv != "CK" {
		t.Fatalf("exchange: %q %v", kcv, err)
	}
	if imported["cvk"]["type"] != "CVK" || imported["cvk"]["zmk"] != "zmk-iss" || imported["zpk-iss"]["wrapped"] != "Z" {
		t.Fatalf("imports: %v", imported)
	}
	if _, err := x.Run(context.Background()); err != nil {
		t.Fatalf("again (keys already in the module): %v", err)
	}
	zmkKcv = "FFFFFF"
	if _, err := x.Run(context.Background()); err == nil {
		t.Fatal("a ZMK mismatch must stop the exchange")
	}
}
