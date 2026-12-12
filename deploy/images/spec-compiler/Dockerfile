# DIFME spec compiler and front door (ADR-037 §3, ADR-038). Context: repo root (the build reads api/jsonschema and
# verticals). Built natively per arch on a matching runner (images.yml), like the verifier.
#
# The solvers and the checker, each pinned (a release checked against its sha256, or a commit id):
#   Z3 4.15.4 (MIT)             the release binary, per arch (the same build the verifier runs)
#   cvc5 1.5.0 (BSD-3-Clause)   the static release binary, per arch; it writes the CPC proofs
#   Ethos (BSD-3-Clause)        cvc5/ethos at the commit cvc5 1.5.0 names, with cvc5 1.5.0's CPC signature
#                               (the same checker the verifier's smt-unsat-cpc kernel runs)
# The build stage runs the module's whole test suite with all three present (SPEC_REQUIRE_SOLVERS=1), so an image
# whose audit does not behave as tested is never built.

FROM ubuntu:24.04 AS tools
ARG TARGETARCH
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends ca-certificates curl unzip git cmake g++ make libgmp-dev >/dev/null
WORKDIR /tools
RUN git init -q ethos && git -C ethos fetch -q --depth 1 https://github.com/cvc5/ethos 74756fb0c4a8be42e0867c4fb718c012172d5507 \
    && git -C ethos checkout -q FETCH_HEAD && cmake -S ethos -B ethos/build -DCMAKE_BUILD_TYPE=Release >/dev/null \
    && make -C ethos/build -j"$(nproc)" ethos >/dev/null && install -s -D ethos/build/src/ethos /tools/bin/ethos
RUN git init -q cvc5 && git -C cvc5 sparse-checkout set proofs/eo/cpc \
    && git -C cvc5 fetch -q --depth 1 --filter=blob:none https://github.com/cvc5/cvc5 2a078f06930b52bdfaa46e31d8443504b2a98c63 \
    && git -C cvc5 checkout -q FETCH_HEAD && cp -r cvc5/proofs/eo/cpc /tools/cpc
RUN case "$TARGETARCH" in \
      amd64) z=z3-4.15.4-x64-glibc-2.39 zs=a41b690e89c343931471506cdc6d957b6044a200fd2d240cc017432afdff7d3e \
             c=cvc5-Linux-x86_64-static cs=1627d6a1debbb64d1f7ae3659233d8e14e1ac53db22c1f4e5663da8972ddd6a6 ;; \
      arm64) z=z3-4.15.4-arm64-glibc-2.34 zs=9e832578e28d9ed51a79b97948728a874854a3c38ee49e7aae05e7d6e0e93508 \
             c=cvc5-Linux-arm64-static cs=c45433d352b5ca1af8ccbccd222cc2e2fa4e7b0d83a7a86372e02e2d49883f7e ;; \
      *) echo "no solver builds for $TARGETARCH" >&2; exit 1 ;; esac \
    && curl -fsSL -o z3.zip "https://github.com/Z3Prover/z3/releases/download/z3-4.15.4/$z.zip" && echo "$zs  z3.zip" | sha256sum -c - \
    && curl -fsSL -o cvc5.zip "https://github.com/cvc5/cvc5/releases/download/cvc5-1.5.0/$c.zip" && echo "$cs  cvc5.zip" | sha256sum -c - \
    && unzip -q z3.zip && unzip -q cvc5.zip && install "$z/bin/z3" /tools/bin/z3 && install "$c/bin/cvc5" /tools/bin/cvc5 \
    && mkdir -p /tools/licenses && cp "$z/LICENSE.txt" /tools/licenses/z3-LICENSE && cp "$c/COPYING" /tools/licenses/cvc5-COPYING \
    && cp ethos/COPYING /tools/licenses/ethos-COPYING

FROM maven:3.9.11-eclipse-temurin-25-noble AS build
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends libgmp10 >/dev/null && rm -rf /var/lib/apt/lists/*
COPY --from=tools /tools/bin /opt/spec/bin
COPY --from=tools /tools/cpc /opt/spec/cpc
WORKDIR /src
COPY api/jsonschema /src/api/jsonschema
COPY verticals /src/verticals
COPY services/core/pom.xml /src/services/core/pom.xml
COPY services/core/spec-compiler /src/services/core/spec-compiler
# the module alone (its parent by relative path), so the image does not need the other core modules
RUN \
    SPEC_Z3=/opt/spec/bin/z3 SPEC_CVC5=/opt/spec/bin/cvc5 SPEC_ETHOS=/opt/spec/bin/ethos SPEC_CPC_SIGNATURE=/opt/spec/cpc SPEC_REQUIRE_SOLVERS=1 \
    sh -c 'for try in 1 2 3; do mvn -B -ntp -q -f services/core/spec-compiler/pom.xml package && exit 0; sleep $((try * 30)); done; exit 1'

FROM eclipse-temurin:25-jre
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends libgmp10 >/dev/null && rm -rf /var/lib/apt/lists/*
COPY --from=tools /tools/bin /opt/spec/bin
COPY --from=tools /tools/cpc /opt/spec/cpc
COPY --from=tools /tools/licenses /opt/spec/licenses
WORKDIR /deployments
COPY --from=build --chown=185 /src/services/core/spec-compiler/target/quarkus-app/ ./
USER 185
# as services/core/Dockerfile.jvm; the solvers run as child processes with their own time limits
ENV JAVA_OPTS_APPEND="-XX:+UseCompactObjectHeaders -XX:MaxRAMPercentage=40 -XX:MaxDirectMemorySize=32m -XX:+UseG1GC -Xss512k -XX:ReservedCodeCacheSize=64m -XX:+ExitOnOutOfMemoryError -Dio.netty.allocator.numDirectArenas=2 -Dio.netty.allocator.numHeapArenas=2 -Dio.netty.allocator.maxOrder=7" \
    MALLOC_ARENA_MAX=2 \
    QUARKUS_VERTX_EVENT_LOOPS_POOL_SIZE=2 \
    QUARKUS_HTTP_HOST=0.0.0.0
EXPOSE 8096
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS_APPEND -jar /deployments/quarkus-run.jar"]
