/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import crypto from 'node:crypto';
import http from 'node:http';
import { pathToFileURL } from 'node:url';

/**
 * Runner profiles keyed by the GitHub Actions `runs-on` label.
 * Only labels in this allowlist ever launch a GCE VM.
 */
export const RUNNER_PROFILES = {
  'gcp-c3d-16': {
    machineType: 'c3d-standard-16',
    fallbackMachineTypes: ['c2d-standard-16', 'n2-standard-16'],
    spot: true,
    diskType: 'pd-ssd',
    diskSizeGb: 100,
    maxRunSeconds: 7200,
    testMaxParallelForks: 4,
    gradlePluginTestMaxParallelForks: 8,
    integrationTestMaxParallelForks: 3,
  },
  'gcp-c3d-16-cache-writer': {
    machineType: 'c3d-standard-16',
    fallbackMachineTypes: ['c2d-standard-16', 'n2-standard-16'],
    spot: true,
    cacheWriterOnly: true,
    maxActive: 1,
    diskType: 'pd-ssd',
    diskSizeGb: 100,
    maxRunSeconds: 7200,
    testMaxParallelForks: 4,
    gradlePluginTestMaxParallelForks: 8,
    integrationTestMaxParallelForks: 3,
  },
  'gcp-c3d-16-nocache': {
    machineType: 'c3d-standard-16',
    fallbackMachineTypes: ['c2d-standard-16', 'n2-standard-16'],
    spot: true,
    noCache: true,
    maxActive: 1,
    diskType: 'pd-ssd',
    diskSizeGb: 100,
    maxRunSeconds: 7200,
    testMaxParallelForks: 4,
    gradlePluginTestMaxParallelForks: 8,
    integrationTestMaxParallelForks: 3,
  },
  'gcp-c3d-8': {
    machineType: 'c3d-standard-8',
    fallbackMachineTypes: ['c3-standard-8', 'c2d-standard-8', 'n2-standard-8'],
    spot: true,
    diskType: 'pd-balanced',
    diskSizeGb: 100,
    maxRunSeconds: 5400,
    testMaxParallelForks: 3,
    gradlePluginTestMaxParallelForks: 2,
    integrationTestMaxParallelForks: 1,
  },
  'gcp-c3d-8-ondemand': {
    machineType: 'c3d-standard-8',
    fallbackMachineTypes: ['c2d-standard-8'],
    spot: false,
    diskType: 'pd-ssd',
    diskSizeGb: 100,
    maxRunSeconds: 12600,
    testMaxParallelForks: 3,
    gradlePluginTestMaxParallelForks: 2,
    integrationTestMaxParallelForks: 1,
  },
  // Low-noise benchmark profiles: strictly single CPU generation (AMD EPYC Genoa c3d,
  // no cross-generation fallback) + PCIe Gen4 Local NVMe SSD (375 GB, 100k+ IOPS)
  // mounted as Docker data-root so database WAL/journal fsyncs never hit network disk.
  'gcp-c3d-8-lssd': {
    machineType: 'c3d-standard-8-lssd',
    fallbackMachineTypes: [],
    spot: false,
    diskType: 'pd-ssd',
    diskSizeGb: 100,
    localSsdCount: 1,
    maxRunSeconds: 12600,
    testMaxParallelForks: 3,
    gradlePluginTestMaxParallelForks: 2,
    integrationTestMaxParallelForks: 1,
  },
  'gcp-c3d-16-lssd': {
    machineType: 'c3d-standard-16-lssd',
    fallbackMachineTypes: [],
    spot: false,
    diskType: 'pd-ssd',
    diskSizeGb: 100,
    localSsdCount: 1,
    maxRunSeconds: 12600,
    testMaxParallelForks: 4,
    gradlePluginTestMaxParallelForks: 8,
    integrationTestMaxParallelForks: 3,
  },
};

/**
 * Workflow files permitted to read the VPC-internal Gradle Build Cache (#8472 / #8481:
 * release, deploy, and documentation-publish workflows NEVER receive cache URLs). Named by
 * path, as the job guard checks them: any workflow file may claim a name, only one has a path.
 */
export const CACHE_READ_WORKFLOW_PATHS = new Set([
  '.github/workflows/ci.yml',
  '.github/workflows/bench.yml',
  '.github/workflows/ga-e2e.yml',
  '.github/workflows/gcp-cache-warm.yml',
]);

/** Only this workflow file on `main` (trusted non-PR events) receives the VPC cache-writer tag and write URL. */
export const CACHE_WRITE_WORKFLOW = 'GCP Cache Warm';
export const CACHE_WRITE_WORKFLOW_PATH = '.github/workflows/gcp-cache-warm.yml';
export const CACHE_WRITE_EVENTS = new Set([
  'push',
  'schedule',
  'workflow_dispatch',
]);

/** GitHub repository variables cleared automatically when the monthly budget guard trips. */
export const BUDGET_GUARD_VARIABLES = [
  'WOW_GCP_RUNNER_HEAVY',
  'WOW_GCP_RUNNER_MEDIUM',
  'WOW_GCP_RUNNER_BENCH',
  'WOW_GCP_E2E_RUNNER',
  'WOW_GCP_CACHE_WARM_ENABLED',
];

