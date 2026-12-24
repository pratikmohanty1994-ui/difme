// Package aasim simulates the two parties around the confidential runtime (ADR-040 C2) that a customer has in real life:
// an account aggregator, which holds their consents, and a bank that delivers their account data, encrypted to the
// enclave, once a consent stands. Accounts and transactions are made up; every answer says "simulated": true.
package aasim

import (
	"bytes"
	"cmp"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"sync"
	"time"

	"github.com/google/uuid"
)

// The ids this simulator is registered under at the enclave.
const (
	Aggregator = "aa-sim"
	Bank       = "bank-sim"
)

const (
	waiting  = "WAITING"
	active   = "ACTIVE"
	declined = "DECLINED"
	revoked  = "REVOKED"
	expired  = "EXPIRED"
)

type refusal struct {
	status int
	why    string
}

func (r refusal) Error() string { return r.why }

type consent struct {
	Handle      string         `json:"consent_handle"`
	Institution string         `json:"institution_name"`
	State       string         `json:"state"`
	Statement   map[string]any `json:"statement"`
	customer    string
	expires     int64
	made        int64
}

// Sim keeps consents in memory: they end with the process, the enclave's own records do not.
type Sim struct {
	Enclave  string // base URL
	Audience string
	AA, FIP  Signer
	HTTP     *http.Client
	Now      func() time.Time

	mu       sync.Mutex
	consents map[string]*consent
}

var name = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)

// Register makes the two parties known to the enclave. It is repeated until the enclave answers.
func (s *Sim) Register() error {
	for id, p := range map[string]struct {
		role, name string
		key        Signer
	}{Aggregator: {"aa", "Simulated account aggregator", s.AA}, Bank: {"provider", "DIFME Bank", s.FIP}} {
		k, err := p.key.Public()
		if err != nil {
			return err
		}
		j, err := jwk(k)
		if err != nil {
			return err
		}
		b, _ := json.Marshal(map[string]any{"role": p.role, "name": p.name, "jwk": j})
		if _, err := s.do(http.MethodPut, "/internal/parties/"+id, "application/json", b); err != nil {
			return err
		}
	}
	return nil
}

