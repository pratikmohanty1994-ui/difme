// Package agentpsp is DIFME's agent PSP (ADR-030 step 4): the party between AI agents and the card network's agentic
// commerce role (the scheme simulator's Visa Intelligent Commerce role, internal/vic). It enrols cardholders' cards
// (a network token for the PSP as token requestor, device binding, VIC enrolment), lets the cardholder register a
// payment passkey and approve each agent's mandate with it on the PSP's consent pages (real WebAuthn in the
// cardholder's browser), and then serves registered agents: one credential per purchase inside the mandate (network
// token + cryptogram for API checkouts, or a one-time 3-digit code for card forms), confirmations, and the risk
// step-up when the network asks for the cardholder again.
//
// Keys (ADR-026): the PSP's signing key (for its agents' requests to the network and for the mandates it issues) and
// its message-level encryption key (credentials arrive as JWE to it) are in the security module; this process holds
// none. Every credential is checked against the network's signature before an agent sees it.
//
// State is in memory (development and verification; a restart loses enrolments and mandates).
package agentpsp

import (
	"bytes"
	"crypto"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

// Config for the PSP.
type Config struct {
	SchemeURL  string // the network's VIC/VTS API (scheme simulator)
	SchemeKey  string // its API key, if set
	TRID       string // the PSP's token requestor id
	AppID      string // the PSP's application profile at the network (externalAppId; default difme-agent-psp)
	PublicURL  string // where cardholders open the consent pages (e.g. https://agent-psp.difme.local)
	AdminToken string // registers agents (POST /v1/agents); not a key
	Keys       KeyModule
	Now        func() time.Time
	// AllowUnsignedCredentials accepts credentials the network didn't sign (a network without a security module):
	// local development only, never on the cluster.
	AllowUnsignedCredentials bool
	// Location is the cardholder's calendar for the daily cap (default UTC).
	Location *time.Location
	// Notify tells the cardholder that something waits for their passkey (mandate approval, risk step-up): app push.
	Notify func(cardholderID, title, url string)
	// EventsURL is where the network pushes its commerce events (default PublicURL + /network/events).
	EventsURL string
	// RBIEMandate applies RBI's e-mandate and AFA rules to INR mandates (rbi.go): on for real Indian cards.
	RBIEMandate bool
}

// Card is an enrolled card: the network token the PSP requested for it, never the card number.
type Card struct {
	Ref, CardholderID, TokenID, Last4 string
	BIN, Network                      string // the first six digits and the network: shown with the last four, never the number
	Passkey                           bool
	pendingOTP                        string // device-binding step-up identifier, when the OTP is still to come
}

// Mandate is what a cardholder approved for one agent: the merchants it may buy from, one limit across them, until
// when. Like an intent mandate it carries no delivery address: the agent gives the merchant the shopper's address at
// each purchase. Its network side is a VIC instruction with one mandate per merchant (preferredMerchantName); its
// portable form is an SD-JWT signed by the PSP.
type Mandate struct {
	ID, AgentID, CardholderID, CardRef string
	Merchant, MerchantID, Description  string   // Merchant: the merchants as one line (for pages and pushes)
	Merchants                          []string // the merchants the agent may buy from (at least one)
	MaxPurchases                       int      // purchases it covers on the network (a standing mandate: many)
	LimitMinor                         int64
	PerPurchaseMinor                   int64       // the most one purchase may cost (0: only the limit)
	Recurrence                         *Recurrence // how often it may buy (nil: no rule)
	Currency, PurchaseType             string
	Category                           string // RBI category (rbi.go)
	Until                              time.Time
	Status                             string // PENDING_APPROVAL, ACTIVE, STEP_UP_REQUIRED, CANCELLED
	InstructionID                      string
	Token                              string // the SD-JWT, once approved
	ApprovedAt                         time.Time
	coversNext                         bool // a passkey approval of the mandate itself, not yet used by a purchase
	network                            []netMandate
}

// netMandate is the mandate at the network: an id of its own for every approval (the network never takes one twice) and
// the merchants it names.
type netMandate struct {
	ID        string
	Merchants []string
}

// passkeyAuth is what the network's options answer gave for an authentication, handed back with its result.
type passkeyAuth struct{ Identifier, Session string }

// Credential is one purchase's network credential, as handed to the agent.
type Credential struct {
	Ref, MandateID, InstructionID, TxnRef     string
	Token, ExpMonth, ExpYear, Value, Type     string // Value: the TAVV cryptogram or the one-time code
	ECI, PAR, Last4                           string
	AmountMinor                               int64
	Currency, Merchant, MerchantID, Confirmed string
	Network                                   string // the network's response code, from its commerce event
	Checkout, Order, OrderStatus              string // dev.difme.agentpay: the checkout it was for, the business's order
	IssuerBIN                                 string // dev.difme.agentpay: the funding card's first six digits (simulated field)
	cardholderID, agentID                     string
	issued                                    time.Time
	confirming                                bool   // the PSP is confirming it from an order event (once)
	netMandate                                string // the mandate it was issued on, at the network
	sent                                      string // the outcome last sent to the network
}

type agent struct {
	ID, Name string
	Key      ed25519.PublicKey // the agent's own, if it registered one: its requests are signed with it and its mandates name it
}

// PSP is the agent PSP.
type PSP struct {
	cfg         Config
	http        *http.Client
	mu          sync.Mutex
	cards       map[string]*Card    // ref
	mand        map[string]*Mandate // id
	creds       map[string]*Credential
	refs        map[string]*reference     // agent | mandate | the agent's reference
	agents      map[string]*agent         // id
	keys        map[string]string         // sha256(api key) -> agent id
	ctl         map[string]*Controls      // cardholder -> owner controls
	approvals   map[string]*approval      // purchase approvals
	changes     map[string]*change        // settings changes waiting for the passkey
	reg         bool                      // registered with the network (agent key, encryption key)
	events      map[string][]NetworkEvent // mandate id -> the network's commerce events
	seen        map[string]bool           // event ids taken
	debits      map[string]*Debit         // pre-notified debits (RBI rules)
	nonceID     int
	enrolments  map[string]*Enrolment  // hosted card entry pages
	devices     map[string]Device      // cardholder -> the device last seen on a consent page
	auths       map[string]passkeyAuth // clientReferenceId -> the passkey authentication under way
	buying      map[string]*sync.Mutex // cardholder -> held while a purchase is checked against the limits and issued
	signed      webbotauth.Verifier    // requests of agents that registered a key
	registering sync.Mutex             // one agent registration at a time: a key is one agent's
}

var (
	ErrNotFound     = errors.New("not found")
	ErrForbidden    = errors.New("not this agent's")
	ErrState        = errors.New("wrong state")
	ErrStepUp       = errors.New("the cardholder must approve again (risk step-up)")
	ErrNetwork      = errors.New("network refused")
	ErrInvalidInput = errors.New("invalid input")
)

func New(cfg Config) *PSP {
	if cfg.AppID == "" {
		cfg.AppID = "difme-agent-psp"
	}
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Notify == nil {
		cfg.Notify = func(c, t, u string) { log.Printf("agent-psp: cardholder %s: %s %s", c, t, u) }
	}
	p := &PSP{cfg: cfg, http: &http.Client{Timeout: 20 * time.Second}, cards: map[string]*Card{}, mand: map[string]*Mandate{},
		creds: map[string]*Credential{}, refs: map[string]*reference{}, agents: map[string]*agent{}, keys: map[string]string{}, ctl: map[string]*Controls{},
		approvals: map[string]*approval{}, changes: map[string]*change{}, events: map[string][]NetworkEvent{}, seen: map[string]bool{}, debits: map[string]*Debit{}, enrolments: map[string]*Enrolment{},
		devices: map[string]Device{}, auths: map[string]passkeyAuth{}, buying: map[string]*sync.Mutex{}}
	p.signed.Now, p.signed.Keys = cfg.Now, p.agentKey
	return p
}

func newID(prefix string) string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return prefix + hex.EncodeToString(b)
}

