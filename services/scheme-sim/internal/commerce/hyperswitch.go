package commerce

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acquirer"
)

// Hyperswitch is the PSP: one merchant account for each seller, each with the platform's card acquirer as
// connector under a key of the seller's own, so the network sees each seller by name.
type Hyperswitch struct {
	URL, AdminKey string
	AcquirerKey   string // the platform's credential at the acquirer; each seller gets one derived from it
	Connector     string // connector_name
	HTTP          *http.Client
	mu            sync.Mutex
	keys          map[string]string // merchant -> this process's API key
}

func (h *Hyperswitch) call(ctx context.Context, method, path string, body any, header, key string) (int, map[string]any, []any, error) {
	var rd io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return 0, nil, nil, err
		}
		rd = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimSuffix(h.URL, "/")+path, rd)
	if err != nil {
		return 0, nil, nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set(header, key)
	c := h.HTTP
	if c == nil {
		c = &http.Client{Timeout: 30 * time.Second}
	}
	r, err := c.Do(req)
	if err != nil {
		return 0, nil, nil, err
	}
	defer r.Body.Close()
	var v any
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&v); err != nil && r.StatusCode < 500 {
		return 0, nil, nil, fmt.Errorf("hyperswitch %s %s: HTTP %d without JSON", method, path, r.StatusCode)
	}
	if r.StatusCode >= 500 || r.StatusCode == 429 {
		return 0, nil, nil, fmt.Errorf("hyperswitch %s %s: HTTP %d", method, path, r.StatusCode)
	}
	o, _ := v.(map[string]any)
	l, _ := v.([]any)
	return r.StatusCode, o, l, nil
}

func (h *Hyperswitch) admin(ctx context.Context, method, path string, body any) (int, map[string]any, []any, error) {
	return h.call(ctx, method, path, body, "Authorization", "admin-api-key="+h.AdminKey)
}

func why(o map[string]any) string {
	if e, ok := o["error"].(map[string]any); ok {
		s, _ := e["message"].(string)
		return s
	}
	s, _ := o["error_message"].(string)
	return s
}

func exists(o map[string]any) bool {
	m := strings.ToLower(why(o))
	return strings.Contains(m, "already exists") || strings.Contains(m, "duplicate")
}

// Onboard makes the seller's merchant account and connector, or finds them.
func (h *Hyperswitch) Onboard(ctx context.Context, merchant, name string) error {
	return h.Open(ctx, merchant, name, acquirer.SubMerchantKey(h.AcquirerKey, name), false)
}

// Open makes a merchant account whose payments go to the acquirer under connectorKey, which stands for that name
// (acquirer.SubMerchantKey), or finds it. cards: it has a card form besides agents' network tokens.
func (h *Hyperswitch) Open(ctx context.Context, merchant, name, connectorKey string, cards bool) error {
	// a merchant that does not exist answers 401 here, not 404 (ADR-030's runs): create it unless it was found
	code, _, _, err := h.admin(ctx, "GET", "/accounts/"+merchant, nil)
	if err != nil {
		return err
	}
	if code != 200 {
		code, o, _, err := h.admin(ctx, "POST", "/accounts", map[string]any{"merchant_id": merchant, "merchant_name": name})
		if err != nil {
			return err
		}
		if code/100 != 2 && !exists(o) {
			return fmt.Errorf("hyperswitch: merchant %s: HTTP %d %s", merchant, code, why(o))
		}
	}
	key, err := h.key(ctx, merchant)
	if err != nil {
		return err
	}
	path := "/account/" + merchant + "/connectors"
	code, _, l, err := h.admin(ctx, "GET", path, nil)
	if err == nil && code == 401 {
		_, _, l, err = h.call(ctx, "GET", path, nil, "api-key", key)
	}
	if err != nil {
		return err
	}
	for _, c := range l {
		if m, ok := c.(map[string]any); ok && m["connector_name"] == h.Connector {
			return nil
		}
	}
	methods := []any{enabled("network_token", "network_token")}
	if cards {
		methods = append(methods, enabled("card", "credit", "debit"))
	}
	body := map[string]any{"connector_type": "payment_processor", "connector_name": h.Connector, "test_mode": true, "disabled": false,
		"connector_account_details": map[string]any{"auth_type": "HeaderKey", "api_key": connectorKey},
		"payment_methods_enabled":   methods}
	code, o, _, err := h.admin(ctx, "POST", path, body)
	if err == nil && code == 401 {
		code, o, _, err = h.call(ctx, "POST", path, body, "api-key", key)
	}
	if err != nil {
		return err
	}
	if code/100 != 2 && !exists(o) {
		return fmt.Errorf("hyperswitch: connector of %s: HTTP %d %s", merchant, code, why(o))
	}
	return nil
}

