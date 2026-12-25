// Package threedsserver is DIFME's 3DS Server (ADR-027): the merchant side of EMV 3DS 2.3.1, the piece between a
// merchant (or its PSP) and the card scheme's directory server. It builds and sends the AReq through the DS, frames
// the ACS's browser challenge on the merchant's page, receives the final CRes there and the authoritative result in
// the RReq the ACS sends through the DS, and runs 3RI (merchant-initiated, deviceChannel 03) authentications for
// recurring and agent payments. The authentication value (CAVV) and ECI it returns go into the authorisation.
//
//	POST /3dss/v1/authenticate   {acctNumber, cardExpiryDate (YYMM), amountMinor, currency (ISO numeric), merchantName,
//	                              acquirerMerchantID, channel "browser" | "3ri", threeRIInd, challengeInd, spc,
//	                              browser {userAgent, language, tz, ip}} -> result (+ checkoutUrl when challenged)
//	GET  /3dss/v1/results/{id}   the transaction's latest result (RReq beats ARes)
//	POST /3dss/rreq              from the DS: the ACS's results request -> RRes
//	GET  /3dss/checkout/{id}     merchant page framing the ACS challenge (iframe allowed payment + WebAuthn)
//	POST /3dss/notify/{id}       the challenge window's final CRes (browser form post)
//
// Transactions are kept in memory (an hour).
package threedsserver

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"html/template"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"time"
)

type Config struct {
	DSURL     string      // directory server AReq endpoint, e.g. http://ds.card-network.svc:8091/3ds/areq
	Others    []Directory // other networks' directory servers, each with its card and token ranges; everything else goes to DSURL
	SelfURL   string      // this server as the DS reaches it (threeDSServerURL: RReqs), e.g. http://threeds-server.acquirer.svc:8080
	PublicURL string      // this server as the cardholder's browser reaches it (notificationURL, checkout page)
	Now       func() time.Time
}

// Directory is the directory server of one card network.
type Directory struct {
	Name, URL string
	Prefixes  []string
}

// ParseDirectories reads "name=url=prefix,prefix;…".
func ParseDirectories(v string) ([]Directory, error) {
	var out []Directory
	for _, e := range strings.Split(v, ";") {
		if e = strings.TrimSpace(e); e == "" {
			continue
		}
		p := strings.Split(e, "=")
		if len(p) != 3 || p[0] == "" || !strings.HasPrefix(p[1], "http") {
			return nil, fmt.Errorf("directory server %q: name=url=prefix,prefix", e)
		}
		d := Directory{Name: p[0], URL: p[1], Prefixes: strings.Split(p[2], ",")}
		for _, x := range d.Prefixes {
			if len(x) < 6 || strings.Trim(x, "0123456789") != "" {
				return nil, fmt.Errorf("directory server %s: prefix %q: at least 6 digits", d.Name, x)
			}
		}
		out = append(out, d)
	}
	return out, nil
}

// directory is where a card's AReq goes: its network's directory server, for only that network's CAVV can pay with it.
func (s *Server) directory(card string) string {
	for _, d := range s.cfg.Others {
		for _, p := range d.Prefixes {
			if strings.HasPrefix(card, p) {
				return d.URL
			}
		}
	}
	return s.cfg.DSURL
}

type txn struct {
	ID, DSTransID, ACSTransID string
	Status, Reason            string // transStatus, transStatusReason
	CAVV, ECI, Via            string // via: ares | rreq
	ACSURL, CReq              string
	Methods                   []string
	CRes                      string // transStatus in the browser's CRes
	Created                   time.Time
	Amount                    int64
	Merchant                  string
	req                       Request        // to send AReq #2 of merchant-initiated SPC
	areq                      map[string]any // the AReq as sent
	SPC                       map[string]any // ARes S: spcTransData + webAuthnCredList for the merchant's SPC call
}

type Server struct {
	cfg  Config
	http *http.Client
	mu   sync.Mutex
	txns map[string]*txn
}

