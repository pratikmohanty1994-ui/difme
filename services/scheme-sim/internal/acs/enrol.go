package acs

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// Issuer-app passkey enrolment in the cardholder's browser (ADR-027): the issuer (its app or online banking, behind
// IssuerAuth) asks for a one-time link for a card; the cardholder opens it, the page runs WebAuthn create with the
// ACS's registration options (relying party FIDOConfig.RPID, payment extension for SPC) and the ACS stores the
// credential under the card reference, as POST /3ds/fido/registration does. The link carries no card data and is
// valid once, for 10 minutes.
//
//	POST /3ds/fido/enrolment-links {"acctNumber"} (issuer) -> {"url"}
//	GET  /3ds/fido/enrol/{token}                  the page
//	POST /3ds/fido/enrol/{token}/options          -> creation options
//	POST /3ds/fido/enrol/{token}                  PublicKeyCredential JSON -> {"status": "registered"}

type enrolLink struct {
	pan, regToken string
	expires       time.Time
}

func (a *ACS) enrolRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /3ds/fido/enrolment-links", a.issuer(func(w http.ResponseWriter, r *http.Request) {
		var in struct {
			AcctNumber string `json:"acctNumber"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<12)).Decode(&in); err != nil || len(in.AcctNumber) < 12 {
			writeJSON(w, 400, map[string]string{"error": "{\"acctNumber\"} required"})
			return
		}
		if !a.fidoOn() {
			writeJSON(w, 400, map[string]string{"error": "FIDO not configured"})
			return
		}
		b := make([]byte, 18)
		_, _ = rand.Read(b)
		tok := hex.EncodeToString(b)
		a.enrolMu.Lock()
		if a.enrol == nil {
			a.enrol = map[string]enrolLink{}
		}
		for k, v := range a.enrol {
			if a.cfg.Now().After(v.expires) {
				delete(a.enrol, k)
			}
		}
		a.enrol[tok] = enrolLink{pan: in.AcctNumber, expires: a.cfg.Now().Add(10 * time.Minute)}
		a.enrolMu.Unlock()
		writeJSON(w, 200, map[string]string{"url": a.publicBase() + "/3ds/fido/enrol/" + tok})
	}))
	link := func(tok string, take bool) (enrolLink, bool) {
		a.enrolMu.Lock()
		defer a.enrolMu.Unlock()
		l, ok := a.enrol[tok]
		if !ok || a.cfg.Now().After(l.expires) {
			return l, false
		}
		if take {
			delete(a.enrol, tok)
		}
		return l, true
	}
	mux.HandleFunc("GET /3ds/fido/enrol/{t}", func(w http.ResponseWriter, r *http.Request) {
		l, ok := link(r.PathValue("t"), false)
		if !ok {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("content-type", "text/html; charset=utf-8")
		w.Header().Set("cache-control", "no-store")
		w.Header().Set("content-security-policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'")
		_ = enrolPage.Execute(w, map[string]string{"Last4": last4(l.pan)})
	})
	mux.HandleFunc("POST /3ds/fido/enrol/{t}/options", func(w http.ResponseWriter, r *http.Request) {
		tok := r.PathValue("t")
		l, ok := link(tok, false)
		if !ok {
			writeJSON(w, 404, map[string]string{"error": "link expired"})
			return
		}
		o, err := a.FIDORegistrationOptions(r.Context(), l.pan)
		if err != nil {
			reply(w, nil, err)
			return
		}
		a.enrolMu.Lock()
		l.regToken, _ = o["registrationToken"].(string)
		a.enrol[tok] = l
		a.enrolMu.Unlock()
		writeJSON(w, 200, map[string]any{"publicKey": o["publicKey"]})
	})
	mux.HandleFunc("POST /3ds/fido/enrol/{t}", func(w http.ResponseWriter, r *http.Request) {
		l, ok := link(r.PathValue("t"), true)
		if !ok || l.regToken == "" {
			writeJSON(w, 404, map[string]string{"error": "link expired"})
			return
		}
		b, _ := io.ReadAll(io.LimitReader(r.Body, 1<<16))
		id, err := a.FIDORegister(r.Context(), l.pan, l.regToken, b)
		if err != nil {
			reply(w, nil, err)
			return
		}
		slog.Info("3ds: passkey enrolled in the cardholder's browser", "card", mask(l.pan))
		writeJSON(w, 200, map[string]string{"status": "registered", "credentialId": id})
	})
}

// publicBase is the scheme://host[:port] of the challenge URL: the ACS as the cardholder's browser reaches it.
func (a *ACS) publicBase() string {
	u, err := url.Parse(a.cfg.ChallengeURL)
	if err != nil || u.Host == "" {
		return ""
	}
	return u.Scheme + "://" + u.Host
}

var enrolPage = template.Must(template.New("enrol").Parse(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Card passkey</title>
<style>body{font:16px system-ui,sans-serif;margin:16px;max-width:420px}button{font:inherit;padding:10px;width:100%}
#status{margin-top:12px;font-weight:600}</style></head><body>
<h1>Secure your card with a passkey</h1><p>Card ending {{.Last4}}. Online purchases can then be confirmed with your fingerprint or face.</p>
<button id="approve">Create passkey</button><div id="status" role="status"></div>
<script>
const st=document.getElementById('status'), base=location.pathname;
const bin=s=>{s=s.replace(/-/g,'+').replace(/_/g,'/');s+='='.repeat((4-s.length%4)%4);return Uint8Array.from(atob(s),c=>c.charCodeAt(0))};
const txt=b=>btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
document.getElementById('approve').onclick=async()=>{try{
 const o=(await (await fetch(base+'/options',{method:'POST'})).json()).publicKey;
 o.challenge=bin(o.challenge);o.user.id=bin(o.user.id);(o.excludeCredentials||[]).forEach(c=>c.id=bin(c.id));
 const c=await navigator.credentials.create({publicKey:o});
 const r=await fetch(base,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({id:c.id,rawId:txt(c.rawId),type:c.type,
  response:{clientDataJSON:txt(c.response.clientDataJSON),attestationObject:txt(c.response.attestationObject)},clientExtensionResults:c.getClientExtensionResults()})});
 const j=await r.json();if(!r.ok)throw new Error(j.error||r.status);st.textContent='Passkey created';st.dataset.done=j.status;
}catch(e){st.textContent='Not created: '+e.message;st.dataset.done='error'}};
</script></body></html>`))

