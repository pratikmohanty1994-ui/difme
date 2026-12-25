// Package samplemarket simulates what OfferMate meets outside DIFME (ADR-045, ADR-046, ADR-042 decision 16): a few stores
// with different checkouts and product feeds, banks that publish card offers, and an affiliate network that tracks visits
// and reports orders. All names are made up, every page and document says it is simulated, and no money moves: a card typed
// here is checked for its form and forgotten.
//
// One process answers for every host, by the first label of the Host header ("maple-sim.difme.local" at the edge,
// "maple-sim.sample-market.svc" in the cluster). Prices, terms and return windows follow its clock, which the control port
// can move forward, so a check sees a price change and an order become final without waiting. Dates stay calendar dates.
package samplemarket

import (
	"encoding/json"
	"fmt"
	"html/template"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/shop"
)

// Config: Domain is the hosts' domain as shoppers reach them, Internal the one inside the cluster (with its port).
type Config struct {
	Domain, Internal string
	PriceEvery       time.Duration // how long a price stands
	Now              func() time.Time
	Network          NetworkConfig
}

type Market struct {
	cfg     Config
	Network *Network

	mu        sync.Mutex
	ahead     time.Duration
	checkouts map[string]*checkout
	orders    map[string]*order
}

func New(cfg Config) *Market {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	m := &Market{cfg: cfg, checkouts: map[string]*checkout{}, orders: map[string]*order{}}
	m.Network = newNetwork(cfg.Network, m.now, m.storeOf)
	return m
}

func (m *Market) now() time.Time {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.cfg.Now().Add(m.ahead)
}

// Layout is how a store's checkout works.
type Layout string

const (
	Guest     Layout = "guest"         // a choice first: sign in, or go on as a guest
	CodeField Layout = "code-field"    // the discount code is typed on the page; names in two parts, a list of states
	SignIn    Layout = "sign-in"       // customers with an account only
	OneTime   Layout = "one-time-code" // a code sent to the phone before the payment is taken
)

type product struct {
	ID, Name, Category, Kind, Model string
	Base, Delivery                  int64
	Rating                          float64
	Ratings                         int
}

type store struct {
	ID, Name, Prefix string
	Layout           Layout
	Feed             string // "json", "csv", or "" when its robots.txt refuses it
	CommissionPct    int64  // 0: not in the affiliate network
	Products         []product
	Coupons          []shop.Coupon
}

func (s *store) host() string { return s.ID + "-sim" }

func (s *store) product(id string) *product {
	for i := range s.Products {
		if s.Products[i].ID == id {
			return &s.Products[i]
		}
	}
	return nil
}

var stores = []*store{
	{ID: "maple", Name: "Maple Sample Store", Prefix: "MPL", Layout: Guest, Feed: "json", CommissionPct: 6,
		Products: []product{
			{"maple-kettle", "Steel kettle 1.5 L", "Home", "home", "kettle-15", 249900, 4900, 4.2, 318},
			{"maple-headset", "Wireless headset", "Audio", "headphones", "headset-w2", 359900, 0, 4.4, 1204},
			{"maple-shoe", "Running shoe", "Footwear", "shoe", "", 299900, 0, 4.1, 86}},
		Coupons: []shop.Coupon{{Code: "MAPLE100", CapMinor: 10000, MinOrderMinor: 99900, WithBankOffer: true}}},
	{ID: "harbour", Name: "Harbour Sample Store", Prefix: "HBR", Layout: CodeField, Feed: "csv", CommissionPct: 4,
		Products: []product{
			{"harbour-kettle", "Steel kettle 1.5 L", "Home", "home", "kettle-15", 239900, 9900, 4.0, 95},
			{"harbour-watch", "Everyday watch", "Watches", "watch", "", 189900, 0, 4.3, 412}},
		Coupons: []shop.Coupon{{Code: "DOCK10", Pct: 10, CapMinor: 30000, MinOrderMinor: 150000, WithBankOffer: true}}},
	{ID: "cedar", Name: "Cedar Sample Store", Prefix: "CDR", Layout: SignIn,
		Products: []product{{"cedar-headset", "Wireless headset", "Audio", "headphones", "headset-w2", 349900, 0, 4.5, 77}}},
	{ID: "quartz", Name: "Quartz Sample Store", Prefix: "QTZ", Layout: OneTime, Feed: "json", CommissionPct: 5,
		Products: []product{
			{"quartz-headset", "Wireless headset", "Audio", "headphones", "headset-w2", 369900, 0, 4.6, 2210},
			{"quartz-kurta", "Cotton kurta", "Clothing", "kurta", "", 129900, 3900, 4.0, 540}}},
}

