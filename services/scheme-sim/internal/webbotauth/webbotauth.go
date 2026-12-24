// Package webbotauth signs and verifies AI agents' HTTP requests: RFC 9421 HTTP Message Signatures as profiled by Web
// Bot Auth (IETF draft) and the card networks' agent protocols (ADR-030). DIFME's profile, the same as exchange-svc's
// Java verifier (exchange-rails AgentSignatures):
//
//   - covered: "@method", "@authority" and "@path" always; "@query" when the request has a query; "content-digest"
//     (RFC 9530, sha-256, checked against the body) when it has a body; "signature-agent" when that header is sent;
//     "@scheme" may be covered;
//   - tag web-bot-auth, agent-browser-auth, agent-payer-auth (Visa) or Agent-pay-auth (Mastercard); alg ed25519;
//   - created/expires: a validity window of at most 60 s, created at most 30 s ahead of the verifier's clock;
//   - keyid = the key's RFC 7638 thumbprint in the agent registry's key directory, whose agent is ACTIVE (a paused or
//     revoked agent is refused even with a valid signature); a nonce once.
//
// Refusals carry a stable code (Refusal.Code) merchants return to the agent.
package webbotauth

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

var Tags = map[string]bool{"web-bot-auth": true, "agent-browser-auth": true, "agent-payer-auth": true, "Agent-pay-auth": true}

const (
	MaxWindow = 60 * time.Second
	MaxSkew   = 30 * time.Second
	MaxBody   = 1 << 20
)

// Refusal codes.
const (
	CodeMalformed  = "agent_signature_malformed"
	CodeComponent  = "agent_signature_component_missing"
	CodeTag        = "agent_signature_tag"
	CodeExpired    = "agent_signature_expired"
	CodeWindow     = "agent_signature_window"
	CodeUnknownKey = "agent_key_unknown"
	CodeInvalid    = "agent_signature_invalid"
	CodeReplay     = "agent_signature_replayed"
	CodeDigest     = "agent_content_digest_mismatch"
	CodePaused     = "agent_paused"
	CodeRevoked    = "agent_revoked"
	CodeRequired   = "agent_signature_required"
)

// Refusal is why an agent request was refused.
type Refusal struct{ Code, Msg string }

func (r *Refusal) Error() string { return r.Code + ": " + r.Msg }

// HTTPStatus is 403 for an agent the registry paused or revoked, 401 otherwise.
func (r *Refusal) HTTPStatus() int {
	if r.Code == CodePaused || r.Code == CodeRevoked {
		return 403
	}
	return 401
}

func refuse(code, f string, a ...any) *Refusal { return &Refusal{code, fmt.Sprintf(f, a...)} }

// CodeOf is the refusal code of err, or "".
func CodeOf(err error) string {
	var r *Refusal
	if errors.As(err, &r) {
		return r.Code
	}
	return ""
}

// StatusOf is the HTTP status for a refusal (401 for any other error).
func StatusOf(err error) int {
	var r *Refusal
	if errors.As(err, &r) {
		return r.HTTPStatus()
	}
	return 401
}

// Thumbprint is the RFC 7638 JWK thumbprint of an Ed25519 key.
func Thumbprint(pub ed25519.PublicKey) string {
	d := sha256.Sum256([]byte(`{"crv":"Ed25519","kty":"OKP","x":"` + base64.RawURLEncoding.EncodeToString(pub) + `"}`))
	return base64.RawURLEncoding.EncodeToString(d[:])
}

// ContentDigest is the RFC 9530 Content-Digest value (sha-256) of a body.
func ContentDigest(body []byte) string {
	d := sha256.Sum256(body)
	return "sha-256=:" + base64.StdEncoding.EncodeToString(d[:]) + ":"
}

// Options for Sign.
type Options struct {
	Tag            string
	SignatureAgent string // the agent's key directory URL, sent as Signature-Agent and covered
	Lifetime       time.Duration
}

// Sign adds Content-Digest (when there is a body), Signature-Input and Signature to an outgoing request, covering
// @method @scheme @authority @path @query, content-digest and signature-agent. The body is read and restored.
func Sign(r *http.Request, priv ed25519.PrivateKey, tag string, now time.Time) {
	SignWith(r, priv, Options{Tag: tag}, now)
}