func New(cfg Config) *Server {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	return &Server{cfg: cfg, http: &http.Client{Timeout: 15 * time.Second}, txns: map[string]*txn{}}
}

func uuid() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	b[6], b[8] = b[6]&0x0f|0x40, b[8]&0x3f|0x80
	h := hex.EncodeToString(b)
	return h[:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:]
}

// Request is what the merchant asks to authenticate.
type Request struct {
	AcctNumber         string `json:"acctNumber"`
	CardExpiryDate     string `json:"cardExpiryDate"`
	AmountMinor        int64  `json:"amountMinor"`
	Currency           string `json:"currency"`
	MerchantName       string `json:"merchantName"`
	AcquirerMerchantID string `json:"acquirerMerchantID"`
	Channel            string `json:"channel"`      // browser (default) | 3ri
	ThreeRIInd         string `json:"threeRIInd"`   // 3RI reason, e.g. 01 recurring, 02 instalment, 05 account verification
	ChallengeInd       string `json:"challengeInd"` // threeDSRequestorChallengeInd
	SPC                bool   `json:"spc"`
	MessageCategory    string `json:"messageCategory"` // 01 payment (default), 02 non-payment (e.g. 3RI card verification)
	Browser            struct {
		UserAgent, Language, TZ, IP string
	} `json:"browser"`
}

// Authenticate sends the AReq through the DS and returns the merchant's view of the ARes.
func (s *Server) Authenticate(q Request) (map[string]any, error) {
	if len(q.AcctNumber) < 12 || len(q.CardExpiryDate) != 4 || q.AmountMinor <= 0 || q.MerchantName == "" {
		return nil, fmt.Errorf("acctNumber, cardExpiryDate (YYMM), amountMinor and merchantName are required")
	}
	if q.Currency == "" {
		q.Currency = "356"
	}
	if q.AcquirerMerchantID == "" {
		q.AcquirerMerchantID = "HYPERSWITCH"
	}
	t := &txn{ID: uuid(), Created: s.cfg.Now(), Amount: q.AmountMinor, Merchant: q.MerchantName}
	cat := q.MessageCategory
	if cat != "02" {
		cat = "01"
	}
	areq := map[string]any{"messageType": "AReq", "messageVersion": "2.3.1", "messageCategory": cat, "threeDSServerTransID": t.ID,
		"threeDSServerURL": strings.TrimSuffix(s.cfg.SelfURL, "/") + "/3dss/rreq", "threeDSServerRefNumber": "DIFME-3DSS-SIM",
		"acctNumber": q.AcctNumber, "cardExpiryDate": q.CardExpiryDate, "purchaseAmount": fmt.Sprint(q.AmountMinor), "purchaseCurrency": q.Currency,
		"purchaseExponent": "2", "purchaseDate": s.cfg.Now().UTC().Format("20060102150405"), "merchantName": q.MerchantName,
		"acquirerMerchantID": q.AcquirerMerchantID, "acquirerBIN": "400000", "mcc": "5999", "merchantCountryCode": "356"}
	if q.ChallengeInd != "" {
		areq["threeDSRequestorChallengeInd"] = q.ChallengeInd
	}
	if q.Channel == "3ri" {
		areq["deviceChannel"] = "03"
		ri := q.ThreeRIInd
		if ri == "" {
			ri = "01"
		}
		areq["threeRIInd"] = ri
	} else {
		areq["deviceChannel"] = "02"
		areq["notificationURL"] = strings.TrimSuffix(s.cfg.PublicURL, "/") + "/3dss/notify/" + t.ID
		areq["threeDSCompInd"] = "U"
		ua := q.Browser.UserAgent
		if ua == "" {
			ua = "Mozilla/5.0"
		}
		areq["browserUserAgent"], areq["browserLanguage"], areq["browserTZ"], areq["browserIP"] = ua, q.Browser.Language, q.Browser.TZ, q.Browser.IP
		areq["browserAcceptHeader"], areq["browserJavaEnabled"], areq["browserJavascriptEnabled"] = "text/html", false, true
		if q.SPC {
			areq["threeDSRequestorSpcSupport"] = "Y"
			areq["payeeOrigin"] = strings.TrimSuffix(s.cfg.PublicURL, "/")
		}
	}
	b, _ := json.Marshal(areq)
	r, err := s.http.Post(s.directory(q.AcctNumber), "application/json", bytes.NewReader(b))
	if err != nil {
		return nil, fmt.Errorf("directory server: %w", err)
	}
	defer r.Body.Close()
	var ares map[string]any
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<17)).Decode(&ares); err != nil || r.StatusCode != 200 {
		return nil, fmt.Errorf("directory server: HTTP %d %v", r.StatusCode, ares)
	}
	t.DSTransID, t.ACSTransID = str(ares, "dsTransID"), str(ares, "acsTransID")
	t.Status, t.Reason, t.CAVV, t.ECI, t.Via = str(ares, "transStatus"), str(ares, "transStatusReason"), str(ares, "authenticationValue"), str(ares, "eci"), "ares"
	if ms, ok := ares["authenticationMethod"].([]any); ok {
		for _, m := range ms {
			t.Methods = append(t.Methods, fmt.Sprint(m))
		}
	}
	t.req, t.areq = q, areq
	if t.Status == "S" { // merchant-initiated SPC: the merchant's page calls SPC with the ACS's data, then AReq #2
		t.SPC = map[string]any{"spcTransData": ares["spcTransData"], "webAuthnCredList": ares["webAuthnCredList"]}
	}
	if t.Status == "C" {
		t.ACSURL = str(ares, "acsURL")
		creq, _ := json.Marshal(map[string]string{"messageType": "CReq", "messageVersion": "2.3.1", "threeDSServerTransID": t.ID,
			"acsTransID": t.ACSTransID, "challengeWindowSize": "05"})
		t.CReq = base64.RawURLEncoding.EncodeToString(creq)
	}
	s.mu.Lock()
	for k, v := range s.txns {
		if s.cfg.Now().Sub(v.Created) > time.Hour {
			delete(s.txns, k)
		}
	}
	s.txns[t.ID] = t
	s.mu.Unlock()
	slog.Info("3dss: AReq", "threeDSServerTransID", t.ID, "channel", areq["deviceChannel"], "transStatus", t.Status, "merchant", q.MerchantName, "amount", q.AmountMinor)
	return s.view(t), nil
}