/** Constant-time verification of GitHub's `X-Hub-Signature-256` HMAC header. */
export function verifyGitHubSignature(rawBody, signatureHeader, secret) {
  if (!secret || !signatureHeader || !signatureHeader.startsWith('sha256=')) {
    return false;
  }
  const expected =
    'sha256=' +
    crypto.createHmac('sha256', secret).update(rawBody).digest('hex');
  const a = Buffer.from(signatureHeader);
  const b = Buffer.from(expected);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

/** Match the first allowlisted GCP runner label from a `workflow_job` payload. */
export function selectRunnerProfile(labels = []) {
  for (const label of labels) {
    if (Object.hasOwn(RUNNER_PROFILES, label)) {
      return { label, profile: RUNNER_PROFILES[label] };
    }
  }
  return null;
}

/** Deterministic GCE instance name for a GitHub workflow_job ID (max 63 chars). */
export function instanceNameForJob(jobId) {
  return `wow-ci-job-${String(jobId).replace(/[^0-9a-z-]/gi, '')}`.slice(0, 63);
}

/**
 * Verify from an authoritative GitHub workflow_run object whether the run is a trusted
 * main-branch cache-warming run of `allowedRepository` (#9429).
 */
export function isTrustedCacheWriterRun(workflowRun, allowedRepository) {
  if (!workflowRun || !allowedRepository) return false;
  return (
    workflowRun.repository?.full_name === allowedRepository &&
    workflowRun.head_repository?.full_name === allowedRepository &&
    workflowRun.name === CACHE_WRITE_WORKFLOW &&
    workflowRun.path === CACHE_WRITE_WORKFLOW_PATH &&
    workflowRun.head_branch === 'main' &&
    CACHE_WRITE_EVENTS.has(workflowRun.event)
  );
}

/**
 * Authorize whether an authoritative GitHub workflow_run may receive a GCP runner VM.
 * Never launches a VM for an external fork (head_repository != allowedRepository) or an
 * unverified run, and restricts cache-writer-only profiles to trusted main cache-warm runs (#9429).
 */
export function authorizeWorkflowRun(
  workflowRun,
  allowedRepository,
  { cacheWriterOnly = false } = {},
) {
  if (!workflowRun || !allowedRepository) {
    return { allowed: false, reason: 'unverified workflow run' };
  }
  if (workflowRun.repository?.full_name !== allowedRepository) {
    return { allowed: false, reason: 'disallowed base repository' };
  }
  if (workflowRun.head_repository?.full_name !== allowedRepository) {
    return { allowed: false, reason: 'disallowed head repository' };
  }
  if (
    cacheWriterOnly &&
    !isTrustedCacheWriterRun(workflowRun, allowedRepository)
  ) {
    return { allowed: false, reason: 'disallowed cache writer run' };
  }
  return { allowed: true, reason: 'ok' };
}

/**
 * Decide cache URLs and VPC network tags from an authoritative GitHub workflow_run object
 * without violating #8472 / #9429. Fails closed to no cache URL and no writer tag when
 * `allowedRepository` or the run's head/base repository does not match.
 */
export function cachePolicyForJob(
  workflowRun,
  { allowedRepository, cacheReadUrl, cacheWriteUrl, noCache = false },
) {
  const tags = ['wow-ci-runner'];
  if (noCache || !authorizeWorkflowRun(workflowRun, allowedRepository).allowed) {
    return { tags, internalCacheUrl: '', push: false };
  }
  const workflowPath = workflowRun?.path ?? '';
  const isCacheWriter = isTrustedCacheWriterRun(workflowRun, allowedRepository);
  if (isCacheWriter) {
    tags.push('wow-ci-cache-writer');
  }
  let internalCacheUrl = '';
  let push = false;
  if (isCacheWriter && cacheWriteUrl) {
    internalCacheUrl = cacheWriteUrl;
    push = true;
  } else if (CACHE_READ_WORKFLOW_PATHS.has(workflowPath) && cacheReadUrl) {
    internalCacheUrl = cacheReadUrl;
  }
  return { tags, internalCacheUrl, push };
}

/** Create a short-lived RS256 JWT for authenticating as the GitHub App. */
export function createGitHubAppJwt(appId, privateKeyPem, nowSec = Math.floor(Date.now() / 1000)) {
  const header = Buffer.from(
    JSON.stringify({ alg: 'RS256', typ: 'JWT' }),
  ).toString('base64url');
  const payload = Buffer.from(
    JSON.stringify({
      iat: nowSec - 60,
      exp: nowSec + 540,
      iss: String(appId),
    }),
  ).toString('base64url');
  const signingInput = `${header}.${payload}`;
  const signature = crypto
    .sign('RSA-SHA256', Buffer.from(signingInput), privateKeyPem)
    .toString('base64url');
  return `${signingInput}.${signature}`;
}

/** Root-owned pre-job hook executed by actions/runner before any workflow step runs (#9442). */
export const JOB_GUARD_HOOK_PATH = '/usr/local/libexec/wow-ci-job-guard.sh';

/**
 * Relative work folder passed to GitHub's `generate-jitconfig` API. Paired with the golden image
 * installing actions/runner directly under `/home/runner`, this yields `/home/runner/work/<repo>/<repo>`
 * and `/home/runner/work/_temp` — exact path parity with GitHub-hosted `ubuntu-latest` without
 * path-traversal (`../`) or absolute-path rejections from `generate-jitconfig`.
 */
export const RUNNER_WORK_FOLDER = 'work';

/**
 * Build the root-owned `ACTIONS_RUNNER_HOOK_JOB_STARTED` pre-job guard script (#9442).
 * Runs synchronously before any checkout or user step and exits non-zero on mismatch so
 * a queued fork PR, unreviewed PR, or generic `self-hosted` job can never execute on an
 * unauthorized VM (especially `wow-ci-cache-writer`).
 */
export function buildJobGuardScript({
  allowedRepository,
  expectedWorkflowPath = '',
  cachePush,
  hasCacheRead,
}) {
  if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(allowedRepository || '')) {
    throw new Error(`Invalid allowedRepository: ${allowedRepository}`);
  }
  // A workflow file's path: anything else binds the VM to no workflow, which the guard refuses.
  const safeExpectedWorkflowPath = /^[A-Za-z0-9_./-]+$/.test(expectedWorkflowPath ?? '')
    ? expectedWorkflowPath
    : '';
  const readWorkflowsPattern = [...CACHE_READ_WORKFLOW_PATHS]
    .map(path => `"${path}"`)
    .join('|');
  return `#!/usr/bin/env bash
set -euo pipefail

ALLOWED_REPO="${allowedRepository}"
EXPECTED_WORKFLOW_PATH="${safeExpectedWorkflowPath}"
CACHE_PUSH="${cachePush ? 'true' : 'false'}"
HAS_CACHE_READ="${hasCacheRead ? 'true' : 'false'}"

if [ "\${GITHUB_REPOSITORY:-}" != "$ALLOWED_REPO" ]; then
  echo "wow-ci-job-guard: rejected repository '\${GITHUB_REPOSITORY:-}'" >&2
  exit 1
fi

case "\${GITHUB_EVENT_NAME:-}" in
  push|pull_request|schedule|workflow_dispatch|workflow_call) ;;
  *)
    echo "wow-ci-job-guard: rejected event '\${GITHUB_EVENT_NAME:-}'" >&2
    exit 1
    ;;
esac

if [ "\${GITHUB_EVENT_NAME:-}" = "pull_request" ]; then
  if [ -z "\${GITHUB_EVENT_PATH:-}" ] || [ ! -f "\${GITHUB_EVENT_PATH}" ]; then
    echo "wow-ci-job-guard: missing GITHUB_EVENT_PATH for pull_request" >&2
    exit 1
  fi
  HEAD_REPO="$(jq -r '.pull_request.head.repo.full_name // ""' "\${GITHUB_EVENT_PATH}")"
  if [ "$HEAD_REPO" != "$ALLOWED_REPO" ]; then
    echo "wow-ci-job-guard: rejected fork pull_request head repo '$HEAD_REPO'" >&2
    exit 1
  fi
fi

if [ "$CACHE_PUSH" = "true" ]; then
  # Do not pin GITHUB_RUN_ID: a concurrency-queued or newer trusted main gcp-cache-warm run
  # may legitimately claim a freshly booted cache-writer VM. Event + main ref + exact
  # workflow_ref already enforce the full cache-writer trust boundary (#9429, #9442).
  case "\${GITHUB_EVENT_NAME:-}" in
    push|schedule|workflow_dispatch) ;;
    *)
      echo "wow-ci-job-guard: rejected cache-writer event '\${GITHUB_EVENT_NAME:-}'" >&2
      exit 1
      ;;
  esac
  if [ "\${GITHUB_REF:-}" != "refs/heads/main" ]; then
    echo "wow-ci-job-guard: rejected cache-writer ref '\${GITHUB_REF:-}'" >&2
    exit 1
  fi
  EXPECTED_WF_REF="\${ALLOWED_REPO}/${CACHE_WRITE_WORKFLOW_PATH}@refs/heads/main"
  if [ "\${GITHUB_WORKFLOW_REF:-}" != "$EXPECTED_WF_REF" ]; then
    echo "wow-ci-job-guard: rejected cache-writer workflow_ref '\${GITHUB_WORKFLOW_REF:-}'" >&2
    exit 1
  fi
else
  # The job's workflow file, from \`owner/repo/<path>@refs/<ref>\`: a file of another repository is no path here,
  # and the path ends where its ref starts, whatever '@' a file name holds.
  WORKFLOW_REF="\${GITHUB_WORKFLOW_REF:-}"
  WORKFLOW_PATH=""
  case "$WORKFLOW_REF" in
    "$ALLOWED_REPO/"*@refs/*) WORKFLOW_PATH="\${WORKFLOW_REF#"$ALLOWED_REPO/"}"; WORKFLOW_PATH="\${WORKFLOW_PATH%%@refs/*}" ;;
  esac
  if [ "$HAS_CACHE_READ" = "true" ]; then
    case "$WORKFLOW_PATH" in
      ${readWorkflowsPattern}) ;;
      *)
        echo "wow-ci-job-guard: rejected workflow_ref '$WORKFLOW_REF' on cache-enabled VM" >&2
        exit 1
        ;;
    esac
  elif [ -z "$EXPECTED_WORKFLOW_PATH" ] || [ "$WORKFLOW_PATH" != "$EXPECTED_WORKFLOW_PATH" ]; then
    echo "wow-ci-job-guard: cache-free VM bound to workflow '$EXPECTED_WORKFLOW_PATH', got '$WORKFLOW_REF'" >&2
    exit 1
  fi
fi
`;
}

/**
 * Build the GCE VM startup script that runs one ephemeral job and self-deletes. The runner's registration (its JIT
 * config) is in no metadata: root asks [registrationUrl] for it with this instance's identity token, and the dispatcher
 * hands it once to the instance it was made for ([takeRegistration]).
 */
