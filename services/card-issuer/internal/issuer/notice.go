package issuer

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/smtp"
	"net/textproto"
	"net/url"
	"strings"
	"time"
)

// Notice is what a cardholder is told about a renewed or replaced card, and where. It names cards by their last four
// digits only.
type Notice struct {
	Card          string // its id, for the log
	Topic         string // the push topic their app listens to (topic.go); never logged
	Email, Mobile string
	Title, Text   string
}

// noticeDue is the NoticeDue of the card that follows c: the card its holder knows of, which is c unless they are yet to
// be told about c itself. Empty when there is no way to tell anybody.
func (i *Issuer) noticeDue(c Card) string {
	switch {
	case i.Notify == nil:
		return ""
	case c.NoticeDue != "":
		return c.NoticeDue
	}
	return c.ID
}

// notice words the message about card c; held is the card they know of, c itself when the PAN is kept.
func notice(c, held Card, topic string, tokens bool) Notice {
	n := Notice{Card: c.ID, Topic: topic, Email: c.Email, Mobile: c.Mobile, Title: "Your new DIFME card"}
	validTo := c.Expiry[2:] + "/" + c.Expiry[:2]
	var s []string
	say := func(format string, a ...any) { s = append(s, fmt.Sprintf(format, a...)) }
	until := func(t *time.Time) {
		if t != nil {
			say("The card you have works until %s, or until you first pay with the new one.", t.Format("2 January 2006"))
		}
	}
	if held.ID == c.ID {
		say("Your DIFME card ending %s is being made again, valid to %s. Its number and PIN stay the same.", last4(c.PAN), validTo)
		if c.PrevExpiry != "" {
			say("The security code is a new one.")
			until(c.PrevValidUntil)
		}
	} else {
		say("Your DIFME card ending %s is replaced by one ending %s, valid to %s. Choose a PIN for it in the app.", last4(held.PAN), last4(c.PAN), validTo)
		if held.Status == "BLOCKED" {
			say("The old card is closed.")
		} else {
			until(held.ValidUntil)
		}
	}
	if tokens {
		say("Shops and agents that saved your card go on with the new one; you needn't tell them.")
	}
	say("If you didn't expect this, call us.")
	n.Text = strings.Join(s, " ")
	return n
}

func last4(pan string) string { return pan[len(pan)-4:] }

// SendNotices tells the cardholders who don't know yet about their new card. One that can't be told now does not hold
// up the others; it is tried again the next time.
func (i *Issuer) SendNotices(ctx context.Context) error {
	if i.Notify == nil {
		return nil
	}
	ids, err := i.store.NoticesDue(ctx)
	if err != nil {
		return err
	}
	var errs []error
	for _, id := range ids {
		if err := i.sendNotice(ctx, id); err != nil {
			errs = append(errs, fmt.Errorf("card %s: %w", id, err))
		}
	}
	if ids, err = i.store.ActivationsToSay(ctx); err != nil {
		return errors.Join(append(errs, err)...)
	}
	for _, id := range ids {
		if err := i.sendActivation(ctx, id); err != nil {
			errs = append(errs, fmt.Errorf("card %s: %w", id, err))
		}
	}
	return errors.Join(errs...)
}

func (i *Issuer) sendNotice(ctx context.Context, id string) error {
	c, err := i.store.Card(ctx, id)
	if err != nil {
		return err
	}
	if c.NoticeDue == "" {
		return nil // replaced meanwhile
	}
	held, err := i.store.Card(ctx, c.NoticeDue)
	if err != nil {
		return err
	}
	topic, err := i.PushTopic(ctx, held.ID)
	if err != nil {
		return err
	}
	if err := i.Notify(ctx, notice(c, held, topic, i.mover(c.Network) != nil)); err != nil {
		return err
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	now, err := i.store.Card(ctx, id)
	if err != nil {
		return err
	}
	if now.Expiry != c.Expiry || now.NoticeDue != c.NoticeDue {
		return nil // renewed again, or replaced, meanwhile
	}
	now.NoticeDue = ""
	return i.store.PutCard(ctx, now)
}

// Channels delivers notices the way the ACS reaches cardholders (services/scheme-sim internal/acs): a push to the
// card's topic on the bank's ntfy server, and a mail to their address, or to their phone through an email-to-SMS gateway.
type Channels struct {
	NtfyURL, SMTPAddr, From, SMSDomain string
}

var pushHTTP = &http.Client{Timeout: 5 * time.Second}

// Notify sends the mail first: when it can't go out now nothing is sent and the caller tries again, so nobody is told
// twice. An address the relay refuses for good leaves the push.
func (d Channels) Notify(ctx context.Context, n Notice) error {
	to := n.Email
	if to == "" && n.Mobile != "" {
		to = n.Mobile + "@" + d.SMSDomain
	}
	mailed := false
	if d.SMTPAddr != "" && to != "" && !strings.ContainsAny(to, "\r\n") {
		msg := "From: " + d.From + "\r\nTo: " + to + "\r\nSubject: " + n.Title + "\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n" + n.Text + "\r\n"
		err := smtp.SendMail(d.SMTPAddr, nil, d.From, []string{to}, []byte(msg))
		var refused *textproto.Error
		if errors.As(err, &refused) && refused.Code >= 500 {
			slog.Warn("card notice: address refused by the mail relay", "card", n.Card, "code", refused.Code)
		} else if err != nil {
			return fmt.Errorf("mail: %w", err)
		} else {
			mailed = true
		}
	}
	if d.NtfyURL == "" {
		if !mailed {
			slog.Warn("card notice: no address and no push, the cardholder is not told", "card", n.Card)
		}
		return nil
	}
	err := d.push(ctx, n)
	if err != nil && mailed {
		slog.Warn("card notice: mailed, not pushed", "card", n.Card, "err", err)
		return nil
	}
	return err
}

func (d Channels) push(ctx context.Context, n Notice) error {
	req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimSuffix(d.NtfyURL, "/")+"/"+n.Topic, strings.NewReader(n.Text))
	if err != nil {
		return err
	}
	req.Header.Set("Title", n.Title)
	req.Header.Set("Tags", "credit_card")
	r, err := pushHTTP.Do(req)
	var ue *url.Error
	if errors.As(err, &ue) {
		err = ue.Err // without the URL: the topic is in it
	}
	if err != nil {
		return fmt.Errorf("push: %w", err)
	}
	r.Body.Close()
	if r.StatusCode/100 != 2 {
		return fmt.Errorf("push: HTTP %d", r.StatusCode)
	}
	return nil
}
