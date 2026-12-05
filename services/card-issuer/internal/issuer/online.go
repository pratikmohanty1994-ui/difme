package issuer

import (
	"context"
	"encoding/hex"
	"fmt"
	"log/slog"
	"strconv"
	"strings"
	"time"
)

// Online chip authorisation (ADR-026): a card-present 0100 carries the card's ARQC in field 55. card-issuer has the
// security module verify it and generate the ARPC for its decision; the response's field 55 carries tag 91 (issuer
// authentication data) and any issuer scripts waiting for the card (tag 72, run after the final GENERATE AC), each
// command MACed with the card's secure-messaging integrity key.
//
// ARPC method 1 (Visa CVN 10, Mastercard): tag 91 = ARPC(8) || response code (2, ASCII). Method 2 (Visa CVN 18/22):
// tag 91 = ARPC(4) || CSU(4); the CSU sets "issuer approves online transaction" (EMV Common Core Definitions: byte 2,
// bit 8) on an approval and nothing else.

// Scripts the issuer can send to a card (EMV Book 3 commands with secure messaging; Lc includes the 8-byte MAC):
// APPLICATION BLOCK / UNBLOCK, PIN UNBLOCK, PIN CHANGE (the new PIN encrypted for the card, 16 bytes) and PUT DATA
// of an offline-risk limit ("PUT_DATA:<tag>:<value hex>").
var scriptCommands = map[string]string{
	"APPLICATION_BLOCK":   "841E000008",
	"APPLICATION_UNBLOCK": "8418000008",
	"PIN_UNBLOCK":         "8424000008",
	"PIN_CHANGE":          "84240002", // Lc by scheme: 18 (Visa, 16-byte PIN data) or 10 (standard EMV PIN block)
}

// putDataTags: card data the issuer may update by script (offline limits and counters' upper bounds).
var putDataTags = map[string]int{
	"9F14": 1, // lower consecutive offline limit
	"9F23": 1, // upper consecutive offline limit
	"9F58": 1, // lower consecutive offline limit (M/Chip)
	"9F59": 1, // upper consecutive offline limit (M/Chip)
	"9F54": 6, // cumulative total transaction amount limit
	"9F5C": 6, // cumulative total transaction amount upper limit
}

// ScriptRequest is a script to queue: a command, and for PUT_DATA the tag and its new value (hex).
type ScriptRequest struct {
	Command string `json:"command"`
	Tag     string `json:"tag,omitempty"`
	Value   string `json:"value,omitempty"`
}

func (q ScriptRequest) entry() (string, error) {
	switch {
	case q.Command == "PUT_DATA":
		n, ok := putDataTags[strings.ToUpper(q.Tag)]
		if !ok {
			return "", fmt.Errorf("%w: script: PUT_DATA tag one of 9F14, 9F23, 9F58, 9F59, 9F54, 9F5C", ErrInvalid)
		}
		if len(q.Value) != 2*n || strings.Trim(strings.ToUpper(q.Value), "0123456789ABCDEF") != "" {
			return "", fmt.Errorf("%w: script: PUT_DATA %s takes %d byte(s) of hex", ErrInvalid, q.Tag, n)
		}
		return "PUT_DATA:" + strings.ToUpper(q.Tag) + ":" + strings.ToUpper(q.Value), nil
	case q.Command == "PIN_CHANGE":
		return "", fmt.Errorf("%w: script: PIN_CHANGE is queued by setting or generating the PIN", ErrInvalid)
	case scriptCommands[q.Command] != "":
		return q.Command, nil
	}
	return "", fmt.Errorf("%w: script: one of APPLICATION_BLOCK, APPLICATION_UNBLOCK, PIN_UNBLOCK, PUT_DATA", ErrInvalid)
}

// QueueScript queues an issuer script for the card's next online chip transaction.
func (i *Issuer) QueueScript(ctx context.Context, id string, q ScriptRequest) (Card, error) {
	e, err := q.entry()
	if err != nil {
		return Card{}, err
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Card{}, err
	}
	if strings.HasPrefix(e, "PUT_DATA:") { // a newer value for the same tag replaces the queued one
		var keep []string
		for _, p := range c.PendingScripts {
			if !strings.HasPrefix(p, e[:len("PUT_DATA:9F14:")]) {
				keep = append(keep, p)
			}
		}
		c.PendingScripts = keep
	}
	c.PendingScripts = appendOnce(c.PendingScripts, e)
	return c, i.store.PutCard(ctx, c)
}

