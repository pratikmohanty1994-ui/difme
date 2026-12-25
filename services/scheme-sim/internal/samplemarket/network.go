package samplemarket

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/csv"
	"encoding/hex"
	"log/slog"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

// NetworkID is the network's name at OfferMate; publisher is OfferMate's there.
const NetworkID, publisher = "sample-affiliate", "offermate"

// NetworkConfig: PostbackURL is where reports go (…/v1/referrals/sample-affiliate/postback), signed with Key; without one
// they are only kept. An order is confirmed ConfirmAfter its purchase unless it comes back first.
type NetworkConfig struct {
	PostbackURL, Key string
	ConfirmAfter     time.Duration
	HTTP             *http.Client
}

// Network is the affiliate network between the stores and OfferMate. It words things its own way (subid, txn, state,
// amount, payout; Tracked, Validated, Declined), as real ones do; OfferMate has a profile for that.
type Network struct {
	cfg     NetworkConfig
	now     func() time.Time // the market's clock: it has a lock of its own and never takes this one
	storeOf func(string) *store

	mu        sync.Mutex
	visits    map[string]visit
	sales     map[string]*sale
	postbacks []*postback
	poke      chan struct{}
}

type visit struct {
	sub, store string
	at         time.Time
}

type sale struct {
	sub, store   string
	order, state string
	amount, paid int64
	at           time.Time
}

type postback struct {
	Query     string    `json:"query"`
	State     string    `json:"state"`
	Order     string    `json:"order"`
	Tries     int       `json:"tries"`
	Delivered bool      `json:"delivered"`
	Answer    int       `json:"answer"` // the last HTTP status; 0: none
	next      time.Time // real time, not the simulator's
}

const tracked, validated, declined = "Tracked", "Validated", "Declined"

var (
	click     = regexp.MustCompile(`^[0-9a-f]{32}$`)
	visitForm = regexp.MustCompile(`^v[0-9a-f]{32}$`)
)

// visitID is s when it can be a visit's id, else "".
func visitID(s string) string {
	if visitForm.MatchString(s) {
		return s
	}
	return ""
}

func newNetwork(cfg NetworkConfig, now func() time.Time, storeOf func(string) *store) *Network {
	if cfg.HTTP == nil {
		cfg.HTTP = &http.Client{Timeout: 10 * time.Second}
	}
	return &Network{cfg: cfg, now: now, storeOf: storeOf, visits: map[string]visit{}, sales: map[string]*sale{}, poke: make(chan struct{}, 1)}
}

func (n *Network) visited(sub string, s *store) string {
	id := "v" + newID()
	n.mu.Lock()
	defer n.mu.Unlock()
	if len(n.visits) >= maxKept {
		for k, v := range n.visits {
			if now := n.now(); now.Sub(v.at) > keep || len(n.visits) >= 2*maxKept {
				delete(n.visits, k)
			}
		}
	}
	n.visits[id] = visit{sub: sub, store: s.ID, at: n.now()}
	return id
}

// direct records a visit for a click id a buyer brought straight to the store (its agent has no page to go through).
func (n *Network) direct(sub string, s *store) string {
	if !click.MatchString(sub) || s.CommissionPct == 0 {
		return ""
	}
	return n.visited(sub, s)
}

// handler is the network's public side: the tracked link. It leads to the stores it works with and nowhere else.
func (n *Network) handler(domain string) http.Handler {
	mux := http.NewServeMux()
	robots(mux, "User-agent: *\nDisallow: /\n")
	mux.HandleFunc("GET /go", func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		to, err := url.Parse(q.Get("to"))
		var s *store
		if err == nil && to.Scheme == "https" && to.User == nil {
			if id, ok := strings.CutSuffix(to.Host, "-sim."+domain); ok {
				s = n.storeOf(id)
			}
		}
		if s == nil || s.CommissionPct == 0 || q.Get("pub") != publisher || !click.MatchString(q.Get("sub")) {
			http.Error(w, "not a link of this network (simulated)", http.StatusBadRequest)
			return
		}
		at := to.Query()
		at.Set("aff", n.visited(q.Get("sub"), s))
		to.RawQuery, to.Fragment = at.Encode(), ""
		http.Redirect(w, r, to.String(), http.StatusFound)
	})
	return mux
}

// sold is a store's report of an order a visit brought.
func (n *Network) sold(visit string, s *store, order string, amount int64) {
	n.mu.Lock()
	defer n.mu.Unlock()
	v, ok := n.visits[visit]
	if !ok || v.store != s.ID {
		return
	}
	for k, old := range n.sales {
		if len(n.sales) >= maxKept || n.now().Sub(old.at) > keepOrder {
			delete(n.sales, k)
		}
	}
	x := &sale{sub: v.sub, store: s.ID, order: order, state: tracked, amount: amount, paid: amount * s.CommissionPct / 100, at: n.now()}
	n.sales[order] = x
	n.report(x)
}

// returned is a store's report that an order came back, before or after it was confirmed.
func (n *Network) returned(order string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if x := n.sales[order]; x != nil && x.state != declined {
		x.state, x.paid = declined, 0
		n.report(x)
	}
}

