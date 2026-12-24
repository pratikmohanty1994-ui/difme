package agentpsp_test

import (
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"math/big"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/go-webauthn/webauthn/protocol/webauthncbor"
	"github.com/go-webauthn/webauthn/protocol/webauthncose"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/shop"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

const rp, origin = "difme.test", "https://agent-psp.difme.test"

// device is a software passkey store (the cardholder's phone).
type device struct {
	key   *ecdsa.PrivateKey
	id    []byte
	count uint32
}

func b64u(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func (d *device) authData(att bool) []byte {
	h := sha256.Sum256([]byte(rp))
	fl := byte(0x05)
	if att {
		fl |= 0x40
	}
	out := binary.BigEndian.AppendUint32(append(h[:], fl), d.count)
	if att {
		raw, _ := d.key.PublicKey.ECDH()
		pk := raw.Bytes()
		cose, _ := webauthncbor.Marshal(webauthncose.EC2PublicKeyData{PublicKeyData: webauthncose.PublicKeyData{KeyType: 2, Algorithm: -7}, Curve: 1, XCoord: pk[1:33], YCoord: pk[33:]})
		out = append(append(binary.BigEndian.AppendUint16(append(out, make([]byte, 16)...), uint16(len(d.id))), d.id...), cose...)
	}
	return out
}

func (d *device) create(o map[string]any) json.RawMessage {
	ch := o["publicKey"].(map[string]any)["challenge"].(string)
	cd, _ := json.Marshal(map[string]any{"type": "webauthn.create", "challenge": ch, "origin": origin})
	att, _ := webauthncbor.Marshal(map[string]any{"fmt": "none", "attStmt": map[string]any{}, "authData": d.authData(true)})
	b, _ := json.Marshal(map[string]any{"id": b64u(d.id), "rawId": b64u(d.id), "type": "public-key", "response": map[string]string{"clientDataJSON": b64u(cd), "attestationObject": b64u(att)}})
	return b
}

func (d *device) get(o map[string]any) json.RawMessage {
	d.count++
	ch := o["publicKey"].(map[string]any)["challenge"].(string)
	cd, _ := json.Marshal(map[string]any{"type": "webauthn.get", "challenge": ch, "origin": origin})
	ad := d.authData(false)
	h := sha256.Sum256(cd)
	dg := sha256.Sum256(append(slices.Clone(ad), h[:]...))
	sig, _ := ecdsa.SignASN1(rand.Reader, d.key, dg[:])
	b, _ := json.Marshal(map[string]any{"id": b64u(d.id), "rawId": b64u(d.id), "type": "public-key", "clientExtensionResults": map[string]any{},
		"response": map[string]string{"clientDataJSON": b64u(cd), "authenticatorData": b64u(ad), "signature": b64u(sig)}})
	return b
}

type risk struct{ verdict string }

func (r *risk) Evaluate(context.Context, string, string, string, int64, string, map[string]any) (string, string) {
	return r.verdict, "stub"
}

type pushes struct {
	mu  sync.Mutex
	got []string
}

func (p *pushes) notify(c, title, url string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.got = append(p.got, c+"|"+title+"|"+url)
}

func (p *pushes) last() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	if len(p.got) == 0 {
		return ""
	}
	return p.got[len(p.got)-1]
}

// The agent PSP end to end against the network's VIC role: enrolment, passkey, mandate approval, credentials that
// arrive encrypted to the PSP and signed by the network, and the risk step-up (push + passkey re-approval).
func TestAgentPSP(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	clock := func() time.Time { return now }
	netKey, _ := rsa.GenerateKey(rand.Reader, 2048)
	r := &risk{verdict: "NO_ALERT"}
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Now: clock, Risk: r,
		Sign: func(in []byte) ([]byte, error) {
			d := sha256.Sum256(in)
			return rsa.SignPSS(rand.Reader, netKey, crypto.SHA256, d[:], &rsa.PSSOptions{SaltLength: rsa.PSSSaltLengthEqualsHash})
		},
		SignChain: func() ([]string, error) {
			tpl := &x509.Certificate{SerialNumber: big1(), NotBefore: now.Add(-time.Hour), NotAfter: now.AddDate(1, 0, 0)}
			der, _ := x509.CreateCertificate(rand.Reader, tpl, tpl, &netKey.PublicKey, netKey)
			return []string{base64.StdEncoding.EncodeToString(der)}, nil
		}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	pu := &pushes{}
	var pspHandler http.Handler
	pspSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { pspHandler.ServeHTTP(w, r) }))
	defer pspSrv.Close()
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "adm", Keys: agentpsp.NewLocalKeys(), Now: clock, Notify: pu.notify,
		EventsURL: pspSrv.URL + "/network/events"})
	pspHandler = p.Handler()

	agentID, apiKey, err := p.RegisterAgent("ShopBot")
	if err != nil || len(apiKey) < 40 {
		t.Fatalf("register agent: %v", err)
	}
	if got, ok := p.AgentFor(apiKey); !ok || got != agentID {
		t.Fatal("API key does not resolve to the agent")
	}
	card, err := p.EnrollCard("ch-1", "4375510000000015", "12", "2030")
	if err != nil {
		t.Fatal(err)
	}
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	dev := &device{key: k, id: []byte("passkey-ch-1-000000000000000000")}
	o, err := p.PasskeyOptions(card.Ref)
	if err != nil {
		t.Fatal(err)
	}
	if err := p.PasskeyResult(card.Ref, dev.create(o)); err != nil {
		t.Fatalf("passkey: %v", err)
	}
	// the agent asks to pay on its own inside the mandate; the cardholder approves that with the passkey
	m, err := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "ch-1", CardRef: card.Ref, Merchant: "Shop", Limit: "500.00", Currency: "INR", Autonomous: true})
	if err != nil || m.Status != "PENDING_APPROVAL" || len(pu.got) != 1 || !strings.Contains(pu.got[0], "/consent/mandate/"+m.ID) {
		t.Fatalf("mandate request: %v %+v %v", err, m, pu.got)
	}
	if _, err := p.RequestCredential(agentID, m.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "10.00"}); !errors.Is(err, agentpsp.ErrState) {
		t.Fatalf("credential before approval: %v", err)
	}
	if _, err := p.Mandate("agt_other", m.ID); !errors.Is(err, agentpsp.ErrForbidden) {
		t.Fatal("another agent saw the mandate")
	}
	ao, _ := p.ApprovalOptions(m.ID)
	m, err = p.Approve(m.ID, dev.get(ao))
	if err != nil || m.Status != "ACTIVE" || m.InstructionID == "" || strings.Count(m.Token, "~") != 5 {
		t.Fatalf("approve: %v %+v", err, m)
	}
	hd, cl, _ := strings.Cut(m.Token, ".")
	cl, _, _ = strings.Cut(cl, ".")
	for part, want := range map[string]string{hd: `"alg":"ES256"`, cl: `"vct":"` + agentpsp.MandateType + `"`} {
		if b, _ := base64.RawURLEncoding.DecodeString(part); !strings.Contains(string(b), want) {
			t.Fatalf("mandate token: %s without %s", b, want)
		}
	}
	c, err := p.RequestCredential(agentID, m.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "100.00", Channel: "api"})
	if err != nil || !tokens.IsToken(c.Token) || !strings.HasPrefix(c.Value, "TAVV:") || c.Last4 != "0015" {
		t.Fatalf("credential: %v %+v", err, c)
	}
	if _, err := svc.Authorize(c.Token, c.Value, "Shop", "", 10000); err != nil {
		t.Fatalf("the credential at the network: %v", err)
	}
	// the network's commerce event for that authorisation: signed, pushed to the PSP, on the mandate for its agent
	pu.mu.Lock()
	pu.got = nil
	pu.mu.Unlock()
	svc.AgentOutcome(scheme.AgentInfo{InstructionID: m.InstructionID, OrderID: c.TxnRef, AgentID: agentID, Transaction: "HUMAN_NOT_PRESENT"},
		scheme.Outcome{ResponseCode: "00", AuthCode: "A1B2C3", RRN: "000000000001", AmountMinor: 10000, Currency: "INR", Merchant: "Shop "})
	var ev []agentpsp.NetworkEvent
	for end := time.Now().Add(5 * time.Second); len(ev) == 0 && time.Now().Before(end); time.Sleep(20 * time.Millisecond) {
		ev, _ = p.Events(agentID, m.ID)
	}
	if len(ev) != 1 || !ev[0].Approved || ev[0].CredentialRef != c.Ref || ev[0].AuthorizationCode != "A1B2C3" || ev[0].Merchant != "Shop" {
		t.Fatalf("commerce event: %+v", ev)
	}
	if got, _ := svc.Events(m.InstructionID); len(got) != 1 || got[0].EventID != ev[0].EventID {
		t.Fatalf("the network's copy: %+v", got)
	}
	if pu.last() == "" || !strings.Contains(pu.last(), "100.00 INR at Shop approved") {
		t.Fatalf("cardholder told: %q", pu.last())
	}
	if _, err := p.Events("agt_other", m.ID); !errors.Is(err, agentpsp.ErrForbidden) {
		t.Fatal("another agent read the events")
	}
	plain, _ := json.Marshal(map[string]any{"event": ev[0]})
	if _, err := p.ReceiveEvent(plain); !errors.Is(err, agentpsp.ErrForbidden) {
		t.Fatalf("an unsigned event was taken: %v", err)
	}
	forged, _ := json.Marshal(map[string]any{"signedEvent": "eyJhbGciOiJQUzI1NiJ9." + b64u([]byte(`{"eventId":"x","instructionId":"`+m.InstructionID+`"}`)) + ".AAAA"})
	if _, err := p.ReceiveEvent(forged); !errors.Is(err, agentpsp.ErrForbidden) {
		t.Fatalf("a forged event was taken: %v", err)
	}
	// MPP (HTTP 402) with the card method: the shop's challenge names its encryption key; the PSP (Client Enabler) pays
	// it inside the mandate and returns the Authorization header, the credential encrypted to the shop and bound to the
	// challenge; the shop (Server Enabler) opens it and charges once
	var charged []map[string]any
	hs := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api_keys/m1":
			_ = json.NewEncoder(w).Encode(map[string]any{"api_key": "k"})
		case "/payments":
			var b map[string]any
			_ = json.NewDecoder(r.Body).Decode(&b)
			charged = append(charged, b)
			_ = json.NewEncoder(w).Encode(map[string]any{"status": "succeeded", "payment_id": "pay_1"})
		}
	}))
	defer hs.Close()
	sh := httptest.NewServer(shop.New(shop.Config{PublicURL: "http://shop.test", Name: "Shop", PSP: &shop.Hyperswitch{URL: hs.URL, AdminKey: "a", Merchant: "m1", HTTP: hs.Client()},
		AgentPayURL: pspSrv.URL, Verifier: &webbotauth.Verifier{Keys: func(string) (webbotauth.Key, bool) { return webbotauth.Key{}, false }}}).Handler())
	defer sh.Close()
	get := func(auth string) (int, http.Header) {
		req, _ := http.NewRequest("GET", sh.URL+"/api/insights", nil)
		if auth != "" {
			req.Header.Set("Authorization", auth)
		}
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		return res.StatusCode, res.Header
	}
	st, hdr := get("")
	if st != 402 || !strings.Contains(hdr.Get("WWW-Authenticate"), `method="card"`) {
		t.Fatalf("402 challenge: %d %v", st, hdr)
	}
	mp, err := p.PayMPP(agentID, m.ID, hdr.Get("WWW-Authenticate"), "")
	if err != nil {
		t.Fatalf("MPP client enabler: %v", err)
	}
	if strings.Contains(mp.Authorization, "TAVV") {
		t.Fatal("the agent sees the cryptogram")
	}
	st, hdr = get(mp.Authorization)
	if st != 200 || hdr.Get("Payment-Receipt") == "" || len(charged) != 1 {
		t.Fatalf("paid resource: %d receipt %q charges %d", st, hdr.Get("Payment-Receipt"), len(charged))
	}
	if b, _ := json.Marshal(charged[0]); !strings.Contains(string(b), "TAVV:") || charged[0]["amount"] != float64(2500) {
		t.Fatalf("the shop charged the credential the network issued: %s", b)
	}
	if st, _ = get(mp.Authorization); st != 402 || len(charged) != 1 {
		t.Fatalf("the same payment twice: %d, %d charges", st, len(charged))
	}
	// a credential made for one challenge does not pay another
	_, hdr = get("")
	other, err := p.PayMPP(agentID, m.ID, hdr.Get("WWW-Authenticate"), "")
	if err != nil {
		t.Fatal(err)
	}
	_, hdr2 := get("")
	ch2, _ := agentpsp.ParseMPPChallenge(hdr2.Get("WWW-Authenticate"))
	raw, _ := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(other.Authorization, "Payment "))
	var cr map[string]any
	_ = json.Unmarshal(raw, &cr)
	cr["challenge"] = map[string]any{"id": ch2.ID}
	moved, _ := json.Marshal(cr)
	if st, _ = get("Payment " + b64u(moved)); st != 400 || len(charged) != 1 {
		t.Fatalf("a credential moved to another challenge: %d, %d charges", st, len(charged))
	}
	if st, _ = get(other.Authorization); st != 200 || len(charged) != 2 {
		t.Fatalf("second MPP payment: %d", st)
	}
	// UCP with the shop's payment handler dev.difme.agentpay: a credential for exactly this checkout; the shop's order
	// event and the network's event make the PSP confirm the purchase to the network
	post := func(path string, body any) (int, map[string]any) {
		b, _ := json.Marshal(body)
		res, err := http.Post(sh.URL+path, "application/json", strings.NewReader(string(b)))
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(res.Body).Decode(&out)
		return res.StatusCode, out
	}
	st, sess := post("/ucp/checkout-sessions", map[string]any{"line_items": []any{map[string]any{"item": map[string]any{"id": "socks-03"}, "quantity": 1}},
		"shipping_address": map[string]any{"recipient": "A Shopper", "address_line": []string{"12 MG Road"}, "city": "Bengaluru", "postal_code": "560001", "country": "IN"}})
	if st != 201 {
		t.Fatalf("checkout session: %d %v", st, sess)
	}
	var co agentpsp.Checkout
	raw, _ = json.Marshal(sess)
	_ = json.Unmarshal(raw, &co)
	uc, err := p.UCPCredential(agentID, m.ID, co, "")
	if err != nil || uc.AmountMinor != 4000 || uc.Checkout != co.ID || uc.IssuerBIN != "437551" {
		t.Fatalf("UCP credential: %v %+v", err, uc)
	}
	st, done := post("/ucp/checkout-sessions/"+co.ID+"/complete", map[string]any{"payment_data": map[string]any{"handler_id": agentpsp.HandlerName,
		"credential": map[string]any{"type": "network_token", "token": uc.Token, "exp_month": uc.ExpMonth, "exp_year": uc.ExpYear, "cryptogram": uc.Value, "eci": uc.ECI, "reference": uc.Ref}}})
	if st != 200 || done["status"] != "completed" {
		t.Fatalf("complete: %d %v", st, done)
	}
	order := done["order"].(map[string]any)["id"]
	wait := func(want string) map[string]any {
		var v map[string]any
		for end := time.Now().Add(5 * time.Second); time.Now().Before(end); time.Sleep(20 * time.Millisecond) {
			if v, _ = p.CredentialView(agentID, uc.Ref); v["orderStatus"] == "completed" && v["confirmed"] == want {
				break
			}
		}
		return v
	}
	if v := wait(""); v["orderId"] != order || v["confirmed"] != "" {
		t.Fatalf("the order event before the network's: %v", v)
	}
	svc.AgentOutcome(scheme.AgentInfo{InstructionID: m.InstructionID, OrderID: uc.TxnRef, AgentID: agentID, Transaction: "HUMAN_NOT_PRESENT"},
		scheme.Outcome{ResponseCode: "00", AmountMinor: 4000, Currency: "INR", Merchant: "Shop"})
	if v := wait("APPROVED"); v["confirmed"] != "APPROVED" || v["networkResponse"] != "00" {
		t.Fatalf("confirmed on the order and the network's event: %v", v)
	}
	if _, err := p.OrderEvent(agentpsp.OrderEvent{CredentialRef: uc.Ref, CheckoutID: co.ID, OrderID: "x", Merchant: "Other shop", Status: "canceled"}); !errors.Is(err, agentpsp.ErrNotFound) {
		t.Fatalf("another merchant's event on this credential: %v", err)
	}
	if got, _ := p.OrderEvent(agentpsp.OrderEvent{CredentialRef: uc.Ref, CheckoutID: co.ID, OrderID: "x", Merchant: "Shop", Status: "canceled"}); got != "APPROVED" {
		t.Fatalf("an event after the confirmation: %s", got)
	}
	noKey := `Payment id="ch_x", realm="http://shop.test", method="card", intent="charge", request="` + b64u([]byte(`{"amount":"1.00","currency":"INR","recipient":"Shop"}`)) + `"`
	if _, err := p.PayMPP(agentID, m.ID, noKey, ""); !errors.Is(err, agentpsp.ErrInvalidInput) {
		t.Fatalf("a challenge without an encryption key: %v", err)
	}
	code, err := p.RequestCredential(agentID, m.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "40.00", Channel: "browser"})
	if err != nil || len(code.Value) != 3 || code.Type != "DYNAMIC_CARD_SECURITY_CODE" {
		t.Fatalf("one-time code: %v %+v", err, code)
	}
	// risk alert on an autonomous mandate: the network declines (nobody is there to step up)
	now = now.Add(vic.StepUpWindow + time.Minute)
	r.verdict = "ALERT"
	if _, err := p.RequestCredential(agentID, m.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "20.00"}); err == nil || errors.Is(err, agentpsp.ErrStepUp) {
		t.Fatalf("ALERT on an autonomous mandate: %v", err)
	}
	// an attended mandate (the default): each purchase is the cardholder's, pushed and approved with the passkey,
	// which is also the step-up the network wants for an ALERT
	ma, _ := p.RequestMandate(agentID, agentpsp.MandateRequest{CardholderID: "ch-1", CardRef: card.Ref, Merchant: "Shop", Limit: "300.00", Currency: "INR"})
	ao, _ = p.ApprovalOptions(ma.ID)
	if _, err := p.Approve(ma.ID, dev.get(ao)); err != nil {
		t.Fatal(err)
	}
	if _, err := p.RequestCredential(agentID, ma.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "20.00"}); err != nil {
		t.Fatalf("first attended purchase (the approval is fresh): %v", err)
	}
	now = now.Add(vic.StepUpWindow + time.Minute)
	pu.got = nil
	_, err = p.RequestCredential(agentID, ma.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "30.00"})
	var ae *agentpsp.ApprovalError
	if !errors.As(err, &ae) || len(pu.got) != 1 {
		t.Fatalf("second attended purchase: %v %v", err, pu.got)
	}
	po, _ := p.PurchaseOptions(ae.ID)
	if _, err := p.ApprovePurchase(ae.ID, dev.get(po)); err != nil {
		t.Fatal(err)
	}
	last, err := p.RequestCredential(agentID, ma.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "30.00", ApprovalID: ae.ID})
	if err != nil {
		t.Fatalf("approved purchase under ALERT: %v", err)
	}
	// the outcome: APPROVED completes this one-time mandate at the network (VIC); later credentials are refused
	if err := p.Confirm(agentID, last.Ref, "APPROVED"); err != nil {
		t.Fatal(err)
	}
	if _, err := p.RequestCredential(agentID, ma.ID, agentpsp.CredentialRequest{Merchant: "Shop", Amount: "1.00"}); err == nil {
		t.Fatal("a credential without the cardholder after the mandate was completed")
	}
}

