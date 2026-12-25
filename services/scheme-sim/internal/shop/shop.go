// Package shop is "DIFME shop", a demo merchant for agentic commerce (ADR-030 steps 5 and 6). It takes payments the
// three ways AI agents buy, every agent request signed (RFC 9421 / Web Bot Auth, checked against the card network's
// agent registry), and charges through the merchant's PSP (Hyperswitch) as an ordinary card payment:
//
//   - UCP checkout (API agents): GET /.well-known/ucp, POST /ucp/checkout-sessions, GET|PUT …/{id},
//     POST …/{id}/complete with a network-token instrument from the agent's credential provider (DIFME's agent PSP).
//     The agent gives the shipping address (the shopper's) per purchase, on the session or at complete: it is not part
//     of the buyer's mandate; without one the session stays "incomplete". An agent may name the card it pays with
//     ("card_offer", offers.go): the shop's bank offer for that card comes off the total, and only that card may pay.
//     Discount codes go in "discounts": {"codes"} (UCP's discount extension): the first that applies comes off first.
//   - MPP (HTTP 402, machine payments): GET /api/insights answers 402 with a Payment challenge; the agent retries with
//     "Authorization: Payment <credential>" (a network token and cryptogram), the shop charges and answers 200 with
//     a Payment-Receipt.
//   - Card form (browser agents): GET /checkout renders a card form; the agent types the network token, its expiry and
//     the one-time 3-digit code its PSP got from the network; POST /checkout/pay charges it.
//
// Orders and sessions are in memory.
package shop

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"html/template"
	"io"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/idempotency"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

type Item struct {
	ID, Title string
	Price     int64  // minor units, INR
	Category  string // for coupons that name one
	Delivery  int64  // what the shop charges to deliver it, on top of the price
}

var Catalog = []Item{{ID: "shoes-run-01", Title: "Running shoes", Price: 12500}, {ID: "socks-03", Title: "Running socks (3 pairs)", Price: 4000},
	{ID: "bottle-750", Title: "Steel bottle 750 ml", Price: 2500}}

// items is what the shop sells: Config.Items, or Catalog.
func (s *Shop) items() []Item {
	if len(s.cfg.Items) > 0 {
		return s.cfg.Items
	}
	return Catalog
}

func (s *Shop) item(id string) (Item, bool) {
	for _, i := range s.items() {
		if i.ID == id {
			return i, true
		}
	}
	return Item{}, false
}

type Config struct {
	PublicURL string // e.g. http://shop.difme.local:18312
	Name      string // the merchant name agents' mandates name ("DIFME shop")
	PSP       *Hyperswitch
	Verifier  *webbotauth.Verifier
	// RequireAgentSignature refuses unsigned requests on the agent endpoints (UCP, MPP); the card form is for people
	// too, so there a signature is checked when present and recorded.
	RequireAgentSignature bool
	// MPPKey: credentials for MPP arrive encrypted to it (the MPP card Server Enabler); without one, a key in this
	// process (development only).
	MPPKey *MPPKey
	// ThreeDS authenticates what is typed into the card form before it is charged (3-D Secure); nil: no authentication.
	ThreeDS *ThreeDS
	// AgentPayURL is the credential provider of the dev.difme.agentpay payment handler (DIFME's agent PSP): its
	// handler spec, and where the shop sends order events for orders paid with its credentials.
	AgentPayURL string
	HTTP        *http.Client
	// Items replace Catalog; Offers are the card offers the shop runs with banks and Coupons the codes it takes
	// (LoadCatalog reads all three).
	Items   []Item
	Offers  []Offer
	Coupons []Coupon
}

type line struct {
	Item     Item `json:"item"`
	Quantity int  `json:"quantity"`
}

// Address is where an order goes, given by the buying agent at each purchase (the shopper's address: it is not part
// of the buyer's mandate). Fields as the W3C Payment Request ContactAddress, which AP2's PaymentRequest uses.
type Address struct {
	Recipient   string   `json:"recipient"`
	AddressLine []string `json:"address_line"`
	City        string   `json:"city"`
	Region      string   `json:"region,omitempty"`
	PostalCode  string   `json:"postal_code"`
	Country     string   `json:"country"`
	Phone       string   `json:"phone,omitempty"`
}

func (a *Address) valid() bool {
	return a != nil && strings.TrimSpace(a.Recipient) != "" && len(a.AddressLine) > 0 && strings.TrimSpace(a.AddressLine[0]) != "" &&
		strings.TrimSpace(a.City) != "" && strings.TrimSpace(a.PostalCode) != "" && len(a.Country) == 2
}

type session struct {
	ID, Status, Agent, OrderID, Payment string
	Lines                               []line
	Ship                                *Address
	Created                             time.Time
	CardBIN                             string            // the card the agent said it pays with ("card_offer"), if it said
	Offer                               *Offer            // the card offer that applies to it
	Codes                               []string          // the discount codes the agent sent (UCP discount extension)
	Coupon                              *Coupon           // the one of them that applies
	Attribution                         map[string]string // who sent the buyer (UCP "attribution"); the shop's record only, never priced on
}

func validAttribution(a map[string]string) bool {
	if len(a) > 20 {
		return false
	}
	for k, v := range a {
		if k == "" || len(k) > 64 || len(v) > 256 {
			return false
		}
	}
	return true
}

