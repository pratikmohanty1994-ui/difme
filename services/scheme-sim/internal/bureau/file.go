package bureau

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"
)

// The bureau's side of the DIFME-PERSO/1 file (services/hsm PersoFile.java describes the format). An error names the line
// or the field, never its value: errors go to the issuer and into logs.

const format = "DIFME-PERSO/1"

// File is a checked file: the check value of its transport key, and its cards.
type File struct {
	KCV   string
	Cards []Card
}

// Card is one record: its keys, still under the transport key, or what is wrong with it.
type Card struct {
	Err  error
	keys map[string]string
}

type record map[string]string

func parseRecord(line string) (string, record, error) {
	f := strings.Split(line, "|")
	r := record{}
	for _, kv := range f[1:] {
		k, v, ok := strings.Cut(kv, "=")
		if _, twice := r[k]; !ok || k == "" || twice {
			return "", nil, errors.New("a field without a name, or twice")
		}
		r[k] = v
	}
	return f[0], r, nil
}

// Parse checks the file as a whole (an error: none of it can be made), then each card by itself.
func Parse(file string, now time.Time) (File, error) {
	body, trailer, ok := cutLastLine(file)
	if !ok {
		return File{}, errors.New("truncated file")
	}
	typ, trl, err := parseRecord(trailer)
	if err != nil || typ != "TRL" {
		return File{}, errors.New("no trailer")
	}
	sum := sha256.Sum256([]byte(body))
	if subtle.ConstantTimeCompare([]byte(strings.ToUpper(hex.EncodeToString(sum[:]))), []byte(trl["SHA256"])) != 1 {
		return File{}, errors.New("digest mismatch")
	}
	lines := strings.Split(strings.TrimSuffix(body, "\n"), "\n")
	typ, hdr, err := parseRecord(lines[0])
	if err != nil || typ != "HDR" || hdr["FORMAT"] != format {
		return File{}, errors.New("not a " + format + " file")
	}
	if trl["COUNT"] != strconv.Itoa(len(lines)-1) {
		return File{}, errors.New("record count mismatch")
	}
	for _, k := range []string{"ISSUER", "KEK_KCV", "CA_INDEX", "ISSUER_CERT", "ISSUER_EXP"} {
		if hdr[k] == "" {
			return File{}, fmt.Errorf("header without %s", k)
		}
	}
	out, seen := File{KCV: hdr["KEK_KCV"]}, map[string]bool{}
	for n, l := range lines[1:] {
		typ, r, err := parseRecord(l)
		if err != nil || typ != "CARD" || r["SEQ"] != strconv.Itoa(n+1) {
			return File{}, fmt.Errorf("line %d: not the card record due there", n+2)
		}
		c := Card{keys: map[string]string{"mkAc": r["MK_AC"], "mkSmi": r["MK_SMI"], "mkSmc": r["MK_SMC"], "iccKey": r["ICC_KEY"]}}
		if seen[r["PAN"]+r["PSN"]] {
			c.Err = errors.New("the card is twice in the file")
		} else {
			c.Err = check(r, hdr["ISSUER"], now)
		}
		seen[r["PAN"]+r["PSN"]] = true
		out.Cards = append(out.Cards, c)
	}
	return out, nil
}

// cutLastLine splits the file before its last line, which ends with a newline like all others.
func cutLastLine(file string) (body, last string, ok bool) {
	rest, ok := strings.CutSuffix(file, "\n")
	i := strings.LastIndexByte(rest, '\n')
	if !ok || i < 0 {
		return "", "", false
	}
	return rest[:i+1], rest[i+1:], true
}

// check is what a bureau can tell from a record without its keys.
func check(r record, issuer string, now time.Time) error {
	digits := func(k string, n int) bool { return len(r[k]) == n && strings.Trim(r[k], "0123456789") == "" }
	isHex := func(k string) bool { _, err := hex.DecodeString(r[k]); return err == nil && r[k] != "" }
	exp, err := time.Parse("0601", r["EXP"])
	switch {
	case len(r["PAN"]) < 12 || len(r["PAN"]) > 19 || !digits("PAN", len(r["PAN"])) || !luhn(r["PAN"]) || !strings.HasPrefix(r["PAN"], issuer):
		return errors.New("PAN: not a card number of the issuer")
	case err != nil || !exp.AddDate(0, 1, 0).After(now):
		return errors.New("EXP: not a date to come")
	case !digits("PSN", 2) || !digits("SVC", 3) || !digits("ICVV", 3):
		return errors.New("PSN, SVC or ICVV: digits missing")
	case !isHex("ICC_CERT") || !isHex("ICC_EXP") || !isHex("SAD") || !isHex("SSAD"):
		return errors.New("the chip's certificate or signed data is missing")
	}
	for _, k := range []string{"MK_AC", "MK_SMI", "MK_SMC", "ICC_KEY"} {
		if r[k] == "" {
			return errors.New(k + ": missing")
		}
	}
	return nil
}

func luhn(pan string) bool {
	sum := 0
	for i := range len(pan) {
		d := int(pan[len(pan)-1-i] - '0')
		if i%2 == 1 {
			if d *= 2; d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	return sum%10 == 0
}
