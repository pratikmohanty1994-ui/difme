package agentpsp

import (
	"encoding/base64"
	"net"
	"net/http"
	"net/netip"
	"strings"
)

// Device is what the network asks about the consumer's device (VIC appInstance): the address and the browser the
// cardholder's consent page was opened from. The PSP keeps only the latest per cardholder, in memory.
type Device struct {
	IP, UserAgent, Type, Brand string
}

// noteDevice remembers the device a cardholder's consent page answered from.
func (p *PSP) noteDevice(cardholderID string, r *http.Request) {
	if cardholderID == "" {
		return
	}
	d := deviceOf(r)
	p.mu.Lock()
	p.devices[cardholderID] = d
	p.mu.Unlock()
}

// noteConsent does so for the page's subject: a card, a mandate or a purchase approval.
func (p *PSP) noteConsent(kind, id string, r *http.Request) {
	switch kind {
	case "passkey":
		if c, err := p.card(id); err == nil {
			p.noteDevice(c.CardholderID, r)
		}
	case "mandate":
		if m, err := p.Mandate("", id); err == nil {
			p.noteDevice(m.CardholderID, r)
		}
	case "purchase":
		if _, m, err := p.Approval(id); err == nil {
			p.noteDevice(m.CardholderID, r)
		}
	}
}

// appInstance is the network's view of the cardholder's device. Before any consent page was opened (a card added by the
// PSP's own API) it is the application that connects: this service.
func (p *PSP) appInstance(cardholderID string) map[string]any {
	p.mu.Lock()
	d, ok := p.devices[cardholderID]
	p.mu.Unlock()
	if !ok {
		d = Device{IP: ownAddress(), Type: "Other", Brand: "DIFME"}
	}
	a := map[string]any{"ipAddress": d.IP, "applicationName": "DIFME agent PSP", "deviceData": map[string]string{"type": d.Type, "brand": d.Brand}}
	if d.UserAgent != "" {
		a["userAgent"] = base64.RawStdEncoding.EncodeToString([]byte(d.UserAgent))
	}
	return a
}

// deviceOf reads the device from a request that came through the gateway: the nearest public address the proxies
// recorded, else the last one recorded, else the peer's.
func deviceOf(r *http.Request) Device {
	ip := ""
	if h, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
		ip = h
	}
	hops := strings.Split(strings.Join(r.Header.Values("X-Forwarded-For"), ","), ",")
	last := true
	for i := len(hops) - 1; i >= 0; i-- {
		a, err := netip.ParseAddr(strings.TrimSpace(hops[i]))
		if err != nil {
			continue
		}
		if last {
			ip, last = a.String(), false
		}
		if !a.IsPrivate() && !a.IsLoopback() && !a.IsLinkLocalUnicast() {
			ip = a.String()
			break
		}
	}
	ua := r.UserAgent()
	if len(ua) > 1024 { // 2,048 characters at most once encoded
		ua = ua[:1024]
	}
	d := Device{IP: ip, UserAgent: ua, Type: "Other", Brand: "Unknown"}
	has := func(s string) bool { return strings.Contains(ua, s) }
	switch {
	case has("iPhone"):
		d.Type, d.Brand = "Mobile Phone", "Apple"
	case has("iPad"):
		d.Type, d.Brand = "Tablet", "Apple"
	case has("Android") && has("Mobile"):
		d.Type, d.Brand = "Mobile Phone", "Android"
	case has("Android"):
		d.Type, d.Brand = "Tablet", "Android"
	case has("Macintosh"):
		d.Type, d.Brand = "Laptop", "Apple"
	case has("Windows"), has("CrOS"), has("X11"):
		d.Type = "Stationary Computer"
	}
	return d
}

func ownAddress() string {
	as, _ := net.InterfaceAddrs()
	for _, a := range as {
		if n, ok := a.(*net.IPNet); ok && !n.IP.IsLoopback() && !n.IP.IsLinkLocalUnicast() {
			return n.IP.String()
		}
	}
	return "127.0.0.1"
}