func SignWith(r *http.Request, priv ed25519.PrivateKey, o Options, now time.Time) {
	if o.Lifetime <= 0 || o.Lifetime > MaxWindow {
		o.Lifetime = MaxWindow
	}
	n := make([]byte, 12)
	_, _ = rand.Read(n)
	comps := []string{"@method", "@scheme", "@authority", "@path", "@query"}
	vals := map[string]string{"@method": strings.ToUpper(r.Method), "@scheme": strings.ToLower(r.URL.Scheme), "@authority": strings.ToLower(r.URL.Host),
		"@path": r.URL.EscapedPath(), "@query": "?" + r.URL.RawQuery}
	if r.Body != nil && r.Body != http.NoBody {
		b, _ := io.ReadAll(r.Body)
		r.Body = io.NopCloser(bytes.NewReader(b))
		r.ContentLength = int64(len(b))
		if len(b) > 0 {
			r.Header.Set("Content-Digest", ContentDigest(b))
			comps = append(comps, "content-digest")
			vals["content-digest"] = r.Header.Get("Content-Digest")
		}
	}
	if o.SignatureAgent != "" {
		r.Header.Set("Signature-Agent", `"`+o.SignatureAgent+`"`)
		comps = append(comps, "signature-agent")
		vals["signature-agent"] = r.Header.Get("Signature-Agent")
	}
	list := `"` + strings.Join(comps, `" "`) + `"`
	params := fmt.Sprintf(`;created=%d;expires=%d;keyid="%s";alg="ed25519";nonce="%s";tag="%s"`, now.Unix(), now.Add(o.Lifetime).Unix(),
		Thumbprint(priv.Public().(ed25519.PublicKey)), hex.EncodeToString(n), o.Tag)
	var b strings.Builder
	for _, c := range comps {
		b.WriteString(`"` + c + `": ` + vals[c] + "\n")
	}
	b.WriteString(`"@signature-params": (` + list + ")" + params)
	r.Header.Set("Signature-Input", "sig1=("+list+")"+params)
	r.Header.Set("Signature", "sig1=:"+base64.StdEncoding.EncodeToString(ed25519.Sign(priv, []byte(b.String())))+":")
}

// Key is a directory key. Status is the agent's in the registry: ACTIVE, PAUSED or REVOKED ("" counts as ACTIVE).
type Key struct {
	AgentID string
	Status  string
	Pub     ed25519.PublicKey
}

// Directory fetches the agent registry's key directory (JWKS). It refetches when a keyid is unknown and when what it
// holds is older than TTL (default 10 s), so a pause or revocation in the registry reaches merchants within TTL.
type Directory struct {
	URL     string
	HTTP    *http.Client
	TTL     time.Duration
	mu      sync.Mutex
	keys    map[string]Key
	fetched time.Time // last attempt
	loaded  time.Time // last successful load
	misses  map[string]time.Time
}

