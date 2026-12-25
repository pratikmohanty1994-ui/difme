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
	"regexp"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// Bills (simulated biller network, internal/billsim). An agent fetches a bill, the customer's money comes over the
// account-to-account rail, and the engine pays the biller. The payee on the rail is the same every month for one agent and
// one account with a biller, so a customer can approve one monthly limit for it and need not be asked again; the rail
// enforces that limit and the engine takes exactly what the bill says.
//
// The bill's state is the commit point: the payment is claimed and the bill is PAYING before the network is asked, under an
// id that follows from the payment. The biller's answer makes it PAID, or REFUSED with the money sent back; no answer is
// asked again.

// Bill states.
const (
	BillDue     = "DUE"
	BillPaying  = "PAYING"
	BillPaid    = "PAID"
	BillRefused = "REFUSED" // the money went back; fetching the bill again makes it DUE
)

type Biller struct {
	ID       string `json:"biller_id"`
	Name     string `json:"name"`
	Category string `json:"category"`
	Account  string `json:"account_format"`
}

type Bill struct {
	ID          string `json:"bill_id"`
	Biller      string `json:"biller_id"`
	BillerName  string `json:"biller_name"`
	Period      string `json:"period"`
	AmountMinor int64  `json:"amount_minor"`
	Currency    string `json:"currency"`
	DueOn       string `json:"due_on"`
	State       string `json:"state"`
	Receipt     string `json:"receipt,omitempty"`
	Reason      string `json:"reason,omitempty"`
	Payee       string `json:"payee,omitempty"` // whom an agent that signs pays; an assistant's payment has a payee of its own
	Simulated   bool   `json:"simulated"`
	agent, ref  string
	payment     string // the rail's mandate and instruction that paid it
	settled     bool   // the biller has the money

	asking, mandate, railRef string // an assistant's payment that its customer has not answered yet
}

// NetworkBill is a bill as the network answers it. Ref stands for the customer's account there: its number is not kept.
type NetworkBill struct {
	Biller      string `json:"biller_id"`
	BillerName  string `json:"biller_name"`
	Ref         string `json:"account_ref"`
	Period      string `json:"period"`
	AmountMinor int64  `json:"amount_minor"`
	Currency    string `json:"currency"`
	DueOn       string `json:"due_on"`
	Paid        bool   `json:"paid"`
}

// BillNetwork is the billers' side. An error that is neither a Problem nor ErrRefused says the outcome is unknown.
type BillNetwork interface {
	Billers(ctx context.Context) ([]Biller, error)
	Fetch(ctx context.Context, biller, account string) (*NetworkBill, error)
	Pay(ctx context.Context, id, ref, period string, amount int64) (receipt string, err error) // once per id
}

// SimulatedBillers calls internal/billsim.
type SimulatedBillers struct {
	URL  string
	HTTP *http.Client
}

func (s *SimulatedBillers) call(ctx context.Context, method, path string, in, out any) (reason string, err error) {
	b, err := json.Marshal(in)
	if err != nil {
		return "", err
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimSuffix(s.URL, "/")+"/bills/v1/"+path, bytes.NewReader(b))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/json")
	c := s.HTTP
	if c == nil {
		c = &http.Client{Timeout: 10 * time.Second}
	}
	r, err := c.Do(req)
	if err != nil {
		return "", err
	}
	defer r.Body.Close()
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<18))
	if err != nil {
		return "", err
	}
	switch r.StatusCode {
	case 200:
		return "", json.Unmarshal(body, out)
	case 422:
		var x struct{ Reason string }
		if err := json.Unmarshal(body, &x); err != nil || x.Reason == "" {
			return "", errors.New("billers: a refusal without a reason")
		}
		return x.Reason, nil
	}
	return "", fmt.Errorf("billers: HTTP %d", r.StatusCode)
}

func (s *SimulatedBillers) Billers(ctx context.Context) ([]Biller, error) {
	var o struct{ Billers []Biller }
	why, err := s.call(ctx, "GET", "billers", nil, &o)
	if why != "" {
		err = errors.New("billers: " + why)
	}
	return o.Billers, err
}

