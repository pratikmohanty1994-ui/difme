// upi-sim simulates the payer bank's rail for agent-initiated account-to-account mandates (ADR-040 C3, internal/upisim):
// variable recurring payments under limits and a single block debited in parts. Every answer says "simulated": true;
// nothing here is NPCI's behaviour. Under /bills/v1 it also serves the simulated billers whose bills the commerce engine
// pays (ADR-043, internal/billsim).
//
//	TAZAMA_TMS_URL + TAZAMA_ADMIN_URL   rule D05 scores each instruction; without them only an instruction identical to
//	                                    the signed intent settles and everything else waits for the customer
//	TAZAMA_BUDGET                       default 3s; no verdict in time holds the instruction
//	UPI_SIM_OPENING_MINOR               what each simulated account starts with (default 10000000)
//	HTTP_LISTEN                         default :8080
package main

import (
	"log"
	"net/http"
	"os"
	"strconv"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acs"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/billsim"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/upisim"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	opening, err := strconv.ParseInt(env("UPI_SIM_OPENING_MINOR", "10000000"), 10, 64)
	if err != nil {
		log.Fatalf("UPI_SIM_OPENING_MINOR: %v", err)
	}
	budget, err := time.ParseDuration(env("TAZAMA_BUDGET", "3s"))
	if err != nil {
		log.Fatalf("TAZAMA_BUDGET: %v", err)
	}
	var scorer upisim.Scorer = upisim.ExactIntent{}
	if tms, admin := os.Getenv("TAZAMA_TMS_URL"), os.Getenv("TAZAMA_ADMIN_URL"); tms != "" && admin != "" {
		scorer = upisim.D05{Tazama: acs.NewTazama(tms, admin, budget)}
		log.Printf("upi-sim: rule D05 through %s", tms)
	} else {
		log.Printf("upi-sim: no fraud system; only an instruction identical to its intent settles without the customer")
	}
	rail := upisim.New(scorer, opening)
	go func() {
		for range time.Tick(30 * time.Second) {
			rail.Sweep()
		}
	}()
	go func() {
		s := &http.Server{Addr: env("CASHBACK_LISTEN", ":8081"), Handler: rail.CashbackHandler(), ReadHeaderTimeout: 5 * time.Second}
		log.Fatal(s.ListenAndServe())
	}()
	mux := http.NewServeMux()
	mux.Handle("/", rail.Handler())
	mux.Handle("/bills/v1/", billsim.New().Handler())
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: mux, ReadHeaderTimeout: 5 * time.Second}
	log.Printf("upi-sim: listening on %s (simulated rail)", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}
