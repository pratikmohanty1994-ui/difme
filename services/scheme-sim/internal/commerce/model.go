// Package commerce is the agentic commerce engine (ADR-043): many sellers, one catalogue, one basket and one customer
// approval, over an MCP server for agents. Cards are charged through Hyperswitch, one payment per seller, authorised and
// captured together; an account-to-account payment (simulated rail) pays the whole basket and is divided in a ledger.
//
// The basket's state is the saga's commit point. Ids of payments and refunds are chosen before the PSP is asked, so a
// step can be repeated after a crash, and a missing answer is looked up, never guessed.
package commerce

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"strings"
	"time"
)

// Basket states.
const (
	Quoted    = "QUOTED"    // prices fixed, stock reserved
	Placing   = "PLACING"   // authorising each seller's payment
	Capturing = "CAPTURING" // every seller authorised: will be placed
	Voiding   = "VOIDING"   // one was not: every authorisation goes back
	Placed    = "PLACED"
	Failed    = "FAILED"
	Expired   = "EXPIRED"
	Returned  = "RETURNED" // paid too late: the payment went back
)

// Order states.
const (
	Reserved   = "RESERVED"
	Paid       = "PAID"
	Dispatched = "DISPATCHED"
	Delivered  = "DELIVERED"
	Cancelled  = "CANCELLED"
)

const (
	maxQuotes   = 20                  // open quotes of one agent: stock is not held hostage
	keepAddress = 30 * 24 * time.Hour // after the last delivery
	quoteFor    = 15 * time.Minute
	protect     = 7 * 24 * time.Hour // after delivery the customer can report a problem; the seller is paid after it
	payoutEvery = 24 * time.Hour     // one payout a day to a seller, which is also how often a refused one is tried again
	minPayout   = 100
	placeWithin = 2 * time.Minute  // a PLACING basket older than this was interrupted
	settleAfter = 90 * time.Second // after this an authorisation the PSP does not know was never made
	maxLines    = 20
	maxQuantity = 10
	maxSellers  = 8
)

// Problem is an answer the caller can act on.
type Problem struct {
	Status    int
	Code, Msg string
}

func (p *Problem) Error() string { return p.Msg }

func problem(status int, code, f string, a ...any) *Problem {
	return &Problem{status, code, fmt.Sprintf(f, a...)}
}

var errNotFound = problem(404, "not_found", "not found")

type Seller struct {
	ID       string `json:"id"`
	Name     string `json:"name"`     // as mandates and the network name the merchant
	Merchant string `json:"merchant"` // the seller's own Hyperswitch merchant account
	FeeBps   int64  `json:"fee_bps"`  // the engine's fee on account-to-account payments, in 1/100 %
	// PayoutRef names the seller's account at the payment aggregator. Bank account numbers stay there.
	PayoutRef string `json:"payout_ref"`
}

// Product is the seller's text, not ours: agents are told to treat it as data.
type Product struct {
	Seller      string `json:"seller_id"`
	SellerName  string `json:"seller_name,omitempty"`
	SKU         string `json:"sku"`
	Title       string `json:"title"`
	Description string `json:"description,omitempty"`
	Category    string `json:"category"`
	PriceMinor  int64  `json:"price_minor"`
	Currency    string `json:"currency"`
	Stock       int64  `json:"stock"`
}

type Feed struct {
	Seq      int64     `json:"seq"`  // rises with each feed; a repeated one is taken once
	Full     bool      `json:"full"` // products left out are withdrawn
	Products []Product `json:"products"`
}

type Item struct {
	Seller   string `json:"seller_id"`
	SKU      string `json:"sku"`
	Quantity int64  `json:"quantity"`
}

type Line struct {
	SKU        string `json:"sku"`
	Title      string `json:"title"`
	Quantity   int64  `json:"quantity"`
	PriceMinor int64  `json:"price_minor"`
}

type Order struct {
	ID            string `json:"order_id"`
	Basket        string `json:"basket_id"`
	Seller        string `json:"seller_id"`
	SellerName    string `json:"seller_name"`
	State         string `json:"state"`
	AmountMinor   int64  `json:"amount_minor"`
	RefundedMinor int64  `json:"refunded_minor"`
	Tracking      string `json:"tracking,omitempty"`
	Reported      string `json:"reported,omitempty"` // what the customer says is wrong with it
	Resolved      bool   `json:"resolved,omitempty"` // an operator decided on that
	Lines         []Line `json:"lines"`
	payment       string
	merchant      string
	feeBps        int64
}