// SPCAssertion completes merchant-initiated SPC [EMVCO-SPC]: AReq #2 with the same purchase, the SPC assertion
// (threeDSReqAuthMethod 09) and the prior transaction (method 05, the first ARes's acsTransID); its ARes is the result.
func (s *Server) SPCAssertion(id string, assertion json.RawMessage) (map[string]any, error) {
	t, ok := s.get(id)
	if !ok || t.SPC == nil {
		return nil, fmt.Errorf("no SPC transaction %s", id)
	}
	areq := map[string]any{}
	for k, v := range t.areq {
		areq[k] = v
	}
	id2 := uuid()
	areq["threeDSServerTransID"] = id2
	var fb struct {
		Fallback bool `json:"fallback"`
	}
	_ = json.Unmarshal(assertion, &fb)
	if fb.Fallback {
		// the browser can't run SPC (no platform support, or the cardholder declined): AReq #2 without SPC support, so
		// the ACS challenges in its own window (where the passkey works through WebAuthn) [EMVCO-SPC]
		delete(areq, "threeDSRequestorSpcSupport")
	} else {
		areq["threeDSRequestorAuthenticationInfo"] = map[string]any{"threeDSReqAuthMethod": "09",
			"threeDSReqAuthTimestamp": s.cfg.Now().UTC().Format("200601021504"), "threeDSReqAuthData": string(assertion)}
		areq["threeDSRequestorPriorAuthenticationInfo"] = map[string]any{"threeDSReqPriorAuthMethod": "05", "threeDSReqPriorRef": t.ACSTransID,
			"threeDSReqPriorAuthTimestamp": t.Created.UTC().Format("200601021504")}
	}
	b, _ := json.Marshal(areq)
	r, err := s.http.Post(s.directory(t.req.AcctNumber), "application/json", bytes.NewReader(b))
	if err != nil {
		return nil, fmt.Errorf("directory server: %w", err)
	}
	defer r.Body.Close()
	var ares map[string]any
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<17)).Decode(&ares); err != nil || r.StatusCode != 200 {
		return nil, fmt.Errorf("directory server: HTTP %d %v", r.StatusCode, ares)
	}
	s.mu.Lock()
	t.Status, t.Reason, t.CAVV, t.ECI, t.Via = str(ares, "transStatus"), str(ares, "transStatusReason"), str(ares, "authenticationValue"), str(ares, "eci"), "spc-areq2"
	s.txns[id2] = t // the ACS answers AReq #2 (RReq, CReq) under its own threeDSServerTransID
	if t.Status == "C" {
		t.SPC, t.ACSTransID, t.ACSURL, t.Via = nil, str(ares, "acsTransID"), str(ares, "acsURL"), "ares"
		creq, _ := json.Marshal(map[string]string{"messageType": "CReq", "messageVersion": "2.3.1", "threeDSServerTransID": id2,
			"acsTransID": t.ACSTransID, "challengeWindowSize": "05"})
		t.CReq = base64.RawURLEncoding.EncodeToString(creq)
	}
	t.Methods = nil
	if ms, ok := ares["authenticationMethod"].([]any); ok {
		for _, m := range ms {
			t.Methods = append(t.Methods, fmt.Sprint(m))
		}
	}
	v := s.view(t)
	s.mu.Unlock()
	slog.Info("3dss: SPC AReq #2", "threeDSServerTransID", id, "transStatus", t.Status)
	return v, nil
}

