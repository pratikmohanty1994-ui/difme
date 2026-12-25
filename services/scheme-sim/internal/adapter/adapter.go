// Package adapter is DIFME's ISO 8583 adapter: services speak JSON over HTTP, the adapter speaks ISO 8583 to the card
// network (here the scheme simulator; a real acquirer link later). One TCP link, multiplexed: responses are matched
// to requests by STAN, so concurrent calls don't wait on each other.
package adapter

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/moov-io/iso8583"
	"github.com/pratikmohanty1294/difme/services/scheme-sim/internal/wire"
)

// Client holds the link to the network and matches responses by STAN.
type Client struct {
	addr    string
	timeout time.Duration

	mu      sync.Mutex // guards conn and writes
	conn    net.Conn
	pending sync.Map // STAN -> chan *iso8583.Message
	stan    uint32

	Terminal *Terminal // acquirer security module for DUKPT PIN and P2PE; nil: terminal-encrypted requests refused

	keyGen     atomic.Int64 // generation of the zone PIN key from the last key exchange (field 53); 0: the default key
	ZonePrefix string       // zone PIN key labels: <prefix>-g<generation> (default zpk-acq)
}

func NewClient(addr string, timeout time.Duration) *Client {
	var b [4]byte
	_, _ = rand.Read(b[:])
	return &Client{addr: addr, timeout: timeout, stan: binary.BigEndian.Uint32(b[:]) % 900000}
}

func (c *Client) nextSTAN() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.stan = c.stan%999999 + 1
	return fmt.Sprintf("%06d", c.stan)
}

// Send writes a request (field 11 must be set) and waits for the response with the same STAN.
func (c *Client) Send(req *iso8583.Message) (*iso8583.Message, error) {
	stan := wire.Get(req, 11)
	ch := make(chan *iso8583.Message, 1)
	c.pending.Store(stan, ch)
	defer c.pending.Delete(stan)
	if err := c.write(req); err != nil {
		return nil, err
	}
	select {
	case resp := <-ch:
		return resp, nil
	case <-time.After(c.timeout):
		return nil, errors.New("no response from the network in time")
	}
}

func (c *Client) write(m *iso8583.Message) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	for attempt := 0; attempt < 2; attempt++ {
		if c.conn == nil {
			conn, err := net.DialTimeout("tcp", c.addr, c.timeout)
			if err != nil {
				return fmt.Errorf("network unreachable: %w", err)
			}
			c.conn = conn
			go c.readLoop(conn)
		}
		if err := wire.Write(c.conn, m); err == nil {
			return nil
		}
		_ = c.conn.Close() // broken link: redial once
		c.conn = nil
	}
	return errors.New("network link failed")
}

func (c *Client) readLoop(conn net.Conn) {
	for {
		m, err := wire.Read(conn)
		if err != nil {
			c.mu.Lock()
			if c.conn == conn {
				c.conn = nil
			}
			c.mu.Unlock()
			_ = conn.Close()
			return
		}
		if ch, ok := c.pending.Load(wire.Get(m, 11)); ok {
			ch.(chan *iso8583.Message) <- m
		}
	}
}

// AuthRequest is what a service sends to authorise or buy (amounts in minor units).
type AuthRequest struct {
	PAN         string `json:"pan"`
	Expiry      string `json:"expiry"` // YYMM
	AmountMinor int64  `json:"amountMinor"`
	Currency    string `json:"currency"` // ISO 4217 numeric, default 356 (INR)
	MCC         string `json:"mcc"`
	MerchantID  string `json:"merchantId"`
	TerminalID  string `json:"terminalId"`
	// MerchantName is the card acceptor's name (field 43): the network compares it with the merchant an agent's
	// credential was made for.
	MerchantName string `json:"merchantName,omitempty"`
	Capture      bool   `json:"capture"`              // true: 0200 purchase, false: 0100 authorisation only
	PreAuth      bool   `json:"preAuth,omitempty"`    // a pre-authorisation (0100, field 25 = 06): completed later (Complete)
	CAVV         string `json:"cavv,omitempty"`       // 3-D Secure authenticationValue from the ACS (field 48 "CAVV:", ADR-027)
	CVV2         string `json:"cvv2,omitempty"`       // card security code (field 48 "CVV2:" when there is no CAVV)
	Cryptogram   string `json:"cryptogram,omitempty"` // network token cryptogram ("TAVV:...", field 48 as is)
	PINBlock     string `json:"pinBlock,omitempty"`   // ISO 9564 format 0 under the acquirer's ZPK, hex (field 52)
	// Card present (ADR-026): POS entry mode (field 22; default 810, e-commerce), track 2 or the chip's track 2
	// equivalent (field 35), chip data with the ARQC (field 55, hex BER-TLV)
	EntryMode string `json:"entryMode,omitempty"`
	Track2    string `json:"track2,omitempty"`
	ICC       string `json:"icc,omitempty"`
	// OriginalTxnID: a merchant-initiated payment on stored credentials names the network transaction id (the RRN) of
	// the first, customer-initiated payment (field 62)
	OriginalTxnID string `json:"originalTxnId,omitempty"`
	// MITReason: why a merchant-initiated payment is sent, when it is not a plain stored-credential one (field 63);
	// scheme.ReasonReauthorisation is the only one the network knows
	MITReason string `json:"mitReason,omitempty"`
	// Terminal security (ADR-026): KSN of the PIN pad's AES DUKPT key; with it PINBlock is ISO 9564 format 4 under
	// that key, and EncryptedTrack2 is track 2 (ASCII, hex) encrypted with the DUKPT data key (P2PE). The adapter
	// turns both into the clear-track / ZPK form the network takes (Terminal).
	KSN             string `json:"ksn,omitempty"`
	EncryptedTrack2 string `json:"encryptedTrack2,omitempty"`
}

