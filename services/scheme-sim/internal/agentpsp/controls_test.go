package agentpsp_test

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"errors"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

// The cardholder's controls over their agents: no paying on its own by default (each purchase approved with the
// passkey, pushed to the phone) unless the cardholder approved an autonomous mandate (a buying partner's standing
// mandate for ShopBot), an auto-pay threshold, a per-agent total, a daily cap across agents, pause and revoke.
func TestOwnerControls(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	clock := func() time.Time { return now }
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Now: clock, Risk: &risk{verdict: "NO_ALERT"}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	pu := &pushes{}
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "adm", Keys: agentpsp.NewLocalKeys(), Now: clock,
		Notify: pu.notify, AllowUnsignedCredentials: true})
	agentID, _, _ := p.RegisterAgent("ShopBot")
	other, _, _ := p.RegisterAgent("TravelBot")
	card, err := p.EnrollCard("ch-1", "4375510000000015", "12", "2030")
	if err != nil {
		t.Fatal(err)
	}
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	dev := &device{key: k, id: []byte("passkey-ch-1-000000000000000000")}
	o, _ := p.PasskeyOptions(card.Ref)
	if err := p.PasskeyResult(card.Ref, dev.create(o)); err != nil {
		t.Fatal(err)
	}
	mandate := func(agent string, autonomous bool) *agentpsp.Mandate {
		m, err := p.RequestMandate(agent, agentpsp.MandateRequest{CardholderID: "ch-1", CardRef: card.Ref, Merchant: "Shop", Limit: "500.00", Currency: "INR", Autonomous: autonomous})
		if err != nil {
			t.Fatal(err)
		}
		ao, _ := p.ApprovalOptions(m.ID)
		if m, err = p.Approve(m.ID, dev.get(ao)); err != nil {
			t.Fatal(err)
		}
		return m
	}
	buy := func(agent, mandateID, amount, approvalID string) (*agentpsp.Credential, error) {
		return p.RequestCredential(agent, mandateID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: amount, ApprovalID: approvalID})
	}
	approvalOf := func(err error) *agentpsp.ApprovalError {
		t.Helper()
		var ae *agentpsp.ApprovalError
		if !errors.As(err, &ae) {
			t.Fatalf("want an approval request, got %v", err)
		}
		return ae
	}
	approve := func(id string) {
		t.Helper()
		o, err := p.PurchaseOptions(id)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := p.ApprovePurchase(id, dev.get(o)); err != nil {
			t.Fatalf("approve purchase: %v", err)
		}
	}

	// 1. default (attended mandate): the mandate's own approval covers the first purchase; the next one is asked
	m0 := mandate(agentID, false)
	if m0.PurchaseType != "PURCHASE_HITL" {
		t.Fatalf("default mandate: %s", m0.PurchaseType)
	}
	m := m0
	if _, err := buy(agentID, m.ID, "100.00", ""); err != nil {
		t.Fatalf("first purchase after approval: %v", err)
	}
	pu.got = nil
	ae := approvalOf(func() error { _, err := buy(agentID, m.ID, "40.00", ""); return err }())
	if len(pu.got) != 1 || !strings.Contains(pu.got[0], "Approve ShopBot paying 40.00 INR at Shop") || !strings.Contains(pu.got[0], "/consent/purchase/"+ae.ID) {
		t.Fatalf("push %v", pu.got)
	}
	if again := approvalOf(func() error { _, err := buy(agentID, m.ID, "40.00", ae.ID); return err }()); again.ID != ae.ID {
		t.Fatal("a pending approval was asked again")
	}
	approve(ae.ID)
	if _, err := buy(agentID, m.ID, "400.00", ae.ID); !errors.Is(err, agentpsp.ErrApprovalRequired) {
		t.Fatalf("an approval for 40.00 paid 400.00: %v", err)
	}
	if _, err := buy(agentID, m.ID, "40.00", ae.ID); err != nil {
		t.Fatalf("approved purchase: %v", err)
	}
	if _, err := buy(agentID, m.ID, "40.00", ae.ID); !errors.Is(err, agentpsp.ErrApprovalRequired) {
		t.Fatalf("an approval used twice: %v", err)
	}
	if _, err := buy(agentID, m.ID, "10.00", ""); !errors.Is(err, agentpsp.ErrApprovalRequired) {
		t.Fatalf("after a purchase approval, another purchase went through unasked: %v", err)
	}

	// 2. an autonomous mandate (a partner's standing mandate): the agent buys without asking, again and again
	m = mandate(agentID, true)
	for _, amt := range []string{"10.00", "10.00", "10.00"} {
		if _, err := buy(agentID, m.ID, amt, ""); err != nil {
			t.Fatalf("autonomous mandate: %v", err)
		}
	}
	// an auto-pay threshold of 50.00 (setting one tightens: at once); above it the cardholder is asked
	if _, err := p.SetAgentControls("ch-1", agentID, agentpsp.AgentControls{AutoApproveUpToMinor: 5000}); err != nil {
		t.Fatal(err)
	}
	if _, err := buy(agentID, m.ID, "30.00", ""); err != nil {
		t.Fatalf("under the threshold: %v", err)
	}
	approvalOf(func() error { _, err := buy(agentID, m.ID, "80.00", ""); return err }())
	// tightening applies at once
	if c, err := p.SetAgentControls("ch-1", agentID, agentpsp.AgentControls{AutoApproveUpToMinor: 2000}); err != nil || c.AutoApproveUpToMinor != 2000 {
		t.Fatalf("lowering the threshold: %v %+v", err, c)
	}
	approvalOf(func() error { _, err := buy(agentID, m.ID, "30.00", ""); return err }())

	// raising it back needs the passkey
	confirmControls(t, p, dev, "ch-1", agentID, agentpsp.AgentControls{AutoApproveUpToMinor: 5000})
	approvalOf(func() error { _, err := buy(agentID, m.ID, "60.00", ""); return err }())
	if _, err := buy(agentID, m.ID, "20.00", ""); err != nil {
		t.Fatalf("after raising the threshold: %v", err)
	}

	// 3. a total for this agent (spent so far: 100 + 40 + 3x10 + 30 + 20 = 220.00)
	if _, err := p.SetAgentControls("ch-1", agentID, agentpsp.AgentControls{AutoApproveUpToMinor: 5000, TotalLimitMinor: 23000}); err != nil {
		t.Fatal(err)
	}
	if _, err := buy(agentID, m.ID, "10.00", ""); err != nil {
		t.Fatalf("within the total: %v", err)
	}
	var le *agentpsp.LimitError
	if _, err := buy(agentID, m.ID, "10.00", ""); !errors.As(err, &le) || le.Code != agentpsp.CodeAgentLimit {
		t.Fatalf("over the agent's total: %v", err)
	}
	if _, err := p.SetAgentControls("ch-1", agentID, agentpsp.AgentControls{AutoApproveUpToMinor: 5000, TotalLimitMinor: 50000}); !errors.Is(err, agentpsp.ErrConfirmRequired) {
		t.Fatalf("raising the total without the passkey: %v", err)
	}

	// 4. a daily cap across agents (today: 230.00 by ShopBot); TravelBot pays on its own in its mandate
	m2 := mandate(other, true)
	if _, err := p.SetDailyCap("ch-1", 25000); err != nil {
		t.Fatalf("setting a cap: %v", err)
	}
	if _, err := buy(other, m2.ID, "20.00", ""); err != nil {
		t.Fatalf("within the cap: %v", err)
	}
	if _, err := buy(other, m2.ID, "0.01", ""); !errors.As(err, &le) || le.Code != agentpsp.CodeDailyCap {
		t.Fatalf("over the daily cap: %v", err)
	}
	if _, err := p.SetDailyCap("ch-1", 0); !errors.Is(err, agentpsp.ErrConfirmRequired) {
		t.Fatalf("removing the cap without the passkey: %v", err)
	}
	now = now.Add(24 * time.Hour) // a new day
	if _, err := buy(other, m2.ID, "20.00", ""); err != nil {
		t.Fatalf("the next day: %v", err)
	}

	// 5. pause (at once), resume (passkey), revoke (final; the agent's mandates are cancelled)
	if _, err := p.SetAgentControls("ch-1", other, agentpsp.AgentControls{Status: "PAUSED"}); err != nil {
		t.Fatal(err)
	}
	if _, err := buy(other, m2.ID, "1.00", ""); !errors.Is(err, agentpsp.ErrAgentPaused) {
		t.Fatalf("paused: %v", err)
	}
	confirmControls(t, p, dev, "ch-1", other, agentpsp.AgentControls{})
	if _, err := buy(other, m2.ID, "1.00", ""); err != nil {
		t.Fatalf("resumed: %v", err)
	}
	if _, err := p.SetAgentControls("ch-1", other, agentpsp.AgentControls{Status: "REVOKED"}); err != nil {
		t.Fatal(err)
	}
	if _, err := buy(other, m2.ID, "1.00", ""); !errors.Is(err, agentpsp.ErrAgentRevoked) {
		t.Fatalf("revoked: %v", err)
	}
	if mm, _ := p.Mandate(other, m2.ID); mm.Status != "CANCELLED" {
		t.Fatalf("revoked agent's mandate: %s", mm.Status)
	}
	if _, err := p.SetAgentControls("ch-1", other, agentpsp.AgentControls{}); !errors.Is(err, agentpsp.ErrState) {
		t.Fatalf("revoked agent resumed: %v", err)
	}
}

