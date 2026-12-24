package scheme

import (
	"context"
	"crypto/des"
	"encoding/hex"
	"errors"
	"os"
	"strings"
	"testing"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/wire"
)

type fakePIN struct {
	got  []string
	fail bool
}

func (f *fakePIN) TranslatePIN(_ context.Context, blk, pan, _ string) (string, error) {
	f.got = append(f.got, blk+"|"+pan)
	if f.fail {
		return "", errors.New("module down")
	}
	return "ISSUER" + blk[:4], nil
}

// A card-present chip authorisation: entry mode, track 2 equivalent and field 55 go to the issuer; the issuer's
// field 55 (ARPC, scripts) comes back in the 0110, for approvals and declines alike. The PIN is translated to the
// issuer's key first.
func TestCardPresentChipAuthorisation(t *testing.T) {
	n := New()
	is := &fakeIssuer{code: Approved, answerICC: "910A1122334455667788" + "3030"}
	pt := &fakePIN{}
	n.Issuer, n.PIN = is, pt
	pan := "4375519999999995"
	const arqc = "9F2608AABBCCDDEEFF00119F270180"
	r, _ := n.Handle(msg(t, "0100", pan, 5000, map[int]string{18: "5411", 22: "051", 35: pan + "=31122010000099900000", 55: arqc,
		52: "0102030405060708"}))
	got := is.got[0]
	if wire.Get(r, 39) != Approved || got.EntryMode != "051" || got.MCC != "5411" || got.ICC != arqc || got.Track2 != pan+"=31122010000099900000" {
		t.Fatalf("%s %+v", wire.Get(r, 39), got)
	}
	if wire.Get(r, 55) != is.answerICC {
		t.Errorf("0110 field 55: %q", wire.Get(r, 55))
	}
	if got.PINBlock != "ISSUER0102" || len(pt.got) != 1 || pt.got[0] != "0102030405060708|"+pan {
		t.Errorf("PIN not translated: %+v %v", got, pt.got)
	}
	is.code, is.answerICC = "51", "910A99887766554433223531"
	if r, _ := n.Handle(msg(t, "0100", pan, 5000, map[int]string{22: "051", 55: arqc})); wire.Get(r, 39) != "51" || wire.Get(r, 55) != is.answerICC {
		t.Errorf("decline: %s %q", wire.Get(r, 39), wire.Get(r, 55))
	}
	is.answerICC = ""
	if r, _ := n.Handle(msg(t, "0100", pan, 5000, map[int]string{48: "CVV2:123"})); wire.Get(r, 55) != "" {
		t.Errorf("card-not-present answer with field 55")
	}
	// the module cannot translate: the issuer never sees the request
	pt.fail = true
	before := len(is.got)
	if r, _ := n.Handle(msg(t, "0100", pan, 5000, map[int]string{52: "0102030405060709"})); wire.Get(r, 39) != SystemError || len(is.got) != before {
		t.Errorf("translation failure: %s", wire.Get(r, 39))
	}
}

// Against the real security module (SCHEME_SIM_LIVE_HSM, dev keys: zpk-acq FEDCBA9876543210…, zpk 1C1C…2A2A): a PIN
// block under the acquirer's key comes out under the issuer's, same PIN.
func TestLivePINTranslation(t *testing.T) {
	u := os.Getenv("SCHEME_SIM_LIVE_HSM")
	if u == "" {
		t.Skip("SCHEME_SIM_LIVE_HSM not set")
	}
	pt, err := NewHSMPINTranslator(u, "zpk-acq:zpk")
	if err != nil {
		t.Fatal(err)
	}
	const pan = "4375510000000001"
	in := iso0(t, "FEDCBA9876543210FEDCBA9876543210", "1234", pan, true)
	out, err := pt.TranslatePIN(context.Background(), in, pan, "")
	if err != nil {
		t.Fatal(err)
	}
	if clear := iso0(t, "1C1C1C1C1C1C1C1C2A2A2A2A2A2A2A2A", out, pan, false); clear != "1234" {
		t.Fatalf("translated block holds %q", clear)
	}
	if _, err := NewHSMPINTranslator(u, "zpk"); err == nil {
		t.Error("bad spec accepted")
	}
}

// iso0 enciphers a PIN as an ISO 9564 format 0 block under a double-length key (enc), or deciphers a block back to
// the PIN.
func iso0(t *testing.T, keyHex, v, pan string, enc bool) string {
	t.Helper()
	k, _ := hex.DecodeString(keyHex)
	c, err := des.NewTripleDESCipher(append(k, k[:8]...))
	if err != nil {
		t.Fatal(err)
	}
	pp, _ := hex.DecodeString("0000" + pan[len(pan)-13:len(pan)-1])
	out := make([]byte, 8)
	if enc {
		pb, _ := hex.DecodeString(("04" + v + "FFFFFFFFFFFFFF")[:16])
		for i := range pb {
			pb[i] ^= pp[i]
		}
		c.Encrypt(out, pb)
		return strings.ToUpper(hex.EncodeToString(out))
	}
	b, _ := hex.DecodeString(v)
	c.Decrypt(out, b)
	for i := range out {
		out[i] ^= pp[i]
	}
	h := strings.ToUpper(hex.EncodeToString(out))
	return h[2 : 2+int(h[1]-'0')]
}
