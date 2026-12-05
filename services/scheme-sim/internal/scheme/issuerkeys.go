package scheme

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
)

// IssuerKeyExchange is the network side of the network/issuer key exchange (ADR-031: each has its own security
// module). The network's module wraps its zone master key with the issuer (ZMK, label zmk-iss) RSA-OAEP to the issuer
// module's key exchange key; the issuer host takes it into its module and answers its CVK and zone PIN key under it;
// the network's module takes those in (labels CVK and ZPK): CAVV/TAVV checks and PIN translation to the issuer then
// run in the network's own module. Idempotent: keys already in the module stay, so it can run on a timer and heals a
// restart of either module.
type IssuerKeyExchange struct {
	Issuer     *IssuerClient
	NetworkHSM string
	ZMK        string // network module label of the ZMK with this issuer (zmk-iss)
	CVK, ZPK   string // labels the network gives the issuer's keys (cvk, zpk-iss)
}

func NewIssuerKeyExchange(issuer *IssuerClient, networkHSM string) *IssuerKeyExchange {
	return &IssuerKeyExchange{Issuer: issuer, NetworkHSM: strings.TrimRight(networkHSM, "/"), ZMK: "zmk-iss", CVK: "cvk", ZPK: "zpk-iss"}
}

type wrappedKey struct {
	Wrapped string `json:"wrapped"`
	KCV     string `json:"kcv"`
}

func (x *IssuerKeyExchange) hsm(ctx context.Context, path string, in map[string]string) (map[string]string, error) {
	b, _ := json.Marshal(in)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, x.NetworkHSM+path, bytes.NewReader(b))
	req.Header.Set("content-type", "application/json")
	r, err := x.Issuer.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out map[string]string
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 {
		return out, fmt.Errorf("network hsm %s: HTTP %d %s", path, r.StatusCode, out["error"])
	}
	return out, nil
}

// Run does one exchange; it returns the CVK's check value.
func (x *IssuerKeyExchange) Run(ctx context.Context) (string, error) {
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, x.Issuer.URL+"/v1/keys/kex", nil)
	r, err := x.Issuer.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	var kex map[string]string
	err = json.NewDecoder(r.Body).Decode(&kex)
	r.Body.Close()
	if err != nil || r.StatusCode != 200 || kex["x5c"] == "" {
		return "", fmt.Errorf("issuer key exchange key: HTTP %d", r.StatusCode)
	}
	zmk, err := x.hsm(ctx, "/v1/keys/export", map[string]string{"key": x.ZMK, "type": "ZMK", "publicKey": kex["x5c"]})
	if err != nil {
		return "", err
	}
	var z struct {
		ZMKKCV string     `json:"zmkKcv"`
		CVK    wrappedKey `json:"cvk"`
		ZPK    wrappedKey `json:"zpk"`
	}
	if err := x.Issuer.post(ctx, "/v1/keys/exchange", map[string]string{"zmk": zmk["wrapped"]}, &z); err != nil {
		return "", err
	}
	if z.ZMKKCV != "" && !strings.EqualFold(z.ZMKKCV, zmk["kcv"]) {
		return "", fmt.Errorf("issuer took in a different ZMK (check value %s, ours %s)", z.ZMKKCV, zmk["kcv"])
	}
	for _, k := range []struct {
		label, typ string
		key        wrappedKey
	}{{x.CVK, "CVK", z.CVK}, {x.ZPK, "ZPK", z.ZPK}} {
		_, err := x.hsm(ctx, "/v1/keys/import-under-zmk", map[string]string{"zmk": x.ZMK, "type": k.typ, "label": k.label, "wrapped": k.key.Wrapped, "kcv": k.key.KCV})
		if err != nil && !strings.Contains(err.Error(), "label taken") {
			return "", fmt.Errorf("%s: %w", k.label, err)
		}
	}
	return z.CVK.KCV, nil
}
