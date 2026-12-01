package acs

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// TMS's pain.001 schema refuses TenantId (cluster run 67: every evaluation was HTTP 400).
func TestPain001WithoutTenantId(t *testing.T) {
	var got map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(b, &got)
		w.WriteHeader(500)
	}))
	defer srv.Close()
	NewTazama(srv.URL, srv.URL, time.Second).Evaluate(context.Background(), "e2e-1", "payer-ref", "MERCHANT01", 12500, "INR")
	if got == nil || got["TenantId"] != nil || got["TxTp"] != "pain.001.001.11" {
		t.Fatalf("pain.001 body: TenantId=%v TxTp=%v", got["TenantId"], got["TxTp"])
	}
}

// DIFME's risk context travels in the pain.001's supplementary data (rule D03).
func TestPain001CarriesDifmeContext(t *testing.T) {
	var got map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(b, &got)
		w.WriteHeader(500)
	}))
	defer srv.Close()
	NewTazama(srv.URL, srv.URL, time.Second).EvaluateContext(context.Background(), "e2e-2", "payer-ref", "MERCHANT01", 12500, "INR",
		map[string]any{"channel": "3ds", "browserMatch": false})
	doc := at(got, "CstmrCdtTrfInitn", "PmtInf", "CdtTrfTxInf", "SplmtryData", "Envlp", "Doc")
	if c, _ := doc["DifmeCtx"].(map[string]any); c["channel"] != "3ds" || c["browserMatch"] != false || doc["Dbtr"] == nil {
		t.Fatalf("supplementary data %v", doc)
	}
}
