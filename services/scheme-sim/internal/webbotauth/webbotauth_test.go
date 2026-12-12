package webbotauth

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// server replays an outgoing signed request as the merchant would receive it.
func received(out *http.Request) *http.Request {
	var body []byte
	if out.Body != nil {
		body, _ = io.ReadAll(out.Body)
		out.Body = io.NopCloser(strings.NewReader(string(body)))
	}
	r := httptest.NewRequest(out.Method, out.URL.String(), strings.NewReader(string(body)))
	if len(body) == 0 {
		r = httptest.NewRequest(out.Method, out.URL.String(), nil)
	}
	r.Header = out.Header.Clone()
	return r
}

func outgoing(method, url, body string) *http.Request {
	if body == "" {
		r, _ := http.NewRequest(method, url, nil)
		return r
	}
	r, _ := http.NewRequest(method, url, strings.NewReader(body))
	return r
}

func TestSignVerify(t *testing.T) {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	status := "ACTIVE"
	v := &Verifier{Keys: func(kid string) (Key, bool) {
		if kid == Thumbprint(pub) {
			return Key{AgentID: "shopbot", Status: status, Pub: pub}, true
		}
		return Key{}, false
	}}
	now := time.Now()
	o := outgoing("POST", "http://shop.difme.local/ucp/checkout-sessions?ref=1", `{"line_items":[]}`)
	SignWith(o, priv, Options{Tag: "agent-payer-auth", SignatureAgent: "http://scheme-sim/.well-known/http-message-signatures-directory"}, now)
	if !strings.Contains(o.Header.Get("Signature-Input"), `"@method" "@scheme" "@authority" "@path" "@query" "content-digest" "signature-agent"`) {
		t.Fatalf("components: %s", o.Header.Get("Signature-Input"))
	}
	r := received(o)
	if signed, agent, tag, err := v.Verify(r); !signed || err != nil || agent != "shopbot" || tag != "agent-payer-auth" {
		t.Fatalf("verify: %v %v %v %v", signed, agent, tag, err)
	}
	if b, _ := io.ReadAll(r.Body); string(b) != `{"line_items":[]}` {
		t.Fatalf("body not restored: %q", b)
	}
	if _, _, _, err := v.Verify(received(o)); CodeOf(err) != CodeReplay {
		t.Fatalf("replay: %v", err)
	}
	check := func(name, code string, mut func(o *http.Request) *http.Request) {
		t.Helper()
		_, _, _, err := v.Verify(mut(nil))
		if CodeOf(err) != code {
			t.Fatalf("%s: want %s, got %v", name, code, err)
		}
	}
	signed := func(method, url, body string, at time.Time) *http.Request {
		o := outgoing(method, url, body)
		Sign(o, priv, "agent-payer-auth", at)
		return received(o)
	}
	check("another host", CodeInvalid, func(*http.Request) *http.Request {
		r := signed("POST", "http://evil.example/ucp/checkout-sessions", "", now)
		r.Host = "shop.difme.local"
		return r
	})
	check("another method", CodeInvalid, func(*http.Request) *http.Request {
		r := signed("GET", "http://shop.difme.local/x", "", now)
		r.Method = "DELETE"
		return r
	})
	check("query changed", CodeInvalid, func(*http.Request) *http.Request {
		r := signed("GET", "http://shop.difme.local/checkout?item=a", "", now)
		r.URL.RawQuery = "item=b"
		return r
	})
	check("body changed", CodeDigest, func(*http.Request) *http.Request {
		o := outgoing("POST", "http://shop.difme.local/pay", `{"amount":100}`)
		Sign(o, priv, "agent-payer-auth", now)
		r := httptest.NewRequest("POST", o.URL.String(), strings.NewReader(`{"amount":99900}`))
		r.Header = o.Header.Clone()
		return r
	})
	check("digest swapped with body", CodeInvalid, func(*http.Request) *http.Request {
		o := outgoing("POST", "http://shop.difme.local/pay", `{"amount":100}`)
		Sign(o, priv, "agent-payer-auth", now)
		r := httptest.NewRequest("POST", o.URL.String(), strings.NewReader(`{"amount":99900}`))
		r.Header = o.Header.Clone()
		r.Header.Set("Content-Digest", ContentDigest([]byte(`{"amount":99900}`)))
		return r
	})
	check("old profile (no @method)", CodeComponent, func(*http.Request) *http.Request {
		r := httptest.NewRequest("GET", "http://shop.difme.local/x", nil)
		r.Header.Set("Signature-Input", `sig1=("@authority" "@path");created=1;expires=2;keyid="k";alg="ed25519";nonce="n";tag="web-bot-auth"`)
		r.Header.Set("Signature", "sig1=:AAAA:")
		return r
	})
	check("expired", CodeExpired, func(*http.Request) *http.Request {
		return signed("GET", "http://shop.difme.local/x", "", now.Add(-2*time.Minute))
	})
	check("too long", CodeWindow, func(*http.Request) *http.Request {
		o := outgoing("GET", "http://shop.difme.local/x", "")
		SignWith(o, priv, Options{Tag: "web-bot-auth", Lifetime: 5 * time.Minute}, now)
		r := received(o)
		// Sign caps the lifetime at 60 s; forge a longer window by hand
		r.Header.Set("Signature-Input", strings.Replace(r.Header.Get("Signature-Input"), ";expires=", ";expires=9", 1))
		return r
	})
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	check("unknown key", CodeUnknownKey, func(*http.Request) *http.Request {
		o := outgoing("GET", "http://shop.difme.local/x", "")
		Sign(o, other, "web-bot-auth", now)
		return received(o)
	})
	status = "PAUSED"
	check("paused", CodePaused, func(*http.Request) *http.Request { return signed("GET", "http://shop.difme.local/x", "", now) })
	status = "REVOKED"
	check("revoked", CodeRevoked, func(*http.Request) *http.Request { return signed("GET", "http://shop.difme.local/x", "", now) })
	if StatusOf(&Refusal{Code: CodeRevoked}) != 403 || StatusOf(&Refusal{Code: CodeInvalid}) != 401 {
		t.Fatal("status")
	}
	if signed, _, _, _ := v.Verify(httptest.NewRequest("GET", "http://shop.difme.local/", nil)); signed {
		t.Fatal("an unsigned request counted as an agent's")
	}
}

