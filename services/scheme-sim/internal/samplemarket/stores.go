package samplemarket

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/csv"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"html/template"
	"math/big"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/shop"
)

// checkout is one page a buyer opened: its price stands until it is paid or an hour has passed.
type checkout struct {
	store                      *store
	item                       shop.Item
	code, bin, visit           string
	offers                     []shop.Offer
	coupons                    []shop.Coupon
	total, couponOff, offerOff int64
	guest                      bool
	otp                        string // asked for before the payment is taken (OneTime)
	tries                      int
	order                      string
	at                         time.Time
}

type order struct {
	store    *store
	title    string
	total    int64
	returned bool
	at       time.Time
}

const (
	keep      = time.Hour
	keepOrder = 90 * 24 * time.Hour
	maxKept   = 2000
)

func newID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func (c *checkout) price() {
	c.total, c.couponOff, c.offerOff = shop.Price(c.item, c.code, c.bin, c.offers, c.coupons)
}

var (
	storeFront = page(`{{define "body"}}<h1>{{.Store.Name}}</h1><ul>{{range .Items}}<li><a href="/p/{{.ID}}">{{.Title}}</a> {{rupees .Price}}</li>{{end}}</ul>{{end}}`)
	storeItem  = page(`{{define "head"}}{{if .Data}}<script type="application/ld+json">{{.Data}}</script>{{end}}{{end}}{{define "body"}}<h1>{{.Item.Title}}</h1>
<p>{{rupees .Item.Price}}{{if .Item.Delivery}}, delivery {{rupees .Item.Delivery}}{{end}}</p>{{range .Offers}}<p>{{.}}</p>{{end}}
<form action="/checkout"><input type="hidden" name="item" value="{{.Item.ID}}"><input type="hidden" name="aff" value="{{.Visit}}"><button>Buy</button></form>{{end}}`)
	storeWall = page(`{{define "body"}}<h1>Sign in to {{.Store.Name}}</h1><p>Only customers with an account can buy here.</p><form method="post" action="/sign-in">
<label>Email<input name="email" type="email" autocomplete="username"></label><label>Password<input name="password" type="password" autocomplete="current-password"></label><button>Sign in</button></form>{{end}}`)
	storeChoice = page(`{{define "body"}}<h1>Checkout</h1><p>{{.C.Title}}</p><form method="post" action="/checkout/guest"><input type="hidden" name="checkout" value="{{.ID}}"><button id="guest">Continue as guest</button></form>
<form method="post" action="/sign-in"><label>Email<input name="email" type="email" autocomplete="username"></label><button>Sign in</button></form>{{end}}`)
	storePay = page(`{{define "body"}}<h1>{{.Store.Name}}</h1><p>{{.Title}}</p>
{{if .Field}}<form method="post" action="/checkout/code"><input type="hidden" name="checkout" value="{{.ID}}"><label>Discount code<input id="code" name="code" value="{{.Code}}"></label><button id="apply">Apply</button></form>{{end}}
{{if .CouponOff}}<p>Code: −{{rupees .CouponOff}}</p>{{end}}{{if .OfferOff}}<p>Card offer: −{{rupees .OfferOff}}</p>{{end}}{{if .Delivery}}<p>Delivery: {{rupees .Delivery}}</p>{{end}}
<p>To pay <b id="total">{{rupees .Total}}</b></p>
<form method="post" action="/checkout/pay"><input type="hidden" name="checkout" value="{{.ID}}">
{{if .Field}}<label>First name<input name="first" autocomplete="shipping given-name" required></label><label>Last name<input name="last" autocomplete="shipping family-name" required></label>
<label>Flat, street<input name="line" autocomplete="shipping address-line1" required></label><label>Area (if any)<input name="line2" autocomplete="shipping address-line2"></label>
{{else}}<label>Name<input name="name" autocomplete="shipping name" required></label><label>Address<textarea name="line" autocomplete="shipping street-address" required></textarea></label>{{end}}
<label>City<input name="city" autocomplete="shipping address-level2" required></label>
{{if .Field}}<label>State<select name="state" autocomplete="shipping address-level1" required><option value="">Choose</option>{{range .States}}<option>{{.}}</option>{{end}}</select></label>{{end}}
<label>PIN code<input name="pin" inputmode="numeric" pattern="[1-9][0-9]{5}" autocomplete="shipping postal-code" required></label>
<label>Phone<input name="phone" type="tel" autocomplete="shipping tel" required></label>
<label>Name on card<input name="holder" autocomplete="cc-name" required></label><label>Card number<input name="number" inputmode="numeric" autocomplete="cc-number" required></label>
{{if .Field}}<label>Expiry (MM/YY)<input name="exp" autocomplete="cc-exp" required></label>
{{else}}<label>Expiry month<input name="exp_month" autocomplete="cc-exp-month" required></label><label>Expiry year<input name="exp_year" autocomplete="cc-exp-year" required></label>{{end}}
<label>Security code<input name="cvc" inputmode="numeric" autocomplete="cc-csc" required></label><button id="pay">Pay {{rupees .Total}}</button></form>{{end}}`)
	storeOTP = page(`{{define "body"}}<h1>One more step</h1><p>We sent a code to your phone. Only you should type it.</p>{{if .Wrong}}<p id="wrong">That isn't the code.</p>{{end}}
<form method="post" action="/checkout/confirm"><input type="hidden" name="checkout" value="{{.ID}}"><label>One-time code<input name="code" inputmode="numeric" autocomplete="one-time-code" required></label><button id="confirm">Confirm</button></form>
<p><a href="/phone/{{.ID}}">Open the sample phone</a></p>{{end}}`)
	storePhone = page(`{{define "body"}}<h1>Sample phone</h1><p>Message from {{.Store.Name}}: your one-time code is <b id="sms">{{.Code}}</b>. Don't share it with anyone, and not with an agent.</p>{{end}}`)
	storeDone  = page(`{{define "body"}}<h1>Thank you</h1><p>Order <b id="order">{{.ID}}</b></p><p><a href="/orders/{{.ID}}">Your order</a></p>{{end}}`)
	storeFail  = page(`{{define "body"}}<h1>{{.Store.Name}}</h1><p id="failed">{{.Why}}</p>{{end}}`)
	storeOrder = page(`{{define "body"}}<h1>Order {{.ID}}</h1><p>{{.Title}}, {{rupees .Total}}</p><p id="state">{{if .Returned}}Returned{{else}}Delivered{{end}}</p>
{{if not .Returned}}<form method="post" action="/orders/{{.ID}}/return"><button id="return">Return it</button></form>{{end}}{{end}}`)
)

