package scheme

import (
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/wire"
)

// A pre-authorisation (0100, field 25 = 06) is held at the issuer; a zero-amount 0100 naming it (fields 37 and 90)
// extends it; a 0220 completes it for at most its amount; after the lapse neither is accepted; a completed one is
// not voided.
func TestPreAuthExtendCompleteLapse(t *testing.T) {
	n := New()
	now := time.Now()
	n.now = func() time.Time { return now }
	n.PreAuthValidity = 7 * 24 * time.Hour
	is := &fakeIssuer{code: Approved}
	n.Issuer = is
	pan := "4375519999999995"
	r, _ := n.Handle(msg(t, "0100", pan, 30_000, map[int]string{25: POSPreAuth}))
	rrn := wire.Get(r, 37)
	if wire.Get(r, 39) != Approved || !is.got[0].PreAuth || len(is.cleared) != 0 {
		t.Fatalf("pre-auth: %s %+v", wire.Get(r, 39), is.got)
	}
	ext := func(origRRN string) string {
		r, err := n.Handle(msg(t, "0100", pan, 0, map[int]string{25: POSPreAuth, 37: origRRN, 90: "010000000100000000000000000000000000000000"}))
		if err != nil || wire.GetMTI(r) != "0110" {
			t.Fatalf("extension answer: %v", err)
		}
		return wire.Get(r, 39)
	}
	complete := func(origRRN string, amount int64) string {
		r, err := n.Handle(msg(t, "0220", pan, amount, map[int]string{37: origRRN, 25: POSPreAuth}))
		if err != nil || wire.GetMTI(r) != "0230" {
			t.Fatalf("completion answer: %v", err)
		}
		return wire.Get(r, 39)
	}
	now = now.Add(6 * 24 * time.Hour)
	if c := ext(rrn); c != Approved || len(is.extended) != 1 || is.extended[0] != "auth-1" {
		t.Fatalf("extension: %s %v", c, is.extended)
	}
	if c := ext("000000000000"); c != UnableToLocate {
		t.Fatalf("unknown original: %s", c)
	}
	now = now.Add(5 * 24 * time.Hour) // inside the extended validity
	if c := complete(rrn, 30_001); c != InvalidAmount {
		t.Fatalf("more than held: %s", c)
	}
	if c := complete(rrn, 25_000); c != Approved || len(is.cleared) != 1 {
		t.Fatalf("completion: %s %v", c, is.cleared)
	}
	if c := complete(rrn, 25_000); c != InvalidTransaction {
		t.Fatalf("completed twice: %s", c)
	}
	if r, _ := n.Handle(msg(t, "0400", pan, 25_000, map[int]string{37: rrn})); wire.Get(r, 39) != InvalidTransaction {
		t.Fatalf("void after completion: %s", wire.Get(r, 39))
	}

	// lapse
	r, _ = n.Handle(msg(t, "0100", pan, 10_000, map[int]string{25: POSPreAuth}))
	lapsed := wire.Get(r, 37)
	now = now.Add(8 * 24 * time.Hour)
	if c := ext(lapsed); c != InvalidTransaction {
		t.Fatalf("extending a lapsed pre-auth: %s", c)
	}
	if c := complete(lapsed, 10_000); c != InvalidTransaction {
		t.Fatalf("completing a lapsed pre-auth: %s", c)
	}

	// the issuer declines an extension (card blocked): the merchant completes while still valid
	r, _ = n.Handle(msg(t, "0100", pan, 5_000, map[int]string{25: POSPreAuth}))
	blocked := wire.Get(r, 37)
	is.extCode = DoNotHonour
	if c := ext(blocked); c != DoNotHonour {
		t.Fatalf("declined extension: %s", c)
	}
	if c := complete(blocked, 5_000); c != Approved {
		t.Fatalf("completion after a declined extension: %s", c)
	}
	// an ordinary authorisation is not a pre-authorisation
	r, _ = n.Handle(msg(t, "0100", pan, 1_000, nil))
	if c := ext(wire.Get(r, 37)); c != InvalidTransaction {
		t.Fatalf("extending a plain authorisation: %s", c)
	}
}