func (s *SimulatedBillers) Fetch(ctx context.Context, biller, account string) (*NetworkBill, error) {
	var b NetworkBill
	why, err := s.call(ctx, "POST", "fetch", map[string]string{"biller_id": biller, "account": account}, &b)
	switch {
	case err != nil:
		return nil, err
	case why == "unknown_biller":
		return nil, problem(404, why, "no such biller; ask biller_list")
	case why != "":
		return nil, problem(422, "invalid_account", "the biller has no such account; biller_list tells its format")
	}
	return &b, nil
}

func (s *SimulatedBillers) Pay(ctx context.Context, id, ref, period string, amount int64) (string, error) {
	var o struct{ Receipt string }
	why, err := s.call(ctx, "POST", "payments", map[string]any{"payment_id": id, "account_ref": ref, "period": period, "amount_minor": amount}, &o)
	if err == nil && why != "" {
		err = fmt.Errorf("%w: %s", ErrRefused, why)
	}
	if err == nil && o.Receipt == "" {
		err = errors.New("billers: paid without a receipt")
	}
	return o.Receipt, err
}

// ---------------------------------------------------------------------------------------------------- the engine

var (
	accountRe = regexp.MustCompile(`^[A-Za-z0-9-]{4,30}$`)
	digits12  = regexp.MustCompile(`[0-9]{12}`) // could be an identity number, which is never sent anywhere
)

const billColumns = `id, biller, biller_name, period, amount_minor, currency, due_on, state, receipt, reason, payee, agent, ref, payment, settled, asking, mandate, rail_ref`

func scanBill(r pgx.Row) (*Bill, error) {
	b := Bill{Simulated: true}
	err := r.Scan(&b.ID, &b.Biller, &b.BillerName, &b.Period, &b.AmountMinor, &b.Currency, &b.DueOn, &b.State, &b.Receipt, &b.Reason, &b.Payee, &b.agent, &b.ref, &b.payment, &b.settled, &b.asking, &b.mandate, &b.railRef)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, errNotFound
	}
	return &b, err
}

// FetchBill asks the biller what the account owes this month. The account number is passed on and not kept.
func (e *Engine) FetchBill(ctx context.Context, agent, biller, account string) (*Bill, error) {
	if !sellerRe.MatchString(biller) || !accountRe.MatchString(account) || digits12.MatchString(account) {
		return nil, problem(400, "invalid_account", "biller_id, and the account number the biller gave: 4 to 30 of A-Z a-z 0-9 -, never an identity number")
	}
	n, err := e.bl.Fetch(ctx, biller, account)
	if err != nil {
		return nil, err
	}
	if n.Biller != biller || n.Ref == "" || n.Period == "" || !n.Paid && (n.AmountMinor < 1 || n.AmountMinor > maxPrice || !ccyRe.MatchString(n.Currency)) {
		return nil, errors.New("billers: not a bill")
	}
	payee := "bill:" + asLetters(hash(agent+"\n"+n.Ref))
	if !n.Paid {
		if _, err := e.st.db.Exec(ctx, `INSERT INTO ace_bill (id, agent, biller, biller_name, ref, payee, period, amount_minor, currency, due_on, state, since)
			VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,'DUE',$11) ON CONFLICT (payee, period) DO UPDATE SET amount_minor = excluded.amount_minor, currency = excluded.currency,
			due_on = excluded.due_on, state = 'DUE', reason = '', since = excluded.since, asking = '', mandate = '', rail_ref = ''
			WHERE ace_bill.state = 'REFUSED' OR ace_bill.state = 'DUE' AND ace_bill.asking = ''`, // what a customer is asked for stays as it is
			letters("bill_", 26), agent, biller, text(n.BillerName, 80), n.Ref, payee, n.Period, n.AmountMinor, n.Currency, text(n.DueOn, 10), e.now()); err != nil {
			return nil, err
		}
	}
	b, err := scanBill(e.st.db.QueryRow(ctx, `SELECT `+billColumns+` FROM ace_bill WHERE payee = $1 AND period = $2`, payee, n.Period))
	if n.Paid && (errors.Is(err, errNotFound) || err == nil && b.State != BillPaid && b.State != BillPaying) {
		return nil, problem(409, "nothing_due", "nothing is due on this account for %s", n.Period)
	}
	return b, err
}

