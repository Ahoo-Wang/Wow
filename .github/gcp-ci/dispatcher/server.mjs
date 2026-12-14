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
    testMaxParallelForks: 8,
    gradlePluginTestMaxParallelForks: 6,
  },
  'gcp-c3d-8': {
    machineType: 'c3d-standard-8',
    fallbackMachineTypes: ['c2d-standard-8', 'n2-standard-8'],
    spot: true,
    diskType: 'pd-balanced',
    diskSizeGb: 100,
    maxRunSeconds: 5400,
    testMaxParallelForks: 4,
    gradlePluginTestMaxParallelForks: 3,
  },
  'gcp-c3d-8-ondemand': {
    machineType: 'c3d-standard-8',
    fallbackMachineTypes: ['c2d-standard-8'],
    spot: false,
    diskType: 'pd-ssd',
    diskSizeGb: 100,
    maxRunSeconds: 12600,
    testMaxParallelForks: 4,
    gradlePluginTestMaxParallelForks: 3,
  },
};

/**
 * Workflows permitted to read the VPC-internal Gradle Build Cache (#8472 / #8481:
 * release, deploy, and documentation-publish workflows NEVER receive cache URLs).
 */
export const CACHE_READ_WORKFLOWS = new Set([
  'CI',
  'Bench',
  'GA end-to-end',
  'GCP Cache Warm',
]);

/** Only this workflow on `main` receives the VPC cache-writer tag and write URL. */
export const CACHE_WRITE_WORKFLOW = 'GCP Cache Warm';

