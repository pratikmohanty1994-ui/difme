// Package partneragent is the buying partner's agent (consumer domain, ADR-030 6b / ADR-031), hosted inside DIFME for
// closed loop: each buying partner gets its own agent identity at the agent PSP, its own autonomous mandate (a list of
// merchants, one limit, no address), and its own API key, sealed by the security module (key partner-agent-vault,
// associated data = the partner) and opened only for the call that needs it: outside the module the key exists only sealed, never in an
// environment variable, in a Secret, or in OME.
//
// OME (exchange-svc) asks it for one credential per awarded purchase (POST /v1/partners/{id}/credentials) and charges
// that single-use network token through its own checkout; OME never holds the partner agent's key. For open loop a
// partner runs its own agent and OME sends it the purchase order instead (exchange-rails HttpPartnerAgents).
package partneragent

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

var (
	ErrNotFound  = errors.New("no agent for this partner")
	ErrNoMandate = errors.New("the partner has no approved autonomous mandate")
	ErrInput     = errors.New("invalid input")
)

// Vault seals a partner agent's API key (the security module in the cluster; LocalVault in tests).
type Vault interface {
	Seal(aad string, plain []byte) (string, error)
	Open(aad, sealed string) ([]byte, error)
}

// Agent is one buying partner's agent at the agent PSP.
type Agent struct {
	PartnerID    string `json:"partnerId"`
	AgentID      string `json:"agentId"`
	Name         string `json:"name"`
	CardholderID string `json:"cardholderId,omitempty"`
	CardRef      string `json:"cardRef,omitempty"`
	MandateID    string `json:"mandateId,omitempty"`
	sealedKey    string
}

// PSPError is the agent PSP's refusal, passed on with its status and code.
type PSPError struct {
	Status int
	Code   string
	Body   string
}

func (e *PSPError) Error() string { return fmt.Sprintf("agent PSP HTTP %d %s", e.Status, e.Code) }

type Service struct {
	PSP   string // agent PSP base URL
	Vault Vault
	HTTP  *http.Client
	reg   Registry
}

func New(psp string, v Vault, r Registry) *Service {
	return &Service{PSP: strings.TrimSuffix(psp, "/"), Vault: v, HTTP: &http.Client{Timeout: 20 * time.Second}, reg: r}
}

func (s *Service) call(method, path, key string, in any, out any) error {
	var body io.Reader
	if in != nil {
		b, _ := json.Marshal(in)
		body = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, s.PSP+path, body)
	if err != nil {
		return err
	}
	req.Header.Set("content-type", "application/json")
	if key != "" {
		req.Header.Set("Authorization", "Bearer "+key)
	}
	r, err := s.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer r.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if r.StatusCode/100 != 2 || r.StatusCode == 202 {
		var e struct {
			Code string `json:"code"`
		}
		_ = json.Unmarshal(b, &e)
		return &PSPError{Status: r.StatusCode, Code: e.Code, Body: string(b)}
	}
	if out != nil {
		return json.Unmarshal(b, out)
	}
	return nil
}

// Enrol registers the partner's own agent at the agent PSP (once); the API key is sealed at once. onboarding is the
// PSP's onboarding credential, given by whoever onboards the partner for this call only (never kept here). An agent the
// PSP no longer knows is replaced, its mandate gone with it.
func (s *Service) Enrol(partnerID, name, onboarding string) (*Agent, error) {
	if partnerID == "" || strings.ContainsAny(partnerID, "/ ") {
		return nil, fmt.Errorf("%w: partner id", ErrInput)
	}
	old := ""
	switch a, key, err := s.agent(partnerID); {
	case errors.Is(err, ErrNotFound):
	case err != nil:
		return nil, err
	case !s.forgotten(a, key):
		return a, nil
	default:
		old = a.AgentID
	}
	if name == "" {
		name = "Buying partner " + partnerID + " agent"
	}
	var out struct {
		AgentID string `json:"agentId"`
		APIKey  string `json:"apiKey"`
	}
	if err := s.call("POST", "/v1/agents", onboarding, map[string]string{"name": name}, &out); err != nil {
		return nil, err
	}
	sealed, err := s.Vault.Seal(partnerID, []byte(out.APIKey))
	out.APIKey = ""
	if err != nil {
		return nil, fmt.Errorf("seal the agent key: %w", err)
	}
	return s.reg.Enrol(&Agent{PartnerID: partnerID, AgentID: out.AgentID, Name: name, sealedKey: sealed}, old)
}

// forgotten says whether the PSP refuses the agent's key: any other answer, or none, keeps the agent.
func (s *Service) forgotten(a *Agent, key string) bool {
	id := a.MandateID
	if id == "" {
		id = "none"
	}
	var pe *PSPError
	return errors.As(s.call("GET", "/v1/mandates/"+id, key, nil, nil), &pe) && pe.Status == http.StatusUnauthorized
}

func (s *Service) agent(partnerID string) (*Agent, string, error) {
	a, err := s.reg.Get(partnerID)
	if err != nil {
		return nil, "", err
	}
	k, err := s.Vault.Open(partnerID, a.sealedKey)
	if err != nil {
		return nil, "", fmt.Errorf("open the agent key: %w", err)
	}
	return a, string(k), nil
}

// Agent is the partner's agent (no key).
func (s *Service) Agent(partnerID string) (*Agent, error) { return s.reg.Get(partnerID) }