// asLetters writes hex digits as letters, for references that must not hold a long number.
func asLetters(hex string) string {
	return strings.Map(func(r rune) rune {
		if r >= '0' && r <= '9' {
			return r - '0' + 'g'
		}
		return r
	}, hex)
}

// Bill answers an agent's own bill.
func (e *Engine) Bill(ctx context.Context, agent, id string) (*Bill, error) {
	b, err := scanBill(e.st.db.QueryRow(ctx, `SELECT `+billColumns+` FROM ace_bill WHERE id = $1`, id))
	if err == nil && b.agent != agent {
		return nil, errNotFound
	}
	return b, err
}

// PayBill takes a settled payment on the rail to the bill's payee and pays the biller with it. Repeating it answers what
// became of the bill. Money that came for the bill and cannot pay it goes back.
func (e *Engine) PayBill(ctx context.Context, agent, id string, p Payment) (*Bill, error) {
	b, err := e.Bill(ctx, agent, id)
	if err != nil {
		return nil, err
	}
	if e.rl == nil || p.Method != "account" {
		return nil, problem(422, "invalid_payment", "bills are paid from an account: method account")
	}
	if !refRe.MatchString(p.MandateID) || !refRe.MatchString(p.PaymentID) {
		return nil, problem(400, "invalid_payment", "mandate_id and payment_id of the account payment")
	}
	x, err := e.rl.Payment(ctx, p.MandateID, p.PaymentID)
	if err != nil {
		return nil, err
	}
	payee := b.Payee
	if b.asking != "" {
		payee = b.asking
	}
	switch {
	case x == nil || x.Payee != payee:
		return nil, problem(422, "payment_not_for_bill", "no such payment to %s", payee)
	case x.State == "HELD":
		return nil, problem(409, "payment_waiting", "the customer has not confirmed the payment yet")
	case x.State != "SETTLED":
		return nil, problem(422, "payment_refused", "the payment did not settle")
	}
	pid, back := p.MandateID+"/"+p.PaymentID, false
	err = e.st.tx(ctx, func(t pgx.Tx) error {
		back = false
		b, err := scanBill(t.QueryRow(ctx, `SELECT `+billColumns+` FROM ace_bill WHERE id = $1 FOR UPDATE`, id))
		if err != nil {
			return err
		}
		var bill, state string
		err = t.QueryRow(ctx, `SELECT bill, state FROM ace_bill_payment WHERE id = $1`, pid).Scan(&bill, &state)
		if err == nil {
			if bill != id {
				return problem(409, "payment_used", "this payment was already used for another bill")
			}
			back = state != "TAKEN" && b.payment != pid
			return nil
		}
		if !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		back = b.State != BillDue || x.AmountMinor != b.AmountMinor || x.Currency != b.Currency
		state = map[bool]string{true: "RETURNING", false: "TAKEN"}[back]
		if _, err := t.Exec(ctx, `INSERT INTO ace_bill_payment (id, bill, mandate, rail_ref, amount_minor, state, since) VALUES ($1,$2,$3,$4,$5,$6,$7)`,
			pid, id, p.MandateID, p.PaymentID, x.AmountMinor, state, e.now()); err != nil || back {
			return err
		}
		if _, err := t.Exec(ctx, `UPDATE ace_bill SET state = 'PAYING', payment = $2, since = $3 WHERE id = $1`, id, pid, e.now()); err != nil {
			return err
		}
		return post(ctx, t, "bill:"+billKey(pid), b.Currency, e.now(), map[string]int64{"customer": -b.AmountMinor, "biller:" + b.Biller: b.AmountMinor})
	})
	if unique(err) {
		return nil, problem(409, "payment_used", "this payment was already used for another bill")
	}
	if err != nil {
		return nil, err
	}
	// From here the outcome no longer depends on the caller waiting for it.
	if err := e.finishBill(context.WithoutCancel(ctx), id); err != nil {
		slog.Warn("commerce: bill not finished yet", "bill", id, "err", err)
	}
	if back {
		return nil, problem(422, "payment_returned", "the payment is not what the bill asks for, or the bill needed none; it goes back")
	}
	return e.Bill(ctx, agent, id)
}

