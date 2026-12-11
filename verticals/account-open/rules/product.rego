# Product match for an agent's account opening (ADR-035 §1). Same checks as ProductMatch in vc-mandate-svc, which
# enforces them on the closed mandate; this is the pack's policy for the Rego-to-Wasm path of ADR-037.
# input: { "bounds": {min_interest_bps, max_amb_minor, upi_required}, "product": {code, interest_bps, amb_minor, upi},
#          "catalogue": [ {code, interest_bps, amb_minor, upi, ...} ] }
package difme.account.product

import rego.v1

default allow := false

allow if count(deny) == 0

listed contains p if {
	some p in input.catalogue
	p.code == input.product.code
}

deny contains "product_not_in_catalogue" if count(listed) == 0

# the agent must state the catalogue's terms, not better ones
deny contains "product_not_in_catalogue" if {
	some p in listed
	[p.interest_bps, p.amb_minor, p.upi] != [input.product.interest_bps, input.product.amb_minor, input.product.upi]
}

deny contains "product_interest_below_mandate" if input.product.interest_bps < input.bounds.min_interest_bps

deny contains "product_amb_above_mandate" if input.product.amb_minor > input.bounds.max_amb_minor

deny contains "product_upi_missing" if {
	input.bounds.upi_required
	not input.product.upi
}
