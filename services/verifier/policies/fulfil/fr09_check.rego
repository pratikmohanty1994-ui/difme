# FR-09: the qualified verifier's presentation: every requested check run on the subject, with its audit trail.
package difme.fulfil.fr09_check

import data.difme.fulfil.lib
import rego.v1

vp := lib.find(input.proof, "VERIFIABLE_PRESENTATION", "verifier")

problems contains "a VERIFIABLE_PRESENTATION attestation by verifier:* is required" if not vp

problems contains "verifier is not the awarded provider" if {
	vp
	lib.differs(lib.party(input.context.provider), lib.party(vp.issuer))
}

problems contains "subject is not the one asked for" if lib.differs(lib.spec("subjectRef"), lib.claim(vp, "subjectRef"))

problems contains "checks done do not cover the checks asked for" if {
	vp
	not covered
}

covered if {
	asked := lib.spec("checks")
	done := lib.claim(vp, "checks")
	is_array(asked)
	is_array(done)
	every c in asked { c in done }
}

problems contains "no audit trail" if {
	vp
	not trail
}

trail if {
	t := lib.claim(vp, "auditTrail")
	is_array(t)
	count(t) > 0
}

problems contains "outcome must be VERIFIED or FAILED" if {
	vp
	not lib.claim(vp, "outcome") in {"VERIFIED", "FAILED"}
}
