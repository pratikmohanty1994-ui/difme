package agentpsp

import (
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"time"
)

// Owner controls (the cardholder over their agents), checked on every credential request before the network is asked.
//
// Paying on its own is off by default and granted per mandate: a mandate is attended (each purchase approved by the
// cardholder) unless the agent asks for an autonomous one and the cardholder approves that with the passkey, the
// consent page saying the agent will pay without asking, within the mandate's limits. A buying partner's standing
// mandate for ShopBot is such an autonomous mandate: approved once, then ShopBot buys inside it unattended.
//
// On top, whatever the mandate:
//
//   - each agent, per cardholder: AutoApproveUpToMinor (on autonomous mandates, purchases above it still need the
//     cardholder's passkey; 0 = no threshold), TotalLimitMinor (everything this agent spends on this cardholder's
//     cards; 0 = none) and Status (ACTIVE, PAUSED, REVOKED: revoked is final and cancels the agent's mandates);
//   - per cardholder: DailyCapMinor across all their agents (calendar day in Config.Location; 0 = none).
//
// A purchase that needs approval is pushed to the cardholder (consent page, passkey); the agent gets
// ErrApprovalRequired with the approval's id and asks again with it once approved. Approving re-approves the mandate
// at the network (fresh cardholder verification there too) and covers that one purchase, up to its amount, at that
// merchant, within ApprovalLifetime. The passkey approval of a mandate likewise covers the first purchase after it.
//
// Changes that tighten (pause, revoke, lower or set a limit) apply at once; changes that loosen (resume, raise or
// remove a limit) wait for the cardholder's passkey (ErrConfirmRequired with a consent page).

const ApprovalLifetime = 10 * time.Minute

var (
	ErrApprovalRequired = errors.New("the cardholder must approve this purchase")
	ErrConfirmRequired  = errors.New("the cardholder must confirm this change with their passkey")
	ErrAgentPaused      = errors.New("the cardholder paused this agent")
	ErrAgentRevoked     = errors.New("the cardholder revoked this agent")
	ErrLimit            = errors.New("over the cardholder's limit")
	ErrRecurrence       = errors.New("the mandate has bought as often as it may in this period")
	ErrMerchant         = errors.New("the merchant is not one of the mandate's merchants")
)

// Refusal codes in the API's answers.
const (
	CodeApprovalRequired = "approval_required"
	CodeAgentPaused      = "agent_paused"
	CodeAgentRevoked     = "agent_revoked"
	CodeAgentLimit       = "agent_total_limit"
	CodeDailyCap         = "daily_cap"
	CodeMandateLimit     = "mandate_limit"
	CodePurchaseLimit    = "purchase_limit"
	CodeRecurrence       = "recurrence"
	CodeMerchant         = "merchant_not_in_mandate"
)

// AgentControls is what a cardholder allows one agent.
type AgentControls struct {
	AutoApproveUpToMinor int64  `json:"autoApproveUpToMinor"`
	TotalLimitMinor      int64  `json:"totalLimitMinor"`
	Status               string `json:"status"`
}

// Controls are a cardholder's: their daily cap and each agent's controls.
type Controls struct {
	DailyCapMinor int64                     `json:"dailyCapMinor"`
	Agents        map[string]*AgentControls `json:"agents"`
}

// LimitError says which limit a purchase would break.
type LimitError struct {
	Code             string
	LimitMinor, Used int64
}

func (e *LimitError) Error() string {
	return fmt.Sprintf("%s: limit %s, already %s", e.Code, money(e.LimitMinor), money(e.Used))
}
func (e *LimitError) Unwrap() error { return ErrLimit }

// ApprovalError carries the purchase approval the cardholder was asked for.
type ApprovalError struct{ ID, URL string }

func (e *ApprovalError) Error() string { return ErrApprovalRequired.Error() }
func (e *ApprovalError) Unwrap() error { return ErrApprovalRequired }

// ConfirmError carries the settings change waiting for the cardholder's passkey.
type ConfirmError struct{ ID, URL string }

func (e *ConfirmError) Error() string { return ErrConfirmRequired.Error() }
func (e *ConfirmError) Unwrap() error { return ErrConfirmRequired }

// approval is one purchase waiting for (or approved by) the cardholder.
type approval struct {
	ID, MandateID, AgentID, CardholderID, Merchant string
	AmountMinor                                    int64
	Status                                         string // PENDING, APPROVED, USED
	Created, ApprovedAt                            time.Time
}

