package agentpsp_test

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

// An agent that registered its own key: its API key works only on requests signed with that key, its mandate names the
// key, and the mandate holds what one purchase may cost and how often it may buy.
func TestMandateBoundToTheAgentsKey(t *testing.T) {
	now := time.Unix(1_800_000_000, 0) // Friday 15 January 2027
	clock := func() time.Time { return now }
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Now: clock, Risk: &risk{verdict: "NO_ALERT"}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "adm", Keys: agentpsp.NewLocalKeys(), Now: clock,
		Notify: (&pushes{}).notify, AllowUnsignedCredentials: true})
	srv := httptest.NewServer(p.Handler())
	defer srv.Close()
	send := func(method, path, token string, key ed25519.PrivateKey, body any) (int, map[string]any) {
		t.Helper()
		b, _ := json.Marshal(body)
		r, _ := http.NewRequest(method, srv.URL+path, bytes.NewReader(b))
		r.Header.Set("Authorization", "Bearer "+token)
		if key != nil {
			webbotauth.Sign(r, key, "web-bot-auth", now)
		}
		resp, err := http.DefaultClient.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		out := map[string]any{}
		_ = json.NewDecoder(resp.Body).Decode(&out)
		return resp.StatusCode, out
	}
	pub, key, _ := ed25519.GenerateKey(rand.Reader)
	_, stranger, _ := ed25519.GenerateKey(rand.Reader)
	jwk := map[string]string{"kty": "OKP", "crv": "Ed25519", "x": base64.RawURLEncoding.EncodeToString(pub)}
	code, ag := send("POST", "/v1/agents", "adm", nil, map[string]any{"name": "Bound", "publicKey": jwk})
	if code != 201 {
		t.Fatalf("register: %d %v", code, ag)
	}
	if code, again := send("POST", "/v1/agents", "adm", nil, map[string]any{"name": "Bound", "publicKey": jwk}); code != 201 || again["agentId"] != ag["agentId"] || again["apiKey"] == ag["apiKey"] {
		t.Fatalf("the same key again: %d %v", code, again)
	}
	if code, _ := send("POST", "/v1/agents", "adm", nil, map[string]any{"name": "Bad", "publicKey": map[string]string{"kty": "OKP", "crv": "Ed25519", "x": "AAAA"}}); code != 400 {
		t.Fatalf("a short key: %d", code)
	}
	api := ag["apiKey"].(string)

	card, err := p.EnrollCard("ch-9", "4375510000000015", "12", "2030")
	if err != nil {
		t.Fatal(err)
	}
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	dev := &device{key: k, id: []byte("passkey-ch-9-000000000000000000")}
	o, _ := p.PasskeyOptions(card.Ref)
	if err := p.PasskeyResult(card.Ref, dev.create(o)); err != nil {
		t.Fatal(err)
	}
	ask := map[string]any{"cardholderId": "ch-9", "cardRef": card.Ref, "merchant": "Shop", "description": "groceries", "limit": "500.00", "maxPerPurchase": "100.00",
		"recurrence": map[string]any{"every": "WEEK", "purchases": 2}, "currency": "INR", "validDays": 30, "autonomous": true,
		"quantity": 1, "merchantCategory": "Audio, Mobiles"}
	if code, r := send("POST", "/v1/mandates", api, nil, ask); code != 401 || r["code"] != webbotauth.CodeRequired {
		t.Fatalf("a copied API key alone: %d %v", code, r)
	}
	if code, r := send("POST", "/v1/mandates", api, stranger, ask); code != 401 || r["code"] != webbotauth.CodeUnknownKey {
		t.Fatalf("signed with another key: %d %v", code, r)
	}
	code, m := send("POST", "/v1/mandates", api, key, ask)
	if code != 201 || m["maxPerPurchase"] != "100.00" {
		t.Fatalf("mandate: %d %v", code, m)
	}
	id := m["mandateId"].(string)
	resp, err := http.Get(srv.URL + "/consent/mandate/" + id)
	if err != nil {
		t.Fatal(err)
	}
	var page bytes.Buffer
	_, _ = page.ReadFrom(resp.Body)
	resp.Body.Close()
	if !strings.Contains(page.String(), "500.00 INR, at most 100.00 a purchase, at most 2 times a week, items in one order: 1") ||
		!strings.Contains(page.String(), "groceries (only Audio, Mobiles)") {
		t.Fatalf("the cardholder does not see the limits: %s", page.String())
	}
	ao, _ := p.ApprovalOptions(id)
	mm, err := p.Approve(id, dev.get(ao))
	if err != nil {
		t.Fatal(err)
	}
	parts := strings.Split(mm.Token, "~")
	raw, _ := base64.RawURLEncoding.DecodeString(strings.Split(parts[0], ".")[1])
	var claims struct {
		Cnf struct{ Jwk map[string]string }
		SD  []string `json:"_sd"`
	}
	if err := json.Unmarshal(raw, &claims); err != nil || claims.Cnf.Jwk["x"] != jwk["x"] || len(claims.SD) != 8 {
		t.Fatalf("mandate token: %v %s", err, raw)
	}

	buy := func(amount string) (string, error) {
		c, err := p.RequestCredential(mm.AgentID, id, agentpsp.CredentialRequest{Merchant: "Shop", Amount: amount})
		if err != nil {
			return "", err
		}
		return c.Ref, nil
	}
	var le *agentpsp.LimitError
	if _, err := buy("100.01"); !errors.As(err, &le) || le.Code != agentpsp.CodePurchaseLimit {
		t.Fatalf("above the limit of one purchase: %v", err)
	}
	first, err := buy("100.00")
	if err != nil {
		t.Fatal(err)
	}
	if err := p.Confirm(mm.AgentID, first, "DECLINED"); err != nil {
		t.Fatal(err)
	}
	// a declined purchase doesn't count; of five at once only the two the week allows are issued
	var wg sync.WaitGroup
	var mu sync.Mutex
	bought := 0
	for i := 0; i < 5; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := buy("50.00")
			mu.Lock()
			defer mu.Unlock()
			if err == nil {
				bought++
			} else if !errors.Is(err, agentpsp.ErrRecurrence) {
				t.Errorf("a third purchase in the week: %v", err)
			}
		}()
	}
	wg.Wait()
	if bought != 2 {
		t.Fatalf("%d purchases in a week of 2", bought)
	}
	now = now.AddDate(0, 0, 2) // Sunday: the same week
	if _, err := buy("50.00"); !errors.Is(err, agentpsp.ErrRecurrence) {
		t.Fatalf("Sunday: %v", err)
	}
	now = now.AddDate(0, 0, 1) // Monday
	if _, err := buy("50.00"); err != nil {
		t.Fatalf("the next week: %v", err)
	}
}
