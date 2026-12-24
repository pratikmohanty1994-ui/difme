package vic_test

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"maps"
	"net/http"
	"net/http/httptest"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/go-webauthn/webauthn/protocol/webauthncbor"
	"github.com/go-webauthn/webauthn/protocol/webauthncose"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

const (
	rpID   = "scheme.difme.test"
	origin = "https://agent-psp.difme.test"
	trid   = "40010000001" // the agent PSP's token requestor id
	agent  = "agent-shopbot"
)

func b64u(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// softAuth is a software WebAuthn authenticator (the consumer's device holding the Visa Payment Passkey).
type softAuth struct {
	key   *ecdsa.PrivateKey
	id    []byte
	count uint32
}

func newSoftAuth() *softAuth {
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	id := make([]byte, 32)
	_, _ = rand.Read(id)
	return &softAuth{key: k, id: id}
}

func (s *softAuth) authData(attested bool) []byte {
	h := sha256.Sum256([]byte(rpID))
	flags := byte(0x01 | 0x04)
	if attested {
		flags |= 0x40
	}
	out := append(h[:], flags)
	out = binary.BigEndian.AppendUint32(out, s.count)
	if attested {
		pub, _ := s.key.PublicKey.ECDH()
		raw := pub.Bytes()
		cose, _ := webauthncbor.Marshal(webauthncose.EC2PublicKeyData{PublicKeyData: webauthncose.PublicKeyData{KeyType: 2, Algorithm: -7},
			Curve: 1, XCoord: raw[1:33], YCoord: raw[33:]})
		out = append(out, make([]byte, 16)...)
		out = binary.BigEndian.AppendUint16(out, uint16(len(s.id)))
		out = append(out, s.id...)
		out = append(out, cose...)
	}
	return out
}

func (s *softAuth) create(challenge string) json.RawMessage {
	cdj, _ := json.Marshal(map[string]any{"type": "webauthn.create", "challenge": challenge, "origin": origin})
	att, _ := webauthncbor.Marshal(map[string]any{"fmt": "none", "attStmt": map[string]any{}, "authData": s.authData(true)})
	b, _ := json.Marshal(map[string]any{"id": b64u(s.id), "rawId": b64u(s.id), "type": "public-key",
		"response": map[string]string{"clientDataJSON": b64u(cdj), "attestationObject": b64u(att)}})
	return b
}

func (s *softAuth) get(challenge string) json.RawMessage {
	s.count++
	cdj, _ := json.Marshal(map[string]any{"type": "webauthn.get", "challenge": challenge, "origin": origin})
	ad := s.authData(false)
	h := sha256.Sum256(cdj)
	d := sha256.Sum256(append(slices.Clone(ad), h[:]...))
	sig, _ := ecdsa.SignASN1(rand.Reader, s.key, d[:])
	b, _ := json.Marshal(map[string]any{"id": b64u(s.id), "rawId": b64u(s.id), "type": "public-key", "clientExtensionResults": map[string]any{},
		"response": map[string]string{"clientDataJSON": b64u(cdj), "authenticatorData": b64u(ad), "signature": b64u(sig)}})
	return b
}

type world struct {
	tok   string // the token of the last enrolment
	t     *testing.T
	srv   *httptest.Server
	svc   *vic.Service
	now   time.Time
	agent ed25519.PrivateKey
	nonce int
}

func newWorld(t *testing.T) *world {
	w := &world{t: t, now: time.Unix(1_800_000_000, 0)}
	w.svc = vic.New(vic.Config{RPID: rpID, Origins: []string{origin}, EchoOTP: true, Now: func() time.Time { return w.now }}, tokens.New())
	w.srv = httptest.NewServer(w.svc.Handler(""))
	t.Cleanup(w.srv.Close)
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	w.agent = priv
	der, _ := x509.MarshalPKIXPublicKey(pub)
	w.ok("POST", "/vars/v1/agents", map[string]any{"agentId": agent, "keyId": "k1", "alg": "Ed25519", "publicKey": base64.StdEncoding.EncodeToString(der)})
	return w
}

func (w *world) call(method, path string, body any) (int, map[string]any) {
	w.t.Helper()
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest(method, w.srv.URL+path, bytes.NewReader(b))
	r, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer r.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(r.Body).Decode(&out)
	return r.StatusCode, out
}

func (w *world) ok(method, path string, body any) map[string]any {
	w.t.Helper()
	code, out := w.call(method, path, body)
	if code != 200 {
		w.t.Fatalf("%s %s: %d %v", method, path, code, out)
	}
	return out
}

// client is the [VIC-API] client object with a fresh agent signature for tag.
func (w *world) client(tag string) map[string]any {
	w.nonce++
	in, _ := json.Marshal(map[string]any{"created": w.now.Unix(), "expires": w.now.Add(5 * time.Minute).Unix(), "keyId": "k1", "alg": "Ed25519",
		"nonce": fmt.Sprintf("n-%d", w.nonce), "tag": tag})
	return map[string]any{"externalClientId": trid, "externalAppId": "difme-test", "agent": map[string]any{"agentId": agent,
		"agentSignature": map[string]any{"signature": base64.StdEncoding.EncodeToString(ed25519.Sign(w.agent, in)), "signatureInput": json.RawMessage(in)}}}
}

// enrolled runs VTS enrollment, device binding with OTP step-up and passkey registration; returns the token id.
func (w *world) enrolled(pan, consumer string) (string, *softAuth) {
	e := w.ok("POST", "/vts/panEnrollments", map[string]any{"encryptedPaymentInstrument": map[string]any{"accountNumber": pan, "expirationDate": map[string]string{"month": "12", "year": "2030"}}})
	pt := w.ok("POST", "/vts/panEnrollments/"+e["vPanEnrollmentID"].(string)+"/provisionedTokens", map[string]any{"clientAppID": trid, "consumerId": consumer})
	id := pt["vProvisionedTokenID"].(string)
	if a := w.ok("POST", "/vts/provisionedTokens/"+id+"/attestation/options", map[string]any{"type": "AUTHENTICATE", "reasonCode": "PAYMENT", "clientReferenceId": "dev-1"}); a["action"] != "REGISTER" {
		w.t.Fatalf("no passkey yet: %v", a)
	}
	if code, _ := w.call("POST", "/vts/provisionedTokens/"+id+"/attestation/options", map[string]any{"type": "REGISTER", "clientReferenceId": "dev-1"}); code != 409 {
		w.t.Fatalf("passkey before device binding: %d", code)
	}
	db := w.ok("POST", "/vts/provisionedTokens/"+id+"/deviceBinding", map[string]any{"intent": "FIDO", "clientReferenceId": "dev-1"})
	if db["status"] != "CHALLENGE" {
		w.t.Fatalf("device binding: %v", db)
	}
	ident := db["stepUpRequest"].([]any)[0].(map[string]any)["identifier"].(string)
	sent := w.ok("POST", "/vts/provisionedTokens/"+id+"/stepUpOptions/method", map[string]any{"identifier": ident})
	if code, _ := w.call("POST", "/vts/provisionedTokens/"+id+"/stepUpOptions/validateOTP", map[string]any{"otpValue": "000000x"}); code != 403 {
		w.t.Fatalf("wrong OTP: %d", code)
	}
	w.ok("POST", "/vts/provisionedTokens/"+id+"/stepUpOptions/validateOTP", map[string]any{"otpValue": sent["simOtpValue"]})
	reg := w.ok("POST", "/vts/provisionedTokens/"+id+"/attestation/options", map[string]any{"type": "REGISTER", "reasonCode": "DEVICE_BINDING", "clientReferenceId": "dev-1"})
	a := newSoftAuth()
	w.tok = id
	w.ok("POST", "/vts/provisionedTokens/"+id+"/attestation/result", map[string]any{"clientReferenceId": "dev-1",
		"fidoBlob": a.create(reg["publicKey"].(map[string]any)["challenge"].(string))})
	return id, a
}

// approve is the consumer's passkey approval for clientReferenceId (assuranceData).
func (w *world) approve(tokenID, ref string, a *softAuth) []map[string]any {
	opt := w.ok("POST", "/vts/provisionedTokens/"+tokenID+"/attestation/options", map[string]any{"type": "AUTHENTICATE", "reasonCode": "PAYMENT", "clientReferenceId": ref})
	return []map[string]any{{"verificationType": "CARDHOLDER", "verificationEntity": "10", "verificationMethod": "23", "verificationResults": "01",
		"verificationTimestamp": epoch(w.now), "methodResults": map[string]any{"identifier": opt["identifier"], "dfpSessionId": opt["dfpSessionId"],
			"fidoAssertionData": map[string]string{"code": b64u(a.get(opt["publicKey"].(map[string]any)["challenge"].(string)))}}}}
}

func epoch(t time.Time) string { return strconv.FormatInt(t.Unix(), 10) }

// device is an appInstance [VIC-API].
func device() map[string]any {
	return map[string]any{"ipAddress": "203.0.113.7", "applicationName": "shopbot", "deviceData": map[string]string{"type": "Mobile Phone", "brand": "Apple"}}
}

// mandate completes a test's mandate: the client's own id (m1 unless given) and a week to buy.
func (w *world) mandate(m map[string]any) map[string]any {
	if m["mandateId"] == nil {
		m["mandateId"] = "m1"
	}
	if m["effectiveUntilTime"] == nil {
		m["effectiveUntilTime"] = epoch(w.now.Add(7 * 24 * time.Hour))
	}
	return m
}

func done(ref, status, mandateStatus string, w *world, amount string) map[string]any {
	return map[string]any{"transactionReferenceId": ref, "transactionStatus": status, "transactionTimestamp": epoch(w.now),
		"mandateReferenceData": []any{map[string]string{"mandateId": "m1", "status": mandateStatus}},
		"transactionAmount":    map[string]string{"transactionAmount": amount, "transactionCurrencyCode": "INR"}}
}

func txn(ref, merchant, amount string) map[string]any {
	return map[string]any{"merchantUrl": "https://" + merchant + ".example", "merchantName": merchant, "transactionReferenceId": ref, "mandateReferenceData": []any{map[string]string{"mandateId": "m1"}},
		"transactionAmount": map[string]string{"transactionAmount": amount, "transactionCurrencyCode": "INR"}}
}

func (w *world) instruction(tokenID string, a *softAuth, mandate map[string]any, first map[string]any) (int, map[string]any) {
	return w.call("POST", "/vacp/v2/credentials-for-instruction", map[string]any{"client": w.client("credential-request"), "tokenId": tokenID,
		"consumer": map[string]any{"consumerId": "cons-1", "countryCode": "IN"}, "purchaseType": "PURCHASE_AUTONOMOUS",
		"mandates": []any{w.mandate(mandate)}, "assuranceData": w.approve(tokenID, "ref-"+first["transactionReferenceId"].(string), a),
		"transactionData": first, "clientReferenceId": "ref-" + first["transactionReferenceId"].(string), "appInstance": device()})
}

func cred(out map[string]any) (token, cryptogram string) {
	p := out["payload"].(map[string]any)
	return p["token"].(map[string]any)["paymentToken"].(string), p["dynamicData"].(map[string]any)["dynamicDataValue"].(string)
}

func TestAutonomousPurchasesInsideAMandate(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4375510000000015", "cons-1")
	nike := map[string]any{"declineThreshold": map[string]string{"amount": "120.00", "currencyCode": "INR"},
		"effectiveUntilTime": epoch(w.now.Add(7 * 24 * time.Hour)), "preferredMerchantName": "Nike"}
	code, first := w.instruction(tok, a, nike, txn("t1", "Nike", "40.00"))
	if code != 200 || first["instructionId"] == nil {
		t.Fatalf("instruction: %d %v", code, first)
	}
	id := first["instructionId"].(string)
	token, crypto := cred(first)
	if pl := first["payload"].(map[string]any); !tokens.IsToken(token) || pl["panLastFour"] != "0015" || len(pl["paymentAccountReference"].(string)) != 29 {
		t.Fatalf("payload %v", first["payload"])
	}
	// the merchant presents it: right merchant and amount once; never again
	if _, err := w.svc.Authorize(token, crypto, "Nike", "", 4000); err != nil {
		t.Fatalf("authorise: %v", err)
	}
	if _, err := w.svc.Authorize(token, crypto, "Nike", "", 4000); err == nil {
		t.Fatal("a VIC credential was accepted twice")
	}
	// later purchases on the same mandate: no consumer approval, a fresh agent signature each time
	more := func(ref, merchant, amount string) (int, map[string]any) {
		return w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
			"transactionData": txn(ref, merchant, amount), "clientReferenceId": "ref-" + ref})
	}
	code, second := more("t2", "Nike", "50.00")
	if code != 200 {
		t.Fatalf("second: %d %v", code, second)
	}
	_, c2 := cred(second)
	if _, err := w.svc.Authorize(token, c2, "Nike", "", 6000); err == nil {
		t.Fatal("authorised above the credential's amount")
	}
	if code, out := more("t3", "Nike", "40.00"); code != 403 || out["errorDetail"].([]any)[0].(map[string]any)["reason"] != "THRESHOLD_EXCEEDED" {
		t.Fatalf("40+50+40 > 120 must be declined: %d %v", code, out)
	}
	if code, _ := more("t4", "Adidas", "10.00"); code != 403 {
		t.Fatalf("another merchant: %d", code)
	}
	if code, _ := more("t2", "Nike", "1.00"); code != 400 {
		t.Fatalf("transactionReferenceId reused: %d", code)
	}
	// replayed agent signature
	c := w.client("credential-request")
	body := map[string]any{"client": c, "tokenId": w.tok, "transactionData": txn("t5", "Nike", "1.00"), "clientReferenceId": "r5"}
	w.ok("POST", "/vacp/v2/instructions/"+id+"/credentials", body)
	body["transactionData"] = txn("t6", "Nike", "1.00")
	if code, _ := w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", body); code != 401 {
		t.Fatalf("agent signature reused: %d", code)
	}
	// 7 days later the consumer's approval has lapsed for a non-recurring instruction
	w.now = w.now.Add(8 * 24 * time.Hour)
	if code, _ := more("t7", "Nike", "1.00"); code != 403 && code != 400 {
		t.Fatalf("after 7 days: %d", code)
	}
}

