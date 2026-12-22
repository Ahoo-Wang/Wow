/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';

// The `allow-large-removal` label lifts PR Safety's 10% removal rule on a
// pull request a reviewer has confirmed is a deliberate cleanup. Only a
// maintainer applies it, by hand; nothing in the repository may apply it.

const LABEL = 'allow-large-removal';

const read = file => readFileSync(join(ROOT, file), 'utf8');

test('pr-safety.sh passes its own self-test', () => {
  // PR Safety runs the base's script, so a pull request that edits the script
  // is only exercised by this test.
  const output = execFileSync(
    'bash',
    [join(ROOT, '.github/scripts/pr-safety.sh'), '--self-test'],
    { encoding: 'utf8' },
  );
  assert.match(output, /PR safety self-test passed\./);
});

test('PR Safety re-runs on a push, an edited body and a label', () => {
  const workflow = read('.github/workflows/pr-safety.yml');
  const types = /^ {4}types: \[(.*)\]$/m.exec(workflow);
  assert.ok(types, 'pull_request_target types');
  for (const type of ['synchronize', 'edited', 'labeled', 'unlabeled'])
    assert.ok(types[1].split(/,\s*/).includes(type), type);
});

test('PR Safety runs the script, from the base commit', () => {
  // Without that line the step passes on its self-test alone, on every pull
  // request.
  const workflow = read('.github/workflows/pr-safety.yml');
  assert.match(workflow, /^ {10}bash \.github\/scripts\/pr-safety\.sh$/m);
  assert.deepEqual(
    workflow.match(/^\s*ref: .*$/gm).map(line => line.trim()),
    ['ref: ${{ github.event.pull_request.base.sha }}'],
  );
});

test('PR Safety cancels no run of its own', () => {
  // A required check whose latest run is cancelled blocks the pull request
  // with every check green: two label events a moment apart did that while
  // the workflow had a concurrency group (#9144, #9169).
  const workflow = read('.github/workflows/pr-safety.yml');
  assert.doesNotMatch(workflow, /^concurrency:/m);
  assert.doesNotMatch(workflow, /^\s*cancel-in-progress:/m);
});

test(`no labeler, workflow or script applies ${LABEL}`, () => {
  const scripts = readdirSync(join(ROOT, '.github/scripts'))
    .filter(name => name.endsWith('.mjs') && !name.endsWith('.test.mjs'))
    .map(name => `.github/scripts/${name}`);
  // pr-safety.yml only reads (`pull-requests: read`); it cannot label.
  const workflows = readdirSync(join(ROOT, '.github/workflows'))
    .filter(name => /\.ya?ml$/.test(name) && name !== 'pr-safety.yml')
    .map(name => `.github/workflows/${name}`);
  for (const file of ['.github/labeler.yml', ...workflows, ...scripts])
    assert.ok(
      !read(file).includes(LABEL),
      `${file} names ${LABEL}: only a maintainer applies it, by hand`,
    );
});
