package mf

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

// Settlement moves money account to account (PH-EE in the cluster): payer is the investor's account, payee the fund
// house's collection account. An error means the money did not move (a NACH-style debit is then "returned").
type Settlement interface {
	Pay(ctx context.Context, corr, payer, payee string, amountMinor int64, note string) error
}

// Completion reports how an accepted transfer ended, by its correlation id: "DONE", "REJECTED" or "FAILED" with a
// detail, or "" while it has not finished.
type Completion interface {
	Outcome(ctx context.Context, corr string) (state, detail string, err error)
}

var errPending = errors.New("transfer accepted, not yet completed")

// pay moves the money and, with a Completion, waits up to SettleWait for the transfer to complete. errPending means
// the transfer was accepted and has not finished; any other error means no money moved (or it was refused).
func (s *Service) pay(ctx context.Context, corr, payer, payee string, amount int64, note string) error {
	if err := s.Settle.Pay(ctx, corr, payer, payee, amount, note); err != nil {
		return err
	}
	if s.Completion == nil {
		return nil
	}
	return s.await(ctx, corr, s.SettleWait)
}

func (s *Service) await(ctx context.Context, corr string, wait time.Duration) error {
	every := s.PollEvery
	if every <= 0 {
		every = time.Second
	}
	deadline := time.Now().Add(wait)
	for {
		state, detail, err := s.Completion.Outcome(ctx, corr)
		switch {
		case err == nil && state == "DONE":
			return nil
		case err == nil && state != "":
			return fmt.Errorf("transfer %s: %s", strings.ToLower(state), detail)
		}
		if !time.Now().Add(every).Before(deadline) {
			return errPending
		}
		select {
		case <-ctx.Done():
			return errPending
		case <-time.After(every):
		}
	}
}

// later settles an order whose transfer was still running when the request returned: allot when it completes,
// otherwise fail it (and give an agent order's mandate reservation back).
func (s *Service) later(corr string, done func(ctx context.Context), failed func(ctx context.Context, err error)) {
	giveUp := s.SettleGiveUp
	if giveUp <= 0 {
		giveUp = 10 * time.Minute
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), giveUp+time.Minute)
		defer cancel()
		switch err := s.await(ctx, corr, giveUp); {
		case err == nil:
			done(ctx)
		case errors.Is(err, errPending):
			failed(ctx, fmt.Errorf("transfer did not complete within %s; an operator must look", giveUp))
		default:
			failed(ctx, err)
		}
	}()
}

// Mandates checks an agent's closed mandate against the investor's open mandate (vc-mandate-svc), reserving the amount.
type Mandates interface {
	Closed(ctx context.Context, mandateID, closedJWS, key string) (allowed bool, reasons []string, err error)
	// Release gives back what an allowed closed mandate reserved when the payment then failed (ADR-035).
	Release(ctx context.Context, mandateID, closedMandateID, reason, key string) error
}

// closedID is the closed mandate's own id (its JWS payload's mandate_id); the signature was checked by vc-mandate-svc.
func closedID(jws string) string {
	parts := strings.Split(jws, ".")
	if len(parts) != 3 {
		return ""
	}
	b, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return ""
	}
	var p struct {
		MandateID string `json:"mandate_id"`
	}
	json.Unmarshal(b, &p)
	return p.MandateID
}

// Issuer offers a credential to the holder's wallet (vc-mandate-svc OpenID4VCI): the link and the transaction code.
type Issuer interface {
	Offer(ctx context.Context, configID string, claims map[string]any, key string) (link, txCode string, err error)
}

// Order is one purchase, allotted at the scheme's NAV once paid.
type Order struct {
	OrderID         string `json:"order_id"`
	Origin          string `json:"origin"` // investor | agent | sip
	InvestorRef     string `json:"investor_ref"`
	SchemeCode      string `json:"scheme_code"`
	AmountMinor     int64  `json:"amount_minor"`
	FolioRef        string `json:"folio_ref"`
	UnitsX4         int64  `json:"units_x1e4"`
	NAVx4           int64  `json:"nav_paise_x1e4"`
	NAVDate         string `json:"nav_date,omitempty"` // whose closing NAV applied (SEBI cut-off rules, cutoff.go)
	SIDSHA256       string `json:"sid_sha256,omitempty"`
	applied         time.Time
	Status          string   `json:"status"` // allotted | refused | payment_failed | pending_settlement
	Reasons         []string `json:"reasons,omitempty"`
	MandateID       string   `json:"mandate_id,omitempty"`
	CredentialOffer *Cred    `json:"credential_offer,omitempty"`
	Simulated       bool     `json:"simulated"`
}

// Cred is an offer of a MutualFundFolioVC or SIPMandateVC: the openid-credential-offer:// link and its code, which the
// bank app shows to the investor (never to an agent).
type Cred struct {
	Type   string `json:"type"`
	Link   string `json:"offer_link"`
	TxCode string `json:"tx_code,omitempty"`
}

// Folio is the RTA's record of an investor's holdings with one fund house.
type Folio struct {
	FolioRef    string           `json:"folio_ref"`
	AMC         string           `json:"amc"`
	InvestorRef string           `json:"investor_ref"`
	HolderName  string           `json:"holder_name"`
	NomineeHash string           `json:"nominee_hash,omitempty"`
	UnitsX4     map[string]int64 `json:"units_x1e4"`
	Simulated   bool             `json:"simulated"`
}

