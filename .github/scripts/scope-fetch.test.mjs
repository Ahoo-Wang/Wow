/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  unlinkSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';

const SCRIPT = join(ROOT, '.github/scripts/scope-fetch.sh');

function git(cwd, ...args) {
  return execFileSync('git', args, { cwd, encoding: 'utf8' }).trim();
}

/**
 * Builds a bare remote with partial-clone + SHA-in-want enabled (as GitHub
 * serves), a main branch of `mainCommits` commits, a tag on main (which
 * `scope-fetch.sh` must never fetch), and a PR branch forked at commit
 * `forkAt` with `prCommits` commits (modifying, adding, and deleting files).
 */
function buildRepoFixture({
  mainCommits = 12,
  forkAt = 3,
  prCommits = 2,
} = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'scope-fetch-'));
  const remote = join(dir, 'remote.git');
  const work = join(dir, 'work');
  git(dir, 'init', '--bare', '-q', remote);
  git(remote, 'config', 'uploadpack.allowFilter', 'true');
  git(remote, 'config', 'uploadpack.allowAnySHA1InWant', 'true');
  git(dir, 'clone', '-q', remote, work);
  git(work, 'config', 'user.email', 'test@example.invalid');
  git(work, 'config', 'user.name', 'test');

  const mainShas = [];
  for (let i = 1; i <= mainCommits; i++) {
    mkdirSync(join(work, 'dir'), { recursive: true });
    writeFileSync(join(work, 'dir/base.txt'), `base ${i}\n`);
    writeFileSync(join(work, 'dir/keep.txt'), `keep ${i}\n`);
    if (i === 1) {
      writeFileSync(join(work, 'dir/deleted-in-pr.txt'), 'original\n');
    }
    git(work, 'add', '.');
    git(work, 'commit', '-qm', `main ${i}`);
    mainShas.push(git(work, 'rev-parse', 'HEAD'));
    if (i === forkAt) git(work, 'branch', 'pr');
  }
  git(work, 'tag', 'v99.0.0');
  git(work, 'push', '-q', 'origin', 'HEAD:refs/heads/main', '--tags');
  const baseSha = mainShas.at(-1);

  git(work, 'checkout', '-q', 'pr');
  unlinkSync(join(work, 'dir/deleted-in-pr.txt'));
  for (let i = 1; i <= prCommits; i++) {
    writeFileSync(join(work, 'dir/pr-added.txt'), `pr ${i}\n`);
    writeFileSync(join(work, 'dir/keep.txt'), `pr-edited ${i}\n`);
    git(work, 'add', '-A');
    git(work, 'commit', '-qm', `pr ${i}`);
  }
  const headSha = git(work, 'rev-parse', 'HEAD');
  git(work, 'push', '-q', 'origin', 'HEAD:refs/pull/1/head');

  // Create GitHub-style synthetic merge commit refs/pull/1/merge (parents: baseSha, headSha).
  git(work, 'checkout', '-q', 'main');
  git(work, 'merge', '-q', '--no-ff', '-X', 'theirs', 'pr', '-m', 'merge pr 1');
  git(work, 'push', '-q', 'origin', 'HEAD:refs/pull/1/merge');

  return { dir, remote, work, mainShas, baseSha, headSha };
}

/** Simulates `actions/checkout` with `fetch-depth: 1`, `fetch-tags: false`. */
function shallowCheckout(dir, remote, refspec, name = 'ci') {
  const ci = join(dir, name);
  git(dir, 'init', '-q', ci);
  git(ci, 'remote', 'add', 'origin', `file://${remote}`);
  git(ci, 'fetch', '-q', '--no-tags', '--depth=1', 'origin', refspec);
  git(ci, 'checkout', '-q', '--detach', 'FETCH_HEAD');
  return ci;
}

function runScopeFetch(cwd, env) {
  return spawnSync('bash', [SCRIPT], {
    cwd,
    env: { ...process.env, ...env },
    encoding: 'utf8',
  });
}

