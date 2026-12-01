package threedsserver

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

// A stub directory server: ARes C for the first AReq (or S when the requestor supports SPC), C again for an AReq #2
// without SPC support.
func stubDS(t *testing.T) (*httptest.Server, *[]map[string]any) {
	var got []map[string]any
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var q map[string]any
		_ = json.NewDecoder(r.Body).Decode(&q)
		got = append(got, q)
		st := "C"
		if q["threeDSRequestorSpcSupport"] == "Y" {
			st = "S"
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"messageType": "ARes", "transStatus": st, "acsTransID": "acs-" + q["threeDSServerTransID"].(string),
			"dsTransID": "ds-1", "acsURL": "http://acs/3ds/challenge", "spcTransData": map[string]any{"challenge": "AA"}, "webAuthnCredList": []any{}})
	})), &got
}

func TestChallengeResultArrivesByRReq(t *testing.T) {
	ds, got := stubDS(t)
	defer ds.Close()
	s := New(Config{DSURL: ds.URL, SelfURL: "http://3dss", PublicURL: "http://3ds.example"})
	v, err := s.Authenticate(Request{AcctNumber: "4375510000000015", CardExpiryDate: "3012", AmountMinor: 600000, MerchantName: "Shop"})
	if err != nil || v["transStatus"] != "C" || v["checkoutUrl"] == nil || v["creq"] == nil {
		t.Fatalf("ARes C: %v %v", err, v)
	}
	if a := (*got)[0]; a["deviceChannel"] != "02" || a["threeDSServerURL"] != "http://3dss/3dss/rreq" || a["notificationURL"] == nil {
		t.Fatalf("AReq %v", a)
	}
	id := v["threeDSServerTransID"].(string)
	res, _ := s.RReq(map[string]any{"messageType": "RReq", "threeDSServerTransID": id, "transStatus": "Y", "authenticationValue": "AAAB", "eci": "05"})
	if res["resultsStatus"] != "01" {
		t.Fatalf("RRes %v", res)
	}
	tx, _ := s.get(id)
	if tx.Status != "Y" || tx.CAVV != "AAAB" || tx.Via != "rreq" {
		t.Fatalf("after RReq %+v", tx)
	}
	if res, _ := s.RReq(map[string]any{"threeDSServerTransID": "unknown"}); res["resultsStatus"] != "03" {
		t.Fatal("RReq for an unknown transaction accepted")
	}
}

// Merchant-initiated SPC unavailable in the browser: AReq #2 without SPC support; the ACS's challenge (and later its
// RReq) come under AReq #2's own threeDSServerTransID, and still update the merchant's transaction.
func TestSPCFallbackToChallenge(t *testing.T) {
	ds, got := stubDS(t)
	defer ds.Close()
	s := New(Config{DSURL: ds.URL, SelfURL: "http://3dss", PublicURL: "http://3ds.example"})
	v, _ := s.Authenticate(Request{AcctNumber: "4375510000000015", CardExpiryDate: "3012", AmountMinor: 600000, MerchantName: "Shop", SPC: true})
	if v["transStatus"] != "S" || v["spc"] == nil {
		t.Fatalf("ARes S: %v", v)
	}
	id := v["threeDSServerTransID"].(string)
	v2, err := s.SPCAssertion(id, json.RawMessage(`{"fallback":true}`))
	if err != nil || v2["transStatus"] != "C" || v2["spc"] != nil || v2["creq"] == nil {
		t.Fatalf("fallback: %v %v", err, v2)
	}
	a2 := (*got)[1]
	if a2["threeDSRequestorSpcSupport"] != nil || a2["threeDSRequestorAuthenticationInfo"] != nil || a2["threeDSServerTransID"] == id {
		t.Fatalf("AReq #2 %v", a2)
	}
	s.RReq(map[string]any{"threeDSServerTransID": a2["threeDSServerTransID"], "transStatus": "Y", "authenticationValue": "AAAB", "eci": "05"})
	if tx, _ := s.get(id); tx.Status != "Y" || tx.Via != "rreq" {
		t.Fatalf("merchant's transaction after the RReq for AReq #2: %+v", tx)
	}
}
