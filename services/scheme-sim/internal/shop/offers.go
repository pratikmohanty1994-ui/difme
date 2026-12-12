package shop

import (
	"encoding/json"
	"fmt"
	"io"
	"slices"
)

// Offer is a card offer the shop runs with a bank: Pct per cent off the subtotal, at most CapMinor, on subtotals of at
// least MinOrderMinor, for cards whose BIN (first six digits) is one of BINs.
//
// A buying agent says which card it will pay with on the checkout session ("card_offer": {"issuer_bin"}); the shop
// takes the offer off the session's total and, at complete, accepts only a credential from a card of that BIN
// (the credential's "issuer_bin"). Both fields are DIFME's own (simulated): UCP has no card-issuer offers.
type Offer struct {
	ID, Bank                string
	Pct                     int
	CapMinor, MinOrderMinor int64
	BINs                    []string
}

// discount is what the offer takes off subtotal: 0 below its minimum.
func (o Offer) discount(subtotal int64) int64 {
	if subtotal < o.MinOrderMinor {
		return 0
	}
	return min(subtotal*int64(o.Pct)/100, o.CapMinor)
}

// best is the offer for a card of bin that takes the most off subtotal (nil when none does).
func best(offers []Offer, bin string, subtotal int64) *Offer {
	var b *Offer
	for i := range offers {
		o := &offers[i]
		if slices.Contains(o.BINs, bin) && o.discount(subtotal) > 0 && (b == nil || o.discount(subtotal) > b.discount(subtotal)) {
			b = o
		}
	}
	return b
}

func validBIN(b string) bool {
	if len(b) != 6 {
		return false
	}
	for _, c := range b {
		if c < '0' || c > '9' {
			return false
		}
	}
	return true
}

// LoadCatalog reads OfferMate's catalogue document (stores, products, offers, issuers) and keeps what store sells: its
// products as the shop's items, and its offers, each for the BINs the issuers table gives the offer's bank. One
// document then describes the shop to OfferMate's agent and to the shop itself.
func LoadCatalog(r io.Reader, store string) ([]Item, []Offer, error) {
	var doc struct {
		Products []struct {
			ID, Name, Store string
			ListMinor       int64 `json:"listMinor"`
		} `json:"products"`
		Offers []struct {
			ID, Store, Bank string
			Pct             int
			CapMinor        int64 `json:"capMinor"`
			MinOrderMinor   int64 `json:"minOrderMinor"`
		} `json:"offers"`
		Issuers []struct{ BIN, Bank string } `json:"issuers"`
	}
	if err := json.NewDecoder(io.LimitReader(r, 1<<20)).Decode(&doc); err != nil {
		return nil, nil, fmt.Errorf("catalogue: %w", err)
	}
	var items []Item
	for _, p := range doc.Products {
		if p.Store != store {
			continue
		}
		if p.ID == "" || p.Name == "" || p.ListMinor <= 0 {
			return nil, nil, fmt.Errorf("catalogue: product %q needs an id, a name and a price", p.ID)
		}
		items = append(items, Item{ID: p.ID, Title: p.Name, Price: p.ListMinor})
	}
	if len(items) == 0 {
		return nil, nil, fmt.Errorf("catalogue: no products for store %q", store)
	}
	var offers []Offer
	for _, o := range doc.Offers {
		if o.Store != store {
			continue
		}
		if o.Pct < 1 || o.Pct > 100 || o.CapMinor <= 0 || o.MinOrderMinor < 0 {
			return nil, nil, fmt.Errorf("catalogue: offer %q needs a percentage of 1 to 100, a cap and a minimum", o.ID)
		}
		of := Offer{ID: o.ID, Bank: o.Bank, Pct: o.Pct, CapMinor: o.CapMinor, MinOrderMinor: o.MinOrderMinor}
		for _, i := range doc.Issuers {
			if i.Bank == o.Bank && validBIN(i.BIN) {
				of.BINs = append(of.BINs, i.BIN)
			}
		}
		offers = append(offers, of)
	}
	return items, offers, nil
}
