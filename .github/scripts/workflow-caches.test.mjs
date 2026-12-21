/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import {
  permissionsOf,
  workflowJobs,
  writersOf,
} from './test-support/workflow-jobs.mjs';

// The no-cache rule over every workflow (#8463, #8464): a job that holds a
// secret or can write restores no cache, nor does a job whose artifact such a
// job publishes or deploys.

/** Every workflow of the repository. */
const WORKFLOWS = readdirSync(join(ROOT, '.github/workflows'))
  .filter(file => /\.ya?ml$/.test(file))
  .sort();

/**
 * The jobs the no-cache rule leaves out, each with why. A job is named here,
 * never left out of the rule silently.
 */
const CACHE_EXCEPTIONS = Object.fromEntries(
  ['check', 'integration', 'unit', 'view-engine', 'view-engine-shard'].map(
    name => [
      `ci.yml:${name}`,
      "builds the coverage reports ci.yml's coverage job uploads to Codecov, with an id-token that reaches Codecov alone: coverage data an informational Codecov shows, not a package, an image or a page, while a cold build here would slow every pull request (see #8470 for these jobs' own verdict)",
    ],
  ),
);

/**
 * Held jobs allowed to inherit a workflow-level `WOW_GRADLE_CACHE_*` variable
 * because they run no Gradle at all (#8481). Each is still held to every
 * action-cache rule above, and must neither run Gradle nor set the variable in
 * its own job or step `env:`.
 */
const WORKFLOW_GRADLE_CACHE_ENV_EXCEPTIONS = {
  'ci.yml:coverage':
    'inherits ci.yml top-level WOW_GRADLE_CACHE_URL, but runs no Gradle (downloads coverage artifacts and uploads them to Codecov)',
};

/** Environment variables that switch on Gradle's remote build cache (settings.gradle.kts). */
const CACHE_ENV_KEY = /^WOW_GRADLE_CACHE_[A-Z0-9_]*$/;
const CACHE_ENV_INLINE = /\bWOW_GRADLE_CACHE_[A-Z0-9_]*\s*=/;

/**
 * Env keys set in `env:` blocks at `indent` (0 for workflow header, 4 for job,
 * 8 for step, including `- env:` on a step's first line). Flow-style `env:`
 * entries are returned verbatim as keys if any match or flagged as flow.
 */