// report queues a postback about x as it is now. The caller holds the lock.
func (n *Network) report(x *sale) {
	q := "subid=" + x.sub + "&txn=" + x.order + "&state=" + x.state + "&amount=" + amount(x.amount) + "&payout=" + amount(x.paid)
	if n.cfg.Key != "" {
		q += "&sig=" + Sign(n.cfg.Key, q)
	}
	if len(n.postbacks) >= maxKept {
		n.postbacks = n.postbacks[1:]
	}
	n.postbacks = append(n.postbacks, &postback{Query: q, State: x.state, Order: x.order})
	n.wake()
}

// Sign is the network's signature over the query as sent: hex HMAC-SHA256.
func Sign(key, query string) string {
	m := hmac.New(sha256.New, []byte(key))
	m.Write([]byte(query))
	return hex.EncodeToString(m.Sum(nil))
}

func (n *Network) wake() {
	select {
	case n.poke <- struct{}{}:
	default:
	}
}

// Run confirms orders and delivers postbacks until the process ends.
func (n *Network) Run() {
	t := time.NewTicker(5 * time.Second)
	for {
		n.Step()
		select {
		case <-t.C:
		case <-n.poke:
		}
	}
}

// Step confirms what is due and sends every postback whose turn it is, an order's in the order they happened: a later one
// waits for the earlier.
func (n *Network) Step() {
	n.mu.Lock()
	due := make([]*sale, 0)
	for _, x := range n.sales {
		if x.state == tracked && n.now().Sub(x.at) >= n.cfg.ConfirmAfter {
			due = append(due, x)
		}
	}
	sort.Slice(due, func(i, j int) bool { return due[i].order < due[j].order })
	for _, x := range due {
		x.state = validated
		n.report(x)
	}
	var send []*postback
	waits := map[string]bool{}
	for _, p := range n.postbacks {
		if p.Delivered || p.Tries >= maxTries {
			continue
		}
		if !waits[p.Order] && n.cfg.PostbackURL != "" && !time.Now().Before(p.next) {
			send = append(send, p)
		}
		waits[p.Order] = true
	}
	n.mu.Unlock()
	for _, p := range send {
		status := 0
		if r, err := n.cfg.HTTP.Get(n.cfg.PostbackURL + "?" + p.Query); err == nil {
			_ = r.Body.Close()
			status = r.StatusCode
		}
		n.mu.Lock()
		p.Tries, p.Answer, p.Delivered = p.Tries+1, status, status == http.StatusOK
		p.next = time.Now().Add(min(5*time.Second<<p.Tries, 10*time.Minute))
		n.mu.Unlock()
		slog.Info("sample affiliate network: postback", "order", p.Order, "state", p.State, "answer", status, "try", p.Tries)
	}
	if len(send) > 0 {
		n.wake() // what waited for these
	}
}

const maxTries = 20

// statement is a month's list of orders as the network sees them, in its own columns. contradict names an order it states
// the other way round, as a network's own mistake.
func (n *Network) statement(w http.ResponseWriter, month, contradict string) {
	n.mu.Lock()
	var rows [][]string
	for _, x := range n.sales {
		if x.at.In(ist).Format("2006-01") != month {
			continue
		}
		state, paid := x.state, x.paid
		if x.order == contradict {
			if state, paid = validated, x.amount*n.storeOf(x.store).CommissionPct/100; x.state == validated {
				state, paid = tracked, x.paid
			}
		}
		rows = append(rows, []string{x.order, x.sub, x.at.In(ist).Format("02/01/2006"), state, rupees(x.amount), rupees(paid)})
	}
	n.mu.Unlock()
	sort.Slice(rows, func(i, j int) bool { return rows[i][0] < rows[j][0] })
	w.Header().Set("Content-Type", "text/csv; charset=utf-8")
	c := csv.NewWriter(w)
	_ = c.Write([]string{"Order ID", "Sub ID", "Date", "State", "Order value", "Payout"})
	_ = c.WriteAll(rows)
}

var monthForm = regexp.MustCompile(`^20[0-9]{2}-(0[1-9]|1[0-2])$`)

func (n *Network) control(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/postbacks", func(w http.ResponseWriter, _ *http.Request) {
		n.mu.Lock()
		out := make([]postback, 0, len(n.postbacks))
		for _, p := range n.postbacks {
			out = append(out, *p)
		}
		n.mu.Unlock()
		writeJSON(w, map[string]any{"simulated": true, "postbacks": out})
	})
	// ?month=2026-12, or the month of ?order=; ?contradict= names an order to state wrongly
	mux.HandleFunc("GET /v1/statement", func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		month, at := q.Get("month"), n.now()
		n.mu.Lock()
		if x := n.sales[q.Get("order")]; x != nil {
			at = x.at
		}
		n.mu.Unlock()
		if month == "" {
			month = at.In(ist).Format("2006-01")
		}
		if !monthForm.MatchString(month) {
			http.Error(w, "month: 2026-12", http.StatusBadRequest)
			return
		}
		n.statement(w, month, q.Get("contradict"))
	})
}
