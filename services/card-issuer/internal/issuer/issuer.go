// Package issuer is DIFME's card issuer (card management, ADR-024/025): it issues debit and credit cards, is the card
// record of truth for the ACS and the authorisation switch, and makes the issuer's authorisation decisions.
//
//   - Debit / prepaid: a Fineract savings account; an authorisation places a hold (holdAmount), clearing releases it and
//     withdraws, a reversal releases it.
//   - Credit: a Fineract multi-disbursement loan as a revolving line (ADR-025 gate): the limit is enforced here as
//     open-to-buy = limit − Fineract principal outstanding − open authorisations (Fineract's own maximum outstanding
//     balance is not revolving); clearing books a disbursement, repayments in Fineract restore the open-to-buy.
//   - Card security (ADR-026): CVV2 and dCVV2 from the security module; PINs only as encrypted blocks (ISO 9564
//     format 4 from the app, translated in the security module); no clear card secrets stored here.
package issuer

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"log/slog"
	"math/big"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Products.
const (
	Debit  = "DEBIT"
	Credit = "CREDIT"
)

// Card is the card record (no CVV2, no PIN: those exist only in the security module).
type Card struct {
	ID         string   `json:"id"`
	PAN        string   `json:"-"`
	MaskedPAN  string   `json:"maskedPan"`
	Expiry     string   `json:"expiry"` // YYMM
	Product    string   `json:"product"`
	Network    string   `json:"network,omitempty"`    // the card network it is on (networks.go); "": the default one
	Account    int64    `json:"account"`              // Fineract savings account (debit) or loan (credit)
	LimitMinor int64    `json:"limitMinor,omitempty"` // credit line
	Status     string   `json:"status"`               // ACTIVE, BLOCKED, RESTRICTED
	Holder     string   `json:"holder"`
	Channels   []string `json:"channels,omitempty"` // 3-D Secure channels: sms, email, app
	// Agent controls (ADR-030): the cardholder's own limits on AI-agent payments (token requestor type 08), on top of
	// the mandate the network checks. Nil: agent payments are treated like any other card payment.
	Agent *AgentControls `json:"agentControls,omitempty"`
	// Today's agent spend (approved authorisations, UTC day YYYYMMDD) for AgentControls.DailyMinor.
	AgentDay      string `json:"agentDay,omitempty"`
	AgentDayMinor int64  `json:"agentDayMinor,omitempty"`
	// Controls on any use of the card, and today's approved spend for Controls.DailyMinor (controls.go).
	Controls *Controls `json:"controls,omitempty"`
	Day      string    `json:"day,omitempty"`
	DayMinor int64     `json:"dayMinor,omitempty"`
	// Where 3-D Secure passcodes go (channels sms / email). Cardholder data: in the card document, in the CDE database.
	Email      string    `json:"email,omitempty"`
	Mobile     string    `json:"mobile,omitempty"` // E.164
	PVV        string    `json:"-"`                // PIN verification value (from the security module), when a PIN is set
	PendingPIN string    `json:"-"`                // a generated PIN awaiting its one-time reveal: ISO 4 block under the module's PIN key
	CreatedAt  time.Time `json:"createdAt"`
	// Renewal / reissue (renewal.go). Same PAN: the previous expiry stays valid until PrevValidUntil or the first use
	// of the new expiry. New PAN: Replaces / ReplacedBy link the cards; the old one stays valid until ValidUntil or the
	// new card's first use.
	PrevExpiry     string     `json:"prevExpiry,omitempty"`
	PrevValidUntil *time.Time `json:"prevValidUntil,omitempty"`
	Replaces       string     `json:"replaces,omitempty"`
	ReplacedBy     string     `json:"replacedBy,omitempty"`
	ValidUntil     *time.Time `json:"validUntil,omitempty"`
	FirstUsedAt    *time.Time `json:"firstUsedAt,omitempty"`
	BureauDue      bool       `json:"bureauDue,omitempty"` // the card has yet to be made (perso.go)
	Delivery       *Delivery  `json:"delivery,omitempty"`  // since the bureau got it (bureau.go)
	Virtual        bool       `json:"virtual,omitempty"`   // no plastic, now or when renewed
	// ActivationDue: since when the plastic is in the post and not yet confirmed to be in its holder's hands;
	// ActivationAsked: when they were asked about it a second time; ActivationSay: what they are yet to be told (activation.go).
	ActivationDue   *time.Time `json:"activationDue,omitempty"`
	ActivationAsked *time.Time `json:"activationAsked,omitempty"`
	ActivationSay   string     `json:"activationSay,omitempty"`
	// TokensDue: the network hasn't yet moved the replaced card's tokens (at merchants, with agents) to this one, or
	// doesn't know its new expiry yet.
	TokensDue bool `json:"tokensDue,omitempty"`
	// NoticeDue: the cardholder hasn't been told yet about this new card (notice.go); the id of the card they know of.
	NoticeDue string `json:"noticeDue,omitempty"`
	// LastATC is the highest application transaction counter (tag 9F36) cleared for this chip card: a cryptogram
	// with the same or a lower ATC is a replay and is not posted.
	LastATC int `json:"lastAtc,omitempty"`
	// PendingScripts: issuer scripts (online.go) for the card's next online chip transaction; SentScripts: those sent,
	// by script identifier (tag 9F18), until the card reports their result (tag 9F5B); ScriptLog: the last results.
	PendingScripts []string          `json:"pendingScripts,omitempty"`
	SentScripts    map[string]string `json:"sentScripts,omitempty"`
	ScriptSeq      int               `json:"scriptSeq,omitempty"`
	ScriptLog      []ScriptOutcome   `json:"scriptLog,omitempty"`
	// ChipPINBlock: the cardholder's current PIN under the issuer ZPK, kept until a PIN CHANGE script has set it as
	// the chip's offline PIN (opaque here: only the security module can read it).
	ChipPINBlock string `json:"-"`
	// PushTopic: the cardholder's app listens here (topic.go). Not in answers about the card: whoever has it can listen too.
	PushTopic string `json:"-"`
}

