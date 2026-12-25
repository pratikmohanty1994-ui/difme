package issuer

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"
)

// The network learns a kept PAN's new expiry too: agents' enrollments answer the ACS with it.
func TestTheNetworkLearnsANewExpiry(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			now := time.Date(2026, 11, 23, 10, 0, 0, 0, time.UTC)
			i := New("437551", newLedger(), expiryHSM{}, st)
			i.now = func() time.Time { return now }
			var told []string
			i.MoveTokens = func(_ context.Context, from, to, expiry string) error {
				told = append(told, from+">"+to+" "+expiry)
				return nil
			}
			a, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p"})
			now = now.AddDate(4, 11, 0)
			b, err := i.Renew(ctx, a.ID, RenewRequest{Reason: Renewal})
			if err != nil || !b.SamePAN {
				t.Fatalf("%v %+v", err, b.Card)
			}
			if _, err := i.Renew(ctx, a.ID, RenewRequest{Reason: Replacement}); err != nil { // damaged on its way: nothing new
				t.Fatal(err)
			}
			for range 2 {
				if err := i.SyncTokens(ctx); err != nil {
					t.Fatal(err)
				}
			}
			if want := []string{a.PANFull + ">" + a.PANFull + " " + b.Card.Expiry}; b.Card.Expiry == a.Expiry || !slices.Equal(told, want) {
				t.Fatalf("told %v, want %v", told, want)
			}
		})
	}
}

// An agent or a shop pays with a token of the new card while the cardholder still holds the old one: it goes on working.
func TestATokenPaymentLeavesTheOldCardValid(t *testing.T) {
	i, _, _ := renewSetup(t, time.Date(2026, 11, 23, 10, 0, 0, 0, time.UTC))
	i.NewPANOnRenewal = map[string]bool{Debit: true}
	ctx := context.Background()
	a, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p"})
	b, err := i.Renew(ctx, a.ID, RenewRequest{Reason: Replacement})
	if err != nil {
		t.Fatal(err)
	}
	pay := func(r AuthRequest) string {
		t.Helper()
		r.AmountMinor, r.Currency = 100, "356"
		au, err := i.Authorise(ctx, r)
		if err != nil {
			t.Fatal(err)
		}
		return au.Code
	}
	if rc := pay(AuthRequest{PAN: b.PANFull, NetworkToken: true}); rc != "00" {
		t.Fatalf("the token: %s", rc)
	}
	if rc := pay(AuthRequest{PAN: a.PANFull, Expiry: a.Expiry, CVV2: a.CVV2}); rc != "00" {
		t.Fatalf("the card in the cardholder's hand: %s", rc)
	}
	if rc := pay(AuthRequest{PAN: b.PANFull, Expiry: b.Card.Expiry, CVV2: b.CVV2}); rc != "00" {
		t.Fatalf("the new card: %s", rc)
	}
	if rc := pay(AuthRequest{PAN: a.PANFull, Expiry: a.Expiry, CVV2: a.CVV2}); rc == "00" {
		t.Fatal("the old card still pays after the new one was used")
	}
}

func TestCardholdersAreToldAboutNewCards(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			now := time.Date(2026, 11, 23, 10, 0, 0, 0, time.UTC)
			i := New("437551", newLedger(), expiryHSM{}, st)
			i.now = func() time.Time { return now }
			i.MoveTokens = func(context.Context, string, string, string) error { return nil }
			away := true
			var got []Notice
			i.Notify = func(_ context.Context, n Notice) error {
				if away {
					return errors.New("away")
				}
				got = append(got, n)
				return nil
			}
			send := func() {
				t.Helper()
				for range 2 { // once each
					if err := i.SendNotices(ctx); err != nil {
						t.Fatal(err)
					}
				}
			}
			a, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p", Email: "p@example.com"})
			topic, err := i.PushTopic(ctx, a.ID)
			if err != nil || !regexp.MustCompile(`^difme-card-[A-Z2-7]{26}$`).MatchString(topic) {
				t.Fatalf("%v", err)
			}
			b, err := i.Renew(ctx, a.ID, RenewRequest{Reason: LostStolen})
			if err != nil {
				t.Fatal(err)
			}
			if i.SendNotices(ctx) == nil {
				t.Fatal("no error while the message can't go out")
			}
			away = false
			send()
			if len(got) != 1 || got[0].Topic != topic || got[0].Email != "p@example.com" {
				t.Fatalf("lost card: %+v", got)
			}
			for _, w := range []string{"ending " + a.PANFull[12:], "ending " + b.PANFull[12:], "old card is closed", "Choose a PIN", "Shops and agents"} {
				if !strings.Contains(got[0].Text, w) {
					t.Errorf("%q not in %q", w, got[0].Text)
				}
			}
			if strings.Contains(got[0].Text, b.PANFull) || strings.Contains(got[0].Text, a.PANFull) {
				t.Fatal("a card number in the message")
			}
			// years later the same card is renewed with its number: they are not told that it replaces the lost one again
			now, got = now.AddDate(4, 11, 0), nil
			if _, err := i.Renew(ctx, b.ID, RenewRequest{Reason: Renewal}); err != nil {
				t.Fatal(err)
			}
			send()
			if len(got) != 1 || got[0].Topic != topic || !strings.Contains(got[0].Text, "number and PIN stay") ||
				!strings.Contains(got[0].Text, "works until") || strings.Contains(got[0].Text, a.PANFull[12:]) {
				t.Fatalf("renewal: %+v", got)
			}
			// replaced twice before anybody could be told: one message, about the last card
			got = nil
			c, _ := i.Renew(ctx, b.ID, RenewRequest{Reason: LostStolen})
			d, err := i.Renew(ctx, c.ID, RenewRequest{Reason: LostStolen})
			if err != nil {
				t.Fatal(err)
			}
			send()
			if len(got) != 1 || !strings.Contains(got[0].Text, "one ending "+d.PANFull[12:]) || got[0].Topic != topic ||
				!strings.Contains(got[0].Text, "card ending "+b.PANFull[12:]) {
				t.Fatalf("twice: %+v", got)
			}
		})
	}
}