// status is ready_for_complete once the session has a shipping address, incomplete before.
func (se *session) ready() {
	if se.Ship.valid() {
		se.Status = "ready_for_complete"
	} else {
		se.Status = "incomplete"
	}
}

func (s *session) subtotal() int64 {
	var t int64
	for _, l := range s.Lines {
		t += l.Item.Price * int64(l.Quantity)
	}
	return t
}

// couponOff is what the discount code takes off the lines it is for.
func (s *session) couponOff() int64 {
	if s.Coupon == nil {
		return 0
	}
	return s.Coupon.off(s.Lines)
}

// offerOff is what the card offer takes off, worked out after the coupon.
func (s *session) offerOff() int64 {
	if s.Offer == nil {
		return 0
	}
	return s.Offer.discount(s.subtotal() - s.couponOff())
}

func (s *session) discount() int64 { return s.couponOff() + s.offerOff() }

// delivery is the dearest line's charge: one order, one delivery.
func (s *session) delivery() int64 {
	var d int64
	for _, l := range s.Lines {
		d = max(d, l.Item.Delivery)
	}
	return d
}

func (s *session) total() int64 { return s.subtotal() - s.discount() + s.delivery() }

type Shop struct {
	cfg  Config
	mu   sync.Mutex
	sess map[string]*session
	mpp  map[string]int64 // open 402 challenges: id -> amount
	idem *idempotency.Store
}

func New(cfg Config) *Shop {
	if cfg.Name == "" {
		cfg.Name = "DIFME shop"
	}
	if cfg.MPPKey == nil {
		slog.Warn("shop: MPP key in this process (development only)")
		cfg.MPPKey = LocalMPPKey()
	}
	return &Shop{cfg: cfg, sess: map[string]*session{}, mpp: map[string]int64{}, idem: idempotency.New(24 * time.Hour)}
}

func rid(p string) string {
	b := make([]byte, 10)
	_, _ = rand.Read(b)
	return p + hex.EncodeToString(b)
}

func money(m int64) string { return fmt.Sprintf("%d.%02d", m/100, m%100) }

// agent checks the request's agent signature: ("", nil) when unsigned and not required.
func (s *Shop) agent(r *http.Request, required bool) (string, error) {
	if s.cfg.Verifier == nil {
		return "", nil
	}
	signed, id, tag, err := s.cfg.Verifier.Verify(r)
	switch {
	case err != nil:
		slog.Info("shop: agent request refused", "code", webbotauth.CodeOf(err), "agent", id, "path", r.URL.Path, "why", err)
		return "", err
	case !signed && required:
		return "", &webbotauth.Refusal{Code: webbotauth.CodeRequired, Msg: "agent signature required (RFC 9421 / Web Bot Auth)"}
	case signed:
		slog.Info("shop: agent request verified", "agent", id, "tag", tag, "path", r.URL.Path)
	}
	return id, nil
}

// agentRoute checks the agent signature first, then (idem) makes the endpoint idempotent per Idempotency-Key in the
// verified agent's own key space, then runs h with the agent's id ("" for an unsigned request where none is required).
func (s *Shop) agentRoute(required, idem bool, h func(http.ResponseWriter, *http.Request, string)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		a, err := s.agent(r, required)
		if err != nil {
			refuseAgent(w, err)
			return
		}
		inner := func(w http.ResponseWriter, r *http.Request) { h(w, r, a) }
		if idem {
			s.idem.Wrap(func(*http.Request) string { return "agent:" + a }, inner)(w, r)
			return
		}
		inner(w, r)
	}
}

// refuseAgent answers a refused agent request: 401 (403 for an agent its registry paused or revoked) with the code.
func refuseAgent(w http.ResponseWriter, err error) {
	writeJSON(w, webbotauth.StatusOf(err), map[string]any{"error": map[string]string{"code": webbotauth.CodeOf(err), "message": err.Error()}})
}