var states = []string{"Andhra Pradesh", "Assam", "Bihar", "Delhi", "Gujarat", "Haryana", "Karnataka", "Kerala", "Madhya Pradesh", "Maharashtra", "Odisha", "Punjab", "Rajasthan", "Tamil Nadu", "Telangana", "Uttar Pradesh", "West Bengal"}

func (m *Market) storeSite(s *store) http.Handler {
	mux := http.NewServeMux()
	fail := func(w http.ResponseWriter, status int, why string) {
		render(w, status, storeFail, map[string]any{"Store": s, "Why": why})
	}
	if s.Feed == "" {
		robots(mux, "User-agent: *\nDisallow: /\n")
	} else {
		robots(mux, "User-agent: *\nDisallow: /checkout\nDisallow: /orders\nDisallow: /phone\n")
	}
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, _ *http.Request) {
		items := []shop.Item{}
		for i := range s.Products {
			items = append(items, m.item(&s.Products[i]))
		}
		render(w, 200, storeFront, map[string]any{"Store": s, "Items": items})
	})
	mux.HandleFunc("GET /p/{id}", func(w http.ResponseWriter, r *http.Request) {
		p := s.product(r.PathValue("id"))
		if p == nil {
			fail(w, 404, "We don't sell that.")
			return
		}
		it := m.item(p)
		v := map[string]any{"Item": it, "Visit": visitID(r.URL.Query().Get("aff"))}
		var lines []string
		for _, o := range m.running(s) {
			lines = append(lines, fmt.Sprintf("%s cards: %d%% off up to %s on orders of %s and above", o.Bank, o.Pct, rupees(o.CapMinor), rupees(o.MinOrderMinor)))
		}
		v["Offers"] = lines
		if s.Layout != SignIn { // that store's page is plain text only
			v["Data"] = structured(p, it)
		}
		render(w, 200, storeItem, v)
	})
	mux.HandleFunc("GET /checkout", func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		p := s.product(q.Get("item"))
		if p == nil {
			fail(w, 404, "We don't sell that.")
			return
		}
		if s.Layout == SignIn {
			render(w, 200, storeWall, map[string]any{"Store": s})
			return
		}
		c := &checkout{store: s, item: m.item(p), bin: q.Get("bin"), offers: m.running(s), coupons: s.Coupons, at: m.now(), guest: s.Layout != Guest}
		if s.Layout != CodeField {
			c.code = q.Get("code")
		}
		if c.visit = visitID(q.Get("aff")); c.visit == "" {
			c.visit = m.Network.direct(q.Get("sub"), s)
		}
		c.price()
		id := newID()
		m.mu.Lock()
		m.prune()
		m.checkouts[id] = c
		m.mu.Unlock()
		m.show(w, id, c)
	})
	// on runs f with the store's open checkout the form names
	on := func(f func(w http.ResponseWriter, r *http.Request, id string, c *checkout)) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if r.ParseForm() != nil {
				fail(w, 400, "That form can't be read.")
				return
			}
			id := r.PostForm.Get("checkout")
			m.mu.Lock()
			c := m.checkouts[id]
			m.mu.Unlock()
			if c == nil || c.store != s || m.now().Sub(c.at) > keep {
				fail(w, 409, "This checkout is over.")
				return
			}
			f(w, r, id, c)
		}
	}
	mux.HandleFunc("POST /sign-in", func(w http.ResponseWriter, _ *http.Request) { fail(w, 403, "This sample store has no accounts.") })
	mux.HandleFunc("POST /checkout/guest", on(func(w http.ResponseWriter, _ *http.Request, id string, c *checkout) {
		m.mu.Lock()
		c.guest = true
		m.mu.Unlock()
		m.show(w, id, c)
	}))
	mux.HandleFunc("POST /checkout/code", on(func(w http.ResponseWriter, r *http.Request, id string, c *checkout) {
		m.mu.Lock()
		if c.order == "" && len(r.PostForm.Get("code")) <= 40 {
			c.code = strings.TrimSpace(r.PostForm.Get("code"))
			c.price()
		}
		m.mu.Unlock()
		m.show(w, id, c)
	}))
	mux.HandleFunc("POST /checkout/pay", on(func(w http.ResponseWriter, r *http.Request, id string, c *checkout) {
		if why := wrong(r.PostForm); why != "" {
			fail(w, 200, why)
			return
		}
		if s.Layout != OneTime {
			m.place(w, c)
			return
		}
		m.mu.Lock()
		if c.otp == "" {
			n, _ := rand.Int(rand.Reader, big.NewInt(1_000_000))
			c.otp = fmt.Sprintf("%06d", n)
		}
		m.mu.Unlock()
		render(w, 200, storeOTP, map[string]any{"ID": id})
	}))
	mux.HandleFunc("POST /checkout/confirm", on(func(w http.ResponseWriter, r *http.Request, id string, c *checkout) {
		m.mu.Lock()
		c.tries++
		right := c.otp != "" && c.tries <= 3 && subtle.ConstantTimeCompare([]byte(c.otp), []byte(strings.TrimSpace(r.PostForm.Get("code")))) == 1
		over := c.otp == "" || c.tries >= 3
		m.mu.Unlock()
		switch {
		case right:
			m.place(w, c)
		case over:
			fail(w, 200, "Too many wrong codes. Nothing was bought.")
		default:
			render(w, 200, storeOTP, map[string]any{"ID": id, "Wrong": true})
		}
	}))
	mux.HandleFunc("GET /phone/{id}", func(w http.ResponseWriter, r *http.Request) {
		m.mu.Lock()
		c, code := m.checkouts[r.PathValue("id")], ""
		if c != nil && c.store == s {
			code = c.otp
		}
		m.mu.Unlock()
		if code == "" {
			fail(w, 404, "No message.")
			return
		}
		render(w, 200, storePhone, map[string]any{"Store": s, "Code": code})
	})
	mux.HandleFunc("GET /orders/{id}", func(w http.ResponseWriter, r *http.Request) { m.showOrder(w, s, r.PathValue("id")) })
	mux.HandleFunc("POST /orders/{id}/return", func(w http.ResponseWriter, r *http.Request) {
		id := r.PathValue("id")
		m.mu.Lock()
		o := m.orders[id]
		first := o != nil && o.store == s && !o.returned
		if first {
			o.returned = true
		}
		m.mu.Unlock()
		if first {
			m.Network.returned(id)
		}
		m.showOrder(w, s, id)
	})
	switch s.Feed {
	case "json":
		mux.HandleFunc("GET /feed/products.json", func(w http.ResponseWriter, _ *http.Request) { writeJSON(w, m.jsonFeed(s)) })
	case "csv":
		mux.HandleFunc("GET /feed/products.csv", func(w http.ResponseWriter, _ *http.Request) { m.csvFeed(w, s) })
		mux.HandleFunc("GET /feed/coupons.csv", func(w http.ResponseWriter, _ *http.Request) { m.csvCodes(w, s) })
	}
	return mux
}

