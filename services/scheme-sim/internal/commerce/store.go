package commerce

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/pglogin"
)

var schema = []string{
	`CREATE TABLE IF NOT EXISTS ace_seller (id text PRIMARY KEY, name text NOT NULL UNIQUE, merchant text NOT NULL UNIQUE,
		token_hash text NOT NULL UNIQUE, fee_bps bigint NOT NULL, feed_seq bigint NOT NULL DEFAULT 0)`,
	`CREATE TABLE IF NOT EXISTS ace_product (seller text NOT NULL, sku text NOT NULL, title text NOT NULL, description text NOT NULL,
		category text NOT NULL, price_minor bigint NOT NULL, currency text NOT NULL, stock bigint NOT NULL,
		reserved bigint NOT NULL DEFAULT 0 CHECK (reserved >= 0), active boolean NOT NULL, PRIMARY KEY (seller, sku))`,
	`CREATE TABLE IF NOT EXISTS ace_basket (id text PRIMARY KEY, agent text NOT NULL, state text NOT NULL, total_minor bigint NOT NULL,
		currency text NOT NULL, expires timestamptz NOT NULL, since timestamptz NOT NULL, method text NOT NULL DEFAULT '',
		reason text NOT NULL DEFAULT '', address text NOT NULL DEFAULT '', mandate text NOT NULL DEFAULT '', rail_ref text NOT NULL DEFAULT '')`,
	`CREATE INDEX IF NOT EXISTS ace_basket_state ON ace_basket (state, since)`,
	`CREATE INDEX IF NOT EXISTS ace_basket_agent ON ace_basket (agent, state)`,
	`CREATE TABLE IF NOT EXISTS ace_order (id text PRIMARY KEY, basket text NOT NULL, seller text NOT NULL, state text NOT NULL,
		amount_minor bigint NOT NULL, refunded_minor bigint NOT NULL DEFAULT 0, payment text NOT NULL,
		tracking text NOT NULL DEFAULT '', since timestamptz NOT NULL, CHECK (refunded_minor <= amount_minor))`,
	`CREATE INDEX IF NOT EXISTS ace_order_basket ON ace_order (basket)`,
	`CREATE INDEX IF NOT EXISTS ace_order_seller ON ace_order (seller, since)`,
	`CREATE TABLE IF NOT EXISTS ace_line (order_id text NOT NULL, sku text NOT NULL, title text NOT NULL, quantity bigint NOT NULL,
		price_minor bigint NOT NULL, PRIMARY KEY (order_id, sku))`,
	// a rail payment pays one basket
	`CREATE TABLE IF NOT EXISTS ace_rail_payment (id text PRIMARY KEY, basket text NOT NULL)`,
	`CREATE TABLE IF NOT EXISTS ace_refund (id text PRIMARY KEY, order_id text NOT NULL, amount_minor bigint NOT NULL, state text NOT NULL, since timestamptz NOT NULL)`,
	`CREATE INDEX IF NOT EXISTS ace_refund_state ON ace_refund (state)`,
	`ALTER TABLE ace_seller ADD COLUMN IF NOT EXISTS payout_ref text NOT NULL DEFAULT ''`,
	`ALTER TABLE ace_order ADD COLUMN IF NOT EXISTS reported text NOT NULL DEFAULT ''`,
	`ALTER TABLE ace_order ADD COLUMN IF NOT EXISTS resolved boolean NOT NULL DEFAULT false`,
	`ALTER TABLE ace_order ADD COLUMN IF NOT EXISTS decided_by text NOT NULL DEFAULT ''`,
	`ALTER TABLE ace_order ADD COLUMN IF NOT EXISTS decision text NOT NULL DEFAULT ''`,
	`CREATE INDEX IF NOT EXISTS ace_order_reported ON ace_order (since) WHERE reported <> '' AND NOT resolved`,
	// an assistant's basket whose payment was asked for and is not decided yet
	`ALTER TABLE ace_basket ADD COLUMN IF NOT EXISTS paying boolean NOT NULL DEFAULT false`,
	`CREATE INDEX IF NOT EXISTS ace_basket_paying ON ace_basket (since) WHERE paying`,
	`CREATE TABLE IF NOT EXISTS ace_payout (id text PRIMARY KEY, seller text NOT NULL, payee text NOT NULL, currency text NOT NULL,
		amount_minor bigint NOT NULL CHECK (amount_minor > 0), state text NOT NULL, since timestamptz NOT NULL)`,
	`CREATE INDEX IF NOT EXISTS ace_payout_seller ON ace_payout (seller, since)`,
	`CREATE INDEX IF NOT EXISTS ace_payout_state ON ace_payout (state)`,
	// one agent's view of one account's bill for one month; the account's number is not here
	`CREATE TABLE IF NOT EXISTS ace_bill (id text PRIMARY KEY, agent text NOT NULL, biller text NOT NULL, biller_name text NOT NULL, ref text NOT NULL,
		payee text NOT NULL, period text NOT NULL, amount_minor bigint NOT NULL CHECK (amount_minor > 0), currency text NOT NULL, due_on text NOT NULL,
		state text NOT NULL, payment text NOT NULL DEFAULT '', receipt text NOT NULL DEFAULT '', reason text NOT NULL DEFAULT '',
		settled boolean NOT NULL DEFAULT false, since timestamptz NOT NULL, UNIQUE (payee, period))`,
	// the payment asked for under an assistant's token: its payee on the rail, then the payment, until the customer answers
	`ALTER TABLE ace_bill ADD COLUMN IF NOT EXISTS asking text NOT NULL DEFAULT '', ADD COLUMN IF NOT EXISTS mandate text NOT NULL DEFAULT '', ADD COLUMN IF NOT EXISTS rail_ref text NOT NULL DEFAULT ''`,
	`CREATE INDEX IF NOT EXISTS ace_bill_asking ON ace_bill (since) WHERE asking <> '' AND state = 'DUE'`,
	`CREATE INDEX IF NOT EXISTS ace_bill_open ON ace_bill (since) WHERE state = 'PAYING' OR state = 'PAID' AND NOT settled`,
	// a rail payment pays one bill
	`CREATE TABLE IF NOT EXISTS ace_bill_payment (id text PRIMARY KEY, bill text NOT NULL, mandate text NOT NULL, rail_ref text NOT NULL,
		amount_minor bigint NOT NULL, state text NOT NULL, since timestamptz NOT NULL)`,
	`CREATE INDEX IF NOT EXISTS ace_bill_payment_bill ON ace_bill_payment (bill)`,
	// double entry: the entries of one event sum to zero
	`CREATE TABLE IF NOT EXISTS ace_entry (event text NOT NULL, account text NOT NULL, amount_minor bigint NOT NULL, currency text NOT NULL,
		at timestamptz NOT NULL, PRIMARY KEY (event, account))`,
	`CREATE INDEX IF NOT EXISTS ace_entry_account ON ace_entry (account)`,
}

