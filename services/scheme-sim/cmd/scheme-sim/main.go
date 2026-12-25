// scheme-sim: the simulated card network (ISO 8583 over TCP on :8583) with its admin API (HTTP on :8080).
// Optional SEED_CARDS: a JSON list of test cards to load at start. NETWORK_NAME names the network in its log; TOKEN_BIN and
// AGENT_TOKEN_BIN number its tokens, and those of AI agents, from other ranges (the second network, ADR-018).
package main

import (
	"bytes"
	"context"
	"crypto/rsa"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acs"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ca"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/meter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/server"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/threeds"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/vic"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	n := scheme.New()
	if b := os.Getenv("TOKEN_BIN"); b != "" {
		if err := n.Tokens.SetRanges(b, env("AGENT_TOKEN_BIN", b)); err != nil {
			log.Fatalf("TOKEN_BIN, AGENT_TOKEN_BIN: %v", err)
		}
	}
	n.IssuerChecksCAVV = os.Getenv("ISSUER_CHECKS_CAVV") == "true" // no zone key shared with the issuer (the second network)
	if u := os.Getenv("HSM_URL"); u != "" {
		n.HSM = threeds.NewHSMClient(u)        // 3-D Secure CAVV verification (ADR-027)
		n.Tokens.HSM = threeds.NewHSMClient(u) // network token cryptograms as TAVV (ADR-024/026)
	}
	if spec, u := os.Getenv("PIN_TRANSLATE"), os.Getenv("HSM_URL"); spec != "" && u != "" {
		pt, err := scheme.NewHSMPINTranslator(u, spec) // acquirer ZPK -> issuer ZPK for field 52 (ADR-026)
		if err != nil {
			log.Fatal(err)
		}
		n.PIN = pt
		n.Keys = scheme.NewHSMZoneKeys(u, os.Getenv("ZONE_ZMK"), pt.From) // dynamic key exchange with acquirers (ADR-031)
	}
	if u := os.Getenv("ISSUER_URL"); u != "" {
		ic := scheme.NewIssuerClient(u)
		n.Issuer = ic // card-issuer is the issuer host for its cards (ADR-024)
		if h := os.Getenv("HSM_URL"); h != "" && os.Getenv("ISSUER_KEY_EXCHANGE") == "true" {
			// ADR-031: the issuer's CVK and zone PIN key into the network's own module, under the ZMK with the issuer;
			// repeated so a restart of either module heals
			kx := scheme.NewIssuerKeyExchange(ic, h)
			go func() {
				ok := false
				for {
					ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
					kcv, err := kx.Run(ctx)
					cancel()
					if err != nil {
						log.Printf("issuer key exchange: %v", err)
					} else if !ok {
						log.Printf("issuer key exchange: CVK and zone PIN key in the network module (CVK check value %s)", kcv)
						ok = true
					}
					time.Sleep(map[bool]time.Duration{true: 2 * time.Minute, false: 10 * time.Second}[ok])
				}
			}()
		}
	}
	if seed := os.Getenv("SEED_CARDS"); seed != "" {
		var cards []scheme.Card
		if err := json.Unmarshal([]byte(seed), &cards); err != nil {
			log.Fatalf("SEED_CARDS: %v", err)
		}
		for _, c := range cards {
			if err := n.PutCard(c); err != nil {
				log.Fatalf("SEED_CARDS %s: %v", scheme.Mask(c.PAN), err)
			}
		}
		log.Printf("seeded %d test cards", len(cards))
	}
	l, err := net.Listen("tcp", env("ISO_LISTEN", ":8583"))
	if err != nil {
		log.Fatal(err)
	}
	m := &meter.Meter{} // these listeners pass no waypoint, so nothing else counts what they answer (ADR-017)
	go func() { log.Fatal(server.ServeISO(l, n, m)) }()
	var handler http.Handler = server.Admin(n)
	// Network tokenization service for Hyperswitch (ADR-024): /nts/* when configured. The JWE private key stays in
	// the security module (key nts-jwe); Hyperswitch's public key (PEM) encrypts the responses.
	if key, pubPEM, hsm := os.Getenv("NTS_API_KEY"), os.Getenv("NTS_HYPERSWITCH_PUBLIC_KEY"), os.Getenv("HSM_URL"); key != "" && pubPEM != "" && hsm != "" {
		blk, _ := pem.Decode([]byte(pubPEM))
		if blk == nil {
			log.Fatal("NTS_HYPERSWITCH_PUBLIC_KEY: PEM public key required")
		}
		pk, err := x509.ParsePKIXPublicKey(blk.Bytes)
		rsaPub, ok := pk.(*rsa.PublicKey)
		if err != nil || !ok {
			log.Fatal("NTS_HYPERSWITCH_PUBLIC_KEY: RSA public key required")
		}
		nts := ntadapter.New(n.Tokens, env("NTS_REQUESTOR", "HYPERSWITCH"), key, env("NTS_KEY_ID", "nts-jwe"), ntadapter.HSMUnwrap(hsm, "nts-jwe"), rsaPub)
		nts.PublicKey = ntadapter.HSMPublicKey(hsm, "nts-jwe")
		mux := http.NewServeMux()
		mux.Handle("/nts/", nts.Handler("/nts"))
		mux.Handle("/", handler)
		handler = mux
		log.Printf("network tokenization service for Hyperswitch on /nts")
	}
	// Visa Intelligent Commerce's role (ADR-030): VTS enrollment, device binding and passkeys, purchase instructions,
	// credentials, confirmations. Credentials are tokens in the same vault, with TAVVs from the security module.
	if rp := os.Getenv("VIC_RP_ID"); rp != "" {
		cfg := vic.Config{RPID: rp, Origins: strings.Split(env("VIC_ORIGINS", "https://"+rp), ","), EchoOTP: os.Getenv("VIC_ECHO_OTP") == "true"}
		// risk before each credential (ADR-023): Tazama, as the ACS asks it; without it credentials are released unchecked
		if tms, admin := os.Getenv("TAZAMA_TMS_URL"), os.Getenv("TAZAMA_ADMIN_URL"); tms != "" && admin != "" {
			ms, _ := strconv.Atoi(env("TAZAMA_BUDGET_MS", "3000"))
			cfg.Risk = tazamaRisk{acs.NewTazama(tms, admin, time.Duration(ms)*time.Millisecond)}
			log.Printf("vic: credentials are released after Tazama's verdict (%s)", tms)
		}
		if u := os.Getenv("HSM_URL"); u != "" && os.Getenv("VIC_SIGN") != "false" {
			sg := &vicSigner{url: strings.TrimSuffix(u, "/"), http: &http.Client{Timeout: 5 * time.Second}}
			cfg.Sign, cfg.SignChain = sg.sign, sg.chain
			log.Printf("vic: credentials signed by the security module (key vic-sign)")
		}
		v := vic.New(cfg, n.Tokens)
		n.VIC = v
		if addr := os.Getenv("THREEDS_LISTEN"); addr != "" { // the directory server's own way in: its answers carry a card number
			go func() {
				log.Fatal((&http.Server{Addr: addr, Handler: m.HTTP("http-ds", v.DirectoryHandler()), ReadHeaderTimeout: 5 * time.Second}).ListenAndServe())
			}()
			log.Printf("vic: agents' tokens for the 3-D Secure directory server on %s", addr)
		}
		mux := http.NewServeMux()
		vh := v.Handler(os.Getenv("VIC_API_KEY"))
		for _, p := range []string{"/vts/", "/vacp/", "/vars/", "/.well-known/http-message-signatures-directory"} {
			mux.Handle(p, vh)
		}
		mux.Handle("/", handler)
		handler = mux
		log.Printf("visa intelligent commerce role on /vts /vacp /vars (relying party %s)", rp)
	}
	if addr := os.Getenv("ISSUERS_LISTEN"); addr != "" { // issuers' own way in: a replaced card's tokens and agents' enrollments (ADR-024);
		// open once the agents' role is there, or a card replaced at start-up would leave its enrollments behind
		go func() {
			log.Fatal((&http.Server{Addr: addr, Handler: m.HTTP("http-issuers", server.Issuers(n)), ReadHeaderTimeout: 5 * time.Second}).ListenAndServe())
		}()
		log.Printf("issuers' port on %s", addr)
	}
	// The card scheme's certificate authority (owner 2026-11-24): issues the ACS signing certificate on /ca/acs-signing.
	// Its key (SCHEME_CA_KEY, default scheme-ca) stays in the security module, which signs each certificate's digest.
	if hsm := os.Getenv("HSM_URL"); hsm != "" && os.Getenv("SCHEME_CA_KEY") != "-" {
		caKey := env("SCHEME_CA_KEY", "scheme-ca")
		var iss atomic.Pointer[ca.Issuer]
		go func() { // the security module may still be starting
			for i := 0; ; i++ {
				if v, err := ca.New(hsm, caKey); err == nil {
					iss.Store(v)
					log.Printf("scheme CA ready: %s (key %s in the security module)", v.Root.Subject.CommonName, caKey)
					return
				} else if i%15 == 0 {
					log.Printf("scheme CA not ready yet: %v", err)
				}
				time.Sleep(2 * time.Second)
			}
		}()
		mux := http.NewServeMux()
		mux.Handle("/ca/", http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			v := iss.Load()
			if v == nil {
				http.Error(w, "scheme CA starting", http.StatusServiceUnavailable)
				return
			}
			v.Handler().ServeHTTP(w, r)
		}))
		mux.Handle("/", handler)
		handler = mux
	}
	top := http.NewServeMux()
	top.Handle("GET /metrics", m)
	top.Handle("/", m.HTTP("http", handler))
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: top, ReadHeaderTimeout: 5 * time.Second}
	log.Printf("%s: ISO 8583 on %s, admin on %s", env("NETWORK_NAME", "scheme-sim"), l.Addr(), srv.Addr)
	log.Fatal(srv.ListenAndServe())
}

