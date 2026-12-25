// Package acquirer is the card acquirer behind the PSP simulator (Hyperswitch). Hyperswitch's built-in test
// processor speaks a small JSON contract (POST /payment, GET /payments/{id}, POST /{id}/refund, GET /refunds/{id}) to
// a configurable base URL (connectors.dummyconnector.base_url). This package serves that contract and turns each call
// into ISO 8583 to the card network through the adapter, so PSP payments are approved or declined by the scheme's
// card ledger: PSP → acquirer → network → issuer, with no change to Hyperswitch.
//
// Manual capture (capture_method "manual", sent by the vendored patch hyperswitch/0004): the payment is a
// pre-authorisation (0100, field 25 = 06) holding the amount on the card, answered "authorized". It is then
// captured (POST /{id}/capture: 0220 completion, up to the held amount), voided (POST /{id}/void: 0400 reversal,
// releasing the hold) or extended (POST /{id}/extend: a zero-amount pre-authorisation naming the original in
// fields 37 and 90, asking the issuer to restart the hold's validity).
package acquirer

import (
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/adapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
)

// Network is what the acquirer needs from the ISO adapter client.
type Network interface {
	Authorise(adapter.AuthRequest) (adapter.AuthResult, error)
	Refund(origRRN, pan string, amountMinor int64, currency, merchantID string) (adapter.AuthResult, error)
	Complete(rrn, pan string, amountMinor int64, currency, merchantID string) (adapter.AuthResult, error)
	Extend(rrn, pan, origSTAN, origTransmitted, currency, merchantID string) (adapter.AuthResult, error)
	Reverse(rrn string, amountMinor int64) (adapter.AuthResult, error)
}

// Payment states as the processor contract names them.
const (
	succeeded  = "succeeded"  // captured (a purchase, or a completed pre-authorisation)
	authorized = "authorized" // a pre-authorisation holding the amount
	voided     = "cancelled"  // a pre-authorisation released before capture
)

// ISO 4217 alpha → numeric for the currencies DIFME uses.
var numeric = map[string]string{"INR": "356", "USD": "840", "EUR": "978", "GBP": "826", "SGD": "702", "AED": "784"}

// Reasons for the response codes the network answers (shown by Hyperswitch as the error message).
var reason = map[string]string{
	"05": "Do not honour", "12": "Invalid transaction", "13": "Invalid amount", "14": "Invalid card number", "25": "Original transaction not found",
	"30": "Format error", "51": "Insufficient funds", "54": "Expired card", "57": "Not permitted for this card", "61": "Above the card's limit", "62": "Restricted card", "91": "Issuer unavailable",
}

type payment struct {
	ID, RRN, pan, Currency, Created string
	AmountMinor, RefundedMinor      int64
	Status                          string
	CapturedMinor                   int64
	Extensions                      int
	stan, transmitted               string // of the pre-authorisation: field 90 of an extension
}

// tokenCode: on a network token number, a 3–4 digit CVC is an agent's one-time code (ADR-030), sent as CVV2 for the
// network to check. Card numbers keep today's behaviour (no CVV2 forwarded).
func tokenCode(number, cvc string) string {
	if tokens.IsToken(number) && isCode(cvc) {
		return cvc
	}
	return ""
}

type refund struct {
	ID, Currency, Created, Status string
	PaymentMinor, RefundMinor     int64
}

// Acquirer keeps the payments it acquired (in memory: a simulator; the network holds the authoritative card ledger).
type Acquirer struct {
	net      Network
	apiKey   string // when set, the connector account's key must match (Authorization header, as Hyperswitch sends it)
	mu       sync.Mutex
	payments map[string]*payment
	refunds  map[string]*refund
	order    []string // payment ids, oldest first, for the size bound
	keep     int
}

func New(n Network, apiKey string) *Acquirer {
	return &Acquirer{net: n, apiKey: apiKey, payments: map[string]*payment{}, refunds: map[string]*refund{}, keep: 100_000}
}

type card struct {
	Number      string `json:"number"`
	ExpiryMonth string `json:"expiry_month"`
	ExpiryYear  string `json:"expiry_year"`
	// For a network token payment (Hyperswitch payment_method_data.network_token, vendored patch
	// hyperswitch/0003) the token's cryptogram arrives here; a TAVV goes to the network as the token cryptogram (field
	// 48). A plain card's security code is not forwarded (unchanged behaviour).
	CVC string `json:"cvc"`
}

