package vic

import (
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math/big"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
)

// --- request shapes [VIC-API] ---

type AgentSignature struct {
	Signature      string          `json:"signature"`
	SignatureInput json.RawMessage `json:"signatureInput"`
}

type Client struct {
	Agent struct {
		AgentID        string          `json:"agentId"`
		AgentSignature *AgentSignature `json:"agentSignature,omitempty"`
	} `json:"agent"`
	Authorization    string `json:"authorization,omitempty"`
	ExternalAppID    string `json:"externalAppId,omitempty"`
	RelationshipID   string `json:"relationshipId,omitempty"`
	ExternalClientID string `json:"externalClientId"` // the token requestor (TRID)
}

type Amount struct {
	TransactionAmount       string `json:"transactionAmount"`
	TransactionCurrencyCode string `json:"transactionCurrencyCode"`
	SubTotal                string `json:"subTotal,omitempty"`
	Tax                     string `json:"tax,omitempty"`
	Discount                string `json:"discount,omitempty"`
	ShippingAndHandling     string `json:"shippingAndHandling,omitempty"`
}

type MandateRef struct {
	MandateID string `json:"mandateId"`
}

type TransactionData struct {
	MerchantURL                string      `json:"merchantUrl"`
	MerchantName               string      `json:"merchantName"`
	MerchantID                 string      `json:"merchantId,omitempty"`
	TransactionAmount          Amount      `json:"transactionAmount"`
	TransactionReferenceID     string      `json:"transactionReferenceId"`
	TransactionReferenceIDType string      `json:"transactionReferenceIdType,omitempty"`
	DeliveryMethod             string      `json:"deliveryMethod,omitempty"`
	MandateReferenceData       *MandateRef `json:"mandateReferenceData,omitempty"`
	// DynamicDataType (DIFME extension; Visa's request field for it is not public) asks for the kind of credential:
	// CARD_APPLICATION_CRYPTOGRAM_SHORT_FORM (default: a TAVV, API channel) or DYNAMIC_CARD_SECURITY_CODE (a one-time
	// 3-digit code for a card form, browser channel).
	DynamicDataType string `json:"dynamicDataType,omitempty"`
	// AgentTransactionType (DIFME extension): MACHINE for a machine-to-machine purchase (an HTTP 402 / MPP charge), told
	// to the issuer as such; only within a mandate (not for a purchase the cardholder confirms in session).
	AgentTransactionType string `json:"agentTransactionType,omitempty"`
}

const (
	DynamicCryptogram = "CARD_APPLICATION_CRYPTOGRAM_SHORT_FORM"
	DynamicCode       = "DYNAMIC_CARD_SECURITY_CODE"
)

// UnixTime is Unix seconds sent as a JSON number or, as Visa's toolkit does, a string.
type UnixTime int64

func (u *UnixTime) UnmarshalJSON(b []byte) error {
	v := strings.Trim(string(b), `"`)
	if v == "" || v == "null" {
		*u = 0
		return nil
	}
	n, err := strconv.ParseInt(v, 10, 64)
	*u = UnixTime(n)
	return err
}

// Mandate [VIC-API] (Visa's toolkit: mandateId, preferredMerchantName, merchantCategory, merchantCategoryCode,
// declineThreshold {amount, currencyCode}, effectiveUntilTime, quantity, description, recurringFrequency).
type Mandate struct {
	MandateID            string   `json:"mandateId,omitempty"`
	PreferredMerchant    string   `json:"preferredMerchantName,omitempty"`
	MerchantCategory     string   `json:"merchantCategory,omitempty"`
	MerchantCategoryCode string   `json:"merchantCategoryCode,omitempty"`
	DeclineThreshold     Money    `json:"declineThreshold"`
	EffectiveUntilTime   UnixTime `json:"effectiveUntilTime"`
	Quantity             string   `json:"quantity,omitempty"`
	Description          string   `json:"description,omitempty"`
	RecurringFrequency   string   `json:"recurringFrequency,omitempty"`
	// MaxPurchases (DIFME extension; how Visa lets one non-recurring mandate cover many purchases is not public): how
	// many APPROVED purchases fulfil the mandate. 0 or 1: the first one does, as [VIC-API] describes; more lets a standing
	// mandate (a buying partner's agent buying for many shoppers) keep buying until then, its expiry, or the sum of its
	// purchases reaching declineThreshold, whichever comes first.
	MaxPurchases int `json:"maxPurchases,omitempty"`
}

// MaxStandingPurchases caps MaxPurchases.
const MaxStandingPurchases = 1000

type Money struct {
	Amount       string `json:"amount"`
	CurrencyCode string `json:"currencyCode"`
}

// Assurance [VIC-API]: verificationType DEVICE | CARDHOLDER, verificationEntity, verificationEvents,
// verificationMethod (02 app-based, 04 OTP, 23 FIDO2), verificationResults, verificationTimestamp.
type Assurance struct {
	VerificationType      string          `json:"verificationType,omitempty"`
	VerificationEntity    string          `json:"verificationEntity,omitempty"`
	VerificationEvents    []string        `json:"verificationEvents,omitempty"`
	VerificationMethod    string          `json:"verificationMethod"`
	VerificationResults   json.RawMessage `json:"verificationResults"`
	VerificationTimestamp UnixTime        `json:"verificationTimestamp,omitempty"`
}

type InstructionRequest struct {
	Client          Client                                                 `json:"client"`
	TokenID         string                                                 `json:"tokenId"`
	Consumer        struct{ ConsumerID, CountryCode, LanguageCode string } `json:"consumer"`
	Mandates        []Mandate                                              `json:"mandates"`
	PurchaseType    string                                                 `json:"purchaseType"`
	AssuranceData   []Assurance                                            `json:"assuranceData"`
	TransactionData TransactionData                                        `json:"transactionData"`
	ClientReference string                                                 `json:"clientReferenceId"`
	AppInstance     json.RawMessage                                        `json:"appInstance"`
}

type CredentialRequest struct {
	Client          Client          `json:"client"`
	TransactionData TransactionData `json:"transactionData"`
	ClientReference string          `json:"clientReferenceId"`
}

type Confirmation struct {
	TransactionReferenceID string      `json:"transactionReferenceId"`
	TransactionStatus      string      `json:"transactionStatus"`
	TransactionAmount      Amount      `json:"transactionAmount"`
	MandateReferenceData   *MandateRef `json:"mandateReferenceData"`
	TransactionTimestamp   int64       `json:"transactionTimestamp"`
}

type ConfirmationRequest struct {
	Client               Client         `json:"client"`
	ConfirmationData     []Confirmation `json:"confirmationData"`
	ClientReference      string         `json:"clientReferenceId"`
	InstructionCompleted bool           `json:"instructionCompleted"`
}

type CancelRequest struct {
	Client          Client          `json:"client"`
	AppInstance     json.RawMessage `json:"appInstance"`
	ClientReference string          `json:"clientReferenceId"`
}

