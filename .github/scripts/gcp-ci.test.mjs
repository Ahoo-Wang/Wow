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
  RUNNER_PROFILES,
  buildStartupScript,
  cachePolicyForJob,
  createGitHubAppJwt,
  instanceNameForJob,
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

test('cachePolicyForJob enforces read-only vs main-only cache writer and blocks deploy workflows', () => {
  const urls = {
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
  };

  // Normal CI PR or push gets read-only cache and no writer tag.
  assert.deepEqual(
    cachePolicyForJob({ workflow_name: 'CI', head_branch: 'feat/x' }, urls),
    {
      tags: ['wow-ci-runner'],
      internalCacheUrl: urls.cacheReadUrl,
      push: false,
    },
  );

  // GCP Cache Warm on main gets writer tag and write URL.
  assert.deepEqual(
    cachePolicyForJob(
      { workflow_name: 'GCP Cache Warm', head_branch: 'main' },
      urls,
    ),
    {
      tags: ['wow-ci-runner', 'wow-ci-cache-writer'],
      internalCacheUrl: urls.cacheWriteUrl,
      push: true,
    },
  );

  // GCP Cache Warm on a non-main branch NEVER gets writer tag or push.
  assert.deepEqual(
    cachePolicyForJob(
      { workflow_name: 'GCP Cache Warm', head_branch: 'feature-branch' },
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
        { workflow_name: workflowName, head_branch: 'main' },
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
