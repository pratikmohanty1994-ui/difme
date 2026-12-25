package commerce

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"regexp"
	"strings"
	"sync"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
)

type Config struct {
	DatabaseURL string
	PSP         PSP
	Rail        Rail        // nil: no account-to-account payments
	Bills       BillNetwork // nil: no bills; needs Rail
	Assistants  Assistants  // nil: every agent signs its requests
	Sealer      Sealer
	Now         func() time.Time
}

type Engine struct {
	st  *store
	psp PSP
	rl  Rail
	bl  BillNetwork
	as  Assistants
	sl  Sealer
	now func() time.Time
}

func New(ctx context.Context, c Config) (*Engine, error) {
	if c.PSP == nil || c.Sealer == nil {
		return nil, errors.New("commerce: a PSP and a sealer are required")
	}
	if c.Bills != nil && c.Rail == nil {
		return nil, errors.New("commerce: bills are paid over the account-to-account rail")
	}
	st, err := openStore(ctx, c.DatabaseURL)
	if err != nil {
		return nil, err
	}
	if c.Now == nil {
		c.Now = time.Now
	}
	return &Engine{st: st, psp: c.PSP, rl: c.Rail, bl: c.Bills, as: c.Assistants, sl: c.Sealer, now: c.Now}, nil
}

func (e *Engine) Close() { e.st.db.Close() }

var (
	sellerRe = regexp.MustCompile(`^[a-z][a-z0-9-]{2,39}$`)
	nameRe   = regexp.MustCompile(`^[A-Za-z0-9](?:[A-Za-z0-9 .&'-]{0,38}[A-Za-z0-9.])?$`) // fits ISO 8583 field 43
	skuRe    = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
	payeeRe  = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9:._@-]{2,63}$`)
	// eight digits in a row could be a bank account number
	manyDigits = regexp.MustCompile(`[0-9]{8}`)
	catRe      = regexp.MustCompile(`^[a-z0-9_]{1,40}$`)
	ccyRe      = regexp.MustCompile(`^[A-Z]{3}$`)
	refRe      = regexp.MustCompile(`^[A-Za-z0-9_-]{8,64}$`)
)

const maxPrice = 1_000_000_000 // minor units; keeps every sum of a basket far from overflow

// text is a seller's text made safe to show: bounded, without control or invisible formatting characters.
func text(s string, max int) string {
	s = strings.Join(strings.FieldsFunc(s, func(r rune) bool { return unicode.IsSpace(r) || unicode.IsControl(r) || unicode.Is(unicode.Cf, r) }), " ")
	if r := []rune(s); len(r) > max {
		s = string(r[:max])
	}
	return s
}

// ---------------------------------------------------------------------------------------------------- sellers

// Onboard registers a seller, makes its Hyperswitch merchant account, and answers its API token (shown once). Asking
// again for the same id and name gives a new token in place of the old one.
func (e *Engine) Onboard(ctx context.Context, s Seller) (token string, err error) {
	if !sellerRe.MatchString(s.ID) || !nameRe.MatchString(s.Name) || s.FeeBps < 0 || s.FeeBps > 3000 {
		return "", problem(400, "invalid_seller", "id: 3 to 40 of a-z 0-9 -; name: up to 40 letters, digits, spaces and . & ' -; fee_bps: 0 to 3000")
	}
	if s.PayoutRef != "" && (!payeeRe.MatchString(s.PayoutRef) || manyDigits.MatchString(s.PayoutRef)) {
		return "", problem(400, "invalid_seller", "payout_ref: the payment aggregator's reference for the seller's account, 3 to 64 of A-Z a-z 0-9 : . _ @ -; never an account number")
	}
	taken := problem(409, "seller_exists", "the id or the name belongs to another seller")
	var other bool // asked first: no merchant account is made in a name that is another seller's
	if err := e.st.db.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM ace_seller WHERE (id = $1) <> (lower(name) = lower($2)))`, s.ID, s.Name).Scan(&other); err != nil {
		return "", err
	} else if other {
		return "", taken
	}
	s.Merchant = "ace_" + strings.ReplaceAll(s.ID, "-", "_")
	if err := e.psp.Onboard(ctx, s.Merchant, s.Name); err != nil {
		return "", fmt.Errorf("onboarding at the PSP: %w", err)
	}
	token = letters("acs_", 40)
	c, err := e.st.db.Exec(ctx, `INSERT INTO ace_seller (id, name, merchant, token_hash, fee_bps, payout_ref) VALUES ($1,$2,$3,$4,$5,$6)
		ON CONFLICT (id) DO UPDATE SET token_hash = excluded.token_hash, fee_bps = excluded.fee_bps, payout_ref = excluded.payout_ref WHERE ace_seller.name = excluded.name`,
		s.ID, s.Name, s.Merchant, hash(token), s.FeeBps, s.PayoutRef)
	if unique(err) || err == nil && c.RowsAffected() == 0 {
		return "", taken
	}
	return token, err
}

