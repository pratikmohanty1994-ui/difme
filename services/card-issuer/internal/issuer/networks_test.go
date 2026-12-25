package issuer

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"
)

// Cards on the second network (ADR-018): numbered in its BIN, digital only, replaced on the same network, and their
// tokens moved there, whatever the state of the other network.
func TestCardsOnAnotherNetwork(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			i := New("437551", newLedger(), expiryHSM{}, st)
			i.now = func() time.Time { return time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC) }
			i.PersoIssuerCert = &IssuerCert{}
			moved := map[string][]string{}
			i.MoveTokens = func(context.Context, string, string, string) error { return errors.New("away") }
			i.Networks = map[string]CardNetwork{"b": {BIN: "935690", MoveTokens: func(_ context.Context, from, to, _ string) error {
				moved["b"] = append(moved["b"], from+">"+to)
				return nil
			}}}
			if _, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p", Network: "c"}); !errors.Is(err, ErrInvalid) {
				t.Fatalf("an unknown network: %v", err)
			}
			a, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p"})
			b, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p", Network: "b"})
			if err != nil || !strings.HasPrefix(b.PANFull, "935690") || !strings.HasPrefix(a.PANFull, "437551") || b.PANFull != luhn(b.PANFull[:15]) {
				t.Fatalf("%v %+v", err, b)
			}
			if ids, _ := i.PersoDue(ctx); len(ids) != 1 || ids[0] != a.ID {
				t.Fatalf("bureau list: %v", ids)
			}
			if _, err := i.Perso(ctx, []string{b.ID}); !errors.Is(err, ErrInvalid) {
				t.Fatalf("a digital card in a bureau file: %v", err)
			}
			if x, _ := i.Authorise(ctx, AuthRequest{PAN: b.PANFull, AmountMinor: 100, CVV2: b.CVV2}); x.Code != Approved {
				t.Fatalf("payment: %+v", x)
			}
			for cavv, want := range map[CAVV]string{{CAVV: "675", UPN: "1234", AuthRC: "1", SFARC: "01"}: Approved, {CAVV: "674", UPN: "1234", AuthRC: "1", SFARC: "01"}: DoNotHonour,
				{CAVV: "675", UPN: "1234", AuthRC: "7", SFARC: "00"}: DoNotHonour} {
				if x, _ := i.Authorise(ctx, AuthRequest{PAN: b.PANFull, AmountMinor: 100, CAVV: &cavv}); x.Code != want {
					t.Errorf("3-D Secure %+v: %s, want %s", cavv, x.Code, want)
				}
			}
			if _, err := i.Renew(ctx, a.ID, RenewRequest{Reason: LostStolen}); err != nil {
				t.Fatal(err)
			}
			next, err := i.Renew(ctx, b.ID, RenewRequest{Reason: LostStolen})
			if err != nil || !strings.HasPrefix(next.PANFull, "935690") || next.Network != "b" || next.BureauDue {
				t.Fatalf("replacement: %v %+v", err, next)
			}
			if err := i.SyncTokens(ctx); err == nil {
				t.Fatal("no word of the network that is away")
			}
			if len(moved["b"]) != 1 || moved["b"][0] != b.PANFull+">"+next.PANFull {
				t.Fatalf("moves on the second network: %v", moved)
			}
		})
	}
}

func TestParseNetworks(t *testing.T) {
	n, err := ParseNetworks(" b=935690=http://net-b:8093 ;")
	if err != nil || len(n) != 1 || n["b"].BIN != "935690" || n["b"].MoveTokens == nil {
		t.Fatalf("%v %+v", err, n)
	}
	for _, bad := range []string{"b", "b=9356=http://x", "b=935690=ftp://x", "=935690=http://x", "b=93569x=http://x"} {
		if _, err := ParseNetworks(bad); err == nil {
			t.Errorf("%q taken", bad)
		}
	}
}
