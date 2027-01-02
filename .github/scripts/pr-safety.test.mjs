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
import { frozenSampleErrors } from './pr-frozen-samples.mjs';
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

test('PR Safety re-runs on a push and a label, not body edits', () => {
  const workflow = read('.github/workflows/pr-safety.yml');
  const types = /^ {4}types: \[(.*)\]$/m.exec(workflow);
  assert.ok(types, 'pull_request_target types');
  const list = types[1].split(/,\s*/);
  for (const type of [
    'opened',
    'reopened',
    'synchronize',
    'labeled',
    'unlabeled',
  ])
    assert.ok(list.includes(type), type);
  assert.ok(!list.includes('edited'), 'body edits must not trigger PR Safety');
});

test('PR Safety runs the script from the base commit without redundant self-test', () => {
  const workflow = read('.github/workflows/pr-safety.yml');
  assert.match(workflow, /^ {8}run: bash \.github\/scripts\/pr-safety\.sh$/m);
  assert.doesNotMatch(workflow, /--self-test/);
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

function runPrSafety(t, { pr, files, baseTreeCount = 100, baseVersion }) {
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
  if (baseVersion !== undefined) {
    writeFileSync(
      join(dir, 'gradle-props.json'),
      JSON.stringify({
        content: Buffer.from(`version=${baseVersion}\n`).toString('base64'),
      }),
    );
  }

  const stubGh = join(dir, 'gh');
  writeFileSync(
    stubGh,
    `#!/usr/bin/env bash
set -euo pipefail
case "$*" in
  *"/pulls/42/files"*) cat "${join(dir, 'files.json')}" ;;
  *"/pulls/42"*) cat "${join(dir, 'pr.json')}" ;;
  *"/git/trees/base123"*) cat "${join(dir, 'tree.json')}" ;;
  *"/contents/gradle.properties?ref="*)
    if [[ -f "${join(dir, 'gradle-props.json')}" ]]; then
      cat "${join(dir, 'gradle-props.json')}"
    else
      echo "simulated gh failure" >&2
      exit 1
    fi
    ;;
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

test('frozen samples cannot be edited, renamed or removed once their release ships', t => {
  const sample =
    'core/runtime/src/test/resources/frozen/10.0.0/runtime-wire.json';
  const flatGolden = 'core/runtime/src/test/resources/frozen/runtime-wire.json';
  const nextSample =
    'core/runtime/src/test/resources/frozen/10.1.0/runtime-wire.json';
  const renamedOut = 'core/runtime/src/test/resources/runtime-wire.json';
  const flatSub = 'edge/http/src/test/resources/frozen/routes/http.json';
  const flatPatch = 'edge/http/src/test/resources/frozen/10.0.1/http.json';

  for (const [file, version, expected] of [
    [{ filename: sample, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: sample, status: 'modified' }, '10.0.0', 1],
    [{ filename: sample, status: 'modified' }, '10.1.0-alpha.1', 1],
    [{ filename: sample, status: 'removed' }, '10.0.0', 1],
    [
      { filename: renamedOut, previous_filename: sample, status: 'renamed' },
      '10.0.0',
      1,
    ],
    [
      { filename: sample, previous_filename: renamedOut, status: 'renamed' },
      '10.0.0',
      0,
    ],
    [{ filename: sample, status: 'added' }, '10.0.0', 0],
    [{ filename: flatGolden, status: 'copied' }, '10.0.0', 0],
    [{ filename: nextSample, status: 'modified' }, '10.1.0-alpha.1', 0],
    [{ filename: nextSample, status: 'modified' }, '10.1.0', 1],
    [{ filename: flatGolden, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: flatGolden, status: 'modified' }, '10.0.0', 1],
    [{ filename: flatSub, status: 'modified' }, '10.0.0', 1],
    [{ filename: flatPatch, status: 'modified' }, '10.0.0', 1],
    [{ filename: 'x/unfrozen/a.json', status: 'modified' }, '10.0.0', 0],
    [{ filename: 'x/frozen.json', status: 'modified' }, '10.0.0', 0],
  ]) {
    const errors = frozenSampleErrors([file], version);
    assert.equal(
      errors.length,
      expected,
      `${file.status} ${file.filename} @ ${version}: ${errors}`,
    );
  }

  // Every tracked file under frozen/ is guarded and lives under test resources/fixtures.
  const tracked = execFileSync('git', ['ls-files'], {
    cwd: ROOT,
    encoding: 'utf8',
  })
    .split('\n')
    .filter(path => /(?:^|\/)frozen\//.test(path));
  assert.ok(
    tracked.includes('edge/http/src/test/resources/frozen/http-routes.json'),
  );
  for (const path of tracked) {
    assert.match(
      path,
      /\/(?:src\/(?:test|\w+Test)\/resources|test\/fixtures)\/(?:.+\/)?frozen\//,
      path,
    );
    assert.equal(
      frozenSampleErrors([{ filename: path, status: 'modified' }], '99.0.0')
        .length,
      1,
      path,
    );
  }

  // Wired end-to-end through pr-safety.sh -> pr-frozen-samples.mjs (live base.ref & fail-closed).
  for (const target of [sample, flatGolden]) {
    const touched = {
      filename: target,
      status: 'modified',
      additions: 1,
      deletions: 1,
      changes: 2,
      sha: '1111111111111111111111111111111111111111',
    };
    const prerelease = runPrSafety(t, {
      pr: {},
      files: [touched],
      baseVersion: '10.0.0-rc.32',
    });
    assert.equal(prerelease.status, 0, prerelease.stdout + prerelease.stderr);

    const released = runPrSafety(t, {
      pr: {},
      files: [touched],
      baseVersion: '10.0.0',
    });
    assert.equal(released.status, 1, released.stdout + released.stderr);
    assert.match(
      released.stdout,
      new RegExp(`^::error title=PR Safety::${target}: frozen sample`, 'm'),
    );

    const failedApi = runPrSafety(t, { pr: {}, files: [touched] });
    assert.equal(failedApi.status, 1, failedApi.stdout + failedApi.stderr);
    assert.match(
      failedApi.stdout,
      /^::error title=PR Safety::GitHub gave no base version/m,
    );
  }

  // Adding a new frozen sample does not query gradle.properties or fail.
  const added = runPrSafety(t, {
    pr: {},
    files: [
      {
        filename: nextSample,
        status: 'added',
        additions: 10,
        deletions: 0,
        changes: 10,
        sha: '1111111111111111111111111111111111111111',
      },
    ],
  });
  assert.equal(added.status, 0, added.stdout + added.stderr);
});