// prune forgets what is old, and everything open when there is far too much of it. The caller holds the lock.
func (m *Market) prune() {
	now := m.cfg.Now().Add(m.ahead)
	for id, c := range m.checkouts {
		if now.Sub(c.at) > keep || len(m.checkouts) >= maxKept {
			delete(m.checkouts, id)
		}
	}
	for id, o := range m.orders {
		if now.Sub(o.at) > keepOrder || len(m.orders) >= maxKept {
			delete(m.orders, id)
		}
	}
}

func (m *Market) show(w http.ResponseWriter, id string, c *checkout) {
	m.mu.Lock()
	v := map[string]any{"ID": id, "Store": c.store, "Title": c.item.Title, "Field": c.store.Layout == CodeField, "Code": c.code, "CouponOff": c.couponOff, "OfferOff": c.offerOff,
		"Delivery": c.item.Delivery, "Total": c.total, "States": states}
	guest := c.guest
	m.mu.Unlock()
	if !guest {
		render(w, 200, storeChoice, map[string]any{"ID": id, "C": c.item})
		return
	}
	render(w, 200, storePay, v)
}

// place makes the order, once for each checkout, and tells the affiliate network when a visit brought it.
func (m *Market) place(w http.ResponseWriter, c *checkout) {
	m.mu.Lock()
	first := c.order == ""
	if first {
		c.order = c.store.Prefix + "-" + strings.ToUpper(newID()[:12])
		m.orders[c.order] = &order{store: c.store, title: c.item.Title, total: c.total, at: c.at}
	}
	id, sale := c.order, c.total-c.item.Delivery
	m.mu.Unlock()
	if first && c.visit != "" && c.store.CommissionPct > 0 {
		m.Network.sold(c.visit, c.store, id, sale)
	}
	render(w, 200, storeDone, map[string]any{"ID": id})
}

