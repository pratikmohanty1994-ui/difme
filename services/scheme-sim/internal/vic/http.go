package vic

import (
	"crypto/subtle"
	"encoding/json"
	"io"
	"net/http"
)

// Handler serves the VTS and VIC paths [VTS-API][VIC-API] plus the agent registry. Visa authenticates callers with
// mutual TLS; in the cluster the mesh does (ambient mTLS), and apiKey, when set, must also match the "apikey" query
// parameter or the x-api-key header (the token requestor's key).
func (s *Service) Handler(apiKey string) http.Handler {
	mux := http.NewServeMux()
	h := func(pattern string, f func(r *http.Request, body []byte) (any, *Error)) {
		mux.HandleFunc(pattern, func(w http.ResponseWriter, r *http.Request) {
			if apiKey != "" {
				k := r.Header.Get("x-api-key")
				if k == "" {
					k = r.URL.Query().Get("apikey")
				}
				if subtle.ConstantTimeCompare([]byte(k), []byte(apiKey)) != 1 {
					write(w, unauthorised("invalid apiKey").HTTP, unauthorised("invalid apiKey").Body())
					return
				}
			}
			body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
			if err != nil {
				write(w, 400, invalid("body").Body())
				return
			}
			out, e := f(r, body)
			if e != nil {
				write(w, e.HTTP, e.Body())
				return
			}
			write(w, http.StatusOK, out)
		})
	}
	decode := func(body []byte, v any) *Error {
		if err := json.Unmarshal(body, v); err != nil {
			return invalid("JSON body: " + err.Error())
		}
		return nil
	}

	// VTS
	h("POST /vts/panEnrollments", func(_ *http.Request, b []byte) (any, *Error) {
		// Visa encrypts the instrument (field-level encryption); inside DIFME the channel is mesh mTLS (unverified shape).
		var q struct {
			EncryptedPaymentInstrument struct {
				AccountNumber  string                       `json:"accountNumber"`
				ExpirationDate struct{ Month, Year string } `json:"expirationDate"`
			} `json:"encryptedPaymentInstrument"`
		}
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		p := q.EncryptedPaymentInstrument
		id, e := s.EnrollPAN(p.AccountNumber, p.ExpirationDate.Month, p.ExpirationDate.Year)
		if e != nil {
			return nil, e
		}
		return map[string]any{"vPanEnrollmentID": id, "status": "ENROLLED"}, nil
	})
	h("POST /vts/panEnrollments/{id}/provisionedTokens", func(r *http.Request, b []byte) (any, *Error) {
		var q struct {
			ClientAppID string `json:"clientAppID"`
			ConsumerID  string `json:"consumerId"`
		}
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		t, e := s.ProvisionToken(r.PathValue("id"), q.ClientAppID, q.ConsumerID)
		if e != nil {
			return nil, e
		}
		return map[string]any{"vProvisionedTokenID": t.ID, "status": t.Status,
			"tokenInfo":         map[string]any{"last4": t.Token[len(t.Token)-4:], "expirationDate": map[string]string{"month": t.ExpMonth, "year": t.ExpYear}},
			"paymentInstrument": map[string]any{"last4": t.Last4}}, nil
	})
	h("POST /vts/provisionedTokens/{id}/attestation/options", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ Type, ReasonCode, ClientReferenceID string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.AttestationOptions(r.PathValue("id"), q.Type, q.ReasonCode, q.ClientReferenceID)
	})
	h("POST /vts/provisionedTokens/{id}/attestation/result", func(r *http.Request, b []byte) (any, *Error) {
		var q struct {
			ClientReferenceID string          `json:"clientReferenceId"`
			FidoBlob          json.RawMessage `json:"fidoBlob"`
		}
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.RegisterPasskey(r.PathValue("id"), q.ClientReferenceID, q.FidoBlob)
	})
	h("POST /vts/provisionedTokens/{id}/deviceBinding", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ Intent string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.DeviceBinding(r.PathValue("id"), q.Intent)
	})
	h("POST /vts/provisionedTokens/{id}/stepUpOptions/method", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ Identifier string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.StepUpMethod(r.PathValue("id"), q.Identifier)
	})
	// Visa's toolkit (vts-client.ts): provision from the PAN in one call, PUT for the step-up method, token status, delete.
	h("POST /vts/provisionedTokens", func(_ *http.Request, b []byte) (any, *Error) {
		var q struct {
			ClientAppID                string `json:"clientAppID"`
			ConsumerID                 string `json:"consumerId"`
			EncryptedPaymentInstrument struct {
				AccountNumber  string                       `json:"accountNumber"`
				ExpirationDate struct{ Month, Year string } `json:"expirationDate"`
			} `json:"encryptedPaymentInstrument"`
		}
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		p := q.EncryptedPaymentInstrument
		eid, e := s.EnrollPAN(p.AccountNumber, p.ExpirationDate.Month, p.ExpirationDate.Year)
		if e != nil {
			return nil, e
		}
		t, e := s.ProvisionToken(eid, q.ClientAppID, q.ConsumerID)
		if e != nil {
			return nil, e
		}
		return map[string]any{"vProvisionedTokenID": t.ID, "vPanEnrollmentID": eid, "status": t.Status,
			"tokenInfo": map[string]any{"last4": t.Token[len(t.Token)-4:], "expirationDate": map[string]string{"month": t.ExpMonth, "year": t.ExpYear}}}, nil
	})
	h("PUT /vts/provisionedTokens/{id}/stepUpOptions/method", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ Identifier string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.StepUpMethod(r.PathValue("id"), q.Identifier)
	})
	h("GET /vts/provisionedTokens/{id}", func(r *http.Request, _ []byte) (any, *Error) {
		return s.TokenStatus(r.PathValue("id"))
	})
	h("PUT /vts/provisionedTokens/{id}/delete", func(r *http.Request, _ []byte) (any, *Error) {
		return s.DeleteToken(r.PathValue("id"))
	})
	h("POST /vts/provisionedTokens/{id}/stepUpOptions/validateOTP", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ OtpValue string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.ValidateOTP(r.PathValue("id"), q.OtpValue)
	})

	// Agent registry (the Visa Agent Registry Service's part)
	h("POST /vars/v1/agents", func(_ *http.Request, b []byte) (any, *Error) {
		var q struct {
			AgentID, KeyID, Alg, PublicKey string
			Registration                   *AgentProfile
		}
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		if q.Registration != nil { // checked before the key is filed: a bad record files nothing
			if e := q.Registration.validate(); e != nil {
				return nil, e
			}
		}
		if e := s.RegisterAgent(q.AgentID, q.KeyID, q.Alg, q.PublicKey); e != nil {
			return nil, e
		}
		if q.Registration != nil {
			if _, e := s.SetAgentProfile(q.AgentID, *q.Registration); e != nil {
				return nil, e
			}
		}
		return map[string]any{"agentId": q.AgentID, "keyId": q.KeyID, "status": "REGISTERED"}, nil
	})
	h("PUT /vars/v1/agents/{agentId}/registration", func(r *http.Request, b []byte) (any, *Error) {
		var q AgentProfile
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.SetAgentProfile(r.PathValue("agentId"), q)
	})

	h("GET /vars/v1/agents/{agentId}", func(r *http.Request, _ []byte) (any, *Error) { return s.Agent(r.PathValue("agentId")) })
	h("PUT /vars/v1/agents/{agentId}/status", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ Status, Reason string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.SetAgentStatus(r.PathValue("agentId"), q.Status, q.Reason)
	})
	h("GET /vars/v1/keys/{kid}", func(r *http.Request, _ []byte) (any, *Error) { return s.AgentKey(r.PathValue("kid")) })

	// Agent keys for merchants verifying RFC 9421 signatures (Web Bot Auth key directory)
	mux.HandleFunc("GET /.well-known/http-message-signatures-directory", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("content-type", "application/http-message-signatures-directory+json")
		_ = json.NewEncoder(w).Encode(s.KeyDirectory())
	})

	// The network's signing certificate for credentials (signedPayload): the agent PSP verifies with it
	h("GET /vars/v1/signing-certificate", func(_ *http.Request, _ []byte) (any, *Error) {
		if s.cfg.Sign == nil {
			return nil, notFound("credentials are not signed here")
		}
		chain, err := s.cfg.SignChain()
		if err != nil {
			return nil, &Error{HTTP: 503, Reason: "serviceUnavailable", Status: "SERVICE_UNAVAILABLE", Message: err.Error(), Code: "DECLINED", Category: "PROCESSING_ERROR", DetailCode: "PROCESSING_ERROR"}
		}
		return map[string]any{"kid": "vic-sign", "alg": "PS256", "x5c": chain}, nil
	})

	// Message-level encryption: the token requestor's key for its credentials
	h("POST /vars/v1/requestors/{id}/encryption-keys", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ KeyID, PublicKey string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		if e := s.RegisterEncryptionKey(r.PathValue("id"), q.KeyID, q.PublicKey); e != nil {
			return nil, e
		}
		return map[string]any{"externalClientId": r.PathValue("id"), "keyId": q.KeyID, "status": "REGISTERED"}, nil
	})

	// Commerce events: where the requestor's go, and an instruction's so far
	h("PUT /vars/v1/requestors/{id}/event-endpoint", func(r *http.Request, b []byte) (any, *Error) {
		var q struct{ URL string }
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		if e := s.SetEventEndpoint(r.PathValue("id"), q.URL); e != nil {
			return nil, e
		}
		return map[string]any{"externalClientId": r.PathValue("id"), "url": q.URL}, nil
	})
	h("GET /vacp/v2/instructions/{id}/events", func(r *http.Request, _ []byte) (any, *Error) {
		ev, e := s.Events(r.PathValue("id"))
		if e != nil {
			return nil, e
		}
		return map[string]any{"instructionId": r.PathValue("id"), "events": ev}, nil
	})

	// VIC
	h("POST /vacp/v2/credentials-for-instruction", func(_ *http.Request, b []byte) (any, *Error) {
		var q InstructionRequest
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.CredentialsForInstruction(q)
	})
	h("POST /vacp/v2/instructions/{id}/credentials", func(r *http.Request, b []byte) (any, *Error) {
		var q CredentialRequest
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.InstructionCredentials(r.PathValue("id"), q)
	})
	h("POST /vacp/v2/instructions/{id}/confirmation", func(r *http.Request, b []byte) (any, *Error) {
		var q ConfirmationRequest
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.Confirm(r.PathValue("id"), q)
	})
	h("PUT /vacp/v2/instructions/{id}/cancel", func(r *http.Request, b []byte) (any, *Error) {
		var q CancelRequest
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.Cancel(r.PathValue("id"), q)
	})
	// VIC v1 (Visa's own client: visa/ai packages/api-client)
	h("POST /vacp/v1/cards", func(_ *http.Request, b []byte) (any, *Error) {
		var q EnrollCardV1
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.EnrollCard(q)
	})
	h("POST /vacp/v1/instructions", func(_ *http.Request, b []byte) (any, *Error) {
		var q InstructionV1
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.CreateInstruction(q)
	})
	h("PUT /vacp/v1/instructions/{id}", func(r *http.Request, b []byte) (any, *Error) {
		var q InstructionV1
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.UpdateInstruction(r.PathValue("id"), q)
	})
	h("POST /vacp/v1/instructions/{id}/credentials", func(r *http.Request, b []byte) (any, *Error) {
		var q CredentialsV1
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.CredentialsV1(r.PathValue("id"), q)
	})
	h("POST /vacp/v1/instructions/{id}/confirmations", func(r *http.Request, b []byte) (any, *Error) {
		var q ConfirmationsV1
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.ConfirmationsV1(r.PathValue("id"), q)
	})
	h("PUT /vacp/v1/instructions/{id}/cancel", func(r *http.Request, b []byte) (any, *Error) {
		var q CancelV1
		if e := decode(b, &q); e != nil {
			return nil, e
		}
		return s.CancelV1(r.PathValue("id"), q)
	})
	return mux
}

func write(w http.ResponseWriter, code int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
