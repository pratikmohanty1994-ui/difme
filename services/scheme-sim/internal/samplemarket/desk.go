package samplemarket

import (
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/shop"
)

// deskItem is something the desk sells (ADR-047): a departure for a day and some people, a plan for a number, or a bill
// whose amount is the one printed on it.
type deskItem struct {
	ID, Name, Category, Kind string
	Price                    int64          // per person, or the plan's; a bill's own amount is given
	Booking, Bill            map[string]any // as OfferMate's catalogue has them
	Account                  *regexp.Regexp // the number a plan or bill is for
}

func (d *deskItem) open() bool { return d.Bill["open"] == true }

// desk is where nothing is delivered: no address is asked for, and its prices stand still.
var desk = &store{ID: "juniper", Name: "Juniper Sample Desk", Prefix: "JNP"}

var deskItems = []*deskItem{
	{ID: "juniper-bus", Name: "Bengaluru to Mysuru sample coach", Category: "Travel", Kind: "bus", Price: 45000,
		Booking: map[string]any{"sort": "bus", "from": "Bengaluru", "to": "Mysuru", "time": "21:30", "minutes": 210}},
	{ID: "juniper-plan", Name: "Sample Mobile, 84 days", Category: "Recharge", Kind: "bill", Price: 85900, Account: regexp.MustCompile(`^[0-9]{10}$`),
		Bill: map[string]any{"sort": "mobile", "account": "mobile number", "min": 10, "max": 10, "digits": true}},
	{ID: "juniper-power", Name: "Sample Power", Category: "Bills", Kind: "bill", Price: 100000, Account: regexp.MustCompile(`^[A-Za-z0-9-]{6,13}$`),
		Bill: map[string]any{"sort": "electricity", "account": "consumer number", "min": 6, "max": 13, "open": true}},
}

func deskItemOf(id string) *deskItem {
	for _, d := range deskItems {
		if d.ID == id {
			return d
		}
	}
	return nil
}

var (
	deskFront = page(`{{define "body"}}<h1>{{.Store.Name}}</h1><ul>{{range .Items}}<li>{{.Name}}{{if not (index .Bill "open")}} {{rupees .Price}}{{end}}</li>{{end}}</ul>{{end}}`)
	deskPay   = page(`{{define "body"}}<h1>{{.Store.Name}}</h1><p id="what">{{.Title}}</p><p>To pay <b id="total">{{rupees .Total}}</b></p>
<form method="post" action="/checkout/pay"><input type="hidden" name="checkout" value="{{.ID}}">
{{if .Traveller}}<label>Traveller<input name="name" autocomplete="name" required></label><label>Phone for the ticket<input name="phone" type="tel" autocomplete="tel" required></label>{{end}}
<label>Name on card<input name="holder" autocomplete="cc-name" required></label><label>Card number<input name="number" inputmode="numeric" autocomplete="cc-number" required></label>
<label>Expiry (MM/YY)<input name="exp" autocomplete="cc-exp" required></label><label>Security code<input name="cvc" inputmode="numeric" autocomplete="cc-csc" required></label>
<button id="pay">Pay {{rupees .Total}}</button></form>{{end}}`)
	deskAmount = regexp.MustCompile(`^([0-9]{1,6})(?:\.([0-9]{2}))?$`)
	deskDay    = regexp.MustCompile(`^20[0-9]{2}-[0-9]{2}-[0-9]{2}$`)
	phone      = regexp.MustCompile(`^(\+91)?[6-9][0-9]{9}$`)
)