// Auth is an open or finished authorisation.
type Auth struct {
	ID          string        `json:"id"`
	CardID      string        `json:"cardId"`
	AmountMinor int64         `json:"amountMinor"`
	Currency    string        `json:"currency"`
	Merchant    string        `json:"merchant"`
	State       string        `json:"state"` // HELD, CLEARED, REVERSED, DECLINED, EXPIRED (a pre-authorisation that lapsed)
	Code        string        `json:"responseCode"`
	HoldRef     int64         `json:"holdRef,omitempty"` // Fineract hold transaction (debit)
	Chip        string        `json:"chip,omitempty"`    // ARQC (verified online), then at clearing TC, ARQC, AAC, INVALID or REPLAY
	ATC         int           `json:"atc,omitempty"`     // the chip's counter of an online (ARQC) authorisation
	ICC         string        `json:"icc,omitempty"`     // response field 55: tag 91 (ARPC) and issuer scripts (tag 72)
	At          time.Time     `json:"at"`
	Agent       *AgentContext `json:"agent,omitempty"` // agent-initiated (ADR-030): who asked, on what authority, which order
	// Pre-authorisation (preauth.go): completed later within ValidUntil, which a zero-amount extension restarts
	PreAuth    bool       `json:"preAuth,omitempty"`
	ValidUntil *time.Time `json:"validUntil,omitempty"`
	Extensions int        `json:"extensions,omitempty"`
}

// Ledger is the core banking system (Fineract).
type Ledger interface {
	// Debit cards (savings accounts)
	Available(ctx context.Context, savings int64) (int64, error) // minor units, holds already deducted
	Hold(ctx context.Context, savings int64, amountMinor int64, reason string) (int64, error)
	Release(ctx context.Context, savings, holdRef int64) error
	Withdraw(ctx context.Context, savings int64, amountMinor int64, note string) error
	// Credit cards (multi-disbursement loan)
	Outstanding(ctx context.Context, loan int64) (int64, error)
	Disburse(ctx context.Context, loan int64, amountMinor int64) error
}

// HSM is the security module's card functions used here.
type HSM interface {
	CVV2(ctx context.Context, pan, expiry string) (string, error)
	VerifyCVV2(ctx context.Context, pan, expiry, cvv2 string) (bool, error)
	VerifyCAVV(ctx context.Context, pan string, v CAVV) (bool, error)
	DCVV2(ctx context.Context, pan string) (string, error)
	VerifyDCVV2(ctx context.Context, pan, code string) (bool, error)
	// PINFromApp translates an ISO 9564 format 4 block (app, AES key) to format 0 under the issuer's ZPK.
	PINFromApp(ctx context.Context, pan, iso4Hex string) (string, error) // refuses weak PINs (ErrWeakPIN)
	// GeneratePIN makes a random non-weak PIN in the security module: under the ZPK (for the PVV) and as an ISO 4
	// block under the app's AES key (shown once in the app).
	GeneratePIN(ctx context.Context, pan string) (zpkBlock, appBlock string, err error)
	PVV(ctx context.Context, pan, pinBlockZPK string) (string, error)
	// VerifyAC checks a chip application cryptogram (ARQC, TC or AAC) with the module's ARQC function and returns the
	// ARPC for c.ARC (response code or CSU) when it verifies.
	VerifyAC(ctx context.Context, c chipAC) (arpc string, ok bool, err error)
	// PINChangeScript re-encrypts a PIN (ISO 0 under the issuer ZPK) for the card and MACs the PIN CHANGE command.
	PINChangeScript(ctx context.Context, c chipAC, pinBlockZPK string) (header, data, mac string, err error)
	// ScriptMAC is the MAC of an issuer script command (header with Lc, data) for the transaction of c's ARQC.
	ScriptMAC(ctx context.Context, c chipAC, command string) (string, error)
	// Track 2 codes (track.go): CVV / iCVV, dCVV (key imk-dcvv), CVC3 (key imk-cvc3).
	VerifyTrackCVV(ctx context.Context, pan, expiry, serviceCode, cvv string) (bool, error)
	VerifyDCVV(ctx context.Context, pan, expiry, serviceCode, atc, dcvv string) (bool, error)
	VerifyCVC3(ctx context.Context, pan, psn, atc, un, template, cvc3 string) (bool, error)
	// PersoBatch makes a DIFME-PERSO/1 bureau file for cards ("PAN:PSN:YYMM") in the module.
	PersoBatch(ctx context.Context, bin string, cards []string, ic IssuerCert) (string, error)
	// RevealPIN re-encrypts a pending PIN (ISO 4 block under the module's PIN key) inside the module to the app's
	// public key (X.509 SubjectPublicKeyInfo, hex): a JWE only the app can open. ErrInvalid for an unusable app key.
	RevealPIN(ctx context.Context, pan, iso4Hex, appKeyHex string) (string, error)
	VerifyPVV(ctx context.Context, pan, pinBlockZPK, pvv string) (bool, error)
}