// NtfyOOB is the out-of-band challenge as a real push (ADR-027): the ACS publishes to the card's topic (the
// issuer's random name for it, Card.PushTopic) on a self-hosted ntfy server; the cardholder's app (ntfy / UnifiedPush,
// or the DIFME app) shows it and answers POST /3ds/oob/{acsTransID}. The message carries the merchant, amount and acsTransID, never the
// card number, and the log never the topic.
type NtfyOOB struct {
	URL  string
	HTTP *http.Client
}

func (n NtfyOOB) Notify(ctx context.Context, card Card, pan, acsTransID, merchant string, amountMinor int64, currency string) error {
	if card.PushTopic == "" {
		slog.Error("3ds: out-of-band push: the issuer gave no topic for the card", "acsTransID", acsTransID)
		return errors.New("no push topic")
	}
	msg, _ := json.Marshal(map[string]any{"acsTransID": acsTransID, "merchant": merchant, "amountMinor": amountMinor, "currency": currency,
		"card": "•••• " + last4(pan)})
	req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimSuffix(n.URL, "/")+"/"+url.PathEscape(card.PushTopic), bytes.NewReader(msg))
	if err != nil {
		return errors.New("push server address")
	}
	req.Header.Set("Title", "Confirm your purchase at "+merchant)
	req.Header.Set("Tags", "lock")
	req.Header.Set("Priority", "high")
	r, err := n.HTTP.Do(req)
	var ue *url.Error
	if errors.As(err, &ue) {
		err = ue.Err // without the URL: the topic is in it
	}
	if err != nil {
		slog.Error("3ds: out-of-band push", "acsTransID", acsTransID, "err", err)
		return err
	}
	r.Body.Close()
	slog.Info("3ds: out-of-band push", "acsTransID", acsTransID, "status", r.StatusCode)
	if r.StatusCode/100 != 2 {
		return fmt.Errorf("push: HTTP %d", r.StatusCode)
	}
	return nil
}
