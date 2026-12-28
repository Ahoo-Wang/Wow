/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import {
  chmodSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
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

const EMPTY_BLOB_SHA = 'e69de29bb2d1d6434b8b29ae775ad8c2e48c5391';

function runPrSafety(t, { pr, files, baseTreeCount = 100 }) {
  const dir = mkdtempSync(join(tmpdir(), 'pr-safety-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const summaryPath = join(dir, 'summary.md');
  writeFileSync(summaryPath, '');

  const prPayload = {
    base: {
      sha: 'base123',
      ref: 'main',
      repo: { full_name: 'Ahoo-Wang/Wow' },
    },
    head: {
      sha: 'head456',
      ref: 'feat/example',
      repo: { full_name: 'Ahoo-Wang/Wow' },
    },
    changed_files: files.length,
    labels: [],
    body: '',
    ...pr,
  };
  const treePayload = {
    truncated: false,
    tree: Array.from({ length: baseTreeCount }, (_, i) => ({
      path: `f${i}.txt`,
      type: 'blob',
    })),
  };

  writeFileSync(join(dir, 'pr.json'), JSON.stringify(prPayload));
  writeFileSync(join(dir, 'files.json'), JSON.stringify([files]));
  writeFileSync(join(dir, 'tree.json'), JSON.stringify(treePayload));

  const stubGh = join(dir, 'gh');
  writeFileSync(
    stubGh,
    `#!/usr/bin/env bash
set -euo pipefail
case "$*" in
  *"/pulls/42/files"*) cat "${join(dir, 'files.json')}" ;;
  *"/pulls/42"*) cat "${join(dir, 'pr.json')}" ;;
  *"/git/trees/base123"*) cat "${join(dir, 'tree.json')}" ;;
  *) echo "unexpected gh invocation: $*" >&2; exit 2 ;;
esac
`,
  );
  chmodSync(stubGh, 0o755);

  const result = spawnSync(
    'bash',
    [join(ROOT, '.github/scripts/pr-safety.sh')],
    {
      cwd: ROOT,
      encoding: 'utf8',
      env: {
        ...process.env,
        PATH: `${dir}:${process.env.PATH}`,
        GH_REPO: 'Ahoo-Wang/Wow',
        PR_NUMBER: '42',
        GITHUB_STEP_SUMMARY: summaryPath,
      },
    },
  );
  return {
    status: result.status,
    stdout: result.stdout,
    stderr: result.stderr,
    summary: readFileSync(summaryPath, 'utf8'),
  };
}

test('dependency PRs fail closed on renamed files (even with allow-large-removal)', t => {
  for (const pr of [
    {
      head: {
        sha: 'head456',
        ref: 'renovate/kotlin-2.x',
        repo: { full_name: 'Ahoo-Wang/Wow' },
      },
    },
    {
      labels: [{ name: 'dependencies' }, { name: LABEL }],
    },
  ]) {
    const res = runPrSafety(t, {
      pr,
      files: [
        {
          filename: 'docs/new.md',
          previous_filename: 'docs/old.md',
          status: 'renamed',
          additions: 0,
          deletions: 0,
          changes: 0,
          sha: '1111111111111111111111111111111111111111',
        },
      ],
    });
    assert.equal(res.status, 1, res.stdout + res.stderr);
    assert.match(
      res.stderr,
      /Dependency PRs must not delete, rename, or truncate/,
    );
    assert.match(res.stderr, /1 renamed/);
  }
});

test('non-dependency PRs renaming a small set of tracked files pass cleanly', t => {
  const res = runPrSafety(t, {
    pr: {
      head: {
        sha: 'head456',
        ref: 'refactor/rename-docs',
        repo: { full_name: 'Ahoo-Wang/Wow' },
      },
    },
    files: [
      {
        filename: 'docs/new-a.md',
        previous_filename: 'docs/old-a.md',
        status: 'renamed',
        additions: 1,
        deletions: 1,
        changes: 2,
        sha: '1111111111111111111111111111111111111111',
      },
      {
        filename: 'docs/new-b.md',
        previous_filename: 'docs/old-b.md',
        status: 'renamed',
        additions: 0,
        deletions: 0,
        changes: 0,
        sha: '2222222222222222222222222222222222222222',
      },
    ],
    baseTreeCount: 100,
  });
  assert.equal(res.status, 0, res.stdout + res.stderr);
  assert.match(res.stdout, /renamed=2, truncated=0, affected=2/);
});

test('dependency PRs fail closed when truncating a tracked file to zero lines', t => {
  const byEmptySha = runPrSafety(t, {
    pr: {
      head: {
        sha: 'head456',
        ref: 'renovate/gradle-wrapper',
        repo: { full_name: 'Ahoo-Wang/Wow' },
      },
    },
    files: [
      {
        filename: 'docs/guide.md',
        status: 'modified',
        additions: 0,
        deletions: 40,
        changes: 40,
        sha: EMPTY_BLOB_SHA,
      },
    ],
  });
  assert.equal(byEmptySha.status, 1, byEmptySha.stdout + byEmptySha.stderr);
  assert.match(byEmptySha.stderr, /1 truncated/);

  const byPatchOnly = runPrSafety(t, {
    pr: { labels: [{ name: 'dependencies' }] },
    files: [
      {
        filename: 'docs/guide.md',
        status: 'modified',
        additions: 0,
        deletions: 2,
        changes: 2,
        patch: '@@ -1,2 +0,0 @@\n-line1\n-line2',
      },
    ],
  });
  assert.equal(byPatchOnly.status, 1, byPatchOnly.stdout + byPatchOnly.stderr);
  assert.match(byPatchOnly.stderr, /1 truncated/);
});

test('non-dependency PRs fail on >= 10% truncated files unless allow-large-removal is set, while partial deletions pass', t => {
  const truncatedFiles = Array.from({ length: 10 }, (_, i) => ({
    filename: `docs/f${i}.md`,
    status: 'modified',
    additions: 0,
    deletions: 25,
    changes: 25,
    sha: EMPTY_BLOB_SHA,
    patch: '@@ -1,25 +0,0 @@\n-removed',
  }));

  const blocked = runPrSafety(t, {
    pr: {},
    files: truncatedFiles,
    baseTreeCount: 100,
  });
  assert.equal(blocked.status, 1, blocked.stdout + blocked.stderr);
  assert.match(blocked.stderr, /at least 10% of the repository/);
  assert.match(blocked.stderr, /10 truncated/);

  const allowed = runPrSafety(t, {
    pr: { labels: [{ name: LABEL }] },
    files: truncatedFiles,
    baseTreeCount: 100,
  });
  assert.equal(allowed.status, 0, allowed.stdout + allowed.stderr);
  assert.match(
    allowed.stdout,
    /::warning::.*10 truncated.*allow-large-removal/,
  );
  assert.match(allowed.summary, /10 of 100 tracked files/);

  // Legitimate refactoring removing lines from many files without emptying them passes.
  const partialDeletions = Array.from({ length: 15 }, (_, i) => ({
    filename: `docs/f${i}.md`,
    status: 'modified',
    additions: 0,
    deletions: 12,
    changes: 12,
    sha: '3333333333333333333333333333333333333333',
    patch: '@@ -5,15 +5,3 @@\n keep1\n-old\n keep2',
  }));
  const refactored = runPrSafety(t, {
    pr: {},
    files: partialDeletions,
    baseTreeCount: 100,
  });
  assert.equal(refactored.status, 0, refactored.stdout + refactored.stderr);
  assert.match(refactored.stdout, /truncated=0, affected=0/);
});
