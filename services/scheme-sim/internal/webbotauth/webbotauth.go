// Package webbotauth signs and verifies AI agents' HTTP requests: RFC 9421 HTTP Message Signatures as profiled by Web
// Bot Auth (IETF draft) and the card networks' agent protocols (ADR-030). The same rules as exchange-svc's Java
// verifier (exchange-rails AgentSignatures): @authority covered; tag web-bot-auth, agent-browser-auth or
// agent-payer-auth; created/expires within 8 minutes; keyid = the key's RFC 7638 thumbprint in the agent registry's
// key directory; alg ed25519; a nonce once.
package webbotauth

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

var Tags = map[string]bool{"web-bot-auth": true, "agent-browser-auth": true, "agent-payer-auth": true}

const MaxWindow = 8 * time.Minute

// Thumbprint is the RFC 7638 JWK thumbprint of an Ed25519 key.
func Thumbprint(pub ed25519.PublicKey) string {
	d := sha256.Sum256([]byte(`{"crv":"Ed25519","kty":"OKP","x":"` + base64.RawURLEncoding.EncodeToString(pub) + `"}`))
	return base64.RawURLEncoding.EncodeToString(d[:])
}

// Sign adds Signature-Input and Signature to an outgoing request (covering @authority and @path).
func Sign(r *http.Request, priv ed25519.PrivateKey, tag string, now time.Time) {
	n := make([]byte, 12)
	_, _ = rand.Read(n)
	list := `"@authority" "@path"`
	params := fmt.Sprintf(`;created=%d;expires=%d;keyid="%s";alg="ed25519";nonce="%s";tag="%s"`, now.Unix(), now.Add(5*time.Minute).Unix(),
		Thumbprint(priv.Public().(ed25519.PublicKey)), hex.EncodeToString(n), tag)
	base := `"@authority": ` + strings.ToLower(r.URL.Host) + "\n" + `"@path": ` + r.URL.EscapedPath() + "\n" + `"@signature-params": (` + list + ")" + params
	r.Header.Set("Signature-Input", "sig1=("+list+")"+params)
	r.Header.Set("Signature", "sig1=:"+base64.StdEncoding.EncodeToString(ed25519.Sign(priv, []byte(base)))+":")
}

// Key is a directory key.
type Key struct {
	AgentID string
	Pub     ed25519.PublicKey
}

// Directory fetches the agent registry's key directory (JWKS), refreshed when a keyid is unknown.
type Directory struct {
	URL     string
	HTTP    *http.Client
	mu      sync.Mutex
	keys    map[string]Key
	fetched time.Time
	misses  map[string]time.Time
}

func (d *Directory) Key(kid string) (Key, bool) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if k, ok := d.keys[kid]; ok {
		return k, true
	}
	// an unknown keyid refetches at once the first time (a new agent just registered), again only after 5 s for the
	// same keyid, and never more often than every 200 ms overall (a flood of made-up keyids can't hammer the registry)
	if d.misses == nil {
		d.misses = map[string]time.Time{}
	}
	if last, ok := d.misses[kid]; (ok && time.Since(last) < 5*time.Second) || time.Since(d.fetched) < 200*time.Millisecond {
		return Key{}, false
	}
	d.misses[kid] = time.Now()
	if len(d.misses) > 10000 {
		d.misses = map[string]time.Time{}
	}
	d.fetched = time.Now()
	r, err := d.HTTP.Get(d.URL)
	if err != nil {
		return Key{}, false
	}
	defer r.Body.Close()
	var jwks struct {
		Keys []struct{ Kty, Crv, X, Kid, AgentID string }
	}
	if json.NewDecoder(r.Body).Decode(&jwks) != nil {
		return Key{}, false
	}
	if d.keys == nil {
		d.keys = map[string]Key{}
	}
	for _, k := range jwks.Keys {
		if x, err := base64.RawURLEncoding.DecodeString(k.X); err == nil && k.Kty == "OKP" && k.Crv == "Ed25519" && len(x) == 32 {
			d.keys[k.Kid] = Key{AgentID: k.AgentID, Pub: ed25519.PublicKey(x)}
		}
	}
	k, ok := d.keys[kid]
	return k, ok
}

// Verifier checks agents' requests.
type Verifier struct {
	Keys   func(kid string) (Key, bool)
	Now    func() time.Time
	mu     sync.Mutex
	nonces map[string]time.Time
}

