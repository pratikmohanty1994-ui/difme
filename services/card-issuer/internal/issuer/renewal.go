package issuer

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"strings"
	"time"
)

// Card renewal and reissue (card management).
//
//   - RENEWAL (expiry due) and REPLACEMENT (damaged card): the PAN is kept or a new one issued by product setting
//     (Issuer.NewPANOnRenewal). LOST_STOLEN: always a new PAN, the old card blocked at once.
//   - Same PAN: new expiry, so a new CVV2 (same CVK; the dCVV2 key is per PAN and unchanged); the PIN (PVV) stays. The
//     previous expiry and its CVV2 stay valid until the grace date or the first use of the new expiry.
//   - New PAN: a new card record on the same account (the vault seals the new PAN and indexes it; the old record is
//     kept), CVV2 and dCVV2 follow the new PAN; the PIN cannot carry over (the PVV is bound to the PAN), so the new
//     card needs a PIN (GeneratePIN / SetPIN). The old card stays valid until the grace date or the new card's first
//     use, then is REPLACED. A credit line's open authorisations count on both cards, statements move to the new one.
//   - RunRenewals renews every active card DefaultLeadDays before it expires. A new or renewed card is BureauDue until a
//     bureau file with it has been made (perso.go); its Delivery then says how far it got (bureau.go).
//   - Tokens the network issued for the old PAN (cards on file, agents' cards) move to the new one: SyncTokens asks the
//     network until it has done so, and tells it a kept PAN's new expiry. A lost card's too: the thief has the plastic, not the merchants' tokens.
//   - The cardholder is told (notice.go): NoticeDue until a message went out.
//   - Both cards are found by PAN (scheme-sim routes the BIN's cards to card-issuer; the ACS looks them up here).

// Renewal reasons.
const (
	Renewal     = "RENEWAL"
	Replacement = "REPLACEMENT"
	LostStolen  = "LOST_STOLEN"
)

// DefaultGraceDays: how long the old card (or the old expiry) stays usable after a renewal or replacement.
const DefaultGraceDays = 45

// DefaultLeadDays: how long before its expiry a card is renewed, so that the new one arrives in time.
const DefaultLeadDays = 45

// lateDays: a card that expired this recently is still renewed (the job may have been down); an older one is left alone.
const lateDays = 60

// RenewRequest asks for a renewed or reissued card.
type RenewRequest struct {
	Reason    string `json:"reason"`              // RENEWAL, REPLACEMENT or LOST_STOLEN
	GraceDays int    `json:"graceDays,omitempty"` // default Issuer.GraceDays (DefaultGraceDays)
}

// Renewed is returned once: the (new) card with its PAN and CVV2 for the card bureau / the app's secure display.
type Renewed struct {
	Issued
	SamePAN     bool `json:"samePan"`
	PINRequired bool `json:"pinRequired"` // new PAN: no PIN yet
}

