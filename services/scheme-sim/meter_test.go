package schemesim_test

import (
	"net"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/adapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/meter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/server"
)

// The network counts its ISO 8583 answers: approvals and declines are answers, an issuer that is away is a failure, and
// the adapter's echo tests are neither.
func TestISOAnswersAreCounted(t *testing.T) {
	n := scheme.New()
	expiry := time.Now().AddDate(2, 0, 0).Format("0601")
	if err := n.PutCard(scheme.Card{PAN: "4375510000000001", Expiry: expiry, LimitMinor: 1000}); err != nil {
		t.Fatal(err)
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	m := &meter.Meter{}
	go func() { _ = server.ServeISO(l, n, m) }()
	c := adapter.NewClient(l.Addr().String(), 3*time.Second)
	pay := func(amount int64) string {
		t.Helper()
		r, err := c.Authorise(adapter.AuthRequest{PAN: "4375510000000001", Expiry: expiry, AmountMinor: amount, Currency: "356"})
		if err != nil {
			t.Fatal(err)
		}
		return r.ResponseCode
	}
	if err := c.Echo(); err != nil {
		t.Fatal(err)
	}
	ok, over := pay(400), pay(5000)
	n.SetIssuerDown("437551", true)
	if away := pay(400); ok != "00" || over != "51" || away != "91" {
		t.Fatalf("%s %s %s", ok, over, away)
	}
	w := httptest.NewRecorder()
	m.ServeHTTP(w, httptest.NewRequest("GET", "/metrics", nil))
	for _, line := range []string{
		`difme_requests_total{listener="iso8583",code="00",failed="false"} 1`,
		`difme_requests_total{listener="iso8583",code="51",failed="false"} 1`,
		`difme_requests_total{listener="iso8583",code="91",failed="true"} 1`,
		`difme_request_duration_seconds_count{listener="iso8583"} 3`,
	} {
		if !strings.Contains(w.Body.String(), line+"\n") {
			t.Errorf("missing %s in\n%s", line, w.Body)
		}
	}
}