type store struct{ db *pgxpool.Pool }

func openStore(ctx context.Context, url string) (*store, error) {
	db, err := pglogin.Open(ctx, url)
	if err != nil {
		return nil, err
	}
	for _, d := range schema {
		if _, err := db.Exec(ctx, d); err != nil {
			db.Close()
			return nil, err
		}
	}
	return &store{db}, nil
}

// tx runs f in one transaction, again when the database asks for it (40001, 40P01).
func (s *store) tx(ctx context.Context, f func(pgx.Tx) error) error {
	for try := 1; ; try++ {
		err := pgx.BeginFunc(ctx, s.db, f)
		var pg *pgconn.PgError
		if err == nil || try == 5 || !errors.As(err, &pg) || pg.Code != "40001" && pg.Code != "40P01" {
			return err
		}
		time.Sleep(time.Duration(try*20) * time.Millisecond)
	}
}

func hash(s string) string {
	h := sha256.Sum256([]byte(s))
	return hex.EncodeToString(h[:])
}

func (s *store) sellerBy(ctx context.Context, column, v string) (*Seller, error) { // column is a constant of ours
	var x Seller
	err := s.db.QueryRow(ctx, `SELECT id, name, merchant, fee_bps FROM ace_seller WHERE `+column+` = $1`, v).Scan(&x.ID, &x.Name, &x.Merchant, &x.FeeBps)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, errNotFound
	}
	return &x, err
}

func (s *store) feed(ctx context.Context, seller string, f Feed) (taken bool, err error) {
	err = s.tx(ctx, func(t pgx.Tx) error {
		var seq int64
		if err := t.QueryRow(ctx, `SELECT feed_seq FROM ace_seller WHERE id = $1 FOR UPDATE`, seller).Scan(&seq); err != nil {
			return err
		}
		taken = f.Seq > seq
		if f.Seq < seq {
			return problem(409, "stale_feed", "feed %d is older than %d", f.Seq, seq)
		}
		if !taken {
			return nil
		}
		if f.Full {
			if _, err := t.Exec(ctx, `UPDATE ace_product SET active = false WHERE seller = $1`, seller); err != nil {
				return err
			}
		}
		for _, p := range f.Products {
			if _, err := t.Exec(ctx, `INSERT INTO ace_product (seller, sku, title, description, category, price_minor, currency, stock, active)
				VALUES ($1,$2,$3,$4,$5,$6,$7,$8,true) ON CONFLICT (seller, sku) DO UPDATE SET title = excluded.title, description = excluded.description,
				category = excluded.category, price_minor = excluded.price_minor, currency = excluded.currency, stock = excluded.stock, active = true`,
				seller, p.SKU, p.Title, p.Description, p.Category, p.PriceMinor, p.Currency, p.Stock); err != nil {
				return err
			}
		}
		_, err := t.Exec(ctx, `UPDATE ace_seller SET feed_seq = $2 WHERE id = $1`, seller, f.Seq)
		return err
	})
	return
}

