package commerce

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// Assistants that cannot sign requests: the customer signs in at the open-finance gateway and gives them a bearer token for
// this server alone. The engine asks for the basket's payment itself, the customer confirms it in their bank app, and the
// basket is placed then, whether or not the assistant comes back.

// Assistants is the gateway's side of it.
type Assistants interface {
	Session(ctx context.Context, token string) (string, error)                                                        // whose token; errNotSignedIn
	Pay(ctx context.Context, token, payee string, amount int64, currency string) (mandate, payment string, err error) // once per payee
	Payment(ctx context.Context, session, payee string) (mandate, payment string, err error)                          // "" when it was never asked for
}

var errNotSignedIn = problem(401, "invalid_token", "unknown or expired access token")

type bearerKey struct{}

// AssistantGateway is open-finance-gw's internal side.
type AssistantGateway struct {
	URL  string
	HTTP *http.Client
}

func (g *AssistantGateway) call(ctx context.Context, method, path string, body any) (int, map[string]any, error) {
	b, err := json.Marshal(body)
	if err != nil {
		return 0, nil, err
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimSuffix(g.URL, "/")+"/internal/assistant/"+path, bytes.NewReader(b))
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	c := g.HTTP
	if c == nil {
		c = &http.Client{Timeout: 10 * time.Second}
	}
	r, err := c.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer r.Body.Close()
	if r.StatusCode >= 500 {
		return 0, nil, fmt.Errorf("open-finance gateway: HTTP %d", r.StatusCode)
	}
	var out map[string]any
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&out); err != nil {
		return 0, nil, fmt.Errorf("open-finance gateway: %w", err)
	}
	return r.StatusCode, out, nil
}

func (g *AssistantGateway) Session(ctx context.Context, token string) (string, error) {
	code, out, err := g.call(ctx, "POST", "session", map[string]any{"token": token})
	if err != nil {
		return "", err
	}
	s, _ := out["session"].(string)
	if code != 200 || !strings.HasPrefix(s, "assistant:") {
		return "", errNotSignedIn
	}
	return s, nil
}

func ids(out map[string]any) (string, string, error) {
	m, _ := out["mandate_id"].(string)
	p, _ := out["payment_id"].(string)
	if !refRe.MatchString(m) || !refRe.MatchString(p) {
		return "", "", errors.New("open-finance gateway: no payment in the answer")
	}
	return m, p, nil
}

func (g *AssistantGateway) Pay(ctx context.Context, token, payee string, amount int64, currency string) (string, string, error) {
	code, out, err := g.call(ctx, "POST", "payments", map[string]any{"token": token, "payee": payee, "amount_minor": amount, "currency": currency})
	switch {
	case err != nil:
		return "", "", err
	case code == 401:
		return "", "", errNotSignedIn
	case code == 422 && out["limit"] != nil:
		return "", "", problem(422, "over_budget", "the customer's permission does not cover this payment (%v)", out["limit"])
	case code != 201 && code != 202:
		return "", "", problem(422, "payment_refused", "the bank did not take the payment")
	}
	return ids(out)
}

func (g *AssistantGateway) Payment(ctx context.Context, session, payee string) (string, string, error) {
	code, out, err := g.call(ctx, "GET", "payments/"+url.PathEscape(session)+"/"+url.PathEscape(payee), nil)
	if err != nil || code == 404 {
		return "", "", err
	}
	if code != 200 {
		return "", "", fmt.Errorf("open-finance gateway: HTTP %d", code)
	}
	return ids(out)
}

// placeAssistant asks for a quoted basket's payment, once, and places the basket if the customer has confirmed it.
func (e *Engine) placeAssistant(ctx context.Context, token string, b *Basket, ship *Address, sealed string) (*Basket, error) {
	if b.mandate == "" {
		if b.State != Quoted || !e.now().Before(b.ExpiresAt) {
			return nil, problem(409, "quote_ended", "the quote has ended; ask for a new one")
		}
		// written first: if the answer is lost, the sweep looks for the payment
		if _, err := e.st.db.Exec(ctx, `UPDATE ace_basket SET paying = true, address = $2 WHERE id = $1 AND state = $3`, b.ID, sealed, Quoted); err != nil {
			return nil, err
		}
		mandate, payment, err := e.as.Pay(ctx, token, b.Payee(), b.TotalMinor, b.Currency)
		if err != nil {
			var p *Problem
			if errors.As(err, &p) {
				if err := e.notPaying(ctx, b.ID); err != nil {
					return nil, err
				}
			}
			return nil, err
		}
		if err := e.asked(ctx, b, mandate, payment); err != nil {
			return nil, err
		}
	}
	return e.placeAccount(ctx, b, Payment{Method: "account", MandateID: b.mandate, PaymentID: b.railRef}, ship, sealed)
}

func (e *Engine) asked(ctx context.Context, b *Basket, mandate, payment string) error {
	_, err := e.st.db.Exec(ctx, `UPDATE ace_basket SET mandate = $2, rail_ref = $3 WHERE id = $1 AND paying`, b.ID, mandate, payment)
	b.mandate, b.railRef = mandate, payment
	return err
}

func (e *Engine) notPaying(ctx context.Context, basket string) error {
	_, err := e.st.db.Exec(ctx, `UPDATE ace_basket SET paying = false WHERE id = $1`, basket)
	return err
}

// confirmed places the baskets whose payment the customer confirmed meanwhile, and gives back what came too late.
func (e *Engine) confirmed(ctx context.Context) {
	if e.as == nil || e.rl == nil {
		return
	}
	rows, err := e.st.db.Query(ctx, `SELECT id FROM ace_basket WHERE paying AND state IN ('QUOTED','EXPIRED') ORDER BY since LIMIT 200`)
	var l []string
	if err == nil {
		l, err = pgx.CollectRows(rows, pgx.RowTo[string])
	}
	if err != nil {
		slog.Warn("commerce: payments", "err", err)
		return
	}
	for _, id := range l {
		if err := e.confirm(ctx, id); err != nil {
			slog.Warn("commerce: payment", "basket", id, "err", err)
		}
	}
}

func (e *Engine) confirm(ctx context.Context, id string) error {
	b, err := e.st.basket(ctx, e.st.db, id, false)
	if err != nil {
		return err
	}
	if b.mandate == "" {
		m, p, err := e.as.Payment(ctx, b.agent, b.Payee())
		if err != nil {
			return err
		}
		if m == "" {
			if e.now().After(b.ExpiresAt) { // nobody asks for an ended quote's payment
				return e.notPaying(ctx, id)
			}
			return nil
		}
		if err := e.asked(ctx, b, m, p); err != nil {
			return err
		}
	}
	var sealed string
	if err := e.st.db.QueryRow(ctx, `SELECT address FROM ace_basket WHERE id = $1`, id).Scan(&sealed); err != nil {
		return err
	}
	_, err = e.placeAccount(ctx, b, Payment{Method: "account", MandateID: b.mandate, PaymentID: b.railRef}, nil, sealed)
	var p *Problem
	if !errors.As(err, &p) {
		return err
	}
	if p.Code == "payment_waiting" {
		return nil
	}
	return e.notPaying(ctx, id) // refused, or already given back
}