func TestCancelNeedsConfirmationFirst(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4375510000000015", "cons-1")
	m := map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"}}
	_, first := w.instruction(tok, a, m, txn("t1", "Shop", "100.00"))
	id := first["instructionId"].(string)
	cancel := func() (int, map[string]any) {
		return w.call("PUT", "/vacp/v2/instructions/"+id+"/cancel", map[string]any{"client": w.client("cancel-request"), "appInstance": device(), "clientReferenceId": "c1"})
	}
	if code, _ := cancel(); code != 409 {
		t.Fatalf("cancel before confirmation: %d", code)
	}
	w.ok("POST", "/vacp/v2/instructions/"+id+"/confirmation", map[string]any{"client": w.client("confirmation-request"), "clientReferenceId": "f1",
		"confirmationData": []any{done("t1", "APPROVED", "ACTIVE", w, "10.00")}})
	if code, out := cancel(); code != 200 || out["instructionId"] != id {
		t.Fatalf("cancel: %d %v", code, out)
	}
	if code, _ := w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
		"transactionData": txn("t2", "Shop", "1.00"), "clientReferenceId": "r2"}); code != 400 {
		t.Fatalf("credential on a cancelled instruction: %d", code)
	}
}

func TestInstructionNeedsTheConsumersPasskey(t *testing.T) {
	w := newWorld(t)
	tok, _ := w.enrolled("4375510000000015", "cons-1")
	other := newSoftAuth() // not the registered passkey
	m := map[string]any{"declineThreshold": map[string]string{"amount": "10.00", "currencyCode": "INR"}}
	if code, out := w.instruction(tok, other, m, txn("t1", "Shop", "1.00")); code != 401 {
		t.Fatalf("someone else's authenticator: %d %v", code, out)
	}
	many := make([]any, 11)
	for i := range many {
		many[i] = m
	}
	code, _ := w.call("POST", "/vacp/v2/credentials-for-instruction", map[string]any{"client": w.client("credential-request"), "tokenId": tok,
		"purchaseType": "PURCHASE_AUTONOMOUS", "mandates": many, "assuranceData": []any{}, "transactionData": txn("t2", "Shop", "1.00"),
		"clientReferenceId": "x", "appInstance": device()})
	if code != 400 {
		t.Fatalf("11 mandates: %d", code)
	}
}

