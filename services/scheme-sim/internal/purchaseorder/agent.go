package purchaseorder

import (
	"bytes"
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"sync"
	"time"
)

// Bought is one order the agent took.
type Bought struct {
	Key         string `json:"idempotencyKey"`
	AuctionID   int64  `json:"auctionId"`
	PartnerID   int64  `json:"partnerId"`
	MerchantID  string `json:"merchantId"`
	AmountMinor int64  `json:"amountMinor"`
	Reference   string `json:"reference"`
	Asked       int    `json:"asked"` // how often the exchange asked for it; it is bought once
	order       []byte
}

// Agent is a simulated buying partner's own agent. It checks and answers orders as a real one must; it does not pay a
// shop, it writes the order down, and every reference it gives says so.
type Agent struct {
	// URL is the address the partner registers, without /v1/purchases.
	URL      string
	priv     ed25519.PrivateKey
	mu       sync.Mutex
	exchange ed25519.PublicKey // nil: no order is taken yet
	bought   map[string]*Bought
	refused  int
}

// NewAgent makes the agent's key; it lives in this process only.
func NewAgent(url string) *Agent {
	_, priv, err := ed25519.GenerateKey(nil)
	if err != nil {
		panic(err)
	}
	return &Agent{URL: url, priv: priv, bought: map[string]*Bought{}}
}

func send(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// Orders is what the exchange reaches: POST /v1/purchases.
func (a *Agent) Orders() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) })
	mux.HandleFunc("POST /v1/purchases", func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 256<<10))
		if err != nil {
			send(w, 413, map[string]string{"error": "order too large"})
			return
		}
		a.mu.Lock()
		defer a.mu.Unlock()
		if a.exchange == nil {
			send(w, 503, map[string]string{"error": "the exchange's key is not set"})
			return
		}
		// somebody else's order gets no signed answer: nothing is said in the partner's name
		if err := Verify(r.Header, a.URL+"/v1/purchases", body, a.exchange, time.Now()); err != nil {
			a.refused++
			send(w, 401, map[string]string{"error": err.Error()})
			return
		}
		key := r.Header.Get("Idempotency-Key")
		status, out := a.take(key, body)
		answer, _ := json.Marshal(out)
		Answer(w.Header(), status, answer, body, key, a.priv, time.Now())
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = w.Write(answer)
	})
	return mux
}

// take buys once per Idempotency-Key; the same key with another order is refused.
func (a *Agent) take(key string, body []byte) (int, map[string]string) {
	if b := a.bought[key]; b != nil {
		if !bytes.Equal(b.order, body) {
			return 422, map[string]string{"error": "this Idempotency-Key was used for another order"}
		}
		b.Asked++
		return 200, map[string]string{"responseCode": "00", "reference": b.Reference}
	}
	b := &Bought{Key: key, Asked: 1, Reference: "simulated-" + key, order: body}
	var o struct {
		AuctionID   int64  `json:"auctionId"`
		PartnerID   int64  `json:"partnerId"`
		MerchantID  string `json:"merchantId"`
		AmountMinor int64  `json:"amountMinor"`
	}
	if json.Unmarshal(body, &o) != nil || o.AmountMinor <= 0 || o.MerchantID == "" {
		return 400, map[string]string{"error": "merchantId and amountMinor are required"}
	}
	b.AuctionID, b.PartnerID, b.MerchantID, b.AmountMinor = o.AuctionID, o.PartnerID, o.MerchantID, o.AmountMinor
	a.bought[key] = b
	return 200, map[string]string{"responseCode": "00", "reference": b.Reference}
}

// Admin is the partner's own side, never open to the exchange: GET /v1/agent (its address, key and purchases) and
// PUT /v1/exchange-key {publicKey} (the operator key, X.509 base64, from the exchange's /v1/exchange/keys).
func (a *Agent) Admin() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/agent", func(w http.ResponseWriter, _ *http.Request) {
		a.mu.Lock()
		defer a.mu.Unlock()
		pub, _ := x509.MarshalPKIXPublicKey(a.priv.Public())
		list := []Bought{}
		for _, b := range a.bought {
			list = append(list, *b)
		}
		send(w, 200, map[string]any{"url": a.URL, "publicKey": base64.StdEncoding.EncodeToString(pub), "purchases": list, "refused": a.refused, "simulated": true})
	})
	mux.HandleFunc("PUT /v1/exchange-key", func(w http.ResponseWriter, r *http.Request) {
		var in struct {
			PublicKey string `json:"publicKey"`
		}
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in) != nil {
			send(w, 400, map[string]string{"error": "publicKey is required"})
			return
		}
		der, _ := base64.StdEncoding.DecodeString(in.PublicKey)
		k, _ := x509.ParsePKIXPublicKey(der)
		pub, ok := k.(ed25519.PublicKey)
		if !ok {
			send(w, 400, map[string]string{"error": "publicKey must be an Ed25519 X.509 key (base64)"})
			return
		}
		a.mu.Lock()
		a.exchange = pub
		a.mu.Unlock()
		w.WriteHeader(204)
	})
	return mux
}
