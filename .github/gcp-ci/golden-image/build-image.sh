#!/usr/bin/env bash
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
#
# Builds (or refreshes) the GCE Golden Machine Image in image family `wow-ci-runner`:
#   - Ubuntu 24.04 LTS + Docker + Artifact Registry credential helper
#   - GitHub Actions Runner (pinned version + SHA-256)
#   - Temurin JDK 21 & 25 (pinned SHA-256) pre-populated in /opt/hostedtoolcache/Java_Temurin-Hotspot_jdk
#     with RUNNER_TOOL_CACHE=/opt/hostedtoolcache (instant actions/setup-java without api.adoptium.net)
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
RUNNER_VERSION="v2.339.1"
RUNNER_SHA256="54f810059f43463d2caf9d57fec2fc04fab8f57fd207c6d77be57ff7f07ba11f"

# Pinned Temurin JDKs pre-cached in /opt/hostedtoolcache for actions/setup-java (and used by Gradle pre-warm),
# each archive checked against its SHA-256 (the release's `.sha256.txt`).
# renovate: datasource=github-release-attachments depName=adoptium/temurin21-binaries versioning=regex:^jdk-(?<major>\d+)\.(?<minor>\d+)\.(?<patch>\d+)(?:\.(?<build>\d+))?\+\d+$
TEMURIN21_VERSION="jdk-21.0.13.1+2"
TEMURIN21_SHA256="bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222e"
# renovate: datasource=github-release-attachments depName=adoptium/temurin25-binaries versioning=regex:^jdk-(?<major>\d+)\.(?<minor>\d+)\.(?<patch>\d+)(?:\.(?<build>\d+))?\+\d+$
TEMURIN25_VERSION="jdk-25.0.5.1+2"
TEMURIN25_SHA256="760f91b22c3efc9bd1b64ff950598231be82928cc807e30691a0e7a2995a62c0"

# Node comes from NodeSource's apt repository, its packages verified by apt against this signing key alone.
NODESOURCE_KEY_FINGERPRINT="6F71F525282841EEDAF851B42F59B5F99B1BE0B4"

# Pinned backend images (kept aligned with .github/ga-e2e/ and Renovate-managed).
# renovate: datasource=docker
POSTGRES_IMAGE=postgres:17.11-alpine@sha256:e5d2edd28b1f8d40a0a6c0c9cdc545b19b56a0d5d88f94bc11a97d970d4700d0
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
TEMURIN21_VERSION="${TEMURIN21_VERSION}"
TEMURIN21_SHA256="${TEMURIN21_SHA256}"
TEMURIN25_VERSION="${TEMURIN25_VERSION}"
TEMURIN25_SHA256="${TEMURIN25_SHA256}"
NODESOURCE_KEY_FINGERPRINT="${NODESOURCE_KEY_FINGERPRINT}"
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

# Pre-install the pinned Temurin JDK 21 and 25 into GitHub Actions' hosted tool-cache layout
# (/opt/hostedtoolcache/Java_Temurin-Hotspot_jdk/<major>.<minor>.<patch>-<build>/x64 + x64.complete),
# each archive checked against its pinned SHA-256 first. This lets actions/setup-java resolve both
# JDKs locally (matching ubuntu-latest) without calling api.adoptium.net at job runtime, while keeping
# /usr/lib/jvm clean so Gradle toolchain discovery only sees the JDKs configured by actions/setup-java.
toolcache_ver_for_tag() { # <release tag> -> <major>.<minor>.<patch>-<build>
  local release="${1#jdk-}"
  local version_part="${release%%+*}"
  local build_part=""
  if [[ "$release" == *+* ]]; then
    build_part="${release#*+}"
  fi
  local major minor patch
  IFS=. read -r major minor patch _ <<< "${version_part}"
  printf '%s.%s.%s%s\n' "${major}" "${minor:-0}" "${patch:-0}" "${build_part:+-$build_part}"
}