func TestRecurringOnePurchasePerPeriod(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4375510000000015", "cons-1")
	m := map[string]any{"declineThreshold": map[string]string{"amount": "199.00", "currencyCode": "INR"}, "recurringFrequency": "MONTHLY",
		"effectiveUntilTime": epoch(w.now.Add(365 * 24 * time.Hour)), "preferredMerchantName": "Streamly"}
	code, first := w.call("POST", "/vacp/v2/credentials-for-instruction", map[string]any{"client": w.client("credential-request"), "tokenId": tok,
		"purchaseType": "PURCHASE_RECURRING", "mandates": []any{w.mandate(m)}, "assuranceData": w.approve(tok, "r1", a), "transactionData": txn("m1", "Streamly", "199.00"),
		"clientReferenceId": "r1", "appInstance": device()})
	if code != 200 {
		t.Fatalf("recurring: %d %v", code, first)
	}
	id := first["instructionId"].(string)
	again := func(ref string) int {
		c, _ := w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
			"transactionData": txn(ref, "Streamly", "199.00"), "clientReferenceId": ref})
		return c
	}
	if c := again("m1b"); c != 403 {
		t.Fatalf("second charge in the same month: %d", c)
	}
	w.now = w.now.Add(32 * 24 * time.Hour) // next month; recurring instructions need no re-authentication
	if c := again("m2"); c != 200 {
		t.Fatalf("next month: %d", c)
	}
}