func appendOnce(xs []string, x string) []string {
	if contains(xs, x) {
		return xs
	}
	return append(append([]string(nil), xs...), x)
}

// ScriptOutcome is a card's report on one script (tag 9F5B).
type ScriptOutcome struct {
	ID      string    `json:"id"`
	Command string    `json:"command"`
	Result  string    `json:"result"` // PERFORMED, FAILED, NOT_PERFORMED
	At      time.Time `json:"at"`
}

// applyScriptResults reads tag 9F5B (issuer script results: per script, result nibble and sequence, then the script
// identifier 9F18) from chip data and settles the card's sent scripts: performed ones are done (a performed PIN CHANGE
// drops the kept PIN block), failed or not performed ones are queued again. Reports for unknown identifiers are ignored.
func applyScriptResults(c *Card, field55 string, now time.Time) bool {
	raw, err := hex.DecodeString(strings.TrimSpace(field55))
	if err != nil {
		return false
	}
	t := map[string][]byte{}
	if parseTLV(raw, t) != nil || len(t["9F5B"]) == 0 || len(t["9F5B"])%5 != 0 {
		return false
	}
	changed := false
	for r := t["9F5B"]; len(r) >= 5; r = r[5:] {
		id := hx(r[1:5])
		cmd, ok := c.SentScripts[id]
		if !ok {
			continue
		}
		sent := make(map[string]string, len(c.SentScripts))
		for k, v := range c.SentScripts {
			if k != id {
				sent[k] = v
			}
		}
		c.SentScripts = sent
		res := map[byte]string{0: "NOT_PERFORMED", 1: "FAILED", 2: "PERFORMED"}[r[0]>>4]
		if res == "" {
			res = "FAILED"
		}
		if res == "PERFORMED" {
			if cmd == "PIN_CHANGE" {
				c.ChipPINBlock = ""
			}
		} else {
			c.PendingScripts = appendOnce(c.PendingScripts, cmd)
		}
		c.ScriptLog = append(c.ScriptLog, ScriptOutcome{ID: id, Command: cmd, Result: res, At: now})
		if len(c.ScriptLog) > 20 {
			c.ScriptLog = c.ScriptLog[len(c.ScriptLog)-20:]
		}
		changed = true
	}
	return changed
}

// scriptResults applies a request's 9F5B to the card.
func (i *Issuer) scriptResults(ctx context.Context, cardID, field55 string) {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, cardID)
	if err != nil || !applyScriptResults(&c, field55, i.now()) {
		return
	}
	if err := i.store.PutCard(ctx, c); err != nil {
		slog.ErrorContext(ctx, "script results not recorded", "card", cardID, "err", err)
	}
}

// script makes the command APDU (hex, MAC included) of a queued script for the transaction of ac.
func (i *Issuer) script(ctx context.Context, c Card, ac chipAC, entry string) (string, error) {
	switch {
	case entry == "PIN_CHANGE":
		if c.ChipPINBlock == "" {
			return "", nil
		}
		header, data, mac, err := i.hsm.PINChangeScript(ctx, ac, c.ChipPINBlock)
		if err != nil {
			return "", err
		}
		return header + data + mac, nil
	case strings.HasPrefix(entry, "PUT_DATA:"):
		p := strings.Split(entry, ":")
		cmd := "04DA" + p[1] + fmt.Sprintf("%02X", len(p[2])/2+8) + p[2]
		mac, err := i.hsm.ScriptMAC(ctx, ac, cmd)
		if err != nil {
			return "", err
		}
		return cmd + mac, nil
	}
	mac, err := i.hsm.ScriptMAC(ctx, ac, scriptCommands[entry])
	if err != nil {
		return "", err
	}
	return scriptCommands[entry] + mac, nil
}

// onlineChip is the ARQC of an online request, once verified.
type onlineChip struct {
	ac  chipAC
	atc int
}