// ask is what a link to the checkout asks for: the item at its whole price, or what is wrong with it.
func (d *deskItem) ask(q url.Values, today string) (shop.Item, string) {
	it := shop.Item{ID: d.ID, Title: d.Name, Category: d.Category, Price: d.Price}
	if d.Booking != nil {
		day, people := q.Get("date"), q.Get("people")
		n, err := strconv.Atoi(people)
		if !deskDay.MatchString(day) || day < today {
			return it, "Choose a day from today on."
		}
		if err != nil || n < 1 || n > 9 {
			return it, "Choose 1 to 9 people."
		}
		it.Price, it.Title = d.Price*int64(n), fmt.Sprintf("%s, %s, %d seats", d.Name, day, n)
		return it, ""
	}
	account := q.Get("account")
	if !d.Account.MatchString(account) {
		return it, "We don't know this number."
	}
	it.Title += ", ending " + account[len(account)-4:]
	if d.open() {
		m := deskAmount.FindStringSubmatch(q.Get("amount"))
		if m == nil {
			return it, "Enter the amount on the bill."
		}
		whole, _ := strconv.ParseInt(m[1], 10, 64)
		part, _ := strconv.ParseInt("0"+m[2], 10, 64)
		if it.Price = whole*100 + part; it.Price < 1000 {
			return it, "Enter the amount on the bill."
		}
	}
	return it, ""
}

func (m *Market) deskSite() http.Handler {
	mux := http.NewServeMux()
	robots(mux, "User-agent: *\nDisallow: /checkout\nDisallow: /orders\n")
	fail := func(w http.ResponseWriter, status int, why string) {
		render(w, status, storeFail, map[string]any{"Store": desk, "Why": why})
	}
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, _ *http.Request) {
		render(w, 200, deskFront, map[string]any{"Store": desk, "Items": deskItems})
	})
	mux.HandleFunc("GET /checkout", func(w http.ResponseWriter, r *http.Request) {
		d := deskItemOf(r.URL.Query().Get("item"))
		if d == nil {
			fail(w, 404, "We don't sell that.")
			return
		}
		it, why := d.ask(r.URL.Query(), m.date(0).Format("2006-01-02"))
		if why != "" {
			fail(w, 422, why)
			return
		}
		id := newID()
		m.mu.Lock()
		m.prune()
		m.checkouts[id] = &checkout{store: desk, item: it, total: it.Price, at: m.cfg.Now().Add(m.ahead)}
		m.mu.Unlock()
		render(w, 200, deskPay, map[string]any{"ID": id, "Store": desk, "Title": it.Title, "Total": it.Price, "Traveller": d.Booking != nil})
	})
	mux.HandleFunc("POST /checkout/pay", func(w http.ResponseWriter, r *http.Request) {
		if r.ParseForm() != nil {
			fail(w, 400, "The form can't be read.")
			return
		}
		m.mu.Lock()
		c := m.checkouts[r.PostForm.Get("checkout")]
		m.mu.Unlock()
		switch {
		case c == nil || c.store != desk:
			fail(w, 409, "This checkout is over.")
		case deskItemOf(c.item.ID).Booking != nil && (strings.TrimSpace(r.PostForm.Get("name")) == "" || !phone.MatchString(r.PostForm.Get("phone"))):
			fail(w, 200, "Who travels, and which phone gets the ticket?")
		case !cardOK(r.PostForm):
			fail(w, 200, "Payment failed: check the card.")
		default:
			m.place(w, c)
		}
	})
	mux.HandleFunc("GET /orders/{id}", func(w http.ResponseWriter, r *http.Request) { m.showOrder(w, desk, r.PathValue("id")) })
	return mux
}

// deskCatalogue is the desk and what it sells, as OfferMate's operator describes them.
func (m *Market) deskCatalogue() (any, []any) {
	st := map[string]any{"id": desk.ID, "name": desk.Name, "hosts": []string{desk.host() + "." + m.cfg.Domain}, "cardForm": map[string]any{
		"cart":  "http://" + desk.host() + "." + m.cfg.Internal + "/checkout?item={product}&date={date}&people={people}&account={account}&amount={amount}",
		"total": "#total", "pay": "#pay", "done": "#order", "failed": "#failed"}}
	var ps []any
	for _, d := range deskItems {
		p := map[string]any{"id": d.ID, "name": d.Name, "category": d.Category, "store": desk.ID, "listMinor": d.Price, "kind": d.Kind}
		if d.Booking != nil {
			p["booking"] = d.Booking
		} else {
			p["bill"] = d.Bill
		}
		ps = append(ps, p)
	}
	return st, ps
}
