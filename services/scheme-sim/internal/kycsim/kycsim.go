// Package kycsim simulates the three outside parties an account opening asks (ADR-035): the authority that issues tax
// numbers (PAN), the phone network that says which SIM sent a message, and the central KYC registry. It is a simulator:
// every answer carries "simulated": true, and the messages, names and references are DIFME's own, not any authority's API.
//
// What it holds about a person follows from the last two digits of the PAN, so a test chooses its case and a restart
// changes nothing but messages, registry entries of our own and SIM changes, which are in memory:
//
//	99 no such PAN · 98 PAN not active · 97 the authority has another name · 96 another date of birth
//	95 the registry shows an OTP e-KYC account elsewhere · 94 the registry has another name · 92 another institution updates the registry entry right after we file it
//	otherwise everything matches; an even number was filed in the registry before, by another institution, an odd one was not
//
// A mobile number that ends in 99 got its SIM an hour ago.
package kycsim

import (
	"crypto/sha256"
	"encoding/json"
	"io"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

var (
	panRe  = regexp.MustCompile(`^[A-Z]{3}P[A-Z][0-9]{4}[A-Z]$`) // P: a person's
	dobRe  = regexp.MustCompile(`^[0-9]{4}-[0-9]{2}-[0-9]{2}$`)
	mobRe  = regexp.MustCompile(`^[6-9][0-9]{9}$`)
	textRe = regexp.MustCompile(`^[A-Z0-9 ]{8,60}$`)
	whoRe  = regexp.MustCompile(`^[A-Za-z0-9_-]{4,70}$`)
)

type record struct {
	name, dob, basis string
	version          int
	links            map[string]int // our reference for the customer -> the version we know
}

type Service struct {
	Now func() time.Time

	mu      sync.Mutex
	records map[string]*record // by registry reference
	sent    map[string]string  // message text -> the number whose SIM sent it
	changed map[string][]time.Time
}

func New() *Service {
	return &Service{Now: time.Now, records: map[string]*record{}, sent: map[string]string{}, changed: map[string][]time.Time{}}
}

func special(pan string) int { n, _ := strconv.Atoi(pan[7:9]); return n }

// letters stands for a value without a run of digits that could read as someone's number.
func letters(kind, s string) string {
	h := sha256.Sum256([]byte("kyc-sim:" + kind + ":" + s))
	b := make([]byte, 20)
	for i := range b {
		b[i] = 'A' + h[i]%26
	}
	return string(b)
}

func reply(w http.ResponseWriter, code int, v map[string]any) {
	v["simulated"] = true
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

type query struct {
	PAN         string `json:"pan"`
	Name        string `json:"name"`
	DateOfBirth string `json:"dateOfBirth"`
	Number      string `json:"number"`
	Text        string `json:"text"`
	Reference   string `json:"reference"`
	Customer    string `json:"customer"`
	Consent     string `json:"consent"`
	Basis       string `json:"basis"`
	Version     int    `json:"version"`
}

// on reads the body, checks it and answers with what run says, holding the lock.
func (s *Service) on(m *http.ServeMux, path string, valid func(q query) bool, run func(q query) (int, map[string]any)) {
	m.HandleFunc("POST "+path, func(w http.ResponseWriter, r *http.Request) {
		var q query
		d := json.NewDecoder(io.LimitReader(r.Body, 4<<10))
		d.DisallowUnknownFields()
		if d.Decode(&q) != nil || !valid(q) {
			reply(w, 400, map[string]any{"error": "invalid_request"})
			return
		}
		s.mu.Lock()
		code, v := run(q)
		s.mu.Unlock()
		reply(w, code, v)
	})
}

func person(q query) bool {
	return panRe.MatchString(q.PAN) && dobRe.MatchString(q.DateOfBirth) && strings.TrimSpace(q.Name) != "" && len(q.Name) <= 100
}

// find is the registry's entry for a person: our own filing, or the one another institution made before us.
func (s *Service) find(q query) (ref string, r *record) {
	ref = letters("registry", q.PAN)
	if r = s.records[ref]; r != nil {
		return ref, r
	}
	n := special(q.PAN)
	if n%2 != 0 && n != 95 {
		return ref, nil
	}
	r = &record{name: q.Name, dob: q.DateOfBirth, basis: "FULL", version: 1, links: map[string]int{}}
	if n == 94 {
		r.name = "Someone Else"
	}
	if n == 95 {
		r.basis = "OTP"
	}
	s.records[ref] = r
	return ref, r
}

func (s *Service) sim(number string) (id string, changedAt int64) {
	c := s.changed[number]
	if len(c) > 0 {
		changedAt = c[len(c)-1].UnixMilli()
	} else if strings.HasSuffix(number, "99") {
		changedAt = s.Now().Add(-time.Hour).UnixMilli()
	}
	return letters("sim", number+"/"+strconv.Itoa(len(c))), changedAt
}

func (s *Service) Handler() http.Handler {
	m := http.NewServeMux()
	m.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })

	s.on(m, "/pan/v1/checks", person, func(q query) (int, map[string]any) {
		n := special(q.PAN)
		status := map[int]string{99: "NOT_FOUND", 98: "INACTIVE"}[n]
		if status == "" {
			status = "ACTIVE"
		}
		return 200, map[string]any{"status": status, "nameMatches": status != "NOT_FOUND" && n != 97, "dateOfBirthMatches": status != "NOT_FOUND" && n != 96}
	})

	// the phone network: a message carries the number of the SIM that sent it, whatever its text says
	number := func(q query) bool { return mobRe.MatchString(q.Number) }
	message := func(q query) bool { return number(q) && textRe.MatchString(q.Text) }
	s.on(m, "/numbers/v1/messages", message, func(q query) (int, map[string]any) {
		if len(s.sent) >= 10_000 {
			clear(s.sent) // a simulator's memory has an end: the senders send again
		}
		s.sent[q.Text] = q.Number
		return 202, map[string]any{}
	})
	s.on(m, "/numbers/v1/proofs", message, func(q query) (int, map[string]any) {
		from, ok := s.sent[q.Text]
		id, at := s.sim(q.Number)
		state := "WAITING"
		if ok && from == q.Number {
			state = "RECEIVED"
		} else if ok {
			state = "OTHER_NUMBER"
		}
		return 200, map[string]any{"state": state, "sim": id, "simChangedAt": at}
	})
	s.on(m, "/numbers/v1/sims", number, func(q query) (int, map[string]any) {
		id, at := s.sim(q.Number)
		return 200, map[string]any{"sim": id, "simChangedAt": at}
	})
	s.on(m, "/numbers/v1/sim-changes", number, func(q query) (int, map[string]any) { // the number moves to a new SIM
		s.changed[q.Number] = append(s.changed[q.Number], s.Now())
		return 202, map[string]any{}
	})

	s.on(m, "/registry/v1/searches", person, func(q query) (int, map[string]any) {
		ref, r := s.find(q)
		if r == nil {
			return 200, map[string]any{"found": false}
		}
		return 200, map[string]any{"found": true, "reference": ref}
	})
	s.on(m, "/registry/v1/downloads", func(q query) bool { return whoRe.MatchString(q.Reference) }, func(q query) (int, map[string]any) {
		r := s.records[q.Reference]
		switch {
		case !whoRe.MatchString(q.Consent):
			return 403, map[string]any{"error": "consent_required"}
		case r == nil:
			return 404, map[string]any{"error": "no_record"}
		}
		return 200, map[string]any{"name": r.name, "dateOfBirth": r.dob, "basis": r.basis, "version": r.version}
	})
	// files a customer's entry, or links the customer to the person's entry and updates it when it says more than it did
	s.on(m, "/registry/v1/records", func(q query) bool {
		return person(q) && whoRe.MatchString(q.Customer) && (q.Basis == "FULL" || q.Basis == "OTP")
	}, func(q query) (int, map[string]any) {
		ref, r := s.find(q)
		if r == nil {
			r = &record{name: q.Name, dob: q.DateOfBirth, basis: q.Basis, version: 1, links: map[string]int{}}
			s.records[ref] = r
		} else if r.name != q.Name || r.dob != q.DateOfBirth || r.basis == "OTP" && q.Basis == "FULL" {
			r.name, r.dob = q.Name, q.DateOfBirth
			if q.Basis == "FULL" { // a full check is never replaced by a lesser one
				r.basis = "FULL"
			}
			r.version++
		}
		r.links[q.Customer] = r.version
		out := map[string]any{"reference": ref, "version": r.version}
		if special(q.PAN) == 92 && r.version == 1 {
			r.version++
		}
		return 200, out
	})
	m.HandleFunc("GET /registry/v1/updates", func(w http.ResponseWriter, _ *http.Request) {
		s.mu.Lock()
		l := []any{}
		for ref, r := range s.records {
			for customer, known := range r.links {
				if known < r.version {
					l = append(l, map[string]any{"customer": customer, "reference": ref, "version": r.version})
				}
			}
		}
		s.mu.Unlock()
		slices.SortFunc(l, func(a, b any) int {
			return strings.Compare(a.(map[string]any)["customer"].(string), b.(map[string]any)["customer"].(string))
		})
		reply(w, 200, map[string]any{"updates": l[:min(len(l), 200)]})
	})
	s.on(m, "/registry/v1/updates/seen", func(q query) bool { return whoRe.MatchString(q.Reference) && whoRe.MatchString(q.Customer) }, func(q query) (int, map[string]any) {
		r := s.records[q.Reference]
		if r == nil {
			return 404, map[string]any{"error": "no_record"}
		}
		if known, ok := r.links[q.Customer]; ok && q.Version > known && q.Version <= r.version {
			r.links[q.Customer] = q.Version
		}
		return 200, map[string]any{}
	})
	return m
}