// arqc verifies field 55 of an authorisation request. A request that does not carry an ARQC (a TC or an AAC belong
// to offline decisions), whose amount (9F02) is not the request's, or whose ARQC does not verify gives ok=false.
func (i *Issuer) arqc(ctx context.Context, pan, field55 string, amountMinor int64) (*onlineChip, bool, error) {
	c, err := parseChip(pan, field55)
	if err != nil {
		return nil, false, err
	}
	n, err := strconv.ParseUint(c.ATC, 16, 16)
	if err != nil {
		return nil, false, fmt.Errorf("%w: icc: tag 9F36 not hex", ErrInvalid)
	}
	if c.Kind != "ARQC" || c.Amount != amountMinor { // the card signed another amount than the one asked for
		return nil, false, nil
	}
	c.ARC = arc(c.CVN, Approved)
	if _, ok, err := i.hsm.VerifyAC(ctx, c); err != nil || !ok {
		return nil, false, err
	}
	return &onlineChip{ac: c, atc: int(n)}, true, nil
}

// arc is the ARPC input for a response code: the code itself (method 1) or the CSU (method 2).
func arc(cvn, code string) string {
	if cvn == "VISA_18" || cvn == "VISA_22" {
		if code == Approved {
			return "00800000"
		}
		return "00000000"
	}
	return strings.ToUpper(fmt.Sprintf("%X", code))
}

// chipResponse makes field 55 of the response for a decided request whose ARQC verified: the ARPC for the decision
// and the card's pending scripts (an APPLICATION BLOCK for a blocked card), which are then delivered. It also records
// the ATC as used.
func (i *Issuer) chipResponse(ctx context.Context, a *Auth, ch *onlineChip) error {
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, a.CardID)
	if err != nil {
		return err
	}
	ac := ch.ac
	ac.ARC = arc(ac.CVN, a.Code)
	arpc, ok, err := i.hsm.VerifyAC(ctx, ac)
	if err != nil {
		return err
	}
	if !ok {
		return fmt.Errorf("security module: ARQC verified once, then not")
	}
	tag91 := arpc + ac.ARC
	out := tlvHex("91", tag91)
	scripts := c.PendingScripts
	sentBlock := false
	for _, v := range c.SentScripts {
		sentBlock = sentBlock || v == "APPLICATION_BLOCK"
	}
	if c.Status == "BLOCKED" && !contains(scripts, "APPLICATION_BLOCK") && !sentBlock {
		scripts = append(scripts, "APPLICATION_BLOCK")
	}
	sent := make(map[string]string, len(c.SentScripts)+len(scripts))
	for k, v := range c.SentScripts {
		sent[k] = v
	}
	var delivered []string
	for _, s := range scripts {
		apdu, err := i.script(ctx, c, ac, s)
		if err != nil {
			return err
		}
		if apdu == "" {
			continue // nothing to send (a PIN CHANGE whose PIN is already on the chip)
		}
		c.ScriptSeq++
		id := fmt.Sprintf("%08X", c.ScriptSeq)
		sent[id] = s
		delivered = append(delivered, s)
		out += tlvHex("72", tlvHex("9F18", id)+tlvHex("86", apdu))
	}
	if len(delivered) > 0 {
		slog.InfoContext(ctx, "issuer scripts sent to the card", "auth", a.ID, "card", c.ID, "scripts", strings.Join(delivered, ","))
	}
	c.PendingScripts, c.SentScripts = nil, sent
	if ch.atc > c.LastATC {
		c.LastATC = ch.atc
	}
	a.ICC, a.ATC, a.Chip = out, ch.atc, "ARQC"
	if err := i.store.PutCard(ctx, c); err != nil {
		return err
	}
	return i.store.PutAuth(ctx, *a)
}

func tlvHex(tag, valueHex string) string {
	n := len(valueHex) / 2
	if n < 0x80 {
		return tag + fmt.Sprintf("%02X", n) + valueHex
	}
	return tag + fmt.Sprintf("81%02X", n) + valueHex
}

func contains(xs []string, x string) bool {
	for _, y := range xs {
		if y == x {
			return true
		}
	}
	return false
}