// change is a loosening settings change waiting for the cardholder's passkey.
type change struct {
	ID, CardholderID, AgentID string // AgentID "" for the daily cap
	Agent                     *AgentControls
	DailyCapMinor             int64
	Created                   time.Time
	Applied                   bool
	cardRef                   string // the card whose passkey confirms
}

func defaultControls() *AgentControls { return &AgentControls{Status: "ACTIVE"} }

// controlsFor: caller holds p.mu.
func (p *PSP) controlsFor(cardholderID string) *Controls {
	c, ok := p.ctl[cardholderID]
	if !ok {
		c = &Controls{Agents: map[string]*AgentControls{}}
		p.ctl[cardholderID] = c
	}
	return c
}

// agentControls: caller holds p.mu.
func (p *PSP) agentControls(cardholderID, agentID string) *AgentControls {
	c := p.controlsFor(cardholderID)
	a, ok := c.Agents[agentID]
	if !ok {
		a = defaultControls()
		c.Agents[agentID] = a
	}
	return a
}

// Controls returns a copy of a cardholder's controls.
func (p *PSP) Controls(cardholderID string) Controls {
	p.mu.Lock()
	defer p.mu.Unlock()
	c := p.controlsFor(cardholderID)
	out := Controls{DailyCapMinor: c.DailyCapMinor, Agents: map[string]*AgentControls{}}
	for id, a := range c.Agents {
		cp := *a
		out.Agents[id] = &cp
	}
	return out
}

// looser: does next allow anything cur does not?
func looser(cur, next *AgentControls) bool {
	limitLooser := func(c, n int64) bool { return (c != 0 && n == 0) || (c != 0 && n > c) }
	switch {
	case cur.Status == "PAUSED" && next.Status == "ACTIVE":
		return true
	case limitLooser(cur.AutoApproveUpToMinor, next.AutoApproveUpToMinor):
		return true
	case limitLooser(cur.TotalLimitMinor, next.TotalLimitMinor):
		return true
	}
	return false
}

// SetAgentControls changes what a cardholder allows an agent. Tightening applies at once (revoking cancels the
// agent's mandates on this cardholder's cards); loosening returns a *ConfirmError for the passkey.
func (p *PSP) SetAgentControls(cardholderID, agentID string, next AgentControls) (*AgentControls, error) {
	if next.Status == "" {
		next.Status = "ACTIVE"
	}
	if next.Status != "ACTIVE" && next.Status != "PAUSED" && next.Status != "REVOKED" {
		return nil, fmt.Errorf("%w: status ACTIVE, PAUSED or REVOKED", ErrInvalidInput)
	}
	if next.AutoApproveUpToMinor < 0 || next.TotalLimitMinor < 0 {
		return nil, fmt.Errorf("%w: limits are minor units, 0 for none", ErrInvalidInput)
	}
	p.mu.Lock()
	if _, ok := p.agents[agentID]; !ok {
		p.mu.Unlock()
		return nil, ErrNotFound
	}
	cur := p.agentControls(cardholderID, agentID)
	if cur.Status == "REVOKED" {
		p.mu.Unlock()
		if next.Status == "REVOKED" {
			cp := *cur
			return &cp, nil
		}
		return nil, fmt.Errorf("%w: the agent is revoked", ErrState)
	}
	if looser(cur, &next) {
		ch, err := p.newChange(cardholderID, agentID, &next, 0)
		p.mu.Unlock()
		if err != nil {
			return nil, err
		}
		p.cfg.Notify(cardholderID, "Confirm new limits for "+agentName(p, agentID), p.changeURL(ch.ID))
		return nil, &ConfirmError{ID: ch.ID, URL: p.changeURL(ch.ID)}
	}
	*cur = next
	cp := *cur
	p.mu.Unlock()
	log.Printf("agent-psp: cardholder %s set agent %s: %+v", cardholderID, agentID, cp)
	if next.Status == "REVOKED" {
		p.cancelAgentMandates(cardholderID, agentID)
	}
	return &cp, nil
}

// SetDailyCap sets a cardholder's daily cap across agents (lowering at once, raising or removing with the passkey).
func (p *PSP) SetDailyCap(cardholderID string, capMinor int64) (int64, error) {
	if capMinor < 0 {
		return 0, fmt.Errorf("%w: dailyCapMinor", ErrInvalidInput)
	}
	p.mu.Lock()
	c := p.controlsFor(cardholderID)
	if (c.DailyCapMinor != 0 && capMinor == 0) || (c.DailyCapMinor != 0 && capMinor > c.DailyCapMinor) {
		ch, err := p.newChange(cardholderID, "", nil, capMinor)
		p.mu.Unlock()
		if err != nil {
			return 0, err
		}
		p.cfg.Notify(cardholderID, "Confirm a new daily limit for your agents", p.changeURL(ch.ID))
		return 0, &ConfirmError{ID: ch.ID, URL: p.changeURL(ch.ID)}
	}
	c.DailyCapMinor = capMinor
	p.mu.Unlock()
	return capMinor, nil
}