func (s *Shop) view(se *session) map[string]any {
	lines := []map[string]any{}
	for i, l := range se.Lines {
		lines = append(lines, map[string]any{"id": fmt.Sprintf("li_%d", i+1), "item": map[string]any{"id": l.Item.ID, "title": l.Item.Title, "price": l.Item.Price},
			"quantity": l.Quantity, "totals": []any{map[string]any{"type": "subtotal", "amount": l.Item.Price * int64(l.Quantity)}}})
	}
	totals := []any{map[string]any{"type": "subtotal", "amount": se.subtotal()}}
	if d := se.discount(); d > 0 {
		totals = append(totals, map[string]any{"type": "discount", "amount": d})
	}
	if d := se.delivery(); d > 0 {
		totals = append(totals, map[string]any{"type": "fulfillment", "display_text": "Delivery", "amount": d})
	}
	totals = append(totals, map[string]any{"type": "total", "amount": se.total()})
	v := map[string]any{"id": se.ID, "status": se.Status, "currency": "INR", "line_items": lines, "totals": totals,
		"merchant": map[string]any{"name": s.cfg.Name, "id": "HYPERSWITCH"}, "payment": map[string]any{"handlers": []any{s.handler()}}}
	if se.CardBIN != "" {
		co := map[string]any{"issuer_bin": se.CardBIN, "simulated": true}
		if se.Offer != nil {
			co["applied"] = map[string]any{"id": se.Offer.ID, "title": fmt.Sprintf("%s cards: %d%% off, up to %s", se.Offer.Bank, se.Offer.Pct, money(se.Offer.CapMinor)),
				"amount": se.offerOff()}
		}
		v["card_offer"] = co
	}
	msgs := []any{}
	if len(se.Codes) > 0 {
		applied := []any{}
		for _, c := range se.Codes {
			if se.Coupon != nil && strings.EqualFold(c, se.Coupon.Code) {
				applied = append(applied, map[string]any{"code": se.Coupon.Code, "title": "Coupon " + se.Coupon.Code, "amount": se.couponOff()})
			} else {
				msgs = append(msgs, map[string]any{"type": "warning", "code": "discount_code_invalid", "path": "$.discounts.codes", "content": "the code " + c + " doesn't apply to this order"})
			}
		}
		v["discounts"] = map[string]any{"codes": se.Codes, "applied": applied}
	}
	if se.Ship != nil {
		v["shipping_address"] = se.Ship
	}
	if se.Status == "incomplete" {
		msgs = append(msgs, map[string]any{"type": "error", "code": "missing", "path": "$.shipping_address", "content": "a shipping address is needed (recipient, address_line, city, postal_code, country)"})
	}
	if len(msgs) > 0 {
		v["messages"] = msgs
	}
	if se.OrderID != "" {
		v["order"] = map[string]any{"id": se.OrderID, "payment_id": se.Payment}
	}
	return v
}

// handler is the shop's UCP payment handler, dev.difme.agentpay: network-token credentials from the buyer's agentic
// credential provider (DIFME's agent PSP), one per checkout; the shop reports each order back to it.
func (s *Shop) handler() map[string]any {
	h := map[string]any{"id": handlerID, "name": handlerID, "version": "2026-01-01",
		"config": map[string]any{"networks": []string{"visa"}, "requires": []string{"token", "exp_month", "exp_year", "cryptogram", "reference"}}}
	if s.cfg.AgentPayURL != "" {
		h["spec"] = strings.TrimSuffix(s.cfg.AgentPayURL, "/") + "/ucp/handlers/" + handlerID
	}
	return h
}

const handlerID = "dev.difme.agentpay"

// orderEvent tells the handler's credential provider what became of an order paid with its credential (three tries).
func (s *Shop) orderEvent(ref, checkout, order, status string) {
	if s.cfg.AgentPayURL == "" || ref == "" {
		return
	}
	b, _ := json.Marshal(map[string]string{"credential_reference": ref, "checkout_id": checkout, "order_id": order, "merchant": s.cfg.Name, "status": status})
	c := s.cfg.HTTP
	if c == nil {
		c = &http.Client{Timeout: 10 * time.Second}
	}
	for i, wait := range []time.Duration{0, 2 * time.Second, 5 * time.Second} {
		time.Sleep(wait)
		r, err := c.Post(strings.TrimSuffix(s.cfg.AgentPayURL, "/")+"/ucp/handlers/"+handlerID+"/order-events", "application/json", bytes.NewReader(b))
		if err == nil {
			r.Body.Close()
			if r.StatusCode < 300 {
				slog.Info("shop: order event", "order", order, "status", status, "credential", ref)
				return
			}
			err = fmt.Errorf("HTTP %d", r.StatusCode)
		}
		slog.Warn("shop: order event not taken", "order", order, "try", i+1, "why", err)
	}
}