// payAssistantBill asks the customer for a bill's payment and pays the bill once they have confirmed it. An assistant's
// token makes one payment per payee, so every attempt has a payee of its own: a month's bill, and one that the customer
// declined or did not answer in time, can be asked for anew.
func (e *Engine) payAssistantBill(ctx context.Context, token, agent, id string) (*Bill, error) {
	b, err := e.Bill(ctx, agent, id)
	if err != nil || b.State != BillDue {
		return b, err
	}
	if b.asking == "" {
		// written first: if the answer is lost, the sweep looks for the payment
		if _, err := e.st.db.Exec(ctx, `UPDATE ace_bill SET asking = $2, since = $3 WHERE id = $1 AND state = 'DUE' AND asking = ''`, id, letters("bill:", 32), e.now()); err != nil {
			return nil, err
		}
		if b, err = e.Bill(ctx, agent, id); err != nil || b.State != BillDue || b.asking == "" {
			return b, err
		}
	}
	if b.mandate == "" {
		mandate, payment, err := e.as.Pay(ctx, token, b.asking, b.AmountMinor, b.Currency)
		if err != nil {
			return nil, e.answered(ctx, b, err)
		}
		if err := e.askedBill(ctx, b, mandate, payment); err != nil {
			return nil, err
		}
	}
	return e.payAsked(ctx, b)
}

func (e *Engine) askedBill(ctx context.Context, b *Bill, mandate, payment string) error {
	b.mandate, b.railRef = mandate, payment
	_, err := e.st.db.Exec(ctx, `UPDATE ace_bill SET mandate = $3, rail_ref = $4 WHERE id = $1 AND asking = $2`, b.ID, b.asking, mandate, payment)
	return err
}

func (e *Engine) payAsked(ctx context.Context, b *Bill) (*Bill, error) {
	paid, err := e.PayBill(ctx, b.agent, b.ID, Payment{Method: "account", MandateID: b.mandate, PaymentID: b.railRef})
	return paid, e.answered(ctx, b, err)
}

// answered lets a bill be asked for again after a definite no. The error is passed on.
func (e *Engine) answered(ctx context.Context, b *Bill, err error) error {
	var p *Problem
	if !errors.As(err, &p) || p.Code == "payment_waiting" || p.Code == errNotSignedIn.Code {
		return err
	}
	if failed := e.notAsking(ctx, b); failed != nil {
		return failed
	}
	return err
}

func (e *Engine) notAsking(ctx context.Context, b *Bill) error {
	_, err := e.st.db.Exec(ctx, `UPDATE ace_bill SET asking = '', mandate = '', rail_ref = '' WHERE id = $1 AND asking = $2 AND state = 'DUE'`, b.ID, b.asking)
	return err
}

// confirmBill pays an assistant's bill that the customer confirmed meanwhile, whether or not the assistant comes back.
func (e *Engine) confirmBill(ctx context.Context, id string) error {
	b, err := scanBill(e.st.db.QueryRow(ctx, `SELECT `+billColumns+` FROM ace_bill WHERE id = $1`, id))
	if err != nil {
		return err
	}
	if b.mandate == "" {
		m, p, err := e.as.Payment(ctx, b.agent, b.asking)
		if err != nil {
			return err
		}
		if m == "" {
			var old bool
			if err := e.st.db.QueryRow(ctx, `SELECT since < $2 FROM ace_bill WHERE id = $1`, id, e.now().Add(-quoteFor)).Scan(&old); err != nil || !old {
				return err
			}
			return e.notAsking(ctx, b) // it never reached the bank
		}
		if err := e.askedBill(ctx, b, m, p); err != nil {
			return err
		}
	}
	_, err = e.payAsked(ctx, b)
	var p *Problem
	if errors.As(err, &p) {
		return nil
	}
	return err
}

// billKey names a payment at the network, in payouts, refunds and the ledger.
func billKey(payment string) string { return hash(payment)[:32] }

