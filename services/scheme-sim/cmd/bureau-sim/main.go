// bureau-sim simulates the issuer's card bureau (ADR-024, internal/bureau): it takes personalisation files from
// card-issuer, checks them, and reports each card made and posted. No real card is made or sent.
//
//	ISSUER_URL      card-issuer
//	ISSUER_HSM_URL  the issuer's security module: the transport key (perso-kek), for the bureau's module only
//	HSM_URL         the bureau's own security module
//	BUREAU_POLL     how often it asks for work and reports, default 30s
//	BUREAU_MAKE, BUREAU_POST   how long a card takes to be made, then posted, default 10s each
//	BUREAU_BATCH    cards per file, default 20
//	HTTP_LISTEN     default :8080 (POST /v1/returns: a posted card comes back)
package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"strconv"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/bureau"
)

func need(k string) string {
	v := os.Getenv(k)
	if v == "" {
		log.Fatalf("bureau-sim: %s is required", k)
	}
	return v
}

func duration(k string, d time.Duration) time.Duration {
	v := os.Getenv(k)
	if v == "" {
		return d
	}
	x, err := time.ParseDuration(v)
	if err != nil || x <= 0 {
		log.Fatalf("bureau-sim: %s: a duration like 30s", k)
	}
	return x
}

func main() {
	b := bureau.New(need("ISSUER_URL"), need("ISSUER_HSM_URL"), need("HSM_URL"))
	b.Make, b.Post = duration("BUREAU_MAKE", b.Make), duration("BUREAU_POST", b.Post)
	if v := os.Getenv("BUREAU_BATCH"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > 500 {
			log.Fatal("bureau-sim: BUREAU_BATCH: 1 to 500")
		}
		b.Batch = n
	}
	poll := duration("BUREAU_POLL", 30*time.Second)
	go func() {
		last := ""
		for ; ; time.Sleep(poll) {
			now := ""
			if err := b.Pass(context.Background()); err != nil {
				now = err.Error()
			}
			if now != last { // an outage is logged once, and its end
				log.Printf("bureau-sim: %s", map[bool]string{true: "working again", false: now}[now == ""])
				last = now
			}
		}
	}()
	addr := os.Getenv("HTTP_LISTEN")
	if addr == "" {
		addr = ":8080"
	}
	log.Printf("bureau-sim on %s (simulated: no card is made)", addr)
	log.Fatal((&http.Server{Addr: addr, Handler: b.Handler(), ReadHeaderTimeout: 5 * time.Second}).ListenAndServe())
}
