package issuer

import (
	"context"
	"fmt"
	"log/slog"
	"time"
)

// Pre-authorisations (escrow settlement leg): a hold the merchant completes later, for at most its amount, within its
// validity. The network marks the request a pre-authorisation (ISO 8583:1987 field 25 = 06); the issuer keeps the hold
// until ValidUntil (DefaultPreAuthValidity unless set), after which it lapses and the funds are released. Before then
// the merchant may ask to extend it with a zero-amount pre-authorisation that names the original (field 90): the issuer
// approves it while the card can still be charged and restarts the validity; it holds nothing new.

// DefaultPreAuthValidity is how long a pre-authorisation holds funds unless extended.
const DefaultPreAuthValidity = 30 * 24 * time.Hour

// Response codes for pre-authorisation servicing.
const (
	InvalidTxn = "12" // not a live pre-authorisation (lapsed, completed, reversed)
)

func (i *Issuer) preAuthValidity() time.Duration {
	if i.PreAuthValidity > 0 {
		return i.PreAuthValidity
	}
	return DefaultPreAuthValidity
}

// live is a pre-authorisation that still holds funds.
func (i *Issuer) live(a Auth) bool {
	return a.State == "HELD" && a.PreAuth && a.ValidUntil != nil && !i.now().After(*a.ValidUntil)
}

// Extend answers a zero-amount extension of pre-authorisation id: approved ("00") with the new validity while the hold
// is live and the card can still be charged, else the decline code. The hold amount does not change.
func (i *Issuer) Extend(ctx context.Context, id string) (Auth, string, error) {
	i.mu.Lock()
	defer i.mu.Unlock()
	a, err := i.store.Auth(ctx, id)
	if err != nil {
		return Auth{}, "", err
	}
	if !i.live(a) {
		return a, InvalidTxn, nil
	}
	c, err := i.store.Card(ctx, a.CardID)
	if err != nil {
		return a, "", err
	}
	switch {
	case c.Status == "BLOCKED":
		return a, DoNotHonour, nil
	case c.Status != "ACTIVE" && c.Status != "REPLACED": // a replaced card's line goes on with its replacement
		return a, Restricted, nil
	case c.Expiry < i.now().Format("0601") && c.ReplacedBy == "":
		return a, Expired, nil
	}
	until := i.now().Add(i.preAuthValidity())
	a.ValidUntil = &until
	a.Extensions++
	if err := i.store.PutAuth(ctx, a); err != nil {
		return a, "", err
	}
	slog.InfoContext(ctx, "pre-authorisation extended", "auth", a.ID, "card", c.ID, "validUntil", until, "extensions", a.Extensions)
	return a, Approved, nil
}

// ExpirePreAuths releases the pre-authorisations whose validity has passed (state EXPIRED); it returns how many.
func (i *Issuer) ExpirePreAuths(ctx context.Context) (int, error) {
	lapsed, err := i.store.LapsedPreAuths(ctx, i.now())
	if err != nil {
		return 0, err
	}
	n := 0
	for _, x := range lapsed {
		i.mu.Lock()
		a, err := i.store.Auth(ctx, x.ID)
		if err == nil && a.State == "HELD" && a.PreAuth && a.ValidUntil != nil && i.now().After(*a.ValidUntil) {
			err = i.releaseHold(ctx, a)
			if err == nil {
				a.State = "EXPIRED"
				err = i.store.PutAuth(ctx, a)
				n++
			}
		}
		i.mu.Unlock()
		if err != nil {
			return n, fmt.Errorf("pre-authorisation %s: %w", x.ID, err)
		}
	}
	return n, nil
}

// releaseHold gives back a debit card's hold (credit cards hold through open-to-buy, which counts HELD only).
func (i *Issuer) releaseHold(ctx context.Context, a Auth) error {
	c, err := i.store.Card(ctx, a.CardID)
	if err != nil {
		return err
	}
	if c.Product == Debit && a.HoldRef != 0 {
		return i.ledger.Release(ctx, c.Account, a.HoldRef)
	}
	return nil
}
