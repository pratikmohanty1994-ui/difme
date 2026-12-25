package upisim

import (
	"context"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

var ist = time.FixedZone("IST", 5*3600+1800)

// Score is what the rail tells the fraud system about one instruction (rule D05's DifmeIntentCtx).
type Score struct {
	Mandate       Mandate
	Instruction   Instruction
	PeriodCount   int
	PayeeChanged  bool
	DeviceChanged bool
	AgentChanged  bool
}

// Scorer answers whether an instruction may settle without asking the customer. False holds it; a scorer that cannot
// decide answers false, so an outage asks the customer instead of paying.
type Scorer interface {
	Clear(ctx context.Context, s Score) (clear bool, detail string)
}

// Rail keeps mandates, blocks and simulated accounts in memory (the simulator runs as one replica).
type Rail struct {
	Now      func() time.Time
	Scorer   Scorer
	HoldFor  time.Duration
	Opening  int64 // what a simulated payer account starts with, minor units
	mu       sync.Mutex
	mandates map[string]*Mandate
	instr    map[string]*Instruction // mandate id + "/" + instruction id
	order    map[string][]string     // mandate id -> instruction ids, oldest first
	accounts map[string]int64
	payouts  map[string]Payout
}

// escrow holds what customers paid to the commerce engine's payees, for a basket ("basket:<id>") or a bill ("bill:<ref>"): those are virtual accounts over it.
const escrow = "escrow"

func account(payee string) string {
	if strings.HasPrefix(payee, "basket:") || strings.HasPrefix(payee, "bill:") {
		return escrow
	}
	return payee
}

// Payout is money the commerce engine owes a seller or a biller, sent from the escrow.
type Payout struct {
	ID          string `json:"payout_id"`
	Payee       string `json:"payee"`
	Currency    string `json:"currency"`
	AmountMinor int64  `json:"amount_minor"`
}

func New(scorer Scorer, opening int64) *Rail {
	return &Rail{Now: time.Now, Scorer: scorer, HoldFor: 10 * time.Minute, Opening: opening,
		mandates: map[string]*Mandate{}, instr: map[string]*Instruction{}, order: map[string][]string{}, accounts: map[string]int64{escrow: 0}, payouts: map[string]Payout{}}
}

var (
	idRe  = regexp.MustCompile(`^[A-Za-z0-9_-]{8,64}$`)
	refRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9:._@-]{0,127}$`)
	// a 12-digit run could be an identity number: no reference may contain one (ADR-034 §8)
	digits12 = regexp.MustCompile(`[0-9]{12}`)
	catRe    = regexp.MustCompile(`^[a-z0-9_]{1,40}$`)
	ccyRe    = regexp.MustCompile(`^[A-Z]{3}$`)
)

func ref(name, v string) error {
	if !refRe.MatchString(v) || digits12.MatchString(v) {
		return Invalid(name + ": an opaque reference (1 to 128 of A-Z a-z 0-9 : . _ @ -, no 12-digit number)")
	}
	return nil
}

func validate(m Mandate, now time.Time) error {
	if !idRe.MatchString(m.ID) {
		return Invalid("mandate_id: 8 to 64 of A-Z a-z 0-9 _ -")
	}
	for n, v := range map[string]string{"owner": m.Owner, "agent": m.Agent, "payee": m.Payee} {
		if err := ref(n, v); err != nil {
			return err
		}
	}
	if m.Owner == m.Payee {
		return Invalid("payee: the owner cannot be the payee")
	}
	if !catRe.MatchString(m.Category) {
		return Invalid("category: 1 to 40 of a-z 0-9 _")
	}
	if !ccyRe.MatchString(m.Currency) {
		return Invalid("currency: ISO 4217")
	}
	if m.NotAfter.IsZero() || !m.NotAfter.After(m.NotBefore) || !m.NotAfter.After(now) {
		return Invalid("not_after: must be in the future and after not_before")
	}
	if m.NotAfter.After(now.AddDate(1, 0, 1)) {
		return Invalid("not_after: at most one year ahead")
	}
	if m.Mode != Authorised && m.Mode != UserConsented && m.Mode != Autonomous {
		return Invalid("mode: authorised, user_consented or autonomous")
	}
	l := m.Limits
	switch m.Kind {
	case Recurring:
		if l.PerPaymentMinor <= 0 || l.PerPeriodMinor < l.PerPaymentMinor || l.TotalMinor < l.PerPeriodMinor || l.PeriodCount <= 0 {
			return Invalid("limits: 0 < per_payment_minor <= per_period_minor <= total_minor, and period_count > 0")
		}
		if l.Period != "day" && l.Period != "week" && l.Period != "month" {
			return Invalid("limits.period: day, week or month")
		}
		if m.BlockMinor != 0 {
			return Invalid("block_minor: only for a block")
		}
	case Block:
		if m.BlockMinor <= 0 || l.PerPaymentMinor < 0 || l.PerPaymentMinor > m.BlockMinor {
			return Invalid("block_minor: positive, and at least per_payment_minor")
		}
		if l.PerPeriodMinor != 0 || l.PeriodCount != 0 || l.Period != "" || l.TotalMinor != 0 {
			return Invalid("limits: a block has only per_payment_minor")
		}
	default:
		return Invalid("kind: recurring or block")
	}
	return nil
}

func sameTerms(a, b Mandate) bool {
	return a.Kind == b.Kind && a.Mode == b.Mode && a.Owner == b.Owner && a.Agent == b.Agent && a.Payee == b.Payee && a.Category == b.Category &&
		a.Currency == b.Currency && a.Limits == b.Limits && a.BlockMinor == b.BlockMinor &&
		a.NotBefore.Equal(b.NotBefore) && a.NotAfter.Equal(b.NotAfter)
}

func (r *Rail) balance(ref string) int64 {
	b, ok := r.accounts[ref]
	if !ok {
		b = r.Opening
		r.accounts[ref] = b
	}
	return b
}

// Create registers a mandate the customer approved on the trusted surface (the gateway checked that). A block takes its
// amount off the payer's account at once. Idempotent by id: the same terms answer the mandate, others are a conflict.
func (r *Rail) Create(m Mandate) (Mandate, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.Now()
	if m.NotBefore.IsZero() {
		m.NotBefore = now
	}
	if old, ok := r.mandates[m.ID]; ok {
		r.expire(old, now)
		if !sameTerms(*old, m) {
			return Mandate{}, ErrConflict
		}
		return *old, nil
	}
	if err := validate(m, now); err != nil {
		return Mandate{}, err
	}
	m.State, m.Simulated = Active, true
	m.SettledMinor, m.ReleasedMinor, m.RemainingMinor, m.LastUsed = 0, 0, 0, nil
	if m.Kind == Block {
		if r.balance(m.Owner) < m.BlockMinor {
			return Mandate{}, Invalid(LimitFunds)
		}
		r.accounts[m.Owner] -= m.BlockMinor
		m.RemainingMinor = m.BlockMinor
	}
	r.mandates[m.ID] = &m
	return m, nil
}

// expire ends a mandate past its window and refuses holds nobody confirmed in time. A block gives back what is left.
func (r *Rail) expire(m *Mandate, now time.Time) {
	for _, id := range r.order[m.ID] {
		if i := r.instr[m.ID+"/"+id]; i.State == Held && !now.Before(*i.HoldUntil) {
			refuse(i, LimitUnconfirmed)
		}
	}
	if m.State == Active && !now.Before(m.NotAfter) {
		r.close(m, Expired, LimitWindow)
	}
}

func refuse(i *Instruction, limit string) {
	i.State, i.Limit, i.Outcome, i.HoldUntil = Refused, limit, "", nil
}

func (r *Rail) close(m *Mandate, state, limit string) {
	m.State = state
	for _, id := range r.order[m.ID] {
		if i := r.instr[m.ID+"/"+id]; i.State == Held {
			refuse(i, limit)
		}
	}
	if m.Kind == Block {
		r.accounts[m.Owner] += m.RemainingMinor
		m.ReleasedMinor += m.RemainingMinor
		m.RemainingMinor = 0
	}
}

func periodStart(p string, t time.Time) time.Time {
	t = t.In(ist)
	d := time.Date(t.Year(), t.Month(), t.Day(), 0, 0, 0, 0, ist)
	switch p {
	case "week":
		return d.AddDate(0, 0, -(int(d.Weekday())+6)%7) // Monday
	case "month":
		return time.Date(t.Year(), t.Month(), 1, 0, 0, 0, 0, ist)
	}
	return d
}

// usage counts what settled and what is reserved (held or being scored), so parallel instructions cannot pass a limit
// together.
type usage struct {
	total, period, pending int64
	count                  int
}

func (r *Rail) usage(m *Mandate, now time.Time, except string) usage {
	var u usage
	from := periodStart(m.Limits.Period, now)
	for _, id := range r.order[m.ID] {
		i := r.instr[m.ID+"/"+id]
		if id == except || i.State == Refused {
			continue
		}
		u.total += i.AmountMinor
		if i.State != Settled {
			u.pending += i.AmountMinor
		}
		if !i.At.Before(from) {
			u.period += i.AmountMinor
			u.count++
		}
	}
	return u
}

// breach names the first limit the amount would pass, or "".
func (r *Rail) breach(m *Mandate, amount int64, now time.Time, except string) string {
	switch {
	case m.State == Revoked:
		return LimitRevoked
	case m.State != Active || now.Before(m.NotBefore):
		return LimitWindow
	case m.Limits.PerPaymentMinor > 0 && amount > m.Limits.PerPaymentMinor:
		return LimitPerPayment
	}
	u := r.usage(m, now, except)
	if m.Kind == Block {
		if amount > m.RemainingMinor-u.pending {
			return LimitBlock
		}
		return ""
	}
	switch {
	case u.count+1 > m.Limits.PeriodCount:
		return LimitPeriodCount
	case amount > m.Limits.PerPeriodMinor-u.period:
		return LimitPerPeriod
	case amount > m.Limits.TotalMinor-u.total:
		return LimitTotal
	case amount > r.balance(m.Owner):
		return LimitFunds
	}
	return ""
}

func (r *Rail) settle(m *Mandate, i *Instruction, now time.Time) {
	if m.Kind == Block {
		m.RemainingMinor -= i.AmountMinor
	} else {
		r.accounts[m.Owner] = r.balance(m.Owner) - i.AmountMinor
	}
	to := account(i.Payee)
	r.accounts[to] = r.balance(to) + i.AmountMinor
	m.SettledMinor += i.AmountMinor
	t := now
	m.LastUsed = &t
	i.State, i.Outcome, i.HoldUntil = Settled, "", nil
}

// Instruct takes one instruction: refused with the limit's name, settled, or held for the customer (STEP_UP_REQUIRED).
// Idempotent by the instruction id.
func (r *Rail) Instruct(ctx context.Context, in Instruction) (Instruction, error) {
	if !idRe.MatchString(in.ID) {
		return Instruction{}, Invalid("instruction_id: 8 to 64 of A-Z a-z 0-9 _ -")
	}
	for n, v := range map[string]string{"agent": in.Agent, "payee": in.Payee} {
		if err := ref(n, v); err != nil {
			return Instruction{}, err
		}
	}
	if in.Device != "" {
		if err := ref("device", in.Device); err != nil {
			return Instruction{}, err
		}
	}
	if !catRe.MatchString(in.Category) {
		return Instruction{}, Invalid("category: 1 to 40 of a-z 0-9 _")
	}
	if in.AmountMinor <= 0 {
		return Instruction{}, Invalid("amount_minor: positive")
	}
	r.mu.Lock()
	m, ok := r.mandates[in.MandateID]
	if !ok {
		r.mu.Unlock()
		return Instruction{}, ErrNotFound
	}
	now := r.Now()
	r.expire(m, now)
	key := m.ID + "/" + in.ID
	if old, ok := r.instr[key]; ok {
		defer r.mu.Unlock()
		if old.AmountMinor != in.AmountMinor || old.Payee != in.Payee || old.Category != in.Category || old.Agent != in.Agent || old.Device != in.Device {
			return Instruction{}, ErrConflict
		}
		return shown(*old), nil
	}
	if in.Payee == m.Owner {
		r.mu.Unlock()
		return Instruction{}, Invalid("payee: the owner cannot be the payee")
	}
	i := &Instruction{ID: in.ID, MandateID: m.ID, AmountMinor: in.AmountMinor, Payee: in.Payee, Category: in.Category,
		Agent: in.Agent, Device: in.Device, State: Scoring, At: now, Simulated: true}
	limit := r.breach(m, i.AmountMinor, now, "")
	var last *Instruction
	for _, id := range r.order[m.ID] {
		if p := r.instr[m.ID+"/"+id]; p.State == Settled {
			last = p
		}
	}
	r.instr[key] = i
	r.order[m.ID] = append(r.order[m.ID], i.ID)
	if limit != "" {
		refuse(i, limit)
		defer r.mu.Unlock()
		return *i, nil
	}
	s := Score{Mandate: *m, Instruction: *i, PeriodCount: r.usage(m, now, "").count, AgentChanged: i.Agent != m.Agent}
	if last != nil {
		s.PayeeChanged, s.DeviceChanged = last.Payee != i.Payee, last.Device != i.Device
		s.AgentChanged = s.AgentChanged || last.Agent != i.Agent
	}
	r.mu.Unlock()

	// outside the lock: the amount is reserved, and the mandate may be revoked meanwhile
	clear := false
	if m.Mode == Autonomous || m.Mode == UserConsented && identical(s) {
		clear, _ = r.Scorer.Clear(ctx, s)
	}

	r.mu.Lock()
	defer r.mu.Unlock()
	now = r.Now()
	r.expire(m, now)
	if limit := r.breach(m, i.AmountMinor, now, i.ID); limit != "" {
		refuse(i, limit)
	} else if clear {
		r.settle(m, i, now)
	} else {
		until := now.Add(r.HoldFor)
		if until.After(m.NotAfter) {
			until = m.NotAfter
		}
		i.State, i.Outcome, i.HoldUntil = Held, "STEP_UP_REQUIRED", &until
	}
	return *i, nil
}

// identical: nothing about the instruction differs from what the customer signed or from the last payment.
func identical(s Score) bool {
	m, i := s.Mandate, s.Instruction
	return i.Payee == m.Payee && i.Category == m.Category && !s.PayeeChanged && !s.DeviceChanged && !s.AgentChanged
}

// shown hides the internal state from a retry that arrives while the first request is still being scored.
func shown(i Instruction) Instruction {
	if i.State == Scoring {
		i.State, i.Outcome = Held, "STEP_UP_REQUIRED"
	}
	return i
}

// Decide is the customer's answer to a held instruction, given on the trusted surface (the gateway checked that).
func (r *Rail) Decide(mandateID, id string, approve bool) (Instruction, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	m, i := r.mandates[mandateID], r.instr[mandateID+"/"+id]
	if m == nil || i == nil {
		return Instruction{}, ErrNotFound
	}
	now := r.Now()
	r.expire(m, now)
	if i.State != Held {
		if approve && i.State == Settled || !approve && i.State == Refused {
			return *i, nil // a repeated answer
		}
		return Instruction{}, ErrState
	}
	if !approve {
		refuse(i, LimitUnconfirmed)
	} else if limit := r.breach(m, i.AmountMinor, now, i.ID); limit != "" {
		refuse(i, limit)
	} else {
		r.settle(m, i, now)
	}
	return *i, nil
}

// Refund gives money of a settled instruction back to the payer: the payee's act, idempotent by its refund id. It
// never raises what the mandate still allows.
func (r *Rail) Refund(mandateID, id, refundID string, amount int64) (Instruction, error) {
	if !idRe.MatchString(refundID) || amount <= 0 {
		return Instruction{}, Invalid("refund_id: 8 to 64 of A-Z a-z 0-9 _ -; amount_minor: positive")
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	m, i := r.mandates[mandateID], r.instr[mandateID+"/"+id]
	if m == nil || i == nil {
		return Instruction{}, ErrNotFound
	}
	if i.State != Settled {
		return Instruction{}, ErrState
	}
	if had, ok := i.refunds[refundID]; ok {
		if had != amount {
			return Instruction{}, ErrConflict
		}
		return *i, nil
	}
	if amount > i.AmountMinor-i.RefundedMinor {
		return Instruction{}, Invalid("amount_minor: more than is left of the payment")
	}
	if i.refunds == nil {
		i.refunds = map[string]int64{}
	}
	i.refunds[refundID] = amount
	i.RefundedMinor += amount
	from := account(i.Payee)
	r.accounts[from] = r.balance(from) - amount
	r.accounts[m.Owner] = r.balance(m.Owner) + amount
	return *i, nil
}

// commissions is a shopping app's own account (OfferMate, ADR-046): what affiliate networks paid it, and what it pays its
// shoppers' cashback from. It opens with the balance every account does.
const commissions = "commissions"

// Pay sends a payout from the escrow, once per id. It never sends more than the escrow holds.
func (r *Rail) Pay(p Payout) error { return r.pay(escrow, p) }

// PayCashback sends a payout from the commissions account, under the same rules.
func (r *Rail) PayCashback(p Payout) error { return r.pay(commissions, p) }

func (r *Rail) pay(from string, p Payout) error {
	if !idRe.MatchString(p.ID) || !ccyRe.MatchString(p.Currency) || p.AmountMinor <= 0 {
		return Invalid("payout_id: 8 to 64 of A-Z a-z 0-9 _ -; currency: ISO 4217; amount_minor: positive")
	}
	if err := ref("payee", p.Payee); err != nil {
		return err
	}
	if to := account(p.Payee); to == escrow || to == commissions {
		return Invalid("payee: a payout goes to someone else")
	}
	key := from + "/" + p.ID
	r.mu.Lock()
	defer r.mu.Unlock()
	if had, ok := r.payouts[key]; ok {
		if had != p {
			return ErrConflict
		}
		return nil
	}
	if p.AmountMinor > r.balance(from) {
		return Invalid("amount_minor: more than the account holds")
	}
	r.accounts[from] -= p.AmountMinor
	r.accounts[p.Payee] = r.balance(p.Payee) + p.AmountMinor
	r.payouts[key] = p
	return nil
}

// Revoke ends a mandate at once; held instructions are refused and a block's remainder goes back.
func (r *Rail) Revoke(id string) (Mandate, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	m, ok := r.mandates[id]
	if !ok {
		return Mandate{}, ErrNotFound
	}
	r.expire(m, r.Now())
	if m.State == Active {
		r.close(m, Revoked, LimitRevoked)
	}
	return *m, nil
}

func (r *Rail) Get(id string) (Mandate, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	m, ok := r.mandates[id]
	if !ok {
		return Mandate{}, ErrNotFound
	}
	r.expire(m, r.Now())
	return *m, nil
}

// List answers one owner's mandates, by id.
func (r *Rail) List(owner string) []Mandate {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := []Mandate{}
	for _, m := range r.mandates {
		if m.Owner == owner {
			r.expire(m, r.Now())
			out = append(out, *m)
		}
	}
	sort.Slice(out, func(a, b int) bool { return out[a].ID < out[b].ID })
	return out
}

func (r *Rail) Instructions(id string) ([]Instruction, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	m, ok := r.mandates[id]
	if !ok {
		return nil, ErrNotFound
	}
	r.expire(m, r.Now())
	out := []Instruction{}
	for _, i := range r.order[id] {
		out = append(out, shown(*r.instr[id+"/"+i]))
	}
	return out, nil
}

// Headroom never says what is in the customer's account: a payment within it can still be refused for "funds".
func (r *Rail) Headroom(id string) (Headroom, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	m, ok := r.mandates[id]
	if !ok {
		return Headroom{}, ErrNotFound
	}
	now := r.Now()
	r.expire(m, now)
	h := Headroom{MandateID: id, State: m.State, Simulated: true}
	if m.State != Active || now.Before(m.NotBefore) {
		return h, nil
	}
	u := r.usage(m, now, "")
	if m.Kind == Block {
		h.TotalMinor = m.RemainingMinor - u.pending
		h.NextPaymentMinor = h.TotalMinor
		if p := m.Limits.PerPaymentMinor; p > 0 {
			h.NextPaymentMinor = min(p, h.TotalMinor)
		}
		return h, nil
	}
	h.TotalMinor = m.Limits.TotalMinor - u.total
	h.PeriodMinor = min(m.Limits.PerPeriodMinor-u.period, h.TotalMinor)
	h.PeriodInstructions = max(m.Limits.PeriodCount-u.count, 0)
	if h.PeriodInstructions > 0 {
		h.NextPaymentMinor = min(m.Limits.PerPaymentMinor, h.PeriodMinor)
	}
	return h, nil
}

// Sweep ends what has expired, so a block's remainder goes back even if nobody asks about it.
func (r *Rail) Sweep() {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.Now()
	for _, m := range r.mandates {
		r.expire(m, now)
	}
}
