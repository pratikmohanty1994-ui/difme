# FR-03: software, the CI runner reports the requester's test suite passing on the delivered artefact; or a factory
# QC credential for the parts ordered.
package difme.fulfil.fr03_build

import data.difme.fulfil.lib
import rego.v1

ci := lib.find(input.proof, "TEST_SUITE", "ci")

qc := lib.find(input.proof, "QC_CREDENTIAL", "qc")

problems contains "a TEST_SUITE attestation by ci:* or a QC_CREDENTIAL by qc:* is required" if {
	not ci
	not qc
}

problems contains "test suite is not the one asked for" if lib.differs(lib.spec("testSuiteSha256"), lib.claim(ci, "testSuiteSha256"))

problems contains "test suite result is not PASS" if lib.claim(ci, "result") != "PASS"

problems contains "artefact hash missing" if {
	ci
	not artefact_ok
}

artefact_ok if {
	h := lib.claim(ci, "artifactSha256")
	is_string(h)
	regex.match(`^[0-9a-f]{64}$`, h)
}

problems contains "builder is not the awarded provider" if lib.differs(input.context.provider, lib.claim(ci, "builtBy"))

# the QC credential counts only when there is no CI attestation
problems contains "part is not the one ordered" if {
	not ci
	lib.differs(lib.spec("partNumber"), lib.claim(qc, "partNumber"))
}

problems contains "QC result is not PASS" if {
	not ci
	lib.claim(qc, "result") != "PASS"
}

problems contains "QC passed fewer parts than ordered" if {
	not ci
	lib.num(lib.claim(qc, "quantity")) < lib.num(lib.spec("quantity"))
}

problems contains "manufacturer is not the awarded provider" if {
	not ci
	lib.differs(input.context.provider, lib.claim(qc, "manufacturer"))
}
