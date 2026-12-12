# FR-06: both ends sign the same telemetry handshake for the whole window; or the provider's HTTP 402 receipt.
package difme.fulfil.fr06_rent

import data.difme.fulfil.lib
import rego.v1

receipt := lib.find(input.proof, "HTTP402_RECEIPT", "provider")

prov := lib.find(input.proof, "TELEMETRY", "provider")

cons := lib.find(input.proof, "TELEMETRY", "consumer")

problems contains "402 receipt is not from the awarded provider" if lib.differs(input.context.provider, receipt.issuer)

problems contains "402 receipt amount differs from the amount paid" if lib.num(lib.claim(receipt, "amountMinor")) != input.context.principalMinor

problems contains "402 receipt is for another resource" if lib.differs(lib.spec("resource"), lib.claim(receipt, "resource"))

# without a 402 receipt: the telemetry handshake
problems contains "TELEMETRY from both provider:* and consumer:*, or an HTTP402_RECEIPT, is required" if {
	not receipt
	not both
}

both if {
	prov
	cons
}

problems contains "telemetry is not from the awarded provider" if {
	not receipt
	both
	lib.differs(input.context.provider, prov.issuer)
}

problems contains "telemetry is not from the consumer named" if {
	not receipt
	both
	lib.differs(lib.spec("consumer"), cons.issuer)
}

problems contains concat("", ["handshake ", k, " differs between the two ends"]) if {
	not receipt
	both
	some k in ["sessionId", "digest"]
	lib.differs(lib.claim(prov, k), lib.claim(cons, k))
}

problems contains concat("", [a.issuer, " telemetry does not cover the rented window"]) if {
	not receipt
	both
	some a in [prov, cons]
	not covers(a)
}

covers(a) if {
	lib.num(lib.claim(a, "fromMs")) <= lib.num(lib.spec("fromMs"))
	lib.num(lib.claim(a, "toMs")) >= lib.num(lib.spec("toMs"))
}
