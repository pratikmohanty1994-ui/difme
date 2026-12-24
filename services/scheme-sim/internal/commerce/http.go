package commerce

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strings"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, err error) {
	code := 503
	var p *Problem
	if errors.As(err, &p) {
		code = p.Status
	}
	reply(w, code, body(err))
}

func done(w http.ResponseWriter, v any, err error) {
	if err != nil {
		fail(w, err)
		return
	}
	reply(w, 200, v)
}

func read(w http.ResponseWriter, r *http.Request, v any) bool {
	d := json.NewDecoder(io.LimitReader(r.Body, 4<<20))
	d.DisallowUnknownFields()
	if err := d.Decode(v); err != nil {
		fail(w, problem(400, "invalid_body", "body: %v", err))
		return false
	}
	return true
}

// SignIn is where assistants that cannot sign send their customer. Resource is this server's /mcp as they know it.
type SignIn struct{ Resource, Issuer string }

const metadata = "/.well-known/oauth-protected-resource"

// Handler serves agents (/mcp) and sellers (/v1/seller). Origins are the web pages allowed to call /mcp from a browser.
func (e *Engine) Handler(v *webbotauth.Verifier, origins []string, in SignIn) http.Handler {
	mux := http.NewServeMux()
	challenge := ""
	if e.as != nil {
		challenge = `Bearer resource_metadata="` + strings.TrimSuffix(in.Resource, "/mcp") + metadata + `/mcp"`
		mux.HandleFunc("GET "+metadata+"/mcp", func(w http.ResponseWriter, _ *http.Request) { // RFC 9728
			reply(w, 200, map[string]any{"resource": in.Resource, "authorization_servers": []string{in.Issuer}, "bearer_methods_supported": []string{"header"}})
		})
	}
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		if err := e.st.db.Ping(r.Context()); err != nil {
			fail(w, err)
			return
		}
		_, _ = w.Write([]byte("ok"))
	})
	mux.HandleFunc("POST /mcp", func(w http.ResponseWriter, r *http.Request) {
		if o := r.Header.Get("Origin"); o != "" && !contains(origins, o) { // DNS rebinding (MCP, transports)
			reply(w, 403, map[string]string{"error": "origin not allowed"})
			return
		}
		signed, agent, _, err := v.Verify(r)
		if err != nil {
			reply(w, webbotauth.StatusOf(err), map[string]string{"error": webbotauth.CodeOf(err), "message": err.Error()})
			return
		}
		if !signed {
			agent = ""
			if token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer "); ok && e.as != nil {
				if agent, err = e.as.Session(r.Context(), token); errors.Is(err, errNotSignedIn) {
					w.Header().Set("WWW-Authenticate", challenge+`, error="invalid_token"`)
				}
				if err != nil {
					fail(w, err)
					return
				}
				r = r.WithContext(context.WithValue(r.Context(), bearerKey{}, token))
			}
		}
		e.mcp(w, r, agent, challenge)
	})
	mux.HandleFunc("/mcp", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Allow", "POST")
		w.WriteHeader(http.StatusMethodNotAllowed)
	})

	seller := func(path string, h func(http.ResponseWriter, *http.Request, *Seller)) {
		mux.HandleFunc(path, func(w http.ResponseWriter, r *http.Request) {
			t, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
			if !ok {
				fail(w, problem(401, "unauthorized", "a seller's token is required"))
				return
			}
			s, err := e.SellerFor(r.Context(), t)
			if errors.Is(err, errNotFound) {
				err = problem(401, "unauthorized", "unknown token")
			}
			if err != nil {
				fail(w, err)
				return
			}
			h(w, r, s)
		})
	}
	of := func(s *Seller) func(Order, string) bool {
		return func(o Order, _ string) bool { return o.Seller == s.ID }
	}
	seller("POST /v1/seller/feed", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		var f Feed
		if read(w, r, &f) {
			taken, err := e.TakeFeed(r.Context(), s.ID, f)
			done(w, map[string]any{"seq": f.Seq, "taken": taken}, err)
		}
	})
	seller("GET /v1/seller/orders", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		st := r.URL.Query().Get("state")
		if st == "" {
			st = Paid
		}
		l, err := e.SellerOrders(r.Context(), s.ID, st)
		done(w, map[string]any{"orders": l}, err)
	})
	seller("POST /v1/seller/orders/{id}/dispatched", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		var b struct {
			Tracking string `json:"tracking"`
		}
		if read(w, r, &b) {
			o, err := e.Advance(r.Context(), r.PathValue("id"), Dispatched, b.Tracking, of(s))
			done(w, o, err)
		}
	})
	seller("POST /v1/seller/orders/{id}/delivered", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		o, err := e.Advance(r.Context(), r.PathValue("id"), Delivered, "", of(s))
		done(w, o, err)
	})
	seller("POST /v1/seller/orders/{id}/cancel", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		o, err := e.Cancel(r.Context(), r.PathValue("id"), of(s))
		done(w, o, err)
	})
	seller("POST /v1/seller/orders/{id}/refunds", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		var b struct {
			ID     string `json:"refund_id"`
			Amount int64  `json:"amount_minor"`
		}
		if read(w, r, &b) {
			o, err := e.Refund(r.Context(), r.PathValue("id"), b.ID, b.Amount, of(s))
			done(w, o, err)
		}
	})
	seller("GET /v1/seller/balance", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		b, err := e.Balance(r.Context(), s.ID)
		done(w, map[string]any{"balances": b, "simulated": true}, err)
	})
	seller("GET /v1/seller/payouts", func(w http.ResponseWriter, r *http.Request, s *Seller) {
		l, err := e.Payouts(r.Context(), s.ID)
		done(w, map[string]any{"payouts": l, "simulated": true}, err)
	})
	// the operator console: the edge admits the ops group only, and puts the name of the verified sign-in in X-Difme-Operator
	mux.HandleFunc("GET /v1/operator/commerce/reported", func(w http.ResponseWriter, r *http.Request) {
		if _, err := operator(r); err != nil {
			fail(w, err)
			return
		}
		l, err := e.Reported(r.Context())
		done(w, map[string]any{"orders": l}, err)
	})
	mux.HandleFunc("POST /v1/operator/commerce/orders/{id}/resolve", func(w http.ResponseWriter, r *http.Request) {
		who, err := operator(r)
		if err != nil {
			fail(w, err)
			return
		}
		var b struct {
			Refund *int64 `json:"refund_minor"`
			Reason string `json:"reason"`
		}
		if !read(w, r, &b) {
			return
		}
		if b.Refund == nil {
			fail(w, problem(400, "invalid_body", "refund_minor: what the customer gets back, 0 for nothing"))
			return
		}
		o, err := e.Resolve(r.Context(), r.PathValue("id"), *b.Refund, who, b.Reason)
		done(w, o, err)
	})
	return mux
}