func TestFiftyTokensPerConsumer(t *testing.T) {
	w := newWorld(t)
	e := w.ok("POST", "/vts/panEnrollments", map[string]any{"encryptedPaymentInstrument": map[string]any{"accountNumber": "4375510000000015", "expirationDate": map[string]string{"month": "12", "year": "30"}}})
	path := "/vts/panEnrollments/" + e["vPanEnrollmentID"].(string) + "/provisionedTokens"
	for i := range vic.MaxTokensPerConsumer {
		if code, out := w.call("POST", path, map[string]any{"clientAppID": trid, "consumerId": "cons-9"}); code != 200 {
			t.Fatalf("token %d: %d %v", i, code, out)
		}
	}
	if code, _ := w.call("POST", path, map[string]any{"clientAppID": trid, "consumerId": "cons-9"}); code != 400 {
		t.Fatalf("51st token: %d", code)
	}
}

// An APPROVED purchase completes a one-off mandate; a DECLINED one leaves it ACTIVE for a new credential [VIC-API].
func TestApprovedPurchaseCompletesTheMandate(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4375510000000015", "cons-1")
	m := map[string]any{"declineThreshold": map[string]string{"amount": "300.00", "currencyCode": "INR"}}
	_, first := w.instruction(tok, a, m, txn("t1", "Shop", "100.00"))
	id := first["instructionId"].(string)
	confirm := func(ref, status string) {
		w.ok("POST", "/vacp/v2/instructions/"+id+"/confirmation", map[string]any{"client": w.client("confirmation-request"), "clientReferenceId": "f-" + ref,
			"confirmationData": []any{done(ref, status, map[string]string{"APPROVED": "COMPLETED", "DECLINED": "ACTIVE"}[status], w, "100.00")}})
	}
	more := func(ref string) int {
		c, _ := w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
			"transactionData": txn(ref, "Shop", "100.00"), "clientReferenceId": "r-" + ref})
		return c
	}
	confirm("t1", "DECLINED")
	if c := more("t2"); c != 200 {
		t.Fatalf("after a decline the mandate stays active: %d", c)
	}
	confirm("t2", "APPROVED")
	if c := more("t3"); c != 400 {
		t.Fatalf("after an approved purchase the one-off mandate is completed: %d", c)
	}
}

// The browser channel (ADR-030): the agent asks for a one-time 3-digit code instead of a cryptogram, types token,
// expiry and code into the merchant's card form, and the scheme checks the code at authorisation (field 48 "CVV2:nnn").
func TestOneTimeCodeForACardForm(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4375510000000015", "cons-1")
	shop := map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"},
		"effectiveUntilTime": epoch(w.now.Add(7 * 24 * time.Hour)), "preferredMerchantName": "Shop"}
	first := txn("c1", "Shop", "100.00")
	first["paymentOptions"] = map[string]any{"dynamicDataType": vic.DynamicCode}
	code, out := w.instruction(tok, a, shop, first)
	if code != 200 {
		t.Fatalf("instruction: %d %v", code, out)
	}
	id := out["instructionId"].(string)
	token, c1 := cred(out)
	dd := out["payload"].(map[string]any)["dynamicData"].(map[string]any)
	if len(c1) != 3 || dd["dynamicDataType"] != vic.DynamicCode || dd["dynamicDataExpiration"] != epoch(w.now.Add(vic.DynamicCodeLifetime)) {
		t.Fatalf("one-time code payload %v", dd)
	}
	info, bound, err := w.svc.AgentAuthorize(token, "CVV2:"+c1, "Shop", "", 10000)
	if !bound || err != nil || !info.Verified || info.Transaction != "HUMAN_NOT_PRESENT" {
		t.Fatalf("code at authorisation: %v %v %+v", bound, err, info)
	}
	if _, bound, err := w.svc.AgentAuthorize(token, "CVV2:"+c1, "Shop", "", 10000); !bound || err == nil {
		t.Fatal("a one-time code was accepted twice")
	}
	// guessing: three codes never issued void the outstanding ones
	more := func(ref string) string {
		td := txn(ref, "Shop", "10.00")
		td["paymentOptions"] = map[string]any{"dynamicDataType": vic.DynamicCode}
		_, c := cred(w.ok("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
			"transactionData": td, "clientReferenceId": "ref-" + ref}))
		return c
	}
	c2 := more("c2")
	wrong := 0
	for g := 0; wrong < vic.MaxWrongDynamicCodes; g++ {
		guess := fmt.Sprintf("%03d", g)
		if guess == c1 || guess == c2 {
			continue
		}
		if _, bound, err := w.svc.AgentAuthorize(token, "CVV2:"+guess, "Shop", "", 1000); !bound || err == nil {
			t.Fatalf("wrong code %s: bound=%v err=%v", guess, bound, err)
		}
		wrong++
	}
	if _, _, err := w.svc.AgentAuthorize(token, "CVV2:"+c2, "Shop", "", 1000); err == nil {
		t.Fatal("an outstanding code survived three wrong guesses")
	}
	// a fresh code works again, and the cryptogram channel is untouched
	if _, _, err := w.svc.AgentAuthorize(token, "CVV2:"+more("c3"), "Shop", "", 1000); err != nil {
		t.Fatalf("fresh code after lockout: %v", err)
	}
	bad := txn("c4", "Shop", "1.00")
	bad["paymentOptions"] = map[string]any{"dynamicDataType": "STATIC"}
	if code, _ := w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
		"transactionData": bad, "clientReferenceId": "ref-c4"}); code != 400 {
		t.Fatalf("unknown dynamicDataType: %d", code)
	}
}

// riskStub answers a fixed verdict and records what it was asked.
type riskStub struct {
	verdict string
	payers  []string
	ctx     []map[string]any
}

func (r *riskStub) Evaluate(_ context.Context, _, payer, _ string, _ int64, _ string, difme map[string]any) (string, string) {
	r.ctx = append(r.ctx, difme)
	r.payers = append(r.payers, payer)
	return r.verdict, "stub"
}

