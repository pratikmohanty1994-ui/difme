package agentpsp

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
)

// Commerce events (ADR-030 step 3): the network reports how each agent credential fared at authorisation. The PSP
// files its endpoint with the network when it registers, takes each event only if the network signed it (the
// credential's signature check: PS256 under the network's signing certificate), drops repeats by event id, attaches
// it to the credential it is about, tells the cardholder, and shows it to the agent on its mandate.

// NetworkEvent is one event as the network sent it.
type NetworkEvent struct {
	EventID                string `json:"eventId"`
	EventType              string `json:"eventType"`
	InstructionID          string `json:"instructionId"`
	TransactionReferenceID string `json:"transactionReferenceId"`
	AgentID                string `json:"agentId,omitempty"`
	AgentTransaction       string `json:"agentTransaction"`
	Approved               bool   `json:"approved"`
	ResponseCode           string `json:"responseCode"`
	AuthorizationCode      string `json:"authorizationCode,omitempty"`
	RetrievalReference     string `json:"retrievalReferenceNumber,omitempty"`
	AmountMinor            int64  `json:"amountMinor"`
	Currency               string `json:"currency,omitempty"`
	Merchant               string `json:"merchant,omitempty"`
	At                     string `json:"at"`
	CredentialRef          string `json:"credentialRef,omitempty"` // set by the PSP
}

const eventsKept = 200

// eventsURL is where the network pushes (Config.EventsURL, else the public base).
func (p *PSP) eventsURL() string {
	if p.cfg.EventsURL != "" {
		return p.cfg.EventsURL
	}
	return p.publicBase() + "/network/events"
}

// eventNetwork is the network whose signature an event needs: that of the card behind the instruction it is about, so
// one network can't report on another's. Read before the signature is checked, and only to choose the certificate.
func (p *PSP) eventNetwork(jws string) *link {
	var e NetworkEvent
	if parts := strings.Split(jws, "."); len(parts) == 3 {
		b, _ := base64.RawURLEncoding.DecodeString(parts[1])
		_ = json.Unmarshal(b, &e)
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, m := range p.mand {
		if c := p.cards[m.CardRef]; c != nil && e.InstructionID != "" && m.InstructionID == e.InstructionID {
			return c.net
		}
	}
	return p.nets[0]
}

// ReceiveEvent takes one pushed body ({"signedEvent": JWS} or, only when unsigned credentials are allowed,
// {"event": …}). A repeat is accepted and ignored.
func (p *PSP) ReceiveEvent(body []byte) (*NetworkEvent, error) {
	var in struct {
		SignedEvent string          `json:"signedEvent"`
		Event       json.RawMessage `json:"event"`
	}
	if err := json.Unmarshal(body, &in); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidInput, err)
	}
	raw := []byte(in.Event)
	switch {
	case in.SignedEvent != "":
		pl, err := p.verifyNetwork(p.eventNetwork(in.SignedEvent), in.SignedEvent)
		if err != nil {
			return nil, fmt.Errorf("%w: %v", ErrForbidden, err)
		}
		raw = pl
	case len(raw) > 0 && p.cfg.AllowUnsignedCredentials:
	default:
		return nil, fmt.Errorf("%w: the network must sign its events", ErrForbidden)
	}
	var e NetworkEvent
	if err := json.Unmarshal(raw, &e); err != nil || e.EventID == "" || e.InstructionID == "" {
		return nil, fmt.Errorf("%w: event without eventId or instructionId", ErrInvalidInput)
	}
	p.mu.Lock()
	if p.seen[e.EventID] {
		p.mu.Unlock()
		return &e, nil
	}
	var m *Mandate
	for _, x := range p.mand {
		if x.InstructionID == e.InstructionID {
			m = x
			break
		}
	}
	if m == nil {
		p.mu.Unlock()
		return nil, fmt.Errorf("%w: no mandate for instruction %s", ErrNotFound, e.InstructionID)
	}
	for _, c := range p.creds {
		if c.InstructionID == e.InstructionID && c.TxnRef == e.TransactionReferenceID {
			e.CredentialRef = c.Ref
			c.Network = e.ResponseCode
			break
		}
	}
	p.seen[e.EventID] = true
	p.events[m.ID] = append(p.events[m.ID], e)
	if n := len(p.events[m.ID]); n > eventsKept {
		p.events[m.ID] = p.events[m.ID][n-eventsKept:]
	}
	cardholder, agentID, link := m.CardholderID, m.AgentID, p.publicBase()+"/consent/mandate/"+m.ID
	p.mu.Unlock()
	if e.CredentialRef != "" {
		p.afterNetworkEvent(e.CredentialRef)
	}
	what := "declined (" + e.ResponseCode + ")"
	if e.Approved {
		what = "approved"
	}
	p.cfg.Notify(cardholder, fmt.Sprintf("%s: %s %s at %s %s", agentName(p, agentID), money(e.AmountMinor), e.Currency, strings.TrimSpace(e.Merchant), what), link)
	return &e, nil
}

// Events lists a mandate's network events for its agent, oldest first.
func (p *PSP) Events(agentID, mandateID string) ([]NetworkEvent, error) {
	if _, err := p.Mandate(agentID, mandateID); err != nil {
		return nil, err
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]NetworkEvent{}, p.events[mandateID]...), nil
}

func (p *PSP) eventRoutes(mux *http.ServeMux, agentOnly func(func(http.ResponseWriter, *http.Request, string)) http.HandlerFunc) {
	// the network's push; only the card network reaches it (its mesh rule), and only its signature makes it count
	mux.HandleFunc("POST /network/events", func(w http.ResponseWriter, r *http.Request) {
		b, err := io.ReadAll(io.LimitReader(r.Body, 64<<10))
		if err != nil {
			reply(w, 400, nil, err)
			return
		}
		e, err := p.ReceiveEvent(b)
		if err != nil {
			reply(w, 0, nil, err)
			return
		}
		reply(w, 200, map[string]any{"eventId": e.EventID, "received": true}, nil)
	})
	mux.HandleFunc("GET /v1/mandates/{id}/events", agentOnly(func(w http.ResponseWriter, r *http.Request, a string) {
		ev, err := p.Events(a, r.PathValue("id"))
		reply(w, 200, map[string]any{"mandateId": r.PathValue("id"), "events": ev}, err)
	}))
}
