package adapter

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"
)

// Terminal is the acquirer's side of terminal security (ADR-026), done in the acquirer's security module: a PIN pad's
// AES DUKPT PIN block (ISO 9564 format 4, by its KSN) is translated to format 0 under the acquirer's ZPK for field
// 52, and point-to-point encrypted track 2 (AES DUKPT data key, same KSN) is decrypted to field 35. The BDK never
// leaves the module; clear track 2 exists only in this process for the ISO 8583 message.
type Terminal struct {
	URL, BDK string
	ZMK      string // zone master key shared with the network's module (default zmk-acq)
	HTTP     *http.Client

	mu  sync.RWMutex
	zpk string // the zone PIN key in use: the default label, or the latest dynamically exchanged generation
}

func NewTerminal(url, zpk, bdk string) *Terminal {
	if zpk == "" {
		zpk = "zpk-acq"
	}
	if bdk == "" {
		bdk = "bdk-aes"
	}
	return &Terminal{URL: strings.TrimRight(url, "/"), zpk: zpk, BDK: bdk, ZMK: "zmk-acq", HTTP: &http.Client{Timeout: 3 * time.Second}}
}

// ZPK is the label of the zone PIN key field 52 is under now.
func (t *Terminal) ZPK() string {
	t.mu.RLock()
	defer t.mu.RUnlock()
	return t.zpk
}

var ErrTerminal = errors.New("terminal data")

// Apply rewrites a terminal request in place: decrypts track 2 (setting PAN and expiry from it) and translates the
// DUKPT PIN block. A request without a KSN is left alone.
func (t *Terminal) Apply(ctx context.Context, a *AuthRequest) error {
	if a.KSN == "" {
		if a.EncryptedTrack2 != "" {
			return fmt.Errorf("%w: encryptedTrack2 needs a ksn", ErrTerminal)
		}
		return nil
	}
	if t == nil {
		return fmt.Errorf("%w: no acquirer security module configured", ErrTerminal)
	}
	if a.EncryptedTrack2 != "" {
		out, err := t.call(ctx, "/v1/p2pe/decrypt", map[string]string{"bdk": t.BDK, "ksn": a.KSN, "data": a.EncryptedTrack2})
		if err != nil {
			return err
		}
		raw, err := hex.DecodeString(out["data"])
		if err != nil {
			return fmt.Errorf("%w: track 2", ErrTerminal)
		}
		tr := string(raw)
		i := strings.IndexAny(tr, "=D")
		if i < 12 || len(tr) < i+5 {
			return fmt.Errorf("%w: track 2 layout", ErrTerminal)
		}
		if a.PAN != "" && a.PAN != tr[:i] {
			return fmt.Errorf("%w: PAN differs from track 2", ErrTerminal)
		}
		a.PAN, a.Track2, a.EncryptedTrack2 = tr[:i], strings.Replace(tr, "D", "=", 1), ""
		if a.Expiry == "" {
			a.Expiry = tr[i+1 : i+5]
		}
	}
	if a.PINBlock != "" {
		out, err := t.call(ctx, "/v1/pin/dukpt-aes-to-zpk", map[string]string{"bdk": t.BDK, "zpk": t.ZPK(), "ksn": a.KSN, "pinBlock": a.PINBlock, "pan": a.PAN})
		if err != nil {
			return err
		}
		a.PINBlock = out["pinBlock"]
	}
	a.KSN = ""
	return nil
}

func (t *Terminal) call(ctx context.Context, path string, in map[string]string) (map[string]string, error) {
	b, _ := json.Marshal(in)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, t.URL+path, bytes.NewReader(b))
	req.Header.Set("Content-Type", "application/json")
	resp, err := t.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	var out map[string]string
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil || resp.StatusCode != 200 {
		return nil, fmt.Errorf("%w: security module %s: HTTP %d", ErrTerminal, path, resp.StatusCode)
	}
	return out, nil
}

// ImportZMK brings the zone master key into the acquirer's module from the network's, once (ADR-031: one module per
// entity): the network module wraps it RSA-OAEP to the acquirer module's key exchange key, which imports it under the
// same label; both sides report the same check value. Zone PIN keys then come under it (dynamic key exchange,
// Client.KeyChange). An error with a ZMK already there (label taken) is harmless.
func (t *Terminal) ImportZMK(ctx context.Context, networkHSM string) (string, error) {
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, t.URL+"/v1/certs/kex-rsa", nil)
	resp, err := t.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	var cert map[string]string
	err = json.NewDecoder(resp.Body).Decode(&cert)
	resp.Body.Close()
	if err != nil || cert["x5c"] == "" {
		return "", fmt.Errorf("%w: acquirer module has no kex-rsa key", ErrTerminal)
	}
	net := &Terminal{URL: strings.TrimRight(networkHSM, "/"), HTTP: t.HTTP}
	w, err := net.call(ctx, "/v1/keys/export", map[string]string{"key": t.ZMK, "type": "ZMK", "publicKey": cert["x5c"]})
	if err != nil {
		return "", err
	}
	got, err := t.call(ctx, "/v1/keys/import", map[string]string{"label": t.ZMK, "type": "ZMK", "wrapped": w["wrapped"]})
	if err != nil {
		return "", fmt.Errorf("%w (already imported?)", err)
	}
	if got["kcv"] != w["kcv"] {
		return "", fmt.Errorf("%w: zone master key check values differ", ErrTerminal)
	}
	return got["kcv"], nil
}

// UseZoneKey takes a zone PIN key sent under the ZMK into the acquirer's module (its check value must match) and
// makes it the key field 52 is translated to from now on.
func (t *Terminal) UseZoneKey(ctx context.Context, label, wrapped, kcv string) error {
	got, err := t.call(ctx, "/v1/keys/import-under-zmk", map[string]string{"zmk": t.ZMK, "type": "ZPK", "label": label, "wrapped": wrapped, "kcv": kcv})
	if err != nil {
		return err
	}
	if !strings.EqualFold(got["kcv"], kcv) {
		return fmt.Errorf("%w: zone PIN key check values differ", ErrTerminal)
	}
	t.mu.Lock()
	t.zpk = label
	t.mu.Unlock()
	return nil
}
