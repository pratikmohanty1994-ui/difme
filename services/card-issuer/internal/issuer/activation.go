package issuer

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"
)

// Card activation (ADR-024). A card can be taken from the post, so from the moment the bureau posts it the plastic pays
// for nothing (response code 78) until its holder says they have it: signed in to the bank's app, through the bank's
// staff, or by using its chip with its PIN, which never travels with the card.
//
// What doesn't wait: a token of the card at a merchant or an agent, which a thief of the plastic doesn't have, and the
// card being replaced, which goes on until the new one is used (renewal.go).
//
// A card nobody activates within activationWait is asked about once more. A credit card still not activated
// activationAnswer later is closed, as RBI's card directions require of issuers (consent asked after 30 days, closed
// after 7 working days without it; ten days are never fewer than seven working days in a week with one holiday).
const (
	activationWait   = 30 * 24 * time.Hour
	activationAnswer = 10 * 24 * time.Hour
)

// What a cardholder is told.
const (
	sayPosted = "POSTED"
	sayAsked  = "ASKED"
	sayClosed = "CLOSED"
)

func (c *Card) sayActivation(what string, told bool) {
	if told {
		c.ActivationSay = what
	}
}

// Activate records that the cardholder has the card. Doing so again changes nothing.
func (i *Issuer) Activate(ctx context.Context, id string) (Card, error) {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Card{}, err
	}
	if !live(c) {
		return Card{}, fmt.Errorf("%w: only an active card can be activated", ErrInvalid)
	}
	if c.ActivationDue == nil {
		return c, nil
	}
	return i.activated(ctx, c, "asked")
}

// activated is Activate for a caller that holds i.mu.
func (i *Issuer) activated(ctx context.Context, c Card, how string) (Card, error) {
	c.ActivationDue, c.ActivationAsked, c.ActivationSay = nil, nil, ""
	if err := i.store.PutCard(ctx, c); err != nil {
		return c, err
	}
	i.Audit(ctx, "card_activated", "card", c.ID, "how", how)
	return c, nil
}

// RunActivations is the daily job: it asks about the cards posted long ago, and closes the credit cards nobody answers for.
func (i *Issuer) RunActivations(ctx context.Context) error {
	ids, err := i.store.ActivationsDue(ctx, i.now().Add(-activationWait))
	if err != nil {
		return err
	}
	var errs []error
	for _, id := range ids {
		if err := i.chase(ctx, id); err != nil {
			errs = append(errs, fmt.Errorf("card %s: %w", id, err))
		}
	}
	return errors.Join(errs...)
}

func (i *Issuer) chase(ctx context.Context, id string) error {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return err
	}
	now := i.now()
	switch {
	case !live(c) || c.ActivationDue == nil:
		return nil // activated or replaced meanwhile
	case c.ActivationAsked == nil:
		if i.Notify == nil || (c.Email == "" && c.Mobile == "") {
			// nobody closes a card over a question its holder may not have got
			slog.WarnContext(ctx, "card not activated and no way to ask its holder", "card", id)
			return nil
		}
		c.ActivationAsked = &now
		c.sayActivation(sayAsked, true)
	case c.Product != Credit || c.ActivationSay != "" || now.Before(c.ActivationAsked.Add(activationAnswer)):
		return nil // not asked yet, or time to answer left
	default:
		c.Status = "BLOCKED"
		c.sayActivation(sayClosed, i.Notify != nil)
		i.Audit(ctx, "card_closed", "card", id, "why", "never activated")
	}
	return i.store.PutCard(ctx, c)
}

func activationNotice(c Card, topic string) Notice {
	n := Notice{Card: c.ID, Topic: topic, Email: c.Email, Mobile: c.Mobile}
	last := last4(c.PAN)
	const how = "activate it in the bank's app, or pay once in a shop with its chip and PIN."
	switch c.ActivationSay {
	case sayPosted:
		n.Title = "Your card is on its way"
		n.Text = fmt.Sprintf("Your DIFME card ending %s is in the post. It can't be used until you have it: then %s If it doesn't come within 10 days, call us.", last, how)
	case sayAsked:
		n.Title = "Do you have your card?"
		n.Text = fmt.Sprintf("Your DIFME card ending %s was sent to you a month ago and isn't activated. If you have it, %s If you don't, call us.", last, how)
		if c.Product == Credit {
			n.Text += fmt.Sprintf(" If it isn't activated by %s, we close it. That costs you nothing.", c.ActivationAsked.Add(activationAnswer).Format("2 January 2006"))
		}
	default:
		n.Title = "Your card is closed"
		n.Text = fmt.Sprintf("Your DIFME card ending %s was never activated, so we closed it. That costs you nothing. If you want a card, call us.", last)
	}
	return n
}

