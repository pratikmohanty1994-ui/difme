package agentpsp_test

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"errors"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

// RBI's e-mandate rules on an INR mandate: AFA (passkey) at registration covers the first purchase; afterwards an
// autonomous agent pays without the cardholder only a debit announced 24 hours ahead, not opted out, within INR 15,000
// (INR 1,00,000 for the listed categories); everything else asks the cardholder's passkey.
func TestRBIEMandate(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	clock := func() time.Time { return now }
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Now: clock, Risk: &risk{verdict: "NO_ALERT"}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	pu := &pushes{}
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "adm", Keys: agentpsp.NewLocalKeys(), Now: clock,
		Notify: pu.notify, AllowUnsignedCredentials: true, RBIEMandate: true})
	agentID, _, _ := p.RegisterAgent("BillBot")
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
	mandate := func(category string) *agentpsp.Mandate {
		m, err := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "ch-1", CardRef: card.Ref, Merchant: "Insurer", Limit: "500000.00", Currency: "INR",
			Autonomous: true, Category: category, ValidDays: 30, MaxPurchases: 10})
		if err != nil {
			t.Fatal(err)
		}
		ao, _ := p.ApprovalOptions(m.ID)
		if m, err = p.Approve(m.ID, dev.get(ao)); err != nil {
			t.Fatal(err)
		}
		return m
	}
	buy := func(m *agentpsp.Mandate, amount, debit string) error {
		_, err := p.RequestCredential(agentID, m.ID, agentpsp.CredentialRequest{Merchant: "Insurer", Amount: amount, DebitID: debit})
		return err
	}
	needsAFA := func(err error, what string) {
		t.Helper()
		var ae *agentpsp.ApprovalError
		if !errors.As(err, &ae) {
			t.Fatalf("%s: want the cardholder's passkey, got %v", what, err)
		}
	}

	m := mandate("")
	if err := buy(m, "100.00", ""); err != nil {
		t.Fatalf("first purchase, covered by the AFA at registration: %v", err)
	}
	needsAFA(buy(m, "100.00", ""), "an unannounced autonomous purchase")

	if _, err := p.ScheduleDebit(agentID, m.ID, "Insurer", "100.00", now.Add(23*time.Hour)); !errors.Is(err, agentpsp.ErrInvalidInput) {
		t.Fatalf("a notice under 24 hours: %v", err)
	}
	pu.got = nil
	d, err := p.ScheduleDebit(agentID, m.ID, "Insurer", "10000.00", now.Add(25*time.Hour))
	if err != nil || len(pu.got) != 1 || !strings.Contains(pu.got[0], "10000.00 INR to Insurer") || !strings.Contains(pu.got[0], m.ID) ||
		!strings.Contains(pu.got[0], "/consent/debit/"+d.ID) {
		t.Fatalf("pre-debit notice: %v %v", err, pu.got)
	}
	needsAFA(buy(m, "10000.00", d.ID), "an announced debit before its time")
	now = now.Add(25 * time.Hour)
	needsAFA(buy(m, "10000.01", d.ID), "more than announced")
	if err := buy(m, "10000.00", d.ID); err != nil {
		t.Fatalf("the announced debit, due, within INR 15,000: %v", err)
	}
	needsAFA(buy(m, "10000.00", d.ID), "the same debit twice")

	// opted out
	d2, _ := p.ScheduleDebit(agentID, m.ID, "Insurer", "50.00", now.Add(25*time.Hour))
	if got, _ := p.OptOut(d2.ID); got.Status != "OPTED_OUT" {
		t.Fatal(got.Status)
	}
	now = now.Add(25 * time.Hour)
	needsAFA(buy(m, "50.00", d2.ID), "a debit the cardholder opted out of")

	// above INR 15,000: AFA even when announced; an insurance mandate may go to INR 1,00,000
	d3, _ := p.ScheduleDebit(agentID, m.ID, "Insurer", "20000.00", now.Add(25*time.Hour))
	ins := mandate("insurance")
	d4, _ := p.ScheduleDebit(agentID, ins.ID, "Insurer", "90000.00", now.Add(25*time.Hour))
	now = now.Add(25 * time.Hour)
	needsAFA(buy(m, "20000.00", d3.ID), "INR 20,000 on a general mandate")
	if err := buy(ins, "90000.00", d4.ID); err != nil {
		t.Fatalf("INR 90,000 insurance premium, announced: %v", err)
	}
}
