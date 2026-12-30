# The analytics catalog service image (decisions D238, D241): `./gradlew :analytics-catalog-server:installDist`
# after `pnpm --filter wow-analytics-catalog-console... build`, which puts the data-owner console in the distribution's
# ui/. image-deploy.yml builds it and tags only the release version: a pre-release never moves `latest`.
# Callers: the image trusts no Wow-* identity header, and runs CoSec only in its `cosec` profile
# (SPRING_PROFILES_ACTIVE=cosec), CoSec's gateway mode behind the CoSec gateway: the gateway verifies each request's
# credential and forwards the identity it verified in CoSec-Identity, which the service reads, with no secret (decision
# D296), so only the gateway may reach it. Without CoSec it starts in a development
# profile alone (SPRING_PROFILES_ACTIVE=dev, of wow.dev-profiles), for a local run, which takes the callers from the
# Wow-User, Wow-Tenant and Wow-Roles headers any client sets: elsewhere the service refuses to start. The warehouse it reads is
# WOW_CLICKHOUSE_ENDPOINT (wow.clickhouse.endpoint); the `postgres` profile keeps the sources on PostgreSQL.
ARG APP_NAME=analytics-catalog-server
ARG WORK_HOME=/opt/${APP_NAME}

# JDK 25, as Wow recommends to run on, pinned by digest.
FROM dragonwell-registry.cn-hangzhou.cr.aliyuncs.com/dragonwell/dragonwell:25-ubuntu@sha256:0b4865cf58cfd0bbbfc6e0194c6b5be0da4ef11dd9e636a46f462c25dc2efd45 AS base

FROM base AS build
ARG WORK_HOME
ARG APP_NAME

WORKDIR ${WORK_HOME}
COPY build/install/${APP_NAME} .

FROM base AS run
ARG WORK_HOME

# A numeric user, so a pod's runAsNonRoot can verify it.
RUN groupadd -r -g 10001 appgroup && useradd -r -u 10001 -g appgroup appuser

COPY --from=build --chown=10001:10001 ${WORK_HOME} ${WORK_HOME}

WORKDIR ${WORK_HOME}
# The HTTP routes and the console; 9097 is the node's internal port (wow.internal.port), which only the platform's own
# pods may reach (a NetworkPolicy, decision D300): it takes no token.
EXPOSE 8087 9097
# The node's readiness, as Kubernetes' probe reads it. Plain bash, so the check needs no curl in the image.
HEALTHCHECK --interval=30s --timeout=3s --start-period=60s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8087 && printf 'GET /actuator/health/readiness HTTP/1.1\\r\\nHost: 127.0.0.1\\r\\nConnection: close\\r\\n\\r\\n' >&3 && read -r -t 2 proto status _ <&3 && [[ \"$proto\" == HTTP/1.[01] && \"$status\" == 200 ]] || exit 1"]

# The heap is three quarters of the container's memory limit. An OutOfMemoryError ends the process, so its orchestrator
# starts it again and the other nodes take its partitions over; a JAVA_OPTS of your own replaces this (the wow-service
# chart's javaOpts keeps it).
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError"

USER 10001
STOPSIGNAL SIGTERM

ENTRYPOINT ["bin/analytics-catalog-server"]