var operatorName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._@-]{0,79}$`)

// operator is the person who decides, as the edge read it from their sign-in; not something that acts for them.
func operator(r *http.Request) (string, error) {
	who := r.Header.Get("X-Difme-Operator")
	if !operatorName.MatchString(who) {
		return "", problem(401, "unauthorized", "an operator's sign-in is required")
	}
	if r.Header.Get("X-Difme-Acting") != "" {
		return "", problem(403, "person_required", "only a person decides this")
	}
	return who, nil
}

// Admin registers sellers: for operators, on a port of its own that no route leads to.
func (e *Engine) Admin() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("PUT /internal/sellers/{id}", func(w http.ResponseWriter, r *http.Request) {
		var b struct {
			Name   string `json:"name"`
			FeeBps int64  `json:"fee_bps"`
			Payout string `json:"payout_ref"`
		}
		if read(w, r, &b) {
			t, err := e.Onboard(r.Context(), Seller{ID: r.PathValue("id"), Name: b.Name, FeeBps: b.FeeBps, PayoutRef: b.Payout})
			done(w, map[string]string{"seller_id": r.PathValue("id"), "token": t}, err)
		}
	})
	return mux
}

func contains(l []string, s string) bool {
	for _, x := range l {
		if x == s {
			return true
		}
	}
	return false
}