type bankOffer struct {
	Store                   string
	Pct                     int
	CapMinor, MinOrderMinor int64
	Days                    int // from today to its last day; negative: over, and still on the page
}

type bank struct {
	ID, Name, BIN string
	Shape         string // "linked": a page per offer; "plain": headings and text; "refuses": robots.txt allows nothing
	Offers        []bankOffer
}

func (b *bank) host() string { return b.ID + "-sim" }

var banks = []*bank{
	{"north-bank", "Sample Bank North", "437551", "linked", []bankOffer{{"maple", 10, 30000, 100000, 5}, {"harbour", 15, 25000, 80000, 0}, {"quartz", 40, 90000, 100000, -1}}},
	{"south-bank", "Sample Bank South", "437552", "plain", []bankOffer{{"maple", 5, 50000, 50000, 3}, {"quartz", 8, 40000, 150000, 9}, {"harbour", 30, 60000, 50000, -2}}},
	{"west-bank", "Sample Bank West", "437553", "refuses", []bankOffer{{"maple", 50, 200000, 0, 30}}},
}

// period counts how often the prices have changed.
func (m *Market) period() int64 { return m.now().Unix() / int64(m.cfg.PriceEvery/time.Second) }

var swing = [...]int64{100, 94, 97, 90}

// item is a product at its price now, in whole rupees.
func (m *Market) item(p *product) shop.Item {
	return shop.Item{ID: p.ID, Title: p.Name, Category: p.Category, Delivery: p.Delivery, Price: p.Base * swing[m.period()%int64(len(swing))] / 100 / 100 * 100}
}

// offersOf are a bank's offers as they are now: the first one is better every other period.
func (m *Market) offersOf(b *bank) []bankOffer {
	out := append([]bankOffer(nil), b.Offers...)
	out[0].Pct += int(m.period()%2) * 2
	return out
}

// running are the card offers a store takes today.
func (m *Market) running(s *store) []shop.Offer {
	var out []shop.Offer
	for _, b := range banks {
		for i, o := range m.offersOf(b) {
			if o.Store == s.ID && o.Days >= 0 {
				out = append(out, shop.Offer{ID: fmt.Sprintf("%s-%d", b.ID, i+1), Bank: b.Name, Pct: o.Pct, CapMinor: o.CapMinor, MinOrderMinor: o.MinOrderMinor, BINs: []string{b.BIN}})
			}
		}
	}
	return out
}

var ist = time.FixedZone("IST", 19800)

// date is a day from today, as calendars have it: readers compare it with their own clock, so the control port doesn't move it.
func (m *Market) date(days int) time.Time { return m.cfg.Now().In(ist).AddDate(0, 0, days) }

func (m *Market) day(days int) string { return m.date(days).Format("2 January 2006") }

func rupees(minor int64) string {
	s := fmt.Sprintf("%d", minor/100)
	if n := len(s); n > 3 { // 1,24,999
		head, tail := s[:n-3], s[n-3:]
		for len(head) > 2 {
			head, tail = head[:len(head)-2], head[len(head)-2:]+","+tail
		}
		s = head + "," + tail
	}
	if minor%100 != 0 {
		s += fmt.Sprintf(".%02d", minor%100)
	}
	return "₹" + s
}

func (m *Market) storeOf(id string) *store {
	for _, s := range stores {
		if s.ID == id {
			return s
		}
	}
	return nil
}

// Handler answers for every simulated host.
func (m *Market) Handler() http.Handler {
	sites := map[string]http.Handler{"affiliate-sim": m.Network.handler(m.cfg.Domain)}
	for _, s := range stores {
		sites[s.host()] = m.storeSite(s)
	}
	sites[desk.host()] = m.deskSite()
	for _, b := range banks {
		sites[b.host()] = m.bankSite(b)
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/healthz" {
			_, _ = w.Write([]byte("ok"))
			return
		}
		w.Header().Set("X-Simulated", "true")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
		label, _, _ := strings.Cut(r.Host, ".")
		site, ok := sites[label]
		if !ok {
			http.Error(w, "no simulated site has this name", http.StatusNotFound)
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
		site.ServeHTTP(w, r)
	})
}

