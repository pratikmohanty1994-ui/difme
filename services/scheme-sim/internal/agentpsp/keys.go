package agentpsp

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math/big"
	"net/http"
	"strings"
	"sync"
	"time"
)

// signKey is the signing key's name in the security module and its kid.
const signKey = "agent-psp-es256"

// KeyModule holds the agent PSP's keys (ADR-026: in the security module on the cluster). Sign: ES256 (r || s) for the
// PSP's signature on behalf of its agents and on mandates (key agent-psp-es256; the networks take Ed25519, RS256 or ES256). Unwrap: RSA-OAEP-256 of a JWE content key,
// for credentials the network encrypted to the PSP (key agent-psp-mle). The PSP holds no private key.
type KeyModule interface {
	Sign(signingInput []byte) ([]byte, error)
	SigningCert() (string, error) // base64 DER certificate of the signing key
	Unwrap(encryptedKey []byte) ([]byte, error)
	EncryptionKey() (string, error) // base64 PKIX public key for message-level encryption
}

// HSMKeys calls services/hsm: POST /v1/agent-psp/sign and /v1/agent-psp/decrypt, GET /v1/certs/agent-psp-*.
type HSMKeys struct {
	URL  string
	HTTP *http.Client
	mu   sync.Mutex
	cert map[string]string
}

func NewHSMKeys(url string) *HSMKeys {
	return &HSMKeys{URL: strings.TrimSuffix(url, "/"), HTTP: &http.Client{Timeout: 5 * time.Second}, cert: map[string]string{}}
}

func (h *HSMKeys) post(path, data string) (string, error) {
	b, _ := json.Marshal(map[string]string{"data": data})
	r, err := h.HTTP.Post(h.URL+path, "application/json", bytes.NewReader(b))
	if err != nil {
		return "", err
	}
	defer r.Body.Close()
	var out map[string]string
	_ = json.NewDecoder(r.Body).Decode(&out)
	if r.StatusCode != 200 {
		return "", fmt.Errorf("security module %s: HTTP %d %s", path, r.StatusCode, out["error"])
	}
	return out["signature"] + out["data"], nil
}

func (h *HSMKeys) Sign(in []byte) ([]byte, error) {
	s, err := h.post("/v1/agent-psp/sign", strings.ToUpper(hex.EncodeToString(in)))
	if err != nil {
		return nil, err
	}
	return hex.DecodeString(s)
}

func (h *HSMKeys) Unwrap(ek []byte) ([]byte, error) {
	s, err := h.post("/v1/agent-psp/decrypt", strings.ToUpper(hex.EncodeToString(ek)))
	if err != nil {
		return nil, err
	}
	return hex.DecodeString(s)
}

func (h *HSMKeys) public(label string) (string, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if c, ok := h.cert[label]; ok {
		return c, nil
	}
	r, err := h.HTTP.Get(h.URL + "/v1/certs/" + label)
	if err != nil {
		return "", err
	}
	defer r.Body.Close()
	var out struct{ X5c string }
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 || out.X5c == "" {
		return "", fmt.Errorf("security module: no public key for %s (HTTP %d)", label, r.StatusCode)
	}
	h.cert[label] = out.X5c
	return out.X5c, nil
}

func (h *HSMKeys) SigningCert() (string, error)   { return h.public(signKey) }
func (h *HSMKeys) EncryptionKey() (string, error) { return h.public("agent-psp-mle") }

// LocalKeys keeps the keys in this process: unit tests and local development only, never on the cluster.
type LocalKeys struct {
	sign *ecdsa.PrivateKey
	mle  *rsa.PrivateKey
	cert string
}

func NewLocalKeys() *LocalKeys {
	s, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	m, _ := rsa.GenerateKey(rand.Reader, 2048)
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "DIFME agent PSP (local)"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(1, 0, 0)}
	der, _ := x509.CreateCertificate(rand.Reader, tpl, tpl, &s.PublicKey, s)
	return &LocalKeys{sign: s, mle: m, cert: base64.StdEncoding.EncodeToString(der)}
}

func (l *LocalKeys) Sign(in []byte) ([]byte, error) {
	d := sha256.Sum256(in)
	r, s, err := ecdsa.Sign(rand.Reader, l.sign, d[:])
	if err != nil {
		return nil, err
	}
	out := make([]byte, 64)
	r.FillBytes(out[:32])
	s.FillBytes(out[32:])
	return out, nil
}
func (l *LocalKeys) Unwrap(ek []byte) ([]byte, error) {
	return rsa.DecryptOAEP(sha256.New(), nil, l.mle, ek, nil)
}
func (l *LocalKeys) SigningCert() (string, error) { return l.cert, nil }
func (l *LocalKeys) EncryptionKey() (string, error) {
	der, err := x509.MarshalPKIXPublicKey(&l.mle.PublicKey)
	return base64.StdEncoding.EncodeToString(der), err
}

// signingPublicKey is the PKIX public key (base64) inside the signing certificate.
func signingPublicKey(k KeyModule) (string, error) {
	c, err := k.SigningCert()
	if err != nil {
		return "", err
	}
	der, err := base64.StdEncoding.DecodeString(c)
	if err != nil {
		return "", err
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return "", err
	}
	pk, err := x509.MarshalPKIXPublicKey(cert.PublicKey)
	return base64.StdEncoding.EncodeToString(pk), err
}
