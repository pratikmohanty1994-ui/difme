package agentpsp_test

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/partneragent"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

// Each buying partner's agent is its own identity at the agent PSP, with its own autonomous mandate; its API key is
// sealed (security module in the cluster) and never answered by the partner agent's API. OME asks the partner agent
// for one credential per awarded purchase and never sees the key.
func TestPartnerAgents(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	clock := func() time.Time { return now }
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Now: clock, Risk: &risk{verdict: "NO_ALERT"}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "onboard", Keys: agentpsp.NewLocalKeys(), Now: clock,
		Notify: (&pushes{}).notify, AllowUnsignedCredentials: true})
	psp := httptest.NewServer(p.Handler())
	defer psp.Close()
	pa := partneragent.New(psp.URL, partneragent.NewLocalVault(), partneragent.NewMemoryRegistry())
	srv := httptest.NewServer(pa.Handler("partner-app"))
	defer srv.Close()
	call := func(method, path, tok string, in any) (int, map[string]any, string) {
		t.Helper()
		var body io.Reader
		if in != nil {
			b, _ := json.Marshal(in)
			body = bytes.NewReader(b)
		}
		req, _ := http.NewRequest(method, srv.URL+path, body)
		if tok != "" {
			req.Header.Set("Authorization", "Bearer "+tok)
		}
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		raw, _ := io.ReadAll(r.Body)
		var m map[string]any
		_ = json.Unmarshal(raw, &m)
		return r.StatusCode, m, string(raw)
	}

	if code, _, _ := call("POST", "/v1/partners/1000006/agent", "wrong", map[string]string{"name": "x"}); code != 401 {
		t.Fatalf("enrol without the PSP's onboarding credential: %d", code)
	}
	agents := map[string]string{}
	for _, pid := range []string{"1000006", "1000007"} {
		code, a, raw := call("POST", "/v1/partners/"+pid+"/agent", "onboard", map[string]string{"name": "Partner " + pid + " buying agent"})
		if code != 201 || a["agentId"] == "" || strings.Contains(raw, "apiKey") || strings.Contains(strings.ToLower(raw), "key\"") {
			t.Fatalf("enrol %s: %d %s", pid, code, raw)
		}
		agents[pid] = a["agentId"].(string)
	}
	if agents["1000006"] == agents["1000007"] {
		t.Fatal("two partners share one agent identity")
	}
	if code, _, _ := call("POST", "/v1/partners/1000006/credentials", "", map[string]any{"merchant": "DIFME marketplace", "amountMinor": 16000}); code != 409 {
		t.Fatalf("a credential before any mandate: %d", code)
	}

	// partner 1000006's card at the PSP, its passkey, and its standing mandate (approved once with the passkey)
	card, err := p.EnrollCard("partner-1000006", "4375510000000015", "12", "2030")
	if err != nil {
		t.Fatal(err)
	}
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	dev := &device{key: k, id: []byte("passkey-partner-1000006-0000000")}
	o, _ := p.PasskeyOptions(card.Ref)
	if err := p.PasskeyResult(card.Ref, dev.create(o)); err != nil {
		t.Fatal(err)
	}
	mq := map[string]any{"cardholderId": "partner-1000006", "cardRef": card.Ref, "merchants": []string{"DIFME marketplace", "DIFME shop"}, "limit": "50000.00", "currency": "INR", "validDays": 30}
	if code, _, raw0 := call("POST", "/v1/partners/1000006/mandate", "", mq); code != 401 {
		t.Fatalf("mandate without the partner app's session: %d %s", code, raw0)
	}
	code, m, raw := call("POST", "/v1/partners/1000006/mandate", "partner-app", mq)
	if code != 201 || m["purchaseType"] != "PURCHASE_AUTONOMOUS" || m["consentUrl"] == nil {
		t.Fatalf("mandate: %d %s", code, raw)
	}
	if code, _, _ := call("POST", "/v1/partners/1000006/credentials", "", map[string]any{"merchant": "DIFME marketplace", "amountMinor": 16000}); code != 409 {
		t.Fatalf("a credential before the partner approved: %d", code)
	}
	ao, _ := p.ApprovalOptions(m["mandateId"].(string))
	if _, err := p.Approve(m["mandateId"].(string), dev.get(ao)); err != nil {
		t.Fatal(err)
	}

	// OME asks for a credential for an awarded purchase (twice: unattended), and for a merchant outside the mandate
	for _, amt := range []int{16000, 9000, 7000} { // each charged and confirmed: the standing mandate keeps buying
		code, c, raw := call("POST", "/v1/partners/1000006/credentials", "", map[string]any{"merchant": "DIFME marketplace", "merchantId": "HYPERSWITCH", "amountMinor": amt, "instruction": "auction-1"})
		if code != 200 || c["token"] == nil || c["cryptogram"] == nil {
			t.Fatalf("credential %d: %d %s", amt, code, raw)
		}
		if code, _, raw := call("POST", "/v1/partners/1000006/credentials/"+c["credentialRef"].(string)+"/confirmation", "", map[string]string{"status": "APPROVED"}); code != 200 {
			t.Fatalf("confirmation %d: %d %s", amt, code, raw)
		}
	}
	if code, c, _ := call("POST", "/v1/partners/1000006/credentials", "", map[string]any{"merchant": "Unlisted store", "amountMinor": 100}); code != 403 || c["code"] != agentpsp.CodeMerchant {
		t.Fatalf("a merchant outside the mandate: %d %v", code, c)
	}
	if code, c, _ := call("POST", "/v1/partners/1000007/credentials", "", map[string]any{"merchant": "DIFME marketplace", "amountMinor": 100}); code != 409 || c["code"] != "no_mandate" {
		t.Fatalf("the other partner has no mandate: %d %v", code, c)
	}
	if code, _, _ := call("POST", "/v1/partners/999/credentials", "", map[string]any{"merchant": "DIFME marketplace", "amountMinor": 100}); code != 404 {
		t.Fatalf("an unknown partner: %d", code)
	}

	// the partner stops its agent: only the partner app can, and then no credential is issued
	if code, _, _ := call("DELETE", "/v1/partners/1000006/mandate", "", nil); code != 401 {
		t.Fatalf("cancel without the partner app's session: %d", code)
	}
	if code, c, _ := call("DELETE", "/v1/partners/1000007/mandate", "partner-app", nil); code != 409 || c["code"] != "no_mandate" {
		t.Fatalf("cancel without a mandate: %d %v", code, c)
	}
	if code, c, raw := call("DELETE", "/v1/partners/1000006/mandate", "partner-app", nil); code != 200 || c["status"] != "CANCELLED" {
		t.Fatalf("cancel: %d %s", code, raw)
	}
	if code, m, _ := call("GET", "/v1/partners/1000006/mandate", "", nil); code != 200 || m["status"] != "CANCELLED" {
		t.Fatalf("the mandate after cancel: %d %v", code, m)
	}
	if code, c, _ := call("POST", "/v1/partners/1000006/credentials", "", map[string]any{"merchant": "DIFME marketplace", "amountMinor": 100}); code != 409 || c["code"] != "no_mandate" {
		t.Fatalf("a credential after cancel: %d %v", code, c)
	}
}