// Renew renews or reissues card id.
func (i *Issuer) Renew(ctx context.Context, id string, r RenewRequest) (Renewed, error) {
	if r.Reason != Renewal && r.Reason != Replacement && r.Reason != LostStolen {
		return Renewed{}, fmt.Errorf("%w: reason RENEWAL|REPLACEMENT|LOST_STOLEN", ErrInvalid)
	}
	if r.GraceDays < 0 || r.GraceDays > 180 {
		return Renewed{}, fmt.Errorf("%w: graceDays 0..180", ErrInvalid)
	}
	grace := r.GraceDays
	if grace == 0 {
		grace = i.GraceDays
	}
	if grace == 0 {
		grace = DefaultGraceDays
	}
	i.mu.Lock() // a payment at the same moment writes the same record
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Renewed{}, err
	}
	switch {
	case c.Status == "REPLACED" || c.ReplacedBy != "":
		return Renewed{}, fmt.Errorf("%w: card already replaced by %s", ErrInvalid, c.ReplacedBy)
	case c.Status == "BLOCKED" && r.Reason != LostStolen:
		return Renewed{}, fmt.Errorf("%w: blocked card: only LOST_STOLEN reissue", ErrInvalid)
	}
	until := i.now().AddDate(0, 0, grace)
	if end, err := time.Parse("0601", c.Expiry); err == nil && r.Reason == Renewal {
		// a renewal never shortens the card in the customer's hand: it ends with its month at the earliest
		if end = end.AddDate(0, 1, 0).Add(-time.Second); end.After(until) {
			until = end
		}
	}
	expiry := i.newExpiry()
	newPAN := r.Reason == LostStolen || i.NewPANOnRenewal[c.Product]
	defer func() {
		i.Audit(ctx, "card_renewal", "card", c.ID, "pan", c.MaskedPAN, "reason", r.Reason, "newPan", fmt.Sprint(newPAN))
	}()
	if !newPAN {
		if expiry == c.Expiry && r.Reason == Renewal {
			return Renewed{}, fmt.Errorf("%w: the card already has the renewal expiry %s", ErrInvalid, expiry)
		}
		cvv2, err := i.hsm.CVV2(ctx, c.PAN, expiry)
		if err != nil {
			return Renewed{}, fmt.Errorf("security module: %w", err)
		}
		if expiry != c.Expiry { // else a card made this month got damaged: the same card is made again
			c.PrevExpiry, c.PrevValidUntil, c.Expiry, c.FirstUsedAt = c.Expiry, &until, expiry, nil
			c.TokensDue = c.TokensDue || i.mover(c.Network) != nil // the network learns the new expiry
		}
		c.BureauDue, c.Delivery, c.NoticeDue = !c.Virtual && plastic(c.Network), nil, i.noticeDue(c)
		c.ActivationDue, c.ActivationAsked, c.ActivationSay = nil, nil, "" // the one in the post never works; the next one is activated
		if err := i.store.PutCard(ctx, c); err != nil {
			return Renewed{}, err
		}
		return Renewed{Issued: Issued{Card: c, PANFull: c.PAN, CVV2: cvv2}, SamePAN: true}, nil
	}
	if c.PushTopic == "" {
		c.PushTopic = newTopic()
	}
	pan := i.drawPAN(ctx, c.Network)
	cvv2, err := i.hsm.CVV2(ctx, pan, expiry)
	if err != nil {
		return Renewed{}, fmt.Errorf("security module: %w", err)
	}
	n := Card{ID: "card-" + randomDigits(12), PAN: pan, MaskedPAN: Mask(pan), Expiry: expiry, Product: c.Product, Account: c.Account,
		LimitMinor: c.LimitMinor, Status: "ACTIVE", Holder: c.Holder, Channels: c.Channels, Email: c.Email, Mobile: c.Mobile, CreatedAt: i.now(), Replaces: c.ID,
		Network: c.Network, Virtual: c.Virtual, BureauDue: !c.Virtual && plastic(c.Network), TokensDue: i.mover(c.Network) != nil, NoticeDue: i.noticeDue(c), PushTopic: c.PushTopic,
		// the cardholder's limits, and what is already spent of them today, go on with the new card
		Agent: c.Agent, AgentDay: c.AgentDay, AgentDayMinor: c.AgentDayMinor, Controls: c.Controls, Day: c.Day, DayMinor: c.DayMinor}
	if err := i.store.PutCard(ctx, n); err != nil {
		return Renewed{}, err
	}
	if c.Product == Credit { // the billing cycle continues on the new card
		if st, err := i.store.LastStatement(ctx, c.ID); err == nil {
			st.CardID = n.ID
			if err := i.store.PutStatement(ctx, st); err != nil {
				return Renewed{}, err
			}
		} else if !errors.Is(err, ErrNotFound) {
			return Renewed{}, err
		}
	}
	c.ReplacedBy, c.BureauDue, c.NoticeDue, c.ActivationSay = n.ID, false, "", "" // the next card's notice says it all
	if r.Reason == LostStolen {
		c.Status = "BLOCKED"
	} else {
		c.ValidUntil = &until
	}
	if err := i.store.PutCard(ctx, c); err != nil {
		return Renewed{}, err
	}
	return Renewed{Issued: Issued{Card: n, PANFull: pan, CVV2: cvv2}, PINRequired: true}, nil
}

// Reissued is what an operator sees of a renewed or reissued card: no PAN and no CVV2.
type Reissued struct {
	Card        Card `json:"card"`
	SamePAN     bool `json:"samePan"`
	PINRequired bool `json:"pinRequired"`
}