// Handler serves the processor contract under prefix (e.g. "/dummy-connector").
func (a *Acquirer) Handler(prefix string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST "+prefix+"/payment", a.auth(a.pay))
	mux.HandleFunc("GET "+prefix+"/payments/{id}", a.auth(a.getPayment))
	mux.HandleFunc("POST "+prefix+"/{id}/refund", a.auth(a.refund))
	mux.HandleFunc("GET "+prefix+"/refunds/{id}", a.auth(a.getRefund))
	mux.HandleFunc("POST "+prefix+"/{id}/capture", a.auth(a.capture))
	mux.HandleFunc("POST "+prefix+"/{id}/void", a.auth(a.void))
	mux.HandleFunc("POST "+prefix+"/{id}/extend", a.auth(a.extend))
	return mux
}

// SubMerchantKey is the connector key of one seller of a payment facilitator (ADR-043): the seller's name, bound to
// the facilitator's own key, which it does not reveal. A payment under it goes to the network in the seller's name, so
// a credential made for one seller is refused at another.
func SubMerchantKey(facilitator, name string) string {
	m := hmac.New(sha256.New, []byte(facilitator))
	m.Write([]byte("sub-merchant:" + name))
	return base64.RawURLEncoding.EncodeToString([]byte(name)) + "." + hex.EncodeToString(m.Sum(nil))
}

// merchant is who a connector key stands for: the facilitator itself ("") or one of its sellers.
func (a *Acquirer) merchant(r *http.Request) (name string, ok bool) {
	got := connectorKey(r)
	if a.apiKey == "" || subtle.ConstantTimeCompare([]byte(got), []byte(a.apiKey)) == 1 {
		return "", true
	}
	enc, _, _ := strings.Cut(got, ".")
	b, err := base64.RawURLEncoding.DecodeString(enc)
	if err != nil || len(b) == 0 || subtle.ConstantTimeCompare([]byte(got), []byte(SubMerchantKey(a.apiKey, string(b)))) != 1 {
		return "", false
	}
	return string(b), true
}

// connectorKey: Hyperswitch's test processor sends the connector account's key as the raw Authorization header value
// (its dummy connector's get_auth_header; cluster run 39 got 401 here while checking only "api-key"). "Bearer <key>"
// and an api-key header are accepted too.
func connectorKey(r *http.Request) string {
	if k := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "); k != "" {
		return k
	}
	return r.Header.Get("api-key")
}

func (a *Acquirer) auth(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if _, ok := a.merchant(r); !ok {
			fail(w, 401, "IR_01", "Unauthorised", "connector key does not match")
			return
		}
		h(w, r)
	}
}

func (a *Acquirer) pay(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Amount            int64  `json:"amount"`
		Currency          string `json:"currency"`
		PaymentMethodData struct {
			Card *card `json:"card"`
		} `json:"payment_method_data"`
		// a merchant-initiated payment on stored credentials: the network transaction id of the first payment
		NetworkTransactionID string `json:"network_transaction_id"`
		CaptureMethod        string `json:"capture_method"` // "manual": a pre-authorisation, captured later
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&req); err != nil {
		fail(w, 400, "30", reason["30"], "body is not the processor's payment request")
		return
	}
	c := req.PaymentMethodData.Card
	cur, known := numeric[strings.ToUpper(req.Currency)]
	switch {
	case c == nil:
		fail(w, 400, "30", "Only card payments are acquired here", "")
		return
	case !known:
		fail(w, 400, "30", "Unsupported currency "+req.Currency, "")
		return
	case req.Amount <= 0:
		fail(w, 400, "13", reason["13"], "")
		return
	}
	year := c.ExpiryYear
	if len(year) == 4 {
		year = year[2:]
	}
	month := c.ExpiryMonth
	if len(month) == 1 {
		month = "0" + month
	}
	manual := strings.EqualFold(req.CaptureMethod, "manual")
	name, _ := a.merchant(r)
	pan := strings.ReplaceAll(c.Number, " ", "")
	mitReason := ""
	if manual && a.preAuthOn(req.NetworkTransactionID, pan) {
		mitReason = scheme.ReasonReauthorisation
	}
	res, err := a.net.Authorise(adapter.AuthRequest{PAN: strings.ReplaceAll(c.Number, " ", ""), Expiry: year + month,
		AmountMinor: req.Amount, Currency: cur, MCC: "5999", MerchantID: "HYPERSWITCH", MerchantName: name, TerminalID: "PSP00001", Capture: !manual, PreAuth: manual,
		Cryptogram: tokenCryptogram(strings.ReplaceAll(c.Number, " ", ""), c.CVC), CVV2: tokenCode(strings.ReplaceAll(c.Number, " ", ""), c.CVC),
		OriginalTxnID: req.NetworkTransactionID, MITReason: mitReason})
	if err != nil {
		fail(w, 502, "91", reason["91"], err.Error())
		return
	}
	if !res.Approved {
		fail(w, 400, res.ResponseCode, reason[res.ResponseCode], "declined by the card network (ISO 8583 field 39 = "+res.ResponseCode+")")
		return
	}
	p := &payment{ID: "acq_" + res.RRN, RRN: res.RRN, pan: strings.ReplaceAll(c.Number, " ", ""), Currency: strings.ToUpper(req.Currency),
		Created: time.Now().UTC().Format(time.RFC3339), AmountMinor: req.Amount, Status: succeeded, CapturedMinor: req.Amount}
	if manual {
		p.Status, p.CapturedMinor, p.stan, p.transmitted = authorized, 0, res.STAN, res.Transmitted
	}
	a.mu.Lock()
	a.payments[p.ID] = p
	a.order = append(a.order, p.ID)
	if len(a.order) > a.keep {
		delete(a.payments, a.order[0])
		a.order = a.order[1:]
	}
	a.mu.Unlock()
	writeJSON(w, 200, paymentBody(p))
}

