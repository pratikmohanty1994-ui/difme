package agentpsp

import (
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"strings"
)

// UCP payment handler dev.difme.agentpay (ADR-030 step 4): the agent PSP is the credential provider of a UCP payment
// handler. A business lists the handler among its checkout's payment handlers; the buying agent hands the PSP the
// checkout it is about to complete and gets a network-token credential for exactly that checkout (merchant, total,
// currency) inside its mandate, with a reference. The business reports what became of the order (order events), and
// the PSP confirms the purchase to the network: "completed" only once the network's own signed commerce event shows the
// authorisation approved, "canceled" at once. Confirmation thus rests on the merchant's order and the network's
// authorisation, not on the agent's word.

const HandlerName = "dev.difme.agentpay"

// Checkout is the part of a UCP checkout session the PSP reads.
type Checkout struct {
	ID       string `json:"id"`
	Currency string `json:"currency"`
	Merchant struct {
		Name string `json:"name"`
		ID   string `json:"id"`
	} `json:"merchant"`
	Totals []struct {
		Type   string `json:"type"`
		Amount int64  `json:"amount"` // minor units
	} `json:"totals"`
}

func (c Checkout) total() (int64, bool) {
	for _, t := range c.Totals {
		if t.Type == "total" {
			return t.Amount, t.Amount > 0
		}
	}
	return 0, false
}

// UCPCredential is a credential for one checkout.
func (p *PSP) UCPCredential(agentID, mandateID string, co Checkout, approvalID string) (*Credential, error) {
	total, ok := co.total()
	if co.ID == "" || co.Merchant.Name == "" || !ok {
		return nil, fmt.Errorf("%w: checkout needs id, merchant.name and a total", ErrInvalidInput)
	}
	m, err := p.Mandate(agentID, mandateID)
	if err != nil {
		return nil, err
	}
	if !strings.EqualFold(co.Currency, m.Currency) {
		return nil, fmt.Errorf("%w: the checkout's currency is not the mandate's", ErrInvalidInput)
	}
	c, err := p.RequestCredential(agentID, mandateID, CredentialRequest{Merchant: co.Merchant.Name, MerchantID: co.Merchant.ID, Amount: money(total),
		Channel: "api", ApprovalID: approvalID})
	if err != nil {
		return nil, err
	}
	p.mu.Lock()
	c.Checkout = co.ID
	if cd := p.cards[m.CardRef]; cd != nil {
		c.IssuerBIN = cd.BIN
	}
	p.mu.Unlock()
	return c, nil
}

// OrderEvent is a business's report on an order paid with a dev.difme.agentpay credential.
type OrderEvent struct {
	CredentialRef string `json:"credential_reference"`
	CheckoutID    string `json:"checkout_id"`
	OrderID       string `json:"order_id"`
	Merchant      string `json:"merchant"`
	Status        string `json:"status"` // completed | canceled
}

// OrderEvent takes a business's order event. "completed" is confirmed to the network as APPROVED once the network's
// commerce event shows the authorisation approved (at once if it already came, else when it comes); "canceled" is
// confirmed as CANCELLED. Repeats and events after a confirmation change nothing.
func (p *PSP) OrderEvent(e OrderEvent) (string, error) {
	if e.Status != "completed" && e.Status != "canceled" {
		return "", fmt.Errorf("%w: status completed | canceled", ErrInvalidInput)
	}
	p.mu.Lock()
	c, ok := p.creds[e.CredentialRef]
	if !ok || c.Checkout == "" || c.Checkout != e.CheckoutID || !strings.EqualFold(c.Merchant, e.Merchant) {
		p.mu.Unlock()
		return "", fmt.Errorf("%w: no dev.difme.agentpay credential for this merchant's checkout", ErrNotFound)
	}
	c.Order, c.OrderStatus = e.OrderID, e.Status
	confirmed, network, agentID := c.Confirmed, c.Network, c.agentID
	if confirmed == "" && c.confirming {
		confirmed = "CONFIRMING"
	}
	if confirmed == "" && (e.Status == "canceled" || network != "") {
		c.confirming = true
	}
	p.mu.Unlock()
	switch {
	case confirmed != "":
		return confirmed, nil
	case e.Status == "canceled":
		return "CANCELLED", p.confirmOrder(agentID, c.Ref, "CANCELLED")
	case network == "00":
		return "APPROVED", p.confirmOrder(agentID, c.Ref, "APPROVED")
	case network != "":
		return "DECLINED", p.confirmOrder(agentID, c.Ref, "DECLINED")
	}
	return "PENDING_NETWORK", nil // confirmed when the network's event arrives
}

