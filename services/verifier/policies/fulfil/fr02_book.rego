# FR-02: the PNR the carrier issued, ticketed, for the fare paid, for the passenger profile asked.
package difme.fulfil.fr02_book

import data.difme.fulfil.lib
import rego.v1

t := lib.find(input.proof, "PNR", "carrier")

problems contains "a PNR attestation by carrier:* is required" if not t

problems contains "PNR must be 6 letters or digits" if {
	t
	not pnr_ok
}

pnr_ok if {
	p := lib.claim(t, "pnr")
	is_string(p)
	regex.match(`^[A-Z0-9]{6}$`, p)
}

problems contains "booking status is not TICKETED" if lib.claim(t, "status") != "TICKETED"

problems contains "fare differs from the amount paid" if lib.num(lib.claim(t, "fareMinor")) != input.context.principalMinor

problems contains "passenger profile is not the one asked for" if lib.differs(lib.spec("passengerRef"), lib.claim(t, "passengerRef"))

problems contains "booking agent is not the awarded provider" if lib.differs(input.context.provider, lib.claim(t, "bookedBy"))