// --- the network (scheme simulator) ---

type netError struct {
	HTTP   int
	Reason string
	Msg    string
}

func (e *netError) Error() string {
	return fmt.Sprintf("network HTTP %d %s: %s", e.HTTP, e.Reason, e.Msg)
}
func (e *netError) Unwrap() error { return ErrNetwork }

func (p *PSP) call(method, path string, body any) (map[string]any, error) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, strings.TrimSuffix(p.cfg.SchemeURL, "/")+path, rd)
	req.Header.Set("Content-Type", "application/json")
	if p.cfg.SchemeKey != "" {
		req.Header.Set("x-api-key", p.cfg.SchemeKey)
	}
	r, err := p.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(r.Body).Decode(&out)
	if r.StatusCode != 200 {
		e := &netError{HTTP: r.StatusCode}
		if d, ok := out["errorDetail"].([]any); ok && len(d) > 0 {
			if m, ok := d[0].(map[string]any); ok {
				e.Reason, _ = m["reason"].(string)
				e.Msg, _ = m["message"].(string)
			}
		}
		if e.Msg == "" {
			e.Msg = fmt.Sprint(out)
		}
		return out, e
	}
	return out, nil
}

// register files the PSP's signing key in the network's agent registry (one key, agentId per agent) and its
// encryption key for credentials, and where its commerce events go. Idempotent; done on first use.
func (p *PSP) register() error {
	p.mu.Lock()
	done := p.reg
	p.mu.Unlock()
	if done {
		return nil
	}
	enc, err := p.cfg.Keys.EncryptionKey()
	if err != nil {
		return err
	}
	if _, err := p.call("POST", "/vars/v1/requestors/"+p.cfg.TRID+"/encryption-keys", map[string]any{"keyId": "agent-psp-mle", "publicKey": enc}); err != nil {
		return err
	}
	if _, err := p.call("PUT", "/vars/v1/requestors/"+p.cfg.TRID+"/event-endpoint", map[string]any{"url": p.eventsURL()}); err != nil {
		return err
	}
	p.mu.Lock()
	p.reg = true
	p.mu.Unlock()
	return nil
}

func (p *PSP) registerAgentKey(agentID string) error {
	pk, err := signingPublicKey(p.cfg.Keys)
	if err != nil {
		return err
	}
	_, err = p.call("POST", "/vars/v1/agents", map[string]any{"agentId": agentID, "keyId": signKey, "alg": "ES256", "publicKey": pk})
	return err
}

// client is the VIC client block: the PSP as token requestor, the agent, and the PSP's signature for the agent.
func (p *PSP) client(agentID, tag string) (map[string]any, error) {
	p.mu.Lock()
	p.nonceID++
	n := p.nonceID
	p.mu.Unlock()
	now := p.cfg.Now()
	in, _ := json.Marshal(map[string]any{"created": epoch(now), "expires": epoch(now.Add(5 * time.Minute)), "keyId": signKey,
		"alg": "ES256", "nonce": fmt.Sprintf("%s-%d", newID(""), n), "tag": tag})
	sig, err := p.cfg.Keys.Sign(in)
	if err != nil {
		return nil, err
	}
	return map[string]any{"externalClientId": p.cfg.TRID, "externalAppId": p.cfg.AppID, "agent": map[string]any{"agentId": agentID,
		"agentSignature": map[string]any{"signature": base64.StdEncoding.EncodeToString(sig), "signatureInput": json.RawMessage(in)}}}, nil
}

// epoch is a time as the network wants it: Unix seconds in a string.
func epoch(t time.Time) string { return strconv.FormatInt(t.Unix(), 10) }

// --- cardholders and their cards ---

// EnrollCard asks the network for a token for the card (the PSP as token requestor), passes device binding, and enrols
// the token in VIC. In development the network echoes the device-binding OTP and it is used at once; otherwise the
// card waits for the cardholder's OTP (SubmitOTP).
func (p *PSP) EnrollCard(cardholderID, pan, expMonth, expYear string) (*Card, error) {
	if cardholderID == "" || len(pan) < 12 || len(expMonth) != 2 || len(expYear) != 4 {
		return nil, fmt.Errorf("%w: cardholderId, pan, expMonth (MM) and expYear (YYYY)", ErrInvalidInput)
	}
	if err := p.register(); err != nil {
		return nil, err
	}
	pt, err := p.call("POST", "/vts/provisionedTokens", map[string]any{"clientAppID": p.cfg.TRID, "consumerId": cardholderID,
		"encryptedPaymentInstrument": map[string]any{"accountNumber": pan, "expirationDate": map[string]string{"month": expMonth, "year": expYear}}})
	if err != nil {
		return nil, err
	}
	c := &Card{Ref: newID("card_"), CardholderID: cardholderID, Last4: pan[len(pan)-4:], BIN: pan[:6], Network: networkOf(pan)}
	c.TokenID, _ = pt["vProvisionedTokenID"].(string)
	db, err := p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/deviceBinding", map[string]any{"intent": "FIDO", "clientReferenceId": c.Ref})
	if err != nil {
		return nil, err
	}
	if db["status"] == "CHALLENGE" {
		ident, _ := db["stepUpRequest"].([]any)[0].(map[string]any)["identifier"].(string)
		sent, err := p.call("PUT", "/vts/provisionedTokens/"+c.TokenID+"/stepUpOptions/method", map[string]any{"identifier": ident})
		if err != nil {
			return nil, err
		}
		if otp, _ := sent["simOtpValue"].(string); otp != "" {
			log.Printf("agent-psp: card ...%s: device-binding OTP echoed by the network (development) and used", c.Last4)
			if _, err := p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/stepUpOptions/validateOTP", map[string]any{"otpValue": otp}); err != nil {
				return nil, err
			}
		} else {
			c.pendingOTP = ident
		}
	}
	if c.pendingOTP == "" {
		if err := p.vicEnroll(c); err != nil {
			return nil, err
		}
	}
	p.mu.Lock()
	p.cards[c.Ref] = c
	p.mu.Unlock()
	log.Printf("agent-psp: card ...%s enrolled for cardholder %s (token requestor %s)", c.Last4, cardholderID, p.cfg.TRID)
	return c, nil
}