type Basket struct {
	ID         string    `json:"basket_id"`
	State      string    `json:"state"`
	TotalMinor int64     `json:"total_minor"`
	Currency   string    `json:"currency"`
	ExpiresAt  time.Time `json:"expires_at"`
	Method     string    `json:"payment_method,omitempty"`
	Reason     string    `json:"reason,omitempty"`
	Orders     []Order   `json:"orders"`
	agent      string
	since      time.Time // when it came into its state
	mandate    string    // account to account: the rail's mandate and instruction
	railRef    string
}

// Payee names this basket, and nothing else, on the account-to-account rail.
func (b *Basket) Payee() string { return "basket:" + b.ID }

type Address struct {
	Recipient   string `json:"recipient"`
	AddressLine string `json:"address_line"`
	City        string `json:"city"`
	PostalCode  string `json:"postal_code"`
	Country     string `json:"country"`
	Phone       string `json:"phone,omitempty"`
}

func (a *Address) valid() bool {
	if a == nil || len(a.Country) != 2 {
		return false
	}
	for _, v := range []string{a.Recipient, a.AddressLine, a.City, a.PostalCode} {
		if v = strings.TrimSpace(v); v == "" || len(v) > 200 {
			return false
		}
	}
	return len(a.Phone) <= 20
}

// Credential is one purchase's network credential for one seller. It has no String method on purpose and is never logged.
type Credential struct {
	Seller     string `json:"seller_id"`
	Token      string `json:"token"`
	ExpMonth   string `json:"exp_month"`
	ExpYear    string `json:"exp_year"`
	Cryptogram string `json:"cryptogram"`
	ECI        string `json:"eci,omitempty"`
}

// Payment is how an agent pays for a basket: one credential per seller, or a payment made on the A2A rail.
type Payment struct {
	Method      string       `json:"method"` // card | account
	Credentials []Credential `json:"credentials,omitempty"`
	MandateID   string       `json:"mandate_id,omitempty"`
	PaymentID   string       `json:"payment_id,omitempty"`
}

// Status of a payment at the PSP.
type Status string

const (
	StatusNone       Status = "none" // the PSP does not know the id
	StatusPending    Status = "pending"
	StatusAuthorised Status = "authorised"
	StatusCaptured   Status = "captured"
	StatusEnded      Status = "ended" // failed, or voided
)

// PSP is the sellers' payment processor. An error says the outcome is unknown; a refusal is StatusEnded with why.
type PSP interface {
	Onboard(ctx context.Context, merchant, name string) error
	Authorise(ctx context.Context, merchant, id string, amount int64, currency string, c Credential) (st Status, why string, err error)
	Lookup(ctx context.Context, merchant, id string) (Status, error)
	Capture(ctx context.Context, merchant, id string) (Status, error)
	Void(ctx context.Context, merchant, id string) (Status, error)
	Refund(ctx context.Context, merchant, refund, payment string, amount int64) error // nil: done; ErrRefused; else unknown
}

var ErrRefused = errors.New("refused")

// RailPayment is an instruction as the A2A rail reports it.
type RailPayment struct {
	State, Payee, Currency string
	AmountMinor            int64
}

type Rail interface {
	Payment(ctx context.Context, mandate, id string) (*RailPayment, error) // nil: no such payment
	Refund(ctx context.Context, mandate, id, refund string, amount int64) error
	Pay(ctx context.Context, id, payee, currency string, amount int64) error // once per id; nil: done; ErrRefused; else unknown
}

// Sealer encrypts delivery addresses at rest, bound to the basket (the security module does it).
type Sealer interface {
	Seal(ctx context.Context, id string, plain []byte) (string, error)
	Open(ctx context.Context, id, sealed string) ([]byte, error)
}

// letters makes an id of n letters: it can never hold a run of digits that reads as someone's number.
func letters(prefix string, n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	for i := range b {
		b[i] = 'a' + b[i]%26
	}
	return prefix + string(b)
}
