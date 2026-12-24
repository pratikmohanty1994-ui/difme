package agentpsp

import (
	"encoding/base64"
	"net"
	"net/http/httptest"
	"testing"
)

// The network's appInstance comes from the consent page's request: the cardholder's address behind the proxies and the
// browser; before any page was opened, from the PSP itself.
func TestAppInstanceIsTheCardholdersDevice(t *testing.T) {
	p := New(Config{Keys: NewLocalKeys()})
	if a := p.appInstance("ch"); net.ParseIP(a["ipAddress"].(string)) == nil || a["applicationName"] == "" || a["userAgent"] != nil {
		t.Fatalf("no device seen: %v", a)
	}
	for _, c := range []struct{ xff, ua, ip, typ, brand string }{
		{"198.51.100.9, 203.0.113.7, 10.0.0.3", "Mozilla/5.0 (iPhone; CPU iPhone OS 19_0)", "203.0.113.7", "Mobile Phone", "Apple"},
		{"10.0.0.8", "Mozilla/5.0 (Linux; Android 16; Pixel 10) Mobile", "10.0.0.8", "Mobile Phone", "Android"},
		{"", "Mozilla/5.0 (X11; Linux x86_64)", "192.0.2.1", "Stationary Computer", "Unknown"},
		{"junk, 2001:db8::1", "", "2001:db8::1", "Other", "Unknown"},
	} {
		r := httptest.NewRequest("POST", "/consent/api/mandate/x", nil) // from 192.0.2.1
		if c.xff != "" {
			r.Header.Set("X-Forwarded-For", c.xff)
		}
		r.Header.Set("User-Agent", c.ua)
		p.noteDevice("ch", r)
		a := p.appInstance("ch")
		d := a["deviceData"].(map[string]string)
		if a["ipAddress"] != c.ip || d["type"] != c.typ || d["brand"] != c.brand {
			t.Errorf("%q %q: %v", c.xff, c.ua, a)
		}
		if ua, _ := a["userAgent"].(string); ua != base64.RawStdEncoding.EncodeToString([]byte(c.ua)) {
			t.Errorf("userAgent %q", ua)
		}
	}
}

// Twenty long names need more than one list of 255 characters; no name is split or lost.
func TestMerchantsFitTheNetworksList(t *testing.T) {
	var names []string
	for i := range 20 {
		names = append(names, string(rune('a'+i))+" merchant with quite a long name here")
	}
	n := 0
	for _, m := range networkMandates(names) {
		size := len(m.Merchants) - 1
		for _, x := range m.Merchants {
			size += len(x)
			if x != names[n] {
				t.Fatalf("%q at %d", x, n)
			}
			n++
		}
		if size > maxMerchantList {
			t.Fatalf("%d characters", size)
		}
	}
	if n != len(names) || len(networkMandates(names[:3])) != 1 {
		t.Fatalf("%d of %d names", n, len(names))
	}
}
