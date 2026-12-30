# Wow Insights portal image: `./gradlew :analytics-insights-server:installDist`
# after `pnpm --filter wow-analytics-insights-console... build`, which packs the SPA into ui/.
# Zero standalone database: composes the Federated Dataset BFF (`wow.bff.datasets.*`) and
# optional view-store relay (`wow.console.view-store.*`).
ARG APP_NAME=analytics-insights-server
ARG WORK_HOME=/opt/${APP_NAME}

# JDK 25 pinned by digest.
FROM dragonwell-registry.cn-hangzhou.cr.aliyuncs.com/dragonwell/dragonwell:25-ubuntu@sha256:0b4865cf58cfd0bbbfc6e0194c6b5be0da4ef11dd9e636a46f462c25dc2efd45 AS base

FROM base AS build
ARG WORK_HOME
ARG APP_NAME

WORKDIR ${WORK_HOME}
COPY build/install/${APP_NAME} .

FROM base AS run
ARG WORK_HOME

RUN groupadd -r -g 10001 appgroup && useradd -r -u 10001 -g appgroup appuser

COPY --from=build --chown=10001:10001 ${WORK_HOME} ${WORK_HOME}

WORKDIR ${WORK_HOME}
EXPOSE 8088
HEALTHCHECK --interval=30s --timeout=3s --start-period=30s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8088 && printf 'GET /actuator/health/readiness HTTP/1.1\\r\\nHost: 127.0.0.1\\r\\nConnection: close\\r\\n\\r\\n' >&3 && read -r -t 2 proto status _ <&3 && [[ \"$proto\" == HTTP/1.[01] && \"$status\" == 200 ]] || exit 1"]

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError"

USER 10001
STOPSIGNAL SIGTERM

ENTRYPOINT ["bin/analytics-insights-server"]
