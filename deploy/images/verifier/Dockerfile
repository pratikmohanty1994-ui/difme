# DIFME verifier node (ADR-036 §5, ADR-037). Context: repo root (the build reads api/proto). Built natively per arch on a
# matching runner (images.yml), like the other Rust services with heavy native dependencies.
#
# The Tier 1 checkers, each pinned (a commit id, or a release checked against its sha256) because the kernel digests a
# TaskSpec pins cover their bytes:
#   Z3 4.15.4 (MIT)            the release binary, per arch
#   Carcara (Apache-2.0)       ufmg-smite/carcara at a commit on main (1.1.0, the last release, predates cvc5's current
#                              Alethe output)
#   Ethos (BSD-3-Clause)       cvc5/ethos at the commit cvc5 1.5.0 names (contrib/get-ethos-checker), with the CPC
#                              signature from cvc5 1.5.0 (proofs/eo/cpc)
#   drat-trim (MIT)            marijnheule/drat-trim at a commit
#   TLC 1.8.0 (MIT)            tla2tools.jar, from our image of 2026-12-13: upstream rebuilds its pre-release asset every day.
#                              For a newer one, take upstream's, re-check the specs and mutants, and set its checksum.
#                              1.7.4 does not name a violated temporal property, which the mutants and the kernel need)
#   Apalache 0.63.0 (Apache-2.0)
# Tier 3: OPA 1.4.2 (Apache-2.0), the release binary per arch, compiles the fulfilment policies (services/verifier/policies)
# to Wasm at build time; the node runs them in Wasmtime and never ships OPA itself.
# The test stage runs the whole suite with every checker present, and the final image depends on it, so an image whose
# kernels do not behave as tested is never built.

FROM rust:1.97-bookworm AS build
ARG TARGETARCH
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends cmake libgmp-dev m4 unzip >/dev/null
WORKDIR /tools
# fetch <repo> <commit> <dir>: exactly that commit, nothing else
RUN printf '#!/bin/sh\nset -eu\ngit init -q "$3"\ngit -C "$3" fetch -q --depth 1 "https://github.com/$1" "$2"\ngit -C "$3" checkout -q FETCH_HEAD\n' > /usr/local/bin/fetch && chmod +x /usr/local/bin/fetch
RUN fetch marijnheule/drat-trim 2e3b2dc0ecf938addbd779d42877b6ed69d9a985 drat-trim \
    && make -C drat-trim drat-trim >/dev/null && install -s drat-trim/drat-trim /tools/bin/drat-trim -D
RUN fetch cvc5/ethos 74756fb0c4a8be42e0867c4fb718c012172d5507 ethos \
    && cmake -S ethos -B ethos/build -DCMAKE_BUILD_TYPE=Release >/dev/null && make -C ethos/build -j"$(nproc)" ethos >/dev/null \
    && install -s ethos/build/src/ethos /tools/bin/ethos
RUN git init -q cvc5 && git -C cvc5 sparse-checkout set proofs/eo/cpc \
    && git -C cvc5 fetch -q --depth 1 --filter=blob:none https://github.com/cvc5/cvc5 2a078f06930b52bdfaa46e31d8443504b2a98c63 \
    && git -C cvc5 checkout -q FETCH_HEAD && cp -r cvc5/proofs/eo/cpc /tools/cpc && cp cvc5/COPYING /tools/cvc5-COPYING
# Carcara pins an older toolchain in rust-toolchain.toml; it builds with this image's
RUN fetch ufmg-smite/carcara 819f30914665019898cbad7e09d3962053b6f97a carcara && rm -f carcara/rust-toolchain.toml \
    && cargo build -q --release --locked --manifest-path carcara/Cargo.toml && install -s carcara/target/release/carcara /tools/bin/carcara
RUN case "$TARGETARCH" in \
      amd64) z=z3-4.15.4-x64-glibc-2.39 s=a41b690e89c343931471506cdc6d957b6044a200fd2d240cc017432afdff7d3e ;; \
      arm64) z=z3-4.15.4-arm64-glibc-2.34 s=9e832578e28d9ed51a79b97948728a874854a3c38ee49e7aae05e7d6e0e93508 ;; \
      *) echo "no Z3 build for $TARGETARCH" >&2; exit 1 ;; esac \
    && curl -fsSL -o z3.zip "https://github.com/Z3Prover/z3/releases/download/z3-4.15.4/$z.zip" \
    && echo "$s  z3.zip" | sha256sum -c - && unzip -q z3.zip && install "$z/bin/z3" /tools/bin/z3 && cp "$z/LICENSE.txt" /tools/z3-LICENSE