func (i *Issuer) sendActivation(ctx context.Context, id string) error {
	c, err := i.store.Card(ctx, id)
	if err != nil || c.ActivationSay == "" {
		return err
	}
	topic, err := i.PushTopic(ctx, id)
	if err != nil {
		return err
	}
	if err := i.Notify(ctx, activationNotice(c, topic)); err != nil {
		return err
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	now, err := i.store.Card(ctx, id)
	if err != nil {
		return err
	}
	if now.ActivationSay != c.ActivationSay {
		return nil // something else to say meanwhile
	}
	if now.ActivationSay == sayAsked { // the time to answer runs from when they were asked
		at := i.now()
		now.ActivationAsked = &at
	}
	now.ActivationSay = ""
	return i.store.PutCard(ctx, now)
}

// CustomerCard is what a cardholder's app sees of a card on their account.
type CustomerCard struct {
	ID            string `json:"id"`
	Last4         string `json:"last4"`
	Expiry        string `json:"expiry"` // YYMM
	Status        string `json:"status"`
	Network       string `json:"network,omitempty"`
	Delivery      string `json:"delivery,omitempty"`
	ActivationDue bool   `json:"activationDue"`
	Replaced      bool   `json:"replaced"` // it works until ValidUntil or until its successor is used
	PushTopic     string `json:"pushTopic"`
	// Of a credit card, when the ledger could be asked.
	Credit *CustomerCredit `json:"credit,omitempty"`
}

// CustomerCredit is a credit card's line and the bill that is open on it.
type CustomerCredit struct {
	LimitMinor     int64 `json:"limitMinor"`
	OpenToBuyMinor int64 `json:"openToBuyMinor"`
	Bill           *Bill `json:"bill,omitempty"`
}

// Bill is the last statement until its due date is over.
type Bill struct {
	AmountMinor     int64  `json:"amountMinor"`
	MinimumDueMinor int64  `json:"minimumDueMinor"`
	DueDate         string `json:"dueDate"` // YYYY-MM-DD
}

// credited is what a credit card's holder is shown of its account. The card itself is shown without it, for a lost one has to
// be stopped whether or not the ledger answers.
func (i *Issuer) credited(ctx context.Context, c Card) *CustomerCredit {
	open, err := i.openToBuy(ctx, c)
	if err != nil {
		slog.Warn("credit line not known", "card", c.ID, "err", err)
		return nil
	}
	v := &CustomerCredit{LimitMinor: c.LimitMinor, OpenToBuyMinor: max(open, 0)}
	s, err := i.store.LastStatement(ctx, c.ID)
	if err == nil && s.ClosingMinor > 0 && s.Grace == "" && i.now().Before(s.DueDate) {
		v.Bill = &Bill{AmountMinor: s.ClosingMinor, MinimumDueMinor: s.MinimumDueMinor, DueDate: s.DueDate.Format(time.DateOnly)}
	}
	return v
}

// CardsOf lists the cards on a deposit account (Debit) or a loan (Credit) that its holder still has to do with, newest first.
func (i *Issuer) CardsOf(ctx context.Context, product string, account int64) ([]CustomerCard, error) {
	ids, err := i.store.CardsOn(ctx, product, account)
	if err != nil {
		return nil, err
	}
	out := []CustomerCard{}
	for n := len(ids) - 1; n >= 0; n-- {
		c, err := i.store.Card(ctx, ids[n])
		if err != nil {
			return nil, err
		}
		if c.Status == "REPLACED" || (c.ReplacedBy != "" && (c.Status == "BLOCKED" || (c.ValidUntil != nil && i.now().After(*c.ValidUntil)))) {
			continue
		}
		topic, err := i.PushTopic(ctx, c.ID)
		if err != nil {
			return nil, err
		}
		v := CustomerCard{ID: c.ID, Last4: last4(c.PAN), Expiry: c.Expiry, Status: c.Status, Network: c.Network,
			ActivationDue: c.ActivationDue != nil, Replaced: c.ReplacedBy != "", PushTopic: topic}
		if c.Delivery != nil {
			v.Delivery = c.Delivery.State
		}
		if c.Product == Credit {
			v.Credit = i.credited(ctx, c)
		}
		out = append(out, v)
	}
	return out, nil
}
