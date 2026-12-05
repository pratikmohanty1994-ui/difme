// iso-adapter: JSON over HTTP (:8080) in, ISO 8583 to the card network (NETWORK_ADDR, default the scheme simulator) out.
// It also serves the acquirer for the PSP simulator under /dummy-connector (Hyperswitch's test-processor contract);
// ACQUIRER_API_KEY, when set, is the connector key Hyperswitch must send (Authorization header).
package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acquirer"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/adapter"
)

func main() {
	addr := os.Getenv("NETWORK_ADDR")
	if addr == "" {
		addr = "scheme-sim.rails.svc:8583"
	}
	listen := os.Getenv("HTTP_LISTEN")
	if listen == "" {
		listen = ":8080"
	}
	c := adapter.NewClient(addr, 5*time.Second)
	if u := os.Getenv("ACQUIRER_HSM_URL"); u != "" { // terminal DUKPT PIN and P2PE (ADR-026)
		c.Terminal = adapter.NewTerminal(u, os.Getenv("ACQUIRER_ZPK"), os.Getenv("ACQUIRER_BDK"))
		if n := os.Getenv("NETWORK_HSM_URL"); n != "" { // the zone PIN key, from the network's module to the acquirer's
			go func() {
				for i := 0; i < 60; i++ {
					kcv, err := c.Terminal.ImportZPK(context.Background(), n)
					if err == nil {
						log.Printf("iso-adapter: zone PIN key imported into the acquirer module, KCV %s", kcv)
						return
					}
					log.Printf("iso-adapter: zone PIN key: %v", err)
					time.Sleep(10 * time.Second)
				}
			}()
		}
	}
	mux := http.NewServeMux()
	mux.Handle("/dummy-connector/", acquirer.New(c, os.Getenv("ACQUIRER_API_KEY")).Handler("/dummy-connector"))
	mux.Handle("/", adapter.HTTP(c))
	// ReadTimeout: a client that stalls its body fails instead of holding a handler (cluster runs 36-38: Hyperswitch's
	// connector calls timed out at 30 s while direct calls answered in milliseconds).
	srv := &http.Server{Addr: listen, Handler: logRequests(mux), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second,
		WriteTimeout: 30 * time.Second}
	log.Printf("iso-adapter: HTTP on %s, network %s", listen, addr)
	log.Fatal(srv.ListenAndServe())
}

// logRequests logs each acquirer request on arrival and on completion (method, path, body length, transfer encoding,
// status, duration); health checks are not logged. No body or header values: card data never reaches the log.
func logRequests(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/healthz" {
			h.ServeHTTP(w, r)
			return
		}
		start := time.Now()
		log.Printf("iso-adapter: <- %s %s len=%d te=%v proto=%s", r.Method, r.URL.Path, r.ContentLength, r.TransferEncoding, r.Proto)
		sw := &statusWriter{ResponseWriter: w, status: 200}
		h.ServeHTTP(sw, r)
		log.Printf("iso-adapter: -> %s %s %d in %s", r.Method, r.URL.Path, sw.status, time.Since(start).Round(time.Millisecond))
	})
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (s *statusWriter) WriteHeader(code int) { s.status = code; s.ResponseWriter.WriteHeader(code) }