// relay is an SMTP server that answers RCPT with rcpt and hands over what it was given.
func relay(t *testing.T, rcpt string) (string, chan string) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = l.Close() })
	mails := make(chan string, 4)
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			r, all, data := bufio.NewReader(c), "", false
			_, _ = io.WriteString(c, "220 relay\r\n")
			for {
				line, err := r.ReadString('\n')
				if err != nil {
					break
				}
				all += line
				switch {
				case data && line == ".\r\n":
					data = false
					mails <- all
					_, _ = io.WriteString(c, "250 ok\r\n")
				case data:
				case strings.HasPrefix(line, "DATA"):
					data = true
					_, _ = io.WriteString(c, "354 go\r\n")
				case strings.HasPrefix(line, "RCPT"):
					_, _ = io.WriteString(c, rcpt+"\r\n")
				case strings.HasPrefix(line, "QUIT"):
					_, _ = io.WriteString(c, "221 bye\r\n")
				default:
					_, _ = io.WriteString(c, "250 ok\r\n")
				}
			}
			_ = c.Close()
		}
	}()
	return l.Addr().String(), mails
}

func TestChannels(t *testing.T) {
	var pushes []string
	status := 200
	push := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		pushes = append(pushes, r.URL.Path+" "+r.Header.Get("Title")+" "+string(b))
		w.WriteHeader(status)
	}))
	defer push.Close()
	ctx := context.Background()
	good, mails := relay(t, "250 ok")
	full, _ := relay(t, "452 later")
	refuses, _ := relay(t, "550 no such user")
	n := Notice{Card: "card-1", Topic: "difme-card-SECRET", Email: "p@example.com", Mobile: "+910000000000", Title: "Your new DIFME card", Text: "hello"}
	d := Channels{NtfyURL: push.URL, SMTPAddr: good, From: "cards@difme.local", SMSDomain: "sms.difme.local"}
	if err := d.Notify(ctx, n); err != nil || !slices.Equal(pushes, []string{"/difme-card-SECRET Your new DIFME card hello"}) {
		t.Fatalf("%v %v", err, pushes)
	}
	if m := <-mails; !strings.Contains(m, "RCPT TO:<p@example.com>") || !strings.Contains(m, "hello") {
		t.Fatal(m)
	}
	n.Email = ""
	status = 500 // mailed: not sent again for the push's sake
	if err := d.Notify(ctx, n); err != nil {
		t.Fatal(err)
	}
	if m := <-mails; !strings.Contains(m, "RCPT TO:<+910000000000@sms.difme.local>") {
		t.Fatal(m)
	}
	n.Mobile = ""
	if err := d.Notify(ctx, n); err == nil {
		t.Fatal("only the push, and it failed")
	}
	status, pushes, n.Email = 200, nil, "p@example.com"
	d.SMTPAddr = full
	if err := d.Notify(ctx, n); err == nil || len(pushes) != 0 {
		t.Fatalf("the relay can't take it now: %v %v", err, pushes)
	}
	d.SMTPAddr = refuses
	if err := d.Notify(ctx, n); err != nil || len(pushes) != 1 {
		t.Fatalf("an address refused for good: %v %v", err, pushes)
	}
}
