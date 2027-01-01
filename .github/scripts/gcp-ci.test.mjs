/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import {
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import http from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { duplexPair } from 'node:stream';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import {
  BUDGET_GUARD_VARIABLES,
  CACHE_WRITE_WORKFLOW,
  CACHE_WRITE_WORKFLOW_PATH,
  JOB_GUARD_HOOK_PATH,
  RUNNER_PROFILES,
  RUNNER_WORK_FOLDER,
  authorizeWorkflowRun,
  buildInstanceDisks,
  buildJobGuardScript,
  buildStartupScript,
  cachePolicyForJob,
  fetchRead,
  countActiveForLabel,
  countBootingByLabel,
  createGitHubAppJwt,
  createServer,
  instanceNameForJob,
  isGlobalOrRegionQuotaError,
  isTrustedCacheWriterRun,
  prioritizeQueuedJobs,
  selectIdleOrphanCandidates,
  selectRunnerProfile,
  selectSafeCleanupTargets,
  verifyGitHubSignature,
  GOOGLE_CERTS_URL,
  REGISTRATION_SECRET_PREFIX,
  registrationSecretId,
  storeRegistration,
  takeRegistration,
  verifyInstanceIdentity,
} from '../gcp-ci/dispatcher/server.mjs';
import { triggersOf, workflowJobs } from './test-support/workflow-jobs.mjs';

/** Where the runner VMs of these tests ask for their registration. */
const REGISTRATION_URL = 'https://dispatcher.example.test/registration';

test('verifyGitHubSignature validates HMAC-SHA256 in constant time', () => {
  const secret = 'test-webhook-secret';
  const body = Buffer.from(JSON.stringify({ action: 'queued' }));
  const valid =
    'sha256=' + crypto.createHmac('sha256', secret).update(body).digest('hex');

  assert.equal(verifyGitHubSignature(body, valid, secret), true);
  assert.equal(
    verifyGitHubSignature(body, valid.slice(0, -1) + '0', secret),
    false,
  );
  assert.equal(verifyGitHubSignature(body, 'sha1=deadbeef', secret), false);
  assert.equal(verifyGitHubSignature(body, valid, ''), false);
  assert.equal(verifyGitHubSignature(body, undefined, secret), false);
});

test('selectRunnerProfile matches only allowlisted GCP runner labels', () => {
  assert.equal(selectRunnerProfile(['ubuntu-latest']), null);
  assert.equal(selectRunnerProfile(['self-hosted', 'unknown-label']), null);
  const heavy = selectRunnerProfile(['self-hosted', 'gcp-c3d-16']);
  assert.equal(heavy?.label, 'gcp-c3d-16');
  assert.equal(heavy?.profile.machineType, 'c3d-standard-16');
  assert.equal(heavy?.profile.spot, true);

  const bench = selectRunnerProfile(['gcp-c3d-8-ondemand']);
  assert.equal(bench?.profile.spot, false);

  const benchLssd = selectRunnerProfile(['gcp-c3d-8-lssd']);
  assert.equal(benchLssd?.profile.machineType, 'c3d-standard-8-lssd');
  assert.equal(benchLssd?.profile.spot, false);
  assert.equal(benchLssd?.profile.localSsdCount, 1);
  assert.deepEqual(benchLssd?.profile.fallbackMachineTypes, []);

  const benchLssd16 = selectRunnerProfile(['gcp-c3d-16-lssd']);
  assert.equal(benchLssd16?.profile.machineType, 'c3d-standard-16-lssd');
  assert.equal(benchLssd16?.profile.localSsdCount, 1);
  assert.deepEqual(benchLssd16?.profile.fallbackMachineTypes, []);
});

test('buildInstanceDisks and buildStartupScript configure Local NVMe SSD Docker data-root for lssd profiles', () => {
  const disks = buildInstanceDisks(
    { projectId: 'wow-ci', runnerImageFamily: 'wow-ci-runner' },
    'us-central1-a',
    RUNNER_PROFILES['gcp-c3d-8-lssd'],
  );
  assert.equal(disks.length, 2);
  assert.equal(disks[0].boot, true);
  assert.deepEqual(disks[1], {
    type: 'SCRATCH',
    boot: false,
    autoDelete: true,
    interface: 'NVME',
    initializeParams: {
      diskType: 'zones/us-central1-a/diskTypes/local-ssd',
    },
  });

  const standardDisks = buildInstanceDisks(
    { projectId: 'wow-ci', runnerImageFamily: 'wow-ci-runner' },
    'us-central1-a',
    RUNNER_PROFILES['gcp-c3d-16'],
  );
  assert.equal(standardDisks.length, 1);

  const lssdScript = buildStartupScript({
    registrationUrl: REGISTRATION_URL,
    internalCacheUrl: 'http://10.128.0.10:8080/cache/',
    cachePush: false,
    profile: RUNNER_PROFILES['gcp-c3d-8-lssd'],
  });
  assert.match(lssdScript, /google-local-nvme-ssd-0/);
  assert.match(lssdScript, /"data-root": "\/mnt\/disks\/nvme0\/docker"/);
  assert.match(lssdScript, /apt-daily\.timer/);
  assert.match(lssdScript, /docker-compose-v2/);

  const nonLssdScript = buildStartupScript({
    registrationUrl: REGISTRATION_URL,
    internalCacheUrl: 'http://10.128.0.10:8080/cache/',
    cachePush: false,
    profile: RUNNER_PROFILES['gcp-c3d-16'],
  });
  assert.doesNotMatch(nonLssdScript, /"data-root"/);
});

test('instanceNameForJob produces valid GCE instance names within 63 characters', () => {
  const name = instanceNameForJob(123456789012345);
  assert.match(name, /^wow-ci-job-123456789012345$/);
  assert.ok(name.length <= 63);
});

test('selectSafeCleanupTargets never deletes busy, missing, or non-runner VM names', () => {
  assert.deepEqual(
    selectSafeCleanupTargets('wow-ci-job-151394351334-9437d2', {
      runnerIsBusy: false,
    }),
    ['wow-ci-job-151394351334-9437d2'],
  );
  assert.deepEqual(
    selectSafeCleanupTargets('wow-ci-job-151394351334-9437d2', {
      runnerIsBusy: true,
    }),
    [],
  );
  assert.deepEqual(selectSafeCleanupTargets('', { runnerIsBusy: false }), []);
  assert.deepEqual(
    selectSafeCleanupTargets(undefined, { runnerIsBusy: false }),
    [],
  );
  assert.deepEqual(
    selectSafeCleanupTargets('wow-ci-cache', { runnerIsBusy: false }),
    [],
  );
});

test('cachePolicyForJob enforces authoritative run verification, read-only vs main-only cache writer, and blocks deploy workflows', () => {
  const allowedRepository = 'Ahoo-Wang/Wow';
  const urls = {
    allowedRepository,
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
  };
  const sameRepoRun = overrides => ({
    repository: { full_name: allowedRepository },
    head_repository: { full_name: allowedRepository },
    name: 'CI',
    path: '.github/workflows/ci.yml',
    head_branch: 'feat/x',
    event: 'pull_request',
    ...overrides,
  });

  // Same-repo CI PR or push gets read-only cache and no writer tag.
  assert.deepEqual(cachePolicyForJob(sameRepoRun(), urls), {
    tags: ['wow-ci-runner'],
    internalCacheUrl: urls.cacheReadUrl,
    push: false,
  });
  // Whatever name a run carries, ci.yml's path reads the cache, and a read workflow's name at another path does not.
  assert.deepEqual(
    cachePolicyForJob(sameRepoRun({ name: 'Renamed workflow' }), urls),
    cachePolicyForJob(sameRepoRun(), urls),
  );
  assert.equal(
    cachePolicyForJob(
      sameRepoRun({ name: 'CI', path: '.github/workflows/spoofed.yml' }),
      urls,
    ).internalCacheUrl,
    '',
  );

  // Trusted GCP Cache Warm push/schedule/workflow_dispatch on main gets writer tag and write URL.
  for (const event of ['push', 'schedule', 'workflow_dispatch']) {
    const trustedWarm = sameRepoRun({
      name: 'GCP Cache Warm',
      path: CACHE_WRITE_WORKFLOW_PATH,
      head_branch: 'main',
      event,
    });
    assert.equal(isTrustedCacheWriterRun(trustedWarm, allowedRepository), true);
    assert.deepEqual(cachePolicyForJob(trustedWarm, urls), {
      tags: ['wow-ci-runner', 'wow-ci-cache-writer'],
      internalCacheUrl: urls.cacheWriteUrl,
      push: true,
    });
  }

  // A pull_request event (even from the same repo on branch `main` with spoofed workflow name)
  // NEVER receives the writer tag or write URL (#9429).
  assert.deepEqual(
    cachePolicyForJob(
      sameRepoRun({
        name: 'GCP Cache Warm',
        path: CACHE_WRITE_WORKFLOW_PATH,
        head_branch: 'main',
        event: 'pull_request',
      }),
      urls,
    ),
    {
      tags: ['wow-ci-runner'],
      internalCacheUrl: urls.cacheReadUrl,
      push: false,
    },
  );

  // A workflow with a spoofed name at a different path NEVER receives the writer tag, nor the read
  // cache: a workflow reads the cache by its file, not its name.
  assert.deepEqual(
    cachePolicyForJob(
      sameRepoRun({
        name: 'GCP Cache Warm',
        path: '.github/workflows/spoofed.yml',
        head_branch: 'main',
        event: 'push',
      }),
      urls,
    ),
    {
      tags: ['wow-ci-runner'],
      internalCacheUrl: '',
      push: false,
    },
  );

  // An external fork run NEVER receives ANY cache URL or writer tag (#9429).
  const forkWarm = sameRepoRun({
    head_repository: { full_name: 'attacker/Wow' },
    name: 'GCP Cache Warm',
    path: CACHE_WRITE_WORKFLOW_PATH,
    head_branch: 'main',
    event: 'pull_request',
  });
  assert.equal(
    authorizeWorkflowRun(forkWarm, allowedRepository).allowed,
    false,
  );
  assert.deepEqual(cachePolicyForJob(forkWarm, urls), {
    tags: ['wow-ci-runner'],
    internalCacheUrl: '',
    push: false,
  });

  // GCP Cache Warm on a non-main branch NEVER gets writer tag or push.
  assert.deepEqual(
    cachePolicyForJob(
      sameRepoRun({
        name: 'GCP Cache Warm',
        path: CACHE_WRITE_WORKFLOW_PATH,
        head_branch: 'feature-branch',
        event: 'push',
      }),
      urls,
    ),
    {
      tags: ['wow-ci-runner'],
      internalCacheUrl: urls.cacheReadUrl,
      push: false,
    },
  );

  // noCache profiles never receive cache URLs or writer tags even for trusted cache-writer runs (#8472 / #9442).
  assert.deepEqual(
    cachePolicyForJob(
      sameRepoRun({
        name: 'GCP Cache Warm',
        path: CACHE_WRITE_WORKFLOW_PATH,
        event: 'push',
        head_branch: 'main',
      }),
      { ...urls, noCache: true },
    ),
    {
      tags: ['wow-ci-runner'],
      internalCacheUrl: '',
      push: false,
    },
  );

  // Deploy / Pages workflows NEVER get any cache URL (#8472).
  for (const workflowName of [
    'Documentation Build and Deploy',
    'Package Deploy',
    'Image Deploy',
    'Chart Deploy',
  ]) {
    assert.deepEqual(
      cachePolicyForJob(
        sameRepoRun({
          name: workflowName,
          path: '.github/workflows/deploy.yml',
          head_branch: 'main',
          event: 'push',
        }),
        urls,
      ),
      {
        tags: ['wow-ci-runner'],
        internalCacheUrl: '',
        push: false,
      },
      workflowName,
    );
  }
});

test('buildStartupScript ensures clean ~/.gradle, detects runner root, skips redundant docker restarts, and exports parallelism bounds', () => {
  assert.equal(RUNNER_WORK_FOLDER, 'work');
  assert.doesNotMatch(RUNNER_WORK_FOLDER, /^\//);
  assert.doesNotMatch(RUNNER_WORK_FOLDER, /\.\./);

  const withCache = buildStartupScript({
    registrationUrl: REGISTRATION_URL,
    internalCacheUrl: 'http://10.128.0.10:8080/cache/',
    cachePush: false,
    profile: RUNNER_PROFILES['gcp-c3d-16'],
  });
  const withCacheSyntax = spawnSync('bash', ['-n'], {
    input: withCache,
    encoding: 'utf8',
  });
  assert.equal(
    withCacheSyntax.status,
    0,
    `bash -n failed for startup script: ${withCacheSyntax.stderr}`,
  );
  assert.match(withCache, /if \[ -x "\$RUNNER_HOME\/run\.sh" \]; then/);
  assert.match(withCache, /RUNNER_DIR="\$RUNNER_HOME"/);
  assert.match(withCache, /RUNNER_DIR="\$RUNNER_HOME\/actions-runner"/);
  assert.match(withCache, /RUNNER_TOOL_CACHE=\/opt\/hostedtoolcache/);
  assert.match(withCache, /WOW_TEST_MAX_PARALLEL_FORKS=4/);
  assert.match(withCache, /WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=8/);
  assert.match(withCache, /WOW_INTEGRATION_TEST_MAX_PARALLEL_FORKS=3/);
  assert.match(withCache, /"default-ulimits"/);
  assert.match(withCache, /"Hard": 65536/);
  assert.match(
    withCache,
    /if ! cmp -s "\$DOCKER_CFG_TMP" \/etc\/docker\/daemon\.json; then/,
  );
  assert.match(withCache, /elif ! systemctl is-active --quiet docker; then/);
  assert.match(
    withCache,
    /rm -rf \/usr\/lib\/jvm\/jdk-\* \/usr\/lib\/jvm\/temurin-\*/,
  );
  assert.match(
    withCache,
    /WOW_GRADLE_CACHE_INTERNAL_URL=http:\/\/10\.128\.0\.10:8080\/cache\//,
  );
  assert.doesNotMatch(withCache, /WOW_GRADLE_CACHE_PUSH=true/);
  // ~/.gradle must always be absent before ./run.sh starts so gradle/actions/setup-gradle
  // never skips GitHub Actions cache restoration ("Gradle User Home already exists").
  assert.match(withCache, /rm -rf "\$RUNNER_HOME\/\.gradle"/);

  const withoutCache = buildStartupScript({
    registrationUrl: REGISTRATION_URL,
    internalCacheUrl: '',
    cachePush: false,
    profile: RUNNER_PROFILES['gcp-c3d-16'],
  });
  assert.match(withoutCache, /rm -rf "\$RUNNER_HOME\/\.gradle"/);
  assert.doesNotMatch(withoutCache, /WOW_GRADLE_CACHE_/);

  // Baked golden-image /etc/docker/daemon.json must match the non-LSSD startup script verbatim
  // so non-LSSD boots skip `systemctl restart docker` via `cmp -s`.
  const buildImage = readFileSync(
    join(ROOT, '.github/gcp-ci/golden-image/build-image.sh'),
    'utf8',
  );
  const imageDaemonJson = buildImage.match(
    /cat <<'DOCKERCFG' > \/etc\/docker\/daemon\.json\n([\s\S]*?)\nDOCKERCFG/,
  )?.[1];
  const startupDaemonJson = withCache.match(
    /cat <<'DOCKERCFG' > "\$DOCKER_CFG_TMP"\n([\s\S]*?)\nDOCKERCFG/,
  )?.[1];
  assert.ok(imageDaemonJson, 'expected daemon.json heredoc in build-image.sh');
  assert.ok(
    startupDaemonJson,
    'expected daemon.json heredoc in buildStartupScript',
  );
  assert.equal(
    startupDaemonJson,
    imageDaemonJson,
    'non-LSSD daemon.json in buildStartupScript must match build-image.sh verbatim to skip redundant Docker restarts',
  );
});

test('createGitHubAppJwt signs valid RS256 JWT structure', () => {
  const { privateKey, publicKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const jwt = createGitHubAppJwt(
    '99999',
    privateKey.export({ type: 'pkcs1', format: 'pem' }),
    1700000000,
  );
  const [headerB64, payloadB64, sigB64] = jwt.split('.');
  const payload = JSON.parse(
    Buffer.from(payloadB64, 'base64url').toString('utf8'),
  );
  assert.equal(payload.iss, '99999');
  assert.equal(payload.iat, 1699999940);
  assert.equal(payload.exp, 1700000540);
  const verified = crypto.verify(
    'RSA-SHA256',
    Buffer.from(`${headerB64}.${payloadB64}`),
    publicKey,
    Buffer.from(sigB64, 'base64url'),
  );
  assert.equal(verified, true);
});

test('CI workflows opt in to GCP runners only via repository variables and isolate external forks', () => {
  const ci = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const scope = workflowJobs('ci.yml').scope;
  assert.match(
    scope.body,
    /heavy-runner:\s*\$\{\{ steps\.runner\.outputs\.heavy \}\}/,
  );
  assert.match(
    scope.body,
    /medium-runner:\s*\$\{\{ steps\.runner\.outputs\.medium \}\}/,
  );
  assert.match(
    scope.body,
    /HEAVY_RUNNER:\s*\$\{\{ vars\.WOW_GCP_RUNNER_HEAVY \}\}/,
  );
  assert.match(
    scope.body,
    /MEDIUM_RUNNER:\s*\$\{\{ vars\.WOW_GCP_RUNNER_MEDIUM \}\}/,
  );
  assert.match(
    scope.body,
    /PR_HEAD_REPO:\s*\$\{\{ github\.event\.pull_request\.head\.repo\.full_name \}\}/,
  );
  assert.match(scope.body, /heavy="ubuntu-latest"/);
  assert.match(scope.body, /medium="ubuntu-latest"/);

  // Every variable guarded by the budget circuit breaker is referenced in workflows.
  const allWorkflowText = [
    ci,
    readFileSync(join(ROOT, '.github/workflows/bench.yml'), 'utf8'),
    readFileSync(join(ROOT, '.github/workflows/ga-e2e.yml'), 'utf8'),
    readFileSync(
      join(ROOT, '.github/workflows/documentation-deploy.yml'),
      'utf8',
    ),
    readFileSync(join(ROOT, '.github/workflows/gcp-cache-warm.yml'), 'utf8'),
  ].join('\n');
  for (const name of BUDGET_GUARD_VARIABLES) {
    assert.ok(
      allWorkflowText.includes(`vars.${name}`),
      `budget-guarded variable ${name} is unused in workflows`,
    );
  }

  // documentation-deploy.yml is a cold deploy workflow (#8472): it must use the dedicated
  // cache-free runner label so it never shares a pool with cache-enabled CI VMs (#9442).
  const dokka = workflowJobs('documentation-deploy.yml').dokka;
  assert.match(
    dokka.body,
    /runs-on:\s*\$\{\{\s*vars\.WOW_GCP_RUNNER_HEAVY != '' && 'gcp-c3d-16-nocache' \|\| 'ubuntu-latest'\s*\}\}/,
  );
  assert.equal(RUNNER_PROFILES['gcp-c3d-16-nocache'].noCache, true);

  // The cache writer is known by its file and its name both: the name the dispatcher checks is the file's.
  assert.match(
    readFileSync(join(ROOT, CACHE_WRITE_WORKFLOW_PATH), 'utf8'),
    new RegExp(`^name: ${CACHE_WRITE_WORKFLOW}$`, 'm'),
  );
  // gcp-cache-warm.yml never runs on pull_request, holds no secrets, disables Actions cache.
  assert.ok(!triggersOf('gcp-cache-warm.yml').includes('pull_request'));
  const warm = workflowJobs('gcp-cache-warm.yml').warm;
  assert.match(warm.body, /github\.ref == 'refs\/heads\/main'/);
  assert.match(warm.body, /vars\.WOW_GCP_CACHE_WARM_ENABLED == 'true'/);
  assert.match(warm.body, /cache-disabled:\s*true/);
  assert.doesNotMatch(warm.body, /secrets\./);

  // settings.gradle.kts prefers VPC-internal cache URL over public URL.
  const settings = readFileSync(join(ROOT, 'settings.gradle.kts'), 'utf8');
  assert.ok(
    settings.indexOf('WOW_GRADLE_CACHE_INTERNAL_URL') <
      settings.indexOf('WOW_GRADLE_CACHE_URL'),
    'settings.gradle.kts should check WOW_GRADLE_CACHE_INTERNAL_URL before WOW_GRADLE_CACHE_URL',
  );
});

test('dispatcher server verifies workflow_run via GitHub API and blocks fork PRs and spoofed cache writers (#9429)', async () => {
  const { privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const secret = 'test-webhook-secret';
  const config = {
    port: 0,
    projectId: 'probe-project',
    runnerZones: ['us-central1-a'],
    subnetwork: 'probe-subnetwork',
    runnerSaEmail: 'runner@probe-project.iam.gserviceaccount.com',
    registrationUrl: REGISTRATION_URL,
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubWebhookSecret: secret,
    githubAppId: '1',
    githubAppInstallationId: '2',
    githubAppPrivateKey: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    maxConcurrentRunners: 12,
    budgetDisableThreshold: 0.9,
    budgetInvokerSaEmail: '',
  };

  const runsById = new Map();
  let jitCalls = [];
  let vmCalls = [];
  let runApiCalls = [];
  const realFetch = globalThis.fetch;

  globalThis.fetch = async (url, init = {}) => {
    // The runner registrations the dispatcher stores, reads and deletes.
    if (String(url).startsWith('https://secretmanager.googleapis.com/'))
      return new Response('{}', { status: 200 });
    const target = String(url);
    const json = (body, status = 200) =>
      new Response(JSON.stringify(body), {
        status,
        headers: { 'Content-Type': 'application/json' },
      });
    if (target.startsWith('http://metadata.google.internal')) {
      return json({ access_token: 'gcp-token', expires_in: 3600 });
    }
    if (target.includes('/access_tokens')) {
      return json({ token: 'gh-token' });
    }
    const runMatch = /\/actions\/runs\/(\d+)$/.exec(target);
    if (runMatch) {
      runApiCalls.push(Number(runMatch[1]));
      const run = runsById.get(Number(runMatch[1]));
      return run ? json(run) : json({ message: 'Not Found' }, 404);
    }
    if (/\/instances\?/.test(target)) {
      return json({ items: [] });
    }
    if (target.includes('/generate-jitconfig')) {
      jitCalls.push(JSON.parse(init.body));
      return json({ encoded_jit_config: 'JIT-CONFIG' });
    }
    if (/\/operations\/[^/]+\/wait$/.test(target)) {
      return json({ status: 'DONE' });
    }
    if (target.includes('/instances')) {
      vmCalls.push(JSON.parse(init.body));
      return json({ name: 'op-1', status: 'RUNNING' });
    }
    return json({}, 404);
  };

  const server = createServer(config);
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();

  async function postQueued(workflowJob) {
    jitCalls = [];
    vmCalls = [];
    runApiCalls = [];
    const body = JSON.stringify({
      action: 'queued',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      workflow_job: workflowJob,
    });
    const signature =
      'sha256=' +
      crypto.createHmac('sha256', secret).update(body).digest('hex');
    const res = await realFetch(`http://127.0.0.1:${port}/webhook`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        'x-github-event': 'workflow_job',
        'x-hub-signature-256': signature,
      },
      body,
    });
    return { status: res.status, text: await res.text() };
  }

  try {
    // 1. Fork PR spoofing "GCP Cache Warm" on branch "main": launches NO VM and NO JIT runner.
    runsById.set(50001, {
      id: 50001,
      name: 'GCP Cache Warm',
      path: CACHE_WRITE_WORKFLOW_PATH,
      event: 'pull_request',
      head_branch: 'main',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      head_repository: { full_name: 'attacker/Wow' },
    });
    for (const label of ['gcp-c3d-16', 'gcp-c3d-16-cache-writer']) {
      const r = await postQueued({
        id: 999001,
        run_id: 50001,
        workflow_name: 'GCP Cache Warm',
        head_branch: 'main',
        labels: [label],
      });
      assert.equal(r.status, 202);
      assert.deepEqual(runApiCalls, [50001]);
      assert.equal(jitCalls.length, 0);
      assert.equal(vmCalls.length, 0);
    }

    // 2. Fork PR requesting CI on a feature branch: launches NO VM and NO JIT runner.
    runsById.set(50002, {
      id: 50002,
      name: 'CI',
      path: '.github/workflows/ci.yml',
      event: 'pull_request',
      head_branch: 'feature',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      head_repository: { full_name: 'attacker/Wow' },
    });
    const forkCi = await postQueued({
      id: 999002,
      run_id: 50002,
      workflow_name: 'CI',
      head_branch: 'feature',
      labels: ['gcp-c3d-16'],
    });
    assert.equal(forkCi.status, 202);
    assert.equal(jitCalls.length, 0);
    assert.equal(vmCalls.length, 0);

    // 3. Same-repo pull_request requesting cache-writer label is rejected.
    runsById.set(50003, {
      id: 50003,
      name: 'GCP Cache Warm',
      path: CACHE_WRITE_WORKFLOW_PATH,
      event: 'pull_request',
      head_branch: 'main',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      head_repository: { full_name: 'Ahoo-Wang/Wow' },
    });
    const prWriter = await postQueued({
      id: 999003,
      run_id: 50003,
      workflow_name: 'GCP Cache Warm',
      head_branch: 'main',
      labels: ['gcp-c3d-16-cache-writer'],
    });
    assert.equal(prWriter.status, 202);
    assert.equal(jitCalls.length, 0);
    assert.equal(vmCalls.length, 0);

    // 4. Unverifiable run (404 from GitHub Runs API) fails closed.
    const missing = await postQueued({
      id: 999004,
      run_id: 999999,
      workflow_name: 'CI',
      head_branch: 'main',
      labels: ['gcp-c3d-16'],
    });
    assert.equal(missing.status, 202);
    assert.equal(jitCalls.length, 0);
    assert.equal(vmCalls.length, 0);

    // 5. Legitimate push to main on .github/workflows/gcp-cache-warm.yml gets writer tag & write URL.
    runsById.set(50005, {
      id: 50005,
      name: 'GCP Cache Warm',
      path: CACHE_WRITE_WORKFLOW_PATH,
      event: 'push',
      head_branch: 'main',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      head_repository: { full_name: 'Ahoo-Wang/Wow' },
    });
    const warm = await postQueued({
      id: 999005,
      run_id: 50005,
      workflow_name: 'GCP Cache Warm',
      head_branch: 'main',
      labels: ['gcp-c3d-16-cache-writer'],
    });
    assert.equal(warm.status, 200);
    assert.equal(jitCalls.length, 1);
    assert.deepEqual(jitCalls[0].labels, ['gcp-c3d-16-cache-writer']);
    assert.equal(jitCalls[0].work_folder, RUNNER_WORK_FOLDER);
    assert.equal(vmCalls.length, 1);
    assert.deepEqual(vmCalls[0].tags.items, [
      'wow-ci-runner',
      'wow-ci-cache-writer',
    ]);
    const startup = vmCalls[0].metadata.items[0].value;
    assert.match(
      startup,
      new RegExp(
        `ACTIONS_RUNNER_HOOK_JOB_STARTED=${JOB_GUARD_HOOK_PATH.replace(/\//g, '\\/')}`,
      ),
    );
    assert.match(
      startup,
      /EXPECTED_WORKFLOW_PATH="\.github\/workflows\/gcp-cache-warm\.yml"/,
    );
    assert.match(startup, /CACHE_PUSH="true"/);
    assert.match(
      startup,
      /WOW_GRADLE_CACHE_INTERNAL_URL=http:\/\/10\.128\.0\.10:8081\/cache\//,
    );
    assert.match(startup, /WOW_GRADLE_CACHE_PUSH=true/);

    // 6. A completed foreign job (`runs-on: [self-hosted, Linux, X64]`) aborted on one of our
    // wow-ci-job-* VMs still triggers VM cleanup and queued-job draining (#9442).
    const completedBody = JSON.stringify({
      action: 'completed',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      workflow_job: {
        id: 888001,
        run_id: 50002,
        labels: ['self-hosted', 'Linux', 'X64'],
        runner_name: 'wow-ci-job-999005',
      },
    });
    const completedSig =
      'sha256=' +
      crypto.createHmac('sha256', secret).update(completedBody).digest('hex');
    const completedRes = await realFetch(`http://127.0.0.1:${port}/webhook`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        'x-github-event': 'workflow_job',
        'x-hub-signature-256': completedSig,
      },
      body: completedBody,
    });
    assert.equal(completedRes.status, 200);
  } finally {
    globalThis.fetch = realFetch;
    await new Promise(resolve => server.close(resolve));
  }
});