// --- state ---

type mandate struct {
	Mandate
	completed  bool // a non-recurring mandate is fulfilled by an APPROVED purchase [VIC-API] (by MaxPurchases of them)
	approved   int  // APPROVED purchases so far
	limitMinor int64
	until      time.Time
	periods    map[string]bool // recurring: periods already charged
}

type txn struct {
	counted     bool // its APPROVED confirmation was counted against the mandate's MaxPurchases
	MandateID   string
	AmountMinor int64
	Status      string // ISSUED (credential out) | APPROVED | DECLINED | PENDING | ERROR | CANCELLED
	Network     string // the response code the network saw at authorisation (commerce event), "" before
}

type instruction struct {
	ID, TokenID, ConsumerID, Requestor, PurchaseType string
	AgentID                                          string // the agent that asked for the instruction
	Prompt                                           string // consumerPrompt (v1)
	Status                                           string
	Currency                                         string
	Mandates                                         []*mandate
	Created, AssuredAt, Expires                      time.Time
	Txns                                             map[string]*txn // transactionReferenceId
	Issued, Confirmed                                bool
	Events                                           []Event // commerce events (events.go), the last 50
}

type credential struct {
	Token    string
	byCrypto map[string]*binding // by field-48 value: "TAVV:…" for a cryptogram, "CVV2:nnn" for a one-time code
	issued   []time.Time         // for the 15-per-24h limit
	wrong    int                 // wrong one-time codes presented since the last right one
}

type binding struct {
	InstructionID, MandateID, TxnRef string
	Requestor                        string
	Transaction, Intent              string // HUMAN_PRESENT | HUMAN_NOT_PRESENT | MACHINE; the mandate's description
	AgentID, Provider                string // the agent and its provider (registration)
	MerchantName, MerchantID         string
	AmountMinor                      int64
	Currency                         string
	Expires                          time.Time
	Used                             bool
	Code                             bool // a one-time 3-digit code (no cryptogram for the token vault to check)
}

type agentKey struct {
	Alg string
	Key any
}

// --- message-level encryption of credentials ---

type mleKey struct {
	ID  string
	Key *rsa.PublicKey
}

// RegisterEncryptionKey files a token requestor's (agent PSP's) RSA public key for message-level encryption: from
// then on its credentials come back only as encryptedPayload, a JWE (RSA-OAEP-256 + A128GCM, kid = keyId) of the
// payload JSON, never as a clear payload. publicKey is PKIX DER, base64, RSA 2048 bits or more.
func (s *Service) RegisterEncryptionKey(requestor, keyID, publicKey string) *Error {
	der, err := base64.StdEncoding.DecodeString(publicKey)
	if err != nil || requestor == "" || keyID == "" {
		return invalid("keyId and a base64 PKIX publicKey are required")
	}
	k, err := x509.ParsePKIXPublicKey(der)
	pub, ok := k.(*rsa.PublicKey)
	if err != nil || !ok || pub.N.BitLen() < 2048 {
		return invalid("publicKey must be an RSA key of at least 2048 bits")
	}
	s.mu.Lock()
	s.mle[requestor] = mleKey{ID: keyID, Key: pub}
	s.mu.Unlock()
	return nil
}

// deliver puts the credential into the answer [VIC-API names]: signed by the network when it signs (signedPayload, a
// JWS PS256 with x5c), encrypted to the requestor's key when it registered one (encryptedPayload, or
// encryptedSignedPayload: the JWS inside a JWE); a clear payload only when neither applies. Caller holds s.mu.
func (s *Service) deliver(out map[string]any, requestor string, cred map[string]any) (map[string]any, *Error) {
	fail := func(what string, err error) (map[string]any, *Error) {
		return nil, &Error{HTTP: 500, Reason: "processingError", Status: "INTERNAL_SERVER_ERROR", Message: what + ": " + err.Error(), Code: "DECLINED", Category: "PROCESSING_ERROR", DetailCode: "PROCESSING_ERROR"}
	}
	body, _ := json.Marshal(cred)
	name := "payload"
	if s.cfg.Sign != nil {
		chain, err := s.cfg.SignChain()
		if err != nil {
			return fail("signing certificate", err)
		}
		hdr, _ := json.Marshal(map[string]any{"alg": "PS256", "kid": "vic-sign", "x5c": chain})
		in := base64.RawURLEncoding.EncodeToString(hdr) + "." + base64.RawURLEncoding.EncodeToString(body)
		sig, err := s.cfg.Sign([]byte(in))
		if err != nil {
			return fail("signature", err)
		}
		body, name = []byte(in+"."+base64.RawURLEncoding.EncodeToString(sig)), "signedPayload"
	}
	k, ok := s.mle[requestor]
	switch {
	case ok:
		jwe, err := ntadapter.EncryptJWE(k.Key, body, k.ID)
		if err != nil {
			return fail("encryption", err)
		}
		out[map[string]string{"payload": "encryptedPayload", "signedPayload": "encryptedSignedPayload"}[name]] = jwe
	case name == "signedPayload":
		out[name] = string(body)
	default:
		out[name] = cred
	}
	return out, nil
}

// KeyDirectory is the agent registry as a Web Bot Auth key directory (JWKS, IETF draft
// "HTTP Message Signatures Directory"): every registered Ed25519 agent key as an OKP JWK whose kid is its RFC 7638
// thumbprint (the keyid agents put in Signature-Input), with the agent's id. Merchants verify agent requests with it.
func (s *Service) KeyDirectory() map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	keys := []map[string]any{}
	for id, k := range s.agents {
		pub, ok := k.Key.(ed25519.PublicKey)
		if !ok {
			continue
		}
		agentID, _, _ := strings.Cut(id, "|")
		keys = append(keys, map[string]any{"kty": "OKP", "crv": "Ed25519", "x": base64.RawURLEncoding.EncodeToString(pub),
			"kid": Thumbprint(pub), "use": "sig", "agentId": agentID, "status": s.statusOf(agentID).Status})
	}
	return map[string]any{"keys": keys}
}

// Thumbprint is the RFC 7638 JWK thumbprint (SHA-256, base64url) of an Ed25519 key.
func Thumbprint(pub ed25519.PublicKey) string {
	d := sha256.Sum256([]byte(`{"crv":"Ed25519","kty":"OKP","x":"` + base64.RawURLEncoding.EncodeToString(pub) + `"}`))
	return base64.RawURLEncoding.EncodeToString(d[:])
}

// --- agent registry and signatures [VIC-CONCEPTS] ---

// Agent statuses in the registry. A paused agent can be resumed; a revoked one cannot, and gets no new keys.
const (
	AgentActive  = "ACTIVE"
	AgentPaused  = "PAUSED"
	AgentRevoked = "REVOKED"
)

type agentStatus struct {
	Status, Reason string
	Updated        time.Time
}

