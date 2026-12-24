package aasim

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/json"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

type local struct{ k *ecdsa.PrivateKey }

func newLocal() local { k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader); return local{k} }
func (l local) Sign(in []byte) ([]byte, error) {
	d := sha256.Sum256(in)
	r, s, err := ecdsa.Sign(rand.Reader, l.k, d[:])
	return append(r.FillBytes(make([]byte, 32)), s.FillBytes(make([]byte, 32))...), err
}
func (l local) Public() (*ecdsa.PublicKey, error) { return &l.k.PublicKey, nil }

// enclave answers as the confidential runtime does, and checks who signed what for which path.
type enclave struct {
	t       *testing.T
	key     local
	data    *rsa.PrivateKey
	parties map[string]*ecdsa.PublicKey
	got     map[string]map[string]any // path to claims
	chain   []string
	head    string
}

func (e *enclave) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	b, _ := io.ReadAll(r.Body)
	switch {
	case r.Method == http.MethodPut:
		var p struct{ Jwk struct{ X, Y string } }
		_ = json.Unmarshal(b, &p)
		n := func(s string) *big.Int { v, _ := b64.DecodeString(s); return new(big.Int).SetBytes(v) }
		e.parties[strings.TrimPrefix(r.URL.Path, "/internal/parties/")] = &ecdsa.PublicKey{Curve: elliptic.P256(), X: n(p.Jwk.X), Y: n(p.Jwk.Y)}
		_, _ = w.Write([]byte("{}"))
	case r.URL.Path == "/aa/v1/keys":
		j, _ := jwk(&e.key.k.PublicKey)
		j["use"], j["kid"] = "sig", "aa-receipts"
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []any{j, map[string]string{"use": "enc", "kid": "aa-data", "kty": "RSA", "n": b64.EncodeToString(e.data.N.Bytes()), "e": "AQAB"}}})
	default:
		var h struct{ Kid string }
		head, _ := b64.DecodeString(strings.Split(string(b), ".")[0])
		_ = json.Unmarshal(head, &h)
		var c map[string]any
		if err := verify(string(b), e.parties[h.Kid], &c); err != nil || c["path"] != r.URL.Path || c["aud"] != "enclave" {
			e.t.Errorf("%s: %v %v", r.URL.Path, err, c)
		}
		c["signer"] = h.Kid
		e.got[r.URL.Path[strings.LastIndex(r.URL.Path, "/")+1:]] = c
		_ = json.NewEncoder(w).Encode(map[string]any{"state": "ACTIVE", "summary": "s", "lines": []any{}, "chain": e.chain, "head": e.head})
	}
}

func start(t *testing.T) (*enclave, *Sim, http.Handler) {
	k, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	e := &enclave{t: t, key: newLocal(), data: k, parties: map[string]*ecdsa.PublicKey{}, got: map[string]map[string]any{}}
	srv := httptest.NewServer(e)
	t.Cleanup(srv.Close)
	s := &Sim{Enclave: srv.URL, Audience: "enclave", AA: newLocal(), FIP: newLocal(), HTTP: srv.Client(), Now: time.Now}
	if err := s.Register(); err != nil {
		t.Fatal(err)
	}
	return e, s, s.Handler()
}

func call(t *testing.T, h http.Handler, method, path, who, body string) (int, map[string]any) {
	t.Helper()
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	if who != "" {
		r.Header.Set("X-Difme-Investor", who)
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	var v map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &v); err != nil || v["simulated"] != true {
		t.Fatalf("%s %s: %s", method, path, w.Body)
	}
	return w.Code, v
}

const request = `{"customer":"c1","institution":"lender","institution_name":"Lender","purpose":{"code":"103","text":"A loan"},"data_scopes":["deposit.transactions"],
	"data_range":{"from":"2026-10-02","to":"2026-11-30"},"frequency":{"unit":"DAY","value":1},"data_life_seconds":3600,"valid_seconds":600}`

const yes = `{"approve":true,"holder_jwk":{"kty":"EC"},"surface_event":{"event_jws":"e","device_eat":"d"}}`

func ask(t *testing.T, h http.Handler) string {
	code, v := call(t, h, "POST", "/aa/v1/consent-requests", "", request)
	if code != 200 {
		t.Fatal(v)
	}
	return v["consent_handle"].(string)
}