export function buildStartupScript({
  registrationUrl,
  internalCacheUrl,
  cachePush,
  profile,
  allowedRepository = 'Ahoo-Wang/Wow',
  expectedWorkflowPath = '',
}) {
  if (!/^https:\/\/[^\s'"]+$/.test(registrationUrl ?? '')) {
    throw new Error(`registrationUrl must be an https URL, not '${registrationUrl}'`);
  }
  const identityUrl =
    'http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/identity' +
    `?audience=${encodeURIComponent(registrationUrl)}&format=full`;
  const guardScript = buildJobGuardScript({
    allowedRepository,
    expectedWorkflowPath,
    cachePush: Boolean(cachePush),
    hasCacheRead: Boolean(internalCacheUrl),
  });
  const envLines = [
    `ACTIONS_RUNNER_HOOK_JOB_STARTED=${JOB_GUARD_HOOK_PATH}`,
    'RUNNER_TOOL_CACHE=/opt/hostedtoolcache',
    `WOW_TEST_MAX_PARALLEL_FORKS=${profile.testMaxParallelForks}`,
    `WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=${profile.gradlePluginTestMaxParallelForks}`,
    `WOW_INTEGRATION_TEST_MAX_PARALLEL_FORKS=${profile.integrationTestMaxParallelForks ?? 1}`,
  ];
  if (internalCacheUrl) {
    envLines.push(`WOW_GRADLE_CACHE_INTERNAL_URL=${internalCacheUrl}`);
    if (cachePush) {
      envLines.push('WOW_GRADLE_CACHE_PUSH=true');
    }
  }
  const hasLocalSsd = (profile.localSsdCount || 0) > 0;
  const localSsdSetup = hasLocalSsd
    ? `# Quiesce background OS update timers so timed benchmarks see zero apt/unattended-upgrade CPU spikes.
systemctl stop apt-daily.timer apt-daily-upgrade.timer unattended-upgrades || true
# Ensure the Docker Compose v2 CLI plugin is available for test/benchmarks/harness/bench.sh.
if ! docker compose version >/dev/null 2>&1; then
  apt-get update -qq
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq docker-compose-v2
fi
# Format & mount GCP PCIe Local NVMe SSD as Docker data-root for low-jitter database WAL/journal fsyncs.
NVME_DEV="/dev/disk/by-id/google-local-nvme-ssd-0"
if [ -b "$NVME_DEV" ]; then
  systemctl stop docker || true
  mkfs.ext4 -F -m 0 -E lazy_itable_init=0,lazy_journal_init=0,discard "$NVME_DEV"
  mkdir -p /mnt/disks/nvme0
  mount -o discard,defaults,noatime "$NVME_DEV" /mnt/disks/nvme0
  mkdir -p /mnt/disks/nvme0/docker /mnt/disks/nvme0/tmp
  chmod 1777 /mnt/disks/nvme0/tmp
fi
`
    : '';
  const dockerDataRootLine = hasLocalSsd
    ? '  "data-root": "/mnt/disks/nvme0/docker",\n'
    : '';
  return `#!/usr/bin/env bash
set -euo pipefail

cleanup() {
  # Runner VMs intentionally hold no Compute Engine permissions; halting stops compute billing
  # immediately, and the Cloud Run dispatcher deletes the VM on workflow_job.completed
  # (with GCP maxRunDuration=DELETE as the hard backstop).
  poweroff || true
}
trap cleanup EXIT

RUNNER_HOME="/home/runner"
if [ -x "$RUNNER_HOME/run.sh" ]; then
  RUNNER_DIR="$RUNNER_HOME"
else
  RUNNER_DIR="$RUNNER_HOME/actions-runner"
fi
# Install root-owned pre-job authorization hook before starting the runner (#9442).
mkdir -p "$(dirname '${JOB_GUARD_HOOK_PATH}')"
cat <<'WOW_JOB_GUARD' > '${JOB_GUARD_HOOK_PATH}'
${guardScript.trimEnd()}
WOW_JOB_GUARD
chown root:root '${JOB_GUARD_HOOK_PATH}'
chmod 0755 '${JOB_GUARD_HOOK_PATH}'

${localSsdSetup}# Ensure Docker containers inherit a 65536 nofile ulimit (Ubuntu docker.io defaults to 1024,
# which causes MongoDB WiredTiger to hit EMFILE during high-collection TCK suites).
# Skip rewriting daemon.json and restarting Docker when the golden image already baked the
# exact desired config and Docker is running (saves 3-5s on every non-LSSD boot).
DOCKER_CFG_TMP="$(mktemp)"
cat <<'DOCKERCFG' > "$DOCKER_CFG_TMP"
{
${dockerDataRootLine}  "log-driver": "json-file",
  "log-opts": { "max-size": "10m", "max-file": "3" },
  "default-ulimits": {
    "nofile": { "Name": "nofile", "Hard": 65536, "Soft": 65536 }
  },
  "features": { "buildkit": true }
}
DOCKERCFG
if ! cmp -s "$DOCKER_CFG_TMP" /etc/docker/daemon.json; then
  mkdir -p /etc/docker
  install -m 0644 "$DOCKER_CFG_TMP" /etc/docker/daemon.json
  systemctl restart docker
elif ! systemctl is-active --quiet docker; then
  systemctl start docker
fi
rm -f "$DOCKER_CFG_TMP"
ulimit -n 65536 || true
# Remove any pre-warm JDKs in /usr/lib/jvm so Gradle toolchain discovery always resolves
# the exact actions/setup-java JDK (JAVA_HOME / JAVA_HOME_*_X64) as on ubuntu-latest.
rm -rf /usr/lib/jvm/jdk-* /usr/lib/jvm/temurin-*
# Always ensure ~/.gradle is absent before starting the runner: an existing directory
# causes gradle/actions/setup-gradle to skip restoring GitHub Actions caches and must
# also be wiped for cache-free deploy workflows (#8472).
rm -rf "$RUNNER_HOME/.gradle"
cat <<'ENVFILE' > "$RUNNER_DIR/.env"
${envLines.join('\n')}
ENVFILE
chown runner:runner "$RUNNER_DIR/.env"

# The single-use registration, asked of the dispatcher with this instance's identity token: it is
# in no metadata, and the dispatcher hands it once, to this instance alone.
IDENTITY_TOKEN=$(curl -fsS -H 'Metadata-Flavor: Google' '${identityUrl}')
JIT_CONFIG=$(curl -fsS --retry 5 --retry-delay 3 --retry-all-errors -X POST -d '' \\
  -H "Authorization: Bearer $IDENTITY_TOKEN" '${registrationUrl}')
unset IDENTITY_TOKEN
case "$JIT_CONFIG" in
  ''|*[!A-Za-z0-9+/=]*) echo "wow-ci: no registration was handed to this instance" >&2; exit 1 ;;
esac

# Execute exactly one job using the single-use JIT configuration and exit.
su - runner -c "cd '$RUNNER_DIR' && ./run.sh --jitconfig '$JIT_CONFIG'"
`;
}

/** Exchange the GitHub App JWT for an installation access token. */
async function getGitHubInstallationToken(config) {
  const jwt = createGitHubAppJwt(config.githubAppId, config.githubAppPrivateKey);
  const res = await fetch(
    `https://api.github.com/app/installations/${config.githubAppInstallationId}/access_tokens`,
    {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${jwt}`,
        Accept: 'application/vnd.github+json',
        'User-Agent': 'wow-gcp-ci-dispatcher',
      },
    },
  );
  if (!res.ok) {
    throw new Error(`GitHub installation token failed: ${res.status} ${await res.text()}`);
  }
  const data = await res.json();
  return data.token;
}

/**
 * Fetch the authoritative GitHub workflow_run record for a job's run_id so trust decisions
 * (head_repository, event, head_branch, workflow path) never trust webhook strings alone (#9429).
 * Fails closed (`null`) on any non-200 response or network error.
 */
async function getWorkflowRun(config, token, runId) {
  if (!runId) return null;
  try {
    const res = await fetch(
      `https://api.github.com/repos/${config.allowedRepository}/actions/runs/${runId}`,
      {
        headers: {
          Authorization: `Bearer ${token}`,
          Accept: 'application/vnd.github+json',
          'User-Agent': 'wow-gcp-ci-dispatcher',
        },
      },
    );
    if (!res.ok) return null;
    return await res.json();
  } catch {
    return null;
  }
}

/** Mint a single-use GitHub Actions JIT runner config scoped to the requested label. */
async function generateJitConfig(config, token, runnerName, label) {
  const res = await fetch(
    `https://api.github.com/repos/${config.allowedRepository}/actions/runners/generate-jitconfig`,
    {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${token}`,
        Accept: 'application/vnd.github+json',
        'Content-Type': 'application/json',
        'User-Agent': 'wow-gcp-ci-dispatcher',
      },
      body: JSON.stringify({
        name: runnerName,
        runner_group_id: 1,
        labels: [label],
        work_folder: RUNNER_WORK_FOLDER,
      }),
    },
  );
  if (!res.ok) {
    throw new Error(`generate-jitconfig failed: ${res.status} ${await res.text()}`);
  }
  const data = await res.json();
  return data.encoded_jit_config;
}

/** Delete GitHub Actions repository variables to fall back to ubuntu-latest on budget alerts. */
async function disableGcpRunnerVariables(config, token) {
  for (const name of BUDGET_GUARD_VARIABLES) {
    const res = await fetch(
      `https://api.github.com/repos/${config.allowedRepository}/actions/variables/${name}`,
      {
        method: 'DELETE',
        headers: {
          Authorization: `Bearer ${token}`,
          Accept: 'application/vnd.github+json',
          'User-Agent': 'wow-gcp-ci-dispatcher',
        },
      },
    );
    if (!res.ok && res.status !== 404) {
      throw new Error(`Failed deleting variable ${name}: ${res.status}`);
    }
  }
}

/** The prefix of every runner registration secret; the dispatcher's role reaches these alone. */
export const REGISTRATION_SECRET_PREFIX = 'wow-ci-jit-';
/** How long a registration no instance asked for lives before Secret Manager deletes it. */
export const REGISTRATION_TTL = '3600s';

/** The Secret Manager secret that holds the registration of the runner VM [instanceName]. */
export function registrationSecretId(instanceName) {
  const prefix = instanceNameForJob('').replace(/[0-9]*$/, '');
  if (!instanceName.startsWith(prefix) || instanceName.length === prefix.length) {
    throw new Error(`not a runner VM name: '${instanceName}'`);
  }
  return REGISTRATION_SECRET_PREFIX + instanceName.slice(prefix.length);
}

function secretsUrl(config, path = '') {
  return `https://secretmanager.googleapis.com/v1/projects/${config.projectId}/secrets${path}`;
}

/**
 * Store the registration [jitConfig] of the runner VM [instanceName] in a secret of its own, which only the
 * dispatcher's service account may read, and which Secret Manager deletes after [REGISTRATION_TTL] if no
 * instance asked for it.
 */
export async function storeRegistration(config, gcpToken, instanceName, jitConfig, fetchImpl = fetch) {
  const id = registrationSecretId(instanceName);
  const headers = { Authorization: `Bearer ${gcpToken}`, 'Content-Type': 'application/json' };
  const created = await fetchImpl(`${secretsUrl(config)}?secretId=${encodeURIComponent(id)}`, {
    method: 'POST',
    headers,
    body: JSON.stringify({
      replication: { automatic: {} },
      ttl: REGISTRATION_TTL,
      labels: { 'wow-ci-runner': 'true' },
    }),
  });
  // A launch tried again under the same name adds a version to the secret it made.
  if (!created.ok && created.status !== 409) {
    throw new Error(`storing the registration of ${instanceName} failed: ${created.status} ${await created.text()}`);
  }
  const added = await fetchImpl(`${secretsUrl(config, `/${id}:addVersion`)}`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ payload: { data: Buffer.from(jitConfig, 'utf8').toString('base64') } }),
  });
  if (!added.ok) {
    throw new Error(`storing the registration of ${instanceName} failed: ${added.status} ${await added.text()}`);
  }
}