// Control is the operator's port, reached with a port-forward only: the clock, what the network sent, its statement, and
// the catalogue document that describes these stores to OfferMate.
func (m *Market) Control() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/clock", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			AddSeconds int64 `json:"add_s"`
		}
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<10)).Decode(&q) != nil || q.AddSeconds < 0 || q.AddSeconds > 90*86400 {
			http.Error(w, "add_s: 0 to 90 days", http.StatusBadRequest)
			return
		}
		m.mu.Lock()
		m.ahead += time.Duration(q.AddSeconds) * time.Second
		m.mu.Unlock()
		m.Network.wake()
		writeJSON(w, map[string]any{"now": m.now().UTC().Format(time.RFC3339), "simulated": true})
	})
	mux.HandleFunc("GET /v1/catalogue", func(w http.ResponseWriter, _ *http.Request) { writeJSON(w, m.Catalogue()) })
	m.Network.control(mux)
	return mux
}

// Catalogue describes the stores as OfferMate's operator would (PUT /v1/operator/offermate/catalog). The prices are those of
// now; the offer feed brings later ones.
func (m *Market) Catalogue() map[string]any {
	var ss, ps, is, cs []any
	for _, s := range stores {
		in := "http://" + s.host() + "." + m.cfg.Internal
		form := map[string]any{"cart": in + "/checkout?item={product}&code={coupon}&bin={bin}&sub={click}", "total": "#total", "pay": "#pay", "done": "#order", "failed": "#failed"}
		switch s.Layout {
		case Guest:
			form["guest"] = "#guest"
		case CodeField:
			form["cart"] = in + "/checkout?item={product}&bin={bin}&sub={click}"
			form["codeField"], form["codeApply"] = "#code", "#apply"
		}
		st := map[string]any{"id": s.ID, "name": s.Name, "hosts": []string{s.host() + "." + m.cfg.Domain}, "cardForm": form}
		if s.CommissionPct > 0 {
			st["affiliate"] = map[string]any{"network": NetworkID, "publisherId": publisher, "link": "https://affiliate-sim." + m.cfg.Domain + "/go?pub=" + publisher + "&sub={click}&to={url}",
				"agentOrders": true, "exchangeOrders": true, "cashbackPct": 50}
		}
		ss = append(ss, st)
		for i := range s.Products {
			p := &s.Products[i]
			d := map[string]any{"id": p.ID, "name": p.Name, "category": p.Category, "store": s.ID, "listMinor": m.item(p).Price, "kind": p.Kind, "rating": p.Rating, "ratings": p.Ratings,
				"url": m.page(s, p), "deliveryMinor": p.Delivery}
			if p.Model != "" {
				d["model"] = p.Model
			}
			ps = append(ps, d)
		}
	}
	at, sold := m.deskCatalogue()
	ss, ps = append(ss, at), append(ps, sold...)
	for _, b := range banks {
		is = append(is, map[string]any{"bin": b.BIN, "bank": b.Name})
	}
	for _, s := range stores {
		for _, c := range s.Coupons {
			d := map[string]any{"id": s.ID + "-code", "store": s.ID, "code": c.Code, "capMinor": c.CapMinor, "minOrderMinor": c.MinOrderMinor, "withBankOffer": c.WithBankOffer}
			if c.Pct > 0 {
				d["pct"] = c.Pct
			}
			cs = append(cs, d)
		}
	}
	return map[string]any{"stores": ss, "offers": []any{}, "products": ps, "issuers": is, "coupons": cs}
}

func (m *Market) page(s *store, p *product) string {
	return "https://" + s.host() + "." + m.cfg.Domain + "/p/" + p.ID
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

var layout = template.Must(template.New("page").Parse(`<!doctype html><html lang="en-IN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>{{with .Title}}{{.}}{{else}}Sample{{end}}</title><style>body{font:16px system-ui,sans-serif;margin:16px auto;max-width:460px;padding:0 12px}input,select,button{font:inherit;padding:8px;width:100%;margin:4px 0 10px;box-sizing:border-box}
.sim{background:#fff3cd;padding:6px 10px;border-radius:6px;font-size:14px}</style>{{block "head" .}}{{end}}</head><body><p class="sim">Simulated: nothing here is real, charged or sent.</p>
{{block "body" .}}{{end}}</body></html>`))

func page(body string) *template.Template {
	return template.Must(template.Must(layout.Clone()).Funcs(template.FuncMap{"rupees": rupees}).Parse(body))
}

func render(w http.ResponseWriter, status int, t *template.Template, v any) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = t.Execute(w, v)
}

func robots(mux *http.ServeMux, rules string) {
	mux.HandleFunc("GET /robots.txt", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte(rules)) })
}