test('pull_request normal PR: resolves merge-base, skips tags, and runs worktree + diff offline', () => {
  const fixture = buildRepoFixture({ mainCommits: 6, forkAt: 3, prCommits: 2 });
  try {
    const ci = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/pull/1/merge:refs/remotes/origin/pull/1/merge',
    );
    const res = runScopeFetch(ci, {
      EVENT_NAME: 'pull_request',
      BASE_SHA: fixture.baseSha,
      HEAD_SHA: fixture.headSha,
      SCOPE_FETCH_DEPTHS: '50 250',
    });
    assert.equal(res.status, 0, res.stderr);
    // Tags must never be downloaded.
    assert.equal(git(ci, 'tag', '-l'), '');

    // Break origin to prove zero lazy promisor fetches occur during worktree add or diff.
    git(ci, 'remote', 'set-url', 'origin', `file://${fixture.dir}/missing.git`);
    const baseWt = join(fixture.dir, 'base-wt');
    git(ci, 'worktree', 'add', '--quiet', '--detach', baseWt, fixture.baseSha);
    assert.equal(
      readFileSync(join(baseWt, 'dir/deleted-in-pr.txt'), 'utf8'),
      'original\n',
    );
    assert.equal(
      readFileSync(join(baseWt, 'dir/keep.txt'), 'utf8'),
      'keep 6\n',
    );

    const diff = git(
      ci,
      'diff',
      '--no-renames',
      '--name-only',
      `${fixture.baseSha}...${fixture.headSha}`,
    )
      .split('\n')
      .filter(Boolean)
      .sort();
    assert.deepEqual(diff, [
      'dir/deleted-in-pr.txt',
      'dir/keep.txt',
      'dir/pr-added.txt',
    ]);
  } finally {
    rmSync(fixture.dir, { recursive: true, force: true });
  }
});

test('pull_request deep divergence deepens progressively and falls back to blobless full target history', () => {
  const fixture = buildRepoFixture({
    mainCommits: 14,
    forkAt: 2,
    prCommits: 3,
  });
  try {
    const ci = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/pull/1/merge:refs/remotes/origin/pull/1/merge',
    );
    // Use tiny depths (2, 5) so both shallow passes miss the merge-base (distance 12)
    // and exercise the blobless infinite-depth fallback.
    const res = runScopeFetch(ci, {
      EVENT_NAME: 'pull_request',
      BASE_SHA: fixture.baseSha,
      HEAD_SHA: fixture.headSha,
      SCOPE_FETCH_DEPTHS: '2 5',
    });
    assert.equal(res.status, 0, res.stderr);
    assert.equal(git(ci, 'tag', '-l'), '');

    git(ci, 'remote', 'set-url', 'origin', `file://${fixture.dir}/missing.git`);
    const baseWt = join(fixture.dir, 'base-wt');
    git(ci, 'worktree', 'add', '--quiet', '--detach', baseWt, fixture.baseSha);
    assert.equal(
      readFileSync(join(baseWt, 'dir/base.txt'), 'utf8'),
      'base 14\n',
    );
    const diff = git(
      ci,
      'diff',
      '--no-renames',
      '--name-only',
      `${fixture.baseSha}...${fixture.headSha}`,
    )
      .split('\n')
      .filter(Boolean)
      .sort();
    assert.deepEqual(diff, [
      'dir/deleted-in-pr.txt',
      'dir/keep.txt',
      'dir/pr-added.txt',
    ]);
  } finally {
    rmSync(fixture.dir, { recursive: true, force: true });
  }
});

