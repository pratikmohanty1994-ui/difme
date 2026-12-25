package issuer

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestBureau(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			i := New("437551", newLedger(), expiryHSM{}, st)
			now := time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC)
			i.now = func() time.Time { return now }
			i.PersoIssuerCert = &IssuerCert{}
			issue := func() string {
				now = now.Add(time.Second)
				c, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p"})
				if err != nil {
					t.Fatal(err)
				}
				return c.ID
			}
			order := func(want ...string) PersoOrder {
				t.Helper()
				o, err := i.OrderCards(ctx, 10)
				if err != nil || strings.Join(o.CardIDs, " ") != strings.Join(want, " ") || (len(want) > 0) != (o.File != "" && o.Order != "") {
					t.Fatalf("order: %v %v, want %v", err, o.CardIDs, want)
				}
				return o
			}
			say := func(id, order, state string, ok bool) {
				t.Helper()
				if _, err := i.ReportCard(ctx, id, order, state, "why"); (err == nil) != ok || (!ok && !errors.Is(err, ErrInvalid)) {
					t.Fatalf("%s %s: %v", id, state, err)
				}
			}
			open := func(want ...string) {
				t.Helper()
				u, err := i.Undelivered(ctx)
				got := []string{}
				for _, c := range u {
					got = append(got, c.ID+":"+c.Delivery.State)
					if strings.Trim(c.MaskedPAN, "0123456789") == "" {
						t.Fatal("card number in clear")
					}
				}
				if err != nil || strings.Join(got, " ") != strings.Join(want, " ") {
					t.Fatalf("undelivered: %v %v, want %v", err, got, want)
				}
			}
			a, b, c := issue(), issue(), issue()
			o := order(a, b, c)
			order() // with the bureau now
			open()
			say(a, "ord-other", Made, false)
			say(a, o.Order, Posted, false) // not made yet
			say(a, o.Order, "LOST", false)
			say(a, o.Order, Made, true)
			say(a, o.Order, Made, true)
			say(a, o.Order, Posted, true)
			say(a, o.Order, Rejected, false)
			say(b, o.Order, Rejected, true)
			open(b + ":REJECTED")
			now = now.Add(time.Hour)
			say(a, o.Order, Returned, true)
			open(b+":REJECTED", a+":RETURNED")

			now = now.Add(25 * time.Hour) // no word of c: made again under a new order
			o2 := order(c)
			say(c, o.Order, Made, false)
			say(c, o2.Order, Made, true)
			now = now.Add(25 * time.Hour) // made, never posted
			open(b+":REJECTED", a+":RETURNED", c+":MADE")

			// replaced: off the operators' list, back on the bureau's; what the old order did no longer counts
			if _, err := i.Renew(ctx, a, RenewRequest{Reason: Replacement}); err != nil {
				t.Fatal(err)
			}
			say(a, o.Order, Returned, false)
			if _, err := i.SetStatus(ctx, b, "BLOCKED"); err != nil {
				t.Fatal(err)
			}
			open(c + ":MADE")
			order(a)
			if _, err := i.ReportCard(ctx, "card-0", o.Order, Made, ""); !errors.Is(err, ErrNotFound) {
				t.Fatal(err)
			}
		})
	}
}

// renewingHSM renews the card while its file is being made.
type renewingHSM struct {
	expiryHSM
	during func()
}

func (h renewingHSM) PersoBatch(ctx context.Context, bin string, cards []string, ic IssuerCert) (string, error) {
	h.during()
	return h.expiryHSM.PersoBatch(ctx, bin, cards, ic)
}

func TestCardRenewedWhileItsFileIsMade(t *testing.T) {
	ctx := context.Background()
	h := &renewingHSM{during: func() {}}
	i := New("437551", newLedger(), h, NewMemStore())
	now := time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC)
	i.now = func() time.Time { return now }
	i.PersoIssuerCert = &IssuerCert{}
	c, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p"})
	if err != nil {
		t.Fatal(err)
	}
	h.during = func() {
		h.during = func() {}
		now = now.AddDate(0, 2, 0)
		if _, err := i.Renew(ctx, c.ID, RenewRequest{Reason: Replacement}); err != nil {
			t.Fatal(err)
		}
	}
	for want := 1; want >= 0; want-- { // still due after the first file, not after the second
		if _, err := i.OrderCards(ctx, 1); err != nil {
			t.Fatal(err)
		}
		if ids, _ := i.PersoDue(ctx); len(ids) != want {
			t.Fatalf("due: %v, want %d", ids, want)
		}
	}
}

func TestBureauAPI(t *testing.T) {
	i, _ := setup(t)
	i.PersoIssuerCert = &IssuerCert{}
	c, _ := i.Issue(context.Background(), IssueRequest{Product: Debit, Account: 1, Holder: "p"})
	h := Handler(i)
	do := func(method, path, body string) (int, string) {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(method, path, strings.NewReader(body)))
		return w.Code, w.Body.String()
	}
	if code, _ := do("POST", "/v1/perso/orders", `{"max":0}`); code != http.StatusBadRequest {
		t.Fatal(code)
	}
	code, body := do("POST", "/v1/perso/orders", `{"max":5}`)
	if code != 200 || !strings.Contains(body, c.ID) {
		t.Fatalf("%d %s", code, body)
	}
	card, _ := i.store.Card(context.Background(), c.ID)
	for _, state := range []string{Made, Posted, Returned} {
		if code, body := do("PUT", "/v1/perso/cards/"+c.ID, `{"order":"`+card.Delivery.Order+`","state":"`+state+`","reason":"gone away"}`); code != 200 {
			t.Fatalf("%d %s", code, body)
		}
	}
	if code, body := do("GET", "/v1/cards/undelivered", ""); code != 200 || !strings.Contains(body, `"reason":"gone away"`) || strings.Contains(body, c.PANFull) {
		t.Fatalf("%d %s", code, body)
	}
}
