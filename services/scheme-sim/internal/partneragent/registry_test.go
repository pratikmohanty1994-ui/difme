package partneragent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

// registries runs f on the in-memory registry and on PostgreSQL (ACE_TEST_DB, required in CI); reopen is a restart.
func registries(t *testing.T, f func(t *testing.T, r Registry, reopen func() Registry)) {
	t.Run("memory", func(t *testing.T) { r := NewMemoryRegistry(); f(t, r, func() Registry { return r }) })
	t.Run("postgres", func(t *testing.T) {
		url := os.Getenv("ACE_TEST_DB")
		if url == "" {
			if os.Getenv("CI") != "" {
				t.Fatal("ACE_TEST_DB is required in CI")
			}
			t.Skip("ACE_TEST_DB is not set")
		}
		ctx := context.Background()
		admin, err := pgxpool.New(ctx, url)
		if err != nil {
			t.Fatal(err)
		}
		name := fmt.Sprintf("pa_%d", time.Now().UnixNano())
		if _, err := admin.Exec(ctx, "CREATE SCHEMA "+name); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _, _ = admin.Exec(ctx, "DROP SCHEMA "+name+" CASCADE"); admin.Close() })
		open := func() Registry {
			r, err := NewPostgresRegistry(ctx, url+"?search_path="+name)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(r.Close)
			return r
		}
		f(t, open(), open)
	})
}

// psp is an agent PSP that knows the agents it enrolled until it is told to forget.
type psp struct {
	mu   sync.Mutex
	n    int
	keys map[string]bool
	down bool
}

func (p *psp) forget() { p.mu.Lock(); p.keys = map[string]bool{}; p.mu.Unlock() }

func (p *psp) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	p.mu.Lock()
	defer p.mu.Unlock()
	key := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
	out := map[string]any{}
	switch {
	case p.down:
		w.WriteHeader(503)
	case r.URL.Path == "/v1/agents" && key == "onboard":
		p.n++
		k := fmt.Sprintf("key-%d", p.n)
		p.keys[k] = true
		w.WriteHeader(201)
		out = map[string]any{"agentId": fmt.Sprintf("agent-%d", p.n), "apiKey": k}
	case !p.keys[key]:
		w.WriteHeader(401)
	case r.Method == "POST" && r.URL.Path == "/v1/mandates":
		w.WriteHeader(201)
		out["mandateId"] = "m-of-" + key
	case r.URL.Path == "/v1/mandates/m-of-"+key:
		out["status"] = "ACTIVE"
	default:
		w.WriteHeader(404)
	}
	_ = json.NewEncoder(w).Encode(out)
}

// A partner's agent and mandate outlive a restart of this service, and an agent the PSP no longer knows is replaced
// when the partner enrols again: only then, and only with the PSP's onboarding credential.
func TestAgentsOutliveARestart(t *testing.T) {
	registries(t, func(t *testing.T, r Registry, reopen func() Registry) {
		p := &psp{keys: map[string]bool{}}
		srv := httptest.NewServer(p)
		defer srv.Close()
		v := NewLocalVault()
		s := New(srv.URL, v, r)
		if _, err := s.Agent("p1"); !errors.Is(err, ErrNotFound) {
			t.Fatalf("unknown partner: %v", err)
		}
		a, err := s.Enrol("p1", "one", "onboard")
		if err != nil || a.AgentID != "agent-1" {
			t.Fatalf("enrol: %+v %v", a, err)
		}
		if _, err := s.RequestMandate("p1", MandateRequest{CardholderID: "ch", CardRef: "c", Merchants: []string{"shop"}}); err != nil {
			t.Fatal(err)
		}

		s = New(srv.URL, v, reopen())
		if a, err := s.Enrol("p1", "one", "wrong"); err != nil || a.AgentID != "agent-1" || a.MandateID != "m-of-key-1" || a.CardRef != "c" {
			t.Fatalf("after a restart: %+v %v", a, err)
		}
		if m, err := s.Mandate("p1"); err != nil || m["status"] != "ACTIVE" {
			t.Fatalf("the mandate, with the key sealed before the restart: %v %v", m, err)
		}

		p.down = true // a PSP that does not answer has not forgotten anyone
		if a, err := s.Enrol("p1", "one", "onboard"); err != nil || a.AgentID != "agent-1" {
			t.Fatalf("PSP down: %+v %v", a, err)
		}
		p.down = false
		p.forget()
		if _, err := s.Enrol("p1", "one", "wrong"); err == nil {
			t.Fatal("an agent was replaced without the onboarding credential")
		}
		if a, err := s.Enrol("p1", "one", "onboard"); err != nil || a.AgentID != "agent-2" || a.MandateID != "" {
			t.Fatalf("replaced: %+v %v", a, err)
		}
		if _, err := s.Mandate("p1"); !errors.Is(err, ErrNoMandate) {
			t.Fatalf("the old agent's mandate went with it: %v", err)
		}
	})
}

// Enrolments at the same moment leave the partner with one agent, and each caller is told of that one.
func TestOneAgentPerPartner(t *testing.T) {
	registries(t, func(t *testing.T, r Registry, _ func() Registry) {
		p := &psp{keys: map[string]bool{}}
		srv := httptest.NewServer(p)
		defer srv.Close()
		s := New(srv.URL, NewLocalVault(), r)
		ids := make([]string, 8)
		var wg sync.WaitGroup
		for i := range ids {
			wg.Go(func() {
				if a, err := s.Enrol("p1", "", "onboard"); err == nil {
					ids[i] = a.AgentID
				}
			})
		}
		wg.Wait()
		for _, id := range ids {
			if id == "" || id != ids[0] {
				t.Fatalf("agents: %v", ids)
			}
		}
		stale := &Agent{PartnerID: "p1", AgentID: "another", MandateID: "m"}
		if err := r.Mandate(stale); !errors.Is(err, ErrNotFound) {
			t.Fatalf("a replaced agent's mandate: %v", err)
		}
	})
}