// A purchase the agent names itself: asked again it is the same credential, and counts once against the mandate.
func TestCredentialReference(t *testing.T) {
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Risk: &risk{verdict: "NO_ALERT"}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "adm", Keys: agentpsp.NewLocalKeys(),
		Notify: (&pushes{}).notify, AllowUnsignedCredentials: true})
	agentID, _, _ := p.RegisterAgent("OfferMate")
	card, err := p.EnrollCard("ch-1", "4375510000000015", "12", "2030")
	if err != nil {
		t.Fatal(err)
	}
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	dev := &device{key: k, id: []byte("passkey-ch-1-000000000000000000")}
	o, _ := p.PasskeyOptions(card.Ref)
	if err := p.PasskeyResult(card.Ref, dev.create(o)); err != nil {
		t.Fatal(err)
	}
	m, err := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "ch-1", CardRef: card.Ref, Merchants: []string{"OfferMate", "Shop"}, Limit: "500.00", Currency: "INR", Autonomous: true})
	if err != nil {
		t.Fatal(err)
	}
	ao, _ := p.ApprovalOptions(m.ID)
	if m, err = p.Approve(m.ID, dev.get(ao)); err != nil {
		t.Fatal(err)
	}
	ask := func(merchant, amount, ref string) (*agentpsp.Credential, error) {
		return p.RequestCredential(agentID, m.ID, agentpsp.CredentialRequest{Merchant: merchant, MerchantID: "HYPERSWITCH", Amount: amount, Channel: "api", Reference: ref})
	}
	first, err := ask("OfferMate", "300.00", "order-1")
	if err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for range 4 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if again, err := ask("OfferMate", "300.00", "order-1"); err != nil || again.Ref != first.Ref || again.Value != first.Value {
				t.Errorf("asked again: %v", err)
			}
		}()
	}
	wg.Wait()
	for _, other := range [][2]string{{"OfferMate", "299.00"}, {"Shop", "300.00"}} {
		if _, err := ask(other[0], other[1], "order-1"); !errors.Is(err, agentpsp.ErrInvalidInput) {
			t.Errorf("order-1 reused for %v: %v", other, err)
		}
	}
	var le *agentpsp.LimitError
	if _, err := ask("OfferMate", "300.00", "order-2"); !errors.As(err, &le) {
		t.Fatalf("300 of 500 is spent: %v", err)
	}
	if err := p.Confirm(agentID, first.Ref, "CANCELLED"); err != nil {
		t.Fatal(err)
	}
	if _, err := ask("OfferMate", "300.00", "order-2"); err != nil {
		t.Fatalf("a cancelled purchase gives its amount back: %v", err)
	}
}