// afterNetworkEvent confirms an order that waited for the network's event.
func (p *PSP) afterNetworkEvent(credRef string) {
	p.mu.Lock()
	c, ok := p.creds[credRef]
	if !ok || c.OrderStatus != "completed" || c.Confirmed != "" || c.confirming {
		p.mu.Unlock()
		return
	}
	c.confirming = true
	status := "APPROVED"
	if c.Network != "00" {
		status = "DECLINED"
	}
	agentID := c.agentID
	p.mu.Unlock()
	if err := p.confirmOrder(agentID, credRef, status); err != nil {
		log.Printf("agent-psp: order for %s: confirmation %s: %v", credRef, status, err)
	}
}

// confirmOrder confirms to the network; on failure the next order or network event may try again.
func (p *PSP) confirmOrder(agentID, credRef, status string) error {
	err := p.Confirm(agentID, credRef, status)
	if err != nil {
		p.mu.Lock()
		if c, ok := p.creds[credRef]; ok {
			c.confirming = false
		}
		p.mu.Unlock()
	}
	return err
}

// CredentialView is what the agent may read back about one of its credentials (no token, no cryptogram).
func (p *PSP) CredentialView(agentID, ref string) (map[string]any, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	c, ok := p.creds[ref]
	if !ok {
		return nil, ErrNotFound
	}
	if c.agentID != agentID {
		return nil, ErrForbidden
	}
	return map[string]any{"credentialRef": c.Ref, "mandateId": c.MandateID, "transactionReferenceId": c.TxnRef, "amount": money(c.AmountMinor),
		"currency": c.Currency, "merchant": c.Merchant, "checkoutId": c.Checkout, "orderId": c.Order, "orderStatus": c.OrderStatus,
		"networkResponse": c.Network, "confirmed": c.Confirmed}, nil
}

func (p *PSP) handlerSpec() map[string]any {
	base := p.publicBase()
	return map[string]any{"name": HandlerName, "version": "2026-01-01", "spec": base + "/ucp/handlers/" + HandlerName,
		"credential_provider": map[string]any{"name": "DIFME agent PSP", "token_requestor_id": p.cfg.TRID},
		"instrument_schemas": []any{map[string]any{"type": "network_token", "required": []string{"token", "exp_month", "exp_year", "cryptogram", "eci", "reference"},
			"optional": map[string]any{"issuer_bin": "the funding card's first six digits, for card-issuer offers (DIFME field, simulated: not in UCP)"}}},
		"platform": map[string]any{"credential_endpoint": base + "/v1/mandates/{mandate_id}/ucp-credential", "auth": "Bearer <agent API key>",
			"request": "{checkout: <the UCP checkout session>, approvalId?}"},
		"business": map[string]any{"order_events": base + "/ucp/handlers/" + HandlerName + "/order-events",
			"order_event": "{credential_reference, checkout_id, order_id, merchant, status: completed | canceled}",
			"config":      map[string]any{"networks": []string{"visa"}}}}
}

func (p *PSP) ucpRoutes(mux *http.ServeMux, agentOnly func(func(http.ResponseWriter, *http.Request, string)) http.HandlerFunc) {
	mux.HandleFunc("GET /ucp/handlers/"+HandlerName, func(w http.ResponseWriter, _ *http.Request) { reply(w, 200, p.handlerSpec(), nil) })
	mux.HandleFunc("POST /v1/mandates/{id}/ucp-credential", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		var q struct {
			Checkout   Checkout `json:"checkout"`
			ApprovalID string   `json:"approvalId"`
		}
		if !decode(w, r, &q) {
			return
		}
		c, err := p.UCPCredential(a, r.PathValue("id"), q.Checkout, q.ApprovalID)
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		reply(w, 200, map[string]any{"handler_id": HandlerName, "credential": map[string]any{"type": "network_token", "token": c.Token, "exp_month": c.ExpMonth,
			"exp_year": c.ExpYear, "cryptogram": c.Value, "eci": c.ECI, "reference": c.Ref, "issuer_bin": c.IssuerBIN}, "credentialRef": c.Ref}, nil)
	}))
	mux.HandleFunc("GET /v1/credentials/{ref}", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		v, err := p.CredentialView(a, r.PathValue("ref"))
		reply(w, 200, v, err)
	}))
	// the business's order events; only the businesses DIFME hosts reach it through the mesh (agent-psp-callers), and
	// an event counts only for that merchant's own checkout and credential
	mux.HandleFunc("POST /ucp/handlers/"+HandlerName+"/order-events", func(w http.ResponseWriter, r *http.Request) {
		var e OrderEvent
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10)).Decode(&e); err != nil {
			reply(w, 400, nil, fmt.Errorf("%w: %v", ErrInvalidInput, err))
			return
		}
		st, err := p.OrderEvent(e)
		reply(w, 200, map[string]any{"credential_reference": e.CredentialRef, "confirmation": st}, err)
	})
}
