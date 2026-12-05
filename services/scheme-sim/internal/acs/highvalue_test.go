package acs_test

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acs"
)

const highValue = 2_00_000_00 // INR 2,00,000 in paise: above the default high-value limit (INR 1,00,000)

// Above the high-value limit: an information screen (07) restating the purchase, then a multi-select (03) of the
// card's passcode channels; the same code goes to each chosen channel.
func TestHighValueInformationThenMultiSelect(t *testing.T) {
	w := newWorld(t, acs.Alert)
	ctx := context.Background()
	res, _ := w.acs.Authenticate(ctx, areq(twoPAN, highValue))
	if res.TransStatus != "C" || res.ACSRenderingType == nil || res.ACSRenderingType.Template != "07" || w.otp.last != "" {
		t.Fatalf("%+v %+v", res, res.ACSRenderingType)
	}
	creq := acs.CReq{MessageType: "CReq", MessageVersion: "2.3.1", ThreeDSServerTransID: "srv-1", ACSTransID: res.ACSTransID}
	cres, _ := w.acs.Challenge(ctx, creq)
	if cres.ACSUIType != "07" || !strings.Contains(cres.ChallengeInfoText, "INR 200000.00 to Shop") || cres.ChallengeCompletionInd != "N" {
		t.Fatalf("information screen: %+v", cres)
	}
	creq.ChallengeNoEntry = "Y"
	cres, _ = w.acs.Challenge(ctx, creq)
	if cres.ACSUIType != "03" || len(cres.ChallengeSelectInfo) != 2 || w.otp.last != "" {
		t.Fatalf("multi-select screen: %+v", cres)
	}
	creq.ChallengeNoEntry = ""
	for _, bad := range []string{"", "sms,fax", " , "} { // nothing chosen, or a channel the card doesn't have: asked again
		creq.ChallengeDataEntry = bad
		if cres, _ = w.acs.Challenge(ctx, creq); cres.ACSUIType != "03" || len(w.otp.all) != 0 {
			t.Fatalf("entry %q: %+v sends=%v", bad, cres, w.otp.all)
		}
	}
	creq.ChallengeDataEntry = "sms,email,sms"
	cres, _ = w.acs.Challenge(ctx, creq)
	code := w.otp.last
	if cres.ACSUIType != "01" || len(w.otp.all) != 2 || w.otp.all[0] != "sms:"+code || w.otp.all[1] != "email:"+code {
		t.Fatalf("after choosing both: %+v sends=%v", cres, w.otp.all)
	}
	creq.ChallengeDataEntry, creq.ResendChallenge = "", "Y" // a resend goes to the same channels, with a new code
	w.acs.Challenge(ctx, creq)
	if len(w.otp.all) != 4 || w.otp.all[2] != "sms:"+w.otp.last || w.otp.all[3] != "email:"+w.otp.last || w.otp.last == code {
		t.Fatalf("resend: %v", w.otp.all)
	}
	creq.ResendChallenge, creq.ChallengeDataEntry = "", w.otp.last
	if cres, _ = w.acs.Challenge(ctx, creq); cres.TransStatus != "Y" {
		t.Fatalf("%+v", cres)
	}
	if rr := w.rreqs.got[0]; rr.TransStatus != "Y" || rr.AuthenticationValue == "" || rr.AuthenticationType != acs.AuthOTP {
		t.Fatalf("%+v", rr)
	}
}

// One passcode channel: the information screen, then the code; cancelling at the information screen gives N.
func TestHighValueSingleChannelAndCancel(t *testing.T) {
	w := newWorld(t, acs.Alert)
	ctx := context.Background()
	res, _ := w.acs.Authenticate(ctx, areq(pan, highValue))
	creq := acs.CReq{MessageType: "CReq", MessageVersion: "2.3.1", ThreeDSServerTransID: "srv-1", ACSTransID: res.ACSTransID, ChallengeNoEntry: "Y"}
	if cres, _ := w.acs.Challenge(ctx, creq); cres.ACSUIType != "01" || len(w.otp.all) != 1 {
		t.Fatalf("%+v sends=%v", cres, w.otp.all)
	}
	creq.ChallengeNoEntry, creq.ChallengeDataEntry = "", w.otp.last
	if cres, _ := w.acs.Challenge(ctx, creq); cres.TransStatus != "Y" {
		t.Fatalf("%+v", cres)
	}

	res, _ = w.acs.Authenticate(ctx, areq(twoPAN, highValue))
	creq = acs.CReq{MessageType: "CReq", MessageVersion: "2.3.1", ThreeDSServerTransID: "srv-1", ACSTransID: res.ACSTransID, ChallengeCancel: "01"}
	if cres, _ := w.acs.Challenge(ctx, creq); cres.TransStatus != "N" || cres.ChallengeCompletionInd != "Y" {
		t.Fatalf("cancel: %+v", cres)
	}
	// at or below the limit: single-select as before
	res, _ = w.acs.Authenticate(ctx, areq(twoPAN, 1_00_000_00))
	if res.ACSRenderingType == nil || res.ACSRenderingType.Template != "02" {
		t.Fatalf("at the limit: %+v", res.ACSRenderingType)
	}
}

// The browser page renders the information screen as a Continue button and the multi-select as checkboxes; ticked
// boxes arrive as one comma-separated challengeDataEntry.
func TestBrowserHighValuePages(t *testing.T) {
	w := newWorld(t, acs.Alert)
	srv := httptest.NewServer(w.acs.Handler())
	defer srv.Close()
	q := areq(twoPAN, highValue)
	q.NotificationURL = "https://merchant.example/3ds/notify"
	res, _ := w.acs.Authenticate(context.Background(), q)
	creq, _ := json.Marshal(acs.CReq{MessageType: "CReq", MessageVersion: "2.3.1", ThreeDSServerTransID: "srv-1", ACSTransID: res.ACSTransID})
	post := func(form url.Values) string {
		r, err := http.PostForm(srv.URL+"/3ds/challenge", form)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(r.Body)
		if r.StatusCode != 200 {
			t.Fatalf("%d %s", r.StatusCode, b)
		}
		return string(b)
	}
	base := url.Values{"acsTransID": {res.ACSTransID}, "threeDSServerTransID": {"srv-1"}, "messageVersion": {"2.3.1"}, "threeDSSessionData": {"s"}}
	html := post(url.Values{"creq": {base64.RawURLEncoding.EncodeToString(creq)}, "threeDSSessionData": {"s"}})
	if !strings.Contains(html, `name="challengeNoEntry" value="Y"`) || !strings.Contains(html, "Large purchase") {
		t.Fatalf("information page: %s", html)
	}
	f := url.Values{}
	for k, v := range base {
		f[k] = v
	}
	f.Set("challengeNoEntry", "Y")
	html = post(f)
	if strings.Count(html, `type="checkbox" name="challengeDataEntry"`) != 2 {
		t.Fatalf("multi-select page: %s", html)
	}
	f = url.Values{"challengeDataEntry": {"sms", "email"}}
	for k, v := range base {
		f[k] = v
	}
	post(f)
	if len(w.otp.all) != 2 {
		t.Fatalf("sends: %v", w.otp.all)
	}
}
