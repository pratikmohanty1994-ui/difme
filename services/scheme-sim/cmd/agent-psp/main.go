// agent-psp is DIFME's agent PSP (ADR-030 step 4, internal/agentpsp): cardholders enrol cards and approve agents'
// mandates with a payment passkey; registered agents get one network credential per purchase.
//
//	SCHEME_URL        the network's VIC/VTS API (scheme simulator), e.g. http://scheme-sim.card-network.svc:8080
//	OTHER_NETWORKS    further card networks and their cards' ranges: "name=url=prefix,prefix;…"
//	PSP_TRID          token requestor id (default 40010000002)
//	PSP_PUBLIC_URL    where cardholders open the consent pages (default https://agent-psp.difme.local)
//	PSP_ADMIN_TOKEN   registers agents (POST /v1/agents)
//	HSM_URL           the security module (keys agent-psp-es256, agent-psp-mle); without it: local keys, development only
//	NTFY_URL          push to the cardholder (ntfy topic difme-<cardholder>); without it the request is only logged
//	PSP_EVENTS_URL    where the network pushes commerce events (default PSP_PUBLIC_URL/network/events)
//	PSP_RBI_EMANDATE  "true" applies RBI's e-mandate / AFA rules to INR mandates (real Indian cards)
//	HTTP_LISTEN       default :8080
package main

import (
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/agentpsp"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	var keys agentpsp.KeyModule
	if u := os.Getenv("HSM_URL"); u != "" {
		keys = agentpsp.NewHSMKeys(u)
		log.Printf("agent-psp: keys in the security module (%s)", u)
	} else {
		keys = agentpsp.NewLocalKeys()
		log.Printf("agent-psp: WARNING local keys (development only)")
	}
	cfg := agentpsp.Config{SchemeURL: env("SCHEME_URL", "http://scheme-sim.card-network.svc:8080"), SchemeKey: os.Getenv("VIC_API_KEY"),
		TRID: env("PSP_TRID", "40010000002"), AppID: env("PSP_APP_ID", "difme-agent-psp"), PublicURL: env("PSP_PUBLIC_URL", "https://agent-psp.difme.local"),
		AdminToken: os.Getenv("PSP_ADMIN_TOKEN"), Keys: keys, AllowUnsignedCredentials: os.Getenv("PSP_ALLOW_UNSIGNED_CREDENTIALS") == "true",
		EventsURL: os.Getenv("PSP_EVENTS_URL"), RBIEMandate: os.Getenv("PSP_RBI_EMANDATE") == "true"}
	var err error
	if cfg.OtherNetworks, err = agentpsp.ParseNetworks(os.Getenv("OTHER_NETWORKS")); err != nil {
		log.Fatalf("OTHER_NETWORKS: %v", err)
	}
	if n := os.Getenv("NTFY_URL"); n != "" {
		cfg.Notify = agentpsp.Ntfy(strings.TrimSuffix(n, "/"), &http.Client{Timeout: 5 * time.Second})
		log.Printf("agent-psp: cardholder push through ntfy (%s)", n)
	}
	p := agentpsp.New(cfg)
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: p.Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("agent-psp: listening on %s (token requestor %s, consent pages at %s)", srv.Addr, cfg.TRID, cfg.PublicURL)
	log.Fatal(srv.ListenAndServe())
}
