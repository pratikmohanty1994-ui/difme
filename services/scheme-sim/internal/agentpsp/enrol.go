package agentpsp

import (
	"fmt"
	"html/template"
	"net/http"
	"strings"
	"time"
)

// Hosted card enrolment. A cardholder's app (OfferMate) never sees a card number: its backend asks the PSP for an
// enrolment, the app opens the enrolment's page in the system browser, the cardholder types the card there, the PSP
// tokenises it with the network (EnrollCard) and the cardholder makes the payment passkey on the same page. The app's
// backend then reads the enrolment: a card reference, the BIN and last four digits (what PCI DSS allows to be shown)
// and the network. The page link is the capability: random, single use, valid for EnrolmentTTL.
//
//	POST /v1/cardholders/{cid}/enrolments   (owner) -> {enrolmentId, status, consentUrl, expiresAt}
//	GET  /v1/enrolments/{id}                (owner) -> the same, with the card once added
//	GET  /consent/card/{id}                 the card page
//	POST /consent/api/card/{id}             {pan, expMonth, expYear} -> the card (never the number)
//	POST /consent/api/card/{id}/otp         {otp}: device binding when the network sent the OTP to the cardholder

// EnrolmentTTL is how long an enrolment page takes a card.
const EnrolmentTTL = 15 * time.Minute

// maxOpenEnrolments bounds the enrolments one cardholder may have waiting for a card.
const maxOpenEnrolments = 5

// claimed marks an enrolment whose card is being tokenised right now.
const claimed = "-"

// Enrolment is one hosted card entry for one cardholder.
type Enrolment struct {
	ID, CardholderID, CardRef string
	Expires                   time.Time
}

// Enrolment states, as the owner reads them.
const (
	EnrolmentOpen            = "OPEN"             // waiting for the card
	EnrolmentOTPRequired     = "OTP_REQUIRED"     // card tokenised; the network's OTP is still to come
	EnrolmentPasskeyRequired = "PASSKEY_REQUIRED" // card tokenised and bound; the payment passkey is still to come
	EnrolmentDone            = "DONE"             // card and passkey: agents may be given mandates on it
	EnrolmentExpired         = "EXPIRED"          // no card was added in time
)

// StartEnrolment opens a card page for the cardholder.
func (p *PSP) StartEnrolment(cardholderID string) (*Enrolment, error) {
	if cardholderID == "" || len(cardholderID) > 128 {
		return nil, fmt.Errorf("%w: cardholderId", ErrInvalidInput)
	}
	now := p.cfg.Now()
	p.mu.Lock()
	defer p.mu.Unlock()
	open := 0
	for id, e := range p.enrolments {
		switch {
		case e.CardRef == "" && !now.Before(e.Expires):
			delete(p.enrolments, id) // expired without a card: nothing to keep
		case e.CardRef == "" && e.CardholderID == cardholderID:
			open++
		}
	}
	if open >= maxOpenEnrolments {
		return nil, fmt.Errorf("%w: too many card pages open; finish or wait for one to expire", ErrState)
	}
	e := &Enrolment{ID: newID("enr_"), CardholderID: cardholderID, Expires: now.Add(EnrolmentTTL)}
	p.enrolments[e.ID] = e
	return e, nil
}

// EnrolmentState reads an enrolment and the card it added, if any.
func (p *PSP) EnrolmentState(id string) (*Enrolment, *Card, string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	e, ok := p.enrolments[id]
	if !ok {
		return nil, nil, "", ErrNotFound
	}
	if e.CardRef == "" || e.CardRef == claimed {
		if e.CardRef == "" && !p.cfg.Now().Before(e.Expires) {
			return e, nil, EnrolmentExpired, nil
		}
		return e, nil, EnrolmentOpen, nil
	}
	c := p.cards[e.CardRef]
	switch {
	case c.pendingOTP != "":
		return e, c, EnrolmentOTPRequired, nil
	case !c.Passkey:
		return e, c, EnrolmentPasskeyRequired, nil
	}
	return e, c, EnrolmentDone, nil
}

