// Package bureau simulates the card bureau (ADR-024): it takes the issuer's personalisation file, checks it as a bureau
// would, "makes" and "posts" the cards and tells the issuer about each step. No card is made; what is real is the file,
// its checks and the reports. The keys in the file are opened only by the bureau's own security module, which gets the
// transport key from the issuer's module. Card numbers and codes stay in this process while a file is checked, are never
// logged and are not kept: afterwards a card is its id at the issuer.
package bureau

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"
)

// States, as the issuer names them (services/card-issuer internal/issuer bureau.go).
const (
	Made     = "MADE"
	Posted   = "POSTED"
	Returned = "RETURNED"
	Rejected = "REJECTED"
)

// keep is how many posted cards the bureau remembers, so that one can come back.
const keep = 5000

// Bureau holds the cards it is working on, in memory: after a restart the issuer sends an unanswered order again.
type Bureau struct {
	Issuer    string        // card-issuer
	IssuerHSM string        // the issuer's security module: the transport key, for this module only
	HSM       string        // the bureau's own security module
	Make      time.Duration // time to make a card, and then to post it
	Post      time.Duration
	Batch     int // cards per file
	HTTP      *http.Client

	now  func() time.Time
	mu   sync.Mutex
	jobs []*job // oldest first
}

type job struct {
	card, order   string
	state, reason string    // what to tell the issuer next
	at            time.Time // when
	posted        bool
}

func New(issuer, issuerHSM, hsm string) *Bureau {
	trim := func(s string) string { return strings.TrimRight(s, "/") }
	return &Bureau{Issuer: trim(issuer), IssuerHSM: trim(issuerHSM), HSM: trim(hsm), Make: 10 * time.Second, Post: 10 * time.Second, Batch: 20,
		HTTP: &http.Client{Timeout: 60 * time.Second}, now: time.Now}
}

// Pass does what is due: tell the issuer how far its cards got, then take its next file.
func (b *Bureau) Pass(ctx context.Context) error {
	return errors.Join(b.report(ctx), b.take(ctx))
}

func (b *Bureau) take(ctx context.Context) error {
	var o struct {
		Order   string   `json:"order"`
		CardIDs []string `json:"cardIds"`
		File    string   `json:"file"`
	}
	if err := b.call(ctx, "POST", b.Issuer+"/v1/perso/orders", map[string]int{"max": b.Batch}, &o); err != nil {
		return fmt.Errorf("the issuer's next file: %w", err)
	}
	if len(o.CardIDs) == 0 {
		return nil
	}
	f, err := Parse(o.File, b.now())
	if err == nil && len(f.Cards) != len(o.CardIDs) {
		err = errors.New("the file and its order differ in the number of cards")
	}
	refused, jobs := 0, make([]*job, 0, len(o.CardIDs))
	for n, id := range o.CardIDs {
		cardErr := err
		if cardErr == nil {
			cardErr = f.Cards[n].Err
		}
		if cardErr == nil {
			if cardErr = b.openKeys(ctx, f.KCV, f.Cards[n]); errors.Is(cardErr, errAway) {
				return cardErr // our own trouble, not the file's: the issuer sends an unanswered order again
			}
		}
		j := &job{card: id, order: o.Order, state: Made, at: b.now().Add(b.Make)}
		if cardErr != nil {
			refused++
			j.state, j.reason, j.at = Rejected, cardErr.Error(), b.now()
		}
		jobs = append(jobs, j)
	}
	b.mu.Lock()
	b.jobs = append(b.jobs, jobs...)
	b.mu.Unlock()
	slog.Info("bureau: file taken (simulated)", "order", o.Order, "cards", len(o.CardIDs), "refused", refused)
	return nil
}

