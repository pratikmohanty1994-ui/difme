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
