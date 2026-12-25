package commerce

import (
	"context"
	"errors"
	"fmt"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/billsim"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/upisim"
)

// lossy loses answers of the network: before it hears of the payment, or after.
type lossy struct {
	BillNetwork
	mu            sync.Mutex
	before, after int
	calls         int
}

func (l *lossy) Pay(ctx context.Context, id, ref, period string, amount int64) (string, error) {
	l.mu.Lock() // held over the call too: the engine may pay one bill from several replicas at once
	defer l.mu.Unlock()
	l.calls++
	if l.before > 0 {
		l.before--
		return "", errors.New("no connection")
	}
	r, err := l.BillNetwork.Pay(ctx, id, ref, period, amount)
	if l.after > 0 {
		l.after--
		return "", errors.New("the answer was lost")
	}
	return r, err
}

func billWorld(t *testing.T) (*world, *lossy) {
	w := setup(t)
	n := billsim.New()
	n.Now = w.now
	srv := httptest.NewServer(n.Handler())
	t.Cleanup(srv.Close)
	l := &lossy{BillNetwork: &SimulatedBillers{URL: srv.URL}}
	w.e.bl = l
	return w, l
}

func (w *world) bill(account string) *Bill {
	w.t.Helper()
	b, err := w.e.FetchBill(ctx, "bot", "sim-water", account)
	if err != nil || b.State != BillDue || b.AmountMinor < 1 || !b.Simulated {
		w.t.Fatalf("%+v %v", b, err)
	}
	return b
}

// paid is a payment on the rail that the customer confirmed.
func (w *world) paid(id string, b *Bill, amount int64) Payment {
	w.t.Helper()
	p := w.payOnRail("mandate-01", id, b.Payee, amount)
	if _, err := w.rail.Decide(p.MandateID, p.PaymentID, true); err != nil {
		w.t.Fatal(err)
	}
	return p
}

func TestOneApprovalPaysABillEveryMonth(t *testing.T) {
	w, _ := billWorld(t)
	w.clock = time.Date(2027, 1, 5, 6, 0, 0, 0, time.UTC)
	w.rail.Now = w.now
	b := w.bill("W1234567")
	if _, err := w.rail.Create(upisim.Mandate{ID: "monthly-1", Kind: upisim.Recurring, Mode: upisim.UserConsented, Owner: "cust-1", Agent: "bot", Payee: b.Payee, Category: "bills", Currency: "INR",
		Limits:    upisim.Limits{PerPaymentMinor: 60_000, PerPeriodMinor: 60_000, PeriodCount: 1, Period: "month", TotalMinor: 700_000},
		NotBefore: w.now(), NotAfter: w.now().AddDate(0, 6, 0)}); err != nil {
		t.Fatal(err)
	}
	var sum int64
	for month := 1; month <= 3; month++ {
		id := fmt.Sprintf("payment-m%d", month)
		b = w.bill("W1234567")
		i, err := w.rail.Instruct(ctx, upisim.Instruction{ID: id, MandateID: "monthly-1", AmountMinor: b.AmountMinor, Payee: b.Payee, Category: "bills", Agent: "bot"})
		if err != nil || i.State != upisim.Settled {
			t.Fatalf("month %d: the approved budget did not cover it: %+v %v", month, i, err)
		}
		p, err := w.e.PayBill(ctx, "bot", b.ID, Payment{Method: "account", MandateID: "monthly-1", PaymentID: id})
		if err != nil || p.State != BillPaid || p.Receipt == "" || p.Period != fmt.Sprintf("2027-%02d", month) {
			t.Fatalf("month %d: %+v %v", month, p, err)
		}
		if again, err := w.e.FetchBill(ctx, "bot", "sim-water", "W1234567"); err != nil || again.ID != b.ID || again.State != BillPaid {
			t.Errorf("month %d: fetched again: %+v %v", month, again, err)
		}
		// a second one in the month is beyond what the customer approved
		if i, err := w.rail.Instruct(ctx, upisim.Instruction{ID: id + "-more", MandateID: "monthly-1", AmountMinor: 100, Payee: b.Payee, Category: "bills", Agent: "bot"}); err != nil || i.State != upisim.Refused {
			t.Errorf("month %d: beyond the budget: %+v %v", month, i, err)
		}
		sum += b.AmountMinor
		w.pass(31 * 24 * time.Hour)
	}
	if l := w.ledger(); l["customer"] != -sum || l["biller:sim-water"] != 0 || l["paid_out"] != sum {
		t.Errorf("ledger %v, want %d paid out", l, sum)
	}
}