// Risk before every credential (ADR-023 with ADR-030): an ALERT passes only when the cardholder verified in that same
// request (passkey: the step-up); later purchases on the mandate are refused, attended ones with STEP_UP_REQUIRED.
// INTERDICT and no verdict refuse always. FRM gets the PAR, never the card number.
func TestRiskDecidesEachCredentialInRealTime(t *testing.T) {
	w := newWorld(t)
	r := &riskStub{verdict: "ALERT"}
	w.svc = vic.New(vic.Config{RPID: rpID, Origins: []string{origin}, EchoOTP: true, Now: func() time.Time { return w.now }, Risk: r}, tokens.New())
	w.srv.Config.Handler = w.svc.Handler("")
	pub := w.agent.Public().(ed25519.PublicKey)
	der, _ := x509.MarshalPKIXPublicKey(pub)
	w.ok("POST", "/vars/v1/agents", map[string]any{"agentId": agent, "keyId": "k1", "alg": "Ed25519", "publicKey": base64.StdEncoding.EncodeToString(der)})
	tok, a := w.enrolled("4375510000000015", "cons-1")
	m := map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"},
		"effectiveUntilTime": epoch(w.now.Add(7 * 24 * time.Hour)), "preferredMerchantName": "Shop"}
	code, out := w.instruction(tok, a, m, txn("r1", "Shop", "100.00"))
	if code != 200 {
		t.Fatalf("ALERT with the passkey in the same request must pass (step-up): %d %v", code, out)
	}
	if len(r.payers) != 1 || len(r.payers[0]) != 29 || r.payers[0][:4] != "V001" {
		t.Fatalf("FRM must get the PAR: %v", r.payers)
	}
	id := out["instructionId"].(string)
	w.now = w.now.Add(vic.StepUpWindow + time.Minute) // the approval is no longer fresh
	reason := func(code int, out map[string]any) string {
		if code == 200 {
			return "issued"
		}
		return out["errorDetail"].([]any)[0].(map[string]any)["reason"].(string)
	}
	mandateID := "m1"
	next := func(ref string) string {
		td := txn(ref, "Shop", "10.00")
		td["mandateReferenceData"] = []any{map[string]string{"mandateId": mandateID}}
		return reason(w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
			"transactionData": td, "clientReferenceId": "ref-" + ref}))
	}
	if got := next("r2"); got != "RISK_DECLINED" {
		t.Fatalf("ALERT on an autonomous purchase: %s", got)
	}
	r.verdict = "NO_ALERT"
	if got := next("r3"); got != "issued" {
		t.Fatalf("NO_ALERT: %s", got)
	}
	for _, v := range []string{"INTERDICT", "UNKNOWN"} {
		r.verdict = v
		if got := next("r-" + v); got != "RISK_DECLINED" {
			t.Fatalf("%s: %s", v, got)
		}
	}
	// an attended purchase (HITL) on an ALERT: the agent must bring the cardholder back
	tok2, a2 := w.enrolled("4375510000000023", "cons-2")
	r.verdict = "NO_ALERT"
	code, out = w.call("POST", "/vacp/v2/credentials-for-instruction", map[string]any{"client": w.client("credential-request"), "tokenId": tok2,
		"consumer": map[string]any{"consumerId": "cons-2", "countryCode": "IN"}, "purchaseType": "PURCHASE_HITL",
		"mandates": []any{w.mandate(m)}, "assuranceData": w.approve(tok2, "ref-h1", a2), "transactionData": txn("h1", "Shop", "50.00"),
		"clientReferenceId": "ref-h1", "appInstance": device()})
	if code != 200 {
		t.Fatalf("HITL instruction: %d %v", code, out)
	}
	id = out["instructionId"].(string)
	w.now = w.now.Add(vic.StepUpWindow + time.Minute)
	r.verdict = "ALERT"
	if got := next("h2"); got != "STEP_UP_REQUIRED" {
		t.Fatalf("ALERT on an attended purchase: %s", got)
	}
	// the step-up: the cardholder re-approves the instruction with the passkey (PUT /vacp/v1/instructions/{id});
	// the next credential within StepUpWindow passes the ALERT
	renewed := maps.Clone(m)
	renewed["mandateId"], renewed["description"] = "m1-b", "groceries"
	w.ok("PUT", "/vacp/v1/instructions/"+id, map[string]any{"client": w.client("credential-request"), "clientReferenceId": "ref-su",
		"tokenId": tok2, "appInstance": device(), "assuranceData": w.approve(tok2, "ref-su", a2), "mandates": []any{renewed}})
	mandateID = "m1-b"
	if got := next("h3"); got != "issued" {
		t.Fatalf("ALERT after the passkey step-up: %s", got)
	}
}

// Message-level encryption: once the agent PSP registered its key, credentials come back only as a JWE to that key.
func TestCredentialsEncryptedToTheAgentPSP(t *testing.T) {
	w := newWorld(t)
	priv, _ := rsa.GenerateKey(rand.Reader, 2048)
	der, _ := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	small, _ := rsa.GenerateKey(rand.Reader, 1024)
	sder, _ := x509.MarshalPKIXPublicKey(&small.PublicKey)
	if code, _ := w.call("POST", "/vars/v1/requestors/"+trid+"/encryption-keys", map[string]any{"keyId": "mle-1", "publicKey": base64.StdEncoding.EncodeToString(sder)}); code != 400 {
		t.Fatalf("a 1024-bit key was accepted: %d", code)
	}
	w.ok("POST", "/vars/v1/requestors/"+trid+"/encryption-keys", map[string]any{"keyId": "mle-1", "publicKey": base64.StdEncoding.EncodeToString(der)})
	tok, a := w.enrolled("4375510000000015", "cons-1")
	m := map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"},
		"effectiveUntilTime": epoch(w.now.Add(7 * 24 * time.Hour)), "preferredMerchantName": "Shop"}
	code, out := w.instruction(tok, a, m, txn("e1", "Shop", "10.00"))
	enc := out["payload"].(map[string]any)
	if code != 200 || enc["token"] != nil {
		t.Fatalf("clear payload despite MLE: %d %v", code, out)
	}
	jwe, _ := enc["encryptedPayload"].(string)
	plain, err := ntadapter.DecryptJWE(priv, jwe)
	if err != nil {
		t.Fatalf("decrypt: %v", err)
	}
	var p map[string]any
	_ = json.Unmarshal(plain, &p)
	token, crypto := cred(map[string]any{"payload": p})
	if _, err := w.svc.Authorize(token, crypto, "Shop", "", 1000); err != nil {
		t.Fatalf("decrypted credential: %v", err)
	}
}

