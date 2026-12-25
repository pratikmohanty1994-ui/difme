package issuer

import (
	"context"
	"crypto/rand"
)

// The card's push topic: where the cardholder's app hears about the card (3-D Secure requests from the ACS, notice.go).
// Whoever knows a topic can listen to it, so it is a random name that says nothing about the card. It is given to the
// ACS (with the card looked up by its number) and to the cardholder's app only: operators don't see it, no log has it.
// A replacement keeps it, so the app goes on listening where it does.
func newTopic() string { return "difme-card-" + rand.Text() }

// PushTopic is card id's topic. A card from before topics were stored gets its own now.
func (i *Issuer) PushTopic(ctx context.Context, id string) (string, error) {
	c, err := i.store.Card(ctx, id)
	if err != nil || c.PushTopic != "" {
		return c.PushTopic, err
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	if c, err = i.store.Card(ctx, id); err != nil || c.PushTopic != "" {
		return c.PushTopic, err
	}
	c.PushTopic = newTopic()
	return c.PushTopic, i.store.PutCard(ctx, c)
}
