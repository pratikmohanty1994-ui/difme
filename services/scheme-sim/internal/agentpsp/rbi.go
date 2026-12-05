package agentpsp

import (
	"fmt"
	"net/http"
	"strings"
	"time"
)

// RBI rules for e-mandates on Indian cards (ADR-030; RBI "Digital Payments – E-mandate Framework, 2026", which
// consolidates the card e-mandate circulars of 2019-2023), applied to INR mandates when Config.RBIEMandate is set:
//
//   - registering the e-mandate takes the additional factor of authentication (AFA): the cardholder's passkey
//     approval of the mandate, which also covers a first purchase made with it;
//   - a later debit goes without AFA only as a pre-notified debit: the cardholder is told at least 24 hours before
//     (merchant, amount, date and time, the mandate's reference) and may opt out of it, and it is within the AFA-free
//     limit: INR 15,000 per debit, INR 1,00,000 for insurance premiums, mutual fund subscriptions and credit card bills;
//   - anything else (an unannounced purchase, or above the limit) needs AFA: the cardholder's passkey for that purchase;
//   - after the debit the cardholder is told the outcome (the network's commerce event, events.go).

const (
	PreDebitNotice   = 24 * time.Hour
	afaFreeMinor     = 15_000_00
	afaFreeHighMinor = 1_00_000_00
)

// Categories with the higher AFA-free limit.
var highLimitCategories = map[string]bool{"insurance": true, "mutual_fund": true, "credit_card_bill": true}

func afaFreeLimit(category string) int64 {
	if highLimitCategories[category] {
		return afaFreeHighMinor
	}
	return afaFreeMinor
}

func (p *PSP) rbi(m *Mandate) bool { return p.cfg.RBIEMandate && m.Currency == "INR" }

// Debit is a pre-notified debit under a mandate.
type Debit struct {
	ID, MandateID, AgentID, CardholderID, Merchant string
	AmountMinor                                    int64
	At                                             time.Time
	Status                                         string // NOTIFIED, OPTED_OUT, USED
}

// ScheduleDebit announces a debit to the cardholder at least 24 hours ahead.
func (p *PSP) ScheduleDebit(agentID, mandateID, merchant, amount string, at time.Time) (*Debit, error) {
	m, err := p.Mandate(agentID, mandateID)
	if err != nil {
		return nil, err
	}
	amt, ok := minor(amount)
	if !ok || amt <= 0 || m.merchantIndex(merchant) < 0 {
		return nil, fmt.Errorf("%w: a merchant of the mandate and an amount", ErrInvalidInput)
	}
	if m.Status != "ACTIVE" {
		return nil, ErrState
	}
	if at.Sub(p.cfg.Now()) < PreDebitNotice {
		return nil, fmt.Errorf("%w: a debit is announced at least 24 hours before it", ErrInvalidInput)
	}
	if !m.Until.IsZero() && at.After(m.Until) {
		return nil, fmt.Errorf("%w: after the mandate ends", ErrInvalidInput)
	}
	d := &Debit{ID: newID("dbt_"), MandateID: m.ID, AgentID: agentID, CardholderID: m.CardholderID, Merchant: m.Merchants[m.merchantIndex(merchant)],
		AmountMinor: amt, At: at.UTC(), Status: "NOTIFIED"}
	p.mu.Lock()
	p.debits[d.ID] = d
	p.mu.Unlock()
	afa := ""
	if amt > afaFreeLimit(m.Category) {
		afa = " (above the limit without authentication: you will be asked to approve it)"
	}
	p.cfg.Notify(m.CardholderID, fmt.Sprintf("%s will pay %s %s to %s on %s under mandate %s%s. Open to opt out.", agentName(p, agentID), money(amt), m.Currency,
		d.Merchant, d.At.In(p.loc()).Format("2 Jan 2006 15:04 MST"), m.ID, afa), p.publicBase()+"/consent/debit/"+d.ID)
	return d, nil
}

func (p *PSP) loc() *time.Location {
	if p.cfg.Location != nil {
		return p.cfg.Location
	}
	return time.UTC
}

// OptOut is the cardholder declining an announced debit (tightening: no passkey needed).
func (p *PSP) OptOut(debitID string) (*Debit, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	d, ok := p.debits[debitID]
	if !ok {
		return nil, ErrNotFound
	}
	if d.Status == "NOTIFIED" {
		d.Status = "OPTED_OUT"
	}
	c := *d
	return &c, nil
}

// rbiExempt (p.mu held) says whether a purchase may go without AFA: a pre-notified debit, due, not opted out, for at
// most its amount at its merchant, within the limit. It marks the debit used.
func (p *PSP) rbiExempt(m *Mandate, amount int64, merchant, debitID string, now time.Time) bool {
	d, ok := p.debits[debitID]
	if !ok || d.MandateID != m.ID || d.Status != "NOTIFIED" || now.Before(d.At) || amount > d.AmountMinor || !strings.EqualFold(merchant, d.Merchant) ||
		amount > afaFreeLimit(m.Category) {
		return false
	}
	d.Status = "USED"
	return true
}

func (p *PSP) rbiRoutes(mux *http.ServeMux, agentOnly func(func(http.ResponseWriter, *http.Request, string)) http.HandlerFunc) {
	mux.HandleFunc("POST /v1/mandates/{id}/debits", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		var q struct{ Merchant, Amount, At string }
		if !decode(w, r, &q) {
			return
		}
		at, err := time.Parse(time.RFC3339, q.At)
		if err != nil {
			reply(w, 400, nil, fmt.Errorf("%w: at (RFC 3339)", ErrInvalidInput))
			return
		}
		d, err := p.ScheduleDebit(a, r.PathValue("id"), q.Merchant, q.Amount, at)
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		reply(w, 201, map[string]any{"debitId": d.ID, "status": d.Status, "at": d.At.Format(time.RFC3339), "amount": money(d.AmountMinor), "merchant": d.Merchant}, nil)
	}))
	// the cardholder's page from the pre-debit notice: GET shows the debit, POST opts out
	mux.HandleFunc("GET /consent/debit/{id}", func(w http.ResponseWriter, r *http.Request) {
		p.mu.Lock()
		d, ok := p.debits[r.PathValue("id")]
		var c Debit
		if ok {
			c = *d
		}
		p.mu.Unlock()
		if !ok {
			http.NotFound(w, r)
			return
		}
		reply(w, 200, map[string]any{"debitId": c.ID, "merchant": c.Merchant, "amount": money(c.AmountMinor), "at": c.At.Format(time.RFC3339),
			"mandateId": c.MandateID, "status": c.Status, "optOut": "POST this URL"}, nil)
	})
	mux.HandleFunc("POST /consent/debit/{id}", func(w http.ResponseWriter, r *http.Request) {
		d, err := p.OptOut(r.PathValue("id"))
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		reply(w, 200, map[string]any{"debitId": d.ID, "status": d.Status}, nil)
	})
}
