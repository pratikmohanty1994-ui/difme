// Package billsim simulates a network of billers for the commerce engine (ADR-043): who can be paid, what an account owes
// this month, and the payment of that bill. It is a simulator: every answer carries "simulated": true, the billers, the
// amounts and the messages are DIFME's own, and nothing here claims to be NPCI's or Bharat Connect's behaviour.
//
// What an account owes follows from its number and the month, so a restart changes nothing but which bills were paid. Two
// kinds of account behave specially, for tests: one that ends in 00 owes nothing, and one that ends in 99 has its
// payment refused.
package billsim

import (
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"io"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"
)

type Biller struct {
	ID       string `json:"biller_id"`
	Name     string `json:"name"`
	Category string `json:"category"`
	Account  string `json:"account_format"` // for the person who types it
	pattern  *regexp.Regexp
}

var billers = []Biller{
	{"sim-electricity", "Sample Electricity (simulated)", "electricity", "two letters and 8 digits, e.g. EL12345678", regexp.MustCompile(`^[A-Z]{2}[0-9]{8}$`)},
	{"sim-water", "Sample Water Board (simulated)", "water", "W and 7 digits, e.g. W1234567", regexp.MustCompile(`^W[0-9]{7}$`)},
	{"sim-broadband", "Sample Broadband (simulated)", "broadband", "BB- and 6 digits, e.g. BB-123456", regexp.MustCompile(`^BB-[0-9]{6}$`)},
}

// Bill is what an account owes for one month. Ref stands for the account, so that callers need not keep its number; a
// real network would make it with a key.
type Bill struct {
	Biller      string `json:"biller_id"`
	BillerName  string `json:"biller_name"`
	Ref         string `json:"account_ref"`
	Period      string `json:"period"`
	AmountMinor int64  `json:"amount_minor"`
	Currency    string `json:"currency"`
	DueOn       string `json:"due_on"`
	Paid        bool   `json:"paid"` // or nothing was owed
	Simulated   bool   `json:"simulated"`
}

type payment struct {
	ID          string `json:"payment_id"`
	Ref         string `json:"account_ref"`
	Period      string `json:"period"`
	AmountMinor int64  `json:"amount_minor"`
}

type Network struct {
	Now  func() time.Time
	mu   sync.Mutex
	paid map[string]string  // account and month -> the payment that paid it
	done map[string]payment // by payment id
}

func New() *Network {
	return &Network{Now: time.Now, paid: map[string]string{}, done: map[string]payment{}}
}

// letters writes a hash as 32 letters: no run of digits in it can read as someone's number.
func letters(s string) string {
	h := sha256.Sum256([]byte(s))
	b := make([]byte, 32)
	for i := range b {
		b[i] = 'a' + h[i]%26
	}
	return string(b)
}

var ist = time.FixedZone("IST", 19800)

// ref marks the two special kinds of account, which is all that a payment is told about it.
func ref(biller, account string) string {
	end := map[string]string{"00": "-none", "99": "-refuse"}[account[len(account)-2:]]
	return biller + "." + letters(biller+"/"+account) + end
}

func owed(ref, period string) int64 {
	if strings.HasSuffix(ref, "-none") {
		return 0
	}
	h := sha256.Sum256([]byte(ref + "/" + period))
	return 10_000 + int64(binary.BigEndian.Uint32(h[:])%50_000) // 100.00 to 599.99
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func refuse(w http.ResponseWriter, code int, reason string) {
	reply(w, code, map[string]any{"reason": reason, "simulated": true})
}

func read(w http.ResponseWriter, r *http.Request, v any) bool {
	d := json.NewDecoder(io.LimitReader(r.Body, 4<<10))
	d.DisallowUnknownFields()
	if d.Decode(v) != nil {
		refuse(w, 400, "invalid_body")
		return false
	}
	return true
}

// Handler serves /bills/v1. A refusal is 422 with its reason; the same payment id again gets the first answer.
func (n *Network) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /bills/v1/billers", func(w http.ResponseWriter, _ *http.Request) {
		reply(w, 200, map[string]any{"billers": billers, "simulated": true})
	})
	mux.HandleFunc("POST /bills/v1/fetch", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			Biller  string `json:"biller_id"`
			Account string `json:"account"`
		}
		if !read(w, r, &q) {
			return
		}
		for _, b := range billers {
			if b.ID != q.Biller {
				continue
			}
			if !b.pattern.MatchString(q.Account) {
				refuse(w, 422, "invalid_account")
				return
			}
			now := n.Now().In(ist)
			x := Bill{Biller: b.ID, BillerName: b.Name, Ref: ref(b.ID, q.Account), Period: now.Format("2006-01"), Currency: "INR",
				DueOn: now.Format("2006-01") + "-20", Simulated: true}
			x.AmountMinor = owed(x.Ref, x.Period)
			n.mu.Lock()
			x.Paid = x.AmountMinor == 0 || n.paid[x.Ref+"/"+x.Period] != ""
			n.mu.Unlock()
			reply(w, 200, x)
			return
		}
		refuse(w, 422, "unknown_biller")
	})
	mux.HandleFunc("POST /bills/v1/payments", func(w http.ResponseWriter, r *http.Request) {
		var p payment
		if !read(w, r, &p) {
			return
		}
		if len(p.ID) < 8 || len(p.ID) > 64 {
			refuse(w, 400, "invalid_body")
			return
		}
		n.mu.Lock()
		defer n.mu.Unlock()
		if had, ok := n.done[p.ID]; ok {
			if had != p {
				refuse(w, 409, "payment_id_used")
				return
			}
			reply(w, 200, receipt(p))
			return
		}
		bill := p.Ref + "/" + p.Period
		switch {
		case strings.HasSuffix(p.Ref, "-refuse"):
			refuse(w, 422, "biller_refused")
		case n.paid[bill] != "":
			refuse(w, 422, "already_paid")
		case p.AmountMinor <= 0 || p.AmountMinor != owed(p.Ref, p.Period):
			refuse(w, 422, "amount_changed")
		default:
			n.paid[bill], n.done[p.ID] = p.ID, p
			reply(w, 200, receipt(p))
		}
	})
	return mux
}

func receipt(p payment) map[string]any {
	return map[string]any{"receipt": "sim-" + letters(p.ID)[:16], "simulated": true}
}
