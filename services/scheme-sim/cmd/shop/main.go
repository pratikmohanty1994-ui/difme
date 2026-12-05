// shop is "DIFME shop", a demo merchant for agentic commerce (ADR-030, internal/shop): UCP checkout, MPP (HTTP 402)
// and a card form, agent requests signed (RFC 9421), charges through Hyperswitch.
//
//	SHOP_PUBLIC_URL          as browsers and agents reach it (default http://shop.difme.local:18312)
//	SHOP_NAME                merchant name agents' mandates name (default "DIFME shop")
//	HYPERSWITCH_URL          the merchant's PSP (default http://hyperswitch.acquirer.svc:8080)
//	HYPERSWITCH_ADMIN_KEY    makes the shop's API key once; HYPERSWITCH_MERCHANT (default difme_marketplace)
//	AGENT_KEY_DIRECTORY      the card network's agent registry (default http://scheme-sim.card-network.svc:8080/.well-known/http-message-signatures-directory)
//	SHOP_REQUIRE_AGENT_SIGNATURE  "false" lets unsigned agents use UCP/MPP (default true)
//	HTTP_LISTEN              default :8080
package main

import (
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/shop"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	c := &http.Client{Timeout: 30 * time.Second}
	dir := &webbotauth.Directory{URL: env("AGENT_KEY_DIRECTORY", "http://scheme-sim.card-network.svc:8080/.well-known/http-message-signatures-directory"), HTTP: c}
	s := shop.New(shop.Config{PublicURL: env("SHOP_PUBLIC_URL", "http://shop.difme.local:18312"), Name: env("SHOP_NAME", "DIFME shop"),
		PSP:      &shop.Hyperswitch{URL: env("HYPERSWITCH_URL", "http://hyperswitch.acquirer.svc:8080"), AdminKey: os.Getenv("HYPERSWITCH_ADMIN_KEY"), Merchant: env("HYPERSWITCH_MERCHANT", "difme_marketplace"), HTTP: c},
		Verifier: &webbotauth.Verifier{Keys: dir.Key}, RequireAgentSignature: os.Getenv("SHOP_REQUIRE_AGENT_SIGNATURE") != "false"})
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("shop: listening on %s", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}