test('push handles multi-commit push and force-push offline after fetch', () => {
  const fixture = buildRepoFixture({ mainCommits: 8, forkAt: 4, prCommits: 2 });
  try {
    // Normal multi-commit push on main (from commit 5 to commit 8).
    const ciPush = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/heads/main:refs/remotes/origin/main',
      'ci-push',
    );
    const beforeSha = fixture.mainShas[4];
    const afterSha = fixture.mainShas[7];
    const resPush = runScopeFetch(ciPush, {
      EVENT_NAME: 'push',
      BASE_SHA: beforeSha,
      HEAD_SHA: afterSha,
      SCOPE_FETCH_DEPTHS: '2 10',
    });
    assert.equal(resPush.status, 0, resPush.stderr);
    git(
      ciPush,
      'remote',
      'set-url',
      'origin',
      `file://${fixture.dir}/missing.git`,
    );
    const pushDiff = git(
      ciPush,
      'diff',
      '--no-renames',
      '--name-only',
      `${beforeSha}...${afterSha}`,
    )
      .split('\n')
      .filter(Boolean)
      .sort();
    assert.deepEqual(pushDiff, ['dir/base.txt', 'dir/keep.txt']);

    // Force-push where `before` (baseSha) is NOT an ancestor of `after` (headSha).
    const ciForce = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/pull/1/head:refs/remotes/origin/pull/1/head',
      'ci-force',
    );
    const resForce = runScopeFetch(ciForce, {
      EVENT_NAME: 'push',
      BASE_SHA: fixture.baseSha,
      HEAD_SHA: fixture.headSha,
      SCOPE_FETCH_DEPTHS: '2 10',
    });
    assert.equal(resForce.status, 0, resForce.stderr);
    git(
      ciForce,
      'remote',
      'set-url',
      'origin',
      `file://${fixture.dir}/missing.git`,
    );
    const forceDiff = git(
      ciForce,
      'diff',
      '--no-renames',
      '--name-only',
      `${fixture.baseSha}...${fixture.headSha}`,
    )
      .split('\n')
      .filter(Boolean)
      .sort();
    assert.deepEqual(forceDiff, [
      'dir/deleted-in-pr.txt',
      'dir/keep.txt',
      'dir/pr-added.txt',
    ]);
  } finally {
    rmSync(fixture.dir, { recursive: true, force: true });
  }
});

test('workflow_dispatch, first-push all-zero base, and identical SHAs exit 0 without unnecessary fetches', () => {
  const fixture = buildRepoFixture({ mainCommits: 3, forkAt: 2, prCommits: 1 });
  try {
    const ci = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/heads/main:refs/remotes/origin/main',
    );
    // Point origin to a broken URL so any network fetch would fail.
    git(ci, 'remote', 'set-url', 'origin', `file://${fixture.dir}/missing.git`);

    for (const env of [
      {
        EVENT_NAME: 'workflow_dispatch',
        BASE_SHA: '',
        HEAD_SHA: fixture.baseSha,
      },
      {
        EVENT_NAME: 'push',
        BASE_SHA: '0'.repeat(40),
        HEAD_SHA: fixture.baseSha,
      },
      {
        EVENT_NAME: 'push',
        BASE_SHA: fixture.baseSha,
        HEAD_SHA: fixture.baseSha,
      },
    ]) {
      const res = runScopeFetch(ci, env);
      assert.equal(res.status, 0, `${JSON.stringify(env)}: ${res.stderr}`);
    }

    // pull_request with identical BASE_SHA == HEAD_SHA still fetches BASE_SHA for worktree checkout.
    const ciSamePr = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/pull/1/merge:refs/remotes/origin/pull/1/merge',
      'ci-same-pr',
    );
    const resSamePr = runScopeFetch(ciSamePr, {
      EVENT_NAME: 'pull_request',
      BASE_SHA: fixture.baseSha,
      HEAD_SHA: fixture.baseSha,
    });
    assert.equal(resSamePr.status, 0, resSamePr.stderr);
    git(
      ciSamePr,
      'remote',
      'set-url',
      'origin',
      `file://${fixture.dir}/missing.git`,
    );
    const baseWt = join(fixture.dir, 'same-base-wt');
    git(
      ciSamePr,
      'worktree',
      'add',
      '--quiet',
      '--detach',
      baseWt,
      fixture.baseSha,
    );
    assert.equal(
      git(
        ciSamePr,
        'diff',
        '--no-renames',
        '--name-only',
        `${fixture.baseSha}...${fixture.baseSha}`,
      ),
      '',
    );
  } finally {
    rmSync(fixture.dir, { recursive: true, force: true });
  }
});

test('unrelated histories fail closed with a clear error', () => {
  const fixture = buildRepoFixture({ mainCommits: 2, forkAt: 1, prCommits: 1 });
  try {
    // Create an orphan commit on the remote with no shared ancestor.
    git(fixture.work, 'checkout', '--orphan', 'orphan');
    git(fixture.work, 'rm', '-rfq', '.');
    writeFileSync(join(fixture.work, 'orphan.txt'), 'alone\n');
    git(fixture.work, 'add', '.');
    git(fixture.work, 'commit', '-qm', 'orphan');
    const orphanSha = git(fixture.work, 'rev-parse', 'HEAD');
    git(fixture.work, 'push', '-q', 'origin', 'HEAD:refs/heads/orphan');

    const ci = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/heads/orphan:refs/remotes/origin/orphan',
    );
    const res = runScopeFetch(ci, {
      EVENT_NAME: 'push',
      BASE_SHA: fixture.baseSha,
      HEAD_SHA: orphanSha,
      SCOPE_FETCH_DEPTHS: '5',
    });
    assert.notEqual(res.status, 0);
    assert.match(res.stderr, /Failed to resolve merge-base/);
  } finally {
    rmSync(fixture.dir, { recursive: true, force: true });
  }
});

