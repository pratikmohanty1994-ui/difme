package mf

import (
	"crypto/sha256"
	"fmt"
	"slices"
)

// Bounds are the limits an investor's mandate puts on orders an agent places for them (verticals/mf-invest).
type Bounds struct {
	MandateID          string   `json:"mandate_id"`
	AllowedCategories  []string `json:"allowed_categories"`
	MaxSEBIRiskometer  int      `json:"max_sebi_riskometer"`
	MaxExpenseRatioBps int      `json:"max_expense_ratio_bps"`
	MaxOrderMinor      int64    `json:"max_order_minor"`
	MonthlyCapMinor    int64    `json:"monthly_cap_minor"`
	LockedNomineeHash  string   `json:"locked_nominee_hash,omitempty"`
}

// Valid reports whether the bounds are complete enough to act on.
func (b Bounds) Valid() error {
	switch {
	case b.MandateID == "":
		return fmt.Errorf("mandate_id required")
	case len(b.AllowedCategories) == 0:
		return fmt.Errorf("allowed_categories required")
	case b.MaxSEBIRiskometer < 1 || b.MaxSEBIRiskometer > 6:
		return fmt.Errorf("max_sebi_riskometer: 1-6")
	case b.MaxExpenseRatioBps <= 0, b.MaxOrderMinor <= 0, b.MonthlyCapMinor <= 0:
		return fmt.Errorf("max_expense_ratio_bps, max_order_minor and monthly_cap_minor must be positive")
	}
	return nil
}

// Check is the execution-only platform's gate for an agent's order under a mandate: every reason it fails, or nil.
// spentThisMonth is what the mandate already placed in the calendar month; nomineeHash is the order's nominee digest.
func Check(b Bounds, s Scheme, amountMinor, spentThisMonth int64, nomineeHash string) []string {
	var why []string
	if s.Plan != "direct" {
		why = append(why, "only direct plans")
	}
	if !slices.Contains(b.AllowedCategories, s.Category) {
		why = append(why, fmt.Sprintf("category %q not allowed by the mandate", s.Category))
	}
	if s.Riskometer > b.MaxSEBIRiskometer {
		why = append(why, fmt.Sprintf("riskometer %s above the mandate's %s", Riskometer[s.Riskometer], Riskometer[b.MaxSEBIRiskometer]))
	}
	if s.ExpenseRatioBps > b.MaxExpenseRatioBps {
		why = append(why, fmt.Sprintf("expense ratio %d bps above %d", s.ExpenseRatioBps, b.MaxExpenseRatioBps))
	}
	if amountMinor < s.MinOrderMinor {
		why = append(why, fmt.Sprintf("below the scheme minimum %d", s.MinOrderMinor))
	}
	if amountMinor > b.MaxOrderMinor {
		why = append(why, fmt.Sprintf("order %d above the mandate's %d", amountMinor, b.MaxOrderMinor))
	}
	if spentThisMonth+amountMinor > b.MonthlyCapMinor {
		why = append(why, fmt.Sprintf("monthly cap %d would be exceeded (%d placed)", b.MonthlyCapMinor, spentThisMonth))
	}
	if b.LockedNomineeHash != "" && nomineeHash != b.LockedNomineeHash {
		why = append(why, "nominee differs from the one locked in the mandate")
	}
	return why
}

// KRAStatus is the simulated KRA's answer for a person (by salted digest; never a PAN or an Aadhaar number).
// About one in eight is ON_HOLD (the KRA's "KYC on hold": no new investment until it is fixed).
func KRAStatus(subject string) string {
	h := sha256.Sum256([]byte("kra-sim:" + subject))
	switch {
	case h[0]%8 == 0:
		return "ON_HOLD"
	case h[0]%8 == 1:
		return "REGISTERED"
	default:
		return "VALIDATED"
	}
}

// Units allotted for an amount at a NAV (both scaled by 10^4 in the NAV): units × 10^4, rounded down.
func Units(amountMinor, navX4 int64) int64 {
	return amountMinor * 10_000 * 10_000 / navX4
}
