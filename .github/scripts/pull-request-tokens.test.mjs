/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readdirSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import {
  canWrite,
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
  if (/\|\|/.test(condition)) return false;
  return (
    /github\.event_name\s*!=\s*'pull_request'/.test(condition) ||
    /github\.event_name\s*==\s*'(?!pull_request')[\w-]+'/.test(condition)
  );
}

test('a job that can run on a pull_request event holds no secret and no write', () => {
  const held = [];
  for (const file of WORKFLOWS) {
    if (!triggersOf(file).includes('pull_request')) continue;
    for (const [name, { body }] of Object.entries(workflowJobs(file)))
      if (!offPullRequests(body) && canWrite(body))
        held.push(`${file}:${name}`);
  }
  assert.deepEqual(held, Object.keys(PULL_REQUEST_EXCEPTIONS));
});

test('the workflows that run on a pull request, and how their triggers read', () => {
  assert.deepEqual(
    WORKFLOWS.filter(file => triggersOf(file).includes('pull_request')),
    ['ci.yml', 'dependency-submission.yml', 'skills.yml'],
  );
  // pull_request_target is read apart, not taken for pull_request.
  assert.deepEqual(triggersOf('pr-labeler.yml'), ['pull_request_target']);
});
