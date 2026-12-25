package schemesim_test

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acquirer"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/adapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
)

// Two cards share BIN and last four, so their masks are equal: a reversal must still release the right one.
func TestReversalFindsTheCardByFullPANNotItsMask(t *testing.T) {
	n, ad, _ := setup(t)
	future := time.Now().AddDate(2, 0, 0).Format("0601")
	for _, pan := range []string{"4375519999990001", "4375518888880001"} {
		if err := n.PutCard(scheme.Card{PAN: pan, Expiry: future, LimitMinor: 100_000}); err != nil {
			t.Fatal(err)
		}
	}
	a := auth(t, ad, "4375519999990001", future, 10_000)
	b := auth(t, ad, "4375518888880001", future, 20_000)
	if a["approved"] != true || b["approved"] != true {
		t.Fatalf("auths: %v %v", a, b)
	}
	if code, r := post(t, ad.URL+"/v1/reverse", map[string]any{"rrn": b["rrn"], "amountMinor": 20_000}); code != 200 || r["responseCode"] != "00" {
		t.Fatalf("reverse: %v", r)
	}
	ca, _ := n.Card("4375519999990001")
	cb, _ := n.Card("4375518888880001")
	if ca.OutstandingMinor != 10_000 || cb.OutstandingMinor != 0 {
		t.Fatalf("wrong card released: a=%d b=%d", ca.OutstandingMinor, cb.OutstandingMinor)
	}
}

func acq(t *testing.T, key string) (*scheme.Network, *httptest.Server) {
	t.Helper()
	n, _, _ := setup(t)
	l := startISO(t, n)
	srv := httptest.NewServer(acquirer.New(adapter.NewClient(l, 3*time.Second), key).Handler("/dummy-connector"))
	t.Cleanup(srv.Close)
	return n, srv
}

func call(t *testing.T, method, url, key string, body any) (int, map[string]any) {
	t.Helper()
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest(method, url, bytes.NewReader(b))
	req.Header.Set("Content-Type", "application/json")
	if key != "" {
		req.Header.Set("Authorization", key) // as Hyperswitch's test processor sends the connector key
	}
	r, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(r.Body).Decode(&out)
	return r.StatusCode, out
}

func payBody(pan string, amount int64) map[string]any {
	y := time.Now().AddDate(2, 0, 0)
	return map[string]any{"amount": amount, "currency": "INR", "connector": "stripe_test", "return_url": nil,
		"payment_method_data": map[string]any{"card": map[string]any{"name": "T", "number": pan,
			"expiry_month": y.Format("01"), "expiry_year": y.Format("2006"), "cvc": "123"}}}
}

