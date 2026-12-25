package upisim

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math/rand"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

type scorer func(Score) bool

func (f scorer) Clear(_ context.Context, s Score) (bool, string) { return f(s), "" }

var t0 = time.Date(2026, 12, 23, 10, 0, 0, 0, ist) // a Wednesday

func rail(f scorer) (*Rail, *time.Time) {
	now := t0
	r := New(f, 100_000_00)
	r.Now = func() time.Time { return now }
	return r, &now
}

func clear(Score) bool { return true }
func alert(Score) bool { return false }

func recurring() Mandate {
	return Mandate{ID: "mandate-01", Kind: Recurring, Mode: Autonomous, Owner: "cust-a", Agent: "agent-1", Payee: "grocer", Category: "groceries", Currency: "INR",
		Limits:    Limits{PerPaymentMinor: 500_00, PerPeriodMinor: 1200_00, PeriodCount: 4, Period: "week", TotalMinor: 3000_00},
		NotBefore: t0, NotAfter: t0.AddDate(0, 2, 0)}
}

func block() Mandate {
	return Mandate{ID: "block-0001", Kind: Block, Mode: Autonomous, Owner: "cust-a", Agent: "agent-1", Payee: "grocer", Category: "groceries", Currency: "INR",
		BlockMinor: 1000_00, NotBefore: t0, NotAfter: t0.AddDate(0, 0, 7)}
}

var seq int

func pay(t *testing.T, r *Rail, mandate string, minor int64) Instruction {
	t.Helper()
	seq++
	i, err := r.Instruct(context.Background(), Instruction{ID: fmt.Sprintf("instr-%06d", seq), MandateID: mandate, AmountMinor: minor, Payee: "grocer", Category: "groceries", Agent: "agent-1", Device: "dev-1"})
	if err != nil {
		t.Fatal(err)
	}
	return i
}

func must(t *testing.T, r *Rail, m Mandate) {
	t.Helper()
	if _, err := r.Create(m); err != nil {
		t.Fatal(err)
	}
}

func want(t *testing.T, i Instruction, state, limit string) {
	t.Helper()
	if i.State != state || i.Limit != limit {
		t.Fatalf("got %s %q, want %s %q", i.State, i.Limit, state, limit)
	}
}

func TestEveryLimitIsNamed(t *testing.T) {
	r, now := rail(clear)
	must(t, r, recurring())
	want(t, pay(t, r, "mandate-01", 500_01), Refused, LimitPerPayment)
	want(t, pay(t, r, "mandate-01", 500_00), Settled, "")
	want(t, pay(t, r, "mandate-01", 500_00), Settled, "")
	want(t, pay(t, r, "mandate-01", 200_01), Refused, LimitPerPeriod)
	want(t, pay(t, r, "mandate-01", 100_00), Settled, "")
	want(t, pay(t, r, "mandate-01", 50_00), Settled, "")
	want(t, pay(t, r, "mandate-01", 1_00), Refused, LimitPeriodCount) // refused ones never counted
	*now = time.Date(2026, 12, 28, 0, 0, 0, 0, ist)                   // Monday: a new week
	for range 2 {
		want(t, pay(t, r, "mandate-01", 500_00), Settled, "")
	}
	*now = now.AddDate(0, 0, 7)
	want(t, pay(t, r, "mandate-01", 500_00), Settled, "")
	h, _ := r.Headroom("mandate-01")
	if h.TotalMinor != 350_00 || h.PeriodMinor != 350_00 || h.NextPaymentMinor != 350_00 || h.PeriodInstructions != 3 {
		t.Fatalf("headroom %+v", h)
	}
	want(t, pay(t, r, "mandate-01", 350_01), Refused, LimitTotal)
	want(t, pay(t, r, "mandate-01", h.NextPaymentMinor), Settled, "") // the headroom is exactly spendable
	*now = t0.AddDate(0, 2, 0)
	want(t, pay(t, r, "mandate-01", 1), Refused, LimitWindow)
}

func TestHeadroomNeverShowsTheBalance(t *testing.T) {
	r, _ := rail(clear)
	r.Opening = 100_00
	must(t, r, recurring())
	h, _ := r.Headroom("mandate-01")
	if h.NextPaymentMinor != 500_00 {
		t.Fatalf("headroom %+v reveals the account", h)
	}
	want(t, pay(t, r, "mandate-01", 200_00), Refused, LimitFunds)
}

