package vic

import (
	"encoding/json"
	"fmt"
	"log"
	"slices"
)

// VIC v1, as Visa's own client calls it (visa/ai, MIT: packages/api-client vic-client.ts and the payload builders in
// apps/shared-utils): enrol the card, create the instruction (no credential), update it, then credentials,
// confirmations and cancel as separate calls. It shares the rules and state of the v2 single-call form.

// EnrollCardV1 is POST /vacp/v1/cards: the consumer and the VTS token (enrollmentReferenceData) are enrolled in VIC.
type EnrollCardV1 struct {
	Client          *Client `json:"client,omitempty"`
	ClientReference string  `json:"clientReferenceId"`
	Consumer        struct {
		ConsumerID   string `json:"consumerId"`
		CountryCode  string `json:"countryCode"`
		LanguageCode string `json:"languageCode"`
		Identities   []struct {
			Type     string `json:"identityType"`
			Value    string `json:"identityValue"`
			Provider string `json:"identityProvider,omitempty"`
		} `json:"consumerIdentities"`
	} `json:"consumer"`
	AppInstance             *AppInstance `json:"appInstance"`
	EnrollmentReferenceData struct {
		EnrollmentReferenceID       string `json:"enrollmentReferenceId"`
		EnrollmentReferenceType     string `json:"enrollmentReferenceType"`
		EnrollmentReferenceProvider string `json:"enrollmentReferenceProvider"`
	} `json:"enrollmentReferenceData"`
	ConsentData []struct {
		ID             string   `json:"id"`
		Type           string   `json:"type"`
		AcceptedTime   UnixTime `json:"acceptedTime"`
		EffectiveUntil UnixTime `json:"effectiveUntil"`
	} `json:"consentData"`
}

func (s *Service) EnrollCard(q EnrollCardV1) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if q.ClientReference == "" || q.Consumer.ConsumerID == "" || len(q.Consumer.CountryCode) != 2 || len(q.Consumer.LanguageCode) != 2 {
		return nil, invalid("clientReferenceId and consumer {consumerId, countryCode, languageCode, consumerIdentities} are required")
	}
	if len(q.Consumer.Identities) == 0 || len(q.Consumer.Identities) > 10 {
		return nil, invalid("consumer.consumerIdentities needs 1 to 10 identities")
	}
	for _, i := range q.Consumer.Identities {
		if i.Value == "" || !slices.Contains([]string{"EMAIL_ADDRESS", "MOBILE_PHONE_NUMBER", "USER_NAME"}, i.Type) {
			return nil, invalid("consumer.consumerIdentities: identityType EMAIL_ADDRESS, MOBILE_PHONE_NUMBER or USER_NAME, and identityValue")
		}
	}
	if q.Client == nil || q.Client.ExternalClientID == "" || q.Client.ExternalAppID == "" {
		return nil, invalid("client.externalClientId and client.externalAppId are required")
	}
	if e := q.AppInstance.check(); e != nil {
		return nil, e
	}
	r := q.EnrollmentReferenceData
	if r.EnrollmentReferenceType != "TOKEN_REFERENCE_ID" || r.EnrollmentReferenceProvider != "VTS" {
		return nil, invalid("enrollmentReferenceData must be a TOKEN_REFERENCE_ID from VTS")
	}
	if len(q.ConsentData) == 0 {
		return nil, invalid("consentData is required")
	}
	t, e := s.token(r.EnrollmentReferenceID)
	if e != nil {
		return nil, e
	}
	if q.Client.ExternalClientID != t.Requestor {
		return nil, unauthorised("token belongs to another token requestor")
	}
	if t.ConsumerID != q.Consumer.ConsumerID {
		return nil, invalid("consumerId must be the one the token was provisioned for")
	}
	t.VICEnrolled = true
	log.Printf("vic: card ...%s enrolled in VIC for consumer %s", t.Last4, t.ConsumerID)
	return map[string]any{"clientReferenceId": q.ClientReference, "status": "ENROLLED", "consumerId": t.ConsumerID}, nil
}

// InstructionV1 is POST /vacp/v1/instructions and PUT /vacp/v1/instructions/{id}.
type InstructionV1 struct {
	Client          Client       `json:"client"`
	ClientReference string       `json:"clientReferenceId"`
	AppInstance     *AppInstance `json:"appInstance"`
	ConsumerID      string       `json:"consumerId"`
	TokenID         string       `json:"tokenId"`
	AssuranceData   []Assurance  `json:"assuranceData"`
	Mandates        []Mandate    `json:"mandates"`
	ConsumerPrompt  string       `json:"consumerPrompt,omitempty"`
	PurchaseType    string       `json:"purchaseType,omitempty"` // not in v1; DIFME accepts it, else derived from the mandates
}

func (q InstructionV1) purchaseType() string {
	if q.PurchaseType != "" {
		return q.PurchaseType
	}
	for _, m := range q.Mandates {
		if m.RecurringFrequency != "" {
			return PurchaseRecurring
		}
	}
	return PurchaseAutonomous
}

