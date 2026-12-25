# A phone for the cluster check (edge/phone-sim, ADR-016): the app's core, driven by ci/phone-check.py. Nothing deploys it.
# Context: repo root. Cross-compiled on the build platform like the hub's image.
FROM --platform=$BUILDPLATFORM rust:1.97-bookworm AS build
ARG TARGETARCH
RUN case "$TARGETARCH" in \
      arm64) apt-get update -qq && apt-get install -y -qq gcc-aarch64-linux-gnu >/dev/null && rustup target add aarch64-unknown-linux-gnu ;; \
      amd64) rustup target add x86_64-unknown-linux-gnu ;; esac
ENV CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER=aarch64-linux-gnu-gcc CC_aarch64_unknown_linux_gnu=aarch64-linux-gnu-gcc
WORKDIR /src
COPY api/proto /src/api/proto
COPY services/hub /src/services/hub
COPY services/attestation /src/services/attestation
COPY edge /src/edge
WORKDIR /src/edge
RUN T=$([ "$TARGETARCH" = arm64 ] && echo aarch64-unknown-linux-gnu || echo x86_64-unknown-linux-gnu) \
    && cargo build --release --locked --target "$T" -p difme-phone-sim && cp "target/$T/release/difme-phone-sim" /phone-sim

FROM gcr.io/distroless/cc-debian12:nonroot
COPY --from=build /phone-sim /usr/local/bin/phone-sim
ENTRYPOINT ["/usr/local/bin/phone-sim"]
