// shop-agent is an AI shopping agent for the cluster checks (ADR-030 steps 5–6): it buys at "DIFME shop" with
// credentials from DIFME's agent PSP inside a mandate the cardholder approved, signing every request to the merchant
// (RFC 9421 / Web Bot Auth, its key in the card network's agent registry). Flows: UCP checkout, ACP delegate payment
// (completed through UCP), MPP (HTTP 402). Prints one JSON line per step and a summary.
//
//	shop-agent -scheme http://scheme-sim.card-network.svc:8080 -psp http://agent-psp.agent-psp.svc:8080 -psp-key <apiKey>
//	           -agent <agentId> -mandate <mandateId> -shop http://shop.merchant.svc:8080
package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/webbotauth"
)

var (
	scheme   = flag.String("scheme", "http://scheme-sim.card-network.svc:8080", "the card network (agent registry)")
	psp      = flag.String("psp", "http://agent-psp.agent-psp.svc:8080", "the agent PSP")
	pspKey   = flag.String("psp-key", "", "the agent's API key at the PSP")
	agentID  = flag.String("agent", "", "the agent's id at the PSP")
	mandate  = flag.String("mandate", "", "the cardholder's mandate")
	shopURL  = flag.String("shop", "http://shop.merchant.svc:8080", "the merchant")
	merchant = flag.String("merchant", "DIFME shop", "merchant name (the mandate's)")
	mid      = flag.String("merchant-id", "HYPERSWITCH", "merchant id as the acquirer presents it")
	expect   = flag.String("expect-refused", "", "instead of buying: register the key, send one signed request and expect this refusal code (e.g. agent_paused)")
	priv     ed25519.PrivateKey
	client   = &http.Client{Timeout: 40 * time.Second}
)

func out(v map[string]any) { b, _ := json.Marshal(v); fmt.Println(string(b)) }

func do(method, url string, body any, sign bool, hdr map[string]string) (int, map[string]any, http.Header) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, url, rd)
	req.Header.Set("Content-Type", "application/json")
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	if sign {
		webbotauth.SignWith(req, priv, webbotauth.Options{Tag: "agent-payer-auth", SignatureAgent: *scheme + "/.well-known/http-message-signatures-directory"}, time.Now())
	}
	r, err := client.Do(req)
	if err != nil {
		return 0, map[string]any{"error": err.Error()}, nil
	}
	defer r.Body.Close()
	var m map[string]any
	_ = json.NewDecoder(r.Body).Decode(&m)
	return r.StatusCode, m, r.Header
}

func credential(amount, channel string) (int, map[string]any) {
	c, m, _ := do("POST", *psp+"/v1/mandates/"+*mandate+"/credentials", map[string]any{"merchant": *merchant, "merchantId": *mid, "amount": amount,
		"channel": channel}, false, map[string]string{"Authorization": "Bearer " + *pspKey})
	return c, m
}

func instrument(c map[string]any) map[string]any {
	return map[string]any{"type": "network_token", "token": c["token"], "exp_month": c["tokenExpirationMonth"], "exp_year": c["tokenExpirationYear"],
		"cryptogram": c["cryptogram"], "eci": c["eci"]}
}