// statusOf is an agent's status (ACTIVE when never set). Caller holds s.mu.
func (s *Service) statusOf(agentID string) agentStatus {
	if st, ok := s.status[agentID]; ok {
		return st
	}
	return agentStatus{Status: AgentActive}
}

// SetAgentStatus pauses, resumes or revokes an agent: merchants' key directories carry the status (they refuse a
// paused or revoked agent's signed requests), and VIC refuses its instructions, credentials and confirmations.
func (s *Service) SetAgentStatus(agentID, status, reason string) (map[string]any, *Error) {
	status = strings.ToUpper(status)
	if status != AgentActive && status != AgentPaused && status != AgentRevoked {
		return nil, invalid("status must be ACTIVE, PAUSED or REVOKED")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	known := false
	for id := range s.agents {
		known = known || strings.HasPrefix(id, agentID+"|")
	}
	if !known {
		return nil, notFound("no such agent")
	}
	if cur := s.statusOf(agentID); cur.Status == AgentRevoked && status != AgentRevoked {
		return nil, conflict("agent is revoked")
	}
	s.status[agentID] = agentStatus{Status: status, Reason: reason, Updated: s.cfg.Now().UTC()}
	return s.agentView(agentID), nil
}

// Agent is an agent's registry entry: status and keys.
func (s *Service) Agent(agentID string) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	v := s.agentView(agentID)
	if len(v["keys"].([]map[string]any)) == 0 {
		return nil, notFound("no such agent")
	}
	return v, nil
}

// AgentKey is the registry's answer for one key id (the agent's key id or the key's thumbprint): whose it is and the
// agent's status, for a merchant that looks keys up one at a time.
func (s *Service) AgentKey(kid string) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for id, k := range s.agents {
		agentID, keyID, _ := strings.Cut(id, "|")
		thumb := ""
		if pub, ok := k.Key.(ed25519.PublicKey); ok {
			thumb = Thumbprint(pub)
		}
		if kid == keyID || (thumb != "" && kid == thumb) {
			st := s.statusOf(agentID)
			return map[string]any{"agentId": agentID, "keyId": keyID, "thumbprint": thumb, "alg": k.Alg, "status": st.Status, "reason": st.Reason}, nil
		}
	}
	return nil, notFound("no such key")
}

// agentView: caller holds s.mu.
func (s *Service) agentView(agentID string) map[string]any {
	keys := []map[string]any{}
	for id, k := range s.agents {
		a, keyID, _ := strings.Cut(id, "|")
		if a != agentID {
			continue
		}
		e := map[string]any{"keyId": keyID, "alg": k.Alg}
		if pub, ok := k.Key.(ed25519.PublicKey); ok {
			e["thumbprint"] = Thumbprint(pub)
		}
		keys = append(keys, e)
	}
	st := s.statusOf(agentID)
	v := map[string]any{"agentId": agentID, "status": st.Status, "keys": keys}
	if p, ok := s.profiles[agentID]; ok {
		v["registration"] = p
	}
	if st.Reason != "" {
		v["reason"] = st.Reason
	}
	if !st.Updated.IsZero() {
		v["statusUpdated"] = st.Updated.Format(time.RFC3339)
	}
	return v
}

// AgentProfile is an agent's registration (DIFME's record, shaped after what the networks publicly say an agent
// registration holds): who runs it (provider), its name and the name shown to cardholders, the public domain it
// acts from, a logo, where its signing keys are published (a Web Bot Auth key directory at that domain) and the AI
// models it uses. The provider goes to the issuer with every agent purchase.
type AgentProfile struct {
	Provider         string   `json:"provider"`
	Name             string   `json:"name"`
	PresentationName string   `json:"presentationName"`
	Domain           string   `json:"domain"`
	LogoURL          string   `json:"logoUrl,omitempty"`
	KeyDirectoryURL  string   `json:"keyDirectoryUrl"`
	Models           []string `json:"models"`
}

var hostRE = regexp.MustCompile(`^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$`)

// validate checks the record: https URLs at the agent's own domain (plain http only for a .local test domain).
func (p *AgentProfile) validate() *Error {
	p.Domain = strings.ToLower(strings.TrimSpace(p.Domain))
	if strings.TrimSpace(p.Provider) == "" || strings.TrimSpace(p.Name) == "" {
		return invalid("provider and name are required")
	}
	if p.PresentationName == "" {
		p.PresentationName = p.Name
	}
	if len(p.PresentationName) > 40 {
		return invalid("presentationName: at most 40 characters (it is shown to cardholders)")
	}
	if !hostRE.MatchString(p.Domain) {
		return invalid("domain: a public host name")
	}
	atDomain := func(field, u string) *Error {
		x, err := url.Parse(u)
		if err != nil || x.Host == "" {
			return invalid(field + ": an absolute URL")
		}
		local := strings.HasSuffix(p.Domain, ".local")
		if x.Scheme != "https" && !(local && x.Scheme == "http") {
			return invalid(field + ": https")
		}
		if h := strings.ToLower(x.Hostname()); h != p.Domain && !strings.HasSuffix(h, "."+p.Domain) {
			return invalid(field + ": at the agent's domain")
		}
		return nil
	}
	if e := atDomain("keyDirectoryUrl", p.KeyDirectoryURL); e != nil {
		return e
	}
	if !strings.HasSuffix(p.KeyDirectoryURL, "/.well-known/http-message-signatures-directory") {
		return invalid("keyDirectoryUrl: the domain's /.well-known/http-message-signatures-directory")
	}
	if p.LogoURL != "" {
		if e := atDomain("logoUrl", p.LogoURL); e != nil {
			return e
		}
	}
	if len(p.Models) == 0 || len(p.Models) > 20 {
		return invalid("models: 1 to 20 model names")
	}
	for _, m := range p.Models {
		if strings.TrimSpace(m) == "" || len(m) > 100 {
			return invalid("models: names of 1 to 100 characters")
		}
	}
	return nil
}

