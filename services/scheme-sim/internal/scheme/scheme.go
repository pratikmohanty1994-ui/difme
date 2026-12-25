// Package scheme simulates a card network with its issuers for DIFME's dev and verification clusters: it answers
// ISO 8583 authorisations, purchases, reversals and echo tests against a card ledger (limit, outstanding, expiry,
// status), with switchable issuer outages. Test cards only: no real card data belongs here.
package scheme

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"log/slog"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/moov-io/iso8583"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/threeds"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/wire"
)

// Response codes used (ISO 8583:1987 field 39).
const (
	Approved         = "00"
	DoNotHonour      = "05"
	InvalidAmount    = "13"
	InvalidCard      = "14"
	UnableToLocate   = "25"
	FormatError      = "30"
	InsufficientFund = "51"
	ExpiredCard      = "54"
	Restricted       = "62"
	IssuerDown       = "91"
	Duplicate        = "94"
	SystemError      = "96"
)

// Card is one test card at its issuer.
type Card struct {
	PAN              string `json:"pan"`
	Expiry           string `json:"expiry"` // YYMM
	LimitMinor       int64  `json:"limitMinor"`
	OutstandingMinor int64  `json:"outstandingMinor"`
	Status           string `json:"status"` // ACTIVE, BLOCKED, RESTRICTED
	Holder           string `json:"holder,omitempty"`
	// 3-D Secure authentication channels the cardholder enrolled (ADR-027): "sms", "email", "app" (DIFME app, out of band)
	Channels []string `json:"channels,omitempty"`
}

// Txn is one processed message, kept for the admin API (PAN masked).
type Txn struct {
	At           time.Time `json:"at"`
	MTI          string    `json:"mti"`
	PAN          string    `json:"pan"`
	AmountMinor  int64     `json:"amountMinor"`
	Currency     string    `json:"currency"`
	MCC          string    `json:"mcc,omitempty"`
	Merchant     string    `json:"merchant,omitempty"`
	Agent        string    `json:"agent,omitempty"`     // agent-initiated (ADR-030): the VIC instruction
	MIT          string    `json:"mit,omitempty"`       // merchant-initiated on stored credentials: the first payment's RRN
	MITReason    string    `json:"mitReason,omitempty"` // field 63: why it is merchant-initiated (re-authorisation)
	agent        *AgentInfo
	reported     bool   // its commerce event went to the VIC role
	STAN         string `json:"stan"`
	RRN          string `json:"rrn"`
	AuthCode     string `json:"authCode,omitempty"`
	ResponseCode string `json:"responseCode"`
	State        string `json:"state"`                 // AUTHORISED, DECLINED, REVERSED, REFUNDED (a refund credit)
	OriginalRRN  string `json:"originalRrn,omitempty"` // refunds: the purchase they credit back
	ECI          string `json:"eci,omitempty"`         // 3-D Secure: 05 authenticated (CAVV verified), 06 attempt
	// Pre-authorisations (preauth.go): open until ValidUntil (extensions restart it), then completed (0220) or not
	PreAuth    bool      `json:"preAuth,omitempty"`
	ValidUntil time.Time `json:"validUntil,omitempty"`
	Extensions int       `json:"extensions,omitempty"`
	Completed  bool      `json:"completed,omitempty"`

	pan           string // the full number presented (a card's or its token's), never serialised
	card          string // the card's number behind it: reversals, completions and refunds find the card by it, not by the mask
	issuerAuth    string // the issuer host's authorisation id (cards held by card-issuer)
	icc           string // the issuer's field 55 for the response (ARPC, issuer scripts)
	refundedMinor int64  // purchases: total credited back so far
}

// Network is the simulated scheme plus issuers. Safe for concurrent use.
// AgentCredentials is the Visa Intelligent Commerce role (ADR-030): for a token cryptogram it says whether it is an agent
// credential issued for a purchase instruction and, if so, enforces the instruction (merchant, amount, single use) and
// names the token requestor to detokenise under.
type AgentCredentials interface {
	AgentAuthorize(token, cryptogram, merchantName, merchantID string, amountMinor int64) (AgentInfo, bool, error)
}

// AgentOutcomes is told how each agent credential fared at authorisation (commerce events, ADR-030); the VIC role
// implements it. Called once per decided authorisation, off the network's lock.
type AgentOutcomes interface {
	AgentOutcome(info AgentInfo, o Outcome)
}

