# syntax=docker/dockerfile:1.7

# symbanta - privacy-friendly, free and open-source software analytics platform
#
# SPDX-License-Identifier: MIT
# Copyright © Josep Bigorra <jjbigorra@gmail.com>

# The image a deployment runs: the Spring Boot jar and a JRE, and nothing else.
#
# Two stages, the way the other projects' images are built.  The builder has
# the JDK and Maven and produces `target/symbanta-*.jar' (fabrikt generates the
# HTTP layer from `src/main/resources/openapi.yaml' during `generate-sources',
# so the whole source tree and not only `pom.xml' is the input); the runtime
# stage carries the JRE, the jar and `packaging/container/serve'.
#
# What the application needs from a deployment it reads from the environment,
# the standard Spring names: `SPRING_DATASOURCE_URL', `SPRING_DATASOURCE_USERNAME',
# `SPRING_DATASOURCE_PASSWORD', `SERVER_PORT'.  The default datasource in
# `application.yaml' is a SQLite file, `symbanta.db' in the working directory,
# so mounting a volume at `/app/data' (or at `/app') keeps every byte of state
# across restarts; `SPRING_DATASOURCE_URL' pointing at a PostgreSQL server is
# the other deployment the same jar serves.  Flyway migrates the schema on boot
# either way, and the log is the console, which is the container's log.
#
# A host that runs the container with the host's network namespace
# (`--network=host', which is what heks-vps does, so the server listens on the
# loopback port nginx proxies to) reaches a PostgreSQL there as `localhost:5432'.

FROM docker.io/library/maven:3.9-eclipse-temurin-25-alpine AS builder

ARG VERSION=dev

WORKDIR /src

COPY pom.xml ./
COPY src ./src

# `-B` keeps the log one line per artefact instead of a progress bar; the tests
# are the CI's business, not the image build's, and a Testcontainers suite has
# no Docker inside a Docker build.
RUN mvn -B clean package -DskipTests \
    && cp target/symbanta-*.jar /src/application.jar

FROM docker.io/library/eclipse-temurin:25-jre-alpine AS runtime

ARG VERSION=dev

ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    TZ=UTC \
    SERVER_PORT=8080

LABEL org.opencontainers.image.title="symbanta" \
      org.opencontainers.image.description="Privacy-friendly, free and open-source software analytics platform" \
      org.opencontainers.image.url="https://github.com/jjba23/symbanta" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.version="${VERSION}"

# `curl` is what a health check on the host reaches the actuator endpoint
# with; `tzdata` is what makes `TZ` mean anything for the log timestamps.
RUN apk add --no-cache ca-certificates-bundle curl tzdata

WORKDIR /app

COPY --from=builder /src/application.jar /app/application.jar
COPY packaging/container/serve /app/serve

RUN chmod 0755 /app/serve

EXPOSE 8080

ENTRYPOINT ["/app/serve"]
