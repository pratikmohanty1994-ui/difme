package vic

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Agent purchases in 3-D Secure (ADR-042, decision 16). A shop's browser checkout asks for 3-D Secure on the card number
// it was given, which for an agent is a network token. The directory server asks here what is behind the token: the card
// (as networks detokenise in 3-D Secure) and whether this very purchase is one the cardholder's mandate covers. The
// issuer's ACS decides on that; nothing here approves anything.

// AuthenticationQuery is the purchase a 3-D Secure request is about.
type AuthenticationQuery struct {
	Token        string `json:"token"`
	Expiry       string `json:"expiry"` // YYMM as given to the shop, "" when not given
	MerchantName string `json:"merchantName"`
	MerchantID   string `json:"merchantId"`
	AmountMinor  int64  `json:"amountMinor"`
	Currency     string `json:"currency"` // ISO 4217 numeric
	TransID      string `json:"threeDSServerTransID"`
}

// AgentMandate is the network's word on an agent's purchase, for the issuer.
type AgentMandate struct {
	Covered       bool   `json:"covered"`          // an unused credential for exactly this purchase, under a live mandate
	Reason        string `json:"reason,omitempty"` // why not
	InstructionID string `json:"instructionId,omitempty"`
	MandateID     string `json:"mandateId,omitempty"`
	AgentID       string `json:"agentId,omitempty"`
	Provider      string `json:"provider,omitempty"`
	Transaction   string `json:"transaction,omitempty"` // HUMAN_PRESENT | HUMAN_NOT_PRESENT | MACHINE
	ApprovedAt    int64  `json:"approvedAt,omitempty"`  // when the cardholder approved the mandate with the passkey (Unix seconds)
	NewMerchant   bool   `json:"newMerchant,omitempty"`
}

// AuthenticationAnswer is the card behind the token and the network's word on the purchase.
type AuthenticationAnswer struct {
	PAN    string       `json:"pan"`
	Expiry string       `json:"expiry"` // YYMM
	Agent  AgentMandate `json:"agentMandate"`
}

// ErrNotAgentToken: the number isn't a token an agent PSP holds here.
var ErrNotAgentToken = errors.New("not an agent's token")

// currencies are the ISO 4217 codes mandates here are made in.
var currencies = map[string]string{"356": "INR", "840": "USD", "978": "EUR", "826": "GBP"}

// Authentication answers the directory server. A credential vouches for one authentication: asking again about the same
// purchase (another transaction id) finds it not covered, and the issuer asks the cardholder.
func (s *Service) Authentication(q AuthenticationQuery) (AuthenticationAnswer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var t *provisionedToken
	for _, x := range s.tokens {
		if x.Token == q.Token && x.Status == "ACTIVE" {
			t = x
			break
		}
	}
	if t == nil || s.enroll[t.EnrollmentID] == nil {
		return AuthenticationAnswer{}, ErrNotAgentToken
	}
	e := s.enroll[t.EnrollmentID]
	if q.Expiry != "" && q.Expiry != yymm(t.ExpMonth, t.ExpYear) && q.Expiry != t.PrevExpiry {
		return AuthenticationAnswer{}, fmt.Errorf("%w: wrong expiry date", ErrNotAgentToken)
	}
	out := AuthenticationAnswer{PAN: e.PAN, Expiry: yymm(e.ExpMonth, e.ExpYear)}
	b, in, why := s.covering(q)
	if b == nil {
		out.Agent.Reason = why
		log.Printf("vic: 3-D Secure on token ...%s: not covered by a mandate (%s)", last4(q.Token), why)
		return out, nil
	}
	b.AuthenticatedBy = q.TransID
	out.Agent = AgentMandate{Covered: true, InstructionID: b.InstructionID, MandateID: b.MandateID, AgentID: b.AgentID, Provider: b.Provider,
		Transaction: b.Transaction, ApprovedAt: in.AssuredAt.Unix(), NewMerchant: s.newMerchant(q.Token, b.MerchantName)}
	log.Printf("vic: 3-D Secure on token ...%s: covered by instruction %s mandate %s", last4(q.Token), b.InstructionID, b.MandateID)
	return out, nil
}

// covering finds the unused credential that was issued for exactly this purchase, or says why there is none. Caller
// holds s.mu.
func (s *Service) covering(q AuthenticationQuery) (*binding, *instruction, string) {
	c := s.creds[q.Token]
	if c == nil {
		return nil, nil, "no credential was issued"
	}
	if q.TransID == "" {
		return nil, nil, "no transaction id"
	}
	why := "no live credential for this shop and amount"
	for _, b := range c.byCrypto {
		if b.Used || s.cfg.Now().After(b.Expires) || b.AmountMinor != q.AmountMinor || b.Currency != currencies[q.Currency] || !b.at(q.MerchantName, q.MerchantID) {
			continue
		}
		if b.AuthenticatedBy != "" {
			why = "the credential has vouched for an authentication already"
			continue
		}
		in, e := s.active(b.InstructionID)
		if e != nil {
			why = e.Message
			continue
		}
		if in.AssuredAt.IsZero() {
			why = "the cardholder has not approved the mandate"
			continue
		}
		if in.AgentID != "" {
			if e := s.agentRefused(in.AgentID); e != nil {
				why = e.Message
				continue
			}
		}
		if !in.live(b.MandateID, s.cfg.Now()) {
			why = "the mandate has ended"
			continue
		}
		return b, in, ""
	}
	return nil, nil, why
}

// live: the mandate has neither been fulfilled nor run out.
func (in *instruction) live(mandateID string, now time.Time) bool {
	for _, m := range in.Mandates {
		if m.MandateID == mandateID {
			return !m.completed && !now.After(m.until)
		}
	}
	return false
}

// at reports whether a purchase at this merchant is the credential's: by the acquirer's merchant id and, always, by name
// (an id can stand for a marketplace's many shops).
func (b *binding) at(name, id string) bool {
	return (b.MerchantID == "" || b.MerchantID == id) && name != "" && strings.EqualFold(strings.TrimSpace(name), strings.TrimSpace(b.MerchantName))
}

// newMerchant: the token has not paid there yet with an agent's credential. Caller holds s.mu.
func (s *Service) newMerchant(token, name string) bool {
	if c := s.creds[token]; c != nil {
		for _, b := range c.byCrypto {
			if b.Used && strings.EqualFold(strings.TrimSpace(b.MerchantName), strings.TrimSpace(name)) {
				return false
			}
		}
	}
	return true
}

// yymm is a card's expiry as 3-D Secure writes it, from "12"/"2030" or "12"/"30".
func yymm(month, year string) string {
	m, err := strconv.Atoi(month)
	if err != nil || len(year) < 2 {
		return ""
	}
	return fmt.Sprintf("%s%02d", year[len(year)-2:], m)
}

func last4(v string) string {
	if len(v) < 4 {
		return ""
	}
	return v[len(v)-4:]
}

// DirectoryHandler serves the directory server only. It answers with a card number, so it has a listener of its own that
// the mesh opens to nobody else (cmd/scheme-sim THREEDS_LISTEN).
func (s *Service) DirectoryHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /3ds/tokens", func(w http.ResponseWriter, r *http.Request) {
		var q AuthenticationQuery
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&q); err != nil {
			write(w, 400, map[string]string{"error": "JSON object required"})
			return
		}
		a, err := s.Authentication(q)
		if err != nil {
			write(w, 404, map[string]string{"error": err.Error()})
			return
		}
		write(w, 200, a)
	})
	return mux
}
