package issuer

import (
	"context"
	"strings"
	"testing"
)

// Online chip and track 2 decisions with the fake module (issuer_test.go: every cryptogram but zeros verifies, the
// "ARPC" is the ARQC's first half, a script MAC is the command's INS eight times, CVV 123, iCVV 999, dCVV 777, CVC3 333).

func withATC(f55, atc string) string {
	i := strings.Index(f55, "9F3602")
	return f55[:i+6] + atc + f55[i+10:]
}

func presentCard(t *testing.T, pan string) (*Issuer, *fakeLedger, Card) {
	t.Helper()
	l := newLedger()
	l.balance[1] = 10_000_000
	st := NewMemStore()
	i := New("437551", l, fakeHSM{}, st)
	c := Card{ID: "card-cp", PAN: pan, MaskedPAN: Mask(pan), Expiry: "3112", Product: Debit, Account: 1, Status: "ACTIVE", Holder: "p"}
	if err := st.PutCard(context.Background(), c); err != nil {
		t.Fatal(err)
	}
	return i, l, c
}

func TestOnlineARQCApprovalCarriesTheARPC(t *testing.T) {
	ctx := context.Background()
	v := onlineVectors[1] // VISA_18: ARPC method 2
	i, _, c := presentCard(t, v.pan)
	a, err := i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 4999, Currency: "356", EntryMode: "051", ICC: v.f55})
	if err != nil || a.Code != Approved || a.State != "HELD" {
		t.Fatalf("%+v %v", a, err)
	}
	ac, _ := parseChip(v.pan, v.f55)
	if want := "9108" + ac.AC[:8] + "00800000"; a.ICC != want {
		t.Errorf("icc %s, want %s", a.ICC, want)
	}
	if a.Chip != "ARQC" || a.ATC != 0x22 {
		t.Errorf("%+v", a)
	}
	got, _ := i.Card(ctx, c.ID)
	if got.LastATC != 0x22 {
		t.Errorf("ATC not recorded: %d", got.LastATC)
	}
	// the same cryptogram again: a replay, declined without an ARPC (the card's counter was used)
	a, _ = i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 4999, Currency: "356", EntryMode: "051", ICC: v.f55})
	if a.Code != DoNotHonour || a.ICC != "" {
		t.Errorf("replay: %+v", a)
	}
	// the TC of the approved transaction clears (same ATC); a later TC with an old ATC does not
	first := strings.Replace(v.f55, "9F270180", "9F270140", 1)
	if _, err := i.ClearPresentment(ctx, mustHeld(t, i, ctx), 4999, withATC(first, "0021")); err == nil {
		t.Error("TC with an ATC below the last one cleared")
	}
}

func mustHeld(t *testing.T, i *Issuer, ctx context.Context) string {
	t.Helper()
	a, err := i.Authorise(ctx, AuthRequest{PAN: onlineVectors[1].pan, AmountMinor: 4999, CVV2: "123"})
	if err != nil || a.Code != Approved {
		t.Fatalf("%+v %v", a, err)
	}
	return a.ID
}

func TestOnlineTCOfTheApprovedTransactionClears(t *testing.T) {
	ctx := context.Background()
	v := onlineVectors[0] // VISA_10: method 1
	i, l, _ := presentCard(t, v.pan)
	a, _ := i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 125000, Currency: "356", EntryMode: "051", ICC: v.f55})
	ac, _ := parseChip(v.pan, v.f55)
	if a.Code != Approved || a.ICC != "9106"+ac.AC[:8]+"3030" {
		t.Fatalf("%+v", a)
	}
	tc := strings.Replace(v.f55, "9F270180", "9F270140", 1)
	cl, err := i.ClearPresentment(ctx, a.ID, 125000, tc)
	if err != nil || cl.State != "CLEARED" || cl.Chip != "TC" {
		t.Fatalf("%+v %v", cl, err)
	}
	if l.balance[1] != 10_000_000-125000 {
		t.Errorf("balance %d", l.balance[1])
	}
}