// tazamaRisk is the ACS's Tazama client in the VIC role's terms.
type tazamaRisk struct{ t *acs.Tazama }

func (r tazamaRisk) Evaluate(ctx context.Context, id, payer, merchant string, amountMinor int64, currency string, difme map[string]any) (string, string) {
	v, d := r.t.EvaluateContext(ctx, id, payer, merchant, amountMinor, currency, difme)
	return string(v), d
}

// vicSigner signs agent credentials in the security module (POST /v1/vic/sign, key vic-sign: only the scheme
// simulator may call it) and serves its certificate (GET /v1/certs/vic-sign), fetched once the module has it.
type vicSigner struct {
	url  string
	http *http.Client
	mu   sync.Mutex
	x5c  []string
}

func (v *vicSigner) chain() ([]string, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.x5c != nil {
		return v.x5c, nil
	}
	r, err := v.http.Get(v.url + "/v1/certs/vic-sign")
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out struct{ X5c string }
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 || out.X5c == "" {
		return nil, fmt.Errorf("security module: no certificate for vic-sign (HTTP %d)", r.StatusCode)
	}
	v.x5c = []string{out.X5c}
	return v.x5c, nil
}

func (v *vicSigner) sign(in []byte) ([]byte, error) {
	b, _ := json.Marshal(map[string]string{"data": strings.ToUpper(hex.EncodeToString(in))})
	r, err := v.http.Post(v.url+"/v1/vic/sign", "application/json", bytes.NewReader(b))
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out struct{ Signature, Error string }
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 || out.Signature == "" {
		return nil, fmt.Errorf("security module: vic sign HTTP %d %s", r.StatusCode, out.Error)
	}
	return hex.DecodeString(out.Signature)
}
