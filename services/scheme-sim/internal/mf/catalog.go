// Package mf simulates the mutual-fund side of DIFME's MF vertical (ADR-035): a scheme catalogue, a KYC registration
// agency (KRA) lookup, the execution-only platform's order intake with the investor's mandate bounds, the fund house
// and registrar (RTA) that allot units and keep folios, NACH-style SIP debits and account-aggregator triggers.
//
// Everything here is simulated: scheme codes, NAVs, KRA answers and the RTA are fictitious and labelled so. Settlement
// is account to account (PH-EE in the cluster) into the fund house's collection account; there is no UPI and no card.
package mf

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strconv"
	"strings"
)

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
	// ISIN has the ISO 6166 shape (IN, a fictitious "SIM" issuer part, the Luhn check digit); it is not a real ISIN.
	ISIN string `json:"isin"`
	// SIDSHA256 is the hex SHA-256 of the scheme's (simulated) Scheme Information Document, served at
	// GET /mf/v1/schemes/{code}/sid. An order that names it must name the current one.
	SIDSHA256 string `json:"sid_sha256"`
}

// Catalog is the simulated scheme list (direct plans only: an execution-only platform deals in direct plans).
var Catalog = []Scheme{
	{"SIM-LC-01", "Simulated Large Cap Fund", "amc-sim-a", "Equity: Large Cap", 6, 95, 523_412_345, "direct", 100_00, true, "", ""},
	{"SIM-IDX-01", "Simulated Nifty-style Index Fund", "amc-sim-a", "Other: Index Fund", 6, 20, 198_220_000, "direct", 100_00, true, "", ""},
	{"SIM-BAF-01", "Simulated Balanced Advantage Fund", "amc-sim-b", "Hybrid: Balanced Advantage", 5, 70, 312_005_500, "direct", 500_00, true, "", ""},
	{"SIM-CB-01", "Simulated Corporate Bond Fund", "amc-sim-b", "Debt: Corporate Bond", 3, 35, 289_900_120, "direct", 500_00, true, "", ""},
	{"SIM-LIQ-01", "Simulated Liquid Fund", "amc-sim-b", "Debt: Liquid", 2, 15, 3_456_789_000, "direct", 500_00, true, "", ""},
	{"SIM-SC-01", "Simulated Small Cap Fund", "amc-sim-a", "Equity: Small Cap", 6, 75, 145_670_000, "direct", 100_00, true, "", ""},
}

func init() {
	for i := range Catalog {
		sc := &Catalog[i]
		sc.ISIN = isin(sc.Code)
		sum := sha256.Sum256([]byte(SID(*sc)))
		sc.SIDSHA256 = hex.EncodeToString(sum[:])
	}
}

// isin builds an ISIN-shaped code for a simulated scheme: "IN", "FSIM", the last five characters of the scheme code, and the
// ISO 6166 check digit (letters to numbers A=10 … Z=35, then the Luhn algorithm over the digits).
func isin(code string) string {
	body := []byte{}
	for _, c := range strings.ToUpper(code) {
		if (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') {
			body = append(body, byte(c))
		}
	}
	for len(body) < 5 {
		body = append([]byte{'0'}, body...)
	}
	base := "INFSIM" + string(body[len(body)-5:]) // 11 characters before the check digit
	return base + string('0'+byte(isinCheck(base)))
}

func isinCheck(base string) int {
	digits := ""
	for _, c := range base {
		if c >= 'A' && c <= 'Z' {
			digits += strconv.Itoa(int(c-'A') + 10)
		} else {
			digits += string(c)
		}
	}
	sum := 0
	for i := 0; i < len(digits); i++ { // from the right, doubling the rightmost digit (the check digit is appended)
		d := int(digits[len(digits)-1-i] - '0')
		if i%2 == 0 {
			d *= 2
			if d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	return (10 - sum%10) % 10
}

// SID is the scheme's simulated Scheme Information Document: the facts an investor is shown before investing. A real
// SID is the fund house's offer document; this one is generated and says so.
func SID(sc Scheme) string {
	return fmt.Sprintf("SIMULATED SCHEME INFORMATION DOCUMENT (not an offer document)\n"+
		"Scheme: %s (%s), %s plan\nFund house: %s\nCategory: %s\nRiskometer: %s\nTotal expense ratio: %d.%02d%%\n"+
		"Minimum purchase: INR %d.%02d\nNAV applicability: %s\n",
		sc.Name, sc.Code, sc.Plan, sc.AMC, sc.Category, Riskometer[sc.Riskometer], sc.ExpenseRatioBps/100, sc.ExpenseRatioBps%100,
		sc.MinOrderMinor/100, sc.MinOrderMinor%100, cutOffText(sc))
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