func (e *Engine) SellerFor(ctx context.Context, token string) (*Seller, error) {
	return e.st.sellerBy(ctx, "token_hash", hash(token))
}

func (e *Engine) TakeFeed(ctx context.Context, seller string, f Feed) (taken bool, err error) {
	if f.Seq < 1 || len(f.Products) > 1000 || len(f.Products) == 0 && !f.Full {
		return false, problem(400, "invalid_feed", "seq from 1; 1 to 1000 products")
	}
	seen := map[string]bool{}
	for i := range f.Products {
		p := &f.Products[i]
		p.Title, p.Description = text(p.Title, 150), text(p.Description, 1000)
		if !skuRe.MatchString(p.SKU) || seen[p.SKU] || p.Title == "" || !catRe.MatchString(p.Category) || !ccyRe.MatchString(p.Currency) ||
			p.PriceMinor < 1 || p.PriceMinor > maxPrice || p.Stock < 0 || p.Stock > maxPrice {
			return false, problem(422, "invalid_product", "product %d: sku (once), title, category (a-z 0-9 _), currency, price_minor from 1 and stock from 0", i+1)
		}
		seen[p.SKU] = true
	}
	return e.st.feed(ctx, seller, f)
}

// ----------------------------------------------------------------------------------------------------- agents

func (e *Engine) Search(ctx context.Context, q, seller, category string, maxPrice int64, limit int) ([]Product, error) {
	if len(q) > 200 || len(strings.Fields(q)) > 10 {
		return nil, problem(400, "invalid_query", "query: up to 10 words")
	}
	if limit <= 0 || limit > 50 {
		limit = 10
	}
	return e.st.search(ctx, q, seller, category, max(maxPrice, 0), limit)
}

func (e *Engine) Product(ctx context.Context, seller, sku string) (*Product, error) {
	l, err := e.st.products(ctx, `p.seller = $1 AND p.sku = $2`, seller, sku)
	if err != nil {
		return nil, err
	}
	if len(l) == 0 {
		return nil, errNotFound
	}
	return &l[0], nil
}

func (e *Engine) Quote(ctx context.Context, agent string, items []Item) (*Basket, error) {
	if len(items) == 0 || len(items) > maxLines {
		return nil, problem(400, "invalid_basket", "1 to %d lines", maxLines)
	}
	seen := map[[2]string]bool{}
	for _, i := range items {
		k := [2]string{i.Seller, i.SKU}
		if i.Quantity < 1 || i.Quantity > maxQuantity || seen[k] {
			return nil, problem(400, "invalid_basket", "each product once, quantity 1 to %d", maxQuantity)
		}
		seen[k] = true
	}
	id, err := e.st.quote(ctx, agent, append([]Item(nil), items...), e.now())
	if err != nil {
		return nil, err
	}
	return e.st.basket(ctx, e.st.db, id, false)
}

// Basket answers an agent's own basket.
func (e *Engine) Basket(ctx context.Context, agent, id string) (*Basket, error) {
	b, err := e.st.basket(ctx, e.st.db, id, false)
	if err != nil {
		return nil, err
	}
	if b.agent != agent {
		return nil, errNotFound
	}
	if b.State == Quoted && !e.now().Before(b.ExpiresAt) {
		b.State = Expired
	}
	return b, nil
}

