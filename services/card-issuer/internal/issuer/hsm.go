package issuer

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"time"
)

// HSMClient calls services/hsm (keys by label: cvk, dcvv2, zpk, pvk, aes-pin). The mesh authorises this caller.
type HSMClient struct {
	URL  string
	HTTP *http.Client
	PVKI string // PVV key index
}

func NewHSMClient(url string) *HSMClient {
	return &HSMClient{URL: url, HTTP: &http.Client{Timeout: 3 * time.Second}, PVKI: "1"}
}

func (h *HSMClient) call(ctx context.Context, path string, in map[string]string, field string) (string, error) {
	out, err := h.callAll(ctx, path, in)
	return out[field], err
}

func (h *HSMClient) callAll(ctx context.Context, path string, in map[string]string) (map[string]string, error) {
	b, _ := json.Marshal(in)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, h.URL+path, bytes.NewReader(b))
	req.Header.Set("content-type", "application/json")
	r, err := h.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out map[string]string
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 {
		return nil, fmt.Errorf("hsm %s: HTTP %d %s", path, r.StatusCode, out["error"])
	}
	return out, nil
}

func (h *HSMClient) CVV2(ctx context.Context, pan, expiry string) (string, error) {
	return h.call(ctx, "/v1/cvv2", map[string]string{"pan": pan, "expiry": expiry}, "cvv2")
}

func (h *HSMClient) VerifyCVV2(ctx context.Context, pan, expiry, cvv2 string) (bool, error) {
	v, err := h.call(ctx, "/v1/cvv2/verify", map[string]string{"pan": pan, "expiry": expiry, "cvv2": cvv2}, "valid")
	return v == "true", err
}

func (h *HSMClient) DCVV2(ctx context.Context, pan string) (string, error) {
	return h.call(ctx, "/v1/dcvv2", map[string]string{"pan": pan}, "code")
}

func (h *HSMClient) VerifyDCVV2(ctx context.Context, pan, code string) (bool, error) {
	v, err := h.call(ctx, "/v1/dcvv2/verify", map[string]string{"pan": pan, "code": code}, "valid")
	return v == "true", err
}

func (h *HSMClient) PINFromApp(ctx context.Context, pan, iso4Hex string) (string, error) {
	v, err := h.call(ctx, "/v1/pin/iso4-to-zpk", map[string]string{"pan": pan, "pinBlock": iso4Hex, "rejectWeak": "true"}, "pinBlock")
	if err != nil && strings.Contains(err.Error(), "HTTP 422") {
		return "", ErrWeakPIN
	}
	return v, err
}

func (h *HSMClient) GeneratePIN(ctx context.Context, pan string) (string, string, error) {
	b, _ := json.Marshal(map[string]string{"pan": pan})
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, h.URL+"/v1/pin/generate", bytes.NewReader(b))
	r, err := h.HTTP.Do(req)
	if err != nil {
		return "", "", err
	}
	defer r.Body.Close()
	var out map[string]string
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 {
		return "", "", fmt.Errorf("hsm /v1/pin/generate: HTTP %d", r.StatusCode)
	}
	return out["pinBlock"], out["appPinBlock"], nil
}

func (h *HSMClient) PVV(ctx context.Context, pan, block string) (string, error) {
	return h.call(ctx, "/v1/pin/pvv", map[string]string{"pan": pan, "pinBlock": block, "pvki": h.PVKI}, "pvv")
}

func (h *HSMClient) VerifyPVV(ctx context.Context, pan, block, pvv string) (bool, error) {
	v, err := h.call(ctx, "/v1/pin/verify-pvv", map[string]string{"pan": pan, "pinBlock": block, "pvki": h.PVKI, "pvv": pvv}, "valid")
	return v == "true", err
}

