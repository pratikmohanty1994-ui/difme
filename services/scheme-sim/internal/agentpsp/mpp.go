package agentpsp

import (
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math/big"
	"net/http"
	"regexp"
	"strings"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
)

// MPP card method, the Client Enabler (ADR-030 step 4): an agent that met an HTTP 402 hands the PSP the merchant's
// challenge (the WWW-Authenticate: Payment header). The PSP checks it against the agent's mandate (currency, merchant,
// the limits and controls of any purchase), asks the network for a MACHINE credential, encrypts it to the merchant's
// encryptionJwk bound to the challenge, and returns the Authorization header the agent sends. The agent never holds
// the network token or cryptogram in clear.

var authParam = regexp.MustCompile(`(\w+)="([^"]*)"`)

// MPPChallenge is a parsed Payment challenge.
type MPPChallenge struct {
	ID, Realm, Method, Intent, Request string
	Amount, Currency, Recipient        string
	Key                                *rsa.PublicKey
	KID                                string
}

// ParseMPPChallenge reads one "Payment …" challenge.
func ParseMPPChallenge(header string) (*MPPChallenge, error) {
	h := strings.TrimSpace(header)
	if !strings.HasPrefix(h, "Payment ") {
		return nil, fmt.Errorf("%w: not a Payment challenge", ErrInvalidInput)
	}
	c := &MPPChallenge{}
	for _, m := range authParam.FindAllStringSubmatch(h, -1) {
		switch m[1] {
		case "id":
			c.ID = m[2]
		case "realm":
			c.Realm = m[2]
		case "method":
			c.Method = m[2]
		case "intent":
			c.Intent = m[2]
		case "request":
			c.Request = m[2]
		}
	}
	if c.ID == "" || c.Request == "" || c.Method != "card" || c.Intent != "charge" {
		return nil, fmt.Errorf("%w: a card charge challenge with id and request", ErrInvalidInput)
	}
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(c.Request, "="))
	var q struct {
		Amount, Currency, Recipient string
		MethodDetails               struct {
			EncryptionJwk struct{ Kty, Kid, Alg, N, E string } `json:"encryptionJwk"`
		} `json:"methodDetails"`
	}
	if err != nil || json.Unmarshal(raw, &q) != nil {
		return nil, fmt.Errorf("%w: request is not base64url JSON", ErrInvalidInput)
	}
	k := q.MethodDetails.EncryptionJwk
	if k.Kty != "RSA" || (k.Alg != "" && k.Alg != "RSA-OAEP-256") {
		return nil, fmt.Errorf("%w: the merchant names no RSA-OAEP-256 encryptionJwk (clear card credentials are not sent)", ErrInvalidInput)
	}
	n, err1 := base64.RawURLEncoding.DecodeString(k.N)
	e, err2 := base64.RawURLEncoding.DecodeString(k.E)
	if err1 != nil || err2 != nil || len(n) < 256 || len(e) == 0 {
		return nil, fmt.Errorf("%w: encryptionJwk: an RSA key of 2048 bits or more", ErrInvalidInput)
	}
	c.Key = &rsa.PublicKey{N: new(big.Int).SetBytes(n), E: int(new(big.Int).SetBytes(e).Int64())}
	c.KID, c.Amount, c.Currency, c.Recipient = k.Kid, q.Amount, q.Currency, q.Recipient
	if _, ok := minor(c.Amount); !ok || c.Recipient == "" {
		return nil, fmt.Errorf("%w: request needs amount and recipient", ErrInvalidInput)
	}
	return c, nil
}

// MPPPayment is the answer to the agent.
type MPPPayment struct {
	Authorization, CredentialRef, TransactionReferenceID string
}

// PayMPP pays one challenge inside the agent's mandate.
func (p *PSP) PayMPP(agentID, mandateID, header string, approvalID string) (*MPPPayment, error) {
	ch, err := ParseMPPChallenge(header)
	if err != nil {
		return nil, err
	}
	m, err := p.Mandate(agentID, mandateID)
	if err != nil {
		return nil, err
	}
	if !strings.EqualFold(ch.Currency, m.Currency) {
		return nil, fmt.Errorf("%w: the challenge's currency is not the mandate's", ErrInvalidInput)
	}
	c, err := p.RequestCredential(agentID, mandateID, CredentialRequest{Merchant: ch.Recipient, MerchantURL: ch.Realm, Amount: ch.Amount, Channel: "api",
		Machine: true, ApprovalID: approvalID})
	if err != nil {
		return nil, err
	}
	secret, _ := json.Marshal(map[string]string{"challenge": ch.ID, "type": "network_token", "token": c.Token, "exp_month": c.ExpMonth,
		"exp_year": c.ExpYear, "cryptogram": c.Value, "eci": c.ECI})
	jwe, err := ntadapter.EncryptJWE(ch.Key, secret, ch.KID)
	if err != nil {
		return nil, err
	}
	cred, _ := json.Marshal(map[string]any{"challenge": map[string]string{"id": ch.ID, "realm": ch.Realm, "method": ch.Method, "intent": ch.Intent,
		"request": ch.Request}, "payload": map[string]string{"encryptedPayload": jwe}})
	return &MPPPayment{Authorization: "Payment " + base64.RawURLEncoding.EncodeToString(cred), CredentialRef: c.Ref, TransactionReferenceID: c.TxnRef}, nil
}

func (p *PSP) mppRoutes(mux *http.ServeMux, agentOnly func(func(http.ResponseWriter, *http.Request, string)) http.HandlerFunc) {
	mux.HandleFunc("POST /v1/mandates/{id}/mpp", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		var q struct {
			WWWAuthenticate string `json:"wwwAuthenticate"`
			ApprovalID      string `json:"approvalId"`
		}
		if !decode(w, r, &q) {
			return
		}
		pay, err := p.PayMPP(a, r.PathValue("id"), q.WWWAuthenticate, q.ApprovalID)
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		reply(w, 200, map[string]any{"authorization": pay.Authorization, "credentialRef": pay.CredentialRef, "transactionReferenceId": pay.TransactionReferenceID}, nil)
	}))
}
