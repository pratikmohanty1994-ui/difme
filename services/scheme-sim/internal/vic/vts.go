package vic

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"math/big"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/go-webauthn/webauthn/protocol"
	"github.com/go-webauthn/webauthn/protocol/webauthncose"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
)

// Config of the service.
type Config struct {
	RPID    string   // relying party of the Visa Payment Passkey (the scheme's domain)
	Origins []string // allowed WebAuthn origins (the agent PSP's enrollment pages)
	// EchoOTP returns the step-up OTP in the API answer (development: there is no SMS gateway). Never in production.
	EchoOTP bool
	Now     func() time.Time
	// Risk is asked before each credential is released (ADR-023 with ADR-030); nil releases without a risk check.
	Risk Risk
	// Sign signs a JWS signing input with the network's key (PS256, in the security module: key vic-sign); SignChain
	// is its certificate chain (x5c, base64 DER, leaf first). With Sign, credentials are delivered as signedPayload
	// (or encryptedSignedPayload with message-level encryption) instead of a clear payload.
	Sign      func(signingInput []byte) ([]byte, error)
	SignChain func() ([]string, error)
}

// Risk is fraud and risk management (Tazama in DIFME): a verdict NO_ALERT | ALERT | INTERDICT | UNKNOWN and a detail.
// payer is an opaque card reference (the PAR), never the card number.
type Risk interface {
	// difme: DIFME's risk context for rule D03 (channel "agent", attended, agentId, newMerchant)
	Evaluate(ctx context.Context, id, payer, merchant string, amountMinor int64, currency string, difme map[string]any) (verdict, detail string)
}

// Service is the scheme's VTS + VIC role. Its state is in memory (the scheme simulator's token vault is too).
type Service struct {
	cfg      Config
	vault    *tokens.Vault
	mu       sync.Mutex
	enroll   map[string]*panEnrollment    // vPanEnrollmentID
	tokens   map[string]*provisionedToken // vProvisionedTokenID
	cons     map[string][]string          // consumerId -> vProvisionedTokenIDs
	instr    map[string]*instruction      // instructionId
	agents   map[string]agentKey          // agentId|keyId -> key (the Visa Agent Registry Service's part)
	status   map[string]agentStatus       // agentId -> ACTIVE (absent), PAUSED or REVOKED
	profiles map[string]AgentProfile      // agentId -> its registration (who runs it, where, which models)
	eventURL map[string]string            // token requestor id -> where its commerce events go
	mle      map[string]mleKey            // token requestor id -> its message-level encryption key
	nonces   map[string]time.Time         // agentId|nonce -> expiry (an agent signature is used once)
	creds    map[string]*credential       // network token -> credentials issued on it, by cryptogram
	pars     map[string]string            // card number -> Payment Account Reference
}

func New(cfg Config, vault *tokens.Vault) *Service {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	return &Service{cfg: cfg, vault: vault, enroll: map[string]*panEnrollment{}, tokens: map[string]*provisionedToken{},
		cons: map[string][]string{}, instr: map[string]*instruction{}, agents: map[string]agentKey{}, status: map[string]agentStatus{}, profiles: map[string]AgentProfile{}, eventURL: map[string]string{}, mle: map[string]mleKey{}, nonces: map[string]time.Time{},
		creds: map[string]*credential{}, pars: map[string]string{}}
}

type panEnrollment struct {
	ID, PAN, ExpMonth, ExpYear string
}

type provisionedToken struct {
	ID, EnrollmentID, Token, Requestor, ConsumerID string
	Last4, ExpMonth, ExpYear                       string
	PrevExpiry                                     string // YYMM before the card was renewed: credentials given out then carry it
	Status                                         string // ACTIVE | INACTIVE
	Bound                                          bool   // device binding approved (step-up passed)
	VICEnrolled                                    bool   // enrolled in VIC (v1 POST /vacp/v1/cards; v2 enrols inline)
	Passkey                                        *passkey
	challenges                                     map[string]challenge // clientReferenceId -> pending WebAuthn challenge
	otp                                            *otp
}

type passkey struct {
	ID, PublicKey []byte
	SignCount     uint32
}

type challenge struct {
	Value   []byte
	Type    string // REGISTER | AUTHENTICATE
	Expires time.Time
	// Identifier and Session: what the network's passkey page hands back with the result (identifier, dfpSessionId), so an
	// assuranceData.methodResults is tied to the authentication it came from
	Identifier, Session string
}

type otp struct {
	Code       string
	Identifier string
	Expires    time.Time
	Tries      int
}

func newID(prefix string) string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return prefix + hex.EncodeToString(b)
}

