// Command card-issuer runs DIFME's card issuer (ADR-024/025).
//
//	DATABASE_URL (Postgres; without it cards live in memory), ADDR (":8080"), BIN ("437551"), HSM_URL, FINERACT_URL (…/fineract-provider), FINERACT_TENANT ("default"),
//	FINERACT_PAYMENT_TYPE (Fineract payment type id for card withdrawals),
//	CARD_RENEWAL_NEW_PAN (products renewed with a new PAN, e.g. "CREDIT,DEBIT"; default keep the PAN), CARD_RENEWAL_GRACE_DAYS (45),
//	NETWORK_ISSUERS_URL (the network's port for issuers: a replaced card's tokens move to the new one; without it they don't),
//	OTHER_NETWORKS (further card networks cards can be issued on, "name=BIN=url;…": url is their port for issuers),
//	NTFY_URL (push to the card's topic) and CARD_SMTP_ADDR, CARD_SMTP_FROM, CARD_SMS_DOMAIN (mail, email-to-SMS): tell cardholders about new cards,
//	CARD_RENEWAL_LEAD_DAYS (45: cards are renewed that long before they expire; 0 turns the job off),
//	CARD_PERSO_ISSUER_CERT (scheme CA's issuer certificate for bureau files, "8F:90:92:9F32" hex; public data),
//	FINERACT_TOKEN_URL + FINERACT_CLIENT_ID + FINERACT_CLIENT_SECRET (Keycloak, cluster) or FINERACT_USER + FINERACT_PASSWORD (local)
package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"
	_ "time/tzdata" // distroless image has no zoneinfo

	"github.com/pratikmohanty1994/difme/services/card-issuer/internal/issuer"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func main() {
	f := &issuer.Fineract{BaseURL: env("FINERACT_URL", "http://fineract.rails.svc:8080/fineract-provider"), Tenant: env("FINERACT_TENANT", "default"),
		TokenURL: os.Getenv("FINERACT_TOKEN_URL"), ClientID: os.Getenv("FINERACT_CLIENT_ID"), ClientSecret: os.Getenv("FINERACT_CLIENT_SECRET"),
		User: os.Getenv("FINERACT_USER"), Password: os.Getenv("FINERACT_PASSWORD"), HTTP: &http.Client{Timeout: 10 * time.Second}}
	if loc, err := time.LoadLocation(env("FINERACT_TIMEZONE", "Asia/Kolkata")); err == nil {
		f.Location = loc // the tenant's timezone (deploy/platform/rails/fineract: Asia/Kolkata)
	} else {
		log.Fatalf("FINERACT_TIMEZONE: %v", err)
	}
	if pt, err := strconv.ParseInt(os.Getenv("FINERACT_PAYMENT_TYPE"), 10, 64); err == nil {
		f.PaymentTypeID = pt
	}
	h := issuer.NewHSMClient(env("HSM_URL", "http://hsm.rails.svc:8700"))
	h.Network = os.Getenv("NETWORK_HSM_URL") // the scheme's EMV CA in the network's own module (ADR-031)
	var store issuer.Store = issuer.NewMemStore()
	if dsn := os.Getenv("DATABASE_URL"); dsn != "" { // cluster: shared Postgres, PANs only sealed by the card vault
		var err error
		// the issuer's own card vault (ADR-024): a security module of its own (CARD_VAULT_URL, keys card-index and
		// card-vault), apart from the network's; without it the shared module's keys
		var vault issuer.Vault = h
		if u := os.Getenv("CARD_VAULT_URL"); u != "" {
			vault = issuer.NewHSMClient(u)
		}
		for i := 0; ; i++ {
			if store, err = issuer.NewPGStore(context.Background(), dsn, vault); err == nil {
				break
			} else if i == 30 {
				log.Fatalf("database: %v", err)
			}
			time.Sleep(2 * time.Second)
		}
	}
	i := issuer.New(env("BIN", "437551"), f, h, store)
	i.NewPANOnRenewal = map[string]bool{}
	for _, p := range strings.Split(os.Getenv("CARD_RENEWAL_NEW_PAN"), ",") {
		if p = strings.TrimSpace(strings.ToUpper(p)); p != "" {
			i.NewPANOnRenewal[p] = true
		}
	}
	if v := os.Getenv("CARD_PERSO_ISSUER_CERT"); v != "" {
		ic, err := issuer.ParseIssuerCert(v)
		if err != nil {
			log.Fatalf("CARD_PERSO_ISSUER_CERT: %v", err)
		}
		i.PersoIssuerCert = ic
	} else if os.Getenv("CARD_PERSO_EMV_CA") == "true" { // the scheme's EMV CA certifies the issuer key at start (ADR-026)
		for n := 0; ; n++ {
			ic, err := h.EMVIssuerCert(context.Background(), env("BIN", "437551"), time.Now().AddDate(5, 0, 0).Format("0106"))
			if err == nil {
				i.PersoIssuerCert = ic
				log.Printf("card-issuer: issuer key certified by the scheme EMV CA (index %s)", ic.CAIndex)
				break
			}
			if n == 30 {
				log.Printf("card-issuer: no issuer certificate, bureau files disabled: %v", err)
				break
			}
			time.Sleep(2 * time.Second)
		}
	}
	if g, err := strconv.Atoi(os.Getenv("CARD_RENEWAL_GRACE_DAYS")); err == nil {
		i.GraceDays = g
	}
	go func() { // daily billing: statements and interest-free grace (ADR-025)
		for ; ; time.Sleep(24 * time.Hour) {
			if m, g, err := i.RunBilling(context.Background()); err != nil {
				log.Printf("billing: %v", err)
			} else if m+g > 0 {
				log.Printf("billing: %d statements, %d grace settlements", m, g)
			}
		}
	}()
	others, err := issuer.ParseNetworks(os.Getenv("OTHER_NETWORKS"))
	if err != nil {
		log.Fatalf("OTHER_NETWORKS: %v", err)
	}
	i.Networks = others
	if u := os.Getenv("NETWORK_ISSUERS_URL"); u != "" {
		i.MoveTokens = issuer.NetworkTokens(u)
	}
	if i.MoveTokens != nil || len(others) > 0 {
		go func() {
			for ; ; time.Sleep(15 * time.Second) {
				if err := i.SyncTokens(context.Background()); err != nil {
					log.Printf("tokens of replaced cards: %v", err)
				}
			}
		}()
	}
	if push, mail := os.Getenv("NTFY_URL"), os.Getenv("CARD_SMTP_ADDR"); push+mail != "" {
		i.Notify = issuer.Channels{NtfyURL: push, SMTPAddr: mail, From: env("CARD_SMTP_FROM", "cards@difme.local"),
			SMSDomain: env("CARD_SMS_DOMAIN", "sms.difme.local")}.Notify
		go func() {
			for ; ; time.Sleep(time.Minute) {
				if err := i.SendNotices(context.Background()); err != nil {
					log.Printf("notices of new cards: %v", err)
				}
			}
		}()
	}
	if lead, err := strconv.Atoi(env("CARD_RENEWAL_LEAD_DAYS", strconv.Itoa(issuer.DefaultLeadDays))); err != nil || lead < 0 {
		log.Fatalf("CARD_RENEWAL_LEAD_DAYS: a number of days, 0 for off")
	} else if lead > 0 {
		go func() { // cards about to expire get their successor (ADR-024)
			for ; ; time.Sleep(24 * time.Hour) {
				if n, failed, err := i.RunRenewals(context.Background(), lead); err != nil {
					log.Printf("renewals: %v", err)
				} else if n+failed > 0 {
					log.Printf("renewals: %d renewed, %d failed", n, failed)
				}
			}
		}()
	}
	go func() { // cards posted long ago and never activated (activation.go)
		for ; ; time.Sleep(24 * time.Hour) {
			if err := i.RunActivations(context.Background()); err != nil {
				log.Printf("activations: %v", err)
			}
		}
	}()
	if d, err := time.ParseDuration(os.Getenv("CARD_PREAUTH_VALIDITY")); err == nil && d > 0 {
		i.PreAuthValidity = d
	}
	go func() { // lapsed pre-authorisations release their holds
		for ; ; time.Sleep(time.Hour) {
			if n, err := i.ExpirePreAuths(context.Background()); err != nil {
				log.Printf("pre-authorisations: %v", err)
			} else if n > 0 {
				log.Printf("pre-authorisations: %d lapsed, holds released", n)
			}
		}
	}()
	addr := env("ADDR", ":8080")
	log.Printf("card-issuer on %s", addr)
	log.Fatal((&http.Server{Addr: addr, Handler: issuer.Handler(i), ReadHeaderTimeout: 5 * time.Second}).ListenAndServe())
}
