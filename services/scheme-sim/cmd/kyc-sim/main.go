// kyc-sim simulates the outside parties an account opening asks (ADR-035, internal/kycsim): PAN verification, the phone
// network's word on which SIM sent a message, and the central KYC registry. Every answer says "simulated": true.
//
//	HTTP_LISTEN  default :8080
package main

import (
	"cmp"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/kycsim"
)

func main() {
	srv := &http.Server{Addr: cmp.Or(os.Getenv("HTTP_LISTEN"), ":8080"), Handler: kycsim.New().Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("kyc-sim: listening on %s (simulated)", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}
