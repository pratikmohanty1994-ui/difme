package issuer

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPushTopic(t *testing.T) {
	for name, st := range testStores(t) {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			i := New("437551", newLedger(), expiryHSM{}, st)
			h := Handler(i)
			get := func(path string) string {
				t.Helper()
				w := httptest.NewRecorder()
				h.ServeHTTP(w, httptest.NewRequest("GET", path, nil))
				if w.Code != 200 {
					t.Fatalf("%s: %d %s", path, w.Code, w.Body)
				}
				return w.Body.String()
			}
			topic := func(card string) string {
				t.Helper()
				var a struct{ Topic string }
				if err := json.Unmarshal([]byte(get("/v1/cards/"+card+"/push-topic")), &a); err != nil || len(a.Topic) < 30 {
					t.Fatalf("%v %q", err, a.Topic)
				}
				return a.Topic
			}
			a, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "p"})
			b, _ := i.Issue(ctx, IssueRequest{Product: Debit, Account: 1, Holder: "q"})
			if topic(a.ID) == topic(b.ID) || strings.Contains(topic(a.ID), a.PANFull[12:]) {
				t.Fatal("a topic that another card has, or that gives the card away")
			}
			// the ACS gets it with the card it looks up by number; whoever looks at the card by id does not
			if !strings.Contains(get("/v1/cards/"+a.PANFull), `"pushTopic":"`+topic(a.ID)+`"`) || strings.Contains(get("/v1/cards/"+a.ID), topic(a.ID)) {
				t.Fatal("topic missing for the ACS, or shown to an operator")
			}
			// a card from before topics were stored gets one, and keeps it; its successor has the same
			old, _ := i.store.Card(ctx, b.ID)
			old.PushTopic = ""
			if err := i.store.PutCard(ctx, old); err != nil {
				t.Fatal(err)
			}
			r, err := i.Renew(ctx, b.ID, RenewRequest{Reason: LostStolen})
			if err != nil {
				t.Fatal(err)
			}
			if topic(r.ID) != topic(b.ID) || topic(b.ID) != topic(b.ID) {
				t.Fatal("the app listens elsewhere after a replacement")
			}
			old, _ = i.store.Card(ctx, a.ID)
			old.PushTopic = ""
			if err := i.store.PutCard(ctx, old); err != nil {
				t.Fatal(err)
			}
			if !strings.Contains(get("/v1/cards/"+a.PANFull), topic(a.ID)) {
				t.Fatal("two topics for an older card")
			}
		})
	}
}

func TestPushErrorHidesTheTopic(t *testing.T) {
	err := Channels{NtfyURL: "http://127.0.0.1:1"}.Notify(context.Background(), Notice{Topic: "difme-card-SECRET", Text: "x"})
	if err == nil || strings.Contains(err.Error(), "SECRET") {
		t.Fatal(err)
	}
}
