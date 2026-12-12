# FR-05: the depository confirms the securities credited to the owner's account at no more than the price paid.
package difme.fulfil.fr05_grow

import data.difme.fulfil.lib
import rego.v1

d := lib.find(input.proof, "DEPOSITORY_CONFIRMATION", "depository")

problems contains "a DEPOSITORY_CONFIRMATION attestation by depository:* is required" if not d

problems contains "ISIN is not the one asked for" if lib.differs(lib.spec("isin"), lib.claim(d, "isin"))

problems contains "ISIN malformed" if {
	i := lib.claim(d, "isin")
	is_string(i)
	not regex.match(`^[A-Z]{2}[A-Z0-9]{9}[0-9]$`, i)
}

problems contains "quantity differs from the order" if lib.num(lib.claim(d, "quantity")) != lib.num(lib.spec("quantity"))

problems contains "beneficiary account is not the one asked for" if lib.differs(lib.spec("accountRef"), lib.claim(d, "accountRef"))

problems contains "consideration above the amount paid" if lib.num(lib.claim(d, "considerationMinor")) > input.context.principalMinor

problems contains "depository status is not CREDITED" if lib.claim(d, "status") != "CREDITED"