func (s *Shop) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	mux.HandleFunc("GET /.well-known/ucp", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{"ucp": map[string]any{"version": "2026-01-01",
			"services": map[string]any{"dev.ucp.shopping": map[string]any{"version": "2026-01-01", "rest": map[string]any{"endpoint": strings.TrimSuffix(s.cfg.PublicURL, "/") + "/ucp"}}},
			"capabilities": []any{map[string]any{"name": "dev.ucp.shopping.checkout", "version": "2026-01-01"},
				map[string]any{"name": "dev.ucp.shopping.discount", "version": "2026-01-01", "extends": "dev.ucp.shopping.checkout"}}},
			"payment": map[string]any{"handlers": []any{s.handler()}},
			"signing": map[string]any{"agents": "RFC 9421 Web Bot Auth required; keys from the card network's agent registry"},
			"openapi": strings.TrimSuffix(s.cfg.PublicURL, "/") + "/openapi.json"})
	})
	mux.HandleFunc("POST /ucp/checkout-sessions", s.agentRoute(s.cfg.RequireAgentSignature, true, func(w http.ResponseWriter, r *http.Request, a string) {
		var q struct {
			LineItems []struct {
				Item     struct{ ID string } `json:"item"`
				Quantity int                 `json:"quantity"`
			} `json:"line_items"`
			Ship      *Address `json:"shipping_address"`
			CardOffer *struct {
				IssuerBIN string `json:"issuer_bin"`
			} `json:"card_offer"`
			Discounts struct {
				Codes []string `json:"codes"`
			} `json:"discounts"`
			Attribution map[string]string `json:"attribution"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&q) != nil || len(q.LineItems) == 0 {
			writeJSON(w, 400, map[string]string{"error": "line_items required"})
			return
		}
		if q.CardOffer != nil && !validBIN(q.CardOffer.IssuerBIN) {
			writeJSON(w, 400, map[string]string{"error": "card_offer.issuer_bin is the card's first six digits"})
			return
		}
		if !validCodes(q.Discounts.Codes) {
			writeJSON(w, 400, map[string]string{"error": "discounts.codes: at most 5 short codes"})
			return
		}
		if !validAttribution(q.Attribution) {
			writeJSON(w, 400, map[string]string{"error": "attribution: at most 20 short parameters"})
			return
		}
		se := &session{ID: rid("cs_"), Agent: a, Ship: q.Ship, Created: time.Now(), Attribution: q.Attribution, Codes: q.Discounts.Codes}
		se.ready()
		for _, li := range q.LineItems {
			it, ok := s.item(li.Item.ID)
			if !ok || li.Quantity <= 0 || li.Quantity > 10 {
				writeJSON(w, 400, map[string]string{"error": "unknown item or quantity: " + li.Item.ID})
				return
			}
			se.Lines = append(se.Lines, line{Item: it, Quantity: li.Quantity})
		}
		if q.CardOffer != nil {
			se.CardBIN = q.CardOffer.IssuerBIN
		}
		se.price(s.cfg)
		s.mu.Lock()
		s.sess[se.ID] = se
		v := s.view(se)
		s.mu.Unlock()
		writeJSON(w, 201, v)
	}))
	mux.HandleFunc("GET /ucp/checkout-sessions/{id}", s.agentRoute(s.cfg.RequireAgentSignature, false, func(w http.ResponseWriter, r *http.Request, _ string) {
		s.mu.Lock()
		defer s.mu.Unlock()
		se, ok := s.sess[r.PathValue("id")]
		if !ok {
			writeJSON(w, 404, map[string]string{"error": "no such checkout"})
			return
		}
		writeJSON(w, 200, s.view(se))
	}))
	mux.HandleFunc("POST /ucp/checkout-sessions/{id}/complete", s.agentRoute(s.cfg.RequireAgentSignature, true, func(w http.ResponseWriter, r *http.Request, a string) {
		var q struct {
			Payment struct {
				HandlerID  string     `json:"handler_id"`
				Credential Credential `json:"credential"`
			} `json:"payment_data"`
			Ship *Address `json:"shipping_address"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&q) != nil || q.Payment.HandlerID != handlerID {
			writeJSON(w, 400, map[string]string{"error": "payment_data with handler_id " + handlerID + " required"})
			return
		}
		s.mu.Lock()
		se, ok := s.sess[r.PathValue("id")]
		if ok && se.Status == "incomplete" && q.Ship != nil {
			se.Ship = q.Ship
			se.ready()
		}
		if ok && se.Status == "incomplete" {
			v := s.view(se)
			s.mu.Unlock()
			writeJSON(w, 409, map[string]any{"error": "shipping_address required", "checkout": v})
			return
		}
		if ok && se.Status != "ready_for_complete" {
			ok = false
		}
		if ok && se.Offer != nil && q.Payment.Credential.IssuerBIN != se.CardBIN {
			v := s.view(se)
			s.mu.Unlock()
			writeJSON(w, 409, map[string]any{"error": map[string]string{"code": "card_offer_mismatch",
				"message": "the card offer on this checkout is for cards of BIN " + se.CardBIN + "; the credential is from another card"}, "checkout": v})
			return
		}
		var total int64
		if ok {
			se.Status, total = "complete_in_progress", se.total()
		}
		s.mu.Unlock()
		if !ok {
			writeJSON(w, 409, map[string]string{"error": "checkout not ready (unknown, completed or in progress)"})
			return
		}
		pay, err := s.cfg.PSP.ChargeNetworkToken(total, "INR", q.Payment.Credential, "UCP checkout "+r.PathValue("id")+" agent "+a)
		s.mu.Lock()
		defer s.mu.Unlock()
		if err != nil {
			se.Status = "ready_for_complete"
			writeJSON(w, 402, map[string]any{"error": err.Error(), "checkout": s.view(se)})
			return
		}
		se.Status, se.OrderID, se.Payment = "completed", rid("ord_"), pay
		slog.Info("shop: UCP order", "order", se.OrderID, "agent", a, "amount", total, "payment", pay, "sent_by", se.Attribution["source"], "click", se.Attribution["click_id"], "ship_to", se.Ship.City+" "+se.Ship.PostalCode)
		go s.orderEvent(q.Payment.Credential.Reference, se.ID, se.OrderID, "completed")
		writeJSON(w, 200, s.view(se))
	}))
	mux.HandleFunc("GET /openapi.json", func(w http.ResponseWriter, _ *http.Request) { writeJSON(w, 200, s.openAPI()) })
	mux.HandleFunc("GET /api/insights", s.mppResource)
	mux.HandleFunc("GET /checkout", s.checkoutPage)
	mux.HandleFunc("GET /products", s.products)
	mux.HandleFunc("GET /webmcp.js", webMCPScript)
	mux.HandleFunc("POST /checkout/pay", s.checkoutPay)
	return mux
}

