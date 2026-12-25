package scheme

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"time"
)

// CAVVParts are what an issuer checks a CAVV's cryptogram with: its digits and what it was made over.
type CAVVParts struct {
	CAVV   string `json:"cavv"`
	UPN    string `json:"upn"`
	AuthRC string `json:"authrc"`
	SFARC  string `json:"sfarc"`
}

// IssuerRequest is the network's authorisation request to an issuer host.
type IssuerRequest struct {
	PAN         string     `json:"pan"`
	Expiry      string     `json:"expiry,omitempty"`
	AmountMinor int64      `json:"amountMinor"`
	Currency    string     `json:"currency"`
	Merchant    string     `json:"merchant"`
	MCC         string     `json:"mcc,omitempty"` // merchant category (field 18), for the card's controls
	CVV2        string     `json:"cvv2,omitempty"`
	CAVV        *CAVVParts `json:"cavv,omitempty"`     // for the issuer to check (Network.IssuerChecksCAVV)
	PINBlock    string     `json:"pinBlock,omitempty"` // under the issuer's ZPK (translated by the network, pin.go)
	// Card present (ADR-026): POS entry mode (field 22), chip data with the ARQC (field 55, hex), track 2 or the
	// chip's track 2 equivalent (field 35).
	EntryMode string `json:"entryMode,omitempty"`
	ICC       string `json:"icc,omitempty"`
	Track2    string `json:"track2,omitempty"`
	// Agent-initiated payments (ADR-030): token requestor type 08 (AI agent), HUMAN_PRESENT | HUMAN_NOT_PRESENT |
	// MACHINE, and the cardholder's order intent; who asked (the token requestor id, the agent provider from the
	// agent's registration, the agent) and the order, for servicing and disputes.
	TokenRequestorType string `json:"tokenRequestorType,omitempty"`
	AgentTransaction   string `json:"agentTransaction,omitempty"`
	OrderIntent        string `json:"orderIntent,omitempty"`
	TokenRequestorID   string `json:"tokenRequestorId,omitempty"`
	AgentProviderID    string `json:"agentProviderId,omitempty"`
	AgentID            string `json:"agentId,omitempty"`
	OrderID            string `json:"orderId,omitempty"`
	InstructionID      string `json:"agentInstructionId,omitempty"`
	// PreAuth: a pre-authorisation (field 25 = 06), held until completed, reversed or lapsed
	PreAuth bool `json:"preAuth,omitempty"`
	// NetworkToken: paid with a token of the card (at a merchant, by an agent), not with the card itself
	NetworkToken bool `json:"networkToken,omitempty"`
}

// Issuer is an issuer host (services/card-issuer).
// IssuerAnswer is the issuer host's decision: response code, its authorisation id and, for an online chip request,
// field 55 of the response (ARPC, issuer scripts).
type IssuerAnswer struct {
	Code string `json:"responseCode"`
	ID   string `json:"id"`
	ICC  string `json:"icc,omitempty"`
}

type Issuer interface {
	Authorise(ctx context.Context, r IssuerRequest) (IssuerAnswer, error)
	// Clear posts the authorisation; icc is field 55 (EMV tags, hex) for card-present chip transactions, else "".
	Clear(ctx context.Context, authID string, amountMinor int64, icc string) error
	Reverse(ctx context.Context, authID string) error
	// Extend answers a zero-amount extension of a pre-authorisation: the response code (00: validity restarted).
	Extend(ctx context.Context, authID string) (string, error)
}

// ErrIssuerRefused: the issuer answered and refused the request (HTTP 4xx), as opposed to being unreachable or failing
// (e.g. clearing with a chip cryptogram that does not verify).
var ErrIssuerRefused = errors.New("issuer refused")

// IssuerClient calls card-issuer's HTTP API.
type IssuerClient struct {
	URL  string
	HTTP *http.Client
}

func NewIssuerClient(url string) *IssuerClient {
	return &IssuerClient{URL: url, HTTP: &http.Client{Timeout: 5 * time.Second}}
}

func (c *IssuerClient) post(ctx context.Context, path string, in, out any) error {
	b, _ := json.Marshal(in)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, c.URL+path, bytes.NewReader(b))
	req.Header.Set("content-type", "application/json")
	r, err := c.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer r.Body.Close()
	if r.StatusCode >= 400 && r.StatusCode < 500 {
		return fmt.Errorf("%w: %s: HTTP %d", ErrIssuerRefused, path, r.StatusCode)
	}
	if r.StatusCode != http.StatusOK {
		return fmt.Errorf("issuer %s: HTTP %d", path, r.StatusCode)
	}
	if out != nil {
		return json.NewDecoder(r.Body).Decode(out)
	}
	return nil
}

func (c *IssuerClient) Authorise(ctx context.Context, r IssuerRequest) (IssuerAnswer, error) {
	var a IssuerAnswer
	err := c.post(ctx, "/v1/authorisations", r, &a)
	return a, err
}

func (c *IssuerClient) Clear(ctx context.Context, id string, amountMinor int64, icc string) error {
	body := map[string]any{"amountMinor": amountMinor}
	if icc != "" {
		body["icc"] = icc // card-issuer verifies the TC/ARQC through the security module before posting
	}
	return c.post(ctx, "/v1/authorisations/"+id+"/clear", body, nil)
}

func (c *IssuerClient) Reverse(ctx context.Context, id string) error {
	return c.post(ctx, "/v1/authorisations/"+id+"/reverse", map[string]string{}, nil)
}

func (c *IssuerClient) Extend(ctx context.Context, id string) (string, error) {
	var out struct {
		Code string `json:"responseCode"`
	}
	err := c.post(ctx, "/v1/authorisations/"+id+"/extend", map[string]string{}, &out)
	return out.Code, err
}
