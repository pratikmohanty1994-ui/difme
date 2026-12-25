package server

import (
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

func TestAReplacedCardsTokensPayWithTheNewCard(t *testing.T) {
	const old, next = "4375510000000007", "4375510000000015"
	n := scheme.New()
	tok, err := n.Tokens.Provision(old, "MERCHANT01")
	if err != nil {
		t.Fatal(err)
	}
	move := func(body string) (int, string) {
		w := httptest.NewRecorder()
		Issuers(n).ServeHTTP(w, httptest.NewRequest("POST", "/issuers/tokens/move", strings.NewReader(body)))
		return w.Code, w.Body.String()
	}
	for _, bad := range []string{``, `{}`, `{"oldPan":"` + old + `"}`, `{"oldPan":"` + old + `","newPan":"5200000000000007"}`,
		`{"oldPan":"` + tok.Number + `","newPan":"` + next + `"}`, `{"oldPan":"` + old + `","newPan":"` + next + `","expiry":"3013"}`} {
		if code, _ := move(bad); code != 400 {
			t.Errorf("%s: HTTP %d", bad, code)
		}
	}
	for _, moved := range []string{"1", "0"} { // asking again changes nothing
		if code, b := move(`{"oldPan":"` + old + `","newPan":"` + next + `"}`); code != 200 || !strings.Contains(b, `"moved":`+moved) {
			t.Fatalf("HTTP %d %s", code, b)
		}
	}
	if pan, err := n.Tokens.Resolve(tok.Number, "MERCHANT01"); err != nil || pan != next {
		t.Fatalf("the token pays with %s (%v)", scheme.Mask(pan), err)
	}
	// the same card with a new expiry: only agents' enrollments follow
	v := vic.New(vic.Config{RPID: "x", Origins: []string{"https://x"}}, n.Tokens)
	n.VIC = v
	id, e := v.EnrollPAN(next, "12", "30")
	if e != nil {
		t.Fatal(e)
	}
	if _, e := v.ProvisionToken(id, "AGENTPSP001", "cons-1"); e != nil {
		t.Fatal(e)
	}
	if code, b := move(`{"oldPan":"` + next + `","newPan":"` + next + `","expiry":"3512"}`); code != 200 || !strings.Contains(b, `"moved":0`) || !strings.Contains(b, `"enrollments":1`) {
		t.Fatalf("HTTP %d %s", code, b)
	}
}
