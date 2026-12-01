package webbotauth

import (
	"crypto/ed25519"
	"crypto/rand"
	"net/http/httptest"
	"testing"
	"time"
)

func TestSignVerify(t *testing.T) {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	v := &Verifier{Keys: func(kid string) (Key, bool) {
		if kid == Thumbprint(pub) {
			return Key{AgentID: "shopbot", Pub: pub}, true
		}
		return Key{}, false
	}}
	now := time.Now()
	r := httptest.NewRequest("POST", "http://shop.difme.local/ucp/checkout-sessions", nil)
	Sign(r, priv, "agent-payer-auth", now)
	if signed, agent, tag, err := v.Verify(r); !signed || err != nil || agent != "shopbot" || tag != "agent-payer-auth" {
		t.Fatalf("verify: %v %v %v %v", signed, agent, tag, err)
	}
	if _, _, _, err := v.Verify(r); err == nil {
		t.Fatal("nonce replay accepted")
	}
	r2 := httptest.NewRequest("POST", "http://evil.example/ucp/checkout-sessions", nil)
	Sign(r2, priv, "agent-payer-auth", now)
	r2.Host = "shop.difme.local"
	if _, _, _, err := v.Verify(r2); err == nil {
		t.Fatal("signature for another host accepted")
	}
	if signed, _, _, _ := v.Verify(httptest.NewRequest("GET", "http://shop.difme.local/", nil)); signed {
		t.Fatal("an unsigned request counted as an agent's")
	}
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	r3 := httptest.NewRequest("GET", "http://shop.difme.local/x", nil)
	Sign(r3, other, "web-bot-auth", now)
	if _, _, _, err := v.Verify(r3); err == nil {
		t.Fatal("unknown key accepted")
	}
}
