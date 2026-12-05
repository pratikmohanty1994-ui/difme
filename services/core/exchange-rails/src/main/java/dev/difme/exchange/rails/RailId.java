package dev.difme.exchange.rails;

import java.util.Arrays;

/** The rails a vertical pack may name in its {@code rails:} list (ADR-018). The id is the pack's spelling. */
public enum RailId {
    CARD_AGENT_CREDENTIAL("card-agent-credential"),
    MERCHANT_PSP_CHECKOUT("merchant-psp-checkout"),
    AGENT_PA_ESCROW("agent-pa-escrow"),
    UPI_RESERVE_PAY("upi-reserve-pay"),
    STABLECOIN("stablecoin"),
    // service verticals FR-02..FR-09 (ADR-020): providers take an order through ProviderPort; open-source simulators
    TRAVEL_BOOKING_API("travel-booking-api"),
    SD_JWT_PRESENTATION("sd-jwt-presentation"),
    CI_RUNNER_POOL("ci-runner-pool"),
    FACTORY_PO("factory-po"),
    CHANNEL_LISTING("channel-listing"),
    LOGISTICS_CAPACITY("logistics-capacity"),
    BROKER_ORDER("broker-order"),
    DEPOSITORY("depository"),
    TOKENIZED_ASSET("tokenized-asset"),
    DATA_CONTRACT("data-contract"),
    HTTP_402("http-402"),
    IOT_LEASE("iot-lease"),
    COMPUTE_GRID("compute-grid"),
    TEE_ATTESTATION("tee-attestation"),
    PA_ESCROW("pa-escrow"),
    MULTISIG_VAULT("multisig-vault"),
    CONSENT_VAULT("consent-vault"),
    VC_ISSUER("vc-issuer"),
    REGISTRY_LOOKUP("registry-lookup"),
    SECURE_ENCLAVE("secure-enclave");

    public final String id;

    RailId(String id) { this.id = id; }

    public static RailId of(String id) {
        return Arrays.stream(values()).filter(r -> r.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown rail '" + id + "'"));
    }
}
