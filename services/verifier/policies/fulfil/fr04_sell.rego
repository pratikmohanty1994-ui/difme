# FR-04: the carrier delivered the sold item to the buyer, and the return window has run out without a return.
package difme.fulfil.fr04_sell

import data.difme.fulfil.lib
import rego.v1

d := lib.find(input.proof, "DELIVERY", "carrier")

problems contains "a DELIVERY attestation by carrier:* is required" if not d

problems contains "carrier status is not DELIVERED" if lib.claim(d, "status") != "DELIVERED"

problems contains "listing is not the one sold" if lib.differs(lib.spec("listingId"), lib.claim(d, "listingId"))

problems contains "return window still open" if {
	window := max([0, lib.num(lib.spec("returnWindowDays")) * 86400000])
	lib.num(lib.claim(d, "deliveredAtMs")) + window > input.context.nowMs
}

problems contains "the item was returned" if {
	d
	lib.find(input.proof, "RETURN", "carrier")
}
