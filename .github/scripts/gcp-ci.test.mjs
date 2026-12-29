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
import { tmpdir } from 'node:os';
import { join } from 'node:path';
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
