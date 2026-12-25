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
	"maps"
	"math/big"
	"net"
	"net/url"
	"regexp"
	"slices"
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

// MandateRef names the one mandate a purchase draws on. In a confirmation it also carries the mandate's status, for which
// the agent is the authoritative source: ACTIVE keeps it buying (within its threshold and expiry), COMPLETED ends it.
type MandateRef struct {
	MandateID string `json:"mandateId"`
	Status    string `json:"status,omitempty"`
}

// PaymentOptions [VIC-API PaymentOptionsEmv]: the kind of credential, CARD_APPLICATION_CRYPTOGRAM_SHORT_FORM (default: a
// TAVV, API channel) or DYNAMIC_CARD_SECURITY_CODE (a one-time 3-digit code for a card form, browser channel).
type PaymentOptions struct {
	DynamicDataType    string `json:"dynamicDataType,omitempty"`
	EncryptionOverride bool   `json:"encryptionOverride,omitempty"`
}

// AppInstance [VIC-API]: the device and application the consumer uses.
type AppInstance struct {
	IPAddress       string `json:"ipAddress"`
	ApplicationName string `json:"applicationName"`
	UserAgent       string `json:"userAgent,omitempty"` // base64, no padding
	CountryCode     string `json:"countryCode,omitempty"`
	ClientDeviceID  string `json:"clientDeviceId,omitempty"`
	DeviceData      struct {
		Type         string `json:"type"`
		Brand        string `json:"brand"`
		Model        string `json:"model,omitempty"`
		Manufacturer string `json:"manufacturer,omitempty"`
	} `json:"deviceData"`
}

func (a *AppInstance) check() *Error {
	switch {
	case a == nil:
		return invalid("appInstance is required")
	case net.ParseIP(a.IPAddress) == nil:
		return invalid("appInstance.ipAddress must be an IPv4 or IPv6 address")
	case a.ApplicationName == "" || a.DeviceData.Type == "" || a.DeviceData.Brand == "":
		return invalid("appInstance needs applicationName and deviceData {type, brand}")
	}
	return nil
}

type TransactionData struct {
	MerchantURL                string         `json:"merchantUrl"`
	MerchantName               string         `json:"merchantName"`
	MerchantID                 string         `json:"merchantId,omitempty"`
	TransactionAmount          Amount         `json:"transactionAmount"`
	TransactionReferenceID     string         `json:"transactionReferenceId"`
	TransactionReferenceIDType string         `json:"transactionReferenceIdType,omitempty"`
	DeliveryMethod             string         `json:"deliveryMethod,omitempty"`
	MerchantDomain             string         `json:"merchantDomain,omitempty"`
	MandateReferenceData       []MandateRef   `json:"mandateReferenceData"` // exactly one
	PaymentOptions             PaymentOptions `json:"paymentOptions"`
	// EncryptedInstruction (JWE: mandates, merchant, amount, products, addresses) is not taken here: the fields come in
	// clear inside mutual TLS. Sent anyway, it is refused, never ignored.
	EncryptedInstruction string `json:"encryptedInstruction,omitempty"`
	// AgentTransactionType (DIFME extension): MACHINE for a machine-to-machine purchase (an HTTP 402 / MPP charge), told
	// to the issuer as such; only within a mandate (not for a purchase the cardholder confirms in session).
	AgentTransactionType string `json:"agentTransactionType,omitempty"`
}

const (
	DynamicCryptogram = "CARD_APPLICATION_CRYPTOGRAM_SHORT_FORM"
	DynamicCode       = "DYNAMIC_CARD_SECURITY_CODE"
)

// UnixTime is Unix seconds: a string, as the API reference has it, or a JSON number.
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
}

type Money struct {
	Amount       string `json:"amount"`
	CurrencyCode string `json:"currencyCode"`
}

// Assurance [VIC-API]: verificationType DEVICE | CARDHOLDER, verificationEntity, verificationEvents,
// verificationMethod (02 app-based, 04 OTP, 21/22 token service step-up, 23 FIDO2), verificationResults (01 verified),
// verificationTimestamp; methodResults carries the passkey's result.
type Assurance struct {
	VerificationType      string         `json:"verificationType,omitempty"`
	VerificationEntity    string         `json:"verificationEntity,omitempty"`
	VerificationEvents    []string       `json:"verificationEvents,omitempty"`
	VerificationMethod    string         `json:"verificationMethod"`
	VerificationResults   string         `json:"verificationResults"`
	VerificationTimestamp UnixTime       `json:"verificationTimestamp"`
	MethodResults         *MethodResults `json:"methodResults,omitempty"`
}

