package scheme

import (
	"context"
	"errors"
	"fmt"
	"testing"

	"github.com/moov-io/iso8583"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/threeds"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/threeds/threedstest"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/wire"
)

type fakeIssuer struct {
	got       []IssuerRequest
	code      string
	cleared   []string
	reversed  []string
	icc       []string
	refuse    bool   // Clear answers like card-issuer refusing a chip cryptogram
	answerICC string // field 55 of the issuer's answer
	down      bool
	extended  []string
	extCode   string // the issuer's answer to an extension ("" = 00)
}

func (f *fakeIssuer) Extend(_ context.Context, id string) (string, error) {
	f.extended = append(f.extended, id)
	if f.extCode != "" {
		return f.extCode, nil
	}
	return Approved, nil
}

func (f *fakeIssuer) Authorise(_ context.Context, r IssuerRequest) (IssuerAnswer, error) {
	if f.down {
		return IssuerAnswer{}, errors.New("down")
	}
	f.got = append(f.got, r)
	return IssuerAnswer{Code: f.code, ID: fmt.Sprintf("auth-%d", len(f.got)), ICC: f.answerICC}, nil
}
func (f *fakeIssuer) Clear(_ context.Context, id string, _ int64, icc string) error {
	f.icc = append(f.icc, icc)
	if f.refuse {
		return fmt.Errorf("%w: chip cryptogram", ErrIssuerRefused)
	}
	f.cleared = append(f.cleared, id)
	return nil
}
func (f *fakeIssuer) Reverse(_ context.Context, id string) error {
	f.reversed = append(f.reversed, id)
	return nil
}

func msg(t *testing.T, mti, pan string, amount int64, extra map[int]string) *iso8583.Message {
	stan++
	m := iso8583.NewMessage(wire.Spec)
	m.MTI(mti)
	f := map[int]string{2: pan, 3: "000000", 4: fmt.Sprintf("%012d", amount), 11: fmt.Sprintf("%06d", stan), 41: "TERM0001", 42: "MERCHANT01", 49: "356"}
	for k, v := range extra {
		f[k] = v
	}
	for id, v := range f {
		if err := m.Field(id, v); err != nil {
			t.Fatal(id, err)
		}
	}
	return m
}

// The second network has no copy of the issuer's key (ADR-018): the issuer checks its own CAVVs, the network its attempts.
func TestIssuerChecksItsOwnCAVVs(t *testing.T) {
	ctx, own, issuers := context.Background(), threedstest.New(), &threedstest.HSM{Key: "1123456789ABCDEFFEDCBA9876543210"}
	is := &fakeIssuer{code: Approved}
	n := New()
	n.HSM, n.Issuer, n.IssuerChecksCAVV = own, is, true
	pay := func(pan string, h threeds.HSM, result int) (string, string) {
		t.Helper()
		v, _, err := threeds.Build(ctx, h, pan, result, 0)
		if err != nil {
			t.Fatal(err)
		}
		return n.authorise(msg(t, "0100", pan, 1000, map[int]string{48: "CAVV:" + v}), "0100").ResponseCode, v
	}
	const pan = "9356900000000028"
	code, v := pay(pan, issuers, threeds.ResultChallenge)
	want, _ := threeds.Decode(v)
	if code != Approved || len(is.got) != 1 || is.got[0].CAVV == nil || *is.got[0].CAVV != (CAVVParts{want.CVV, want.UPN(), "1", "00"}) {
		t.Fatalf("%s %+v", code, is.got)
	}
	if again := n.authorise(msg(t, "0100", pan, 1000, map[int]string{48: "CAVV:" + v}), "0100"); again.ResponseCode != DoNotHonour || len(is.got) != 1 {
		t.Errorf("a CAVV pays once: %s", again.ResponseCode)
	}
	if code, _ := pay(pan, own, threeds.ResultAttempt); code != Approved || is.got[1].CAVV != nil {
		t.Errorf("the network's own attempt: %s", code)
	}
	if code, _ := pay(pan, issuers, threeds.ResultAttempt); code != DoNotHonour || len(is.got) != 2 {
		t.Errorf("an attempt nobody here made: %s", code)
	}
	n.PutCard(Card{PAN: "9356900000000010", Expiry: "3012", LimitMinor: 5000})
	if code, _ := pay("9356900000000010", issuers, threeds.ResultChallenge); code != DoNotHonour {
		t.Errorf("a CAVV nobody can check: %s", code)
	}
}

func TestIssuerHostDecidesForItsCards(t *testing.T) {
	n := New()
	is := &fakeIssuer{code: Approved}
	n.Issuer = is
	pan := "4375519999999995"
	r, _ := n.Handle(msg(t, "0100", pan, 5000, map[int]string{48: "CVV2:123", 52: "0102030405060708", 14: "3012"}))
	if wire.Get(r, 39) != Approved || len(is.got) != 1 || is.got[0].CVV2 != "123" || is.got[0].PINBlock != "0102030405060708" || is.got[0].Expiry != "3012" {
		t.Fatalf("%s %+v", wire.Get(r, 39), is.got)
	}
	if len(is.cleared) != 0 {
		t.Fatal("an authorisation (0100) was cleared")
	}
	rrn := wire.Get(r, 37)
	rev := msg(t, "0400", pan, 5000, map[int]string{37: rrn})
	if r, _ := n.Handle(rev); wire.Get(r, 39) != Approved || len(is.reversed) != 1 || is.reversed[0] != "auth-1" {
		t.Fatalf("reversal: %s %v", wire.Get(r, 39), is.reversed)
	}
	if r, _ := n.Handle(msg(t, "0200", pan, 700, nil)); wire.Get(r, 39) != Approved || len(is.cleared) != 1 {
		t.Fatalf("purchase is cleared at once: %v", is.cleared)
	}
	// Card-present chip purchase: field 55 goes to the issuer at clearing; a refused cryptogram declines (05) and
	// releases the hold.
	const icc = "9F2608AABBCCDDEEFF0011"
	if r, _ := n.Handle(msg(t, "0200", pan, 800, map[int]string{55: icc})); wire.Get(r, 39) != Approved || is.icc[len(is.icc)-1] != icc {
		t.Fatalf("field 55 at clearing: %s %v", wire.Get(r, 39), is.icc)
	}
	is.refuse = true
	if r, _ := n.Handle(msg(t, "0200", pan, 900, map[int]string{55: icc})); wire.Get(r, 39) != "05" || is.reversed[len(is.reversed)-1] != "auth-4" {
		t.Fatalf("refused cryptogram: %s %v", wire.Get(r, 39), is.reversed)
	}
	is.refuse = false
	is.code = "51"
	if r, _ := n.Handle(msg(t, "0100", pan, 99999, nil)); wire.Get(r, 39) != "51" {
		t.Fatalf("issuer decline code: %s", wire.Get(r, 39))
	}
	is.code = Approved
	n.SetIssuerDown(pan[:6], true) // the outage switch works for an issuer host's cards too
	if r, _ := n.Handle(msg(t, "0100", pan, 100, nil)); wire.Get(r, 39) != IssuerDown {
		t.Fatalf("issuer switched off: %s", wire.Get(r, 39))
	}
	n.SetIssuerDown(pan[:6], false)
	is.down = true
	if r, _ := n.Handle(msg(t, "0100", pan, 100, nil)); wire.Get(r, 39) != IssuerDown {
		t.Fatalf("issuer down: %s", wire.Get(r, 39))
	}
}