func (d *Directory) Key(kid string) (Key, bool) {
	d.mu.Lock()
	defer d.mu.Unlock()
	ttl := d.TTL
	if ttl <= 0 {
		ttl = 10 * time.Second
	}
	if k, ok := d.keys[kid]; ok {
		if time.Since(d.loaded) < ttl || time.Since(d.fetched) < 200*time.Millisecond {
			return k, true
		}
		d.fetch()
		k, ok = d.keys[kid]
		return k, ok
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
	d.fetch()
	k, ok := d.keys[kid]
	return k, ok
}

// fetch loads the directory, replacing what is held (a key removed from the registry goes). Caller holds d.mu.
func (d *Directory) fetch() {
	d.fetched = time.Now()
	r, err := d.HTTP.Get(d.URL)
	if err != nil {
		return
	}
	defer r.Body.Close()
	var jwks struct {
		Keys []struct{ Kty, Crv, X, Kid, AgentID, Status string }
	}
	if r.StatusCode != 200 || json.NewDecoder(r.Body).Decode(&jwks) != nil {
		return
	}
	keys := map[string]Key{}
	for _, k := range jwks.Keys {
		if x, err := base64.RawURLEncoding.DecodeString(k.X); err == nil && k.Kty == "OKP" && k.Crv == "Ed25519" && len(x) == 32 {
			keys[k.Kid] = Key{AgentID: k.AgentID, Status: k.Status, Pub: ed25519.PublicKey(x)}
		}
	}
	d.keys, d.loaded = keys, time.Now()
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
	reNext  = regexp.MustCompile(`,\s*[A-Za-z0-9_-]+=\(`)
	reSig   = regexp.MustCompile(`([A-Za-z0-9_-]+)=:([A-Za-z0-9+/=]+):`)
)

// Verify returns signed=false for a request without Signature-Input (not an agent); otherwise the agent id or a
// *Refusal. It reads the body (to check Content-Digest) and restores it.
func (v *Verifier) Verify(r *http.Request) (signed bool, agentID, tag string, err error) {
	in := r.Header.Get("Signature-Input")
	if in == "" {
		return false, "", "", nil
	}
	now := time.Now()
	if v.Now != nil {
		now = v.Now()
	}
	m := reInput.FindStringSubmatch(reNext.Split(in, 2)[0])
	if m == nil {
		return true, "", "", refuse(CodeMalformed, "Signature-Input is not a single inner list")
	}
	label, list, paramsText := m[1], m[2], m[3]
	p := map[string]string{}
	for _, pm := range reParam.FindAllStringSubmatch(paramsText, -1) {
		p[pm[1]] = strings.Trim(pm[2], `"`)
	}
	comps := strings.Fields(strings.ReplaceAll(list, `"`, ""))
	covered := map[string]bool{}
	for _, c := range comps {
		covered[c] = true
	}
	var body []byte
	if r.Body != nil && r.Body != http.NoBody {
		body, _ = io.ReadAll(io.LimitReader(r.Body, MaxBody+1))
		r.Body = io.NopCloser(bytes.NewReader(body))
	}
	need := []string{"@method", "@authority", "@path"}
	if r.URL.RawQuery != "" {
		need = append(need, "@query")
	}
	if len(body) > 0 {
		need = append(need, "content-digest")
	}
	if r.Header.Get("Signature-Agent") != "" {
		need = append(need, "signature-agent")
	}
	for _, c := range need {
		if !covered[c] {
			return true, "", "", refuse(CodeComponent, "%s is not covered", c)
		}
	}
	tag = p["tag"]
	switch {
	case !Tags[tag]:
		return true, "", "", refuse(CodeTag, "tag %q not accepted", tag)
	case p["alg"] != "" && p["alg"] != "ed25519":
		return true, "", "", refuse(CodeMalformed, "alg must be ed25519")
	case p["keyid"] == "" || p["nonce"] == "" || p["created"] == "" || p["expires"] == "":
		return true, "", "", refuse(CodeMalformed, "created, expires, keyid and nonce are required")
	}
	created, _ := strconv.ParseInt(p["created"], 10, 64)
	expires, _ := strconv.ParseInt(p["expires"], 10, 64)
	switch {
	case created > now.Add(MaxSkew).Unix():
		return true, "", "", refuse(CodeWindow, "created in the future")
	case expires <= now.Unix():
		return true, "", "", refuse(CodeExpired, "signature expired")
	case expires <= created || expires-created > int64(MaxWindow/time.Second):
		return true, "", "", refuse(CodeWindow, "validity window above %d s", int(MaxWindow.Seconds()))
	}
	if covered["content-digest"] {
		if len(body) > MaxBody {
			return true, "", "", refuse(CodeDigest, "body too large to check")
		}
		if r.Header.Get("Content-Digest") != ContentDigest(body) {
			return true, "", "", refuse(CodeDigest, "Content-Digest does not match the body")
		}
	}
	k, ok := v.Keys(p["keyid"])
	if !ok {
		return true, "", "", refuse(CodeUnknownKey, "keyid not in the agent registry")
	}
	var sig []byte
	for _, sm := range reSig.FindAllStringSubmatch(r.Header.Get("Signature"), -1) {
		if sm[1] == label {
			sig, _ = base64.StdEncoding.DecodeString(sm[2])
		}
	}
	if sig == nil {
		return true, "", "", refuse(CodeMalformed, "no Signature for %s", label)
	}
	scheme := "http"
	if r.TLS != nil {
		scheme = "https"
	}
	if f := r.Header.Get("X-Forwarded-Proto"); f != "" {
		scheme = strings.ToLower(f)
	}
	var b strings.Builder
	for _, c := range comps {
		var val string
		switch c {
		case "@authority":
			val = strings.ToLower(r.Host)
		case "@method":
			val = strings.ToUpper(r.Method)
		case "@scheme":
			val = scheme
		case "@path":
			val = r.URL.EscapedPath()
		case "@query":
			val = "?" + r.URL.RawQuery
		default:
			if strings.HasPrefix(c, "@") {
				return true, "", "", refuse(CodeMalformed, "component %s not supported", c)
			}
			if r.Header.Get(c) == "" {
				return true, "", "", refuse(CodeComponent, "covered header %s missing", c)
			}
			val = r.Header.Get(c)
		}
		b.WriteString(`"` + c + `": ` + strings.TrimSpace(val) + "\n")
	}
	b.WriteString(`"@signature-params": (` + strings.TrimSpace(list) + ")" + strings.TrimSpace(paramsText))
	if !ed25519.Verify(k.Pub, []byte(b.String()), sig) {
		return true, "", "", refuse(CodeInvalid, "signature does not verify")
	}
	switch strings.ToUpper(k.Status) {
	case "PAUSED":
		return true, k.AgentID, tag, refuse(CodePaused, "agent %s is paused in the registry", k.AgentID)
	case "REVOKED":
		return true, k.AgentID, tag, refuse(CodeRevoked, "agent %s is revoked in the registry", k.AgentID)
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
		return true, "", "", refuse(CodeReplay, "nonce replayed")
	}
	v.nonces[nk] = time.Unix(expires, 0)
	return true, k.AgentID, tag, nil
}