// The network signs each credential (PS256, x5c) and, with MLE, encrypts the signed payload: the agent PSP decrypts
// with its key and verifies with the network's certificate.
func TestSignedAndEncryptedCredentials(t *testing.T) {
	w := newWorld(t)
	netKey, _ := rsa.GenerateKey(rand.Reader, 2048)
	sign := func(in []byte) ([]byte, error) {
		d := sha256.Sum256(in)
		return rsa.SignPSS(rand.Reader, netKey, crypto.SHA256, d[:], &rsa.PSSOptions{SaltLength: rsa.PSSSaltLengthEqualsHash})
	}
	w.svc = vic.New(vic.Config{RPID: rpID, Origins: []string{origin}, EchoOTP: true, Now: func() time.Time { return w.now },
		Sign: sign, SignChain: func() ([]string, error) { return []string{"Y2VydA=="}, nil }}, tokens.New())
	w.srv.Config.Handler = w.svc.Handler("")
	der, _ := x509.MarshalPKIXPublicKey(w.agent.Public().(ed25519.PublicKey))
	w.ok("POST", "/vars/v1/agents", map[string]any{"agentId": agent, "keyId": "k1", "alg": "Ed25519", "publicKey": base64.StdEncoding.EncodeToString(der)})
	if c := w.ok("GET", "/vars/v1/signing-certificate", nil); c["alg"] != "PS256" || c["kid"] != "vic-sign" {
		t.Fatalf("signing certificate %v", c)
	}
	verify := func(jws string) map[string]any {
		p := strings.Split(jws, ".")
		if len(p) != 3 {
			t.Fatalf("not a JWS: %q", jws)
		}
		sig, _ := base64.RawURLEncoding.DecodeString(p[2])
		d := sha256.Sum256([]byte(p[0] + "." + p[1]))
		if err := rsa.VerifyPSS(&netKey.PublicKey, crypto.SHA256, d[:], sig, &rsa.PSSOptions{SaltLength: rsa.PSSSaltLengthEqualsHash}); err != nil {
			t.Fatalf("signature: %v", err)
		}
		body, _ := base64.RawURLEncoding.DecodeString(p[1])
		var m map[string]any
		_ = json.Unmarshal(body, &m)
		return m
	}
	tok, a := w.enrolled("4375510000000015", "cons-1")
	m := map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"},
		"effectiveUntilTime": epoch(w.now.Add(7 * 24 * time.Hour)), "preferredMerchantName": "Shop"}
	code, out := w.instruction(tok, a, m, txn("s1", "Shop", "10.00"))
	pl, _ := out["payload"].(map[string]any)
	if code != 200 || pl["token"] != nil || pl["signedPayload"] == nil || pl["panLastFour"] != "0015" || pl["network"] != "visa" {
		t.Fatalf("signed delivery: %d %v", code, out)
	}
	if p := verify(pl["signedPayload"].(string)); p["token"] == nil || p["dynamicData"].(map[string]any)["transactionReferenceId"] != "s1" {
		t.Fatalf("signed payload %v", p)
	}
	priv, _ := rsa.GenerateKey(rand.Reader, 2048)
	pder, _ := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	w.ok("POST", "/vars/v1/requestors/"+trid+"/encryption-keys", map[string]any{"keyId": "mle-1", "publicKey": base64.StdEncoding.EncodeToString(pder)})
	out = w.ok("POST", "/vacp/v2/instructions/"+out["instructionId"].(string)+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok,
		"transactionData": txn("s2", "Shop", "10.00"), "clientReferenceId": "ref-s2"})
	pl = out["payload"].(map[string]any)
	if pl["signedPayload"] != nil || pl["encryptedSignedPayload"] == nil {
		t.Fatalf("signed and encrypted delivery: %v", out)
	}
	jws, err := ntadapter.DecryptJWE(priv, pl["encryptedSignedPayload"].(string))
	if err != nil {
		t.Fatal(err)
	}
	if p := verify(string(jws)); p["dynamicData"] == nil {
		t.Fatalf("payload %v", p)
	}
}

// The agent registry as a key directory: the registered Ed25519 key, kid = its RFC 7638 thumbprint.
func TestKeyDirectory(t *testing.T) {
	w := newWorld(t)
	d := w.ok("GET", "/.well-known/http-message-signatures-directory", nil)
	keys := d["keys"].([]any)
	if len(keys) != 1 {
		t.Fatalf("directory %v", d)
	}
	k := keys[0].(map[string]any)
	pub := w.agent.Public().(ed25519.PublicKey)
	if k["kty"] != "OKP" || k["agentId"] != agent || k["x"] != base64.RawURLEncoding.EncodeToString(pub) || k["kid"] != vic.Thumbprint(pub) {
		t.Fatalf("key %v", k)
	}
}