// preAuthOn says whether a network transaction id names a pre-authorisation of this acquirer on the card, so that a
// further one naming it is a re-authorisation (the hold it renews may already be reversed, never captured).
func (a *Acquirer) preAuthOn(rrn, pan string) bool {
	if rrn == "" {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	p, ok := a.payments["acq_"+rrn]
	return ok && p.pan == pan && p.stan != "" && p.CapturedMinor == 0
}

func paymentBody(p *payment) map[string]any {
	return map[string]any{"status": p.Status, "id": p.ID, "amount": p.AmountMinor, "currency": p.Currency, "created": p.Created,
		"payment_method_type": "card", "next_action": nil, "network_transaction_id": p.RRN, "amount_captured": p.CapturedMinor,
		"extensions": p.Extensions}
}

// preAuth finds a pre-authorisation still holding its amount; a.mu is held while the network answers, so two
// captures (or a capture and a void) of the same hold cannot cross.
func (a *Acquirer) preAuth(w http.ResponseWriter, r *http.Request) (*payment, bool) {
	p, ok := a.payments[r.PathValue("id")]
	switch {
	case !ok:
		fail(w, 404, "25", reason["25"], "")
	case p.Status != authorized:
		fail(w, 400, "12", reason["12"], "the payment is "+p.Status+", not a pre-authorisation holding its amount")
	default:
		return p, true
	}
	return nil, false
}

// capture completes the pre-authorisation (0220) for the amount asked (default: the whole hold, never more).
func (a *Acquirer) capture(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Amount int64 `json:"amount_to_capture"`
	}
	_ = json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&req)
	a.mu.Lock()
	defer a.mu.Unlock()
	p, ok := a.preAuth(w, r)
	if !ok {
		return
	}
	amount := req.Amount
	if amount <= 0 {
		amount = p.AmountMinor
	}
	if amount > p.AmountMinor {
		fail(w, 400, "13", reason["13"], "more than the pre-authorised amount")
		return
	}
	res, err := a.net.Complete(p.RRN, p.pan, amount, numeric[p.Currency], "HYPERSWITCH")
	if err != nil {
		fail(w, 502, "91", reason["91"], err.Error())
		return
	}
	if !res.Approved {
		fail(w, 400, res.ResponseCode, reason[res.ResponseCode], "completion declined by the card network (field 39 = "+res.ResponseCode+")")
		return
	}
	p.Status, p.CapturedMinor = succeeded, amount
	writeJSON(w, 200, paymentBody(p))
}

// void reverses the pre-authorisation (0400), releasing the hold on the card.
func (a *Acquirer) void(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	defer a.mu.Unlock()
	p, ok := a.preAuth(w, r)
	if !ok {
		return
	}
	res, err := a.net.Reverse(p.RRN, p.AmountMinor)
	if err != nil {
		fail(w, 502, "91", reason["91"], err.Error())
		return
	}
	if !res.Approved {
		fail(w, 400, res.ResponseCode, reason[res.ResponseCode], "reversal declined by the card network")
		return
	}
	p.Status = voided
	writeJSON(w, 200, paymentBody(p))
}

