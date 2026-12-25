package commerce

import (
	"context"
	"net/http/httptest"
	"reflect"
	"testing"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acquirer"
)

// A seller's connector carries the seller's own acquirer key, never the platform's; opening it again changes nothing.
func TestAMerchantAccountPaysUnderItsOwnKey(t *testing.T) {
	f := newPSP()
	srv := httptest.NewServer(f)
	defer srv.Close()
	ctx := context.Background()
	kinds := func(m string) (l []string) {
		for _, x := range f.opened[m]["payment_methods_enabled"].([]any) {
			l = append(l, x.(map[string]any)["payment_method"].(string))
		}
		return l
	}
	key := func(m string) any { return f.opened[m]["connector_account_details"].(map[string]any)["api_key"] }

	h := &Hyperswitch{URL: srv.URL, AdminKey: "a", AcquirerKey: "platform", Connector: "stripe_test"}
	if err := h.Onboard(ctx, "ace_shoes", "Shoes"); err != nil {
		t.Fatal(err)
	}
	if key("ace_shoes") != acquirer.SubMerchantKey("platform", "Shoes") || !reflect.DeepEqual(kinds("ace_shoes"), []string{"network_token"}) {
		t.Errorf("a seller of the engine: %v", f.opened["ace_shoes"])
	}

	shop := &Hyperswitch{URL: srv.URL, AdminKey: "a", Connector: "stripe_test"} // it does not hold the platform's key
	for _, k := range []string{"the-shops-key", "another-key"} {                // the second finds the account as it is
		if err := shop.Open(ctx, "difme_shop", "DIFME shop", k, true); err != nil {
			t.Fatal(err)
		}
		if key("difme_shop") != "the-shops-key" || !reflect.DeepEqual(kinds("difme_shop"), []string{"network_token", "card"}) {
			t.Errorf("the shop: %v", f.opened["difme_shop"])
		}
	}
}