// CreateInstruction is POST /vacp/v1/instructions: consumer approval and mandates; credentials come later.
func (s *Service) CreateInstruction(q InstructionV1) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if e := s.verifyAgent(q.Client, "credential-request"); e != nil {
		return nil, e
	}
	if e := described(q.Mandates); e != nil {
		return nil, e
	}
	t, ok := s.tokens[q.TokenID]
	if ok && !t.VICEnrolled {
		return nil, conflict("enrol the card first (POST /vacp/v1/cards)")
	}
	in, _, e := s.newInstruction(q.Client, q.TokenID, q.ConsumerID, q.purchaseType(), q.ClientReference, q.AppInstance, q.Mandates, q.AssuranceData)
	if e != nil {
		return nil, e
	}
	in.Prompt = q.ConsumerPrompt
	return map[string]any{"instructionId": in.ID, "clientReferenceId": q.ClientReference, "status": in.Status, "mandates": in.mandateSummary()}, nil
}

// described: v1 mandates need a description (v2 ones have none).
func described(ms []Mandate) *Error {
	for i, m := range ms {
		if m.Description == "" {
			return invalid(fmt.Sprintf("mandates[%d].description is required", i))
		}
	}
	return nil
}

// UpdateInstruction is PUT /vacp/v1/instructions/{id}. Intent is replaced, never edited: new mandates need a fresh
// consumer approval, and the approval clock restarts. Purchases already made stay on the instruction.
func (s *Service) UpdateInstruction(id string, q InstructionV1) (map[string]any, *Error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if e := s.verifyAgent(q.Client, "credential-request"); e != nil {
		return nil, e
	}
	in, e := s.active(id)
	if e != nil {
		return nil, e
	}
	if in.Requestor != q.Client.ExternalClientID {
		return nil, unauthorised("instruction belongs to another token requestor")
	}
	t, e := s.token(in.TokenID)
	if e != nil {
		return nil, e
	}
	if e := q.AppInstance.check(); e != nil {
		return nil, e
	}
	if e := described(q.Mandates); e != nil {
		return nil, e
	}
	if e := s.checkAssurance(t, q.Client, q.ClientReference, q.AssuranceData); e != nil {
		return nil, e
	}
	if len(q.Mandates) == 0 || len(q.Mandates) > MaxMandatesPerInstruction {
		return nil, invalid("1 to 10 mandates per instruction")
	}
	now := s.cfg.Now()
	ms, e := in.buildMandates(q.Mandates, now)
	if e != nil {
		return nil, e
	}
	in.setMandates(ms)
	in.AssuredAt = now
	if q.ConsumerPrompt != "" {
		in.Prompt = q.ConsumerPrompt
	}
	log.Printf("vic: instruction %s mandates replaced (%d)", in.ID, len(ms))
	return map[string]any{"instructionId": in.ID, "clientReferenceId": q.ClientReference, "status": in.Status, "mandates": in.mandateSummary()}, nil
}

// CredentialsV1 is POST /vacp/v1/instructions/{id}/credentials: transactionData is an array; one credential per call
// (the first entry).
type CredentialsV1 struct {
	Client          Client `json:"client"`
	ClientReference string `json:"clientReferenceId"`
	TokenID         string `json:"tokenId"`
	TransactionData []struct {
		TransactionType        string       `json:"transactionType"`
		TransactionReferenceID string       `json:"transactionReferenceId"`
		TransactionAmount      Amount       `json:"transactionAmount"`
		MerchantName           string       `json:"merchantName"`
		MerchantCountryCode    string       `json:"merchantCountryCode"`
		MerchantURL            string       `json:"merchantUrl"`
		MerchantID             string       `json:"merchantId,omitempty"`
		MandateReferenceData   []MandateRef `json:"mandateReferenceData,omitempty"`
	} `json:"transactionData"`
}

func (s *Service) CredentialsV1(id string, q CredentialsV1) (map[string]any, *Error) {
	if len(q.TransactionData) != 1 {
		return nil, invalid("transactionData must hold exactly one transaction")
	}
	d := q.TransactionData[0]
	if d.TransactionType != "" && d.TransactionType != "PURCHASE" {
		return nil, invalid("transactionType must be PURCHASE")
	}
	s.mu.Lock()
	if in, ok := s.instr[id]; ok { // tokenId and, with a single mandate, its reference are optional in v1
		if q.TokenID == "" {
			q.TokenID = in.TokenID
		}
		if len(d.MandateReferenceData) == 0 && len(in.Mandates) == 1 {
			d.MandateReferenceData = []MandateRef{{MandateID: in.Mandates[0].MandateID}}
		}
	}
	s.mu.Unlock()
	return s.InstructionCredentials(id, CredentialRequest{Client: q.Client, TokenID: q.TokenID, ClientReference: q.ClientReference, TransactionData: TransactionData{
		MerchantURL: d.MerchantURL, MerchantName: d.MerchantName, MerchantID: d.MerchantID, TransactionAmount: d.TransactionAmount,
		TransactionReferenceID: d.TransactionReferenceID, MandateReferenceData: d.MandateReferenceData}})
}

