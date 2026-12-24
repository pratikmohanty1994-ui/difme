package commerce

import (
	"context"
	"errors"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5"
)

// Sellers are paid what account-to-account sales left them: an order's share once it was delivered, the time to report a
// problem has passed and none is open. A payout is in the ledger before the rail is asked, so it cannot be made twice; a
// refund after a payout makes the balance negative, and later sales make up for it first.

// Balance is what the ledger owes a seller in one currency, and how much of it can be paid out now.
type Balance struct {
	BalanceMinor int64 `json:"balance_minor"`
	PayableMinor int64 `json:"payable_minor"`
}

// Balance answers by currency.
func (e *Engine) Balance(ctx context.Context, seller string) (map[string]Balance, error) {
	return e.balance(ctx, e.st.db, seller)
}

func (e *Engine) balance(ctx context.Context, q querier, seller string) (map[string]Balance, error) {
	// an entry waits while the order it is about does; entries of payouts are about none
	rows, err := q.Query(ctx, `SELECT n.currency, sum(n.amount_minor)::bigint,
			coalesce(sum(n.amount_minor) FILTER (WHERE o.id IS NULL OR o.state = 'DELIVERED' AND o.since <= $2 AND (o.reported = '' OR o.resolved)), 0)::bigint
		FROM ace_entry n
			LEFT JOIN ace_refund f ON n.event = 'refund:' || f.id
			LEFT JOIN ace_order o ON o.seller = $1 AND (n.event = 'sale:' || o.basket OR o.id = f.order_id)
		WHERE n.account = 'seller:' || $1 GROUP BY n.currency`, seller, e.now().Add(-protect))
	if err != nil {
		return nil, err
	}
	out := map[string]Balance{}
	var c string
	var b Balance
	_, err = pgx.ForEachRow(rows, []any{&c, &b.BalanceMinor, &b.PayableMinor}, func() error {
		b.PayableMinor = max(0, min(b.PayableMinor, b.BalanceMinor))
		out[c] = b
		return nil
	})
	return out, err
}

type Payout struct {
	ID          string    `json:"payout_id"`
	Currency    string    `json:"currency"`
	AmountMinor int64     `json:"amount_minor"`
	State       string    `json:"state"` // PENDING, DONE or REFUSED (its amount is back in the balance)
	Since       time.Time `json:"since"`
}

func (e *Engine) Payouts(ctx context.Context, seller string) ([]Payout, error) {
	rows, err := e.st.db.Query(ctx, `SELECT id, currency, amount_minor, state, since FROM ace_payout WHERE seller = $1 ORDER BY since DESC, id LIMIT 100`, seller)
	if err != nil {
		return nil, err
	}
	l, err := pgx.CollectRows(rows, pgx.RowToStructByPos[Payout])
	if l == nil {
		l = []Payout{}
	}
	return l, err
}

// payouts makes the day's payouts and sends those that wait.
func (e *Engine) payouts(ctx context.Context) {
	if e.rl == nil {
		return
	}
	now := e.now()
	rows, err := e.st.db.Query(ctx, `SELECT id FROM ace_seller s WHERE payout_ref <> '' AND EXISTS (SELECT 1 FROM ace_entry WHERE account = 'seller:' || s.id)
		AND NOT EXISTS (SELECT 1 FROM ace_payout p WHERE p.seller = s.id AND p.since > $1)`, now.Add(-payoutEvery))
	var due []string
	if err == nil {
		due, err = pgx.CollectRows(rows, pgx.RowTo[string])
	}
	if err != nil {
		slog.Warn("commerce: payouts", "err", err)
		return
	}
	for _, s := range due {
		if err := e.st.tx(ctx, func(t pgx.Tx) error { return e.owe(ctx, t, s, now) }); err != nil {
			slog.Warn("commerce: payout", "seller", s, "err", err)
		}
	}

	type wait struct {
		ID, Seller, Payee, Currency string
		Amount                      int64
	}
	rows, err = e.st.db.Query(ctx, `SELECT id, seller, payee, currency, amount_minor FROM ace_payout WHERE state = 'PENDING' ORDER BY since LIMIT 100`)
	var l []wait
	if err == nil {
		l, err = pgx.CollectRows(rows, pgx.RowToStructByPos[wait])
	}
	if err != nil {
		slog.Warn("commerce: payouts", "err", err)
		return
	}
	for _, p := range l {
		err := e.rl.Pay(ctx, p.ID, p.Payee, p.Currency, p.Amount)
		if err != nil && !errors.Is(err, ErrRefused) {
			slog.Warn("commerce: payout not sent yet", "payout", p.ID, "err", err)
			continue
		}
		state := "DONE"
		if err != nil {
			state = "REFUSED"
			slog.Error("commerce: payout refused", "payout", p.ID, "err", err)
		}
		if err := e.st.tx(ctx, func(t pgx.Tx) error {
			c, err := t.Exec(ctx, `UPDATE ace_payout SET state = $2 WHERE id = $1 AND state = 'PENDING'`, p.ID, state)
			if err != nil || c.RowsAffected() == 0 || state == "DONE" {
				return err
			}
			return post(ctx, t, "payout-back:"+p.ID, p.Currency, now, map[string]int64{"seller:" + p.Seller: p.Amount, "paid_out": -p.Amount})
		}); err != nil {
			slog.Warn("commerce: payout", "payout", p.ID, "err", err)
		}
	}
}

