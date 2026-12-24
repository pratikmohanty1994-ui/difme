package issuer

import (
	"context"
	"fmt"
	"slices"
	"strconv"
	"strings"
)

// ExceedsLimit: above a limit set on the card (ISO 8583 field 39).
const ExceedsLimit = "61"

// Where a card is used, from the point of service entry mode (field 22) and, for cash, the merchant category.
const (
	ChannelPOS         = "pos"         // chip or stripe at a terminal
	ChannelContactless = "contactless" // tapped
	ChannelOnline      = "online"      // no card present
	ChannelATM         = "atm"         // cash
)

var channels = []string{ChannelPOS, ChannelContactless, ChannelOnline, ChannelATM}

const cashMCC = "6011" // automated cash disbursement

// Controls are the limits on any use of the card (ADR-024). They come before the agent controls, which apply on top to
// payments an AI agent makes. A zero limit is no limit.
type Controls struct {
	PerTxnMinor int64                     `json:"perTxnMinor,omitempty"`
	DailyMinor  int64                     `json:"dailyMinor,omitempty"`  // approved authorisations of a UTC day
	Channels    map[string]ChannelControl `json:"channels,omitempty"`    // by channel; one not named is open
	BlockedMCCs []string                  `json:"blockedMccs,omitempty"` // "7995" or a range "5812-5814"
}

// ChannelControl switches one channel off or limits a purchase there.
type ChannelControl struct {
	Off         bool  `json:"off,omitempty"`
	PerTxnMinor int64 `json:"perTxnMinor,omitempty"`
}

func (c *Controls) check() error {
	if c.PerTxnMinor < 0 || c.DailyMinor < 0 {
		return fmt.Errorf("%w: limits must not be negative", ErrInvalid)
	}
	for name, ch := range c.Channels {
		if !slices.Contains(channels, name) {
			return fmt.Errorf("%w: unknown channel %q (one of %s)", ErrInvalid, name, strings.Join(channels, ", "))
		}
		if ch.PerTxnMinor < 0 {
			return fmt.Errorf("%w: limits must not be negative", ErrInvalid)
		}
	}
	for _, m := range c.BlockedMCCs {
		if _, _, ok := mccRange(m); !ok {
			return fmt.Errorf("%w: merchant category %q: four digits, or a range such as 5812-5814", ErrInvalid, m)
		}
	}
	return nil
}

func mccRange(s string) (from, to int, ok bool) {
	a, b, ranged := strings.Cut(s, "-")
	if !ranged {
		b = a
	}
	from, ok = mccNumber(a)
	to, ok2 := mccNumber(b)
	return from, to, ok && ok2 && from <= to
}

func mccNumber(s string) (int, bool) {
	if len(s) != 4 || strings.Trim(s, "0123456789") != "" {
		return 0, false
	}
	n, err := strconv.Atoi(s)
	return n, err == nil
}

// channelOf says where the card is used. An unknown or missing entry mode is a payment without the card.
func channelOf(entryMode, mcc string) string {
	if mcc == cashMCC {
		return ChannelATM
	}
	if len(entryMode) >= 2 {
		switch entryMode[:2] {
		case "02", "05", "80", "90", "95":
			return ChannelPOS
		case "07", "91":
			return ChannelContactless
		}
	}
	return ChannelOnline
}

// refusal is the response code and reason when the card's controls refuse the payment, given what the card has spent
// today; "" when they allow it.
func (c *Controls) refusal(r AuthRequest, spentToday int64) (code, why string) {
	if c == nil {
		return "", ""
	}
	channel := channelOf(r.EntryMode, r.MCC)
	ch := c.Channels[channel]
	if ch.Off {
		return Restricted, "the card is switched off for this channel: " + channel
	}
	if mcc, ok := mccNumber(r.MCC); ok {
		for _, b := range c.BlockedMCCs {
			if from, to, ok := mccRange(b); ok && mcc >= from && mcc <= to {
				return Restricted, "blocked merchant category " + r.MCC
			}
		}
	} else if len(c.BlockedMCCs) > 0 {
		return Restricted, "categories are blocked and the merchant's is not given"
	}
	switch {
	case ch.PerTxnMinor > 0 && r.AmountMinor > ch.PerTxnMinor:
		return ExceedsLimit, "above the per-purchase limit for this channel: " + channel
	case c.PerTxnMinor > 0 && r.AmountMinor > c.PerTxnMinor:
		return ExceedsLimit, "above the per-purchase limit"
	case c.DailyMinor > 0 && r.AmountMinor > c.DailyMinor-spentToday:
		return ExceedsLimit, "above the daily limit"
	}
	return "", ""
}

// SetControls replaces the card's controls (nil clears them).
func (i *Issuer) SetControls(ctx context.Context, id string, controls *Controls) (Card, error) {
	if controls != nil {
		if err := controls.check(); err != nil {
			return Card{}, err
		}
	}
	i.mu.Lock() // the daily spend is updated under the same lock
	defer i.mu.Unlock()
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return Card{}, err
	}
	c.Controls = controls
	return c, i.store.PutCard(ctx, c)
}

// spentOn is what was counted on day; a counter from an earlier day is zero.
func spentOn(day, counted string, minor int64) int64 {
	if counted != day {
		return 0
	}
	return minor
}