// SubmitOTP finishes device binding with the OTP the cardholder received.
func (p *PSP) SubmitOTP(ref, otp string) (*Card, error) {
	c, err := p.card(ref)
	if err != nil {
		return nil, err
	}
	if c.pendingOTP == "" {
		return c, nil
	}
	if _, err := p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/stepUpOptions/validateOTP", map[string]any{"otpValue": otp}); err != nil {
		return nil, err
	}
	c.pendingOTP = ""
	return c, p.vicEnroll(c)
}

func (p *PSP) vicEnroll(c *Card) error {
	now := p.cfg.Now()
	_, err := p.call("POST", "/vacp/v1/cards", map[string]any{"client": map[string]any{"externalClientId": p.cfg.TRID, "externalAppId": p.cfg.AppID}, "clientReferenceId": c.Ref,
		"consumer": map[string]any{"consumerId": c.CardholderID, "countryCode": "IN", "languageCode": "en", // the PSP's own user name: no email or phone number leaves
			"consumerIdentities": []any{map[string]any{"identityType": "USER_NAME", "identityValue": c.CardholderID, "identityProvider": "PARTNER"}}},
		"appInstance":             p.appInstance(c.CardholderID),
		"enrollmentReferenceData": map[string]any{"enrollmentReferenceId": c.TokenID, "enrollmentReferenceType": "TOKEN_REFERENCE_ID", "enrollmentReferenceProvider": "VTS"},
		"consentData":             []any{map[string]any{"id": "difme-agent-payments-1", "type": "PERSONALIZATION", "source": "CLIENT", "acceptedTime": epoch(now), "effectiveUntil": epoch(now.AddDate(1, 0, 0))}}})
	return err
}

func (p *PSP) card(ref string) (*Card, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	c, ok := p.cards[ref]
	if !ok {
		return nil, ErrNotFound
	}
	return c, nil
}

// PasskeyOptions starts passkey registration on the cardholder's device (WebAuthn create, relying party: the network).
func (p *PSP) PasskeyOptions(ref string) (map[string]any, error) {
	c, err := p.card(ref)
	if err != nil {
		return nil, err
	}
	o, err := p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/attestation/options", map[string]any{"type": "REGISTER", "reasonCode": "DEVICE_BINDING", "clientReferenceId": c.Ref})
	if err != nil {
		return nil, err
	}
	return o, nil
}

// PasskeyResult hands the device's attestation to the network.
func (p *PSP) PasskeyResult(ref string, credential json.RawMessage) error {
	c, err := p.card(ref)
	if err != nil {
		return err
	}
	if _, err := p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/attestation/result", map[string]any{"clientReferenceId": c.Ref, "fidoBlob": credential}); err != nil {
		return err
	}
	p.mu.Lock()
	c.Passkey = true
	p.mu.Unlock()
	log.Printf("agent-psp: payment passkey registered for card ...%s", c.Last4)
	return nil
}

// --- agents ---

// RegisterAgent files an agent with the PSP (and its id in the network's agent registry under the PSP's key) and
// returns its API key once.
func (p *PSP) RegisterAgent(name string) (id, apiKey string, err error) {
	return p.RegisterAgentWithKey(name, nil)
}

// RegisterAgentWithKey also binds the agent to its own Ed25519 key: the API key then works only on requests signed with
// it (webbotauth), and the agent's mandates name it (cnf), so neither is of use to anyone who copies it. Registering the
// same key again is the same agent, with one more API key: an agent that lost its API key keeps its mandates.
func (p *PSP) RegisterAgentWithKey(name string, key ed25519.PublicKey) (id, apiKey string, err error) {
	if strings.TrimSpace(name) == "" {
		return "", "", fmt.Errorf("%w: name", ErrInvalidInput)
	}
	if len(key) != 0 {
		if len(key) != ed25519.PublicKeySize {
			return "", "", fmt.Errorf("%w: publicKey", ErrInvalidInput)
		}
	}
	p.registering.Lock()
	defer p.registering.Unlock()
	known := false
	if len(key) != 0 {
		var k webbotauth.Key
		k, known = p.agentKey(webbotauth.Thumbprint(key))
		id = k.AgentID
	}
	if !known {
		id = newID("agt_")
		if err := p.registerAgentKey(id); err != nil {
			return "", "", err
		}
	}
	apiKey = newID("apk_") + newID("")
	h := sha256.Sum256([]byte(apiKey))
	p.mu.Lock()
	if !known {
		p.agents[id] = &agent{ID: id, Name: name, Key: key}
	}
	p.keys[hex.EncodeToString(h[:])] = id
	p.mu.Unlock()
	log.Printf("agent-psp: agent %s registered (%s)", id, name)
	return id, apiKey, nil
}

// agentKey finds the agent that registered a key, by its thumbprint.
func (p *PSP) agentKey(kid string) (webbotauth.Key, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, a := range p.agents {
		if len(a.Key) > 0 && webbotauth.Thumbprint(a.Key) == kid {
			return webbotauth.Key{AgentID: a.ID, Pub: a.Key}, true
		}
	}
	return webbotauth.Key{}, false
}

// signedByAgent checks that a request of an agent with its own key is signed with that key.
func (p *PSP) signedByAgent(r *http.Request, agentID string) error {
	p.mu.Lock()
	a := p.agents[agentID]
	p.mu.Unlock()
	if a == nil || len(a.Key) == 0 {
		return nil
	}
	signed, by, _, err := p.signed.Verify(r)
	switch {
	case err != nil:
		return err
	case !signed:
		return &webbotauth.Refusal{Code: webbotauth.CodeRequired, Msg: "this agent signs its requests with the key it registered"}
	case by != agentID:
		return &webbotauth.Refusal{Code: webbotauth.CodeInvalid, Msg: "signed with another agent's key"}
	}
	return nil
}

