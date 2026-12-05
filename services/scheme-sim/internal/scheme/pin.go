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
type PINTranslator interface {
	TranslatePIN(ctx context.Context, pinBlock, pan string) (string, error)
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

func (h *HSMPINTranslator) TranslatePIN(ctx context.Context, pinBlock, pan string) (string, error) {
	b, _ := json.Marshal(map[string]string{"pinBlock": pinBlock, "pan": pan, "from": h.From, "to": h.To})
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
