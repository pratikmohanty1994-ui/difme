package partneragent

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"time"
)

// HSMVault seals with the security module's partner-agent-vault key (AES-GCM, associated data = the partner id) through
// its own paths (/v1/partner-agent/seal|open): the key never leaves the module, and no other caller can use it.
type HSMVault struct {
	URL  string
	HTTP *http.Client
}

func NewHSMVault(url string) *HSMVault {
	return &HSMVault{URL: strings.TrimSuffix(url, "/"), HTTP: &http.Client{Timeout: 5 * time.Second}}
}

func (h *HSMVault) post(path string, in map[string]string, field string) (string, error) {
	b, _ := json.Marshal(in)
	r, err := h.HTTP.Post(h.URL+path, "application/json", bytes.NewReader(b))
	if err != nil {
		return "", err
	}
	defer r.Body.Close()
	var out map[string]string
	_ = json.NewDecoder(r.Body).Decode(&out)
	if r.StatusCode != 200 || out[field] == "" {
		return "", fmt.Errorf("security module %s: HTTP %d %s", path, r.StatusCode, out["error"])
	}
	return out[field], nil
}

func (h *HSMVault) Seal(aad string, plain []byte) (string, error) {
	return h.post("/v1/partner-agent/seal", map[string]string{"data": hex.EncodeToString(plain), "aad": hex.EncodeToString([]byte(aad))}, "ciphertext")
}

func (h *HSMVault) Open(aad, sealed string) ([]byte, error) {
	d, err := h.post("/v1/partner-agent/open", map[string]string{"ciphertext": sealed, "aad": hex.EncodeToString([]byte(aad))}, "data")
	if err != nil {
		return nil, err
	}
	return hex.DecodeString(d)
}

// LocalVault is an in-process AES-GCM vault: tests and development only.
type LocalVault struct{ aead cipher.AEAD }

func NewLocalVault() *LocalVault {
	k := make([]byte, 32)
	_, _ = rand.Read(k)
	b, _ := aes.NewCipher(k)
	g, _ := cipher.NewGCM(b)
	return &LocalVault{aead: g}
}

func (l *LocalVault) Seal(aad string, plain []byte) (string, error) {
	n := make([]byte, l.aead.NonceSize())
	_, _ = rand.Read(n)
	return hex.EncodeToString(l.aead.Seal(n, n, plain, []byte(aad))), nil
}

func (l *LocalVault) Open(aad, sealed string) ([]byte, error) {
	b, err := hex.DecodeString(sealed)
	if err != nil || len(b) < l.aead.NonceSize() {
		return nil, fmt.Errorf("sealed value")
	}
	return l.aead.Open(nil, b[:l.aead.NonceSize()], b[l.aead.NonceSize():], []byte(aad))
}
