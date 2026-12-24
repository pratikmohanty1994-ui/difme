// Package upisim simulates the payer bank's side of agent-initiated account-to-account mandates (ADR-040 C3), behind
// the port A2AMandateRail: a recurring mandate with variable amounts (limits per payment, per period and in total) and
// a single block debited in parts. It is a simulator: every answer carries "simulated": true, the messages are DIFME's
// own, and nothing here claims to be NPCI's behaviour. Card flows and mutual funds never use it.
//
// The rail enforces the limits the customer signed; Tazama's rule D05 (services/fraud-rules/rule-d05) then scores how
// far an instruction strays from the intent. An alert, or no verdict at all, holds the instruction until the customer
// confirms it on the trusted surface; an unconfirmed hold ends in a refusal. The rule never approves anything.
package upisim

import (
	"errors"
	"time"
)

// Kind of mandate.
type Kind string

const (
	Recurring Kind = "recurring" // variable recurring payments under limits
	Block     Kind = "block"     // one amount blocked once, debited in parts, the rest released
)

// Modes of a grant (ADR-040): who decides that an instruction runs.
const (
	Authorised    = "authorised"     // the customer confirms every instruction
	UserConsented = "user_consented" // only what is identical to the signed intent runs without a prompt
	Autonomous    = "autonomous"     // whatever rule D05 finds within the intent runs
)

// Mandate states.
const (
	Active  = "ACTIVE"
	Revoked = "REVOKED"
	Expired = "EXPIRED"
)

// Instruction states. HELD waits for the customer; SCORING is never returned to a caller.
const (
	Scoring = "SCORING"
	Held    = "HELD"
	Settled = "SETTLED"
	Refused = "REFUSED"
)

// Why an instruction was refused: the name of the limit, never the customer's balance or how far over it was.
const (
	LimitPerPayment  = "per_payment"
	LimitPerPeriod   = "per_period"
	LimitPeriodCount = "period_count"
	LimitTotal       = "total"
	LimitBlock       = "block_remaining"
	LimitWindow      = "window"
	LimitFunds       = "funds"
	LimitRevoked     = "revoked"
	LimitUnconfirmed = "not_confirmed"
)

// Limits the customer signed. PerPeriodMinor, PeriodCount and TotalMinor are required for a recurring mandate; a block
// has only PerPaymentMinor (optional) and its blocked amount.
type Limits struct {
	PerPaymentMinor int64  `json:"per_payment_minor,omitempty"`
	PerPeriodMinor  int64  `json:"per_period_minor,omitempty"`
	PeriodCount     int    `json:"period_count,omitempty"`
	Period          string `json:"period,omitempty"` // day | week | month (IST calendar)
	TotalMinor      int64  `json:"total_minor,omitempty"`
}

// Mandate as the rail keeps it. Owner and Payee are opaque references, never an account or identity number.
type Mandate struct {
	ID           string    `json:"mandate_id"`
	Kind         Kind      `json:"kind"`
	Mode         string    `json:"mode"`
	Owner        string    `json:"owner"`
	Agent        string    `json:"agent"`
	Payee        string    `json:"payee"`
	Category     string    `json:"category"`
	Currency     string    `json:"currency"`
	Limits       Limits    `json:"limits"`
	BlockMinor   int64     `json:"block_minor,omitempty"`
	NotBefore    time.Time `json:"not_before"`
	NotAfter     time.Time `json:"not_after"`
	State        string    `json:"state"`
	SettledMinor int64     `json:"settled_minor"`
	// ReleasedMinor and RemainingMinor apply to a block: settled + released + remaining = block_minor.
	ReleasedMinor  int64      `json:"released_minor,omitempty"`
	RemainingMinor int64      `json:"remaining_minor,omitempty"`
	LastUsed       *time.Time `json:"last_used,omitempty"`
	Simulated      bool       `json:"simulated"`
}

// Instruction is one payment an agent asks for under a mandate.
type Instruction struct {
	ID            string           `json:"instruction_id"`
	MandateID     string           `json:"mandate_id"`
	AmountMinor   int64            `json:"amount_minor"`
	Payee         string           `json:"payee"`
	Category      string           `json:"category"`
	Agent         string           `json:"agent"`
	Device        string           `json:"device,omitempty"`
	State         string           `json:"state"`
	Outcome       string           `json:"outcome,omitempty"` // STEP_UP_REQUIRED while HELD
	Limit         string           `json:"limit,omitempty"`   // the limit that refused it
	At            time.Time        `json:"at"`
	HoldUntil     *time.Time       `json:"hold_until,omitempty"`
	RefundedMinor int64            `json:"refunded_minor,omitempty"`
	refunds       map[string]int64 // refund id -> amount
	Simulated     bool             `json:"simulated"`
}

// Headroom is what an agent may still spend now, so it can plan without being refused.
type Headroom struct {
	MandateID          string `json:"mandate_id"`
	State              string `json:"state"`
	NextPaymentMinor   int64  `json:"next_payment_minor"` // the most one instruction may ask for now
	PeriodMinor        int64  `json:"period_minor,omitempty"`
	PeriodInstructions int    `json:"period_instructions,omitempty"`
	TotalMinor         int64  `json:"total_minor"`
	Simulated          bool   `json:"simulated"`
}

var (
	ErrNotFound = errors.New("no such mandate or instruction")
	ErrConflict = errors.New("the id was used for a different request")
	ErrState    = errors.New("the instruction is not waiting for a confirmation")
)

// Invalid is a request the rail cannot take (HTTP 422).
type Invalid string

func (e Invalid) Error() string { return string(e) }