// enabled is one payment method a connector takes, with its kinds.
func enabled(method string, kinds ...string) map[string]any {
	var l []any
	for _, k := range kinds {
		l = append(l, map[string]any{"payment_method_type": k, "minimum_amount": 1, "maximum_amount": maxPrice, "recurring_enabled": false, "installment_payment_enabled": false})
	}
	return map[string]any{"payment_method": method, "payment_method_types": l}
}

func (h *Hyperswitch) key(ctx context.Context, merchant string) (string, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if k := h.keys[merchant]; k != "" {
		return k, nil
	}
	code, o, _, err := h.admin(ctx, "POST", "/api_keys/"+merchant, map[string]any{"name": "commerce-engine", "expiration": "never"})
	if err != nil {
		return "", err
	}
	k, _ := o["api_key"].(string)
	if k == "" {
		return "", fmt.Errorf("hyperswitch: no API key for %s: HTTP %d", merchant, code)
	}
	if h.keys == nil {
		h.keys = map[string]string{}
	}
	h.keys[merchant] = k
	return k, nil
}

func (h *Hyperswitch) as(ctx context.Context, merchant, method, path string, body any) (int, map[string]any, error) {
	k, err := h.key(ctx, merchant)
	if err != nil {
		return 0, nil, err
	}
	code, o, _, err := h.call(ctx, method, path, body, "api-key", k)
	return code, o, err
}

func status(o map[string]any) Status {
	switch o["status"] {
	case "requires_capture":
		return StatusAuthorised
	case "succeeded":
		return StatusCaptured
	case "failed", "cancelled", "expired", "requires_payment_method":
		return StatusEnded
	}
	return StatusPending
}

func (h *Hyperswitch) Authorise(ctx context.Context, merchant, id string, amount int64, currency string, c Credential) (Status, string, error) {
	eci := c.ECI
	if eci == "" {
		eci = "07"
	}
	code, o, err := h.as(ctx, merchant, "POST", "/payments", map[string]any{"payment_id": id, "amount": amount, "currency": currency, "confirm": true,
		"capture_method": "manual", "authentication_type": "no_three_ds", "description": "agentic commerce order", "payment_method": "network_token",
		"payment_method_type": "network_token", "payment_method_data": map[string]any{"network_token": map[string]any{"network_token": c.Token,
			"token_exp_month": c.ExpMonth, "token_exp_year": c.ExpYear, "token_cryptogram": c.Cryptogram, "eci": eci}}})
	if err != nil {
		return "", "", err
	}
	if code/100 != 2 {
		return StatusEnded, why(o), nil
	}
	return status(o), why(o), nil
}

func (h *Hyperswitch) Lookup(ctx context.Context, merchant, id string) (Status, error) {
	code, o, err := h.as(ctx, merchant, "GET", "/payments/"+id+"?force_sync=true", nil)
	switch {
	case err != nil:
		return "", err
	case code == 404:
		return StatusNone, nil
	case code != 200:
		return "", fmt.Errorf("hyperswitch: payment %s: HTTP %d %s", id, code, why(o))
	}
	return status(o), nil
}

// step runs capture or cancel on an authorised payment and answers where the payment is afterwards.
func (h *Hyperswitch) step(ctx context.Context, merchant, id, what string, body any) (Status, error) {
	st, err := h.Lookup(ctx, merchant, id)
	if err != nil || st != StatusAuthorised {
		return st, err
	}
	code, o, err := h.as(ctx, merchant, "POST", "/payments/"+id+"/"+what, body)
	if err != nil {
		return "", err
	}
	if code != 200 {
		return "", fmt.Errorf("hyperswitch: %s of %s: HTTP %d %s", what, id, code, why(o))
	}
	return status(o), nil
}

func (h *Hyperswitch) Capture(ctx context.Context, merchant, id string) (Status, error) {
	return h.step(ctx, merchant, id, "capture", map[string]any{})
}

func (h *Hyperswitch) Void(ctx context.Context, merchant, id string) (Status, error) {
	return h.step(ctx, merchant, id, "cancel", map[string]any{"cancellation_reason": "basket not placed"})
}

func (h *Hyperswitch) Refund(ctx context.Context, merchant, refund, payment string, amount int64) error {
	code, o, err := h.as(ctx, merchant, "POST", "/refunds", map[string]any{"payment_id": payment, "refund_id": refund, "amount": amount, "refund_type": "instant"})
	if err != nil {
		return err
	}
	if code/100 != 2 && exists(o) {
		if code, o, err = h.as(ctx, merchant, "GET", "/refunds/"+refund, nil); err != nil {
			return err
		}
	}
	switch {
	case code/100 != 2:
		return fmt.Errorf("%w: HTTP %d %s", ErrRefused, code, why(o))
	case o["status"] == "succeeded":
		return nil
	case o["status"] == "failed":
		return fmt.Errorf("%w: %s", ErrRefused, why(o))
	}
	return fmt.Errorf("hyperswitch: refund %s is %v", refund, o["status"])
}
