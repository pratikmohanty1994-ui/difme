// partner-agent is the buying partners' agents hosted inside DIFME (closed loop; internal/partneragent, ADR-031): one
// agent identity per partner at the agent PSP, its key sealed by the security module.
//
//	AGENT_PSP_URL         the agent PSP, e.g. http://agent-psp.agent-psp.svc:8080
//	HSM_URL               the security module (key partner-agent-vault); without it: an in-process vault, development only
//	PARTNER_APP_TOKEN     guards the partner-app calls (mandate requests); stands in for the investor app's session
//	DATABASE_URL          PostgreSQL protocol: the partners' agents (keys sealed), table created at start; without it they
//	                      are forgotten at a restart, development only
//	HTTP_LISTEN           default :8080
package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/partneragent"
)

func main() {
	var v partneragent.Vault
	if u := os.Getenv("HSM_URL"); u != "" {
		v = partneragent.NewHSMVault(u)
		log.Printf("partner-agent: agent keys sealed by the security module (%s)", u)
	} else {
		v = partneragent.NewLocalVault()
		log.Printf("partner-agent: WARNING in-process vault (development only)")
	}
	psp := os.Getenv("AGENT_PSP_URL")
	if psp == "" {
		psp = "http://agent-psp.agent-psp.svc:8080"
	}
	addr := os.Getenv("HTTP_LISTEN")
	if addr == "" {
		addr = ":8080"
	}
	reg := partneragent.NewMemoryRegistry()
	if u := os.Getenv("DATABASE_URL"); u != "" {
		db, err := partneragent.NewPostgresRegistry(context.Background(), u)
		if err != nil {
			log.Fatalf("DATABASE_URL: %v", err)
		}
		defer db.Close()
		reg = db
	} else {
		log.Printf("partner-agent: WARNING agents kept in memory (development only)")
	}
	s := partneragent.New(psp, v, reg)
	srv := &http.Server{Addr: addr, Handler: s.Handler(os.Getenv("PARTNER_APP_TOKEN")), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("partner-agent: listening on %s (agent PSP %s)", addr, psp)
	log.Fatal(srv.ListenAndServe())
}