func TestAnAlertHoldsUntilTheCustomerAnswers(t *testing.T) {
	r, now := rail(alert)
	must(t, r, recurring())
	i := pay(t, r, "mandate-01", 400_00)
	if i.State != Held || i.Outcome != "STEP_UP_REQUIRED" || !i.HoldUntil.Equal(t0.Add(10*time.Minute)) {
		t.Fatalf("%+v", i)
	}
	if m, _ := r.Get("mandate-01"); m.SettledMinor != 0 {
		t.Fatal("a held instruction moved money")
	}
	if h, _ := r.Headroom("mandate-01"); h.PeriodMinor != 800_00 {
		t.Fatalf("a hold must count against the limits: %+v", h)
	}
	i, err := r.Decide("mandate-01", i.ID, true)
	if err != nil {
		t.Fatal(err)
	}
	want(t, i, Settled, "")
	if again, err := r.Decide("mandate-01", i.ID, true); err != nil || again.State != Settled {
		t.Fatal("a repeated answer must be harmless")
	}
	if m, _ := r.Get("mandate-01"); m.SettledMinor != 400_00 {
		t.Fatalf("settled %d", m.SettledMinor)
	}
	if _, err := r.Decide("mandate-01", i.ID, false); !errors.Is(err, ErrState) {
		t.Fatal("a settled instruction cannot be declined")
	}
	i = pay(t, r, "mandate-01", 100_00)
	*now = now.Add(10 * time.Minute)
	if _, err := r.Decide("mandate-01", i.ID, true); !errors.Is(err, ErrState) {
		t.Fatal("a late confirmation must not pay")
	}
	l, _ := r.Instructions("mandate-01")
	want(t, l[len(l)-1], Refused, LimitUnconfirmed)
}

func TestRevokeDuringScoringWins(t *testing.T) {
	var r *Rail
	r, _ = rail(func(s Score) bool { _, _ = r.Revoke(s.Mandate.ID); return true })
	must(t, r, recurring())
	want(t, pay(t, r, "mandate-01", 100_00), Refused, LimitRevoked)
	if r.accounts["grocer"] != 0 {
		t.Fatal("paid after revocation")
	}
}

func TestParallelInstructionsCannotPassALimitTogether(t *testing.T) {
	r, _ := rail(func(Score) bool { time.Sleep(time.Millisecond); return true })
	must(t, r, block())
	var wg sync.WaitGroup
	for n := range 20 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, _ = r.Instruct(context.Background(), Instruction{ID: fmt.Sprintf("parallel-%02d", n), MandateID: "block-0001", AmountMinor: 300_00, Payee: "grocer", Category: "groceries", Agent: "agent-1"})
		}()
	}
	wg.Wait()
	if m, _ := r.Get("block-0001"); m.SettledMinor != 900_00 || m.RemainingMinor != 100_00 {
		t.Fatalf("%+v", m)
	}
}

// ReserveBlockConservation (specs/tla/DelegatedMandateLifecycle.tla) over random histories: settled + released +
// remaining = blocked at every step, nothing is stranded at the end, and no money appears or vanishes.
func TestReserveBlockConservation(t *testing.T) {
	for seed := range int64(200) {
		g := rand.New(rand.NewSource(seed))
		r, now := rail(func(Score) bool { return g.Intn(3) > 0 })
		b := block()
		must(t, r, b)
		var held []string
		for step := 0; step < 30; step++ {
			switch g.Intn(6) {
			case 0, 1, 2:
				if i := pay(t, r, b.ID, 1+g.Int63n(400_00)); i.State == Held {
					held = append(held, i.ID)
				}
			case 3:
				if len(held) > 0 {
					_, _ = r.Decide(b.ID, held[g.Intn(len(held))], g.Intn(2) == 0)
				}
			case 4:
				*now = now.Add(time.Duration(g.Intn(18)) * time.Hour)
			case 5:
				if g.Intn(8) == 0 {
					_, _ = r.Revoke(b.ID)
				}
			}
			m, _ := r.Get(b.ID)
			if m.SettledMinor+m.ReleasedMinor+m.RemainingMinor != b.BlockMinor || m.RemainingMinor < 0 {
				t.Fatalf("seed %d: not conserved: %+v", seed, m)
			}
			if sum := r.balance(b.Owner) + r.balance("grocer") + m.RemainingMinor; sum != 2*r.Opening {
				t.Fatalf("seed %d: money %d", seed, sum)
			}
		}
		*now = b.NotAfter
		r.Sweep()
		if m := *r.mandates[b.ID]; m.RemainingMinor != 0 {
			t.Fatalf("seed %d: stranded %d", seed, m.RemainingMinor)
		}
	}
}