// The processor contract Hyperswitch's test connector speaks, answered by the network's card ledger.
func TestAcquirerServesThePSPProcessorContract(t *testing.T) {
	n, srv := acq(t, "k1")
	base := srv.URL + "/dummy-connector"
	if code, _ := call(t, "POST", base+"/payment", "wrong", payBody("4375510000000001", 1000)); code != 401 {
		t.Fatalf("wrong api-key accepted: %d", code)
	}
	// Also accepted: "Bearer <key>" and an api-key header (cluster run 39: Hyperswitch sends Authorization).
	for _, h := range [][2]string{{"Authorization", "Bearer k1"}, {"api-key", "k1"}} {
		req, _ := http.NewRequest("POST", base+"/payment", bytes.NewReader([]byte(`{"amount":1,"currency":"INR","payment_method_data":{"card":{"number":"4375510000000001","expiry_month":"12","expiry_year":"2099"}}}`)))
		req.Header.Set(h[0], h[1])
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		r.Body.Close()
		if r.StatusCode == 401 {
			t.Fatalf("key in %s refused", h[0])
		}
	}
	code, p := call(t, "POST", base+"/payment", "k1", payBody("4375510000000001", 600_000))
	if code != 200 || p["status"] != "succeeded" || p["payment_method_type"] != "card" || p["currency"] != "INR" {
		t.Fatalf("payment: %d %v", code, p)
	}
	if c, _ := n.Card("4375510000000001"); c.OutstandingMinor != 600_000 {
		t.Fatalf("network hold: %d", c.OutstandingMinor)
	}
	// Over the remaining limit: the network's 51 reaches the PSP as the error code.
	code, d := call(t, "POST", base+"/payment", "k1", payBody("4375510000000001", 500_000))
	if e, _ := d["error"].(map[string]any); code != 400 || e["code"] != "51" || e["message"] != "Insufficient funds" {
		t.Fatalf("decline: %d %v", code, d)
	}
	id := p["id"].(string)
	if code, g := call(t, "GET", base+"/payments/"+id, "k1", nil); code != 200 || g["id"] != id {
		t.Fatalf("sync: %d %v", code, g)
	}
	// Partial refund, then more than what is left is refused (13), and the card's outstanding follows.
	code, r := call(t, "POST", base+"/"+id+"/refund", "k1", map[string]any{"amount": 200_000})
	if code != 200 || r["status"] != "succeeded" || r["refund_amount"] != float64(200_000) || r["payment_amount"] != float64(600_000) {
		t.Fatalf("refund: %d %v", code, r)
	}
	if c, _ := n.Card("4375510000000001"); c.OutstandingMinor != 400_000 {
		t.Fatalf("after refund: %d", c.OutstandingMinor)
	}
	code, over := call(t, "POST", base+"/"+id+"/refund", "k1", map[string]any{"amount": 400_001})
	if e, _ := over["error"].(map[string]any); code != 400 || e["code"] != "13" {
		t.Fatalf("over-refund: %d %v", code, over)
	}
	if code, rs := call(t, "GET", base+"/refunds/"+r["id"].(string), "k1", nil); code != 200 || rs["status"] != "succeeded" {
		t.Fatalf("refund sync: %d %v", code, rs)
	}
	if code, _ := call(t, "GET", base+"/payments/acq_nope", "k1", nil); code != 404 {
		t.Fatalf("unknown payment: %d", code)
	}
	if code, e := call(t, "POST", base+"/payment", "k1", map[string]any{"amount": 100, "currency": "XXX",
		"payment_method_data": payBody("4375510000000001", 1)["payment_method_data"]}); code != 400 {
		t.Fatalf("unknown currency: %d %v", code, e)
	}
}

// A reversal after a partial refund releases only what the refund didn't already give back.
func TestReversalAfterPartialRefundReleasesTheRest(t *testing.T) {
	n, srv := acq(t, "")
	base := srv.URL + "/dummy-connector"
	_, p := call(t, "POST", base+"/payment", "", payBody("4375510000000001", 300_000))
	call(t, "POST", base+"/"+p["id"].(string)+"/refund", "", map[string]any{"amount": 100_000})
	c := adapter.NewClient(isoAddr, 3*time.Second)
	if r, err := c.Reverse(p["id"].(string)[4:], 300_000); err != nil || r.ResponseCode != "00" {
		t.Fatalf("reverse: %v %v", r, err)
	}
	if card, _ := n.Card("4375510000000001"); card.OutstandingMinor != 0 {
		t.Fatalf("outstanding after reversal: %d", card.OutstandingMinor)
	}
}

