package issuer

import (
	"context"
	"testing"
	"time"
)

// The cardholder's agent controls (ADR-030) apply only to agent-initiated payments (token requestor type 08).
func TestAgentControls(t *testing.T) {
	i, _ := setup(t)
	ctx := context.Background()
	c, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "partner-1"})
	if err != nil {
		t.Fatal(err)
	}
	agent := func(amount int64, merchant, txn string) string {
		a, _ := i.Authorise(ctx, AuthRequest{PAN: c.PANFull, AmountMinor: amount, Merchant: merchant, TokenRequestorType: "08", AgentTransaction: txn})
		return a.Code
	}
	if got := agent(1_000, "SHOP", "HUMAN_NOT_PRESENT"); got != Approved {
		t.Fatalf("no controls: %s", got)
	}
	if _, err := i.SetAgentControls(ctx, c.ID, &AgentControls{PerTxnMinor: 5_000, DailyMinor: 8_000, Merchants: []string{"SHOP"}}); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		amount   int64
		merchant string
		want     string
	}{
		{6_000, "SHOP", Restricted},  // above the per-purchase cap
		{4_000, "OTHER", Restricted}, // merchant not allowed
		{4_000, "SHOP", Approved},
		{4_000, "SHOP", Approved}, // 8 000 today
		{100, "SHOP", Restricted}, // above the daily cap
	} {
		if got := agent(tc.amount, tc.merchant, "HUMAN_NOT_PRESENT"); got != tc.want {
			t.Fatalf("%d at %s: %s, want %s", tc.amount, tc.merchant, got, tc.want)
		}
	}
	// the cardholder's own payments are not agent payments
	if a, _ := i.Authorise(ctx, AuthRequest{PAN: c.PANFull, AmountMinor: 6_000, Merchant: "OTHER"}); a.Code != Approved {
		t.Fatalf("cardholder payment under agent controls: %s", a.Code)
	}
	// next day the daily cap starts again; attended-only refuses unattended purchases
	i.now = func() time.Time { return time.Now().Add(24 * time.Hour) }
	if _, err := i.SetAgentControls(ctx, c.ID, &AgentControls{AttendedOnly: true}); err != nil {
		t.Fatal(err)
	}
	if got := agent(100, "SHOP", "HUMAN_NOT_PRESENT"); got != Restricted {
		t.Fatalf("attended only, unattended purchase: %s", got)
	}
	if got := agent(100, "SHOP", "HUMAN_PRESENT"); got != Approved {
		t.Fatalf("attended only, attended purchase: %s", got)
	}
	if _, err := i.SetAgentControls(ctx, c.ID, &AgentControls{Off: true}); err != nil {
		t.Fatal(err)
	}
	if got := agent(100, "SHOP", "HUMAN_PRESENT"); got != Restricted {
		t.Fatalf("agents off: %s", got)
	}
}

// The network's agent fields are kept on the authorisation (ADR-030): servicing and disputes read who asked and for
// which order.
func TestAgentContextIsKeptOnTheAuthorisation(t *testing.T) {
	i, _ := setup(t)
	ctx := context.Background()
	c, err := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "partner-1"})
	if err != nil {
		t.Fatal(err)
	}
	a, err := i.Authorise(ctx, AuthRequest{PAN: c.PANFull, AmountMinor: 1_000, Merchant: "SHOP", TokenRequestorType: "08", AgentTransaction: "MACHINE",
		OrderIntent: "reports", TokenRequestorID: "40010075001", AgentProviderID: "Acme Agents", AgentID: "agent-7", OrderID: "ord-1", InstructionID: "vin_1"})
	if err != nil || a.Code != Approved {
		t.Fatalf("%v %s", err, a.Code)
	}
	got, err := i.store.Auth(ctx, a.ID)
	if err != nil || got.Agent == nil {
		t.Fatalf("no agent context: %v", err)
	}
	want := AgentContext{Transaction: "MACHINE", Intent: "reports", RequestorID: "40010075001", ProviderID: "Acme Agents", AgentID: "agent-7", OrderID: "ord-1", InstructionID: "vin_1"}
	if *got.Agent != want {
		t.Fatalf("%+v", *got.Agent)
	}
	plain, _ := i.Authorise(ctx, AuthRequest{PAN: c.PANFull, AmountMinor: 1_000, Merchant: "SHOP"})
	if plain.Agent != nil {
		t.Fatal("a card payment carries no agent context")
	}
}