test('pre-job guard hook enforces run/fork/workflow authorization on the VM before any step runs (#9442)', () => {
  const dir = mkdtempSync(join(tmpdir(), 'wow-job-guard-'));
  try {
    const forkEventPath = join(dir, 'fork-pr.json');
    const sameRepoEventPath = join(dir, 'same-repo-pr.json');
    writeFileSync(
      forkEventPath,
      JSON.stringify({
        pull_request: { head: { repo: { full_name: 'attacker/Wow' } } },
      }),
    );
    writeFileSync(
      sameRepoEventPath,
      JSON.stringify({
        pull_request: { head: { repo: { full_name: 'Ahoo-Wang/Wow' } } },
      }),
    );

    const runGuard = (scriptText, env) => {
      const scriptPath = join(dir, 'guard.sh');
      writeFileSync(scriptPath, scriptText, { mode: 0o755 });
      return spawnSync('bash', [scriptPath], {
        env: { PATH: process.env.PATH, ...env },
        encoding: 'utf8',
      });
    };

    const writerGuard = buildJobGuardScript({
      allowedRepository: 'Ahoo-Wang/Wow',
      expectedWorkflowPath: '.github/workflows/gcp-cache-warm.yml',
      cachePush: true,
      hasCacheRead: true,
    });

    // Authorized main GCP Cache Warm push passes (including a newer main run after
    // concurrency cancels the run that originally booted the VM).
    assert.equal(
      runGuard(writerGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '60004',
        GITHUB_EVENT_NAME: 'push',
        GITHUB_REF: 'refs/heads/main',
        GITHUB_WORKFLOW: 'GCP Cache Warm',
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/gcp-cache-warm.yml@refs/heads/main',
      }).status,
      0,
    );

    // Fork PR claiming the cache-writer VM is aborted before any step runs.
    assert.notEqual(
      runGuard(writerGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '60001',
        GITHUB_EVENT_NAME: 'pull_request',
        GITHUB_EVENT_PATH: forkEventPath,
        GITHUB_REF: 'refs/pull/9999/merge',
        GITHUB_WORKFLOW: 'GCP Cache Warm',
        GITHUB_WORKFLOW_REF:
          'attacker/Wow/.github/workflows/gcp-cache-warm.yml@refs/heads/main',
      }).status,
      0,
    );

    // Same-repo PR claiming the cache-writer VM is aborted.
    assert.notEqual(
      runGuard(writerGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '60003',
        GITHUB_EVENT_NAME: 'pull_request',
        GITHUB_EVENT_PATH: sameRepoEventPath,
        GITHUB_REF: 'refs/heads/main',
        GITHUB_WORKFLOW: 'GCP Cache Warm',
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/gcp-cache-warm.yml@refs/heads/main',
      }).status,
      0,
    );

    // Non-main branch or different workflow claiming the cache-writer VM is aborted.
    assert.notEqual(
      runGuard(writerGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '60005',
        GITHUB_EVENT_NAME: 'push',
        GITHUB_REF: 'refs/heads/feature',
        GITHUB_WORKFLOW: 'GCP Cache Warm',
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/gcp-cache-warm.yml@refs/heads/feature',
      }).status,
      0,
    );
    assert.notEqual(
      runGuard(writerGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '60006',
        GITHUB_EVENT_NAME: 'push',
        GITHUB_REF: 'refs/heads/main',
        GITHUB_WORKFLOW: 'CI',
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/ci.yml@refs/heads/main',
      }).status,
      0,
    );

    const ciGuard = buildJobGuardScript({
      allowedRepository: 'Ahoo-Wang/Wow',
      expectedWorkflowPath: '.github/workflows/ci.yml',
      cachePush: false,
      hasCacheRead: true,
    });

    // Same-repo CI PR (including sibling runs sharing the read-only pool) passes.
    assert.equal(
      runGuard(ciGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '70002',
        GITHUB_EVENT_NAME: 'pull_request',
        GITHUB_EVENT_PATH: sameRepoEventPath,
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/ci.yml@refs/pull/1/merge',
      }).status,
      0,
    );

    // Fork PR claiming a regular CI VM via `runs-on: self-hosted` or `gcp-c3d-16` is aborted.
    assert.notEqual(
      runGuard(ciGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '70003',
        GITHUB_EVENT_NAME: 'pull_request',
        GITHUB_EVENT_PATH: forkEventPath,
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/ci.yml@refs/pull/1/merge',
      }).status,
      0,
    );

    // pull_request_target is always rejected on GCP VMs.
    assert.notEqual(
      runGuard(ciGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '70004',
        GITHUB_EVENT_NAME: 'pull_request_target',
        GITHUB_EVENT_PATH: sameRepoEventPath,
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/ci.yml@refs/pull/1/merge',
      }).status,
      0,
    );

    // Deploy workflows can never run on a cache-enabled CI VM (#8472).
    assert.notEqual(
      runGuard(ciGuard, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '70005',
        GITHUB_EVENT_NAME: 'push',
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/docs-deploy.yml@refs/heads/main',
      }).status,
      0,
    );

    // The guard reads the workflow file, which no workflow name or run-name changes.
    const ciGuardNoCache = buildJobGuardScript({
      allowedRepository: 'Ahoo-Wang/Wow',
      expectedWorkflowPath: '.github/workflows/ci.yml',
      cachePush: false,
      hasCacheRead: false,
    });
    const dispatch = ref =>
      runGuard(ciGuardNoCache, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_RUN_ID: '70006',
        GITHUB_EVENT_NAME: 'workflow_dispatch',
        GITHUB_WORKFLOW: 'CI',
        GITHUB_WORKFLOW_REF: ref,
      }).status;
    assert.equal(
      dispatch('Ahoo-Wang/Wow/.github/workflows/ci.yml@refs/heads/main'),
      0,
    );
    // Another workflow file, the same path in another repository, or no ref at all is refused.
    assert.notEqual(
      dispatch(
        'Ahoo-Wang/Wow/.github/workflows/docs-deploy.yml@refs/heads/main',
      ),
      0,
    );
    assert.notEqual(
      dispatch('attacker/Wow/.github/workflows/ci.yml@refs/heads/main'),
      0,
    );
    assert.notEqual(dispatch(''), 0);
    // A workflow file whose name holds '@' is its own file, not ci.yml.
    assert.notEqual(
      dispatch('Ahoo-Wang/Wow/.github/workflows/ci.yml@evil.yml@refs/heads/x'),
      0,
    );
    // A VM bound to no workflow file (a path the dispatcher did not get) runs nothing.
    const unbound = buildJobGuardScript({
      allowedRepository: 'Ahoo-Wang/Wow',
      expectedWorkflowPath: 'CI"; touch /tmp/x; "',
      cachePush: false,
      hasCacheRead: false,
    });
    assert.ok(!unbound.includes('touch /tmp/x'));
    assert.notEqual(
      runGuard(unbound, {
        GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
        GITHUB_EVENT_NAME: 'push',
        GITHUB_WORKFLOW_REF:
          'Ahoo-Wang/Wow/.github/workflows/ci.yml@refs/heads/main',
      }).status,
      0,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('cache-node.tf startup script handles bcrypt hashes ($2a$/$2b$) safely under set -euo pipefail (#9443)', () => {
  const tf = readFileSync(
    join(ROOT, '.github/gcp-ci/terraform/cache-node.tf'),
    'utf8',
  );
  const match = /startup-script = <<-EOF\n([\s\S]*?)\n {4}EOF/.exec(tf);
  assert.ok(match, 'cache-node.tf should define startup-script heredoc');
  const scriptLines = match[1]
    .split('\n')
    .map(line => (line.startsWith('      ') ? line.slice(6) : line));
  const start = scriptLines.findIndex(l =>
    l.startsWith('mkdir -p /etc/wow-cache'),
  );
  const end = scriptLines.findIndex(l => l.startsWith('docker rm -f'));
  assert.ok(start >= 0 && end > start);

  // Render the Terraform %{ if ... } template directives for each configuration.
  const renderBlock = ({ domain, enableHttps, user, bcrypt }) => {
    const out = [];
    const stack = [true];
    for (const raw of scriptLines.slice(start, end)) {
      const trimmed = raw.trim();
      if (trimmed.startsWith('%{ if var.cache_domain')) {
        stack.push(stack.at(-1) && Boolean(domain && enableHttps));
        continue;
      }
      if (trimmed.startsWith('%{ if var.cache_basic_auth_bcrypt')) {
        stack.push(stack.at(-1) && Boolean(bcrypt));
        continue;
      }
      if (trimmed.startsWith('%{ else')) {
        const parent = stack.at(-2);
        stack[stack.length - 1] = parent && !stack.at(-1);
        continue;
      }
      if (trimmed.startsWith('%{ endif')) {
        stack.pop();
        continue;
      }
      if (!stack.at(-1)) continue;
      out.push(
        raw
          .replaceAll('${var.cache_domain}', domain)
          .replaceAll('${var.cache_basic_auth_user}', user)
          .replaceAll('${var.cache_basic_auth_bcrypt}', bcrypt),
      );
    }
    return `#!/usr/bin/env bash\nset -euo pipefail\n${out.join('\n')}\n`;
  };

  const bcryptHash =
    '$2a$14$Zkx19XLiW6VYouLHR5NmfOFU0z2GTNmpkT/5qqR7hx4IjWJPDhjvG';
  for (const scenario of [
    {
      name: 'bcrypt_hash',
      domain: 'cache.example.com',
      enableHttps: true,
      user: 'wow-ci',
      bcrypt: bcryptHash,
      expectBasicAuth: true,
    },
    {
      name: 'empty_bcrypt',
      domain: 'cache.example.com',
      enableHttps: true,
      user: 'wow-ci',
      bcrypt: '',
      expectBasicAuth: false,
    },
    {
      name: 'https_disabled',
      domain: '',
      enableHttps: false,
      user: 'wow-ci',
      bcrypt: bcryptHash,
      expectBasicAuth: false,
    },
  ]) {
    const dir = mkdtempSync(join(tmpdir(), `wow-cache-node-${scenario.name}-`));
    try {
      const rendered = renderBlock(scenario).replaceAll('/etc/wow-cache', dir);
      const scriptPath = join(dir, 'startup.sh');
      writeFileSync(scriptPath, rendered, { mode: 0o755 });
      const res = spawnSync('bash', [scriptPath], { encoding: 'utf8' });
      assert.equal(res.status, 0, `${scenario.name} failed: ${res.stderr}`);
      const caddyfile = readFileSync(join(dir, 'Caddyfile'), 'utf8');
      const opens = (caddyfile.match(/\{/g) || []).length;
      const closes = (caddyfile.match(/\}/g) || []).length;
      assert.equal(opens, closes, `${scenario.name}: unbalanced Caddyfile`);
      if (scenario.expectBasicAuth) {
        assert.ok(
          caddyfile.includes(`wow-ci ${bcryptHash}`),
          'bcrypt hash must be preserved verbatim without bash $2 expansion',
        );
      } else {
        assert.ok(!caddyfile.includes('basic_auth'));
      }
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  }
});

test('prioritizeQueuedJobs places cache-writer first, drains oldest run completely (Run-Completion-First), and schedules heaviest jobs first within a run', () => {
  const ordered = prioritizeQueuedJobs([
    {
      job: { id: 30, run_id: 2, created_at: '2026-12-14T07:20:00Z' },
      run: { id: 2, created_at: '2026-12-14T07:20:00Z' },
      selected: { label: 'gcp-c3d-16', profile: RUNNER_PROFILES['gcp-c3d-16'] },
    },
    {
      job: { id: 10, run_id: 1, created_at: '2026-12-14T07:10:00Z' },
      run: { id: 1, created_at: '2026-12-14T07:10:00Z' },
      selected: { label: 'gcp-c3d-8', profile: RUNNER_PROFILES['gcp-c3d-8'] },
    },
    {
      job: { id: 20, run_id: 3, created_at: '2026-12-14T07:25:00Z' },
      run: { id: 3, created_at: '2026-12-14T07:25:00Z' },
      selected: {
        label: 'gcp-c3d-16-cache-writer',
        profile: RUNNER_PROFILES['gcp-c3d-16-cache-writer'],
      },
    },
    {
      job: { id: 15, run_id: 1, created_at: '2026-12-14T07:10:05Z' },
      run: { id: 1, created_at: '2026-12-14T07:10:00Z' },
      selected: { label: 'gcp-c3d-16', profile: RUNNER_PROFILES['gcp-c3d-16'] },
    },
  ]);
  // Cache-writer (20) first; then run 1 with 16-vCPU (15) before 8-vCPU (10); then run 2 (30).
  assert.deepEqual(
    ordered.map(entry => entry.job.id),
    [20, 15, 10, 30],
  );
});

test('POST /reconcile requires an OIDC token of its invoker for its own URL, and sweeps/drains on authorized calls', async () => {
  const { privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const realFetch = globalThis.fetch;
  let sweptTerminated = false;
  const queriedRunStatuses = [];
  // The default audience of the scheduler's token: the URL it calls, as the request reaches the service.
  let audience = '';

  globalThis.fetch = async (url, opts = {}) => {
    // The runner registrations the dispatcher stores, reads and deletes.
    if (String(url).startsWith('https://secretmanager.googleapis.com/'))
      return new Response('{}', { status: 200 });
    const u = String(url);
    if (u.includes('oauth2.googleapis.com/tokeninfo')) {
      if (u.includes('good-token') || u.includes('other-audience-token')) {
        return new Response(
          JSON.stringify({
            aud: u.includes('good-token')
              ? audience
              : 'https://elsewhere.example.test/reconcile',
            email: 'wow-ci-reconcile-sa@wow-ci.iam.gserviceaccount.com',
            email_verified: 'true',
          }),
          { status: 200 },
        );
      }
      return new Response('{}', { status: 400 });
    }
    if (u.includes('metadata.google.internal')) {
      return new Response(JSON.stringify({ access_token: 'gcp-tok' }), {
        status: 200,
      });
    }
    if (u.includes('/access_tokens')) {
      return new Response(JSON.stringify({ token: 'gh-tok' }), { status: 201 });
    }
    if (u.includes('TERMINATED')) {
      sweptTerminated = true;
      return new Response(JSON.stringify({ items: [] }), { status: 200 });
    }
    if (
      u.includes('compute.googleapis.com') &&
      (opts.method ?? 'GET') === 'GET'
    ) {
      return new Response(JSON.stringify({ items: [] }), { status: 200 });
    }
    if (u.includes('/actions/runs')) {
      const status = new URL(u).searchParams.get('status');
      if (status) queriedRunStatuses.push(status);
      return new Response(JSON.stringify({ workflow_runs: [] }), {
        status: 200,
      });
    }
    return new Response('{}', { status: 200 });
  };

  const server = createServer({
    projectId: 'wow-ci',
    region: 'us-central1',
    runnerZones: ['us-central1-a'],
    subnetwork: 'projects/wow-ci/regions/us-central1/subnetworks/wow-ci-subnet',
    runnerSaEmail: 'wow-ci-runner-sa@wow-ci.iam.gserviceaccount.com',
    registrationUrl: REGISTRATION_URL,
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubAppId: '12345',
    githubAppInstallationId: '67890',
    githubAppPrivateKey: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    githubWebhookSecret: 'secret',
    budgetInvokerSaEmail: '',
    reconcileInvokerSaEmail:
      'wow-ci-reconcile-sa@wow-ci.iam.gserviceaccount.com',
    budgetDisableThreshold: 0.9,
    maxConcurrentRunners: 15,
  });

  try {
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address();
    audience = `https://127.0.0.1:${port}/reconcile`;

    const unauth = await realFetch(`http://127.0.0.1:${port}/reconcile`, {
      method: 'POST',
    });
    assert.equal(unauth.status, 401);

    // A token the invoker's account signed for another audience is refused.
    const elsewhere = await realFetch(`http://127.0.0.1:${port}/reconcile`, {
      method: 'POST',
      headers: { authorization: 'Bearer other-audience-token' },
    });
    assert.equal(elsewhere.status, 401);

    const ok = await realFetch(`http://127.0.0.1:${port}/reconcile`, {
      method: 'POST',
      headers: { authorization: 'Bearer good-token' },
    });
    assert.equal(ok.status, 200);
    assert.deepEqual(await ok.json(), {
      reconciled: true,
      reaped: 0,
      drained: 0,
    });
    assert.equal(sweptTerminated, true);
    assert.deepEqual(queriedRunStatuses, ['in_progress', 'queued', 'pending']);
  } finally {
    globalThis.fetch = realFetch;
    await new Promise(resolve => server.close(resolve));
  }
});

test('serialized profiles enforce maxActive=1 and selectIdleOrphanCandidates picks only aged RUNNING VMs', () => {
  assert.equal(RUNNER_PROFILES['gcp-c3d-16-cache-writer'].maxActive, 1);
  assert.equal(RUNNER_PROFILES['gcp-c3d-16-nocache'].maxActive, 1);

  const active = new Map([
    [
      'wow-ci-job-1',
      {
        name: 'wow-ci-job-1',
        label: 'gcp-c3d-16-cache-writer',
        status: 'RUNNING',
        createdAtMs: 1_000_000,
      },
    ],
    [
      'wow-ci-job-2',
      {
        name: 'wow-ci-job-2',
        label: 'gcp-c3d-16',
        status: 'RUNNING',
        createdAtMs: 1_250_000,
      },
    ],
    [
      'wow-ci-job-3',
      {
        name: 'wow-ci-job-3',
        label: 'gcp-c3d-16',
        status: 'STAGING',
        createdAtMs: 900_000,
      },
    ],
  ]);
  const pending = new Map([
    ['wow-ci-job-1', 'gcp-c3d-16-cache-writer'],
    ['wow-ci-job-4', 'gcp-c3d-16-cache-writer'],
  ]);
  assert.equal(
    countActiveForLabel(active, pending, 'gcp-c3d-16-cache-writer'),
    2,
  );
  const candidates = selectIdleOrphanCandidates(active, {
    nowMs: 1_350_000,
    minAgeMs: 300_000,
  });
  assert.deepEqual(
    candidates.map(c => c.name),
    ['wow-ci-job-1'],
  );
  // A VM currently assigned to an in_progress GitHub job is never an orphan candidate.
  assert.deepEqual(
    selectIdleOrphanCandidates(active, {
      nowMs: 1_350_000,
      minAgeMs: 300_000,
      inProgressRunnerNames: new Set(['wow-ci-job-1']),
    }),
    [],
  );

  // countBootingByLabel must ignore STOPPING/TERMINATED VMs and busy runners so draining never stalls.
  const activeWithStopping = new Map([
    ...active.entries(),
    [
      'wow-ci-job-stopping',
      {
        name: 'wow-ci-job-stopping',
        label: 'gcp-c3d-16',
        status: 'STOPPING',
        createdAtMs: 1_000_000,
      },
    ],
  ]);
  const booting = countBootingByLabel(
    activeWithStopping,
    new Map([['wow-ci-job-pending', 'gcp-c3d-16']]),
    new Set(['wow-ci-job-2']),
  );
  assert.equal(booting.get('gcp-c3d-16'), 2); // wow-ci-job-3 (STAGING) + wow-ci-job-pending; excludes busy job-2 and STOPPING
  assert.equal(booting.get('gcp-c3d-16-cache-writer'), 1); // wow-ci-job-1 (RUNNING)
});

test('dispatcher enforces maxConcurrentRunners strictly under concurrent queued bursts', async () => {
  const { privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const secret = 'burst-webhook-secret';
  const launchedVms = [];
  const realFetch = globalThis.fetch;

  globalThis.fetch = async (url, opts = {}) => {
    // The runner registrations the dispatcher stores, reads and deletes.
    if (String(url).startsWith('https://secretmanager.googleapis.com/'))
      return new Response('{}', { status: 200 });
    const u = String(url);
    if (u.includes('metadata.google.internal')) {
      return new Response(JSON.stringify({ access_token: 'gcp-tok' }), {
        status: 200,
      });
    }
    if (u.includes('/access_tokens')) {
      return new Response(JSON.stringify({ token: 'gh-tok' }), { status: 201 });
    }
    if (/\/actions\/runs\/\d+$/.test(u)) {
      return new Response(
        JSON.stringify({
          id: 77701,
          name: 'CI',
          path: '.github/workflows/ci.yml',
          event: 'pull_request',
          head_branch: 'feat/test',
          repository: { full_name: 'Ahoo-Wang/Wow' },
          head_repository: { full_name: 'Ahoo-Wang/Wow' },
        }),
        { status: 200 },
      );
    }
    if (u.includes('/generate-jitconfig')) {
      return new Response(JSON.stringify({ encoded_jit_config: 'JIT' }), {
        status: 201,
      });
    }
    if (
      u.includes('compute.googleapis.com') &&
      (opts.method ?? 'GET') === 'GET'
    ) {
      return new Response(
        JSON.stringify({
          items: launchedVms.map(name => ({
            name,
            status: 'RUNNING',
            labels: { 'wow-ci-runner': 'true', 'wow-ci-profile': 'gcp-c3d-16' },
          })),
        }),
        { status: 200 },
      );
    }
    if (u.includes('compute.googleapis.com') && opts.method === 'POST') {
      // Simulate GCE VM creation latency to expose concurrent reservation races.
      await new Promise(resolve => setTimeout(resolve, 40));
      const body = JSON.parse(opts.body);
      launchedVms.push(body.name);
      return new Response(JSON.stringify({ name: '' }), { status: 200 });
    }
    return new Response('{}', { status: 200 });
  };

  const server = createServer({
    projectId: 'wow-ci',
    region: 'us-central1',
    runnerZones: ['us-central1-a'],
    subnetwork: 'projects/wow-ci/regions/us-central1/subnetworks/wow-ci-subnet',
    runnerSaEmail: 'wow-ci-runner-sa@wow-ci.iam.gserviceaccount.com',
    registrationUrl: REGISTRATION_URL,
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubAppId: '12345',
    githubAppInstallationId: '67890',
    githubAppPrivateKey: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    githubWebhookSecret: secret,
    budgetInvokerSaEmail: '',
    budgetDisableThreshold: 0.9,
    maxConcurrentRunners: 2,
  });

  try {
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address();

    const sendQueued = jobId => {
      const body = JSON.stringify({
        action: 'queued',
        repository: { full_name: 'Ahoo-Wang/Wow' },
        workflow_job: {
          id: jobId,
          run_id: 77701,
          workflow_name: 'CI',
          head_branch: 'feat/test',
          labels: ['gcp-c3d-16'],
        },
      });
      const sig =
        'sha256=' +
        crypto.createHmac('sha256', secret).update(body).digest('hex');
      return realFetch(`http://127.0.0.1:${port}/webhook`, {
        method: 'POST',
        headers: {
          'content-type': 'application/json',
          'x-github-event': 'workflow_job',
          'x-hub-signature-256': sig,
        },
        body,
      });
    };

    const responses = await Promise.all([
      sendQueued(801001),
      sendQueued(801002),
      sendQueued(801003),
      sendQueued(801004),
    ]);
    const statuses = responses.map(r => r.status).sort();
    assert.deepEqual(statuses, [200, 200, 202, 202]);
    assert.equal(launchedVms.length, 2);
  } finally {
    globalThis.fetch = realFetch;
    await new Promise(resolve => server.close(resolve));
  }
});

/**
 * A dispatcher over stubbed APIs: `zones` answers a zone's instance list by its page token, `runs` a status's runs and
 * `jobs` a run's jobs, each by its page (an HTTP status in place of a body fails the read). `launched` is what it
 * launched; `call` posts to it.
 */
async function dispatcherOver({ zones, runs = () => [], jobs = () => [] }) {
  const { privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const launched = [];
  const realFetch = globalThis.fetch;
  const answer = body =>
    typeof body === 'number'
      ? new Response('{}', { status: body })
      : new Response(JSON.stringify(body), { status: 200 });
  globalThis.fetch = async (url, opts = {}) => {
    // The runner registrations the dispatcher stores, reads and deletes.
    if (String(url).startsWith('https://secretmanager.googleapis.com/'))
      return new Response('{}', { status: 200 });
    const u = new URL(String(url));
    const page = Number(u.searchParams.get('page'));
    const listed = (key, items) =>
      answer(typeof items === 'number' ? items : { [key]: items });
    if (u.host === 'oauth2.googleapis.com')
      return answer({
        aud: `https://127.0.0.1:${server.address().port}/reconcile`,
        email: 'reconcile@wow-ci.iam.gserviceaccount.com',
        email_verified: 'true',
      });
    if (u.host === 'metadata.google.internal')
      return answer({ access_token: 'gcp' });
    if (u.pathname.endsWith('/access_tokens')) return answer({ token: 'gh' });
    if (u.pathname.endsWith('/generate-jitconfig'))
      return answer({ encoded_jit_config: 'JIT' });
    const jobsOf = /\/actions\/runs\/(\d+)\/jobs$/.exec(u.pathname);
    // A run's jobs are read 30 a page (#8296): another page size is refused here.
    if (jobsOf && u.searchParams.get('per_page') !== '30') return answer(400);
    if (jobsOf) return listed('jobs', jobs(Number(jobsOf[1]), page));
    if (u.pathname.endsWith('/actions/runs'))
      return listed('workflow_runs', runs(u.searchParams.get('status'), page));
    if (/\/actions\/runs\/\d+$/.test(u.pathname)) return answer(TRUSTED_RUN(1));
    if (u.host === 'compute.googleapis.com') {
      if (opts.method === 'POST') {
        launched.push(JSON.parse(opts.body).name);
        return answer({ name: '' });
      }
      if (u.searchParams.get('filter')?.includes('status="TERMINATED"'))
        return answer({ items: [] });
      const zone = /\/zones\/([^/]+)\//.exec(u.pathname)[1];
      return answer(zones(zone, u.searchParams.get('pageToken')));
    }
    return answer({});
  };
  const server = createServer({
    projectId: 'wow-ci',
    region: 'us-central1',
    runnerZones: ['us-central1-a', 'us-central1-b'],
    subnetwork: 'subnetwork',
    runnerSaEmail: 'runner@wow-ci.iam.gserviceaccount.com',
    registrationUrl: REGISTRATION_URL,
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubAppId: '1',
    githubAppInstallationId: '2',
    githubAppPrivateKey: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    githubWebhookSecret: 'secret',
    budgetInvokerSaEmail: '',
    reconcileInvokerSaEmail: 'reconcile@wow-ci.iam.gserviceaccount.com',
    budgetDisableThreshold: 0.9,
    maxConcurrentRunners: 4,
    readRetryDelaysMs: [0, 0],
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const post = async (path, headers, body) => {
    const response = await realFetch(
      `http://127.0.0.1:${server.address().port}${path}`,
      { method: 'POST', headers, body },
    );
    return { status: response.status, text: await response.text() };
  };
  return {
    launched,
    reconcile: () => post('/reconcile', { authorization: 'Bearer token' }),
    queued: job => {
      const body = JSON.stringify({
        action: 'queued',
        repository: { full_name: 'Ahoo-Wang/Wow' },
        workflow_job: job,
      });
      return post(
        '/webhook',
        {
          'content-type': 'application/json',
          'x-github-event': 'workflow_job',
          'x-hub-signature-256': `sha256=${crypto.createHmac('sha256', 'secret').update(body).digest('hex')}`,
        },
        body,
      );
    },
    close: async () => {
      globalThis.fetch = realFetch;
      await new Promise(resolve => server.close(resolve));
    },
  };
}

const TRUSTED_RUN = id => ({
  id,
  name: 'CI',
  path: '.github/workflows/ci.yml',
  event: 'pull_request',
  head_branch: 'feat/test',
  created_at: new Date(Date.parse('2026-12-20T00:00:00Z') + id * 1000),
  repository: { full_name: 'Ahoo-Wang/Wow' },
  head_repository: { full_name: 'Ahoo-Wang/Wow' },
});
const vm = name => ({
  name,
  status: 'RUNNING',
  creationTimestamp: new Date().toISOString(),
  labels: { 'wow-ci-runner': 'true', 'wow-ci-profile': 'gcp-c3d-16' },
});
const queuedJob = id => ({ id, status: 'queued', labels: ['gcp-c3d-16'] });

test('the dispatcher launches nothing while it cannot count its runners, and counts every page of a zone (#9983)', async () => {
  let failing = true;
  const dispatcher = await dispatcherOver({
    // Four in the first zone, over two pages; the second zone answers 429 at first.
    zones: (zone, token) =>
      zone === 'us-central1-b'
        ? failing
          ? 429
          : { items: [] }
        : token
          ? { items: [vm('wow-ci-job-3'), vm('wow-ci-job-4')] }
          : {
              items: [vm('wow-ci-job-1'), vm('wow-ci-job-2')],
              nextPageToken: 'next',
            },
    runs: (status, page) =>
      status === 'queued' && page === 1 ? [TRUSTED_RUN(1)] : [],
    jobs: () => [queuedJob(11), queuedJob(12), queuedJob(13), queuedJob(14)],
  });
  try {
    const job = { ...queuedJob(11), run_id: 1, workflow_name: 'CI' };
    for (const expected of ['unknown', 'cap']) {
      const answer = await dispatcher.queued(job);
      assert.deepEqual(
        answer,
        { status: 202, text: 'queued for drain' },
        expected,
      );
      const reconciled = await dispatcher.reconcile();
      assert.equal(reconciled.status, 200, expected);
      assert.equal(JSON.parse(reconciled.text).drained, 0, expected);
      assert.deepEqual(dispatcher.launched, [], expected);
      failing = false;
    }
  } finally {
    await dispatcher.close();
  }
});

test('the drain reads every run and job, the oldest first, and launches nothing on a list cut short (#9983)', async () => {
  let cut = 0;
  const dispatcher = await dispatcherOver({
    zones: zone =>
      zone === 'us-central1-a'
        ? { items: [vm('wow-ci-job-1'), vm('wow-ci-job-2')] }
        : { items: [] },
    // Two machines are busy with jobs of the oldest run, which is on the second page, its jobs on theirs too.
    runs: (status, page) => {
      if (status === 'in_progress')
        return page === 1
          ? Array.from({ length: 100 }, (_, i) => TRUSTED_RUN(1000 - i))
          : cut || [TRUSTED_RUN(1)];
      return [];
    },
    jobs: (run, page) => {
      if (run === 1000) return [queuedJob(2001)];
      if (run !== 1) return [];
      return page === 1
        ? Array.from({ length: 100 }, (_, i) => ({
            id: i,
            status: 'completed',
            labels: ['ubuntu-latest'],
          }))
        : [
            ...['wow-ci-job-1', 'wow-ci-job-2'].map((runner_name, i) => ({
              id: 100 + i,
              status: 'in_progress',
              runner_name,
              labels: ['gcp-c3d-16'],
            })),
            queuedJob(1001),
          ];
    },
  });
  try {
    cut = 502;
    assert.equal(JSON.parse((await dispatcher.reconcile()).text).drained, 0);
    assert.deepEqual(dispatcher.launched, []);

    cut = 0;
    assert.equal(JSON.parse((await dispatcher.reconcile()).text).drained, 2);
    // Both busy machines are left out of the idle ones, so each queued job gets its own.
    assert.deepEqual(
      dispatcher.launched.map(name => name.replace(/-[0-9a-f]{6}$/, '')),
      ['wow-ci-job-1001', 'wow-ci-job-2001'],
    );
  } finally {
    await dispatcher.close();
  }
});

test('a list read that fails once is tried again, and one that keeps failing still launches nothing (#9983)', async () => {
  const fails = { zone: 2, jobs: 1 };
  const dispatcher = await dispatcherOver({
    // The zone fails twice, both in the reaper's count, whose read is tried again and answers the third time.
    zones: zone =>
      zone === 'us-central1-b' && fails.zone-- > 0 ? 503 : { items: [] },
    runs: (status, page) =>
      status === 'queued' && page === 1 ? [TRUSTED_RUN(1)] : [],
    jobs: () => (fails.jobs-- > 0 ? 502 : [queuedJob(11)]),
  });
  try {
    // One gateway error of a zone and of a run's jobs: each read is tried again, and the job gets its machine.
    assert.equal(JSON.parse((await dispatcher.reconcile()).text).drained, 1);
    assert.equal(dispatcher.launched.length, 1);
    // A run whose jobs cannot be read could hold a busy machine: none is counted idle, nothing is launched.
    fails.jobs = 1_000;
    assert.equal(JSON.parse((await dispatcher.reconcile()).text).drained, 0);
    assert.equal(dispatcher.launched.length, 1);
  } finally {
    await dispatcher.close();
  }
});

test('a drain that cannot count its runners again before a launch launches nothing (#9983)', async () => {
  // The zones answer until the drain has read the jobs, then fail: the count taken before each launch is unknown.
  let jobsRead = false;
  const dispatcher = await dispatcherOver({
    zones: () => (jobsRead ? 503 : { items: [] }),
    runs: (status, page) =>
      status === 'queued' && page === 1 ? [TRUSTED_RUN(1)] : [],
    jobs: () => {
      jobsRead = true;
      return [queuedJob(11), queuedJob(12)];
    },
  });
  try {
    assert.equal(JSON.parse((await dispatcher.reconcile()).text).drained, 0);
    assert.deepEqual(dispatcher.launched, []);
  } finally {
    await dispatcher.close();
  }
});

test('the reaper deletes no machine while it cannot read which ones are busy (#9983)', async () => {
  const aged = {
    ...vm('wow-ci-job-7'),
    creationTimestamp: new Date(Date.now() - 3_600_000).toISOString(),
  };
  let failing = true;
  const dispatcher = await dispatcherOver({
    zones: zone => ({ items: zone === 'us-central1-a' ? [aged] : [] }),
    runs: () => (failing ? 502 : []),
  });
  try {
    const unread = await dispatcher.reconcile();
    assert.equal(unread.status, 200);
    assert.equal(JSON.parse(unread.text).reaped, 0);
    // Once the runs are read, and the machine is busy with none of their jobs, it is reaped.
    failing = false;
    assert.equal(JSON.parse((await dispatcher.reconcile()).text).reaped, 1);
  } finally {
    await dispatcher.close();
  }
});

test('fetchRead tries a 5xx, a 429 or no answer again, and returns any other answer at once (#9983)', async () => {
  const realFetch = globalThis.fetch;
  const run = async answers => {
    const asked = [];
    globalThis.fetch = async (url, init) => {
      asked.push(init.signal instanceof AbortSignal);
      const next = answers.shift();
      if (next === 'hang')
        return new Promise((_, reject) =>
          init.signal.addEventListener('abort', () =>
            reject(init.signal.reason),
          ),
        );
      if (next instanceof Error) throw next;
      return new Response('{}', { status: next });
    };
    try {
      const res = await fetchRead(
        { readRetryDelaysMs: [0, 0], readTimeoutMs: 20 },
        'https://api.github.com/x',
        {},
      );
      return {
        status: res.status,
        tries: asked.length,
        bounded: asked.every(Boolean),
      };
    } catch (err) {
      return { thrown: err.name, tries: asked.length };
    }
  };
  try {
    assert.deepEqual(await run([429, 200]), {
      status: 200,
      tries: 2,
      bounded: true,
    });
    assert.deepEqual(await run([new TypeError('fetch failed'), 502, 200]), {
      status: 200,
      tries: 3,
      bounded: true,
    });
    assert.deepEqual(await run(['hang', 200]), {
      status: 200,
      tries: 2,
      bounded: true,
    });
    // Three failures: the last answer, or the last failure, is the caller's to refuse on.
    assert.deepEqual(await run([503, 503, 503]), {
      status: 503,
      tries: 3,
      bounded: true,
    });
    assert.deepEqual(
      await run([new TypeError('a'), new TypeError('b'), new TypeError('c')]),
      { thrown: 'TypeError', tries: 3 },
    );
    // A 4xx other than 429 is an answer: not tried again.
    assert.deepEqual(await run([404]), {
      status: 404,
      tries: 1,
      bounded: true,
    });
  } finally {
    globalThis.fetch = realFetch;
  }
});

test('isGlobalOrRegionQuotaError distinguishes global/region-wide limits from per-family CPU quotas', () => {
  assert.equal(
    isGlobalOrRegionQuotaError(
      "QUOTA_EXCEEDED:Quota 'CPUS_ALL_REGIONS' exceeded. Limit: 400.0 globally.",
    ),
    true,
  );
  assert.equal(
    isGlobalOrRegionQuotaError(
      "QUOTA_EXCEEDED:Quota 'INSTANCES' exceeded. Limit: 40.0 in region us-central1.",
    ),
    true,
  );
  assert.equal(
    isGlobalOrRegionQuotaError(
      "QUOTA_EXCEEDED:Quota 'IN_USE_ADDRESSES' exceeded.",
    ),
    true,
  );
  assert.equal(
    isGlobalOrRegionQuotaError("QUOTA_EXCEEDED:Quota 'SSD_TOTAL_GB' exceeded."),
    true,
  );
  assert.equal(
    isGlobalOrRegionQuotaError(
      "QUOTA_EXCEEDED:Quota 'N2_CPUS' exceeded. Limit: 200.0 in region us-central1.",
    ),
    false,
  );
  assert.equal(
    isGlobalOrRegionQuotaError('ZONE_RESOURCE_POOL_EXHAUSTED'),
    false,
  );
  assert.equal(isGlobalOrRegionQuotaError(''), false);
});

test('bench-cluster Terraform enforces internal-only VPC networking, compact placement, explicit NVMe/Hyperdisk layout, and 4h auto-delete backstop', () => {
  const tf = readFileSync(
    join(ROOT, '.github/gcp-ci/bench-cluster/main.tf'),
    'utf8',
  );
  const vars = readFileSync(
    join(ROOT, '.github/gcp-ci/bench-cluster/variables.tf'),
    'utf8',
  );
  const outputs = readFileSync(
    join(ROOT, '.github/gcp-ci/bench-cluster/outputs.tf'),
    'utf8',
  );
  const readme = readFileSync(
    join(ROOT, '.github/gcp-ci/bench-cluster/README.md'),
    'utf8',
  );

  // Zero 0.0.0.0/0 public firewall rules; SSH restricted exclusively to Google IAP.
  assert.doesNotMatch(tf, /"0\.0\.0\.0\/0"/);
  assert.match(tf, /source_ranges\s*=\s*\["35\.235\.240\.0\/20"\]/);
  for (const port of [
    '22',
    '18080',
    '19090',
    '19999',
    '5432',
    '27017',
    '27018',
    '27019',
    '9092',
    '9093',
    '29093',
    '8123',
    '9200',
  ]) {
    assert.ok(
      tf.includes(`"${port}"`),
      `bench_internal firewall must allow internal VPC port ${port}`,
    );
  }
  assert.match(tf, /source_tags\s*=\s*\[local\.cluster_tag\]/);
  assert.match(tf, /target_tags\s*=\s*\[local\.cluster_tag\]/);

  // Single-zone colocated placement for <0.2ms VPC RTT; README matches us-central1-c.
  assert.match(tf, /collocation\s*=\s*"COLLOCATED"/);
  assert.doesNotMatch(readme, /us-central1-a/);
  assert.match(readme, /us-central1-c/);

  // Explicit Local NVMe SSD lookup map covers 0 (non-lssd), 1 (c3d), 2 (c3-8), and 4 (c3-22) disks.
  assert.match(tf, /"c3-standard-8-lssd"\s*=\s*2/);
  assert.match(tf, /"c3-standard-22-lssd"\s*=\s*4/);
  assert.match(tf, /"c3d-standard-8-lssd"\s*=\s*1/);
  assert.match(tf, /endswith\(var\.store_machine_type, "-lssd"\) \? 1 : 0/);
  assert.match(tf, /scratch_disk"?\s*\{[\s\S]*interface\s*=\s*"NVME"/);
  assert.match(tf, /mdadm --create --verbose \/dev\/md0 --level=0/);
  assert.match(tf, /"data-root": "\/mnt\/disks\/nvme0\/docker"/);

  // Hyperdisk Balanced calibration mode attaches hyperdisk-balanced volume and mounts at /mnt/disks/nvme0.
  assert.match(tf, /resource "google_compute_disk" "store_data"/);
  assert.match(tf, /type\s*=\s*"hyperdisk-balanced"/);
  assert.match(tf, /device_name\s*=\s*"store-data"/);
  assert.match(tf, /\/dev\/disk\/by-id\/google-store-data/);

  // Linux high-rate network & ulimit tuning + intra-VPC wowbench SSH user keeping OS Login enabled.
  assert.match(tf, /net\.ipv4\.ip_local_port_range\s*=\s*10000 65535/);
  assert.match(tf, /net\.ipv4\.tcp_tw_reuse\s*=\s*1/);
  assert.match(tf, /net\.core\.somaxconn\s*=\s*65535/);
  assert.match(tf, /nofile 131072/);
  assert.match(tf, /Match User wowbench/);
  assert.match(tf, /enable-oslogin\s*=\s*"TRUE"/);

  // Every VM (load, app, store, bus, aux = 5 instance resources) carries boot auto_delete + max_run_duration + DELETE.
  const bootAutoDeleteMatches = tf.match(/auto_delete\s*=\s*true/g) ?? [];
  assert.equal(bootAutoDeleteMatches.length, 5);
  const maxRunMatches = tf.match(/max_run_duration\s*\{/g) ?? [];
  assert.equal(maxRunMatches.length, 5);
  const deleteMatches =
    tf.match(/instance_termination_action\s*=\s*"DELETE"/g) ?? [];
  assert.equal(deleteMatches.length, 5);

  // Tightened billing backstop (<= 14400s = 4h) and production topology variables.
  assert.match(vars, /var\.max_run_seconds <= 14400/);
  assert.doesNotMatch(vars, /28800/);
  assert.match(
    vars,
    /variable "load_machine_type"[\s\S]*?default\s*=\s*"c3-highcpu-22"/,
  );
  for (const name of [
    'store_node_count',
    'store_disk_mode',
    'bus_node_count',
    'enable_aux',
    'aux_machine_type',
    'bench_phase',
    'intra_ssh_public_key',
  ]) {
    assert.ok(
      vars.includes(`variable "${name}"`),
      `variables.tf must declare ${name}`,
    );
  }

  // Outputs expose both plural lists and backward-compatible singular values.
  for (const out of [
    'store_name',
    'store_ip',
    'store_names',
    'store_ips',
    'bus_name',
    'bus_ip',
    'bus_names',
    'bus_ips',
    'aux_name',
    'aux_ip',
  ]) {
    assert.ok(
      outputs.includes(`output "${out}"`),
      `outputs.tf must declare ${out}`,
    );
  }
});

test('bench-cluster shell orchestrators pass bash -n and wire Hyperdisk auto-delete, JMX, and shared VPC telemetry flags', () => {
  const clusterPath = join(
    ROOT,
    '.github/gcp-ci/bench-cluster/cluster-bench.sh',
  );
  const remotePath = join(ROOT, '.github/gcp-ci/bench-cluster/remote-bench.sh');

  for (const scriptPath of [clusterPath, remotePath]) {
    const res = spawnSync('bash', ['-n', scriptPath], { encoding: 'utf8' });
    assert.equal(
      res.status,
      0,
      `bash -n failed for ${scriptPath}: ${res.stderr}`,
    );
  }

  const clusterSh = readFileSync(clusterPath, 'utf8');
  const remoteSh = readFileSync(remotePath, 'utf8');

  // cluster-bench.sh enforces GCE Hyperdisk auto-delete, JMX RMI, Mongo isWritablePrimary, PG sync standby, and Kafka RF=3.
  assert.match(clusterSh, /set-disk-auto-delete[\s\S]*--auto-delete/);
  assert.match(clusterSh, /com\.sun\.management\.jmxremote\.port=19999/);
  assert.match(clusterSh, /--bench\.signals\.enabled=true/);
  assert.match(clusterSh, /db\.hello\(\)/);
  assert.match(clusterSh, /isWritablePrimary/);
  assert.match(clusterSh, /synchronous_standby_names/);
  assert.match(clusterSh, /KAFKA_DEFAULT_REPLICATION_FACTOR=3/);
  assert.match(clusterSh, /KAFKA_MIN_INSYNC_REPLICAS=2/);

  // Confluent KRaft requires CLUSTER_ID to decode to a 16-byte UUID (22 unpadded base64url chars).
  const clusterIds = [...clusterSh.matchAll(/CLUSTER_ID=([^\s\\]+)/g)].map(
    m => m[1],
  );
  assert.ok(
    clusterIds.length >= 2,
    'cluster-bench.sh must define KRaft CLUSTER_IDs',
  );
  for (const id of clusterIds) {
    assert.match(
      id,
      /^[A-Za-z0-9_-]{22}$/,
      `KRaft CLUSTER_ID ${id} must be exactly 22 base64url chars (16-byte UUID), got ${id.length}`,
    );
  }

  // remote-bench.sh implements the full VPC command contract and passes shared benchmark-load flags.
  for (const cmd of [
    'run',
    'saturate',
    'settle',
    'inspect',
    'idle',
    'handover',
    'pause-store',
    'unpause-store',
    'env-info',
  ]) {
    assert.match(
      remoteSh,
      new RegExp(`\\b${cmd}\\)`),
      `remote-bench.sh must dispatch ${cmd}`,
    );
  }
  for (const flag of [
    '--http-clients=',
    '--in-flight-per-target=',
    '--jmx-targets=',
    '--remote-pids=',
    '--remote-containers=',
    '--remote-postgres=',
    '--remote-mongo=',
    '--remote-kafka=',
    '--remote-ssh-opts=',
    '-Xms4g -Xmx4g -XX:+UseG1GC',
  ]) {
    assert.ok(
      remoteSh.includes(flag),
      `remote-bench.sh must pass ${flag} to benchmark-load`,
    );
  }

  // Logical container names match bench.mjs / bench-headline.mjs expectations (postgres/mongo, kafka, aux kind).
  assert.match(remoteSh, /logical_name="\$\{BACKEND\}"/);
  assert.match(remoteSh, /logical_name="\$\{BACKEND\}-\$\(\(i \+ 1\)\)"/);
  assert.match(remoteSh, /logical_name="kafka"/);
  assert.match(remoteSh, /logical_name="kafka-\$\(\(i \+ 1\)\)"/);
  assert.match(remoteSh, /\$\{AUX_KIND\}:\$\{SSH_USER\}@\$\{AUX_IP\}/);
});

test('golden-image/build-image.sh passes bash -n and pre-populates Temurin JDKs in /opt/hostedtoolcache', () => {
  const buildImagePath = join(
    ROOT,
    '.github/gcp-ci/golden-image/build-image.sh',
  );
  const syntaxCheck = spawnSync('bash', ['-n', buildImagePath], {
    encoding: 'utf8',
  });
  assert.equal(
    syntaxCheck.status,
    0,
    `bash -n failed for build-image.sh: ${syntaxCheck.stderr}`,
  );

  const script = readFileSync(buildImagePath, 'utf8');
  const provisionMatch = script.match(
    /cat <<'EOF' >> "\$\{PROVISION_SCRIPT\}"\n([\s\S]*?)\nEOF\n/,
  );
  assert.ok(
    provisionMatch,
    'expected quoted provisioning heredoc in build-image.sh',
  );
  const provisionSyntax = spawnSync('bash', ['-n'], {
    input: provisionMatch[1],
    encoding: 'utf8',
  });
  assert.equal(
    provisionSyntax.status,
    0,
    `bash -n failed for build-image.sh provisioning heredoc: ${provisionSyntax.stderr}`,
  );
  assert.match(
    script,
    /\/opt\/hostedtoolcache\/Java_Temurin-Hotspot_jdk\/\$\{toolcache_ver\}/,
  );
  assert.match(script, /touch "\$\{base\}\/x64\.complete"/);
  assert.match(script, /RUNNER_TOOL_CACHE=\/opt\/hostedtoolcache/);
  assert.doesNotMatch(script, /https?:\/\/api\.adoptium\.net/);

  // Runner is unpacked directly into /home/runner so work_folder='work' resolves to
  // /home/runner/work/<repo>/<repo> and /home/runner/work/_temp (ubuntu-latest parity).
  assert.match(script, /tar -xzf "\/tmp\/\$archive" -C \/home\/runner/);
  assert.doesNotMatch(script, /\/home\/runner\/actions-runner/);

  // ~/.gradle is kept absent (and no unused Gradle pre-warm runs) so
  // gradle/actions/setup-gradle always restores GitHub Actions caches cleanly.
  assert.match(script, /rm -rf \/home\/runner\/\.gradle/);
  assert.doesNotMatch(
    script,
    /PREWARM_GRADLE|\/opt\/wow-gradle-ro-cache|\$HOME\/\.gradle/,
  );

  // Pre-pulled Testcontainers images stay aligned with WowContainers.kt and are locally tagged.
  const wowContainers = readFileSync(
    join(
      ROOT,
      'test/tck-containers/src/main/kotlin/me/ahoo/wow/tck/containers/WowContainers.kt',
    ),
    'utf8',
  );
  const escapeRegExp = s => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  for (const constant of [
    'POSTGRES_IMAGE',
    'MONGO_IMAGE',
    'KAFKA_IMAGE',
    'CLICKHOUSE_IMAGE',
    'ELASTICSEARCH_IMAGE',
  ]) {
    const tagMatch = wowContainers.match(
      new RegExp(`${constant}: String = .*?"([^"]+)"`),
    );
    assert.ok(tagMatch, `expected ${constant} in WowContainers.kt`);
    const tag = tagMatch[1];
    if (constant === 'POSTGRES_IMAGE') {
      // Major-only tags like postgres:17-alpine are aliased from a pinned minor/patch image
      // so workflow-images.test.mjs and Renovate track an immutable version + digest.
      assert.match(
        script,
        new RegExp(
          `docker tag "\\$\\{POSTGRES_IMAGE\\}" "${escapeRegExp(tag)}"`,
        ),
        `build-image.sh must alias POSTGRES_IMAGE to ${tag} from WowContainers.kt`,
      );
      const majorMatch = /^postgres:(\d+)-alpine$/.exec(tag);
      assert.ok(majorMatch, `unexpected POSTGRES_IMAGE format: ${tag}`);
      assert.match(
        script,
        new RegExp(
          `^POSTGRES_IMAGE=postgres:${majorMatch[1]}\\.\\d+-alpine@sha256:[0-9a-f]{64}$`,
          'm',
        ),
      );
    } else {
      assert.match(
        script,
        new RegExp(
          `^${constant}=${escapeRegExp(tag)}@sha256:[0-9a-f]{64}$`,
          'm',
        ),
        `build-image.sh must pin ${constant} to ${tag} from WowContainers.kt`,
      );
    }
  }
  assert.match(script, /docker tag "\$img" "\$\{img%%@\*\}"/);

  // Redis integration tests share one minor tag; build-image.sh pins a patch digest and aliases it.
  const redisTestFiles = [
    'extensions/cocache/src/integrationTest/kotlin/me/ahoo/wow/cocache/RedisStateViewCachesTest.kt',
    'extensions/cocache/src/integrationTest/kotlin/me/ahoo/wow/cocache/RedisCoCacheSinkAndAutoConfigurationTest.kt',
    'examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopPaymentFlowTest.kt',
  ];
  const redisTags = redisTestFiles.map(rel => {
    const src = readFileSync(join(ROOT, rel), 'utf8');
    const match = src.match(/const val REDIS_IMAGE = "([^"]+)"/);
    assert.ok(match, `expected REDIS_IMAGE in ${rel}`);
    return match[1];
  });
  assert.equal(
    new Set(redisTags).size,
    1,
    `Redis integration tests disagree on REDIS_IMAGE: ${redisTags.join(', ')}`,
  );
  const redisTag = redisTags[0];
  const redisMinorMatch = /^redis:(\d+\.\d+)-alpine$/.exec(redisTag);
  assert.ok(redisMinorMatch, `unexpected REDIS_IMAGE format: ${redisTag}`);
  assert.match(
    script,
    new RegExp(
      `^REDIS_IMAGE=redis:${escapeRegExp(redisMinorMatch[1])}\\.\\d+-alpine@sha256:[0-9a-f]{64}$`,
      'm',
    ),
  );
  assert.match(
    script,
    new RegExp(`docker tag "\\$\\{REDIS_IMAGE\\}" "${escapeRegExp(redisTag)}"`),
    `build-image.sh must alias REDIS_IMAGE to ${redisTag}`,
  );

  // Extract and execute toolcache_ver_for_tag directly to verify 3-part SemVer normalization
  // for 4-part patch tags, standard 3-part tags, and GA tags without minor/patch components.
  const fnMatch = script.match(/toolcache_ver_for_tag\(\)\s*\{[\s\S]*?\n\}/);
  assert.ok(fnMatch, 'expected toolcache_ver_for_tag helper in build-image.sh');
  const cases = [
    ['jdk-21.0.13.1+2', '21.0.13-2'],
    ['jdk-25.0.5.1+2', '25.0.5-2'],
    ['jdk-21.0.10+7', '21.0.10-7'],
    ['jdk-25+36', '25.0.0-36'],
  ];
  for (const [tag, expected] of cases) {
    const res = spawnSync(
      'bash',
      [
        '-euo',
        'pipefail',
        '-c',
        `${fnMatch[0]}\ntoolcache_ver_for_tag "$1"`,
        '_',
        tag,
      ],
      { encoding: 'utf8' },
    );
    assert.equal(
      res.status,
      0,
      `toolcache_ver_for_tag(${tag}) failed: ${res.stderr}`,
    );
    assert.equal(res.stdout.trim(), expected, `toolcache_ver_for_tag(${tag})`);
  }
});

test('RUNNER_PROFILES and createServer export 8 gradle-plugin forks on 16-vCPU runners and keep 2 on 8-vCPU runners', async () => {
  for (const [label, profile] of Object.entries(RUNNER_PROFILES)) {
    const is16Vcpu = /-16(?:-lssd)?$/.test(profile.machineType);
    const expectedForks = is16Vcpu ? 8 : 2;
    assert.equal(
      profile.gradlePluginTestMaxParallelForks,
      expectedForks,
      `${label} (${profile.machineType}) gradlePluginTestMaxParallelForks`,
    );
    const script = buildStartupScript({
      registrationUrl: 'https://dispatcher.example/registration',
      internalCacheUrl: '',
      cachePush: false,
      profile,
    });
    assert.match(
      script,
      new RegExp(
        `^WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=${expectedForks}$`,
        'm',
      ),
      `${label} startup script must export WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=${expectedForks}`,
    );
  }

  const { privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const secret = 'test-webhook-secret';
  const baseConfig = {
    port: 0,
    projectId: 'probe-project',
    runnerZones: ['us-central1-a'],
    subnetwork: 'probe-subnetwork',
    runnerSaEmail: 'runner@probe-project.iam.gserviceaccount.com',
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubWebhookSecret: secret,
    githubAppId: '1',
    githubAppInstallationId: '2',
    githubAppPrivateKey: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    maxConcurrentRunners: 12,
    budgetDisableThreshold: 0.9,
    budgetInvokerSaEmail: '',
    registrationUrl: 'https://dispatcher.example/registration',
  };

  async function launchStartupScript(label, configOverrides = {}) {
    const vmCalls = [];
    const realFetch = globalThis.fetch;
    globalThis.fetch = async (url, init = {}) => {
      const target = String(url);
      const json = (body, status = 200) =>
        new Response(JSON.stringify(body), {
          status,
          headers: { 'Content-Type': 'application/json' },
        });
      if (target.startsWith('http://metadata.google.internal')) {
        return json({ access_token: 'gcp-token', expires_in: 3600 });
      }
      if (target.includes('/access_tokens')) {
        return json({ token: 'gh-token' });
      }
      if (/\/actions\/runs\/\d+$/.test(target)) {
        return json({
          id: 70001,
          name: 'CI',
          path: '.github/workflows/ci.yml',
          event: 'pull_request',
          head_branch: 'ci/test',
          repository: { full_name: 'Ahoo-Wang/Wow' },
          head_repository: { full_name: 'Ahoo-Wang/Wow' },
        });
      }
      if (/\/instances\?/.test(target)) {
        return json({ items: [] });
      }
      if (target.includes('/generate-jitconfig')) {
        return json({ encoded_jit_config: 'JIT-CONFIG' });
      }
      if (target.includes('secretmanager.googleapis.com')) {
        return json({ name: 'secret-ok' });
      }
      if (/\/operations\/[^/]+\/wait$/.test(target)) {
        return json({ status: 'DONE' });
      }
      if (target.includes('/instances')) {
        vmCalls.push(JSON.parse(init.body));
        return json({ name: 'op-1', status: 'RUNNING' });
      }
      return json({}, 404);
    };

    const server = createServer({ ...baseConfig, ...configOverrides });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address();
    try {
      const body = JSON.stringify({
        action: 'queued',
        repository: { full_name: 'Ahoo-Wang/Wow' },
        workflow_job: {
          id: 777001,
          run_id: 70001,
          workflow_name: 'CI',
          head_branch: 'ci/test',
          labels: [label],
        },
      });
      const signature =
        'sha256=' +
        crypto.createHmac('sha256', secret).update(body).digest('hex');
      const res = await realFetch(`http://127.0.0.1:${port}/webhook`, {
        method: 'POST',
        headers: {
          'content-type': 'application/json',
          'x-github-event': 'workflow_job',
          'x-hub-signature-256': signature,
        },
        body,
      });
      assert.equal(res.status, 200);
      assert.equal(vmCalls.length, 1);
      return vmCalls[0].metadata.items[0].value;
    } finally {
      globalThis.fetch = realFetch;
      await new Promise(resolve => server.close(resolve));
    }
  }

  const startup16 = await launchStartupScript('gcp-c3d-16');
  assert.match(startup16, /^WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=8$/m);

  const startup8 = await launchStartupScript('gcp-c3d-8');
  assert.match(startup8, /^WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=2$/m);

  const startupOverride = await launchStartupScript('gcp-c3d-16', {
    gradlePluginTestMaxParallelForks: 6,
  });
  assert.match(
    startupOverride,
    /^WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=6$/m,
  );
});

/** A resource block of a Terraform file, by type and name, up to its closing brace at column 0. */
function tfResource(tf, type, name) {
  const match = new RegExp(
    `^resource "${type}" "${name}" \\{\\n([\\s\\S]*?)^\\}`,
    'm',
  ).exec(tf);
  assert.ok(match, `no resource ${type}.${name}`);
  return match[1];
}

/** Every grant of the CI's Terraform: each `*_iam_member`, `*_iam_binding` or `*_iam_policy` resource. */
function tfGrants() {
  const dir = join(ROOT, '.github/gcp-ci/terraform');
  return readdirSync(dir)
    .filter(file => file.endsWith('.tf'))
    .flatMap(file => [
      ...readFileSync(join(dir, file), 'utf8')
        .replace(/^ *#.*\n/gm, '')
        .matchAll(
          /^resource "(\w+_iam_(?:member|binding|policy))" "(\w+)" \{\n((?:(?!^\}).*\n)*?)^\}/gm,
        ),
    ])
    .map(([, type, name, body]) => ({
      id: `${type}.${name}`,
      body,
      // Who is granted, in any form (`member`, `members`, a policy's data):
      // the body but the account a service-account grant is made on.
      grantee: body.replace(/^ *service_account_id .*\n/m, ''),
    }));
}

test('the runner and the dispatcher hold only what they use, the dispatcher only on runner VMs', () => {
  const tf = readFileSync(
    join(ROOT, '.github/gcp-ci/terraform/runner-dispatcher.tf'),
    'utf8',
  );
  const grants = tfGrants();
  const of = account =>
    grants
      .filter(({ grantee }) =>
        new RegExp(
          `google_service_account\\.${account}\\.|wow-ci-${account}-sa`,
        ).test(grantee),
      )
      .map(({ id }) => id)
      .sort();
  // The runner's token is a job's: no project-wide grant, and it reads the
  // two pull-through mirrors alone.
  assert.deepEqual(of('runner'), [
    'google_artifact_registry_repository_iam_member.runner_dockerhub_mirror',
    'google_artifact_registry_repository_iam_member.runner_ghcr_mirror',
  ]);
  for (const [name, repository] of [
    ['runner_dockerhub_mirror', 'dockerhub_mirror'],
    ['runner_ghcr_mirror', 'ghcr_mirror'],
  ]) {
    const body = tfResource(
      tf,
      'google_artifact_registry_repository_iam_member',
      name,
    );
    assert.match(
      body,
      new RegExp(
        `repository = google_artifact_registry_repository\\.${repository}\\.name`,
      ),
    );
    assert.match(body, /role += "roles\/artifactregistry\.reader"/);
  }
  // No predefined Compute role anywhere, and Logging writes for the cache
  // node's agent alone.
  assert.deepEqual(
    grants
      .filter(({ body }) => /roles\/compute\./.test(body))
      .map(({ id }) => id),
    [],
  );
  assert.deepEqual(
    grants
      .filter(({ body }) => /roles\/logging\./.test(body))
      .map(({ id }) => id),
    ['google_project_iam_member.cache_node_logging'],
  );
  // The dispatcher: a custom role, bound under a condition that names the
  // runner VMs as the dispatcher names them, and its secrets by name.
  assert.deepEqual(of('dispatcher'), [
    'google_project_iam_member.dispatcher_compute',
    'google_project_iam_member.dispatcher_registration_create',
    'google_project_iam_member.dispatcher_registrations',
    'google_secret_manager_secret_iam_member.dispatcher_app_key',
    'google_secret_manager_secret_iam_member.dispatcher_webhook_secret',
    'google_service_account_iam_member.dispatcher_act_as_runner',
  ]);
  const role = tfResource(tf, 'google_project_iam_custom_role', 'dispatcher');
  const permissions = [...role.matchAll(/^ {4}"([\w.]+)",$/gm)].map(
    ([, permission]) => permission,
  );
  assert.deepEqual(permissions, [
    'compute.disks.create',
    'compute.disks.delete',
    'compute.images.getFromFamily',
    'compute.images.useReadOnly',
    'compute.instances.create',
    'compute.instances.delete',
    'compute.instances.list',
    'compute.instances.setLabels',
    'compute.instances.setMetadata',
    'compute.instances.setServiceAccount',
    'compute.instances.setTags',
    'compute.subnetworks.use',
    'compute.subnetworks.useExternalIp',
    'compute.zoneOperations.get',
  ]);
  const binding = tfResource(
    tf,
    'google_project_iam_member',
    'dispatcher_compute',
  );
  assert.match(
    binding,
    /role += google_project_iam_custom_role\.dispatcher\.id/,
  );
  const prefix = instanceNameForJob('').replace(/[0-9]*$/, '');
  assert.equal(prefix, 'wow-ci-job-');
  const expression = /expression += <<-EOT\n([\s\S]*?)\n {4}EOT/.exec(
    binding,
  )?.[1];
  assert.equal(
    expression?.replace(/\s+/g, ' ').trim(),
    `(resource.type != "compute.googleapis.com/Instance" && resource.type != "compute.googleapis.com/Disk") || ` +
      `resource.name.extract("/instances/{name}").startsWith("${prefix}") || ` +
      `resource.name.extract("/disks/{name}").startsWith("${prefix}")`,
  );
  // The boot disk takes the VM's name, which is what the condition admits.
  for (const label of Object.keys(RUNNER_PROFILES)) {
    const [boot, ...scratch] = buildInstanceDisks(
      { projectId: 'p', runnerImageFamily: 'f' },
      'z',
      RUNNER_PROFILES[label],
    );
    assert.equal(boot.boot, true, label);
    assert.equal(boot.initializeParams.diskName, undefined, label);
    assert.ok(
      scratch.every(disk => disk.type === 'SCRATCH'),
      `${label}: every other disk is a local SSD`,
    );
  }
});

/** An RSA key pair and a signer of Compute Engine identity tokens with it, as Google signs them. */
function identityIssuer(kid = 'k1') {
  const { privateKey, publicKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const jwk = {
    ...publicKey.export({ format: 'jwk' }),
    kid,
    alg: 'RS256',
    use: 'sig',
  };
  const sign = (claims, header = { alg: 'RS256', kid, typ: 'JWT' }) => {
    const part = value =>
      Buffer.from(JSON.stringify(value)).toString('base64url');
    const data = `${part(header)}.${part(claims)}`;
    return `${data}.${crypto.sign('RSA-SHA256', Buffer.from(data), privateKey).toString('base64url')}`;
  };
  return { jwk, sign };
}

const IDENTITY_CONFIG = {
  projectId: 'wow-ci',
  runnerSaEmail: 'wow-ci-runner-sa@wow-ci.iam.gserviceaccount.com',
};
const NOW = 1_800_000_000;

/** The claims of a full-format identity token of the runner VM `name`. */
function identityClaims(name, overrides = {}) {
  return {
    iss: 'https://accounts.google.com',
    aud: REGISTRATION_URL,
    azp: '1234',
    email: IDENTITY_CONFIG.runnerSaEmail,
    email_verified: true,
    iat: NOW - 10,
    exp: NOW + 3590,
    google: {
      compute_engine: {
        project_id: 'wow-ci',
        project_number: 42,
        zone: 'us-central1-a',
        instance_id: '1',
        instance_name: name,
      },
    },
    ...overrides,
  };
}

test("a runner VM's startup script holds no registration, and asks the dispatcher for it with its identity token", () => {
  const script = buildStartupScript({
    registrationUrl: REGISTRATION_URL,
    profile: RUNNER_PROFILES['gcp-c3d-16'],
  });
  assert.doesNotMatch(script, /ENCODED_JIT|JIT-CONFIG|encoded_jit_config/);
  assert.ok(
    script.includes(
      `/instance/service-accounts/default/identity?audience=${encodeURIComponent(REGISTRATION_URL)}&format=full'`,
    ),
  );
  assert.match(
    script,
    new RegExp(
      `-X POST -d '' \\\\\\n\\s+-H "Authorization: Bearer \\$IDENTITY_TOKEN" '${REGISTRATION_URL.replaceAll('.', '\\.')}'`,
    ),
  );
  // Fetched before the runner starts, and the runner is given what was fetched.
  assert.ok(script.indexOf('JIT_CONFIG=$(curl') < script.indexOf('./run.sh'));
  assert.match(script, /\.\/run\.sh --jitconfig '\$JIT_CONFIG'"$/m);
  // Verify the $JIT_CONFIG shell guard rejects empty and quote-breaking payloads while accepting valid base64.
  const guardMatch = /case "\$JIT_CONFIG" in[\s\S]*?esac/.exec(script);
  assert.ok(guardMatch, 'expected $JIT_CONFIG validation case block');
  for (const [value, expectedStatus] of [
    ['', 1],
    ["abc'$(id)", 1],
    ['abc def', 1],
    ['SlVTVC1PTkNF==', 0],
  ]) {
    const check = spawnSync('bash', ['-c', guardMatch[0]], {
      env: { ...process.env, JIT_CONFIG: value },
      encoding: 'utf8',
    });
    assert.equal(
      check.status,
      expectedStatus,
      `JIT_CONFIG=${JSON.stringify(value)}`,
    );
  }
  for (const registrationUrl of [
    undefined,
    '',
    'http://dispatcher.example.test/registration',
    "https://x/'; id #",
  ])
    assert.throws(() =>
      buildStartupScript({
        registrationUrl,
        profile: RUNNER_PROFILES['gcp-c3d-16'],
      }),
    );
});

test('a registration secret is named after its runner VM, and no other instance has one', () => {
  assert.equal(
    registrationSecretId('wow-ci-job-123-abcdef'),
    `${REGISTRATION_SECRET_PREFIX}123-abcdef`,
  );
  for (const name of ['wow-ci-cache', 'wow-ci-job-', 'bench-node-1', ''])
    assert.throws(() => registrationSecretId(name), /not a runner VM name/);
});

test("an identity token names a runner VM only when Google signed it for this audience, in date, to the runner's account in this project", () => {
  const { jwk, sign } = identityIssuer();
  const other = identityIssuer();
  const name = 'wow-ci-job-7-a1b2c3';
  const verify = (token, keys = [jwk]) =>
    verifyInstanceIdentity(token, {
      config: IDENTITY_CONFIG,
      audience: REGISTRATION_URL,
      keys,
      nowSec: NOW,
    });
  assert.equal(verify(sign(identityClaims(name))), name);
  assert.equal(
    verify(sign(identityClaims(name, { iss: 'accounts.google.com' }))),
    name,
  );
  const refused = {
    'another key': [other.sign(identityClaims(name)), [jwk]],
    'an unknown kid': [
      sign(identityClaims(name), { alg: 'RS256', kid: 'k9' }),
      [jwk],
    ],
    'no signature check (alg none)': [
      sign(identityClaims(name), { alg: 'none', kid: 'k1' }),
      [jwk],
    ],
    'a changed claim': [
      (() => {
        const [h, , sig] = sign(identityClaims(name)).split('.');
        return `${h}.${Buffer.from(JSON.stringify(identityClaims('wow-ci-job-8-ffffff'))).toString('base64url')}.${sig}`;
      })(),
      [jwk],
    ],
    'another issuer': [
      sign(identityClaims(name, { iss: 'https://evil.example' })),
      [jwk],
    ],
    'another audience': [
      sign(
        identityClaims(name, {
          aud: 'https://dispatcher.example.test/reconcile',
        }),
      ),
      [jwk],
    ],
    expired: [sign(identityClaims(name, { exp: NOW - 120 })), [jwk]],
    'issued later': [sign(identityClaims(name, { iat: NOW + 600 })), [jwk]],
    'not yet valid (nbf)': [
      sign(identityClaims(name, { nbf: NOW + 600 })),
      [jwk],
    ],
    'non-numeric nbf': [sign(identityClaims(name, { nbf: null })), [jwk]],
    'another account': [
      sign(
        identityClaims(name, {
          email: 'someone@wow-ci.iam.gserviceaccount.com',
        }),
      ),
      [jwk],
    ],
    'an unverified email': [
      sign(identityClaims(name, { email_verified: false })),
      [jwk],
    ],
    'another project': [
      sign(
        identityClaims(name, {
          google: {
            compute_engine: { project_id: 'elsewhere', instance_name: name },
          },
        }),
      ),
      [jwk],
    ],
    'a standard-format token (no instance)': [
      sign(identityClaims(name, { google: undefined })),
      [jwk],
    ],
    'an instance that is no runner VM': [
      sign(identityClaims('wow-ci-cache')),
      [jwk],
    ],
    'no token': ['', [jwk]],
    'not a JWT': ['a.b', [jwk]],
    'null header': ['bnVsbA.e30.AA', [jwk]],
    'null claims': ['e30.bnVsbA.AA', [jwk]],
  };
  for (const [why, [token, keys]] of Object.entries(refused))
    assert.equal(verify(token, keys), null, why);
  // No audience configured: nothing is admitted.
  assert.equal(
    verifyInstanceIdentity(sign(identityClaims(name)), {
      config: IDENTITY_CONFIG,
      audience: '',
      keys: [jwk],
      nowSec: NOW,
    }),
    null,
  );
});

/** A Secret Manager of runner registrations, held in a Map, as `fetch`. */
function secretManager() {
  const secrets = new Map();
  const calls = [];
  const fetchImpl = async (url, init = {}) => {
    const u = new URL(String(url));
    const method = init.method ?? 'GET';
    calls.push(`${method} ${u.pathname}${u.search}`);
    const json = (body, status = 200) =>
      new Response(JSON.stringify(body), { status });
    const created = /^\/v1\/projects\/wow-ci\/secrets$/.exec(u.pathname);
    if (created && method === 'POST') {
      const id = u.searchParams.get('secretId');
      if (secrets.has(id)) return json({}, 409);
      secrets.set(id, { meta: JSON.parse(init.body), versions: [] });
      return json({ name: id });
    }
    const added = /^\/v1\/projects\/wow-ci\/secrets\/([^/:]+):addVersion$/.exec(
      u.pathname,
    );
    if (added) {
      const secret = secrets.get(added[1]);
      if (!secret) return json({}, 404);
      secret.versions.push(JSON.parse(init.body).payload.data);
      return json({});
    }
    const read =
      /^\/v1\/projects\/wow-ci\/secrets\/([^/]+)\/versions\/latest:access$/.exec(
        u.pathname,
      );
    if (read) {
      const secret = secrets.get(read[1]);
      return secret
        ? json({ payload: { data: secret.versions.at(-1) } })
        : json({}, 404);
    }
    const one = /^\/v1\/projects\/wow-ci\/secrets\/([^/:]+)$/.exec(u.pathname);
    if (one && method === 'DELETE')
      return json({}, secrets.delete(one[1]) ? 200 : 404);
    return json({}, 400);
  };
  return { secrets, calls, fetchImpl };
}

test('a registration is stored for one hour, read once and deleted, and not handed when it cannot be deleted', async () => {
  const { secrets, calls, fetchImpl } = secretManager();
  const config = { projectId: 'wow-ci' };
  const name = 'wow-ci-job-9-000001';
  await storeRegistration(config, 'tok', name, 'JIT-ONE', fetchImpl);
  // A launch tried again under the same name adds a version to the secret it made.
  await storeRegistration(config, 'tok', name, 'JIT-TWO', fetchImpl);
  const secret = secrets.get(registrationSecretId(name));
  assert.deepEqual(secret.meta, {
    replication: { automatic: {} },
    ttl: '3600s',
    labels: { 'wow-ci-runner': 'true' },
  });
  assert.equal(secret.versions.length, 2);
  assert.equal(
    await takeRegistration(config, 'tok', name, fetchImpl),
    'JIT-TWO',
  );
  assert.equal(secrets.size, 0);
  assert.equal(await takeRegistration(config, 'tok', name, fetchImpl), null);
  assert.ok(
    calls.every(call => call.includes(`/secrets`) && !call.includes('JIT')),
  );
  // Overlapping takeRegistration calls both read before either deletes: only the winner of DELETE receives the payload.
  await storeRegistration(config, 'tok', name, 'JIT-RACE', fetchImpl);
  let readsDone = 0;
  let releaseDeletes;
  const bothRead = new Promise(resolve => {
    releaseDeletes = resolve;
  });
  const racingFetch = async (url, init = {}) => {
    const res = await fetchImpl(url, init);
    if (String(url).includes(':access')) {
      readsDone += 1;
      if (readsDone === 2) releaseDeletes();
      await bothRead;
    }
    return res;
  };
  const raceResults = await Promise.all([
    takeRegistration(config, 'tok', name, racingFetch),
    takeRegistration(config, 'tok', name, racingFetch),
  ]);
  assert.deepEqual(raceResults.sort(), ['JIT-RACE', null].sort());
  // A secret that stays after the read is not handed: the instance asks again.
  await storeRegistration(config, 'tok', name, 'JIT-THREE', fetchImpl);
  const undeletable = async (url, init = {}) =>
    (init.method ?? 'GET') === 'DELETE'
      ? new Response('{}', { status: 500 })
      : fetchImpl(url, init);
  await assert.rejects(
    takeRegistration(config, 'tok', name, undeletable),
    /deleting the registration/,
  );
  await assert.rejects(
    storeRegistration(
      config,
      'tok',
      name,
      'JIT',
      async () => new Response('denied', { status: 403 }),
    ),
    /storing the registration of wow-ci-job-9-000001 failed: 403/,
  );
});

test("the dispatcher hands a launched runner VM its registration once, to that instance alone, and puts it in no VM's metadata", async () => {
  const { privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const { jwk, sign } = identityIssuer();
  const webhookSecret = 'test-webhook-secret';
  const config = {
    port: 0,
    projectId: 'wow-ci',
    runnerZones: ['us-central1-a'],
    subnetwork: 'projects/wow-ci/regions/us-central1/subnetworks/ci',
    runnerSaEmail: IDENTITY_CONFIG.runnerSaEmail,
    registrationUrl: REGISTRATION_URL,
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: '',
    cacheWriteUrl: '',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubWebhookSecret: webhookSecret,
    githubAppId: '1',
    githubAppInstallationId: '2',
    githubAppPrivateKey: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    maxConcurrentRunners: 12,
    budgetDisableThreshold: 0.9,
    budgetInvokerSaEmail: '',
  };
  const manager = secretManager();
  const vmBodies = [];
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (url, init = {}) => {
    const target = String(url);
    const json = (body, status = 200) =>
      new Response(JSON.stringify(body), { status });
    if (target.startsWith('https://secretmanager.googleapis.com/'))
      return manager.fetchImpl(url, init);
    if (target === GOOGLE_CERTS_URL) return json({ keys: [jwk] });
    if (target.startsWith('http://metadata.google.internal'))
      return json({ access_token: 'gcp-token' });
    if (target.includes('/access_tokens')) return json({ token: 'gh-token' });
    if (/\/actions\/runs\/\d+$/.test(target))
      return json({
        id: 61001,
        name: 'CI',
        path: '.github/workflows/ci.yml',
        event: 'pull_request',
        head_branch: 'feature',
        repository: { full_name: 'Ahoo-Wang/Wow' },
        head_repository: { full_name: 'Ahoo-Wang/Wow' },
      });
    if (/\/instances\?/.test(target)) return json({ items: [] });
    if (target.includes('/generate-jitconfig'))
      return json({ encoded_jit_config: 'SlVTVC1PTkNF' });
    if (/\/operations\/[^/]+\/wait$/.test(target))
      return json({ status: 'DONE' });
    if (target.includes('/instances')) {
      vmBodies.push(JSON.parse(init.body));
      return json({ name: 'op-1', status: 'RUNNING' });
    }
    return json({}, 404);
  };
  const server = createServer(config);
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const register = token =>
    realFetch(`http://127.0.0.1:${port}/registration`, {
      method: 'POST',
      headers: token === undefined ? {} : { authorization: `Bearer ${token}` },
    }).then(async res => ({
      status: res.status,
      text: await res.text(),
      cache: res.headers.get('cache-control'),
    }));
  try {
    const body = JSON.stringify({
      action: 'queued',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      workflow_job: {
        id: 61002,
        run_id: 61001,
        workflow_name: 'CI',
        head_branch: 'feature',
        labels: ['gcp-c3d-16'],
      },
    });
    const queued = await realFetch(`http://127.0.0.1:${port}/webhook`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        'x-github-event': 'workflow_job',
        'x-hub-signature-256': `sha256=${crypto.createHmac('sha256', webhookSecret).update(body).digest('hex')}`,
      },
      body,
    });
    // Launched (a job passed over answers 202).
    assert.equal(queued.status, 200);
    assert.equal(vmBodies.length, 1);
    const [vm] = vmBodies;
    // The VM's metadata, which any project viewer and any process on it reads, holds no registration.
    assert.doesNotMatch(JSON.stringify(vm), /SlVTVC1PTkNF/);
    assert.deepEqual(
      [...manager.secrets.keys()],
      [registrationSecretId(vm.name)],
    );
    // Another runner VM's token, an unsigned request, a token for another audience: refused, and nothing taken.
    assert.equal(
      (
        await register(
          sign(
            identityClaims('wow-ci-job-61003-ffffff', {
              iat: Math.floor(Date.now() / 1000),
              exp: Math.floor(Date.now() / 1000) + 600,
            }),
          ),
        )
      ).status,
      404,
    );
    assert.equal((await register(undefined)).status, 401);
    const now = Math.floor(Date.now() / 1000);
    const fresh = overrides =>
      sign(identityClaims(vm.name, { iat: now, exp: now + 600, ...overrides }));
    assert.equal(
      (
        await register(
          fresh({ aud: 'https://dispatcher.example.test/reconcile' }),
        )
      ).status,
      401,
    );
    assert.equal(manager.secrets.size, 1);
    // The instance it was made for: handed once.
    assert.deepEqual(await register(fresh()), {
      status: 200,
      text: 'SlVTVC1PTkNF',
      cache: 'no-store',
    });
    assert.equal(manager.secrets.size, 0);
    assert.equal((await register(fresh())).status, 404);
    // Failed VM insert cleans up the registration secret so it does not linger.
    const failBody = JSON.stringify({
      action: 'queued',
      repository: { full_name: 'Ahoo-Wang/Wow' },
      workflow_job: {
        id: 61009,
        run_id: 61001,
        workflow_name: 'CI',
        head_branch: 'feature',
        labels: ['gcp-c3d-16'],
      },
    });
    const prevFetch = globalThis.fetch;
    globalThis.fetch = async (url, init = {}) => {
      if (
        String(url).includes('/instances') &&
        (init.method ?? 'GET') === 'POST'
      ) {
        return new Response('quota exceeded', { status: 503 });
      }
      return prevFetch(url, init);
    };
    try {
      const failRes = await realFetch(`http://127.0.0.1:${port}/webhook`, {
        method: 'POST',
        headers: {
          'content-type': 'application/json',
          'x-github-event': 'workflow_job',
          'x-hub-signature-256': `sha256=${crypto.createHmac('sha256', webhookSecret).update(failBody).digest('hex')}`,
        },
        body: failBody,
      });
      assert.equal(failRes.status, 500);
      assert.equal(manager.secrets.size, 0);
    } finally {
      globalThis.fetch = prevFetch;
    }
  } finally {
    globalThis.fetch = realFetch;
    await new Promise(resolve => server.close(resolve));
  }
});

test("only the dispatcher reaches the registrations' secrets, and the runner VMs ask its own URL", () => {
  const tf = readFileSync(
    join(ROOT, '.github/gcp-ci/terraform/runner-dispatcher.tf'),
    'utf8',
  ).replace(/^ *#.*\n/gm, '');
  const block = (type, name) =>
    new RegExp(
      `^resource "${type}" "${name}" \\{\\n([\\s\\S]*?)^\\}`,
      'm',
    ).exec(tf)?.[1] ?? '';
  const permissions = body =>
    [...body.matchAll(/"(secretmanager\.[\w.]+)"/g)].map(([, p]) => p);
  assert.deepEqual(
    permissions(
      block('google_project_iam_custom_role', 'dispatcher_registration_create'),
    ),
    ['secretmanager.secrets.create'],
  );
  assert.deepEqual(
    permissions(
      block('google_project_iam_custom_role', 'dispatcher_registrations'),
    ),
    [
      'secretmanager.secrets.delete',
      'secretmanager.versions.access',
      'secretmanager.versions.add',
    ],
  );
  const conditioned = block(
    'google_project_iam_member',
    'dispatcher_registrations',
  );
  assert.match(
    conditioned,
    /member += "serviceAccount:\$\{google_service_account\.dispatcher\.email\}"/,
  );
  assert.ok(
    conditioned.includes(
      `expression  = "resource.name.startsWith(\\"projects/\${data.google_project.this.number}/secrets/${REGISTRATION_SECRET_PREFIX}\\")"`,
    ),
  );
  // Reading and deleting sit under the condition alone.
  assert.match(
    block('google_project_iam_member', 'dispatcher_registration_create'),
    /role += google_project_iam_custom_role\.dispatcher_registration_create\.id/,
  );
  // No Secret Manager grant names the runner's account.
  for (const [, body] of tf.matchAll(
    /^resource "[\w]+" "[\w]+" \{\n([\s\S]*?)^\}/gm,
  ))
    if (
      /google_service_account\.runner\.|wow-ci-runner-sa/.test(
        body.replace(/^ *service_account_id .*\n/m, ''),
      )
    )
      assert.doesNotMatch(body, /secretmanager/);
  // The URL a VM asks is this service's `/registration`, the audience it checks.
  const service =
    /^resource "google_cloud_run_v2_service" "dispatcher" \{\n {2}name += "([\w-]+)"/m.exec(
      tf,
    )?.[1];
  assert.equal(service, 'wow-ci-dispatcher');
  assert.match(
    tf,
    new RegExp(
      `name += "RUNNER_REGISTRATION_URL"\\n {8}value = "https://${service}-\\$\\{data\\.google_project\\.this\\.number\\}\\.\\$\\{var\\.region\\}\\.run\\.app/registration"`,
    ),
  );
});

/** A point that one call stops at: `reached` resolves once it is there, `open` lets it go on. */
function barrier() {
  let arrive;
  let open;
  const reached = new Promise(resolve => {
    arrive = resolve;
  });
  const opened = new Promise(resolve => {
    open = resolve;
  });
  return {
    reached,
    open,
    pass: () => {
      arrive();
      return opened;
    },
  };
}

const DISPATCHER_HOST = 'dispatcher.example.test';

/** POST to `server` over a connection in memory: no port is opened. */
function postInMemory(server, path, headers, body = '') {
  const [client, connection] = duplexPair();
  server.emit('connection', connection);
  return new Promise((resolve, reject) => {
    const request = http.request(
      {
        method: 'POST',
        path,
        headers: {
          host: DISPATCHER_HOST,
          'content-length': Buffer.byteLength(body),
          ...headers,
        },
        createConnection: () => client,
      },
      response => {
        const chunks = [];
        response.on('data', chunk => chunks.push(chunk));
        response.on('end', () =>
          resolve({
            status: response.statusCode,
            text: Buffer.concat(chunks).toString('utf8'),
          }),
        );
      },
    );
    request.on('error', reject);
    request.end(body);
  });
}

const ZONE_A = 'us-central1-a';
const ZONE_B = 'us-central1-b';
const RUNNING = { status: 'RUNNING' };
const DONE = { status: 'DONE' };
const STOCKOUT = {
  status: 'DONE',
  error: {
    errors: [{ code: 'ZONE_RESOURCE_POOL_EXHAUSTED', message: 'no machines' }],
  },
};
/** A VM old enough to be reaped when it is idle. */
const AGED = {
  creationTimestamp: new Date(Date.now() - 3_600_000).toISOString(),
};
const CLOUD_APP_KEY = crypto
  .generateKeyPairSync('rsa', { modulusLength: 2048 })
  .privateKey.export({ type: 'pkcs8', format: 'pem' });

/**
 * A dispatcher over a cloud that keeps its state, passed to `run`: the `vms` by `zone/name`, the secrets, and the `jobs`
 * of one run. The handlers, which a test may replace on `cloud.on`, answer in place of an API with a body, an HTTP
 * status, a Response, or an Error to throw:
 *   - `insert(zone, name)`: `{ created, listed, answer }`, whether the VM came to be, whether the lists show it, and what
 *     is answered;
 *   - `wait(operation)` and `operation(operation)`: the operation, waited for and read, one with `removes` a delete;
 *   - `remove(zone, name)`: the answer to a delete, undefined for the cloud's own. As GCE does, the cloud names an
 *     operation that runs; a Response is answered as it is;
 *   - `forget()`: the answer to the delete of a secret;
 *   - `job(id)`: the job as GitHub reads it alone.
 * `cloud.hold(step)` stops the next call of `list`, `jobs`, `runners` (whether one is busy), `wait`, `operation` or
 * `forget` (the delete of a secret), a list with the answer it already has: one call alone, so that a launch too many
 * fails its assertion and does not hang.
 */
async function withCloud(
  { vms = {}, jobs = [], config = {}, listedOnceDone = false, ...handlers },
  run,
) {
  const on = { wait: () => DONE, operation: () => RUNNING, ...handlers };
  const live = new Map();
  let started = 0;
  const start = (key, overrides) =>
    live.set(key, {
      ...vm(key.split('/')[1]),
      id: String(++started),
      listed: true,
      ...overrides,
    });
  for (const [key, overrides] of Object.entries(vms)) start(key, overrides);
  const manager = secretManager();
  const operations = new Map();
  const barriers = [];
  const holds = new Map();
  const cloud = {
    on,
    live,
    secrets: manager.secrets,
    peak: live.size,
    minted: [],
    inserts: [],
    waits: 0,
    deletes: [],
    start: (key, overrides) => {
      start(key, overrides);
      cloud.peak = Math.max(cloud.peak, live.size);
    },
    hold: step => {
      const point = barrier();
      barriers.push(point);
      holds.set(step, point);
      return point;
    },
  };
  const pass = async step => {
    const point = holds.get(step);
    holds.delete(step);
    await point?.pass();
  };
  const answer = value => {
    if (value instanceof Error) throw value;
    if (value instanceof Response) return value;
    return typeof value === 'number'
      ? new Response('{}', { status: value })
      : new Response(JSON.stringify(value), { status: 200 });
  };
  const insert = (zone, body) => {
    const key = `${zone}/${body.name}`;
    cloud.inserts.push(key);
    if (live.has(key)) return 409;
    const taken = on.insert?.(zone, body.name);
    if (taken?.created !== false) {
      const listed = taken?.listed ?? !listedOnceDone;
      cloud.start(key, { labels: body.labels, listed });
    }
    const name = `op-${operations.size + 1}`;
    operations.set(name, { name, zone, key });
    return taken?.answer ?? { name, ...RUNNING };
  };
  const remove = (zone, name) => {
    const key = `${zone}/${name}`;
    cloud.deletes.push(key);
    const taken = on.remove?.(zone, name) ?? (live.has(key) ? RUNNING : 404);
    if (taken.status !== 'RUNNING') return taken;
    const running = { name: `op-${operations.size + 1}`, ...taken };
    const target = { name: running.name, zone, key, removes: true };
    // A VM that takes the name after it is no longer the delete's.
    operations.set(running.name, { ...target, machine: live.get(key) });
    return running;
  };
  const operation = async (name, waited) => {
    const target = operations.get(name);
    if (waited) cloud.waits += 1;
    await pass(waited ? 'wait' : 'operation');
    const state = on[waited ? 'wait' : 'operation'](target);
    if (target.removes) {
      const removed = state.status === 'DONE' && !state.error;
      if (removed && live.get(target.key) === target.machine)
        live.delete(target.key);
    } else if (state.error) live.delete(target.key);
    else if (waited && state.status === 'DONE' && live.has(target.key))
      live.get(target.key).listed = true;
    return state;
  };
  const compute = async (u, method, body) => {
    const [, zone, resource, name] =
      /\/zones\/([^/]+)\/(instances|operations)(?:\/([^/]+))?/.exec(u.pathname);
    if (resource === 'operations') return operation(name, method === 'POST');
    if (method === 'POST') return insert(zone, JSON.parse(body));
    if (method === 'DELETE') return remove(zone, name);
    const stopped = u.searchParams.get('filter').includes(' status="TERM');
    const items = [...live]
      .filter(([key, { listed }]) => listed && key.startsWith(`${zone}/`))
      .map(([, machine]) => ({ ...machine }))
      .filter(({ status }) => (status === 'TERMINATED') === stopped);
    if (!stopped) await pass('list');
    return { items };
  };
  const github = async (u, body) => {
    if (u.pathname.endsWith('/access_tokens')) return { token: 'gh' };
    if (u.pathname.endsWith('/generate-jitconfig')) {
      cloud.minted.push(JSON.parse(body).name);
      return { encoded_jit_config: 'JIT' };
    }
    const job = /\/actions\/jobs\/(\d+)$/.exec(u.pathname);
    if (job) return on.job?.(Number(job[1])) ?? { status: 'queued' };
    if (/\/actions\/runs\/\d+\/jobs$/.test(u.pathname)) {
      await pass('jobs');
      return { jobs };
    }
    if (u.pathname.endsWith('/actions/runs')) {
      const queued = u.searchParams.get('status') === 'queued';
      return { workflow_runs: queued ? [TRUSTED_RUN(1)] : [] };
    }
    if (u.pathname.endsWith('/actions/runners')) {
      await pass('runners');
      return { runners: [] };
    }
    return TRUSTED_RUN(1);
  };
  const server = createServer({
    projectId: 'wow-ci',
    runnerZones: [ZONE_A, ZONE_B],
    subnetwork: 'subnetwork',
    runnerSaEmail: IDENTITY_CONFIG.runnerSaEmail,
    registrationUrl: REGISTRATION_URL,
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: '',
    cacheWriteUrl: '',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubAppId: '1',
    githubAppInstallationId: '2',
    githubAppPrivateKey: CLOUD_APP_KEY,
    githubWebhookSecret: 'secret',
    reconcileInvokerSaEmail: 'reconcile@wow-ci.iam.gserviceaccount.com',
    maxConcurrentRunners: 12,
    readRetryDelaysMs: [],
    operationPollMs: 0,
    ...config,
  });
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (url, init = {}) => {
    const u = new URL(String(url));
    switch (u.host) {
      case 'secretmanager.googleapis.com':
        if (init.method === 'DELETE') {
          await pass('forget');
          if (on.forget) return answer(on.forget());
        }
        return manager.fetchImpl(url, init);
      case 'compute.googleapis.com':
        return answer(await compute(u, init.method ?? 'GET', init.body));
      case 'metadata.google.internal':
        return answer({ access_token: 'gcp' });
      case 'oauth2.googleapis.com':
        return answer({
          aud: `https://${DISPATCHER_HOST}/reconcile`,
          email: 'reconcile@wow-ci.iam.gserviceaccount.com',
          email_verified: 'true',
        });
      default:
        return answer(await github(u, init.body));
    }
  };
  const sent = [];
  const post = (path, headers, body) => {
    const response = postInMemory(server, path, headers, body);
    sent.push(response);
    return response;
  };
  const webhook = (action, job) => {
    const body = JSON.stringify({
      action,
      repository: { full_name: 'Ahoo-Wang/Wow' },
      workflow_job: { run_id: 1, labels: ['gcp-c3d-16'], ...job },
    });
    const signature = crypto.createHmac('sha256', 'secret').update(body);
    return post(
      '/webhook',
      {
        'x-github-event': 'workflow_job',
        'x-hub-signature-256': `sha256=${signature.digest('hex')}`,
      },
      body,
    );
  };
  cloud.queued = (id, label = 'gcp-c3d-16') =>
    webhook('queued', { id, labels: [label] });
  cloud.completed = runner_name => webhook('completed', { id: 1, runner_name });
  cloud.reconcile = async () => {
    const { status, text } = await post('/reconcile', {
      authorization: 'Bearer token',
    });
    assert.equal(status, 200, text);
    return JSON.parse(text);
  };
  try {
    await run(cloud);
  } finally {
    // What a failed assertion left waiting ends before the next test.
    for (const { open } of barriers) open();
    await Promise.allSettled(sent);
    globalThis.fetch = realFetch;
  }
}

/** The jobs that VMs were asked for, one entry a VM. */
const jobsLaunched = cloud =>
  cloud.inserts
    .map(key => /\/wow-ci-job-(\d+)(?:-[0-9a-f]{6})?$/.exec(key)[1])
    .sort();
const COVERED = { status: 202, text: 'runner already launched for this job' };
const DEFERRED = { status: 202, text: 'queued for drain' };
const UNCONFIRMED = { status: 202, text: 'launch unconfirmed' };

test('two webhooks of one job launch one VM and mint one registration', async () => {
  await withCloud({}, async cloud => {
    const waiting = cloud.hold('wait');
    const first = cloud.queued(11);
    await waiting.reached;
    assert.deepEqual(await cloud.queued(11), COVERED);
    waiting.open();
    assert.equal((await first).status, 200);
    // Once launched, and its reservation given up, the listed VM covers the job.
    assert.deepEqual(await cloud.queued(11), COVERED);
    assert.deepEqual(cloud.minted, ['wow-ci-job-11']);
    assert.deepEqual(cloud.inserts, [`${ZONE_A}/wow-ci-job-11`]);
    const secret = cloud.secrets.get(registrationSecretId('wow-ci-job-11'));
    assert.equal(secret.versions.length, 1);
  });
});

test('a second webhook of a job does not give up the place the first one reserved', async () => {
  await withCloud(
    { config: { maxConcurrentRunners: 2 }, listedOnceDone: true },
    async cloud => {
      const waiting = cloud.hold('wait');
      const first = cloud.queued(11);
      await waiting.reached;
      assert.deepEqual(await cloud.queued(11), COVERED);
      assert.equal((await cloud.queued(12)).status, 200);
      // The VM of job 11 is in no list yet: its reservation alone fills the cap.
      assert.deepEqual(await cloud.queued(13), DEFERRED);
      waiting.open();
      assert.equal((await first).status, 200);
      assert.equal(cloud.peak, 2);
    },
  );
});

test('a webhook sent again finds the VM of its job in whichever zone and under whichever name it runs', async () => {
  let room = false;
  await withCloud(
    { wait: ({ zone }) => (zone === ZONE_A && !room ? STOCKOUT : DONE) },
    async cloud => {
      const first = await cloud.queued(11);
      assert.equal(JSON.parse(first.text).zone, ZONE_B);
      room = true;
      assert.deepEqual(await cloud.queued(11), COVERED);
      assert.deepEqual([...cloud.live.keys()], [`${ZONE_B}/wow-ci-job-11`]);
    },
  );
  // The drain adds a suffix to the name.
  await withCloud(
    { vms: { [`${ZONE_A}/wow-ci-job-11-abcdef`]: {} } },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), COVERED);
      assert.deepEqual(cloud.inserts, []);
    },
  );
  // Another job's number that only starts alike covers nothing.
  await withCloud(
    {
      vms: {
        [`${ZONE_A}/wow-ci-job-1`]: {},
        [`${ZONE_A}/wow-ci-job-111-abcdef`]: {},
      },
    },
    async cloud => assert.equal((await cloud.queued(11)).status, 200),
  );
});

test('a job that left the queue gets no VM, and one GitHub does not tell of does', async () => {
  for (const status of ['in_progress', 'completed']) {
    await withCloud(
      {
        config: { maxConcurrentRunners: 1 },
        job: id => ({ status: id === 11 ? status : 'queued' }),
      },
      async cloud => {
        assert.deepEqual(
          await cloud.queued(11),
          { status: 202, text: 'job no longer queued' },
          status,
        );
        assert.deepEqual(cloud.minted, [], status);
        // It gave its place up.
        assert.equal((await cloud.queued(12)).status, 200, status);
      },
    );
  }
  for (const [why, job] of [
    ['404', 404],
    ['500', 500],
    ['no status', {}],
    ['no answer', new TypeError('fetch failed')],
  ]) {
    await withCloud({ job: () => job }, async cloud =>
      assert.equal((await cloud.queued(11)).status, 200, why),
    );
  }
});

test('a launch is reported once its operation is done, and where the VM really is', async () => {
  for (const [why, steps, zone] of [
    ['asked until it is done', [RUNNING, RUNNING, DONE], ZONE_A],
    ['a stockout after a while', [RUNNING, STOCKOUT, DONE], ZONE_B],
    ['a wait that failed once', [503, DONE], ZONE_A],
    ['a wait that was lost once', [new TypeError('reset'), DONE], ZONE_A],
  ]) {
    const left = [...steps];
    await withCloud({ wait: () => left.shift() }, async cloud => {
      const launched = await cloud.queued(11);
      assert.equal(launched.status, 200, why);
      assert.equal(JSON.parse(launched.text).zone, zone, why);
      assert.deepEqual([...cloud.live.keys()], [`${zone}/wow-ci-job-11`], why);
      assert.equal(cloud.waits, steps.length, why);
    });
  }
  // The insert may answer with an operation that has ended.
  await withCloud(
    {
      insert: zone =>
        zone === ZONE_A
          ? { created: false, answer: { name: 'op', ...STOCKOUT } }
          : { created: true, answer: { name: 'op', ...DONE } },
    },
    async cloud => {
      const launched = await cloud.queued(11);
      assert.equal(JSON.parse(launched.text).zone, ZONE_B);
      assert.equal(cloud.waits, 0);
    },
  );
});

test('a launch nothing confirms is tried in no other zone, and keeps its registration', async () => {
  const lost = new TypeError('fetch failed');
  const created = answer => ({ insert: () => ({ created: true, answer }) });
  for (const [why, handlers, config] of [
    ['running until the deadline', { wait: () => RUNNING }],
    ['a wait that keeps failing', { wait: () => 500 }],
    ['a wait that is lost', { wait: () => lost }],
    // Not worth another ask, so answered long before the deadline.
    ['a wait that is refused', { wait: () => 403 }, {}],
    ['an insert answered 500', created(500)],
    ['an insert answered 502', created(502)],
    ['an insert answered 504', created(504)],
    ['an insert whose answer is lost', created(lost)],
    ['an insert answered in no JSON', created(new Response('<html>'))],
  ]) {
    await withCloud(
      { config: config ?? { operationWaitMs: 0 }, ...handlers },
      async cloud => {
        assert.deepEqual(await cloud.queued(11), UNCONFIRMED, why);
        assert.deepEqual(cloud.inserts, [`${ZONE_A}/wow-ci-job-11`], why);
        assert.deepEqual(
          [...cloud.secrets.keys()],
          [registrationSecretId('wow-ci-job-11')],
          why,
        );
      },
    );
  }
});

test('a launch that meets a VM of its name no list shows starts no second one, and leaves the registration', async () => {
  await withCloud(
    { vms: { [`${ZONE_A}/wow-ci-job-11`]: { status: 'TERMINATED' } } },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), {
        status: 202,
        text: 'runner already exists',
      });
      assert.deepEqual(cloud.inserts, [`${ZONE_A}/wow-ci-job-11`]);
      assert.equal(cloud.secrets.size, 1);
    },
  );
});

test('a launch every zone and family refused leaves no registration and no reservation', async () => {
  let empty = true;
  await withCloud(
    {
      config: { maxConcurrentRunners: 1 },
      wait: () => (empty ? STOCKOUT : DONE),
    },
    async cloud => {
      assert.equal((await cloud.queued(11)).status, 500);
      // Three machine families in two zones.
      assert.equal(cloud.inserts.length, 6);
      assert.equal(cloud.secrets.size, 0);
      empty = false;
      assert.equal((await cloud.queued(12)).status, 200);
    },
  );
});

test('an unconfirmed launch counts against the cap, and covers its job, until its VM is listed', async () => {
  await withCloud(
    {
      jobs: [queuedJob(11)],
      config: { maxConcurrentRunners: 2, operationWaitMs: 0 },
      listedOnceDone: true,
      wait: () => RUNNING,
    },
    async cloud => {
      const key = `${ZONE_A}/wow-ci-job-11`;
      assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
      assert.deepEqual(await cloud.queued(11), COVERED);
      // Its operation is done and no list shows the VM yet: the hold stays.
      cloud.on.operation = () => DONE;
      assert.equal((await cloud.reconcile()).drained, 0);
      assert.deepEqual(await cloud.queued(11), COVERED);
      cloud.on.wait = () => DONE;
      assert.equal((await cloud.queued(12)).status, 200);
      assert.deepEqual(await cloud.queued(13), DEFERRED);
      // Listed, it counts once, and as long as it is there.
      cloud.live.get(key).listed = true;
      assert.deepEqual(await cloud.queued(13), DEFERRED);
      assert.equal(cloud.peak, 2);
      cloud.live.delete(key);
      assert.equal((await cloud.queued(13)).status, 200);
    },
  );
});

test('a held launch whose operation failed frees its job and its registration in the same reconcile', async () => {
  await withCloud(
    {
      jobs: [queuedJob(11)],
      config: { maxConcurrentRunners: 1, operationWaitMs: 0 },
      wait: () => RUNNING,
      operation: () => STOCKOUT,
    },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
      cloud.on.wait = () => DONE;
      assert.equal((await cloud.reconcile()).drained, 1);
      assert.deepEqual(jobsLaunched(cloud), ['11', '11']);
      const [, relaunched] = cloud.inserts.map(key => key.split('/')[1]);
      assert.match(relaunched, /^wow-ci-job-11-[0-9a-f]{6}$/);
      assert.deepEqual(
        [...cloud.secrets.keys()],
        [registrationSecretId(relaunched)],
      );
      assert.equal(cloud.live.size, 1);
    },
  );
});

test('a hold is renewed while its operation is open, and expires when nothing tells of it', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.now() });
  const holdMs = 180_000;
  await withCloud(
    {
      jobs: [queuedJob(11)],
      config: { maxConcurrentRunners: 1, operationWaitMs: 0 },
      listedOnceDone: true,
      wait: () => RUNNING,
    },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
      for (const status of ['RUNNING', 'PENDING']) {
        cloud.on.operation = () => ({ status });
        t.mock.timers.tick(holdMs - 1);
        assert.equal((await cloud.reconcile()).drained, 0, status);
      }
      // Nearly two holds have gone by since the launch, and it still fills the cap.
      assert.deepEqual(await cloud.queued(12), DEFERRED);
      cloud.on.operation = () => 500;
      cloud.on.wait = () => DONE;
      t.mock.timers.tick(holdMs - 1);
      assert.equal((await cloud.reconcile()).drained, 0);
      t.mock.timers.tick(1);
      assert.equal((await cloud.reconcile()).drained, 1);
      assert.deepEqual(jobsLaunched(cloud), ['11', '11']);
    },
  );
  // An insert that never was: no operation to ask, so the hold runs out, and the job is not stranded.
  await withCloud(
    {
      jobs: [queuedJob(11)],
      insert: () => ({ created: false, answer: new TypeError('reset') }),
    },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
      cloud.on.insert = undefined;
      assert.equal((await cloud.reconcile()).drained, 0);
      t.mock.timers.tick(holdMs);
      assert.equal((await cloud.reconcile()).drained, 1);
      assert.equal(cloud.live.size, 1);
    },
  );
});