const productCols = `p.seller, s.name, p.sku, p.title, p.description, p.category, p.price_minor, p.currency, greatest(p.stock - p.reserved, 0)`

func (s *store) products(ctx context.Context, where string, args ...any) ([]Product, error) {
	rows, err := s.db.Query(ctx, `SELECT `+productCols+` FROM ace_product p JOIN ace_seller s ON s.id = p.seller WHERE p.active AND `+where, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(r pgx.CollectableRow) (p Product, err error) {
		err = r.Scan(&p.Seller, &p.SellerName, &p.SKU, &p.Title, &p.Description, &p.Category, &p.PriceMinor, &p.Currency, &p.Stock)
		return
	})
}

var likeEscape = strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`)

// search answers products holding every word of q, cheapest first.
func (s *store) search(ctx context.Context, q, seller, category string, maxPrice int64, limit int) ([]Product, error) {
	where, args := `p.stock > p.reserved AND ($1 = '' OR p.seller = $1) AND ($2 = '' OR p.category = $2) AND ($3 = 0 OR p.price_minor <= $3)`, []any{seller, category, maxPrice, limit}
	words := strings.Fields(strings.ToLower(q))
	pats := make([]string, 0, len(words))
	for _, w := range words {
		pats = append(pats, "%"+likeEscape.Replace(w)+"%")
	}
	args = append(args, pats)
	return s.products(ctx, where+` AND lower(p.title || ' ' || p.description || ' ' || p.category || ' ' || s.name) LIKE ALL ($5::text[])
		ORDER BY p.price_minor, p.seller, p.sku LIMIT $4`, args...)
}

// quote reserves the stock and writes the basket, or reserves nothing.
func (s *store) quote(ctx context.Context, agent string, items []Item, now time.Time) (string, error) {
	sort.Slice(items, func(a, b int) bool { // one lock order for all
		return items[a].Seller < items[b].Seller || items[a].Seller == items[b].Seller && items[a].SKU < items[b].SKU
	})
	id := letters("", 24)
	err := s.tx(ctx, func(t pgx.Tx) error {
		var total, sum, open int64
		if err := t.QueryRow(ctx, `SELECT count(*) FROM ace_basket WHERE agent = $1 AND state = $2 AND expires > $3`, agent, Quoted, now).Scan(&open); err != nil {
			return err
		}
		if open >= maxQuotes {
			return problem(429, "too_many_quotes", "%d quotes are open; place them or let them end", open)
		}
		currency, order, seller, sellers := "", "", "", 0
		flush := func() error {
			if order == "" {
				return nil
			}
			_, err := t.Exec(ctx, `INSERT INTO ace_order (id, basket, seller, state, amount_minor, payment, since) VALUES ($1,$2,$3,$4,$5,$6,$7)`,
				"ord_"+order, id, seller, Reserved, sum, "pay_"+order, now)
			total += sum
			return err
		}
		for _, i := range items {
			if i.Seller != seller {
				if err := flush(); err != nil {
					return err
				}
				if sellers++; sellers > maxSellers {
					return problem(422, "too_many_sellers", "at most %d sellers in a basket", maxSellers)
				}
				order, seller, sum = letters("", 26), i.Seller, 0 // pay_ + 26: Hyperswitch payment ids are 30 long
			}
			var l Line
			var cur string
			err := t.QueryRow(ctx, `UPDATE ace_product SET reserved = reserved + $3 WHERE seller = $1 AND sku = $2 AND active AND stock - reserved >= $3
				RETURNING title, price_minor, currency`, i.Seller, i.SKU, i.Quantity).Scan(&l.Title, &l.PriceMinor, &cur)
			if errors.Is(err, pgx.ErrNoRows) {
				return problem(409, "not_available", "%s of %s: not sold, or fewer than %d left", i.SKU, i.Seller, i.Quantity)
			}
			if err != nil {
				return err
			}
			if currency != "" && currency != cur {
				return problem(422, "mixed_currencies", "a basket has one currency")
			}
			currency = cur
			sum += l.PriceMinor * i.Quantity
			if _, err := t.Exec(ctx, `INSERT INTO ace_line (order_id, sku, title, quantity, price_minor) VALUES ($1,$2,$3,$4,$5)`, "ord_"+order, i.SKU, l.Title, i.Quantity, l.PriceMinor); err != nil {
				return err
			}
		}
		if err := flush(); err != nil {
			return err
		}
		_, err := t.Exec(ctx, `INSERT INTO ace_basket (id, agent, state, total_minor, currency, expires, since) VALUES ($1,$2,$3,$4,$5,$6,$7)`,
			id, agent, Quoted, total, currency, now.Add(quoteFor), now)
		return err
	})
	return id, err
}

type querier interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
	QueryRow(context.Context, string, ...any) pgx.Row
}

func (s *store) basket(ctx context.Context, q querier, id string, lock bool) (*Basket, error) {
	sql := `SELECT id, agent, state, total_minor, currency, expires, since, method, reason, mandate, rail_ref FROM ace_basket WHERE id = $1`
	if lock {
		sql += ` FOR UPDATE`
	}
	var b Basket
	err := q.QueryRow(ctx, sql, id).Scan(&b.ID, &b.agent, &b.State, &b.TotalMinor, &b.Currency, &b.ExpiresAt, &b.since, &b.Method, &b.Reason, &b.mandate, &b.railRef)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, errNotFound
	}
	if err != nil {
		return nil, err
	}
	b.Orders, err = s.orders(ctx, q, `o.basket = $1 ORDER BY o.seller`, id)
	return &b, err
}

func (s *store) orders(ctx context.Context, q querier, where string, args ...any) ([]Order, error) {
	rows, err := q.Query(ctx, `SELECT o.id, o.basket, o.seller, s.name, o.state, o.amount_minor, o.refunded_minor, o.tracking, o.reported, o.resolved, o.payment, s.merchant, s.fee_bps
		FROM ace_order o JOIN ace_seller s ON s.id = o.seller WHERE `+where, args...)
	if err != nil {
		return nil, err
	}
	out, err := pgx.CollectRows(rows, func(r pgx.CollectableRow) (o Order, err error) {
		err = r.Scan(&o.ID, &o.Basket, &o.Seller, &o.SellerName, &o.State, &o.AmountMinor, &o.RefundedMinor, &o.Tracking, &o.Reported, &o.Resolved, &o.payment, &o.merchant, &o.feeBps)
		return
	})
	if err != nil {
		return nil, err
	}
	for i := range out {
		rows, err := q.Query(ctx, `SELECT sku, title, quantity, price_minor FROM ace_line WHERE order_id = $1 ORDER BY sku`, out[i].ID)
		if err != nil {
			return nil, err
		}
		if out[i].Lines, err = pgx.CollectRows(rows, pgx.RowToStructByPos[Line]); err != nil {
			return nil, err
		}
	}
	return out, nil
}

// move takes a basket from one state to another; false when it was no longer there. That is the only way states change.
func move(ctx context.Context, t pgx.Tx, id, from, to, reason string, now time.Time) (bool, error) {
	c, err := t.Exec(ctx, `UPDATE ace_basket SET state = $3, since = $4, reason = CASE WHEN $5 = '' THEN reason ELSE $5 END WHERE id = $1 AND state = $2`, id, from, to, now, reason)
	return c.RowsAffected() == 1, err
}

// release gives an order's reserved stock back (sold: it left the shelf instead).
func release(ctx context.Context, t pgx.Tx, order Order, sold bool) error {
	for _, l := range order.Lines {
		out := int64(0)
		if sold {
			out = l.Quantity
		}
		if _, err := t.Exec(ctx, `UPDATE ace_product SET reserved = reserved - $3, stock = greatest(stock - $4, 0) WHERE seller = $1 AND sku = $2`, order.Seller, l.SKU, l.Quantity, out); err != nil {
			return err
		}
	}
	return nil
}

func setOrder(ctx context.Context, t pgx.Tx, id, state string, now time.Time) error {
	_, err := t.Exec(ctx, `UPDATE ace_order SET state = $2, since = $3 WHERE id = $1`, id, state, now)
	return err
}

// post writes one event's entries once. They must sum to zero.
func post(ctx context.Context, t pgx.Tx, event, currency string, now time.Time, entries map[string]int64) error {
	var sum int64
	for _, a := range entries {
		sum += a
	}
	if sum != 0 {
		return errors.New("commerce: ledger entries do not balance")
	}
	for account, a := range entries {
		if _, err := t.Exec(ctx, `INSERT INTO ace_entry (event, account, amount_minor, currency, at) VALUES ($1,$2,$3,$4,$5)`, event, account, a, currency, now); err != nil {
			return err
		}
	}
	return nil
}

func unique(err error) bool {
	var pg *pgconn.PgError
	return errors.As(err, &pg) && pg.Code == "23505"
}