// Place pays for a quoted basket. Repeating it answers what became of it: a basket is paid once.
func (e *Engine) Place(ctx context.Context, agent, id string, p Payment, ship *Address) (*Basket, error) {
	b, err := e.Basket(ctx, agent, id)
	if err != nil {
		return nil, err
	}
	token, _ := ctx.Value(bearerKey{}).(string)
	assistant := token != "" && p.Method == "account" && p.MandateID == "" && p.PaymentID == ""
	if assistant && b.State != Quoted && b.State != Expired {
		return b, nil
	}
	if b.State != Quoted && (p.Method != "account" || b.railRef != "" && b.mandate == p.MandateID && b.railRef == p.PaymentID) {
		return b, nil
	}
	if !ship.valid() {
		return nil, problem(400, "invalid_address", "ship_to: recipient, address_line, city, postal_code and a two-letter country")
	}
	plain, _ := json.Marshal(ship)
	sealed, err := e.sl.Seal(ctx, id, plain)
	if err != nil {
		return nil, fmt.Errorf("sealing the address: %w", err)
	}
	if assistant {
		return e.placeAssistant(ctx, token, b, ship, sealed)
	}
	switch p.Method {
	case "card":
		return e.placeCard(ctx, b, p.Credentials, sealed)
	case "account":
		return e.placeAccount(ctx, b, p, ship, sealed)
	}
	return nil, problem(400, "invalid_payment", "method: card or account")
}

func (e *Engine) placeCard(ctx context.Context, b *Basket, creds []Credential, sealed string) (*Basket, error) {
	by, tokens := map[string]Credential{}, map[string]bool{}
	for _, c := range creds {
		if c.Token == "" || c.Cryptogram == "" || c.ExpMonth == "" || c.ExpYear == "" || tokens[c.Cryptogram] {
			return nil, problem(400, "invalid_payment", "each credential: token, exp_month, exp_year and its own cryptogram")
		}
		tokens[c.Cryptogram], by[c.Seller] = true, c
	}
	if len(by) != len(b.Orders) || len(creds) != len(b.Orders) {
		return nil, problem(400, "invalid_payment", "one credential for each seller of the basket")
	}
	for _, o := range b.Orders {
		if _, ok := by[o.Seller]; !ok {
			return nil, problem(400, "invalid_payment", "no credential for %s", o.Seller)
		}
	}
	mine := false
	err := e.st.tx(ctx, func(t pgx.Tx) (err error) {
		if mine, err = move(ctx, t, b.ID, Quoted, Placing, "", e.now()); err != nil || !mine {
			return err
		}
		_, err = t.Exec(ctx, `UPDATE ace_basket SET method = 'card', address = $2 WHERE id = $1`, b.ID, sealed)
		return err
	})
	if err != nil {
		return nil, err
	}
	if !mine { // another request got there first
		return e.st.basket(ctx, e.st.db, b.ID, false)
	}
	// From here the outcome no longer depends on the caller waiting for it.
	ctx = context.WithoutCancel(ctx)
	why := make([]string, len(b.Orders))
	var wg sync.WaitGroup
	for i, o := range b.Orders {
		wg.Go(func() {
			st, reason, err := e.psp.Authorise(ctx, o.merchant, o.payment, o.AmountMinor, b.Currency, by[o.Seller])
			switch {
			case err != nil:
				slog.Warn("commerce: authorisation without an answer", "order", o.ID, "err", err)
				why[i] = o.SellerName + ": the payment got no answer"
			case st != StatusAuthorised:
				why[i] = o.SellerName + ": the payment was refused" + map[bool]string{true: " (" + text(reason, 120) + ")"}[reason != ""]
			}
		})
	}
	wg.Wait()
	next, reason := Capturing, ""
	for _, w := range why {
		if w != "" {
			next, reason = Voiding, w
		}
	}
	if err := e.st.tx(ctx, func(t pgx.Tx) error { _, err := move(ctx, t, b.ID, Placing, next, reason, e.now()); return err }); err != nil {
		return nil, err // the sweep decides
	}
	if err := e.finish(ctx, b.ID); err != nil {
		slog.Warn("commerce: basket not finished yet", "basket", b.ID, "err", err)
	}
	return e.st.basket(ctx, e.st.db, b.ID, false)
}

// finish takes a basket past its commit point to its end. Every step can be repeated.
func (e *Engine) finish(ctx context.Context, id string) error {
	b, err := e.st.basket(ctx, e.st.db, id, false)
	if err != nil {
		return err
	}
	switch b.State {
	case Capturing:
		return e.capture(ctx, b)
	case Voiding:
		return e.void(ctx, b)
	}
	return nil
}

