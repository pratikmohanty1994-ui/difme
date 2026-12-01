package agentpsp

import (
	"log"
	"net/http"
	"regexp"
	"strings"
)

var topicSafe = regexp.MustCompile(`[^A-Za-z0-9_-]`)

// Topic is the cardholder's push topic: their app (ntfy / UnifiedPush) subscribes to it.
func Topic(cardholderID string) string {
	return "difme-" + topicSafe.ReplaceAllString(cardholderID, "_")
}

// Ntfy pushes to the cardholder through an ntfy server (open source, self-hosted): POST <url>/<topic> with the
// message, a title and the consent page as the click action. The phone's ntfy or UnifiedPush app shows it; tapping
// opens the page, where the passkey approves.
func Ntfy(url string, c *http.Client) func(cardholderID, title, link string) {
	return func(cardholderID, title, link string) {
		req, _ := http.NewRequest("POST", url+"/"+Topic(cardholderID), strings.NewReader(title))
		req.Header.Set("Title", "DIFME: approval needed")
		req.Header.Set("Click", link)
		req.Header.Set("Tags", "credit_card")
		req.Header.Set("Priority", "high")
		r, err := c.Do(req)
		if err != nil {
			log.Printf("agent-psp: push to %s failed: %v", Topic(cardholderID), err)
			return
		}
		r.Body.Close()
		log.Printf("agent-psp: pushed to %s (HTTP %d): %s", Topic(cardholderID), r.StatusCode, title)
	}
}