function envKeysAt(text, indent) {
  const clean = text.replace(/^[ \t]*#.*\n?/gm, '');
  const keys = [];
  const lead = indent === 8 ? `^(?: {8})?` : `^ {${indent}}`;
  const re = new RegExp(
    `${lead}env:[ \\t]*(?:([^\\n#]+)|\\n((?: {${indent + 2},}.*\\n?)+))`,
    'gm',
  );
  for (const [, flow, block] of clean.matchAll(re)) {
    if (flow && flow.trim()) {
      for (const match of flow.matchAll(/([A-Za-z_][A-Za-z0-9_]*)\s*:/g))
        keys.push(match[1]);
      if (!/[A-Za-z_][A-Za-z0-9_]*\s*:/.test(flow)) keys.push(flow.trim());
    }
    if (block) {
      const entry = new RegExp(`^ {${indent + 2}}([\\w-]+):`, 'gm');
      for (const [, key] of block.matchAll(entry)) keys.push(key);
    }
  }
  return keys;
}

/**
 * Cache-enabling environment variable violations for a job: checks the
 * workflow's top-level `env:` (before `jobs:`), the job's own `env:`, every
 * step's `env:`, and inline assignments / `$GITHUB_ENV` exports in the job.
 */
function cacheEnvViolations(
  workflowText,
  jobBody,
  steps,
  { allowWorkflowEnv = false } = {},
) {
  const violations = [];
  const jobsIndex = workflowText.indexOf('\njobs:\n');
  const header =
    jobsIndex >= 0 ? workflowText.slice(0, jobsIndex) : workflowText;
  if (!allowWorkflowEnv) {
    for (const key of envKeysAt(header, 0))
      if (CACHE_ENV_KEY.test(key)) violations.push(`workflow env ${key}`);
  }
  for (const key of envKeysAt(jobBody, 4))
    if (CACHE_ENV_KEY.test(key)) violations.push(`job env ${key}`);
  for (const step of steps) {
    for (const key of envKeysAt(step, 8))
      if (CACHE_ENV_KEY.test(key)) violations.push(`step env ${key}`);
  }
  const cleanBody = jobBody.replace(/^[ \t]*#.*\n?/gm, '');
  if (CACHE_ENV_INLINE.test(cleanBody))
    violations.push('inline WOW_GRADLE_CACHE_* assignment');
  return violations;
}

/** The actions a job under the no-cache rule may use, by name and never by
 * pinned SHA (Renovate bumps the SHAs every week and its pull requests merge
 * untouched), each with the inputs that govern its caching: the value an
 * input must have, or `null` for one it must not set. An action not listed
 * fails the row, so a new one is read before it is used; a listed one's
 * inputs are read again at its next major bump (Renovate's majors wait for
 * approval).
 */
const CACHE_INPUTS = {
  'actions/checkout': {},
  'actions/configure-pages': {},
  'actions/deploy-pages': {},
  'actions/download-artifact': {},
  'actions/labeler': {},
  'actions/setup-java': { cache: null },
  // Caches by itself for an npm `packageManager` unless this is false.
  'actions/setup-node': { cache: null, 'package-manager-cache': 'false' },
  'actions/upload-artifact': {},
  'actions/upload-pages-artifact': {},
  // The runner's local tool cache only.
  'azure/setup-helm': {},
  'codecov/codecov-action': {},
  'docker/build-push-action': { 'cache-from': null, 'cache-to': null },
  'docker/login-action': {},
  'docker/metadata-action': {},
  // Both cache in the Actions cache by default.
  'docker/setup-buildx-action': { 'cache-binary': 'false' },
  'docker/setup-qemu-action': { 'cache-image': 'false' },
  'gradle/actions/dependency-submission': { 'cache-disabled': 'true' },
  'gradle/actions/setup-gradle': { 'cache-disabled': 'true' },
  'pnpm/action-setup': { cache: null },
  'renovatebot/github-action': {},
  // Downloads cosign into $HOME/.cosign; no cache.
  'sigstore/cosign-installer': {},
  'wearerequired/git-mirror-action': {},
};

/** A step's action (name without `@ref`) and its `with:` inputs. */
function stepAction(step) {
  const uses = /^(?: {8})?uses:\s*([^@\s]+)@/m.exec(step);
  if (!uses) return undefined;
  const flow = /^ {8}with:[ \t]*(\S.*)$/m.exec(step);
  const block = /^ {8}with:[ \t]*\n((?: {10,}.*\n?)+)/m.exec(step);
  return {
    action: uses[1],
    flow: flow && !flow[1].startsWith('#') ? flow[1] : undefined,
    inputs: Object.fromEntries(
      [
        ...(block?.[1] ?? '').matchAll(
          /^ {10}([\w-]+):[ \t]*(.*?)[ \t]*(?:#.*)?$/gm,
        ),
      ].map(([, key, value]) => [key, value.replace(/^(['"])(.*)\1$/, '$2')]),
    ),
  };
}

/**
 * The jobs that must restore no cache: every job of every workflow that
 * holds a secret or can write, and every job whose artifact such a job
 * downloads, followed back through the jobs that feed it.
 */
function noCacheJobs() {
  const names = new Set();
  const downloads = step => /actions\/download-artifact@/.test(step);
  const uploads = step => /actions\/upload-artifact@/.test(step);
  for (const file of WORKFLOWS) {
    const workflow = workflowJobs(file);
    const feeders = name => {
      if (!workflow[name].steps.some(downloads)) return;
      for (const need of workflow[name].needs)
        if (
          workflow[need]?.steps.some(uploads) &&
          !names.has(`${file}:${need}`)
        ) {
          names.add(`${file}:${need}`);
          feeders(need);
        }
    };
    for (const name of writersOf(workflow)) {
      names.add(`${file}:${name}`);
      feeders(name);
    }
  }
  return [...names].sort();
}

test('every workflow is read whole: each job, its needs and its permissions', () => {
  for (const file of WORKFLOWS) {
    const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
    const block = text.slice(text.indexOf('\njobs:\n') + '\njobs:\n'.length);
    // The jobs sit two spaces in, and every one of them is parsed.
    const first = /^( *)[\w-]+:/m.exec(block);
    assert.equal(first?.[1], '  ', `${file}: jobs are not two spaces in`);
    const workflow = workflowJobs(file);
    assert.deepEqual(
      Object.keys(workflow),
      [...block.matchAll(/^ {2}([\w-]+):/gm)].map(([, name]) => name),
      file,
    );
    for (const [name, { body, needs }] of Object.entries(workflow)) {
      // Every need names a job of the workflow.
      for (const need of needs)
        assert.ok(need in workflow, `${file}: ${name} needs ${need}`);
      // A job with no permissions of its own takes the workflow's, or with
      // none there the repository's default token, which may write: so it
      // sits in a workflow whose permissions grant no write.
      if (permissionsOf(body, 4) === undefined) {
        const top = permissionsOf(text, 0);
        assert.ok(
          top !== undefined,
          `${file}: ${name} takes the default token`,
        );
        assert.doesNotMatch(top, /write/, `${file}: ${name}`);
      }
    }
  }
});

test('a job that holds a secret or can write, or builds what one publishes, restores no cache', () => {
  // A job that runs unpinned code on the runner (npm-check and npm-smoke in a
  // release, #8532) can save a cache entry in its ref's scope with the run's
  // own token; ci.yml's package and fetcher-floor run theirs in
  // run-unpinned.sh's container since #8470, which unpinned-installs.test.mjs
  // holds, and this rule stays as the second wall. A restore on a tag falls back to the default branch's scope, and
  // on main reads main's: read-only only stops a job saving, never restoring.
  // A restored Gradle home, build cache, pnpm store or docker image would
  // then run beside a credential, or reach what is published or deployed.
  const held = noCacheJobs();
  assert.deepEqual(held, [
    'chart-deploy.yml:chart-deploy',
    'ci.yml:check',
    'ci.yml:coverage',
    'ci.yml:integration',
    'ci.yml:unit',
    'ci.yml:view-engine',
    'ci.yml:view-engine-shard',
    'dependency-submission.yml:submit',
    'documentation-deploy.yml:assemble-and-deploy',
    'documentation-deploy.yml:dokka',
    'documentation-deploy.yml:site',
    'documentation-deploy.yml:site-9x',
    'gitee-sync.yml:build',
    'image-deploy.yml:build-consoles',
    'image-deploy.yml:console-registries',
    'image-deploy.yml:image-deploy',
    'nightly-issues.yml:report',
    'nightly.yml:dispatch',
    'package-deploy.yml:admission',
    'package-deploy.yml:central-deploy',
    'package-deploy.yml:chart',
    'package-deploy.yml:github-deploy',
    'package-deploy.yml:images',
    'package-deploy.yml:npm-deploy',
    'package-deploy.yml:npm-pack',
    'package-deploy.yml:preflight',
    'package-deploy.yml:release-notes',
    'pr-labeler.yml:breaking',
    'pr-labeler.yml:label',
    'renovate.yml:renovate',
  ]);
  // An exception names a job the rule covers.
  for (const name of Object.keys(CACHE_EXCEPTIONS))
    assert.ok(held.includes(name), `${name}: a stale exception`);
  for (const name of Object.keys(WORKFLOW_GRADLE_CACHE_ENV_EXCEPTIONS))
    assert.ok(held.includes(name), `${name}: a stale workflow-env exception`);
  for (const where of held.filter(name => !(name in CACHE_EXCEPTIONS))) {
    const [file, name] = where.split(':');
    const workflowText = readFileSync(
      join(ROOT, '.github/workflows', file),
      'utf8',
    );
    const { body, steps } = workflowJobs(file)[name];
    // The docker layer cache is the same cache service.
    assert.doesNotMatch(body, /type=gha/, where);
    // No remote Gradle build cache through environment variables (#8481).
    const allowWorkflowEnv = where in WORKFLOW_GRADLE_CACHE_ENV_EXCEPTIONS;
    if (allowWorkflowEnv) {
      assert.doesNotMatch(
        body,
        /gradle\/actions\/(?:setup-gradle|dependency-submission)|\.\/gradlew/,
        `${where}: listed as running no Gradle in WORKFLOW_GRADLE_CACHE_ENV_EXCEPTIONS`,
      );
    }
    assert.deepEqual(
      cacheEnvViolations(workflowText, body, steps, { allowWorkflowEnv }),
      [],
      `${where}: sets WOW_GRADLE_CACHE_* in a held job`,
    );
    for (const step of steps) {
      const used = stepAction(step);
      if (!used) continue;
      const { action, flow, inputs } = used;
      assert.ok(
        action in CACHE_INPUTS,
        `${where}: ${action} is not in CACHE_INPUTS; read its cache inputs at the pinned SHA and add it`,
      );
      assert.equal(
        flow,
        undefined,
        `${where}: ${action}'s with: in flow style`,
      );
      for (const [input, value] of Object.entries(CACHE_INPUTS[action]))
        assert.equal(
          inputs[input],
          value ?? undefined,
          `${where}: ${action} ${input}`,
        );
    }
  }
});

test('cacheEnvViolations catches WOW_GRADLE_CACHE_* in workflow, job, step env and inline assignments (#8481)', () => {
  const cleanWorkflow = `name: Release\nenv:\n  CI: true\njobs:\n  deploy:\n    runs-on: ubuntu-latest\n`;
  const cleanJob = `    runs-on: ubuntu-latest\n    env:\n      FOO: bar\n    steps:\n      - name: Run\n        env:\n          BAR: baz\n        run: ./gradlew build\n`;
  const cleanSteps = cleanJob.split(/^ {6}- /m).slice(1);
  assert.deepEqual(cacheEnvViolations(cleanWorkflow, cleanJob, cleanSteps), []);

  // Commented-out lines do not trigger false positives.
  const commentedWorkflow = `name: Release\nenv:\n  # WOW_GRADLE_CACHE_URL: https://cache.example\n  CI: true\njobs:\n  deploy:\n`;
  assert.deepEqual(
    cacheEnvViolations(commentedWorkflow, cleanJob, cleanSteps),
    [],
  );

  // Workflow-level env:
  const wfWithCache = `name: Release\nenv:\n  WOW_GRADLE_CACHE_URL: \${{ vars.WOW_GRADLE_CACHE_URL }}\njobs:\n  deploy:\n`;
  assert.deepEqual(cacheEnvViolations(wfWithCache, cleanJob, cleanSteps), [
    'workflow env WOW_GRADLE_CACHE_URL',
  ]);
  assert.deepEqual(
    cacheEnvViolations(wfWithCache, cleanJob, cleanSteps, {
      allowWorkflowEnv: true,
    }),
    [],
  );

  // Job-level env: (including push/credentials)
  const jobWithCache = `    runs-on: ubuntu-latest\n    env:\n      WOW_GRADLE_CACHE_URL: https://cache.example\n      WOW_GRADLE_CACHE_PUSH: 'true'\n    steps:\n      - run: ./gradlew build\n`;
  assert.deepEqual(
    cacheEnvViolations(
      cleanWorkflow,
      jobWithCache,
      jobWithCache.split(/^ {6}- /m).slice(1),
    ),
    ['job env WOW_GRADLE_CACHE_URL', 'job env WOW_GRADLE_CACHE_PUSH'],
  );

  // Step-level env: (standard, first-line `- env:`, and flow-style)
  const stepWithCache = `    runs-on: ubuntu-latest\n    steps:\n      - name: Build\n        env:\n          WOW_GRADLE_CACHE_USER: ci\n          WOW_GRADLE_CACHE_PASSWORD: \${{ secrets.CACHE_PASS }}\n        run: ./gradlew build\n`;
  assert.deepEqual(
    cacheEnvViolations(
      cleanWorkflow,
      stepWithCache,
      stepWithCache.split(/^ {6}- /m).slice(1),
    ),
    ['step env WOW_GRADLE_CACHE_USER', 'step env WOW_GRADLE_CACHE_PASSWORD'],
  );
  const firstLineStepEnv = `    runs-on: ubuntu-latest\n    steps:\n      - env:\n          WOW_GRADLE_CACHE_URL: https://cache.example\n        run: ./gradlew build\n`;
  assert.deepEqual(
    cacheEnvViolations(
      cleanWorkflow,
      firstLineStepEnv,
      firstLineStepEnv.split(/^ {6}- /m).slice(1),
    ),
    ['step env WOW_GRADLE_CACHE_URL'],
  );
  const flowEnvJob = `    runs-on: ubuntu-latest\n    env: { WOW_GRADLE_CACHE_URL: 'https://cache.example' }\n    steps:\n      - run: ./gradlew build\n`;
  assert.deepEqual(
    cacheEnvViolations(
      cleanWorkflow,
      flowEnvJob,
      flowEnvJob.split(/^ {6}- /m).slice(1),
    ),
    ['job env WOW_GRADLE_CACHE_URL'],
  );

  // Inline / GITHUB_ENV assignment in run:
  const inlineJob = `    runs-on: ubuntu-latest\n    steps:\n      - run: echo "WOW_GRADLE_CACHE_URL=https://cache.example" >> "$GITHUB_ENV"\n`;
  assert.deepEqual(
    cacheEnvViolations(
      cleanWorkflow,
      inlineJob,
      inlineJob.split(/^ {6}- /m).slice(1),
    ),
    ['inline WOW_GRADLE_CACHE_* assignment'],
  );
});
