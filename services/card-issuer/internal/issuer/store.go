package issuer

import (
	"cmp"
	"context"
	"slices"
	"sync"
	"time"
)

// Store keeps cards and authorisations. MemStore is used in tests and single-replica dev; PGStore (pgstore.go) on the
// shared Postgres in the cluster.
type Store interface {
	PutCard(ctx context.Context, c Card) error
	Card(ctx context.Context, id string) (Card, error)
	CardByPAN(ctx context.Context, pan string) (Card, error)
	PutAuth(ctx context.Context, a Auth) error
	Auth(ctx context.Context, id string) (Auth, error)
	HeldTotal(ctx context.Context, cardID string) (int64, error)
	PutStatement(ctx context.Context, s Statement) error
	LastStatement(ctx context.Context, cardID string) (Statement, error)
	CreditCards(ctx context.Context) ([]string, error)
	// ExpiringCards: active cards, not replaced, with an expiry (YYMM) in [from, to].
	ExpiringCards(ctx context.Context, from, to string) ([]string, error)
	// BureauDue: active cards the bureau has yet to make, or has been silent about since it got them before t, oldest first.
	BureauDue(ctx context.Context, t time.Time, limit int) ([]string, error)
	// Undelivered: active cards that came back, could not be made, or were made before t and not posted, longest first.
	Undelivered(ctx context.Context, t time.Time, limit int) ([]string, error)
	// TokensDue: cards, replaced again or not, whose predecessor's tokens have yet to be moved, oldest first.
	TokensDue(ctx context.Context) ([]string, error)
	// NoticesDue: cards whose cardholder has yet to be told about them, oldest first.
	NoticesDue(ctx context.Context) ([]string, error)
	// ActivationsDue: active cards in the post since before t, oldest first.
	ActivationsDue(ctx context.Context, t time.Time) ([]string, error)
	// ActivationsToSay: cards whose holder has yet to be told about their activation, oldest first.
	ActivationsToSay(ctx context.Context) ([]string, error)
	// CardsOn: the cards of a product on an account, oldest first. Deposit accounts (debit) and loans (credit) are numbered
	// apart, so a number alone does not say whose card it is.
	CardsOn(ctx context.Context, product string, account int64) ([]string, error)
	// LapsedPreAuths: held pre-authorisations whose validity ended before t.
	LapsedPreAuths(ctx context.Context, t time.Time) ([]Auth, error)
}

type MemStore struct {
	mu    sync.Mutex
	cards map[string]Card
	byPAN map[string]string
	auths map[string]Auth
	stmts map[string]Statement // latest per card
}

func NewMemStore() *MemStore {
	return &MemStore{cards: map[string]Card{}, byPAN: map[string]string{}, auths: map[string]Auth{}, stmts: map[string]Statement{}}
}

func (m *MemStore) PutCard(_ context.Context, c Card) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.cards[c.ID], m.byPAN[c.PAN] = c, c.ID
	return nil
}

func (m *MemStore) Card(_ context.Context, id string) (Card, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	c, ok := m.cards[id]
	if !ok {
		return Card{}, ErrNotFound
	}
	return c, nil
}

func (m *MemStore) CardByPAN(ctx context.Context, pan string) (Card, error) {
	m.mu.Lock()
	id, ok := m.byPAN[pan]
	m.mu.Unlock()
	if !ok {
		return Card{}, ErrNotFound
	}
	return m.Card(ctx, id)
}

func (m *MemStore) PutAuth(_ context.Context, a Auth) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.auths[a.ID] = a
	return nil
}

func (m *MemStore) Auth(_ context.Context, id string) (Auth, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	a, ok := m.auths[id]
	if !ok {
		return Auth{}, ErrNotFound
	}
	return a, nil
}

func (m *MemStore) HeldTotal(_ context.Context, cardID string) (int64, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var t int64
	for _, a := range m.auths {
		if a.CardID == cardID && a.State == "HELD" {
			t += a.AmountMinor
		}
	}
	return t, nil
}

func (m *MemStore) PutStatement(_ context.Context, s Statement) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.stmts[s.CardID] = s
	return nil
}

func (m *MemStore) LastStatement(_ context.Context, cardID string) (Statement, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	s, ok := m.stmts[cardID]
	if !ok {
		return Statement{}, ErrNotFound
	}
	return s, nil
}

func (m *MemStore) CreditCards(_ context.Context) ([]string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []string
	for id, c := range m.cards {
		if c.Product == Credit {
			out = append(out, id)
		}
	}
	return out, nil
}

func (m *MemStore) ExpiringCards(_ context.Context, from, to string) ([]string, error) {
	return m.where(func(c Card) bool { return live(c) && c.Expiry >= from && c.Expiry <= to }), nil
}

func (m *MemStore) BureauDue(_ context.Context, t time.Time, limit int) ([]string, error) {
	ids := m.where(func(c Card) bool { return live(c) && (c.BureauDue || c.silent(Ordered, t)) })
	return ids[:min(limit, len(ids))], nil
}

func (m *MemStore) Undelivered(_ context.Context, t time.Time, limit int) ([]string, error) {
	ids := m.where(func(c Card) bool { return live(c) && c.undelivered(t) })
	m.mu.Lock()
	defer m.mu.Unlock()
	slices.SortStableFunc(ids, func(a, b string) int { return m.cards[a].Delivery.At.Compare(m.cards[b].Delivery.At) })
	return ids[:min(limit, len(ids))], nil
}

func (m *MemStore) TokensDue(context.Context) ([]string, error) {
	return m.where(func(c Card) bool { return c.TokensDue }), nil
}

func (m *MemStore) NoticesDue(context.Context) ([]string, error) {
	return m.where(func(c Card) bool { return c.NoticeDue != "" }), nil
}

func (m *MemStore) ActivationsDue(_ context.Context, t time.Time) ([]string, error) {
	return m.where(func(c Card) bool { return live(c) && c.ActivationDue != nil && c.ActivationDue.Before(t) }), nil
}

func (m *MemStore) ActivationsToSay(context.Context) ([]string, error) {
	return m.where(func(c Card) bool { return c.ActivationSay != "" }), nil
}

func (m *MemStore) CardsOn(_ context.Context, product string, account int64) ([]string, error) {
	return m.where(func(c Card) bool { return c.Product == product && c.Account == account }), nil
}

func live(c Card) bool { return c.Status == "ACTIVE" && c.ReplacedBy == "" }

// where: the cards that match, oldest first.
func (m *MemStore) where(match func(Card) bool) []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	ids := []string{}
	for id, c := range m.cards {
		if match(c) {
			ids = append(ids, id)
		}
	}
	slices.SortFunc(ids, func(a, b string) int {
		return cmp.Or(m.cards[a].CreatedAt.Compare(m.cards[b].CreatedAt), cmp.Compare(a, b))
	})
	return ids
}

func (m *MemStore) LapsedPreAuths(_ context.Context, t time.Time) ([]Auth, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []Auth
	for _, a := range m.auths {
		if a.State == "HELD" && a.PreAuth && a.ValidUntil != nil && a.ValidUntil.Before(t) {
			out = append(out, a)
		}
	}
	return out, nil
}
