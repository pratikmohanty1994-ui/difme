package agentpsp_test

import (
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
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

// Hosted card enrolment: only the owner opens a page; the number is typed on it once and never comes back; the owner
// reads a reference, the BIN, last four and network; the page expires; a cardholder can't pile up open pages.
func TestHostedCardEnrolment(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	clock := func() time.Time { return now }
	svc := vic.New(vic.Config{RPID: rp, Origins: []string{origin}, EchoOTP: true, Now: clock, Risk: &risk{verdict: "NO_ALERT"}}, tokens.New())
	net := httptest.NewServer(svc.Handler(""))
	defer net.Close()
	p := agentpsp.New(agentpsp.Config{SchemeURL: net.URL, TRID: "40010000002", PublicURL: origin, AdminToken: "adm", Keys: agentpsp.NewLocalKeys(), Now: clock})
	srv := httptest.NewServer(p.Handler())
	defer srv.Close()
	call := func(method, path, token string, body any) (int, string) {
		t.Helper()
		var rd io.Reader
		if body != nil {
			b, _ := json.Marshal(body)
			rd = strings.NewReader(string(b))
		}
		req, _ := http.NewRequest(method, srv.URL+path, rd)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		b, _ := io.ReadAll(res.Body)
		return res.StatusCode, string(b)
	}
	view := func(s string) map[string]any {
		var v map[string]any
		_ = json.Unmarshal([]byte(s), &v)
		return v
	}
	const pan = "4375510000000015"

	if code, _ := call("POST", "/v1/cardholders/ch-9/enrolments", "", nil); code != 401 {
		t.Fatalf("an enrolment without the owner's token: %d", code)
	}
	code, body := call("POST", "/v1/cardholders/ch-9/enrolments", "adm", nil)
	e := view(body)
	id, _ := e["enrolmentId"].(string)
	if code != 201 || e["status"] != agentpsp.EnrolmentOpen || e["consentUrl"] != origin+"/consent/card/"+id || e["card"] != nil {
		t.Fatalf("start: %d %s", code, body)
	}
	res, err := http.Get(srv.URL + "/consent/card/" + id)
	if err != nil || res.StatusCode != 200 || !strings.Contains(res.Header.Get("content-security-policy"), "form-action 'none'") || res.Header.Get("referrer-policy") != "no-referrer" {
		t.Fatalf("card page: %v %+v", err, res)
	}
	res.Body.Close()

	if code, _ := call("POST", "/consent/api/card/"+id, "", map[string]string{"pan": "4375510000000016", "expMonth": "12", "expYear": "2030"}); code != 400 {
		t.Fatalf("a number failing the Luhn check: %d", code)
	}
	if code, _ := call("POST", "/consent/api/card/"+id, "", map[string]string{"pan": pan, "expMonth": "13", "expYear": "2030"}); code != 400 {
		t.Fatalf("a bad expiry: %d", code)
	}
	if code, _ := call("POST", "/consent/api/card/"+id, "", map[string]string{"pan": pan, "expMonth": "01", "expYear": "2020"}); code != 400 {
		t.Fatalf("an expired card: %d", code)
	}
	code, body = call("POST", "/consent/api/card/"+id, "", map[string]string{"pan": "4375 5100 0000 0015", "expMonth": "12", "expYear": "2030"})
	card := view(body)
	if code != 201 || card["last4"] != "0015" || strings.Contains(body, pan) {
		t.Fatalf("card: %d %s", code, body)
	}
	if code, _ := call("POST", "/consent/api/card/"+id, "", map[string]string{"pan": pan, "expMonth": "12", "expYear": "2030"}); code != 409 {
		t.Fatalf("the page used twice: %d", code)
	}
	code, body = call("GET", "/v1/enrolments/"+id, "adm", nil)
	e = view(body)
	c, _ := e["card"].(map[string]any)
	if code != 200 || e["status"] != agentpsp.EnrolmentPasskeyRequired || c["cardRef"] != card["cardRef"] || c["bin"] != "437551" || c["network"] != "Visa" || strings.Contains(body, pan) {
		t.Fatalf("after the card: %d %s", code, body)
	}
	if code, _ := call("GET", "/v1/enrolments/"+id, "", nil); code != 401 {
		t.Fatalf("the enrolment read without the owner's token: %d", code)
	}
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	dev := &device{key: k, id: []byte("passkey-ch-9-000000000000000000")}
	o, _ := p.PasskeyOptions(c["cardRef"].(string))
	if err := p.PasskeyResult(c["cardRef"].(string), dev.create(o)); err != nil {
		t.Fatal(err)
	}
	if _, body = call("GET", "/v1/enrolments/"+id, "adm", nil); view(body)["status"] != agentpsp.EnrolmentDone {
		t.Fatalf("after the passkey: %s", body)
	}

	// a page that took no card expires; a cardholder may have only a few open at once
	_, body = call("POST", "/v1/cardholders/ch-9/enrolments", "adm", nil)
	late := view(body)["enrolmentId"].(string)
	for range 4 {
		if code, body := call("POST", "/v1/cardholders/ch-9/enrolments", "adm", nil); code != 201 {
			t.Fatalf("open pages: %d %s", code, body)
		}
	}
	if code, _ := call("POST", "/v1/cardholders/ch-9/enrolments", "adm", nil); code != 409 {
		t.Fatalf("a sixth open page: %d", code)
	}
	if code, _ := call("POST", "/v1/cardholders/ch-10/enrolments", "adm", nil); code != 201 {
		t.Fatalf("another cardholder's page: %d", code)
	}
	now = now.Add(agentpsp.EnrolmentTTL)
	if _, body = call("GET", "/v1/enrolments/"+late, "adm", nil); view(body)["status"] != agentpsp.EnrolmentExpired {
		t.Fatalf("expired: %s", body)
	}
	if code, _ := call("POST", "/consent/api/card/"+late, "", map[string]string{"pan": pan, "expMonth": "12", "expYear": "2030"}); code != 409 {
		t.Fatalf("a card on an expired page: %d", code)
	}
	if res, _ := http.Get(srv.URL + "/consent/card/" + late); res.StatusCode != 404 {
		t.Fatalf("the expired page: %d", res.StatusCode)
	}
	if code, _ := call("POST", "/v1/cardholders/ch-9/enrolments", "adm", nil); code != 201 {
		t.Fatalf("a page once the old ones expired: %d", code)
	}
	if _, body = call("GET", "/v1/enrolments/"+id, "adm", nil); view(body)["status"] != agentpsp.EnrolmentDone {
		t.Fatalf("a used page is kept: %s", body)
	}
}
