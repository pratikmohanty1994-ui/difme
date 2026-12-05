package adapter

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestTerminalApply(t *testing.T) {
	var calls []map[string]string
	hsm := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in map[string]string
		_ = json.NewDecoder(r.Body).Decode(&in)
		in["path"] = r.URL.Path
		calls = append(calls, in)
		switch r.URL.Path {
		case "/v1/p2pe/decrypt":
			_ = json.NewEncoder(w).Encode(map[string]string{"data": hex.EncodeToString([]byte("4375510000000001=31122010000012300000"))})
		case "/v1/pin/dukpt-aes-to-zpk":
			_ = json.NewEncoder(w).Encode(map[string]string{"pinBlock": "0123456789ABCDEF"})
		default:
			w.WriteHeader(400)
		}
	}))
	defer hsm.Close()
	term := NewTerminal(hsm.URL, "", "")
	a := AuthRequest{AmountMinor: 1, KSN: "FFFF00010000000100000001", EncryptedTrack2: "AA", PINBlock: "BB"}
	if err := term.Apply(context.Background(), &a); err != nil {
		t.Fatal(err)
	}
	if a.PAN != "4375510000000001" || a.Expiry != "3112" || a.Track2 != "4375510000000001=31122010000012300000" || a.PINBlock != "0123456789ABCDEF" || a.KSN != "" || a.EncryptedTrack2 != "" {
		t.Fatalf("%+v", a)
	}
	if calls[1]["pan"] != "4375510000000001" || calls[1]["zpk"] != "zpk-acq" || calls[0]["bdk"] != "bdk-aes" {
		t.Fatalf("calls %v", calls)
	}
	// a PAN that is not the card's
	b := AuthRequest{PAN: "4000000000000002", KSN: "FFFF00010000000100000001", EncryptedTrack2: "AA"}
	if err := term.Apply(context.Background(), &b); !errors.Is(err, ErrTerminal) {
		t.Fatal(err)
	}
	// encrypted data without a KSN, and a KSN without a module
	if err := term.Apply(context.Background(), &AuthRequest{EncryptedTrack2: "AA"}); !errors.Is(err, ErrTerminal) {
		t.Fatal(err)
	}
	var none *Terminal
	if err := none.Apply(context.Background(), &AuthRequest{KSN: "00"}); !errors.Is(err, ErrTerminal) {
		t.Fatal(err)
	}
	if err := none.Apply(context.Background(), &AuthRequest{PAN: "1"}); err != nil {
		t.Fatal(err)
	}
}
