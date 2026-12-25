package agentpsp_test

import (
	"bytes"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acquirer"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/adapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/server"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

// network is a whole simulated card network: its switch on a TCP port, its agents' API, its own signing key.
type network struct {
	n    *scheme.Network
	iso  *adapter.Client
	l    net.Listener
	api  *httptest.Server
	sign func([]byte) ([]byte, error)
	down atomic.Bool // its API answers 503
}

func startNetwork(t *testing.T, bin, agentBIN string, cards ...string) *network {
	t.Helper()
	w := &network{n: scheme.New()}
	if err := w.n.Tokens.SetRanges(bin, agentBIN); err != nil {
		t.Fatal(err)
	}
	for _, pan := range cards {
		if err := w.n.PutCard(scheme.Card{PAN: pan, Expiry: "3012", LimitMinor: 1_000_000}); err != nil {
			t.Fatal(err)
		}
	}
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	w.sign = func(in []byte) ([]byte, error) {
		d := sha256.Sum256(in)
		return rsa.SignPSS(rand.Reader, key, crypto.SHA256, d[:], &rsa.PSSOptions{SaltLength: rsa.PSSSaltLengthEqualsHash})
	}
	v := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Risk: &risk{verdict: "NO_ALERT"}, Sign: w.sign,
		SignChain: func() ([]string, error) {
			tpl := &x509.Certificate{SerialNumber: big1(), NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(1, 0, 0)}
			der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &key.PublicKey, key)
			return []string{base64.StdEncoding.EncodeToString(der)}, err
		}}, w.n.Tokens)
	w.n.VIC = v
	var err error
	if w.l, err = net.Listen("tcp", "127.0.0.1:0"); err != nil {
		t.Fatal(err)
	}
	go server.ServeISO(w.l, w.n, nil)
	w.iso = adapter.NewClient(w.l.Addr().String(), 3*time.Second)
	h := v.Handler("")
	w.api = httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		if w.down.Load() {
			http.Error(rw, "{}", 503)
			return
		}
		h.ServeHTTP(rw, r)
	}))
	t.Cleanup(func() { w.l.Close(); w.api.Close() })
	return w
}