// Response codes (ISO 8583 field 39).
const (
	Approved     = "00"
	DoNotHonour  = "05"
	InvalidCard  = "14"
	Insufficient = "51"
	Expired      = "54"
	Restricted   = "62"
	WrongPIN     = "55"
	NotActivated = "78"
	SystemError  = "96"
)

var ErrNotFound = errors.New("not found")

// Issuer holds cards and authorisations (in memory; Store persistence is the deployment's, see store.go).
type Issuer struct {
	BIN    string
	ledger Ledger
	hsm    HSM
	store  Store
	now    func() time.Time
	mu     sync.Mutex
	// Audit records security-relevant events (PIN reveal); never PINs, PANs in clear or key material.
	Audit  func(ctx context.Context, event string, attrs ...any)
	reveal *limiter
	// NewPANOnRenewal: products whose renewal / replacement gets a new PAN (default: keep the PAN).
	NewPANOnRenewal map[string]bool
	// MoveTokens asks the network to point a replaced card's tokens and agents' enrollments at its successor, valid to
	// expiry (YYMM); oldPAN = newPAN: the card has a new expiry. nil: no network. Asking twice is fine.
	MoveTokens func(ctx context.Context, oldPAN, newPAN, expiry string) error
	// Networks are the card networks cards can be issued on besides the default one (BIN, MoveTokens), by name.
	Networks map[string]CardNetwork
	// Notify tells the cardholder about a renewed or replaced card (notice.go); nil: nobody is told.
	Notify func(ctx context.Context, n Notice) error
	// GraceDays the old card stays valid after renewal (0: DefaultGraceDays).
	GraceDays int
	// PersoIssuerCert: the scheme CA's issuer public key certificate for bureau files (perso.go).
	PersoIssuerCert *IssuerCert
	// PreAuthValidity: how long a pre-authorisation holds (0: DefaultPreAuthValidity).
	PreAuthValidity time.Duration
}

func New(bin string, l Ledger, h HSM, s Store) *Issuer {
	return &Issuer{BIN: bin, ledger: l, hsm: h, store: s, now: time.Now, reveal: newLimiter(revealAttempts, revealWindow),
		Audit: func(ctx context.Context, event string, attrs ...any) {
			slog.InfoContext(ctx, "audit", append([]any{"event", event}, attrs...)...)
		}}
}

// IssueRequest opens a card on an existing Fineract account.
type IssueRequest struct {
	Product    string   `json:"product"`
	Account    int64    `json:"account"`
	LimitMinor int64    `json:"limitMinor"`
	Holder     string   `json:"holder"`
	Channels   []string `json:"channels"`
	Email      string   `json:"email,omitempty"`
	Mobile     string   `json:"mobile,omitempty"`
	Virtual    bool     `json:"virtual,omitempty"` // a number in the app only: nothing is made or posted
	Network    string   `json:"network,omitempty"` // one of Issuer.Networks; "": the default network
}

// Issued is returned once at issuance: the full PAN and CVV2 go to the card bureau / the app's secure display, never
// stored here.
type Issued struct {
	Card
	PANFull string `json:"pan"`
	CVV2    string `json:"cvv2"`
}

func (i *Issuer) Issue(ctx context.Context, r IssueRequest) (Issued, error) {
	if (r.Product != Debit && r.Product != Credit) || r.Account <= 0 || r.Holder == "" || (r.Product == Credit && r.LimitMinor <= 0) {
		return Issued{}, fmt.Errorf("%w: product DEBIT|CREDIT, account, holder and (credit) limitMinor required", ErrInvalid)
	}
	if (r.Email != "" && !strings.Contains(r.Email, "@")) || (r.Mobile != "" && !e164(r.Mobile)) {
		return Issued{}, fmt.Errorf("%w: email must be an email address, mobile an E.164 number (+ and digits)", ErrInvalid)
	}
	if _, ok := i.Networks[r.Network]; r.Network != "" && !ok {
		return Issued{}, fmt.Errorf("%w: no card network %q", ErrInvalid, r.Network)
	}
	pan := i.newPAN(ctx, r.Network)
	expiry := i.newExpiry()
	cvv2, err := i.hsm.CVV2(ctx, pan, expiry)
	if err != nil {
		return Issued{}, fmt.Errorf("security module: %w", err)
	}
	c := Card{ID: "card-" + randomDigits(12), PAN: pan, MaskedPAN: Mask(pan), Expiry: expiry, Product: r.Product, Account: r.Account,
		LimitMinor: r.LimitMinor, Status: "ACTIVE", Holder: r.Holder, Channels: r.Channels, Email: r.Email, Mobile: r.Mobile, CreatedAt: i.now(),
		Network: r.Network, Virtual: r.Virtual, BureauDue: !r.Virtual && plastic(r.Network), PushTopic: newTopic()}
	if err := i.store.PutCard(ctx, c); err != nil {
		return Issued{}, err
	}
	return Issued{Card: c, PANFull: pan, CVV2: cvv2}, nil
}

// newPAN draws an unused PAN in the issuer's BIN on a network (Luhn check digit).
func (i *Issuer) newPAN(ctx context.Context, network string) string {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.drawPAN(ctx, network)
}

