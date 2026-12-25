package acs_test

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/acs"
)

// The push goes to the topic the issuer gave with the card, and no log or error names it.
func TestPushToTheIssuersTopic(t *testing.T) {
	var log bytes.Buffer
	before := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&log, nil)))
	defer slog.SetDefault(before)
	status, paths, body := 200, []string{}, ""
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet {
			_, _ = w.Write([]byte(`{"expiry":"3012","status":"ACTIVE","channels":["app"],"pushTopic":"difme-card-SECRET"}`))
			return
		}
		b, _ := io.ReadAll(r.Body)
		paths, body = append(paths, r.URL.Path), string(b)
		w.WriteHeader(status)
	}))
	ctx := context.Background()
	const pan = "4375510000000007"
	card, ok, err := acs.NewCMSClient(s.URL).Card(ctx, pan)
	if err != nil || !ok {
		t.Fatal(err)
	}
	push := func(c acs.Card) error {
		return acs.NtfyOOB{URL: s.URL, HTTP: s.Client()}.Notify(ctx, c, pan, "acs-1", "Shop", 100, "INR")
	}
	if err := push(card); err != nil || len(paths) != 1 || paths[0] != "/difme-card-SECRET" || !strings.Contains(body, "acs-1") || strings.Contains(body, pan) {
		t.Fatalf("%v %v %s", err, paths, body)
	}
	if push(acs.Card{}) == nil {
		t.Fatal("no topic, and no error")
	}
	status = 507
	if push(card) == nil {
		t.Fatal("not taken by the push server, and no error")
	}
	s.Close()
	if err := push(card); err == nil || strings.Contains(err.Error(), "SECRET") {
		t.Fatal(err)
	}
	if strings.Contains(log.String(), "SECRET") || strings.Contains(log.String(), pan) {
		t.Fatal(log.String())
	}
}