// openAPI describes the shop for agents: the endpoints, how agents authenticate (RFC 9421 in DIFME's profile, keys
// from the card network's agent registry), Idempotency-Key on the POSTs, and x-payment-info on the operations that
// take a payment (protocol, price, accepted payment handler or method).
func (s *Shop) openAPI() map[string]any {
	idem := map[string]any{"name": "Idempotency-Key", "in": "header", "required": false, "schema": map[string]any{"type": "string", "maxLength": 255},
		"description": "Retries with the same key and request get the first answer (Idempotent-Replayed: true); another request with the key: 422; while the first runs: 409."}
	sec := []any{map[string]any{"agentSignature": []any{}}}
	refusal := map[string]any{"description": "agent signature refused: error.code agent_signature_* / agent_key_unknown / agent_content_digest_mismatch (401), agent_paused / agent_revoked (403)"}
	ucpPay := map[string]any{"protocols": []any{"ucp"}, "intent": "charge", "price": map[string]any{"source": "checkout session totals", "currency": "INR"},
		"handlers": []any{s.handler()}}
	return map[string]any{
		"openapi": "3.1.0",
		"info":    map[string]any{"title": s.cfg.Name, "version": "2026-12-01", "description": "Demo merchant for AI agents (DIFME, ADR-030)."},
		"servers": []any{map[string]any{"url": strings.TrimSuffix(s.cfg.PublicURL, "/")}},
		"components": map[string]any{"securitySchemes": map[string]any{"agentSignature": map[string]any{"type": "apiKey", "in": "header", "name": "Signature",
			"description": "RFC 9421 HTTP Message Signatures (Web Bot Auth): Signature-Input covering @method @authority @path, @query when present, " +
				"content-digest for a body, signature-agent when sent; ed25519; at most 60 s; keyid = RFC 7638 thumbprint in the card network's key directory; " +
				"tag web-bot-auth, agent-browser-auth, agent-payer-auth or Agent-pay-auth; nonce once.",
			"x-key-directory": "/.well-known/http-message-signatures-directory (card network)"}}},
		"paths": map[string]any{
			"/.well-known/ucp": map[string]any{"get": map[string]any{"summary": "UCP discovery", "responses": map[string]any{"200": map[string]any{"description": "UCP profile"}}}},
			"/ucp/checkout-sessions": map[string]any{"post": map[string]any{"summary": "Create a checkout session", "security": sec, "parameters": []any{idem},
				"x-card-offer": "card_offer: {issuer_bin} names the card the agent pays with; a bank offer for it is taken off the totals (discount) and " +
					"complete then needs a credential with that issuer_bin (409 card_offer_mismatch otherwise). DIFME field, simulated: not in UCP.",
				"responses": map[string]any{"201": map[string]any{"description": "session"}, "401": refusal, "403": refusal}}},
			"/ucp/checkout-sessions/{id}": map[string]any{"get": map[string]any{"summary": "A checkout session", "security": sec,
				"responses": map[string]any{"200": map[string]any{"description": "session"}}}},
			"/ucp/checkout-sessions/{id}/complete": map[string]any{"post": map[string]any{"summary": "Pay and complete", "security": sec, "parameters": []any{idem},
				"x-payment-info": ucpPay,
				"responses":      map[string]any{"200": map[string]any{"description": "completed, with the order"}, "402": map[string]any{"description": "payment declined"}, "409": map[string]any{"description": "not ready, or card_offer_mismatch"}}}},
			"/api/insights": map[string]any{"get": map[string]any{"summary": "Market insights report (paid per call)", "security": sec,
				"x-payment-info": map[string]any{"protocols": []any{"mpp"}, "intent": "charge", "method": "card",
					"price": map[string]any{"amount": money(insightsPrice), "currency": "INR"}, "source": "network_token", "challenge": "HTTP 402, WWW-Authenticate: Payment",
					"credential": "Authorization: Payment <base64url JSON {challenge, payload: {encryptedPayload: JWE to methodDetails.encryptionJwk}}>", "receipt": "Payment-Receipt"},
				"responses": map[string]any{"200": map[string]any{"description": "the report, with Payment-Receipt"}, "402": map[string]any{"description": "payment required (challenge)"}}}},
			"/checkout": map[string]any{"get": map[string]any{"summary": "Card form for people and browser agents",
				"x-payment-info": map[string]any{"protocols": []any{"card-form"}, "intent": "charge", "method": "card", "price": map[string]any{"source": "item", "currency": "INR"}},
				"responses":      map[string]any{"200": map[string]any{"description": "HTML form"}}}},
		},
	}
}

// --- MPP (HTTP 402) ---

const insightsPrice = 2500 // INR 25.00 per report