// MethodResults [VIC-API VisaPasskeyAuthResult]: identifier and dfpSessionId correlate it with the authentication that
// attestation/options started; fidoAssertionData.code is the opaque result of the passkey page. Here the code is the
// WebAuthn assertion (PublicKeyCredential JSON) in base64url without padding.
type MethodResults struct {
	Identifier        string `json:"identifier"`
	DfpSessionID      string `json:"dfpSessionId"`
	FidoAssertionData struct {
		Code string `json:"code"`
	} `json:"fidoAssertionData"`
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
	AppInstance     *AppInstance                                           `json:"appInstance"`
}

type CredentialRequest struct {
	Client          Client          `json:"client"`
	TokenID         string          `json:"tokenId"`
	AppInstance     *AppInstance    `json:"appInstance,omitempty"`
	TransactionData TransactionData `json:"transactionData"`
	ClientReference string          `json:"clientReferenceId"`
}

type Confirmation struct {
	TransactionReferenceID string       `json:"transactionReferenceId"`
	TransactionStatus      string       `json:"transactionStatus"`
	TransactionAmount      Amount       `json:"transactionAmount"`
	MandateReferenceData   []MandateRef `json:"mandateReferenceData"` // exactly one, with its status
	TransactionTimestamp   UnixTime     `json:"transactionTimestamp"`
	EncryptedPurchaseData  string       `json:"encryptedPurchaseData,omitempty"` // JWE for disputes: kept out of DIFME's network
}

type ConfirmationRequest struct {
	Client               Client         `json:"client"`
	ConfirmationData     []Confirmation `json:"confirmationData"`
	ClientReference      string         `json:"clientReferenceId"`
	InstructionCompleted bool           `json:"instructionCompleted"`
}

type CancelRequest struct {
	Client          Client       `json:"client"`
	AppInstance     *AppInstance `json:"appInstance"`
	ClientReference string       `json:"clientReferenceId"`
}

// --- state ---

type mandate struct {
	Mandate
	completed  bool // the agent confirmed a purchase with the mandate's status COMPLETED [VIC-API]
	limitMinor int64
	until      time.Time
	periods    map[string]bool // recurring: periods already charged
}