func big1() *big.Int { return big.NewInt(1) }

// confirmControls sets loosening controls: the PSP asks for the passkey, the cardholder confirms.
func confirmControls(t *testing.T, p *agentpsp.PSP, dev *device, cardholder, agentID string, c agentpsp.AgentControls) {
	t.Helper()
	_, err := p.SetAgentControls(cardholder, agentID, c)
	var ce *agentpsp.ConfirmError
	if !errors.As(err, &ce) || !strings.Contains(ce.URL, "/consent/controls/"+ce.ID) {
		t.Fatalf("loosening without the passkey: %v", err)
	}
	o, err := p.ChangeOptions(ce.ID)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := p.ConfirmChange(ce.ID, dev.get(o)); err != nil {
		t.Fatalf("confirm change: %v", err)
	}
	if got := p.Controls(cardholder).Agents[agentID]; got == nil || *got != withStatus(c) {
		t.Fatalf("controls after confirmation: %+v", got)
	}
	if _, err := p.ConfirmChange(ce.ID, dev.get(o)); err == nil {
		t.Fatal("a change confirmed twice")
	}
}

func withStatus(c agentpsp.AgentControls) agentpsp.AgentControls {
	if c.Status == "" {
		c.Status = "ACTIVE"
	}
	return c
}