// SetAgentProfile files or replaces an agent's registration; a revoked agent's is final.
func (s *Service) SetAgentProfile(agentID string, p AgentProfile) (map[string]any, *Error) {
	if e := p.validate(); e != nil {
		return nil, e
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	known := false
	for id := range s.agents {
		known = known || strings.HasPrefix(id, agentID+"|")
	}
	if !known {
		return nil, notFound("no such agent")
	}
	if s.statusOf(agentID).Status == AgentRevoked {
		return nil, conflict("agent is revoked")
	}
	s.profiles[agentID] = p
	return s.agentView(agentID), nil
}

// agentRefused is VIC's answer to a paused or revoked agent (403). Caller holds s.mu.
func (s *Service) agentRefused(agentID string) *Error {
	switch st := s.statusOf(agentID); st.Status {
	case AgentPaused:
		return &Error{HTTP: 403, Reason: "agentPaused", Status: "FORBIDDEN", Message: "agent is paused in the registry", Code: "DECLINED", Category: "AUTHORIZATION_ERROR", DetailCode: "AGENT_PAUSED"}
	case AgentRevoked:
		return &Error{HTTP: 403, Reason: "agentRevoked", Status: "FORBIDDEN", Message: "agent is revoked in the registry", Code: "DECLINED", Category: "AUTHORIZATION_ERROR", DetailCode: "AGENT_REVOKED"}
	}
	return nil
}

// RegisterAgent files an agent's signing key (the Visa Agent Registry Service's part). publicKey is PKIX DER, base64.
func (s *Service) RegisterAgent(agentID, keyID, alg, publicKey string) *Error {
	der, err := base64.StdEncoding.DecodeString(publicKey)
	if err != nil || agentID == "" || keyID == "" {
		return invalid("agentId, keyId and a base64 PKIX publicKey are required")
	}
	k, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return invalid("publicKey: " + err.Error())
	}
	switch k.(type) {
	case ed25519.PublicKey:
		if alg != "Ed25519" {
			return invalid("alg must match the key (Ed25519)")
		}
	case *ecdsa.PublicKey:
		if alg != "ES256" {
			return invalid("alg must match the key (ES256)")
		}
	case *rsa.PublicKey:
		if alg != "RS256" && alg != "PS256" { // PS256: an agent PSP signing in its security module (ADR-030)
			return invalid("alg must match the key (RS256 or PS256)")
		}
	default:
		return invalid("unsupported key type")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.statusOf(agentID).Status == AgentRevoked {
		return conflict("agent is revoked")
	}
	s.agents[agentID+"|"+keyID] = agentKey{Alg: alg, Key: k}
	return nil
}

type sigInput struct {
	Created int64  `json:"created"`
	Expires int64  `json:"expires"`
	KeyID   string `json:"keyId"`
	Alg     string `json:"alg"`
	Nonce   string `json:"nonce"`
	Tag     string `json:"tag"`
}

// verifyAgent checks client.agent.agentSignature: a registered key, the expected tag, within created..expires, a nonce
// never seen before, and the signature over the signatureInput bytes as sent. The open-source agent id carries none.
// Caller holds s.mu.
func (s *Service) verifyAgent(c Client, tag string) *Error {
	if c.ExternalClientID == "" {
		return invalid("client.externalClientId is required")
	}
	if c.Agent.AgentID == OpenSourceAgentID {
		return nil
	}
	if tag != "cancel-request" { // a paused or revoked agent may still cancel what it holds
		if e := s.agentRefused(c.Agent.AgentID); e != nil {
			return e
		}
	}
	sig := c.Agent.AgentSignature
	if c.Agent.AgentID == "" || sig == nil {
		return unauthorised("client.agent.agentSignature is required for a registered agent")
	}
	var in sigInput
	if err := json.Unmarshal(sig.SignatureInput, &in); err != nil {
		return unauthorised("signatureInput")
	}
	now := s.cfg.Now().Unix()
	switch {
	case in.Tag != tag:
		return unauthorised("signatureInput.tag must be " + tag)
	case now < in.Created-60 || now > in.Expires:
		return unauthorised("agent signature outside its validity")
	case in.Nonce == "":
		return unauthorised("signatureInput.nonce is required")
	}
	k, ok := s.agents[c.Agent.AgentID+"|"+in.KeyID]
	if !ok || k.Alg != in.Alg {
		return unauthorised("agent key not registered")
	}
	nk := c.Agent.AgentID + "|" + in.Nonce
	if _, seen := s.nonces[nk]; seen {
		return unauthorised("agent signature already used")
	}
	raw, err := base64.StdEncoding.DecodeString(sig.Signature)
	if err != nil {
		return unauthorised("signature encoding")
	}
	msg := []byte(sig.SignatureInput)
	h := sha256.Sum256(msg)
	valid := false
	switch key := k.Key.(type) {
	case ed25519.PublicKey:
		valid = ed25519.Verify(key, msg, raw)
	case *ecdsa.PublicKey:
		valid = ecdsa.VerifyASN1(key, h[:], raw)
	case *rsa.PublicKey:
		if k.Alg == "PS256" {
			valid = rsa.VerifyPSS(key, crypto.SHA256, h[:], raw, &rsa.PSSOptions{SaltLength: rsa.PSSSaltLengthEqualsHash}) == nil
		} else {
			valid = rsa.VerifyPKCS1v15(key, crypto.SHA256, h[:], raw) == nil
		}
	}
	if !valid {
		return unauthorised("agent signature does not verify")
	}
	for n, exp := range s.nonces { // keep the nonce set small
		if time.Unix(now, 0).After(exp) {
			delete(s.nonces, n)
		}
	}
	s.nonces[nk] = time.Unix(in.Expires, 0)
	return nil
}

// --- amounts ---

func minor(v string) (int64, bool) {
	v = strings.TrimSpace(v)
	whole, frac, _ := strings.Cut(v, ".")
	if whole == "" || len(frac) > 2 {
		return 0, false
	}
	frac = (frac + "00")[:2]
	w, err1 := strconv.ParseInt(whole, 10, 64)
	f, err2 := strconv.ParseInt(frac, 10, 64)
	if err1 != nil || err2 != nil || w < 0 {
		return 0, false
	}
	return w*100 + f, true
}

func period(freq string, t time.Time) string {
	switch freq {
	case "DAILY":
		return t.Format("2006-01-02")
	case "WEEKLY":
		y, w := t.ISOWeek()
		return fmt.Sprintf("%d-W%02d", y, w)
	case "MONTHLY":
		return t.Format("2006-01")
	case "YEARLY":
		return t.Format("2006")
	}
	return ""
}

// --- VIC operations ---

// checkAssurance is the consumer's approval of the instruction. FIDO2 (23): the passkey assertion on the AUTHENTICATE
// challenge of clientReferenceId, verified here. App-based (02) or OTP (04) authentication done by the agent: Visa
// accepts the agent's attestation; DIFME accepts it only from a registered agent whose signature was verified, with a
// successful result ("01"). Caller holds s.mu.
func (s *Service) checkAssurance(t *provisionedToken, c Client, clientRef string, a []Assurance) *Error {
	if len(a) == 0 {
		return unauthorised("assuranceData is required")
	}
	switch a[0].VerificationMethod {
	case "23":
		return s.verifyAssertion(t, clientRef, a[0].VerificationResults)
	case "02", "04":
		if c.Agent.AgentID == "" || c.Agent.AgentID == OpenSourceAgentID || c.Agent.AgentSignature == nil {
			return unauthorised("an agent-attested verification needs a registered, signing agent")
		}
		if strings.Trim(string(a[0].VerificationResults), `"`) != "01" {
			return unauthorised("verificationResults must be 01 (successful)")
		}
		return nil
	}
	return unauthorised("verificationMethod must be 02, 04 or 23")
}

// newInstruction checks the token, the consumer's approval and the mandates, and files an ACTIVE instruction. The
// agent signature has been verified. Caller holds s.mu.
func (s *Service) newInstruction(c Client, tokenID, consumerID, purchaseType, clientRef string, appInstance json.RawMessage,
	mandates []Mandate, assurance []Assurance) (*instruction, *provisionedToken, *Error) {
	if clientRef == "" || len(appInstance) == 0 {
		return nil, nil, invalid("clientReferenceId and appInstance are required")
	}
	t, e := s.token(tokenID)
	if e != nil {
		return nil, nil, e
	}
	if t.Requestor != c.ExternalClientID {
		return nil, nil, unauthorised("tokenId belongs to another token requestor")
	}
	if consumerID != "" && consumerID != t.ConsumerID {
		return nil, nil, invalid("consumerId must be the one the token was enrolled under")
	}
	switch purchaseType {
	case PurchaseHITL, PurchaseAutonomous, PurchaseRecurring:
	default:
		return nil, nil, invalid("purchaseType must be PURCHASE_HITL, PURCHASE_AUTONOMOUS or PURCHASE_RECURRING")
	}
	if len(mandates) == 0 || len(mandates) > MaxMandatesPerInstruction {
		return nil, nil, invalid(fmt.Sprintf("1 to %d mandates per instruction", MaxMandatesPerInstruction))
	}
	if e := s.checkAssurance(t, c, clientRef, assurance); e != nil {
		return nil, nil, e
	}
	now := s.cfg.Now()
	agentID := c.Agent.AgentID
	in := &instruction{ID: newID("vin_"), TokenID: t.ID, ConsumerID: t.ConsumerID, Requestor: t.Requestor, PurchaseType: purchaseType, AgentID: agentID,
		Status: StatusActive, Created: now, AssuredAt: now, Expires: now.Add(DefaultInstructionExpiry), Txns: map[string]*txn{}}
	ms, e := buildMandates(mandates, purchaseType, now, in.Expires)
	if e != nil {
		return nil, nil, e
	}
	in.setMandates(ms)
	s.instr[in.ID] = in
	t.VICEnrolled = true // v2 enrols the consumer inline
	log.Printf("vic: instruction %s (%s, %d mandate(s)) for card ...%s, requestor %s", in.ID, in.PurchaseType, len(in.Mandates), t.Last4, t.Requestor)
	return in, t, nil
}

// buildMandates validates mandates [VIC-CONCEPTS]: a declineThreshold, one currency, an effectiveUntilTime in the
// future (default: the instruction's expiry), recurrence only WEEKLY/MONTHLY/YEARLY and at most 5 years.
func buildMandates(ms []Mandate, purchaseType string, now, defaultUntil time.Time) ([]*mandate, *Error) {
	out, currency := make([]*mandate, 0, len(ms)), ""
	for i, m := range ms {
		lim, ok := minor(m.DeclineThreshold.Amount)
		if !ok || lim <= 0 || len(m.DeclineThreshold.CurrencyCode) != 3 {
			return nil, invalid(fmt.Sprintf("mandates[%d].declineThreshold needs amount and currencyCode", i))
		}
		until := time.Unix(int64(m.EffectiveUntilTime), 0)
		if m.EffectiveUntilTime == 0 {
			until = defaultUntil
		}
		if !until.After(now) {
			return nil, invalid(fmt.Sprintf("mandates[%d].effectiveUntilTime is in the past", i))
		}
		switch m.RecurringFrequency {
		case "":
			if purchaseType == PurchaseRecurring {
				return nil, invalid("a recurring instruction needs recurringFrequency on its mandates")
			}
		case "DAILY", "WEEKLY", "MONTHLY", "YEARLY", "UNTIL_EXPIRY": // [VIC-API] RecurringFrequency
			if until.Sub(now) > MaxYearlyRecurrence {
				return nil, invalid("recurrence is limited to 5 years")
			}
		default:
			return nil, invalid("recurringFrequency must be DAILY, WEEKLY, MONTHLY, YEARLY or UNTIL_EXPIRY")
		}
		if currency == "" {
			currency = m.DeclineThreshold.CurrencyCode
		} else if currency != m.DeclineThreshold.CurrencyCode {
			return nil, declined("CURRENCY_MISMATCH", "all mandates of an instruction use one currency")
		}
		if m.MaxPurchases < 0 || m.MaxPurchases > MaxStandingPurchases {
			return nil, invalid(fmt.Sprintf("mandates[%d].maxPurchases must be 0..%d", i, MaxStandingPurchases))
		}
		if m.MandateID == "" {
			m.MandateID = newID("vmd_")
		}
		out = append(out, &mandate{Mandate: m, limitMinor: lim, until: until, periods: map[string]bool{}})
	}
	return out, nil
}

// setMandates installs the mandates: currency from them, and the instruction lives as long as its longest mandate.
func (in *instruction) setMandates(ms []*mandate) {
	in.Mandates, in.Currency = ms, ms[0].DeclineThreshold.CurrencyCode
	for _, m := range ms {
		if m.until.After(in.Expires) {
			in.Expires = m.until
		}
	}
}

func (in *instruction) mandateSummary() []map[string]any {
	out := make([]map[string]any, 0, len(in.Mandates))
	for _, m := range in.Mandates {
		out = append(out, map[string]any{"mandateId": m.MandateID, "declineThreshold": m.DeclineThreshold, "effectiveUntilTime": strconv.FormatInt(m.until.Unix(), 10)})
	}
	return out
}

// CredentialsForInstruction is POST /vacp/v2/credentials-for-instruction [VIC-API]: consumer approval is checked, the
// instruction and its mandates are created, and the first credential is issued, in one call.
func (s *Service) CredentialsForInstruction(q InstructionRequest) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if e := s.verifyAgent(q.Client, "credential-request"); e != nil {
		return nil, e
	}
	in, t, e := s.newInstruction(q.Client, q.TokenID, q.Consumer.ConsumerID, q.PurchaseType, q.ClientReference, q.AppInstance, q.Mandates, q.AssuranceData)
	if e != nil {
		return nil, e
	}
	cred, e := s.issue(in, t, q.TransactionData, true) // the cardholder was just verified (assuranceData)
	if e != nil {
		delete(s.instr, in.ID)
		return nil, e
	}
	return s.deliver(map[string]any{"instructionId": in.ID, "clientReferenceId": q.ClientReference, "mandates": in.mandateSummary()}, in.Requestor, cred)
}