// A network token payment as Hyperswitch's patched test connector sends it (hyperswitch/0001): the token as the card
// number and its TAVV in the security code. The acquirer forwards the TAVV as the token cryptogram (field 48), so the
// network detokenises and approves against the card; a plain card's security code is still not forwarded.
func TestAcquirerForwardsTheTokenCryptogram(t *testing.T) {
	n, srv := acq(t, "k1")
	tok, err := n.Tokens.Provision("4375510000000001", "HYPERSWITCH")
	if err != nil {
		t.Fatal(err)
	}
	cg, err := n.Tokens.Cryptogram(tok.Number, "HYPERSWITCH", 25_000)
	if err != nil {
		t.Fatal(err)
	}
	body := payBody(tok.Number, 25_000)
	body["payment_method_data"].(map[string]any)["card"].(map[string]any)["cvc"] = cg
	code, p := call(t, "POST", srv.URL+"/dummy-connector/payment", "k1", body)
	if code != 200 || p["status"] != "succeeded" {
		t.Fatalf("token payment: %d %v", code, p)
	}
	if c, _ := n.Card("4375510000000001"); c.OutstandingMinor != 25_000 {
		t.Fatalf("hold on the card behind the token: %d", c.OutstandingMinor)
	}
	// the same cryptogram again: one-time
	if code, _ := call(t, "POST", srv.URL+"/dummy-connector/payment", "k1", body); code == 200 {
		t.Fatal("a token cryptogram was accepted twice")
	}
	// as Hyperswitch's network tokenization sends it: the token service's value without the "TAVV:" prefix
	cg2, _ := n.Tokens.Cryptogram(tok.Number, "HYPERSWITCH", 10_000)
	body = payBody(tok.Number, 10_000)
	body["payment_method_data"].(map[string]any)["card"].(map[string]any)["cvc"] = strings.TrimPrefix(cg2, "TAVV:")
	if code, p := call(t, "POST", srv.URL+"/dummy-connector/payment", "k1", body); code != 200 || p["status"] != "succeeded" {
		t.Fatalf("cryptogram without its prefix: %d %v", code, p)
	}
}

// Stored credentials (Hyperswitch's network-transaction-id MIT): the first, customer-initiated payment on a token
// returns the network transaction id; a later merchant-initiated one names it and carries no cryptogram.
func TestMerchantInitiatedPaymentByNetworkTransactionID(t *testing.T) {
	n, srv := acq(t, "k1")
	tok, _ := n.Tokens.Provision("4375510000000001", "HYPERSWITCH")
	cg, _ := n.Tokens.Cryptogram(tok.Number, "HYPERSWITCH", 1_000)
	body := payBody(tok.Number, 1_000)
	body["payment_method_data"].(map[string]any)["card"].(map[string]any)["cvc"] = cg
	code, p := call(t, "POST", srv.URL+"/dummy-connector/payment", "k1", body)
	ntid, _ := p["network_transaction_id"].(string)
	if code != 200 || ntid == "" {
		t.Fatalf("customer-initiated payment: %d %v", code, p)
	}
	mit := payBody(tok.Number, 2_000)
	mit["payment_method_data"].(map[string]any)["card"].(map[string]any)["cvc"] = ""
	mit["network_transaction_id"] = ntid
	if code, p := call(t, "POST", srv.URL+"/dummy-connector/payment", "k1", mit); code != 200 || p["status"] != "succeeded" {
		t.Fatalf("merchant-initiated payment: %d %v", code, p)
	}
	mit["network_transaction_id"] = "999999999999"
	if code, _ := call(t, "POST", srv.URL+"/dummy-connector/payment", "k1", mit); code == 200 {
		t.Fatal("a merchant-initiated payment with an unknown network transaction id was approved")
	}
	delete(mit, "network_transaction_id")
	if code, _ := call(t, "POST", srv.URL+"/dummy-connector/payment", "k1", mit); code == 200 {
		t.Fatal("a token payment without cryptogram or network transaction id was approved")
	}
}

