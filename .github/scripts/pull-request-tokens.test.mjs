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
  canWrite,
  permissionsOf,
  triggersOf,
  workflowJobs,
} from './test-support/workflow-jobs.mjs';

// A job that can run on a `pull_request` event runs the pull request's own
// code (a Renovate bump of an action's SHA included), so it holds no secret
// and no write (#8453). `pull_request_target` runs the base branch's code and
// is another rule (pr-safety.yml, pr-labeler.yml): this row reads
// `pull_request` alone.

const WORKFLOWS = readdirSync(join(ROOT, '.github/workflows'))
  .filter(file => /\.ya?ml$/.test(file))
  .sort();

/**
 * The jobs the rule leaves out, each with why. A job is named here, never
 * left out silently.
 */
const PULL_REQUEST_EXCEPTIONS = {
  'ci.yml:coverage':
    "its id-token reaches Codecov alone, for the coverage upload of the pull request's own report, and it restores no cache",
};

/**
 * Whether a job's `if:` keeps it off a `pull_request` event, in the forms the
 * workflows use: `github.event_name != 'pull_request'`, or an `==` naming an
 * event that is not `pull_request`. Any other `if:` counts as one that may run
 * on a pull request, so a form this does not read fails the row, never passes
 * it.
 */
function offPullRequests(body) {
  const condition = /^ {4}if:\s*(.*(?:\n {6,}.*)*)/m.exec(body)?.[1] ?? '';
  // An `||`, or a `!` that is not `!=`, may let a pull request through.
  if (/\|\||!(?!=)/.test(condition)) return false;
  return (
    /github\.event_name\s*!=\s*'pull_request'/.test(condition) ||
    /github\.event_name\s*==\s*'(?!pull_request')[\w-]+'/.test(condition)
  );
}

/**
 * Whether a job of `text`'s workflow can write: its own grant or secret, or,
 * with no `permissions:` of its own, the workflow's grant, or with none there
 * the repository's default token, which may write.
 */
function writes(text, body) {
  if (canWrite(body)) return true;
  if (permissionsOf(body, 4) !== undefined) return false;
  const top = permissionsOf(text, 0);
  return top === undefined || /write/.test(top);
}

test('a job that can run on a pull_request event holds no secret and no write', () => {
  const held = [];
  for (const file of WORKFLOWS) {
    if (!triggersOf(file).includes('pull_request')) continue;
    const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
    for (const [name, { body }] of Object.entries(workflowJobs(file)))
      if (!offPullRequests(body) && writes(text, body))
        held.push(`${file}:${name}`);
  }
  assert.deepEqual(held, Object.keys(PULL_REQUEST_EXCEPTIONS));
});

test('the workflows that run on a pull request, and how their triggers read', () => {
  assert.deepEqual(
    WORKFLOWS.filter(file => triggersOf(file).includes('pull_request')),
    ['ci.yml', 'dependency-submission.yml'],
  );
  // pull_request_target is read apart, not taken for pull_request.
  assert.deepEqual(triggersOf('pr-labeler.yml'), ['pull_request_target']);
  // A comment line inside on: does not end it.
  assert.deepEqual(triggersOf('gitee-sync.yml'), [
    'schedule',
    'push',
    'workflow_dispatch',
  ]);
});

// An OIDC token proves who runs to whoever trusts GitHub's issuer (Codecov,
// npm's trusted publishing, Pages, Sigstore's certificate authority), so
// `id-token: write` stands only on the jobs that present one, each named
// with what it presents it to (#8453).
const ID_TOKEN_JOBS = {
  'chart-deploy.yml:chart-deploy':
    'Sigstore, to sign the chart keyless on GHCR and Docker Hub',
  'ci.yml:coverage': 'Codecov, for the coverage upload',
  'documentation-deploy.yml:assemble-and-deploy': 'GitHub Pages',
  'image-deploy.yml:image-deploy':
    'Sigstore, to sign the images keyless on GHCR and Docker Hub',
  // A called workflow's jobs get no more than its caller grants.
  'package-deploy.yml:chart': 'the grant chart-deploy.yml signs with',
  'package-deploy.yml:images': 'the grant image-deploy.yml signs with',
  'package-deploy.yml:npm-deploy': "npm's trusted publishing",
};

test('id-token: write stands only on the jobs that present an OIDC token', () => {
  const granted = [];
  for (const file of WORKFLOWS) {
    const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
    assert.doesNotMatch(
      permissionsOf(text, 0) ?? '',
      /id-token|write-all/,
      `${file}: a workflow-wide grant`,
    );
    for (const [name, { body }] of Object.entries(workflowJobs(file)))
      if (/id-token:\s*['"]?write|write-all/.test(permissionsOf(body, 4) ?? ''))
        granted.push(`${file}:${name}`);
  }
  assert.deepEqual(granted.sort(), Object.keys(ID_TOKEN_JOBS).sort());
});