COPY --from=ghcr.io/pratikmohanty1994-ui/difme-verifier:0.1.0@sha256:ac365f28d8b4fcc04025416893226e7c304ed8f8b5fa691deedbd231074f82a1 /opt/verifier/lib/tla2tools.jar /tools/tla2tools.jar
RUN echo "60f4f0a3d591b159868005c3a00c76859b4cd709a8a7817a414b6e9380f0875f  /tools/tla2tools.jar" | sha256sum -c - \
    && curl -fsSL -o apalache.tgz https://github.com/apalache-mc/apalache/releases/download/v0.63.0/apalache.tgz \
    && echo "0d135c7a5756a0bb47174a6767ca05dbebbc6ad3e2254f0f19fa574ea86d4da8  apalache.tgz" | sha256sum -c - \
    && tar xzf apalache.tgz && cp apalache/lib/apalache.jar /tools/apalache.jar && cp apalache/LICENSE /tools/apalache-LICENSE
RUN mkdir -p /tools/licenses && mv /tools/*-LICENSE /tools/cvc5-COPYING /tools/licenses/ \
    && cp drat-trim/LICENSE /tools/licenses/drat-trim-LICENSE && cp ethos/COPYING /tools/licenses/ethos-COPYING \
    && cp carcara/LICENSE /tools/licenses/carcara-LICENSE

RUN case "$TARGETARCH" in \
      amd64) s=2c0ccdbbe0b8e2a5d12d9c42d92f1f34f494ffb32d1f3c4ddc36101be637d66f ;; \
      arm64) s=facd6a9ea375c6299701f86b90b470e52305c5726c4f136e2980fa6123ae9613 ;; \
      *) echo "no OPA build for $TARGETARCH" >&2; exit 1 ;; esac \
    && curl -fsSL -o /usr/local/bin/opa "https://github.com/open-policy-agent/opa/releases/download/v1.4.2/opa_linux_${TARGETARCH}_static" \
    && echo "$s  /usr/local/bin/opa" | sha256sum -c - && chmod +x /usr/local/bin/opa

WORKDIR /src
COPY api/proto /src/api/proto
COPY services/verifier /src/services/verifier
WORKDIR /src/services/verifier
RUN policies/build.sh /usr/local/bin/opa /tools/policy
RUN cargo build --release --locked && install -s target/release/difme-verifier /tools/bin/verifier \
    && cargo test --release --locked --no-run --message-format=json 2>/dev/null \
       | grep -o '"executable":"[^"]*/deps/[^"]*"' | cut -d'"' -f4 | xargs -I{} install -D -t /tests/ {}

FROM eclipse-temurin:21-jre-noble AS runtime
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends libgmp10 >/dev/null && rm -rf /var/lib/apt/lists/*
COPY --from=build /tools/bin /opt/verifier/bin
COPY --from=build /tools/cpc /opt/verifier/cpc
COPY --from=build /tools/tla2tools.jar /tools/apalache.jar /opt/verifier/lib/
COPY --from=build /tools/licenses /opt/verifier/licenses
COPY --from=build /tools/policy /opt/verifier/policy
ENV VERIFIER_Z3=/opt/verifier/bin/z3 \
    VERIFIER_CARCARA=/opt/verifier/bin/carcara \
    VERIFIER_ETHOS=/opt/verifier/bin/ethos \
    VERIFIER_CPC_SIGNATURE=/opt/verifier/cpc \
    VERIFIER_DRAT_TRIM=/opt/verifier/bin/drat-trim \
    VERIFIER_JAVA=/opt/java/openjdk/bin/java \
    VERIFIER_TLA2TOOLS=/opt/verifier/lib/tla2tools.jar \
    VERIFIER_APALACHE=/opt/verifier/lib/apalache.jar \
    VERIFIER_POLICY=/opt/verifier/policy

FROM runtime AS test
# the test binaries read their fixtures from the source path they were built at
COPY services/verifier/tests/fixtures /src/services/verifier/tests/fixtures
COPY services/verifier/policies/vectors.json /src/services/verifier/policies/vectors.json
COPY --from=build /tests /tests
RUN VERIFIER_REQUIRE_ALL=1 sh -c 'for t in /tests/*; do "$t" || exit 1; done' && touch /tests.ok

FROM runtime
COPY --from=test /tests.ok /opt/verifier/tests.ok
USER 65532:65532
EXPOSE 8443
ENTRYPOINT ["/opt/verifier/bin/verifier"]
