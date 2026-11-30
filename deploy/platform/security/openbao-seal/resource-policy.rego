# trustee-root's resource policy (ADR-026, "OpenBao's seal without a cycle"): this KBS holds one resource,
# difme/seal/key, and releases it only to an affirming TEE whose measurement is the seal module's (sample-TEE svn 3 in
# development). Unlike the main Trustee there is no affirming-only fallback when no svn can be read: fail closed.
# Same evidence shapes as tee-key-release/resource-policy.rego (kept in step with it).
package policy
import rego.v1

default allow = false

owners := {"seal": {"3"}}

allow if {
    affirming
    separated
}

affirming if {
    not any_not_affirming
    count(input.submods) > 0
}

any_not_affirming if {
    some _, submod in input.submods
    submod["ear_status"] != "affirming"
}

# The requested resource's segments: ["difme", "hsm", "lmk"] (list form) or "difme/hsm/lmk" (string form).
segments := data["resource-path"] if is_array(data["resource-path"])
segments := split(trim_left(data["resource-path"], "/"), "/") if is_string(data["resource-path"])

# The attested svn, wherever this KBS version puts the sample TEE's claims.
svns contains s if { some _, m in input.submods; s := m["ear_attester_claims"]["claims"]["svn"] }
svns contains s if { some _, m in input.submods; s := m["ear_attester_claims"]["svn"] }
svns contains s if { some _, m in input.submods; s := m["ear.veraison.annotated-evidence"]["sample"]["svn"] }

# Per resource: a difme/<workload>/... resource only to that workload's measurement.
separated if {
    count(svns) > 0
    segments[0] == "difme"
    some s in svns
    sprintf("%v", [s]) in owners[segments[1]]
}