test('a hold does not expire while its operation is being read', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.now() });
  const holdMs = 180_000;
  const key = `${ZONE_A}/wow-ci-job-11`;
  for (const [why, answer, renewed] of [
    ['still running', RUNNING, true],
    ['done', DONE, false],
    ['a read that fails', 500, false],
    ['a read that is lost', new TypeError('reset'), false],
  ]) {
    await withCloud(
      {
        config: { maxConcurrentRunners: 1, operationWaitMs: 0 },
        listedOnceDone: true,
        wait: () => RUNNING,
        operation: () => answer,
      },
      async cloud => {
        assert.deepEqual(await cloud.queued(11), UNCONFIRMED, why);
        t.mock.timers.tick(holdMs - 1);
        const reading = cloud.hold('operation');
        const reconciling = cloud.reconcile();
        await reading.reached;
        t.mock.timers.tick(holdMs);
        assert.deepEqual(await cloud.queued(11), COVERED, why);
        assert.deepEqual(await cloud.queued(12), DEFERRED, why);
        reading.open();
        assert.equal((await reconciling).drained, 0, why);
        assert.deepEqual(cloud.inserts, [key], why);
        assert.equal(cloud.peak, 1, why);
        // Renewed from the answer on, and no longer; any other answer leaves the hold as it was, over by now.
        cloud.on.wait = () => DONE;
        if (renewed) {
          t.mock.timers.tick(holdMs - 1);
          assert.deepEqual(await cloud.queued(12), DEFERRED, why);
          assert.equal(cloud.peak, 1, why);
          t.mock.timers.tick(1);
        }
        cloud.live.delete(key);
        assert.equal((await cloud.queued(12)).status, 200, why);
      },
    );
  }
});

