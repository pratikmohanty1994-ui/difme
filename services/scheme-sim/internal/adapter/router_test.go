package adapter_test

import (
	"net"
	"strings"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/adapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/server"
)

func isoNetwork(t *testing.T, card string) (*scheme.Network, string, func()) {
	t.Helper()
	n := scheme.New()
	if err := n.PutCard(scheme.Card{PAN: card, Expiry: "3012", LimitMinor: 100_000}); err != nil {
		t.Fatal(err)
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go server.ServeISO(l, n, nil)
	t.Cleanup(func() { l.Close() })
	return n, l.Addr().String(), func() { l.Close() }
}

func TestRouterReversesWhereItWasApproved(t *testing.T) {
	const cardA, cardB = "4375510000000007", "9356900000000002"
	a, addrA, _ := isoNetwork(t, cardA)
	b, addrB, _ := isoNetwork(t, cardB)
	dial := func(addr string) *adapter.Client { return adapter.NewClient(addr, 2*time.Second) }
	router := func(addrA, addrB string) *adapter.Router {
		others, err := adapter.ParseRoutes(" b="+addrB+"=935690,935698 ;", dial)
		if err != nil || len(others) != 1 || len(others[0].Prefixes) != 2 {
			t.Fatalf("%v %+v", err, others)
		}
		return &adapter.Router{Default: dial(addrA), Others: others}
	}
	r := router(addrA, addrB)
	pay := func(pan string) string {
		t.Helper()
		res, err := r.Authorise(adapter.AuthRequest{PAN: pan, Expiry: "3012", AmountMinor: 5000, Capture: true})
		if err != nil || !res.Approved {
			t.Fatalf("%v %+v", err, res)
		}
		return res.RRN
	}
	owed := func(n *scheme.Network, pan string) int64 { c, _ := n.Card(pan); return c.OutstandingMinor }
	atA, atB, again := pay(cardA), pay(cardB), pay(cardB)
	if owed(a, cardA) != 5000 || owed(b, cardB) != 10_000 {
		t.Fatalf("owed %d, %d", owed(a, cardA), owed(b, cardB))
	}
	fresh := router(addrA, addrB) // restarted: it remembers nothing
	for _, x := range []struct {
		r   *adapter.Router
		rrn string
	}{{r, atB}, {r, atA}, {fresh, again}} {
		if res, err := x.r.Reverse(x.rrn, 5000); err != nil || !res.Approved {
			t.Errorf("reverse: %v %+v", err, res)
		}
	}
	if owed(a, cardA) != 0 || owed(b, cardB) != 0 {
		t.Errorf("not released: %d, %d", owed(a, cardA), owed(b, cardB))
	}
	if res, err := fresh.Reverse("000000000000", 5000); err != nil || res.ResponseCode != "25" {
		t.Errorf("unknown everywhere: %v %+v", err, res)
	}
	if res, err := r.Authorise(adapter.AuthRequest{PAN: cardB, Expiry: "3012", AmountMinor: 100, PINBlock: "0412AC89ABCDEF67"}); err != nil || res.ResponseCode != "57" {
		t.Errorf("a PIN for the other network: %v %+v", err, res)
	}
	for _, bad := range []string{"b", "b=x", "b==935690", "b=h:1=9356", "b=h:1=93569x", "=h:1=935690"} {
		if _, err := adapter.ParseRoutes(bad, dial); err == nil {
			t.Errorf("%q taken", bad)
		}
	}
}

func TestRouterWithOneNetworkDown(t *testing.T) {
	const cardA, cardB = "4375510000000007", "9356900000000002"
	_, addrA, _ := isoNetwork(t, cardA)
	_, addrB, stopB := isoNetwork(t, cardB)
	stopB()
	dial := func(addr string) *adapter.Client { return adapter.NewClient(addr, 2*time.Second) }
	others, _ := adapter.ParseRoutes("b="+addrB+"=935690", dial)
	r := &adapter.Router{Default: dial(addrA), Others: others}
	if err := r.Echo(); err != nil {
		t.Errorf("not ready with one network up: %v", err)
	}
	if res, err := r.Authorise(adapter.AuthRequest{PAN: cardA, Expiry: "3012", AmountMinor: 100}); err != nil || !res.Approved {
		t.Errorf("the other network's card: %v %+v", err, res)
	}
	if _, err := r.Authorise(adapter.AuthRequest{PAN: cardB, Expiry: "3012", AmountMinor: 100}); err == nil {
		t.Error("the down network's card was answered")
	}
	// it might be the one that knows the RRN, so "unknown" would be a guess
	if _, err := r.Reverse("000000000000", 100); err == nil {
		t.Error("an RRN nobody up knows was answered while a network is down")
	}
	r.Default = dial(addrB)
	if err := r.Echo(); err == nil || strings.Count(err.Error(), "network") < 2 {
		t.Errorf("ready with every network down: %v", err)
	}
}
