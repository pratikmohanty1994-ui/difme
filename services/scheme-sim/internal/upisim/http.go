package upisim

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
)

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func problem(w http.ResponseWriter, err error) {
	code := http.StatusInternalServerError
	var inv Invalid
	switch {
	case errors.Is(err, ErrNotFound):
		code = http.StatusNotFound
	case errors.Is(err, ErrConflict), errors.Is(err, ErrState):
		code = http.StatusConflict
	case errors.As(err, &inv):
		code = http.StatusUnprocessableEntity
	}
	w.Header().Set("content-type", "application/problem+json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]any{"title": http.StatusText(code), "status": code, "detail": err.Error(), "simulated": true})
}

func read(w http.ResponseWriter, r *http.Request, v any) bool {
	d := json.NewDecoder(io.LimitReader(r.Body, 64<<10))
	d.DisallowUnknownFields()
	if err := d.Decode(v); err != nil {
		problem(w, Invalid("body: "+err.Error()))
		return false
	}
	return true
}

func payout(pay func(Payout) error) http.HandlerFunc {
	return func(w http.ResponseWriter, q *http.Request) {
		var p Payout
		if !read(w, q, &p) {
			return
		}
		if err := pay(p); err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusOK, p)
	}
}

// CashbackHandler serves OfferMate on a port of its own (mesh policy): it pays from the commissions account and can do
// nothing else here.
func (r *Rail) CashbackHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /cashback/v1/payouts", payout(r.PayCashback))
	return mux
}

// Handler serves the rail. Only the open-finance gateway reaches it (mesh policy): it checks the grant, the owner and the
// customer's trusted-surface confirmation before any call that writes.
func (r *Rail) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("POST /a2a/v1/mandates", func(w http.ResponseWriter, q *http.Request) {
		var m Mandate
		if !read(w, q, &m) {
			return
		}
		out, err := r.Create(m)
		if err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusCreated, out)
	})
	mux.HandleFunc("GET /a2a/v1/mandates", func(w http.ResponseWriter, q *http.Request) {
		if err := ref("owner", q.URL.Query().Get("owner")); err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusOK, map[string]any{"mandates": r.List(q.URL.Query().Get("owner")), "simulated": true})
	})
	mux.HandleFunc("GET /a2a/v1/mandates/{id}", func(w http.ResponseWriter, q *http.Request) {
		answer(w)(r.Get(q.PathValue("id")))
	})
	mux.HandleFunc("GET /a2a/v1/mandates/{id}/headroom", func(w http.ResponseWriter, q *http.Request) {
		h, err := r.Headroom(q.PathValue("id"))
		if err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusOK, h)
	})
	mux.HandleFunc("POST /a2a/v1/mandates/{id}/revoke", func(w http.ResponseWriter, q *http.Request) {
		answer(w)(r.Revoke(q.PathValue("id")))
	})
	mux.HandleFunc("GET /a2a/v1/mandates/{id}/instructions", func(w http.ResponseWriter, q *http.Request) {
		l, err := r.Instructions(q.PathValue("id"))
		if err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusOK, map[string]any{"instructions": l, "simulated": true})
	})
	mux.HandleFunc("POST /a2a/v1/mandates/{id}/instructions", func(w http.ResponseWriter, q *http.Request) {
		var in Instruction
		if !read(w, q, &in) {
			return
		}
		in.MandateID = q.PathValue("id")
		out, err := r.Instruct(q.Context(), in)
		if err != nil {
			problem(w, err)
			return
		}
		code := map[string]int{Settled: http.StatusCreated, Held: http.StatusAccepted, Refused: http.StatusUnprocessableEntity}[out.State]
		reply(w, code, out)
	})
	mux.HandleFunc("POST /a2a/v1/mandates/{id}/instructions/{iid}/refunds", func(w http.ResponseWriter, q *http.Request) {
		var b struct {
			RefundID    string `json:"refund_id"`
			AmountMinor int64  `json:"amount_minor"`
		}
		if json.NewDecoder(io.LimitReader(q.Body, 1<<12)).Decode(&b) != nil {
			problem(w, Invalid("refund_id and amount_minor"))
			return
		}
		i, err := r.Refund(q.PathValue("id"), q.PathValue("iid"), b.RefundID, b.AmountMinor)
		if err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusOK, i)
	})
	mux.HandleFunc("POST /a2a/v1/payouts", payout(r.Pay))
	mux.HandleFunc("POST /a2a/v1/mandates/{id}/instructions/{iid}/decision", func(w http.ResponseWriter, q *http.Request) {
		var d struct {
			Approve *bool `json:"approve"`
		}
		if !read(w, q, &d) {
			return
		}
		if d.Approve == nil {
			problem(w, Invalid("approve: true or false"))
			return
		}
		out, err := r.Decide(q.PathValue("id"), q.PathValue("iid"), *d.Approve)
		if err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusOK, out)
	})
	return mux
}

func answer(w http.ResponseWriter) func(Mandate, error) {
	return func(m Mandate, err error) {
		if err != nil {
			problem(w, err)
			return
		}
		reply(w, http.StatusOK, m)
	}
}
