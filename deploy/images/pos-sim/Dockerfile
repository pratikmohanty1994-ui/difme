# pos-sim (services/pos-sim, ADR-026): POS terminal + chip card simulator. Builds the hsm module first (its public EMV
# code: EmvPerso, PersoFile). Context: repo root.
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src
COPY services/hsm/pom.xml hsm/pom.xml
COPY services/hsm/src hsm/src
RUN mvn -q -B -f hsm/pom.xml -DskipTests install
COPY services/pos-sim/pom.xml pos-sim/pom.xml
COPY services/pos-sim/src pos-sim/src
RUN mvn -q -B -f pos-sim/pom.xml -DskipTests package dependency:copy-dependencies -DoutputDirectory=target/lib -DincludeScope=runtime

FROM eclipse-temurin:25-jre
RUN apt-get update && apt-get -y upgrade && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/pos-sim/target/classes classes
COPY --from=build /src/pos-sim/target/lib lib
USER 185
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70"
ENTRYPOINT ["java", "-cp", "/app/classes:/app/lib/*", "dev.difme.possim.Main"]