func TestIdempotentAndConflicting(t *testing.T) {
	r, _ := rail(clear)
	must(t, r, recurring())
	must(t, r, recurring())
	m := recurring()
	m.Limits.TotalMinor++
	if _, err := r.Create(m); !errors.Is(err, ErrConflict) {
		t.Fatal(err)
	}
	in := Instruction{ID: "same-id-1", MandateID: m.ID, AmountMinor: 100_00, Payee: "grocer", Category: "groceries", Agent: "agent-1"}
	for range 3 {
		if _, err := r.Instruct(context.Background(), in); err != nil {
			t.Fatal(err)
		}
	}
	if got, _ := r.Get(m.ID); got.SettledMinor != 100_00 {
		t.Fatalf("a retry paid again: %d", got.SettledMinor)
	}
	in.AmountMinor++
	if _, err := r.Instruct(context.Background(), in); !errors.Is(err, ErrConflict) {
		t.Fatal(err)
	}
}

func TestInvalidMandates(t *testing.T) {
	r, _ := rail(clear)
	for name, f := range map[string]func(*Mandate){
		"identity number": func(m *Mandate) { m.Owner = "cust-234567890123" },
		"self payee":      func(m *Mandate) { m.Payee = m.Owner },
		"no total":        func(m *Mandate) { m.Limits.TotalMinor = 0 },
		"period":          func(m *Mandate) { m.Limits.Period = "hour" },
		"past":            func(m *Mandate) { m.NotAfter = t0 },
		"too long":        func(m *Mandate) { m.NotAfter = t0.AddDate(2, 0, 0) },
		"mode":            func(m *Mandate) { m.Mode = "" },
		"kind":            func(m *Mandate) { m.Kind = "other" },
	} {
		m := recurring()
		f(&m)
		var inv Invalid
		if _, err := r.Create(m); !errors.As(err, &inv) {
			t.Errorf("%s accepted: %v", name, err)
		}
	}
	b := block()
	b.BlockMinor = r.Opening + 1
	if _, err := r.Create(b); err == nil {
		t.Error("a block over the account's funds was accepted")
	}
}

type fakeTazama struct {
	doc   map[string]any
	alert bool
	err   error
}

func (f *fakeTazama) TypologyScore(_ context.Context, _, _, _ string, _ int64, _, member string, doc map[string]any, typology string) (float64, bool, error) {
	if member != "DifmeIntentCtx" || typology != Typology {
		return 0, false, errors.New("wrong member or typology")
	}
	f.doc = doc
	return 0, f.alert, f.err
}

func TestD05HoldsOnAlertAndOnNoVerdict(t *testing.T) {
	f := &fakeTazama{}
	s := Score{Mandate: recurring(), Instruction: Instruction{ID: "i", AmountMinor: 1, Payee: "grocer", Category: "groceries", At: t0}, PeriodCount: 2}
	if ok, _ := (D05{f}).Clear(context.Background(), s); !ok {
		t.Fatal("below the threshold must clear")
	}
	if f.doc["channel"] != "a2a-mandate" || f.doc["periodCount"] != 2 || f.doc["periodLimit"] != 4 {
		t.Fatalf("%v", f.doc)
	}
	f.alert = true
	if ok, _ := (D05{f}).Clear(context.Background(), s); ok {
		t.Fatal("an alert must hold")
	}
	f.alert, f.err = false, errors.New("down")
	if ok, _ := (D05{f}).Clear(context.Background(), s); ok {
		t.Fatal("no verdict must hold")
	}
}

func TestHTTPSaysSimulatedEverywhere(t *testing.T) {
	r, _ := rail(clear)
	r.Scorer = ExactIntent{}
	srv := httptest.NewServer(r.Handler())
	defer srv.Close()
	b, _ := json.Marshal(recurring())
	call := func(method, path, body string, code int) map[string]any {
		t.Helper()
		q, _ := http.NewRequest(method, srv.URL+path, strings.NewReader(body))
		res, err := http.DefaultClient.Do(q)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		var out map[string]any
		if err := json.NewDecoder(res.Body).Decode(&out); err != nil {
			t.Fatal(err)
		}
		if res.StatusCode != code || out["simulated"] != true {
			t.Fatalf("%s %s: %d %v", method, path, res.StatusCode, out)
		}
		return out
	}
	const base = "/a2a/v1/mandates"
	call("POST", base, string(b), 201)
	call("GET", base+"?owner=cust-a", "", 200)
	call("GET", base+"/mandate-01/headroom", "", 200)
	call("POST", base+"/mandate-01/instructions", `{"instruction_id":"http-0001","amount_minor":10000,"payee":"grocer","category":"groceries","agent":"agent-1"}`, 201)
	call("POST", base+"/mandate-01/instructions", `{"instruction_id":"http-0002","amount_minor":10000,"payee":"stranger","category":"groceries","agent":"agent-1"}`, 202)
	call("POST", base+"/mandate-01/instructions/http-0002/decision", `{}`, 422)
	call("POST", base+"/mandate-01/instructions/http-0002/decision", `{"approve":false}`, 200)
	call("POST", base+"/mandate-01/instructions", `{"instruction_id":"http-0003","amount_minor":60000,"payee":"grocer","category":"groceries","agent":"agent-1"}`, 422)
	call("GET", base+"/nothing-1", "", 404)
	call("POST", base+"/mandate-01/revoke", "", 200)
	if out := call("GET", base+"/mandate-01/instructions", "", 200); len(out["instructions"].([]any)) != 3 {
		t.Fatalf("%v", out)
	}
}

