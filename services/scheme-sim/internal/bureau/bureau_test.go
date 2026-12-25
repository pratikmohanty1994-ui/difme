package bureau

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"
)

var today = time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC)

const good = "PAN=4375510000000007|PSN=00|EXP=3112|SVC=201|ICVV=123|MK_AC=B1|MK_SMI=B2|MK_SMC=B3|ICC_KEY=B4|ICC_CERT=AA|ICC_EXP=03|ICC_REM=|SAD=BB|SSAD=CC"

// file writes a DIFME-PERSO/1 file with these card fields.
func file(cards ...string) string {
	b := "HDR|FORMAT=DIFME-PERSO/1|ISSUER=437551|CREATED=2026-12-25T10:00:00Z|KEK_KCV=A1B2C3|CA_INDEX=92|ISSUER_CERT=AA|ISSUER_REM=|ISSUER_EXP=03\n"
	for n, c := range cards {
		b += fmt.Sprintf("CARD|SEQ=%d|%s\n", n+1, c)
	}
	return b + fmt.Sprintf("TRL|COUNT=%d|SHA256=%X\n", len(cards), sha256.Sum256([]byte(b)))
}

func second(s string) string { return strings.Replace(s, "4375510000000007", "4375510000000015", 1) }

func TestParse(t *testing.T) {
	f, err := Parse(file(good, second(good)), today)
	if err != nil || f.KCV != "A1B2C3" || len(f.Cards) != 2 || f.Cards[0].Err != nil || f.Cards[1].Err != nil || f.Cards[1].keys["iccKey"] != "B4" {
		t.Fatalf("%v %+v", err, f)
	}
	ok := file(good)
	for name, bad := range map[string]string{
		"empty": "", "cut": ok[:len(ok)-1], "no trailer": ok[:strings.Index(ok, "TRL")], "altered": strings.Replace(ok, "ICVV=123", "ICVV=124", 1),
		"another format": strings.Replace(ok, "PERSO/1", "PERSO/2", 1), "field twice": file(good + "|PAN=1"), "other count": strings.Replace(ok, "COUNT=1", "COUNT=2", 1),
	} {
		if _, err := Parse(bad, today); err == nil {
			t.Errorf("%s: taken", name)
		}
	}
	for what, change := range map[string][2]string{
		"check digit": {"0000000007", "0000000008"}, "another issuer": {"4375510000000007", "4895370000000001"}, "expired": {"EXP=3112", "EXP=2611"},
		"no month": {"EXP=3112", "EXP=3113"}, "no iCVV": {"ICVV=123", "ICVV="}, "no chip key": {"ICC_KEY=B4", "ICC_KEY="}, "no certificate": {"ICC_CERT=AA", "ICC_CERT="},
	} {
		c := strings.Replace(good, change[0], change[1], 1)
		f, err := Parse(file(second(good), c), today)
		if err != nil || f.Cards[0].Err != nil || f.Cards[1].Err == nil {
			t.Errorf("%s: %v %+v", what, err, f.Cards)
		} else if strings.Contains(f.Cards[1].Err.Error(), "43755") {
			t.Errorf("%s: a card number in the error", what)
		}
	}
	if f, _ := Parse(file(good, good), today); f.Cards[1].Err == nil {
		t.Error("the same card twice")
	}
}

// world stands in for card-issuer and both security modules.
type world struct {
	orders  []map[string]any
	said    []string
	refuse  bool // the issuer refuses reports
	hasKEK  bool
	exports int
	down    bool // the bureau's module
}

func (w *world) ServeHTTP(rw http.ResponseWriter, r *http.Request) {
	var in map[string]any
	if r.Method != "GET" {
		_ = json.NewDecoder(r.Body).Decode(&in)
	}
	answer := func(code int, v any) { rw.WriteHeader(code); _ = json.NewEncoder(rw).Encode(v) }
	switch p := r.URL.Path; {
	case p == "/v1/perso/orders":
		o := map[string]any{"cardIds": []string{}}
		if len(w.orders) > 0 {
			o, w.orders = w.orders[0], w.orders[1:]
		}
		answer(200, o)
	case strings.HasPrefix(p, "/v1/perso/cards/"):
		if w.refuse {
			answer(400, map[string]string{"error": "not the card's order"})
			return
		}
		w.said = append(w.said, fmt.Sprint(p[len("/v1/perso/cards/"):], " ", in["order"], " ", in["state"], " ", in["reason"]))
		answer(200, in)
	case p == "/v1/certs/kex-rsa":
		answer(200, map[string]string{"x5c": "PUB"})
	case p == "/v1/keys/export" && in["key"] == "perso-kek" && in["publicKey"] == "PUB":
		w.exports++
		answer(200, map[string]string{"wrapped": "W", "kcv": "A1B2C3"})
	case p == "/v1/keys/import" && in["wrapped"] == "W":
		w.hasKEK = true
		answer(200, map[string]string{"kcv": "A1B2C3"})
	case p == "/v1/card/check" && w.down:
		answer(500, nil)
	case p == "/v1/card/check" && !w.hasKEK:
		answer(400, map[string]string{"error": "no ZMK key 'perso-kek'"})
	case p == "/v1/card/check" && in["mkAc"] != "B1":
		answer(400, map[string]string{"error": "the record's keys do not open under the transport key"})
	case p == "/v1/card/check":
		answer(200, map[string]string{"kekKcv": "A1B2C3"})
	default:
		answer(404, nil)
	}
}