func TestABillTakesOnlyItsOwnPayment(t *testing.T) {
	w, _ := billWorld(t)
	b, other := w.bill("W1234567"), w.bill("W7654321")
	if b.Payee == other.Payee {
		t.Fatal("two accounts share a payee")
	}
	p := w.payOnRail("mandate-01", "payment-01", b.Payee, b.AmountMinor)
	_, err := w.e.PayBill(ctx, "bot", b.ID, p)
	want(t, err, "payment_waiting")
	if _, err := w.rail.Decide(p.MandateID, p.PaymentID, true); err != nil {
		t.Fatal(err)
	}
	_, err = w.e.PayBill(ctx, "bot", other.ID, p)
	want(t, err, "payment_not_for_bill")
	_, err = w.e.PayBill(ctx, "another-bot", b.ID, p)
	want(t, err, "not_found")
	_, err = w.e.PayBill(ctx, "bot", b.ID, Payment{Method: "card"})
	want(t, err, "invalid_payment")

	short := w.paid("payment-02", b, b.AmountMinor-1)
	for range 2 {
		_, err = w.e.PayBill(ctx, "bot", b.ID, short)
		want(t, err, "payment_returned")
	}
	if got := w.refundedOnRail("mandate-01", "payment-02"); got != b.AmountMinor-1 {
		t.Errorf("returned %d", got)
	}
	var wg sync.WaitGroup
	for range 6 {
		wg.Go(func() {
			if x, err := w.e.PayBill(ctx, "bot", b.ID, p); err != nil || x.State != BillPaid && x.State != BillPaying {
				t.Errorf("%+v %v", x, err)
			}
		})
	}
	wg.Wait()
	twice := w.paid("payment-03", b, b.AmountMinor)
	_, err = w.e.PayBill(ctx, "bot", b.ID, twice)
	want(t, err, "payment_returned")
	if x, err := w.e.Bill(ctx, "bot", b.ID); err != nil || x.State != BillPaid || w.refundedOnRail("mandate-01", "payment-01") != 0 || w.refundedOnRail("mandate-01", "payment-03") != b.AmountMinor {
		t.Errorf("%+v %v", x, err)
	}
	if l := w.ledger(); l["paid_out"] != b.AmountMinor {
		t.Errorf("ledger %v", l)
	}
}

func TestABillSurvivesLostAnswers(t *testing.T) {
	w, n := billWorld(t)
	for i, lose := range []func(){func() { n.before = 1 }, func() { n.after = 1 }} {
		b := w.bill(fmt.Sprintf("W123456%d", i+1))
		p := w.paid(fmt.Sprintf("payment-%02d", i), b, b.AmountMinor)
		lose()
		if x, err := w.e.PayBill(ctx, "bot", b.ID, p); err != nil || x.State != BillPaying {
			t.Fatalf("no answer yet: %+v %v", x, err)
		}
		w.e.Sweep(ctx)
		if x, err := w.e.Bill(ctx, "bot", b.ID); err != nil || x.State != BillPaid || x.Receipt == "" || !x.settled {
			t.Errorf("after the sweep: %+v %v", x, err)
		}
	}
	calls := n.calls
	w.e.Sweep(ctx)
	if n.calls != calls {
		t.Error("a paid bill was sent again")
	}
}