// extend asks the issuer, through the network, to restart the hold's validity (a zero-amount pre-authorisation).
// A decline leaves the hold as it was: the caller decides (DIFME's escrow captures early, ADR-018).
func (a *Acquirer) extend(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	defer a.mu.Unlock()
	p, ok := a.preAuth(w, r)
	if !ok {
		return
	}
	res, err := a.net.Extend(p.RRN, p.pan, p.stan, p.transmitted, numeric[p.Currency], "HYPERSWITCH")
	if err != nil {
		fail(w, 502, "91", reason["91"], err.Error())
		return
	}
	if !res.Approved {
		fail(w, 400, res.ResponseCode, reason[res.ResponseCode], "extension declined by the card network (field 39 = "+res.ResponseCode+")")
		return
	}
	p.Extensions++
	writeJSON(w, 200, paymentBody(p))
}

func (a *Acquirer) getPayment(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	p, ok := a.payments[r.PathValue("id")]
	a.mu.Unlock()
	if !ok {
		fail(w, 404, "25", reason["25"], "")
		return
	}
	writeJSON(w, 200, paymentBody(p))
}

func (a *Acquirer) refund(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Amount int64 `json:"amount"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&req); err != nil || req.Amount <= 0 {
		fail(w, 400, "13", reason["13"], "a positive amount is required")
		return
	}
	a.mu.Lock()
	p, ok := a.payments[r.PathValue("id")]
	a.mu.Unlock()
	if !ok {
		fail(w, 404, "25", reason["25"], "")
		return
	}
	if p.Status != succeeded {
		fail(w, 400, "12", reason["12"], "only a captured payment is refunded (void a pre-authorisation instead)")
		return
	}
	res, err := a.net.Refund(p.RRN, p.pan, req.Amount, numeric[p.Currency], "HYPERSWITCH")
	if err != nil {
		fail(w, 502, "91", reason["91"], err.Error())
		return
	}
	if !res.Approved {
		fail(w, 400, res.ResponseCode, reason[res.ResponseCode], "refund declined by the card network")
		return
	}
	rf := &refund{ID: "acr_" + res.RRN, Currency: p.Currency, Created: time.Now().UTC().Format(time.RFC3339), Status: "succeeded",
		PaymentMinor: p.AmountMinor, RefundMinor: req.Amount}
	a.mu.Lock()
	p.RefundedMinor += req.Amount
	a.refunds[rf.ID] = rf
	if len(a.refunds) > a.keep {
		a.refunds = map[string]*refund{rf.ID: rf}
	}
	a.mu.Unlock()
	writeJSON(w, 200, refundBody(rf))
}

func refundBody(rf *refund) map[string]any {
	return map[string]any{"id": rf.ID, "status": rf.Status, "currency": rf.Currency, "created": rf.Created,
		"payment_amount": rf.PaymentMinor, "refund_amount": rf.RefundMinor}
}

func (a *Acquirer) getRefund(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	rf, ok := a.refunds[r.PathValue("id")]
	a.mu.Unlock()
	if !ok {
		fail(w, 404, "25", reason["25"], "")
		return
	}
	writeJSON(w, 200, refundBody(rf))
}

func fail(w http.ResponseWriter, status int, code, message, why string) {
	body := map[string]any{"code": code, "message": message}
	if why != "" {
		body["reason"] = why
	}
	writeJSON(w, status, map[string]any{"error": body})
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

// tokenCryptogram is the token cryptogram a network token payment carries ("TAVV:..."), else "".
// tokenCryptogram: the cryptogram a token payment carries in the card's CVC position. Hyperswitch's network
// tokenization hands the connector the token service's cryptogram value without its "TAVV:" prefix (ntadapter strips
// it), so on a network token any CVC that isn't a 3–4 digit code is a TAVV. A 3–4 digit CVC on a token stays a CVV2:
// an agent's one-time code (ADR-030), checked by the network.
func tokenCryptogram(number, cvc string) string {
	switch {
	case strings.HasPrefix(cvc, "TAVV:"):
		return cvc
	case cvc != "" && tokens.IsToken(number) && !isCode(cvc):
		return "TAVV:" + cvc
	}
	return ""
}

func isCode(s string) bool {
	if len(s) < 3 || len(s) > 4 {
		return false
	}
	for _, r := range s {
		if r < '0' || r > '9' {
			return false
		}
	}
	return true
}
