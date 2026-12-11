package difme.mf.eop_test

import data.difme.mf.eop
import rego.v1

bounds := {
	"allowed_categories": ["Equity: Large Cap"], "max_sebi_riskometer": 6, "max_expense_ratio_bps": 100,
	"max_order_minor": 1000000, "monthly_cap_minor": 1500000, "locked_nominee_hash": "nom-1",
}

large_cap := {"plan": "direct", "category": "Equity: Large Cap", "riskometer": 6, "expense_ratio_bps": 95, "min_order_minor": 10000}

test_within_bounds if {
	eop.allow with input as {"bounds": bounds, "scheme": large_cap, "amount_minor": 800000, "spent_this_month_minor": 0, "nominee_hash": "nom-1"}
}

test_monthly_cap if {
	d := eop.deny with input as {"bounds": bounds, "scheme": large_cap, "amount_minor": 800000, "spent_this_month_minor": 800000, "nominee_hash": "nom-1"}
	d == {"monthly cap would be exceeded"}
}

test_every_breach if {
	small := object.union(large_cap, {"category": "Equity: Small Cap", "plan": "regular", "expense_ratio_bps": 180})
	b := object.union(bounds, {"max_sebi_riskometer": 5})
	d := eop.deny with input as {"bounds": b, "scheme": small, "amount_minor": 1200000, "spent_this_month_minor": 500000, "nominee_hash": "x"}
	count(d) == 7
}
