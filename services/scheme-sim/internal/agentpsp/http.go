package agentpsp

import (
	"crypto/ed25519"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

// Handler is the PSP's HTTP API:
//
//	POST /v1/agents                               (admin token) {"name"} -> {agentId, apiKey}: once
//	POST /v1/cardholders/{cid}/enrolments         (owner) a hosted card page (enrol.go): the number is typed only there
//	GET  /v1/enrolments/{id}                      (owner) its state and the card it added (reference, BIN, last four)
//	POST /v1/cardholders/{cid}/cards              {pan, expMonth, expYear} -> {cardRef, last4, passkeyUrl}
//	POST /v1/cards/{ref}/otp                      {otp}: device binding when the OTP was sent to the cardholder
//	POST /v1/mandates                             (agent) MandateRequest -> {mandateId, status, consentUrl}
//	GET  /v1/mandates/{id}                        (agent) -> status, instructionId, the SD-JWT once approved
//	DELETE /v1/mandates/{id}                      (agent) cancel
//	POST /v1/mandates/{id}/credentials            (agent) CredentialRequest -> the credential; 409 + consentUrl on step-up
//	POST /v1/credentials/{ref}/confirmation       (agent) {"status"}
//	GET  /v1/approvals/{id}                       (agent) a purchase approval's status
//	GET  /v1/cardholders/{cid}/controls           (owner) the cardholder's controls over their agents
//	PUT  /v1/cardholders/{cid}/controls           (owner) {"dailyCapMinor"}
//	PUT  /v1/cardholders/{cid}/agents/{agentId}/controls  (owner) AgentControls; 202 + confirmUrl when it loosens
//	PUT  /v1/agents/{id}/status                   (admin token) {"status","reason"}: the agent in the network's registry
//	GET  /consent/card/{id}, /consent/passkey/{cardRef}, /consent/mandate/{id}, /consent/purchase/{id}, /consent/controls/{id}
//	                                              the cardholder's pages (WebAuthn in their browser)
//	POST /consent/api/{kind}/{id}/options, /consent/api/{kind}/{id}
//
// Agents authenticate with "Authorization: Bearer <apiKey>". The owner endpoints take the admin token here: it stands
// for the cardholder's signed-in session in the PSP's app; anything that loosens a control still needs their passkey.
// A credential request may answer 202 APPROVAL_REQUIRED (approvalId, approvalUrl: the cardholder was asked; ask again
// with approvalId once approved) or 403 with a code (agent_paused, agent_revoked, agent_total_limit, daily_cap).
func (p *PSP) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	admin := func(w http.ResponseWriter, r *http.Request) bool {
		if p.cfg.AdminToken == "" || subtle.ConstantTimeCompare([]byte(bearer(r)), []byte(p.cfg.AdminToken)) != 1 {
			reply(w, 401, nil, errors.New("admin token required"))
			return false
		}
		return true
	}
	mux.HandleFunc("PUT /v1/agents/{id}/status", func(w http.ResponseWriter, r *http.Request) {
		if !admin(w, r) {
			return
		}
		var q struct{ Status, Reason string }
		if !decode(w, r, &q) {
			return
		}
		out, err := p.SetRegistryStatus(r.PathValue("id"), q.Status, q.Reason)
		reply(w, 200, out, err)
	})
	mux.HandleFunc("GET /v1/cardholders/{cid}/controls", func(w http.ResponseWriter, r *http.Request) {
		if !admin(w, r) {
			return
		}
		reply(w, 200, p.Controls(r.PathValue("cid")), nil)
	})
	mux.HandleFunc("PUT /v1/cardholders/{cid}/controls", func(w http.ResponseWriter, r *http.Request) {
		if !admin(w, r) {
			return
		}
		var q struct {
			DailyCapMinor int64 `json:"dailyCapMinor"`
		}
		if !decode(w, r, &q) {
			return
		}
		c, err := p.SetDailyCap(r.PathValue("cid"), q.DailyCapMinor)
		reply(w, 200, map[string]any{"dailyCapMinor": c}, err)
	})
	mux.HandleFunc("PUT /v1/cardholders/{cid}/agents/{agentId}/controls", func(w http.ResponseWriter, r *http.Request) {
		if !admin(w, r) {
			return
		}
		var q AgentControls
		if !decode(w, r, &q) {
			return
		}
		c, err := p.SetAgentControls(r.PathValue("cid"), r.PathValue("agentId"), q)
		reply(w, 200, c, err)
	})
	mux.HandleFunc("POST /v1/agents", func(w http.ResponseWriter, r *http.Request) {
		if !admin(w, r) {
			return
		}
		var q struct {
			Name      string
			PublicKey *struct{ Kty, Crv, X string } // the agent's own Ed25519 key as a JWK (optional)
		}
		if !decode(w, r, &q) {
			return
		}
		var pub []byte
		if k := q.PublicKey; k != nil {
			var err error
			if pub, err = base64.RawURLEncoding.DecodeString(k.X); err != nil || k.Kty != "OKP" || k.Crv != "Ed25519" || len(pub) != ed25519.PublicKeySize {
				reply(w, 400, nil, fmt.Errorf("%w: publicKey is an Ed25519 JWK", ErrInvalidInput))
				return
			}
		}
		id, key, err := p.RegisterAgentWithKey(q.Name, pub)
		reply(w, 201, map[string]any{"agentId": id, "apiKey": key}, err)
	})
	mux.HandleFunc("POST /v1/cardholders/{cid}/cards", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Pan, ExpMonth, ExpYear string }
		if !decode(w, r, &q) {
			return
		}
		c, err := p.EnrollCard(r.PathValue("cid"), q.Pan, q.ExpMonth, q.ExpYear)
		reply(w, 201, cardView(p, c), err)
	})
	mux.HandleFunc("POST /v1/cards/{ref}/otp", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Otp string }
		if !decode(w, r, &q) {
			return
		}
		c, err := p.SubmitOTP(r.PathValue("ref"), q.Otp)
		reply(w, 200, cardView(p, c), err)
	})
	agentOnly := func(f func(w http.ResponseWriter, r *http.Request, agentID string)) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			id, ok := p.AgentFor(bearer(r))
			if !ok {
				reply(w, 401, nil, errors.New("agent API key required"))
				return
			}
			if err := p.signedByAgent(r, id); err != nil {
				reply(w, webbotauth.StatusOf(err), map[string]any{"code": webbotauth.CodeOf(err), "error": err.Error()}, nil)
				return
			}
			f(w, r, id)
		}
	}
	p.enrolmentRoutes(mux, admin)
	p.eventRoutes(mux, agentOnly)
	p.mppRoutes(mux, agentOnly)
	p.ucpRoutes(mux, agentOnly)
	p.rbiRoutes(mux, agentOnly)
	mux.HandleFunc("POST /v1/mandates", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		var q MandateRequest
		if !decode(w, r, &q) {
			return
		}
		m, err := p.RequestMandate(a, q)
		reply(w, 201, mandateView(p, m), err)
	}))
	mux.HandleFunc("GET /v1/mandates/{id}", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		m, err := p.Mandate(a, r.PathValue("id"))
		reply(w, 200, mandateView(p, m), err)
	}))
	mux.HandleFunc("DELETE /v1/mandates/{id}", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		reply(w, 200, map[string]any{"status": "CANCELLED"}, p.CancelMandate(a, r.PathValue("id")))
	}))
	mux.HandleFunc("POST /v1/mandates/{id}/credentials", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		var q CredentialRequest
		if !decode(w, r, &q) {
			return
		}
		c, err := p.RequestCredential(a, r.PathValue("id"), q)
		if errors.Is(err, ErrStepUp) {
			reply(w, 409, map[string]any{"error": err.Error(), "status": "STEP_UP_REQUIRED", "consentUrl": p.ConsentURL(r.PathValue("id"))}, nil)
			return
		}
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		v := map[string]any{"credentialRef": c.Ref, "transactionReferenceId": c.TxnRef, "token": c.Token, "tokenExpirationMonth": c.ExpMonth,
			"tokenExpirationYear": c.ExpYear, "eci": c.ECI, "paymentAccountReference": c.PAR, "panLastFour": c.Last4, "dynamicDataType": c.Type}
		if c.Type == "DYNAMIC_CARD_SECURITY_CODE" {
			v["oneTimeCode"] = c.Value
		} else {
			v["cryptogram"] = c.Value
		}
		reply(w, 200, v, nil)
	}))
	// ACP delegate payment (Agentic Commerce Protocol): the agent asks for a payment credential bound to an allowance
	// (max amount, currency, merchant, checkout session, expiry) inside one of its mandates (mandate_id: DIFME); the
	// answer carries the allowance-bound network credential the agent hands to the merchant.
	mux.HandleFunc("POST /agentic_commerce/delegate_payment", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		var q struct {
			MandateID string `json:"mandate_id"`
			Allowance struct {
				Reason            string `json:"reason"`
				MaxAmount         int64  `json:"max_amount"` // minor units
				Currency          string `json:"currency"`
				CheckoutSessionID string `json:"checkout_session_id"`
				MerchantID        string `json:"merchant_id"`
				MerchantName      string `json:"merchant_name"`
				ExpiresAt         string `json:"expires_at"`
			} `json:"allowance"`
			Metadata map[string]any `json:"metadata"`
		}
		if !decode(w, r, &q) {
			return
		}
		al := q.Allowance
		if q.MandateID == "" || al.MaxAmount <= 0 || al.MerchantName == "" {
			reply(w, 400, nil, fmt.Errorf("%w: mandate_id and allowance.max_amount, merchant_name", ErrInvalidInput))
			return
		}
		m, err := p.Mandate(a, q.MandateID)
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		if al.Currency != "" && !strings.EqualFold(al.Currency, m.Currency) {
			reply(w, 400, nil, fmt.Errorf("%w: allowance currency is not the mandate's", ErrInvalidInput))
			return
		}
		c, err := p.RequestCredential(a, q.MandateID, CredentialRequest{Merchant: al.MerchantName, MerchantID: al.MerchantID, Amount: money(al.MaxAmount), Channel: "api"})
		if errors.Is(err, ErrStepUp) {
			reply(w, 409, map[string]any{"error": err.Error(), "status": "STEP_UP_REQUIRED", "consentUrl": p.ConsentURL(q.MandateID)}, nil)
			return
		}
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		reply(w, 201, map[string]any{"id": c.Ref, "created": time.Now().UTC().Format(time.RFC3339), "metadata": q.Metadata,
			"allowance": al, "payment_method": map[string]any{"type": "network_token", "token": c.Token, "exp_month": c.ExpMonth,
				"exp_year": c.ExpYear, "cryptogram": c.Value, "eci": c.ECI, "display_last4": c.Last4}}, nil)
	}))
	mux.HandleFunc("GET /v1/approvals/{id}", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		ap, _, err := p.Approval(r.PathValue("id"))
		if err == nil && ap.AgentID != a {
			err = ErrForbidden
		}
		reply(w, 200, map[string]any{"approvalId": ap.ID, "status": ap.Status, "mandateId": ap.MandateID, "amount": money(ap.AmountMinor), "merchant": ap.Merchant}, err)
	}))
	mux.HandleFunc("POST /v1/credentials/{ref}/confirmation", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		var q struct{ Status string }
		if !decode(w, r, &q) {
			return
		}
		reply(w, 200, map[string]any{"status": q.Status}, p.Confirm(a, r.PathValue("ref"), q.Status))
	}))

	// the cardholder's consent pages
	mux.HandleFunc("GET /consent/passkey/{ref}", func(w http.ResponseWriter, r *http.Request) {
		c, err := p.card(r.PathValue("ref"))
		if err != nil {
			http.NotFound(w, r)
			return
		}
		page(w, pageData{Kind: "passkey", ID: c.Ref, Title: "Set up your payment passkey",
			Lines: []string{"Card ending " + c.Last4, "Agents you approve will pay with a network token, never your card number."}, Button: "Create passkey"})
	})
	mux.HandleFunc("GET /consent/mandate/{id}", func(w http.ResponseWriter, r *http.Request) {
		m, err := p.Mandate("", r.PathValue("id"))
		if err != nil {
			http.NotFound(w, r)
			return
		}
		title := "Approve an agent's purchases"
		if m.Status == "STEP_UP_REQUIRED" {
			title = "Confirm it's you"
		}
		upTo := "Up to: " + money(m.LimitMinor) + " " + m.Currency
		if m.PerPurchaseMinor > 0 {
			upTo += ", at most " + money(m.PerPurchaseMinor) + " a purchase"
		}
		if m.Recurrence != nil {
			upTo += ", " + m.Recurrence.text()
		}
		if m.Quantity > 0 {
			upTo += fmt.Sprintf(", items in one order: %d", m.Quantity)
		}
		what := "For: " + m.Description
		if m.MerchantCategory != "" {
			what += " (only " + m.MerchantCategory + ")"
		}
		page(w, pageData{Kind: "mandate", ID: m.ID, Title: title, Button: "Approve with passkey", Lines: []string{
			"Agent: " + agentName(p, m.AgentID), "Merchants: " + m.Merchant, upTo,
			what, "Delivery address: not part of this approval (the agent gives it to the merchant at each purchase)", "Until: " + m.Until.Format("2 Jan 2006"), "Each purchase: " + map[string]string{"PURCHASE_HITL": "you approve it with your passkey", "PURCHASE_AUTONOMOUS": "the agent pays on its own within these limits, without asking you"}[m.PurchaseType]}})
	})
	mux.HandleFunc("GET /consent/purchase/{id}", func(w http.ResponseWriter, r *http.Request) {
		a, m, err := p.Approval(r.PathValue("id"))
		if err != nil {
			http.NotFound(w, r)
			return
		}
		page(w, pageData{Kind: "purchase", ID: a.ID, Title: "Approve a purchase", Button: "Approve with passkey", Lines: []string{
			"Agent: " + agentName(p, a.AgentID), "Pays: " + money(a.AmountMinor) + " " + m.Currency, "At: " + a.Merchant,
			"Within your approval for " + m.Merchant + " (up to " + money(m.LimitMinor) + " " + m.Currency + ")"}})
	})
	mux.HandleFunc("GET /consent/controls/{id}", func(w http.ResponseWriter, r *http.Request) {
		ch, ok := p.change(r.PathValue("id"))
		if !ok {
			http.NotFound(w, r)
			return
		}
		lines := []string{}
		if ch.Agent == nil {
			lines = append(lines, "Daily limit for all your agents: "+limitText(ch.DailyCapMinor))
		} else {
			lines = append(lines, "Agent: "+agentName(p, ch.AgentID), "Status: "+ch.Agent.Status,
				"Pays on its own (autonomous mandates) up to: "+limitText(ch.Agent.AutoApproveUpToMinor)+" per purchase",
				"Total it may spend: "+limitText(ch.Agent.TotalLimitMinor))
		}
		page(w, pageData{Kind: "controls", ID: ch.ID, Title: "Confirm new limits", Button: "Confirm with passkey", Lines: lines})
	})
	mux.HandleFunc("POST /consent/api/{kind}/{id}/options", func(w http.ResponseWriter, r *http.Request) {
		var o map[string]any
		var err error
		switch r.PathValue("kind") {
		case "passkey":
			o, err = p.PasskeyOptions(r.PathValue("id"))
		case "mandate":
			o, err = p.ApprovalOptions(r.PathValue("id"))
		case "purchase":
			o, err = p.PurchaseOptions(r.PathValue("id"))
		case "controls":
			o, err = p.ChangeOptions(r.PathValue("id"))
		default:
			err = ErrNotFound
		}
		reply(w, 200, o, err)
	})
	mux.HandleFunc("POST /consent/api/{kind}/{id}", func(w http.ResponseWriter, r *http.Request) {
		b, err := io.ReadAll(io.LimitReader(r.Body, 1<<16))
		if err != nil || !json.Valid(b) {
			reply(w, 400, nil, ErrInvalidInput)
			return
		}
		p.noteConsent(r.PathValue("kind"), r.PathValue("id"), r)
		switch r.PathValue("kind") {
		case "passkey":
			reply(w, 200, map[string]any{"status": "registered"}, p.PasskeyResult(r.PathValue("id"), b))
		case "mandate":
			m, err := p.Approve(r.PathValue("id"), b)
			reply(w, 200, mandateView(p, m), err)
		case "purchase":
			out, err := p.ApprovePurchase(r.PathValue("id"), b)
			reply(w, 200, out, err)
		case "controls":
			out, err := p.ConfirmChange(r.PathValue("id"), b)
			reply(w, 200, out, err)
		default:
			http.NotFound(w, r)
		}
	})
	return mux
}