// drawPAN is newPAN for a caller that holds i.mu.
func (i *Issuer) drawPAN(ctx context.Context, network string) string {
	bin := i.BIN
	if n, ok := i.Networks[network]; ok {
		bin = n.BIN
	}
	for {
		pan := luhn(bin + randomDigits(15-len(bin)))
		if _, err := i.store.CardByPAN(ctx, pan); errors.Is(err, ErrNotFound) {
			return pan
		}
	}
}

// newExpiry: five years from now (YYMM).
func (i *Issuer) newExpiry() string { return i.now().AddDate(5, 0, 0).Format("0601") }

var ErrInvalid = errors.New("invalid request")

// ErrWeakPIN: the chosen PIN is one a guesser tries first (repeated digits, a run, a common PIN).
var ErrWeakPIN = fmt.Errorf("%w: weak PIN, choose another", ErrInvalid)

// SetStatus blocks, restricts or reactivates a card.
func (i *Issuer) SetStatus(ctx context.Context, id, status string) (Card, error) {
	if status != "ACTIVE" && status != "BLOCKED" && status != "RESTRICTED" { // REPLACED is set by renewal only
		return Card{}, fmt.Errorf("%w: status ACTIVE|BLOCKED|RESTRICTED", ErrInvalid)
	}
	i.mu.Lock() // a payment at the same moment writes the same record: a block must not get lost
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Card{}, err
	}
	if status == "ACTIVE" && c.Status != "ACTIVE" && c.ReplacedBy != "" {
		return Card{}, fmt.Errorf("%w: replaced by %s: a lost or retired card stays closed", ErrInvalid, c.ReplacedBy)
	}
	c.Status = status
	return c, i.store.PutCard(ctx, c)
}

// SetPIN stores the PVV of a PIN chosen in the app (ISO 9564 format 4 block under the app's AES PIN key).
func (i *Issuer) SetPIN(ctx context.Context, id, iso4Hex string) error {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return err
	}
	block, err := i.hsm.PINFromApp(ctx, c.PAN, iso4Hex)
	if errors.Is(err, ErrWeakPIN) {
		return ErrWeakPIN
	} else if err != nil {
		return fmt.Errorf("%w: PIN block not accepted", ErrInvalid)
	}
	pvv, err := i.hsm.PVV(ctx, c.PAN, block)
	if err != nil {
		return err
	}
	c.PVV, c.PendingPIN = pvv, "" // a PIN the cardholder chose replaces any generated one not yet revealed
	c.ChipPINBlock = block        // and becomes the chip's offline PIN at its next online use
	c.PendingScripts = appendOnce(c.PendingScripts, "PIN_CHANGE")
	return i.store.PutCard(ctx, c)
}

// GeneratePIN issues a random PIN (card issuance or PIN reset): stores its PVV and keeps the PIN, as an ISO 9564
// format 4 block under the security module's PIN key, for one one-time reveal to the app (RevealPIN). Nothing that
// carries the PIN is returned here.
func (i *Issuer) GeneratePIN(ctx context.Context, id string) error {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return err
	}
	zpkBlock, appBlock, err := i.hsm.GeneratePIN(ctx, c.PAN)
	if err != nil {
		return err
	}
	if c.PVV, err = i.hsm.PVV(ctx, c.PAN, zpkBlock); err != nil {
		return err
	}
	c.PendingPIN = appBlock
	c.ChipPINBlock = zpkBlock
	c.PendingScripts = appendOnce(c.PendingScripts, "PIN_CHANGE")
	return i.store.PutCard(ctx, c)
}

// DynamicCVV2 returns the card's current dCVV2 for the app's display.
func (i *Issuer) DynamicCVV2(ctx context.Context, id string) (string, error) {
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return "", err
	}
	return i.hsm.DCVV2(ctx, c.PAN)
}

// AgentControls are what a cardholder allows AI agents to spend on the card.
type AgentControls struct {
	Off          bool     `json:"off"`                   // no agent payments at all
	AttendedOnly bool     `json:"attendedOnly"`          // only with the cardholder present (HUMAN_PRESENT)
	PerTxnMinor  int64    `json:"perTxnMinor,omitempty"` // 0: no per-purchase cap
	DailyMinor   int64    `json:"dailyMinor,omitempty"`  // 0: no daily cap
	Merchants    []string `json:"merchants,omitempty"`   // allowed merchant ids (field 42); empty: any
}

// SetAgentControls replaces the card's agent controls (nil clears them).
func (i *Issuer) SetAgentControls(ctx context.Context, id string, ac *AgentControls) (Card, error) {
	if ac != nil && (ac.PerTxnMinor < 0 || ac.DailyMinor < 0) {
		return Card{}, fmt.Errorf("%w: limits must not be negative", ErrInvalid)
	}
	i.mu.Lock() // the daily spend is updated under the same lock
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Card{}, err
	}
	c.Agent = ac
	return c, i.store.PutCard(ctx, c)
}

