package schemesim_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/adapter"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/scheme"
)

// fakeZoneKeys stands in for the network's security module: generation g's key is "KEY<g>" under the ZMK.
type fakeZoneKeys struct{}

func (fakeZoneKeys) Label(g int64) string { return "zpk-acq-g" + string(rune('0'+g)) }
func (fakeZoneKeys) NewZoneKey(_ context.Context, g int64) (string, string, error) {
	return "AABBCCDDEEFF00112233445566778899", "00000" + string(rune('0'+g)), nil
}

// recordingPIN records the zone key each PIN block was translated from.
type recordingPIN struct {
	mu   sync.Mutex
	from []string
}

func (r *recordingPIN) TranslatePIN(_ context.Context, blk, _, from string) (string, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.from = append(r.from, from)
	return blk, nil
}

// stubIssuer approves everything: the PIN path runs for cards the network routes to an issuer host.
type stubIssuer struct{}

func (stubIssuer) Authorise(context.Context, scheme.IssuerRequest) (scheme.IssuerAnswer, error) {
	return scheme.IssuerAnswer{Code: "00", ID: "a1"}, nil
}
func (stubIssuer) Clear(context.Context, string, int64, string) error { return nil }
func (stubIssuer) Reverse(context.Context, string) error              { return nil }
func (stubIssuer) Extend(context.Context, string) (string, error)     { return "00", nil }

// Dynamic key exchange (ADR-031) over the ISO 8583 link: the acquirer asks for a zone PIN key (0800, 70 = 161), takes
// it into its module under the ZMK (check value checked there), and names its generation in field 53 of every PIN
// transaction after; the network translates from that generation. A network without key exchange answers 12.
func TestDynamicKeyExchangeOverISO8583(t *testing.T) {
	n := scheme.New()
	future := time.Now().AddDate(2, 0, 0).Format("0601")
	n.Issuer = stubIssuer{}
	pin := &recordingPIN{}
	n.PIN = pin
	var imported []map[string]string
	hsm := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in map[string]string
		_ = json.NewDecoder(r.Body).Decode(&in)
		if r.URL.Path != "/v1/keys/import-under-zmk" || in["zmk"] != "zmk-acq" {
			http.Error(w, `{"error":"unexpected"}`, 400)
			return
		}
		imported = append(imported, in)
		_ = json.NewEncoder(w).Encode(map[string]string{"kcv": in["kcv"]})
	}))
	defer hsm.Close()
	c := adapter.NewClient(startISO(t, n), 3*time.Second)
	c.Terminal = adapter.NewTerminal(hsm.URL, "", "")

	payWithPIN := func() {
		t.Helper()
		if _, err := c.Authorise(adapter.AuthRequest{PAN: "4375510000000001", Expiry: future, AmountMinor: 100, MCC: "5411",
			MerchantID: "M1", TerminalID: "T1", PINBlock: "0412AC89ABCDEF67"}); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := c.KeyChange(context.Background()); err == nil {
		t.Fatal("a network without key exchange must decline")
	}
	payWithPIN() // before any exchange: the default key
	n.Keys = fakeZoneKeys{}
	for want := int64(1); want <= 2; want++ {
		gen, err := c.KeyChange(context.Background())
		if err != nil || gen != want {
			t.Fatalf("key change: gen %d err %v", gen, err)
		}
		if c.Terminal.ZPK() != (fakeZoneKeys{}).Label(want) {
			t.Fatalf("acquirer uses %s", c.Terminal.ZPK())
		}
		payWithPIN()
	}
	if len(imported) != 2 || imported[1]["label"] != "zpk-acq-g2" || imported[1]["kcv"] != "000002" || imported[1]["type"] != "ZPK" {
		t.Errorf("imports into the acquirer module: %v", imported)
	}
	want := []string{"", "zpk-acq-g1", "zpk-acq-g2"}
	if len(pin.from) != 3 || pin.from[0] != want[0] || pin.from[1] != want[1] || pin.from[2] != want[2] {
		t.Errorf("network translated from %q, want %q", pin.from, want)
	}
}