test('VMs of one name in two zones count as two', async () => {
  const keys = [`${ZONE_A}/wow-ci-job-7`, `${ZONE_B}/wow-ci-job-7`];
  await withCloud(
    {
      vms: Object.fromEntries(keys.map(key => [key, {}])),
      config: { maxConcurrentRunners: 2 },
    },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), DEFERRED);
      assert.deepEqual(cloud.inserts, []);
    },
  );
  const [name, label] = ['wow-ci-job-7', 'gcp-c3d-16'];
  const active = new Map(
    keys.map(key => [
      key,
      {
        name,
        label,
        status: 'RUNNING',
        createdAtMs: 1,
        zone: key.slice(0, 13),
      },
    ]),
  );
  // Its reservation is the listed VM, not a third one.
  const pending = new Map([[name, { name, label }]]);
  assert.equal(countActiveForLabel(active, pending, label), 2);
  assert.equal(countBootingByLabel(active, pending, new Set()).get(label), 2);
  assert.deepEqual(
    selectIdleOrphanCandidates(active).map(({ zone }) => zone),
    [ZONE_A, ZONE_B],
  );
});

test('a job whose webhook launches while the drain reads the jobs gets no second VM', async () => {
  await withCloud({ jobs: [queuedJob(11)] }, async cloud => {
    const reading = cloud.hold('jobs');
    const reconciling = cloud.reconcile();
    await reading.reached;
    assert.equal((await cloud.queued(11)).status, 200);
    reading.open();
    assert.equal((await reconciling).drained, 0);
    assert.deepEqual(cloud.inserts, [`${ZONE_A}/wow-ci-job-11`]);
  });
});

