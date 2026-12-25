package agentpsp

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strings"
)

// The card networks a cardholder's cards may be on (ADR-018). A card lives at one: it is enrolled there, and its
// passkey, mandates and credentials are that network's. The PSP and its agents are registered at each.

// Network is a card network besides the default one, and the ranges its cards are numbered from.
type Network struct {
	Name     string
	URL, Key string // its API and the key for it, if any
	Prefixes []string
}

// link is a network as the PSP uses it.
type link struct {
	Network
	registered bool              // has the PSP's encryption key and events endpoint
	agents     map[string]string // the agents it knows, and the status it was last given for each ("": as registered)
}

func links(cfg Config) []*link {
	out := []*link{{Network: Network{URL: cfg.SchemeURL, Key: cfg.SchemeKey}, agents: map[string]string{}}}
	for _, n := range cfg.OtherNetworks {
		out = append(out, &link{Network: n, agents: map[string]string{}})
	}
	return out
}

// ParseNetworks reads "name=url=prefix,prefix;…".
func ParseNetworks(s string) ([]Network, error) {
	var out []Network
	for _, e := range strings.Split(s, ";") {
		if e = strings.TrimSpace(e); e == "" {
			continue
		}
		p := strings.Split(e, "=")
		if len(p) != 3 || p[0] == "" || !strings.HasPrefix(p[1], "http") {
			return nil, fmt.Errorf("network %q: name=url=prefix,prefix", e)
		}
		n := Network{Name: p[0], URL: p[1], Prefixes: strings.Split(p[2], ",")}
		for _, x := range n.Prefixes {
			if len(x) < 6 || strings.Trim(x, "0123456789") != "" {
				return nil, fmt.Errorf("network %s: prefix %q: at least 6 digits", n.Name, x)
			}
		}
		out = append(out, n)
	}
	return out, nil
}

// netFor is the network a card number belongs to.
func (p *PSP) netFor(pan string) *link {
	for _, n := range p.nets[1:] {
		for _, x := range n.Prefixes {
			if strings.HasPrefix(pan, x) {
				return n
			}
		}
	}
	return p.nets[0]
}

// networkName is what a card's network is called on the pages: that of the configured network it is on, else of the
// published range.
func (p *PSP) networkName(pan string) string {
	if n := p.netFor(pan); n.Name != "" {
		return n.Name
	}
	return networkOf(pan)
}

func (p *PSP) call(n *link, method, path string, body any) (map[string]any, error) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, strings.TrimSuffix(n.URL, "/")+path, rd)
	req.Header.Set("Content-Type", "application/json")
	if n.Key != "" {
		req.Header.Set("x-api-key", n.Key)
	}
	r, err := p.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer r.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(r.Body).Decode(&out)
	if r.StatusCode != 200 {
		e := &netError{HTTP: r.StatusCode}
		if d, ok := out["errorDetail"].([]any); ok && len(d) > 0 {
			if m, ok := d[0].(map[string]any); ok {
				e.Reason, _ = m["reason"].(string)
				e.Msg, _ = m["message"].(string)
			}
		}
		if e.Msg == "" {
			e.Msg = fmt.Sprint(out)
		}
		return out, e
	}
	return out, nil
}

// register files with a network the PSP's encryption key for credentials and where its commerce events go. Idempotent;
// done when the first card of that network is enrolled.
func (p *PSP) register(n *link) error {
	p.mu.Lock()
	done := n.registered
	p.mu.Unlock()
	if done {
		return nil
	}
	enc, err := p.cfg.Keys.EncryptionKey()
	if err != nil {
		return err
	}
	if _, err := p.call(n, "POST", "/vars/v1/requestors/"+p.cfg.TRID+"/encryption-keys", map[string]any{"keyId": "agent-psp-mle", "publicKey": enc}); err != nil {
		return err
	}
	if _, err := p.call(n, "PUT", "/vars/v1/requestors/"+p.cfg.TRID+"/event-endpoint", map[string]any{"url": p.eventsURL()}); err != nil {
		return err
	}
	p.mu.Lock()
	n.registered = true
	p.mu.Unlock()
	return nil
}

// syncAgent makes a network know an agent as the PSP does: its key, and its status there when that was changed while the
// network couldn't be reached. Asked before the agent does anything at that network, so a paused or revoked agent never
// gets through at one that missed the news.
func (p *PSP) syncAgent(n *link, id string) error {
	p.mu.Lock()
	at, known := n.agents[id]
	var want, reason string
	if a := p.agents[id]; a != nil {
		want, reason = a.registry, a.reason
	}
	p.mu.Unlock()
	if !known {
		pk, err := signingPublicKey(p.cfg.Keys)
		if err != nil {
			return err
		}
		if _, err := p.call(n, "POST", "/vars/v1/agents", map[string]any{"agentId": id, "keyId": signKey, "alg": "ES256", "publicKey": pk}); err != nil {
			return err
		}
		p.setAgentAt(n, id, "")
	}
	if want != at {
		_, err := p.agentStatus(n, id, want, reason)
		return err
	}
	return nil
}

func (p *PSP) agentStatus(n *link, id, status, reason string) (map[string]any, error) {
	out, err := p.call(n, "PUT", "/vars/v1/agents/"+id+"/status", map[string]any{"status": status, "reason": reason})
	if err == nil {
		p.setAgentAt(n, id, status)
	}
	return out, err
}

func (p *PSP) setAgentAt(n *link, id, status string) {
	p.mu.Lock()
	n.agents[id] = status
	p.mu.Unlock()
}

// registerAgentKey files a new agent at every network. One that can't be reached doesn't hold the others up: it gets
// the agent when the agent first needs it (syncAgent).
func (p *PSP) registerAgentKey(agentID string) error {
	var errs []error
	for _, n := range p.nets {
		if err := p.syncAgent(n, agentID); err != nil {
			errs = append(errs, err)
			log.Printf("agent-psp: agent %s not registered at %s: %v", agentID, n.label(), err)
		}
	}
	if len(errs) == len(p.nets) {
		return errors.Join(errs...)
	}
	return nil
}

// SetRegistryStatus pauses, resumes or revokes an agent in the networks' agent registries (the PSP registered it there):
// merchants then refuse its signed requests and the networks its credentials, for every cardholder. The answer is the
// default network's; another one that can't be told now is told before the agent's next step there (pendingAt).
func (p *PSP) SetRegistryStatus(agentID, status, reason string) (map[string]any, error) {
	p.mu.Lock()
	_, ok := p.agents[agentID]
	p.mu.Unlock()
	if !ok {
		return nil, ErrNotFound
	}
	status = strings.ToUpper(status)
	if err := p.syncAgent(p.nets[0], agentID); err != nil {
		return nil, err
	}
	out, err := p.agentStatus(p.nets[0], agentID, status, reason)
	if err != nil {
		return nil, err
	}
	p.mu.Lock()
	p.agents[agentID].registry, p.agents[agentID].reason = status, reason
	p.mu.Unlock()
	var pending []string
	for _, n := range p.nets[1:] {
		if err := p.syncAgent(n, agentID); err != nil {
			pending = append(pending, n.label())
			log.Printf("agent-psp: agent %s: %s doesn't know yet that it is %s: %v", agentID, n.label(), status, err)
		}
	}
	if pending != nil {
		out["pendingAt"] = pending
	}
	return out, nil
}

func (n *link) label() string {
	if n.Name != "" {
		return n.Name
	}
	return "the default network"
}
