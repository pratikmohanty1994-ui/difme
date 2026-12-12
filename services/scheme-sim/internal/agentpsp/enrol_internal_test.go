package agentpsp

import (
	"testing"
	"time"
)

func TestCardNumberChecks(t *testing.T) {
	for pan, want := range map[string]string{
		"4375510000000015": "Visa", "5555555555554444": "Mastercard", "2223003122003222": "Mastercard",
		"378282246310005": "Amex", "6080010000000006": "RuPay", "6521000000000000": "RuPay", "9999999999999995": "",
	} {
		if got := networkOf(pan); got != want {
			t.Errorf("networkOf(%s) = %q, want %q", pan, got, want)
		}
	}
	for pan, want := range map[string]bool{"4375510000000015": true, "4375510000000016": false, "43755100000a0015": false, "79927398713": false} {
		if luhn(pan) != want {
			t.Errorf("luhn(%s) != %v", pan, want)
		}
	}
	now := time.Date(2026, 12, 12, 0, 0, 0, 0, time.UTC)
	for _, c := range []struct {
		mm, yy string
		ok     bool
	}{{"12", "2026", true}, {"11", "2026", false}, {"01", "2046", true}, {"01", "2047", false}, {"00", "2030", false}, {"1", "2030", false}, {"ab", "2030", false}} {
		if validExpiry(c.mm, c.yy, now) != c.ok {
			t.Errorf("validExpiry(%s/%s) != %v", c.mm, c.yy, c.ok)
		}
	}
}
