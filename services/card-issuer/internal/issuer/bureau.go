package issuer

import (
	"context"
	"crypto/rand"
	"fmt"
	"time"
)

// What the card bureau does with a card (ADR-024). It asks for a file with the cards that have yet to be made (order),
// then says of each card, under that order, that it was made, posted, or came back undelivered. A card that is with
// nobody is made again: an order the bureau never answered goes back on the list after a day.

// Bureau states of a card.
const (
	Ordered  = "ORDERED"  // in a file the bureau got
	Made     = "MADE"     // personalised
	Posted   = "POSTED"   // on its way to the cardholder
	Returned = "RETURNED" // came back undelivered
	Rejected = "REJECTED" // the bureau could not make it
)

// bureauStep: what may follow a state.
var bureauStep = map[string]map[string]bool{Ordered: {Made: true, Rejected: true}, Made: {Posted: true}, Posted: {Returned: true}}

// bureauSilence: how long an order may stay unanswered before its cards are due again, and a made card unposted before
// operators see it.
const bureauSilence = 24 * time.Hour

// maxOrder is one bureau file's worth of cards.
const maxOrder = 500

// Delivery is where a card is between the issuer and its holder.
type Delivery struct {
	Order  string    `json:"order"`
	State  string    `json:"state"`
	Reason string    `json:"reason,omitempty"` // of REJECTED and RETURNED
	At     time.Time `json:"at"`
}

// PersoOrder is a file for the bureau: CardIDs in the order of the file's records, so that it can report on the cards
// without their numbers.
type PersoOrder struct {
	Order   string   `json:"order"`
	CardIDs []string `json:"cardIds"`
	File    string   `json:"file"`
}

// OrderCards gives the bureau its next file: the cards due, oldest first, at most max. No CardIDs: nothing to make. The
// bureau can't choose cards: naming some (Perso) is for the issuer's own operators.
func (i *Issuer) OrderCards(ctx context.Context, max int) (PersoOrder, error) {
	if max < 1 || max > maxOrder {
		return PersoOrder{}, fmt.Errorf("%w: max: 1 to %d", ErrInvalid, maxOrder)
	}
	ids, err := i.store.BureauDue(ctx, i.now().Add(-bureauSilence), max)
	if err != nil || len(ids) == 0 {
		return PersoOrder{CardIDs: []string{}}, err
	}
	return i.order(ctx, ids)
}

// order makes the file for these cards and notes on each that it is with the bureau.
func (i *Issuer) order(ctx context.Context, ids []string) (PersoOrder, error) {
	f, expiry, err := i.persoFile(ctx, ids)
	if err != nil {
		return PersoOrder{}, err
	}
	o := PersoOrder{Order: "ord-" + rand.Text(), CardIDs: ids, File: f}
	i.mu.Lock()
	defer i.mu.Unlock()
	for _, id := range ids {
		c, err := i.store.Card(ctx, id)
		if err != nil {
			return PersoOrder{}, err
		}
		if c.Expiry != expiry[id] {
			continue // renewed meanwhile: the card in this file is out of date, the new one still due
		}
		c.BureauDue, c.Delivery = false, &Delivery{Order: o.Order, State: Ordered, At: i.now()}
		c.ActivationDue, c.ActivationAsked, c.ActivationSay = nil, nil, "" // until this one is posted
		if err := i.store.PutCard(ctx, c); err != nil {
			return PersoOrder{}, err
		}
	}
	return o, nil
}

// ReportCard takes the bureau's word on a card of one of its orders. Saying the same again changes nothing; word of an
// order that is no longer the card's (it is being made again) is refused.
func (i *Issuer) ReportCard(ctx context.Context, id, order, state, reason string) (Delivery, error) {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Delivery{}, err
	}
	d := c.Delivery
	if d == nil || c.BureauDue || order != d.Order {
		return Delivery{}, fmt.Errorf("%w: not the card's order", ErrInvalid)
	}
	if state == d.State {
		return *d, nil
	}
	if !bureauStep[d.State][state] {
		return Delivery{}, fmt.Errorf("%w: a card that is %s can't become %q", ErrInvalid, d.State, state)
	}
	if len(reason) > 200 {
		return Delivery{}, fmt.Errorf("%w: reason: at most 200 characters", ErrInvalid)
	}
	if state != Returned && state != Rejected {
		reason = ""
	}
	c.Delivery = &Delivery{Order: order, State: state, Reason: reason, At: i.now()}
	if state == Posted {
		at := i.now()
		c.ActivationDue, c.ActivationAsked = &at, nil
		c.sayActivation(sayPosted, i.Notify != nil)
	}
	if err := i.store.PutCard(ctx, c); err != nil {
		return Delivery{}, err
	}
	i.Audit(ctx, "card_delivery", "card", id, "state", state)
	return *c.Delivery, nil
}

// UndeliveredCard is what operators see of a card its holder won't get unless somebody does something.
type UndeliveredCard struct {
	ID        string   `json:"id"`
	MaskedPAN string   `json:"maskedPan"`
	Holder    string   `json:"holder"`
	Delivery  Delivery `json:"delivery"`
}

// Undelivered lists the cards that came back or could not be made, and those made but not posted for a day, longest
// waiting first (at most 200). Replacing or closing a card takes it off.
func (i *Issuer) Undelivered(ctx context.Context) ([]UndeliveredCard, error) {
	ids, err := i.store.Undelivered(ctx, i.now().Add(-bureauSilence), 200)
	if err != nil {
		return nil, err
	}
	out := make([]UndeliveredCard, 0, len(ids))
	for _, id := range ids {
		c, err := i.store.Card(ctx, id)
		if err != nil {
			return nil, err
		}
		if c.Delivery != nil {
			out = append(out, UndeliveredCard{ID: id, MaskedPAN: c.MaskedPAN, Holder: c.Holder, Delivery: *c.Delivery})
		}
	}
	return out, nil
}

// silent: the bureau has said nothing about a card in this state since before t.
func (c Card) silent(state string, t time.Time) bool {
	return c.Delivery != nil && c.Delivery.State == state && c.Delivery.At.Before(t)
}

func (c Card) undelivered(t time.Time) bool {
	return c.Delivery != nil && (c.Delivery.State == Returned || c.Delivery.State == Rejected) || c.silent(Made, t)
}
