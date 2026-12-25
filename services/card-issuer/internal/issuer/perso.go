package issuer

import (
	"context"
	"encoding/base64"
	"fmt"
	"net/http"
	"regexp"
	"strings"
	"time"
)

// Personalisation file for the card bureau (DIFME-PERSO/1, format in services/hsm PersoFile.java): the security
// module derives each card's ICC keys, makes its ICC RSA key and certificate (signed with the issuer key it holds) and
// its iCVV, all keys under the bureau transport key. card-issuer chooses the cards and adds nothing secret.

// IssuerCert is the issuer public key certificate from the scheme CA (public data): CA key index (8F), certificate
// (90), remainder (92, may be empty) and exponent (9F32), hex.
type IssuerCert struct{ CAIndex, Cert, Remainder, Exponent string }

var hexRE = regexp.MustCompile(`^([0-9A-Fa-f]{2})*$`)

// ParseIssuerCert reads "8F:90:92:9F32" (CARD_PERSO_ISSUER_CERT).
func ParseIssuerCert(s string) (*IssuerCert, error) {
	p := strings.Split(strings.TrimSpace(s), ":")
	if len(p) != 4 || p[0] == "" || p[1] == "" || p[3] == "" {
		return nil, fmt.Errorf("issuer certificate: CA index:certificate:remainder:exponent (hex)")
	}
	for _, v := range p {
		if !hexRE.MatchString(v) {
			return nil, fmt.Errorf("issuer certificate: hex fields")
		}
	}
	return &IssuerCert{CAIndex: p[0], Cert: p[1], Remainder: p[2], Exponent: p[3]}, nil
}

// Perso returns the bureau file for the given cards (active cards only, at most 500): for operators, who may name a card
// already made. The bureau itself gets the cards that are due (OrderCards).
func (i *Issuer) Perso(ctx context.Context, ids []string) (string, error) {
	o, err := i.order(ctx, ids)
	return o.File, err
}

// persoFile makes the file, and says which expiry (YYMM) each card has in it.
func (i *Issuer) persoFile(ctx context.Context, ids []string) (string, map[string]string, error) {
	if i.PersoIssuerCert == nil {
		return "", nil, fmt.Errorf("%w: issuer certificate not configured (CARD_PERSO_ISSUER_CERT)", ErrInvalid)
	}
	if len(ids) == 0 || len(ids) > maxOrder {
		return "", nil, fmt.Errorf("%w: cardIds: 1 to %d", ErrInvalid, maxOrder)
	}
	cards, expiry := make([]string, 0, len(ids)), make(map[string]string, len(ids))
	for _, id := range ids {
		c, err := i.store.Card(ctx, id)
		if err != nil {
			return "", nil, err
		}
		if c.Virtual {
			return "", nil, fmt.Errorf("%w: card %s is virtual", ErrInvalid, id)
		}
		if c.Status != "ACTIVE" {
			return "", nil, fmt.Errorf("%w: card %s is %s", ErrInvalid, id, c.Status)
		}
		if !plastic(c.Network) {
			return "", nil, fmt.Errorf("%w: card %s is digital only: network %s has no chip profile", ErrInvalid, id, c.Network)
		}
		cards = append(cards, c.PAN+":00:"+c.Expiry)
		expiry[id] = c.Expiry
	}
	f, err := i.hsm.PersoBatch(ctx, i.BIN, cards, *i.PersoIssuerCert)
	i.Audit(ctx, "perso_file", "cards", fmt.Sprint(len(ids)), "outcome", map[bool]string{true: "made", false: "failed"}[err == nil])
	return f, expiry, err
}

// PersoDue lists the cards the bureau has yet to make, at most one file's worth.
func (i *Issuer) PersoDue(ctx context.Context) ([]string, error) {
	return i.store.BureauDue(ctx, i.now().Add(-bureauSilence), maxOrder)
}

func (h *HSMClient) PersoBatch(ctx context.Context, bin string, cards []string, ic IssuerCert) (string, error) {
	slow := *h // an RSA key per card
	slow.HTTP = &http.Client{Timeout: time.Minute, Transport: h.HTTP.Transport}
	v, err := slow.call(ctx, "/v1/perso/batch", map[string]string{"issuer": bin, "cards": strings.Join(cards, ";"), "caIndex": ic.CAIndex,
		"issuerCert": ic.Cert, "issuerRemainder": ic.Remainder, "issuerExponent": ic.Exponent}, "file")
	if err != nil {
		return "", err
	}
	b, err := base64.StdEncoding.DecodeString(v)
	return string(b), err
}

// EMVIssuerCert asks the scheme's EMV CA (in the network's security module, key emv-ca) to certify this issuer's
// public key (issuer-rsa) for the BIN, valid to expiry (MMYY).
func (h *HSMClient) EMVIssuerCert(ctx context.Context, bin, expiryMMYY string) (*IssuerCert, error) {
	in := map[string]string{"bin": bin, "expiry": expiryMMYY}
	ca := h
	if h.Network != "" { // the CA is in the network's module: send it this issuer's public key (ADR-031)
		pub, err := h.get(ctx, h.URL+"/v1/certs/issuer-rsa", "x5c")
		if err != nil {
			return nil, err
		}
		in["issuerPublicKey"] = pub
		ca = &HSMClient{URL: h.Network, HTTP: h.HTTP}
	}
	v, err := ca.call(ctx, "/v1/emv-ca/issuer-cert", in, "issuerCert")
	if err != nil {
		return nil, err
	}
	return ParseIssuerCert(v)
}
