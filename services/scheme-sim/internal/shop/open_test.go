package shop

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
)

// The shop opens its own merchant account before its first charge, tries again after a failure, and only once after that.
func TestTheShopOpensItsOwnAccountFirst(t *testing.T) {
	opened, charged := 0, 0
	hs := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/payments" {
			charged++
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"api_key": "k", "status": "succeeded", "payment_id": "p"})
	}))
	defer hs.Close()
	h := &Hyperswitch{URL: hs.URL, AdminKey: "a", Merchant: "difme_shop", HTTP: hs.Client(), Open: func() error {
		if opened++; opened == 1 {
			return errors.New("PSP down")
		}
		return nil
	}}
	pay := func() error {
		_, err := h.ChargeCard(100, "INR", "4375510000000001", "12", "30", "123", "A", "t")
		return err
	}
	if pay() == nil || charged != 0 {
		t.Fatalf("charged %d without an account", charged)
	}
	if err := errors.Join(pay(), pay()); err != nil || opened != 2 || charged != 2 {
		t.Fatalf("%v, opened %d, charged %d", err, opened, charged)
	}
}
