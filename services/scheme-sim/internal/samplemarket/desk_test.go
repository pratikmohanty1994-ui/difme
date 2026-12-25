package samplemarket

import (
	"net/url"
	"strings"
	"testing"
)

func traveller(id string) url.Values {
	return url.Values{"checkout": {id}, "name": {"Asha Rao"}, "phone": {"+919876543210"}, "holder": {"Asha Rao"}, "number": {"4111111111111111"}, "exp": {"12/30"}, "cvc": {"123"}}
}

func TestTheDeskSellsSeatsPlansAndBills(t *testing.T) {
	w := start(t)
	at := "http://juniper-sim.sample-market.svc:8080"
	for q, total := range map[string]string{
		"item=juniper-bus&date=2026-12-12&people=2&account=&amount=":         "₹900",
		"item=juniper-plan&date=&people=&account=9876501234&amount=":         "₹859",
		"item=juniper-power&date=&people=&account=AB-1234567&amount=3456.50": "₹3,456.50",
		"item=juniper-power&date=&people=&account=AB-1234567&amount=3456":    "₹3,456",
	} {
		b := w.get(at + "/checkout?" + q)
		if got := text(t, b, `id="total">([^<]+)<`); got != total {
			t.Fatalf("%s: %s, want %s", q, got, total)
		}
		if strings.Contains(b, "9876501234") || strings.Contains(b, "AB-1234567") {
			t.Fatal("the whole number is on the page")
		}
		id := text(t, b, openID)
		_, done, _ := w.do(w.m.Handler(), "POST", at+"/checkout/pay", traveller(id))
		n := text(t, done, `id="order">(JNP-[^<]+)<`)
		if _, again, _ := w.do(w.m.Handler(), "POST", at+"/checkout/pay", traveller(id)); text(t, again, `id="order">([^<]+)<`) != n {
			t.Fatal("two orders")
		}
		if !strings.Contains(w.get(at+"/orders/"+n), total) {
			t.Fatal("the order")
		}
	}
	for _, q := range []string{"item=juniper-bus&date=2026-12-09&people=1", "item=juniper-bus&date=2026-12-12&people=10", "item=juniper-plan&account=98765", "item=juniper-power&account=AB-1234567",
		"item=juniper-power&account=AB-1234567&amount=5", "item=juniper-power&account=AB-1234567&amount=-50"} {
		if code, _, _ := w.do(w.m.Handler(), "GET", at+"/checkout?"+q, nil); code != 422 {
			t.Errorf("%s: %d", q, code)
		}
	}
	id := text(t, w.get(at+"/checkout?item=juniper-bus&date=2026-12-12&people=1"), openID)
	for _, lacks := range []string{"name", "phone", "number"} {
		f := traveller(id)
		f.Set(lacks, "")
		if _, b, _ := w.do(w.m.Handler(), "POST", at+"/checkout/pay", f); !strings.Contains(b, `id="failed"`) {
			t.Error(lacks, b)
		}
	}
	if code, _, _ := w.do(w.m.Handler(), "POST", "http://maple-sim.sample-market.svc:8080/checkout/pay", traveller(id)); code != 409 {
		t.Error("another store takes the desk's checkout", code)
	}
}
