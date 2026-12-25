package samplemarket

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"
)

const sub = "0123456789abcdef0123456789abcdef"

type world struct {
	t       *testing.T
	m       *Market
	mu      sync.Mutex
	got     []string // queries OfferMate was sent
	refuse  int      // how many it answers 503 first
	control http.Handler
}

func start(t *testing.T) *world {
	w := &world{t: t}
	sink := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		w.mu.Lock()
		defer w.mu.Unlock()
		if w.refuse > 0 {
			w.refuse--
			rw.WriteHeader(503)
			return
		}
		w.got = append(w.got, r.URL.RawQuery)
	}))
	t.Cleanup(sink.Close)
	at := time.Date(2026, 12, 10, 6, 0, 0, 0, time.UTC)
	w.m = New(Config{Domain: "difme.local", Internal: "sample-market.svc:8080", PriceEvery: time.Hour, Now: func() time.Time { return at },
		Network: NetworkConfig{PostbackURL: sink.URL, Key: "k", ConfirmAfter: 24 * time.Hour}})
	w.control = w.m.Control()
	return w
}

func (w *world) do(h http.Handler, method, link string, form url.Values) (int, string, http.Header) {
	w.t.Helper()
	r := httptest.NewRequest(method, link, strings.NewReader(form.Encode()))
	if form != nil {
		r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, r)
	b, _ := io.ReadAll(rec.Body)
	if strings.Contains(string(b), "no value") {
		w.t.Fatalf("%s: %s", link, b)
	}
	return rec.Code, string(b), rec.Header()
}

func (w *world) get(link string) string {
	w.t.Helper()
	code, b, _ := w.do(w.m.Handler(), "GET", link, nil)
	if code != 200 {
		w.t.Fatalf("%s: %d %s", link, code, b)
	}
	return b
}

func (w *world) forward(seconds string) {
	w.t.Helper()
	r := httptest.NewRequest("POST", "/v1/clock", strings.NewReader(`{"add_s":`+seconds+`}`))
	rec := httptest.NewRecorder()
	if w.control.ServeHTTP(rec, r); rec.Code != 200 {
		w.t.Fatal(rec.Body)
	}
}

func (w *world) sent() []string {
	w.m.Network.Step()
	w.m.Network.Step()
	w.mu.Lock()
	defer w.mu.Unlock()
	out := w.got
	w.got = nil
	return out
}

func text(t *testing.T, page, pattern string) string {
	t.Helper()
	x := regexp.MustCompile(pattern).FindStringSubmatch(page)
	if x == nil {
		t.Fatalf("no %s in %s", pattern, page)
	}
	return x[1]
}

func buyer(id string) url.Values {
	return url.Values{"checkout": {id}, "name": {"Asha Rao"}, "line": {"12 MG Road"}, "city": {"Pune"}, "pin": {"411001"}, "phone": {"9800000001"}, "holder": {"Asha Rao"},
		"number": {"4111111111111111"}, "exp_month": {"12"}, "exp_year": {"2030"}, "cvc": {"123"}}
}

const openID = `name="checkout" value="([0-9a-f]{32})"`