// ConfirmationsV1 is POST /vacp/v1/instructions/{id}/confirmations: the outcome of each purchase as the acquirer saw it
// (paymentConfirmationData: status, response code, authorisation code, RRN, STAN), the order and shipping.
type ConfirmationsV1 struct {
	Client           Client `json:"client"`
	ClientReference  string `json:"clientReferenceId"`
	ConfirmationData []struct {
		TransactionReferenceID  string `json:"transactionReferenceId"`
		PaymentConfirmationData struct {
			TransactionType          string   `json:"transactionType"`
			TransactionStatus        string   `json:"transactionStatus"`
			TransactionTimestamp     UnixTime `json:"transactionTimestamp"`
			ResponseCode             string   `json:"responseCode"`
			AuthorizationCode        string   `json:"authorizationCode"`
			RetrievalReferenceNumber string   `json:"retrievalReferenceNumber"`
			SystemTraceAuditNumber   string   `json:"systemTraceAuditNumber"`
			TransactionAmount        Amount   `json:"transactionAmount"`
			CardEntryMode            string   `json:"cardEntryMode"`
			AcquirerReferenceNumber  string   `json:"acquirerReferenceNumber"`
			CardVerificationResult   string   `json:"cardVerificationResult"`
			AddressVerification      string   `json:"addressVerificationResult"`
			DynamicDataID            string   `json:"dynamicDataId"`
		} `json:"paymentConfirmationData"`
		OrderData            json.RawMessage `json:"orderData,omitempty"`
		MandateReferenceData []MandateRef    `json:"mandateReferenceData,omitempty"`
	} `json:"confirmationData"`
	InstructionCompleted bool `json:"instructionCompleted,omitempty"`
}

func (s *Service) ConfirmationsV1(id string, q ConfirmationsV1) (map[string]any, *Error) {
	c := ConfirmationRequest{Client: q.Client, ClientReference: q.ClientReference, InstructionCompleted: q.InstructionCompleted}
	for i, d := range q.ConfirmationData {
		p := d.PaymentConfirmationData
		if p.TransactionType != "PURCHASE" && p.TransactionType != "AUTHORIZATION" && p.TransactionType != "CAPTURE" {
			return nil, invalid(fmt.Sprintf("confirmationData[%d].paymentConfirmationData.transactionType must be PURCHASE, AUTHORIZATION or CAPTURE", i))
		}
		ref := s.mandateAfter(id, d.TransactionReferenceID, p.TransactionStatus, d.MandateReferenceData)
		c.ConfirmationData = append(c.ConfirmationData, Confirmation{TransactionReferenceID: d.TransactionReferenceID,
			TransactionStatus: p.TransactionStatus, TransactionAmount: p.TransactionAmount, TransactionTimestamp: p.TransactionTimestamp, MandateReferenceData: ref})
	}
	return s.confirm(id, c, []string{TxnApproved, TxnDeclined, TxnCancelled, TxnPending, TxnError})
}

// mandateAfter is a v1 confirmation's mandate and its status in v2 terms. The agent's own word comes first (COMPLETED, or
// one of v1's unfinished statuses); without it, an APPROVED purchase completes a mandate that does not recur.
func (s *Service) mandateAfter(id, txnRef, status string, sent []MandateRef) []MandateRef {
	s.mu.Lock()
	defer s.mu.Unlock()
	in, ok := s.instr[id]
	if !ok || in.Txns[txnRef] == nil {
		return nil // confirm answers notFound
	}
	ref := MandateRef{MandateID: in.Txns[txnRef].MandateID, Status: MandateActive}
	m := in.mandate(ref.MandateID)
	if status == TxnApproved && m != nil && m.RecurringFrequency == "" {
		ref.Status = MandateCompleted
	}
	for _, r := range sent {
		if r.MandateID == ref.MandateID && r.Status != "" {
			ref.Status = map[bool]string{true: MandateCompleted, false: MandateActive}[r.Status == MandateCompleted]
		}
	}
	return []MandateRef{ref}
}

// CancelV1 is PUT /vacp/v1/instructions/{id}/cancel (clientReferenceId, appInstance, assuranceData).
type CancelV1 struct {
	Client          Client       `json:"client"`
	ClientReference string       `json:"clientReferenceId"`
	AppInstance     *AppInstance `json:"appInstance"`
	AssuranceData   []Assurance  `json:"assuranceData"`
}

func (s *Service) CancelV1(id string, q CancelV1) (map[string]any, *Error) {
	return s.Cancel(id, CancelRequest{Client: q.Client, AppInstance: q.AppInstance, ClientReference: q.ClientReference})
}