// mppResource is a paid API resource (MPP, method "card", intent "charge"). Without a payment: 402 with a Payment
// challenge (WWW-Authenticate: Payment id, realm, method, intent, request = base64url JSON {amount, currency, recipient,
// description, methodDetails: {acceptedNetworks, merchantName, encryptionJwk}}). With "Authorization: Payment
// <base64url JSON {challenge: id | {id, …}, payload: {encryptedPayload: JWE}}>": the shop charges the challenge's amount once and answers with the resource and a Payment-Receipt.
func (s *Shop) mppResource(w http.ResponseWriter, r *http.Request) {
	a, err := s.agent(r, s.cfg.RequireAgentSignature)
	if err != nil {
		refuseAgent(w, err)
		return
	}
	auth := r.Header.Get("Authorization")
	if !strings.HasPrefix(auth, "Payment ") {
		id := rid("ch_")
		s.mu.Lock()
		s.mpp[id] = insightsPrice
		s.mu.Unlock()
		req, _ := json.Marshal(map[string]any{"amount": money(insightsPrice), "currency": "INR", "recipient": s.cfg.Name, "description": "Market insights report",
			"methodDetails": map[string]any{"acceptedNetworks": []string{"visa"}, "merchantName": s.cfg.Name, "encryptionJwk": s.cfg.MPPKey.JWK()}})
		w.Header().Set("WWW-Authenticate", fmt.Sprintf(`Payment id="%s", realm="%s", method="card", intent="charge", request="%s"`, id, s.cfg.PublicURL,
			base64.RawURLEncoding.EncodeToString(req)))
		writeJSON(w, 402, map[string]any{"error": "payment required", "challenge": id})
		return
	}
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(strings.TrimPrefix(auth, "Payment "), "="))
	var cred struct {
		Challenge json.RawMessage `json:"challenge"`
		Payload   struct {
			EncryptedPayload string `json:"encryptedPayload"`
		} `json:"payload"`
	}
	if err != nil || json.Unmarshal(raw, &cred) != nil {
		writeJSON(w, 400, map[string]string{"error": "Authorization: Payment <base64url JSON credential>"})
		return
	}
	challenge := challengeID(cred.Challenge)
	if cred.Payload.EncryptedPayload == "" {
		writeJSON(w, 400, map[string]string{"error": "payload.encryptedPayload (to the challenge's encryptionJwk) required: card credentials are not taken in clear"})
		return
	}
	src, err := s.cfg.MPPKey.open(cred.Payload.EncryptedPayload, challenge)
	if err != nil {
		writeJSON(w, 400, map[string]string{"error": err.Error()})
		return
	}
	s.mu.Lock()
	amt, ok := s.mpp[challenge]
	delete(s.mpp, challenge)
	s.mu.Unlock()
	if !ok {
		writeJSON(w, 402, map[string]string{"error": "unknown or used challenge"})
		return
	}
	pay, err := s.cfg.PSP.ChargeNetworkToken(amt, "INR", src, "MPP "+challenge+" agent "+a)
	if err != nil {
		writeJSON(w, 402, map[string]string{"error": err.Error()})
		return
	}
	rc, _ := json.Marshal(map[string]any{"challenge": challenge, "method": "card", "status": "success", "reference": pay, "amount": money(amt), "currency": "INR",
		"timestamp": time.Now().UTC().Format(time.RFC3339)})
	w.Header().Set("Payment-Receipt", base64.RawURLEncoding.EncodeToString(rc))
	slog.Info("shop: MPP payment", "challenge", challenge, "agent", a, "payment", pay)
	writeJSON(w, 200, map[string]any{"report": "INR card spend up 4% week on week (demo data)", "paid": money(amt)})
}

// challengeID: the credential's challenge is its id or the echoed challenge object.
func challengeID(raw json.RawMessage) string {
	var id string
	if json.Unmarshal(raw, &id) == nil {
		return id
	}
	var o struct{ ID string }
	_ = json.Unmarshal(raw, &o)
	return o.ID
}

// --- card form (browser agents) ---