// AuthResult is the network's answer.
type AuthResult struct {
	Approved     bool   `json:"approved"`
	ResponseCode string `json:"responseCode"`
	AuthCode     string `json:"authCode,omitempty"`
	RRN          string `json:"rrn"`
	STAN         string `json:"stan"`
	ICC          string `json:"icc,omitempty"`         // the issuer's field 55 for the card: ARPC (tag 91), issuer scripts (tag 72)
	Transmitted  string `json:"transmitted,omitempty"` // field 7 of the request (MMDDhhmmss): with the STAN, names it in field 90
}

// Authorise sends 0100 (or 0200 with Capture) and returns the outcome.
func (c *Client) Authorise(a AuthRequest) (AuthResult, error) {
	if a.Currency == "" {
		a.Currency = "356"
	}
	if a.TerminalID == "" {
		a.TerminalID = "DIFME001"
	}
	if a.EntryMode == "" {
		a.EntryMode = "810" // 81x: e-commerce / agent-initiated
	}
	now := time.Now().UTC()
	stan := c.nextSTAN()
	m := iso8583.NewMessage(wire.Spec)
	pos := ""
	if a.Capture {
		m.MTI("0200")
	} else {
		m.MTI("0100")
		if a.PreAuth {
			pos = "06" // field 25: preauthorization request
		}
	}
	name := ""
	if a.MerchantName != "" {
		name = fmt.Sprintf("%-40.40s", a.MerchantName)
	}
	for f, v := range map[int]string{
		2: a.PAN, 3: "000000", 4: fmt.Sprintf("%012d", a.AmountMinor), 7: now.Format("0102150405"), 11: stan,
		12: now.Format("150405"), 13: now.Format("0102"), 14: a.Expiry, 18: a.MCC, 22: a.EntryMode, 35: a.Track2, 55: strings.ToUpper(a.ICC),
		41: fmt.Sprintf("%-8.8s", a.TerminalID), 42: fmt.Sprintf("%-15.15s", a.MerchantID), 43: name, 49: a.Currency, 48: f48(a.Cryptogram, a.CAVV, a.CVV2), 52: pinField(a.PINBlock), 62: a.OriginalTxnID, 63: a.MITReason,
		53: c.securityControl(a.PINBlock), 25: pos,
	} {
		if v != "" {
			if err := m.Field(f, v); err != nil {
				return AuthResult{}, fmt.Errorf("field %d: %w", f, err)
			}
		}
	}
	resp, err := c.Send(m)
	if err != nil {
		return AuthResult{}, err
	}
	rc := wire.Get(resp, 39)
	return AuthResult{Approved: rc == "00", ResponseCode: rc, AuthCode: wire.Get(resp, 38), RRN: wire.Get(resp, 37), STAN: stan,
		ICC: wire.Get(resp, 55), Transmitted: wire.Get(m, 7)}, nil
}

