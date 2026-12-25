package tokens

import "testing"

// The second network's tokens are numbered from its own ranges, agents' from one of theirs (ADR-018).
func TestRanges(t *testing.T) {
	v := New()
	for _, bad := range [][2]string{{"437551", TokenBIN}, {TokenBIN, SecondCardBIN}, {"", TokenBIN}, {TokenBIN + "0", TokenBIN}} {
		if v.SetRanges(bad[0], bad[1]) == nil {
			t.Errorf("%v taken", bad)
		}
	}
	if err := v.SetRanges(SecondTokenBIN, SecondAgentBIN); err != nil {
		t.Fatal(err)
	}
	const card = SecondCardBIN + "0000000002"
	merchant, err := v.Provision(card, "MERCHANT01")
	if err != nil {
		t.Fatal(err)
	}
	agent, err := v.ProvisionAgent(card, "AGENTPSP01")
	if err != nil || merchant.Number[:6] != SecondTokenBIN || agent.Number[:6] != SecondAgentBIN || !IsToken(merchant.Number) || !IsToken(agent.Number) || IsToken(card) {
		t.Fatalf("%v %s %s", err, merchant.Number[:6], agent.Number[:6])
	}
	if _, err := v.Provision(agent.Number, "MERCHANT01"); err == nil {
		t.Error("a token of a token")
	}
}