func money(m int64) string { return fmt.Sprintf("%d.%02d", m/100, m%100) }

func limitText(m int64) string {
	if m == 0 {
		return "no limit"
	}
	return money(m)
}

func cardView(p *PSP, c *Card) map[string]any {
	if c == nil {
		return nil
	}
	v := map[string]any{"cardRef": c.Ref, "last4": c.Last4, "passkey": c.Passkey, "passkeyUrl": strings.TrimSuffix(p.cfg.PublicURL, "/") + "/consent/passkey/" + c.Ref}
	if c.pendingOTP != "" {
		v["status"] = "OTP_REQUIRED"
	} else {
		v["status"] = "ENROLLED"
	}
	return v
}

func mandateView(p *PSP, m *Mandate) map[string]any {
	if m == nil {
		return nil
	}
	v := map[string]any{"mandateId": m.ID, "status": m.Status, "merchant": m.Merchant, "merchants": m.Merchants, "limit": money(m.LimitMinor), "currency": m.Currency,
		"spent": money(p.spentOn(m.ID)), "maxPurchases": m.MaxPurchases, "purchaseType": m.PurchaseType, "until": m.Until.Unix(), "consentUrl": p.ConsentURL(m.ID)}
	if m.PerPurchaseMinor > 0 {
		v["maxPerPurchase"] = money(m.PerPurchaseMinor)
	}
	if m.Recurrence != nil {
		v["recurrence"] = m.Recurrence
	}
	if m.Quantity > 0 {
		v["quantity"] = m.Quantity
	}
	if m.MerchantCategory != "" {
		v["merchantCategory"] = m.MerchantCategory
	}
	if m.InstructionID != "" {
		v["instructionId"] = m.InstructionID
	}
	if m.Token != "" {
		v["mandate"] = m.Token
	}
	return v
}

