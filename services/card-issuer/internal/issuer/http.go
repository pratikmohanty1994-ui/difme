package issuer

import (
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"strconv"
)

// Handler: the issuer's API.
//
//	POST /v1/cards                       issue (returns PAN and CVV2 once); "network": one of the other card networks (networks.go)
//	GET  /v1/cards/{id}                  card (masked)
//	POST /v1/cards/{id}/renew            {"reason":"RENEWAL|REPLACEMENT|LOST_STOLEN","graceDays":45}: new card / expiry, PAN and CVV2 once
//	POST /v1/cards/{id}/reissue          the same for an operator: the card masked, no PAN, no CVV2
//	PUT  /v1/cards/{id}/status           {"status":"BLOCKED"}
//	POST /v1/cards/{id}/scripts          {"command":"APPLICATION_BLOCK|APPLICATION_UNBLOCK|PIN_UNBLOCK|PUT_DATA","tag":"9F14","value":"05"}: issuer script for the chip's next online use (PIN CHANGE follows a PIN set/generate); results come back in tag 9F5B
//	PUT  /v1/cards/{id}/agent-controls   {"off":false,"attendedOnly":true,"perTxnMinor":…,"dailyMinor":…,"merchants":[…]} (null clears)
//	PUT  /v1/cards/{id}/controls         {"perTxnMinor":…,"dailyMinor":…,"channels":{"online":{"off":true}},"blockedMccs":["7995"]} (null clears)
//	POST /v1/cards/{id}/pin              {"pinBlock":"<ISO 9564 format 4, hex>"} (app PIN set)
//	POST /v1/cards/{id}/pin/generate     random PIN (issuance / reset), kept for one reveal; returns no PIN data
//	POST /v1/cards/{id}/pin/reveal       {"appPublicKey":"<SPKI, base64>"}: the generated PIN once, as a JWE to the app's key
//	GET  /v1/cards/{id}/dcvv2            the current dynamic CVV2 (app display)
//	GET  /v1/cards/{id}/open-to-buy
//	GET  /v1/cards/{pan}  (card management lookup for the ACS: expiry, status, channels; the path segment is a PAN)
//	POST /v1/cards/{id}/statements       close the billing cycle (credit): {"cycleDays":30}
//	POST /v1/cards/{id}/statements/latest/grace  at the due date: waive the interest when paid in full
//	GET  /v1/perso/due                   {"cardIds":[…]}: cards the bureau has yet to make
//	POST /v1/perso                       {"cardIds":[…]}: DIFME-PERSO/1 file for the card bureau (text/plain)
//	POST /v1/authorisations              the switch's issuer authorisation (card present: entryMode, icc, track2; the
//	                                     answer's icc is field 55 of the response: ARPC, issuer scripts)
//	POST /v1/authorisations/{id}/clear   {"amountMinor":…, "icc":"<field 55 hex, card-present>"}
//	POST /v1/authorisations/{id}/reverse
//	GET  /v1/keys/kex                    the issuer module's key exchange key (the network wraps its ZMK to it)
//	POST /v1/keys/exchange               {"zmk":"<RSA-OAEP, hex>"}: CVK and zone PIN key under that ZMK (ADR-031)
func Handler(i *Issuer) http.Handler {
	mux := http.NewServeMux()
	if kx, ok := i.hsm.(KeyExchange); ok {
		mux.HandleFunc("GET /v1/keys/kex", func(w http.ResponseWriter, r *http.Request) {
			pub, err := kx.KexPublicKey(r.Context())
			reply(w, 200, map[string]string{"x5c": pub}, err)
		})
		mux.HandleFunc("POST /v1/keys/exchange", func(w http.ResponseWriter, r *http.Request) {
			var q struct {
				ZMK string `json:"zmk"`
			}
			if !decode(w, r, &q) {
				return
			}
			z, err := kx.ExchangeZoneKeys(r.Context(), q.ZMK)
			reply(w, 200, z, err)
		})
	}
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	mux.HandleFunc("POST /v1/cards", func(w http.ResponseWriter, r *http.Request) {
		var q IssueRequest
		if !decode(w, r, &q) {
			return
		}
		c, err := i.Issue(r.Context(), q)
		reply(w, 201, c, err)
	})
	mux.HandleFunc("GET /v1/cards/{id}", func(w http.ResponseWriter, r *http.Request) {
		id := r.PathValue("id")
		var c Card
		var err error
		if len(id) >= 12 && isDigits(id) { // the ACS looks cards up by PAN
			if c, err = i.CardByPAN(r.Context(), id); err == nil {
				var topic string
				topic, err = i.PushTopic(r.Context(), c.ID)
				reply(w, 200, struct {
					Card
					PushTopic string `json:"pushTopic"`
				}{c, topic}, err)
				return
			}
		} else {
			c, err = i.Card(r.Context(), id)
		}
		reply(w, 200, c, err)
	})
	// for the cardholder's app: where to listen
	mux.HandleFunc("GET /v1/cards/{id}/push-topic", func(w http.ResponseWriter, r *http.Request) {
		topic, err := i.PushTopic(r.Context(), r.PathValue("id"))
		w.Header().Set("cache-control", "no-store")
		reply(w, 200, map[string]string{"topic": topic}, err)
	})
	mux.HandleFunc("POST /v1/cards/{id}/activate", func(w http.ResponseWriter, r *http.Request) {
		c, err := i.Activate(r.Context(), r.PathValue("id"))
		reply(w, 200, c, err)
	})
	// for the bank's app: the cards on one of its customer's accounts or loans, and where their notices go
	for path, product := range map[string]string{"accounts": Debit, "loans": Credit} {
		mux.HandleFunc("GET /v1/"+path+"/{account}/cards", func(w http.ResponseWriter, r *http.Request) {
			account, err := strconv.ParseInt(r.PathValue("account"), 10, 64)
			if err != nil || account <= 0 {
				reply(w, 200, nil, ErrNotFound)
				return
			}
			cards, err := i.CardsOf(r.Context(), product, account)
			w.Header().Set("cache-control", "no-store")
			reply(w, 200, map[string]any{"cards": cards}, err)
		})
	}
	mux.HandleFunc("POST /v1/cards/{id}/renew", func(w http.ResponseWriter, r *http.Request) {
		var q RenewRequest
		if !decode(w, r, &q) {
			return
		}
		c, err := i.Renew(r.Context(), r.PathValue("id"), q)
		w.Header().Set("cache-control", "no-store")
		reply(w, 201, c, err)
	})
	mux.HandleFunc("POST /v1/cards/{id}/reissue", func(w http.ResponseWriter, r *http.Request) {
		var q RenewRequest
		if !decode(w, r, &q) {
			return
		}
		c, err := i.Renew(r.Context(), r.PathValue("id"), q)
		reply(w, 201, Reissued{Card: c.Card, SamePAN: c.SamePAN, PINRequired: c.PINRequired}, err)
	})
	mux.HandleFunc("PUT /v1/cards/{id}/agent-controls", func(w http.ResponseWriter, r *http.Request) {
		var q *AgentControls
		if !decode(w, r, &q) {
			return
		}
		c, err := i.SetAgentControls(r.Context(), r.PathValue("id"), q)
		reply(w, 200, c, err)
	})
	mux.HandleFunc("PUT /v1/cards/{id}/controls", func(w http.ResponseWriter, r *http.Request) {
		var q *Controls
		if !decode(w, r, &q) {
			return
		}
		c, err := i.SetControls(r.Context(), r.PathValue("id"), q)
		reply(w, 200, c, err)
	})
	mux.HandleFunc("POST /v1/cards/{id}/scripts", func(w http.ResponseWriter, r *http.Request) {
		var q ScriptRequest
		if !decode(w, r, &q) {
			return
		}
		c, err := i.QueueScript(r.Context(), r.PathValue("id"), q)
		reply(w, 200, c, err)
	})
	mux.HandleFunc("PUT /v1/cards/{id}/status", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Status string }
		if !decode(w, r, &q) {
			return
		}
		c, err := i.SetStatus(r.Context(), r.PathValue("id"), q.Status)
		reply(w, 200, c, err)
	})
	mux.HandleFunc("POST /v1/cards/{id}/pin", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			PINBlock string `json:"pinBlock"`
		}
		if !decode(w, r, &q) {
			return
		}
		reply(w, 200, map[string]string{"status": "PIN set"}, i.SetPIN(r.Context(), r.PathValue("id"), q.PINBlock))
	})
	mux.HandleFunc("POST /v1/cards/{id}/pin/generate", func(w http.ResponseWriter, r *http.Request) {
		reply(w, 200, map[string]string{"status": "PIN generated: reveal it once in the app (/pin/reveal)"}, i.GeneratePIN(r.Context(), r.PathValue("id")))
	})
	mux.HandleFunc("POST /v1/cards/{id}/pin/reveal", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			AppPublicKey string `json:"appPublicKey"`
		}
		if !decode(w, r, &q) {
			return
		}
		v, err := i.RevealPIN(r.Context(), r.PathValue("id"), q.AppPublicKey)
		w.Header().Set("cache-control", "no-store")
		reply(w, 200, map[string]string{"jwe": v}, err)
	})
	mux.HandleFunc("GET /v1/cards/{id}/dcvv2", func(w http.ResponseWriter, r *http.Request) {
		v, err := i.DynamicCVV2(r.Context(), r.PathValue("id"))
		reply(w, 200, map[string]string{"dcvv2": v}, err)
	})
	mux.HandleFunc("GET /v1/cards/{id}/open-to-buy", func(w http.ResponseWriter, r *http.Request) {
		v, err := i.OpenToBuy(r.Context(), r.PathValue("id"))
		reply(w, 200, map[string]int64{"openToBuyMinor": v}, err)
	})
	mux.HandleFunc("POST /v1/cards/{id}/statements", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			CycleDays int `json:"cycleDays"`
		}
		_ = json.NewDecoder(io.LimitReader(r.Body, 1<<12)).Decode(&q)
		st, err := i.MakeStatement(r.Context(), r.PathValue("id"), q.CycleDays)
		reply(w, 201, st, err)
	})
	mux.HandleFunc("POST /v1/cards/{id}/statements/latest/grace", func(w http.ResponseWriter, r *http.Request) {
		st, err := i.SettleGrace(r.Context(), r.PathValue("id"))
		reply(w, 200, st, err)
	})
	mux.HandleFunc("GET /v1/perso/due", func(w http.ResponseWriter, r *http.Request) {
		ids, err := i.PersoDue(r.Context())
		reply(w, 200, map[string][]string{"cardIds": ids}, err)
	})
	// the card bureau: its next file, and its word on each card of it (bureau.go)
	mux.HandleFunc("POST /v1/perso/orders", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			Max int `json:"max"`
		}
		if !decode(w, r, &q) {
			return
		}
		o, err := i.OrderCards(r.Context(), q.Max)
		w.Header().Set("cache-control", "no-store")
		reply(w, 200, o, err)
	})
	mux.HandleFunc("PUT /v1/perso/cards/{id}", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Order, State, Reason string }
		if !decode(w, r, &q) {
			return
		}
		d, err := i.ReportCard(r.Context(), r.PathValue("id"), q.Order, q.State, q.Reason)
		reply(w, 200, d, err)
	})
	mux.HandleFunc("GET /v1/cards/undelivered", func(w http.ResponseWriter, r *http.Request) {
		cards, err := i.Undelivered(r.Context())
		reply(w, 200, map[string][]UndeliveredCard{"cards": cards}, err)
	})
	mux.HandleFunc("POST /v1/perso", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			CardIDs []string `json:"cardIds"`
		}
		if !decode(w, r, &q) {
			return
		}
		f, err := i.Perso(r.Context(), q.CardIDs)
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		w.Header().Set("content-type", "text/plain; charset=us-ascii")
		w.Header().Set("content-disposition", `attachment; filename="difme-perso.txt"`)
		w.Header().Set("cache-control", "no-store")
		_, _ = w.Write([]byte(f))
	})
	mux.HandleFunc("POST /v1/authorisations", func(w http.ResponseWriter, r *http.Request) {
		var q AuthRequest
		if !decode(w, r, &q) {
			return
		}
		a, err := i.Authorise(r.Context(), q)
		reply(w, 200, a, err)
	})
	mux.HandleFunc("POST /v1/authorisations/{id}/clear", func(w http.ResponseWriter, r *http.Request) {
		var q struct {
			AmountMinor int64  `json:"amountMinor"`
			ICC         string `json:"icc"`
		}
		if !decode(w, r, &q) {
			return
		}
		a, err := i.ClearPresentment(r.Context(), r.PathValue("id"), q.AmountMinor, q.ICC)
		if err != nil {
			slog.Warn("clearing refused or failed", "auth", r.PathValue("id"), "err", err)
		}
		reply(w, 200, a, err)
	})
	// a zero-amount extension of a pre-authorisation: responseCode 00 with the new validUntil, or the decline code
	mux.HandleFunc("POST /v1/authorisations/{id}/extend", func(w http.ResponseWriter, r *http.Request) {
		a, code, err := i.Extend(r.Context(), r.PathValue("id"))
		reply(w, 200, map[string]any{"responseCode": code, "id": a.ID, "validUntil": a.ValidUntil, "extensions": a.Extensions}, err)
	})
	mux.HandleFunc("POST /v1/authorisations/{id}/reverse", func(w http.ResponseWriter, r *http.Request) {
		a, err := i.Reverse(r.Context(), r.PathValue("id"))
		reply(w, 200, a, err)
	})
	return mux
}

func isDigits(s string) bool {
	for _, c := range s {
		if c < '0' || c > '9' {
			return false
		}
	}
	return true
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(v); err != nil {
		writeJSON(w, 400, map[string]string{"error": "JSON body required"})
		return false
	}
	return true
}

func reply(w http.ResponseWriter, ok int, v any, err error) {
	switch {
	case errors.Is(err, ErrRateLimited):
		writeJSON(w, 429, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrNoPendingPIN):
		writeJSON(w, 410, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrNotFound):
		writeJSON(w, 404, map[string]string{"error": "not found"})
	case errors.Is(err, ErrInvalid):
		writeJSON(w, 400, map[string]string{"error": err.Error()})
	case err != nil:
		writeJSON(w, 502, map[string]string{"error": err.Error()})
	default:
		writeJSON(w, ok, v)
	}
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
