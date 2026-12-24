// vic-agent plays an agent PSP and the consumer's device against the scheme's Visa Intelligent Commerce role
// (ADR-030), for cluster checks: it provisions a token for a card (VTS), passes the OTP step-up, registers a Visa
// Payment Passkey (a software WebAuthn authenticator), registers its own signing key, approves a purchase instruction
// with the passkey and retrieves one credential. It prints the credential as JSON, for the caller to charge (e.g.
// through Hyperswitch as payment_method_data.network_token). Development only: the passkey's key lives in this process.
//
//	vic-agent -scheme http://scheme-sim.card-network.svc:8080 -pan 4375510000000015 -merchant-id HYPERSWITCH \
//	          -merchant "DIFME marketplace" -amount 125.00 -limit 500.00 -currency INR
package main

import (
	"bytes"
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
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/go-webauthn/webauthn/protocol/webauthncbor"
	"github.com/go-webauthn/webauthn/protocol/webauthncose"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

var (
	base     = flag.String("scheme", "http://scheme-sim.card-network.svc:8080", "scheme simulator base URL")
	apiKey   = flag.String("api-key", os.Getenv("VIC_API_KEY"), "the scheme's VIC API key, if set")
	rpID     = flag.String("rp", "difme.local", "passkey relying party (VIC_RP_ID)")
	origin   = flag.String("origin", "https://agent-psp.difme.local", "WebAuthn origin (one of VIC_ORIGINS)")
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
	probe    = flag.String("probe", "", "instead of buying: register the agent, then send an RFC 9421-signed GET to this URL and a tampered one; print both statuses")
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

func epoch(t time.Time) string { return strconv.FormatInt(t.Unix(), 10) }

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
	if *probe != "" {
		return probeMerchant(priv, *probe)
	}
	client := func(tag string) map[string]any {
		in, _ := json.Marshal(map[string]any{"created": epoch(time.Now()), "expires": epoch(time.Now().Add(5 * time.Minute)), "keyId": "k1", "alg": "Ed25519", "nonce": nonce(), "tag": tag})
		return map[string]any{"externalClientId": *trid, "externalAppId": "difme-vic-agent", "agent": map[string]any{"agentId": *agentID,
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
	assurance := []any{map[string]any{"verificationType": "CARDHOLDER", "verificationEntity": "10", "verificationEvents": []string{"01"},
		"verificationMethod": "23", "verificationResults": "01", "verificationTimestamp": epoch(time.Now()),
		"methodResults": map[string]any{"identifier": opt["identifier"], "dfpSessionId": opt["dfpSessionId"],
			"fidoAssertionData": map[string]string{"code": b64u(a.get(opt["publicKey"].(map[string]any)["challenge"].(string)))}}}}
	txRef, mandate := "tx-"+nonce(), "vmd-"+nonce()
	res, err := call("POST", "/vacp/v2/credentials-for-instruction", map[string]any{"client": client("credential-request"), "tokenId": tok,
		"consumer": map[string]any{"consumerId": *consumer, "countryCode": "IN"}, "purchaseType": *purchase, "assuranceData": assurance,
		"mandates": []any{map[string]any{"mandateId": mandate, "preferredMerchantName": *merchant,
			"declineThreshold": map[string]string{"amount": *limit, "currencyCode": *currency}, "effectiveUntilTime": epoch(time.Now().Add(24 * time.Hour))}},
		"transactionData": map[string]any{"merchantName": *merchant, "merchantId": *mid, "merchantUrl": "https://shop.difme.local", "transactionReferenceId": txRef,
			"transactionAmount": map[string]string{"transactionAmount": *amount, "transactionCurrencyCode": *currency}, "paymentOptions": map[string]any{"dynamicDataType": *dynamic},
			"mandateReferenceData": []any{map[string]string{"mandateId": mandate}}},
		"clientReferenceId": ref, "appInstance": map[string]any{"ipAddress": "127.0.0.1", "applicationName": "DIFME cluster check",
			"deviceData": map[string]string{"type": "Other", "brand": "DIFME"}}})
	if err != nil {
		return nil, err
	}
	// the credential as delivered: payload {card metadata, and signedPayload (JWS) or encryptedSignedPayload (JWE)}; a
	// network without a signing key puts the claims in clear or in encryptedPayload
	p, _ := res["payload"].(map[string]any)
	if p == nil {
		return nil, fmt.Errorf("no payload in %v", res)
	}
	encrypted, signed := false, false
	var body []byte
	for _, f := range []string{"encryptedSignedPayload", "encryptedPayload"} {
		if jwe, ok := p[f].(string); ok && mleKey != nil {
			if body, err = ntadapter.DecryptJWE(mleKey, jwe); err != nil {
				return nil, fmt.Errorf("%s: %w", f, err)
			}
			encrypted, signed = true, f == "encryptedSignedPayload"
		}
	}
	if jws, ok := p["signedPayload"].(string); ok {
		body, signed = []byte(jws), true
	}
	if signed {
		if body, err = verifyNetwork(string(body)); err != nil {
			return nil, err
		}
	}
	if body != nil {
		if err := json.Unmarshal(body, &p); err != nil {
			return nil, err
		}
	}
	if p["token"] == nil {
		return nil, fmt.Errorf("no credential in %v", res)
	}
	tk, dd := p["token"].(map[string]any), p["dynamicData"].(map[string]any)
	return map[string]any{"instructionId": res["instructionId"], "transactionReferenceId": txRef, "token": tk["paymentToken"], "tokenExpirationMonth": tk["tokenExpirationMonth"],
		"tokenExpirationYear": tk["tokenExpirationYear"], "cryptogram": dd["dynamicDataValue"], "dynamicDataType": dd["dynamicDataType"], "eci": tk["eci"], "panLastFour": p["panLastFour"],
		"paymentAccountReference": p["paymentAccountReference"], "encrypted": encrypted, "signedByNetwork": signed}, nil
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

// verifyNetwork checks a signedPayload (JWS PS256) against the network's published signing certificate and returns
// the payload JSON.
func verifyNetwork(jws string) ([]byte, error) {
	parts := strings.Split(jws, ".")
	if len(parts) != 3 {
		return nil, fmt.Errorf("signedPayload is not a compact JWS")
	}
	c, err := call("GET", "/vars/v1/signing-certificate", nil)
	if err != nil {
		return nil, err
	}
	x5c, _ := c["x5c"].([]any)
	if len(x5c) == 0 {
		return nil, fmt.Errorf("no network signing certificate")
	}
	der, _ := base64.StdEncoding.DecodeString(x5c[0].(string))
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, fmt.Errorf("network certificate: %w", err)
	}
	pub, ok := cert.PublicKey.(*rsa.PublicKey)
	if !ok {
		return nil, fmt.Errorf("network certificate is not RSA")
	}
	sig, _ := base64.RawURLEncoding.DecodeString(parts[2])
	d := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if err := rsa.VerifyPSS(pub, crypto.SHA256, d[:], sig, &rsa.PSSOptions{SaltLength: rsa.PSSSaltLengthEqualsHash}); err != nil {
		return nil, fmt.Errorf("network signature: %w", err)
	}
	return base64.RawURLEncoding.DecodeString(parts[1])
}

// probeMerchant shows a merchant's agent check: one GET signed as RFC 9421 / Web Bot Auth in DIFME's profile
// (internal/webbotauth: @method @scheme @authority @path @query, keyid = the key's thumbprint in the scheme's key
// directory, tag agent-browser-auth, 60 s) and the same request with the signature made for another host.
func probeMerchant(priv ed25519.PrivateKey, target string) (map[string]any, error) {
	u, err := url.Parse(target)
	if err != nil {
		return nil, err
	}
	send := func(signFor string) (int, error) {
		forged := *u
		forged.Host = signFor
		req, _ := http.NewRequest("GET", forged.String(), nil)
		webbotauth.Sign(req, priv, "agent-browser-auth", time.Now())
		req.URL, req.Host = u, u.Host
		r, err := (&http.Client{Timeout: 20 * time.Second}).Do(req)
		if err != nil {
			return 0, err
		}
		r.Body.Close()
		return r.StatusCode, nil
	}
	good, err := send(u.Host)
	if err != nil {
		return nil, err
	}
	bad, err := send("evil.example")
	if err != nil {
		return nil, err
	}
	return map[string]any{"signedStatus": good, "tamperedStatus": bad}, nil
}
