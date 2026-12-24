// aa-sim simulates an account aggregator and a bank that provides account data (ADR-040 C2, internal/aasim). Their keys
// are in the security module.
//
//	ENCLAVE_URL    the confidential runtime (aa-confidential-svc)
//	ENCLAVE_ID     its name in receipts and signed requests
//	HSM_URL        the security module with the ES256 keys aa-sim and bank-sim
//	HTTP_LISTEN    default :8080
package main

import (
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/aasim"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	client := &http.Client{Timeout: 15 * time.Second}
	key := func(label string) aasim.Signer {
		return aasim.HSMSigner{URL: env("HSM_URL", "http://hsm-openfinance.open-finance.svc:8700"), Label: label, HTTP: client}
	}
	sim := &aasim.Sim{Enclave: env("ENCLAVE_URL", "http://aa-confidential-svc.open-finance.svc:8098"), Audience: env("ENCLAVE_ID", "https://aa-enclave.difme.local"),
		AA: key(aasim.Aggregator), FIP: key(aasim.Bank), HTTP: client, Now: time.Now}
	go func() {
		for {
			err := sim.Register()
			if err == nil {
				log.Printf("aa-sim: registered at the enclave")
				return
			}
			log.Printf("aa-sim: not registered yet: %v", err)
			time.Sleep(10 * time.Second)
		}
	}()
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: sim.Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("aa-sim: listening on %s (simulated account aggregator and bank)", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}