// MandateRequest is what the partner's agent asks the PSP for: autonomous (the agent buys unattended for shoppers'
// orders), at these merchants, up to this limit; no delivery address (each order brings the shopper's).
type MandateRequest struct {
	CardholderID string   `json:"cardholderId"`
	CardRef      string   `json:"cardRef"`
	Merchants    []string `json:"merchants"`
	Description  string   `json:"description"`
	Limit        string   `json:"limit"`
	Currency     string   `json:"currency"`
	ValidDays    int      `json:"validDays"`
	// what the PSP and the network check or show beside the limit: the most one purchase may cost, the most items in one
	// order and what the merchants sell; left out when not said
	MaxPerPurchase   string `json:"maxPerPurchase,omitempty"`
	Quantity         int    `json:"quantity,omitempty"`
	MerchantCategory string `json:"merchantCategory,omitempty"`
}

// RequestMandate asks the PSP for the partner's standing mandate; the partner approves it with the card's passkey on the
// PSP's consent page (consentUrl in the answer).
func (s *Service) RequestMandate(partnerID string, q MandateRequest) (map[string]any, error) {
	a, key, err := s.agent(partnerID)
	if err != nil {
		return nil, err
	}
	if len(q.Merchants) == 0 {
		return nil, fmt.Errorf("%w: merchants", ErrInput)
	}
	if q.Description == "" {
		q.Description = "orders for DIFME shoppers, shipped to each shopper"
	}
	var m map[string]any
	if err := s.call("POST", "/v1/mandates", key, struct {
		MandateRequest
		Autonomous bool `json:"autonomous"`
	}{q, true}, &m); err != nil {
		return nil, err
	}
	id, _ := m["mandateId"].(string)
	a.MandateID, a.CardholderID, a.CardRef = id, q.CardholderID, q.CardRef
	if err := s.reg.Mandate(a); err != nil {
		return nil, fmt.Errorf("keep the mandate: %w", err)
	}
	return m, nil
}

// Mandate is the partner's mandate as the PSP has it now.
func (s *Service) Mandate(partnerID string) (map[string]any, error) {
	a, key, err := s.agent(partnerID)
	if err != nil {
		return nil, err
	}
	if a.MandateID == "" {
		return nil, ErrNoMandate
	}
	var m map[string]any
	return m, s.call("GET", "/v1/mandates/"+a.MandateID, key, nil, &m)
}

// CancelMandate cancels the partner's standing mandate at the PSP (the partner stopped its agent); the agent then gets no
// credential until the partner approves a new mandate.
func (s *Service) CancelMandate(partnerID string) error {
	a, key, err := s.agent(partnerID)
	if err != nil {
		return err
	}
	if a.MandateID == "" {
		return ErrNoMandate
	}
	return s.call("DELETE", "/v1/mandates/"+a.MandateID, key, nil, nil)
}

// CredentialRequest is OME's ask for one awarded purchase.
type CredentialRequest struct {
	Merchant    string `json:"merchant"`
	MerchantID  string `json:"merchantId,omitempty"`
	AmountMinor int64  `json:"amountMinor"`
	Instruction string `json:"instruction,omitempty"` // OME's purchase instruction (for the log)
}

// Credential gets one single-use network credential for the purchase, under the partner's autonomous mandate.
func (s *Service) Credential(partnerID string, q CredentialRequest) (map[string]any, error) {
	if q.Merchant == "" || q.AmountMinor <= 0 {
		return nil, fmt.Errorf("%w: merchant and amountMinor", ErrInput)
	}
	a, key, err := s.agent(partnerID)
	if err != nil {
		return nil, err
	}
	if a.MandateID == "" {
		return nil, ErrNoMandate
	}
	var m map[string]any
	if err := s.call("GET", "/v1/mandates/"+a.MandateID, key, nil, &m); err != nil {
		return nil, err
	}
	if m["status"] != "ACTIVE" || m["purchaseType"] != "PURCHASE_AUTONOMOUS" {
		return nil, fmt.Errorf("%w (mandate %s is %v %v)", ErrNoMandate, a.MandateID, m["status"], m["purchaseType"])
	}
	var c map[string]any
	err = s.call("POST", "/v1/mandates/"+a.MandateID+"/credentials", key, map[string]any{"merchant": q.Merchant, "merchantId": q.MerchantID,
		"amount": fmt.Sprintf("%d.%02d", q.AmountMinor/100, q.AmountMinor%100), "channel": "api"}, &c)
	return c, err
}

// Confirm reports a purchase's outcome to the PSP (and the network): APPROVED counts it against the standing mandate,
// DECLINED gives its amount back.
func (s *Service) Confirm(partnerID, credentialRef, status string) error {
	switch status {
	case "APPROVED", "DECLINED", "CANCELLED", "ERROR":
	default:
		return fmt.Errorf("%w: status APPROVED, DECLINED, CANCELLED or ERROR", ErrInput)
	}
	if credentialRef == "" || strings.ContainsAny(credentialRef, "/ ") {
		return fmt.Errorf("%w: credential", ErrInput)
	}
	_, key, err := s.agent(partnerID)
	if err != nil {
		return err
	}
	return s.call("POST", "/v1/credentials/"+credentialRef+"/confirmation", key, map[string]string{"status": status}, nil)
}