// InstructionCredentials is POST /vacp/v2/instructions/{id}/credentials [VIC-API]: a further credential on a mandate,
// with a fresh agent signature; no consumer approval (the mandate is the approval).
func (s *Service) InstructionCredentials(id string, q CredentialRequest) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if e := s.verifyAgent(q.Client, "credential-request"); e != nil {
		return nil, e
	}
	in, e := s.active(id)
	if e != nil {
		return nil, e
	}
	if in.Requestor != q.Client.ExternalClientID {
		return nil, unauthorised("instruction belongs to another token requestor")
	}
	if in.PurchaseType != PurchaseRecurring && s.cfg.Now().Sub(in.AssuredAt) > ReauthAfter {
		return nil, expired("AUTHORIZATION_EXPIRED", "consumer authentication is older than 7 days: create a new instruction")
	}
	t, e := s.token(in.TokenID)
	if e != nil {
		return nil, e
	}
	// a passkey approval of this instruction in the last StepUpWindow (instruction created or re-approved through
	// PUT /vacp/v1/instructions) is the step-up an ALERT needs: the cardholder is there now
	cred, e := s.issue(in, t, q.TransactionData, s.cfg.Now().Sub(in.AssuredAt) < StepUpWindow)
	if e != nil {
		return nil, e
	}
	return s.deliver(map[string]any{"instructionId": in.ID, "clientReferenceId": q.ClientReference}, in.Requestor, cred)
}

