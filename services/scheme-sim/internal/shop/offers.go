package shop

import (
	"encoding/json"
	"fmt"
	"io"
	"slices"
	"strings"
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

// Coupon is a code the shop takes off the lines it is for: Pct per cent up to CapMinor, or CapMinor flat (Pct 0), when
// those lines come to at least MinOrderMinor. A Category limits it to that category's items; WithBankOffer says whether
// a card offer may come off as well.
type Coupon struct {
	Code, Category          string
	Pct                     int
	CapMinor, MinOrderMinor int64
	WithBankOffer           bool
}

// off is what the coupon takes off these lines: 0 when it doesn't apply, never the whole price.
func (c Coupon) off(lines []line) int64 {
	var t int64
	for _, l := range lines {
		if c.Category == "" || c.Category == l.Item.Category {
			t += l.Item.Price * int64(l.Quantity)
		}
	}
	o := c.CapMinor
	if c.Pct > 0 {
		o = min(o, t*int64(c.Pct)/100)
	}
	if t < c.MinOrderMinor || o >= t {
		return 0
	}
	return o
}

// price settles what comes off the session: the first code that applies, and the best offer for the card. A code the
// shop doesn't take with a card offer leaves the offer out.
func (s *session) price(cfg Config) {
	for _, code := range s.Codes {
		for i := range cfg.Coupons {
			if c := &cfg.Coupons[i]; s.Coupon == nil && strings.EqualFold(c.Code, code) && c.off(s.Lines) > 0 {
				s.Coupon = c
			}
		}
	}
	if s.CardBIN != "" && (s.Coupon == nil || s.Coupon.WithBankOffer) {
		s.Offer = best(cfg.Offers, s.CardBIN, s.subtotal()-s.couponOff())
	}
}

// Price is what one item costs with a discount code and a card of bin: the total, and what each takes off.
func Price(it Item, code, bin string, offers []Offer, coupons []Coupon) (total, couponOff, offerOff int64) {
	s := &session{Lines: []line{{Item: it, Quantity: 1}}, CardBIN: bin}
	if code != "" {
		s.Codes = []string{code}
	}
	s.price(Config{Offers: offers, Coupons: coupons})
	return s.total(), s.couponOff(), s.offerOff()
}

func validCodes(codes []string) bool {
	return len(codes) <= 5 && !slices.ContainsFunc(codes, func(c string) bool { return c == "" || len(c) > 64 })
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

// LoadCatalog reads OfferMate's catalogue document (stores, products, offers, coupons, issuers) and keeps what store
// sells: its products as the shop's items, its offers, each for the BINs the issuers table gives the offer's bank, and
// its coupons. One document then describes the shop to OfferMate's agent and to the shop itself.
func LoadCatalog(r io.Reader, store string) ([]Item, []Offer, []Coupon, error) {
	var doc struct {
		Products []struct {
			ID, Name, Store, Category string
			ListMinor                 int64 `json:"listMinor"`
			DeliveryMinor             int64 `json:"deliveryMinor"`
		} `json:"products"`
		Offers []struct {
			ID, Store, Bank string
			Pct             int
			CapMinor        int64 `json:"capMinor"`
			MinOrderMinor   int64 `json:"minOrderMinor"`
		} `json:"offers"`
		Coupons []struct {
			Coupon
			Store string
		} `json:"coupons"`
		Issuers []struct{ BIN, Bank string } `json:"issuers"`
	}
	if err := json.NewDecoder(io.LimitReader(r, 1<<20)).Decode(&doc); err != nil {
		return nil, nil, nil, fmt.Errorf("catalogue: %w", err)
	}
	var items []Item
	for _, p := range doc.Products {
		if p.Store != store {
			continue
		}
		if p.ID == "" || p.Name == "" || p.ListMinor <= 0 || p.DeliveryMinor < 0 {
			return nil, nil, nil, fmt.Errorf("catalogue: product %q needs an id, a name and a price", p.ID)
		}
		items = append(items, Item{ID: p.ID, Title: p.Name, Price: p.ListMinor, Category: p.Category, Delivery: p.DeliveryMinor})
	}
	if len(items) == 0 {
		return nil, nil, nil, fmt.Errorf("catalogue: no products for store %q", store)
	}
	var offers []Offer
	for _, o := range doc.Offers {
		if o.Store != store {
			continue
		}
		if o.Pct < 1 || o.Pct > 100 || o.CapMinor <= 0 || o.MinOrderMinor < 0 {
			return nil, nil, nil, fmt.Errorf("catalogue: offer %q needs a percentage of 1 to 100, a cap and a minimum", o.ID)
		}
		of := Offer{ID: o.ID, Bank: o.Bank, Pct: o.Pct, CapMinor: o.CapMinor, MinOrderMinor: o.MinOrderMinor}
		for _, i := range doc.Issuers {
			if i.Bank == o.Bank && validBIN(i.BIN) {
				of.BINs = append(of.BINs, i.BIN)
			}
		}
		offers = append(offers, of)
	}
	var coupons []Coupon
	for _, c := range doc.Coupons {
		if c.Store != store {
			continue
		}
		if c.Code == "" || c.Pct < 0 || c.Pct > 100 || c.CapMinor <= 0 || c.MinOrderMinor < 0 {
			return nil, nil, nil, fmt.Errorf("catalogue: coupon %q needs a code, a percentage of at most 100, a cap and a minimum", c.Code)
		}
		coupons = append(coupons, c.Coupon)
	}
	return items, offers, coupons, nil
}
