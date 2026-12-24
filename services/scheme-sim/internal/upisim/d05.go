package upisim

import (
	"context"
	"fmt"
	"log"
)

// Typology is Tazama's typology for rule D05 (deploy/platform/fraud/tazama/difme-network-map.sql).
const Typology = "difme-intent-divergence@1.0.0"

// Evaluator is the Tazama client (internal/acs.Tazama).
type Evaluator interface {
	TypologyScore(ctx context.Context, id, payer, payee string, amountMinor int64, currency, member string, doc map[string]any, typology string) (float64, bool, error)
}

// D05 scores an instruction against the signed intent. Below the alert threshold it is clear; an alert or no verdict is not.
type D05 struct{ Tazama Evaluator }

func (d D05) Clear(ctx context.Context, s Score) (bool, string) {
	i := s.Instruction
	v, alert, err := d.Tazama.TypologyScore(ctx, s.Mandate.ID+"."+i.ID, s.Mandate.Owner, i.Payee, i.AmountMinor, s.Mandate.Currency, "DifmeIntentCtx", IntentCtx(s), Typology)
	if err != nil {
		log.Printf("upi-sim: no fraud verdict for an instruction, held for the customer: %v", err)
		return false, "no verdict"
	}
	return !alert, fmt.Sprintf("%s=%v", Typology, v)
}

// IntentCtx is the message member rule D05 reads (services/fraud-rules/rule-d05/src/rule-d05.ts).
func IntentCtx(s Score) map[string]any {
	m, i := s.Mandate, s.Instruction
	most := m.Limits.PerPaymentMinor
	if most == 0 {
		most = m.BlockMinor
	}
	c := map[string]any{
		"channel": "a2a-mandate",
		"intent": map[string]any{"amountMinor": most, "payee": m.Payee, "category": m.Category,
			"notBeforeMs": m.NotBefore.UnixMilli(), "notAfterMs": m.NotAfter.UnixMilli()},
		"instruction":  map[string]any{"amountMinor": i.AmountMinor, "payee": i.Payee, "category": i.Category, "atMs": i.At.UnixMilli()},
		"payeeChanged": s.PayeeChanged, "deviceChanged": s.DeviceChanged, "agentChanged": s.AgentChanged,
	}
	if m.Limits.PeriodCount > 0 {
		c["periodCount"], c["periodLimit"] = s.PeriodCount, m.Limits.PeriodCount
	}
	return c
}

// ExactIntent is the scorer without a fraud system (development): clear only when nothing differs from the intent.
type ExactIntent struct{}

func (ExactIntent) Clear(_ context.Context, s Score) (bool, string) {
	m, i := s.Mandate, s.Instruction
	return i.Payee == m.Payee && i.Category == m.Category && !s.PayeeChanged && !s.DeviceChanged && !s.AgentChanged, "exact intent only"
}