// owe writes a seller's payouts of the day into the ledger, one for each currency.
func (e *Engine) owe(ctx context.Context, t pgx.Tx, seller string, now time.Time) error {
	var payee string
	var had bool // asked again under the lock: another replica may have been first
	if err := t.QueryRow(ctx, `SELECT payout_ref FROM ace_seller WHERE id = $1 FOR UPDATE`, seller).Scan(&payee); err != nil {
		return err
	}
	if err := t.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM ace_payout WHERE seller = $1 AND since > $2)`, seller, now.Add(-payoutEvery)).Scan(&had); err != nil || had || payee == "" {
		return err
	}
	owed, err := e.balance(ctx, t, seller)
	if err != nil {
		return err
	}
	for ccy, b := range owed {
		if b.PayableMinor < minPayout {
			continue
		}
		id := letters("pay_", 26)
		if _, err := t.Exec(ctx, `INSERT INTO ace_payout (id, seller, payee, currency, amount_minor, state, since) VALUES ($1,$2,$3,$4,$5,'PENDING',$6)`, id, seller, payee, ccy, b.PayableMinor, now); err != nil {
			return err
		}
		if err := post(ctx, t, "payout:"+id, ccy, now, map[string]int64{"seller:" + seller: -b.PayableMinor, "paid_out": b.PayableMinor}); err != nil {
			return err
		}
	}
	return nil
}

// Report is the customer's word, through their agent, that something is wrong with an order. Its seller is not paid for it
// until the order is given back or an operator has decided.
func (e *Engine) Report(ctx context.Context, order, reason string, mine func(Order, string) bool) (*Order, error) {
	if reason = text(reason, 300); reason == "" {
		return nil, problem(400, "invalid_report", "reason: what is wrong, up to 300 characters")
	}
	return e.change(ctx, order, mine, func(t pgx.Tx, o *Order) error {
		switch {
		case o.Resolved:
			return problem(409, "already_decided", "this was reported and decided")
		case o.Reported != "":
			return nil
		case o.State != Paid && o.State != Dispatched && o.State != Delivered:
			return problem(409, "wrong_state", "the order is %s", o.State)
		}
		c, err := t.Exec(ctx, `UPDATE ace_order SET reported = $2 WHERE id = $1 AND (state <> 'DELIVERED' OR since > $3)`, o.ID, reason, e.now().Add(-protect))
		if err == nil && c.RowsAffected() == 0 {
			return problem(409, "too_late", "a problem can be reported within 7 days of delivery")
		}
		return err
	})
}

// Resolve is an operator's decision on a report: what the customer gets back (0: nothing), and the hold ends.
// The name and the reason stay with the order.
func (e *Engine) Resolve(ctx context.Context, order string, back int64, who, reason string) (*Order, error) {
	if reason = text(reason, 300); reason == "" {
		return nil, problem(400, "invalid_reason", "reason: why, up to 300 characters")
	}
	return e.change(ctx, order, func(Order, string) bool { return true }, func(t pgx.Tx, o *Order) error {
		if o.Reported == "" {
			return problem(409, "not_reported", "nobody reported this order")
		}
		if o.Resolved {
			return nil
		}
		if back < 0 || back > o.AmountMinor-o.RefundedMinor {
			return problem(422, "refund_too_large", "%d is left of the order", o.AmountMinor-o.RefundedMinor)
		}
		if back > 0 {
			if err := e.refund(ctx, t, o, "rfs_"+hash(o.ID + "/resolved")[:26], back); err != nil {
				return err
			}
		}
		_, err := t.Exec(ctx, `UPDATE ace_order SET resolved = true, decided_by = $2, decision = $3 WHERE id = $1`, o.ID, who, reason)
		return err
	})
}

// ReportedOrder is a report as an operator sees it: an order whose money waits for a decision.
type ReportedOrder struct {
	ID            string `json:"order_id"`
	SellerName    string `json:"seller_name"`
	State         string `json:"state"`
	AmountMinor   int64  `json:"amount_minor"`
	RefundedMinor int64  `json:"refunded_minor"`
	Currency      string `json:"currency"`
	Tracking      string `json:"tracking"`
	Reported      string `json:"reported"`
}

// Reported lists the orders that wait for a decision, longest first.
func (e *Engine) Reported(ctx context.Context) ([]ReportedOrder, error) {
	rows, err := e.st.db.Query(ctx, `SELECT o.id, s.name, o.state, o.amount_minor, o.refunded_minor, b.currency, o.tracking, o.reported
		FROM ace_order o JOIN ace_seller s ON s.id = o.seller JOIN ace_basket b ON b.id = o.basket
		WHERE o.reported <> '' AND NOT o.resolved AND o.refunded_minor < o.amount_minor ORDER BY o.since, o.id LIMIT 200`)
	if err != nil {
		return nil, err
	}
	l, err := pgx.CollectRows(rows, pgx.RowToStructByPos[ReportedOrder])
	if l == nil {
		l = []ReportedOrder{}
	}
	return l, err
}