// AgentFor resolves an API key.
func (p *PSP) AgentFor(apiKey string) (string, bool) {
	h := sha256.Sum256([]byte(apiKey))
	p.mu.Lock()
	defer p.mu.Unlock()
	id, ok := p.keys[hex.EncodeToString(h[:])]
	return id, ok
}

// --- mandates ---

// MandateRequest is an agent's request for a mandate on a cardholder's card.
type MandateRequest struct {
	CardholderID string      `json:"cardholderId"`
	CardRef      string      `json:"cardRef"`
	Merchant     string      `json:"merchant,omitempty"`   // one merchant (older callers); same as merchants: [merchant]
	Merchants    []string    `json:"merchants,omitempty"`  // the merchants the agent may buy from; no address here
	MerchantID   string      `json:"merchantId,omitempty"` // with a single merchant only
	Description  string      `json:"description"`
	Limit        string      `json:"limit"`                    // major units, e.g. "500.00"
	PerPurchase  string      `json:"maxPerPurchase,omitempty"` // the most one purchase may cost, major units
	Recurrence   *Recurrence `json:"recurrence,omitempty"`
	Currency     string      `json:"currency"`
	ValidDays    int         `json:"validDays"`
	MaxPurchases int         `json:"maxPurchases,omitempty"` // purchases the mandate covers (default DefaultMaxPurchases, at most 1000)
	Category     string      `json:"category,omitempty"`     // RBI: insurance | mutual_fund | credit_card_bill (higher AFA-free limit)
	Autonomous   bool        `json:"autonomous"`             // the agent asks to pay on its own inside the mandate (the cardholder sees and approves that)
	Attended     bool        `json:"attended"`               // kept for older callers: attended is the default anyway
}

// Recurrence is how often a mandate may buy: at most Purchases in a calendar DAY, WEEK (from Monday) or MONTH.
type Recurrence struct {
	Every     string `json:"every"`
	Purchases int    `json:"purchases"`
}

func (r *Recurrence) text() string {
	n := "once"
	if r.Purchases > 1 {
		n = fmt.Sprintf("at most %d times", r.Purchases)
	}
	return n + " a " + strings.ToLower(r.Every)
}

// RequestMandate records a mandate awaiting the cardholder's approval and tells the cardholder (push).
func (p *PSP) RequestMandate(agentID string, q MandateRequest) (*Mandate, error) {
	c, err := p.card(q.CardRef)
	if err != nil {
		return nil, err
	}
	if c.CardholderID != q.CardholderID {
		return nil, ErrForbidden
	}
	merchants, err := merchantList(q.Merchant, q.Merchants)
	if err != nil {
		return nil, err
	}
	if len(merchants) > 1 {
		q.MerchantID = "" // a merchant id names one merchant
	}
	limit, ok := minor(q.Limit)
	if !ok || limit <= 0 || len(q.Currency) != 3 {
		return nil, fmt.Errorf("%w: merchants, limit (e.g. 500.00) and currency", ErrInvalidInput)
	}
	var perPurchase int64
	if q.PerPurchase != "" {
		if perPurchase, ok = minor(q.PerPurchase); !ok || perPurchase <= 0 || perPurchase > limit {
			return nil, fmt.Errorf("%w: maxPerPurchase is above 0 and at most the limit", ErrInvalidInput)
		}
	}
	if r := q.Recurrence; r != nil && (r.Purchases < 1 || r.Purchases > 1000 || r.Every != "DAY" && r.Every != "WEEK" && r.Every != "MONTH") {
		return nil, fmt.Errorf("%w: recurrence is every DAY, WEEK or MONTH and 1..1000 purchases", ErrInvalidInput)
	}
	if q.ValidDays <= 0 || q.ValidDays > 365 {
		q.ValidDays = 7
	}
	switch {
	case q.MaxPurchases == 0:
		q.MaxPurchases = DefaultMaxPurchases
	case q.MaxPurchases < 0 || q.MaxPurchases > 1000:
		return nil, fmt.Errorf("%w: maxPurchases 1..1000", ErrInvalidInput)
	}
	pt := "PURCHASE_HITL" // paying on its own is off unless asked for and approved
	if q.Autonomous && !q.Attended {
		pt = "PURCHASE_AUTONOMOUS"
	}
	m := &Mandate{ID: newID("mdt_"), AgentID: agentID, CardholderID: q.CardholderID, CardRef: q.CardRef, Merchant: strings.Join(merchants, ", "),
		Merchants: merchants, MaxPurchases: q.MaxPurchases, MerchantID: q.MerchantID, Description: q.Description, LimitMinor: limit, PerPurchaseMinor: perPurchase, Recurrence: q.Recurrence, Currency: strings.ToUpper(q.Currency), PurchaseType: pt, Category: q.Category,
		Until: p.cfg.Now().AddDate(0, 0, q.ValidDays), Status: "PENDING_APPROVAL"}
	p.mu.Lock()
	p.mand[m.ID] = m
	p.mu.Unlock()
	how := "you approve each purchase"
	if pt == "PURCHASE_AUTONOMOUS" {
		how = "paying on its own"
	}
	p.cfg.Notify(m.CardholderID, fmt.Sprintf("Approve %s paying up to %s %s at %s (%s)", agentName(p, agentID), q.Limit, m.Currency, m.Merchant, how), p.ConsentURL(m.ID))
	return m, nil
}

// DefaultMaxPurchases is how many purchases a mandate covers unless the agent asks otherwise: a standing mandate keeps
// buying until then, its expiry or its limit (the sum of its purchases), whichever comes first. Attended mandates ask the
// cardholder for each purchase anyway.
const DefaultMaxPurchases = 100

// MaxMerchants is how many merchants one mandate may name.
const MaxMerchants = 20

// merchantList is a mandate's merchants: trimmed, no duplicates (case-insensitive), 1..MaxMerchants.
func merchantList(one string, many []string) ([]string, error) {
	var out []string
	seen := map[string]bool{}
	for _, x := range append([]string{one}, many...) {
		x = strings.TrimSpace(x)
		if x == "" || seen[strings.ToLower(x)] {
			continue
		}
		if strings.Contains(x, ",") || len(x) > 100 { // the network takes the merchants as one comma-separated list
			return nil, fmt.Errorf("%w: a merchant's name has no comma and at most 100 characters", ErrInvalidInput)
		}
		seen[strings.ToLower(x)] = true
		out = append(out, x)
	}
	switch {
	case len(out) == 0:
		return nil, fmt.Errorf("%w: at least one merchant (merchants: [...])", ErrInvalidInput)
	case len(out) > MaxMerchants:
		return nil, fmt.Errorf("%w: at most %d merchants per mandate", ErrInvalidInput, MaxMerchants)
	}
	return out, nil
}