// agentRefusal says why the card's agent controls refuse an agent-initiated payment ("" = allowed), and the UTC day.
func (i *Issuer) agentRefusal(c Card, r AuthRequest) (why, day string) {
	day = i.now().UTC().Format("20060102")
	ac := c.Agent
	if r.TokenRequestorType != "08" || ac == nil {
		return "", day
	}
	spent := spentOn(day, c.AgentDay, c.AgentDayMinor)
	switch {
	case ac.Off:
		return "agent payments are off for this card", day
	case ac.AttendedOnly && r.AgentTransaction != "HUMAN_PRESENT":
		return "agent payments only with the cardholder present", day
	case ac.PerTxnMinor > 0 && r.AmountMinor > ac.PerTxnMinor:
		return "above the per-purchase agent limit", day
	case ac.DailyMinor > 0 && spent+r.AmountMinor > ac.DailyMinor:
		return "above the daily agent limit", day
	case len(ac.Merchants) > 0 && !slices.Contains(ac.Merchants, strings.TrimSpace(r.Merchant)):
		return "merchant not allowed for agent payments", day
	}
	return "", day
}

// CAVV is the cryptographic part of a 3-D Secure proof of the issuer's own ACS and what it was made over.
type CAVV struct {
	CAVV   string `json:"cavv"`
	UPN    string `json:"upn"`
	AuthRC string `json:"authrc"` // 1 challenge passed, 2 frictionless; the network checks its own attempts (7) itself
	SFARC  string `json:"sfarc"`
}

// AuthRequest is the switch's authorisation request to the issuer.
type AuthRequest struct {
	PAN         string `json:"pan"`
	Expiry      string `json:"expiry,omitempty"`
	AmountMinor int64  `json:"amountMinor"`
	Currency    string `json:"currency"`
	Merchant    string `json:"merchant"`
	MCC         string `json:"mcc,omitempty"`      // merchant category (field 18)
	CVV2        string `json:"cvv2,omitempty"`     // static or dynamic (dCVV2)
	CAVV        *CAVV  `json:"cavv,omitempty"`     // 3-D Secure, from a network that has no copy of the issuer's key
	PINBlock    string `json:"pinBlock,omitempty"` // ISO 9564 format 0 under the issuer ZPK (already translated by the network)
	// Card present (ADR-026): POS entry mode (field 22), chip data with the ARQC (field 55, hex) and track 2 or the
	// chip's track 2 equivalent (field 35).
	EntryMode string `json:"entryMode,omitempty"`
	ICC       string `json:"icc,omitempty"`
	Track2    string `json:"track2,omitempty"`
	// Agent-initiated (ADR-030), from the network: token requestor type 08 (AI agent), HUMAN_PRESENT |
	// HUMAN_NOT_PRESENT | MACHINE, and the cardholder's order intent. The network has already checked the purchase
	// against the cardholder's mandate (merchant, amount, single use).
	TokenRequestorType string `json:"tokenRequestorType,omitempty"`
	AgentTransaction   string `json:"agentTransaction,omitempty"`
	OrderIntent        string `json:"orderIntent,omitempty"`
	TokenRequestorID   string `json:"tokenRequestorId,omitempty"`
	AgentProviderID    string `json:"agentProviderId,omitempty"`
	AgentID            string `json:"agentId,omitempty"`
	OrderID            string `json:"orderId,omitempty"`
	InstructionID      string `json:"agentInstructionId,omitempty"`
	// PreAuth: a pre-authorisation (field 25 = 06): held until completed, reversed or lapsed (preauth.go)
	PreAuth bool `json:"preAuth,omitempty"`
	// NetworkToken: the network says a token of the card paid (at a merchant, by an agent), not the card itself
	NetworkToken bool `json:"networkToken,omitempty"`
}

// AgentContext is what the network told the issuer about an agent purchase, kept on the authorisation for servicing
// and disputes (the order and the intent are the evidence).
type AgentContext struct {
	Transaction   string `json:"transaction"`
	Intent        string `json:"intent,omitempty"`
	RequestorID   string `json:"tokenRequestorId,omitempty"`
	ProviderID    string `json:"agentProviderId,omitempty"`
	AgentID       string `json:"agentId,omitempty"`
	OrderID       string `json:"orderId,omitempty"`
	InstructionID string `json:"instructionId,omitempty"`
}

// Authorise decides and, when approved, reserves the funds (debit hold / credit open-to-buy). A chip request whose
// ARQC verified gets the ARPC for the decision and any issuer scripts in Auth.ICC (online.go).
func (i *Issuer) Authorise(ctx context.Context, r AuthRequest) (Auth, error) {
	var ch *onlineChip
	trackATC := -1
	a, err := i.authoriseOne(ctx, r, &ch, &trackATC)
	if err != nil {
		return a, err
	}
	if a.CardID != "" && r.ICC != "" {
		i.scriptResults(ctx, a.CardID, r.ICC) // results of scripts sent in an earlier response
	}
	if ch != nil {
		if err := i.chipResponse(ctx, &a, ch); err != nil {
			slog.ErrorContext(ctx, "authorisation: chip response", "auth", a.ID, "err", err)
			if a.State == "HELD" {
				_, _ = i.Reverse(ctx, a.ID)
			}
			a.State, a.Code, a.ICC = "DECLINED", SystemError, ""
			return a, i.store.PutAuth(ctx, a)
		}
	}
	if trackATC >= 0 && a.Code == Approved { // contactless magstripe: the dynamic code's counter is used up
		i.mu.Lock()
		defer i.mu.Unlock()
		if c, err := i.store.Card(ctx, a.CardID); err == nil && trackATC > c.LastATC {
			c.LastATC = trackATC
			if err := i.store.PutCard(ctx, c); err != nil {
				return a, err
			}
		}
	}
	return a, nil
}

