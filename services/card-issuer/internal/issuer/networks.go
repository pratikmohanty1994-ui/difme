package issuer

import (
	"context"
	"fmt"
	"strings"
)

// CardNetwork is a card network cards can be issued on besides the default one (ADR-018): the BIN its cards are
// numbered in and its way of moving a replaced card's tokens (Issuer.MoveTokens; nil: none).
//
// These cards are digital only: the network has no chip profile of its own, so the bureau is never asked to make one
// and no PIN travels to it.
type CardNetwork struct {
	BIN        string
	MoveTokens func(ctx context.Context, oldPAN, newPAN, expiry string) error
}

// ParseNetworks reads "name=BIN=url;…"; url is the network's port for issuers.
func ParseNetworks(s string) (map[string]CardNetwork, error) {
	out := map[string]CardNetwork{}
	for _, e := range strings.Split(s, ";") {
		if e = strings.TrimSpace(e); e == "" {
			continue
		}
		p := strings.Split(e, "=")
		if len(p) != 3 || p[0] == "" || len(p[1]) != 6 || !isDigits(p[1]) || !strings.HasPrefix(p[2], "http") {
			return nil, fmt.Errorf("network %q: name=BIN=url", e)
		}
		out[p[0]] = CardNetwork{BIN: p[1], MoveTokens: NetworkTokens(p[2])}
	}
	return out, nil
}

// mover is how the named network is asked to move a card's tokens; nil: it can't be.
func (i *Issuer) mover(network string) func(ctx context.Context, oldPAN, newPAN, expiry string) error {
	if network == "" {
		return i.MoveTokens
	}
	return i.Networks[network].MoveTokens
}

// plastic: whether a card on the named network is also made as a chip card.
func plastic(network string) bool { return network == "" }
