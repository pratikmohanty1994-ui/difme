// Package mf simulates the mutual-fund side of DIFME's MF vertical (ADR-035): a scheme catalogue, a KYC registration
// agency (KRA) lookup, the execution-only platform's order intake with the investor's mandate bounds, the fund house
// and registrar (RTA) that allot units and keep folios, NACH-style SIP debits and account-aggregator triggers.
//
// Everything here is simulated: scheme codes, NAVs, KRA answers and the RTA are fictitious and labelled so. Settlement
// is account to account (PH-EE in the cluster) into the fund house's collection account; there is no UPI and no card.
package mf

// Riskometer levels as SEBI's product-labelling riskometer names them (six levels, 1 = Low … 6 = Very High).
var Riskometer = []string{"", "Low", "Low to Moderate", "Moderate", "Moderately High", "High", "Very High"}

// Scheme is one direct-plan scheme. NAVx4 is the NAV in paise per unit times 10^4 (₹523.41 = 52341 paise = 523_410_000).
type Scheme struct {
	Code            string `json:"code"`
	Name            string `json:"name"`
	AMC             string `json:"amc"`
	Category        string `json:"category"`
	Riskometer      int    `json:"riskometer"`
	ExpenseRatioBps int    `json:"expense_ratio_bps"`
	NAVx4           int64  `json:"nav_paise_x1e4"`
	Plan            string `json:"plan"`
	MinOrderMinor   int64  `json:"min_order_minor"`
	Simulated       bool   `json:"simulated"`
}

// Catalog is the simulated scheme list (direct plans only: an execution-only platform deals in direct plans).
var Catalog = []Scheme{
	{"SIM-LC-01", "Simulated Large Cap Fund", "amc-sim-a", "Equity: Large Cap", 6, 95, 523_412_345, "direct", 100_00, true},
	{"SIM-IDX-01", "Simulated Nifty-style Index Fund", "amc-sim-a", "Other: Index Fund", 6, 20, 198_220_000, "direct", 100_00, true},
	{"SIM-BAF-01", "Simulated Balanced Advantage Fund", "amc-sim-b", "Hybrid: Balanced Advantage", 5, 70, 312_005_500, "direct", 500_00, true},
	{"SIM-CB-01", "Simulated Corporate Bond Fund", "amc-sim-b", "Debt: Corporate Bond", 3, 35, 289_900_120, "direct", 500_00, true},
	{"SIM-LIQ-01", "Simulated Liquid Fund", "amc-sim-b", "Debt: Liquid", 2, 15, 3_456_789_000, "direct", 500_00, true},
	{"SIM-SC-01", "Simulated Small Cap Fund", "amc-sim-a", "Equity: Small Cap", 6, 75, 145_670_000, "direct", 100_00, true},
}

// Find returns the scheme with this code.
func Find(code string) (Scheme, bool) {
	for _, s := range Catalog {
		if s.Code == code {
			return s, true
		}
	}
	return Scheme{}, false
}

// CollectionAccount is the fund house's collection account at the bank (a Fineract account the A2A transfer pays into).
func CollectionAccount(amc string) string { return amc + "-collection" }