func TestOnlineDeclinesStillAnswerTheCard(t *testing.T) {
	ctx := context.Background()
	v := onlineVectors[2] // MASTERCARD_16
	i, l, c := presentCard(t, v.pan)
	ac, _ := parseChip(v.pan, v.f55)
	l.balance[1] = 100
	a, _ := i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 20000, EntryMode: "071", ICC: v.f55})
	if a.Code != Insufficient || a.ICC != "9106"+ac.AC[:8]+"3531" { // ARPC for "51"
		t.Fatalf("insufficient funds: %+v", a)
	}
	// a blocked card: the decline carries an APPLICATION BLOCK script; queued scripts go too, once
	if _, err := i.QueueScript(ctx, c.ID, ScriptRequest{Command: "PIN_UNBLOCK"}); err != nil {
		t.Fatal(err)
	}
	if _, err := i.QueueScript(ctx, c.ID, ScriptRequest{Command: "FORMAT_CARD"}); err == nil {
		t.Error("unknown script accepted")
	}
	if _, err := i.SetStatus(ctx, c.ID, "BLOCKED"); err != nil {
		t.Fatal(err)
	}
	a, _ = i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 20000, EntryMode: "071", ICC: withATC(v.f55, "0024")})
	want := "9106" + ac.AC[:8] + "3035" +
		"72" + "16" + "9F180400000001" + "860D" + "8424000008" + strings.Repeat("24", 8) +
		"72" + "16" + "9F180400000002" + "860D" + "841E000008" + strings.Repeat("1E", 8)
	if a.Code != DoNotHonour || a.ICC != want {
		t.Fatalf("blocked card:\n got %s\nwant %s", a.ICC, want)
	}
	got, _ := i.Card(ctx, c.ID)
	if len(got.PendingScripts) != 0 || got.LastATC != 0x24 {
		t.Errorf("scripts not delivered once / ATC: %+v", got)
	}
}

func TestOnlineRefusals(t *testing.T) {
	ctx := context.Background()
	v := onlineVectors[1]
	i, _, _ := presentCard(t, v.pan)
	ac, _ := parseChip(v.pan, v.f55)
	for name, r := range map[string]AuthRequest{
		"does not verify": {AmountMinor: 4999, ICC: strings.Replace(v.f55, ac.AC, "0000000000000000", 1)},
		"other amount":    {AmountMinor: 5000, ICC: v.f55},
		"a TC online":     {AmountMinor: 4999, ICC: strings.Replace(v.f55, "9F270180", "9F270140", 1)},
		"not TLV":         {AmountMinor: 4999, ICC: "9F26"},
	} {
		r.PAN, r.EntryMode = v.pan, "051"
		a, err := i.Authorise(ctx, r)
		if err != nil || a.Code != DoNotHonour || a.ICC != "" {
			t.Errorf("%s: %+v %v", name, a, err)
		}
	}
}

func TestTrack2Codes(t *testing.T) {
	ctx := context.Background()
	const visa, mc = "4375510000000001", "5413330089020011"
	for _, tc := range []struct {
		name, pan, mode, track, code string
	}{
		{"magstripe CVV", visa, "901", visa + "=31122010000012300000", Approved},
		{"magstripe wrong CVV", visa, "901", visa + "=31122010000012400000", DoNotHonour},
		{"chip iCVV", visa, "051", visa + "=31122010000099900000", Approved},
		{"stripe CVV in a chip read (counterfeit from the chip's track)", visa, "051", visa + "=31122010000012300000", DoNotHonour},
		{"chip iCVV on a swipe", visa, "901", visa + "=31122010000099900000", DoNotHonour},
		{"other expiry", visa, "901", visa + "=31102010000012300000", DoNotHonour},
		{"other card", visa, "901", "4375510000000002=31122010000012300000", DoNotHonour},
		{"dCVV", visa, "911", visa + "=3112201003077700000", Approved},
		{"dCVV replayed ATC", visa, "911", visa + "=3112201003077700000", DoNotHonour},
		{"dCVV wrong", visa, "911", visa + "=3112201003177800000", DoNotHonour},
		{"not digits", visa, "901", visa + "=3112201ABC", DoNotHonour},
	} {
		i, _, _ := presentCard(t, tc.pan)
		if strings.Contains(tc.name, "replayed") {
			if a, _ := i.Authorise(ctx, AuthRequest{PAN: tc.pan, AmountMinor: 100, EntryMode: tc.mode, Track2: tc.track}); a.Code != Approved {
				t.Fatalf("%s: first use %+v", tc.name, a)
			}
		}
		a, err := i.Authorise(ctx, AuthRequest{PAN: tc.pan, AmountMinor: 100, EntryMode: tc.mode, Track2: tc.track})
		if err != nil || a.Code != tc.code {
			t.Errorf("%s: %+v %v", tc.name, a, err)
		}
	}
	i, _, c := presentCard(t, mc)
	a, _ := i.Authorise(ctx, AuthRequest{PAN: mc, AmountMinor: 100, EntryMode: "911", Track2: mc + "=3112201000524711333"})
	got, _ := i.Card(ctx, c.ID)
	if a.Code != Approved || got.LastATC != 52 {
		t.Errorf("CVC3: %+v, last ATC %d", a, got.LastATC)
	}
	a, _ = i.Authorise(ctx, AuthRequest{PAN: mc, AmountMinor: 100, EntryMode: "911", Track2: mc + "=3112201000514711333"})
	if a.Code != DoNotHonour {
		t.Errorf("CVC3 with an older ATC: %+v", a)
	}
}

