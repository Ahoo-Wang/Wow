# The rehearsal host's image, the "service's own image" deploy/migrate-data's init container copies the lib from, as a
# service's image is built (deploy/eshop-catalog/Dockerfile). Never run here: the rehearsal runs the host on the runner.
# From the repository root, after ./gradlew :migration-rehearsal:installDist:
#   docker build -f test/migration-rehearsal/rehearsal/kind/Dockerfile -t wow-migration-rehearsal:local test/migration-rehearsal
FROM dragonwell-registry.cn-hangzhou.cr.aliyuncs.com/dragonwell/dragonwell:25-ubuntu@sha256:0b4865cf58cfd0bbbfc6e0194c6b5be0da4ef11dd9e636a46f462c25dc2efd45

RUN groupadd -r -g 10001 appgroup && useradd -r -u 10001 -g appgroup appuser
COPY --chown=10001:10001 build/install/migration-rehearsal /opt/migration-rehearsal
USER 10001
ENTRYPOINT ["/opt/migration-rehearsal/bin/migration-rehearsal"]