func TestAVisitAnOrderAndItsReports(t *testing.T) {
	w := start(t)
	to := url.QueryEscape("https://maple-sim.difme.local/p/maple-kettle")
	code, _, h := w.do(w.m.Handler(), "GET", "https://affiliate-sim.difme.local/go?pub=offermate&sub="+sub+"&to="+to, nil)
	page := h.Get("Location")
	if code != 302 || !strings.HasPrefix(page, "https://maple-sim.difme.local/p/maple-kettle?aff=v") || strings.Contains(page, sub) {
		t.Fatal(code, page)
	}
	for _, bad := range []string{"https://evil.example/", "http://maple-sim.difme.local/", "https://maple-sim.difme.local.evil.example/", "https://cedar-sim.difme.local/", "https://x@maple-sim.difme.local/"} {
		if code, _, _ := w.do(w.m.Handler(), "GET", "https://affiliate-sim.difme.local/go?pub=offermate&sub="+sub+"&to="+url.QueryEscape(bad), nil); code != 400 {
			t.Errorf("%s: %d", bad, code)
		}
	}
	visit := text(t, w.get(page), `name="aff" value="(v[0-9a-f]{32})"`)
	choice := w.get("https://maple-sim.difme.local/checkout?item=maple-kettle&code=MAPLE100&bin=437551&aff=" + visit)
	if strings.Contains(choice, "cc-number") {
		t.Fatal("the choice comes first")
	}
	id := text(t, choice, openID)
	_, form, _ := w.do(w.m.Handler(), "POST", "https://maple-sim.difme.local/checkout/guest", url.Values{"checkout": {id}})
	it, off := w.m.item(stores[0].product("maple-kettle")), int64(w.m.offersOf(banks[0])[0].Pct)
	want := it.Price - 10000
	want = want - min(want*off/100, 30000) + it.Delivery
	if got := text(t, form, `id="total">([^<]+)<`); got != rupees(want) {
		t.Fatalf("total %s, want %s", got, rupees(want))
	}
	bad := buyer(id)
	bad.Set("number", "4111111111111112")
	if _, b, _ := w.do(w.m.Handler(), "POST", "https://maple-sim.difme.local/checkout/pay", bad); !strings.Contains(b, `id="failed"`) {
		t.Fatal(b)
	}
	var o string
	for range 2 { // pressed twice: one order
		_, done, _ := w.do(w.m.Handler(), "POST", "https://maple-sim.difme.local/checkout/pay", buyer(id))
		if n := text(t, done, `id="order">([^<]+)<`); o != "" && n != o {
			t.Fatal("two orders")
		} else {
			o = n
		}
	}
	w.refuse = 1
	if got := w.sent(); len(got) != 0 {
		t.Fatal(got)
	}
	w.m.Network.postbacks[0].next = time.Time{}
	sale := want - it.Delivery
	q := "subid=" + sub + "&txn=" + o + "&state=Tracked&amount=" + amount(sale) + "&payout=" + amount(sale*6/100)
	if got := w.sent(); len(got) != 1 || got[0] != q+"&sig="+Sign("k", q) {
		t.Fatal(got)
	}
	if got := w.sent(); len(got) != 0 {
		t.Fatal("sent once when it was taken", got)
	}
	w.forward("90000")
	if got := w.sent(); len(got) != 1 || !strings.Contains(got[0], "state=Validated&") {
		t.Fatal(got)
	}
	for range 2 {
		if _, b, _ := w.do(w.m.Handler(), "POST", "https://maple-sim.difme.local/orders/"+o+"/return", nil); !strings.Contains(b, ">Returned<") {
			t.Fatal(b)
		}
	}
	if got := w.sent(); len(got) != 1 || !strings.Contains(got[0], "state=Declined&") || !strings.Contains(got[0], "payout=0.00&") {
		t.Fatal(got)
	}
	_, csv, _ := w.do(w.control, "GET", "/v1/statement", nil)
	if !strings.Contains(csv, o+","+sub+",10/12/2026,Declined,") {
		t.Fatal(csv)
	}
	if _, csv, _ = w.do(w.control, "GET", "/v1/statement?month=2026-12&contradict="+o, nil); !strings.Contains(csv, ",Validated,") {
		t.Fatal(csv)
	}
	if _, csv, _ = w.do(w.control, "GET", "/v1/statement?month=2026-11", nil); strings.Count(csv, "\n") != 1 {
		t.Fatal(csv)
	}
}

func TestTheOtherCheckouts(t *testing.T) {
	w := start(t)
	if b := w.get("http://cedar-sim.sample-market.svc:8080/checkout?item=cedar-headset"); !strings.Contains(b, "current-password") || strings.Contains(b, "cc-number") {
		t.Fatal(b)
	}
	at := "http://harbour-sim.sample-market.svc:8080/checkout"
	b := w.get(at + "?item=harbour-watch&bin=437551&sub=" + sub + "&code=DOCK10")
	id := text(t, b, openID)
	plain := text(t, b, `id="total">([^<]+)<`)
	_, b, _ = w.do(w.m.Handler(), "POST", at+"/code", url.Values{"checkout": {id}, "code": {"dock10"}})
	if with := text(t, b, `id="total">([^<]+)<`); with == plain || !strings.Contains(b, "Code: −") {
		t.Fatal("the code takes something off", with)
	}
	f := buyer(id)
	f.Del("exp_month")
	f.Set("exp", "12/30")
	f.Set("state", "")
	if _, b, _ = w.do(w.m.Handler(), "POST", at+"/pay", f); !strings.Contains(b, "Choose a state") {
		t.Fatal(b)
	}
	f.Set("state", "Maharashtra")
	if _, b, _ = w.do(w.m.Handler(), "POST", at+"/pay", f); !strings.Contains(b, `id="order">HBR-`) {
		t.Fatal(b)
	}
	if got := w.sent(); len(got) != 1 || !strings.Contains(got[0], "subid="+sub) {
		t.Fatal("an agent's order counts by its click id", got)
	}

	at = "http://quartz-sim.sample-market.svc:8080"
	id = text(t, w.get(at+"/checkout?item=quartz-kurta"), openID)
	if code, _, _ := w.do(w.m.Handler(), "GET", at+"/phone/"+id, nil); code != 404 {
		t.Fatal("no code before the button")
	}
	_, b, _ = w.do(w.m.Handler(), "POST", at+"/checkout/pay", buyer(id))
	if !strings.Contains(b, `autocomplete="one-time-code"`) || strings.Contains(b, `id="order"`) {
		t.Fatal(b)
	}
	code := text(t, w.get(at+"/phone/"+id), `id="sms">([0-9]{6})<`)
	if strings.Contains(b, code) {
		t.Fatal("the page itself never shows the code")
	}
	if _, b, _ = w.do(w.m.Handler(), "POST", at+"/checkout/confirm", url.Values{"checkout": {id}, "code": {"x"}}); !strings.Contains(b, `id="wrong"`) {
		t.Fatal(b)
	}
	if _, b, _ = w.do(w.m.Handler(), "POST", at+"/checkout/confirm", url.Values{"checkout": {id}, "code": {code}}); !strings.Contains(b, `id="order">QTZ-`) {
		t.Fatal(b)
	}
	id = text(t, w.get(at+"/checkout?item=quartz-kurta"), openID)
	w.do(w.m.Handler(), "POST", at+"/checkout/pay", buyer(id))
	code = text(t, w.get(at+"/phone/"+id), `id="sms">([0-9]{6})<`)
	for range 3 {
		w.do(w.m.Handler(), "POST", at+"/checkout/confirm", url.Values{"checkout": {id}, "code": {"x"}})
	}
	if _, b, _ = w.do(w.m.Handler(), "POST", at+"/checkout/confirm", url.Values{"checkout": {id}, "code": {code}}); !strings.Contains(b, "Too many wrong codes") {
		t.Fatal(b)
	}
	if code, _, _ := w.do(w.m.Handler(), "POST", "http://maple-sim.sample-market.svc:8080/checkout/pay", buyer(id)); code != 409 {
		t.Fatal("another store's checkout", code)
	}
}