// authoriseOne is the decision; it reports a verified ARQC (chOut) and a contactless magstripe ATC (trackOut).
func (i *Issuer) authoriseOne(ctx context.Context, r AuthRequest, chOut **onlineChip, trackOut *int) (Auth, error) {
	a := Auth{ID: "auth-" + randomDigits(12), AmountMinor: r.AmountMinor, Currency: r.Currency, Merchant: r.Merchant, State: "DECLINED", At: i.now()}
	decline := func(code string) (Auth, error) { a.Code = code; return a, i.store.PutAuth(ctx, a) }
	sysErr := func(where string, err error) (Auth, error) {
		slog.Error("authorisation: system error", "auth", a.ID, "step", where, "err", err)
		return decline(SystemError)
	}
	if r.TokenRequestorType == "08" {
		a.Agent = &AgentContext{Transaction: r.AgentTransaction, Intent: r.OrderIntent, RequestorID: r.TokenRequestorID, ProviderID: r.AgentProviderID,
			AgentID: r.AgentID, OrderID: r.OrderID, InstructionID: r.InstructionID}
		slog.InfoContext(ctx, "authorisation: agent-initiated", "auth", a.ID, "agentTransaction", r.AgentTransaction,
			"intent", r.OrderIntent, "agent", r.AgentID, "provider", r.AgentProviderID, "order", r.OrderID, "merchant", r.Merchant, "amountMinor", r.AmountMinor)
	}
	c, err := i.store.CardByPAN(ctx, r.PAN)
	if errors.Is(err, ErrNotFound) {
		a.Code = InvalidCard
		return a, nil
	} else if err != nil {
		return a, err
	}
	a.CardID = c.ID
	if r.ICC != "" { // online chip: the ARQC first, so that even a decline answers the card (ARPC, scripts)
		ch, ok, err := i.arqc(ctx, c.PAN, r.ICC, r.AmountMinor)
		switch {
		case errors.Is(err, ErrInvalid):
			slog.InfoContext(ctx, "authorisation: chip data refused", "auth", a.ID, "err", err)
			return decline(DoNotHonour)
		case err != nil:
			return sysErr("ARQC", err)
		case !ok:
			slog.WarnContext(ctx, "authorisation: ARQC missing or does not verify", "auth", a.ID, "card", c.ID)
			return decline(DoNotHonour)
		case ch.atc <= c.LastATC:
			slog.WarnContext(ctx, "authorisation: ARQC reuses a used ATC (replay or cloned card)", "auth", a.ID, "card", c.ID, "atc", ch.atc)
			return decline(DoNotHonour)
		}
		*chOut = ch
	}
	if r.Track2 != "" {
		t, err := i.verifyTrack(ctx, c, r.EntryMode, r.Track2)
		switch {
		case errors.Is(err, ErrInvalid):
			return decline(DoNotHonour)
		case err != nil:
			return sysErr("track 2", err)
		case !t.ok:
			slog.InfoContext(ctx, "authorisation: track 2 code does not verify", "auth", a.ID, "card", c.ID, "entryMode", r.EntryMode)
			return decline(DoNotHonour)
		case t.atc >= 0 && t.atc <= c.LastATC:
			slog.WarnContext(ctx, "authorisation: contactless code reuses a used ATC", "auth", a.ID, "card", c.ID, "atc", t.atc)
			return decline(DoNotHonour)
		}
		*trackOut = t.atc
	}
	expiry, viaPrev := c.Expiry, false // which of the card's expiries this request presents (renewal.go)
	if r.Expiry != "" && r.Expiry == c.PrevExpiry && r.Expiry != c.Expiry {
		if c.PrevValidUntil == nil || i.now().After(*c.PrevValidUntil) {
			return decline(Expired)
		}
		expiry, viaPrev = c.PrevExpiry, true
	}
	switch {
	case r.AmountMinor <= 0:
		return decline("13")
	case c.Status == "BLOCKED" || c.Status == "REPLACED":
		return decline(DoNotHonour)
	case c.Status == "RESTRICTED":
		return decline(Restricted)
	case c.ReplacedBy != "" && c.ValidUntil != nil && i.now().After(*c.ValidUntil):
		return decline(Expired) // replaced card past its grace date
	case expiry < i.now().Format("0601") || (r.Expiry != "" && r.Expiry != expiry):
		return decline(Expired)
	}
	newUsed := !viaPrev && r.Expiry != "" // presented the current expiry
	if r.CVV2 != "" {
		ok, err := i.hsm.VerifyCVV2(ctx, c.PAN, expiry, r.CVV2)
		if err == nil && ok && !viaPrev {
			newUsed = true
		}
		if err == nil && !ok && r.Expiry == "" && c.PrevExpiry != "" && c.PrevValidUntil != nil && !i.now().After(*c.PrevValidUntil) {
			ok, err = i.hsm.VerifyCVV2(ctx, c.PAN, c.PrevExpiry, r.CVV2) // the previous card's CVV2 within its grace
		}
		if err == nil && !ok {
			ok, err = i.hsm.VerifyDCVV2(ctx, c.PAN, r.CVV2)
		}
		if err != nil {
			return sysErr("card security code", err)
		}
		if !ok {
			return decline(DoNotHonour)
		}
	}
	if v := r.CAVV; v != nil {
		if v.AuthRC != "1" && v.AuthRC != "2" {
			return decline(DoNotHonour)
		}
		ok, err := i.hsm.VerifyCAVV(ctx, c.PAN, *v)
		if err != nil {
			return sysErr("3-D Secure", err)
		}
		if !ok {
			return decline(DoNotHonour)
		}
	}
	if r.PINBlock != "" {
		if c.PVV == "" {
			return decline(WrongPIN)
		}
		ok, err := i.hsm.VerifyPVV(ctx, c.PAN, r.PINBlock, c.PVV)
		if err != nil {
			return sysErr("PIN", err)
		}
		if !ok {
			return decline(WrongPIN)
		}
	}
	thisPlastic := !viaPrev && (r.Expiry != "" || c.PrevExpiry == "" || c.PrevValidUntil == nil || i.now().After(*c.PrevValidUntil))
	i.mu.Lock() // one decision at a time per issuer: open-to-buy must not be spent twice
	defer i.mu.Unlock()
	if c, err = i.store.Card(ctx, c.ID); err != nil { // the controls and the daily spend as of now, under the lock
		return sysErr("card", err)
	}
	if c.Status != "ACTIVE" { // blocked while this payment was being checked
		return decline(DoNotHonour)
	}
	if c.ActivationDue != nil && !r.NetworkToken && thisPlastic {
		// its chip and its PIN together: only its holder has both, as the PIN never travels with the card
		if r.ICC == "" || r.PINBlock == "" {
			slog.InfoContext(ctx, "authorisation: the card is not activated", "auth", a.ID, "card", c.ID)
			return decline(NotActivated)
		}
		if c, err = i.activated(ctx, c, "chip and PIN"); err != nil {
			return sysErr("activation", err)
		}
	}
	why, day := i.agentRefusal(c, r)
	if code, why := c.Controls.refusal(r, spentOn(day, c.Day, c.DayMinor)); code != "" {
		slog.InfoContext(ctx, "authorisation: refused by the card's controls", "auth", a.ID, "card", c.ID, "why", why)
		return decline(code)
	}
	if why != "" {
		slog.InfoContext(ctx, "authorisation: refused by the cardholder's agent controls", "auth", a.ID, "card", c.ID, "why", why)
		return decline(Restricted)
	}
	switch c.Product {
	case Debit:
		avail, err := i.ledger.Available(ctx, c.Account)
		if err != nil {
			return sysErr("available balance", err)
		}
		if avail < r.AmountMinor {
			return decline(Insufficient)
		}
		ref, err := i.ledger.Hold(ctx, c.Account, r.AmountMinor, "card auth "+a.ID)
		if err != nil {
			return sysErr("hold", err)
		}
		a.HoldRef = ref
	case Credit:
		otb, err := i.openToBuy(ctx, c)
		if err != nil {
			return sysErr("open to buy", err)
		}
		if otb < r.AmountMinor {
			return decline(Insufficient)
		}
	}
	a.State, a.Code = "HELD", Approved
	if r.PreAuth {
		until := i.now().Add(i.preAuthValidity())
		a.PreAuth, a.ValidUntil = true, &until
	}
	if err := i.store.PutAuth(ctx, a); err != nil {
		return a, err
	}
	byAgent := r.TokenRequestorType == "08" && c.Agent != nil
	if byAgent || c.Controls != nil { // count today's spend (a reversal doesn't give it back)
		if byAgent {
			c.AgentDay, c.AgentDayMinor = day, spentOn(day, c.AgentDay, c.AgentDayMinor)+r.AmountMinor
		}
		if c.Controls != nil {
			c.Day, c.DayMinor = day, spentOn(day, c.Day, c.DayMinor)+r.AmountMinor
		}
		if err := i.store.PutCard(ctx, c); err != nil {
			slog.ErrorContext(ctx, "daily spend not recorded", "card", c.ID, "err", err)
		}
	}
	// a token pays with the new card from the day it is made, long before it is in the cardholder's hand: only the card
	// itself in use ends the validity of the one it replaces
	if !r.NetworkToken && (c.FirstUsedAt == nil || (newUsed && c.PrevExpiry != "")) {
		i.firstUse(ctx, c.ID, newUsed)
	}
	return a, nil
}