/** Delete the registration secret of [instanceName]; true when it is gone, absent before included. */
export async function deleteRegistration(config, gcpToken, instanceName, fetchImpl = fetch) {
  const res = await fetchImpl(secretsUrl(config, `/${registrationSecretId(instanceName)}`), {
    method: 'DELETE',
    headers: { Authorization: `Bearer ${gcpToken}` },
  });
  return res.ok || res.status === 404;
}

/**
 * The registration of [instanceName], read and then deleted, so it is handed once: `null` when there is none (never
 * stored, already handed, or expired). The DELETE is the atomic claim: if an overlapping request deleted the secret
 * first (404), this request returns `null` rather than handing a duplicate; any other delete failure throws so the
 * instance asks again.
 */
export async function takeRegistration(config, gcpToken, instanceName, fetchImpl = fetch) {
  const id = registrationSecretId(instanceName);
  const read = await fetchImpl(secretsUrl(config, `/${id}/versions/latest:access`), {
    headers: { Authorization: `Bearer ${gcpToken}` },
  });
  if (read.status === 404) return null;
  if (!read.ok) throw new Error(`reading the registration of ${instanceName} failed: ${read.status}`);
  const { payload } = await read.json();
  const del = await fetchImpl(secretsUrl(config, `/${id}`), {
    method: 'DELETE',
    headers: { Authorization: `Bearer ${gcpToken}` },
  });
  if (del.status === 404) return null;
  if (!del.ok) {
    throw new Error(`deleting the registration of ${instanceName} failed: ${del.status}`);
  }
  return Buffer.from(payload?.data ?? '', 'base64').toString('utf8') || null;
}

/** Google's keys for the ID tokens it signs, as JWKs. */
export const GOOGLE_CERTS_URL = 'https://www.googleapis.com/oauth2/v3/certs';
const GOOGLE_ISSUERS = new Set(['https://accounts.google.com', 'accounts.google.com']);
/** How far a token's times may be off this clock. */
const CLOCK_SKEW_SEC = 60;

function base64UrlJson(part) {
  return JSON.parse(Buffer.from(part, 'base64url').toString('utf8'));
}

/**
 * The runner VM a Compute Engine instance identity token (requested with `format=full`) names, once its signature
 * verifies against [keys] (Google's JWKs), its issuer is Google, [audience] is its audience, it is in date at [nowSec],
 * it was issued to [config.runnerSaEmail] in [config.projectId], and the instance it names is a runner VM; `null`
 * otherwise.
 */
export function verifyInstanceIdentity(token, { config, audience, keys, nowSec = Math.floor(Date.now() / 1000) }) {
  if (typeof token !== 'string' || !audience) return null;
  const parts = token.split('.');
  if (parts.length !== 3) return null;
  let header;
  let claims;
  try {
    header = base64UrlJson(parts[0]);
    claims = base64UrlJson(parts[1]);
  } catch {
    return null;
  }
  if (
    !header ||
    typeof header !== 'object' ||
    Array.isArray(header) ||
    !claims ||
    typeof claims !== 'object' ||
    Array.isArray(claims)
  ) {
    return null;
  }
  if (header.alg !== 'RS256') return null;
  const jwk = (keys ?? []).find(key => key.kid === header.kid && key.kty === 'RSA');
  if (!jwk) return null;
  let verified;
  try {
    verified = crypto.verify(
      'RSA-SHA256',
      Buffer.from(`${parts[0]}.${parts[1]}`),
      crypto.createPublicKey({ key: jwk, format: 'jwk' }),
      Buffer.from(parts[2], 'base64url'),
    );
  } catch {
    return null;
  }
  if (!verified) return null;
  const engine = claims.google?.compute_engine;
  const name = engine?.instance_name;
  if (
    !GOOGLE_ISSUERS.has(claims.iss) ||
    claims.aud !== audience ||
    !(Number(claims.exp) > nowSec - CLOCK_SKEW_SEC) ||
    !(Number(claims.iat) <= nowSec + CLOCK_SKEW_SEC) ||
    (claims.nbf !== undefined &&
      (typeof claims.nbf !== 'number' || !(claims.nbf <= nowSec + CLOCK_SKEW_SEC))) ||
    !config.runnerSaEmail ||
    claims.email !== config.runnerSaEmail ||
    claims.email_verified !== true ||
    !config.projectId ||
    engine?.project_id !== config.projectId ||
    typeof name !== 'string'
  ) {
    return null;
  }
  try {
    registrationSecretId(name);
  } catch {
    return null;
  }
  return name;
}

/** Google's ID token keys, read at most once an hour. */
function googleKeys(fetchImpl = fetch) {
  let cached = null;
  let readAt = 0;
  return async () => {
    if (cached && Date.now() - readAt < 3_600_000) return cached;
    const res = await fetchImpl(GOOGLE_CERTS_URL);
    if (!res.ok) throw new Error(`reading Google's keys failed: ${res.status}`);
    cached = (await res.json()).keys ?? [];
    readAt = Date.now();
    return cached;
  };
}

/** Fetch a GCP access token from the Cloud Run metadata server. */
async function getGcpAccessToken() {
  const res = await fetch(
    'http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token',
    { headers: { 'Metadata-Flavor': 'Google' } },
  );
  if (!res.ok) {
    throw new Error(`GCP metadata token failed: ${res.status}`);
  }
  const data = await res.json();
  return data.access_token;
}

/** How long one list read may take before it counts as unanswered. */
const READ_TIMEOUT_MS = 15_000;

/**
 * A GET of the lists the caps and the drain are decided on, tried again (after each of `config.readRetryDelaysMs`,
 * 1 s then 3 s) while it answers 5xx or 429 or does not answer within READ_TIMEOUT_MS: one gateway error must not stop
 * every launch, as a single read of a run's jobs often meets one (#8296). The last answer is returned as it is, and a
 * read that never answered throws, so the caller still fails closed on a lasting failure.
 */
export async function fetchRead(config, url, headers) {
  const delays = config.readRetryDelaysMs ?? [1_000, 3_000];
  const timeoutMs = config.readTimeoutMs ?? READ_TIMEOUT_MS;
  for (let attempt = 0; ; attempt++) {
    let res;
    try {
      res = await fetch(url, { headers, signal: AbortSignal.timeout(timeoutMs) });
    } catch (err) {
      if (attempt >= delays.length) throw err;
    }
    if (res && (res.ok || (res.status < 500 && res.status !== 429))) return res;
    if (attempt >= delays.length) return res;
    await res?.body?.cancel();
    await new Promise(resolve => setTimeout(resolve, delays[attempt]));
  }
}

/**
 * List currently active ephemeral CI runner VMs (name + profile label) across configured zones, each zone to its
 * last page. The caps are checked against this count, so one that is not whole is none: null when a zone does not
 * answer, and the caller launches nothing until the next reconcile (fail-closed).
 */
async function listActiveRunners(config, gcpToken) {
  const runners = new Map();
  const listZone = async zone => {
    let pageToken = '';
    do {
      const url =
        `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/instances` +
        `?filter=${encodeURIComponent('labels.wow-ci-runner="true" AND status!="TERMINATED"')}` +
        (pageToken ? `&pageToken=${encodeURIComponent(pageToken)}` : '');
      const res = await fetchRead(config, url, { Authorization: `Bearer ${gcpToken}` });
      if (!res.ok) throw new Error(`${zone}: HTTP ${res.status}`);
      const data = await res.json();
      for (const vm of data.items ?? []) {
        runners.set(vm.name, {
          name: vm.name,
          label: vm.labels?.['wow-ci-profile'] || '',
          status: vm.status || '',
          createdAtMs: Date.parse(vm.creationTimestamp || '') || 0,
          zone,
        });
      }
      pageToken = data.nextPageToken || '';
    } while (pageToken);
  };
  try {
    await Promise.all(config.runnerZones.map(listZone));
  } catch (err) {
    console.error(
      `The active runners could not be counted (${err.message}); launching none until the next reconcile. ` +
        'A zone that keeps failing (an outage, or a name in GCP_RUNNER_ZONES that does not exist) stops every ' +
        'launch: correct or remove it.',
    );
    return null;
  }
  return runners;
}

/** Count unique active + in-flight VMs carrying a specific profile label. */
export function countActiveForLabel(activeRunners, pendingVms, label) {
  const names = new Set();
  for (const vm of activeRunners.values()) {
    if (vm.label === label) names.add(vm.name);
  }
  for (const [vmName, vmLabel] of pendingVms.entries()) {
    if (vmLabel === label) names.add(vmName);
  }
  return names.size;
}