func digits(n int) string {
	var s strings.Builder
	for range n {
		d, _ := rand.Int(rand.Reader, big.NewInt(10))
		s.WriteByte(byte('0' + d.Int64()))
	}
	return s.String()
}

func b64u(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// EnrollPAN is POST /vts/panEnrollments [VTS-API]: the card is registered for tokenisation.
func (s *Service) EnrollPAN(pan, expMonth, expYear string) (string, *Error) {
	pan = strings.ReplaceAll(pan, " ", "")
	if len(pan) < 13 || len(pan) > 19 || tokens.IsToken(pan) || !luhn(pan) {
		return "", invalid("encryptedPaymentInstrument.accountNumber is not a valid card number")
	}
	if len(expMonth) != 2 || (len(expYear) != 2 && len(expYear) != 4) {
		return "", invalid("expirationDate month/year required")
	}
	id := newID("vpe_")
	s.mu.Lock()
	s.enroll[id] = &panEnrollment{ID: id, PAN: pan, ExpMonth: expMonth, ExpYear: expYear}
	s.mu.Unlock()
	return id, nil
}

// ProvisionToken is POST /vts/panEnrollments/{id}/provisionedTokens [VTS-API]: a network token for the token
// requestor (the agent PSP's TRID), filed under the consumer. [VIC-CONCEPTS] at most 50 tokens per consumerId.
func (s *Service) ProvisionToken(enrollmentID, requestor, consumerID string) (*provisionedToken, *Error) {
	if requestor == "" || consumerID == "" {
		return nil, invalid("clientAppID (token requestor) and consumerId are required")
	}
	s.mu.Lock()
	e, ok := s.enroll[enrollmentID]
	n := len(s.cons[consumerID])
	var card panEnrollment
	if ok {
		card = *e // the issuer may replace the card meanwhile (ReplaceCard)
	}
	s.mu.Unlock()
	if !ok {
		return nil, notFound("vPanEnrollmentID not found")
	}
	if n >= MaxTokensPerConsumer {
		return nil, &Error{HTTP: 400, Reason: "INVALID_ARGUMENT", Message: fmt.Sprintf("consumer already holds %d tokens", MaxTokensPerConsumer), Code: "DECLINED", Category: "LIMIT_ERROR", DetailCode: "TOKEN_LIMIT_EXCEEDED"}
	}
	t, err := s.vault.ProvisionAgent(card.PAN, requestor)
	if err != nil {
		return nil, invalid(err.Error())
	}
	year := card.ExpYear
	if len(year) == 2 {
		year = "20" + year
	}
	pt := &provisionedToken{ID: newID("vpt_"), EnrollmentID: card.ID, Token: t.Number, Requestor: requestor, ConsumerID: consumerID,
		Last4: last4(card.PAN), ExpMonth: card.ExpMonth, ExpYear: year, Status: "ACTIVE", challenges: map[string]challenge{}}
	s.mu.Lock()
	s.tokens[pt.ID] = pt
	s.cons[consumerID] = append(s.cons[consumerID], pt.ID)
	s.mu.Unlock()
	log.Printf("vic: token provisioned for card ...%s, consumer %s, requestor %s", pt.Last4, consumerID, requestor)
	return pt, nil
}

// ReplaceCard follows what a card's issuer reports: its cards of oldPAN are newPAN now, valid to expiry (YYMM). The
// consumers' tokens, passkeys, instructions and the payment account reference stay as they are. oldPAN = newPAN: the
// same card with a new expiry. Returns how many enrollments follow; asking again changes nothing.
func (s *Service) ReplaceCard(oldPAN, newPAN, expiry string) int {
	s.mu.Lock()
	defer s.mu.Unlock()
	if p, ok := s.pars[oldPAN]; ok && oldPAN != newPAN {
		if _, taken := s.pars[newPAN]; !taken {
			s.pars[newPAN] = p
		}
		delete(s.pars, oldPAN)
	}
	n := 0
	for _, e := range s.enroll {
		if e.PAN != oldPAN && e.PAN != newPAN {
			continue
		}
		e.PAN, n = newPAN, n+1
		if len(expiry) == 4 {
			e.ExpMonth, e.ExpYear = expiry[2:], "20"+expiry[:2]
		}
		for _, t := range s.tokens {
			if t.EnrollmentID != e.ID {
				continue
			}
			t.Last4 = newPAN[len(newPAN)-4:]
			if was := yymm(t.ExpMonth, t.ExpYear); len(expiry) == 4 && was != expiry {
				t.PrevExpiry, t.ExpMonth, t.ExpYear = was, expiry[2:], "20"+expiry[:2]
			}
		}
	}
	if n > 0 {
		log.Printf("vic: %d enrollment(s) follow card ...%s to ...%s", n, last4(oldPAN), last4(newPAN))
	}
	return n
}

func (s *Service) token(id string) (*provisionedToken, *Error) {
	t, ok := s.tokens[id]
	if !ok || t.Status != "ACTIVE" {
		return nil, notFound("vProvisionedTokenID not found or not active")
	}
	return t, nil
}

// AttestationOptions is POST /vts/provisionedTokens/{id}/attestation/options [VTS-API]. type AUTHENTICATE answers
// action AUTHENTICATE with a WebAuthn challenge when a passkey is bound, REGISTER otherwise; type REGISTER (after
// device binding) answers the WebAuthn creation options. The challenge is kept under clientReferenceId.
func (s *Service) AttestationOptions(id, typ, reasonCode, clientRef string) (map[string]any, *Error) {
	if clientRef == "" {
		return nil, invalid("clientReferenceId is required")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	t, e := s.token(id)
	if e != nil {
		return nil, e
	}
	ch := make([]byte, 32)
	_, _ = rand.Read(ch)
	switch typ {
	case "AUTHENTICATE":
		if t.Passkey == nil {
			return map[string]any{"action": "REGISTER", "clientReferenceId": clientRef}, nil
		}
		c := challenge{Value: ch, Type: "AUTHENTICATE", Expires: s.cfg.Now().Add(5 * time.Minute), Identifier: newID("auth_"), Session: newID("dfp_")}
		t.challenges[clientRef] = c
		return map[string]any{"action": "AUTHENTICATE", "clientReferenceId": clientRef, "reasonCode": reasonCode, "identifier": c.Identifier, "dfpSessionId": c.Session,
			"publicKey": map[string]any{"challenge": b64u(ch), "rpId": s.cfg.RPID, "userVerification": "required", "timeout": 300000,
				"allowCredentials": []map[string]string{{"type": "public-key", "id": b64u(t.Passkey.ID)}}}}, nil
	case "REGISTER":
		if !t.Bound {
			return nil, conflict("device binding must be approved before passkey registration")
		}
		t.challenges[clientRef] = challenge{Value: ch, Type: "REGISTER", Expires: s.cfg.Now().Add(5 * time.Minute)}
		user := sha256.Sum256([]byte(t.ConsumerID))
		return map[string]any{"action": "REGISTER", "clientReferenceId": clientRef, "publicKey": map[string]any{
			"challenge": b64u(ch), "rp": map[string]string{"id": s.cfg.RPID, "name": "DIFME Card Scheme"},
			"user":                   map[string]string{"id": b64u(user[:16]), "name": "card ..." + t.Last4, "displayName": "card ..." + t.Last4},
			"pubKeyCredParams":       []map[string]any{{"type": "public-key", "alg": -7}, {"type": "public-key", "alg": -8}, {"type": "public-key", "alg": -257}},
			"authenticatorSelection": map[string]any{"residentKey": "preferred", "userVerification": "required"},
			"timeout":                300000, "attestation": "none"}}, nil
	}
	return nil, invalid("type must be AUTHENTICATE or REGISTER")
}

// DeviceBinding is POST /vts/provisionedTokens/{id}/deviceBinding [VTS-API] (intent FIDO). The scheme always asks
// for ID&V step-up first (status CHALLENGE with the methods it offers); once passed, APPROVED.
func (s *Service) DeviceBinding(id, intent string) (map[string]any, *Error) {
	if intent != "FIDO" {
		return nil, invalid("intent must be FIDO")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	t, e := s.token(id)
	if e != nil {
		return nil, e
	}
	if t.Bound {
		return map[string]any{"status": "APPROVED"}, nil
	}
	return map[string]any{"status": "CHALLENGE", "stepUpRequest": []map[string]string{
		{"method": "OTPSMS", "identifier": "otp-sms-" + t.Last4, "value": "+91 ****** " + t.Last4[2:]},
		{"method": "OTPEMAIL", "identifier": "otp-email-" + t.Last4, "value": "c***@issuer.example"}}}, nil
}

// StepUpMethod is POST /vts/provisionedTokens/{id}/stepUpOptions/method [VTS-API]: the chosen OTP is "sent".
func (s *Service) StepUpMethod(id, identifier string) (map[string]any, *Error) {
	if !strings.HasPrefix(identifier, "otp-") {
		return nil, invalid("identifier must be one of the stepUpRequest identifiers")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	t, e := s.token(id)
	if e != nil {
		return nil, e
	}
	t.otp = &otp{Code: digits(6), Identifier: identifier, Expires: s.cfg.Now().Add(5 * time.Minute)}
	out := map[string]any{"status": "OTP_SENT", "identifier": identifier}
	if s.cfg.EchoOTP {
		out["simOtpValue"] = t.otp.Code // development only: no SMS/email gateway
	}
	return out, nil
}

// ValidateOTP is POST /vts/provisionedTokens/{id}/stepUpOptions/validateOTP [VTS-API]: device binding approved.
func (s *Service) ValidateOTP(id, value string) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t, e := s.token(id)
	if e != nil {
		return nil, e
	}
	o := t.otp
	switch {
	case o == nil:
		return nil, conflict("no OTP was requested")
	case s.cfg.Now().After(o.Expires):
		t.otp = nil
		return nil, expired("AUTHORIZATION_EXPIRED", "OTP expired")
	case subtle.ConstantTimeCompare([]byte(o.Code), []byte(value)) != 1:
		if o.Tries++; o.Tries >= 3 {
			t.otp = nil
		}
		return nil, declined("OTP_MISMATCH", "OTP does not match")
	}
	t.otp, t.Bound = nil, true
	log.Printf("vic: device binding approved for card ...%s (OTP)", t.Last4)
	return map[string]any{"status": "APPROVED"}, nil
}

var credParams = []protocol.CredentialParameter{
	{Type: protocol.PublicKeyCredentialType, Algorithm: webauthncose.AlgES256},
	{Type: protocol.PublicKeyCredentialType, Algorithm: webauthncose.AlgEdDSA},
	{Type: protocol.PublicKeyCredentialType, Algorithm: webauthncose.AlgRS256},
}

func (s *Service) origins() (https, opaque []string) {
	for _, o := range s.cfg.Origins {
		if strings.HasPrefix(o, "https://") || strings.HasPrefix(o, "http://") {
			https = append(https, o)
		} else {
			opaque = append(opaque, o)
		}
	}
	return
}

// RegisterPasskey is POST /vts/provisionedTokens/{id}/attestation/result [VTS-API]: the Visa Payment Passkey's WebAuthn
// creation response, verified against the REGISTER challenge of clientReferenceId ([WEBAUTHN] §7.1, go-webauthn).
func (s *Service) RegisterPasskey(id, clientRef string, credential []byte) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t, e := s.token(id)
	if e != nil {
		return nil, e
	}
	ch, ok := t.challenges[clientRef]
	if ok && ch.Type == "AUTHENTICATE" {
		// an assertion on its own: the cardholder proved presence with the token's passkey (an agent PSP confirming
		// an owner's settings change, not a purchase)
		if e := s.verifyAssertion(t, clientRef, credential); e != nil {
			return nil, e
		}
		log.Printf("vic: passkey assertion verified for card ...%s (%s)", t.Last4, clientRef)
		return map[string]any{"status": "APPROVED", "verified": "AUTHENTICATE", "verificationTimestamp": s.cfg.Now().Unix(),
			"assuranceData": map[string]string{"identifier": b64u(t.Passkey.ID)}}, nil
	}
	if !ok || ch.Type != "REGISTER" || s.cfg.Now().After(ch.Expires) {
		return nil, conflict("no registration challenge for clientReferenceId (call attestation/options type REGISTER)")
	}
	delete(t.challenges, clientRef)
	pcc, err := protocol.ParseCredentialCreationResponseBytes(credential)
	if err != nil {
		return nil, invalid("fidoBlob: " + err.Error())
	}
	https, opaque := s.origins()
	if _, err := pcc.Verify(b64u(ch.Value), s.cfg.RPID, https, opaque, nil, protocol.TopOriginExplicitVerificationMode, false, true, true,
		nil, credParams, protocol.AttestationPolicy{}, protocol.SignaturePolicy{}); err != nil {
		return nil, declined("PASSKEY_REJECTED", "passkey registration rejected: "+err.Error())
	}
	ad := pcc.Response.AttestationObject.AuthData
	t.Passkey = &passkey{ID: ad.AttData.CredentialID, PublicKey: ad.AttData.CredentialPublicKey, SignCount: ad.Counter}
	log.Printf("vic: Visa Payment Passkey registered for card ...%s", t.Last4)
	return map[string]any{"status": "APPROVED", "assuranceData": map[string]string{"identifier": b64u(t.Passkey.ID)}}, nil
}

type clientData struct {
	Type      string `json:"type"`
	Challenge string `json:"challenge"`
	Origin    string `json:"origin"`
}

// verifyAssertion checks a passkey assertion against the AUTHENTICATE challenge of clientReferenceId ([WEBAUTHN] §7.2:
// type, challenge, origin, rpIdHash, user presence and verification, signature, counter). Caller holds s.mu.
func (s *Service) verifyAssertion(t *provisionedToken, clientRef string, raw []byte) *Error {
	ch, ok := t.challenges[clientRef]
	if !ok || ch.Type != "AUTHENTICATE" || s.cfg.Now().After(ch.Expires) {
		return unauthorised("no passkey challenge for clientReferenceId (call attestation/options type AUTHENTICATE)")
	}
	delete(t.challenges, clientRef)
	if t.Passkey == nil {
		return unauthorised("no Visa Payment Passkey bound to the token")
	}
	p, err := protocol.ParseCredentialRequestResponseBytes(raw)
	if err != nil {
		return unauthorised("assuranceData: " + err.Error())
	}
	if !bytes.Equal(p.RawID, t.Passkey.ID) {
		return unauthorised("assertion is from another credential")
	}
	cdj := p.Raw.AssertionResponse.ClientDataJSON
	var cd clientData
	if json.Unmarshal(cdj, &cd) != nil || cd.Type != "webauthn.get" {
		return unauthorised("assertion client data")
	}
	if subtle.ConstantTimeCompare([]byte(cd.Challenge), []byte(b64u(ch.Value))) != 1 {
		return unauthorised("assertion challenge")
	}
	https, opaque := s.origins()
	if !slices.Contains(https, cd.Origin) && !slices.Contains(opaque, cd.Origin) {
		return unauthorised("assertion origin " + cd.Origin)
	}
	rp := sha256.Sum256([]byte(s.cfg.RPID))
	if err := p.Response.AuthenticatorData.Verify(rp[:], nil, true, true); err != nil {
		return unauthorised("authenticator data: " + err.Error())
	}
	key, err := webauthncose.ParsePublicKey(t.Passkey.PublicKey)
	if err != nil {
		return unauthorised("stored passkey")
	}
	h := sha256.Sum256(cdj)
	if ok, err := webauthncose.VerifySignature(key, slices.Concat([]byte(p.Raw.AssertionResponse.AuthenticatorData), h[:]), p.Response.Signature); !ok || err != nil {
		return unauthorised("assertion signature")
	}
	n := p.Response.AuthenticatorData.Counter
	if (n != 0 || t.Passkey.SignCount != 0) && n <= t.Passkey.SignCount {
		return unauthorised("passkey counter did not advance (possible clone)")
	}
	t.Passkey.SignCount = n
	return nil
}

func luhn(s string) bool {
	sum, alt := 0, false
	for i := len(s) - 1; i >= 0; i-- {
		d := int(s[i] - '0')
		if d < 0 || d > 9 {
			return false
		}
		if alt {
			if d *= 2; d > 9 {
				d -= 9
			}
		}
		sum, alt = sum+d, !alt
	}
	return sum%10 == 0
}

// TokenStatus is GET /vts/provisionedTokens/{id} [VTS-API].
func (s *Service) TokenStatus(id string) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t, ok := s.tokens[id]
	if !ok {
		return nil, notFound("vProvisionedTokenID not found")
	}
	return map[string]any{"vProvisionedTokenID": t.ID, "status": t.Status, "deviceBound": t.Bound, "passkeyRegistered": t.Passkey != nil,
		"tokenInfo":         map[string]any{"last4": t.Token[len(t.Token)-4:], "expirationDate": map[string]string{"month": t.ExpMonth, "year": t.ExpYear}},
		"paymentInstrument": map[string]any{"last4": t.Last4}}, nil
}

// DeleteToken is PUT /vts/provisionedTokens/{id}/delete [VTS-API]: the token stops working at the network (the vault
// marks it DELETED) and no longer counts against the consumer's 50.
func (s *Service) DeleteToken(id string) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t, ok := s.tokens[id]
	if !ok || t.Status == "DELETED" {
		return nil, notFound("vProvisionedTokenID not found")
	}
	if err := s.vault.SetStatus(t.Token, "DELETED"); err != nil {
		return nil, invalid(err.Error())
	}
	t.Status = "DELETED"
	ids := s.cons[t.ConsumerID]
	for i, x := range ids {
		if x == id {
			s.cons[t.ConsumerID] = append(ids[:i], ids[i+1:]...)
			break
		}
	}
	log.Printf("vic: token for card ...%s deleted", t.Last4)
	return map[string]any{"vProvisionedTokenID": id, "status": "DELETED"}, nil
}