func (s *Server) view(t *txn) map[string]any {
	v := map[string]any{"threeDSServerTransID": t.ID, "dsTransID": t.DSTransID, "acsTransID": t.ACSTransID, "transStatus": t.Status, "via": t.Via}
	if t.Reason != "" {
		v["transStatusReason"] = t.Reason
	}
	if t.CAVV != "" {
		v["authenticationValue"], v["eci"] = t.CAVV, t.ECI
	}
	if len(t.Methods) > 0 {
		v["authenticationMethod"] = t.Methods
	}
	if t.ACSURL != "" {
		v["acsURL"], v["creq"] = t.ACSURL, t.CReq
		v["checkoutUrl"] = strings.TrimSuffix(s.cfg.PublicURL, "/") + "/3dss/checkout/" + t.ID
	}
	if t.SPC != nil {
		v["spc"] = t.SPC
		v["checkoutUrl"] = strings.TrimSuffix(s.cfg.PublicURL, "/") + "/3dss/checkout/" + t.ID
	}
	if t.CRes != "" {
		v["cresTransStatus"] = t.CRes
	}
	return v
}

func str(m map[string]any, k string) string {
	if v, ok := m[k].(string); ok {
		return v
	}
	return ""
}

func (s *Server) get(id string) (*txn, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t, ok := s.txns[id]
	return t, ok
}

