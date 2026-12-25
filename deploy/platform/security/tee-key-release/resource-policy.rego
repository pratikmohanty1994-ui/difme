# Release a resource only when every attested component is affirming (Trustee's sample_policies/affirming.rego) AND,
# per resource, only to the workload it belongs to: difme/hsm/* to the security module's measurement, difme/notary/* to
# the notary's, difme/hsm-<entity>/* to that entity's own security module (per-resource separation, ADR-026, ADR-031). Development: the emulated "sample" TEE's svn stands in for the
# measurement (hsm 1, notary 2; registered as reference values by trustee.yaml's configure container). Production: the
# workloads' real measurements in `owners`.
#
# The KBS passes the requested resource as data["resource-path"] (a list of path segments, kbs/sample_policies/
# default.rego) and the TEE claims under input.submods.<id>.ear_attester_claims. Where no svn can be read (an
# attestation token of another shape), the policy keeps the affirming-only rule rather than locking every workload out;
# the cluster check "tee resource separation" (ci/tee-separation-check.sh) shows which case applies.
package policy
import rego.v1

default allow = false

owners := {"hsm": {"1"}, "notary": {"2"}, "hsm-agentpsp": {"3"}, "hsm-partneragent": {"4"}, "hsm-payeefsp": {"5"}, "hsm-acquirer": {"6"}, "hsm-possim": {"7"}, "hsm-issuervault": {"8"}, "hsm-network": {"9"}, "hsm-difmefsp": {"10"}, "hsm-vc": {"11"}, "fix-edge": {"12"}, "hsm-verifier": {"13"}, "hsm-offermate": {"14"}, "hsm-openfinance": {"15"}, "hsm-commerce": {"16"}, "hsm-aa": {"17"}, "hsm-network-b": {"18"}, "hsm-bureau": {"19"}}   # ADR-031: one security module per entity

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

# No svn readable (token shape unknown): affirming-only, as before.
separated if count(svns) == 0