func (e *Engine) capture(ctx context.Context, b *Basket) error {
	for _, o := range b.Orders {
		if o.State != Reserved {
			continue
		}
		st, err := e.psp.Capture(ctx, o.merchant, o.payment)
		if err != nil {
			return err
		}
		state := Paid
		switch st {
		case StatusCaptured:
		case StatusEnded, StatusNone: // the authorisation lapsed: nothing was taken, so nothing is sent
			state = Cancelled
		default:
			return fmt.Errorf("capture of %s: %s", o.ID, st)
		}
		if err := e.st.tx(ctx, func(t pgx.Tx) error {
			c, err := t.Exec(ctx, `UPDATE ace_order SET state = $2, since = $3 WHERE id = $1 AND state = $4`, o.ID, state, e.now(), Reserved)
			if err != nil || c.RowsAffected() == 0 {
				return err
			}
			return release(ctx, t, o, state == Paid)
		}); err != nil {
			return err
		}
	}
	return e.st.tx(ctx, func(t pgx.Tx) error { _, err := move(ctx, t, b.ID, Capturing, Placed, "", e.now()); return err })
}

func (e *Engine) void(ctx context.Context, b *Basket) error {
	for _, o := range b.Orders {
		st, err := e.psp.Lookup(ctx, o.merchant, o.payment)
		if err != nil {
			return err
		}
		if st == StatusAuthorised {
			if st, err = e.psp.Void(ctx, o.merchant, o.payment); err != nil {
				return err
			}
		}
		if st == StatusNone && e.now().Sub(b.since) < settleAfter {
			return fmt.Errorf("%s: the PSP may still take it", o.ID)
		}
		if st != StatusEnded && st != StatusNone {
			return fmt.Errorf("void of %s: %s", o.ID, st)
		}
	}
	return e.drop(ctx, b, Voiding, Failed)
}

// drop ends a basket that was not paid and gives its stock back.
func (e *Engine) drop(ctx context.Context, b *Basket, from, to string) error {
	return e.st.tx(ctx, func(t pgx.Tx) error {
		ok, err := move(ctx, t, b.ID, from, to, "", e.now())
		if err != nil || !ok {
			return err
		}
		for _, o := range b.Orders {
			if err := release(ctx, t, o, false); err != nil {
				return err
			}
			if err := setOrder(ctx, t, o.ID, Cancelled, e.now()); err != nil {
				return err
			}
		}
		_, err = t.Exec(ctx, `UPDATE ace_basket SET address = '' WHERE id = $1`, b.ID)
		return err
	})
}

// placeAccount takes a payment the customer already made on the rail to this basket's own payee, and divides it.
func (e *Engine) placeAccount(ctx context.Context, b *Basket, p Payment, ship *Address, sealed string) (*Basket, error) {
	if e.rl == nil {
		return nil, problem(422, "invalid_payment", "account payments are not offered here")
	}
	if !refRe.MatchString(p.MandateID) || !refRe.MatchString(p.PaymentID) {
		return nil, problem(400, "invalid_payment", "mandate_id and payment_id of the account payment")
	}
	x, err := e.rl.Payment(ctx, p.MandateID, p.PaymentID)
	if err != nil {
		return nil, err
	}
	switch {
	case x == nil || x.Payee != b.Payee():
		return nil, problem(422, "payment_not_for_basket", "no such payment to %s", b.Payee())
	case x.State == "HELD":
		return nil, problem(409, "payment_waiting", "the customer has not confirmed the payment yet")
	case x.State != "SETTLED":
		return nil, problem(422, "payment_refused", "the payment did not settle")
	case x.AmountMinor != b.TotalMinor || x.Currency != b.Currency || b.State != Quoted && b.State != Expired:
		// money that came to this basket and cannot pay for it: it goes back
		if err := e.rl.Refund(ctx, p.MandateID, p.PaymentID, "unfit_"+b.ID, x.AmountMinor); err != nil {
			return nil, err
		}
		return nil, problem(422, "payment_returned", "the payment is not the basket's total, or the basket is %s; it was given back", b.State)
	}
	late, meanwhile := false, false
	err = e.st.tx(ctx, func(t pgx.Tx) error {
		now := e.now()
		b, err := e.st.basket(ctx, t, b.ID, true)
		if err != nil {
			return err
		}
		if b.State != Quoted && b.State != Expired {
			meanwhile = true
			return nil
		}
		if _, err := t.Exec(ctx, `INSERT INTO ace_rail_payment (id, basket) VALUES ($1,$2)`, p.MandateID+"/"+p.PaymentID, b.ID); err != nil {
			return err
		}
		if _, err := t.Exec(ctx, `UPDATE ace_basket SET method = 'account', mandate = $2, rail_ref = $3, address = $4 WHERE id = $1`, b.ID, p.MandateID, p.PaymentID, sealed); err != nil {
			return err
		}
		if late = b.State == Expired || !now.Before(b.ExpiresAt); late {
			if b.State == Quoted {
				for _, o := range b.Orders {
					if err := release(ctx, t, o, false); err != nil {
						return err
					}
					if err := setOrder(ctx, t, o.ID, Cancelled, now); err != nil {
						return err
					}
				}
			}
			_, err := move(ctx, t, b.ID, b.State, Returned, "paid after the quote ended; the payment goes back", now)
			if err != nil {
				return err
			}
			_, err = t.Exec(ctx, `INSERT INTO ace_refund (id, order_id, amount_minor, state, since) VALUES ($1,$2,$3,'PENDING',$4)`, "late_"+b.ID, "", b.TotalMinor, now)
			return err
		}
		entries := map[string]int64{"customer": -b.TotalMinor}
		for _, o := range b.Orders {
			fee := o.AmountMinor * o.feeBps / 10000
			entries["seller:"+o.Seller] += o.AmountMinor - fee
			entries["fee"] += fee
			if err := release(ctx, t, o, true); err != nil {
				return err
			}
			if err := setOrder(ctx, t, o.ID, Paid, now); err != nil {
				return err
			}
		}
		if _, err := move(ctx, t, b.ID, Quoted, Placed, "", now); err != nil {
			return err
		}
		return post(ctx, t, "sale:"+b.ID, b.Currency, now, entries)
	})
	if unique(err) {
		return nil, problem(409, "payment_used", "this payment already paid for a basket")
	}
	if err != nil {
		return nil, err
	}
	if meanwhile {
		return e.Place(ctx, b.agent, b.ID, p, ship)
	}
	if late {
		e.refunds(context.WithoutCancel(ctx))
	}
	return e.st.basket(ctx, e.st.db, b.ID, false)
}