// Outcome is an authorisation's result as the network saw it.
type Outcome struct {
	ResponseCode, AuthCode, RRN, Currency, Merchant string
	AmountMinor                                     int64
}

// AgentInfo describes an agent credential's purchase (ADR-030), forwarded to the issuer: the token was requested by an
// AI agent (token requestor type 08), whether the cardholder confirmed this purchase (HUMAN_PRESENT) or the agent
// bought within a mandate (HUMAN_NOT_PRESENT), and the order intent.
type AgentInfo struct {
	Requestor     string // the agent PSP's token requestor id: the token is detokenised under it
	InstructionID string
	Transaction   string // HUMAN_PRESENT | HUMAN_NOT_PRESENT | MACHINE
	Intent        string // the mandate's description
	Verified      bool   // the credential itself was the proof (a one-time code): the token vault checks no cryptogram
	AgentID       string // the registered agent the instruction was made for
	Provider      string // the agent provider (the company running the agent), from the agent's registration
	OrderID       string // the purchase's transactionReferenceId: the merchant's order
}

// TokenRequestorAIAgent is the token requestor type of a token requested by an AI agent.
const TokenRequestorAIAgent = "08"

type Network struct {
	Tokens *tokens.Vault    // network tokens (ADR-024): swapped for the card number before the issuer sees them
	VIC    AgentCredentials // agent credentials (ADR-030); nil: none issued
	// Issuer is the issuer host for cards the network does not hold itself (card-issuer, ADR-024): it decides,
	// holds the funds and clears; nil means only the simulator's own test cards exist.
	Issuer Issuer
	// IssuerChecksCAVV: the network has no copy of the issuer's key, so the issuer checks the CAVVs its ACS made; the
	// network checks only the attempts CAVVs of its own directory server.
	IssuerChecksCAVV bool
	// HSM verifies 3-D Secure CAVVs (ADR-027); nil means CAVV payments cannot be verified and are declined (91).
	HSM threeds.HSM
	// PIN translates PIN blocks (field 52) from the acquirer's zone key to the issuer's (pin.go); nil: forwarded as
	// they are (acquirer and issuer share the ZPK).
	PIN PINTranslator
	// Keys makes new acquirer zone PIN keys on request (0800, field 70 = 161: dynamic key exchange, ADR-031); nil: the
	// network answers key-change requests with 12.
	Keys ZoneKeys
	// PreAuthValidity: how long a pre-authorisation stays open (0: DefaultPreAuthValidity).
	PreAuthValidity time.Duration
	keyGen          atomic.Int64
	atns            map[string]bool // PAN|ATN of accepted CAVVs: each authentication pays once
	mu              sync.Mutex
	cards           map[string]*Card
	down            map[string]bool // BIN (first 6) -> issuer unavailable
	byRRN           map[string]*Txn // approved authorisations by RRN (for reversals)
	seen            map[string]*Txn // terminal|STAN -> answer, for retransmissions
	log             []*Txn
	now             func() time.Time
	keep            int
}

func New() *Network {
	return &Network{Tokens: tokens.New(), atns: map[string]bool{}, cards: map[string]*Card{}, down: map[string]bool{}, byRRN: map[string]*Txn{}, seen: map[string]*Txn{},
		now: time.Now, keep: 10_000}
}