func (h *HSMClient) VerifyAC(ctx context.Context, c chipAC) (string, bool, error) {
	out, err := h.callAll(ctx, "/v1/arqc/verify", map[string]string{"cvn": c.CVN, "pan": c.PAN, "psn": c.PSN, "arqc": c.AC, "atc": c.ATC,
		"upn": c.UN, "txnData": c.TxnData, "arc": c.ARC})
	if err != nil {
		return "", false, err
	}
	return out["arpc"], out["valid"] == "true", nil
}

func (h *HSMClient) ScriptMAC(ctx context.Context, c chipAC, command string) (string, error) {
	return h.call(ctx, "/v1/script/mac", map[string]string{"cvn": c.CVN, "pan": c.PAN, "psn": c.PSN, "atc": c.ATC, "arqc": c.AC,
		"command": command}, "mac")
}

func (h *HSMClient) PINChangeScript(ctx context.Context, c chipAC, pinBlock string) (string, string, string, error) {
	out, err := h.callAll(ctx, "/v1/script/pin-change", map[string]string{"cvn": c.CVN, "pan": c.PAN, "psn": c.PSN, "atc": c.ATC,
		"arqc": c.AC, "pinBlock": pinBlock})
	if err != nil {
		return "", "", "", err
	}
	return out["header"], out["data"], out["mac"], nil
}

func (h *HSMClient) VerifyTrackCVV(ctx context.Context, pan, expiry, serviceCode, cvv string) (bool, error) {
	v, err := h.call(ctx, "/v1/cvv/verify", map[string]string{"pan": pan, "expiry": expiry, "serviceCode": serviceCode, "cvv": cvv}, "valid")
	return v == "true", err
}

func (h *HSMClient) VerifyDCVV(ctx context.Context, pan, expiry, serviceCode, atc, dcvv string) (bool, error) {
	v, err := h.call(ctx, "/v1/dcvv/verify", map[string]string{"pan": pan, "expiry": expiry, "serviceCode": serviceCode, "atc": atc,
		"dcvv": dcvv}, "valid")
	return v == "true", err
}

func (h *HSMClient) VerifyCVC3(ctx context.Context, pan, psn, atc, un, template, cvc3 string) (bool, error) {
	v, err := h.call(ctx, "/v1/cvc3/verify", map[string]string{"pan": pan, "psn": psn, "atc": atc, "upn": un, "track": template,
		"cvc3": cvc3}, "valid")
	return v == "true", err
}

func (h *HSMClient) RevealPIN(ctx context.Context, pan, iso4Hex, appKeyHex string) (string, error) {
	v, err := h.call(ctx, "/v1/pin/reveal", map[string]string{"pan": pan, "pinBlock": iso4Hex, "appKey": appKeyHex}, "jwe")
	if err != nil && strings.Contains(err.Error(), "HTTP 400") {
		return "", fmt.Errorf("%w: app key not accepted by the security module", ErrInvalid)
	}
	return v, err
}

// Index, Seal and Open make HSMClient the card vault (keys card-index and card-vault in the security module).
func (h *HSMClient) Index(ctx context.Context, pan string) (string, error) {
	return h.call(ctx, "/v1/hmac", map[string]string{"key": "card-index", "data": hex.EncodeToString([]byte("pan|" + pan))}, "mac")
}

func (h *HSMClient) Seal(ctx context.Context, cardID, pan string) (string, error) {
	return h.call(ctx, "/v1/data/encrypt", map[string]string{"key": "card-vault", "data": hex.EncodeToString([]byte(pan)),
		"aad": hex.EncodeToString([]byte(cardID))}, "ciphertext")
}

func (h *HSMClient) Open(ctx context.Context, cardID, sealed string) (string, error) {
	v, err := h.call(ctx, "/v1/data/decrypt", map[string]string{"key": "card-vault", "ciphertext": sealed, "aad": hex.EncodeToString([]byte(cardID))}, "data")
	if err != nil {
		return "", err
	}
	b, err := hex.DecodeString(v)
	return string(b), err
}
