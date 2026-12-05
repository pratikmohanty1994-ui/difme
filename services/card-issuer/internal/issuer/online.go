package issuer

import (
	"context"
	"fmt"
	"log/slog"
	"strconv"
	"strings"
)

// Online chip authorisation (ADR-026): a card-present 0100 carries the card's ARQC in field 55. card-issuer has the
// security module verify it and generate the ARPC for its decision; the response's field 55 carries tag 91 (issuer
// authentication data) and any issuer scripts waiting for the card (tag 72, run after the final GENERATE AC), each
// command MACed with the card's secure-messaging integrity key.
//
// ARPC method 1 (Visa CVN 10, Mastercard): tag 91 = ARPC(8) || response code (2, ASCII). Method 2 (Visa CVN 18/22):
// tag 91 = ARPC(4) || CSU(4); the CSU sets "issuer approves online transaction" (EMV Common Core Definitions: byte 2,
// bit 8) on an approval and nothing else.

// Scripts the issuer can send to a card (EMV Book 3 commands; Lc 08 = the 8-byte MAC, no data).
var scriptCommands = map[string]string{
	"APPLICATION_BLOCK":   "841E000008",
	"APPLICATION_UNBLOCK": "8418000008",
	"PIN_UNBLOCK":         "8424000008",
}

// QueueScript queues an issuer script for the card's next online chip transaction.
func (i *Issuer) QueueScript(ctx context.Context, id, command string) (Card, error) {
	if _, ok := scriptCommands[command]; !ok {
		return Card{}, fmt.Errorf("%w: script: one of APPLICATION_BLOCK, APPLICATION_UNBLOCK, PIN_UNBLOCK", ErrInvalid)
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Card{}, err
	}
	for _, s := range c.PendingScripts {
		if s == command {
			return c, nil
		}
	}
	c.PendingScripts = append(c.PendingScripts, command)
	return c, i.store.PutCard(ctx, c)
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
	if c.Status == "BLOCKED" && !contains(scripts, "APPLICATION_BLOCK") {
		scripts = append(scripts, "APPLICATION_BLOCK")
	}
	for n, s := range scripts {
		mac, err := i.hsm.ScriptMAC(ctx, ac, scriptCommands[s])
		if err != nil {
			return err
		}
		out += tlvHex("72", tlvHex("9F18", fmt.Sprintf("%08X", n+1))+tlvHex("86", scriptCommands[s]+mac))
	}
	if len(scripts) > 0 {
		slog.InfoContext(ctx, "issuer scripts sent to the card", "auth", a.ID, "card", c.ID, "scripts", strings.Join(scripts, ","))
	}
	c.PendingScripts = nil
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