// Cancel ends an order that has not left the seller, with all its money back.
func (e *Engine) Cancel(ctx context.Context, order string, mine func(Order, string) bool) (*Order, error) {
	return e.change(ctx, order, mine, func(t pgx.Tx, o *Order) error {
		switch o.State {
		case Cancelled:
			return nil
		case Paid:
		default:
			return problem(409, "wrong_state", "the order is %s: it can no longer be cancelled", o.State)
		}
		if left := o.AmountMinor - o.RefundedMinor; left > 0 {
			if err := e.refund(ctx, t, o, "rfc_"+strings.TrimPrefix(o.ID, "ord_"), left); err != nil {
				return err
			}
		}
		for _, l := range o.Lines { // it never left the shelf
			if _, err := t.Exec(ctx, `UPDATE ace_product SET stock = stock + $3 WHERE seller = $1 AND sku = $2`, o.Seller, l.SKU, l.Quantity); err != nil {
				return err
			}
		}
		return setOrder(ctx, t, o.ID, Cancelled, e.now())
	})
}

// Advance is the seller's word on delivery: PAID to DISPATCHED to DELIVERED.
func (e *Engine) Advance(ctx context.Context, order, to, tracking string, mine func(Order, string) bool) (*Order, error) {
	from := map[string]string{Dispatched: Paid, Delivered: Dispatched}[to]
	return e.change(ctx, order, mine, func(t pgx.Tx, o *Order) error {
		if o.State == to {
			return nil
		}
		if o.State != from {
			return problem(409, "wrong_state", "the order is %s", o.State)
		}
		if to == Dispatched {
			if _, err := t.Exec(ctx, `UPDATE ace_order SET tracking = $2 WHERE id = $1`, o.ID, text(tracking, 100)); err != nil {
				return err
			}
		}
		return setOrder(ctx, t, o.ID, to, e.now())
	})
}

