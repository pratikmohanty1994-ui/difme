package shop

import (
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"math/big"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
)

// MPP card method, the Server Enabler (ADR-030 step 4): the shop's 402 challenge names an encryption key
// (methodDetails.encryptionJwk, RSA-OAEP-256) and the buyer's credential provider (the Client Enabler, DIFME's agent
// PSP) returns the card credential (network token, expiry, cryptogram, ECI) as a JWE to it, bound to the challenge.
// The agent only carries it: it never sees the token in clear. The private half is in the merchant's security module;
// the shop holds only the public half and asks the module to unwrap each content key.

// MPPKey is the shop's credential encryption key.
type MPPKey struct {
	KID    string
	Public *rsa.PublicKey
	Unwrap func(encryptedKey []byte) ([]byte, error) // RSA-OAEP-256 in the security module
}

// NewMPPKey takes the module's public key (base64 DER SubjectPublicKeyInfo, as GET /v1/certs/<label> gives it).
func NewMPPKey(kid, spkiB64 string, unwrap func([]byte) ([]byte, error)) (*MPPKey, error) {
	der, err := base64.StdEncoding.DecodeString(spkiB64)
	if err != nil {
		return nil, err
	}
	k, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return nil, err
	}
	pub, ok := k.(*rsa.PublicKey)
	if !ok {
		return nil, errors.New("MPP key: not RSA")
	}
	return &MPPKey{KID: kid, Public: pub, Unwrap: unwrap}, nil
}

// LocalMPPKey is a key in this process: development and tests only (the cluster's is in the security module).
func LocalMPPKey() *MPPKey {
	k, _ := rsa.GenerateKey(rand.Reader, 2048)
	return &MPPKey{KID: "shop-mle-local", Public: &k.PublicKey, Unwrap: ntadapter.LocalUnwrap(k)}
}

// JWK is the public key as the challenge carries it.
func (k *MPPKey) JWK() map[string]any {
	return map[string]any{"kty": "RSA", "kid": k.KID, "use": "enc", "alg": "RSA-OAEP-256",
		"n": base64.RawURLEncoding.EncodeToString(k.Public.N.Bytes()), "e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(k.Public.E)).Bytes())}
}

// mppSecret is the plaintext of encryptedPayload.
type mppSecret struct {
	Challenge string `json:"challenge"` // the challenge id it was made for
	Credential
}

// open decrypts a credential's encryptedPayload and checks it was made for this challenge.
func (k *MPPKey) open(jwe, challenge string) (Credential, error) {
	b, err := ntadapter.OpenJWE(k.Unwrap, jwe)
	if err != nil {
		return Credential{}, err
	}
	var s mppSecret
	if err := json.Unmarshal(b, &s); err != nil || s.Token == "" || s.Cryptogram == "" {
		return Credential{}, errors.New("encryptedPayload: no card credential")
	}
	if s.Challenge != challenge {
		return Credential{}, errors.New("encryptedPayload: made for another challenge")
	}
	if s.Type == "" {
		s.Type = "network_token"
	}
	return s.Credential, nil
}
