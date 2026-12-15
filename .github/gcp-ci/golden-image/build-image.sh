#!/usr/bin/env bash
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
#
# Builds (or refreshes) the GCE Golden Machine Image in image family `wow-ci-runner`:
#   - Ubuntu 24.04 LTS + Docker + Artifact Registry credential helper
#   - GitHub Actions Runner (pinned version + SHA-256)
#   - Temurin JDK 21 & 25 pre-installed in /opt/hostedtoolcache (instant actions/setup-java)
#   - Node 24 + pnpm + Playwright system libraries
#   - Pre-pulled Testcontainers / GA E2E backend Docker images (pinned by digest)
#   - Optional pre-warmed ~/.gradle/caches/modules-2 from main (huge speedup for :gradle-plugin)
#
# Usage:
#   PROJECT_ID=my-gcp-project REGION=us-central1 ZONE=us-central1-a \
#     .github/gcp-ci/golden-image/build-image.sh

set -euo pipefail

PROJECT_ID="${PROJECT_ID:?Set PROJECT_ID to your GCP project ID}"
REGION="${REGION:-us-central1}"
ZONE="${ZONE:-us-central1-a}"
SUBNET="${SUBNET:-wow-ci-subnet}"
RUNNER_SA="${RUNNER_SA:-wow-ci-runner-sa@${PROJECT_ID}.iam.gserviceaccount.com}"
IMAGE_FAMILY="${IMAGE_FAMILY:-wow-ci-runner}"
IMAGE_NAME="${IMAGE_FAMILY}-$(date -u +%Y%m%d-%H%M%S)"
BUILDER_VM="wow-ci-image-builder-$(date -u +%Y%m%d%H%M%S)"
PREWARM_GRADLE="${PREWARM_GRADLE:-true}"
WOW_REPO_URL="${WOW_REPO_URL:-https://github.com/Ahoo-Wang/Wow.git}"

# renovate: datasource=github-release-attachments depName=actions/runner
RUNNER_VERSION="v2.339.0"
RUNNER_SHA256="f0838d46be1acab720e7d01fdb60ff7b3b5b6c763c3de9d045aadfcbbb4a1599"

# Pinned backend images (kept aligned with .github/ga-e2e/ and Renovate-managed).
# renovate: datasource=docker
POSTGRES_IMAGE=postgres:17.11-alpine@sha256:266d3c257594e195b309ae9d1805e54c788f1d7b375f56bf6c367aac6c917e7b
# renovate: datasource=docker
MONGO_IMAGE=mongo:8.0.38@sha256:9441accde1ef1963cd2c03f8b375d0e68fd0eec1ee087fb5735a4a688023e4f4
# renovate: datasource=docker
KAFKA_IMAGE=apache/kafka:3.9.1@sha256:4ceccc577f03f51f6af8dbfda55194d0d892f4fa7913ffbded567ce3895622ed
# renovate: datasource=docker
CLICKHOUSE_IMAGE=clickhouse/clickhouse-server:25.3.14.14-alpine@sha256:a4e8cf46e526a06f4f52d22f7fa8d07472b55d3c896d7ca3f159e249be38ae62
# renovate: datasource=docker
ELASTICSEARCH_IMAGE=docker.elastic.co/elasticsearch/elasticsearch:9.5.6@sha256:79b4f1de4c15e6eca824723086a51e5934406d614d410cc11be77748cafac537
# renovate: datasource=docker
REDIS_IMAGE=redis:7.4.11-alpine@sha256:d9436322172a5b482c187bf1f363d3c4fea086fcca6b9c8a94de8f0f39ed3193

cleanup() {
  echo "Cleaning up temporary builder VM ${BUILDER_VM}..."
  gcloud compute instances delete "${BUILDER_VM}" \
    --project="${PROJECT_ID}" --zone="${ZONE}" --quiet >/dev/null 2>&1 || true
}
trap cleanup EXIT

PROVISION_SCRIPT="$(mktemp)"
trap 'rm -f "$PROVISION_SCRIPT"; cleanup' EXIT

