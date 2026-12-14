/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import {
  BUDGET_GUARD_VARIABLES,
  CACHE_WRITE_WORKFLOW_PATH,
  RUNNER_PROFILES,
  authorizeWorkflowRun,
  buildStartupScript,
  cachePolicyForJob,
  createGitHubAppJwt,
  createServer,
  instanceNameForJob,
  isTrustedCacheWriterRun,
  selectRunnerProfile,
  selectSafeCleanupTargets,
  verifyGitHubSignature,
} from '../gcp-ci/dispatcher/server.mjs';
import { triggersOf, workflowJobs } from './test-support/workflow-jobs.mjs';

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

  // A workflow with a spoofed name at a different path NEVER receives the writer tag.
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
      internalCacheUrl: urls.cacheReadUrl,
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

test('buildStartupScript wipes ~/.gradle when cache is disallowed and exports parallelism bounds', () => {
  const withCache = buildStartupScript({
    jitConfig: 'ENCODED_JIT',
    internalCacheUrl: 'http://10.128.0.10:8080/cache/',
    cachePush: false,
    profile: RUNNER_PROFILES['gcp-c3d-16'],
  });
  assert.match(withCache, /WOW_TEST_MAX_PARALLEL_FORKS=4/);
  assert.match(withCache, /WOW_GRADLE_PLUGIN_TEST_MAX_PARALLEL_FORKS=4/);
  assert.match(withCache, /"default-ulimits"/);
  assert.match(withCache, /"Hard": 65536/);
  assert.match(
    withCache,
    /rm -rf \/usr\/lib\/jvm\/jdk-\* \/usr\/lib\/jvm\/temurin-\*/,
  );
  assert.match(
    withCache,
    /WOW_GRADLE_CACHE_INTERNAL_URL=http:\/\/10\.128\.0\.10:8080\/cache\//,
  );
  assert.doesNotMatch(withCache, /WOW_GRADLE_CACHE_PUSH=true/);
  assert.doesNotMatch(withCache, /rm -rf "\$RUNNER_HOME\/\.gradle"/);

  const withoutCache = buildStartupScript({
    jitConfig: 'ENCODED_JIT',
    internalCacheUrl: '',
    cachePush: false,
    profile: RUNNER_PROFILES['gcp-c3d-16'],
  });
  assert.match(withoutCache, /rm -rf "\$RUNNER_HOME\/\.gradle"/);
  assert.doesNotMatch(withoutCache, /WOW_GRADLE_CACHE_/);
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
    assert.deepEqual(jitCalls[0].labels, [
      'self-hosted',
      'Linux',
      'X64',
      'gcp-c3d-16-cache-writer',
    ]);
    assert.equal(vmCalls.length, 1);
    assert.deepEqual(vmCalls[0].tags.items, [
      'wow-ci-runner',
      'wow-ci-cache-writer',
    ]);
    const startup = vmCalls[0].metadata.items[0].value;
    assert.match(
      startup,
      /WOW_GRADLE_CACHE_INTERNAL_URL=http:\/\/10\.128\.0\.10:8081\/cache\//,
    );
    assert.match(startup, /WOW_GRADLE_CACHE_PUSH=true/);
  } finally {
    globalThis.fetch = realFetch;
    await new Promise(resolve => server.close(resolve));
  }
});
