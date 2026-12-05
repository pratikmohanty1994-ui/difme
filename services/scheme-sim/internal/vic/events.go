package vic

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"log"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
)

// Commerce events (ADR-030 step 3): the network tells the token requestor (the agent PSP) how each agent credential
// fared at authorisation, per instruction: the outcome as the network saw it (approved or the response code), the
// order, the amount and the merchant. The agent's own confirmation is a separate statement; this one comes from the
// network. Events are kept per instruction (the last 50) for GET, and pushed to the endpoint the requestor filed,
// signed by the network (JWS PS256 with x5c, key vic-sign) when it has a security module.

// Event is one commerce event.
type Event struct {
	EventID                string `json:"eventId"`
	EventType              string `json:"eventType"` // AUTHORIZATION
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
}

const eventsKept = 50

// SetEventEndpoint files where the requestor's commerce events go (http or https; "" stops the pushes).
func (s *Service) SetEventEndpoint(requestor, endpoint string) *Error {
	if endpoint != "" {
		u, err := url.Parse(endpoint)
		if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Host == "" {
			return invalid("url: an absolute http(s) URL")
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if endpoint == "" {
		delete(s.eventURL, requestor)
	} else {
		s.eventURL[requestor] = endpoint
	}
	return nil
}

// AgentOutcome is the network's report of an agent credential's authorisation (scheme.AgentOutcomes): it records
// the event on the instruction and pushes it to the requestor's endpoint.
func (s *Service) AgentOutcome(info scheme.AgentInfo, o scheme.Outcome) {
	e := Event{EventID: newID("evt_"), EventType: "AUTHORIZATION", InstructionID: info.InstructionID, TransactionReferenceID: info.OrderID,
		AgentID: info.AgentID, AgentTransaction: info.Transaction, Approved: o.ResponseCode == "00", ResponseCode: o.ResponseCode,
		AuthorizationCode: o.AuthCode, RetrievalReference: o.RRN, AmountMinor: o.AmountMinor, Currency: o.Currency, Merchant: strings.TrimSpace(o.Merchant),
		At: s.cfg.Now().UTC().Format(time.RFC3339)}
	s.mu.Lock()
	in := s.instr[info.InstructionID]
	if in == nil {
		s.mu.Unlock()
		return
	}
	if x := in.Txns[info.OrderID]; x != nil {
		x.Network = o.ResponseCode
	}
	in.Events = append(in.Events, e)
	if len(in.Events) > eventsKept {
		in.Events = in.Events[len(in.Events)-eventsKept:]
	}
	endpoint := s.eventURL[in.Requestor]
	s.mu.Unlock()
	if endpoint == "" {
		return
	}
	body, err := s.signedEvent(e)
	if err != nil {
		log.Printf("vic: event %s not signed: %v", e.EventID, err)
		return
	}
	go s.push(endpoint, e.EventID, body)
}

// signedEvent is the event as sent: {"signedEvent": JWS} with a security module, else {"event": …}.
func (s *Service) signedEvent(e Event) ([]byte, error) {
	if s.cfg.Sign == nil {
		return json.Marshal(map[string]any{"event": e})
	}
	chain, err := s.cfg.SignChain()
	if err != nil {
		return nil, err
	}
	hdr, _ := json.Marshal(map[string]any{"alg": "PS256", "kid": "vic-sign", "x5c": chain, "typ": "commerce-event+jwt"})
	pl, _ := json.Marshal(e)
	in := base64.RawURLEncoding.EncodeToString(hdr) + "." + base64.RawURLEncoding.EncodeToString(pl)
	sig, err := s.cfg.Sign([]byte(in))
	if err != nil {
		return nil, err
	}
	return json.Marshal(map[string]any{"signedEvent": in + "." + base64.RawURLEncoding.EncodeToString(sig)})
}

// push delivers one event: three tries, 1 s then 3 s apart; the event id lets the receiver drop a repeat.
func (s *Service) push(endpoint, id string, body []byte) {
	c := &http.Client{Timeout: 5 * time.Second}
	for i, wait := range []time.Duration{0, time.Second, 3 * time.Second} {
		time.Sleep(wait)
		req, _ := http.NewRequest("POST", endpoint, bytes.NewReader(body))
		req.Header.Set("content-type", "application/json")
		req.Header.Set("x-event-id", id)
		resp, err := c.Do(req)
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode < 300 {
				return
			}
		}
		log.Printf("vic: event %s to %s: try %d failed (%v)", id, endpoint, i+1, errOrStatus(err, resp))
	}
}

func errOrStatus(err error, r *http.Response) any {
	if err != nil {
		return err
	}
	return r.Status
}

// Events lists an instruction's commerce events, oldest first.
func (s *Service) Events(instructionID string) ([]Event, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	in := s.instr[instructionID]
	if in == nil {
		return nil, notFound("no such instruction")
	}
	return append([]Event{}, in.Events...), nil
}
