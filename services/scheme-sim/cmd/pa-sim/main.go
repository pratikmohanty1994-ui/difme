// pa-sim simulates the licensed payment aggregator that keeps the exchange's escrow (ADR-042, internal/pasim). Every
// answer says "simulated": true.
//
//	HTTP_LISTEN  default :8080
//	BOOKS        the file the books are kept in; empty: in memory
package main

import (
	"cmp"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/pasim"
)

func main() {
	sim, err := pasim.Open(os.Getenv("BOOKS"))
	if err != nil {
		log.Fatal("pa-sim: ", err)
	}
	srv := &http.Server{Addr: cmp.Or(os.Getenv("HTTP_LISTEN"), ":8080"), Handler: sim.Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("pa-sim: listening on %s (simulated)", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}
