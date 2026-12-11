# Execution-only platform gate for an agent's MF order (ADR-035). Same checks as mf.Check in services/scheme-sim
# internal/mf (the simulator enforces them; this is the pack's policy for the Rego-to-Wasm path of ADR-037).
# input: { "bounds": {...}, "scheme": {...}, "amount_minor": n, "spent_this_month_minor": n, "nominee_hash": "..." }
package difme.mf.eop

import rego.v1

default allow := false

allow if count(deny) == 0

deny contains "only direct plans" if input.scheme.plan != "direct"

deny contains msg if {
	not input.scheme.category in input.bounds.allowed_categories
	msg := sprintf("category %q not allowed by the mandate", [input.scheme.category])
}

deny contains "riskometer above the mandate's" if input.scheme.riskometer > input.bounds.max_sebi_riskometer

deny contains "expense ratio above the mandate's" if input.scheme.expense_ratio_bps > input.bounds.max_expense_ratio_bps

deny contains "below the scheme minimum" if input.amount_minor < input.scheme.min_order_minor

deny contains "order above the mandate's" if input.amount_minor > input.bounds.max_order_minor

deny contains "monthly cap would be exceeded" if {
	input.spent_this_month_minor + input.amount_minor > input.bounds.monthly_cap_minor
}

deny contains "nominee differs from the one locked in the mandate" if {
	input.bounds.locked_nominee_hash != ""
	input.nominee_hash != input.bounds.locked_nominee_hash
}
