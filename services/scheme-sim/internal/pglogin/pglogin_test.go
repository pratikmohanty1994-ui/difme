package pglogin

import (
	"context"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"testing"
)

// A pool keeps working when the login in PGSERVICEFILE is replaced: new connections use the new one.
func TestLoginReadAgain(t *testing.T) {
	db := os.Getenv("ACE_TEST_DB")
	if db == "" {
		t.Skip("ACE_TEST_DB not set")
	}
	u, err := url.Parse(db)
	if err != nil {
		t.Fatal(err)
	}
	admin, err := Open(t.Context(), db)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	file := filepath.Join(t.TempDir(), "pg_service.conf")
	t.Setenv("PGSERVICEFILE", file)
	login := func(user, password string) {
		if err := os.WriteFile(file, fmt.Appendf(nil, "[yb]\nuser=%s\npassword=%s\n", user, password), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	for _, r := range []string{"pglogin_a", "pglogin_b"} {
		if _, err := admin.Exec(t.Context(), "CREATE ROLE "+r+" LOGIN PASSWORD '"+r+"'"); err != nil {
			t.Fatal(err)
		}
		defer admin.Exec(context.Background(), "DROP ROLE "+r)
	}
	login("pglogin_a", "pglogin_a")
	db2 := "postgres://" + u.Host + u.Path + "?service=yb"
	pool, err := Open(t.Context(), db2)
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	who := func() (s string) {
		if err := pool.QueryRow(t.Context(), "SELECT session_user").Scan(&s); err != nil {
			t.Fatal(err)
		}
		return s
	}
	if got := who(); got != "pglogin_a" {
		t.Fatalf("signed in as %s", got)
	}
	login("pglogin_b", "pglogin_b")
	pool.Reset() // as when a connection reaches its age limit
	if got := who(); got != "pglogin_b" {
		t.Fatalf("after the change signed in as %s", got)
	}
}
