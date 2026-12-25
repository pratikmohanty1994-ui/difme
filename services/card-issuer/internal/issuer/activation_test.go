package issuer

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"
)

func activationSetup(t *testing.T, st Store) (*Issuer, *time.Time, *[]Notice, func(id string)) {
	t.Helper()
	i := New("437551", newLedger(), expiryHSM{}, st)
	now := time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC)
	i.now = func() time.Time { return now }
	i.PersoIssuerCert = &IssuerCert{}
	var said []Notice
	i.Notify = func(_ context.Context, n Notice) error { said = append(said, n); return nil }
	return i, &now, &said, func(id string) {
		t.Helper()
		o, err := i.OrderCards(context.Background(), 10)
		if err != nil || len(o.CardIDs) != 1 || o.CardIDs[0] != id {
			t.Fatalf("order: %v %v", o.CardIDs, err)
		}
		for _, s := range []string{Made, Posted} {
			if _, err := i.ReportCard(context.Background(), id, o.Order, s, ""); err != nil {
				t.Fatal(err)
			}
		}
	}
}

func TestACardInThePostPaysForNothing(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			i, now, said, post := activationSetup(t, st)
			c, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p", Email: "p@example.test"})
			if err != nil {
				t.Fatal(err)
			}
			pay := func(r AuthRequest) string {
				t.Helper()
				r.PAN, r.AmountMinor = c.PANFull, 100
				a, err := i.Authorise(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				return a.Code
			}
			online := AuthRequest{Expiry: c.Expiry, CVV2: c.CVV2}
			if got := pay(online); got != Approved { // its number is in the app from the first day
				t.Fatal(got)
			}
			post(c.ID)
			if err := i.SendNotices(ctx); err != nil || len(*said) != 1 || !strings.Contains((*said)[0].Text, "in the post") || strings.Contains((*said)[0].Text, c.PANFull) {
				t.Fatalf("%v %+v", err, *said)
			}
			for what, r := range map[string]AuthRequest{"online": online, "contactless": {EntryMode: "071"}, "number only": {}} {
				if got := pay(r); got != NotActivated {
					t.Errorf("%s: %s", what, got)
				}
			}
			if got := pay(AuthRequest{NetworkToken: true}); got != Approved {
				t.Errorf("token: %s", got)
			}
			if l, err := i.CardsOf(ctx, Debit, 1); err != nil || len(l) != 1 || !l[0].ActivationDue || l[0].Delivery != Posted || l[0].PushTopic == "" || l[0].Last4 != c.PANFull[12:] {
				t.Errorf("%+v %v", l, err)
			}
			for range 2 {
				if got, err := i.Activate(ctx, c.ID); err != nil || got.ActivationDue != nil {
					t.Fatalf("%+v %v", got, err)
				}
			}
			if got := pay(online); got != Approved {
				t.Error(got)
			}

			// renewed with the same number: the card in hand goes on, the one in the post doesn't pay yet
			*now = now.AddDate(4, 11, 0)
			r, err := i.Renew(ctx, c.ID, RenewRequest{Reason: Renewal})
			if err != nil || !r.SamePAN || r.Card.Expiry == c.Expiry {
				t.Fatalf("%+v %v", r, err)
			}
			post(c.ID)
			if got := pay(online); got != Approved {
				t.Errorf("the card in hand: %s", got)
			}
			if got := pay(AuthRequest{}); got != Approved { // no expiry given: taken for the card in hand while that is valid
				t.Errorf("no expiry: %s", got)
			}
			if got := pay(AuthRequest{Expiry: r.Card.Expiry, CVV2: r.CVV2}); got != NotActivated {
				t.Errorf("the one in the post: %s", got)
			}
			if _, err := i.SetStatus(ctx, c.ID, "BLOCKED"); err != nil {
				t.Fatal(err)
			}
			if _, err := i.Activate(ctx, c.ID); !errors.Is(err, ErrInvalid) {
				t.Errorf("a blocked card was activated: %v", err)
			}
		})
	}
}

func TestChipAndPINActivate(t *testing.T) {
	ctx := context.Background()
	v := onlineVectors[1]
	i, _, c := presentCard(t, v.pan)
	at := i.now()
	c.ActivationDue = &at
	if c.PVV == "" {
		c.PVV = "P1234"
	}
	if err := i.store.PutCard(ctx, c); err != nil {
		t.Fatal(err)
	}
	for n, w := range []struct{ pin, code string }{{"", NotActivated}, {"Z9999", WrongPIN}, {"Z" + c.PVV[1:], Approved}} {
		a, err := i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 4999, EntryMode: "051", ICC: withATC(v.f55, []string{"0031", "0032", "0033"}[n]), PINBlock: w.pin})
		if err != nil || a.Code != w.code {
			t.Fatalf("%q: %+v %v", w.pin, a, err)
		}
		if got, _ := i.Card(ctx, c.ID); (got.ActivationDue == nil) != (w.code == Approved) {
			t.Fatalf("%q: %v", w.pin, got.ActivationDue)
		}
	}
}