test('the drain leaves the VM a webhook launches to its own job, and gives the other job one', async () => {
  await withCloud({ jobs: [queuedJob(11), queuedJob(12)] }, async cloud => {
    const waiting = cloud.hold('wait');
    const webhook = cloud.queued(12);
    await waiting.reached;
    assert.equal((await cloud.reconcile()).drained, 1);
    waiting.open();
    assert.equal((await webhook).status, 200);
    assert.deepEqual(jobsLaunched(cloud), ['11', '12']);
  });
});

test('a webhook launches nothing for the job the drain is launching', async () => {
  await withCloud({ jobs: [queuedJob(11)] }, async cloud => {
    const waiting = cloud.hold('wait');
    const reconciling = cloud.reconcile();
    await waiting.reached;
    assert.deepEqual(await cloud.queued(11), COVERED);
    waiting.open();
    assert.equal((await reconciling).drained, 1);
    assert.deepEqual(jobsLaunched(cloud), ['11']);
  });
});

test('a launch that ends while the VMs are listed still counts against the cap', async () => {
  await withCloud(
    {
      config: { maxConcurrentRunners: 1, runnerZones: [ZONE_A] },
      listedOnceDone: true,
    },
    async cloud => {
      const waiting = cloud.hold('wait');
      const first = cloud.queued(11);
      await waiting.reached;
      // The list of job 12 is read before the VM of job 11 is in it, and arrives after that launch is over.
      const listing = cloud.hold('list');
      const second = cloud.queued(12);
      await listing.reached;
      waiting.open();
      assert.equal((await first).status, 200);
      listing.open();
      assert.deepEqual(await second, DEFERRED);
      assert.equal(cloud.peak, 1);
    },
  );
});

