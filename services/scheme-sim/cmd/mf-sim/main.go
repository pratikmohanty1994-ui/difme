// mf-sim simulates the mutual-fund side of DIFME's MF vertical (ADR-035, internal/mf): scheme catalogue, KRA, the
// execution-only platform's order intake with mandate bounds, fund house and RTA, NACH-style SIP debits and
// account-aggregator triggers. All of it is simulated and says so in its answers.
//
//	PHEE_CHANNEL_URL  Mifos PH-EE channel connector (A2A into the fund house's collection account); without it an
//	                  in-memory ledger where every DIFME account starts with MF_SIM_OPENING_MINOR (development only)
//	PHEE_TENANT       default "default"
//	PHEE_TOKEN_URL + PHEE_CLIENT_ID + PHEE_CLIENT_SECRET   Keycloak client credentials for the channel (client difme-mf)
//	VC_MANDATE_URL    vc-mandate-svc: closed-mandate checks and the folio / SIP credential offers; without it agent
//	                  orders are refused and no credential is offered
//	MF_REQUIRE_IDENTITY "true": investor routes need the gateway's X-Difme-Investor / X-Difme-Account headers
//	HTTP_LISTEN       default :8080
package main

import (
	"log"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/mf"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	client := &http.Client{Timeout: 15 * time.Second}
	var settle mf.Settlement
	if u := os.Getenv("PHEE_CHANNEL_URL"); u != "" {
		settle = &mf.PHEE{ChannelURL: strings.TrimSuffix(u, "/"), Tenant: env("PHEE_TENANT", "default"), HTTP: client,
			TokenURL: os.Getenv("PHEE_TOKEN_URL"), ClientID: os.Getenv("PHEE_CLIENT_ID"), ClientSecret: os.Getenv("PHEE_CLIENT_SECRET")}
		log.Printf("mf-sim: settlement through PH-EE (%s)", u)
	} else {
		start, _ := strconv.ParseInt(env("MF_SIM_OPENING_MINOR", "10000000"), 10, 64)
		settle = &mf.Memory{Balances: map[string]int64{}, Opening: start}
		log.Printf("mf-sim: WARNING in-memory ledger (development only)")
	}
	var mandates mf.Mandates
	var issuer mf.Issuer
	if u := os.Getenv("VC_MANDATE_URL"); u != "" {
		vc := mf.VC{URL: strings.TrimSuffix(u, "/"), HTTP: client}
		mandates, issuer = vc, vc
		log.Printf("mf-sim: mandates and credentials through %s", u)
	}
	s := mf.New(settle, mandates, issuer)
	s.RequireIdentity = os.Getenv("MF_REQUIRE_IDENTITY") == "true"
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("mf-sim: listening on %s (simulated schemes, KRA, RTA, NACH, AA)", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}