func TestFromFileToPost(t *testing.T) {
	w := &world{}
	s := httptest.NewServer(w)
	defer s.Close()
	b := New(s.URL, s.URL, s.URL+"/")
	now := today
	b.now = func() time.Time { return now }
	ctx := context.Background()
	pass := func(want ...string) {
		t.Helper()
		w.said = nil
		if err := b.Pass(ctx); err != nil {
			t.Fatal(err)
		}
		if !slices.Equal(w.said, want) {
			t.Fatalf("said %q, want %q", w.said, want)
		}
	}
	order := func(name, f string, ids ...string) {
		w.orders = append(w.orders, map[string]any{"order": name, "cardIds": ids, "file": f})
	}
	pass()
	order("o1", file(good, strings.Replace(second(good), "MK_AC=B1", "MK_AC=XX", 1)), "card-1", "card-2")
	pass() // taken: nothing to say yet
	pass("card-2 o1 REJECTED the keys do not open under the transport key")
	if w.exports != 1 {
		t.Fatalf("transport key fetched %d times", w.exports)
	}
	now = now.Add(b.Make)
	pass("card-1 o1 MADE ")
	pass()
	if b.Return(ctx, "card-1", "x") != ErrNotPosted {
		t.Fatal("a card came back before it was posted")
	}
	now = now.Add(b.Post)
	pass("card-1 o1 POSTED ")

	post := func(body string) int {
		rec := httptest.NewRecorder()
		b.Handler().ServeHTTP(rec, httptest.NewRequest("POST", "/v1/returns", strings.NewReader(body)))
		return rec.Code
	}
	w.said = nil
	if c := post(`{"cardId":"card-1"}`); c != 200 || !slices.Equal(w.said, []string{"card-1 o1 RETURNED addressee unknown"}) {
		t.Fatalf("%d %q", c, w.said)
	}
	if post(`{"cardId":"card-1"}`) != 404 || post(`{}`) != 400 {
		t.Fatal("returned twice, or nothing")
	}

	// a damaged file, and one for other cards than ordered: every card is refused, with the reason
	order("o2", strings.Replace(file(good), "ICVV=123", "ICVV=999", 1), "card-3")
	order("o3", file(good), "card-4", "card-5")
	pass()
	pass("card-3 o2 REJECTED digest mismatch")
	pass("card-4 o3 REJECTED the file and its order differ in the number of cards", "card-5 o3 REJECTED the file and its order differ in the number of cards")

	// the bureau's own module is down: no word on the order, so the issuer sends it again
	w.down = true
	order("o4", file(good), "card-6")
	if err := b.Pass(ctx); err == nil || len(b.jobs) != 0 {
		t.Fatalf("%v %d", err, len(b.jobs))
	}
	w.down = false

	// a card the issuer has had made again meanwhile is dropped
	order("o5", file(good), "card-7")
	pass()
	w.refuse, now = true, now.Add(b.Make)
	pass()
	if len(b.jobs) != 0 {
		t.Fatalf("%d jobs left", len(b.jobs))
	}
}

func TestIssuerAway(t *testing.T) {
	w := &world{hasKEK: true, orders: []map[string]any{{"order": "o1", "cardIds": []string{"card-1"}, "file": file(good)}}}
	s := httptest.NewServer(w)
	b := New(s.URL, s.URL, s.URL)
	b.now = func() time.Time { return today }
	if err := b.Pass(context.Background()); err != nil {
		t.Fatal(err)
	}
	s.Close()
	b.now = func() time.Time { return today.Add(time.Hour) }
	if err := b.Pass(context.Background()); err == nil || len(b.jobs) != 1 || b.jobs[0].state != Made {
		t.Fatalf("a report that did not arrive is not kept: %v", err)
	}
}