test('the drain matches jobs to the VMs that are free: a job whose VM took another job gets a new one', async () => {
  const taken = {
    ...queuedJob(12),
    status: 'in_progress',
    runner_name: 'wow-ci-job-11',
  };
  await withCloud(
    {
      vms: { [`${ZONE_A}/wow-ci-job-11`]: {} },
      jobs: [queuedJob(11), taken],
    },
    async cloud => {
      assert.equal((await cloud.reconcile()).drained, 1);
      assert.deepEqual(jobsLaunched(cloud), ['11']);
    },
  );
  // The idle VM of a job that is gone serves one of the two that wait.
  await withCloud(
    {
      vms: { [`${ZONE_A}/wow-ci-job-9`]: {} },
      jobs: [queuedJob(11), queuedJob(12)],
    },
    async cloud => {
      assert.equal((await cloud.reconcile()).drained, 1);
      assert.deepEqual(jobsLaunched(cloud), ['12']);
    },
  );
});

test('a launch the drain cannot confirm is not counted as drained', async () => {
  await withCloud(
    {
      jobs: [queuedJob(11), queuedJob(12)],
      config: { operationWaitMs: 0 },
      wait: ({ key }) => (key.includes('-job-11-') ? RUNNING : DONE),
    },
    async cloud => {
      assert.equal((await cloud.reconcile()).drained, 1);
      assert.deepEqual(jobsLaunched(cloud), ['11', '12']);
      assert.equal(cloud.secrets.size, 2);
      // The next one launches neither again.
      assert.equal((await cloud.reconcile()).drained, 0);
      assert.deepEqual(jobsLaunched(cloud), ['11', '12']);
    },
  );
});