const LIVE_VM_STATUSES = new Set(['PROVISIONING', 'STAGING', 'RUNNING']);

/**
 * Count VMs per profile label that are still booting or idle-listening and can claim a
 * queued job. Excludes VMs already running an `in_progress` job and VMs in `STOPPING` /
 * `SUSPENDING` / `TERMINATED` states (which still hold GCE quota briefly after job
 * completion but will never pick up a new job).
 */
export function countBootingByLabel(
  activeRunners,
  pendingVms,
  inProgressRunnerNames,
) {
  const bootingByLabel = new Map();
  const counted = new Set();
  for (const vm of activeRunners.values()) {
    if (
      LIVE_VM_STATUSES.has(vm.status) &&
      !inProgressRunnerNames.has(vm.name) &&
      vm.label
    ) {
      counted.add(vm.name);
      bootingByLabel.set(vm.label, (bootingByLabel.get(vm.label) || 0) + 1);
    }
  }
  for (const [vmName, label] of pendingVms.entries()) {
    if (!inProgressRunnerNames.has(vmName) && !counted.has(vmName)) {
      bootingByLabel.set(label, (bootingByLabel.get(label) || 0) + 1);
    }
  }
  return bootingByLabel;
}

/**
 * Select RUNNING VMs older than `minAgeMs` as candidates for idle-orphan reaping.
 * Excludes any VM currently assigned to an `in_progress` GitHub job; callers MUST
 * still verify via `isGitHubRunnerBusy` (fail-closed) before deleting.
 */
export function selectIdleOrphanCandidates(
  activeRunners,
  {
    nowMs = Date.now(),
    minAgeMs = 480_000,
    inProgressRunnerNames = new Set(),
  } = {},
) {
  const candidates = [];
  for (const vm of activeRunners.values()) {
    if (
      vm.status === 'RUNNING' &&
      vm.createdAtMs > 0 &&
      nowMs - vm.createdAtMs >= minAgeMs &&
      !inProgressRunnerNames.has(vm.name)
    ) {
      candidates.push(vm);
    }
  }
  return candidates;
}

const GITHUB_PAGE = 100;
/** A run's jobs, 30 a page: a page of 100 of a large run straddles GitHub's gateway timeout (#8296). */
const JOBS_PAGE = 30;
const JOB_READS_AT_ONCE = 10;

/**
 * Every workflow run of the repository in one of `statuses`, each with all its jobs, each list read to its last page:
 * the oldest run is on the last one. Null when any read fails (fail-closed): a run or a job left out would count its
 * busy VM as idle, or leave a queued job unseen.
 */
async function listRunsWithJobs(config, ghToken, statuses) {
  const base = `https://api.github.com/repos/${config.allowedRepository}/actions/runs`;
  const readAll = async (url, key, pageSize = GITHUB_PAGE) => {
    const all = [];
    for (let page = 1; ; page++) {
      const res = await fetchRead(config, `${url}per_page=${pageSize}&page=${page}`, {
        Authorization: `Bearer ${ghToken}`,
        Accept: 'application/vnd.github+json',
        'User-Agent': 'wow-gcp-ci-dispatcher',
      });
      if (!res.ok) throw new Error(`${url}: HTTP ${res.status}`);
      const items = (await res.json())[key] ?? [];
      all.push(...items);
      if (items.length < pageSize) return all;
    }
  };
  try {
    const runs = new Map();
    for (const status of statuses) {
      for (const run of await readAll(
        `${base}?status=${status}&`,
        'workflow_runs',
      )) {
        runs.set(run.id, run);
      }
    }
    const pending = [...runs.values()];
    const result = [];
    while (pending.length > 0) {
      result.push(
        ...(await Promise.all(
          pending.splice(0, JOB_READS_AT_ONCE).map(async run => ({
            run,
            jobs: await readAll(`${base}/${run.id}/jobs?`, 'jobs', JOBS_PAGE),
          })),
        )),
      );
    }
    return result;
  } catch (err) {
    console.error(`The workflow runs could not be read whole: ${err.message}; launching none this time`);
    return null;
  }
}

/** The runners of the `in_progress` jobs among `runs`. */
function inProgressRunners(runs) {
  return new Set(
    runs
      .flatMap(({ jobs }) => jobs)
      .filter(job => job.status === 'in_progress' && job.runner_name)
      .map(job => job.runner_name),
  );
}

/** List runner names currently assigned to `in_progress` GitHub jobs; returns null on API error (fail-closed). */
async function listInProgressRunnerNames(config, ghToken) {
  const runs = await listRunsWithJobs(config, ghToken, ['in_progress']);
  return runs && inProgressRunners(runs);
}

/**
 * Reap idle orphan VMs (e.g. VMs booted for a job that was cancelled before the runner
 * registered, which would otherwise sit idle until `maxRunSeconds`). Fails closed via
 * both `listInProgressRunnerNames` and `isGitHubRunnerBusy` so an active runner is
 * never deleted.
 */
async function reapIdleOrphanVms(config, gcpToken, ghToken) {
  const activeRunners = await listActiveRunners(config, gcpToken);
  if (!activeRunners) return 0;
  const minAgeMs = config.idleOrphanAgeMs || 480_000;
  const preliminary = selectIdleOrphanCandidates(activeRunners, { minAgeMs });
  if (preliminary.length === 0) return 0;

  const inProgressRunnerNames = await listInProgressRunnerNames(
    config,
    ghToken,
  );
  if (!inProgressRunnerNames) return 0;

  const candidates = selectIdleOrphanCandidates(activeRunners, {
    minAgeMs,
    inProgressRunnerNames,
  });
  if (candidates.length === 0) return 0;

  const toDelete = [];
  await Promise.all(
    candidates.map(async vm => {
      const busy = await isGitHubRunnerBusy(config, ghToken, vm.name);
      if (!busy) {
        toDelete.push(vm.name);
      }
    }),
  );
  if (toDelete.length === 0) return 0;

  await deleteRunnerVmIfPresent(config, gcpToken, toDelete);
  console.warn(
    `Reaped ${toDelete.length} idle orphan runner VM(s): ${toDelete.join(', ')}`,
  );
  return toDelete.length;
}

/** Extract the vCPU count of a profile's primary GCE machineType (e.g. `c3d-standard-16-lssd` -> 16). */
function profileVcpuCount(profile) {
  const match = /-(\d+)(?:-lssd)?$/.exec(profile?.machineType || '');
  return match ? Number(match[1]) : 8;
}

/** Build the GCE `disks` array for a runner VM, attaching any bundled Local NVMe SSDs. */
export function buildInstanceDisks(config, zone, profile) {
  const disks = [
    {
      boot: true,
      autoDelete: true,
      initializeParams: {
        sourceImage: `projects/${config.projectId}/global/images/family/${config.runnerImageFamily}`,
        diskType: `zones/${zone}/diskTypes/${profile.diskType}`,
        diskSizeGb: String(profile.diskSizeGb),
      },
    },
  ];
  for (let i = 0; i < (profile.localSsdCount || 0); i++) {
    disks.push({
      type: 'SCRATCH',
      boot: false,
      autoDelete: true,
      interface: 'NVME',
      initializeParams: {
        diskType: `zones/${zone}/diskTypes/local-ssd`,
      },
    });
  }
  return disks;
}

/**
 * Whether a GCE error string reflects a global or project/region-wide quota limit where
 * trying fallback machine families or zones in the same region cannot succeed.
 */
export function isGlobalOrRegionQuotaError(detail) {
  if (!detail || !detail.includes('QUOTA_EXCEEDED')) return false;
  return (
    detail.includes('CPUS_ALL_REGIONS') ||
    detail.includes('INSTANCES') ||
    detail.includes('IN_USE_ADDRESSES') ||
    detail.includes('SSD_TOTAL_GB')
  );
}

/**
 * Order queued jobs for draining to maximize overall repo iteration throughput:
 *   1. Cache-writer jobs (`gcp-c3d-16-cache-writer`) always go first so main's
 *      shared Gradle Build Cache stays fresh for every PR.
 *   2. Run-Completion-First: drain all queued jobs of the oldest active run
 *      (`run.created_at` ascending) before spreading VMs across newer PRs,
 *      cutting Mean Time to Merge instead of stalling all PRs at 80%.
 *   3. Longest-Processing-Time-First within a run: 16-vCPU jobs launch before
 *      8-vCPU jobs so the critical-path shards start immediately.
 */
export function prioritizeQueuedJobs(queuedJobs) {
  return [...queuedJobs].sort((a, b) => {
    const aWriter = a.selected?.profile?.cacheWriterOnly ? 0 : 1;
    const bWriter = b.selected?.profile?.cacheWriterOnly ? 0 : 1;
    if (aWriter !== bWriter) return aWriter - bWriter;
    const aRunTime =
      Date.parse(a.run?.created_at || a.job?.created_at || '') ||
      Number.MAX_SAFE_INTEGER;
    const bRunTime =
      Date.parse(b.run?.created_at || b.job?.created_at || '') ||
      Number.MAX_SAFE_INTEGER;
    if (aRunTime !== bRunTime) return aRunTime - bRunTime;
    const aRunId = Number(a.run?.id || a.job?.run_id) || 0;
    const bRunId = Number(b.run?.id || b.job?.run_id) || 0;
    if (aRunId !== bRunId) return aRunId - bRunId;
    const vcpuDiff =
      profileVcpuCount(b.selected?.profile) -
      profileVcpuCount(a.selected?.profile);
    if (vcpuDiff !== 0) return vcpuDiff;
    const aJobTime =
      Date.parse(a.job?.created_at || '') || Number.MAX_SAFE_INTEGER;
    const bJobTime =
      Date.parse(b.job?.created_at || '') || Number.MAX_SAFE_INTEGER;
    if (aJobTime !== bJobTime) return aJobTime - bJobTime;
    return (Number(a.job?.id) || 0) - (Number(b.job?.id) || 0);
  });
}

