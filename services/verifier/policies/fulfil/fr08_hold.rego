# FR-08: release by both signatures, a time lock that has expired, or an oracle's condition proof; always with the
# custodian, who is the awarded provider.
package difme.fulfil.fr08_hold

import data.difme.fulfil.lib
import rego.v1

custody := lib.find(input.proof, "CUSTODY", "custodian")

mode := lib.spec("release")

problems contains "a CUSTODY attestation by custodian:* is required" if not custody

problems contains "custodian is not the awarded provider" if {
	custody
	lib.differs(lib.party(input.context.provider), lib.party(custody.issuer))
}

problems contains "custody amount differs from the amount held" if lib.num(lib.claim(custody, "amountMinor")) != input.context.principalMinor

problems contains "release not signed by every required signer" if {
	custody
	mode == "DUAL_SIGN"
	not signed_by_all
}

signed_by_all if {
	need := lib.spec("signers")
	is_array(need)
	signers := {a.issuer | some a in input.proof; a.type == "RELEASE"}
	every s in need { s in signers }
}

problems contains "custody time lock differs from the request" if {
	mode == "TIME_LOCK"
	lib.num(lib.claim(custody, "unlockAtMs")) != lib.num(lib.spec("unlockAtMs"))
}

problems contains "time lock has not expired" if {
	custody
	mode == "TIME_LOCK"
	input.context.nowMs < lib.num(lib.spec("unlockAtMs"))
}

problems contains "a CONDITION_MET attestation by oracle:* is required" if {
	custody
	mode == "CONDITION"
	not lib.find(input.proof, "CONDITION_MET", "oracle")
}

problems contains "condition is not the one asked for" if {
	custody
	mode == "CONDITION"
	lib.differs(lib.spec("conditionId"), lib.claim(lib.find(input.proof, "CONDITION_MET", "oracle"), "conditionId"))
}

problems contains "release mode must be DUAL_SIGN, TIME_LOCK or CONDITION" if {
	custody
	not mode in {"DUAL_SIGN", "TIME_LOCK", "CONDITION"}
}