// OpenToBuy for a credit card: limit − principal outstanding in Fineract − open authorisations.
func (i *Issuer) openToBuy(ctx context.Context, c Card) (int64, error) {
	out, err := i.ledger.Outstanding(ctx, c.Account)
	if err != nil {
		return 0, err
	}
	var held int64
	for _, id := range []string{c.ID, c.Replaces, c.ReplacedBy} { // a reissued card shares the line with the card it replaces
		if id == "" {
			continue
		}
		h, err := i.store.HeldTotal(ctx, id)
		if err != nil {
			return 0, err
		}
		held += h
	}
	return c.LimitMinor - out - held, nil
}

// OpenToBuy is the public form (card id).
func (i *Issuer) OpenToBuy(ctx context.Context, id string) (int64, error) {
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return 0, err
	}
	if c.Product != Credit {
		return i.ledger.Available(ctx, c.Account)
	}
	return i.openToBuy(ctx, c)
}

// Clear posts a held authorisation to the ledger (presentment / capture), for its amount or less.
func (i *Issuer) Clear(ctx context.Context, authID string, amountMinor int64) (Auth, error) {
	return i.ClearPresentment(ctx, authID, amountMinor, "")
}

// ClearPresentment is Clear with the presentment's chip data (field 55, hex; empty for card-not-present). With chip
// data the card's cryptogram is verified first: a TC or ARQC that verifies is posted; an AAC (the card declined) or a
// cryptogram that does not verify is not posted, the authorisation stays held and is marked for review (Chip).
func (i *Issuer) ClearPresentment(ctx context.Context, authID string, amountMinor int64, field55 string) (Auth, error) {
	i.mu.Lock()
	defer i.mu.Unlock()
	a, err := i.store.Auth(ctx, authID)
	if err != nil {
		return Auth{}, err
	}
	if a.State != "HELD" || amountMinor <= 0 || amountMinor > a.AmountMinor {
		return a, fmt.Errorf("%w: only a held authorisation, for at most its amount", ErrInvalid)
	}
	if a.PreAuth && !i.live(a) {
		return a, fmt.Errorf("%w: the pre-authorisation lapsed on %s", ErrInvalid, a.ValidUntil.Format(time.RFC3339))
	}
	c, err := i.store.Card(ctx, a.CardID)
	if err != nil {
		return a, err
	}
	if field55 != "" {
		kind, atc, err := i.verifyChip(ctx, c.PAN, field55)
		if err != nil {
			return a, err
		}
		sameTxn := a.Chip == "ARQC" && atc == a.ATC // the TC of the transaction whose ARQC was approved online
		if (kind == "TC" || kind == "ARQC") && atc <= c.LastATC && !sameTxn {
			kind = "REPLAY" // genuine cryptogram, but its counter was already used: a replayed or cloned transaction
		}
		a.Chip = kind
		if kind == "INVALID" || kind == "AAC" || kind == "REPLAY" {
			if err := i.store.PutAuth(ctx, a); err != nil {
				return a, err
			}
			slog.Warn("clearing: chip cryptogram refused", "auth", a.ID, "card", c.ID, "chip", kind)
			return a, fmt.Errorf("%w: chip cryptogram %s: not posted, held for review", ErrInvalid, map[string]string{"INVALID": "does not verify", "AAC": "is an AAC (declined by the card)", "REPLAY": "reuses an ATC already cleared"}[kind])
		}
		c.LastATC = atc
		applyScriptResults(&c, field55, i.now())
		if err := i.store.PutCard(ctx, c); err != nil {
			return a, err
		}
	}
	switch c.Product {
	case Debit:
		if err := i.ledger.Release(ctx, c.Account, a.HoldRef); err != nil {
			return a, err
		}
		if err := i.ledger.Withdraw(ctx, c.Account, amountMinor, "card "+c.MaskedPAN+" "+a.Merchant); err != nil {
			// the hold is already released: put it back, so the authorisation stays HELD with its funds and a reversal
			// releases it again instead of failing on a hold that no longer exists
			if ref, herr := i.ledger.Hold(ctx, c.Account, a.AmountMinor, "card auth "+a.ID); herr == nil {
				a.HoldRef = ref
				_ = i.store.PutAuth(ctx, a)
			} else {
				slog.Error("clearing: withdrawal failed and the hold could not be restored", "auth", a.ID, "err", herr)
			}
			slog.Warn("clearing: withdrawal failed", "auth", a.ID, "card", c.ID, "err", err)
			return a, err
		}
	case Credit:
		if err := i.ledger.Disburse(ctx, c.Account, amountMinor); err != nil {
			return a, err
		}
	}
	a.State, a.AmountMinor = "CLEARED", amountMinor
	return a, i.store.PutAuth(ctx, a)
}