// Refund is the seller's: part or all of a paid order, once per refund id.
func (e *Engine) Refund(ctx context.Context, order, ref string, amount int64, mine func(Order, string) bool) (*Order, error) {
	if !refRe.MatchString(ref) || amount < 1 {
		return nil, problem(400, "invalid_refund", "refund_id: 8 to 64 of A-Z a-z 0-9 _ -; amount_minor from 1")
	}
	return e.change(ctx, order, mine, func(t pgx.Tx, o *Order) error {
		id := "rfs_" + hash(o.ID + "/" + ref)[:26]
		var had int64
		err := t.QueryRow(ctx, `SELECT amount_minor FROM ace_refund WHERE id = $1`, id).Scan(&had)
		if err == nil {
			if had != amount {
				return problem(409, "refund_exists", "this refund_id was used for another amount")
			}
			return nil
		}
		if !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		if o.State != Paid && o.State != Dispatched && o.State != Delivered {
			return problem(409, "wrong_state", "the order is %s", o.State)
		}
		if amount > o.AmountMinor-o.RefundedMinor {
			return problem(422, "refund_too_large", "%d is left of the order", o.AmountMinor-o.RefundedMinor)
		}
		return e.refund(ctx, t, o, id, amount)
	})
}

// change runs f on a locked order the caller may touch, sends what refunds it made, and answers the order.
func (e *Engine) change(ctx context.Context, id string, mine func(o Order, agent string) bool, f func(pgx.Tx, *Order) error) (*Order, error) {
	err := e.st.tx(ctx, func(t pgx.Tx) error {
		var agent string
		err := t.QueryRow(ctx, `SELECT b.agent FROM ace_order o JOIN ace_basket b ON b.id = o.basket WHERE o.id = $1 FOR UPDATE OF o`, id).Scan(&agent)
		if errors.Is(err, pgx.ErrNoRows) {
			return errNotFound
		}
		if err != nil {
			return err
		}
		l, err := e.st.orders(ctx, t, `o.id = $1`, id)
		if err != nil {
			return err
		}
		if !mine(l[0], agent) {
			return errNotFound
		}
		return f(t, &l[0])
	})
	if err != nil {
		return nil, err
	}
	e.refunds(context.WithoutCancel(ctx))
	l, err := e.st.orders(ctx, e.st.db, `o.id = $1`, id)
	if err != nil {
		return nil, err
	}
	return &l[0], nil
}

// refund records a refund to be sent, and takes it back from the seller and the fee in the proportion they got it. The
// fee's part follows the total refunded so far, so refunds that add up to the order give back exactly the whole fee.
func (e *Engine) refund(ctx context.Context, t pgx.Tx, o *Order, id string, amount int64) error {
	now := e.now()
	if _, err := t.Exec(ctx, `INSERT INTO ace_refund (id, order_id, amount_minor, state, since) VALUES ($1,$2,$3,'PENDING',$4)`, id, o.ID, amount, now); err != nil {
		return err
	}
	if _, err := t.Exec(ctx, `UPDATE ace_order SET refunded_minor = refunded_minor + $2 WHERE id = $1`, o.ID, amount); err != nil {
		return err
	}
	b, err := e.st.basket(ctx, t, o.Basket, false)
	if err != nil || b.Method != "account" {
		return err
	}
	var fee int64 // what the sale's fee was, whatever the seller's rate is today
	if fee, err = saleFee(ctx, t, o, b.ID); err != nil {
		return err
	}
	back := fee*(o.RefundedMinor+amount)/o.AmountMinor - fee*o.RefundedMinor/o.AmountMinor
	return post(ctx, t, "refund:"+id, b.Currency, now, map[string]int64{"customer": amount, "seller:" + o.Seller: -(amount - back), "fee": -back})
}

func saleFee(ctx context.Context, t pgx.Tx, o *Order, basket string) (int64, error) {
	var got int64
	err := t.QueryRow(ctx, `SELECT amount_minor FROM ace_entry WHERE event = $1 AND account = $2`, "sale:"+basket, "seller:"+o.Seller).Scan(&got)
	return o.AmountMinor - got, err
}

