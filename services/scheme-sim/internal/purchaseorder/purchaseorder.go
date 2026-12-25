// Package purchaseorder is a buying partner's side of DIFME's purchase orders (ADR-030 6b, ADR-031): what a partner that
// runs its own agent needs, to check that an order is the exchange's and to sign its answer. HTTP Message Signatures
// (RFC 9421, Ed25519), digests RFC 9530. The exchange's side is SignedOrders.java; both are tested on the same vector.
package purchaseorder

import (
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

const (
	orderComponents  = `("@method" "@target-uri" "content-digest" "idempotency-key")`
	answerComponents = `("@status" "content-digest" "content-digest";req "idempotency-key";req)`
	orderTag         = "difme-purchase-order"
	answerTag        = "difme-purchase-answer"
	skew             = 30 * time.Second // how far the two clocks may be apart
)

var (
	input     = regexp.MustCompile(`^order=(\([^)]*\))((?:;[a-z]+=(?:"[^"]*"|[0-9]+))*)$`)
	param     = regexp.MustCompile(`;([a-z]+)=(?:"([^"]*)"|([0-9]+))`)
	signature = regexp.MustCompile(`^order=:([A-Za-z0-9+/]{86}==):$`)
)

// Verify is nil when the exchange that owns this key sent this order, to this address, just now. target is the
// address the partner registered, with /v1/purchases.
func Verify(h http.Header, target string, body []byte, exchange ed25519.PublicKey, now time.Time) error {
	digest := webbotauth.ContentDigest(body)
	if h.Get("Content-Digest") != digest {
		return errors.New("Content-Digest does not match the order")
	}
	if h.Get("Idempotency-Key") == "" {
		return errors.New("no Idempotency-Key")
	}
	m, s := input.FindStringSubmatch(h.Get("Signature-Input")), signature.FindStringSubmatch(h.Get("Signature"))
	if m == nil || s == nil {
		return errors.New("not signed")
	}
	if m[1] != orderComponents {
		return errors.New("the signature must cover " + orderComponents)
	}
	p := map[string]string{}
	for _, q := range param.FindAllStringSubmatch(m[2], -1) {
		p[q[1]] = q[2] + q[3]
	}
	created, err1 := strconv.ParseInt(p["created"], 10, 64)
	expires, err2 := strconv.ParseInt(p["expires"], 10, 64)
	switch {
	case p["tag"] != orderTag || p["alg"] != "ed25519":
		return errors.New("tag must be " + orderTag + ", alg ed25519")
	case p["keyid"] != webbotauth.Thumbprint(exchange):
		return errors.New("signed with a key that is not the exchange's")
	case err1 != nil || err2 != nil:
		return errors.New("created and expires are required")
	case now.Add(skew).Before(time.Unix(created, 0)) || now.Add(-skew).After(time.Unix(expires, 0)):
		return errors.New("the signature has expired, or a clock is wrong")
	}
	sig, err := base64.StdEncoding.DecodeString(s[1])
	base := "\"@method\": POST\n\"@target-uri\": " + target + "\n\"content-digest\": " + digest + "\n\"idempotency-key\": " +
		h.Get("Idempotency-Key") + "\n\"@signature-params\": " + m[1] + m[2]
	if err != nil || !ed25519.Verify(exchange, []byte(base), sig) {
		return errors.New("the signature does not verify")
	}
	return nil
}

// Answer signs the agent's answer to one order: h gets the headers to send with it.
func Answer(h http.Header, status int, answer, order []byte, idempotencyKey string, agent ed25519.PrivateKey, now time.Time) {
	digest := webbotauth.ContentDigest(answer)
	params := fmt.Sprintf(`%s;created=%d;keyid="%s";alg="ed25519";tag="%s"`, answerComponents, now.Unix(),
		webbotauth.Thumbprint(agent.Public().(ed25519.PublicKey)), answerTag)
	base := fmt.Sprintf("\"@status\": %d\n\"content-digest\": %s\n\"content-digest\";req: %s\n\"idempotency-key\";req: %s\n\"@signature-params\": %s",
		status, digest, webbotauth.ContentDigest(order), idempotencyKey, params)
	h.Set("Content-Digest", digest)
	h.Set("Signature-Input", "answer="+params)
	h.Set("Signature", "answer=:"+base64.StdEncoding.EncodeToString(ed25519.Sign(agent, []byte(base)))+":")
}