// RunRenewals is the daily job: it renews the active cards that expire within leadDays. One card that fails does not
// hold up the others; it is tried again the next day.
func (i *Issuer) RunRenewals(ctx context.Context, leadDays int) (renewed, failed int, err error) {
	ids, err := i.store.ExpiringCards(ctx, i.now().AddDate(0, 0, -lateDays).Format("0601"), i.now().AddDate(0, 0, leadDays).Format("0601"))
	if err != nil {
		return 0, 0, err
	}
	for _, id := range ids {
		if _, err := i.Renew(ctx, id, RenewRequest{Reason: Renewal}); err != nil {
			slog.Error("renewal", "card", id, "err", err)
			failed++
		} else {
			renewed++
		}
	}
	return renewed, failed, nil
}

// SyncTokens tells the networks about the replaced and renewed cards they don't know yet, oldest card first. A network
// that can't be told now doesn't hold up another one's cards.
func (i *Issuer) SyncTokens(ctx context.Context) error {
	ids, err := i.store.TokensDue(ctx)
	if err != nil {
		return err
	}
	var errs []error
	failed := map[string]bool{}
	for _, id := range ids {
		n, err := i.store.Card(ctx, id)
		if err != nil {
			return err
		}
		move := i.mover(n.Network)
		if move == nil || failed[n.Network] {
			continue // in order: a later replacement of the same card waits for the earlier one
		}
		from := n.PAN
		if n.Replaces != "" { // moved already, and only the expiry is new since: asking twice is fine
			old, err := i.store.Card(ctx, n.Replaces)
			if err != nil {
				return err
			}
			from = old.PAN
		}
		if err := move(ctx, from, n.PAN, n.Expiry); err != nil {
			failed[n.Network] = true
			errs = append(errs, fmt.Errorf("card %s: %w", id, err))
			continue
		}
		if err := i.tokensMoved(ctx, id, n.Expiry); err != nil {
			return err
		}
	}
	return errors.Join(errs...)
}

func (i *Issuer) tokensMoved(ctx context.Context, id, expiry string) error {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return err
	}
	if c.Expiry != expiry {
		return nil // renewed meanwhile: the next pass says so
	}
	c.TokensDue = false
	return i.store.PutCard(ctx, c)
}

// NetworkTokens is MoveTokens over the network's port for issuers (scheme-sim ISSUERS_LISTEN).
func NetworkTokens(url string) func(ctx context.Context, oldPAN, newPAN, expiry string) error {
	client := &http.Client{Timeout: 5 * time.Second}
	return func(ctx context.Context, oldPAN, newPAN, expiry string) error {
		body, _ := json.Marshal(map[string]string{"oldPan": oldPAN, "newPan": newPAN, "expiry": expiry})
		req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(url, "/")+"/issuers/tokens/move", bytes.NewReader(body))
		if err != nil {
			return err
		}
		req.Header.Set("Content-Type", "application/json")
		res, err := client.Do(req)
		if err != nil {
			return err
		}
		defer res.Body.Close()
		if res.StatusCode != 200 {
			return fmt.Errorf("the network answered HTTP %d", res.StatusCode)
		}
		return nil
	}
}

// firstUse records a card's first approved use and ends the grace of what it replaced: the card it replaces becomes
// REPLACED; with the same PAN, presenting the new expiry ends the previous one's validity. Caller holds i.mu.
func (i *Issuer) firstUse(ctx context.Context, id string, newExpiryPresented bool) {
	c, err := i.store.Card(ctx, id) // re-read under the lock
	if err != nil {
		return
	}
	changed := false
	if c.FirstUsedAt == nil {
		t := i.now()
		c.FirstUsedAt, changed = &t, true
		if c.Replaces != "" {
			if old, err := i.store.Card(ctx, c.Replaces); err == nil && old.Status == "ACTIVE" && old.ReplacedBy == c.ID {
				old.Status = "REPLACED"
				if err := i.store.PutCard(ctx, old); err != nil {
					slog.Error("renewal: retiring the replaced card", "card", old.ID, "err", err)
				}
			}
		}
	}
	if newExpiryPresented && c.PrevExpiry != "" {
		c.PrevExpiry, c.PrevValidUntil, changed = "", nil, true
	}
	if changed {
		if err := i.store.PutCard(ctx, c); err != nil {
			slog.Error("renewal: recording first use", "card", c.ID, "err", err)
		}
	}
}
