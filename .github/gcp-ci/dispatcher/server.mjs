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
 * The URL a runner VM asks for its registration, or a throw: a well-formed https string, and nothing that ends the
 * single quotes it stands in in the startup script.
 */
function requireRegistrationUrl(value) {
  if (
    typeof value !== 'string' ||
    !value.isWellFormed() ||
    !/^https:\/\/[^\s'"]+$/.test(value)
  ) {
    throw new Error(
      'registrationUrl (RUNNER_REGISTRATION_URL) must be an https URL',
    );
  }
  return value;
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
  requireRegistrationUrl(registrationUrl);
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
/** How long a launch waits for its zone operation to end, and the pause between two asks. */
const OPERATION_WAIT_MS = 60_000;
const OPERATION_POLL_MS = 1_000;
/** How long a launch that ended keeps its place in the caps while no list shows its VM. */
const CREATION_HOLD_MS = 180_000;

/** The Compute Engine URL of `path` in `zone`. */
function zoneUrl(config, zone, path) {
  return `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/${path}`;
}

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
 * last page, by `zone/name`: two zones may hold a VM of one name, and both count. The caps are checked against this
 * count, so one that is not whole is none: null when a zone does not answer, and the caller launches nothing until the
 * next reconcile (fail-closed).
 */
async function listActiveRunners(config, gcpToken) {
  const runners = new Map();
  const listZone = async zone => {
    let pageToken = '';
    do {
      const url =
        zoneUrl(config, zone, 'instances') +
        `?filter=${encodeURIComponent('labels.wow-ci-runner="true" AND status!="TERMINATED"')}` +
        (pageToken ? `&pageToken=${encodeURIComponent(pageToken)}` : '');
      const res = await fetchRead(config, url, { Authorization: `Bearer ${gcpToken}` });
      if (!res.ok) throw new Error(`${zone}: HTTP ${res.status}`);
      const data = await res.json();
      for (const vm of data.items ?? []) {
        runners.set(`${zone}/${vm.name}`, {
          id: vm.id ? String(vm.id) : '',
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

/** The label of a `pendingVms` entry: a reservation, or the plain label the exported counters also take. */
const reservedLabel = entry =>
  typeof entry === 'string' ? entry : entry.label;

/**
 * Whether the VM of a `pendingVms` entry is among the listed ones. A reservation whose zone is known is looked for in
 * that zone alone, as another may hold a VM of its name; any other entry is by its name in `listedNames`. A list keyed
 * by bare names, which the exported counters also take, knows no zones.
 */
const isListed = (activeRunners, listedNames, vmName, entry) =>
  entry.zone
    ? activeRunners.has(`${entry.zone}/${vmName}`) || activeRunners.has(vmName)
    : listedNames.has(vmName);

/** Count active VMs carrying a specific profile label, plus the in-flight ones no list shows yet. */
export function countActiveForLabel(activeRunners, pendingVms, label) {
  const listed = new Set();
  let count = 0;
  for (const vm of activeRunners.values()) {
    listed.add(vm.name);
    if (vm.label === label) count += 1;
  }
  for (const [vmName, entry] of pendingVms.entries()) {
    if (
      reservedLabel(entry) === label &&
      !isListed(activeRunners, listed, vmName, entry)
    ) {
      count += 1;
    }
  }
  return count;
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
  for (const [vmName, entry] of pendingVms.entries()) {
    if (
      !inProgressRunnerNames.has(vmName) &&
      !isListed(activeRunners, counted, vmName, entry)
    ) {
      const label = reservedLabel(entry);
      bootingByLabel.set(label, (bootingByLabel.get(label) || 0) + 1);
    }
  }
  return bootingByLabel;
}

/** Give up a reservation, unless its name is already another launch's. */
function release(pendingVms, reservation) {
  if (pendingVms.get(reservation.name) === reservation) {
    pendingVms.delete(reservation.name);
  }
}

/** When a launch held from now on expires. */
const holdUntil = config =>
  Date.now() + (config.creationHoldMs ?? CREATION_HOLD_MS);

/** The launch held under `name`, null when there is none, or it is in flight or being settled by [settleHolds]. */
function heldLaunch(pendingVms, name) {
  const reservation = pendingVms.get(name);
  return reservation && reservation.heldUntilMs !== null ? reservation : null;
}

/** Give up a held launch, unless [settleHolds] is settling it: its name is free only once its secret is gone. */
function releaseHeld(pendingVms, reservation) {
  if (reservation && reservation.heldUntilMs !== null) {
    release(pendingVms, reservation);
  }
}

/**
 * What the caps are checked against: the listed VMs, and the reservations no list shows yet. Null when the VMs cannot
 * be counted. Drops the held launches that are listed by now, or that expired.
 */
async function readCapacity(config, gcpToken, pendingVms) {
  for (const r of [...pendingVms.values()]) {
    if (r.heldUntilMs !== null && Date.now() >= r.heldUntilMs) {
      release(pendingVms, r);
    }
  }
  // Copied before the list is read: a launch that settles meanwhile may be missing from it.
  const reserved = new Map(pendingVms);
  // Only a launch held before the list was read can be given up for it: what the list shows of one held since may be
  // the VM of an earlier try, which its zone refused in the end.
  const heldBefore = new Set(
    [...reserved.values()].filter(r => r.heldUntilMs !== null),
  );
  const active = await listActiveRunners(config, gcpToken);
  if (!active) return null;
  const listed = new Set([...active.values()].map(vm => vm.name));
  for (const r of heldBefore) {
    if (r.heldUntilMs !== null && isListed(active, listed, r.name, r)) {
      release(pendingVms, r);
      reserved.delete(r.name);
    }
  }
  const unlisted = [...reserved.values()].filter(
    r => !isListed(active, listed, r.name, r),
  );
  return { active, reserved, size: active.size + unlisted.length };
}

/** Whether two listings of one `zone/name` show one machine: one made since under that name differs in either field. */
const sameVmInstance = (a, b) =>
  a?.id === b.id && a.createdAtMs === b.createdAtMs;

/** The job a runner VM was launched for, null when its name is no runner VM's. */
const runnerJobId = name =>
  /^wow-ci-job-(\d+)(?:-[0-9a-f]{6})?$/.exec(name)?.[1] ?? null;

/**
 * Whether a VM launched for this job is on its way or up. With `busyVms`, the VMs by `zone/name` that run a job, one of
 * these does not count, nor one that is going down. A VM made since under the name of a busy one is another VM, as its
 * `id` or its creation time tells, and counts.
 */
function jobHasRunner(jobId, active, reserved, busyVms) {
  const own = name => runnerJobId(name) === String(jobId);
  if ([...reserved.keys()].some(own)) return true;
  const isBusy = vm =>
    sameVmInstance(busyVms.get(`${vm.zone}/${vm.name}`), vm);
  return [...active.values()].some(
    vm =>
      own(vm.name) &&
      (!busyVms || (LIVE_VM_STATUSES.has(vm.status) && !isBusy(vm))),
  );
}

/**
 * Reserve the VM `name` for a job: the one place a launch starts from, under the lock and after a whole count, so that
 * a job gets one runner whichever of the webhook and the drain comes first. Answers the `reservation`, or the `reason`
 * there is none. `spareByLabel` holds the idle VMs that no job has as its own; the job takes one of these first.
 */
async function reserveRunner(
  config,
  gcpToken,
  { pendingVms, withCapacityLock },
  { name, jobId, selected, busyVms, spareByLabel },
) {
  return withCapacityLock(async () => {
    const capacity = await readCapacity(config, gcpToken, pendingVms);
    if (!capacity) return { reason: 'unknown' };
    const { active, reserved, size } = capacity;
    const { label, profile } = selected;
    if (jobHasRunner(jobId, active, reserved, busyVms)) {
      return { reason: 'covered' };
    }
    const spare = spareByLabel?.get(label) ?? 0;
    if (spare > 0) {
      spareByLabel.set(label, spare - 1);
      return { reason: 'covered' };
    }
    if (size >= config.maxConcurrentRunners) {
      return { reason: 'cap', effectiveSize: size };
    }
    if (
      profile.maxActive &&
      countActiveForLabel(active, reserved, label) >= profile.maxActive
    ) {
      return { reason: 'profile_cap', effectiveSize: size };
    }
    // Held only once its launch ends with a VM that exists or may: from then on `zone` says where, and `opName`, when
    // nothing confirmed it, what to ask.
    const reservation = { name, label, heldUntilMs: null, zone: '', opName: '' };
    pendingVms.set(name, reservation);
    return { reservation };
  });
}

/**
 * Whether GitHub says the job no longer waits for a runner. Anything but a clear answer is no: a job GitHub has only
 * just created may not be found yet.
 */
async function jobLeftQueue(config, ghToken, jobId) {
  try {
    const res = await fetch(
      `https://api.github.com/repos/${config.allowedRepository}/actions/jobs/${jobId}`,
      {
        headers: {
          Authorization: `Bearer ${ghToken}`,
          Accept: 'application/vnd.github+json',
          'User-Agent': 'wow-gcp-ci-dispatcher',
        },
        signal: AbortSignal.timeout(config.readTimeoutMs ?? READ_TIMEOUT_MS),
      },
    );
    if (!res.ok) return false;
    const { status } = await res.json();
    return typeof status === 'string' && status !== 'queued';
  } catch {
    return false;
  }
}

/**
 * Launch the VM of a reservation and answer how it ended (see [createRunnerVm]), or `not_queued` when the job needs
 * none any more. The reservation is given up when no VM came of it, and held otherwise: a VM that was `created`, that
 * `exists` or that may (`ambiguous`) can be missing from the lists for a while, so it counts until it is listed or
 * deleted, its operation failed, or the hold expires.
 */
async function launchReserved(
  config,
  { gcpToken, ghToken, pendingVms },
  { reservation, job, run, selected },
) {
  let held = false;
  try {
    // Before any network call or runner registration; inside the try, so that the place is given up.
    requireRegistrationUrl(config.registrationUrl);
    // Asked once the place is reserved: nothing else can launch the job from here on.
    if (await jobLeftQueue(config, ghToken, job.id)) {
      return { kind: 'not_queued' };
    }
    // Re-validated and captured right before minting, so a config mutated across awaits cannot mint in vain.
    const registrationUrl = requireRegistrationUrl(config.registrationUrl);
    const { name, label } = reservation;
    const jitConfig = await generateJitConfig(config, ghToken, name, label);
    const result = await createRunnerVm(config, gcpToken, {
      name,
      label,
      profile: selected.profile,
      workflowRun: run,
      jitConfig,
      registrationUrl,
    });
    // A launch every zone refused throws: each outcome that comes here names the zone of its VM.
    held = true;
    Object.assign(reservation, {
      heldUntilMs: holdUntil(config),
      zone: result.zone,
      opName: result.opName ?? '',
    });
    return result;
  } finally {
    if (!held) release(pendingVms, reservation);
  }
}

/**
 * Ask the operation of each held launch how it ended. One that failed frees its job and its secret; one still open is
 * held on; one that is done, or cannot be read, stays held until its VM is listed or the hold expires.
 */
async function settleHolds(config, gcpToken, pendingVms) {
  await Promise.all(
    [...pendingVms.values()].map(async r => {
      if (r.heldUntilMs === null || !r.zone || !r.opName) return;
      // Not held while it is settled: no count can expire it before its operation, or the delete of its secret, answers.
      const priorHold = r.heldUntilMs;
      r.heldUntilMs = null;
      let op;
      try {
        const res = await fetchRead(
          config,
          zoneUrl(config, r.zone, `operations/${r.opName}`),
          { Authorization: `Bearer ${gcpToken}` },
        );
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        op = await res.json();
      } catch {
        if (pendingVms.get(r.name) === r) r.heldUntilMs = priorHold;
        return;
      }
      // Given up while the operation was read: the name may be another launch's by now, its secret too.
      if (pendingVms.get(r.name) !== r) return;
      if (operationOutcome(op)?.kind === 'done_error') {
        // The secret first: a name given up may be launched, and registered, again.
        try {
          await deleteRegistration(config, gcpToken, r.name);
        } catch {
          // Secret Manager deletes it after [REGISTRATION_TTL].
        } finally {
          release(pendingVms, r);
        }
      } else if (op?.status === 'RUNNING' || op?.status === 'PENDING') {
        r.heldUntilMs = holdUntil(config);
      } else {
        r.heldUntilMs = priorHold;
      }
    }),
  );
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
 * never deleted. Each is deleted in its own zone: `reaped` counts the deletes GCE confirmed,
 * `failed` those it did not; a VM that was gone already is neither.
 */
async function reapIdleOrphanVms(
  config,
  gcpToken,
  ghToken,
  { pendingVms, withCapacityLock },
) {
  const none = { reaped: 0, failed: 0 };
  const activeRunners = await listActiveRunners(config, gcpToken);
  if (!activeRunners) return none;
  const minAgeMs = config.idleOrphanAgeMs || 480_000;
  const preliminary = selectIdleOrphanCandidates(activeRunners, { minAgeMs });
  if (preliminary.length === 0) return none;

  const inProgressRunnerNames = await listInProgressRunnerNames(
    config,
    ghToken,
  );
  if (!inProgressRunnerNames) return none;

  const candidates = selectIdleOrphanCandidates(activeRunners, {
    minAgeMs,
    inProgressRunnerNames,
  }).filter(vm => vm.name.startsWith('wow-ci-job-'));

  const idle = [];
  await Promise.all(
    candidates.map(async vm => {
      if (!(await isGitHubRunnerBusy(config, ghToken, vm.name))) idle.push(vm);
    }),
  );
  if (idle.length === 0) return none;
  // Listed again, under the lock so that no launch starts meanwhile: a name may be another VM's by now.
  const unchanged = await withCapacityLock(async () => {
    const current = await listActiveRunners(config, gcpToken);
    return idle.filter(vm => {
      // A launch of this name may rest on the VM, unless its own is known to be in another zone.
      const launch = pendingVms.get(vm.name);
      if (launch && (!launch.zone || launch.zone === vm.zone)) return false;
      return sameVmInstance(current?.get(`${vm.zone}/${vm.name}`), vm);
    });
  });

  const reaped = [];
  let failed = 0;
  await Promise.all(
    unchanged.map(async ({ name, zone }) => {
      const outcome = await deleteListedVm(config, gcpToken, pendingVms, zone, name);
      if (outcome === 'deleted') reaped.push(`${zone}/${name}`);
      if (outcome === 'failed') failed += 1;
    }),
  );
  if (reaped.length > 0) {
    console.warn(
      `Reaped ${reaped.length} idle orphan runner VM(s): ${reaped.join(', ')}`,
    );
  }
  return { reaped: reaped.length, failed };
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
 * A job whose own VM is on its way or idle needs none. The others are matched per label against
 * the booting/idle VMs left over (active VMs not yet executing an in_progress job, plus in-flight
 * reservations) so we neither starve queued jobs nor over-provision duplicates.
 */
async function drainQueuedJobs(
  config,
  gcpToken,
  ghToken,
  { pendingVms = new Map(), withCapacityLock = fn => fn() } = {},
) {
  await settleHolds(config, gcpToken, pendingVms);
  // Counted before the runs are read: a VM launched since covers its own job and no other.
  const start = await readCapacity(config, gcpToken, pendingVms);
  if (!start) return 0;
  const initialSlots = config.maxConcurrentRunners - start.size;
  if (initialSlots <= 0) return 0;

  // Include `pending` runs (e.g. concurrency-queued runs like GCP Cache Warm whose
  // job is already `queued` while the run stays `pending` waiting on a prior run).
  const runs = await listRunsWithJobs(config, ghToken, [
    'in_progress',
    'queued',
    'pending',
  ]);
  if (!runs) return 0;
  const busy = inProgressRunners(runs);
  // A job names its runner only: told apart from a later VM of that name by what was listed before the runs were read.
  const busyVms = new Map(
    [...start.active.values()]
      .filter(vm => busy.has(vm.name))
      .map(({ zone, name, id, createdAtMs }) => [
        `${zone}/${name}`,
        { id, createdAtMs },
      ]),
  );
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

  // Count live booting/idle VMs per label (excluding STOPPING/TERMINATED VMs and busy runners),
  // less the one of each job that has its own: no other job may use that up.
  const spareByLabel = countBootingByLabel(start.active, start.reserved, busy);
  const prioritized = prioritizeQueuedJobs(queuedJobs).filter(
    ({ job, selected: { label } }) => {
      if (!jobHasRunner(job.id, start.active, start.reserved, busyVms)) {
        return true;
      }
      spareByLabel.set(label, Math.max(0, (spareByLabel.get(label) ?? 0) - 1));
      return false;
    },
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
      launched + batch.length < maxDrainPerCall &&
      Date.now() < deadlineMs
    ) {
      const candidate = prioritized[cursor++];
      const vcpus = profileVcpuCount(candidate.selected.profile);
      if (quotaExhaustedVcpus.has(vcpus)) continue;
      const baseName = instanceNameForJob(candidate.job.id);
      const suffix = crypto.randomBytes(3).toString('hex');
      const { reservation, reason } = await reserveRunner(
        config,
        gcpToken,
        { pendingVms, withCapacityLock },
        {
          name: `${baseName}-${suffix}`.slice(0, 63),
          jobId: candidate.job.id,
          selected: candidate.selected,
          busyVms,
          spareByLabel,
        },
      );
      if (reservation) {
        batch.push({ ...candidate, reservation, vcpus });
      } else if (reason === 'cap' || reason === 'unknown') {
        instanceQuotaExhausted = true;
        break;
      }
    }

    if (batch.length === 0) break;

    await Promise.allSettled(
      batch.map(async ({ job, run, selected, reservation, vcpus }) => {
        const { name } = reservation;
        try {
          const result = await launchReserved(
            config,
            { gcpToken, ghToken, pendingVms },
            { reservation, job, run, selected },
          );
          if (result.kind !== 'created') {
            logNotLaunched(name, result);
            return;
          }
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
        }
      }),
    );
  }
  return launched;
}

/** Say why a launch that did not fail started no VM, or none that is confirmed. */
function logNotLaunched(name, { kind, zone, detail }) {
  console.warn(
    `Not launched: ${name}: ${kind}` +
      (zone ? ` in ${zone}` : '') +
      (detail ? ` (${detail})` : ''),
  );
}

/** Whether a GCE operation says it failed: with an `error`, or with nothing but an HTTP error status. */
const operationFailed = op =>
  Boolean(op?.error) || Number(op?.httpErrorStatusCode) >= 400;

/** How a GCE operation ended: `done_ok`, `done_error` with its `detail`, or null while it has not. */
function operationOutcome(op) {
  if (op?.status !== 'DONE') return null;
  if (!operationFailed(op)) return { kind: 'done_ok' };
  const errors = Array.isArray(op.error?.errors) ? op.error.errors : [];
  const detail = errors.map(e => `${e?.code}:${e?.message}`).join('; ');
  return {
    kind: 'done_error',
    detail:
      detail ||
      `${op.httpErrorStatusCode ?? ''} ${op.httpErrorMessage ?? 'operation failed'}`.trim(),
  };
}

/**
 * Wait for a GCE zone operation to end, so async quota/stockout failures trigger fallback: `done_ok` or `done_error`.
 * One answer of `wait` may come before the end, and a 5xx, a 429 or a lost answer says nothing of the operation, so it
 * is asked again until `waitMs`, by default `config.operationWaitMs`. Past that, or when it may not be read, it is
 * `ambiguous`.
 */
async function waitZoneOperation(config, gcpToken, zone, opName, { waitMs } = {}) {
  const url = zoneUrl(config, zone, `operations/${opName}/wait`);
  const deadline =
    Date.now() + (waitMs ?? config.operationWaitMs ?? OPERATION_WAIT_MS);
  for (;;) {
    let detail;
    try {
      const res = await fetch(url, {
        method: 'POST',
        headers: { Authorization: `Bearer ${gcpToken}` },
        signal: AbortSignal.timeout(Math.max(1, deadline - Date.now())),
      });
      if (res.ok) {
        const op = await res.json();
        const outcome = operationOutcome(op);
        if (outcome) return outcome;
        detail = `still ${op?.status}`;
      } else {
        detail = `wait ${res.status}`;
        await res.body?.cancel();
        if (res.status < 500 && res.status !== 429) {
          return { kind: 'ambiguous', detail };
        }
      }
    } catch (err) {
      detail = `wait: ${err.message}`;
    }
    const left = deadline - Date.now();
    if (left <= 0) return { kind: 'ambiguous', detail };
    const pause = Math.min(left, config.operationPollMs ?? OPERATION_POLL_MS);
    await new Promise(resolve => setTimeout(resolve, pause));
    // Slept to the deadline: another ask would have no time left for its answer.
    if (deadline - Date.now() <= 0) return { kind: 'ambiguous', detail };
  }
}

/**
 * Create one ephemeral GCE VM, trying fallback zones and machine families on Spot/quota limits. The outcome's `kind`:
 * `created`; `exists`, when its zone holds a VM of this name; or `ambiguous`, when nothing confirms whether the VM was
 * created. Throws only when every zone and family is confirmed to have refused it.
 */
async function createRunnerVm(
  config,
  gcpToken,
  {
    name,
    label,
    profile,
    workflowRun,
    jitConfig,
    registrationUrl = config.registrationUrl,
  },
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
    registrationUrl,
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
    // Best-effort cleanup so unused secrets do not linger: no VM was created, so none asks for this one. An `exists` or
    // `ambiguous` outcome does not come here, as a VM may still ask (Secret Manager's 1h TTL is the backstop).
    await deleteRegistration(config, gcpToken, name).catch(() => false);
    throw err;
  }
}

/** The reasons GCE names in a 503 that refuses an insert for want of quota or machines. */
const GCE_CAPACITY_REASONS = new Set([
  'ZONE_RESOURCE_POOL_EXHAUSTED',
  'QUOTA_EXCEEDED',
  'RESOURCE_NOT_READY',
  'STOCKOUT',
]);

/** Whether GCE's `reason` is one of these, as it is or in the camel case of its API (`quotaExceeded`). */
const isCapacityReason = reason =>
  GCE_CAPACITY_REASONS.has(
    String(reason || '')
      .replace(/([a-z])([A-Z])/g, '$1_$2')
      .toUpperCase(),
  );

/**
 * Whether an insert's error answer says that it was not taken, so that another zone may be asked. A 503 in JSON says it
 * by the reason of every error, or the status when it lists none, and never by a message: a backend error's may speak
 * of exhausted retries.
 */
function isRefusal(status, text) {
  if (status !== 503) return status < 500 && status !== 408;
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    return /\bquota\b|\bzone_resource_pool_exhausted\b|\bstockout\b/i.test(text);
  }
  const error = parsed?.error;
  const reasons = Array.isArray(error?.errors)
    ? error.errors.map(e => e?.reason || e?.code)
    : [error?.status];
  return reasons.length > 0 && reasons.every(isCapacityReason);
}

/**
 * Ask one zone for a VM and wait for the answer: `created`, `exists`, `ambiguous` (a lost answer, or one that does not
 * say whether the insert was taken or how it ended), `refused` by the request or `done_error` by its operation.
 */
async function insertInstance(config, gcpToken, zone, body) {
  let op;
  try {
    const res = await fetch(zoneUrl(config, zone, 'instances'), {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${gcpToken}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(config.readTimeoutMs ?? READ_TIMEOUT_MS),
    });
    if (res.status === 409) return { kind: 'exists' };
    if (!res.ok) {
      const text = await res.text().catch(() => '');
      const detail = `${res.status} ${text}`;
      return isRefusal(res.status, text)
        ? { kind: 'refused', detail }
        : { kind: 'ambiguous', opName: '', detail };
    }
    op = await res.json();
  } catch (err) {
    return { kind: 'ambiguous', opName: '', detail: `insert: ${err.message}` };
  }
  let outcome = operationOutcome(op);
  if (!outcome && op?.name) {
    outcome = await waitZoneOperation(config, gcpToken, zone, op.name);
  }
  // An operation that has not ended, and has no name to ask it by, confirms nothing. Only one whose name is empty and
  // that has no status at all, as a stub of GCE answers, counts as done.
  outcome ??=
    op?.name === '' && op.status === undefined
      ? { kind: 'done_ok' }
      : { kind: 'ambiguous', detail: `no operation to ask: ${JSON.stringify(op)}` };
  if (outcome.kind === 'done_ok') return { kind: 'created' };
  return { ...outcome, opName: op?.name || '' };
}

/**
 * Insert the runner VM [name], trying fallback zones and machine families on Spot/quota limits. Only a confirmed
 * refusal moves on to the next: after any other answer a second zone could start a second VM for the same job.
 */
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

      const outcome = await insertInstance(config, gcpToken, zone, body);
      if (outcome.kind !== 'refused' && outcome.kind !== 'done_error') {
        return { ...outcome, zone, machineType };
      }
      lastError = `${machineType}@${zone}: ${outcome.detail}`;
      if (outcome.kind === 'refused') continue;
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

/**
 * Delete one VM in its zone: `deleted` once GCE confirms that the delete is done, `absent` when there is no VM, and
 * `failed` on any other answer or none, or when the delete does not end within `config.deleteWaitMs`. Never throws, and
 * logs a failure: the VM stays counted as long as it is listed, and the next reconcile tries again.
 */
async function deleteInstance(config, gcpToken, zone, name) {
  let detail;
  try {
    const res = await fetch(zoneUrl(config, zone, `instances/${name}`), {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${gcpToken}` },
      signal: AbortSignal.timeout(config.readTimeoutMs ?? READ_TIMEOUT_MS),
    });
    if (res.status === 404) return 'absent';
    if (res.ok) {
      const op = await res.json();
      detail = `${res.status} ${JSON.stringify(op)}`;
      if (op && !operationFailed(op)) {
        if (op.name && op.status !== 'DONE') {
          const outcome = await waitZoneOperation(config, gcpToken, zone, op.name, {
            waitMs: config.deleteWaitMs ?? config.operationWaitMs,
          });
          if (outcome.kind === 'done_ok') return 'deleted';
          detail = `${outcome.kind}: ${outcome.detail}`;
        } else if (op.status !== 'RUNNING' && op.status !== 'PENDING') {
          return 'deleted';
        }
      }
    } else {
      detail = `${res.status} ${await res.text()}`;
    }
  } catch (err) {
    detail = err.message;
  }
  console.error(`Deleting ${zone}/${name} failed: ${detail}`);
  return 'failed';
}

/**
 * Delete a VM the lists showed in `zone`, and once it is gone give up the launch held for it, which no list would end.
 * That launch is looked up first: one that takes the name while the VM is deleted keeps its place.
 */
async function deleteListedVm(config, gcpToken, pendingVms, zone, name) {
  const held = heldLaunch(pendingVms, name);
  const outcome = await deleteInstance(config, gcpToken, zone, name);
  if (outcome !== 'failed' && held?.zone === zone) releaseHeld(pendingVms, held);
  return outcome;
}

/**
 * Delete verified-idle runner VMs whose zone is not known, in every zone: `deletedZone` is the zone that held one, or
 * null, and `failedZones` are those where a delete is not confirmed, so that a VM may be left.
 */
async function deleteRunnerVmIfPresent(config, gcpToken, names) {
  let deletedZone = null;
  const failedZones = new Set();
  await Promise.all(
    config.runnerZones.flatMap(zone =>
      names.map(async name => {
        const outcome = await deleteInstance(config, gcpToken, zone, name);
        if (outcome === 'deleted') deletedZone = zone;
        if (outcome === 'failed') failedZones.add(zone);
      }),
    ),
  );
  return { deletedZone, failedZones };
}

/**
 * Sweep any TERMINATED ephemeral runner VMs so stopped disks never accumulate, but those in `handled`, by `zone/name`.
 * A zone that does not answer is left to the next sweep.
 */
async function sweepTerminatedVms(
  config,
  gcpToken,
  pendingVms,
  handled = new Set(),
) {
  await Promise.all(
    config.runnerZones.map(async zone => {
      let items;
      try {
        const res = await fetch(
          zoneUrl(config, zone, 'instances') +
            `?filter=${encodeURIComponent('labels.wow-ci-runner="true" AND status="TERMINATED"')}`,
          {
            headers: { Authorization: `Bearer ${gcpToken}` },
            signal: AbortSignal.timeout(config.readTimeoutMs ?? READ_TIMEOUT_MS),
          },
        );
        if (!res.ok) return;
        items = (await res.json()).items ?? [];
      } catch (err) {
        console.error(`The stopped VMs of ${zone} could not be listed: ${err.message}`);
        return;
      }
      await Promise.all(
        items
          .filter(vm => !handled.has(`${zone}/${vm.name}`))
          .map(vm =>
            deleteListedVm(config, gcpToken, pendingVms, zone, vm.name),
          ),
      );
    }),
  );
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
    registrationUrl: requireRegistrationUrl(env.RUNNER_REGISTRATION_URL),
  };
}

/** What a `queued` webhook answers when it launches no VM, or none that is confirmed. */
const NOT_LAUNCHED = {
  unknown: 'queued for drain',
  cap: 'queued for drain',
  profile_cap: 'profile already active',
  covered: 'runner already launched for this job',
  not_queued: 'job no longer queued',
  exists: 'runner already exists',
  ambiguous: 'launch unconfirmed',
};

export function createServer(config = loadConfig()) {
  // In-process capacity reservation & single-flight drain coordination.
  // Paired with Cloud Run `max_instance_count = 1`, this prevents concurrent
  // burst webhooks from overshooting `maxConcurrentRunners` or draining duplicates.
  // The reservations ([reserveRunner]), by VM name. They live in this process's memory alone: one that Cloud Run stops,
  // as it does when it scales to zero, forgets them, and its successor knows only the VMs the lists show. To outlive a
  // restart they would have to be stored outside.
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
          const { reservation, reason, effectiveSize } = await reserveRunner(
            config,
            gcpToken,
            { pendingVms, withCapacityLock },
            { name, jobId: job.id, selected },
          );
          if (!reservation) {
            if (reason === 'profile_cap') {
              console.log(
                `Profile cap (${selected.profile.maxActive}) already active for ${selected.label}; deferring ${name}`,
              );
            }
            if (reason === 'cap') {
              console.warn(
                `Concurrency cap reached (${effectiveSize}/${config.maxConcurrentRunners}) for ${name}; will drain on next completion`,
              );
            }
            res.writeHead(202).end(NOT_LAUNCHED[reason]);
            return;
          }
          const result = await launchReserved(
            config,
            { gcpToken, ghToken, pendingVms },
            { reservation, job, run: workflowRun, selected },
          );
          if (result.kind !== 'created') {
            logNotLaunched(name, result);
            res.writeHead(202).end(NOT_LAUNCHED[result.kind]);
            return;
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
          // Looked up before the delete: a launch that takes the name meanwhile keeps its place.
          const held = cleanupTargets.map(target =>
            heldLaunch(pendingVms, target),
          );
          const { deletedZone, failedZones } = await deleteRunnerVmIfPresent(
            config,
            gcpToken,
            cleanupTargets,
          );
          // A VM whose delete is not confirmed may still run, in no list: its launch stays held, and counts.
          for (const launch of held) {
            if (!failedZones.has(launch?.zone)) releaseHeld(pendingVms, launch);
          }
          const handled = config.runnerZones.flatMap(zone =>
            cleanupTargets.map(target => `${zone}/${target}`),
          );
          await sweepTerminatedVms(
            config,
            gcpToken,
            pendingVms,
            new Set(handled),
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
        const { reaped, failed } = await reapIdleOrphanVms(
          config,
          gcpToken,
          ghToken,
          { pendingVms, withCapacityLock },
        );
        await sweepTerminatedVms(config, gcpToken, pendingVms);
        const drained = await triggerCoalescedDrain(gcpToken, ghToken);
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            reconciled: true,
            reaped,
            drained,
            ...(failed > 0 && { reapFailed: failed }),
          }),
        );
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