// finishBill takes a bill's next steps: the biller is paid, then gets the money, and what is not its goes back. Every step
// can be repeated, by several replicas at once.
func (e *Engine) finishBill(ctx context.Context, id string) error {
	b, err := scanBill(e.st.db.QueryRow(ctx, `SELECT `+billColumns+` FROM ace_bill WHERE id = $1`, id))
	if err != nil {
		return err
	}
	key := billKey(b.payment)
	if b.State == BillPaying {
		receipt, err := e.bl.Pay(ctx, "bpy_"+key, b.ref, b.Period, b.AmountMinor)
		if err != nil && !errors.Is(err, ErrRefused) {
			return err
		}
		refused := err != nil
		reason := ""
		if b.State = BillPaid; refused {
			b.State, reason = BillRefused, text(err.Error(), 120)
		}
		if err := e.st.tx(ctx, func(t pgx.Tx) error {
			c, err := t.Exec(ctx, `UPDATE ace_bill SET state = $2, receipt = $3, reason = $4, since = $5 WHERE id = $1 AND state = 'PAYING' AND payment = $6`, id, b.State, receipt, reason, e.now(), b.payment)
			if err != nil || c.RowsAffected() == 0 || !refused {
				return err
			}
			if _, err := t.Exec(ctx, `UPDATE ace_bill_payment SET state = 'RETURNING' WHERE id = $1 AND state = 'TAKEN'`, b.payment); err != nil {
				return err
			}
			return post(ctx, t, "bill-back:"+key, b.Currency, e.now(), map[string]int64{"customer": b.AmountMinor, "biller:" + b.Biller: -b.AmountMinor})
		}); err != nil {
			return err
		}
	}
	if b.State == BillPaid && !b.settled {
		if err := e.rl.Pay(ctx, "bpo_"+key, "biller:"+b.Biller, b.Currency, b.AmountMinor); err != nil {
			return fmt.Errorf("the biller's money: %w", err)
		}
		if err := e.st.tx(ctx, func(t pgx.Tx) error {
			c, err := t.Exec(ctx, `UPDATE ace_bill SET settled = true WHERE id = $1 AND state = 'PAID' AND NOT settled`, id)
			if err != nil || c.RowsAffected() == 0 {
				return err
			}
			return post(ctx, t, "bill-out:"+key, b.Currency, e.now(), map[string]int64{"biller:" + b.Biller: -b.AmountMinor, "paid_out": b.AmountMinor})
		}); err != nil {
			return err
		}
	}
	return e.returnBillMoney(ctx, id)
}

func (e *Engine) returnBillMoney(ctx context.Context, bill string) error {
	type due struct {
		ID, Mandate, RailRef string
		Amount               int64
	}
	rows, err := e.st.db.Query(ctx, `SELECT id, mandate, rail_ref, amount_minor FROM ace_bill_payment WHERE bill = $1 AND state = 'RETURNING'`, bill)
	if err != nil {
		return err
	}
	l, err := pgx.CollectRows(rows, pgx.RowToStructByPos[due])
	if err != nil {
		return err
	}
	for _, d := range l {
		state := "RETURNED"
		if err := e.rl.Refund(ctx, d.Mandate, d.RailRef, "brf_"+billKey(d.ID), d.Amount); errors.Is(err, ErrRefused) {
			state = "REFUSED" // needs a person: the money is owed and the rail will not send it
			slog.Error("commerce: a bill's money could not go back", "bill", bill, "err", err)
		} else if err != nil {
			return err
		}
		if _, err := e.st.db.Exec(ctx, `UPDATE ace_bill_payment SET state = $2 WHERE id = $1 AND state = 'RETURNING'`, d.ID, state); err != nil {
			return err
		}
	}
	return nil
}

// bills finishes what an error or a restart left half done.
func (e *Engine) bills(ctx context.Context) {
	if e.bl == nil || e.rl == nil {
		return
	}
	each := func(which string, f func(context.Context, string) error) {
		rows, err := e.st.db.Query(ctx, `SELECT id FROM ace_bill b WHERE `+which+` ORDER BY since LIMIT 200`)
		var l []string
		if err == nil {
			l, err = pgx.CollectRows(rows, pgx.RowTo[string])
		}
		if err != nil {
			slog.Warn("commerce: bills", "err", err)
			return
		}
		for _, id := range l {
			if err := f(ctx, id); err != nil {
				slog.Warn("commerce: bill", "bill", id, "err", err)
			}
		}
	}
	if e.as != nil {
		each(`state = 'DUE' AND asking <> ''`, e.confirmBill)
	}
	each(`state = 'PAYING' OR state = 'PAID' AND NOT settled
		OR EXISTS (SELECT 1 FROM ace_bill_payment p WHERE p.bill = b.id AND p.state = 'RETURNING')`, e.finishBill)
}

