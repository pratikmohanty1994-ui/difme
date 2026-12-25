package scheme

import (
	"context"
	"strconv"
	"strings"
	"time"

	"github.com/moov-io/iso8583"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/wire"
)

// Pre-authorisations (escrow settlement leg), in ISO 8583:1987 terms:
//
//   - 0100 with field 25 (POS condition code) = 06, "preauthorization request": the issuer holds the amount until it is
//     completed, reversed or lapses after the validity period (PreAuthValidity);
//   - 0100 with field 25 = 06, amount 0 and field 90 (original data elements: the original's MTI, STAN and
//     transmission time) plus field 37 = the original's RRN: a zero-amount extension of that pre-authorisation; the
//     issuer approves it while the card can still be charged and the validity restarts, nothing more is held;
//   - 0220 (financial transaction advice), field 37 = the pre-authorisation's RRN, field 4 = at most the held amount:
//     the completion, posted by the issuer; the rest of the hold is released;
//   - 0100 with field 25 = 06, field 62 = an earlier pre-authorisation's RRN and field 63 = 3903: a merchant-initiated
//     re-authorisation (delayed shipment): a new hold on the same card at the same merchant, for at most the original
//     amount, while the original has not been completed. It carries no security code;
//   - 0400 reverses (voids) a pre-authorisation not yet completed, as for any authorisation.

// POSPreAuth is field 25 for a pre-authorisation.
const POSPreAuth = "06"

// DefaultPreAuthValidity: how long the network keeps a pre-authorisation open unless extended (as card-issuer).
const DefaultPreAuthValidity = 30 * 24 * time.Hour

// ReasonReauthorisation is field 63 for a re-authorisation: the public merchant-initiated reason code.
const ReasonReauthorisation = "3903"

// InvalidTransaction: no live pre-authorisation to extend or complete (lapsed, completed, reversed).
const InvalidTransaction = "12"

func (n *Network) preAuthValidity() time.Duration {
	if n.PreAuthValidity > 0 {
		return n.PreAuthValidity
	}
	return DefaultPreAuthValidity
}

func isPreAuth(req *iso8583.Message) bool { return wire.Get(req, 25) == POSPreAuth }

func amountOf(req *iso8583.Message) (int64, error) {
	a, err := strconv.ParseInt(strings.TrimLeft(wire.Get(req, 4), "0")+"0", 10, 64)
	return a / 10, err
}

// livePreAuth finds the open pre-authorisation an extension or completion names (caller holds n.mu).
func (n *Network) livePreAuth(rrn string) (*Txn, string) {
	t, ok := n.byRRN[rrn]
	switch {
	case !ok:
		return nil, UnableToLocate
	case !t.PreAuth || t.State != "AUTHORISED" || t.Completed:
		return t, InvalidTransaction
	case n.now().After(t.ValidUntil):
		return t, InvalidTransaction // lapsed: the issuer has released (or will release) the hold
	}
	return t, ""
}

// reauthorises checks a merchant-initiated re-authorisation against the pre-authorisation it names (field 62) and marks
// t with it; it returns the decline code, or "". pan is the card number behind a token (caller holds n.mu).
func (n *Network) reauthorises(t *Txn, req *iso8583.Message, mti, pan string, amount int64) string {
	orig, ok := n.byRRN[strings.TrimSpace(wire.Get(req, 62))]
	switch {
	case wire.Get(req, 63) != ReasonReauthorisation:
		return FormatError
	case !ok || (orig.pan != pan && orig.pan != t.pan) || strings.TrimSpace(orig.Merchant) != strings.TrimSpace(wire.Get(req, 42)):
		return UnableToLocate
	case mti != "0100" || !isPreAuth(req) || !orig.PreAuth || orig.Completed:
		return InvalidTransaction
	case amount > orig.AmountMinor:
		return InvalidAmount
	}
	t.MIT, t.MITReason = orig.RRN, ReasonReauthorisation
	return ""
}

// extend answers a zero-amount extension.
func (n *Network) extend(req *iso8583.Message) *Txn {
	orig := wire.Get(req, 37)
	n.mu.Lock()
	defer n.mu.Unlock()
	r := &Txn{At: n.now(), MTI: "0100", STAN: wire.Get(req, 11), OriginalRRN: orig, PreAuth: true, State: "DECLINED", Merchant: wire.Get(req, 42)}
	t, code := n.livePreAuth(orig)
	if code == "" && wire.Get(req, 90) == "" {
		code = FormatError // an extension names its original (field 90)
	}
	if code == "" && t.pan != wire.Get(req, 2) && t.PAN != Mask(wire.Get(req, 2)) {
		code = UnableToLocate
	}
	if code == "" {
		code = Approved
		if t.issuerAuth != "" && n.Issuer != nil {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			c, err := n.Issuer.Extend(ctx, t.issuerAuth)
			cancel()
			switch {
			case err != nil:
				code = IssuerDown
			default:
				code = c
			}
		} else if c, ok := n.cards[t.card]; ok && c.Status != "ACTIVE" {
			code = DoNotHonour
		}
	}
	r.ResponseCode = code
	if code == Approved {
		t.ValidUntil = n.now().Add(n.preAuthValidity())
		t.Extensions++
		r.State, r.AuthCode, r.PAN = "EXTENDED", digits(6), t.PAN
	}
	r.RRN = digits(12)
	n.record(r)
	return r
}

// complete posts a pre-authorisation (0220).
func (n *Network) complete(req *iso8583.Message) *Txn {
	orig := wire.Get(req, 37)
	amount, aerr := amountOf(req)
	n.mu.Lock()
	defer n.mu.Unlock()
	key := wire.Get(req, 41) + "|" + wire.Get(req, 11)
	if prev, ok := n.seen[key]; ok && prev.MTI == "0220" && prev.OriginalRRN == orig {
		return prev // retransmitted advice
	}
	r := &Txn{At: n.now(), MTI: "0220", STAN: wire.Get(req, 11), OriginalRRN: orig, AmountMinor: amount, State: "DECLINED", Merchant: wire.Get(req, 42)}
	t, code := n.livePreAuth(orig)
	if code == "" && (aerr != nil || amount <= 0 || amount > t.AmountMinor) {
		code = InvalidAmount
	}
	if code == "" && t.issuerAuth != "" && n.Issuer != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		if err := n.Issuer.Clear(ctx, t.issuerAuth, amount, ""); err != nil {
			code = IssuerDown
		}
		cancel()
	}
	if code == "" {
		if c, ok := n.cards[t.card]; ok && amount < t.AmountMinor { // the simulator's own cards: release the rest
			c.OutstandingMinor -= t.AmountMinor - amount
		}
		t.Completed, t.AmountMinor = true, amount
		r.State, r.PAN, r.Currency = "COMPLETED", t.PAN, t.Currency
		code = Approved
	}
	r.ResponseCode, r.RRN = code, digits(12)
	n.seen[key] = r
	n.record(r)
	return r
}