cat <<ENV > "${PROVISION_SCRIPT}"
#!/usr/bin/env bash
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
REGION="${REGION}"
RUNNER_VERSION="${RUNNER_VERSION}"
RUNNER_SHA256="${RUNNER_SHA256}"
POSTGRES_IMAGE="${POSTGRES_IMAGE}"
MONGO_IMAGE="${MONGO_IMAGE}"
KAFKA_IMAGE="${KAFKA_IMAGE}"
CLICKHOUSE_IMAGE="${CLICKHOUSE_IMAGE}"
ELASTICSEARCH_IMAGE="${ELASTICSEARCH_IMAGE}"
REDIS_IMAGE="${REDIS_IMAGE}"
PREWARM_GRADLE="${PREWARM_GRADLE}"
WOW_REPO_URL="${WOW_REPO_URL}"
ENV

cat <<'EOF' >> "${PROVISION_SCRIPT}"

apt-get update -qq
apt-get install -y -qq \
  ca-certificates curl git gnupg jq unzip xz-utils zip \
  build-essential docker.io docker-compose-v2 tar zstd \
  libnss3 libatk1.0-0t64 libatk-bridge2.0-0t64 libcups2t64 libdrm2 \
  libxkbcommon0 libxcomposite1 libxdamage1 libxfixes3 libxrandr2 \
  libgbm1 libasound2t64 libpango-1.0-0 libcairo2

systemctl enable --now docker

# Create unprivileged runner user with Docker access and passwordless sudo (matches GitHub ubuntu-latest).
id -u runner >/dev/null 2>&1 || useradd -m -s /bin/bash -G docker,sudo runner
echo 'runner ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/runner
chmod 0440 /etc/sudoers.d/runner

# Configure Docker daemon with sane log limits and BuildKit enabled.
mkdir -p /etc/docker
cat <<'DOCKERCFG' > /etc/docker/daemon.json
{
  "log-driver": "json-file",
  "log-opts": { "max-size": "10m", "max-file": "3" },
  "default-ulimits": {
    "nofile": { "Name": "nofile", "Hard": 65536, "Soft": 65536 }
  },
  "features": { "buildkit": true }
}
DOCKERCFG
systemctl restart docker

# Authenticate Docker with GCP Artifact Registry for the runner user.
su - runner -c "gcloud auth configure-docker ${REGION}-docker.pkg.dev --quiet" || true

# Install GitHub Actions Runner (pinned SHA-256).
mkdir -p /home/runner/actions-runner /opt/hostedtoolcache
chown -R runner:runner /home/runner/actions-runner /opt/hostedtoolcache
cd /home/runner/actions-runner
runner_semver="${RUNNER_VERSION#v}"
archive="actions-runner-linux-x64-${runner_semver}.tar.gz"
curl -fsSLo "$archive" "https://github.com/actions/runner/releases/download/${RUNNER_VERSION}/$archive"
echo "${RUNNER_SHA256}  $archive" | sha256sum --check --strict
tar -xzf "$archive"
rm -f "$archive"
./bin/installdependencies.sh
chown -R runner:runner /home/runner/actions-runner

# Pre-install Temurin JDK 21 and 25 into standard PATH / JAVA_HOME locations.
mkdir -p /usr/lib/jvm
for major in 21 25; do
  curl -fsSL "https://api.adoptium.net/v3/binary/latest/${major}/ga/linux/x64/jdk/hotspot/normal/eclipse" \
    | tar -xz -C /usr/lib/jvm
  dir="$(find /usr/lib/jvm -maxdepth 1 -type d -name "jdk-${major}*" | head -n 1)"
  ln -sfn "$dir" "/usr/lib/jvm/temurin-${major}"
done

# Pre-install Node 24 + pnpm.
curl -fsSL https://deb.nodesource.com/setup_24.x | bash -
apt-get install -y -qq nodejs
corepack enable

# Pre-pull pinned Testcontainers / GA E2E images so integration shards skip cold pulls.
for img in \
  "${POSTGRES_IMAGE}" \
  "${MONGO_IMAGE}" \
  "${KAFKA_IMAGE}" \
  "${CLICKHOUSE_IMAGE}" \
  "${ELASTICSEARCH_IMAGE}" \
  "${REDIS_IMAGE}"; do
  docker pull "$img"