test('the reaper counts only the VMs whose delete GCE took, each in its own zone', async () => {
  const [a7, b7] = [`${ZONE_A}/wow-ci-job-7`, `${ZONE_B}/wow-ci-job-7`];
  const none = { reconciled: true, reaped: 0, drained: 0 };
  for (const [why, vms, remove, expected, deletes] of [
    ['deleted in zone b', [b7], undefined, { reaped: 1 }],
    ['one name in two zones', [a7, b7], undefined, { reaped: 2 }],
    ['gone already', [a7], () => 404, {}],
    ['503', [a7], () => 503, { reapFailed: 1 }],
    ['403', [a7], () => 403, { reapFailed: 1 }],
    ['a failed operation', [a7], () => STOCKOUT, { reapFailed: 1 }],
    ['no JSON', [a7], () => new Response('<html>'), { reapFailed: 1 }],
    [
      'deleted, gone and refused',
      [a7, `${ZONE_A}/wow-ci-job-8`, `${ZONE_A}/wow-ci-job-9`],
      (_, name) => ({ 'wow-ci-job-8': 404, 'wow-ci-job-9': 503 })[name],
      { reaped: 1, reapFailed: 1 },
    ],
    // Only a runner VM is the reaper's to delete.
    ['another name', [`${ZONE_A}/wow-ci-cache`], undefined, {}, []],
  ]) {
    await withCloud(
      { vms: Object.fromEntries(vms.map(key => [key, AGED])), remove },
      async cloud => {
        assert.deepEqual(
          await cloud.reconcile(),
          { ...none, ...expected },
          why,
        );
        assert.deepEqual(cloud.deletes.sort(), deletes ?? vms, why);
      },
    );
  }
});

test('a delete that gets no answer stops neither the reconcile nor the webhook from draining', async () => {
  const remove = () => new TypeError('fetch failed');
  const key = `${ZONE_A}/wow-ci-job-7`;
  const jobs = [queuedJob(11), queuedJob(12)];
  // The VM that stays serves one of the two jobs.
  await withCloud({ vms: { [key]: AGED }, jobs, remove }, async cloud =>
    assert.deepEqual(await cloud.reconcile(), {
      reconciled: true,
      reaped: 0,
      drained: 1,
      reapFailed: 1,
    }),
  );
  await withCloud({ vms: { [key]: {} }, jobs, remove }, async cloud => {
    const completed = await cloud.completed('wow-ci-job-7');
    assert.equal(completed.status, 200);
    assert.deepEqual(JSON.parse(completed.text), {
      name: 'wow-ci-job-7',
      cleanedUpZone: null,
      drained: 1,
    });
  });
  // A stopped VM that cannot be swept is no orphan.
  const stopped = { status: 'TERMINATED' };
  await withCloud({ vms: { [key]: stopped }, remove }, async cloud =>
    assert.deepEqual(await cloud.reconcile(), {
      reconciled: true,
      reaped: 0,
      drained: 0,
    }),
  );
});

test('a completed job has its VM deleted in the zone that holds it, and the other stopped VMs swept', async () => {
  const stopped = { status: 'TERMINATED' };
  await withCloud(
    {
      vms: {
        [`${ZONE_B}/wow-ci-job-7`]: stopped,
        [`${ZONE_B}/wow-ci-job-8`]: stopped,
      },
      // The delete is taken, and the VM is listed until it ends.
      remove: (zone, name) =>
        zone === ZONE_B && name === 'wow-ci-job-7' ? RUNNING : undefined,
    },
    async cloud => {
      const completed = await cloud.completed('wow-ci-job-7');
      assert.equal(JSON.parse(completed.text).cleanedUpZone, ZONE_B);
      assert.deepEqual(cloud.deletes.sort(), [
        `${ZONE_A}/wow-ci-job-7`,
        `${ZONE_B}/wow-ci-job-7`,
        `${ZONE_B}/wow-ci-job-8`,
      ]);
    },
  );
  await withCloud({}, async cloud => {
    const completed = await cloud.completed('wow-ci-job-7');
    assert.equal(JSON.parse(completed.text).cleanedUpZone, null);
  });
});

/** Lets everything that can go on without a barrier being opened do so; no time is waited for. */
async function settled() {
  for (let turn = 0; turn < 100; turn++)
    await new Promise(resolve => setImmediate(resolve));
}

/** An insert whose VM exists, confirmed at once, and is in no list yet. */
const unlistedInsert = () => ({
  listed: false,
  answer: { name: 'op', ...DONE },
});

test('a list that saw the VM of a refused try does not end the hold of the next try', async () => {
  const unlisted = { listed: false, answer: 502 };
  for (const [why, runnerZones, insert, next] of [
    [
      'in another zone',
      [ZONE_A, ZONE_B],
      zone => (zone === ZONE_B ? unlisted : undefined),
      ZONE_B,
    ],
    [
      'in the same zone',
      [ZONE_A],
      (tries => () => (++tries === 2 ? unlisted : undefined))(0),
      ZONE_A,
    ],
  ]) {
    await withCloud(
      {
        config: { maxConcurrentRunners: 2, runnerZones },
        insert,
        wait: () => STOCKOUT,
      },
      async cloud => {
        const waiting = cloud.hold('wait');
        const first = cloud.queued(11);
        await waiting.reached;
        // This list shows the VM whose operation is about to fail, and arrives once the next try is held.
        const listing = cloud.hold('list');
        const overlapping = cloud.queued(12);
        await listing.reached;
        waiting.open();
        assert.deepEqual(await first, UNCONFIRMED, why);
        assert.deepEqual([...cloud.live.keys()], [`${next}/wow-ci-job-11`]);
        cloud.on.wait = () => DONE;
        listing.open();
        await overlapping;
        assert.deepEqual(await cloud.queued(11), COVERED, why);
        await cloud.queued(12);
        assert.deepEqual(await cloud.queued(13), DEFERRED, why);
        assert.equal(cloud.peak, 2, why);
        assert.deepEqual(
          [...cloud.live.keys()].sort(),
          [`${next}/wow-ci-job-11`, `${ZONE_A}/wow-ci-job-12`].sort(),
          why,
        );
      },
    );
  }
});

test('a held launch and a VM of its name in another zone count as two', async () => {
  const [name, label] = ['wow-ci-job-11', 'gcp-c3d-16'];
  await withCloud(
    {
      config: { maxConcurrentRunners: 2, operationWaitMs: 0 },
      listedOnceDone: true,
      wait: () => RUNNING,
    },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
      cloud.start(`${ZONE_B}/${name}`);
      cloud.on.wait = () => DONE;
      assert.deepEqual(await cloud.queued(12), DEFERRED);
      assert.deepEqual(cloud.inserts, [`${ZONE_A}/${name}`]);
      assert.equal(cloud.peak, 2);
    },
  );
  // Nor does the hold end with the VM of the other zone.
  await withCloud({ insert: unlistedInsert }, async cloud => {
    assert.equal((await cloud.queued(11)).status, 200);
    cloud.start(`${ZONE_B}/${name}`, AGED);
    assert.equal((await cloud.reconcile()).reaped, 1);
    assert.deepEqual(await cloud.queued(11), COVERED);
  });
  const machine = { name, label, status: 'RUNNING', zone: ZONE_B };
  const held = zone =>
    new Map([[name, { name, label, heldUntilMs: 1, zone, opName: '' }]]);
  for (const [why, key, zone, count] of [
    ['held in the other zone', `${ZONE_B}/${name}`, ZONE_A, 2],
    ['the listed VM itself', `${ZONE_B}/${name}`, ZONE_B, 1],
    ['in flight, in no zone yet', `${ZONE_B}/${name}`, '', 1],
    ['a list by bare names', name, ZONE_A, 1],
  ]) {
    const active = new Map([[key, machine]]);
    assert.equal(countActiveForLabel(active, held(zone), label), count, why);
    assert.equal(
      countBootingByLabel(active, held(zone), new Set()).get(label),
      count,
      why,
    );
  }
  // A VM that is listed in its zone but going down takes no job, and neither does its reservation.
  const stopping = new Map([
    [`${ZONE_B}/${name}`, { ...machine, status: 'STOPPING' }],
  ]);
  assert.equal(
    countBootingByLabel(stopping, held(ZONE_B), new Set()).get(label),
    undefined,
  );
});

test('a webhook cannot take the name of a failed launch while its registration is being deleted', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.now() });
  const failing = {
    config: { operationWaitMs: 0 },
    wait: () => RUNNING,
    operation: () => STOCKOUT,
  };
  const secretOf11 = cloud =>
    cloud.secrets.get(registrationSecretId('wow-ci-job-11'));
  // The name is free after the delete, and the registration of its next launch stays.
  const launchesAgain = async cloud => {
    assert.equal(secretOf11(cloud), undefined);
    assert.equal((await cloud.queued(11)).status, 200);
    assert.equal(secretOf11(cloud).versions.length, 1);
  };
  await withCloud({ ...failing, listedOnceDone: true }, async cloud => {
    assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
    cloud.on.wait = () => DONE;
    // The hold is over when the drain reads that the launch failed.
    t.mock.timers.tick(180_000);
    const forgetting = cloud.hold('forget');
    const reconciling = cloud.reconcile();
    await forgetting.reached;
    assert.deepEqual(await cloud.queued(11), COVERED);
    assert.deepEqual(cloud.minted, ['wow-ci-job-11']);
    forgetting.open();
    await reconciling;
    await launchesAgain(cloud);
  });
  // Nor does a list end the hold that was read when it was one, and that showed the VM.
  await withCloud(failing, async cloud => {
    assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
    cloud.on.wait = () => DONE;
    const listing = cloud.hold('list');
    const other = cloud.queued(12);
    await listing.reached;
    const forgetting = cloud.hold('forget');
    const reconciling = cloud.reconcile();
    await forgetting.reached;
    listing.open();
    assert.equal((await other).status, 200);
    assert.deepEqual(await cloud.queued(11), COVERED);
    forgetting.open();
    await reconciling;
    await launchesAgain(cloud);
  });
  // A registration that cannot be deleted does not keep the job waiting.
  for (const answer of [500, new TypeError('fetch failed')]) {
    await withCloud(
      { ...failing, jobs: [queuedJob(11)], forget: () => answer },
      async cloud => {
        assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
        cloud.on.wait = () => DONE;
        assert.equal((await cloud.reconcile()).drained, 1);
      },
    );
  }
});

test('a VM that is created, or met under its name, is launched once while no list shows it', async () => {
  const key = `${ZONE_A}/wow-ci-job-11`;
  for (const [why, vms, status] of [
    ['created', {}, 200],
    ['exists', { [key]: { listed: false } }, 202],
  ]) {
    await withCloud(
      {
        vms,
        jobs: [queuedJob(11)],
        config: { maxConcurrentRunners: 2 },
        insert: unlistedInsert,
      },
      async cloud => {
        assert.equal((await cloud.queued(11)).status, status, why);
        assert.deepEqual(await cloud.queued(11), COVERED, why);
        assert.equal((await cloud.reconcile()).drained, 0, why);
        assert.deepEqual(cloud.minted, ['wow-ci-job-11'], why);
        assert.deepEqual(cloud.inserts, [key], why);
        assert.deepEqual([...cloud.live.keys()], [key], why);
        const [secret, ...others] = cloud.secrets.values();
        assert.equal(secret.versions.length, 1, why);
        assert.deepEqual(others, [], why);
        // Once listed, it is the VM that covers the job and counts, for as long as it is there.
        cloud.live.get(key).listed = true;
        assert.deepEqual(await cloud.queued(11), COVERED, why);
        cloud.live.delete(key);
        assert.equal((await cloud.queued(12)).status, 200, why);
        assert.equal((await cloud.queued(13)).status, 200, why);
      },
    );
  }
});

test('the hold of a launch ends with its VM, before any count saw it', async () => {
  const key = `${ZONE_A}/wow-ci-job-11`;
  const listed = { listed: true };
  for (const [why, overrides, end, remove] of [
    ['completed', {}, cloud => cloud.completed('wow-ci-job-11')],
    [
      'completed, its delete unanswered at first',
      {},
      async cloud => {
        await cloud.completed('wow-ci-job-11');
        assert.deepEqual(await cloud.queued(12), DEFERRED);
        cloud.on.remove = undefined;
        await cloud.completed('wow-ci-job-11');
      },
      () => 503,
    ],
    ['reaped', { ...listed, ...AGED }, cloud => cloud.reconcile()],
    ['gone', { ...listed, ...AGED }, cloud => cloud.reconcile(), () => 404],
    [
      'stopped and swept',
      { ...listed, status: 'TERMINATED' },
      cloud => cloud.reconcile(),
    ],
  ]) {
    await withCloud(
      { config: { maxConcurrentRunners: 1 }, insert: unlistedInsert, remove },
      async cloud => {
        assert.equal((await cloud.queued(11)).status, 200, why);
        assert.deepEqual(await cloud.queued(12), DEFERRED, why);
        Object.assign(cloud.live.get(key), overrides);
        await end(cloud);
        cloud.live.delete(key);
        assert.equal((await cloud.queued(12)).status, 200, why);
      },
    );
  }
});

test('a completed job frees its place only once the delete in the zone of its VM is confirmed', async () => {
  const key = `${ZONE_A}/wow-ci-job-11`;
  for (const [why, failing, cleanedUpZone, drained] of [
    ['its own zone fails', [ZONE_A], null, 0],
    ['every zone fails', [ZONE_A, ZONE_B], null, 0],
    ['another zone fails', [ZONE_B], ZONE_A, 1],
  ]) {
    await withCloud(
      {
        jobs: [queuedJob(12)],
        config: { maxConcurrentRunners: 1 },
        insert: unlistedInsert,
        remove: zone => (failing.includes(zone) ? 503 : undefined),
      },
      async cloud => {
        assert.equal((await cloud.queued(11)).status, 200, why);
        const completed = await cloud.completed('wow-ci-job-11');
        assert.deepEqual(
          JSON.parse(completed.text),
          { name: 'wow-ci-job-11', cleanedUpZone, drained },
          why,
        );
        assert.equal(cloud.live.has(key), drained === 0, why);
        assert.equal(cloud.live.size, 1, why);
        assert.equal(cloud.peak, 1, why);
      },
    );
  }
});

test('the reaper leaves a VM that took the name of the idle one it chose', async () => {
  const key = `${ZONE_A}/wow-ci-job-11`;
  const replace = async cloud => {
    cloud.live.delete(key);
    assert.equal((await cloud.queued(11)).status, 200);
  };
  for (const [why, meanwhile, id] of [
    ['launched, and in the lists', replace, '2'],
    [
      // As old as the first one, and its launch held no more: the id alone tells them apart.
      'launched, and counted since',
      async cloud => {
        await replace(cloud);
        Object.assign(cloud.live.get(key), AGED);
        assert.deepEqual(await cloud.queued(11), COVERED);
      },
      '2',
    ],
    [
      'launched, and in no list yet',
      async cloud => {
        cloud.on.insert = unlistedInsert;
        await replace(cloud);
      },
      '2',
    ],
    [
      // The same machine, and a launch that met it under its name rests on it.
      'met by a launch',
      async cloud => {
        cloud.live.get(key).listed = false;
        assert.equal((await cloud.queued(11)).text, 'runner already exists');
        cloud.live.get(key).listed = true;
      },
      '1',
    ],
  ]) {
    await withCloud({ vms: { [key]: AGED } }, async cloud => {
      const asking = cloud.hold('runners');
      const reconciling = cloud.reconcile();
      await asking.reached;
      await meanwhile(cloud);
      asking.open();
      assert.deepEqual(
        await reconciling,
        { reconciled: true, reaped: 0, drained: 0 },
        why,
      );
      assert.deepEqual(cloud.deletes, [], why);
      assert.equal(cloud.live.get(key).id, id, why);
    });
  }
});

