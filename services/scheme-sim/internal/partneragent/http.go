package partneragent

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
)

// Handler is the partner agent's API.
//
//	POST /v1/partners/{id}/agent      {name}           enrol the partner's own agent at the PSP (Authorization: the PSP's
//	                                                   onboarding credential, passed through, not kept)
//	GET  /v1/partners/{id}                             the partner's agent and mandate ids (no key)
//	POST /v1/partners/{id}/mandate    MandateRequest   ask the PSP for the standing autonomous mandate (partner app; admin)
//	GET  /v1/partners/{id}/mandate                     the mandate as the PSP has it
//	DELETE /v1/partners/{id}/mandate                   cancel it at the PSP (partner app; admin)
//	POST /v1/partners/{id}/credentials CredentialRequest  OME: one credential for an awarded purchase
//	POST /v1/partners/{id}/credentials/{ref}/confirmation {status}  OME: the purchase's outcome
//
// admin guards the partner-app calls (stands in for the investor app's session); OME's calls are allowed by the mesh
// (AuthorizationPolicy: exchange-svc only), as the PSP and network calls are.
func (s *Service) Handler(admin string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	isAdmin := func(w http.ResponseWriter, r *http.Request) bool {
		if admin == "" || subtle.ConstantTimeCompare([]byte(bearer(r)), []byte(admin)) != 1 {
			reply(w, 401, nil, errors.New("admin token required"))
			return false
		}
		return true
	}
	mux.HandleFunc("POST /v1/partners/{id}/agent", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Name string }
		if !decode(w, r, &q) {
			return
		}
		a, err := s.Enrol(r.PathValue("id"), q.Name, bearer(r))
		reply(w, 201, a, err)
	})
	mux.HandleFunc("GET /v1/partners/{id}", func(w http.ResponseWriter, r *http.Request) {
		a, err := s.Agent(r.PathValue("id"))
		reply(w, 200, a, err)
	})
	mux.HandleFunc("POST /v1/partners/{id}/mandate", func(w http.ResponseWriter, r *http.Request) {
		if !isAdmin(w, r) {
			return
		}
		var q MandateRequest
		if !decode(w, r, &q) {
			return
		}
		m, err := s.RequestMandate(r.PathValue("id"), q)
		reply(w, 201, m, err)
	})
	mux.HandleFunc("GET /v1/partners/{id}/mandate", func(w http.ResponseWriter, r *http.Request) {
		m, err := s.Mandate(r.PathValue("id"))
		reply(w, 200, m, err)
	})
	mux.HandleFunc("DELETE /v1/partners/{id}/mandate", func(w http.ResponseWriter, r *http.Request) {
		if !isAdmin(w, r) {
			return
		}
		reply(w, 200, map[string]string{"status": "CANCELLED"}, s.CancelMandate(r.PathValue("id")))
	})
	mux.HandleFunc("POST /v1/partners/{id}/credentials", func(w http.ResponseWriter, r *http.Request) {
		var q CredentialRequest
		if !decode(w, r, &q) {
			return
		}
		c, err := s.Credential(r.PathValue("id"), q)
		reply(w, 200, c, err)
	})
	mux.HandleFunc("POST /v1/partners/{id}/credentials/{ref}/confirmation", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Status string }
		if !decode(w, r, &q) {
			return
		}
		err := s.Confirm(r.PathValue("id"), r.PathValue("ref"), q.Status)
		reply(w, 200, map[string]string{"status": q.Status}, err)
	})
	return mux
}

func bearer(r *http.Request) string {
	h := r.Header.Get("Authorization")
	if strings.HasPrefix(h, "Bearer ") {
		return strings.TrimPrefix(h, "Bearer ")
	}
	return ""
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(v); err != nil && err != io.EOF {
		reply(w, 400, nil, ErrInput)
		return false
	}
	return true
}

func reply(w http.ResponseWriter, code int, v any, err error) {
	w.Header().Set("content-type", "application/json")
	w.Header().Set("cache-control", "no-store")
	if err != nil {
		var pe *PSPError
		switch {
		case errors.As(err, &pe):
			code, v = pe.Status, json.RawMessage(pe.Body)
			if !json.Valid([]byte(pe.Body)) {
				v = map[string]any{"error": pe.Error()}
			}
			if pe.Status == 202 { // a purchase the partner must approve: not something the agent can buy now
				code = 409
			}
		case errors.Is(err, ErrNotFound):
			code, v = 404, map[string]any{"code": "no_partner_agent", "error": err.Error()}
		case errors.Is(err, ErrNoMandate):
			code, v = 409, map[string]any{"code": "no_mandate", "error": err.Error()}
		case errors.Is(err, ErrInput):
			code, v = 400, map[string]any{"error": err.Error()}
		default:
			if code < 400 { // an upstream failure (PSP or security module unreachable); a code the caller gave is kept
				code = 502
			}
			v = map[string]any{"error": err.Error()}
		}
	}
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