// merchantIndex is the position of a merchant in the mandate's list (case-insensitive), or -1.
func (m *Mandate) merchantIndex(name string) int {
	for i, x := range m.Merchants {
		if strings.EqualFold(strings.TrimSpace(name), x) {
			return i
		}
	}
	return -1
}

// netMandateFor is the id of the network's mandate that names this merchant.
func (m *Mandate) netMandateFor(merchant string) string {
	for _, n := range m.network {
		for _, x := range n.Merchants {
			if strings.EqualFold(strings.TrimSpace(merchant), x) {
				return n.ID
			}
		}
	}
	return ""
}

func agentName(p *PSP, id string) string {
	p.mu.Lock()
	defer p.mu.Unlock()
	if a, ok := p.agents[id]; ok {
		return a.Name
	}
	return id
}

func (p *PSP) publicBase() string { return strings.TrimSuffix(p.cfg.PublicURL, "/") }

// ConsentURL is where the cardholder approves (or re-approves) a mandate.
func (p *PSP) ConsentURL(mandateID string) string {
	return p.publicBase() + "/consent/mandate/" + mandateID
}

// Mandate returns a mandate (agent's own only, unless agentID is empty: the consent pages).
func (p *PSP) Mandate(agentID, id string) (*Mandate, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	m, ok := p.mand[id]
	if !ok {
		return nil, ErrNotFound
	}
	if agentID != "" && m.AgentID != agentID {
		return nil, ErrForbidden
	}
	cp := *m
	return &cp, nil
}

// ApprovalOptions starts the cardholder's passkey assertion for a mandate (WebAuthn get).
func (p *PSP) ApprovalOptions(id string) (map[string]any, error) {
	m, err := p.Mandate("", id)
	if err != nil {
		return nil, err
	}
	if m.Status != "PENDING_APPROVAL" && m.Status != "STEP_UP_REQUIRED" && m.Status != "ACTIVE" {
		return nil, ErrState
	}
	c, err := p.card(m.CardRef)
	if err != nil {
		return nil, err
	}
	o, err := p.call("POST", "/vts/provisionedTokens/"+c.TokenID+"/attestation/options", map[string]any{"type": "AUTHENTICATE", "reasonCode": "PAYMENT", "clientReferenceId": m.ID})
	if err != nil {
		return nil, err
	}
	var a passkeyAuth
	a.Identifier, _ = o["identifier"].(string)
	a.Session, _ = o["dfpSessionId"].(string)
	p.mu.Lock()
	p.auths[m.ID] = a
	p.mu.Unlock()
	return o, nil
}

// Approve takes the cardholder's passkey assertion: a new mandate becomes a VIC instruction (and an SD-JWT); an active
// one is re-approved (risk step-up).
func (p *PSP) Approve(id string, assertion json.RawMessage) (*Mandate, error) {
	m, err := p.Mandate("", id)
	if err != nil {
		return nil, err
	}
	c, err := p.card(m.CardRef)
	if err != nil {
		return nil, err
	}
	now := p.cfg.Now()
	p.mu.Lock()
	left := m.LimitMinor - p.mandateSpent(m.ID) // a re-approval replaces the network's mandates: they start with what is left
	auth := p.auths[m.ID]
	delete(p.auths, m.ID)
	p.mu.Unlock()
	if left <= 0 {
		return nil, &LimitError{Code: CodeMandateLimit, LimitMinor: m.LimitMinor, Used: m.LimitMinor - left}
	}
	cl, err := p.client(m.AgentID, "credential-request")
	if err != nil {
		return nil, err
	}
	network := networkMandates(m.Merchants)
	body := map[string]any{"client": cl, "clientReferenceId": m.ID, "appInstance": p.appInstance(m.CardholderID),
		"consumerId": m.CardholderID, "tokenId": c.TokenID, "purchaseType": m.PurchaseType,
		"assuranceData": []any{map[string]any{"verificationType": "CARDHOLDER", "verificationEntity": "10", "verificationEvents": []string{"01"}, // the network's passkey page verified the cardholder
			"verificationMethod": "23", "verificationResults": "01", "verificationTimestamp": epoch(now),
			"methodResults": map[string]any{"identifier": auth.Identifier, "dfpSessionId": auth.Session,
				"fidoAssertionData": map[string]string{"code": base64.RawURLEncoding.EncodeToString(assertion)}}}},
		"mandates": vicMandates(m, network, left)}
	var out map[string]any
	if m.InstructionID == "" {
		out, err = p.call("POST", "/vacp/v1/instructions", body)
	} else {
		out, err = p.call("PUT", "/vacp/v1/instructions/"+m.InstructionID, body)
	}
	if err != nil {
		return nil, err
	}
	tok, err := p.mandateToken(m, now)
	if err != nil {
		return nil, err
	}
	p.mu.Lock()
	mm := p.mand[id]
	if mm.InstructionID == "" {
		mm.InstructionID, _ = out["instructionId"].(string)
	}
	mm.Status, mm.ApprovedAt, mm.Token, mm.coversNext, mm.network = "ACTIVE", now, tok, true, network
	cp := *mm
	p.mu.Unlock()
	log.Printf("agent-psp: mandate %s approved with the passkey (instruction %s, agent %s, %s up to %d.%02d %s)", id, cp.InstructionID, cp.AgentID, cp.Merchant, cp.LimitMinor/100, cp.LimitMinor%100, cp.Currency)
	return &cp, nil
}

// maxMerchantList is the longest preferredMerchantName the network takes.
const maxMerchantList = 255

// networkMandates puts the merchants on as few network mandates as their names fit in: normally one, so the network itself
// holds the sum across the merchants to the limit. With more, the PSP does (RequestCredential).
func networkMandates(merchants []string) []netMandate {
	var out []netMandate
	size := 0
	for _, x := range merchants {
		if len(out) == 0 || size+1+len(x) > maxMerchantList {
			out = append(out, netMandate{ID: newID("vmd_")})
			size = -1
		}
		n := &out[len(out)-1]
		n.Merchants = append(n.Merchants, x)
		size += 1 + len(x)
	}
	return out
}

