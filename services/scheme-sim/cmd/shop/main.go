// shop is "DIFME shop", a demo merchant for agentic commerce (ADR-030, internal/shop): UCP checkout, MPP (HTTP 402)
// and a card form, agent requests signed (RFC 9421), charges through Hyperswitch.
//
//	SHOP_PUBLIC_URL          as browsers and agents reach it (default http://shop.difme.local:18312)
//	SHOP_NAME                merchant name agents' mandates name (default "DIFME shop")
//	HYPERSWITCH_URL          the merchant's PSP (default http://hyperswitch.acquirer.svc:8080)
//	HYPERSWITCH_ADMIN_KEY    makes the shop's API key once; HYPERSWITCH_MERCHANT (default difme_marketplace)
//	SHOP_SELLER_KEY          the shop's own key at the acquirer, bound to SHOP_NAME (acquirer.SubMerchantKey): the shop opens
//	                         HYPERSWITCH_MERCHANT with it, and the card network sees its payments under that name. Empty: the
//	                         account must be there already
//	HYPERSWITCH_CONNECTOR    its connector_name (default stripe_test)
//	AGENT_KEY_DIRECTORY      the card network's agent registry (default http://scheme-sim.card-network.svc:8080/.well-known/http-message-signatures-directory)
//	SHOP_REQUIRE_AGENT_SIGNATURE  "false" lets unsigned agents use UCP/MPP (default true)
//	SHOP_HSM_URL             the merchant's security module: MPP credentials arrive encrypted to its key shop-mle (the MPP
//	                         card Server Enabler); without it a key in this process (development only)
//	SHOP_AGENTPAY_URL        the dev.difme.agentpay handler's credential provider, which gets order events (default
//	                         http://agent-psp.agent-psp.svc:8080; "none" sends none)
//	SHOP_CATALOG_FILE        OfferMate's catalogue document (stores, products, offers, issuers): the shop sells the
//	                         products of SHOP_STORE_ID (default difme-shop) and runs its bank offers; without it, shop.Catalog
//	SHOP_THREEDS_URL         the shop's 3-D Secure server: the card form asks the card's bank before it charges; empty: it doesn't
//	SHOP_ACQUIRER_MERCHANT_ID  the shop's id at its acquirer, named in 3-D Secure (default HYPERSWITCH)
//	HTTP_LISTEN              default :8080
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/commerce"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/ntadapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/shop"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

func psp(c *http.Client) *shop.Hyperswitch {
	h := &shop.Hyperswitch{URL: env("HYPERSWITCH_URL", "http://hyperswitch.acquirer.svc:8080"), AdminKey: os.Getenv("HYPERSWITCH_ADMIN_KEY"),
		Merchant: env("HYPERSWITCH_MERCHANT", "difme_marketplace"), HTTP: c}
	if key := os.Getenv("SHOP_SELLER_KEY"); key != "" {
		a := &commerce.Hyperswitch{URL: h.URL, AdminKey: h.AdminKey, Connector: env("HYPERSWITCH_CONNECTOR", "stripe_test"), HTTP: c}
		h.Open = func() error {
			ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
			defer cancel()
			return a.Open(ctx, h.Merchant, env("SHOP_NAME", "DIFME shop"), key, true)
		}
	}
	return h
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	c := &http.Client{Timeout: 30 * time.Second}
	items, offers, coupons := catalogue()
	dir := &webbotauth.Directory{URL: env("AGENT_KEY_DIRECTORY", "http://scheme-sim.card-network.svc:8080/.well-known/http-message-signatures-directory"), HTTP: c}
	s := shop.New(shop.Config{PublicURL: env("SHOP_PUBLIC_URL", "http://shop.difme.local:18312"), Name: env("SHOP_NAME", "DIFME shop"),
		PSP:      psp(c),
		Verifier: &webbotauth.Verifier{Keys: dir.Key}, RequireAgentSignature: os.Getenv("SHOP_REQUIRE_AGENT_SIGNATURE") != "false", MPPKey: mppKey(c),
		AgentPayURL: agentPay(), HTTP: c, ThreeDS: threeDS(c), Items: items, Offers: offers, Coupons: coupons})
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("shop: listening on %s", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}

func threeDS(c *http.Client) *shop.ThreeDS {
	u := os.Getenv("SHOP_THREEDS_URL")
	if u == "" {
		return nil
	}
	return &shop.ThreeDS{URL: u, AcquirerMerchantID: env("SHOP_ACQUIRER_MERCHANT_ID", "HYPERSWITCH"), HTTP: c}
}

// catalogue is SHOP_CATALOG_FILE's items, offers and coupons for SHOP_STORE_ID (none: shop.Catalog, no offers).
func catalogue() ([]shop.Item, []shop.Offer, []shop.Coupon) {
	p := os.Getenv("SHOP_CATALOG_FILE")
	if p == "" {
		return nil, nil, nil
	}
	f, err := os.Open(p)
	if err != nil {
		log.Fatalf("shop: %v", err)
	}
	defer f.Close()
	items, offers, coupons, err := shop.LoadCatalog(f, env("SHOP_STORE_ID", "difme-shop"))
	if err != nil {
		log.Fatalf("shop: %s: %v", p, err)
	}
	log.Printf("shop: %d items, %d bank offers and %d coupons from %s", len(items), len(offers), len(coupons), p)
	return items, offers, coupons
}

// mppKey is the public half of shop-mle from the merchant's security module (it waits up to two minutes for the module).
func mppKey(c *http.Client) *shop.MPPKey {
	u := os.Getenv("SHOP_HSM_URL")
	if u == "" {
		return nil // shop.New makes a key in this process (development only)
	}
	var err error
	for i := 0; i < 24; i++ {
		var k *shop.MPPKey
		if k, err = fetchKey(c, u); err == nil {
			log.Printf("shop: MPP credentials encrypted to shop-mle (%s)", u)
			return k
		}
		time.Sleep(5 * time.Second)
	}
	log.Fatalf("shop: MPP key from %s: %v", u, err)
	return nil
}

func fetchKey(c *http.Client, u string) (*shop.MPPKey, error) {
	r, err := c.Get(u + "/v1/certs/shop-mle")
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out struct{ X5c string }
	if err := json.NewDecoder(r.Body).Decode(&out); err != nil || r.StatusCode != 200 {
		return nil, fmt.Errorf("HTTP %d", r.StatusCode)
	}
	return shop.NewMPPKey("shop-mle", out.X5c, ntadapter.HSMUnwrapAt(u, "/v1/shop/decrypt"))
}

func agentPay() string {
	if u := env("SHOP_AGENTPAY_URL", "http://agent-psp.agent-psp.svc:8080"); u != "none" {
		return u
	}
	return ""
}