func TestDirectoryRefreshesStatus(t *testing.T) {
	pub, _, _ := ed25519.GenerateKey(rand.Reader)
	var status atomic.Value
	status.Store("ACTIVE")
	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		hits.Add(1)
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []any{map[string]any{"kty": "OKP", "crv": "Ed25519", "kid": Thumbprint(pub),
			"x": b64u(pub), "agentId": "a1", "status": status.Load()}}})
	}))
	defer srv.Close()
	d := &Directory{URL: srv.URL, HTTP: srv.Client(), TTL: 300 * time.Millisecond}
	if k, ok := d.Key(Thumbprint(pub)); !ok || k.Status != "ACTIVE" {
		t.Fatalf("first: %v %v", k, ok)
	}
	status.Store("PAUSED")
	if k, _ := d.Key(Thumbprint(pub)); k.Status != "ACTIVE" || hits.Load() != 1 {
		t.Fatalf("cached within TTL: %v hits %d", k, hits.Load())
	}
	time.Sleep(350 * time.Millisecond)
	if k, _ := d.Key(Thumbprint(pub)); k.Status != "PAUSED" {
		t.Fatalf("after TTL: %v", k)
	}
}

func b64u(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// A request signed by OfferMate's Java signer (services/core/offermate-svc ports/WebBotAuth, WebBotAuthTest pins the
// same vector) with the RFC 8032 test key 1: the verifier takes it, and refuses it once its body or path changes.
func TestJavaSignerVector(t *testing.T) {
	pub, _ := hex.DecodeString("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
	if Thumbprint(pub) != "kPrK_qmxVWaYVA9wwBF6Iuo3vVzz7TxHCTwXBygrS4k" { // RFC 8037 A.3
		t.Fatal("thumbprint")
	}
	req := func(path, body string) *http.Request {
		r := httptest.NewRequest("POST", "http://shop.merchant.svc:8080"+path, strings.NewReader(body))
		r.Header.Set("Content-Digest", "sha-256=:5L60iMXeAmNTWqDGxOVLliGF1KqjFN8nn2KZom04+jw=:")
		r.Header.Set("Signature-Input", `sig1=("@method" "@authority" "@path" "@query" "content-digest");created=1796000000;expires=1796000060;keyid="kPrK_qmxVWaYVA9wwBF6Iuo3vVzz7TxHCTwXBygrS4k";alg="ed25519";nonce="AAAAAAAAAAAAAAAAAAAAAA";tag="agent-payer-auth"`)
		r.Header.Set("Signature", "sig1=:7If/nerQo/GtD3CW1npLsKc5hMJnsDkJOTh5UHjtpDRJtBl+Tdqsdo/m6q5xxNjRucxbxe/pKc1Mxu74J+BrDQ==:")
		return r
	}
	v := func() *Verifier {
		return &Verifier{Keys: func(kid string) (Key, bool) {
			return Key{AgentID: "agt_offermate", Status: "ACTIVE", Pub: pub}, kid == Thumbprint(pub)
		},
			Now: func() time.Time { return time.Unix(1796000010, 0) }}
	}
	if signed, agent, tag, err := v().Verify(req("/ucp/checkout-sessions", `{"line_items":[]}`)); err != nil || !signed || agent != "agt_offermate" || tag != "agent-payer-auth" {
		t.Fatalf("the Java signature: %v %v %q %q", signed, err, agent, tag)
	}
	if _, _, _, err := v().Verify(req("/ucp/checkout-sessions", `{"line_items":[1]}`)); err == nil {
		t.Fatal("another body")
	}
	if _, _, _, err := v().Verify(req("/ucp/checkout-sessions/x/complete", `{"line_items":[]}`)); err == nil {
		t.Fatal("another path")
	}
}