func TestCardsNobodyActivates(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			i, now, said, post := activationSetup(t, st)
			run := func(days int, want string) {
				t.Helper()
				*now, *said = now.AddDate(0, 0, days), nil
				if err := errors.Join(i.RunActivations(ctx), i.SendNotices(ctx)); err != nil {
					t.Fatal(err)
				}
				got := []string{}
				for _, n := range *said {
					got = append(got, n.Card+" "+n.Title)
				}
				if strings.Join(got, "\n") != want {
					t.Fatalf("after %d more days: %q, want %q", days, got, want)
				}
			}
			credit, _ := i.Issue(ctx, IssueRequest{Product: Credit, Account: 2, LimitMinor: 1000, Holder: "p", Mobile: "+919800000001"})
			post(credit.ID)
			debit, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p", Mobile: "+919800000001"})
			*now = now.Add(time.Second)
			post(debit.ID)
			silent, _ := i.Issue(ctx, IssueRequest{Product: Credit, Account: 3, LimitMinor: 1000, Holder: "q"})
			post(silent.ID)
			way, ask := " Your card is on its way", " Do you have your card?"
			both := func(s string) string {
				a, b := credit.ID, debit.ID
				if credit.CreatedAt.Equal(debit.CreatedAt) && b < a {
					a, b = b, a
				}
				return a + s + "\n" + b + s
			}
			run0 := func() string {
				if err := i.SendNotices(ctx); err != nil {
					t.Fatal(err)
				}
				l := len(*said)
				*said = nil
				return strings.Repeat("x", l)
			}
			if run0() != "xxx" {
				t.Fatal(way)
			}
			run(29, "")
			run(2, both(ask))
			run(9, "")
			run(2, credit.ID+" Your card is closed")
			run(30, "")
			for id, want := range map[string]string{credit.ID: "BLOCKED", debit.ID: "ACTIVE", silent.ID: "ACTIVE"} {
				if c, _ := i.Card(ctx, id); c.Status != want {
					t.Errorf("%s is %s, want %s", id, c.Status, want)
				}
			}
		})
	}
}

func TestAVirtualCardIsNeverPosted(t *testing.T) {
	ctx := context.Background()
	i, now, _, _ := activationSetup(t, NewMemStore())
	c, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p", Virtual: true})
	if err != nil || c.BureauDue {
		t.Fatalf("%+v %v", c, err)
	}
	*now = now.AddDate(4, 11, 0)
	for _, r := range []string{Renewal, LostStolen} {
		n, err := i.Renew(ctx, c.ID, RenewRequest{Reason: r})
		if err != nil || !n.Virtual || n.BureauDue {
			t.Fatalf("%s: %+v %v", r, n.Card, err)
		}
	}
	if o, err := i.OrderCards(ctx, 10); err != nil || len(o.CardIDs) != 0 {
		t.Fatalf("%v %v", o.CardIDs, err)
	}
	if _, err := i.Perso(ctx, []string{c.ID}); !errors.Is(err, ErrInvalid) {
		t.Fatal(err)
	}
}

// A credit card is on a loan, whose number may also be somebody's deposit account.
func TestCardsOnALoan(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx, l := context.Background(), newLedger()
			i := New("437551", l, fakeHSM{}, st)
			i.now = func() time.Time { return time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC) }
			credit, err := i.Issue(ctx, IssueRequest{Product: Credit, Account: 7, Holder: "p", LimitMinor: 100_000})
			if err != nil {
				t.Fatal(err)
			}
			if _, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 7, Holder: "q"}); err != nil {
				t.Fatal(err)
			}
			l.outstanding[7] = 30_000
			if err := st.PutStatement(ctx, Statement{CardID: credit.ID, PeriodEnd: i.now().AddDate(0, 0, -5), ClosingMinor: 25_000, MinimumDueMinor: 10_000, DueDate: i.now().AddDate(0, 0, 15)}); err != nil {
				t.Fatal(err)
			}
			got, err := i.CardsOf(ctx, Credit, 7)
			if err != nil || len(got) != 1 || got[0].ID != credit.ID || got[0].Credit == nil || got[0].Credit.LimitMinor != 100_000 || got[0].Credit.OpenToBuyMinor != 70_000 ||
				got[0].Credit.Bill == nil || *got[0].Credit.Bill != (Bill{25_000, 10_000, "2027-01-09"}) {
				t.Fatalf("%v %+v", err, got)
			}
			if d, err := i.CardsOf(ctx, Debit, 7); err != nil || len(d) != 1 || d[0].ID == credit.ID || d[0].Credit != nil {
				t.Errorf("%v %+v", err, d)
			}
			i.now = func() time.Time { return time.Date(2027, 1, 10, 0, 0, 0, 0, time.UTC) }
			if got, _ := i.CardsOf(ctx, Credit, 7); len(got) != 1 || got[0].Credit.Bill != nil {
				t.Errorf("a bill whose time is over: %+v", got)
			}
		})
	}
}
