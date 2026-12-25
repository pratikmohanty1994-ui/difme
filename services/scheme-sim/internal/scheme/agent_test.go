package scheme

import (
	"errors"
	"testing"
)

// fakeVIC binds one cryptogram to an instruction: merchant MERCHANT02, at most 30 000 minor units, once.
type fakeVIC struct {
	crypto string
	used   bool
	code   bool // the credential is a one-time code (Verified: no cryptogram for the token vault)
}

func (f *fakeVIC) AgentAuthorize(_, cryptogram, _, merchantID string, amount int64) (AgentInfo, bool, error) {
	if cryptogram != f.crypto {
		return AgentInfo{}, false, nil
	}
	switch {
	case f.used:
		return AgentInfo{}, true, errors.New("already used")
	case merchantID != "MERCHANT02" || amount > 30_000:
		return AgentInfo{}, true, errors.New("outside the instruction")
	}
	f.used = true
	return AgentInfo{Requestor: "AGENTPSP01", InstructionID: "vin_test", Transaction: "HUMAN_NOT_PRESENT", Intent: "running shoes at Nike", Verified: f.code,
		AgentID: "agent-7", Provider: "Acme Agents", OrderID: "ord-1"}, true, nil
}

// An agent credential is the agent PSP's token (requestor AGENTPSP01) presented by a merchant under its own id: the
// scheme lets the instruction decide, detokenises under the PSP's requestor and marks the payment agent-initiated.
func TestAgentCredentialIsAuthorisedByItsInstruction(t *testing.T) {
	n := newNet(t)
	tok, _ := n.Tokens.Provision("4375510000000001", "AGENTPSP01")
	cg, _ := n.Tokens.Cryptogram(tok.Number, "AGENTPSP01", 25_000)
	n.VIC = &fakeVIC{crypto: cg}
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT09", 25_000, cg)); code == Approved {
		t.Fatal("approved at a merchant outside the instruction")
	}
	n.VIC = &fakeVIC{crypto: cg}
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT02", 40_000, cg)); code == Approved {
		t.Fatal("approved above the instruction's amount")
	}
	n.VIC = &fakeVIC{crypto: cg}
	code, pan := send(t, n, authReq(t, tok.Number, "MERCHANT02", 25_000, cg))
	if code != Approved || pan != tok.Number {
		t.Fatalf("agent credential at its merchant: %s", code)
	}
	if l := n.Transactions(1); len(l) == 0 || l[0].Agent != "VIC vin_test" {
		t.Fatalf("not marked agent-initiated: %+v", l)
	}
	// without an instruction binding, the merchant can't use the PSP's token (requestor domain)
	cg2, _ := n.Tokens.Cryptogram(tok.Number, "AGENTPSP01", 1000)
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT02", 1000, cg2)); code == Approved {
		t.Fatal("a plain token cryptogram crossed the requestor domain")
	}
}

// The issuer host is told the payment is agent-initiated: token requestor type 08, human not present, the intent.
func TestIssuerSeesTheAgentTransaction(t *testing.T) {
	n := New()
	f := &fakeIssuer{code: Approved}
	n.Issuer = f
	tok, _ := n.Tokens.Provision("5299990000000017", "AGENTPSP01")
	cg, _ := n.Tokens.Cryptogram(tok.Number, "AGENTPSP01", 25_000)
	n.VIC = &fakeVIC{crypto: cg}
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT02", 25_000, cg)); code != Approved {
		t.Fatalf("agent payment via the issuer: %s", code)
	}
	if len(f.got) != 1 || !f.got[0].NetworkToken || f.got[0].TokenRequestorType != TokenRequestorAIAgent || f.got[0].AgentTransaction != "HUMAN_NOT_PRESENT" ||
		f.got[0].OrderIntent != "running shoes at Nike" || f.got[0].PAN != "5299990000000017" || f.got[0].TokenRequestorID != "AGENTPSP01" ||
		f.got[0].AgentID != "agent-7" || f.got[0].AgentProviderID != "Acme Agents" || f.got[0].OrderID != "ord-1" || f.got[0].InstructionID != "vin_test" {
		t.Fatalf("issuer request %+v", f.got)
	}
}

// The browser channel: the merchant's card form sends the agent PSP's token number with a one-time code in the CVV2
// position. The VIC role proves the code, so the token vault checks status and requestor only (no TAVV).
func TestOneTimeCodeTakesThePlaceOfTheCryptogram(t *testing.T) {
	n := newNet(t)
	tok, _ := n.Tokens.Provision("4375510000000001", "AGENTPSP01")
	n.VIC = &fakeVIC{crypto: "CVV2:417", code: true}
	code, pan := send(t, n, authReq(t, tok.Number, "MERCHANT02", 25_000, "CVV2:417"))
	if code != Approved || pan != tok.Number {
		t.Fatalf("one-time code at its merchant: %s", code)
	}
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT02", 25_000, "CVV2:417")); code == Approved {
		t.Fatal("a one-time code was accepted twice")
	}
	// a code the VIC role does not know falls to the token vault, which wants a cryptogram: declined
	n.VIC = &fakeVIC{crypto: "CVV2:417", code: true}
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT02", 25_000, "CVV2:999")); code == Approved {
		t.Fatal("an unknown code was approved")
	}
	// a suspended token stays declined even with a good code
	_ = n.Tokens.SetStatus(tok.Number, "SUSPENDED")
	n.VIC = &fakeVIC{crypto: "CVV2:418", code: true}
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT02", 25_000, "CVV2:418")); code == Approved {
		t.Fatal("approved on a suspended token")
	}
}

// The issuer gets the card number and the agent fields, never the one-time code (it is not the card's CVV2).
func TestIssuerNeverSeesTheOneTimeCode(t *testing.T) {
	n := New()
	f := &fakeIssuer{code: Approved}
	n.Issuer = f
	tok, _ := n.Tokens.Provision("5299990000000017", "AGENTPSP01")
	n.VIC = &fakeVIC{crypto: "CVV2:417", code: true}
	if code, _ := send(t, n, authReq(t, tok.Number, "MERCHANT02", 25_000, "CVV2:417")); code != Approved {
		t.Fatalf("one-time code via the issuer: %s", code)
	}
	if len(f.got) != 1 || f.got[0].CVV2 != "" || f.got[0].PAN != "5299990000000017" || f.got[0].TokenRequestorType != TokenRequestorAIAgent {
		t.Fatalf("issuer request %+v", f.got)
	}
}

// A token payment presents the token's expiry (field 14): the issuer must not see it as the card's.
func TestTokenExpiryIsNotTheCards(t *testing.T) {
	n := New()
	f := &fakeIssuer{code: Approved}
	n.Issuer = f
	tok, _ := n.Tokens.Provision("5299990000000017", "AGENTPSP01")
	n.VIC = &fakeVIC{crypto: "CVV2:417", code: true}
	m := authReq(t, tok.Number, "MERCHANT02", 25_000, "CVV2:417")
	_ = m.Field(14, "2911")
	if code, _ := send(t, n, m); code != Approved {
		t.Fatalf("token payment with the token's expiry: %s", code)
	}
	if len(f.got) != 1 || f.got[0].Expiry != "" {
		t.Fatalf("issuer got expiry %q", f.got[0].Expiry)
	}
}