// Registry status: a paused agent gets no credentials (403 AGENT_PAUSED) and merchants see PAUSED in the key
// directory; resumed it works again; revoked is final (no resume, no new keys); it may still cancel.
func TestAgentStatus(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4111111111111111", "cons-1")
	code, out := w.instruction(tok, a, map[string]any{"declineThreshold": map[string]string{"amount": "500.00", "currencyCode": "INR"}}, txn("t1", "grocer", "100.00"))
	if code != 200 {
		t.Fatalf("instruction %d %v", code, out)
	}
	id := out["instructionId"].(string)
	more := func(ref string) (int, map[string]any) {
		return w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok, "transactionData": txn(ref, "grocer", "50.00")})
	}
	pub := w.agent.Public().(ed25519.PublicKey)
	if k := w.ok("GET", "/vars/v1/keys/"+vic.Thumbprint(pub), nil); k["agentId"] != agent || k["status"] != "ACTIVE" {
		t.Fatalf("key lookup %v", k)
	}
	if st := w.ok("PUT", "/vars/v1/agents/"+agent+"/status", map[string]any{"status": "PAUSED", "reason": "owner paused"}); st["status"] != "PAUSED" {
		t.Fatalf("pause %v", st)
	}
	if code, out := more("t2"); code != 403 {
		t.Fatalf("paused agent got a credential: %d %v", code, out)
	}
	d := w.ok("GET", "/.well-known/http-message-signatures-directory", nil)
	if d["keys"].([]any)[0].(map[string]any)["status"] != "PAUSED" {
		t.Fatalf("directory %v", d)
	}
	w.ok("PUT", "/vars/v1/agents/"+agent+"/status", map[string]any{"status": "ACTIVE"})
	if code, out := more("t3"); code != 200 {
		t.Fatalf("resumed: %d %v", code, out)
	}
	w.ok("PUT", "/vars/v1/agents/"+agent+"/status", map[string]any{"status": "REVOKED", "reason": "key compromised"})
	if code, _ := w.call("PUT", "/vars/v1/agents/"+agent+"/status", map[string]any{"status": "ACTIVE"}); code != 409 {
		t.Fatalf("revoked agent resumed: %d", code)
	}
	if code, _ := more("t4"); code != 403 {
		t.Fatalf("revoked agent got a credential: %d", code)
	}
	pub2, _, _ := ed25519.GenerateKey(rand.Reader)
	der, _ := x509.MarshalPKIXPublicKey(pub2)
	if code, _ := w.call("POST", "/vars/v1/agents", map[string]any{"agentId": agent, "keyId": "k2", "alg": "Ed25519", "publicKey": base64.StdEncoding.EncodeToString(der)}); code != 409 {
		t.Fatalf("revoked agent registered a key: %d", code)
	}
	if code, _ := w.call("PUT", "/vars/v1/agents/nobody/status", map[string]any{"status": "PAUSED"}); code != 404 {
		t.Fatalf("unknown agent: %d", code)
	}
}

// ADR-030: an agent's registration (provider, names, domain, logo, key directory, models) is filed with the network;
// a machine-to-machine purchase inside a mandate reaches the issuer as MACHINE with the agent, its provider and the
// order.
func TestAgentRegistrationAndMachinePurchases(t *testing.T) {
	w := newWorld(t)
	reg := map[string]any{"provider": "Acme Agents", "name": "Acme shopper", "presentationName": "Acme", "domain": "agents.acme.example",
		"logoUrl": "https://agents.acme.example/logo.png", "keyDirectoryUrl": "https://agents.acme.example/.well-known/http-message-signatures-directory",
		"models": []string{"open-weights-70b"}}
	for _, bad := range []map[string]any{
		{"provider": "Acme", "name": "x", "domain": "agents.acme.example", "keyDirectoryUrl": "https://elsewhere.example/.well-known/http-message-signatures-directory", "models": []string{"m"}},
		{"provider": "Acme", "name": "x", "domain": "agents.acme.example", "keyDirectoryUrl": "http://agents.acme.example/.well-known/http-message-signatures-directory", "models": []string{"m"}},
		{"provider": "Acme", "name": "x", "domain": "agents.acme.example", "keyDirectoryUrl": "https://agents.acme.example/keys", "models": []string{"m"}},
		{"provider": "Acme", "name": "x", "domain": "agents.acme.example", "keyDirectoryUrl": "https://agents.acme.example/.well-known/http-message-signatures-directory"},
		{"name": "x", "domain": "agents.acme.example", "keyDirectoryUrl": "https://agents.acme.example/.well-known/http-message-signatures-directory", "models": []string{"m"}},
	} {
		if code, out := w.call("PUT", "/vars/v1/agents/"+agent+"/registration", bad); code != 400 {
			t.Fatalf("bad registration accepted: %d %v (%v)", code, out, bad)
		}
	}
	if code, _ := w.call("PUT", "/vars/v1/agents/nobody/registration", reg); code != 404 {
		t.Fatalf("registration for an unknown agent: %d", code)
	}
	if v := w.ok("PUT", "/vars/v1/agents/"+agent+"/registration", reg); v["registration"].(map[string]any)["provider"] != "Acme Agents" {
		t.Fatalf("registration %v", v)
	}
	if v := w.ok("GET", "/vars/v1/agents/"+agent, nil); v["registration"].(map[string]any)["presentationName"] != "Acme" {
		t.Fatalf("agent view %v", v)
	}

	tok, a := w.enrolled("4375510000000015", "cons-1")
	m := map[string]any{"declineThreshold": map[string]string{"amount": "100.00", "currencyCode": "INR"}, "preferredMerchantName": "Reports"}
	code, first := w.instruction(tok, a, m, txn("o-1", "Reports", "10.00"))
	if code != 200 {
		t.Fatalf("instruction %d %v", code, first)
	}
	id := first["instructionId"].(string)
	td := txn("o-2", "Reports", "5.00")
	td["agentTransactionType"] = "MACHINE"
	code, out := w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok, "transactionData": td})
	if code != 200 {
		t.Fatalf("machine credential: %d %v", code, out)
	}
	token, crypto := cred(out)
	info, bound, err := w.svc.AgentAuthorize(token, crypto, "Reports", "", 500)
	if !bound || err != nil {
		t.Fatalf("authorise: %v %v", bound, err)
	}
	if info.Transaction != "MACHINE" || info.AgentID != agent || info.Provider != "Acme Agents" || info.OrderID != "o-2" || info.InstructionID != id {
		t.Fatalf("issuer info %+v", info)
	}
	td = txn("o-3", "Reports", "5.00")
	td["agentTransactionType"] = "PHONE"
	if code, _ := w.call("POST", "/vacp/v2/instructions/"+id+"/credentials", map[string]any{"client": w.client("credential-request"), "tokenId": w.tok, "transactionData": td}); code != 400 {
		t.Fatalf("unknown agentTransactionType: %d", code)
	}
}