func main() {
	flag.Parse()
	var pub ed25519.PublicKey
	pub, priv, _ = ed25519.GenerateKey(rand.Reader)
	der, _ := x509.MarshalPKIXPublicKey(pub)
	code, _, _ := do("POST", *scheme+"/vars/v1/agents", map[string]any{"agentId": *agentID, "keyId": "web-" + webbotauth.Thumbprint(pub)[:8], "alg": "Ed25519",
		"publicKey": base64.StdEncoding.EncodeToString(der)}, false, nil)
	out(map[string]any{"step": "agent key in the network's registry", "status": code})
	ok := true
	if *expect != "" {
		// the merchant's key directory refreshes within 10 s of a status change in the registry
		var got string
		var st int
		for i := 0; i < 8 && got != *expect; i++ {
			var e map[string]any
			st, e, _ = do("GET", *shopURL+"/ucp/checkout-sessions/none", nil, true, nil)
			em, _ := e["error"].(map[string]any)
			got = fmt.Sprint(em["code"])
			if got != *expect {
				time.Sleep(2 * time.Second)
			}
		}
		out(map[string]any{"step": "signed request by a refused agent", "status": st, "code": got})
		if got != *expect {
			os.Exit(1)
		}
		return
	}

	// what the merchant offers agents: OpenAPI with x-payment-info
	code, api, _ := do("GET", *shopURL+"/openapi.json", nil, true, nil)
	paid := []string{}
	if paths, _ := api["paths"].(map[string]any); paths != nil {
		for path, ops := range paths {
			for _, op := range ops.(map[string]any) {
				if pi, _ := op.(map[string]any)["x-payment-info"].(map[string]any); pi != nil {
					paid = append(paid, fmt.Sprintf("%s %v", path, pi["protocols"]))
				}
			}
		}
	}
	out(map[string]any{"step": "OpenAPI (x-payment-info)", "status": code, "paid_operations": len(paid)})
	ok = ok && code == 200 && len(paid) >= 3

	// UCP
	code, d, _ := do("GET", *shopURL+"/.well-known/ucp", nil, true, nil)
	out(map[string]any{"step": "UCP discovery", "status": code, "handlers": d["payment"]})
	// the shopper's address comes with the purchase (the buyer's mandate has none)
	ship := map[string]any{"recipient": "DIFME shopper", "address_line": []string{"12 MG Road"}, "city": "Bengaluru", "postal_code": "560001", "country": "IN"}
	code, s, _ := do("POST", *shopURL+"/ucp/checkout-sessions", map[string]any{"line_items": []any{map[string]any{"item": map[string]any{"id": "shoes-run-01"}, "quantity": 1}},
		"shipping_address": ship}, true, nil)
	total := fmt.Sprint(s["totals"])
	out(map[string]any{"step": "UCP checkout session (shipping address of the shopper)", "status": code, "id": s["id"], "checkout_status": s["status"], "totals": total})
	ok = ok && s["status"] == "ready_for_complete"
	// the shop's payment handler dev.difme.agentpay: the PSP gives a credential for exactly this checkout
	cc, uc, _ := do("POST", *psp+"/v1/mandates/"+*mandate+"/ucp-credential", map[string]any{"checkout": s}, false, map[string]string{"Authorization": "Bearer " + *pspKey})
	cred, _ := uc["credential"].(map[string]any)
	out(map[string]any{"step": "credential for the checkout from the agent PSP (dev.difme.agentpay)", "status": cc, "token_last4": last4(cred["token"]), "reference": uc["credentialRef"], "error": uc["error"]})
	ok = ok && cc == 200
	idem := map[string]string{"Idempotency-Key": "complete-" + fmt.Sprint(s["id"])}
	payment := map[string]any{"payment_data": map[string]any{"handler_id": "dev.difme.agentpay", "credential": cred}}
	code, done, _ := do("POST", fmt.Sprintf("%s/ucp/checkout-sessions/%v/complete", *shopURL, s["id"]), payment, true, idem)
	out(map[string]any{"step": "UCP complete", "status": code, "checkout_status": done["status"], "order": done["order"], "error": done["error"]})
	ok = ok && done["status"] == "completed"
	// a retry (say the answer was lost) with the same Idempotency-Key: the same order, no second charge
	code, again, h := do("POST", fmt.Sprintf("%s/ucp/checkout-sessions/%v/complete", *shopURL, s["id"]), payment, true, idem)
	replayed := h != nil && h.Get("Idempotent-Replayed") == "true"
	out(map[string]any{"step": "UCP complete retried (same Idempotency-Key)", "status": code, "replayed": replayed, "same_order": fmt.Sprint(again["order"]) == fmt.Sprint(done["order"])})
	ok = ok && code == 200 && replayed && fmt.Sprint(again["order"]) == fmt.Sprint(done["order"])
	// the shop reports the order to the PSP and the network reports the authorisation: the PSP confirms the purchase
	// to the network on those two, not on this agent's word
	var cv map[string]any
	for i := 0; i < 15; i++ {
		_, cv, _ = do("GET", fmt.Sprintf("%s/v1/credentials/%v", *psp, uc["credentialRef"]), nil, false, map[string]string{"Authorization": "Bearer " + *pspKey})
		if cv["confirmed"] == "APPROVED" {
			break
		}
		time.Sleep(2 * time.Second)
	}
	out(map[string]any{"step": "order event from the shop + network event: PSP confirmed", "order": cv["orderId"], "order_status": cv["orderStatus"], "network": cv["networkResponse"], "confirmed": cv["confirmed"]})
	ok = ok && cv["confirmed"] == "APPROVED"

	// ACP delegate payment, completed through UCP
	code, s2, _ := do("POST", *shopURL+"/ucp/checkout-sessions", map[string]any{"line_items": []any{map[string]any{"item": map[string]any{"id": "socks-03"}, "quantity": 1}}}, true, nil)
	code, dp, _ := do("POST", *psp+"/agentic_commerce/delegate_payment", map[string]any{"mandate_id": *mandate, "allowance": map[string]any{
		"reason": "one_time", "max_amount": 4000, "currency": "INR", "merchant_name": *merchant, "merchant_id": *mid, "checkout_session_id": s2["id"],
		"expires_at": time.Now().Add(15 * time.Minute).UTC().Format(time.RFC3339)}}, false, map[string]string{"Authorization": "Bearer " + *pspKey})
	pm, _ := dp["payment_method"].(map[string]any)
	out(map[string]any{"step": "ACP delegate_payment", "status": code, "id": dp["id"], "token_last4": last4(pm["token"])})
	code, done2, _ := do("POST", fmt.Sprintf("%s/ucp/checkout-sessions/%v/complete", *shopURL, s2["id"]), map[string]any{"payment_data": map[string]any{
		"handler_id": "dev.difme.agentpay", "credential": pm}, "shipping_address": ship}, true, nil)
	out(map[string]any{"step": "UCP complete (ACP credential, shipping address given at complete)", "status": code, "checkout_status": done2["status"], "ship_to": done2["shipping_address"], "error": done2["error"]})
	ok = ok && done2["status"] == "completed" && done2["shipping_address"] != nil

	// MPP (HTTP 402)
	code, ch, hdr := do("GET", *shopURL+"/api/insights", nil, true, nil)
	wa := ""
	if hdr != nil {
		wa = hdr.Get("WWW-Authenticate")
	}
	out(map[string]any{"step": "MPP: resource without payment", "status": code, "challenge": ch["challenge"], "www_authenticate": strings.SplitN(wa, ",", 2)[0]})
	// the PSP (MPP Client Enabler) pays the challenge inside the mandate: the card credential comes back encrypted to
	// the shop's key and bound to the challenge; this agent only carries it
	cc, mp, _ := do("POST", *psp+"/v1/mandates/"+*mandate+"/mpp", map[string]any{"wwwAuthenticate": wa}, false, map[string]string{"Authorization": "Bearer " + *pspKey})
	authz, _ := mp["authorization"].(string)
	out(map[string]any{"step": "MPP: credential from the PSP (encrypted to the shop)", "status": cc, "credential_ref": mp["credentialRef"],
		"agent_sees_cryptogram": strings.Contains(authz, "TAVV"), "error": mp["error"]})
	ok = ok && cc == 200 && authz != "" && !strings.Contains(authz, "TAVV")
	code, res, hdr2 := do("GET", *shopURL+"/api/insights", nil, true, map[string]string{"Authorization": authz})
	receipt := ""
	if hdr2 != nil {
		receipt = hdr2.Get("Payment-Receipt")
	}
	out(map[string]any{"step": "MPP: paid with a credential", "status": code, "paid": res["paid"], "receipt": receipt != "", "error": res["error"]})
	ok = ok && code == 200 && receipt != ""

	// an unsigned agent request is refused
	code, _, _ = do("POST", *shopURL+"/ucp/checkout-sessions", map[string]any{"line_items": []any{map[string]any{"item": map[string]any{"id": "bottle-750"}, "quantity": 1}}}, false, nil)
	out(map[string]any{"step": "unsigned agent request", "status": code})
	ok = ok && code == 401
	out(map[string]any{"step": "summary", "ok": ok})
	if !ok {
		os.Exit(1)
	}
}

func last4(v any) string {
	s := fmt.Sprint(v)
	if len(s) < 4 {
		return s
	}
	return s[len(s)-4:]
}
