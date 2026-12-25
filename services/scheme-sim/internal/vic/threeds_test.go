package vic_test

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

// 3-D Secure on an agent's token: the network gives the directory server the card, and vouches for a purchase only when
// an unused credential was issued for exactly that shop and amount under a live mandate, once per credential.
func TestThreeDSecureOnAnAgentsToken(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4375510000000015", "cons-1")
	code, first := w.instruction(tok, a, map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"},
		"effectiveUntilTime": epoch(w.now.Add(6 * 24 * time.Hour))}, txn("t1", "DIFME shop", "40.00"))
	if code != 200 {
		t.Fatalf("instruction: %d %v", code, first)
	}
	id := first["instructionId"].(string)
	token, crypto := cred(first)
	ask := func(trans, shop, currency string, amount int64) vic.AgentMandate {
		t.Helper()
		r, err := w.svc.Authentication(vic.AuthenticationQuery{Token: token, Expiry: "3012", MerchantName: shop, MerchantID: "HYPERSWITCH",
			AmountMinor: amount, Currency: currency, TransID: trans})
		if err != nil || r.PAN != "4375510000000015" || r.Expiry != "3012" {
			t.Fatalf("the card behind the token: %v %+v", err, r)
		}
		return r.Agent
	}
	more := func(ref string) string {
		t.Helper()
		out := w.ok("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
			"transactionData": txn(ref, "DIFME shop", "40.00"), "clientReferenceId": "ref-" + ref})
		_, c := cred(out)
		return c
	}
	for why, m := range map[string]vic.AgentMandate{"another shop": ask("a", "Other shop", "356", 4000), "more": ask("b", "DIFME shop", "356", 4001),
		"less": ask("c", "DIFME shop", "356", 3999), "another currency": ask("d", "DIFME shop", "840", 4000), "no transaction id": ask("", "DIFME shop", "356", 4000)} {
		if m.Covered || m.Reason == "" {
			t.Errorf("%s: %+v", why, m)
		}
	}
	m := ask("3ds-1", "difme shop ", "356", 4000)
	if !m.Covered || m.InstructionID != id || m.AgentID != agent || m.Transaction != "HUMAN_NOT_PRESENT" || m.ApprovedAt != w.now.Unix() || !m.NewMerchant {
		t.Fatalf("a purchase inside the mandate: %+v", m)
	}
	if m := ask("3ds-2", "DIFME shop", "356", 4000); m.Covered || !strings.Contains(m.Reason, "already") {
		t.Fatalf("one credential vouched twice: %+v", m)
	}
	// vouching does not spend the credential: the shop's charge does
	if _, err := w.svc.Authorize(token, crypto, "DIFME shop", "HYPERSWITCH", 4000); err != nil {
		t.Fatalf("the charge after 3-D Secure: %v", err)
	}
	c2 := more("t2")
	// another seller behind the same processor has the same merchant id: its name tells them apart
	if _, err := w.svc.Authorize(token, c2, "DIFME marketplace", "HYPERSWITCH", 4000); err == nil {
		t.Fatal("a credential for one seller paid another")
	}
	if _, err := w.svc.Authorize(token, c2, "DIFME shop", "HYPERSWITCH", 4000); err != nil {
		t.Fatal(err)
	}
	if m := ask("3ds-3", "DIFME shop", "356", 4000); m.Covered {
		t.Fatalf("a spent credential vouched: %+v", m)
	}
	// a suspended agent, then an expired credential
	more("t3")
	w.ok("PUT", "/vars/v1/agents/"+agent+"/status", map[string]string{"status": "PAUSED", "reason": "test"})
	if m := ask("3ds-4", "DIFME shop", "356", 4000); m.Covered {
		t.Fatalf("a paused agent's purchase: %+v", m)
	}
	w.ok("PUT", "/vars/v1/agents/"+agent+"/status", map[string]string{"status": "ACTIVE"})
	w.now = w.now.Add(8 * 24 * time.Hour)
	if m := ask("3ds-5", "DIFME shop", "356", 4000); m.Covered {
		t.Fatalf("after the mandate's end: %+v", m)
	}
	for _, q := range []vic.AuthenticationQuery{{Token: "4895370000000000"}, {Token: "4375510000000015"}, {Token: token, Expiry: "2901"}} {
		if _, err := w.svc.Authentication(q); !errors.Is(err, vic.ErrNotAgentToken) {
			t.Errorf("%+v: %v", q, err)
		}
	}
	// the general listener never serves it; the directory server's does
	if code, _ := w.call("POST", "/3ds/tokens", map[string]any{"token": token}); code != 404 {
		t.Fatalf("a card number on the network's general listener: %d", code)
	}
	d := httptest.NewServer(w.svc.DirectoryHandler())
	defer d.Close()
	r, err := http.Post(d.URL+"/3ds/tokens", "application/json", strings.NewReader(`{"token":"`+token+`"}`))
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	var ans vic.AuthenticationAnswer
	if err := json.NewDecoder(r.Body).Decode(&ans); err != nil || r.StatusCode != 200 || ans.PAN != "4375510000000015" || ans.Agent.Covered {
		t.Fatalf("%d %v %+v", r.StatusCode, err, ans)
	}
}