func TestModesDecideWhoConfirms(t *testing.T) {
	for _, c := range []struct{ mode, payee, state string }{
		{Authorised, "grocer", Held}, {UserConsented, "grocer", Settled}, {UserConsented, "stranger", Held}, {Autonomous, "stranger", Settled},
	} {
		r, _ := rail(clear) // rule D05 is content every time
		m := recurring()
		m.Mode = c.mode
		must(t, r, m)
		i, err := r.Instruct(context.Background(), Instruction{ID: "mode-0001", MandateID: m.ID, AmountMinor: 1_00, Payee: c.payee, Category: "groceries", Agent: "agent-1"})
		if err != nil || i.State != c.state {
			t.Errorf("%s to %s: %s %v", c.mode, c.payee, i.State, err)
		}
	}
}

func TestRefundsOnceAndNeverMoreThanWasPaid(t *testing.T) {
	r, _ := rail(clear)
	m := recurring()
	must(t, r, m)
	if _, err := r.Instruct(context.Background(), Instruction{ID: "pay-0001", MandateID: m.ID, AmountMinor: 100, Payee: m.Payee, Category: m.Category, Agent: m.Agent}); err != nil {
		t.Fatal(err)
	}
	before := r.balance(m.Owner)
	for range 2 {
		if i, err := r.Refund(m.ID, "pay-0001", "refund-01", 60); err != nil || i.RefundedMinor != 60 {
			t.Fatalf("%+v %v", i, err)
		}
	}
	if _, err := r.Refund(m.ID, "pay-0001", "refund-01", 61); !errors.Is(err, ErrConflict) {
		t.Errorf("the same id for another amount: %v", err)
	}
	if _, err := r.Refund(m.ID, "pay-0001", "refund-02", 41); err == nil {
		t.Error("more than was paid")
	}
	if got := r.balance(m.Owner) - before; got != 60 {
		t.Errorf("payer got %d back", got)
	}
}

func TestCashbackLeavesItsOwnAccountOnce(t *testing.T) {
	r, _ := rail(clear)
	r.accounts[escrow] = 500_00
	p := Payout{ID: "cashback-1", Payee: "priya@okbank", Currency: "INR", AmountMinor: 40_00}
	for range 2 {
		if err := r.PayCashback(p); err != nil {
			t.Fatal(err)
		}
	}
	if err := r.Pay(p); err != nil { // the engine's payout of the same id is another payment
		t.Fatal(err)
	}
	if r.balance(commissions) != 100_000_00-40_00 || r.accounts[escrow] != 460_00 || r.balance(p.Payee) != 100_000_00+80_00 {
		t.Errorf("accounts: %v", r.accounts)
	}
	other := p
	other.AmountMinor++
	if err := r.PayCashback(other); !errors.Is(err, ErrConflict) {
		t.Errorf("another payment under the same id: %v", err)
	}
	for _, to := range []string{escrow, commissions, "basket:1"} {
		if err := r.PayCashback(Payout{ID: "cashback-2", Payee: to, Currency: "INR", AmountMinor: 1}); err == nil {
			t.Errorf("paid to %s", to)
		}
	}
	if err := r.PayCashback(Payout{ID: "cashback-3", Payee: "priya@okbank", Currency: "INR", AmountMinor: 100_000_00}); err == nil {
		t.Error("paid more than the account holds")
	}
}

func TestTheCashbackPortDoesNothingElse(t *testing.T) {
	r, _ := rail(clear)
	h := r.CashbackHandler()
	for path, want := range map[string]int{"/cashback/v1/payouts": http.StatusOK, "/a2a/v1/payouts": http.StatusNotFound, "/a2a/v1/mandates": http.StatusNotFound} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest("POST", path, strings.NewReader(`{"payout_id":"cashback-1","payee":"priya@okbank","currency":"INR","amount_minor":100}`)))
		if w.Code != want {
			t.Errorf("%s: %d, want %d", path, w.Code, want)
		}
	}
}