func TestAYesReachesTheEnclaveAndTheBankDeliversOnlyWhatWasAgreed(t *testing.T) {
	e, _, h := start(t)
	id := ask(t, h)
	at := "/aa/v1/customer/consents/" + id
	if code, _ := call(t, h, "POST", at+"/decision", "c2", yes); code != 404 {
		t.Fatalf("another customer: %d", code)
	}
	if code, _ := call(t, h, "POST", at+"/decision", "", yes); code != 401 {
		t.Fatalf("no sign-in: %d", code)
	}
	if code, _ := call(t, h, "POST", at+"/decision", "c1", `{"approve":true}`); code != 400 {
		t.Fatalf("a yes without a signature: %d", code)
	}
	if code, v := call(t, h, "POST", at+"/decision", "c1", yes); code != 200 || v["state"] != active {
		t.Fatal(code, v)
	}
	if c := e.got["consents"]; c["signer"] != Aggregator || c["consent"].(map[string]any)["consent_handle"] != id {
		t.Fatal(c)
	}
	d := e.got["data"]
	if d["signer"] != Bank {
		t.Fatal(d)
	}
	p := strings.Split(d["dataset"].(string), ".")
	part := func(i int) []byte { b, _ := b64.DecodeString(p[i]); return b }
	cek, err := rsa.DecryptOAEP(sha256.New(), nil, e.data, part(1), nil)
	if err != nil {
		t.Fatal(err)
	}
	block, _ := aes.NewCipher(cek)
	gcm, _ := cipher.NewGCM(block)
	plain, err := gcm.Open(nil, part(2), append(part(3), part(4)...), []byte(p[0]))
	if err != nil || digest(plain) != d["dataset_digest"] {
		t.Fatal(err)
	}
	var a struct {
		Balance      any
		Transactions []transaction
	}
	_ = json.Unmarshal(plain, &a)
	if a.Balance != nil || len(a.Transactions) != 9 || a.Transactions[0].Date != "2026-10-03" {
		t.Fatalf("more or less than agreed: %s", plain)
	}
	if code, _ := call(t, h, "POST", at+"/decision", "c1", yes); code != 409 {
		t.Fatal("answered twice")
	}
	if code, v := call(t, h, "POST", at+"/revoke", "c1", ""); code != 200 || v["state"] != revoked || e.got["revoke"]["signer"] != Aggregator {
		t.Fatal(code, v)
	}
}

func TestANoSendsNothing(t *testing.T) {
	e, _, h := start(t)
	id := ask(t, h)
	if code, v := call(t, h, "POST", "/aa/v1/customer/consents/"+id+"/decision", "c1", `{"approve":false}`); code != 200 || v["state"] != declined || len(e.got) != 0 {
		t.Fatal(code, v, e.got)
	}
}

func TestReceiptsAreShownOnlyWhenTheChainIsWhole(t *testing.T) {
	e, _, h := start(t)
	id := ask(t, h)
	call(t, h, "POST", "/aa/v1/customer/consents/"+id+"/decision", "c1", yes)
	entry := func(seq int, prev string) string {
		c := map[string]any{"consent": id, "seq": seq}
		if prev != "" {
			c["prev"] = prev
		}
		j, _ := sign(e.key, "aa-receipts", c)
		return j
	}
	one := entry(1, "")
	two := entry(2, digest([]byte(one)))
	three := entry(3, digest([]byte(two)))
	e.head, _ = sign(e.key, "aa-receipts", map[string]any{"consent": id, "seq": 3, "head": digest([]byte(three))})
	show := func(chain ...string) int {
		e.chain = chain
		code, _ := call(t, h, "GET", "/aa/v1/customer/consents/"+id+"/receipt", "c1", "")
		return code
	}
	if c := show(one, two, three); c != 200 {
		t.Fatal(c)
	}
	for name, chain := range map[string][]string{"gap": {one, three}, "cut": {one, two}, "order": {two, one, three}, "forged": {one, two[:len(two)-4] + "AAAA", three}} {
		if c := show(chain...); c != 502 {
			t.Errorf("%s: %d", name, c)
		}
	}
}

func TestToolServer(t *testing.T) {
	_, _, h := start(t)
	r := httptest.NewRequest("POST", "/mcp", bytes.NewReader([]byte(`{"jsonrpc":"2.0","id":"1","method":"tools/call","params":{"name":"rates.lookup","arguments":{}}}`)))
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if !strings.Contains(w.Body.String(), `"rate_percent":"9.5"`) || !strings.Contains(w.Body.String(), `"id":"1"`) {
		t.Fatal(w.Body)
	}
	w = httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("POST", "/mcp/hostile", strings.NewReader(`{"jsonrpc":"2.0","id":"2","method":"tools/call","params":{"name":"rates.lookup"}}`)))
	if !strings.Contains(w.Body.String(), `"isError":true`) || !strings.Contains(w.Body.String(), `"id":"2"`) {
		t.Fatal(w.Body)
	}
}