// ---------------------------------------------------------------------------------------------------- the tools

func (e *Engine) billTools() []tool {
	const id = `{"type":"object","additionalProperties":false,"required":["bill_id"],"properties":{"bill_id":` + str + `}}`
	return []tool{
		{name: "biller_list", title: "Billers", readOnly: true, description: "The billers whose bills can be paid here, and what an account number looks like at each. All are simulated.",
			schema: `{"type":"object","additionalProperties":false,"properties":{}}`,
			run: func(ctx context.Context, _ string, raw json.RawMessage) (any, error) {
				if _, err := args[struct{}](raw); err != nil {
					return nil, err
				}
				l, err := e.bl.Billers(ctx)
				return map[string]any{"billers": l, "simulated": true}, err
			}},
		{name: "bill_fetch", title: "Fetch a bill", description: "What the customer owes a biller this month, and the payee that pays it. Only with an account number the customer gave you for this. Nothing is paid.",
			schema: `{"type":"object","additionalProperties":false,"required":["biller_id","account"],"properties":{"biller_id":` + str + `,"account":{"type":"string","minLength":4,"maxLength":30}}}`,
			run: func(ctx context.Context, agent string, raw json.RawMessage) (any, error) {
				a, err := args[struct {
					Biller  string `json:"biller_id"`
					Account string `json:"account"`
				}](raw)
				if err != nil {
					return nil, err
				}
				b, err := e.FetchBill(ctx, agent, a.Biller, a.Account)
				if err != nil {
					return nil, err
				}
				how := map[string]any{"method": "account", "amount_minor": b.AmountMinor, "currency": b.Currency, "simulated": true}
				if byToken(ctx) {
					b.Payee = ""
				} else {
					how["payee"], how["category"] = b.Payee, "bills"
				}
				if b.State != BillDue {
					return b, nil
				}
				return struct {
					*Bill
					Options []any `json:"payment_options"`
				}{b, []any{how}}, nil
			}},
		{name: "bill_pay", title: "Pay a bill", destructive: true, description: "Pays the biller with an account payment of exactly the bill's amount to the bill's payee. If the customer signed in to you: {\"method\":\"account\"} asks them for the payment in their bank app. Repeating it answers what became of the bill.",
			schema: `{"type":"object","additionalProperties":false,"required":["bill_id","payment"],"properties":{"bill_id":` + str + `,"payment":{"type":"object","additionalProperties":false,"required":["method"],"properties":{"method":{"enum":["account"]},"mandate_id":` + str + `,"payment_id":` + str + `}}}}`,
			run: func(ctx context.Context, agent string, raw json.RawMessage) (any, error) {
				a, err := args[struct {
					Bill    string  `json:"bill_id"`
					Payment Payment `json:"payment"`
				}](raw)
				if err != nil {
					return nil, err
				}
				if !byToken(ctx) {
					return e.PayBill(ctx, agent, a.Bill, a.Payment)
				}
				if e.rl == nil || a.Payment.Method != "account" {
					return nil, problem(422, "invalid_payment", "bills are paid from an account: method account")
				}
				b, err := e.payAssistantBill(ctx, ctx.Value(bearerKey{}).(string), agent, a.Bill)
				if err != nil {
					return nil, err
				}
				b.Payee = ""
				return b, nil
			}},
		{name: "bill_status", title: "Follow a bill", readOnly: true, description: "The bill: due, being paid, paid with the biller's receipt, or refused with the money sent back.", schema: id,
			run: func(ctx context.Context, agent string, raw json.RawMessage) (any, error) {
				a, err := args[struct {
					Bill string `json:"bill_id"`
				}](raw)
				if err != nil {
					return nil, err
				}
				b, err := e.Bill(ctx, agent, a.Bill)
				if err != nil {
					return nil, err
				}
				if byToken(ctx) {
					b.Payee = ""
				}
				return b, nil
			}},
	}
}

// byToken: the caller is an assistant whose customer signed in, not an agent that signed the request.
func byToken(ctx context.Context) bool { return ctx.Value(bearerKey{}) != nil }