// Manual capture: a pre-authorisation holds the amount ("authorized"); it is extended (zero-amount pre-auth naming the
// original), captured for at most the hold (0220), and once captured can be neither captured nor voided again. A second
// hold is voided (0400), releasing the card.
func TestAcquirerPreAuthorisationCaptureVoidExtend(t *testing.T) {
	n, srv := acq(t, "k1")
	base := srv.URL + "/dummy-connector"
	pan := "4375510000000001"
	manual := func(amount int64) map[string]any {
		b := payBody(pan, amount)
		b["capture_method"] = "manual"
		code, p := call(t, "POST", base+"/payment", "k1", b)
		if code != 200 || p["status"] != "authorized" || p["amount_captured"] != float64(0) {
			t.Fatalf("pre-auth: %d %v", code, p)
		}
		return p
	}
	p := manual(300_000)
	id := p["id"].(string)
	if c, _ := n.Card(pan); c.OutstandingMinor != 300_000 {
		t.Fatalf("hold: %d", c.OutstandingMinor)
	}
	if code, r := call(t, "POST", base+"/"+id+"/refund", "k1", map[string]any{"amount": 1}); code != 400 {
		t.Fatalf("refund of a hold: %d %v", code, r)
	}
	code, e := call(t, "POST", base+"/"+id+"/extend", "k1", nil)
	if code != 200 || e["extensions"] != float64(1) || e["status"] != "authorized" {
		t.Fatalf("extend: %d %v", code, e)
	}
	if code, o := call(t, "POST", base+"/"+id+"/capture", "k1", map[string]any{"amount_to_capture": 300_001}); code != 400 {
		t.Fatalf("over-capture: %d %v", code, o)
	}
	code, c := call(t, "POST", base+"/"+id+"/capture", "k1", map[string]any{"amount_to_capture": 300_000})
	if code != 200 || c["status"] != "succeeded" || c["amount_captured"] != float64(300_000) {
		t.Fatalf("capture: %d %v", code, c)
	}
	if code, g := call(t, "GET", base+"/payments/"+id, "k1", nil); code != 200 || g["status"] != "succeeded" {
		t.Fatalf("sync: %d %v", code, g)
	}
	for _, op := range []string{"capture", "void", "extend"} {
		if code, x := call(t, "POST", base+"/"+id+"/"+op, "k1", nil); code != 400 {
			t.Fatalf("%s after capture: %d %v", op, code, x)
		}
	}
	q := manual(50_000)
	if code, v := call(t, "POST", base+"/"+q["id"].(string)+"/void", "k1", nil); code != 200 || v["status"] != "cancelled" {
		t.Fatalf("void: %d %v", code, v)
	}
	if c, _ := n.Card(pan); c.OutstandingMinor != 300_000 {
		t.Fatalf("after void the card holds only the captured amount: %d", c.OutstandingMinor)
	}
	if code, x := call(t, "POST", base+"/"+q["id"].(string)+"/capture", "k1", nil); code != 400 {
		t.Fatalf("capture after void: %d %v", code, x)
	}
}

// oneSeller is a VIC role whose only credential was made for one merchant, by name.
type oneSeller struct{ crypto, name string }

func (v oneSeller) AgentAuthorize(_, cryptogram, name, _ string, _ int64) (scheme.AgentInfo, bool, error) {
	if cryptogram != v.crypto {
		return scheme.AgentInfo{}, false, nil
	}
	if name != v.name {
		return scheme.AgentInfo{}, true, fmt.Errorf("merchant %q is not the credential's", name)
	}
	return scheme.AgentInfo{Requestor: "HYPERSWITCH"}, true, nil
}

// A payment facilitator's sellers (ADR-043): each pays under a key of its own, over the real ISO 8583 link the network
// sees the seller's name, and a credential made for one seller is refused at another. No name can be made up.
func TestEachSellerIsKnownToTheNetworkByName(t *testing.T) {
	n, srv := acq(t, "platform")
	tok, err := n.Tokens.Provision("4375510000000001", "HYPERSWITCH")
	if err != nil {
		t.Fatal(err)
	}
	shoes, books := acquirer.SubMerchantKey("platform", "Shoes & Co."), acquirer.SubMerchantKey("platform", "Books")
	pay := func(key string) (int, map[string]any) {
		t.Helper()
		cg, err := n.Tokens.Cryptogram(tok.Number, "HYPERSWITCH", 1000)
		if err != nil {
			t.Fatal(err)
		}
		n.VIC = oneSeller{cg, "Shoes & Co."}
		body := payBody(tok.Number, 1000)
		body["payment_method_data"].(map[string]any)["card"].(map[string]any)["cvc"] = cg
		return call(t, "POST", srv.URL+"/dummy-connector/payment", key, body)
	}
	if code, p := pay(shoes); code != 200 {
		t.Errorf("the seller it was made for: %d %v", code, p)
	}
	if code, p := pay(books); code != 400 || p["error"].(map[string]any)["code"] != "05" {
		t.Errorf("another seller used it: %d %v", code, p)
	}
	// deploy/bootstrap/dev-secrets.sh (seller_key) makes the same keys: the shop's and the marketplace's Secrets hold them
	if k := acquirer.SubMerchantKey("platform", "DIFME shop"); k != "RElGTUUgc2hvcA.d07f31cd48d29ef593a8b3d11808ade1a5ff726d8fdab61d09399ade17825aa4" {
		t.Errorf("not the key the bootstrap script makes: %s", k)
	}
	name, _, _ := strings.Cut(shoes, ".")
	_, mac, _ := strings.Cut(books, ".")
	for _, forged := range []string{name + "." + mac, name, name + ".", "." + mac, "", acquirer.SubMerchantKey("guess", "Shoes & Co.")} {
		if code, _ := pay(forged); code != 401 {
			t.Errorf("forged key %q: %d", forged, code)
		}
	}
}

