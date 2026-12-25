// threeds-server is DIFME's 3DS Server (ADR-027, internal/threedsserver): the merchant side of EMV 3DS.
//
//	THREEDS_DS_URL       directory server AReq endpoint (default http://ds.card-network.svc:8091/3ds/areq)
//	THREEDS_OTHER_DS     other networks' directory servers and their card and token ranges: "name=url=prefix,prefix;…"
//	THREEDS_SELF_URL     this server as the DS reaches it (default http://threeds-server.acquirer.svc:8080)
//	THREEDS_PUBLIC_URL   this server as browsers reach it (default http://3ds.difme.local:18311)
//	HTTP_LISTEN          default :8080
package main

import (
	"log"
	"net/http"
	"os"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/threedsserver"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	others, err := threedsserver.ParseDirectories(os.Getenv("THREEDS_OTHER_DS"))
	if err != nil {
		log.Fatalf("THREEDS_OTHER_DS: %v", err)
	}
	s := threedsserver.New(threedsserver.Config{DSURL: env("THREEDS_DS_URL", "http://ds.card-network.svc:8091/3ds/areq"), Others: others,
		SelfURL: env("THREEDS_SELF_URL", "http://threeds-server.acquirer.svc:8080"), PublicURL: env("THREEDS_PUBLIC_URL", "http://3ds.difme.local:18311")})
	srv := &http.Server{Addr: env("HTTP_LISTEN", ":8080"), Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second}
	log.Printf("threeds-server: listening on %s", srv.Addr)
	log.Fatal(srv.ListenAndServe())
}