test('pull_request with merged older side branch rejects stale shallow merge-base and resolves true base (F1)', () => {
  // Exact counterexample:
  //   main: m1..m5, X (Import.kt v1 -> v2), m6..m7 = BASE
  //   pr:   branches at X, reverts Import.kt back to v1, adds 5 commits,
  //         then merges a side branch cut from m5 -> HEAD.
  // At depth 4, HEAD's main chain is cut before X while HEAD still reaches m5
  // via the merged side branch. A naive merge-base check accepts m5, where
  // Import.kt is v1 (same as HEAD), omitting Import.kt from `git diff m5 HEAD`!
  const dir = mkdtempSync(join(tmpdir(), 'scope-fetch-f1-'));
  try {
    const remote = join(dir, 'remote.git');
    const work = join(dir, 'work');
    git(dir, 'init', '--bare', '-q', remote);
    git(remote, 'config', 'uploadpack.allowFilter', 'true');
    git(remote, 'config', 'uploadpack.allowAnySHA1InWant', 'true');
    git(dir, 'clone', '-q', remote, work);
    git(work, 'config', 'user.email', 'test@example.invalid');
    git(work, 'config', 'user.name', 'test');

    mkdirSync(join(work, 'migration/migrate-data/src'), { recursive: true });
    writeFileSync(join(work, 'migration/migrate-data/src/Import.kt'), 'v1\n');
    for (let i = 1; i <= 5; i++) {
      writeFileSync(join(work, 'main.txt'), `m${i}\n`);
      git(work, 'add', '.');
      git(work, 'commit', '-qm', `m${i}`);
    }
    git(work, 'branch', 'side');

    // Commit X: changes Import.kt from v1 to v2.
    writeFileSync(join(work, 'migration/migrate-data/src/Import.kt'), 'v2\n');
    git(work, 'add', '.');
    git(work, 'commit', '-qm', 'X');
    const xSha = git(work, 'rev-parse', 'HEAD');
    git(work, 'branch', 'pr');

    // m6..m7 = BASE (3 hops from m5 so depth=4 reaches m5 from BASE).
    for (let i = 6; i <= 7; i++) {
      writeFileSync(join(work, 'main.txt'), `m${i}\n`);
      git(work, 'add', '.');
      git(work, 'commit', '-qm', `m${i}`);
    }
    git(work, 'push', '-q', 'origin', 'HEAD:refs/heads/main');
    const baseSha = git(work, 'rev-parse', 'HEAD');

    // Side branch cut from m5: one harmless commit.
    git(work, 'checkout', '-q', 'side');
    writeFileSync(join(work, 'side.txt'), 'side\n');
    git(work, 'add', '.');
    git(work, 'commit', '-qm', 'side 1');

    // PR branch cut from X: reverts Import.kt to v1, adds 5 commits (> depth 4
    // from HEAD to X), then merges `side` (whose parent is m5, distance 2 from HEAD).
    git(work, 'checkout', '-q', 'pr');
    writeFileSync(join(work, 'migration/migrate-data/src/Import.kt'), 'v1\n');
    git(work, 'add', '.');
    git(work, 'commit', '-qm', 'pr revert Import.kt to v1');
    for (let i = 1; i <= 5; i++) {
      writeFileSync(join(work, 'pr.txt'), `p${i}\n`);
      git(work, 'add', '.');
      git(work, 'commit', '-qm', `pr ${i}`);
    }
    git(work, 'merge', '-q', '--no-ff', 'side', '-m', 'merge side');
    const headSha = git(work, 'rev-parse', 'HEAD');
    git(work, 'push', '-q', 'origin', 'HEAD:refs/pull/2/head');

    git(work, 'checkout', '-q', 'main');
    git(
      work,
      'merge',
      '-q',
      '--no-ff',
      '-X',
      'theirs',
      'pr',
      '-m',
      'merge pr 2',
    );
    git(work, 'push', '-q', 'origin', 'HEAD:refs/pull/2/merge');

    const ci = shallowCheckout(
      dir,
      remote,
      '+refs/pull/2/merge:refs/remotes/origin/pull/2/merge',
    );
    const res = runScopeFetch(ci, {
      EVENT_NAME: 'pull_request',
      BASE_SHA: baseSha,
      HEAD_SHA: headSha,
      SCOPE_FETCH_DEPTHS: '4',
    });
    assert.equal(res.status, 0, res.stderr);

    // Must resolve the true merge-base X (NOT stale m5), so Import.kt appears in the diff!
    assert.equal(git(ci, 'merge-base', baseSha, headSha), xSha);
    git(ci, 'remote', 'set-url', 'origin', `file://${dir}/missing.git`);
    const diff = git(
      ci,
      'diff',
      '--no-renames',
      '--name-only',
      `${baseSha}...${headSha}`,
    )
      .split('\n')
      .filter(Boolean);
    assert.ok(
      diff.includes('migration/migrate-data/src/Import.kt'),
      `expected Import.kt in diff, got: ${JSON.stringify(diff)}`,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('git_fetch retries transient fetch failures before succeeding (F4)', () => {
  const fixture = buildRepoFixture({ mainCommits: 4, forkAt: 2, prCommits: 1 });
  try {
    const ci = shallowCheckout(
      fixture.dir,
      fixture.remote,
      '+refs/heads/main:refs/remotes/origin/main',
    );
    const bin = join(fixture.dir, 'bin');
    const counterFile = join(fixture.dir, 'fetch-count');
    const realGit = execFileSync('which', ['git'], { encoding: 'utf8' }).trim();
    mkdirSync(bin);
    // Fail the first 2 `git fetch` invocations to simulate transient 5xx / reset.
    writeFileSync(
      join(bin, 'git'),
      [
        '#!/usr/bin/env bash',
        'if [ "${1:-}" = "fetch" ]; then',
        `  n=$(cat "${counterFile}" 2>/dev/null || echo 0)`,
        '  n=$((n + 1))',
        `  echo "$n" > "${counterFile}"`,
        '  if [ "$n" -le 2 ]; then',
        '    echo "fatal: simulated transient network reset" >&2',
        '    exit 128',
        '  fi',
        'fi',
        `exec "${realGit}" "$@"`,
        '',
      ].join('\n'),
      { mode: 0o755 },
    );

    const res = runScopeFetch(ci, {
      PATH: `${bin}:${process.env.PATH}`,
      EVENT_NAME: 'push',
      BASE_SHA: fixture.mainShas[1],
      HEAD_SHA: fixture.mainShas[3],
      SCOPE_FETCH_DEPTHS: '50',
      SCOPE_FETCH_ATTEMPTS: '3',
      SCOPE_FETCH_BACKOFF_SECONDS: '0',
    });
    assert.equal(res.status, 0, res.stderr);
    assert.equal(readFileSync(counterFile, 'utf8').trim(), '3');
  } finally {
    rmSync(fixture.dir, { recursive: true, force: true });
  }
});

test('ci.yml scope job uses shallow tagless checkout plus scope-fetch.sh (#11488)', () => {
  const scope = workflowJobs('ci.yml').scope;
  assert.ok(scope, 'ci.yml has no scope job');
  assert.doesNotMatch(
    scope.body,
    /fetch-depth:\s*0/,
    'scope job must not use full-history fetch-depth: 0 (#11488)',
  );
  assert.match(scope.body, /fetch-depth:\s*1/);
  assert.match(scope.body, /fetch-tags:\s*false/);
  assert.match(scope.body, /persist-credentials:\s*false/);
  assert.match(scope.body, /\.github\/scripts\/scope-fetch\.sh/);
  const timeout = Number(
    /^ {4}timeout-minutes:\s*(\d+)$/m.exec(scope.body)?.[1],
  );
  assert.ok(
    Number.isFinite(timeout) && timeout >= 10,
    `scope timeout-minutes (${timeout}) must be at least 10`,
  );
});