// refunds sends the refunds that wait. Their ids make sending one twice harmless.
func (e *Engine) refunds(ctx context.Context) {
	rows, err := e.st.db.Query(ctx, `SELECT f.id, f.amount_minor, coalesce(o.payment, ''), coalesce(s.merchant, ''), b.method, b.mandate, b.rail_ref
		FROM ace_refund f LEFT JOIN ace_order o ON o.id = f.order_id LEFT JOIN ace_seller s ON s.id = o.seller
		JOIN ace_basket b ON b.id = coalesce(o.basket, substr(f.id, 6)) WHERE f.state = 'PENDING' ORDER BY f.since LIMIT 100`)
	if err != nil {
		slog.Warn("commerce: refunds", "err", err)
		return
	}
	type due struct {
		ID                                          string
		Amount                                      int64
		Payment, Merchant, Method, Mandate, RailRef string
	}
	l, err := pgx.CollectRows(rows, pgx.RowToStructByPos[due])
	if err != nil {
		slog.Warn("commerce: refunds", "err", err)
		return
	}
	for _, d := range l {
		if d.Method == "account" {
			if e.rl == nil {
				continue
			}
			err = e.rl.Refund(ctx, d.Mandate, d.RailRef, d.ID, d.Amount)
		} else {
			err = e.psp.Refund(ctx, d.Merchant, d.ID, d.Payment, d.Amount)
		}
		state := "DONE"
		if errors.Is(err, ErrRefused) {
			state = "REFUSED" // needs a person: the money is owed and the processor will not send it
			slog.Error("commerce: refund refused", "refund", d.ID, "err", err)
		} else if err != nil {
			slog.Warn("commerce: refund not sent yet", "refund", d.ID, "err", err)
			continue
		}
		if _, err := e.st.db.Exec(ctx, `UPDATE ace_refund SET state = $2 WHERE id = $1 AND state = 'PENDING'`, d.ID, state); err != nil {
			slog.Warn("commerce: refunds", "err", err)
		}
	}
}

// Sweep ends quotes nobody paid, and finishes what an error or a restart left half done.
func (e *Engine) Sweep(ctx context.Context) {
	now := e.now()
	each := func(state string, before time.Time, column string, f func(*Basket) error) {
		rows, err := e.st.db.Query(ctx, `SELECT id FROM ace_basket WHERE state = $1 AND `+column+` <= $2 ORDER BY since LIMIT 200`, state, before)
		if err == nil {
			var ids []string
			if ids, err = pgx.CollectRows(rows, pgx.RowTo[string]); err == nil {
				for _, id := range ids {
					b, err := e.st.basket(ctx, e.st.db, id, false)
					if err == nil {
						err = f(b)
					}
					if err != nil {
						slog.Warn("commerce: sweep", "basket", id, "state", state, "err", err)
					}
				}
			}
		}
		if err != nil {
			slog.Warn("commerce: sweep", "state", state, "err", err)
		}
	}
	e.confirmed(ctx)
	each(Quoted, now, "expires", func(b *Basket) error { return e.drop(ctx, b, Quoted, Expired) })
	each(Placing, now.Add(-placeWithin), "since", func(b *Basket) error {
		return e.st.tx(ctx, func(t pgx.Tx) error {
			_, err := move(ctx, t, b.ID, Placing, Voiding, "interrupted", now)
			return err
		})
	})
	if _, err := e.st.db.Exec(ctx, `UPDATE ace_basket b SET address = '' WHERE address <> '' AND NOT EXISTS
		(SELECT 1 FROM ace_order o WHERE o.basket = b.id AND (o.state IN ('RESERVED','PAID','DISPATCHED') OR o.since > $1))`, now.Add(-keepAddress)); err != nil {
		slog.Warn("commerce: sweep addresses", "err", err)
	}
	again := func(b *Basket) error { return e.finish(ctx, b.ID) }
	each(Capturing, now, "since", again)
	each(Voiding, now, "since", again)
	e.refunds(ctx)
	e.payouts(ctx)
	e.bills(ctx)
}

// ---------------------------------------------------------------------------------------------- the seller's view

// SellerOrder carries the delivery address, which only a paid order's seller gets.
type SellerOrder struct {
	Order
	ShipTo *Address `json:"ship_to,omitempty"`
}

func (e *Engine) SellerOrders(ctx context.Context, seller, state string) ([]SellerOrder, error) {
	l, err := e.st.orders(ctx, e.st.db, `o.seller = $1 AND o.state = $2 ORDER BY o.since LIMIT 100`, seller, state)
	if err != nil {
		return nil, err
	}
	out := []SellerOrder{}
	for _, o := range l {
		x := SellerOrder{Order: o}
		if o.State == Paid || o.State == Dispatched {
			var sealed string
			if err := e.st.db.QueryRow(ctx, `SELECT address FROM ace_basket WHERE id = $1`, o.Basket).Scan(&sealed); err != nil {
				return nil, err
			}
			plain, err := e.sl.Open(ctx, o.Basket, sealed)
			if err != nil {
				return nil, fmt.Errorf("opening the address: %w", err)
			}
			if err := json.Unmarshal(plain, &x.ShipTo); err != nil {
				return nil, err
			}
		}
		out = append(out, x)
	}
	return out, nil
}