// RReq is the ACS's results request, relayed by the DS: the challenge's authoritative outcome.
func (s *Server) RReq(rr map[string]any) (map[string]any, int) {
	id := str(rr, "threeDSServerTransID")
	s.mu.Lock()
	t, ok := s.txns[id]
	if ok {
		t.Status, t.Reason, t.CAVV, t.ECI, t.Via = str(rr, "transStatus"), str(rr, "transStatusReason"), str(rr, "authenticationValue"), str(rr, "eci"), "rreq"
		if ms, ok := rr["authenticationMethod"].([]any); ok {
			t.Methods = nil
			for _, m := range ms {
				t.Methods = append(t.Methods, fmt.Sprint(m))
			}
		}
	}
	s.mu.Unlock()
	res := map[string]any{"messageType": "RRes", "messageVersion": str(rr, "messageVersion"), "threeDSServerTransID": id,
		"dsTransID": str(rr, "dsTransID"), "acsTransID": str(rr, "acsTransID")}
	if !ok {
		res["resultsStatus"] = "03" // not delivered: unknown transaction
		return res, 200
	}
	res["resultsStatus"] = "01"
	slog.Info("3dss: RReq", "threeDSServerTransID", id, "transStatus", t.Status)
	return res, 200
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	mux.HandleFunc("POST /3dss/v1/authenticate", func(w http.ResponseWriter, r *http.Request) {
		var q Request
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&q); err != nil {
			writeJSON(w, 400, map[string]string{"error": "JSON body required"})
			return
		}
		v, err := s.Authenticate(q)
		if err != nil {
			writeJSON(w, 502, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, 200, v)
	})
	mux.HandleFunc("POST /3dss/v1/spc/{id}", func(w http.ResponseWriter, r *http.Request) {
		b, err := io.ReadAll(io.LimitReader(r.Body, 1<<16))
		if err != nil || !json.Valid(b) {
			writeJSON(w, 400, map[string]string{"error": "the SPC assertion (PublicKeyCredential JSON) is required"})
			return
		}
		v, err := s.SPCAssertion(r.PathValue("id"), b)
		if err != nil {
			writeJSON(w, 502, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, 200, v)
	})
	mux.HandleFunc("GET /3dss/v1/results/{id}", func(w http.ResponseWriter, r *http.Request) {
		t, ok := s.get(r.PathValue("id"))
		if !ok {
			writeJSON(w, 404, map[string]string{"error": "unknown transaction"})
			return
		}
		s.mu.Lock()
		v := s.view(t)
		s.mu.Unlock()
		writeJSON(w, 200, v)
	})
	mux.HandleFunc("POST /3dss/rreq", func(w http.ResponseWriter, r *http.Request) {
		var rr map[string]any
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<17)).Decode(&rr); err != nil {
			writeJSON(w, 400, map[string]string{"error": "RReq JSON required"})
			return
		}
		res, code := s.RReq(rr)
		writeJSON(w, code, res)
	})
	mux.HandleFunc("GET /3dss/checkout/{id}", func(w http.ResponseWriter, r *http.Request) {
		t, ok := s.get(r.PathValue("id"))
		if !ok || (t.ACSURL == "" && t.SPC == nil) {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("content-type", "text/html; charset=utf-8")
		w.Header().Set("cache-control", "no-store")
		spc := ""
		if t.SPC != nil {
			b, _ := json.Marshal(t.SPC)
			spc = string(b)
		}
		_ = checkout.Execute(w, map[string]any{"ID": t.ID, "ACSURL": t.ACSURL, "CReq": t.CReq, "Merchant": t.Merchant, "SPC": spc,
			"Amount": fmt.Sprintf("%d.%02d", t.Amount/100, t.Amount%100)})
	})
	mux.HandleFunc("POST /3dss/notify/{id}", func(w http.ResponseWriter, r *http.Request) {
		_ = r.ParseForm()
		status := "?"
		if b, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(r.PostFormValue("cres"), "=")); err == nil {
			var cres map[string]any
			if json.Unmarshal(b, &cres) == nil {
				status = str(cres, "transStatus")
			}
		}
		s.mu.Lock()
		if t, ok := s.txns[r.PathValue("id")]; ok {
			t.CRes = status
		}
		s.mu.Unlock()
		w.Header().Set("content-type", "text/html; charset=utf-8")
		_, _ = fmt.Fprintf(w, `<!doctype html><html><body><p id="cres" data-status="%s">Authentication finished (%s).</p></body></html>`, template.HTMLEscapeString(status), template.HTMLEscapeString(status))
	})
	return mux
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