// newChange: caller holds p.mu.
func (p *PSP) newChange(cardholderID, agentID string, a *AgentControls, capMinor int64) (*change, error) {
	ref := ""
	for _, c := range p.cards {
		if c.CardholderID == cardholderID && c.Passkey {
			ref = c.Ref
			break
		}
	}
	if ref == "" {
		return nil, fmt.Errorf("%w: the cardholder has no passkey to confirm with", ErrState)
	}
	ch := &change{ID: newID("chg_"), CardholderID: cardholderID, AgentID: agentID, Agent: a, DailyCapMinor: capMinor, Created: p.cfg.Now(), cardRef: ref}
	p.changes[ch.ID] = ch
	return ch, nil
}

func (p *PSP) changeURL(id string) string { return p.publicBase() + "/consent/controls/" + id }

func (p *PSP) approvalURL(id string) string { return p.publicBase() + "/consent/purchase/" + id }

// ChangeOptions starts the passkey assertion that confirms a settings change.
func (p *PSP) ChangeOptions(id string) (map[string]any, error) {
	p.mu.Lock()
	ch, ok := p.changes[id]
	p.mu.Unlock()
	if !ok || ch.Applied || p.cfg.Now().Sub(ch.Created) > ApprovalLifetime {
		return nil, ErrNotFound
	}
	c, err := p.card(ch.cardRef)
	if err != nil {
		return nil, err
	}
	return p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/attestation/options", map[string]any{"type": "AUTHENTICATE", "reasonCode": "PAYMENT", "clientReferenceId": ch.ID})
}

