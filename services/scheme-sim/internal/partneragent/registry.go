package partneragent

import (
	"context"
	"errors"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/pglogin"
)

// Registry keeps the partners' agents: ids and the sealed key, never the key itself.
type Registry interface {
	// Get is the partner's agent, or ErrNotFound.
	Get(partnerID string) (*Agent, error)
	// Enrol keeps a, in place of the agent named old ("" = the partner has none), and answers the partner's agent: when
	// another enrolment came first, the one it kept.
	Enrol(a *Agent, old string) (*Agent, error)
	// Mandate notes the mandate asked for by the partner's agent.
	Mandate(a *Agent) error
}

type memory struct {
	mu sync.Mutex
	ag map[string]Agent
}

// NewMemoryRegistry forgets everything at a restart (development and tests).
func NewMemoryRegistry() Registry { return &memory{ag: map[string]Agent{}} }

func (m *memory) Get(partnerID string) (*Agent, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	a, ok := m.ag[partnerID]
	if !ok {
		return nil, ErrNotFound
	}
	return &a, nil
}

func (m *memory) Enrol(a *Agent, old string) (*Agent, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if have := m.ag[a.PartnerID]; have.AgentID != old {
		return &have, nil
	}
	m.ag[a.PartnerID] = *a
	cp := *a
	return &cp, nil
}

func (m *memory) Mandate(a *Agent) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.ag[a.PartnerID].AgentID != a.AgentID {
		return ErrNotFound
	}
	m.ag[a.PartnerID] = *a
	return nil
}

const schema = `CREATE TABLE IF NOT EXISTS partner_agent (partner text PRIMARY KEY, agent text NOT NULL, name text NOT NULL,
	sealed_key text NOT NULL, cardholder text NOT NULL DEFAULT '', card_ref text NOT NULL DEFAULT '', mandate text NOT NULL DEFAULT '')`

// PostgresRegistry keeps the agents in a database speaking PostgreSQL's protocol.
type PostgresRegistry struct{ db *pgxpool.Pool }

// NewPostgresRegistry connects and creates the table when it is missing.
func NewPostgresRegistry(ctx context.Context, url string) (*PostgresRegistry, error) {
	db, err := pglogin.Open(ctx, url)
	if err != nil {
		return nil, err
	}
	if _, err := db.Exec(ctx, schema); err != nil {
		db.Close()
		return nil, err
	}
	return &PostgresRegistry{db}, nil
}

func (r *PostgresRegistry) Close() { r.db.Close() }

func soon() (context.Context, context.CancelFunc) {
	return context.WithTimeout(context.Background(), 5*time.Second)
}

func (r *PostgresRegistry) Get(partnerID string) (*Agent, error) {
	ctx, done := soon()
	defer done()
	a := Agent{PartnerID: partnerID}
	err := r.db.QueryRow(ctx, `SELECT agent, name, sealed_key, cardholder, card_ref, mandate FROM partner_agent WHERE partner = $1`, partnerID).
		Scan(&a.AgentID, &a.Name, &a.sealedKey, &a.CardholderID, &a.CardRef, &a.MandateID)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	return &a, nil
}

func (r *PostgresRegistry) Enrol(a *Agent, old string) (*Agent, error) {
	ctx, done := soon()
	defer done()
	// one statement: a new row, or the row of the agent being replaced (its mandate goes with it)
	_, err := r.db.Exec(ctx, `INSERT INTO partner_agent (partner, agent, name, sealed_key) VALUES ($1, $2, $3, $4)
		ON CONFLICT (partner) DO UPDATE SET agent = excluded.agent, name = excluded.name, sealed_key = excluded.sealed_key,
			cardholder = '', card_ref = '', mandate = '' WHERE partner_agent.agent = $5`, a.PartnerID, a.AgentID, a.Name, a.sealedKey, old)
	if err != nil {
		return nil, err
	}
	return r.Get(a.PartnerID)
}

func (r *PostgresRegistry) Mandate(a *Agent) error {
	ctx, done := soon()
	defer done()
	t, err := r.db.Exec(ctx, `UPDATE partner_agent SET cardholder = $3, card_ref = $4, mandate = $5 WHERE partner = $1 AND agent = $2`,
		a.PartnerID, a.AgentID, a.CardholderID, a.CardRef, a.MandateID)
	if err == nil && t.RowsAffected() == 0 {
		return ErrNotFound
	}
	return err
}
