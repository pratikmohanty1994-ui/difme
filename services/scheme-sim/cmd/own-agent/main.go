// own-agent simulates a buying partner that runs its own agent outside DIFME (ADR-030 6b, ADR-031): it takes the
// exchange's signed purchase orders and signs its answers. It pays no shop. Its key is made at start and kept in memory.
//
//	PUBLIC_URL    the address the partner registers at the exchange, e.g. http://own-agent.partner-agent.svc:8080
//	HTTP_LISTEN   default :8080, the exchange's orders
//	ADMIN_LISTEN  default :8081, the partner's own side
package main

import (
	"cmp"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/purchaseorder"
)

func main() {
	url := os.Getenv("PUBLIC_URL")
	if url == "" {
		log.Fatal("PUBLIC_URL is required")
	}
	a := purchaseorder.NewAgent(url)
	serve := func(addr string, h http.Handler) error {
		return (&http.Server{Addr: addr, Handler: h, ReadHeaderTimeout: 5 * time.Second}).ListenAndServe()
	}
	go func() { log.Fatal(serve(cmp.Or(os.Getenv("ADMIN_LISTEN"), ":8081"), a.Admin())) }()
	log.Printf("own-agent: a simulated partner's own agent at %s", url)
	log.Fatal(serve(cmp.Or(os.Getenv("HTTP_LISTEN"), ":8080"), a.Orders()))
}