// EnrolCard takes the card typed on the enrolment's page: once, before the page expires.
func (p *PSP) EnrolCard(id, pan, expMonth, expYear string) (*Card, error) {
	pan = strings.ReplaceAll(strings.ReplaceAll(pan, " ", ""), "-", "")
	if !luhn(pan) || p.networkName(pan) == "" {
		return nil, fmt.Errorf("%w: that card number isn't valid", ErrInvalidInput)
	}
	if !validExpiry(expMonth, expYear, p.cfg.Now()) {
		return nil, fmt.Errorf("%w: that expiry date isn't valid", ErrInvalidInput)
	}
	// claim the page first, so two submissions can't both enrol a card
	p.mu.Lock()
	e, ok := p.enrolments[id]
	switch {
	case !ok:
		p.mu.Unlock()
		return nil, ErrNotFound
	case e.CardRef != "" || !p.cfg.Now().Before(e.Expires):
		p.mu.Unlock()
		return nil, fmt.Errorf("%w: this card page was used or has expired", ErrState)
	}
	e.CardRef = claimed
	p.mu.Unlock()
	c, err := p.EnrollCard(e.CardholderID, pan, expMonth, expYear)
	p.mu.Lock()
	defer p.mu.Unlock()
	if err != nil {
		e.CardRef = "" // the network refused: the page may be used again until it expires
		return nil, err
	}
	e.CardRef = c.Ref
	return c, nil
}

// EnrolmentOTP finishes device binding for the enrolment's card.
func (p *PSP) EnrolmentOTP(id, otp string) (*Card, error) {
	e, c, _, err := p.EnrolmentState(id)
	if err != nil {
		return nil, err
	}
	if c == nil {
		return nil, fmt.Errorf("%w: no card on this page yet", ErrState)
	}
	return p.SubmitOTP(e.CardRef, otp)
}

func enrolmentView(p *PSP, id string) (map[string]any, error) {
	e, c, status, err := p.EnrolmentState(id)
	if err != nil {
		return nil, err
	}
	v := map[string]any{"enrolmentId": e.ID, "status": status, "expiresAt": e.Expires.Unix(),
		"consentUrl": p.publicBase() + "/consent/card/" + e.ID}
	if c != nil {
		v["card"] = map[string]any{"cardRef": c.Ref, "bin": c.BIN, "last4": c.Last4, "network": c.Network, "passkey": c.Passkey}
	}
	return v, nil
}

func (p *PSP) enrolmentRoutes(mux *http.ServeMux, admin func(http.ResponseWriter, *http.Request) bool) {
	mux.HandleFunc("POST /v1/cardholders/{cid}/enrolments", func(w http.ResponseWriter, r *http.Request) {
		if !admin(w, r) {
			return
		}
		e, err := p.StartEnrolment(r.PathValue("cid"))
		if err != nil {
			reply(w, 201, nil, err)
			return
		}
		v, err := enrolmentView(p, e.ID)
		reply(w, 201, v, err)
	})
	mux.HandleFunc("GET /v1/enrolments/{id}", func(w http.ResponseWriter, r *http.Request) {
		if !admin(w, r) {
			return
		}
		v, err := enrolmentView(p, r.PathValue("id"))
		reply(w, 200, v, err)
	})
	mux.HandleFunc("GET /consent/card/{id}", func(w http.ResponseWriter, r *http.Request) {
		e, c, status, err := p.EnrolmentState(r.PathValue("id"))
		if err != nil || status == EnrolmentExpired {
			http.NotFound(w, r)
			return
		}
		d := cardPageData{ID: e.ID, Status: status}
		if c != nil {
			d.CardRef, d.Last4 = c.Ref, c.Last4
		}
		w.Header().Set("content-type", "text/html; charset=utf-8")
		w.Header().Set("cache-control", "no-store")
		w.Header().Set("referrer-policy", "no-referrer")
		w.Header().Set("content-security-policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; form-action 'none'; frame-ancestors 'none'")
		_ = cardPage.Execute(w, d)
	})
	mux.HandleFunc("POST /consent/api/card/{id}", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Pan, ExpMonth, ExpYear string }
		if !decode(w, r, &q) {
			return
		}
		if e, _, _, err := p.EnrolmentState(r.PathValue("id")); err == nil {
			p.noteDevice(e.CardholderID, r)
		}
		c, err := p.EnrolCard(r.PathValue("id"), q.Pan, q.ExpMonth, q.ExpYear)
		reply(w, 201, cardView(p, c), err)
	})
	mux.HandleFunc("POST /consent/api/card/{id}/otp", func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Otp string }
		if !decode(w, r, &q) {
			return
		}
		c, err := p.EnrolmentOTP(r.PathValue("id"), q.Otp)
		reply(w, 200, cardView(p, c), err)
	})
}

