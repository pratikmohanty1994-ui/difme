package adapter

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync"
)

// Route is a card network with the card and token ranges it issues from.
type Route struct {
	Name     string
	Prefixes []string
	Client   *Client
}

// Router sends each message to the network its card or token number belongs to: the Others by their ranges, everything
// else to Default. A network that is down fails its own cards only.
type Router struct {
	Default *Client // also the network of the terminals: zone PIN keys are exchanged with it
	Others  []Route

	mu   sync.Mutex
	rrns map[string]*Client // approvals on the Others: a reversal names no card
	seen []string           // their RRNs, oldest first
}

// rrnsKept bounds what a router remembers; a reversal of an older one asks the networks in turn.
const rrnsKept = 100_000

// ParseRoutes reads "name=host:port=prefix,prefix;…": the networks besides the default one.
func ParseRoutes(s string, client func(addr string) *Client) ([]Route, error) {
	var out []Route
	for _, e := range strings.Split(s, ";") {
		if e = strings.TrimSpace(e); e == "" {
			continue
		}
		p := strings.Split(e, "=")
		if len(p) != 3 || p[0] == "" || p[1] == "" {
			return nil, fmt.Errorf("network %q: name=host:port=prefix,prefix", e)
		}
		r := Route{Name: p[0], Prefixes: strings.Split(p[2], ","), Client: client(p[1])}
		for _, x := range r.Prefixes {
			if len(x) < 6 || strings.Trim(x, "0123456789") != "" {
				return nil, fmt.Errorf("network %s: prefix %q: at least 6 digits", r.Name, x)
			}
		}
		out = append(out, r)
	}
	return out, nil
}

func (r *Router) route(number string) *Client {
	for _, o := range r.Others {
		for _, p := range o.Prefixes {
			if strings.HasPrefix(number, p) {
				return o.Client
			}
		}
	}
	return r.Default
}

// Apply is the terminals' network's: only its cards are used at one.
func (r *Router) Apply(ctx context.Context, a *AuthRequest) error { return r.Default.Apply(ctx, a) }

// Authorise sends the request to the number's network. A PIN is under a zone key only the default network shares, so
// another one's card is refused with it (57: not permitted to this card).
func (r *Router) Authorise(a AuthRequest) (AuthResult, error) {
	c := r.route(a.PAN)
	if c == r.Default {
		return c.Authorise(a)
	}
	if a.PINBlock != "" {
		return AuthResult{ResponseCode: "57"}, nil
	}
	res, err := c.Authorise(a)
	if err == nil && res.Approved {
		r.remember(res.RRN, c)
	}
	return res, err
}

func (r *Router) remember(rrn string, c *Client) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.rrns == nil {
		r.rrns = map[string]*Client{}
	}
	r.rrns[rrn] = c
	if r.seen = append(r.seen, rrn); len(r.seen) > rrnsKept {
		delete(r.rrns, r.seen[0])
		r.seen = r.seen[1:]
	}
}

// Complete, Extend and Refund go where the original went: the same number.
func (r *Router) Complete(rrn, pan string, amountMinor int64, currency, merchantID string) (AuthResult, error) {
	return r.route(pan).Complete(rrn, pan, amountMinor, currency, merchantID)
}

func (r *Router) Extend(rrn, pan, origSTAN, origTransmitted, currency, merchantID string) (AuthResult, error) {
	return r.route(pan).Extend(rrn, pan, origSTAN, origTransmitted, currency, merchantID)
}

func (r *Router) Refund(origRRN, pan string, amountMinor int64, currency, merchantID string) (AuthResult, error) {
	return r.route(pan).Refund(origRRN, pan, amountMinor, currency, merchantID)
}

// Reverse goes to the network that approved the RRN. One this process doesn't remember (it restarted) is asked of the
// networks in turn: those that don't know it say so (25) and change nothing. While one of them can't be asked, its
// error is the answer, never "unknown".
func (r *Router) Reverse(rrn string, amountMinor int64) (AuthResult, error) {
	r.mu.Lock()
	c := r.rrns[rrn]
	r.mu.Unlock()
	if c != nil {
		return c.Reverse(rrn, amountMinor)
	}
	res, err := r.Default.Reverse(rrn, amountMinor)
	for _, o := range r.Others {
		if err == nil && res.ResponseCode != "25" {
			break
		}
		if x, xerr := o.Client.Reverse(rrn, amountMinor); xerr == nil && x.ResponseCode != "25" {
			return x, nil
		} else if xerr != nil && err == nil {
			res, err = x, xerr
		}
	}
	return res, err
}

// Echo is good while any network answers: the adapter still serves that one's cards.
func (r *Router) Echo() error {
	got := make(chan error, 1+len(r.Others))
	ask := func(name string, c *Client) {
		err := c.Echo()
		if err != nil {
			err = fmt.Errorf("%s: %w", name, err)
		}
		got <- err
	}
	go ask("default network", r.Default)
	for _, o := range r.Others {
		go ask(o.Name, o.Client)
	}
	var errs []error
	for range cap(got) {
		err := <-got
		if err == nil {
			return nil
		}
		errs = append(errs, err)
	}
	return errors.Join(errs...)
}