func TestARefusedBillGivesTheMoneyBack(t *testing.T) {
	w, _ := billWorld(t)
	b := w.bill("W1234599") // the simulator's account whose payment is refused
	p := w.paid("payment-01", b, b.AmountMinor)
	x, err := w.e.PayBill(ctx, "bot", b.ID, p)
	if err != nil || x.State != BillRefused || x.Reason == "" || w.refundedOnRail("mandate-01", "payment-01") != b.AmountMinor {
		t.Fatalf("%+v %v", x, err)
	}
	if l := w.ledger(); l["customer"] != 0 || l["biller:sim-water"] != 0 {
		t.Errorf("ledger %v", l)
	}
	if again := w.bill("W1234599"); again.ID != b.ID {
		t.Error("fetching it again makes the same bill due")
	}
}

func TestFetchingABillKeepsNoAccountNumber(t *testing.T) {
	w, _ := billWorld(t)
	for account, c := range map[string]string{"W1234500": "nothing_due", "123412341234": "invalid_account", "A-123412341234": "invalid_account", "w1": "invalid_account", "X9999999": "invalid_account"} {
		_, err := w.e.FetchBill(ctx, "bot", "sim-water", account)
		want(t, err, c)
	}
	_, err := w.e.FetchBill(ctx, "bot", "nobody", "W1234567")
	want(t, err, "unknown_biller")
	b := w.bill("W1234567")
	var kept bool
	if err := w.e.st.db.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM ace_bill b WHERE b::text LIKE '%1234567%')`).Scan(&kept); err != nil || kept {
		t.Errorf("the account number was kept: %v", err)
	}
	theirs, err := w.e.FetchBill(ctx, "another-bot", "sim-water", "W1234567")
	if err != nil || theirs.ID == b.ID || theirs.Payee == b.Payee {
		t.Errorf("two agents share a bill: %+v %v", theirs, err)
	}
}

func TestAnAgentPaysABillOverMCP(t *testing.T) {
	w, _ := billWorld(t)
	call, _ := w.serve()
	tool := func(signed bool, name string, a any) (map[string]any, bool) {
		t.Helper()
		r := call(signed, "tools/call", map[string]any{"name": name, "arguments": a})
		m, _ := r["structuredContent"].(map[string]any)
		return m, r["isError"] == true
	}
	if m, bad := tool(false, "biller_list", map[string]any{}); bad || m["simulated"] != true || len(m["billers"].([]any)) != 3 {
		t.Errorf("%v", m)
	}
	ask := map[string]any{"biller_id": "sim-water", "account": "W1234567"}
	if m, bad := tool(false, "bill_fetch", ask); !bad || m["error"] != "agent_signature_required" {
		t.Errorf("unsigned: %v", m)
	}
	b, bad := tool(true, "bill_fetch", ask)
	if bad || b["simulated"] != true || len(b["payment_options"].([]any)) != 1 {
		t.Fatalf("%v", b)
	}
	o := b["payment_options"].([]any)[0].(map[string]any)
	p := w.payOnRail("mandate-01", "payment-01", o["payee"].(string), int64(o["amount_minor"].(float64)))
	pay := map[string]any{"bill_id": b["bill_id"], "payment": map[string]any{"method": "account", "mandate_id": p.MandateID, "payment_id": p.PaymentID}}
	if m, bad := tool(true, "bill_pay", pay); !bad || m["error"] != "payment_waiting" {
		t.Errorf("before the customer agreed: %v", m)
	}
	if _, err := w.rail.Decide(p.MandateID, p.PaymentID, true); err != nil {
		t.Fatal(err)
	}
	if m, bad := tool(true, "bill_pay", pay); bad || m["state"] != BillPaid || m["receipt"] == nil {
		t.Errorf("%v", m)
	}
	if m, bad := tool(true, "bill_status", map[string]any{"bill_id": b["bill_id"]}); bad || m["state"] != BillPaid {
		t.Errorf("%v", m)
	}
}

func TestAnAssistantPaysABillTheCustomerConfirms(t *testing.T) {
	w, _ := billWorld(t)
	g := &gateway{w: w, asked: map[string]string{}, limit: 100_000}
	gs := httptest.NewServer(g)
	defer gs.Close()
	w.e.as = &AssistantGateway{URL: gs.URL}
	who, in := "assistant:"+strings.Repeat("a", 32), context.WithValue(ctx, bearerKey{}, "tok")
	tool := func(name, a string) (*Bill, error) {
		t.Helper()
		i := slices.IndexFunc(w.e.billTools(), func(x tool) bool { return x.name == name })
		v, err := w.e.billTools()[i].run(in, who, []byte(a))
		b, _ := v.(*Bill)
		return b, err
	}
	fetch := func(account string) *Bill {
		t.Helper()
		b, err := w.e.FetchBill(ctx, who, "sim-water", account)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	pay := func(b *Bill) (*Bill, error) {
		return tool("bill_pay", `{"bill_id":"`+b.ID+`","payment":{"method":"account"}}`)
	}
	asking := func(b *Bill) string {
		t.Helper()
		x, err := w.e.Bill(ctx, who, b.ID)
		if err != nil {
			t.Fatal(err)
		}
		return x.asking
	}
	decide := func(payee string, yes bool) {
		t.Helper()
		if _, err := w.rail.Decide("mandate-01", g.asked[payee], yes); err != nil {
			t.Fatal(err)
		}
	}

	b := fetch("W1234567")
	for range 2 {
		_, err := pay(b)
		want(t, err, "payment_waiting")
	}
	first := asking(b)
	if len(g.asked) != 1 || first == b.Payee {
		t.Fatalf("%v", g.asked)
	}
	w.e.Sweep(ctx)
	if x := fetch("W1234567"); x.State != BillDue || asking(b) != first {
		t.Errorf("fetching it again changes nothing the customer is asked for: %+v", x)
	}
	decide(first, false)
	_, err := pay(b)
	want(t, err, "payment_refused")
	_, err = pay(b)
	want(t, err, "payment_waiting") // asked anew, as another payment
	second := asking(b)
	if second == first || len(g.asked) != 2 {
		t.Fatalf("%v", g.asked)
	}
	decide(second, true)
	w.e.Sweep(ctx) // the assistant never came back
	if x, err := tool("bill_status", `{"bill_id":"`+b.ID+`"}`); err != nil || x.State != BillPaid || x.Receipt == "" || x.Payee != "" {
		t.Errorf("%+v %v", x, err)
	}
	if x, err := pay(b); err != nil || x.State != BillPaid || len(g.asked) != 2 {
		t.Errorf("%+v %v", x, err)
	}

	// the answer is lost after the payment was made, and before
	lost := fetch("W1234568")
	g.lose = true
	if _, err := pay(lost); err == nil {
		t.Error("no answer")
	}
	decide(asking(lost), true)
	w.e.Sweep(ctx)
	if x := fetch("W1234568"); x.State != BillPaid {
		t.Errorf("%+v", x)
	}
	g.lose = false
	never := fetch("W1234569")
	gs.Close()
	if _, err := pay(never); err == nil {
		t.Error("no answer")
	}
	back := httptest.NewServer(g)
	defer back.Close()
	w.e.as = &AssistantGateway{URL: back.URL}
	w.e.Sweep(ctx)
	if asking(never) == "" {
		t.Error("given up at once")
	}
	w.pass(quoteFor + time.Minute)
	w.e.Sweep(ctx)
	if asking(never) != "" {
		t.Error("the bill waits for a payment that was never asked for")
	}

	// the biller refuses it: the money goes back, and the bill can be asked for again
	no := fetch("W1234599")
	_, err = pay(no)
	want(t, err, "payment_waiting")
	p := asking(no)
	decide(p, true)
	if x, err := pay(no); err != nil || x.State != BillRefused || w.refundedOnRail("mandate-01", g.asked[p]) != no.AmountMinor {
		t.Errorf("%+v %v", x, err)
	}
	if x := fetch("W1234599"); x.State != BillDue || asking(no) != "" {
		t.Errorf("%+v", x)
	}

	g.limit = 1
	_, err = pay(never)
	want(t, err, "over_budget")
	if asking(never) != "" {
		t.Error("beyond the budget nobody is asked")
	}
	g.limit = 100_000
	in = context.WithValue(ctx, bearerKey{}, "stolen")
	_, err = pay(never)
	want(t, err, "invalid_token")
	who = "assistant:" + strings.Repeat("b", 32)
	_, err = pay(never)
	want(t, err, "not_found")
	w.ledger()
}