// networkOf names the card network from the leading digits (the networks' published ranges).
func networkOf(pan string) string {
	if len(pan) < 13 || len(pan) > 19 {
		return ""
	}
	n := func(k int) int {
		v := 0
		for _, d := range pan[:k] {
			v = v*10 + int(d-'0')
		}
		return v
	}
	switch {
	case pan[0] == '4':
		return "Visa"
	case n(2) >= 51 && n(2) <= 55, n(4) >= 2221 && n(4) <= 2720:
		return "Mastercard"
	case n(2) == 34 || n(2) == 37:
		return "Amex"
	case n(2) == 60 || n(2) == 65 || n(2) == 81 || n(2) == 82 || n(3) == 508 || n(3) == 353 || n(3) == 356:
		return "RuPay"
	}
	return ""
}

func luhn(pan string) bool {
	if len(pan) < 12 || len(pan) > 19 {
		return false
	}
	sum := 0
	for i := range len(pan) {
		d := pan[len(pan)-1-i]
		if d < '0' || d > '9' {
			return false
		}
		v := int(d - '0')
		if i%2 == 1 {
			if v *= 2; v > 9 {
				v -= 9
			}
		}
		sum += v
	}
	return sum%10 == 0
}

// validExpiry: MM and YYYY, not before this month, at most 20 years ahead.
func validExpiry(mm, yyyy string, now time.Time) bool {
	var m, y int
	if len(mm) != 2 || len(yyyy) != 4 {
		return false
	}
	if _, err := fmt.Sscanf(mm+" "+yyyy, "%d %d", &m, &y); err != nil || m < 1 || m > 12 {
		return false
	}
	cur := now.Year()*12 + int(now.Month())
	exp := y*12 + m
	return exp >= cur && exp <= cur+20*12
}

type cardPageData struct {
	ID, Status, CardRef, Last4 string
}

