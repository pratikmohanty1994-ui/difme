package commerce

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// A2A reads payments on the account-to-account rail (upi-sim: simulated), and gives them back.
type A2A struct {
	URL  string
	HTTP *http.Client
}

func (a *A2A) call(ctx context.Context, method, path string, body, out any) (int, error) {
	b, err := json.Marshal(body)
	if err != nil {
		return 0, err
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimSuffix(a.URL, "/")+"/a2a/v1/"+path, bytes.NewReader(b))
	if err != nil {
		return 0, err
	}
	c := a.HTTP
	if c == nil {
		c = &http.Client{Timeout: 10 * time.Second}
	}
	r, err := c.Do(req)
	if err != nil {
		return 0, err
	}
	defer r.Body.Close()
	if r.StatusCode >= 500 {
		return 0, fmt.Errorf("a2a rail: HTTP %d", r.StatusCode)
	}
	if r.StatusCode == 200 && out != nil {
		return 200, json.NewDecoder(io.LimitReader(r.Body, 4<<20)).Decode(out)
	}
	return r.StatusCode, nil
}

func (a *A2A) Payment(ctx context.Context, mandate, id string) (*RailPayment, error) {
	var m struct{ Currency string }
	var l struct {
		Instructions []struct {
			ID          string `json:"instruction_id"`
			State       string `json:"state"`
			Payee       string `json:"payee"`
			AmountMinor int64  `json:"amount_minor"`
		}
	}
	for path, out := range map[string]any{"mandates/" + mandate: &m, "mandates/" + mandate + "/instructions": &l} {
		code, err := a.call(ctx, "GET", path, nil, out)
		if err != nil {
			return nil, err
		}
		if code != 200 {
			return nil, nil
		}
	}
	for _, i := range l.Instructions {
		if i.ID == id {
			return &RailPayment{State: i.State, Payee: i.Payee, Currency: m.Currency, AmountMinor: i.AmountMinor}, nil
		}
	}
	return nil, nil
}

func (a *A2A) Refund(ctx context.Context, mandate, id, refund string, amount int64) error {
	code, err := a.call(ctx, "POST", "mandates/"+mandate+"/instructions/"+id+"/refunds", map[string]any{"refund_id": refund, "amount_minor": amount}, nil)
	if err == nil && code != 200 {
		err = fmt.Errorf("%w: a2a rail HTTP %d", ErrRefused, code)
	}
	return err
}

func (a *A2A) Pay(ctx context.Context, id, payee, currency string, amount int64) error {
	code, err := a.call(ctx, "POST", "payouts", map[string]any{"payout_id": id, "payee": payee, "currency": currency, "amount_minor": amount}, nil)
	if err == nil && code != 200 {
		err = fmt.Errorf("%w: a2a rail HTTP %d", ErrRefused, code)
	}
	return err
}