func vicMandates(m *Mandate, network []netMandate, leftMinor int64) []any {
	what := m.Description
	if what == "" {
		what = "Purchases by the cardholder's agent"
	}
	out := make([]any, 0, len(network))
	for _, n := range network {
		out = append(out, map[string]any{"mandateId": n.ID, "preferredMerchantName": strings.Join(n.Merchants, ","), "description": what,
			"effectiveUntilTime": epoch(m.Until), "declineThreshold": map[string]string{"amount": money(leftMinor), "currencyCode": m.Currency}})
	}
	return out
}

// MandateType is the vct of the mandate token. It is DIFME's own: the token says who may buy what for how much, which is
// near Verifiable Intent's open payment mandate, but that is still a draft, so it does not borrow that name.
const MandateType = "urn:difme:agent-mandate:1"

// mandateToken is the mandate as an SD-JWT (IETF SD-JWT, ES256): signed by the PSP in the
// security module, merchant / limit / description / consent as selectively disclosable claims.
func (p *PSP) mandateToken(m *Mandate, approved time.Time) (string, error) {
	var sd []string
	var disclosures []string
	terms := [][2]any{{"merchants", m.Merchants}, {"amount_limit", map[string]any{"value": money(m.LimitMinor), "currency": m.Currency}},
		{"description", m.Description}, {"consent", map[string]any{"method": "passkey", "at": approved.Unix()}}}
	if m.PerPurchaseMinor > 0 {
		terms = append(terms, [2]any{"purchase_limit", map[string]any{"value": money(m.PerPurchaseMinor), "currency": m.Currency}})
	}
	if m.Recurrence != nil {
		terms = append(terms, [2]any{"recurrence", m.Recurrence})
	}
	for _, c := range terms {
		salt := make([]byte, 16)
		_, _ = rand.Read(salt)
		d, _ := json.Marshal([]any{base64.RawURLEncoding.EncodeToString(salt), c[0], c[1]})
		ds := base64.RawURLEncoding.EncodeToString(d)
		h := sha256.Sum256([]byte(ds))
		sd = append(sd, base64.RawURLEncoding.EncodeToString(h[:]))
		disclosures = append(disclosures, ds)
	}
	hdr, _ := json.Marshal(map[string]any{"alg": "ES256", "typ": "dc+sd-jwt", "kid": signKey})
	body := map[string]any{"iss": p.cfg.PublicURL, "sub": m.CardholderID, "iat": approved.Unix(), "exp": m.Until.Unix(),
		"vct": MandateType, "agent": m.AgentID, "mandate_id": m.ID, "instruction_id": m.InstructionID,
		"purchase_type": m.PurchaseType, "_sd": sd, "_sd_alg": "sha-256"}
	p.mu.Lock()
	if a := p.agents[m.AgentID]; a != nil && len(a.Key) > 0 {
		body["cnf"] = map[string]any{"jwk": map[string]string{"kty": "OKP", "crv": "Ed25519", "x": base64.RawURLEncoding.EncodeToString(a.Key)}}
	}
	p.mu.Unlock()
	claims, _ := json.Marshal(body)
	in := base64.RawURLEncoding.EncodeToString(hdr) + "." + base64.RawURLEncoding.EncodeToString(claims)
	sig, err := p.cfg.Keys.Sign([]byte(in))
	if err != nil {
		return "", err
	}
	return in + "." + base64.RawURLEncoding.EncodeToString(sig) + "~" + strings.Join(disclosures, "~") + "~", nil
}

// CancelMandate cancels a mandate (cardholder or agent).
func (p *PSP) CancelMandate(agentID, id string) error {
	m, err := p.Mandate(agentID, id)
	if err != nil {
		return err
	}
	if m.InstructionID != "" {
		cl, err := p.client(m.AgentID, "cancel-request")
		if err != nil {
			return err
		}
		if _, err := p.call("PUT", "/vacp/v2/instructions/"+m.InstructionID+"/cancel", map[string]any{"client": cl, "clientReferenceId": newID("cx_"),
			"appInstance": p.appInstance(m.CardholderID)}); err != nil {
			return err
		}
	}
	p.mu.Lock()
	p.mand[id].Status = "CANCELLED"
	p.mu.Unlock()
	return nil
}

// --- credentials ---

// CredentialRequest is an agent's purchase inside a mandate.
type CredentialRequest struct {
	Merchant    string `json:"merchant"`
	MerchantID  string `json:"merchantId,omitempty"`
	MerchantURL string `json:"merchantUrl"`
	Amount      string `json:"amount"`               // major units
	Channel     string `json:"channel"`              // "api" (token + cryptogram) or "browser" (one-time 3-digit code for a card form)
	ApprovalID  string `json:"approvalId,omitempty"` // the cardholder's approval of this purchase, when one was asked for
	Machine     bool   `json:"-"`                    // a machine-to-machine charge (MPP): agentTransactionType MACHINE
	DebitID     string `json:"debitId,omitempty"`    // a pre-notified debit (RBI rules, rbi.go)
	Reference   string `json:"reference,omitempty"`  // the agent's own id for this purchase: asked again with it, the same credential
}

// RequestCredential asks the network for one credential for this purchase. It comes back encrypted to the PSP and
// signed by the network; the PSP opens it (security module) and checks the signature before the agent gets it.
//
// With a Reference, an agent that never saw the answer asks again and gets the credential already issued for that
// purchase, so a retry neither takes the mandate's limit twice nor leaves a second credential about.
func (p *PSP) RequestCredential(agentID, mandateID string, q CredentialRequest) (*Credential, error) {
	if q.Reference == "" {
		return p.issueCredential(agentID, mandateID, q)
	}
	if len(q.Reference) > 64 {
		return nil, fmt.Errorf("%w: reference is at most 64 characters", ErrInvalidInput)
	}
	key := agentID + "|" + mandateID + "|" + q.Reference
	p.mu.Lock()
	r := p.refs[key]
	if r == nil {
		r = &reference{}
		p.refs[key] = r
	}
	p.mu.Unlock()
	r.mu.Lock() // one request per purchase at a time
	defer r.mu.Unlock()
	if r.issued == nil {
		c, err := p.issueCredential(agentID, mandateID, q)
		if err != nil {
			return nil, err
		}
		r.issued = c
		return c, nil
	}
	if amount, ok := minor(q.Amount); !ok || amount != r.issued.AmountMinor || !strings.EqualFold(q.Merchant, r.issued.Merchant) || q.MerchantID != r.issued.MerchantID {
		return nil, fmt.Errorf("%w: reference was used for another purchase", ErrInvalidInput)
	}
	return r.issued, nil
}

// reference is one purchase an agent named itself: its credential, once issued.
type reference struct {
	mu     sync.Mutex
	issued *Credential
}