// SIP is a registered systematic investment plan, debited NACH-style on its day each month.
type SIP struct {
	SIPRef         string `json:"sip_ref"`
	FolioRef       string `json:"folio_ref"`
	SchemeCode     string `json:"scheme_code"`
	AmountMinor    int64  `json:"amount_minor"`
	DebitDay       int    `json:"debit_day"`
	InvestorAcct   string `json:"investor_account"`
	MandateRef     string `json:"mandate_ref"`
	StartDate      string `json:"start_date"`
	LastDebitMonth string `json:"last_debit_month,omitempty"`
	Status         string `json:"status"` // active | paused
	Returns        int    `json:"returns"`
}

// Signal is an account-aggregator trigger (simulated): a salary credit or a portfolio drift seen in the investor's data.
type Signal struct {
	ID          string `json:"id"`
	InvestorRef string `json:"investor_ref"`
	Kind        string `json:"kind"` // salary_credit | drift
	AmountMinor int64  `json:"amount_minor,omitempty"`
	DriftBps    int    `json:"drift_bps,omitempty"`
	At          string `json:"at"`
	Simulated   bool   `json:"simulated"`
}

// Service holds the simulated fund houses, RTA, KRA and EOP state in memory (lost on restart).
type Service struct {
	Settle   Settlement
	Mandates Mandates
	Issuer   Issuer
	Now      func() time.Time
	// RequireIdentity: investor routes need the gateway's identity headers (X-Difme-Investor, X-Difme-Account, set
	// from the customer's token at the edge); the body cannot name another investor or account.
	RequireIdentity bool
	// Completion, when set, is asked how each accepted transfer ended; units are allotted only once it completed
	// (realisation of funds), never on the channel's acceptance. SettleWait bounds how long a request waits for that;
	// past it the order answers pending_settlement and is settled in the background (up to SettleGiveUp).
	Completion               Completion
	SettleWait, SettleGiveUp time.Duration
	PollEvery                time.Duration

	mu      sync.Mutex
	orders  map[string]*Order
	folios  map[string]*Folio
	byInv   map[string]string // investor_ref|amc -> folio
	bounds  map[string]Bounds // mandate_id -> bounds the investor set
	owners  map[string]string // mandate_id -> investor_ref
	accts   map[string]string // mandate_id -> the investor's account agent orders debit
	spent   map[string]int64  // mandate_id|yyyy-mm -> placed
	sips    map[string]*SIP
	signals []Signal
	seq     int
}

// New returns an empty service.
func New(s Settlement, m Mandates, i Issuer) *Service {
	return &Service{Settle: s, Mandates: m, Issuer: i, Now: time.Now, orders: map[string]*Order{}, folios: map[string]*Folio{},
		byInv: map[string]string{}, bounds: map[string]Bounds{}, owners: map[string]string{}, accts: map[string]string{}, spent: map[string]int64{}, sips: map[string]*SIP{}}
}

