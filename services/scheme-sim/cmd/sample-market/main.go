// sample-market simulates what OfferMate meets outside DIFME (internal/samplemarket): sample stores with different checkouts
// and product feeds, sample banks' offer pages, and an affiliate network with signed postbacks. Everything is made up and
// says so; no money moves. It runs only where the profile offermate-sim is on.
//
//	SAMPLE_DOMAIN          the hosts' domain as shoppers reach them (default difme.local: maple-sim.difme.local, …)
//	SAMPLE_INTERNAL        the same hosts inside the cluster (default sample-market.svc:8080)
//	SAMPLE_PRICE_EVERY     how long a price stands (default 1h)
//	SAMPLE_CONFIRM_AFTER   how long after a purchase the network confirms it, unless it is returned (default 168h)
//	POSTBACK_URL           where the network reports orders; empty: reports are only kept
//	POSTBACK_KEY           the network's signing key at OfferMate (an API secret, made for the installation)
//	HTTP_LISTEN            default :8080; CONTROL_LISTEN default :8081 (never in a Service)
package main

import (
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/samplemarket"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func duration(k, d string) time.Duration {
	v, err := time.ParseDuration(env(k, d))
	if err != nil || v < time.Second {
		log.Fatalf("%s: a duration of at least 1s", k)
	}
	return v
}

func main() {
	m := samplemarket.New(samplemarket.Config{Domain: env("SAMPLE_DOMAIN", "difme.local"), Internal: env("SAMPLE_INTERNAL", "sample-market.svc:8080"),
		PriceEvery: duration("SAMPLE_PRICE_EVERY", "1h"), Network: samplemarket.NetworkConfig{PostbackURL: os.Getenv("POSTBACK_URL"), Key: os.Getenv("POSTBACK_KEY"),
			ConfirmAfter: duration("SAMPLE_CONFIRM_AFTER", "168h")}})
	if os.Getenv("POSTBACK_URL") != "" && os.Getenv("POSTBACK_KEY") == "" {
		log.Fatal("POSTBACK_URL needs POSTBACK_KEY: OfferMate takes no unsigned report")
	}
	go m.Network.Run()
	go serve(env("CONTROL_LISTEN", ":8081"), m.Control())
	log.Print("sample-market: simulated stores, banks and affiliate network")
	serve(env("HTTP_LISTEN", ":8080"), m.Handler())
}

func serve(addr string, h http.Handler) {
	s := &http.Server{Addr: addr, Handler: h, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 20 * time.Second, WriteTimeout: 20 * time.Second, IdleTimeout: time.Minute}
	log.Fatal(s.ListenAndServe())
}