// TestOthersReadThisWay keeps what the sites publish in testdata, where OfferMate's own tests read it: the offer feed
// (edge/app) its pages and feeds, offermate-svc the operator's catalogue. UPDATE=1 writes them anew.
func TestOthersReadThisWay(t *testing.T) {
	w := start(t)
	_, catalogue, _ := w.do(w.control, "GET", "/v1/catalogue", nil)
	files := map[string]string{"catalogue.json": catalogue}
	for host, paths := range map[string][]string{
		"north-bank-sim": {"/robots.txt", "/offers", "/offers/maple-sample-store-1", "/offers/harbour-sample-store-2", "/offers/quartz-sample-store-3"},
		"south-bank-sim": {"/robots.txt", "/offers"}, "west-bank-sim": {"/robots.txt", "/offers"},
		"maple-sim": {"/robots.txt", "/feed/products.json", "/p/maple-kettle"}, "harbour-sim": {"/robots.txt", "/feed/products.csv", "/feed/coupons.csv"},
		"cedar-sim": {"/robots.txt", "/p/cedar-headset"}, "quartz-sim": {"/robots.txt", "/feed/products.json"},
	} {
		for _, p := range paths {
			files[host+strings.ReplaceAll(p, "/", "_")] = w.get("https://" + host + ".difme.local" + p)
		}
	}
	for name, now := range files {
		at := filepath.Join("testdata", name)
		if os.Getenv("UPDATE") == "1" {
			if err := os.WriteFile(at, []byte(now), 0o644); err != nil {
				t.Fatal(err)
			}
		}
		if kept, err := os.ReadFile(at); err != nil || string(kept) != now {
			t.Errorf("%s isn't what is published now (UPDATE=1 go test): %v", at, err)
		}
	}
}

func TestWhatIsPublished(t *testing.T) {
	w := start(t)
	before := w.get("http://maple-sim.sample-market.svc:8080/feed/products.json")
	w.forward("3600")
	if before == w.get("http://maple-sim.sample-market.svc:8080/feed/products.json") {
		t.Fatal("prices change")
	}
	if b := w.get("http://harbour-sim.sample-market.svc:8080/feed/products.csv"); !strings.Contains(b, `"₹2,`) || !strings.Contains(b, "Free") {
		t.Fatal(b)
	}
	if b := w.get("http://west-bank-sim.sample-market.svc:8080/robots.txt"); b != "User-agent: *\nDisallow: /\n" {
		t.Fatal(b)
	}
	if b := w.get("http://south-bank-sim.sample-market.svc:8080/offers"); !strings.Contains(b, "<h3>Quartz Sample Store</h3>") || !strings.Contains(b, "8 December 2026") {
		t.Fatal(b)
	}
	link := text(t, w.get("http://north-bank-sim.sample-market.svc:8080/offers"), `href="(/offers/maple-sample-store-1)"`)
	if b := w.get("http://north-bank-sim.sample-market.svc:8080" + link); !strings.Contains(b, "Valid till 15 December 2026") {
		t.Fatal(b)
	}
	if b := w.get("https://quartz-sim.difme.local/p/quartz-kurta"); !strings.Contains(b, `"@type":"Product"`) || !strings.Contains(b, "Simulated") {
		t.Fatal(b)
	}
	if code, _, _ := w.do(w.m.Handler(), "GET", "https://shop.difme.local/", nil); code != 404 {
		t.Fatal(code)
	}
	b, _ := json.Marshal(w.m.Catalogue())
	if !strings.Contains(string(b), `"cashbackPct":50`) || strings.Contains(string(b), "west-bank-1") {
		t.Fatal(string(b))
	}
}