func (s *Service) active(id string) (*instruction, *Error) {
	in, ok := s.instr[id]
	if !ok {
		return nil, notFound("instructionId not found")
	}
	if in.Status == StatusActive && s.cfg.Now().After(in.Expires) {
		in.Status = StatusExpired
	}
	if in.Status != StatusActive {
		return nil, conflict("instruction is " + in.Status)
	}
	return in, nil
}

// issue checks the purchase against the chosen mandate, asks Risk, and returns the credential payload. verified: the
// cardholder authenticated in this very request (a passkey assertion in assuranceData), which is the step-up an ALERT
// needs. Caller holds s.mu.
func (s *Service) issue(in *instruction, t *provisionedToken, td TransactionData, verified bool) (map[string]any, *Error) {
	now := s.cfg.Now()
	if in.AgentID != "" { // the agent the mandate was made for, whoever asks for the credential
		if e := s.agentRefused(in.AgentID); e != nil {
			return nil, e
		}
	}
	if td.TransactionReferenceID == "" || td.MerchantName == "" || td.MerchantURL == "" {
		return nil, invalid("transactionData needs merchantUrl, merchantName and transactionReferenceId")
	}
	if _, dup := in.Txns[td.TransactionReferenceID]; dup {
		return nil, invalid("transactionReferenceId must be unique per instruction")
	}
	if td.TransactionReferenceIDType != "" && td.TransactionReferenceIDType != "ENCRYPTED" {
		return nil, invalid("transactionReferenceIdType must be ENCRYPTED")
	}
	code := false
	switch td.DynamicDataType {
	case "", DynamicCryptogram:
	case DynamicCode:
		code = true
	default:
		return nil, invalid("transactionData.dynamicDataType must be " + DynamicCryptogram + " or " + DynamicCode)
	}
	amt, ok := minor(td.TransactionAmount.TransactionAmount)
	if !ok || amt <= 0 {
		return nil, invalid("transactionData.transactionAmount.transactionAmount")
	}
	if td.TransactionAmount.TransactionCurrencyCode != in.Currency {
		return nil, declined("CURRENCY_MISMATCH", "transaction currency differs from the mandate's")
	}
	var m *mandate
	if ref := td.MandateReferenceData; ref != nil && ref.MandateID != "" {
		for _, x := range in.Mandates {
			if x.MandateID == ref.MandateID {
				m = x
			}
		}
		if m == nil {
			return nil, notFound("mandateId not on this instruction")
		}
	} else if len(in.Mandates) == 1 {
		m = in.Mandates[0]
	} else {
		return nil, invalid("transactionData.mandateReferenceData.mandateId is required with several mandates")
	}
	if now.After(m.until) {
		return nil, expired("AUTHORIZATION_EXPIRED", "mandate past its effectiveUntilTime")
	}
	if m.completed {
		return nil, conflict("mandate already completed by an approved purchase")
	}
	if m.PreferredMerchant != "" && !strings.EqualFold(strings.TrimSpace(m.PreferredMerchant), strings.TrimSpace(td.MerchantName)) {
		return nil, declined("MERCHANT_MISMATCH", "merchant is not the mandate's preferred merchant")
	}
	if amt > m.limitMinor {
		return nil, declined("THRESHOLD_EXCEEDED", "amount above the mandate's declineThreshold")
	}
	kind := agentTransaction(in.PurchaseType)
	switch strings.ToUpper(td.AgentTransactionType) {
	case "":
	case "MACHINE":
		if in.PurchaseType == PurchaseHITL {
			return nil, invalid("agentTransactionType MACHINE needs a mandate the agent pays within (not a purchase confirmed in session)")
		}
		kind = "MACHINE"
	default:
		return nil, invalid("agentTransactionType must be MACHINE when sent")
	}
	var p string
	if m.RecurringFrequency != "" {
		if p = period(m.RecurringFrequency, now); m.periods[p] {
			return nil, declined("THRESHOLD_EXCEEDED", "the mandate's recurringFrequency allows one purchase per period")
		}
	} else {
		var used int64 // [VIC-CONCEPTS] the threshold applies to the sum of the mandate's purchases
		for _, x := range in.Txns {
			if x.MandateID == m.MandateID && x.Status != TxnDeclined && x.Status != TxnCancelled && x.Status != TxnError {
				used += x.AmountMinor
			}
		}
		if used+amt > m.limitMinor {
			return nil, declined("THRESHOLD_EXCEEDED", fmt.Sprintf("mandate has %d.%02d left", (m.limitMinor-used)/100, (m.limitMinor-used)%100))
		}
	}
	c := s.creds[t.Token]
	if c == nil {
		c = &credential{Token: t.Token, byCrypto: map[string]*binding{}}
		s.creds[t.Token] = c
	}
	recent := c.issued[:0]
	for _, at := range c.issued {
		if now.Sub(at) < 24*time.Hour {
			recent = append(recent, at)
		}
	}
	c.issued = recent
	if len(c.issued) >= MaxCryptogramsPer24h {
		return nil, declined("CRYPTOGRAM_LIMIT", "15 cryptograms per token in 24 hours")
	}
	if e := s.risk(in, t, td, amt, verified); e != nil {
		return nil, e
	}
	if _, dup := in.Txns[td.TransactionReferenceID]; dup { // a concurrent request with the same reference won
		return nil, invalid("transactionReferenceId must be unique per instruction")
	}
	var crypto string
	var err error
	lifetime, dtype := CryptogramLifetime, DynamicCryptogram
	if code {
		lifetime, dtype = DynamicCodeLifetime, DynamicCode
		crypto, err = c.newCode(now)
	} else {
		s.mu.Unlock() // the TAVV comes from the security module (a network call)
		crypto, err = s.vault.Cryptogram(t.Token, t.Requestor, amt)
		s.mu.Lock()
	}
	if _, dup := in.Txns[td.TransactionReferenceID]; dup { // a concurrent request with the same reference won
		return nil, invalid("transactionReferenceId must be unique per instruction")
	}
	if err != nil {
		return nil, &Error{HTTP: 500, Reason: "processingError", Status: "INTERNAL_SERVER_ERROR", Message: "cryptogram: " + err.Error(), Code: "DECLINED", Category: "PROCESSING_ERROR", DetailCode: "PROCESSING_ERROR"}
	}
	c.issued = append(c.issued, now)
	c.byCrypto[crypto] = &binding{InstructionID: in.ID, MandateID: m.MandateID, TxnRef: td.TransactionReferenceID, Requestor: in.Requestor, Transaction: kind, Intent: intent(m), MerchantName: td.MerchantName,
		AgentID: in.AgentID, Provider: s.profiles[in.AgentID].Provider,
		MerchantID: td.MerchantID, AmountMinor: amt, Currency: in.Currency, Expires: now.Add(lifetime), Code: code}
	in.Txns[td.TransactionReferenceID] = &txn{MandateID: m.MandateID, AmountMinor: amt, Status: "ISSUED"}
	if p != "" {
		m.periods[p] = true
	}
	in.Issued = true
	log.Printf("vic: credential issued on instruction %s mandate %s for %s %d.%02d at %s (token ...%s)",
		in.ID, m.MandateID, in.Currency, amt/100, amt%100, td.MerchantName, t.Token[len(t.Token)-4:])
	// [VIC-API] payload: network, panLastFour, panExpirationYear/Month, paymentAccountReference, and the credential. Visa
	// returns the credential inside signedPayload (JWS) or encryptedSignedPayload (JWE); its claim names are not public,
	// so DIFME uses those of Visa's v1 PaymentTokenExtended and the MPP card credential [MPP]: token {paymentToken,
	// tokenExpirationMonth, tokenExpirationYear, eci}, dynamicData {dynamicDataValue, dynamicDataType,
	// dynamicDataExpiration}. Returned in clear here (signing in the security module: ADR-030 step 3).
	return map[string]any{"network": "visa", "panLastFour": t.Last4, "panExpirationMonth": t.ExpMonth, "panExpirationYear": t.ExpYear,
		"paymentAccountReference": s.par(t),
		"token":                   map[string]any{"paymentToken": t.Token, "tokenExpirationMonth": t.ExpMonth, "tokenExpirationYear": t.ExpYear, "eci": "07"},
		"dynamicData":             map[string]any{"dynamicDataValue": strings.TrimPrefix(crypto, "CVV2:"), "dynamicDataType": dtype, "dynamicDataExpiration": now.Add(lifetime).Unix()},
		"mandateId":               m.MandateID, "transactionReferenceId": td.TransactionReferenceID}, nil
}