func bearer(r *http.Request) string {
	return strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(v); err != nil {
		reply(w, 400, nil, ErrInvalidInput)
		return false
	}
	return true
}

func reply(w http.ResponseWriter, code int, v any, err error) {
	w.Header().Set("content-type", "application/json")
	w.Header().Set("cache-control", "no-store")
	if err != nil {
		var ne *netError
		var le *LimitError
		var ae *ApprovalError
		var ce *ConfirmError
		switch {
		case errors.As(err, &ae):
			code, v = 202, map[string]any{"status": "APPROVAL_REQUIRED", "code": CodeApprovalRequired, "approvalId": ae.ID, "approvalUrl": ae.URL,
				"error": "the cardholder was asked to approve this purchase; ask again with approvalId once approved"}
		case errors.As(err, &ce):
			code, v = 202, map[string]any{"status": "CONFIRM_REQUIRED", "changeId": ce.ID, "confirmUrl": ce.URL, "error": err.Error()}
		case errors.As(err, &le):
			code, v = 403, map[string]any{"code": le.Code, "limit": money(le.LimitMinor), "used": money(le.Used), "error": err.Error()}
		case errors.Is(err, ErrRecurrence):
			code, v = 403, map[string]any{"code": CodeRecurrence, "error": err.Error()}
		case errors.Is(err, ErrMerchant):
			code, v = 403, map[string]any{"code": CodeMerchant, "error": err.Error()}
		case errors.Is(err, ErrAgentPaused):
			code, v = 403, map[string]any{"code": CodeAgentPaused, "error": err.Error()}
		case errors.Is(err, ErrAgentRevoked):
			code, v = 403, map[string]any{"code": CodeAgentRevoked, "error": err.Error()}
		case errors.Is(err, ErrNotFound):
			code = 404
		case errors.Is(err, ErrForbidden):
			code = 403
		case errors.Is(err, ErrState):
			code = 409
		case errors.Is(err, ErrInvalidInput):
			code = 400
		case errors.As(err, &ne):
			code = 502
			if ne.HTTP == 400 || ne.HTTP == 401 || ne.HTTP == 403 || ne.HTTP == 409 {
				code = 422 // the network refused this request
			}
			v = map[string]any{"error": ne.Msg, "networkReason": ne.Reason, "networkStatus": ne.HTTP}
		case code == 401:
		default:
			code = 500
		}
		if v == nil {
			v = map[string]any{"error": err.Error()}
		}
	}
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

type pageData struct {
	Kind, ID, Title, Button string
	Lines                   []string
}

// The consent page: the cardholder's own browser runs WebAuthn (create for a new passkey, get to approve), with the
// options the network issues; the PSP forwards the result. No card data on the page.
var consent = template.Must(template.New("consent").Parse(`<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>{{.Title}} · DIFME</title>
<style>
:root{--bg:#f6f7f9;--card:#fff;--ink:#14181f;--muted:#5b6575;--accent:#1f5eff;--ok:#0b7a43;--bad:#b42318}
@media (prefers-color-scheme:dark){:root{--bg:#0f1218;--card:#171b23;--ink:#e8ebf1;--muted:#9aa4b5;--accent:#6b93ff;--ok:#3ccf8e;--bad:#ff6b5e}}
body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 system-ui,sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
main{background:var(--card);max-width:420px;width:calc(100% - 32px);padding:24px;border-radius:14px;box-shadow:0 2px 16px rgba(0,0,0,.08)}
h1{font-size:20px;margin:0 0 12px}p{margin:4px 0;color:var(--muted)}
button{margin-top:18px;width:100%;padding:12px;border:0;border-radius:10px;background:var(--accent);color:#fff;font-size:16px;cursor:pointer}
#status{margin-top:14px;min-height:1.5em;font-weight:600}.ok{color:var(--ok)}.bad{color:var(--bad)}
</style></head><body><main data-kind="{{.Kind}}" data-id="{{.ID}}">
<h1>{{.Title}}</h1>{{range .Lines}}<p>{{.}}</p>{{end}}
<button id="approve">{{.Button}}</button><div id="status" role="status"></div></main>
<script>
const main = document.querySelector('main'), kind = main.dataset.kind, id = main.dataset.id, st = document.getElementById('status');
const bin = s => { s = s.replace(/-/g,'+').replace(/_/g,'/'); s += '='.repeat((4 - s.length % 4) % 4); return Uint8Array.from(atob(s), c => c.charCodeAt(0)); };
const txt = b => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
async function api(path, body) {
  const r = await fetch('/consent/api/' + kind + '/' + id + path, {method: 'POST', headers: {'content-type': 'application/json'}, body: JSON.stringify(body || {})});
  const j = await r.json(); if (!r.ok) throw new Error(j.error || ('HTTP ' + r.status)); return j;
}
document.getElementById('approve').onclick = async () => {
  st.className = ''; st.textContent = 'Waiting for your passkey…';
  try {
    const o = (await api('/options')).publicKey; o.challenge = bin(o.challenge);
    let cred, out;
    if (kind === 'passkey') {
      o.user.id = bin(o.user.id); (o.excludeCredentials || []).forEach(c => c.id = bin(c.id));
      cred = await navigator.credentials.create({publicKey: o});
      out = {id: cred.id, rawId: txt(cred.rawId), type: cred.type, response: {clientDataJSON: txt(cred.response.clientDataJSON), attestationObject: txt(cred.response.attestationObject)}};
    } else {
      (o.allowCredentials || []).forEach(c => c.id = bin(c.id));
      cred = await navigator.credentials.get({publicKey: o});
      out = {id: cred.id, rawId: txt(cred.rawId), type: cred.type, clientExtensionResults: {}, response: {clientDataJSON: txt(cred.response.clientDataJSON),
        authenticatorData: txt(cred.response.authenticatorData), signature: txt(cred.response.signature), userHandle: cred.response.userHandle ? txt(cred.response.userHandle) : undefined}};
    }
    const res = await api('', out);
    st.className = 'ok'; st.textContent = kind === 'passkey' ? 'Passkey created' : 'approved';
    st.dataset.done = res.status || 'ok';
  } catch (e) { st.className = 'bad'; st.textContent = 'Not approved: ' + e.message; st.dataset.done = 'error'; }
};
</script></body></html>`))

func page(w http.ResponseWriter, d pageData) {
	w.Header().Set("content-type", "text/html; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	w.Header().Set("content-security-policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'")
	_ = consent.Execute(w, d)
}