// Complete sends 0220, the completion of a pre-authorisation (by its RRN) for at most the held amount.
func (c *Client) Complete(rrn, pan string, amountMinor int64, currency, merchantID string) (AuthResult, error) {
	if currency == "" {
		currency = "356"
	}
	now := time.Now().UTC()
	stan := c.nextSTAN()
	m := iso8583.NewMessage(wire.Spec)
	m.MTI("0220")
	for f, v := range map[int]string{2: pan, 3: "000000", 4: fmt.Sprintf("%012d", amountMinor), 7: now.Format("0102150405"), 11: stan,
		25: "06", 37: rrn, 41: fmt.Sprintf("%-8.8s", "DIFME001"), 42: fmt.Sprintf("%-15.15s", merchantID), 49: currency} {
		if err := m.Field(f, v); err != nil {
			return AuthResult{}, fmt.Errorf("field %d: %w", f, err)
		}
	}
	resp, err := c.Send(m)
	if err != nil {
		return AuthResult{}, err
	}
	rc := wire.Get(resp, 39)
	return AuthResult{Approved: rc == "00", ResponseCode: rc, RRN: rrn, STAN: stan}, nil
}

// Extend sends a zero-amount pre-authorisation naming the original (field 37: its RRN; field 90: its MTI, STAN and
// transmission time), asking the issuer to restart its validity.
func (c *Client) Extend(rrn, pan, origSTAN, origTransmitted, currency, merchantID string) (AuthResult, error) {
	if currency == "" {
		currency = "356"
	}
	now := time.Now().UTC()
	stan := c.nextSTAN()
	m := iso8583.NewMessage(wire.Spec)
	m.MTI("0100")
	f90 := fmt.Sprintf("0100%06s%010s%011d%011d", origSTAN, origTransmitted, 0, 0)
	for f, v := range map[int]string{2: pan, 3: "000000", 4: fmt.Sprintf("%012d", 0), 7: now.Format("0102150405"), 11: stan, 22: "810",
		25: "06", 37: rrn, 41: fmt.Sprintf("%-8.8s", "DIFME001"), 42: fmt.Sprintf("%-15.15s", merchantID), 49: currency, 90: f90} {
		if err := m.Field(f, v); err != nil {
			return AuthResult{}, fmt.Errorf("field %d: %w", f, err)
		}
	}
	resp, err := c.Send(m)
	if err != nil {
		return AuthResult{}, err
	}
	rc := wire.Get(resp, 39)
	return AuthResult{Approved: rc == "00", ResponseCode: rc, AuthCode: wire.Get(resp, 38), RRN: rrn, STAN: stan}, nil
}

// Reverse sends 0400 for an earlier approval (by its RRN); the network releases the hold.
func (c *Client) Reverse(rrn string, amountMinor int64) (AuthResult, error) {
	now := time.Now().UTC()
	stan := c.nextSTAN()
	m := iso8583.NewMessage(wire.Spec)
	m.MTI("0400")
	for f, v := range map[int]string{4: fmt.Sprintf("%012d", amountMinor), 7: now.Format("0102150405"), 11: stan, 37: rrn} {
		if err := m.Field(f, v); err != nil {
			return AuthResult{}, err
		}
	}
	resp, err := c.Send(m)
	if err != nil {
		return AuthResult{}, err
	}
	rc := wire.Get(resp, 39)
	return AuthResult{Approved: rc == "00", ResponseCode: rc, RRN: rrn, STAN: stan}, nil
}

// Refund sends a 0200 credit (processing code 200000) for part or all of an earlier purchase, identified by its RRN.
func (c *Client) Refund(origRRN, pan string, amountMinor int64, currency, merchantID string) (AuthResult, error) {
	if currency == "" {
		currency = "356"
	}
	now := time.Now().UTC()
	stan := c.nextSTAN()
	m := iso8583.NewMessage(wire.Spec)
	m.MTI("0200")
	for f, v := range map[int]string{2: pan, 3: "200000", 4: fmt.Sprintf("%012d", amountMinor), 7: now.Format("0102150405"),
		11: stan, 37: origRRN, 41: fmt.Sprintf("%-8.8s", "DIFME001"), 42: fmt.Sprintf("%-15.15s", merchantID), 49: currency} {
		if err := m.Field(f, v); err != nil {
			return AuthResult{}, fmt.Errorf("field %d: %w", f, err)
		}
	}
	resp, err := c.Send(m)
	if err != nil {
		return AuthResult{}, err
	}
	rc := wire.Get(resp, 39)
	return AuthResult{Approved: rc == "00", ResponseCode: rc, AuthCode: wire.Get(resp, 38), RRN: wire.Get(resp, 37), STAN: stan}, nil
}

// securityControl is field 53 for a request: the zone PIN key generation its PIN block is under ("" without a PIN or
// before any key exchange).
func (c *Client) securityControl(pinBlock string) string {
	if g := c.keyGen.Load(); g > 0 && pinField(pinBlock) != "" {
		return fmt.Sprintf("%016d", g)
	}
	return ""
}

