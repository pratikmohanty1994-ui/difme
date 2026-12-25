// Package server exposes the simulated network: ISO 8583 over TCP for acquirers/adapters, and an HTTP admin API to
// manage test cards and issuer outages and to inspect processed messages.
package server

import (
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/meter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/tokens"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/wire"
)

// ServeISO accepts connections and answers framed messages until the listener closes; m counts them by response code.
func ServeISO(l net.Listener, n *scheme.Network, m *meter.Meter) error {
	for {
		c, err := l.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		go handleConn(c, n, m)
	}
}

func handleConn(c net.Conn, n *scheme.Network, m *meter.Meter) {
	defer c.Close()
	for {
		_ = c.SetReadDeadline(time.Now().Add(5 * time.Minute)) // idle links are dropped; echo tests keep them alive
		req, err := wire.Read(c)
		if err != nil {
			if !errors.Is(err, io.EOF) && !errors.Is(err, net.ErrClosed) {
				log.Printf("iso: %s: %v", c.RemoteAddr(), err)
			}
			return
		}
		start := time.Now()
		resp, err := n.Handle(req)
		if err != nil {
			m.Observe("iso8583", "none", true, time.Since(start)) // no answer: the acquirer times out
			log.Printf("iso: %v", err)
			continue
		}
		code := strings.TrimSpace(wire.Get(resp, 39))
		if code != "00" || wire.GetMTI(req) != "0800" { // echo tests are the link's health check, not requests
			m.Observe("iso8583", code, code == "91" || code == "96", time.Since(start)) // issuer or network could not decide
		}
		if err := wire.Write(c, resp); err != nil {
			return
		}
	}
}

// Admin is the HTTP API: /healthz, /v1/cards, /v1/cards/{pan}, /v1/issuers/{bin}, /v1/transactions.
func Admin(n *scheme.Network) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	mux.HandleFunc("POST /v1/cards", func(w http.ResponseWriter, r *http.Request) {
		var c scheme.Card
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&c); err != nil {
			writeJSON(w, 400, map[string]string{"error": "a card body is required"})
			return
		}
		if err := n.PutCard(c); err != nil {
			writeJSON(w, 422, map[string]string{"error": err.Error()})
			return
		}
		got, _ := n.Card(c.PAN)
		writeJSON(w, 201, masked(got))
	})
	mux.HandleFunc("GET /v1/cards/{pan}", func(w http.ResponseWriter, r *http.Request) {
		c, ok := n.Card(r.PathValue("pan"))
		if !ok {
			writeJSON(w, 404, map[string]string{"error": "unknown card"})
			return
		}
		writeJSON(w, 200, masked(c))
	})
	mux.HandleFunc("PUT /v1/issuers/{bin}", func(w http.ResponseWriter, r *http.Request) {
		var b struct {
			Down bool `json:"down"`
		}
		bin := r.PathValue("bin")
		if len(bin) != 6 || strings.Trim(bin, "0123456789") != "" || json.NewDecoder(io.LimitReader(r.Body, 1024)).Decode(&b) != nil {
			writeJSON(w, 400, map[string]string{"error": "a 6-digit BIN and {\"down\": true|false} are required"})
			return
		}
		n.SetIssuerDown(bin, b.Down)
		writeJSON(w, 200, map[string]any{"bin": bin, "down": b.Down})
	})
	// Token service (ADR-024). Provision returns the token and the masked card, never the card number.
	mux.HandleFunc("POST /v1/tokens", func(w http.ResponseWriter, r *http.Request) {
		var b struct{ PAN, Requestor string }
		if json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&b) != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "pan and requestor are required"})
			return
		}
		if _, ok := n.Card(b.PAN); !ok {
			writeJSON(w, http.StatusNotFound, map[string]string{"error": "unknown card"})
			return
		}
		t, err := n.Tokens.Provision(b.PAN, b.Requestor)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusCreated, map[string]string{"token": t.Number, "requestor": t.Requestor, "status": t.Status, "pan": scheme.Mask(b.PAN)})
	})
	mux.HandleFunc("POST /v1/tokens/{token}/cryptogram", func(w http.ResponseWriter, r *http.Request) {
		var b struct {
			Requestor   string
			AmountMinor int64
		}
		if json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&b) != nil || b.AmountMinor <= 0 {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "requestor and a positive amountMinor are required"})
			return
		}
		cg, err := n.Tokens.Cryptogram(r.PathValue("token"), b.Requestor, b.AmountMinor)
		if err != nil {
			writeJSON(w, http.StatusUnprocessableEntity, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]string{"cryptogram": cg})
	})
	mux.HandleFunc("PUT /v1/tokens/{token}/status", func(w http.ResponseWriter, r *http.Request) {
		var b struct{ Status string }
		if json.NewDecoder(io.LimitReader(r.Body, 1024)).Decode(&b) != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "status is required"})
			return
		}
		if err := n.Tokens.SetStatus(r.PathValue("token"), b.Status); err != nil {
			writeJSON(w, http.StatusUnprocessableEntity, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]string{"status": b.Status})
	})
	mux.HandleFunc("GET /v1/transactions", func(w http.ResponseWriter, r *http.Request) {
		limit, err := strconv.Atoi(r.URL.Query().Get("limit"))
		if err != nil || limit < 1 || limit > 1000 {
			limit = 100
		}
		writeJSON(w, 200, map[string]any{"transactions": n.Transactions(limit)})
	})
	return mux
}

// Issuers is the network's port for issuers: POST /issuers/tokens/move {"oldPan","newPan"} points a replaced card's tokens at
// its successor (ADR-024). Who may call it is the mesh's to enforce: it decides which card a token charges.
func Issuers(n *scheme.Network) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /issuers/tokens/move", func(w http.ResponseWriter, r *http.Request) {
		var b struct{ OldPAN, NewPAN, Expiry string }
		if json.NewDecoder(io.LimitReader(r.Body, 1024)).Decode(&b) != nil || !isCard(b.OldPAN) || !isCard(b.NewPAN) || b.OldPAN[:6] != b.NewPAN[:6] ||
			(b.Expiry != "" && !isExpiry(b.Expiry)) {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "oldPan and newPan, cards of one issuer, are required; expiry is YYMM"})
			return
		}
		moved := 0
		if b.OldPAN != b.NewPAN { // the same card with a new expiry: its tokens stay where they are
			moved = n.Tokens.ReplaceCard(b.OldPAN, b.NewPAN)
		}
		enrolled := 0
		if v, ok := n.VIC.(interface {
			ReplaceCard(oldPAN, newPAN, expiry string) int
		}); ok {
			enrolled = v.ReplaceCard(b.OldPAN, b.NewPAN, b.Expiry) // cards agents pay with (ADR-030)
		}
		log.Printf("tokens: %d moved from %s to %s", moved, scheme.Mask(b.OldPAN), scheme.Mask(b.NewPAN))
		writeJSON(w, http.StatusOK, map[string]int{"moved": moved, "enrollments": enrolled})
	})
	return mux
}

func isExpiry(s string) bool { // YYMM
	_, err := time.Parse("0601", s)
	return err == nil && len(s) == 4
}

func isCard(s string) bool {
	return len(s) >= 13 && len(s) <= 19 && strings.Trim(s, "0123456789") == "" && !tokens.IsToken(s)
}

func masked(c scheme.Card) scheme.Card {
	c.PAN = scheme.Mask(c.PAN)
	return c
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