// A merchant-initiated re-authorisation (delayed shipment): a further pre-authorisation naming an earlier one by its
// network transaction id, without a security code. The network records it as such and refuses one on another card, for
// more than the original, or of a payment already captured.
func TestReauthorisationNamesTheOriginalPreAuthorisation(t *testing.T) {
	n, srv := acq(t, "k1")
	base, pan := srv.URL+"/dummy-connector", "4375510000000001"
	send := func(pan, ntid string, amount int64) (int, map[string]any) {
		b := payBody(pan, amount)
		b["capture_method"] = "manual"
		if ntid != "" {
			b["payment_method_data"].(map[string]any)["card"].(map[string]any)["cvc"] = ""
			b["network_transaction_id"] = ntid
		}
		return call(t, "POST", base+"/payment", "k1", b)
	}
	_, first := send(pan, "", 100_000)
	ntid := first["network_transaction_id"].(string)
	code, again := send(pan, ntid, 100_000)
	if code != 200 || again["status"] != "authorized" || again["network_transaction_id"] == ntid {
		t.Fatalf("re-authorisation: %d %v", code, again)
	}
	var seen bool
	for _, x := range n.Transactions(20) {
		if x.RRN == again["network_transaction_id"] {
			seen = x.MIT == ntid && x.MITReason == scheme.ReasonReauthorisation && x.PreAuth
		}
	}
	if !seen {
		t.Fatal("the network did not record the re-authorisation with its original")
	}
	// the hold it renews is reversed, and a later renewal still names the first authorisation
	if code, v := call(t, "POST", base+"/"+first["id"].(string)+"/void", "k1", nil); code != 200 {
		t.Fatalf("void of the replaced hold: %d %v", code, v)
	}
	if code, third := send(pan, ntid, 100_000); code != 200 {
		t.Fatalf("second re-authorisation: %d %v", code, third)
	}
	if code, over := send(pan, ntid, 100_001); code != 400 || over["code"] == nil && over["error"] == nil {
		t.Fatalf("re-authorisation above the original: %d %v", code, over)
	}
	_, taken := send(pan, "", 5_000)
	if code, c := call(t, "POST", base+"/"+taken["id"].(string)+"/capture", "k1", nil); code != 200 {
		t.Fatalf("capture: %d %v", code, c)
	}
	// straight to the network: the acquirer itself no longer marks these
	a := adapter.NewClient(startISO(t, n), 3*time.Second)
	for name, r := range map[string]struct {
		req  adapter.AuthRequest
		want string
	}{
		"captured original": {adapter.AuthRequest{PAN: pan, OriginalTxnID: taken["network_transaction_id"].(string)}, scheme.InvalidTransaction},
		"another card":      {adapter.AuthRequest{PAN: "4375510000000002", OriginalTxnID: ntid}, scheme.UnableToLocate},
		"unknown original":  {adapter.AuthRequest{PAN: pan, OriginalTxnID: "000000000000"}, scheme.UnableToLocate},
	} {
		q := r.req
		q.AmountMinor, q.Expiry, q.MerchantID, q.PreAuth, q.MITReason = 1_000, "3012", "HYPERSWITCH", true, scheme.ReasonReauthorisation
		if res, err := a.Authorise(q); err != nil || res.ResponseCode != r.want {
			t.Fatalf("%s: %+v %v, want %s", name, res, err, r.want)
		}
	}
}
