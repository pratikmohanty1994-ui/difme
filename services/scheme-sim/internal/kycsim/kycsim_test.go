package kycsim

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"testing"
)

func ask(t *testing.T, s *Service, path string, q query) (int, map[string]any) {
	t.Helper()
	b, _ := json.Marshal(q)
	r := httptest.NewRequest("POST", path, bytes.NewReader(b))
	if path == "/registry/v1/updates" {
		r = httptest.NewRequest("GET", path, nil)
	}
	w := httptest.NewRecorder()
	s.Handler().ServeHTTP(w, r)
	var v map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &v); err != nil || v["simulated"] != true {
		t.Fatalf("%s: every answer says it is simulated: %s", path, w.Body)
	}
	return w.Code, v
}

func TestThePANDecidesTheCase(t *testing.T) {
	s := New()
	for pan, want := range map[string][3]any{"ABCPS1201K": {"ACTIVE", true, true}, "ABCPS1299K": {"NOT_FOUND", false, false}, "ABCPS1298K": {"INACTIVE", true, true},
		"ABCPS1297K": {"ACTIVE", false, true}, "ABCPS1296K": {"ACTIVE", true, false}} {
		_, v := ask(t, s, "/pan/v1/checks", query{PAN: pan, Name: "Priya S", DateOfBirth: "1990-01-31"})
		if v["status"] != want[0] || v["nameMatches"] != want[1] || v["dateOfBirthMatches"] != want[2] {
			t.Errorf("%s: %v", pan, v)
		}
	}
	if c, _ := ask(t, s, "/pan/v1/checks", query{PAN: "ABCCS1201K", Name: "Priya S", DateOfBirth: "1990-01-31"}); c != 400 {
		t.Error("a company's PAN was taken for a person's")
	}
}

func TestOnlyTheNumbersOwnSIMProvesIt(t *testing.T) {
	s := New()
	q := query{Number: "9876543210", Text: "DIFME KYC ABCDEFGH"}
	state := func() (any, any) { _, v := ask(t, s, "/numbers/v1/proofs", q); return v["state"], v["sim"] }
	if st, _ := state(); st != "WAITING" {
		t.Fatal(st)
	}
	ask(t, s, "/numbers/v1/messages", query{Number: "9876543211", Text: q.Text})
	if st, _ := state(); st != "OTHER_NUMBER" {
		t.Fatal(st)
	}
	ask(t, s, "/numbers/v1/messages", q)
	st, sim := state()
	if st != "RECEIVED" {
		t.Fatal(st)
	}
	ask(t, s, "/numbers/v1/sim-changes", query{Number: q.Number})
	if _, v := ask(t, s, "/numbers/v1/sims", query{Number: q.Number}); v["sim"] == sim || v["simChangedAt"].(float64) == 0 {
		t.Fatalf("the new SIM reads as the old one: %v", v)
	}
}

func TestTheRegistryFilesUpdatesAndFlags(t *testing.T) {
	s := New()
	q := query{PAN: "ABCPS1201K", Name: "Priya S", DateOfBirth: "1990-01-31"}
	if _, v := ask(t, s, "/registry/v1/searches", q); v["found"] != false {
		t.Fatal(v)
	}
	filed := q
	filed.Customer, filed.Basis = "kyc-app1", "OTP"
	_, v := ask(t, s, "/registry/v1/records", filed)
	ref := v["reference"].(string)
	if c, _ := ask(t, s, "/registry/v1/downloads", query{Reference: ref}); c != 403 {
		t.Fatal("downloaded without the customer's consent")
	}
	if _, v = ask(t, s, "/registry/v1/downloads", query{Reference: ref, Consent: "kyc-app1"}); v["basis"] != "OTP" || v["name"] != "Priya S" {
		t.Fatal(v)
	}
	second := filed
	second.Customer, second.Basis = "kyc-app2", "FULL"
	ask(t, s, "/registry/v1/records", second) // the person's full check at another opening: the first is told
	if _, v = ask(t, s, "/registry/v1/updates", query{}); len(v["updates"].([]any)) != 1 || v["updates"].([]any)[0].(map[string]any)["customer"] != "kyc-app1" {
		t.Fatal(v)
	}
	ask(t, s, "/registry/v1/updates/seen", query{Reference: ref, Customer: "kyc-app1", Version: 2})
	if _, v = ask(t, s, "/registry/v1/updates", query{}); len(v["updates"].([]any)) != 0 {
		t.Fatal(v)
	}
	ask(t, s, "/registry/v1/records", filed)
	if _, v = ask(t, s, "/registry/v1/downloads", query{Reference: ref, Consent: "kyc-app1"}); v["basis"] != "FULL" {
		t.Fatal("a lesser check replaced a full one")
	}
}