type txn struct {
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
	MandateIDs                                       map[string]bool // every mandateId it ever had: never reused [VIC-API]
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
	Code                             bool   // a one-time 3-digit code (no cryptogram for the token vault to check)
	AuthenticatedBy                  string // the 3-D Secure transaction it vouched for (threeds.go), "" before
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

// issued is a credential as the network made it: the card's metadata (in clear in the answer) and the secured claims.
type issued struct{ card, secured map[string]any }

// deliver puts the credential into the answer's payload [VIC-API CredentialsPayload]: the card's metadata, and the secured
// claims either as signedPayload (a JWS, PS256 with x5c) or, when the requestor registered a key, encryptedSignedPayload
// (that JWS inside a JWE). Without a signing key (unit tests, local runs; not a Visa shape) the claims are encryptedPayload
// or lie in the payload itself. Caller holds s.mu.
func (s *Service) deliver(out map[string]any, requestor string, cred issued) (map[string]any, *Error) {
	fail := func(what string, err error) (map[string]any, *Error) { return nil, internal(what + ": " + err.Error()) }
	body, _ := json.Marshal(cred.secured)
	payload := cred.card
	out["payload"] = payload
	signed := false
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
		body, signed = []byte(in+"."+base64.RawURLEncoding.EncodeToString(sig)), true
	}
	k, ok := s.mle[requestor]
	switch {
	case ok:
		jwe, err := ntadapter.EncryptJWE(k.Key, body, k.ID)
		if err != nil {
			return fail("encryption", err)
		}
		payload[map[bool]string{false: "encryptedPayload", true: "encryptedSignedPayload"}[signed]] = jwe
	case signed:
		payload["signedPayload"] = string(body)
	default:
		maps.Copy(payload, cred.secured)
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
		return declined("AGENT_PAUSED", "agent is paused in the registry")
	case AgentRevoked:
		return declined("AGENT_REVOKED", "agent is revoked in the registry")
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
		if alg != "RS256" {
			return invalid("alg must match the key (RS256)")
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
	Created UnixTime `json:"created"`
	Expires UnixTime `json:"expires"`
	KeyID   string   `json:"keyId"`
	Alg     string   `json:"alg"`
	Nonce   string   `json:"nonce"`
	Tag     string   `json:"tag"`
}

// verifyAgent checks client.agent.agentSignature: a registered key, the expected tag, within created..expires, a nonce
// never seen before, and the signature over the signatureInput bytes as sent. The open-source agent id carries none.
// Caller holds s.mu.
func (s *Service) verifyAgent(c Client, tag string) *Error {
	if c.ExternalClientID == "" {
		return invalid("client.externalClientId is required")
	}
	if c.ExternalAppID == "" {
		return invalid("client.externalAppId is required")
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
	case now < int64(in.Created)-60 || now > int64(in.Expires):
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
		if len(raw) == 64 { // r || s, as JOSE's ES256 has it; else ASN.1 DER
			valid = ecdsa.Verify(key, h[:], new(big.Int).SetBytes(raw[:32]), new(big.Int).SetBytes(raw[32:]))
		} else {
			valid = ecdsa.VerifyASN1(key, h[:], raw)
		}
	case *rsa.PublicKey:
		valid = rsa.VerifyPKCS1v15(key, crypto.SHA256, h[:], raw) == nil
	}
	if !valid {
		return unauthorised("agent signature does not verify")
	}
	for n, exp := range s.nonces { // keep the nonce set small
		if time.Unix(now, 0).After(exp) {
			delete(s.nonces, n)
		}
	}
	s.nonces[nk] = time.Unix(int64(in.Expires), 0)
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
	v := a[0]
	switch {
	case v.VerificationType != "" && v.VerificationType != "CARDHOLDER" && v.VerificationType != "DEVICE":
		return invalid("assuranceData.verificationType must be CARDHOLDER or DEVICE")
	case !slices.Contains([]string{"10", "20", "30", "40"}, v.VerificationEntity):
		return invalid("assuranceData.verificationEntity must be 10, 20, 30 or 40")
	case v.VerificationTimestamp == 0:
		return invalid("assuranceData.verificationTimestamp is required")
	case v.VerificationResults != "01":
		return unauthorised("assuranceData.verificationResults must be 01 (verified)")
	}
	switch v.VerificationMethod {
	case "23":
		r := v.MethodResults
		if r == nil || r.FidoAssertionData.Code == "" {
			return invalid("assuranceData.methodResults needs identifier, dfpSessionId and fidoAssertionData.code")
		}
		if ch, ok := t.challenges[clientRef]; !ok || r.Identifier != ch.Identifier || r.DfpSessionID != ch.Session {
			return unauthorised("assuranceData.methodResults is not from this clientReferenceId's authentication")
		}
		raw, err := base64.RawURLEncoding.DecodeString(r.FidoAssertionData.Code)
		if err != nil {
			return invalid("assuranceData.methodResults.fidoAssertionData.code")
		}
		return s.verifyAssertion(t, clientRef, raw)
	case "02", "04":
		if c.Agent.AgentID == "" || c.Agent.AgentID == OpenSourceAgentID || c.Agent.AgentSignature == nil {
			return unauthorised("an agent-attested verification needs a registered, signing agent")
		}
		return nil
	}
	return unauthorised("verificationMethod must be 02, 04 or 23")
}

// newInstruction checks the token, the consumer's approval and the mandates, and files an ACTIVE instruction. The
// agent signature has been verified. Caller holds s.mu.
func (s *Service) newInstruction(c Client, tokenID, consumerID, purchaseType, clientRef string, appInstance *AppInstance,
	mandates []Mandate, assurance []Assurance) (*instruction, *provisionedToken, *Error) {
	if clientRef == "" {
		return nil, nil, invalid("clientReferenceId is required")
	}
	if e := appInstance.check(); e != nil {
		return nil, nil, e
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
		Status: StatusActive, Created: now, AssuredAt: now, Expires: now.Add(DefaultInstructionExpiry), Txns: map[string]*txn{}, MandateIDs: map[string]bool{}}
	ms, e := in.buildMandates(mandates, now)
	if e != nil {
		return nil, nil, e
	}
	in.setMandates(ms)
	s.instr[in.ID] = in
	t.VICEnrolled = true // v2 enrols the consumer inline
	log.Printf("vic: instruction %s (%s, %d mandate(s)) for card ...%s, requestor %s", in.ID, in.PurchaseType, len(in.Mandates), t.Last4, t.Requestor)
	return in, t, nil
}

// buildMandates validates mandates [VIC-API][VIC-CONCEPTS]: the client's own mandateId, never used on this instruction
// before; a declineThreshold, one currency, an effectiveUntilTime in the future, recurrence at most 5 years.
func (in *instruction) buildMandates(ms []Mandate, now time.Time) ([]*mandate, *Error) {
	out, currency, seen := make([]*mandate, 0, len(ms)), "", map[string]bool{}
	for i, m := range ms {
		switch {
		case m.MandateID == "" || len(m.MandateID) > 50:
			return nil, invalid(fmt.Sprintf("mandates[%d].mandateId is required, at most 50 characters", i))
		case seen[m.MandateID] || in.MandateIDs[m.MandateID]:
			return nil, invalid(fmt.Sprintf("mandates[%d].mandateId was used before: an updated mandate needs a new one", i))
		case len(m.PreferredMerchant) > 255 || len(m.MerchantCategory) > 255:
			return nil, invalid(fmt.Sprintf("mandates[%d]: preferredMerchantName and merchantCategory are at most 255 characters", i))
		}
		seen[m.MandateID] = true
		lim, ok := minor(m.DeclineThreshold.Amount)
		if !ok || lim <= 0 || len(m.DeclineThreshold.CurrencyCode) != 3 {
			return nil, invalid(fmt.Sprintf("mandates[%d].declineThreshold needs amount and currencyCode", i))
		}
		until := time.Unix(int64(m.EffectiveUntilTime), 0)
		if m.EffectiveUntilTime == 0 {
			return nil, invalid(fmt.Sprintf("mandates[%d].effectiveUntilTime is required", i))
		}
		if !until.After(now) {
			return nil, invalid(fmt.Sprintf("mandates[%d].effectiveUntilTime is in the past", i))
		}
		switch m.RecurringFrequency {
		case "":
			if in.PurchaseType == PurchaseRecurring {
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
		out = append(out, &mandate{Mandate: m, limitMinor: lim, until: until, periods: map[string]bool{}})
	}
	return out, nil
}

// setMandates installs the mandates: currency from them, and the instruction lives as long as its longest mandate.
func (in *instruction) setMandates(ms []*mandate) {
	in.Mandates, in.Currency = ms, ms[0].DeclineThreshold.CurrencyCode
	for _, m := range ms {
		in.MandateIDs[m.MandateID] = true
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
	return s.deliver(map[string]any{"instructionId": in.ID, "clientReferenceId": q.ClientReference}, in.Requestor, cred)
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
	if q.TokenID != in.TokenID {
		return nil, invalid("tokenId is required and must be the instruction's token")
	}
	if q.AppInstance != nil {
		if e := q.AppInstance.check(); e != nil {
			return nil, e
		}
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
		return nil, inactive("instruction is " + in.Status)
	}
	return in, nil
}

// issue checks the purchase against the chosen mandate, asks Risk, and returns the credential payload. verified: the
// cardholder authenticated in this very request (a passkey assertion in assuranceData), which is the step-up an ALERT
// needs. Caller holds s.mu.
func (s *Service) issue(in *instruction, t *provisionedToken, td TransactionData, verified bool) (issued, *Error) {
	none := issued{}
	now := s.cfg.Now()
	if in.AgentID != "" { // the agent the mandate was made for, whoever asks for the credential
		if e := s.agentRefused(in.AgentID); e != nil {
			return none, e
		}
	}
	if td.TransactionReferenceID == "" || td.MerchantName == "" || td.MerchantURL == "" {
		return none, invalid("transactionData needs merchantUrl, merchantName and transactionReferenceId")
	}
	if _, dup := in.Txns[td.TransactionReferenceID]; dup {
		return none, duplicate("transactionReferenceId must be unique per instruction")
	}
	if td.TransactionReferenceIDType != "" || td.EncryptedInstruction != "" {
		return none, invalid("encryptedInstruction is not supported here: send the transaction's fields")
	}
	switch td.DeliveryMethod {
	case "", "NO_DELIVERY", "ADDRESS_BILLING", "ADDRESS_ON_FILE", "ADDRESS_OTHER", "PICKUP", "ELECTRONIC":
	default:
		return none, invalid("transactionData.deliveryMethod")
	}
	if td.PaymentOptions.EncryptionOverride {
		return none, invalid("transactionData.paymentOptions.encryptionOverride: credentials always go out encrypted to a requestor with a key")
	}
	code := false
	switch td.PaymentOptions.DynamicDataType {
	case "", DynamicCryptogram:
	case DynamicCode:
		code = true
	default:
		return none, invalid("transactionData.paymentOptions.dynamicDataType must be " + DynamicCryptogram + " or " + DynamicCode + " (a credential without dynamic data is not issued)")
	}
	amt, ok := minor(td.TransactionAmount.TransactionAmount)
	if !ok || amt <= 0 {
		return none, invalid("transactionData.transactionAmount.transactionAmount")
	}
	if td.TransactionAmount.TransactionCurrencyCode != in.Currency {
		return none, declined("CURRENCY_MISMATCH", "transaction currency differs from the mandate's")
	}
	var m *mandate
	if len(td.MandateReferenceData) != 1 || td.MandateReferenceData[0].MandateID == "" {
		return none, invalid("transactionData.mandateReferenceData must name exactly one mandateId")
	}
	for _, x := range in.Mandates {
		if x.MandateID == td.MandateReferenceData[0].MandateID {
			m = x
		}
	}
	if m == nil {
		return none, notFound("mandateId not on this instruction")
	}
	if now.After(m.until) {
		return none, expired("AUTHORIZATION_EXPIRED", "mandate past its effectiveUntilTime")
	}
	if m.completed {
		return none, inactive("mandate is COMPLETED")
	}
	if m.PreferredMerchant != "" && !m.names(td.MerchantName) {
		return none, declined("MERCHANT_MISMATCH", "merchant is not one of the mandate's preferred merchants")
	}
	if amt > m.limitMinor {
		return none, declined("THRESHOLD_EXCEEDED", "amount above the mandate's declineThreshold")
	}
	kind := agentTransaction(in.PurchaseType)
	switch strings.ToUpper(td.AgentTransactionType) {
	case "":
	case "MACHINE":
		if in.PurchaseType == PurchaseHITL {
			return none, invalid("agentTransactionType MACHINE needs a mandate the agent pays within (not a purchase confirmed in session)")
		}
		kind = "MACHINE"
	default:
		return none, invalid("agentTransactionType must be MACHINE when sent")
	}
	var p string
	if m.RecurringFrequency != "" {
		if p = period(m.RecurringFrequency, now); m.periods[p] {
			return none, declined("THRESHOLD_EXCEEDED", "the mandate's recurringFrequency allows one purchase per period")
		}
	} else {
		var used int64 // [VIC-CONCEPTS] the threshold applies to the sum of the mandate's purchases
		for _, x := range in.Txns {
			if x.MandateID == m.MandateID && x.Status != TxnDeclined && x.Status != TxnCancelled && x.Status != TxnError {
				used += x.AmountMinor
			}
		}
		if used+amt > m.limitMinor {
			return none, declined("THRESHOLD_EXCEEDED", fmt.Sprintf("mandate has %d.%02d left", (m.limitMinor-used)/100, (m.limitMinor-used)%100))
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
		return none, declined("CRYPTOGRAM_LIMIT", "15 cryptograms per token in 24 hours")
	}
	if e := s.risk(in, t, td, amt, verified); e != nil {
		return none, e
	}
	if _, dup := in.Txns[td.TransactionReferenceID]; dup { // a concurrent request with the same reference won
		return none, duplicate("transactionReferenceId must be unique per instruction")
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
		return none, duplicate("transactionReferenceId must be unique per instruction")
	}
	if err != nil {
		return none, internal("cryptogram: " + err.Error())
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
	// [VIC-API CredentialsSecuredPayload]: token {paymentToken, tokenExpirationYear, tokenExpirationMonth, eci} and
	// dynamicData {dynamicDataType, dynamicDataValue, dynamicDataExpiration, transactionReferenceId}
	return issued{
		card: map[string]any{"network": "visa", "panLastFour": t.Last4, "panExpirationMonth": t.ExpMonth, "panExpirationYear": t.ExpYear,
			"paymentAccountReference": s.par(t)},
		secured: map[string]any{
			"token": map[string]any{"paymentToken": t.Token, "tokenExpirationMonth": t.ExpMonth, "tokenExpirationYear": t.ExpYear, "eci": "07"},
			"dynamicData": map[string]any{"dynamicDataType": dtype, "dynamicDataValue": strings.TrimPrefix(crypto, "CVV2:"),
				"dynamicDataExpiration": strconv.FormatInt(now.Add(lifetime).Unix(), 10), "transactionReferenceId": td.TransactionReferenceID}}}, nil
}

// names: is this merchant one of the mandate's preferred merchants (a comma-separated list [VIC-API])?
func (m *mandate) names(merchant string) bool {
	for n := range strings.SplitSeq(m.PreferredMerchant, ",") {
		if strings.EqualFold(strings.TrimSpace(n), strings.TrimSpace(merchant)) {
			return true
		}
	}
	return false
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
	newMerchant := s.newMerchant(t.Token, td.MerchantName) // has this card's token paid there before?
	s.mu.Unlock()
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

// Confirm is POST /vacp/v2/instructions/{id}/confirmation [VIC-API]: the outcome of each purchase, once, with the status
// of its mandate. CANCELLED makes that credential unusable; instructionCompleted closes the instruction.
func (s *Service) Confirm(id string, q ConfirmationRequest) (map[string]any, *Error) {
	return s.confirm(id, q, []string{TxnApproved, TxnDeclined, TxnCancelled})
}

// confirm takes the outcomes in statuses (v1 also has PENDING and ERROR, which a final outcome may follow).
func (s *Service) confirm(id string, q ConfirmationRequest, statuses []string) (map[string]any, *Error) {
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
	seen := map[string]bool{}
	for i, c := range q.ConfirmationData { // all or nothing: checked first, applied after
		at := fmt.Sprintf("confirmationData[%d]", i)
		x, ok := in.Txns[c.TransactionReferenceID]
		if !ok {
			return nil, notFound(at + ".transactionReferenceId has no credential")
		}
		if !slices.Contains(statuses, c.TransactionStatus) {
			return nil, invalid(at + ".transactionStatus")
		}
		if _, ok := minor(c.TransactionAmount.TransactionAmount); !ok || c.TransactionTimestamp == 0 {
			return nil, invalid(at + " needs transactionAmount and transactionTimestamp")
		}
		if len(c.MandateReferenceData) != 1 || (c.MandateReferenceData[0].Status != MandateActive && c.MandateReferenceData[0].Status != MandateCompleted) {
			return nil, invalid(at + ".mandateReferenceData must hold one mandateId with status ACTIVE or COMPLETED")
		}
		if c.MandateReferenceData[0].MandateID != x.MandateID {
			return nil, invalid(at + ".mandateReferenceData is not the mandate its credential was issued on")
		}
		if seen[c.TransactionReferenceID] || x.Status == TxnApproved || x.Status == TxnDeclined || x.Status == TxnCancelled {
			return nil, duplicate(at + ".transactionReferenceId was already confirmed")
		}
		seen[c.TransactionReferenceID] = true
		if m := in.mandate(x.MandateID); m != nil && m.completed {
			return nil, inactive(at + ": its mandate is COMPLETED")
		}
	}
	for _, c := range q.ConfirmationData {
		x := in.Txns[c.TransactionReferenceID]
		x.Status = c.TransactionStatus
		if m := in.mandate(x.MandateID); m != nil && c.MandateReferenceData[0].Status == MandateCompleted {
			m.completed = true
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

// mandate is the instruction's current mandate of that id; nil once an update replaced it.
func (in *instruction) mandate(id string) *mandate {
	for _, m := range in.Mandates {
		if m.MandateID == id {
			return m
		}
	}
	return nil
}

// Cancel is PUT /vacp/v2/instructions/{id}/cancel [VIC-API]: ACTIVE only; after a credential was issued, a
// confirmation must come first. Issued credentials stay valid for their merchant.
func (s *Service) Cancel(id string, q CancelRequest) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if e := s.verifyAgent(q.Client, "cancel-request"); e != nil {
		return nil, e
	}
	if q.ClientReference == "" {
		return nil, invalid("clientReferenceId is required")
	}
	if e := q.AppInstance.check(); e != nil {
		return nil, e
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
	// sellers behind one processor share a merchant id, so the name counts with it, unless the credential names nobody
	case (b.MerchantName != "" || b.MerchantID == "") && merchantName != "" && !strings.EqualFold(strings.TrimSpace(merchantName), strings.TrimSpace(b.MerchantName)):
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