// risk asks FRM before a credential is released (real time, like a card checkout): INTERDICT, or no verdict (FRM
// unreachable: fail closed), refuses; ALERT passes only with a step-up, the cardholder verified in this request.
// Without one, an attended purchase (HITL) gets STEP_UP_REQUIRED (the agent brings the cardholder back for a passkey
// approval: a new instruction) and an unattended one RISK_DECLINED (nobody to step up). Caller holds s.mu; it is
// released during the call.
func (s *Service) risk(in *instruction, t *provisionedToken, td TransactionData, amt int64, verified bool) *Error {
	if s.cfg.Risk == nil {
		return nil
	}
	payer, merchant := s.par(t), td.MerchantID
	if merchant == "" {
		merchant = td.MerchantName
	}
	s.mu.Unlock()
	newMerchant := true // has this card's token paid at this merchant before (an agent credential that was used)?
	if c := s.creds[t.Token]; c != nil {
		for _, b := range c.byCrypto {
			if b.Used && strings.EqualFold(strings.TrimSpace(b.MerchantName), strings.TrimSpace(td.MerchantName)) {
				newMerchant = false
			}
		}
	}
	difme := map[string]any{"channel": "agent", "attended": in.PurchaseType == PurchaseHITL, "verifiedNow": verified,
		"agentId": in.AgentID, "purchaseType": in.PurchaseType, "newMerchant": newMerchant}
	verdict, detail := s.cfg.Risk.Evaluate(context.Background(), "vic-"+in.ID+"-"+td.TransactionReferenceID, payer, merchant, amt, in.Currency, difme)
	s.mu.Lock()
	log.Printf("vic: risk for instruction %s (%s, %s): %s %s", in.ID, in.PurchaseType, map[bool]string{true: "cardholder verified now", false: "on the mandate"}[verified], verdict, detail)
	switch {
	case verdict == "NO_ALERT":
		return nil
	case verdict == "ALERT" && verified:
		return nil // stepped up: the cardholder approved this purchase with the passkey just now
	case verdict == "ALERT" && in.PurchaseType == PurchaseHITL:
		return declined("STEP_UP_REQUIRED", "risk alert: the cardholder must approve this purchase with the passkey")
	case verdict == "ALERT":
		return declined("RISK_DECLINED", "risk alert on a purchase without the cardholder")
	case verdict == "INTERDICT":
		return declined("RISK_DECLINED", "interdicted by fraud and risk management")
	}
	return declined("RISK_DECLINED", "no risk verdict (fail closed): "+detail)
}

// par is the Payment Account Reference of the card behind a token: stable across all its tokens (loyalty, velocity,
// returns), random so it reveals nothing about the card number. Caller holds s.mu.
func (s *Service) par(t *provisionedToken) string {
	e := s.enroll[t.EnrollmentID]
	if e == nil {
		return ""
	}
	if p, ok := s.pars[e.PAN]; ok {
		return p
	}
	p := "V001" + strings.ToUpper((newID("") + newID(""))[:25]) // 29 characters, as a PAR
	s.pars[e.PAN] = p
	return p
}

// Confirm is POST /vacp/v2/instructions/{id}/confirmation [VIC-API]: the outcome of each purchase. CANCELLED makes that
// credential unusable; instructionCompleted closes the instruction.
func (s *Service) Confirm(id string, q ConfirmationRequest) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if e := s.verifyAgent(q.Client, "confirmation-request"); e != nil {
		return nil, e
	}
	in, ok := s.instr[id]
	if !ok {
		return nil, notFound("instructionId not found")
	}
	if in.Requestor != q.Client.ExternalClientID {
		return nil, unauthorised("instruction belongs to another token requestor")
	}
	if len(q.ConfirmationData) == 0 || q.ClientReference == "" {
		return nil, invalid("confirmationData (at least one) and clientReferenceId are required")
	}
	for i, c := range q.ConfirmationData {
		x, ok := in.Txns[c.TransactionReferenceID]
		if !ok {
			return nil, notFound(fmt.Sprintf("confirmationData[%d].transactionReferenceId has no credential", i))
		}
		switch c.TransactionStatus {
		case TxnApproved, TxnDeclined, TxnPending, TxnError, TxnCancelled:
		default:
			return nil, invalid(fmt.Sprintf("confirmationData[%d].transactionStatus", i))
		}
		x.Status = c.TransactionStatus
		if c.TransactionStatus == TxnApproved {
			for _, m := range in.Mandates {
				if m.MandateID == x.MandateID && m.RecurringFrequency == "" && x.Status == TxnApproved && !x.counted {
					x.counted = true // a repeated APPROVED confirmation counts once
					m.approved++
					// fulfilled; a DECLINED purchase leaves the mandate ACTIVE for a new credential
					m.completed = m.approved >= max(1, m.MaxPurchases)
				}
			}
		}
		if c.TransactionStatus == TxnCancelled {
			if cr := s.creds[s.tokens[in.TokenID].Token]; cr != nil {
				for _, b := range cr.byCrypto {
					if b.InstructionID == in.ID && b.TxnRef == c.TransactionReferenceID {
						b.Used = true // unusable from now on
					}
				}
			}
		}
	}
	in.Confirmed = true
	if q.InstructionCompleted && in.Status == StatusActive {
		in.Status = StatusCompleted
	}
	return map[string]any{"clientReferenceId": q.ClientReference}, nil // [VIC-API] ConfirmationResponseV2
}

