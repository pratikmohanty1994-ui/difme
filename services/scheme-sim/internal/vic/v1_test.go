package vic_test

import (
	"testing"
	"time"
)

// The v1 flow with payloads shaped like Visa's toolkit builders (visa/ai apps/shared-utils/payload-builders): enrol the
// card, create the instruction with agent-attested device authentication (method 02, results 01), retrieve a credential
// (transactionData array), confirm it (paymentConfirmationData), then cancel.
func TestV1FlowAsVisasToolkitSendsIt(t *testing.T) {
	w := newWorld(t)
	tok, _ := w.enrolled("4375510000000015", "cons-1")
	app := map[string]any{"ipAddress": "203.0.113.7", "userAgent": "TW96aWxsYQ", "applicationName": "Agentic Commerce Application", "countryCode": "IN", "clientDeviceId": "dev-1",
		"deviceData": map[string]string{"type": "Mobile", "manufacturer": "Apple", "brand": "Apple", "model": "iPhone 16 Pro Max"}}
	assurance := func() []any {
		return []any{map[string]any{"verificationType": "DEVICE", "verificationEntity": "10", "verificationEvents": []string{"01", "02"},
			"verificationMethod": "02", "verificationResults": "01", "verificationTimestamp": "1800000000"}}
	}
	mandate := map[string]any{"mandateId": "m-1", "preferredMerchantName": "Best Buy", "merchantCategory": "Electronics", "merchantCategoryCode": "5732",
		"declineThreshold": map[string]string{"amount": "800.00", "currencyCode": "INR"}, "effectiveUntilTime": "1810000000", "quantity": "1", "description": "Phone"}

	instr := map[string]any{"client": w.client("credential-request"), "clientReferenceId": "c-1", "appInstance": app, "consumerId": "cons-1",
		"tokenId": tok, "assuranceData": assurance(), "mandates": []any{mandate}, "consumerPrompt": "Purchase authorization mandate"}
	if code, _ := w.call("POST", "/vacp/v1/instructions", instr); code != 409 {
		t.Fatalf("instruction before card enrolment: %d", code)
	}
	w.ok("POST", "/vacp/v1/cards", map[string]any{"client": map[string]string{"externalClientId": trid, "externalAppId": "difme-test"}, "clientReferenceId": "c-0", "appInstance": app,
		"consumer":                map[string]any{"consumerId": "cons-1", "countryCode": "IN", "languageCode": "en", "consumerIdentities": []any{map[string]string{"identityType": "USER_NAME", "identityValue": "cons-1"}}},
		"enrollmentReferenceData": map[string]string{"enrollmentReferenceId": tok, "enrollmentReferenceType": "TOKEN_REFERENCE_ID", "enrollmentReferenceProvider": "VTS"},
		"consentData":             []any{map[string]any{"id": "consent-1", "type": "PERSONALIZATION", "source": "CLIENT", "acceptedTime": "1800000000", "effectiveUntil": "1830000000"}}})
	instr["client"] = w.client("credential-request")
	created := w.ok("POST", "/vacp/v1/instructions", instr)
	id := created["instructionId"].(string)
	if created["status"] != "ACTIVE" || created["payload"] != nil {
		t.Fatalf("v1 instruction: %v", created)
	}
	// an open-source agent can't attest device authentication on its own
	open := map[string]any{"externalClientId": trid, "externalAppId": "difme-test", "agent": map[string]any{"agentId": "11111111111"}}
	if code, _ := w.call("POST", "/vacp/v1/instructions", map[string]any{"client": open, "clientReferenceId": "c-2", "appInstance": app, "consumerId": "cons-1",
		"tokenId": tok, "assuranceData": assurance(), "mandates": []any{mandate}}); code != 401 {
		t.Fatalf("open-source agent attesting: %d", code)
	}
	tx := func(ref, amount string) map[string]any {
		return map[string]any{"client": w.client("credential-request"), "clientReferenceId": "c-" + ref, "tokenId": tok, "transactionData": []any{map[string]any{
			"transactionType": "PURCHASE", "transactionReferenceId": ref, "merchantName": "Best Buy", "merchantCountryCode": "IN", "merchantUrl": "https://www.bestbuy.example",
			"transactionAmount": map[string]string{"transactionCurrencyCode": "INR", "transactionAmount": amount}}}}
	}
	got := w.ok("POST", "/vacp/v1/instructions/"+id+"/credentials", tx("r1", "710"))
	token, crypto := cred(got)
	if _, err := w.svc.Authorize(token, crypto, "Best Buy", "", 71000); err != nil {
		t.Fatalf("authorise: %v", err)
	}
	if code, _ := w.call("POST", "/vacp/v1/instructions/"+id+"/credentials", tx("r2", "100")); code != 403 {
		t.Fatalf("710 + 100 > 800 must be declined: %d", code)
	}
	w.ok("POST", "/vacp/v1/instructions/"+id+"/confirmations", map[string]any{"client": w.client("confirmation-request"), "clientReferenceId": "f-1",
		"confirmationData": []any{map[string]any{"transactionReferenceId": "r1", "paymentConfirmationData": map[string]any{"transactionType": "PURCHASE",
			"transactionStatus": "APPROVED", "transactionTimestamp": "1800000100", "responseCode": "00", "authorizationCode": "AUTH-1",
			"retrievalReferenceNumber": "RRN-1", "systemTraceAuditNumber": "STAN-1", "cardEntryMode": "ECOMMERCE",
			"transactionAmount": map[string]string{"transactionAmount": "710", "transactionCurrencyCode": "INR"}}}}})
	// update = replace the intent, with a fresh approval: a higher budget, then the next purchase fits
	mandate["declineThreshold"] = map[string]string{"amount": "1000.00", "currencyCode": "INR"}
	if code, _ := w.call("PUT", "/vacp/v1/instructions/"+id, map[string]any{"client": w.client("credential-request"), "clientReferenceId": "c-3", "appInstance": app,
		"tokenId": tok, "consumerId": "cons-1", "assuranceData": assurance(), "mandates": []any{mandate}}); code != 400 {
		t.Fatalf("an updated mandate under its old id: %d", code)
	}
	mandate["mandateId"] = "m-2"
	w.now = w.now.Add(time.Minute)
	w.ok("PUT", "/vacp/v1/instructions/"+id, map[string]any{"client": w.client("credential-request"), "clientReferenceId": "c-3", "appInstance": app,
		"tokenId": tok, "consumerId": "cons-1", "assuranceData": assurance(), "mandates": []any{mandate}})
	w.ok("POST", "/vacp/v1/instructions/"+id+"/credentials", tx("r3", "100"))
	w.ok("POST", "/vacp/v1/instructions/"+id+"/confirmations", map[string]any{"client": w.client("confirmation-request"), "clientReferenceId": "f-2",
		"confirmationData": []any{map[string]any{"transactionReferenceId": "r3", "paymentConfirmationData": map[string]any{"transactionType": "PURCHASE", "transactionStatus": "CANCELLED",
			"transactionTimestamp": "1800000200", "transactionAmount": map[string]string{"transactionAmount": "100", "transactionCurrencyCode": "INR"}}}}})
	if out := w.ok("PUT", "/vacp/v1/instructions/"+id+"/cancel", map[string]any{"client": w.client("cancel-request"), "clientReferenceId": "c-4",
		"appInstance": app, "assuranceData": assurance()}); out["instructionId"] != id {
		t.Fatalf("cancel: %v", out)
	}
}

func TestVTSProvisionInOneCallStatusAndDelete(t *testing.T) {
	w := newWorld(t)
	pt := w.ok("POST", "/vts/provisionedTokens", map[string]any{"clientAppID": trid, "consumerId": "cons-7",
		"encryptedPaymentInstrument": map[string]any{"accountNumber": "4375510000000015", "expirationDate": map[string]string{"month": "12", "year": "2030"}}})
	id := pt["vProvisionedTokenID"].(string)
	if st := w.ok("GET", "/vts/provisionedTokens/"+id, nil); st["status"] != "ACTIVE" || st["deviceBound"] != false {
		t.Fatalf("status %v", st)
	}
	w.ok("PUT", "/vts/provisionedTokens/"+id+"/delete", nil)
	if code, _ := w.call("POST", "/vts/provisionedTokens/"+id+"/deviceBinding", map[string]any{"intent": "FIDO"}); code != 404 {
		t.Fatalf("deleted token still usable: %d", code)
	}
}