// The bank replaces the card behind an agent's token: the consumer's token, passkey, instruction and payment account
// reference stay, the issuer is asked about the new card, and what they are shown is the new card.
func TestAnAgentsTokenFollowsAReplacedCard(t *testing.T) {
	const old, next = "4375510000000015", "4375510000000023"
	w := newWorld(t)
	tok, a := w.enrolled(old, "cons-1")
	code, first := w.instruction(tok, a, map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"},
		"effectiveUntilTime": epoch(w.now.Add(6 * 24 * time.Hour))}, txn("t1", "DIFME shop", "40.00"))
	if code != 200 {
		t.Fatalf("instruction: %d %v", code, first)
	}
	token, crypto := cred(first)
	par := first["payload"].(map[string]any)["paymentAccountReference"]
	for range 2 { // asking again changes nothing
		if n := w.svc.ReplaceCard(old, next, "3511"); n != 1 {
			t.Fatalf("%d enrollments", n)
		}
	}
	if n := w.svc.ReplaceCard("4375510000000999", "4375510000000007", "3511"); n != 0 {
		t.Fatalf("somebody else's card: %d enrollments", n)
	}
	// the credential given out before still carries the old expiry; one given out from now on the new
	for _, exp := range []string{"3012", "3511"} {
		r, err := w.svc.Authentication(vic.AuthenticationQuery{Token: token, Expiry: exp, MerchantName: "DIFME shop", MerchantID: "HYPERSWITCH",
			AmountMinor: 4000, Currency: "356", TransID: "3ds-" + exp})
		if err != nil || r.PAN != next || r.Expiry != "3511" {
			t.Fatalf("expiry %s: %v, card ...%s valid to %s", exp, err, r.PAN[max(0, len(r.PAN)-4):], r.Expiry)
		}
	}
	if _, err := w.svc.Authorize(token, crypto, "DIFME shop", "HYPERSWITCH", 4000); err != nil {
		t.Fatalf("the charge: %v", err)
	}
	out := w.ok("POST", "/vacp/v2/instructions/"+first["instructionId"].(string)+"/credentials", map[string]any{"client": w.client("credential-request"),
		"tokenId": w.tok, "transactionData": txn("t2", "DIFME shop", "40.00"), "clientReferenceId": "ref-t2"})
	pl := out["payload"].(map[string]any)
	if tk, _ := cred(out); tk != token || pl["paymentAccountReference"] != par || pl["panLastFour"] != "0023" || pl["token"].(map[string]any)["tokenExpirationYear"] != "2035" {
		t.Fatalf("the next credential: %v (PAR was %v)", pl, par)
	}
}
