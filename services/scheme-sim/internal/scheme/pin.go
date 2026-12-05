package scheme

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"time"
)

// PINTranslator re-encrypts a PIN block (ISO 9564 format 0, hex) from the acquirer's zone PIN key to the issuer's,
// inside the security module: the PIN is never in clear at the network (ADR-026).
// fromKey names the acquirer's zone key the block is under (a dynamic-key-exchange generation, field 53); "" means the
// configured default.
type PINTranslator interface {
	TranslatePIN(ctx context.Context, pinBlock, pan, fromKey string) (string, error)
}

// HSMPINTranslator calls services/hsm /v1/pin/translate with two ZPK labels (PIN_TRANSLATE=from:to, e.g.
// zpk-acq:zpk).
type HSMPINTranslator struct {
	URL, From, To string
	HTTP          *http.Client
}

// NewHSMPINTranslator parses "from:to".
func NewHSMPINTranslator(url, spec string) (*HSMPINTranslator, error) {
	from, to, ok := strings.Cut(spec, ":")
	if !ok || from == "" || to == "" || from == to {
		return nil, fmt.Errorf("PIN_TRANSLATE: from:to (two ZPK labels)")
	}
	return &HSMPINTranslator{URL: url, From: from, To: to, HTTP: &http.Client{Timeout: 2 * time.Second}}, nil
}

func (h *HSMPINTranslator) TranslatePIN(ctx context.Context, pinBlock, pan, fromKey string) (string, error) {
	if fromKey == "" {
		fromKey = h.From
	}
	b, _ := json.Marshal(map[string]string{"pinBlock": pinBlock, "pan": pan, "from": fromKey, "to": h.To})
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, h.URL+"/v1/pin/translate", bytes.NewReader(b))
	req.Header.Set("content-type", "application/json")
	r, err := h.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer r.Body.Close()
	var out map[string]string
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 || out["pinBlock"] == "" {
		return "", fmt.Errorf("hsm /v1/pin/translate: HTTP %d %s", r.StatusCode, out["error"])
	}
	return strings.ToUpper(out["pinBlock"]), nil
}

// ZoneKeys makes the acquirer's zone PIN keys for dynamic key exchange (ADR-031): each new key is generated in the
// network's security module under a generation label and leaves it only under the zone master key the two modules
// share, for the acquirer's module to take in.
type ZoneKeys interface {
	NewZoneKey(ctx context.Context, gen int64) (wrapped, kcv string, err error)
	Label(gen int64) string
}

// HSMZoneKeys calls services/hsm /v1/keys/generate-under-zmk (ZMK label ZMK, keys Prefix-g<generation>).
type HSMZoneKeys struct {
	URL, ZMK, Prefix string
	HTTP             *http.Client
}

func NewHSMZoneKeys(url, zmk, prefix string) *HSMZoneKeys {
	if zmk == "" {
		zmk = "zmk-acq"
	}
	if prefix == "" {
		prefix = "zpk-acq"
	}
	return &HSMZoneKeys{URL: strings.TrimRight(url, "/"), ZMK: zmk, Prefix: prefix, HTTP: &http.Client{Timeout: 3 * time.Second}}
}

func (z *HSMZoneKeys) Label(gen int64) string { return fmt.Sprintf("%s-g%d", z.Prefix, gen) }

func (z *HSMZoneKeys) NewZoneKey(ctx context.Context, gen int64) (string, string, error) {
	b, _ := json.Marshal(map[string]string{"zmk": z.ZMK, "type": "ZPK", "label": z.Label(gen)})
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, z.URL+"/v1/keys/generate-under-zmk", bytes.NewReader(b))
	req.Header.Set("content-type", "application/json")
	r, err := z.HTTP.Do(req)
	if err != nil {
		return "", "", err
	}
	defer r.Body.Close()
	var out map[string]string
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 || out["wrapped"] == "" {
		return "", "", fmt.Errorf("hsm /v1/keys/generate-under-zmk: HTTP %d %s", r.StatusCode, out["error"])
	}
	return strings.ToUpper(out["wrapped"]), strings.ToUpper(out["kcv"]), nil
}
