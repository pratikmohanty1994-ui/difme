// commerce-engine is the agentic commerce engine (ADR-043, internal/commerce): many sellers, one basket, one customer
// approval, an MCP server for agents, card payments through Hyperswitch.
//
//	DATABASE_URL             PostgreSQL protocol (tables are created at start)
//	HYPERSWITCH_URL          default http://hyperswitch.acquirer.svc:8080
//	HYPERSWITCH_ADMIN_KEY    makes sellers' merchant accounts and this process's API keys
//	ACQUIRER_API_KEY         the connector credential at the acquirer; HYPERSWITCH_CONNECTOR its connector_name
//	A2A_RAIL_URL             the account-to-account rail (upi-sim, simulated); "" offers cards only
//	BILLERS_URL              the simulated billers (upi-sim serves them too); "" offers no bills. Needs A2A_RAIL_URL
//	ASSISTANT_GATEWAY_URL    the open-finance gateway, where customers sign in for assistants that cannot sign requests; ""
//	                         takes signed requests only. ASSISTANT_ISSUER its address for them, MCP_RESOURCE this /mcp's
//	HSM_URL                  security module whose key ace-address seals delivery addresses
//	AGENT_KEY_DIRECTORY      the registered agents' public keys
//	MCP_ORIGINS              web origins allowed to call /mcp from a browser, comma separated
//	HTTP_LISTEN, ADMIN_LISTEN  defaults :8080 and :8081 (operators; no route leads there)
package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acs"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/commerce"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func must(k string) string {
	v := os.Getenv(k)
	if v == "" {
		log.Fatalf("commerce-engine: %s is required", k)
	}
	return v
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	c := &http.Client{Timeout: 30 * time.Second}
	cfg := commerce.Config{DatabaseURL: must("DATABASE_URL"), Sealer: acs.HSMSealer{URL: must("HSM_URL"), Key: "ace-address"},
		PSP: &commerce.Hyperswitch{URL: env("HYPERSWITCH_URL", "http://hyperswitch.acquirer.svc:8080"), AdminKey: must("HYPERSWITCH_ADMIN_KEY"),
			AcquirerKey: must("ACQUIRER_API_KEY"), Connector: must("HYPERSWITCH_CONNECTOR"), HTTP: c}}
	if u := os.Getenv("A2A_RAIL_URL"); u != "" {
		cfg.Rail = &commerce.A2A{URL: u, HTTP: c}
	}
	if u := os.Getenv("BILLERS_URL"); u != "" {
		cfg.Bills = &commerce.SimulatedBillers{URL: u, HTTP: c}
	}
	var in commerce.SignIn
	if u := os.Getenv("ASSISTANT_GATEWAY_URL"); u != "" {
		if cfg.Rail == nil {
			log.Fatal("commerce-engine: ASSISTANT_GATEWAY_URL needs A2A_RAIL_URL")
		}
		cfg.Assistants = &commerce.AssistantGateway{URL: u, HTTP: c}
		in = commerce.SignIn{Resource: must("MCP_RESOURCE"), Issuer: must("ASSISTANT_ISSUER")}
	}
	e, err := commerce.New(ctx, cfg)
	if err != nil {
		log.Fatalf("commerce-engine: %v", err)
	}
	defer e.Close()
	go func() {
		for t := time.NewTicker(15 * time.Second); ; {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				e.Sweep(ctx)
			}
		}
	}()
	dir := &webbotauth.Directory{URL: env("AGENT_KEY_DIRECTORY", "http://scheme-sim.card-network.svc:8080/.well-known/http-message-signatures-directory"), HTTP: c}
	pub := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: e.Handler(&webbotauth.Verifier{Keys: dir.Key}, strings.FieldsFunc(os.Getenv("MCP_ORIGINS"), func(r rune) bool { return r == ',' }), in), ReadHeaderTimeout: 5 * time.Second}
	adm := &http.Server{Addr: env("ADMIN_LISTEN", ":8081"), Handler: e.Admin(), ReadHeaderTimeout: 5 * time.Second}
	for _, s := range []*http.Server{pub, adm} {
		go func() {
			if err := s.ListenAndServe(); err != http.ErrServerClosed {
				log.Fatalf("commerce-engine: %v", err)
			}
		}()
	}
	log.Printf("commerce-engine: listening on %s", pub.Addr)
	<-ctx.Done()
	end, cancel := context.WithTimeout(context.Background(), 40*time.Second) // a basket being placed gets to its end
	defer cancel()
	_, _ = pub.Shutdown(end), adm.Shutdown(end)
}
