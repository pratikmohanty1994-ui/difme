// Package vic plays Visa's part in agentic commerce for DIFME's card scheme: the token service calls an agent's token
// requestor makes (VTS: card enrollment, provisioned tokens, device binding with a Visa Payment Passkey, ID&V step-up)
// and Visa Intelligent Commerce itself (purchase instructions with mandates, one credential per purchase, confirmation,
// cancel). Agent PSPs (DIFME's agent-psp in front of Hyperswitch) call it exactly as they would call Visa (ADR-030).
//
// Sources, as tagged where used:
//   - [VIC-API] Visa Developer, Visa Intelligent Commerce API reference (POST /vacp/v2/credentials-for-instruction and
//     the instruction endpoints): endpoint paths, request/response field names, statuses, error body and enums.
//   - [VIC-CONCEPTS] Visa Developer, VIC Concepts and Workflows: limits (10 mandates per instruction, 50 tokens per
//     consumerId, one-time cryptograms valid 72 h, 15 per token per rolling 24 h, transactionReferenceId unique per
//     instruction, re-authentication after 7 days for non-recurring instructions, 30-day default intent expiry, 5-year
//     maximum for YEARLY recurrence), mandate terms (declineThreshold, effectiveUntilTime, recurringFrequency, preferred
//     merchant name), instruction states, the agent signature (signatureInput: created, expires, keyId, alg, nonce, tag).
//   - [VIC-V1] Visa's open toolkit (visa/ai, MIT): the v1 paths and payload shapes its client sends (v1.go).
//   - [VTS-API] Visa Token Service paths named in the VIC workflows (panEnrollments, provisionedTokens, attestation
//     options, deviceBinding, stepUpOptions method/validateOTP).
//
// Not public, so DIFME's choice (marked "unverified" where used): the mandate object's exact JSON keys, the field names
// inside the credential payload (token, cryptogram, eci, expiry), the mapping of business errors to HTTP statuses, and
// how the passkey assertion is carried in assuranceData (here: the WebAuthn PublicKeyCredential JSON of the assertion).
package vic

import (
	"errors"
	"net/http"
	"strconv"
	"time"
)

// Limits [VIC-CONCEPTS].
const (
	MaxMandatesPerInstruction = 10
	MaxTokensPerConsumer      = 50
	CryptogramLifetime        = 72 * time.Hour
	MaxCryptogramsPer24h      = 15
	// The one-time 3-digit code (DYNAMIC_CARD_SECURITY_CODE, browser channel, ADR-030): typed into a merchant's card
	// form with the token number and expiry; valid for one purchase, for a shorter time, and a few wrong codes on a
	// token void its outstanding codes (a 3-digit space can't take guessing).
	DynamicCodeLifetime      = 24 * time.Hour
	MaxWrongDynamicCodes     = 3
	ReauthAfter              = 7 * 24 * time.Hour
	StepUpWindow             = 5 * time.Minute // a passkey approval this recent counts as the cardholder present (risk step-up)
	DefaultInstructionExpiry = 30 * 24 * time.Hour
	MaxYearlyRecurrence      = 5 * 365 * 24 * time.Hour
	OpenSourceAgentID        = "11111111111" // [VIC-API] agents without a registered signing key
)

// Purchase types [VIC-API].
const (
	PurchaseHITL       = "PURCHASE_HITL"
	PurchaseAutonomous = "PURCHASE_AUTONOMOUS"
	PurchaseRecurring  = "PURCHASE_RECURRING"
)

// Instruction states [VIC-API InstructionStatus].
const (
	StatusActive    = "ACTIVE"
	StatusCompleted = "COMPLETED"
	StatusCancelled = "CANCELLED"
	StatusExpired   = "EXPIRED"
)

// Transaction statuses in confirmations [VIC-CONCEPTS workflows].
const (
	TxnApproved  = "APPROVED"
	TxnDeclined  = "DECLINED"
	TxnPending   = "PENDING"
	TxnError     = "ERROR"
	TxnCancelled = "CANCELLED"
)

// Error is the [VIC-API] error body: {reason, status, message, errorDetail}. Code/Category use the BusinessError enums
// (DECLINED|EXPIRED; VALIDATION_ERROR|AUTHORIZATION_ERROR|PROCESSING_ERROR|LIMIT_ERROR) and DetailCode the
// BusinessErrorDetail enum (CURRENCY_MISMATCH|THRESHOLD_EXCEEDED|AUTHORIZATION_EXPIRED|PROCESSING_ERROR) or a DIFME
// code where Visa names none. The HTTP status per error is DIFME's choice (unverified).
type Error struct {
	HTTP       int    `json:"-"`
	Reason     string `json:"reason"`
	Status     string `json:"status"`
	Message    string `json:"message"`
	Code       string `json:"-"`
	Category   string `json:"-"`
	DetailCode string `json:"-"`
}

func (e *Error) Error() string { return e.Reason + ": " + e.Message }

// Body is the JSON the API answers with: [VIC-API] {reason, status (the HTTP status as a string), message,
// errorDetail: [{reason, message}]}. The BusinessError code/category travel as errorDetail entries.
func (e *Error) Body() map[string]any {
	d := []map[string]string{{"reason": e.Category, "message": e.Code}}
	if e.DetailCode != "" {
		d = append([]map[string]string{{"reason": e.DetailCode, "message": e.Message}}, d...)
	}
	return map[string]any{"reason": e.Reason, "status": strconv.Itoa(e.HTTP), "message": e.Message, "errorDetail": d}
}

func invalid(msg string) *Error {
	return &Error{HTTP: http.StatusBadRequest, Reason: "invalidRequest", Status: "BAD_REQUEST", Message: msg, Code: "DECLINED", Category: "VALIDATION_ERROR"}
}

func unauthorised(msg string) *Error {
	return &Error{HTTP: http.StatusUnauthorized, Reason: "unauthorized", Status: "UNAUTHORIZED", Message: msg, Code: "DECLINED", Category: "AUTHORIZATION_ERROR"}
}

func notFound(msg string) *Error {
	return &Error{HTTP: http.StatusNotFound, Reason: "notFound", Status: "NOT_FOUND", Message: msg, Code: "DECLINED", Category: "VALIDATION_ERROR"}
}

func conflict(msg string) *Error {
	return &Error{HTTP: http.StatusConflict, Reason: "operationNotAllowed", Status: "CONFLICT", Message: msg, Code: "DECLINED", Category: "PROCESSING_ERROR"}
}

func declined(detail, msg string) *Error {
	cat := "AUTHORIZATION_ERROR"
	if detail == "THRESHOLD_EXCEEDED" || detail == "TOKEN_LIMIT" || detail == "CRYPTOGRAM_LIMIT" {
		cat = "LIMIT_ERROR"
	}
	return &Error{HTTP: http.StatusForbidden, Reason: "declined", Status: "FORBIDDEN", Message: msg, Code: "DECLINED", Category: cat, DetailCode: detail}
}

func expired(detail, msg string) *Error {
	return &Error{HTTP: http.StatusForbidden, Reason: "expired", Status: "FORBIDDEN", Message: msg, Code: "EXPIRED", Category: "AUTHORIZATION_ERROR", DetailCode: detail}
}

// ErrNotBound: a VIC credential presented at authorisation that the scheme didn't issue for an instruction.
var ErrNotBound = errors.New("credential not issued for a purchase instruction")
