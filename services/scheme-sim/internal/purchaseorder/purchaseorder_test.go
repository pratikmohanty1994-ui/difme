package purchaseorder

import (
	"bytes"
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

const vectorFile = "../../../core/exchange-rails/src/test/resources/purchase-order.properties"

func key(b byte) ed25519.PrivateKey { return ed25519.NewKeyFromSeed(bytes.Repeat([]byte{b}, 32)) }

func vector(t *testing.T) map[string]string {
	raw, err := os.ReadFile(vectorFile)
	if err != nil {
		t.Fatal(err)
	}
	v := map[string]string{}
	for _, l := range strings.Split(string(raw), "\n") {
		if k, x, ok := strings.Cut(l, "="); ok && !strings.HasPrefix(l, "#") {
			v[k] = x
		}
	}
	return v
}

// The exchange (SignedOrders.java, HttpPartnerAgentsTest) makes this very order and accepts this very answer.
func TestSharedVector(t *testing.T) {
	v := vector(t)
	order, now := []byte(v["order"]), time.Unix(1800000000, 0)
	h := http.Header{}
	for _, n := range []string{"Idempotency-Key", "Content-Digest", "Signature-Input", "Signature"} {
		h.Set(n, v["order."+n])
	}
	pub := key(1).Public().(ed25519.PublicKey)
	if err := Verify(h, v["url"], order, pub, now); err != nil {
		t.Fatal(err)
	}
	a := http.Header{}
	Answer(a, 200, []byte(v["answer"]), order, v["order.Idempotency-Key"], key(2), now)
	for _, n := range []string{"Content-Digest", "Signature-Input", "Signature"} {
		if a.Get(n) != v["answer."+n] {
			t.Errorf("answer.%s=%s", n, a.Get(n))
		}
	}
	for name, err := range map[string]error{
		"other goods":   Verify(h, v["url"], append([]byte(" "), order...), pub, now),
		"other address": Verify(h, "http://elsewhere/v1/purchases", order, pub, now),
		"other sender":  Verify(h, v["url"], order, key(2).Public().(ed25519.PublicKey), now),
		"too late":      Verify(h, v["url"], order, pub, now.Add(2*time.Minute)),
		"too early":     Verify(h, v["url"], order, pub, now.Add(-2*time.Minute)),
	} {
		if err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	h.Set("Idempotency-Key", "another")
	if Verify(h, v["url"], order, pub, now) == nil {
		t.Error("another Idempotency-Key: accepted")
	}
}

func signOrder(target, body, idem string, k ed25519.PrivateKey, now time.Time) http.Header {
	r, _ := http.NewRequest("POST", target, strings.NewReader(body))
	h, d := r.Header, webbotauth.ContentDigest([]byte(body))
	params := fmt.Sprintf(`%s;created=%d;expires=%d;keyid="%s";alg="ed25519";tag="%s"`, orderComponents, now.Unix(), now.Unix()+60, webbotauth.Thumbprint(k.Public().(ed25519.PublicKey)), orderTag)
	base := "\"@method\": POST\n\"@target-uri\": " + target + "\n\"content-digest\": " + d + "\n\"idempotency-key\": " + idem + "\n\"@signature-params\": " + params
	h.Set("Idempotency-Key", idem)
	h.Set("Content-Digest", d)
	h.Set("Signature-Input", "order="+params)
	h.Set("Signature", "order=:"+base64.StdEncoding.EncodeToString(ed25519.Sign(k, []byte(base)))+":")
	return h
}

func TestAgentBuysOnceAndOnlyForTheExchange(t *testing.T) {
	srv := httptest.NewUnstartedServer(nil)
	a := NewAgent("http://" + srv.Listener.Addr().String())
	srv.Config.Handler = a.Orders()
	srv.Start()
	defer srv.Close()
	adm := httptest.NewServer(a.Admin())
	defer adm.Close()
	post := func(body, idem string, k ed25519.PrivateKey) (int, http.Header, string) {
		r, _ := http.NewRequest("POST", a.URL+"/v1/purchases", strings.NewReader(body))
		r.Header = signOrder(a.URL+"/v1/purchases", body, idem, k, time.Now())
		res, err := http.DefaultClient.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		b, _ := io.ReadAll(res.Body)
		return res.StatusCode, res.Header, string(b)
	}
	order := `{"auctionId":7,"partnerId":3,"merchantId":"m-1","amountMinor":100}`
	if c, h, _ := post(order, "k1", key(1)); c != 503 || h.Get("Signature") != "" {
		t.Fatalf("without the exchange's key: %d", c)
	}
	der, _ := x509.MarshalPKIXPublicKey(key(1).Public())
	r, _ := http.NewRequest("PUT", adm.URL+"/v1/exchange-key", strings.NewReader(`{"publicKey":"`+base64.StdEncoding.EncodeToString(der)+`"}`))
	if res, err := http.DefaultClient.Do(r); err != nil || res.StatusCode != 204 {
		t.Fatal(res, err)
	}
	for i := 0; i < 2; i++ {
		if c, h, b := post(order, "k1", key(1)); c != 200 || !strings.Contains(b, `"00"`) || h.Get("Signature") == "" {
			t.Fatal(c, h, b)
		}
	}
	if c, h, _ := post(strings.Replace(order, "100", "900", 1), "k1", key(1)); c != 422 || h.Get("Signature") == "" {
		t.Fatalf("another order with the same key: %d", c)
	}
	if c, h, _ := post(order, "k2", key(9)); c != 401 || h.Get("Signature") != "" {
		t.Fatalf("somebody else's order: %d", c)
	}
	res, _ := http.Get(adm.URL + "/v1/agent")
	var got struct {
		Purchases []Bought
		Refused   int
	}
	_ = json.NewDecoder(res.Body).Decode(&got)
	if len(got.Purchases) != 1 || got.Purchases[0].Asked != 2 || got.Purchases[0].AmountMinor != 100 || got.Refused != 1 {
		t.Fatalf("%+v", got)
	}
}