test('a launch that takes the name of a VM being deleted keeps its place', async () => {
  const key = `${ZONE_A}/wow-ci-job-11`;
  for (const [why, end] of [
    ['completed', cloud => cloud.completed('wow-ci-job-11')],
    ['reaped', cloud => cloud.reconcile()],
  ]) {
    await withCloud({ vms: { [key]: AGED } }, async cloud => {
      // Out of the lists at once, its delete still runs.
      cloud.on.remove = (zone, name) =>
        cloud.live.delete(`${zone}/${name}`) ? RUNNING : 404;
      cloud.on.insert = unlistedInsert;
      const deleting = cloud.hold('wait');
      const ending = end(cloud);
      await deleting.reached;
      assert.equal((await cloud.queued(11)).status, 200, why);
      deleting.open();
      await ending;
      assert.deepEqual(await cloud.queued(11), COVERED, why);
      assert.deepEqual(cloud.inserts, [key], why);
    });
  }
});

test('an insert that does not say how it ended is tried in no other zone, and holds its place', async () => {
  const text = (body, status) => () => new Response(body, { status });
  for (const [why, answer] of [
    ['an empty 503', text('', 503)],
    ['a 503 of an empty object', () => 503],
    ["a gateway's 503", text('<html>Service Temporarily Unavailable', 503)],
    [
      "GCE's 503 that names no capacity",
      text('{"error":{"errors":[{"reason":"backendError"}]}}', 503),
    ],
    [
      "GCE's 503 whose message alone speaks of exhaustion",
      text(
        '{"error":{"errors":[{"reason":"backendError","message":"upstream retries exhausted"}]}}',
        503,
      ),
    ],
    [
      "GCE's 503 that names capacity and another error",
      text(
        '{"error":{"errors":[{"reason":"stockout"},{"reason":"backendError"}]}}',
        503,
      ),
    ],
    ["GCE's 503 of no error", text('{"error":{"errors":[]}}', 503)],
    ['a 408', () => 408],
    ['running, without a name', () => RUNNING],
    ['pending, without a name', () => ({ status: 'PENDING' })],
    ['an empty name, and running', () => ({ name: '', ...RUNNING })],
    ['an empty object', () => ({})],
    ['null', text('null', 200)],
  ]) {
    await withCloud(
      {
        jobs: [queuedJob(11)],
        insert: () => ({ listed: false, answer: answer() }),
      },
      async cloud => {
        assert.deepEqual(await cloud.queued(11), UNCONFIRMED, why);
        assert.deepEqual(await cloud.queued(11), COVERED, why);
        assert.equal((await cloud.reconcile()).drained, 0, why);
        assert.deepEqual(cloud.inserts, [`${ZONE_A}/wow-ci-job-11`], why);
        assert.equal(cloud.secrets.size, 1, why);
        assert.equal(cloud.waits, 0, why);
      },
    );
  }
});

test('an insert that is refused, or that failed in whatever form, is tried in the next zone', async () => {
  const unavailable = error => () =>
    new Response(JSON.stringify({ error }), { status: 503 });
  const failed = error => () => ({ name: 'op', ...DONE, error });
  for (const [why, answer] of [
    ['quota', unavailable({ errors: [{ reason: 'quotaExceeded' }] })],
    ['stockout', unavailable({ errors: [{ reason: 'stockout' }] })],
    ['no machines', unavailable({ status: 'ZONE_RESOURCE_POOL_EXHAUSTED' })],
    [
      'no machines, as a reason',
      unavailable({ errors: [{ reason: 'ZONE_RESOURCE_POOL_EXHAUSTED' }] }),
    ],
    [
      'quota, as a reason',
      unavailable({ errors: [{ reason: 'QUOTA_EXCEEDED' }] }),
    ],
    ['quota, as a code', unavailable({ errors: [{ code: 'QUOTA_EXCEEDED' }] })],
    ['an HTTP status alone', () => ({ ...DONE, httpErrorStatusCode: 503 })],
    ['errors in no list', failed({ errors: 'stockout' })],
    ['errors in an object', failed({ errors: { code: 'STOCKOUT' } })],
    ['an error that is null', failed({ errors: [null] })],
    ['an error without errors', failed({})],
    ['a failure without a name', () => STOCKOUT],
  ]) {
    await withCloud(
      {
        insert: zone =>
          zone === ZONE_A ? { created: false, answer: answer() } : undefined,
      },
      async cloud => {
        const launched = await cloud.queued(11);
        assert.equal(launched.status, 200, why);
        assert.equal(JSON.parse(launched.text).zone, ZONE_B, why);
        assert.equal(cloud.inserts.length, 2, why);
      },
    );
  }
  // The same of an operation that was waited for.
  for (const failure of [
    { ...DONE, httpErrorStatusCode: 503 },
    { ...DONE, error: { errors: {} } },
  ]) {
    await withCloud(
      { wait: ({ zone }) => (zone === ZONE_A ? failure : DONE) },
      async cloud => {
        const launched = await cloud.queued(11);
        assert.equal(JSON.parse(launched.text).zone, ZONE_B);
        assert.equal(cloud.waits, 2);
      },
    );
  }
  // Done without an error is created, with a name or without.
  await withCloud({ insert: () => ({ answer: DONE }) }, async cloud => {
    assert.equal((await cloud.queued(11)).status, 200);
    assert.equal(cloud.waits, 0);
  });
});

test('a wait that slept to its deadline does not ask once more', async t => {
  // A pause moves the clock on, and no time passes.
  t.mock.timers.enable({ apis: ['Date'], now: Date.now() });
  t.mock.method(globalThis, 'setTimeout', (resume, ms) => {
    t.mock.timers.tick(ms);
    setImmediate(resume);
  });
  await withCloud(
    {
      config: { operationWaitMs: 1_000, operationPollMs: 400 },
      wait: () => RUNNING,
    },
    async cloud => {
      assert.deepEqual(await cloud.queued(11), UNCONFIRMED);
      // At 0, 400 and 800 ms.
      assert.equal(cloud.waits, 3);
    },
  );
});

test('a VM made under the name of a busy one, while the drain reads the jobs, covers its own job', async () => {
  const name = 'wow-ci-job-11';
  const taken = { ...queuedJob(12), status: 'in_progress', runner_name: name };
  const now = Date.now();
  const made = (id, ms) => ({
    id,
    creationTimestamp: new Date(now + ms).toISOString(),
  });
  for (const [why, zone, old, fresh] of [
    ['another id', ZONE_A, made('old', 0), made('new', 0)],
    ['another creation time', ZONE_A, made('one', 0), made('one', 1_000)],
    ['another zone', ZONE_B, made('one', 0), made('one', 0)],
  ]) {
    await withCloud(
      { vms: { [`${zone}/${name}`]: old }, jobs: [queuedJob(11), taken] },
      async cloud => {
        const reading = cloud.hold('jobs');
        const reconciling = cloud.reconcile();
        await reading.reached;
        // Job 12 ends, its VM goes, and job 11 gets one of that name.
        cloud.live.delete(`${zone}/${name}`);
        assert.equal((await cloud.queued(11)).status, 200, why);
        Object.assign(cloud.live.get(`${ZONE_A}/${name}`), fresh);
        // Listed by now, it is held no more: the list alone tells of it.
        assert.deepEqual(await cloud.queued(11), COVERED, why);
        reading.open();
        assert.equal((await reconciling).drained, 0, why);
        assert.deepEqual(jobsLaunched(cloud), ['11'], why);
      },
    );
  }
});

test('a delete counts only once its operation ended well', async () => {
  const key = `${ZONE_A}/wow-ci-job-7`;
  const reaped = { reaped: 1 };
  const failed = { reaped: 0, reapFailed: 1 };
  const named = state => () => ({ name: 'del-1', ...state });
  const raw = body => () => new Response(JSON.stringify(body));
  const steps =
    (...states) =>
    () =>
      states.shift();
  for (const [why, remove, wait, expected, waits, config] of [
    ['done', named(RUNNING), steps(RUNNING, DONE), reaped, 2],
    ['failed', named(RUNNING), steps(RUNNING, STOCKOUT), failed, 2],
    [
      'failed with an HTTP status alone',
      named(RUNNING),
      steps({ ...DONE, httpErrorStatusCode: 500 }),
      failed,
      1,
    ],
    [
      'running until the deadline',
      named(RUNNING),
      () => RUNNING,
      failed,
      1,
      { operationWaitMs: 0 },
    ],
    [
      'running until the deadline of deletes',
      named(RUNNING),
      () => RUNNING,
      failed,
      1,
      { operationWaitMs: 60_000, deleteWaitMs: 0 },
    ],
    ['a wait that is refused', named(RUNNING), () => 403, failed, 1],
    ['done at once', named(DONE), undefined, reaped, 0],
    ['done at once, without a name', raw(DONE), undefined, reaped, 0],
    [
      'failed at once',
      raw({ name: 'del-1', ...DONE, httpErrorStatusCode: 503 }),
      undefined,
      failed,
      0,
    ],
    ['running, without a name', raw(RUNNING), undefined, failed, 0],
    ['pending, without a name', raw({ status: 'PENDING' }), undefined, failed],
    ['no operation', raw(null), undefined, failed, 0],
    ['an empty object', raw({}), undefined, reaped, 0],
  ]) {
    await withCloud(
      { vms: { [key]: AGED }, config, remove, ...(wait && { wait }) },
      async cloud => {
        assert.deepEqual(
          await cloud.reconcile(),
          { reconciled: true, drained: 0, ...expected },
          why,
        );
        assert.equal(cloud.waits, waits ?? 0, why);
      },
    );
  }
  // The webhook names a zone for a confirmed delete alone.
  for (const [end, zone] of [
    [DONE, ZONE_A],
    [STOCKOUT, null],
  ]) {
    await withCloud({ vms: { [key]: {} }, wait: () => end }, async cloud => {
      const completed = await cloud.completed('wow-ci-job-7');
      assert.equal(JSON.parse(completed.text).cleanedUpZone, zone);
    });
  }
});

test('a profile that runs one VM at a time counts an unconfirmed launch', async () => {
  const label = 'gcp-c3d-16-nocache';
  const active = { status: 202, text: 'profile already active' };
  await withCloud(
    {
      config: { maxConcurrentRunners: 4, operationWaitMs: 0 },
      listedOnceDone: true,
      wait: () => RUNNING,
    },
    async cloud => {
      assert.deepEqual(await cloud.queued(11, label), UNCONFIRMED);
      cloud.on.wait = () => DONE;
      assert.deepEqual(await cloud.queued(12, label), active);
      // A VM of its name and another profile, in another zone, is not the one that is held.
      cloud.start(`${ZONE_B}/wow-ci-job-11`);
      assert.deepEqual(await cloud.queued(12, label), active);
      // The cap of all profiles has room.
      assert.equal((await cloud.queued(13)).status, 200);
      assert.deepEqual(jobsLaunched(cloud), ['11', '13']);
    },
  );
});

test('a webhook and a drain that count the VMs at once launch one between them at the cap', async () => {
  await withCloud(
    {
      jobs: [queuedJob(11)],
      config: { maxConcurrentRunners: 1, runnerZones: [ZONE_A] },
    },
    async cloud => {
      const reading = cloud.hold('jobs');
      const reconciling = cloud.reconcile();
      await reading.reached;
      const webhookLists = cloud.hold('list');
      const webhook = cloud.queued(12);
      await webhookLists.reached;
      // The drain's count waits for the webhook's to end: were it taken now, both would find the place free.
      const drainLists = cloud.hold('list');
      let drainListed = false;
      drainLists.reached.then(() => {
        drainListed = true;
      });
      reading.open();
      await settled();
      assert.equal(drainListed, false);
      webhookLists.open();
      drainLists.open();
      assert.equal((await webhook).status, 200);
      assert.equal((await reconciling).drained, 0);
      assert.deepEqual(jobsLaunched(cloud), ['12']);
      assert.equal(cloud.peak, 1);
    },
  );
});

const INVALID_REGISTRATION_URLS = [
  undefined,
  '',
  ' ',
  'http://dispatcher.example.test/registration',
  ' https://dispatcher.example.test/registration',
  'https://dispatcher.example.test/registration\n',
  "https://x/'; id #",
  'https://x/"',
];
const LONE_SURROGATE_URL = 'https://dispatcher.example.test/\ud800';
const INTERNAL_ERROR = { status: 500, text: 'internal error' };

/** Nothing was registered and no place is held: a held one answers COVERED for its job, DEFERRED for another. */
async function assertNothingLaunched(cloud, why) {
  assert.deepEqual(cloud.minted, [], why);
  assert.deepEqual(cloud.inserts, [], why);
  assert.equal(cloud.secrets.size, 0, why);
  assert.deepEqual(await cloud.queued(11), INTERNAL_ERROR, why);
  assert.deepEqual(await cloud.queued(12), INTERNAL_ERROR, why);
  assert.deepEqual(cloud.minted, [], why);
}

test('a startup script takes only an https string as its registration URL', () => {
  for (const registrationUrl of [
    ...INVALID_REGISTRATION_URLS,
    LONE_SURROGATE_URL,
    null,
    42,
    [REGISTRATION_URL],
    new URL(REGISTRATION_URL),
  ])
    assert.throws(
      () =>
        buildStartupScript({
          registrationUrl,
          profile: RUNNER_PROFILES['gcp-c3d-16'],
        }),
      /must be an https URL/,
      String(registrationUrl),
    );
});

test('a dispatcher configured from the environment needs a valid RUNNER_REGISTRATION_URL', () => {
  const before = process.env.RUNNER_REGISTRATION_URL;
  const set = url => {
    if (url === undefined) delete process.env.RUNNER_REGISTRATION_URL;
    else process.env.RUNNER_REGISTRATION_URL = url;
  };
  try {
    for (const url of INVALID_REGISTRATION_URLS) {
      set(url);
      assert.throws(() => createServer(), /RUNNER_REGISTRATION_URL/, `${url}`);
    }
    set(REGISTRATION_URL);
    assert.equal(createServer().listening, false);
  } finally {
    set(before);
  }
});

test('the dispatcher process exits before it listens without a valid RUNNER_REGISTRATION_URL', () => {
  for (const url of [
    undefined,
    '',
    'http://dispatcher.example.test/registration?marker=do-not-log',
  ]) {
    const env = { ...process.env, PORT: '0' };
    if (url === undefined) delete env.RUNNER_REGISTRATION_URL;
    else env.RUNNER_REGISTRATION_URL = url;
    const { status, stdout, stderr } = spawnSync(
      process.execPath,
      [join(ROOT, '.github/gcp-ci/dispatcher/server.mjs')],
      {
        env,
        encoding: 'utf8',
        timeout: 5_000,
      },
    );
    assert.equal(status, 1, `${url}: ${stdout}${stderr}`);
    assert.match(stderr, /RUNNER_REGISTRATION_URL/);
    assert.doesNotMatch(stderr, /do-not-log/);
    assert.doesNotMatch(stdout, /listening/);
  }
});

test('a webhook without a valid registration URL mints nothing and holds no place', async () => {
  for (const registrationUrl of [
    ...INVALID_REGISTRATION_URLS,
    LONE_SURROGATE_URL,
  ])
    await withCloud(
      { config: { registrationUrl, maxConcurrentRunners: 1 } },
      async cloud => {
        const why = JSON.stringify(registrationUrl);
        assert.deepEqual(await cloud.queued(11), INTERNAL_ERROR, why);
        await assertNothingLaunched(cloud, why);
      },
    );
});

const WITHOUT_URL = {
  jobs: [queuedJob(11), queuedJob(12)],
  config: { registrationUrl: '', maxConcurrentRunners: 1 },
};

test('a drain without a valid registration URL mints nothing and still answers', async () => {
  const drains = {
    reconcile: async cloud => (await cloud.reconcile()).drained,
    completed: async cloud => {
      const { status, text } = await cloud.completed('wow-ci-job-1');
      assert.equal(status, 200, text);
      return JSON.parse(text).drained;
    },
  };
  for (const registrationUrl of ['', LONE_SURROGATE_URL])
    for (const [why, drain] of Object.entries(drains))
      await withCloud(
        {
          ...WITHOUT_URL,
          config: { registrationUrl, maxConcurrentRunners: 1 },
        },
        async cloud => {
          const label = `${why}:${JSON.stringify(registrationUrl)}`;
          assert.equal(await drain(cloud), 0, label);
          assert.equal(await drain(cloud), 0, label);
          await assertNothingLaunched(cloud, label);
        },
      );
});

test('a registration URL invalidated while checking the job mints nothing and holds no place', async () => {
  const routes = ['queued', 'reconcile', 'completed'];
  for (const route of routes) {
    const config = {
      projectId: 'wow-ci',
      runnerZones: [ZONE_A],
      subnetwork: 'subnetwork',
      runnerSaEmail: IDENTITY_CONFIG.runnerSaEmail,
      registrationUrl: REGISTRATION_URL,
      runnerImageFamily: 'wow-ci-runner',
      cacheReadUrl: '',
      cacheWriteUrl: '',
      allowedRepository: 'Ahoo-Wang/Wow',
      githubAppId: '1',
      githubAppInstallationId: '2',
      githubAppPrivateKey: CLOUD_APP_KEY,
      githubWebhookSecret: 'secret',
      reconcileInvokerSaEmail: 'reconcile@wow-ci.iam.gserviceaccount.com',
      maxConcurrentRunners: 1,
      readRetryDelaysMs: [],
      operationPollMs: 0,
    };
    let jobChecks = 0;
    const minted = [];
    const inserts = [];
    const realFetch = globalThis.fetch;
    globalThis.fetch = async (url, init = {}) => {
      const u = new URL(String(url));
      const json = (body, status = 200) =>
        new Response(JSON.stringify(body), { status });
      if (u.host === 'metadata.google.internal')
        return json({ access_token: 'gcp' });
      if (u.host === 'oauth2.googleapis.com')
        return json({
          aud: `https://${DISPATCHER_HOST}/reconcile`,
          email: config.reconcileInvokerSaEmail,
          email_verified: 'true',
        });
      if (u.host === 'compute.googleapis.com') {
        if (
          (init.method ?? 'GET') === 'POST' &&
          u.pathname.endsWith('/instances')
        ) {
          inserts.push(JSON.parse(init.body).name);
          return json({ name: 'op-1', status: 'DONE' });
        }
        return json({ items: [] });
      }
      if (u.pathname.endsWith('/access_tokens')) return json({ token: 'gh' });
      if (u.pathname.endsWith('/generate-jitconfig')) {
        minted.push(JSON.parse(init.body).name);
        return json({ encoded_jit_config: 'JIT' });
      }
      if (/\/actions\/jobs\/\d+$/.test(u.pathname)) {
        jobChecks += 1;
        config.registrationUrl = '';
        return json({ status: 'queued' });
      }
      if (/\/actions\/runs\/\d+\/jobs$/.test(u.pathname))
        return json({ jobs: [queuedJob(11)] });
      if (u.pathname.endsWith('/actions/runs'))
        return json({
          workflow_runs:
            u.searchParams.get('status') === 'queued' ? [TRUSTED_RUN(1)] : [],
        });
      if (u.pathname.endsWith('/actions/runners')) return json({ runners: [] });
      return json(TRUSTED_RUN(1));
    };
    const server = createServer(config);
    const sendWebhook = (action, job) => {
      const body = JSON.stringify({
        action,
        repository: { full_name: 'Ahoo-Wang/Wow' },
        workflow_job: { run_id: 1, labels: ['gcp-c3d-16'], ...job },
      });
      const sig = crypto
        .createHmac('sha256', 'secret')
        .update(body)
        .digest('hex');
      return postInMemory(
        server,
        '/webhook',
        {
          'x-github-event': 'workflow_job',
          'x-hub-signature-256': `sha256=${sig}`,
        },
        body,
      );
    };
    try {
      if (route === 'queued') {
        assert.deepEqual(
          await sendWebhook('queued', { id: 11 }),
          INTERNAL_ERROR,
        );
      } else if (route === 'reconcile') {
        const res = await postInMemory(server, '/reconcile', {
          authorization: 'Bearer token',
        });
        assert.equal(res.status, 200, res.text);
        assert.equal(JSON.parse(res.text).drained, 0);
      } else {
        const res = await sendWebhook('completed', {
          id: 1,
          runner_name: 'wow-ci-job-1',
        });
        assert.equal(res.status, 200, res.text);
        assert.equal(JSON.parse(res.text).drained, 0);
      }
      assert.equal(jobChecks, 1, route);
      assert.deepEqual(minted, [], route);
      assert.deepEqual(inserts, [], route);
      // No capacity slot stayed held after the throw: another webhook reaches the validator, not COVERED/DEFERRED.
      assert.deepEqual(
        await sendWebhook('queued', { id: 11 }),
        INTERNAL_ERROR,
        route,
      );
      assert.deepEqual(
        await sendWebhook('queued', { id: 12 }),
        INTERNAL_ERROR,
        route,
      );
      assert.deepEqual(minted, [], route);
    } finally {
      globalThis.fetch = realFetch;
    }
  }
});

test('webhooks and a drain at once mint nothing without a valid registration URL', async () => {
  await withCloud(WITHOUT_URL, async cloud => {
    // One may be answered 202 while another's place is not given up yet: only what is left behind counts.
    await Promise.all([
      cloud.queued(11),
      cloud.queued(11),
      cloud.queued(12),
      cloud.reconcile(),
    ]);
    await assertNothingLaunched(cloud);
  });
});

test('a dispatcher without a registration URL constructs and refuses signed registrations', async () => {
  const { jwk, sign } = identityIssuer();
  const now = Math.floor(Date.now() / 1000);
  const token = sign(
    identityClaims('wow-ci-job-7-a1b2c3', {
      aud: '',
      iat: now - 10,
      exp: now + 600,
    }),
  );
  const realFetch = globalThis.fetch;
  globalThis.fetch = async url => {
    if (String(url) === GOOGLE_CERTS_URL) {
      return new Response(JSON.stringify({ keys: [jwk] }), { status: 200 });
    }
    return new Response('{}', { status: 404 });
  };
  try {
    const server = createServer({ ...IDENTITY_CONFIG, runnerZones: [] });
    assert.deepEqual(
      await postInMemory(server, '/registration', {
        authorization: `Bearer ${token}`,
      }),
      {
        status: 401,
        text: 'unauthorized registration',
      },
    );
  } finally {
    globalThis.fetch = realFetch;
  }
});