install_temurin() { # <release tag> <sha256>
  local tag="$1" sum="$2"
  local release="${tag#jdk-}"
  local toolcache_ver
  toolcache_ver="$(toolcache_ver_for_tag "$tag")"
  local major="${toolcache_ver%%.*}"
  local base="/opt/hostedtoolcache/Java_Temurin-Hotspot_jdk/${toolcache_ver}"
  local archive="OpenJDK${major}U-jdk_x64_linux_hotspot_${release/+/_}.tar.gz"
  curl -fsSLo "/tmp/$archive" \
    "https://github.com/adoptium/temurin${major}-binaries/releases/download/${tag/+/%2B}/$archive"
  echo "$sum  /tmp/$archive" | sha256sum --check --strict
  rm -rf "${base}"
  mkdir -p "${base}/x64"
  tar -xzf "/tmp/$archive" --strip-components=1 -C "${base}/x64"
  rm -f "/tmp/$archive"
  touch "${base}/x64.complete"
  "${base}/x64/bin/java" -version
}
install_temurin "${TEMURIN21_VERSION}" "${TEMURIN21_SHA256}"
install_temurin "${TEMURIN25_VERSION}" "${TEMURIN25_SHA256}"
chown -R runner:runner /opt/hostedtoolcache

# Export RUNNER_TOOL_CACHE=/opt/hostedtoolcache for runner login sessions so actions/runner
# resolves /opt/hostedtoolcache instead of defaulting to _work/_tool.
if grep -q '^RUNNER_TOOL_CACHE=' /etc/environment 2>/dev/null; then
  sed -i 's|^RUNNER_TOOL_CACHE=.*|RUNNER_TOOL_CACHE=/opt/hostedtoolcache|' /etc/environment
else
  echo 'RUNNER_TOOL_CACHE=/opt/hostedtoolcache' >> /etc/environment
fi
cat <<'TOOLCACHE' > /etc/profile.d/wow-ci-toolcache.sh
export RUNNER_TOOL_CACHE=/opt/hostedtoolcache
TOOLCACHE
chmod 0644 /etc/profile.d/wow-ci-toolcache.sh

# Pre-install Node 24 + pnpm from NodeSource's apt repository: of the key file it serves, only the key with the pinned
# fingerprint goes into the keyring apt reads that repository with, and apt verifies every package against it. No
# script is piped into a shell.
curl -fsSLo /tmp/nodesource.asc https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key
keys="$(mktemp -d)"
gpg --homedir "$keys" --batch --quiet --import /tmp/nodesource.asc
gpg --homedir "$keys" --batch --export "${NODESOURCE_KEY_FINGERPRINT}" > /usr/share/keyrings/nodesource.gpg
gpgconf --homedir "$keys" --kill all || true
rm -rf "$keys" /tmp/nodesource.asc
# The keyring holds one primary key, the pinned one: a key whose subkey bore the pinned fingerprint is refused.
primaries="$(gpg --show-keys --with-colons /usr/share/keyrings/nodesource.gpg \
  | awk -F: '$1 == "pub" { primary = 1; next } primary && $1 == "fpr" { print $10; primary = 0 }')"
if [ "$primaries" != "${NODESOURCE_KEY_FINGERPRINT}" ]; then
  echo "NodeSource serves no key whose primary key alone has the fingerprint ${NODESOURCE_KEY_FINGERPRINT}." >&2
  exit 1
fi
echo "deb [arch=amd64 signed-by=/usr/share/keyrings/nodesource.gpg] https://deb.nodesource.com/node_24.x nodistro main" \
  > /etc/apt/sources.list.d/nodesource.list
apt-get update -qq
apt-get install -y -qq nodejs
node --version | grep -q '^v24\.' || { echo "Node is $(node --version), not 24." >&2; exit 1; }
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
  TEMURIN21_HOME="/opt/hostedtoolcache/Java_Temurin-Hotspot_jdk/$(toolcache_ver_for_tag "${TEMURIN21_VERSION}")/x64"
  sudo -u runner env HOME=/home/runner JAVA_HOME="${TEMURIN21_HOME}" WOW_REPO_URL="${WOW_REPO_URL}" bash <<'PREWARM'
set -euo pipefail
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