// Two card networks behind one agent PSP and one acquirer (ADR-018): each card's passkey, mandate and credentials are its
// own network's, a payment goes to the network of its number, a credential of one is worth nothing at the other, and
// one network's trouble leaves the other's cards working.
func TestTwoCardNetworks(t *testing.T) {
	const cardA, cardB = "4375510000000015", "9356900000000002"
	a := startNetwork(t, tokens.TokenBIN, tokens.TokenBIN, cardA)
	b := startNetwork(t, tokens.SecondTokenBIN, tokens.SecondAgentBIN, cardB)
	others, err := agentpsp.ParseNetworks("Network B=" + b.api.URL + "=" + tokens.SecondCardBIN)
	if err != nil {
		t.Fatal(err)
	}
	var (
		mu     sync.Mutex
		pushed [][]byte
	)
	events := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body bytes.Buffer
		_, _ = body.ReadFrom(r.Body)
		mu.Lock()
		pushed = append(pushed, body.Bytes())
		mu.Unlock()
		_, _ = w.Write([]byte("{}"))
	}))
	defer events.Close()
	p := agentpsp.New(agentpsp.Config{SchemeURL: a.api.URL, OtherNetworks: others, TRID: "40010000002", PublicURL: origin, Keys: agentpsp.NewLocalKeys(),
		EventsURL: events.URL, Notify: (&pushes{}).notify})

	b.down.Store(true) // an agent registered while one network is down gets there when it needs it
	agent, _, err := p.RegisterAgent("ShopBot")
	if err != nil {
		t.Fatalf("one network down: %v", err)
	}
	b.down.Store(false)

	mandate := func(pan, wantNetwork string) *agentpsp.Mandate {
		t.Helper()
		c, err := p.EnrollCard("ch-1", pan, "12", "2030")
		if err != nil || c.Network != wantNetwork {
			t.Fatalf("enrol at %s: %v %+v", wantNetwork, err, c)
		}
		k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		dev := &device{key: k, id: []byte("passkey-" + pan[:6] + "-0000000000000000")}
		o, _ := p.PasskeyOptions(c.Ref)
		if err := p.PasskeyResult(c.Ref, dev.create(o)); err != nil {
			t.Fatal(err)
		}
		m, err := p.RequestMandate(agent, agentpsp.MandateRequest{CardholderID: "ch-1", CardRef: c.Ref, Merchant: "Shop", Limit: "900.00", Currency: "INR", Autonomous: true})
		if err != nil {
			t.Fatal(err)
		}
		o, _ = p.ApprovalOptions(m.ID)
		if m, err = p.Approve(m.ID, dev.get(o)); err != nil {
			t.Fatalf("approve at %s: %v", wantNetwork, err)
		}
		return m
	}
	mA, mB := mandate(cardA, "Visa"), mandate(cardB, "Network B")
	credential := func(m *agentpsp.Mandate) *agentpsp.Credential {
		t.Helper()
		c, err := p.RequestCredential(agent, m.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "10.00"})
		if err != nil {
			t.Fatal(err)
		}
		return c
	}

	router := &adapter.Router{Default: a.iso, Others: []adapter.Route{{Name: "Network B", Client: b.iso,
		Prefixes: []string{tokens.SecondCardBIN, tokens.SecondAgentBIN, tokens.SecondTokenBIN}}}}
	acq := httptest.NewServer(acquirer.New(router, acquirerKey).Handler("/dummy-connector"))
	defer acq.Close()
	send := func(path string, body any) (int, map[string]any) {
		t.Helper()
		j, _ := json.Marshal(body)
		r, _ := http.NewRequest("POST", acq.URL+"/dummy-connector"+path, bytes.NewReader(j))
		r.Header.Set("Authorization", acquirer.SubMerchantKey(acquirerKey, "Shop"))
		res, err := http.DefaultClient.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		out := map[string]any{}
		_ = json.NewDecoder(res.Body).Decode(&out)
		return res.StatusCode, out
	}
	pay := func(c *agentpsp.Credential, capture string) (int, map[string]any) {
		return send("/payment", map[string]any{"amount": 1000, "currency": "INR", "capture_method": capture, "payment_method_data": map[string]any{"card": map[string]any{
			"number": c.Token, "expiry_month": c.ExpMonth, "expiry_year": c.ExpYear, "cvc": c.Value}}})
	}
	owed := func(w *network, pan string) int64 { c, _ := w.n.Card(pan); return c.OutstandingMinor }
	code := func(out map[string]any) any { e, _ := out["error"].(map[string]any); return e["code"] }

	// a purchase on each, a hold captured and one released on the second
	onA, onB := credential(mA), credential(mB)
	if !strings.HasPrefix(onA.Token, tokens.TokenBIN) || !strings.HasPrefix(onB.Token, tokens.SecondAgentBIN) {
		t.Fatalf("tokens %s, %s", onA.Token[:6], onB.Token[:6])
	}
	for _, c := range []*agentpsp.Credential{onA, onB} {
		if st, out := pay(c, "automatic"); st != 200 || out["status"] != "succeeded" {
			t.Fatalf("purchase: %d %v", st, out)
		}
	}
	if owed(a, cardA) != 1000 || owed(b, cardB) != 1000 || len(a.n.Transactions(9)) != 1 || len(b.n.Transactions(9)) != 1 {
		t.Fatalf("not each at its own network: %+v %+v", a.n.Transactions(9), b.n.Transactions(9))
	}
	_, hold := pay(credential(mB), "manual")
	if st, out := send("/"+hold["id"].(string)+"/capture", map[string]any{"amount_to_capture": 400}); st != 200 || owed(b, cardB) != 1400 {
		t.Fatalf("capture: %d %v, owed %d", st, out, owed(b, cardB))
	}
	_, hold = pay(credential(mB), "manual")
	if st, out := send("/"+hold["id"].(string)+"/void", nil); st != 200 || owed(b, cardB) != 1400 {
		t.Fatalf("void: %d %v, owed %d", st, out, owed(b, cardB))
	}

	// a credential of one network at the other
	for _, x := range []struct {
		c  *agentpsp.Credential
		at *network
	}{{credential(mA), b}, {credential(mB), a}} {
		if res, err := x.at.iso.Authorise(adapter.AuthRequest{PAN: x.c.Token, Expiry: "3012", AmountMinor: 1000, MerchantID: "HYPERSWITCH", MerchantName: "Shop", Cryptogram: x.c.Value,
			Capture: true}); err != nil || res.ResponseCode != "14" {
			t.Errorf("the other network's credential: %v %+v", err, res)
		}
	}

	// each network reports on its own instructions only
	mu.Lock()
	last := pushed[len(pushed)-1]
	mu.Unlock()
	if _, err := p.ReceiveEvent(last); err != nil {
		t.Errorf("event of the card's network: %v", err)
	}
	forged := resign(t, last, a)
	if _, err := p.ReceiveEvent(forged); err == nil {
		t.Error("an event about one network's instruction was taken from the other")
	}

	// the second network's bank is down: its card is declined, the agent pays with the other card
	b.n.SetIssuerDown(tokens.SecondCardBIN, true)
	if st, out := pay(credential(mB), "automatic"); st == 200 || code(out) != "91" {
		t.Errorf("issuer down: %d %v", st, out)
	}
	if st, out := pay(credential(mA), "automatic"); st != 200 {
		t.Errorf("the other card: %d %v", st, out)
	}

	// the agent is revoked while the second network can't be told: it finds out before the agent gets anything there
	b.down.Store(true)
	st, err := p.SetRegistryStatus(agent, "revoked", "test")
	if err != nil || len(st["pendingAt"].([]string)) != 1 {
		t.Fatalf("revoke: %v %v", err, st)
	}
	b.down.Store(false)
	for _, m := range []*agentpsp.Mandate{mA, mB} {
		if _, err := p.RequestCredential(agent, m.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "10.00"}); err == nil {
			t.Error("a revoked agent got a credential")
		}
	}
}

const acquirerKey = "platform"

// resign is a pushed event signed by another network.
func resign(t *testing.T, body []byte, by *network) []byte {
	t.Helper()
	var e struct {
		SignedEvent string `json:"signedEvent"`
	}
	if err := json.Unmarshal(body, &e); err != nil || strings.Count(e.SignedEvent, ".") != 2 {
		t.Fatalf("event: %s", body)
	}
	parts := strings.Split(e.SignedEvent, ".")
	sig, err := by.sign([]byte(parts[0] + "." + parts[1]))
	if err != nil {
		t.Fatal(err)
	}
	out, _ := json.Marshal(map[string]string{"signedEvent": parts[0] + "." + parts[1] + "." + base64.RawURLEncoding.EncodeToString(sig)})
	return out
}