// PutCard adds or replaces a test card.
func (n *Network) PutCard(c Card) error {
	if len(c.PAN) < 12 || len(c.PAN) > 19 || strings.Trim(c.PAN, "0123456789") != "" {
		return errors.New("pan must be 12-19 digits")
	}
	if len(c.Expiry) != 4 || strings.Trim(c.Expiry, "0123456789") != "" {
		return errors.New("expiry must be YYMM")
	}
	if c.LimitMinor < 0 || c.OutstandingMinor < 0 {
		return errors.New("limit and outstanding can't be negative")
	}
	switch c.Status {
	case "":
		c.Status = "ACTIVE"
	case "ACTIVE", "BLOCKED", "RESTRICTED":
	default:
		return errors.New("status must be ACTIVE, BLOCKED or RESTRICTED")
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	cc := c
	n.cards[c.PAN] = &cc
	return nil
}

// Card returns a copy of a card.
func (n *Network) Card(pan string) (Card, bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	c, ok := n.cards[pan]
	if !ok {
		return Card{}, false
	}
	return *c, true
}

// SetIssuerDown switches an issuer (by BIN) off or on: its cards then get 91.
func (n *Network) SetIssuerDown(bin string, down bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.down[bin] = down
}

// Transactions returns the newest processed messages first.
func (n *Network) Transactions(limit int) []Txn {
	n.mu.Lock()
	defer n.mu.Unlock()
	out := []Txn{}
	for i := len(n.log) - 1; i >= 0 && len(out) < limit; i-- {
		out = append(out, *n.log[i])
	}
	return out
}

// Mask keeps the BIN and last four digits.
func Mask(pan string) string {
	if len(pan) < 10 {
		return "****"
	}
	return pan[:6] + strings.Repeat("*", len(pan)-10) + pan[len(pan)-4:]
}

// Handle answers one request message (0100, 0200, 0400, 0800) with its response.
func (n *Network) Handle(req *iso8583.Message) (*iso8583.Message, error) {
	mti, err := req.GetMTI()
	if err != nil {
		return nil, err
	}
	resp := iso8583.NewMessage(wire.Spec)
	for _, f := range []int{2, 3, 4, 7, 11, 12, 13, 18, 22, 37, 41, 42, 49} { // echo the identifying fields
		if v := wire.Get(req, f); v != "" {
			_ = resp.Field(f, v)
		}
	}
	switch mti {
	case "0800":
		resp.MTI("0810")
		if code := wire.Get(req, 70); code != "" {
			_ = resp.Field(70, code)
		}
		if wire.Get(req, 70) == "161" { // new key: the next zone PIN key, under the ZMK (48: key:check value, 53: generation)
			_ = resp.Field(39, n.keyChange(resp))
			return resp, nil
		}
		_ = resp.Field(39, Approved)
		return resp, nil
	case "0220": // completion of a pre-authorisation
		resp.MTI("0230")
		t := n.complete(req)
		_ = resp.Field(37, t.RRN)
		_ = resp.Field(39, t.ResponseCode)
		return resp, nil
	case "0100", "0200":
		if a, _ := amountOf(req); mti == "0100" && isPreAuth(req) && a == 0 { // zero-amount extension
			resp.MTI("0110")
			t := n.extend(req)
			_ = resp.Field(37, t.RRN)
			if t.AuthCode != "" {
				_ = resp.Field(38, t.AuthCode)
			}
			_ = resp.Field(39, t.ResponseCode)
			return resp, nil
		}
		if mti == "0100" {
			resp.MTI("0110")
		} else {
			resp.MTI("0210")
		}
		var t *Txn
		if strings.HasPrefix(wire.Get(req, 3), "20") { // processing code 20xxxx: refund (credit to the card)
			t = n.refund(req, mti)
		} else {
			t = n.authorise(req, mti)
		}
		if t.RRN != "" {
			_ = resp.Field(37, t.RRN)
		}
		if t.AuthCode != "" {
			_ = resp.Field(38, t.AuthCode)
		}
		_ = resp.Field(39, t.ResponseCode)
		if t.icc != "" {
			_ = resp.Field(55, t.icc)
		}
		return resp, nil
	case "0400", "0420":
		resp.MTI(map[string]string{"0400": "0410", "0420": "0430"}[mti])
		_ = resp.Field(39, n.reverse(req))
		return resp, nil
	default:
		return nil, fmt.Errorf("unsupported MTI %s", mti)
	}
}

// keyChange answers a dynamic key exchange request: a new zone PIN key from the network's module, sent under the zone
// master key (field 48 "<key under ZMK>:<check value>") with its generation (field 53), which the acquirer then puts in
// field 53 of every message whose PIN block is under that key.
func (n *Network) keyChange(resp *iso8583.Message) string {
	if n.Keys == nil {
		return "12"
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	gen := n.keyGen.Add(1)
	wrapped, kcv, err := n.Keys.NewZoneKey(ctx, gen)
	if err != nil {
		slog.Error("zone key exchange", "err", err)
		return SystemError
	}
	if err := resp.Field(48, wrapped+":"+kcv); err != nil {
		return SystemError
	}
	if err := resp.Field(53, fmt.Sprintf("%016d", gen)); err != nil {
		return SystemError
	}
	slog.Info("zone PIN key issued", "generation", gen, "kcv", kcv)
	return Approved
}

// zoneKeyOf is the acquirer zone key a request's PIN block is under: its generation in field 53, or "" (the default).
func (n *Network) zoneKeyOf(req *iso8583.Message) string {
	if n.Keys == nil {
		return ""
	}
	g, err := strconv.ParseInt(strings.TrimLeft(wire.Get(req, 53), "0"), 10, 64)
	if err != nil || g <= 0 {
		return ""
	}
	return n.Keys.Label(g)
}

func (n *Network) authorise(req *iso8583.Message, mti string) *Txn {
	pan, stan, term := wire.Get(req, 2), wire.Get(req, 11), wire.Get(req, 41)
	amount, aerr := strconv.ParseInt(strings.TrimLeft(wire.Get(req, 4), "0")+"0", 10, 64)
	amount /= 10 // the appended 0 keeps "" and "000…" parseable
	// 3-D Secure: field 48 "CAVV:<authenticationValue>" on a card number. The security module is called before the
	// lock (a network call); replay is checked under it.
	var cavv *threeds.CAVV
	var cavvErr error
	var forIssuer *CAVVParts
	if f48 := wire.Get(req, 48); strings.HasPrefix(f48, "CAVV:") && !tokens.IsToken(pan) {
		c, err := threeds.Decode(strings.TrimPrefix(f48, "CAVV:"))
		if n.IssuerChecksCAVV && err == nil && c.Result != threeds.ResultAttempt {
			cavv, forIssuer = &c, &CAVVParts{CAVV: c.CVV, UPN: c.UPN(), AuthRC: c.AuthRC(), SFARC: c.SFARC()}
		} else if n.HSM == nil {
			cavvErr = errNoHSM
		} else {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			c, err := threeds.Verify(ctx, n.HSM, pan, strings.TrimPrefix(f48, "CAVV:"))
			cancel()
			cavv, cavvErr = &c, err
		}
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	key := term + "|" + stan
	if prev, ok := n.seen[key]; ok && prev.PAN == Mask(pan) && prev.AmountMinor == amount {
		return prev // retransmission: same answer, no second hold
	}
	t := &Txn{At: n.now(), MTI: mti, PAN: Mask(pan), AmountMinor: amount, Currency: wire.Get(req, 49), MCC: wire.Get(req, 18),
		Merchant: wire.Get(req, 42), STAN: stan, State: "DECLINED"}
	t.pan = pan
	// A network token: check it (status, requestor = merchant field 42, cryptogram in field 48) and swap in the card
	// number; the response keeps the token (field 2 is echoed from the request).
	var tokenErr error
	if tokens.IsToken(pan) {
		var real string
		requestor := strings.TrimSpace(wire.Get(req, 42)) // field 42 is space-padded to 15 (the acquirer's merchant id)
		if n.VIC != nil {
			// an agent credential is the agent PSP's token, presented by the merchant: the instruction decides
			n.mu.Unlock()
			info, bound, err := n.VIC.AgentAuthorize(pan, wire.Get(req, 48), strings.TrimSpace(wire.Get(req, 43)), strings.TrimSpace(wire.Get(req, 42)), amount)
			n.mu.Lock()
			if bound {
				t.Agent, t.agent = "VIC "+info.InstructionID, &info
				if err != nil {
					tokenErr = fmt.Errorf("%w: %v", tokens.ErrCryptogram, err)
				}
				requestor = info.Requestor
			}
		}
		f62 := strings.TrimSpace(wire.Get(req, 62))
		switch {
		case tokenErr != nil:
		case t.agent != nil && t.agent.Verified: // a one-time code, checked by the VIC role: status and requestor only
			real, tokenErr = n.Tokens.Resolve(pan, requestor)
		case wire.Get(req, 48) == "" && f62 != "":
			// a merchant-initiated payment on stored credentials: no cryptogram, the network transaction id (RRN) of
			// an earlier approved payment on this token, at this merchant
			real, tokenErr = n.Tokens.Resolve(pan, requestor)
			if orig, ok := n.byRRN[f62]; tokenErr == nil && (!ok || (orig.pan != pan && orig.pan != real) || strings.TrimSpace(orig.Merchant) != requestor) {
				tokenErr = fmt.Errorf("%w: network transaction id %s does not name an approved payment on this token here", tokens.ErrCryptogram, f62)
			}
			if tokenErr == nil {
				t.MIT = f62
			}
		default:
			real, tokenErr = n.Tokens.Detokenize(pan, requestor, amount, wire.Get(req, 48))
		}
		if tokenErr == nil {
			pan = real
		}
	}
	reauthCode := ""
	if tokenErr == nil && wire.Get(req, 63) != "" {
		reauthCode = n.reauthorises(t, req, mti, pan, amount)
	}
	t.card = pan
	down := len(pan) >= 6 && n.down[pan[:6]]
	c, ok := n.cards[pan]
	if ok && forIssuer != nil {
		cavvErr = threeds.ErrCryptogram // the simulator's own test card: no issuer to ask
	}
	if !ok && !down && n.Issuer != nil && tokenErr == nil && reauthCode == "" && cavvErr == nil && stan != "" && pan != "" && aerr == nil && amount > 0 &&
		!(cavv != nil && n.atns[pan+"|"+strconv.FormatUint(uint64(cavv.ATN), 10)]) {
		return n.viaIssuer(t, key, req, mti, pan, amount, cavv, forIssuer)
	}
	switch {
	case stan == "" || pan == "" || aerr != nil:
		t.ResponseCode = FormatError
	case errors.Is(tokenErr, tokens.ErrUnknown):
		t.ResponseCode = InvalidCard
	case errors.Is(tokenErr, tokens.ErrNotActive), errors.Is(tokenErr, tokens.ErrDomain):
		t.ResponseCode = Restricted
	case tokenErr != nil: // cryptogram missing, invalid or replayed
		t.ResponseCode = DoNotHonour
	case reauthCode != "":
		t.ResponseCode = reauthCode
	case errors.Is(cavvErr, errNoHSM):
		t.ResponseCode = IssuerDown
	case cavvErr != nil && !errors.Is(cavvErr, threeds.ErrFormat) && !errors.Is(cavvErr, threeds.ErrCryptogram):
		t.ResponseCode = IssuerDown // security module unreachable
	case cavvErr != nil: // malformed or forged CAVV
		t.ResponseCode = DoNotHonour
	case cavv != nil && n.atns[pan+"|"+strconv.FormatUint(uint64(cavv.ATN), 10)]:
		t.ResponseCode = DoNotHonour // CAVV replayed: the authentication was already used
	case amount <= 0:
		t.ResponseCode = InvalidAmount
	case down:
		t.ResponseCode = IssuerDown
	case !ok:
		t.ResponseCode = InvalidCard
	case c.Status == "BLOCKED":
		t.ResponseCode = DoNotHonour
	case c.Status == "RESTRICTED":
		t.ResponseCode = Restricted
	case c.Expiry < n.now().Format("0601"):
		t.ResponseCode = ExpiredCard
	case wire.Get(req, 14) != "" && wire.Get(req, 14) != c.Expiry && !tokens.IsToken(t.pan):
		t.ResponseCode = ExpiredCard // expiry presented doesn't match the card (a token payment carries the token's)
	case c.LimitMinor-c.OutstandingMinor < amount:
		t.ResponseCode = InsufficientFund
	default:
		c.OutstandingMinor += amount
		t.ResponseCode, t.State, t.AuthCode = Approved, "AUTHORISED", digits(6)
		if cavv != nil {
			n.atns[pan+"|"+strconv.FormatUint(uint64(cavv.ATN), 10)] = true
			t.ECI = fmt.Sprintf("%02d", cavv.ECI)
		}
	}
	t.RRN = digits(12)
	if t.State == "AUTHORISED" {
		n.byRRN[t.RRN] = t
		n.markPreAuth(t, req, mti)
	}
	n.seen[key] = t
	n.record(t)
	return t
}

var errNoHSM = errors.New("no security module for CAVV")

// viaIssuer asks the issuer host for the decision (caller holds n.mu). 0200 purchases are cleared at once.
func (n *Network) viaIssuer(t *Txn, key string, req *iso8583.Message, mti, pan string, amount int64, cavv *threeds.CAVV, forIssuer *CAVVParts) *Txn {
	ir := IssuerRequest{PAN: pan, Expiry: wire.Get(req, 14), AmountMinor: amount, Currency: wire.Get(req, 49), Merchant: wire.Get(req, 42),
		MCC: wire.Get(req, 18), CAVV: forIssuer}
	if tokens.IsToken(t.pan) {
		ir.NetworkToken = true
		ir.Expiry = "" // field 14 is the token's expiry, not the card's: the network checked the token, the issuer checks the card
	}
	if a := t.agent; a != nil { // agent-initiated (ADR-030): the issuer sees who asked and on what authority
		ir.TokenRequestorType, ir.AgentTransaction, ir.OrderIntent = TokenRequestorAIAgent, a.Transaction, a.Intent
		ir.TokenRequestorID, ir.AgentProviderID, ir.AgentID, ir.OrderID, ir.InstructionID = a.Requestor, a.Provider, a.AgentID, a.OrderID, a.InstructionID
	}
	// a one-time code in the CVV2 position is the network's own credential, already proved (like a token cryptogram):
	// it is not the card's CVV2 and is never forwarded
	if f48 := wire.Get(req, 48); strings.HasPrefix(f48, "CVV2:") && (t.agent == nil || !t.agent.Verified) {
		ir.CVV2 = strings.TrimPrefix(f48, "CVV2:")
	}
	ir.EntryMode, ir.ICC, ir.Track2 = wire.Get(req, 22), wire.Get(req, 55), wire.Get(req, 35)
	ir.PreAuth = mti == "0100" && isPreAuth(req)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if pb := wire.Get(req, 52); pb != "" {
		ir.PINBlock = strings.ToUpper(pb)
		if n.PIN != nil {
			blk, err := n.PIN.TranslatePIN(ctx, ir.PINBlock, pan, n.zoneKeyOf(req))
			if err != nil {
				slog.Error("PIN translation", "err", err)
				t.ResponseCode, t.RRN = SystemError, digits(12)
				n.seen[key] = t
				n.record(t)
				return t
			}
			ir.PINBlock = blk
		}
	}
	ans, err := n.Issuer.Authorise(ctx, ir)
	code, id := ans.Code, ans.ID
	t.icc = ans.ICC // answered to the card whatever the decision
	switch {
	case err != nil:
		t.ResponseCode = IssuerDown
	case code != Approved:
		t.ResponseCode = code
	default:
		t.ResponseCode, t.State, t.AuthCode, t.issuerAuth = Approved, "AUTHORISED", digits(6), id
		if mti == "0200" {
			// Field 55 (card-present chip): card-issuer verifies the TC/ARQC before posting and refuses it otherwise.
			if err := n.Issuer.Clear(ctx, id, amount, wire.Get(req, 55)); err != nil {
				slog.Warn("clearing at the issuer failed: reversing", "auth", id, "err", err)
				if rerr := n.Issuer.Reverse(ctx, id); rerr != nil {
					slog.Warn("reversal at the issuer failed", "auth", id, "err", rerr)
				}
				code := IssuerDown
				if errors.Is(err, ErrIssuerRefused) {
					code = "05" // refused by the issuer (e.g. chip cryptogram does not verify), not unavailable
				}
				t.ResponseCode, t.State, t.AuthCode = code, "DECLINED", ""
			}
		}
		if t.State == "AUTHORISED" && cavv != nil {
			n.atns[pan+"|"+strconv.FormatUint(uint64(cavv.ATN), 10)] = true
			t.ECI = fmt.Sprintf("%02d", cavv.ECI)
		}
	}
	t.RRN = digits(12)
	if t.State == "AUTHORISED" {
		n.byRRN[t.RRN] = t
		n.markPreAuth(t, req, mti)
	}
	n.seen[key] = t
	n.record(t)
	return t
}

// markPreAuth opens an approved 0100 pre-authorisation's validity (caller holds n.mu).
func (n *Network) markPreAuth(t *Txn, req *iso8583.Message, mti string) {
	if mti == "0100" && isPreAuth(req) {
		t.PreAuth, t.ValidUntil = true, n.now().Add(n.preAuthValidity())
	}
}

// refund credits part or all of an earlier approved purchase back to its card: field 37 carries the purchase's RRN,
// field 2 must be that purchase's card, and the credits on one purchase never add up to more than it.
func (n *Network) refund(req *iso8583.Message, mti string) *Txn {
	pan, stan, term, orig := wire.Get(req, 2), wire.Get(req, 11), wire.Get(req, 41), wire.Get(req, 37)
	amount, aerr := strconv.ParseInt(strings.TrimLeft(wire.Get(req, 4), "0")+"0", 10, 64)
	amount /= 10
	n.mu.Lock()
	defer n.mu.Unlock()
	key := term + "|" + stan
	if prev, ok := n.seen[key]; ok && prev.PAN == Mask(pan) && prev.AmountMinor == amount {
		return prev // retransmission: same answer, no second credit
	}
	t := &Txn{At: n.now(), MTI: mti, PAN: Mask(pan), AmountMinor: amount, Currency: wire.Get(req, 49), Merchant: wire.Get(req, 42),
		STAN: stan, OriginalRRN: orig, State: "DECLINED", pan: pan}
	p, ok := n.byRRN[orig]
	switch {
	case stan == "" || pan == "" || orig == "" || aerr != nil:
		t.ResponseCode = FormatError
	case !ok || p.pan != pan:
		t.ResponseCode = UnableToLocate
	case p.State != "AUTHORISED":
		t.ResponseCode = DoNotHonour // reversed purchases have nothing left to refund
	case amount <= 0 || p.refundedMinor+amount > p.AmountMinor:
		t.ResponseCode = InvalidAmount
	default:
		p.refundedMinor += amount
		if c, ok := n.cards[p.card]; ok {
			c.OutstandingMinor -= amount
			if c.OutstandingMinor < 0 {
				c.OutstandingMinor = 0
			}
		}
		t.ResponseCode, t.State, t.AuthCode = Approved, "REFUNDED", digits(6)
	}
	t.RRN = digits(12)
	n.seen[key] = t
	n.record(t)
	return t
}

func (n *Network) reverse(req *iso8583.Message) string {
	rrn := wire.Get(req, 37)
	n.mu.Lock()
	defer n.mu.Unlock()
	t, ok := n.byRRN[rrn]
	r := &Txn{At: n.now(), MTI: "0400", RRN: rrn, STAN: wire.Get(req, 11), State: "DECLINED"}
	if !ok {
		r.ResponseCode = UnableToLocate
		n.record(r)
		return UnableToLocate
	}
	if t.State == "REVERSED" {
		r.ResponseCode = Approved // already reversed: idempotent
		n.record(r)
		return Approved
	}
	if t.Completed {
		r.ResponseCode = InvalidTransaction // a completed pre-authorisation is refunded, not voided
		n.record(r)
		return InvalidTransaction
	}
	if t.issuerAuth != "" && n.Issuer != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		err := n.Issuer.Reverse(ctx, t.issuerAuth)
		cancel()
		if err != nil {
			r.ResponseCode = IssuerDown
			n.record(r)
			return IssuerDown
		}
	}
	if c, ok := n.cards[t.card]; ok {
		c.OutstandingMinor -= t.AmountMinor - t.refundedMinor // what a refund already credited isn't released twice
		if c.OutstandingMinor < 0 {
			c.OutstandingMinor = 0
		}
	}
	t.State = "REVERSED"
	r.PAN, r.AmountMinor, r.ResponseCode, r.State = t.PAN, t.AmountMinor, Approved, "REVERSED"
	n.record(r)
	return Approved
}

func (n *Network) record(t *Txn) {
	if o, ok := n.VIC.(AgentOutcomes); ok && t.agent != nil && !t.reported { // commerce event (ADR-030), off the lock
		t.reported = true
		info, out := *t.agent, Outcome{ResponseCode: t.ResponseCode, AuthCode: t.AuthCode, RRN: t.RRN, Currency: t.Currency, Merchant: t.Merchant, AmountMinor: t.AmountMinor}
		go o.AgentOutcome(info, out)
	}
	n.log = append(n.log, t)
	if len(n.log) > n.keep {
		n.log = n.log[len(n.log)-n.keep:]
	}
	if len(n.seen) > 4*n.keep {
		n.seen = map[string]*Txn{}
	}
}

func digits(k int) string {
	var b [8]byte
	_, _ = rand.Read(b[:])
	v := binary.BigEndian.Uint64(b[:])
	s := strconv.FormatUint(v, 10)
	for len(s) < k {
		s = "0" + s
	}
	return s[len(s)-k:]
}
