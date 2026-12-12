# FR-07: an attestation verifier vouches for the TEE quote (an allowed measurement) binding the result hash the
# provider returned.
package difme.fulfil.fr07_run

import data.difme.fulfil.lib
import rego.v1

q := lib.find(input.proof, "TEE_QUOTE", "attestation")

r := lib.find(input.proof, "RESULT", "provider")

problems contains "a TEE_QUOTE attestation by attestation:* is required" if not q

problems contains "a RESULT attestation by provider:* is required" if not r

both if {
	q
	r
}

problems contains "result is not from the awarded provider" if {
	both
	lib.differs(input.context.provider, r.issuer)
}

problems contains "TEE not accepted" if {
	both
	not lib.claim(q, "tee") in {"SEV-SNP", "TDX"}
}

problems contains "measurement not allowed for this job" if {
	both
	not allowed
}

allowed if {
	m := lib.spec("measurements")
	is_array(m)
	lib.claim(q, "measurement") in m
}

problems contains "the quote's report data is not the result hash" if {
	both
	lib.differs(lib.claim(r, "resultSha256"), lib.claim(q, "reportData"))
}

problems contains "job is not the one asked for" if {
	both
	lib.differs(lib.spec("jobSha256"), lib.claim(r, "jobSha256"))
}
