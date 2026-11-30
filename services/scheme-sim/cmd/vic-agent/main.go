// vic-agent plays an agent PSP and the consumer's device against the scheme's Visa Intelligent Commerce role
// (ADR-030), for cluster checks: it provisions a token for a card (VTS), passes the OTP step-up, registers a Visa
// Payment Passkey (a software WebAuthn authenticator), registers its own signing key, approves a purchase instruction
// with the passkey and retrieves one credential. It prints the credential as JSON, for the caller to charge (e.g.
// through Hyperswitch as payment_method_data.network_token). Development only: the passkey's key lives in this process.
//
//	vic-agent -scheme http://scheme-sim.rails.svc:8080 -pan 4375510000000015 -merchant-id HYPERSWITCH \
//	          -merchant "DIFME marketplace" -amount 125.00 -limit 500.00 -currency INR
package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"slices"
	"time"

	"github.com/go-webauthn/webauthn/protocol/webauthncbor"
	"github.com/go-webauthn/webauthn/protocol/webauthncose"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
)

var (
	base     = flag.String("scheme", "http://scheme-sim.rails.svc:8080", "scheme simulator base URL")
	apiKey   = flag.String("api-key", os.Getenv("VIC_API_KEY"), "the scheme's VIC API key, if set")
	rpID     = flag.String("rp", "scheme.difme.local", "passkey relying party (VIC_RP_ID)")
	origin   = flag.String("origin", "", "WebAuthn origin (default https://<rp>)")
	trid     = flag.String("trid", "40010000001", "token requestor id of the agent PSP")
	agentID  = flag.String("agent", "agent-psp-check", "agent id")
	pan      = flag.String("pan", "4375510000000015", "card number")
	consumer = flag.String("consumer", "check-consumer", "consumerId")
	merchant = flag.String("merchant", "DIFME marketplace", "merchant name")
	mid      = flag.String("merchant-id", "HYPERSWITCH", "merchant id as the acquirer presents it (field 42)")
	amount   = flag.String("amount", "125.00", "purchase amount")
	limit    = flag.String("limit", "500.00", "mandate declineThreshold")
	currency = flag.String("currency", "INR", "currency")
	purchase = flag.String("purchase-type", "PURCHASE_AUTONOMOUS", "PURCHASE_HITL | PURCHASE_AUTONOMOUS")
	mle      = flag.Bool("mle", true, "register an RSA key and receive credentials encrypted to it (message-level encryption)")
	dynamic  = flag.String("dynamic-data-type", "", "CARD_APPLICATION_CRYPTOGRAM_SHORT_FORM (default; API channel) | DYNAMIC_CARD_SECURITY_CODE (one-time 3-digit code; browser channel)")
)

func main() {
	flag.Parse()
	if *origin == "" {
		*origin = "https://" + *rpID
	}
	out, err := run()
	if err != nil {
		log.Fatalf("vic-agent: %v", err)
	}
	_ = json.NewEncoder(os.Stdout).Encode(out)
}

func call(method, path string, body any) (map[string]any, error) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, *base+path, rd)
	req.Header.Set("Content-Type", "application/json")
	if *apiKey != "" {
		req.Header.Set("x-api-key", *apiKey)
	}
	c := &http.Client{Timeout: 20 * time.Second}
	r, err := c.Do(req)
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(r.Body).Decode(&out)
	if r.StatusCode != 200 {
		return out, fmt.Errorf("%s %s: HTTP %d %v", method, path, r.StatusCode, out)
	}
	return out, nil
}