done

# Optional: pre-warm ~/.gradle/caches/modules-2 from main so even :gradle-plugin TestKit starts warm.
if [ "${PREWARM_GRADLE}" = "true" ]; then
  sudo -u runner env HOME=/home/runner WOW_REPO_URL="${WOW_REPO_URL}" bash <<'PREWARM'
set -euo pipefail
export JAVA_HOME=/usr/lib/jvm/temurin-21
export PATH="$JAVA_HOME/bin:$PATH"
tmpdir=$(mktemp -d)
trap 'rm -rf "$tmpdir"' EXIT
git clone --depth 1 "${WOW_REPO_URL}" "$tmpdir/Wow"
mkdir -p "$HOME/.gradle/init.d"
cp "$tmpdir/Wow/.github/gradle/ci-mirror.init.gradle.kts" "$HOME/.gradle/init.d/"
cd "$tmpdir/Wow"
./gradlew --no-daemon --stacktrace :gradle-plugin:testClasses :eshop-catalog-server:classes >/dev/null 2>&1 || true
./gradlew --stop || true
find "$HOME/.gradle/caches" -name '*.lock' -delete || true
PREWARM
fi

# Remove pre-warm JDKs from /usr/lib/jvm so Gradle toolchain auto-detection resolves the
# exact actions/setup-java JDK (JAVA_HOME / JAVA_HOME_*_X64) at runtime, matching ubuntu-latest.
rm -rf /usr/lib/jvm/jdk-* /usr/lib/jvm/temurin-*

# Clean temporary apt caches to keep the GCE image snapshot compact (~1 USD/mo).
apt-get clean
rm -rf /var/lib/apt/lists/* /tmp/*
EOF

echo "Launching builder VM ${BUILDER_VM} in ${ZONE}..."
gcloud compute instances create "${BUILDER_VM}" \
  --project="${PROJECT_ID}" \
  --zone="${ZONE}" \
  --machine-type="c3d-standard-8" \
  --provisioning-model=SPOT \
  --subnet="${SUBNET}" \
  --tags="wow-ci-image-builder" \
  --network-tier=STANDARD \
  --service-account="${RUNNER_SA}" \
  --scopes=https://www.googleapis.com/auth/cloud-platform \
  --image-family=ubuntu-2404-lts-amd64 \
  --image-project=ubuntu-os-cloud \
  --boot-disk-size=100GB \
  --boot-disk-type=pd-ssd \
  --metadata=enable-oslogin=TRUE

echo "Waiting for SSH readiness..."
for _ in $(seq 1 30); do
  if gcloud compute ssh "${BUILDER_VM}" --project="${PROJECT_ID}" --zone="${ZONE}" --tunnel-through-iap --command="true" >/dev/null 2>&1; then
    break
  fi
  sleep 5
done

echo "Uploading and running provisioning script..."
gcloud compute scp "${PROVISION_SCRIPT}" "${BUILDER_VM}:/tmp/provision.sh" \
  --project="${PROJECT_ID}" --zone="${ZONE}" --tunnel-through-iap
gcloud compute ssh "${BUILDER_VM}" --project="${PROJECT_ID}" --zone="${ZONE}" --tunnel-through-iap \
  --command="sudo bash /tmp/provision.sh && rm -f /tmp/provision.sh"

echo "Stopping builder VM and capturing image ${IMAGE_NAME} in family ${IMAGE_FAMILY}..."
gcloud compute instances stop "${BUILDER_VM}" --project="${PROJECT_ID}" --zone="${ZONE}" --quiet
gcloud compute images create "${IMAGE_NAME}" \
  --project="${PROJECT_ID}" \
  --source-disk="${BUILDER_VM}" \
  --source-disk-zone="${ZONE}" \
  --family="${IMAGE_FAMILY}" \
  --storage-location="${REGION}" \
  --description="Wow ephemeral GitHub Actions CI runner (built $(date -u +%Y-%m-%d))"

echo "Done! New image ready: ${IMAGE_NAME} (family: ${IMAGE_FAMILY})"
