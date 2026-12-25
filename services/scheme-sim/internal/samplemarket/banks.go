package samplemarket

import (
	"fmt"
	"net/http"
	"strings"
)

type offerView struct {
	Path, Store, Title, Words, Until string
}

func (m *Market) views(b *bank) []offerView {
	var out []offerView
	for i, o := range m.offersOf(b) {
		s := m.storeOf(o.Store)
		out = append(out, offerView{Path: fmt.Sprintf("/offers/%s-%d", strings.ToLower(strings.ReplaceAll(s.Name, " ", "-")), i+1), Store: s.Name,
			Title: fmt.Sprintf("%d%% off at %s", o.Pct, s.Name), Until: m.day(o.Days),
			Words: fmt.Sprintf("Get %d%% instant discount up to %s on orders of %s and above, with any %s card.", o.Pct, rupees(o.CapMinor), rupees(o.MinOrderMinor), b.Name)})
	}
	return out
}

var (
	bankIndex = page(`{{define "body"}}<h1>{{.Title}}: card offers</h1><ul>{{range .Offers}}<li><a href="{{.Path}}">{{.Title}}</a></li>{{end}}</ul>{{end}}`)
	bankOne   = page(`{{define "body"}}<h1>{{.Offer.Title}}</h1><h2>About the offer</h2><p>{{.Offer.Words}}</p><h2>Offer ends</h2><p>Valid till {{.Offer.Until}}</p>
<h2>Terms &amp; conditions</h2><p>One use for each card and month.</p>{{end}}`)
	bankPlain = page(`{{define "body"}}<h1>{{.Title}}</h1><h2>Shopping offers</h2>{{range .Offers}}<h3>{{.Store}}</h3><p>{{.Words}}</p><p>Valid till {{.Until}}</p>{{end}}{{end}}`)
)

func (m *Market) bankSite(b *bank) http.Handler {
	mux := http.NewServeMux()
	if b.Shape == "refuses" {
		robots(mux, "User-agent: *\nDisallow: /\n")
	} else {
		robots(mux, "User-agent: *\nDisallow: /account\n")
	}
	mux.HandleFunc("GET /offers", func(w http.ResponseWriter, _ *http.Request) {
		t := bankPlain
		if b.Shape == "linked" {
			t = bankIndex
		}
		render(w, 200, t, map[string]any{"Title": b.Name, "Offers": m.views(b)})
	})
	if b.Shape == "linked" {
		mux.HandleFunc("GET /offers/{offer}", func(w http.ResponseWriter, r *http.Request) {
			for _, o := range m.views(b) {
				if o.Path == r.URL.Path {
					render(w, 200, bankOne, map[string]any{"Title": b.Name, "Offer": o})
					return
				}
			}
			http.NotFound(w, r)
		})
	}
	return mux
}