func (p *PSP) issueCredential(agentID, mandateID string, q CredentialRequest) (*Credential, error) {
	m, err := p.Mandate(agentID, mandateID)
	if err != nil {
		return nil, err
	}
	// one purchase of a cardholder at a time: what it is checked against holds until it counts itself
	p.mu.Lock()
	one := p.buying[m.CardholderID]
	if one == nil {
		one = &sync.Mutex{}
		p.buying[m.CardholderID] = one
	}
	p.mu.Unlock()
	one.Lock()
	defer one.Unlock()
	if m, err = p.Mandate(agentID, mandateID); err != nil {
		return nil, err
	}
	p.mu.Lock()
	st := p.agentControls(m.CardholderID, m.AgentID).Status
	p.mu.Unlock()
	switch {
	case st == "REVOKED":
		return nil, ErrAgentRevoked
	case st == "PAUSED":
		return nil, ErrAgentPaused
	case m.Status != "ACTIVE" && m.Status != "STEP_UP_REQUIRED":
		return nil, ErrState
	}
	amount, ok := minor(q.Amount)
	if !ok || amount <= 0 || q.Merchant == "" {
		return nil, fmt.Errorf("%w: merchant and amount", ErrInvalidInput)
	}
	if m.merchantIndex(q.Merchant) < 0 {
		return nil, ErrMerchant
	}
	p.mu.Lock()
	left := m.LimitMinor - p.mandateSpent(m.ID)
	approved, _ := p.outcomes(m.ID, "")
	recent := p.purchasesThisPeriod(m)
	p.mu.Unlock()
	if m.PerPurchaseMinor > 0 && amount > m.PerPurchaseMinor {
		return nil, &LimitError{Code: CodePurchaseLimit, LimitMinor: m.PerPurchaseMinor}
	}
	if m.Recurrence != nil && recent >= m.Recurrence.Purchases {
		return nil, fmt.Errorf("%w (%s)", ErrRecurrence, m.Recurrence.text())
	}
	if approved >= m.MaxPurchases {
		return nil, fmt.Errorf("%w: the mandate's %d purchases are used", ErrState, m.MaxPurchases)
	}
	if amount > left {
		return nil, &LimitError{Code: CodeMandateLimit, LimitMinor: m.LimitMinor, Used: m.LimitMinor - left}
	}
	used, err := p.authorise(m, amount, q.Merchant, q.ApprovalID, q.DebitID)
	if err != nil {
		return nil, err
	}
	cr, err := p.requestCredential(m, q)
	if err != nil {
		p.giveBack(used)
	}
	return cr, err
}

func (p *PSP) requestCredential(m *Mandate, q CredentialRequest) (*Credential, error) {
	mandateID, netID := m.ID, m.netMandateFor(q.Merchant)
	if q.MerchantURL == "" {
		q.MerchantURL = "https://" + strings.ToLower(strings.ReplaceAll(q.Merchant, " ", "-")) + ".difme.local"
	}
	dt := "CARD_APPLICATION_CRYPTOGRAM_SHORT_FORM"
	if q.Channel == "browser" {
		dt = "DYNAMIC_CARD_SECURITY_CODE"
	}
	c, err := p.card(m.CardRef)
	if err != nil {
		return nil, err
	}
	cl, err := p.client(m.AgentID, "credential-request")
	if err != nil {
		return nil, err
	}
	ref := newID("tx_")
	td := map[string]any{"mandateReferenceData": []any{map[string]string{"mandateId": netID}}, "merchantName": q.Merchant, "merchantId": q.MerchantID, "merchantUrl": q.MerchantURL, "transactionReferenceId": ref,
		"transactionAmount": map[string]string{"transactionAmount": q.Amount, "transactionCurrencyCode": m.Currency}, "paymentOptions": map[string]any{"dynamicDataType": dt}}
	if q.Machine {
		td["agentTransactionType"] = "MACHINE"
	}
	out, err := p.call("POST", "/vacp/v2/instructions/"+m.InstructionID+"/credentials", map[string]any{"client": cl, "clientReferenceId": ref, "tokenId": c.TokenID, "transactionData": td})
	var ne *netError
	if errors.As(err, &ne) && ne.Reason == "STEP_UP_REQUIRED" {
		p.mu.Lock()
		p.mand[mandateID].Status = "STEP_UP_REQUIRED"
		p.mu.Unlock()
		p.cfg.Notify(m.CardholderID, fmt.Sprintf("Confirm %s %s at %s with your passkey", q.Amount, m.Currency, q.Merchant), p.ConsentURL(m.ID))
		return nil, ErrStepUp
	}
	if err != nil {
		return nil, err
	}
	payload, err := p.open(out)
	if err != nil {
		return nil, err
	}
	tk, _ := payload["token"].(map[string]any)
	dd, _ := payload["dynamicData"].(map[string]any)
	if dd["transactionReferenceId"] != ref {
		return nil, errors.New("credential: it is not for this transaction")
	}
	amt, _ := minor(q.Amount)
	cr := &Credential{Ref: newID("crd_"), MandateID: m.ID, InstructionID: m.InstructionID, TxnRef: ref, AmountMinor: amt, Currency: m.Currency,
		Merchant: q.Merchant, MerchantID: q.MerchantID, cardholderID: m.CardholderID, agentID: m.AgentID, issued: p.cfg.Now(), netMandate: netID}
	cr.Token, _ = tk["paymentToken"].(string)
	cr.ExpMonth, _ = tk["tokenExpirationMonth"].(string)
	cr.ExpYear, _ = tk["tokenExpirationYear"].(string)
	cr.ECI, _ = tk["eci"].(string)
	cr.Value, _ = dd["dynamicDataValue"].(string)
	cr.Type, _ = dd["dynamicDataType"].(string)
	cr.PAR, _ = payload["paymentAccountReference"].(string)
	cr.Last4, _ = payload["panLastFour"].(string)
	p.mu.Lock()
	p.creds[cr.Ref] = cr
	if c := p.cards[m.CardRef]; c != nil && len(cr.Last4) == 4 {
		c.Last4 = cr.Last4 // the bank may have replaced the card: the network says which one pays now
	}
	p.mand[mandateID].coversNext = false
	if p.mand[mandateID].Status == "STEP_UP_REQUIRED" {
		p.mand[mandateID].Status = "ACTIVE"
	}
	p.mu.Unlock()
	log.Printf("agent-psp: credential %s for mandate %s: %s %d.%02d at %s (%s, token ...%s)", cr.Ref, m.ID, m.Currency, amt/100, amt%100, q.Merchant, cr.Type, last4(cr.Token))
	return cr, nil
}

func last4(s string) string {
	if len(s) < 4 {
		return s
	}
	return s[len(s)-4:]
}