func (m *Market) showOrder(w http.ResponseWriter, s *store, id string) {
	m.mu.Lock()
	o := m.orders[id]
	var v map[string]any
	if o != nil && o.store == s {
		v = map[string]any{"ID": id, "Title": o.title, "Total": o.total, "Returned": o.returned}
	}
	m.mu.Unlock()
	if v == nil {
		render(w, 404, storeFail, map[string]any{"Store": s, "Why": "No such order."})
		return
	}
	render(w, 200, storeOrder, v)
}

var (
	pinCode = regexp.MustCompile(`^[1-9][0-9]{5}$`)
	expiry  = regexp.MustCompile(`^(0?[1-9]|1[0-2])/([0-9]{2}|20[0-9]{2})$`)
	cvc     = regexp.MustCompile(`^[0-9]{3,4}$`)
)

// wrong is what the form lacks, as a store would say it; the values are looked at and not kept.
func wrong(f url.Values) string {
	switch {
	case strings.TrimSpace(f.Get("name")+f.Get("first")) == "" || strings.TrimSpace(f.Get("line")) == "" || strings.TrimSpace(f.Get("city")) == "" || !pinCode.MatchString(f.Get("pin")):
		return "The address isn't complete."
	case f.Has("state") && f.Get("state") == "":
		return "Choose a state."
	case !cardOK(f):
		return "Payment failed: check the card."
	}
	return ""
}

// cardOK looks at a card's form only.
func cardOK(f url.Values) bool {
	exp := f.Get("exp")
	if exp == "" {
		exp = f.Get("exp_month") + "/" + f.Get("exp_year")
	}
	return luhn(strings.ReplaceAll(f.Get("number"), " ", "")) && expiry.MatchString(exp) && cvc.MatchString(f.Get("cvc"))
}

