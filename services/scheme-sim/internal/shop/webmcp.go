package shop

import (
	_ "embed"
	"net/http"
	"net/url"
	"strings"
)

// webMCP registers the checkout page's tools with the browser (WebMCP): find products, view the checkout, fill in the
// delivery address. None pays.
//
//go:embed webmcp.js
var webMCP []byte

const maxFound = 20

func webMCPScript(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("content-type", "text/javascript; charset=utf-8")
	w.Header().Set("x-content-type-options", "nosniff")
	_, _ = w.Write(webMCP)
}

// checkoutHeaders: the page runs the shop's own script only, talks to the shop only, and is never framed, so no other
// site's page can offer its tools.
func checkoutHeaders(w http.ResponseWriter) {
	w.Header().Set("content-type", "text/html; charset=utf-8")
	w.Header().Set("content-security-policy",
		"default-src 'none'; script-src 'self'; connect-src 'self'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
}

// products answers GET /products?q=: the items with every word of q in their title or category, and where to buy each.
func (s *Shop) products(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query().Get("q")
	if len(q) > 800 {
		writeJSON(w, 400, map[string]string{"error": "q is too long"})
		return
	}
	words := strings.Fields(strings.ToLower(q))
	found := []any{}
next:
	for _, it := range s.items() {
		text := strings.ToLower(it.Title + " " + it.Category)
		for _, x := range words {
			if !strings.Contains(text, x) {
				continue next
			}
		}
		if found = append(found, map[string]string{"id": it.ID, "title": it.Title, "price": money(it.Price), "delivery": money(it.Delivery), "currency": "INR",
			"checkout_url": strings.TrimSuffix(s.cfg.PublicURL, "/") + "/checkout?item=" + url.QueryEscape(it.ID)}); len(found) == maxFound {
			break
		}
	}
	writeJSON(w, 200, map[string]any{"products": found})
}
