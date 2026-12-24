package issuer

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestCardControls(t *testing.T) {
	i, _ := setup(t)
	ctx := context.Background()
	c, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "holder-1"})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := i.SetControls(ctx, c.ID, &Controls{PerTxnMinor: 5_000, DailyMinor: 9_000, BlockedMCCs: []string{"7995", "5812-5814"},
		Channels: map[string]ChannelControl{ChannelATM: {Off: true}, ChannelContactless: {PerTxnMinor: 1_000}}}); err != nil {
		t.Fatal(err)
	}
	pay := func(pan string, amount int64, entry, mcc string) string {
		a, err := i.Authorise(ctx, AuthRequest{PAN: pan, AmountMinor: amount, EntryMode: entry, MCC: mcc, Merchant: "SHOP"})
		if err != nil {
			t.Fatal(err)
		}
		return a.Code
	}
	for _, tc := range []struct {
		name       string
		amount     int64
		entry, mcc string
		want       string
	}{
		{"above the per-purchase limit", 5_001, "051", "5411", ExceedsLimit},
		{"channel off: cash machine", 100, "051", "6011", Restricted},
		{"above the channel's limit", 1_001, "071", "5411", ExceedsLimit},
		{"the same amount by chip", 1_001, "051", "5411", Approved},
		{"within the channel's limit", 1_000, "071", "5411", Approved},
		{"blocked category", 100, "812", "7995", Restricted},
		{"blocked range", 100, "812", "5813", Restricted},
		{"next to the range", 100, "812", "5815", Approved},
		{"category not given", 100, "812", "", Restricted},
		{"online", 5_000, "", "5411", Approved}, // 7 101 today
		{"above the daily limit", 1_900, "", "5411", ExceedsLimit},
		{"up to the daily limit", 1_899, "", "5411", Approved},
		{"nothing left today", 1, "", "5411", ExceedsLimit},
	} {
		if got := pay(c.PANFull, tc.amount, tc.entry, tc.mcc); got != tc.want {
			t.Fatalf("%s: %s, want %s", tc.name, got, tc.want)
		}
	}
	// a card reissued after a loss keeps the limits and what is spent of them, for agents too
	if _, err := i.SetAgentControls(ctx, c.ID, &AgentControls{Off: true}); err != nil {
		t.Fatal(err)
	}
	n, err := i.Renew(ctx, c.ID, RenewRequest{Reason: LostStolen})
	if err != nil {
		t.Fatal(err)
	}
	if got := pay(n.PANFull, 1, "", "5411"); got != ExceedsLimit {
		t.Fatalf("daily limit after the reissue: %s", got)
	}
	i.now = func() time.Time { return time.Now().Add(24 * time.Hour) }
	if got := pay(n.PANFull, 1, "", "5411"); got != Approved {
		t.Fatalf("next day: %s", got)
	}
	if a, _ := i.Authorise(ctx, AuthRequest{PAN: n.PANFull, AmountMinor: 1, MCC: "5411", TokenRequestorType: "08", AgentTransaction: "HUMAN_PRESENT"}); a.Code != Restricted {
		t.Fatalf("agent payments off, after the reissue: %s", a.Code)
	}
	for _, bad := range []*Controls{{PerTxnMinor: -1}, {Channels: map[string]ChannelControl{"fax": {}}}, {BlockedMCCs: []string{"799"}}, {BlockedMCCs: []string{"5814-5812"}}, {BlockedMCCs: []string{"+799"}}} {
		if _, err := i.SetControls(ctx, n.ID, bad); !errors.Is(err, ErrInvalid) {
			t.Fatalf("%+v accepted: %v", bad, err)
		}
	}
	if _, err := i.SetControls(ctx, n.ID, nil); err != nil {
		t.Fatal(err)
	}
	if got := pay(n.PANFull, 6_000, "051", ""); got != Approved {
		t.Fatalf("cleared: %s", got)
	}
}