// report tells the issuer what is due. A card it no longer wants (made again, or closed) is dropped.
func (b *Bureau) report(ctx context.Context) error {
	b.mu.Lock()
	due := []*job{}
	for _, j := range b.jobs {
		if j.state != "" && !j.at.After(b.now()) {
			due = append(due, j)
		}
	}
	b.mu.Unlock()
	for _, j := range due {
		err := b.tell(ctx, j)
		if err != nil && !errors.Is(err, errRefused) {
			return fmt.Errorf("card %s: %w", j.card, err)
		}
		b.mu.Lock()
		switch {
		case err != nil:
			slog.Warn("bureau: dropped", "card", j.card, "err", err)
			b.drop(j)
		case j.state == Made:
			j.state, j.at = Posted, b.now().Add(b.Post)
		case j.state == Posted:
			j.state, j.posted = "", true
		default: // rejected
			b.drop(j)
		}
		b.mu.Unlock()
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	posted := 0
	for _, j := range b.jobs {
		if j.posted {
			posted++
		}
	}
	b.jobs = slices.DeleteFunc(b.jobs, func(j *job) bool {
		if j.posted && posted > keep {
			posted--
			return true
		}
		return false
	})
	return nil
}

func (b *Bureau) tell(ctx context.Context, j *job) error {
	return b.call(ctx, "PUT", b.Issuer+"/v1/perso/cards/"+j.card, map[string]string{"order": j.order, "state": j.state, "reason": j.reason}, nil)
}

func (b *Bureau) drop(j *job) {
	b.jobs = slices.DeleteFunc(b.jobs, func(x *job) bool { return x == j })
}

// ErrNotPosted: the bureau has no such card in the post.
var ErrNotPosted = errors.New("not a card this bureau has posted")

// Return simulates a posted card that comes back undelivered.
func (b *Bureau) Return(ctx context.Context, card, reason string) error {
	b.mu.Lock()
	i := slices.IndexFunc(b.jobs, func(j *job) bool { return j.card == card && j.posted })
	if i < 0 {
		b.mu.Unlock()
		return ErrNotPosted
	}
	back := *b.jobs[i]
	b.mu.Unlock()
	back.state, back.reason = Returned, reason
	if err := b.tell(ctx, &back); err != nil {
		return err
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.jobs = slices.DeleteFunc(b.jobs, func(j *job) bool { return j.card == card && j.order == back.order })
	return nil
}

// openKeys has the bureau's security module open the card's keys under the transport key the file names. The module
// fetches that key from the issuer's module when it has none (after a restart).
func (b *Bureau) openKeys(ctx context.Context, kcv string, c Card) error {
	var got struct {
		KekKcv string `json:"kekKcv"`
	}
	check := func() error { return b.call(ctx, "POST", b.HSM+"/v1/card/check", c.keys, &got) }
	err := check()
	if err != nil && strings.Contains(err.Error(), "no ZMK key") {
		if err := b.fetchKEK(ctx); err != nil {
			return fmt.Errorf("transport key: %w: %w", errAway, err)
		}
		err = check()
	}
	switch {
	case errors.Is(err, errRefused):
		return errors.New("the keys do not open under the transport key")
	case err != nil:
		return fmt.Errorf("security module: %w", err)
	case !strings.EqualFold(got.KekKcv, kcv):
		return errors.New("made for another transport key")
	}
	return nil
}

func (b *Bureau) fetchKEK(ctx context.Context) error {
	var pub struct{ X5c string }
	if err := b.call(ctx, "GET", b.HSM+"/v1/certs/kex-rsa", nil, &pub); err != nil {
		return err
	}
	var k, got struct{ Wrapped, Kcv string }
	if err := b.call(ctx, "POST", b.IssuerHSM+"/v1/keys/export", map[string]string{"key": "perso-kek", "publicKey": pub.X5c}, &k); err != nil {
		return err
	}
	if err := b.call(ctx, "POST", b.HSM+"/v1/keys/import", map[string]string{"label": "perso-kek", "type": "ZMK", "wrapped": k.Wrapped}, &got); err != nil {
		return err
	}
	if got.Kcv != k.Kcv {
		return errors.New("check value differs")
	}
	return nil
}

var (
	errRefused = errors.New("refused")     // the other side said no: asking again won't help
	errAway    = errors.New("unavailable") // it couldn't be asked, or failed
)

func (b *Bureau) call(ctx context.Context, method, url string, in, out any) error {
	var body io.Reader
	if in != nil {
		p, err := json.Marshal(in)
		if err != nil {
			return err
		}
		body = bytes.NewReader(p)
	}
	req, err := http.NewRequestWithContext(ctx, method, url, body)
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	res, err := b.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %w", errAway, err)
	}
	defer res.Body.Close()
	p, err := io.ReadAll(io.LimitReader(res.Body, 8<<20)) // 500 cards at ~5 kB
	if err != nil {
		return fmt.Errorf("%w: %w", errAway, err)
	}
	if res.StatusCode/100 != 2 {
		kind := errAway
		switch res.StatusCode {
		case http.StatusBadRequest, http.StatusNotFound, http.StatusConflict, http.StatusUnprocessableEntity:
			kind = errRefused
		}
		return fmt.Errorf("%w: HTTP %d %.200s", kind, res.StatusCode, p)
	}
	if out == nil {
		return nil
	}
	return json.Unmarshal(p, out)
}

// Handler: GET /healthz; POST /v1/returns {"cardId","reason"} simulates a card that comes back in the post.
func (b *Bureau) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	mux.HandleFunc("POST /v1/returns", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ CardID, Reason string }
		w.Header().Set("Content-Type", "application/json")
		if json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&q) != nil || q.CardID == "" {
			w.WriteHeader(http.StatusBadRequest)
			_, _ = w.Write([]byte(`{"error":"cardId is required"}`))
			return
		}
		if q.Reason == "" {
			q.Reason = "addressee unknown"
		}
		err := b.Return(r.Context(), q.CardID, q.Reason)
		switch {
		case errors.Is(err, ErrNotPosted):
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"error":"no such card in the post"}`))
		case err != nil:
			slog.Warn("bureau: a returned card could not be reported", "card", q.CardID, "err", err)
			w.WriteHeader(http.StatusBadGateway)
			_, _ = w.Write([]byte(`{"error":"the issuer did not take the report"}`))
		default:
			_, _ = w.Write([]byte(`{"state":"RETURNED","simulated":true}`))
		}
	})
	return mux
}