// Reverse cancels a held authorisation.
func (i *Issuer) Reverse(ctx context.Context, authID string) (Auth, error) {
	i.mu.Lock()
	defer i.mu.Unlock()
	a, err := i.store.Auth(ctx, authID)
	if err != nil {
		return Auth{}, err
	}
	if a.State != "HELD" {
		return a, fmt.Errorf("%w: not a held authorisation", ErrInvalid)
	}
	c, err := i.store.Card(ctx, a.CardID)
	if err != nil {
		return a, err
	}
	if c.Product == Debit {
		if err := i.ledger.Release(ctx, c.Account, a.HoldRef); err != nil {
			return a, err
		}
	}
	a.State = "REVERSED"
	return a, i.store.PutAuth(ctx, a)
}

// CardByPAN serves the ACS (card management lookup).
func (i *Issuer) CardByPAN(ctx context.Context, pan string) (Card, error) {
	return i.store.CardByPAN(ctx, pan)
}

func (i *Issuer) Card(ctx context.Context, id string) (Card, error) { return i.store.Card(ctx, id) }

// Mask keeps the first 6 and last 4 digits.
func Mask(pan string) string {
	if len(pan) < 10 {
		return "****"
	}
	return pan[:6] + "******" + pan[len(pan)-4:]
}

func randomDigits(n int) string {
	out := make([]byte, n)
	for k := range out {
		d, _ := rand.Int(rand.Reader, big.NewInt(10))
		out[k] = byte('0' + d.Int64())
	}
	return string(out)
}

func luhn(s string) string {
	sum := 0
	for k := len(s) - 1; k >= 0; k-- {
		d := int(s[k] - '0')
		if (len(s)-k)%2 == 1 {
			d *= 2
			if d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	return s + strconv.Itoa((10-sum%10)%10)
}

// e164 reports whether s is an E.164 number (+ and 8-15 digits).
func e164(s string) bool {
	return len(s) >= 9 && len(s) <= 16 && s[0] == '+' && isDigits(s[1:])
}