var (
	idRe      = regexp.MustCompile(`^[A-Za-z0-9_-]{4,64}$`)
	acctRe    = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,47}$`)
	aadhaarRe = regexp.MustCompile(`(^|\D)[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}(\D|$)`)
	ist       = time.FixedZone("IST", 5*3600+1800)
)

// ErrBad is a request the service refuses as malformed.
var ErrBad = errors.New("bad request")

func bad(f string, a ...any) error { return fmt.Errorf("%w: %s", ErrBad, fmt.Sprintf(f, a...)) }

func checkRef(name, v string) error {
	if !idRe.MatchString(v) {
		return bad("%s: 4-64 of A-Z a-z 0-9 _ -", name)
	}
	if aadhaarRe.MatchString(v) {
		return bad("%s looks like an Aadhaar number; send the salted digest", name)
	}
	return nil
}

// OrderRequest is a purchase. An agent's order names the mandate and carries its closed mandate (JWS).
type OrderRequest struct {
	OrderID         string `json:"order_id"`
	InvestorRef     string `json:"investor_ref"`
	InvestorAccount string `json:"investor_account"`
	HolderName      string `json:"holder_name"`
	SchemeCode      string `json:"scheme_code"`
	AmountMinor     int64  `json:"amount_minor"`
	NomineeHash     string `json:"nominee_hash"`
	MandateID       string `json:"mandate_id"`
	ClosedMandate   string `json:"closed_mandate"`
	// SIDSHA256 is the scheme information document the investor (or their agent) acted on. Required for agent
	// orders; when given it must be the current one.
	SIDSHA256 string `json:"sid_sha256"`
}

// SetBounds records the bounds the investor (not an agent) put on a mandate, and the account its orders debit.
func (s *Service) SetBounds(investorRef, account string, b Bounds) error {
	if err := checkRef("investor_ref", investorRef); err != nil {
		return err
	}
	if !acctRe.MatchString(account) {
		return bad("investor_account: a DIFME account name")
	}
	if err := b.Valid(); err != nil {
		return bad("%v", err)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if o, ok := s.owners[b.MandateID]; ok && o != investorRef {
		return bad("mandate %s belongs to another investor", b.MandateID)
	}
	s.bounds[b.MandateID], s.owners[b.MandateID], s.accts[b.MandateID] = b, investorRef, account
	return nil
}

// Place takes an order: origin "investor" (the person in the bank app) or "agent" (under a mandate with bounds).
func (s *Service) Place(ctx context.Context, origin string, r OrderRequest) (*Order, error) {
	for _, c := range [][2]string{{"order_id", r.OrderID}, {"investor_ref", r.InvestorRef}} {
		if err := checkRef(c[0], c[1]); err != nil {
			return nil, err
		}
	}
	if !acctRe.MatchString(r.InvestorAccount) {
		return nil, bad("investor_account: a DIFME account name")
	}
	if r.AmountMinor <= 0 {
		return nil, bad("amount_minor: positive")
	}
	sc, ok := Find(r.SchemeCode)
	if !ok {
		return nil, bad("no scheme %s", r.SchemeCode)
	}
	s.mu.Lock()
	if o, dup := s.orders[r.OrderID]; dup {
		s.mu.Unlock()
		if o.InvestorRef != r.InvestorRef || o.SchemeCode != r.SchemeCode || o.AmountMinor != r.AmountMinor {
			return nil, bad("order %s exists with other terms", r.OrderID)
		}
		return o, nil
	}
	s.mu.Unlock()
	o := &Order{OrderID: r.OrderID, Origin: origin, InvestorRef: r.InvestorRef, SchemeCode: sc.Code, AmountMinor: r.AmountMinor,
		NAVx4: sc.NAVx4, MandateID: r.MandateID, SIDSHA256: sc.SIDSHA256, applied: s.Now(), Simulated: true}
	refuse := func(why ...string) (*Order, error) {
		o.Status, o.Reasons = "refused", why
		s.mu.Lock()
		s.orders[o.OrderID] = o
		s.mu.Unlock()
		return o, nil
	}
	if r.SIDSHA256 != "" && r.SIDSHA256 != sc.SIDSHA256 {
		return refuse("the scheme information document changed: review the current one (GET /mf/v1/schemes/" + sc.Code + "/sid)")
	}
	if origin == "agent" && r.SIDSHA256 == "" {
		return refuse("sid_sha256: an agent order names the scheme information document the investor's agent acted on")
	}
	if k := KRAStatus(r.InvestorRef); k == "ON_HOLD" {
		return refuse("KRA: KYC on hold")
	}
	month := s.Now().In(ist).Format("2006-01")
	if origin == "agent" {
		s.mu.Lock()
		b, ok := s.bounds[r.MandateID]
		owner, acct := s.owners[r.MandateID], s.accts[r.MandateID]
		spent := s.spent[r.MandateID+"|"+month]
		s.mu.Unlock()
		if !ok || owner != r.InvestorRef {
			return refuse("no bounds set by the investor for mandate " + r.MandateID)
		}
		if acct != r.InvestorAccount {
			return refuse("the mandate's orders debit only the account the investor named")
		}
		if why := Check(b, sc, r.AmountMinor, spent, r.NomineeHash); len(why) > 0 {
			return refuse(why...)
		}
		if s.Mandates == nil {
			return refuse("no mandate service to check the closed mandate")
		}
		allowed, reasons, err := s.Mandates.Closed(ctx, r.MandateID, r.ClosedMandate, "mf-"+r.OrderID)
		if err != nil {
			return nil, err
		}
		if !allowed {
			return refuse(append([]string{"closed mandate refused"}, reasons...)...)
		}
	} else if r.AmountMinor < sc.MinOrderMinor {
		return refuse(fmt.Sprintf("below the scheme minimum %d", sc.MinOrderMinor))
	}
	failed := func(ctx context.Context, err error) {
		s.mu.Lock()
		o.Status, o.Reasons = "payment_failed", []string{err.Error()}
		s.mu.Unlock()
		if origin == "agent" {
			// the closed mandate's reservation goes back; its nonce stays spent, so a retry needs a new closed mandate
			if id := closedID(r.ClosedMandate); id == "" {
				o.Reasons = append(o.Reasons, "reservation not released: no closed mandate id")
			} else if rerr := s.Mandates.Release(ctx, r.MandateID, id, "payment_failed", "mf-release-"+r.OrderID); rerr != nil {
				o.Reasons = append(o.Reasons, "reservation not released: "+rerr.Error())
			} else {
				o.Reasons = append(o.Reasons, "mandate reservation released")
			}
		}
		s.mu.Lock()
		s.orders[o.OrderID] = o
		s.mu.Unlock()
	}
	if origin == "agent" { // counted against the investor's monthly bound from the start; given back if the payment fails
		s.mu.Lock()
		s.spent[r.MandateID+"|"+month] += r.AmountMinor
		s.mu.Unlock()
		inner := failed
		failed = func(ctx context.Context, err error) {
			s.mu.Lock()
			s.spent[r.MandateID+"|"+month] -= r.AmountMinor
			s.mu.Unlock()
			inner(ctx, err)
		}
	}
	corr := "mf-" + r.OrderID
	switch err := s.pay(ctx, corr, r.InvestorAccount, CollectionAccount(sc.AMC), r.AmountMinor, "MF purchase "+sc.Code); {
	case errors.Is(err, errPending):
		s.mu.Lock()
		o.Status, o.Reasons = "pending_settlement", []string{"units are allotted when the transfer completes"}
		s.orders[o.OrderID] = o
		c := *o
		s.mu.Unlock()
		s.later(corr, func(ctx context.Context) { s.complete(ctx, o, sc, r) }, failed)
		return &c, nil
	case err != nil:
		failed(ctx, err)
		return o, nil
	}
	s.complete(ctx, o, sc, r)
	return o, nil
}

// complete allots a paid order and, for a new folio, offers its credential.
func (s *Service) complete(ctx context.Context, o *Order, sc Scheme, r OrderRequest) {
	created := s.allot(o, sc, r.HolderName, r.NomineeHash)
	if created && s.Issuer != nil {
		f := s.Folio(o.FolioRef)
		claims := map[string]any{"folio_ref": f.FolioRef, "amc": f.AMC, "holder_name": f.HolderName, "kyc_status": KRAStatus(r.InvestorRef),
			"rta": "rta-sim", "scheme_codes": []string{sc.Code}, "nominee_registered": f.NomineeHash != ""}
		link, tx, err := s.Issuer.Offer(ctx, "MutualFundFolioVC", claims, "folio-"+f.FolioRef)
		s.mu.Lock()
		if err == nil {
			o.CredentialOffer = &Cred{Type: "MutualFundFolioVC", Link: link, TxCode: tx}
		} else {
			o.Reasons = append(o.Reasons, "folio credential not offered: "+err.Error())
		}
		s.mu.Unlock()
	}
}

// allot records the units at the NAV in the investor's folio with the fund house (opened on first purchase).
// Called once the funds are realised: with a Completion, when the PH-EE transfer completed (not when the channel
// accepted it). Simulated: the NAV is the scheme's fixed one, not the applicable day's.
func (s *Service) allot(o *Order, sc Scheme, holder, nominee string) (created bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	key := o.InvestorRef + "|" + sc.AMC
	ref, ok := s.byInv[key]
	if !ok {
		s.seq++
		ref = fmt.Sprintf("SIMF%s%06d", strings.ToUpper(sc.AMC[len(sc.AMC)-1:]), s.seq)
		s.folios[ref] = &Folio{FolioRef: ref, AMC: sc.AMC, InvestorRef: o.InvestorRef, HolderName: holder, NomineeHash: nominee,
			UnitsX4: map[string]int64{}, Simulated: true}
		s.byInv[key] = ref
		created = true
	}
	o.FolioRef = ref
	o.UnitsX4 = Units(o.AmountMinor, sc.NAVx4)
	o.Status, o.Reasons = "allotted", nil
	applied := o.applied
	if applied.IsZero() {
		applied = s.Now()
	}
	o.NAVDate = NAVDate(sc, applied, s.Now()).Format("2006-01-02")
	s.folios[ref].UnitsX4[sc.Code] += o.UnitsX4
	s.orders[o.OrderID] = o
	return created
}

// Folio returns a copy of the folio, or nil.
func (s *Service) Folio(ref string) *Folio {
	s.mu.Lock()
	defer s.mu.Unlock()
	f, ok := s.folios[ref]
	if !ok {
		return nil
	}
	c := *f
	c.UnitsX4 = map[string]int64{}
	for k, v := range f.UnitsX4 {
		c.UnitsX4[k] = v
	}
	return &c
}

// Order returns the order, or nil.
func (s *Service) Order(id string) *Order {
	s.mu.Lock()
	defer s.mu.Unlock()
	if o, ok := s.orders[id]; ok {
		c := *o
		return &c
	}
	return nil
}

// RegisterSIP records a SIP on an existing folio, debited NACH-style on debit_day; offers the SIPMandateVC.
// investor, when known (the gateway's identity), must own the folio.
func (s *Service) RegisterSIP(ctx context.Context, investor string, p SIP) (*SIP, *Cred, error) {
	if err := checkRef("sip_ref", p.SIPRef); err != nil {
		return nil, nil, err
	}
	if err := checkRef("mandate_ref", p.MandateRef); err != nil {
		return nil, nil, err
	}
	sc, ok := Find(p.SchemeCode)
	if !ok {
		return nil, nil, bad("no scheme %s", p.SchemeCode)
	}
	if p.DebitDay < 1 || p.DebitDay > 28 {
		return nil, nil, bad("debit_day: 1-28")
	}
	if p.AmountMinor < sc.MinOrderMinor || !acctRe.MatchString(p.InvestorAcct) {
		return nil, nil, bad("amount at least the scheme minimum, investor_account a DIFME account name")
	}
	f := s.Folio(p.FolioRef)
	if f == nil || f.AMC != sc.AMC || (investor != "" && f.InvestorRef != investor) {
		return nil, nil, bad("folio %s with %s required (make a first purchase)", p.FolioRef, sc.AMC)
	}
	s.mu.Lock()
	if old, dup := s.sips[p.SIPRef]; dup {
		s.mu.Unlock()
		return old, nil, nil
	}
	p.Status, p.StartDate, p.LastDebitMonth, p.Returns = "active", s.Now().In(ist).Format("2006-01-02"), "", 0
	c := p
	s.sips[p.SIPRef] = &c
	s.mu.Unlock()
	var cred *Cred
	if s.Issuer != nil {
		claims := map[string]any{"sip_ref": p.SIPRef, "folio_ref": p.FolioRef, "scheme_code": p.SchemeCode, "amount_minor": p.AmountMinor,
			"currency": "INR", "frequency": "monthly", "debit_day": p.DebitDay, "start_date": p.StartDate, "mandate_ref": p.MandateRef,
			"debit_rail": "nach-sim"}
		if link, tx, err := s.Issuer.Offer(ctx, "SIPMandateVC", claims, "sip-"+p.SIPRef); err == nil {
			cred = &Cred{Type: "SIPMandateVC", Link: link, TxCode: tx}
		}
	}
	return &c, cred, nil
}

// SIPResult is one NACH-style presentation's outcome.
type SIPResult struct {
	SIPRef  string `json:"sip_ref"`
	OrderID string `json:"order_id"`
	Status  string `json:"status"` // debited | returned | pending (the debit has not settled yet)
	Reason  string `json:"reason,omitempty"`
}

// RunNACH presents every active SIP due on the given date (debit day, once a month): a debit from the investor's
// account into the fund house's collection account, then the allotment. Three returns in a row pause the SIP.
// Simulated: no NACH file, no sponsor bank; the same A2A rail does the debit.
func (s *Service) RunNACH(ctx context.Context, date time.Time) []SIPResult {
	day, month := date.Day(), date.Format("2006-01")
	s.mu.Lock()
	var due []*SIP
	for _, p := range s.sips {
		if p.Status == "active" && p.DebitDay == day && p.LastDebitMonth != month {
			due = append(due, p)
		}
	}
	s.mu.Unlock()
	sort.Slice(due, func(i, j int) bool { return due[i].SIPRef < due[j].SIPRef })
	var out []SIPResult
	for _, p := range due {
		sc, _ := Find(p.SchemeCode)
		id := "sip-" + p.SIPRef + "-" + month
		r := SIPResult{SIPRef: p.SIPRef, OrderID: id}
		f := s.Folio(p.FolioRef)
		p := p
		returned := func(err error) {
			s.mu.Lock()
			p.Returns++
			p.LastDebitMonth = month
			if p.Returns >= 3 {
				p.Status = "paused"
			}
			s.mu.Unlock()
		}
		o := &Order{OrderID: id, Origin: "sip", InvestorRef: f.InvestorRef, SchemeCode: sc.Code, AmountMinor: p.AmountMinor, NAVx4: sc.NAVx4,
			MandateID: p.MandateRef, SIDSHA256: sc.SIDSHA256, applied: s.Now(), Simulated: true}
		debited := func() {
			s.allot(o, sc, f.HolderName, f.NomineeHash)
			s.mu.Lock()
			p.Returns, p.LastDebitMonth = 0, month
			s.mu.Unlock()
		}
		switch err := s.pay(ctx, "mf-"+id, p.InvestorAcct, CollectionAccount(sc.AMC), p.AmountMinor, "SIP "+p.SIPRef); {
		case errors.Is(err, errPending):
			s.mu.Lock()
			p.LastDebitMonth = month // presented: not again this month while the debit settles
			o.Status = "pending_settlement"
			s.orders[id] = o
			s.mu.Unlock()
			s.later("mf-"+id, func(context.Context) { debited() }, func(_ context.Context, err error) {
				s.mu.Lock()
				o.Status, o.Reasons = "payment_failed", []string{err.Error()}
				s.mu.Unlock()
				returned(err)
			})
			r.Status = "pending"
		case err != nil:
			r.Status, r.Reason = "returned", err.Error()
			returned(err)
		default:
			debited()
			r.Status = "debited"
		}
		out = append(out, r)
	}
	return out
}

// AddSignal records a simulated account-aggregator trigger. It moves no money: the investor's agent reads it and may
// propose an order, which then needs the mandate like any other.
func (s *Service) AddSignal(g Signal) (Signal, error) {
	if err := checkRef("investor_ref", g.InvestorRef); err != nil {
		return g, err
	}
	if g.Kind != "salary_credit" && g.Kind != "drift" {
		return g, bad("kind: salary_credit | drift")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.seq++
	g.ID, g.At, g.Simulated = fmt.Sprintf("aa-%06d", s.seq), s.Now().UTC().Format(time.RFC3339), true
	s.signals = append(s.signals, g)
	return g, nil
}

// Signals lists an investor's triggers.
func (s *Service) Signals(investor string) []Signal {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []Signal{}
	for _, g := range s.signals {
		if g.InvestorRef == investor {
			out = append(out, g)
		}
	}
	return out
}

// ── HTTP ──────────────────────────────────────────────────────────────────────────────────────────────────────────

// Handler serves the simulator. Paths by role (the mesh and the gateway decide who reaches which):
//
//	GET  /mf/v1/schemes                      catalogue (simulated, direct plans; ISIN-shaped codes, SID hashes)
//	GET  /mf/v1/schemes/{code}/sid           the scheme's simulated scheme information document (its SHA-256 is sid_sha256)
//	GET  /kra/v1/status/{investor_ref}       simulated KRA
//	POST /mf/v1/investor/orders              the investor's own order (bank app)
//	POST /mf/v1/investor/bounds              the investor sets a mandate's bounds (bank app)
//	POST /mf/v1/agent/orders                 an agent's order under a mandate (bounds + closed mandate)
//	GET  /mf/v1/orders/{id}                  an order
//	GET  /rta/v1/folios/{folio}              the RTA's folio
//	POST /mf/v1/sips                         register a SIP (bank app)
//	POST /nach/v1/run                        present the SIPs due on a date {"date":"2026-12-05"}
//	POST /aa/v1/signals                      simulated account-aggregator trigger
//	GET  /aa/v1/signals?investor_ref=        triggers for an investor
//
// identity is the investor and account the gateway vouches for (headers set from the customer's token), checked
// against what the body names. ok is false when the request was answered (refused).
func (s *Service) identity(w http.ResponseWriter, r *http.Request, investor, account *string) bool {
	hi, ha := r.Header.Get("X-Difme-Investor"), r.Header.Get("X-Difme-Account")
	// Both or neither: a token without the account claim gives only the investor header (the edge strips any the
	// client sent itself), and an order must not then be free to name an account.
	if (hi == "") != (ha == "") {
		reply(w, 401, map[string]string{"error": "the gateway's customer identity is incomplete (investor and account both required)"})
		return false
	}
	if hi == "" && ha == "" {
		if s.RequireIdentity {
			reply(w, 401, map[string]string{"error": "no customer identity from the gateway"})
			return false
		}
		return true
	}
	for _, c := range []struct {
		h string
		v *string
	}{{hi, investor}, {ha, account}} {
		if c.v == nil {
			continue
		}
		if *c.v != "" && *c.v != c.h {
			reply(w, 403, map[string]string{"error": "the request names another investor or account than the signed-in customer"})
			return false
		}
		*c.v = c.h
	}
	return true
}

// viewer is the signed-in investor for reads ("" when the caller is not the gateway).
func viewer(r *http.Request) string { return r.Header.Get("X-Difme-Investor") }

func (s *Service) Handler() http.Handler {
	m := http.NewServeMux()
	m.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { w.Write([]byte("ok")) })
	m.HandleFunc("GET /mf/v1/schemes", func(w http.ResponseWriter, _ *http.Request) { reply(w, 200, Catalog) })
	m.HandleFunc("GET /mf/v1/schemes/{code}/sid", func(w http.ResponseWriter, r *http.Request) {
		sc, ok := Find(r.PathValue("code"))
		if !ok {
			reply(w, 404, map[string]string{"error": "no scheme " + r.PathValue("code")})
			return
		}
		w.Header().Set("content-type", "text/plain; charset=utf-8")
		w.Header().Set("x-sid-sha256", sc.SIDSHA256)
		w.Write([]byte(SID(sc)))
	})
	m.HandleFunc("GET /kra/v1/status/{ref}", func(w http.ResponseWriter, r *http.Request) {
		ref := r.PathValue("ref")
		if err := checkRef("investor_ref", ref); err != nil {
			fail(w, err)
			return
		}
		reply(w, 200, map[string]any{"investor_ref": ref, "status": KRAStatus(ref), "kra": "kra-sim", "simulated": true})
	})
	order := func(origin string) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			var req OrderRequest
			if !decode(w, r, &req) {
				return
			}
			if origin == "investor" && !s.identity(w, r, &req.InvestorRef, &req.InvestorAccount) {
				return
			}
			o, err := s.Place(r.Context(), origin, req)
			if err != nil {
				fail(w, err)
				return
			}
			code := 201
			switch o.Status {
			case "allotted":
			case "pending_settlement":
				code = 202 // accepted; GET /mf/v1/orders/{id} shows the allotment once the transfer completes
			default:
				code = 422
			}
			reply(w, code, o)
		}
	}
	m.HandleFunc("POST /mf/v1/investor/orders", order("investor"))
	m.HandleFunc("POST /mf/v1/agent/orders", order("agent"))
	m.HandleFunc("POST /mf/v1/investor/bounds", func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			InvestorRef     string `json:"investor_ref"`
			InvestorAccount string `json:"investor_account"`
			Bounds
		}
		if !decode(w, r, &req) || !s.identity(w, r, &req.InvestorRef, &req.InvestorAccount) {
			return
		}
		if err := s.SetBounds(req.InvestorRef, req.InvestorAccount, req.Bounds); err != nil {
			fail(w, err)
			return
		}
		w.WriteHeader(204)
	})
	m.HandleFunc("GET /mf/v1/orders/{id}", func(w http.ResponseWriter, r *http.Request) {
		if o := s.Order(r.PathValue("id")); o != nil && (viewer(r) == "" || viewer(r) == o.InvestorRef) {
			reply(w, 200, o)
			return
		}
		reply(w, 404, map[string]string{"error": "no such order"})
	})
	m.HandleFunc("GET /rta/v1/folios/{ref}", func(w http.ResponseWriter, r *http.Request) {
		if f := s.Folio(r.PathValue("ref")); f != nil && (viewer(r) == "" || viewer(r) == f.InvestorRef) {
			reply(w, 200, f)
			return
		}
		reply(w, 404, map[string]string{"error": "no such folio"})
	})
	m.HandleFunc("POST /mf/v1/sips", func(w http.ResponseWriter, r *http.Request) {
		var req SIP
		investor := ""
		if !decode(w, r, &req) || !s.identity(w, r, &investor, &req.InvestorAcct) {
			return
		}
		p, cred, err := s.RegisterSIP(r.Context(), investor, req)
		if err != nil {
			fail(w, err)
			return
		}
		reply(w, 201, map[string]any{"sip": p, "credential_offer": cred})
	})
	m.HandleFunc("POST /nach/v1/run", func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Date string `json:"date"`
		}
		if !decode(w, r, &req) {
			return
		}
		d, err := time.ParseInLocation("2006-01-02", req.Date, ist)
		if err != nil {
			fail(w, bad("date: yyyy-mm-dd"))
			return
		}
		reply(w, 200, map[string]any{"date": req.Date, "results": s.RunNACH(r.Context(), d), "simulated": true})
	})
	m.HandleFunc("POST /aa/v1/signals", func(w http.ResponseWriter, r *http.Request) {
		var g Signal
		if !decode(w, r, &g) {
			return
		}
		g, err := s.AddSignal(g)
		if err != nil {
			fail(w, err)
			return
		}
		reply(w, 201, g)
	})
	m.HandleFunc("GET /aa/v1/signals", func(w http.ResponseWriter, r *http.Request) {
		ref := r.URL.Query().Get("investor_ref")
		if err := checkRef("investor_ref", ref); err != nil {
			fail(w, err)
			return
		}
		reply(w, 200, s.Signals(ref))
	})
	return m
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	d := json.NewDecoder(io.LimitReader(r.Body, 64<<10))
	d.DisallowUnknownFields()
	if err := d.Decode(v); err != nil {
		reply(w, 400, map[string]string{"error": "body: " + err.Error()})
		return false
	}
	return true
}

func fail(w http.ResponseWriter, err error) {
	if errors.Is(err, ErrBad) {
		reply(w, 400, map[string]string{"error": err.Error()})
		return
	}
	reply(w, 502, map[string]string{"error": err.Error()})
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}

// ── adapters ──────────────────────────────────────────────────────────────────────────────────────────────────────

// Memory is an in-memory ledger for tests and local runs: accounts with balances (an account not seen before starts
// with Opening); a payment beyond the balance fails.
type Memory struct {
	mu       sync.Mutex
	Balances map[string]int64
	Opening  int64
	Paid     []string
}

func (m *Memory) Pay(_ context.Context, corr, payer, payee string, amount int64, _ string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if _, seen := m.Balances[payer]; !seen {
		m.Balances[payer] = m.Opening
	}
	if m.Balances[payer] < amount {
		return fmt.Errorf("insufficient funds in %s", payer)
	}
	m.Balances[payer] -= amount
	m.Balances[payee] += amount
	m.Paid = append(m.Paid, corr)
	return nil
}

// PHEE pays through Mifos PH-EE's channel connector: an on-us account-to-account transfer between two Fineract
// accounts addressed by ACCOUNT_ID (DifmeOnUsTransfer). 2xx = accepted by the channel. The channel takes a Keycloak
// token of client difme-mf with realm role ph-ee-transfer (client credentials; empty TokenURL sends none).
type PHEE struct {
	ChannelURL, Tenant               string
	TokenURL, ClientID, ClientSecret string
	HTTP                             *http.Client

	mu       sync.Mutex
	token    string
	tokenExp time.Time
}

func (p *PHEE) bearer(ctx context.Context) (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.token != "" && time.Now().Before(p.tokenExp) {
		return p.token, nil
	}
	form := "grant_type=client_credentials&client_id=" + url.QueryEscape(p.ClientID) + "&client_secret=" + url.QueryEscape(p.ClientSecret)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, p.TokenURL, strings.NewReader(form))
	req.Header.Set("content-type", "application/x-www-form-urlencoded")
	r, err := p.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer r.Body.Close()
	var t struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := json.NewDecoder(r.Body).Decode(&t); err != nil || t.AccessToken == "" {
		return "", fmt.Errorf("keycloak token: HTTP %d", r.StatusCode)
	}
	p.token, p.tokenExp = t.AccessToken, time.Now().Add(time.Duration(t.ExpiresIn-30)*time.Second)
	return p.token, nil
}

func (p *PHEE) Pay(ctx context.Context, corr, payer, payee string, amount int64, note string) error {
	body := map[string]any{
		"payer":  map[string]any{"partyIdInfo": map[string]string{"partyIdType": "ACCOUNT_ID", "partyIdentifier": payer}},
		"payee":  map[string]any{"partyIdInfo": map[string]string{"partyIdType": "ACCOUNT_ID", "partyIdentifier": payee, "fspId": p.Tenant}},
		"amount": map[string]string{"amount": fmt.Sprintf("%d.%02d", amount/100, amount%100), "currency": "INR"},
		"note":   note,
	}
	b, _ := json.Marshal(body)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, p.ChannelURL+"/channel/transfer", bytes.NewReader(b))
	req.Header.Set("content-type", "application/json")
	req.Header.Set("Platform-TenantId", p.Tenant)
	req.Header.Set("X-CorrelationID", corr)
	if p.TokenURL != "" {
		t, err := p.bearer(ctx)
		if err != nil {
			return err
		}
		req.Header.Set("Authorization", "Bearer "+t)
	}
	r, err := p.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer r.Body.Close()
	if r.StatusCode/100 != 2 {
		msg, _ := io.ReadAll(io.LimitReader(r.Body, 300))
		return fmt.Errorf("PH-EE channel: HTTP %d %s", r.StatusCode, msg)
	}
	return nil
}

// Fluxnova reads how a PH-EE on-us transfer ended from the process engine's history, as exchange-svc does
// (PH-EE's operations app is not deployed): the latest DifmeOnUsTransfer instance whose clientCorrelationId is the
// correlation id; COMPLETED at end event "done" is DONE, at "failed" REJECTED, anywhere else or terminated FAILED.
type Fluxnova struct {
	EngineURL, Basic string // .../engine-rest, user:password
	Tenant           string
	HTTP             *http.Client
}

func (f Fluxnova) get(ctx context.Context, path string, out any) error {
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimSuffix(f.EngineURL, "/")+"/"+path, nil)
	req.Header.Set("Accept", "application/json")
	if f.Basic != "" {
		req.Header.Set("Authorization", "Basic "+base64.StdEncoding.EncodeToString([]byte(f.Basic)))
	}
	r, err := f.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer r.Body.Close()
	if r.StatusCode/100 != 2 {
		return fmt.Errorf("Fluxnova HTTP %d", r.StatusCode)
	}
	return json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(out)
}

func (f Fluxnova) Outcome(ctx context.Context, corr string) (string, string, error) {
	var inst []struct {
		ID    string `json:"id"`
		State string `json:"state"`
	}
	q := url.Values{"processDefinitionKey": {"DifmeOnUsTransfer-" + f.Tenant}, "variables": {"clientCorrelationId_eq_" + corr},
		"sortBy": {"startTime"}, "sortOrder": {"desc"}}
	if err := f.get(ctx, "history/process-instance?"+q.Encode(), &inst); err != nil {
		return "", "", err
	}
	if len(inst) == 0 {
		return "", "", nil
	}
	p := inst[0]
	if p.State != "COMPLETED" {
		if strings.HasPrefix(p.State, "EXTERNALLY_TERMINATED") || strings.HasPrefix(p.State, "INTERNALLY_TERMINATED") {
			return "FAILED", "transfer instance " + p.ID + " " + p.State, nil
		}
		return "", "", nil
	}
	var ends []struct {
		ActivityID string `json:"activityId"`
	}
	q = url.Values{"processInstanceId": {p.ID}, "activityType": {"noneEndEvent"}}
	if err := f.get(ctx, "history/activity-instance?"+q.Encode(), &ends); err != nil {
		return "", "", err
	}
	end := ""
	if len(ends) > 0 {
		end = ends[0].ActivityID
	}
	switch end {
	case "done":
		return "DONE", p.ID, nil
	case "failed":
		return "REJECTED", "refused by the core banking system (DifmeOnUsTransfer failed)", nil
	}
	return "FAILED", "transfer ended at '" + end + "': funds may be blocked, an operator must look", nil
}

// VC talks to vc-mandate-svc: the closed-mandate check and the OpenID4VCI offers.
type VC struct {
	URL  string
	HTTP *http.Client
}

func (v VC) post(ctx context.Context, path, key string, body any, out any) (int, error) {
	b, _ := json.Marshal(body)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, v.URL+path, bytes.NewReader(b))
	req.Header.Set("content-type", "application/json")
	req.Header.Set("Idempotency-Key", key)
	r, err := v.HTTP.Do(req)
	if err != nil {
		return 0, err
	}
	defer r.Body.Close()
	if out != nil {
		json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(out)
	}
	return r.StatusCode, nil
}

func (v VC) Closed(ctx context.Context, id, jws, key string) (bool, []string, error) {
	var res struct {
		Allowed bool     `json:"allowed"`
		Reasons []string `json:"reasons"`
	}
	code, err := v.post(ctx, "/v1/mandates/"+id+"/closed", key, map[string]string{"jws": jws}, &res)
	if err != nil {
		return false, nil, err
	}
	if code != 200 && code != 422 {
		return false, []string{fmt.Sprintf("mandate service HTTP %d", code)}, nil
	}
	return code == 200 && res.Allowed, res.Reasons, nil
}

func (v VC) Release(ctx context.Context, id, closed, reason, key string) error {
	code, err := v.post(ctx, "/v1/mandates/"+id+"/release", key, map[string]string{"closed_mandate_id": closed, "reason": reason}, nil)
	if err != nil {
		return err
	}
	if code != 200 {
		return fmt.Errorf("mandate service HTTP %d", code)
	}
	return nil
}

func (v VC) Offer(ctx context.Context, config string, claims map[string]any, key string) (string, string, error) {
	var res struct {
		Link   string `json:"offer_link"`
		TxCode string `json:"tx_code"`
	}
	code, err := v.post(ctx, "/v1/issuer/offers", key, map[string]any{"credential_configuration_id": config, "claims": claims, "tx_code": true}, &res)
	if err != nil {
		return "", "", err
	}
	if code != 201 && code != 200 {
		return "", "", fmt.Errorf("issuer HTTP %d", code)
	}
	return res.Link, res.TxCode, nil
}
