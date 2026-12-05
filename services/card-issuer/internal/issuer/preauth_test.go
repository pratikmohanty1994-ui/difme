package issuer

import (
	"context"
	"testing"
	"time"
)

// A pre-authorisation holds until completed or lapsed; a zero-amount extension restarts its validity without a new
// hold; completion after the lapse is refused; the lapse sweep releases the funds.
func TestPreAuthExtendCompleteLapse(t *testing.T) {
	i, l := setup(t)
	i.PreAuthValidity = 7 * 24 * time.Hour
	now := time.Now()
	i.now = func() time.Time { return now }
	ctx := context.Background()
	c, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "buyer-1"})
	a, _ := i.Authorise(ctx, AuthRequest{PAN: c.PANFull, AmountMinor: 30_000, CVV2: "123", Merchant: "DIFME", PreAuth: true})
	if a.Code != Approved || !a.PreAuth || a.ValidUntil == nil || !a.ValidUntil.Equal(now.Add(7*24*time.Hour)) || len(l.holds) != 1 {
		t.Fatalf("pre-auth: %+v holds %v", a, l.holds)
	}
	now = now.Add(6 * 24 * time.Hour)
	x, code, err := i.Extend(ctx, a.ID)
	if err != nil || code != Approved || !x.ValidUntil.Equal(now.Add(7*24*time.Hour)) || x.Extensions != 1 || len(l.holds) != 1 || x.AmountMinor != 30_000 {
		t.Fatalf("extension: %v %s %+v holds %v", err, code, x, l.holds)
	}
	now = now.Add(5 * 24 * time.Hour) // past the first validity, within the extended one
	if n, _ := i.ExpirePreAuths(ctx); n != 0 {
		t.Fatal("an extended pre-auth lapsed")
	}
	if done, err := i.Clear(ctx, a.ID, 30_000); err != nil || done.State != "CLEARED" || l.balance[1] != 70_000 || len(l.holds) != 0 {
		t.Fatalf("completion: %v %+v balance %d", err, done, l.balance[1])
	}
	if _, code, _ := i.Extend(ctx, a.ID); code != InvalidTxn {
		t.Fatalf("extending a completed pre-auth: %s", code)
	}

	// lapse: no extension, completion refused, the sweep releases the hold
	b, _ := i.Authorise(ctx, AuthRequest{PAN: c.PANFull, AmountMinor: 10_000, CVV2: "123", Merchant: "DIFME", PreAuth: true})
	now = now.Add(8 * 24 * time.Hour)
	if _, err := i.Clear(ctx, b.ID, 10_000); err == nil {
		t.Fatal("completed after the lapse")
	}
	if _, code, _ := i.Extend(ctx, b.ID); code != InvalidTxn {
		t.Fatalf("extending a lapsed pre-auth: %s", code)
	}
	if n, err := i.ExpirePreAuths(ctx); n != 1 || err != nil || len(l.holds) != 0 {
		t.Fatalf("sweep: %d %v holds %v", n, err, l.holds)
	}
	if got, _ := i.store.Auth(ctx, b.ID); got.State != "EXPIRED" {
		t.Fatal(got.State)
	}

	// a blocked card: the extension is declined (the escrow leg then completes early)
	d, _ := i.Authorise(ctx, AuthRequest{PAN: c.PANFull, AmountMinor: 5_000, CVV2: "123", Merchant: "DIFME", PreAuth: true})
	if _, err := i.SetStatus(ctx, c.ID, "BLOCKED"); err != nil {
		t.Fatal(err)
	}
	if _, code, _ := i.Extend(ctx, d.ID); code != DoNotHonour {
		t.Fatalf("blocked card extension: %s", code)
	}
	if _, err := i.Clear(ctx, d.ID, 5_000); err != nil {
		t.Fatalf("early completion of a live pre-auth on a blocked card: %v", err)
	}
}
