package aasim

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdsa"
	"crypto/elliptic"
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
	"math/big"
	"net/http"
	"strings"
)

var b64 = base64.RawURLEncoding

func digest(b []byte) string { h := sha256.Sum256(b); return b64.EncodeToString(h[:]) }

// Signer makes ES256 signatures (64 bytes, R then S) for one party. Its private key is in the security module.
type Signer interface {
	Sign(in []byte) ([]byte, error)
	Public() (*ecdsa.PublicKey, error)
}

// HSMSigner signs with the key Label in services/hsm.
type HSMSigner struct {
	URL, Label string
	HTTP       *http.Client
}

func (h HSMSigner) read(r *http.Response, field string) (string, error) {
	defer r.Body.Close()
	var v map[string]string
	if err := json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&v); err != nil || r.StatusCode != http.StatusOK || v[field] == "" {
		return "", fmt.Errorf("security module: HTTP %d for %s", r.StatusCode, h.Label)
	}
	return v[field], nil
}

func (h HSMSigner) Sign(in []byte) ([]byte, error) {
	body, _ := json.Marshal(map[string]string{"key": h.Label, "data": hex.EncodeToString(in)})
	r, err := h.HTTP.Post(h.URL+"/v1/sign/es256", "application/json", bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	s, err := h.read(r, "signature")
	if err != nil {
		return nil, err
	}
	return hex.DecodeString(s)
}

func (h HSMSigner) Public() (*ecdsa.PublicKey, error) {
	r, err := h.HTTP.Get(h.URL + "/v1/certs/" + h.Label)
	if err != nil {
		return nil, err
	}
	s, err := h.read(r, "x5c")
	if err != nil {
		return nil, err
	}
	der, err := base64.StdEncoding.DecodeString(strings.Join(strings.Fields(s), ""))
	if err != nil {
		return nil, err
	}
	c, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	k, ok := c.PublicKey.(*ecdsa.PublicKey)
	if !ok {
		return nil, errors.New("security module: " + h.Label + " is not an EC key")
	}
	return k, nil
}

func jwk(k *ecdsa.PublicKey) (map[string]string, error) {
	p, err := k.ECDH()
	if err != nil {
		return nil, err
	}
	b := p.Bytes() // 04 || X || Y
	return map[string]string{"kty": "EC", "crv": "P-256", "x": b64.EncodeToString(b[1:33]), "y": b64.EncodeToString(b[33:])}, nil
}

func sign(s Signer, kid string, claims map[string]any) (string, error) {
	h, _ := json.Marshal(map[string]string{"alg": "ES256", "typ": "aa-request+jwt", "kid": kid})
	p, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	in := b64.EncodeToString(h) + "." + b64.EncodeToString(p)
	sig, err := s.Sign([]byte(in))
	if err != nil {
		return "", err
	}
	return in + "." + b64.EncodeToString(sig), nil
}

// verify returns the payload of an ES256 JWS made with k.
func verify(jws string, k *ecdsa.PublicKey, out any) error {
	p := strings.Split(jws, ".")
	if len(p) != 3 {
		return errors.New("not a signed entry")
	}
	var h struct{ Alg string }
	head, e1 := b64.DecodeString(p[0])
	body, e2 := b64.DecodeString(p[1])
	sig, e3 := b64.DecodeString(p[2])
	if errors.Join(e1, e2, e3, json.Unmarshal(head, &h)) != nil || h.Alg != "ES256" || len(sig) != 64 {
		return errors.New("not a signed entry")
	}
	d := sha256.Sum256([]byte(p[0] + "." + p[1]))
	if !ecdsa.Verify(k, d[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		return errors.New("a signature is not the enclave's")
	}
	return json.Unmarshal(body, out)
}

// enclaveKeys are what the enclave publishes: its receipt key and the key data is encrypted to.
type enclaveKeys struct {
	receipts *ecdsa.PublicKey
	data     *rsa.PublicKey
	dataKid  string
}

func parseKeys(b []byte) (k enclaveKeys, err error) {
	var set struct {
		Keys []struct{ Kid, Use, X, Y, N, E string }
	}
	if err = json.Unmarshal(b, &set); err != nil {
		return k, err
	}
	num := func(s string) *big.Int { v, _ := b64.DecodeString(s); return new(big.Int).SetBytes(v) }
	for _, j := range set.Keys {
		if j.Use == "sig" {
			k.receipts = &ecdsa.PublicKey{Curve: elliptic.P256(), X: num(j.X), Y: num(j.Y)}
			if _, err = k.receipts.ECDH(); err != nil { // refuses a point that is not on the curve
				return k, err
			}
		} else if j.Use == "enc" {
			k.data, k.dataKid = &rsa.PublicKey{N: num(j.N), E: int(num(j.E).Int64())}, j.Kid
		}
	}
	if k.receipts == nil || k.data == nil || k.data.N.BitLen() < 2048 {
		return k, errors.New("the enclave's keys are not usable")
	}
	return k, nil
}

// seal is a compact JWE with RSA-OAEP-256 and A256GCM.
func seal(plain []byte, k enclaveKeys) (string, error) {
	h, _ := json.Marshal(map[string]string{"alg": "RSA-OAEP-256", "enc": "A256GCM", "kid": k.dataKid})
	head := b64.EncodeToString(h)
	cek, iv := make([]byte, 32), make([]byte, 12)
	rand.Read(cek) // never fails (crypto/rand, Go 1.24)
	rand.Read(iv)
	wrapped, err := rsa.EncryptOAEP(sha256.New(), rand.Reader, k.data, cek, nil)
	if err != nil {
		return "", err
	}
	block, err := aes.NewCipher(cek)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	out := gcm.Seal(nil, iv, plain, []byte(head))
	cut := len(out) - gcm.Overhead()
	return strings.Join([]string{head, b64.EncodeToString(wrapped), b64.EncodeToString(iv), b64.EncodeToString(out[:cut]), b64.EncodeToString(out[cut:])}, "."), nil
}

// whole says whether the chain runs from 1 to the entry the signed head names, without a gap and all by the enclave.
func whole(handle string, chain []string, head string, k *ecdsa.PublicKey) error {
	type entry struct {
		Consent, Prev, Head string
		Seq                 int
	}
	prev := ""
	for i, jws := range chain {
		var e entry
		if err := verify(jws, k, &e); err != nil {
			return err
		}
		if e.Consent != handle || e.Seq != i+1 || e.Prev != prev {
			return fmt.Errorf("receipt %d is missing or out of place", i+1)
		}
		prev = digest([]byte(jws))
	}
	var end entry
	if err := verify(head, k, &end); err != nil {
		return err
	}
	if end.Consent != handle || end.Seq != len(chain) || end.Head != prev {
		return errors.New("the last receipts are missing")
	}
	return nil
}