// Scripts wait for the card's result (9F5B): performed ones are done, failed ones go out again; PUT DATA replaces a
// queued value for the same tag; a PIN set queues a PIN CHANGE that is sent with the PIN encrypted for the card.
func TestScriptResultsAndPINChange(t *testing.T) {
	ctx := context.Background()
	v := onlineVectors[0]
	i, _, c := presentCard(t, v.pan)
	for _, q := range []ScriptRequest{{Command: "PUT_DATA", Tag: "9F14", Value: "03"}, {Command: "PUT_DATA", Tag: "9F14", Value: "05"}, {Command: "PIN_UNBLOCK"}} {
		if _, err := i.QueueScript(ctx, c.ID, q); err != nil {
			t.Fatal(q, err)
		}
	}
	for _, bad := range []ScriptRequest{{Command: "PUT_DATA", Tag: "5A", Value: "05"}, {Command: "PUT_DATA", Tag: "9F14", Value: "0505"}, {Command: "PIN_CHANGE"}} {
		if _, err := i.QueueScript(ctx, c.ID, bad); err == nil {
			t.Errorf("accepted %+v", bad)
		}
	}
	if err := i.SetPIN(ctx, c.ID, "41234"); err != nil {
		t.Fatal(err)
	}
	a, _ := i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 125000, EntryMode: "051", ICC: v.f55})
	ac, _ := parseChip(v.pan, v.f55)
	want := "9106" + ac.AC[:8] + "3030" +
		"72" + "17" + "9F180400000001" + "860E" + "04DA9F140905" + strings.Repeat("DA", 8) +
		"72" + "16" + "9F180400000002" + "860D" + "8424000008" + strings.Repeat("24", 8) +
		"72" + "26" + "9F180400000003" + "861D" + "8424000218" + strings.Repeat("E", 32) + strings.Repeat("24", 8)
	if a.Code != Approved || a.ICC != want {
		t.Fatalf("\n got %s\nwant %s", a.ICC, want)
	}
	got, _ := i.Card(ctx, c.ID)
	if len(got.PendingScripts) != 0 || len(got.SentScripts) != 3 || got.ChipPINBlock == "" {
		t.Fatalf("%+v", got)
	}
	// the next transaction reports: PUT DATA performed, PIN UNBLOCK failed, PIN CHANGE performed
	next := withATC(v.f55, "0030") + "9F5B0F" + "2000000001" + "1100000002" + "2000000003"
	a, _ = i.Authorise(ctx, AuthRequest{PAN: v.pan, AmountMinor: 125000, EntryMode: "051", ICC: next})
	got, _ = i.Card(ctx, c.ID)
	if got.ChipPINBlock != "" || len(got.ScriptLog) != 3 || got.ScriptLog[1].Result != "FAILED" || got.ScriptLog[0].Command != "PUT_DATA:9F14:05" {
		t.Fatalf("results: %+v", got)
	}
	// the failed PIN UNBLOCK went out again in that answer, with a new identifier
	if !strings.Contains(a.ICC, "9F180400000004860D8424000008") || got.SentScripts["00000004"] != "PIN_UNBLOCK" {
		t.Errorf("retry: %s %+v", a.ICC, got.SentScripts)
	}
}
