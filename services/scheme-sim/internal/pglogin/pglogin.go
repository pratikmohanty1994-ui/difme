// Package pglogin opens PostgreSQL pools whose login may change while they run.
package pglogin

import (
	"context"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Open connects to url. When it names a service ("service=yb"), user and password come from PGSERVICEFILE and are read
// again for every new connection: the database's passwords change every 15 minutes (ADR-001).
func Open(ctx context.Context, url string) (*pgxpool.Pool, error) {
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		return nil, err
	}
	cfg.BeforeConnect = func(_ context.Context, c *pgx.ConnConfig) error {
		now, err := pgx.ParseConfig(url)
		if err != nil {
			return err
		}
		c.User, c.Password = now.User, now.Password
		return nil
	}
	return pgxpool.NewWithConfig(ctx, cfg)
}