// ConfirmChange applies a settings change once the network verified the cardholder's passkey assertion.
func (p *PSP) ConfirmChange(id string, assertion json.RawMessage) (map[string]any, error) {
	p.mu.Lock()
	ch, ok := p.changes[id]
	p.mu.Unlock()
	if !ok || ch.Applied || p.cfg.Now().Sub(ch.Created) > ApprovalLifetime {
		return nil, ErrNotFound
	}
	c, err := p.card(ch.cardRef)
	if err != nil {
		return nil, err
	}
	out, err := p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/attestation/result", map[string]any{"clientReferenceId": ch.ID, "fidoBlob": assertion})
	if err != nil {
		return nil, err
	}
	if out["verified"] != "AUTHENTICATE" {
		return nil, fmt.Errorf("%w: the network did not verify an assertion", ErrState)
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if ch.Applied {
		return nil, ErrNotFound
	}
	ch.Applied = true
	if ch.Agent == nil {
		p.controlsFor(ch.CardholderID).DailyCapMinor = ch.DailyCapMinor
		log.Printf("agent-psp: cardholder %s confirmed daily cap %s with the passkey", ch.CardholderID, money(ch.DailyCapMinor))
		return map[string]any{"status": "applied", "dailyCapMinor": ch.DailyCapMinor}, nil
	}
	cur := p.agentControls(ch.CardholderID, ch.AgentID)
	if cur.Status == "REVOKED" {
		return nil, fmt.Errorf("%w: the agent is revoked", ErrState)
	}
	*cur = *ch.Agent
	log.Printf("agent-psp: cardholder %s confirmed agent %s controls with the passkey: %+v", ch.CardholderID, ch.AgentID, *cur)
	return map[string]any{"status": "applied", "agentId": ch.AgentID, "controls": *cur}, nil
}

// cancelAgentMandates cancels a revoked agent's mandates on the cardholder's cards (best effort, at the network too).
func (p *PSP) cancelAgentMandates(cardholderID, agentID string) {
	p.mu.Lock()
	var ids []string
	for id, m := range p.mand {
		if m.CardholderID == cardholderID && m.AgentID == agentID && m.Status != "CANCELLED" {
			ids = append(ids, id)
		}
	}
	p.mu.Unlock()
	for _, id := range ids {
		if err := p.CancelMandate("", id); err != nil {
			// the network may refuse (credentials not yet confirmed); the PSP cancels on its side regardless, and the
			// revoked agent gets nothing more here either way
			log.Printf("agent-psp: network cancel of mandate %s (revoked agent %s): %v; cancelled at the PSP", id, agentID, err)
			p.mu.Lock()
			p.mand[id].Status = "CANCELLED"
			p.mu.Unlock()
		}
	}
}

// spent sums a cardholder's credentials (all agents, or one) since a time; declined, cancelled and failed ones don't
// count. Caller holds p.mu.
func (p *PSP) spent(cardholderID, agentID string, since time.Time) int64 {
	var n int64
	for _, c := range p.creds {
		if c.cardholderID != cardholderID || (agentID != "" && c.agentID != agentID) || c.issued.Before(since) {
			continue
		}
		switch c.Confirmed {
		case "DECLINED", "CANCELLED", "ERROR":
			continue
		}
		n += c.AmountMinor
	}
	return n
}

// mandateSpent is what a mandate's credentials add up to, across its merchants (not declined, cancelled or failed).
// Caller holds p.mu.
func (p *PSP) mandateSpent(mandateID string) int64 {
	var n int64
	for _, c := range p.creds {
		if c.MandateID != mandateID {
			continue
		}
		switch c.Confirmed {
		case "DECLINED", "CANCELLED", "ERROR":
			continue
		}
		n += c.AmountMinor
	}
	return n
}

// purchasesThisPeriod counts a mandate's purchases since its recurrence period began; refused ones don't count. Caller
// holds p.mu.
func (p *PSP) purchasesThisPeriod(m *Mandate) (n int) {
	if m.Recurrence == nil {
		return 0
	}
	from := p.dayStart(p.cfg.Now())
	switch m.Recurrence.Every {
	case "WEEK":
		from = from.AddDate(0, 0, -(int(from.Weekday())+6)%7)
	case "MONTH":
		from = from.AddDate(0, 0, 1-from.Day())
	}
	for _, c := range p.creds {
		if c.MandateID != m.ID || c.issued.Before(from) || c.Confirmed == "DECLINED" || c.Confirmed == "CANCELLED" || c.Confirmed == "ERROR" {
			continue
		}
		n++
	}
	return n
}

func (p *PSP) spentOn(mandateID string) int64 {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.mandateSpent(mandateID)
}

func (p *PSP) dayStart(t time.Time) time.Time {
	loc := p.cfg.Location
	if loc == nil {
		loc = time.UTC
	}
	t = t.In(loc)
	return time.Date(t.Year(), t.Month(), t.Day(), 0, 0, 0, 0, loc)
}

// authorise is the owner-control check for one purchase. It returns the approval it consumed (to give back if the
// network then refuses), or an error: paused, revoked, a limit, or a new purchase approval to wait for. Caller does
// not hold p.mu.
func (p *PSP) authorise(m *Mandate, amount int64, merchant, approvalID, debitID string) (*approval, error) {
	now := p.cfg.Now()
	p.mu.Lock()
	ac := p.agentControls(m.CardholderID, m.AgentID)
	switch ac.Status {
	case "PAUSED":
		p.mu.Unlock()
		return nil, ErrAgentPaused
	case "REVOKED":
		p.mu.Unlock()
		return nil, ErrAgentRevoked
	}
	if ac.TotalLimitMinor > 0 {
		if used := p.spent(m.CardholderID, m.AgentID, time.Time{}); used+amount > ac.TotalLimitMinor {
			p.mu.Unlock()
			return nil, &LimitError{Code: CodeAgentLimit, LimitMinor: ac.TotalLimitMinor, Used: used}
		}
	}
	if cap := p.controlsFor(m.CardholderID).DailyCapMinor; cap > 0 {
		if used := p.spent(m.CardholderID, "", p.dayStart(now)); used+amount > cap {
			p.mu.Unlock()
			return nil, &LimitError{Code: CodeDailyCap, LimitMinor: cap, Used: used}
		}
	}
	// an approval the cardholder gave for this purchase
	if approvalID != "" {
		a, ok := p.approvals[approvalID]
		if ok && a.MandateID == m.ID && a.AgentID == m.AgentID && a.Status == "APPROVED" && amount <= a.AmountMinor && merchant == a.Merchant &&
			now.Sub(a.ApprovedAt) <= ApprovalLifetime {
			a.Status = "USED"
			p.mu.Unlock()
			return a, nil
		}
		if ok && a.Status == "PENDING" {
			p.mu.Unlock()
			return nil, &ApprovalError{ID: a.ID, URL: p.approvalURL(a.ID)}
		}
	}
	mm := p.mand[m.ID]
	switch {
	case p.rbi(mm) && mm.coversNext && now.Sub(mm.ApprovedAt) <= ApprovalLifetime:
		// RBI: the AFA at the e-mandate's registration covers a first purchase made with it
		p.mu.Unlock()
		return nil, nil
	case p.rbi(mm) && p.rbiExempt(mm, amount, merchant, debitID, now):
		p.mu.Unlock()
		return nil, nil
	case p.rbi(mm):
		// RBI: not a pre-notified debit within the limit: the cardholder authenticates this purchase (passkey)
	case mm.PurchaseType == "PURCHASE_AUTONOMOUS" && (ac.AutoApproveUpToMinor == 0 || amount <= ac.AutoApproveUpToMinor):
		p.mu.Unlock()
		return nil, nil
	case mm.coversNext && now.Sub(mm.ApprovedAt) <= ApprovalLifetime:
		// the cardholder approved the mandate just now: that covers this first purchase
		p.mu.Unlock()
		return nil, nil
	}
	a := &approval{ID: newID("apr_"), MandateID: m.ID, AgentID: m.AgentID, CardholderID: m.CardholderID, Merchant: merchant, AmountMinor: amount,
		Status: "PENDING", Created: now}
	p.approvals[a.ID] = a
	p.mu.Unlock()
	p.cfg.Notify(m.CardholderID, fmt.Sprintf("Approve %s paying %s %s at %s", agentName(p, m.AgentID), money(amount), m.Currency, merchant), p.approvalURL(a.ID))
	log.Printf("agent-psp: purchase approval %s asked of cardholder %s: agent %s, %s %s at %s", a.ID, m.CardholderID, m.AgentID, money(amount), m.Currency, merchant)
	return nil, &ApprovalError{ID: a.ID, URL: p.approvalURL(a.ID)}
}

// giveBack returns an approval the network then refused, so the agent can ask again with it.
func (p *PSP) giveBack(a *approval) {
	if a == nil {
		return
	}
	p.mu.Lock()
	if a.Status == "USED" {
		a.Status = "APPROVED"
	}
	p.mu.Unlock()
}

// Approval is a purchase approval (for the consent page).
func (p *PSP) Approval(id string) (approval, *Mandate, error) {
	p.mu.Lock()
	a, ok := p.approvals[id]
	var cp approval
	if ok {
		cp = *a
	}
	p.mu.Unlock()
	if !ok {
		return approval{}, nil, ErrNotFound
	}
	m, err := p.Mandate("", cp.MandateID)
	return cp, m, err
}

// PurchaseOptions starts the cardholder's passkey assertion for a purchase approval (as a re-approval of its mandate).
func (p *PSP) PurchaseOptions(id string) (map[string]any, error) {
	a, m, err := p.Approval(id)
	if err != nil {
		return nil, err
	}
	if a.Status != "PENDING" || p.cfg.Now().Sub(a.Created) > ApprovalLifetime {
		return nil, ErrState
	}
	return p.ApprovalOptions(m.ID)
}

// ApprovePurchase takes the cardholder's passkey assertion for a purchase: the mandate is re-approved at the network
// and the approval is ready for the agent's next credential request.
func (p *PSP) ApprovePurchase(id string, assertion json.RawMessage) (map[string]any, error) {
	a, m, err := p.Approval(id)
	if err != nil {
		return nil, err
	}
	if a.Status != "PENDING" || p.cfg.Now().Sub(a.Created) > ApprovalLifetime {
		return nil, ErrState
	}
	if _, err := p.Approve(m.ID, assertion); err != nil {
		return nil, err
	}
	p.mu.Lock()
	aa := p.approvals[id]
	aa.Status, aa.ApprovedAt = "APPROVED", p.cfg.Now()
	p.mand[m.ID].coversNext = false // this approval is for its own purchase only
	p.mu.Unlock()
	log.Printf("agent-psp: purchase approval %s approved with the passkey (%s at %s)", id, money(a.AmountMinor), a.Merchant)
	return map[string]any{"status": "approved", "approvalId": id}, nil
}

func (p *PSP) change(id string) (change, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	ch, ok := p.changes[id]
	if !ok || ch.Applied {
		return change{}, false
	}
	return *ch, true
}

// SetRegistryStatus pauses, resumes or revokes an agent in the network's agent registry (the PSP registered it there):
// merchants then refuse its signed requests and the network its credentials, for every cardholder.
func (p *PSP) SetRegistryStatus(agentID, status, reason string) (map[string]any, error) {
	p.mu.Lock()
	_, ok := p.agents[agentID]
	p.mu.Unlock()
	if !ok {
		return nil, ErrNotFound
	}
	return p.call("PUT", "/vars/v1/agents/"+agentID+"/status", map[string]any{"status": status, "reason": reason})
}