/** GitHub repository variables cleared automatically when the monthly budget guard trips. */
export const BUDGET_GUARD_VARIABLES = [
  'WOW_GCP_RUNNER_HEAVY',
  'WOW_GCP_RUNNER_MEDIUM',
  'WOW_GCP_RUNNER_BENCH',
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

/** Decide cache URLs and VPC network tags for a workflow_job without violating #8472. */
export function cachePolicyForJob(
  workflowJob,
  { cacheReadUrl, cacheWriteUrl },
) {
  const workflowName = workflowJob?.workflow_name ?? '';
  const headBranch = workflowJob?.head_branch ?? '';
  const isCacheWriter =
    workflowName === CACHE_WRITE_WORKFLOW && headBranch === 'main';
  const tags = ['wow-ci-runner'];
  if (isCacheWriter) {
    tags.push('wow-ci-cache-writer');
  }
  let internalCacheUrl = '';
  let push = false;
  if (isCacheWriter && cacheWriteUrl) {
    internalCacheUrl = cacheWriteUrl;
    push = true;
  } else if (CACHE_READ_WORKFLOWS.has(workflowName) && cacheReadUrl) {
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

/** Build the GCE VM startup script that runs one ephemeral job and self-deletes. */
export function buildStartupScript({
  jitConfig,
  internalCacheUrl,
  cachePush,
  profile,
}) {
  const envLines = [
    `WOW_TEST_MAX_PARALLEL_FORKS=${profile.testMaxParallelForks}`,
    `WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=${profile.gradlePluginTestMaxParallelForks}`,
  ];
  if (internalCacheUrl) {
    envLines.push(`WOW_GRADLE_CACHE_INTERNAL_URL=${internalCacheUrl}`);
    if (cachePush) {
      envLines.push('WOW_GRADLE_CACHE_PUSH=true');
    }
  }
  const purgeGradleHome = !internalCacheUrl
    ? 'rm -rf "$RUNNER_HOME/.gradle"\n'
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
RUNNER_DIR="$RUNNER_HOME/actions-runner"
${purgeGradleHome}cat <<'ENVFILE' > "$RUNNER_DIR/.env"
${envLines.join('\n')}
ENVFILE
chown runner:runner "$RUNNER_DIR/.env"

# Execute exactly one job using the single-use JIT configuration and exit.
su - runner -c "cd '$RUNNER_DIR' && ./run.sh --jitconfig '${jitConfig}'"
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
        labels: ['self-hosted', 'Linux', 'X64', label],
        work_folder: '_work',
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

/** Count currently running ephemeral CI runner VMs across configured zones. */
async function countActiveRunners(config, gcpToken) {
  let count = 0;
  for (const zone of config.runnerZones) {
    const url =
      `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/instances` +
      `?filter=${encodeURIComponent('labels.wow-ci-runner="true" AND status!="TERMINATED"')}`;
    const res = await fetch(url, {
      headers: { Authorization: `Bearer ${gcpToken}` },
    });
    if (!res.ok) continue;
    const data = await res.json();
    count += (data.items ?? []).length;
  }
  return count;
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
  { name, label, profile, workflowJob, jitConfig },
) {
  const { tags, internalCacheUrl, push } = cachePolicyForJob(workflowJob, {
    cacheReadUrl: config.cacheReadUrl,
    cacheWriteUrl: config.cacheWriteUrl,
  });
  const startupScript = buildStartupScript({
    jitConfig,
    internalCacheUrl,
    cachePush: push,
    profile,
  });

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
        disks: [
          {
            boot: true,
            autoDelete: true,
            initializeParams: {
              sourceImage: `projects/${config.projectId}/global/images/family/${config.runnerImageFamily}`,
              diskType: `zones/${zone}/diskTypes/${profile.diskType}`,
              diskSizeGb: String(profile.diskSizeGb),
            },
          },
        ],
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
      // On family-level quota exhaustion, skip remaining zones for this machineType.
      if (outcome.detail.includes('QUOTA_EXCEEDED')) {
        break;
      }
    }
  }
  throw new Error(`All zones/families failed for ${name}: ${lastError}`);
}

/** Safety cleanup: delete a job's VM if it still exists when GitHub reports completion. */
async function deleteRunnerVmIfPresent(config, gcpToken, name) {
  for (const zone of config.runnerZones) {
    const res = await fetch(
      `https://compute.googleapis.com/compute/v1/projects/${config.projectId}/zones/${zone}/instances/${name}`,
      {
        method: 'DELETE',
        headers: { Authorization: `Bearer ${gcpToken}` },
      },
    );
    if (res.ok) return zone;
  }
  return null;
}

/** Verify a Pub/Sub push OIDC token via Google's tokeninfo endpoint. */
async function verifyPubSubOidcToken(authHeader, expectedEmail) {
  if (!expectedEmail || !authHeader || !authHeader.startsWith('Bearer ')) {
    return false;
  }
  const idToken = authHeader.slice('Bearer '.length).trim();
  const res = await fetch(
    `https://oauth2.googleapis.com/tokeninfo?id_token=${encodeURIComponent(idToken)}`,
  );
  if (!res.ok) return false;
  const info = await res.json();
  return info.email === expectedEmail && info.email_verified === 'true';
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
    budgetDisableThreshold: Number(env.BUDGET_DISABLE_THRESHOLD || 0.9),
    budgetInvokerSaEmail: env.BUDGET_INVOKER_SA_EMAIL || '',
  };
}

export function createServer(config = loadConfig()) {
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
        if (!selected) {
          res.writeHead(202).end('not a gcp runner label');
          return;
        }

        const name = instanceNameForJob(job.id);
        const gcpToken = await getGcpAccessToken();

        if (payload.action === 'queued') {
          const active = await countActiveRunners(config, gcpToken);
          if (active >= config.maxConcurrentRunners) {
            console.warn(`Concurrency cap reached (${active}/${config.maxConcurrentRunners}) for ${name}`);
            res.writeHead(429).end('concurrency cap reached');
            return;
          }
          const ghToken = await getGitHubInstallationToken(config);
          const jitConfig = await generateJitConfig(config, ghToken, name, selected.label);
          const result = await createRunnerVm(config, gcpToken, {
            name,
            label: selected.label,
            profile: selected.profile,
            workflowJob: job,
            jitConfig,
          });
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
          const deletedZone = await deleteRunnerVmIfPresent(config, gcpToken, name);
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ name, cleanedUpZone: deletedZone }));
          return;
        }

        res.writeHead(202).end('ignored action');
        return;
      }

      if (req.method === 'POST' && req.url === '/budget-alert') {
        const ok = await verifyPubSubOidcToken(
          req.headers.authorization,
          config.budgetInvokerSaEmail,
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