// The card page: the only place the number is typed. It posts the card to the PSP, then makes the payment passkey
// with the network's WebAuthn options, exactly as the passkey page does.
var cardPage = template.Must(template.New("card").Parse(`<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Add your card · DIFME</title>
<style>
:root{--bg:#f6f7f9;--card:#fff;--ink:#14181f;--muted:#5b6575;--line:#d5dae2;--accent:#1f5eff;--ok:#0b7a43;--bad:#b42318}
@media (prefers-color-scheme:dark){:root{--bg:#0f1218;--card:#171b23;--ink:#e8ebf1;--muted:#9aa4b5;--line:#2c3340;--accent:#6b93ff;--ok:#3ccf8e;--bad:#ff6b5e}}
body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 system-ui,sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
main{background:var(--card);max-width:420px;width:calc(100% - 32px);padding:24px;border-radius:14px;box-shadow:0 2px 16px rgba(0,0,0,.08)}
h1{font-size:20px;margin:0 0 12px}p{margin:4px 0;color:var(--muted)}label{display:block;margin-top:14px;font-weight:600;font-size:14px}
input{box-sizing:border-box;width:100%;margin-top:6px;padding:12px;border:1px solid var(--line);border-radius:10px;background:transparent;color:var(--ink);font-size:16px}
.row{display:flex;gap:12px}.row>div{flex:1}
button{margin-top:18px;width:100%;padding:12px;border:0;border-radius:10px;background:var(--accent);color:#fff;font-size:16px;cursor:pointer}
button:disabled{opacity:.6}[hidden]{display:none!important}
#status{margin-top:14px;min-height:1.5em;font-weight:600}.ok{color:var(--ok)}.bad{color:var(--bad)}
</style></head><body><main data-id="{{.ID}}" data-status="{{.Status}}" data-card="{{.CardRef}}">
<h1>Add your card</h1>
<p>Your card number stays here, with the payment service and the card network. The app gets a token, never the number.</p>
<section id="card" hidden>
<label for="pan">Card number</label><input id="pan" inputmode="numeric" autocomplete="cc-number" maxlength="23" spellcheck="false">
<div class="row"><div><label for="mm">Month (MM)</label><input id="mm" inputmode="numeric" autocomplete="cc-exp-month" maxlength="2"></div>
<div><label for="yy">Year (YYYY)</label><input id="yy" inputmode="numeric" autocomplete="cc-exp-year" maxlength="4"></div></div>
<button id="add">Add card</button></section>
<section id="otp" hidden><label for="code">The code your bank sent you</label><input id="code" inputmode="numeric" autocomplete="one-time-code" maxlength="8">
<button id="verify">Verify</button></section>
<section id="passkey" hidden><p id="ending">{{if .Last4}}Card ending {{.Last4}}{{end}}</p>
<p>Now make the payment passkey: every purchase on this card needs it.</p><button id="make">Create passkey</button></section>
<div id="status" role="status"></div></main>
<script>
const main = document.querySelector('main'), id = main.dataset.id, st = document.getElementById('status');
let card = main.dataset.card;
const bin = s => { s = s.replace(/-/g,'+').replace(/_/g,'/'); s += '='.repeat((4 - s.length % 4) % 4); return Uint8Array.from(atob(s), c => c.charCodeAt(0)); };
const txt = b => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
async function post(path, body) {
  const r = await fetch(path, {method: 'POST', headers: {'content-type': 'application/json'}, body: JSON.stringify(body || {})});
  const j = await r.json(); if (!r.ok) throw new Error((j.error || ('HTTP ' + r.status)).replace(/^(invalid input|wrong state): /, '')); return j;
}
function show(step) { for (const s of ['card', 'otp', 'passkey']) document.getElementById(s).hidden = s !== step; }
function next(c) {
  card = c.cardRef; document.getElementById('ending').textContent = 'Card ending ' + c.last4;
  show(c.status === 'OTP_REQUIRED' ? 'otp' : 'passkey'); st.className = ''; st.textContent = '';
}
async function step(btn, f) {
  btn.disabled = true; st.className = ''; st.textContent = 'One moment…';
  try { await f(); } catch (e) { st.className = 'bad'; st.textContent = e.message; } finally { btn.disabled = false; }
}
document.getElementById('add').onclick = e => step(e.target, async () => {
  const c = await post('/consent/api/card/' + id, {pan: document.getElementById('pan').value, expMonth: document.getElementById('mm').value, expYear: document.getElementById('yy').value});
  document.getElementById('pan').value = ''; next(c);
});
document.getElementById('verify').onclick = e => step(e.target, async () => next(await post('/consent/api/card/' + id + '/otp', {otp: document.getElementById('code').value})));
document.getElementById('make').onclick = e => step(e.target, async () => {
  const o = (await post('/consent/api/passkey/' + card + '/options')).publicKey;
  o.challenge = bin(o.challenge); o.user.id = bin(o.user.id); (o.excludeCredentials || []).forEach(c => c.id = bin(c.id));
  const cred = await navigator.credentials.create({publicKey: o});
  await post('/consent/api/passkey/' + card, {id: cred.id, rawId: txt(cred.rawId), type: cred.type,
    response: {clientDataJSON: txt(cred.response.clientDataJSON), attestationObject: txt(cred.response.attestationObject)}});
  show(''); st.className = 'ok'; st.textContent = 'Card added. You can go back to the app.'; st.dataset.done = 'ok';
});
({OPEN: () => show('card'), OTP_REQUIRED: () => show('otp'), PASSKEY_REQUIRED: () => show('passkey'),
  DONE: () => { st.className = 'ok'; st.textContent = 'This card is already added.'; }})[main.dataset.status]();
</script></body></html>`))