// Cancel is PUT /vacp/v2/instructions/{id}/cancel [VIC-API]: ACTIVE only; after a credential was issued, a
// confirmation must come first. Issued credentials stay valid for their merchant.
func (s *Service) Cancel(id string, q CancelRequest) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if e := s.verifyAgent(q.Client, "cancel-request"); e != nil {
		return nil, e
	}
	if q.ClientReference == "" || len(q.AppInstance) == 0 {
		return nil, invalid("clientReferenceId and appInstance are required")
	}
	in, e := s.active(id)
	if e != nil {
		return nil, e
	}
	if in.Requestor != q.Client.ExternalClientID {
		return nil, unauthorised("instruction belongs to another token requestor")
	}
	if in.Issued && !in.Confirmed {
		return nil, conflict("a credential was issued: confirm the transaction before cancelling")
	}
	in.Status = StatusCancelled
	return map[string]any{"instructionId": in.ID, "clientReferenceId": q.ClientReference}, nil
}

// Authorize is the scheme's check when an authorisation carries a VIC credential: the cryptogram must have been issued
// for an instruction, be unused and unexpired, and the purchase must be at its merchant for at most its amount. It
// returns the binding (the authorisation is then marked agent-initiated) or ErrNotBound for a token cryptogram that
// isn't a VIC credential (ordinary network-token payments are checked by the vault alone).
func (s *Service) Authorize(token, cryptogram, merchantName, merchantID string, amountMinor int64) (*binding, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.creds[token]
	if c == nil {
		return nil, ErrNotBound
	}
	b, ok := c.byCrypto[cryptogram]
	if !ok {
		if strings.HasPrefix(cryptogram, "CVV2:") && c.outstandingCodes(s.cfg.Now()) > 0 {
			// a card-form payment on an agent token with a code that was never issued: count it, and after
			// MaxWrongDynamicCodes void every outstanding code on the token (the agent asks for a new one)
			if c.wrong++; c.wrong >= MaxWrongDynamicCodes {
				for _, x := range c.byCrypto {
					if x.Code {
						x.Used = true
					}
				}
				log.Printf("vic: %d wrong one-time codes on token ...%s: its outstanding codes are void", c.wrong, token[len(token)-4:])
				c.wrong = 0
				return nil, fmt.Errorf("too many wrong one-time codes: outstanding codes void")
			}
			return nil, fmt.Errorf("one-time code not issued for this token")
		}
		return nil, ErrNotBound
	}
	switch {
	case b.Used:
		return nil, fmt.Errorf("VIC credential already used or cancelled")
	case s.cfg.Now().After(b.Expires):
		return nil, fmt.Errorf("VIC credential expired")
	case amountMinor > b.AmountMinor:
		return nil, fmt.Errorf("amount %d above the credential's %d", amountMinor, b.AmountMinor)
	case b.MerchantID != "" && merchantID != "" && b.MerchantID != merchantID:
		return nil, fmt.Errorf("merchant %s is not the credential's %s", merchantID, b.MerchantID)
	case b.MerchantID == "" && merchantName != "" && !strings.EqualFold(strings.TrimSpace(merchantName), strings.TrimSpace(b.MerchantName)):
		return nil, fmt.Errorf("merchant %q is not the credential's %q", merchantName, b.MerchantName)
	}
	b.Used = true
	if b.Code {
		c.wrong = 0
	}
	if in, ok := s.instr[b.InstructionID]; ok {
		if x, ok := in.Txns[b.TxnRef]; ok && x.Status == "ISSUED" {
			x.Status = TxnPending // the merchant presented it; the agent confirms the outcome
		}
	}
	cp := *b
	return &cp, nil
}

// AgentAuthorize is Authorize in the scheme's terms (scheme.AgentCredentials): bound reports whether the cryptogram is
// a VIC credential at all; for one, requestor is the token requestor to detokenise under and err a refusal.
func (s *Service) AgentAuthorize(token, cryptogram, merchantName, merchantID string, amountMinor int64) (scheme.AgentInfo, bool, error) {
	b, err := s.Authorize(token, cryptogram, merchantName, merchantID, amountMinor)
	if errors.Is(err, ErrNotBound) {
		return scheme.AgentInfo{}, false, nil
	}
	if err != nil {
		return scheme.AgentInfo{}, true, err
	}
	return scheme.AgentInfo{Requestor: b.Requestor, InstructionID: b.InstructionID, Transaction: b.Transaction, Intent: b.Intent, Verified: b.Code,
		AgentID: b.AgentID, Provider: b.Provider, OrderID: b.TxnRef}, true, nil
}

// newCode draws a one-time 3-digit code not outstanding on this token. Caller holds s.mu.
func (c *credential) newCode(now time.Time) (string, error) {
	if c.outstandingCodes(now) >= 900 {
		return "", fmt.Errorf("no free one-time code on this token")
	}
	for {
		n, err := rand.Int(rand.Reader, big.NewInt(1000))
		if err != nil {
			return "", err
		}
		k := fmt.Sprintf("CVV2:%03d", n.Int64())
		if b, taken := c.byCrypto[k]; !taken || b.Used || now.After(b.Expires) {
			return k, nil
		}
	}
}

func (c *credential) outstandingCodes(now time.Time) int {
	n := 0
	for _, b := range c.byCrypto {
		if b.Code && !b.Used && !now.After(b.Expires) {
			n++
		}
	}
	return n
}

// agentTransaction: a purchase the cardholder confirmed in session (HITL) is human present; within a mandate,
// autonomous or recurring, human not present.
func agentTransaction(purchaseType string) string {
	if purchaseType == PurchaseHITL {
		return "HUMAN_PRESENT"
	}
	return "HUMAN_NOT_PRESENT"
}

func intent(m *mandate) string {
	d := strings.TrimSpace(m.Description)
	if m.PreferredMerchant != "" {
		d = strings.TrimSpace(d + " at " + m.PreferredMerchant)
	}
	if len(d) > 99 {
		d = d[:99]
	}
	return d
}