func (s *Sim) do(method, path, ctype string, body []byte) ([]byte, error) {
	q, err := http.NewRequest(method, s.Enclave+path, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	if body != nil {
		q.Header.Set("Content-Type", ctype)
	}
	r, err := s.HTTP.Do(q)
	if err != nil {
		slog.Warn("enclave", "path", path, "err", err)
		return nil, refusal{http.StatusServiceUnavailable, "the protected environment doesn't answer; try again"}
	}
	defer r.Body.Close()
	b, err := io.ReadAll(io.LimitReader(r.Body, 8<<20))
	if err != nil {
		return nil, refusal{http.StatusServiceUnavailable, "the protected environment doesn't answer; try again"}
	}
	if r.StatusCode != http.StatusOK {
		var p struct{ Title string }
		_ = json.Unmarshal(b, &p)
		return nil, refusal{r.StatusCode, cmp.Or(p.Title, "HTTP "+strconv.Itoa(r.StatusCode))}
	}
	return b, nil
}

// signed sends a request of one of the two parties; the enclave accepts it once, for this path, now.
func (s *Sim) signed(who string, key Signer, path string, claims map[string]any) ([]byte, error) {
	c := map[string]any{"aud": s.Audience, "path": path, "iat": s.Now().Unix(), "jti": uuid.NewString()}
	for k, v := range claims {
		c[k] = v
	}
	jws, err := sign(key, who, c)
	if err != nil {
		return nil, err
	}
	return s.do(http.MethodPost, path, "application/jose", []byte(jws))
}

func at(handle, what string) string { return "/aa/v1/consents/" + handle + "/" + what }

// Request is what an institution asks a customer for. The aggregator adds the handle, the parties and the times.
type Request struct {
	Customer        string          `json:"customer"`
	Institution     string          `json:"institution"`
	InstitutionName string          `json:"institution_name"`
	Purpose         json.RawMessage `json:"purpose"`
	DataScopes      []string        `json:"data_scopes"`
	DataRange       dates           `json:"data_range"`
	Frequency       json.RawMessage `json:"frequency"`
	DataLife        int64           `json:"data_life_seconds"`
	Valid           int64           `json:"valid_seconds"`
	Processing      json.RawMessage `json:"processing,omitempty"`
}

type dates struct {
	From string `json:"from"`
	To   string `json:"to"`
}

func (s *Sim) ask(r Request) (*consent, error) {
	if !name.MatchString(r.Customer) || r.InstitutionName == "" || len(r.InstitutionName) > 80 {
		return nil, refusal{http.StatusUnprocessableEntity, "customer and institution_name are required"}
	}
	if r.Valid < 60 || r.Valid > 366*86400 {
		return nil, refusal{http.StatusUnprocessableEntity, "valid_seconds: a minute to a year"}
	}
	id, err := uuid.NewV7()
	if err != nil {
		return nil, err
	}
	t := s.Now().Unix()
	st := map[string]any{"consent_handle": id.String(), "aa": Aggregator, "provider": Bank, "institution": r.Institution, "purpose": r.Purpose, "data_scopes": r.DataScopes,
		"data_range": r.DataRange, "frequency": r.Frequency, "data_life_seconds": r.DataLife, "issued_at": t, "expires_at": t + r.Valid}
	if len(r.Processing) > 0 {
		st["processing"] = r.Processing
	}
	c := &consent{Handle: id.String(), Institution: r.InstitutionName, State: waiting, Statement: st, customer: r.Customer, expires: t + r.Valid, made: t}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.consents == nil {
		s.consents = map[string]*consent{}
	}
	s.consents[c.Handle] = c
	return c, nil
}

func (s *Sim) mine(customer, handle string) (consent, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.consents[handle]
	if c == nil || c.customer != customer {
		return consent{}, refusal{http.StatusNotFound, "no such consent"}
	}
	return s.view(c), nil
}

func (s *Sim) view(c *consent) consent {
	v := *c
	if (v.State == waiting || v.State == active) && s.Now().Unix() >= v.expires {
		v.State = expired
	}
	return v
}

func (s *Sim) set(handle, state string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.consents[handle].State = state
}

func (s *Sim) list(customer string) []consent {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []consent{}
	for _, c := range s.consents {
		if c.customer == customer {
			out = append(out, s.view(c))
		}
	}
	slices.SortFunc(out, func(a, b consent) int { return cmp.Or(cmp.Compare(b.made, a.made), cmp.Compare(a.Handle, b.Handle)) })
	return out
}

type decision struct {
	Approve   *bool           `json:"approve"`
	HolderJWK json.RawMessage `json:"holder_jwk"`
	Event     struct {
		JWS string `json:"event_jws"`
		EAT string `json:"device_eat"`
	} `json:"surface_event"`
}

// decide passes the customer's signed yes to the enclave, which has it checked, and then has the bank deliver.
func (s *Sim) decide(c consent, d decision) (string, error) {
	if d.Approve == nil {
		return "", refusal{http.StatusBadRequest, "approve: true or false"}
	}
	if c.State != waiting {
		return "", refusal{http.StatusConflict, "this request was answered or has run out"}
	}
	if !*d.Approve {
		s.set(c.Handle, declined)
		return declined, nil
	}
	if len(d.HolderJWK) == 0 {
		return "", refusal{http.StatusBadRequest, "a yes has to be signed on the customer's device"}
	}
	_, err := s.signed(Aggregator, s.AA, "/aa/v1/consents", map[string]any{"consent": c.Statement,
		"confirmation": map[string]any{"holder_jwk": d.HolderJWK, "event_jws": d.Event.JWS, "device_eat": d.Event.EAT}})
	if err != nil {
		return "", err
	}
	s.set(c.Handle, active)
	if err := s.Deliver(c.Handle, c.Statement); err != nil { // the consent stands; the institution can ask for the data again
		slog.Warn("delivery", "consent", c.Handle, "err", err)
	}
	return active, nil
}

// Deliver sends the made-up account data the consent covers, encrypted so that only the enclave opens it.
func (s *Sim) Deliver(handle string, statement map[string]any) error {
	b, err := s.do(http.MethodGet, "/aa/v1/keys", "", nil)
	if err != nil {
		return err
	}
	k, err := parseKeys(b)
	if err != nil {
		return err
	}
	scopes, _ := statement["data_scopes"].([]string)
	span, _ := statement["data_range"].(dates)
	data, err := account(span, scopes)
	if err != nil {
		return err
	}
	jwe, err := seal(data, k)
	if err != nil {
		return err
	}
	_, err = s.signed(Bank, s.FIP, at(handle, "data"), map[string]any{"dataset": jwe, "dataset_digest": digest(data)})
	return err
}

type transaction struct {
	Date     string `json:"date"`
	Type     string `json:"type"`
	Amount   int64  `json:"amount_minor"`
	Category string `json:"category"`
}

// account makes up a salaried customer's account over the range: money in minor units, no text about anyone.
func account(span dates, scopes []string) ([]byte, error) {
	from, e1 := time.Parse(time.DateOnly, span.From)
	to, e2 := time.Parse(time.DateOnly, span.To)
	if err := errors.Join(e1, e2); err != nil {
		return nil, err
	}
	d := map[string]any{"simulated": true, "account_ref": "XXXXXXXX4821", "currency": "INR"}
	tx := []transaction{}
	if slices.Contains(scopes, "deposit.transactions") {
		for m := time.Date(from.Year(), from.Month(), 1, 0, 0, 0, 0, time.UTC); !m.After(to) && len(tx) < 1000; m = m.AddDate(0, 1, 0) {
			for _, x := range []transaction{{"01", "CREDIT", 85_000_00, "salary"}, {"03", "DEBIT", 22_000_00, "rent"}, {"08", "DEBIT", 9_500_00, "groceries"}, {"15", "DEBIT", 3_200_00, "utilities"}, {"22", "DEBIT", 6_800_00, "shopping"}} {
				x.Date = fmt.Sprintf("%s-%s", m.Format("2006-01"), x.Date)
				if x.Date >= span.From && x.Date <= span.To {
					tx = append(tx, x)
				}
			}
		}
	}
	d["transactions"] = tx
	if slices.Contains(scopes, "deposit.balance") {
		d["balance"] = map[string]any{"as_of": span.To, "amount_minor": 142_300_00}
	}
	return json.Marshal(d)
}

func (s *Sim) revoke(c consent) (string, error) {
	switch c.State {
	case waiting:
		return "", refusal{http.StatusConflict, "nothing to end: you haven't agreed to this"}
	case active:
		if _, err := s.signed(Aggregator, s.AA, at(c.Handle, "revoke"), nil); err != nil {
			return "", err
		}
		s.set(c.Handle, revoked)
		return revoked, nil
	}
	return c.State, nil
}

type receipt struct {
	State   string          `json:"state"`
	Summary string          `json:"summary"`
	Lines   json.RawMessage `json:"lines"`
	Checked bool            `json:"checked"`
}

// receipt fetches what was done under a consent and checks the chain behind it before showing any of it.
func (s *Sim) receipt(c consent) (*receipt, error) {
	b, err := s.signed(Aggregator, s.AA, at(c.Handle, "receipts"), nil)
	if err != nil {
		return nil, err
	}
	var r struct {
		receipt
		Chain []string `json:"chain"`
		Head  string   `json:"head"`
	}
	if err := json.Unmarshal(b, &r); err != nil {
		return nil, err
	}
	kb, err := s.do(http.MethodGet, "/aa/v1/keys", "", nil)
	if err != nil {
		return nil, err
	}
	k, err := parseKeys(kb)
	if err != nil {
		return nil, err
	}
	if err := whole(c.Handle, r.Chain, r.Head, k.receipts); err != nil {
		slog.Error("receipts refused", "consent", c.Handle, "err", err)
		return nil, refusal{http.StatusBadGateway, "the record of what was done doesn't add up, so it isn't shown"}
	}
	r.Checked = true
	return &r.receipt, nil
}