func luhn(n string) bool {
	if len(n) < 12 || len(n) > 19 {
		return false
	}
	sum := 0
	for i := range n {
		d := int(n[len(n)-1-i]) - '0'
		if d < 0 || d > 9 {
			return false
		}
		if i%2 == 1 {
			if d *= 2; d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	return sum%10 == 0
}

// ---- what the stores publish ------------------------------------------------------------------------------------------

func amount(minor int64) string { return fmt.Sprintf("%d.%02d", minor/100, minor%100) }

// structured is the page's schema.org data, as stores put it there for search engines.
func structured(p *product, it shop.Item) template.JS {
	b, _ := json.Marshal(map[string]any{"@context": "https://schema.org", "@type": "Product", "name": p.Name, "category": p.Category, "sku": p.ID,
		"aggregateRating": map[string]any{"@type": "AggregateRating", "ratingValue": p.Rating, "ratingCount": p.Ratings},
		"offers": map[string]any{"@type": "Offer", "price": amount(it.Price), "priceCurrency": "INR", "availability": "https://schema.org/InStock",
			"shippingDetails": map[string]any{"@type": "OfferShippingDetails", "shippingRate": map[string]any{"@type": "MonetaryAmount", "value": amount(it.Delivery), "currency": "INR"},
				"shippingDestination": map[string]any{"@type": "DefinedRegion", "addressCountry": "IN"}}}})
	return template.JS(b) // json.Marshal escapes <, > and &, so the data can't end the script element
}

// jsonFeed is the shape of a store with an API: amounts as decimal strings, codes beside the items.
func (m *Market) jsonFeed(s *store) map[string]any {
	items, codes := []any{}, []any{}
	for i := range s.Products {
		p := &s.Products[i]
		it := m.item(p)
		items = append(items, map[string]any{"sku": p.ID, "title": p.Name, "category": p.Category, "type": p.Kind, "group": p.Model, "price": map[string]string{"value": amount(it.Price), "currency": "INR"},
			"shipping": amount(it.Delivery), "availability": "in stock", "rating": map[string]any{"value": p.Rating, "count": p.Ratings}, "link": m.page(s, p)})
	}
	for _, c := range s.Coupons {
		d := map[string]any{"code": c.Code, "off": amount(c.CapMinor), "min_order": amount(c.MinOrderMinor), "ends": m.date(2).Format("2006-01-02"), "with_card_offer": c.WithBankOffer}
		if c.Pct > 0 {
			d["percent"] = c.Pct
		}
		codes = append(codes, d, map[string]any{"code": "LASTWEEK", "off": "2000.00", "min_order": "0.00", "ends": m.date(-7).Format("2006-01-02"), "with_card_offer": true})
	}
	return map[string]any{"simulated": true, "store": s.Name, "items": items, "codes": codes}
}

// csvFeed is a spreadsheet's export: amounts as people write them.
func (m *Market) csvFeed(w http.ResponseWriter, s *store) {
	w.Header().Set("Content-Type", "text/csv; charset=utf-8")
	c := csv.NewWriter(w)
	_ = c.Write([]string{"SKU", "Product", "Category", "Type", "Group", "Price", "Delivery", "In stock", "Rating", "Ratings", "Link"})
	for i := range s.Products {
		p := &s.Products[i]
		it := m.item(p)
		delivery := "Free"
		if it.Delivery > 0 {
			delivery = rupees(it.Delivery)
		}
		_ = c.Write([]string{p.ID, p.Name, p.Category, p.Kind, p.Model, rupees(it.Price), delivery, "yes", fmt.Sprint(p.Rating), fmt.Sprint(p.Ratings), m.page(s, p)})
	}
	c.Flush()
}

func (m *Market) csvCodes(w http.ResponseWriter, s *store) {
	w.Header().Set("Content-Type", "text/csv; charset=utf-8")
	c := csv.NewWriter(w)
	_ = c.Write([]string{"Code", "Percent", "Up to", "Least order", "Valid till", "With card offers"})
	for _, k := range s.Coupons {
		pct, with := "", "no"
		if k.Pct > 0 {
			pct = fmt.Sprint(k.Pct)
		}
		if k.WithBankOffer {
			with = "yes"
		}
		_ = c.Write([]string{k.Code, pct, rupees(k.CapMinor), rupees(k.MinOrderMinor), m.day(4), with})
	}
	c.Flush()
}