func b64u(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func nonce() string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func run() (map[string]any, error) {
	// the agent's signing key, registered with the scheme's agent registry
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	der, _ := x509.MarshalPKIXPublicKey(pub)
	if _, err := call("POST", "/vars/v1/agents", map[string]any{"agentId": *agentID, "keyId": "k1", "alg": "Ed25519", "publicKey": base64.StdEncoding.EncodeToString(der)}); err != nil {
		return nil, err
	}
	client := func(tag string) map[string]any {
		in, _ := json.Marshal(map[string]any{"created": time.Now().Unix(), "expires": time.Now().Add(5 * time.Minute).Unix(), "keyId": "k1", "alg": "Ed25519", "nonce": nonce(), "tag": tag})
		return map[string]any{"externalClientId": *trid, "agent": map[string]any{"agentId": *agentID,
			"agentSignature": map[string]any{"signature": base64.StdEncoding.EncodeToString(ed25519.Sign(priv, in)), "signatureInput": json.RawMessage(in)}}}
	}
	var mleKey *rsa.PrivateKey
	if *mle { // the agent PSP's message-level encryption key: credentials arrive only as a JWE to it
		mleKey, _ = rsa.GenerateKey(rand.Reader, 2048)
		der, _ := x509.MarshalPKIXPublicKey(&mleKey.PublicKey)
		if _, err := call("POST", "/vars/v1/requestors/"+*trid+"/encryption-keys", map[string]any{"keyId": "mle-" + nonce()[:8], "publicKey": base64.StdEncoding.EncodeToString(der)}); err != nil {
			return nil, err
		}
	}
	y := time.Now().AddDate(3, 0, 0)
	pt, err := call("POST", "/vts/provisionedTokens", map[string]any{"clientAppID": *trid, "consumerId": *consumer,
		"encryptedPaymentInstrument": map[string]any{"accountNumber": *pan, "expirationDate": map[string]string{"month": y.Format("01"), "year": y.Format("2006")}}})
	if err != nil {
		return nil, err
	}
	tok := pt["vProvisionedTokenID"].(string)
	db, err := call("POST", "/vts/provisionedTokens/"+tok+"/deviceBinding", map[string]any{"intent": "FIDO", "clientReferenceId": "dev"})
	if err != nil {
		return nil, err
	}
	if db["status"] == "CHALLENGE" {
		ident := db["stepUpRequest"].([]any)[0].(map[string]any)["identifier"].(string)
		sent, err := call("PUT", "/vts/provisionedTokens/"+tok+"/stepUpOptions/method", map[string]any{"identifier": ident})
		if err != nil {
			return nil, err
		}
		otp, _ := sent["simOtpValue"].(string)
		if otp == "" {
			return nil, fmt.Errorf("no OTP echoed (VIC_ECHO_OTP must be true in development)")
		}
		if _, err := call("POST", "/vts/provisionedTokens/"+tok+"/stepUpOptions/validateOTP", map[string]any{"otpValue": otp}); err != nil {
			return nil, err
		}
	}
	reg, err := call("POST", "/vts/provisionedTokens/"+tok+"/attestation/options", map[string]any{"type": "REGISTER", "reasonCode": "DEVICE_BINDING", "clientReferenceId": "dev"})
	if err != nil {
		return nil, err
	}
	a := newAuth()
	if _, err := call("POST", "/vts/provisionedTokens/"+tok+"/attestation/result", map[string]any{"clientReferenceId": "dev",
		"fidoBlob": a.create(reg["publicKey"].(map[string]any)["challenge"].(string))}); err != nil {
		return nil, err
	}
	ref := "chk-" + nonce()
	opt, err := call("POST", "/vts/provisionedTokens/"+tok+"/attestation/options", map[string]any{"type": "AUTHENTICATE", "reasonCode": "PAYMENT", "clientReferenceId": ref})
	if err != nil {
		return nil, err
	}
	assurance := []any{map[string]any{"verificationType": "CARDHOLDER", "verificationMethod": "23", "verificationTimestamp": time.Now().Unix(),
		"verificationResults": a.get(opt["publicKey"].(map[string]any)["challenge"].(string))}}
	txRef := "tx-" + nonce()
	res, err := call("POST", "/vacp/v2/credentials-for-instruction", map[string]any{"client": client("credential-request"), "tokenId": tok,
		"consumer": map[string]any{"consumerId": *consumer, "countryCode": "IN"}, "purchaseType": *purchase, "assuranceData": assurance,
		"mandates": []any{map[string]any{"preferredMerchantName": *merchant, "description": "cluster check purchase",
			"declineThreshold": map[string]string{"amount": *limit, "currencyCode": *currency}, "effectiveUntilTime": time.Now().Add(24 * time.Hour).Unix()}},
		"transactionData": map[string]any{"merchantName": *merchant, "merchantId": *mid, "merchantUrl": "https://shop.difme.local", "transactionReferenceId": txRef,
			"transactionAmount": map[string]string{"transactionAmount": *amount, "transactionCurrencyCode": *currency}, "dynamicDataType": *dynamic},
		"clientReferenceId": ref, "appInstance": map[string]any{"userAgent": "vic-agent", "applicationName": "DIFME cluster check"}})
	if err != nil {
		return nil, err
	}
	p, _ := res["payload"].(map[string]any)
	encrypted := false
	if jwe, ok := res["encryptedPayload"].(string); ok && mleKey != nil {
		plain, err := ntadapter.DecryptJWE(mleKey, jwe)
		if err != nil {
			return nil, fmt.Errorf("encryptedPayload: %w", err)
		}
		if err := json.Unmarshal(plain, &p); err != nil {
			return nil, err
		}
		encrypted = true
	}
	if p == nil {
		return nil, fmt.Errorf("no payload in %v", res)
	}
	tk, dd := p["token"].(map[string]any), p["dynamicData"].(map[string]any)
	return map[string]any{"instructionId": res["instructionId"], "transactionReferenceId": txRef, "token": tk["paymentToken"], "tokenExpirationMonth": tk["tokenExpirationMonth"],
		"tokenExpirationYear": tk["tokenExpirationYear"], "cryptogram": dd["dynamicDataValue"], "dynamicDataType": dd["dynamicDataType"], "eci": tk["eci"], "panLastFour": p["panLastFour"],
		"paymentAccountReference": p["paymentAccountReference"], "encrypted": encrypted}, nil
}

// auth is a software WebAuthn authenticator (P-256), standing in for the consumer's device.
type auth struct {
	key   *ecdsa.PrivateKey
	id    []byte
	count uint32
}

func newAuth() *auth {
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	id := make([]byte, 32)
	_, _ = rand.Read(id)
	return &auth{key: k, id: id}
}

func (s *auth) authData(attested bool) []byte {
	h := sha256.Sum256([]byte(*rpID))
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

func (s *auth) create(challenge string) json.RawMessage {
	cdj, _ := json.Marshal(map[string]any{"type": "webauthn.create", "challenge": challenge, "origin": *origin})
	att, _ := webauthncbor.Marshal(map[string]any{"fmt": "none", "attStmt": map[string]any{}, "authData": s.authData(true)})
	b, _ := json.Marshal(map[string]any{"id": b64u(s.id), "rawId": b64u(s.id), "type": "public-key",
		"response": map[string]string{"clientDataJSON": b64u(cdj), "attestationObject": b64u(att)}})
	return b
}

func (s *auth) get(challenge string) json.RawMessage {
	s.count++
	cdj, _ := json.Marshal(map[string]any{"type": "webauthn.get", "challenge": challenge, "origin": *origin})
	ad := s.authData(false)
	h := sha256.Sum256(cdj)
	d := sha256.Sum256(append(slices.Clone(ad), h[:]...))
	sig, _ := ecdsa.SignASN1(rand.Reader, s.key, d[:])
	b, _ := json.Marshal(map[string]any{"id": b64u(s.id), "rawId": b64u(s.id), "type": "public-key", "clientExtensionResults": map[string]any{},
		"response": map[string]string{"clientDataJSON": b64u(cdj), "authenticatorData": b64u(ad), "signature": b64u(sig)}})
	return b
}