/**
 * Drain queued GitHub Actions jobs targeting our GCP runner labels whenever capacity frees up.
 * Matches queued demand per label against currently booting/idle VMs (active VMs not yet
 * executing an in_progress job, plus in-flight reservations) so we neither starve queued jobs
 * nor over-provision duplicates.
 */
async function drainQueuedJobs(
  config,
  gcpToken,
  ghToken,
  { pendingVms = new Map(), withCapacityLock = fn => fn() } = {},
) {
  const initialActive = await listActiveRunners(config, gcpToken);
  if (!initialActive) return 0;
  const initialEffective = new Set([
    ...initialActive.keys(),
    ...pendingVms.keys(),
  ]).size;
  const initialSlots = config.maxConcurrentRunners - initialEffective;
  if (initialSlots <= 0) return 0;

  // Include `pending` runs (e.g. concurrency-queued runs like GCP Cache Warm whose
  // job is already `queued` while the run stays `pending` waiting on a prior run).
  const runs = await listRunsWithJobs(config, ghToken, [
    'in_progress',
    'queued',
    'pending',
  ]);
  if (!runs) return 0;
  const inProgressRunnerNames = inProgressRunners(runs);
  const queuedJobs = [];
  for (const { run, jobs } of runs) {
    for (const job of jobs) {
      if (job.status !== 'queued') continue;
      const selected = selectRunnerProfile(job.labels);
      if (
        selected &&
        authorizeWorkflowRun(run, config.allowedRepository, {
          cacheWriterOnly: Boolean(selected.profile.cacheWriterOnly),
        }).allowed
      ) {
        queuedJobs.push({ job, run, selected });
      }
    }
  }

  if (queuedJobs.length === 0) return 0;

  const prioritized = prioritizeQueuedJobs(queuedJobs);

  // Count live booting/idle VMs per label (excluding STOPPING/TERMINATED VMs and busy runners).
  const bootingByLabel = countBootingByLabel(
    initialActive,
    pendingVms,
    inProgressRunnerNames,
  );

  let launched = 0;
  const maxDrainPerCall = Math.min(
    initialSlots,
    config.drainMaxPerCall || 12,
  );
  const batchSize = Math.max(1, config.drainBatchSize || 6);
  const deadlineMs = Date.now() + (config.drainDeadlineMs || 45_000);
  const quotaExhaustedVcpus = new Set();
  let instanceQuotaExhausted = false;

  // Launch queued VMs in parallel batches so empty slots fill in ~8–15s instead
  // of serially waiting 8s per GCE zone operation.
  let cursor = 0;
  while (
    cursor < prioritized.length &&
    launched < maxDrainPerCall &&
    Date.now() < deadlineMs &&
    !instanceQuotaExhausted
  ) {
    const batch = [];
    while (
      cursor < prioritized.length &&
      batch.length < batchSize &&
      launched + batch.length < maxDrainPerCall
    ) {
      const candidate = prioritized[cursor++];
      const vcpus = profileVcpuCount(candidate.selected.profile);
      if (quotaExhaustedVcpus.has(vcpus)) continue;
      const availableBooting = bootingByLabel.get(candidate.selected.label) || 0;
      if (availableBooting > 0) {
        bootingByLabel.set(candidate.selected.label, availableBooting - 1);
        continue;
      }
      const baseName = instanceNameForJob(candidate.job.id);
      const suffix = crypto.randomBytes(3).toString('hex');
      const name = `${baseName}-${suffix}`.slice(0, 63);
      const reserved = await withCapacityLock(async () => {
        const currentActive = await listActiveRunners(config, gcpToken);
        if (!currentActive) return 'cap';
        const effectiveSize = new Set([
          ...currentActive.keys(),
          ...pendingVms.keys(),
        ]).size;
        if (effectiveSize >= config.maxConcurrentRunners) {
          return 'cap';
        }
        const profileLimit = candidate.selected.profile.maxActive;
        if (
          profileLimit &&
          countActiveForLabel(
            currentActive,
            pendingVms,
            candidate.selected.label,
          ) >= profileLimit
        ) {
          return 'profile_cap';
        }
        pendingVms.set(name, candidate.selected.label);
        return 'ok';
      });
      if (reserved === 'cap') {
        instanceQuotaExhausted = true;
        break;
      }
      if (reserved === 'profile_cap') {
        continue;
      }
      batch.push({ ...candidate, name, vcpus });
    }

    if (batch.length === 0) break;

    await Promise.allSettled(
      batch.map(async ({ job, run, selected, name, vcpus }) => {
        try {
          const jitConfig = await generateJitConfig(
            config,
            ghToken,
            name,
            selected.label,
          );
          const result = await createRunnerVm(config, gcpToken, {
            name,
            label: selected.label,
            profile: selected.profile,
            workflowRun: run,
            jitConfig,
          });
          launched += 1;
          console.log(
            `Drained queued job ${name} (${selected.label} / ${result.machineType}) in ${result.zone}`,
          );
        } catch (err) {
          const detail = String(err.message || err);
          console.error(`Drain failed for ${name} (job ${job.id}):`, detail);
          if (detail.includes('QUOTA_EXCEEDED')) {
            if (isGlobalOrRegionQuotaError(detail)) {
              instanceQuotaExhausted = true;
            } else {
              quotaExhaustedVcpus.add(vcpus);
            }
          }
        } finally {
          pendingVms.delete(name);
        }
      }),
    );
  }
  return launched;
}

/** Wait briefly for a GCE zone operation so async quota/stockout failures trigger fallback. */
async function waitZoneOperation(config, gcpToken, zone, opName) {
  const url = `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/operations/${opName}/wait`;
  const res = await fetch(url, {
    method: 'POST',
    headers: { Authorization: `Bearer ${gcpToken}` },
  });
  if (!res.ok) return { ok: false, detail: `wait ${res.status}` };
  const op = await res.json();
  if (op.error?.errors?.length) {
    const msg = op.error.errors.map(e => `${e.code}:${e.message}`).join('; ');
    return { ok: false, detail: msg };
  }
  return { ok: true };
}

/** Create one ephemeral GCE VM, trying fallback zones and machine families on Spot/quota limits. */
async function createRunnerVm(
  config,
  gcpToken,
  { name, label, profile, workflowRun, jitConfig },
) {
  const { tags, internalCacheUrl, push } = cachePolicyForJob(workflowRun, {
    allowedRepository: config.allowedRepository,
    cacheReadUrl: config.cacheReadUrl,
    cacheWriteUrl: config.cacheWriteUrl,
    noCache: Boolean(profile.noCache),
  });
  const effectiveProfile = {
    ...profile,
    testMaxParallelForks:
      (profileVcpuCount(profile) >= 16
        ? config.testMaxParallelForks16
        : config.testMaxParallelForks8) || profile.testMaxParallelForks,
    gradlePluginTestMaxParallelForks:
      config.gradlePluginTestMaxParallelForks ||
      profile.gradlePluginTestMaxParallelForks,
    integrationTestMaxParallelForks:
      (profileVcpuCount(profile) >= 16
        ? config.integrationTestMaxParallelForks16
        : config.integrationTestMaxParallelForks8) ||
      profile.integrationTestMaxParallelForks ||
      1,
  };
  const startupScript = buildStartupScript({
    registrationUrl: config.registrationUrl,
    internalCacheUrl,
    cachePush: push,
    profile: effectiveProfile,
    allowedRepository: config.allowedRepository,
    expectedWorkflowPath: workflowRun?.path ?? '',
  });

  await storeRegistration(config, gcpToken, name, jitConfig);
  try {
    return await insertRunnerVm(config, gcpToken, { name, label, profile, tags, startupScript });
  } catch (err) {
    // Best-effort cleanup so unused secrets do not linger (if an ambiguous zone wait still booted a VM, it powers off
    // cleanly on 404 and the reconciler relaunches the job; Secret Manager's 1h TTL is the backstop).
    await deleteRegistration(config, gcpToken, name).catch(() => false);
    throw err;
  }
}

