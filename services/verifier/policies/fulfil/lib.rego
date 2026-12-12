# Shared helpers for the Tier 3 fulfilment kernels (ADR-037). The node has already checked, for every attestation,
# that it is about this auction, verifies under the issuer's pinned key and is not dated in the future; these
# policies decide whether the attestations prove the awarded provider did the task (ADR-020, one rule set per pack).
package difme.fulfil.lib

import rego.v1

# the issuer's role: "carrier" in "carrier:6E"; none when the issuer has no colon
role(a) := split(a.issuer, ":")[0] if contains(a.issuer, ":")

# the party id after the first colon, or the whole name (custodian:12 and provider:12 are one party)
party(s) := substring(s, indexof(s, ":") + 1, -1) if contains(s, ":")

party(s) := s if not contains(s, ":")

# the first attestation of this type by an issuer in this role
find(proof, t, r) := found[0] if {
	found := [a | some a in proof; a.type == t; role(a) == r]
	count(found) > 0
}

claim(a, k) := object.get(object.get(a, "claims", {}), k, null)

spec(k) := object.get(object.get(input.context, "spec", {}), k, null)

# a whole number, or 0 (amounts are minor units; a missing or malformed number counts as 0)
num(v) := v if {
	is_number(v)
	v == floor(v)
}

num(v) := to_number(v) if {
	is_string(v)
	regex.match(`^-?[0-9]{1,18}$`, v)
}

num(v) := 0 if {
	not whole(v)
	not numeric(v)
}

whole(v) if {
	is_number(v)
	v == floor(v)
}

numeric(v) if {
	is_string(v)
	regex.match(`^-?[0-9]{1,18}$`, v)
}

# what the request asked for (want) is missing, or what was attested (got) is something else
differs(want, _) if want == null

differs(want, got) if want != got