// The merchant's checkout step during a challenge: the ACS's challenge window in an iframe (EMV 3DS browser flow:
// form post of the CReq into the frame), allowed to use SPC and WebAuthn; the page polls this server for the RReq's
// result and shows it.
var checkout = template.Must(template.New("checkout").Parse(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Checkout · {{.Merchant}}</title>
<style>body{font:16px system-ui,sans-serif;margin:16px;max-width:520px}iframe{width:100%;height:480px;border:1px solid #ccc;border-radius:8px}
button{font:inherit;padding:10px;width:100%}#status{margin-top:12px;font-weight:600}</style></head><body>
<h1>{{.Merchant}}</h1><p>Paying INR {{.Amount}}. Your bank asks you to confirm.</p>
<div id="status" role="status"></div>
{{if .SPC}}<button id="spc" data-spc="{{.SPC}}">Pay with your card passkey</button>
<script>
const st=document.getElementById('status'), d=JSON.parse(document.getElementById('spc').dataset.spc), t=d.spcTransData;
const bin=s=>{s=s.replace(/-/g,'+').replace(/_/g,'/');s+='='.repeat((4-s.length%4)%4);return Uint8Array.from(atob(s),c=>c.charCodeAt(0))};
const txt=b=>btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
document.getElementById('spc').onclick=async()=>{try{
 const req=new PaymentRequest([{supportedMethods:'secure-payment-confirmation',data:{rpId:d.webAuthnCredList[0].rpId,
  credentialIds:d.webAuthnCredList.map(c=>bin(c.webAuthnCred)),challenge:bin(t.challenge),instrument:{displayName:t.displayName,icon:t.icon},
  payeeName:t.payeeName||undefined,payeeOrigin:t.payeeOrigin||undefined,timeout:t.timeout}}],{total:{label:'Total',amount:{currency:t.currency,value:t.value}}});
 const resp=await req.show(); await resp.complete('success'); const c=resp.details, r=c.response;
 const out=c.toJSON?c.toJSON():{id:c.id,rawId:txt(c.rawId),type:c.type,clientExtensionResults:{},response:{clientDataJSON:txt(r.clientDataJSON),
  authenticatorData:txt(r.authenticatorData),signature:txt(r.signature),userHandle:r.userHandle?txt(r.userHandle):undefined}};
 const res=await fetch('/3dss/v1/spc/{{.ID}}',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(out)});
 const j=await res.json();st.textContent='Bank answered: '+(j.transStatus||j.error)+(j.eci?' (ECI '+j.eci+')':'');st.dataset.done=j.transStatus||'error';
}catch(e){ // no SPC here (or declined): the bank's own challenge instead
 st.textContent='Passkey payment unavailable here ('+e.message+'): your bank will ask you directly';
 const r=await fetch('/3dss/v1/spc/{{.ID}}',{method:'POST',headers:{'content-type':'application/json'},body:'{"fallback":true}'});
 const j=await r.json(); if(j.transStatus==='C'){st.dataset.done='challenge';setTimeout(()=>location.reload(),300)}
 else{st.textContent='Bank answered: '+(j.transStatus||j.error);st.dataset.done=j.transStatus||'error'}}};
</script>
{{else}}<iframe name="challenge" id="challenge" allow="payment *; publickey-credentials-get *"></iframe>
<form id="creq" method="post" action="{{.ACSURL}}" target="challenge"><input type="hidden" name="creq" value="{{.CReq}}">
<input type="hidden" name="threeDSSessionData" value="{{.ID}}"></form>
<script>
document.getElementById('creq').submit();
const st=document.getElementById('status');
const poll=setInterval(async()=>{const r=await fetch('/3dss/v1/results/{{.ID}}');if(!r.ok)return;const j=await r.json();
 if(j.via==='rreq'){clearInterval(poll);st.textContent='Bank answered: '+j.transStatus+(j.eci?' (ECI '+j.eci+')':'');st.dataset.done=j.transStatus}},500);
</script>{{end}}
</body></html>`))
