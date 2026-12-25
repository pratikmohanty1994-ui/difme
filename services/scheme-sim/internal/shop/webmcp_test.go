package shop

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// What a browser's agent gets from the page: the shop's own script, a product search, and no way to pay. The script
// itself runs in a browser in ci/browser/shop-tools.mjs.
func TestThePageOffersToolsThatDoNotPay(t *testing.T) {
	srv := httptest.NewServer(New(Config{PublicURL: "http://shop.test/", Items: []Item{
		{ID: "a&b", Title: "Trail Shoes", Price: 12500, Category: "footwear", Delivery: 4000}, {ID: "s", Title: "Socks", Price: 4000, Category: "footwear"}}}).Handler())
	defer srv.Close()
	get := func(p string) (*http.Response, string) {
		t.Helper()
		r, err := http.Get(srv.URL + p)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		b, _ := io.ReadAll(r.Body)
		return r, string(b)
	}
	r, page := get("/checkout?item=s")
	if csp := r.Header.Get("content-security-policy"); !strings.Contains(page, `<script src="/webmcp.js" defer></script>`) || !strings.Contains(csp, "script-src 'self';") || !strings.Contains(csp, "frame-ancestors 'none'") {
		t.Errorf("page: CSP %q\n%s", csp, page)
	}
	if r, js := get("/webmcp.js"); r.StatusCode != 200 || !strings.HasPrefix(r.Header.Get("content-type"), "text/javascript") || js != string(webMCP) {
		t.Errorf("script: %d %s", r.StatusCode, r.Header.Get("content-type"))
	}
	for _, never := range []string{"cvc", "exp_month", ".submit(", "requestSubmit", "/checkout/pay", ".click("} {
		if strings.Contains(string(webMCP), never) {
			t.Errorf("the page's tools touch the payment: %s", never)
		}
	}
	find := func(q string) (l []map[string]string) {
		_, b := get("/products?q=" + q)
		var o struct{ Products []map[string]string }
		if err := json.Unmarshal([]byte(b), &o); err != nil || o.Products == nil {
			t.Fatalf("%q: %v %s", q, err, b)
		}
		return o.Products
	}
	if l := find("FOOTWEAR+trail"); len(l) != 1 || l[0]["checkout_url"] != "http://shop.test/checkout?item=a%26b" || l[0]["delivery"] != money(4000) {
		t.Errorf("found %v", l)
	}
	if len(find("")) != 2 || len(find("hat")) != 0 {
		t.Error("an empty search lists the products, and one that matches nothing answers an empty list")
	}
	if r, _ := get("/products?q=" + strings.Repeat("x", 801)); r.StatusCode != 400 {
		t.Errorf("long search: %d", r.StatusCode)
	}
}