// What the API reference requires of a request is required here: an agent PSP that leaves a field out learns it from this
// network and not at onboarding.
func TestTheReferencesRequiredFields(t *testing.T) {
	w := newWorld(t)
	tok, a := w.enrolled("4375510000000015", "cons-1")
	body := func(ref string) map[string]any {
		return map[string]any{"client": w.client("credential-request"), "tokenId": tok, "consumer": map[string]any{"consumerId": "cons-1"}, "purchaseType": "PURCHASE_AUTONOMOUS",
			"mandates":      []any{w.mandate(map[string]any{"declineThreshold": map[string]string{"amount": "100.00", "currencyCode": "INR"}, "preferredMerchantName": "Shop, Other shop"})},
			"assuranceData": w.approve(tok, ref, a), "transactionData": txn(ref, "Shop", "10.00"), "clientReferenceId": ref, "appInstance": device()}
	}
	sub := func(b map[string]any, k string) map[string]any { return b[k].(map[string]any) }
	first := func(b map[string]any) map[string]any { return b["assuranceData"].([]map[string]any)[0] }
	for name, c := range map[string]struct {
		code  int
		spoil func(map[string]any)
	}{
		"no externalAppId":        {400, func(b map[string]any) { delete(sub(b, "client"), "externalAppId") }},
		"no ipAddress":            {400, func(b map[string]any) { delete(sub(b, "appInstance"), "ipAddress") }},
		"no device brand":         {400, func(b map[string]any) { sub(b, "appInstance")["deviceData"] = map[string]string{"type": "Tablet"} }},
		"no mandateId":            {400, func(b map[string]any) { delete(b["mandates"].([]any)[0].(map[string]any), "mandateId") }},
		"no effectiveUntilTime":   {400, func(b map[string]any) { delete(b["mandates"].([]any)[0].(map[string]any), "effectiveUntilTime") }},
		"no mandateReferenceData": {400, func(b map[string]any) { delete(sub(b, "transactionData"), "mandateReferenceData") }},
		"no dynamic data": {400, func(b map[string]any) {
			sub(b, "transactionData")["paymentOptions"] = map[string]any{"dynamicDataType": "NONE"}
		}},
		"clear credentials": {400, func(b map[string]any) {
			sub(b, "transactionData")["paymentOptions"] = map[string]any{"encryptionOverride": true}
		}},
		"an encrypted instruction": {400, func(b map[string]any) { sub(b, "transactionData")["encryptedInstruction"] = "eyJ" }},
		"no verificationEntity":    {400, func(b map[string]any) { delete(first(b), "verificationEntity") }},
		"not verified":             {401, func(b map[string]any) { first(b)["verificationResults"] = "02" }},
		"another session's result": {401, func(b map[string]any) { sub(first(b), "methodResults")["dfpSessionId"] = "dfp_x" }},
		"no methodResults":         {400, func(b map[string]any) { delete(first(b), "methodResults") }},
	} {
		b := body("ref-" + strings.ReplaceAll(name, " ", "-"))
		c.spoil(b)
		if code, out := w.call("POST", "/vacp/v2/credentials-for-instruction", b); code != c.code {
			t.Errorf("%s: %d %v", name, code, out)
		}
	}
	// complete: the answer is {instructionId, clientReferenceId, payload}, and any of the mandate's merchants may be paid
	out := w.ok("POST", "/vacp/v2/credentials-for-instruction", body("ok-1"))
	if len(out) != 3 || out["clientReferenceId"] != "ok-1" {
		t.Fatalf("answer %v", out)
	}
	path := "/vacp/v2/instructions/" + out["instructionId"].(string)
	next := map[string]any{"client": w.client("credential-request"), "transactionData": txn("ok-2", "other SHOP", "10.00"), "clientReferenceId": "ok-2"}
	if code, _ := w.call("POST", path+"/credentials", next); code != 400 {
		t.Fatalf("a further credential without tokenId: %d", code)
	}
	next["client"], next["tokenId"] = w.client("credential-request"), tok
	w.ok("POST", path+"/credentials", next)

	confirm := func(c map[string]any) (int, string) {
		code, out := w.call("POST", path+"/confirmation", map[string]any{"client": w.client("confirmation-request"), "clientReferenceId": "cf", "confirmationData": []any{c}})
		if code == 200 {
			return code, ""
		}
		return code, out["errorDetail"].([]any)[0].(map[string]any)["reason"].(string)
	}
	if code, _ := confirm(done("ok-1", "PENDING", "ACTIVE", w, "10.00")); code != 400 {
		t.Fatalf("PENDING is not a v2 outcome: %d", code)
	}
	noTime := done("ok-1", "APPROVED", "ACTIVE", w, "10.00")
	delete(noTime, "transactionTimestamp")
	if code, _ := confirm(noTime); code != 400 {
		t.Fatalf("no transactionTimestamp: %d", code)
	}
	// the agent keeps the mandate ACTIVE after an approved purchase, and ends it with a later one
	if code, r := confirm(done("ok-1", "APPROVED", "ACTIVE", w, "10.00")); code != 200 {
		t.Fatalf("confirmation: %d %s", code, r)
	}
	if code, r := confirm(done("ok-1", "DECLINED", "ACTIVE", w, "10.00")); code != 400 || r != "DUPLICATE_TRANSACTION_REFERENCE_ID" {
		t.Fatalf("confirmed twice: %d %s", code, r)
	}
	next["client"], next["transactionData"] = w.client("credential-request"), txn("ok-3", "Shop", "10.00")
	w.ok("POST", path+"/credentials", next)
	if code, r := confirm(done("ok-2", "APPROVED", "COMPLETED", w, "10.00")); code != 200 {
		t.Fatalf("completing: %d %s", code, r)
	}
	if code, r := confirm(done("ok-3", "APPROVED", "ACTIVE", w, "10.00")); code != 400 || r != "INTENT_STATUS_FAILURE" {
		t.Fatalf("a confirmation on a completed mandate: %d %s", code, r)
	}
	next["client"], next["transactionData"] = w.client("credential-request"), txn("ok-4", "Shop", "10.00")
	if code, _ := w.call("POST", path+"/credentials", next); code != 400 {
		t.Fatalf("a credential on a completed mandate: %d", code)
	}
}
