package issuer

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
)

// Card-present authorisations through card-issuer's API against the real security module (CARD_ISSUER_LIVE_HSM,
// dev keys as in ci/chip-vectors.py), with cards, cryptograms and codes from pyemv / psec (online_vectors_test.go):
// the module must accept every ARQC and code and return exactly the ARPCs and script MACs pyemv computes.

func liveIssuer(t *testing.T, pan string, status string) (*httptest.Server, *Issuer) {
	h := liveHSM(t)
	l := newLedger()
	l.balance[1] = 10_000_000
	st := NewMemStore()
	i := New("437551", l, h, st)
	c := Card{ID: "card-live", PAN: pan, MaskedPAN: Mask(pan), Expiry: "3112", Product: Debit, Account: 1, Status: status, Holder: "live"}
	if err := st.PutCard(context.Background(), c); err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(Handler(i))
	t.Cleanup(srv.Close)
	return srv, i
}

func liveAuthorise(t *testing.T, srv *httptest.Server, r AuthRequest) Auth {
	t.Helper()
	b, _ := json.Marshal(r)
	resp, err := http.Post(srv.URL+"/v1/authorisations", "application/json", bytes.NewReader(b))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var a Auth
	if err := json.NewDecoder(resp.Body).Decode(&a); err != nil || resp.StatusCode != 200 {
		t.Fatalf("HTTP %d %v", resp.StatusCode, err)
	}
	return a
}

func TestLiveOnlineARQCAndARPC(t *testing.T) {
	for _, v := range onlineVectors {
		amount, _ := strconv.ParseInt(v.amount, 10, 64)
		srv, _ := liveIssuer(t, v.pan, "ACTIVE")
		a := liveAuthorise(t, srv, AuthRequest{PAN: v.pan, AmountMinor: amount, Currency: "356", EntryMode: "051", ICC: v.f55})
		if a.Code != Approved || a.ICC != tlvHex("91", v.approve) {
			t.Errorf("%s approve: code %s icc %s, want 91 %s", v.name, a.Code, a.ICC, v.approve)
		}
		// replayed: declined, no ARPC
		if a := liveAuthorise(t, srv, AuthRequest{PAN: v.pan, AmountMinor: amount, EntryMode: "051", ICC: v.f55}); a.Code != DoNotHonour || a.ICC != "" {
			t.Errorf("%s replay: %+v", v.name, a)
		}
		// a blocked card: declined (05) with the decline ARPC and an APPLICATION BLOCK script MACed for this ARQC
		srv, _ = liveIssuer(t, v.pan, "BLOCKED")
		a = liveAuthorise(t, srv, AuthRequest{PAN: v.pan, AmountMinor: amount, EntryMode: "051", ICC: v.f55})
		want := tlvHex("91", v.decline) + tlvHex("72", tlvHex("9F18", "00000001")+tlvHex("86", "841E000008"+v.blockMAC))
		if a.Code != DoNotHonour || a.ICC != want {
			t.Errorf("%s blocked:\n got %s %s\nwant 05 %s", v.name, a.Code, a.ICC, want)
		}
		// the ARQC altered (another unpredictable number): refused
		srv, _ = liveIssuer(t, v.pan, "ACTIVE")
		ac, _ := parseChip(v.pan, v.f55)
		bad := bytes.Replace([]byte(v.f55), []byte("9F3704"+ac.UN), []byte("9F3704"+"0BADBAD0"), 1)
		if a := liveAuthorise(t, srv, AuthRequest{PAN: v.pan, AmountMinor: amount, EntryMode: "051", ICC: string(bad)}); a.Code != DoNotHonour || a.ICC != "" {
			t.Errorf("%s altered: %+v", v.name, a)
		}
	}
}

func TestLiveTrack2Codes(t *testing.T) {
	for _, v := range trackVectors {
		srv, _ := liveIssuer(t, v.pan, "ACTIVE")
		if a := liveAuthorise(t, srv, AuthRequest{PAN: v.pan, AmountMinor: 100, EntryMode: v.entryMode, Track2: v.track2}); a.Code != Approved {
			t.Errorf("%s: %+v", v.name, a)
		}
		// the last digit of the code changed
		n := len(v.track2) - 1
		switch v.name {
		case "magstripe CVV", "chip iCVV":
			n = len(v.pan) + 1 + 4 + 3 + 5 + 2
		case "contactless dCVV":
			n = len(v.pan) + 1 + 4 + 3 + 4 + 2
		}
		flip := map[byte]byte{'0': '1'}[v.track2[n]]
		if flip == 0 {
			flip = '0'
		}
		bad := v.track2[:n] + string(flip) + v.track2[n+1:]
		srv, _ = liveIssuer(t, v.pan, "ACTIVE")
		if a := liveAuthorise(t, srv, AuthRequest{PAN: v.pan, AmountMinor: 100, EntryMode: v.entryMode, Track2: bad}); a.Code != DoNotHonour {
			t.Errorf("%s altered (%s): %+v", v.name, bad, a)
		}
	}
}

// PIN CHANGE and PUT DATA scripts from the real module equal pyemv's commands for the same ARQC.
func TestLiveScriptsMatchPyemv(t *testing.T) {
	for _, v := range onlineVectors {
		amount, _ := strconv.ParseInt(v.amount, 10, 64)
		srv, i := liveIssuer(t, v.pan, "ACTIVE")
		ctx := context.Background()
		c, _ := i.Card(ctx, "card-live")
		c.ChipPINBlock = iso0UnderDevZPK(t, "1234", v.pan)
		c.PendingScripts = []string{"PUT_DATA:9F14:05", "PIN_CHANGE"}
		_ = i.store.PutCard(ctx, c)
		a := liveAuthorise(t, srv, AuthRequest{PAN: v.pan, AmountMinor: amount, EntryMode: "051", ICC: v.f55})
		want := tlvHex("91", v.approve) + tlvHex("72", tlvHex("9F18", "00000001")+tlvHex("86", "04DA9F140905"+v.putDataMAC)) +
			tlvHex("72", tlvHex("9F18", "00000002")+tlvHex("86", v.pinChange))
		if a.Code != Approved || a.ICC != want {
			t.Errorf("%s:\n got %s\nwant %s", v.name, a.ICC, want)
		}
	}
}

