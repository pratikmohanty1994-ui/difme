package agentpsp_test

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"errors"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

// A buying partner's standing mandate for its own agent, like an intent mandate: a list of merchants, one limit across
// them, no delivery address (the agent gives the shopper's address to the merchant at each purchase). On the network
// it is one VIC mandate per merchant, so a merchant outside the list is refused by the PSP and by the network alike.
func TestMerchantList(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	clock := func() time.Time { return now }
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Now: clock, Risk: &risk{verdict: "NO_ALERT"}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "adm", Keys: agentpsp.NewLocalKeys(), Now: clock,
		Notify: (&pushes{}).notify, AllowUnsignedCredentials: true})
	agentID, _, _ := p.RegisterAgent("Partner buying agent")
	card, err := p.EnrollCard("partner-1", "4375510000000015", "12", "2030")
	if err != nil {
		t.Fatal(err)
	}
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	dev := &device{key: k, id: []byte("passkey-partner-1-0000000000000")}
	o, _ := p.PasskeyOptions(card.Ref)
	if err := p.PasskeyResult(card.Ref, dev.create(o)); err != nil {
		t.Fatal(err)
	}

	if _, err := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "partner-1", CardRef: card.Ref, Limit: "500.00", Currency: "INR"}); !errors.Is(err, agentpsp.ErrInvalidInput) {
		t.Fatalf("a mandate without merchants: %v", err)
	}
	m, err := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "partner-1", CardRef: card.Ref, Merchants: []string{"Shop A", " shop a", "Shop B"},
		Description: "orders for DIFME shoppers", Limit: "500.00", Currency: "INR", ValidDays: 30, Autonomous: true})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "partner-1", CardRef: card.Ref, Merchant: "Shop A, Shop B", Limit: "500.00", Currency: "INR"}); !errors.Is(err, agentpsp.ErrInvalidInput) {
		t.Fatalf("a comma in a merchant's name: %v", err)
	}
	if len(m.Merchants) != 2 || m.Merchant != "Shop A, Shop B" {
		t.Fatalf("merchants %q (%s)", m.Merchants, m.Merchant)
	}
	ao, _ := p.ApprovalOptions(m.ID)
	if m, err = p.Approve(m.ID, dev.get(ao)); err != nil {
		t.Fatal(err)
	}
	buy := func(merchant, amount string) (*agentpsp.Credential, error) {
		return p.RequestCredential(agentID, m.ID, agentpsp.CredentialRequest{Merchant: merchant, Amount: amount})
	}
	if _, err := buy("Shop A", "200.00"); err != nil {
		t.Fatalf("Shop A: %v", err)
	}
	if _, err := buy("shop b", "250.00"); err != nil {
		t.Fatalf("Shop B (case-insensitive): %v", err)
	}
	if _, err := buy("Shop C", "10.00"); !errors.Is(err, agentpsp.ErrMerchant) {
		t.Fatalf("a merchant outside the list: %v", err)
	}
	var le *agentpsp.LimitError
	if _, err := buy("Shop A", "60.00"); !errors.As(err, &le) || le.Code != agentpsp.CodeMandateLimit || le.Used != 45000 {
		t.Fatalf("the limit across merchants: %v", err)
	}
	if _, err := buy("Shop B", "50.00"); err != nil {
		t.Fatalf("what is left of the limit: %v", err)
	}

	// a standing mandate keeps buying after APPROVED confirmations (each charged purchase is confirmed), up to its
	// the PSP counts maxPurchases and tells the network with the last one that the mandate is COMPLETED
	m2, err := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "partner-1", CardRef: card.Ref, Merchants: []string{"Shop A"},
		Limit: "1000.00", Currency: "INR", ValidDays: 30, Autonomous: true, MaxPurchases: 2})
	if err != nil || m2.MaxPurchases != 2 {
		t.Fatalf("mandate with maxPurchases: %v", err)
	}
	ao, _ = p.ApprovalOptions(m2.ID)
	if _, err = p.Approve(m2.ID, dev.get(ao)); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		c, err := p.RequestCredential(agentID, m2.ID, agentpsp.CredentialRequest{Merchant: "Shop A", Amount: "10.00"})
		if err != nil {
			t.Fatalf("standing purchase %d: %v", i+1, err)
		}
		if err := p.Confirm(agentID, c.Ref, "APPROVED"); err != nil {
			t.Fatalf("confirm %d: %v", i+1, err)
		}
		if err := p.Confirm(agentID, c.Ref, "APPROVED"); err != nil {
			t.Fatalf("the same outcome again: %v", err)
		}
		if err := p.Confirm(agentID, c.Ref, "CANCELLED"); !errors.Is(err, agentpsp.ErrState) {
			t.Fatalf("another outcome after a final one: %v", err)
		}
	}
	if _, err := p.RequestCredential(agentID, m2.ID, agentpsp.CredentialRequest{Merchant: "Shop A", Amount: "10.00"}); err == nil {
		t.Fatal("a purchase past the mandate's maxPurchases")
	}
	if m, _ := p.Mandate(agentID, m.ID); m.MaxPurchases != agentpsp.DefaultMaxPurchases {
		t.Fatalf("default maxPurchases %d", m.MaxPurchases)
	}
}