var checkoutForm = template.Must(template.New("c").Parse(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Checkout · {{.Shop}}</title>
<style>body{font:16px system-ui,sans-serif;margin:16px;max-width:420px}input,button{font:inherit;padding:8px;width:100%;margin:4px 0;box-sizing:border-box}
#result{font-weight:600}</style><script src="/webmcp.js" defer></script></head><body>
{{if .Result}}<h1>{{.Shop}}</h1><p id="result" data-status="{{.Status}}">{{.Result}}</p>{{if .Order}}<p>Order <b id="order">{{.Order}}</b></p>{{end}}
{{else}}<h1>{{.Shop}}</h1><p><span id="item">{{.Title}}</span>{{if .Off}} · INR {{.Off}} off{{end}} · <span id="total">INR {{.Amount}}</span></p>
<form method="post" action="/checkout/pay"><input type="hidden" name="checkout" value="{{.Checkout}}">
<label>Deliver to<input name="ship_name" autocomplete="shipping name"></label>
<label>Address<input name="ship_line" autocomplete="shipping street-address"></label>
<label>City<input name="ship_city" autocomplete="shipping address-level2"></label>
<label>PIN code<input name="ship_pin" inputmode="numeric" autocomplete="shipping postal-code"></label>
<label>Phone<input name="ship_phone" type="tel" autocomplete="shipping tel"></label>
<label>Name on card<input name="name" autocomplete="cc-name"></label>
<label>Card number<input name="number" inputmode="numeric" autocomplete="cc-number"></label>
<label>Expiry month (MM)<input name="exp_month" inputmode="numeric" autocomplete="cc-exp-month"></label>
<label>Expiry year (YYYY)<input name="exp_year" inputmode="numeric" autocomplete="cc-exp-year"></label>
<label>Security code<input name="cvc" inputmode="numeric" autocomplete="cc-csc"></label>
<button id="pay">Pay INR {{.Amount}}</button></form>{{end}}
</body></html>`))

func (s *Shop) checkoutPage(w http.ResponseWriter, r *http.Request) {
	if _, err := s.agent(r, false); err != nil {
		http.Error(w, err.Error(), webbotauth.StatusOf(err))
		return
	}
	q := r.URL.Query()
	it, ok := s.item(q.Get("item"))
	if !ok {
		it = s.items()[0]
	}
	se := s.cardForm(it, q.Get("coupon"), q.Get("bin"))
	v := map[string]any{"Shop": s.cfg.Name, "Checkout": se.ID, "Title": it.Title, "Amount": money(se.total())}
	if d := se.discount(); d > 0 {
		v["Off"] = money(d)
	}
	checkoutHeaders(w)
	_ = checkoutForm.Execute(w, v)
}

// cardForm opens a guest checkout: one item, the discount code and the first six digits of the card it is paid with, for
// the card's offer (the shop can't tell the funding card from a network token, so it takes the buyer's word: simulated).
func (s *Shop) cardForm(it Item, coupon, bin string) *session {
	se := &session{ID: rid("cs_"), Created: time.Now(), Lines: []line{{Item: it, Quantity: 1}}, Status: "ready_for_complete"}
	if codes := []string{coupon}; coupon != "" && validCodes(codes) {
		se.Codes = codes
	}
	if validBIN(bin) {
		se.CardBIN = bin
	}
	se.price(s.cfg)
	s.mu.Lock()
	s.sess[se.ID] = se
	s.mu.Unlock()
	return se
}

func (s *Shop) checkoutPay(w http.ResponseWriter, r *http.Request) {
	a, err := s.agent(r, false)
	if err != nil {
		http.Error(w, err.Error(), webbotauth.StatusOf(err))
		return
	}
	_ = r.ParseForm()
	id := r.PostFormValue("checkout")
	if it, ok := s.item(r.PostFormValue("item")); ok && id == "" {
		id = s.cardForm(it, "", "").ID
	}
	s.mu.Lock()
	se, ok := s.sess[id]
	if ok = ok && se.Status == "ready_for_complete"; ok {
		se.Status = "complete_in_progress" // one payment at a time, and none after it is paid
	}
	s.mu.Unlock()
	page := map[string]any{"Shop": s.cfg.Name, "Status": "failed", "Result": "This checkout is over."}
	if ok {
		total, item := se.total(), se.Lines[0].Item.ID
		var pay string
		why, err := s.cfg.ThreeDS.authenticate(r, total, s.cfg.Name)
		if err != nil {
			page["Status"], page["Result"] = why, err.Error()
		} else if pay, err = s.cfg.PSP.ChargeCard(total, "INR", r.PostFormValue("number"), r.PostFormValue("exp_month"), r.PostFormValue("exp_year"),
			r.PostFormValue("cvc"), r.PostFormValue("name"), "card form "+item+" agent "+a); err != nil {
			page["Result"] = "Payment failed: " + err.Error()
		}
		s.mu.Lock()
		if err != nil {
			se.Status = "ready_for_complete"
		} else {
			se.Status, se.OrderID, se.Payment = "completed", rid("ord_"), pay
			page["Status"], page["Order"] = "succeeded", se.OrderID
			page["Result"] = "Paid INR " + money(total) + " (" + pay + "). Thank you!"
			slog.Info("shop: card-form order", "order", se.OrderID, "item", item, "agent", a, "payment", pay, "ship_to", r.PostFormValue("ship_city")+" "+r.PostFormValue("ship_pin"))
		}
		s.mu.Unlock()
	}
	checkoutHeaders(w)
	_ = checkoutForm.Execute(w, page)
}

// ThreeDS is the shop's 3-D Secure server (cmd/threeds-server).
type ThreeDS struct {
	URL, AcquirerMerchantID string
	HTTP                    *http.Client
}

// authenticate asks the card's bank before the charge; nil when the purchase may be charged. Inside an agent's mandate the
// bank answers at once (ADR-042, decision 16). When it wants the cardholder instead, the page says so ("challenge") and
// nothing is charged: this demo shop's card form has no way back from the bank's page.
func (t *ThreeDS) authenticate(r *http.Request, amount int64, shop string) (string, error) {
	if t == nil {
		return "", nil
	}
	year := r.PostFormValue("exp_year")
	if month := r.PostFormValue("exp_month"); len(month) != 2 || len(year) != 4 {
		return "failed", fmt.Errorf("Payment failed: expiry date")
	}
	b, _ := json.Marshal(map[string]any{"acctNumber": strings.ReplaceAll(r.PostFormValue("number"), " ", ""), "cardExpiryDate": year[2:] + r.PostFormValue("exp_month"),
		"amountMinor": amount, "currency": "356", "merchantName": shop, "acquirerMerchantID": t.AcquirerMerchantID,
		"browser": map[string]string{"userAgent": r.UserAgent(), "language": r.Header.Get("Accept-Language")}})
	res, err := t.HTTP.Post(strings.TrimSuffix(t.URL, "/")+"/3dss/v1/authenticate", "application/json", bytes.NewReader(b))
	if err != nil {
		return "failed", fmt.Errorf("Payment failed: the bank can't be asked now")
	}
	defer res.Body.Close()
	var out struct{ TransStatus, TransStatusReason string }
	if err := json.NewDecoder(io.LimitReader(res.Body, 1<<17)).Decode(&out); err != nil || res.StatusCode != 200 {
		return "failed", fmt.Errorf("Payment failed: the bank can't be asked now")
	}
	slog.Info("shop: 3-D Secure", "transStatus", out.TransStatus, "reason", out.TransStatusReason)
	switch out.TransStatus {
	case "Y":
		return "", nil
	case "C", "D", "S":
		return "challenge", fmt.Errorf("Your bank wants to check with the cardholder. Nothing was charged.")
	}
	return "failed", fmt.Errorf("Payment failed: the bank did not authenticate it (%s)", out.TransStatus)
}

// --- the merchant's PSP (Hyperswitch) ---

// Credential is a network-token credential as agents present it.
type Credential struct {
	Type       string `json:"type"` // network_token
	Token      string `json:"token"`
	ExpMonth   string `json:"exp_month"`
	ExpYear    string `json:"exp_year"`
	Cryptogram string `json:"cryptogram"`
	ECI        string `json:"eci"`
	Reference  string `json:"reference,omitempty"`  // the credential provider's reference (dev.difme.agentpay)
	IssuerBIN  string `json:"issuer_bin,omitempty"` // the funding card's first six digits (dev.difme.agentpay, simulated)
}

// Hyperswitch charges for the shop under merchant account Merchant (its own API key, made once with the admin key).
type Hyperswitch struct {
	URL, AdminKey, Merchant string
	Open                    func() error // makes the shop's own account, or finds it; nil: Merchant is there already
	HTTP                    *http.Client
	mu                      sync.Mutex
	key                     string
}

func (h *Hyperswitch) call(method, path string, body any, hdr map[string]string) (int, map[string]any, error) {
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest(method, strings.TrimSuffix(h.URL, "/")+path, bytes.NewReader(b))
	req.Header.Set("Content-Type", "application/json")
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	r, err := h.HTTP.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer r.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(r.Body).Decode(&out)
	return r.StatusCode, out, nil
}

func (h *Hyperswitch) apiKey() (string, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.key != "" {
		return h.key, nil
	}
	if h.Open != nil {
		if err := h.Open(); err != nil {
			return "", err
		}
	}
	code, out, err := h.call("POST", "/api_keys/"+h.Merchant, map[string]any{"name": "difme-shop", "expiration": "never"}, map[string]string{"Authorization": "admin-api-key=" + h.AdminKey})
	if err != nil {
		return "", err
	}
	k, _ := out["api_key"].(string)
	if k == "" {
		return "", fmt.Errorf("no Hyperswitch API key for %s (HTTP %d)", h.Merchant, code)
	}
	h.key = k
	return k, nil
}

func (h *Hyperswitch) pay(body map[string]any) (string, error) {
	k, err := h.apiKey()
	if err != nil {
		return "", err
	}
	code, out, err := h.call("POST", "/payments", body, map[string]string{"api-key": k})
	if err != nil {
		return "", err
	}
	if code != 200 || out["status"] != "succeeded" {
		return "", fmt.Errorf("Hyperswitch HTTP %d %v %v", code, out["status"], firstOf(out, "error_message", "error"))
	}
	id, _ := out["payment_id"].(string)
	return id, nil
}

func firstOf(m map[string]any, ks ...string) any {
	for _, k := range ks {
		if v, ok := m[k]; ok && v != nil {
			return v
		}
	}
	return ""
}

// ChargeNetworkToken charges a network token with its cryptogram (payment_method network_token).
func (h *Hyperswitch) ChargeNetworkToken(amount int64, currency string, c Credential, description string) (string, error) {
	if c.Token == "" || c.Cryptogram == "" {
		return "", fmt.Errorf("credential needs token and cryptogram")
	}
	return h.pay(map[string]any{"amount": amount, "currency": currency, "confirm": true, "capture_method": "automatic", "payment_method": "network_token",
		"payment_method_type": "network_token", "authentication_type": "no_three_ds", "description": description,
		"payment_method_data": map[string]any{"network_token": map[string]any{"network_token": c.Token, "token_exp_month": c.ExpMonth,
			"token_exp_year": c.ExpYear, "token_cryptogram": c.Cryptogram, "eci": c.ECI}}})
}

// ChargeCard charges what was typed into the card form (a card, or an agent's network token with its one-time code).
func (h *Hyperswitch) ChargeCard(amount int64, currency, number, expMonth, expYear, cvc, name, description string) (string, error) {
	number = strings.ReplaceAll(number, " ", "")
	if _, err := strconv.ParseUint(number, 10, 64); err != nil || len(number) < 12 {
		return "", fmt.Errorf("card number")
	}
	return h.pay(map[string]any{"amount": amount, "currency": currency, "confirm": true, "capture_method": "automatic", "payment_method": "card",
		"payment_method_type": "credit", "authentication_type": "no_three_ds", "description": description,
		"payment_method_data": map[string]any{"card": map[string]any{"card_number": number, "card_exp_month": expMonth, "card_exp_year": expYear,
			"card_holder_name": name, "card_cvc": cvc}}})
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