// open turns the network's answer into the credential: the payload's card metadata, and its secured claims from a JWE to
// the PSP (unwrapped in the security module) around a JWS by the network (checked against its published certificate).
func (p *PSP) open(answer map[string]any) (map[string]any, error) {
	out, _ := answer["payload"].(map[string]any)
	var body []byte
	signed := false
	switch {
	case out["encryptedSignedPayload"] != nil || out["encryptedPayload"] != nil:
		jwe, _ := out["encryptedSignedPayload"].(string)
		if jwe == "" {
			jwe, _ = out["encryptedPayload"].(string)
		}
		b, err := ntadapter.OpenJWE(p.cfg.Keys.Unwrap, jwe)
		if err != nil {
			return nil, fmt.Errorf("credential: %w", err)
		}
		body, signed = b, out["encryptedSignedPayload"] != nil
	case out["signedPayload"] != nil:
		s, _ := out["signedPayload"].(string)
		body, signed = []byte(s), true
	case out["token"] != nil:
		return nil, errors.New("credential: the network sent it in clear (message-level encryption not in force)")
	default:
		return nil, errors.New("credential: no payload")
	}
	if !signed {
		if !p.cfg.AllowUnsignedCredentials {
			return nil, errors.New("credential: not signed by the network")
		}
	} else {
		var err error
		if body, err = p.verifyNetwork(string(body)); err != nil {
			return nil, err
		}
	}
	m := map[string]any{"panLastFour": out["panLastFour"], "paymentAccountReference": out["paymentAccountReference"]}
	if err := json.Unmarshal(body, &m); err != nil {
		return nil, err
	}
	return m, nil
}

func (p *PSP) verifyNetwork(jws string) ([]byte, error) {
	parts := strings.Split(jws, ".")
	if len(parts) != 3 {
		return nil, errors.New("credential: not a compact JWS")
	}
	c, err := p.call("GET", "/vars/v1/signing-certificate", nil)
	if err != nil {
		return nil, err
	}
	x5c, _ := c["x5c"].([]any)
	if len(x5c) == 0 {
		return nil, errors.New("credential: no network signing certificate")
	}
	der, _ := base64.StdEncoding.DecodeString(fmt.Sprint(x5c[0]))
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	pub, ok := cert.PublicKey.(*rsa.PublicKey)
	if !ok {
		return nil, errors.New("credential: network certificate is not RSA")
	}
	sig, _ := base64.RawURLEncoding.DecodeString(parts[2])
	d := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if err := rsa.VerifyPSS(pub, crypto.SHA256, d[:], sig, &rsa.PSSOptions{SaltLength: rsa.PSSSaltLengthEqualsHash}); err != nil {
		return nil, fmt.Errorf("credential: network signature: %w", err)
	}
	return base64.RawURLEncoding.DecodeString(parts[1])
}

// outcomes counts a mandate's APPROVED purchases and, on one network mandate, its credentials without a final outcome.
// Caller holds p.mu.
func (p *PSP) outcomes(mandateID, netID string) (approved, open int) {
	for _, c := range p.creds {
		if c.MandateID != mandateID {
			continue
		}
		switch c.Confirmed {
		case "APPROVED":
			approved++
		case "", "PENDING":
			if c.netMandate == netID {
				open++
			}
		}
	}
	return
}

// Confirm reports a purchase's outcome to the network, once, with the mandate's status there: ACTIVE while it may still
// buy, COMPLETED with the last purchase it covers. DECLINED leaves the mandate usable; CANCELLED voids the credential. The
// network knows only those final outcomes: PENDING stays here until one follows, and ERROR (the charge failed) is told as
// DECLINED.
func (p *PSP) Confirm(agentID, credRef, status string) error {
	p.mu.Lock()
	cr, ok := p.creds[credRef]
	p.mu.Unlock()
	if !ok {
		return ErrNotFound
	}
	m, err := p.Mandate(agentID, cr.MandateID)
	if err != nil {
		return err
	}
	switch status {
	case "APPROVED", "DECLINED", "CANCELLED", "PENDING", "ERROR":
	default:
		return fmt.Errorf("%w: status APPROVED | DECLINED | CANCELLED | PENDING | ERROR", ErrInvalidInput)
	}
	told := status
	if status == "ERROR" {
		told = "DECLINED"
	}
	p.mu.Lock()
	switch cr.Confirmed {
	case "", "PENDING":
	case status:
		p.mu.Unlock()
		return nil
	default:
		p.mu.Unlock()
		return fmt.Errorf("%w: confirmed before as %s", ErrState, cr.Confirmed)
	}
	if status == "PENDING" {
		cr.Confirmed = status
		p.mu.Unlock()
		return nil
	}
	before := cr.sent
	cr.sent = told
	approved, open := p.outcomes(m.ID, cr.netMandate)
	p.mu.Unlock()
	mandateStatus := "ACTIVE"
	if told == "APPROVED" && approved+1 >= m.MaxPurchases && open <= 1 { // the open one is this purchase
		mandateStatus = "COMPLETED"
	}
	cl, err := p.client(m.AgentID, "confirmation-request")
	if err != nil {
		return err
	}
	if _, err := p.call("POST", "/vacp/v2/instructions/"+cr.InstructionID+"/confirmation", map[string]any{"client": cl, "clientReferenceId": newID("cf_"),
		"confirmationData": []any{map[string]any{"transactionReferenceId": cr.TxnRef, "transactionStatus": told,
			"transactionTimestamp": epoch(p.cfg.Now()), "mandateReferenceData": []any{map[string]string{"mandateId": cr.netMandate, "status": mandateStatus}},
			"transactionAmount": map[string]string{"transactionAmount": fmt.Sprintf("%d.%02d", cr.AmountMinor/100, cr.AmountMinor%100), "transactionCurrencyCode": cr.Currency}}}}); err != nil {
		var ne *netError
		if !errors.As(err, &ne) || ne.Reason != "DUPLICATE_TRANSACTION_REFERENCE_ID" || before != told {
			return err
		}
		// the network has this very outcome already: its answer to the first try was lost
	}
	p.mu.Lock()
	cr.Confirmed = status
	p.mu.Unlock()
	return nil
}

func minor(s string) (int64, bool) {
	s = strings.TrimSpace(s)
	whole, frac, _ := strings.Cut(s, ".")
	if whole == "" || len(frac) > 2 {
		return 0, false
	}
	for len(frac) < 2 {
		frac += "0"
	}
	var n int64
	for _, r := range whole + frac {
		if r < '0' || r > '9' {
			return 0, false
		}
		n = n*10 + int64(r-'0')
	}
	return n, true
}