var (
	reInput = regexp.MustCompile(`^\s*([A-Za-z0-9_-]+)=\(([^)]*)\)(.*)$`)
	reParam = regexp.MustCompile(`;\s*([a-z]+)=("[^"]*"|[0-9]+)`)
	reSig   = regexp.MustCompile(`([A-Za-z0-9_-]+)=:([A-Za-z0-9+/=]+):`)
)

// Verify returns signed=false for a request without Signature-Input (not an agent); otherwise the agent id or an error.
func (v *Verifier) Verify(r *http.Request) (signed bool, agentID, tag string, err error) {
	in := r.Header.Get("Signature-Input")
	if in == "" {
		return false, "", "", nil
	}
	now := time.Now()
	if v.Now != nil {
		now = v.Now()
	}
	m := reInput.FindStringSubmatch(strings.Split(in, ", sig")[0])
	if m == nil {
		return true, "", "", fmt.Errorf("Signature-Input is not a single inner list")
	}
	label, list, paramsText := m[1], m[2], m[3]
	p := map[string]string{}
	for _, pm := range reParam.FindAllStringSubmatch(paramsText, -1) {
		p[pm[1]] = strings.Trim(pm[2], `"`)
	}
	comps := strings.Fields(strings.ReplaceAll(list, `"`, ""))
	has := false
	for _, c := range comps {
		has = has || c == "@authority"
	}
	tag = p["tag"]
	switch {
	case !has:
		return true, "", "", fmt.Errorf("@authority is not covered")
	case !Tags[tag]:
		return true, "", "", fmt.Errorf("tag %q not accepted", tag)
	case p["alg"] != "" && p["alg"] != "ed25519":
		return true, "", "", fmt.Errorf("alg must be ed25519")
	case p["keyid"] == "" || p["nonce"] == "" || p["created"] == "" || p["expires"] == "":
		return true, "", "", fmt.Errorf("created, expires, keyid and nonce are required")
	}
	created, _ := strconv.ParseInt(p["created"], 10, 64)
	expires, _ := strconv.ParseInt(p["expires"], 10, 64)
	switch {
	case created > now.Unix()+60:
		return true, "", "", fmt.Errorf("created in the future")
	case expires <= now.Unix():
		return true, "", "", fmt.Errorf("signature expired")
	case time.Duration(expires-created)*time.Second > MaxWindow:
		return true, "", "", fmt.Errorf("validity window above 8 minutes")
	}
	k, ok := v.Keys(p["keyid"])
	if !ok {
		return true, "", "", fmt.Errorf("keyid not in the agent registry")
	}
	var sig []byte
	for _, sm := range reSig.FindAllStringSubmatch(r.Header.Get("Signature"), -1) {
		if sm[1] == label {
			sig, _ = base64.StdEncoding.DecodeString(sm[2])
		}
	}
	if sig == nil {
		return true, "", "", fmt.Errorf("no Signature for %s", label)
	}
	var b strings.Builder
	for _, c := range comps {
		var val string
		switch c {
		case "@authority":
			val = strings.ToLower(r.Host)
		case "@method":
			val = strings.ToUpper(r.Method)
		case "@path":
			val = r.URL.EscapedPath()
		default:
			if strings.HasPrefix(c, "@") {
				return true, "", "", fmt.Errorf("component %s not supported", c)
			}
			val = r.Header.Get(c)
		}
		b.WriteString(`"` + c + `": ` + strings.TrimSpace(val) + "\n")
	}
	b.WriteString(`"@signature-params": (` + strings.TrimSpace(list) + ")" + strings.TrimSpace(paramsText))
	if !ed25519.Verify(k.Pub, []byte(b.String()), sig) {
		return true, "", "", fmt.Errorf("signature does not verify")
	}
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.nonces == nil {
		v.nonces = map[string]time.Time{}
	}
	for n, e := range v.nonces {
		if now.After(e) {
			delete(v.nonces, n)
		}
	}
	nk := p["keyid"] + "|" + p["nonce"]
	if _, seen := v.nonces[nk]; seen {
		return true, "", "", fmt.Errorf("nonce replayed")
	}
	v.nonces[nk] = time.Unix(expires, 0)
	return true, k.AgentID, tag, nil
}
