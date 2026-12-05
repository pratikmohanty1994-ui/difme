package issuer

import (
	"context"
	"fmt"
	"strconv"
	"strings"
)

// Track 2 (ISO 8583 field 35) verification for card-present authorisations (ADR-026): the magstripe CVV, the chip's
// iCVV (track 2 equivalent data read from the chip, tag 57), and the dynamic codes of contactless magstripe
// transactions: dCVV (Visa-range PANs) and CVC3 (Mastercard-range PANs).
//
// Track 2: PAN '=' (or 'D') YYMM, service code (3), discretionary data. The discretionary data layout is DIFME's
// own (a test network's cards are personalised to it), not a scheme's:
//
//	magstripe (entry mode 90x / 02x) and chip track 2 equivalent (05x / 07x):
//	    PVKI(1) PVV(4) CVV(3) …   the chip's iCVV is the CVV algorithm with service code 999
//	contactless magstripe (91x), Visa-range PAN:
//	    ATC(4 hex digits) dCVV(3) …
//	contactless magstripe (91x), Mastercard-range PAN:
//	    ATC(5 decimal digits) UN(4 digits) CVC3(3: the last three of the five-digit CVC3) …
//	    The card computes the CVC3 over its static track template: the same track with zeros in the discretionary
//	    data, 'D' as separator, padded with 'F' to whole bytes.

// track2 is a parsed field 35.
type track2 struct {
	PAN, Expiry, ServiceCode, DD string
}

func parseTrack2(s string) (track2, error) {
	s = strings.ToUpper(strings.TrimSpace(strings.TrimSuffix(strings.TrimSpace(s), "?")))
	s = strings.TrimPrefix(s, ";")
	sep := strings.IndexAny(s, "=D")
	if sep < 12 || sep > 19 || len(s) < sep+8 {
		return track2{}, fmt.Errorf("%w: track 2: PAN=YYMMSSS…", ErrInvalid)
	}
	t := track2{PAN: s[:sep], Expiry: s[sep+1 : sep+5], ServiceCode: s[sep+5 : sep+8], DD: strings.TrimRight(s[sep+8:], "F")}
	if strings.Trim(t.PAN+t.Expiry+t.ServiceCode+t.DD, "0123456789") != "" {
		return track2{}, fmt.Errorf("%w: track 2: digits only", ErrInvalid)
	}
	return t, nil
}

// entry modes (field 22, first two digits)
func magstripeEntry(m string) bool     { return strings.HasPrefix(m, "90") || strings.HasPrefix(m, "02") }
func chipEntry(m string) bool          { return strings.HasPrefix(m, "05") || strings.HasPrefix(m, "07") }
func contactlessMSEntry(m string) bool { return strings.HasPrefix(m, "91") }

// trackResult is a verified track: the ATC of a contactless magstripe transaction (-1 when there is none).
type trackResult struct {
	ok  bool
	atc int
}

// verifyTrack checks field 35 against the card, by entry mode.
func (i *Issuer) verifyTrack(ctx context.Context, c Card, entryMode, raw string) (trackResult, error) {
	t, err := parseTrack2(raw)
	if err != nil {
		return trackResult{}, err
	}
	no := trackResult{atc: -1}
	if t.PAN != c.PAN || t.Expiry != c.Expiry {
		return no, nil
	}
	switch {
	case magstripeEntry(entryMode) || chipEntry(entryMode):
		if len(t.DD) < 8 {
			return no, nil
		}
		svc := t.ServiceCode
		if chipEntry(entryMode) {
			svc = "999" // iCVV: the chip's track 2 equivalent carries its own code, useless on a counterfeit stripe
		}
		ok, err := i.hsm.VerifyTrackCVV(ctx, c.PAN, t.Expiry, svc, t.DD[5:8])
		return trackResult{ok: ok, atc: -1}, err
	case contactlessMSEntry(entryMode) && strings.HasPrefix(c.PAN, "4"):
		if len(t.DD) < 7 {
			return no, nil
		}
		atc, _ := strconv.ParseUint(t.DD[:4], 16, 16)
		ok, err := i.hsm.VerifyDCVV(ctx, c.PAN, t.Expiry, t.ServiceCode, t.DD[:4], t.DD[4:7])
		return trackResult{ok: ok, atc: int(atc)}, err
	case contactlessMSEntry(entryMode) && (strings.HasPrefix(c.PAN, "5") || strings.HasPrefix(c.PAN, "2")):
		if len(t.DD) < 12 {
			return no, nil
		}
		atc, err := strconv.Atoi(t.DD[:5])
		if err != nil || atc > 0xFFFF {
			return no, nil
		}
		tmpl := t.PAN + "D" + t.Expiry + t.ServiceCode + strings.Repeat("0", len(t.DD))
		if len(tmpl)%2 == 1 {
			tmpl += "F"
		}
		ok, err := i.hsm.VerifyCVC3(ctx, c.PAN, "00", fmt.Sprintf("%04X", atc), "0000"+t.DD[5:9], tmpl, t.DD[9:12])
		return trackResult{ok: ok, atc: atc}, err
	}
	return no, nil
}