/** Insert the runner VM [name], trying fallback zones and machine families on Spot/quota limits. */
async function insertRunnerVm(config, gcpToken, { name, label, profile, tags, startupScript }) {
  const machineTypes = [
    profile.machineType,
    ...(profile.fallbackMachineTypes ?? []),
  ];
  let lastError = 'no zones configured';
  for (const machineType of machineTypes) {
    for (const zone of config.runnerZones) {
      const body = {
        name,
        machineType: `zones/${zone}/machineTypes/${machineType}`,
        labels: {
          'wow-ci-runner': 'true',
          'wow-ci-profile': label,
        },
        tags: { items: tags },
        disks: buildInstanceDisks(config, zone, profile),
        networkInterfaces: [
          {
            subnetwork: config.subnetwork,
            accessConfigs: [
              {
                name: 'External NAT',
                type: 'ONE_TO_ONE_NAT',
                networkTier: 'STANDARD',
              },
            ],
          },
        ],
        serviceAccounts: [
          {
            email: config.runnerSaEmail,
            scopes: ['https://www.googleapis.com/auth/cloud-platform'],
          },
        ],
        scheduling: profile.spot
          ? {
              provisioningModel: 'SPOT',
              instanceTerminationAction: 'DELETE',
              maxRunDuration: { seconds: String(profile.maxRunSeconds) },
              automaticRestart: false,
              onHostMaintenance: 'TERMINATE',
            }
          : {
              provisioningModel: 'STANDARD',
              instanceTerminationAction: 'DELETE',
              maxRunDuration: { seconds: String(profile.maxRunSeconds) },
              automaticRestart: false,
            },
        metadata: {
          items: [{ key: 'startup-script', value: startupScript }],
        },
      };

      const res = await fetch(
        `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/instances`,
        {
          method: 'POST',
          headers: {
            Authorization: `Bearer ${gcpToken}`,
            'Content-Type': 'application/json',
          },
          body: JSON.stringify(body),
        },
      );
      if (res.status === 409) {
        return { zone, machineType, created: false };
      }
      if (!res.ok) {
        lastError = `${machineType}@${zone}: ${res.status} ${await res.text()}`;
        continue;
      }
      const op = await res.json();
      if (!op.name) {
        return { zone, machineType, created: true };
      }
      const outcome = await waitZoneOperation(config, gcpToken, zone, op.name);
      if (outcome.ok) {
        return { zone, machineType, created: true };
      }
      lastError = `${machineType}@${zone}: ${outcome.detail}`;
      // Global/region-wide quota limits cannot succeed on any other family or zone in this region.
      if (isGlobalOrRegionQuotaError(outcome.detail)) {
        throw new Error(`All zones/families failed for ${name}: ${lastError}`);
      }
      // On family-level quota exhaustion, skip remaining zones for this machineType.
      if (outcome.detail.includes('QUOTA_EXCEEDED')) {
        break;
      }
    }
  }
  throw new Error(`All zones/families failed for ${name}: ${lastError}`);
}

/**
 * Return the safe VM name(s) eligible for immediate deletion on `workflow_job.completed`.
 * Never uses `instanceNameForJob(job.id)` (a JIT runner may execute a different queued job
 * with the same label), and never deletes a runner reported as busy by GitHub.
 */
export function selectSafeCleanupTargets(runnerName, { runnerIsBusy = false } = {}) {
  if (!runnerName || !runnerName.startsWith('wow-ci-job-') || runnerIsBusy) {
    return [];
  }
  return [runnerName];
}

/**
 * Query GitHub Actions to verify whether a self-hosted runner is still busy.
 * Fails closed (`true`) on API errors so an active VM is never deleted prematurely;
 * its internal `poweroff` still transitions it to `TERMINATED` for safe sweeping.
 */
async function isGitHubRunnerBusy(config, ghToken, runnerName) {
  if (!runnerName || !runnerName.startsWith('wow-ci-job-')) return false;
  try {
    const res = await fetch(
      `https://api.github.com/repos/${config.allowedRepository}/actions/runners?name=${encodeURIComponent(runnerName)}`,
      {
        headers: {
          Authorization: `Bearer ${ghToken}`,
          Accept: 'application/vnd.github+json',
          'User-Agent': 'wow-gcp-ci-dispatcher',
        },
      },
    );
    if (!res.ok) return true;
    const { runners = [] } = await res.json();
    return runners.some(r => r.name === runnerName && r.busy === true);
  } catch {
    return true;
  }
}

/** Delete verified-idle runner VMs and sweep any TERMINATED ephemeral runner VMs. */
async function deleteRunnerVmIfPresent(config, gcpToken, names) {
  const targets = new Set(names.filter(n => n && n.startsWith('wow-ci-job-')));
  let deletedZone = null;
  await Promise.all(
    config.runnerZones.map(async zone => {
      for (const name of targets) {
        const res = await fetch(
          `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/instances/${name}`,
          {
            method: 'DELETE',
            headers: { Authorization: `Bearer ${gcpToken}` },
          },
        );
        if (res.ok) deletedZone = zone;
      }
      // Sweep any TERMINATED ephemeral runner VMs so stopped disks never accumulate.
      const listUrl =
        `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/instances` +
        `?filter=${encodeURIComponent('labels.wow-ci-runner="true" AND status="TERMINATED"')}`;
      const listRes = await fetch(listUrl, {
        headers: { Authorization: `Bearer ${gcpToken}` },
      });
      if (!listRes.ok) return;
      const data = await listRes.json();
      await Promise.all(
        (data.items ?? [])
          .filter(vm => !targets.has(vm.name))
          .map(vm =>
            fetch(
              `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/instances/${vm.name}`,
              {
                method: 'DELETE',
                headers: { Authorization: `Bearer ${gcpToken}` },
              },
            ),
          ),
      );
    }),
  );
  return deletedZone;
}

/**
 * The audience a Pub/Sub push or a Cloud Scheduler job gives its OIDC token by default: the URL it calls, as this
 * request reached the service (Cloud Run serves HTTPS only).
 */
function requestAudience(req) {
  const host = req.headers.host;
  return host ? `https://${host}${req.url}` : '';
}

/**
 * Verify a Pub/Sub push or Cloud Scheduler OIDC token via Google's tokeninfo endpoint: signed for this endpoint
 * ([expectedAudience]) by the invoker's service account ([expectedEmail]).
 */
async function verifyPubSubOidcToken(authHeader, expectedEmail, expectedAudience) {
  if (
    !expectedEmail ||
    !expectedAudience ||
    !authHeader ||
    !authHeader.startsWith('Bearer ')
  ) {
    return false;
  }
  const idToken = authHeader.slice('Bearer '.length).trim();
  const res = await fetch(
    `https://oauth2.googleapis.com/tokeninfo?id_token=${encodeURIComponent(idToken)}`,
  );
  if (!res.ok) return false;
  const info = await res.json();
  return (
    info.aud === expectedAudience &&
    info.email === expectedEmail &&
    info.email_verified === 'true'
  );
}

function readRawBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', chunk => {
      size += chunk.length;
      if (size > 1024 * 1024) {
        reject(new Error('payload too large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function loadConfig(env = process.env) {
  return {
    port: Number(env.PORT || 8080),
    projectId: env.GCP_PROJECT_ID || '',
    runnerZones: (env.GCP_RUNNER_ZONES || 'us-central1-a').split(',').filter(Boolean),
    subnetwork: env.GCP_SUBNETWORK || '',
    runnerSaEmail: env.GCP_RUNNER_SA_EMAIL || '',
    runnerImageFamily: env.GCP_RUNNER_IMAGE_FAMILY || 'wow-ci-runner',
    cacheReadUrl: env.CACHE_INTERNAL_READ_URL || '',
    cacheWriteUrl: env.CACHE_INTERNAL_WRITE_URL || '',
    allowedRepository: env.ALLOWED_REPOSITORY || 'Ahoo-Wang/Wow',
    githubWebhookSecret: env.GITHUB_WEBHOOK_SECRET || '',
    githubAppId: env.GITHUB_APP_ID || '',
    githubAppInstallationId: env.GITHUB_APP_INSTALLATION_ID || '',
    githubAppPrivateKey: (env.GITHUB_APP_PRIVATE_KEY || '').replace(/\\n/g, '\n'),
    maxConcurrentRunners: Number(env.MAX_CONCURRENT_RUNNERS || 12),
    drainMaxPerCall: Number(env.DRAIN_MAX_PER_CALL || 12),
    drainBatchSize: Number(env.DRAIN_BATCH_SIZE || 6),
    drainDeadlineMs: Number(env.DRAIN_DEADLINE_MS || 45_000),
    idleOrphanAgeMs: Number(env.IDLE_ORPHAN_AGE_MS || 480_000),
    testMaxParallelForks16: Number(env.TEST_MAX_PARALLEL_FORKS_16 || 0),
    testMaxParallelForks8: Number(env.TEST_MAX_PARALLEL_FORKS_8 || 0),
    gradlePluginTestMaxParallelForks: Number(
      env.GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS || 0,
    ),
    integrationTestMaxParallelForks16: Number(
      env.INTEGRATION_TEST_MAX_PARALLEL_FORKS_16 || 0,
    ),
    integrationTestMaxParallelForks8: Number(
      env.INTEGRATION_TEST_MAX_PARALLEL_FORKS_8 || 0,
    ),
    budgetDisableThreshold: Number(env.BUDGET_DISABLE_THRESHOLD || 0.9),
    budgetInvokerSaEmail: env.BUDGET_INVOKER_SA_EMAIL || '',
    reconcileInvokerSaEmail:
      env.RECONCILE_INVOKER_SA_EMAIL || env.BUDGET_INVOKER_SA_EMAIL || '',
    // Where a runner VM asks for its registration: this service's own `/registration`, the audience its identity
    // token must name.
    registrationUrl: env.RUNNER_REGISTRATION_URL || '',
  };
}

export function createServer(config = loadConfig()) {
  // In-process capacity reservation & single-flight drain coordination.
  // Paired with Cloud Run `max_instance_count = 1`, this prevents concurrent
  // burst webhooks from overshooting `maxConcurrentRunners` or draining duplicates.
  const pendingVms = new Map();
  let capacityChain = Promise.resolve();
  const withCapacityLock = fn => {
    const next = capacityChain.then(fn, fn);
    capacityChain = next.then(
      () => undefined,
      () => undefined,
    );
    return next;
  };
  const keys = googleKeys();
  let drainInFlight = false;
  let drainPending = false;
  const triggerCoalescedDrain = async (gcpToken, ghToken) => {
    if (drainInFlight) {
      drainPending = true;
      return 0;
    }
    drainInFlight = true;
    let totalDrained = 0;
    try {
      do {
        drainPending = false;
        totalDrained += await drainQueuedJobs(config, gcpToken, ghToken, {
          pendingVms,
          withCapacityLock,
        });
      } while (drainPending);
    } finally {
      drainInFlight = false;
    }
    return totalDrained;
  };

  return http.createServer(async (req, res) => {
    try {
      if (req.method === 'GET' && req.url === '/healthz') {
        res.writeHead(200, { 'Content-Type': 'text/plain' });
        res.end('ok');
        return;
      }

      if (req.method === 'POST' && req.url === '/webhook') {
        const rawBody = await readRawBody(req);
        if (
          !verifyGitHubSignature(
            rawBody,
            req.headers['x-hub-signature-256'],
            config.githubWebhookSecret,
          )
        ) {
          res.writeHead(401).end('invalid signature');
          return;
        }
        const event = req.headers['x-github-event'];
        if (event === 'ping') {
          res.writeHead(200).end('pong');
          return;
        }
        if (event !== 'workflow_job') {
          res.writeHead(202).end('ignored event');
          return;
        }

        const payload = JSON.parse(rawBody.toString('utf8'));
        if (payload.repository?.full_name !== config.allowedRepository) {
          res.writeHead(403).end('disallowed repository');
          return;
        }

        const job = payload.workflow_job;
        const selected = selectRunnerProfile(job?.labels);
        const isOurCompletedRunner =
          payload.action === 'completed' &&
          typeof job?.runner_name === 'string' &&
          job.runner_name.startsWith('wow-ci-job-');
        if (!selected && !isOurCompletedRunner) {
          res.writeHead(202).end('not a gcp runner label');
          return;
        }

        const name = instanceNameForJob(job.id);
        const gcpToken = await getGcpAccessToken();

        if (payload.action === 'queued') {
          const ghToken = await getGitHubInstallationToken(config);
          const workflowRun = await getWorkflowRun(config, ghToken, job.run_id);
          const auth = authorizeWorkflowRun(
            workflowRun,
            config.allowedRepository,
            { cacheWriterOnly: Boolean(selected.profile.cacheWriterOnly) },
          );
          if (!auth.allowed) {
            console.warn(
              `Rejected GCP runner request for ${name} (run ${job.run_id}): ${auth.reason}`,
            );
            res.writeHead(202).end(auth.reason);
            return;
          }
          const reservation = await withCapacityLock(async () => {
            const activeRunners = await listActiveRunners(config, gcpToken);
            if (!activeRunners) return { reserved: false, reason: 'unknown' };
            const effectiveSize = new Set([
              ...activeRunners.keys(),
              ...pendingVms.keys(),
            ]).size;
            if (effectiveSize >= config.maxConcurrentRunners) {
              return { reserved: false, reason: 'cap', effectiveSize };
            }
            const profileLimit = selected.profile.maxActive;
            if (
              profileLimit &&
              countActiveForLabel(activeRunners, pendingVms, selected.label) >=
                profileLimit
            ) {
              return {
                reserved: false,
                reason: 'profile_cap',
                effectiveSize,
              };
            }
            pendingVms.set(name, selected.label);
            return { reserved: true, effectiveSize: effectiveSize + 1 };
          });
          if (!reservation.reserved) {
            if (reservation.reason === 'unknown') {
              res.writeHead(202).end('queued for drain');
              return;
            }
            if (reservation.reason === 'profile_cap') {
              console.log(
                `Profile cap (${selected.profile.maxActive}) already active for ${selected.label}; deferring ${name}`,
              );
              res.writeHead(202).end('profile already active');
              return;
            }
            console.warn(
              `Concurrency cap reached (${reservation.effectiveSize}/${config.maxConcurrentRunners}) for ${name}; will drain on next completion`,
            );
            res.writeHead(202).end('queued for drain');
            return;
          }
          let result;
          try {
            const jitConfig = await generateJitConfig(
              config,
              ghToken,
              name,
              selected.label,
            );
            result = await createRunnerVm(config, gcpToken, {
              name,
              label: selected.label,
              profile: selected.profile,
              workflowRun,
              jitConfig,
            });
          } finally {
            pendingVms.delete(name);
          }
          console.log(
            `Launched ${name} (${selected.label} / ${result.machineType}) in ${result.zone}`,
          );
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              name,
              zone: result.zone,
              machineType: result.machineType,
            }),
          );
          return;
        }

        if (payload.action === 'completed') {
          const ghToken = await getGitHubInstallationToken(config);
          const runnerIsBusy = await isGitHubRunnerBusy(
            config,
            ghToken,
            job.runner_name,
          );
          const cleanupTargets = selectSafeCleanupTargets(job.runner_name, {
            runnerIsBusy,
          });
          if (job.runner_name && runnerIsBusy) {
            console.warn(
              `Skipping immediate deletion of ${job.runner_name}: runner still reported busy`,
            );
          }
          const deletedZone = await deleteRunnerVmIfPresent(
            config,
            gcpToken,
            cleanupTargets,
          );
          const drained = await triggerCoalescedDrain(gcpToken, ghToken);
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              name: job.runner_name || name,
              cleanedUpZone: deletedZone,
              drained,
            }),
          );
          return;
        }

        res.writeHead(202).end('ignored action');
        return;
      }

      // A runner VM's root asks for its registration with its identity token: handed once, to that instance alone.
      if (req.method === 'POST' && req.url === '/registration') {
        const auth = req.headers.authorization ?? '';
        const name = auth.startsWith('Bearer ')
          ? verifyInstanceIdentity(auth.slice('Bearer '.length).trim(), {
              config,
              audience: config.registrationUrl,
              keys: await keys(),
            })
          : null;
        if (!name) {
          res.writeHead(401).end('unauthorized registration');
          return;
        }
        const jitConfig = await takeRegistration(config, await getGcpAccessToken(), name);
        if (!jitConfig) {
          res.writeHead(404).end('no registration');
          return;
        }
        console.log(`Registration handed to ${name}`);
        res.writeHead(200, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' });
        res.end(jitConfig);
        return;
      }

      if (req.method === 'POST' && req.url === '/reconcile') {
        const expectedEmail =
          config.reconcileInvokerSaEmail || config.budgetInvokerSaEmail;
        const ok = await verifyPubSubOidcToken(
          req.headers.authorization,
          expectedEmail,
          requestAudience(req),
        );
        if (!ok) {
          res.writeHead(401).end('unauthorized reconcile');
          return;
        }
        const gcpToken = await getGcpAccessToken();
        const ghToken = await getGitHubInstallationToken(config);
        const reaped = await reapIdleOrphanVms(config, gcpToken, ghToken);
        await deleteRunnerVmIfPresent(config, gcpToken, []);
        const drained = await triggerCoalescedDrain(gcpToken, ghToken);
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ reconciled: true, reaped, drained }));
        return;
      }

      if (req.method === 'POST' && req.url === '/budget-alert') {
        const ok = await verifyPubSubOidcToken(
          req.headers.authorization,
          config.budgetInvokerSaEmail,
          requestAudience(req),
        );
        if (!ok) {
          res.writeHead(401).end('unauthorized budget alert');
          return;
        }
        const rawBody = await readRawBody(req);
        const envelope = JSON.parse(rawBody.toString('utf8'));
        const dataJson = Buffer.from(envelope.message?.data || '', 'base64').toString('utf8');
        const alert = JSON.parse(dataJson || '{}');
        const ratio =
          alert.budgetAmount > 0 ? alert.costAmount / alert.budgetAmount : 0;
        if (ratio >= config.budgetDisableThreshold) {
          const ghToken = await getGitHubInstallationToken(config);
          await disableGcpRunnerVariables(config, ghToken);
          console.warn(
            `Budget circuit breaker tripped (${alert.costAmount}/${alert.budgetAmount} ${alert.currencyCode}): disabled GCP runner variables`,
          );
        }
        res.writeHead(200).end('processed');
        return;
      }

      res.writeHead(404).end('not found');
    } catch (error) {
      console.error('Dispatcher error:', error);
      res.writeHead(500).end('internal error');
    }
  });
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const config = loadConfig();
  const server = createServer(config);
  server.listen(config.port, () => {
    console.log(`Wow GCP CI dispatcher listening on :${config.port}`);
  });
}