// KeyChange is dynamic key exchange (ADR-031): 0800 with field 70 = 161 asks the network for a new zone PIN key; the
// 0810 carries it under the zone master key with its check value (field 48) and generation (field 53). The acquirer's
// module takes it in and every later PIN block goes under it, field 53 naming the generation. Returns the generation.
func (c *Client) KeyChange(ctx context.Context) (int64, error) {
	if c.Terminal == nil {
		return 0, errors.New("no acquirer security module")
	}
	m := iso8583.NewMessage(wire.Spec)
	m.MTI("0800")
	_ = m.Field(7, time.Now().UTC().Format("0102150405"))
	_ = m.Field(11, c.nextSTAN())
	_ = m.Field(70, "161")
	resp, err := c.Send(m)
	if err != nil {
		return 0, err
	}
	if rc := wire.Get(resp, 39); rc != "00" {
		return 0, fmt.Errorf("key change declined (%s)", rc)
	}
	wrapped, kcv, ok := strings.Cut(wire.Get(resp, 48), ":")
	gen, err := strconv.ParseInt(strings.TrimLeft(wire.Get(resp, 53), "0"), 10, 64)
	if !ok || err != nil || gen <= 0 {
		return 0, errors.New("key change: no key or generation in the answer")
	}
	prefix := c.ZonePrefix
	if prefix == "" {
		prefix = "zpk-acq"
	}
	if err := c.Terminal.UseZoneKey(ctx, fmt.Sprintf("%s-g%d", prefix, gen), wrapped, kcv); err != nil {
		return 0, err
	}
	c.keyGen.Store(gen)
	return gen, nil
}

// Echo sends 0800 (network management) to check the link.
func (c *Client) Echo() error {
	m := iso8583.NewMessage(wire.Spec)
	m.MTI("0800")
	_ = m.Field(7, time.Now().UTC().Format("0102150405"))
	_ = m.Field(11, c.nextSTAN())
	resp, err := c.Send(m)
	if err != nil {
		return err
	}
	if wire.Get(resp, 39) != "00" {
		return errors.New("echo declined")
	}
	return nil
}

// Apply turns a terminal's encrypted data into the form the network takes (Terminal).
func (c *Client) Apply(ctx context.Context, a *AuthRequest) error { return c.Terminal.Apply(ctx, a) }

// Link is a way to the card networks: one of them (Client) or several (Router).
type Link interface {
	Apply(context.Context, *AuthRequest) error
	Authorise(AuthRequest) (AuthResult, error)
	Reverse(rrn string, amountMinor int64) (AuthResult, error)
	Echo() error
}

// HTTP is the adapter's JSON API: POST /v1/authorize, POST /v1/reverse, GET /healthz (echo test to the network).
func HTTP(c Link) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		if err := c.Echo(); err != nil {
			writeJSON(w, 503, map[string]string{"error": err.Error()})
			return
		}
		_, _ = w.Write([]byte("ok"))
	})
	mux.HandleFunc("POST /v1/authorize", func(w http.ResponseWriter, r *http.Request) {
		var a AuthRequest
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&a); err != nil || (a.PAN == "" && a.EncryptedTrack2 == "") || a.AmountMinor <= 0 {
			writeJSON(w, 400, map[string]string{"error": "pan (or encryptedTrack2) and a positive amountMinor are required"})
			return
		}
		if err := c.Apply(r.Context(), &a); err != nil {
			code := 502
			if errors.Is(err, ErrTerminal) {
				code = 400
			}
			writeJSON(w, code, map[string]string{"error": err.Error()})
			return
		}
		res, err := c.Authorise(a)
		if err != nil {
			writeJSON(w, 502, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, 200, res)
	})
	mux.HandleFunc("POST /v1/reverse", func(w http.ResponseWriter, r *http.Request) {
		var b struct {
			RRN         string `json:"rrn"`
			AmountMinor int64  `json:"amountMinor"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&b); err != nil || b.RRN == "" {
			writeJSON(w, 400, map[string]string{"error": "rrn is required"})
			return
		}
		res, err := c.Reverse(b.RRN, b.AmountMinor)
		if err != nil {
			writeJSON(w, 502, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, 200, res)
	})
	return mux
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func f48(cryptogram, cavv, cvv2 string) string {
	switch {
	case cryptogram != "":
		return cryptogram
	case cavv != "":
		return "CAVV:" + cavv
	case cvv2 != "":
		return "CVV2:" + cvv2
	}
	return ""
}

func pinField(h string) string {
	b, err := hex.DecodeString(h)
	if err != nil || len(b) != 8 {
		return ""
	}
	return strings.ToUpper(h)
}
